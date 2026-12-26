/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

/**
 * The learned or configured thermal characteristics of a {@link Body} of water under gas heating,
 * modeled by Newton's law of cooling:
 *
 * <pre>{@code
 * dT/dt = heatingRate - coolingRate * max(0, T - T_air)
 * }</pre>
 *
 * <p>Separating gross heater output ({@code heatingRate}) from ambient heat loss
 * ({@code coolingRate}) yields parameters that remain roughly invariant across seasons and ambient
 * air temperatures, unlike a single net average heating rate. A {@code coolingRate} of {@code 0}
 * represents a purely linear (zero-loss) model.
 *
 * @param heatingRate the zero-loss (gross) heating rate in degrees per hour (finite and positive)
 * @param coolingRate the Newton cooling coefficient in inverse hours (finite and non-negative;
 *        {@code 0} for a linear model)
 */
public record ThermalProfile(double heatingRate, double coolingRate) {
    /**
     * Validates that {@code heatingRate} is finite and positive and {@code coolingRate} is finite
     * and non-negative.
     *
     * @throws IllegalArgumentException if either parameter is out of range or non-finite
     */
    public ThermalProfile {
        if (!Double.isFinite(heatingRate) || heatingRate <= 0)
            throw new IllegalArgumentException(
                    "Heating rate must be finite and positive: " + heatingRate);
        if (!Double.isFinite(coolingRate) || coolingRate < 0)
            throw new IllegalArgumentException(
                    "Cooling rate must be finite and non-negative: " + coolingRate);
    }

    /**
     * {@return a linear {@code ThermalProfile} with the specified heating rate and a cooling rate
     * of {@code 0}}
     *
     * @param heatingRate the heating rate in degrees per hour (finite and positive)
     * @throws IllegalArgumentException if {@code heatingRate} is not finite or {@code <= 0}
     */
    public static ThermalProfile of(double heatingRate) {
        return new ThermalProfile(heatingRate, 0.0);
    }
}
