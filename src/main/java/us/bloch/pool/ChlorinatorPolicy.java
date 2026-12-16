/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

/**
 * Policy for automatically computing the desired pool chlorinator output percentage from the
 * stabilized pool water temperature. Configured via
 * {@link PoolController.Builder#chlorinatorPolicy(ChlorinatorPolicy)}.
 *
 * <p>Implementations need not be pure functions of {@code waterTemp}; for example, a policy may
 * also consult the current date or external weather data. Because {@link PoolController} invokes
 * the policy off its bus-monitoring thread, slow computations will not stall status updates.
 */
@FunctionalInterface
public interface ChlorinatorPolicy {
    /**
     * {@return the desired pool chlorinator output percentage, in {@code [0, 100]}}
     *
     * @param waterTemp the stabilized pool water temperature in degrees
     */
    int outputPercent(int waterTemp);

    /**
     * {@return a policy that linearly interpolates between {@code (minTemp, minOutput)} and
     * {@code (maxTemp, maxOutput)}, clamping to {@code minOutput} at or below {@code minTemp} and
     * to {@code maxOutput} at or above {@code maxTemp}}
     *
     * @param minTemp the lower water temperature anchor, in degrees
     * @param minOutput the output percentage at or below {@code minTemp}, in {@code [0, 100]}
     * @param maxTemp the upper water temperature anchor, in degrees (must exceed {@code minTemp})
     * @param maxOutput the output percentage at or above {@code maxTemp}, in {@code [0, 100]}
     * @throws IllegalArgumentException if {@code minTemp >= maxTemp}, or if either output
     *         percentage is outside {@code [0, 100]}
     */
    static ChlorinatorPolicy linear(int minTemp, int minOutput, int maxTemp, int maxOutput) {
        if (minTemp >= maxTemp)
            throw new IllegalArgumentException(
                    "minTemp (" + minTemp + ") must be less than maxTemp (" + maxTemp + ")");
        if (minOutput < 0 || minOutput > 100 || maxOutput < 0 || maxOutput > 100)
            throw new IllegalArgumentException(
                    "Output percentages must be in [0, 100]: " + minOutput + ", " + maxOutput);

        return waterTemp -> {
            if (waterTemp <= minTemp)
                return minOutput;
            if (waterTemp >= maxTemp)
                return maxOutput;
            double fraction = (double) (waterTemp - minTemp) / (maxTemp - minTemp);
            return (int) Math.round(minOutput + fraction * (maxOutput - minOutput));
        };
    }
}
