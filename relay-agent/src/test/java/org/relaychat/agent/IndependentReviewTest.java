package org.relaychat.agent;

import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.session.AgentSession;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.session.Executor;
import org.relaychat.agent.session.KeepAwake;
import org.relaychat.agent.store.KeyValueStore;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The independent review of the offscreen build (docs/relay/AGENT-OFFSCREEN.md "Independent review: findings and
 * fixes"), its session-side minor findings:
 * <ul>
 *   <li>a second bot's {@code denied} no longer ends the first bot's keep-awake run;</li>
 *   <li>the keep-awake gap check has its own timer: a slow hand-over end POST on the hand-over lane does not make it
 *       late;</li>
 *   <li>never a native tap on a picker of an agent's page, watched too (B5).</li>
 * </ul>
 */
public class IndependentReviewTest {
    private static final String OTHER_BOT = "otherbototherbototherbotzz";
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();
    private int ids;
    private KeepAwake awake;

    private Fakes.Device device(FakePlugin plugin, long gapMs) {
        awake = new KeepAwake(Clock.SYSTEM, null, new KeepAwakeTest.Effector(), null);
        awake.timing.gapMs = gapMs;
        awake.fgsReport(true, "");
        AgentSession.Timing t = Fakes.fastTiming();
        Fakes.Device d = new Fakes.Device("ir-" + devices.size(), plugin, new KeyValueStore.Memory(), new KeyValueStore.Memory(), t, awake);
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
        final FakePlugin.Record r = plugin.send(String.format("%08d-indep-4ccc-8ddd-%012d", ids, ids), action, args != null ? Fakes.args(args) : null, 6_000);
        assertTrue(action + " answered", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, 8_000));
        return r.resultJson();
    }

    @Test
    public void aSecondBotsDenialKeepsTheFirstBotsRun() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 60_000);
        assertTrue(run(plugin, "open", "{\"url\":\"https://shop.example/\"}").get("ok").getAsBoolean());
        assertEquals(KeepAwake.State.WORKING, awake.state(0));
        assertEquals(FakePlugin.BOT, awake.runBot(0));
        // Another bot asks; the person says no. (Parallel tasks: another bot never acts on this bot's page; its own open
        // asks for its own page.)
        a.ui.answer = AgentHost.ConsentAnswer.DENY;
        plugin.bot = OTHER_BOT;
        JsonObject denied = run(plugin, "open", "{\"url\":\"https://shop.example/other\"}");
        assertEquals(denied.toString(), "denied", denied.get("error").getAsString());
        assertEquals("the first bot's run goes on", KeepAwake.State.WORKING, awake.state(0));
        assertEquals(FakePlugin.BOT, awake.runBot(0));
        // The first bot's own commands still run.
        plugin.bot = FakePlugin.BOT;
        assertTrue(run(plugin, "snapshot", null).get("ok").getAsBoolean());
        assertEquals(KeepAwake.State.WORKING, awake.state(0));
    }

    @Test
    public void theGapIsNotLateBehindASlowHandOverEndPost() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device a = device(plugin, 800);
        assertTrue(run(plugin, "open", "{\"url\":\"https://github.example/login\"}").get("ok").getAsBoolean());
        assertTrue(run(plugin, "snapshot", null).get("ok").getAsBoolean());
        JsonObject h = run(plugin, "hand_over", "{\"message\":\"Sign in please\"}");
        assertTrue(h.toString(), h.get("ok").getAsBoolean());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return awake.state(0) == KeepAwake.State.WAITING_PERSON;
            }
        }, 2_000));
        // Done: WORKING again, the 0.8 s gap starts; the hand-over end POST takes 6 s on the hand-over lane.
        plugin.handoverEndDelayMs = 6_000;
        long t0 = System.currentTimeMillis();
        assertTrue(a.session.finishHandOver());
        assertTrue("the gap ends the run on time, not after the POST", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return awake.state(0) == KeepAwake.State.IDLE;
            }
        }, 3_500));
        long took = System.currentTimeMillis() - t0;
        assertTrue("ended after " + took + " ms", took < 3_500);
    }

    @Test
    public void neverANativeTapOnAPickerOfAWatchedAgentPage() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device a = device(plugin, 60_000);
        assertTrue(run(plugin, "open", "{\"url\":\"https://shop.example/\"}").get("ok").getAsBoolean());
        Fakes.Runtime rt = a.screens.agent.runtime;
        rt.agentPage = true;
        rt.headless = false; // watched
        rt.onScreen = true;
        a.session.setInputMode(Executor.InputMode.NATIVE);
        // Control: a plain element of the watched page gets the native tap in the NATIVE mode.
        rt.tapInfo = "{\"ok\":true,\"x\":10,\"y\":10,\"onScreen\":true,\"activation\":true}";
        assertTrue(run(plugin, "click", "{\"index\":0}").get("ok").getAsBoolean());
        assertEquals("a plain element: native", 1, rt.nativeTaps.get());
        // A picker (select, date, colour, file): never natively, staged or watched.
        rt.tapInfo = "{\"ok\":true,\"x\":10,\"y\":10,\"onScreen\":true,\"activation\":true,\"picker\":true}";
        assertTrue(run(plugin, "click", "{\"index\":0}").get("ok").getAsBoolean());
        assertEquals("a picker on a watched agent page: synthetic only", 1, rt.nativeTaps.get());
        rt.headless = true; // staged
        assertTrue(run(plugin, "click", "{\"index\":0}").get("ok").getAsBoolean());
        assertEquals("a picker on a staged agent page: synthetic only", 1, rt.nativeTaps.get());
    }
}
