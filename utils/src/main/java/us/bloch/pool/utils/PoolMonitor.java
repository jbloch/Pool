/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool.utils;

import us.bloch.pool.PoolController;
import us.bloch.pool.PoolStatus;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * Utility to monitor pool status events from {@link PoolController}.
 * Pass a port name (e.g., {@code COM3}), or omit it if only one serial port is present.
 */
public class PoolMonitor {
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    static void main(String[] args) throws Exception {
        String portName = SerialPorts.resolvePortName(args, "PoolMonitor");
        //noinspection JavaPrintToLogpoint
        System.out.println("Monitoring PoolController on " + portName + "...");
        try (PoolController pool = PoolController.open(portName);
             PoolController.Subscription sub = pool.subscribe()) {
            //noinspection InfiniteLoopStatement
            while (true) {
                PoolStatus status = sub.queue().take();
                System.out.printf("[%s] %s%n", LocalTime.now().format(TIME_FMT), status);
            }
        }
    }
}
