package org.relaychat.agent.links;

import com.google.gson.JsonElement;
import com.google.gson.JsonPrimitive;

import java.util.Locale;

/**
 * How a link a bot put in a widget opens (the same rules as iOS): its open mode, where the mode travels, the scheme's
 * class and the decision "mode + scheme + whether another app opened it -> what Relay does". Pure: no Android, no
 * Telegram; the Android opener ({@code org.telegram.relay.ui.RelayWidgetLinks}) does what {@link #decide} says.
 *
 * <ul>
 *   <li>{@link Mode#IN_APP} (the default; missing or unknown is this): Relay's in-app browser, never an installed app
 *       that claims the host.</li>
 *   <li>{@link Mode#EXTERNAL}: the system browser.</li>
 *   <li>{@link Mode#APP}: an app link into another installed app; an http(s) link no other app takes opens in-app.</li>
 * </ul>
 * A scheme other than http(s) ({@code tel:}, {@code mailto:}, {@code geo:}, an app's own scheme) is the system's,
 * whatever the mode, as in Telegram; {@code javascript:}, {@code data:}, {@code file:}, {@code about:},
 * {@code blob:}, {@code vbscript:}, {@code content:}, {@code intent:}, {@code ftp:}, {@code ws:} and {@code wss:} never
 * open (as iOS, the server and the plugin refuse them).
 *
 * <p>The mode travels as {@code {url, open}} (Hub tiles, Home Screen widgets, {@code relay.openLink}) or, where only a
 * URL goes through (Telegram-format widgets), as a marker at the end of the URL's fragment: {@code #relay-open=<mode>}
 * when the URL had no fragment, else {@code &relay-open=<mode>} after the existing one. The client strips the marker
 * before anything opens, so the site never sees it.
 */
public final class LinkOpen {
    private LinkOpen() {
    }

    /** The marker's key in the fragment. */
    public static final String MARKER = "relay-open=";

    public enum Mode {
        IN_APP("in_app"),
        EXTERNAL("external"),
        APP("app");

        /** The wire value. */
        public final String value;

        Mode(String value) {
            this.value = value;
        }

        /** {@code in_app}, {@code external} or {@code app} (trimmed, any case); anything else, null included, is in-app. */
        public static Mode parse(String s) {
            if (s == null) return IN_APP;
            String v = s.trim().toLowerCase(Locale.ROOT);
            for (Mode m : values()) {
                if (m.value.equals(v)) return m;
            }
            return IN_APP;
        }

        /** A JSON value ({@code link.open}, {@code options.open}): a string as {@link #parse}, anything else in-app. */
        public static Mode fromJson(JsonElement e) {
            if (e == null || !e.isJsonPrimitive() || !((JsonPrimitive) e).isString()) return IN_APP;
            return parse(e.getAsString());
        }
    }

    /** A URL with its marker taken off: what opens, and how. */
    public static final class Target {
        /** The URL without the marker (null stays null). */
        public final String url;
        public final Mode mode;
        /** The URL carried a marker (known value or not). */
        public final boolean marked;

        Target(String url, Mode mode, boolean marked) {
            this.url = url;
            this.mode = mode;
            this.marked = marked;
        }

        @Override
        public String toString() {
            return mode.value + (marked ? " (marker) " : " ") + url;
        }
    }

    /**
     * Takes the marker off: when the fragment's last {@code &}-separated component starts with {@code relay-open=}, it
     * goes with the {@code &} before it, and the {@code #} goes too when the fragment is left empty. Its value is the
     * mode ({@link Mode#parse}: an unknown one is in-app, still stripped). No marker: the URL as it is, in-app. (As the
     * Hermes plugin's {@code links.split_marker}.)
     */
    public static Target split(String url) {
        if (url == null) return new Target(null, Mode.IN_APP, false);
        int hash = url.indexOf('#');
        if (hash < 0) return new Target(url, Mode.IN_APP, false);
        int amp = url.lastIndexOf('&');
        int start = amp > hash ? amp + 1 : hash + 1;
        if (!url.startsWith(MARKER, start)) return new Target(url, Mode.IN_APP, false);
        Mode mode = Mode.parse(url.substring(start + MARKER.length()));
        // "a#x&relay-open=app" -> "a#x"; "a#relay-open=app" and "a#&relay-open=app" -> "a".
        String rest = url.substring(0, start - 1);
        if (rest.length() == hash + 1) rest = url.substring(0, hash);
        return new Target(rest, mode, true);
    }

    /**
     * The URL with {@code mode}'s marker at the end of its fragment ({@code #relay-open=} without a fragment or after an
     * empty one, else {@code &relay-open=}); {@link #split} reads it back. Unlike the plugin's {@code with_marker} it
     * marks {@code in_app} too (an app page's {@code relay.openLink} passes its mode on to the host this way).
     */
    public static String withMarker(String url, Mode mode) {
        if (url == null) return null;
        Mode m = mode != null ? mode : Mode.IN_APP;
        int hash = url.indexOf('#');
        return url + (hash < 0 ? "#" : hash == url.length() - 1 ? "" : "&") + MARKER + m.value;
    }

    /**
     * What opens for a link with an {@code open} value next to it (a card's {@code link.open}, {@code relay.openLink}'s
     * {@code options.open}): the marker is always stripped; a non-empty {@code open} wins over it (an unknown one is
     * in-app); without one the marker's mode, else in-app.
     */
    public static Target resolve(String url, String open) {
        Target t = split(url);
        if (open == null || open.trim().isEmpty()) return t;
        return new Target(t.url, Mode.parse(open), t.marked);
    }

    // MARK: Writing

    private static final String HEX = "0123456789ABCDEF";
    /** ASCII that may stand unescaped after the authority: RFC 3986 unreserved, reserved and {@code %}. */
    private static final String URL_ASCII = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~:/?#[]@!$&'()*+,;=%";

    /**
     * The URL as a client opens it: after the authority, non-ASCII characters (as UTF-8), spaces and other characters
     * a URL cannot hold are percent-encoded, and a {@code %} that starts no escape becomes {@code %25}; an escape
     * already there stays as it is, so the result encodes again to itself. The scheme and authority stay as written (a
     * non-ASCII host is the browser's to convert). iOS: {@code RelayLinkOpen.parse}, which encodes such a URL rather
     * than refusing it. Null stays null.
     */
    public static String normalize(String url) {
        if (url == null) return null;
        String u = url.trim();
        int start = 0;
        int sep = u.indexOf("://");
        if (sep > 0 && scheme(u) != null && scheme(u).length() == sep) {
            start = sep + 3;
            while (start < u.length() && "/?#".indexOf(u.charAt(start)) < 0) start++;
        } else if (scheme(u) != null) {
            start = scheme(u).length() + 1;
        }
        StringBuilder out = null;
        for (int i = start; i < u.length(); i++) {
            char c = u.charAt(i);
            boolean keep;
            if (c < 0x80) {
                keep = URL_ASCII.indexOf(c) >= 0 && (c != '%' || (i + 2 < u.length() && isHex(u.charAt(i + 1)) && isHex(u.charAt(i + 2))));
            } else {
                keep = false;
            }
            if (keep) {
                if (out != null) out.append(c);
                continue;
            }
            if (out == null) out = new StringBuilder(u.length() + 16).append(u, 0, i);
            int cp = u.codePointAt(i);
            if (Character.charCount(cp) == 2) i++;
            byte[] bytes = new String(Character.toChars(cp)).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            for (byte b : bytes) out.append('%').append(HEX.charAt((b >> 4) & 15)).append(HEX.charAt(b & 15));
        }
        return out != null ? out.toString() : u;
    }

    private static boolean isHex(char c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F';
    }

    // MARK: Schemes

    public enum Kind {
        /** http or https with a host. */
        WEB,
        /** Another scheme: the system's (an ACTION_VIEW). */
        OTHER,
        /** javascript:, data:, file:, about:, blob:, vbscript:, content:, intent:, ftp:, ws:, wss: never open. */
        FORBIDDEN,
        /** Empty, no scheme, or an http(s) URL without a host. */
        INVALID
    }

    /**
     * As iOS, the server and the Hermes plugin ({@code links.FORBIDDEN_SCHEMES}): they run code or read local data in the
     * client, or are no page to open (ftp, web sockets).
     */
    private static final String[] FORBIDDEN_SCHEMES = {"javascript", "data", "file", "about", "blob", "vbscript", "content", "intent", "ftp", "ws", "wss"};

    /** The URL's scheme, lowercase ({@code ALPHA *( ALPHA / DIGIT / "+" / "-" / "." ) ":"}), or null. */
    public static String scheme(String url) {
        if (url == null) return null;
        String u = url.trim();
        int colon = u.indexOf(':');
        if (colon <= 0) return null;
        for (int i = 0; i < colon; i++) {
            char c = u.charAt(i);
            boolean alpha = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z';
            if (i == 0 ? !alpha : !(alpha || c >= '0' && c <= '9' || c == '+' || c == '-' || c == '.')) return null;
        }
        return u.substring(0, colon).toLowerCase(Locale.ROOT);
    }

    public static Kind classify(String url) {
        String scheme = scheme(url);
        if (scheme == null) return Kind.INVALID;
        for (String f : FORBIDDEN_SCHEMES) {
            if (f.equals(scheme)) return Kind.FORBIDDEN;
        }
        if (scheme.equals("http") || scheme.equals("https")) {
            String u = url.trim();
            int start = scheme.length() + 1;
            if (!u.startsWith("//", start)) return Kind.INVALID;
            int end = start + 2;
            while (end < u.length() && "/?#".indexOf(u.charAt(end)) < 0) end++;
            String authority = u.substring(start + 2, end);
            int at = authority.lastIndexOf('@');
            String hostPort = at >= 0 ? authority.substring(at + 1) : authority;
            if (hostPort.isEmpty() || hostPort.charAt(0) == ':') return Kind.INVALID;
            return Kind.WEB;
        }
        return Kind.OTHER;
    }

    /** {@code relay.openLink}'s check: an empty or unparsable URL, or a forbidden scheme, is {@code invalid_url}. */
    public static boolean openable(String url) {
        Kind k = classify(url);
        return k == Kind.WEB || k == Kind.OTHER;
    }

    // MARK: The decision

    public enum Action {
        /** Relay's in-app browser (a Mattermost link of a signed-in server: Relay's own screen). */
        IN_APP_BROWSER,
        /** The system's default browser. */
        SYSTEM_BROWSER,
        /** Another app's link handler (http(s): a non-browser app only). */
        OTHER_APP,
        /** The system's handler for a non-http(s) scheme; none: Telegram's "no app" alert. */
        SYSTEM,
        /** Nothing opens. */
        REFUSE
    }

    /**
     * What Relay does: {@code appHandles} says whether a non-browser app takes the http(s) link (the opener asks with
     * {@code true} first, tries it, and asks again with {@code false} when no app took it).
     */
    public static Action decide(Mode mode, Kind kind, boolean appHandles) {
        if (kind == Kind.FORBIDDEN || kind == Kind.INVALID || kind == null) return Action.REFUSE;
        if (kind == Kind.OTHER) return Action.SYSTEM;
        Mode m = mode != null ? mode : Mode.IN_APP;
        switch (m) {
            case EXTERNAL:
                return Action.SYSTEM_BROWSER;
            case APP:
                return appHandles ? Action.OTHER_APP : Action.IN_APP_BROWSER;
            default:
                return Action.IN_APP_BROWSER;
        }
    }
}
