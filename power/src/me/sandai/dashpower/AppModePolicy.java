/* Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.dashpower;

import android.os.SystemClock;
import android.os.SystemProperties;

import java.util.function.BooleanSupplier;

/** Worker-owned game/camera frame policies with bounded, PID-directed requests. */
final class AppModePolicy {
    static final int GAME_HINT = 47;
    static final int CAMERA_HINT = 51;
    static final int LEASE_MS = 30_000;
    static final int RENEW_MS = 25_000;
    private static final int SERVICE_RETRY_MS = 1000;

    private final MtkPowerClient power;
    private int token;
    private int pid;
    private int hint;
    private long expires;
    private long renewAt;
    private long settleUntil;
    private long serviceRetryAt;
    private String error = "";

    AppModePolicy(MtkPowerClient power) {
        this.power = power;
        if (SystemProperties.getInt("sys.system_server.start_count", 1) > 1) {
            // The previous system_server may have left a finite request in this HAL.
            settleUntil = SystemClock.uptimeMillis() + LEASE_MS;
        }
    }

    static int select(boolean categoryGame, int defaultProfile, int overrideProfile) {
        if (overrideProfile != ThermalProfiles.AUTO) {
            return ThermalProfiles.frameHint(overrideProfile);
        }
        int selected = ThermalProfiles.frameHint(defaultProfile);
        if (selected != 0 || defaultProfile == 6) return selected;
        return categoryGame ? GAME_HINT : 0;
    }

    static int[] resources(int hint, int pid) {
        if (pid <= 0) throw new IllegalArgumentException("App PID required");
        // Retained V3 wrappers supply render PID and priority; game mode has an extra flag.
        if (hint == GAME_HINT) {
            return new int[] {0x02000500, pid, 0x03404200, 1, 0x0341c000, 6};
        }
        if (hint == CAMERA_HINT) return new int[] {0x02000500, pid, 0x0341c000, 6};
        throw new IllegalArgumentException("Unsupported app mode " + hint);
    }

    long update(int targetHint, int targetPid, BooleanSupplier current) {
        if (targetHint == 0 || targetPid <= 0) {
            targetHint = 0;
            targetPid = 0;
        }
        long now = SystemClock.uptimeMillis();
        if (now < settleUntil) return settleUntil - now;
        try {
            if (token != 0 && now >= expires) {
                token = 0;
                pid = 0;
            }
            if (token != 0 && pid == targetPid && hint == targetHint && now < renewAt) {
                return renewAt - now;
            }
            if (token != 0) {
                if (!power.releaseResources(token)) {
                    token = 0;
                    pid = 0;
                    settleUntil = expires;
                    return Math.max(1, settleUntil - SystemClock.uptimeMillis());
                }
                token = 0;
                pid = 0;
            }
            if (targetPid == 0) {
                error = "";
                return 0;
            }
            if (!current.getAsBoolean()) return 0;
            if (now < serviceRetryAt) return serviceRetryAt - now;
            int acquired;
            try {
                acquired = power.acquireAppMode(targetHint, targetPid, LEASE_MS);
            } catch (MtkPowerClient.RequestNotSentException e) {
                error = e.toString();
                serviceRetryAt = SystemClock.uptimeMillis() + SERVICE_RETRY_MS;
                return SERVICE_RETRY_MS;
            }
            if (acquired <= 0) {
                error = "App mode rejected";
                serviceRetryAt = SystemClock.uptimeMillis() + SERVICE_RETRY_MS;
                return SERVICE_RETRY_MS;
            }
            token = acquired;
            pid = targetPid;
            hint = targetHint;
            // Upper bound includes time spent waiting for the acquire reply.
            long acquiredAt = SystemClock.uptimeMillis();
            expires = acquiredAt + LEASE_MS;
            renewAt = acquiredAt + RENEW_MS;
            error = "";
            return RENEW_MS;
        } catch (Exception e) {
            error = e.toString();
            token = 0;
            pid = 0;
            // A lost reply may still have applied the request. Do not overlap a new PID.
            settleUntil = SystemClock.uptimeMillis() + LEASE_MS;
            return LEASE_MS;
        }
    }

    void disconnected() {
        token = 0;
        pid = 0;
        settleUntil = 0;
        serviceRetryAt = 0;
        error = "MTK power disconnected";
    }

    int requestedPid() { return token != 0 && SystemClock.uptimeMillis() < expires ? pid : 0; }
    int activeHint() { return hint; }
    boolean settling() { return SystemClock.uptimeMillis() < settleUntil; }
    String error() { return error; }
}
