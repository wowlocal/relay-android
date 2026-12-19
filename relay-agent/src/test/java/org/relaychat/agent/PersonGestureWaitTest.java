package org.relaychat.agent;

import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.session.AgentSession;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.store.KeyValueStore;
import org.relaychat.agent.session.PersonGestureWait;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * rc-3 BROW-073 (owner: «сложно смахнуть, особенно когда агент управляет страницей и скроллит где-то вниз»): while the
 * person's finger is on the agent's page (a drag of the sheet or the page) or the sheet settles, a page-moving command
 * waits until the gesture ends (at most 15 s); reads never wait; the session is neither paused nor stopped.
 */
public class PersonGestureWaitTest {
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();

    @After
    public void tearDown() {
        for (Fakes.Device d : devices) d.session.stop();
    }

    /** A clock whose sleeps only advance its time. */
    static final class StepClock implements Clock {
        long now;
        final List<Long> sleeps = new ArrayList<Long>();

        @Override public long elapsedMs() { return now; }
        @Override public long wallMs() { return now; }
        @Override public void sleep(long ms) { sleeps.add(ms); now += ms; }
    }

    /** A gesture that lasts {@code looks} looks, or for ever (-1). */
    static class Gesture implements PersonGestureWait.Probe {
        int looks;
        boolean interrupted;
        int asked;

        Gesture(int looks) { this.looks = looks; }

        @Override
        public boolean gesture() {
            asked++;
            if (looks < 0) return true;
            return looks-- > 0;
        }

        @Override
        public boolean interrupted() { return interrupted; }
    }

    // The rule

    @Test
    public void pageMovingCommandsWaitAndReadsDoNot() {
        for (String action : Arrays.asList("open", "navigate", "click", "tap_at", "hover", "type", "select", "set_checked",
                "scroll", "scroll_to", "press", "back", "forward", "reload")) {
            assertTrue(action, PersonGestureWait.waits(action));
        }
        for (String action : Arrays.asList("snapshot", "status", "screenshot", "extract", "wait", "hand_over", "close",
                "console", "eval", null)) {
            assertFalse(String.valueOf(action), PersonGestureWait.waits(action));
        }
    }

    @Test
    public void noGestureNoWait() throws Exception {
        StepClock clock = new StepClock();
        Gesture g = new Gesture(0);
        assertEquals(0, PersonGestureWait.await(g, clock, 15_000, 50));
        assertEquals("not a single sleep", 0, clock.sleeps.size());
        assertEquals(1, g.asked);
    }

    @Test
    public void waitsUntilTheFingerLiftsAndTheSheetSettles() throws Exception {
        StepClock clock = new StepClock();
        // Down for the first look and 9 more (a drag, then the sheet settling): 10 sleeps of 50 ms.
        Gesture g = new Gesture(10);
        assertEquals(500, PersonGestureWait.await(g, clock, 15_000, 50));
        assertEquals(10, clock.sleeps.size());
    }

    @Test
    public void aFingerThatStaysDownBlocksAtMost15Seconds() throws Exception {
        StepClock clock = new StepClock();
        Gesture g = new Gesture(-1);
        assertEquals(PersonGestureWait.MAX_WAIT_MS, PersonGestureWait.await(g, clock, PersonGestureWait.MAX_WAIT_MS, 50));
        assertEquals(15_000L, clock.now);
    }

    @Test
    public void aStopEndsTheWait() throws Exception {
        StepClock clock = new StepClock();
        Gesture g = new Gesture(-1) {
            @Override
            public boolean interrupted() {
                return clock.now >= 200;
            }
        };
        assertEquals(200, PersonGestureWait.await(g, clock, 15_000, 50));
    }

    @Test
    public void theTimingDefaultsTo15Seconds() {
        assertEquals(15_000L, new AgentSession.Timing().personGestureMaxWaitMs);
    }

    // The session

    private Fakes.Device device(FakePlugin plugin, long maxWaitMs) {
        AgentSession.Timing timing = Fakes.fastTiming();
        timing.personGestureMaxWaitMs = maxWaitMs;
        Fakes.Device d = new Fakes.Device("gesture-" + devices.size(), plugin, new KeyValueStore.Memory(), new KeyValueStore.Memory(), timing);
        devices.add(d);
        return d;
    }

    private static FakePlugin.Record send(FakePlugin plugin, String action, String args) {
        return plugin.send(System.nanoTime() + "-" + action, action, args != null ? Fakes.args(args) : null, 20_000);
    }

    private static boolean answered(final FakePlugin.Record r, long ms) {
        return Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, ms);
    }

    @Test
    public void theAgentsScrollWaitsForThePersonsDragThenRuns() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 15_000);
        a.openPage();
        FakePlugin.Record first = send(plugin, "snapshot", null);
        assertTrue("the first read answers", answered(first, 8_000));
        // The person drags the sheet by its header while the agent wants to scroll.
        a.screens.gesture = true;
        FakePlugin.Record scroll = send(plugin, "scroll", "{\"direction\":\"down\"}");
        assertFalse("the scroll waits while the finger is down", answered(scroll, 1_200));
        for (String call : new ArrayList<String>(a.screens.page.runtime.calls)) {
            assertFalse("the page was not scrolled under the finger: " + call, call.startsWith("scroll"));
        }
        assertTrue("the task's page was asked about", a.screens.gestureAsked.contains(a.screens.page));
        // A read meanwhile answers at once.
        FakePlugin.Record read = send(plugin, "status", null);
        a.screens.gesture = false;
        assertTrue("the scroll runs once the finger lifts", answered(scroll, 8_000));
        JsonObject result = scroll.resultJson();
        assertTrue(result.toString(), result.get("ok").getAsBoolean());
        assertTrue("the read answered", answered(read, 8_000));
        assertFalse("not paused: the person never took the page", a.session.debugState().get("pausedByTouch").getAsBoolean());
        assertTrue(a.session.debugState().toString(), a.session.debugState().toString().contains("waited"));
    }

    @Test
    public void readsNeverWaitForTheGesture() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 15_000);
        a.openPage();
        FakePlugin.Record first = send(plugin, "snapshot", null);
        assertTrue(answered(first, 8_000));
        a.screens.gesture = true;
        FakePlugin.Record read = send(plugin, "snapshot", null);
        assertTrue("a snapshot answers while the finger is down", answered(read, 4_000));
        a.screens.gesture = false;
    }

    @Test
    public void aRestingFingerDelaysTheCommandOnlyUpToTheCap() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 600);
        a.openPage();
        FakePlugin.Record first = send(plugin, "snapshot", null);
        assertTrue(answered(first, 8_000));
        a.screens.gesture = true;
        FakePlugin.Record click = send(plugin, "click", "{\"index\":0}");
        assertTrue("past the cap the command acts anyway", answered(click, 8_000));
        assertTrue(click.resultJson().toString(), click.resultJson().get("ok").getAsBoolean());
        a.screens.gesture = false;
    }

    // Review of dd4370d50: what the person did during the wait wins (■ and ✋ on the dock are such a gesture).

    private static String error(FakePlugin.Record r) {
        JsonObject o = r.resultJson();
        return o.has("error") && !o.get("error").isJsonNull() ? o.get("error").getAsString() : (o.get("ok").getAsBoolean() ? "ok" : "?");
    }

    private static boolean scrolled(Fakes.Device a) {
        for (String call : new ArrayList<String>(a.screens.page.runtime.calls)) {
            if (call.startsWith("scroll")) return true;
        }
        return false;
    }

    @Test
    public void stopDuringTheWaitStopsTheCommandBeforeItActs() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 15_000);
        a.openPage();
        assertTrue(answered(send(plugin, "snapshot", null), 8_000));
        a.screens.gesture = true;                      // the finger on ■
        FakePlugin.Record scroll = send(plugin, "scroll", "{\"direction\":\"down\"}");
        assertFalse("the scroll waits", answered(scroll, 800));
        a.ui.actions.stop(false);                      // ■
        a.screens.gesture = false;                     // the finger lifts
        assertTrue("the scroll answers", answered(scroll, 8_000));
        assertEquals("stopped", error(scroll));
        assertTrue("stopped at the wait, before acting: " + scroll.resultJson(), scroll.resultJson().toString().contains("waited for their gesture"));
        assertFalse("the page was never scrolled after the person's Stop", scrolled(a));
    }

    @Test
    public void takeOverDuringTheWaitAnswersPersonInControl() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 15_000);
        a.openPage();
        assertTrue(answered(send(plugin, "snapshot", null), 8_000));
        a.screens.gesture = true;                      // the finger on ✋
        FakePlugin.Record scroll = send(plugin, "scroll", "{\"direction\":\"down\"}");
        assertFalse("the scroll waits", answered(scroll, 800));
        assertTrue("Take over", a.session.takeOver());
        a.screens.gesture = false;
        assertTrue("the scroll answers", answered(scroll, 8_000));
        assertEquals("person_in_control", error(scroll));
        assertTrue("the bot learns how to wait for the person", scroll.resultJson().toString().contains("handover_id"));
        assertFalse("the page the person took was not scrolled", scrolled(a));
    }

    @Test
    public void theBotsCancelDuringTheWaitCancelsIt() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 15_000);
        a.openPage();
        assertTrue(answered(send(plugin, "snapshot", null), 8_000));
        a.screens.gesture = true;
        String id = System.nanoTime() + "-scroll";
        FakePlugin.Record scroll = plugin.send(id, "scroll", Fakes.args("{\"direction\":\"down\"}"), 20_000);
        assertFalse("the scroll waits", answered(scroll, 800));
        plugin.cancel(id);
        assertTrue("the cancel ends the wait while the finger stays down", answered(scroll, 6_000));
        assertEquals("cancelled", error(scroll));
        assertFalse(scrolled(a));
        a.screens.gesture = false;
    }

    @Test
    public void theWaitNeverRunsPastTheCommandsDeadline() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 15_000);
        a.openPage();
        assertTrue(answered(send(plugin, "snapshot", null), 8_000));
        a.screens.gesture = true;
        // A 4 s command: it waits at most until a second before its deadline, then acts.
        FakePlugin.Record click = plugin.send(System.nanoTime() + "-click", "click", Fakes.args("{\"index\":0}"), 4_000);
        assertTrue("it acts before its deadline", answered(click, 6_000));
        assertTrue(click.resultJson().toString(), click.resultJson().get("ok").getAsBoolean());
        a.screens.gesture = false;
    }
}
