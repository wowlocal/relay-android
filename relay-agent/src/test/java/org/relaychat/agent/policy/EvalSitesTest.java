package org.relaychat.agent.policy;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** {@link EvalSites} against the plugin's {@code TestParseSites} and iOS {@code AgentEvalSites}. */
public class EvalSitesTest {
    private static String join(List<String> l) {
        StringBuilder b = new StringBuilder();
        for (String s : l) b.append(b.length() > 0 ? "|" : "").append(s);
        return b.toString();
    }

    @Test
    public void parseMirrorsTheGoTest() {
        // main_test.go TestParseSites, case 1, verbatim.
        List<String> got = EvalSites.parse(" localhost, LOCALHOST:3000\n*.Example.com\r\n\nhttps://app.test/path, app.test,bad host, *., x:, x:ab, [::1]:8080 ");
        assertEquals("localhost|localhost:3000|*.example.com|app.test|[::1]:8080", join(got));
        // Case 2: a blank list is empty.
        assertTrue(EvalSites.parse("  ,\n ").isEmpty());
        // Case 3: * is every site; a * inside a pattern other than a leading *. stays invalid.
        assertEquals("*|localhost", join(EvalSites.parse(" * , localhost,*,a*b.test")));
    }

    @Test
    public void parseEdgeCasesFollowValidSite() {
        // sites.go validSite: query and fragment cut, trailing dot dropped, user info and spaces refused.
        assertEquals("a.test|b.test|c.test", join(EvalSites.parse("a.test?x=1,b.test#f,c.test.")));
        assertEquals("", join(EvalSites.parse("user@host,ho st,[::1,[::1]x,a:b:c")));
        // "[::1]:" passes validSite in Go (empty port after the bracket); the device never matches it.
        assertEquals("[::1]:", join(EvalSites.parse("[::1]:")));
        assertFalse(EvalSites.matches("http://[::1]/", Collections.singletonList("[::1]:")));
        assertTrue(EvalSites.parse(null).isEmpty());
    }

    @Test
    public void matchingAsIOS() {
        List<String> sites = EvalSites.parse("localhost, app.test:3000, *.example.com, other.test");
        assertTrue(EvalSites.matches("http://localhost:8893/a", sites));
        assertTrue(EvalSites.matches("http://LOCALHOST/", sites));
        assertTrue(EvalSites.matches("http://app.test:3000/", sites));
        assertFalse(EvalSites.matches("http://app.test/", sites));
        assertTrue(EvalSites.matches("https://a.example.com/", sites));
        assertTrue(EvalSites.matches("https://a.b.example.com/", sites));
        assertFalse("subdomains only", EvalSites.matches("https://example.com/", sites));
        assertFalse(EvalSites.matches("https://badexample.com/", sites));
        assertTrue("a host pattern matches any port", EvalSites.matches("https://other.test:8443/", sites));
        assertFalse(EvalSites.matches("ftp://localhost/", sites));
        assertFalse(EvalSites.matches("about:blank", sites));
        assertTrue(EvalSites.matches("https://anything.test/", Collections.singletonList("*")));
        assertTrue(EvalSites.matches("http://[::1]:8080/", Collections.singletonList("[::1]:8080")));
        assertFalse(EvalSites.matches("http://[::1]:8081/", Collections.singletonList("[::1]:8080")));
        // A port pattern compares with the default port when the URL has none.
        assertTrue(EvalSites.matches("https://secure.test/", Collections.singletonList("secure.test:443")));
        assertFalse(EvalSites.matches("https://x.test/", null));
    }

    @Test
    public void originAsLocationOriginWritesIt() {
        assertEquals("http://127.0.0.1:8893", EvalSites.origin("http://127.0.0.1:8893/article.html?x#y"));
        assertEquals("https://example.com", EvalSites.origin("HTTPS://Example.COM:443/path"));
        assertEquals("http://example.com", EvalSites.origin("http://example.com:80"));
        assertEquals("http://[::1]:8080", EvalSites.origin("http://[::1]:8080/"));
        assertEquals("https://water.relayapp.invalid", EvalSites.origin("https://water.relayapp.invalid/index.html"));
        assertNull(EvalSites.origin("about:blank"));
        assertNull(EvalSites.origin("data:text/html,hi"));
        assertEquals("localhost:3000", EvalSites.displayOrigin("http://localhost:3000"));
    }

    @Test
    public void urlPartsAcceptsWhatJavaNetUriRefuses() {
        UrlParts u = UrlParts.parse("https://my_host.example/a%20b/c?q#f");
        assertEquals("my_host.example", u.host);
        assertEquals("/a b/c", u.path);
        assertEquals(-1, u.port);
        assertEquals(Arrays.asList("https", "user.test", "8080"),
                Arrays.asList(UrlParts.parse("https://me:pw@User.Test:8080").scheme, UrlParts.parse("https://me:pw@User.Test:8080").host,
                        String.valueOf(UrlParts.parse("https://me:pw@User.Test:8080").port)));
        assertNull(UrlParts.parse("no scheme here"));
    }
}
