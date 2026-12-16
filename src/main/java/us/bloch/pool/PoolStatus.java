/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool;

/**
 * The status of a pool. You can subscribe to status updates with {@link PoolController#subscribe()}
 * or {@link PoolController#addStatusListener(PoolController.StatusListener)}.
 */
public sealed interface PoolStatus permits ReachablePoolStatus, UnreachablePoolStatus {
}
