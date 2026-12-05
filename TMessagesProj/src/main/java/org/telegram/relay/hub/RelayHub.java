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
    private final ExecutorService lane;
    volatile String lastReason = "";
    /** The relevance engine behind the Hub's WidgetRelevance hook (relevance design P3/P4); null: the default provider. */
    private volatile org.relaychat.agent.relevance.RelevanceHubProvider relevance;

    /** Backs the Hub's visibility and order with the relevance engine; the engine gets every widget on each change. */
    public void setRelevance(org.relaychat.agent.relevance.RelevanceHubProvider provider) {
        relevance = provider;
        // judge() runs under the store's lock (and on the main thread): it answers from a cache, computed on this lane.
        if (provider != null) provider.setAsync(this::onLane, () -> notifyChanged(account));
        store.setRelevance(provider);
        onLane(this::syncRelevance);
    }

    /** The Hub list changed (lane): every widget's record to the engine (outside the store's lock). */
    private void syncRelevance() {
        org.relaychat.agent.relevance.RelevanceHubProvider r = relevance;
        if (r != null) r.sync(store.widgets());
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
            if (old != null && old != hub) old.lane.shutdownNow();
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
        if (hub != null) hub.lane.shutdownNow();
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
        return hub != null && hub.store.enabled() && hub.store.hasVisible(System.currentTimeMillis());
    }

    /**
     * The Hub can be opened: it has a visible widget, or a bot is muted (the panel's footer is the only way to Unmute,
     * so muting the only bot must not hide the way back). The launcher's Hub row and the pull use this; the hint needs
     * widgets ({@link #available}).
     */
    public static boolean reachable(int account) {
        RelayHub hub = of(account);
        return hub != null && hub.store.enabled() && (hub.store.hasVisible(System.currentTimeMillis()) || !hub.store.mutedBots().isEmpty());
    }

    /** The Hub exists on the server (the panel may still be empty). */
    public static boolean enabled(int account) {
        RelayHub hub = of(account);
        return hub != null && hub.store.enabled();
    }

    /** A widget changed since the person last opened the Hub (the hint's dot). */
    public static boolean hasUnseen(int account) {
        RelayHub hub = of(account);
        return hub != null && hub.store.rev() > hub.store.seenRev();
    }

    /** Up to three bots of visible widgets, most recently updated first (the chat list's title hint). */
    public static List<String> hintBots(int account) {
        RelayHub hub = of(account);
        return hub != null ? hub.store.hintBots(System.currentTimeMillis(), 3) : java.util.Collections.<String>emptyList();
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

    /** Opens the Hub panel over the current root screen (the launcher's Hub row, the hint's tap, the debug remote). */
    public static RelayHubPanel openPanel(BaseFragment host, String source) {
        FrameLayout container = containerFor(host);
        RelayHub hub = host != null ? of(host.getCurrentAccount()) : null;
        if (container == null || hub == null || !hub.store.enabled()) return null;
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
        RelayHubPanel p = RelayHubPanel.shown(account);
        o.add("panel", p != null ? p.debugState() : new JsonObject());
        return o;
    }

    /** Widget by id (main thread reads). */
    public HubWidget widget(String id) {
        return store.widget(id);
    }
}
