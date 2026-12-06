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
        assertEquals("a=b; Domain=.site.org; Path=/; Expires=Wed, 21 Oct 2026 07:28:00 GMT; HttpOnly; SameSite=Strict", line);
        JsonObject again = CloudCookies.parseSetCookie(line, "x.site.org", NOW);
        assertEquals(CloudJson.canonical(c), CloudJson.canonical(again));
        assertEquals("http://site.org/", CloudCookies.urlFor(c));
    }

    /**
     * WordPress on the lab's plain-http host (the emulator's refusal: "the cloud's page offers sign-in"): what export
     * collects from WebView's getCookieInfo lines, in Chromium's format (BuildCookieAttributesLine: a host-only cookie is
     * "domain=<host>" without a dot).
     */
    @Test
    public void wordpressCookiesOfAPlainHttpPageAreCollected() {
        final String host = "wp.127.0.0.1.sslip.io";
        final String page = "http://wp.127.0.0.1.sslip.io:8982/wp-admin/";
        final java.util.List<String> asked = new java.util.ArrayList<String>();
        CloudCookies.Source jar = new CloudCookies.Source() {
            @Override
            public boolean infoSupported() {
                return true;
            }

            @Override
            public java.util.List<String> info(String url) {
                asked.add(url);
                java.util.List<String> out = new java.util.ArrayList<String>();
                // Cookies ignore the scheme (not Secure) and the port: every URL of the host gets the path-/ ones.
                out.add("wordpress_logged_in_5c0e=admin%7C1796%7Ctok%7Chmac; domain=" + host + "; path=/; httponly");
                out.add("wordpress_test_cookie=WP%20Cookie%20check; domain=" + host + "; path=/");
                if (url.contains("/wp-admin")) out.add("wordpress_5c0e=admin%7C1796%7Ctok%7Cauth; domain=" + host + "; path=/wp-admin; httponly");
                return out;
            }

            @Override
            public String header(String url) {
                return null;
            }
        };
        java.util.Map<String, JsonObject> got = CloudCookies.collect(java.util.Collections.singletonList(host), page, jar, NOW);
        assertTrue(asked.toString(), asked.contains(page));
        assertEquals(got.keySet().toString(), 3, got.size());
        JsonObject loggedIn = got.get("wordpress_logged_in_5c0e|" + host + "|/");
        JsonObject auth = got.get("wordpress_5c0e|" + host + "|/wp-admin");
        assertEquals("admin%7C1796%7Ctok%7Chmac", loggedIn.get("value").getAsString());
        assertTrue("host-only, as WordPress set it", loggedIn.get("hostOnly").getAsBoolean());
        assertEquals(host, loggedIn.get("domain").getAsString());
        assertTrue(loggedIn.get("httpOnly").getAsBoolean());
        assertFalse(loggedIn.get("secure").getAsBoolean());
        assertEquals("/wp-admin", auth.get("path").getAsString());
        // Written back as host-only on http (no Domain attribute, no Secure).
        assertEquals("wordpress_5c0e=admin%7C1796%7Ctok%7Cauth; Path=/wp-admin; HttpOnly", CloudCookies.toSetCookie(auth));
        assertEquals("http://" + host + "/wp-admin", CloudCookies.urlFor(auth));
        // The take-back's filter lets them in (the route's site is 127.0.0.1.sslip.io, the plugin's rule).
        CloudSite.ImportFilter filter = new CloudSite.ImportFilter(java.util.Collections.singletonList(CloudSite.siteOfUrl(page)), null);
        assertEquals("127.0.0.1.sslip.io", CloudSite.siteOfUrl(page));
        assertTrue(filter.allowsCookieDomain(host));
        // The page at / after /wp-admin: the auth cookie (path /wp-admin) comes from the back list's address.
        asked.clear();
        java.util.Map<String, JsonObject> fromRoot = CloudCookies.collect(java.util.Collections.singletonList(host), "http://" + host + ":8982/",
                java.util.Collections.singletonList(page), jar, NOW);
        assertTrue(fromRoot.containsKey("wordpress_5c0e|" + host + "|/wp-admin"));
        assertFalse(CloudCookies.collect(java.util.Collections.singletonList(host), "http://" + host + ":8982/", jar, NOW)
                .containsKey("wordpress_5c0e|" + host + "|/wp-admin"));
        // Without getCookieInfo: names and values from the header.
        java.util.Map<String, JsonObject> fallback = CloudCookies.collect(java.util.Collections.singletonList(host), page, new CloudCookies.Source() {
            @Override
            public boolean infoSupported() {
                return false;
            }

            @Override
            public java.util.List<String> info(String url) {
                return null;
            }

            @Override
            public String header(String url) {
                return "wordpress_logged_in_5c0e=v1; wordpress_test_cookie=v2";
            }
        }, NOW);
        assertEquals(2, fallback.size());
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
