package org.relaychat.agent.cloud;

import org.relaychat.agent.session.Clock;

import java.util.List;

/**
 * The order of a commit on the phone (the one-holder race of the lab's {@code rotate} case, fixed on iOS in
 * 3322130072): a page that rotates its refresh token around the hide must hand the cloud the new token, or the server
 * sees the old one reused and revokes the family. So:
 * <ol>
 * <li><b>fence</b>, awaited: no new request leaves the page (Android: every request answered 204, new fetch/XHR held
 *     in the page);</li>
 * <li><b>settle</b>: wait until no fetch/XHR is in flight for {@link #QUIET_MS}, at most {@link #MAX_SETTLE_MS} (held
 *     calls do not count): a refresh answered now writes its new token before the delta reads storage;</li>
 * <li>the <b>final delta</b>, storage and cookies, acknowledged;</li>
 * <li>the <b>commit</b>.</li>
 * </ol>
 * A refresh fired on {@code visibilitychange} after the fence stays held on the phone (the cloud refreshes itself).
 */
public final class CloudCommitSequence {
    public static final long QUIET_MS = 300;
    public static final long MAX_SETTLE_MS = 2_000;
    static final long POLL_MS = 50;

    /** The host's steps (Android: RelayCloudHandoff over CloudFence, CloudWebPage, CloudSync and the plugin). */
    public interface Steps {
        /** Fences the pages and waits until their in-page pause is in place. */
        void fence(List<String> keys);

        /** The fetch/XHR calls in flight now over the pages (held ones not counted); -1 when no page can tell. */
        int inFlight(List<String> keys);

        /** The final delta of each page, storage and cookies, sent and acknowledged. */
        void finalDelta(List<String> keys);

        /** {@code POST /v2/cloud/commit}. */
        void commit(List<String> keys);
    }

    private CloudCommitSequence() {
    }

    /** Runs the four steps in order; returns how long the settle waited (ms). */
    public static long run(List<String> keys, Steps steps, Clock clock) {
        steps.fence(keys);
        long waited = settle(keys, steps, clock);
        steps.finalDelta(keys);
        steps.commit(keys);
        return waited;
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
