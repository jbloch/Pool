/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * Estimates when the currently heated body of water will reach its seek temperature and learns a
 * per-{@link Body} {@link ThermalProfile} from observed upward 1-degree threshold crossings.
 *
 * <h2>Physical Model</h2>
 * <p>Water temperature evolution under gas heating is modeled by Newton's law of cooling:
 * <pre>{@code
 *   dT/dt = R0 - k * max(0, T - T_air)
 * }</pre>
 * where {@code R0} ({@link ThermalProfile#heatingRate()}) is the gross, zero-loss heating rate in
 * degrees per hour and {@code k} ({@link ThermalProfile#coolingRate()}) is the ambient heat-loss
 * coefficient in inverse hours. Clamping {@code max(0, T - T_air)} ensures that an artificially
 * high daytime air-sensor reading (e.g., a probe in direct sunlight) never implies negative heat
 * loss; at worst, the loss term vanishes and the model degrades gracefully to linear heating.
 *
 * <p>Integrating the ODE from {@code T_now} to {@code T_seek} at constant {@code T_air} gives the
 * closed-form remaining heating time in hours:
 * <pre>{@code
 *   dt = (1 / k) * ln( (R0 - k * dT_now) / (R0 - k * dT_seek) )
 * }</pre>
 * where {@code dT = max(0, T - T_air)}. As {@code k -> 0}, this converges smoothly to the linear
 * formula {@code (T_seek - T_now) / R0}.
 *
 * <h2>Integral Regression (Avoiding Noisy Differentiation)</h2>
 * <p>Controller thermometers report integer degrees, so differentiating adjacent crossings
 * amplifies quantization jitter. Instead, we integrate the ODE from the first crossing {@code t0}:
 * <pre>{@code
 *   T_i - T_0 = a + R0 * (t_i - t_0) - k * z_i
 * }</pre>
 * where {@code z_i = integral_{t0}^{t_i} max(0, T(tau) - T_air(tau)) dtau} is accumulated in
 * degree-hours using the trapezoidal rule across consecutive crossings. This yields an exact
 * linear regression in {@code (t, z)} with two complementary views:
 * <ol>
 *   <li><b>Live sliding-window {@code R0} (fixed {@code k}):</b> Rearranging to
 *       {@code (T_i - T_0) + k * (z_i - z_0) = a + R0 * (t_i - t_0)} reduces live estimation to a
 *       well-conditioned 1D OLS of <em>loss-compensated temperature</em> against time over the
 *       most recent {@value #WINDOW_SIZE} crossings. Using a sliding window lets the live ETA
 *       recover quickly from transient burner stalls or changes in wind/cover state.</li>
 *   <li><b>Full-incident 2D OLS for {@code (R0, k)}:</b> Estimating curvature ({@code k}) requires
 *       a wide temperature swing so {@code t} and {@code z} are not nearly collinear. Once an
 *       incident spans at least {@value #MIN_K_SPAN} degrees, two-pass centered 2D OLS over all
 *       crossings in the incident fits {@code (R0, k)} jointly for learning and gradually refines
 *       the live {@code k}.</li>
 * </ol>
 *
 * <h2>Coupling, Blending, and Safeguards</h2>
 * <ul>
 *   <li><b>Parameter coupling:</b> {@code R0} and {@code k} are positively correlated in a fit, so
 *       a prior {@code R0} must never be paired with a live {@code k} (or vice versa). Instead,
 *       live remaining time is computed from {@code (windowR0(liveK), liveK)}, prior remaining
 *       time is computed from {@code (prior.heatingRate(), prior.coolingRate())}, and the two
 *       <em>remaining-time</em> estimates are blended linearly over the first
 *       {@value #BLEND_DEGREES} crossings of the current contiguous segment.</li>
 *   <li><b>Stall / gap handling:</b> Any single-frame upward jump exceeding {@value #MAX_STEP_JUMP}
 *       degrees (such as a host machine waking from sleep) is not recorded as a crossing and
 *       resets the live sliding window so pre-gap and post-gap clusters are never mixed.</li>
 *   <li><b>Sawtooth suppression:</b> Starting a new incident requires at least
 *       {@value #MIN_INCIDENT_DELTA} degrees below setpoint so 1-degree thermostat maintenance cycles
 *       around setpoint do not emit spurious ETAs once a baseline profile has been learned.</li>
 *   <li><b>Asymptote guard:</b> {@code k} is bounded to {@code [0, MAX_SANE_K]}. If the fitted
 *       model predicts a net rate at setpoint {@code <= MIN_SANE_RATE} (asymptote below setpoint),
 *       the live ETA falls back to plain linear sliding-window OLS.</li>
 * </ul>
 *
 * <h2>Concurrency</h2>
 * <p>All mutating methods are called exclusively on {@link PoolController}'s bus-monitor thread;
 * {@link #thermalProfile(Body)} is safe for concurrent access from any thread.
 */
final class HeatingEstimator {
    private static final double NANOS_PER_HOUR = TimeUnit.HOURS.toNanos(1);

    /** Continuous circulation time before trusting water temperature for a newly active body. */
    private static final long BODY_SETTLE_NANOS = TimeUnit.MINUTES.toNanos(2);

    /** Warmup period after gas ignition before recording upward crossings for regression. */
    private static final long HEATER_WARMUP_NANOS = TimeUnit.MINUTES.toNanos(2);

    /** Minimum temperature deficit (degrees) required to start a new heating incident. */
    private static final int MIN_INCIDENT_DELTA = 3;

    /** Minimum upward crossings (first crossing + 3° rise) before using live OLS for estimates. */
    private static final int MIN_LIVE_POINTS = 4;

    /** Maximum number of recent upward crossings used for live sliding-window R0 estimation. */
    private static final int WINDOW_SIZE = 8;

    /** Minimum upward crossings (first crossing + 5° rise) before learning/updating a profile. */
    private static final int MIN_LEARN_POINTS = 6;

    /** Minimum temperature rise (degrees) required before fitting cooling coefficient k via 2D OLS. */
    private static final int MIN_K_SPAN = 18;

    /** Temperature span beyond MIN_K_SPAN over which live k ramps up to MAX_LIVE_K_WEIGHT vs prior. */
    private static final double K_BLEND_SPAN = 25.0;
    private static final double MAX_LIVE_K_WEIGHT = 0.7;

    /** Degrees of rise over which live ETA weight ramps linearly from 0 to 1 against a prior. */
    private static final double BLEND_DEGREES = 6.0;

    /** Weight given to a newly learned incident profile when updating a body's baseline EWMA. */
    private static final double EWMA_ALPHA = 0.7;

    /** Plausible physical bounds on heating rate (degrees/hr) and cooling coefficient (1/hr). */
    private static final double MIN_SANE_RATE = 0.2;
    private static final double MAX_SANE_RATE = 300.0;
    private static final double MAX_SANE_K = 0.5;
    private static final double LINEAR_K_EPSILON = 1e-4;

    /** Maximum single-frame upward temperature jump accepted as a genuine contiguous crossing. */
    private static final int MAX_STEP_JUMP = 5;

    /** Upper bound on stored crossings per incident (guards against pathological sensor oscillation). */
    private static final int MAX_INCIDENT_POINTS = 256;

    /** An observed upward 1-degree crossing with cumulative ambient-loss degree-hours. */
    private record Crossing(long nanos, int temp, int airTemp, double degreeHours) {}

    /** Persisted/learned baseline thermal profiles, per body. */
    private final ConcurrentMap<Body, ThermalProfile> baselineProfiles = new ConcurrentHashMap<>();

    /** Live preview of updated profile during a nontrivial incident (read concurrently). */
    private volatile Body liveProfileBody;
    private volatile ThermalProfile liveProfile;

    /* Bus-monitor-thread-only body circulation tracking. */
    private Body trackedBody;
    private long bodyActiveSinceNanos = -1;

    /* Bus-monitor-thread-only active gas-heating incident state. */
    private Body incidentBody;
    private long heaterOnSinceNanos = -1;
    private boolean warmupComplete;
    private int highestTemp;
    private int lastWaterTemp;
    private int lastAirTemp;
    private int lastSeekTemp = -1;

    /* Recorded upward crossings for the active incident, and start index of the live segment. */
    private final List<Crossing> incident = new ArrayList<>();
    private int segmentStart;

    /* Current published ETA (rounded to nearest minute) and stale-expiry flag. */
    private Instant currentEstimate;
    private boolean estimateExpired;

    HeatingEstimator(Map<Body, ThermalProfile> initialProfiles) {
        baselineProfiles.putAll(initialProfiles);
    }

    /** {@return the current estimated thermal profile for {@code body}} */
    Optional<ThermalProfile> thermalProfile(Body body) {
        Objects.requireNonNull(body, "Body must not be null.");
        if (body == liveProfileBody) {
            ThermalProfile live = liveProfile;
            if (live != null)
                return Optional.of(live);
        }
        return Optional.ofNullable(baselineProfiles.get(body));
    }

    /**
     * Updates state from a {@code SystemStatus} message and returns the resulting setpoint ETA.
     *
     * @param activeBody the currently active body, or {@code null} if inactive
     * @param gasHeaterOn whether the gas heater is currently firing for {@code activeBody}
     * @param waterTemp current water temperature in degrees
     * @param airTemp current ambient air temperature in degrees
     * @param seekTemp current seek temperature for {@code activeBody}, or {@code -1} if unknown
     * @param nowNanos monotonic timestamp from {@link System#nanoTime()}
     * @param nowInstant wall-clock timestamp from {@link Instant#now()}
     */
    Optional<Instant> update(Body activeBody, boolean gasHeaterOn, int waterTemp, int airTemp,
            int seekTemp, long nowNanos, Instant nowInstant) {
        if (activeBody != trackedBody) {
            endIncident();
            trackedBody = activeBody;
            bodyActiveSinceNanos = (activeBody != null) ? nowNanos : -1;
        }
        if (activeBody == null || !gasHeaterOn || (seekTemp >= 0 && waterTemp >= seekTemp)) {
            endIncident();
            return Optional.empty();
        }
        if (incidentBody == null && seekTemp >= 0 && seekTemp - waterTemp < MIN_INCIDENT_DELTA)
            return Optional.empty();

        lastWaterTemp = waterTemp;
        lastAirTemp = airTemp;
        boolean seekChanged = (seekTemp >= 0 && seekTemp != lastSeekTemp);
        if (seekTemp >= 0)
            lastSeekTemp = seekTemp;

        if (incidentBody == null) {
            incidentBody = activeBody;
            heaterOnSinceNanos = nowNanos;
            warmupComplete = false;
            incident.clear();
            segmentStart = 0;
            currentEstimate = null;
            estimateExpired = false;
        }

        boolean settled = (nowNanos - bodyActiveSinceNanos >= BODY_SETTLE_NANOS);
        boolean crossedUp = false;

        if (settled && nowNanos - heaterOnSinceNanos >= HEATER_WARMUP_NANOS) {
            if (!warmupComplete) {
                warmupComplete = true;
                highestTemp = waterTemp;
            } else if (waterTemp > highestTemp) {
                int jump = waterTemp - highestTemp;
                highestTemp = waterTemp;
                if (jump <= MAX_STEP_JUMP) {
                    recordCrossing(nowNanos, waterTemp, airTemp);
                    crossedUp = true;
                    estimateExpired = false;
                } else {
                    // Large discontinuity (e.g., host sleep): flush the live sliding window so
                    // subsequent crossings don't mix pre-gap and post-gap timestamps.
                    segmentStart = incident.size();
                    crossedUp = true;
                    estimateExpired = false;
                }
            }
        }

        if (seekChanged)
            estimateExpired = false;

        if (currentEstimate != null && !crossedUp && !seekChanged && nowInstant.isAfter(currentEstimate)) {
            currentEstimate = null;
            estimateExpired = true;
        }

        if (settled && lastSeekTemp >= 0 && !estimateExpired
                && (crossedUp || seekChanged || currentEstimate == null)) {
            if (currentEstimate == null && incident.isEmpty()
                    && lastSeekTemp - waterTemp < MIN_INCIDENT_DELTA) {
                endIncident();
                return Optional.empty();
            }
            recomputeEstimate(nowInstant);
        }

        return Optional.ofNullable(currentEstimate);
    }

    /** Updates the ETA if the active body's seek temperature changed via {@code HeatStatus}. */
    Optional<Instant> updateSeekTemp(int seekTemp, long nowNanos, Instant nowInstant) {
        if (incidentBody == null || seekTemp < 0)
            return Optional.ofNullable(currentEstimate);
        if (lastWaterTemp >= seekTemp) {
            endIncident();
            return Optional.empty();
        }
        if (seekTemp != lastSeekTemp) {
            lastSeekTemp = seekTemp;
            if (currentEstimate == null && incident.isEmpty()
                    && lastSeekTemp - lastWaterTemp < MIN_INCIDENT_DELTA) {
                endIncident();
                return Optional.empty();
            }
            estimateExpired = false;
            if (nowNanos - bodyActiveSinceNanos >= BODY_SETTLE_NANOS
                    && (currentEstimate != null || baselineProfiles.containsKey(incidentBody)
                            || segmentSize() >= MIN_LIVE_POINTS))
                recomputeEstimate(nowInstant);
        }
        return Optional.ofNullable(currentEstimate);
    }

    /** Resets any in-progress incident (e.g., if the bus becomes unreachable). */
    void resetIncident() {
        endIncident();
        trackedBody = null;
        bodyActiveSinceNanos = -1;
    }

    private void recordCrossing(long nowNanos, int temp, int airTemp) {
        if (incident.size() >= MAX_INCIDENT_POINTS)
            return;
        double z = 0.0;
        if (!incident.isEmpty()) {
            Crossing prev = incident.getLast();
            double dtHours = (nowNanos - prev.nanos()) / NANOS_PER_HOUR;
            double dTPrev = Math.max(0.0, prev.temp() - prev.airTemp());
            double dTCur = Math.max(0.0, temp - airTemp);
            z = prev.degreeHours() + 0.5 * (dTPrev + dTCur) * dtHours;
        }
        incident.add(new Crossing(nowNanos, temp, airTemp, z));

        if (incident.size() >= MIN_LEARN_POINTS) {
            ThermalProfile updated = computeUpdatedBaseline();
            if (updated != null) {
                liveProfile = updated;
                liveProfileBody = incidentBody;
            }
        }
    }

    private int segmentSize() {
        return incident.size() - segmentStart;
    }

    private int incidentSpan() {
        return incident.isEmpty() ? 0 : incident.getLast().temp() - incident.getFirst().temp();
    }

    /**
     * Fits {@code (R0, k)} jointly over the full incident via two-pass mean-centered 2D OLS on
     * {@code (T_i - T_0) = a + R0 * (t_i - t_0) - k * (z_i - z_0)}. Returns {@code null} if the
     * temperature span is too narrow, the design matrix is near-singular, or the fitted parameters
     * fall outside physically plausible bounds.
     */
    private ThermalProfile fitIncident2D() {
        int n = incident.size();
        if (n < MIN_LEARN_POINTS || incidentSpan() < MIN_K_SPAN)
            return null;

        Crossing first = incident.getFirst();
        double mx = 0, mz = 0, my = 0;
        for (Crossing c : incident) {
            mx += (c.nanos() - first.nanos()) / NANOS_PER_HOUR;
            mz += c.degreeHours() - first.degreeHours();
            my += c.temp() - first.temp();
        }
        mx /= n;
        mz /= n;
        my /= n;

        double sxx = 0, szz = 0, sxz = 0, sxy = 0, szy = 0;
        for (Crossing c : incident) {
            double dx = (c.nanos() - first.nanos()) / NANOS_PER_HOUR - mx;
            double dz = (c.degreeHours() - first.degreeHours()) - mz;
            double dy = (c.temp() - first.temp()) - my;
            sxx += dx * dx;
            szz += dz * dz;
            sxz += dx * dz;
            sxy += dx * dy;
            szy += dz * dy;
        }
        double det = sxx * szz - sxz * sxz;
        if (det <= 1e-12)
            return null;

        double r0 = (szz * sxy - sxz * szy) / det;
        double k = -(sxx * szy - sxz * sxy) / det;
        if (!Double.isFinite(r0) || !Double.isFinite(k))
            return null;
        if (k < 0.0) {
            // Non-physical negative cooling: clamp k = 0 and refit linear R0.
            k = 0.0;
            r0 = (sxx > 1e-12) ? (sxy / sxx) : Double.NaN;
        } else if (k > MAX_SANE_K) {
            return null;
        }
        return isSaneRate(r0) ? new ThermalProfile(r0, k) : null;
    }

    /**
     * Fits gross heating rate {@code R0} via 1D OLS of loss-compensated temperature
     * {@code (T_i - T_0) + k * (z_i - z_0)} against time over {@code incident[from..toExclusive)}.
     * When {@code k == 0}, this reduces to plain linear OLS of temperature against time.
     */
    private double fitCompensatedR0(int from, int toExclusive, double k) {
        int n = toExclusive - from;
        if (n < MIN_LIVE_POINTS)
            return Double.NaN;

        Crossing first = incident.get(from);
        double sx = 0, sy = 0, sxx = 0, sxy = 0;
        for (int i = from; i < toExclusive; i++) {
            Crossing c = incident.get(i);
            double x = (c.nanos() - first.nanos()) / NANOS_PER_HOUR;
            double y = (c.temp() - first.temp()) + k * (c.degreeHours() - first.degreeHours());
            sx += x;
            sy += y;
            sxx += x * x;
            sxy += x * y;
        }
        double denom = n * sxx - sx * sx;
        if (denom <= 1e-12)
            return Double.NaN;
        double r0 = (n * sxy - sx * sy) / denom;
        return isSaneRate(r0) ? r0 : Double.NaN;
    }

    /**
     * Returns the cooling coefficient {@code k} to use for live sliding-window estimation: starts
     * at the prior's {@code k} (or {@code 0} when cold-starting) and smoothly blends in the live
     * full-incident 2D fit once the incident spans at least {@value #MIN_K_SPAN} degrees.
     */
    private double effectiveLiveK(ThermalProfile prior) {
        ThermalProfile fit = fitIncident2D();
        if (prior == null || prior.coolingRate() == 0.0)
            return (fit != null) ? fit.coolingRate() : 0.0;
        if (fit == null)
            return prior.coolingRate();
        double w = Math.min(MAX_LIVE_K_WEIGHT, (incidentSpan() - MIN_K_SPAN) / K_BLEND_SPAN);
        return w * fit.coolingRate() + (1.0 - w) * prior.coolingRate();
    }

    /**
     * Computes remaining hours to reach {@code seekTemp} from {@code waterTemp} under Newton's law
     * of cooling, returning {@code NaN} if the model predicts an asymptote at or below setpoint.
     */
    private static double remainingHours(int waterTemp, int seekTemp, int airTemp, double r0, double k) {
        double dTNow = Math.max(0.0, waterTemp - airTemp);
        double dTSeek = Math.max(0.0, seekTemp - airTemp);
        if (k < LINEAR_K_EPSILON || dTSeek <= dTNow)
            return (seekTemp - waterTemp) / r0;
        double rNow = r0 - k * dTNow;
        double rSeek = r0 - k * dTSeek;
        if (rNow < MIN_SANE_RATE || rSeek < MIN_SANE_RATE)
            return Double.NaN;
        return Math.log(rNow / rSeek) / k;
    }

    private void recomputeEstimate(Instant nowInstant) {
        if (lastWaterTemp >= lastSeekTemp) {
            currentEstimate = null;
            return;
        }
        ThermalProfile prior = baselineProfiles.get(incidentBody);

        // 1. Live sliding-window remaining time (coupled: window R0 fitted with the same liveK).
        double liveRemHours = Double.NaN;
        int segSz = segmentSize();
        if (segSz >= MIN_LIVE_POINTS) {
            int winFrom = Math.max(segmentStart, incident.size() - WINDOW_SIZE);
            double liveK = effectiveLiveK(prior);
            double liveR0 = fitCompensatedR0(winFrom, incident.size(), liveK);
            if (!Double.isNaN(liveR0))
                liveRemHours = remainingHours(lastWaterTemp, lastSeekTemp, lastAirTemp, liveR0, liveK);
            if (Double.isNaN(liveRemHours)) {
                // Asymptote fallback: plain linear sliding-window OLS.
                double linearRate = fitCompensatedR0(winFrom, incident.size(), 0.0);
                if (!Double.isNaN(linearRate))
                    liveRemHours = (lastSeekTemp - lastWaterTemp) / linearRate;
            }
        }

        // 2. Prior remaining time (coupled: prior R0 paired strictly with prior k).
        double priorRemHours = (prior != null)
                ? remainingHours(lastWaterTemp, lastSeekTemp, lastAirTemp,
                        prior.heatingRate(), prior.coolingRate())
                : Double.NaN;

        // 3. Blend remaining-time estimates linearly over the first BLEND_DEGREES of the segment.
        double remHours;
        if (Double.isNaN(liveRemHours)) {
            remHours = priorRemHours;
        } else if (Double.isNaN(priorRemHours)) {
            remHours = liveRemHours;
        } else {
            double weight = Math.min(1.0, (segSz - 1) / BLEND_DEGREES);
            remHours = weight * liveRemHours + (1.0 - weight) * priorRemHours;
        }

        if (!Double.isFinite(remHours) || remHours <= 0) {
            currentEstimate = null;
            return;
        }
        long remainingSeconds = Math.round(remHours * 3600.0);
        currentEstimate = nowInstant.plusSeconds(remainingSeconds)
                .plusSeconds(30)
                .truncatedTo(ChronoUnit.MINUTES);
    }

    /**
     * Computes the updated baseline profile for {@code incidentBody} by blending the full-incident
     * fit into any existing prior via EWMA. On wide ramps ({@code >= MIN_K_SPAN}), both {@code R0}
     * and {@code k} are updated; on narrower ramps, {@code k} is preserved and only {@code R0} is
     * refitted and updated.
     */
    private ThermalProfile computeUpdatedBaseline() {
        ThermalProfile prior = baselineProfiles.get(incidentBody);
        ThermalProfile fit2D = fitIncident2D();
        if (fit2D != null) {
            if (prior == null)
                return fit2D;
            double newR0 = EWMA_ALPHA * fit2D.heatingRate() + (1.0 - EWMA_ALPHA) * prior.heatingRate();
            double newK = (prior.coolingRate() == 0.0)
                    ? fit2D.coolingRate()
                    : EWMA_ALPHA * fit2D.coolingRate() + (1.0 - EWMA_ALPHA) * prior.coolingRate();
            return new ThermalProfile(newR0, newK);
        }

        double k = (prior != null) ? prior.coolingRate() : 0.0;
        double r0 = fitCompensatedR0(0, incident.size(), k);
        if (Double.isNaN(r0))
            return null;
        double newR0 = (prior != null) ? (EWMA_ALPHA * r0 + (1.0 - EWMA_ALPHA) * prior.heatingRate()) : r0;
        return new ThermalProfile(newR0, k);
    }

    private void endIncident() {
        if (incidentBody != null && incident.size() >= MIN_LEARN_POINTS) {
            ThermalProfile updated = computeUpdatedBaseline();
            if (updated != null)
                baselineProfiles.put(incidentBody, updated);
        }
        liveProfile = null;
        liveProfileBody = null;
        incidentBody = null;
        heaterOnSinceNanos = -1;
        warmupComplete = false;
        incident.clear();
        segmentStart = 0;
        lastSeekTemp = -1;
        currentEstimate = null;
        estimateExpired = false;
    }

    private static boolean isSaneRate(double rate) {
        return Double.isFinite(rate) && rate >= MIN_SANE_RATE && rate <= MAX_SANE_RATE;
    }
}
