/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The status of an "inactive" pool, i.e., one whose water is not currently circulating.
 *
 * @param time the time reported by the pool controller
 * @param activeFeatures unmodifiable set of currently active features
 * @param conditions unmodifiable set of active controller conditions (empty under normal operation)
 * @param airTemp the temperature of the air surrounding the pool
 * @param poolSeekTemperature the pool seek temperature
 * @param spaSeekTemperature the spa seek temperature
 * @param poolHeatSource the pool heat source
 * @param spaHeatSource the spa heat source
 * @param pumpStatus the operating status of the variable-speed pump
 * @param chlorinatorStatus the status and configuration of the salt chlorine generator, or empty
 *        if no chlorinator is enabled or reported by the controller
 */
public record InactivePoolStatus(
        LocalTime time,
        Set<Feature> activeFeatures,
        Set<SystemCondition> conditions,
        int airTemp,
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
    public InactivePoolStatus {
        Objects.requireNonNull(time, "Time must not be null.");
        Objects.requireNonNull(activeFeatures, "Active features must not be null.");
        Objects.requireNonNull(conditions, "Conditions must not be null.");
        Objects.requireNonNull(poolHeatSource, "Pool heat source must not be null.");
        Objects.requireNonNull(spaHeatSource, "Spa heat source must not be null.");
        Objects.requireNonNull(pumpStatus, "Pump status must not be null.");
        Objects.requireNonNull(chlorinatorStatus, "Chlorinator status must not be null.");
        activeFeatures = Collections.unmodifiableSet(
                activeFeatures.isEmpty() ? EnumSet.noneOf(Feature.class) : EnumSet.copyOf(activeFeatures));
        conditions = Collections.unmodifiableSet(
                conditions.isEmpty() ? EnumSet.noneOf(SystemCondition.class) : EnumSet.copyOf(conditions));
    }

    /** Returns the string form of this pool status. */
    @Override public String toString() {
        return format(Feature::name);
    }

    /** Formats this status using {@code featureNamer} to label any active features. */
    String format(Function<Feature, String> featureNamer) {
        String pumpStr = (pumpStatus.speedInRpm() == 0 && pumpStatus.powerInWatts() == 0 && !pumpStatus.hasError())
                ? "Pump off."
                : "Pump: [" + pumpStatus + "].";
        String featuresStr = activeFeatures.isEmpty() ? "" : activeFeatures.stream()
                .map(featureNamer).collect(Collectors.joining(", ", " [", "],"));
        String chlorinatorStr = chlorinatorStatus
                .map(c -> ", Chlorinator: [" + c + "]")
                .orElse("");
        return String.format(
                "%s: %s%s Air: %d°,%s Pool seek: %d°, Spa seek: %d°, "
                + "Pool heat src: %s, Spa heat src: %s%s",
                time.format(TIME_FORMATTER),
                conditions.isEmpty() ? "" : conditions + ", ",
                pumpStr, airTemp, featuresStr,
                poolSeekTemperature, spaSeekTemperature, poolHeatSource, spaHeatSource,
                chlorinatorStr);
    }
}
