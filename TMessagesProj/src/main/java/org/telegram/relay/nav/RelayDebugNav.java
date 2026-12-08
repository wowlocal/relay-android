package org.telegram.relay.nav;

import android.content.Intent;
import android.graphics.RectF;
import android.util.Log;
import android.view.View;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.hub.HubWidget;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.relay.agent.RelayAppsLauncher;
import org.telegram.relay.agent.RelayChatApps;
import org.telegram.relay.bridge.RelayMentions;
import org.telegram.relay.bridge.RelayThreads;
import org.telegram.relay.hub.RelayHub;
import org.telegram.relay.hub.RelayHubPanel;
import org.telegram.relay.hub.RelayHubPull;
import org.telegram.relay.ui.RelayPostListActivity;
import org.telegram.relay.ui.RelayThreadsActivity;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.glass.GlassTabView;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.MainTabsActivity;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The navigation's debug remote (afatDebug only; iOS {@code nav do=…}, docs relay-nav-activity-hub.md §6):
 *
 * <pre>
 * adb shell am broadcast -a org.relaychat.DEBUG_NAV -p org.relaychat.android.debug --es op &lt;op&gt; --es rid &lt;id&gt; [--es k v …]
 * </pre>
 *
 * Ops:
 * <ul>
 *   <li>{@code state}: top fragment, page, the bar's tabs (label, badge, description, rects), the Apps button (badge,
 *       selected, rect), Activity (segment, segment badges, threads / mentions totals, its rows), the launcher, the top
 *       chat's composer slot, the Hub summary (enabled, available, unseen, hint bots, widgets, panel).</li>
 *   <li>{@code tab name=chats|activity|apps|settings|profile}: selects it as its tab's tap.</li>
 *   <li>{@code segment id=threads|mentions [team=<team id>]}: selects an Activity segment (and a team).</li>
 *   <li>{@code apps-button [do=tap|long]}: its state; a tap or a touch and hold (performClick / the launcher).</li>
 *   <li>{@code launcher [do=show|dismiss|tap] [from=button|composer] [kind=widget|app|hub|all] [title=]}.</li>
 *   <li>{@code composer-apps [do=tap]}: the top chat's slot (mode none|icon|pill, rect) and its chat card.</li>
 *   <li>{@code hub-open}, {@code hub-close}, {@code hub-state}, {@code hub-refresh}, {@code hub-pull px= [release=1]},
 *       {@code hub-move id=}, {@code hub-size id= size=s|m|default}, {@code hub-remove id=}, {@code hub-mute bot=},
 *       {@code hub-unmute [bot=]}, {@code hub-menu id=} (the tile menu) and {@code hub-menu-tap kind=}, {@code hub-tap id=}
 *       (the tile's link), {@code hub-live [do=state|run|tap|reveal] [id=] [person=1] [wait=<s>]} (live cards: each one's
 *       local state, due verdicts, the run queue and history; a forced run; a card's tap; a reveal's runs).</li>
 * </ul>
 * Answers as DEBUG_AGENT: {@code files/relay-agent-<rid>.json} ({@code {ok, op, rid, error?, extra}}), logcat
 * {@code DEBUG_NAV <op> ok rid=}.
 */
public final class RelayDebugNav {
    private static final String TAG = "RelayDebug";

    private RelayDebugNav() {
    }

    public static void run(final int account, final String op, final Intent intent) {
        final String rid = intent.getStringExtra("rid") != null ? intent.getStringExtra("rid") : "0";
        new Thread(() -> {
            JsonObject out = new JsonObject();
            out.addProperty("op", op);
            out.addProperty("rid", rid);
            JsonObject extra = new JsonObject();
            boolean ok;
            try {
                ok = handle(account, op == null ? "" : op, intent, extra, out);
            } catch (Throwable e) {
                Log.e(TAG, "DEBUG_NAV " + op, e);
                out.addProperty("error", String.valueOf(e));
                ok = false;
            }
            out.addProperty("ok", ok);
            out.add("extra", extra);
            File file = new File(ApplicationLoader.applicationContext.getFilesDir(), "relay-agent-" + rid.replaceAll("[^A-Za-z0-9_-]", "") + ".json");
            try (FileOutputStream stream = new FileOutputStream(file)) {
                stream.write(out.toString().getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) {
                Log.e(TAG, "DEBUG_NAV write", e);
            }
            Log.i(TAG, "DEBUG_NAV " + op + " " + (ok ? "ok" : "failed") + " rid=" + rid);
        }, "nav-debug").start();
    }

    private interface Main<T> {
        T run() throws Exception;
    }

    private static <T> T main(Main<T> job) throws Exception {
        final AtomicReference<T> result = new AtomicReference<>();
        final AtomicReference<Exception> error = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                result.set(job.run());
            } catch (Exception e) {
                error.set(e);
            } finally {
                done.countDown();
            }
        });
        if (!done.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("main thread did not answer");
        if (error.get() != null) throw error.get();
        return result.get();
    }

    private static MainTabsActivity mainTabs() {
        if (LaunchActivity.instance == null || LaunchActivity.instance.getActionBarLayout() == null) return null;
        for (BaseFragment f : LaunchActivity.instance.getActionBarLayout().getFragmentStack()) {
            if (f instanceof MainTabsActivity) return (MainTabsActivity) f;
        }
        return null;
    }

    private static RelayActivityTab activityTab(MainTabsActivity tabs) {
        RelayActivityTab t = RelayActivityTab.visible();
        return t;
    }

    static JsonObject rect(View v) {
        JsonObject r = new JsonObject();
        if (v == null || !v.isAttachedToWindow() || v.getVisibility() != View.VISIBLE) return r;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        r.addProperty("x", loc[0]);
        r.addProperty("y", loc[1]);
        r.addProperty("w", v.getWidth());
        r.addProperty("h", v.getHeight());
        r.addProperty("cx", loc[0] + v.getWidth() / 2);
        r.addProperty("cy", loc[1] + v.getHeight() / 2);
        return r;
    }

    private static boolean handle(final int account, String op, final Intent intent, final JsonObject extra, JsonObject out) throws Exception {
        final String arg1 = intent.getStringExtra("name");
        switch (op) {
            case "state":
                merge(extra, main(() -> state(account)));
                return true;
            case "tab": {
                boolean ok = main(() -> {
                    MainTabsActivity tabs = mainTabs();
                    if (tabs == null) return false;
                    if (LaunchActivity.getSafeLastFragment() != tabs) tabs.getParentLayout().closeLastFragment(false);
                    return tabs.relaySelectTab(arg1);
                });
                if (!ok) out.addProperty("error", "no main tabs or unknown tab " + arg1);
                Thread.sleep(400);
                merge(extra, main(() -> state(account)));
                return ok;
            }
            case "segment": {
                final String id = intent.getStringExtra("id");
                final String team = intent.getStringExtra("team");
                boolean ok = main(() -> {
                    RelayActivityTab t = RelayActivityTab.visible();
                    if (t == null) return false;
                    if (id != null) t.select(id);
                    if (team != null && t.page(RelayActivityTab.THREADS) instanceof RelayThreadsActivity) {
                        ((RelayThreadsActivity) t.page(RelayActivityTab.THREADS)).debugSelectTeam(team);
                    }
                    return true;
                });
                if (!ok) out.addProperty("error", "the Activity page is not shown");
                Thread.sleep(300);
                merge(extra, main(() -> state(account)));
                return ok;
            }
            case "apps-button": {
                final String what = intent.getStringExtra("do");
                boolean ok = main(() -> {
                    MainTabsActivity tabs = mainTabs();
                    RelayAppsButton b = tabs != null ? tabs.relayAppsButton() : null;
                    if (b == null) return false;
                    if ("tap".equals(what)) b.performClick();
                    else if ("long".equals(what)) b.performLongClick();
                    return true;
                });
                if (!ok) out.addProperty("error", "no Apps button");
                Thread.sleep(what != null ? 500 : 0);
                merge(extra, main(() -> state(account)));
                return ok;
            }
            case "launcher": {
                final String what = intent.getStringExtra("do");
                final String from = intent.getStringExtra("from");
                final String kind = intent.getStringExtra("kind");
                final String title = intent.getStringExtra("title");
                boolean ok = main(() -> {
                    if ("dismiss".equals(what)) {
                        RelayAppsLauncher.dismiss();
                        return true;
                    }
                    if ("show".equals(what)) {
                        BaseFragment top = LaunchActivity.getSafeLastFragment();
                        if ("composer".equals(from) && top instanceof ChatActivity) {
                            View slot = ((ChatActivity) top).getChatActivityEnterView() != null ? ((ChatActivity) top).getChatActivityEnterView().relayAppsSlotView() : null;
                            return slot != null && RelayAppsLauncher.show(top, slot, RelayAppsLauncher.FROM_COMPOSER);
                        }
                        MainTabsActivity tabs = mainTabs();
                        return tabs != null && tabs.relayAppsButton() != null && RelayAppsLauncher.show(tabs, tabs.relayAppsButton(), RelayAppsLauncher.FROM_BUTTON);
                    }
                    if ("tap".equals(what)) return RelayAppsLauncher.debugTap(kind, title);
                    return true;
                });
                if (!ok) out.addProperty("error", "launcher " + what + " failed");
                Thread.sleep(what != null ? 500 : 0);
                extra.add("launcher", main(RelayAppsLauncher::debugState));
                return ok;
            }
            case "composer-apps": {
                final String what = intent.getStringExtra("do");
                boolean ok = main(() -> {
                    BaseFragment top = LaunchActivity.getSafeLastFragment();
                    if (!(top instanceof ChatActivity)) return false;
                    if ("tap".equals(what)) {
                        View slot = ((ChatActivity) top).getChatActivityEnterView().relayAppsSlotView();
                        if (slot == null) return false;
                        slot.performClick();
                    }
                    return true;
                });
                if (!ok) out.addProperty("error", "no chat on top, or no Apps slot");
                Thread.sleep(what != null ? 600 : 0);
                extra.add("composer", main(() -> {
                    BaseFragment top = LaunchActivity.getSafeLastFragment();
                    return RelayChatApps.debugState(top instanceof ChatActivity ? (ChatActivity) top : null);
                }));
                extra.add("launcher", main(RelayAppsLauncher::debugState));
                return ok;
            }
            default:
                if (op.startsWith("drawer")) return drawer(op, intent, extra, out);
                if (op.startsWith("hub")) return hub(account, op, intent, extra, out);
                out.addProperty("error", "unknown op " + op);
                return false;
        }
    }

    /**
     * The Apps drawer (docs relay-apps-drawer.md): drawer-open (as the Apps button's tap on a phone), drawer-close,
     * drawer-state, drawer-detent value=half|full|closed, drawer-search q=, drawer-tap id= (browser, app:<id>,
     * widget:<app>/<widget>), drawer-widget-js id=widget:<app>/<widget> code= [timeout=ms] (an async function body run in
     * the drawer's own live page of that widget; {@code value} is what it returns, iOS parity). The answer carries
     * {@code drawer}: the drawer's state ({@code open: false} without one).
     */
    private static boolean drawer(String op, final Intent intent, JsonObject extra, JsonObject out) throws Exception {
        final String value = intent.getStringExtra("value");
        final String q = intent.getStringExtra("q");
        final String id = intent.getStringExtra("id");
        if ("drawer-widget-js".equals(op)) {
            final String code = intent.getStringExtra("code");
            if (id == null || code == null) {
                out.addProperty("error", "id=widget:<app>/<widget> and code= are required");
                return false;
            }
            android.webkit.WebView w = main(() -> {
                org.telegram.relay.agent.RelayAppsDrawer d = org.telegram.relay.agent.RelayAppsDrawer.current();
                return d != null ? d.liveWebView(id) : null;
            });
            if (w == null) {
                out.addProperty("error", "no live drawer page for " + id);
                return false;
            }
            long timeout = intent.getStringExtra("timeout") != null ? Long.parseLong(intent.getStringExtra("timeout")) : 10_000;
            com.google.gson.JsonElement r = org.relaychat.agent.android.page.ScriptRuntime.of(w).evalAsync(code, timeout);
            extra.add("result", r);
            boolean ok = r.isJsonObject() && r.getAsJsonObject().has("ok") && r.getAsJsonObject().get("ok").getAsBoolean();
            if (ok && r.getAsJsonObject().has("value")) extra.add("value", r.getAsJsonObject().get("value"));
            if (!ok) out.addProperty("error", r.toString());
            return ok;
        }
        boolean ok = main(() -> {
            MainTabsActivity tabs = mainTabs();
            org.telegram.relay.agent.RelayAppsDrawer d = org.telegram.relay.agent.RelayAppsDrawer.current();
            switch (op) {
                case "drawer-open":
                    if (tabs == null || tabs.relayContentView() == null) return false;
                    return org.telegram.relay.agent.RelayAppsDrawer.open(tabs, tabs.relayContentView()) != null;
                case "drawer-close":
                    if (d != null) d.close(true);
                    return d != null;
                case "drawer-detent":
                    return d != null && value != null && d.debugDetent(value);
                case "drawer-search":
                    return d != null && d.debugSearch(q);
                case "drawer-tap":
                    return d != null && id != null && d.debugTap(id);
                case "drawer-state":
                    return true;
                default:
                    return false;
            }
        });
        if (!ok) out.addProperty("error", op + " failed (no drawer, or unknown op)");
        if (!"drawer-state".equals(op)) Thread.sleep("drawer-open".equals(op) ? 900 : 600);
        extra.add("drawer", main(() -> {
            org.telegram.relay.agent.RelayAppsDrawer d = org.telegram.relay.agent.RelayAppsDrawer.current();
            if (d != null) return d.debugState();
            JsonObject o = new JsonObject();
            o.addProperty("open", false);
            return o;
        }));
        return ok;
    }

    private static boolean hub(final int account, String op, final Intent intent, JsonObject extra, JsonObject out) throws Exception {
        final RelayHub hub = RelayHub.of(account);
        if (hub == null) {
            out.addProperty("error", "no Hub for account " + account);
            return false;
        }
        final String id = intent.getStringExtra("id");
        boolean ok = true;
        switch (op) {
            case "hub-state":
                break;
            case "hub-refresh":
                hub.store.refresh("debug");
                break;
            case "hub-open":
                ok = main(() -> {
                    BaseFragment top = LaunchActivity.getSafeLastFragment();
                    return RelayHub.openPanel(top, "debug") != null;
                });
                Thread.sleep(500);
                break;
            case "hub-close":
                ok = main(() -> {
                    RelayHubPanel p = RelayHub.shownPanel(account);
                    if (p != null) p.close(true);
                    return p != null;
                });
                Thread.sleep(400);
                break;
            case "hub-pull": {
                final float px = Float.parseFloat(intent.getStringExtra("px") != null ? intent.getStringExtra("px") : "0");
                final boolean release = "1".equals(intent.getStringExtra("release"));
                ok = main(() -> {
                    MainTabsActivity tabs = mainTabs();
                    DialogsActivity d = tabs != null ? tabs.getDialogsActivity() : null;
                    if (d == null) return false;
                    RelayHubPull pull = d.relayHubPull();
                    boolean took = pull.pull(d, d.getFragmentView(), px * AndroidUtilities.density);
                    if (release) pull.release();
                    return took;
                });
                Thread.sleep(release ? 500 : 50);
                break;
            }
            case "hub-move":
            case "hub-size":
            case "hub-menu":
            case "hub-tap": {
                final String size = intent.getStringExtra("size");
                ok = main(() -> {
                    RelayHubPanel p = RelayHub.shownPanel(account);
                    if ("hub-move".equals(op)) {
                        if (p != null) p.moveToTopAsMenu(id);
                        else hub.store.layout().moveToTop(id);
                        return true;
                    }
                    if ("hub-size".equals(op)) {
                        String s = "default".equals(size) ? null : size;
                        if (p != null) p.setSize(id, s);
                        else hub.store.layout().setSize(id, s);
                        return true;
                    }
                    if (p == null) return false;
                    return "hub-menu".equals(op) ? p.debugShowMenu(id) : p.debugTap(id);
                });
                Thread.sleep(400);
                break;
            }
            case "hub-menu-tap": {
                final String kind = intent.getStringExtra("kind");
                ok = main(() -> {
                    RelayHubPanel p = RelayHub.shownPanel(account);
                    return p != null && p.debugMenuTapPublic(kind);
                });
                Thread.sleep(600);
                break;
            }
            case "hub-remove":
                ok = hub.store.remove(id);
                break;
            case "hub-compose": {
                // Relevance P4: compose now on the Hub's lane (the engine's clock: DEBUG_APPS relevance do=set-now).
                final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                hub.onLane(() -> {
                    hub.debugComposeNow("debug");
                    done.countDown();
                });
                ok = done.await(15, java.util.concurrent.TimeUnit.SECONDS) && hub.relevanceAccount() != null;
                if (hub.relevanceAccount() == null) out.addProperty("error", "no relevance for this account");
                if ("1".equals(intent.getStringExtra("reopen"))) {
                    main(() -> {
                        RelayHubPanel p = RelayHub.shownPanel(account);
                        if (p != null) p.debugAdopt();
                        return true;
                    });
                }
                break;
            }
            case "hub-smart": {
                final boolean on = !"0".equals(intent.getStringExtra("on"));
                hub.store.layout().setSmart(on);
                final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                hub.onLane(() -> {
                    hub.debugComposeNow("smart");
                    done.countDown();
                });
                ok = done.await(15, java.util.concurrent.TimeUnit.SECONDS);
                main(() -> {
                    RelayHubPanel p = RelayHub.shownPanel(account);
                    if (p != null) p.debugAdopt();
                    return true;
                });
                break;
            }
            case "hub-scene-state": {
                JsonObject sc = new JsonObject();
                for (java.util.Map.Entry<String, com.google.gson.JsonElement> en : hub.store.scenes().entrySet()) sc.add(en.getKey(), en.getValue());
                extra.add("scenes", sc);
                final JsonObject active = new JsonObject();
                final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                hub.onLane(() -> {
                    org.relaychat.agent.relevance.RelevanceAccount ra = hub.relevanceAccount();
                    if (ra != null) {
                        for (java.util.Map.Entry<String, org.relaychat.agent.relevance.RelevanceCompose.ActiveScene> en : ra.engine.activeScenes().entrySet()) {
                            JsonObject j = new JsonObject();
                            j.addProperty("id", en.getValue().id);
                            j.addProperty("name", en.getValue().name);
                            j.addProperty("priority", en.getValue().priority);
                            if (en.getValue().until != null) j.addProperty("until", en.getValue().until);
                            JsonArray slots = new JsonArray();
                            if (en.getValue().slots != null) {
                                for (org.relaychat.agent.relevance.RelevanceSpec.Scenes.Slot sl : en.getValue().slots) slots.add(sl.widget + (sl.size != null ? ":" + sl.size : ""));
                            }
                            j.add("slots", slots);
                            active.add(en.getKey(), j);
                        }
                    }
                    done.countDown();
                });
                ok = done.await(15, java.util.concurrent.TimeUnit.SECONDS);
                extra.add("active", active);
                break;
            }
            case "hub-person": {
                // The tile menu's person choices without the menu: do=pin|unpin|snooze|snooze-tomorrow|less|show-now [ms=]
                final String what = intent.getStringExtra("do");
                final long ms = intent.getStringExtra("ms") != null ? Long.parseLong(intent.getStringExtra("ms")) : 3_600_000L;
                org.relaychat.agent.hub.HubWidget w = hub.store.widget(id);
                ok = w != null && what != null;
                if (ok) {
                    final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                    main(() -> {
                        RelayHubPanel p = RelayHub.shownPanel(account);
                        if (p != null) p.personAction(w, what, ms);
                        else hub.personChoice(w, what, ms);
                        return true;
                    });
                    hub.onLane(done::countDown); // after the choice and its compose
                    done.await(15, java.util.concurrent.TimeUnit.SECONDS);
                } else {
                    out.addProperty("error", "hub-person id=<widget id> do=pin|unpin|snooze|snooze-tomorrow|less|show-now");
                }
                break;
            }
            case "hub-mute":
                ok = hub.store.mute(intent.getStringExtra("bot"), true);
                break;
            case "hub-unmute": {
                String bot = intent.getStringExtra("bot");
                if (bot != null) {
                    ok = hub.store.mute(bot, false);
                } else {
                    for (String b : hub.store.mutedBots()) ok &= hub.store.mute(b, false);
                }
                hub.store.refresh("debug unmute");
                break;
            }
            case "hub-inline-state":
                break;
            case "hub-live": {
                // Live cards (relay-hub-live.md): do=state (default) | run id= [person=1] [wait=<s>] | tap id= | reveal.
                String what = intent.getStringExtra("do") != null ? intent.getStringExtra("do") : "state";
                switch (what) {
                    case "state":
                        break;
                    case "run":
                        if (id == null || hub.store.liveState(id) == null) {
                            out.addProperty("error", "hub-live do=run id=<a live card's id>");
                            ok = false;
                            break;
                        }
                        hub.live.debugRun(id, "1".equals(intent.getStringExtra("person")));
                        break;
                    case "tap":
                        ok = main(() -> {
                            MainTabsActivity tabs = mainTabs();
                            DialogsActivity d = tabs != null ? tabs.getDialogsActivity() : null;
                            org.telegram.relay.hub.RelayHubInline in = d != null ? d.relayHubInline() : null;
                            RelayHubPanel p = RelayHub.shownPanel(account);
                            if (p != null && p.debugTap(id)) return true;
                            return in != null && in.debugTap(id);
                        });
                        break;
                    case "reveal":
                        main(() -> {
                            hub.live.revealed("debug");
                            return true;
                        });
                        break;
                    default:
                        out.addProperty("error", "hub-live do=state|run|tap|reveal");
                        ok = false;
                }
                // wait=<s>: until no run is queued or running (a reveal's runs start after it settles).
                long waitMs = intent.getStringExtra("wait") != null ? Long.parseLong(intent.getStringExtra("wait")) * 1000L : 0;
                if (waitMs > 0) {
                    Thread.sleep(org.telegram.relay.hub.RelayHubLive.REVEAL_SETTLE_MS + 300);
                    long end = System.currentTimeMillis() + waitMs;
                    while (hub.live.busy() && System.currentTimeMillis() < end) Thread.sleep(200);
                    Thread.sleep(300); // the outcome's lane work
                }
                extra.add("live", hub.live.debugState());
                break;
            }
            case "hub-inline-open":
            case "hub-inline-close": {
                final boolean open = "hub-inline-open".equals(op);
                ok = main(() -> {
                    MainTabsActivity tabs = mainTabs();
                    DialogsActivity d = tabs != null ? tabs.getDialogsActivity() : null;
                    return d != null && d.relayHubReveal(open);
                });
                Thread.sleep(700);
                break;
            }
            case "hub-inline-menu": {
                // A card's long press (id=): its menu
                ok = main(() -> {
                    MainTabsActivity tabs = mainTabs();
                    DialogsActivity d = tabs != null ? tabs.getDialogsActivity() : null;
                    org.telegram.relay.hub.RelayHubInline in = d != null ? d.relayHubInline() : null;
                    return in != null && in.debugLongPress(id);
                });
                Thread.sleep(500);
                break;
            }
            default:
                out.addProperty("error", "unknown op " + op);
                return false;
        }
        Thread.sleep(150);
        extra.add("hub", main(hub::debugState));
        extra.add("inline", main(() -> {
            MainTabsActivity tabs = mainTabs();
            DialogsActivity d = tabs != null ? tabs.getDialogsActivity() : null;
            org.telegram.relay.hub.RelayHubInline in = d != null ? d.relayHubInline() : null;
            JsonObject o = in != null ? in.debugState() : new JsonObject();
            o.addProperty("installed", in != null);
            if (d != null) o.add("mode", d.relayHubModeForDebug());
            return o;
        }));
        extra.add("hint", main(() -> hintState()));
        return ok;
    }

    private static JsonObject hintState() {
        JsonObject o = new JsonObject();
        MainTabsActivity tabs = mainTabs();
        DialogsActivity d = tabs != null ? tabs.getDialogsActivity() : null;
        org.telegram.relay.hub.RelayHubHint h = d != null ? d.relayHubHint() : null;
        o.addProperty("installed", h != null);
        if (h != null) {
            o.addProperty("visible", h.getVisibility() == View.VISIBLE);
            o.addProperty("unseen", h.unseen());
            if (h.label() != null) o.addProperty("label", h.label());
            // The label is drawn as the action bar's subtitle (under the title): what it shows and where.
            org.telegram.ui.ActionBar.SimpleTextView sub = d.getActionBar() != null ? d.getActionBar().getSubtitleTextView() : null;
            if (sub != null && sub.getVisibility() == View.VISIBLE && sub.getText() != null) {
                o.addProperty("subtitle", sub.getText().toString());
                o.add("subtitleRect", rect(sub));
                View title = d.getActionBar().getTitleTextView();
                if (title != null) o.add("titleRect", rect(title));
            }
            JsonArray bots = new JsonArray();
            for (String b : h.shownBots()) bots.add(b);
            o.add("bots", bots);
            o.add("rect", rect(h));
        }
        return o;
    }

    private static void merge(JsonObject into, JsonObject from) {
        if (from == null) return;
        for (java.util.Map.Entry<String, com.google.gson.JsonElement> e : from.entrySet()) into.add(e.getKey(), e.getValue());
    }

    private static JsonObject state(int account) {
        JsonObject o = new JsonObject();
        BaseFragment top = LaunchActivity.getSafeLastFragment();
        o.addProperty("top", top != null ? top.getClass().getSimpleName() : "-");
        MainTabsActivity tabs = mainTabs();
        if (tabs != null) {
            o.addProperty("page", tabs.relayPageName());
            JsonArray bar = new JsonArray();
            if (tabs.tabs != null) {
                for (GlassTabView t : tabs.tabs) {
                    if (t == null || t.getParent() == null || t.getVisibility() != View.VISIBLE) continue;
                    JsonObject j = new JsonObject();
                    j.addProperty("label", t.relayLabel());
                    j.addProperty("description", String.valueOf(t.getContentDescription()));
                    j.addProperty("selected", t.isTabSelected());
                    j.add("rect", rect(t));
                    bar.add(j);
                }
            }
            o.add("bar", bar);
            RelayAppsButton b = tabs.relayAppsButton();
            JsonObject button = new JsonObject();
            if (b != null) {
                button.addProperty("badge", b.badge() != null ? b.badge() : "");
                button.addProperty("selected", b.isTabSelected());
                button.addProperty("description", String.valueOf(b.getContentDescription()));
                button.add("rect", rect(b));
                if (tabs.tabs != null && tabs.tabs.length > 0 && tabs.tabs[0].getParent() instanceof View) {
                    button.add("barRect", rect((View) tabs.tabs[0].getParent()));
                }
                button.addProperty("tapOpensDrawer", org.telegram.relay.agent.RelayAppsDrawer.usesDrawer(b.getContext()));
            }
            o.add("appsButton", button);
        }
        JsonObject activity = new JsonObject();
        activity.addProperty("tabBadge", RelayActivityTab.shownTabBadge(account));
        RelayThreads.Totals totals = RelayThreads.totals(account);
        activity.addProperty("unreadThreads", totals.unreadThreads);
        activity.addProperty("threadMentions", totals.unreadMentions);
        activity.addProperty("mentions", RelayMentions.total(account));
        activity.addProperty("mentionsKnown", RelayMentions.known(account));
        RelayActivityTab t = RelayActivityTab.visible();
        activity.addProperty("shown", t != null);
        if (t != null) {
            activity.addProperty("segment", t.selectedSegment());
            JsonArray segs = new JsonArray();
            RelayActivitySegments strip = t.visibleStrip();
            for (RelayActivitySegments.Segment s : t.segments()) {
                JsonObject j = new JsonObject();
                j.addProperty("id", s.id);
                j.addProperty("title", s.title);
                j.addProperty("badge", s.badge != null ? s.badge : "");
                if (strip != null) {
                    RectF r = strip.segmentRect(s.id);
                    int[] loc = new int[2];
                    strip.getLocationOnScreen(loc);
                    JsonObject rr = new JsonObject();
                    rr.addProperty("cx", Math.round(loc[0] + r.centerX()));
                    rr.addProperty("cy", Math.round(loc[1] + r.centerY()));
                    j.add("rect", rr);
                }
                segs.add(j);
            }
            activity.add("segments", segs);
            StringBuilder rows = new StringBuilder();
            BaseFragment page = t.selectedPage();
            if (page instanceof RelayThreadsActivity) {
                ((RelayThreadsActivity) page).debugState(rows);
                activity.add("teamButton", rect(((RelayThreadsActivity) page).debugTeamItem()));
            } else if (page instanceof RelayPostListActivity) {
                ((RelayPostListActivity) page).debugState(rows);
            }
            JsonObject r = new JsonObject();
            for (String line : rows.toString().split("\n")) {
                String[] parts = line.split("\t", 2);
                if (parts.length == 2) r.addProperty(parts[0], parts[1]);
            }
            activity.add("page", r);
        }
        o.add("activity", activity);
        o.add("launcher", RelayAppsLauncher.debugState());
        o.add("composer", RelayChatApps.debugState(top instanceof ChatActivity ? (ChatActivity) top : null));
        RelayHub hub = RelayHub.of(account);
        JsonObject h = new JsonObject();
        if (hub != null) {
            h.addProperty("enabled", hub.store.enabled());
            h.addProperty("available", RelayHub.available(account));
            h.addProperty("unseen", RelayHub.hasUnseen(account));
            h.addProperty("rev", hub.store.rev());
            h.addProperty("seenRev", hub.store.seenRev());
            JsonArray ids = new JsonArray();
            for (HubWidget w : hub.store.widgets()) ids.add(w.id);
            h.add("widgets", ids);
            RelayHubPanel p = RelayHub.shownPanel(account);
            h.addProperty("panel", p != null ? (p.isOpen() ? "open" : "pulling") : "closed");
        }
        o.add("hub", h);
        o.add("hint", hintState());
        org.telegram.relay.agent.RelayAppsDrawer d = org.telegram.relay.agent.RelayAppsDrawer.current();
        JsonObject dr = new JsonObject();
        dr.addProperty("open", d != null);
        if (d != null) dr.addProperty("detent", d.debugState().get("detent").getAsString());
        o.add("drawer", dr);
        return o;
    }
}
