package org.relaychat.agent.cloud;

import java.util.Locale;

/**
 * {@code done_url} of a hand-over (cloud-first, docs/relay-cloud-first.md in the iOS repo; iOS {@code CloudDoneURL}):
 * the page the person should end on, as a prefix or with {@code *} (any run of characters). A bare {@code *} (or an
 * empty pattern) never matches: it would end every hand-over at once. Only http(s) pages match. Pure.
 */
public final class CloudDoneUrl {
    private CloudDoneUrl() {
    }

    public static boolean matches(String pattern, String url) {
        if (pattern == null || url == null) return false;
        String p = pattern.trim();
        if (!usable(p)) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) return false;
        if (p.indexOf('*') < 0) return url.startsWith(p) && boundary(p, url, p.length());
        // A glob: the parts in order, the first at the start; a pattern ending without * may also be followed by more of
        // the URL (a prefix).
        String[] parts = p.split("\\*", -1);
        int at = 0;
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty()) continue;
            if (i == 0) {
                if (!url.startsWith(part)) return false;
                at = part.length();
            } else {
                int found = url.indexOf(part, at);
                if (found < 0) return false;
                at = found + part.length();
            }
        }
        // A pattern that does not end with * is a prefix there too: it ends at a boundary of the URL.
        String last = parts[parts.length - 1];
        return last.isEmpty() || boundary(last, url, at);
    }

    /**
     * A pattern names a host: {@code scheme://host…} with a letter or digit in the host part ({@code https://*},
     * {@code http*} and a bare {@code *} never match: they would end any hand-over).
     */
    static boolean usable(String p) {
        if (p.isEmpty() || p.replace("*", "").length() < 4) return false;
        int sep = p.indexOf("://");
        if (sep <= 0) return false;
        String scheme = p.substring(0, sep).toLowerCase(Locale.ROOT);
        if (!scheme.equals("https") && !scheme.equals("http")) return false;
        int end = p.length();
        for (int i = sep + 3; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c == '/' || c == '?' || c == '#') {
                end = i;
                break;
            }
        }
        String host = p.substring(sep + 3, end);
        for (int i = 0; i < host.length(); i++) if (Character.isLetterOrDigit(host.charAt(i))) return true;
        return false;
    }

    /**
     * A prefix ends at a boundary: {@code https://a.com} matches {@code https://a.com/x}, {@code https://a.com?q} and
     * {@code https://a.com:8443}, never {@code https://a.com.evil/}; a prefix that ends in {@code /} needs none.
     */
    static boolean boundary(String prefix, String url, int at) {
        if (prefix.endsWith("/") || at >= url.length()) return true;
        char c = url.charAt(at);
        return c == '/' || c == '?' || c == '#' || c == ':';
    }
}
