package us.bloch.pool;

import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

import us.bloch.pool.hardware.PentairBus;

import static java.util.stream.Collectors.toMap;

/**
 * Alert or fault conditions reported by the pool's salt chlorine generator.
 */
public enum ChlorinatorAlert {
    /** Insufficient water flow across the chlorinator cell. */
    LOW_FLOW(PentairBus.ChlorinatorAlert.LOW_FLOW),

    /** Salt concentration is low. */
    LOW_SALT(PentairBus.ChlorinatorAlert.LOW_SALT),

    /** Salt concentration is very low (chlorination shut off). */
    VERY_LOW_SALT(PentairBus.ChlorinatorAlert.VERY_LOW_SALT),

    /** Chlorinator cell is drawing abnormally high current. */
    HIGH_CURRENT(PentairBus.ChlorinatorAlert.HIGH_CURRENT),

    /** Chlorinator cell blades require cleaning or inspection. */
    CLEAN_CELL(PentairBus.ChlorinatorAlert.CLEAN_CELL),

    /** Supply voltage to the chlorinator cell is low. */
    LOW_VOLTAGE(PentairBus.ChlorinatorAlert.LOW_VOLTAGE),

    /** Water temperature is below the chlorinator's cold-water cutoff. */
    WATER_TEMP_LOW(PentairBus.ChlorinatorAlert.WATER_TEMP_LOW);

    final PentairBus.ChlorinatorAlert underlyingAlert;

    private static final Map<PentairBus.ChlorinatorAlert, ChlorinatorAlert> forUnderlyingAlert
            = Arrays.stream(values()).collect(toMap(a -> a.underlyingAlert, a -> a));

    ChlorinatorAlert(PentairBus.ChlorinatorAlert underlyingAlert) {
        this.underlyingAlert = underlyingAlert;
    }

    static Set<ChlorinatorAlert> fromAll(Set<PentairBus.ChlorinatorAlert> alerts) {
        if (alerts.isEmpty())
            return Collections.emptySet();
        EnumSet<ChlorinatorAlert> result = EnumSet.noneOf(ChlorinatorAlert.class);
        for (PentairBus.ChlorinatorAlert alert : alerts)
            result.add(forUnderlyingAlert.get(alert));
        return Collections.unmodifiableSet(result);
    }
}
