package org.relaychat.agent.apps;

import com.google.gson.JsonObject;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Widget-only apps (docs/relay/AGENT-BROWSER.md §20): relay.json {@code "page": false} and a widget's {@code "opens":
 * false}; the parser, the layout's icons (none, the fallback), the layout file, and the sync's re-read and badges.
 */
public class WidgetOnlyAppsTest {
    /** A widget-only app's version: no index.html. */
    static final Set<String> NO_INDEX = new HashSet<String>(Arrays.asList("widget.html", "relay.json"));

    static AppManifest.Parsed parse(String json, Set<String> files) {
        return AppManifest.parse(Util.utf8(json), files);
    }

    static AppManifest.Parsed parse(String json) {
        return parse(json, ManifestAndModelsTest.FILES);
    }

    static final String W = "{\"id\":\"status\",\"name\":\"Server\",\"entry\":\"widget.html\",\"sizes\":[\"s\",\"m\"],\"interactive\":true}";

    // MARK: the parser

    @Test
    public void pageFalseMakesEveryWidgetOpenNothing() {
        AppManifest.Parsed p = parse("{\"page\": false, \"widgets\": [" + W + ", {\"id\":\"b\",\"entry\":\"widget.html\",\"sizes\":[\"s\"],\"opens\":true,\"open\":\"/x\"}]}");
        assertTrue(p.problems.toString(), p.problems.isEmpty());
        assertFalse(p.manifest.page);
        assertEquals(2, p.manifest.widgets.size());
        AppManifest.Widget status = p.manifest.widgets.get(0);
        assertEquals("Server", status.name);
        assertTrue(status.interactive);
        assertFalse("page: false: the widget opens nothing", status.opens);
        assertFalse("opens: true cannot bring back a page the app does not have", p.manifest.widgets.get(1).opens);
    }

    @Test
    public void pageTrueOrAbsentKeepsThePageAndOpens() {
        AppManifest.Parsed absent = parse("{\"widgets\": [" + W + "]}");
        assertTrue(absent.problems.isEmpty());
        assertTrue(absent.manifest.page);
        assertTrue(absent.manifest.widgets.get(0).opens);
        AppManifest.Parsed yes = parse("{\"page\": true, \"widgets\": [" + W + "]}");
        assertTrue(yes.problems.isEmpty());
        assertTrue(yes.manifest.page);
        assertTrue(yes.manifest.widgets.get(0).opens);
        assertEquals(absent.manifest, yes.manifest);
        assertTrue("no relay.json keys at all", parse("{}").manifest.page);
    }

    @Test
    public void aNonBoolPageIsAProblemAndCountsAsTrue() {
        for (String bad : new String[]{"\"false\"", "0", "null", "[]", "{}"}) {
            AppManifest.Parsed p = parse("{\"page\": " + bad + ", \"widgets\": [" + W + "]}");
            assertEquals(bad, Arrays.asList("page must be true or false"), p.problems);
            assertTrue(bad, p.manifest.page);
            assertTrue(bad, p.manifest.widgets.get(0).opens);
        }
    }

    @Test
    public void opensFalseOnOneWidgetOfAnAppWithAPage() {
        AppManifest.Parsed p = parse("{\"widgets\": [{\"id\":\"a\",\"entry\":\"widget.html\",\"sizes\":[\"s\"],\"opens\":false,\"open\":\"/x\"},"
                + "{\"id\":\"b\",\"entry\":\"widget.html\",\"sizes\":[\"s\"],\"opens\":true}]}");
        assertTrue(p.problems.toString(), p.problems.isEmpty());
        assertTrue(p.manifest.page);
        assertFalse(p.manifest.widgets.get(0).opens);
        assertEquals("the open path is kept (ignored while it does not open)", "/x", p.manifest.widgets.get(0).open);
        assertTrue(p.manifest.widgets.get(1).opens);
        // A non-bool opens: a problem, and the widget still opens.
        AppManifest.Parsed bad = parse("{\"widgets\": [{\"id\":\"a\",\"entry\":\"widget.html\",\"sizes\":[\"s\"],\"opens\":\"no\"}]}");
        assertEquals(Arrays.asList("widgets[0].opens must be true or false"), bad.problems);
        assertEquals("the widget is kept", 1, bad.manifest.widgets.size());
        assertTrue(bad.manifest.widgets.get(0).opens);
    }

    @Test
    public void effectiveOpensIsPageAndOpens() {
        String[][] cases = {
                // page, opens, expected
                {"true", "true", "true"}, {"true", "false", "false"}, {"false", "true", "false"}, {"false", "false", "false"},
                {"absent", "absent", "true"}, {"false", "absent", "false"}, {"absent", "false", "false"}, {"\"x\"", "absent", "true"},
                {"absent", "1", "true"},
        };
        for (String[] c : cases) {
            String page = c[0].equals("absent") ? "" : "\"page\": " + c[0] + ", ";
            String opens = c[1].equals("absent") ? "" : ", \"opens\": " + c[1];
            AppManifest.Parsed p = parse("{" + page + "\"widgets\": [{\"id\":\"a\",\"entry\":\"widget.html\",\"sizes\":[\"s\"]" + opens + "}]}");
            assertEquals(Arrays.toString(c), Boolean.parseBoolean(c[2]), p.manifest.widgets.get(0).opens);
        }
    }

    @Test
    public void aWidgetOnlyVersionNeedsNoIndexHtml() {
        AppManifest.Parsed p = parse("{\"page\": false, \"widgets\": [" + W + "]}", NO_INDEX);
        assertTrue(p.problems.toString(), p.problems.isEmpty());
        assertEquals(1, p.manifest.widgets.size());
        assertFalse(p.manifest.page);
        // Through the snapshot (what the sync reads): the same.
        java.util.Map<String, byte[]> files = new java.util.HashMap<String, byte[]>();
        files.put("widget.html", Util.utf8("<p>w"));
        files.put("relay.json", Util.utf8("{\"page\": false, \"widgets\": [" + W + "]}"));
        AppSnapshot snapshot = new AppSnapshot("srv", "v1", files);
        assertFalse(snapshot.manifest().page);
        assertFalse(snapshot.manifest().widgets.get(0).opens);
    }

    @Test
    public void pageFalseWithoutWidgetsIsAProblemTheDeviceSkips() {
        AppManifest.Parsed none = parse("{\"page\": false}");
        assertEquals(Arrays.asList("page: false needs at least one widget"), none.problems);
        assertFalse(none.manifest.page);
        assertTrue(none.manifest.widgets.isEmpty());
        AppManifest.Parsed empty = parse("{\"page\": false, \"widgets\": []}");
        assertEquals(Arrays.asList("page: false needs at least one widget"), empty.problems);
        // Its only widget skipped (no entry file): still a widget-only app with none.
        AppManifest.Parsed skipped = parse("{\"page\": false, \"widgets\": [{\"id\":\"a\",\"entry\":\"nope.html\",\"sizes\":[\"s\"]}]}");
        assertEquals(Arrays.asList("widgets[0].entry nope.html is not in the files", "page: false needs at least one widget"), skipped.problems);
        assertFalse(skipped.manifest.page);
    }

    @Test
    public void opensRoundTripsThroughTheLayoutFileAndOldSpecsStillOpen() {
        AppManifest.Widget noOpen = new AppManifest.Widget("a", "A", "w.html", Arrays.asList(AppManifest.Size.S), AppManifest.Size.S, "/", false, false);
        JsonObject json = noOpen.toJson();
        assertFalse(json.get("opens").getAsBoolean());
        assertFalse(AppManifest.Widget.fromJson(json).opens);
        assertEquals(noOpen, AppManifest.Widget.fromJson(json));
        AppManifest.Widget opens = new AppManifest.Widget("a", "A", "w.html", Arrays.asList(AppManifest.Size.S), AppManifest.Size.S, "/", false);
        assertFalse("absent = true: the file keeps its older shape", opens.toJson().has("opens"));
        assertTrue(AppManifest.Widget.fromJson(opens.toJson()).opens);
        assertFalse("a spec change (it no longer opens) is a different spec: the widget's page is made again", opens.equals(noOpen));
    }

    // MARK: the layout

    static AppManifest.Widget widget(String id, boolean opens) {
        return new AppManifest.Widget(id, id, "w.html", Arrays.asList(AppManifest.Size.S, AppManifest.Size.M), AppManifest.Size.S, "/", false, opens);
    }

    static LayoutState.AppWidgets pageless(String version, String... widgets) {
        List<AppManifest.Widget> list = new ArrayList<AppManifest.Widget>();
        for (String w : widgets) list.add(widget(w, false));
        return new LayoutState.AppWidgets(version, list, false, AppManifest.PARSER_REVISION);
    }

    static LayoutState.AppWidgets withPage(String version, String... widgets) {
        List<AppManifest.Widget> list = new ArrayList<AppManifest.Widget>();
        for (String w : widgets) list.add(widget(w, true));
        return new LayoutState.AppWidgets(version, list, true, AppManifest.PARSER_REVISION);
    }

    @Test
    public void aWidgetOnlyAppHasNoIconWhileAWidgetIsOnTheTab() {
        LayoutState s = new LayoutState();
        s.manifests.put("srv", pageless("v1", "status", "disk"));
        s.manifests.put("notes", withPage("v1"));
        s.reconcile(LayoutAndGridTest.apps("srv", "notes"));
        assertEquals("[browser, widget:srv/status:s, widget:srv/disk:s, app:notes]", s.debugNames().toString());
        assertFalse(s.hasPage("srv"));
        assertFalse(s.isFallbackIcon("srv"));
        assertTrue(s.hasPage("notes"));
        assertTrue("an app whose head is not read yet counts as having a page", s.hasPage("unknown"));
        assertFalse("stable", s.reconcile(LayoutAndGridTest.apps("srv", "notes")));
        // Not the first launch: a new widget-only app's widgets go on top, fresh, still without an icon.
        s.manifests.put("new", pageless("v1", "w"));
        s.reconcile(LayoutAndGridTest.apps("new", "srv", "notes"));
        assertEquals("[browser, widget:new/w:s, widget:srv/status:s, widget:srv/disk:s, app:notes]", s.debugNames().toString());
        assertEquals("[new/w]", s.fresh.toString());
    }

    @Test
    public void theFallbackIconComesWhenAllWidgetsAreRemovedAndGoesWhenOneIsShown() {
        LayoutState s = new LayoutState();
        s.manifests.put("srv", pageless("v1", "status", "disk"));
        s.manifests.put("notes", withPage("v1"));
        s.reconcile(LayoutAndGridTest.apps("notes", "srv"));
        assertEquals("[browser, app:notes, widget:srv/status:s, widget:srv/disk:s]", s.debugNames().toString());
        s.removeWidget("srv", "status");
        assertEquals("one widget left: still no icon", "[browser, app:notes, widget:srv/disk:s]", s.debugNames().toString());
        s.removeWidget("srv", "disk");
        assertEquals("the last one gone: the icon where it was", "[browser, app:notes, app:srv]", s.debugNames().toString());
        assertTrue(s.isFallbackIcon("srv"));
        assertEquals(2, s.hiddenWidgets("srv").size());
        assertFalse("the fallback survives a reconcile", s.reconcile(LayoutAndGridTest.apps("notes", "srv")));
        // Round trip through the layout file (and a relaunch's reconcile).
        LayoutState back = LayoutState.fromJson(s.toJson());
        assertFalse(back.reconcile(LayoutAndGridTest.apps("notes", "srv")));
        assertEquals("[browser, app:notes, app:srv]", back.debugNames().toString());
        // Show Widget for one: the icon goes.
        s.showWidget("srv", "disk");
        assertEquals("[browser, widget:srv/disk:s, app:notes]", s.debugNames().toString());
        assertFalse(s.isFallbackIcon("srv"));
        // A tap on the fallback icon: every removed widget comes back, in declared order.
        s.removeWidget("srv", "disk");
        assertEquals("[browser, app:srv, app:notes]", s.debugNames().toString());
        assertTrue(s.showAllWidgets("srv"));
        assertEquals("[browser, widget:srv/status:s, widget:srv/disk:s, app:notes]", s.debugNames().toString());
        assertTrue(s.removed.isEmpty());
        assertFalse("nothing left to show", s.showAllWidgets("srv"));
        assertFalse(s.reconcile(LayoutAndGridTest.apps("notes", "srv")));
    }

    @Test
    public void aWidgetOnlyAppWithNoWidgetsShowsOnlyItsFallbackIcon() {
        LayoutState s = new LayoutState();
        s.manifests.put("empty", new LayoutState.AppWidgets("v1", new ArrayList<AppManifest.Widget>(), false, AppManifest.PARSER_REVISION));
        s.reconcile(LayoutAndGridTest.apps("empty"));
        assertEquals("[browser, app:empty]", s.debugNames().toString());
        assertTrue(s.isFallbackIcon("empty"));
        assertFalse(s.showAllWidgets("empty"));
    }

    @Test
    public void anAppSwitchingPageTrueToFalseDropsItsIconAndBack() {
        LayoutState s = new LayoutState();
        s.manifests.put("srv", withPage("v1", "status"));
        s.reconcile(LayoutAndGridTest.apps("srv"));
        assertEquals("[browser, widget:srv/status:s, app:srv]", s.debugNames().toString());
        s.manifests.put("srv", pageless("v2", "status"));
        assertTrue(s.reconcile(LayoutAndGridTest.apps("srv")));
        assertEquals("[browser, widget:srv/status:s]", s.debugNames().toString());
        s.manifests.put("srv", withPage("v3", "status"));
        assertTrue(s.reconcile(LayoutAndGridTest.apps("srv")));
        assertEquals("the icon is back (a page again): right after its last widget (§21)", "[browser, widget:srv/status:s, app:srv]", s.debugNames().toString());
        // page false while the person had removed every widget: the icon stays, as the fallback.
        s.removeWidget("srv", "status");
        s.manifests.put("srv", pageless("v4", "status"));
        s.reconcile(LayoutAndGridTest.apps("srv"));
        assertEquals("[browser, app:srv]", s.debugNames().toString());
        assertTrue(s.isFallbackIcon("srv"));
        // A normal app with an opens: false widget keeps its icon.
        LayoutState t = new LayoutState();
        List<AppManifest.Widget> mixed = Arrays.asList(widget("a", false), widget("b", true));
        t.manifests.put("x", new LayoutState.AppWidgets("v1", mixed, true, AppManifest.PARSER_REVISION));
        t.reconcile(LayoutAndGridTest.apps("x"));
        assertEquals("[browser, widget:x/a:s, widget:x/b:s, app:x]", t.debugNames().toString());
    }

    @Test
    public void anOldLayoutFileWithoutTheNewFieldsDecodes() {
        // layout.json as the build before this change wrote it: no parser, no page, no opens.
        String old = "{\"version\":1,\"items\":[{\"type\":\"browser\"},{\"type\":\"widget\",\"app\":\"srv\",\"widget\":\"status\",\"size\":\"m\"},"
                + "{\"type\":\"app\",\"app\":\"srv\"}],\"removed\":[\"srv/old\"],\"fresh\":[],\"manifests\":{\"srv\":{\"version\":\"v1\",\"widgets\":["
                + "{\"id\":\"status\",\"name\":\"Server\",\"entry\":\"widget.html\",\"sizes\":[\"s\",\"m\"],\"default\":\"s\",\"open\":\"/\",\"interactive\":true}]}}}";
        LayoutState s = LayoutState.fromJson(Util.parseObject(Util.utf8(old)));
        assertEquals("[browser, widget:srv/status:m, app:srv]", s.debugNames().toString());
        LayoutState.AppWidgets m = s.manifests.get("srv");
        assertEquals("v1", m.version);
        assertTrue("absent page = true", m.page);
        assertEquals("absent parser = 0: read again", 0, m.parser);
        assertTrue(m.widgets.get(0).opens);
        assertTrue(m.widgets.get(0).interactive);
        assertEquals("[srv/old]", s.removed.toString());
        // Written back: the new fields are there (page only when false).
        JsonObject written = s.toJson().getAsJsonObject("manifests").getAsJsonObject("srv");
        assertEquals(0, written.get("parser").getAsInt());
        assertFalse(written.has("page"));
        s.manifests.put("srv", pageless("v2", "status"));
        JsonObject again = s.toJson().getAsJsonObject("manifests").getAsJsonObject("srv");
        assertFalse(again.get("page").getAsBoolean());
        assertEquals(AppManifest.PARSER_REVISION, again.get("parser").getAsInt());
        LayoutState back = LayoutState.fromJson(s.toJson());
        assertFalse(back.manifests.get("srv").page);
        assertFalse(back.manifests.get("srv").widgets.get(0).opens);
    }

    // MARK: the sync

    final FakeAppsPlugin plugin = new FakeAppsPlugin();
    final FileStore.Memory files = new FileStore.Memory();
    final AppSyncTest.Recorder events = new AppSyncTest.Recorder();

    AppSync sync() {
        return new AppSync(plugin, new AppCache(files, "u1"), new ManualClock(1_764_000_000_000L), events);
    }

    static final String SRV = "{\"page\": false, \"widgets\": [" + W + "]}";

    @Test
    public void theSyncLaysOutAWidgetOnlyAppAndGivesItNoBadge() {
        plugin.create("srv", "Server");
        plugin.push("srv", AppSyncTest.files("widget.html", "<p>w", "relay.json", SRV));
        plugin.create("notes", "Notes");
        plugin.push("notes", AppSyncTest.files("index.html", "1"));
        AppSync s = sync();
        s.pull("install");
        List<String> names = s.layout().debugNames();
        assertTrue(names.toString(), names.contains("widget:srv/status:s"));
        assertFalse(names.toString(), names.contains("app:srv"));
        assertFalse(s.hasPage("srv"));
        assertTrue(s.hasPage("notes"));
        assertNull("a widget-only app is never opened: no New / Updated", s.badge("srv"));
        assertEquals("New", s.badge("notes"));
        assertEquals(1, s.badgeCount());
        // Removing its only widget brings the fallback icon; a tap on it (showAllWidgets) takes it away again.
        s.removeWidget("srv", "status");
        assertTrue(s.layout().debugNames().contains("app:srv"));
        assertTrue(s.layout().isFallbackIcon("srv"));
        assertTrue(s.showAllWidgets("srv"));
        assertFalse(s.layout().debugNames().contains("app:srv"));
        assertTrue(s.layout().debugNames().contains("widget:srv/status:s"));
        // A new head with a page: the icon comes, and the badge counts it again (Updated: it was never opened → New).
        plugin.push("srv", AppSyncTest.files("index.html", "1", "widget.html", "<p>w", "relay.json", "{\"widgets\": [" + W + "]}"));
        s.handleEvent(plugin.event("srv", "version"));
        assertTrue(s.hasPage("srv"));
        assertTrue(s.layout().debugNames().contains("app:srv"));
        assertEquals("New", s.badge("srv"));
    }

    @Test
    public void aHeadReadByAnOlderParserIsReadAgain() {
        plugin.create("srv", "Server");
        plugin.push("srv", AppSyncTest.files("widget.html", "<p>w", "relay.json", SRV));
        sync().pull("install");
        // The layout file as the build before this change left it for the same head: page and parser unknown, the
        // widget opens, and the icon is there.
        AppCache cache = new AppCache(files, "u1");
        LayoutState old = cache.readLayout();
        LayoutState.AppWidgets m = old.manifests.get("srv");
        List<AppManifest.Widget> stale = new ArrayList<AppManifest.Widget>();
        for (AppManifest.Widget w : m.widgets) {
            stale.add(new AppManifest.Widget(w.id, w.name, w.entry, w.sizes, w.defaultSize, w.open, w.interactive));
        }
        old.manifests.put("srv", new LayoutState.AppWidgets(m.version, stale, true, 0));
        old.items.add(GridItem.app("srv"));
        cache.writeLayout(old);
        assertTrue(cache.readLayout().manifests.get("srv").page);
        // A relaunch reads the head again: page false, the widget opens nothing, no icon.
        AppSync s = sync();
        LayoutState now = s.layout();
        assertFalse(now.manifests.get("srv").page);
        assertEquals(AppManifest.PARSER_REVISION, now.manifests.get("srv").parser);
        assertFalse(now.widget("srv", "status").opens);
        assertFalse(now.debugNames().toString(), now.debugNames().contains("app:srv"));
    }
}
