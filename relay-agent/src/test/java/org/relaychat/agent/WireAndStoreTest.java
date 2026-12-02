package org.relaychat.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.session.Executor;
import org.relaychat.agent.store.CommandStore;
import org.relaychat.agent.store.KeyValueStore;
import org.relaychat.agent.wire.AgentCommand;
import org.relaychat.agent.wire.AgentResult;

import java.nio.charset.StandardCharsets;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Event decoding, the result's JSON, addresses and the store. */
public class WireAndStoreTest {
    @Test
    public void decodesTheCommandEvent() {
        JsonObject data = JsonParser.parseString("{\"id\":\"c1\",\"action\":\"click\",\"args\":\"{\\\"index\\\":\\\"[3]\\\",\\\"submit\\\":\\\"yes\\\",\\\"seconds\\\":1.5}\","
                + "\"bot_user_id\":\"b\",\"bot_username\":\"agent-browser\",\"channel_id\":\"ch\",\"deadline\":1700000000000,\"ack_by\":1,"
                + "\"contract_version\":2,\"eval_allowed_sites\":[\"localhost:3000\"]}").getAsJsonObject();
        AgentCommand c = AgentCommand.decode(data, 0);
        assertEquals("click", c.action);
        assertEquals(Integer.valueOf(3), c.integer("index"));
        assertTrue(c.bool("submit"));
        assertEquals(1.5, c.number("seconds"), 0.0);
        assertEquals(1700000000000L, c.deadlineMs());
        assertEquals(2, c.contractVersion);
        assertEquals("agent-browser", c.botDisplayName);
        assertEquals("localhost:3000", c.evalAllowedSites.get(0));
        assertNull(AgentCommand.decode(JsonParser.parseString("{\"id\":\"x\"}").getAsJsonObject(), 0));
        JsonObject v1 = JsonParser.parseString("{\"id\":\"c\",\"action\":\"snapshot\",\"bot_user_id\":\"b\",\"channel_id\":\"ch\"}").getAsJsonObject();
        assertEquals(1, AgentCommand.decode(v1, 1000).contractVersion);
        assertEquals(31_000, AgentCommand.decode(v1, 1000).deadlineMs());
    }

    @Test
    public void resultJson() {
        AgentResult r = AgentResult.failure("no_browser", "no browser");
        r.imageJpeg = new byte[]{(byte) 0xff, (byte) 0xd8, 0x01, 0x02};
        r.extra.addProperty("phase", "executing");
        r.extra.addProperty("ok", "ignored: the result's own keys win");
        JsonObject o = JsonParser.parseString(new String(r.toBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        assertFalse(o.get("ok").getAsBoolean());
        assertEquals("no_browser", o.get("error").getAsString());
        assertEquals("/9gBAg==", o.get("image_base64").getAsString());
        assertEquals("image/jpeg", o.get("image_mime").getAsString());
        assertEquals("executing", o.get("phase").getAsString());
    }

    @Test
    public void webUrls() {
        assertEquals("https://example.com", Executor.webUrl("example.com"));
        assertEquals("http://127.0.0.1:8893/index.html", Executor.webUrl(" http://127.0.0.1:8893/index.html "));
        assertNull(Executor.webUrl("javascript:alert(1)"));
        assertNull(Executor.webUrl("file:///etc/passwd"));
        assertNull(Executor.webUrl("ftp://x.example/"));
    }

    @Test
    public void storeKeepsFiveHundredIdsAndTheDeviceId() {
        KeyValueStore kv = new KeyValueStore.Memory();
        KeyValueStore app = new KeyValueStore.Memory();
        CommandStore store = new CommandStore(kv, app, Clock.SYSTEM);
        for (int i = 0; i < 520; i++) assertTrue(store.markSeen("id-" + i));
        assertFalse(store.markSeen("id-519"));
        assertEquals(500, store.seenCount());
        CommandStore again = new CommandStore(kv, app, Clock.SYSTEM);
        assertEquals(store.deviceId, again.deviceId);
        assertFalse("kept across launches", again.markSeen("id-300"));
        assertTrue("the oldest are forgotten", again.markSeen("id-5"));
    }

    @Test
    public void storePhasesSurviveARelaunch() {
        KeyValueStore kv = new KeyValueStore.Memory();
        KeyValueStore app = new KeyValueStore.Memory();
        CommandStore store = new CommandStore(kv, app, Clock.SYSTEM);
        AgentCommand c = new AgentCommand("c1", "click", null, "bot", "agent-browser", "Agent", "ch", Clock.SYSTEM.elapsedMs() + 60_000, 2, null);
        store.setPhase(CommandStore.Phase.EXECUTING, c);
        store.addPersonWait(new CommandStore.PersonWait("h1", "hand_over", "bot", "ch"));
        CommandStore again = new CommandStore(kv, app, Clock.SYSTEM);
        assertEquals(CommandStore.Phase.EXECUTING, again.phase("c1"));
        CommandStore.Pending p = again.takePending().get(0);
        long left = p.deadlineWallMs - System.currentTimeMillis();
        assertTrue("deadline kept on the wall clock: " + left, left > 55_000 && left <= 60_000);
        assertEquals("h1", again.takePersonWaits().get(0).id);
        assertTrue(new CommandStore(kv, app, Clock.SYSTEM).takePending().isEmpty());
    }
}
