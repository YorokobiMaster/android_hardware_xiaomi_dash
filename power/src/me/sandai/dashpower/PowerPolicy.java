/* Copyright (C) 2026 YorokobiMaster
 * SPDX-License-Identifier: Apache-2.0
 */
package me.sandai.dashpower;

import me.sandai.power.PulsePolicy;

/** MTK launch and internal-display gesture parameters. */
final class PowerPolicy extends PulsePolicy {
    static final int LAUNCH_HINT = 21;
    static final int FLING_HINT = 900;
    static final int LAUNCH_MS = 10_000;
    static final int MAX_FLING_MS = 5_000;

    PowerPolicy(Worker worker, Transport transport) {
        super(worker, transport, LAUNCH_HINT, LAUNCH_MS, FLING_HINT);
    }

    @Override protected int flingDuration(int displayId, int durationMs) {
        if (displayId != 0 || durationMs <= 0) return 0;
        return Math.min(durationMs, MAX_FLING_MS) + 160;
    }
}
