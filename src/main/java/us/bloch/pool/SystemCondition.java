/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;

import us.bloch.pool.hardware.SystemStatus;

/**
 * Transient operating conditions reported by the pool controller. Under normal operation, the set
 * of active conditions is empty.
 */
public enum SystemCondition {
    /**
     * The controller is in Service (or Timeout) mode; schedules and remote commands are suspended.
     */
    SERVICE_MODE,

    /**
     * Freeze protection is active; the controller is circulating water to prevent pipe damage.
     */
    FREEZE_PROTECTION,

    /**
     * A controller delay (such as a heater cooldown or valve actuation delay) is in progress.
     */
    DELAY_IN_PROGRESS;

    /** Returns an unmodifiable set of the conditions active in the given hardware status message. */
    static Set<SystemCondition> from(SystemStatus status) {
        EnumSet<SystemCondition> result = EnumSet.noneOf(SystemCondition.class);
        if (status.serviceMode)
            result.add(SERVICE_MODE);
        if (status.freezeProtection)
            result.add(FREEZE_PROTECTION);
        if (status.delayInProgress)
            result.add(DELAY_IN_PROGRESS);
        return result.isEmpty() ? Collections.emptySet() : Collections.unmodifiableSet(result);
    }
}
