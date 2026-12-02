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
        return await(latch, limitMs, foreground, null);
    }

    /** {@link #await(CountDownLatch, long, Foreground)}, adding the foreground time counted to {@code spent[0]}. */
    public static boolean await(CountDownLatch latch, long limitMs, Foreground foreground, long[] spent) throws InterruptedException {
        return awaitCounting(latch, limitMs, foreground, spent);
    }

    private static boolean awaitCounting(CountDownLatch latch, long limitMs, Foreground foreground, long[] spent) throws InterruptedException {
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
                long add = Math.min(gap, 2 * TICK_MS);
                counted += add;
                if (spent != null) spent[0] += add;
            }
            if (counted >= limitMs) {
                return latch.getCount() == 0;
            }
        }
    }
}
