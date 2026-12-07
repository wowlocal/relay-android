package org.relaychat.agent.helpers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.relaychat.agent.apps.AppCache;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Every app's recent native-helper outcomes (iOS {@code RelayAppActivityLog}): the last {@link #LIMIT} results of
 * {@code relay.fetch} and {@code relay.browse}, and the lines the app writes with {@code relay.log}, so its bot reads why
 * a refresh failed on the phone ({@code app_log}) without asking the person to tap anything.
 *
 * <p>What an entry may hold is deliberately narrow: a URL keeps its scheme, host, port and path (a query or a fragment
 * can carry a token, so they never go in), and nothing of headers or cookies is ever recorded. Kept in memory per app
 * and written to {@code relay-apps/<account>/<app>/native/log.json}, in the app's own folder but outside its versions'
 * namespace ({@link AppCache#writeVersion} prunes {@code <app>/*.json}), so it survives a relaunch and app updates and is
 * deleted with the app ({@link AppCache#forget}). A {@code message} keeps any URL in it as scheme://host/path only.
 * {@code relay.log} lines are limited to {@link #LOG_LINES_PER_MINUTE} per app per minute; the rest are dropped and
 * counted in one {@code warn} line once the minute is over. Thread-safe.
 */
public final class ActivityLog {
    public static final int LIMIT = 50;
    /** Under the app's folder: {@code <app>/native/log.json} (iOS the same). */
    public static final String FILE = "native/log.json";
    public static final int LOG_LINES_PER_MINUTE = 60;
    public static final long MINUTE_MS = 60_000;
    private static final java.util.regex.Pattern URL_IN_TEXT = java.util.regex.Pattern.compile("https?://[^\\s\"'<>()\\[\\]{}]+",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /** One outcome or log line; null fields are left out of its JSON. */
    public static final class Entry {
        public final long at;
        /** {@code fetch}, {@code browse} or {@code log}. */
        public final String kind;
        /** {@code app}, {@code widget}, {@code snapshot} or {@code debug}. */
        public final String origin;
        public final String code;
        public String url;
        public Integer status;
        public Long ms;
        public List<String> blockers;
        public String title;
        public String message;
        public String session;
        public String text;
        public String level;

        public Entry(long at, String kind, String origin, String code) {
            this.at = at;
            this.kind = kind;
            this.origin = origin;
            this.code = code == null || code.isEmpty() ? "failed" : clip(code, 40);
        }

        public Entry url(String raw) {
            this.url = raw == null || raw.isEmpty() ? null : redact(raw);
            return this;
        }

        public Entry status(int status) {
            this.status = status;
            return this;
        }

        public Entry ms(long ms) {
            this.ms = ms;
            return this;
        }

        public Entry blockers(List<String> list) {
            if (list != null && !list.isEmpty()) {
                this.blockers = new ArrayList<String>(list.subList(0, Math.min(8, list.size())));
            }
            return this;
        }

        public Entry title(String title) {
            this.title = title == null || title.isEmpty() ? null : clip(title, 80);
            return this;
        }

        public Entry message(String message) {
            this.message = message == null || message.isEmpty() ? null : clip(redactUrls(message), 200);
            return this;
        }

        public Entry session(String session) {
            this.session = session;
            return this;
        }

        public Entry text(String text, String level) {
            this.text = clip(text != null ? text : "", 500);
            this.level = level;
            return this;
        }

        public JsonObject json() {
            JsonObject o = new JsonObject();
            o.addProperty("at", at);
            o.addProperty("kind", kind);
            o.addProperty("origin", origin);
            if (url != null) o.addProperty("url", url);
            if (status != null) o.addProperty("status", status);
            o.addProperty("code", code);
            if (ms != null) o.addProperty("ms", ms);
            if (blockers != null) {
                JsonArray b = new JsonArray();
                for (String s : blockers) b.add(s);
                o.add("blockers", b);
            }
            if (title != null) o.addProperty("title", title);
            if (message != null) o.addProperty("message", message);
            if (session != null) o.addProperty("session", session);
            if (text != null) o.addProperty("text", text);
            if (level != null) o.addProperty("level", level);
            return o;
        }

        static Entry of(JsonObject o) {
            String kind = Util.str(o, "kind");
            String origin = Util.str(o, "origin");
            String code = Util.str(o, "code");
            if (kind == null || origin == null || code == null) return null;
            Entry e = new Entry(Util.num(o, "at", 0), kind, origin, code);
            e.url(Util.str(o, "url"));
            if (o.has("status") && o.get("status").isJsonPrimitive()) e.status = o.get("status").getAsInt();
            if (o.has("ms") && o.get("ms").isJsonPrimitive()) e.ms = o.get("ms").getAsLong();
            if (o.has("blockers") && o.get("blockers").isJsonArray()) {
                List<String> b = new ArrayList<String>();
                for (JsonElement x : o.getAsJsonArray("blockers")) if (x.isJsonPrimitive()) b.add(x.getAsString());
                e.blockers(b);
            }
            e.title(Util.str(o, "title"));
            e.message(Util.str(o, "message"));
            e.session = Util.str(o, "session");
            if (Util.str(o, "text") != null) e.text(Util.str(o, "text"), Util.str(o, "level"));
            else e.level = Util.str(o, "level");
            return e;
        }
    }

    private final FileStore files;
    private final String dir;
    private final org.relaychat.agent.session.Clock clock;
    private final Map<String, List<Entry>> entries = new HashMap<String, List<Entry>>();
    /** relay.log's rate per app: the minute's start (wall ms), lines in it, lines dropped, their origin. */
    private final Map<String, Object[]> rate = new HashMap<String, Object[]>();

    /** {@code files} null: in memory only. {@code dir}: the account's apps folder ({@link AppCache#dir}). */
    public ActivityLog(FileStore files, String dir) {
        this(files, dir, org.relaychat.agent.session.Clock.SYSTEM);
    }

    public ActivityLog(FileStore files, String dir, org.relaychat.agent.session.Clock clock) {
        this.files = files;
        this.dir = dir;
        this.clock = clock;
    }

    /** Every http(s) URL in {@code text} as {@link #redact} keeps it (an invalid_url message, a fetch error). */
    public static String redactUrls(String text) {
        if (text == null || text.indexOf("://") < 0) return text;
        java.util.regex.Matcher m = URL_IN_TEXT.matcher(text);
        StringBuffer b = new StringBuffer();
        while (m.find()) m.appendReplacement(b, java.util.regex.Matcher.quoteReplacement(redact(m.group())));
        m.appendTail(b);
        return b.toString();
    }

    /**
     * A {@code relay.log} line, at most {@link #LOG_LINES_PER_MINUTE} per app per minute: false when it was dropped
     * (counted; one {@code warn} line says how many once the minute is over).
     */
    public boolean appendLog(String app, Entry entry) {
        if (app == null || app.isEmpty() || entry == null) return false;
        synchronized (this) {
            flushDropsLocked(app, entry.at);
            Object[] r = rate.get(app);
            if (r == null) {
                r = new Object[]{entry.at, 0, 0, entry.origin};
                rate.put(app, r);
            }
            if ((Integer) r[1] >= LOG_LINES_PER_MINUTE) {
                r[2] = (Integer) r[2] + 1;
                r[3] = entry.origin;
                return false;
            }
            r[1] = (Integer) r[1] + 1;
        }
        append(app, entry);
        return true;
    }

    /** The minute is over: its window starts again, and the dropped lines are noted in one line. Locked. */
    private void flushDropsLocked(String app, long now) {
        Object[] r = rate.get(app);
        if (r == null || now - (Long) r[0] < MINUTE_MS) return;
        rate.remove(app);
        int dropped = (Integer) r[2];
        if (dropped > 0) {
            List<Entry> list = load(app);
            list.add(new Entry(now, "log", (String) r[3], "ok").text("relay.log: " + dropped + " lines dropped (over "
                    + LOG_LINES_PER_MINUTE + " a minute)", "warn"));
            while (list.size() > LIMIT) list.remove(0);
            save(app, new ArrayList<Entry>(list));
        }
    }

    /**
     * A URL as the log keeps it: {@code scheme://host[:port]/path}; never its query, fragment or user info. Something
     * that is not a URL keeps what comes before {@code ?} and {@code #}. At most 300 characters.
     */
    public static String redact(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        int cut = s.length();
        int q = s.indexOf('?');
        int h = s.indexOf('#');
        if (q >= 0) cut = Math.min(cut, q);
        if (h >= 0) cut = Math.min(cut, h);
        s = s.substring(0, cut);
        int scheme = s.indexOf("://");
        if (scheme > 0) {
            int authorityEnd = s.indexOf('/', scheme + 3);
            String authority = authorityEnd < 0 ? s.substring(scheme + 3) : s.substring(scheme + 3, authorityEnd);
            int at = authority.lastIndexOf('@');
            if (at >= 0) {
                authority = authority.substring(at + 1);
            }
            s = s.substring(0, scheme + 3) + authority + (authorityEnd < 0 ? "" : s.substring(authorityEnd));
        }
        return s.length() <= 300 ? s : s.substring(0, 300);
    }

    /** One line, at most {@code count} characters (the last one an ellipsis when cut). */
    public static String clip(String text, int count) {
        String single = text.replace('\n', ' ').replace('\r', ' ');
        return single.length() <= count ? single : single.substring(0, count - 1) + "…";
    }

    public void append(String app, Entry entry) {
        if (app == null || app.isEmpty() || entry == null) return;
        List<Entry> copy;
        synchronized (this) {
            flushDropsLocked(app, entry.at);
            List<Entry> list = load(app);
            list.add(entry);
            while (list.size() > LIMIT) list.remove(0);
            copy = new ArrayList<Entry>(list);
        }
        save(app, copy);
    }

    /** The last {@code last} entries, oldest first. */
    public synchronized List<Entry> entries(String app, int last) {
        flushDropsLocked(app, clock.wallMs());
        List<Entry> list = load(app);
        int n = Math.max(0, Math.min(last, list.size()));
        return new ArrayList<Entry>(list.subList(list.size() - n, list.size()));
    }

    /** The entries made at or after {@code sinceMs} (wall clock) with this origin ({@code null}: any), oldest first. */
    public synchronized List<Entry> since(String app, long sinceMs, String origin) {
        flushDropsLocked(app, clock.wallMs());
        List<Entry> out = new ArrayList<Entry>();
        for (Entry e : load(app)) {
            if (e.at >= sinceMs && (origin == null || origin.equals(e.origin))) out.add(e);
        }
        return out;
    }

    public void clear(String app) {
        synchronized (this) {
            entries.put(app, new ArrayList<Entry>());
        }
        String path = path(app);
        if (path != null) files.delete(path);
    }

    /** The app was deleted (its folder with the file goes with {@link AppCache#forget}): forget it in memory too. */
    public synchronized void forget(String app) {
        entries.remove(app);
        rate.remove(app);
    }

    public static JsonArray json(List<Entry> list) {
        JsonArray a = new JsonArray();
        for (Entry e : list) a.add(e.json());
        return a;
    }

    private String path(String app) {
        if (files == null || dir == null || !AppCache.validAppId(app)) return null;
        return dir + "/" + app + "/" + FILE;
    }

    private List<Entry> load(String app) {
        List<Entry> cached = entries.get(app);
        if (cached != null) return cached;
        List<Entry> list = new ArrayList<Entry>();
        String path = path(app);
        byte[] raw = path != null ? files.read(path) : null;
        if (raw != null) {
            try {
                JsonElement parsed = JsonParser.parseString(new String(raw, StandardCharsets.UTF_8));
                if (parsed.isJsonArray()) {
                    for (JsonElement x : parsed.getAsJsonArray()) {
                        Entry e = x.isJsonObject() ? Entry.of(x.getAsJsonObject()) : null;
                        if (e != null) list.add(e);
                    }
                }
            } catch (RuntimeException ignore) {
                // a damaged file starts a new log
            }
            while (list.size() > LIMIT) list.remove(0);
        }
        entries.put(app, list);
        return list;
    }

    private void save(String app, List<Entry> list) {
        String path = path(app);
        if (path == null) return;
        // Only for an app the device has (its folder exists): a debug run without one stays in memory.
        if (!files.exists(dir + "/" + app)) return;
        files.write(path, json(list).toString().getBytes(StandardCharsets.UTF_8));
    }
}
