package org.relaychat.agent.relevance;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import org.junit.Test;
import org.relaychat.agent.apps.AppCache;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.wire.PluginTransport;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The sync with a fake plugin that follows SPEC.md §7 (0.13.1), and the account's wiring to the apps cache. */
public class RelevanceSyncTest {
    static final long T0 = 1_796_450_400_000L;
    static final String BOT = "abcdefghijklmnopqrstuvwxyz";
    final ManualClock clock = new ManualClock(T0);

    /** The plugin's relevance routes, in memory: one app log per app, state, the person's record, device reports. */
    static final class FakePlugin implements PluginTransport {
        final Map<String, List<JsonObject>> logs = new LinkedHashMap<String, List<JsonObject>>();
        final Map<String, JsonObject> state = new LinkedHashMap<String, JsonObject>();
        final JsonObject person = new JsonObject();
        final List<JsonObject> reports = new ArrayList<JsonObject>();
        final JsonArray otherDevices = new JsonArray();
        final List<String> calls = new ArrayList<String>();
        long seq;
        boolean down;

        FakePlugin() {
            person.addProperty("rev", 0);
            person.add("targets", new JsonObject());
        }

        @Override
        public Response request(String method, String path, byte[] body, int timeoutMs) {
            if (down) return null;
            calls.add(method + " " + path);
            JsonObject in = body != null ? JsonParser.parseString(new String(body, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject() : null;
            String[] p = path.split("\\?")[0].split("/");
            if (path.startsWith("v1/apps/") && p[3].equals("events") && method.equals("POST")) {
                JsonObject out = new JsonObject();
                JsonArray acc = new JsonArray(), dup = new JsonArray(), rej = new JsonArray();
                List<JsonObject> log = log(p[2]);
                for (JsonElement el : in.getAsJsonArray("events")) {
                    JsonObject e = el.getAsJsonObject();
                    String type = Util.str(e, "type");
                    if (Arrays.asList("shown", "tap", "open", "action").contains(type)) {
                        JsonObject r = new JsonObject();
                        r.addProperty("id", Util.str(e, "id"));
                        r.addProperty("error", "bad_type");
                        rej.add(r);
                        continue;
                    }
                    boolean known = false;
                    for (JsonObject x : log) if (Util.str(x, "id").equals(Util.str(e, "id"))) known = true;
                    if (known) {
                        dup.add(Util.str(e, "id"));
                        continue;
                    }
                    JsonObject x = e.deepCopy();
                    x.addProperty("device", Util.str(in, "device"));
                    x.addProperty("seq", ++seq);
                    log.add(x);
                    acc.add(Util.str(e, "id"));
                }
                out.addProperty("ok", true);
                out.addProperty("seq", seq);
                out.add("accepted", acc);
                out.add("duplicates", dup);
                out.add("rejected", rej);
                return json(200, out);
            }
            if (path.startsWith("v1/apps/") && p[3].equals("events") && method.equals("GET")) {
                long after = Long.parseLong(path.split("after=")[1]);
                JsonArray ev = new JsonArray();
                for (JsonObject x : log(p[2])) if (Util.num(x, "seq", 0) > after) ev.add(x);
                JsonObject out = new JsonObject();
                out.addProperty("app", p[2]);
                out.addProperty("seq", seq);
                out.add("events", ev);
                out.addProperty("reset", false);
                return json(200, out);
            }
            if (path.startsWith("v1/apps/") && p[3].equals("state") && method.equals("PUT")) {
                JsonObject items = items(p[2]);
                JsonObject old = items.has(p[4]) ? items.getAsJsonObject(p[4]) : null;
                boolean applied = old == null || RelevanceStore.newer(in, old);
                if (applied) items.add(p[4], in);
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.addProperty("applied", applied);
                out.addProperty("etag", "e" + items.toString().hashCode());
                out.add("item", items.get(p[4]));
                return json(200, out);
            }
            if (path.startsWith("v1/apps/") && p[3].equals("state") && method.equals("GET")) {
                JsonObject out = new JsonObject();
                out.addProperty("etag", "e" + items(p[2]).toString().hashCode());
                out.add("items", items(p[2]));
                return json(200, out);
            }
            if (path.equals("v1/relevance/person")) {
                JsonObject targets = person.getAsJsonObject("targets");
                for (Map.Entry<String, JsonElement> en : in.getAsJsonObject("targets").entrySet()) {
                    JsonObject t = en.getValue().getAsJsonObject().deepCopy();
                    t.addProperty("device", Util.str(in, "device"));
                    targets.add(en.getKey(), t);
                }
                person.addProperty("rev", Util.num(person, "rev", 0) + 1);
                JsonObject out = new JsonObject();
                out.addProperty("ok", true);
                out.add("person", person);
                return json(200, out);
            }
            if (path.equals("v1/relevance/device")) {
                reports.add(in);
                return json(200, JsonParser.parseString("{\"ok\":true}").getAsJsonObject());
            }
            if (path.equals("v1/relevance")) {
                JsonObject out = new JsonObject();
                JsonObject apps = new JsonObject();
                for (String app : logs.keySet()) {
                    JsonObject a = new JsonObject();
                    long max = 0;
                    for (JsonObject x : logs.get(app)) max = Math.max(max, Util.num(x, "seq", 0));
                    a.addProperty("events_seq", max == 0 ? 0 : seq);
                    a.addProperty("state_etag", "e" + items(app).toString().hashCode());
                    apps.add(app, a);
                }
                out.add("apps", apps);
                out.add("person", person);
                out.add("devices", otherDevices);
                return json(200, out);
            }
            return new Response(404, Util.utf8("{\"error\":\"Not Found\"}"));
        }

        List<JsonObject> log(String app) {
            if (!logs.containsKey(app)) logs.put(app, new ArrayList<JsonObject>());
            if (!state.containsKey(app)) state.put(app, new JsonObject());
            return logs.get(app);
        }

        JsonObject items(String app) {
            log(app);
            return state.get(app);
        }

        static Response json(int status, JsonObject o) {
            return new Response(status, Util.toBytes(o));
        }

        /** Another device's event, as the plugin stores it. */
        void remoteEvent(String app, String id, long t, String type, String widget) {
            JsonObject x = new JsonObject();
            x.addProperty("id", id);
            x.addProperty("t", t);
            x.addProperty("type", type);
            if (widget != null) x.addProperty("widget", widget);
            x.addProperty("device", "ipad");
            x.addProperty("seq", ++seq);
            log(app).add(x);
        }
    }

    final FakePlugin plugin = new FakePlugin();
    final FileStore.Memory files = new FileStore.Memory();

    RelevanceAccount account(String device) {
        return new RelevanceAccount(files, "acc", device, clock, plugin, new AppCache(files, "acc"), TimeZone.getTimeZone("Europe/Moscow"));
    }

    @Test
    public void theOutboxReachesThePluginAndAnotherDevicesEventsComeBack() {
        RelevanceAccount a = account("phone");
        assertNull(a.pageEvent("coffee", "buy", "buy-beans.done", null));
        a.store.putState("coffee", "count", new JsonPrimitive(3));
        assertTrue(a.sync("Pixel", "test"));
        assertTrue(a.store.outbox().isEmpty());
        assertEquals(1, plugin.logs.get("coffee").size());
        assertEquals("phone", Util.str(plugin.logs.get("coffee").get(0), "device"));
        assertEquals(3, plugin.state.get("coffee").getAsJsonObject("count").get("value").getAsInt());
        assertEquals(1, plugin.reports.size());
        // The iPad's event arrives with the next pull; the local copy keeps the server's seq.
        plugin.remoteEvent("coffee", "ipad:1", T0 + 5, "brewed", null);
        assertTrue(a.sync("Pixel", "test"));
        assertEquals(2, a.store.eventList("coffee").size());
        assertEquals(plugin.seq, a.store.eventsSeq("coffee"));
        // Nothing changed: the report is not sent again.
        assertEquals(1, plugin.reports.size());
        // Pushing the same event twice is idempotent.
        assertEquals(1, plugin.logs.get("coffee").stream().filter(x -> Util.str(x, "device").equals("phone")).count());
    }

    @Test
    public void reservedEngagementTypesNeverLeaveTheDevice() {
        RelevanceAccount a = account("phone");
        assertEquals("reserved", a.pageEvent("coffee", "buy", "shown", null));
        assertEquals("bad_type", a.pageEvent("coffee", "buy", "has space", null));
        a.store.recordSeen("coffee", "buy");
        assertTrue(a.store.outbox().isEmpty());
    }

    @Test
    public void personChoicesAndCountersSyncAcrossDevices() {
        RelevanceAccount phone = account("phone");
        phone.engine.snooze(RelevanceEngine.Target.hub(BOT, "notes", "Notes", "s"), T0 + 3_600_000);
        phone.person.showLess("widget:coffee/buy");
        assertTrue(phone.sync("Pixel", "test"));
        assertFalse(phone.person.dirty());
        JsonObject t = plugin.person.getAsJsonObject("targets").getAsJsonObject("hub:" + BOT + ".notes");
        assertEquals(T0 + 3_600_000, t.get("snoozed_until").getAsLong());
        // A second device (another file store) reads them back.
        FileStore.Memory other = new FileStore.Memory();
        RelevanceAccount tablet = new RelevanceAccount(other, "acc", "tablet", clock, plugin, new AppCache(other, "acc"), TimeZone.getTimeZone("Europe/Moscow"));
        assertTrue(tablet.sync("Tab", "test"));
        assertEquals(Long.valueOf(T0 + 3_600_000), tablet.person.snoozedUntil("hub:" + BOT + ".notes", T0));
        assertEquals(1, tablet.person.lessLevel("widget:coffee/buy"));
        // The phone ends the snooze; the plugin leaves cleared targets out of reads, and the tablet clears it too.
        phone.engine.endSnooze(RelevanceEngine.Target.hub(BOT, "notes", "Notes", "s"));
        assertTrue(phone.sync("Pixel", "test"));
        plugin.person.getAsJsonObject("targets").remove("hub:" + BOT + ".notes");
        assertTrue(tablet.sync("Tab", "test"));
        assertNull(tablet.person.snoozedUntil("hub:" + BOT + ".notes", T0));
        // A choice about something that is not a plugin target stays on the device and never blocks the rest.
        phone.person.snooze("hub:not-a-bot.x", T0 + 1000);
        assertTrue(phone.sync.pushPerson());
        assertFalse(plugin.person.getAsJsonObject("targets").has("hub:not-a-bot.x"));
        // Counters: the phone's report carries them; the plugin lists them for the tablet.
        phone.store.recordSeen("coffee", "buy");
        clock.advance(RelevanceStore.COUNTERS_EVERY_MS);
        assertTrue(phone.sync("Pixel", "test"));
        JsonObject counters = plugin.reports.get(plugin.reports.size() - 1).getAsJsonObject("counters");
        JsonObject dev = new JsonObject();
        JsonObject id = new JsonObject();
        id.addProperty("id", "phone");
        id.addProperty("name", "Pixel");
        dev.add("device", id); // as GET /v1/relevance lists it
        dev.add("counters", counters);
        plugin.otherDevices.add(dev);
        assertTrue(tablet.sync("Tab", "test"));
        long seen = 0;
        for (Object o : tablet.store.events("coffee")) if ("shown".equals(((Map<?, ?>) o).get("type"))) seen++;
        assertEquals(1, seen);
    }

    @Test
    public void aPluginWithoutRelevanceTurnsSyncOffAndOfflineKeepsTheOutbox() {
        RelevanceAccount a = account("phone");
        a.pageEvent("coffee", null, "x", null);
        plugin.down = true;
        assertFalse(a.sync("Pixel", "test"));
        assertEquals(1, a.store.outbox().size()); // replayed later
        plugin.down = false;
        assertTrue(a.sync("Pixel", "test"));
        assertTrue(a.store.outbox().isEmpty());
        RelevanceAccount old = new RelevanceAccount(new FileStore.Memory(), "acc", "phone", clock, new PluginTransport() {
            @Override
            public Response request(String method, String path, byte[] body, int timeoutMs) {
                return new Response(404, Util.utf8("{\"message\":\"Not Found\"}"));
            }
        }, new AppCache(new FileStore.Memory(), "acc"), TimeZone.getDefault());
        assertFalse(old.sync("Pixel", "test"));
        assertTrue(old.sync.unsupported());
    }

    @Test
    public void webSocketEventsPullWhatChanged() {
        RelevanceAccount a = account("phone");
        plugin.remoteEvent("coffee", "ipad:9", T0, "brewed", null);
        JsonObject ev = new JsonObject();
        ev.addProperty("app", "coffee");
        ev.addProperty("kind", "events");
        assertTrue(a.handleEvent("custom_org.relaychat.browser_app_changed", ev));
        assertEquals(1, a.store.eventList("coffee").size());
        plugin.items("coffee").add("k", JsonParser.parseString("{\"value\":7,\"t\":1,\"device\":\"ipad\"}"));
        ev.addProperty("kind", "state");
        assertTrue(a.handleEvent("custom_org.relaychat.browser_app_changed", ev));
        assertEquals(7.0, a.store.state("coffee").get("k"));
        ev.addProperty("kind", "data");
        assertFalse(a.handleEvent("custom_org.relaychat.browser_app_changed", ev));
    }

    // ---------- the account and the apps cache ----------

    static byte[] snapshot(String app, String version, Map<String, String> files) {
        JsonObject o = new JsonObject();
        o.addProperty("id", version);
        o.addProperty("app", app);
        JsonObject f = new JsonObject();
        for (Map.Entry<String, String> en : files.entrySet()) f.addProperty(en.getKey(), Util.base64Encode(Util.utf8(en.getValue())));
        o.add("files", f);
        return Util.toBytes(o);
    }

    static final String RELAY_JSON = "{\"widgets\":[{\"id\":\"buy\",\"entry\":\"w.html\",\"sizes\":[\"s\",\"m\"]},{\"id\":\"log\",\"entry\":\"w.html\",\"sizes\":[\"s\"]}]}";
    /** buy: hidden for 3 days after buy-beans.done; else promoted at 95, size m. */
    static final String LOCK = "{\"v\":1,\"ir\":1,\"widgets\":{\"buy\":{\"hash\":\"x\",\"spec\":{\"v\":1,\"rules\":["
            + "{\"id\":\"stocked\",\"when\":[\"<\",[\"since\",\"buy-beans.done\"],259200000],\"do\":\"hide\",\"reason\":[\"Bought \",{\"ir\":[\"ago\",[\"since\",\"buy-beans.done\"]]},\" ago\"]}],"
            + "\"otherwise\":{\"id\":\"otherwise\",\"do\":\"show\",\"priority\":95,\"size\":\"m\",\"reason\":[\"Time to buy\"]}}}}}";

    @Test
    public void theLockComesWithTheHeadAndTheTabComposes() {
        AppCache cache = new AppCache(files, "acc");
        Map<String, String> vfiles = new LinkedHashMap<String, String>();
        vfiles.put("relay.json", RELAY_JSON);
        vfiles.put("w.html", "<p>");
        vfiles.put("relevance.lock.json", LOCK);
        cache.writeVersion("coffee", "v1", snapshot("coffee", "v1", vfiles), null);
        RelevanceAccount a = account("phone");
        a.onHead("coffee", "v1");
        List<GridItem> layout = Arrays.asList(GridItem.BROWSER, GridItem.app("notes"), GridItem.widget("coffee", "log", AppManifest.Size.S),
                GridItem.widget("coffee", "buy", AppManifest.Size.S));
        Map<String, List<AppManifest.Widget>> widgets = new HashMap<String, List<AppManifest.Widget>>();
        widgets.put("coffee", cache.readVersion("coffee", "v1").manifest().widgets);
        RelevanceAccount.AppsTab tab = a.composeApps(layout, null, null, widgets, false);
        // Promoted to the front after the Browser, at the verdict's size.
        assertEquals("browser", RelevanceAccount.key(tab.items.get(0)));
        assertEquals("widget:coffee/buy", RelevanceAccount.key(tab.items.get(1)));
        assertEquals(AppManifest.Size.M, tab.sizes.get("widget:coffee/buy"));
        assertTrue(tab.tiles.get("widget:coffee/buy").promoted);
        // The person buys: the tile leaves for "Hidden for now" with its reason and return date.
        a.pageEvent("coffee", "buy", "buy-beans.done", null);
        tab = a.composeApps(layout, null, null, widgets, false);
        assertEquals(3, tab.items.size());
        assertEquals("widget:coffee/buy", tab.hidden.get(0).key);
        assertEquals("Bought 1 min ago", tab.hidden.get(0).reason);
        assertEquals(Long.valueOf(T0 + 259_200_000L + 1), tab.hidden.get(0).until);
        // The debug remote walks three days on: it is back.
        a.setNow(T0 + 259_200_001L);
        tab = a.composeApps(layout, null, null, widgets, false);
        assertTrue(tab.hidden.isEmpty());
        // Always Show beats the rule.
        a.setNow(0);
        a.person.pin("apps", "widget:coffee/buy");
        tab = a.composeApps(layout, null, null, widgets, false);
        assertTrue(tab.hidden.isEmpty());
        assertTrue(tab.tiles.get("widget:coffee/buy").pinned);
        // Suggestions on top off: no promotion.
        a.person.unpin("apps", "widget:coffee/buy");
        a.setNow(T0 + 259_200_001L);
        a.setSuggestionsOnTop(false);
        tab = a.composeApps(layout, null, null, widgets, false);
        assertEquals("widget:coffee/buy", RelevanceAccount.key(tab.items.get(3)));
        // A head without a lock: no specs.
        vfiles.remove("relevance.lock.json");
        cache.writeVersion("coffee", "v2", snapshot("coffee", "v2", vfiles), "v1");
        a.onHead("coffee", "v2");
        assertEquals("none", a.engine.verdict(RelevanceEngine.Target.widget("coffee", "buy", "b", "B", "s"), "apps").by);
    }

    @Test
    public void explainAndTheWidgetsRelevanceForThePage() {
        AppCache cache = new AppCache(files, "acc");
        Map<String, String> vfiles = new LinkedHashMap<String, String>();
        vfiles.put("relay.json", RELAY_JSON);
        vfiles.put("relevance.lock.json", LOCK);
        cache.writeVersion("coffee", "v1", snapshot("coffee", "v1", vfiles), null);
        RelevanceAccount a = account("phone");
        a.onHead("coffee", "v1");
        JsonObject r = a.widgetRelevance("coffee", "buy", "apps");
        assertTrue(r.get("show").getAsBoolean());
        assertEquals("otherwise", r.get("face").getAsString());
        JsonObject x = a.explain("widget:coffee/buy", "apps");
        assertEquals("otherwise", x.getAsJsonObject("verdict").get("rule").getAsString());
        assertTrue(a.explain("nonsense", null).has("error"));
        assertTrue(a.debugState().has("report"));
    }
}
