package org.relaychat.agent.cloud;

import org.relaychat.agent.session.Clock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The order of a commit on the phone (the one-holder race of the lab's {@code rotate} case, fixed on iOS in
 * 3322130072): a page that rotates its refresh token around the hide must hand the cloud the new token, or the server
 * sees the old one reused and revokes the family. So:
 * <ol>
 * <li><b>fence</b>, awaited: no new request leaves the page (Android: every request answered 204, new fetch/XHR held
 *     in the page);</li>
 * <li><b>settle</b>: wait until no fetch/XHR is in flight for {@link #QUIET_MS}, at most {@link #MAX_SETTLE_MS} (held
 *     calls do not count): a refresh answered now writes its new token before the delta reads storage;</li>
 * <li>the <b>final delta</b>, storage and cookies, all pages in parallel, each waiting for the service's ack at most
 *     {@link #FINAL_DELTA_MS}: the commit never depends on the service (a socket down at the hide); without the ack the
 *     shadow is a little behind and the take-back's merge covers it (iOS does the same);</li>
 * <li>the <b>commit</b>.</li>
 * </ol>
 * A refresh fired on {@code visibilitychange} after the fence stays held on the phone (the cloud refreshes itself).
 */
public final class CloudCommitSequence {
    public static final long QUIET_MS = 300;
    public static final long MAX_SETTLE_MS = 2_000;
    /** The final delta's wait for the service's ack, per page (pages in parallel). */
    public static final long FINAL_DELTA_MS = 2_000;
    static final long POLL_MS = 50;

    /** The host's steps (Android: RelayCloudHandoff over CloudFence, CloudWebPage, CloudSync and the plugin). */
    public interface Steps {
        /** Fences the pages and waits until their in-page pause is in place. */
        void fence(List<String> keys);

        /** The fetch/XHR calls in flight now over the pages (held ones not counted); -1 when no page can tell. */
        int inFlight(List<String> keys);

        /**
         * One page's final delta, storage and cookies, sent; waits for the service's ack at most {@code timeoutMs}.
         * True when acknowledged. Called on a thread of its own per page.
         */
        boolean finalDelta(String key, long timeoutMs);

        /** {@code POST /v2/cloud/commit}. */
        void commit(List<String> keys);
    }

    private CloudCommitSequence() {
    }

    /** Runs the four steps in order; returns how long the settle waited (ms). */
    public static long run(List<String> keys, Steps steps, Clock clock) {
        return run(keys, steps, clock, FINAL_DELTA_MS);
    }

    public static long run(List<String> keys, Steps steps, Clock clock, long finalDeltaMs) {
        steps.fence(keys);
        long waited = settle(keys, steps, clock);
        finalDeltas(keys, steps, finalDeltaMs);
        steps.commit(keys);
        return waited;
    }

    /**
     * The final deltas of {@code keys} in parallel, waiting at most {@code timeoutMs} in all (wall time); the pages
     * acknowledged by then. A page whose ack has not come is left behind (its step ends on its own bound).
     */
    public static List<String> finalDeltas(List<String> keys, final Steps steps, final long timeoutMs) {
        final List<String> acked = Collections.synchronizedList(new ArrayList<String>());
        if (keys.isEmpty()) return acked;
        final CountDownLatch done = new CountDownLatch(keys.size());
        for (final String key : keys) {
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (steps.finalDelta(key, timeoutMs)) acked.add(key);
                    } catch (Throwable ignored) {
                        // no ack: the commit goes on
                    } finally {
                        done.countDown();
                    }
                }
            }, "relay-cloud-final-delta");
            t.setDaemon(true);
            t.start();
        }
        try {
            done.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        synchronized (acked) {
            return new ArrayList<String>(acked);
        }
    }

    /** Waits until nothing is in flight for {@link #QUIET_MS} (at most {@link #MAX_SETTLE_MS}); the time waited. */
    public static long settle(List<String> keys, Steps steps, Clock clock) {
        long start = clock.elapsedMs();
        long quietSince = -1;
        while (true) {
            long now = clock.elapsedMs();
            if (now - start >= MAX_SETTLE_MS) return now - start;
            int n = steps.inFlight(keys);
            if (n < 0) return now - start; // no page can tell (no hooks): nothing to wait for
            if (n > 0) {
                quietSince = -1;
            } else if (quietSince < 0) {
                quietSince = now;
            } else if (now - quietSince >= QUIET_MS) {
                return now - start;
            }
            try {
                clock.sleep(POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return clock.elapsedMs() - start;
            }
        }
    }
}
