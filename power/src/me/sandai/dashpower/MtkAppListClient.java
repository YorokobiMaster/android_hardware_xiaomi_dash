/* Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.dashpower;

import android.content.ComponentName;
import android.os.Handler;
import android.os.IBinder;
import android.os.IServiceCallback;
import android.os.RemoteException;
import android.os.ServiceManager;
import android.util.Slog;

import java.util.NoSuchElementException;

import vendor.mediatek.hardware.mtkpower_applist.IMtkpower_applist;

/** Binder calls and lifecycle replay stay on DashThermal, outside the WM lock. */
final class MtkAppListClient {
    private static final String NAME =
            "vendor.mediatek.hardware.mtkpower_applist.IMtkpower_applist/default";
    private final Handler worker;
    private final Runnable activitiesChanged;
    private final AppStatePolicy policy = new AppStatePolicy();
    private IMtkpower_applist target;
    private IBinder.DeathRecipient death;
    private final Runnable retry = this::sync;
    private int retryMs = 1000;
    private String error = "not started";

    MtkAppListClient(Handler worker, Runnable activitiesChanged) {
        this.worker = worker;
        this.activitiesChanged = activitiesChanged;
    }

    void start() {
        try {
            ServiceManager.registerForNotifications(NAME, new IServiceCallback.Stub() {
                @Override public void onRegistration(String name, IBinder service) {
                    worker.post(() -> connect(service));
                }
            });
            error = "waiting for MTK applist";
        } catch (Exception e) {
            failed(e, this::start);
        }
    }

    void changed(ComponentName component, int pid, int uid, int activityId, boolean resumed) {
        // This ingress is called under the WM lock: only immutable values cross to the worker.
        worker.post(() -> {
            policy.update(new AppStatePolicy.Activity(component.getPackageName(),
                    component.getClassName(), pid, uid, activityId), resumed);
            if (target != null && !worker.hasCallbacks(retry)) sync();
            activitiesChanged.run();
        });
    }

    private void connect(IBinder service) {
        if (target != null) {
            if (target.asBinder() == service) return;
            try {
                target.asBinder().unlinkToDeath(death, 0);
            } catch (NoSuchElementException ignored) {
                // Already unlinked before replacement registration arrived.
            }
            disconnected();
        }
        death = () -> worker.post(() -> {
            if (target != null && target.asBinder() == service) disconnected();
        });
        try {
            service.linkToDeath(death, 0);
            target = IMtkpower_applist.Stub.asInterface(service);
            sync();
        } catch (RemoteException e) {
            // Already dead. ServiceManager will notify us of its replacement.
            disconnected();
        }
    }

    private void disconnected() {
        worker.removeCallbacks(retry);
        target = null;
        policy.disconnected();
        retryMs = 1000;
        error = "waiting for MTK applist";
    }

    private void sync() {
        try {
            policy.sync((activity, resumed) -> target.notifyAppStateInfo(
                    activity.packageName, activity.activityName, activity.pid,
                    activity.activityId, resumed ? 1 : 0, activity.uid));
            retryMs = 1000;
            error = "";
        } catch (Exception e) {
            // A failed transaction need not kill the binder or trigger a new registration.
            failed(e, retry);
        }
    }

    private void failed(Exception e, Runnable attempt) {
        error = e.toString();
        Slog.w("DashThermal", "MTK application state notification failed", e);
        worker.postDelayed(attempt, retryMs);
        retryMs = Math.min(retryMs * 2, 30000);
    }

    // Called only on the thermal worker, like policy.update().
    int resumedPid(ComponentName component, int uid) {
        return component == null ? 0 : policy.resumedPid(
                component.getPackageName(), component.getClassName(), uid);
    }

    boolean isConnected() { return target != null && error.isEmpty(); }
    int resumedCount() { return policy.resumedCount(); }
    String error() { return error; }
}
