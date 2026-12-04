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

    /** Returns the pool seek temperature (below which the pool heat source will be turned on). */
    int poolSeekTemperature();

    /** Returns the spa seek temperature (below which the spa heat source will be turned on). */
    int spaSeekTemperature();

    /** Returns the pool heat source. */
    HeatSource poolHeatSource();

    /** Returns the spa heat source. */
    HeatSource spaHeatSource();

    /** Returns the status and configuration of the salt chlorine generator. */
    ChlorinatorStatus chlorinatorStatus();
}
