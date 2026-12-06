package org.relaychat.agent.relevance;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import org.relaychat.agent.apps.AppCache;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.wire.PluginTransport;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The device halves of relevance_explain, relevance_snapshot and widget_snapshot's face (SPEC.md §8, design P5). */
public class RelevanceVerifyTest {
    static final long T0 = RelevanceSyncTest.T0;
    static final String BOT = "botaaaaaaaaaaaaaaaaaaaaaaa";
    static final String OTHER = "botbbbbbbbbbbbbbbbbbbbbbbb";
    final ManualClock clock = new ManualClock(T0);
    final FileStore.Memory files = new FileStore.Memory();
    final AppCache cache = new AppCache(files, "acc");
    final PluginTransport offline = new PluginTransport() {
        @Override
        public Response request(String method, String path, byte[] body, int timeoutMs) {
            return null;
        }
    };

    RelevanceAccount account() {
        Map<String, String> vfiles = new LinkedHashMap<String, String>();
        vfiles.put("relay.json", RelevanceSyncTest.RELAY_JSON);
        vfiles.put("relevance.lock.json", RelevanceSyncTest.LOCK);
        vfiles.put("w.html", "<p>");
        cache.writeVersion("coffee", "v1", RelevanceSyncTest.snapshot("coffee", "v1", vfiles), null);
        Map<String, String> other = new LinkedHashMap<String, String>();
        other.put("relay.json", "{\"widgets\":[{\"id\":\"today\",\"entry\":\"w.html\",\"sizes\":[\"s\"]}]}");
        other.put("w.html", "<p>");
        cache.writeVersion("water", "v1", RelevanceSyncTest.snapshot("water", "v1", other), null);
        RelevanceAccount a = new RelevanceAccount(files, "acc", "phone", clock, offline, cache, TimeZone.getTimeZone("Europe/Moscow"));
        a.onHead("coffee", "v1");
        a.onHead("water", "v1");
        return a;
    }

    RelevanceAccount.Surfaces surfaces() {
        RelevanceAccount.Surfaces s = new RelevanceAccount.Surfaces();
        s.layout = Arrays.asList(GridItem.BROWSER, GridItem.widget("water", "today", AppManifest.Size.S), GridItem.app("water"),
                GridItem.widget("coffee", "buy", AppManifest.Size.S), GridItem.widget("coffee", "log", AppManifest.Size.S));
        s.bots.put("coffee", BOT);
        s.bots.put("water", OTHER);
        s.names.put("coffee", "Beans");
        s.names.put("water", "Water");
        s.widgets.put("coffee", cache.readVersion("coffee", "v1").manifest().widgets);
        s.widgets.put("water", cache.readVersion("water", "v1").manifest().widgets);
        s.hub.add(new RelevanceAccount.HubEntry(BOT, "rain", "Rain", Arrays.asList("s", "m"), "s", null));
        s.hub.add(new RelevanceAccount.HubEntry(OTHER, "notes", "Notes", Arrays.asList("s"), "s", null));
        s.device.addProperty("id", "phone");
        s.device.addProperty("form", "phone");
        s.device.addProperty("platform", "android");
        s.device.addProperty("tz", "Europe/Moscow");
        return s;
    }

    static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    /** Nothing a verification command does reaches the log, the state, the outbox, the counters or the report. */
    static String footprint(RelevanceAccount a) {
        return a.store.eventList("coffee").size() + "|" + a.store.outbox().size() + "|" + a.store.state("coffee") + "|"
                + a.store.countersDue() + "|" + Util.toJson(a.engine.deviceReport(null)) + "|" + a.engine.watched("apps").size();
    }

    @Test
    public void explainTracesTheRulesAtAWhenWithAHypotheticalPurchase() {
        RelevanceAccount a = account();
        String before = footprint(a);
        JsonObject o = a.explainCommand(args("{\"target\":\"widget:coffee/buy\",\"bot\":\"" + BOT + "\",\"at\":" + (T0 + 60_000)
                + ",\"with\":{\"events\":[{\"app\":\"coffee\",\"type\":\"buy-beans.done\",\"widget\":\"buy\",\"at\":" + T0 + "}],"
                + "\"state\":[{\"app\":\"coffee\",\"key\":\"list_count\",\"value\":6}]}}"), surfaces());
        assertTrue(o.toString(), o.get("ok").getAsBoolean());
        assertEquals("apps", o.get("surface").getAsString());
        assertEquals("x", o.get("spec").getAsString()); // the lock entry's hash
        JsonObject v = o.getAsJsonObject("verdict");
        assertFalse(v.get("show").getAsBoolean());
        assertEquals("stocked", v.get("rule").getAsString());
        assertEquals("Bought 1 min ago", v.get("reason").getAsString());
        JsonArray rules = o.getAsJsonArray("rules");
        assertEquals("stocked", rules.get(0).getAsJsonObject().get("rule").getAsString());
        assertTrue(rules.get(0).getAsJsonObject().get("matched").getAsBoolean());
        assertEquals("hide", rules.get(0).getAsJsonObject().get("do").getAsString());
        assertEquals(T0 + 259_200_001L, rules.get(0).getAsJsonObject().get("until").getAsLong());
        JsonObject in = o.getAsJsonObject("inputs");
        assertEquals(1, in.get("events").getAsInt());
        assertEquals("buy-beans.done", in.getAsJsonArray("last_events").get(0).getAsJsonObject().get("type").getAsString());
        assertEquals(6, in.getAsJsonObject("state").get("list_count").getAsInt());
        assertFalse(o.has("composition")); // hidden at that instant
        assertEquals(1, o.getAsJsonObject("engine").get("ir").getAsInt());
        assertEquals(before, footprint(a));
        // The same target now, without with: shown, promoted at the front after the Browser.
        JsonObject now = a.explainCommand(args("{\"target\":\"widget:coffee/buy\",\"bot\":\"" + BOT + "\"}"), surfaces());
        assertTrue(now.getAsJsonObject("verdict").get("show").getAsBoolean());
        assertEquals("promoted", now.getAsJsonObject("composition").get("section").getAsString());
        assertEquals(1, now.getAsJsonObject("composition").get("position").getAsInt());
        assertEquals(before, footprint(a));
    }

    @Test
    public void explainRefusesWhatItCannotRead() {
        RelevanceAccount a = account();
        assertEquals("bad_args", a.explainCommand(args("{\"target\":\"nonsense\"}"), surfaces()).get("error").getAsString());
        assertEquals("bad_args", a.explainCommand(args("{\"target\":\"widget:coffee/buy\",\"surface\":\"chat\"}"), surfaces()).get("error").getAsString());
        assertEquals("bad_args", a.explainCommand(args("{\"target\":\"widget:coffee/buy\",\"at\":\"tomorrow\"}"), surfaces()).get("error").getAsString());
        assertEquals("bad_args", a.explainCommand(args("{\"target\":\"widget:coffee/buy\",\"with\":{\"events\":7}}"), surfaces()).get("error").getAsString());
        assertEquals("not_found", a.explainCommand(args("{\"target\":\"widget:nope/x\"}"), surfaces()).get("error").getAsString());
        // A widget without a spec: "none", no rules.
        JsonObject log = a.explainCommand(args("{\"target\":\"widget:coffee/log\",\"bot\":\"" + BOT + "\"}"), surfaces());
        assertEquals("none", log.get("spec").getAsString());
        assertEquals(0, log.getAsJsonArray("rules").size());
    }

    @Test
    public void theSnapshotDrawsOnlyTheAskingBotsTilesAndListsOnlyItsTargets() throws Exception {
        RelevanceAccount a = account();
        String before = footprint(a);
        RelevanceAccount.Snapshot shot = a.snapshotCommand(args("{\"surface\":\"apps\",\"bot\":\"" + BOT + "\",\"at\":" + (T0 + 60_000)
                + ",\"with\":{\"events\":[{\"app\":\"coffee\",\"type\":\"buy-beans.done\",\"at\":" + T0 + "}]}}"), surfaces());
        JsonObject r = shot.report;
        assertEquals("phone", r.get("rendered_on").getAsString());
        JsonArray tiles = r.getAsJsonArray("tiles");
        // Browser (placeholder), water's widget and icon (placeholders), coffee/log (mine); coffee/buy hidden.
        assertEquals(4, tiles.size());
        assertFalse(tiles.get(0).getAsJsonObject().get("mine").getAsBoolean());
        assertTrue(tiles.get(0).getAsJsonObject().get("target").isJsonNull());
        JsonObject log = tiles.get(3).getAsJsonObject();
        assertEquals("widget:coffee/log", log.get("target").getAsString());
        assertTrue(log.get("mine").getAsBoolean());
        assertEquals("normal", log.get("section").getAsString());
        assertEquals("widget:coffee/buy", r.getAsJsonArray("hidden").get(0).getAsJsonObject().get("target").getAsString());
        for (Map.Entry<String, JsonElement> en : r.getAsJsonObject("verdicts").entrySet()) assertTrue(en.getKey().startsWith("widget:coffee/") || en.getKey().equals("app:coffee"));
        assertFalse(r.getAsJsonObject("verdicts").has("widget:water/today"));
        assertEquals(4, shot.draw.size());
        assertNull(shot.draw.get(0).verdict); // another's tile: nothing of it is drawn
        assertEquals(before, footprint(a));
        // Now (no purchase): the buy widget is promoted, at its verdict's size.
        r = a.snapshotCommand(args("{\"surface\":\"apps\",\"bot\":\"" + BOT + "\"}"), surfaces()).report;
        JsonObject buy = r.getAsJsonArray("tiles").get(1).getAsJsonObject();
        assertEquals("widget:coffee/buy", buy.get("target").getAsString());
        assertTrue(buy.get("promoted").getAsBoolean());
        assertEquals("m", buy.get("size").getAsString());
    }

    @Test
    public void theHubSnapshotHasUnitsMoreAndTheBotsScene() throws Exception {
        RelevanceAccount a = account();
        a.engine.setHubWidget(BOT, "rain", JsonParser.parseString("{\"v\":1,\"rules\":[{\"id\":\"wet\",\"when\":[\">=\",[\"get\",[\"var\",\"data\"],\"p\"],0.6],"
                + "\"priority\":84,\"size\":\"m\",\"reason\":[\"Rain soon\"]}],\"otherwise\":{\"id\":\"otherwise\",\"do\":\"hide\",\"reason\":[\"Dry\"]}}"),
                JsonParser.parseString("{\"p\":0.1}"), T0);
        a.engine.setHubWidget(OTHER, "notes", null, null, T0);
        a.engine.setScenes(BOT, JsonParser.parseString("{\"v\":1,\"scenes\":[{\"id\":\"wet\",\"name\":\"Wet day\",\"when\":[\">=\",[\"get\",[\"get\",[\"var\",\"data\"],\"rain\"],\"p\"],0.6],"
                + "\"priority\":80,\"slots\":[{\"widget\":\"rain\",\"size\":\"m\"}]}],\"otherwise\":{\"slots\":\"all\"}}"));
        RelevanceAccount.Snapshot dry = a.snapshotCommand(args("{\"surface\":\"hub\",\"bot\":\"" + BOT + "\"}"), surfaces());
        assertEquals("Dry", dry.report.getAsJsonArray("hidden").get(0).getAsJsonObject().get("reason").getAsString());
        assertTrue(dry.report.get("scene").isJsonNull());
        // With hypothetical rain: shown at m with the scene active; the other bot's tile is a placeholder.
        RelevanceAccount.Snapshot wet = a.snapshotCommand(args("{\"surface\":\"hub\",\"bot\":\"" + BOT + "\",\"with\":{\"data\":[{\"hub\":\"rain\",\"value\":{\"p\":0.9}}]}}"), surfaces());
        JsonObject r = wet.report;
        assertEquals("Wet day", r.getAsJsonObject("scene").get("name").getAsString());
        JsonObject first = r.getAsJsonArray("tiles").get(0).getAsJsonObject();
        assertEquals("hub:" + BOT + ".rain", first.get("target").getAsString());
        assertEquals("m", first.get("size").getAsString());
        assertFalse(r.getAsJsonArray("tiles").get(1).getAsJsonObject().get("mine").getAsBoolean());
        assertEquals(6, r.getAsJsonObject("units").get("capacity").getAsInt());
        assertEquals(3, r.getAsJsonObject("units").get("used").getAsInt());
        assertEquals(0, r.getAsJsonArray("more").size());
        // The real Hub data is untouched.
        assertEquals("Dry", a.snapshotCommand(args("{\"surface\":\"hub\",\"bot\":\"" + BOT + "\"}"), surfaces()).report
                .getAsJsonArray("hidden").get(0).getAsJsonObject().get("reason").getAsString());
    }

    @Test
    public void aFaceRendersTheRuleNamedSoEvaluatedNow() {
        RelevanceAccount a = account();
        JsonObject f = a.faceRelevance("coffee", "buy", "stocked");
        assertEquals("stocked", f.get("face").getAsString());
        assertEquals("face", f.get("by").getAsString());
        assertTrue(f.get("show").getAsBoolean());
        assertEquals("Bought ? ago", f.get("reason").getAsString()); // no purchase yet: since() is null
        JsonObject other = a.faceRelevance("coffee", "buy", "otherwise");
        assertEquals(95, other.get("priority").getAsInt());
        assertEquals("m", other.get("size").getAsString());
        assertNull(a.faceRelevance("coffee", "buy", "nope"));
        assertNull(a.faceRelevance("coffee", "log", "stocked"));
    }

    @Test
    public void lookingAheadForgetsNoChoiceOfThePerson() {
        RelevanceAccount a = account();
        a.person.showNow("widget:coffee/buy");
        a.person.snooze("widget:coffee/log", T0 + 3_600_000L);
        String before = footprint(a);
        long dayLater = T0 + 86_400_000L * 2;
        JsonObject o = a.explainCommand(args("{\"target\":\"widget:coffee/buy\",\"bot\":\"" + BOT + "\",\"at\":" + dayLater + "}"), surfaces());
        assertTrue(o.get("person").getAsJsonObject().get("shown_now_until").isJsonNull());
        assertTrue(o.get("person").getAsJsonObject().get("snoozed_until").isJsonNull());
        assertEquals(before, footprint(a));
        assertTrue(a.person.shownNowEnd("widget:coffee/buy", T0) != null);
        assertEquals(Long.valueOf(T0 + 3_600_000L), a.person.snoozedUntil("widget:coffee/log", T0));
        // An explain for another bot's target is refused on the device too.
        assertEquals("not_found", a.explainCommand(args("{\"target\":\"widget:water/today\",\"bot\":\"" + BOT + "\"}"), surfaces()).get("error").getAsString());
    }

    /** Hidden for now's return instant: the first re-check that really shows the tile (not the re-check itself). */
    @Test
    public void backAtIsTheInstantTheTileReallyReturns() {
        RelevanceAccount a = account();
        RelevanceAccount.Surfaces s = surfaces();
        a.pageEvent("coffee", "buy", "buy-beans.done", null);
        a.person.snooze("widget:coffee/log", T0 + 3_600_000L);
        RelevanceAccount.AppsTab tab = a.composeApps(s.layout, s.bots, s.names, s.widgets, false);
        // Bought now: hidden by the rule for three days; back when since() crosses 3 d.
        assertEquals(Long.valueOf(T0 + 259_200_001L), tab.backAt.get("widget:coffee/buy"));
        // A snooze of a widget without a spec: back when the snooze ends.
        assertEquals(Long.valueOf(T0 + 3_600_000L), tab.backAt.get("widget:coffee/log"));
        // Snoozed for an hour while the rule hides it for three days: the hour is only a re-check.
        a.person.snooze("widget:coffee/buy", T0 + 3_600_000L);
        tab = a.composeApps(s.layout, s.bots, s.names, s.widgets, false);
        RelevanceCompose.Hidden buy = null;
        for (RelevanceCompose.Hidden h : tab.hidden) if (h.key.equals("widget:coffee/buy")) buy = h;
        assertEquals(Long.valueOf(T0 + 3_600_000L), buy.until);
        assertEquals(Long.valueOf(T0 + 259_200_001L), tab.backAt.get("widget:coffee/buy"));
    }

    @Test
    public void noBackWhenNoTimeBringsItBack() {
        RelevanceAccount a = account();
        RelevanceEngine.Target t = RelevanceEngine.Target.widget("coffee", "buy", BOT, "Beans", "s");
        // Hidden by a snooze that ends while the rule still hides it past the 30-day horizon: null.
        java.util.List<RelevanceEngine.Target> batch = java.util.Collections.singletonList(t);
        assertNull(a.engine.backAt(batch, t.key, "apps", null, T0));
        assertNull(a.engine.backAt(batch, t.key, "apps", T0 - 1, T0));
    }
}
