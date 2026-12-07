/*
 * Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */

package me.sandai.dashled;

import android.content.Context;
import android.service.notification.StatusBarNotification;

import java.util.Arrays;

/** Built-in producer: short breathing pulse on all zones for eligible notification posts. */
public final class NotificationLedController {

    private static final int PERIOD_MS = 1500;
    private static final int REPEATS = 3;

    private NotificationLedController() {
    }

    public static void onNotificationPosted(Context context, StatusBarNotification sbn) {
        String pkg = sbn.getPackageName();
        if (context.getPackageName().equals(pkg) || sbn.isOngoing()) {
            return;
        }
        if (!DashLedPrefs.isMasterEnabled(context)
                || !DashLedPrefs.isNotifEnabled(context)
                || !DashLedPrefs.isNotifAppEnabled(context, pkg)) {
            return;
        }

        int[] colors = new int[Aw21024Backend.ZONE_COUNT];
        Arrays.fill(colors, DashLedPrefs.getNotifColor(context));
        LedCore.get(context).arbiter().playNotification(colors, 255, PERIOD_MS, REPEATS);
    }
}
