package org.relaychat.agent;

import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Phase 8 (sign-in popups) against the fake plugin (docs/relay/AGENT-BROWSER.md §4.9, §15): a window a page opens is
 * the session's page while it is up (with the bar), the opener is again when it closes, the person's permission covers
 * both, a hand-over on the popup survives its close, the popup is never a minimize, and a command lets the page open
 * windows only while it acts.
 */
public class PopupTest {
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();
    private int ids;

    private Fakes.Device device(FakePlugin plugin) {
        Fakes.Device d = new Fakes.Device("p8-" + devices.size(), plugin);
        devices.add(d);
        return d;
    }

    private String id() {
        ids++;
        return String.format("%08d-bbbb-4ccc-8ddd-%012d", ids, ids);
    }

    @After
    public void tearDown() {
        for (Fakes.Device d : devices) d.session.stop();
    }

    private static JsonObject run(FakePlugin plugin, String action, String args) {
        final FakePlugin.Record r = plugin.send(String.valueOf(System.nanoTime()) + "-" + action, action, args != null ? Fakes.args(args) : null, 6_000);
        assertTrue(action + " answered", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, 8_000));
        return r.resultJson();
    }

    private static boolean fail(String why) {
        throw new AssertionError(why);
    }

    private static boolean eventSaid(Fakes.Device d, String text) {
        return d.session.debugState().get("events").toString().contains(text);
    }

    @Test
    public void thePopupIsTheTopPageWithTheBarAndTheOpenerComesBack() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        final Fakes.Page opener = a.openPage();
        assertTrue(run(plugin, "click", "{\"index\":0}").get("ok").getAsBoolean());
        assertEquals(1, a.ui.asked.get());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.ui.barPage == opener;
            }
        }, 2_000));
        // The click opened a window: the bar goes to it at once, before any command.
        final Fakes.Page popup = a.openPopup();
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.ui.barPage == popup;
            }
        }, 2_000) || fail("bar on " + a.ui.barPage));
        JsonObject state = a.session.debugState();
        assertTrue(state.toString(), state.get("browserIsPopup").getAsBoolean());
        assertFalse("a popup is not the person minimizing the opener", state.get("personMinimized").getAsBoolean());
        // The next command acts on the popup, without asking again.
        JsonObject r = run(plugin, "snapshot", null);
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertTrue(r.toString(), r.toString().contains("accounts.example"));
        assertTrue(popup.runtime.calls.contains("snapshot"));
        assertEquals(1, a.ui.asked.get());
        // window.close(): the opener is the session's page again, with the bar.
        a.closePopup(popup);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.ui.barPage == opener;
            }
        }, 2_000) || fail("bar on " + a.ui.barPage));
        r = run(plugin, "snapshot", null);
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertTrue(r.toString(), r.toString().contains("shop.example"));
        assertEquals("one permission for the browser and its popup", 1, a.ui.asked.get());
        assertFalse(a.session.debugState().get("browserIsPopup").getAsBoolean());
        assertTrue(eventSaid(a, "popup: a window opened over the bot's browser"));
        assertTrue(eventSaid(a, "popup: closed; back on its opener"));
        assertFalse(eventSaid(a, "minimized"));
    }

    @Test
    public void aPopupThatClosedUnnoticedStillLeavesTheOpenerAllowed() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        final Fakes.Page opener = a.openPage();
        run(plugin, "snapshot", null);
        Fakes.Page popup = a.openPopup();
        run(plugin, "snapshot", null);
        // Gone without the close notice (the session finds out at the next command).
        popup.alive = false;
        a.screens.page = opener;
        JsonObject r = run(plugin, "click", "{\"index\":0}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals(1, a.ui.asked.get());
        assertTrue(opener.runtime.calls.contains("click"));
        assertTrue(a.ui.barPage == opener);
    }

    @Test
    public void aWindowOverABrowserTheBotDoesNotDriveLeavesTheSessionAlone() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        a.openPage();
        // The person browses (no bot yet) and opens a popup: nothing to move.
        Fakes.Page popup = a.openPopup();
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return eventSaid(a, "popup: a window opened over a browser the session does not drive");
            }
        }, 2_000));
        // A bot's first command asks, then acts on the popup (the top page).
        JsonObject r = run(plugin, "snapshot", null);
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals(1, a.ui.asked.get());
        assertTrue(popup.runtime.calls.contains("snapshot"));
    }

    @Test
    public void aHandOverOnThePopupOutlivesItsClose() {
        final FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        final Fakes.Page opener = a.openPage();
        run(plugin, "snapshot", null);
        Fakes.Page popup = a.openPopup();
        final String hand = id();
        plugin.send(hand, "hand_over", Fakes.args("{\"reason\":\"Sign in with your Google account\"}"), 6_000);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.session.debugState().get("handedOver").getAsBoolean();
            }
        }, 3_000));
        // The person signs in; the provider closes its popup. The hand-over goes on over the opener.
        a.closePopup(popup);
        try {
            Thread.sleep(600); // several person checks (personCheckMs 100)
        } catch (InterruptedException ignore) {
        }
        assertTrue(a.session.debugState().toString(), a.session.debugState().get("handedOver").getAsBoolean());
        assertEquals(null, plugin.handoverEnds.get(hand));
        assertTrue(a.ui.barPage == opener);
        assertTrue(a.ui.lastBar, a.ui.lastBar.contains("[Done]"));
        a.session.finishHandOver();
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "done".equals(plugin.handoverEnds.get(hand));
            }
        }, 3_000) || fail(String.valueOf(plugin.handoverEnds.get(hand))));
    }

    @Test
    public void aClickThatClosesThePopupIsNotAFrozenPage() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        final Fakes.Page opener = a.openPage();
        run(plugin, "snapshot", null);
        final Fakes.Page popup = a.openPopup();
        run(plugin, "snapshot", null);
        // Continue: the provider posts to its opener and closes its window; the WebView is destroyed under the command.
        popup.runtime.onClick = new java.lang.Runnable() {
            @Override
            public void run() {
                popup.runtime.gone = true;
                a.closePopup(popup);
            }
        };
        JsonObject r = run(plugin, "click", "{\"index\":0}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertTrue(r.toString(), r.get("outcome").getAsString().contains("The window closed itself"));
        assertTrue(r.toString(), r.get("window_closed").getAsBoolean());
        assertTrue("observed the opener", r.toString().contains("shop.example"));
        assertEquals("the opener is not closed", 0, opener.closed);
        assertTrue(opener.alive);
        assertEquals(1, a.ui.asked.get());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.ui.barPage == opener;
            }
        }, 2_000));
        r = run(plugin, "snapshot", null);
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
    }

    @Test
    public void thePageMayOpenWindowsOnlyWhileACommandActs() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        Fakes.Page page = a.openPage();
        run(plugin, "click", "{\"index\":0}");
        run(plugin, "snapshot", null);
        assertEquals(Arrays.asList(true, false, true, false), new ArrayList<Boolean>(page.runtime.acting));
    }
}
