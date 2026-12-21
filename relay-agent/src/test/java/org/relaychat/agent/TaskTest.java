package org.relaychat.agent;

import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.session.AgentSession;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.session.KeepAwake;
import org.relaychat.agent.store.KeyValueStore;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Parallel tasks (docs relay-agent-tasks.md "Unit and Go tests"; docs/relay/AGENT-TASKS.md): a task per
 * {@code (bot, task)}, run concurrently on the account's agent pages (offscreen on), with the cap, eviction, per-task
 * Stop and hand-over, consent coalesced per bot, one code card at a time, the default task, {@code close {all}},
 * {@code status}'s list and the results' fields.
 */
public class TaskTest {
    static final String BOT2 = "bot2bot2bot2bot2bot2bot2bo";
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();
    private int ids;

    private Fakes.Device device(FakePlugin plugin) {
        return device(plugin, null);
    }

    private Fakes.Device device(FakePlugin plugin, KeepAwake awake) {
        Fakes.Device d = new Fakes.Device("task-" + devices.size(), plugin, new KeyValueStore.Memory(), new KeyValueStore.Memory(),
                Fakes.fastTiming(), awake);
        d.session.setOffscreen(true);
        devices.add(d);
        return d;
    }

    @After
    public void tearDown() {
        for (Fakes.Device d : devices) d.session.stop();
    }

    private FakePlugin.Record send(FakePlugin plugin, String bot, String task, String action, String args) {
        ids++;
        return plugin.sendTask(String.format("%08d-task-4ccc-8ddd-%012d", ids, ids), bot, task, task != null ? "T " + task : null,
                action, args != null ? Fakes.args(args) : null, 20_000);
    }

    private static JsonObject result(final FakePlugin.Record r, long timeoutMs) {
        assertTrue("answered: " + r.id, Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, timeoutMs));
        return r.resultJson();
    }

    private JsonObject run(FakePlugin plugin, String bot, String task, String action, String args) {
        return result(send(plugin, bot, task, action, args), 10_000);
    }

    private static JsonObject taskState(Fakes.Device d, String key) {
        for (com.google.gson.JsonElement e : d.session.debugState().getAsJsonArray("tasks")) {
            if (e.getAsJsonObject().get("key").getAsString().equals(key)) return e.getAsJsonObject();
        }
        return null;
    }

    @Test
    public void twoTasksGetTwoPagesAndRunConcurrently() throws Exception {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        JsonObject a = run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        JsonObject b = run(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        assertTrue(a.toString(), a.get("ok").getAsBoolean());
        assertTrue(b.toString(), b.get("ok").getAsBoolean());
        assertEquals("a", a.get("task").getAsString());
        assertEquals("b", b.get("task").getAsString());
        assertEquals("a page per task", 2, d.screens.agentOpened.get());
        assertNotEquals(d.screens.taskPages.get(FakePlugin.BOT + "/a"), d.screens.taskPages.get(FakePlugin.BOT + "/b"));
        assertEquals("one Allow for the bot", 1, d.ui.asked.get());
        // A slow task does not block: A waits 3 s, B answers meanwhile.
        FakePlugin.Record wait = send(plugin, FakePlugin.BOT, "a", "wait", "{\"seconds\":3}");
        Thread.sleep(300);
        int aCalls = d.screens.taskPages.get(FakePlugin.BOT + "/a").runtime.calls.size();
        long started = System.currentTimeMillis();
        JsonObject snap = run(plugin, FakePlugin.BOT, "b", "snapshot", null);
        long took = System.currentTimeMillis() - started;
        assertTrue(snap.toString(), snap.get("ok").getAsBoolean());
        assertTrue("B answered while A waited (" + took + " ms)", took < 1_500);
        assertTrue("A is still waiting", wait.result == null);
        assertTrue(d.screens.taskPages.get(FakePlugin.BOT + "/b").runtime.calls.contains("snapshot"));
        assertEquals("A's page never got B's snapshot", aCalls, d.screens.taskPages.get(FakePlugin.BOT + "/a").runtime.calls.size());
        assertTrue(result(wait, 6_000).get("ok").getAsBoolean());
        // The ack says what the device supports while offscreen is on.
        assertTrue(plugin.ackBodies.toString(), plugin.ackBodies.get(0).contains("\"features\":[\"tasks\",\"widget_snapshot\",\"app_snapshot\",\"app_browse_debug\",\"app_log\",\"snapshot_browse\",\"cloud_take_back\"]"));
    }

    @Test
    public void theDefaultTaskIsTheBotsOnePageAndNotATasks() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        assertTrue(run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}").get("ok").getAsBoolean());
        JsonObject x = run(plugin, FakePlugin.BOT, null, "open", "{\"url\":\"https://shop.example/default\"}");
        assertTrue(x.toString(), x.get("ok").getAsBoolean());
        assertFalse("no task field for the default task", x.has("task"));
        Fakes.Page def = d.screens.taskPages.get(FakePlugin.BOT + "/");
        assertNotNull(def);
        int aCalls = d.screens.taskPages.get(FakePlugin.BOT + "/a").runtime.calls.size();
        int defCalls = def.runtime.calls.size();
        JsonObject y = run(plugin, FakePlugin.BOT, null, "snapshot", null);
        assertTrue(y.get("ok").getAsBoolean());
        assertTrue("the second default command used the default page", def.runtime.calls.size() > defCalls);
        assertEquals(aCalls, d.screens.taskPages.get(FakePlugin.BOT + "/a").runtime.calls.size());
        assertEquals("two pages: the task's and the default", 2, d.screens.agentOpened.get());
        // A task never opened: no_browser (no task_closed); status there is ok.
        JsonObject none = run(plugin, FakePlugin.BOT, "never", "snapshot", null);
        assertEquals("no_browser", none.get("error").getAsString());
        assertFalse(none.has("task_closed"));
        assertTrue(run(plugin, FakePlugin.BOT, "never", "status", null).get("ok").getAsBoolean());
    }

    @Test
    public void stoppingOneTaskLeavesTheOtherAndTheBotAsksAgainForAnyNewPage() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        run(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        assertEquals(1, d.ui.asked.get());
        FakePlugin.Record wait = send(plugin, FakePlugin.BOT, "b", "wait", "{\"seconds\":8}");
        FakePlugin.Record queued = send(plugin, FakePlugin.BOT, "b", "snapshot", null);
        Thread.sleep(400);
        d.session.stopTask(FakePlugin.BOT + "/b", false);
        JsonObject w = result(wait, 4_000);
        assertEquals(w.toString(), "stopped", w.get("error").getAsString());
        assertEquals("stopped", result(queued, 4_000).get("error").getAsString());
        JsonObject a = run(plugin, FakePlugin.BOT, "a", "snapshot", null);
        assertTrue("A goes on: " + a, a.get("ok").getAsBoolean());
        // B's next open and an open under a new task name both ask again.
        assertTrue(run(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://shop.example/b2\"}").get("ok").getAsBoolean());
        assertEquals("B's reopen asked", 2, d.ui.asked.get());
        d.session.stopTask(FakePlugin.BOT + "/b", false);
        assertTrue(run(plugin, FakePlugin.BOT, "c", "open", "{\"url\":\"https://shop.example/c\"}").get("ok").getAsBoolean());
        assertEquals("a new task name asked too", 3, d.ui.asked.get());
    }

    @Test
    public void theCapEvictsTheOldestEvictablePageOwnBotFirstElseBusy() throws Exception {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        d.session.setMaxLivePages(2);
        d.session.debugEvictableAfterMs(300);
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        run(plugin, BOT2, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        Thread.sleep(500);
        // The bot's own cap is N − 1 = 1: its new task evicts its own A, never BOT2's B.
        JsonObject c = run(plugin, FakePlugin.BOT, "c", "open", "{\"url\":\"https://shop.example/c\"}");
        assertTrue(c.toString(), c.get("ok").getAsBoolean());
        assertFalse("A was evicted", d.screens.taskPages.get(FakePlugin.BOT + "/a").alive);
        assertTrue("B untouched", d.screens.taskPages.get(BOT2 + "/b").alive);
        assertEquals("no new consent for the bot's reopen", 2, d.ui.asked.get());
        JsonObject gone = run(plugin, FakePlugin.BOT, "a", "snapshot", null);
        assertEquals(gone.toString(), "no_browser", gone.get("error").getAsString());
        assertEquals("evicted", gone.get("task_closed").getAsString());
        assertEquals("https://shop.example/a", gone.get("last_url").getAsString());
        // Nothing evictable (a busy window): busy at once, counts only.
        d.session.debugEvictableAfterMs(60_000);
        JsonObject busy = run(plugin, BOT2, "d", "open", "{\"url\":\"https://shop.example/d\"}");
        assertEquals(busy.toString(), "busy", busy.get("error").getAsString());
        assertEquals(30, busy.get("retry_after_s").getAsInt());
        assertEquals(2, busy.get("tasks_running").getAsInt());
        assertFalse("busy names no other bot", busy.toString().contains("Agent Browser"));
        // A's reopen within the eviction grace keeps the permission (no new card).
        d.session.debugEvictableAfterMs(300);
        Thread.sleep(400);
        JsonObject again = run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        assertTrue(again.toString(), again.get("ok").getAsBoolean());
        assertEquals(2, d.ui.asked.get());
    }

    @Test
    public void aMemoryWarningEvictsEveryEvictablePageAndLowersTheCap() throws Exception {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        d.session.debugEvictableAfterMs(200);
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        run(plugin, BOT2, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        Thread.sleep(300);
        d.session.memoryWarning("test");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return d.session.debugState().get("livePages").getAsInt() == 0;
            }
        }, 3_000));
        assertEquals(AgentSession.MAX_LIVE_PAGES - 1, d.session.debugState().get("maxLivePages").getAsInt());
    }

    @Test
    public void consentIsOneCardPerBotWithWaitersAndACancelLeavesTheOthers() throws Exception {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        d.ui.answer = null; // the person answers later
        FakePlugin.Record a = send(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        FakePlugin.Record b = send(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://wiki.example/b\"}");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return d.session.debugState().get("consentVisible").getAsBoolean() && taskState(d, FakePlugin.BOT + "/b") != null
                        && taskState(d, FakePlugin.BOT + "/b").get("waitingConsent").getAsBoolean();
            }
        }, 4_000));
        assertEquals("one card for both tasks", 1, d.ui.asked.get());
        plugin.cancel(a.id);
        Thread.sleep(500);
        assertTrue("the card stays for B", d.session.debugState().get("consentVisible").getAsBoolean());
        assertEquals("cancelled", result(a, 4_000).get("error").getAsString());
        assertTrue(d.session.answerConsent(AgentHost.ConsentAnswer.ALLOW));
        JsonObject rb = result(b, 4_000);
        assertTrue(rb.toString(), rb.get("ok").getAsBoolean());
        assertEquals(1, d.ui.asked.get());
    }

    @Test
    public void codeCardsComeOneAtATime() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        run(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        d.ui.evalAnswer = null;
        FakePlugin.Record ea = send(plugin, FakePlugin.BOT, "a", "eval", "{\"code\":\"return 1\",\"purpose\":\"a\"}");
        FakePlugin.Record eb = send(plugin, FakePlugin.BOT, "b", "eval", "{\"code\":\"return 2\",\"purpose\":\"b\"}");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return d.ui.evalAsked.get() == 1 && d.session.debugState().get("evalWaiting").getAsInt() == 1;
            }
        }, 4_000));
        assertTrue(d.session.answerEval(AgentHost.EvalAnswer.ONCE));
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return d.ui.evalAsked.get() == 2;
            }
        }, 4_000));
        assertTrue(d.session.answerEval(AgentHost.EvalAnswer.DENY));
        JsonObject ra = result(ea, 4_000);
        JsonObject rb = result(eb, 4_000);
        assertNotEquals("each answered separately", ra.has("ok") && ra.get("ok").getAsBoolean(), rb.has("ok") && rb.get("ok").getAsBoolean());
    }

    @Test
    public void aHandOverHoldsOnlyItsTaskAndDoneEndsOnlyItsWait() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        run(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        FakePlugin.Record ha = send(plugin, FakePlugin.BOT, "a", "hand_over", "{\"reason\":\"sign in A\"}");
        result(ha, 6_000);
        FakePlugin.Record hb = send(plugin, FakePlugin.BOT, "b", "hand_over", "{\"reason\":\"sign in B\"}");
        result(hb, 6_000);
        JsonObject refused = run(plugin, FakePlugin.BOT, "a", "snapshot", null);
        assertEquals("person_in_control", refused.get("error").getAsString());
        assertEquals("a", refused.get("task").getAsString());
        assertTrue(taskState(d, FakePlugin.BOT + "/a").get("attention").getAsBoolean());
        assertTrue(taskState(d, FakePlugin.BOT + "/b").get("attention").getAsBoolean());
        assertEquals("the front task is the older request", FakePlugin.BOT + "/a", d.session.debugState().get("frontTask").getAsString());
        assertTrue(d.session.finishHandOver(FakePlugin.BOT + "/a"));
        Thread.sleep(600);
        assertEquals("done", plugin.handoverEnds.get(ha.id));
        assertFalse("B's hand-over is still on", plugin.handoverEnds.containsKey(hb.id));
        assertTrue(taskState(d, FakePlugin.BOT + "/b").get("attention").getAsBoolean());
        JsonObject again = run(plugin, FakePlugin.BOT, "a", "snapshot", null);
        assertTrue(again.toString(), again.get("ok").getAsBoolean());
        d.session.stopTask(FakePlugin.BOT + "/b", false);
        Thread.sleep(600);
        assertEquals("stopped", plugin.handoverEnds.get(hb.id));
    }

    @Test
    public void takeOverRefusesOnlyItsTask() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        run(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        assertTrue(d.session.takeOver(FakePlugin.BOT + "/a"));
        assertEquals("person_in_control", run(plugin, FakePlugin.BOT, "a", "click", "{\"index\":0}").get("error").getAsString());
        assertTrue(run(plugin, FakePlugin.BOT, "b", "click", "{\"index\":0}").get("ok").getAsBoolean());
        assertTrue(d.session.giveBackPage(FakePlugin.BOT + "/a"));
        assertTrue(run(plugin, FakePlugin.BOT, "a", "click", "{\"index\":0}").get("ok").getAsBoolean());
    }

    @Test
    public void statusListsOnlyTheBotsTasksAndCloseAllEndsThem() throws Exception {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        run(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        run(plugin, BOT2, "x", "open", "{\"url\":\"https://shop.example/x\"}");
        JsonObject st = run(plugin, FakePlugin.BOT, "a", "status", null);
        assertEquals(st.toString(), 2, st.getAsJsonArray("tasks").size());
        assertFalse("no other bot's task", st.toString().contains("\"x\""));
        assertFalse("never watched", st.toString().contains("watched"));
        // close of one task: channel_pages counts the bot's pages left in the channel.
        JsonObject cb = run(plugin, FakePlugin.BOT, "b", "close", null);
        assertEquals(cb.toString(), 1, cb.get("channel_pages").getAsInt());
        // close {all}: a queued command of another task answers no_browser closed.
        FakePlugin.Record wait = send(plugin, FakePlugin.BOT, "a", "wait", "{\"seconds\":5}");
        Thread.sleep(300);
        JsonObject all = run(plugin, FakePlugin.BOT, "c", "close", "{\"all\":true}");
        assertTrue(all.toString(), all.get("ok").getAsBoolean());
        JsonObject w = result(wait, 4_000);
        assertEquals(w.toString(), "no_browser", w.get("error").getAsString());
        assertEquals("closed", w.get("task_closed").getAsString());
        assertTrue("the other bot's page stays", d.screens.taskPages.get(BOT2 + "/x").alive);
    }

    @Test
    public void keepAwakeCountsATokenPerWorkingTask() throws Exception {
        FakePlugin plugin = new FakePlugin();
        KeepAwake awake = new KeepAwake(Clock.SYSTEM, null, null, null);
        Fakes.Device d = device(plugin, awake);
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        run(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        assertEquals(2, awake.holdCount(0));
        assertEquals(2, awake.holds().lines.size());
        assertEquals("2 agent tasks are browsing", awake.holds().title);
        d.session.stopTask(FakePlugin.BOT + "/a", false);
        Thread.sleep(300);
        assertEquals("still held by B", 1, awake.holdCount(0));
        assertEquals(KeepAwake.State.WORKING, awake.state(0));
    }

    @Test
    public void offscreenOffRunsEveryTaskOnTheOneBrowserInTurnsWithoutTheFeature() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = new Fakes.Device("task-off", plugin);
        devices.add(d);
        d.openPage();
        JsonObject a = run(plugin, FakePlugin.BOT, "a", "snapshot", null);
        assertTrue(a.toString(), a.get("ok").getAsBoolean());
        assertFalse("offscreen off: the task is ignored", a.has("task"));
        assertFalse(plugin.ackBodies.toString(), plugin.ackBodies.get(0).contains("tasks"));
    }

    @Test
    public void anEvictablePageIsThrottledAndResumedForItsNextCommand() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        d.session.debugEvictableAfterMs(300);
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        assertTrue("throttled once evictable", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return d.screens.throttles.contains(FakePlugin.BOT + "/a on");
            }
        }, 4_000));
        assertTrue(run(plugin, FakePlugin.BOT, "a", "snapshot", null).get("ok").getAsBoolean());
        assertTrue("resumed before the command", d.screens.throttles.contains(FakePlugin.BOT + "/a off"));
    }

    @Test
    public void aPersonHeldPageNobodyWatchesEndsAsClosed() throws Exception {
        FakePlugin plugin = new FakePlugin();
        AgentSession.Timing timing = Fakes.fastTiming();
        timing.personHeldUnwatchedMs = 600;
        // The idle check runs every agentIdleCloseMs / 4 (here 1 s; the idle close itself never applies to a held page).
        timing.agentIdleCloseMs = 4_000;
        Fakes.Device d = new Fakes.Device("task-held", plugin, new KeyValueStore.Memory(), new KeyValueStore.Memory(), timing, null);
        d.session.setOffscreen(true);
        devices.add(d);
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        final FakePlugin.Record h = send(plugin, FakePlugin.BOT, "a", "hand_over", "{\"reason\":\"sign in\"}");
        result(h, 6_000);
        final FakePlugin p = plugin;
        assertTrue("the hand-over ended browser_closed", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "browser_closed".equals(p.handoverEnds.get(h.id));
            }
        }, 8_000));
        assertFalse(d.screens.taskPages.get(FakePlugin.BOT + "/a").alive);
    }

    @Test
    public void aWaitersDeadlineDoesNotDenyTheOtherWaiters() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        d.ui.answer = null;
        ids++;
        FakePlugin.Record shortOne = plugin.sendTask(String.format("%08d-task-4ccc-8ddd-%012d", ids, ids), FakePlugin.BOT, "a", null, "open",
                Fakes.args("{\"url\":\"https://shop.example/a\"}"), 2_500);
        FakePlugin.Record longOne = send(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        Thread.sleep(4_000);
        assertTrue("the card stays for the waiter whose deadline is later", d.session.debugState().get("consentVisible").getAsBoolean());
        assertTrue(d.session.answerConsent(AgentHost.ConsentAnswer.ALLOW));
        JsonObject b = result(longOne, 4_000);
        assertTrue(b.toString(), b.get("ok").getAsBoolean());
        assertEquals("one card for both", 1, d.ui.asked.get());
    }

    @Test
    public void taskTitlesAreCleanedAndBadTaskIdsAreTheDefaultTask() {
        assertEquals("flights to Rome", org.relaychat.agent.wire.AgentCommand.cleanTitle("  flights\n\tto \u202eRome "));
        assertEquals(40, org.relaychat.agent.wire.AgentCommand.cleanTitle("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa").length());
        assertEquals("", org.relaychat.agent.wire.AgentCommand.validTask("bad task"));
        assertEquals("s.0123:ab_c-d", org.relaychat.agent.wire.AgentCommand.validTask("s.0123:ab_c-d"));
    }

    @Test
    public void aSiteShowsItsPortWhenNotTheDefault() {
        assertEquals("127.0.0.1:8931", org.relaychat.agent.session.Executor.siteLabel("http://127.0.0.1:8931/nonce-a.html"));
        assertEquals("example.com", org.relaychat.agent.session.Executor.siteLabel("https://example.com/a"));
        assertEquals("example.com", org.relaychat.agent.session.Executor.siteLabel("https://example.com:443/a"));
        assertEquals("example.com:8443", org.relaychat.agent.session.Executor.siteLabel("https://example.com:8443/"));
        assertEquals("example.com", org.relaychat.agent.session.Executor.siteLabel("http://example.com:80/"));
        assertNull(org.relaychat.agent.session.Executor.siteLabel("about:blank"));
    }

    /** Independent review 2: a bot the person has not allowed never evicts another task's page before its Allow. */
    @Test
    public void aDeniedOpenEvictsNothingAndAnAllowedOneEvictsWhenItsPageIsMade() throws Exception {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        d.session.setMaxLivePages(2);
        d.session.debugEvictableAfterMs(300);
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        run(plugin, BOT2, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        Thread.sleep(500);
        String bot3 = "bot3bot3bot3bot3bot3bot3bo";
        d.ui.answer = AgentHost.ConsentAnswer.DENY;
        JsonObject denied = run(plugin, bot3, "c", "open", "{\"url\":\"https://shop.example/c\"}");
        assertEquals(denied.toString(), "denied", denied.get("error").getAsString());
        assertTrue("A untouched by a denied open", d.screens.taskPages.get(FakePlugin.BOT + "/a").alive);
        assertTrue("B untouched by a denied open", d.screens.taskPages.get(BOT2 + "/b").alive);
        assertEquals(0, d.session.debugState().get("evictions").getAsInt());
        d.ui.answer = AgentHost.ConsentAnswer.ALLOW;
        JsonObject allowed = run(plugin, bot3, "c", "open", "{\"url\":\"https://shop.example/c\"}");
        assertTrue(allowed.toString(), allowed.get("ok").getAsBoolean());
        assertEquals("one page made room after the Allow", 1, d.session.debugState().get("evictions").getAsInt());
    }

    /** Independent review 4: the shared renderer's death tells each task once (page_crashed), then no_browser. */
    @Test
    public void aRendererDeathTellsEachTaskPageCrashedThenNoBrowser() throws Exception {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        run(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        d.session.rendererGone("test");
        Thread.sleep(200);
        for (String t : new String[]{"a", "b"}) {
            Fakes.Page p = d.screens.taskPages.get(FakePlugin.BOT + "/" + t);
            p.alive = false;
            p.runtime.gone = true;
        }
        for (String t : new String[]{"a", "b"}) {
            JsonObject first = run(plugin, FakePlugin.BOT, t, "snapshot", null);
            assertEquals(first.toString() + d.session.debugState().get("events"), "page_crashed", first.get("error").getAsString());
            assertEquals("crashed", first.get("task_closed").getAsString());
            assertEquals("https://shop.example/" + t, first.get("last_url").getAsString());
            JsonObject next = run(plugin, FakePlugin.BOT, t, "snapshot", null);
            assertEquals(next.toString(), "no_browser", next.get("error").getAsString());
            assertEquals("crashed", next.get("task_closed").getAsString());
        }
    }

    /** Independent review 5: a per-task Stop of an always-allowed bot survives a process death. */
    @Test
    public void aPerTaskStopStillAsksAfterARelaunch() throws Exception {
        FakePlugin plugin = new FakePlugin();
        KeyValueStore accountKv = new KeyValueStore.Memory();
        KeyValueStore appKv = new KeyValueStore.Memory();
        Fakes.Device d = new Fakes.Device("stop-relaunch", plugin, accountKv, appKv, Fakes.fastTiming(), null);
        d.session.setOffscreen(true);
        devices.add(d);
        d.ui.answer = AgentHost.ConsentAnswer.ALWAYS;
        run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        run(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        assertEquals(1, d.ui.asked.get());
        d.session.stopTask(FakePlugin.BOT + "/a", false);
        Thread.sleep(300);
        d.session.stop();
        devices.remove(d);
        // The process dies with B still live; a relaunch: the bot's next page still asks.
        Fakes.Device again = new Fakes.Device("stop-relaunch-2", plugin, accountKv, appKv, Fakes.fastTiming(), null);
        again.session.setOffscreen(true);
        devices.add(again);
        JsonObject c = run(plugin, FakePlugin.BOT, "c", "open", "{\"url\":\"https://shop.example/c\"}");
        assertTrue(c.toString(), c.get("ok").getAsBoolean());
        assertEquals("the stopped bot asked again after the relaunch", 1, again.ui.asked.get());
    }

    /**
     * Review A and p9: a bot alone may use all N pages; another bot then gets the lone bot's least recently used page
     * beyond N − 1 (no idle rule) unless none qualifies (all the person's: busy device_full); with another bot live, a
     * bot's cap is N − 1 (busy bot_limit).
     */
    @Test
    public void aBotAloneUsesAllPagesAndBusySaysWhy() throws Exception {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        d.session.setMaxLivePages(2);
        d.session.debugEvictableAfterMs(60_000);
        assertTrue(run(plugin, FakePlugin.BOT, "a", "open", "{\"url\":\"https://shop.example/a\"}").get("ok").getAsBoolean());
        JsonObject b = run(plugin, FakePlugin.BOT, "b", "open", "{\"url\":\"https://shop.example/b\"}");
        assertTrue("alone, the bot takes both pages: " + b, b.get("ok").getAsBoolean());
        // Both pages the person's: nothing qualifies.
        assertTrue(d.session.takeOver(FakePlugin.BOT + "/a"));
        assertTrue(d.session.takeOver(FakePlugin.BOT + "/b"));
        JsonObject full = run(plugin, BOT2, "x", "open", "{\"url\":\"https://shop.example/x\"}");
        assertEquals(full.toString(), "busy", full.get("error").getAsString());
        assertEquals("device_full", full.get("reason").getAsString());
        d.session.giveBackPage(FakePlugin.BOT + "/a");
        d.session.giveBackPage(FakePlugin.BOT + "/b");
        Thread.sleep(200);
        // Given back: the lone bot's page beyond N − 1 goes at once (not idle for 60 s).
        JsonObject x = run(plugin, BOT2, "x", "open", "{\"url\":\"https://shop.example/x\"}");
        assertTrue(x.toString(), x.get("ok").getAsBoolean());
        assertEquals(1, d.session.debugState().get("evictions").getAsInt());
        // Now another bot is live: BOT's cap is N − 1 = 1 (it holds 1), nothing of its own evictable -> bot_limit.
        JsonObject c = run(plugin, FakePlugin.BOT, "c", "open", "{\"url\":\"https://shop.example/c\"}");
        assertEquals(c.toString(), "busy", c.get("error").getAsString());
        assertEquals("bot_limit", c.get("reason").getAsString());
    }

    /** Review p9: a lone bot whose N pages all work: another bot's open waits for the least recently used one's command. */
    @Test
    public void aLoneBotsBusyPagesGiveOneToAnotherBotAfterTheCommand() throws Exception {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        d.session.debugEvictableAfterMs(60_000);
        int n = AgentSession.MAX_LIVE_PAGES;
        for (int i = 0; i < n; i++) {
            assertTrue(run(plugin, FakePlugin.BOT, "p" + i, "open", "{\"url\":\"https://shop.example/p" + i + "\"}").get("ok").getAsBoolean());
        }
        List<FakePlugin.Record> waits = new ArrayList<FakePlugin.Record>();
        for (int i = 0; i < n; i++) waits.add(send(plugin, FakePlugin.BOT, "p" + i, "wait", "{\"seconds\":2}"));
        Thread.sleep(300);
        long started = System.currentTimeMillis();
        JsonObject x = run(plugin, BOT2, "x", "open", "{\"url\":\"https://shop.example/x\"}");
        long took = System.currentTimeMillis() - started;
        assertTrue(x.toString(), x.get("ok").getAsBoolean());
        assertTrue("waited for the command (" + took + " ms)", took >= 1_000 && took < 5_000);
        for (FakePlugin.Record w : waits) assertTrue("each wait finished: " + w.resultJson(), result(w, 6_000).get("ok").getAsBoolean());
        assertEquals("the lone bot keeps N − 1, the other bot has one", n, d.session.debugState().get("livePages").getAsInt());
        int gone = 0;
        for (int i = 0; i < n; i++) {
            JsonObject r = run(plugin, FakePlugin.BOT, "p" + i, "snapshot", null);
            if (!r.get("ok").getAsBoolean()) {
                gone++;
                assertEquals(r.toString(), "no_browser", r.get("error").getAsString());
                assertEquals("evicted", r.get("task_closed").getAsString());
                assertEquals("https://shop.example/p" + i, r.get("last_url").getAsString());
            }
        }
        assertEquals("one page of the lone bot made room", 1, gone);
    }

    /** Review p9: the over-cap page's command still runs after 5 s: it is evicted anyway and the other bot's open goes on. */
    @Test
    public void anOverCapPageStillBusyAfterFiveSecondsIsEvictedAnyway() throws Exception {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        d.session.debugEvictableAfterMs(60_000);
        int n = AgentSession.MAX_LIVE_PAGES;
        for (int i = 0; i < n; i++) {
            assertTrue(run(plugin, FakePlugin.BOT, "q" + i, "open", "{\"url\":\"https://shop.example/q" + i + "\"}").get("ok").getAsBoolean());
        }
        for (int i = 0; i < n; i++) send(plugin, FakePlugin.BOT, "q" + i, "wait", "{\"seconds\":12}");
        Thread.sleep(300);
        long started = System.currentTimeMillis();
        FakePlugin.Record x = send(plugin, BOT2, "x", "open", "{\"url\":\"https://shop.example/x\"}");
        JsonObject r = result(x, 12_000);
        long took = System.currentTimeMillis() - started;
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertTrue("about 5 s (" + took + " ms)", took >= 4_500 && took < 9_000);
        assertEquals(1, d.session.debugState().get("evictions").getAsInt());
    }

    /** Review D: a Stop while a command waits for the shared page lock stops it there; it never acts afterwards. */
    @Test
    public void aStopWhileWaitingForThePageLockStopsTheCommand() throws Exception {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = new Fakes.Device("task-lock", plugin);
        devices.add(d);
        d.openPage();
        assertTrue(run(plugin, FakePlugin.BOT, null, "snapshot", null).get("ok").getAsBoolean());
        assertTrue(run(plugin, BOT2, null, "snapshot", null).get("ok").getAsBoolean());
        FakePlugin.Record wait = send(plugin, FakePlugin.BOT, null, "wait", "{\"seconds\":2}");
        Thread.sleep(300);
        int before = d.screens.page.runtime.calls.size();
        FakePlugin.Record waiting = send(plugin, BOT2, null, "scroll", "{\"direction\":\"down\"}");
        Thread.sleep(300);
        d.session.stopTask(BOT2 + "/", false);
        JsonObject r = result(waiting, 6_000);
        assertEquals(r.toString(), "stopped", r.get("error").getAsString());
        result(wait, 6_000);
        Thread.sleep(200);
        for (String call : new ArrayList<String>(d.screens.page.runtime.calls.subList(before, d.screens.page.runtime.calls.size()))) {
            assertFalse("the stopped command never scrolled: " + call, call.startsWith("scroll"));
        }
    }

    /** Review p9 race: a third task opens while another bot waits for an over-cap page: never more than N live pages. */
    @Test
    public void aThirdTaskDuringTheOverCapWaitNeverMakesNPlusOnePages() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        d.session.debugEvictableAfterMs(60_000);
        final int n = AgentSession.MAX_LIVE_PAGES;
        for (int i = 0; i < n; i++) {
            assertTrue(run(plugin, FakePlugin.BOT, "p" + i, "open", "{\"url\":\"https://shop.example/p" + i + "\"}").get("ok").getAsBoolean());
        }
        for (int i = 0; i < n; i++) send(plugin, FakePlugin.BOT, "p" + i, "wait", "{\"seconds\":2}");
        Thread.sleep(300);
        final int[] most = {0};
        final boolean[] watching = {true};
        Thread watcher = new Thread(new Runnable() {
            @Override
            public void run() {
                while (watching[0]) {
                    most[0] = Math.max(most[0], d.session.debugState().get("livePages").getAsInt());
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        });
        watcher.start();
        String bot3 = "bot3bot3bot3bot3bot3bot3bo";
        FakePlugin.Record x = send(plugin, BOT2, "x", "open", "{\"url\":\"https://shop.example/x\"}");
        Thread.sleep(300);
        // During BOT2's wait, a third task (another bot) opens too.
        FakePlugin.Record z = send(plugin, bot3, "z", "open", "{\"url\":\"https://shop.example/z\"}");
        JsonObject rx = result(x, 12_000);
        JsonObject rz = result(z, 12_000);
        Thread.sleep(300);
        watching[0] = false;
        watcher.join();
        assertTrue("never more than N live pages (" + most[0] + ")", most[0] <= n);
        int ok = (rx.get("ok").getAsBoolean() ? 1 : 0) + (rz.get("ok").getAsBoolean() ? 1 : 0);
        assertEquals("one of the two got the page beyond N − 1: " + rx + " " + rz, 1, ok);
        JsonObject refused = rx.get("ok").getAsBoolean() ? rz : rx;
        assertEquals(refused.toString(), "busy", refused.get("error").getAsString());
        assertEquals("device_full", refused.get("reason").getAsString());
        assertEquals(n - 1, d.session.debugState().get("livePages").getAsInt() - 1);
    }
}
