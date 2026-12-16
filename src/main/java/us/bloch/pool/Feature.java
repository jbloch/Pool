/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

import us.bloch.pool.hardware.PentairBus.Circuit;

/**
 * A controllable auxiliary or virtual feature managed by the pool controller (i.e., any
 * controllable circuit other than {@link Body#POOL} and {@link Body#SPA}). Features can be turned
 * on or off via {@link PoolController#setFeatureState(Feature, PowerState)}.
 */
public enum Feature {
    /** Auxiliary relay circuit 1 (e.g., pool light or accessory relay). */
    AUX1(Circuit.AUX1),

    /** Auxiliary relay circuit 2. */
    AUX2(Circuit.AUX2),

    /** Auxiliary relay circuit 3. */
    AUX3(Circuit.AUX3),

    /** Virtual feature circuit 1 (e.g., valve actuator or pump-speed preset). */
    FEATURE1(Circuit.FEATURE1),

    /** Virtual feature circuit 2. */
    FEATURE2(Circuit.FEATURE2),

    /** Virtual feature circuit 3. */
    FEATURE3(Circuit.FEATURE3),

    /** Virtual feature circuit 4. */
    FEATURE4(Circuit.FEATURE4),

    /** Heat boost mode (temporarily raises the setpoint of the active body). */
    HEAT_BOOST(Circuit.HEAT_BOOST);

    final Circuit circuit;

    Feature(Circuit circuit) {
        this.circuit = circuit;
    }
}