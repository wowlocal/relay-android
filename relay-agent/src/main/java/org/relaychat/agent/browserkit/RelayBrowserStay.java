package org.relaychat.agent.browserkit;

import java.io.UnsupportedEncodingException;
import java.net.URLDecoder;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Relay's in-app browser keeps the person in it (owner, 2026-12-21: «есть ссылки в браузере, которые перебрасывают
 * автоматом на нативное приложение … сделай приоритет на наш браузер, чтобы не выкидывало в натив»; iOS
 * {@code RelayBrowserStay}, BrowserWebContent.swift). What the browser does with a navigation:
 * <ul>
 *   <li>a web address ({@code http}, {@code https}) loads in the browser even when an installed app claims its domain
 *       (an app link: YouTube, Instagram, Maps, marketplaces), tapped or not;</li>
 *   <li>a page sending itself to an app ({@code youtube://}, {@code fb://}, {@code market://}, {@code intent://…})
 *       without the person's tap is not followed; an {@code intent://} with an http(s)
 *       {@code S.browser_fallback_url} loads that address in the browser instead;</li>
 *   <li>the person's own tap on such a link, and mail, phone and message links ({@link #SYSTEM_SCHEMES}), leave as
 *       before.</li>
 * </ul>
 * Pure: the app (BotWebViewContainer's in-app browser) asks {@link #decide} and acts.
 */
public final class RelayBrowserStay {
    private RelayBrowserStay() {
    }

    public enum Kind {
        /** Load it in the browser (the WebView goes on; no app is asked). */
        HERE,
        /** Hand it out as before (an app, the system). */
        LEAVE,
        /** Load {@link Decision#url} in the browser instead (an intent's web fallback). */
        FALLBACK,
        /** Do nothing: the page stays where it is. */
        DROP
    }

    public static final class Decision {
        public final Kind kind;
        /** {@link Kind#FALLBACK}: the address to load; else null. */
        public final String url;

        Decision(Kind kind, String url) {
            this.kind = kind;
            this.url = url;
        }

        static final Decision HERE = new Decision(Kind.HERE, null);
        static final Decision LEAVE = new Decision(Kind.LEAVE, null);
        static final Decision DROP = new Decision(Kind.DROP, null);

        @Override
        public String toString() {
            return kind + (url != null ? " " + url : "");
        }
    }

    /** Schemes that leave even from a page's own script (a «Call» button's {@code location = "tel:…"}). */
    public static final Set<String> SYSTEM_SCHEMES = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "mailto", "tel", "sms", "smsto", "mms", "mmsto")));

    /** Schemes the browser loads itself. */
    static final Set<String> WEB_SCHEMES = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "http", "https", "about", "data", "blob", "javascript", "tonsite")));

    /** iOS {@code RelayBrowserStay.mayLeave}: the person's tap, or a mail/phone/message link. */
    public static boolean mayLeave(String scheme, boolean userInitiated) {
        return userInitiated || (scheme != null && SYSTEM_SCHEMES.contains(scheme.toLowerCase(Locale.ROOT)));
    }

    /** What to do with a navigation to {@code url}; {@code userInitiated}: the person's tap (WebResourceRequest.hasGesture). */
    public static Decision decide(String url, boolean userInitiated) {
        if (url == null) return Decision.HERE;
        String scheme = scheme(url);
        if (scheme == null || WEB_SCHEMES.contains(scheme)) return Decision.HERE;
        if (mayLeave(scheme, userInitiated)) return Decision.LEAVE;
        if ("intent".equals(scheme)) {
            String fallback = intentFallback(url);
            if (fallback != null) return new Decision(Kind.FALLBACK, fallback);
        }
        return Decision.DROP;
    }

    /** The scheme, lower case, or null (a relative address). */
    static String scheme(String url) {
        String u = url.trim();
        int colon = u.indexOf(':');
        if (colon <= 0) return null;
        for (int i = 0; i < colon; i++) {
            char c = u.charAt(i);
            boolean ok = Character.isLetterOrDigit(c) || c == '+' || c == '-' || c == '.';
            if (!ok || (i == 0 && !Character.isLetter(c))) return null;
        }
        return u.substring(0, colon).toLowerCase(Locale.ROOT);
    }

    /**
     * An {@code intent:} address's {@code S.browser_fallback_url} when it is a web address (Chrome's format:
     * {@code intent://host/path#Intent;scheme=…;package=…;S.browser_fallback_url=<encoded>;end}), else null.
     */
    public static String intentFallback(String url) {
        if (url == null) return null;
        int hash = url.indexOf("#Intent;");
        if (hash < 0) return null;
        String[] parts = url.substring(hash + "#Intent;".length()).split(";");
        for (String p : parts) {
            if (!p.startsWith("S.browser_fallback_url=")) continue;
            String raw = p.substring("S.browser_fallback_url=".length());
            String decoded;
            try {
                decoded = URLDecoder.decode(raw, "UTF-8");
            } catch (UnsupportedEncodingException | IllegalArgumentException e) {
                return null;
            }
            String s = scheme(decoded);
            return "http".equals(s) || "https".equals(s) ? decoded : null;
        }
        return null;
    }
}
