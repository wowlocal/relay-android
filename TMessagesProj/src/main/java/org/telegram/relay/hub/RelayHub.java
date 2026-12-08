package org.telegram.relay.hub;

import android.util.Log;
import android.view.View;
import android.widget.FrameLayout;

import com.google.gson.JsonObject;

import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.hub.HubStore;
import org.relaychat.agent.hub.HubWidget;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.PluginTransport;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.relay.account.RelayAccount;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.MainTabsActivity;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The Hub of one account (docs relay-nav-activity-hub.md §5; plugin 0.13.0): the core's {@link HubStore} over the
 * plugin on its own lane ({@code hub-<n>}), pulled at launch, on every connect, on foreground and when the panel opens,
 * and on {@code custom_org.relaychat.browser_hub_changed} (inline data applied at once; a post, a meta change or an
 * unknown widget pulls). Gated on the server's {@code hub} feature. The UI ({@link RelayHubPanel}, the pull, the chat
 * list's hint, the launcher's Hub row) reads the store on the main thread and hears {@link Listener}. Started and
 * stopped with the account's agent coordinator. No {@code hub_snapshot} on Android in this build.
 */
public final class RelayHub {
    private static final String TAG = "RelayHub";
    public static final String EVENT = "custom_org.relaychat.browser_hub_changed";

    /** Told on the main thread whenever the account's Hub changed (widgets, muted bots, rev, enabled). */
    public interface Listener {
        void hubChanged(int account);
    }

    private static final RelayHub[] instances = new RelayHub[UserConfig.MAX_ACCOUNT_COUNT];
    private static final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();

    public final int account;
    public final HubStore store;
    /** Live cards (docs relay-hub-live.md): the runs of their source widgets on this device. */
    public final RelayHubLive live;
    private final ExecutorService lane;
    volatile String lastReason = "";
    /** The relevance engine behind the Hub's WidgetRelevance hook (relevance design P3/P4); null: the default provider. */
    private volatile org.relaychat.agent.relevance.RelevanceHubProvider relevance;

    /** Backs the Hub's visibility and order with the relevance engine; the engine gets every widget on each change. */
    public void setRelevance(org.relaychat.agent.relevance.RelevanceHubProvider provider) {
        relevance = provider;
        // judge() runs under the store's lock (and on the main thread): it answers from a cache, computed on this lane.
        if (provider != null) provider.setAsync(this::onLane, () -> composeSoon("verdicts"));
        store.setRelevance(provider);
        onLane(this::syncRelevance);
    }

    /** The Hub list changed (lane): every widget's record and every bot's scenes to the engine (outside the store's lock). */
    private void syncRelevance() {
        org.relaychat.agent.relevance.RelevanceHubProvider r = relevance;
        if (r != null) r.sync(store.widgets());
        org.relaychat.agent.relevance.RelevanceAccount ra = relevanceAccount;
        if (ra != null) {
            java.util.Map<String, com.google.gson.JsonElement> now = store.scenes();
            for (java.util.Map.Entry<String, com.google.gson.JsonElement> en : now.entrySet()) ra.engine.setScenes(en.getKey(), en.getValue());
            for (String bot : new java.util.ArrayList<>(scenesSent)) {
                if (!now.containsKey(bot)) ra.engine.setScenes(bot, null);
            }
            scenesSent.clear();
            scenesSent.addAll(now.keySet());
        }
        composeNow("sync");
    }

    // MARK: Relevance P4: the composed Hub (relevance design §2.6)

    /** The account's relevance (engine, person); null: the static Hub (nav design). */
    private volatile org.relaychat.agent.relevance.RelevanceAccount relevanceAccount;
    private final java.util.Set<String> scenesSent = new java.util.HashSet<>();
    /** The last composition (lane-made); null without relevance. */
    private volatile org.relaychat.agent.hub.HubComposer.Plan plan;
    private volatile boolean tablet;

    public void setRelevanceAccount(org.relaychat.agent.relevance.RelevanceAccount a) {
        relevanceAccount = a;
        tablet = ApplicationLoader.applicationContext.getResources().getConfiguration().smallestScreenWidthDp >= 600;
        onLane(this::syncRelevance);
    }

    public org.relaychat.agent.relevance.RelevanceAccount relevanceAccount() {
        return relevanceAccount;
    }

    /** The last composition, or null (no relevance: the panel arranges the store's tiles itself). */
    public org.relaychat.agent.hub.HubComposer.Plan plan() {
        return plan;
    }

    /** Composes on the lane (the panel opening, a change, a person's choice), then tells the listeners. */
    public void composeSoon(final String reason) {
        onLane(() -> composeNow(reason));
    }

    /** Lane only: the engine's verdicts and scenes for every live Hub widget, into the pure composition. */
    org.relaychat.agent.hub.HubComposer.Plan composeNow(String reason) {
        org.relaychat.agent.relevance.RelevanceAccount ra = relevanceAccount;
        if (ra == null) {
            plan = null;
            return null;
        }
        try {
            long now = ra.clock.wallMs();
            java.util.List<org.relaychat.agent.hub.HubWidget> widgets = store.widgets();
            java.util.List<org.relaychat.agent.relevance.RelevanceEngine.Target> targets = new java.util.ArrayList<>();
            for (org.relaychat.agent.hub.HubWidget w : widgets) {
                if (!w.muted && !w.expired(now)) targets.add(org.relaychat.agent.relevance.RelevanceEngine.Target.hub(w.bot, w.slug, w.title, w.size));
            }
            org.relaychat.agent.hub.HubComposer.Input in = new org.relaychat.agent.hub.HubComposer.Input();
            in.widgets = widgets;
            in.nowMs = now;
            in.pins = ra.person.pins("hub");
            in.layout = store.layout();
            in.tablet = tablet;
            in.verdicts = ra.engine.evaluate(targets, "hub");
            in.scenes = ra.engine.activeScenes();
            org.relaychat.agent.hub.HubComposer.Plan p = org.relaychat.agent.hub.HubComposer.compose(in);
            // "back …" of Hidden for now: when each hidden tile really returns (SPEC §5, as iOS and the Apps tab).
            java.util.Map<String, Long> back = new java.util.HashMap<>();
            for (org.relaychat.agent.hub.HubComposer.Hidden h : p.hidden) {
                Long at = ra.engine.backAt(targets, target(h.widget).key, "hub", h.until, now);
                if (at != null) back.put(h.widget.id, at);
            }
            hiddenBack = back;
            plan = p;
            lastComposeReason = reason;
            notifyChanged(account);
            return p;
        } catch (Throwable t) {
            Log.w(TAG, "[" + account + "] compose " + reason + ": " + t);
            return plan;
        }
    }

    volatile String lastComposeReason = "";
    private volatile java.util.Map<String, Long> hiddenBack = java.util.Collections.emptyMap();

    /** When a hidden widget really comes back (the last composition), or null: no time brings it back. */
    public Long backAt(String widgetId) {
        return hiddenBack.get(widgetId);
    }

    /** Debug remote (lane): compose now. */
    public org.relaychat.agent.hub.HubComposer.Plan debugComposeNow(String reason) {
        syncRelevance();
        return plan;
    }

    /** The engine's target for a Hub widget. */
    public static org.relaychat.agent.relevance.RelevanceEngine.Target target(org.relaychat.agent.hub.HubWidget w) {
        return org.relaychat.agent.relevance.RelevanceEngine.Target.hub(w.bot, w.slug, w.title, w.size);
    }

    /** A person's choice on a Hub tile (lane): pin, unpin, snooze for ms (0: end), less, show now; then a new plan. */
    public void personChoice(final org.relaychat.agent.hub.HubWidget w, final String what, final long ms) {
        onLane(() -> {
            org.relaychat.agent.relevance.RelevanceAccount ra = relevanceAccount;
            if (ra == null || w == null) return;
            String t = org.relaychat.agent.hub.HubComposer.target(w);
            long now = ra.clock.wallMs();
            switch (what) {
                case "pin":
                    ra.person.pin("hub", t, 0);
                    break;
                case "unpin":
                    ra.person.unpin("hub", t);
                    break;
                case "snooze":
                    if (ms <= 0) ra.engine.endSnooze(target(w));
                    else ra.engine.snooze(target(w), now + ms);
                    break;
                case "snooze-tomorrow":
                    ra.engine.snooze(target(w), ra.person.tomorrowMorning(now));
                    break;
                case "less":
                    ra.person.showLess(t);
                    break;
                case "show-now":
                    ra.person.showNow(t);
                    break;
                default:
                    return;
            }
            Log.i(TAG, "[" + account + "] person " + what + " " + t);
            composeNow("person " + what);
        });
    }

    public RelayHub(final int account, String userId, PluginTransport transport, Clock clock) {
        this.account = account;
        String safe = userId.replaceAll("[^A-Za-z0-9_-]", "");
        this.store = new HubStore(transport, new FileStore.Dir(ApplicationLoader.applicationContext.getFilesDir()), safe, clock, () -> notifyChanged(account));
        this.lane = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "hub-" + account);
            t.setDaemon(true);
            return t;
        });
        this.live = new RelayHubLive(this);
        // The person's order and sizes are written off the main thread (Move to Top, Size, new widgets seen).
        this.store.layout().setWriter(Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "hub-disk-" + account);
            t.setDaemon(true);
            return t;
        }));
    }

    // MARK: Lifecycle (RelayAgentCoordinator)

    public static void start(RelayHub hub) {
        synchronized (instances) {
            RelayHub old = instances[hub.account];
            if (old != null && old != hub) {
                old.lane.shutdownNow();
                old.live.stop();
            }
            instances[hub.account] = hub;
        }
        hub.refreshSoon("launch");
        notifyChanged(hub.account);
    }

    public static void stop(int account) {
        RelayHub hub;
        synchronized (instances) {
            hub = instances[account];
            instances[account] = null;
        }
        if (hub != null) {
            hub.lane.shutdownNow();
            hub.live.stop();
        }
        AndroidUtilities.runOnUIThread(() -> RelayHubPanel.closeAll(account));
        notifyChanged(account);
    }

    public static RelayHub of(int account) {
        synchronized (instances) {
            return account >= 0 && account < instances.length ? instances[account] : null;
        }
    }

    /** {@code hub_changed} (socket thread). */
    public static void onEvent(int account, final JsonObject data) {
        final RelayHub hub = of(account);
        if (hub == null || data == null) return;
        hub.onLane(() -> {
            boolean pull = hub.store.handleEvent(data);
            if (pull) hub.refresh("event " + (data.has("kind") ? data.get("kind").getAsString() : "?"));
            hub.syncRelevance();
        });
    }

    /** Every connect and foreground: the Hub is pulled. */
    public static void onConnected(int account) {
        RelayHub hub = of(account);
        if (hub != null) hub.refreshSoon("connected");
    }

    /** Lane: a live value changed a card (relevance re-evaluates with it; the UI hears the store). */
    void liveChanged() {
        syncRelevance();
    }

    public void refreshSoon(final String reason) {
        onLane(() -> refresh(reason));
    }

    private void refresh(String reason) {
        lastReason = reason;
        try {
            store.refresh(reason);
        } catch (Throwable t) {
            Log.w(TAG, "[" + account + "] refresh " + reason + ": " + t);
        }
        syncRelevance();
    }

    public void onLane(Runnable r) {
        try {
            lane.execute(r);
        } catch (RuntimeException ignore) {
            // stopped
        }
    }

    // MARK: Listeners

    public static void addListener(Listener l) {
        listeners.addIfAbsent(l);
    }

    public static void removeListener(Listener l) {
        listeners.remove(l);
    }

    static void notifyChanged(final int account) {
        AndroidUtilities.runOnUIThread(() -> {
            for (Listener l : listeners) l.hubChanged(account);
        });
    }

    // MARK: The UI's questions

    /** The server has the hub feature and the Hub has a visible widget (the pull, the hint, the launcher's row). */
    public static boolean available(int account) {
        RelayHub hub = of(account);
        if (hub == null || !hub.store.enabled()) return false;
        org.relaychat.agent.hub.HubComposer.Plan p = hub.plan;
        if (p != null) return !p.empty(); // relevance: nothing visible right now, no pull and no hint
        return hub.store.hasVisible(System.currentTimeMillis());
    }

    /**
     * The Hub can be opened: it has a visible widget, or a bot is muted (the panel's footer is the only way to Unmute,
     * so muting the only bot must not hide the way back). The launcher's Hub row and the pull use this; the hint needs
     * widgets ({@link #available}).
     */
    public static boolean reachable(int account) {
        RelayHub hub = of(account);
        if (hub == null || !hub.store.enabled()) return false;
        if (!hub.store.mutedBots().isEmpty()) return true;
        org.relaychat.agent.hub.HubComposer.Plan p = hub.plan;
        if (p != null) return !p.empty() || !p.hidden.isEmpty(); // a deep pull shows "Nothing right now · N hidden"
        return hub.store.hasVisible(System.currentTimeMillis());
    }

    /** The Hub exists on the server (the panel may still be empty). */
    public static boolean enabled(int account) {
        RelayHub hub = of(account);
        return hub != null && hub.store.enabled();
    }

    /** A widget changed since the person last opened the Hub (the hint's dot). */
    public static boolean hasUnseen(int account) {
        RelayHub hub = of(account);
        if (hub == null) return false;
        org.relaychat.agent.hub.HubComposer.Plan p = hub.plan;
        // A changed widget (rev), or one that entered the visible set since the last open (relevance §2.6).
        return hub.store.rev() > hub.store.seenRev() || (p != null && p.smart && p.hintDot && !hub.store.layout().lastShown().isEmpty());
    }

    /** The hint's short label: the reason of a visible tile with priority 90 or more (relevance §2.6); null: none. */
    public static String hintLabel(int account) {
        RelayHub hub = of(account);
        org.relaychat.agent.hub.HubComposer.Plan p = hub != null ? hub.plan : null;
        return p != null && p.smart ? p.hintLabel : null;
    }

    /** Up to three bots of visible widgets, most recently updated first (the chat list's title hint). */
    public static List<String> hintBots(int account) {
        RelayHub hub = of(account);
        if (hub == null) return java.util.Collections.<String>emptyList();
        org.relaychat.agent.hub.HubComposer.Plan p = hub.plan;
        if (p != null) return p.hintBots;
        return hub.store.hintBots(System.currentTimeMillis(), 3);
    }

    /** A bot's TL user id (its avatar, its DM), or 0. */
    public static long botTlId(int account, String botUserId) {
        try {
            RelayAccount a = RelayAccount.get(account);
            return a != null && botUserId != null ? a.userTlId(botUserId) : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    // MARK: The panel

    /** Where the panel goes over {@code host}: the main tabs' content (pages and bar), else the screen's own view. */
    static FrameLayout containerFor(BaseFragment host) {
        if (host instanceof MainTabsActivity) return ((MainTabsActivity) host).relayContentView();
        BaseFragment last = LaunchActivity.getSafeLastFragment();
        if (host != null && host.getParentLayout() != null && last instanceof MainTabsActivity && host != last
                && !(host instanceof org.telegram.ui.ChatActivity)) {
            // A page of the main tabs (the chat list, the Apps tab): over the whole root screen.
            return ((MainTabsActivity) last).relayContentView();
        }
        View v = host != null ? host.getFragmentView() : null;
        return v instanceof FrameLayout ? (FrameLayout) v : null;
    }

    /**
     * Shows the Hub (the launcher's Hub row, the hint's tap): on the main chat list, the inline Hub revealed (the list
     * scrolls to it, owner 2026-12-07); elsewhere the panel over the current root screen. True when shown.
     */
    public static boolean show(BaseFragment host, String source) {
        // The Chats tab shown (not another tab with the chat list hidden behind it): the inline Hub; else the panel.
        org.telegram.ui.DialogsActivity chats = host instanceof org.telegram.ui.DialogsActivity ? (org.telegram.ui.DialogsActivity) host
                : host instanceof MainTabsActivity && ((MainTabsActivity) host).relayChatsSelected() ? ((MainTabsActivity) host).getDialogsActivity() : null;
        if (chats != null && chats.relayHubReveal(true)) {
            org.telegram.relay.RelayConfig.log(TAG, "inline reveal (" + source + ")");
            return true;
        }
        return openPanel(host, source) != null;
    }

    /** Opens the Hub panel over the current root screen (the debug remote; {@link #show} for the person's ways in). */
    public static RelayHubPanel openPanel(BaseFragment host, String source) {
        FrameLayout container = containerFor(host);
        RelayHub hub = host != null ? of(host.getCurrentAccount()) : null;
        if (container == null || hub == null || !hub.store.enabled()) return null;
        org.telegram.relay.agent.RelayAppsDrawer.closeIn(container, false); // the drawer and the Hub exclude each other
        RelayHubPanel panel = RelayHubPanel.attach(container, host, hub);
        panel.open(true);
        return panel;
    }

    /** The panel shown now for an account (debug remote), or null. */
    public static RelayHubPanel shownPanel(int account) {
        return RelayHubPanel.shown(account);
    }

    /** Debug state: the store's and the panel's. */
    public JsonObject debugState() {
        JsonObject o = store.debugState();
        o.addProperty("lastReason", lastReason);
        o.addProperty("available", available(account));
        o.addProperty("unseen", hasUnseen(account));
        org.relaychat.agent.hub.HubComposer.Plan plan = this.plan;
        o.addProperty("relevance", relevanceAccount != null);
        if (plan != null) o.add("plan", plan.toJson());
        o.addProperty("lastCompose", lastComposeReason);
        RelayHubPanel p = RelayHubPanel.shown(account);
        o.add("panel", p != null ? p.debugState() : new JsonObject());
        return o;
    }

    /** Widget by id (main thread reads). */
    public HubWidget widget(String id) {
        return store.widget(id);
    }
}
