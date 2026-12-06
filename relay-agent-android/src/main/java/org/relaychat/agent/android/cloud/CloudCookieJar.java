package org.relaychat.agent.android.cloud;

import android.webkit.CookieManager;

import androidx.webkit.CookieManagerCompat;
import androidx.webkit.WebViewFeature;

import com.google.gson.JsonObject;

import org.relaychat.agent.cloud.CloudCookies;
import org.relaychat.agent.cloud.CloudSite;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The WebView cookie jar for the hand-off (docs relay-cloud-handoff.md, "The device › Android"). WebView has no cookie
 * observer, so the sync polls this every 2 s while a page is in use. Export: {@code CookieManagerCompat.getCookieInfo}
 * (feature {@code GET_COOKIE_INFO}, checked at run time) gives each cookie as a {@code Set-Cookie} line with its
 * attributes (HttpOnly included); without it, {@code CookieManager.getCookie} gives names and values only (host-only,
 * path /, session: degraded, reported in the debug state). Import: {@code setCookie(url, line)}. Every app WebView
 * shares this jar (one profile), so cookies are applied once per site, not per page. Any thread.
 */
public final class CloudCookieJar {
    private CloudCookieJar() {
    }

    /** {@code getCookieInfo} is available (WebView with the feature). */
    public static boolean infoSupported() {
        try {
            return WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO);
        } catch (Throwable t) {
            return false;
        }
    }

    /** The cookies of {@code hosts} (and the page's own URL, for its path cookies): key → the wire's cookie object. */
    public static Map<String, JsonObject> export(Collection<String> hosts, String pageUrl, long nowMs) {
        return export(hosts, pageUrl, null, nowMs);
    }

    /** As above, reading also {@code alsoUrls} (the page's back list: path cookies of the sections it went through). */
    public static Map<String, JsonObject> export(Collection<String> hosts, String pageUrl, Collection<String> alsoUrls, long nowMs) {
        final CookieManager cm;
        try {
            cm = CookieManager.getInstance();
        } catch (Throwable t) {
            return new java.util.LinkedHashMap<String, JsonObject>();
        }
        return CloudCookies.collect(hosts, pageUrl, alsoUrls, new CloudCookies.Source() {
            @Override
            public boolean infoSupported() {
                return CloudCookieJar.infoSupported();
            }

            @Override
            public List<String> info(String url) {
                return CookieManagerCompat.getCookieInfo(cm, url);
            }

            @Override
            public String header(String url) {
                return cm.getCookie(url);
            }
        }, nowMs);
    }

    /** Writes the wire's cookie (an expired one is a deletion). */
    public static void set(JsonObject cookie, long nowMs) {
        try {
            CookieManager cm = CookieManager.getInstance();
            String line = CloudCookies.isExpired(cookie, nowMs) ? CloudCookies.deletion(cookie) : CloudCookies.toSetCookie(cookie);
            cm.setCookie(CloudCookies.urlFor(cookie), line);
        } catch (Throwable ignore) {
            // a WebView that cannot take it: the page signs in again
        }
    }

    public static void delete(JsonObject cookie) {
        try {
            CookieManager.getInstance().setCookie(CloudCookies.urlFor(cookie), CloudCookies.deletion(cookie));
        } catch (Throwable ignore) {
        }
    }

    public static void flush() {
        try {
            CookieManager.getInstance().flush();
        } catch (Throwable ignore) {
        }
    }
}
