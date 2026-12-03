package org.relaychat.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.policy.AgentText;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.store.CommandStore;
import org.relaychat.agent.store.KeyValueStore;
import org.relaychat.agent.wire.AgentCommand;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Offscreen O2, the wire (docs/relay/AGENT-OFFSCREEN.md §9, review Important 8): {@code hand_over}'s optional
 * {@code message} and {@code index} reach the request card (cleaned) and the ring; {@code features} from the command
 * event is kept with the hand-over and gates I can't; I can't ends it {@code declined} on plugin 0.8.2 (the iOS
 * worktree's server: {@code pluginFeatures}, {@code handOverEnds}), and against 0.8.1 (mmdev) a 400 bad_request falls
 * back to {@code done} once while a 404 does not; the next result says the person tapped I can't.
 */
public class HandOverWireTest {
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();
    private int ids;

    private Fakes.Device device(FakePlugin plugin) {
        Fakes.Device d = new Fakes.Device("ho-" + devices.size(), plugin);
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
        final FakePlugin.Record r = plugin.send(String.format("%08d-hwire-4cc-8ddd-%012d", ids, ids), action, args != null ? Fakes.args(args) : null, 6_000);
        assertTrue(action + " answered", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, 8_000));
        JsonObject o = r.resultJson();
        o.addProperty("_id", r.id);
        return o;
    }

    private String handOver(FakePlugin plugin, Fakes.Device a, String args) {
        assertTrue(run(plugin, "open", "{\"url\":\"https://github.example/login\"}").get("ok").getAsBoolean());
        assertTrue(run(plugin, "snapshot", null).get("ok").getAsBoolean());
        JsonObject h = run(plugin, "hand_over", args);
        assertTrue(h.toString(), h.get("ok").getAsBoolean());
        return h.get("_id").getAsString();
    }

    @Test
    public void featuresAreDecodedAndKeptOnTheCopy() {
        JsonObject data = JsonParser.parseString("{\"id\":\"c1\",\"action\":\"hand_over\",\"bot_user_id\":\"b\",\"channel_id\":\"ch\","
                + "\"args\":\"{}\",\"deadline\":99,\"contract_version\":2,\"features\":[\"handover_declined\",\"x\"]}").getAsJsonObject();
        AgentCommand c = AgentCommand.decode(data, 0);
        assertTrue(c.handOverDeclinable());
        AgentCommand copy = c.withDeadline(5);
        assertEquals(5, copy.deadlineMs());
        assertTrue("the copy keeps features (review Important 8)", copy.handOverDeclinable());
        assertEquals(2, copy.features.size());
        JsonObject old = JsonParser.parseString("{\"id\":\"c1\",\"action\":\"hand_over\",\"bot_user_id\":\"b\",\"channel_id\":\"ch\"}").getAsJsonObject();
        assertFalse("0.8.1 sends none", AgentCommand.decode(old, 0).handOverDeclinable());
        assertTrue(AgentCommand.decode(old, 0).withFeature("handover_declined").handOverDeclinable());
    }

    @Test
    public void theRequestCardFollowsAPopupAndBackToItsOpener() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        handOver(plugin, a, "{\"reason\":\"sign in\",\"message\":\"Please sign in with the provider.\",\"index\":0}");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.ui.card != null;
            }
        }, 2_000));
        final Fakes.Page opener = a.screens.agent;
        assertTrue("the card is on the handed-over page", a.ui.cardPage == opener);
        final Fakes.Page popup = new Fakes.Page();
        a.screens.openers.put(popup, opener);
        a.session.popupOpened(popup, opener);
        assertTrue("the card goes with the person to the popup", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.ui.cardPage == popup;
            }
        }, 2_000));
        popup.alive = false;
        a.session.popupClosed(popup);
        // Measured on the device: the popup closed and the opener was watched with no card, so no Done anywhere.
        assertTrue("back on the opener, the card (and its Done) with it", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.ui.cardPage == opener && a.ui.card != null;
            }
        }, 2_000));
        assertEquals("Please sign in with the provider.", a.ui.card.message);
        assertNull("the ring was the other page's", a.ui.card.ringTop);
        assertTrue(a.session.debugState().get("handedOver").getAsBoolean());
    }

    @Test
    public void messageAndIndexReachTheCardAndTheRing() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        handOver(plugin, a, "{\"reason\":\"needs sign-in\",\"message\":\"Please sign in to GitHub ‮evil‬. I'll continue after.\",\"index\":0}");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.ui.card != null;
            }
        }, 2_000));
        AgentHost.RequestCard card = a.ui.card;
        assertEquals("bidi controls removed", "Please sign in to GitHub evil. I'll continue after.", card.message);
        assertEquals("Agent Browser", card.botName);
        assertEquals("the page's real host stands beside it", "github.example", card.host);
        assertFalse("0.8.1: no I can't", card.declinable);
        assertNotNull("the ring's place is known", card.ringTop);
        assertTrue("the element is ringed: " + a.screens.agent.runtime.calls, a.screens.agent.runtime.calls.contains("highlight"));
        // O4: the ring stays for the person (it was cleared at the end of the hand_over itself before).
        java.util.List<String> calls = new java.util.ArrayList<String>(a.screens.agent.runtime.calls);
        assertTrue("not cleared after the highlight: " + calls, calls.lastIndexOf("clearHighlight") < calls.lastIndexOf("highlight"));
        assertTrue(a.screens.agent.runtime.calls.contains("reveal"));
        assertTrue(a.ui.presence != null && a.ui.presence.attention());
        assertEquals(card.message, a.ui.presence.attention);
        assertTrue("the bar has no Done while the card carries it: " + a.ui.lastBar, !a.ui.lastBar.contains("[Done]"));
        JsonObject st = a.session.debugState();
        assertEquals(card.message, st.get("handOverMessage").getAsString());
    }

    @Test
    public void withoutAMessageTheCardShowsTheReasonElseADefault() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        handOver(plugin, a, "{\"reason\":\"Solve the captcha\"}");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.ui.card != null;
            }
        }, 2_000));
        assertEquals("Solve the captcha", a.ui.card.message);
        assertNull("no index, no ring", a.ui.card.ringTop);
        a.session.finishHandOver();
        FakePlugin plugin2 = new FakePlugin();
        final Fakes.Device b = device(plugin2);
        handOver(plugin2, b, "{}");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return b.ui.card != null;
            }
        }, 2_000));
        assertEquals("Agent Browser needs you to finish something on this page. Tap Done when you're finished.", b.ui.card.message);
    }

    @Test
    public void against081ICantIsNotOfferedAndDoneEndsDone() {
        final FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        final String hid = handOver(plugin, a, "{\"message\":\"Sign in please\"}");
        assertFalse("no handover_declined: I can't is refused", a.session.declineHandOver());
        assertTrue(a.session.finishHandOver());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "done".equals(plugin.handoverEnds.get(hid));
            }
        }, 3_000));
        assertNull("the card went", a.ui.card);
    }

    @Test
    public void on082ICantEndsDeclinedAndTheNextResultSaysSo() {
        final FakePlugin plugin = new FakePlugin();
        plugin.v082 = true;
        final Fakes.Device a = device(plugin);
        final String hid = handOver(plugin, a, "{\"message\":\"Sign in please\"}");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.ui.card != null;
            }
        }, 2_000));
        assertTrue("0.8.2: I can't offered", a.ui.card.declinable);
        // The hand-over is kept with its features: I can't is tapped after the command ended (review Important 8).
        CommandStore stored = new CommandStore(a.accountKv, a.appKv, org.relaychat.agent.session.Clock.SYSTEM);
        List<CommandStore.PersonWait> waits = stored.takePersonWaits();
        assertEquals(1, waits.size());
        assertEquals(hid, waits.get(0).id);
        assertTrue("saved with the hand-over", waits.get(0).declinable);
        a.ui.requestActions.cantDo();
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "declined".equals(plugin.handoverEnds.get(hid));
            }
        }, 3_000));
        assertEquals("one post: " + plugin.handoverPosts, 1, plugin.handoverPosts.size());
        JsonObject next = run(plugin, "snapshot", null);
        assertTrue(next.toString(), next.get("outcome").getAsString().startsWith("The person tapped I can't after"));
    }

    @Test
    public void declinedRefusedWith400FallsBackToDoneOnce() {
        final FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        // 0.8.1 with the debug override (O2's on-device check against mmdev): I can't shows, the plugin refuses it.
        a.session.debugFeatures("handover_declined", null);
        final String hid = handOver(plugin, a, "{\"message\":\"Sign in please\"}");
        assertTrue(a.session.declineHandOver());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "done".equals(plugin.handoverEnds.get(hid));
            }
        }, 3_000));
        assertEquals("[" + hid + " declined 400, " + hid + " done 200]", plugin.handoverPosts.toString());
    }

    @Test
    public void declinedRefusedWith404NeverBecomesDone() throws Exception {
        final FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        a.session.debugFeatures("handover_declined", null);
        final String hid = handOver(plugin, a, "{\"message\":\"Sign in please\"}");
        plugin.handoverEndStatus = 404;
        assertTrue(a.session.declineHandOver());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return !plugin.handoverPosts.isEmpty();
            }
        }, 3_000));
        Thread.sleep(600);
        assertEquals("[" + hid + " declined 404]", plugin.handoverPosts.toString());
        assertNull(plugin.handoverEnds.get(hid));
    }

    @Test
    public void agentTextCleans() {
        assertEquals("a b", AgentText.clean("a​\n  b", 300));
        assertEquals("abc", AgentText.clean("‮a⁦b⁩c﻿؜", 300));
        assertEquals("one two three", AgentText.clean("one\r\ntwo\n\n three ", 300));
        String longText = new String(new char[400]).replace('\0', 'x');
        String cut = AgentText.clean(longText);
        assertEquals(300, cut.codePointCount(0, cut.length()));
        assertTrue(cut.endsWith("…"));
        assertEquals("emoji kept whole", "👋 hi", AgentText.clean("👋 hi", 300));
        assertEquals("", AgentText.clean(null, 10));
    }
}
