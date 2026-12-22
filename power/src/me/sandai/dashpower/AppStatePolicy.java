/* Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.dashpower;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/** Resumed activities, including multiple windows/users. Owned by the thermal worker. */
final class AppStatePolicy {
    interface Transport {
        void notify(Activity activity, boolean resumed) throws Exception;
    }

    static final class Activity {
        final String packageName;
        final String activityName;
        final int pid;
        final int uid;
        final int activityId;

        Activity(String packageName, String activityName, int pid, int uid, int activityId) {
            this.packageName = packageName;
            this.activityName = activityName;
            this.pid = pid;
            this.uid = uid;
            this.activityId = activityId;
        }

        long key() {
            return ((long) pid << 32) | (activityId & 0xffffffffL);
        }
    }

    private final Map<Long, Activity> resumed = new LinkedHashMap<>();
    private final Set<Activity> reported = new LinkedHashSet<>();

    void update(Activity activity, boolean isResumed) {
        if (isResumed) resumed.putIfAbsent(activity.key(), activity);
        else resumed.remove(activity.key());
    }

    void disconnected() {
        reported.clear();
    }

    // With the same HAL, resend only changes that failed to queue, including a pause.
    void sync(Transport transport) throws Exception {
        for (var it = reported.iterator(); it.hasNext();) {
            Activity activity = it.next();
            if (resumed.get(activity.key()) != activity) {
                transport.notify(activity, false);
                it.remove();
            }
        }
        for (Activity activity : resumed.values()) {
            if (!reported.contains(activity)) {
                transport.notify(activity, true);
                reported.add(activity);
            }
        }
    }

    /** Match the focused component and full user UID; reject ambiguous process identities. */
    int resumedPid(String packageName, String activityName, int uid) {
        int pid = 0;
        for (Activity activity : resumed.values()) {
            if (activity.uid != uid || !activity.packageName.equals(packageName)
                    || !activity.activityName.equals(activityName)) continue;
            if (activity.pid <= 0 || (pid != 0 && pid != activity.pid)) return 0;
            pid = activity.pid;
        }
        return pid;
    }

    int resumedCount() {
        return resumed.size();
    }
}
