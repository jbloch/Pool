/*
 * Copyright (c) 2016-2026 Joshua Bloch
 * SPDX-License-Identifier: MIT
 */

package us.bloch.pool.utils;

import us.bloch.pool.ActivePoolStatus;
import us.bloch.pool.Body;
import us.bloch.pool.PoolController;
import us.bloch.pool.PoolStatus;
import us.bloch.pool.ThermalProfile;

import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Optional;
import java.util.prefs.BackingStoreException;
import java.util.prefs.Preferences;

/**
 * Utility to monitor pool status events from {@link PoolController} and persist the learned spa
 * {@link ThermalProfile} across runs using {@link Preferences}. Pass a port name (e.g.,
 * {@code COM3}), or omit it if only one serial port is present.
 */
public class PoolMonitor {
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss.SSS");
    private static final Preferences PREFS = Preferences.userNodeForPackage(PoolMonitor.class);
    private static final String SPA_HEATING_RATE_KEY = "spaHeatingRate";
    private static final String SPA_COOLING_RATE_KEY = "spaCoolingRate";

    static void main(String[] args) throws Exception {
        String portName = SerialPorts.resolvePortName(args, "PoolMonitor");
        PoolController.Builder builder = PoolController.builder(portName);
        ThermalProfile savedProfile = loadSpaProfile();
        if (savedProfile != null) {
            builder.thermalProfile(Body.SPA, savedProfile);
            System.out.printf("Loaded persisted spa thermal profile: %.2f degrees/hr, k=%.4f/hr%n",
                    savedProfile.heatingRate(), savedProfile.coolingRate());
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
                    Optional<ThermalProfile> profile = pool.thermalProfile(Body.SPA);
                    if (profile.isPresent() && !profile.get().equals(savedProfile)) {
                        savedProfile = profile.get();
                        persistSpaProfile(savedProfile);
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

    private static ThermalProfile loadSpaProfile() {
        double heatingRate = PREFS.getDouble(SPA_HEATING_RATE_KEY, Double.NaN);
        double coolingRate = PREFS.getDouble(SPA_COOLING_RATE_KEY, 0.0);
        if (!Double.isFinite(heatingRate) || heatingRate <= 0
                || !Double.isFinite(coolingRate) || coolingRate < 0)
            return null;
        return new ThermalProfile(heatingRate, coolingRate);
    }

    private static void persistSpaProfile(ThermalProfile profile) {
        PREFS.putDouble(SPA_HEATING_RATE_KEY, profile.heatingRate());
        PREFS.putDouble(SPA_COOLING_RATE_KEY, profile.coolingRate());
        try {
            PREFS.flush();
            System.out.printf("Persisted spa thermal profile: %.2f degrees/hr, k=%.4f/hr%n",
                    profile.heatingRate(), profile.coolingRate());
        } catch (BackingStoreException e) {
            System.err.println("Failed to persist spa thermal profile: " + e);
        }
    }
}
