package org.relaychat.agent.browserkit;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Relay's in-app browser keeps the person in it (owner, 2026-12-21: «не выкидывало в натив»; iOS
 * {@code RelayBrowserStay.mayLeave}, BrowserWebContent.swift c777deb0b5).
 */
public class RelayBrowserStayTest {
    private static RelayBrowserStay.Kind kind(String url, boolean tap) {
        return RelayBrowserStay.decide(url, tap).kind;
    }

    @Test
    public void webAddressesAnAppClaimsLoadHere() {
        // YouTube, Instagram, Maps, a marketplace: an installed app claims the domain; tapped or not, the browser keeps it.
        for (String url : new String[]{"https://www.youtube.com/watch?v=dQw4w9WgXcQ", "https://maps.google.com/?q=Minsk",
                "https://www.instagram.com/p/x/", "http://www.ozon.ru/product/1", "HTTPS://YOUTU.BE/x"}) {
            assertEquals(url, RelayBrowserStay.Kind.HERE, kind(url, true));
            assertEquals(url, RelayBrowserStay.Kind.HERE, kind(url, false));
        }
        assertEquals(RelayBrowserStay.Kind.HERE, kind("about:blank", false));
        assertEquals(RelayBrowserStay.Kind.HERE, kind("/relative/path", false));
        assertEquals(RelayBrowserStay.Kind.HERE, kind(null, false));
    }

    @Test
    public void aPagesOwnJumpToAnAppIsNotFollowed() {
        for (String url : new String[]{"youtube://watch?v=1", "fb://profile/1", "market://details?id=com.google.android.youtube",
                "instagram://media?id=1", "intent://watch?v=1#Intent;scheme=vnd.youtube;package=com.google.android.youtube;end",
                "itms-apps://apps.apple.com/app/id1"}) {
            assertEquals(url, RelayBrowserStay.Kind.DROP, kind(url, false));
        }
    }

    @Test
    public void anIntentsWebFallbackLoadsHere() {
        String url = "intent://maps.google.com/?q=Minsk#Intent;scheme=https;package=com.google.android.apps.maps;"
                + "S.browser_fallback_url=https%3A%2F%2Fmaps.google.com%2F%3Fq%3DMinsk;end";
        RelayBrowserStay.Decision d = RelayBrowserStay.decide(url, false);
        assertEquals(RelayBrowserStay.Kind.FALLBACK, d.kind);
        assertEquals("https://maps.google.com/?q=Minsk", d.url);
        // Only a web fallback: a fallback to another app scheme is not followed either.
        assertNull(RelayBrowserStay.intentFallback("intent://x#Intent;scheme=a;S.browser_fallback_url=market%3A%2F%2Fdetails;end"));
        assertEquals(RelayBrowserStay.Kind.DROP, kind("intent://x#Intent;scheme=a;S.browser_fallback_url=market%3A%2F%2Fdetails;end", false));
        assertNull(RelayBrowserStay.intentFallback("intent://x#Intent;scheme=a;end"));
        assertNull(RelayBrowserStay.intentFallback("https://example.com/#Intent;"));
    }

    @Test
    public void thePersonsTapAndSystemLinksLeave() {
        // Their own tap on an app link keeps today's behaviour (the app opens).
        assertEquals(RelayBrowserStay.Kind.LEAVE, kind("youtube://watch?v=1", true));
        assertEquals(RelayBrowserStay.Kind.LEAVE, kind("intent://x#Intent;scheme=a;S.browser_fallback_url=https%3A%2F%2Fa.b;end", true));
        // Mail, phone and messages leave even from a page's script (a «Call» button).
        for (String url : new String[]{"mailto:a@b.c", "tel:+375291234567", "sms:+375291234567", "TEL:123"}) {
            assertEquals(url, RelayBrowserStay.Kind.LEAVE, kind(url, false));
        }
        assertTrue(RelayBrowserStay.mayLeave("youtube", true));
        assertFalse(RelayBrowserStay.mayLeave("youtube", false));
        assertTrue(RelayBrowserStay.mayLeave("mailto", false));
    }

    @Test
    public void schemes() {
        assertEquals("https", RelayBrowserStay.scheme(" HTTPS://a.b"));
        assertEquals("vnd.youtube", RelayBrowserStay.scheme("vnd.youtube:abc"));
        assertNull(RelayBrowserStay.scheme("/a:b"));
        assertNull(RelayBrowserStay.scheme("1abc:x"));
    }
}
