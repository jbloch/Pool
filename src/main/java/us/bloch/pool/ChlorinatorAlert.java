/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import us.bloch.pool.hardware.Chlorinator;

import static java.util.stream.Collectors.toMap;

/**
 * Alert or fault conditions reported by the pool's salt chlorine generator.
 */
public enum ChlorinatorAlert {
    /** Insufficient water flow across the chlorinator cell. */
    LOW_FLOW(Chlorinator.Alert.LOW_FLOW),

    /** Salt concentration is low. */
    LOW_SALT(Chlorinator.Alert.LOW_SALT),

    /** Salt concentration is very low (chlorination shut off). */
    VERY_LOW_SALT(Chlorinator.Alert.VERY_LOW_SALT),

    /** Chlorinator cell is drawing abnormally high current. */
    HIGH_CURRENT(Chlorinator.Alert.HIGH_CURRENT),

    /** Chlorinator cell blades require cleaning or inspection. */
    CLEAN_CELL(Chlorinator.Alert.CLEAN_CELL),

    /** Supply voltage to the chlorinator cell is low. */
    LOW_VOLTAGE(Chlorinator.Alert.LOW_VOLTAGE),

    /** Water temperature is below the chlorinator's cold-water cutoff. */
    WATER_TEMP_LOW(Chlorinator.Alert.WATER_TEMP_LOW);

    final Chlorinator.Alert underlyingAlert;

    private static final Map<Chlorinator.Alert, ChlorinatorAlert> forUnderlyingAlert
            = Arrays.stream(values()).collect(toMap(a -> a.underlyingAlert, a -> a));

    ChlorinatorAlert(Chlorinator.Alert underlyingAlert) {
        this.underlyingAlert = underlyingAlert;
    }

    static Set<ChlorinatorAlert> fromAll(Set<Chlorinator.Alert> alerts) {
        if (alerts.isEmpty())
            return Collections.emptySet();
        EnumSet<ChlorinatorAlert> result = EnumSet.noneOf(ChlorinatorAlert.class);
        for (Chlorinator.Alert alert : alerts)
            result.add(forUnderlyingAlert.get(alert));
        return Collections.unmodifiableSet(result);
    }
}
