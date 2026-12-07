/*
 * Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */

package me.sandai.dashled;

import android.app.Service;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.util.SparseArray;

import me.sandai.dashled.aidl.DashLedFrame;
import me.sandai.dashled.aidl.DashLedInfo;
import me.sandai.dashled.aidl.IDashLed;
import me.sandai.dashled.aidl.IDashLedSession;

public class DashLedService extends Service {
    private static final String CONTROL = "me.sandai.dashled.permission.CONTROL";
    private final SparseArray<SessionBinder> mSessions = new SparseArray<>();
    private boolean mDestroyed;

    private final SharedPreferences.OnSharedPreferenceChangeListener mGrantListener =
            (prefs, key) -> {
                if (!DashLedPrefs.KEY_ALLOWED_CLIENTS.equals(key)) return;
                synchronized (mSessions) {
                    for (int i = mSessions.size() - 1; i >= 0; i--) {
                        SessionBinder lease = mSessions.valueAt(i);
                        if (!isAllowed(lease.uid)) lease.releaseLocked(false);
                    }
                }
            };

    @Override
    public void onCreate() {
        super.onCreate();
        DashLedPrefs.registerOnChangeListener(this, mGrantListener);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return mManager;
    }

    @Override
    public void onDestroy() {
        synchronized (mSessions) {
            mDestroyed = true;
            for (int i = mSessions.size() - 1; i >= 0; i--) {
                mSessions.valueAt(i).releaseLocked(false);
            }
        }
        DashLedPrefs.unregisterOnChangeListener(this, mGrantListener);
        super.onDestroy();
    }

    private int callingUid() {
        int uid = Binder.getCallingUid();
        enforceCallingOrSelfPermission(CONTROL, "DashLED control permission required");
        return uid;
    }

    private boolean isAllowed(int uid) {
        long token = Binder.clearCallingIdentity();
        try {
            return DashLedPrefs.isClientAllowed(this, uid);
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    private void requireGrant(int uid) {
        if (!isAllowed(uid)) throw new SecurityException("Enable this app in DashLED settings");
    }

    private final IDashLed.Stub mManager = new IDashLed.Stub() {
        @Override
        public DashLedInfo getInfo() {
            int uid = callingUid();
            DashLedInfo info = new DashLedInfo();
            info.apiVersion = API_VERSION;
            info.zoneCount = Aw21024Backend.ZONE_COUNT;
            info.minFrameIntervalMs = Aw21024Backend.MIN_FRAME_INTERVAL_MS;
            info.granted = isAllowed(uid);
            info.masterEnabled = DashLedPrefs.isMasterEnabled(DashLedService.this);
            return info;
        }

        @Override
        public IDashLedSession openSession(IBinder clientToken) {
            int uid = callingUid();
            synchronized (mSessions) {
                requireGrant(uid);
                if (mDestroyed) throw new IllegalStateException("Service destroyed");
                if (clientToken == null
                        || (uid != Process.myUid() && clientToken instanceof Binder)) {
                    throw new IllegalArgumentException("Pass a Binder created in the client process");
                }
                // LedCore initializes services and receiver registration as the host.
                long identity = Binder.clearCallingIdentity();
                try {
                    LedArbiter arbiter = LedCore.get(DashLedService.this).arbiter();
                    SessionBinder next = new SessionBinder(uid, clientToken, arbiter);
                    try {
                        clientToken.linkToDeath(next, 0);
                    } catch (RemoteException e) {
                        throw new IllegalStateException("Client token is already dead");
                    }
                    next.session = arbiter.acquire(LedArbiter.CATEGORY_THIRD_PARTY);
                    SessionBinder old = mSessions.get(uid);
                    if (old != null) old.releaseLocked(false);
                    mSessions.put(uid, next);
                    return next;
                } finally {
                    Binder.restoreCallingIdentity(identity);
                }
            }
        }
    };

    private static int[] zones(int[] values) {
        if (values == null || values.length != Aw21024Backend.ZONE_COUNT) {
            throw new IllegalArgumentException("Expected four zone values");
        }
        return values.clone();
    }

    private static int[] rgb(int[] values) {
        int[] copy = zones(values);
        for (int i = 0; i < copy.length; i++) copy[i] &= 0xffffff;
        return copy;
    }

    private final class SessionBinder extends IDashLedSession.Stub implements IBinder.DeathRecipient {
        final int uid;
        final IBinder token;
        final LedArbiter arbiter;
        LedArbiter.Session session;

        SessionBinder(int uid, IBinder token, LedArbiter arbiter) {
            this.uid = uid;
            this.token = token;
            this.arbiter = arbiter;
        }

        private void requireOwner() {
            if (callingUid() != uid) throw new SecurityException("Session belongs to another UID");
        }

        private void requireLive() {
            if (mSessions.get(uid) != this) throw new IllegalStateException("Session closed");
        }

        @Override
        public void setFrame(DashLedFrame frame) {
            requireOwner();
            synchronized (mSessions) {
                requireGrant(uid);
                requireLive();
                if (frame == null) throw new IllegalArgumentException("Frame required");
                int[] colors = rgb(frame.colors);
                int[] levels = zones(frame.brightness);
                for (int level : levels) {
                    if (level < 0 || level > 255) {
                        throw new IllegalArgumentException("Brightness outside 0..255");
                    }
                }
                arbiter.setFrame(session, colors, levels);
            }
        }

        @Override
        public void playBreath(int[] colors, int peakBrightness, int periodMs, int repeatCount) {
            requireOwner();
            synchronized (mSessions) {
                requireGrant(uid);
                requireLive();
                if (peakBrightness < 1 || peakBrightness > 255
                        || periodMs < Aw21024Backend.MIN_BPC_PERIOD_MS
                        || periodMs > Aw21024Backend.MAX_BPC_PERIOD_MS
                        || repeatCount < 0 || repeatCount > 255) {
                    throw new IllegalArgumentException("Invalid peak, period or repeat count");
                }
                arbiter.playBreath(session, rgb(colors), peakBrightness, periodMs, repeatCount);
            }
        }

        @Override
        public void clear() {
            requireOwner();
            synchronized (mSessions) {
                requireLive();
                arbiter.clear(session);
            }
        }

        @Override
        public void close() {
            requireOwner();
            synchronized (mSessions) {
                releaseLocked(false);
            }
        }

        private void releaseLocked(boolean died) {
            if (mSessions.get(uid) != this) return;
            mSessions.remove(uid);
            if (!died) token.unlinkToDeath(this, 0);
            arbiter.release(session);
        }

        @Override
        public void binderDied() {
            synchronized (mSessions) {
                releaseLocked(true);
            }
        }
    }
}
