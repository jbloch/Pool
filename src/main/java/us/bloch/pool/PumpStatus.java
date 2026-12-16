/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

/**
 * The operating status of the pool's variable-speed pump.
 *
 * @param speedInRpm the pump speed in RPM
 * @param powerInWatts the pump's power consumption in watts
 * @param errorCode the pump fault code ({@code 0} indicates normal operation with no error)
 */
public record PumpStatus(
        int speedInRpm,
        int powerInWatts,
        int errorCode) {

    /**
     * Validates that speed, power, and error code are non-negative.
     *
     * @throws IllegalArgumentException if any component is negative
     */
    public PumpStatus {
        if (speedInRpm < 0)
            throw new IllegalArgumentException("Pump speed must be non-negative: " + speedInRpm);
        if (powerInWatts < 0)
            throw new IllegalArgumentException("Pump power must be non-negative: " + powerInWatts);
        if (errorCode < 0)
            throw new IllegalArgumentException("Pump error code must be non-negative: " + errorCode);
    }

    /** {@return {@code true} if the pump is reporting a non-zero fault code} */
    public boolean hasError() {
        return errorCode != 0;
    }

    /** Returns a human-readable summary of this pump status. */
    @Override public String toString() {
        String base = String.format("%d RPM, %d watts", speedInRpm, powerInWatts);
        return errorCode == 0 ? base : String.format("%s, Error: 0x%02x", base, errorCode);
    }
}
