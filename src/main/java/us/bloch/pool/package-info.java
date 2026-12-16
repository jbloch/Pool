/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

/**
 * High-level API for monitoring and controlling a swimming pool system.
 *
 * <p>The main entry point is {@link us.bloch.pool.PoolController}, which presents a clean,
 * thread-safe abstraction over the underlying {@link us.bloch.pool.hardware.PentairBus}. Callers
 * can query or subscribe to immutable {@link us.bloch.pool.PoolStatus} snapshots
 * ({@link us.bloch.pool.ActivePoolStatus}, {@link us.bloch.pool.InactivePoolStatus}, and
 * {@link us.bloch.pool.UnreachablePoolStatus}), control bodies, features, heating, and salt
 * chlorination, and rely on automatic controller clock synchronization and chlorinator output control.
 */
package us.bloch.pool;
