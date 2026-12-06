package org.relaychat.agent;

import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.session.AgentHost;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * relevance_explain, relevance_snapshot and widget_snapshot's face in the session (relevance SPEC.md §8): the ack lists
 * the features only on a host with the engine; flat answers; the bot's id added to the args; nothing shown, no permission.
 */
public class RelevanceVerbsTest {
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();

    @After
    public void tearDown() {
        for (Fakes.Device d : devices) d.session.stop();
    }

    static final class Apps extends SnapshotVerbsTest.Apps {
        final boolean engine;
        volatile JsonObject lastArgs;
        volatile String lastFace;

        Apps(Fakes.Screens screens, boolean engine) {
            super(screens);
            this.engine = engine;
        }

        @Override
        public boolean supportsRelevance() {
            return engine;
        }

        @Override
        public JsonObject relevanceExplain(JsonObject args) {
            lastArgs = args;
            JsonObject o = new JsonObject();
            if (args.has("target") && args.get("target").getAsString().equals("widget:nope/x")) {
                o.addProperty("ok", false);
                o.addProperty("error", "not_found");
                o.addProperty("detail", "this device has no widget:nope/x");
                return o;
            }
            o.addProperty("ok", true);
            o.addProperty("target", args.get("target").getAsString());
            o.addProperty("spec", "9c1f0a2b3c4d5e6f");
            o.add("rules", new com.google.gson.JsonArray());
            return o;
        }

        @Override
        public AgentHost.Snapshot relevanceSnapshot(JsonObject args, long timeoutMs) {
            lastArgs = args;
            JsonObject o = new JsonObject();
            o.addProperty("ok", true);
            o.addProperty("rendered_on", "phone");
            o.addProperty("surface", args.get("surface").getAsString());
            o.add("tiles", new com.google.gson.JsonArray());
            return new AgentHost.Snapshot(SnapshotVerbsTest.PNG, 400, 800, o);
        }

        @Override
        public AgentHost.Snapshot widgetSnapshot(String appId, String widget, String size, boolean[] darks, String face, long timeoutMs) {
            lastFace = face;
            if ("nope".equals(face)) return AgentHost.Snapshot.refused("bad_args", "no face nope");
            return widgetSnapshot(appId, widget, size, darks, timeoutMs);
        }
    }

    private Apps device(FakePlugin plugin, boolean engine) {
        Fakes.Device d = new Fakes.Device("rel-" + devices.size(), plugin);
        Apps apps = new Apps(d.screens, engine);
        d.session.setApps(apps);
        devices.add(d);
        return apps;
    }

    private static JsonObject run(FakePlugin plugin, String action, String args) {
        final FakePlugin.Record r = plugin.send(System.nanoTime() + "-" + action, action, Fakes.args(args), 6_000);
        assertTrue(action + " answered", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, 8_000));
        return r.resultJson();
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }

    @Test
    public void explainIsFlatAndCarriesTheBot() {
        FakePlugin plugin = new FakePlugin();
        Apps apps = device(plugin, true);
        JsonObject r = run(plugin, "relevance_explain", "{\"target\":\"widget:counter/today\",\"at\":1796450400000}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("9c1f0a2b3c4d5e6f", str(r, "spec"));
        assertTrue(r.has("rules"));
        assertEquals(FakePlugin.BOT, str(apps.lastArgs, "bot"));
        JsonObject missing = run(plugin, "relevance_explain", "{\"target\":\"widget:nope/x\"}");
        assertFalse(missing.get("ok").getAsBoolean());
        assertEquals("not_found", str(missing, "error"));
    }

    @Test
    public void theSnapshotReturnsThePictureAndTheReport() {
        FakePlugin plugin = new FakePlugin();
        Apps apps = device(plugin, true);
        JsonObject r = run(plugin, "relevance_snapshot", "{\"surface\":\"hub\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("image/png", str(r, "image_mime"));
        assertEquals("hub", str(r, "surface"));
        assertEquals(400, r.getAsJsonArray("image_size").get(0).getAsInt());
        assertTrue(r.has("total_ms"));
        assertNull("nothing shown", apps.open);
    }

    @Test
    public void aFaceGoesThroughAndIsEchoed() {
        FakePlugin plugin = new FakePlugin();
        Apps apps = device(plugin, true);
        JsonObject r = run(plugin, "widget_snapshot", "{\"app\":\"counter\",\"widget\":\"today\",\"face\":\"stocked\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("stocked", apps.lastFace);
        assertEquals("stocked", str(r, "face"));
        assertEquals("bad_args", str(run(plugin, "widget_snapshot", "{\"app\":\"counter\",\"widget\":\"today\",\"face\":\"nope\"}"), "error"));
    }

    @Test
    public void theAckListsTheFeaturesOnlyWithAnEngine() {
        FakePlugin with = new FakePlugin();
        device(with, true);
        run(with, "relevance_explain", "{\"target\":\"widget:counter/today\"}");
        String acks = with.ackBodies.toString();
        assertTrue(acks, acks.contains("relevance_explain") && acks.contains("relevance_snapshot") && acks.contains("widget_snapshot_face"));
        FakePlugin without = new FakePlugin();
        device(without, false);
        JsonObject r = run(without, "relevance_explain", "{\"target\":\"widget:counter/today\"}");
        assertEquals("unsupported", str(r, "error"));
        assertFalse(without.ackBodies.toString().contains("relevance_explain"));
    }
}
