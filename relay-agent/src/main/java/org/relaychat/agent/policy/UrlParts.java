package org.relaychat.agent.policy;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * The parts of an absolute URL the agent compares (scheme, host, port, path), parsed by hand: {@code java.net.URI}
 * refuses hosts with an underscore and paths with spaces that WebView and iOS's {@code URLComponents} accept, and
 * {@code android.net.Uri} is not on the JVM. Lower-cased scheme and host; an IPv6 host keeps no brackets; the path is
 * percent-decoded as {@code URLComponents.path} returns it. Immutable.
 */
public final class UrlParts {
    public final String scheme;
    /** Lower-cased, without brackets for IPv6; null when the URL has no authority ({@code about:blank}). */
    public final String host;
    /** The explicit port, or -1. */
    public final int port;
    /** Percent-decoded; empty when the URL has none. */
    public final String path;

    private UrlParts(String scheme, String host, int port, String path) {
        this.scheme = scheme;
        this.host = host;
        this.port = port;
        this.path = path;
    }

    /** Null when {@code url} has no scheme. */
    public static UrlParts parse(String url) {
        if (url == null) {
            return null;
        }
        String s = url.trim();
        int colon = s.indexOf(':');
        if (colon <= 0 || !validScheme(s.substring(0, colon))) {
            return null;
        }
        String scheme = s.substring(0, colon).toLowerCase(Locale.ROOT);
        String rest = s.substring(colon + 1);
        if (!rest.startsWith("//")) {
            return new UrlParts(scheme, null, -1, "");
        }
        rest = rest.substring(2);
        int end = firstOf(rest, "/?#");
        String authority = end < 0 ? rest : rest.substring(0, end);
        String tail = end < 0 ? "" : rest.substring(end);
        int at = authority.lastIndexOf('@');
        if (at >= 0) {
            authority = authority.substring(at + 1);
        }
        String host;
        int port = -1;
        String portText = null;
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            if (close < 0) {
                return new UrlParts(scheme, null, -1, "");
            }
            host = authority.substring(1, close);
            String after = authority.substring(close + 1);
            if (after.startsWith(":")) {
                portText = after.substring(1);
            }
        } else {
            int c = authority.lastIndexOf(':');
            if (c >= 0) {
                host = authority.substring(0, c);
                portText = authority.substring(c + 1);
            } else {
                host = authority;
            }
        }
        if (portText != null && !portText.isEmpty()) {
            try {
                port = Integer.parseInt(portText);
            } catch (NumberFormatException e) {
                return new UrlParts(scheme, null, -1, "");
            }
        }
        int pathEnd = firstOf(tail, "?#");
        String rawPath = pathEnd < 0 ? tail : tail.substring(0, pathEnd);
        return new UrlParts(scheme, host.isEmpty() ? null : host.toLowerCase(Locale.ROOT), port, percentDecode(rawPath));
    }

    public static int defaultPort(String scheme) {
        return "https".equals(scheme) ? 443 : 80;
    }

    /** {@code %xx} escapes decoded as UTF-8 ({@code +} stays a plus: this is a path, not a form). */
    public static String percentDecode(String text) {
        if (text.indexOf('%') < 0) {
            return text;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(text.length());
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < raw.length; i++) {
            byte b = raw[i];
            if (b == '%' && i + 2 < raw.length) {
                int hi = Character.digit(raw[i + 1], 16);
                int lo = Character.digit(raw[i + 2], 16);
                if (hi >= 0 && lo >= 0) {
                    out.write(hi * 16 + lo);
                    i += 2;
                    continue;
                }
            }
            out.write(b);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private static boolean validScheme(String s) {
        if (!Character.isLetter(s.charAt(0))) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!(c < 128 && (Character.isLetterOrDigit(c) || c == '+' || c == '-' || c == '.'))) {
                return false;
            }
        }
        return true;
    }

    private static int firstOf(String s, String chars) {
        for (int i = 0; i < s.length(); i++) {
            if (chars.indexOf(s.charAt(i)) >= 0) {
                return i;
            }
        }
        return -1;
    }
}
