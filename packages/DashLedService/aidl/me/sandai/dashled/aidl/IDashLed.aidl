// Copyright (C) 2026 YorokobiMaster
// SPDX-License-Identifier: Apache-2.0

package me.sandai.dashled.aidl;

import me.sandai.dashled.aidl.DashLedInfo;
import me.sandai.dashled.aidl.IDashLedSession;

interface IDashLed {
    const int API_VERSION = 1;
    DashLedInfo getInfo();
    IDashLedSession openSession(IBinder clientToken);
}
