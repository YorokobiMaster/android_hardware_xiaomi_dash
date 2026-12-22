/* Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.dashpower;

import android.app.AppOpsManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Handler;
import android.os.UserHandle;
import android.util.SparseArray;

/** AppOps owns camera activity. Only stock recording broadcasts need per-user state. */
final class CameraState {
    private static final String STOCK_CAMERA = "com.android.camera";
    private static final long START_GRACE_MS = 1000;

    private final PackageManager packages;
    private final AppOpsManager ops;
    private final Handler worker;
    private final SparseArray<Recording> recordings = new SparseArray<>();

    private static final class Recording {
        final int element;
        boolean pending;

        Recording(int element) { this.element = element; }
    }

    CameraState(Context context, Handler worker) {
        packages = context.getPackageManager();
        ops = context.getSystemService(AppOpsManager.class);
        this.worker = worker;
    }

    void start(Runnable changed) {
        ops.startWatchingActive(new String[] {AppOpsManager.OPSTR_CAMERA}, worker::post,
                (op, uid, pkg, active) -> {
                    if (STOCK_CAMERA.equals(pkg)) {
                        int user = UserHandle.getUserId(uid);
                        Recording r = recordings.get(user);
                        if (!active) clear(user);
                        else if (r != null) r.pending = false;
                    }
                    changed.run();
                });
    }

    int element(ApplicationInfo app) {
        if (app == null || !ops.isOpActive(AppOpsManager.OPSTR_CAMERA, app.uid, app.packageName)) {
            return ThermalScenarioPolicy.OFF;
        }
        if (STOCK_CAMERA.equals(app.packageName)) {
            Recording r = recordings.get(UserHandle.getUserId(app.uid));
            if (r != null) {
                r.pending = false;
                return r.element;
            }
        }
        return ThermalScenarioPolicy.ON;
    }

    void record(int user, boolean recording, int quality, int fps) {
        clear(user);
        int element = ThermalScenarioPolicy.cameraRecordElement(recording, quality, fps);
        if (element == ThermalScenarioPolicy.OFF) return;
        try {
            int uid = packages.getPackageUidAsUser(STOCK_CAMERA, user);
            Recording r = new Recording(element);
            r.pending = !ops.isOpActive(AppOpsManager.OPSTR_CAMERA, uid, STOCK_CAMERA);
            recordings.put(user, r);
            // A start can precede AppOps. Never apply it without an active camera.
            if (r.pending) worker.postDelayed(() -> {
                if (r.pending && recordings.get(user) == r) clear(user);
            }, START_GRACE_MS);
        } catch (PackageManager.NameNotFoundException ignored) {
            // The camera was removed for this user before delivery.
        }
    }

    void clear(int user) { recordings.remove(user); }
}
