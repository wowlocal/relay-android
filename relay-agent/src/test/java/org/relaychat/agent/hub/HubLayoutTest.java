package org.relaychat.agent.hub;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The Hub's local layout (docs relay-nav-activity-hub.md §5.3): new on top, the moved order, relevance order only for
 * unmoved widgets, hidden by relevance, size overrides, expiry, stale, muted, forget, persistence. Also the widget and
 * link models.
 */
public class HubLayoutTest {
    static final String PATH = "relay-hub/acc/layout.json";
    static final long T0 = 1_700_000_000_000L;

    final FileStore.Memory files = new FileStore.Memory();
    final ManualClock clock = new ManualClock(T0);

    HubLayout layout() {
        return new HubLayout(files, PATH, clock);
    }

    static HubWidget widget(String bot, String slug, long createdAt) {
        return HubWidget.fromJson(FakeHubPlugin.view(bot, slug, slug.toUpperCase(), createdAt));
    }

    static HubWidget widget(JsonObject view) {
        HubWidget w = HubWidget.fromJson(view);
        assertNotNull(w);
        return w;
    }

    static List<String> ids(List<HubLayout.Tile> tiles) {
        List<String> out = new ArrayList<String>();
        for (HubLayout.Tile t : tiles) out.add(t.widget.id);
        return out;
    }

    static WidgetRelevance scores(final Map<String, Double> scores, final String... hidden) {
        return new WidgetRelevance() {
            @Override
            public Verdict judge(HubWidget w, long nowMs) {
                if (Arrays.asList(hidden).contains(w.id)) return new Verdict(false, null, null, "hidden");
                return new Verdict(true, scores.get(w.id), null, null);
            }
        };
    }

    // MARK: order

    @Test
    public void beforeAnyMoveNewestCreatedFirst() {
        HubLayout l = layout();
        List<HubWidget> ws = Arrays.asList(widget("b1", "a", 10), widget("b1", "b", 30), widget("b2", "c", 20));
        assertEquals(Arrays.asList("b1.b", "b2.c", "b1.a"), ids(l.arrange(ws, T0, WidgetRelevance.DEFAULT)));
        assertEquals(T0, l.firstSeen("b1.a"));
    }

    @Test
    public void newWidgetsGoOnTopOfMovedOnes() {
        HubLayout l = layout();
        List<HubWidget> ws = new ArrayList<HubWidget>(Arrays.asList(widget("b1", "a", 10), widget("b1", "b", 30), widget("b1", "c", 20)));
        l.arrange(ws, T0, null);
        clock.advance(1000);
        l.moveToTop("b1.a");
        List<HubLayout.Tile> tiles = l.arrange(ws, clock.wallMs(), null);
        assertEquals(Arrays.asList("b1.a", "b1.b", "b1.c"), ids(tiles));
        assertTrue(tiles.get(0).moved);
        assertFalse(tiles.get(1).moved);
        // A new widget, even an older created_at, goes on top of the moved one.
        clock.advance(1000);
        ws.add(widget("b2", "d", 5));
        assertEquals(Arrays.asList("b2.d", "b1.a", "b1.b", "b1.c"), ids(l.arrange(ws, clock.wallMs(), null)));
        // It stays there (until the next move).
        clock.advance(1000);
        assertEquals(Arrays.asList("b2.d", "b1.a", "b1.b", "b1.c"), ids(l.arrange(ws, clock.wallMs(), null)));
        // After a move, it is an ordinary unmoved widget below the moved ones.
        clock.advance(1000);
        l.moveToTop("b1.c");
        assertEquals(Arrays.asList("b1.c", "b1.a", "b1.b", "b2.d"), ids(l.arrange(ws, clock.wallMs(), null)));
    }

    @Test
    public void movedOrderIsMoveToTopOrder() {
        HubLayout l = layout();
        List<HubWidget> ws = Arrays.asList(widget("b", "a", 1), widget("b", "b", 2), widget("b", "c", 3));
        l.arrange(ws, T0, null);
        clock.advance(10);
        l.moveToTop("b.a");
        l.moveToTop("b.b");
        l.moveToTop("b.a");
        assertEquals(Arrays.asList("b.a", "b.b"), l.order());
        assertEquals(Arrays.asList("b.a", "b.b", "b.c"), ids(l.arrange(ws, clock.wallMs(), null)));
        // A moved id that is not in the list is skipped (and kept).
        assertEquals(Arrays.asList("b.b", "b.c"), ids(l.arrange(Arrays.asList(ws.get(1), ws.get(2)), clock.wallMs(), null)));
        assertEquals(Arrays.asList("b.a", "b.b"), l.order());
    }

    @Test
    public void relevanceOrdersOnlyUnmovedWidgets() {
        HubLayout l = layout();
        List<HubWidget> ws = Arrays.asList(widget("b", "a", 1), widget("b", "b", 2), widget("b", "c", 3), widget("b", "d", 4));
        Map<String, Double> s = new HashMap<String, Double>();
        s.put("b.a", 0.9);
        s.put("b.b", 0.1);
        s.put("b.c", 0.5);
        // b.d has no score: after the scored ones.
        assertEquals(Arrays.asList("b.a", "b.c", "b.b", "b.d"), ids(l.arrange(ws, T0, scores(s))));
        clock.advance(100);
        l.moveToTop("b.b");
        List<HubLayout.Tile> tiles = l.arrange(ws, clock.wallMs(), scores(s));
        // The moved one keeps its place whatever its score; the rest follow by score.
        assertEquals(Arrays.asList("b.b", "b.a", "b.c", "b.d"), ids(tiles));
        assertEquals(0.1, tiles.get(0).score, 0);
        assertNull(tiles.get(3).score);
    }

    @Test
    public void equalScoresFallBackToNewestThenId() {
        HubLayout l = layout();
        List<HubWidget> ws = Arrays.asList(widget("b", "x", 5), widget("b", "y", 5), widget("b", "z", 9));
        assertEquals(Arrays.asList("b.z", "b.x", "b.y"), ids(l.arrange(ws, T0, null)));
    }

    @Test
    public void hiddenByRelevanceIsSkippedAndNotYetKnown() {
        HubLayout l = layout();
        List<HubWidget> ws = Arrays.asList(widget("b", "a", 1), widget("b", "b", 2));
        assertEquals(Arrays.asList("b.a"), ids(l.arrange(ws, T0, scores(new HashMap<String, Double>(), "b.b"))));
        assertEquals(0, l.firstSeen("b.b"));
        clock.advance(10);
        l.moveToTop("b.a");
        clock.advance(10);
        // Shown later: it counts as new then.
        assertEquals(Arrays.asList("b.b", "b.a"), ids(l.arrange(ws, clock.wallMs(), null)));
    }

    // MARK: sizes

    @Test
    public void sizeOverrideOnlyWhenTheBotAllowsIt() {
        HubLayout l = layout();
        JsonObject both = FakeHubPlugin.view("b", "both", "Both", 1);
        JsonObject onlySmall = FakeHubPlugin.view("b", "small", "Small", 2);
        JsonArray s = new JsonArray();
        s.add("s");
        onlySmall.add("sizes", s);
        List<HubWidget> ws = Arrays.asList(widget(both), widget(onlySmall));
        l.setSize("b.both", "m");
        l.setSize("b.small", "m");
        l.setSize("b.small", "xl"); // ignored
        assertEquals("m", l.sizeOverride("b.small"));
        Map<String, String> sizes = sizesOf(l.arrange(ws, T0, null));
        assertEquals("m", sizes.get("b.both"));
        assertEquals("s", sizes.get("b.small"));
        // The bot allows it later: the kept override applies.
        onlySmall.get("sizes").getAsJsonArray().add("m");
        assertEquals("m", sizesOf(l.arrange(Arrays.asList(widget(onlySmall)), T0, null)).get("b.small"));
        // Back to the bot's size.
        l.setSize("b.both", null);
        assertNull(l.sizeOverride("b.both"));
        assertEquals("s", sizesOf(l.arrange(ws, T0, null)).get("b.both"));
    }

    static Map<String, String> sizesOf(List<HubLayout.Tile> tiles) {
        Map<String, String> out = new HashMap<String, String>();
        for (HubLayout.Tile t : tiles) out.put(t.widget.id, t.size);
        return out;
    }

    @Test
    public void aBotsReplaceKeepsPositionAndSize() {
        HubLayout l = layout();
        List<HubWidget> ws = Arrays.asList(widget("b", "a", 1), widget("b", "b", 2));
        l.arrange(ws, T0, null);
        clock.advance(10);
        l.moveToTop("b.a");
        l.setSize("b.a", "m");
        // The replace: same id, new title, bot's size s, a newer created_at would not matter.
        JsonObject replaced = FakeHubPlugin.view("b", "a", "Replaced", 100);
        List<HubLayout.Tile> tiles = l.arrange(Arrays.asList(widget(replaced), ws.get(1)), clock.wallMs(), null);
        assertEquals(Arrays.asList("b.a", "b.b"), ids(tiles));
        assertEquals("m", tiles.get(0).size);
        assertEquals("Replaced", tiles.get(0).widget.title);
    }

    // MARK: ends

    @Test
    public void expiredWidgetsAreSkipped() {
        HubLayout l = layout();
        JsonObject v = FakeHubPlugin.view("b", "e", "Ends", 1);
        v.addProperty("expires_at", T0 + 5000);
        HubWidget w = widget(v);
        assertFalse(w.expired(T0 + 4999));
        assertTrue(w.expired(T0 + 5000));
        assertEquals(1, l.arrange(Arrays.asList(w), T0 + 4999, null).size());
        assertEquals(0, l.arrange(Arrays.asList(w), T0 + 5000, null).size());
    }

    @Test
    public void staleTilesAreMarked() {
        HubLayout l = layout();
        JsonObject v = FakeHubPlugin.view("b", "s", "Stale", 1);
        v.addProperty("updated_at", T0);
        v.addProperty("stale_after", 60);
        HubWidget w = widget(v);
        assertFalse(l.arrange(Arrays.asList(w), T0 + 60_000, null).get(0).stale);
        assertTrue(l.arrange(Arrays.asList(w), T0 + 60_001, null).get(0).stale);
        // No stale_after: never stale.
        assertFalse(widget("b", "n", 1).stale(Long.MAX_VALUE / 2));
    }

    @Test
    public void mutedWidgetsAreSkipped() {
        HubLayout l = layout();
        JsonObject v = FakeHubPlugin.view("b", "m", "Muted", 1);
        v.addProperty("muted", true);
        List<HubWidget> ws = Arrays.asList(widget(v), widget("c", "x", 2));
        assertEquals(Arrays.asList("c.x"), ids(l.arrange(ws, T0, null)));
        assertFalse(HubLayout.shown(widget(v), T0, null));
        assertTrue(HubLayout.shown(widget(v).withMuted(false), T0, null));
    }

    // MARK: forget, persistence

    @Test
    public void forgetDropsEverything() {
        HubLayout l = layout();
        List<HubWidget> ws = Arrays.asList(widget("b", "a", 1));
        l.arrange(ws, T0, null);
        l.moveToTop("b.a");
        l.setSize("b.a", "m");
        l.forget("b.a");
        assertEquals(new ArrayList<String>(), l.order());
        assertNull(l.sizeOverride("b.a"));
        assertEquals(0, l.firstSeen("b.a"));
        JsonObject saved = Util.parseObject(files.read(PATH));
        assertEquals(0, saved.getAsJsonArray("order").size());
        assertEquals(0, saved.getAsJsonObject("known").size());
    }

    @Test
    public void persistenceRoundTrip() {
        HubLayout l = layout();
        List<HubWidget> ws = Arrays.asList(widget("b", "a", 1), widget("b", "b", 2), widget("b", "c", 3));
        l.arrange(ws, T0, null);
        clock.advance(50);
        l.moveToTop("b.a");
        l.setSize("b.b", "m");
        HubLayout again = layout();
        assertEquals(Util.toJson(l.toJson()), Util.toJson(again.toJson()));
        assertEquals(Arrays.asList("b.a"), again.order());
        assertEquals("m", again.sizeOverride("b.b"));
        assertEquals(T0 + 50, again.lastMoveAt());
        assertEquals(T0, again.firstSeen("b.c"));
        assertEquals(ids(l.arrange(ws, clock.wallMs(), null)), ids(again.arrange(ws, clock.wallMs(), null)));
    }

    @Test
    public void savesOnlyOnChange() {
        HubLayout l = layout();
        List<HubWidget> ws = Arrays.asList(widget("b", "a", 1));
        l.arrange(ws, T0, null);
        int writes = files.writes;
        l.arrange(ws, T0 + 1, null);
        l.setSize("b.a", null);
        l.forget("b.zzz");
        assertEquals(writes, files.writes);
    }

    @Test
    public void corruptOrMissingFileIsEmpty() {
        assertEquals(0, layout().order().size());
        files.write(PATH, Util.utf8("{not json"));
        HubLayout l = layout();
        assertEquals(0, l.order().size());
        assertEquals(0, l.lastMoveAt());
        files.write(PATH, Util.utf8("{\"order\": \"x\", \"sizes\": [1], \"known\": {\"a\": \"no\"}, \"lastMoveAt\": \"x\"}"));
        l = layout();
        assertEquals(0, l.order().size());
        assertEquals(0, l.firstSeen("a"));
        // Usable after: it saves a clean file.
        l.moveToTop("b.a");
        assertEquals(Arrays.asList("b.a"), layout().order());
    }

    // MARK: the widget and link models

    @Test
    public void widgetRoundTripsAndTolerates() {
        String raw = "{\"id\":\"bot1.weather\",\"bot\":\"bot1\",\"bot_username\":\"wx\",\"bot_display_name\":\"\",\"channel_id\":\"c\","
                + "\"slug\":\"weather\",\"title\":\"Weather\",\"size\":\"m\",\"sizes\":[\"m\",\"s\",\"l\",3],"
                + "\"link\":{\"app\":\"wx-app\",\"path\":\"/today\"},\"data\":{\"t\":3},\"data_rev\":4,\"html_rev\":2,"
                + "\"created_at\":10,\"updated_at\":20,\"template\":\"stat\",\"fields\":{\"value\":3},\"stale_after\":600,"
                + "\"expires_at\":99,\"relevance\":{\"topic\":\"weather\"},\"muted\":true}";
        HubWidget w = HubWidget.fromJson(JsonParser.parseString(raw).getAsJsonObject());
        assertNotNull(w);
        assertEquals("m", w.size);
        assertEquals(Arrays.asList("m", "s"), w.sizes);
        assertEquals("app", w.link.kind);
        assertEquals("/today", w.link.path);
        assertEquals("wx", w.botName());
        assertEquals(4, w.dataRev);
        assertEquals(600, w.staleAfter);
        assertTrue(w.muted);
        assertEquals("weather", w.relevance.getAsJsonObject().get("topic").getAsString());
        HubWidget back = HubWidget.fromJson(w.toJson());
        assertEquals(Util.toJson(w.toJson()), Util.toJson(back.toJson()));

        // Wrong types read as absent; required ids.
        HubWidget loose = HubWidget.fromJson(JsonParser.parseString(
                "{\"id\":\"b.x\",\"bot\":\"b\",\"slug\":\"x\",\"size\":5,\"sizes\":\"m\",\"link\":\"x\",\"data_rev\":\"7\",\"fields\":[1],\"title\":null}").getAsJsonObject());
        assertEquals("s", loose.size);
        assertEquals(Arrays.asList("s"), loose.sizes);
        assertTrue(loose.link.isChat());
        assertEquals(0, loose.dataRev);
        assertNull(loose.fields);
        assertNull(loose.template);
        assertTrue(loose.data.isJsonNull());
        assertEquals("", loose.title);
        assertEquals("Bot", loose.botName());
        assertNull(HubWidget.fromJson(JsonParser.parseString("{\"id\":\"b.x\",\"bot\":\"b\"}").getAsJsonObject()));
        assertNull(HubWidget.fromJson(JsonParser.parseString("{\"id\":1,\"bot\":\"b\",\"slug\":\"x\"}").getAsJsonObject()));
        // The size is always among the sizes.
        HubWidget wide = HubWidget.fromJson(JsonParser.parseString("{\"id\":\"b.x\",\"bot\":\"b\",\"slug\":\"x\",\"size\":\"m\",\"sizes\":[\"s\"]}").getAsJsonObject());
        assertEquals(Arrays.asList("m", "s"), wide.sizes);
        assertTrue(wide.resizable());
    }

    @Test
    public void withDataKeepsFieldsWhenNull() {
        JsonObject v = FakeHubPlugin.view("b", "a", "A", 1);
        v.addProperty("template", "stat");
        v.add("fields", JsonParser.parseString("{\"value\":1}"));
        HubWidget w = widget(v);
        HubWidget d = w.withData(JsonParser.parseString("{\"value\":2}"), null, 2, 1, 50);
        assertEquals(1, d.fields.get("value").getAsInt());
        assertEquals(2, d.data.getAsJsonObject().get("value").getAsInt());
        assertEquals(2, d.dataRev);
        assertEquals(50, d.updatedAt);
        HubWidget e = d.withData(null, JsonParser.parseString("{\"value\":3}").getAsJsonObject(), 3, 1, 60);
        assertTrue(e.data.isJsonNull());
        assertEquals(3, e.fields.get("value").getAsInt());
        assertTrue(w.withMuted(true).muted);
        assertEquals(w, w.withMuted(false));
    }

    @Test
    public void links() {
        assertEquals("chat", HubLink.fromJson(null).kind);
        assertEquals("chat", HubLink.fromJson(JsonParser.parseString("null")).kind);
        assertEquals("chat", HubLink.fromJson(JsonParser.parseString("{}")).kind);
        assertEquals("chat", HubLink.fromJson(JsonParser.parseString("{\"chat\":true}")).kind);
        HubLink post = HubLink.fromJson(JsonParser.parseString("{\"post\":\"p1\"}"));
        assertEquals("post", post.kind);
        assertEquals("p1", post.post);
        HubLink app = HubLink.fromJson(JsonParser.parseString("{\"app\":\"a\"}"));
        assertEquals("app", app.kind);
        assertNull(app.path);
        HubLink url = HubLink.fromJson(JsonParser.parseString("{\"url\":\"https://x.test/\"}"));
        assertEquals("url", url.kind);
        assertEquals("https://x.test/", url.url);
        for (HubLink l : Arrays.asList(HubLink.DEFAULT, post, app, url, HubLink.app("a", "/p"))) {
            assertEquals(l, HubLink.fromJson(l.toJson()));
        }
        assertEquals("{\"chat\":true}", Util.toJson(HubLink.DEFAULT.toJson()));
    }
}
