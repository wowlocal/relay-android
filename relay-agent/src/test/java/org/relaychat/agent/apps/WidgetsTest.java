package org.relaychat.agent.apps;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 7 (B7) core: the widget window and pool plan, the policies, the agent's widget reports and outcome (iOS's
 * wording), the snapshot metadata, the benchmark's matrices, test grid and frame pacing.
 */
public class WidgetsTest {
    private static WidgetKey k(String w, AppManifest.Size s) {
        return new WidgetKey("app", w, s);
    }

    private static WidgetKey k(String w) {
        return k(w, AppManifest.Size.S);
    }

    @Test
    public void aPictureMetaReadBackAtAFractionalDensityIsCurrent() {
        // A density of 2.625 (420 dpi) was read back as 2.0: every saved picture was stale at every drawer open.
        WidgetReports.SnapshotMeta written = new WidgetReports.SnapshotMeta("v1", "etag", 459, 459, 1L, WidgetReports.SnapshotMeta.REVISION, true, 2.625f);
        WidgetReports.SnapshotMeta read = WidgetReports.SnapshotMeta.fromJson(JsonParser.parseString(written.toJson().toString()).getAsJsonObject());
        assertEquals(2.625f, read.density, 0f);
        assertFalse(read.densityDiffers(2.625f));
        assertFalse(read.staleFor("v1", "etag"));
        assertFalse(read.sizeDiffers(459, 459));
        assertTrue(read.densityDiffers(2.0f));
        assertTrue(read.densityDiffers(3.5f));
        // Not recorded (an older picture): stale.
        JsonObject old = written.toJson();
        old.remove("density");
        assertTrue(WidgetReports.SnapshotMeta.fromJson(old).densityDiffers(2.625f));
    }

    /**
     * A picture older than 120 s is stale with the same head and data (iOS DrawerLiveWidgetTests.testOldPictureIsStale):
     * a clock moves with time alone (the owner's watch read 19:05 in the drawer at 21:00, 2026-12-21).
     */
    @Test
    public void anOldPictureIsStale() {
        long now = 1_800_000_000_000L;
        WidgetReports.SnapshotMeta fresh = new WidgetReports.SnapshotMeta("v1", "e", 459, 459, now - 30_000L, WidgetReports.SnapshotMeta.REVISION, true, 2f);
        WidgetReports.SnapshotMeta old = new WidgetReports.SnapshotMeta("v1", "e", 459, 459, now - WidgetReports.SnapshotMeta.PICTURE_MAX_AGE_MS - 5_000L, WidgetReports.SnapshotMeta.REVISION, true, 2f);
        WidgetReports.SnapshotMeta unknown = new WidgetReports.SnapshotMeta("v1", "e", 459, 459, 0L, WidgetReports.SnapshotMeta.REVISION, true, 2f);
        assertEquals(120_000L, WidgetReports.SnapshotMeta.PICTURE_MAX_AGE_MS);
        assertFalse(fresh.staleFor("v1", "e", now));
        assertTrue(old.staleFor("v1", "e", now));
        assertTrue(old.tooOld(now));
        assertFalse("a picture of unknown age is judged by head and data only", unknown.staleFor("v1", "e", now));
        assertTrue("a new head still counts", fresh.staleFor("v2", "e", now));
        // The age survives the meta file.
        WidgetReports.SnapshotMeta back = WidgetReports.SnapshotMeta.fromJson(JsonParser.parseString(old.toJson().toString()).getAsJsonObject());
        assertTrue(back.tooOld(now));
    }

    @Test
    public void aPictureInMemoryIsCurrentOnlyForTheAppsHeadAndData() {
        // 2026-12-08: the host's in-memory picture of the old head was handed to the launcher's peeks (and kept by the
        // tab's entry) after a bot's push; only one of the current head and data is.
        WidgetReports.SnapshotMeta v1 = new WidgetReports.SnapshotMeta("v1", "e1", 459, 459, 1L, WidgetReports.SnapshotMeta.REVISION, true, 2f);
        assertTrue(WidgetReports.SnapshotMeta.current(v1, "v1", "e1"));
        assertFalse("a new head", WidgetReports.SnapshotMeta.current(v1, "v2", "e1"));
        assertFalse("new data", WidgetReports.SnapshotMeta.current(v1, "v1", "e2"));
        assertFalse("no meta: unknown origin", WidgetReports.SnapshotMeta.current(null, "v1", "e1"));
        assertTrue("an app the device does not list", WidgetReports.SnapshotMeta.current(v1, null, null));
    }

    @Test
    public void headPicturesRenderOnlyWhatASurfaceShowsAndAreThrottled() {
        // Review of 2026-12-08: a new head or data rendered every off-screen widget of the app, on every change.
        WidgetKey shown = new WidgetKey("cart", "total", AppManifest.Size.M);
        WidgetKey live = new WidgetKey("cart", "items", AppManifest.Size.S);
        WidgetKey asked = new WidgetKey("cart", "peek", AppManifest.Size.M);
        WidgetKey other = new WidgetKey("water", "today", AppManifest.Size.S);
        List<WidgetKey> keys = HeadPictures.keys("cart", Arrays.asList(shown, live, other), Arrays.asList(asked, shown),
                new java.util.HashSet<WidgetKey>(Arrays.asList(live)));
        assertEquals(Arrays.asList(shown, asked), keys);
        assertTrue(HeadPictures.keys("cart", null, null, null).isEmpty());
        // Debounced, then at most one round every MIN_INTERVAL_MS (a trailing one takes the last change).
        assertEquals(HeadPictures.DEBOUNCE_MS, HeadPictures.delayMs(100_000, 0));
        assertEquals(HeadPictures.MIN_INTERVAL_MS - 2_000, HeadPictures.delayMs(102_000, 100_000));
        assertEquals(HeadPictures.DEBOUNCE_MS, HeadPictures.delayMs(130_000, 100_000));
    }

    @Test
    public void keysPrintAndParseAsIos() {
        WidgetKey key = new WidgetKey("water", "today", AppManifest.Size.M);
        assertEquals("water/today:m", key.toString());
        assertEquals(key, WidgetKey.parse("water/today:m"));
        assertEquals("water/today", key.widgetKey());
        assertNull(WidgetKey.parse("water:today"));
        assertEquals(key, WidgetKey.of(GridItem.widget("water", "today", AppManifest.Size.M)));
        assertNull(WidgetKey.of(GridItem.app("water")));
    }

    @Test
    public void windowIsTheViewportPlusHalfAScreenNearestFirst() {
        // Viewport 1000..2000 (height 1000): the band is 500..2500.
        List<WidgetPool.Tile> tiles = Arrays.asList(
                new WidgetPool.Tile(k("above-far"), 0, 400),        // out (ends before 500)
                new WidgetPool.Tile(k("above"), 600, 900),          // in, 100 above
                new WidgetPool.Tile(k("on1"), 1100, 1400),          // on screen
                new WidgetPool.Tile(k("on2"), 1900, 2200),          // on screen (partly)
                new WidgetPool.Tile(k("below"), 2300, 2600),        // in, 300 below
                new WidgetPool.Tile(k("below-far"), 2600, 2900));   // out (starts at the band's end)
        List<WidgetKey> w = WidgetPool.window(tiles, 1000, 2000);
        assertEquals(Arrays.asList(k("on1"), k("on2"), k("above"), k("below")), w);
    }

    private static Map<WidgetKey, WidgetPool.EntryState> entries(Object... spec) {
        Map<WidgetKey, WidgetPool.EntryState> out = new LinkedHashMap<WidgetKey, WidgetPool.EntryState>();
        for (int i = 0; i < spec.length; i += 2) out.put((WidgetKey) spec[i], (WidgetPool.EntryState) spec[i + 1]);
        return out;
    }

    private static WidgetPool.EntryState st(boolean page, boolean interactive, boolean needsSnapshot, long used) {
        return new WidgetPool.EntryState(page, interactive, needsSnapshot, used);
    }

    @Test
    public void planGivesEightLivePagesKeepsFourDetachedAndTearsDownTheRest() {
        List<WidgetKey> window = new ArrayList<WidgetKey>();
        Map<WidgetKey, WidgetPool.EntryState> e = new LinkedHashMap<WidgetKey, WidgetPool.EntryState>();
        for (int i = 0; i < 10; i++) {
            window.add(k("w" + i));
            e.put(k("w" + i), st(i % 2 == 0, false, false, 100 + i));
        }
        for (int i = 0; i < 6; i++) e.put(k("old" + i), st(true, false, false, i)); // out of the window, with pages
        WidgetPool.Plan p = WidgetPool.plan(window, e, WidgetPool.Policy.LIVE);
        assertEquals(8, p.live.size());
        assertEquals(window.subList(0, 8), p.live);
        assertEquals("the live ones without a page are created", Arrays.asList(k("w1"), k("w3"), k("w5"), k("w7")), p.create);
        // Out of the window: w8 (page, used 108) and old0..old5; the 4 most recent kept detached.
        assertEquals(Arrays.asList(k("w8"), k("old5"), k("old4"), k("old3")), p.detach);
        assertEquals(Arrays.asList(k("old2"), k("old1"), k("old0")), p.teardown);
    }

    @Test
    public void aRegularWidthScreenRaisesTheLiveCapToItsVisibleWidgetsAtMostTwelve() {
        assertEquals(8, WidgetPool.liveCap(false, 20));
        assertEquals(8, WidgetPool.liveCap(true, 3)); // never below the phone's
        assertEquals(10, WidgetPool.liveCap(true, 10));
        assertEquals(12, WidgetPool.liveCap(true, 18));
        List<WidgetKey> window = new ArrayList<WidgetKey>();
        Map<WidgetKey, WidgetPool.EntryState> e = new LinkedHashMap<WidgetKey, WidgetPool.EntryState>();
        for (int i = 0; i < 14; i++) {
            window.add(k("w" + i));
            e.put(k("w" + i), st(false, false, false, i));
        }
        assertEquals(12, WidgetPool.plan(window, e, WidgetPool.Policy.LIVE, WidgetPool.liveCap(true, 14)).live.size());
    }

    @Test
    public void visibleTilesWithoutAPictureGoFirstSoTheSameTileNeverLosesForGood() {
        // A full dashboard: 10 visible, 2 off screen; v8 and v9 (past the cap of 8) have no picture.
        List<WidgetPool.Tile> tiles = new ArrayList<WidgetPool.Tile>();
        for (int i = 0; i < 10; i++) tiles.add(new WidgetPool.Tile(k("v" + i), 1000 + i * 10, 1100 + i * 10));
        tiles.add(new WidgetPool.Tile(k("off0"), 2100, 2300));
        tiles.add(new WidgetPool.Tile(k("off1"), 2200, 2400));
        List<WidgetKey> window = WidgetPool.window(tiles, 1000, 2000);
        int visible = WidgetPool.visibleCount(tiles, 1000, 2000);
        assertEquals(10, visible);
        Map<WidgetKey, WidgetPool.EntryState> e = new LinkedHashMap<WidgetKey, WidgetPool.EntryState>();
        for (int i = 0; i < 10; i++) e.put(k("v" + i), st(i < 8, false, i >= 8, i));
        e.put(k("off0"), st(false, false, true, 0)); // off screen and pictureless: keeps its place after the visible ones
        e.put(k("off1"), st(false, false, false, 0));
        List<WidgetKey> ordered = WidgetPool.prioritize(window, visible, e);
        assertEquals(Arrays.asList(k("v8"), k("v9"), k("v0"), k("v1"), k("v2"), k("v3"), k("v4"), k("v5"), k("v6"), k("v7"),
                k("off0"), k("off1")), ordered);
        WidgetPool.Plan p = WidgetPool.plan(ordered, e, WidgetPool.Policy.LIVE);
        assertTrue(p.live.contains(k("v8")) && p.live.contains(k("v9")));
        // Whatever the plan leaves without a page and a picture is rendered off screen.
        assertEquals(Arrays.asList(k("off0")), WidgetPool.offscreenRenders(ordered, e, p));
        // Every visible tile has its picture: the window is as it was (stable).
        for (int i = 0; i < 10; i++) e.put(k("v" + i), st(true, false, false, i));
        assertEquals(window, WidgetPool.prioritize(window, visible, e));
    }

    @Test
    public void snapshotOnlyKeepsPagesOnlyForInteractiveOrMissingSnapshotsAndNoLru() {
        List<WidgetKey> window = Arrays.asList(k("plain"), k("tap"), k("fresh"));
        Map<WidgetKey, WidgetPool.EntryState> e = entries(
                k("plain"), st(true, false, false, 3),
                k("tap"), st(true, true, false, 2),
                k("fresh"), st(false, false, true, 1),
                k("gone"), st(true, false, false, 9));
        WidgetPool.Plan p = WidgetPool.plan(window, e, WidgetPool.Policy.SNAPSHOT_ONLY);
        assertEquals(Arrays.asList(k("tap"), k("fresh")), p.live);
        assertEquals(Arrays.asList(k("fresh")), p.create);
        assertTrue(p.detach.isEmpty());
        assertEquals(Arrays.asList(k("gone"), k("plain")), p.teardown);
    }

    @Test
    public void policiesDecideWhatATileShows() {
        assertTrue(WidgetPool.showsLive(WidgetPool.Policy.LIVE, false, true, true));
        assertFalse(WidgetPool.showsLive(WidgetPool.Policy.SNAPSHOT_WHILE_SCROLLING, false, true, true));
        assertTrue(WidgetPool.showsLive(WidgetPool.Policy.SNAPSHOT_WHILE_SCROLLING, false, true, false));
        assertTrue(WidgetPool.showsLive(WidgetPool.Policy.SNAPSHOT_WHILE_SCROLLING, false, false, true));
        assertFalse(WidgetPool.showsLive(WidgetPool.Policy.SNAPSHOT_ONLY, false, false, true));
        assertTrue("interactive widgets are live under every policy", WidgetPool.showsLive(WidgetPool.Policy.SNAPSHOT_ONLY, true, true, true));
        assertEquals(WidgetPool.Policy.SNAPSHOT_WHILE_SCROLLING, WidgetPool.Policy.of("snapshotWhileScrolling"));
        assertNull(WidgetPool.Policy.of("sometimes"));
    }

    private static AppManifest.Widget spec(String id, boolean interactive, AppManifest.Size... sizes) {
        return new AppManifest.Widget(id, id.substring(0, 1).toUpperCase() + id.substring(1), id + ".html", Arrays.asList(sizes), sizes[0], "/#" + id, interactive);
    }

    @Test
    public void reportsAndOutcomeNameTheProblemsAsIos() {
        WidgetReports.Ready good = WidgetReports.Ready.fromMessage(JsonParser.parseString(
                "{\"type\":\"widget-ready\",\"how\":\"signal\",\"ms\":31,\"w\":157,\"h\":157,\"sw\":157,\"sh\":157,\"bg\":\"rgba(0, 0, 0, 0)\",\"htmlBg\":\"rgba(0, 0, 0, 0)\"}").getAsJsonObject(), 1);
        WidgetReports.Ready bad = new WidgetReports.Ready("auto", 66, 2, 157, 157, 157, 324, "rgb(255, 255, 255)", "rgba(0, 0, 0, 0)");
        assertFalse(good.overflowX() || good.overflowY());
        assertTrue(bad.overflowY());
        JsonArray reports = new JsonArray();
        reports.add(WidgetReports.rendered(spec("listen", false, AppManifest.Size.S, AppManifest.Size.M), AppManifest.Size.S, true, "tile", "v1", good,
                Arrays.asList("log: listen ready")));
        reports.add(WidgetReports.rendered(spec("bad", false, AppManifest.Size.S), AppManifest.Size.S, true, "offscreen", "v1", bad,
                Arrays.asList("log: bad widget here", "uncaught: ReferenceError: undefinedFunction is not defined at /bad.html:1:9")));
        reports.add(WidgetReports.notRendered(spec("slow", false, AppManifest.Size.L), AppManifest.Size.L, false, "offscreen", "not ready within 4000 ms", null));
        JsonObject l = reports.get(0).getAsJsonObject();
        assertEquals("[\"s\",\"m\"]", l.get("sizes").toString());
        assertEquals("transparent", l.get("background").getAsString());
        assertEquals("tile", l.get("rendered_by").getAsString());
        JsonObject b = reports.get(1).getAsJsonObject();
        assertTrue(b.get("background").getAsString().startsWith("opaque (rgb(255, 255, 255))"));
        assertEquals(1, b.getAsJsonArray("errors").size());
        assertEquals(2, b.getAsJsonArray("console").size());
        assertTrue(b.getAsJsonObject("overflow").get("y").getAsBoolean());
        assertEquals("widgets: listen@s signal 31 ms; bad@s auto 66 ms, 1 error, overflows: content 157×324 in 157×157, opaque background; "
                + "slow@l not rendered (not ready within 4000 ms)", WidgetReports.describe(reports));
        assertEquals("transparent", WidgetReports.background("rgba(255, 255, 255, 0.5)", "transparent"));
        assertTrue(WidgetReports.background("rgba(255,255,255,0.96)", "").startsWith("opaque"));
        JsonObject bg = WidgetReports.background(spec("x", false, AppManifest.Size.S), AppManifest.Size.S, true);
        assertEquals("relay in background", bg.get("reason").getAsString());
        assertFalse(bg.get("rendered").getAsBoolean());
    }

    @Test
    public void snapshotMetaRoundTripsAndOlderRevisionsAreNotShown() {
        WidgetReports.SnapshotMeta m = new WidgetReports.SnapshotMeta("v3", "e1", 314, 314, 123, WidgetReports.SnapshotMeta.REVISION, true);
        WidgetReports.SnapshotMeta back = WidgetReports.SnapshotMeta.fromJson(m.toJson());
        assertEquals("v3", back.version);
        assertFalse(back.staleFor("v3", "e1"));
        assertTrue(back.staleFor("v4", "e1"));
        assertTrue(back.staleFor("v3", "e2"));
        assertFalse(back.sizeDiffers(315, 314));
        assertTrue(back.sizeDiffers(668, 314));
        JsonObject old = m.toJson();
        old.addProperty("rev", 1);
        assertNull(WidgetReports.SnapshotMeta.fromJson(old));
    }

    @Test
    public void benchmarkMatricesAndTestGrid() {
        assertEquals(9, ScrollBench.configs("quick").size());
        assertEquals(37, ScrollBench.configs("full").size());
        assertEquals(3, ScrollBench.configs("smoke").size());
        List<String> names = new ArrayList<String>();
        for (ScrollBench.Config c : ScrollBench.configs("quick")) names.add(c.name());
        assertEquals(Arrays.asList("0w liquid live", "4w liquid live", "8w liquid live", "12w liquid live", "8w blur live", "8w none live",
                "8w liquid snapshotWhileScrolling", "8w liquid snapshotOnly", "8w liquid live +anim"), names);
        ScrollBench.Config twelve = ScrollBench.configs("quick").get(3);
        List<GridItem> items = ScrollBench.items(twelve);
        assertEquals(GridItem.BROWSER, items.get(0));
        assertEquals(GridItem.widget(ScrollBench.APP_ID, "b0", AppManifest.Size.S), items.get(1));
        int widgets = 0, icons = 0;
        for (GridItem i : items) {
            if (i.type == GridItem.Type.WIDGET) widgets++;
            if (i.type == GridItem.Type.APP) icons++;
        }
        assertEquals(12, widgets);
        assertEquals(64, icons);
        assertEquals("anim.html", ScrollBench.spec("b0", true).entry);
        assertEquals("w.html", ScrollBench.spec("b1", true).entry);
        assertEquals(AppManifest.Size.L, ScrollBench.spec("b5", false).defaultSize);
        assertNull(ScrollBench.spec("b12", false));
        // The pages pack as on iOS: the test grid places with the same packer.
        assertEquals(items.size(), GridPacker.pack(items, 4).size());
    }

    @Test
    public void pacerCountsDroppedFramesAndHitchTimeAgainstTheBudget() {
        ScrollBench.Pacer p = new ScrollBench.Pacer();
        long budget = 16_666_667L;
        long t = 0;
        p.tick(t, budget);
        for (int i = 0; i < 59; i++) p.tick(t += budget, budget);
        p.tick(t += 3 * budget, budget); // one 50 ms frame: 2 dropped, 33.3 ms of hitch
        JsonObject s = p.summary();
        assertEquals(60, s.get("frames").getAsInt());
        assertEquals(2, s.get("dropped").getAsInt());
        assertEquals(50.0, s.getAsJsonObject("dt_ms").get("max").getAsDouble(), 0.1);
        assertFalse("a 50 ms frame fails the bar", s.get("pass").getAsBoolean());
        assertTrue(s.get("hitch_ms_per_s").getAsDouble() > 5.0);
        ScrollBench.Pacer smooth = new ScrollBench.Pacer();
        t = 0;
        for (int i = 0; i < 120; i++) smooth.tick(t += budget, budget);
        JsonObject ok = smooth.summary();
        assertTrue(ok.toString(), ok.get("pass").getAsBoolean());
        assertEquals(60.0, ok.get("fps").getAsDouble(), 0.5);
        JsonArray runs = new JsonArray();
        JsonObject run = s.deepCopy();
        run.addProperty("name", "8w liquid snapshotWhileScrolling");
        runs.add(run);
        JsonObject run2 = ok.deepCopy();
        run2.addProperty("name", "0w liquid live");
        runs.add(run2);
        assertEquals("1/2", ScrollBench.passed(runs));
        JsonObject report = new JsonObject();
        report.addProperty("matrix", "quick");
        report.addProperty("passed", "1/2");
        report.add("runs", runs);
        String text = ScrollBench.summaryText(report, "posted to the server (abc)");
        assertTrue(text, text.contains("8w liquid snapSc"));
        assertTrue(text, text.contains("✓") && text.contains("✗"));
        assertTrue(text.endsWith("posted to the server (abc)"));
    }

    @Test
    public void layoutKeepsTheOrderWhenAWidgetChangesSize() {
        // The tab's stable order through LayoutState (wired as is): size changes keep the place, remove/show go to the top.
        LayoutState s = new LayoutState();
        s.manifests.put("a", new LayoutState.AppWidgets("v1", Arrays.asList(spec("one", false, AppManifest.Size.S, AppManifest.Size.M))));
        s.reconcile(Arrays.asList(new LayoutState.AppRef("a", 1)));
        assertEquals(Arrays.asList("browser", "widget:a/one:s", "app:a"), s.debugNames());
        s.setSize("a", "one", AppManifest.Size.M);
        assertEquals(Arrays.asList("browser", "widget:a/one:m", "app:a"), s.debugNames());
    }
}
