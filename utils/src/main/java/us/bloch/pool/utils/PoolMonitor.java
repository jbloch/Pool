/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool.utils;

import us.bloch.pool.ActivePoolStatus;
import us.bloch.pool.Body;
import us.bloch.pool.PoolController;
import us.bloch.pool.PoolStatus;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.OptionalDouble;
import java.util.prefs.BackingStoreException;
import java.util.prefs.Preferences;

/**
 * Utility to monitor pool status events from {@link PoolController} and persist the learned spa
 * heating rate across runs using {@link Preferences}. Pass a port name (e.g., {@code COM3}), or
 * omit it if only one serial port is present.
 */
public class PoolMonitor {
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final Preferences PREFS = Preferences.userNodeForPackage(PoolMonitor.class);
    private static final String SPA_RATE_KEY = "spaHeatingRate";

    static void main(String[] args) throws Exception {
        String portName = SerialPorts.resolvePortName(args, "PoolMonitor");
        PoolController.Builder builder = PoolController.builder(portName);
        double savedSpaRate = PREFS.getDouble(SPA_RATE_KEY, Double.NaN);
        if (Double.isFinite(savedSpaRate) && savedSpaRate > 0) {
            builder.heatingRate(Body.SPA, savedSpaRate);
            System.out.printf("Loaded persisted spa heating rate: %.2f degrees/hr%n", savedSpaRate);
        }

        //noinspection JavaPrintToLogpoint
        System.out.println("Monitoring PoolController on " + portName + "...");
        try (PoolController pool = builder.build();
             PoolController.Subscription sub = pool.subscribe()) {
            boolean heatingIncidentInProgress = false;
            //noinspection InfiniteLoopStatement
            while (true) {
                PoolStatus status = sub.queue().take();
                System.out.printf("[%s] %s%n", LocalTime.now().format(TIME_FMT), status);

                boolean heatingNow = isSpaHeating(status);
                boolean heatingIncidentTerminated = heatingIncidentInProgress && !heatingNow;
                if (heatingIncidentTerminated) {
                    OptionalDouble rate = pool.heatingRate(Body.SPA);
                    if (rate.isPresent() && rate.getAsDouble() != savedSpaRate) {
                        savedSpaRate = rate.getAsDouble();
                        persistSpaRate(savedSpaRate);
                    }
                }
                heatingIncidentInProgress = heatingNow;
            }
        }
    }

    private static boolean isSpaHeating(PoolStatus status) {
        return status instanceof ActivePoolStatus a
                && a.activeBody() == Body.SPA
                && a.heaterOn()
                && a.waterTemp() < a.spaSeekTemperature();
    }

    private static void persistSpaRate(double rate) {
        PREFS.putDouble(SPA_RATE_KEY, rate);
        try {
            PREFS.flush();
            System.out.printf("Persisted spa heating rate: %.2f degrees/hr%n", rate);
        } catch (BackingStoreException e) {
            System.err.println("Failed to persist spa heating rate: " + e);
        }
    }
}
