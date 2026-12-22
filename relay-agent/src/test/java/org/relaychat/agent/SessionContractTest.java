package org.relaychat.agent;

import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.observe.PageSnapshot;
import org.relaychat.agent.store.KeyValueStore;
import org.relaychat.agent.wire.AgentCommand;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The device side of contract v2 against a fake plugin, modelled on the plugin's {@code v2_test.go}: claims (two
 * devices, a late ack, ack retries), results (retries with the same bytes, idempotent 204, a refused result, the
 * deadline passing during delivery), cancel (before the claim, queued, running, late), duplicate and replayed ids,
 * the relaunch report, v1, background claims and the person having the page.
 */
public class SessionContractTest {
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();
    private int ids;

    private Fakes.Device device(String name, FakePlugin plugin) {
        Fakes.Device d = new Fakes.Device(name, plugin);
        devices.add(d);
        return d;
    }

    private String id() {
        ids++;
        return String.format("%08d-aaaa-4bbb-8ccc-%012d", ids, ids);
    }

    @After
    public void tearDown() {
        for (Fakes.Device d : devices) d.session.stop();
    }

    private static boolean done(final FakePlugin.Record r) {
        return Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, 6_000);
    }

    @Test
    public void aFastRedirectOnFirstOpenIsNotLoadedAgain() {
        for (boolean offscreen : new boolean[]{true, false}) {
            for (String action : new String[]{"open", "navigate"}) {
                FakePlugin plugin = new FakePlugin();
                Fakes.Device d = device("redirect-" + id(), plugin);
                d.session.setOffscreen(offscreen);
                d.screens.redirectOnOpen = "https://shop.example/accepted";
                FakePlugin.Record r = plugin.send(id(), action, Fakes.args("{\"url\":\"https://shop.example/once\"}"), 5000);
                assertTrue(done(r));
                assertTrue(r.resultJson().get("ok").getAsBoolean());
                Fakes.Page p = offscreen ? d.screens.agent : d.screens.page;
                assertEquals("https://shop.example/accepted", p.runtime.url);
                // Only this command was already navigated. A later navigation still runs.
                r = plugin.send(id(), "navigate", Fakes.args("{\"url\":\"https://shop.example/other\"}"), 5000);
                assertTrue(done(r));
                assertTrue(r.resultJson().get("ok").getAsBoolean());
                assertEquals("https://shop.example/other", p.runtime.url);
            }
        }
    }

    @Test
    public void roundTrip() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        FakePlugin.Record r = plugin.send(id(), "snapshot", null, 5_000);
        assertTrue(done(r));
        JsonObject res = r.resultJson();
        assertTrue(res.get("ok").getAsBoolean());
        assertEquals("claimed by this device", a.session.deviceId(), r.claimedBy);
        assertTrue(res.get("observation").getAsString().startsWith("URL: https://shop.example/\nTITLE: Shop\nSCROLL: the whole page is visible\nELEMENTS (1):\n[0]<button>Buy</button>"));
        assertEquals("asked once", 1, a.ui.asked.get());
        assertTrue(a.session.deviceId().startsWith("android-"));
    }

    /**
     * PR #1 (docs/relay-browser-speed.md): a read walks the page once (no look before it, which has no receipt to give);
     * an action still looks before it for its receipt. Reads ask for no reuse of an earlier walk.
     */
    @Test
    public void aReadWalksThePageOnceAndAnActionTwice() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device device = device("a", plugin);
        device.openPage();
        Fakes.Runtime runtime = device.screens.page.runtime;

        assertTrue(done(plugin.send(id(), "snapshot", null, 5_000)));
        runtime.snapshotCalls.clear();
        assertTrue(done(plugin.send(id(), "snapshot", null, 5_000)));
        assertEquals(1, runtime.snapshotCalls.size());
        assertTrue(runtime.snapshotCalls.get(0).get("forAgent").getAsBoolean());

        JsonObject full = new JsonObject();
        full.addProperty("full", true);
        runtime.snapshotCalls.clear();
        assertTrue(done(plugin.send(id(), "snapshot", full, 5_000)));
        assertEquals(1, runtime.snapshotCalls.size());
        assertFalse(runtime.snapshotCalls.get(0).get("viewportOnly").getAsBoolean());

        for (String read : Arrays.asList("status", "screenshot", "extract")) {
            runtime.snapshotCalls.clear();
            FakePlugin.Record r = plugin.send(id(), read, null, 5_000);
            assertTrue(read, done(r));
            int own = 0;
            for (JsonObject o : runtime.snapshotCalls) if (!o.get("forAgent").getAsBoolean() && o.get("viewportOnly").getAsBoolean()) own++;
            assertEquals(read + ": no look before it", 0, own);
        }

        JsonObject click = new JsonObject();
        click.addProperty("index", 0);
        runtime.snapshotCalls.clear();
        FakePlugin.Record result = plugin.send(id(), "click", click, 5_000);
        assertTrue(done(result));
        assertTrue(result.resultJson().get("ok").getAsBoolean());
        assertEquals("the look before and the agent's observation", 2, runtime.snapshotCalls.size());
        assertFalse(runtime.snapshotCalls.get(0).get("forAgent").getAsBoolean());
        assertTrue(runtime.snapshotCalls.get(1).get("forAgent").getAsBoolean());
    }

    /**
     * docs/relay-browser-speed.md: an action on a page that has not moved since the agent's last observation (same page
     * mark) takes that observation as its look before, instead of walking the page again; a page that moved is walked.
     */
    @Test
    public void anUnchangedPageIsNotWalkedAgainBeforeAnAction() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device device = device("a", plugin);
        device.openPage();
        Fakes.Runtime runtime = device.screens.page.runtime;
        runtime.mark = "doc|1|0|0|390|844|100|https://shop.example/";
        assertTrue(done(plugin.send(id(), "snapshot", null, 5_000)));

        JsonObject click = new JsonObject();
        click.addProperty("index", 0);
        runtime.snapshotCalls.clear();
        assertTrue(done(plugin.send(id(), "click", click, 5_000)));
        assertEquals("only the agent's observation after the tap", 1, runtime.snapshotCalls.size());
        assertTrue(runtime.snapshotCalls.get(0).get("forAgent").getAsBoolean());

        // The page changed by itself since: the next action looks first.
        runtime.mark = "doc|2|0|0|390|844|100|https://shop.example/";
        runtime.snapshotCalls.clear();
        assertTrue(done(plugin.send(id(), "click", click, 5_000)));
        assertEquals(2, runtime.snapshotCalls.size());
        assertFalse(runtime.snapshotCalls.get(0).get("forAgent").getAsBoolean());
    }

    /** Structured mode returns observation_data and a cart control's context, and asks the page to prepare the tap. */
    @Test
    public void structuredSnapshotAndClickCarryObservationData() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        Fakes.Runtime runtime = a.screens.page.runtime;
        runtime.mark = "doc|1|0|0|390|844|100|https://shop.example/";
        JsonObject args = new JsonObject();
        args.addProperty("structured", true);
        FakePlugin.Record snapshot = plugin.send(id(), "snapshot", args, 5_000);
        assertTrue(done(snapshot));
        JsonObject data = snapshot.resultJson().getAsJsonObject("observation_data");
        assertEquals("Welcome", data.get("visible_text").getAsString());
        JsonObject button = data.getAsJsonArray("elements").get(0).getAsJsonObject();
        assertEquals("Oat milk", button.getAsJsonObject("context").get("title").getAsString());
        assertEquals(Arrays.asList("snapshot"), runtime.calls);
        assertTrue(runtime.snapshotOptions.get("structured").getAsBoolean());
        assertTrue(runtime.snapshotOptions.get("forAgent").getAsBoolean());
        assertFalse(runtime.snapshotOptions.has("reuse"));

        // The page has not moved since that observation: no look before the structured tap; the tap is prepared by
        // the page (its context is checked) and clicked with the structured flag; its result is structured too.
        runtime.calls.clear();
        args.addProperty("index", 0);
        FakePlugin.Record click = plugin.send(id(), "click", args, 5_000);
        assertTrue(done(click));
        assertTrue(click.resultJson().get("ok").getAsBoolean());
        assertEquals(Arrays.asList("pageMark", "prepareTap", "click", "settleLeft", "snapshot"), runtime.calls);
        assertTrue(runtime.snapshotOptions.get("structured").getAsBoolean());
        assertNotNull(click.resultJson().getAsJsonObject("observation_data"));

        // A page that moved since the last observation is looked at before the structured tap.
        runtime.mark = "doc|2|0|0|390|844|100|https://shop.example/";
        runtime.calls.clear();
        assertTrue(done(plugin.send(id(), "click", args, 5_000)));
        assertEquals(Arrays.asList("pageMark", "snapshot", "prepareTap", "click", "settleLeft", "snapshot"), runtime.calls);
    }

    @Test
    public void structuredPageKeepsOnlyProductContextAndDropsSecretValues() {
        PageSnapshot snapshot = PageSnapshot.fromJson(Fakes.args("{\"elements\":["
                + "{\"index\":0,\"ref\":\"first\",\"kind\":\"input\",\"inputType\":\"password\",\"value\":\"test-secret\","
                + "\"context\":{\"title\":\"Hidden\",\"text\":\"not for output\"}},"
                + "{\"index\":1,\"ref\":\"second\",\"kind\":\"button\",\"text\":\"В корзину\",\"inView\":false,"
                + "\"context\":{\"title\":\"Чай\",\"text\":\"Чай 90 ₽\",\"unexpected\":\"omit me\"}}]}"));
        JsonObject page = snapshot.modelData(false, 1500, 60, null, null);
        JsonObject secret = page.getAsJsonArray("elements").get(0).getAsJsonObject();
        assertTrue(secret.get("secret").getAsBoolean());
        assertTrue(secret.get("filled").getAsBoolean());
        assertFalse(secret.has("value") || secret.has("context"));
        JsonObject button = page.getAsJsonArray("elements").get(1).getAsJsonObject();
        assertEquals(Fakes.args("{\"title\":\"Чай\",\"text\":\"Чай 90 ₽\"}"), button.get("context"));
        assertTrue(button.get("offscreen").getAsBoolean());
    }

    @Test
    public void cancellationWhilePreparingAStructuredClickPreventsInput() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device device = device("a", plugin);
        device.openPage();
        Fakes.Runtime runtime = device.screens.page.runtime;
        JsonObject args = Fakes.args("{\"structured\":true,\"index\":0}");
        assertTrue(done(plugin.send(id(), "snapshot", args, 5_000)));
        String click = id();
        runtime.onPrepareTap = () -> plugin.cancel(click);
        FakePlugin.Record result = plugin.send(click, "click", args, 5_000);
        assertTrue(done(result));
        assertTrue(runtime.calls.contains("prepareTap"));
        assertFalse("a cancelled command clicked the page", runtime.calls.contains("click"));
        assertEquals(0, runtime.nativeTaps.get());
        assertEquals("cancelled", result.resultJson().get("error").getAsString());
    }

    /** One device claims; the other is refused (409 claimed_by_other_device), drops it and never runs it. */
    @Test
    public void twoDevicesOneRuns() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        Fakes.Device b = device("b", plugin);
        a.openPage();
        b.openPage();
        FakePlugin.Record r = plugin.send(id(), "snapshot", null, 5_000);
        assertTrue(done(r));
        sleep(300);
        String winner = r.claimedBy;
        Fakes.Device loser = winner.equals(a.session.deviceId()) ? b : a;
        Fakes.Device won = loser == a ? b : a;
        assertEquals(1, won.ui.asked.get());
        assertEquals("the loser never asked the person", 0, loser.ui.asked.get());
        assertFalse("the loser never touched its page", loser.screens.page.runtime.calls.contains("snapshot"));
        assertTrue(loser.session.debugState().get("events").toString().contains("409 claimed_by_other_device"));
        int results = 0;
        for (String req : r.requests) if (req.endsWith("v2/result")) results++;
        assertEquals("only the winner posted a result", 1, results);
    }

    /** No ack within the ack window: the device's late claim is refused (expired) and it never runs. */
    @Test
    public void lateAckIsDropped() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        a.transport.match = "/ack";
        a.transport.delayMs = 400;
        a.transport.failures.set(0);
        FakePlugin.Record r = plugin.send(id(), "snapshot", null, 5_000, 300, 2);
        sleep(1_200);
        assertEquals("expired", r.state);
        assertNull(r.result);
        assertEquals(0, a.ui.asked.get());
        assertTrue(a.session.debugState().get("events").toString().contains("409 expired"));
    }

    /** A claim that gets no answer is tried again within the ack window. */
    @Test
    public void ackRetriedWhileTheNetworkFails() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        a.transport.match = "/ack";
        a.transport.failures.set(2);
        FakePlugin.Record r = plugin.send(id(), "snapshot", null, 5_000);
        assertTrue(done(r));
        assertEquals(3, a.session.claimsSent());
        assertTrue(r.resultJson().get("ok").getAsBoolean());
    }

    /** Cancel before any device claimed it: the plugin cancels it and the device never runs it. */
    @Test
    public void cancelBeforeClaim() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        a.transport.match = "/ack";
        a.transport.delayMs = 300;
        String cid = id();
        FakePlugin.Record r = plugin.send(cid, "snapshot", null, 5_000);
        assertEquals("cancelled_before_run", plugin.cancel(cid));
        sleep(800);
        assertEquals("cancelled", r.state);
        assertNull(r.result);
        assertEquals(0, a.ui.asked.get());
    }

    /** A queued command is answered cancelled at once; a running wait stops early and answers cancelled. */
    @Test
    public void cancelQueuedAndRunning() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        String first = id();
        String second = id();
        FakePlugin.Record running = plugin.send(first, "wait", Fakes.args("{\"seconds\":5}"), 10_000);
        sleep(400);
        FakePlugin.Record queued = plugin.send(second, "snapshot", null, 10_000);
        sleep(400);
        long started = System.currentTimeMillis();
        assertEquals("cancel_requested_running", plugin.cancel(second));
        assertTrue(done(queued));
        assertTrue("the queued one answered before the wait ended", System.currentTimeMillis() - started < 2_000);
        assertEquals("cancelled", queued.resultJson().get("error").getAsString());
        assertTrue(queued.resultJson().get("outcome").getAsString().contains("before it ran"));
        assertEquals("cancel_requested_running", plugin.cancel(first));
        assertTrue(done(running));
        assertTrue("the wait ended early", System.currentTimeMillis() - started < 3_500);
        assertEquals("cancelled", running.resultJson().get("error").getAsString());
        assertTrue(running.resultJson().get("outcome").getAsString().contains("stopped early"));
    }

    /** A cancel that comes while an action that cannot stop runs: the result says it came late. */
    @Test
    public void cancelCameLate() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        Fakes.Page page = a.openPage();
        page.runtime.callDelayMs = 300;
        String cid = id();
        FakePlugin.Record r = plugin.send(cid, "snapshot", null, 10_000);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return page.runtime.calls.contains("snapshot");
            }
        }, 4_000));
        plugin.cancel(cid);
        assertTrue(done(r));
        JsonObject res = r.resultJson();
        assertTrue(res.get("ok").getAsBoolean());
        assertTrue(res.get("cancel_came_late").getAsBoolean());
        assertTrue(res.get("outcome").getAsString().endsWith("(The cancel came while it ran; it finished anyway.)"));
    }

    /** The claim learns of a cancel the bot sent before it: answered cancelled without running. */
    @Test
    public void cancelLearnedFromTheAck() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        String cid = id();
        a.transport.match = "/ack";
        a.transport.failures.set(1);
        FakePlugin.Record r = plugin.send(cid, "snapshot", null, 10_000);
        // The record is claimed by this device's id while its first ack was lost; the bot cancels in between.
        synchronized (plugin) {
            r.state = "claimed";
            r.claimedBy = a.session.deviceId();
            r.cancelRequested = true;
        }
        assertTrue(done(r));
        assertEquals("cancelled", r.resultJson().get("error").getAsString());
        assertEquals(0, a.ui.asked.get());
    }

    /** The same id again (a WebSocket replay): claimed and run once; still ignored by a new session on the same store. */
    @Test
    public void duplicateAndReplayedIds() {
        FakePlugin plugin = new FakePlugin();
        KeyValueStore kv = new KeyValueStore.Memory();
        KeyValueStore appKv = new KeyValueStore.Memory();
        Fakes.Device a = new Fakes.Device("a", plugin, kv, appKv);
        devices.add(a);
        a.openPage();
        String cid = id();
        FakePlugin.Record r = plugin.send(cid, "snapshot", null, 5_000);
        assertTrue(done(r));
        JsonObject replay = new JsonObject();
        replay.addProperty("id", cid);
        replay.addProperty("action", "snapshot");
        replay.addProperty("args", "{}");
        replay.addProperty("bot_user_id", FakePlugin.BOT);
        replay.addProperty("channel_id", FakePlugin.CHANNEL);
        replay.addProperty("deadline", System.currentTimeMillis() + 5_000);
        replay.addProperty("contract_version", 2);
        plugin.publish(AgentCommand.COMMAND_EVENT, replay);
        plugin.publish(AgentCommand.COMMAND_EVENT, replay);
        sleep(400);
        assertEquals("one claim only", 1, a.session.claimsSent());
        a.session.stop();
        devices.remove(a);
        plugin.devices.clear();
        Fakes.Device again = new Fakes.Device("a2", plugin, kv, appKv);
        devices.add(again);
        plugin.publish(AgentCommand.COMMAND_EVENT, replay);
        sleep(400);
        assertEquals("the relaunched session remembers the id", 0, again.session.claimsSent());
        assertEquals("same device id across sessions", a.session.deviceId(), again.session.deviceId());
    }

    /** A result whose post fails is posted again with the same bytes; the plugin's 204 for the same body ends it. */
    @Test
    public void resultRetriedWithTheSameBytes() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        a.transport.match = "/result";
        a.transport.status = 503;
        a.transport.failures.set(2);
        FakePlugin.Record r = plugin.send(id(), "snapshot", null, 5_000);
        assertTrue(done(r));
        sleep(200);
        assertEquals(3, a.transport.bodies.size());
        assertTrue(Arrays.equals(a.transport.bodies.get(0), a.transport.bodies.get(2)));
        assertTrue(Arrays.equals(a.transport.bodies.get(0), r.result));
        assertTrue(a.session.debugState().getAsJsonObject("pending").entrySet().isEmpty());
    }

    /** The deadline passes while the result cannot be posted: the device stops posting and forgets the command. */
    @Test
    public void deadlinePassesDuringDelivery() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        a.transport.match = "/result";
        a.transport.status = 0;
        a.transport.failures.set(1_000);
        FakePlugin.Record r = plugin.send(id(), "snapshot", null, 1_200);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return a.session.debugState().get("events").toString().contains("not delivered by the deadline");
            }
        }, 5_000));
        int posts = a.transport.bodies.size();
        assertTrue("posted several times: " + posts, posts >= 3);
        sleep(500);
        assertEquals("no post after the deadline", posts, a.transport.bodies.size());
        assertTrue(a.session.debugState().getAsJsonObject("pending").entrySet().isEmpty());
        assertNull(r.result);
    }

    /** A result the plugin refuses (409: another result, or not ours) is not posted again. */
    @Test
    public void refusedResultIsNotRetried() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        a.transport.match = "/result";
        a.transport.status = 409;
        a.transport.failures.set(1);
        plugin.send(id(), "snapshot", null, 5_000);
        sleep(1_500);
        assertEquals(1, a.transport.bodies.size());
        assertTrue(a.session.debugState().get("events").toString().contains(": 409"));
    }

    /** A relaunch answers each claimed command app_restarted with its phase, and ends hand-overs app_lost. */
    @Test
    public void relaunchReportsPhases() {
        FakePlugin plugin = new FakePlugin();
        KeyValueStore kv = new KeyValueStore.Memory();
        KeyValueStore appKv = new KeyValueStore.Memory();
        Fakes.Device a = new Fakes.Device("a", plugin, kv, appKv);
        a.openPage();
        a.ui.answer = null; // the person never answers
        String consentId = id();
        FakePlugin.Record consent = plugin.send(consentId, "snapshot", null, 20_000);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "consent".equals(phase(a, consentId));
            }
        }, 4_000));
        a.session.stop(); // the process dies
        plugin.devices.clear();
        Fakes.Device b = new Fakes.Device("b", plugin, kv, appKv);
        devices.add(b);
        assertTrue(done(consent));
        assertEquals("app_restarted", consent.resultJson().get("error").getAsString());
        assertEquals("consent", consent.resultJson().get("phase").getAsString());

        // executing: a long wait, then the process dies; a hand-over the person had ends app_lost.
        b.openPage();
        String handId = id();
        FakePlugin.Record hand = plugin.send(handId, "hand_over", Fakes.args("{\"reason\":\"sign in\"}"), 20_000);
        assertTrue(done(hand));
        assertEquals(handId, hand.resultJson().get("handover_id").getAsString());
        b.session.finishHandOver();
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "done".equals(plugin.handoverEnds.get(handId));
            }
        }, 3_000));
        String waitId = id();
        FakePlugin.Record waiting = plugin.send(waitId, "wait", Fakes.args("{\"seconds\":10}"), 20_000);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "executing".equals(phase(b, waitId));
            }
        }, 4_000));
        String handId2 = "handover-left-open-000000000001";
        kv.put("agent_person_waits", "[{\"id\":\"" + handId2 + "\",\"kind\":\"hand_over\",\"bot\":\"" + FakePlugin.BOT + "\",\"channel\":\"" + FakePlugin.CHANNEL + "\"}]");
        b.session.stop();
        plugin.devices.clear();
        Fakes.Device c = new Fakes.Device("c", plugin, kv, appKv);
        devices.add(c);
        assertTrue(done(waiting));
        assertEquals("executing", waiting.resultJson().get("phase").getAsString());
        assertTrue(waiting.resultJson().get("outcome").getAsString().contains("while this command was running"));
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "app_lost".equals(plugin.handoverEnds.get(handId2));
            }
        }, 3_000));
    }

    /** A plugin before 0.4.0 (contract_version 1): the v1 ack and result paths. */
    @Test
    public void v1Path() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        FakePlugin.Record r = plugin.send(id(), "snapshot", null, 5_000, 8_000, 1);
        assertTrue(done(r));
        assertEquals(1, r.clientVersion);
        assertTrue(r.requests.toString(), r.requests.contains("a v1/ack") || r.requests.toString().contains("v1/ack"));
        assertTrue(r.requests.toString().contains("v1/result"));
        assertEquals(0, a.session.claimsSent());
    }

    /** One at a time, in arrival order. */
    @Test
    public void oneAtATimeInOrder() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        FakePlugin.Record w = plugin.send(id(), "wait", Fakes.args("{\"seconds\":1}"), 10_000);
        sleep(150);
        FakePlugin.Record s = plugin.send(id(), "snapshot", null, 10_000);
        assertTrue(done(w));
        assertTrue(done(s));
        assertTrue(w.resultJson().get("outcome").getAsString().startsWith("waited 1s"));
        assertTrue("the snapshot ran after the wait", a.screens.page.runtime.calls.lastIndexOf("snapshot") > 0);
    }

    /** No browser: answered no_browser at once, without asking the person; status and close answer ok. */
    @Test
    public void noBrowserWithoutAPrompt() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        FakePlugin.Record snap = plugin.send(id(), "snapshot", null, 5_000);
        FakePlugin.Record status = plugin.send(id(), "status", null, 5_000);
        assertTrue(done(snap));
        assertTrue(done(status));
        assertEquals("no_browser", snap.resultJson().get("error").getAsString());
        assertEquals("no browser is open", status.resultJson().get("outcome").getAsString());
        assertEquals(0, a.ui.asked.get());
    }

    /** open asks once, opens a browser, and the bot stays allowed while that browser is open. */
    @Test
    public void consentOnceWhileTheBrowserIsOpen() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        FakePlugin.Record open = plugin.send(id(), "open", Fakes.args("{\"url\":\"https://shop.example/\"}"), 5_000);
        assertTrue(done(open));
        assertTrue(open.resultJson().toString(), open.resultJson().get("ok").getAsBoolean());
        assertEquals(1, a.screens.opened.get());
        FakePlugin.Record snap = plugin.send(id(), "snapshot", null, 5_000);
        assertTrue(done(snap));
        assertEquals(1, a.ui.asked.get());
        FakePlugin.Record close = plugin.send(id(), "close", null, 5_000);
        assertTrue(done(close));
        assertEquals(1, a.screens.page.closed);
        FakePlugin.Record again = plugin.send(id(), "open", Fakes.args("{\"url\":\"https://shop.example/\"}"), 5_000);
        assertTrue(done(again));
        assertEquals("asked again after close", 2, a.ui.asked.get());
    }

    @Test
    public void deniedAnswersDenied() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.ui.answer = AgentHost.ConsentAnswer.DENY;
        FakePlugin.Record r = plugin.send(id(), "open", Fakes.args("{\"url\":\"https://shop.example/\"}"), 5_000);
        assertTrue(done(r));
        assertEquals("denied", r.resultJson().get("error").getAsString());
        assertEquals(0, a.screens.opened.get());
    }

    /** In the background only page_text and app_report are claimed (§8.9); another account shown claims nothing. */
    @Test
    public void backgroundClaimsOnlyPageText() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        a.app.foreground = false;
        FakePlugin.Record snap = plugin.send(id(), "snapshot", null, 5_000, 400, 2);
        FakePlugin.Record status = plugin.send(id(), "status", null, 5_000, 400, 2);
        FakePlugin.Record text = plugin.send(id(), "page_text", null, 5_000, 400, 2);
        assertTrue(done(text));
        assertEquals("unknown_page", text.resultJson().get("error").getAsString());
        sleep(600);
        assertNull(snap.result);
        assertNull(status.result);
        assertEquals(1, a.session.claimsSent());
        a.app.foreground = true;
        a.app.selected = false;
        FakePlugin.Record other = plugin.send(id(), "page_text", null, 5_000, 400, 2);
        sleep(600);
        assertNull(other.result);
    }

    /** While the person has the page (a hand-over) commands are refused at once, naming it; Done ends it. */
    @Test
    public void handOverRefusesThenDone() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        String handId = id();
        FakePlugin.Record hand = plugin.send(handId, "hand_over", Fakes.args("{\"reason\":\"Sign in, please\"}"), 5_000);
        assertTrue(done(hand));
        assertTrue(hand.resultJson().get("ok").getAsBoolean());
        assertEquals("hand_over", hand.resultJson().get("handover_kind").getAsString());
        assertTrue(a.ui.lastBar.contains("Sign in, please"));
        FakePlugin.Record refused = plugin.send(id(), "click", Fakes.args("{\"index\":0}"), 5_000);
        assertTrue(done(refused));
        assertEquals("person_in_control", refused.resultJson().get("error").getAsString());
        assertEquals(handId, refused.resultJson().get("handover_id").getAsString());
        assertTrue(a.session.finishHandOver());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "done".equals(plugin.handoverEnds.get(handId));
            }
        }, 3_000));
        FakePlugin.Record next = plugin.send(id(), "snapshot", null, 5_000);
        assertTrue(done(next));
        assertTrue(next.resultJson().get("outcome").getAsString().startsWith("The person had the page for "));
        assertTrue(next.resultJson().has("person_had_page_s"));
    }

    /** Take over: a refused command starts a take-over record whose id fits the plugin's 64 characters. */
    @Test
    public void takeOverRecordId() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        a.openPage();
        FakePlugin.Record first = plugin.send(id(), "snapshot", null, 5_000);
        assertTrue(done(first));
        assertTrue(a.session.takeOver());
        FakePlugin.Record refused = plugin.send(id(), "snapshot", null, 5_000);
        assertTrue(done(refused));
        String hid = refused.resultJson().get("handover_id").getAsString();
        assertEquals("take_over", refused.resultJson().get("handover_kind").getAsString());
        assertTrue(hid, hid.matches("pc-takeover-[0-9a-f-]{27}-botbotbo"));
        assertEquals(3 + 36 + 1 + 8, hid.length());
        assertTrue(a.session.giveBackPage());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "done".equals(plugin.handoverEnds.get(hid));
            }
        }, 3_000));
    }

    /** A page that stops answering: page_frozen, and the browser is closed. */
    @Test
    public void frozenPageClosesTheBrowser() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device("a", plugin);
        Fakes.Page page = a.openPage();
        page.runtime.freezeNext = true;
        FakePlugin.Record r = plugin.send(id(), "snapshot", null, 5_000);
        assertTrue(done(r));
        assertEquals("page_frozen", r.resultJson().get("error").getAsString());
        assertEquals(1, page.closed);
    }

    private static String phase(Fakes.Device d, String id) {
        JsonObject pending = d.session.debugState().getAsJsonObject("pending");
        return pending.has(id) ? pending.get(id).getAsString() : null;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignore) {
        }
    }

    static {
        assertNotNull(AgentHost.ConsentAnswer.ALLOW);
    }
}
