package org.telegram.relay.agent;

import android.content.Intent;
import android.util.Log;
import android.webkit.WebView;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.page.ScriptRuntime;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.session.Executor;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.relay.bridge.RelayHooks;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.ActionBar.BottomSheetTabs;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.LaunchActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * The agent browser's debug remote (afatDebug builds only, {@code RelayAgentDebugHooks}):
 *
 * <pre>
 * adb shell am broadcast -a org.relaychat.DEBUG_AGENT -p org.relaychat.android.debug --es op &lt;op&gt; --es rid &lt;id&gt; [--es k v …]
 * </pre>
 *
 * Ops: {@code state}, {@code allow}, {@code allow-always}, {@code deny}, {@code done}, {@code stop}, {@code forget},
 * {@code takeover}, {@code giveback}, {@code browse url=}, {@code minimize}, {@code maximize}, {@code close-browser},
 * {@code js code= which=top|minimized|popup|opener} (the body of an async function in the page's world; popup/opener:
 * the top browser when it is a sign-in popup, and the browser under it that opened it, B8), {@code ws-reconnect},
 * {@code input mode=auto|synthetic|native} (the tap strategy, for the pointer-probe table), {@code screen-rect} (the
 * top page's WebView on screen, for real taps), {@code renderer} (which WebViews share a renderer), {@code trust} (the
 * prelude's report on the top page); phase 2: {@code ui} (bar, cover, sheets, menus, the sign-in dialog, with rects
 * for real taps), {@code eval-once}, {@code eval-site}, {@code eval-deny}, {@code hold-menu which=stop},
 * {@code http-auth user= password= | cancel=1}, {@code person-request}, {@code ws-reconnect fresh=1}, {@code live};
 * phase 3: {@code context} (the browsing context: visits, kept pages, app, what each DM was told, the next descriptor),
 * {@code clear-history}, {@code select text=}, {@code app-used id= name= bot= open=}, {@code composer} (the open chat's
 * field and Send with rects, for real typing), {@code compose text= send=1}; offscreen O2/O3
 * (docs/relay/AGENT-OFFSCREEN.md): {@code presence} (the pill, glow, cards, request card, menus with rects),
 * {@code keep-awake} (the machine with Android's effective holds), {@code keep-awake-gap s=} / {@code keep-awake-cap s=}
 * (shorter thresholds for tests; {@code s=default} restores), {@code keep-awake-end reason=}, {@code sim what=run|command|
 * result|hand-over|consent-card|eval-card bot= url= message= declinable=1 ring=top|bottom} (a session without a bot:
 * nothing is posted to the plugin), {@code features add= remove=}, {@code card-put-away}, {@code request-done|cant|stop},
 * {@code notifications} (Relay's active notifications); parallel tasks phase 0 ({@link RelayAgentStageProbe}):
 * {@code probe-pages n= urls=a,b,c}, {@code probe-state}, {@code probe-scroll on=1|0 period_ms= dy=},
 * {@code probe-force-visible on=1|0}, {@code probe-eval i= code=}, {@code probe-close}. Each answer is
 * {@code files/relay-agent-<rid>.json} ({@code {ok, op, error?, extra}}) and the logcat line
 * {@code DEBUG_AGENT <op> ok|failed rid=<rid>} (tag RelayDebug). Ops run off the main thread.
 */
public final class RelayAgentDebug {
    private static final String TAG = "RelayDebug";

    private RelayAgentDebug() {
    }

    public static void run(final int account, final String op, final Intent intent) {
        run(account, op, intent, false);
    }

    /** {@code org.relaychat.DEBUG_APPS} (bot apps, B4): {@link RelayAppsDebug}, answered the same way. */
    public static void runApps(final int account, final String op, final Intent intent) {
        run(account, op, intent, true);
    }

    private static void run(final int account, final String op, final Intent intent, final boolean appsRemote) {
        final String rid = intent.getStringExtra("rid") != null ? intent.getStringExtra("rid") : "0";
        final String kind = appsRemote ? "DEBUG_APPS" : "DEBUG_AGENT";
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                JsonObject out = new JsonObject();
                out.addProperty("op", op);
                out.addProperty("rid", rid);
                JsonObject extra = new JsonObject();
                boolean ok;
                try {
                    ok = appsRemote ? RelayAppsDebug.handle(account, op == null ? "" : op, intent, extra, out)
                            : handle(account, op == null ? "" : op, intent, extra, out);
                } catch (Throwable e) {
                    Log.e(TAG, kind + " " + op, e);
                    out.addProperty("error", String.valueOf(e));
                    ok = false;
                }
                out.addProperty("ok", ok);
                out.add("extra", extra);
                write(rid, out);
                Log.i(TAG, kind + " " + op + " " + (ok ? "ok" : "failed") + " rid=" + rid);
            }
        }, appsRemote ? "apps-debug" : "agent-debug");
        t.start();
    }

    private static void write(String rid, JsonObject out) {
        File file = new File(ApplicationLoader.applicationContext.getFilesDir(), "relay-agent-" + rid.replaceAll("[^A-Za-z0-9_-]", "") + ".json");
        try (FileOutputStream stream = new FileOutputStream(file)) {
            stream.write(out.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            Log.e(TAG, "DEBUG_AGENT write", e);
        }
    }

    private static boolean handle(int account, String op, Intent intent, JsonObject extra, JsonObject out) throws Exception {
        if (op.equals("thread-open-delay")) {
            // Thread follow (docs/relay/THREAD-FOLLOW.md): latency before the automatic open's round trip is handled,
            // so the guards' re-check before the thread shows can be tried (--es ms 3000; 0 turns it off).
            String ms = intent.getStringExtra("ms");
            long delay = ms != null ? Long.parseLong(ms.trim()) : intent.getIntExtra("ms", 0);
            org.telegram.relay.ui.RelayThreadFollow.debugOpenDelayMs = Math.max(0, Math.min(delay, 60_000));
            extra.addProperty("ms", org.telegram.relay.ui.RelayThreadFollow.debugOpenDelayMs);
            return true;
        }
        if (op.equals("bot-topics")) {
            // Bot topics (docs/relay/BOT-TOPICS.md): the debug override. --es mode auto|on|off (absent: state only),
            // --es bot <username or user id> for one bot (else every bot DM).
            if (intent.getStringExtra("fail-next-send") != null) {
                org.telegram.relay.bridge.RelayBotTopics.debugFailNextSend = "1".equals(intent.getStringExtra("fail-next-send"));
                extra.addProperty("failNextSend", org.telegram.relay.bridge.RelayBotTopics.debugFailNextSend);
            }
            if (intent.getStringExtra("fail-rename") != null) {
                org.telegram.relay.bridge.RelayBotTopics.debugFailRename = "1".equals(intent.getStringExtra("fail-rename"));
                extra.addProperty("failRename", org.telegram.relay.bridge.RelayBotTopics.debugFailRename);
            }
            extra.add("state", org.telegram.relay.bridge.RelayBotTopics.debugSetOverride(account, intent.getStringExtra("bot"), intent.getStringExtra("mode")));
            return true;
        }
        if (op.equals("otter")) {
            // The floating otter (docs/relay-otter.md, Testability), setup only: --es do state|place|mood|reset|on|off;
            // place: --es corner tl|tr|bl|br [--es tucked 1]; mood: --es mood idle|thinking|speaking|needsYou|done|auto
            // (pins the drawn mood, for the per-state screenshots only).
            final String what = intent.getStringExtra("do") != null ? intent.getStringExtra("do") : "state";
            final String corner = intent.getStringExtra("corner");
            final boolean tucked = "1".equals(intent.getStringExtra("tucked"));
            final String mood = intent.getStringExtra("mood");
            String error = RelayMain.call(new Callable<String>() {
                @Override
                public String call() {
                    switch (what) {
                        case "state":
                            return null;
                        case "place": {
                            org.relaychat.agent.otter.RelayOtterGeometry.Corner c = org.relaychat.agent.otter.RelayOtterGeometry.Corner.parse(corner);
                            if (c == null) return "corner= tl|tr|bl|br";
                            RelayOtter.debugPlace(c, tucked);
                            return null;
                        }
                        case "mood": {
                            if ("auto".equals(mood)) {
                                RelayOtter.debugMood(null);
                                return null;
                            }
                            org.relaychat.agent.otter.RelayOtterMood m = org.relaychat.agent.otter.RelayOtterMood.parse(mood);
                            if (m == null) return "mood= idle|thinking|speaking|needsYou|done|auto";
                            RelayOtter.debugMood(m);
                            return null;
                        }
                        case "reset":
                            RelayOtter.debugReset();
                            return null;
                        case "on":
                        case "off":
                            RelayOtter.setEnabled("on".equals(what));
                            return null;
                        default:
                            return "do= state|place|mood|reset|on|off";
                    }
                }
            }, "main thread busy", 5_000);
            if (error != null) {
                out.addProperty("error", error);
                return false;
            }
            Thread.sleep(400);
            extra.add("state", RelayMain.call(new Callable<JsonObject>() {
                @Override
                public JsonObject call() {
                    return RelayOtter.debugState();
                }
            }, new JsonObject(), 5_000));
            return true;
        }
        if (op.equals("agent-control")) {
            // Agent control (docs/relay-agent-control.md), setup only: --es do state|cmd|hold; cmd: --es action ui_* --es
            // args '{json}' (run here as if the plugin sent it, from the person's agent); hold: --es on 1|0 (toasts and
            // banners wait for a tap).
            RelayAgentControlHost host = RelayAgentControlHost.of(account);
            if (host == null) {
                out.addProperty("error", "no agent control for account " + account);
                return false;
            }
            String what = intent.getStringExtra("do");
            if ("hold".equals(what)) {
                RelayAgentControlHost.holdOverlays = !"0".equals(intent.getStringExtra("on"));
                extra.addProperty("hold", RelayAgentControlHost.holdOverlays);
                return true;
            }
            if ("cmd".equals(what)) {
                String args = intent.getStringExtra("args");
                com.google.gson.JsonObject a = args != null && !args.isEmpty() ? com.google.gson.JsonParser.parseString(args).getAsJsonObject() : new com.google.gson.JsonObject();
                extra.add("result", host.debugRun(intent.getStringExtra("action"), a).toJson());
                return true;
            }
            extra.add("state", host.debugState());
            return true;
        }
        final RelayAgentCoordinator c = RelayAgentCoordinator.of(account);
        if (c == null && !op.equals("browse")) {
            out.addProperty("error", "no agent session for account " + account);
            return false;
        }
        switch (op) {
            case "phone": {
                // Phone control (docs/relay/AGENT-PHONE.md): --es action phone_* [--es args '{json}']; runs as a bot
                // would (no plugin, the consent granted) and answers the result JSON.
                String action = intent.getStringExtra("action");
                String args = intent.getStringExtra("args");
                JsonObject result = com.google.gson.JsonParser.parseString(c.session.debugPhone(action, args)).getAsJsonObject();
                extra.add("result", result);
                return result.has("ok") && result.get("ok").getAsBoolean();
            }
            case "state": {
                JsonObject s = c.session.debugState();
                for (Map.Entry<String, JsonElement> e : s.entrySet()) extra.add(e.getKey(), e.getValue());
                extra.addProperty("barView", c.ui.barText());
                // Browser v2: the start page on the browser shown on top, the favourites.
                extra.addProperty("startPage", RelayMain.call(new Callable<String>() {
                    @Override
                    public String call() {
                        return RelayBrowserV2.startPageText(c.screens.shownViewer());
                    }
                }, ""));
                extra.addProperty("favorites", RelayBrowserV2.favorites(account).toJson());
                extra.addProperty("browsersMinimized", c.screens.minimizedCount());
                extra.addProperty("browsersShown", c.screens.shownCount());
                extra.addProperty("renderGone", RelayAgentHooks.renderGoneCount());
                extra.addProperty("agentCrashes", RelayAgentHooks.agentCrashes());
                extra.addProperty("lastRenderGone", RelayAgentHooks.lastRenderGone());
                // O4: the recovery ladder's last run and the person's pages that show "This page stopped".
                org.relaychat.agent.android.page.RendererRecovery.Report rr = org.relaychat.agent.android.page.RendererRecovery.last();
                if (rr != null) extra.add("rendererRecovery", rr.toJson());
                // Independent review (Important 2): a stuck renderer left by a background close, recovered in front.
                extra.add("rendererLeftStuck", RelayBrowserHost.leftDebug());
                extra.add("pageStopped", RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        return RelayPageStopped.debugState();
                    }
                }, new JsonObject()));
                AgentHost.BrowserPage top = c.screens.topPage();
                extra.addProperty("topHosting", c.screens.hosting(top));
                extra.addProperty("lastOpen", c.screens.lastOpenDiagnostics);
                extra.addProperty("minimizedInHolder", c.screens.inHolder());
                popupState(c, extra);
                uiState(c, extra);
                // Offscreen O2/O3: the machine's state with what Android holds now, the presence's views.
                extra.add("keepAwake", RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        return RelayAgentAwake.debugState(account);
                    }
                }, new JsonObject()));
                extra.add("presenceViews", RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        return RelayAgentPresence.debugState();
                    }
                }, new JsonObject()));
                extra.addProperty("agentWatch", RelayAgentWatch.debugState());
                extra.add("botBanners", RelayBotBanners.debugState(account));
                extra.add("stage", RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        return RelayAgentStage.debugState();
                    }
                }, new JsonObject()));
                return true;
            }
            // The agent page and the person's per-site cache (WebMetadataCache): what the cache holds for url's site, and
            // the agent page's title (what its header shows) before and after the load path's cached-meta step for url.
            case "meta-probe": {
                final String url = intent.getStringExtra("url");
                JsonObject r = RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        JsonObject o = new JsonObject();
                        WebView w = RelayBrowserHost.webView(viewer(c, "agent"));
                        if (!(w instanceof org.telegram.ui.web.BotWebViewContainer.MyWebView) || url == null) return null;
                        org.telegram.ui.web.BotWebViewContainer.MyWebView mw = (org.telegram.ui.web.BotWebViewContainer.MyWebView) w;
                        String domain = AndroidUtilities.getHostAuthority(url, true);
                        org.telegram.ui.web.WebMetadataCache.WebMetadata meta = org.telegram.ui.web.WebMetadataCache.getInstance().get(domain);
                        o.addProperty("domain", domain);
                        o.addProperty("cached", meta != null);
                        if (meta != null) {
                            o.addProperty("cachedTitle", meta.title);
                            o.addProperty("cachedSitename", meta.sitename);
                        }
                        String before = mw.getTitle();
                        o.addProperty("before", before);
                        mw.checkCachedMetaProperties(url);
                        o.addProperty("after", mw.getTitle());
                        mw.setTitle(before);
                        o.addProperty("agentPage", w instanceof RelayAgentWebView);
                        return o;
                    }
                }, null);
                if (r == null) {
                    out.addProperty("error", "no agent page (or no url)");
                    return false;
                }
                extra.add("metaProbe", r);
                return true;
            }
            // The owner's switch "Show bot-message banners while browsing" (RelayBotBanners): on=0|1 sets it.
            case "bot-banners": {
                String on = intent.getStringExtra("on");
                if (on != null) RelayBotBanners.setShowWhileBrowsing(!"0".equals(on));
                extra.add("botBanners", RelayBotBanners.debugState(account));
                return true;
            }
            // Offscreen O2/O3 (docs/relay/AGENT-OFFSCREEN.md §5, §6).
            case "presence":
                extra.add("presenceViews", RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        return RelayAgentPresence.debugState();
                    }
                }, new JsonObject()));
                extra.addProperty("presence", c.session.presenceNow() != null ? c.session.presenceNow().text() : "");
                return true;
            case "keep-awake":
                extra.add("keepAwake", RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        return RelayAgentAwake.debugState(account);
                    }
                }, new JsonObject()));
                return true;
            // Cloud hand-off (docs/relay/AGENT-CLOUD.md): state, commit now, bring back, the local fence, the setting.
            case "cloud-state":
                extra.add("cloud", c.cloud.debugState());
                return true;
            case "cloud-commit":
                extra.addProperty("result", c.cloud.debugCommit());
                extra.add("cloud", c.cloud.debugState());
                return true;
            case "cloud-bringback": {
                String result = c.cloud.debugBringBack(intent.getStringExtra("site"));
                extra.addProperty("result", result);
                return !result.startsWith("no ") && !result.startsWith("site=");
            }
            case "cloud-forget-refused":
                // The lab's cases share one site: a correctly refused case would keep every later one on the phone.
                extra.addProperty("result", c.cloud.debugForgetRefused());
                return true;
            case "cloud-fence":
                extra.addProperty("result", c.cloud.debugFence(!"0".equals(intent.getStringExtra("on"))));
                return true;
            case "cloud-settings": {
                // --es enabled 1|0 --es tier auto|standard|reliable (absent: read the server's again)
                final String en = intent.getStringExtra("enabled");
                final String tier = intent.getStringExtra("tier");
                if (en == null && tier == null) {
                    c.cloud.refreshSettings();
                } else {
                    String[] error = new String[1];
                    org.relaychat.agent.cloud.CloudWire.Settings st = c.cloud.putSettings(en == null ? null : "1".equals(en), tier, null, error);
                    if (st == null) out.addProperty("error", error[0]);
                }
                extra.add("cloud", c.cloud.debugState());
                return out.get("error") == null;
            }
            case "keep-awake-gap":
            case "keep-awake-cap": {
                String v = intent.getStringExtra("s");
                org.relaychat.agent.session.KeepAwake.Timing t = RelayAgentAwake.machine().timing;
                boolean gap = op.equals("keep-awake-gap");
                long ms = v == null || v.equals("default") ? (gap ? 180_000 : 600_000) : Math.round(Double.parseDouble(v) * 1000);
                if (gap) t.gapMs = ms;
                else t.handOverFgsCapMs = ms;
                extra.addProperty("gapMs", t.gapMs);
                extra.addProperty("handOverFgsCapMs", t.handOverFgsCapMs);
                return true;
            }
            case "keep-awake-end": {
                String reason = intent.getStringExtra("reason") != null ? intent.getStringExtra("reason") : "debug";
                RelayAgentAwake.machine().endAll(reason);
                return true;
            }
            case "sim": {
                String what = intent.getStringExtra("what") != null ? intent.getStringExtra("what") : "run";
                String ring = intent.getStringExtra("ring");
                String result = c.session.debugSimulate(what, intent.getStringExtra("bot"), intent.getStringExtra("url"), intent.getStringExtra("message"),
                        "1".equals(intent.getStringExtra("declinable")), ring == null ? null : "top".equals(ring));
                extra.addProperty("result", result);
                return !result.startsWith("no ") && !result.startsWith("unknown");
            }
            case "fgs-deny":
                // The fallback (§6.2) where this device would allow the start: the next starts are refused.
                RelayAgentAwake.debugDenyStart = "1".equals(intent.getStringExtra("on"));
                extra.addProperty("fgsDeny", RelayAgentAwake.debugDenyStart);
                return true;
            case "account-switched": {
                // As LaunchActivity.switchToAccount's hook (one account on the test emulator): the others' holds go.
                int to = Integer.parseInt(intent.getStringExtra("to"));
                RelayAgentHooks.onAccountSelected(to);
                extra.addProperty("state", RelayAgentAwake.machine().state(account).name());
                return true;
            }
            case "features":
                extra.add("features", c.session.debugFeatures(intent.getStringExtra("add"), intent.getStringExtra("remove")));
                return true;
            case "card-put-away": {
                Boolean done = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return RelayAgentPresence.debugPutAway();
                    }
                }, Boolean.FALSE);
                return done != null && done;
            }
            case "request-done":
                return c.session.finishHandOver();
            case "request-cant":
                return c.session.declineHandOver();
            case "request-stop":
                c.session.stopAgent(false);
                return true;
            case "notifications": {
                JsonArray list = new JsonArray();
                android.app.NotificationManager nm = (android.app.NotificationManager) ApplicationLoader.applicationContext.getSystemService(android.content.Context.NOTIFICATION_SERVICE);
                for (android.service.notification.StatusBarNotification n : nm.getActiveNotifications()) {
                    JsonObject o = new JsonObject();
                    o.addProperty("id", n.getId());
                    android.app.Notification no = n.getNotification();
                    if (android.os.Build.VERSION.SDK_INT >= 26) o.addProperty("channel", no.getChannelId());
                    o.addProperty("title", String.valueOf(no.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)));
                    o.addProperty("text", String.valueOf(no.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)));
                    o.addProperty("ongoing", n.isOngoing());
                    o.addProperty("foregroundService", (no.flags & android.app.Notification.FLAG_FOREGROUND_SERVICE) != 0);
                    JsonArray actions = new JsonArray();
                    if (no.actions != null) for (android.app.Notification.Action a : no.actions) actions.add(String.valueOf(a.title));
                    o.add("actions", actions);
                    o.addProperty("category", no.category);
                    o.addProperty("visibility", no.visibility);
                    list.add(o);
                }
                extra.add("notifications", list);
                extra.addProperty("allowed", RelayAgentNotifications.allowed());
                return true;
            }
            // Offscreen O0/O1 (docs/relay/AGENT-OFFSCREEN.md §10.3).
            case "offscreen": {
                String on = intent.getStringExtra("on");
                if (on != null) c.session.setOffscreen("1".equals(on) || "true".equals(on));
                extra.addProperty("offscreen", c.session.isOffscreen());
                return true;
            }
            case "stage":
                extra.addProperty("offscreen", c.session.isOffscreen());
                extra.add("stage", RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        return RelayAgentStage.debugState();
                    }
                }, new JsonObject()));
                return true;
            case "stage-open": {
                // An agent page on the stage without a bot (the O0 measurements).
                final String url = intent.getStringExtra("url") != null ? intent.getStringExtra("url") : "about:blank";
                Boolean done = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        // Parallel tasks: the debug remote's page without a bot is the simulated run's task, so `sim what=run`
                        // takes this page (and keep-awake forces exactly it visible).
                        return RelayAgentStage.open(account, org.relaychat.agent.session.AgentSession.SIM_KEY, url) != null;
                    }
                }, Boolean.FALSE);
                return done != null && done;
            }
            case "watch":
            case "unwatch":
            case "stage-close": {
                final String task = intent.getStringExtra("task");
                if (op.equals("watch") && task != null && !task.isEmpty()) {
                    // Parallel tasks: the session's watch (one page at a time: another watched page goes back first).
                    boolean ok = c.session.watchTask(task);
                    if (!ok) out.addProperty("error", "no page of task " + task + " to watch");
                    return ok;
                }
                Boolean done = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        RelayAgentStage.Entry e = task != null && !task.isEmpty() ? RelayAgentStage.top(account, fullKey(c, task))
                                : op.equals("unwatch") && RelayAgentStage.watched(account) != null ? RelayAgentStage.watched(account)
                                : RelayAgentStage.top(account);
                        if (e == null) return false;
                        if (op.equals("watch")) return RelayAgentStage.watch(e);
                        if (op.equals("unwatch")) {
                            // The root page when only it is watched; the top of the stack otherwise.
                            while (e.placement != RelayAgentStage.Placement.WATCHED && e.opener != null) e = e.opener;
                            return RelayAgentStage.unwatch(e);
                        }
                        while (e.opener != null) e = e.opener;
                        RelayAgentStage.close(e);
                        return true;
                    }
                }, Boolean.FALSE);
                if (done == null || !done) out.addProperty("error", "no agent page to " + op);
                return done != null && done;
            }
            case "unwatch-hold": {
                // iOS review probe #3: the unwatch's end (back on the stage) waits this long after its animation, so a
                // command can be sent while the page is in transit; ms=0 (default) is the real behaviour.
                String ms = intent.getStringExtra("ms");
                RelayAgentStage.debugUnwatchHoldMs = ms == null || ms.equals("default") ? 0 : Long.parseLong(ms);
                extra.addProperty("unwatchHoldMs", RelayAgentStage.debugUnwatchHoldMs);
                return true;
            }
            case "idle-close": {
                // iOS review probe #2: a shorter idle close (s=default: 300 s).
                String s = intent.getStringExtra("s");
                long ms = s == null || s.equals("default") ? 300_000 : Math.round(Double.parseDouble(s) * 1000);
                c.session.debugIdleCloseMs(ms);
                extra.addProperty("agentIdleCloseMs", ms);
                return true;
            }
            case "renderer-kill": {
                // iOS review probe #5: the renderer of a page dies as in a crash (WebViewRenderProcess.terminate, not
                // the agent's ladder, so nothing marks it as the agent's own terminate). which=agent|top|minimized.
                final String which = intent.getStringExtra("which") != null ? intent.getStringExtra("which") : "agent";
                Boolean killed = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        WebView w = RelayBrowserHost.webView(viewer(c, which));
                        if (w == null || android.os.Build.VERSION.SDK_INT < 29
                                || !androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.GET_WEB_VIEW_RENDERER)) {
                            return false;
                        }
                        androidx.webkit.WebViewRenderProcess p = androidx.webkit.WebViewCompat.getWebViewRenderProcess(w);
                        return p != null && p.terminate();
                    }
                }, Boolean.FALSE);
                if (killed == null || !killed) out.addProperty("error", "no " + which + " page with a renderer to end");
                return killed != null && killed;
            }
            case "force-visible":
            case "person-focus": {
                final boolean on = "1".equals(intent.getStringExtra("on"));
                RelayMain.call(new Callable<Void>() {
                    @Override
                    public Void call() {
                        if (op.equals("force-visible")) {
                            RelayAgentStage.forceVisible(account, on);
                        } else {
                            RelayAgentStage.Entry e = RelayAgentStage.top(account);
                            if (e != null) RelayAgentStage.personFocus(e.viewer, on);
                        }
                        return null;
                    }
                }, null);
                return true;
            }
            case "native-tap":
            case "native-text":
            case "native-key": {
                // Native input into the agent's page as the agent sends it (the IME/focus check 1b).
                WebView w = RelayMain.call(new Callable<WebView>() {
                    @Override
                    public WebView call() {
                        return RelayBrowserHost.webView(viewer(c, "agent"));
                    }
                }, null);
                if (w == null) {
                    out.addProperty("error", "no agent page");
                    return false;
                }
                ScriptRuntime r = ScriptRuntime.of(w);
                boolean ok;
                if (op.equals("native-tap")) {
                    JsonElement vw = r.evalAsync("return window.visualViewport ? [visualViewport.offsetLeft, visualViewport.offsetTop, visualViewport.width] : [0, 0, innerWidth];", 3_000);
                    JsonElement raw = vw.isJsonObject() ? vw.getAsJsonObject().get("value") : null;
                    com.google.gson.JsonArray v = raw != null && raw.isJsonArray() ? raw.getAsJsonArray() : null;
                    double x = Double.parseDouble(intent.getStringExtra("x")), y = Double.parseDouble(intent.getStringExtra("y"));
                    ok = v != null && r.nativeTap(x, y, v.get(0).getAsDouble(), v.get(1).getAsDouble(), v.get(2).getAsDouble());
                } else if (op.equals("native-text")) {
                    ok = r.nativeText(intent.getStringExtra("text"));
                } else {
                    ok = r.nativeKey(intent.getStringExtra("key"));
                }
                extra.addProperty("isOnScreen", r.isOnScreen());
                extra.addProperty("isHeadless", r.isHeadless());
                return ok;
            }
            case "thumb": {
                // The pill's thumbnail cost (§5.2, review minor): draw() of the agent's WebView into a 90 px wide
                // bitmap on the main thread, n times; and one full-size draw (the staged screenshot).
                final int n = intent.getStringExtra("n") != null ? Integer.parseInt(intent.getStringExtra("n")) : 10;
                JsonObject o = RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        WebView w = RelayBrowserHost.webView(viewer(c, "agent"));
                        if (w == null || w.getWidth() <= 0) return null;
                        JsonObject t = new JsonObject();
                        float scale = 90f / w.getWidth();
                        int th = Math.max(1, Math.round(w.getHeight() * scale));
                        long total = 0, max = 0;
                        for (int i = 0; i < n; i++) {
                            long s0 = System.nanoTime();
                            android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(90, th, android.graphics.Bitmap.Config.ARGB_8888);
                            android.graphics.Canvas canvas = new android.graphics.Canvas(b);
                            canvas.scale(scale, scale);
                            canvas.translate(-w.getScrollX(), -w.getScrollY());
                            w.draw(canvas);
                            long us = (System.nanoTime() - s0) / 1000;
                            total += us;
                            max = Math.max(max, us);
                            b.recycle();
                        }
                        long s1 = System.nanoTime();
                        android.graphics.Bitmap full = android.graphics.Bitmap.createBitmap(w.getWidth(), w.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
                        android.graphics.Canvas fc = new android.graphics.Canvas(full);
                        fc.translate(-w.getScrollX(), -w.getScrollY());
                        w.draw(fc);
                        long fullUs = (System.nanoTime() - s1) / 1000;
                        full.recycle();
                        t.addProperty("n", n);
                        t.addProperty("thumbAvgMs", total / 1000.0 / n);
                        t.addProperty("thumbMaxMs", max / 1000.0);
                        t.addProperty("fullDrawMs", fullUs / 1000.0);
                        t.addProperty("size", w.getWidth() + "x" + w.getHeight());
                        return t;
                    }
                }, null);
                if (o == null) {
                    out.addProperty("error", "no agent page");
                    return false;
                }
                for (Map.Entry<String, JsonElement> e : o.entrySet()) extra.add(e.getKey(), e.getValue());
                return true;
            }
            case "ui":
                uiState(c, extra);
                return true;
            // Phase 3: the browsing context.
            case "context": {
                // Visits, kept pages, app, what each DM was told, the next descriptor (not counted as told).
                extra.add("browsing", c.browsing.debugState());
                extra.addProperty("telegramHistory", org.telegram.ui.web.BrowserHistory.getHistory().size());
                String forChannel = intent.getStringExtra("channel");
                if (forChannel != null && !forChannel.isEmpty()) {
                    // channel=<DM>: the relay_context a post of the person's in that DM would carry now.
                    org.relaychat.agent.context.BrowsingContext.Prepared p = c.browsing.context.peek(forChannel);
                    extra.add("descriptorFor", p != null ? p.json : new com.google.gson.JsonObject());
                }
                return true;
            }
            case "clear-history":
                RelayMain.call(new Callable<Void>() {
                    @Override
                    public Void call() {
                        c.browsing.clear();
                        return null;
                    }
                }, null);
                c.browsing.flush();
                extra.add("browsing", c.browsing.debugState());
                return true;
            case "app-used": {
                // Stands in for Phase 4's app screen (id=, name=, bot=, open=0|1).
                c.browsing.appUsed(intent.getStringExtra("id"), intent.getStringExtra("name"), intent.getStringExtra("bot"),
                        "1".equals(intent.getStringExtra("open")));
                c.browsing.flush();
                return true;
            }
            case "select": {
                // Selects the first occurrence of text= on the live page (the one on top, else the minimized one).
                final String text = intent.getStringExtra("text");
                WebView w = RelayMain.call(new Callable<WebView>() {
                    @Override
                    public WebView call() {
                        return RelayBrowserHost.webView(c.browsing.liveViewer());
                    }
                }, null);
                if (w == null || text == null) {
                    out.addProperty("error", "no live browser page (or no text)");
                    return false;
                }
                String code = "const want = " + new com.google.gson.JsonPrimitive(text) + ";\n"
                        + "const walker = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT);\n"
                        + "let n; while ((n = walker.nextNode())) { const i = n.data.indexOf(want); if (i >= 0) {\n"
                        + "  const r = document.createRange(); r.setStart(n, i); r.setEnd(n, i + want.length);\n"
                        + "  const s = window.getSelection(); s.removeAllRanges(); s.addRange(r); return String(s); } }\n"
                        + "if (window.find && window.find(want)) return String(window.getSelection());\n"
                        + "return null;";
                JsonElement value = ScriptRuntime.of(w).evalAsync(code, 5_000);
                extra.add("result", value);
                return value.isJsonObject() && value.getAsJsonObject().has("value") && !value.getAsJsonObject().get("value").isJsonNull();
            }
            case "composer": {
                // The open chat's composer, for real typing: the field's and Send's rects on screen, the text, the chat.
                JsonObject o = RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        return composerState();
                    }
                }, null);
                if (o == null) {
                    out.addProperty("error", "no chat with a composer on top");
                    return false;
                }
                for (Map.Entry<String, JsonElement> e : o.entrySet()) extra.add(e.getKey(), e.getValue());
                return true;
            }
            case "compose": {
                // Fallback for text adb cannot type: puts text= into the composer and, with send=1, taps its own Send
                // (the composer's send path, as a tap does). The suites type with `adb shell input text` where they can.
                final String text = intent.getStringExtra("text");
                final boolean send = "1".equals(intent.getStringExtra("send"));
                Boolean done = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        org.telegram.ui.ActionBar.BaseFragment f = LaunchActivity.getSafeLastFragment();
                        if (!(f instanceof org.telegram.ui.ChatActivity)) return false;
                        org.telegram.ui.Components.ChatActivityEnterView enter = ((org.telegram.ui.ChatActivity) f).getChatActivityEnterView();
                        if (enter == null) return false;
                        if (text != null) enter.setFieldText(text);
                        if (send) enter.getSendButtonInternal().performClick();
                        return true;
                    }
                }, Boolean.FALSE);
                return done != null && done;
            }
            case "eval-once":
                return answerEval(c, AgentHost.EvalAnswer.ONCE, out);
            case "eval-site":
                return answerEval(c, AgentHost.EvalAnswer.SITE, out);
            case "eval-deny":
                return answerEval(c, AgentHost.EvalAnswer.DENY, out);
            case "hold-menu": {
                // Opens the dock's touch-and-hold menu as the gesture would (which=stop); the suites use a real long press.
                final String which = intent.getStringExtra("which") != null ? intent.getStringExtra("which") : "allow";
                Boolean opened = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return c.ui.openHoldMenu(which);
                    }
                }, Boolean.FALSE);
                return opened != null && opened;
            }
            case "http-auth": {
                // Answers the HTTP sign-in dialog as its buttons do (user=, password=, or cancel=1).
                final String user = intent.getStringExtra("user");
                final String password = intent.getStringExtra("password");
                final boolean cancel = "1".equals(intent.getStringExtra("cancel"));
                Boolean answered = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        RelayHttpAuth.Prompt p = RelayHttpAuth.current();
                        if (p == null) return false;
                        if (cancel) p.cancel();
                        else p.proceed(user != null ? user : p.user.getText().toString(), password != null ? password : p.password.getText().toString());
                        return true;
                    }
                }, Boolean.FALSE);
                if (answered == null || !answered) out.addProperty("error", "no sign-in dialog is up");
                return answered != null && answered;
            }
            case "ime-show": {
                // Brings the keyboard back for the activity's focused view (a composer that takes its focus back while
                // a sheet is up): the sheet's watch must put it away again.
                Boolean shown = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        android.app.Activity activity = LaunchActivity.instance;
                        if (activity == null) return false;
                        android.view.View focus = activity.getCurrentFocus();
                        if (focus != null) org.telegram.messenger.AndroidUtilities.showKeyboard(focus);
                        androidx.core.view.WindowCompat.getInsetsController(activity.getWindow(), activity.getWindow().getDecorView())
                                .show(androidx.core.view.WindowInsetsCompat.Type.ime());
                        return true;
                    }
                }, Boolean.FALSE);
                return shown != null && shown;
            }
            case "person-request":
                // As a message from the person to a bot in its DM (RelayWrite's hook).
                c.session.personSentRequest();
                return true;
            case "allow":
                return answer(c, AgentHost.ConsentAnswer.ALLOW, out);
            case "allow-always":
                return answer(c, AgentHost.ConsentAnswer.ALWAYS, out);
            case "deny":
                return answer(c, AgentHost.ConsentAnswer.DENY, out);
            case "done":
                return c.session.finishHandOver(intent.getStringExtra("task"));
            case "stop": {
                // Parallel tasks: task= stops that task; without it, Stop all (the only task when there is one).
                String task = intent.getStringExtra("task");
                if (task != null && !task.isEmpty()) c.session.stopTask(task, "1".equals(intent.getStringExtra("forget")));
                else c.session.stopAgent(false);
                return true;
            }
            case "stop-all":
                c.session.stopAgent(false);
                return true;
            // Browser v2 (docs/relay-browser-v2.md): as if the person tapped the task's page (task= or the front one); a
            // favourite added (url=, title=) or every one cleared; the agent's language pinned (lang=ru|en, "" unpins).
            case "pause-touch":
                extra.addProperty("paused", c.session.pauseByTouch(intent.getStringExtra("task")));
                return true;
            case "favorite-add":
            case "favorite-clear": {
                final String url = op.equals("favorite-add") ? intent.getStringExtra("url") : null;
                final String title = intent.getStringExtra("title");
                RelayMain.call(new Callable<Void>() {
                    @Override
                    public Void call() {
                        RelayBrowserV2.debugFavorite(account, url, title);
                        return null;
                    }
                }, null);
                extra.addProperty("favorites", RelayBrowserV2.favorites(account).toJson());
                return true;
            }
            case "language": {
                String lang = intent.getStringExtra("lang");
                c.session.languageOverride = org.relaychat.agent.browserkit.AgentLanguage.fromCode(lang);
                extra.addProperty("language", c.session.chromeLanguage().code);
                return true;
            }
            case "task-list": {
                boolean on = !"0".equals(intent.getStringExtra("on"));
                c.session.showTaskList(on);
                return true;
            }
            case "max-pages": {
                String n = intent.getStringExtra("n");
                int max = c.session.setMaxLivePages(n == null || n.equals("default") ? 0 : Integer.parseInt(n));
                extra.addProperty("maxLivePages", max);
                return true;
            }
            case "memory-warning":
                c.session.memoryWarning("debug remote");
                return true;
            case "evictable-after": {
                String sec = intent.getStringExtra("s");
                long ms = sec == null || sec.equals("default") ? 90_000 : Math.round(Double.parseDouble(sec) * 1000);
                c.session.debugEvictableAfterMs(ms);
                extra.addProperty("evictableAfterMs", ms);
                return true;
            }
            case "forget":
                c.session.stopAgent(true);
                return true;
            case "takeover":
                // Watch first, as the pill and the rows do (the bar is on the watched page): a page brought back from
                // the cloud and still staged can be taken over too (cloud-first «Взять управление»).
                return c.session.cloudTakeOver(intent.getStringExtra("task"));
            case "cloud-return-decision":
                String choice = intent.getStringExtra("choice");
                return ("retry".equals(choice) || "here".equals(choice))
                        && c.session.decideCloudReturn(intent.getStringExtra("task"), "here".equals(choice));
            case "giveback":
                return c.session.giveBackPage(intent.getStringExtra("task"));
            case "browse": {
                final String url = intent.getStringExtra("url");
                Boolean opened = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        if (LaunchActivity.instance == null || url == null) return false;
                        org.telegram.messenger.browser.Browser.openUrl(LaunchActivity.instance, url);
                        return true;
                    }
                }, Boolean.FALSE);
                return opened != null && opened;
            }
            case "minimize":
                return c.screens.minimizeShown();
            case "maximize": {
                Boolean done = RelayMain.call(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        ArticleViewer v = c.screens.minimizedViewer();
                        BottomSheetTabs.WebTabData tab = v != null ? c.screens.tab(v) : null;
                        if (tab == null || c.screens.tabs() == null) return false;
                        c.screens.tabs().openTab(tab);
                        return true;
                    }
                }, Boolean.FALSE);
                return done != null && done;
            }
            case "close-browser": {
                AgentHost.BrowserPage top = c.screens.topPage();
                if (top == null) {
                    out.addProperty("error", "no browser");
                    return false;
                }
                c.screens.closePage((RelayBrowserHost.Page) top, false);
                return true;
            }
            case "js": {
                String code = intent.getStringExtra("code");
                final String which0 = intent.getStringExtra("which") != null ? intent.getStringExtra("which") : "top";
                // Parallel tasks: task= reads that task's page (the top of its stack).
                final String jsTask = intent.getStringExtra("task");
                final String which = jsTask != null && !jsTask.isEmpty() ? "task:" + jsTask : which0;
                WebView w = RelayMain.call(new Callable<WebView>() {
                    @Override
                    public WebView call() {
                                return RelayBrowserHost.webView(viewer(c, which));
                    }
                }, null);
                if (w == null || code == null) {
                    out.addProperty("error", "no " + which + " browser page (or no code)");
                    return false;
                }
                ScriptRuntime r = ScriptRuntime.of(w);
                // resume=1: as while a bot drives a minimized browser (§8.3), the paused page is resumed for the call.
                boolean resume = "1".equals(intent.getStringExtra("resume"));
                AgentHost.BrowserPage page = null;
                if (resume) {
                    page = RelayMain.call(new Callable<AgentHost.BrowserPage>() {
                        @Override
                        public AgentHost.BrowserPage call() {
                            ArticleViewer v = viewer(c, which);
                            return v != null ? c.screens.new Page(v) : null;
                        }
                    }, null);
                    if (page != null) c.screens.driving(page, true);
                }
                long started = android.os.SystemClock.elapsedRealtime();
                JsonElement value;
                try {
                    value = r.evalAsync(code, intent.getStringExtra("timeout") != null ? Long.parseLong(intent.getStringExtra("timeout")) : 10_000);
                } catch (org.relaychat.agent.page.PageFrozenException e) {
                    extra.addProperty("frozen", e.getMessage());
                    return false;
                } finally {
                    if (page != null) c.screens.driving(page, false);
                }
                extra.add("result", value);
                extra.addProperty("ms", android.os.SystemClock.elapsedRealtime() - started);
                return value.isJsonObject() && value.getAsJsonObject().has("ok") && value.getAsJsonObject().get("ok").getAsBoolean();
            }
            case "ws-reconnect":
                // fresh=1: forget the resume state first (a new connection instead of a resumed one).
                RelayHooks.debugReconnect(account, !"1".equals(intent.getStringExtra("fresh")));
                extra.addProperty("live", RelayHooks.debugLiveState(account));
                return true;
            case "live":
                extra.addProperty("live", RelayHooks.debugLiveState(account));
                return true;
            case "input": {
                String mode = intent.getStringExtra("mode") != null ? intent.getStringExtra("mode") : "auto";
                c.session.setInputMode(Executor.InputMode.valueOf(mode.toUpperCase()));
                extra.addProperty("mode", mode);
                return true;
            }
            case "recovery": {
                // Experiments only: grace=<ms> (default 3000), terminate=0|1 (default 1).
                String g = intent.getStringExtra("grace");
                String t = intent.getStringExtra("terminate");
                if (g != null) org.relaychat.agent.android.page.RendererRecovery.debugGraceMs = "default".equals(g) ? org.relaychat.agent.android.page.RendererRecovery.GRACE_MS : Long.parseLong(g);
                if (t != null) org.relaychat.agent.android.page.RendererRecovery.debugNoTerminate = "0".equals(t);
                extra.addProperty("graceMs", org.relaychat.agent.android.page.RendererRecovery.debugGraceMs);
                extra.addProperty("terminate", !org.relaychat.agent.android.page.RendererRecovery.debugNoTerminate);
                return true;
            }
            case "page-stopped-reload-all": {
                // Cleanup only: the tests tap Reload on the page (pageStopped.pages[].reloadRect).
                Integer n = RelayMain.call(new Callable<Integer>() {
                    @Override
                    public Integer call() {
                        return RelayPageStopped.reloadAll();
                    }
                }, 0);
                extra.addProperty("reloaded", n);
                return true;
            }
            // Parallel tasks, phase 0 (RelayAgentStageProbe): N extra staged agent pages for the cost measurements.
            case "probe-pages": {
                final int n = Integer.parseInt(intent.getStringExtra("n") != null ? intent.getStringExtra("n") : "1");
                final String urls = intent.getStringExtra("urls") != null ? intent.getStringExtra("urls") : "about:blank";
                Integer count = RelayMain.call(new Callable<Integer>() {
                    @Override
                    public Integer call() {
                        return RelayAgentStageProbe.ensure(account, urls.split(","), n);
                    }
                }, -1, 10_000);
                extra.addProperty("pages", count);
                return count != null && count == n;
            }
            case "probe-state": {
                JsonObject probe = RelayMain.call(new Callable<JsonObject>() {
                    @Override
                    public JsonObject call() {
                        return RelayAgentStageProbe.state();
                    }
                }, new JsonObject());
                for (Map.Entry<String, JsonElement> e : probe.entrySet()) extra.add(e.getKey(), e.getValue());
                return true;
            }
            case "probe-scroll": {
                final boolean on = "1".equals(intent.getStringExtra("on"));
                final long period = Long.parseLong(intent.getStringExtra("period_ms") != null ? intent.getStringExtra("period_ms") : "2000");
                final int dy = Integer.parseInt(intent.getStringExtra("dy") != null ? intent.getStringExtra("dy") : "700");
                RelayMain.call(new Callable<Void>() {
                    @Override
                    public Void call() {
                        RelayAgentStageProbe.scroll(on, period, dy);
                        return null;
                    }
                }, null);
                return true;
            }
            case "probe-force-visible": {
                final boolean on = "1".equals(intent.getStringExtra("on"));
                RelayMain.call(new Callable<Void>() {
                    @Override
                    public Void call() {
                        RelayAgentStageProbe.forceVisible(on);
                        return null;
                    }
                }, null);
                return true;
            }
            case "probe-eval": {
                int index = Integer.parseInt(intent.getStringExtra("i") != null ? intent.getStringExtra("i") : "0");
                String value = RelayAgentStageProbe.eval(index, intent.getStringExtra("code"));
                extra.addProperty("value", value);
                return value != null;
            }
            case "probe-close":
                RelayMain.call(new Callable<Void>() {
                    @Override
                    public Void call() {
                        RelayAgentStageProbe.closeAll();
                        return null;
                    }
                }, null, 10_000);
                return true;
            case "renderer": {
                JsonArray list = new JsonArray();
                for (Map.Entry<WebView, ScriptRuntime> e : ScriptRuntime.all().entrySet()) {
                    final WebView w = e.getKey();
                    JsonObject o = new JsonObject();
                    Object process = e.getValue().renderProcess();
                    o.addProperty("namespace", e.getValue().namespace.substring(0, 7));
                    o.addProperty("renderer", process != null ? Integer.toHexString(System.identityHashCode(process)) : "n/a");
                    o.addProperty("frozen", e.getValue().isFrozen());
                    o.addProperty("unresponsive", e.getValue().isUnresponsive());
                    o.addProperty("earlyPrelude", e.getValue().earlyPrelude);
                    String[] info = RelayMain.call(new Callable<String[]>() {
                        @Override
                        public String[] call() {
                            return new String[]{String.valueOf(w.getUrl()), String.valueOf(w.isAttachedToWindow()), String.valueOf(w.isShown())};
                        }
                    }, new String[]{"?", "?", "?"});
                    o.addProperty("url", info[0]);
                    o.addProperty("attached", info[1]);
                    o.addProperty("shown", info[2]);
                    list.add(o);
                }
                extra.add("webViews", list);
                extra.addProperty("pid", android.os.Process.myPid());
                return true;
            }
            case "screen-rect": {
                // The top page's WebView on screen (px, the display's logical size), for real `adb shell input tap`s.
                int[] r = RelayMain.call(new Callable<int[]>() {
                    @Override
                    public int[] call() {
                        WebView w = RelayBrowserHost.webView(c.screens.shownViewer());
                        if (w == null) return null;
                        int[] loc = new int[2];
                        w.getLocationOnScreen(loc);
                        return new int[]{loc[0], loc[1], w.getWidth(), w.getHeight()};
                    }
                }, null);
                if (r == null) return false;
                extra.addProperty("x", r[0]);
                extra.addProperty("y", r[1]);
                extra.addProperty("width", r[2]);
                extra.addProperty("height", r[3]);
                return true;
            }
            case "trust": {
                // The page on top (offscreen: the staged agent page when nothing is shown, as js which=top).
                WebView w = RelayMain.call(new Callable<WebView>() {
                    @Override
                    public WebView call() {
                        return RelayBrowserHost.webView(viewer(c, "top"));
                    }
                }, null);
                if (w == null) return false;
                ScriptRuntime r = ScriptRuntime.of(w);
                extra.add("trust", r.trust());
                extra.addProperty("earlyPrelude", r.earlyPrelude);
                return true;
            }
            default:
                out.addProperty("error", "unknown op " + op);
                return false;
        }
    }

    /** A task key from the debug remote: {@code <bot>/<task>} as given, else the bare id of a staged task's key. */
    static String fullKey(RelayAgentCoordinator c, String task) {
        if (task.contains("/")) return task;
        for (RelayAgentStage.Entry e : RelayAgentStage.entries()) {
            if (e.account == c.account && e.task.endsWith("/" + task)) return e.task;
        }
        return task;
    }

    /**
     * The browser a page op means: {@code top} (shown on top), {@code minimized} (the last one minimized),
     * {@code popup} (the top one when it is a popup), {@code opener} (the browser under the top popup that opened it).
     * Main thread.
     */
    static ArticleViewer viewer(RelayAgentCoordinator c, String which) {
        ArticleViewer top = c.screens.shownViewer();
        if (top == null && c.session.isOffscreen()) {
            // Offscreen: with nothing shown, "top" is the agent's page (staged), as the agent sees it.
            RelayAgentStage.Entry staged = RelayAgentStage.top(c.account);
            top = staged != null ? staged.viewer : null;
        }
        if (which.startsWith("task:")) {
            RelayAgentStage.Entry e = RelayAgentStage.top(c.account, fullKey(c, which.substring(5)));
            return e != null ? e.viewer : null;
        }
        switch (which) {
            case "agent": {
                // The agent's offscreen page (the top of its stack), staged or watched.
                RelayAgentStage.Entry e = RelayAgentStage.top(c.account);
                return e != null ? e.viewer : null;
            }
            case "minimized":
                return c.screens.minimizedViewer();
            case "popup":
                return RelayBrowserHost.openerViewer(top) != null ? top : null;
            case "opener":
                return RelayBrowserHost.openerViewer(top);
            default:
                return top;
        }
    }

    /** Sign-in popups (B8): whether the top browser is a popup, its opener, the browsers that may open windows now. */
    private static void popupState(final RelayAgentCoordinator c, final JsonObject extra) {
        JsonObject o = RelayMain.call(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                JsonObject p = new JsonObject();
                ArticleViewer top = c.screens.shownViewer();
                ArticleViewer opener = RelayBrowserHost.openerViewer(top);
                p.addProperty("topIsPopup", opener != null);
                p.addProperty("openerAttached", opener != null && opener.sheet != null && opener.sheet.windowView.isAttachedToWindow());
                p.addProperty("openerShown", opener != null && RelayBrowserHost.shown(opener));
                WebView ow = RelayBrowserHost.webView(opener);
                p.addProperty("openerWebViewShown", ow != null && ow.isShown());
                // Script may open windows without a gesture (true only while a command acts, D2).
                JsonArray windows = new JsonArray();
                for (ArticleViewer v : ArticleViewer.activeSheets) {
                    WebView w = RelayBrowserHost.webView(v);
                    if (w != null && w.getSettings().getJavaScriptCanOpenWindowsAutomatically()) {
                        windows.add(v == top ? "top" : v == opener ? "opener" : "other");
                    }
                }
                p.add("opensWindowsAutomatically", windows);
                ArticleViewer bar = c.ui.barViewer();
                p.addProperty("barOn", bar == null ? "none" : bar == top ? "top" : bar == opener ? "opener" : "other");
                p.addProperty("coverOn", c.ui.coverOn(top, opener));
                return p;
            }
        }, new JsonObject());
        for (Map.Entry<String, JsonElement> e : o.entrySet()) extra.add(e.getKey(), e.getValue());
    }

    private static boolean answerEval(RelayAgentCoordinator c, AgentHost.EvalAnswer a, JsonObject out) {
        boolean ok = c.session.answerEval(a);
        if (!ok) out.addProperty("error", "no code sheet is up");
        return ok;
    }

    /** The views on screen (bar, cover, sheets, menus, the sign-in dialog) with rects for real taps. */
    private static void uiState(final RelayAgentCoordinator c, final JsonObject extra) {
        JsonObject views = RelayMain.call(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                JsonObject o = new JsonObject();
                c.ui.debugViews(o);
                RelayHttpAuth.debugState(o);
                return o;
            }
        }, new JsonObject());
        for (Map.Entry<String, JsonElement> e : views.entrySet()) extra.add(e.getKey(), e.getValue());
    }

    private static boolean answer(RelayAgentCoordinator c, AgentHost.ConsentAnswer a, JsonObject out) {
        boolean ok = c.session.answerConsent(a);
        if (!ok) out.addProperty("error", "no permission prompt is up");
        return ok;
    }

    /** Main thread: the open chat's composer (rects in display px for `adb shell input tap`). */
    static JsonObject composerState() {
        org.telegram.ui.ActionBar.BaseFragment f = LaunchActivity.getSafeLastFragment();
        if (!(f instanceof org.telegram.ui.ChatActivity) && LaunchActivity.instance != null && AndroidUtilities.isTablet()
                && LaunchActivity.instance.getRightActionBarLayout() != null) {
            // The tablet layout: the chat is in the right pane.
            f = LaunchActivity.instance.getRightActionBarLayout().getLastFragment();
        }
        if (!(f instanceof org.telegram.ui.ChatActivity)) return null;
        org.telegram.ui.ChatActivity chat = (org.telegram.ui.ChatActivity) f;
        org.telegram.ui.Components.ChatActivityEnterView enter = chat.getChatActivityEnterView();
        if (enter == null || enter.getEditField() == null) return null;
        JsonObject o = new JsonObject();
        o.addProperty("dialogId", chat.getDialogId());
        o.addProperty("text", String.valueOf(enter.getEditField().getText()));
        o.addProperty("focused", enter.getEditField().isFocused());
        o.add("field", rect(enter.getEditField()));
        android.view.View send = enter.getSendButtonInternal();
        o.addProperty("sendVisible", send != null && send.isShown() && send.getAlpha() > 0.5f && send.getScaleX() > 0.5f);
        if (send != null) o.add("send", rect(send));
        return o;
    }

    static JsonObject rect(android.view.View v) {
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        JsonObject r = new JsonObject();
        r.addProperty("x", loc[0]);
        r.addProperty("y", loc[1]);
        r.addProperty("width", v.getWidth());
        r.addProperty("height", v.getHeight());
        r.addProperty("cx", loc[0] + v.getWidth() / 2);
        r.addProperty("cy", loc[1] + v.getHeight() / 2);
        return r;
    }

    /** The selected account (the receiver's default). */
    public static int selectedAccount() {
        return UserConfig.selectedAccount;
    }
}
