package org.relaychat.agent.page;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Waits for a latch for at most {@code limitMs} of foreground time (iOS {@code ForegroundWatchdog}): 0.25 s ticks, only
 * ticks while the app is in front count, and a gap between two ticks (the process was stopped) counts as two ticks at
 * most.
 */
public final class ForegroundWatchdog {
    static final long TICK_MS = 250;

    private ForegroundWatchdog() {
    }

    /** True when the latch opened, false when the foreground time ran out. */
    public static boolean await(CountDownLatch latch, long limitMs, Foreground foreground) throws InterruptedException {
        long counted = 0;
        long last = System.nanoTime();
        while (true) {
            if (latch.await(TICK_MS, TimeUnit.MILLISECONDS)) {
                return true;
            }
            long now = System.nanoTime();
            long gap = (now - last) / 1_000_000L;
            last = now;
            if (foreground.isForeground()) {
                counted += Math.min(gap, 2 * TICK_MS);
            }
            if (counted >= limitMs) {
                return latch.getCount() == 0;
            }
        }
    }
}
