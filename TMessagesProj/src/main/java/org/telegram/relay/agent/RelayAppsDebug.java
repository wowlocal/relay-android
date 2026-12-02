package org.telegram.relay.agent;

import android.content.Intent;
import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.TextView;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.AppProfiles;
import org.relaychat.agent.android.page.ScriptRuntime;
import org.relaychat.agent.session.AgentHost;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.MainTabsActivity;

import java.util.Map;
import java.util.concurrent.Callable;

/**
 * The bot apps' debug remote (afatDebug only; iOS {@code relay-remote.py apps do=…}):
 *
 * <pre>
 * adb shell am broadcast -a org.relaychat.DEBUG_APPS -p org.relaychat.android.debug --es op &lt;op&gt; --es rid &lt;id&gt; [--es k v …]
 * </pre>
 *
 * Ops: {@code state} (the list, cache, badges, the sync log with ms stamps, the layout, the open app's version, loads and
 * console, {@code open}/{@code openApp}, {@code top}, the tab's badge and labels, {@code agent.log}), {@code tab} (shows
 * the Apps tab), {@code open app=}, {@code close [app=]}, {@code pull}, {@code reset app=}, {@code delete app=},
 * {@code js app= code= [timeout=]} (the body of an async function in the open app's page world: {@code extra.value}),
 * {@code browser-tile} (as the tile's tap), {@code screen-rect [app=]} (the open app's web view on screen, px),
 * {@code tiles} (the tab's tiles with rects), {@code reveal app=}, {@code ui} (the capsule, the open menu's items and a
 * confirmation's buttons, with rects for real taps), {@code menu which=tile|screen app=} and {@code confirm [cancel=1]}
 * (fallbacks for those taps), {@code fallback on=1|0} (the host-encoded origin instead of a profile, for the next
 * pages); phase 5: {@code state.native} (hidden pages, stats, log, userAgent) and {@code state.personPage} (the bar's
 * text and Done / Stop rects), {@code person-done}, {@code person-stop}, {@code native-trim}; phase 6: {@code state.agent}
 * (outbox, holdOutbox, cacheEntries, stats, presence, log), {@code agent-hold on=1|0}, {@code agent-flush},
 * {@code agent-cache-clear}. Answers as {@code DEBUG_AGENT}: {@code files/relay-agent-<rid>.json}, logcat {@code DEBUG_APPS <op> ok rid=}.
 */
final class RelayAppsDebug {
    private RelayAppsDebug() {
    }

    static boolean handle(int account, String op, final Intent intent, JsonObject extra, JsonObject out) throws Exception {
        final RelayAgentCoordinator c = RelayAgentCoordinator.of(account);
        if (c == null) {
            out.addProperty("error", "no agent session for account " + account);
            return false;
        }
        final RelayApps apps = c.apps;
        final String app = intent.getStringExtra("app") != null ? intent.getStringExtra("app").toLowerCase(java.util.Locale.ROOT) : null;
        switch (op) {
            case "state": {
                JsonObject s = apps.debugState();
                for (Map.Entry<String, JsonElement> e : s.entrySet()) extra.add(e.getKey(), e.getValue());
                JsonObject screen = RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        JsonObject o = new JsonObject();
                        RelayAppScreen top = RelayApps.topScreen();
                        o.addProperty("open", top != null ? top.appId : "");
                        o.addProperty("top", topName());
                        RelayAppScreen any = top;
                        if (any == null) {
                            for (int i = apps.screens.size() - 1; i >= 0 && any == null; i--) {
                                if (apps.screens.get(i).isOpen()) any = apps.screens.get(i);
                            }
                        }
                        if (any != null) o.add("screen", any.debugState());
                        o.addProperty("screens", apps.screens.size());
                        o.addProperty("tabShown", tabShown());
                        RelayAppsTab tab = RelayAppsTab.visible;
                        o.addProperty("offlineShown", tab != null && tab.statusShown());
                        o.addProperty("dark", apps.isDark());
                        MainTabsActivity main = mainTabs();
                        o.add("tabLabels", RelayAppsTabs.labels(main != null ? main.tabs : null));
                        o.add("profiles", stringArray(AppProfiles.all()));
                        boolean blank = false;
                        java.util.ArrayList<org.telegram.ui.web.BrowserHistory.Entry> history = org.telegram.ui.web.BrowserHistory.getHistory();
                        if (history != null) {
                            for (org.telegram.ui.web.BrowserHistory.Entry e : history) {
                                if (e.url != null && e.url.startsWith("about:")) blank = true;
                            }
                        }
                        o.addProperty("historyHasBlank", blank);
                        o.addProperty("historySize", history != null ? history.size() : 0);
                        return o;
                    }
                }, new JsonObject());
                for (Map.Entry<String, JsonElement> e : screen.entrySet()) extra.add(e.getKey(), e.getValue());
                extra.addProperty("openApp", extra.has("open") ? extra.get("open").getAsString() : "");
                extra.addProperty("tabBadge", RelayAppsTabs.shownBadge(account));
                extra.addProperty("addressFocused", Boolean.TRUE.equals(c.screens.addressFocused()));
                AgentHost.BrowserPage top = c.screens.topPage();
                extra.addProperty("topPage", top == null ? "none" : top.appId() != null ? "app:" + top.appId() : "browser");
                // Phase 5: the native helpers (pages, stats, log, userAgent) and the person page (the bar's text, rects).
                extra.add("native", apps.appNative.helpers.debugState());
                extra.add("personPage", RelayPersonPage.debugState());
                // Phase 6: relay.agent (outbox, holdOutbox, cacheEntries, stats, presence, log).
                JsonObject agent = c.agent.debugState();
                agent.addProperty("foreground", c.appState.isForeground());
                agent.addProperty("selectedAccount", c.appState.isSelectedAccount());
                extra.add("agent", agent);
                return true;
            }
            case "person-done":
            case "person-stop": {
                RelayPersonPage p = RelayPersonPage.current;
                if (p == null) return fail(out, "no person page is shown");
                p.finish(op.equals("person-done") ? "done" : "stopped");
                return true;
            }
            case "agent-hold": {
                boolean on = !"0".equals(intent.getStringExtra("on"));
                c.agent.outbox.setHold(on);
                if (!on) c.agent.outbox.flushLater("unhold");
                extra.addProperty("holdOutbox", on);
                return true;
            }
            case "agent-flush":
                c.agent.outbox.flush("debug");
                extra.add("agent", c.agent.debugState());
                return true;
            case "agent-cache-clear":
                c.agent.cache.clear();
                extra.addProperty("cacheEntries", c.agent.cache.size());
                return true;
            case "native-trim":
                extra.addProperty("closed", apps.appNative.helpers.trimMemory());
                return true;
            case "tab": {
                Boolean ok = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return showTab();
                    }
                }, Boolean.FALSE, 5_000);
                Thread.sleep(400);
                return ok != null && ok;
            }
            case "open": {
                if (app == null) return fail(out, "app= is required");
                RelayAppScreen s = RelayMain.call(new Callable<RelayAppScreen>() {
                    @Override
                    public RelayAppScreen call() {
                        return apps.open(app);
                    }
                }, null, 5_000);
                if (s == null) return fail(out, "the app cannot be opened (unknown, or nothing to open it from)");
                long timeout = intent.getStringExtra("load_ms") != null ? Long.parseLong(intent.getStringExtra("load_ms")) : 8_000;
                if (s.page() != null) {
                    JsonObject report = s.agentPage.loadReport(s.page().headVersion() != null ? s.page().headVersion() : "", timeout);
                    extra.add("report", report);
                }
                return true;
            }
            case "close": {
                Boolean ok = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        RelayAppScreen s = app != null ? apps.screenOf(app) : RelayApps.topScreen();
                        if (s == null) return false;
                        s.closeScreen();
                        return true;
                    }
                }, Boolean.FALSE);
                return ok != null && ok;
            }
            case "pull":
                apps.pull("debug");
                extra.add("state", apps.debugState());
                return !apps.sync.lastSyncFailed();
            case "reset": {
                if (app == null) return fail(out, "app= is required");
                JsonObject r = apps.resetStorage(app);
                if (r != null) extra.add("result", r);
                return r != null;
            }
            case "delete": {
                if (app == null) return fail(out, "app= is required");
                return apps.delete(app);
            }
            case "js": {
                final String code = intent.getStringExtra("code");
                WebView w = RelayMain.call(new Callable<WebView>() {
                    @Override
                    public WebView call() {
                        RelayAppScreen s = app != null ? apps.screenOf(app) : RelayApps.topScreen();
                        return s != null && s.page() != null && !s.page().isDestroyed() ? s.page().webView() : null;
                    }
                }, null);
                if (w == null || code == null) return fail(out, "no open app" + (app != null ? " " + app : "") + " (or no code)");
                long timeout = intent.getStringExtra("timeout") != null ? Long.parseLong(intent.getStringExtra("timeout")) : 10_000;
                JsonElement value = ScriptRuntime.of(w).evalAsync(code, timeout);
                extra.add("result", value);
                boolean ok = value.isJsonObject() && value.getAsJsonObject().has("ok") && value.getAsJsonObject().get("ok").getAsBoolean();
                if (ok && value.getAsJsonObject().has("value")) extra.add("value", value.getAsJsonObject().get("value"));
                if (!ok) out.addProperty("error", value.toString());
                return ok;
            }
            case "browser-tile":
                RelayMain.call(new Callable<Void>() {
                    @Override
                    public Void call() {
                        c.screens.openBrowserTile();
                        return null;
                    }
                }, null);
                return true;
            case "screen-rect": {
                int[] r = RelayMain.call(new Callable<int[]>() {
                    @Override
                    public int[] call() {
                        RelayAppScreen s = app != null ? apps.screenOf(app) : RelayApps.topScreen();
                        if (s == null || s.page() == null || s.page().isDestroyed()) return null;
                        WebView w = s.page().webView();
                        int[] loc = new int[2];
                        w.getLocationOnScreen(loc);
                        return new int[]{loc[0], loc[1], w.getWidth(), w.getHeight()};
                    }
                }, null);
                if (r == null) return fail(out, "no open app");
                extra.addProperty("x", r[0]);
                extra.addProperty("y", r[1]);
                extra.addProperty("width", r[2]);
                extra.addProperty("height", r[3]);
                return true;
            }
            case "tiles": {
                JsonArray tiles = RelayMain.call(new Callable<JsonArray>() {
                    @Override
                    public JsonArray call() {
                        RelayAppsTab tab = RelayAppsTab.visible;
                        return tab != null ? tab.debugTiles() : new JsonArray();
                    }
                }, new JsonArray());
                extra.add("tiles", tiles);
                return tiles.size() > 0;
            }
            case "reveal": {
                Boolean ok = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        RelayAppsTab tab = RelayAppsTab.visible;
                        return tab != null && app != null && tab.reveal("app:" + app);
                    }
                }, Boolean.FALSE);
                Thread.sleep(300);
                return ok != null && ok;
            }
            case "ui": {
                JsonObject ui = RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        return uiState(apps);
                    }
                }, new JsonObject());
                for (Map.Entry<String, JsonElement> e : ui.entrySet()) extra.add(e.getKey(), e.getValue());
                return true;
            }
            case "menu": {
                final String which = intent.getStringExtra("which") != null ? intent.getStringExtra("which") : "screen";
                Boolean ok = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        if (which.equals("screen")) {
                            RelayAppScreen s = RelayApps.topScreen();
                            if (s == null) return false;
                            s.showMenu();
                            return true;
                        }
                        RelayAppsTab tab = RelayAppsTab.visible;
                        if (tab == null || app == null) return false;
                        for (View v : tabTiles(tab)) {
                            if (v instanceof org.relaychat.agent.android.apps.AppTileView
                                    && ("app:" + app).equals(((org.relaychat.agent.android.apps.AppTileView) v).item.debugName())) {
                                tab.showMenu(v, app);
                                return true;
                            }
                        }
                        return false;
                    }
                }, Boolean.FALSE);
                return ok != null && ok;
            }
            case "confirm": {
                final boolean cancel = "1".equals(intent.getStringExtra("cancel"));
                Boolean ok = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        AlertDialog d = RelayAppScreen.confirm;
                        if (d == null) return false;
                        View b = d.getButton(cancel ? AlertDialog.BUTTON_NEGATIVE : AlertDialog.BUTTON_POSITIVE);
                        if (b == null) return false;
                        b.performClick();
                        return true;
                    }
                }, Boolean.FALSE);
                return ok != null && ok;
            }
            case "fallback": {
                AppProfiles.forceFallback = "1".equals(intent.getStringExtra("on"));
                extra.addProperty("multiProfile", AppProfiles.multiProfile());
                return true;
            }
            default:
                out.addProperty("error", "unknown op " + op);
                return false;
        }
    }

    private static boolean fail(JsonObject out, String why) {
        out.addProperty("error", why);
        return false;
    }

    private static JsonArray stringArray(java.util.List<String> list) {
        JsonArray a = new JsonArray();
        for (String s : list) a.add(s);
        return a;
    }

    /** The top of the stack as iOS names it: RelayAppScreen, BrowserScreen, RelayAppsTab, or the fragment's class. */
    static String topName() {
        BaseFragment f = LaunchActivity.getSafeLastFragment();
        if (f != null && f.getArticleViewer() != null) return "BrowserScreen";
        for (ArticleViewer v : ArticleViewer.activeSheets) {
            if (RelayBrowserHost.shown(v)) return "BrowserScreen";
        }
        if (f instanceof RelayAppScreen) return "RelayAppScreen";
        if (f instanceof MainTabsActivity) return ((MainTabsActivity) f).relayAppsShown() ? "RelayAppsTab" : "MainTabsActivity";
        return f != null ? f.getClass().getSimpleName() : "none";
    }

    static boolean tabShown() {
        BaseFragment f = LaunchActivity.getSafeLastFragment();
        return f instanceof MainTabsActivity && ((MainTabsActivity) f).relayAppsShown() && f.getArticleViewer() == null;
    }

    static MainTabsActivity mainTabs() {
        if (LaunchActivity.instance == null || LaunchActivity.instance.getActionBarLayout() == null) return null;
        for (BaseFragment f : LaunchActivity.instance.getActionBarLayout().getFragmentStack()) {
            if (f instanceof MainTabsActivity) return (MainTabsActivity) f;
        }
        return null;
    }

    /** Shows the Apps tab: closes what is above the main tabs (an app, a chat), then selects the tab. Main thread. */
    static boolean showTab() {
        MainTabsActivity main = mainTabs();
        if (main == null) return false;
        for (int i = 0; i < 8; i++) {
            BaseFragment last = LaunchActivity.getSafeLastFragment();
            if (last == null || last == main) break;
            last.finishFragment(false);
        }
        for (ArticleViewer v : new java.util.ArrayList<ArticleViewer>(ArticleViewer.activeSheets)) {
            if (RelayBrowserHost.shown(v) && v.sheet != null) v.sheet.dismiss(true);
        }
        main.relayShowApps();
        return true;
    }

    static java.util.List<View> tabTiles(RelayAppsTab tab) {
        java.util.List<View> out = new java.util.ArrayList<View>();
        View root = tab.getFragmentView();
        collect(root, out);
        return out;
    }

    private static void collect(View v, java.util.List<View> out) {
        if (v instanceof org.relaychat.agent.android.apps.AppTileView) out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), out);
        }
    }

    /** The capsule, the open menu (title and items) and a confirmation, with rects in display px. Main thread. */
    static JsonObject uiState(RelayApps apps) {
        JsonObject o = new JsonObject();
        RelayAppScreen s = RelayApps.topScreen();
        if (s != null && s.capsule() != null) {
            o.add("more", rect(s.capsule().moreRect()));
            o.add("close", rect(s.capsule().closeRect()));
            o.addProperty("menuTitle", s.menuTitle());
        }
        ItemOptions menu = RelayAppScreen.shownMenu != null && RelayAppScreen.shownMenu.isShown() ? RelayAppScreen.shownMenu
                : RelayAppsTab.shownMenu != null && RelayAppsTab.shownMenu.isShown() ? RelayAppsTab.shownMenu : null;
        if (menu != null && menu.actionBarPopupWindow != null && menu.actionBarPopupWindow.getContentView() != null) {
            JsonArray items = new JsonArray();
            texts(menu.actionBarPopupWindow.getContentView(), items);
            o.add("menu", items);
        }
        AlertDialog d = RelayAppScreen.confirm;
        if (d != null && d.isShowing()) {
            JsonObject conf = new JsonObject();
            View pos = d.getButton(AlertDialog.BUTTON_POSITIVE);
            View neg = d.getButton(AlertDialog.BUTTON_NEGATIVE);
            if (pos != null) conf.add("positive", rect(AppRect.of(pos)));
            if (neg != null) conf.add("negative", rect(AppRect.of(neg)));
            JsonArray texts = new JsonArray();
            if (d.getWindow() != null) texts(d.getWindow().getDecorView(), texts);
            conf.add("texts", texts);
            o.add("confirm", conf);
        }
        return o;
    }

    private static void texts(View v, JsonArray out) {
        if (v == null || v.getVisibility() != View.VISIBLE) return;
        if (v instanceof TextView && ((TextView) v).getText() != null && ((TextView) v).getText().length() > 0) {
            JsonObject t = rect(AppRect.of(v));
            t.addProperty("text", ((TextView) v).getText().toString());
            out.add(t);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) texts(g.getChildAt(i), out);
        }
    }

    static JsonObject rect(Rect r) {
        JsonObject o = new JsonObject();
        o.addProperty("x", r.left);
        o.addProperty("y", r.top);
        o.addProperty("width", r.width());
        o.addProperty("height", r.height());
        o.addProperty("cx", r.centerX());
        o.addProperty("cy", r.centerY());
        return o;
    }

    static final class AppRect {
        static Rect of(View v) {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            return new Rect(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight());
        }
    }
}
