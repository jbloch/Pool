/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The status of an "active" pool, i.e., one whose water is currently circulating.
 *
 * @param time the time reported by the pool controller
 * @param activeFeatures unmodifiable set of currently active features
 * @param conditions unmodifiable set of active controller conditions (empty under normal operation)
 * @param activeBody the active body (either pool or spa; never null)
 * @param airTemp the temperature of the air surrounding the pool
 * @param waterTemp the water temperature in degrees
 * @param heaterOn whether a heater (gas or solar) is currently heating the active body
 * @param estimatedSetpointTime estimated time when the active body will reach its seek temperature
 *        while actively heating below setpoint, or empty if not heating or insufficient data
 * @param poolSeekTemperature the pool seek temperature
 * @param spaSeekTemperature the spa seek temperature
 * @param poolHeatSource the pool heat source
 * @param spaHeatSource the spa heat source
 * @param pumpStatus the operating status of the variable-speed pump
 * @param chlorinatorStatus the status and configuration of the salt chlorine generator, or empty
 *        if no chlorinator is enabled or reported by the controller
 */
public record ActivePoolStatus(
        LocalTime time,
        Set<Feature> activeFeatures,
        Set<SystemCondition> conditions,
        Body activeBody,
        int airTemp,
        int waterTemp,
        boolean heaterOn,
        Optional<Instant> estimatedSetpointTime,
        int poolSeekTemperature,
        int spaSeekTemperature,
        HeatSource poolHeatSource,
        HeatSource spaHeatSource,
        PumpStatus pumpStatus,
        Optional<ChlorinatorStatus> chlorinatorStatus) implements ReachablePoolStatus {

    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("hh:mm a");

    /**
     * Validates non-null components and defensively copies {@code activeFeatures} and
     * {@code conditions} into unmodifiable sets.
     */
    public ActivePoolStatus {
        Objects.requireNonNull(time, "Time must not be null.");
        Objects.requireNonNull(activeFeatures, "Active features must not be null.");
        Objects.requireNonNull(conditions, "Conditions must not be null.");
        Objects.requireNonNull(activeBody, "Active body must not be null.");
        Objects.requireNonNull(estimatedSetpointTime, "Estimated setpoint time must not be null.");
        Objects.requireNonNull(poolHeatSource, "Pool heat source must not be null.");
        Objects.requireNonNull(spaHeatSource, "Spa heat source must not be null.");
        Objects.requireNonNull(pumpStatus, "Pump status must not be null.");
        Objects.requireNonNull(chlorinatorStatus, "Chlorinator status must not be null.");
        activeFeatures = Collections.unmodifiableSet(
                activeFeatures.isEmpty() ? EnumSet.noneOf(Feature.class) : EnumSet.copyOf(activeFeatures));
        conditions = Collections.unmodifiableSet(
                conditions.isEmpty() ? EnumSet.noneOf(SystemCondition.class) : EnumSet.copyOf(conditions));
    }

    /** Returns a string representation of this pool status. */
    @Override public String toString() {
        return format(Feature::name);
    }

    /** Formats this status using {@code featureNamer} to label any active features. */
    String format(Function<Feature, String> featureNamer) {
        String heaterStr = !heaterOn ? "" : estimatedSetpointTime
                .map(t -> "Heater on (est. setpoint at "
                        + LocalTime.ofInstant(t, ZoneId.systemDefault()).format(TIME_FORMATTER) + "), ")
                .orElse("Heater on, ");
        String featuresStr = activeFeatures.isEmpty() ? "" : activeFeatures.stream()
                .map(featureNamer).collect(Collectors.joining(", ", "[", "], "));
        String chlorinatorStr = chlorinatorStatus
                .map(c -> ", Chlorinator: [" + c + "]")
                .orElse("");
        return String.format("%s: %s%s on. Air: %d°, Water: %d°, %sPump: %s, %s"
                + "Pool seek: %d°, Spa seek: %d°, Pool heat src: %s, Spa heat src: %s%s",
                time.format(TIME_FORMATTER),
                conditions.isEmpty() ? "" : conditions + ", ",
                activeBody, airTemp, waterTemp,
                heaterStr,
                pumpStatus,
                featuresStr,
                poolSeekTemperature, spaSeekTemperature, poolHeatSource, spaHeatSource,
                chlorinatorStr);
    }
}
