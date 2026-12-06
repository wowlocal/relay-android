package org.relaychat.agent.apps;

import com.google.gson.JsonObject;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

/** The launcher menu's recents (docs relay-nav-activity-hub.md §3): last 8 apps, last 4 widgets, persistence, the menu's apps. */
public class AppsRecentsTest {
    final FileStore.Memory files = new FileStore.Memory();
    final ManualClock clock = new ManualClock(1_700_000_000_000L);

    AppsRecents recents() {
        return new AppsRecents(files, "acc", clock);
    }

    static AppSummary app(String id, long createdAt, long updatedAt, String head) {
        JsonObject o = new JsonObject();
        o.addProperty("id", id);
        o.addProperty("name", id.toUpperCase());
        o.addProperty("head", head);
        o.addProperty("created_at", createdAt);
        o.addProperty("updated_at", updatedAt);
        return AppSummary.fromJson(o);
    }

    @Test
    public void appsMostRecentFirstWithoutRepeatsUpTo8() {
        AppsRecents r = recents();
        for (int i = 1; i <= 10; i++) r.appUsed("app" + i);
        assertEquals(Arrays.asList("app10", "app9", "app8", "app7", "app6", "app5", "app4", "app3"), r.apps());
        r.appUsed("app5");
        assertEquals(Arrays.asList("app5", "app10", "app9", "app8", "app7", "app6", "app4", "app3"), r.apps());
        r.appUsed("");
        r.appUsed(null);
        assertEquals(8, r.apps().size());
    }

    @Test
    public void widgetsAsAppSlashWidgetUpTo4() {
        AppsRecents r = recents();
        r.widgetUsed("water", "today");
        r.widgetUsed("water", "week");
        r.widgetUsed("run", "today");
        r.widgetUsed("water", "today");
        r.widgetUsed("chess", "board");
        r.widgetUsed("news", "top");
        r.widgetUsed("bad/app", "x"); // ignored
        List<String[]> w = r.widgets();
        assertEquals(4, w.size());
        assertArrayEquals(new String[]{"news", "top"}, w.get(0));
        assertArrayEquals(new String[]{"chess", "board"}, w.get(1));
        assertArrayEquals(new String[]{"water", "today"}, w.get(2));
        assertArrayEquals(new String[]{"run", "today"}, w.get(3));
        assertEquals("news/top", r.toJson().getAsJsonArray("widgets").get(0).getAsString());
        // Widgets are not apps.
        assertEquals(0, r.apps().size());
    }

    @Test
    public void forgetAppDropsItAndItsWidgets() {
        AppsRecents r = recents();
        r.appUsed("water");
        r.appUsed("run");
        r.widgetUsed("water", "today");
        r.widgetUsed("run", "today");
        r.widgetUsed("water-2", "x"); // another app with the same prefix stays
        r.forgetApp("water");
        assertEquals(Arrays.asList("run"), r.apps());
        assertEquals(2, r.widgets().size());
        assertArrayEquals(new String[]{"water-2", "x"}, r.widgets().get(0));
        assertArrayEquals(new String[]{"run", "today"}, r.widgets().get(1));
        assertEquals(Arrays.asList("run"), recents().apps());
    }

    @Test
    public void persistedAndSavedOnlyOnChange() {
        AppsRecents r = recents();
        r.appUsed("a");
        r.appUsed("b");
        r.widgetUsed("a", "w");
        assertEquals(Arrays.asList("b", "a"), recents().apps());
        assertArrayEquals(new String[]{"a", "w"}, recents().widgets().get(0));
        assertEquals(clock.wallMs(), recents().toJson().get("updated_at").getAsLong());
        int writes = files.writes;
        r.appUsed("b"); // already first
        r.widgetUsed("a", "w");
        r.forgetApp("zzz");
        assertEquals(writes, files.writes);
        assertEquals(Arrays.asList("relay-apps/acc/recents.json"), files.paths());
    }

    @Test
    public void corruptFileIsEmpty() {
        files.write("relay-apps/acc/recents.json", Util.utf8("[]"));
        assertEquals(0, recents().apps().size());
        files.write("relay-apps/acc/recents.json", Util.utf8("{\"apps\":[1,\"a\",\"a\",\"\"],\"widgets\":[\"nowidget\",\"/x\",\"a/w\",5]}"));
        AppsRecents r = recents();
        assertEquals(Arrays.asList("a"), r.apps());
        assertEquals(1, r.widgets().size());
        assertArrayEquals(new String[]{"a", "w"}, r.widgets().get(0));
    }

    @Test
    public void launcherAppsAreTheRecentsThatStillExistAndHaveAPage() {
        List<AppSummary> all = Arrays.asList(app("water", 1, 10, "v1"), app("run", 2, 30, "v2"), app("chess", 3, 20, "v1"),
                app("clock", 4, 40, "v1"));
        List<String> recents = Arrays.asList("gone", "chess", "clock", "water", "run");
        assertEquals(Arrays.asList("chess", "clock", "water"), AppsRecents.launcherApps(recents, all, 3));
        // clock is widget-only (no page).
        assertEquals(Arrays.asList("chess", "water", "run"),
                AppsRecents.launcherApps(recents, all, new HashSet<String>(Arrays.asList("water", "run", "chess")), 4));
        assertEquals(0, AppsRecents.launcherApps(recents, all, 0).size());
    }

    @Test
    public void withoutRecentsTheNewestApps() {
        List<AppSummary> all = Arrays.asList(app("water", 1, 10, "v1"), app("run", 2, 30, "v2"), app("chess", 5, 30, "v1"),
                app("clock", 4, 40, "v1"), app("empty", 9, 99, ""));
        // updated_at desc, then created_at desc; an app never pushed is left out.
        assertEquals(Arrays.asList("clock", "chess", "run", "water"),
                AppsRecents.launcherApps(Collections.<String>emptyList(), all, 4));
        assertEquals(Arrays.asList("clock", "chess"), AppsRecents.launcherApps(null, all, 2));
        // Recents that are all gone count as none.
        assertEquals(Arrays.asList("clock"), AppsRecents.launcherApps(Arrays.asList("gone"), all, 1));
        // Only apps with a page.
        assertEquals(Arrays.asList("run", "water"),
                AppsRecents.launcherApps(new ArrayList<String>(), all, new HashSet<String>(Arrays.asList("water", "run")), 4));
    }
}
