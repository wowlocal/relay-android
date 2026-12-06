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
 * 2 s), the final delta with storage and cookies (pages in parallel, the ack awaited at most 2 s), then the commit.
 */
public class CloudCommitSequenceTest {
    static final class FakeClock implements Clock {
        long now = 1_000;

        @Override public long elapsedMs() { return now; }
        @Override public long wallMs() { return now; }
        @Override public void sleep(long ms) { now += ms; }
    }

    static class Page implements CloudCommitSequence.Steps {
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
        public boolean finalDelta(String key, long timeoutMs) {
            deltaToken = token;
            log.add("delta(storage+cookies)");
            return true;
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

    /** A page whose final delta answers after {@code ms} (wall time); never when {@code ms} &lt; 0 (the service blackholed). */
    static final class Delta extends Page {
        final java.util.Map<String, Long> ackAfter = new java.util.HashMap<String, Long>();
        final java.util.concurrent.CountDownLatch never = new java.util.concurrent.CountDownLatch(1);
        final java.util.Set<String> threads = Collections.synchronizedSet(new java.util.HashSet<String>());

        Delta(FakeClock clock) {
            super(clock);
        }

        @Override
        public boolean finalDelta(String key, long timeoutMs) {
            threads.add(Thread.currentThread().getName() + "@" + System.identityHashCode(Thread.currentThread()));
            long ms = ackAfter.get(key);
            try {
                if (ms < 0) {
                    never.await(); // the socket is blackholed: no ack, ever (the host's own wait is bounded too)
                    return false;
                }
                Thread.sleep(ms);
                return true;
            } catch (InterruptedException e) {
                return false;
            }
        }

        @Override
        public synchronized void commit(List<String> keys) {
            super.commit(keys);
        }
    }

    @Test
    public void noAckFromTheServiceDoesNotHoldTheCommit() {
        FakeClock clock = new FakeClock();
        Delta p = new Delta(clock);
        p.ackAfter.put("b/t", -1L);
        long t0 = System.nanoTime();
        CloudCommitSequence.run(Collections.singletonList("b/t"), p, clock, 200);
        long tookMs = (System.nanoTime() - t0) / 1_000_000;
        assertEquals("commit", p.log.get(p.log.size() - 1));
        assertTrue("the commit went on after the bound (" + tookMs + " ms)", tookMs >= 190 && tookMs < 1_500);
        p.never.countDown();
    }

    @Test
    public void theFinalDeltasRunInParallelAndSayWhichWereAcknowledged() {
        FakeClock clock = new FakeClock();
        Delta p = new Delta(clock);
        p.ackAfter.put("b/a", 300L);
        p.ackAfter.put("b/b", 300L);
        p.ackAfter.put("b/c", -1L);
        long t0 = System.nanoTime();
        List<String> acked = CloudCommitSequence.finalDeltas(java.util.Arrays.asList("b/a", "b/b", "b/c"), p, 1_000);
        long tookMs = (System.nanoTime() - t0) / 1_000_000;
        p.never.countDown();
        Collections.sort(acked);
        assertEquals(java.util.Arrays.asList("b/a", "b/b"), acked);
        assertEquals("one thread per page", 3, p.threads.size());
        assertTrue("the whole step waits its bound once, not per page (" + tookMs + " ms)", tookMs >= 990 && tookMs < 2_000);
        long t1 = System.nanoTime();
        p.ackAfter.put("b/c", 300L);
        acked = CloudCommitSequence.finalDeltas(java.util.Arrays.asList("b/a", "b/b", "b/c"), p, 2_000);
        long allMs = (System.nanoTime() - t1) / 1_000_000;
        assertEquals(3, acked.size());
        assertTrue("acknowledged pages end the wait early, in parallel (" + allMs + " ms)", allMs >= 290 && allMs < 800);
    }

    @Test
    public void theDefaultBoundIsTwoSeconds() {
        assertEquals(2_000, CloudCommitSequence.FINAL_DELTA_MS);
    }
}
