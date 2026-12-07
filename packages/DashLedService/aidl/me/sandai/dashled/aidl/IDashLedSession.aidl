// Copyright (C) 2026 YorokobiMaster
// SPDX-License-Identifier: Apache-2.0

package me.sandai.dashled.aidl;

import me.sandai.dashled.aidl.DashLedFrame;

interface IDashLedSession {
    const int REPEAT_FOREVER = 0;
    void setFrame(in DashLedFrame frame);
    void playBreath(in int[] colors, int peakBrightness, int periodMs, int repeatCount);
    void clear();
    void close();
}
