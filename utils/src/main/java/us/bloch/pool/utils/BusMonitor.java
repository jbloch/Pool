/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool.utils;

import us.bloch.pool.hardware.FirmwareVersionQuery;
import us.bloch.pool.hardware.FirmwareVersionStatus;
import us.bloch.pool.hardware.Message;
import us.bloch.pool.hardware.PentairBus;

import java.io.IOException;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * Utility to monitor raw messages on a {@link PentairBus}.
 * Pass a port name (e.g., {@code COM3}), or omit it if only one serial port is present.
 */
public class BusMonitor {
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");

    static void main(String[] args) throws Exception {
        String portName = SerialPorts.resolvePortName(args, "BusMonitor");
        //noinspection JavaPrintToLogpoint
        System.out.println("Monitoring PentairBus on " + portName + "...");
        try (PentairBus bus = new PentairBus(portName)) {
            try {
                FirmwareVersionStatus fw = bus.rpc(FirmwareVersionQuery.INSTANCE);
                System.out.println(fw);
            } catch (IOException e) {
                System.out.println("Controller firmware version unavailable (" + e.getMessage() + ")");
            }
            try (PentairBus.Subscription sub = bus.subscribe()) {
                //noinspection InfiniteLoopStatement
                while (true) {
                    Message msg = sub.queue().take();
                    System.out.printf("[%s] %-34s %s%n", LocalTime.now().format(TIME_FMT), typeName(msg.getClass()), msg);
                }
            }
        }
    }

    private static String typeName(Class<?> cls) {
        Class<?> enclosing = cls.getEnclosingClass();
        return enclosing == null ? cls.getSimpleName() : enclosing.getSimpleName() + "." + cls.getSimpleName();
    }
}
