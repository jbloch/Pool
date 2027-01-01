/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

import java.io.Closeable;
import java.io.IOException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

import us.bloch.pool.hardware.*;
import us.bloch.pool.hardware.PentairBus.Circuit;
import us.bloch.pool.hardware.PentairBus.CircuitPowerState;

/**
 * A programmatic interface to a swimming pool system. This class was designed to work atop the
 * {@link PentairBus} class (specifically a SunTouch controller with a variable-speed pump, heater,
 * and salt chlorine generator), but could theoretically be ported to other systems. Instances are
 * obtained via {@link #open()}, {@link #open(String)}, {@link #builder()}, or
 * {@link #builder(String)}.
 *
 * <p>Instances of this class automatically keep the pool controller's clock synchronized with
 * local time (including daylight saving time transitions). Features supported by the installation
 * (along with human-readable names and active-only constraints) may be declared via
 * {@link Builder#feature(Feature, String)} and {@link Builder#activeOnlyFeature(Feature, String)}.
 * For active-only features, this controller both rejects attempts to turn them on while the pool
 * is inactive and proactively turns them off if they remain active after the pool and spa shut
 * off. If a {@link ChlorinatorPolicy} is configured via
 * {@link Builder#chlorinatorPolicy(ChlorinatorPolicy)}, this controller automatically adjusts the
 * pool's chlorinator output once per day based on the stabilized pool water temperature.
 *
 * <p>This class is thread-safe.
 *
 * @author Josh Bloch
 */
public class PoolController implements Closeable {
    /** The serial port name or descriptor for the underlying bus. */
    private final String portName;

    /** The Pentair bus encapsulated by this pool controller. */
    private final PentairBus bus;

    /** Supported features mapped to their display names, in configuration order. */
    private final Map<Feature, String> features;

    /** Features that may not be active when both pool and spa are off, in configuration order. */
    private final Set<Feature> activeOnlyFeatures;

    /** Policy for automatic daily pool chlorinator adjustment, or {@code null} if disabled. */
    private final ChlorinatorPolicy chlorinatorPolicy;

    /** Tracks active gas-heating incidents and learned per-body heating rates. */
    private final HeatingEstimator heatingEstimator;

    /** Daemon thread monitoring the bus for incoming messages and generating status events. */
    private final Thread busMonitor;

    /** Whether this pool controller has been closed. */
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Fair binary semaphore serializing read-modify-write updates to heat configuration. */
    private final Semaphore heatConfigPermit = new Semaphore(1, true);

    /** Fair binary semaphore serializing read-modify-write updates to chlorinator configuration. */
    private final Semaphore chlorinatorConfigPermit = new Semaphore(1, true);

    /** Number of seconds we attempt to get a message from bus before we declare pool unreachable */
    private static final long REACHABILITY_TIMEOUT = 10;

    /*
     * These variables represent the most recent values of their respective attributes. They are
     * maintained by our bus monitor thread on the basis of messages received on the Pentair bus,
     * and used to generate pool status updates. Other threads may not read these variables:
     * they are not synchronized in any way.
     */
    private LocalTime time;
    private int airTemp;
    private int waterTemp;
    private boolean heaterOn;
    @SuppressWarnings("OptionalUsedAsFieldOrParameterType")
    private Optional<Instant> estimatedSetpointTime = Optional.empty();
    private Body activeBody;
    private Set<Feature> activeFeatures;
    private Set<SystemCondition> conditions;
    private int poolSeekTemp;
    private int spaSeekTemp;
    private HeatSource poolHeatSource;
    private HeatSource spaHeatSource;
    private PumpStatus pumpStatus;
    @SuppressWarnings("OptionalUsedAsFieldOrParameterType")
    private Optional<ChlorinatorStatus> chlorinatorStatus = Optional.empty();

    /**
     * A list of the subscriptions to this pool controller. Each change in the status of the pool
     * will be forwarded to each subscriber. The subscriptions are implemented atop unbounded
     * blocking queues, so that each subscriber can consume the notifications at any rate without
     * interfering with other subscribers. Similarly, this protects our message bus monitor thread (which
     * translates bus messages into pool status change events).
     */
    private final List<Subscription> subscriptions = new CopyOnWriteArrayList<>();

    /** Daemon threads delivering status updates to listeners registered via {@link #addStatusListener}. */
    private final Set<Thread> listenerThreads = ConcurrentHashMap.newKeySet();

    /**
     * Opens a {@code PoolController} with default settings on the sole serial port present on the
     * system. Equivalent to {@code PoolController.builder().build()}.
     *
     * @return a new {@code PoolController} connected to the sole serial port
     * @throws IOException if the system does not have exactly one serial port, or if attempting to
     *         create a {@code PentairBus} on that port fails
     */
    public static PoolController open() throws IOException {
        return builder().build();
    }

    /**
     * Opens a {@code PoolController} with default settings for the pool system whose bus is on the
     * named serial port. Equivalent to {@code PoolController.builder(portName).build()}.
     *
     * <p>Opening an instance of this class encapsulates an instance of {@link PentairBus}, which
     * starts a daemon thread to monitor the bus for incoming traffic (and possibly a few other
     * daemon threads). Attempting to use multiple concurrent instances of this class atop the same
     * serial port, whether in a single process or multiple processes, will yield undefined results.
     *
     * @param portName the system port name or descriptor for the serial port
     * @return a new {@code PoolController} connected to the named serial port
     * @throws NullPointerException if {@code portName} is null
     * @throws IOException if attempting to create a {@code PentairBus} on the named port fails
     */
    public static PoolController open(String portName) throws IOException {
        return builder(portName).build();
    }

    /**
     * {@return a new {@link Builder} for a {@code PoolController} using the sole serial port
     * present on the system}
     */
    public static Builder builder() {
        return new Builder(null);
    }

    /**
     * {@return a new {@link Builder} for a {@code PoolController} on the named serial port}
     *
     * @param portName the system port name or descriptor for the serial port
     * @throws NullPointerException if {@code portName} is null
     */
    public static Builder builder(String portName) {
        return new Builder(Objects.requireNonNull(portName, "Port name must not be null."));
    }

    /**
     * Builder for configuring and opening a {@link PoolController}. Obtain an instance via
     * {@link PoolController#builder()} or {@link PoolController#builder(String)}.
     */
    public static final class Builder {
        private final String portName; // null means use the sole serial port on the system
        private final Map<Feature, String> features = new LinkedHashMap<>();
        private final Set<Feature> activeOnlyFeatures = new LinkedHashSet<>();
        private final Map<Body, ThermalProfile> initialThermalProfiles = new EnumMap<>(Body.class);
        private ChlorinatorPolicy chlorinatorPolicy;

        private Builder(String portName) {
            this.portName = portName;
        }

        /**
         * Declares a supported feature with the specified human-readable name that may be turned
         * on regardless of whether {@link Body#POOL} or {@link Body#SPA} is active (for example,
         * pool lights). Features are retained in declaration order.
         *
         * <p>If neither this method nor {@link #activeOnlyFeature(Feature, String)} is called,
         * the resulting {@code PoolController} supports all {@link Feature} constants under their
         * enum names, with none prohibited while inactive.
         *
         * @param feature the feature supported by this pool installation
         * @param name a non-blank human-readable name for {@code feature} (e.g., {@code "Lights"})
         * @return this builder
         * @throws NullPointerException if {@code feature} or {@code name} is null
         * @throws IllegalArgumentException if {@code name} is blank or {@code feature} was already
         *         declared on this builder
         */
        public Builder feature(Feature feature, String name) {
            return addFeature(feature, name, false);
        }

        /**
         * Declares a supported feature with the specified human-readable name that is prohibited
         * from being active while both {@link Body#POOL} and {@link Body#SPA} are off. This is
         * useful for virtual high-speed pump circuits (such as jets or a spillway) that would
         * otherwise keep the pump running when neither body is active. Features are retained in
         * declaration order.
         *
         * <p>For any active-only feature, {@link PoolController#setFeatureState} throws
         * {@link IllegalArgumentException} if a caller attempts to turn it on while the pool is
         * inactive, {@link PoolController#setBodyState} turns it off when shutting down the active
         * body, and the controller proactively turns it off on the bus if it remains active after
         * both bodies turn off (e.g., when a schedule ends or a remote button is pressed).
         *
         * @param feature the active-only feature supported by this pool installation
         * @param name a non-blank human-readable name for {@code feature} (e.g., {@code "Jets"})
         * @return this builder
         * @throws NullPointerException if {@code feature} or {@code name} is null
         * @throws IllegalArgumentException if {@code name} is blank or {@code feature} was already
         *         declared on this builder
         */
        public Builder activeOnlyFeature(Feature feature, String name) {
            return addFeature(feature, name, true);
        }

        private Builder addFeature(Feature feature, String name, boolean activeOnly) {
            Objects.requireNonNull(feature, "Feature must not be null.");
            Objects.requireNonNull(name, "Feature name must not be null.");
            if (name.isBlank())
                throw new IllegalArgumentException("Feature name must not be blank.");
            if (features.containsKey(feature))
                throw new IllegalArgumentException("Feature already configured: " + feature);
            features.put(feature, name);
            if (activeOnly)
                activeOnlyFeatures.add(feature);
            return this;
        }

        /**
         * Enables automatic daily adjustment of the pool chlorinator's output percentage according
         * to the specified policy. Each calendar day, after {@link Body#POOL} has circulated long
         * enough for the water temperature reading to stabilize, the controller invokes
         * {@code policy} with the averaged pool water temperature and updates {@link Body#POOL}'s
         * chlorinator setpoint if needed (leaving {@link Body#SPA}'s setpoint untouched).
         *
         * <p>Manual calls to {@link PoolController#setChlorinatorOutput(Body, int)} for
         * {@link Body#POOL} remain permitted and override automatic control for the rest of the
         * calendar day.
         *
         * @param policy the policy that maps stabilized pool water temperature to output percentage
         * @return this builder
         * @throws NullPointerException if {@code policy} is null
         */
        public Builder chlorinatorPolicy(ChlorinatorPolicy policy) {
            this.chlorinatorPolicy = Objects.requireNonNull(policy, "Chlorinator policy must not be null.");
            return this;
        }

        /**
         * Seeds the estimated thermal profile for the specified body of water. Providing a prior
         * profile (for example, persisted from a previous run via
         * {@link PoolController#thermalProfile(Body)}) allows
         * {@link ActivePoolStatus#estimatedSetpointTime()} to report an accurate, cooling-aware
         * estimate as soon as water temperature has stabilized, before enough live readings have
         * accumulated for regression.
         *
         * @param body the body of water
         * @param profile the initial thermal profile for {@code body}
         * @return this builder
         * @throws NullPointerException if {@code body} or {@code profile} is null
         */
        public Builder thermalProfile(Body body, ThermalProfile profile) {
            Objects.requireNonNull(body, "Body must not be null.");
            Objects.requireNonNull(profile, "Thermal profile must not be null.");
            initialThermalProfiles.put(body, profile);
            return this;
        }

        /**
         * Opens and returns a {@link PoolController} configured with this builder's settings.
         *
         * @return a new {@code PoolController}
         * @throws IOException if the serial port cannot be resolved (when no port name was
         *         specified and the system does not have exactly one serial port) or cannot be
         *         opened
         */
        public PoolController build() throws IOException {
            return new PoolController(this);
        }
    }

    private PoolController(Builder builder) throws IOException {
        Map<Feature, String> configuredFeatures = new LinkedHashMap<>();
        if (builder.features.isEmpty()) {
            for (Feature f : Feature.values())
                configuredFeatures.put(f, f.name());
        } else {
            configuredFeatures.putAll(builder.features);
        }
        features = Collections.unmodifiableMap(configuredFeatures);
        activeOnlyFeatures = builder.activeOnlyFeatures.isEmpty()
                ? Collections.emptySet()
                : Collections.unmodifiableSet(new LinkedHashSet<>(builder.activeOnlyFeatures));
        chlorinatorPolicy = builder.chlorinatorPolicy;
        heatingEstimator = new HeatingEstimator(builder.initialThermalProfiles);
        bus = (builder.portName != null) ? new PentairBus(builder.portName) : new PentairBus();
        portName = bus.portName();
        busMonitor = new Thread(() -> {
            if (closed.get())
                return;
            try (PentairBus.Subscription messages = bus.subscribe()) {
                while (!closed.get()) {
                    try {
                        Message message = messages.queue().poll(REACHABILITY_TIMEOUT, TimeUnit.SECONDS);
                        if (closed.get())
                            break;
                        processMessage(message);
                    } catch (InterruptedException e) {
                        if (!closed.get())
                            System.err.println("PoolController bus monitor ignoring unexpected thread interrupt");
                    }
                }
            } catch (IllegalStateException e) {
                if (!closed.get())
                    throw e;
            }
        }, "us.bloch.pool.PoolController message bus monitor");
        busMonitor.setDaemon(true);
        busMonitor.start();
    }

    /**
     * Closes this {@code PoolController}, stopping its background threads (including any status
     * listener threads) and closing the underlying {@link PentairBus}. Calling this method on an
     * already closed controller has no effect.
     *
     * @throws IOException if an I/O error occurs while closing the underlying bus
     */
    @Override public void close() throws IOException {
        if (!closed.compareAndSet(false, true))
            return;

        subscriptions.clear();
        synchronized (latestStatusLock) {
            latestStatusLock.notifyAll();
        }
        busMonitor.interrupt();
        Thread autoThread = autoChlorinatorThread;
        if (autoThread != null)
            autoThread.interrupt();
        for (Thread thread : listenerThreads)
            thread.interrupt();
        bus.close();
    }

    /** Minimum time between automatic clock synchronization attempts, in nanoseconds. */
    private static final long MIN_CLOCK_SYNC_INTERVAL = TimeUnit.SECONDS.toNanos(10);

    /** Timestamp (from {@link System#nanoTime()}) of the last clock synchronization attempt. */
    private long lastClockSyncNanos = System.nanoTime() - MIN_CLOCK_SYNC_INTERVAL;

    /** Minimum time between periodic chlorinator configuration polls, in nanoseconds. */
    private static final long MIN_CHLORINATOR_POLL_INTERVAL = TimeUnit.SECONDS.toNanos(30);

    /** Timestamp (from {@link System#nanoTime()}) of the last chlorinator configuration poll. */
    private long lastChlorinatorPollNanos = System.nanoTime() - MIN_CHLORINATOR_POLL_INTERVAL;

    /** Minimum time between proactive shutoff attempts for the same prohibited feature, in nanoseconds. */
    private static final long MIN_PROHIBITED_SHUTOFF_INTERVAL = TimeUnit.SECONDS.toNanos(5);

    /** Per-feature timestamp (from {@link System#nanoTime()}) of the last proactive shutoff attempt. */
    private final Map<Feature, Long> lastProhibitedShutoffNanos = new EnumMap<>(Feature.class);

    /** Minimum continuous pool circulation time before sampling water temperature for auto-chlorination. */
    private static final long POOL_TEMP_SETTLE_NANOS = TimeUnit.MINUTES.toNanos(5);

    /** Duration over which pool water temperature readings are averaged for auto-chlorination. */
    private static final long POOL_TEMP_SAMPLE_NANOS = TimeUnit.MINUTES.toNanos(3);

    /** Maximum permitted spread (max - min) in degrees across a valid temperature sample window. */
    private static final int MAX_SAMPLE_TEMP_RANGE = 2;

    /** Minimum time between failed automatic chlorinator adjustment attempts, in nanoseconds. */
    private static final long MIN_AUTO_CHLORINATOR_RETRY_INTERVAL = TimeUnit.MINUTES.toNanos(5);

    /** Most recent date of an automatic pool chlorinator update or manual pool override. */
    private volatile LocalDate lastAutoChlorinatorDate;

    /** Whether an off-thread automatic chlorinator adjustment is currently running. */
    private final AtomicBoolean autoChlorinatorInProgress = new AtomicBoolean();

    /** Currently running automatic chlorinator thread, if any, so {@link #close()} can interrupt it. */
    private volatile Thread autoChlorinatorThread;

    /* Bus-monitor-thread-only state for pool water temperature settling and averaging. */
    private long poolActiveSinceNanos = -1;
    private long sampleStartNanos = -1;
    private long sampleTempSum;
    private int sampleTempCount;
    private int sampleMinTemp;
    private int sampleMaxTemp;
    private long lastAutoChlorinatorAttemptNanos = System.nanoTime() - MIN_AUTO_CHLORINATOR_RETRY_INTERVAL;

    /**
     * Processes the given message which was received on the Pentair bus. If the message
     * represents a nontrivial state change, generates an appropriate pool status update event.
     * If the message is null, the Pentair bus is unreachable, and we act accordingly.
     */
    private void processMessage(Message msg) {
        boolean statusChanged = false;
        switch (msg) {
            case SystemStatus statusUpdate -> {
                statusChanged = processSystemStatusUpdate(statusUpdate);
                updateAutoChlorinator(statusUpdate);
                // Daisy-chain requests to avoid collisions; proactive shutoff or clock sync occasionally stands in for HeatStatusQuery
                Feature prohibitedToShutOff = nextProhibitedActiveFeature(statusUpdate);
                if (prohibitedToShutOff != null) {
                    lastProhibitedShutoffNanos.put(prohibitedToShutOff, System.nanoTime());
                    attemptToSendMessage(new CircuitStateChangeRequest(
                            prohibitedToShutOff.circuit, CircuitPowerState.OFF));
                } else if (poolHeatSource != null && needsClockSync()) {
                    lastClockSyncNanos = System.nanoTime();
                    // Round to nearest minute since ClockChangeRequest carries only hours and minutes
                    attemptToSendMessage(new ClockChangeRequest(LocalDateTime.now().plusSeconds(30)));
                } else {
                    attemptToSendMessage(HeatStatusQuery.INSTANCE);
                }
            }
            case HeatStatus heatUpdate -> {
                statusChanged = processHeatStatusUpdate(heatUpdate);
                attemptToSendMessage(Pump.StatusRequest.INSTANCE); // Daisy-chain reqs to avoid collisions
            }
            case Pump.Status pumpUpdate -> {
                statusChanged = processPumpStatusUpdate(pumpUpdate);
                if (System.nanoTime() - lastChlorinatorPollNanos >= MIN_CHLORINATOR_POLL_INTERVAL) {
                    lastChlorinatorPollNanos = System.nanoTime();
                    attemptToSendMessage(Chlorinator.StatusQuery.INSTANCE);
                }
            }
            case Chlorinator.Status cfgUpdate -> statusChanged = processChlorinatorConfigUpdate(cfgUpdate);
            case Chlorinator.OutputChangeResponse cellStatus ->
                    statusChanged = processDirectChlorinatorStatusUpdate(cellStatus);
            case null -> {
                heatingEstimator.resetIncident();
                estimatedSetpointTime = Optional.empty();
                if (!(latestStatus instanceof UnreachablePoolStatus)) { // Never issue two in sequence
                    if (latestStatus == null) // We've never heard from the pool controller before
                        generateEvent(new UnreachablePoolStatus());
                    else // We were running along just fine, and the pool controller just became unreachable
                        generateEvent(new UnreachablePoolStatus(
                                LocalDateTime.now().minusSeconds(REACHABILITY_TIMEOUT)));
                }
                return;
            }
            default -> { } // Ignore unrecognized messages
        }

        // If msg indicated a status change (or recovery from unreachability), and we've received initial system, heat, and pump status...
        if ((statusChanged || (msg instanceof SystemStatus && latestStatus instanceof UnreachablePoolStatus))
                && (activeFeatures != null) && (poolHeatSource != null) && (pumpStatus != null)) {
            // ...generate an appropriate status change event
            if (activeBody == null) {
                generateEvent(new InactivePoolStatus(time, activeFeatures, conditions, airTemp,
                        poolSeekTemp, spaSeekTemp, poolHeatSource, spaHeatSource,
                        pumpStatus, chlorinatorStatus));
            } else {
                generateEvent(new ActivePoolStatus(time, activeFeatures, conditions, activeBody,
                        airTemp, waterTemp, heaterOn, estimatedSetpointTime, poolSeekTemp, spaSeekTemp,
                        poolHeatSource, spaHeatSource, pumpStatus, chlorinatorStatus));
            }
        }
    }

    /**
     * Returns a prohibited feature that is currently active while both bodies are off and due for
     * a proactive shutoff command, or {@code null} if none. Skipped in Service mode (where the
     * controller ignores remote commands) and during Freeze Protection.
     */
    private Feature nextProhibitedActiveFeature(SystemStatus statusUpdate) {
        if (activeOnlyFeatures.isEmpty() || activeBody != null
                || statusUpdate.serviceMode || statusUpdate.freezeProtection)
            return null;

        long now = System.nanoTime();
        for (Feature f : activeOnlyFeatures) {
            if (activeFeatures.contains(f)) {
                Long last = lastProhibitedShutoffNanos.get(f);
                if (last == null || now - last >= MIN_PROHIBITED_SHUTOFF_INTERVAL)
                    return f;
            }
        }
        return null;
    }

    /**
     * Advances the pool water temperature settle/average state machine and triggers an off-thread
     * automatic chlorinator update once per calendar day after the reading has stabilized.
     */
    private void updateAutoChlorinator(SystemStatus statusUpdate) {
        if (chlorinatorPolicy == null || chlorinatorStatus.isEmpty())
            return;
        if (activeBody != Body.POOL) {
            poolActiveSinceNanos = sampleStartNanos = -1;
            return;
        }

        long now = System.nanoTime();
        if (poolActiveSinceNanos < 0) {
            poolActiveSinceNanos = now;
            sampleStartNanos = -1;
            return;
        }

        LocalDate today = LocalDate.now();
        if (today.equals(lastAutoChlorinatorDate) || statusUpdate.serviceMode || autoChlorinatorInProgress.get()) {
            sampleStartNanos = -1;
            return;
        }
        if (now - poolActiveSinceNanos < POOL_TEMP_SETTLE_NANOS
                || now - lastAutoChlorinatorAttemptNanos < MIN_AUTO_CHLORINATOR_RETRY_INTERVAL)
            return;

        if (sampleStartNanos < 0) {
            sampleStartNanos = now;
            sampleTempCount = 1;
            sampleTempSum = sampleMinTemp = waterTemp;
            return;
        }

        sampleTempSum += waterTemp;
        sampleTempCount++;
        if (waterTemp < sampleMinTemp)
            sampleMinTemp = waterTemp;
        if (waterTemp > sampleMaxTemp)
            sampleMaxTemp = waterTemp;
        if (sampleMaxTemp - sampleMinTemp > MAX_SAMPLE_TEMP_RANGE) {
            sampleStartNanos = -1; // Temperature still settling or sensor noisy; restart sample window
            return;
        }
        if (now - sampleStartNanos < POOL_TEMP_SAMPLE_NANOS)
            return;

        int avgTemp = (int) Math.round((double) sampleTempSum / sampleTempCount);
        sampleStartNanos = -1;
        int minSane = statusUpdate.celsius ? 2 : 35;
        int maxSane = statusUpdate.celsius ? 46 : 115;
        if (avgTemp < minSane || avgTemp > maxSane)
            return;

        lastAutoChlorinatorAttemptNanos = now;
        launchAutoChlorinatorUpdate(avgTemp, today);
    }

    /** Runs the configured {@link ChlorinatorPolicy} and bus update on a short-lived daemon thread. */
    private void launchAutoChlorinatorUpdate(int avgTemp, LocalDate date) {
        if (!autoChlorinatorInProgress.compareAndSet(false, true))
            return;
        Thread thread = new Thread(() -> {
            try {
                applyAutoChlorinatorOutput(avgTemp, date);
            } finally {
                autoChlorinatorThread = null;
                autoChlorinatorInProgress.set(false);
            }
        }, "us.bloch.pool.PoolController auto-chlorinator");
        thread.setDaemon(true);
        autoChlorinatorThread = thread;
        if (closed.get()) {
            autoChlorinatorThread = null;
            autoChlorinatorInProgress.set(false);
            return;
        }
        thread.start();
        if (closed.get())
            thread.interrupt();
    }

    /** Invokes {@link #chlorinatorPolicy} and applies the resulting pool setpoint if it differs. */
    private void applyAutoChlorinatorOutput(int avgTemp, LocalDate date) {
        int target;
        try {
            target = chlorinatorPolicy.outputPercent(avgTemp);
        } catch (RuntimeException e) {
            System.err.printf("ChlorinatorPolicy threw an exception for water temp %d°: %s%n", avgTemp, e);
            return;
        }
        if (target < 0 || target > 100) {
            System.err.printf("ChlorinatorPolicy returned out-of-range output %d%% for water temp %d°%n",
                    target, avgTemp);
            return;
        }

        try {
            chlorinatorConfigPermit.acquire();
            try {
                if (closed.get() || date.equals(lastAutoChlorinatorDate))
                    return;
                Chlorinator.Status config = bus.rpc(Chlorinator.StatusQuery.INSTANCE);
                if (!config.enabled)
                    return;
                if (config.poolSetpoint != target) {
                    bus.rpc(new Chlorinator.ConfigurationChangeRequest(
                            target, config.spaSetpoint, config.superChlorHours));
                    attemptToSendMessage(Chlorinator.StatusQuery.INSTANCE);
                }
                lastAutoChlorinatorDate = date;
            } finally {
                chlorinatorConfigPermit.release();
            }
        } catch (InterruptedException ignored) {
            // Controller closed or thread interrupted; exit cleanly
        } catch (IOException e) {
            if (!closed.get())
                System.err.printf("Error %s occurred when automatically setting chlorinator output to %d%%%n",
                        e, target);
        }
    }

    /**
     * Returns true if the controller's clock differs from local time by more than one minute and
     * minimum period since the last synchronization attempt has elapsed.
     */
    private boolean needsClockSync() {
        if (System.nanoTime() - lastClockSyncNanos < MIN_CLOCK_SYNC_INTERVAL)
            return false;

        LocalTime now = LocalTime.now();
        int ctrlMinutes = time.getHour() * 60 + time.getMinute();
        int nowMinutes = now.getHour() * 60 + now.getMinute();
        int diff = Math.abs(ctrlMinutes - nowMinutes);
        return Math.min(diff, 24 * 60 - diff) > 1;
    }

    /**
     * Processes the given system status update and returns true if the update represents a state
     * change.
     */
    private boolean processSystemStatusUpdate(SystemStatus statusUpdate) {
        int oldAirTemp = airTemp;
        int oldWaterTemp = waterTemp;
        boolean oldHeaterOn = heaterOn;
        Optional<Instant> oldEstimatedSetpointTime = estimatedSetpointTime;
        Body oldActiveBody = activeBody;
        Set<Feature> oldActiveFeatures = activeFeatures;
        Set<SystemCondition> oldConditions = conditions;

        time = statusUpdate.time;
        airTemp = statusUpdate.airTemp;
        waterTemp = statusUpdate.waterTemp;
        heaterOn = statusUpdate.heaterOn || statusUpdate.solarOn;
        boolean spaOn = statusUpdate.enabledCircuits.contains(Circuit.SPA);
        boolean poolOn = statusUpdate.enabledCircuits.contains(Circuit.POOL);
        bothBodiesEnabled = spaOn && poolOn;
        activeBody = spaOn ? Body.SPA : (poolOn ? Body.POOL : null);
        activeFeatures = features(statusUpdate.enabledCircuits);
        conditions = SystemCondition.from(statusUpdate);
        estimatedSetpointTime = heatingEstimator.update(
                activeBody, statusUpdate.heaterOn, waterTemp, airTemp, activeSeekTemp(),
                System.nanoTime(), Instant.now());

        if (oldActiveFeatures == null)
            return true;

        return airTemp != oldAirTemp || activeBody != oldActiveBody
                || !conditions.equals(oldConditions)
                || !activeFeatures.equals(oldActiveFeatures)
                || (activeBody != null && (waterTemp != oldWaterTemp || heaterOn != oldHeaterOn
                        || !estimatedSetpointTime.equals(oldEstimatedSetpointTime)));
    }

    /** Returns the seek temperature of the active body, or {@code -1} if inactive or not yet known. */
    private int activeSeekTemp() {
        if (activeBody == null || poolHeatSource == null)
            return -1;
        return activeBody == Body.POOL ? poolSeekTemp : spaSeekTemp;
    }

    /** Processes the given pump status update. Returns true if it represents a state change. */
    private boolean processPumpStatusUpdate(Pump.Status statusUpdate) {
        PumpStatus newStatus = new PumpStatus(
                statusUpdate.speedInRpm, statusUpdate.powerInWatts, statusUpdate.errorCode);
        if (newStatus.equals(pumpStatus))
            return false;
        pumpStatus = newStatus;
        return true;
    }

    /** Processes the given heat status update. Returns true if it represents a state change. */
    private boolean processHeatStatusUpdate(HeatStatus statusUpdate) {
        int oldPoolSeekTemp = poolSeekTemp;
        int oldSpaSeekTemp = spaSeekTemp;
        HeatSource oldPoolHeatSource = poolHeatSource;
        HeatSource oldSpaHeatSource = spaHeatSource;
        Optional<Instant> oldEstimatedSetpointTime = estimatedSetpointTime;

        poolSeekTemp = statusUpdate.poolSeekTemp;
        spaSeekTemp = statusUpdate.spaSeekTemp;
        poolHeatSource = HeatSource.from(statusUpdate.poolHeatSource);
        spaHeatSource = HeatSource.from(statusUpdate.spaHeatSource);
        estimatedSetpointTime = heatingEstimator.updateSeekTemp(
                activeSeekTemp(), System.nanoTime(), Instant.now());

        return poolSeekTemp != oldPoolSeekTemp || spaSeekTemp != oldSpaSeekTemp
                || poolHeatSource != oldPoolHeatSource || spaHeatSource != oldSpaHeatSource
                || !estimatedSetpointTime.equals(oldEstimatedSetpointTime);
    }

    /** Processes the given controller chlorinator status update. Returns true if it represents a state change. */
    private boolean processChlorinatorConfigUpdate(Chlorinator.Status configUpdate) {
        Optional<ChlorinatorStatus> newStatus = configUpdate.enabled
                ? Optional.of(new ChlorinatorStatus(
                        configUpdate.poolSetpoint,
                        configUpdate.spaSetpoint,
                        configUpdate.saltPpm,
                        ChlorinatorAlert.fromAll(configUpdate.alerts)))
                : Optional.empty();
        if (newStatus.equals(chlorinatorStatus))
            return false;
        chlorinatorStatus = newStatus;
        return true;
    }

    /** Processes a direct chlorinator cell status reply. Returns true if it represents a state change. */
    private boolean processDirectChlorinatorStatusUpdate(
            Chlorinator.OutputChangeResponse statusUpdate) {
        if (chlorinatorStatus.isEmpty())
            return false;
        ChlorinatorStatus cur = chlorinatorStatus.get();
        Optional<ChlorinatorStatus> newStatus = Optional.of(new ChlorinatorStatus(
                cur.poolOutputPercent(),
                cur.spaOutputPercent(),
                statusUpdate.saltPpm,
                ChlorinatorAlert.fromAll(statusUpdate.alerts)));
        if (newStatus.equals(chlorinatorStatus))
            return false;
        chlorinatorStatus = newStatus;
        return true;
    }

    /** The most recent pool status event generated by this PoolController. Protected by latestStatusLock. */
    private volatile PoolStatus latestStatus;
    private final Object latestStatusLock = new Object();

    /** Whether both POOL and SPA circuits were enabled in the most recent SystemStatus. */
    private volatile boolean bothBodiesEnabled;

    /** Generate a pool status update event for the given pool status. */
    private void generateEvent(PoolStatus poolStatus) {
        // Record the new status and wake any waiters (it's very rare that there are any)
        synchronized (latestStatusLock) {
            latestStatus = poolStatus;
            latestStatusLock.notifyAll();
        }

        for (Subscription subscription : subscriptions)
            subscription.updateQueue.add(poolStatus);
    }

    /**
     * {@return the most recent status event generated by this {@link PoolController}} If this
     * method is called before a status has come in, it waits until one has. Typically, this will
     * be less than three seconds. If the pool controller hardware is broken or missing, it could
     * take up to ten seconds.
     *
     * @throws IllegalStateException if this controller has been closed
     */
    public PoolStatus status() {
        if (closed.get())
            throw new IllegalStateException("PoolController is closed");
        PoolStatus result = latestStatus;
        if (result == null) {
            boolean interrupted = false;
            try {
                synchronized (latestStatusLock) {
                    while ((result = latestStatus) == null) {
                        if (closed.get())
                            throw new IllegalStateException("PoolController is closed");
                        try {
                            latestStatusLock.wait();
                        } catch (InterruptedException ignored) {
                            interrupted = true;
                        }
                    }
                }
            } finally {
                if (interrupted)
                    Thread.currentThread().interrupt();
            }
        }
        return result;
    }

    /**
     * {@return an unmodifiable map from each supported {@link Feature} to its display name, in
     * configuration order} If no features were explicitly declared on the {@link Builder}, this
     * map contains all {@link Feature} constants mapped to their enum names.
     */
    public Map<Feature, String> features() {
        return features;
    }

    /**
     * {@return an unmodifiable set of features prohibited while both {@link Body#POOL} and
     * {@link Body#SPA} are off, in configuration order}
     */
    public Set<Feature> activeOnlyFeatures() {
        return activeOnlyFeatures;
    }

    /**
     * {@return a string representation of {@code status} using this controller's configured
     * feature names} Any active feature not present in {@link #features()} is rendered using its
     * enum name.
     *
     * @param status the pool status to format
     * @throws NullPointerException if {@code status} is null
     */
    public String format(PoolStatus status) {
        Objects.requireNonNull(status, "Status must not be null.");
        return switch (status) {
            case ActivePoolStatus a -> a.format(this::featureName);
            case InactivePoolStatus i -> i.format(this::featureName);
            case UnreachablePoolStatus u -> u.toString();
        };
    }

    private String featureName(Feature feature) {
        return features.getOrDefault(feature, feature.name());
    }

    /**
     * {@return a string representation of this controller, including its port and configured
     * features}
     */
    @Override public String toString() {
        String featureDesc = features.entrySet().stream()
                .map(e -> {
                    Feature f = e.getKey();
                    String name = e.getValue();
                    String label = name.equals(f.name()) ? name : name + " (" + f + ")";
                    return activeOnlyFeatures.contains(f) ? label + " [active-only]" : label;
                })
                .collect(Collectors.joining(", "));
        return "PoolController[port=" + portName + ", features=[" + featureDesc + "]]";
    }

    /**
     * {@return the current estimated thermal profile for {@code body}, or empty if no profile has
     * been seeded via {@link Builder#thermalProfile(Body, ThermalProfile)} or learned from a
     * heating incident yet}
     *
     * <p>The controller maintains this profile internally using an exponentially weighted moving
     * average across heating incidents (starting from any prior seeded via the builder). Clients
     * that persist the profile across runs should therefore store the returned value verbatim—for
     * example, when a heating incident ends—rather than applying additional smoothing of their own.
     *
     * @param body the body of water
     * @throws NullPointerException if {@code body} is null
     */
    public Optional<ThermalProfile> thermalProfile(Body body) {
        return heatingEstimator.thermalProfile(body);
    }

    /**
     * {@return a subscription encapsulating a blocking queue to which all pool status updates will
     * be delivered as they become available} If you prefer to provide a listener and receive
     * callbacks, you can use {@link #addStatusListener(StatusListener)} instead.
     *
     * <p>Note that {@code Subscription} implements {@code AutoCloseable}. It is your
     * responsibility to close the subscription when you're done with it. Failure to do so will
     * consume CPU time and memory.
     *
     * @throws IllegalStateException if this controller has been closed
     */
    public Subscription subscribe() {
        if (closed.get())
            throw new IllegalStateException("PoolController is closed");
        return new Subscription();
    }

    /**
     * A subscription to receive updates to this pool system's status, via a blocking queue. To
     * subscribe, use the {@link #subscribe()} method. Note that you must close the subscription
     * when you no longer need it to avoid wasting CPU and memory resources.
     */
    public class Subscription implements AutoCloseable {
        final BlockingQueue<PoolStatus> updateQueue = new LinkedBlockingQueue<>();

        private Subscription() {
            subscriptions.add(this);
            if (closed.get()) {
                subscriptions.remove(this);
                throw new IllegalStateException("PoolController is closed");
            }
        }

        /**
         * {@return the blocking queue associated with this subscription} All pool status updates
         * will be posted to this queue until the subscription is closed.
         */
        public BlockingQueue<PoolStatus> queue() {
            return updateQueue;
        }

        /**
         * Terminates the subscription. Once terminated, no further status updates will be
         * delivered to the queue.
         */
        public void close() {
            subscriptions.remove(this);
        }
    }

    /**
     * Convenience method to deliver pool status updates via a listener. A call to this method
     * starts a dedicated daemon thread to deliver updates to the given listener. When this
     * {@code PoolController} is closed, the thread is interrupted and terminates cleanly.
     *
     * @param listener the listener to receive pool status updates
     * @throws NullPointerException if {@code listener} is null
     * @throws IllegalStateException if this controller has been closed
     */
    public void addStatusListener(StatusListener listener) {
        Objects.requireNonNull(listener, "Listener must not be null.");
        Subscription updates = subscribe();
        Thread thread = new Thread(() -> {
            try (updates) {
                while (!closed.get()) {
                    listener.statusChange(updates.updateQueue.take());
                }
            } catch (InterruptedException ignored) {
                // Controller closed or thread interrupted; exit cleanly
            } finally {
                listenerThreads.remove(Thread.currentThread());
            }
        }, "us.bloch.pool.PoolController status listener");
        thread.setDaemon(true);
        listenerThreads.add(thread);
        if (closed.get()) {
            updates.close();
            listenerThreads.remove(thread);
            throw new IllegalStateException("PoolController is closed");
        }
        thread.start();
        if (closed.get())
            thread.interrupt();
    }

    /** Status update listener for use with {@link #addStatusListener(StatusListener)} method. */
    @FunctionalInterface public interface StatusListener {
        /**
         * Invoked when the pool's status changes.
         *
         * @param status the updated pool status
         */
        void statusChange(PoolStatus status);
    }

    /** Attempt to send the given message. If an IOException results, generate an error message. */
    private void attemptToSendMessage(Message msg) {
        try {
            bus.putMessage(msg);
        } catch (Exception e) {
            if (!closed.get())
                System.err.printf("Error %s occurred when attempting to send message: %s%n", e, msg);
        }
    }

    /*
     * Methods for manipulating the pool state.
     */

    /**
     * Sets the specified feature to the specified power state.
     *
     * @param feature the feature whose power state is to be changed
     * @param state the desired power state for the feature
     * @throws NullPointerException if {@code feature} or {@code state} is null
     * @throws IllegalArgumentException if {@code feature} is not in {@link #features()}, or if
     *         {@code state} is {@link PowerState#ON}, {@code feature} was configured via
     *         {@link Builder#activeOnlyFeature(Feature, String)}, and the pool is not currently
     *         active
     * @throws IOException if we can't communicate with the pool controller
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public void setFeatureState(Feature feature, PowerState state)
            throws IOException, InterruptedException {
        Objects.requireNonNull(feature, "Feature must not be null.");
        Objects.requireNonNull(state, "State must not be null.");
        String name = features.get(feature);
        if (name == null)
            throw new IllegalArgumentException("Unsupported feature: " + feature);
        if (state == PowerState.ON && activeOnlyFeatures.contains(feature)
                && !(latestStatus instanceof ActivePoolStatus))
            throw new IllegalArgumentException(
                    "Feature " + name + " (" + feature + ") is prohibited while the pool is inactive.");

        setCircuitState(feature.circuit, state.circuitState);
    }

    /**
     * Sets the specified body to the specified power state. The controller maintains independent
     * power states for the pool and the spa, and prioritizes the spa state over the pool state:
     * if both are ON, the spa runs and the pool does not. This class tries to hide this: if the
     * caller turns on the pool, this method will also turn off the spa, ensuring that the pool
     * will actually be turned on. When turning off the last active body, any active features
     * configured via {@link Builder#activeOnlyFeature(Feature, String)} are turned off as well.
     *
     * @param body the body of water ({@link Body#POOL} or {@link Body#SPA})
     * @param state the desired power state for the body
     * @throws NullPointerException if body or state is null
     * @throws IOException if IO exception encountered when trying to write to the Pentair bus
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public void setBodyState(Body body, PowerState state)
            throws IOException, InterruptedException {
        Objects.requireNonNull(body, "Body must not be null.");
        Objects.requireNonNull(state, "State must not be null.");

        if (state == PowerState.OFF
                && !bothBodiesEnabled && latestStatus instanceof ActivePoolStatus s && s.activeBody() == body)
            for (Feature f : activeOnlyFeatures)
                if (s.activeFeatures().contains(f))
                    setCircuitState(f.circuit, CircuitPowerState.OFF);

        setCircuitState(body.circuit, state.circuitState);

        // Turning pool on when spa is on will have no effect unless spa is turned off (as spa takes precedence)
        if (body == Body.POOL && state == PowerState.ON)
            setCircuitState(Circuit.SPA, CircuitPowerState.OFF);
    }

    /**
     * Sets the specified Pentair bus circuit to the specified state.
     */
    private void setCircuitState(Circuit circuit, CircuitPowerState state)
            throws IOException, InterruptedException {
        bus.rpc(new CircuitStateChangeRequest(circuit, state));
    }

    /**
     * Sets the specified body's seek temperature to the specified temperature.
     *
     * @param body the body of water whose seek temperature is to be changed
     * @param seekTemp the desired seek temperature in degrees, in {@code [0, 127]}
     * @throws NullPointerException if body is null
     * @throws IllegalArgumentException if seekTemp is less than 0 or greater than 127
     * @throws IOException  if we can't communicate with the pool controller
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public void setSeekTemp(Body body, int seekTemp) throws IOException, InterruptedException {
        Objects.requireNonNull(body, "Body must not be null.");
        if (seekTemp < 0 || seekTemp > 127)
            throw new IllegalArgumentException("Seek temperature out of range: " + seekTemp);

        heatConfigPermit.acquire();
        try {
            HeatStatus heatStatus = refreshHeatStatus();
            int poolSeekTemp = heatStatus.poolSeekTemp;
            int spaSeekTemp = heatStatus.spaSeekTemp;

            switch (body) {
                case POOL -> poolSeekTemp = seekTemp;
                case SPA  -> spaSeekTemp  = seekTemp;
            }

            setHeatConfiguration(poolSeekTemp, spaSeekTemp,
                    heatStatus.poolHeatSource, heatStatus.spaHeatSource);
        } finally {
            heatConfigPermit.release();
        }
    }

    /**
     * Sets the specified body's heat source to the specified source.
     *
     * @param body the body of water whose heat source is to be changed
     * @param source the desired heat source
     * @throws NullPointerException if body or heat source is null
     * @throws IOException if we can't communicate with the pool controller
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public void setHeatSource(Body body, HeatSource source)
            throws IOException, InterruptedException {
        Objects.requireNonNull(body, "Body must not be null.");
        Objects.requireNonNull(source, "Heat source must not be null.");

        heatConfigPermit.acquire();
        try {
            HeatStatus heatStatus = refreshHeatStatus();
            PentairBus.HeatSource poolHeatSource = heatStatus.poolHeatSource;
            PentairBus.HeatSource spaHeatSource = heatStatus.spaHeatSource;

            switch (body) {
                case POOL -> poolHeatSource = source.heatSource;
                case SPA  -> spaHeatSource  = source.heatSource;
            }

            setHeatConfiguration(heatStatus.poolSeekTemp, heatStatus.spaSeekTemp,
                    poolHeatSource, spaHeatSource);
        } finally {
            heatConfigPermit.release();
        }
    }

    /**
     * Sets the specified Pentair circuit to the specified state. This method will send a request
     * to the pool controller as many times as necessary to achieve the desired result.
     * Typically a single request will suffice, but repeated requests will be necessary if a
     * collision occurs on the RS-485 bus.
     *
     * @throws NullPointerException if feature or state is null
     * @throws IOException if we can't communicate with the pool controller
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    private void setHeatConfiguration(int poolSeekTemp, int spaSeekTemp,
            PentairBus.HeatSource poolSource, PentairBus.HeatSource spaSource)
            throws IOException, InterruptedException {
        bus.rpc(new HeatConfigurationChangeRequest(poolSeekTemp, spaSeekTemp, poolSource, spaSource));

        // Attempt to propagate change to message processing thread to generate prompt status updates
        attemptToSendMessage(HeatStatusQuery.INSTANCE);
    }

    /**
     * Requests a heat status message from the controller and returns the resulting heat status.
     *
     * @throws IOException if we can't communicate with the pool controller
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    private HeatStatus refreshHeatStatus() throws IOException, InterruptedException {
        return bus.rpc(HeatStatusQuery.INSTANCE);
    }

    /**
     * Sets the specified body's chlorinator output setpoint to the specified percentage. If
     * automatic chlorination was configured via {@link Builder#chlorinatorPolicy(ChlorinatorPolicy)},
     * calling this method for {@link Body#POOL} overrides automatic adjustment for the remainder
     * of the current calendar day.
     *
     * @param body the body whose chlorinator output setpoint is to be changed
     * @param outputPercent the desired output percentage, in {@code [0, 100]}
     * @throws NullPointerException if {@code body} is null
     * @throws IllegalArgumentException if {@code outputPercent} is less than 0 or greater than 100
     * @throws IllegalStateException if no chlorinator is enabled on the pool controller
     * @throws IOException if we can't communicate with the pool controller
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public void setChlorinatorOutput(Body body, int outputPercent)
            throws IOException, InterruptedException {
        Objects.requireNonNull(body, "Body must not be null.");
        if (outputPercent < 0 || outputPercent > 100)
            throw new IllegalArgumentException(
                    "Chlorinator output percent out of range: " + outputPercent);

        chlorinatorConfigPermit.acquire();
        try {
            Chlorinator.Status config = bus.rpc(Chlorinator.StatusQuery.INSTANCE);
            if (!config.enabled)
                throw new IllegalStateException("Chlorinator is not enabled.");
            int poolSetpoint = config.poolSetpoint;
            int spaSetpoint = config.spaSetpoint;

            switch (body) {
                case POOL -> poolSetpoint = outputPercent;
                case SPA  -> spaSetpoint  = outputPercent;
            }

            bus.rpc(new Chlorinator.ConfigurationChangeRequest(
                    poolSetpoint, spaSetpoint, config.superChlorHours));
            if (body == Body.POOL)
                lastAutoChlorinatorDate = LocalDate.now();

            // Attempt to propagate change to message processing thread to generate prompt status updates
            attemptToSendMessage(Chlorinator.StatusQuery.INSTANCE);
        } finally {
            chlorinatorConfigPermit.release();
        }
    }

    // Utility methods

    /** A de facto constant representing all of the "features" controlled by the pool controller. */
    private static final Set<Feature> ALL_FEATURES = EnumSet.allOf(Feature.class);

    /**
     * Returns a set consisting of the features corresponding to the circuits in the given circuit
     * set.
     *
     * @param circuits the circuits to be translated into features
     * @return the features represented by {@code circuits}
     */
    private static Set<Feature> features(Set<Circuit> circuits) {
        Set<Feature> result = EnumSet.noneOf(Feature.class);

        for (Feature f : ALL_FEATURES)
            if (circuits.contains(f.circuit))
                result.add(f);

        return result;
    }
}
