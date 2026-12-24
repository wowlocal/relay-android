package org.relaychat.agent.cloud;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The wire's site rule (docs relay-cloud-wire.md), the same cases as iOS {@code CloudSiteTests}. */
public class CloudSiteTest {
    @Test
    public void phoneOnlySiteCannotFollowAVisitToAnotherOrigin() {
        java.util.Set<String> local = Collections.singleton("private.example");
        assertFalse(CloudSite.exportHost("auth.private.example", local));
        assertFalse(CloudSite.exportUrl("https://auth.private.example/account", local));
        assertTrue(CloudSite.exportUrl("https://id.public.example/ok", local));
        assertTrue(CloudSite.exportHost("id.public.example", local));
        assertFalse(CloudSite.exportUrl("about:blank", local));
    }

    @Test
    public void registrableDomain() {
        assertEquals("github.com", CloudSite.siteOfHost("github.com"));
        assertEquals("github.com", CloudSite.siteOfHost("api.github.com"));
        assertEquals("github.com", CloudSite.siteOfHost("A.B.GitHub.com."));
        assertEquals("example.co.uk", CloudSite.siteOfHost("www.example.co.uk"));
        assertEquals("example.com.au", CloudSite.siteOfHost("shop.example.com.au"));
        assertEquals("me.github.io", CloudSite.siteOfHost("me.github.io"));
        assertEquals("me.github.io", CloudSite.siteOfHost("x.me.github.io"));
        assertEquals("github.io", CloudSite.siteOfHost("github.io"));
        assertEquals("localhost", CloudSite.siteOfHost("localhost"));
    }

    @Test
    public void labHosts() {
        assertEquals("127.0.0.1", CloudSite.siteOfHost("127.0.0.1"));
        assertEquals("127.0.0.1.sslip.io", CloudSite.siteOfHost("lab.127.0.0.1.sslip.io"));
        assertEquals("127.0.0.1.sslip.io", CloudSite.siteOfHost("a.b.127.0.0.1.sslip.io"));
        assertEquals("127-0-0-1.nip.io", CloudSite.siteOfHost("x.127-0-0-1.nip.io"));
        assertEquals("localtest.me", CloudSite.siteOfHost("a.lab.localtest.me"));
        assertEquals("localtest.me", CloudSite.siteOfHost("localtest.me"));
        assertEquals("::1", CloudSite.siteOfHost("[::1]"));
        // The plugin's rules (relay-cloud-wire.md, "Plugin decisions"): localhost and its subdomains; a label under sslip.io.
        assertEquals("localhost", CloudSite.siteOfHost("app.localhost"));
        assertEquals("app-127-0-0-1.sslip.io", CloudSite.siteOfHost("x.app-127-0-0-1.sslip.io"));
    }

    /** The plugin's own table (cloud_test.go TestCloudSiteRule): the device must agree on every row. */
    @Test
    public void matchesThePluginsSiteRule() {
        String[][] rows = {
                {"https://github.com/a/b", "github.com"},
                {"https://gist.GitHub.com/x", "github.com"},
                {"http://www.bbc.co.uk/news", "bbc.co.uk"},
                {"https://lab.127.0.0.1.sslip.io:8443/x", "127.0.0.1.sslip.io"},
                {"http://a.b.10.0.0.7.nip.io/", "10.0.0.7.nip.io"},
                {"http://app-127-0-0-1.sslip.io/", "app-127-0-0-1.sslip.io"},
                {"http://127-0-0-1.sslip.io/", "127-0-0-1.sslip.io"},
                {"http://spa.localtest.me:3000/", "localtest.me"},
                {"http://127.0.0.1:8080/", "127.0.0.1"},
                {"http://[::1]:8080/", "::1"},
                {"http://localhost:3000/", "localhost"},
                {"https://user.github.io/", "user.github.io"},
                {"relayapp://app/index.html", null},
                {"about:blank", null},
                {"https://flights.example./search?q=x#y", "flights.example"},
        };
        for (String[] row : rows) assertEquals(row[0], row[1], CloudSite.siteOfUrl(row[0]));
    }

    @Test
    public void publicSuffixCookieDomainsAreNeverRestored() {
        assertTrue(CloudSite.isPublicSuffix("com"));
        assertTrue(CloudSite.isPublicSuffix(".com"));
        assertTrue(CloudSite.isPublicSuffix(".co.uk"));
        assertTrue(CloudSite.isPublicSuffix("github.io"));
        assertTrue(CloudSite.isPublicSuffix(""));
        assertFalse(CloudSite.isPublicSuffix(".example.com"));
        assertFalse(CloudSite.isPublicSuffix("localhost"));
        assertFalse(CloudSite.isPublicSuffix("127.0.0.1"));
        // Even a host the phone named cannot widen a cookie to its public suffix.
        CloudSite.ImportFilter f = new CloudSite.ImportFilter(Collections.singletonList("bbc.co.uk"), Arrays.asList("login.idp.com"));
        assertFalse(f.allowsCookieDomain(".com"));
        assertFalse(f.allowsCookieDomain("co.uk"));
        assertFalse(f.allowsCookieDomain(".uk"));
        assertTrue(f.allowsCookieDomain(".bbc.co.uk"));
        assertTrue(f.allowsCookieDomain("login.idp.com"));
        assertFalse(f.allowsCookieDomain(".idp.com.evil.net"));
    }

    @Test
    public void urlsAndOrigins() {
        assertEquals("github.com", CloudSite.siteOfUrl("https://gist.github.com/a/b?c=1"));
        assertNull(CloudSite.siteOfUrl("relayapp://x/y"));
        assertNull(CloudSite.siteOfUrl("about:blank"));
        assertEquals("https://a.example.com", CloudSite.origin("https://a.example.com/x#y"));
        assertEquals("http://127.0.0.1:8931", CloudSite.origin("http://127.0.0.1:8931/p"));
        assertEquals("https://a.com", CloudSite.origin("https://A.com:443/"));
        assertNull(CloudSite.origin("data:text/html,x"));
    }

    @Test
    public void cookieDomainsAndKeys() {
        assertTrue(CloudSite.cookieDomainMatches(".example.com", "www.example.com"));
        assertTrue(CloudSite.cookieDomainMatches("example.com", "example.com"));
        assertFalse(CloudSite.cookieDomainMatches("example.com", "badexample.com"));
        assertEquals("sid|example.com|/", CloudSite.cookieKey("SID", ".Example.com", null));
    }

    @Test
    public void importFilter() {
        CloudSite.ImportFilter f = new CloudSite.ImportFilter(Collections.singletonList("github.com"), Arrays.asList("login.idp.net"));
        assertTrue(f.allowsCookieDomain(".github.com"));
        assertTrue(f.allowsCookieDomain("api.github.com"));
        assertTrue(f.allowsCookieDomain("login.idp.net"));
        assertTrue(f.allowsCookieDomain(".idp.net"));
        assertFalse(f.allowsCookieDomain("evil.com"));
        assertTrue(f.allowsOrigin("https://api.github.com"));
        assertTrue(f.allowsUrl("https://login.idp.net/x"));
        assertFalse(f.allowsUrl("https://other.idp.net/x"));
        assertFalse(f.allowsUrl("ftp://github.com/"));
    }
}
