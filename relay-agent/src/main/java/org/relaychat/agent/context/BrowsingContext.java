package org.relaychat.agent.context;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.policy.UrlParts;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.AgentResult;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * What the person looked at in Relay, so a bot they ask in its DM knows (docs/relay-agent-browser.md, "Browsing
 * context"; iOS {@code RelayBrowsingContext.swift} and the coordinator's {@code takeSnapshot} / {@code readPageText}).
 * One per account, saved as JSON through a {@link FileStore} ({@code relay-browsing/<userId>.json}):
 *
 * <ul>
 *   <li>visits, a ring of 30: address and title as they change, one entry per origin and path, with who drove;</li>
 *   <li>kept pages, the last 6: visible text (2,000), the whole page (8,000), the selection (500);</li>
 *   <li>the bot app used last;</li>
 *   <li>per DM, the signature of the context last attached there.</li>
 * </ul>
 *
 * The descriptor ({@code props.relay_context}) is built with {@link #prepare} and counted as told with
 * {@link #commit} once the post went out (iOS counted it while building; a post that then failed went without it).
 * Thread-safe: the browser feeds it on the main thread, the post hook reads it on Relay's write thread.
 */
public final class BrowsingContext {
    public static final int MAX_VISITS = 30;
    public static final int MAX_SNAPSHOTS = 6;
    /** Pages and apps older than this when the person writes are left out. */
    public static final long MAX_AGE_MS = 6L * 3600 * 1000;
    public static final int MAX_DESCRIPTOR_BYTES = 2048;
    public static final int VISIBLE_CHARS = 2000;
    public static final int TEXT_CHARS = 8000;
    public static final int SELECTION_CHARS = 500;
    /** A close right after a minimize does not read the page twice (iOS 1.5 s). */
    public static final long SNAPSHOT_DEBOUNCE_MS = 1500;

    public static final String KIND_WEB = "web";
    public static final String KIND_INSTANT = "instant";
    public static final String KIND_DOCUMENT = "document";

    public static final class Visit {
        public final String url;
        public final String title;
        /** web, instant (Instant View), document. */
        public final String kind;
        /** Origin and path: visits of one page coalesce. */
        public final String key;
        public final long firstAt;
        public final long lastAt;
        /** person, or bot while a bot's command drove the browser. */
        public final String driver;
        public final String bot;
        /**
         * Parallel tasks: the bot's task title ("" when none) and the channel of the task's commands (the bot's DM, where
         * the title may be told), for a bot's visit.
         */
        public final String task;
        public final String channel;

        public Visit(String url, String title, String kind, String key, long firstAt, long lastAt, String driver, String bot) {
            this(url, title, kind, key, firstAt, lastAt, driver, bot, null, null);
        }

        public Visit(String url, String title, String kind, String key, long firstAt, long lastAt, String driver, String bot, String task, String channel) {
            this.task = task != null ? task : "";
            this.channel = channel != null ? channel : "";
            this.url = url;
            this.title = title != null ? title : "";
            this.kind = kind != null ? kind : KIND_WEB;
            this.key = key;
            this.firstAt = firstAt;
            this.lastAt = lastAt;
            this.driver = driver != null ? driver : "person";
            this.bot = bot;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("url", url);
            o.addProperty("title", title);
            o.addProperty("kind", kind);
            o.addProperty("key", key);
            o.addProperty("firstAt", firstAt);
            o.addProperty("lastAt", lastAt);
            o.addProperty("driver", driver);
            if (bot != null) o.addProperty("bot", bot);
            if (!task.isEmpty()) o.addProperty("task", task);
            if (!channel.isEmpty()) o.addProperty("channel", channel);
            return o;
        }

        static Visit fromJson(JsonObject o) {
            String url = Util.str(o, "url");
            String key = Util.str(o, "key");
            if (url == null || key == null) return null;
            return new Visit(url, Util.str(o, "title"), Util.str(o, "kind"), key, Util.num(o, "firstAt", 0),
                    Util.num(o, "lastAt", 0), Util.str(o, "driver"), Util.str(o, "bot"), Util.str(o, "task"), Util.str(o, "channel"));
        }
    }

    /** The text of a page as the person left it. */
    public static final class Snapshot {
        public final String url;
        public final String title;
        public final String key;
        public final long at;
        public final String viewport;
        public final String text;
        public final String selection;
        /** minimize, close, background, page_text. */
        public final String reason;

        public Snapshot(String url, String title, String key, long at, String viewport, String text, String selection, String reason) {
            this.url = url;
            this.title = title != null ? title : "";
            this.key = key;
            this.at = at;
            this.viewport = viewport != null ? viewport : "";
            this.text = text != null ? text : "";
            this.selection = selection;
            this.reason = reason != null ? reason : "close";
        }

        /**
         * A page read now (iOS {@code readPage}): the visible text cut at 2,000 characters, the whole page at 8,000, the
         * selection (up to 2,000 read from the page) made one line of at most 500, or none when empty.
         */
        public static Snapshot capture(String url, String title, String visibleText, String fullText, String rawSelection,
                                       String reason, long at) {
            String selection = rawSelection != null ? oneLine(Util.prefix(rawSelection, 2000), SELECTION_CHARS) : "";
            return new Snapshot(url, title, key(url), at, Util.prefix(visibleText, VISIBLE_CHARS),
                    Util.prefix(fullText, TEXT_CHARS), selection.isEmpty() ? null : selection, reason);
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("url", url);
            o.addProperty("title", title);
            o.addProperty("key", key);
            o.addProperty("at", at);
            o.addProperty("viewport", viewport);
            o.addProperty("text", text);
            if (selection != null) o.addProperty("selection", selection);
            o.addProperty("reason", reason);
            return o;
        }

        static Snapshot fromJson(JsonObject o) {
            String url = Util.str(o, "url");
            String key = Util.str(o, "key");
            if (url == null || key == null) return null;
            return new Snapshot(url, Util.str(o, "title"), key, Util.num(o, "at", 0), Util.str(o, "viewport"),
                    Util.str(o, "text"), Util.str(o, "selection"), Util.str(o, "reason"));
        }
    }

    public static final class AppUse {
        public final String id;
        public final String name;
        public final String bot;
        public final boolean open;
        public final long at;

        public AppUse(String id, String name, String bot, boolean open, long at) {
            this.id = id;
            this.name = name != null ? name : id;
            this.bot = bot;
            this.open = open;
            this.at = at;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("name", name);
            if (bot != null) o.addProperty("bot", bot);
            o.addProperty("open", open);
            o.addProperty("at", at);
            return o;
        }

        static AppUse fromJson(JsonObject o) {
            String id = Util.str(o, "id");
            if (id == null) return null;
            return new AppUse(id, Util.str(o, "name"), Util.str(o, "bot"), Util.bool(o, "open", false), Util.num(o, "at", 0));
        }
    }

    /** A descriptor built for one DM and not yet counted as told there ({@link #commit} after the post went out). */
    public static final class Prepared {
        public final String channelId;
        /** {@code props.relay_context}: an object (iOS decodes its bytes back to an object for the props). */
        public final JsonObject json;
        /** The serialized form, at most 2 KB (unless a single page alone is larger). */
        public final byte[] bytes;
        final String signature;
        final int generation;

        Prepared(String channelId, JsonObject json, byte[] bytes, String signature, int generation) {
            this.channelId = channelId;
            this.json = json;
            this.bytes = bytes;
            this.signature = signature;
            this.generation = generation;
        }
    }

    /** The live browser, for {@code page_text}: the page it shows and a blocking read of its text. */
    public interface LivePage {
        /** The address it shows now (null or {@code about:blank}: nothing). */
        String url();

        boolean minimized();

        /**
         * Reads the page now (visible text, full text, selection; {@link Snapshot#capture}); null when it could not be
         * read in time (a paused or stuck page: the kept copy answers, never {@code page_frozen}, §8.3).
         */
        Snapshot read();
    }

    private final FileStore files;
    private final String path;
    private final String deviceId;
    private final Clock clock;

    private final List<Visit> visits = new ArrayList<Visit>();
    private final List<Snapshot> snapshots = new ArrayList<Snapshot>();
    private AppUse app;
    private final Map<String, String> attached = new TreeMap<String, String>();
    /** Bumped by {@link #clear}: a descriptor prepared before a clear is not committed after it. */
    private int generation;

    private WeakReference<Object> liveScreen;
    private String liveKey;
    /** foreground, minimized, background. */
    private String liveState = "foreground";
    /** When each page was last kept (elapsed ms), so a close right after a minimize does not read it twice. */
    private final Map<String, Long> lastCaptureAt = new HashMap<String, Long>();

    /** {@code path}: the file in {@code files} (Relay: {@code relay-browsing/<userId>.json}). */
    public BrowsingContext(FileStore files, String path, String deviceId, Clock clock) {
        this.files = files;
        this.path = path;
        this.deviceId = deviceId;
        this.clock = clock;
        load();
    }

    // MARK: keys and text

    /** Origin and path, lower-cased scheme and host, no query or fragment; the URL itself when it has no host. */
    public static String key(String url) {
        UrlParts u = UrlParts.parse(url);
        if (u == null || u.host == null) {
            return url;
        }
        String host = u.host.indexOf(':') >= 0 ? "[" + u.host + "]" : u.host;
        String key = u.scheme + "://" + host;
        if (u.port >= 0) {
            key += ":" + u.port;
        }
        return key + (u.path.isEmpty() ? "/" : u.path);
    }

    /** iOS {@code oneLine}: white space runs become one space; longer than {@code limit}: cut with an ellipsis. */
    public static String oneLine(String text, int limit) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(Math.min(text.length(), limit * 2 + 8));
        boolean space = false;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp) || cp == 0x85) {
                space = out.length() > 0;
                continue;
            }
            if (space) {
                out.append(' ');
                space = false;
            }
            out.appendCodePoint(cp);
        }
        String line = out.toString();
        return Util.length(line) <= limit ? line : Util.prefix(line, limit - 1) + "…";
    }

    // MARK: feeding

    /**
     * The browser shows {@code url} (a new address or title). A visit of the same origin and path as the newest one
     * updates it; a bot's driving is recorded as such. {@code screen}: the browser (an opaque token, held weakly).
     */
    public void recordVisit(String url, String title, String kind, String driver, String bot, Object screen) {
        recordVisit(url, title, kind, driver, bot, null, null, screen);
    }

    /**
     * As above with the bot's task (parallel tasks, docs relay-agent-tasks.md "The browsing context"): a visit records
     * {@code {driver, bot, task}} and coalesces with the newest only when all three match, so tasks never overwrite each
     * other's attribution; a bot's visit never becomes the live browser (that is the person's).
     */
    public void recordVisit(String url, String title, String kind, String driver, String bot, String task, String channel, Object screen) {
        if (url == null || url.isEmpty() || url.equals("about:blank")) {
            return;
        }
        String key = key(url);
        long now = clock.wallMs();
        String t = Util.prefix(title != null ? title : "", 200);
        boolean byBot = "bot".equals(driver);
        String who = byBot ? bot : null;
        String what = byBot && task != null ? task : "";
        String where = byBot && channel != null ? channel : "";
        synchronized (this) {
            if (!byBot) {
                liveScreen = screen != null ? new WeakReference<Object>(screen) : null;
                liveKey = key;
            }
            Visit last = null;
            int lastIndex = -1;
            // The newest visit of the same driver, bot and task (a task's visits never coalesce with another's).
            for (int i = visits.size() - 1; i >= 0 && i >= visits.size() - 3; i--) {
                Visit v = visits.get(i);
                if (v.driver.equals(byBot ? "bot" : "person") && eq(v.bot, who) && v.task.equals(what)) {
                    last = v;
                    lastIndex = i;
                    break;
                }
            }
            if (last != null && last.key.equals(key) && lastIndex == visits.size() - 1) {
                visits.set(lastIndex, new Visit(url, t.isEmpty() ? last.title : t, kind, key, last.firstAt, now, last.driver, last.bot, last.task,
                        where.isEmpty() ? last.channel : where));
            } else if (last != null && last.key.equals(key) && !byBot) {
                visits.set(lastIndex, new Visit(url, t.isEmpty() ? last.title : t, kind, key, last.firstAt, now, last.driver, last.bot, last.task, last.channel));
            } else {
                visits.add(new Visit(url, t, kind, key, now, now, byBot ? "bot" : "person", who, what, where));
                while (visits.size() > MAX_VISITS) visits.remove(0);
            }
        }
        save();
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    /** Where the live browser is now: foreground, minimized, background; closed lets it go. */
    public synchronized void setLiveState(String state, Object screen, String currentUrl) {
        Object live = liveScreen != null ? liveScreen.get() : null;
        if ("closed".equals(state)) {
            if (live == screen) {
                liveScreen = null;
            }
            return;
        }
        if (live == screen || live == null) {
            liveScreen = new WeakReference<Object>(screen);
            liveState = state;
            if (currentUrl != null && !currentUrl.isEmpty()) {
                liveKey = key(currentUrl);
            }
        }
    }

    public void touchLastVisit(String key) {
        long now = clock.wallMs();
        synchronized (this) {
            for (int i = visits.size() - 1; i >= 0; i--) {
                Visit v = visits.get(i);
                if (v.key.equals(key)) {
                    visits.set(i, new Visit(v.url, v.title, v.kind, v.key, v.firstAt, now, v.driver, v.bot));
                    break;
                }
            }
        }
        save();
    }

    /**
     * Whether to read the page a browser shows now (iOS {@code takeSnapshot}'s guards): a web page in the history
     * (a page left open across Clear Browsing History stays forgotten), not read in the last 1.5 s. Moves the visit's
     * "last seen" either way, as iOS does.
     */
    public boolean beginCapture(String url, String kind) {
        if (url == null || url.isEmpty() || url.equals("about:blank") || !KIND_WEB.equals(kind)) {
            return false;
        }
        String key = key(url);
        if (visit(key) == null) {
            return false;
        }
        touchLastVisit(key);
        synchronized (this) {
            Long last = lastCaptureAt.get(key);
            long now = clock.elapsedMs();
            if (last != null && now - last < SNAPSHOT_DEBOUNCE_MS) {
                return false;
            }
            lastCaptureAt.put(key, now);
        }
        return true;
    }

    public void addSnapshot(Snapshot snapshot) {
        // A bot's page is not the person's browsing: its text is never kept (page_text with its address would hand
        // one bot's task page to another after it closed; AGENT-TASKS.md "The browsing context", iOS c843eaf9b8).
        if (botPage(snapshot.key, snapshot.url)) return;
        synchronized (this) {
            for (int i = snapshots.size() - 1; i >= 0; i--) {
                if (snapshots.get(i).key.equals(snapshot.key)) snapshots.remove(i);
            }
            snapshots.add(snapshot);
            while (snapshots.size() > MAX_SNAPSHOTS) snapshots.remove(0);
        }
        save();
    }

    /** A bot app's screen appeared ({@code open}) or went away, or one of its interactive widgets was used. */
    public void recordApp(String id, String name, String bot, boolean open) {
        long now = clock.wallMs();
        synchronized (this) {
            app = new AppUse(id, name, bot, open, now);
        }
        save();
    }

    /** Clear Browsing History: visits, kept texts, the app, and what each DM was told. */
    public void clear() {
        synchronized (this) {
            liveScreen = null;
            liveKey = null;
            visits.clear();
            snapshots.clear();
            app = null;
            attached.clear();
            lastCaptureAt.clear();
            generation++;
        }
        save();
    }

    // MARK: reading

    /** The newest kept copy of {@code key}'s page, or the newest of all when {@code key} is null. */
    public synchronized Snapshot snapshot(String key) {
        for (int i = snapshots.size() - 1; i >= 0; i--) {
            if (key == null || snapshots.get(i).key.equals(key)) return snapshots.get(i);
        }
        return null;
    }

    /** Whether the newest visit of {@code key} is a bot's (its text is never kept or served). */
    public synchronized boolean botPage(String key) {
        Visit v = visit(key);
        return v != null && "bot".equals(v.driver);
    }

    /**
     * Whether the page at {@code url} is a bot's: the newest visit of exactly that address decides (a bot's visit of
     * another address with the same key never drops the person's copy); without one, the newest visit of the key.
     */
    public synchronized boolean botPage(String key, String url) {
        if (url != null) {
            for (int i = visits.size() - 1; i >= 0; i--) {
                Visit v = visits.get(i);
                if (url.equals(v.url)) return "bot".equals(v.driver);
            }
        }
        return botPage(key);
    }

    /**
     * Whether {@code v} may be told to the bot whose commands come from {@code askingChannel}: the person's visits,
     * and that bot's own (its task channel); never another bot's.
     */
    static boolean visibleTo(Visit v, String askingChannel) {
        return !"bot".equals(v.driver) || (askingChannel != null && !askingChannel.isEmpty() && askingChannel.equals(v.channel));
    }

    /** A bot's address as the context tells it: no query or fragment (tokens and ids stay out of the post). */
    static String withoutQuery(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        int h = url.indexOf('#');
        int cut = q < 0 ? h : h < 0 ? q : Math.min(q, h);
        return cut < 0 ? url : url.substring(0, cut);
    }

    public synchronized Visit visit(String key) {
        for (int i = visits.size() - 1; i >= 0; i--) {
            if (visits.get(i).key.equals(key)) return visits.get(i);
        }
        return null;
    }

    public synchronized List<Visit> visits() {
        return new ArrayList<Visit>(visits);
    }

    public synchronized AppUse app() {
        return app;
    }

    // MARK: the descriptor

    /**
     * The descriptor for a post in {@code channelId} (a DM with a bot): null when there is nothing to say or it is what
     * that DM was told last. Nothing is counted as told until {@link #commit}.
     */
    public Prepared prepare(String channelId) {
        return build(channelId, true);
    }

    /** The post carrying {@code prepared} went out: that DM has been told it. */
    public void commit(Prepared prepared) {
        if (prepared == null) {
            return;
        }
        synchronized (this) {
            if (prepared.generation != generation) {
                return;
            }
            attached.put(prepared.channelId, prepared.signature);
        }
        save();
    }

    /** The next descriptor, without comparing it with what any DM was told (debug). */
    public Prepared peek() {
        return build("", false);
    }

    /** The descriptor a post in {@code channelId} would carry now (debug: what another bot's DM would be told). */
    public Prepared peek(String channelId) {
        return build(channelId != null ? channelId : "", false);
    }

    /** A recent entry: a bot's visit keeps its driver and bot, and its task title only in that task's own DM. */
    private static JsonObject recentEntry(Visit v, String channelId) {
        JsonObject r = new JsonObject();
        r.addProperty("url", Util.prefix("bot".equals(v.driver) ? withoutQuery(v.url) : v.url, 300));
        r.addProperty("title", oneLine(v.title, 60));
        r.addProperty("at", v.lastAt);
        if ("bot".equals(v.driver)) {
            r.addProperty("driver", "bot");
            if (v.bot != null) r.addProperty("bot", v.bot);
            if (!v.task.isEmpty() && !v.channel.isEmpty() && v.channel.equals(channelId)) r.addProperty("task", v.task);
        }
        return r;
    }

    private Prepared build(String channelId, boolean compare) {
        long now = clock.wallMs();
        List<Visit> all;
        List<Snapshot> kept;
        AppUse used;
        boolean live;
        String currentLiveKey;
        String currentLiveState;
        int gen;
        String told;
        synchronized (this) {
            all = new ArrayList<Visit>(visits);
            kept = new ArrayList<Snapshot>(snapshots);
            used = app;
            live = liveScreen != null && liveScreen.get() != null;
            currentLiveKey = liveKey;
            currentLiveState = liveState;
            gen = generation;
            told = attached.get(channelId);
        }
        JsonObject object = new JsonObject();
        List<String> signature = new ArrayList<String>();
        List<Visit> recentVisits = new ArrayList<Visit>();
        for (Visit v : all) {
            if (now - v.lastAt < MAX_AGE_MS) recentVisits.add(v);
        }
        JsonObject page = null;
        JsonArray recent = new JsonArray();
        // Parallel tasks: the context's page is the person's (a bot's visit never becomes it); bot visits are in recent.
        Visit current = null;
        for (int i = recentVisits.size() - 1; i >= 0; i--) {
            if (!"bot".equals(recentVisits.get(i).driver)) {
                current = recentVisits.get(i);
                break;
            }
        }
        String channelOnly = channelId.contains("/") ? channelId.substring(0, channelId.indexOf('/')) : channelId;
        if (current == null && !recentVisits.isEmpty()) {
            // Only bot visits: none is the page; they are listed in recent.
            Set<String> seenBot = new HashSet<String>();
            for (int i = recentVisits.size() - 1; i >= 0 && recent.size() < 4; i--) {
                Visit v = recentVisits.get(i);
                // Another bot's page never goes into this DM's context (only the person's and this DM's bot's).
                if (!visibleTo(v, channelOnly)) continue;
                if (!seenBot.add(v.key + "|" + v.bot + "|" + v.task)) continue;
                recent.add(recentEntry(v, channelOnly));
                signature.add("recent:" + v.key + "|" + v.bot + "|" + v.task);
            }
        }
        if (current != null) {
            page = new JsonObject();
            String title = oneLine(current.title, 80);
            page.addProperty("url", Util.prefix(current.url, 500));
            page.addProperty("title", title);
            page.addProperty("at", current.lastAt);
            page.addProperty("state", live && current.key.equals(currentLiveKey) ? currentLiveState : "closed");
            page.addProperty("driver", current.driver);
            if (!KIND_WEB.equals(current.kind)) {
                page.addProperty("kind", current.kind);
            }
            if (current.bot != null && "bot".equals(current.driver)) {
                page.addProperty("bot", current.bot);
            }
            String selection = "";
            for (int i = kept.size() - 1; i >= 0; i--) {
                Snapshot s = kept.get(i);
                if (s.key.equals(current.key)) {
                    if (s.at >= current.firstAt && s.selection != null) {
                        selection = oneLine(s.selection, SELECTION_CHARS);
                        if (!selection.isEmpty()) {
                            page.addProperty("selection", selection);
                        }
                    }
                    break;
                }
            }
            signature.add("page:" + current.url + "|" + title + "|" + selection);
            Set<String> seen = new HashSet<String>();
            seen.add(current.key + "|null|");
            for (int i = recentVisits.size() - 1; i >= 0 && recent.size() < 4; i--) {
                Visit v = recentVisits.get(i);
                if (v == current) continue;
                if (!visibleTo(v, channelOnly)) continue;
                if (!seen.add(v.key + "|" + v.bot + "|" + v.task)) continue;
                recent.add(recentEntry(v, channelOnly));
                signature.add("recent:" + v.key + ("bot".equals(v.driver) ? "|" + v.bot + "|" + v.task : ""));
            }
        }
        JsonObject appEntry = null;
        if (used != null && now - used.at < MAX_AGE_MS) {
            appEntry = new JsonObject();
            appEntry.addProperty("id", used.id);
            appEntry.addProperty("name", oneLine(used.name, 60));
            appEntry.addProperty("open", used.open);
            appEntry.addProperty("at", used.at);
            if (used.bot != null) appEntry.addProperty("bot", used.bot);
            // Each use of an app is news: its time counts.
            signature.add("app:" + used.id + ":" + used.open + ":" + used.at);
        }
        if (signature.isEmpty()) {
            return null;
        }
        // Keys in sorted order, as iOS writes them (.sortedKeys).
        if (appEntry != null) object.add("app", Util.sorted(appEntry));
        object.addProperty("device_id", deviceId);
        if (page != null) object.add("page", Util.sorted(page));
        if (recent.size() > 0) object.add("recent", Util.sorted(recent));
        object.addProperty("sent_at", now);
        object.addProperty("v", 1);
        byte[] bytes = Util.toBytes(object);
        // Keep it within ~2 KB: drop the oldest recent pages first.
        while (bytes.length > MAX_DESCRIPTOR_BYTES && object.has("recent")) {
            JsonArray r = object.getAsJsonArray("recent");
            r.remove(r.size() - 1);
            if (r.size() == 0) object.remove("recent");
            bytes = Util.toBytes(object);
        }
        String joined = join(signature);
        if (compare && joined.equals(told)) {
            return null;
        }
        return new Prepared(channelId, object, bytes, joined, gen);
    }

    // MARK: page_text

    /**
     * {@code page_text {url?}} (iOS {@code readPageText}): the live page when the browser (open or minimized) shows that
     * address (or none is given), {@code source: live}; else the kept copy, {@code source: snapshot} with
     * {@code captured_age_s}; {@code no_text} for a visited page without one; {@code unknown_page} with the recent
     * addresses otherwise. Blocks while {@code live.read()} does.
     */
    public AgentResult pageText(String wantedUrl, LivePage live) {
        return pageText(wantedUrl, live, null);
    }

    /**
     * {@code askingChannel}: the channel of the asking bot's commands (its DM). Only the person's pages and that bot's
     * own visits are told; another bot's page, its text or its address never (AGENT-TASKS.md "The browsing context").
     */
    public AgentResult pageText(String wantedUrl, LivePage live, String askingChannel) {
        String wanted = wantedUrl != null && !wantedUrl.isEmpty() ? wantedUrl : null;
        String wantedKey = wanted != null ? key(wanted) : null;
        String current = live != null ? live.url() : null;
        if (current != null && !current.isEmpty() && !current.equals("about:blank")
                && (wantedKey == null || wantedKey.equals(key(current)))) {
            Snapshot s = live.read();
            if (s != null) {
                if (visit(s.key) != null) {
                    addSnapshot(s);
                }
                String state = live.minimized() ? "minimized" : "open";
                AgentResult result = AgentResult.ok("the text of the page the person's browser shows now (" + state + ")");
                result.url = s.url;
                result.title = s.title;
                result.extra.addProperty("source", "live");
                result.extra.addProperty("state", state);
                result.extra.addProperty("text", s.text);
                result.extra.addProperty("visible_text", s.viewport);
                if (s.selection != null) result.extra.addProperty("selection", s.selection);
                return result;
            }
        }
        Snapshot s = snapshot(wantedKey);
        // Served only for a page the person visited (a bot's page, or one whose visit is gone, never).
        if (s != null && (visit(s.key) == null || botPage(s.key, s.url))) s = null;
        if (s != null) {
            long age = Math.round((clock.wallMs() - s.at) / 1000.0);
            String when = "minimize".equals(s.reason) ? "minimized the browser" : "background".equals(s.reason) ? "left the app"
                    : "page_text".equals(s.reason) ? "last asked" : "closed it";
            AgentResult result = AgentResult.ok("the text the person's phone kept of this page " + age + "s ago (when they "
                    + when + "); it may have changed since");
            result.url = s.url;
            result.title = s.title;
            result.extra.addProperty("source", "snapshot");
            result.extra.addProperty("captured_age_s", age);
            result.extra.addProperty("text", s.text);
            result.extra.addProperty("visible_text", s.viewport);
            if (s.selection != null) result.extra.addProperty("selection", s.selection);
            return result;
        }
        if (wantedKey != null) {
            Visit v = null;
            synchronized (this) {
                for (int i = visits.size() - 1; i >= 0 && v == null; i--) {
                    Visit c = visits.get(i);
                    if (c.key.equals(wantedKey) && visibleTo(c, askingChannel)) v = c;
                }
            }
            if (v != null) {
                AgentResult result = AgentResult.failure("no_text", KIND_WEB.equals(v.kind)
                        ? "the person visited this page but their phone kept no text of it (only the last few pages are kept)"
                        : "an Instant View or document page: only its address and title are known");
                result.url = v.url;
                result.title = v.title;
                return result;
            }
        }
        AgentResult result = AgentResult.failure("unknown_page", wanted == null
                ? "the person's phone has no page to read (no browser open, nothing kept)"
                : "the person's phone has no page with that address in its recent browsing");
        JsonArray recent = new JsonArray();
        List<Visit> all = visits();
        for (int i = all.size() - 1; i >= 0 && recent.size() < 5; i--) {
            if (visibleTo(all.get(i), askingChannel)) recent.add(all.get(i).url);
        }
        result.extra.add("recent", recent);
        return result;
    }

    // MARK: persistence

    private void load() {
        JsonObject o = Util.parseObject(files.read(path));
        if (o == null) {
            return;
        }
        for (JsonObject v : objects(o.get("visits"))) {
            Visit visit = Visit.fromJson(v);
            if (visit != null) visits.add(visit);
        }
        for (JsonObject v : objects(o.get("snapshots"))) {
            Snapshot s = Snapshot.fromJson(v);
            if (s != null) snapshots.add(s);
        }
        JsonElement a = o.get("app");
        if (a != null && a.isJsonObject()) app = AppUse.fromJson(a.getAsJsonObject());
        JsonElement t = o.get("attached");
        if (t != null && t.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : t.getAsJsonObject().entrySet()) {
                if (e.getValue().isJsonPrimitive()) attached.put(e.getKey(), e.getValue().getAsString());
            }
        }
    }

    /** Serializes saves: the feeds come from several threads, and an older state must never be written last. */
    private final Object saveLock = new Object();

    private void save() {
        synchronized (saveLock) {
            byte[] bytes;
            synchronized (this) {
                bytes = Util.toBytes(savedJson());
            }
            files.write(path, bytes);
        }
    }

    private JsonObject savedJson() {
        JsonObject o = new JsonObject();
        JsonArray v = new JsonArray();
        for (Visit visit : visits) v.add(visit.toJson());
        o.add("visits", v);
        JsonArray s = new JsonArray();
        for (Snapshot snapshot : snapshots) s.add(snapshot.toJson());
        o.add("snapshots", s);
        if (app != null) o.add("app", app.toJson());
        JsonObject t = new JsonObject();
        for (Map.Entry<String, String> e : attached.entrySet()) t.addProperty(e.getKey(), e.getValue());
        o.add("attached", t);
        return o;
    }

    /** The debug remote's {@code context} op: visits, kept pages, app, what each DM was told, the next descriptor. */
    public JsonObject debugState() {
        JsonObject o = new JsonObject();
        synchronized (this) {
            JsonArray v = new JsonArray();
            for (Visit visit : visits) {
                JsonObject e = visit.toJson();
                e.remove("key");
                if (!e.has("bot")) e.addProperty("bot", "");
                v.add(e);
            }
            o.add("visits", v);
            JsonArray s = new JsonArray();
            for (Snapshot snapshot : snapshots) {
                JsonObject e = new JsonObject();
                e.addProperty("url", snapshot.url);
                e.addProperty("at", snapshot.at);
                e.addProperty("reason", snapshot.reason);
                e.addProperty("chars", snapshot.text.length());
                e.addProperty("viewportChars", snapshot.viewport.length());
                e.addProperty("selection", snapshot.selection != null ? snapshot.selection : "");
                s.add(e);
            }
            o.add("snapshots", s);
            JsonObject t = new JsonObject();
            for (Map.Entry<String, String> e : attached.entrySet()) t.addProperty(e.getKey(), e.getValue());
            o.add("attached", t);
            o.addProperty("live", liveScreen != null && liveScreen.get() != null);
            o.addProperty("liveKey", liveKey != null ? liveKey : "");
            o.addProperty("liveState", liveState);
            if (app != null) o.add("app", app.toJson());
        }
        Prepared next = peek();
        if (next != null) {
            o.add("descriptor", next.json);
            o.addProperty("descriptorBytes", next.bytes.length);
        }
        return o;
    }

    private static List<JsonObject> objects(JsonElement e) {
        if (e == null || !e.isJsonArray()) {
            return Collections.emptyList();
        }
        List<JsonObject> out = new ArrayList<JsonObject>();
        for (JsonElement v : e.getAsJsonArray()) {
            if (v.isJsonObject()) out.add(v.getAsJsonObject());
        }
        return out;
    }

    private static String join(List<String> parts) {
        StringBuilder b = new StringBuilder();
        for (String p : parts) {
            if (b.length() > 0) b.append('\n');
            b.append(p);
        }
        return b.toString();
    }
}
