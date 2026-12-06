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
 * {@code agent-cache-clear}; hidden app icons (§21): {@code icon app= value=hide|show|default} (the person's Hide Icon /
 * Show Icon, or no choice), {@code menu which=widget app= widget=} (a widget's menu), and {@code menu} answering the
 * shown menu's {@code titles}; {@code state.apps[]} has {@code showIcon}, {@code botShowIcon}, {@code iconChoice},
 * {@code iconHidden}, {@code iconOnTab}. The tab's layout (docs relay-apps-layout.md): {@code card-state} (the card: state, item,
 * rest and tile rects in window px, marks, the last open/close frame stats), {@code card-collapse}, {@code card-fullscreen},
 * {@code card-swipe fraction= release=0|1}, {@code card-slow factor= [motion=force|auto]}, {@code open-mode app=
 * value=card|fullscreen|default}, {@code move app= [widget=] to=}, {@code layout-report [send=0]}; {@code tap} goes through
 * the open mode (card or full screen); {@code state.manifests} have {@code openMode}, {@code iconOpenMode},
 * {@code manifestOpenMode}, {@code botOpenMode}, {@code openModeChoice}, {@code cardHeight}; {@code state} has
 * {@code botLayouts}, {@code layoutChanged}, {@code layoutChangedBy}, {@code layoutDeferred}, {@code card}. Relevance (design P3): {@code relevance do=state} (the
 * engine's report, errors, the outbox, the sync log, the tab's composition), {@code do=explain target= [surface=]},
 * {@code do=set-now at=<wall ms> | 0} (the engine's clock; the tab composes again), {@code do=event app= type= [widget=]
 * [props=<json>]}, {@code do=pin target= [surface=apps|hub] [on=1|0]}, {@code do=snooze target= ms=|0},
 * {@code do=less target=}, {@code do=show-now target=}, {@code do=suggestions on=1|0}, {@code do=compose} (as if the tab
 * appeared), {@code do=sync}. Answers as {@code DEBUG_AGENT}: {@code files/relay-agent-<rid>.json}, logcat {@code DEBUG_APPS <op> ok rid=}.
 */
final class RelayAppsDebug {
    private RelayAppsDebug() {
    }

    /** {@code relevance do=…} (design P3: the smoke's --relevance drives the engine's clock and inputs). Lane work blocks. */
    private static boolean relevance(final RelayApps apps, final Intent intent, JsonObject extra) throws Exception {
        final org.relaychat.agent.relevance.RelevanceAccount r = apps.relevance;
        String what = intent.getStringExtra("do") != null ? intent.getStringExtra("do") : "state";
        String target = intent.getStringExtra("target");
        String surface = intent.getStringExtra("surface") != null ? intent.getStringExtra("surface") : "apps";
        final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        final JsonObject[] box = {new JsonObject()};
        final boolean[] ok = {true};
        Runnable recompose = () -> RelayMain.post(() -> {
            RelayAppsTab tab = RelayAppsTab.visible;
            if (tab != null) tab.debugRecompose();
        });
        switch (what) {
            case "state":
                apps.onLane(() -> {
                    box[0] = r.debugState();
                    done.countDown();
                });
                break;
            case "explain":
                apps.onLane(() -> {
                    box[0] = r.explain(target, surface);
                    ok[0] = !box[0].has("error");
                    done.countDown();
                });
                break;
            case "set-now": {
                final long at = parseLong(intent.getStringExtra("at"), 0);
                apps.onLane(() -> {
                    r.setNow(at);
                    box[0].addProperty("now", r.clock.wallMs());
                    done.countDown();
                });
                break;
            }
            case "event": {
                final String app = intent.getStringExtra("app"), type = intent.getStringExtra("type"), widget = intent.getStringExtra("widget");
                final String props = intent.getStringExtra("props");
                apps.onLane(() -> {
                    JsonObject p = props != null ? org.relaychat.agent.apps.Util.parseObject(props) : null;
                    String why = r.pageEvent(app, widget, type, p);
                    ok[0] = why == null;
                    if (why != null) box[0].addProperty("error", why);
                    done.countDown();
                });
                break;
            }
            case "pin": {
                final boolean on = !"0".equals(intent.getStringExtra("on"));
                apps.onLane(() -> {
                    if (on) r.person.pin(surface, target);
                    else r.person.unpin(surface, target);
                    done.countDown();
                });
                break;
            }
            case "snooze": {
                final long ms = parseLong(intent.getStringExtra("ms"), 3_600_000L);
                apps.onLane(() -> {
                    org.relaychat.agent.relevance.RelevanceEngine.Target t = org.relaychat.agent.relevance.RelevanceAccount.parseTarget(target);
                    if (t == null) ok[0] = false;
                    else if (ms <= 0) r.engine.endSnooze(t);
                    else r.engine.snooze(t, r.clock.wallMs() + ms);
                    done.countDown();
                });
                break;
            }
            case "less":
                apps.onLane(() -> {
                    box[0].addProperty("level", r.person.showLess(target));
                    done.countDown();
                });
                break;
            case "show-now":
                apps.onLane(() -> {
                    r.person.showNow(target);
                    done.countDown();
                });
                break;
            case "suggestions": {
                final boolean on = !"0".equals(intent.getStringExtra("on"));
                apps.onLane(() -> {
                    r.setSuggestionsOnTop(on);
                    done.countDown();
                });
                break;
            }
            case "sync":
                apps.onLane(() -> {
                    ok[0] = r.sync(android.os.Build.MODEL, "debug");
                    done.countDown();
                });
                break;
            case "compose":
                done.countDown();
                break;
            case "hidden": {
                // Hidden for Now: open=1 shows the sheet (as a tap on "N hidden for now"), open=0 closes it.
                final boolean open = !"0".equals(intent.getStringExtra("open"));
                RelayMain.post(() -> {
                    RelayAppsTab tab = RelayAppsTab.visible;
                    if (tab != null) {
                        if (open) tab.showHiddenSheet();
                        else if (tab.hiddenSheet != null) tab.hiddenSheet.dismiss();
                    }
                    box[0].addProperty("sheet", tab != null && tab.hiddenSheet != null && tab.hiddenSheet.isShowing());
                    done.countDown();
                });
                break;
            }
            default:
                extra.addProperty("error", "relevance do=state|explain|set-now|event|pin|snooze|less|show-now|suggestions|sync|compose|hidden");
                return false;
        }
        if (!done.await(20, java.util.concurrent.TimeUnit.SECONDS)) {
            extra.addProperty("error", "the apps lane did not answer");
            return false;
        }
        if (!what.equals("state") && !what.equals("explain") && !what.equals("hidden")) recompose.run();
        for (Map.Entry<String, JsonElement> e : box[0].entrySet()) extra.add(e.getKey(), e.getValue());
        // The tab makes its plan on the apps lane: wait for it (at most 5 s).
        JsonObject tab = null;
        long end = System.currentTimeMillis() + 5_000;
        do {
            Thread.sleep(100);
            tab = RelayMain.call(new Callable<JsonObject>() {
                @Override
                public JsonObject call() {
                    RelayAppsTab t = RelayAppsTab.visible;
                    return t != null ? t.debugRelevance() : null;
                }
            }, null);
        } while (tab != null && (tab.get("pending").getAsBoolean() || tab.get("fresh").getAsBoolean()) && System.currentTimeMillis() < end);
        if (tab != null) extra.add("tab", tab);
        return ok[0];
    }

    private static long parseLong(String s, long fallback) {
        try {
            return s != null ? Long.parseLong(s.trim()) : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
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
                        if (any != null) {
                            JsonObject st = any.debugState();
                            o.add("screen", st);
                            if (st.has("url")) o.add("url", st.get("url"));
                        }
                        o.addProperty("screens", apps.screens.size());
                        o.addProperty("tabShown", tabShown());
                        RelayAppsTab tab = RelayAppsTab.visible;
                        o.addProperty("offlineShown", tab != null && tab.statusShown());
                        RelayAppCard card = tab != null ? tab.card() : null;
                        o.addProperty("cardApp", card != null ? card.appId : "");
                        if (card != null) o.add("card", card.debugState());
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
                // Phase 7: the widgets (host: window, live, LRU, entries, snapshots, stats, log; tiles), the manifests,
                // the morph and the benchmark.
                extra.add("widgets", widgetsState(apps));
                extra.add("manifests", manifests(apps));
                extra.add("morph", morphState());
                extra.add("bench", ScrollBenchmarkState.get());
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
                if (s == null && !apps.sync.hasPage(app)) {
                    extra.addProperty("page", false);
                    return fail(out, app + " is a widget-only app (relay.json page: false): it has no page to open");
                }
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
                        if (s == null && apps.card != null && apps.card.isOpen() && (app == null || apps.card.appId.equals(app))) {
                            // The app expanded in place on the Apps tab.
                            org.relaychat.agent.android.apps.AppWebPage p = apps.card.page();
                            return p != null && !p.isDestroyed() ? p.webView() : null;
                        }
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
            case "relevance":
                return relevance(apps, intent, extra);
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
                        String widget = intent.getStringExtra("widget");
                        return tab != null && app != null && tab.reveal(widget != null ? "widget:" + app + "/" + widget + ":" : "app:" + app);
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
                final String widget = intent.getStringExtra("widget");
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
                        if (which.equals("widget")) {
                            // A widget's touch-and-hold menu (Open <app> / Show Icon when its app's icon is hidden).
                            if (widget == null) return false;
                            for (View v : widgetCells(tab)) {
                                org.relaychat.agent.android.apps.WidgetCellView cell = (org.relaychat.agent.android.apps.WidgetCellView) v;
                                if (cell.item.app.equals(app) && cell.item.widget.equals(widget)) {
                                    tab.showWidgetMenu(cell);
                                    return true;
                                }
                            }
                            return false;
                        }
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
                if (ok == null || !ok) return false;
                // The shown menu's titles (the same texts as ui.menu, without rects).
                JsonArray titles = RelayMain.call(new Callable<JsonArray>() {
                    @Override
                    public JsonArray call() {
                        JsonArray out = new JsonArray();
                        JsonElement items = uiState(apps).get("menu");
                        if (items != null && items.isJsonArray()) {
                            for (JsonElement e : items.getAsJsonArray()) out.add(e.getAsJsonObject().get("text"));
                        }
                        return out;
                    }
                }, new JsonArray());
                extra.add("titles", titles);
                return true;
            }
            case "icon": {
                // The person's Hide Icon / Show Icon (as the menus), or no choice (default): §21.
                final String value = intent.getStringExtra("value");
                if (app == null || !("hide".equals(value) || "show".equals(value) || "default".equals(value))) {
                    return fail(out, "app= and value=hide|show|default are required");
                }
                if (apps.sync.app(app) == null) return fail(out, "no such app on this device: " + app);
                if (!apps.sync.hasPage(app)) return fail(out, app + " is a widget-only app (relay.json page: false): its icon has no choice");
                boolean changed = apps.sync.setIconChoice(app, "default".equals(value) ? null : Boolean.valueOf("show".equals(value)));
                org.relaychat.agent.apps.LayoutState layout = apps.sync.layout();
                extra.addProperty("changed", changed);
                extra.addProperty("iconHidden", layout.iconHidden(app));
                extra.addProperty("iconOnTab", layout.items.contains(org.relaychat.agent.apps.GridItem.app(app)));
                JsonArray names = new JsonArray();
                for (String n : layout.debugNames()) names.add(n);
                extra.add("layout", names);
                return true;
            }
            // MARK: The Apps tab's layout (docs relay-apps-layout.md)
            case "card-state": {
                JsonObject st = RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        RelayAppsTab tab = RelayAppsTab.visible;
                        return tab != null ? tab.debugCardState() : null;
                    }
                }, null);
                if (st == null) return fail(out, "the Apps tab is not shown");
                for (Map.Entry<String, JsonElement> e : st.entrySet()) extra.add(e.getKey(), e.getValue());
                return true;
            }
            case "card-collapse":
            case "card-fullscreen":
            case "card-swipe": {
                final String action = op.substring("card-".length());
                final float fraction = parseFloat(intent.getStringExtra("fraction"), 0.5f);
                final boolean release = !"0".equals(intent.getStringExtra("release"));
                Boolean ok = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        RelayAppsTab tab = RelayAppsTab.visible;
                        return tab != null && tab.debugCard(action, fraction, release);
                    }
                }, Boolean.FALSE);
                return ok != null && ok ? true : fail(out, "no card is up (or it is not at rest)");
            }
            case "card-slow": {
                float factor = Math.max(0.1f, Math.min(40f, parseFloat(intent.getStringExtra("factor"), 1f)));
                org.relaychat.agent.android.apps.AppCard.slowFactor = factor;
                String motion = intent.getStringExtra("motion");
                if (motion != null) org.relaychat.agent.android.apps.AppCard.forceMotion = "1".equals(motion) || "force".equals(motion);
                extra.addProperty("slowFactor", factor);
                extra.addProperty("forceMotion", org.relaychat.agent.android.apps.AppCard.forceMotion);
                return true;
            }
            case "open-mode": {
                // The person's Tap Opens ▸ Card / Full Screen (as the menus), or no choice (default).
                final String value = intent.getStringExtra("value");
                if (app == null || !("card".equals(value) || "fullscreen".equals(value) || "default".equals(value))) {
                    return fail(out, "app= and value=card|fullscreen|default are required");
                }
                if (apps.sync.app(app) == null) return fail(out, "no such app on this device: " + app);
                apps.sync.setOpenMode(app, "card".equals(value) ? org.relaychat.agent.apps.AppManifest.OPEN_EXPAND
                        : "fullscreen".equals(value) ? org.relaychat.agent.apps.AppManifest.OPEN_FULLSCREEN : null);
                extra.addProperty("openMode", apps.sync.openMode(app, false));
                extra.addProperty("iconOpenMode", apps.sync.openMode(app, true));
                return true;
            }
            case "move": {
                final String widget = intent.getStringExtra("widget");
                final int to = (int) parseFloat(intent.getStringExtra("to"), 1f);
                if (app == null) return fail(out, "app= [widget=] to= are required");
                Boolean moved = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        RelayAppsTab tab = RelayAppsTab.visible;
                        return tab != null && tab.debugMove(app, widget, to);
                    }
                }, Boolean.FALSE);
                JsonArray names = new JsonArray();
                for (String n : apps.sync.layout().debugNames()) names.add(n);
                extra.add("layout", names);
                return moved != null && moved ? true : fail(out, "no such tile, or it is there already");
            }
            case "layout-report": {
                // What the device reports to the bots (PUT v1/layout/device), and send it now (send=0: only show it).
                extra.add("body", apps.sync.layoutReportBody());
                if (!"0".equals(intent.getStringExtra("send"))) extra.addProperty("sent", apps.sync.reportLayout());
                return true;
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
            // MARK: Phase 7 (widgets)
            case "widgets": {
                for (Map.Entry<String, JsonElement> e : widgetsState(apps).entrySet()) extra.add(e.getKey(), e.getValue());
                JsonObject w = new JsonObject();
                for (Map.Entry<String, JsonElement> e : extra.entrySet()) w.add(e.getKey(), e.getValue());
                extra.add("widgets", w);
                return true;
            }
            case "tap": {
                if (app == null) return fail(out, "app= is required");
                final String widget = intent.getStringExtra("widget");
                JsonObject tapped = RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        RelayAppsTab tab = RelayAppsTab.visible;
                        return tab != null ? tab.debugTap(app, widget) : null;
                    }
                }, null);
                if (tapped == null) return fail(out, "no such tile on the shown Apps tab");
                for (Map.Entry<String, JsonElement> e : tapped.entrySet()) extra.add(e.getKey(), e.getValue());
                // A widget that opens nothing answers ok with opened: false (the UI's tap did what it does).
                return !tapped.has("reason") && !tapped.get("opened").getAsBoolean() ? fail(out, "the tap did not open the app") : true;
            }
            case "widget-policy": {
                final org.relaychat.agent.apps.WidgetPool.Policy p = org.relaychat.agent.apps.WidgetPool.Policy.of(intent.getStringExtra("policy"));
                if (p == null) return fail(out, "policy= live|snapshotWhileScrolling|snapshotOnly");
                RelayMain.call(new Callable<Void>() {
                    @Override
                    public Void call() {
                        apps.widgets.setPolicy(p);
                        return null;
                    }
                }, null);
                extra.addProperty("policy", p.wire);
                return true;
            }
            case "glass": {
                final String g = intent.getStringExtra("glass");
                if (!"liquid".equals(g) && !"blur".equals(g) && !"none".equals(g)) return fail(out, "glass= liquid|blur|none");
                String eff = RelayMain.call(new Callable<String>() {
                    @Override
                    public String call() {
                        RelayAppsTab tab = RelayAppsTab.visible;
                        if (tab == null) return null;
                        tab.setGlass(g);
                        return tab.glassEffective();
                    }
                }, null);
                if (eff == null) return fail(out, "the Apps tab is not shown");
                extra.addProperty("glass", g);
                extra.addProperty("effective", eff);
                return true;
            }
            case "widget-js": {
                final String widget = intent.getStringExtra("widget");
                final String code = intent.getStringExtra("code");
                if (app == null || widget == null || code == null) return fail(out, "app=, widget= and code= are required");
                final org.relaychat.agent.apps.AppManifest.Size size = org.relaychat.agent.apps.AppManifest.Size.of(intent.getStringExtra("size"));
                WebView w = RelayMain.call(new Callable<WebView>() {
                    @Override
                    public WebView call() {
                        org.relaychat.agent.apps.WidgetKey k = apps.widgets.find(app, widget, size);
                        return k != null ? apps.widgets.webView(k) : null;
                    }
                }, null);
                if (w == null) return fail(out, "no live page for " + app + "/" + widget + (size != null ? ":" + size.wire : ""));
                long timeout = intent.getStringExtra("timeout") != null ? Long.parseLong(intent.getStringExtra("timeout")) : 10_000;
                JsonElement value = ScriptRuntime.of(w).evalAsync(code, timeout);
                extra.add("result", value);
                boolean ok = value.isJsonObject() && value.getAsJsonObject().has("ok") && value.getAsJsonObject().get("ok").getAsBoolean();
                if (ok && value.getAsJsonObject().has("value")) extra.add("value", value.getAsJsonObject().get("value"));
                if (!ok) out.addProperty("error", value.toString());
                return ok;
            }
            case "widget-kill": {
                final String widget = intent.getStringExtra("widget");
                Boolean ok = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        org.relaychat.agent.apps.WidgetKey k = app != null && widget != null ? apps.widgets.find(app, widget, null) : null;
                        if (k == null) {
                            // Any live widget page: the apps profile's renderer is shared by all of them.
                            for (com.google.gson.JsonElement e : apps.widgets.debugState().getAsJsonArray("entries")) {
                                JsonObject o = e.getAsJsonObject();
                                if (o.get("live").getAsBoolean()) {
                                    k = org.relaychat.agent.apps.WidgetKey.parse(o.get("key").getAsString());
                                    break;
                                }
                            }
                        }
                        return k != null && apps.widgets.killRenderer(k);
                    }
                }, Boolean.FALSE);
                return ok != null && ok || fail(out, "no live widget page, or the renderer cannot be terminated here");
            }
            case "widget-size": {
                final String widget = intent.getStringExtra("widget");
                final org.relaychat.agent.apps.AppManifest.Size size = org.relaychat.agent.apps.AppManifest.Size.of(intent.getStringExtra("size"));
                if (app == null || widget == null || size == null) return fail(out, "app=, widget= and size=s|m|l are required");
                apps.sync.setWidgetSize(app, widget, size);
                return true;
            }
            case "widget-remove": {
                final String widget = intent.getStringExtra("widget");
                if (app == null || widget == null) return fail(out, "app= and widget= are required");
                apps.sync.removeWidget(app, widget);
                return true;
            }
            case "widget-show": {
                final String widget = intent.getStringExtra("widget");
                if (app == null || widget == null) return fail(out, "app= and widget= are required");
                apps.sync.showWidget(app, widget);
                return true;
            }
            case "tab-scroll": {
                final int y = Math.round(Float.parseFloat(intent.getStringExtra("y") != null ? intent.getStringExtra("y") : "0") * org.telegram.messenger.AndroidUtilities.density);
                Integer now = RelayMain.call(new Callable<Integer>() {
                    @Override
                    public Integer call() {
                        RelayAppsTab tab = RelayAppsTab.visible;
                        if (tab == null) return null;
                        tab.scrollTo(y);
                        return tab.scrollY();
                    }
                }, null);
                if (now == null) return fail(out, "the Apps tab is not shown");
                Thread.sleep(300);
                extra.addProperty("scrollY", now);
                return true;
            }
            case "morph-slow": {
                float f = Float.parseFloat(intent.getStringExtra("factor") != null ? intent.getStringExtra("factor") : "1");
                org.relaychat.agent.android.apps.AppMorph.slowFactor = Math.max(0.1f, Math.min(30f, f));
                extra.addProperty("factor", org.relaychat.agent.android.apps.AppMorph.slowFactor);
                return true;
            }
            case "morph-state": {
                extra.add("morph", morphState());
                JsonObject top = RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        JsonObject o = new JsonObject();
                        o.addProperty("top", topName());
                        return o;
                    }
                }, new JsonObject());
                extra.add("top", top.get("top"));
                return true;
            }
            case "scrollbench": {
                final String matrix = intent.getStringExtra("matrix") != null ? intent.getStringExtra("matrix") : "quick";
                Boolean ok = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        RelayAppsTab tab = RelayAppsTab.visible;
                        return tab != null && tab.startBenchmark(matrix);
                    }
                }, Boolean.FALSE);
                return ok != null && ok || fail(out, "the Apps tab is not shown, or a benchmark runs");
            }
            case "bench-state": {
                extra.add("bench", ScrollBenchmarkState.get());
                String text = RelayMain.call(new Callable<String>() {
                    @Override
                    public String call() {
                        RelayAppsTab tab = RelayAppsTab.visible;
                        return tab != null ? tab.benchResults() : null;
                    }
                }, null);
                if (text != null) extra.addProperty("resultsShown", text);
                return true;
            }
            case "bench-close": {
                Boolean ok = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        RelayAppsTab tab = RelayAppsTab.visible;
                        return tab != null && tab.closeBenchResults();
                    }
                }, Boolean.FALSE);
                return ok != null && ok || fail(out, "no results card shown");
            }
            case "bench-cancel": {
                RelayMain.call(new Callable<Void>() {
                    @Override
                    public Void call() {
                        RelayAppsTab tab = RelayAppsTab.visible;
                        if (tab != null) tab.cancelBenchmark();
                        return null;
                    }
                }, null);
                return true;
            }
            default:
                out.addProperty("error", "unknown op " + op);
                return false;
        }
    }

    /** The widget host's state plus the tab's tiles ({item, frame: [x, y, w, h]} px) and its glass. */
    static JsonObject widgetsState(final RelayApps apps) {
        JsonObject o = RelayMain.call(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                JsonObject w = apps.widgets.debugState();
                RelayAppsTab tab = RelayAppsTab.visible;
                w.add("tiles", tab != null ? tab.debugTileFrames() : new JsonArray());
                w.addProperty("glass", tab != null ? tab.glassStyle() : "");
                w.addProperty("glassEffective", tab != null ? tab.glassEffective() : "");
                w.addProperty("scrollY", tab != null ? tab.scrollY() : 0);
                return w;
            }
        }, new JsonObject());
        return o != null ? o : new JsonObject();
    }

    /** Every app's widgets as its head declares them: {app: {version, widgets: ["id:sizes:interactive|plain"]}}. */
    static JsonObject manifests(RelayApps apps) {
        JsonObject o = new JsonObject();
        org.relaychat.agent.apps.LayoutState layout = apps.sync.layout();
        for (Map.Entry<String, org.relaychat.agent.apps.LayoutState.AppWidgets> e : layout.manifests.entrySet()) {
            JsonObject m = new JsonObject();
            m.addProperty("version", e.getValue().version);
            m.addProperty("page", e.getValue().page);
            m.addProperty("showIcon", e.getValue().showIcon);
            m.addProperty("parser", e.getValue().parser);
            // Open modes (docs relay-apps-layout.md): effective for a widget / the icon, and where each comes from.
            String app = e.getKey();
            m.addProperty("openMode", layout.openMode(app, false));
            m.addProperty("iconOpenMode", layout.openMode(app, true));
            m.addProperty("manifestOpenMode", e.getValue().openMode != null ? e.getValue().openMode : "");
            String revision = layout.layoutOpenMode.get(app);
            m.addProperty("layoutOpenMode", revision != null ? revision : "");
            String bot = layout.botOpenMode.get(app);
            m.addProperty("botOpenMode", bot != null ? bot : "");
            String choice = layout.openModeChoice.get(app);
            m.addProperty("openModeChoice", choice != null ? choice : "");
            m.addProperty("cardHeight", e.getValue().cardHeight != null ? e.getValue().cardHeight : 0);
            JsonArray list = new JsonArray();
            for (org.relaychat.agent.apps.AppManifest.Widget w : e.getValue().widgets) {
                StringBuilder sizes = new StringBuilder();
                for (org.relaychat.agent.apps.AppManifest.Size s : w.sizes) sizes.append(s.wire);
                // ":noopen" only for a widget that opens nothing (the older form stays for the rest).
                list.add(w.id + ":" + sizes + ":" + (w.interactive ? "interactive" : "plain") + (w.opens ? "" : ":noopen"));
            }
            m.add("widgets", list);
            o.add(e.getKey(), m);
        }
        return o;
    }

    /** The morph: the last marks (ms from the tap), geometry (window px), probes, and the top app screen's stage. */
    static JsonObject morphState() {
        JsonObject o = new JsonObject();
        o.add("last", org.relaychat.agent.android.apps.AppMorph.lastMarks);
        synchronized (org.relaychat.agent.android.apps.AppMorph.lastGeometry) {
            o.add("geometry", org.relaychat.agent.android.apps.AppMorph.lastGeometry.deepCopy());
        }
        synchronized (org.relaychat.agent.android.apps.AppMorph.lastProbe) {
            o.add("probe", org.relaychat.agent.android.apps.AppMorph.lastProbe.deepCopy());
        }
        o.addProperty("slowFactor", org.relaychat.agent.android.apps.AppMorph.slowFactor);
        JsonObject screen = RelayMain.call(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                RelayAppScreen s = RelayApps.topScreen();
                return s != null ? s.morphState() : new JsonObject();
            }
        }, new JsonObject());
        o.add("screen", screen);
        return o;
    }

    /** The benchmark's last run. */
    static final class ScrollBenchmarkState {
        static JsonObject get() {
            JsonObject s = org.relaychat.agent.android.apps.ScrollBenchmark.status;
            return s != null ? s.deepCopy() : new JsonObject();
        }
    }

    private static float parseFloat(String s, float fallback) {
        if (s == null) return fallback;
        try {
            return Float.parseFloat(s);
        } catch (NumberFormatException e) {
            return fallback;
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

    /** The tab's widget cells. Main thread. */
    static java.util.List<View> widgetCells(RelayAppsTab tab) {
        java.util.List<View> out = new java.util.ArrayList<View>();
        if (tab.getFragmentView() != null) collectCells(tab.getFragmentView(), out);
        return out;
    }

    private static void collectCells(View v, java.util.List<View> out) {
        if (v instanceof org.relaychat.agent.android.apps.WidgetCellView) out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectCells(g.getChildAt(i), out);
        }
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
