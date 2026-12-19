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
        if (p.isEmpty()) return false;
        if (p.replace("*", "").length() < 4) return false;
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("https://") && !lower.startsWith("http://")) return false;
        if (p.indexOf('*') < 0) return url.startsWith(p);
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
        return true;
    }
}
