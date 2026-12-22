/* Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.dashpower;

import android.os.SystemClock;

import java.io.IOException;
import java.util.function.BooleanSupplier;

/** Worker-owned GPU and bandwidth leases for gaming and evaluation profiles. */
final class GamingPowerPolicy {
    static final int GPT_RESOURCE = 0x10000600;
    static final int DRAM_RESOURCE = 0x01000000;
    // MT6991 required-opps has nine entries, highest first. Leave two higher levels
    // available to DVFSRC instead of holding a maximum-bandwidth (OPP 0) request.
    static final int EXTREME_DRAM_OPP = 2;
    private static final int LEASE_MS = 15_000;
    private static final int RENEW_MS = 10_000;
    private static final int RETRY_MS = 1000;

    private final MtkPowerClient power;
    private final GptStateIo state;
    private boolean loaded;
    private String saved;
    private int token;
    private int appliedProfile;
    private long expires;
    private long renewAt;
    private long settleUntil;
    private String error = "";

    GamingPowerPolicy(MtkPowerClient power, GptStateIo state) {
        this.power = power;
        this.state = state;
    }

    static int level(int profile) {
        return ThermalProfiles.gpuProfile(profile);
    }

    static int[] resources(int profile) {
        if (level(profile) == 0) return new int[0];
        int floor = ThermalProfiles.dramFloorOpp(profile);
        if (floor >= 0) {
            return new int[] {GPT_RESOURCE, 1, DRAM_RESOURCE, floor};
        }
        return new int[] {GPT_RESOURCE, 1};
    }

    /** Returns the next delay, or zero when no further worker callback is needed. */
    long update(int profile, BooleanSupplier current) {
        long now = SystemClock.uptimeMillis();
        try {
            if (!loaded) {
                saved = state.load();
                loaded = true;
                // Only a same-boot system_server restart can leave a live orphan.
                if (saved != null) settleUntil = now + LEASE_MS;
            }
            if (now < settleUntil) return settleUntil - now;
            if (now >= expires) token = 0;
            if (token != 0 && appliedProfile == profile && now < renewAt) return renewAt - now;

            // The vendor unset resets GPT even with another lock active. Change profiles
            // release-first, but renew an unchanged profile in place with the original handle.
            boolean changing = token != 0 && appliedProfile != profile;
            if (changing) {
                int previous = token;
                token = 0;
                settleUntil = expires;
                if (!power.releaseResources(previous)) return remaining();
                settleUntil = 0;
            }
            if (token == 0 && saved != null && (!changing || profile == 0)) {
                state.restore(saved);
                clearBaseline();
            }
            if (profile == 0) {
                error = "";
                return 0;
            }
            if (!current.getAsBoolean()) return 0;
            boolean preparing = saved == null;
            if (preparing) {
                String baseline = state.capture();
                state.save(baseline);
                saved = baseline;
            }
            if (!current.getAsBoolean()) {
                if (preparing) clearBaseline();
                return 0;
            }

            int previous = token;
            token = 0;
            try {
                token = power.acquireResources(previous, LEASE_MS, resources(profile));
                if (token <= 0) error = "Profile resources rejected";
            } catch (MtkPowerClient.RequestNotSentException e) {
                error = e.toString();
            } catch (Exception e) {
                // A lost reply may still have extended the lease.
                settleUntil = SystemClock.uptimeMillis() + LEASE_MS;
                throw e;
            }
            if (token <= 0) {
                token = 0;
                if (preparing) clearBaseline();
                if (previous != 0) settleUntil = expires;
                return Math.max(RETRY_MS, remaining());
            }
            appliedProfile = profile;
            long acquiredAt = SystemClock.uptimeMillis();
            expires = acquiredAt + LEASE_MS;
            renewAt = acquiredAt + RENEW_MS;
            error = "";
            return RENEW_MS;
        } catch (Exception e) {
            error = e.toString();
            return Math.max(RETRY_MS, remaining());
        }
    }

    private long remaining() {
        return Math.max(1, settleUntil - SystemClock.uptimeMillis());
    }

    private void clearBaseline() throws IOException {
        state.clear();
        saved = null;
    }

    void disconnected() {
        token = 0;
        expires = 0;
        settleUntil = 0;
        error = "MTK power disconnected";
    }

    int profile() { return token != 0 && SystemClock.uptimeMillis() < expires ? appliedProfile : 0; }
    boolean restorePending() { return saved != null && token == 0; }
    String error() { return error; }
}
