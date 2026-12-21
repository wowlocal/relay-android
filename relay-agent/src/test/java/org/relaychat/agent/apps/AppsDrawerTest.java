package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Assume;
import org.junit.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The Apps drawer's pure halves (docs relay-apps-drawer.md): sections and search ({@link AppsDrawerModel}), detents and
 * snapping ({@link AppsDrawerDetents}); the shared fixture {@code relevance/vectors/apps-drawer.json} keeps them equal to
 * iOS's (skipped until it is synced).
 */
public class AppsDrawerTest {
    private static AppsDrawerModel.Item app(String id, String name) {
        return new AppsDrawerModel.Item("app:" + id, AppsDrawerModel.Kind.APP, name, null, false, false, null);
    }

    private static AppsDrawerModel.Item widget(String app, String w, String name, String appName) {
        return new AppsDrawerModel.Item("widget:" + app + "/" + w, AppsDrawerModel.Kind.WIDGET, name, appName, false, false, null);
    }

    private static List<String> keys(List<AppsDrawerModel.Item> items) {
        List<String> out = new ArrayList<String>();
        for (AppsDrawerModel.Item i : items) out.add(i.key);
        return out;
    }

    private static GridPacker.Layout widgets(AppManifest.Size... sizes) {
        List<GridItem> items = new ArrayList<GridItem>();
        for (int i = 0; i < sizes.length; i++) items.add(GridItem.widget("a" + i, "w", sizes[i]));
        return GridPacker.Layout.of(new GridPacker.Metrics(362f), items, 0);
    }

    private static String bands(GridPacker.Layout layout) {
        StringBuilder b = new StringBuilder();
        for (int[] band : layout.bands()) b.append(b.length() > 0 ? " " : "").append(band[0]).append("-").append(band[1]);
        return b.toString();
    }

    private static List<String> keys(String... apps) {
        List<String> out = new ArrayList<String>();
        for (String a : apps) out.add("widget:" + a + "/w");
        return out;
    }

    private static java.util.Set<String> set(String... apps) {
        return new java.util.HashSet<String>(keys(apps));
    }

    /**
     * 2026-12-21 (iOS DrawerLiveWidgetTests.testWebWidgetsInteractiveFirstInOrderUpToTheCap, the same cases): every web
     * widget may be live, not only the interactive ones (the owner's single-hand watch read 19:05 in the drawer at 21:00:
     * a picture stands still in time); interactive ones first, the tiles on screen before the rest; repeats once; a
     * widget not drawn by a web page never.
     */
    @Test
    public void webWidgetsInteractiveFirstInOrderUpToTheCap() {
        List<AppsDrawerModel.Item> shown = new ArrayList<AppsDrawerModel.Item>();
        for (String a : new String[]{"price", "cart", "native", "a", "cart", "b", "c", "d"}) shown.add(widget(a, "w", a, a));
        java.util.Set<String> web = set("price", "cart", "a", "b", "c", "d");
        java.util.Set<String> interactive = set("cart", "native", "a", "b", "c", "d");
        int cap = AppsDrawerModel.MAX_LIVE_WIDGETS;
        assertEquals(keys("cart", "a", "b", "c"), AppsDrawerModel.liveWidgets(shown, web, interactive, null, null, cap));
        assertEquals(keys("cart"), AppsDrawerModel.liveWidgets(shown, web, interactive, null, null, 1));
        // QA 2026-12-14: the tiles on screen get the pages first (the person scrolled to the last one).
        assertEquals(keys("c", "cart"), AppsDrawerModel.liveWidgets(shown, web, interactive, null, set("c"), 2));
        // A web widget that is not interactive gets a page too, after the interactive ones.
        assertEquals(keys("price"), AppsDrawerModel.liveWidgets(shown.subList(0, 1), web, interactive, null, null, cap));
        assertEquals(keys("cart", "a", "b", "c", "d"), AppsDrawerModel.liveWidgets(shown, web, interactive, null, null, 5));
        assertEquals(keys("c", "price", "cart"), AppsDrawerModel.liveWidgets(shown, web, interactive, null, set("price", "c"), 3));
        assertEquals(4, AppsDrawerModel.MAX_LIVE_WIDGETS);
        // Every tile on screen is live, up to 10 (the iPhone Air's full drawer shows 9); at least 4.
        assertEquals(4, AppsDrawerModel.liveLimit(2));
        assertEquals(6, AppsDrawerModel.liveLimit(6));
        assertEquals(9, AppsDrawerModel.liveLimit(9));
        assertEquals(10, AppsDrawerModel.liveLimit(11));
        // Touched while it showed its picture (past the cap): first, the last of the others goes.
        assertEquals(keys("d", "cart", "a", "b"), AppsDrawerModel.liveWidgets(shown, web, interactive, keys("d"), null, cap));
        // A promoted key that cannot be live changes nothing.
        assertEquals(keys("cart", "a", "b", "c"), AppsDrawerModel.liveWidgets(shown, web, interactive, keys("native"), null, cap));
        // The rule before (interactive web widgets only) is the same selection with web = interactive.
        assertEquals(AppsDrawerModel.liveWidgets(shown, set("cart", "a", "b", "c", "d")),
                AppsDrawerModel.liveWidgets(shown, set("cart", "a", "b", "c", "d"), set("cart", "a", "b", "c", "d"), null, null, cap));
    }

    @Test
    public void liveWidgetsAreTheFirstFourInteractiveOnesInDrawerOrder() {
        // 2026-12-07: an interactive widget's button did nothing in the drawer (pictures only). The first 4 interactive,
        // web-rendered widgets in drawer order get live pages; plain ones, icons and repeats never do.
        List<AppsDrawerModel.Item> order = new ArrayList<AppsDrawerModel.Item>();
        java.util.Set<String> interactive = new java.util.HashSet<String>();
        order.add(app("x", "X"));
        for (int i = 0; i < 7; i++) {
            AppsDrawerModel.Item w = widget("a" + i, "w", "W" + i, "A" + i);
            order.add(w);
            if (i != 1) interactive.add(w.key); // a1 is a plain widget
        }
        order.add(widget("a0", "w", "W0 again", "A0"));
        interactive.add("app:x"); // an icon is never live, even if asked
        assertEquals(java.util.Arrays.asList("widget:a0/w", "widget:a2/w", "widget:a3/w", "widget:a4/w"),
                AppsDrawerModel.liveWidgets(order, interactive));
        assertEquals(4, AppsDrawerModel.MAX_LIVE_WIDGETS);
        assertTrue(AppsDrawerModel.liveWidgets(order, new java.util.HashSet<String>()).isEmpty());
        assertTrue(AppsDrawerModel.liveWidgets(null, interactive).isEmpty());
        // A touched widget past the cap goes first, the rule's last pick goes; a promoted key that is not shown at this
        // detent (or not live-capable) counts for nothing.
        assertEquals(java.util.Arrays.asList("widget:a6/w", "widget:a0/w", "widget:a2/w", "widget:a3/w"),
                AppsDrawerModel.liveWidgets(order, interactive, java.util.Arrays.asList("widget:a6/w", "widget:gone/w", "widget:a1/w")));
        // QA 2026-12-14 (iOS H8): the list at rest with a5 and a6 on screen: they get pages first (then the promoted, then
        // drawer order), so the first tap on a scrolled-to widget's button works.
        assertEquals(java.util.Arrays.asList("widget:a5/w", "widget:a6/w", "widget:a0/w", "widget:a2/w"),
                AppsDrawerModel.liveWidgets(order, interactive, null, new java.util.HashSet<String>(java.util.Arrays.asList("widget:a5/w", "widget:a6/w", "widget:a1/w"))));
        // At half only the top widgets are candidates: a promoted More widget waits for full.
        assertEquals(java.util.Arrays.asList("widget:a0/w", "widget:a2/w"),
                AppsDrawerModel.liveWidgets(order.subList(0, 4), interactive, java.util.Arrays.asList("widget:a6/w")));
    }

    @Test
    public void widgetsPackAtTheirOwnSizesInBandsAsOnTheTab() {
        // Owner 2026-12-07: a wide M (DHL) shows full width in the drawer, as on the Apps tab; an S beside an S.
        GridPacker.Layout l = widgets(AppManifest.Size.M, AppManifest.Size.S, AppManifest.Size.S, AppManifest.Size.L, AppManifest.Size.S);
        assertEquals("0-1 2-3 4-7 8-9", bands(l)); // grid rows: S and M span 2, L 4
        assertEquals(171f, l.bandHeight(0, 1), 0.01f); // M: 362 × 171
        assertEquals(358f, l.bandHeight(4, 7), 0.01f); // L: 362 × 358, all its rows in one band
        float[] m = l.frame(0, 362f, AppManifest.Size.M);
        assertEquals(362f, m[2], 0.01f);
        assertEquals(171f, m[3], 0.01f);
        float[] s = l.frame(2, 362f, AppManifest.Size.S);
        assertEquals(191f, s[0], 0.01f); // the second S beside the first
        assertEquals(171f, s[2], 0.01f);
        // An S, an M, an S: first-fit back-fills the second S beside the first (the tab's packing).
        assertEquals("0-1 2-3", bands(widgets(AppManifest.Size.S, AppManifest.Size.M, AppManifest.Size.S)));
        assertEquals("", bands(widgets()));
    }

    @Test
    public void topIsWholeBandsUntilTwoWidgets() {
        // S1 (2026-12-07): all widgets packed once; Top = whole bands from the first until they hold 2 widgets.
        GridPacker.Layout mss = widgets(AppManifest.Size.M, AppManifest.Size.S, AppManifest.Size.S, AppManifest.Size.L);
        assertEquals("0-1 2-3 4-7", bands(mss));
        assertEquals(2, mss.leadingBands(2)); // the M, then both S beside each other (no half row above More)
        assertEquals(1, widgets(AppManifest.Size.S, AppManifest.Size.S, AppManifest.Size.M).leadingBands(2));
        assertEquals(2, widgets(AppManifest.Size.M, AppManifest.Size.L).leadingBands(2));
        assertEquals(1, widgets(AppManifest.Size.L).leadingBands(2));
        assertEquals(0, widgets().leadingBands(2));
    }

    @Test
    public void theHalfFollowsTheFirstWidgetRowTo80Percent() {
        float h = 956f;
        // An L in the first widget row: past 62%, as the content (the fixture's phone-tall-content).
        assertEquals(222f, new AppsDrawerDetents(h, 62f, 34f, 700f, false, false).halfY, 0.01f);
        // Taller still: 80% (phone-clamped-content).
        assertEquals(191.2f, new AppsDrawerDetents(h, 62f, 34f, 900f, false, false).halfY, 0.01f);
        // Short: 45%; unknown: 52%.
        assertEquals(0.45f * h, AppsDrawerDetents.halfHeight(h, 34f, 100f), 0.01f);
        assertEquals(0.52f * h, AppsDrawerDetents.halfHeight(h, 34f, null), 0.01f);
        // Never above full.
        assertEquals(70f, new AppsDrawerDetents(300f, 62f, 34f, 900f, false, false).halfY, 0.01f);
    }

    @Test
    public void theBackdropIsTheDesignCall() {
        AppsDrawerBackdrop b = AppsDrawerBackdrop.DESIGN;
        assertEquals(0.30f, b.dim(true, 1f, 0f, true), 0.001f);
        assertEquals(0.22f, b.dim(false, 1f, 1f, true), 0.001f);
        assertEquals(0.11f, b.dim(false, 0.5f, 0f, true), 0.001f);
        assertEquals(0.36f, b.dim(true, 1f, 0f, false), 0.001f);
        assertTrue(b.oneBlur(true));
        assertTrue(b.oneBlur(false));
        // 6 dp on the 1/8 picture (calibrated to the design call's target renders): 4 at 420 dpi, 5 at 3.0, 6 at 3.5;
        // the design call's 8 dp formula itself: 5, 6, 8; at least 2.
        assertEquals(6f, b.half(true).blurDp, 0.001f);
        assertEquals(4, AppsDrawerBackdrop.stackRadius(6f, 2.625f));
        assertEquals(5, AppsDrawerBackdrop.stackRadius(6f, 3.0f));
        assertEquals(6, AppsDrawerBackdrop.stackRadius(6f, 3.5f));
        assertEquals(5, AppsDrawerBackdrop.stackRadius(8f, 2.625f));
        assertEquals(6, AppsDrawerBackdrop.stackRadius(8f, 3.0f));
        assertEquals(8, AppsDrawerBackdrop.stackRadius(8f, 3.5f));
        assertEquals(2, AppsDrawerBackdrop.stackRadius(6f, 1.0f));
        assertEquals(0, AppsDrawerBackdrop.stackRadius(0f, 2.625f));
        assertEquals(13f, AppsDrawerBackdrop.renderEffectDp(8f), 0.001f);
        // All in by 60% of the way.
        assertEquals(0.5f, AppsDrawerBackdrop.pictureAlpha(0.3f), 0.001f);
        assertEquals(1f, AppsDrawerBackdrop.pictureAlpha(0.6f), 0.001f);
    }

    @Test
    public void sectionsFollowTheComposedOrder() {
        List<AppsDrawerModel.Item> items = new ArrayList<AppsDrawerModel.Item>();
        items.add(new AppsDrawerModel.Item("browser", AppsDrawerModel.Kind.BROWSER, "Browser", null, false, false, null));
        items.add(widget("coffee", "buy", "Buy beans", "Coffee"));
        for (int i = 0; i < 10; i++) items.add(app("a" + i, "App " + i));
        items.add(widget("water", "today", "Water today", "Water"));
        items.add(widget("budget", "month", "Budget", "Budget"));
        items.add(new AppsDrawerModel.Item("app:secret", AppsDrawerModel.Kind.APP, "Secret", null, true, false, null));
        items.add(new AppsDrawerModel.Item("app:later", AppsDrawerModel.Kind.APP, "Later", null, false, true, null));
        AppsDrawerModel m = AppsDrawerModel.of(items, null);
        assertEquals("[browser, app:a0, app:a1, app:a2, app:a3, app:a4, app:a5, app:a6]", keys(m.suggested).toString());
        assertEquals("[widget:coffee/buy, widget:water/today]", keys(m.topWidgets).toString());
        assertEquals("[app:a7, app:a8, app:a9]", keys(m.allApps).toString());
        assertEquals("[widget:budget/month]", keys(m.moreWidgets).toString());
        assertEquals(11, m.appCount);
        assertEquals(3, m.widgetCount);
        assertEquals("Pull up for all 11 apps and 3 widgets", m.hint);
        assertFalse(m.singleDetent);
        assertEquals("Search 11 apps", m.searchPlaceholder());

        // Search: hidden icons and relevance-hidden apps too; widgets by their own or their app's name.
        AppsDrawerModel s = AppsDrawerModel.of(items, "  SEC ");
        assertEquals("[app:secret]", keys(s.allApps).toString());
        assertTrue(s.suggested.isEmpty() && s.topWidgets.isEmpty());
        assertNull(s.hint);
        // Search filters apps only; the field shows with more than 16 visible apps.
        AppsDrawerModel w = AppsDrawerModel.of(items, "water");
        assertTrue(w.moreWidgets.isEmpty());
        assertFalse(m.searchable);
        List<AppsDrawerModel.Item> many = new ArrayList<AppsDrawerModel.Item>();
        for (int i = 0; i < 16; i++) many.add(app("m" + i, "M " + i)); // + the Browser, put first: 17
        assertTrue(AppsDrawerModel.of(many, null).searchable);
        many.remove(0);
        assertFalse(AppsDrawerModel.of(many, null).searchable);
        assertTrue(AppsDrawerModel.of(items, "later").allApps.size() == 1);
        assertTrue(AppsDrawerModel.of(items, "zzz").empty);
    }

    @Test
    public void everythingFitsIsOneDetentWithoutAHint() {
        List<AppsDrawerModel.Item> items = new ArrayList<AppsDrawerModel.Item>();
        for (int i = 0; i < 7; i++) items.add(app("a" + i, "App " + i)); // + the Browser, put first: 8
        items.add(widget("x", "y", "W", "X"));
        AppsDrawerModel m = AppsDrawerModel.of(items, "");
        assertTrue(m.singleDetent);
        assertNull(m.hint);
        assertTrue(AppsDrawerModel.of(new ArrayList<AppsDrawerModel.Item>(), null).empty);
    }

    @Test
    public void detentsSnapAndRubberBand() {
        AppsDrawerDetents d = new AppsDrawerDetents(800, 40, 30, 380f, false, false);
        assertEquals(48, d.fullY, 0.01);
        assertEquals(800 - 410, d.halfY, 0.01);
        // Tall content (an L in the first widget row) past 62%, to 80% (the fixture's rule since b79621ded5).
        assertEquals(800 - 630, new AppsDrawerDetents(800, 40, 30, 600f, false, false).halfY, 0.01);
        assertEquals(800 - 0.80f * 800, new AppsDrawerDetents(800, 40, 30, 700f, false, false).halfY, 0.01);
        assertEquals(800 - 0.52f * 800, new AppsDrawerDetents(800, 40, 30, null, false, false).halfY, 0.01);
        // A slow drag up from half to near full goes full; a fling down from full stops at half, never closed.
        assertEquals(AppsDrawerDetents.Detent.FULL, d.snap(AppsDrawerDetents.Detent.HALF, 150, -100));
        assertEquals(AppsDrawerDetents.Detent.HALF, d.snap(AppsDrawerDetents.Detent.FULL, 300, 5000));
        assertEquals(AppsDrawerDetents.Detent.CLOSED, d.snap(AppsDrawerDetents.Detent.HALF, 420, 1500));
        assertEquals(AppsDrawerDetents.Detent.HALF, d.snap(AppsDrawerDetents.Detent.HALF, 420, 0));
        // Rubber band above full; nothing below closed.
        assertTrue(d.rubber(0) > 0 && d.rubber(0) < 48);
        assertEquals(800, d.rubber(900), 0.01);
        // Compact height: full only; everything fits: half only (the band above half).
        AppsDrawerDetents compact = new AppsDrawerDetents(400, 0, 20, 300f, true, false);
        assertFalse(compact.has(AppsDrawerDetents.Detent.HALF));
        assertEquals(AppsDrawerDetents.Detent.FULL, compact.opening());
        AppsDrawerDetents single = new AppsDrawerDetents(800, 40, 30, 300f, false, true);
        assertFalse(single.has(AppsDrawerDetents.Detent.FULL));
        assertTrue(single.rubber(single.halfY - 50) > single.halfY - 50);
    }

    // MARK: the shared fixture

    private static JsonObject fixture() throws Exception {
        try (InputStream in = AppsDrawerTest.class.getResourceAsStream("/relevance/vectors/apps-drawer.json")) {
            Assume.assumeTrue("apps-drawer.json not synced yet (Tools/relay-relevance-sync.sh)", in != null);
            return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static List<String> strings(JsonElement e) {
        List<String> out = new ArrayList<String>();
        if (e != null && e.isJsonArray()) for (JsonElement x : e.getAsJsonArray()) out.add(x.getAsString());
        return out;
    }

    private static boolean bool(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() && o.get(k).getAsBoolean();
    }

    @Test
    public void fixtureSections() throws Exception {
        JsonObject f = fixture();
        if (f.has("search_min_apps")) assertEquals(f.get("search_min_apps").getAsInt(), AppsDrawerModel.SEARCH_MIN_APPS);
        JsonArray sections = f.getAsJsonArray("sections");
        assertTrue(sections.size() > 0);
        for (JsonElement el : sections) {
            JsonObject c = el.getAsJsonObject();
            String name = c.get("name").getAsString();
            List<AppsDrawerModel.Item> items = new ArrayList<AppsDrawerModel.Item>();
            for (JsonElement ie : c.getAsJsonArray("items")) {
                JsonObject i = ie.getAsJsonObject();
                String kind = i.get("kind").getAsString();
                AppsDrawerModel.Kind k = "widget".equals(kind) ? AppsDrawerModel.Kind.WIDGET : "browser".equals(kind) ? AppsDrawerModel.Kind.BROWSER : AppsDrawerModel.Kind.APP;
                items.add(new AppsDrawerModel.Item(i.get("key").getAsString(), k, i.has("name") ? i.get("name").getAsString() : "",
                        i.has("app") && !i.get("app").isJsonNull() ? i.get("app").getAsString() : null, bool(i, "hiddenIcon"), bool(i, "relevanceHidden"), null,
                        bool(i, "widgetOnly"), i.has("size") ? AppManifest.Size.of(i.get("size").getAsString()) : null));
            }
            String query = c.has("query") && !c.get("query").isJsonNull() ? c.get("query").getAsString() : null;
            AppsDrawerModel m = AppsDrawerModel.of(items, query);
            JsonObject x = c.getAsJsonObject("expect");
            assertEquals(name + " suggested", strings(x.get("suggested")), keys(m.suggested));
            assertEquals(name + " topWidgets", strings(x.get("topWidgets")), keys(m.topWidgets));
            assertEquals(name + " allApps", strings(x.get("allApps")), keys(m.allApps));
            assertEquals(name + " moreWidgets", strings(x.get("moreWidgets")), keys(m.moreWidgets));
            assertEquals(name + " appCount", x.get("appCount").getAsInt(), m.appCount);
            assertEquals(name + " widgetCount", x.get("widgetCount").getAsInt(), m.widgetCount);
            String hint = x.has("hint") && !x.get("hint").isJsonNull() ? x.get("hint").getAsString() : null;
            assertEquals(name + " hint", hint, m.hint);
            assertEquals(name + " singleDetent", bool(x, "singleDetent"), m.singleDetent);
            assertEquals(name + " empty", bool(x, "empty"), m.empty);
            // The search field (the owner: more than search_min_apps visible apps), under either spelling.
            if (x.has("searchable")) assertEquals(name + " searchable", bool(x, "searchable"), m.searchable);
        }
    }

    private static Float num(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsFloat() : null;
    }

    @Test
    public void fixtureSnaps() throws Exception {
        JsonArray snaps = fixture().getAsJsonArray("snaps");
        assertTrue(snaps.size() > 0);
        for (JsonElement el : snaps) {
            JsonObject c = el.getAsJsonObject();
            String name = c.get("name").getAsString();
            AppsDrawerDetents d = new AppsDrawerDetents(c.get("height").getAsFloat(), c.get("safeTop").getAsFloat(), c.get("safeBottom").getAsFloat(),
                    num(c, "contentHalf"), bool(c, "compactHeight"), bool(c, "singleDetent"));
            JsonObject x = c.getAsJsonObject("expect");
            checkY(name + " full", num(x, "full"), d.fullY);
            checkY(name + " half", num(x, "half"), d.halfY);
            checkY(name + " closed", num(x, "closed"), d.closedY);
            if (c.has("cases")) {
                for (JsonElement ce : c.getAsJsonArray("cases")) {
                    JsonObject k = ce.getAsJsonObject();
                    AppsDrawerDetents.Detent from = AppsDrawerDetents.Detent.valueOf(k.get("from").getAsString().toUpperCase(java.util.Locale.ROOT));
                    AppsDrawerDetents.Detent got = d.snap(from, k.get("y").getAsFloat(), k.get("velocity").getAsFloat());
                    assertEquals(name + " " + k, k.get("target").getAsString(), got.name().toLowerCase(java.util.Locale.ROOT));
                }
            }
            if (c.has("rubber")) {
                for (JsonElement re : c.getAsJsonArray("rubber")) {
                    JsonObject r = re.getAsJsonObject();
                    assertEquals(name + " rubber " + r, r.get("expect").getAsFloat(), d.rubber(r.get("y").getAsFloat()), 0.011);
                }
            }
        }
    }

    private static void checkY(String what, Float want, float got) {
        if (want == null) assertTrue(what + " absent", Float.isNaN(got));
        else assertEquals(what, want, got, 0.011);
    }

    @Test
    public void anAppChangeRefreshesOnlyThatAppsWidgetPictures() {
        // 2026-12-08: after a bot's push the drawer kept the old head's pictures; a new head or data makes that app's
        // widgets' pictures again, not another app's whose id starts the same, never an icon.
        List<AppsDrawerModel.Item> shown = Arrays.asList(
                widget("cart", "total", "Total", "Cart"),
                app("cart", "Cart"),
                widget("cart", "items", "Items", "Cart"),
                widget("cart2", "total", "Other total", "Cart 2"),
                widget("cart", "total", "Total", "Cart"));
        assertEquals(Arrays.asList("widget:cart/total", "widget:cart/items"), AppsDrawerModel.widgetKeysOf(shown, "cart"));
        assertEquals(Arrays.asList("widget:cart2/total"), AppsDrawerModel.widgetKeysOf(shown, "cart2"));
        assertTrue(AppsDrawerModel.widgetKeysOf(shown, "water").isEmpty());
        assertTrue(AppsDrawerModel.widgetKeysOf(shown, "").isEmpty());
        assertTrue(AppsDrawerModel.widgetKeysOf(shown, null).isEmpty());
    }
}
