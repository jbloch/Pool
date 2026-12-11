package us.bloch.pool;

import java.time.LocalTime;
import java.util.Set;

/**
 * The status of a pool system whose controller is reachable. This sealed interface declares the
 * accessors shared between {@link ActivePoolStatus} and {@link InactivePoolStatus}.
 */
public sealed interface ReachablePoolStatus extends PoolStatus
        permits ActivePoolStatus, InactivePoolStatus {
    /** Returns the time reported by the pool controller. */
    LocalTime time();

    /** Returns the temperature of the air surrounding the pool. */
    int airTemp();

    /** Returns the features currently turned on for the pool (e.g., light, jets, heater). */
    Set<Feature> activeFeatures();

    /**
     * Returns the transient operating conditions currently active on the pool controller
     * (e.g., service mode, freeze protection, delay in progress), or an empty set if none.
     *
     * @return an unmodifiable set of active system conditions
     */
    Set<SystemCondition> conditions();

    /** Returns the pool seek temperature (below which the pool heat source will be turned on). */
    int poolSeekTemperature();

    /** Returns the spa seek temperature (below which the spa heat source will be turned on). */
    int spaSeekTemperature();

    /** Returns the pool heat source. */
    HeatSource poolHeatSource();

    /** Returns the spa heat source. */
    HeatSource spaHeatSource();

    /**
     * Returns the operating status of the variable-speed pump.
     *
     * @return the pump status
     */
    PumpStatus pumpStatus();

    /** Returns the status and configuration of the salt chlorine generator. */
    ChlorinatorStatus chlorinatorStatus();
}
