package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The Apps tab's layout (docs relay-apps-layout.md; iOS {@code AppsLayoutTests}): the manifest's {@code open_mode} and
 * {@code card_height}; the list's {@code layouts} and {@code open_mode}; the open-mode precedence (the person, the bot's
 * record, the manifest, by the tile; a changed record drops the person's choice); the bots' layout revisions applied once
 * into the person's state (last writer wins); Move to Top; the report; the card's rest rect and curves.
 */
public class AppsLayoutTest {
    static AppManifest.Parsed parse(String json) {
        return AppManifest.parse(Util.utf8(json), Arrays.asList("w.html"));
    }

    // MARK: the manifest

    @Test
    public void openModeAbsentIsByTheTile() {
        AppManifest.Parsed p = parse("{\"widgets\": [{\"id\": \"a\", \"entry\": \"w.html\", \"sizes\": [\"s\"]}]}");
        assertNull(p.manifest.openMode);
        assertNull(p.manifest.cardHeight);
        assertEquals(new ArrayList<String>(), p.problems);
    }

    @Test
    public void openModeAndCardHeight() {
        AppManifest.Parsed p = parse("{\"open_mode\": \"fullscreen\", \"card_height\": 520, \"widgets\": [{\"id\": \"a\", \"entry\": \"w.html\", \"sizes\": [\"s\"]}]}");
        assertEquals(new ArrayList<String>(), p.problems);
        assertEquals("fullscreen", p.manifest.openMode);
        assertEquals(520.0, p.manifest.cardHeight, 0.001);
        // An explicit "expand" is kept: it makes the icon expand too.
        assertEquals("expand", parse("{\"open_mode\": \"expand\"}").manifest.openMode);
        assertEquals(240.0, parse("{\"card_height\": 240}").manifest.cardHeight, 0.001);
        assertEquals(900.0, parse("{\"card_height\": 900.0}").manifest.cardHeight, 0.001);
    }

    @Test
    public void badValuesAreProblemsAndIgnored() {
        AppManifest.Parsed p = parse("{\"open_mode\": \"modal\", \"card_height\": 2000}");
        assertNull(p.manifest.openMode);
        assertNull(p.manifest.cardHeight);
        assertEquals(Arrays.asList("open_mode must be \"expand\" or \"fullscreen\"", "card_height must be a number of points from 240 to 900"), p.problems);
        assertEquals(Arrays.asList("card_height must be a number of points from 240 to 900"), parse("{\"card_height\": true}").problems);
        assertEquals(Arrays.asList("card_height must be a number of points from 240 to 900"), parse("{\"card_height\": \"500\"}").problems);
        assertEquals(Arrays.asList("card_height must be a number of points from 240 to 900"), parse("{\"card_height\": 239}").problems);
        assertEquals(Arrays.asList("open_mode must be \"expand\" or \"fullscreen\""), parse("{\"open_mode\": true}").problems);
        assertEquals(Arrays.asList("open_mode must be \"expand\" or \"fullscreen\""), parse("{\"open_mode\": \"Expand\"}").problems);
    }

    @Test
    public void theListCarriesTheBotsLayoutsAndOpenMode() {
        String raw = "{\"apps\": [{\"id\": \"a\", \"name\": \"A\", \"bot_user_id\": \"b\", \"channel_id\": \"c\", \"created_at\": 1, \"updated_at\": 2, \"open_mode\": \"expand\"},"
                + " {\"id\": \"z\", \"name\": \"Z\", \"open_mode\": \"sideways\"}],"
                + " \"layouts\": [{\"rev\": 3, \"bot\": \"b\", \"set_at\": 9, \"tiles\": [{\"tile\": \"widget\", \"app\": \"a\", \"widget\": \"w\", \"size\": \"m\"}, {\"tile\": \"browser\"}],"
                + " \"hidden\": [{\"tile\": \"app\", \"app\": \"a\"}], \"apps\": [\"a\"]}]}";
        AppSummary.Listed listed = AppSummary.decodeListAndLayouts(Util.utf8(raw));
        assertNotNull(listed);
        assertEquals(2, listed.apps.size());
        assertEquals("a", listed.apps.get(0).id);
        assertEquals("expand", listed.apps.get(0).openMode);
        assertNull(listed.apps.get(1).openMode); // not one of the two modes
        assertEquals(1, listed.layouts.size());
        BotLayout layout = listed.layouts.get(0);
        assertEquals(3, layout.rev);
        assertEquals("b", layout.bot);
        assertEquals(9, layout.setAt);
        assertEquals(Arrays.asList(BotLayout.Tile.widget("a", "w", "m"), BotLayout.Tile.browser()), layout.tiles);
        assertEquals(Arrays.asList(BotLayout.Tile.app("a")), layout.hidden);
        assertEquals(Arrays.asList("a"), layout.apps);
        // An old plugin: no layouts; layouts this build cannot read leave the list.
        assertEquals(0, AppSummary.decodeListAndLayouts(Util.utf8("{\"apps\": []}")).layouts.size());
        AppSummary.Listed bad = AppSummary.decodeListAndLayouts(Util.utf8("{\"apps\": [], \"layouts\": [{\"rev\": \"x\"}, 7, {\"rev\": 2, \"bot\": \"b\", \"tiles\": {}}]}"));
        assertEquals(0, bad.apps.size());
        assertEquals(0, bad.layouts.size());
        assertNull(AppSummary.decodeListAndLayouts(Util.utf8("{\"layouts\": []}")));
        // The plain decoder still reads the list alone.
        assertEquals(2, AppSummary.decodeList(Util.utf8(raw)).size());
    }

    // MARK: the state

    static AppManifest.Widget spec(String id) {
        return new AppManifest.Widget(id, id, id + ".html", Arrays.asList(AppManifest.Size.S, AppManifest.Size.M), AppManifest.Size.S, "/", false);
    }

    static AppManifest.Widget specNoOpen(String id) {
        return new AppManifest.Widget(id, id, id + ".html", Arrays.asList(AppManifest.Size.S, AppManifest.Size.M), AppManifest.Size.S, "/", false, false);
    }

    static LayoutState.AppWidgets head(String version, String openMode, AppManifest.Widget... widgets) {
        return new LayoutState.AppWidgets(version, Arrays.asList(widgets), true, true, AppManifest.PARSER_REVISION, openMode, null);
    }

    static List<LayoutState.AppRef> refs() {
        return Arrays.asList(new LayoutState.AppRef("notes", 3), new LayoutState.AppRef("water", 2), new LayoutState.AppRef("other", 1));
    }

    /**
     * Three apps, newest first: notes (bot b1: widgets today, count), water (b1: widget glass), other (bot b2: widget x).
     * The tab as reconcile lays it out.
     */
    static LayoutState state(String notesMode) {
        LayoutState s = new LayoutState();
        s.manifests.put("notes", head("v1", notesMode, spec("today"), spec("count")));
        s.manifests.put("water", head("v2", null, spec("glass")));
        s.manifests.put("other", head("v1", null, spec("x")));
        s.reconcile(refs());
        return s;
    }

    static LayoutState state() {
        return state(null);
    }

    static final Set<String> APPS = new HashSet<String>(Arrays.asList("notes", "water", "other"));

    static BotLayout layout(int rev, List<BotLayout.Tile> tiles, List<BotLayout.Tile> hidden, String bot, long at) {
        return new BotLayout(rev, bot, at, tiles, hidden, bot.equals("b1") ? Arrays.asList("notes", "water") : Arrays.asList("other"));
    }

    static BotLayout layout(int rev, List<BotLayout.Tile> tiles, List<BotLayout.Tile> hidden) {
        return layout(rev, tiles, hidden, "b1", 1);
    }

    static List<BotLayout.Tile> tiles(BotLayout.Tile... t) {
        return Arrays.asList(t);
    }

    static List<String> prefix(LayoutState s, int n) {
        return s.debugNames().subList(0, Math.min(n, s.items.size()));
    }

    static Map<String, String> modes(String... kv) {
        Map<String, String> m = new HashMap<String, String>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    @Test
    public void openModePrecedence() {
        // By the tile: widgets expand, icons open full screen.
        LayoutState s = state();
        assertEquals("expand", s.openMode("notes", false));
        assertEquals("fullscreen", s.openMode("notes", true));
        // The manifest's applies to both.
        s = state("expand");
        assertEquals("expand", s.openMode("notes", true));
        assertEquals("fullscreen", state("fullscreen").openMode("notes", false));
        // The bot's record over the manifest; the person over both.
        s.setBotOpenMode(modes("notes", "fullscreen"));
        assertEquals("fullscreen", s.openMode("notes", false));
        assertTrue(s.setOpenModeChoice("notes", "expand"));
        assertEquals("expand", s.openMode("notes", false));
        // The same bot value again keeps the person's choice; a changed one is the bot's newer instruction.
        s.setBotOpenMode(modes("notes", "fullscreen"));
        assertEquals("expand", s.openMode("notes", false));
        s.setBotOpenMode(modes("notes", "expand", "water", "fullscreen"));
        assertTrue(s.openModeChoice.isEmpty());
        assertEquals("fullscreen", s.openMode("water", false));
        // Cleared on the record: the manifest's again (and the choice it changed goes too).
        s.setOpenModeChoice("notes", "fullscreen");
        s.setBotOpenMode(modes());
        assertTrue(s.openModeChoice.isEmpty());
        assertEquals("expand", s.openMode("notes", true));
        assertEquals("expand", s.openMode("water", false));
        // Bad values on the record are not there.
        s.setBotOpenMode(modes("water", "modal"));
        assertTrue(s.botOpenMode.isEmpty());
        // Null clears the person's choice.
        s.setOpenModeChoice("water", "fullscreen");
        assertTrue(s.setOpenModeChoice("water", null));
        assertFalse(s.setOpenModeChoice("water", null));
    }

    @Test
    public void theRecordReachesTheStateThroughReconcileAndAChangeDropsTheChoice() {
        LayoutState s = state();
        s.setOpenModeChoice("notes", "fullscreen");
        // A pull with the record unchanged (not set) keeps the choice.
        s.reconcile(refs());
        assertEquals("fullscreen", s.openModeChoice.get("notes"));
        // The bot sets open_mode on notes: the person's choice goes.
        List<LayoutState.AppRef> withMode = Arrays.asList(new LayoutState.AppRef("notes", 3, null, "expand"), new LayoutState.AppRef("water", 2),
                new LayoutState.AppRef("other", 1));
        s.reconcile(withMode);
        assertNull(s.openModeChoice.get("notes"));
        assertEquals("expand", s.openMode("notes", true));
        // The same value again keeps a choice made after it.
        s.setOpenModeChoice("notes", "fullscreen");
        s.reconcile(withMode);
        assertEquals("fullscreen", s.openMode("notes", true));
    }

    @Test
    public void aBotsShowIconChangeDropsTheChoiceOnThisDevice() {
        LayoutState s = state();
        s.setIconChoice("notes", false);
        s.setBotShowIcon(boolMap("notes", false));
        assertTrue(s.iconChoice.isEmpty());
        s.setIconChoice("notes", true);
        s.setBotShowIcon(boolMap("notes", false));
        assertEquals(Boolean.TRUE, s.iconChoice.get("notes"));
        // Through reconcile: the record's value changes from false to true, the person's choice goes.
        s.reconcile(Arrays.asList(new LayoutState.AppRef("notes", 3, false), new LayoutState.AppRef("water", 2), new LayoutState.AppRef("other", 1)));
        assertEquals(Boolean.TRUE, s.iconChoice.get("notes"));
        s.reconcile(Arrays.asList(new LayoutState.AppRef("notes", 3, true), new LayoutState.AppRef("water", 2), new LayoutState.AppRef("other", 1)));
        assertNull(s.iconChoice.get("notes"));
    }

    static Map<String, Boolean> boolMap(String app, boolean value) {
        Map<String, Boolean> m = new HashMap<String, Boolean>();
        m.put(app, value);
        return m;
    }

    @Test
    public void theBotsLayoutOrdersItsTilesAndKeepsTheOtherBotsAfterThem() {
        LayoutState s = state();
        assertEquals(Arrays.asList("browser", "widget:notes/today:s", "widget:notes/count:s", "app:notes", "widget:water/glass:s", "app:water",
                "widget:other/x:s", "app:other"), s.debugNames());
        s.apply(layout(1, tiles(BotLayout.Tile.widget("water", "glass", "m"), BotLayout.Tile.widget("notes", "today", null),
                BotLayout.Tile.app("notes"), BotLayout.Tile.app("water")), tiles(BotLayout.Tile.widget("notes", "count", null))), APPS);
        // Browser first (not placed), the bot's tiles in its order and sizes, notes/count removed, other's tiles after.
        assertEquals(Arrays.asList("browser", "widget:water/glass:m", "widget:notes/today:s", "app:notes", "app:water", "widget:other/x:s", "app:other"),
                s.debugNames());
        assertTrue(s.removed.contains("notes/count"));
        assertEquals(Integer.valueOf(1), s.appliedLayoutRevs.get("b1"));
        assertFalse(s.changedSinceLayout());
        assertEquals(Boolean.FALSE, s.changedSinceLayouts.get("b1"));
        // Named icons are the person's "shown" now (they stay through a pull).
        assertEquals(Boolean.TRUE, s.iconChoice.get("water"));
        s.reconcile(refs());
        assertEquals(Arrays.asList("browser", "widget:water/glass:m", "widget:notes/today:s", "app:notes", "app:water", "widget:other/x:s", "app:other"),
                s.debugNames());
    }

    @Test
    public void hiddenIconsGoButAnUnreachableAppKeepsItsIcon() {
        LayoutState s = state();
        // water's icon hidden, its widget shown: gone. notes: everything hidden: its icon stays (no way in), after the
        // named tiles.
        s.apply(layout(1, tiles(BotLayout.Tile.widget("water", "glass", null), BotLayout.Tile.browser()), tiles(BotLayout.Tile.app("water"),
                BotLayout.Tile.app("notes"), BotLayout.Tile.widget("notes", "today", null), BotLayout.Tile.widget("notes", "count", null))), APPS);
        assertEquals(Arrays.asList("widget:water/glass:s", "browser", "app:notes"), prefix(s, 3));
        assertFalse(s.items.contains(GridItem.app("water")));
        assertTrue(s.iconHidden("water"));
        assertTrue(s.fresh.isEmpty());
    }

    @Test
    public void aWidgetThatDoesNotOpenItsAppKeepsTheIcon() {
        LayoutState s = new LayoutState();
        s.manifests.put("srv", head("v1", null, specNoOpen("status")));
        s.reconcile(Arrays.asList(new LayoutState.AppRef("srv", 1)));
        s.apply(new BotLayout(1, "b1", 1, tiles(BotLayout.Tile.widget("srv", "status", null)), tiles(BotLayout.Tile.app("srv")), Arrays.asList("srv")),
                new HashSet<String>(Arrays.asList("srv")));
        // The only widget opens nothing: the icon stays, right after the named tiles.
        assertEquals(Arrays.asList("browser", "widget:srv/status:s", "app:srv"), s.debugNames());
    }

    @Test
    public void aTileNamedInNeitherListStaysWhereItIs() {
        LayoutState s = state();
        // A widget added after the revision was written: neither shown nor hidden by it.
        s.apply(layout(1, tiles(BotLayout.Tile.app("notes")), tiles(BotLayout.Tile.widget("notes", "today", null))), APPS);
        assertTrue(s.indexOf(GridItem.widget("notes", "count", AppManifest.Size.S)) >= 0);
        assertTrue(s.indexOf(GridItem.widget("water", "glass", AppManifest.Size.S)) >= 0);
        assertEquals(Arrays.asList("browser", "app:notes"), prefix(s, 2));
        assertEquals(Arrays.asList("browser", "app:notes", "widget:notes/count:s", "widget:water/glass:s", "app:water", "widget:other/x:s", "app:other"),
                s.debugNames());
    }

    @Test
    public void revisionsApplyOncePerBotOldestFirst() {
        LayoutState s = state();
        BotLayout mine = layout(2, tiles(BotLayout.Tile.app("notes")), tiles(), "b1", 10);
        BotLayout theirs = layout(1, tiles(BotLayout.Tile.widget("other", "x", null)), tiles(), "b2", 5);
        Map<String, String> noHeads = new HashMap<String, String>();
        List<BotLayout> ready = s.applicable(Arrays.asList(mine, theirs), noHeads);
        assertEquals(2, ready.size());
        assertEquals("b2", ready.get(0).bot);
        assertEquals("b1", ready.get(1).bot);
        for (BotLayout l : ready) s.apply(l, APPS);
        // The later one (mine) is first on the tab; theirs follows.
        assertEquals(Arrays.asList("browser", "app:notes", "widget:other/x:s"), prefix(s, 3));
        assertEquals(Integer.valueOf(2), s.appliedLayoutRevs.get("b1"));
        assertEquals(Integer.valueOf(1), s.appliedLayoutRevs.get("b2"));
        assertTrue(s.applicable(Arrays.asList(mine, theirs), noHeads).isEmpty());
        assertEquals(1, s.applicable(Arrays.asList(layout(3, tiles(), tiles(), "b1", 11)), noHeads).size());
        // A head this device has not read yet: wait. The head it has: go.
        Map<String, String> heads = new HashMap<String, String>();
        heads.put("notes", "v2");
        assertTrue(s.applicable(Arrays.asList(layout(3, tiles(), tiles(), "b1", 11)), heads).isEmpty());
        heads.put("notes", "v1");
        assertEquals(1, s.applicable(Arrays.asList(layout(3, tiles(), tiles(), "b1", 11)), heads).size());
        // An older revision than the applied one never applies.
        assertTrue(s.applicable(Arrays.asList(layout(1, tiles(), tiles(), "b1", 99)), noHeads).isEmpty());
    }

    @Test
    public void thePersonsChangeStaysUntilTheNextRevision() {
        LayoutState s = state();
        s.apply(layout(1, tiles(BotLayout.Tile.widget("notes", "today", null), BotLayout.Tile.app("notes")), tiles(BotLayout.Tile.widget("notes", "count", null))), APPS);
        // The person moves a tile, shows a widget back: kept, also through a pull's reconcile.
        // (Show Widget first: with the Browser no longer first, a widget shown again goes to the very top.)
        s.showWidget("notes", "count");
        assertTrue(s.move(s.indexOf(GridItem.app("notes")), 0));
        s.reconcile(refs());
        assertEquals(GridItem.app("notes"), s.items.get(0));
        assertFalse(s.removed.contains("notes/count"));
        // The bot's next revision wins again over what it names.
        s.apply(layout(2, tiles(BotLayout.Tile.browser(), BotLayout.Tile.widget("notes", "today", null)),
                tiles(BotLayout.Tile.widget("notes", "count", null), BotLayout.Tile.app("notes"))), APPS);
        assertEquals(Arrays.asList("browser", "widget:notes/today:s"), prefix(s, 2));
        assertTrue(s.removed.contains("notes/count"));
        assertFalse(s.items.contains(GridItem.app("notes")));
    }

    @Test
    public void tilesNotOnThisDeviceAreSkipped() {
        LayoutState s = state();
        s.apply(layout(1, tiles(BotLayout.Tile.app("gone"), BotLayout.Tile.widget("notes", "nope", null), BotLayout.Tile.widget("notes", "today", "l"),
                BotLayout.Tile.widget("notes", "today", null), BotLayout.Tile.app("notes"), new BotLayout.Tile("section", null, null, null)), tiles()), APPS);
        // L is not one of today's sizes: its default (s); the second today is a duplicate.
        assertEquals(Arrays.asList("browser", "widget:notes/today:s", "app:notes"), prefix(s, 3));
        int todays = 0;
        for (GridItem i : s.items) if ("notes/today".equals(i.widgetKey())) todays++;
        assertEquals(1, todays);
    }

    @Test
    public void aRemovedWidgetTheLayoutNamesComesBackAtItsSize() {
        LayoutState s = state();
        s.removeWidget("water", "glass");
        assertTrue(s.removed.contains("water/glass"));
        s.apply(layout(1, tiles(BotLayout.Tile.widget("water", "glass", "m")), tiles()), APPS);
        assertFalse(s.removed.contains("water/glass"));
        assertEquals(Arrays.asList("browser", "widget:water/glass:m"), prefix(s, 2));
    }

    @Test
    public void newTilesGoToTheTopWhenTheBrowserIsNotFirst() {
        LayoutState s = state();
        s.apply(layout(1, tiles(BotLayout.Tile.widget("water", "glass", null), BotLayout.Tile.browser()), tiles()), APPS);
        assertEquals(Arrays.asList("widget:water/glass:s", "browser"), prefix(s, 2));
        assertEquals(0, s.topIndex());
        // A new app arrives (newest): its widget and its icon come first, not after the Browser mid-tab.
        s.manifests.put("fresh", head("v1", null, spec("w")));
        List<LayoutState.AppRef> withNew = new ArrayList<LayoutState.AppRef>(Arrays.asList(new LayoutState.AppRef("fresh", 9)));
        withNew.addAll(refs());
        s.reconcile(withNew);
        assertEquals(Arrays.asList("widget:fresh/w:s", "app:fresh", "widget:water/glass:s", "browser"), prefix(s, 4));
        // Show Widget: back at the top too.
        s.removeWidget("notes", "today");
        s.showWidget("notes", "today");
        assertEquals(Arrays.asList("widget:notes/today:s", "widget:fresh/w:s"), prefix(s, 2));
        // The Browser first again: the top is right after it.
        assertTrue(s.moveToTop(GridItem.BROWSER));
        assertEquals(1, s.topIndex());
        s.removeWidget("water", "glass");
        s.showWidget("water", "glass");
        assertEquals(Arrays.asList("browser", "widget:water/glass:s"), prefix(s, 2));
    }

    @Test
    public void theReportListsTheTab() {
        List<BotLayout.Tile> t = state().reportTiles();
        assertEquals(BotLayout.Tile.browser(), t.get(0));
        assertEquals(BotLayout.Tile.widget("notes", "today", "s"), t.get(1));
        assertEquals(BotLayout.Tile.app("notes"), t.get(3));
        assertEquals("{\"tile\":\"widget\",\"app\":\"notes\",\"widget\":\"today\",\"size\":\"s\"}", Util.toJson(t.get(1).toJson()));
        assertEquals("{\"tile\":\"browser\"}", Util.toJson(t.get(0).toJson()));
    }

    @Test
    public void move() {
        LayoutState s = state();
        List<GridItem> before = new ArrayList<GridItem>(s.items);
        assertTrue(s.move(1, 4));
        assertEquals(before.get(1), s.items.get(4));
        assertEquals(before.size(), s.items.size());
        assertFalse(s.move(99, 0));
        assertFalse(s.move(2, 2));
        assertEquals(before.size(), s.items.size());
    }

    @Test
    public void moveToTopGoesRightAfterTheBrowser() {
        LayoutState s = state();
        GridItem other = GridItem.app("other");
        assertTrue(s.canMoveToTop(other));
        assertTrue(s.moveToTop(other));
        assertEquals(Arrays.asList("browser", "app:other"), prefix(s, 2));
        // First after the Browser already: no Move to Top; a widget is found at any size.
        assertFalse(s.canMoveToTop(other));
        assertFalse(s.moveToTop(other));
        assertTrue(s.moveToTop(GridItem.widget("water", "glass", AppManifest.Size.M)));
        assertEquals(Arrays.asList("browser", "widget:water/glass:s", "app:other"), prefix(s, 3));
        assertFalse(s.canMoveToTop(GridItem.BROWSER));
        assertFalse(s.canMoveToTop(GridItem.app("gone")));
        // A bot placed the Browser further down: the top is the very first place.
        s.apply(layout(1, tiles(BotLayout.Tile.widget("water", "glass", null), BotLayout.Tile.browser()), tiles()), APPS);
        assertEquals(Arrays.asList("widget:water/glass:s", "browser"), prefix(s, 2));
        assertTrue(s.canMoveToTop(GridItem.app("notes")));
        assertTrue(s.moveToTop(GridItem.app("notes")));
        assertEquals(Arrays.asList("app:notes", "widget:water/glass:s", "browser"), prefix(s, 3));
        assertFalse(s.canMoveToTop(GridItem.app("notes")));
        assertTrue(s.canMoveToTop(GridItem.BROWSER)); // the Browser, not first, can go back up
    }

    @Test
    public void theStateRoundTripsAndAnOldLayoutFileLoads() {
        LayoutState old = LayoutState.fromJson(Util.parseObject(Util.utf8("{\"version\": 1, \"items\": [], \"removed\": [], \"fresh\": [], \"manifests\": {\"a\": {\"version\": \"v1\", \"widgets\": []}}}")));
        assertTrue(old.openModeChoice.isEmpty());
        assertTrue(old.appliedLayoutRevs.isEmpty());
        assertFalse(old.changedSinceLayout());
        assertEquals("expand", old.openMode("x", false));
        assertNull(old.manifests.get("a").openMode);
        assertNull(old.manifests.get("a").cardHeight);
        // A new state keeps everything through the file.
        LayoutState s = state("fullscreen");
        s.manifests.put("water", new LayoutState.AppWidgets("v2", Arrays.asList(spec("glass")), true, true, AppManifest.PARSER_REVISION, null, 480.0));
        s.setOpenModeChoice("water", "fullscreen");
        s.setBotOpenMode(modes("other", "expand"));
        s.apply(layout(4, tiles(BotLayout.Tile.app("water")), tiles()), APPS);
        assertTrue(s.markPersonChanged());
        LayoutState again = LayoutState.fromJson(s.toJson());
        assertEquals(Util.toJson(s.toJson()), Util.toJson(again.toJson()));
        assertEquals("fullscreen", again.manifests.get("notes").openMode);
        assertEquals(480.0, again.cardHeight("water"), 0.001);
        assertEquals("fullscreen", again.openModeChoice.get("water"));
        assertEquals("expand", again.botOpenMode.get("other"));
        assertEquals(Integer.valueOf(4), again.appliedLayoutRevs.get("b1"));
        assertTrue(again.changedSinceLayout());
        // The earlier single flag: every applied bot's.
        JsonObject single = s.toJson();
        single.remove("changedSinceLayouts");
        single.addProperty("changedSinceLayout", true);
        assertEquals(Boolean.TRUE, LayoutState.fromJson(single).changedSinceLayouts.get("b1"));
        assertFalse(new LayoutState().markPersonChanged());
    }

    @Test
    public void changedFlagsArePerBot() {
        LayoutState s = state();
        s.apply(layout(1, tiles(BotLayout.Tile.app("notes")), tiles(), "b1", 1), APPS);
        s.apply(layout(1, tiles(BotLayout.Tile.widget("other", "x", null)), tiles(), "b2", 2), APPS);
        assertTrue(s.markPersonChanged());
        assertEquals(Boolean.TRUE, s.changedSinceLayouts.get("b1"));
        assertEquals(Boolean.TRUE, s.changedSinceLayouts.get("b2"));
        // b2's next revision clears only b2's.
        s.apply(layout(2, tiles(BotLayout.Tile.widget("other", "x", null)), tiles(), "b2", 3), APPS);
        assertEquals(Boolean.TRUE, s.changedSinceLayouts.get("b1"));
        assertEquals(Boolean.FALSE, s.changedSinceLayouts.get("b2"));
        assertTrue(s.changedSinceLayout());
    }

    // MARK: AppSync: the pull applies, the person's change is marked, the report

    static final String RELAY_JSON = "{\"widgets\": [{\"id\": \"today\", \"entry\": \"w.html\", \"sizes\": [\"s\", \"m\"]}]}";

    static final class Scheduled implements ReloadPolicy.Scheduler {
        final List<Runnable> work = new ArrayList<Runnable>();
        final List<Long> delays = new ArrayList<Long>();
        int cancelled;

        @Override
        public ReloadPolicy.Cancellable schedule(final Runnable r, long delayMs) {
            work.add(r);
            delays.add(delayMs);
            return new ReloadPolicy.Cancellable() {
                @Override
                public void cancel() {
                    cancelled++;
                    work.remove(r);
                }
            };
        }

        void runAll() {
            for (Runnable r : new ArrayList<Runnable>(work)) {
                work.remove(r);
                r.run();
            }
        }
    }

    static JsonObject layoutJson(int rev, String bot, long at, BotLayout.Tile[] tiles, BotLayout.Tile[] hidden, String... apps) {
        JsonObject o = new BotLayout(rev, bot, at, Arrays.asList(tiles), Arrays.asList(hidden), Arrays.asList(apps)).toJson();
        return o;
    }

    @Test
    public void aPullAppliesTheBotsLayoutOnceAndTheReportTellsTheBot() {
        FakeAppsPlugin plugin = new FakeAppsPlugin();
        plugin.create("notes", "Notes");
        plugin.push("notes", AppSyncTest.files("index.html", "<p>", "w.html", "<p>w", "relay.json", RELAY_JSON));
        plugin.create("water", "Water");
        plugin.push("water", AppSyncTest.files("index.html", "<p>", "w.html", "<p>w", "relay.json", RELAY_JSON));
        AppSyncTest.Recorder events = new AppSyncTest.Recorder();
        AppSync s = new AppSync(plugin, new AppCache(new FileStore.Memory(), "u1"), new ManualClock(1_764_000_000_000L), events);
        Scheduled scheduler = new Scheduled();
        s.setReporting(scheduler, "dev-1");
        s.pull("install");
        assertEquals(Arrays.asList("browser", "widget:water/today:s", "app:water", "widget:notes/today:s", "app:notes"), s.layout().debugNames());
        // The bot puts notes' widget first at M and hides water's icon.
        plugin.layouts.add(layoutJson(1, "botid", 5, new BotLayout.Tile[]{BotLayout.Tile.widget("notes", "today", "m")},
                new BotLayout.Tile[]{BotLayout.Tile.app("water")}, "notes", "water"));
        s.pull("event layout");
        assertEquals(Arrays.asList("browser", "widget:notes/today:m", "widget:water/today:s", "app:notes"), s.layout().debugNames());
        assertEquals(Integer.valueOf(1), s.layout().appliedLayoutRevs.get("botid"));
        // The report: 2 s after the change (one pending, the earlier ones cancelled).
        assertEquals(1, scheduler.work.size());
        assertEquals(Long.valueOf(AppSync.REPORT_DELAY_MS), scheduler.delays.get(scheduler.delays.size() - 1));
        scheduler.runAll();
        JsonObject report = plugin.reports.get(plugin.reports.size() - 1);
        assertEquals("dev-1", report.get("device").getAsString());
        assertEquals("android", report.get("platform").getAsString());
        assertEquals(1, report.getAsJsonObject("applied_revs").get("botid").getAsInt());
        assertFalse(report.get("changed").getAsBoolean());
        JsonArray tiles = report.getAsJsonArray("tiles");
        assertEquals("{\"tile\":\"widget\",\"app\":\"notes\",\"widget\":\"today\",\"size\":\"m\"}", Util.toJson(tiles.get(1)));
        assertEquals("expand", report.getAsJsonObject("open_modes").get("notes").getAsString());
        // An unchanged tab is not reported again.
        int reports = plugin.reports.size();
        assertTrue(s.reportLayout());
        assertEquals(reports, plugin.reports.size());
        // The same revision again: nothing changes.
        s.pull("again");
        assertEquals(Arrays.asList("browser", "widget:notes/today:m", "widget:water/today:s", "app:notes"), s.layout().debugNames());
        // The person's Move to Top stays and is reported as changed; Tap Opens too.
        assertTrue(s.moveToTop(GridItem.app("notes")));
        s.setOpenMode("water", "fullscreen");
        s.pull("again");
        assertEquals(Arrays.asList("browser", "app:notes", "widget:notes/today:m", "widget:water/today:s"), s.layout().debugNames());
        assertTrue(s.layout().changedSinceLayout());
        scheduler.runAll();
        assertTrue(plugin.reports.size() > reports);
        report = plugin.reports.get(plugin.reports.size() - 1);
        assertTrue(report.get("changed").getAsBoolean());
        assertTrue(report.getAsJsonObject("changed_by").get("botid").getAsBoolean());
        assertEquals("fullscreen", report.getAsJsonObject("open_modes").get("water").getAsString());
        // A new revision wins again.
        plugin.layouts.clear();
        plugin.layouts.add(layoutJson(2, "botid", 6, new BotLayout.Tile[]{BotLayout.Tile.widget("water", "today", null), BotLayout.Tile.app("water")},
                new BotLayout.Tile[]{}, "notes", "water"));
        s.pull("event layout");
        assertEquals(Arrays.asList("browser", "widget:water/today:s", "app:water", "app:notes", "widget:notes/today:m"), s.layout().debugNames());
        assertFalse(s.layout().changedSinceLayout());
    }

    @Test
    public void aDeferredLayoutWaitsAndAnOldPluginStopsTheReports() {
        FakeAppsPlugin plugin = new FakeAppsPlugin();
        plugin.noLayoutRoute = true;
        plugin.create("notes", "Notes");
        plugin.push("notes", AppSyncTest.files("index.html", "<p>", "w.html", "<p>w", "relay.json", RELAY_JSON));
        plugin.create("water", "Water");
        plugin.push("water", AppSyncTest.files("index.html", "<p>", "relay.json", "{}"));
        AppSync s = new AppSync(plugin, new AppCache(new FileStore.Memory(), "u1"), new ManualClock(1_764_000_000_000L), new AppSyncTest.Recorder());
        Scheduled scheduler = new Scheduled();
        s.setReporting(scheduler, "dev-1");
        s.pull("install");
        plugin.layouts.add(layoutJson(1, "botid", 5, new BotLayout.Tile[]{BotLayout.Tile.app("water")}, new BotLayout.Tile[]{}, "notes", "water"));
        // A card is up: the layout waits; when it goes, it applies.
        s.setLayoutApplyDeferred(true);
        s.pull("event layout");
        assertTrue(s.layout().appliedLayoutRevs.isEmpty());
        assertEquals(1, s.debugState().getAsJsonArray("botLayouts").size());
        assertTrue(s.debugState().get("layoutDeferred").getAsBoolean());
        s.setLayoutApplyDeferred(false);
        assertEquals(Integer.valueOf(1), s.layout().appliedLayoutRevs.get("botid"));
        assertEquals(Arrays.asList("browser", "app:water"), s.layout().debugNames().subList(0, 2));
        // The plugin has no report route: 404 once, then no more reports this session.
        scheduler.runAll();
        assertEquals(1, plugin.count("PUT v1/layout/device"));
        assertTrue(s.debugState().get("reportUnsupported").getAsBoolean());
        s.moveToTop(GridItem.app("notes"));
        scheduler.runAll();
        assertEquals(1, plugin.count("PUT v1/layout/device"));
        assertEquals("fullscreen", s.debugState().getAsJsonArray("apps").get(0).getAsJsonObject().get("iconOpenMode").getAsString());
    }

    @Test
    public void theRecordsOpenModeComesThroughThePull() {
        FakeAppsPlugin plugin = new FakeAppsPlugin();
        plugin.create("notes", "Notes");
        plugin.push("notes", AppSyncTest.files("index.html", "<p>", "w.html", "<p>w", "relay.json",
                "{\"open_mode\": \"fullscreen\", \"card_height\": 500, \"widgets\": [{\"id\": \"today\", \"entry\": \"w.html\", \"sizes\": [\"s\"]}]}"));
        AppSync s = new AppSync(plugin, new AppCache(new FileStore.Memory(), "u1"), new ManualClock(1_764_000_000_000L), new AppSyncTest.Recorder());
        s.pull("install");
        assertEquals("fullscreen", s.openMode("notes", false));
        assertEquals(500.0, s.cardHeight("notes"), 0.001);
        s.setOpenMode("notes", "expand");
        assertEquals("expand", s.openMode("notes", false));
        // The bot PATCHes open_mode: its newer instruction wins over the person's choice.
        plugin.apps.get("notes").openMode = "fullscreen";
        s.pull("event meta");
        assertEquals("fullscreen", s.openMode("notes", false));
        JsonObject app = s.debugState().getAsJsonArray("apps").get(0).getAsJsonObject();
        assertEquals("fullscreen", app.get("botOpenMode").getAsString());
        assertEquals("fullscreen", app.get("manifestOpenMode").getAsString());
        assertEquals("", app.get("openModeChoice").getAsString());
        assertEquals(500.0, app.get("cardHeight").getAsDouble(), 0.001);
    }

    // MARK: the card

    @Test
    public void theCardRestsAboveTheTabBarAtTheGridsWidth() {
        float[] r = CardGeometry.restRect(402, 874, 116, 83, 20, null);
        assertEquals(362f, r[2], 0.001);
        assertEquals(20f, r[0], 0.001);
        assertEquals(874f - 83f - 12f, r[1] + r[3], 0.001);
        assertEquals(Math.round((874f - 83f - 12f - 116f - 12f) * 0.72f), r[3], 0.001);
        // card_height, clamped to the space; never under the top bar.
        assertEquals(300f, CardGeometry.restRect(402, 874, 116, 83, 20, 300.0)[3], 0.001);
        assertEquals(116f + 12f, CardGeometry.restRect(402, 874, 116, 83, 20, 900.0)[1], 0.001);
        // Wide: at most 560, centred.
        // Below 700: at most 560, centred horizontally, at the bottom.
        float[] mid = CardGeometry.restRect(690, 900, 70, 60, 20, null);
        assertEquals(560f, mid[2], 0.001);
        assertEquals(345f, mid[0] + mid[2] / 2f, 0.001);
        assertEquals(900f - 60f - 12f, mid[1] + mid[3], 0.001);
        // A tablet (700 and wider, as iOS): centred, 560 wide below a 1060 window, 640 from 1060; centred vertically
        // only when the space is at least 700, else pinned above the bottom bar; at most 800 tall.
        float[] wide = CardGeometry.restRect(1024, 768, 70, 60, 20, null);
        assertEquals(560f, wide[2], 0.001);
        assertEquals(512f, wide[0] + wide[2] / 2f, 0.001);
        assertEquals(768f - 60f - 12f, wide[1] + wide[3], 0.001); // space 614 < 700: pinned
        float[] big = CardGeometry.restRect(1366, 1024, 70, 60, 20, null);
        assertEquals(640f, big[2], 0.001);
        float space = 1024f - 60f - 12f - (70f + 12f);
        assertEquals(Math.round(space * 0.72f), big[3], 0.001);
        assertEquals(70f + 12f + (float) Math.floor((space - big[3]) / 2f), big[1], 0.001);
        float[] tall = CardGeometry.restRect(1024, 1366, 70, 60, 20, null);
        assertEquals(800f, tall[3], 0.001);
        assertEquals(800f, CardGeometry.restRect(1024, 1366, 70, 60, 20, 900.0)[3], 0.001);
        // The keyboard is a taller bottom: the card rises above it.
        float[] up = CardGeometry.restRect(402, 874, 116, 340, 20, null);
        assertEquals(874f - 340f - 12f, up[1] + up[3], 0.001);
    }

    @Test
    public void theCurves() {
        assertEquals(0f, CardGeometry.spring(0f), 0f);
        assertEquals(1f, CardGeometry.spring(1f), 0f);
        float peak = 0f;
        for (int i = 0; i <= 1000; i++) peak = Math.max(peak, CardGeometry.spring(i / 1000f));
        // About 1% over (the demo's curve peaks at 1.01), never more than 2%.
        assertTrue("peak " + peak, peak > 1.005f && peak < 1.02f);
        assertEquals(1f, CardGeometry.spring(0.999f), 0.002f);
        // The close: cubic-bezier(0.2, 0, 0, 1), monotone, no overshoot.
        float last = 0f;
        for (int i = 0; i <= 100; i++) {
            float v = CardGeometry.closeCurve(i / 100f);
            assertTrue(v >= last - 1e-6f && v <= 1f);
            last = v;
        }
        assertEquals(0.5f, CardGeometry.closeCurve(0.5f), 0.5f);
        assertTrue(CardGeometry.closeCurve(0.3f) > 0.5f); // fast start, long tail
        // The swipe's release.
        assertTrue(CardGeometry.finishSwipe(0.1f, 900f));
        assertTrue(CardGeometry.finishSwipe(0.4f, 0f));
        assertFalse(CardGeometry.finishSwipe(0.4f, -400f));
        assertFalse(CardGeometry.finishSwipe(0.2f, 100f));
        assertEquals(200f, CardGeometry.swipeDistance(100f), 0f);
        assertEquals(350f, CardGeometry.swipeDistance(500f), 0.001f);
    }

    @Test
    public void widgetsFillTheirSlot() {
        GridPacker.Metrics phone = new GridPacker.Metrics(362);
        // The home screen's proportions (owner 2026-12-06): S square, M 2 S + gutter × S, L 2 S + gap each way.
        assertEquals(171f, phone.glassSize(AppManifest.Size.S)[0], 0.001);
        assertEquals(171f, phone.glassSize(AppManifest.Size.S)[1], 0.001);
        assertEquals(362f, phone.glassSize(AppManifest.Size.M)[0], 0.001);
        assertEquals(171f, phone.glassSize(AppManifest.Size.M)[1], 0.001);
        assertEquals(362f, phone.glassSize(AppManifest.Size.L)[0], 0.001);
        assertEquals(358f, phone.glassSize(AppManifest.Size.L)[1], 0.001);
        // Snapshots of the square tiles are not shown.
        assertNull(WidgetReports.SnapshotMeta.fromJson(Util.parseObject(Util.utf8("{\"rev\": 2, \"version\": \"v1\", \"width\": 1, \"height\": 1}"))));
    }
}
