package org.telegram.relay.agent;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import org.relaychat.agent.android.page.ScriptRuntime;
import org.relaychat.agent.page.Foreground;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.session.AgentSession;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.store.KeyValueStore;
import org.relaychat.agent.wire.AgentCommand;
import org.relaychat.agent.wire.PluginTransport;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.mattermost.MattermostClient;
import org.telegram.relay.mattermost.ws.WebSocketEvent;

import java.nio.charset.StandardCharsets;

/**
 * Relay Agent Browser for one account (docs/relay/AGENT-BROWSER.md §3): the Telegram-free session wired to Relay —
 * the plugin through the account's {@link MattermostClient} (on the session's own lanes, never the bridge's executor),
 * the WebSocket's {@code custom_org.relaychat.browser_*} events from RelayLive's early branch (on the socket thread,
 * before the bridge, as calls do), its connects as iOS's hello, the account's kv for phases and permissions, the
 * app-wide prefs for the device id, and {@link RelayBrowserHost} / {@link RelayAgentUi} as screens and views.
 * Started and stopped with the account's live path ({@code RelayLive.start/stop}).
 */
public final class RelayAgentCoordinator {
    static final String TAG = "RelayAgent";
    static final String PLUGIN = "org.relaychat.browser";
    private static final RelayAgentCoordinator[] instances = new RelayAgentCoordinator[UserConfig.MAX_ACCOUNT_COUNT];
    private static boolean runtimeConfigured;

    final int account;
    final RelayAccount relayAccount;
    final AgentSession session;
    final RelayBrowserHost screens;
    final RelayAgentUi ui;
    /** What the person looked at (browsing context, B3). */
    final RelayBrowsing browsing;
    /** The account's bot apps (B4). */
    final RelayApps apps;
    /** relay.agent (B6): app calls, the tell outbox, presence. */
    final RelayAppAgent agent;
    /** Foreground and the selected account (§8.1, §8.9). */
    final AgentHost.AppState appState;
    /** The Hub (nav §5): small bot widgets over the chat list. */
    final org.telegram.relay.hub.RelayHub hub;
    /** The cloud browser hand-off (docs/relay/AGENT-CLOUD.md). */
    final RelayCloudHandoff cloud;
    static final String APP_CHANGED_EVENT = "custom_org.relaychat.browser_app_changed";
    static final String RELEVANCE_CHANGED_EVENT = "custom_org.relaychat.browser_relevance_changed";

    private RelayAgentCoordinator(final RelayAccount relayAccount) {
        this.account = relayAccount.account;
        this.relayAccount = relayAccount;
        this.screens = new RelayBrowserHost(account);
        this.ui = new RelayAgentUi(account);
        configureRuntime();
        final MattermostClient client = relayAccount.client;
        PluginTransport transport = new PluginTransport() {
            @Override
            public Response request(String method, String path, byte[] body, int timeoutMs) {
                try {
                    MattermostClient.PluginResponse r = client.pluginRaw(method, PLUGIN, path, body, timeoutMs);
                    return new Response(r.statusCode, r.body.getBytes(StandardCharsets.UTF_8));
                } catch (Throwable t) {
                    Log.w(TAG, method + " " + path + ": " + t.getMessage());
                    return null;
                }
            }
        };
        KeyValueStore accountKv = new KeyValueStore() {
            @Override
            public String get(String key) {
                return relayAccount.db().kv(key);
            }

            @Override
            public void put(String key, String value) {
                relayAccount.db().putKv(key, value);
            }

            @Override
            public void remove(String key) {
                relayAccount.db().deleteKv(key);
            }
        };
        final SharedPreferences prefs = ApplicationLoader.applicationContext.getSharedPreferences("relay_global", Context.MODE_PRIVATE);
        KeyValueStore appKv = new KeyValueStore() {
            @Override
            public String get(String key) {
                return prefs.getString(key, null);
            }

            @Override
            public void put(String key, String value) {
                prefs.edit().putString(key, value).apply();
            }

            @Override
            public void remove(String key) {
                prefs.edit().remove(key).apply();
            }
        };
        AgentHost.AppState app = new AgentHost.AppState() {
            @Override
            public boolean isForeground() {
                return !ApplicationLoader.mainInterfacePaused;
            }

            @Override
            public boolean isSelectedAccount() {
                return UserConfig.selectedAccount == account;
            }
        };
        Clock clock = new Clock() {
            @Override
            public long elapsedMs() {
                return android.os.SystemClock.elapsedRealtime();
            }

            @Override
            public long wallMs() {
                return System.currentTimeMillis();
            }

            @Override
            public void sleep(long ms) throws InterruptedException {
                if (ms > 0) Thread.sleep(ms);
            }
        };
        this.appState = app;
        this.session = new AgentSession(transport, screens, ui, app, accountKv, appKv, clock, null, new AgentSession.Log() {
            @Override
            public void log(String message) {
                Log.i(TAG, "[" + account + "] " + message);
            }
        }, String.valueOf(account));
        // Browser v2 (D1): the agent's words follow the conversation; the system's languages and the remembered one.
        RelayBrowserV2.wireLanguage(this.session);
        // Offscreen O3: the process's keep-awake (docs/relay/AGENT-OFFSCREEN.md §6), before the session starts.
        this.session.setKeepAwake(RelayAgentAwake.machine(), account);
        this.browsing = new RelayBrowsing(this, relayAccount.session.userId, session.deviceId(), clock);
        this.screens.browsing = browsing;
        this.agent = new RelayAppAgent(account, RelayApps.safe(relayAccount.session.userId), transport, clock, app, session.deviceId());
        this.agent.tasks.setHost(new RelayAppTasksHost(this));
        this.apps = new RelayApps(this, relayAccount.session.userId, transport, clock);
        this.session.setApps(apps);
        this.session.setControl(new RelayAgentControlHost(account)); // agent control (docs/relay-agent-control.md)
        this.session.setPhone(RelayPhoneHost.instance()); // phone control (docs/relay/AGENT-PHONE.md): the accessibility driver
        this.hub = new org.telegram.relay.hub.RelayHub(account, relayAccount.session.userId, transport, clock); // nav §5
        this.hub.setRelevance(apps.relevance.hubProvider); // relevance: the Hub's WidgetRelevance (design P3/P4)
        this.hub.setRelevanceAccount(apps.relevance); // relevance P4: the composed Hub (pins, slots, scenes)
        this.hub.live.setRunner(apps.hubLiveRunner()); // live Hub cards: their widgets' runs (relay-hub-live.md)
        this.cloud = new RelayCloudHandoff(this, transport, accountKv); // cloud hand-off: routes, sync, commit, Bring back
    }

    /** Once per process: the page runtime's assets, the foreground signal and the window lookup. */
    static synchronized void configureRuntime() {
        if (runtimeConfigured) {
            return;
        }
        runtimeConfigured = true;
        ScriptRuntime.configure(ApplicationLoader.applicationContext, new Foreground() {
            @Override
            public boolean isForeground() {
                // §7: with a run working under its service (forceVisible), the page runs at full rate in the
                // background, so background time counts too; otherwise a frozen background page never times out.
                return !ApplicationLoader.mainInterfacePaused || RelayAgentAwake.machine().workingWithService();
            }
        }, new RelayBrowserHost(UserConfig.selectedAccount));
    }

    // MARK: Lifecycle (RelayLive)

    public static void start(RelayAccount relayAccount) {
        if (relayAccount == null) {
            return;
        }
        RelayAgentCoordinator created;
        synchronized (instances) {
            RelayAgentCoordinator current = instances[relayAccount.account];
            if (current != null && current.relayAccount == relayAccount) {
                return;
            }
            if (current != null) {
                current.session.stop();
                current.browsing.stop();
                current.apps.stop();
                current.agent.stop();
                current.cloud.stop();
                RelayAgentStage.reap(relayAccount.account); // its agent pages have no session any more (review Important 6)
            }
            created = new RelayAgentCoordinator(relayAccount);
            instances[relayAccount.account] = created;
        }
        created.session.start();
        created.cloud.start();
        created.apps.pullSoon("launch");
        org.telegram.relay.hub.RelayHub.start(created.hub);
        // relay.agent: the outbox goes at launch; presence only if Relay is in front for this account (§8.1).
        created.agent.presence.onLaunch();
        Log.i(TAG, "[" + relayAccount.account + "] started, device " + created.session.deviceId());
    }

    public static void stop(int account) {
        RelayAgentCoordinator current;
        synchronized (instances) {
            current = instances[account];
            instances[account] = null;
        }
        if (current != null) {
            current.session.stop();
            current.browsing.stop();
            current.apps.stop();
            current.agent.stop();
            current.cloud.stop();
            org.telegram.relay.hub.RelayHub.stop(account);
            current.ui.removeBar();
            RelayAgentStage.reap(account);
            Log.i(TAG, "[" + account + "] stopped");
        }
    }

    /** The bridge (RelayAgentTurns): {@code botUserId}'s turn ended in a DM; its tasks stop showing it at work. */
    public static void botTurnEnded(int account, String botUserId) {
        RelayAgentSheet.noteAgentWork(account, botUserId); // agent control: the default agent is the latest work's bot
        RelayAgentCoordinator c = of(account);
        if (c != null) c.session.botTurnEnded(botUserId);
    }

    /** Agent control (docs/relay-agent-control.md): this device's id in the agent channel (posts to bots carry it), or null. */
    public static String deviceIdOf(int account) {
        RelayAgentCoordinator c = of(account);
        return c != null ? c.session.deviceId() : null;
    }

    public static RelayAgentCoordinator of(int account) {
        synchronized (instances) {
            return account >= 0 && account < instances.length ? instances[account] : null;
        }
    }

    /** RelayLive's early branch (socket thread): the plugin's events go straight to the session. */
    public static boolean onSocketEvent(int account, WebSocketEvent event) {
        if (!AgentCommand.isAgentBrowserEvent(event.event)) {
            return false;
        }
        RelayAgentCoordinator c = of(account);
        if (c != null) {
            if (org.telegram.relay.hub.RelayHub.EVENT.equals(event.event)) {
                org.telegram.relay.hub.RelayHub.onEvent(account, event.data); // nav §5.5: hub_changed
            } else if (org.relaychat.agent.home.HomeStore.EVENT.equals(event.event)) {
                org.telegram.relay.home.RelayHome.onEvent(account, event.data); // Home Screen widgets: home_changed
            } else if (APP_CHANGED_EVENT.equals(event.event)) {
                // A hint (B4): the new head is fetched at once, the open app reloads, then a pull brings the list in step.
                c.apps.onEvent(event.data);
            } else if (org.relaychat.agent.cloud.CloudWire.ROUTE_EVENT.equals(event.event)) {
                c.cloud.onRouteEvent(event.data); // cloud hand-off: a route changed
            } else if (RELEVANCE_CHANGED_EVENT.equals(event.event)) {
                c.apps.onRelevanceEvent(event.event, event.data); // relevance: the person's choices, other devices' counters
            } else {
                c.session.onEvent(event.event, event.data);
            }
        }
        return true;
    }

    /** RelayLive.onConnected (every connect, resumed or not): iOS's hello. */
    public static void onSocketConnected(int account, boolean resumed) {
        RelayAgentCoordinator c = of(account);
        if (c != null) {
            c.session.onConnected(resumed);
            c.cloud.onConnected();
            // iOS's hello pulls the apps (the outbox and the pull may stay on onConnected, §8.1).
            c.apps.pullSoon(resumed ? "connected (resumed)" : "connected");
            org.telegram.relay.hub.RelayHub.onConnected(account);
            org.telegram.relay.home.RelayHome.onConnected(account); // Home Screen widgets: the list (if_rev)
            // Presence only when Relay is in front and this is the selected account (§8.1): PresencePolicy decides.
            c.agent.presence.onConnected();
        }
    }

    /** Relay came to the front (LaunchActivity.onResume): the selected account's apps are pulled. */
    static void onForeground() {
        RelayAgentAwake.foreground(true);
        for (RelayCloudHandoff h : RelayCloudHandoff.all()) if (h != null) h.onForeground(); // cloud hand-off: routes before held sites load
        final RelayAgentCoordinator c = of(UserConfig.selectedAccount);
        if (c != null) {
            c.apps.pullSoon("foreground");
            org.telegram.relay.hub.RelayHub.onConnected(c.account);
            org.telegram.relay.home.RelayHome.onConnected(c.account); // Home Screen widgets: the list (if_rev)
            // After onResume returns: mainInterfacePaused is cleared at its end (presence needs it, §8.1).
            RelayMain.post(new Runnable() {
                @Override
                public void run() {
                    c.agent.presence.onForeground();
                    // Independent review (Important 2): a frozen agent page closed in the background left the shared
                    // renderer stuck; the person's pages get the ladder's probe and terminate now, with "This page
                    // stopped — Reload" (posted: mainInterfacePaused is cleared at the end of onResume).
                    if (RelayBrowserHost.stuckLeft()) c.screens.recoverLeftStuck();
                }
            });
        }
    }

    /** Relay went to the background (LaunchActivity.onPause): every account's tell outbox is sent. */
    static void onBackground() {
        RelayAgentCoordinator[] all;
        synchronized (instances) {
            all = instances.clone();
        }
        for (RelayAgentCoordinator c : all) {
            if (c != null) c.agent.presence.onBackground();
            if (c != null) c.cloud.onBackground();
        }
        RelayAgentAwake.foreground(false);
    }

    /** The person switched to {@code account} (LaunchActivity.switchToAccount): presence for it (§8.1). */
    static void onAccountSelected(int account) {
        // Review Important 6: a switched-away account cannot claim, so its keep-awake holds go at the switch.
        RelayAgentAwake.accountSelected(account);
        RelayBackgroundTabs.accountSelected(account); // another account took the screen: the others' background tabs go
        RelayConsentAlert.accountSelected(account); // the other accounts' permission questions are answered Cancel
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                RelayAgentPresence.refresh();
            }
        });
        RelayAgentCoordinator c = of(account);
        if (c != null) c.agent.presence.onAccountSelected();
    }

    /** onTrimMemory / onLowMemory: idle kept hidden pages go (each is a WebView). */
    static void onTrimMemory() {
        RelayAgentCoordinator[] all;
        synchronized (instances) {
            all = instances.clone();
        }
        for (RelayAgentCoordinator c : all) {
            if (c != null) c.apps.appNative.trimMemory();
        }
    }

    /** A memory warning: every account's evictable task pages close and its cap is lower for a while. */
    static void memoryWarning(String why) {
        RelayAgentCoordinator[] all;
        synchronized (instances) {
            all = instances.clone();
        }
        for (RelayAgentCoordinator c : all) {
            if (c != null) c.session.memoryWarning(why);
        }
    }

    /** The person minimized ({@code minimized}) or brought back a browser (main thread). */
    static void browserMinimized(org.telegram.ui.ArticleViewer viewer, boolean minimized) {
        RelayAgentCoordinator[] all;
        synchronized (instances) {
            all = instances.clone();
        }
        for (RelayAgentCoordinator c : all) {
            if (c == null) continue;
            RelayBrowserHost.Page page = c.screens.new Page(viewer);
            if (minimized) {
                c.session.personMinimized(page);
            } else {
                c.session.personMaximized(page);
            }
        }
    }

    // MARK: Sign-in popups (B8, docs/relay/AGENT-BROWSER.md §4.9)

    /** Main thread: a page of {@code opener} opened {@code popup} (a second browser over it). */
    static void popupOpened(org.telegram.ui.ArticleViewer popup, org.telegram.ui.ArticleViewer opener) {
        RelayAgentCoordinator c = forViewer(opener);
        if (c != null) c.session.popupOpened(c.screens.new Page(popup), c.screens.new Page(opener));
    }

    /** Main thread: the popup {@code popup} is closing. */
    static void popupClosed(org.telegram.ui.ArticleViewer popup) {
        RelayAgentCoordinator c = forViewer(popup);
        if (c != null) c.session.popupClosed(c.screens.new Page(popup));
    }

    // MARK: Browsing context (B3)

    /** The coordinator of the account a browser belongs to (its ArticleViewer's account, else the selected one). */
    static RelayAgentCoordinator forViewer(org.telegram.ui.ArticleViewer viewer) {
        // An agent's page belongs to the account whose agent owns it, not the one fixed at setParentActivity (review B1).
        if (viewer != null && viewer.relayAgent >= 0) {
            RelayAgentCoordinator owner = of(viewer.relayAgent);
            if (owner != null) return owner;
        }
        RelayAgentCoordinator c = viewer != null ? of(viewer.getCurrentAccount()) : null;
        return c != null ? c : of(UserConfig.selectedAccount);
    }

    /**
     * RelayWrite.createPost: sends the person's post with {@code props.relay_context} when it goes to a bot's DM and
     * the context changed there; the DM counts as told only after {@code sender} returned (docs/relay/AGENT-BROWSER.md
     * §11). Also a new request for the minimized-browser rule. Relay's write thread.
     */
    public static <T, E extends Exception> T sendPost(int account, String channelId, String channelType, boolean toBot,
                                                      com.google.gson.JsonObject props,
                                                      org.relaychat.agent.context.ContextPost.Sender<T, E> sender) throws E {
        return sendPost(account, channelId, null, channelType, toBot, props, sender);
    }

    /** As above for a post in the thread {@code rootId} (what each thread of a DM was told is kept apart). */
    public static <T, E extends Exception> T sendPost(int account, String channelId, String rootId, String channelType, boolean toBot,
                                                      com.google.gson.JsonObject props,
                                                      org.relaychat.agent.context.ContextPost.Sender<T, E> sender) throws E {
        RelayAgentCoordinator c = of(account);
        org.relaychat.agent.context.BrowsingContext context = null;
        if (c != null && org.relaychat.agent.context.ContextPost.carries(channelType, toBot)) {
            // The live state as the person writes, after the feeds queued before this post.
            c.browsing.flush();
            context = c.browsing.context;
        }
        T sent = org.relaychat.agent.context.ContextPost.send(context, channelId, rootId, channelType, toBot, props, sender);
        if (c != null && org.relaychat.agent.context.ContextPost.carries(channelType, toBot)) {
            c.session.personSentRequest();
        }
        return sent;
    }

    /** RelayWrite: the person wrote to a bot in its DM (a new request). */
    public static void onPersonSentRequest(int account) {
        RelayAgentCoordinator c = of(account);
        if (c != null) {
            c.session.personSentRequest();
        }
    }

    /** The activity went (§8.4): every account's browsers are gone. */
    /** The shared web renderer died or is being terminated: every account's session learns it (crashed task pages). */
    static void rendererGone(String why) {
        RelayAgentCoordinator[] all;
        synchronized (instances) {
            all = instances.clone();
        }
        for (RelayAgentCoordinator c : all) {
            if (c != null) c.session.rendererGone(why);
        }
    }

    static void browsersGone(String why) {
        RelayAgentCoordinator[] all;
        synchronized (instances) {
            all = instances.clone();
        }
        for (RelayAgentCoordinator c : all) {
            if (c != null) {
                c.session.browsersGone(why);
                c.ui.forgetViews();
                c.screens.forgetViews();
            }
        }
    }
}
