package org.relaychat.agent.helpers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;

/**
 * One {@code relay.browse(url, fn, opts)} as the bridge describes it (iOS {@code RelayAppNative.parseBrowse}):
 * {@code {url, fn, args, world, timeout, waitFor: {selector}|{fn}, keep, show, interactive, reload, personTimeout}}.
 */
public final class BrowseRequest {
    public static final long DEFAULT_TIMEOUT_MS = 30_000;
    public static final long MIN_TIMEOUT_MS = 1_000;
    public static final long MAX_TIMEOUT_MS = 300_000;
    public static final long DEFAULT_PERSON_MS = 600_000;
    public static final long MIN_PERSON_MS = 5_000;
    public static final long MAX_PERSON_MS = 1_800_000;

    /** A CSS selector, or a function's source (run in the page with the call's args). */
    public static final class WaitFor {
        public final String selector;
        public final String function;

        WaitFor(String selector, String function) {
            this.selector = selector;
            this.function = function;
        }
    }

    /** Null: a kept page's follow-up call (it stays on its page). */
    public final String url;
    public final String source;
    public final JsonArray args;
    /** {@code world: 'isolated'} was asked for (Android runs it in the page world and says so, §4.1). */
    public final boolean isolated;
    public final long timeoutMs;
    public final WaitFor waitFor;
    public final String keep;
    public final boolean show;
    public final boolean interactive;
    public final boolean reload;
    public final long personTimeoutMs;

    private BrowseRequest(String url, String source, JsonArray args, boolean isolated, long timeoutMs, WaitFor waitFor, String keep,
                          boolean show, boolean interactive, boolean reload, long personTimeoutMs) {
        this.url = url;
        this.source = source;
        this.args = args;
        this.isolated = isolated;
        this.timeoutMs = timeoutMs;
        this.waitFor = waitFor;
        this.keep = keep;
        this.show = show;
        this.interactive = interactive;
        this.reload = reload;
        this.personTimeoutMs = personTimeoutMs;
    }

    public static final class Parsed {
        public final BrowseRequest request;
        public final String error;
        public final String message;

        Parsed(BrowseRequest request, String error, String message) {
            this.request = request;
            this.error = error;
            this.message = message;
        }
    }

    public static Parsed parse(JsonObject d) {
        if (d == null) {
            return new Parsed(null, "bad_args", "the browse descriptor must be JSON");
        }
        String source = Util.str(d, "fn");
        if (source == null || source.trim().isEmpty()) {
            return new Parsed(null, "bad_args", "relay.browse needs fn: a function or its source");
        }
        String url = Util.str(d, "url");
        if (url != null && url.isEmpty()) url = null;
        if (url != null && !FetchRequest.isHttpUrl(url)) {
            return new Parsed(null, "invalid_url", "relay.browse needs an absolute http(s) URL, got \"" + Util.prefix(url, 200) + "\"");
        }
        String keep = Util.str(d, "keep");
        if (keep != null && keep.isEmpty()) keep = null;
        if (url == null && keep == null) {
            return new Parsed(null, "bad_args", "relay.browse needs a url (or a kept page: opts.keep)");
        }
        WaitFor waitFor = null;
        JsonElement w = d.get("waitFor");
        if (w != null && w.isJsonObject()) {
            String selector = Util.str(w.getAsJsonObject(), "selector");
            String fn = Util.str(w.getAsJsonObject(), "fn");
            if (selector != null && !selector.isEmpty()) {
                waitFor = new WaitFor(selector, null);
            } else if (fn != null && !fn.isEmpty()) {
                waitFor = new WaitFor(null, fn);
            }
        }
        JsonElement a = d.get("args");
        JsonArray args = a != null && a.isJsonArray() ? a.getAsJsonArray() : new JsonArray();
        return new Parsed(new BrowseRequest(url, source, args, "isolated".equals(Util.str(d, "world")),
                clamp(d, "timeout", DEFAULT_TIMEOUT_MS, MIN_TIMEOUT_MS, MAX_TIMEOUT_MS), waitFor, keep,
                Util.bool(d, "show", false), Util.bool(d, "interactive", true), Util.bool(d, "reload", false),
                clamp(d, "personTimeout", DEFAULT_PERSON_MS, MIN_PERSON_MS, MAX_PERSON_MS)), null, null);
    }

    private static long clamp(JsonObject d, String key, long fallback, long low, long high) {
        JsonElement e = d.get(key);
        long v = fallback;
        if (e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber()) {
            v = (long) e.getAsDouble();
        }
        return Math.max(low, Math.min(high, v));
    }

    /** The person's reason on the bar (iOS {@code RelayAppNative.reason}). */
    public static String reason(java.util.List<String> blockers, String host, String appName) {
        if (blockers.contains("login")) return "Sign in on " + host + " so " + appName + " can read the page.";
        if (blockers.contains("two_factor")) return "Enter the code on " + host + " so " + appName + " can read the page.";
        if (blockers.contains("captcha")) return "Solve the check on " + host + " so " + appName + " can read the page.";
        if (blockers.contains("payment")) return host + " shows a payment step; finish or close it.";
        return appName + " asked to show you this page.";
    }
}
