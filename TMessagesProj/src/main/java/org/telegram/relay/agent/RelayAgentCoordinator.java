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

    private RelayAgentCoordinator(final RelayAccount relayAccount) {
        this.account = relayAccount.account;
        this.relayAccount = relayAccount;
        this.screens = new RelayBrowserHost(account);
        this.ui = new RelayAgentUi();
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
        this.session = new AgentSession(transport, screens, ui, app, accountKv, appKv, clock, null, new AgentSession.Log() {
            @Override
            public void log(String message) {
                Log.i(TAG, "[" + account + "] " + message);
            }
        }, String.valueOf(account));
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
                return !ApplicationLoader.mainInterfacePaused;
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
            }
            created = new RelayAgentCoordinator(relayAccount);
            instances[relayAccount.account] = created;
        }
        created.session.start();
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
            current.ui.removeBar();
            Log.i(TAG, "[" + account + "] stopped");
        }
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
            c.session.onEvent(event.event, event.data);
        }
        return true;
    }

    /** RelayLive.onConnected (every connect, resumed or not): iOS's hello. */
    public static void onSocketConnected(int account, boolean resumed) {
        RelayAgentCoordinator c = of(account);
        if (c != null) {
            c.session.onConnected(resumed);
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

    /** RelayWrite: the person wrote to a bot in its DM (a new request). */
    public static void onPersonSentRequest(int account) {
        RelayAgentCoordinator c = of(account);
        if (c != null) {
            c.session.personSentRequest();
        }
    }

    /** The activity went (§8.4): every account's browsers are gone. */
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
