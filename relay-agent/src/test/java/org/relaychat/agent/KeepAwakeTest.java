package org.relaychat.agent;

import com.google.gson.JsonObject;

import org.junit.Before;
import org.junit.Test;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.session.KeepAwake;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Offscreen O3 (docs/relay/AGENT-OFFSCREEN.md §6.1, the probe's e3 matrix, review Important 5-7, D2, D3): the keep-awake
 * state machine. Every end state releases everything (the invariant after every IDLE); hand-over keeps only the
 * service with "needs you"; the gap counts from the last result and holds while a command runs or a claim is in
 * flight; no absolute run cap; holds are per account and an account switch releases the others.
 */
public class KeepAwakeTest {
    static final class ManualClock implements Clock {
        long now = 1_000;

        @Override public long elapsedMs() { return now; }
        @Override public long wallMs() { return now; }
        @Override public void sleep(long ms) { now += ms; }
    }

    static final class Effector implements KeepAwake.Effector {
        final List<KeepAwake.Holds> applied = new ArrayList<KeepAwake.Holds>();
        final List<String> notices = new ArrayList<String>();

        @Override public void apply(KeepAwake.Holds holds) { applied.add(holds); }
        @Override public void notice(String kind, int account, String bot, String host) { notices.add(kind + " " + account + " " + bot + " " + host); }

        KeepAwake.Holds last() { return applied.get(applied.size() - 1); }
    }

    ManualClock clock;
    Effector fx;
    KeepAwake k;
    final List<String> log = new ArrayList<String>();

    @Before
    public void setUp() {
        clock = new ManualClock();
        fx = new Effector();
        k = new KeepAwake(clock, null, fx, new KeepAwake.Log() {
            @Override
            public void log(String line) {
                log.add(line);
            }
        });
        k.fgsReport(true, "");
    }

    private void startRun() {
        k.commandStarted(0, "bot1", "Gepetto", "shop.example", clock.now + 60_000);
    }

    private void assertReleased(String after) {
        KeepAwake.Holds h = fx.last();
        assertTrue(after + ": nothing held: " + h.describe(), h.nothing());
        assertEquals(KeepAwake.State.IDLE, k.state(0));
        JsonObject s = k.debugState(0);
        assertEquals(after, "ok", s.get("invariant").getAsString());
        assertTrue(after + ": INVARIANT logged", log.get(log.size() - 1).contains("INVARIANT ok"));
    }

    @Test
    public void workingHoldsEverythingAndDoneReleases() {
        assertEquals(KeepAwake.State.IDLE, k.state(0));
        startRun();
        KeepAwake.Holds h = fx.last();
        assertTrue(h.screen);
        assertTrue(h.wakeLock);
        assertTrue(h.fgs);
        assertEquals("browsing", h.notification);
        assertEquals("Gepetto", h.bot);
        assertEquals("shop.example", h.host);
        assertTrue(h.forceVisible.contains(0));
        // Re-armed at the command start to remaining_ms + 210 s.
        assertEquals(60_000 + 210_000, h.wakeLockTimeoutMs);
        k.commandEnded(0, "shop.example");
        assertEquals("at a result, the margin alone", 210_000, fx.last().wakeLockTimeoutMs);
        k.end(0, "close");
        assertReleased("close");
    }

    @Test
    public void everyEndStateReleases() {
        for (String reason : new String[]{"stop", "close", "page_closed", "denied", "page_frozen", "page_crashed", "declined",
                "handover_browser_closed", "activity_destroyed", "session_stopped", "offscreen_off", "take_over", "notification_stop", "dead_man"}) {
            startRun();
            assertEquals(KeepAwake.State.WORKING, k.state(0));
            k.end(0, reason);
            assertReleased(reason);
        }
    }

    @Test
    public void gapCountsFromTheLastResultAndHoldsWhileBusy() {
        k.commandStarted(0, "bot1", "Gepetto", "shop.example", clock.now + 900_000);
        clock.now += 400_000;
        assertNull("a running command holds (until its deadline + grace)", k.tick(0, true));
        k.commandEnded(0, null);
        clock.now += 179_000;
        assertNull(k.tick(0, false));
        k.noteClaim(0);
        clock.now += 179_000;
        assertNull("a claim starts the gap over", k.tick(0, false));
        clock.now += 10_000;
        assertNull("a claim in flight or a queued command holds", k.tick(0, true));
        assertEquals("idle", k.tick(0, false));
        assertReleased("idle");
        assertTrue("in front: no stopped notice", fx.notices.isEmpty());
    }

    @Test
    public void gapInTheBackgroundLeavesAStoppedNotice() {
        startRun();
        k.commandEnded(0, null);
        k.setForeground(false);
        clock.now += 181_000;
        assertEquals("idle", k.tick(0, false));
        assertEquals(1, fx.notices.size());
        assertTrue(fx.notices.get(0).startsWith("stopped 0 Gepetto"));
        assertReleased("idle");
    }

    @Test
    public void aCommandPastItsDeadlineEndsTheRun() {
        k.commandStarted(0, "bot1", "Gepetto", "shop.example", clock.now + 20_000);
        clock.now += 49_000;
        assertNull(k.tick(0, true));
        clock.now += 2_000;
        assertEquals("deadline", k.tick(0, true));
        assertReleased("deadline");
    }

    @Test
    public void noAbsoluteCapWhileCommandsKeepComing() {
        // D2: a run that keeps issuing commands keeps the phone working (two hours of commands every 60 s).
        startRun();
        for (int i = 0; i < 120; i++) {
            k.commandEnded(0, null);
            clock.now += 60_000;
            assertNull(k.tick(0, false));
            k.commandStarted(0, "bot1", "Gepetto", "shop.example", clock.now + 30_000);
        }
        assertEquals(KeepAwake.State.WORKING, k.state(0));
        assertTrue(fx.last().wakeLock);
    }

    @Test
    public void handOverKeepsOnlyTheServiceThenDoneReacquires() {
        startRun();
        k.commandEnded(0, null);
        k.handOver(0, "Please sign in to GitHub", true);
        KeepAwake.Holds h = fx.last();
        assertEquals(KeepAwake.State.WAITING_PERSON, k.state(0));
        assertFalse("no screen", h.screen);
        assertFalse("no wake lock", h.wakeLock);
        assertTrue("forceVisible off", h.forceVisible.isEmpty());
        assertTrue("the service stays", h.fgs);
        assertEquals("needs_you", h.notification);
        assertEquals("Please sign in to GitHub", h.message);
        assertTrue(h.declinable);
        // The gap does not run while the person has the page.
        clock.now += 300_000;
        assertNull(k.tick(0, false));
        // A command while the person has the page does not start working.
        k.commandStarted(0, "bot1", "Gepetto", "shop.example", clock.now + 30_000);
        assertEquals(KeepAwake.State.WAITING_PERSON, k.state(0));
        k.handOverDone(0);
        h = fx.last();
        assertEquals(KeepAwake.State.WORKING, k.state(0));
        assertTrue(h.screen && h.wakeLock && h.fgs);
        assertEquals("browsing", h.notification);
        // The gap starts at Done.
        clock.now += 179_000;
        assertNull(k.tick(0, false));
        clock.now += 2_000;
        assertEquals("idle", k.tick(0, false));
        assertReleased("idle after Done");
        JsonObject hold = k.debugState(0).getAsJsonArray("holds").get(0).getAsJsonObject();
        assertEquals("idle", hold.get("reason").getAsString());
        assertEquals("the waiting time is logged", 300_000, hold.get("waitingMs").getAsLong());
        assertEquals(181_000, hold.get("workingMs").getAsLong());
    }

    @Test
    public void handOverCapStopsTheServiceButKeepsAPlainNotification() {
        startRun();
        k.handOver(0, "Solve the captcha", false);
        clock.now += 599_000;
        assertNull(k.tick(0, false));
        assertTrue(k.claimsInBackground(0, "bot1"));
        clock.now += 2_000;
        assertNull(k.tick(0, false));
        KeepAwake.Holds h = fx.last();
        assertFalse("the service stopped (D3)", h.fgs);
        assertTrue("a plain needs-you stays", h.needsYouPlain);
        assertEquals("none", h.notification);
        assertEquals("the hand-over itself stays open", KeepAwake.State.WAITING_PERSON, k.state(0));
        assertFalse("no background claims without the service", k.claimsInBackground(0, "bot1"));
        k.end(0, "handover_stopped");
        assertReleased("stop after the cap");
    }

    @Test
    public void handOverThenStopAndDoubleEventsAreHarmless() {
        startRun();
        startRun();
        k.handOver(0, "x", false);
        k.handOver(0, "x", false);
        k.end(0, "stop");
        assertReleased("hand-over then stop");
        k.end(0, "stop");
        k.handOverDone(0);
        k.commandEnded(0, null);
        assertEquals(KeepAwake.State.IDLE, k.state(0));
        assertTrue(fx.last().nothing());
    }

    @Test
    public void aConsentWaitNeverStartsARunAndNoHandOverFromIdle() {
        // The session starts a run only in execute (after consent); a hand-over or a result without a run does nothing.
        k.handOver(0, "x", false);
        k.commandEnded(0, null);
        k.noteClaim(0);
        assertNull(k.tick(0, false));
        assertEquals(KeepAwake.State.IDLE, k.state(0));
        assertTrue(fx.last().nothing());
    }

    @Test
    public void accountsAreCountedAndASwitchReleasesTheOthers() {
        k.commandStarted(0, "bot1", "Gepetto", "a.example", clock.now + 30_000);
        k.commandStarted(1, "bot2", "Carl", "b.example", clock.now + 30_000);
        assertTrue(fx.last().forceVisible.contains(0) && fx.last().forceVisible.contains(1));
        k.end(1, "stop");
        assertTrue("account 0 still holds", fx.last().screen);
        assertEquals("[0]", fx.last().forceVisible.toString());
        k.commandStarted(1, "bot2", "Carl", "b.example", clock.now + 30_000);
        k.endOthers(1, "account_switch");
        assertEquals(KeepAwake.State.IDLE, k.state(0));
        assertEquals(KeepAwake.State.WORKING, k.state(1));
        assertEquals("[1]", fx.last().forceVisible.toString());
        k.endAll("activity_destroyed");
        assertTrue(fx.last().nothing());
    }

    @Test
    public void backgroundClaimsOnlyForTheRunsBotWithTheService() {
        assertFalse("no run", k.claimsInBackground(0, "bot1"));
        startRun();
        assertTrue(k.claimsInBackground(0, "bot1"));
        assertFalse("another bot", k.claimsInBackground(0, "bot2"));
        assertFalse("another account", k.claimsInBackground(1, "bot1"));
        assertTrue(k.workingWithService());
        k.fgsReport(false, "ForegroundServiceStartNotAllowedException");
        assertFalse("the service failed: the fallback", k.claimsInBackground(0, "bot1"));
        assertFalse(k.workingWithService());
        assertEquals("ForegroundServiceStartNotAllowedException", k.debugState(0).get("fgsStartError").getAsString());
        // The fallback's paused notice while Relay is in the background, gone when it is in front.
        assertFalse(fx.last().paused);
        k.setForeground(false);
        assertTrue(fx.last().paused);
        k.setForeground(true);
        assertFalse(fx.last().paused);
        k.end(0, "stop");
        assertReleased("stop in the fallback");
    }

    @Test
    public void theDeadManIsTiedToTheGapNotARunLength() {
        startRun();
        assertEquals(60_000 + 210_000, fx.last().deadManMs);
        k.commandEnded(0, null);
        assertEquals(210_000, fx.last().deadManMs);
        k.handOver(0, "x", false);
        assertEquals("the hand-over cap + 30 s", 630_000, fx.last().deadManMs);
    }
}
