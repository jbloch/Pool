package us.bloch.pool;

import java.io.Closeable;
import java.io.IOException;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import us.bloch.pool.hardware.*;
import us.bloch.pool.hardware.PentairBus.Circuit;
import us.bloch.pool.hardware.PentairBus.CircuitPowerState;

/**
 * A programmatic interface to a swimming pool system. This class was designed to work atop the
 * {@link PentairBus} class, but could theoretically be ported to other systems. The pool
 * system includes a spa, a pump, a gas heater, a solar heater, a salt chlorine generator, and a
 * light. This class is not currently extensible: adding equipment to the system would require
 * that the class be modified.
 *
 * <p>Instances of this class automatically keep the pool controller's clock synchronized with
 * local time (including daylight saving time transitions).
 *
 * <p>This class is thread-safe.
 *
 * @author Josh Bloch
 */
public class PoolController implements Closeable {
    /** The Pentair bus encapsulated by this pool controller. */
    private final PentairBus bus;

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
    private Body activeBody;
    private Set<Feature> activeFeatures;
    private Set<SystemCondition> conditions;
    private int poolSeekTemp;
    private int spaSeekTemp;
    private HeatSource poolHeatSource;
    private HeatSource spaHeatSource;
    private PumpStatus pumpStatus;
    private ChlorinatorStatus chlorinatorStatus;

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
     * Creates a {@code PoolController} for the pool system whose bus is on the named serial port.
     *
     * <p>Creating an instance of this class encapsulates an instance of {@link PentairBus},
     * which starts a daemon thread to monitor the bus for incoming traffic (and possibly a few
     * other daemon threads). Attempting to use multiple concurrent instances of this class atop
     * the same serial port, whether in a single process or multiple processes, will yield
     * undefined results.
     *
     * @param portName the system port name or descriptor for the serial port
     * @throws IOException if attempting to create a {@code PentairBus} on the named port fails
     */
    public PoolController(String portName) throws IOException {
        bus = new PentairBus(portName);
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
                // Daisy-chain requests to avoid collisions; clock sync occasionally stands in for HeatStatusQuery
                if (poolHeatSource != null && needsClockSync()) {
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
                if (chlorinatorStatus == null
                        || System.nanoTime() - lastChlorinatorPollNanos >= MIN_CHLORINATOR_POLL_INTERVAL) {
                    lastChlorinatorPollNanos = System.nanoTime();
                    attemptToSendMessage(Chlorinator.StatusQuery.INSTANCE);
                }
            }
            case Chlorinator.Status cfgUpdate -> statusChanged = processChlorinatorConfigUpdate(cfgUpdate);
            case Chlorinator.OutputChangeResponse cellStatus ->
                    statusChanged = processDirectChlorinatorStatusUpdate(cellStatus);
            case null -> {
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

        // If msg indicated a status change (or recovery from unreachability), and we've received initial system, heat, pump, and chlorinator status...
        if ((statusChanged || (msg instanceof SystemStatus && latestStatus instanceof UnreachablePoolStatus))
                && (activeFeatures != null) && (poolHeatSource != null)
                && (pumpStatus != null) && (chlorinatorStatus != null)) {
            // ...generate an appropriate status change event
            if (activeBody == null) {
                generateEvent(new InactivePoolStatus(time, activeFeatures, conditions, airTemp,
                        poolSeekTemp, spaSeekTemp, poolHeatSource, spaHeatSource,
                        pumpStatus, chlorinatorStatus));
            } else {
                generateEvent(new ActivePoolStatus(time, activeFeatures, conditions, activeBody,
                        airTemp, waterTemp, poolSeekTemp, spaSeekTemp, poolHeatSource, spaHeatSource,
                        pumpStatus, chlorinatorStatus));
            }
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
        Body oldActiveBody = activeBody;
        Set<Feature> oldActiveFeatures = activeFeatures;
        Set<SystemCondition> oldConditions = conditions;

        time = statusUpdate.time;
        airTemp = statusUpdate.airTemp;
        waterTemp = statusUpdate.waterTemp;
        activeBody = statusUpdate.enabledCircuits.contains(Circuit.SPA) ? Body.SPA
                : (statusUpdate.enabledCircuits.contains(Circuit.POOL) ? Body.POOL : null);
        activeFeatures = features(statusUpdate.enabledCircuits,
                statusUpdate.heaterOn || statusUpdate.solarOn);
        conditions = SystemCondition.from(statusUpdate);

        if (oldActiveFeatures == null)
            return true;

        return airTemp != oldAirTemp || activeBody != oldActiveBody
                || !conditions.equals(oldConditions)
                || (activeBody == null
                        ? activeFeatures.contains(Feature.LIGHT) != oldActiveFeatures.contains(Feature.LIGHT)
                        : waterTemp != oldWaterTemp || !activeFeatures.equals(oldActiveFeatures));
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

        poolSeekTemp = statusUpdate.poolSeekTemp;
        spaSeekTemp = statusUpdate.spaSeekTemp;
        poolHeatSource = HeatSource.from(statusUpdate.poolHeatSource);
        spaHeatSource = HeatSource.from(statusUpdate.spaHeatSource);

        return poolSeekTemp != oldPoolSeekTemp || spaSeekTemp != oldSpaSeekTemp
                || poolHeatSource != oldPoolHeatSource || spaHeatSource != oldSpaHeatSource;
    }

    /** Processes the given controller chlorinator status update. Returns true if it represents a state change. */
    private boolean processChlorinatorConfigUpdate(Chlorinator.Status configUpdate) {
        ChlorinatorStatus newStatus = new ChlorinatorStatus(
                configUpdate.poolSetpoint,
                configUpdate.spaSetpoint,
                configUpdate.saltPpm,
                ChlorinatorAlert.fromAll(configUpdate.alerts));
        if (newStatus.equals(chlorinatorStatus))
            return false;
        chlorinatorStatus = newStatus;
        return true;
    }

    /** Processes a direct chlorinator cell status reply. Returns true if it represents a state change. */
    private boolean processDirectChlorinatorStatusUpdate(
            Chlorinator.OutputChangeResponse statusUpdate) {
        if (chlorinatorStatus == null)
            return false;
        ChlorinatorStatus newStatus = new ChlorinatorStatus(
                chlorinatorStatus.poolOutputPercent(),
                chlorinatorStatus.spaOutputPercent(),
                statusUpdate.saltPpm,
                ChlorinatorAlert.fromAll(statusUpdate.alerts));
        if (newStatus.equals(chlorinatorStatus))
            return false;
        chlorinatorStatus = newStatus;
        return true;
    }

    /** The most recent pool status event generated by this PoolController. Protected by latestStatusLock. */
    private volatile PoolStatus latestStatus;
    private final Object latestStatusLock = new Object();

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
     * Sets the specified feature to the specified power state. Attempting to turn on the jets
     * when pool and spa are off has no effect. The same is true for attempting to turn on heat
     * boost when the heat is off.
     *
     * @param feature the feature whose power state is to be changed
     * @param state the desired power state for the feature
     * @throws IllegalArgumentException if feature is HEATER (whose state can't be directly set)
     * @throws NullPointerException if feature or state is null
     * @throws IOException if we can't communicate with the pool controller
     * @throws InterruptedException if the calling thread is interrupted while waiting
     */
    public void setFeatureState(Feature feature, PowerState state)
            throws IOException, InterruptedException {
        Objects.requireNonNull(feature, "Feature must not be null.");
        Objects.requireNonNull(state, "State must not be null.");
        if (feature == Feature.HEATER)
            throw new IllegalArgumentException("HEATER power state cannot be set directly.");

        PoolStatus currentStatus = latestStatus;
        if (feature == Feature.JETS && state == PowerState.ON
                && (currentStatus == null || currentStatus instanceof InactivePoolStatus))
            return;

        setCircuitState(feature.circuit, state.circuitState);
    }

    /**
     * Sets the specified body to the specified power state. The controller maintains independent
     * power states for the pool and the spa, and prioritizes the spa state over the pool state:
     * if both are ON, the spa runs and the pool does not. This class tries to hide this: if the
     * caller turns on the pool, this method will also turn off the spa, ensuring that the pool
     * will actually be turned on.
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

        // Leaving jets (virtual circuit with high pump speed) on leaves pump on even if pool & spa are off
        if (state == PowerState.OFF
                && latestStatus instanceof ReachablePoolStatus s
                && s.activeFeatures().contains(Feature.JETS))
            setFeatureState(Feature.JETS, PowerState.OFF);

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
     * Sets the specified body's chlorinator output setpoint to the specified percentage.
     *
     * @param body the body whose chlorinator output setpoint is to be changed
     * @param outputPercent the desired output percentage, in {@code [0, 100]}
     * @throws NullPointerException if {@code body} is null
     * @throws IllegalArgumentException if {@code outputPercent} is less than 0 or greater than 100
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
            int poolSetpoint = config.poolSetpoint;
            int spaSetpoint = config.spaSetpoint;

            switch (body) {
                case POOL -> poolSetpoint = outputPercent;
                case SPA  -> spaSetpoint  = outputPercent;
            }

            bus.rpc(new Chlorinator.ConfigurationChangeRequest(
                    poolSetpoint, spaSetpoint, config.superChlorHours));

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
     * set, in conjunction with the given heater status.
     *
     * @param circuits the circuits to be translated into features
     * @param heaterOn the heater status to be translated into a feature (true is on, false is off)
     * @return the features represented by the input parameters.
     */
    private static Set<Feature> features(Set<Circuit> circuits, boolean heaterOn) {
        Set<Feature> result = EnumSet.noneOf(Feature.class);

        for (Feature f : ALL_FEATURES)
            if (circuits.contains(f.circuit))
                result.add(f);

        if (heaterOn)
            result.add(Feature.HEATER);

        return result;
    }
}
