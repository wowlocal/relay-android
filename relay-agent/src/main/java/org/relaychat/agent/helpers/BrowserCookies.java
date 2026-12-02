package org.relaychat.agent.helpers;

/**
 * The cookies of Relay's browser, for {@code relay.fetch} (docs/relay/AGENT-BROWSER.md §8.7): Android's
 * {@code CookieManager} of the browser's (default) WebView profile. {@code get} includes HttpOnly cookies and applies the
 * browser's own selection (domain, path, secure, expiry) for the URL; {@code set} takes a raw {@code Set-Cookie} value
 * with all its attributes (SameSite, Partitioned, Max-Age=0 deleting), so nothing is lost on the way.
 */
public interface BrowserCookies {
    /** The {@code Cookie} header value the browser would send to {@code url} ({@code a=1; b=2}), or null. */
    String get(String url);

    /** Stores one raw {@code Set-Cookie} header value received from {@code url}. */
    void set(String url, String setCookie);

    /** Writes the store to disk (cookies are lost on a kill without it, §4.0). */
    void flush();
}
