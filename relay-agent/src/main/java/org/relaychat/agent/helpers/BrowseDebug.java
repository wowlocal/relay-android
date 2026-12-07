package org.relaychat.agent.helpers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * {@code app_browse_debug {app?, url, wait_for?, fn?, session?, interactive?, timeout_ms?, screenshot?}}: a hidden-tab
 * browse run on the device right now, as an app would run it, and a report of what the page did, for the bot that
 * debugs its app's data refresh. The report says the outcome, the page's final address, status and title, the blockers,
 * the session, how long each step took, whether {@code wait_for} matched, {@code fn}'s value, the start of the page's
 * text, what it logged, and the cookies the session would send to the address: their NAMES only, never a value.
 */
public final class BrowseDebug {
    public static final long DEFAULT_TIMEOUT_MS = 30_000;
    public static final long MIN_TIMEOUT_MS = 1_000;
    public static final long MAX_TIMEOUT_MS = 120_000;
    /** How long the person may take with a page shown to them ({@code interactive: true}). */
    public static final long PERSON_TIMEOUT_MS = 120_000;
    public static final int MAX_VALUE_CHARS = 4_000;
    public static final int MAX_TEXT_CHARS = 2_000;
    public static final int MAX_CONSOLE = 50;
    /** The bridge's rule (app-bridge.js {@code fnSource}): a function's source, else a body. */
    static final Pattern FUNCTION = Pattern.compile("^\\s*(async\\b|function\\b|\\(|[A-Za-z_$][\\w$]*\\s*=>)");

    private BrowseDebug() {
    }

    /** One {@code app_browse_debug}'s arguments. */
    public static final class Request {
        /** The app it runs as (its log gets the run, origin {@code debug}), or null. */
        public final String app;
        public final String url;
        public final BrowseRequest.WaitFor waitFor;
        /** {@code fn}'s source, or null (nothing run; no value). */
        public final String fn;
        public final String session;
        public final boolean interactive;
        public final long timeoutMs;
        public final boolean screenshot;

        Request(String app, String url, BrowseRequest.WaitFor waitFor, String fn, String session, boolean interactive, long timeoutMs, boolean screenshot) {
            this.app = app;
            this.url = url;
            this.waitFor = waitFor;
            this.fn = fn;
            this.session = session;
            this.interactive = interactive;
            this.timeoutMs = timeoutMs;
            this.screenshot = screenshot;
        }

        /** The browse an app would make: not kept, its own timeout, the person's turn at most 2 minutes. */
        public BrowseRequest browseRequest() {
            return new BrowseRequest(url, fn != null ? fn : "() => null", new JsonArray(), false, timeoutMs, waitFor, null,
                    false, interactive, false, PERSON_TIMEOUT_MS, session);
        }
    }

    public static final class Parsed {
        public final Request request;
        public final String error;
        public final String message;

        Parsed(Request request, String error, String message) {
            this.request = request;
            this.error = error;
            this.message = message;
        }
    }

    public static Parsed parse(JsonObject args) {
        if (args == null) args = new JsonObject();
        String app = Util.str(args, "app");
        app = app == null || app.trim().isEmpty() ? null : app.trim().toLowerCase(Locale.ROOT);
        String url = Util.str(args, "url");
        if (url == null || url.trim().isEmpty()) {
            return new Parsed(null, "bad_args", "app_browse_debug needs url (an absolute http(s) URL)");
        }
        url = url.trim();
        if (!FetchRequest.isHttpUrl(url)) {
            return new Parsed(null, "invalid_url", "app_browse_debug needs an absolute http(s) URL, got \"" + Util.prefix(url, 200) + "\"");
        }
        BrowseRequest.WaitFor waitFor = null;
        JsonElement w = args.get("wait_for");
        if (w != null && !w.isJsonNull()) {
            if (!w.isJsonPrimitive() || !w.getAsJsonPrimitive().isString()) {
                return new Parsed(null, "bad_args", "wait_for is a string: a CSS selector or a function's source");
            }
            String s = w.getAsString();
            if (!s.trim().isEmpty()) {
                waitFor = looksLikeFunction(s) ? new BrowseRequest.WaitFor(null, s) : new BrowseRequest.WaitFor(s, null);
            }
        }
        String fn = null;
        JsonElement f = args.get("fn");
        if (f != null && !f.isJsonNull()) {
            if (!f.isJsonPrimitive() || !f.getAsJsonPrimitive().isString()) {
                return new Parsed(null, "bad_args", "fn is a string: a function's source (or a body)");
            }
            String s = f.getAsString();
            if (!s.trim().isEmpty()) fn = looksLikeFunction(s) ? s : "async function () {\n" + s + "\n}";
        }
        String session = BrowseRequest.session(args);
        if (session == null) {
            return new Parsed(null, "bad_args", "session is 'shared' (the person's browser session, the default) or 'isolated'");
        }
        Boolean interactive = bool(args, "interactive");
        Boolean screenshot = bool(args, "screenshot");
        long timeout = DEFAULT_TIMEOUT_MS;
        JsonElement t = args.get("timeout_ms");
        if (t != null && !t.isJsonNull()) {
            Double v = number(t);
            if (v == null) return new Parsed(null, "bad_args", "timeout_ms is a number of milliseconds (1000..120000)");
            timeout = Math.max(MIN_TIMEOUT_MS, Math.min(MAX_TIMEOUT_MS, v.longValue()));
        }
        return new Parsed(new Request(app, url, waitFor, fn, session, interactive != null && interactive, timeout, screenshot == null || screenshot), null, null);
    }

    /** {@code function …}, {@code async …}, {@code (…) =>} or {@code name =>}: a function's source, else a CSS selector. */
    public static boolean looksLikeFunction(String s) {
        return s != null && FUNCTION.matcher(s).find();
    }

    private static Boolean bool(JsonObject o, String key) {
        JsonElement e = o.get(key);
        if (e == null || e.isJsonNull() || !e.isJsonPrimitive()) return null;
        if (e.getAsJsonPrimitive().isBoolean()) return e.getAsBoolean();
        if (e.getAsJsonPrimitive().isNumber()) return e.getAsDouble() != 0;
        String s = e.getAsString().trim().toLowerCase(Locale.ROOT);
        return s.equals("true") || s.equals("1") || s.equals("yes");
    }

    private static Double number(JsonElement e) {
        if (!e.isJsonPrimitive()) return null;
        if (e.getAsJsonPrimitive().isNumber()) return e.getAsDouble();
        try {
            return Double.parseDouble(e.getAsString().trim());
        } catch (NumberFormatException x) {
            return null;
        }
    }

    // MARK: Cookies (names only)

    /** The names in a {@code Cookie} header ({@code a=1; b=2} → {@code [a, b]}), in order, without repeats; no value ever kept. */
    public static List<String> cookieNames(String header) {
        List<String> names = new ArrayList<String>();
        if (header == null) return names;
        for (String part : header.split(";")) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            int eq = p.indexOf('=');
            String name = (eq < 0 ? p : p.substring(0, eq)).trim();
            if (eq < 0) continue; // a bare value has no name
            if (!name.isEmpty() && !names.contains(name)) names.add(name);
        }
        return names;
    }

    /** {@code {count, names}} of a header. */
    public static JsonObject cookieSet(String header) {
        List<String> names = cookieNames(header);
        JsonObject o = new JsonObject();
        o.addProperty("count", names.size());
        JsonArray a = new JsonArray();
        for (String n : names) a.add(n);
        o.add("names", a);
        return o;
    }

    /** The report's {@code cookies}: {@code {host, before: {count, names}, after: {count, names}}}. */
    public static JsonObject cookies(String url, String beforeHeader, String afterHeader) {
        JsonObject o = new JsonObject();
        o.addProperty("host", NativeHelpers.host(url));
        o.add("before", cookieSet(beforeHeader));
        o.add("after", cookieSet(afterHeader));
        return o;
    }

    // MARK: The report

    /**
     * The report: {@code {outcome, message, url, status, title, blockers, session, timings, wait_for_matched, value?,
     * text, console, cookies, user_agent}} ({@code phase} too when it failed).
     */
    public static JsonObject report(NativeHelpers.Answer answer, boolean hadFn, JsonObject timings, Boolean waitForMatched,
                                    String text, JsonArray console, JsonObject cookies, String userAgent) {
        return report(answer, hadFn, timings, waitForMatched, text, console, cookies, userAgent, null);
    }

    /**
     * {@link #report} with every cookie value in {@code secrets} ({@link #secrets}) replaced by {@code [cookie]} wherever
     * the page itself showed or logged it: the text, each console line, fn's value, the title, the URL, the message and
     * the stack. (A page that prints {@code document.cookie}, or logs a debug blob with a cookie's value, never hands
     * that value to the bot: the owner's rule, never expose cookie values to bots.) JWT-shaped strings become
     * {@code [token]} there too (best effort: a token the page shows that is not a cookie). The URL is the log's
     * ({@link ActivityLog#redact}: scheme://host/path). {@code value} is fn's value as JSON text (a string), scrubbed,
     * at most {@link #MAX_VALUE_CHARS} characters and then "…".
     */
    public static JsonObject report(NativeHelpers.Answer answer, boolean hadFn, JsonObject timings, Boolean waitForMatched,
                                    String text, JsonArray console, JsonObject cookies, String userAgent, List<String> secrets) {
        JsonObject head = answer.head;
        JsonObject r = new JsonObject();
        boolean ok = answer.ok();
        r.addProperty("outcome", ok ? "ok" : orEmpty(Util.str(head, "error")));
        String message = Util.str(head, "message");
        r.addProperty("message", scrub(message != null ? message : ok ? (hadFn ? "the page loaded and fn ran" : "the page loaded") : "", secrets));
        r.addProperty("url", scrub(orEmpty(ActivityLog.redact(Util.str(head, "url"))), secrets));
        r.addProperty("status", (int) Util.num(head, "status", 0));
        r.addProperty("title", scrub(orEmpty(Util.str(head, "title")), secrets));
        r.add("blockers", head.has("blockers") && head.get("blockers").isJsonArray() ? head.getAsJsonArray("blockers").deepCopy() : new JsonArray());
        r.addProperty("session", orEmpty(Util.str(head, "session")));
        if (!ok && Util.str(head, "phase") != null) r.addProperty("phase", Util.str(head, "phase"));
        r.add("timings", timings != null ? timings : new JsonObject());
        if (waitForMatched == null) r.add("wait_for_matched", JsonNull.INSTANCE);
        else r.addProperty("wait_for_matched", waitForMatched);
        if (hadFn && ok && answer.valueJson != null) {
            String value = scrub(answer.valueJson, secrets);
            r.addProperty("value", value.length() <= MAX_VALUE_CHARS ? value : value.substring(0, MAX_VALUE_CHARS) + "…");
        }
        if (head.has("stack")) r.addProperty("stack", Util.prefix(scrub(Util.str(head, "stack"), secrets), 2_000));
        // Scrubbed before it is cut, so a value at the cut is never left half there.
        String t = scrub(text != null ? text : "", secrets);
        r.addProperty("text", t.length() <= MAX_TEXT_CHARS ? t : t.substring(0, MAX_TEXT_CHARS));
        JsonArray lines = new JsonArray();
        if (console != null) {
            for (int i = Math.max(0, console.size() - MAX_CONSOLE); i < console.size(); i++) {
                JsonElement e = console.get(i);
                if (e.isJsonObject()) {
                    JsonObject line = e.getAsJsonObject().deepCopy();
                    if (Util.str(line, "text") != null) line.addProperty("text", scrub(Util.str(line, "text"), secrets));
                    lines.add(line);
                } else if (e.isJsonPrimitive()) {
                    lines.add(scrub(e.getAsString(), secrets));
                }
            }
        }
        r.add("console", lines);
        r.add("cookies", cookies != null ? cookies : BrowseDebug.cookies(Util.str(head, "url"), null, null));
        r.addProperty("user_agent", orEmpty(userAgent));
        return r;
    }

    // MARK: Scrubbing cookie values

    public static final String SCRUBBED = "[cookie]";
    /** Shorter values are left alone ("1", "ru", "true" are everywhere in a page). */
    public static final int MIN_SECRET_CHARS = 6;

    /** The values in a {@code Cookie} header ({@code a=1; b=2} → {@code [1, 2]}); only for {@link #secrets}. */
    public static List<String> cookieValues(String header) {
        List<String> values = new ArrayList<String>();
        if (header == null) return values;
        for (String part : header.split(";")) {
            String p = part.trim();
            int eq = p.indexOf('=');
            if (eq < 0) continue;
            String v = p.substring(eq + 1).trim();
            if (v.length() >= 2 && v.startsWith("\"") && v.endsWith("\"")) v = v.substring(1, v.length() - 1);
            if (!v.isEmpty()) values.add(v);
        }
        return values;
    }

    /**
     * What to scrub: every value of these {@code Cookie} headers of at least {@link #MIN_SECRET_CHARS} characters, and
     * its percent-decoded spelling, without repeats, longest first (so a value inside a longer one is not cut first).
     */
    public static List<String> secrets(String... headers) {
        List<String> out = new ArrayList<String>();
        for (String h : headers) {
            for (String v : cookieValues(h)) {
                addSecret(out, v);
                addSecret(out, percentDecode(v));
            }
        }
        java.util.Collections.sort(out, new java.util.Comparator<String>() {
            @Override
            public int compare(String a, String b) {
                return b.length() != a.length() ? b.length() - a.length() : a.compareTo(b);
            }
        });
        return out;
    }

    private static void addSecret(List<String> out, String v) {
        if (v != null && v.length() >= MIN_SECRET_CHARS && !out.contains(v)) out.add(v);
    }

    /** {@code %XX} decoded as UTF-8 ({@code +} stays); the input itself when it has none or is malformed. */
    static String percentDecode(String s) {
        if (s.indexOf('%') < 0) return s;
        StringBuilder b = new StringBuilder(s.length());
        java.io.ByteArrayOutputStream run = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') {
                if (i + 2 >= s.length()) return s;
                int hi = Character.digit(s.charAt(i + 1), 16), lo = Character.digit(s.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) return s;
                run.write(hi * 16 + lo);
                i += 2;
            } else {
                if (run.size() > 0) {
                    b.append(new String(run.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
                    run.reset();
                }
                b.append(c);
            }
        }
        if (run.size() > 0) b.append(new String(run.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
        return b.toString();
    }

    public static final String TOKEN = "[token]";
    /** A JWT's shape: {@code eyJ…}.{@code …}.{@code …} in base64url. */
    static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{4,}");

    /**
     * {@code text} with every occurrence of each secret (longest first) replaced by {@link #SCRUBBED}, then JWT-shaped
     * strings by {@link #TOKEN}.
     */
    public static String scrub(String text, List<String> secrets) {
        if (text == null) return null;
        String out = text;
        if (secrets != null) {
            for (String s : secrets) {
                if (s.length() >= MIN_SECRET_CHARS && out.contains(s)) out = out.replace(s, SCRUBBED);
            }
        }
        return out.contains("eyJ") ? JWT.matcher(out).replaceAll(java.util.regex.Matcher.quoteReplacement(TOKEN)) : out;
    }

    private static String orEmpty(String s) {
        return s != null ? s : "";
    }
}
