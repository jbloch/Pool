/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;

/**
 * The status of an unreachable pool, i.e., one with which we are unable to communicate.
 * Typically, you will get this status if a power failure has shut down the pool system.
 *
 * @param lastContact the time of last contact, or empty if we have never contacted the controller
 */
public record UnreachablePoolStatus(
        Optional<LocalDateTime> lastContact) implements PoolStatus {

    /**
     * Validates that {@code lastContact} is non-null.
     *
     * @throws NullPointerException if {@code lastContact} is null
     */
    public UnreachablePoolStatus {
        Objects.requireNonNull(lastContact, "Last contact must not be null.");
    }

    /**
     * Creates an {@code UnreachablePoolStatus} instance with the given time of last contact,
     * which must be non-null.
     *
     * @throws NullPointerException if {@code lastContact} is null
     */
    UnreachablePoolStatus(LocalDateTime lastContact) {
        this(Optional.of(Objects.requireNonNull(lastContact, "Last contact must not be null.")));
    }

    /**
     * Creates an {@code UnreachablePoolStatus} instance indicating that we have never been able
     * to contact the pool controller hardware.
     */
    UnreachablePoolStatus() {
        this(Optional.empty());
    }

    /** Returns the string form of this pool status. */
    @Override public String toString() {
        String result = "Unable to contact pool controller";
        if (lastContact.isPresent())
            result += " since " + lastContact.get();
        return result;
    }
}
