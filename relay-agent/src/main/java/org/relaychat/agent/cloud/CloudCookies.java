package org.relaychat.agent.cloud;

import com.google.gson.JsonObject;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

/**
 * Android's cookie jar ↔ the wire's cookie object (docs relay-cloud-wire.md; the prototype's encoding, iOS
 * {@code CloudCookieCodec}): {@code name, value, domain, path, secure, httpOnly, session, hostOnly, expires} (Unix
 * seconds), {@code sameSite} ({@code lax|strict|none}), {@code partition}. WebView exports cookies only as
 * {@code Set-Cookie} lines ({@code CookieManagerCompat.getCookieInfo}) and imports them only as lines
 * ({@code CookieManager.setCookie(url, line)}), so both directions are a line codec. Values are secrets: callers report
 * names and counts only.
 */
public final class CloudCookies {
    private CloudCookies() {
    }

    /**
     * One {@code getCookieInfo} line of {@code requestHost} as the wire's object; null when it is not a cookie. Without a
     * {@code Domain} attribute the cookie is host-only for {@code requestHost}.
     */
    public static JsonObject parseSetCookie(String line, String requestHost, long nowMs) {
        if (line == null) return null;
        String[] parts = line.split(";");
        String first = parts[0];
        int eq = first.indexOf('=');
        if (eq <= 0) return null;
        String name = first.substring(0, eq).trim();
        String value = first.substring(eq + 1).trim();
        if (name.isEmpty()) return null;
        String domain = null;
        String path = "/";
        boolean secure = false;
        boolean httpOnly = false;
        boolean partitioned = false;
        String sameSite = null;
        Double expires = null;
        Long maxAge = null;
        for (int i = 1; i < parts.length; i++) {
            String p = parts[i].trim();
            if (p.isEmpty()) continue;
            int e = p.indexOf('=');
            String k = (e < 0 ? p : p.substring(0, e)).trim().toLowerCase(Locale.ROOT);
            String v = e < 0 ? "" : p.substring(e + 1).trim();
            if (k.equals("domain")) {
                if (!v.isEmpty()) domain = v.toLowerCase(Locale.ROOT);
            } else if (k.equals("path")) {
                if (v.startsWith("/")) path = v;
            } else if (k.equals("secure")) {
                secure = true;
            } else if (k.equals("httponly")) {
                httpOnly = true;
            } else if (k.equals("partitioned")) {
                partitioned = true;
            } else if (k.equals("samesite")) {
                String s = v.toLowerCase(Locale.ROOT);
                if (s.equals("lax") || s.equals("strict") || s.equals("none")) sameSite = s;
            } else if (k.equals("expires")) {
                Date d = parseDate(v);
                if (d != null) expires = d.getTime() / 1000.0;
            } else if (k.equals("max-age")) {
                try {
                    maxAge = Long.parseLong(v);
                } catch (NumberFormatException ignore) {
                }
            }
        }
        if (maxAge != null) expires = (nowMs / 1000.0) + maxAge;
        // WebView's getCookieInfo writes a host-only cookie as "domain=<host>" (Chromium keeps a domain cookie's domain
        // with its leading dot): no dot is host-only. A Set-Cookie without Domain is host-only for the request host.
        boolean hostOnly = domain == null || !domain.startsWith(".");
        String host = requestHost != null ? requestHost.toLowerCase(Locale.ROOT) : "";
        if (domain == null) domain = host;
        if (name.startsWith("__Host-")) {
            hostOnly = true;
            domain = domain.startsWith(".") ? domain.substring(1) : domain;
            secure = true;
        }
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        o.addProperty("value", value);
        o.addProperty("domain", domain);
        o.addProperty("path", path);
        o.addProperty("secure", secure);
        o.addProperty("httpOnly", httpOnly);
        o.addProperty("session", expires == null);
        o.addProperty("hostOnly", hostOnly);
        if (expires != null) o.addProperty("expires", expires);
        if (sameSite != null) o.addProperty("sameSite", sameSite);
        if (partitioned && requestHost != null) o.addProperty("partition", CloudSite.siteOfHost(requestHost));
        return o;
    }

    /** Where {@link #collect} reads cookies (Android: {@code CookieManagerCompat.getCookieInfo} / {@code CookieManager.getCookie}). */
    public interface Source {
        /** {@code getCookieInfo} is available (else {@link #header} is the fallback). */
        boolean infoSupported();

        /** The cookies a request to {@code url} carries, each as a Set-Cookie line with its attributes. */
        java.util.List<String> info(String url);

        /** The {@code Cookie} header for {@code url} (names and values only), or null. */
        String header(String url);
    }

    /**
     * The cookies of {@code hosts} as the wire's objects (key → cookie): each host read at {@code https://host/} and
     * {@code http://host/}, and the page's own URL for its host (a cookie with a path under it, such as WordPress's
     * {@code wordpress_<hash>} on {@code /wp-admin}, is sent only there). Without {@code getCookieInfo} the header gives
     * names and values only (host-only, path /, session).
     */
    public static java.util.Map<String, JsonObject> collect(Iterable<String> hosts, String pageUrl, Source source, long nowMs) {
        return collect(hosts, pageUrl, null, source, nowMs);
    }

    /**
     * As above; {@code alsoUrls}: more addresses of those hosts to read (the page's back list): a path cookie of a
     * section the page went through (WordPress's {@code /wp-admin} auth cookie, read from {@code /}) is collected too.
     */
    public static java.util.Map<String, JsonObject> collect(Iterable<String> hosts, String pageUrl, Iterable<String> alsoUrls, Source source, long nowMs) {
        java.util.Map<String, JsonObject> out = new java.util.LinkedHashMap<String, JsonObject>();
        boolean info = source.infoSupported();
        String pageHost = CloudSite.httpHost(pageUrl);
        for (String host : hosts) {
            if (host == null || host.isEmpty()) continue;
            java.util.List<String> urls = new java.util.ArrayList<String>();
            urls.add("https://" + host + "/");
            urls.add("http://" + host + "/");
            if (host.equals(pageHost) && pageUrl != null) urls.add(pageUrl);
            if (alsoUrls != null) {
                for (String u : alsoUrls) if (u != null && host.equals(CloudSite.httpHost(u)) && !urls.contains(u)) urls.add(u);
            }
            for (String url : urls) {
                if (info) {
                    java.util.List<String> lines;
                    try {
                        lines = source.info(url);
                    } catch (RuntimeException e) {
                        lines = null;
                    }
                    if (lines == null) continue;
                    for (String line : lines) add(out, parseSetCookie(line, host, nowMs));
                } else {
                    String header;
                    try {
                        header = source.header(url);
                    } catch (RuntimeException e) {
                        header = null;
                    }
                    if (header == null) continue;
                    for (String pair : header.split(";")) {
                        String p = pair.trim();
                        if (!p.isEmpty()) add(out, parseSetCookie(p, host, nowMs));
                    }
                }
            }
        }
        return out;
    }

    private static void add(java.util.Map<String, JsonObject> out, JsonObject c) {
        if (c == null) return;
        String key = key(c);
        if (!out.containsKey(key)) out.put(key, c);
    }

    /** The cookie's key ({@link CloudSite#cookieKey}). */
    public static String key(JsonObject cookie) {
        return CloudSite.cookieKey(CloudJson.str(cookie, "name", ""), CloudJson.str(cookie, "domain", ""), CloudJson.str(cookie, "path", "/"));
    }

    /** The URL a cookie is set (or deleted) on: https for a secure one, its domain's host and its path. */
    public static String urlFor(JsonObject cookie) {
        String domain = CloudJson.str(cookie, "domain", "");
        String host = domain.startsWith(".") ? domain.substring(1) : domain;
        boolean secure = isSecure(cookie);
        String path = CloudJson.str(cookie, "path", "/");
        if (!path.startsWith("/")) path = "/" + path;
        return (secure ? "https://" : "http://") + host + path;
    }

    static boolean isSecure(JsonObject cookie) {
        String name = CloudJson.str(cookie, "name", "");
        String sameSite = CloudJson.str(cookie, "sameSite", "");
        return CloudJson.bool(cookie, "secure", false) || name.startsWith("__Host-") || name.startsWith("__Secure-") || "none".equals(sameSite)
                || CloudJson.optStr(cookie, "partition") != null;
    }

    /** The {@code Set-Cookie} line that writes {@code cookie} ({@code CookieManager.setCookie(urlFor(c), line)}). */
    public static String toSetCookie(JsonObject cookie) {
        return line(cookie, CloudJson.str(cookie, "value", ""), false);
    }

    /** A line that deletes {@code cookie} (an expiry in the past, same name, domain and path). */
    public static String deletion(JsonObject cookie) {
        return line(cookie, "", true);
    }

    /** A cookie whose expiry is already past at {@code nowMs} (it is not written then). */
    public static boolean isExpired(JsonObject cookie, long nowMs) {
        if (CloudJson.bool(cookie, "session", false) || !cookie.has("expires")) return false;
        try {
            return cookie.get("expires").getAsDouble() * 1000.0 <= nowMs;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String line(JsonObject cookie, String value, boolean delete) {
        String name = CloudJson.str(cookie, "name", "");
        String domain = CloudJson.str(cookie, "domain", "");
        boolean hostOnly = CloudJson.bool(cookie, "hostOnly", !domain.startsWith(".")) || name.startsWith("__Host-");
        String path = name.startsWith("__Host-") ? "/" : CloudJson.str(cookie, "path", "/");
        StringBuilder b = new StringBuilder();
        b.append(name).append('=').append(value);
        // A domain cookie keeps its leading dot (Set-Cookie ignores it; getCookieInfo reads it back as a domain cookie).
        if (!hostOnly && !domain.isEmpty()) b.append("; Domain=").append(domain.startsWith(".") ? domain : "." + domain);
        b.append("; Path=").append(path.isEmpty() ? "/" : path);
        if (delete) {
            b.append("; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT");
        } else if (!CloudJson.bool(cookie, "session", false) && cookie.has("expires")) {
            try {
                long ms = (long) (cookie.get("expires").getAsDouble() * 1000.0);
                b.append("; Expires=").append(formatDate(new Date(ms)));
            } catch (RuntimeException ignore) {
                // a session cookie then
            }
        }
        if (isSecure(cookie)) b.append("; Secure");
        if (CloudJson.bool(cookie, "httpOnly", false)) b.append("; HttpOnly");
        String sameSite = CloudJson.str(cookie, "sameSite", "");
        if (sameSite.equals("lax")) b.append("; SameSite=Lax");
        else if (sameSite.equals("strict")) b.append("; SameSite=Strict");
        else if (sameSite.equals("none")) b.append("; SameSite=None");
        if (CloudJson.optStr(cookie, "partition") != null) b.append("; Partitioned");
        return b.toString();
    }

    private static final String[] DATE_FORMATS = {
            "EEE, dd MMM yyyy HH:mm:ss zzz", "EEE, dd-MMM-yyyy HH:mm:ss zzz", "EEE, dd-MMM-yy HH:mm:ss zzz",
            "EEEE, dd-MMM-yy HH:mm:ss zzz", "EEE MMM d HH:mm:ss yyyy", "EEE, dd MMM yyyy HH:mm:ss"};

    static Date parseDate(String text) {
        if (text == null || text.isEmpty()) return null;
        for (String f : DATE_FORMATS) {
            try {
                SimpleDateFormat df = new SimpleDateFormat(f, Locale.US);
                df.setTimeZone(TimeZone.getTimeZone("GMT"));
                df.setLenient(false);
                return df.parse(text);
            } catch (Exception ignore) {
                // the next format
            }
        }
        return null;
    }

    static String formatDate(Date d) {
        SimpleDateFormat df = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US);
        df.setTimeZone(TimeZone.getTimeZone("GMT"));
        return df.format(d);
    }
}
