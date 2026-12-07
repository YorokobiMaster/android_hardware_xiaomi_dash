/*
 * Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */

package me.sandai.dashled;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Serialized, rate-limited writer for /sys/class/leds/aw21024_led.
 *
 * In direct mode, per channel k,
 * COL (0x4a+k) is the DC current and carries the color mix, BR (0x01+2k) is
 * the PWM duty and carries brightness. Zone i drives chip pixel i+3, i.e.
 * channels 3*(i+3) .. 3*(i+3)+2 in R, G, B order.
 */
public final class Aw21024Backend {

    private static final String TAG = "Aw21024Backend";

    private static final String SYSFS_ROOT = "/sys/class/leds/aw21024_led";
    private static final String NODE_HWEN = SYSFS_ROOT + "/hwen";
    private static final String NODE_RUN = SYSFS_ROOT + "/run";
    private static final String NODE_REG = SYSFS_ROOT + "/reg";

    static final int ZONE_COUNT = 4;
    static final int MIN_FRAME_INTERVAL_MS = 50;

    private static final int REG_UPDATE = 0x49;
    private static final int REG_GCCR = 0x6e;
    private static final int REG_GCFG0 = 0xab;
    private static final int REG_GCOLDIS = 0xac;
    private static final int REG_RGBMD = 0x7a;
    private static final int CHANNEL_COUNT = 24;

    // BPC (hardware autonomous pattern) registers.
    private static final int REG_PATCFG = 0xa0;
    private static final int REG_PATGO = 0xa1;
    private static final int REG_PATT0 = 0xa2;
    private static final int REG_PATT1 = 0xa3;
    private static final int REG_PATT2 = 0xa4;
    private static final int REG_PATT3 = 0xa5;
    private static final int REG_FADEH = 0xa6;
    private static final int REG_FADEL = 0xa7;
    private static final int REG_GCOLR = 0xa8;
    private static final int REG_GCOLG = 0xa9;
    private static final int REG_GCOLB = 0xaa;

    /** GCFG0 bits 3-6: chip groups 3-6 = public zones 0-3. */
    private static final int BPC_ZONE_MASK = 0x78;

    /** Driver quantization steps (leds-color21024.h breath_timerms_map_reg). */
    private static final int[] TIMER_MS = {
            0, 130, 260, 380, 510, 770, 1040, 1600,
            2100, 2600, 3100, 4200, 5200, 6200, 7300, 8300};
    /** T1/T3 nibble 0 is not 0 ms on this chip; the datasheet says 40 ms. */
    private static final int HOLD_ZERO_MS = 40;
    static final int MIN_BPC_PERIOD_MS = 340;
    static final int MAX_BPC_PERIOD_MS = 16680;

    private final Handler mHandler;
    private final NodeWriter mWriter;

    interface NodeWriter {
        void write(String path, String value) throws IOException;
    }

    interface Write {
        void run() throws IOException;
    }

    interface PlaybackWindow {
        long remainingMs();
        // Check the generation and budget, issue PATGO and anchor the run atomically.
        boolean tryStart(long durationMs, Write patgo) throws IOException;
        void failed();
    }

    // Accessed only on the LED thread.
    private boolean mPowered;
    private boolean mBpcActive;
    private int[] mLastColors;
    private int[] mLastLevels;

    // Protected by this backend's monitor. No hardware I/O or arbiter callback under it.
    private long mLastFlushUptimeMs;
    private Runnable mPending;

    public Aw21024Backend() {
        this(createHandler(), Aw21024Backend::writeSysfsNode);
    }

    Aw21024Backend(Handler handler, NodeWriter writer) {
        mHandler = handler;
        mWriter = writer;
    }

    private static Handler createHandler() {
        HandlerThread thread = new HandlerThread(TAG);
        thread.start();
        return new Handler(thread.getLooper());
    }

    /** The single LED thread; the arbiter renders effects on it too so all
     *  hardware-affecting work stays serialized. */
    Handler handler() {
        return mHandler;
    }

    // The arbiter submits immutable frame snapshots. Intermediate frames in a
    // coalescing window never touch the hardware.
    void submitFrame(int[] colors, int[] levels, Runnable failed) {
        submit(() -> {
            if (!mPowered || mBpcActive) powerOn();
            applyFrame(colors, levels);
        }, failed);
    }

    void submitOff() {
        submit(this::powerOff, null);
    }

    void submitBreath(int[] colors, int peak, int periodMs, int repeats,
            boolean fitTempo, PlaybackWindow window) {
        submit(() -> {
            if (!startBpc(colors, peak, periodMs, repeats, fitTempo, window)) window.failed();
        }, window::failed);
    }

    private synchronized void submit(Write write, Runnable failed) {
        if (mPending == null) {
            mHandler.postAtTime(this::flush, mLastFlushUptimeMs + MIN_FRAME_INTERVAL_MS);
        }
        mPending = () -> {
            try {
                write.run();
            } catch (IOException e) {
                invalidateShadow();
                mPowered = false;
                mBpcActive = false;
                Log.e(TAG, "sysfs write failed", e);
                if (failed != null) failed.run();
            }
        };
    }

    private void flush() {
        Runnable write;
        synchronized (this) {
            mLastFlushUptimeMs = SystemClock.uptimeMillis();
            write = mPending;
            mPending = null;
        }
        write.run();
    }

    private void invalidateShadow() {
        mLastColors = null;
        mLastLevels = null;
    }

    private void powerOn() throws IOException {
        invalidateShadow();
        // Reset already leaves BPC mode. run=0 would replay the 60-register off table.
        writeNode(NODE_HWEN, "0");
        SystemClock.sleep(10);
        writeNode(NODE_HWEN, "1");
        writeReg(REG_GCCR, 0x80);
        writeReg(REG_GCFG0, 0);
        writeReg(REG_GCOLDIS, 0x10);
        writeReg(REG_RGBMD, 0);
        mPowered = true;
        mBpcActive = false;
    }

    private void powerOff() throws IOException {
        invalidateShadow();
        try {
            if (mPowered && !mBpcActive) {
                for (int k = 0; k < CHANNEL_COUNT; k++) writeReg(0x01 + 2 * k, 0);
                writeReg(REG_UPDATE, 0);
                writeNode(NODE_RUN, "0");
            }
        } finally {
            writeNode(NODE_HWEN, "0");
        }
        mPowered = false;
        mBpcActive = false;
    }

    private boolean startBpc(int[] colors, int peak, int periodMs, int repeats,
            boolean fitTempo, PlaybackWindow window) throws IOException {
        invalidateShadow();
        int originalRamp = nearestRamp(periodMs);
        long cycle = cycleMs(originalRamp);
        long minSlot = fitTempo ? MIN_BPC_PERIOD_MS : cycle;
        if (window.remainingMs() < minSlot) return false;

        // Even an abandoned setup is a barrier: the next direct frame must reset.
        mBpcActive = true;
        writeNode(NODE_HWEN, "0");
        SystemClock.sleep(10);
        writeNode(NODE_HWEN, "1");
        writeReg(REG_GCCR, 0x80);
        writeReg(REG_PATGO, 0);
        writeReg(REG_FADEH, peak);
        writeReg(REG_FADEL, 0);
        boolean uniform = true;
        for (int zone = 1; zone < ZONE_COUNT; zone++) {
            if (colors[zone] != colors[0]) uniform = false;
        }
        if (uniform) {
            writeReg(REG_GCOLR, (colors[0] >> 16) & 0xff);
            writeReg(REG_GCOLG, (colors[0] >> 8) & 0xff);
            writeReg(REG_GCOLB, colors[0] & 0xff);
            writeReg(REG_GCOLDIS, 0);
        } else {
            for (int zone = 0; zone < ZONE_COUNT; zone++) {
                for (int c = 0; c < 3; c++) {
                    writeReg(0x4a + 3 * (zone + 3) + c, component(colors[zone], c));
                }
            }
            writeReg(REG_GCOLDIS, 0x10);
        }
        writeReg(REG_GCFG0, BPC_ZONE_MASK);

        // Refit if register I/O crossed a whole-cycle boundary. A failed
        // generation check returns zero remaining, so it never starts stale work.
        while (true) {
            long remaining = window.remainingMs();
            if (remaining < minSlot) return false;
            int count = repeats;
            int ramp = originalRamp;
            if (fitTempo) {
                // Built-in notifications alone may shorten the remaining cycle slots.
                count = (int) Math.min(repeats, Math.min((remaining + cycle - 1) / cycle,
                        remaining / MIN_BPC_PERIOD_MS));
                while (cycleMs(ramp) > remaining / count) ramp--;
            } else if (repeats != 0) {
                count = (int) Math.min(repeats, remaining / cycle);
            }
            writeReg(REG_PATT0, ramp << 4);
            writeReg(REG_PATT1, ramp << 4);
            writeReg(REG_PATT2, 0);
            writeReg(REG_PATT3, count);
            writeReg(REG_PATCFG, 0x07);
            if (window.tryStart(cycleMs(ramp) * count, () -> writeReg(REG_PATGO, 1))) {
                mPowered = true;
                return true;
            }
        }
    }

    private static int nearestRamp(int periodMs) {
        int best = 1;
        for (int i = 2; i < TIMER_MS.length; i++) {
            if (Math.abs(cycleMs(i) - periodMs) <= Math.abs(cycleMs(best) - periodMs)) best = i;
        }
        return best;
    }

    private static int cycleMs(int ramp) {
        return 2 * (TIMER_MS[ramp] + HOLD_ZERO_MS);
    }

    static int estimateBpcCycleMs(int periodMs) {
        return cycleMs(nearestRamp(periodMs));
    }

    private static int component(int color, int c) {
        return (color >>> (16 - c * 8)) & 0xff;
    }

    private void applyFrame(int[] colors, int[] levels) throws IOException {
        boolean latch = false;
        for (int zone = 0; zone < ZONE_COUNT; zone++) {
            boolean brChanged = mLastLevels == null || levels[zone] != mLastLevels[zone];
            for (int c = 0; c < 3; c++) {
                int k = 3 * (zone + 3) + c;
                if (brChanged) {
                    writeReg(0x01 + 2 * k, levels[zone]);
                    latch = true;
                }
                int col = component(colors[zone], c);
                if (mLastColors == null || col != component(mLastColors[zone], c)) {
                    writeReg(0x4a + k, col);
                }
            }
        }
        if (latch) writeReg(REG_UPDATE, 0);
        mLastLevels = levels;
        mLastColors = colors;
    }

    private void writeReg(int addr, int value) throws IOException {
        writeNode(NODE_REG, String.format(Locale.US, "%02x %02x", addr, value));
    }

    private void writeNode(String path, String value) throws IOException {
        mWriter.write(path, value);
    }

    private static void writeSysfsNode(String path, String value) throws IOException {
        try (FileOutputStream out = new FileOutputStream(path)) {
            out.write((value + "\n").getBytes(StandardCharsets.US_ASCII));
        }
    }
}
