package org.relaychat.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.page.PageFrozenException;
import org.relaychat.agent.session.AgentHost;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 2 (person UX) against the fake plugin: eval (the allowlist, the code sheet, site grants, trusted bots, the
 * origin re-check, timeouts, a stuck page, a cut value, the world honesty), Always Allow and Stop / Stop and Forget,
 * the cover, Take over and Give back, and the minimized-browser rules (docs/relay/AGENT-BROWSER.md §5 B2, §10).
 */
public class PersonUxTest {
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();
    private int ids;

    private Fakes.Device device(FakePlugin plugin) {
        Fakes.Device d = new Fakes.Device("p2-" + devices.size(), plugin);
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

    private static String eval(String code) {
        JsonObject o = new JsonObject();
        o.addProperty("code", code);
        o.addProperty("purpose", "Read the title\nsecond line is dropped");
        return o.toString();
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }

    // MARK: eval

    @Test
    public void evalAsksOnceAndRunsTheCodeInlined() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        a.openPage();
        JsonObject r = run(plugin, "eval", eval("console.log('hi');\nreturn document.title;"));
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("once", str(r, "approval"));
        assertEquals("Shop", str(r, "value"));
        assertEquals("string", str(r, "type"));
        assertEquals("https://shop.example", str(r, "origin"));
        assertEquals(2, r.get("lines").getAsInt());
        assertEquals("log: hi", r.getAsJsonArray("console").get(0).getAsString());
        assertTrue(r.has("duration_ms"));
        // §4.1: no isolated world on Android, and the result says so.
        assertEquals("page", str(r, "world"));
        assertEquals("isolated", str(r, "world_requested"));
        assertTrue(str(r, "note").startsWith("Android has no isolated world"));
        assertEquals(1, a.ui.evalAsked.get());
        assertTrue(a.ui.lastEvalSheet, a.ui.lastEvalSheet.contains("The bot says: Read the title") && !a.ui.lastEvalSheet.contains("second line"));
        // §8.6: the bot's code is in the evaluated source itself (no new Function / eval), behind the origin guard.
        String source = a.screens.page.runtime.evalSources.get(0);
        assertTrue(source.contains("console.log('hi');\nreturn document.title;"));
        assertFalse(source.contains("new Function"));
        assertTrue(source.contains("const __relayOrigin = \"https://shop.example\";"));
        assertEquals("https://shop.example", a.screens.page.runtime.evalGuards.get(0));
        // Run Once grants nothing: the next eval asks again.
        run(plugin, "eval", eval("return 1;"));
        assertEquals(2, a.ui.evalAsked.get());
        JsonObject state = a.session.debugState();
        assertEquals(2, state.getAsJsonArray("evalLog").size());
        assertEquals("shop.example", state.getAsJsonArray("evalAllowedSites").get(0).getAsString());
    }

    @Test
    public void notAllowedSiteIsRefusedWithoutASheet() {
        FakePlugin plugin = new FakePlugin();
        plugin.evalAllowedSites = Arrays.asList("localhost:3000", "*.example.org");
        Fakes.Device a = device(plugin);
        a.openPage();
        JsonObject r = run(plugin, "eval", eval("return 1;"));
        assertFalse(r.get("ok").getAsBoolean());
        assertEquals("site_not_allowed", str(r, "error"));
        assertEquals("refused", str(r, "approval"));
        assertTrue(str(r, "outcome"), str(r, "outcome").contains("localhost:3000, *.example.org") && str(r, "outcome").contains("Nothing was shown"));
        assertEquals(0, a.ui.evalAsked.get());
        assertTrue(a.screens.page.runtime.evalSources.isEmpty());
    }

    @Test
    public void deniedAndBadArgs() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        a.openPage();
        a.ui.evalAnswer = AgentHost.EvalAnswer.DENY;
        JsonObject r = run(plugin, "eval", eval("return 1;"));
        assertEquals("denied", str(r, "error"));
        assertEquals("denied", str(r, "approval"));
        assertTrue(a.screens.page.runtime.evalSources.isEmpty());
        assertEquals("bad_args", str(run(plugin, "eval", "{\"code\":\"return 1\"}"), "error"));
        assertEquals("bad_args", str(run(plugin, "eval", "{\"code\":\"  \",\"purpose\":\"x\"}"), "error"));
        assertEquals("bad_args", str(run(plugin, "eval", "{\"code\":\"return 1\",\"purpose\":\"x\",\"world\":\"main\"}"), "error"));
        StringBuilder big = new StringBuilder();
        while (big.length() <= 33_000) big.append("// padding padding padding\n");
        JsonObject tooLarge = new JsonObject();
        tooLarge.addProperty("code", big.toString());
        tooLarge.addProperty("purpose", "x");
        assertEquals("code_too_large", str(run(plugin, "eval", tooLarge.toString()), "error"));
    }

    @Test
    public void siteGrantRunsWithoutTheSheetUntilStop() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        a.openPage();
        a.ui.evalAnswer = AgentHost.EvalAnswer.SITE;
        JsonObject r = run(plugin, "eval", eval("return 1;"));
        assertEquals("site", str(r, "approval"));
        r = run(plugin, "eval", eval("return 2;"));
        assertEquals("site", str(r, "approval"));
        assertEquals("the grant covers the second run", 1, a.ui.evalAsked.get());
        assertTrue(a.ui.lastBar, a.ui.lastBar.contains("</> Can run its own code on shop.example without asking"));
        JsonObject grants = a.session.debugState().getAsJsonObject("siteGrants");
        assertEquals("https://shop.example", grants.getAsJsonArray(FakePlugin.BOT).get(0).getAsString());
        a.session.stopAgent(false);
        Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.session.debugState().getAsJsonObject("siteGrants").size() == 0;
            }
        }, 2_000);
        a.ui.evalAnswer = AgentHost.EvalAnswer.ONCE;
        r = run(plugin, "eval", eval("return 3;"));
        assertEquals("once", str(r, "approval"));
        assertEquals("Stop ended the grant: the sheet asks again", 2, a.ui.evalAsked.get());
        assertEquals("and so did the browser prompt", 2, a.ui.asked.get());
    }

    @Test
    public void closeEndsTheGrant() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        a.openPage();
        a.ui.evalAnswer = AgentHost.EvalAnswer.SITE;
        run(plugin, "eval", eval("return 1;"));
        assertTrue(run(plugin, "close", null).get("ok").getAsBoolean());
        a.openPage();
        a.ui.evalAnswer = AgentHost.EvalAnswer.ONCE;
        JsonObject r = run(plugin, "eval", eval("return 2;"));
        assertEquals("once", str(r, "approval"));
        assertEquals(2, a.ui.evalAsked.get());
    }

    @Test
    public void alwaysAllowedBotIsTrustedStopAsksAgainForgetDropsIt() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        a.openPage();
        a.ui.answer = AgentHost.ConsentAnswer.ALWAYS;
        JsonObject r = run(plugin, "eval", eval("return 1;"));
        assertEquals("trusted", str(r, "approval"));
        assertEquals("no code sheet for a trusted bot", 0, a.ui.evalAsked.get());
        assertTrue(a.ui.lastBar, a.ui.lastBar.contains("</> Always allowed to run code on shop.example"));
        assertTrue(a.ui.lastBar, a.ui.lastBar.contains("[Stop (hold: Forget)]"));
        JsonObject state = a.session.debugState();
        assertEquals(FakePlugin.BOT, state.getAsJsonArray("trustedBots").get(0).getAsString());
        assertEquals(FakePlugin.BOT, state.getAsJsonArray("alwaysAllowedBots").get(0).getAsString());

        // A site the server does not list: still refused, trusted or not.
        plugin.evalAllowedSites = Collections.singletonList("other.example");
        assertEquals("site_not_allowed", str(run(plugin, "eval", eval("return 1;")), "error"));
        plugin.evalAllowedSites = Collections.singletonList("shop.example");

        // Stop: the next command asks again although the bot is always allowed; Allow keeps the saved permission.
        a.session.stopAgent(false);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.session.debugState().getAsJsonArray("askNextTime").size() == 1;
            }
        }, 2_000));
        a.ui.answer = AgentHost.ConsentAnswer.ALLOW;
        a.ui.evalAnswer = AgentHost.EvalAnswer.ONCE;
        assertTrue(run(plugin, "snapshot", null).get("ok").getAsBoolean());
        assertEquals("asked again after Stop", 2, a.ui.asked.get());
        state = a.session.debugState();
        assertEquals(1, state.getAsJsonArray("alwaysAllowedBots").size());
        assertEquals(0, state.getAsJsonArray("askNextTime").size());
        assertEquals("trusted again", "trusted", str(run(plugin, "eval", eval("return 1;")), "approval"));

        // Stop and Forget: the saved permission goes, and the next command asks.
        a.session.stopAgent(true);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.session.debugState().getAsJsonArray("alwaysAllowedBots").size() == 0;
            }
        }, 2_000));
        assertTrue(run(plugin, "snapshot", null).get("ok").getAsBoolean());
        assertEquals(3, a.ui.asked.get());
        assertEquals("allowed, not trusted: the sheet asks", "once", str(run(plugin, "eval", eval("return 1;")), "approval"));
    }

    @Test
    public void alwaysAllowSurvivesAnewSessionOnTheSameStore() {
        FakePlugin plugin = new FakePlugin();
        org.relaychat.agent.store.KeyValueStore kv = new org.relaychat.agent.store.KeyValueStore.Memory();
        Fakes.Device a = new Fakes.Device("first", plugin, kv, new org.relaychat.agent.store.KeyValueStore.Memory());
        devices.add(a);
        a.openPage();
        a.ui.answer = AgentHost.ConsentAnswer.ALWAYS;
        run(plugin, "snapshot", null);
        a.session.stop();
        Fakes.Device b = new Fakes.Device("relaunched", plugin, kv, new org.relaychat.agent.store.KeyValueStore.Memory());
        devices.add(b);
        b.openPage();
        b.ui.answer = null; // never answers: a prompt would time out
        assertTrue(run(plugin, "snapshot", null).get("ok").getAsBoolean());
        assertEquals("no prompt after a relaunch", 0, b.ui.asked.get());
    }

    @Test
    public void originRecheckAsksForTheNewPageThenGivesUp() {
        FakePlugin plugin = new FakePlugin();
        plugin.evalAllowedSites = Collections.singletonList("*");
        Fakes.Device a = device(plugin);
        Fakes.Page page = a.openPage();
        String changed = "{\"ok\":true,\"value\":{\"originChanged\":\"https://next.example\"}}";
        page.runtime.evalAnswers.add(changed);
        page.runtime.moveTo = "https://next.example/landing";
        JsonObject r = run(plugin, "eval", eval("return 1;"));
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("https://next.example", str(r, "origin"));
        assertEquals("asked for the first origin, then for the new one", 2, a.ui.evalAsked.get());
        assertEquals("https://next.example", page.runtime.evalGuards.get(1));

        page.runtime.evalAnswers.add(changed);
        page.runtime.evalAnswers.add(changed);
        page.runtime.evalAnswers.add(changed);
        r = run(plugin, "eval", eval("return 1;"));
        assertEquals("origin_changed", str(r, "error"));
    }

    @Test
    public void timeoutThrowAndStuckPage() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        Fakes.Page page = a.openPage();
        a.ui.evalAnswer = AgentHost.EvalAnswer.SITE;
        page.runtime.evalAnswers.add("{\"ok\":true,\"value\":{\"ok\":false,\"timedOut\":true,\"message\":\"timed out after 500 ms\",\"stack\":\"\",\"console\":[],\"dropped\":0,\"ms\":501}}");
        JsonObject r = run(plugin, "eval", "{\"code\":\"await new Promise(() => {})\",\"purpose\":\"wait\",\"timeout_ms\":500}");
        assertFalse(r.get("ok").getAsBoolean());
        assertTrue(r.get("timed_out").getAsBoolean());
        JsonObject error = r.getAsJsonObject("error");
        assertEquals("timed out after 500 ms", error.get("message").getAsString());
        assertTrue(error.has("stack") && error.get("timed_out").getAsBoolean());
        assertEquals("the code ran past its 500 ms timeout on shop.example", str(r, "outcome"));

        page.runtime.evalAnswers.add("{\"ok\":true,\"value\":{\"ok\":false,\"timedOut\":false,\"message\":\"boom\",\"stack\":\"Error: boom\\n at x\",\"console\":[\"warn: w\"],\"dropped\":3,\"ms\":2}}");
        r = run(plugin, "eval", eval("throw new Error('boom')"));
        assertEquals("the code threw on shop.example: boom", str(r, "outcome"));
        assertEquals("Error: boom\n at x", r.getAsJsonObject("error").get("stack").getAsString());
        assertEquals(3, r.get("console_dropped").getAsInt());

        page.runtime.evalAnswers.add("{\"ok\":false,\"error\":\"syntax\"}");
        r = run(plugin, "eval", eval("return )"));
        assertTrue(str(r, "outcome"), str(r, "outcome").contains("not valid JavaScript"));

        page.runtime.evalAnswers.add(new PageFrozenException("stuck"));
        r = run(plugin, "eval", eval("while (true) {}"));
        assertEquals("page_frozen", str(r, "error"));
        assertTrue(r.get("timed_out").getAsBoolean());
        assertEquals("site", str(r, "approval"));
        assertEquals("the stuck page's browser was closed", 1, page.closed);
    }

    @Test
    public void bigValuesAreCut() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        Fakes.Page page = a.openPage();
        StringBuilder json = new StringBuilder("\\\"");
        for (int i = 0; i < 70_000; i++) json.append('x');
        json.append("\\\"");
        page.runtime.evalAnswers.add("{\"ok\":true,\"value\":{\"ok\":true,\"type\":\"string\",\"json\":\"" + json + "\",\"stringified\":false,\"truncatedAt\":0,\"console\":[],\"dropped\":0,\"ms\":4}}");
        JsonObject r = run(plugin, "eval", eval("return 'x'.repeat(70000)"));
        assertTrue(r.get("truncated").getAsBoolean());
        assertEquals(70_002, r.get("value_bytes").getAsInt());
        assertEquals(64 << 10, str(r, "value").length());
        page.runtime.evalAnswers.add("{\"ok\":true,\"value\":{\"ok\":true,\"type\":\"HTMLParagraphElement\",\"json\":\"\\\"<p>hi</p>\\\"\",\"stringified\":true,\"truncatedAt\":0,\"console\":[],\"dropped\":0,\"ms\":1}}");
        r = run(plugin, "eval", eval("return document.querySelector('p')"));
        assertEquals("<p>hi</p>", str(r, "value"));
        assertEquals("HTMLParagraphElement", str(r, "type"));
        assertTrue(r.get("stringified").getAsBoolean());
    }

    @Test
    public void evalNeverOpensABrowser() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        JsonObject r = run(plugin, "eval", eval("return 1;"));
        assertEquals("no_browser", str(r, "error"));
        assertEquals(0, a.screens.opened.get());
        assertEquals(0, a.ui.asked.get());
    }

    // MARK: Stop, the cover, Take over

    @Test
    public void coverIsUpOnlyWhileACommandActs() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        a.openPage();
        run(plugin, "snapshot", null);
        assertFalse(a.ui.cover);
        final FakePlugin.Record wait = plugin.send(id(), "wait", Fakes.args("{\"seconds\":3}"), 8_000);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.ui.cover;
            }
        }, 2_000));
        assertTrue(a.session.debugState().get("coverVisible").getAsBoolean());
        assertTrue(a.session.takeOver());
        assertTrue("Take over takes the cover away", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return !a.ui.cover;
            }
        }, 2_000));
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return wait.result != null;
            }
        }, 4_000));
        JsonObject w = wait.resultJson();
        assertTrue(w.get("taken_over").getAsBoolean());
        assertTrue(str(w, "outcome").contains("the person took the page over"));
        assertTrue(str(w, "handover_id").matches("pc-takeover-[0-9a-f-]{27}-botbotbo"));
        assertEquals("take_over", str(w, "handover_kind"));
        assertTrue(a.ui.lastBar, a.ui.lastBar.startsWith("You have the page | Agent Browser waits until you give it back. | [Give back]"));
        JsonObject refused = run(plugin, "snapshot", null);
        assertEquals("person_in_control", str(refused, "error"));
        assertTrue(a.ui.lastBar, a.ui.lastBar.contains("it asked 1 time."));
        assertFalse("no cover while the person has the page", a.ui.cover);
        assertTrue(a.session.giveBackPage());
        JsonObject next = run(plugin, "snapshot", null);
        assertTrue(str(next, "outcome").startsWith("The person took the page for "));
        assertFalse(a.ui.cover);
    }

    @Test
    public void giveBackWithoutRefusalsTellsNobody() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        a.openPage();
        run(plugin, "snapshot", null);
        assertTrue(a.session.takeOver());
        assertTrue(a.session.giveBackPage());
        sleep(400);
        assertTrue("no hand-over ended: nothing to tell", plugin.handoverEnds.isEmpty());
    }

    @Test
    public void takeOverNeedsTheBar() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin);
        a.openPage();
        assertFalse("no bot has driven since launch: nothing to take over", a.session.takeOver());
    }

    @Test
    public void stopEndsTheRunTheQueueAndTheHandOver() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        a.openPage();
        run(plugin, "snapshot", null);
        final FakePlugin.Record wait = plugin.send(id(), "wait", Fakes.args("{\"seconds\":4}"), 8_000);
        final FakePlugin.Record queued = plugin.send(id(), "snapshot", null, 8_000);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.session.debugState().get("queued").getAsInt() == 1 && a.ui.cover;
            }
        }, 2_000));
        a.session.stopAgent(false);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return wait.result != null && queued.result != null;
            }
        }, 4_000) || fail("wait=" + (wait.result != null) + " queued=" + (queued.result != null) + " " + a.session.debugState()));
        assertEquals("stopped", str(queued.resultJson(), "error"));
        assertTrue(str(wait.resultJson(), "outcome"), str(wait.resultJson(), "outcome").contains("the person stopped you"));
        assertEquals("", a.ui.lastBar);
        // A hand-over ends stopped.
        a.ui.answer = AgentHost.ConsentAnswer.ALLOW;
        final String hand = id();
        final FakePlugin.Record r = plugin.send(hand, "hand_over", Fakes.args("{\"reason\":\"Sign in\"}"), 6_000);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.session.debugState().get("handedOver").getAsBoolean();
            }
        }, 3_000) || fail(r.result != null ? r.resultJson().toString() : a.session.debugState().toString()));
        assertTrue(a.ui.lastBar, a.ui.lastBar.startsWith("Agent Browser handed you the page | Sign in\nTap Done when you're finished. | [Done]"));
        a.session.stopAgent(false);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "stopped".equals(plugin.handoverEnds.get(hand));
            }
        }, 3_000));
        // The hand_over's own result may land after the end was posted (seen once under load: NPE on a null result).
        assertTrue("the hand_over answered", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, 3_000));
        assertNull(r.resultJson().get("error"));
    }

    // MARK: Minimized browsers

    @Test
    public void personMinimizedStaysUntilANewRequest() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin);
        Fakes.Page page = a.openPage();
        run(plugin, "snapshot", null);
        page.minimized = true;
        a.session.personMinimized(page);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.session.debugState().get("personMinimized").getAsBoolean();
            }
        }, 2_000));
        run(plugin, "click", "{\"index\":0}");
        assertEquals("kept minimized for the task", 0, a.screens.maximized.get());
        a.session.personSentRequest();
        run(plugin, "click", "{\"index\":0}");
        assertEquals("a new request: it comes back on top", 1, a.screens.maximized.get());
        page.minimized = true;
        a.session.personMinimized(page);
        sleep(200);
        JsonObject hand = run(plugin, "hand_over", "{\"reason\":\"Pay, please\"}");
        assertTrue(hand.get("ok").getAsBoolean());
        assertEquals("hand_over brings it back", 2, a.screens.maximized.get());
        a.session.finishHandOver();
    }

    private static boolean fail(String why) {
        throw new AssertionError(why);
    }

    @Test
    public void personMinimizedEndsWhenTheCommandsPause() {
        FakePlugin plugin = new FakePlugin();
        org.relaychat.agent.session.AgentSession.Timing t = Fakes.fastTiming();
        t.personMinimizedGapMs = 400;
        Fakes.Device a = new Fakes.Device("gap", plugin, new org.relaychat.agent.store.KeyValueStore.Memory(), new org.relaychat.agent.store.KeyValueStore.Memory(), t);
        devices.add(a);
        Fakes.Page page = a.openPage();
        run(plugin, "snapshot", null);
        page.minimized = true;
        a.session.personMinimized(page);
        sleep(100);
        run(plugin, "click", "{\"index\":0}");
        assertEquals("within the task: kept minimized", 0, a.screens.maximized.get());
        page.minimized = true;
        sleep(600);
        run(plugin, "click", "{\"index\":0}");
        assertEquals("after a pause longer than the gap: back on top", 1, a.screens.maximized.get());
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignore) {
        }
    }

    static {
        assertTrue(new JsonArray() != null);
    }
}
