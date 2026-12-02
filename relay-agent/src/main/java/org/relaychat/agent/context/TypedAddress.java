package org.relaychat.agent.context;

/**
 * An address the person typed into the browser's address field without a scheme ({@code en.wikipedia.org/wiki/Moka_pot}):
 * the https URL it means. Telegram's address field made the whole text the host and appended "/"
 * ({@code https://en.wikipedia.org/wiki/Moka_pot/}), so every typed address with a path opened the wrong page
 * (found by the end-to-end campaign, scenario 5: Wikipedia's "article not found" for {@code Moka_pot/}).
 */
public final class TypedAddress {
    private TypedAddress() {
    }

    /**
     * {@code https://} + the typed text, with "/" as the path when it has none ({@code example.com?q=1} →
     * {@code https://example.com/?q=1}); the path, query and fragment are kept as typed. Null for empty text or text
     * that already names a scheme ({@code ://}).
     */
    public static String https(String typed) {
        if (typed == null) return null;
        String t = typed.trim();
        if (t.isEmpty() || t.contains("://")) return null;
        int cut = t.length();
        for (char c : new char[]{'/', '?', '#'}) {
            int i = t.indexOf(c);
            if (i >= 0 && i < cut) cut = i;
        }
        String host = t.substring(0, cut);
        String rest = t.substring(cut);
        if (host.isEmpty()) return null;
        if (rest.isEmpty() || rest.charAt(0) != '/') rest = "/" + rest;
        return "https://" + host + rest;
    }
}
