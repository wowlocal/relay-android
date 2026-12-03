package org.relaychat.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.session.AgentSession;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Phase 4 (bot apps) in the session: {@code app_open}, {@code app_report} (open, closed, the claim delay, the
 * background), and the agent on its own app (no permission, eval {@code approval: app} without a sheet, no bar but the
 * cover, {@code hand_over} refused, {@code console}, a website address opening a new browser), against the fake plugin
 * (docs/relay/AGENT-BROWSER.md §5 B4; iOS "The agent on an app").
 */
public class AppVerbsTest {
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();

    @After
    public void tearDown() {
        for (Fakes.Device d : devices) d.session.stop();
    }

    /** A bot app's screen: a page that names its app and bot, with a load report. */
    static final class AppScreen extends Fakes.Page implements AgentHost.AppPage {
        final String app;
        final String bot;
        volatile String shownVersion;
        final AtomicInteger reports = new AtomicInteger();

        AppScreen(String app, String bot, String version) {
            this.app = app;
            this.bot = bot;
            this.shownVersion = version;
            runtime.url = "https://" + app + ".relayapp.invalid/";
            runtime.consoleLines = new String[]{"log: counter ready", "error: failed to load /missing.js"};
        }

        @Override public String appId() { return app; }
        @Override public String appBotUserId() { return bot; }

        @Override
        public JsonObject loadReport(String version, long timeoutMs) {
            reports.incrementAndGet();
            JsonObject o = new JsonObject();
            o.addProperty("open", true);
            o.addProperty("app", app);
            if (version.equals(shownVersion)) {
                o.addProperty("reloaded", true);
                o.addProperty("version", version);
                o.addProperty("load_ms", 40);
                o.addProperty("waited_ms", 5);
                o.add("errors", new JsonArray());
            } else {
                o.addProperty("reloaded", false);
                o.addProperty("shown_version", shownVersion);
                o.addProperty("detail", "the open app did not finish loading " + version + " within " + timeoutMs + " ms");
            }
            return o;
        }
    }

    /** The account's apps: one app of the fake plugin's bot, one of another bot. */
    static final class Apps implements AgentHost.Apps {
        final Fakes.Screens screens;
        volatile String head = "v1";
        volatile AppScreen open;
        final AtomicInteger pulls = new AtomicInteger();
        volatile boolean knowsLate;

        Apps(Fakes.Screens screens) {
            this.screens = screens;
        }

        @Override
        public String botOf(String appId) {
            if (appId.equals("counter")) return FakePlugin.BOT;
            if (appId.equals("theirs")) return "otherbototherbototherbotot";
            if (appId.equals("late") && knowsLate) return FakePlugin.BOT;
            return null;
        }

        @Override public String nameOf(String appId) { return appId.equals("counter") ? "Counter" : appId; }
        @Override public String headOf(String appId) { return botOf(appId) != null ? head : null; }
        @Override public String cachedVersion(String appId) { return head; }

        @Override
        public void pull(String reason) {
            pulls.incrementAndGet();
            knowsLate = true;
        }

        @Override
        public boolean ensureVersion(String appId, String version) {
            head = version;
            return true;
        }

        @Override public AgentHost.AppPage openScreen(String appId) { AppScreen s = open; return s != null && s.app.equals(appId) && s.alive ? s : null; }

        @Override
        public AgentHost.AppPage show(String appId) {
            AppScreen s = new AppScreen(appId, botOf(appId), head);
            open = s;
            screens.page = s;
            return s;
        }

        @Override
        public byte[] widgetSheet(String appId) {
            return sheet;
        }

        @Override
        public boolean showsWidgetsOf(String appId) {
            return showsWidgets;
        }

        /** False: the app is widget-only (relay.json "page": false). */
        volatile boolean page = true;

        @Override
        public boolean hasPage(String appId) {
            return page;
        }

        volatile JsonArray frontWidgets;
        volatile byte[] sheet;
        volatile boolean showsWidgets;
        volatile long lastTimeout;

        @Override
        public JsonArray widgetReports(String appId, String version, boolean background, long timeoutMs) {
            lastTimeout = timeoutMs;
            if (!background) return frontWidgets;
            JsonArray a = new JsonArray();
            JsonObject w = new JsonObject();
            w.addProperty("id", "today");
            w.addProperty("rendered", false);
            w.addProperty("reason", "relay in background");
            a.add(w);
            return a;
        }
    }

    private Fakes.Device device(FakePlugin plugin, Apps[] apps) {
        Fakes.Device d = new Fakes.Device("p4-" + devices.size(), plugin);
        apps[0] = new Apps(d.screens);
        d.session.setApps(apps[0]);
        devices.add(d);
        return d;
    }

    private static JsonObject run(FakePlugin plugin, String action, String args) {
        final FakePlugin.Record r = plugin.send(System.nanoTime() + "-" + action, action, args != null ? Fakes.args(args) : null, 6_000);
        assertTrue(action + " answered", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, 8_000));
        return r.resultJson();
    }

    private static String str(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }

    @Test
    public void appReportWhileClosedSaysWhatIsCached() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        Fakes.Device d = device(plugin, apps);
        JsonObject r = run(plugin, "app_report", "{\"app\":\"counter\",\"version\":\"v2\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertFalse(r.get("open").getAsBoolean());
        assertEquals("v2", str(r, "cached_version"));
        assertEquals("no permission for an app verb", 0, d.ui.asked.get());
        assertFalse("no widgets in front (none declared)", r.has("widgets"));
    }

    @Test
    public void appReportInTheBackgroundIsClaimedAndSaysWidgetsDidNotRender() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        Fakes.Device d = device(plugin, apps);
        d.app.foreground = false;
        JsonObject r = run(plugin, "app_report", "{\"app\":\"counter\",\"version\":\"v1\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertFalse(r.get("open").getAsBoolean());
        JsonObject w = r.getAsJsonArray("widgets").get(0).getAsJsonObject();
        assertFalse(w.get("rendered").getAsBoolean());
        assertEquals("relay in background", str(w, "reason"));
    }

    @Test
    public void appReportInFrontCarriesEveryWidgetsReportTheProblemsAndTheContactSheet() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        device(plugin, apps);
        JsonArray w = new JsonArray();
        w.add(org.relaychat.agent.apps.WidgetReports.notRendered(new org.relaychat.agent.apps.AppManifest.Widget("today", "Today", "w.html",
                java.util.Arrays.asList(org.relaychat.agent.apps.AppManifest.Size.S), org.relaychat.agent.apps.AppManifest.Size.S, "/", false),
                org.relaychat.agent.apps.AppManifest.Size.S, true, "tile", "not ready within 4000 ms", null));
        apps[0].frontWidgets = w;
        apps[0].sheet = new byte[]{(byte) 0xFF, (byte) 0xD8, 1, 2};
        JsonObject r = run(plugin, "app_report", "{\"app\":\"counter\",\"version\":\"v1\",\"screenshot\":\"widgets\",\"wait_ms\":1000}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals(1, r.getAsJsonArray("widgets").size());
        assertTrue(str(r, "outcome"), str(r, "outcome").contains("widgets: today@s not rendered (not ready within 4000 ms)"));
        assertNotNull("screenshot widgets: the contact sheet", str(r, "image_base64"));
        assertEquals("widgets get at least 4 s", 4_000, apps[0].lastTimeout);
        // screenshot: true with the app closed is the contact sheet too.
        JsonObject r2 = run(plugin, "app_report", "{\"app\":\"counter\",\"version\":\"v1\",\"screenshot\":true,\"wait_ms\":6000}");
        assertNotNull(str(r2, "image_base64"));
        assertEquals(6_000, apps[0].lastTimeout);
    }

    @Test
    public void aDeviceShowingTheAppsWidgetsClaimsTheReportAtOnce() {
        FakePlugin plugin = new FakePlugin();
        AgentSession.Timing slow = Fakes.fastTiming();
        slow.appReportDelayMs = 3_000;
        slow.ackWindowMs = 8_000;
        Fakes.Device d = new Fakes.Device("p7-claim", plugin, new org.relaychat.agent.store.KeyValueStore.Memory(), new org.relaychat.agent.store.KeyValueStore.Memory(), slow);
        Apps a = new Apps(d.screens);
        d.session.setApps(a);
        devices.add(d);
        a.showsWidgets = true;
        long started = System.nanoTime();
        JsonObject r = run(plugin, "app_report", "{\"app\":\"counter\",\"version\":\"v1\"}");
        long ms = (System.nanoTime() - started) / 1_000_000;
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertTrue("claimed without the 3 s wait (" + ms + " ms)", ms < 2_500);
    }

    @Test
    public void appOpenShowsTheAppAndTheToolsActOnItWithoutPermission() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        Fakes.Device d = device(plugin, apps);
        JsonObject r = run(plugin, "app_open", "{\"app\":\"counter\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("v1", str(r, "version"));
        assertFalse("waited_ms is left out of app_open", r.has("waited_ms"));
        assertNotNull("an observation is attached", str(r, "observation"));
        assertEquals("https://counter.relayapp.invalid/", str(r, "url"));

        // The browser tools on the app: no permission, no bar, the cover while acting.
        int coverChanges = d.ui.coverChanges.get();
        r = run(plugin, "snapshot", null);
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals(0, d.ui.asked.get());
        assertEquals("", d.ui.lastBar);
        assertTrue("the cover went up and down", d.ui.coverChanges.get() >= coverChanges + 2);

        // eval on the own app: approval app, no code sheet.
        r = run(plugin, "eval", "{\"code\":\"return localStorage.getItem('count')\",\"purpose\":\"read the counter\",\"app\":\"counter\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("app", str(r, "approval"));
        assertEquals(0, d.ui.evalAsked.get());

        // console: the app's lines.
        r = run(plugin, "console", "{\"last\":5}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals(2, r.getAsJsonArray("console").size());
        assertEquals(1, r.get("errors").getAsInt());

        // hand_over on the own app: not_supported.
        r = run(plugin, "hand_over", "{\"reason\":\"type it\"}");
        assertEquals("not_supported", str(r, "error"));

        // An app_report of the open app: its load report.
        r = run(plugin, "app_report", "{\"app\":\"counter\",\"version\":\"v1\",\"wait_ms\":500}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertTrue(r.get("reloaded").getAsBoolean());
        assertEquals("waited_ms stays in app_report", 5, r.get("waited_ms").getAsInt());
        assertEquals(0, d.ui.asked.get());
    }

    @Test
    public void aReportForAVersionTheOpenAppDoesNotShowIsNotReloaded() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        device(plugin, apps);
        run(plugin, "app_open", "{\"app\":\"counter\"}");
        apps[0].open.shownVersion = "v1";
        JsonObject r = run(plugin, "app_report", "{\"app\":\"counter\",\"wait_ms\":200}");
        assertTrue("the head is v1: reloaded", r.get("ok").getAsBoolean());
        apps[0].head = "v1";
        r = run(plugin, "app_report", "{\"app\":\"counter\",\"version\":\"v3\",\"wait_ms\":200}");
        assertFalse(r.get("ok").getAsBoolean());
        assertEquals("not_reloaded", str(r, "error"));
        assertEquals("v1", str(r, "shown_version"));
    }

    @Test
    public void aWebsiteAddressWithTheAppOnTopOpensABrowserWithPermission() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        Fakes.Device d = device(plugin, apps);
        run(plugin, "app_open", "{\"app\":\"counter\"}");
        // The fake screens' openBrowser replaces the top page; the session must not drive the app with the address.
        JsonObject r = run(plugin, "open", "{\"url\":\"https://shop.example/\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("the website needs the permission", 1, d.ui.asked.get());
        assertEquals("a new browser was opened", 1, d.screens.opened.get());
        assertFalse("the bar is on the browser", d.ui.lastBar.isEmpty());
    }

    @Test
    public void unknownAppsAreLookedForOnceAndOtherBotsAppsRefused() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        device(plugin, apps);
        JsonObject r = run(plugin, "app_report", "{\"app\":\"nothing\"}");
        assertEquals("app_not_found", str(r, "error"));
        assertEquals(1, apps[0].pulls.get());
        r = run(plugin, "app_open", "{\"app\":\"theirs\"}");
        assertEquals("not_your_app", str(r, "error"));
        r = run(plugin, "app_open", "{\"app\":\"Late\"}");
        assertTrue("an app the device learns of in the pull opens (ids are lowercased)", r.get("ok").getAsBoolean());
        assertEquals("bad_args", str(run(plugin, "app_open", "{}"), "error"));
    }

    @Test
    public void anotherBotsAppNeedsThePermissionAndItsEvalTheSheet() {
        FakePlugin plugin = new FakePlugin();
        plugin.evalAllowedSites = java.util.Collections.singletonList("*");
        Apps[] apps = new Apps[1];
        Fakes.Device d = device(plugin, apps);
        AppScreen theirs = new AppScreen("theirs", "otherbototherbototherbotot", "v1");
        d.screens.page = theirs;
        JsonObject r = run(plugin, "eval", "{\"code\":\"return 1\",\"purpose\":\"x\"}");
        assertEquals(1, d.ui.asked.get());
        assertEquals(1, d.ui.evalAsked.get());
        assertEquals("once", str(r, "approval"));
    }

    @Test
    public void closeAsTheFirstCommandOnTheOwnAppClosesIt() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        Fakes.Device d = device(plugin, apps);
        AppScreen mine = new AppScreen("counter", FakePlugin.BOT, "v1");
        d.screens.page = mine;
        JsonObject r = run(plugin, "close", null);
        assertTrue(r.get("ok").getAsBoolean());
        assertEquals(1, mine.closed);
        assertEquals(0, d.ui.asked.get());
    }

    @Test
    public void appOpenOnAWidgetOnlyAppAnswersNoPageAndShowsNothing() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        Fakes.Device d = device(plugin, apps);
        apps[0].page = false;
        JsonObject r = run(plugin, "app_open", "{\"app\":\"counter\"}");
        assertFalse(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("no_page", str(r, "error"));
        assertEquals("counter is a widget-only app (relay.json page: false): it has no page to open; app_report shows its widgets", str(r, "outcome"));
        assertFalse(r.get("page").getAsBoolean());
        assertTrue("nothing was shown", apps[0].open == null);
        assertEquals(0, d.ui.asked.get());
        // Another bot's app is still not_your_app (checked first), an unknown one app_not_found.
        assertEquals("not_your_app", str(run(plugin, "app_open", "{\"app\":\"theirs\"}"), "error"));
    }

    @Test
    public void appReportOnAWidgetOnlyAppRendersItsWidgetsAndSaysPageFalse() {
        FakePlugin plugin = new FakePlugin();
        Apps[] apps = new Apps[1];
        device(plugin, apps);
        apps[0].page = false;
        JsonArray front = new JsonArray();
        JsonObject w = new JsonObject();
        w.addProperty("id", "status");
        w.addProperty("size", "s");
        w.addProperty("rendered", true);
        w.addProperty("ready", "signal");
        w.addProperty("ready_ms", 40);
        w.addProperty("opens", false);
        front.add(w);
        apps[0].frontWidgets = front;
        JsonObject r = run(plugin, "app_report", "{\"app\":\"counter\",\"version\":\"v2\"}");
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertFalse(r.get("open").getAsBoolean());
        assertFalse(r.get("page").getAsBoolean());
        assertEquals("v2", str(r, "cached_version"));
        assertTrue(str(r, "outcome"), str(r, "outcome").startsWith("Counter is a widget-only app (page: false)"));
        assertTrue(str(r, "outcome"), str(r, "outcome").contains("widgets: "));
        assertFalse(r.getAsJsonArray("widgets").get(0).getAsJsonObject().get("opens").getAsBoolean());
        // With a page: no page key (the older shape).
        apps[0].page = true;
        r = run(plugin, "app_report", "{\"app\":\"counter\",\"version\":\"v2\"}");
        assertFalse(r.has("page"));
    }
}
