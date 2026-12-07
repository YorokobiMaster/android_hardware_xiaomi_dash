/*
 * Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */

package me.sandai.dashled;

import android.app.AlarmManager;
import android.os.Handler;
import android.os.SystemClock;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/** Highest category with content wins, then newest submission in that category. */
public final class LedArbiter {
    static final int CATEGORY_THIRD_PARTY = 0;
    static final int CATEGORY_NOTIFICATION = 1;
    static final int CATEGORY_CAMERA_COUNTDOWN = 2;
    private static final int NOTIFICATION_CLEANUP_MS = 500;

    private final Aw21024Backend mBackend;
    private final Handler mHandler;
    private final AlarmManager mAlarmManager;
    private final LongSupplier mElapsedRealtime;
    private final List<Session> mSessions = new ArrayList<>();

    private boolean mOutputEnabled = true;
    private long mNextSeq;
    private Session mRendered;
    private long mRenderedSeq = -1;
    private Playback mPlayback;
    private Session mNotification;

    public final class Session {
        private final int category;
        private long seq;
        private int[] colors;
        private int[] levels;
        private Breath breath;

        private Session(int category) {
            this.category = category;
        }
    }

    public LedArbiter(Aw21024Backend backend, Handler handler, AlarmManager alarmManager) {
        this(backend, handler, alarmManager, SystemClock::elapsedRealtime);
    }

    LedArbiter(Aw21024Backend backend, Handler handler, AlarmManager alarmManager,
            LongSupplier elapsedRealtime) {
        mBackend = backend;
        mHandler = handler;
        mAlarmManager = alarmManager;
        mElapsedRealtime = elapsedRealtime;
    }

    public synchronized Session acquire(int category) {
        Session session = new Session(category);
        mSessions.add(session);
        return session;
    }

    // Producers transfer ownership of fresh arrays; Binder input is snapshotted by the service.
    synchronized void setFrame(Session session, int[] colors, int[] levels) {
        checkLive(session);
        clearContentLocked(session);
        session.colors = colors;
        session.levels = levels;
        session.seq = mNextSeq++;
        renderLocked();
    }

    synchronized void playBreath(Session session, int[] colors, int peak, int period, int repeats) {
        checkLive(session);
        clearContentLocked(session);
        session.colors = colors;
        session.breath = new Breath(session, peak, period, repeats);
        session.seq = mNextSeq++;
        renderLocked();
    }

    synchronized void playNotification(int[] colors, int peak, int period, int repeats) {
        if (!mOutputEnabled) return;
        discardNotificationLocked();
        Session s = acquire(CATEGORY_NOTIFICATION);
        mNotification = s;
        s.colors = colors;
        s.seq = mNextSeq++;
        s.breath = new NotificationPulse(s, peak, period, repeats);
        renderLocked();
    }

    public synchronized void clear(Session session) {
        checkLive(session);
        clearContentLocked(session);
        renderLocked();
    }

    public synchronized void release(Session session) {
        if (!mSessions.remove(session)) return;
        clearContentLocked(session);
        renderLocked();
    }

    private void checkLive(Session session) {
        if (!mSessions.contains(session)) throw new IllegalStateException("Session released");
    }

    public synchronized void setOutputEnabled(boolean enabled) {
        if (mOutputEnabled == enabled) return;
        mOutputEnabled = enabled;
        if (!enabled) discardNotificationLocked();
        renderLocked();
    }

    public synchronized void onWake() {
        renderLocked();
    }

    private void clearContentLocked(Session s) {
        if (s.breath != null) s.breath.cancelExpiryLocked();
        s.breath = null;
        s.colors = null;
        s.levels = null;
    }

    private void discardNotificationLocked() {
        if (mNotification == null) return;
        clearContentLocked(mNotification);
        mSessions.remove(mNotification);
        mNotification = null;
    }

    private void endBreathLocked(Session s) {
        if (s == mNotification) discardNotificationLocked();
        else clearContentLocked(s);
    }

    private void renderLocked() {
        long now = mElapsedRealtime.getAsLong();
        Session active = null;
        for (int i = mSessions.size() - 1; i >= 0; i--) {
            Session s = mSessions.get(i);
            Breath b = s.breath;
            if (b != null && ((b.expiresMs >= 0 && now >= b.expiresMs)
                    || (s != mRendered && b.budgetEndMs >= 0 && !(b instanceof NotificationPulse)
                            && b.budgetEndMs - now < Aw21024Backend.estimateBpcCycleMs(b.period)))) {
                endBreathLocked(s);
            }
            if (!mOutputEnabled || s.colors == null) continue;
            if (active == null || s.category > active.category
                    || (s.category == active.category && s.seq > active.seq)) active = s;
        }
        for (Session s : mSessions) {
            if (s != active && s.breath != null) s.breath.hiddenLocked();
        }

        if (active == mRendered && (active == null || active.seq == mRenderedSeq)) return;
        mRendered = active;
        mRenderedSeq = active == null ? -1 : active.seq;
        mPlayback = null;
        if (active == null) {
            mBackend.submitOff();
        } else if (active.breath != null) {
            Breath b = active.breath;
            mPlayback = new Playback(b);
            mBackend.submitBreath(active.colors, b.peak, b.period, b.repeats,
                    b instanceof NotificationPulse, mPlayback);
        } else {
            Session owner = active;
            long seq = owner.seq;
            mBackend.submitFrame(owner.colors, owner.levels, () -> {
                synchronized (LedArbiter.this) {
                    if (mRendered == owner && mRenderedSeq == seq) mRenderedSeq = -1;
                }
            });
        }
    }

    /** A finite request has one elapsed-time budget across all its render generations. */
    private class Breath implements Runnable, AlarmManager.OnAlarmListener {
        final Session session;
        final int peak, period, repeats;
        final long durationMs;
        final long acceptedMs = mElapsedRealtime.getAsLong();
        long budgetEndMs = -1;
        long expiresMs = -1;

        Breath(Session s, int peak, int period, int repeats) {
            this.session = s;
            this.peak = peak;
            this.period = period;
            this.repeats = repeats;
            durationMs = (long) Aw21024Backend.estimateBpcCycleMs(period) * repeats;
        }

        int cleanupMarginMs() {
            return 0;
        }

        void hiddenLocked() {
            if (repeats != 0 && budgetEndMs < 0) {
                budgetEndMs = acceptedMs + durationMs;
                scheduleExpiryLocked(budgetEndMs + cleanupMarginMs());
            }
        }

        void startedLocked(long now, long playedMs) {
            if (repeats == 0) return;
            if (budgetEndMs < 0) budgetEndMs = now + durationMs;
            scheduleExpiryLocked(cleanupMarginMs() == 0 ? Math.min(budgetEndMs, now + playedMs)
                    : budgetEndMs + cleanupMarginMs());
        }

        void cancelExpiryLocked() {
            if (expiresMs < 0) return;
            mHandler.removeCallbacks(this);
            mAlarmManager.cancel(this);
            expiresMs = -1;
        }

        void scheduleExpiryLocked(long deadline) {
            if (expiresMs == deadline) return;
            cancelExpiryLocked();
            expiresMs = deadline;
            mHandler.postDelayed(this, Math.max(0, deadline - mElapsedRealtime.getAsLong()));
            mAlarmManager.setExact(AlarmManager.ELAPSED_REALTIME, deadline, "DashLed:breath",
                    this, mHandler);
        }

        @Override
        public void onAlarm() {
            run();
        }

        @Override
        public void run() {
            synchronized (LedArbiter.this) {
                if (session.breath == this) renderLocked();
            }
        }
    }

    private final class NotificationPulse extends Breath {
        NotificationPulse(Session s, int peak, int period, int repeats) {
            super(s, peak, period, repeats);
            // Bound time spent waiting for the first hardware start as well.
            scheduleExpiryLocked(acceptedMs + durationMs + NOTIFICATION_CLEANUP_MS);
        }

        @Override
        int cleanupMarginMs() {
            return NOTIFICATION_CLEANUP_MS;
        }
    }

    /** One handoff to the chip. Preemption invalidates this object, not the request's budget. */
    private final class Playback implements Aw21024Backend.PlaybackWindow {
        private final Breath breath;

        Playback(Breath breath) {
            this.breath = breath;
        }

        private long remainingLocked(long now) {
            if (mPlayback != this || (breath.expiresMs >= 0 && now >= breath.expiresMs)) return 0;
            if (breath.repeats == 0) return Long.MAX_VALUE;
            return breath.budgetEndMs < 0 ? breath.durationMs : breath.budgetEndMs - now;
        }

        @Override
        public long remainingMs() {
            synchronized (LedArbiter.this) {
                return remainingLocked(mElapsedRealtime.getAsLong());
            }
        }

        @Override
        public boolean tryStart(long duration, Aw21024Backend.Write patgo) throws IOException {
            synchronized (LedArbiter.this) {
                long remaining = remainingLocked(mElapsedRealtime.getAsLong());
                if (remaining <= 0 || duration - breath.cleanupMarginMs() > remaining) return false;
                patgo.run();
                breath.startedLocked(mElapsedRealtime.getAsLong(), duration);
                return true;
            }
        }

        @Override
        public void failed() {
            synchronized (LedArbiter.this) {
                if (mPlayback != this) return;
                endBreathLocked(breath.session);
                renderLocked();
            }
        }
    }
}
