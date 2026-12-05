package org.relaychat.agent.apps;

import com.google.gson.JsonObject;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * A screen per device (iOS docs/relay-apps-layout.md §2b, plugin 0.12.1): revisions with a {@code target}, the most
 * specific one per bot applied on a device, {@code tiles_kept}, the revisions' open-mode layer and its precedence,
 * {@code widgets_first}, and the device's screen in its report.
 */
public class AppsPerDeviceTest {
    static final String ME = "dev-me";

    static BotLayout rev(int rev, String bot, String target, List<BotLayout.Tile> tiles, Map<String, String> modes, Boolean widgetsFirst, boolean kept) {
        List<String> apps = bot.equals("b1") ? Arrays.asList("notes", "water") : Arrays.asList("other");
        return new BotLayout(rev, bot, rev, tiles, new ArrayList<BotLayout.Tile>(), apps, target, modes, widgetsFirst, false, kept);
    }

    static BotLayout rev(int rev, String target, BotLayout.Tile... tiles) {
        return rev(rev, "b1", target, Arrays.asList(tiles), null, null, false);
    }

    static Map<String, String> modes(String... kv) {
        Map<String, String> m = new HashMap<String, String>();
        for (int i = 0; i < kv.length; i += 2) m.put(kv[i], kv[i + 1]);
        return m;
    }

    static final Map<String, String> NO_HEADS = new HashMap<String, String>();

    @Test
    public void decodingTargetsAndTheNewFields() {
        String raw = "{\"apps\": [], \"layouts\": [{\"rev\": 4, \"bot\": \"b\", \"set_at\": 1, \"target\": \"device:abc\", \"tiles\": [], \"hidden\": [], \"apps\": [\"a\"],"
                + " \"open_modes\": {\"a\": \"fullscreen\", \"z\": \"sideways\"}, \"widgets_first\": true, \"generated\": true, \"tiles_kept\": true},"
                + " {\"rev\": 2, \"bot\": \"b\", \"tiles\": [], \"apps\": []}, {\"rev\": 3, \"bot\": \"b\", \"target\": \"\", \"tiles\": []}]}";
        AppSummary.Listed listed = AppSummary.decodeListAndLayouts(Util.utf8(raw));
        BotLayout l = listed.layouts.get(0);
        assertEquals("device:abc", l.target);
        assertEquals(modes("a", "fullscreen"), l.openModes);
        assertEquals(Boolean.TRUE, l.widgetsFirst);
        assertTrue(l.generated);
        assertTrue(l.tilesKept);
        // Absent and "" are all; absent widgets_first is null (unchanged).
        assertEquals("all", listed.layouts.get(1).target);
        assertEquals("all", listed.layouts.get(2).target);
        assertNull(listed.layouts.get(1).widgetsFirst);
        assertFalse(listed.layouts.get(1).tilesKept);
        // The round trip keeps them.
        BotLayout again = BotLayout.fromJson(l.toJson());
        assertEquals(l.toJson(), again.toJson());
    }

    @Test
    public void theMostSpecificRevisionAppliesPerBot() {
        BotLayout all = rev(1, "all"), phone = rev(2, "phone"), tablet = rev(3, "tablet"), mine = rev(4, "device:" + ME), other = rev(5, "device:else");
        BotLayout b2all = rev(7, "b2", "", new ArrayList<BotLayout.Tile>(), null, null, false), b2tablet = rev(6, "b2", "tablet", new ArrayList<BotLayout.Tile>(), null, null, false);
        List<BotLayout> list = Arrays.asList(all, phone, tablet, mine, other, b2all, b2tablet);
        // This device's own revision first; another device's never.
        List<BotLayout> eff = LayoutState.effective(list, ME, "phone");
        assertEquals(2, eff.size());
        assertEquals(4, find(eff, "b1").rev);
        // b2: a phone gets all (the tablet's is not for it); a tablet gets its form's even though all is newer.
        assertEquals(7, find(eff, "b2").rev);
        assertEquals(6, find(LayoutState.effective(list, ME, "tablet"), "b2").rev);
        // Without its own: its form, then all.
        assertEquals(2, find(LayoutState.effective(list, "dev-2", "phone"), "b1").rev);
        assertEquals(3, find(LayoutState.effective(list, "dev-2", "tablet"), "b1").rev);
        assertEquals(1, find(LayoutState.effective(Arrays.asList(all, tablet), "dev-2", "phone"), "b1").rev);
        // Nothing for this device: none for the bot. An unknown target is never for it.
        assertTrue(LayoutState.effective(Arrays.asList(tablet, other, rev(9, "watch")), "dev-2", "phone").isEmpty());
        // A device with no id or form (before the host said): only all.
        assertEquals(1, find(LayoutState.effective(list, null, null), "b1").rev);
    }

    static BotLayout find(List<BotLayout> list, String bot) {
        for (BotLayout l : list) if (l.bot.equals(bot)) return l;
        return null;
    }

    @Test
    public void aRevisionForTheOtherFormIsNotAppliedAndOwnIsOnce() {
        LayoutState s = AppsLayoutTest.state();
        List<BotLayout> list = Arrays.asList(rev(2, "tablet", BotLayout.Tile.app("water")));
        assertTrue(s.applicable(list, NO_HEADS, ME, "phone").isEmpty());
        assertEquals(1, s.applicable(list, NO_HEADS, ME, "tablet").size());
        // The device's own: applied once.
        list = Arrays.asList(rev(2, "tablet", BotLayout.Tile.app("water")), rev(3, "device:" + ME, BotLayout.Tile.app("other")));
        List<BotLayout> ready = s.applicable(list, NO_HEADS, ME, "phone");
        assertEquals(1, ready.size());
        s.apply(ready.get(0), AppsLayoutTest.APPS);
        assertEquals(Arrays.asList("browser", "app:other"), AppsLayoutTest.prefix(s, 2));
        assertTrue(s.applicable(list, NO_HEADS, ME, "phone").isEmpty());
        // A later all (it removed the narrower ones on the server) applies again.
        assertEquals(1, s.applicable(Arrays.asList(rev(5, "all", BotLayout.Tile.app("notes"))), NO_HEADS, ME, "phone").size());
    }

    @Test
    public void tilesKeptChangesOnlyOpenModesAndWidgetsFirst() {
        LayoutState s = AppsLayoutTest.state();
        s.removeWidget("water", "glass");
        List<String> before = s.debugNames();
        s.apply(rev(3, "b1", "device:" + ME, new ArrayList<BotLayout.Tile>(), modes("notes", "fullscreen"), true, true), AppsLayoutTest.APPS);
        assertEquals(before, s.debugNames());
        assertTrue(s.removed.contains("water/glass"));
        assertEquals("fullscreen", s.openMode("notes", false));
        assertTrue(s.widgetsFirst);
        assertEquals(Integer.valueOf(3), s.appliedLayoutRevs.get("b1"));
        // The person's change to the arrangement stays marked: an open-modes-only revision did not arrange the tab.
        assertTrue(s.markPersonChanged());
        s.apply(rev(4, "b1", "device:" + ME, new ArrayList<BotLayout.Tile>(), modes("notes", "expand"), null, true), AppsLayoutTest.APPS);
        assertEquals(Boolean.TRUE, s.changedSinceLayouts.get("b1"));
        assertEquals(Integer.valueOf(4), s.appliedLayoutRevs.get("b1"));
        // A full revision clears it.
        s.apply(rev(5, "b1", "device:" + ME, Arrays.asList(BotLayout.Tile.app("notes")), null, null, false), AppsLayoutTest.APPS);
        assertEquals(Boolean.FALSE, s.changedSinceLayouts.get("b1"));
    }

    @Test
    public void aKeptRevisionAppliesItsTilesBelowItsBaseRev() {
        BotLayout kept = new BotLayout(7, "b1", 7, Arrays.asList(BotLayout.Tile.app("water"), BotLayout.Tile.widget("notes", "today", "m")),
                new ArrayList<BotLayout.Tile>(), Arrays.asList("notes", "water"), "phone", modes("notes", "fullscreen"), null, false, true, 5);
        assertEquals(5, BotLayout.fromJson(kept.toJson()).baseRev);
        // A device that never applied rev 5 (the revision whose tiles it carries): a full apply of those tiles.
        LayoutState fresh = AppsLayoutTest.state();
        fresh.apply(kept, AppsLayoutTest.APPS);
        assertEquals(Arrays.asList("browser", "app:water", "widget:notes/today:m"), AppsLayoutTest.prefix(fresh, 3));
        assertEquals("fullscreen", fresh.openMode("notes", false));
        assertEquals(Integer.valueOf(7), fresh.appliedLayoutRevs.get("b1"));
        // A device at rev 5 (or later): the modes only, its arrangement stays.
        LayoutState current = AppsLayoutTest.state();
        current.apply(rev(5, "phone", BotLayout.Tile.app("other")), AppsLayoutTest.APPS);
        List<String> before = current.debugNames();
        current.apply(kept, AppsLayoutTest.APPS);
        assertEquals(before, current.debugNames());
        assertEquals("fullscreen", current.openMode("notes", false));
        assertEquals(Integer.valueOf(7), current.appliedLayoutRevs.get("b1"));
        // Absent base_rev counts as 0: any device keeps its arrangement.
        LayoutState none = AppsLayoutTest.state();
        List<String> plain = none.debugNames();
        none.apply(rev(8, "b1", "phone", Arrays.asList(BotLayout.Tile.app("water")), modes("water", "fullscreen"), null, true), AppsLayoutTest.APPS);
        assertEquals(plain, none.debugNames());
    }

    @Test
    public void theRevisionsOpenModesComeAfterThePersonAndBeforeTheRecord() {
        LayoutState s = AppsLayoutTest.state("expand");
        s.setBotOpenMode(modes("notes", "expand", "water", "fullscreen"));
        s.apply(rev(1, "b1", "phone", new ArrayList<BotLayout.Tile>(), modes("notes", "fullscreen", "water", "expand"), null, true), AppsLayoutTest.APPS);
        // The revision over the record (and the manifest's expand).
        assertEquals("fullscreen", s.openMode("notes", false));
        assertEquals("expand", s.openMode("water", true));
        // The person over the revision.
        s.setOpenModeChoice("notes", "expand");
        assertEquals("expand", s.openMode("notes", false));
        // The same modes again keep the person's choice.
        s.apply(rev(2, "b1", "phone", new ArrayList<BotLayout.Tile>(), modes("notes", "fullscreen", "water", "expand"), null, true), AppsLayoutTest.APPS);
        assertEquals("expand", s.openModeChoice.get("notes"));
        // A revision that changes notes' mode drops the person's choice for it (only for it).
        s.setOpenModeChoice("water", "fullscreen");
        s.apply(rev(3, "b1", "phone", new ArrayList<BotLayout.Tile>(), modes("notes", "expand", "water", "expand"), null, true), AppsLayoutTest.APPS);
        assertNull(s.openModeChoice.get("notes"));
        assertEquals("fullscreen", s.openModeChoice.get("water"));
        // A revision without a mode for an app clears the layer for it: the record's again; clearing keeps the choice.
        s.setOpenModeChoice("notes", "fullscreen");
        s.apply(rev(4, "b1", "phone", new ArrayList<BotLayout.Tile>(), modes("water", "expand"), null, true), AppsLayoutTest.APPS);
        assertNull(s.layoutOpenMode.get("notes"));
        assertEquals("fullscreen", s.openModeChoice.get("notes"));
        s.setOpenModeChoice("notes", null);
        assertEquals("expand", s.openMode("notes", false)); // the record's
        // Another bot's revision leaves this bot's apps alone.
        s.apply(rev(5, "b2", "all", new ArrayList<BotLayout.Tile>(), modes("other", "fullscreen"), null, true), AppsLayoutTest.APPS);
        assertEquals("expand", s.layoutOpenMode.get("water"));
        assertEquals("fullscreen", s.openMode("other", false));
        // Kept through the file.
        LayoutState again = LayoutState.fromJson(s.toJson());
        assertEquals(s.layoutOpenMode, again.layoutOpenMode);
    }

    @Test
    public void widgetsFirstOrdersWidgetsThenIcons() {
        LayoutState s = AppsLayoutTest.state();
        assertFalse(s.widgetsFirst);
        assertEquals(s.debugNames(), names(s.displayItems()));
        s.apply(rev(1, "b1", "tablet", Arrays.asList(BotLayout.Tile.app("notes"), BotLayout.Tile.widget("water", "glass", "m")), null, true, false), AppsLayoutTest.APPS);
        // Stored: the revision's order; shown: widgets first, then icons, each group in that order.
        assertEquals(Arrays.asList("browser", "app:notes", "widget:water/glass:m"), AppsLayoutTest.prefix(s, 3));
        assertEquals(Arrays.asList("widget:water/glass:m", "widget:notes/today:s", "widget:notes/count:s", "widget:other/x:s",
                "browser", "app:notes", "app:water", "app:other"), names(s.displayItems()));
        // The report lists the stored order (as iOS: the bot may PUT what it reads back).
        assertEquals(BotLayout.Tile.browser(), s.reportTiles().get(0));
        assertEquals(BotLayout.Tile.app("notes"), s.reportTiles().get(1));
        // Absent: unchanged; false: off.
        s.apply(rev(2, "b1", "tablet", new ArrayList<BotLayout.Tile>(), null, null, true), AppsLayoutTest.APPS);
        assertTrue(s.widgetsFirst);
        assertTrue(LayoutState.fromJson(s.toJson()).widgetsFirst);
        s.apply(rev(3, "b1", "tablet", new ArrayList<BotLayout.Tile>(), null, false, true), AppsLayoutTest.APPS);
        assertFalse(s.widgetsFirst);
        assertEquals(s.debugNames(), names(s.displayItems()));
    }

    static List<String> names(List<GridItem> items) {
        List<String> out = new ArrayList<String>();
        for (GridItem i : items) out.add(i.debugName());
        return out;
    }

    @Test
    public void theDeviceReportsItsScreenAndAppliesItsOwnRevision() {
        FakeAppsPlugin plugin = new FakeAppsPlugin();
        plugin.create("notes", "Notes");
        plugin.push("notes", AppSyncTest.files("index.html", "<p>", "w.html", "<p>w", "relay.json", AppsLayoutTest.RELAY_JSON));
        plugin.create("water", "Water");
        plugin.push("water", AppSyncTest.files("index.html", "<p>", "w.html", "<p>w", "relay.json", AppsLayoutTest.RELAY_JSON));
        AppSync s = new AppSync(plugin, new AppCache(new FileStore.Memory(), "u1"), new ManualClock(1_764_000_000_000L), new AppSyncTest.Recorder());
        AppsLayoutTest.Scheduled scheduler = new AppsLayoutTest.Scheduled();
        s.setReporting(scheduler, ME);
        s.setDeviceInfo(AppSync.DeviceInfo.of(400, 400, 400, 860, "Pixel 9 Pro Fold"));
        s.pull("install");
        // The list asks for the per-device revisions (an older build would apply every target's).
        assertEquals("layout_targets=1", plugin.listQueries.get(0));
        // A tablet revision (not for this phone) and this device's own.
        plugin.layouts.add(new BotLayout(1, "botid", 5, Arrays.asList(BotLayout.Tile.app("water")), new ArrayList<BotLayout.Tile>(), Arrays.asList("notes", "water"),
                "tablet", null, null, true, false).toJson());
        s.pull("event layout");
        assertTrue(s.layout().appliedLayoutRevs.isEmpty());
        plugin.layouts.add(new BotLayout(2, "botid", 6, new ArrayList<BotLayout.Tile>(), new ArrayList<BotLayout.Tile>(), Arrays.asList("notes", "water"),
                "device:" + ME, modes("notes", "fullscreen"), true, false, true).toJson());
        s.pull("event layout");
        assertEquals(Integer.valueOf(2), s.layout().appliedLayoutRevs.get("botid"));
        assertEquals("fullscreen", s.openMode("notes", false));
        JsonObject st = s.debugState();
        assertEquals(2, st.getAsJsonObject("effectiveRevs").get("botid").getAsInt());
        assertTrue(st.get("widgetsFirst").getAsBoolean());
        scheduler.runAll();
        JsonObject report = plugin.reports.get(plugin.reports.size() - 1);
        assertEquals("phone", report.get("form").getAsString());
        assertEquals("compact", report.get("size_class").getAsString());
        assertEquals(400, report.getAsJsonObject("screen").get("w").getAsInt());
        assertEquals(860, report.getAsJsonObject("screen").get("h").getAsInt());
        assertEquals("Pixel 9 Pro Fold", report.get("model").getAsString());
        // Unfolded: a tablet (smallest width 600 or more), the tab regular; portrait dp; the tablet revision is older
        // than the device's own, so nothing new applies.
        s.setDeviceInfo(AppSync.DeviceInfo.of(673, 841, 841, 673, "Pixel 9 Pro Fold"));
        assertEquals("tablet", s.deviceInfo().form);
        assertEquals(673, s.deviceInfo().screenW);
        assertEquals(Integer.valueOf(2), s.layout().appliedLayoutRevs.get("botid"));
        scheduler.runAll();
        report = plugin.reports.get(plugin.reports.size() - 1);
        assertEquals("tablet", report.get("form").getAsString());
        assertEquals("regular", report.get("size_class").getAsString());
    }
}
