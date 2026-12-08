package org.relaychat.agent.helpers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.relaychat.agent.agentcalls.AgentCalls;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Background tabs for bot apps (docs relay-background-tabs.md; iOS {@code RelayAppBackgroundTabs}): a hidden page owned
 * by an app, not by one of its screens, addressed by a name the app picks, with declared capabilities ({@code audio},
 * {@code keepalive}). {@code relay.background.{open, eval, media, status, close}} come here from the bridge.
 *
 * <ul>
 *   <li>A pool of its own, apart from {@code relay.browse}'s kept pages: never closed by the app's last screen, the
 *       5-minute sweep or browse eviction. At most {@link #MAX_PER_APP} per app and {@link #MAX_TOTAL} in all
 *       ({@code limit}).</li>
 *   <li>Closed by {@code close()}, the person's Stop, {@link #IDLE_MS} without a call while not playing (unless
 *       {@code keepalive}), a memory trim (idle non-playing first; never a playing one), the app's deletion, sign-out or
 *       an account switch, a head that drops a capability a tab uses, and a crash. Never comes back after a relaunch.</li>
 *   <li>Each capability must be in the app's <b>head</b> {@code relay.json} at every call ({@code not_declared}).</li>
 *   <li>{@code open} that creates an audio tab needs the person's tap in the calling page ({@code needs_tap});
 *       reattaching to an open tab needs none.</li>
 *   <li>Origins: {@code snapshot} may only call {@code status} ({@code snapshot}); any other non-app origin (a live Hub
 *       card run, the debug remote) {@code status} and {@code eval}; {@code app} and {@code widget} everything.</li>
 *   <li>At most one audio tab plays: one that starts pauses the others.</li>
 *   <li>Events ({@code relay:background} on every open surface of the app, through the {@link Listener}):
 *       {@code {name, kind: state|media|message|closed, status, reason?, data?}}. Every open, eval, media, close and
 *       closing reason goes to the app's {@link ActivityLog} (kind {@code background}).</li>
 * </ul>
 *
 * <p>Pure Java. Calls block a helper thread; the {@link Sink} is told from any thread (the main thread on Android).
 */
public final class BackgroundTabs {
    public static final int MAX_PER_APP = 2;
    public static final int MAX_TOTAL = 4;
    public static final long IDLE_MS = 30 * 60_000L;
    public static final int MAX_MESSAGE_BYTES = 64 * 1024;
    public static final int MAX_POSTS_PER_SECOND = 4;
    /** A memory trim that is not critical spares keepalive tabs and tabs used within this. */
    public static final long TRIM_RECENT_MS = 60_000;
    public static final int MAX_NAME = 64;
    /** Isolated sessions among the tabs (each takes one of the hidden pages' 4 throwaway stores). */
    public static final int MAX_ISOLATED = 2;
    public static final int MAX_LABEL = 60;

    public static final String AUDIO = AppManifest.BACKGROUND_AUDIO;
    public static final String KEEPALIVE = AppManifest.BACKGROUND_KEEPALIVE;

    public static final String STATE_LOADING = "loading";
    public static final String STATE_READY = "ready";
    public static final String STATE_PLAYING = "playing";
    public static final String STATE_PAUSED = "paused";
    public static final String STATE_NEEDS_PERSON = "needs_person";
    public static final String STATE_CRASHED = "crashed";
    public static final String STATE_CLOSED = "closed";

    public static final String REASON_APP = "app";
    public static final String REASON_PERSON = "person";
    public static final String REASON_IDLE = "idle";
    public static final String REASON_MEMORY = "memory";
    public static final String REASON_CRASHED = "crashed";
    public static final String REASON_REMOVED = "removed";
    public static final String REASON_ACCOUNT = "account";
    public static final String REASON_LIMIT = "limit";
    public static final String REASON_CAPABILITY = "capability";

    public static final String KIND_STATE = "state";
    public static final String KIND_MEDIA = "media";
    public static final String KIND_MESSAGE = "message";
    public static final String KIND_CLOSED = "closed";

    /** Who closed a tab, in the activity log, when it was not a call: Relay itself or the person. */
    public static final String ORIGIN_RELAY = "relay";
    public static final String ORIGIN_PERSON = "person";

    public static final List<String> MEDIA_ACTIONS = Collections.unmodifiableList(Arrays.asList("play", "pause", "toggle", "next", "previous", "seek"));
    static final String NO_FN = "() => null";

    /** The page of a tab: a hidden page that reports its media and its {@code relayTab.post}s to a {@link Sink}. */
    public interface TabPage extends HiddenPage {
        /** Where the page reports (set once, right after it is made). */
        void bind(Sink sink);

        /**
         * {@code __relayMediaAction(action, value)} in the page: its Media Session handler, else the playing element.
         * Blocks briefly for the page's answer ({@code handler}, {@code element}, {@code none}); null: it did not answer.
         */
        String mediaAction(String action, Double value);
    }

    /** What a tab's page reports. Any thread. */
    public interface Sink {
        /** The page's media state ({@code {playing, title, artist, album, artwork, position, duration, actions}}). */
        void media(JsonObject state);

        /** One {@code relayTab.post(data)}: the data as JSON text. */
        void message(String json);

        /** The page's renderer went away. */
        void gone();
    }

    /** Makes the tabs' pages (main-thread work inside); null when Relay has no window for one. */
    public interface Factory {
        TabPage create(String owner, String appId, String name, String session, boolean audio);

        default boolean isolatedSupported() {
            return false;
        }
    }

    /** What the platform knows about the apps. */
    public interface Environment {
        /**
         * The capabilities the app's head {@code relay.json} declares ({@link AppManifest#background}); null: not known
         * (the head is not on the device yet, or no such app): open tabs keep theirs, a new one gets none.
         */
        List<String> declared(String owner, String appId);

        /** The owner's (account's) activity log, or null. */
        ActivityLog activityLog(String owner);
    }

    /** Runs work later (a coalesced {@code relayTab.post} at the end of its 1 s window). */
    public interface Scheduler {
        void after(long ms, Runnable r);
    }

    /** Who shows the tabs: the app's surfaces (events), the indicator and the service ({@link #changed}). */
    public interface Listener {
        /** A {@code relay:background} event for every open surface of the app. Any thread, never under a lock. */
        void event(String owner, String appId, JsonObject detail);

        /** A tab opened, closed, or changed state or media: the indicator and the service follow. Any thread. */
        void changed();
    }

    /** One tab as the indicator, the list and the service see it. */
    public static final class View {
        public final String owner;
        public final String app;
        public final String name;
        public final String label;
        public final String url;
        public final String title;
        public final String state;
        public final boolean audio;
        public final boolean keepalive;
        public final boolean playing;
        /** The page's media state, or null. */
        public final JsonObject media;
        public final long since;

        View(Tab t) {
            owner = t.owner;
            app = t.app;
            name = t.name;
            label = t.label();
            url = t.url;
            title = t.title;
            state = t.state;
            audio = t.audio();
            keepalive = t.keepalive();
            playing = t.playing();
            media = t.media != null ? t.media.deepCopy() : null;
            since = t.since;
        }

        /** The media title ("Song — Artist"), or null. */
        public String mediaTitle() {
            String title = media != null ? Util.str(media, "title") : null;
            if (title == null || title.isEmpty()) return null;
            String artist = Util.str(media, "artist");
            return artist != null && !artist.isEmpty() ? title + " — " + artist : title;
        }
    }

    /** A page's reports reach its tab only while it is the tab's page (a replaced page's last words are dropped). */
    final class PageSink implements Sink {
        final Tab tab;
        final TabPage page;

        PageSink(Tab tab, TabPage page) {
            this.tab = tab;
            this.page = page;
        }

        private boolean current() {
            synchronized (BackgroundTabs.this) {
                return tab.page == null || tab.page == page;
            }
        }

        @Override
        public void media(JsonObject state) {
            if (current()) onMedia(tab, state);
        }

        @Override
        public void message(String json) {
            if (current()) onMessage(tab, json);
        }

        @Override
        public void gone() {
            if (current()) onGone(tab);
        }
    }

    final class Tab implements Sink {
        final String owner;
        final String app;
        final String name;
        String session;
        String label;
        List<String> caps;
        TabPage page;
        String state = STATE_LOADING;
        final long since;
        long lastUsedWall;
        long lastUsed;
        boolean busy;
        boolean closed;
        /** Its first open finished: surfaces have heard of it (events go out from then on). */
        boolean announced;
        String url = "";
        String title = "";
        JsonObject media;
        JsonElement lastMessage;
        long postWindow;
        int posts;
        int dropped;
        /** The newest post over the rate, delivered when its window ends (a burst ends on its last value). */
        JsonElement pendingPost;
        boolean flushScheduled;

        Tab(String owner, String app, String name, String session, List<String> caps) {
            this.owner = owner;
            this.app = app;
            this.name = name;
            this.session = session;
            this.caps = caps;
            this.since = clock.wallMs();
            this.lastUsedWall = since;
            this.lastUsed = clock.elapsedMs();
        }

        boolean audio() {
            return caps.contains(AUDIO);
        }

        boolean keepalive() {
            return caps.contains(KEEPALIVE);
        }

        boolean playing() {
            return audio() && media != null && Util.bool(media, "playing", false);
        }

        String label() {
            if (label != null && !label.isEmpty()) return label;
            String host = NativeHelpers.host(url);
            return host.isEmpty() || host.equals("the site") ? name : host;
        }

        void touch() {
            lastUsed = clock.elapsedMs();
            lastUsedWall = clock.wallMs();
        }

        @Override
        public void media(JsonObject state) {
            onMedia(this, state);
        }

        @Override
        public void message(String json) {
            onMessage(this, json);
        }

        @Override
        public void gone() {
            onGone(this);
        }
    }

    private final Factory factory;
    private final Environment env;
    private final Clock clock;
    private volatile Listener listener;
    private volatile Scheduler scheduler;
    private final List<Tab> tabs = new ArrayList<Tab>();

    public BackgroundTabs(Factory factory, Environment env, Clock clock) {
        this.factory = factory;
        this.env = env;
        this.clock = clock;
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setScheduler(Scheduler scheduler) {
        this.scheduler = scheduler;
    }

    // MARK: Calls

    /**
     * {@code relay.background.open(name, url, opts)}: {@code {name, url, fn?, args, world, timeout, waitFor?, session?,
     * interactive, reload, capabilities, label?, tapped}}. Reuses the open tab of that name (no reload unless
     * {@code reload} or another url); runs relay.browse's flow on it; {@code {ok, tab, value?}}.
     */
    public NativeHelpers.Answer open(String owner, String appId, String origin, JsonObject d, NativeHelpers helpers, AgentCalls.Cancel cancel) {
        String name = d != null ? name(d) : null;
        NativeHelpers.Answer refused = refusedFor("open", origin, false);
        if (refused == null && d == null) refused = failure("bad_args", "relay.background.open needs its descriptor", null);
        if (refused == null && name == null) refused = failure("bad_args", "relay.background.open needs a name: 1 to " + MAX_NAME + " characters", null);
        List<String> caps = null;
        if (refused == null && d.has("capabilities") && !d.get("capabilities").isJsonNull()) {
            caps = capabilities(d.get("capabilities"));
            if (caps == null) {
                refused = failure("bad_args", "relay.background.open opts.capabilities lists " + AUDIO + " and " + KEEPALIVE + " (a list)", null);
            }
        }
        if (refused == null && caps != null && !caps.isEmpty() && env.declared(owner, appId) == null) {
            refused = failure("not_declared", "the app's version (its relay.json) is not on this device yet, so its \"background\" "
                    + "capabilities cannot be checked; try again once it loaded", null);
        }
        if (refused == null && caps != null) {
            List<String> declared = declared(owner, appId);
            for (String c : caps) {
                if (!declared.contains(c)) {
                    refused = failure("not_declared", "the capability " + c + " is not in the app's relay.json \"background\" (it lists "
                            + (declared.isEmpty() ? "nothing" : join(declared)) + ")", null);
                    break;
                }
            }
        }
        BrowseRequest req = null;
        boolean fnGiven = false;
        JsonObject b = null;
        if (refused == null) {
            Tab existing = live(owner, appId, name);
            if (existing != null && !existing.busy && !enforce(existing)) {
                refused = failure("not_declared", "the app's relay.json no longer declares audio, which the tab \"" + name + "\" uses; it was closed", null);
            }
        }
        if (refused == null) {
            b = d.deepCopy();
            fnGiven = Util.str(d, "fn") != null && !Util.str(d, "fn").trim().isEmpty();
            if (!fnGiven) b.addProperty("fn", NO_FN);
            b.addProperty("keep", name);
            for (String k : new String[]{"name", "capabilities", "label", "tapped"}) b.remove(k);
            BrowseRequest.Parsed parsed = BrowseRequest.parse(b);
            if (parsed.request == null) {
                refused = failure(parsed.error, parsed.message.replace("relay.browse", "relay.background.open"), null);
            } else {
                req = parsed.request;
            }
        }
        if (refused != null) {
            log(owner, appId, origin, "open", name, refused, null);
            return refused;
        }
        boolean tapped = Util.bool(d, "tapped", true);
        String label = Util.str(d, "label");
        if (label != null) label = label.trim().isEmpty() ? null : Util.prefix(label.trim(), MAX_LABEL);

        // The tab: the open one of that name (waiting while another call uses it), a replacement page, or a new one.
        long deadline = clock.elapsedMs() + req.timeoutMs;
        Tab tab;
        boolean created = false;
        boolean needPage = false;
        TabPage oldPage = null;
        String fallbackUrl = null;
        boolean grew = false;
        long started = clock.elapsedMs();
        while (true) {
            NativeHelpers.Answer stop = null;
            boolean acquired = false;
            synchronized (this) {
                tab = find(owner, appId, name);
                if (tab != null && !tab.busy) {
                    // Capabilities only grow on a reattach (iOS: formUnion); adding audio replaces the silent page.
                    boolean audio = tab.audio() || (caps != null && caps.contains(AUDIO));
                    boolean replace = audio != tab.audio() || !tab.session.equals(req.session) || tab.page == null;
                    // A fresh page: tap and url are checked before the working page is touched; without a url it
                    // loads the old page's address.
                    String again = null;
                    if (replace && req.url == null) {
                        again = tab.page != null && tab.page.loadedUrl() != null ? tab.page.loadedUrl() : tab.url;
                        if (again != null && again.isEmpty()) again = null;
                    }
                    if (replace && audio && !tab.audio() && !tapped) {
                        stop = failure("needs_tap", "relay.background.open makes an audio tab only after the person tapped in this page "
                                + "(navigator.userActivation); reattaching to an open one needs no tap", null);
                    } else if (replace && req.url == null && again == null) {
                        stop = failure("bad_args", "the background tab \"" + name + "\" needs a new page and has no address: pass a url", null);
                    } else if (replace && req.isolatedSession() && isolatedTabs(tab) >= MAX_ISOLATED) {
                        stop = failure("limit", "at most " + MAX_ISOLATED + " background tabs run on an isolated session", null);
                    } else {
                        fallbackUrl = again;
                        tab.busy = true;
                        acquired = true;
                        if (caps != null) {
                            List<String> before = tab.caps;
                            tab.caps = union(tab.caps, caps);
                            grew = !tab.caps.equals(before);
                        }
                        if (label != null) tab.label = label;
                        if (replace) {
                            oldPage = tab.page;
                            tab.page = null;
                            tab.session = req.session;
                            tab.media = null;
                            tab.state = STATE_LOADING;
                            needPage = true;
                        }
                    }
                } else if (tab == null) {
                    List<String> want = caps != null ? caps : Collections.<String>emptyList();
                    int ofApp = 0;
                    for (Tab t : tabs) if (t.owner.equals(owner) && t.app.equals(appId)) ofApp++;
                    if (ofApp >= MAX_PER_APP) {
                        stop = failure("limit", "an app has at most " + MAX_PER_APP + " background tabs (close one with relay.background.close)", null);
                    } else if (tabs.size() >= MAX_TOTAL) {
                        stop = failure("limit", "Relay keeps at most " + MAX_TOTAL + " background tabs in all", null);
                    } else if (want.contains(AUDIO) && !tapped) {
                        stop = failure("needs_tap", "relay.background.open makes an audio tab only after the person tapped in this page "
                                + "(navigator.userActivation)", null);
                    } else if (req.url == null) {
                        stop = failure("bad_args", "no background tab \"" + name + "\" is open: relay.background.open needs a url to make one", null);
                    } else if (req.isolatedSession() && isolatedTabs(null) >= MAX_ISOLATED) {
                        stop = failure("limit", "at most " + MAX_ISOLATED + " background tabs run on an isolated session", null);
                    } else {
                        tab = new Tab(owner, appId, name, req.session, new ArrayList<String>(want));
                        tab.label = label;
                        tab.busy = true;
                        acquired = true;
                        tabs.add(tab);
                        created = true;
                        needPage = true;
                    }
                }
            }
            if (stop != null) {
                log(owner, appId, origin, "open", name, stop, null);
                return stop;
            }
            if (acquired) {
                // The service (and the indicator) at once: the person may leave Relay while the page loads, and a
                // foreground service can only start while Relay is in front.
                if (created || grew) changed();
                break;
            }
            if (cancel.isCancelled() || clock.elapsedMs() >= deadline) {
                NativeHelpers.Answer a = failure(cancel.isCancelled() ? "cancelled" : "timeout", cancel.isCancelled() ? "the app stopped waiting"
                        : "the background tab \"" + name + "\" was busy with another call until the timeout", null);
                log(owner, appId, origin, "open", name, a, null);
                return a;
            }
            sleep(100);
        }
        if (fallbackUrl != null) {
            b.addProperty("url", fallbackUrl);
            BrowseRequest.Parsed again = BrowseRequest.parse(b);
            if (again.request != null) req = again.request;
        }
        if (needPage) {
            NativeHelpers.Answer failed = null;
            if (req.isolatedSession() && !factory.isolatedSupported()) {
                failed = failure("session_unsupported", "relay.background.open session: 'isolated' needs a separate browser store, which this "
                        + "device's WebView cannot keep; nothing was loaded (Relay never falls back to the person's session)", null);
            } else {
                TabPage page = factory.create(owner, appId, name, req.session, tab.audio());
                if (page == null) {
                    failed = failure("load_failed", "Relay has no window for a background tab (it is not running in front)", null);
                } else {
                    page.bind(new PageSink(tab, page));
                    synchronized (this) {
                        if (tab.closed) {
                            failed = failure("no_tab", "the background tab \"" + name + "\" was closed while it opened", null);
                        } else {
                            tab.page = page;
                        }
                    }
                    if (failed != null) closePage(page, false);
                }
            }
            // The working page goes only once its replacement is there (or the tab goes).
            if (oldPage != null) closePage(oldPage, true);
            if (failed != null) {
                if (created || !tab.announced) {
                    drop(tab);
                } else {
                    close(tab, REASON_CRASHED, ORIGIN_RELAY);
                }
                log(owner, appId, origin, "open", name, failed, null);
                return failed;
            }
        }
        TabPage page = tab.page;
        boolean skipFlow = !needPage && !req.reload && !fnGiven && req.waitFor == null
                && (req.url == null || req.url.equals(page.loadedUrl()));
        NativeHelpers.Answer flow = null;
        boolean[] broken = {false};
        if (!skipFlow) {
            flow = helpers.browseOn(page, appId, req, cancel, broken);
        }
        String at = page.url();
        String title = page.title();
        boolean closedMeanwhile;
        boolean announce;
        String code = flow == null || flow.ok() ? null : flow.error();
        synchronized (this) {
            tab.busy = false;
            tab.touch();
            if (at != null && !at.isEmpty() && !at.startsWith("about:")) tab.url = at;
            else if (req.url != null && (tab.url == null || tab.url.isEmpty())) tab.url = req.url;
            if (title != null) tab.title = title;
            closedMeanwhile = tab.closed;
            announce = !closedMeanwhile;
            if (!closedMeanwhile) {
                if ("needs_person".equals(code)) {
                    tab.state = STATE_NEEDS_PERSON;
                } else if (code == null || !STATE_NEEDS_PERSON.equals(tab.state)) {
                    tab.state = mediaState(tab);
                }
            }
        }
        if (closedMeanwhile) {
            NativeHelpers.Answer a = failure("no_tab", "the background tab \"" + name + "\" was closed while the call ran", flow != null ? flow.head : null);
            log(owner, appId, origin, "open", name, a, tab);
            return a;
        }
        if (broken[0] || page.isCrashed()) {
            if (created && !tab.announced) drop(tab);
            else close(tab, REASON_CRASHED, ORIGIN_RELAY);
            NativeHelpers.Answer a = failure(code != null ? code : "page_crashed", flow != null ? Util.str(flow.head, "message")
                    : "the background tab's page failed", flow != null ? flow.head : null);
            log(owner, appId, origin, "open", name, a, tab);
            return a;
        }
        if (created && code != null && !"needs_person".equals(code)) {
            // A first open that failed (other than needing the person, who can sign in from the list): it goes
            // without a word to the surfaces.
            drop(tab);
            log(owner, appId, origin, "open", name, flow, tab);
            return flow;
        }
        synchronized (this) {
            tab.announced = true;
        }
        if (announce) emit(tab, KIND_STATE, null, null);
        changed();
        NativeHelpers.Answer answer;
        if (flow != null && !flow.ok()) {
            JsonObject head = flow.head.deepCopy();
            head.addProperty("created", created);
            head.add("tab", status(tab));
            answer = new NativeHelpers.Answer(head, null, null);
        } else {
            // As iOS: the browse answer's fields (url, title, status, ms), created, and the tab.
            JsonObject head = new JsonObject();
            head.addProperty("ok", true);
            head.addProperty("created", created);
            JsonObject st = status(tab);
            head.addProperty("url", flow != null && Util.str(flow.head, "url") != null ? Util.str(flow.head, "url") : Util.str(st, "url"));
            head.addProperty("title", flow != null && Util.str(flow.head, "title") != null ? Util.str(flow.head, "title") : Util.str(st, "title"));
            head.addProperty("status", flow != null ? Util.num(flow.head, "status", 0) : 0);
            head.addProperty("ms", clock.elapsedMs() - started);
            head.add("tab", st);
            if (flow != null) {
                for (String k : new String[]{"world", "world_requested", "note", "person", "reused"}) {
                    if (flow.head.has(k)) head.add(k, flow.head.get(k));
                }
            }
            answer = new NativeHelpers.Answer(head, fnGiven && flow != null ? flow.valueJson : null, null);
        }
        log(owner, appId, origin, "open", name, answer, tab);
        return answer;
    }

    /** {@code relay.background.eval(name, fn, {args, timeout, world})}: fn in the open tab; {@code {ok, tab, value}}. */
    public NativeHelpers.Answer eval(String owner, String appId, String origin, JsonObject d, AgentCalls.Cancel cancel) {
        String name = d != null ? name(d) : null;
        NativeHelpers.Answer refused = refusedFor("eval", origin, true);
        String source = d != null ? Util.str(d, "fn") : null;
        if (refused == null && name == null) refused = failure("bad_args", "relay.background.eval needs a name", null);
        if (refused == null && (source == null || source.trim().isEmpty())) refused = failure("bad_args", "relay.background.eval needs fn: a function or its source", null);
        Tab tab = null;
        if (refused == null) {
            tab = live(owner, appId, name);
            if (tab == null) refused = failure("no_tab", "no background tab \"" + name + "\" is open", null);
        }
        if (refused == null && !enforce(tab)) {
            refused = failure("not_declared", "the app's relay.json no longer declares audio, which the tab \"" + name + "\" uses; it was closed", null);
        }
        if (refused != null) {
            log(owner, appId, origin, "eval", name, refused, tab);
            return refused;
        }
        long timeout = clampTimeout(d);
        long deadline = clock.elapsedMs() + timeout;
        while (true) {
            synchronized (this) {
                if (tab.closed) {
                    NativeHelpers.Answer a = failure("no_tab", "the background tab \"" + name + "\" was closed", null);
                    log(owner, appId, origin, "eval", name, a, tab);
                    return a;
                }
                if (!tab.busy && tab.page != null) {
                    tab.busy = true;
                    break;
                }
            }
            if (cancel.isCancelled() || clock.elapsedMs() >= deadline) {
                NativeHelpers.Answer a = failure(cancel.isCancelled() ? "cancelled" : "timeout", cancel.isCancelled() ? "the app stopped waiting"
                        : "the background tab \"" + name + "\" was busy with another call until the timeout", null);
                log(owner, appId, origin, "eval", name, a, tab);
                return a;
            }
            sleep(100);
        }
        TabPage page = tab.page;
        JsonElement a = d.get("args");
        JsonArray args = a != null && a.isJsonArray() ? a.getAsJsonArray() : new JsonArray();
        long started = clock.elapsedMs();
        HiddenPage.RunOutcome outcome = page.isCrashed() ? HiddenPage.RunOutcome.failed("page_crashed", "the tab's renderer ended", null)
                : page.run(source, args, Math.max(500, deadline - clock.elapsedMs()));
        String at = outcome.frozen || page.isCrashed() ? null : page.url();
        String title = outcome.frozen || page.isCrashed() ? null : page.title();
        synchronized (this) {
            tab.busy = false;
            tab.touch();
            if (at != null && !at.isEmpty() && !at.startsWith("about:")) tab.url = at;
            if (title != null) tab.title = title;
            if (outcome.valueJson != null && STATE_NEEDS_PERSON.equals(tab.state)) tab.state = mediaState(tab);
        }
        if (outcome.frozen && !page.isCrashed() && !closesOnFrozenEval(origin)) {
            // A live Hub card's run, its timeout cut to what is left of the run: the person's tab stays; the app's own
            // next eval decides (iOS: RelayAppBackgroundTabs.closesOnFrozenEval).
            NativeHelpers.Answer f = failure("timeout", "fn did not finish within the card run; the background tab stays open", null);
            log(owner, appId, origin, "eval", name, f, tab);
            return f;
        }
        if (outcome.frozen || page.isCrashed() || "page_crashed".equals(outcome.error)) {
            close(tab, REASON_CRASHED, ORIGIN_RELAY);
            NativeHelpers.Answer f = failure(outcome.frozen ? "page_frozen" : "page_crashed", outcome.frozen
                    ? "fn did not finish and the tab's JavaScript stopped answering; the tab was closed" : "the tab's renderer ended; the tab was closed", null);
            log(owner, appId, origin, "eval", name, f, tab);
            return f;
        }
        JsonObject head = new JsonObject();
        head.addProperty("ok", outcome.valueJson != null);
        if (outcome.valueJson == null) {
            head.addProperty("error", outcome.error);
            head.addProperty("message", outcome.message);
            if (outcome.stack != null && !outcome.stack.isEmpty()) head.addProperty("stack", outcome.stack);
        }
        head.addProperty("ms", clock.elapsedMs() - started);
        head.add("tab", status(tab));
        world(head, "isolated".equals(Util.str(d, "world")));
        NativeHelpers.Answer answer = new NativeHelpers.Answer(head, outcome.valueJson, null);
        log(owner, appId, origin, "eval", name, answer, tab);
        return answer;
    }

    /** {@code relay.background.media(name, action, value?)}: play, pause, toggle, next, previous, seek (s). {@code {ok, tab}}. */
    public NativeHelpers.Answer media(String owner, String appId, String origin, JsonObject d) {
        String name = d != null ? name(d) : null;
        String action = d != null ? Util.str(d, "action") : null;
        NativeHelpers.Answer refused = refusedFor("media", origin, false);
        Double value = null;
        if (refused == null && name == null) refused = failure("bad_args", "relay.background.media needs a name", null);
        if (refused == null && (action == null || !MEDIA_ACTIONS.contains(action))) {
            refused = failure("bad_args", "relay.background.media's action is one of " + join(MEDIA_ACTIONS), null);
        }
        if (refused == null && action.equals("seek")) {
            JsonElement v = d.get("value");
            if (v != null && v.isJsonPrimitive() && v.getAsJsonPrimitive().isNumber()) value = v.getAsDouble();
            if (value == null || value.isNaN() || value.isInfinite() || value < 0) {
                refused = failure("bad_args", "relay.background.media seek needs a value: the position in seconds", null);
            }
        }
        Tab tab = null;
        if (refused == null) {
            tab = live(owner, appId, name);
            if (tab == null) refused = failure("no_tab", "no background tab \"" + name + "\" is open", null);
        }
        if (refused == null && !enforce(tab)) {
            refused = failure("not_declared", "the app's relay.json no longer declares audio, which the tab \"" + name + "\" uses; it was closed", null);
        }
        if (refused == null && !tab.audio()) {
            refused = failure("not_declared", "the background tab \"" + name + "\" was not opened with capabilities: ['audio']", null);
        }
        if (refused != null) {
            log(owner, appId, origin, "media", name, refused, tab, action);
            return refused;
        }
        TabPage page;
        List<Tab> pause = new ArrayList<Tab>();
        String resolved = action;
        synchronized (this) {
            tab.touch();
            page = tab.page;
            if (action.equals("toggle")) resolved = tab.playing() ? "pause" : "play";
            if (resolved.equals("play")) {
                for (Tab t : tabs) if (t != tab && t.playing()) pause.add(t);
            }
        }
        for (Tab t : pause) pauseFor(t, tab);
        String via = page != null ? page.mediaAction(resolved, value) : null;
        JsonObject head = new JsonObject();
        head.addProperty("ok", via != null);
        if (via == null) {
            head.addProperty("error", "no_answer");
            head.addProperty("message", page == null ? "the background tab \"" + name + "\" has no page yet (it is opening)"
                    : "the background tab \"" + name + "\" did not answer the media action");
        }
        head.add("tab", status(tab));
        NativeHelpers.Answer answer = new NativeHelpers.Answer(head, null, null);
        log(owner, appId, origin, "media", name, answer, tab, resolved + (via != null ? " via " + via : ""));
        return answer;
    }

    /** {@code relay.background.status(name?)}: {@code {ok, tab: Status|null}}, or {@code {ok, tabs: [Status]}} without a name. */
    public NativeHelpers.Answer status(String owner, String appId, String origin, JsonObject d) {
        String name = d != null ? Util.str(d, "name") : null;
        JsonObject head = new JsonObject();
        head.addProperty("ok", true);
        if (name == null || name.isEmpty()) {
            JsonArray list = new JsonArray();
            for (Tab t : ofApp(owner, appId)) list.add(status(t));
            head.add("tabs", list);
            return new NativeHelpers.Answer(head, null, null);
        }
        Tab tab = live(owner, appId, name);
        if (tab != null && !enforce(tab)) tab = null;
        if (tab != null) {
            TabPage page = tab.page;
            if (page != null && !tab.busy && !page.isCrashed()) {
                String at = page.url();
                String title = page.title();
                synchronized (this) {
                    if (at != null && !at.isEmpty() && !at.startsWith("about:")) tab.url = at;
                    if (title != null) tab.title = title;
                }
            }
            // Every named status call counts as use (a live card reading a kept-warm tab keeps it).
            synchronized (this) {
                tab.touch();
            }
        }
        head.add("tab", tab != null ? status(tab) : com.google.gson.JsonNull.INSTANCE);
        return new NativeHelpers.Answer(head, null, null);
    }

    /** {@code relay.background.close(name?)}: that tab, or every tab of the app; {@code {ok, closed: n}}. */
    public NativeHelpers.Answer close(String owner, String appId, String origin, JsonObject d) {
        String name = d != null ? Util.str(d, "name") : null;
        if (name != null && name.isEmpty()) name = null;
        NativeHelpers.Answer refused = refusedFor("close", origin, false);
        if (refused != null) {
            log(owner, appId, origin, "close", name, refused, null);
            return refused;
        }
        List<Tab> closing = new ArrayList<Tab>();
        for (Tab t : ofApp(owner, appId)) if (name == null || t.name.equals(name)) closing.add(t);
        int n = 0;
        for (Tab t : closing) if (close(t, REASON_APP, origin)) n++;
        JsonObject head = new JsonObject();
        head.addProperty("ok", true);
        head.addProperty("closed", n);
        if (closing.isEmpty()) log(owner, appId, origin, "close", name, new NativeHelpers.Answer(head, null, null), null);
        return new NativeHelpers.Answer(head, null, null);
    }

    // MARK: Relay's and the person's closings

    /** The person's Stop (the indicator, the list, the app's menu, the notification). True when it was open. */
    public boolean stop(String owner, String appId, String name) {
        Tab t = live(owner, appId, name);
        return t != null && close(t, REASON_PERSON, ORIGIN_PERSON);
    }

    /** The person's Stop for every tab of the app (its menu); how many. */
    public int stopApp(String owner, String appId) {
        int n = 0;
        for (Tab t : ofApp(owner, appId)) if (close(t, REASON_PERSON, ORIGIN_PERSON)) n++;
        return n;
    }

    /** "Stop all": every tab; how many. */
    public int stopAll() {
        int n = 0;
        for (Tab t : snapshot()) if (close(t, REASON_PERSON, ORIGIN_PERSON)) n++;
        return n;
    }

    /** The app was deleted (both paths): its tabs go ({@code removed}). */
    public int appRemoved(String owner, String appId) {
        int n = 0;
        for (Tab t : ofApp(owner, appId)) if (close(t, REASON_REMOVED, ORIGIN_RELAY)) n++;
        return n;
    }

    /** Sign-out (or the account's session stopped): its tabs go ({@code account}). */
    public int ownerGone(String owner) {
        int n = 0;
        for (Tab t : snapshot()) if (t.owner.equals(owner) && close(t, REASON_ACCOUNT, ORIGIN_RELAY)) n++;
        return n;
    }

    /** Another account took the screen: every other account's tabs go ({@code account}). */
    public int ownerSelected(String owner) {
        int n = 0;
        for (Tab t : snapshot()) if (!t.owner.equals(owner) && close(t, REASON_ACCOUNT, ORIGIN_RELAY)) n++;
        return n;
    }

    /** A new head: tabs using a capability it no longer declares go ({@code capability}). */
    public int headChanged(String owner, String appId) {
        int n = 0;
        for (Tab t : ofApp(owner, appId)) if (!enforce(t)) n++;
        return n;
    }

    /**
     * A memory trim: tabs that do not play go, the longest idle first (never a playing or busy one). Not
     * {@code critical}: only those idle for {@link #TRIM_RECENT_MS} and without {@code keepalive}.
     */
    public int trimMemory(boolean critical) {
        long now = clock.elapsedMs();
        List<Tab> candidates = new ArrayList<Tab>();
        synchronized (this) {
            for (Tab t : tabs) {
                if (t.busy || t.playing()) continue;
                if (!critical && (t.keepalive() || now - t.lastUsed < TRIM_RECENT_MS)) continue;
                candidates.add(t);
            }
        }
        Collections.sort(candidates, new Comparator<Tab>() {
            @Override
            public int compare(Tab a, Tab b) {
                return Long.compare(a.lastUsed, b.lastUsed);
            }
        });
        int n = 0;
        for (Tab t : candidates) if (close(t, REASON_MEMORY, ORIGIN_RELAY)) n++;
        return n;
    }

    /**
     * The periodic look (every 30 s while tabs live): crashed pages go ({@code crashed}), tabs whose capability the
     * head dropped ({@code capability}), and tabs not called for {@link #IDLE_MS} that do not play, unless
     * {@code keepalive} ({@code idle}). How many closed.
     */
    public int sweep() {
        long now = clock.elapsedMs();
        int n = 0;
        for (Tab t : snapshot()) {
            if (t.pendingPost != null && scheduler == null) flushPost(t);
            if (t.busy) continue;
            TabPage page = t.page;
            if (page != null && page.isCrashed()) {
                if (close(t, REASON_CRASHED, ORIGIN_RELAY)) n++;
            } else if (!enforce(t)) {
                n++;
            } else if (idle(t, now)) {
                if (close(t, REASON_IDLE, ORIGIN_RELAY)) n++;
            }
        }
        return n;
    }

    /** The idle rule: not called for 30 minutes, not playing, not keepalive, not busy. */
    synchronized boolean idle(Tab t, long now) {
        return !t.busy && !t.playing() && !t.keepalive() && now - t.lastUsed > IDLE_MS;
    }

    // MARK: What the indicator and the service read

    public synchronized int count() {
        return tabs.size();
    }

    public synchronized List<View> views() {
        List<View> out = new ArrayList<View>();
        for (Tab t : tabs) out.add(new View(t));
        return out;
    }

    /** An audio tab lives (the service's {@code mediaPlayback}). */
    public synchronized boolean anyAudio() {
        for (Tab t : tabs) if (t.audio()) return true;
        return false;
    }

    /** A keepalive tab lives (the service's {@code specialUse}). */
    public synchronized boolean anyKeepalive() {
        for (Tab t : tabs) if (t.keepalive()) return true;
        return false;
    }

    /** The playing tab, or null. */
    public synchronized View playing() {
        for (Tab t : tabs) if (t.playing()) return new View(t);
        return null;
    }

    /** The person's play / pause from the indicator, the list or the notification (no activity-log origin of an app). */
    public void personMedia(String owner, String appId, String name, String action) {
        Tab tab = live(owner, appId, name);
        if (tab == null || !tab.audio() || !MEDIA_ACTIONS.contains(action) || action.equals("seek")) return;
        TabPage page;
        List<Tab> pause = new ArrayList<Tab>();
        String resolved = action;
        synchronized (this) {
            page = tab.page;
            if (action.equals("toggle")) resolved = tab.playing() ? "pause" : "play";
            if (resolved.equals("play")) for (Tab t : tabs) if (t != tab && t.playing()) pause.add(t);
        }
        for (Tab t : pause) pauseFor(t, tab);
        if (page != null) page.mediaAction(resolved, null);
        ActivityLog log = env.activityLog(owner);
        if (log != null) {
            ActivityLog.Entry e = new ActivityLog.Entry(clock.wallMs(), "background", ORIGIN_PERSON, "ok").url(tab.url).message(resolved);
            e.text = text("media", name);
            log.append(appId, e);
        }
    }

    public JsonObject debugState() {
        JsonObject o = new JsonObject();
        JsonArray list = new JsonArray();
        long now = clock.elapsedMs();
        synchronized (this) {
            for (Tab t : tabs) {
                JsonObject s = status(t);
                s.addProperty("owner", t.owner);
                s.addProperty("busy", t.busy);
                s.addProperty("idle_s", (now - t.lastUsed) / 1000);
                s.addProperty("posts_dropped", t.dropped);
                list.add(s);
            }
        }
        o.add("tabs", list);
        return o;
    }

    // MARK: The pages' reports

    void onMedia(Tab tab, JsonObject raw) {
        JsonObject m = normalizeMedia(raw);
        List<Tab> pause = new ArrayList<Tab>();
        boolean mediaChanged;
        boolean stateChanged;
        boolean announced;
        synchronized (this) {
            if (tab.closed || !tab.audio()) return;
            boolean was = tab.playing();
            mediaChanged = tab.media == null || !withoutPosition(tab.media).equals(withoutPosition(m));
            tab.media = m;
            String before = tab.state;
            if (!STATE_LOADING.equals(tab.state) && !STATE_NEEDS_PERSON.equals(tab.state)) tab.state = mediaState(tab);
            stateChanged = !before.equals(tab.state);
            if (!was && tab.playing()) {
                // One playing audio tab: the one that starts pauses the others (also while it opens: fn pressed Play).
                for (Tab t : tabs) if (t != tab && t.playing()) pause.add(t);
            }
            announced = tab.announced;
        }
        for (Tab t : pause) pauseFor(t, tab);
        if (announced && mediaChanged) emit(tab, KIND_MEDIA, null, null);
        if (announced && stateChanged) emit(tab, KIND_STATE, null, null);
        if (mediaChanged || stateChanged) changed();
    }

    /**
     * One {@code relayTab.post}: at most 64 KB of UTF-8 JSON; at most {@link #MAX_POSTS_PER_SECOND} in a 1 s window,
     * the newest one over the rate kept and delivered when the window ends. Each delivered post counts as use.
     */
    void onMessage(Tab tab, String json) {
        if (json == null) return;
        JsonElement data;
        boolean schedule = false;
        long wait = 0;
        synchronized (this) {
            if (tab.closed) return;
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_MESSAGE_BYTES) {
                tab.dropped++;
                return;
            }
            try {
                data = JsonParser.parseString(json);
            } catch (RuntimeException e) {
                tab.dropped++;
                return;
            }
            long now = clock.elapsedMs();
            if (now - tab.postWindow >= 1000) {
                tab.postWindow = now;
                tab.posts = 0;
            }
            if (tab.posts >= MAX_POSTS_PER_SECOND) {
                if (tab.pendingPost != null) tab.dropped++;
                tab.pendingPost = data;
                if (!tab.flushScheduled) {
                    tab.flushScheduled = true;
                    schedule = true;
                    wait = Math.max(1, tab.postWindow + 1000 - now);
                }
                data = null;
            } else {
                // A newer post within the rate supersedes one still waiting.
                if (tab.pendingPost != null) {
                    tab.pendingPost = null;
                    tab.dropped++;
                }
                deliverLocked(tab, data);
                if (!tab.announced) data = null;
            }
        }
        if (schedule) scheduleFlush(tab, wait);
        if (data != null) emit(tab, KIND_MESSAGE, null, data);
    }

    private void deliverLocked(Tab tab, JsonElement data) {
        tab.posts++;
        tab.lastMessage = data;
        tab.touch();
    }

    private void scheduleFlush(final Tab tab, long ms) {
        Scheduler s = scheduler;
        if (s == null) return; // delivered at the next post or look instead
        s.after(ms, new Runnable() {
            @Override
            public void run() {
                flushPost(tab);
            }
        });
    }

    /** The window ended: the kept post goes out (the next window's first). */
    void flushPost(Tab tab) {
        JsonElement data;
        long wait = 0;
        synchronized (this) {
            tab.flushScheduled = false;
            if (tab.closed || tab.pendingPost == null) return;
            long now = clock.elapsedMs();
            if (now - tab.postWindow < 1000) {
                tab.flushScheduled = true;
                wait = tab.postWindow + 1000 - now;
                data = null;
            } else {
                tab.postWindow = now;
                tab.posts = 0;
                data = tab.pendingPost;
                tab.pendingPost = null;
                deliverLocked(tab, data);
                if (!tab.announced) return;
            }
        }
        if (data == null) {
            scheduleFlush(tab, Math.max(1, wait));
            return;
        }
        emit(tab, KIND_MESSAGE, null, data);
    }

    void onGone(Tab tab) {
        close(tab, REASON_CRASHED, ORIGIN_RELAY);
    }

    // MARK: Internals

    private void pauseFor(Tab t, Tab starting) {
        TabPage p = t.page;
        if (p != null) p.mediaAction("pause", null);
        ActivityLog log = env.activityLog(t.owner);
        if (log != null) {
            ActivityLog.Entry e = new ActivityLog.Entry(clock.wallMs(), "background", ORIGIN_RELAY, "ok")
                    .message("pause: " + starting.app + "/" + starting.name + " started playing (one playing tab at a time)");
            e.text = text("media", t.name);
            log.append(t.app, e);
        }
    }

    /** Closes the tab (pauses its media, frees its page), tells the surfaces and logs why. False when it was closed. */
    boolean close(Tab t, String reason, String origin) {
        TabPage page;
        synchronized (this) {
            if (t.closed) return false;
            t.closed = true;
            tabs.remove(t);
            t.state = STATE_CLOSED;
            page = t.page;
        }
        if (page != null) closePage(page, t.audio());
        boolean announced;
        synchronized (this) {
            announced = t.announced;
        }
        if (announced) emit(t, KIND_CLOSED, reason, null);
        ActivityLog log = env.activityLog(t.owner);
        if (log != null) {
            ActivityLog.Entry e = new ActivityLog.Entry(clock.wallMs(), "background", origin, reason).url(t.url).title(t.title)
                    .message(reasonText(reason));
            e.text = text("close", t.name);
            log.append(t.app, e);
        }
        changed();
        return true;
    }

    /** A tab that never opened goes without events. */
    private void drop(Tab t) {
        TabPage page;
        synchronized (this) {
            t.closed = true;
            tabs.remove(t);
            t.state = STATE_CLOSED;
            page = t.page;
        }
        if (page != null) closePage(page, false);
        changed();
    }

    private static void closePage(TabPage page, boolean pauseFirst) {
        try {
            if (pauseFirst) page.mediaAction("pause", null);
        } catch (RuntimeException ignore) {
            // it goes anyway
        }
        page.close();
    }

    static String reasonText(String reason) {
        switch (reason) {
            case REASON_APP:
                return "closed by the app (relay.background.close)";
            case REASON_PERSON:
                return "stopped by the person";
            case REASON_IDLE:
                return "no call for 30 minutes while not playing";
            case REASON_MEMORY:
                return "closed for memory";
            case REASON_CRASHED:
                return "the tab's page crashed";
            case REASON_REMOVED:
                return "the app was deleted";
            case REASON_ACCOUNT:
                return "the account signed out or another account took the screen";
            case REASON_CAPABILITY:
                return "the app's new version no longer declares a capability the tab uses";
            default:
                return reason;
        }
    }

    /** {@code ready}, {@code playing} or {@code paused} from the tab's media. Locked. */
    private static String mediaState(Tab t) {
        if (!t.audio() || t.media == null) return STATE_READY;
        if (Util.bool(t.media, "playing", false)) return STATE_PLAYING;
        boolean any = Util.str(t.media, "title") != null || Util.num(t.media, "duration", 0) > 0 || Util.num(t.media, "position", 0) > 0;
        return any ? STATE_PAUSED : STATE_READY;
    }

    /** The answer's {@code tab}: {@code {name, app, url, title, label, capabilities, state, since, last_used, session, media?, last_message?}}. */
    synchronized JsonObject status(Tab t) {
        JsonObject o = new JsonObject();
        o.addProperty("name", t.name);
        o.addProperty("app", t.app);
        o.addProperty("url", t.url != null ? t.url : "");
        o.addProperty("title", t.title != null ? t.title : "");
        o.addProperty("label", t.label());
        JsonArray caps = new JsonArray();
        for (String c : t.caps) caps.add(c);
        o.add("capabilities", caps);
        o.addProperty("state", t.state);
        o.addProperty("since", t.since);
        o.addProperty("last_used", t.lastUsedWall);
        o.addProperty("session", t.session);
        if (t.audio()) {
            JsonObject m = t.media != null ? t.media.deepCopy() : new JsonObject();
            m.addProperty("playing", t.playing());
            o.add("media", m);
        }
        if (t.lastMessage != null) o.add("last_message", t.lastMessage.deepCopy());
        return o;
    }

    private void emit(Tab t, String kind, String reason, JsonElement data) {
        Listener l = listener;
        if (l == null) return;
        JsonObject detail = new JsonObject();
        detail.addProperty("name", t.name);
        detail.addProperty("kind", kind);
        detail.add("status", status(t));
        if (reason != null) detail.addProperty("reason", reason);
        if (data != null) detail.add("data", data.deepCopy());
        try {
            l.event(t.owner, t.app, detail);
        } catch (RuntimeException ignore) {
            // a surface's trouble is not the tab's
        }
    }

    private void changed() {
        Listener l = listener;
        if (l == null) return;
        try {
            l.changed();
        } catch (RuntimeException ignore) {
            // the indicator's trouble is not the tab's
        }
    }

    /**
     * {@code snapshot}: only {@code status}; another non-app origin (a live card run, debug): {@code status} and
     * {@code eval} ({@code evalAllowed}); null when the origin may make the call.
     */
    /**
     * Whether an eval that got no answer closes the tab as crashed: not from a live Hub card's run (origin {@code card}),
     * whose timeout is cut to the run's budget.
     */
    static boolean closesOnFrozenEval(String origin) {
        return !NativeHelpers.ORIGIN_CARD.equals(origin);
    }

    static NativeHelpers.Answer refusedFor(String call, String origin, boolean evalAllowed) {
        if (NativeHelpers.ORIGIN_APP.equals(origin) || NativeHelpers.ORIGIN_WIDGET.equals(origin) || origin == null) return null;
        if (NativeHelpers.ORIGIN_SNAPSHOT.equals(origin)) {
            return failure("snapshot", "relay.background." + call + " does not run in a snapshot (a snapshot may only call relay.background.status)", null);
        }
        if (evalAllowed) return null;
        return failure("snapshot", "relay.background." + call + " runs only in the app's page or widgets (from " + origin
                + ": relay.background.status and relay.background.eval)", null);
    }

    /** Tabs on an isolated session (other than {@code except}). Locked. */
    private int isolatedTabs(Tab except) {
        int n = 0;
        for (Tab t : tabs) if (t != except && BrowseRequest.ISOLATED.equals(t.session)) n++;
        return n;
    }

    private List<String> declared(String owner, String appId) {
        List<String> d = env.declared(owner, appId);
        return d != null ? d : Collections.<String>emptyList();
    }

    /**
     * The head's relay.json against what the tab uses: without {@code audio} the tab goes ({@code capability}); without
     * only {@code keepalive} it stays, falling back to the idle rule ({@code state} event). False when it was closed.
     */
    boolean enforce(Tab t) {
        List<String> caps;
        synchronized (this) {
            if (t.closed) return false;
            caps = new ArrayList<String>(t.caps);
        }
        if (caps.isEmpty()) return true;
        // The head not loaded (or not known yet): nothing to check against; the tab keeps what it has (as iOS). An app
        // that is gone closes its tabs through appRemoved.
        List<String> declared = env.declared(t.owner, t.app);
        if (declared == null) return true;
        if (caps.contains(AUDIO) && !declared.contains(AUDIO)) {
            close(t, REASON_CAPABILITY, ORIGIN_RELAY);
            return false;
        }
        if (caps.contains(KEEPALIVE) && !declared.contains(KEEPALIVE)) {
            boolean announced;
            synchronized (this) {
                if (t.closed) return false;
                List<String> kept = new ArrayList<String>(t.caps);
                kept.remove(KEEPALIVE);
                t.caps = kept;
                announced = t.announced;
            }
            ActivityLog log = env.activityLog(t.owner);
            if (log != null) {
                ActivityLog.Entry e = new ActivityLog.Entry(clock.wallMs(), "background", ORIGIN_RELAY, REASON_CAPABILITY).url(t.url)
                        .message("the app's new version no longer declares keepalive: the tab follows the idle rule");
                e.text = text("keepalive", t.name);
                log.append(t.app, e);
            }
            if (announced) emit(t, KIND_STATE, null, null);
            changed();
        }
        return true;
    }

    /** {@code ["audio", "keepalive"]} as given (duplicates once, in the known order); null when not a list of known names. */
    static List<String> capabilities(JsonElement e) {
        if (e == null || !e.isJsonArray()) return null;
        List<String> given = new ArrayList<String>();
        for (JsonElement x : e.getAsJsonArray()) {
            if (!x.isJsonPrimitive() || !x.getAsJsonPrimitive().isString()) return null;
            String c = x.getAsString();
            if (!AppManifest.BACKGROUND_KNOWN.contains(c)) return null;
            given.add(c);
        }
        List<String> out = new ArrayList<String>();
        for (String known : AppManifest.BACKGROUND_KNOWN) if (given.contains(known)) out.add(known);
        return out;
    }

    static String name(JsonObject d) {
        JsonElement e = d.get("name");
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) return null;
        String n = e.getAsString().trim();
        return n.isEmpty() || n.length() > MAX_NAME ? null : n;
    }

    private static List<String> union(List<String> a, List<String> b) {
        List<String> out = new ArrayList<String>();
        for (String known : AppManifest.BACKGROUND_KNOWN) if (a.contains(known) || b.contains(known)) out.add(known);
        return out;
    }

    private static long clampTimeout(JsonObject d) {
        JsonElement e = d.get("timeout");
        long v = BrowseRequest.DEFAULT_TIMEOUT_MS;
        if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) v = (long) e.getAsDouble();
        return Math.max(BrowseRequest.MIN_TIMEOUT_MS, Math.min(BrowseRequest.MAX_TIMEOUT_MS, v));
    }

    private static void world(JsonObject o, boolean isolated) {
        o.addProperty("world", "page");
        if (isolated) {
            o.addProperty("world_requested", "isolated");
            o.addProperty("note", "Android has no isolated world: fn ran in the page world (it sees the site's JavaScript)");
        }
    }

    private static JsonObject normalizeMedia(JsonObject raw) {
        JsonObject m = new JsonObject();
        m.addProperty("playing", raw != null && Util.bool(raw, "playing", false));
        for (String k : new String[]{"title", "artist", "album", "artwork"}) {
            String v = raw != null ? Util.str(raw, k) : null;
            if (v != null && !v.isEmpty()) m.addProperty(k, Util.prefix(v, k.equals("artwork") ? 2_000 : 200));
        }
        for (String k : new String[]{"position", "duration"}) {
            double v = raw != null ? Util.real(raw, k, -1) : -1;
            if (v >= 0 && !Double.isInfinite(v) && !Double.isNaN(v)) m.addProperty(k, Math.round(v * 10) / 10.0);
        }
        JsonArray actions = new JsonArray();
        JsonElement a = raw != null ? raw.get("actions") : null;
        if (a != null && a.isJsonArray()) {
            for (JsonElement x : a.getAsJsonArray()) {
                if (x.isJsonPrimitive() && x.getAsJsonPrimitive().isString() && MEDIA_ACTIONS.contains(x.getAsString()) && actions.size() < 8) {
                    actions.add(x.getAsString());
                }
            }
        }
        m.add("actions", actions);
        return m;
    }

    private static JsonObject withoutPosition(JsonObject m) {
        JsonObject c = m.deepCopy();
        c.remove("position");
        return c;
    }

    private synchronized Tab find(String owner, String appId, String name) {
        for (Tab t : tabs) if (t.owner.equals(owner) && t.app.equals(appId) && t.name.equals(name)) return t;
        return null;
    }

    /** An open tab (its first open finished, or one opening now). */
    private synchronized Tab live(String owner, String appId, String name) {
        if (name == null) return null;
        Tab t = find(owner, appId, name);
        return t != null && !t.closed ? t : null;
    }

    private synchronized List<Tab> ofApp(String owner, String appId) {
        List<Tab> out = new ArrayList<Tab>();
        for (Tab t : tabs) if (t.owner.equals(owner) && t.app.equals(appId)) out.add(t);
        return out;
    }

    private synchronized List<Tab> snapshot() {
        return new ArrayList<Tab>(tabs);
    }

    private void log(String owner, String appId, String origin, String action, String name, NativeHelpers.Answer a, Tab tab) {
        log(owner, appId, origin, action, name, a, tab, null);
    }

    /** The activity-log line, as iOS writes it: kind {@code background}, {@code text} "{@code <op> <name>}". */
    static String text(String op, String name) {
        return name != null ? ActivityLog.clip(op + " " + name, 500) : op;
    }

    private void log(String owner, String appId, String origin, String action, String name, NativeHelpers.Answer a, Tab tab, String detail) {
        ActivityLog log = env.activityLog(owner);
        if (log == null || appId == null) return;
        boolean ok = a != null && a.ok();
        ActivityLog.Entry e = new ActivityLog.Entry(clock.wallMs(), "background", origin != null ? origin : NativeHelpers.ORIGIN_APP,
                ok ? "ok" : a != null ? a.error() : "failed");
        e.text = text(action, name);
        if (tab != null) e.url(tab.url).title(tab.title);
        if (!ok && a != null) e.message(Util.str(a.head, "message"));
        else if (detail != null) e.message(detail);
        log.append(appId, e);
    }

    static NativeHelpers.Answer failure(String code, String message, JsonObject extra) {
        JsonObject o = extra != null ? extra.deepCopy() : new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", code);
        o.addProperty("message", message != null ? message : code);
        return new NativeHelpers.Answer(o, null, null);
    }

    private void sleep(long ms) {
        try {
            clock.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String join(List<String> list) {
        StringBuilder b = new StringBuilder();
        for (String s : list) {
            if (b.length() > 0) b.append(", ");
            b.append(s);
        }
        return b.toString();
    }
}
