package org.relaychat.agent;

import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.agentcalls.AgentCalls;
import org.relaychat.agent.helpers.ActivityLog;
import org.relaychat.agent.helpers.BrowseDebug;
import org.relaychat.agent.helpers.NativeHelpers;
import org.relaychat.agent.session.AgentHost;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@code app_log} and {@code app_browse_debug} in the session (the hidden tab's debugging): claimed at once like the
 * snapshots, listed in the claim's features, only the app's own bot, the arguments checked before anything runs, the
 * log's entries oldest first (last, clear), the debug report and its JPEG; snapshots' {@code browse: true}.
 */
public class HiddenTabVerbsTest {
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();

    @After
    public void tearDown() {
        for (Fakes.Device d : devices) d.session.stop();
    }

    static class Apps extends SnapshotVerbsTest.Apps {
        final ActivityLog log = new ActivityLog(null, null);
        final AtomicInteger debugRuns = new AtomicInteger();
        volatile String debugApp;
        volatile BrowseDebug.Request debugRequest;
        volatile List<String> mine = new ArrayList<String>(Arrays.asList("counter"));
        volatile long lastBrowseWaitMs = -1;

        Apps(Fakes.Screens screens) {
            super(screens);
        }

        @Override
        public ActivityLog activityLog() {
            return log;
        }

        volatile Boolean livePicture;

        @Override
        public AgentHost.Apps.LiveTiles appLiveState(String appId, boolean picture) {
            livePicture = picture;
            com.google.gson.JsonArray tiles = new com.google.gson.JsonArray();
            JsonObject tile = new JsonObject();
            tile.addProperty("widget", "progress");
            tile.addProperty("shows", "picture");
            tile.addProperty("picture_taken_ago_s", 140);
            tiles.add(tile);
            return new AgentHost.Apps.LiveTiles(tiles, picture ? new byte[] {(byte) 0xFF, (byte) 0xD8, 1, 2} : null);
        }

        @Override
        public List<String> appsOf(String botUserId) {
            return FakePlugin.BOT.equals(botUserId) ? mine : new ArrayList<String>();
        }

        @Override
        public NativeHelpers.DebugRun browseDebug(String appId, BrowseDebug.Request request, AgentCalls.Cancel cancel) {
            debugRuns.incrementAndGet();
            debugApp = appId;
            debugRequest = request;
            JsonObject report = new JsonObject();
            report.addProperty("outcome", "needs_person");
            report.addProperty("message", "the page shows a bot check");
            report.addProperty("session", request.session);
            return new NativeHelpers.DebugRun(report, new byte[]{(byte) 0xFF, (byte) 0xD8, 9});
        }

        @Override
        public AgentHost.Snapshot appSnapshot(String appId, String path, boolean[] darks, boolean full, long timeoutMs, long browseWaitMs) {
            lastBrowseWaitMs = browseWaitMs;
            return appSnapshot(appId, path, darks, full, timeoutMs);
        }
    }

    private Apps device(FakePlugin plugin) {
        Fakes.Device d = new Fakes.Device("hidden-" + devices.size(), plugin);
        Apps apps = new Apps(d.screens);
        d.session.setApps(apps);
        devices.add(d);
        return apps;
    }

    private static JsonObject run(FakePlugin plugin, String action, String args) {
        final FakePlugin.Record r = plugin.send(System.nanoTime() + "-" + action, action, args != null ? Fakes.args(args) : null, 6_000);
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
    public void appLogReturnsTheLastEntriesOldestFirstThenClears() {
        FakePlugin plugin = new FakePlugin();
        Apps apps = device(plugin);
        for (int i = 0; i < 30; i++) {
            apps.log.append("counter", new ActivityLog.Entry(1_000 + i, "fetch", "widget", i % 2 == 0 ? "ok" : "http_503")
                    .url("https://api.test/v1/price?key=" + i).status(i % 2 == 0 ? 200 : 503).ms(40));
        }
        JsonObject r = run(plugin, "app_log", "{\"app\":\"counter\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("counter", str(r, "app"));
        assertEquals(20, r.get("count").getAsInt());
        assertEquals(20, r.getAsJsonArray("entries").size());
        assertEquals(1_010, r.getAsJsonArray("entries").get(0).getAsJsonObject().get("at").getAsLong());
        assertEquals(1_029, r.getAsJsonArray("entries").get(19).getAsJsonObject().get("at").getAsLong());
        assertEquals("https://api.test/v1/price", str(r.getAsJsonArray("entries").get(0).getAsJsonObject(), "url"));
        assertFalse(r.toString().contains("key="));
        JsonObject five = run(plugin, "app_log", "{\"app\":\"Counter\",\"last\":5}");
        assertEquals(5, five.get("count").getAsInt());
        JsonObject many = run(plugin, "app_log", "{\"app\":\"counter\",\"last\":500}");
        assertEquals("at most 50, and there are 30", 30, many.get("count").getAsInt());
        JsonObject cleared = run(plugin, "app_log", "{\"app\":\"counter\",\"clear\":true}");
        assertTrue(cleared.get("ok").getAsBoolean());
        assertEquals(0, cleared.get("count").getAsInt());
        assertEquals(0, cleared.getAsJsonArray("entries").size());
        JsonObject after = run(plugin, "app_log", "{\"app\":\"counter\"}");
        assertEquals(0, after.get("count").getAsInt());
        assertNull("nothing shown", apps.open);
    }

    /** {@code live: true}: the person's own tiles as they see them, and with {@code picture} one JPEG of the app's tile. */
    @Test
    public void appLogLiveAddsThePersonsTiles() {
        FakePlugin plugin = new FakePlugin();
        Apps apps = device(plugin);
        JsonObject plain = run(plugin, "app_log", "{\"app\":\"counter\"}");
        assertNull("no tiles without live", plain.get("tiles"));
        assertNull(apps.livePicture);
        JsonObject live = run(plugin, "app_log", "{\"app\":\"counter\",\"live\":true}");
        assertEquals("picture", str(live.getAsJsonArray("tiles").get(0).getAsJsonObject(), "shows"));
        assertFalse(apps.livePicture);
        assertNull(live.get("image_base64"));
        JsonObject picture = run(plugin, "app_log", "{\"app\":\"counter\",\"live\":true,\"picture\":true}");
        assertTrue(apps.livePicture);
        assertNotNull(str(picture, "image_base64"));
        assertEquals("not_your_app", str(run(plugin, "app_log", "{\"app\":\"theirs\",\"live\":true}"), "error"));
    }

    @Test
    public void appLogOnlyForTheAppsOwnBotWithValidArgs() {
        FakePlugin plugin = new FakePlugin();
        device(plugin);
        assertEquals("bad_args", str(run(plugin, "app_log", "{}"), "error"));
        assertEquals("bad_args", str(run(plugin, "app_log", "{\"app\":\"counter\",\"last\":\"lots\"}"), "error"));
        assertEquals("not_your_app", str(run(plugin, "app_log", "{\"app\":\"theirs\"}"), "error"));
        assertEquals("app_not_found", str(run(plugin, "app_log", "{\"app\":\"nope\"}"), "error"));
    }

    @Test
    public void appBrowseDebugRunsAndAnswersTheReportAndAJpeg() {
        FakePlugin plugin = new FakePlugin();
        Apps apps = device(plugin);
        JsonObject r = run(plugin, "app_browse_debug", "{\"app\":\"counter\",\"url\":\"https://www.ozon.ru/product/elka-1/?t=1\",\"wait_for\":\".price\",\"session\":\"isolated\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("needs_person", str(r.getAsJsonObject("report"), "outcome"));
        assertEquals("isolated", str(r.getAsJsonObject("report"), "session"));
        assertEquals("image/jpeg", str(r, "image_mime"));
        assertNotNull(str(r, "image_base64"));
        assertEquals("counter", apps.debugApp);
        assertEquals(".price", apps.debugRequest.waitFor.selector);
        assertTrue(str(r, "outcome"), str(r, "outcome").contains("needs_person") && !str(r, "outcome").contains("t=1"));
        // Without an app: the bot must have one on this device.
        JsonObject noApp = run(plugin, "app_browse_debug", "{\"url\":\"https://www.ozon.ru/\"}");
        assertTrue(noApp.toString(), noApp.get("ok").getAsBoolean());
        assertNull(apps.debugApp);
        apps.mine = new ArrayList<String>();
        assertEquals("not_allowed", str(run(plugin, "app_browse_debug", "{\"url\":\"https://www.ozon.ru/\"}"), "error"));
        assertEquals(2, apps.debugRuns.get());
    }

    @Test
    public void appBrowseDebugChecksArgsAndOwnerBeforeRunning() {
        FakePlugin plugin = new FakePlugin();
        Apps apps = device(plugin);
        assertEquals("bad_args", str(run(plugin, "app_browse_debug", "{}"), "error"));
        assertEquals("invalid_url", str(run(plugin, "app_browse_debug", "{\"url\":\"file:///etc/hosts\"}"), "error"));
        assertEquals("bad_args", str(run(plugin, "app_browse_debug", "{\"url\":\"https://x.test/\",\"session\":\"private\"}"), "error"));
        assertEquals("not_your_app", str(run(plugin, "app_browse_debug", "{\"app\":\"theirs\",\"url\":\"https://x.test/\"}"), "error"));
        assertEquals("app_not_found", str(run(plugin, "app_browse_debug", "{\"app\":\"nope\",\"url\":\"https://x.test/\"}"), "error"));
        assertEquals(0, apps.debugRuns.get());
    }

    @Test
    public void theClaimListsTheNewCommands() {
        FakePlugin plugin = new FakePlugin();
        device(plugin);
        run(plugin, "app_log", "{\"app\":\"counter\"}");
        String acks = plugin.ackBodies.toString();
        assertTrue(acks, acks.contains("app_browse_debug") && acks.contains("app_log") && acks.contains("snapshot_browse"));
    }

    @Test
    public void snapshotsTakeBrowseTrue() {
        FakePlugin plugin = new FakePlugin();
        Apps apps = device(plugin);
        run(plugin, "app_snapshot", "{\"app\":\"counter\"}");
        assertEquals("without browse: relay.browse answers snapshot", 0, apps.lastBrowseWaitMs);
        run(plugin, "app_snapshot", "{\"app\":\"counter\",\"browse\":true}");
        assertEquals(25_000, apps.lastBrowseWaitMs);
        run(plugin, "app_snapshot", "{\"app\":\"counter\",\"browse\":true,\"browse_wait_ms\":90000}");
        assertEquals(60_000, apps.lastBrowseWaitMs);
        run(plugin, "app_snapshot", "{\"app\":\"counter\",\"browse\":true,\"browse_wait_ms\":4000}");
        assertEquals(4_000, apps.lastBrowseWaitMs);
        assertEquals("bad_args", str(run(plugin, "app_snapshot", "{\"app\":\"counter\",\"browse\":true,\"browse_wait_ms\":\"x\"}"), "error"));
    }
}
