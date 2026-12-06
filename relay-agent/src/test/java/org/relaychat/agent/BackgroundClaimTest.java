package org.relaychat.agent;

import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.session.AgentSession;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.session.KeepAwake;
import org.relaychat.agent.store.KeyValueStore;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Offscreen O3, §7's table (docs/relay/AGENT-OFFSCREEN.md; review Important 5): with a run's foreground service up,
 * the run's bot's commands are claimed while Relay is in the background (a hand-over answers person_in_control at
 * once); other bots only page_text and app_report; no run, no service (the fallback), Stop, the gap, another account
 * or offscreen off: not claimed (client_unavailable, one wake on the bot's side). Claimed or queued page commands fail
 * fast in the fallback; a frozen page in the background is never terminated.
 */
public class BackgroundClaimTest {
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();
    private int ids;
    KeepAwake awake;
    KeepAwakeTest.Effector fx;

    private Fakes.Device device(FakePlugin plugin, long gapMs) {
        fx = new KeepAwakeTest.Effector();
        awake = new KeepAwake(Clock.SYSTEM, null, fx, null);
        awake.timing.gapMs = gapMs;
        awake.fgsReport(true, "");
        AgentSession.Timing t = Fakes.fastTiming();
        Fakes.Device d = new Fakes.Device("bg-" + devices.size(), plugin, new KeyValueStore.Memory(), new KeyValueStore.Memory(), t, awake);
        d.session.setOffscreen(true);
        devices.add(d);
        return d;
    }

    @After
    public void tearDown() {
        for (Fakes.Device d : devices) d.session.stop();
    }

    private FakePlugin.Record send(FakePlugin plugin, String action, String args) {
        ids++;
        return plugin.send(String.format("%08d-bgcl-4ccc-8ddd-%012d", ids, ids), action, args != null ? Fakes.args(args) : null, 6_000, 1_200, 2);
    }

    private JsonObject run(FakePlugin plugin, String action, String args) {
        final FakePlugin.Record r = send(plugin, action, args);
        assertTrue(action + " answered", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, 8_000));
        return r.resultJson();
    }

    /** Not claimed: nobody acks within the ack window (the plugin then answers client_unavailable). */
    private void assertNotClaimed(FakePlugin plugin, String action, String args) {
        final FakePlugin.Record r = send(plugin, action, args);
        Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.claimedBy != null;
            }
        }, 1_500);
        assertNull(action + " must not be claimed", r.claimedBy);
    }

    private void startRunInFront(FakePlugin plugin, Fakes.Device a) {
        JsonObject r = run(plugin, "open", "{\"url\":\"https://shop.example/\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals(KeepAwake.State.WORKING, awake.state(0));
    }

    @Test
    public void theRunsBotIsClaimedInTheBackgroundWithTheService() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 60_000);
        startRunInFront(plugin, a);
        a.app.foreground = false;
        JsonObject c = run(plugin, "click", "{\"index\":0}");
        assertTrue(c.toString(), c.get("ok").getAsBoolean());
        assertTrue(a.screens.agent.runtime.calls.contains("click"));
        JsonObject st = run(plugin, "status", null);
        assertTrue(st.get("ok").getAsBoolean());
        assertEquals("still working", KeepAwake.State.WORKING, awake.state(0));
    }

    @Test
    public void otherBotsOnlyReadInTheBackground() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 60_000);
        startRunInFront(plugin, a);
        a.app.foreground = false;
        plugin.bot = "otherbototherbototherbotx";
        assertNotClaimed(plugin, "click", "{\"index\":0}");
        assertNotClaimed(plugin, "open", "{\"url\":\"https://other.example/\"}");
        a.screens.pageText = new java.util.concurrent.Callable<org.relaychat.agent.wire.AgentResult>() {
            @Override
            public org.relaychat.agent.wire.AgentResult call() {
                return org.relaychat.agent.wire.AgentResult.ok("kept text");
            }
        };
        JsonObject t = run(plugin, "page_text", null);
        assertTrue("page_text is still claimed (§8.9): " + t, t.get("ok").getAsBoolean());
    }

    @Test
    public void withoutARunOrWithoutTheServiceNothingIsClaimed() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 60_000);
        a.app.foreground = false;
        assertNotClaimed(plugin, "open", "{\"url\":\"https://shop.example/\"}");
        a.app.foreground = true;
        startRunInFront(plugin, a);
        awake.fgsReport(false, "ForegroundServiceStartNotAllowedException");
        a.app.foreground = false;
        assertNotClaimed(plugin, "click", "{\"index\":0}");
        // The host tells the machine Relay left the front: the fallback's paused notice (§6.2).
        a.session.appForeground(false);
        assertTrue("the fallback's paused notice", fx.last().paused);
        a.session.appForeground(true);
        assertFalse(fx.last().paused);
    }

    @Test
    public void afterStopOrTheGapNothingIsClaimed() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin, 600);
        startRunInFront(plugin, a);
        a.app.foreground = false;
        // The gap (shortened to 0.6 s) ends the run in the background: later commands are not claimed.
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return awake.state(0) == KeepAwake.State.IDLE;
            }
        }, 5_000));
        assertNotClaimed(plugin, "click", "{\"index\":0}");
        // Stop: in front again, a new run, then Stop; in the background nothing is claimed (no prompt loop either).
        a.app.foreground = true;
        startRunInFront(plugin, a);
        a.session.stopAgent(false);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return awake.state(0) == KeepAwake.State.IDLE;
            }
        }, 2_000));
        a.app.foreground = false;
        assertNotClaimed(plugin, "open", "{\"url\":\"https://shop.example/\"}");
        assertEquals("no permission prompt from the background", 1, a.ui.asked.get());
    }

    @Test
    public void anotherAccountShownOrOffscreenOffIsNotClaimed() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 60_000);
        startRunInFront(plugin, a);
        a.app.selected = false;
        assertNotClaimed(plugin, "click", "{\"index\":0}");
        a.app.selected = true;
        a.session.setOffscreen(false);
        Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return awake.state(0) == KeepAwake.State.IDLE;
            }
        }, 2_000);
        assertEquals("offscreen off releases", KeepAwake.State.IDLE, awake.state(0));
        a.app.foreground = false;
        assertNotClaimed(plugin, "click", "{\"index\":0}");
    }

    @Test
    public void aHandOverInTheBackgroundIsAnsweredPersonInControl() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 60_000);
        startRunInFront(plugin, a);
        JsonObject h = run(plugin, "hand_over", "{\"reason\":\"sign in\",\"message\":\"Please sign in\"}");
        assertTrue(h.toString(), h.get("ok").getAsBoolean());
        assertEquals(KeepAwake.State.WAITING_PERSON, awake.state(0));
        a.app.foreground = false;
        JsonObject c = run(plugin, "click", "{\"index\":0}");
        assertEquals("person_in_control", c.get("error").getAsString());
    }

    @Test
    public void queuedCommandsFailFastInTheFallback() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin, 60_000);
        startRunInFront(plugin, a);
        // The slow click must be the one running (claimed first; two sent together may be claimed in either order),
        // so the second one is the queued one.
        a.screens.agent.runtime.callDelayMs = 150;
        final FakePlugin.Record slow = send(plugin, "click", "{\"index\":0}");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return slow.claimedBy != null;
            }
        }, 3_000));
        final FakePlugin.Record queued = send(plugin, "click", "{\"index\":0}");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return queued.claimedBy != null;
            }
        }, 3_000));
        // Relay leaves the front and the service is gone (the fallback): the queued click answers at once.
        awake.fgsReport(false, "ForegroundServiceStartNotAllowedException");
        a.app.foreground = false;
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return queued.result != null && slow.result != null;
            }
        }, 8_000));
        JsonObject q = queued.resultJson();
        assertEquals(q.toString(), "client_unavailable", q.get("error").getAsString());
    }

    @Test
    public void aFrozenPageInTheBackgroundIsClosedAsFrozen() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 60_000);
        startRunInFront(plugin, a);
        Fakes.Page page = a.screens.agent;
        a.app.foreground = false;
        page.runtime.freezeNext = true;
        JsonObject c = run(plugin, "click", "{\"index\":0}");
        assertEquals("page_frozen", c.get("error").getAsString());
        assertNotNull(page.closedFrozen);
        // Independent review (Important 2): the host gets the real frozen; it never terminates from the background
        // (its ladder asks "in front?" right before the terminate, review Important 5) and recovers the stuck renderer
        // in front, where the person's pages show "This page stopped".
        assertTrue("the host is told the page is frozen", page.closedFrozen);
        assertEquals(KeepAwake.State.IDLE, awake.state(0));
        assertTrue(fx.last().nothing());
    }

    @Test
    public void aFrozenPageInFrontIsTerminatedAsBefore() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 60_000);
        startRunInFront(plugin, a);
        Fakes.Page page = a.screens.agent;
        page.runtime.freezeNext = true;
        JsonObject c = run(plugin, "click", "{\"index\":0}");
        assertEquals("page_frozen", c.get("error").getAsString());
        assertTrue(page.closedFrozen);
    }
}
