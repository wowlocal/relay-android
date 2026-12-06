package org.relaychat.agent.cloud;

import org.junit.Test;
import org.relaychat.agent.session.Clock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The order of a commit (the lab's rotate case: a refresh-token family revoked when the commit's storage delta was taken
 * before the page wrote its new token, or after the commit): fence, settle the fetch/XHR in flight (300 ms quiet, at most
 * 2 s), the final delta with storage and cookies, then the commit.
 */
public class CloudCommitSequenceTest {
    static final class FakeClock implements Clock {
        long now = 1_000;

        @Override public long elapsedMs() { return now; }
        @Override public long wallMs() { return now; }
        @Override public void sleep(long ms) { now += ms; }
    }

    static final class Page implements CloudCommitSequence.Steps {
        final FakeClock clock;
        final List<String> log = new ArrayList<String>();
        /** In flight until then (elapsed ms), -1: none; {@code noHooks}: the page cannot tell. */
        long busyUntil = -1;
        boolean noHooks;
        /** The token the page holds: rotated when its refresh in flight is answered. */
        String token = "rt-1";
        String deltaToken;
        boolean fenced;

        Page(FakeClock clock) {
            this.clock = clock;
        }

        @Override
        public void fence(List<String> keys) {
            fenced = true;
            log.add("fence");
        }

        @Override
        public int inFlight(List<String> keys) {
            if (noHooks) return -1;
            if (busyUntil >= 0 && clock.now >= busyUntil) {
                // The refresh that left before the fence is answered: the page writes its new token.
                token = "rt-2";
                busyUntil = -1;
            }
            return busyUntil >= 0 ? 1 : 0;
        }

        @Override
        public void finalDelta(List<String> keys) {
            deltaToken = token;
            log.add("delta(storage+cookies)");
        }

        @Override
        public void commit(List<String> keys) {
            log.add("commit");
        }
    }

    @Test
    public void aRefreshInFlightAtTheFenceLandsInTheFinalDelta() {
        FakeClock clock = new FakeClock();
        Page p = new Page(clock);
        p.busyUntil = clock.now + 400; // a token refresh in flight when Relay is hidden
        long waited = CloudCommitSequence.run(Collections.singletonList("b/t"), p, clock);
        assertEquals(java.util.Arrays.asList("fence", "delta(storage+cookies)", "commit"), p.log);
        assertEquals("the cloud gets the rotated token", "rt-2", p.deltaToken);
        assertTrue("settled 300 ms after the last call ended (" + waited + ")", waited >= 400 + CloudCommitSequence.QUIET_MS && waited < 400 + CloudCommitSequence.QUIET_MS + 100);
    }

    @Test
    public void theSettleIsBounded() {
        FakeClock clock = new FakeClock();
        Page p = new Page(clock);
        p.busyUntil = clock.now + 60_000; // a long poll never ends
        long waited = CloudCommitSequence.run(Collections.singletonList("b/t"), p, clock);
        assertEquals(CloudCommitSequence.MAX_SETTLE_MS, waited);
        assertEquals("commit", p.log.get(p.log.size() - 1));
    }

    @Test
    public void aQuietPageWaitsTheQuietTimeOnlyAndAPageWithoutHooksNotAtAll() {
        FakeClock clock = new FakeClock();
        Page quiet = new Page(clock);
        assertEquals(CloudCommitSequence.QUIET_MS, CloudCommitSequence.run(Collections.singletonList("b/t"), quiet, clock));
        Page blind = new Page(clock);
        blind.noHooks = true;
        assertEquals(0, CloudCommitSequence.run(Collections.singletonList("b/t"), blind, clock));
        assertEquals(java.util.Arrays.asList("fence", "delta(storage+cookies)", "commit"), blind.log);
    }
}
