package org.telegram.relay.agent;

import android.os.SystemClock;
import android.util.Log;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.cloud.CloudFence;
import org.relaychat.agent.android.cloud.CloudScripts;
import org.relaychat.agent.android.cloud.CloudSync;
import org.relaychat.agent.android.cloud.CloudWebPage;
import org.relaychat.agent.cloud.CloudCommitSequence;
import org.relaychat.agent.cloud.CloudJson;
import org.relaychat.agent.cloud.CloudMirrorStore;
import org.relaychat.agent.cloud.CloudPolicy;
import org.relaychat.agent.cloud.CloudRoutes;
import org.relaychat.agent.cloud.CloudSite;
import org.relaychat.agent.cloud.CloudSyncState;
import org.relaychat.agent.cloud.CloudWire;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.session.AgentSession;
import org.relaychat.agent.session.KeepAwake;
import org.relaychat.agent.store.KeyValueStore;
import org.relaychat.agent.wire.PluginTransport;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ArticleViewer;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Relay's cloud browser hand-off for one account (docs relay-cloud-handoff.md and relay-cloud-wire.md in the iOS repo;
 * docs/relay/AGENT-CLOUD.md here): the setting (cached in the account's kv, read from {@code GET /v2/config} and
 * {@code /v2/cloud/settings}), the person's routes ({@code GET /v2/cloud/routes} and the {@code cloud_route} event), the
 * warm sync of the account's task pages ({@link CloudSync}), and Android's moments:
 *
 * <ul>
 * <li><b>Commit</b> only when Relay is in the background and the foreground service no longer keeps the page running
 *     (its cap, the service off, no service): {@link CloudPolicy#commitReason}; never while the service works a page
 *     (it runs for minutes without a reload);</li>
 * <li><b>the fence</b> on a committed page (every request answered 204, fetch/XHR held) and the 2 s socket fence;</li>
 * <li><b>open → phone</b>: routes are read in front before a held site loads; a committed site is un-fenced; a site
 *     the cloud took over stays a remote task until Bring back, a hand-over, the task's end or 180 s idle;</li>
 * <li><b>Bring back</b> through the cap, the mailbox applied with the merges;</li>
 * <li><b>the lease</b>: the person's browser waits on a held site ("&lt;bot&gt; is using &lt;site&gt; in the cloud · Use here").</li>
 * </ul>
 *
 * Threads: one worker per account for decisions and plugin calls (it may block), the main thread only for WebView
 * lookups and loads.
 */
public final class RelayCloudHandoff implements AgentSession.CloudTasks, CloudSync.Delegate {
    static final String TAG = "RelayCloud";
    static final String KV_SETTINGS = "cloud_settings";
    static final String KV_REFUSALS = "cloud_refusals";
    /** How long a Bring back waits for the plugin's route to come back to this phone. */
    static final long BRING_BACK_WAIT_MS = 60_000;

    private static final RelayCloudHandoff[] instances = new RelayCloudHandoff[UserConfig.MAX_ACCOUNT_COUNT];

    final int account;
    final AgentSession session;
    final PluginTransport transport;
    final KeyValueStore kv;
    final String deviceId;
    final CloudRoutes routes = new CloudRoutes();
    private volatile CloudWire.SettingsCache cache;
    private final CloudPolicy.Refusals refusals;
    /** The take-back's base on disk (hashes only), so a process death keeps it (relay-cloud-wire.md, the merge base). */
    private final CloudMirrorStore mirrorStore;
    private long mirrorsSavedAt = -1;
    /** After turning the setting off: the routes are read every 5 s until then (give-backs land). */
    private volatile long pollRoutesUntil = -1;
    private long polledAt = -1;
    /** Sites whose commit got no answer: they stay fenced until the routes say (site → its task keys). */
    private final Map<String, List<String>> uncertain = new LinkedHashMap<String, List<String>>();
    private long uncertainCheckedAt = -1;
    private volatile CloudSync sync;
    private final ScheduledExecutorService worker;
    private volatile boolean stopped;
    private final java.util.concurrent.atomic.AtomicBoolean pokePending = new java.util.concurrent.atomic.AtomicBoolean();

    // Worker-thread state.
    /** Task keys this device committed → their site (until the cloud takes them over or they are un-fenced). */
    private final Map<String, String> committed = new LinkedHashMap<String, String>();
    /** Site → tries of its take-back's pageless storage write so far (CloudPolicy.pagelessOutcome). */
    private final Map<String, Integer> pagelessTries = new HashMap<String, Integer>();
    /** The pageless storage write's bound in all (a backgrounded app may not answer: tried again in front). */
    static final long PAGELESS_WRITE_MS = 8_000;
    /** Task key → the WebView fenced by the commit or the socket. */
    private final Map<String, java.lang.ref.WeakReference<WebView>> fencedViews = new HashMap<String, java.lang.ref.WeakReference<WebView>>();
    private final Set<String> socketFenced = new HashSet<String>();
    /** Task key → the shadow's mirror when the page left the phone (the take-back's base). */
    private final Map<String, CloudSyncState.Mirror> mirrors = new HashMap<String, CloudSyncState.Mirror>();
    /** Site → the last route with its tasks while the cloud held it (Bring back makes these tasks again). */
    private final Map<String, CloudWire.Route> cloudRoutes = new HashMap<String, CloudWire.Route>();
    private final Set<String> bringing = new HashSet<String>();
    static final String KV_AWAY = "cloud_away";
    private final Set<String> heldLast = new HashSet<String>();
    private final Set<String> endedInBackground = new HashSet<String>();
    /** Task key → why it stays on the phone (the row's words; debug). */
    private final Map<String, String> kept = new LinkedHashMap<String, String>();
    private final Set<String> notified = new HashSet<String>();
    private volatile long backgroundSince = -1;
    private final List<String> log = Collections.synchronizedList(new ArrayList<String>());
    private int commits;
    private int bringBacks;
    private int unfences;

    RelayCloudHandoff(RelayAgentCoordinator c, PluginTransport transport, KeyValueStore kv) {
        this.account = c.account;
        this.session = c.session;
        this.transport = transport;
        this.kv = kv;
        this.deviceId = c.session.deviceId();
        this.cache = CloudWire.SettingsCache.decode(kv.get(KV_SETTINGS));
        this.refusals = CloudPolicy.Refusals.decode(kv.get(KV_REFUSALS));
        this.mirrorStore = new CloudMirrorStore(kv);
        // The sites this device had in the cloud before a process death (their mailbox is applied when they come back).
        JsonObject away = CloudJson.parseObject(kv.get(KV_AWAY));
        for (Map.Entry<String, com.google.gson.JsonElement> e : away.entrySet()) {
            if (e.getValue().isJsonObject()) cloudRoutes.put(e.getKey(), CloudWire.Route.decode(e.getValue().getAsJsonObject()));
        }
        this.worker = Executors.newSingleThreadScheduledExecutor(new java.util.concurrent.ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "relay-cloud-glue-" + account);
                t.setDaemon(true);
                return t;
            }
        });
        CloudScripts.configure(ApplicationLoader.applicationContext);
    }

    static RelayCloudHandoff of(int account) {
        synchronized (instances) {
            return account >= 0 && account < instances.length ? instances[account] : null;
        }
    }

    /** WebViews whose last state was just sent (the bot's close), so the host's close does not send it again. */
    private final java.util.Map<WebView, Long> flushedAt = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<WebView, Long>());

    /**
     * A task page about to close: when the warm sync follows it (CloudPolicy.flushOnClose), its last state is sent
     * (CloudSync.flushBeforeClose, read while the page lives, at most CloudPolicy.CLOSE_FLUSH_MS). The decision is logged
     * for every page the sync follows or the commit fenced. Not on the main thread; blocks at most about 2 s.
     */
    private void flushClosing(WebView w, String what) {
        CloudSync s = sync;
        if (s == null || w == null) return;
        boolean followed = s.follows(w);
        boolean fenced = CloudFence.isFenced(w);
        if (!followed && !fenced) return; // not a page of the hand-off: nothing to say
        Long at = flushedAt.get(w);
        if (at != null && SystemClock.elapsedRealtime() - at < 5_000) {
            note("close " + what + ": last state already sent");
            return;
        }
        if (!CloudPolicy.flushOnClose(isOn(), followed, fenced, false)) {
            note("close " + what + ": last state not sent (" + (!isOn() ? "hand-off off" : fenced ? "fenced: the commit carried it" : "not followed") + ")");
            return;
        }
        long t0 = SystemClock.elapsedRealtime();
        boolean acked = s.flushBeforeClose(w, CloudPolicy.CLOSE_FLUSH_MS);
        flushedAt.put(w, SystemClock.elapsedRealtime());
        note("close " + what + ": last state " + (acked ? "acknowledged" : "not acknowledged") + " in " + (SystemClock.elapsedRealtime() - t0) + " ms");
    }

    /** The bot's close (AgentSession.CloudPageClosing, the command's thread): sent before the close answers the bot. */
    void beforeBotClose(String key, AgentHost.BrowserPage page) {
        if (!(page instanceof RelayBrowserHost.Page)) return;
        final ArticleViewer viewer = ((RelayBrowserHost.Page) page).viewer;
        WebView w = RelayMain.call(new Callable<WebView>() {
            @Override
            public WebView call() {
                return RelayBrowserHost.webView(viewer);
            }
        }, null);
        flushClosing(w, key + " (the bot's close)");
    }

    /**
     * The host is about to close a task page ({@code viewer}) on a path that must not wait (the session thread: an
     * eviction, close all, a Stop, the task's end): the flush (flushClosing) runs on a thread of its own, then
     * {@code close}, whatever came of it. True when this took the close over; false: the caller closes now.
     */
    static boolean closeAfterFlush(int account, final ArticleViewer viewer, final Runnable close) {
        final RelayCloudHandoff h = of(account);
        if (h == null || h.sync == null || viewer == null) return false;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    WebView w = RelayMain.call(new Callable<WebView>() {
                        @Override
                        public WebView call() {
                            return RelayBrowserHost.webView(viewer);
                        }
                    }, null);
                    h.flushClosing(w, "of a task page");
                } catch (Throwable t) {
                    Log.w(TAG, "close flush", t);
                } finally {
                    close.run();
                }
            }
        }, "relay-cloud-close").start();
        return true;
    }

    static RelayCloudHandoff[] all() {
        synchronized (instances) {
            return instances.clone();
        }
    }

    // MARK: Lifecycle (RelayAgentCoordinator)

    void start() {
        synchronized (instances) {
            instances[account] = this;
        }
        session.setCloudTasks(this);
        session.setCloudPageClosing(new AgentSession.CloudPageClosing() {
            @Override
            public void beforeClose(String key, AgentHost.BrowserPage page) {
                beforeBotClose(key, page);
            }
        });
        session.setCloudAllowedBotsListener(new AgentSession.CloudAllowedBotsListener() {
            @Override
            public void allowedBotsChanged(List<String> bots, List<String> continueTasks, List<String> trustedBots) {
                RelayCloudHandoff.this.allowedBotsChanged(bots, continueTasks, trustedBots);
            }
        });
        if (!ApplicationLoader.mainInterfacePaused) backgroundSince = -1;
        else backgroundSince = SystemClock.elapsedRealtime();
        run("start", new Runnable() {
            @Override
            public void run() {
                refreshSettings();
            }
        });
        worker.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                try {
                    check();
                } catch (Throwable t) {
                    Log.w(TAG, "[" + account + "] check", t);
                }
            }
        }, 1_000, 1_000, TimeUnit.MILLISECONDS);
    }

    void stop() {
        stopped = true;
        synchronized (instances) {
            if (instances[account] == this) instances[account] = null;
        }
        CloudSync s = sync;
        sync = null;
        if (s != null) s.shutdown();
        worker.shutdownNow();
    }

    private void run(final String what, final Runnable r) {
        if (stopped) return;
        try {
            worker.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        r.run();
                    } catch (Throwable t) {
                        Log.w(TAG, "[" + account + "] " + what, t);
                    }
                }
            });
        } catch (RuntimeException ignore) {
            // shut down
        }
    }

    void note(String text) {
        String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + " " + text;
        log.add(line);
        while (log.size() > 120) log.remove(0);
        Log.i(TAG, "[" + account + "] " + text);
    }

    /** The feature runs here: offered, allowed and on. */
    boolean isOn() {
        CloudWire.SettingsCache c = cache;
        return c != null && c.isOn();
    }

    CloudWire.SettingsCache cache() {
        return cache;
    }

    /** The Settings status line. */
    String statusLine() {
        CloudSync s = sync;
        return CloudRoutes.statusLine(isOn(), s != null && s.unreachable(), routes.cloudSites());
    }

    /** {@link #statusLine()} in the app's language, for Settings (the debug state keeps the English one). */
    String statusLineShown() {
        CloudSync s = sync;
        return statusLineShown(isOn(), s != null && s.unreachable(), routes.cloudSites());
    }

    static String statusLineShown(boolean on, boolean unreachable, List<String> cloudSites) {
        if (!on) return org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudStatusOff);
        if (unreachable) return org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudStatusUnreachable);
        if (cloudSites == null || cloudSites.isEmpty()) return org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudStatusNothing);
        return org.telegram.messenger.LocaleController.formatPluralString("RelayCloudStatusPages", cloudSites.size(), android.text.TextUtils.join(", ", cloudSites));
    }

    // MARK: Settings

    /** {@code GET /v2/config}'s {@code cloud} and {@code GET /v2/cloud/settings}, then the routes. Any background thread. */
    void refreshSettings() {
        CloudWire.SettingsCache next = CloudWire.SettingsCache.decode(cache.encode());
        PluginTransport.Response config = transport.request("GET", CloudWire.CONFIG, null, 15_000);
        if (config != null && config.status == 200) next.config = CloudWire.Config.fromConfigBody(config.text());
        else if (config != null && config.status == 404) next.config = null;
        if (next.config != null && next.config.available) {
            PluginTransport.Response s = transport.request("GET", CloudWire.SETTINGS, null, 15_000);
            if (s != null && s.status == 200) next.settings = CloudWire.Settings.decode(s.json());
        }
        next.savedAt = System.currentTimeMillis();
        boolean was = isOn();
        cache = next;
        kv.put(KV_SETTINGS, next.encode());
        note("settings: " + (next.config == null ? "not offered by the server" : "available=" + next.config.available + " allowed=" + next.config.allowed)
                + " enabled=" + next.settings.enabled + " tier=" + next.settings.tier);
        afterSettings(was);
        RelayCloudUi.settingsChanged(account);
    }

    /** {@code PUT /v2/cloud/settings}; the new settings, or null with {@code error[0]}. Any background thread. */
    CloudWire.Settings putSettings(Boolean enabled, String tier, List<String> keptOnPhone, String[] error) {
        if (Boolean.FALSE.equals(enabled) && isOn()) {
            // Turning it off: the plugin gives every site back and stops issuing tickets, so a fresh one is taken now for
            // the mailboxes of the take-back (valid 10 minutes).
            CloudSync s = sync;
            if (s != null) s.fetchTicket();
        }
        byte[] body = CloudWire.settingsUpdate(enabled, tier, keptOnPhone).toString().getBytes(StandardCharsets.UTF_8);
        PluginTransport.Response r = transport.request("PUT", CloudWire.SETTINGS, body, 15_000);
        if (r == null) {
            if (error != null) error[0] = org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudErrorUnreachable);
            return null;
        }
        if (r.status == 403) {
            if (error != null) error[0] = org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudNotAllowed);
            return null;
        }
        if (r.status != 200) {
            if (error != null) error[0] = org.telegram.messenger.LocaleController.formatString(org.telegram.messenger.R.string.RelayCloudErrorStatus, r.status);
            return null;
        }
        CloudWire.Settings s = CloudWire.Settings.decode(r.json());
        CloudWire.SettingsCache next = CloudWire.SettingsCache.decode(cache.encode());
        next.settings = s;
        next.savedAt = System.currentTimeMillis();
        boolean was = isOn();
        cache = next;
        kv.put(KV_SETTINGS, next.encode());
        note("settings: put enabled=" + s.enabled + " tier=" + s.tier + " kept=" + s.keptOnPhone.size());
        afterSettings(was);
        return s;
    }

    /** Any thread: the routes (on), or the fences and the socket let go (turned off), on the worker. */
    private void afterSettings(final boolean was) {
        run("settings", new Runnable() {
            @Override
            public void run() {
                if (isOn()) {
                    ensureSync();
                    fetchRoutes();
                    // Turned on (or still on): the plugin gets the current sets, whatever was sent before.
                    allowedBotsSent = null;
                    continueTasksSent = null;
                    trustedBotsSent = null;
                    pushAllowedBots(true);
                } else if (was) {
                    turnedOff();
                }
            }
        });
    }

    /** The setting went off: the plugin un-fences and gives back; the phone lets go of its fences and its socket. */
    private void turnedOff() {
        // The plugin un-fences committed sites and asks the service to give the others back: those come as phone routes
        // (afterRoute takes each back with its mailbox); the routes are read now, and every 5 s for a minute, so a
        // give-back whose event was missed still lands.
        pollRoutesUntil = SystemClock.elapsedRealtime() + 60_000;
        for (String key : new ArrayList<String>(fencedViews.keySet())) unfenceView(key);
        if (!committed.isEmpty()) session.cloudUnfence(new ArrayList<String>(committed.keySet()));
        committed.clear();
        socketFenced.clear();
        CloudSync s = sync;
        if (s != null) s.stop();
        fetchRoutes();
        note("off: fences lifted, socket stopped");
    }

    private synchronized CloudSync ensureSync() {
        CloudSync s = sync;
        if (s == null && !stopped) {
            s = new CloudSync(deviceId, transport, this, String.valueOf(account));
            s.setAppState(backgroundSince >= 0 ? "background" : "active");
            sync = s;
        }
        return s;
    }

    // MARK: Routes

    /** Worker: {@code GET /v2/cloud/routes} (the person's routes not in state phone) and {@code ask_next}. */
    boolean fetchRoutes() {
        PluginTransport.Response r = transport.request("GET", CloudWire.routesPath(deviceId), null, 15_000);
        if (r == null || r.status != 200) {
            if (r != null && r.status == 404) {
                // A plugin without the hand-off: no routes.
                routes.replaceAll(new ArrayList<CloudWire.Route>());
            }
            return false;
        }
        List<CloudWire.Route> list = CloudWire.decodeRoutes(r.text());
        routes.replaceAll(list);
        List<String> askNext = CloudWire.decodeAskNext(r.text());
        if (!askNext.isEmpty()) session.cloudAskNext(askNext);
        // A pending take-back is takeBackPending's alone (adopted first, then the mailbox): never afterRoute's.
        for (CloudWire.Route route : list) if (!route.pendingTakeback) afterRoute(route);
        // A site this device committed whose route is gone is the phone's again.
        for (String key : new ArrayList<String>(committed.keySet())) {
            String site = committed.get(key);
            if (routes.route(site) == null && !bringing.contains(site)) localUnfence(site);
        }
        takeBackReturned();
        for (CloudWire.Route p : routes.pendingTakebacks()) takeBackPending(p);
        session.cloudChanged();
        // The routes are known: the consent mirror goes (or again, if a PUT failed).
        pushAllowedBots(true);
        return true;
    }

    /** RelayLive's early branch (the socket thread): {@code custom_org.relaychat.browser_cloud_route}. */
    void onRouteEvent(final JsonObject data) {
        final CloudWire.Route route = CloudWire.decodeRouteEnvelope(data);
        if (route == null) return;
        // Applied at once (the lease reads it on WebView threads); what it means for the pages on the worker.
        if (!routes.apply(route)) return;
        run("route", new Runnable() {
            @Override
            public void run() {
                note("route " + route.site + ": " + route.state.wire() + " (" + route.device + ", epoch " + route.epoch + ", " + route.tasks.size() + " task(s))"
                        + (route.pendingTakeback ? " pending take-back" : ""));
                if (route.pendingTakeback) {
                    takeBackPending(route);
                    session.cloudChanged();
                    return;
                }
                afterRoute(route);
                session.cloudChanged();
            }
        });
    }

    /** Worker: what a route change means for the phone's pages. */
    private void afterRoute(CloudWire.Route route) {
        if (route.inCloud()) {
            // The site's memory follows its cloud route, also when the route lost its tasks (the bot ended them): a
            // later Bring back must not reopen a task that ended in the cloud (CloudPolicy.tasksToReopen).
            if (!route.tasks.isEmpty() || cloudRoutes.containsKey(route.site)) rememberAway(route);
            // The cloud holds the site: the phone's copies of its task pages close (no cap slot; a remote task now).
            for (AgentSession.CloudFacts f : session.cloudFacts()) {
                // Its page's address, or the site this device committed it to (a page brought back from the cloud has no
                // address of its own until a command ran: it must close all the same).
                if (!route.site.equals(siteOf(f)) && !route.site.equals(committed.get(f.key))) continue;
                CloudSync s = sync;
                CloudSyncState.Mirror m = s != null ? s.mirror(f.key) : null;
                if (m != null) keepMirror(f.key, m);
                unfenceView(f.key);
                if (s != null) s.unregister(f.key);
                committed.remove(f.key);
                session.cloudRelease(f.key);
            }
            if (route.state == CloudWire.RouteState.CLOUD && backgroundSince >= 0 && notified.add(route.site + "#" + route.epoch)) {
                String bot = route.tasks.isEmpty() ? org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayAgentDefaultName) : route.tasks.get(0).botName;
                RelayAgentNotifications.continuesInCloud(account, bot, route.site);
            }
        } else if (route.state == CloudWire.RouteState.PHONE) {
            // Only failed: refused (the site would not continue in the cloud) is remembered 24 h; cloud_full and
            // cloud_restarted are transient, and the top-level refused is the commit's answer, cleared on any change.
            if (refusals.noteRoute(route, System.currentTimeMillis())) {
                kv.put(KV_REFUSALS, refusals.encode(System.currentTimeMillis()));
                note("site refused the cloud: " + route.site + " stays on the phone for 24 h");
                for (CloudWire.RouteTask t : route.tasks) kept.put(t.key(), "kept on phone: the site wouldn't continue in the cloud");
            } else if (route.failed != null) {
                note("route " + route.site + " back on the phone: " + route.failed + (route.reason != null ? " (" + route.reason + ")" : ""));
            }
            if (bringing.contains(route.site)) {
                if (route.heldBy(deviceId)) finishBringBack(route.site);
            } else if (cloudRoutes.containsKey(route.site) && route.heldBy(deviceId)) {
                // Given back without a Bring back of ours (idle, the service's restart, the setting off): the mailbox.
                bringing.add(route.site);
                finishBringBack(route.site);
            } else {
                localUnfence(route.site);
            }
        }
    }

    // MARK: The consent mirror (the wire's allowed_bots and continue_tasks)

    /** The session's latest sets (worker reads) and what the plugin last acknowledged (2xx). */
    private volatile List<String> allowedBotsWanted;
    private volatile List<String> continueTasksWanted;
    private List<String> allowedBotsSent;
    private List<String> continueTasksSent;
    private List<String> trustedBotsSent;
    private volatile List<String> trustedBotsWanted;
    private long allowedBotsTriedAt = -1;

    /** The session's sets changed (any thread). */
    void allowedBotsChanged(List<String> bots, List<String> tasks, List<String> trusted) {
        allowedBotsWanted = new ArrayList<String>(bots);
        continueTasksWanted = new ArrayList<String>(tasks);
        trustedBotsWanted = new ArrayList<String>(trusted);
        run("allowed bots", new Runnable() {
            @Override
            public void run() {
                pushAllowedBots(true);
            }
        });
    }

    /**
     * Worker: {@code PUT /v2/cloud/allowed-bots {device_id, bots, tasks}} until the plugin answers 2xx for the current
     * sets (retried every 10 s from the check, and on connect, routes and turning the setting on). Not before the routes
     * are known: the tasks in the cloud are part of {@code continue_tasks}.
     */
    private void pushAllowedBots(boolean now) {
        List<String> bots = allowedBotsWanted;
        List<String> tasks = continueTasksWanted;
        List<String> trusted = trustedBotsWanted;
        if (!isOn() || bots == null || tasks == null || trusted == null || !routes.isLoaded()) return;
        if (bots.equals(allowedBotsSent) && tasks.equals(continueTasksSent) && trusted.equals(trustedBotsSent)) return;
        long t = SystemClock.elapsedRealtime();
        if (!now && allowedBotsTriedAt >= 0 && t - allowedBotsTriedAt < 10_000) return;
        allowedBotsTriedAt = t;
        byte[] body = CloudWire.allowedBotsRequest(deviceId, bots, tasks, trusted).toString().getBytes(StandardCharsets.UTF_8);
        PluginTransport.Response r = transport.request(CloudWire.ALLOWED_BOTS_METHOD, CloudWire.ALLOWED_BOTS, body, 10_000);
        if (r != null && r.status < 300) {
            allowedBotsSent = new ArrayList<String>(bots);
            continueTasksSent = new ArrayList<String>(tasks);
            trustedBotsSent = new ArrayList<String>(trusted);
        }
        note("allowed bots: " + bots.size() + " bot(s), " + tasks.size() + " task(s) → " + (r == null ? "no answer (again later)" : String.valueOf(r.status)));
    }

    // MARK: AgentSession.CloudTasks

    @Override
    public List<CloudRoutes.RemoteTask> remoteTasks() {
        return routes.remoteTasks();
    }

    // MARK: The periodic check (worker, every second)

    private static String siteOf(AgentSession.CloudFacts f) {
        return f.url != null && !f.url.isEmpty() ? CloudSite.siteOfUrl(f.url) : null;
    }

    /** Main thread lookups: each task page's WebView and its address now. */
    private Map<String, Object[]> views(final List<AgentSession.CloudFacts> facts) {
        Map<String, Object[]> out = RelayMain.call(new Callable<Map<String, Object[]>>() {
            @Override
            public Map<String, Object[]> call() {
                Map<String, Object[]> m = new HashMap<String, Object[]>();
                for (AgentSession.CloudFacts f : facts) {
                    WebView w = webViewOf(f.page);
                    if (w != null) m.put(f.key, new Object[]{w, w.getUrl()});
                }
                return m;
            }
        }, null, 2_000);
        return out != null ? out : new HashMap<String, Object[]>();
    }

    static WebView webViewOf(AgentHost.BrowserPage page) {
        if (!(page instanceof RelayBrowserHost.Page)) return null;
        ArticleViewer v = ((RelayBrowserHost.Page) page).viewer;
        return RelayBrowserHost.webView(v);
    }

    private void check() {
        if (stopped) return;
        long nowCheck = SystemClock.elapsedRealtime();
        if (pollRoutesUntil > 0 && nowCheck < pollRoutesUntil && nowCheck - polledAt >= 5_000) {
            polledAt = nowCheck;
            fetchRoutes();
        }
        if (!uncertain.isEmpty() && nowCheck - uncertainCheckedAt >= 5_000) {
            uncertainCheckedAt = nowCheck;
            resolveUncertain();
        }
        if (!isOn()) return;
        pushAllowedBots(false);
        List<AgentSession.CloudFacts> facts = session.cloudFacts();
        Map<String, Object[]> views = views(facts);
        for (AgentSession.CloudFacts f : facts) {
            Object[] v = views.get(f.key);
            if (v != null && v[1] != null) f.url = (String) v[1];
        }
        CloudSync s = ensureSync();
        // Follow the live task pages (not a bot app's), and only those.
        Set<String> follow = new HashSet<String>();
        for (AgentSession.CloudFacts f : facts) {
            String site = siteOf(f);
            Object[] v = views.get(f.key);
            if (!f.livePage || f.appPage || site == null || v == null) continue;
            follow.add(f.key);
            if (!f.fenced) s.register(f.key, site, (WebView) v[0]);
        }
        for (String key : s.keys()) if (!follow.contains(key) && !committed.containsKey(key)) s.unregister(key);
        if (follow.isEmpty() && committed.isEmpty()) s.stop();
        else s.start();
        // The merge base of every followed page on disk (hashes only) every 10 s, so a process death keeps it.
        long nowSave = SystemClock.elapsedRealtime();
        if (mirrorsSavedAt < 0 || nowSave - mirrorsSavedAt >= 10_000) {
            mirrorsSavedAt = nowSave;
            for (String key : follow) {
                CloudSyncState.Mirror m = s.mirror(key);
                if (m != null) mirrorStore.put(key, m);
            }
            // A page that is neither here, committed nor in the cloud needs no base any more.
            Set<String> remote = new HashSet<String>();
            for (CloudRoutes.RemoteTask t : routes.remoteTasks()) remote.add(t.key);
            for (CloudWire.Route r : routes.all()) for (CloudWire.RouteTask t : r.tasks) remote.add(t.key());
            for (String key : mirrorStore.keys()) {
                if (!follow.contains(key) && !committed.containsKey(key) && !remote.contains(key) && !mirrors.containsKey(key) && routes.isLoaded()) mirrorStore.remove(key);
            }
        }
        // Android commits only in the background, when the service no longer keeps the page running.
        long now = SystemClock.elapsedRealtime();
        boolean foreground = backgroundSince < 0 && !ApplicationLoader.mainInterfacePaused;
        KeepAwake awake = RelayAgentAwake.machine();
        boolean fgsUp = awake.fgsUp();
        Set<String> holdingNow = new HashSet<String>();
        List<CloudPolicy.SiteTask> siteTasks = new ArrayList<CloudPolicy.SiteTask>();
        String why = null;
        for (AgentSession.CloudFacts f : facts) {
            if (!f.livePage || f.appPage) continue;
            boolean holds = awake.holding(account, f.key) && awake.state(account, f.key) != KeepAwake.State.IDLE;
            if (holds) holdingNow.add(f.key);
            if (!foreground && heldLast.contains(f.key) && !holds) endedInBackground.add(f.key);
            String reason = CloudPolicy.commitReason(foreground, foreground ? 0 : now - backgroundSince, holds, fgsUp, endedInBackground.contains(f.key));
            // A live page without a WebView here (in transit) counts as not committable: it blocks its site.
            String keptWhy = follow.contains(f.key) ? CloudPolicy.keptReason(pageFacts(f), System.currentTimeMillis()) : "no page view";
            if (reason != null && keptWhy != null && !keptWhy.equals(kept.put(f.key, keptWhy))) note("kept on phone: " + f.key + ": " + keptWhy);
            if (keptWhy == null) kept.remove(f.key);
            if (reason != null) why = reason;
            siteTasks.add(new CloudPolicy.SiteTask(f.key, siteOf(f), keptWhy, reason, f.fenced || committed.containsKey(f.key)));
        }
        heldLast.clear();
        heldLast.addAll(holdingNow);
        // The hold is per site: a site commits only when every live task on it is committable and due.
        Map<String, List<AgentSession.CloudFacts>> toCommit = group(CloudPolicy.sitesToCommit(siteTasks), facts);
        if (!toCommit.isEmpty()) commit(toCommit, why, views);
        // In front: the lazy return (a hand-over, the task's end, 180 s idle).
        if (foreground) {
            long wall = System.currentTimeMillis();
            for (CloudWire.Route r : routes.all()) {
                if (bringing.contains(r.site)) continue;
                CloudPolicy.ReturnAction a = CloudPolicy.returnAction(r, deviceId, wall, false);
                if (a.kind == CloudPolicy.ReturnKind.BRING_BACK) bringBack(r.site, a.reason);
                else if (a.kind == CloudPolicy.ReturnKind.UNFENCE) unfence(r.site);
            }
        }
    }

    private static Map<String, List<AgentSession.CloudFacts>> group(Map<String, List<String>> sites, List<AgentSession.CloudFacts> facts) {
        Map<String, List<AgentSession.CloudFacts>> out = new LinkedHashMap<String, List<AgentSession.CloudFacts>>();
        for (Map.Entry<String, List<String>> e : sites.entrySet()) {
            List<AgentSession.CloudFacts> list = new ArrayList<AgentSession.CloudFacts>();
            for (AgentSession.CloudFacts f : facts) if (e.getValue().contains(f.key)) list.add(f);
            if (!list.isEmpty()) out.put(e.getKey(), list);
        }
        return out;
    }

    private CloudPolicy.PageFacts pageFacts(AgentSession.CloudFacts f) {
        CloudPolicy.PageFacts p = new CloudPolicy.PageFacts();
        String site = siteOf(f);
        p.hasLivePage = f.livePage;
        p.personHasPage = f.personHasPage;
        p.questionUp = f.questionUp;
        p.inTransit = f.inTransit;
        p.hasPopupStack = f.popupStack;
        p.isAppOrWidget = f.appPage || (f.url != null && f.url.startsWith("relayapp:"));
        p.site = site;
        p.keptOnPhone = site != null && cache.settings.keptOnPhone.contains(site);
        p.refusedAt = refusals.refusedAt(site, System.currentTimeMillis());
        CloudSync s = sync;
        p.overBudget = s != null ? s.overBudget(f.key) : null;
        p.synced = s != null && s.isSynced(f.key);
        return p;
    }

    // MARK: Commit (hide → cloud)

    /** Worker: the commit of {@code sites} (finding 3: interrupted and released commands; the fence; the last deltas). */
    private void commit(Map<String, List<AgentSession.CloudFacts>> sites, String reason, Map<String, Object[]> views) {
        CloudSync s = sync;
        if (s == null) return;
        List<String> keys = new ArrayList<String>();
        for (List<AgentSession.CloudFacts> list : sites.values()) for (AgentSession.CloudFacts f : list) keys.add(f.key);
        // The order of a commit (CloudCommitSequence; the lab's rotate case): fence (awaited), settle the page's
        // fetch/XHR in flight (300 ms quiet, at most 2 s), the final delta with storage and cookies (pages in parallel, the
        // ack awaited at most 2 s: the commit never waits on the service), then the commit.
        final Map<String, Object[]> pageViews = views;
        final AgentSession.CloudCommitParts[] partsOut = new AgentSession.CloudCommitParts[1];
        final Map<String, List<AgentSession.CloudFacts>> siteFacts = sites;
        final String why = reason;
        final CloudSync sc = s;
        CloudCommitSequence.run(keys, new CloudCommitSequence.Steps() {
            @Override
            public void fence(List<String> ks) {
                partsOut[0] = session.cloudCommit(ks);
                for (String key : ks) {
                    Object[] v = pageViews.get(key);
                    if (v == null) continue;
                    fencedViews.put(key, new java.lang.ref.WeakReference<WebView>((WebView) v[0]));
                    CloudFence.fenceAndWait((WebView) v[0], "commit", 2_000);
                }
            }

            @Override
            public int inFlight(List<String> ks) {
                int total = -1;
                for (String key : ks) {
                    Object[] v = pageViews.get(key);
                    if (v == null) continue;
                    int n = CloudWebPage.of((WebView) v[0]).inFlight(500);
                    if (n >= 0) total = Math.max(total, 0) + n;
                }
                return total;
            }

            @Override
            public boolean finalDelta(String key, long timeoutMs) {
                // Storage and cookies (and fresh signals); the page's script runs, only its network is fenced. The ack is
                // awaited at most timeoutMs: a socket down at the hide must not hold the commit.
                return sc.syncNow(key, true, timeoutMs);
            }

            @Override
            public void commit(List<String> ks) {
                for (String key : ks) {
                    CloudSyncState.Mirror m = sc.mirror(key);
                    if (m != null) keepMirror(key, m); // the base, saved at the commit (the last acknowledged shadow)
                }
                postCommit(siteFacts, ks, partsOut[0], why);
            }
        }, CLOCK);
    }

    /** Elapsed time for the commit's settle. */
    private static final org.relaychat.agent.session.Clock CLOCK = new org.relaychat.agent.session.Clock() {
        @Override
        public long elapsedMs() {
            return SystemClock.elapsedRealtime();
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

    /** Worker: {@code POST /v2/cloud/commit} of {@code sites} after the fence, the settle and the final delta. */
    private void postCommit(Map<String, List<AgentSession.CloudFacts>> sites, List<String> keys, AgentSession.CloudCommitParts parts, String reason) {
        CloudSync s = sync;
        if (s == null || parts == null) return;
        Map<String, List<CloudWire.CommitTask>> body = new LinkedHashMap<String, List<CloudWire.CommitTask>>();
        for (Map.Entry<String, List<AgentSession.CloudFacts>> e : sites.entrySet()) {
            List<CloudWire.CommitTask> tasks = new ArrayList<CloudWire.CommitTask>();
            // Each task carries the bot's eval grant as the phone decided it (else every eval in the cloud asks).
            for (AgentSession.CloudFacts f : e.getValue()) tasks.add(new CloudWire.CommitTask(f.bot, f.task, f.title, f.url, parts.eval.get(f.key)));
            body.put(e.getKey(), tasks);
        }
        List<CloudWire.Interrupted> interrupted = new ArrayList<CloudWire.Interrupted>();
        for (String[] i : parts.interrupted) interrupted.add(new CloudWire.Interrupted(i[0], i[1]));
        JsonObject request = CloudWire.commitRequest(deviceId, System.currentTimeMillis(), body, interrupted, parts.released, parts.allowedBots,
                parts.continueTasks);
        PluginTransport.Response r = transport.request("POST", CloudWire.COMMIT, request.toString().getBytes(StandardCharsets.UTF_8), 10_000);
        commits++;
        if (r == null || r.status >= 500) {
            // No answer: the plugin may have committed. The pages stay fenced and the released commands with the task
            // until GET /v2/cloud/routes says (resolveUncertain): re-queueing now could run a command twice.
            note("commit (" + reason + ") of " + body.keySet() + ": " + (r == null ? "no answer" : r.status) + "; fenced until the routes say");
            for (Map.Entry<String, List<AgentSession.CloudFacts>> e : sites.entrySet()) {
                List<String> siteKeys = new ArrayList<String>();
                for (AgentSession.CloudFacts f : e.getValue()) siteKeys.add(f.key);
                uncertain.put(e.getKey(), siteKeys);
            }
            uncertainCheckedAt = -1;
            return;
        }
        if (r.status == 404) {
            // A plugin without the hand-off: nothing was committed.
            note("commit (" + reason + ") of " + body.keySet() + ": 404");
            session.cloudCommitAnswered(keys, false);
            for (String site : body.keySet()) localUnfence(site, keys);
            return;
        }
        if (r.status >= 300) {
            note("commit (" + reason + ") refused: " + r.status + " " + r.text());
            session.cloudCommitAnswered(keys, false);
            for (String site : body.keySet()) localUnfence(site, keys);
            return;
        }
        // Answered: the plugin re-targets the released commands (published again with the same ids where the site stays).
        session.cloudCommitAnswered(keys, true);
        Set<String> landed = new HashSet<String>();
        for (CloudWire.Route route : CloudWire.decodeRoutes(r.text())) {
            if (route.refused != null) {
                note("commit: " + route.site + " stays on the phone: " + route.refused);
                for (AgentSession.CloudFacts f : sites.containsKey(route.site) ? sites.get(route.site) : new ArrayList<AgentSession.CloudFacts>()) {
                    kept.put(f.key, route.refused);
                }
                localUnfence(route.site, keys);
                continue;
            }
            routes.apply(route);
            landed.add(route.site);
            for (AgentSession.CloudFacts f : sites.containsKey(route.site) ? sites.get(route.site) : new ArrayList<AgentSession.CloudFacts>()) {
                committed.put(f.key, route.site);
            }
            afterRoute(route);
        }
        // A site the answer did not mention: not committed.
        for (String site : body.keySet()) if (!landed.contains(site) && routes.route(site) == null) localUnfence(site, keys);
        note("commit (" + reason + "): " + landed + " committed, " + parts.released.size() + " released, " + parts.interrupted.size() + " interrupted");
        session.cloudChanged();
    }

    /** Worker: a site this device's tasks are away on (the cloud holds it): kept on disk until it is taken back. */
    private void rememberAway(CloudWire.Route route) {
        cloudRoutes.put(route.site, route);
        saveAway();
    }

    private void forgetAway(String site) {
        if (cloudRoutes.remove(site) != null) saveAway();
    }

    private void saveAway() {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, CloudWire.Route> e : cloudRoutes.entrySet()) o.add(e.getKey(), e.getValue().encode());
        kv.put(KV_AWAY, o.toString());
    }

    /**
     * Worker: sites this device had in the cloud whose route is the phone's now (given back while Relay was closed, the
     * service restarted, the setting went off): their mailbox is applied, as a Bring back's.
     */
    private void takeBackReturned() {
        Set<String> pending = new HashSet<String>();
        for (CloudWire.Route p : routes.pendingTakebacks()) pending.add(p.site);
        for (String site : new ArrayList<String>(cloudRoutes.keySet())) {
            if (bringing.contains(site) || routes.route(site) != null || pending.contains(site)) continue;
            note("take back " + site + ": its route is the phone's again");
            bringing.add(site);
            finishBringBack(site, true);
        }
    }

    /**
     * Worker: a site the cloud handed back that no device adopted yet ({@code pending_takeback}: the bot's task ran, and
     * maybe handed over, in the cloud while Relay was closed). This device claims it with {@code POST /v2/cloud/adopted}
     * (409: another device did, skipped), then takes it back as a Bring back: the mailbox, the tasks' pages through the
     * cap, the hand-over card.
     */
    private void takeBackPending(CloudWire.Route route) {
        // Also while the setting is off: the give-backs of turning it off must land (a site this device had away, or
        // one the cloud handed back pending).
        if (bringing.contains(route.site) || (!isOn() && !cloudRoutes.containsKey(route.site) && !route.pendingTakeback)) return;
        byte[] body = CloudWire.adoptedRequest(deviceId, route.site, route.epoch).toString().getBytes(StandardCharsets.UTF_8);
        PluginTransport.Response r = transport.request("POST", CloudWire.ADOPTED, body, 15_000);
        if (r == null) {
            note("take back " + route.site + ": adopted got no answer; tried again on the next routes");
            return;
        }
        if (r.status == 409) {
            note("take back " + route.site + ": another device adopted it");
            routes.takenBack(route.site);
            return;
        }
        if (r.status >= 300 && r.status != 404) {
            note("take back " + route.site + ": adopted " + r.status);
            return;
        }
        note("take back " + route.site + " (pending, epoch " + route.epoch + ", " + route.tasks.size() + " task(s))");
        routes.takenBack(route.site);
        if (!route.tasks.isEmpty()) rememberAway(route);
        bringing.add(route.site);
        finishBringBack(route.site, false, route);
    }

    /**
     * Worker: the commits that got no answer, settled by the routes: a site this device committed (or the cloud took)
     * landed (released commands stay the plugin's); a site with no route (the phone's) did not: its released commands
     * come back, the commands skipped meanwhile are claimed, the pages resume.
     */
    private void resolveUncertain() {
        if (!fetchRoutes()) return;
        for (String site : new ArrayList<String>(uncertain.keySet())) {
            List<String> keys = uncertain.remove(site);
            CloudWire.Route r = routes.route(site);
            boolean landed = r != null && (r.inCloud() || (r.state == CloudWire.RouteState.COMMITTED && r.device.equals(deviceId)));
            note("commit of " + site + " without an answer: " + (landed ? "it landed" : "it did not land"));
            session.cloudCommitAnswered(keys, landed);
            if (landed) {
                for (String key : keys) committed.put(key, site);
                if (r != null) afterRoute(r);
            } else {
                localUnfence(site, keys);
            }
        }
    }

    /** The page left the phone (committed, or the cloud took it): its base kept for the take-back, also on disk. */
    private void keepMirror(String key, CloudSyncState.Mirror m) {
        mirrors.put(key, m);
        mirrorStore.put(key, m);
    }

    private void fenceView(String key, WebView w, String why) {
        fencedViews.put(key, new java.lang.ref.WeakReference<WebView>(w));
        CloudFence.fence(w, true, why);
    }

    private void unfenceView(String key) {
        java.lang.ref.WeakReference<WebView> ref = fencedViews.remove(key);
        WebView w = ref != null ? ref.get() : null;
        socketFenced.remove(key);
        if (w != null) CloudFence.fence(w, false, null);
    }

    /** Worker: the site is the phone's again: its fenced pages resume (nothing reloads). */
    private void localUnfence(String site) {
        localUnfence(site, null);
    }

    private void localUnfence(String site, List<String> alsoKeys) {
        List<String> keys = new ArrayList<String>();
        for (Map.Entry<String, String> e : new ArrayList<Map.Entry<String, String>>(committed.entrySet())) {
            if (site.equals(e.getValue())) keys.add(e.getKey());
        }
        if (alsoKeys != null) {
            for (AgentSession.CloudFacts f : session.cloudFacts()) {
                if (alsoKeys.contains(f.key) && site.equals(siteOf(f)) && !keys.contains(f.key)) keys.add(f.key);
            }
        }
        if (keys.isEmpty()) return;
        for (String key : keys) {
            committed.remove(key);
            unfenceView(key);
        }
        session.cloudUnfence(keys);
        unfences++;
        note("un-fenced on the phone: " + site + " " + keys);
    }

    /** Worker: {@code POST /v2/cloud/unfence} for a site this device committed (back within the minimum, or no need yet). */
    void unfence(String site) {
        byte[] body = CloudWire.unfenceRequest(deviceId, Collections.singletonList(site)).toString().getBytes(StandardCharsets.UTF_8);
        PluginTransport.Response r = transport.request("POST", CloudWire.UNFENCE, body, 10_000);
        if (r == null || r.status >= 300) {
            note("unfence " + site + ": " + (r == null ? "no answer" : r.status));
            return;
        }
        List<CloudWire.Route> list = CloudWire.decodeRoutes(r.text());
        boolean mentioned = false;
        for (CloudWire.Route route : list) {
            if (!route.site.equals(site)) continue;
            mentioned = true;
            routes.apply(route);
            afterRoute(route);
        }
        if (!mentioned) {
            routes.remove(site);
            localUnfence(site);
        }
        session.cloudChanged();
    }

    // MARK: Open → phone

    /** Relay came to the front (LaunchActivity.onResume). */
    void onForeground() {
        backgroundSince = -1;
        CloudSync s = sync;
        if (s != null) {
            s.setAppState("active");
            s.reconnectNow();
        }
        RelayAgentNotifications.cancelCloud();
        run("foreground", new Runnable() {
            @Override
            public void run() {
                endedInBackground.clear();
                if (!isOn()) return;
                // Read the routes before a page of a held site loads (the lease waits for them).
                fetchRoutes();
                long wall = System.currentTimeMillis();
                for (CloudWire.Route r : routes.all()) {
                    CloudPolicy.ReturnAction a = CloudPolicy.returnAction(r, deviceId, wall, false);
                    note("open: " + r.site + " " + r.state.wire() + " → " + a);
                    if (a.kind == CloudPolicy.ReturnKind.UNFENCE) unfence(r.site);
                    else if (a.kind == CloudPolicy.ReturnKind.BRING_BACK) bringBack(r.site, a.reason);
                }
            }
        });
    }

    void onBackground() {
        backgroundSince = SystemClock.elapsedRealtime();
        CloudSync s = sync;
        if (s != null) s.setAppState("background");
    }

    void onConnected() {
        run("connected", new Runnable() {
            @Override
            public void run() {
                if (isOn()) fetchRoutes(); // also pushes the consent mirror again if it is not acknowledged
            }
        });
    }

    // MARK: Bring back

    /** Worker: {@code POST /v2/cloud/bringback}; the pages come back when the route is the phone's again. */
    void bringBack(final String site, String reason) {
        if (bringing.contains(site)) return;
        CloudWire.Route current = routes.route(site);
        if (current != null && current.inCloud() && !current.tasks.isEmpty()) rememberAway(current);
        bringing.add(site);
        bringBacks++;
        byte[] body = CloudWire.bringBackRequest(deviceId, site, reason).toString().getBytes(StandardCharsets.UTF_8);
        PluginTransport.Response r = transport.request("POST", CloudWire.BRING_BACK, body, 15_000);
        if (r == null || r.status >= 300) {
            note("bring back " + site + " (" + reason + "): " + (r == null ? "no answer" : r.status + " " + r.text()));
            bringing.remove(site);
            return;
        }
        note("bring back " + site + " (" + reason + ") asked");
        CloudWire.Route route = CloudWire.decodeRouteEnvelope(r.json());
        if (route != null) routes.apply(route);
        if (route != null && route.heldBy(deviceId)) {
            finishBringBack(site);
            return;
        }
        // The end comes as a cloud_route event; poll too (an event lost while the socket reconnected).
        final long until = SystemClock.elapsedRealtime() + BRING_BACK_WAIT_MS;
        worker.schedule(new Runnable() {
            @Override
            public void run() {
                if (!bringing.contains(site) || stopped) return;
                fetchRoutes();
                if (!bringing.contains(site)) return;
                if (routes.route(site) == null) {
                    finishBringBack(site);
                } else if (SystemClock.elapsedRealtime() > until) {
                    note("bring back " + site + ": the route did not come back in " + (BRING_BACK_WAIT_MS / 1000) + " s");
                    bringing.remove(site);
                } else {
                    worker.schedule(this, 2_000, TimeUnit.MILLISECONDS);
                }
            }
        }, 2_000, TimeUnit.MILLISECONDS);
    }

    /** Worker: the route is the phone's: each task's page is made through the cap, and the mailbox applied into it. */
    private void finishBringBack(String site) {
        finishBringBack(site, false);
    }

    /**
     * {@code requireMailbox}: a site found back on the phone at launch (it may have gone to another of the person's
     * devices, which took the mailbox): without a mailbox nothing is made here.
     */
    private void finishBringBack(String site, boolean requireMailbox) {
        finishBringBack(site, requireMailbox, null);
    }

    /**
     * {@code pendingRoute}: a {@code pending_takeback} this device just adopted (null otherwise). Its tasks are exactly
     * the ones reopened (CloudPolicy.tasksToReopen): a task that ended in the cloud is not made again from this
     * device's memory of the commit or from the mailbox (it would hold the site on the phone with nobody to close it).
     */
    private void finishBringBack(String site, boolean requireMailbox, CloudWire.Route pendingRoute) {
        if (!bringing.contains(site)) return;
        boolean pending = pendingRoute != null;
        CloudWire.Route was = cloudRoutes.get(site);
        // The tasks exist at once with their restore gate up, before the mailbox is read: a command arriving now waits
        // for its page and state instead of finding none.
        List<String> prepared = new ArrayList<String>();
        for (CloudWire.RouteTask t : CloudPolicy.tasksToReopen(pendingRoute, was, null)) {
            if (session.cloudHasLivePage(t.key())) continue;
            session.cloudPrepare(t.bot, t.task, t.title, t.botName, t.channel);
            prepared.add(t.key());
        }
        CloudSync s = ensureSync();
        CloudSync.MailboxResult read = s.mailbox(site);
        for (int i = 0; i < 2 && read.failed() && !stopped; i++) {
            sleep(3_000);
            read = s.mailbox(site);
        }
        bringing.remove(site);
        if (read.failed()) {
            // A failure is not "no mailbox": the site stays away and is taken back on a later routes read.
            note("take back " + site + ": the mailbox could not be read (" + read.failure + "); kept for a later try");
            for (String key : prepared) session.cloudRestoring(key, false);
            if (was != null && !was.tasks.isEmpty()) rememberAway(was);
            return;
        }
        CloudWire.Mailbox mailbox = read.mailbox;
        if (mailbox == null && requireMailbox) {
            note("take back " + site + ": no mailbox for this device; nothing to restore");
            for (String key : prepared) session.cloudRestoring(key, false);
            forgetAway(site);
            return;
        }
        List<CloudWire.RouteTask> tasks = CloudPolicy.tasksToReopen(pendingRoute, was, mailbox);
        List<CloudWire.Mailbox.Page> ended = CloudPolicy.endedPages(tasks, mailbox);
        Set<String> reopening = new HashSet<String>();
        for (CloudWire.RouteTask t : tasks) reopening.add(t.key());
        for (String key : prepared) {
            // Gated before the mailbox was read, then not reopened (the mailbox marks it ended): its gate goes, and so does
            // the task.
            if (!reopening.contains(key)) session.cloudRestoring(key, false);
        }
        note("bring back " + site + ": " + tasks.size() + " task(s), mailbox " + (mailbox != null ? "epoch " + mailbox.epoch : "none")
                + (ended.isEmpty() ? "" : ", " + ended.size() + " ended in the cloud"));
        boolean allApplied = true;
        boolean missing = false;
        boolean keepAway = false;
        if (mailbox != null && tasks.isEmpty() && !ended.isEmpty()) {
            // Every task ended in the cloud: no page is reopened; the site's cookies and its origins' localStorage still
            // come back (a refresh token the cloud rotated must not stay used on the phone).
            CloudSyncState.Mirror mirror = null;
            Set<String> hosts = new HashSet<String>();
            for (CloudWire.Mailbox.Page p : ended) {
                String key = p.bot + "/" + p.task;
                CloudSyncState.Mirror m = mirrors.get(key);
                if (m == null) m = mirrorStore.get(key);
                if (m != null) {
                    if (mirror == null) mirror = m;
                    hosts.addAll(m.hosts);
                }
            }
            CloudSite.ImportFilter filter = new CloudSite.ImportFilter(Collections.singletonList(site), hosts);
            CloudWebPage.Applied applied;
            try {
                applied = CloudWebPage.applyCookies(mailbox, mirror, filter);
            } catch (Throwable e) {
                applied = new CloudWebPage.Applied();
                applied.ok = false;
                Log.w(TAG, "[" + account + "] apply cookies", e);
            }
            if (!applied.ok) allApplied = false;
            // Their localStorage: from a document of each origin that runs no site script, in a short-lived WebView.
            List<String> origins = CloudPolicy.pagelessStorageOrigins(tasks, mailbox, filter);
            int written = 0;
            if (!origins.isEmpty()) {
                try {
                    written = CloudWebPage.writeLocalStorageWithoutPage(ApplicationLoader.applicationContext, mailbox, origins, mirror, PAGELESS_WRITE_MS);
                } catch (Throwable e) {
                    written = -1;
                    Log.w(TAG, "[" + account + "] pageless storage", e);
                }
            }
            Integer before = pagelessTries.get(site);
            int tries = (before != null ? before : 0) + 1;
            CloudPolicy.PagelessOutcome outcome = CloudPolicy.pagelessOutcome(written, origins.size(), tries);
            String storage = "storage of " + Math.max(written, 0) + "/" + origins.size() + " origin(s)" + (backgroundSince >= 0 ? " (in the background)" : "");
            if (outcome == CloudPolicy.PagelessOutcome.RETRY) {
                // The mailbox and the site's memory stay: a later routes read (Relay in front) tries the write again.
                pagelessTries.put(site, tries);
                allApplied = false;
                keepAway = true;
                CloudWire.Route memory = was != null ? was : pendingRoute;
                if (memory != null) {
                    CloudWire.Route none = CloudWire.Route.decode(memory.encode());
                    none.tasks.clear();
                    rememberAway(none);
                }
                note("bring back " + site + ": the ended tasks' cookies: " + applied.cookiesSet + " set, " + applied.cookiesDeleted + " deleted; "
                        + storage + "; kept for another try (" + tries + "/" + CloudPolicy.PAGELESS_TRIES + ")");
            } else {
                pagelessTries.remove(site);
                note("bring back " + site + ": the ended tasks' cookies: " + applied.cookiesSet + " set, " + applied.cookiesDeleted + " deleted; "
                        + storage + (outcome == CloudPolicy.PagelessOutcome.GIVE_UP ? "; given up after " + tries + " tries (cookies only)" : ""));
            }
        }
        for (CloudWire.RouteTask t : tasks) {
            String key = t.key();
            CloudWire.Mailbox.Page page = mailbox != null ? mailbox.page(t.bot, t.task) : null;
            String url = page != null && page.url != null ? page.url : t.url;
            if (mailbox == null && session.cloudHasLivePage(key)) {
                // The page never left (a refused takeover, a Bring back of a site the cloud had not taken): it stays as
                // it is, never reloaded; the hand-over card still shows.
                note("bring back " + key + ": the page is here already; kept" + (pending ? " (adopted)" : ""));
                session.cloudRestoring(key, false);
                if (t.handover != null && t.handover.id != null && !t.handover.id.isEmpty()) {
                    session.cloudHandOver(key, t.handover.id, t.botName, t.channel, t.handover.message);
                }
                continue;
            }
            AgentHost.BrowserPage opened = null;
            String[] why = new String[1];
            // Through the cap: evict an idle page, or wait as a new page (here at most a minute).
            long until = SystemClock.elapsedRealtime() + 60_000;
            while (opened == null && !stopped) {
                opened = session.cloudAdopt(t.bot, t.task, t.title, t.botName, t.channel, "about:blank", why);
                if (opened != null || SystemClock.elapsedRealtime() > until || (why[0] != null && !why[0].startsWith("busy"))) break;
                note("bring back " + key + ": " + why[0] + "; waiting");
                sleep(5_000);
            }
            if (opened == null) {
                note("bring back " + key + ": no page (" + why[0] + ")");
                missing = true;
                continue;
            }
            final AgentHost.BrowserPage p = opened;
            WebView w = null;
            for (int i = 0; i < 30 && w == null; i++) {
                w = RelayMain.call(new Callable<WebView>() {
                    @Override
                    public WebView call() {
                        return webViewOf(p);
                    }
                }, null);
                if (w == null) sleep(100);
            }
            if (w == null) {
                note("bring back " + key + ": the page has no web view");
                session.cloudRestoring(key, false);
                missing = true;
                continue;
            }
            CloudSyncState.Mirror mirror = mirrors.get(key);
            if (mirror == null) mirror = mirrorStore.get(key); // after a process death
            if (mailbox != null) {
                // Only the route's site and the hosts the phone named for the page (its redirect hosts).
                Set<String> hosts = new HashSet<String>();
                if (mirror != null) hosts.addAll(mirror.hosts);
                CloudSite.ImportFilter filter = new CloudSite.ImportFilter(Collections.singletonList(site), hosts);
                CloudWebPage.Applied applied;
                try {
                    applied = CloudWebPage.apply(mailbox, page, mirror, filter, w);
                } catch (Throwable e) {
                    applied = new CloudWebPage.Applied();
                    applied.ok = false;
                    Log.w(TAG, "[" + account + "] apply", e);
                }
                if (!applied.ok) allApplied = false;
                note("bring back " + key + ": " + applied.summary() + (applied.ok ? "" : " (not all written)"));
                if (applied.ok) {
                    mirrors.remove(key);
                    mirrorStore.remove(key);
                }
            } else if (url != null && CloudSite.httpHost(url) != null) {
                final WebView view = w;
                final String target = url;
                RelayMain.post(new Runnable() {
                    @Override
                    public void run() {
                        view.loadUrl(target);
                    }
                });
                note("bring back " + key + ": no mailbox; reopened at its address");
            }
            session.cloudRestoring(key, false); // its commands run now
            if (t.handover != null && t.handover.id != null && !t.handover.id.isEmpty()) {
                // A hand-over still open in the cloud: its card on the restored page; Done / I can't / Stop end it.
                boolean shown = session.cloudHandOver(key, t.handover.id, t.botName, t.channel, t.handover.message);
                note("bring back " + key + ": the bot's hand-over from the cloud " + (shown ? "shown" : "not shown (no page)"));
            }
        }
        if (allApplied) {
            // The ended tasks' merge bases are done with.
            for (CloudWire.Mailbox.Page p : ended) {
                mirrors.remove(p.bot + "/" + p.task);
                mirrorStore.remove(p.bot + "/" + p.task);
            }
        }
        // Acknowledged only after every page took it (else the mailbox stays for the next take-back, kept 30 days).
        if (mailbox != null && allApplied && !missing) s.ackMailbox(site, mailbox.epoch);
        else if (mailbox != null) note("bring back " + site + ": the mailbox is kept (" + (missing ? "a page could not be made" : "not all written") + ")");
        if (!missing && !keepAway) forgetAway(site);
        session.cloudChanged();
    }

    /** A remote task's Stop: {@code POST /v2/cloud/stop}. Worker. */
    void stopTask(String key) {
        CloudRoutes.RemoteTask t = routes.remoteTask(key);
        if (t == null) return;
        byte[] body = CloudWire.stopRequest(t.bot, t.task).toString().getBytes(StandardCharsets.UTF_8);
        PluginTransport.Response r = transport.request("POST", CloudWire.STOP, body, 15_000);
        note("stop " + key + ": " + (r == null ? "no answer" : String.valueOf(r.status)));
        session.cloudStopped(t.bot);
        fetchRoutes();
    }

    /** Keep on phone (per site): the setting, then the site comes back. Worker. */
    void keepOnPhone(String site) {
        List<String> keptSites = new ArrayList<String>(cache.settings.keptOnPhone);
        if (!keptSites.contains(site)) keptSites.add(site);
        putSettings(null, null, keptSites, null);
        CloudWire.Route r = routes.route(site);
        if (r != null && r.inCloud()) bringBack(site, "person");
        else if (r != null && r.state == CloudWire.RouteState.COMMITTED) unfence(site);
    }

    /** The last frame of a remote task's page (Watch), or null. Not on the main thread. */
    byte[] frame(String key) {
        CloudRoutes.RemoteTask t = routes.remoteTask(key);
        CloudSync s = sync;
        return t != null && s != null ? s.frame(t.site, t.bot, t.task) : null;
    }

    /** Any thread: runs {@code what} on this account's worker. */
    void later(String what, Runnable r) {
        run(what, r);
    }

    // MARK: CloudSync.Delegate

    @Override
    public void socketAction(final CloudPolicy.SocketAction action) {
        run("socket " + action, new Runnable() {
            @Override
            public void run() {
                List<AgentSession.CloudFacts> facts = session.cloudFacts();
                if (action == CloudPolicy.SocketAction.FENCE) {
                    // A synced page whose socket has been down 2 s pauses (finding 2), until the plugin says who holds it.
                    Map<String, Object[]> views = views(facts);
                    for (AgentSession.CloudFacts f : facts) {
                        Object[] v = views.get(f.key);
                        if (v == null || f.fenced || fencedViews.containsKey(f.key)) continue;
                        fenceView(f.key, (WebView) v[0], "socket");
                        socketFenced.add(f.key);
                    }
                    note("socket fence: " + socketFenced);
                } else if (action == CloudPolicy.SocketAction.CHECK_ROUTES) {
                    boolean ok = fetchRoutes();
                    CloudSync s = sync;
                    if (!ok) {
                        if (s != null) s.socketRoutesChecked(false);
                        return;
                    }
                    for (String key : new ArrayList<String>(socketFenced)) {
                        String site = null;
                        for (AgentSession.CloudFacts f : facts) if (f.key.equals(key)) site = siteOf(f);
                        CloudWire.Route r = site != null ? routes.route(site) : null;
                        if (r == null || r.heldBy(deviceId)) unfenceView(key);
                    }
                    note("socket fence: the plugin says the phone holds the rest; resumed");
                    if (s != null) s.socketRoutesChecked(true);
                }
            }
        });
    }

    @Override
    public void socketBack() {
        run("socket back", new Runnable() {
            @Override
            public void run() {
                // Not before the plugin says who holds each site (the cloud may have taken one while the socket was down).
                if (!fetchRoutes()) {
                    note("socket back: the routes could not be read; the fences stay until they can");
                    CloudSync s = sync;
                    if (s != null) s.socketRoutesChecked(false);
                    return;
                }
                List<AgentSession.CloudFacts> facts = session.cloudFacts();
                for (String key : new ArrayList<String>(socketFenced)) {
                    if (committed.containsKey(key)) continue;
                    String site = null;
                    for (AgentSession.CloudFacts f : facts) if (f.key.equals(key)) site = siteOf(f);
                    CloudWire.Route r = site != null ? routes.route(site) : null;
                    if (r == null || r.heldBy(deviceId)) unfenceView(key);
                }
                note("socket back: fences lifted where the phone holds the site");
            }
        });
    }

    @Override
    public void overBudget(String page, String reason) {
        if (reason != null) kept.put(page, reason);
        else kept.remove(page);
    }

    @Override
    public void notAllowed(String why) {
        note("ticket refused: " + why);
        run("not allowed", new Runnable() {
            @Override
            public void run() {
                refreshSettings();
            }
        });
    }

    // MARK: The lease (the person's browser)

    static final String USE_HERE_SCHEME = "relaycloud";

    /** A lease page served: its Use here acts only with this token, in this WebView, while it shows this page. */
    static final class Lease {
        final String token;
        final String site;
        final String url;
        final java.lang.ref.WeakReference<WebView> view;
        final int account;
        final long until;

        Lease(String token, String site, String url, WebView view, int account) {
            this.token = token;
            this.site = site;
            this.url = url;
            this.view = new java.lang.ref.WeakReference<WebView>(view);
            this.account = account;
            this.until = SystemClock.elapsedRealtime() + 30 * 60_000L;
        }
    }

    private static final Map<String, Lease> LEASES = new java.util.concurrent.ConcurrentHashMap<String, Lease>();

    /**
     * {@code shouldInterceptRequest} (a WebView thread), main frame: a site held elsewhere (the cloud, or another
     * device) waits. The person's browser gets a strip "&lt;bot&gt; is using &lt;site&gt; in the cloud · Use here" instead of
     * the site (Use here brings it back, then loads the address); an agent's task page gets the strip without Use here
     * (finding: agent pages skipped the lease; a bot never brings a site back by a click). Null: load as usual.
     */
    static WebResourceResponse leaseFor(WebView view, String url, boolean agentPage) {
        RelayCloudHandoff c = of(UserConfig.selectedAccount);
        if (c == null || !c.isOn()) return null;
        String site = CloudSite.siteOfUrl(url);
        if (site == null) return null;
        // At launch the routes are read before a page of a held site loads.
        if (!c.routes.isLoaded()) c.routes.awaitLoaded(2_000);
        CloudWire.Route r = c.routes.lease(site, c.deviceId);
        if (r == null) return null;
        String bot = r.tasks.isEmpty() || r.tasks.get(0).botName.isEmpty() ? "An agent" : r.tasks.get(0).botName;
        String token = null;
        if (!agentPage) {
            for (java.util.Iterator<Lease> it = LEASES.values().iterator(); it.hasNext(); ) {
                Lease l = it.next();
                if (SystemClock.elapsedRealtime() > l.until || l.view.get() == null || l.view.get() == view) it.remove();
            }
            token = CloudScripts.randomName().substring(4) + CloudScripts.randomName().substring(4);
            LEASES.put(token, new Lease(token, site, url, view, c.account));
        }
        c.note((agentPage ? "agent page" : "person's browser") + " on " + site + ": held elsewhere (" + r.state.wire() + "), the lease page");
        String html = RelayCloudUi.leaseHtml(bot, site, url, token);
        Map<String, String> headers = new HashMap<String, String>();
        headers.put("Cache-Control", "no-store");
        return new WebResourceResponse("text/html", "utf-8", 200, "OK", headers, new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * {@code relaycloud://use-here?t=<token>} from the lease page (main thread): acts only with a token this device served,
     * in the WebView it was served to, while that WebView still shows the lease page, with the feature on; the address
     * loaded after is the lease's own (http(s), the site's). Anything else is ignored: no page can force a Bring back,
     * an un-fence or a load ({@code javascript:} included).
     */
    static void useHere(final WebView view, String link) {
        android.net.Uri u = android.net.Uri.parse(link);
        String token = u.getQueryParameter("t");
        final Lease lease = token != null ? LEASES.get(token) : null;
        if (lease == null || lease.view.get() != view || SystemClock.elapsedRealtime() > lease.until) {
            Log.w(TAG, "use here: no lease of this page (ignored)");
            return;
        }
        if (view == null || lease.url == null || !lease.url.equals(view.getUrl())) {
            Log.w(TAG, "use here: the page is not the lease page any more (ignored)");
            return;
        }
        final RelayCloudHandoff c = of(lease.account);
        String scheme = android.net.Uri.parse(lease.url).getScheme();
        if (c == null || !c.isOn() || scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))
                || !lease.site.equals(CloudSite.siteOfUrl(lease.url))) {
            Log.w(TAG, "use here: refused");
            return;
        }
        LEASES.remove(lease.token);
        final String site = lease.site;
        final String url = lease.url;
        c.run("use here", new Runnable() {
            @Override
            public void run() {
                CloudWire.Route r = c.routes.route(site);
                if (r != null && r.state == CloudWire.RouteState.COMMITTED && (r.device.isEmpty() || r.device.equals(c.deviceId))) c.unfence(site);
                else if (r != null) c.bringBack(site, "person");
            }
        });
        // The wait is off the worker: the route events that end it are applied there.
        final java.lang.ref.WeakReference<WebView> ref = new java.lang.ref.WeakReference<WebView>(view);
        Thread waiter = new Thread(new Runnable() {
            @Override
            public void run() {
                long until = SystemClock.elapsedRealtime() + BRING_BACK_WAIT_MS;
                sleep(500);
                while (c.routes.lease(site, c.deviceId) != null && SystemClock.elapsedRealtime() < until && !c.stopped) sleep(1_000);
                RelayMain.post(new Runnable() {
                    @Override
                    public void run() {
                        WebView w = ref.get();
                        if (w != null) w.loadUrl(url);
                    }
                });
            }
        }, "relay-cloud-use-here");
        waiter.setDaemon(true);
        waiter.start();
    }

    // MARK: Hooks (static)

    /** The keep-awake's holds changed (the service may have stopped): every account checks its pages now. */
    static void poke() {
        for (final RelayCloudHandoff c : all()) {
            if (c == null || !c.pokePending.compareAndSet(false, true)) continue;
            c.run("poke", new Runnable() {
                @Override
                public void run() {
                    c.pokePending.set(false);
                    c.check();
                }
            });
        }
    }

    // MARK: Debug (RelayAgentDebug)

    JsonObject debugState() {
        final JsonObject o = new JsonObject();
        o.addProperty("on", isOn());
        o.add("settings", CloudJson.parseObject(cache.encode()));
        o.addProperty("status", statusLine());
        o.addProperty("deviceId", deviceId);
        o.addProperty("foreground", backgroundSince < 0);
        JsonArray rs = new JsonArray();
        for (CloudWire.Route r : routes.all()) {
            JsonObject j = new JsonObject();
            j.addProperty("site", r.site);
            j.addProperty("state", r.state.wire());
            j.addProperty("device", r.device);
            j.addProperty("epoch", r.epoch);
            j.addProperty("tasks", r.tasks.size());
            rs.add(j);
        }
        o.add("routes", rs);
        o.addProperty("routesLoaded", routes.isLoaded());
        JsonArray remote = new JsonArray();
        for (CloudRoutes.RemoteTask t : routes.remoteTasks()) remote.add(t.key + " " + t.site + " " + t.state.wire());
        o.add("remoteTasks", remote);
        JsonObject inner = call(new Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                JsonObject x = new JsonObject();
                JsonObject c = new JsonObject();
                for (Map.Entry<String, String> e : committed.entrySet()) c.addProperty(e.getKey(), e.getValue());
                x.add("committed", c);
                x.add("fenced", CloudJson.array(fencedViews.keySet()));
                x.add("socketFenced", CloudJson.array(socketFenced));
                x.add("bringing", CloudJson.array(bringing));
                JsonObject k = new JsonObject();
                for (Map.Entry<String, String> e : kept.entrySet()) k.addProperty(e.getKey(), e.getValue());
                x.add("kept", k);
                x.add("heldLast", CloudJson.array(heldLast));
                x.add("endedInBackground", CloudJson.array(endedInBackground));
                x.add("mirrorsOnDisk", CloudJson.array(mirrorStore.keys()));
                x.add("away", CloudJson.array(cloudRoutes.keySet()));
                x.add("allowedBotsSent", allowedBotsSent != null ? CloudJson.array(allowedBotsSent) : new JsonArray());
                x.add("continueTasksSent", continueTasksSent != null ? CloudJson.array(continueTasksSent) : new JsonArray());
                x.add("trustedBotsSent", trustedBotsSent != null ? CloudJson.array(trustedBotsSent) : new JsonArray());
                x.add("uncertainCommits", CloudJson.array(uncertain.keySet()));
                x.addProperty("commits", commits);
                x.addProperty("bringBacks", bringBacks);
                x.addProperty("unfences", unfences);
                return x;
            }
        });
        if (inner != null) for (Map.Entry<String, com.google.gson.JsonElement> e : inner.entrySet()) o.add(e.getKey(), e.getValue());
        o.add("fences", CloudJson.array(CloudFence.describe()));
        o.addProperty("blockedRequests", CloudFence.blockedCount());
        CloudSync s = sync;
        if (s != null) o.add("sync", s.debugState());
        synchronized (log) {
            o.add("log", CloudJson.array(new ArrayList<String>(log.subList(Math.max(0, log.size() - 40), log.size()))));
        }
        return o;
    }

    /** {@code cloud-commit}: commits every committable page now, whatever the foreground (the device trial's trigger). */
    String debugCommit() {
        String r = call(new Callable<String>() {
            @Override
            public String call() {
                if (!isOn()) return "off";
                List<AgentSession.CloudFacts> facts = session.cloudFacts();
                Map<String, Object[]> views = views(facts);
                StringBuilder keptWhy = new StringBuilder();
                List<CloudPolicy.SiteTask> siteTasks = new ArrayList<CloudPolicy.SiteTask>();
                for (AgentSession.CloudFacts f : facts) {
                    Object[] v = views.get(f.key);
                    if (v != null && v[1] != null) f.url = (String) v[1];
                    if (!f.livePage || f.appPage) continue;
                    String why = v != null ? CloudPolicy.keptReason(pageFacts(f), System.currentTimeMillis()) : "no page view";
                    if (why != null) keptWhy.append(f.key).append(": ").append(why).append("; ");
                    siteTasks.add(new CloudPolicy.SiteTask(f.key, siteOf(f), why, "debug", f.fenced || committed.containsKey(f.key)));
                }
                // The same per-site rule as the real commit (one holder per site).
                Map<String, List<AgentSession.CloudFacts>> sites = group(CloudPolicy.sitesToCommit(siteTasks), facts);
                if (sites.isEmpty()) return "nothing committable" + (keptWhy.length() > 0 ? " (" + keptWhy + ")" : "");
                commit(sites, "debug", views);
                return "committed " + sites.keySet();
            }
        });
        return r != null ? r : "timeout";
    }

    String debugBringBack(final String site) {
        String r = call(new Callable<String>() {
            @Override
            public String call() {
                if (site == null || site.isEmpty()) return "site= needed";
                CloudWire.Route route = routes.route(site);
                if (route == null) return "no route for " + site;
                if (route.state == CloudWire.RouteState.COMMITTED) {
                    unfence(site);
                    return "unfenced " + site;
                }
                bringBack(site, "person");
                return "bringing back " + site;
            }
        });
        return r != null ? r : "timeout";
    }

    /** {@code cloud-forget-refused}: the 24-hour refusal memory is cleared for every site (the lab's cases share one). */
    String debugForgetRefused() {
        refusals.clear();
        kv.put(KV_REFUSALS, refusals.encode(System.currentTimeMillis()));
        for (java.util.Iterator<Map.Entry<String, String>> it = kept.entrySet().iterator(); it.hasNext(); ) {
            if (it.next().getValue().contains("wouldn't continue")) it.remove();
        }
        note("refusals forgotten");
        return "forgotten";
    }

    /** {@code cloud-fence on=1|0}: fences (or lets go of) every followed page locally, without the plugin. */
    String debugFence(final boolean on) {
        String r = call(new Callable<String>() {
            @Override
            public String call() {
                List<AgentSession.CloudFacts> facts = session.cloudFacts();
                Map<String, Object[]> views = views(facts);
                int n = 0;
                for (AgentSession.CloudFacts f : facts) {
                    Object[] v = views.get(f.key);
                    if (v == null) continue;
                    if (on) fenceView(f.key, (WebView) v[0], "debug");
                    else unfenceView(f.key);
                    n++;
                }
                return (on ? "fenced " : "unfenced ") + n;
            }
        });
        return r != null ? r : "timeout";
    }

    /** Runs {@code body} on the worker and waits (debug; never on the worker). */
    private <T> T call(Callable<T> body) {
        try {
            return worker.submit(body).get(90, TimeUnit.SECONDS);
        } catch (Exception e) {
            Log.w(TAG, "[" + account + "] call", e);
            return null;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
