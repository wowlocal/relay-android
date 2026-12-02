package org.relaychat.agent.android.apps;

import java.util.Locale;

/**
 * Relay's theme as a widget page sees it (iOS {@code RelayWidgetTheme}): {@code prefers-color-scheme} (the page's
 * WebView is made with a themed context) and the CSS variables {@code --relay-text}, {@code --relay-secondary},
 * {@code --relay-accent}, {@code --relay-good}, {@code --relay-warn}, {@code --relay-bad}. The host passes Relay's own
 * colours; good / warn / bad are iOS's system colours per theme.
 */
public final class WidgetTheme {
    public final boolean dark;
    public final int text;
    public final int secondary;
    public final int accent;

    public WidgetTheme(boolean dark, int text, int secondary, int accent) {
        this.dark = dark;
        this.text = text;
        this.secondary = secondary;
        this.accent = accent;
    }

    public static WidgetTheme fallback(boolean dark) {
        return dark ? new WidgetTheme(true, 0xFFFFFFFF, 0xFF9E9E9E, 0xFF0A84FF) : new WidgetTheme(false, 0xFF000000, 0xFF737373, 0xFF007AFF);
    }

    /** The same accent in the other theme (the contact sheet shows both). */
    public WidgetTheme other() {
        WidgetTheme f = fallback(!dark);
        return new WidgetTheme(!dark, f.text, f.secondary, accent);
    }

    /** {@code light} or {@code dark}: the snapshots' file names. */
    public String name() {
        return dark ? "dark" : "light";
    }

    public String good() {
        return dark ? "#30d158" : "#248a3d";
    }

    public String warn() {
        return dark ? "#ff9f0a" : "#c93400";
    }

    public String bad() {
        return dark ? "#ff453a" : "#d70015";
    }

    static String css(int argb) {
        return String.format(Locale.ROOT, "rgba(%d, %d, %d, %.3f)", (argb >> 16) & 0xff, (argb >> 8) & 0xff, argb & 0xff, ((argb >>> 24) & 0xff) / 255.0);
    }

    /** {@code {"--relay-accent": "rgba(…)", …}} (sorted keys, as iOS). */
    public String cssJson() {
        return "{\"--relay-accent\":\"" + css(accent) + "\",\"--relay-bad\":\"" + bad() + "\",\"--relay-good\":\"" + good()
                + "\",\"--relay-secondary\":\"" + css(secondary) + "\",\"--relay-text\":\"" + css(text) + "\",\"--relay-warn\":\"" + warn() + "\"}";
    }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof WidgetTheme)) return false;
        WidgetTheme t = (WidgetTheme) o;
        return t.dark == dark && t.text == text && t.secondary == secondary && t.accent == accent;
    }

    @Override
    public int hashCode() {
        return ((text * 31 + secondary) * 31 + accent) * 2 + (dark ? 1 : 0);
    }
}
