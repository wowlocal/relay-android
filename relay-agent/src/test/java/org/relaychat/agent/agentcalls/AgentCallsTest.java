package org.relaychat.agent.agentcalls;

import com.google.gson.JsonObject;

import org.junit.Test;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.AgentHost;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * relay.agent's device side against iOS {@code RelayAppAgent.swift}, over a model of the plugin checked by
 * {@code agentcalls_test.go}'s cases. The clock is manual: a long poll and a 2 s retry move it, so nothing sleeps.
 */
public class AgentCallsTest {
    final ManualClock clock = new ManualClock(1_764_000_000_000L);
    final FakeAppCallsPlugin plugin = new FakeAppCallsPlugin(clock);
    final FileStore.Memory files = new FileStore.Memory();
    /** Work handed to the agent lane runs when the test says (a real lane runs it soon). */
    final List<Runnable> lane = new ArrayList<Runnable>();
    final Executor laneExecutor = new Executor() {
        @Override
        public void execute(Runnable r) {
            lane.add(r);
        }
    };
    TellOutbox outbox = new TellOutbox(plugin, files, "relay-apps/u1/agent-outbox.json", clock, laneExecutor);
    AgentCalls agent = new AgentCalls(plugin, clock, new ResultCache(files, "relay-apps/u1/agent-cache.json"), outbox, laneExecutor);

    void runLane() {
        while (!lane.isEmpty()) lane.remove(0).run();
    }

    AgentAnswer send(String json) {
        return agent.respond("water", Util.utf8(json), null);
    }

    @Test
    public void callPendingClaimedDoneInOneLongPoll() {
        // agentcalls_test.go TestAppCallSingleClaimAndResult: the device's request learns the result.
        AgentAnswer a = send("{\"op\":\"call\",\"name\":\"mcp__github__get_me\",\"args\":{\"x\":1}}");
        assertEquals(200, a.status);
        assertTrue(a.ok());
        assertEquals(42, a.body.get("value").getAsInt());
        assertEquals("call", Util.str(a.body, "kind"));
        assertFalse(a.body.get("cached").getAsBoolean());
        assertEquals(1000, Util.num(a.body, "ms", -1));
        FakeAppCallsPlugin.Call c = plugin.calls.get(Util.str(a.body, "id"));
        assertEquals("a UUID minted for this call", 36, c.id.length());
        assertEquals("mcp__github__get_me", Util.str(c.request, "name"));
        assertEquals("{\"x\":1}", c.request.get("args").toString());
        assertEquals("water", Util.str(c.request, "app_id"));
        assertTrue(c.request.has("sent_at"));
        assertEquals(1, plugin.count("POST v2/app-calls?wait=20"));
    }

    @Test
    public void longCallsGoOnWithGets() {
        plugin.worker.resultAfterMs = 45_000;
        AgentAnswer a = send("{\"op\":\"ask\",\"text\":\"summarise\",\"data\":[1,2],\"schema\":{\"type\":\"object\"},\"timeout\":90000}");
        assertTrue(a.toString(), a.ok());
        assertEquals(1, plugin.count("POST v2/app-calls?wait=20"));
        assertEquals(2, plugin.count("GET v2/app-calls/"));
        FakeAppCallsPlugin.Call c = plugin.calls.values().iterator().next();
        assertEquals(90000, Util.num(c.request, "timeout_ms", 0));
        assertEquals("[1,2]", c.request.get("data").toString());
        assertEquals("{\"type\":\"object\"}", c.request.get("schema").toString());
    }

    @Test
    public void unclaimedEndsAgentUnavailable() {
        // TestAppCallUnclaimedEndsAgentUnavailable: no claim in 10 s.
        plugin.worker.claimAfterMs = -1;
        AgentAnswer a = send("{\"op\":\"call\",\"name\":\"t\"}");
        assertFalse(a.ok());
        assertEquals("agent_unavailable", a.error());
        assertEquals("the bot's Hermes did not pick the call up", Util.str(a.body, "detail"));
    }

    @Test
    public void claimedWithoutResultEndsTimeout() {
        plugin.worker.resultAfterMs = -1;
        AgentAnswer a = send("{\"op\":\"tools\"}");
        assertEquals("timeout", a.error());
        assertEquals("tools", Util.str(a.body, "kind"));
        assertFalse(plugin.calls.values().iterator().next().request.has("name"));
    }

    @Test
    public void refusedAtOnceWithoutAWorker() {
        // TestAppCallRefusedAtOnceWithoutWorker: 503, nothing stored.
        plugin.online = false;
        AgentAnswer a = send("{\"op\":\"call\",\"name\":\"t\"}");
        assertEquals(200, a.status);
        assertEquals("agent_unavailable", a.error());
        assertEquals(40000, Util.num(a.body, "last_poll_ms_ago", 0));
        assertTrue(plugin.calls.isEmpty());
        assertEquals("no retry after a refusal", 1, plugin.count("POST"));
    }

    @Test
    public void rateLimitedCarriesRetryAfter() {
        // TestAppCallRateLimit: the page's RelayAgentError gets retryAfterMs from retry_after_ms.
        plugin.rateLimitNext = 1;
        AgentAnswer a = send("{\"op\":\"ask\",\"text\":\"hi\"}");
        assertEquals("rate_limited", a.error());
        assertEquals(41000, Util.num(a.body, "retry_after_ms", 0));
        assertTrue(a.body.has("ms"));
    }

    @Test
    public void appNotFoundIsRefused() {
        AgentAnswer a = agent.respond("gone", Util.utf8("{\"op\":\"call\",\"name\":\"t\"}"), null);
        assertEquals("app_not_found", a.error());
    }

    @Test
    public void networkAndServerFailuresRetryTheSameIdEveryTwoSeconds() {
        plugin.dropNext = 2;
        plugin.failNextStatus = 502;
        plugin.failNextCount = 1;
        AgentAnswer a = send("{\"op\":\"call\",\"name\":\"t\"}");
        assertTrue(a.toString(), a.ok());
        assertEquals(4, plugin.count("POST v2/app-calls?wait=20"));
        assertEquals(3, clock.sleeps);
        assertEquals("one id, one call", 1, plugin.calls.size());
    }

    @Test
    public void duplicateIdAfterALostAnswer() {
        // The POST reached the plugin but its answer was lost: the same id again answers the stored call
        // (agentcalls.go handleCreateAppCall, "duplicate": true) and never runs it twice.
        plugin.worker.resultAfterMs = 30_000;
        final FakeAppCallsPlugin inner = plugin;
        final int[] posts = {0};
        AgentCalls lossy = new AgentCalls(new org.relaychat.agent.wire.PluginTransport() {
            @Override
            public Response request(String method, String path, byte[] body, int timeoutMs) {
                Response r = inner.request(method, path, body, timeoutMs);
                return method.equals("POST") && posts[0]++ == 0 ? null : r;
            }
        }, clock, new ResultCache(files, "c.json"), outbox, laneExecutor);
        AgentAnswer a = lossy.respond("water", Util.utf8("{\"op\":\"call\",\"name\":\"t\"}"), null);
        assertTrue(a.toString(), a.ok());
        assertEquals(1, plugin.calls.size());
        assertEquals(2, plugin.count("POST v2/app-calls?wait=20"));
    }

    @Test
    public void unreachableUntilTheCallsTimePlusFifteenSeconds() {
        plugin.dropNext = 1000;
        long started = clock.elapsedMs();
        AgentAnswer a = send("{\"op\":\"call\",\"name\":\"t\",\"timeout\":5000}");
        assertEquals("network", a.error());
        assertEquals("Relay could not reach the server", Util.str(a.body, "detail"));
        long took = clock.elapsedMs() - started;
        assertTrue(String.valueOf(took), took > 20_000 && took <= 23_000);
        assertNotNull(Util.str(a.body, "id"));
    }

    @Test
    public void serverErrorsUntilTheDeadlineEndTimeout() {
        plugin.failNextStatus = 500;
        plugin.failNextCount = 1000;
        AgentAnswer a = send("{\"op\":\"tools\"}");
        assertEquals("timeout", a.error());
        assertEquals("no answer in time", Util.str(a.body, "detail"));
    }

    @Test
    public void callForgottenByTheServerEndsTimeout() {
        plugin.worker.resultAfterMs = 30_000;
        final FakeAppCallsPlugin inner = plugin;
        AgentCalls forgetful = new AgentCalls(new org.relaychat.agent.wire.PluginTransport() {
            @Override
            public Response request(String method, String path, byte[] body, int timeoutMs) {
                if (method.equals("GET")) inner.calls.clear();
                return inner.request(method, path, body, timeoutMs);
            }
        }, clock, new ResultCache(files, "c.json"), outbox, laneExecutor);
        AgentAnswer a = forgetful.respond("water", Util.utf8("{\"op\":\"call\",\"name\":\"t\"}"), null);
        assertEquals("timeout", a.error());
        assertEquals("the call is no longer known to the server", Util.str(a.body, "detail"));
    }

    @Test
    public void thePageGoingAwayCancelsUnlessInto() {
        // TestAppCallCancelBeforeClaim: a pending call cancelled never runs.
        plugin.claimWindowMs = 30_000;
        plugin.worker.claimAfterMs = 25_000; // still pending after the first long poll
        final int[] checks = {0};
        AgentCalls.Cancel afterFirstPoll = new AgentCalls.Cancel() {
            @Override
            public boolean isCancelled() {
                return ++checks[0] > 2;
            }
        };
        AgentAnswer a = agent.respond("water", Util.utf8("{\"op\":\"call\",\"name\":\"t\"}"), afterFirstPoll);
        assertEquals(499, a.status);
        assertEquals("cancelled", a.error());
        assertEquals(0, plugin.count("POST v2/app-calls/"));
        runLane();
        assertEquals(1, plugin.count("POST v2/app-calls/"));
        assertEquals("cancelled", plugin.calls.values().iterator().next().state);
        // With into, the call goes on (its value must land in the app's data).
        checks[0] = 0;
        a = agent.respond("water", Util.utf8("{\"op\":\"call\",\"name\":\"t\",\"into\":\"repos\"}"), afterFirstPoll);
        assertEquals("cancelled", a.error());
        runLane();
        assertEquals(1, plugin.count("POST v2/app-calls/"));
    }

    @Test
    public void intoIsReported() {
        AgentAnswer a = send("{\"op\":\"call\",\"name\":\"t\",\"into\":\"repos\"}");
        assertEquals("{\"key\":\"repos\",\"written\":true}", a.body.get("into").toString());
        assertEquals("repos", Util.str(plugin.calls.values().iterator().next().request, "into"));
    }

    @Test
    public void aFailedResultStaysFailed() {
        plugin.worker.result = "{\"ok\":false,\"error\":\"tool_error\",\"detail\":\"boom\"}";
        AgentAnswer a = send("{\"op\":\"call\",\"name\":\"t\",\"maxAge\":60000}");
        assertEquals("tool_error", a.error());
        assertEquals("boom", Util.str(a.body, "detail"));
        assertEquals("failures are not cached", 0, agent.cache().size());
        plugin.worker.result = "{\"value\":1}";
        assertEquals("failed", send("{\"op\":\"call\",\"name\":\"t\"}").error());
    }

    @Test
    public void resultCache() {
        AgentAnswer first = send("{\"op\":\"call\",\"name\":\"t\",\"args\":{\"a\":1,\"b\":2},\"maxAge\":60000}");
        assertTrue(first.ok());
        clock.advance(5000);
        // Same call (keys in another order, another timeout): from the cache, with its age and the first call's id.
        AgentAnswer again = send("{\"op\":\"call\",\"name\":\"t\",\"args\":{\"b\":2,\"a\":1},\"maxAge\":60000,\"timeout\":9000}");
        assertTrue(again.body.get("cached").getAsBoolean());
        assertEquals(5000, Util.num(again.body, "age_ms", 0));
        assertEquals(Util.str(first.body, "id"), Util.str(again.body, "id"));
        assertEquals(1, plugin.calls.size());
        // Other args, another into, or older than maxAge: a new call.
        assertFalse(send("{\"op\":\"call\",\"name\":\"t\",\"args\":{\"a\":2},\"maxAge\":60000}").body.get("cached").getAsBoolean());
        assertFalse(send("{\"op\":\"call\",\"name\":\"t\",\"args\":{\"a\":1,\"b\":2},\"into\":\"k\",\"maxAge\":60000}").body.get("cached").getAsBoolean());
        assertFalse(send("{\"op\":\"call\",\"name\":\"t\",\"args\":{\"a\":1,\"b\":2},\"maxAge\":1000}").body.get("cached").getAsBoolean());
        // Without maxAge nothing is read from the cache.
        assertFalse(send("{\"op\":\"call\",\"name\":\"t\",\"args\":{\"a\":1,\"b\":2}}").body.get("cached").getAsBoolean());
        // On disk: a relaunch still answers from it.
        ResultCache reloaded = new ResultCache(files, "relay-apps/u1/agent-cache.json");
        assertEquals(agent.cache().size(), reloaded.size());
        agent.cache().clear();
        assertEquals(0, new ResultCache(files, "relay-apps/u1/agent-cache.json").size());
    }

    @Test
    public void cacheLimits() {
        ResultCache c = new ResultCache(files, "x.json");
        JsonObject small = Util.parseObject("{\"ok\":true,\"value\":1}");
        for (int i = 0; i < 130; i++) {
            c.put("k" + i, small, 1000 + i);
        }
        assertEquals(ResultCache.MAX_ENTRIES, c.size());
        assertNull("the oldest went", c.get("k0", 1_000_000, 2000));
        assertNotNull(c.get("k129", 1_000_000, 2000));
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 300_000; i++) big.append('x');
        JsonObject large = new JsonObject();
        large.addProperty("value", big.toString());
        assertFalse(c.put("big", large, 3000));
        assertNotEquals(ResultCache.key(Util.parseObject("{\"kind\":\"call\",\"name\":\"a\"}")),
                ResultCache.key(Util.parseObject("{\"kind\":\"ask\",\"name\":\"a\"}")));
        assertEquals(ResultCache.key(Util.parseObject("{\"kind\":\"call\",\"sent_at\":1,\"id\":\"x\",\"timeout_ms\":5}")),
                ResultCache.key(Util.parseObject("{\"kind\":\"call\",\"sent_at\":2}")));
    }

    @Test
    public void statusAndBadOps() {
        AgentAnswer s = send("{\"op\":\"status\"}");
        assertTrue(s.ok());
        JsonObject v = s.body.getAsJsonObject("value");
        assertEquals("online", Util.str(v, "agent"));
        assertTrue(v.get("reachable").getAsBoolean());
        assertFalse(v.has("ok"));
        plugin.dropNext = 1;
        v = send("{\"op\":\"status\"}").body.getAsJsonObject("value");
        assertEquals("unknown", Util.str(v, "agent"));
        assertFalse(v.get("reachable").getAsBoolean());
        assertEquals("bad_args", send("{}").error());
        assertEquals("bad_args", send("not json").error());
        assertEquals("bad_args", send("{\"op\":\"nope\"}").error());
        assertEquals("bad_args", send("{\"op\":\"call\"}").error());
        assertEquals("bad_args", send("{\"op\":\"ask\",\"text\":\"\"}").error());
        assertEquals(400, send("{\"op\":\"call\"}").status);
        assertTrue(plugin.calls.isEmpty());
    }

    // MARK: tell and the outbox

    @Test
    public void tellIsWrittenFirstAndAnsweredAtOnce() {
        AgentAnswer a = send("{\"op\":\"tell\",\"event\":\"glass_logged\",\"data\":{\"glasses_today\":6}}");
        assertTrue(a.ok());
        JsonObject v = a.body.getAsJsonObject("value");
        assertTrue(v.get("queued").getAsBoolean());
        String id = Util.str(v, "id");
        assertEquals("tell", Util.str(a.body, "kind"));
        // Written before any send.
        assertTrue(Util.string(files.read("relay-apps/u1/agent-outbox.json")).contains(id));
        assertEquals(0, plugin.count("POST"));
        runLane();
        assertEquals(1, (int) plugin.tellsDelivered.get(id));
        assertEquals(0, outbox.size());
        FakeAppCallsPlugin.Call c = plugin.calls.get(id);
        assertEquals("tell", c.kind);
        assertEquals("glass_logged", Util.str(c.request, "event"));
        assertEquals("{\"glasses_today\":6}", c.request.get("data").toString());
        assertEquals(1, plugin.count("POST v2/app-calls?wait=0"));
    }

    @Test
    public void keptOnNetwork429And5xxDroppedOnRefusal() {
        send("{\"op\":\"tell\",\"event\":\"a\",\"data\":1}");
        send("{\"op\":\"tell\",\"event\":\"b\"}");
        lane.clear();
        plugin.dropNext = 1;
        outbox.flush("foreground");
        assertEquals("no network: both kept, the rest waits", 2, outbox.size());
        assertEquals(1, outbox.items().get(0).attempts);
        plugin.failNextStatus = 429;
        plugin.failNextCount = 1;
        outbox.flush("connected");
        assertEquals(2, outbox.size());
        plugin.failNextStatus = 503;
        plugin.failNextCount = 1;
        outbox.flush("tab");
        assertEquals(2, outbox.size());
        assertEquals(3, outbox.items().get(0).attempts);
        plugin.failNextStatus = 404;
        plugin.failNextCount = 1;
        outbox.flush("launch");
        assertEquals("a refused for good, b sent", 0, outbox.size());
        assertEquals(1, plugin.tellsDelivered.size());
    }

    @Test
    public void replayAfterARelaunchIsNeverDeliveredTwice() {
        // TestAppTellWaitsForTheWorkerAndIsNotDuplicated: the same id again answers the stored call.
        send("{\"op\":\"tell\",\"event\":\"a\"}");
        lane.clear();
        String id = outbox.items().get(0).id;
        // The send reached the plugin but Relay died before it saw the answer: the outbox still has it.
        final FakeAppCallsPlugin inner = plugin;
        TellOutbox dying = new TellOutbox(new org.relaychat.agent.wire.PluginTransport() {
            @Override
            public Response request(String method, String path, byte[] body, int timeoutMs) {
                inner.request(method, path, body, timeoutMs);
                return null;
            }
        }, files, "relay-apps/u1/agent-outbox.json", clock, laneExecutor);
        dying.flush("tell");
        assertEquals(1, dying.size());
        TellOutbox relaunched = new TellOutbox(plugin, files, "relay-apps/u1/agent-outbox.json", clock, laneExecutor);
        assertEquals(id, relaunched.items().get(0).id);
        relaunched.flush("launch");
        assertEquals(0, relaunched.size());
        assertEquals("one call for the id", 1, (int) plugin.tellsDelivered.get(id));
        assertEquals(2, plugin.count("POST v2/app-calls?wait=0"));
    }

    @Test
    public void droppedAfter24HoursAndHeld() {
        send("{\"op\":\"tell\",\"event\":\"old\"}");
        lane.clear();
        outbox.setHold(true);
        outbox.flush("foreground");
        assertEquals("held (DEBUG agent-hold)", 1, outbox.size());
        assertEquals(0, plugin.count("POST"));
        outbox.setHold(false);
        clock.advanceWall(TellOutbox.LIFETIME_MS + 1);
        outbox.flush("launch");
        assertEquals(0, outbox.size());
        assertEquals(0, plugin.count("POST"));
    }

    @Test
    public void tellChecks() {
        assertEquals("bad_args", send("{\"op\":\"tell\"}").error());
        StringBuilder longName = new StringBuilder();
        for (int i = 0; i < 65; i++) longName.append('e');
        assertEquals("bad_args", send("{\"op\":\"tell\",\"event\":\"" + longName + "\"}").error());
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 530_000; i++) big.append('x');
        assertEquals("bad_args", send("{\"op\":\"tell\",\"event\":\"e\",\"data\":\"" + big + "\"}").error());
        outbox.setHold(true);
        for (int i = 0; i < TellOutbox.LIMIT; i++) {
            assertTrue(send("{\"op\":\"tell\",\"event\":\"e\"}").ok());
        }
        AgentAnswer full = send("{\"op\":\"tell\",\"event\":\"e\"}");
        assertEquals(429, full.status);
        assertEquals("rate_limited", full.error());
    }

    // MARK: presence (§8.1)

    static final class State implements AgentHost.AppState {
        boolean foreground;
        boolean selected = true;

        @Override public boolean isForeground() { return foreground; }
        @Override public boolean isSelectedAccount() { return selected; }
    }

    @Test
    public void presenceOnlyFromTheForegroundSelectedAccount() {
        State state = new State();
        PresencePolicy p = new PresencePolicy(plugin, state, outbox, "android-dev1", clock, laneExecutor);
        send("{\"op\":\"tell\",\"event\":\"queued\"}");
        lane.clear();
        // Process started by the keep-alive service, socket connects in the background: outbox yes, presence no.
        p.onLaunch();
        p.onConnected();
        runLane();
        assertTrue(plugin.presence.isEmpty());
        assertEquals("the outbox goes on every trigger", 0, outbox.size());
        assertEquals(2, p.skipped());
        // In front but another account is shown: no presence for this one.
        state.foreground = true;
        state.selected = false;
        p.onForeground();
        runLane();
        assertTrue(plugin.presence.isEmpty());
        // In front and selected: resume, account switch, onConnected while in front, the Apps tab.
        state.selected = true;
        p.onForeground();
        p.onAccountSelected();
        p.onConnected();
        p.onAppsTab();
        runLane();
        assertEquals(4, plugin.presence.size());
        assertEquals("android-dev1", plugin.presence.get(0));
        assertEquals("[\"w1\"]", p.debugState().get("settled").toString());
        // Gone to the background before the lane ran: checked again, not posted.
        p.onForeground();
        state.foreground = false;
        runLane();
        assertEquals(4, plugin.presence.size());
        p.onBackground();
        runLane();
        assertEquals(4, plugin.presence.size());
    }
}
