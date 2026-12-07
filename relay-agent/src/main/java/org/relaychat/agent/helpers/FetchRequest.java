package org.relaychat.agent.helpers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * One {@code relay.fetch(input, init)} as the bridge describes it (docs/relay-agent-browser.md, "Native helpers"; iOS
 * {@code RelayAppNative.fetch}): {@code {url, method, headers: [[name, value]…], redirect, credentials, session, timeout}}. {@code session: 'isolated'} is
 * {@code credentials: 'omit'}: nothing of the person's session goes out or comes back. The
 * body comes beside it (an ArrayBuffer message, docs/relay/AGENT-BROWSER.md §4.4).
 */
public final class FetchRequest {
    public static final long DEFAULT_TIMEOUT_MS = 60_000;
    public static final long MAX_TIMEOUT_MS = 300_000;

    public final String url;
    public final String method;
    /** The page's headers in its order, without {@code Cookie} (that one is {@link #ownCookie}). */
    public final List<String[]> headers;
    /** A {@code Cookie} header the page set: added to the browser's cookies for the first request. */
    public final String ownCookie;
    /** {@code follow} (default), {@code manual} or {@code error}. */
    public final String redirect;
    /** False for {@code credentials: 'omit'} or {@code session: 'isolated'}: no cookies sent or saved. */
    public final boolean withCookies;
    public final long timeoutMs;

    private FetchRequest(String url, String method, List<String[]> headers, String ownCookie, String redirect, boolean withCookies, long timeoutMs) {
        this.url = url;
        this.method = method;
        this.headers = headers;
        this.ownCookie = ownCookie;
        this.redirect = redirect;
        this.withCookies = withCookies;
        this.timeoutMs = timeoutMs;
    }

    /** The parsed request, or why not ({@link Parsed#error}: {@code invalid_url} / {@code bad_args}). */
    public static final class Parsed {
        public final FetchRequest request;
        public final String error;
        public final String message;

        Parsed(FetchRequest request, String error, String message) {
            this.request = request;
            this.error = error;
            this.message = message;
        }
    }

    public static Parsed parse(JsonObject d) {
        if (d == null) {
            return new Parsed(null, "bad_args", "no request descriptor");
        }
        String raw = Util.str(d, "url");
        if (!isHttpUrl(raw)) {
            return new Parsed(null, "invalid_url", "relay.fetch needs an absolute http(s) URL, got "
                    + (raw != null ? "\"" + Util.prefix(raw, 200) + "\"" : "none"));
        }
        String method = Util.str(d, "method");
        method = method == null || method.isEmpty() ? "GET" : method.toUpperCase(Locale.ROOT);
        List<String[]> headers = new ArrayList<String[]>();
        String ownCookie = null;
        JsonElement h = d.get("headers");
        if (h != null && h.isJsonArray()) {
            for (JsonElement pair : h.getAsJsonArray()) {
                if (!pair.isJsonArray() || pair.getAsJsonArray().size() != 2) continue;
                JsonArray p = pair.getAsJsonArray();
                if (!p.get(0).isJsonPrimitive() || !p.get(1).isJsonPrimitive()) continue;
                String name = p.get(0).getAsString();
                String value = p.get(1).getAsString();
                if (name.isEmpty()) continue;
                if (name.equalsIgnoreCase("cookie")) {
                    ownCookie = value;
                    continue;
                }
                headers.add(new String[]{name, value});
            }
        }
        String redirect = Util.str(d, "redirect");
        if (!"manual".equals(redirect) && !"error".equals(redirect)) redirect = "follow";
        boolean withCookies = !"omit".equals(Util.str(d, "credentials")) && !BrowseRequest.ISOLATED.equals(Util.str(d, "session"));
        long timeout = Util.num(d, "timeout", DEFAULT_TIMEOUT_MS);
        timeout = Math.max(1_000, Math.min(MAX_TIMEOUT_MS, timeout <= 0 ? DEFAULT_TIMEOUT_MS : timeout));
        return new Parsed(new FetchRequest(raw, method, headers, ownCookie, redirect, withCookies, timeout), null, null);
    }

    /** An absolute http(s) URL with a host. */
    public static boolean isHttpUrl(String raw) {
        if (raw == null) return false;
        okhttp3.HttpUrl u = okhttp3.HttpUrl.parse(raw.trim());
        if (u == null) return false;
        return raw.trim().regionMatches(true, 0, "http://", 0, 7) || raw.trim().regionMatches(true, 0, "https://", 0, 8);
    }

    /** The page's value of a header (case-insensitive), or null. */
    public String header(String name) {
        for (String[] p : headers) {
            if (p[0].equalsIgnoreCase(name)) return p[1];
        }
        return null;
    }

    /**
     * {@code Accept-Language} from the device's languages in order (iOS: the first three, q 1.0, 0.8, 0.6), e.g.
     * {@code en-US, de-DE;q=0.8}.
     */
    public static String acceptLanguage(List<Locale> locales) {
        StringBuilder b = new StringBuilder();
        int n = 0;
        for (Locale l : locales) {
            if (l == null) continue;
            String tag = l.toLanguageTag();
            if (tag == null || tag.isEmpty() || tag.equals("und")) continue;
            if (n > 0) b.append(", ");
            b.append(tag);
            if (n > 0) b.append(";q=").append(String.format(Locale.ROOT, "%.1f", 1.0 - n * 0.2));
            if (++n == 3) break;
        }
        return n == 0 ? "en-US" : b.toString();
    }
}
