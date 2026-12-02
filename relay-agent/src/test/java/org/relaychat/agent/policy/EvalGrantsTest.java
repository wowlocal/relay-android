package org.relaychat.agent.policy;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** iOS {@code AgentBrowserSession.agentApproveEval}, {@code isTrusted} and {@code updateCodeGrantOnBar}. */
public class EvalGrantsTest {
    private static final List<String> SITES = EvalSites.parse("localhost, *.example.com");

    @Test
    public void decisionOrder() {
        EvalGrants g = new EvalGrants();
        Set<String> allowed = new HashSet<String>(Collections.singletonList("bot"));
        Permissions none = Permissions.empty();
        // Step 2: a site the server does not allow is refused before anything else, even for a trusted bot.
        Permissions always = new Permissions(Arrays.asList("bot"), null);
        assertEquals(EvalGrants.Decision.REFUSED, g.decide("bot", "https://evil.test/", SITES, allowed, always));
        // Step 3: Always Allow + holding the browser = trusted.
        assertEquals(EvalGrants.Decision.TRUSTED, g.decide("bot", "http://localhost:3000/", SITES, allowed, always));
        // Not holding the browser now (Stop, closed): not trusted (AgentBrowserSession.swift:745).
        assertEquals(EvalGrants.Decision.ASK, g.decide("bot", "http://localhost:3000/", SITES, new HashSet<String>(), always));
        // Stopped since (askNextTime): not trusted.
        Permissions stopped = new Permissions(Arrays.asList("bot"), Arrays.asList("bot"));
        assertEquals(EvalGrants.Decision.ASK, g.decide("bot", "http://localhost:3000/", SITES, allowed, stopped));
        // Step 5: a site grant per bot and origin.
        assertTrue(g.grantSite("bot", "http://localhost:3000", allowed));
        assertEquals(EvalGrants.Decision.SITE, g.decide("bot", "http://localhost:3000/x", SITES, allowed, none));
        assertEquals("another port is another origin", EvalGrants.Decision.ASK, g.decide("bot", "http://localhost:4000/", SITES, allowed, none));
        assertEquals("another bot", EvalGrants.Decision.ASK, g.decide("other", "http://localhost:3000/", SITES, allowed, none));
    }

    @Test
    public void grantsEndWithThePermission() {
        EvalGrants g = new EvalGrants();
        Set<String> allowed = new HashSet<String>(Arrays.asList("a", "b"));
        // Allow on This Site after Stop ended the permission counts as denied (AgentBrowserSession.swift:735).
        assertFalse(g.grantSite("c", "https://x.example.com", allowed));
        g.grantSite("a", "https://x.example.com", allowed);
        g.grantSite("b", "https://x.example.com", allowed);
        g.clearBot("a");  // the bot's close
        assertFalse(g.hasSite("a", "https://x.example.com"));
        assertTrue(g.hasSite("b", "https://x.example.com"));
        g.clearAll();     // Stop, browser closed, activity destroyed (§8.4)
        assertFalse(g.hasSite("b", "https://x.example.com"));
    }

    @Test
    public void barLine() {
        EvalGrants g = new EvalGrants();
        Set<String> allowed = new HashSet<String>(Collections.singletonList("bot"));
        Permissions always = new Permissions(Arrays.asList("bot"), null);
        assertEquals("</> Always allowed to run code on allowed sites", g.barLine("bot", "https://a.example.com/", allowed, always));
        g.setAllowedSites(SITES);
        assertEquals("</> Always allowed to run code on a.example.com", g.barLine("bot", "https://a.example.com/", allowed, always));
        assertNull(g.barLine("bot", "https://example.com/", allowed, always));
        g.grantSite("bot", "http://localhost:3000", allowed);
        assertEquals("</> Can run its own code on localhost:3000 without asking",
                g.barLine("bot", "http://localhost:3000/p", allowed, Permissions.empty()));
        assertNull(g.barLine("bot", "about:blank", allowed, always));
        assertEquals("[\"bot\"]", g.debugState(allowed, always).get("trustedBots").toString());
    }
}
