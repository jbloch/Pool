/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * The status and output configuration of the pool's salt chlorine generator.
 *
 * @param poolOutputPercent sanitizer output setpoint for the pool, in percent ({@code 0–100})
 * @param spaOutputPercent sanitizer output setpoint for the spa, in percent ({@code 0–100})
 * @param saltPpm salt concentration in parts per million (reported in increments of 50 ppm)
 * @param alerts unmodifiable set of active chlorinator alerts; empty if operating normally
 */
public record ChlorinatorStatus(
        int poolOutputPercent,
        int spaOutputPercent,
        int saltPpm,
        Set<ChlorinatorAlert> alerts) {

    /**
     * Validates parameters and defensively copies {@code alerts} into an unmodifiable set.
     *
     * @throws NullPointerException if {@code alerts} is null
     * @throws IllegalArgumentException if either output percentage is outside {@code [0, 100]}
     *         or if {@code saltPpm} is negative
     */
    public ChlorinatorStatus {
        if (poolOutputPercent < 0 || poolOutputPercent > 100)
            throw new IllegalArgumentException(
                    "Pool output percent out of range: " + poolOutputPercent);
        if (spaOutputPercent < 0 || spaOutputPercent > 100)
            throw new IllegalArgumentException(
                    "Spa output percent out of range: " + spaOutputPercent);
        if (saltPpm < 0)
            throw new IllegalArgumentException(
                    "Salt concentration must be non-negative: " + saltPpm);
        Objects.requireNonNull(alerts, "Alerts must not be null.");
        alerts = Collections.unmodifiableSet(
                alerts.isEmpty() ? EnumSet.noneOf(ChlorinatorAlert.class) : EnumSet.copyOf(alerts));
    }

    /** Returns a human-readable summary of this chlorinator status. */
    @Override public String toString() {
        String statusStr = alerts.isEmpty() ? "OK" : alerts.toString();
        return String.format("Pool: %d%%, Spa: %d%%, Salt: %d ppm, Status: %s",
                poolOutputPercent, spaOutputPercent, saltPpm, statusStr);
    }
}
