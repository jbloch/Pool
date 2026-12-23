/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;

/**
 * Estimates when the currently heated body of water will reach its seek temperature using online
 * linear regression over upward 1-degree threshold crossings, optionally seeded with and blended
 * against prior heating rates per {@link Body}. Live ETAs use a sliding window of recent crossings
 * so the estimate adapts to startup anomalies and cooling slowdown as the water warms; learned
 * per-body baseline rates use the full-incident slope.
 *
 * <p>All mutating methods are called exclusively on {@link PoolController}'s bus-monitor thread;
 * {@link #heatingRate(Body)} is safe for concurrent access from any thread.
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

    /** Maximum number of recent upward crossings used for live ETA regression. */
    private static final int WINDOW_SIZE = 8;

    /** Minimum upward crossings (first crossing + 5° rise) before learning/updating body rate. */
    private static final int MIN_LEARN_POINTS = 6;

    /** Degrees of rise over which live slope weight ramps linearly from 0 to 1 against a prior. */
    private static final double BLEND_DEGREES = 6.0;

    /** Weight given to a new incident rate when updating a body's EWMA (exponentially weighted moving average). */
    private static final double EWMA_ALPHA = 0.7;

    /** Plausible physical bounds on heating rate (degrees per hour). */
    private static final double MIN_SANE_RATE = 0.2;
    private static final double MAX_SANE_RATE = 300.0;

    /** Maximum single-frame upward temperature jump accepted as a genuine crossing. */
    private static final int MAX_STEP_JUMP = 5;

    /** Persisted/learned baseline heating rates in degrees per hour, per body. */
    private final ConcurrentMap<Body, Double> baselineRates = new ConcurrentHashMap<>();

    /** Live preview of updated rate during a nontrivial incident (read concurrently). */
    private volatile Body liveRateBody;
    private volatile double liveRate = Double.NaN;

    /* Bus-monitor-thread-only body circulation tracking. */
    private Body trackedBody;
    private long bodyActiveSinceNanos = -1;

    /* Bus-monitor-thread-only active gas-heating incident state. */
    private Body incidentBody;
    private long heaterOnSinceNanos = -1;
    private boolean warmupComplete;
    private int highestTemp;
    private int lastWaterTemp;
    private int lastSeekTemp = -1;

    /* Shifted full-incident OLS accumulators (x = hours since baseNanos, y = degrees above baseTemp). */
    private long baseNanos;
    private int baseTemp;
    private int pointCount;
    private double sumX, sumY, sumXX, sumXY;

    /* Sliding window of the most recent WINDOW_SIZE upward crossings for live ETA slope. */
    private final long[] windowNanos = new long[WINDOW_SIZE];
    private final int[] windowTemps = new int[WINDOW_SIZE];

    /* Current published ETA (rounded to nearest minute) and stale-expiry flag. */
    private Instant currentEstimate;
    private boolean estimateExpired;

    HeatingEstimator(Map<Body, Double> initialRates) {
        baselineRates.putAll(initialRates);
    }

    /** {@return the current estimated heating rate for {@code body} in degrees per hour} */
    OptionalDouble heatingRate(Body body) {
        Objects.requireNonNull(body, "Body must not be null.");
        if (body == liveRateBody) {
            double live = liveRate;
            if (!Double.isNaN(live))
                return OptionalDouble.of(live);
        }
        Double rate = baselineRates.get(body);
        return rate != null ? OptionalDouble.of(rate) : OptionalDouble.empty();
    }

    /**
     * Updates state from a {@code SystemStatus} message and returns the resulting setpoint ETA.
     *
     * @param activeBody the currently active body, or {@code null} if inactive
     * @param gasHeaterOn whether the gas heater is currently firing for {@code activeBody}
     * @param waterTemp current water temperature in degrees
     * @param seekTemp current seek temperature for {@code activeBody}, or {@code -1} if unknown
     * @param nowNanos monotonic timestamp from {@link System#nanoTime()}
     * @param nowInstant wall-clock timestamp from {@link Instant#now()}
     */
    Optional<Instant> update(Body activeBody, boolean gasHeaterOn, int waterTemp, int seekTemp,
            long nowNanos, Instant nowInstant) {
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
        boolean seekChanged = (seekTemp >= 0 && seekTemp != lastSeekTemp);
        if (seekTemp >= 0)
            lastSeekTemp = seekTemp;

        if (incidentBody == null) {
            incidentBody = activeBody;
            heaterOnSinceNanos = nowNanos;
            warmupComplete = false;
            pointCount = 0;
            sumX = sumY = sumXX = sumXY = 0;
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
                    recordCrossing(nowNanos, waterTemp);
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
            if (currentEstimate == null && pointCount == 0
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
            if (currentEstimate == null && pointCount == 0
                    && lastSeekTemp - lastWaterTemp < MIN_INCIDENT_DELTA) {
                endIncident();
                return Optional.empty();
            }
            estimateExpired = false;
            if (nowNanos - bodyActiveSinceNanos >= BODY_SETTLE_NANOS
                    && (currentEstimate != null || baselineRates.containsKey(incidentBody)
                            || !Double.isNaN(windowSlope())))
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

    private void recordCrossing(long nowNanos, int temp) {
        int slot = pointCount % WINDOW_SIZE;
        windowNanos[slot] = nowNanos;
        windowTemps[slot] = temp;
        if (pointCount == 0) {
            baseNanos = nowNanos;
            baseTemp = temp;
            pointCount = 1;
            return;
        }
        double x = (nowNanos - baseNanos) / NANOS_PER_HOUR;
        double y = temp - baseTemp;
        pointCount++;
        sumX += x;
        sumY += y;
        sumXX += x * x;
        sumXY += x * y;

        if (pointCount >= MIN_LEARN_POINTS) {
            double learned = incidentSlope();
            if (!Double.isNaN(learned)) {
                Double prior = baselineRates.get(incidentBody);
                liveRate = (prior != null) ? (EWMA_ALPHA * learned + (1.0 - EWMA_ALPHA) * prior) : learned;
                liveRateBody = incidentBody;
            }
        }
    }

    /** {@return the OLS slope over the most recent {@code WINDOW_SIZE} crossings, or NaN} */
    private double windowSlope() {
        if (pointCount < MIN_LIVE_POINTS)
            return Double.NaN;
        int n = Math.min(pointCount, WINDOW_SIZE);
        int oldest = (pointCount <= WINDOW_SIZE) ? 0 : (pointCount % WINDOW_SIZE);
        long t0 = windowNanos[oldest];
        int temp0 = windowTemps[oldest];
        double sx = 0, sy = 0, sxx = 0, sxy = 0;
        for (int i = 0; i < n; i++) {
            int idx = (oldest + i) % WINDOW_SIZE;
            double x = (windowNanos[idx] - t0) / NANOS_PER_HOUR;
            double y = windowTemps[idx] - temp0;
            sx += x;
            sy += y;
            sxx += x * x;
            sxy += x * y;
        }
        return saneSlope(n, sx, sy, sxx, sxy);
    }

    /** {@return the OLS slope over the entire incident, or NaN} */
    private double incidentSlope() {
        if (pointCount < MIN_LIVE_POINTS)
            return Double.NaN;
        return saneSlope(pointCount, sumX, sumY, sumXX, sumXY);
    }

    private static double saneSlope(int n, double sx, double sy, double sxx, double sxy) {
        double denom = n * sxx - sx * sx;
        if (denom <= 0)
            return Double.NaN;
        double slope = (n * sxy - sx * sy) / denom;
        return (Double.isFinite(slope) && slope >= MIN_SANE_RATE && slope <= MAX_SANE_RATE)
                ? slope : Double.NaN;
    }

    private double effectiveRate() {
        Double prior = baselineRates.get(incidentBody);
        double live = windowSlope();
        if (Double.isNaN(live))
            return (prior != null) ? prior : Double.NaN;
        if (prior == null)
            return live;
        double weight = Math.min(1.0, (pointCount - 1) / BLEND_DEGREES);
        return weight * live + (1.0 - weight) * prior;
    }

    private void recomputeEstimate(Instant nowInstant) {
        double rate = effectiveRate();
        if (Double.isNaN(rate) || lastWaterTemp >= lastSeekTemp) {
            currentEstimate = null;
            return;
        }
        long remainingSeconds = Math.round(((lastSeekTemp - lastWaterTemp) / rate) * 3600.0);
        currentEstimate = nowInstant.plusSeconds(remainingSeconds)
                .plusSeconds(30)
                .truncatedTo(ChronoUnit.MINUTES);
    }

    private void endIncident() {
        if (incidentBody != null && pointCount >= MIN_LEARN_POINTS) {
            double learned = incidentSlope();
            if (!Double.isNaN(learned)) {
                Double prior = baselineRates.get(incidentBody);
                double updated = (prior != null) ? (EWMA_ALPHA * learned + (1.0 - EWMA_ALPHA) * prior) : learned;
                baselineRates.put(incidentBody, updated);
            }
        }
        liveRate = Double.NaN;
        liveRateBody = null;
        incidentBody = null;
        heaterOnSinceNanos = -1;
        warmupComplete = false;
        pointCount = 0;
        lastSeekTemp = -1;
        currentEstimate = null;
        estimateExpired = false;
    }
}
