package org.relaychat.agent.cloud;

import com.google.gson.JsonObject;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** WebView's Set-Cookie lines (CookieManagerCompat.getCookieInfo, CookieManager.setCookie) ↔ the wire's cookie object. */
public class CloudCookiesTest {
    static final long NOW = 1_796_500_000_000L;

    @Test
    public void domainCookieWithAttributes() {
        JsonObject c = CloudCookies.parseSetCookie("sid=abc=1; Domain=.Example.com; Path=/app; Expires=Wed, 21 Oct 2026 07:28:00 GMT; Secure; HttpOnly; SameSite=Lax", "www.example.com", NOW);
        assertEquals("sid", c.get("name").getAsString());
        assertEquals("abc=1", c.get("value").getAsString());
        assertEquals(".example.com", c.get("domain").getAsString());
        assertEquals("/app", c.get("path").getAsString());
        assertTrue(c.get("secure").getAsBoolean());
        assertTrue(c.get("httpOnly").getAsBoolean());
        assertFalse(c.get("session").getAsBoolean());
        assertFalse(c.get("hostOnly").getAsBoolean());
        assertEquals("lax", c.get("sameSite").getAsString());
        assertEquals(1792567680.0, c.get("expires").getAsDouble(), 0.5);
        assertEquals("sid|example.com|/app", CloudCookies.key(c));
    }

    @Test
    public void hostOnlySessionCookie() {
        JsonObject c = CloudCookies.parseSetCookie("theme=dark", "App.Example.com", NOW);
        assertEquals("app.example.com", c.get("domain").getAsString());
        assertTrue(c.get("hostOnly").getAsBoolean());
        assertTrue(c.get("session").getAsBoolean());
        assertEquals("/", c.get("path").getAsString());
        assertNull(CloudCookies.parseSetCookie("=nameless", "a.com", NOW));
        assertNull(CloudCookies.parseSetCookie("noequals", "a.com", NOW));
    }

    @Test
    public void maxAgeAndHostPrefix() {
        JsonObject c = CloudCookies.parseSetCookie("__Host-t=v; Domain=a.com; Path=/x; Max-Age=60", "a.com", NOW);
        assertTrue(c.get("hostOnly").getAsBoolean());
        assertEquals("a.com", c.get("domain").getAsString());
        assertTrue(c.get("secure").getAsBoolean());
        assertEquals(NOW / 1000.0 + 60, c.get("expires").getAsDouble(), 0.01);
        String line = CloudCookies.toSetCookie(c);
        assertFalse(line.contains("Domain="));
        assertTrue(line.contains("Path=/;"));
        assertTrue(line.contains("Secure"));
    }

    @Test
    public void roundTripThroughALine() {
        JsonObject c = CloudCookies.parseSetCookie("a=b; Domain=.site.org; Path=/; Expires=Wed, 21 Oct 2026 07:28:00 GMT; HttpOnly; SameSite=Strict", "x.site.org", NOW);
        String line = CloudCookies.toSetCookie(c);
        assertEquals("a=b; Domain=site.org; Path=/; Expires=Wed, 21 Oct 2026 07:28:00 GMT; HttpOnly; SameSite=Strict", line);
        JsonObject again = CloudCookies.parseSetCookie(line, "x.site.org", NOW);
        assertEquals(CloudJson.canonical(c), CloudJson.canonical(again));
        assertEquals("http://site.org/", CloudCookies.urlFor(c));
    }

    @Test
    public void sameSiteNoneIsSecureAndDeletion() {
        JsonObject c = CloudCookies.parseSetCookie("x=1; SameSite=None; Secure; Partitioned", "embed.example.com", NOW);
        assertEquals("example.com", c.get("partition").getAsString());
        assertEquals("https://embed.example.com/", CloudCookies.urlFor(c));
        String del = CloudCookies.deletion(c);
        assertTrue(del.startsWith("x=; Path=/; Max-Age=0; Expires=Thu, 01 Jan 1970 00:00:00 GMT"));
        assertTrue(del.contains("Secure"));
        assertTrue(del.contains("Partitioned"));
    }

    @Test
    public void expiry() {
        JsonObject past = CloudCookies.parseSetCookie("o=1; Expires=Thu, 01 Jan 2015 00:00:00 GMT", "a.com", NOW);
        assertTrue(CloudCookies.isExpired(past, NOW));
        JsonObject session = CloudCookies.parseSetCookie("s=1", "a.com", NOW);
        assertFalse(CloudCookies.isExpired(session, NOW));
    }
}
