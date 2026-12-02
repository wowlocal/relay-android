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
 * session's lanes. Android has no isolated world (§4.1): {@code world: 'isolated'} runs in the page world and the
 * answer says so ({@code world: "page"}, {@code world_requested: "isolated"}).
 */
public final class NativeHelpers {
    public static final int MAX_PAGES = 4;
    public static final long KEPT_IDLE_MS = 300_000;
    public static final long POLL_MS = 250;
    public static final int SETTLE_QUIET_MS = 350;
    public static final long SETTLE_MAX_MS = 8_000;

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

    private static final class Slot {
        final String appId;
        final String key;
        final HiddenPage page;
        boolean busy;
        long lastUsed;
        boolean broken;
        boolean closeOnRelease;

        Slot(String appId, String key, HiddenPage page, long now) {
            this.appId = appId;
            this.key = key;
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

    public NativeHelpers(NativeFetch fetch, BrowserCookies cookies, HiddenPage.Factory factory, HiddenPage.Person person, Environment env, Clock clock) {
        this.fetch = fetch;
        this.cookies = cookies;
        this.factory = factory;
        this.person = person;
        this.env = env;
        this.clock = clock;
    }

    // MARK: relay.fetch

    public Answer fetch(String appId, JsonObject descriptor, byte[] body, AgentCalls.Cancel cancel, NativeFetch.CallHolder holder) {
        FetchRequest.Parsed parsed = FetchRequest.parse(descriptor);
        if (parsed.request == null) {
            count("fetch." + parsed.error);
            return failure(parsed.error, parsed.message, null);
        }
        FetchRequest req = parsed.request;
        NativeFetch.Result r = fetch.fetch(req, body, cookies, env.userAgent(), env.acceptLanguage(), cancel, holder);
        String host = host(req.url);
        if (!r.ok()) {
            count("fetch." + r.error);
            note("fetch " + appId + " " + req.method + " " + host + " → " + r.error + ": " + r.message);
            return failure(r.error, r.message, r.meta);
        }
        count("fetch.ok");
        note("fetch " + appId + " " + req.method + " " + host + Util.prefix(path(req.url), 60) + " → " + Util.num(r.meta, "status", 0)
                + ", " + r.body.length + " bytes, " + Util.num(r.meta, "ms", 0) + " ms, cookies saved " + Util.num(r.meta, "cookies_saved", 0));
        JsonObject head = r.meta.deepCopy();
        head.addProperty("ok", true);
        return new Answer(head, null, r.body);
    }

    // MARK: relay.browse

    public Answer browse(String appId, JsonObject descriptor, AgentCalls.Cancel cancel) {
        BrowseRequest.Parsed parsed = BrowseRequest.parse(descriptor);
        if (parsed.request == null) {
            count("browse." + parsed.error);
            return failure(parsed.error, parsed.message, null);
        }
        BrowseRequest req = parsed.request;
        long started = clock.elapsedMs();
        Slot slot;
        try {
            slot = acquire(appId, req, started + req.timeoutMs, cancel);
        } catch (Gone g) {
            count("browse." + g.code);
            return failure(g.code, g.getMessage(), null);
        }
        if (slot == null) {
            if (cancel.isCancelled()) {
                return failure("cancelled", "the app stopped waiting", null);
            }
            count("browse.timeout");
            return failure("timeout", "no hidden page became free within the timeout (at most " + MAX_PAGES + " at once)", null);
        }
        Answer answer;
        try {
            answer = browse(slot, appId, req, started, cancel);
        } catch (RuntimeException e) {
            slot.broken = true;
            answer = failure("page_crashed", "the hidden page failed: " + e, null);
        }
        release(slot, req.keep == null);
        return answer;
    }

    private static final class Gone extends Exception {
        final String code;

        Gone(String code, String message) {
            super(message);
            this.code = code;
        }
    }

    /** A page for the call: the kept one, a new one, or (when 4 are alive) the oldest idle kept one closed first. */
    private Slot acquire(String appId, BrowseRequest req, long deadline, AgentCalls.Cancel cancel) throws Gone {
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
                        if (s.appId.equals(appId) && req.keep.equals(s.key)) kept = s;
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
                    throw new Gone("bad_args", "the kept page \"" + req.keep + "\" is gone (closed, or idle for 5 minutes): pass a url");
                } else if (slots.size() < MAX_PAGES) {
                    create = true;
                } else {
                    Slot idle = null;
                    for (Slot s : slots) {
                        if (!s.busy && (idle == null || s.lastUsed < idle.lastUsed)) idle = s;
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
                HiddenPage page = factory.create(appId, req.keep);
                if (page == null) {
                    throw new Gone("load_failed", "Relay has no window for a hidden page (it is not running in front)");
                }
                Slot s = new Slot(appId, req.keep, page, clock.elapsedMs());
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

    private Answer browse(Slot slot, String appId, BrowseRequest req, long started, AgentCalls.Cancel cancel) {
        HiddenPage page = slot.page;
        long[] deadline = {started + req.timeoutMs};
        JsonObject extra = new JsonObject();
        String appName = env.appName(appId);
        boolean reused = page.loadedUrl() != null;
        if (req.url != null && (!req.url.equals(page.loadedUrl()) || req.reload)) {
            String failure = page.load(req.url, remaining(deadline));
            if (failure != null) {
                if (page.isCrashed()) {
                    slot.broken = true;
                    return fail(page, req, appId, extra, "page_crashed", "the page's renderer ended while it loaded", null, null);
                }
                if (failure.equals("timeout")) {
                    extra.addProperty("load_timed_out", true);
                } else {
                    return fail(page, req, appId, extra, "load_failed", failure, null, null);
                }
            }
        } else if (page.loadedUrl() == null) {
            return fail(page, req, appId, extra, "bad_args", "the kept page has no address yet: pass a url", null, null);
        }
        extra.addProperty("reused", reused);
        page.settle(Math.min(SETTLE_MAX_MS, remaining(deadline)));

        boolean showPending = req.show;
        int personRounds = 0;
        outer:
        while (true) {
            if (cancel.isCancelled()) {
                return fail(page, req, appId, extra, "cancelled", "the app stopped waiting", null, null);
            }
            if (page.isCrashed()) {
                slot.broken = true;
                return fail(page, req, appId, extra, "page_crashed", "the page's renderer ended", null, null);
            }
            boolean satisfied = true;
            if (req.waitFor != null) {
                satisfied = page.check(req.waitFor, req.args, Math.min(5_000, remaining(deadline)));
            }
            List<String> blockers = satisfied && req.waitFor != null ? Collections.<String>emptyList() : page.blockers();
            if (page.isFrozen()) {
                slot.broken = true;
                return fail(page, req, appId, extra, "page_frozen", "the page's JavaScript stopped answering", null, null);
            }
            if (showPending || !blockers.isEmpty()) {
                String names = join(blockers);
                if (personRounds >= 1) {
                    return fail(page, req, appId, extra, "needs_person", "the page still needs the person (" + names + ") after they had it", blockers, null);
                }
                if (!req.interactive && !showPending) {
                    return fail(page, req, appId, extra, "needs_person", "the page needs the person: " + names + " (interactive: false)", blockers, null);
                }
                String shown = page.url();
                if (shown == null || shown.isEmpty() || shown.startsWith("about:")) shown = req.url != null ? req.url : page.loadedUrl();
                if (shown == null || person == null || !env.isForeground()) {
                    extra.addProperty("person", "not_shown");
                    return fail(page, req, appId, extra, "needs_person", "the page needs the person (" + names
                            + ") and Relay could not show it (in the background, or no window)", blockers, null);
                }
                showPending = false;
                personRounds++;
                String host = host(shown);
                String reason = BrowseRequest.reason(blockers, host, appName);
                note("browse " + appId + ": showing " + host + " to the person (" + (blockers.isEmpty() ? "show" : names) + ")");
                long personStarted = clock.elapsedMs();
                String outcome = person.present(shown, appId, appName, reason, req.personTimeoutMs, cancel);
                long personMs = clock.elapsedMs() - personStarted;
                deadline[0] += personMs;
                extra.addProperty("person", outcome != null ? outcome : "not_shown");
                extra.addProperty("person_ms", personMs);
                note("browse " + appId + ": the person " + (outcome != null ? outcome : "was not shown the page") + " after " + personMs + " ms");
                if (outcome == null) {
                    return fail(page, req, appId, extra, "needs_person", "the page needs the person (" + names
                            + ") and Relay could not show it (in the background, or no window)", blockers, null);
                }
                if (outcome.equals("stopped")) {
                    return fail(page, req, appId, extra, "cancelled", "the person tapped Stop", blockers, null);
                }
                if (outcome.equals("timeout")) {
                    return fail(page, req, appId, extra, "needs_person", "the person did not finish within personTimeout", blockers, null);
                }
                if (outcome.equals("cancelled") || cancel.isCancelled()) {
                    return fail(page, req, appId, extra, "cancelled", "the app stopped waiting", null, null);
                }
                // Load the address again: after a sign-in it shows what the app asked for.
                if (page.loadedUrl() != null) {
                    page.load(page.loadedUrl(), remaining(deadline));
                    page.settle(Math.min(SETTLE_MAX_MS, remaining(deadline)));
                }
                continue;
            }
            if (!satisfied) {
                int ticks = 0;
                while (clock.elapsedMs() < deadline[0]) {
                    sleep(POLL_MS);
                    if (cancel.isCancelled() || page.isCrashed()) {
                        continue outer;
                    }
                    if (page.check(req.waitFor, req.args, Math.min(5_000, remaining(deadline)))) {
                        satisfied = true;
                        break;
                    }
                    if (page.isFrozen()) {
                        continue outer;
                    }
                    ticks++;
                    if (ticks % 6 == 0 && personRounds == 0 && !page.blockers().isEmpty()) {
                        continue outer;
                    }
                }
                if (!satisfied) {
                    String what = req.waitFor.selector != null ? "no element matches " + req.waitFor.selector : "waitFor never returned a truthy value";
                    return fail(page, req, appId, extra, "wait_timeout", what + " within the timeout", page.blockers(), null);
                }
            }
            break;
        }

        HiddenPage.RunOutcome outcome = page.run(req.source, req.args, remaining(deadline));
        long ms = clock.elapsedMs() - started;
        extra.addProperty("ms", ms);
        if (outcome.frozen) {
            slot.broken = true;
            return fail(page, req, appId, extra, "timeout", "fn did not finish within the timeout and the page's JavaScript stopped answering; the page was closed", null, null);
        }
        if (outcome.valueJson == null) {
            JsonObject more = new JsonObject();
            if (outcome.stack != null && !outcome.stack.isEmpty()) more.addProperty("stack", outcome.stack);
            return fail(page, req, appId, extra, outcome.error, outcome.message, null, more);
        }
        JsonObject meta = extra.deepCopy();
        meta.addProperty("ok", true);
        meta.addProperty("url", orEmpty(page.url()));
        meta.addProperty("title", orEmpty(page.title()));
        meta.addProperty("status", page.status());
        meta.addProperty("kept", req.keep != null);
        world(meta, req);
        count("browse.ok");
        note("browse " + appId + " " + host(page.url()) + " → ok, " + outcome.valueJson.length() + " chars of JSON, " + ms + " ms"
                + (extra.has("person") ? ", person " + Util.str(extra, "person") : ""));
        return new Answer(meta, outcome.valueJson, null);
    }

    /** §4.1: both worlds run in the page world on Android; the answer says what really happened. */
    private static void world(JsonObject o, BrowseRequest req) {
        o.addProperty("world", "page");
        if (req.isolated) {
            o.addProperty("world_requested", "isolated");
            o.addProperty("note", "Android has no isolated world: fn ran in the page world (it sees the site's JavaScript)");
        }
    }

    private Answer fail(HiddenPage page, BrowseRequest req, String appId, JsonObject extra, String code, String message, List<String> blockers, JsonObject more) {
        JsonObject o = extra.deepCopy();
        o.addProperty("ok", false);
        o.addProperty("error", code);
        o.addProperty("message", message);
        String url = page.url();
        o.addProperty("url", url != null && !url.isEmpty() && !url.startsWith("about:") ? url : req.url != null ? req.url : orEmpty(page.loadedUrl()));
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

    // MARK: Kept pages

    /** {@code relay.browse.close(key)}: the app's idle kept pages ({@code key} null: all); how many. */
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
