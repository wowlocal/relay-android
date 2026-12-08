package org.relaychat.agent.helpers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.agentcalls.AgentCalls;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The native helpers every bot app has (docs/relay-agent-browser.md, "Native helpers"; iOS {@code RelayAppNative};
 * docs/relay/AGENT-BROWSER.md §4.4–§4.6, §5 B5): {@code relay.fetch} through {@link NativeFetch} with the browser's
 * cookies, and {@code relay.browse}: a hidden page (at most {@link #MAX_PAGES} at once, busy and kept; a kept page idle
 * for 5 minutes, or on a memory trim, or with the app's last screen, is closed), its flow (load, settle, {@code waitFor}
 * polled every 250 ms, Gepetto's blockers, the person's turn in Relay's browser, then {@code fn}), and its errors.
 * No permission: the apps are the person's own tools (the owner's direction).
 *
 * <p>Blocking: every call runs on a helper thread (the {@code relay-native} pool), never the main thread nor the
 * session's lanes. Every outcome, and every {@code relay.log} line, goes to the app's {@link ActivityLog} ({@code app_log}).
 * A page runs on the person's browser session ({@code session: 'shared'}) or on a throwaway store of its own
 * ({@code 'isolated'}, never shown to the person; {@code session_unsupported} where the platform cannot). A bot check that
 * lasts ({@link Challenge}) is the blocker {@code challenge}. Android has no isolated world (§4.1): {@code world: 'isolated'} runs in the page world and the
 * answer says so ({@code world: "page"}, {@code world_requested: "isolated"}).
 */
public final class NativeHelpers {
    public static final int MAX_PAGES = 4;
    public static final long KEPT_IDLE_MS = 300_000;
    public static final long POLL_MS = 250;
    public static final int SETTLE_QUIET_MS = 350;
    public static final long SETTLE_MAX_MS = 8_000;
    /** How often a page without waitFor is looked at while it shows a bot check. */
    public static final long CHALLENGE_POLL_MS = 500;
    /** Where a helper call came from, for the app's activity log. */
    public static final String ORIGIN_APP = "app";
    public static final String ORIGIN_WIDGET = "widget";
    public static final String ORIGIN_SNAPSHOT = "snapshot";
    /**
     * A live Hub card's run (docs relay-hub-live.md §4): its widget page offscreen; the runner forces {@code interactive}
     * (off, on for the person's tap) and clamps the timeout; here it never keeps a page and never closes one an app keeps.
     */
    public static final String ORIGIN_CARD = "card";
    public static final String ORIGIN_DEBUG = "debug";
    /** The pages' owner for an {@code app_browse_debug} without an app. */
    static final String DEBUG_APP = "relay-debug";

    /** What the platform gives the helpers. */
    public interface Environment {
        /** The browser's user agent (Telegram's transformed one). */
        String userAgent();

        String acceptLanguage();

        /** The app's name for the bar. */
        String appName(String appId);

        /** Relay is in front (the person can be shown a page). */
        boolean isForeground();
    }

    /** One call's answer to the page: JSON (a browse value spliced in as the page made it) and a body for fetch. */
    public static final class Answer {
        public final JsonObject head;
        /** {@code relay.browse}'s value as JSON text, spliced in as {@code "value"} (never parsed here). */
        public final String valueJson;
        public final byte[] body;

        Answer(JsonObject head, String valueJson, byte[] body) {
            this.head = head;
            this.valueJson = valueJson;
            this.body = body;
        }

        public boolean ok() {
            return Util.bool(head, "ok", false);
        }

        public String error() {
            return Util.str(head, "error");
        }

        /** The answer as JSON text. */
        public String json() {
            String text = Util.toJson(head);
            if (valueJson == null) return text;
            StringBuilder b = new StringBuilder(text.length() + valueJson.length() + 16);
            b.append(text, 0, text.length() - 1);
            if (text.length() > 2) b.append(',');
            b.append("\"value\":").append(valueJson).append('}');
            return b.toString();
        }
    }

    static final class Slot {
        final String appId;
        final String key;
        /** {@link BrowseRequest#SHARED} or {@link BrowseRequest#ISOLATED}. */
        final String session;
        final HiddenPage page;
        boolean busy;
        long lastUsed;
        boolean broken;
        boolean closeOnRelease;

        Slot(String appId, String key, String session, HiddenPage page, long now) {
            this.appId = appId;
            this.key = key;
            this.session = session;
            this.page = page;
            this.lastUsed = now;
        }
    }

    private final NativeFetch fetch;
    private final BrowserCookies cookies;
    private final HiddenPage.Factory factory;
    private final HiddenPage.Person person;
    private final Environment env;
    private final Clock clock;
    private final List<Slot> slots = new ArrayList<Slot>();
    private final Map<String, Integer> stats = new TreeMap<String, Integer>();
    private final List<String> log = new ArrayList<String>();
    /** Every app's recent outcomes and relay.log lines ({@code app_log}); in memory until Relay gives it the apps' folder. */
    private volatile ActivityLog activity = new ActivityLog(null, null);

    public NativeHelpers(NativeFetch fetch, BrowserCookies cookies, HiddenPage.Factory factory, HiddenPage.Person person, Environment env, Clock clock) {
        this.fetch = fetch;
        this.cookies = cookies;
        this.factory = factory;
        this.person = person;
        this.env = env;
        this.clock = clock;
    }

    public void setActivityLog(ActivityLog log) {
        activity = log != null ? log : new ActivityLog(null, null);
    }

    public ActivityLog activityLog() {
        return activity;
    }

    // MARK: relay.fetch

    public Answer fetch(String appId, JsonObject descriptor, byte[] body, AgentCalls.Cancel cancel, NativeFetch.CallHolder holder) {
        return fetch(appId, descriptor, body, cancel, holder, ORIGIN_APP);
    }

    /** {@code origin}: {@code app}, {@code widget} or {@code snapshot}, for the app's activity log. */
    public Answer fetch(String appId, JsonObject descriptor, byte[] body, AgentCalls.Cancel cancel, NativeFetch.CallHolder holder, String origin) {
        long started = clock.elapsedMs();
        FetchRequest.Parsed parsed = FetchRequest.parse(descriptor);
        if (parsed.request == null) {
            count("fetch." + parsed.error);
            activity.append(appId, new ActivityLog.Entry(clock.wallMs(), "fetch", origin, parsed.error).url(Util.str(descriptor, "url"))
                    .message(parsed.message));
            return failure(parsed.error, parsed.message, null);
        }
        FetchRequest req = parsed.request;
        String session = req.withCookies ? BrowseRequest.SHARED : BrowseRequest.ISOLATED;
        NativeFetch.Result r = fetch.fetch(req, body, cookies, env.userAgent(), env.acceptLanguage(), cancel, holder);
        String host = host(req.url);
        long ms = clock.elapsedMs() - started;
        if (!r.ok()) {
            count("fetch." + r.error);
            note("fetch " + appId + " " + req.method + " " + host + " → " + r.error + ": " + r.message);
            activity.append(appId, new ActivityLog.Entry(clock.wallMs(), "fetch", origin, r.error).url(req.url).ms(ms)
                    .message(r.message).session(session));
            return failure(r.error, r.message, r.meta);
        }
        count("fetch.ok");
        int status = (int) Util.num(r.meta, "status", 0);
        note("fetch " + appId + " " + req.method + " " + host + Util.prefix(path(req.url), 60) + " → " + status
                + ", " + r.body.length + " bytes, " + Util.num(r.meta, "ms", 0) + " ms, cookies saved " + Util.num(r.meta, "cookies_saved", 0));
        // An HTTP error is an answer for the app (ok: false), and the code the log keeps says so (as iOS).
        String finalUrl = Util.str(r.meta, "url");
        activity.append(appId, new ActivityLog.Entry(clock.wallMs(), "fetch", origin, status >= 200 && status <= 399 ? "ok" : "http_" + status)
                .url(finalUrl != null ? finalUrl : req.url).status(status).ms(Util.num(r.meta, "ms", ms)).session(session));
        JsonObject head = r.meta.deepCopy();
        head.addProperty("ok", true);
        return new Answer(head, null, r.body);
    }

    // MARK: relay.log

    /**
     * {@code relay.log(...args)}: one line in the app's activity log ({@code {level, text}}: level debug, info (the
     * default), warn or error; the text at most 500 characters). Answers {@code {ok: true}}; allowed in a snapshot too.
     */
    public Answer log(String appId, JsonObject message, String origin) {
        String level = message != null ? Util.str(message, "level") : null;
        if (level == null || !(level.equals("debug") || level.equals("info") || level.equals("warn") || level.equals("error"))) level = "info";
        String text = message != null ? Util.str(message, "text") : null;
        boolean kept = activity.appendLog(appId, new ActivityLog.Entry(clock.wallMs(), "log", origin, "ok").text(text != null ? text : "", level));
        count(kept ? "log" : "log.dropped");
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        if (!kept) o.addProperty("dropped", true);
        return new Answer(o, null, null);
    }

    // MARK: relay.browse

    public Answer browse(String appId, JsonObject descriptor, AgentCalls.Cancel cancel) {
        return browse(appId, descriptor, cancel, ORIGIN_APP);
    }

    /**
     * {@code origin}: {@code app}, {@code widget} or {@code snapshot} (a bot's offscreen look: the hidden tab runs, but
     * nothing is ever shown to the person, so {@code interactive} and {@code show} are forced off).
     */
    public Answer browse(String appId, JsonObject descriptor, AgentCalls.Cancel cancel, String origin) {
        long started = clock.elapsedMs();
        if (ORIGIN_SNAPSHOT.equals(origin) && descriptor != null) {
            descriptor = descriptor.deepCopy();
            descriptor.addProperty("interactive", false);
            descriptor.addProperty("show", false);
            // Never a kept page: a snapshot neither reuses nor leaves one.
            descriptor.remove("keep");
        } else if (ORIGIN_CARD.equals(origin) && descriptor != null) {
            descriptor = descriptor.deepCopy();
            descriptor.addProperty("show", false);
            descriptor.remove("keep");
        }
        BrowseRequest.Parsed parsed = BrowseRequest.parse(descriptor);
        Answer answer;
        if (parsed.request == null) {
            count("browse." + parsed.error);
            JsonObject o = new JsonObject();
            String session = BrowseRequest.session(descriptor);
            decorate(o, null, Util.str(descriptor, "url"), session != null ? session : BrowseRequest.SHARED, new Trace(), started, false);
            answer = failure(parsed.error, parsed.message, o);
        } else {
            answer = run(appId, parsed.request, cancel, origin, started, null, null);
        }
        logBrowse(appId, origin, answer);
        return answer;
    }

    /** What one browse did: where it is, how long each step took, whether waitFor matched (null: none). */
    static final class Trace {
        String phase = "load";
        long loadMs, settleMs, waitMs, runMs, personMs;
        Boolean waitMatched;

        JsonObject timings(long totalMs) {
            JsonObject t = new JsonObject();
            t.addProperty("load_ms", loadMs);
            t.addProperty("settle_ms", settleMs);
            t.addProperty("wait_ms", waitMs);
            t.addProperty("run_ms", runMs);
            if (personMs > 0) t.addProperty("person_ms", personMs);
            t.addProperty("total_ms", totalMs);
            return t;
        }
    }

    /** Reads the page before it is released (the debug report). */
    interface Capture {
        void before(HiddenPage page, String url);

        void after(HiddenPage page, String url);
    }

    /** Acquires a page on the request's session, runs the flow, releases it (closed unless kept). */
    private Answer run(String appId, BrowseRequest req, AgentCalls.Cancel cancel, String origin, long started, Trace trace, Capture capture) {
        if (trace == null) trace = new Trace();
        if (req.isolatedSession() && !factory.isolatedSupported()) {
            count("browse.session_unsupported");
            JsonObject o = new JsonObject();
            decorate(o, null, req.url, req.session, trace, started, false);
            return failure("session_unsupported", "relay.browse session: 'isolated' needs a separate browser store, and "
                    + factory.isolatedUnsupportedReason() + "; nothing was loaded (Relay never falls back to the person's session)", o);
        }
        Slot slot;
        try {
            slot = acquire(appId, req, started + req.timeoutMs, cancel, ORIGIN_CARD.equals(origin));
        } catch (Gone g) {
            count("browse." + g.code);
            JsonObject o = new JsonObject();
            decorate(o, null, req.url, req.session, trace, started, false);
            return failure(g.code, g.getMessage(), o);
        }
        if (slot == null) {
            JsonObject o = new JsonObject();
            decorate(o, null, req.url, req.session, trace, started, false);
            if (cancel.isCancelled()) {
                return failure("cancelled", "the app stopped waiting", o);
            }
            count("browse.timeout");
            return failure("timeout", "no hidden page became free within the timeout (at most " + MAX_PAGES + " at once)", o);
        }
        Answer answer;
        String first = req.url != null ? req.url : slot.page.loadedUrl();
        if (capture != null) capture.before(slot.page, first);
        try {
            answer = browse(slot, appId, req, started, cancel, trace);
        } catch (RuntimeException e) {
            slot.broken = true;
            JsonObject o = new JsonObject();
            decorate(o, slot.page, req.url, req.session, trace, started, false);
            answer = failure("page_crashed", "the hidden page failed: " + e, o);
        }
        if (capture != null) {
            try {
                capture.after(slot.page, first);
            } catch (RuntimeException ignore) {
                // the report goes without what could not be read
            }
        }
        release(slot, req.keep == null);
        return answer;
    }

    private void logBrowse(String appId, String origin, Answer a) {
        logBrowse(appId, origin, a, null);
    }

    /** {@code secrets}: cookie values scrubbed from the title and message (the debug run knows them). */
    private void logBrowse(String appId, String origin, Answer a, List<String> secrets) {
        JsonObject h = a.head;
        boolean ok = a.ok();
        List<String> blockers = new ArrayList<String>();
        if (h.has("blockers") && h.get("blockers").isJsonArray()) {
            for (com.google.gson.JsonElement e : h.getAsJsonArray("blockers")) blockers.add(e.getAsString());
        }
        String url = Util.str(h, "url");
        activity.append(appId, new ActivityLog.Entry(clock.wallMs(), "browse", origin, ok ? "ok" : Util.str(h, "error"))
                .url(url).status((int) Util.num(h, "status", 0)).ms(Util.num(h, "ms", 0)).blockers(blockers)
                .title(BrowseDebug.scrub(Util.str(h, "title"), secrets)).message(ok ? null : BrowseDebug.scrub(Util.str(h, "message"), secrets))
                .session(Util.str(h, "session")));
    }

    // MARK: app_browse_debug

    /** {@code app_browse_debug}'s outcome: the report and the page's JPEG (null when not asked for or not drawn). */
    public static final class DebugRun {
        public final JsonObject report;
        public final byte[] jpeg;

        public DebugRun(JsonObject report, byte[] jpeg) {
            this.report = report;
            this.jpeg = jpeg;
        }
    }

    /**
     * Runs a hidden-tab browse now, as the app {@code appId} would (null: no app; the page is the debug's own), and
     * reports what happened ({@link BrowseDebug#report}). With an app, the run goes into its activity log, origin
     * {@code debug}. Blocks for at most the request's timeout (plus the person's turn when interactive).
     */
    public DebugRun debugBrowse(String appId, BrowseDebug.Request debug, AgentCalls.Cancel cancel) {
        long started = clock.elapsedMs();
        final BrowseRequest req = debug.browseRequest();
        final Trace trace = new Trace();
        final String[] cookieHeaders = new String[3];
        final String[] text = {""};
        final JsonArray[] console = {new JsonArray()};
        final String[] ua = {null};
        final byte[][] jpeg = {null};
        final boolean screenshot = debug.screenshot;
        Answer answer = run(appId != null ? appId : DEBUG_APP, req, cancel, ORIGIN_DEBUG, started, trace, new Capture() {
            @Override
            public void before(HiddenPage page, String url) {
                cookieHeaders[0] = page.cookieHeader(url);
            }

            @Override
            public void after(HiddenPage page, String url) {
                // Cookies and console are the store's and Relay's own: read even from a broken page.
                boolean alive = !page.isCrashed() && !page.isFrozen();
                String at = alive ? page.url() : null;
                cookieHeaders[1] = page.cookieHeader(at != null && FetchRequest.isHttpUrl(at) ? at : url);
                // For the scrub only: what the session sends to the address asked for, too.
                cookieHeaders[2] = page.cookieHeader(url);
                console[0] = page.console();
                if (!alive) return; // a crashed or frozen page is never read (each read is bounded, ~2 s; the picture ~3 s)
                // More than the report keeps: it is scrubbed before it is cut.
                text[0] = page.text(BrowseDebug.MAX_TEXT_CHARS + 4_000);
                ua[0] = page.userAgent();
                if (screenshot) jpeg[0] = page.screenshotJpeg();
            }
        });
        long total = clock.elapsedMs() - started;
        JsonObject cookieReport = BrowseDebug.cookies(debug.url, cookieHeaders[0], cookieHeaders[1]);
        // The values, only to scrub them out of what the page showed or logged (never into the report).
        List<String> secrets = BrowseDebug.secrets(cookieHeaders[0], cookieHeaders[1], cookieHeaders[2]);
        cookieHeaders[0] = null;
        cookieHeaders[1] = null;
        cookieHeaders[2] = null;
        if (appId != null) logBrowse(appId, ORIGIN_DEBUG, answer, secrets);
        Boolean matched = req.waitFor == null ? null : Boolean.valueOf(Boolean.TRUE.equals(trace.waitMatched));
        JsonObject report = BrowseDebug.report(answer, debug.fn != null, trace.timings(total), matched, text[0], console[0],
                cookieReport, ua[0] != null ? ua[0] : env.userAgent(), secrets);
        note("browse debug " + (appId != null ? appId : "-") + " " + host(debug.url) + " → " + Util.str(report, "outcome") + ", " + total + " ms");
        return new DebugRun(report, jpeg[0]);
    }

    private static final class Gone extends Exception {
        final String code;

        Gone(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /**
     * A page for the call: the kept one (same key and session), a new one on the call's session, or (when 4 are alive)
     * the oldest idle kept one closed first; {@code neverEvict} (a card run) fails {@code busy} instead, so a background
     * check never costs an app its kept page.
     */
    private Slot acquire(String appId, BrowseRequest req, long deadline, AgentCalls.Cancel cancel, boolean neverEvict) throws Gone {
        while (!cancel.isCancelled()) {
            List<Slot> toClose = new ArrayList<Slot>();
            boolean create = false;
            synchronized (this) {
                for (Slot s : new ArrayList<Slot>(slots)) {
                    if ((s.broken || s.page.isCrashed()) && !s.busy) {
                        slots.remove(s);
                        toClose.add(s);
                    }
                }
                Slot kept = null;
                if (req.keep != null) {
                    for (Slot s : slots) {
                        if (keptMatches(s, appId, req)) kept = s;
                    }
                }
                if (kept != null) {
                    if (!kept.busy) {
                        kept.busy = true;
                        closeAll(toClose);
                        return kept;
                    }
                } else if (req.keep != null && req.url == null) {
                    closeAll(toClose);
                    throw new Gone("bad_args", "the kept page \"" + req.keep + "\" (session " + req.session
                            + ") is gone (closed, or idle for 5 minutes): pass a url");
                } else if (slots.size() < MAX_PAGES) {
                    create = true;
                } else {
                    Slot idle = null;
                    for (Slot s : slots) {
                        if (!s.busy && (idle == null || s.lastUsed < idle.lastUsed)) idle = s;
                    }
                    if (idle != null && neverEvict) {
                        closeAll(toClose);
                        throw new Gone("busy", "every hidden page (at most " + MAX_PAGES + ") is in use or kept by an app,"
                                + " and a card run never closes a kept page");
                    }
                    if (idle != null) {
                        slots.remove(idle);
                        toClose.add(idle);
                        note("browse: closing idle kept page " + idle.appId + "/" + (idle.key != null ? idle.key : "") + " for a new one");
                        create = true;
                    }
                }
            }
            closeAll(toClose);
            if (create) {
                HiddenPage page = factory.create(appId, req.keep, req.session);
                if (page == null) {
                    throw new Gone("load_failed", req.isolatedSession()
                            ? "Relay could not make an isolated hidden page (no window, or the separate store failed)"
                            : "Relay has no window for a hidden page (it is not running in front)");
                }
                Slot s = new Slot(appId, req.keep, req.session, page, clock.elapsedMs());
                s.busy = true;
                synchronized (this) {
                    slots.add(s);
                }
                return s;
            }
            if (clock.elapsedMs() >= deadline) {
                return null;
            }
            sleep(200);
        }
        return null;
    }

    /** A kept page answers a call of the same app, key AND session (an isolated page never serves a shared call). */
    static boolean keptMatches(Slot s, String appId, BrowseRequest req) {
        return s.appId.equals(appId) && req.keep != null && req.keep.equals(s.key) && s.session.equals(req.session);
    }

    private void closeAll(List<Slot> list) {
        for (Slot s : list) s.page.close();
    }

    private void release(Slot slot, boolean close) {
        boolean closeIt;
        synchronized (this) {
            slot.busy = false;
            slot.lastUsed = clock.elapsedMs();
            closeIt = close || slot.broken || slot.closeOnRelease || slot.page.isCrashed();
            if (closeIt) slots.remove(slot);
        }
        if (closeIt) slot.page.close();
    }

    /** Probes the page for a bot check and notes it in the watch; the challenge seen now. */
    private Challenge probe(HiddenPage page, Challenge.Watch watch) {
        Challenge c = Challenge.detect(page.challengeSignals());
        watch.observe(c, clock.elapsedMs());
        return c;
    }

    private Answer browse(Slot slot, String appId, BrowseRequest req, long started, AgentCalls.Cancel cancel, Trace trace) {
        HiddenPage page = slot.page;
        long[] deadline = {started + req.timeoutMs};
        JsonObject extra = new JsonObject();
        String appName = env.appName(appId);
        boolean reused = page.loadedUrl() != null;
        trace.phase = "load";
        long t = clock.elapsedMs();
        if (req.url != null && (!req.url.equals(page.loadedUrl()) || req.reload)) {
            String failure = page.load(req.url, remaining(deadline));
            trace.loadMs = clock.elapsedMs() - t;
            if (failure != null) {
                if (page.isCrashed()) {
                    slot.broken = true;
                    return fail(page, req, appId, extra, "page_crashed", "the page's renderer ended while it loaded", null, null, trace, started);
                }
                if (failure.equals("timeout")) {
                    extra.addProperty("load_timed_out", true);
                } else {
                    return fail(page, req, appId, extra, "load_failed", failure, null, null, trace, started);
                }
            }
        } else if (page.loadedUrl() == null) {
            return fail(page, req, appId, extra, "bad_args", "the kept page has no address yet: pass a url", null, null, trace, started);
        }
        extra.addProperty("reused", reused);
        trace.phase = "settle";
        t = clock.elapsedMs();
        page.settle(Math.min(SETTLE_MAX_MS, remaining(deadline)));
        trace.settleMs = clock.elapsedMs() - t;

        boolean showPending = req.show;
        int personRounds = 0;
        Challenge.Watch watch = new Challenge.Watch();
        outer:
        while (true) {
            trace.phase = "wait";
            if (cancel.isCancelled()) {
                return fail(page, req, appId, extra, "cancelled", "the app stopped waiting", null, null, trace, started);
            }
            if (page.isCrashed()) {
                slot.broken = true;
                return fail(page, req, appId, extra, "page_crashed", "the page's renderer ended", null, null, trace, started);
            }
            boolean satisfied = true;
            if (req.waitFor != null) {
                t = clock.elapsedMs();
                satisfied = page.check(req.waitFor, req.args, Math.min(5_000, remaining(deadline)));
                trace.waitMs += clock.elapsedMs() - t;
                if (satisfied) trace.waitMatched = true;
            }
            List<String> blockers = satisfied && req.waitFor != null ? Collections.<String>emptyList() : page.blockers();
            if (!satisfied) {
                probe(page, watch);
                // A bot check counts once it has lasted (JavaScript checks often pass by themselves).
                if (watch.persisted(clock.elapsedMs())) blockers = Challenge.union(blockers, watch.last().blockers());
            } else if (req.waitFor == null && blockers.isEmpty() && probe(page, watch).present) {
                // No waitFor: fn never runs on a check page. Wait for it to clear (then fn), or until it has lasted 6 s
                // (the person's turn), or until the deadline (needs_person even when it has not lasted 6 s yet).
                trace.phase = "wait";
                long waitStarted = clock.elapsedMs();
                Challenge c = watch.last();
                while (c.present && !watch.persisted(clock.elapsedMs()) && clock.elapsedMs() < deadline[0]) {
                    sleep(CHALLENGE_POLL_MS);
                    if (cancel.isCancelled() || page.isCrashed() || page.isFrozen()) break;
                    page.settle(Math.min(1_000, Math.max(0, deadline[0] - clock.elapsedMs())));
                    c = probe(page, watch);
                }
                trace.waitMs += clock.elapsedMs() - waitStarted;
                if (cancel.isCancelled() || page.isCrashed() || page.isFrozen()) continue;
                if (c.present) {
                    if (!watch.persisted(clock.elapsedMs())) {
                        return fail(page, req, appId, extra, "needs_person", "the page still shows a bot check on " + host(page.url()) + " (" + c.why
                                + ") at the timeout, so fn did not run; Relay does not get past bot checks", Challenge.union(page.blockers(), c.blockers()),
                                null, trace, started);
                    }
                    blockers = Challenge.union(page.blockers(), c.blockers());
                }
            }
            if (page.isFrozen()) {
                slot.broken = true;
                return fail(page, req, appId, extra, "page_frozen", "the page's JavaScript stopped answering", null, null, trace, started);
            }
            if (showPending || !blockers.isEmpty()) {
                trace.phase = "person";
                String names = join(blockers);
                if (personRounds >= 1) {
                    return fail(page, req, appId, extra, "needs_person", "the page still needs the person (" + names + ") after they had it", blockers, null, trace, started);
                }
                if (req.isolatedSession()) {
                    // The person's browser has the other store: what they would do there never reaches this page.
                    extra.addProperty("person", "not_shown");
                    return fail(page, req, appId, extra, "needs_person", blockers.isEmpty()
                            ? "opts.show cannot show an isolated session to the person (session: 'shared' can)"
                            : "the page needs the person (" + names + "), but it runs in an isolated session, which is never shown to the person"
                            + " (their browser has the other store, so what they did there would not reach this page)" + challengeNote(blockers, watch),
                            blockers, null, trace, started);
                }
                if (!req.interactive && !showPending) {
                    return fail(page, req, appId, extra, "needs_person", "the page needs the person: " + names + " (interactive: false)"
                            + challengeNote(blockers, watch), blockers, null, trace, started);
                }
                String shown = page.url();
                if (shown == null || shown.isEmpty() || shown.startsWith("about:")) shown = req.url != null ? req.url : page.loadedUrl();
                if (shown == null || person == null || !env.isForeground()) {
                    extra.addProperty("person", "not_shown");
                    return fail(page, req, appId, extra, "needs_person", "the page needs the person (" + names
                            + ") and Relay could not show it (in the background, or no window)", blockers, null, trace, started);
                }
                showPending = false;
                personRounds++;
                String host = host(shown);
                String reason = BrowseRequest.reason(blockers, host, appName);
                note("browse " + appId + ": showing " + host + " to the person (" + (blockers.isEmpty() ? "show" : names) + ")");
                long personStarted = clock.elapsedMs();
                String outcome = person.present(shown, appId, appName, reason, req.personTimeoutMs, cancel);
                long personMs = clock.elapsedMs() - personStarted;
                trace.personMs += personMs;
                deadline[0] += personMs;
                extra.addProperty("person", outcome != null ? outcome : "not_shown");
                extra.addProperty("person_ms", personMs);
                note("browse " + appId + ": the person " + (outcome != null ? outcome : "was not shown the page") + " after " + personMs + " ms");
                if (outcome == null) {
                    return fail(page, req, appId, extra, "needs_person", "the page needs the person (" + names
                            + ") and Relay could not show it (in the background, or no window)", blockers, null, trace, started);
                }
                if (outcome.equals("stopped")) {
                    return fail(page, req, appId, extra, "cancelled", "the person tapped Stop", blockers, null, trace, started);
                }
                if (outcome.equals("timeout")) {
                    return fail(page, req, appId, extra, "needs_person", "the person did not finish within personTimeout", blockers, null, trace, started);
                }
                if (outcome.equals("cancelled") || cancel.isCancelled()) {
                    return fail(page, req, appId, extra, "cancelled", "the app stopped waiting", null, null, trace, started);
                }
                // Load the address again: after a sign-in it shows what the app asked for.
                watch.reset();
                if (page.loadedUrl() != null) {
                    page.load(page.loadedUrl(), remaining(deadline));
                    page.settle(Math.min(SETTLE_MAX_MS, remaining(deadline)));
                }
                continue;
            }
            if (!satisfied) {
                trace.phase = "wait";
                int ticks = 0;
                long waitStarted = clock.elapsedMs();
                while (clock.elapsedMs() < deadline[0]) {
                    sleep(POLL_MS);
                    if (cancel.isCancelled() || page.isCrashed()) {
                        trace.waitMs += clock.elapsedMs() - waitStarted;
                        continue outer;
                    }
                    if (page.check(req.waitFor, req.args, Math.min(5_000, remaining(deadline)))) {
                        satisfied = true;
                        trace.waitMatched = true;
                        break;
                    }
                    if (page.isFrozen()) {
                        trace.waitMs += clock.elapsedMs() - waitStarted;
                        continue outer;
                    }
                    ticks++;
                    if (ticks % 4 == 0) {
                        probe(page, watch);
                        if (watch.persisted(clock.elapsedMs())) {
                            trace.waitMs += clock.elapsedMs() - waitStarted;
                            continue outer;
                        }
                    }
                    if (ticks % 6 == 0 && personRounds == 0 && !page.blockers().isEmpty()) {
                        trace.waitMs += clock.elapsedMs() - waitStarted;
                        continue outer;
                    }
                }
                trace.waitMs += clock.elapsedMs() - waitStarted;
                if (!satisfied) {
                    trace.waitMatched = false;
                    // A bot check still there as the wait ends is why: needs_person, not wait_timeout.
                    Challenge c = probe(page, watch);
                    if (c.present) {
                        List<String> b = Challenge.union(page.blockers(), c.blockers());
                        return fail(page, req, appId, extra, "needs_person", "the page shows a bot check on " + host(page.url())
                                + " (" + c.why + ") and waitFor never matched within the timeout; Relay does not get past bot checks"
                                + (req.interactive && !req.isolatedSession() ? "" : " (interactive: " + req.interactive + (req.isolatedSession() ? ", isolated session" : "") + ")"),
                                b, null, trace, started);
                    }
                    String what = req.waitFor.selector != null ? "no element matches " + req.waitFor.selector : "waitFor never returned a truthy value";
                    return fail(page, req, appId, extra, "wait_timeout", what + " within the timeout", page.blockers(), null, trace, started);
                }
            }
            break;
        }

        trace.phase = "run";
        t = clock.elapsedMs();
        HiddenPage.RunOutcome outcome = page.run(req.source, req.args, remaining(deadline));
        trace.runMs = clock.elapsedMs() - t;
        if (outcome.frozen) {
            slot.broken = true;
            return fail(page, req, appId, extra, "timeout", "fn did not finish within the timeout and the page's JavaScript stopped answering; the page was closed", null, null, trace, started);
        }
        if (outcome.valueJson == null) {
            JsonObject more = new JsonObject();
            if (outcome.stack != null && !outcome.stack.isEmpty()) more.addProperty("stack", outcome.stack);
            return fail(page, req, appId, extra, outcome.error, outcome.message, null, more, trace, started);
        }
        JsonObject meta = extra.deepCopy();
        meta.addProperty("ok", true);
        decorate(meta, page, req.url, req.session, trace, started, true);
        meta.addProperty("kept", req.keep != null);
        world(meta, req);
        count("browse.ok");
        note("browse " + appId + " " + host(page.url()) + " → ok, " + outcome.valueJson.length() + " chars of JSON, " + Util.num(meta, "ms", 0) + " ms"
                + (extra.has("person") ? ", person " + Util.str(extra, "person") : ""));
        return new Answer(meta, outcome.valueJson, null);
    }

    private static String challengeNote(List<String> blockers, Challenge.Watch watch) {
        if (!blockers.contains("challenge") || watch.last().why == null) return "";
        return "; a bot check (" + watch.last().why + ") lasted " + (Challenge.PERSIST_MS / 1000) + " s or more, and Relay does not get past bot checks";
    }

    /**
     * Every browse answer's common fields: {@code url} (the final address), {@code title}, {@code status} (the main
     * document's HTTP status, 0 when unknown), {@code ms}, {@code session}; a failure also {@code phase} (load, settle,
     * wait, run or person) and {@code waited_ms}.
     */
    private void decorate(JsonObject o, HiddenPage page, String requested, String session, Trace trace, long started, boolean ok) {
        String url = page != null ? page.url() : null;
        if (url == null || url.isEmpty() || url.startsWith("about:")) url = requested != null ? requested : page != null ? orEmpty(page.loadedUrl()) : "";
        o.addProperty("url", url);
        String title = page != null ? page.title() : null;
        o.addProperty("title", title != null ? title : "");
        o.addProperty("status", page != null ? page.status() : 0);
        o.addProperty("ms", clock.elapsedMs() - started);
        o.addProperty("session", session);
        if (!ok) {
            o.addProperty("phase", trace.phase);
            o.addProperty("waited_ms", trace.waitMs);
        }
    }

    /** §4.1: both worlds run in the page world on Android; the answer says what really happened. */
    private static void world(JsonObject o, BrowseRequest req) {
        o.addProperty("world", "page");
        if (req.isolated) {
            o.addProperty("world_requested", "isolated");
            o.addProperty("note", "Android has no isolated world: fn ran in the page world (it sees the site's JavaScript)");
        }
    }

    private Answer fail(HiddenPage page, BrowseRequest req, String appId, JsonObject extra, String code, String message, List<String> blockers,
                        JsonObject more, Trace trace, long started) {
        JsonObject o = extra.deepCopy();
        o.addProperty("ok", false);
        o.addProperty("error", code);
        o.addProperty("message", message);
        decorate(o, page, req.url, req.session, trace, started, false);
        if (blockers != null) {
            JsonArray b = new JsonArray();
            for (String s : blockers) b.add(s);
            o.add("blockers", b);
        }
        if (more != null) {
            for (Map.Entry<String, com.google.gson.JsonElement> e : more.entrySet()) o.add(e.getKey(), e.getValue());
        }
        world(o, req);
        count("browse." + code);
        note("browse " + appId + " " + host(req.url != null ? req.url : page.loadedUrl()) + " → " + code + ": " + message);
        return new Answer(o, null, null);
    }

    private long remaining(long[] deadline) {
        return Math.max(500, deadline[0] - clock.elapsedMs());
    }

    // MARK: Background tabs

    /**
     * {@link BackgroundTabs}: relay.browse's flow (load, settle, waitFor, blockers, the person's turn, fn) on a page the
     * caller owns, outside this pool (never counted, kept or closed here). {@code broken[0]}: the page is unusable after.
     */
    Answer browseOn(HiddenPage page, String appId, BrowseRequest req, AgentCalls.Cancel cancel, boolean[] broken) {
        long started = clock.elapsedMs();
        Slot slot = new Slot(appId, req.keep, req.session, page, started);
        slot.busy = true;
        Trace trace = new Trace();
        Answer answer;
        try {
            answer = browse(slot, appId, req, started, cancel, trace);
        } catch (RuntimeException e) {
            slot.broken = true;
            JsonObject o = new JsonObject();
            decorate(o, page, req.url, req.session, trace, started, false);
            answer = failure("page_crashed", "the background tab failed: " + e, o);
        }
        if (broken != null && broken.length > 0) broken[0] = slot.broken || page.isCrashed();
        return answer;
    }

    // MARK: Kept pages

    /** {@code relay.browse.close(key)}: the app's idle kept pages ({@code key} null: all); how many. */
    /** {@code relay.browse.close} from {@code origin}: a snapshot closes nothing (it never has kept pages). */
    public int closePages(String appId, String key, String origin) {
        return ORIGIN_SNAPSHOT.equals(origin) || ORIGIN_CARD.equals(origin) ? 0 : closePages(appId, key);
    }

    public int closePages(String appId, String key) {
        List<Slot> closing = new ArrayList<Slot>();
        synchronized (this) {
            for (Slot s : new ArrayList<Slot>(slots)) {
                if (s.appId.equals(appId) && !s.busy && (key == null || key.equals(s.key))) {
                    slots.remove(s);
                    closing.add(s);
                }
            }
        }
        closeAll(closing);
        return closing.size();
    }

    /** The app's last screen closed: its pages go (a busy one when its call ends). */
    public void closeApp(String appId) {
        int closed = closePages(appId, null);
        synchronized (this) {
            for (Slot s : slots) {
                if (s.appId.equals(appId)) s.closeOnRelease = true;
            }
        }
        if (closed > 0) note("browse: " + appId + "'s last screen closed, closed " + closed + " kept page(s)");
    }

    /** A memory trim: idle pages go first. */
    public int trimMemory() {
        List<Slot> closing = new ArrayList<Slot>();
        synchronized (this) {
            for (Slot s : new ArrayList<Slot>(slots)) {
                if (!s.busy) {
                    slots.remove(s);
                    closing.add(s);
                }
            }
        }
        closeAll(closing);
        if (!closing.isEmpty()) note("browse: memory trim, closed " + closing.size() + " idle kept page(s)");
        return closing.size();
    }

    /** Kept pages idle for 5 minutes, and broken ones, close (every 30 s while pages are alive). */
    public int sweep() {
        long now = clock.elapsedMs();
        List<Slot> closing = new ArrayList<Slot>();
        synchronized (this) {
            for (Slot s : new ArrayList<Slot>(slots)) {
                if (!s.busy && (now - s.lastUsed > KEPT_IDLE_MS || s.broken || s.page.isCrashed())) {
                    slots.remove(s);
                    closing.add(s);
                    note("browse: kept page " + s.appId + "/" + (s.key != null ? s.key : "") + (s.broken || s.page.isCrashed() ? " broken" : " idle for 5 min") + ", closed");
                }
            }
        }
        closeAll(closing);
        return closing.size();
    }

    public synchronized int pages() {
        return slots.size();
    }

    // MARK: State

    private synchronized void count(String key) {
        Integer n = stats.get(key);
        stats.put(key, n == null ? 1 : n + 1);
    }

    public synchronized int stat(String key) {
        Integer n = stats.get(key);
        return n == null ? 0 : n;
    }

    public synchronized void note(String text) {
        log.add(stamp(clock.wallMs()) + " " + text);
        while (log.size() > 80) log.remove(0);
    }

    static String stamp(long wallMs) {
        java.text.SimpleDateFormat f = new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.ROOT);
        return f.format(new java.util.Date(wallMs));
    }

    /** The debug state's {@code native}: pages, stats, log, userAgent. */
    public JsonObject debugState() {
        List<Slot> copy;
        JsonObject o = new JsonObject();
        synchronized (this) {
            copy = new ArrayList<Slot>(slots);
            JsonObject s = new JsonObject();
            for (Map.Entry<String, Integer> e : stats.entrySet()) s.addProperty(e.getKey(), e.getValue());
            o.add("stats", s);
            JsonArray l = new JsonArray();
            for (String line : log) l.add(line);
            o.add("log", l);
        }
        long now = clock.elapsedMs();
        JsonArray pages = new JsonArray();
        for (Slot s : copy) {
            JsonObject p = s.page.debugState();
            p.addProperty("app", s.appId);
            p.addProperty("keep", s.key != null ? s.key : "");
            p.addProperty("busy", s.busy);
            p.addProperty("idle_s", (now - s.lastUsed) / 1000);
            pages.add(p);
        }
        o.add("pages", pages);
        o.addProperty("userAgent", env.userAgent());
        return o;
    }

    // MARK: Helpers

    private Answer failure(String code, String message, JsonObject extra) {
        JsonObject o = extra != null ? extra.deepCopy() : new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", code);
        o.addProperty("message", message);
        return new Answer(o, null, null);
    }

    private void sleep(long ms) {
        try {
            clock.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    static String host(String url) {
        if (url == null) return "";
        try {
            String h = new URI(url).getHost();
            return h != null ? h : "the site";
        } catch (Exception e) {
            return "the site";
        }
    }

    static String path(String url) {
        try {
            String p = new URI(url).getRawPath();
            return p != null ? p : "";
        } catch (Exception e) {
            return "";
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

    private static String orEmpty(String s) {
        return s != null ? s : "";
    }
}
