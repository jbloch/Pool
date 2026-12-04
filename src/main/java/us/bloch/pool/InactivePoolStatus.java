package us.bloch.pool;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * The status of an "inactive" pool, i.e., one whose water is not currently circulating.
 *
 * @param time the time reported by the pool controller
 * @param activeFeatures unmodifiable set of currently active features
 * @param airTemp the temperature of the air surrounding the pool
 * @param poolSeekTemperature the pool seek temperature
 * @param spaSeekTemperature the spa seek temperature
 * @param poolHeatSource the pool heat source
 * @param spaHeatSource the spa heat source
 * @param chlorinatorStatus the status and configuration of the salt chlorine generator
 */
public record InactivePoolStatus(
        LocalTime time,
        Set<Feature> activeFeatures,
        int airTemp,
        int poolSeekTemperature,
        int spaSeekTemperature,
        HeatSource poolHeatSource,
        HeatSource spaHeatSource,
        ChlorinatorStatus chlorinatorStatus) implements ReachablePoolStatus {

    private static final DateTimeFormatter TIME_FORMATTER = DateTimeFormatter.ofPattern("hh:mm a");

    /**
     * Validates non-null components and defensively copies {@code activeFeatures} into an
     * unmodifiable set.
     */
    public InactivePoolStatus {
        Objects.requireNonNull(time, "Time must not be null.");
        Objects.requireNonNull(activeFeatures, "Active features must not be null.");
        Objects.requireNonNull(poolHeatSource, "Pool heat source must not be null.");
        Objects.requireNonNull(spaHeatSource, "Spa heat source must not be null.");
        Objects.requireNonNull(chlorinatorStatus, "Chlorinator status must not be null.");
        activeFeatures = Collections.unmodifiableSet(
                activeFeatures.isEmpty() ? EnumSet.noneOf(Feature.class) : EnumSet.copyOf(activeFeatures));
    }

    /** Returns the string form of this pool status. */
    @Override public String toString() {
        return String.format(
                "%s: Pump off. Air: %d°,%s Pool seek: %d°, Spa seek: %d°, "
                + "Pool heat src: %s, Spa heat src: %s, Chlorinator: [%s]",
                time.format(TIME_FORMATTER), airTemp, activeFeatures.contains(Feature.LIGHT) ? " Light on," : "",
                poolSeekTemperature, spaSeekTemperature, poolHeatSource, spaHeatSource,
                chlorinatorStatus);
    }
}
