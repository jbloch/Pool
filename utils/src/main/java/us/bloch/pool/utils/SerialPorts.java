/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool.utils;

import com.fazecast.jSerialComm.SerialPort;

/**
 * Shared command-line serial port resolution for utilities in this package.
 */
final class SerialPorts {
    private SerialPorts() { }

    /**
     * Resolves the serial port name from command-line arguments. If a port name is supplied as the
     * sole argument, returns it. If no arguments are supplied and exactly one serial port exists on
     * the system, returns that port's name. Otherwise, prints usage and available ports to
     * {@code System.err} and exits with status 1.
     */
    static String resolvePortName(String[] args, String programName) {
        if (args.length == 1)
            return args[0];

        SerialPort[] ports = SerialPort.getCommPorts();
        if (args.length == 0 && ports.length == 1)
            return ports[0].getSystemPortName();

        System.err.println("Usage: " + programName + " [portName]");
        if (ports.length == 0) {
            System.err.println("No serial ports found.");
        } else {
            System.err.println("Available serial ports:");
            for (SerialPort p : ports)
                System.err.printf("  %s (%s)%n", p.getSystemPortName(), p.getDescriptivePortName());
        }
        System.exit(1);
        throw new AssertionError("Unreachable");
    }
}
