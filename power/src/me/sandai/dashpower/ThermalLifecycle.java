/* Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.dashpower;

import android.os.Handler;
import android.os.Process;

import java.util.function.Consumer;

/** Coherent init property revision, not daemon watch-ready or table-loaded acknowledgement. */
final class ThermalLifecycle {
    private static boolean loaded;

    private ThermalLifecycle() {}

    /**
     * Unsigned 32-bit property serial in bits 2..33; bit 0 present, bit 1 running.
     * Zero means absent (or inaccessible), distinct from a present property at serial zero.
     * No native loading in static initialization: callers can report load/link failures.
     */
    static long sample() throws Exception {
        try {
            ensureLoaded();
            return nativeSample();
        } catch (LinkageError | SecurityException e) {
            throw new Exception("Cannot read init.svc.mi_thermald lifecycle", e);
        }
    }

    // The init debug PID is not present on all builds. Watch the property serial
    // so that a running -> restarting -> running transition cannot be coalesced away.
    static void watch(Handler worker, Runnable changed, Consumer<Exception> failure) {
        Thread observer = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            try {
                long previous = -1;
                while (true) {
                    long sample = sample();
                    if (sample != previous && !worker.hasCallbacks(changed)) worker.post(changed);
                    previous = sample;
                    nativeAwaitChange(sample);
                }
            } catch (Exception | LinkageError e) {
                worker.post(() -> failure.accept(new IllegalStateException(e)));
            }
        }, "DashThermalLifecycle");
        observer.setDaemon(true);
        observer.start();
    }

    private static synchronized void ensureLoaded() {
        if (!loaded) {
            System.loadLibrary("dashthermal_jni");
            loaded = true;
        }
    }

    static boolean isPresent(long sample) {
        return sample >= 0 && (sample & 1) != 0;
    }

    static boolean isRunning(long sample) {
        return isPresent(sample) && (sample & 2) != 0;
    }

    private static native long nativeSample();
    private static native void nativeAwaitChange(long expectedSample) throws Exception;
}
