/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

import java.time.LocalTime;
import java.util.Optional;
import java.util.Set;

/**
 * The status of a pool system whose controller is reachable. This sealed interface declares the
 * accessors shared between {@link ActivePoolStatus} and {@link InactivePoolStatus}.
 */
public sealed interface ReachablePoolStatus extends PoolStatus
        permits ActivePoolStatus, InactivePoolStatus {
    /** {@return the time reported by the pool controller} */
    LocalTime time();

    /** {@return the temperature of the air surrounding the pool} */
    int airTemp();

    /** {@return the features currently turned on for the pool (e.g., {@link Feature#AUX1})} */
    Set<Feature> activeFeatures();

    /**
     * {@return an unmodifiable set of transient operating conditions currently active on the pool
     * controller (e.g., service mode, freeze protection, delay in progress), or an empty set if
     * none}
     */
    Set<SystemCondition> conditions();

    /** {@return the pool seek temperature (below which the pool heat source will be turned on)} */
    int poolSeekTemperature();

    /** {@return the spa seek temperature (below which the spa heat source will be turned on)} */
    int spaSeekTemperature();

    /** {@return the pool heat source} */
    HeatSource poolHeatSource();

    /** {@return the spa heat source} */
    HeatSource spaHeatSource();

    /** {@return the operating status of the variable-speed pump} */
    PumpStatus pumpStatus();

    /**
     * {@return the status and configuration of the salt chlorine generator, or empty if no
     * chlorinator is enabled or reported by the controller}
     */
    Optional<ChlorinatorStatus> chlorinatorStatus();
}
