package org.relaychat.agent.policy;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The sites where a bot's {@code eval} may run (docs/relay-agent-browser.md, "Eval"): the server's
 * {@code EvalAllowedSites}, sent with each eval command as {@code eval_allowed_sites}.
 *
 * <ul>
 *   <li>{@link #parse} is the plugin's {@code parseSites} ({@code infra/relay-browser/server/sites.go}) line for line;</li>
 *   <li>{@link #matches} and {@link #origin} are iOS {@code AgentEvalSites} ({@code AgentBrowserEval.swift}).</li>
 * </ul>
 *
 * <pre>
 *   localhost       that host on any port
 *   localhost:3000  that host and port
 *   *.example.com   subdomains of example.com, not example.com itself
 *   app.example.com that host only (any port)
 *   *               every site (only as an entry of its own)
 * </pre>
 */
public final class EvalSites {
    private EvalSites() {
    }

    /**
     * {@code parseSites}: patterns separated by commas or new lines, lower-cased, without a scheme or path; blanks,
     * duplicates and invalid entries dropped. Empty (not null) when nothing is left.
     */
    public static List<String> parse(String raw) {
        Set<String> sites = new LinkedHashSet<String>();
        if (raw == null) {
            return new ArrayList<String>();
        }
        StringBuilder field = new StringBuilder();
        for (int i = 0; i <= raw.length(); i++) {
            char c = i < raw.length() ? raw.charAt(i) : ',';
            if (c != ',' && c != '\n' && c != '\r') {
                field.append(c);
                continue;
            }
            if (field.length() == 0) {
                continue;
            }
            String site = goTrimSpace(field.toString()).toLowerCase(Locale.ROOT);
            field.setLength(0);
            int scheme = site.indexOf("://");
            if (scheme >= 0) {
                site = site.substring(scheme + 3);
            }
            int cut = indexOfAny(site, "/?#");
            if (cut >= 0) {
                site = site.substring(0, cut);
            }
            if (!site.equals("*")) {
                if (site.endsWith(".")) {
                    site = site.substring(0, site.length() - 1);
                }
                if (!validSite(site)) {
                    continue;
                }
            }
            sites.add(site);
        }
        return new ArrayList<String>(sites);
    }

    /** {@code validSite} in sites.go. */
    static boolean validSite(String site) {
        String host = site;
        String port = "";
        if (site.startsWith("[")) {
            int end = site.indexOf(']');
            if (end < 0) {
                return false;
            }
            host = site.substring(0, end + 1);
            String after = site.substring(end + 1);
            port = after.startsWith(":") ? after.substring(1) : after;
            if (!after.isEmpty() && !after.startsWith(":")) {
                return false;
            }
        } else {
            int colon = site.indexOf(':');
            if (colon >= 0) {
                host = site.substring(0, colon);
                port = site.substring(colon + 1);
                if (port.isEmpty()) {
                    return false;
                }
            }
        }
        for (int i = 0; i < port.length(); i++) {
            char c = port.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        if (host.startsWith("*.")) {
            host = host.substring(2);
        }
        return !host.isEmpty() && indexOfAny(host, " \t*@") < 0;
    }

    /**
     * The page's origin as {@code location.origin} writes it ({@code http://127.0.0.1:8893}, no default port), or null
     * for anything but http(s). A bot app is {@code https://<id>.relayapp.invalid} on Android (§4.3), so it is an
     * https origin here; iOS's {@code relayapp://<id>} has no counterpart.
     */
    public static String origin(String url) {
        UrlParts u = UrlParts.parse(url);
        if (u == null || u.host == null || !("http".equals(u.scheme) || "https".equals(u.scheme))) {
            return null;
        }
        String shownHost = u.host.indexOf(':') >= 0 ? "[" + u.host + "]" : u.host;
        if (u.port >= 0 && u.port != UrlParts.defaultPort(u.scheme)) {
            return u.scheme + "://" + shownHost + ":" + u.port;
        }
        return u.scheme + "://" + shownHost;
    }

    /** The origin without its scheme, as people read it: {@code localhost:3000}. */
    public static String displayOrigin(String origin) {
        int i = origin.indexOf("://");
        return i >= 0 ? origin.substring(i + 3) : origin;
    }

    /** Whether an http(s) {@code url} matches one of {@code patterns}. */
    public static boolean matches(String url, List<String> patterns) {
        UrlParts u = UrlParts.parse(url);
        if (u == null || u.host == null || !("http".equals(u.scheme) || "https".equals(u.scheme)) || patterns == null) {
            return false;
        }
        int port = u.port >= 0 ? u.port : UrlParts.defaultPort(u.scheme);
        for (String pattern : patterns) {
            if (matches(u.host, port, pattern)) {
                return true;
            }
        }
        return false;
    }

    /** iOS {@code AgentEvalSites.matches(host:port:pattern:)}. */
    static boolean matches(String host, int port, String rawPattern) {
        String pattern = rawPattern.trim().toLowerCase(Locale.ROOT);
        if (pattern.equals("*")) {
            return true;
        }
        String patternHost = pattern;
        Integer patternPort = null;
        if (pattern.startsWith("[")) {
            int end = pattern.indexOf(']');
            if (end < 0) {
                return false;
            }
            patternHost = pattern.substring(1, end);
            String rest = pattern.substring(end + 1);
            if (rest.startsWith(":")) {
                patternPort = parsePort(rest.substring(1));
                if (patternPort == null) {
                    return false;
                }
            } else if (!rest.isEmpty()) {
                return false;
            }
        } else {
            int colon = pattern.lastIndexOf(':');
            if (colon >= 0) {
                patternPort = parsePort(pattern.substring(colon + 1));
                if (patternPort == null) {
                    return false;
                }
                patternHost = pattern.substring(0, colon);
            }
        }
        if (patternPort != null && patternPort != port) {
            return false;
        }
        String bareHost = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        if (patternHost.startsWith("*.")) {
            String suffix = patternHost.substring(1);
            return suffix.length() > 1 && bareHost.endsWith(suffix) && bareHost.length() > suffix.length();
        }
        return !patternHost.isEmpty() && bareHost.equals(patternHost);
    }

    /** Swift's {@code Int(String)}: optional sign and digits, nothing else. */
    private static Integer parsePort(String text) {
        if (text.isEmpty()) {
            return null;
        }
        try {
            return Integer.parseInt(text);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Go's {@code strings.TrimSpace}: Unicode white space at both ends. */
    static String goTrimSpace(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && isGoSpace(s.charAt(start))) start++;
        while (end > start && isGoSpace(s.charAt(end - 1))) end--;
        return s.substring(start, end);
    }

    private static boolean isGoSpace(char c) {
        // unicode.IsSpace: '\t', '\n', '\v', '\f', '\r', ' ', U+0085 (NEL), U+00A0 (NBSP), and category Z.
        return c == '\t' || c == '\n' || c == 0x0B || c == '\f' || c == '\r' || c == ' ' || c == 0x85 || c == 0xA0
                || Character.isSpaceChar(c);
    }

    private static int indexOfAny(String s, String chars) {
        for (int i = 0; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) {
                return i;
            }
        }
        return -1;
    }
}
