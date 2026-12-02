package org.relaychat.agent;

import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.context.BrowsingContext;
import org.relaychat.agent.context.ContextPost;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.wire.AgentResult;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Phase 3 wiring (docs/relay/AGENT-BROWSER.md §11): which posts carry {@code props.relay_context} and when a DM counts
 * as told (only after the post went out), {@code page_text} beside the queue (a slow live read holds nothing up),
 * who drives a browser (the visits' driver), and the hand-over bar's text.
 */
public class BrowsingWiringTest {
    static final long T0 = 1_764_000_000_000L;
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();
    private int ids;

    @After
    public void tearDown() {
        for (Fakes.Device d : devices) d.session.stop();
    }

    private Fakes.Device device(FakePlugin plugin) {
        Fakes.Device d = new Fakes.Device("p3-" + devices.size(), plugin);
        devices.add(d);
        return d;
    }

    private String id() {
        ids++;
        return String.format("%08d-cccc-4ccc-8ddd-%012d", ids, ids);
    }

    private static BrowsingContext browsedContext(ManualClock clock) {
        BrowsingContext c = new BrowsingContext(new FileStore.Memory(), "relay-browsing/u1.json", "android-test", clock);
        c.recordVisit("http://127.0.0.1:8893/article.html?run=1", "Lumen K-7 kettle: a field review", "web", "person", null, new Object());
        return c;
    }

    /** A sender that records the props it was given, or fails like a server that did not take the post. */
    static final class Server implements ContextPost.Sender<String, IOException> {
        final List<JsonObject> sent = new ArrayList<JsonObject>();
        boolean fail;

        @Override
        public String send(JsonObject props) throws IOException {
            if (fail) throw new IOException("502 from the server");
            sent.add(props);
            return "post-" + sent.size();
        }

        JsonObject last() {
            return sent.get(sent.size() - 1);
        }
    }

    // MARK: Which posts carry it

    @Test
    public void onlyADmWithABotCarriesTheContext() {
        assertTrue(ContextPost.carries("D", true));
        assertFalse("a DM with a person", ContextPost.carries("D", false));
        assertFalse("a group message, even with a bot in it", ContextPost.carries("G", true));
        assertFalse("a public channel", ContextPost.carries("O", true));
        assertFalse("a private channel", ContextPost.carries("P", true));
        assertFalse("unknown", ContextPost.carries("", true));
        assertFalse(ContextPost.carries(null, true));
    }

    @Test
    public void sharedChannelsGroupsAndPeopleGetNothingAndTellNobody() throws IOException {
        ManualClock clock = new ManualClock(T0);
        BrowsingContext c = browsedContext(clock);
        Server server = new Server();
        JsonObject props = new JsonObject();
        props.addProperty("from_bot", "false");
        ContextPost.send(c, "town-square", "O", true, props, server);
        ContextPost.send(c, "group", "G", true, props, server);
        ContextPost.send(c, "dm-alice", "D", false, props, server);
        ContextPost.send(c, "dm-bot", "D", true, null, server);
        assertEquals(4, server.sent.size());
        for (int i = 0; i < 3; i++) {
            assertFalse(server.sent.get(i).toString(), server.sent.get(i).has(ContextPost.PROP));
            assertEquals("the post's own props are kept", "false", server.sent.get(i).get("from_bot").getAsString());
        }
        assertTrue("the context was still news for the bot's DM", server.last().has(ContextPost.PROP));
        JsonObject attached = c.debugState().getAsJsonObject("attached");
        assertEquals("only the bot's DM counts as told", 1, attached.size());
        assertTrue(attached.has("dm-bot"));
    }

    @Test
    public void theContextGoesOnceAndAgainOnlyWhenItChanged() throws IOException {
        ManualClock clock = new ManualClock(T0);
        BrowsingContext c = browsedContext(clock);
        Server server = new Server();
        JsonObject props = new JsonObject();
        props.addProperty("keep", 1);
        ContextPost.send(c, "dm-bot", "D", true, props, server);
        JsonObject first = server.last();
        assertTrue(first.has(ContextPost.PROP));
        assertEquals("merged with the post's props", 1, first.get("keep").getAsInt());
        assertFalse("the caller's props are not changed", props.has(ContextPost.PROP));
        JsonObject ctx = first.getAsJsonObject(ContextPost.PROP);
        assertEquals("http://127.0.0.1:8893/article.html?run=1", ctx.getAsJsonObject("page").get("url").getAsString());
        assertEquals("person", ctx.getAsJsonObject("page").get("driver").getAsString());
        assertEquals(1, ctx.get("v").getAsInt());
        clock.advance(60_000);
        ContextPost.send(c, "dm-bot", "D", true, props, server);
        assertFalse("nothing new: the second question carries nothing", server.last().has(ContextPost.PROP));
        ContextPost.send(c, "dm-other-bot", "D", true, null, server);
        assertTrue("another bot's DM was not told yet", server.last().has(ContextPost.PROP));
        c.recordVisit("http://127.0.0.1:8894/dynamic?run=1", "Dynamic", "web", "person", null, new Object());
        ContextPost.send(c, "dm-bot", "D", true, null, server);
        JsonObject changed = server.last().getAsJsonObject(ContextPost.PROP);
        assertNotNull("a new page is news", changed);
        assertEquals("http://127.0.0.1:8893/article.html?run=1", changed.getAsJsonArray("recent").get(0).getAsJsonObject().get("url").getAsString());
    }

    @Test
    public void aPostThatFailedLeavesTheContextForTheNextOne() {
        ManualClock clock = new ManualClock(T0);
        BrowsingContext c = browsedContext(clock);
        Server server = new Server();
        server.fail = true;
        try {
            ContextPost.send(c, "dm-bot", "D", true, null, server);
            fail("the server failed");
        } catch (IOException expected) {
            // the send's own failure
        }
        assertFalse("not counted as told", c.debugState().getAsJsonObject("attached").has("dm-bot"));
        server.fail = false;
        try {
            ContextPost.send(c, "dm-bot", "D", true, null, server);
        } catch (IOException e) {
            fail(e.toString());
        }
        assertTrue("the retried post carries it (iOS: the rebuilt post went without it)", server.last().has(ContextPost.PROP));
        assertTrue(c.debugState().getAsJsonObject("attached").has("dm-bot"));
    }

    @Test
    public void aClearBetweenBuildingAndSendingIsNotUndone() throws IOException {
        ManualClock clock = new ManualClock(T0);
        final BrowsingContext c = browsedContext(clock);
        ContextPost.send(c, "dm-bot", "D", true, null, new ContextPost.Sender<String, IOException>() {
            @Override
            public String send(JsonObject props) {
                assertTrue(props.has(ContextPost.PROP));
                c.clear(); // the person clears while the post is on its way
                return "post";
            }
        });
        assertEquals("the clear wins: no DM counts as told", 0, c.debugState().getAsJsonObject("attached").size());
        assertNull("and nothing is left to tell", c.prepare("dm-bot"));
    }

    @Test
    public void withoutAContextThePostGoesAsItIs() throws IOException {
        Server server = new Server();
        JsonObject props = new JsonObject();
        props.addProperty("a", 1);
        ContextPost.send(null, "dm-bot", "D", true, props, server);
        assertEquals(props, server.last());
    }

    // MARK: page_text beside the queue

    @Test
    public void aSlowPageTextHoldsUpNothing() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        a.openPage();
        final CountDownLatch release = new CountDownLatch(1);
        a.screens.pageText = new Callable<AgentResult>() {
            @Override
            public AgentResult call() throws Exception {
                release.await(10, TimeUnit.SECONDS);
                AgentResult r = AgentResult.ok("the text the person's phone kept of this page 3s ago");
                r.extra.addProperty("source", "snapshot");
                return r;
            }
        };
        final FakePlugin.Record text = plugin.send(id(), "page_text", null, 10_000);
        Thread.sleep(200);
        final FakePlugin.Record status = plugin.send(id(), "status", null, 6_000);
        assertTrue("status answers while page_text still reads", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return status.result != null;
            }
        }, 4_000));
        assertNull("page_text has not answered yet", text.result);
        assertTrue(a.session.debugState().toString(), a.session.debugState().has("events"));
        release.countDown();
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return text.result != null;
            }
        }, 4_000));
        assertEquals("snapshot", text.resultJson().get("source").getAsString());
    }

    @Test
    public void pageTextWithoutAHostAnswerIsUnknownPage() {
        FakePlugin plugin = new FakePlugin();
        device(plugin);
        final FakePlugin.Record text = plugin.send(id(), "page_text", null, 6_000);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return text.result != null;
            }
        }, 4_000));
        assertEquals("unknown_page", text.resultJson().get("error").getAsString());
    }

    // MARK: Who drives

    @Test
    public void aBotDrivesOnlyWhileItsCommandActsAndNotWhileThePersonHasThePage() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        final Fakes.Page page = a.openPage();
        assertFalse(a.session.isBotDriving(page));
        final FakePlugin.Record wait = plugin.send(id(), "wait", Fakes.args("{\"seconds\":2}"), 8_000);
        assertTrue("the bot drives while its wait acts", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.session.isBotDriving(page);
            }
        }, 2_000));
        assertEquals("Agent Browser", a.session.drivingBotName());
        assertFalse("another browser is not driven", a.session.isBotDriving(new Fakes.Page()));
        assertTrue(a.session.takeOver());
        assertTrue("the person's Take over: the trail is theirs", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return !a.session.isBotDriving(page);
            }
        }, 2_000));
        assertTrue(a.session.giveBackPage());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return wait.result != null;
            }
        }, 5_000));
        assertTrue("not after the command", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return !a.session.isBotDriving(page);
            }
        }, 2_000));
        assertEquals("Agent", a.session.drivingBotName());
    }

    @Test
    public void theCoverIsUpForTheFirstCommandOnABrowserTheSessionDidNotKnow() {
        // Lead's review: the first command on a browser the person opened had no cover (and isBotDriving was the
        // only sign of it acting), because the cover was decided before the session adopted the browser.
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        a.openPage();
        final FakePlugin.Record wait = plugin.send(id(), "wait", Fakes.args("{\"seconds\":2}"), 8_000);
        assertTrue("the cover is up while the first command acts", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.ui.cover;
            }
        }, 1_500));
        assertTrue(a.session.debugState().get("coverVisible").getAsBoolean());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return wait.result != null && !a.ui.cover;
            }
        }, 5_000));
    }

    // MARK: The hand-over bar (phase 2 polish)

    @Test
    public void theHandOverBarSaysTapDoneOnce() {
        assertEquals("Type your e-mail, then tap Done.", AgentHost.BarState.handOverDetail("Type your e-mail, then tap Done."));
        assertEquals("When you're done, close the cookie banner", AgentHost.BarState.handOverDetail("When you're done, close the cookie banner"));
        assertEquals("Sign in\nTap Done when you're finished.", AgentHost.BarState.handOverDetail("Sign in"));
        assertEquals("Not abandoned: sign in\nTap Done when you're finished.", AgentHost.BarState.handOverDetail("Not abandoned: sign in"));
        assertEquals("Tap Done when you're finished.", AgentHost.BarState.handOverDetail(""));
        assertEquals("Tap Done when you're finished.", AgentHost.BarState.handOverDetail(null));
        AgentHost.BarState bar = new AgentHost.BarState("Agent Browser", "hand_over", "", "Type your e-mail, then tap Done.", 0);
        assertEquals("Agent Browser handed you the page", bar.title());
        assertEquals("Type your e-mail, then tap Done.", bar.detail());
    }
}
