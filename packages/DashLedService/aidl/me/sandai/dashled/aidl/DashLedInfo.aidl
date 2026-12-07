// Copyright (C) 2026 YorokobiMaster
// SPDX-License-Identifier: Apache-2.0

package me.sandai.dashled.aidl;

parcelable DashLedInfo {
    int apiVersion;
    int zoneCount;
    int minFrameIntervalMs;
    boolean granted;
    boolean masterEnabled;
}
