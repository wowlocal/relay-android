package org.relaychat.agent.android.page;

import android.content.Context;
import android.os.Build;
import android.webkit.WebSettings;

/**
 * The user agent of Relay's in-app browser (Telegram's transform of WebView's default, BotWebViewContainer
 * {@code setupWebView}): no {@code ; wv}, the device model hidden ({@code Linux; Android <release>; K}), no
 * {@code Version/x.y}. The browser, {@code relay.fetch} and {@code relay.browse}'s hidden pages all use it
 * (docs/relay/AGENT-BROWSER.md §4.5), so a site sees one browser.
 */
public final class BrowserUserAgent {
    private static volatile String cached;

    private BrowserUserAgent() {
    }

    /** Telegram's transform of a WebView user agent (the browser's part, without the bot suffix). */
    public static String transform(String userAgent) {
        if (userAgent == null) return "";
        String ua = userAgent.replace("; wv)", ")");
        ua = ua.replaceAll("\\(Linux; Android.+;[^)]+\\)", "(Linux; Android " + Build.VERSION.RELEASE + "; K)");
        ua = ua.replaceAll("Version/[\\d\\.]+ ", "");
        return ua;
    }

    /** The browser's user agent for this device (WebView's default, transformed; read once). */
    public static String get(Context context) {
        String ua = cached;
        if (ua == null) {
            try {
                ua = transform(WebSettings.getDefaultUserAgent(context));
            } catch (RuntimeException e) {
                ua = "Mozilla/5.0 (Linux; Android " + Build.VERSION.RELEASE + "; K) AppleWebKit/537.36 (KHTML, like Gecko) Mobile Safari/537.36";
            }
            cached = ua;
        }
        return ua;
    }
}
