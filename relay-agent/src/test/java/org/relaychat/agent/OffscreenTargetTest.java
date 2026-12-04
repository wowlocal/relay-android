package org.relaychat.agent;

import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Offscreen O1 (docs/relay/AGENT-OFFSCREEN.md §4.1, review B1, §3.6): with offscreen on, a bot's commands go to the
 * account's own agent page on the stage (made by open, or at the person's live address), never to the person's own
 * browser (shown or minimized: nothing is maximized or touched); the bot owns its page between commands; what a staged
 * page presented is told once in the next result; Stop releases the page.
 */
public class OffscreenTargetTest {
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();
    private int ids;

    private Fakes.Device device(FakePlugin plugin) {
        Fakes.Device d = new Fakes.Device("off-" + devices.size(), plugin);
        d.session.setOffscreen(true);
        devices.add(d);
        return d;
    }

    @After
    public void tearDown() {
        for (Fakes.Device d : devices) d.session.stop();
    }

    private JsonObject run(FakePlugin plugin, String action, String args) {
        ids++;
        final FakePlugin.Record r = plugin.send(String.format("%08d-off0-4ccc-8ddd-%012d", ids, ids), action, args != null ? Fakes.args(args) : null, 6_000);
        assertTrue(action + " answered", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, 8_000));
        return r.resultJson();
    }

    /** O4: offscreen is on by default (no stored value); the debug switch's "0" turns it off and persists. */
    @Test
    public void offscreenIsOnByDefaultAndTheSwitchTurnsItOff() {
        FakePlugin plugin = new FakePlugin();
        org.relaychat.agent.store.KeyValueStore app = new org.relaychat.agent.store.KeyValueStore.Memory();
        org.relaychat.agent.session.AgentSession fresh = new org.relaychat.agent.session.AgentSession(plugin.transport("default-dev"),
                new Fakes.Screens(), new Fakes.Ui(), new Fakes.App(), new org.relaychat.agent.store.KeyValueStore.Memory(), app,
                org.relaychat.agent.session.Clock.SYSTEM, Fakes.fastTiming(), null, "default");
        assertTrue("on with nothing stored", fresh.isOffscreen());
        fresh.setOffscreen(false);
        assertEquals("0", app.get("agent_offscreen"));
        org.relaychat.agent.session.AgentSession again = new org.relaychat.agent.session.AgentSession(plugin.transport("default-dev"),
                new Fakes.Screens(), new Fakes.Ui(), new Fakes.App(), new org.relaychat.agent.store.KeyValueStore.Memory(), app,
                org.relaychat.agent.session.Clock.SYSTEM, Fakes.fastTiming(), null, "default-2");
        assertFalse("off after the switch, across a relaunch", again.isOffscreen());
        again.setOffscreen(true);
        assertEquals("1", app.get("agent_offscreen"));
        fresh.stop();
        again.stop();
    }

    @Test
    public void openMakesTheAgentPageAndThePersonsBrowserIsNeverTouched() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        Fakes.Page person = a.openPage();
        person.minimized = true;
        JsonObject r = run(plugin, "open", "{\"url\":\"https://shop.example/item\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals(1, a.screens.agentOpened.get());
        assertEquals("https://shop.example/item", a.screens.agentUrls.get(0));
        assertEquals("no person's browser opened", 0, a.screens.opened.get());
        assertEquals("never maximized", 0, a.screens.maximized.get());
        assertTrue("the person's page got no calls: " + person.runtime.calls, person.runtime.calls.isEmpty());
        // Rule 3: the next command acts on the last target, the agent page.
        JsonObject c = run(plugin, "click", "{\"index\":0}");
        assertTrue(c.toString(), c.get("ok").getAsBoolean());
        assertTrue(a.screens.agent.runtime.calls.contains("click"));
        assertTrue(person.runtime.calls.isEmpty());
        assertTrue(person.minimized);
        assertEquals("one consent for the run", 1, a.ui.asked.get());
        assertEquals("staged", a.session.debugState().get("placement").getAsString());
    }

    @Test
    public void withoutAnAgentPageAPageCommandIsNoBrowserEvenWithThePersonsBrowserOnTop() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        Fakes.Page person = a.openPage();
        a.screens.personLive = "https://news.example/story";
        JsonObject r = run(plugin, "click", "{\"index\":0}");
        assertFalse(r.get("ok").getAsBoolean());
        assertEquals("no_browser", r.get("error").getAsString());
        // §4.1 rule 5 (O4): the detail names the person's live address, theirs, not the bot's.
        String detail = r.has("detail") ? r.get("detail").getAsString() : r.toString();
        assertTrue(detail, detail.contains("https://news.example/story") && detail.contains("page_text"));
        assertEquals("not asked: nothing to act on", 0, a.ui.asked.get());
        assertTrue(person.runtime.calls.isEmpty());
    }

    @Test
    public void openWithoutAnAddressStartsAtThePersonsLiveAddressElseASearch() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        a.screens.personLive = "https://news.example/story";
        assertTrue(run(plugin, "open", null).get("ok").getAsBoolean());
        assertEquals("https://news.example/story", a.screens.agentUrls.get(0));
        FakePlugin plugin2 = new FakePlugin();
        Fakes.Device b = device(plugin2);
        assertTrue(run(plugin2, "open", null).get("ok").getAsBoolean());
        assertEquals("https://duckduckgo.com/", b.screens.agentUrls.get(0));
    }

    @Test
    public void theBotOwnsItsPageBetweenCommandsUntilThePersonTakesIt() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        assertTrue(run(plugin, "open", "{\"url\":\"https://shop.example/\"}").get("ok").getAsBoolean());
        final Fakes.Page agent = a.screens.agent;
        // B1: no command runs now, yet a redirect or a late load on this page is the bot's.
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.session.isBotDriving(agent);
            }
        }, 2_000));
        assertTrue(a.session.takeOver());
        assertFalse("the person's trail is theirs", a.session.isBotDriving(agent));
        assertTrue(a.session.personHasPageNow());
        assertEquals("on", a.screens.focus.get(a.screens.focus.size() - 1));
        assertTrue(a.session.giveBackPage());
        assertEquals("off", a.screens.focus.get(a.screens.focus.size() - 1));
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.session.isBotDriving(agent);
            }
        }, 2_000));
    }

    @Test
    public void whatAStagedPagePresentedIsToldOnceInTheNextResult() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        assertTrue(run(plugin, "open", "{\"url\":\"https://shop.example/\"}").get("ok").getAsBoolean());
        a.session.pageDialog("alert: Saved");
        a.session.pageDialog("link to another app cancelled: tel");
        JsonObject r = run(plugin, "snapshot", null);
        assertTrue(r.toString(), r.has("dialogs"));
        assertEquals(2, r.getAsJsonArray("dialogs").size());
        assertEquals("alert: Saved", r.getAsJsonArray("dialogs").get(0).getAsString());
        JsonObject again = run(plugin, "snapshot", null);
        assertFalse("one-shot", again.has("dialogs"));
    }

    @Test
    public void stopReleasesTheAgentPageAndTheNextCommandAsksAgain() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        assertTrue(run(plugin, "open", "{\"url\":\"https://shop.example/\"}").get("ok").getAsBoolean());
        final Fakes.Page agent = a.screens.agent;
        a.session.stopAgent(false);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.screens.released.contains(agent);
            }
        }, 2_000));
        JsonObject r = run(plugin, "snapshot", null);
        assertEquals("no_browser", r.get("error").getAsString());
        assertTrue(run(plugin, "open", "{\"url\":\"https://shop.example/\"}").get("ok").getAsBoolean());
        assertEquals("asked again after Stop", 2, a.ui.asked.get());
        assertEquals(2, a.screens.agentOpened.get());
    }

    @Test
    public void anIdleStagedPageClosesAndTheNextCommandReopensIt() {
        FakePlugin plugin = new FakePlugin();
        org.relaychat.agent.session.AgentSession.Timing t = Fakes.fastTiming();
        t.agentIdleCloseMs = 600;
        final Fakes.Device a = new Fakes.Device("off-idle", plugin, new org.relaychat.agent.store.KeyValueStore.Memory(), new org.relaychat.agent.store.KeyValueStore.Memory(), t);
        a.session.setOffscreen(true);
        devices.add(a);
        assertTrue(run(plugin, "open", "{\"url\":\"https://shop.example/\"}").get("ok").getAsBoolean());
        final Fakes.Page first = a.screens.agent;
        assertTrue("closed after the idle time", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return first.closed == 1;
            }
        }, 4_000));
        assertEquals("no_browser", run(plugin, "snapshot", null).get("error").getAsString());
        assertTrue(run(plugin, "open", "{\"url\":\"https://shop.example/\"}").get("ok").getAsBoolean());
        assertEquals(2, a.screens.agentOpened.get());
    }

    @Test
    public void offscreenOffKeepsThePersonsBrowserAsTheTarget() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = new Fakes.Device("off-legacy", plugin);
        devices.add(a);
        Fakes.Page person = a.openPage();
        JsonObject r = run(plugin, "click", "{\"index\":0}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertTrue(person.runtime.calls.contains("click"));
        assertEquals(0, a.screens.agentOpened.get());
    }

    /**
     * iOS review #3: a command that comes while the agent's page is in transit between watched and staged (the unwatch
     * animation) waits for it to settle, then runs on the same page: never no_browser, never a second page.
     */
    @Test
    public void aCommandDuringTheUnwatchWaitsForThePageToSettle() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        JsonObject r = run(plugin, "open", "{\"url\":\"https://shop.example/item\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        Fakes.Page page = a.screens.agent;
        a.screens.transitUntil = System.currentTimeMillis() + 600;
        long t0 = System.currentTimeMillis();
        JsonObject c = run(plugin, "click", "{\"index\":0}");
        long took = System.currentTimeMillis() - t0;
        assertTrue(c.toString(), c.get("ok").getAsBoolean());
        assertTrue("waited for the transit (" + took + " ms)", took >= 500);
        assertEquals("the same page, no second one", 1, a.screens.agentOpened.get());
        assertTrue("acted on the page that was in transit", page.runtime.calls.contains("click"));
        // Not in transit: no wait.
        t0 = System.currentTimeMillis();
        JsonObject s2 = run(plugin, "click", "{\"index\":0}");
        assertTrue(s2.toString(), s2.get("ok").getAsBoolean());
        assertTrue("no wait when settled (" + (System.currentTimeMillis() - t0) + " ms)", System.currentTimeMillis() - t0 < 500);
    }

    /**
     * A Stop that closes the staged page while a command runs: the result says the person stopped the bot and the page
     * is closed, not "the window closed itself (a popup that finished)" (measured on the device with a 20 s wait).
     */
    @Test
    public void stopDuringACommandIsNotAPopupClosingItself() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        JsonObject r = run(plugin, "open", "{\"url\":\"https://shop.example/item\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        ids++;
        final FakePlugin.Record w = plugin.send(String.format("%08d-off0-4ccc-8ddd-%012d", ids, ids), "wait", Fakes.args("{\"seconds\":3}"), 8_000);
        try {
            Thread.sleep(600);
        } catch (InterruptedException ignore) {
        }
        a.session.stopAgent(false);
        assertTrue("answered", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return w.result != null;
            }
        }, 8_000));
        String outcome = w.resultJson().toString();
        assertTrue(outcome, outcome.contains("stopped you"));
        assertFalse(outcome, outcome.contains("closed itself"));
    }
}
