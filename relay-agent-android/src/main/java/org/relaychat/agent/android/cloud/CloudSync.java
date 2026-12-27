package org.relaychat.agent.android.cloud;

import android.os.SystemClock;
import android.util.Log;
import android.webkit.WebView;

import com.google.gson.JsonObject;

import org.relaychat.agent.cloud.CloudJson;
import org.relaychat.agent.cloud.CloudPolicy;
import org.relaychat.agent.cloud.CloudSyncState;
import org.relaychat.agent.cloud.CloudWire;
import org.relaychat.agent.wire.PluginTransport;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * The device's one WebSocket per account to the cloud service (docs relay-cloud-wire.md, "Device ↔ service"; iOS
 * {@code CloudSync}), with the plugin's ticket and its renewal at 8 minutes; the task pages' deltas (every 2 s a poll:
 * the cookie jar, the hooks' counts, then storage when they changed; IndexedDB and Cache Storage when the hooks saw
 * them change) with their byte budgets; the heartbeat every 1 s on its own thread; the socket fence's clock (2 s down);
 * and the service's HTTP side (mailbox, frames) with the ticket header.
 *
 * <p>Threads: all state on one thread ({@code relay-cloud}); page reads on {@code relay-cloud-read} (they wait for the
 * page); the heartbeat on {@code relay-cloud-hb}. Unlike iOS the socket stays up while Relay is in the background:
 * Android's foreground service keeps a working page running there, and its state keeps changing.
 */
public final class CloudSync {
    private static final String TAG = "RelayCloud";

    public interface Delegate {
        /** The socket fence: {@code FENCE} the synced pages, or {@code CHECK_ROUTES} (answer {@link #socketRoutesChecked}). */
        void socketAction(CloudPolicy.SocketAction action);

        /** The socket is back after a fence: the fenced pages may resume. */
        void socketBack();

        /** A page went over (or back under, {@code reason} null) its budget. */
        void overBudget(String page, String reason);

        /** The plugin refused a ticket (403): the feature is off for the person now. */
        void notAllowed(String why);
    }

    static final class Entry {
        final CloudSyncState.PageSync sync;
        WeakReference<WebView> web;
        boolean reading;
        boolean dirty = true;
        boolean warmPaused;
        long permissionEpoch;
        java.util.Set<String> phoneOnly = java.util.Collections.emptySet();
        String confirmedRevision;
        CloudWire.Upload upload;
        int uploadBytes;
        long uploadPermission;
        long uploadExpires;
        long lastPoll = -1;
        long notBefore = -1;
        final List<CountDownLatch> ackWaiters = new ArrayList<CountDownLatch>();
        /** Its page is closing: its last state is being sent (flushBeforeClose); an unregister waits for it. */
        boolean closing;
        boolean unregisterAfterClose;

        Entry(String key, String site, WebView webView) {
            this.sync = new CloudSyncState.PageSync(key, site);
            this.web = new WeakReference<WebView>(webView);
        }
    }

    /** Bytes confirmed for a page of a single, fenced return. */
    public interface UploadProgress {
        void confirmed(String key, String token, int received, int total);
    }

    public volatile UploadProgress uploadProgress;

    public final String deviceId;
    private final PluginTransport plugin;
    private final Delegate delegate;
    private final ScheduledExecutorService state;
    private final ExecutorService reads;
    private final ScheduledExecutorService heartbeat;
    private final OkHttpClient http;

    // State thread.
    private final Map<String, Entry> pages = new HashMap<String, Entry>();
    private final CloudSyncState.ReturnWindow returns = new CloudSyncState.ReturnWindow();
    private final CloudSyncState.ReturnStores returnStores = new CloudSyncState.ReturnStores();

    public boolean reserveReturn(List<String> keys, String token) {
        return returns.reserve(keys, token);
    }

    /**
     * The return of {@code keys} is over. Until then warm sync stays off, so the mirror (the base of the take-back's merge)
     * keeps describing the uploaded copy. A page that stays here is synced again in full: the service keeps no base from a
     * return. Any thread.
     */
    public void releaseReturn(final List<String> keys, String token) {
        returns.release(keys, token);
        post(new Runnable() {
            @Override
            public void run() {
                for (String key : keys) {
                    returnStores.drop(key);
                    Entry e = pages.get(key);
                    if (e == null) continue;
                    e.confirmedRevision = null;
                    e.sync.needFull();
                    e.dirty = true;
                }
            }
        });
    }
    /** A stop asked while a page's last state was on its way (flushBeforeClose). */
    private boolean stopAfterClose;
    private boolean wanted;
    private volatile WebSocket socket;
    private volatile boolean connected;
    private boolean connecting;
    private boolean renewing;
    private long socketDownSince = -1;
    private boolean fencedBySocket;
    private boolean routesChecked;
    private long reconnectAt = -1;
    private long reconnectDelay = 500;
    private volatile CloudWire.Ticket ticket;
    private volatile long ticketGeneration;
    private volatile String appState = "active";
    private final List<String> log = new ArrayList<String>();
    /** How long an acknowledgement is waited for before the next sync is a full one. */
    public long ackTimeoutMs = 3_000;
    private int heartbeats;

    public CloudSync(String deviceId, PluginTransport plugin, Delegate delegate, String name) {
        this.deviceId = deviceId;
        this.plugin = plugin;
        this.delegate = delegate;
        this.state = Executors.newSingleThreadScheduledExecutor(factory("relay-cloud-" + name));
        this.reads = Executors.newCachedThreadPool(factory("relay-cloud-read-" + name));
        this.heartbeat = Executors.newSingleThreadScheduledExecutor(factory("relay-cloud-hb-" + name));
        // No redirects: the ticket never crosses to another host.
        this.http = new OkHttpClient.Builder().pingInterval(15, TimeUnit.SECONDS).connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS).followRedirects(false).followSslRedirects(false).build();
        state.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                try {
                    tick();
                } catch (Throwable t) {
                    Log.w(TAG, "cloud tick", t);
                }
            }
        }, 500, 500, TimeUnit.MILLISECONDS);
        heartbeat.scheduleAtFixedRate(new Runnable() {
            @Override
            public void run() {
                WebSocket s = socket;
                if (s != null && connected) {
                    s.send(CloudWire.heartbeat(appState));
                    heartbeats++;
                }
            }
        }, 1_000, 1_000, TimeUnit.MILLISECONDS);
    }

    private static ThreadFactory factory(final String name) {
        return new ThreadFactory() {
            private int n;

            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, name + "-" + (++n));
                t.setDaemon(true);
                return t;
            }
        };
    }

    private void post(Runnable r) {
        try {
            state.execute(r);
        } catch (RuntimeException ignore) {
            // shut down
        }
    }

    private static long now() {
        return SystemClock.elapsedRealtime();
    }

    void note(String text) {
        String line = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(new Date()) + " " + text;
        synchronized (log) {
            log.add(line);
            while (log.size() > 120) log.remove(0);
        }
        Log.i(TAG, text);
    }

    // MARK: Lifecycle

    /** Wants the socket (the hand-off is on and a task page is live). Any thread. */
    public void start() {
        post(new Runnable() {
            @Override
            public void run() {
                stopAfterClose = false;
                if (wanted) return;
                wanted = true;
                reconnectAt = now();
                note("sync: wanted");
            }
        });
    }

    /** No page to sync (or the feature went off): the socket goes. Any thread. */
    public void stop() {
        post(new Runnable() {
            @Override
            public void run() {
                if (!wanted) return;
                for (Entry e : pages.values()) {
                    if (e.closing) {
                        // A closing page's last state is still on its way over the socket: stopped after it.
                        stopAfterClose = true;
                        return;
                    }
                }
                stopAfterClose = false;
                wanted = false;
                socketDownSince = -1;
                fencedBySocket = false;
                routesChecked = false;
                dropSocket("stopped");
                note("sync: not wanted");
            }
        });
    }

    /** The account went (logout): every thread ends. */
    public void shutdown() {
        stop();
        state.schedule(new Runnable() {
            @Override
            public void run() {
                state.shutdownNow();
                heartbeat.shutdownNow();
                reads.shutdownNow();
            }
        }, 500, TimeUnit.MILLISECONDS);
    }

    /** {@code active}, {@code inactive} or {@code background} (the heartbeat's state). */
    public void setAppState(String s) {
        appState = s;
    }

    public boolean isConnected() {
        return connected;
    }

    // MARK: Socket

    private void tick() {
        long now = now();
        if (wanted && socket == null && !connecting && reconnectAt >= 0 && now >= reconnectAt) connect();
        // Acknowledgements that never came: the next sync is a full one.
        for (Entry e : pages.values()) {
            if (e.sync.inFlight() && now - e.sync.pendingAt > (e.sync.pendingSnapshot == null ? ackTimeoutMs : Math.max(ackTimeoutMs, 15_000))) {
                note("sync: " + e.sync.key + " #" + e.sync.pendingSeq + " not acknowledged");
                e.sync.ackTimedOut();
                e.dirty = true;
                release(e);
            }
        }
        // The 2 s poll (WebView has no cookie observer).
        if (connected) {
            for (Entry e : pages.values()) {
                if (e.reading || e.sync.inFlight()) continue;
                if (e.warmPaused || (e.notBefore >= 0 && now < e.notBefore)) continue;
                if (e.dirty || e.lastPoll < 0 || now - e.lastPoll >= CloudPolicy.COOKIE_POLL_MS) read(e, false);
            }
        }
        // The socket fence.
        boolean synced = false;
        for (Entry e : pages.values()) if (e.sync.everSynced) synced = true;
        CloudPolicy.SocketAction a = CloudPolicy.socketAction(wanted ? socketDownSince : -1, now, synced, fencedBySocket, routesChecked);
        if (a == CloudPolicy.SocketAction.FENCE) {
            fencedBySocket = true;
            note("fence: the socket has been down " + CloudPolicy.SOCKET_DOWN_FENCE_MS + " ms");
            delegate.socketAction(a);
        } else if (a == CloudPolicy.SocketAction.CHECK_ROUTES) {
            routesChecked = true;
            delegate.socketAction(a);
        }
        // The ticket is renewed two minutes before it ends (the socket keeps the one it opened with).
        CloudWire.Ticket t = ticket;
        if (wanted && t != null && t.expiresAt > 0 && System.currentTimeMillis() >= t.renewAt() && !renewing) {
            renewing = true;
            reads.execute(new Runnable() {
                @Override
                public void run() {
                    fetchTicket();
                    post(new Runnable() {
                        @Override
                        public void run() {
                            renewing = false;
                        }
                    });
                }
            });
        }
    }

    private void connect() {
        connecting = true;
        final long generation = ticketGeneration;
        reads.execute(new Runnable() {
            @Override
            public void run() {
                final CloudWire.Ticket t = validTicket();
                post(new Runnable() {
                    @Override
                    public void run() {
                        connecting = false;
                        if (!wanted || socket != null) return;
                        if (ticketGeneration != generation) {
                            reconnectAt = now();
                            return;
                        }
                        if (t == null) {
                            socketFailed(null, "no ticket");
                            return;
                        }
                        open(t);
                    }
                });
            }
        });
    }

    private void open(CloudWire.Ticket t) {
        Request request;
        String url = t.socketUrl();
        if (url == null) {
            // https/wss only (ws on loopback for the dev services through adb reverse).
            socketFailed(null, "cleartext service url refused");
            return;
        }
        try {
            request = new Request.Builder().url(url).build();
        } catch (RuntimeException e) {
            socketFailed(null, "bad service url");
            return;
        }
        final WebSocket[] mine = new WebSocket[1];
        mine[0] = http.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(final WebSocket webSocket, Response response) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (socket != webSocket) return;
                        webSocket.send(CloudWire.hello(deviceId));
                        opened();
                    }
                });
            }

            @Override
            public void onMessage(WebSocket webSocket, final String text) {
                final CloudWire.Incoming m = CloudWire.Incoming.decode(text);
                if (m == null) return;
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (socket == webSocket) handle(m);
                    }
                });
            }

            @Override
            public void onClosed(final WebSocket webSocket, int code, final String reason) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        socketFailed(webSocket, "closed " + reason);
                    }
                });
            }

            @Override
            public void onFailure(final WebSocket webSocket, final Throwable t, Response response) {
                final int status = response != null ? response.code() : 0;
                post(new Runnable() {
                    @Override
                    public void run() {
                        if (status == 401 || status == 403) ticket = null; // a new ticket next time
                        socketFailed(webSocket, "failed" + (status > 0 ? " " + status : "") + ": " + t.getClass().getSimpleName());
                    }
                });
            }
        });
        socket = mine[0];
    }

    private void opened() {
        connected = true;
        reconnectDelay = 500;
        boolean wasFenced = fencedBySocket;
        socketDownSince = -1;
        fencedBySocket = false;
        routesChecked = false;
        // A new socket: the shadow may be the service's from before (or gone), so everything goes again in full.
        for (Entry e : pages.values()) {
            e.sync.needFull();
            e.dirty = true;
        }
        note("socket: open");
        if (wasFenced) delegate.socketBack();
    }

    private void socketFailed(WebSocket which, String reason) {
        if (which != null && which != socket) return;
        note("socket: " + reason);
        dropSocket(reason);
        if (wanted && socketDownSince < 0) socketDownSince = now();
        if (wanted) {
            reconnectAt = now() + reconnectDelay;
            reconnectDelay = Math.min(reconnectDelay * 2, 10_000);
        }
    }

    private void dropSocket(String why) {
        WebSocket s = socket;
        socket = null;
        connected = false;
        if (s != null) {
            try {
                s.close(1000, why.length() > 100 ? why.substring(0, 100) : why);
            } catch (RuntimeException ignore) {
            }
        }
        for (Entry e : pages.values()) {
            e.sync.socketDropped();
            release(e);
        }
    }

    /** Reconnects at once (Relay came to the front). */
    public void reconnectNow() {
        post(new Runnable() {
            @Override
            public void run() {
                reconnectDelay = 500;
                if (wanted && socket == null) reconnectAt = now();
            }
        });
    }

    private void handle(CloudWire.Incoming m) {
        Entry e = m.page != null ? pages.get(m.page) : null;
        if (e == null || !e.sync.site.equals(m.site) || (m.seq != null && m.seq != e.sync.pendingSeq)) return;
        if ("synced_part".equals(m.t)) {
            if (e.upload == null || !e.upload.acknowledge(m)) return;
            progress(e, e.upload.token, e.upload.received());
            if (e.warmPaused || e.uploadPermission != e.permissionEpoch || e.web.get() == null
                    || now() >= e.uploadExpires || socket == null || !socket.send(chunk(e.upload))) {
                e.sync.ackTimedOut();
                release(e);
                return;
            }
            e.sync.pendingAt = now();
        } else if ("synced".equals(m.t) && m.seq != null) {
            if (e.upload != null && !e.upload.last()) return;
            boolean accepted = e.sync.acked(m.seq, now(), m.returnSnapshot);
            if (accepted && m.returnSnapshot != null) progress(e, m.returnSnapshot, e.uploadBytes);
            if (accepted) e.notBefore = -1;
            release(e);
            if (accepted && m.returnSnapshot == null && e.dirty && !e.warmPaused && now() >= e.notBefore) read(e, false);
        } else if ("need_full".equals(m.t)) {
            e.sync.ackTimedOut();
            e.sync.needFull();
            e.dirty = true;
            release(e);
        } else if ("over_budget".equals(m.t)) {
            e.sync.ackTimedOut();
            e.sync.overBudgetFromService(m.detail);
            e.notBefore = now() + CloudSyncState.Budget.WINDOW_MS + 1_000;
            delegate.overBudget(e.sync.key, e.sync.overBudget);
            release(e);
        }
    }

    private static String chunk(CloudWire.Upload upload) {
        return upload.frame((bytes, offset, n) -> android.util.Base64.encodeToString(bytes, offset, n, android.util.Base64.NO_WRAP));
    }

    private void progress(Entry e, String token, int received) {
        UploadProgress callback = uploadProgress;
        if (callback != null) callback.confirmed(e.sync.key, token, received, e.uploadBytes);
    }

    private static void release(Entry e) {
        e.upload = null;
        e.uploadBytes = 0;
        for (CountDownLatch l : e.ackWaiters) l.countDown();
        e.ackWaiters.clear();
    }

    /** The plugin said the phone holds the fenced sites ({@code resume}), or could not be asked. Any thread. */
    public void socketRoutesChecked(final boolean resume) {
        post(new Runnable() {
            @Override
            public void run() {
                if (resume) {
                    fencedBySocket = false;
                    routesChecked = true;
                } else {
                    routesChecked = false; // asked again on the next tick
                }
            }
        });
    }

    /** The socket has been down past the fence's 2 s (the Settings status line's "unreachable"). */
    public boolean unreachable() {
        long down = socketDownSince;
        return down >= 0 && now() - down >= CloudPolicy.SOCKET_DOWN_FENCE_MS;
    }

    // MARK: Ticket and the service's HTTP side

    /** A tier change moves the next page sync to another service, even within a ticket's lifetime. */
    public synchronized void tierChanged() {
        ticketGeneration++;
        ticket = null;
        post(new Runnable() {
            @Override
            public void run() {
                dropSocket("tier changed");
                reconnectDelay = 500;
                if (wanted) {
                    if (socketDownSince < 0) socketDownSince = now();
                    reconnectAt = now();
                }
            }
        });
    }

    /** {@code POST /v2/cloud/ticket}; null when refused or unreachable. Never on the state thread. */
    public CloudWire.Ticket fetchTicket() {
        long generation = ticketGeneration;
        byte[] body = CloudWire.ticketRequest(deviceId).toString().getBytes(StandardCharsets.UTF_8);
        PluginTransport.Response r = plugin.request("POST", CloudWire.TICKET, body, 15_000);
        if (r == null) return null;
        if (r.status == 403) {
            JsonObject o = r.json();
            delegate.notAllowed(CloudJson.str(o, "error", "cloud_not_allowed"));
            return null;
        }
        if (r.status != 200) return null;
        CloudWire.Ticket t = CloudWire.Ticket.decode(r.json());
        synchronized (this) {
            if (generation != ticketGeneration) return null;
            if (t != null) ticket = t;
        }
        return t;
    }

    public CloudWire.Ticket validTicket() {
        CloudWire.Ticket t = ticket;
        if (t != null && (t.expiresAt <= 0 || System.currentTimeMillis() < t.renewAt())) return t;
        return fetchTicket();
    }

    /** A request to the service with the ticket header ({@code body} null: GET). The status and bytes, or null. */
    public PluginTransport.Response service(String method, String path, byte[] body, int timeoutMs) {
        CloudWire.Ticket t = validTicket();
        if (t == null) return null;
        String url = t.serviceUrl(path);
        if (url == null) {
            note("service " + path + ": cleartext service url refused");
            return null;
        }
        try {
            OkHttpClient c = http.newBuilder().readTimeout(timeoutMs, TimeUnit.MILLISECONDS).build();
            Request.Builder b = new Request.Builder().url(url).header(CloudWire.TICKET_HEADER, t.ticket);
            if (body != null) b.method(method, RequestBody.create(body, MediaType.parse("application/json")));
            else b.get();
            try (Response r = c.newCall(b.build()).execute()) {
                return new PluginTransport.Response(r.code(), r.body() != null ? r.body().bytes() : new byte[0]);
            }
        } catch (Exception e) {
            note("service " + path + ": " + e.getClass().getSimpleName());
            return null;
        }
    }

    /** {@code GET /v1/mailbox/{site}}: {@link MailboxResult#mailbox}, none (404), or a failure (retry later). */
    public MailboxResult mailbox(String site) {
        PluginTransport.Response r = service("GET", CloudWire.mailboxPath(site), null, 30_000);
        if (r == null) return new MailboxResult(null, false, "no answer");
        if (r.status == 404) return new MailboxResult(null, true, null);
        if (r.status != 200) return new MailboxResult(null, false, "status " + r.status);
        return new MailboxResult(CloudWire.Mailbox.decode(r.text()), false, null);
    }

    /** A mailbox read: the bundle, or none ({@code none}: the service has no mailbox), or a failure ({@code failure}). */
    public static final class MailboxResult {
        public final CloudWire.Mailbox mailbox;
        public final boolean none;
        public final String failure;

        MailboxResult(CloudWire.Mailbox mailbox, boolean none, String failure) {
            this.mailbox = mailbox;
            this.none = none;
            this.failure = failure;
        }

        public boolean failed() {
            return mailbox == null && !none;
        }
    }

    public boolean ackMailbox(String site, long epoch) {
        PluginTransport.Response r = service("POST", CloudWire.mailboxAckPath(site), CloudWire.mailboxAck(epoch).toString().getBytes(StandardCharsets.UTF_8), 15_000);
        return r != null && r.status < 300;
    }

    /** The last frame (JPEG) of a task's page in the cloud, for Watch; null when none. */
    public byte[] frame(String site, String bot, String task) {
        PluginTransport.Response r = service("GET", CloudWire.framePath(site, bot, task), null, 15_000);
        return r != null && r.status == 200 && r.body.length > 0 ? r.body : null;
    }

    // MARK: Pages

    /** Starts following a task page ({@code <bot>/<task>}) of {@code site}. Any thread. */
    public void register(final String key, final String site, final WebView webView) {
        register(key, site, webView, false, java.util.Collections.emptySet());
    }

    public void register(final String key, final String site, final WebView webView, final boolean pauseWarm,
                         java.util.Collection<String> excluded) {
        final java.util.Set<String> phoneOnly = new java.util.HashSet<>(excluded);
        post(new Runnable() {
            @Override
            public void run() {
                Entry e = pages.get(key);
                boolean install = false;
                if (e == null) {
                    e = new Entry(key, site, webView);
                    pages.put(key, e);
                    note("page: " + key + " on " + site);
                    install = true;
                } else {
                    if (e.web.get() != webView) {
                        e.web = new WeakReference<WebView>(webView);
                        e.confirmedRevision = null;
                        e.sync.needFull();
                        install = true;
                    }
                    if (!site.equals(e.sync.site)) {
                        e.sync.site = site;
                        e.sync.needFull();
                    }
                }
                if (!phoneOnly.equals(e.phoneOnly)) {
                    e.phoneOnly = phoneOnly;
                    e.sync.needFull();
                    e.dirty = true;
                    e.confirmedRevision = null;
                    e.permissionEpoch++;
                }
                if (install || e.warmPaused != pauseWarm) {
                    e.permissionEpoch++;
                    e.confirmedRevision = null;
                }
                if (install || (e.warmPaused && !pauseWarm)) e.notBefore = -1;
                if (e.warmPaused && !pauseWarm) e.sync.needFull();
                e.warmPaused = pauseWarm;
                // The hooks go in once per WebView (document start for later documents), not on every check.
                if (install && !CloudWebPage.of(webView).hooksInstalled()) {
                    CloudWebPage.runOnMain(new Runnable() {
                        @Override
                        public void run() {
                            CloudWebPage.of(webView).installHooks();
                        }
                    });
                }
            }
        });
    }

    private void forgetReturn(String key) {
        returns.forget(key);
        returnStores.drop(key);
    }

    public void unregister(final String key) {
        post(new Runnable() {
            @Override
            public void run() {
                Entry e = pages.get(key);
                if (e != null && e.closing) {
                    // Its last state is on its way (flushBeforeClose): let go once it is sent.
                    e.unregisterAfterClose = true;
                    return;
                }
                e = pages.remove(key);
                forgetReturn(key);
                if (e != null) {
                    release(e);
                    note("page: " + key + " no longer followed");
                }
            }
        });
    }

    /**
     * The followed page shown in {@code webView} is about to close (the bot's close, a Stop, the task's end, an
     * eviction): its last state (storage with cookies, read now while the page still lives) is sent and its
     * acknowledgement awaited at most {@code timeoutMs}; meanwhile an unregister waits. A rotation the page just made (a
     * refresh token) reaches the shadow, or the next cloud start would use the token the phone has spent. The caller
     * closes the page afterwards whatever this returns (true: acknowledged). Never on the main or the state thread.
     */
    public boolean flushBeforeClose(final WebView webView, long timeoutMs) {
        final String[] key = new String[1];
        Boolean found = onState(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                for (Entry e : pages.values()) {
                    if (e.web.get() == webView) {
                        if (e.warmPaused) return false;
                        e.closing = true;
                        key[0] = e.sync.key;
                        return true;
                    }
                }
                return false;
            }
        });
        if (found == null || !found) return false;
        long started = SystemClock.elapsedRealtime();
        boolean acked = false;
        try {
            acked = syncNow(key[0], true, timeoutMs);
        } finally {
            final boolean ok = acked;
            final long ms = SystemClock.elapsedRealtime() - started;
            post(new Runnable() {
                @Override
                public void run() {
                    Entry e = pages.get(key[0]);
                    if (e == null) return;
                    e.closing = false;
                    note("page: " + key[0] + " closing: last state " + (ok ? "acknowledged" : "not acknowledged") + " in " + ms + " ms");
                    if (e.unregisterAfterClose) {
                        pages.remove(key[0]);
                        forgetReturn(key[0]);
                        release(e);
                        note("page: " + key[0] + " no longer followed");
                    }
                    if (stopAfterClose) {
                        boolean closing = false;
                        for (Entry o : pages.values()) closing |= o.closing;
                        if (!closing && pages.isEmpty()) stop();
                        else if (!closing) stopAfterClose = false;
                    }
                }
            });
        }
        return acked;
    }

    /** Whether {@code webView} shows a followed page. Any thread but the state thread. */
    public boolean follows(final WebView webView) {
        Boolean b = onState(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                for (Entry e : pages.values()) if (e.web.get() == webView && !e.warmPaused) return true;
                return false;
            }
        });
        return b != null && b;
    }

    /** A navigation or a change the host saw: the next poll reads storage (and the big parts for a navigation). */
    public void pageChanged(final String key, final boolean big) {
        post(new Runnable() {
            @Override
            public void run() {
                Entry e = pages.get(key);
                if (e == null) return;
                e.confirmedRevision = null;
                e.dirty = true;
                if (big) e.sync.bigDirty = true;
            }
        });
    }

    /** The followed keys. Not on the state thread. */
    public List<String> keys() {
        List<String> out = onState(new java.util.concurrent.Callable<List<String>>() {
            @Override
            public List<String> call() {
                return new ArrayList<String>(pages.keySet());
            }
        });
        return out != null ? out : new ArrayList<String>();
    }

    /** The shadow has the page (the committable rule's {@code synced}). */
    public boolean isSynced(final String key) {
        Boolean b = onState(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                Entry e = pages.get(key);
                return e != null && e.sync.isSynced(connected);
            }
        });
        return b != null && b;
    }

    /** Check the document once more after any siblings finished and just before commit. Worker thread. */
    public boolean confirms(final String key, final WebView view, final String token) {
        if (token == null || !returns.permits(key, token)) return false;
        final String revision = CloudWebPage.of(view).returnRevision(2_000);
        if (revision == null) {
            note("return: no document revision before commit");
            return false;
        }
        return Boolean.TRUE.equals(onState(() -> {
            Entry e = pages.get(key);
            return e != null && !e.warmPaused && e.web.get() == view && e.sync.isSynced(connected)
                    && token.equals(e.sync.confirmedSnapshot) && revision.equals(e.confirmedRevision);
        }));
    }

    public String overBudget(final String key) {
        return onState(new java.util.concurrent.Callable<String>() {
            @Override
            public String call() {
                Entry e = pages.get(key);
                return e != null ? e.sync.overBudget : null;
            }
        });
    }

    /** A copy of what the shadow has of the page (the take-back's base), or null. */
    public CloudSyncState.Mirror mirror(final String key) {
        return onState(new java.util.concurrent.Callable<CloudSyncState.Mirror>() {
            @Override
            public CloudSyncState.Mirror call() {
                Entry e = pages.get(key);
                return e != null ? e.sync.mirror.copy() : null;
            }
        });
    }

    /**
     * One delta of the page now, and its acknowledgement (the commit's last cookie delta: {@code storage} false; the
     * final storage delta after it: true). True when the shadow has it. Never on the state thread.
     */
    public boolean syncNow(final String key, final boolean storage, long timeoutMs) {
        return syncNow(key, storage, timeoutMs, null);
    }

    public boolean syncNow(final String key, final boolean storage, long timeoutMs, final String returnSnapshot) {
        final long expires = now() + timeoutMs;
        final CountDownLatch done = new CountDownLatch(1);
        final boolean[] ok = {false};
        post(new Runnable() {
            @Override
            public void run() {
                final Entry e = pages.get(key);
                if (e == null || e.warmPaused || !connected) {
                    done.countDown();
                    return;
                }
                final long permission = e.permissionEpoch;
                final boolean[] fresh = { false };
                readThen(e, storage, returnSnapshot, expires, fresh, new Runnable() {
                    @Override
                    public void run() {
                        ok[0] = fresh[0] && pages.get(key) == e && !e.warmPaused
                                && e.permissionEpoch == permission && e.sync.isSynced(connected)
                                && (returnSnapshot != null ? returnSnapshot.equals(e.sync.confirmedSnapshot) : !e.sync.inFlight());
                        done.countDown();
                    }
                });
            }
        });
        try {
            done.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return ok[0];
    }

    private void read(Entry e, boolean forceStorage) {
        readThen(e, forceStorage, null, Long.MAX_VALUE, null, null);
    }

    /** State thread: reads the page on the read pool, then prepares and sends on this thread; {@code then} after the ack. */
    private void readThen(final Entry e, final boolean forceStorage, final String returnSnapshot, final long expires,
                          final boolean[] fresh, final Runnable then) {
        // This is the common entry point for the periodic poll, dirty-page
        // notifications, close flushes and final reads (including retries).
        if (!returns.permits(e.sync.key, returnSnapshot) || now() >= expires
                || e.warmPaused || pages.get(e.sync.key) != e || !connected) {
            if (then != null) then.run();
            return;
        }
        if (e.reading || e.sync.inFlight()) {
            if (then != null) {
                // Behind the read in progress.
                state.schedule(new Runnable() {
                    @Override
                    public void run() {
                        readThen(e, forceStorage, returnSnapshot, expires, fresh, then);
                    }
                }, 100, TimeUnit.MILLISECONDS);
            }
            return;
        }
        final WebView w = e.web.get();
        if (w == null) {
            if (then != null) then.run();
            return;
        }
        final long permission = e.permissionEpoch;
        if (returnSnapshot != null) {
            e.confirmedRevision = null;
            e.sync.overBudget = null;
        }
        e.reading = true;
        e.lastPoll = now();
        final boolean wasDirty = e.dirty;
        e.dirty = false;
        final boolean full = e.sync.needFull || returnSnapshot != null;
        final WebSocket owner = socket;
        final String site = e.sync.site;
        final java.util.Set<String> phoneOnly = e.phoneOnly;
        final boolean bigDirty = e.sync.bigDirty;
        // The site's other followed pages: their cookies ride along (the shadow's jar is one per site).
        List<CloudSyncState.PageSync> all = new ArrayList<CloudSyncState.PageSync>();
        for (Entry o : pages.values()) all.add(o.sync);
        final CloudSyncState.Scope siblings = CloudSyncState.siblingScope(e.sync, all);
        reads.execute(new Runnable() {
            @Override
            public void run() {
                CloudWebPage page = CloudWebPage.of(w);
                JsonObject changes = page.takeChanges(2_000);
                boolean storage = forceStorage || full || wasDirty || changes == null
                        || CloudJson.num(changes, "storage", 0) > 0 || CloudJson.num(changes, "state", 0) > 0;
                boolean big = full || bigDirty || (changes != null && CloudJson.num(changes, "big", 0) > 0);
                final CloudSyncState.Snapshot snapshot = returnSnapshot != null
                        ? page.snapshotForReturn(siblings, 20_000, phoneOnly, returns.tabs(returnSnapshot))
                        : page.snapshot(storage || big, big, forceStorage, siblings, 3_500, phoneOnly);
                final boolean readBig = big;
                post(new Runnable() {
                    @Override
                    public void run() {
                        e.reading = false;
                        // A read started before the reservation may have finished late.
                        if (!returns.permits(e.sync.key, returnSnapshot)
                                || e.warmPaused || permission != e.permissionEpoch || snapshot == null || !connected
                                || socket != owner || now() >= expires || pages.get(e.sync.key) != e
                                || w != e.web.get() || !site.equals(e.sync.site)) {
                            if (then != null) then.run();
                            return;
                        }
                        if (returnSnapshot != null && new com.google.gson.JsonPrimitive(true).equals(snapshot.misc.get("storageIncomplete"))) {
                            note("return: page storage is not portable");
                            if (then != null) then.run();
                            return;
                        }
                        if (readBig) e.sync.bigDirty = false;
                        if (returnSnapshot == null) {
                            if (fresh != null) fresh[0] = true;
                            send(e, snapshot, null, expires, then);
                            return;
                        }
                        if (snapshot.returnRevision == null) {
                            note("return: input while the page was read");
                            then.run();
                            return;
                        }
                        returnStores.share(snapshot, e.sync.key, returnSnapshot);
                        // A receipt confirms the frozen server copy. Verify that this
                        // WebView still has the same address, sign-in and form.
                        send(e, snapshot, returnSnapshot, expires, () -> {
                            long left = expires - now();
                            if (!returns.permits(e.sync.key, returnSnapshot) || left <= 0 || e.warmPaused
                                    || permission != e.permissionEpoch || !connected
                                    || socket != owner || e.reading || pages.get(e.sync.key) != e
                                    || e.web.get() != w || !site.equals(e.sync.site) || !e.sync.isSynced(connected)
                                    || !returnSnapshot.equals(e.sync.confirmedSnapshot)) {
                                returnStores.drop(e.sync.key);
                                then.run();
                                return;
                            }
                            e.reading = true;
                            reads.execute(() -> {
                                String change = "unread";
                                try {
                                    change = snapshot.returnChange(page.snapshotForReturnCheck(siblings, Math.min(20_000, left), phoneOnly));
                                } finally {
                                    final String changed = change;
                                    post(() -> {
                                        e.reading = false;
                                        fresh[0] = changed == null && returns.permits(e.sync.key, returnSnapshot)
                                                && !e.warmPaused && permission == e.permissionEpoch
                                                && socket == owner && connected && now() < expires
                                                && pages.get(e.sync.key) == e && e.web.get() == w && site.equals(e.sync.site);
                                        if (fresh[0]) e.confirmedRevision = snapshot.returnRevision;
                                        else {
                                            returnStores.drop(e.sync.key);
                                            note("return: page changed during confirmation (" + (changed != null ? changed : "interrupted") + ")");
                                        }
                                        then.run();
                                    });
                                }
                            });
                        });
                    }
                });
            }
        });
    }

    private void send(Entry e, CloudSyncState.Snapshot snapshot, String returnSnapshot, long expires, Runnable then) {
        CloudSyncState.PageSync.Outgoing out = e.sync.prepare(snapshot, now(), returnSnapshot);
        if (out.refused != null) {
            note("budget: " + e.sync.key + " " + out.refused);
            delegate.overBudget(e.sync.key, out.refused);
            e.notBefore = now() + (out.retryAfterWindow ? CloudSyncState.Budget.WINDOW_MS + 1_000 : 30_000);
            if (then != null) then.run();
            return;
        }
        if (out.frame == null) {
            if (then != null) then.run();
            return;
        }
        WebSocket s = socket;
        String frame = out.frame;
        if (returnSnapshot != null) {
            byte[] data = frame.getBytes(StandardCharsets.UTF_8);
            if (data.length > CloudWire.Upload.MAX_BYTES) {
                e.sync.overBudgetFromService("return page too large");
                delegate.overBudget(e.sync.key, e.sync.overBudget);
                if (then != null) then.run();
                return;
            }
            e.uploadBytes = data.length;
            progress(e, returnSnapshot, 0);
            if (data.length > CloudWire.Upload.CHUNK) {
                e.upload = new CloudWire.Upload(e.sync.site, e.sync.key, e.sync.seq + 1, returnSnapshot, data);
                e.uploadPermission = e.permissionEpoch;
                e.uploadExpires = expires;
                frame = chunk(e.upload);
            }
        }
        if (s == null || now() >= expires || !s.send(frame)) {
            e.upload = null;
            e.sync.sendFailed();
            if (then != null) then.run();
            return;
        }
        String wasOver = e.sync.overBudget;
        e.sync.sent(out, now());
        if (then != null) {
            final CountDownLatch acked = new CountDownLatch(1);
            e.ackWaiters.add(acked);
            final Runnable after = then;
            reads.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        acked.await(returnSnapshot == null ? ackTimeoutMs + 500 : Math.max(1, expires - now()), TimeUnit.MILLISECONDS);
                    } catch (InterruptedException ignore) {
                        Thread.currentThread().interrupt();
                    }
                    post(after);
                }
            });
        }
        if (wasOver != null) delegate.overBudget(e.sync.key, null);
    }

    private <T> T onState(java.util.concurrent.Callable<T> body) {
        try {
            return state.submit(body).get(5, TimeUnit.SECONDS);
        } catch (Exception e) {
            return null;
        }
    }

    // MARK: Debug

    public JsonObject debugState() {
        JsonObject o = onState(new java.util.concurrent.Callable<JsonObject>() {
            @Override
            public JsonObject call() {
                JsonObject s = new JsonObject();
                s.addProperty("wanted", wanted);
                s.addProperty("connected", connected);
                s.addProperty("socketDownMs", socketDownSince >= 0 ? now() - socketDownSince : -1);
                s.addProperty("fencedBySocket", fencedBySocket);
                s.addProperty("routesChecked", routesChecked);
                s.addProperty("appState", appState);
                s.addProperty("heartbeats", heartbeats);
                CloudWire.Ticket t = ticket;
                s.addProperty("ticket", t != null ? "expires " + t.expiresAt + " tier " + t.tier : "none");
                s.addProperty("serviceUrl", t != null ? t.serviceUrl : "");
                s.addProperty("cookieInfo", CloudCookieJar.infoSupported());
                com.google.gson.JsonArray list = new com.google.gson.JsonArray();
                for (Entry e : pages.values()) {
                    JsonObject p = e.sync.debugState();
                    p.addProperty("reading", e.reading);
                    p.addProperty("webView", e.web.get() != null);
                    list.add(p);
                }
                s.add("pages", list);
                return s;
            }
        });
        if (o == null) o = new JsonObject();
        synchronized (log) {
            o.add("log", CloudJson.array(new ArrayList<String>(log.subList(Math.max(0, log.size() - 40), log.size()))));
        }
        return o;
    }
}
