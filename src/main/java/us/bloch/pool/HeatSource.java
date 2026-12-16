/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

import java.util.Arrays;
import java.util.Map;

import us.bloch.pool.hardware.PentairBus;

import static java.util.stream.Collectors.toMap;

/**
 * The various heat sources for the pool or spa.
 */
public enum HeatSource {
    /** No heat. */
    UNHEATED(PentairBus.HeatSource.UNHEATED),

    /** The gas (or electric) heater. */
    HEATER(PentairBus.HeatSource.HEATER),

    /** The solar heater if solar temperature is high enough, otherwise gas (or electric). */
    SOLAR_PREF(PentairBus.HeatSource.SOLAR_PREF),

    /** The solar heater, or no heat if the solar temperature is not high enough. */
    SOLAR(PentairBus.HeatSource.SOLAR);

    /** The Pentair heat source underlying this heat source. */
    final PentairBus.HeatSource heatSource;

    private static final Map<PentairBus.HeatSource, HeatSource> forUnderlyingHeatSource
            = Arrays.stream(values()).collect(toMap(hs -> hs.heatSource, hs -> hs));

    HeatSource(PentairBus.HeatSource heatSource) {
        this.heatSource = heatSource;
    }

    static HeatSource from(us.bloch.pool.hardware.PentairBus.HeatSource uhs) {
        return forUnderlyingHeatSource.get(uhs);
    }
}