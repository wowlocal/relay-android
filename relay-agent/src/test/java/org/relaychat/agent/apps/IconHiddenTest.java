package org.relaychat.agent.apps;

import com.google.gson.JsonObject;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Hidden app icons (docs/relay/AGENT-BROWSER.md §21): relay.json {@code "show_icon"}, the bot's app record's
 * {@code show_icon} and the person's Hide Icon / Show Icon; the parser, the summary, the precedence, the layout (no icon,
 * shown again after the app's last widget, the safety when no widget is left), the layout file and the sync.
 */
public class IconHiddenTest {
    static final String W = "{\"id\":\"status\",\"name\":\"Server\",\"entry\":\"widget.html\",\"sizes\":[\"s\",\"m\"]}";

    static AppManifest.Parsed parse(String json) {
        return AppManifest.parse(Util.utf8(json), ManifestAndModelsTest.FILES);
    }

    static LayoutState.AppWidgets head(String version, boolean showIcon, String... widgets) {
        List<AppManifest.Widget> list = new ArrayList<AppManifest.Widget>();
        for (String w : widgets) list.add(WidgetOnlyAppsTest.widget(w, true));
        return new LayoutState.AppWidgets(version, list, true, showIcon, AppManifest.PARSER_REVISION);
    }

    static List<LayoutState.AppRef> refs(Object... idAndBot) {
        List<LayoutState.AppRef> out = new ArrayList<LayoutState.AppRef>();
        for (int i = 0; i < idAndBot.length; i += 2) out.add(new LayoutState.AppRef((String) idAndBot[i], 0, (Boolean) idAndBot[i + 1]));
        return out;
    }

    // MARK: the manifest

    @Test
    public void showIconAbsentOrTrueShowsTheIcon() {
        AppManifest.Parsed absent = parse("{\"widgets\": [" + W + "]}");
        assertTrue(absent.problems.isEmpty());
        assertTrue(absent.manifest.showIcon);
        AppManifest.Parsed yes = parse("{\"show_icon\": true, \"widgets\": [" + W + "]}");
        assertTrue(yes.problems.toString(), yes.problems.isEmpty());
        assertTrue(yes.manifest.showIcon);
        assertTrue("no relay.json keys at all", parse("{}").manifest.showIcon);
    }

    @Test
    public void showIconFalseKeepsThePageAndTheWidgetsOpen() {
        AppManifest.Parsed p = parse("{\"show_icon\": false, \"widgets\": [" + W + "]}");
        assertTrue(p.problems.toString(), p.problems.isEmpty());
        assertFalse(p.manifest.showIcon);
        assertTrue("show_icon is not page", p.manifest.page);
        assertTrue("a tap on a widget still opens the app", p.manifest.widgets.get(0).opens);
        assertFalse(p.manifest.equals(parse("{\"widgets\": [" + W + "]}").manifest));
    }

    @Test
    public void aNonBoolShowIconIsAProblemAndCountsAsTrue() {
        for (String bad : new String[]{"\"false\"", "0", "null", "{}", "[]"}) {
            AppManifest.Parsed p = parse("{\"show_icon\": " + bad + ", \"widgets\": [" + W + "]}");
            assertTrue(bad, p.manifest.showIcon);
            assertEquals(bad, Arrays.asList("show_icon must be true or false"), p.problems);
        }
    }

    @Test
    public void showIconFalseWithoutWidgetsIsAProblem() {
        AppManifest.Parsed none = parse("{\"show_icon\": false}");
        assertEquals(Arrays.asList("show_icon: false needs at least one widget"), none.problems);
        assertFalse("kept as said (the tab shows the icon anyway)", none.manifest.showIcon);
        AppManifest.Parsed empty = parse("{\"show_icon\": false, \"widgets\": []}");
        assertEquals(Arrays.asList("show_icon: false needs at least one widget"), empty.problems);
        AppManifest.Parsed skipped = parse("{\"show_icon\": false, \"widgets\": [{\"id\":\"x\",\"entry\":\"missing.html\",\"sizes\":[\"s\"]}]}");
        assertTrue(skipped.problems.toString(), skipped.problems.contains("show_icon: false needs at least one widget"));
        // The layout shows its icon: none of its widgets is on the tab.
        LayoutState s = new LayoutState();
        s.manifests.put("x", head("v1", false));
        s.reconcile(LayoutAndGridTest.apps("x"));
        assertEquals("[browser, app:x]", s.debugNames().toString());
        assertTrue(s.iconHidden("x"));
        assertFalse(s.canHideIcon("x"));
    }

    @Test
    public void theParserRevisionWasBumped() {
        assertTrue(AppManifest.PARSER_REVISION >= 2);
    }

    // MARK: the bot's record

    @Test
    public void theSummaryReadsShowIcon() {
        assertNull(summary("").showIcon);
        assertEquals(Boolean.FALSE, summary(",\"show_icon\":false").showIcon);
        assertEquals(Boolean.TRUE, summary(",\"show_icon\":true").showIcon);
        assertNull("not a JSON bool", summary(",\"show_icon\":\"false\"").showIcon);
        assertNull(summary(",\"show_icon\":null").showIcon);
        // The cached list keeps it.
        assertEquals(Boolean.FALSE, AppSummary.fromJson(summary(",\"show_icon\":false").toJson()).showIcon);
        assertEquals(Boolean.FALSE, summary(",\"show_icon\":false").withHead("v2").showIcon);
    }

    static AppSummary summary(String more) {
        return AppSummary.decodeList(Util.utf8("{\"apps\":[{\"id\":\"notes\",\"name\":\"Notes\",\"head\":\"v1\"" + more + "}]}")).get(0);
    }

    // MARK: precedence

    @Test
    public void thePersonComesBeforeTheBotWhichComesBeforeTheManifest() {
        LayoutState s = new LayoutState();
        s.manifests.put("a", head("v1", false, "w"));
        s.reconcile(refs("a", null));
        assertTrue("manifest false", s.iconHidden("a"));
        s.reconcile(refs("a", true));
        assertFalse("the bot's true beats the manifest's false", s.iconHidden("a"));
        s.manifests.put("a", head("v2", true, "w"));
        s.reconcile(refs("a", false));
        assertTrue("the bot's false beats the manifest's true", s.iconHidden("a"));
        s.setIconChoice("a", true);
        assertFalse("the person's Show Icon beats the bot's false", s.iconHidden("a"));
        s.reconcile(refs("a", true));
        s.setIconChoice("a", false);
        assertTrue("the person's Hide Icon beats the bot's true", s.iconHidden("a"));
        s.setIconChoice("a", null);
        assertFalse("no choice: the bot's true again", s.iconHidden("a"));
        s.reconcile(refs("a", null));
        assertFalse("no record: the manifest's true", s.iconHidden("a"));
        // The table, for every combination (null = not said).
        Boolean[] values = {null, true, false};
        for (Boolean person : values) {
            for (Boolean bot : values) {
                for (boolean manifest : new boolean[]{true, false}) {
                    LayoutState t = new LayoutState();
                    t.manifests.put("a", head("v1", manifest, "w"));
                    t.reconcile(refs("a", bot));
                    t.setIconChoice("a", person);
                    boolean shown = person != null ? person : bot != null ? bot : manifest;
                    assertEquals(person + "/" + bot + "/" + manifest, !shown, t.iconHidden("a"));
                    assertEquals(person + "/" + bot + "/" + manifest, shown, t.debugNames().contains("app:a"));
                }
            }
        }
    }

    @Test
    public void aWidgetOnlyAppIsUnaffected() {
        LayoutState s = new LayoutState();
        s.manifests.put("srv", WidgetOnlyAppsTest.pageless("v1", "status"));
        s.reconcile(refs("srv", true));
        assertEquals("the bot's show_icon true does not give a widget-only app an icon", "[browser, widget:srv/status:s]", s.debugNames().toString());
        assertTrue(s.iconHidden("srv"));
        assertFalse("no Show Icon for it", s.canShowIcon("srv"));
        assertFalse("no Hide Icon for it", s.canHideIcon("srv"));
        assertFalse("the person's choice does not apply", s.setIconChoice("srv", true));
        assertTrue(s.iconChoice.isEmpty());
        assertEquals("[browser, widget:srv/status:s]", s.debugNames().toString());
        // Its fallback stays the widget-only one (a tap brings the widgets back).
        s.removeWidget("srv", "status");
        assertTrue(s.isFallbackIcon("srv"));
    }

    // MARK: the layout

    @Test
    public void aHiddenIconIsNotOnTheTabAndItsWidgetsAre() {
        LayoutState s = new LayoutState();
        s.manifests.put("a", head("v1", false, "x", "y"));
        s.manifests.put("b", head("v1", true));
        s.reconcile(LayoutAndGridTest.apps("a", "b"));
        assertEquals("[browser, widget:a/x:s, widget:a/y:s, app:b]", s.debugNames().toString());
        assertTrue(s.canShowIcon("a"));
        assertFalse(s.canShowIcon("b"));
        assertFalse("stable", s.reconcile(LayoutAndGridTest.apps("a", "b")));
        // Not the first launch: a new hidden-icon app's widgets go on top, no icon.
        s.manifests.put("c", head("v1", false, "z"));
        s.reconcile(LayoutAndGridTest.apps("c", "a", "b"));
        assertEquals("[browser, widget:c/z:s, widget:a/x:s, widget:a/y:s, app:b]", s.debugNames().toString());
    }

    @Test
    public void showIconPutsItRightAfterTheAppsLastWidgetAndHideRemovesIt() {
        LayoutState s = new LayoutState();
        s.manifests.put("a", head("v1", false, "x", "y"));
        s.manifests.put("b", head("v1", true));
        s.reconcile(LayoutAndGridTest.apps("a", "b"));
        // Move things about so a's widgets are apart: [browser, a/x, b, a/y].
        s.items.remove(GridItem.app("b"));
        s.items.add(2, GridItem.app("b"));
        assertEquals("[browser, widget:a/x:s, app:b, widget:a/y:s]", s.debugNames().toString());
        assertTrue(s.setIconChoice("a", true));
        assertEquals("[browser, widget:a/x:s, app:b, widget:a/y:s, app:a]", s.debugNames().toString());
        assertTrue(s.canHideIcon("a"));
        assertFalse(s.canShowIcon("a"));
        assertFalse("the same choice again changes nothing", s.setIconChoice("a", true));
        assertFalse("a reconcile keeps it", s.reconcile(LayoutAndGridTest.apps("a", "b")));
        assertTrue(s.setIconChoice("a", false));
        assertEquals("hidden: just removed", "[browser, widget:a/x:s, app:b, widget:a/y:s]", s.debugNames().toString());
        // Back to no choice: relay.json's false.
        assertTrue(s.setIconChoice("a", null));
        assertEquals("[browser, widget:a/x:s, app:b, widget:a/y:s]", s.debugNames().toString());
        assertTrue(s.iconChoice.isEmpty());
        // The bot's record clears it (a meta event's pull): the icon after the last widget too.
        assertTrue(s.reconcile(refs("a", true, "b", null)));
        assertEquals("[browser, widget:a/x:s, app:b, widget:a/y:s, app:a]", s.debugNames().toString());
        assertTrue(s.reconcile(refs("a", false, "b", null)));
        assertEquals("[browser, widget:a/x:s, app:b, widget:a/y:s]", s.debugNames().toString());
        // A head that drops show_icon: false (relay.json), the record not set.
        s.manifests.put("a", head("v2", true, "x", "y"));
        assertTrue(s.reconcile(LayoutAndGridTest.apps("a", "b")));
        assertEquals("[browser, widget:a/x:s, app:b, widget:a/y:s, app:a]", s.debugNames().toString());
        // An app with a page and no widget on the tab: Hide Icon is not offered.
        assertFalse(s.canHideIcon("b"));
    }

    static LayoutState.AppWidgets headOpens(String version, boolean showIcon, Object... idAndOpens) {
        List<AppManifest.Widget> list = new ArrayList<AppManifest.Widget>();
        for (int i = 0; i < idAndOpens.length; i += 2) list.add(WidgetOnlyAppsTest.widget((String) idAndOpens[i], (Boolean) idAndOpens[i + 1]));
        return new LayoutState.AppWidgets(version, list, true, showIcon, AppManifest.PARSER_REVISION);
    }

    @Test
    public void onlyAWidgetThatOpensTheAppKeepsTheIconAway() {
        LayoutState s = new LayoutState();
        s.manifests.put("a", headOpens("v1", false, "x", true, "q", false));
        s.reconcile(LayoutAndGridTest.apps("a"));
        assertEquals("[browser, widget:a/x:s, widget:a/q:s]", s.debugNames().toString());
        assertTrue(s.hasIconStandInOnTab("a"));
        // The opening widget removed: q opens nothing, so the icon comes back where x was.
        s.removeWidget("a", "x");
        assertEquals("[browser, app:a, widget:a/q:s]", s.debugNames().toString());
        assertFalse(s.hasIconStandInOnTab("a"));
        assertFalse("Hide Icon is not offered", s.canHideIcon("a"));
        assertFalse("a reconcile keeps it", s.reconcile(LayoutAndGridTest.apps("a")));
        // The person's Hide Icon cannot take it away either.
        s.setIconChoice("a", false);
        assertEquals("[browser, app:a, widget:a/q:s]", s.debugNames().toString());
        // Show Widget x: the icon goes again.
        s.showWidget("a", "x");
        assertEquals("[browser, widget:a/x:s, widget:a/q:s]", s.debugNames().toString());
        // A head whose widgets all stop opening the app: they stay, the icon comes back after them.
        s.iconChoice.clear();
        s.manifests.put("a", headOpens("v2", false, "x", false, "q", false));
        s.reconcile(LayoutAndGridTest.apps("a"));
        assertEquals("[browser, widget:a/x:s, widget:a/q:s, app:a]", s.debugNames().toString());
    }

    @Test
    public void aWidgetOnlyAppsWidgetsStillKeepItsIconAway() {
        LayoutState s = new LayoutState();
        s.manifests.put("p", WidgetOnlyAppsTest.pageless("v1", "s"));
        s.reconcile(LayoutAndGridTest.apps("p"));
        assertEquals("[browser, widget:p/s:s]", s.debugNames().toString());
        assertTrue(s.hasIconStandInOnTab("p"));
    }

    @Test
    public void removingEveryWidgetBringsBackANormalIcon() {
        LayoutState s = new LayoutState();
        s.manifests.put("a", head("v1", false, "x", "y"));
        s.manifests.put("b", head("v1", true));
        s.reconcile(LayoutAndGridTest.apps("b", "a"));
        assertEquals("[browser, app:b, widget:a/x:s, widget:a/y:s]", s.debugNames().toString());
        s.removeWidget("a", "x");
        assertEquals("one left: still no icon", "[browser, app:b, widget:a/y:s]", s.debugNames().toString());
        s.removeWidget("a", "y");
        assertEquals("the last one gone: the icon where it was", "[browser, app:b, app:a]", s.debugNames().toString());
        assertTrue("it has a page: a tap opens the app", s.hasPage("a"));
        assertFalse("not the widget-only fallback", s.isFallbackIcon("a"));
        assertFalse("no widget on the tab: no Hide Icon", s.canHideIcon("a"));
        assertFalse("it survives a reconcile", s.reconcile(LayoutAndGridTest.apps("b", "a")));
        LayoutState back = LayoutState.fromJson(s.toJson());
        assertFalse(back.reconcile(LayoutAndGridTest.apps("b", "a")));
        assertEquals("[browser, app:b, app:a]", back.debugNames().toString());
        // Hide Icon by the person while no widget is there: the icon stays (the safety).
        s.setIconChoice("a", false);
        assertEquals("[browser, app:b, app:a]", s.debugNames().toString());
        // Show Widget: the widget at the top, the icon goes again.
        s.showWidget("a", "y");
        assertEquals("[browser, widget:a/y:s, app:b]", s.debugNames().toString());
        // An app with its icon shown loses no icon on Remove Widget, nor gets a second one.
        s.setIconChoice("a", true);
        assertEquals("[browser, widget:a/y:s, app:a, app:b]", s.debugNames().toString());
        s.removeWidget("a", "y");
        assertEquals("[browser, app:a, app:b]", s.debugNames().toString());
    }

    @Test
    public void anOldLayoutFileWithoutTheNewFieldsDecodesAndTheNewOnesRoundTrip() {
        String old = "{\"version\":1,\"items\":[{\"type\":\"browser\"},{\"type\":\"widget\",\"app\":\"a\",\"widget\":\"x\",\"size\":\"s\"},"
                + "{\"type\":\"app\",\"app\":\"a\"}],\"removed\":[],\"fresh\":[],\"manifests\":{\"a\":{\"version\":\"v1\",\"parser\":1,\"widgets\":["
                + "{\"id\":\"x\",\"name\":\"X\",\"entry\":\"w.html\",\"sizes\":[\"s\"],\"default\":\"s\",\"open\":\"/\",\"interactive\":false}]}}}";
        LayoutState s = LayoutState.fromJson(Util.parseObject(Util.utf8(old)));
        assertEquals("[browser, widget:a/x:s, app:a]", s.debugNames().toString());
        assertTrue("absent showIcon = true", s.manifests.get("a").showIcon);
        assertEquals("parser 1 (before show_icon): read again", 1, s.manifests.get("a").parser);
        assertTrue(s.iconChoice.isEmpty());
        assertTrue(s.botShowIcon.isEmpty());
        assertFalse(s.iconHidden("a"));
        JsonObject written = s.toJson();
        assertFalse("nothing new written while nothing is set", written.has("iconChoice") || written.has("botShowIcon"));
        assertFalse(written.getAsJsonObject("manifests").getAsJsonObject("a").has("showIcon"));
        // The new fields round trip.
        s.manifests.put("a", head("v2", false, "x"));
        s.reconcile(refs("a", true));
        s.setIconChoice("a", false);
        LayoutState back = LayoutState.fromJson(s.toJson());
        assertFalse(back.manifests.get("a").showIcon);
        assertEquals(Boolean.FALSE, back.iconChoice.get("a"));
        assertEquals(Boolean.TRUE, back.botShowIcon.get("a"));
        assertTrue(back.iconHidden("a"));
        assertEquals(Util.toJson(s.toJson()), Util.toJson(back.toJson()));
        // A deleted app's choice and record go.
        back.reconcile(new ArrayList<LayoutState.AppRef>());
        assertTrue(back.iconChoice.isEmpty());
        assertTrue(back.botShowIcon.isEmpty());
    }

    // MARK: the sync

    final FakeAppsPlugin plugin = new FakeAppsPlugin();
    final FileStore.Memory files = new FileStore.Memory();
    final AppSyncTest.Recorder events = new AppSyncTest.Recorder();

    AppSync sync() {
        return new AppSync(plugin, new AppCache(files, "u1"), new ManualClock(1_764_000_000_000L), events);
    }

    static final String HIDDEN = "{\"show_icon\": false, \"widgets\": [" + W + "]}";
    static final String SHOWN = "{\"widgets\": [" + W + "]}";

    static JsonObject debugApp(AppSync s, String id) {
        for (com.google.gson.JsonElement e : s.debugState().getAsJsonArray("apps")) {
            if (e.getAsJsonObject().get("id").getAsString().equals(id)) return e.getAsJsonObject();
        }
        return null;
    }

    @Test
    public void theSyncHidesTheIconAndTheBotsRecordAndThePersonsChoiceWork() {
        plugin.create("hid", "Hidden");
        plugin.push("hid", AppSyncTest.files("index.html", "1", "widget.html", "<p>w", "relay.json", HIDDEN));
        plugin.create("rec", "Record");
        plugin.push("rec", AppSyncTest.files("index.html", "1", "widget.html", "<p>w", "relay.json", SHOWN));
        AppSync s = sync();
        s.pull("install");
        List<String> names = s.layout().debugNames();
        assertTrue(names.toString(), names.contains("widget:hid/status:s"));
        assertFalse("relay.json show_icon false: no icon", names.contains("app:hid"));
        assertTrue(names.contains("app:rec"));
        assertTrue(s.hasPage("hid"));
        assertEquals("an app with a page keeps its badge", "New", s.badge("hid"));
        JsonObject d = debugApp(s, "hid");
        assertFalse(d.get("showIcon").getAsBoolean());
        assertTrue(d.get("iconHidden").getAsBoolean());
        assertFalse(d.get("iconOnTab").getAsBoolean());
        assertFalse(d.has("iconChoice") && !d.get("iconChoice").isJsonNull());
        // The person's Show Icon: right after its widget; persisted across a relaunch.
        assertTrue(s.setIconChoice("hid", true));
        names = s.layout().debugNames();
        assertEquals(names.indexOf("widget:hid/status:s") + 1, names.indexOf("app:hid"));
        assertTrue(debugApp(s, "hid").get("iconChoice").getAsBoolean());
        assertFalse(debugApp(s, "hid").get("iconHidden").getAsBoolean());
        AppSync again = sync();
        assertTrue(again.layout().debugNames().contains("app:hid"));
        assertFalse(again.iconHidden("hid"));
        assertTrue(s.setIconChoice("hid", null));
        assertFalse(s.layout().debugNames().contains("app:hid"));
        // The bot's record (PATCH show_icon false), heard as kind=meta: the list pull hides the icon.
        plugin.setShowIcon("rec", false);
        s.handleEvent(plugin.event("rec", "meta"));
        assertEquals(Boolean.FALSE, s.app("rec").showIcon);
        assertFalse(s.layout().debugNames().contains("app:rec"));
        assertFalse(debugApp(s, "rec").get("botShowIcon").getAsBoolean());
        assertTrue(debugApp(s, "rec").get("showIcon").getAsBoolean());
        // Cleared (null): back after its widget.
        plugin.setShowIcon("rec", null);
        s.handleEvent(plugin.event("rec", "meta"));
        assertNull(s.app("rec").showIcon);
        names = s.layout().debugNames();
        assertEquals(names.toString(), names.indexOf("widget:rec/status:s") + 1, names.indexOf("app:rec"));
        // The bot's true beats relay.json's false.
        plugin.setShowIcon("hid", true);
        s.handleEvent(plugin.event("hid", "meta"));
        assertTrue(s.layout().debugNames().contains("app:hid"));
        // An app this device does not list takes no choice.
        assertFalse(s.setIconChoice("nope", false));
    }

    @Test
    public void aHeadReadByAnOlderParserIsReadAgainForShowIcon() {
        plugin.create("hid", "Hidden");
        plugin.push("hid", AppSyncTest.files("index.html", "1", "widget.html", "<p>w", "relay.json", HIDDEN));
        sync().pull("install");
        // The layout file as the widget-only build (parser 1) left it: show_icon unknown, the icon on the tab.
        AppCache cache = new AppCache(files, "u1");
        LayoutState old = cache.readLayout();
        LayoutState.AppWidgets m = old.manifests.get("hid");
        old.manifests.put("hid", new LayoutState.AppWidgets(m.version, m.widgets, true, 1));
        old.items.add(GridItem.app("hid"));
        cache.writeLayout(old);
        assertTrue(cache.readLayout().manifests.get("hid").showIcon);
        // A relaunch reads the head again: show_icon false, no icon.
        AppSync s = sync();
        LayoutState now = s.layout();
        assertFalse(now.manifests.get("hid").showIcon);
        assertEquals(AppManifest.PARSER_REVISION, now.manifests.get("hid").parser);
        assertFalse(now.debugNames().toString(), now.debugNames().contains("app:hid"));
    }
}
