package org.relaychat.agent.policy;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Who may run code where without the code sheet (iOS {@code AgentBrowserSession}: {@code siteGrants},
 * {@code isTrusted}, {@code agentApproveEval}, {@code updateCodeGrantOnBar}; docs/relay-agent-browser.md, "Eval", steps
 * 2-5):
 *
 * <ul>
 *   <li>the page's origin must match the server's {@code eval_allowed_sites}, else {@code refused};</li>
 *   <li>an always-allowed bot (Always Allow, not stopped since, and holding the browser now) is trusted;</li>
 *   <li>a site grant ("Allow on This Site Until I Close the Browser") is per bot and origin, and ends with Stop,
 *       closing the browser, the bot's {@code close} and the end of its browser permission;</li>
 *   <li>otherwise the person is asked.</li>
 * </ul>
 *
 * Kept in memory only (iOS too); the session's thread owns it, the methods are synchronized for the debug state.
 */
public final class EvalGrants {
    /** What {@link #decide} says before the sheet. */
    public enum Decision {
        /** The origin is not one the server allows: {@code site_not_allowed}, {@code approval: refused}. */
        REFUSED("refused"),
        /** An always-allowed bot: runs at once. */
        TRUSTED("trusted"),
        /** A site grant covers it: runs at once. */
        SITE("site"),
        /** The code sheet asks the person. */
        ASK("ask");

        public final String wire;

        Decision(String wire) {
            this.wire = wire;
        }
    }

    private final Map<String, Set<String>> siteGrants = new HashMap<String, Set<String>>();
    /** The server's list as the latest eval command carried it; null before any eval. */
    private List<String> allowedSites;

    /** iOS {@code isTrusted}: holds the browser now, always allowed, and not stopped since. */
    public static boolean isTrusted(String bot, Collection<String> allowedBots, Permissions permissions) {
        return allowedBots.contains(bot) && permissions.alwaysAllowed.contains(bot) && !permissions.askNextTime.contains(bot);
    }

    /** An eval command arrived: its {@code eval_allowed_sites} is the server's list now. */
    public synchronized void setAllowedSites(List<String> sites) {
        allowedSites = sites != null ? new ArrayList<String>(sites) : new ArrayList<String>();
    }

    public synchronized List<String> allowedSites() {
        return allowedSites != null ? new ArrayList<String>(allowedSites) : null;
    }

    /**
     * Before the sheet: {@code url} is the page the code would run on, {@code sites} the command's
     * {@code eval_allowed_sites}.
     */
    public synchronized Decision decide(String bot, String url, List<String> sites, Collection<String> allowedBots,
                                        Permissions permissions) {
        if (!EvalSites.matches(url, sites)) {
            return Decision.REFUSED;
        }
        if (isTrusted(bot, allowedBots, permissions)) {
            return Decision.TRUSTED;
        }
        String origin = EvalSites.origin(url);
        if (origin != null && hasSite(bot, origin)) {
            return Decision.SITE;
        }
        return Decision.ASK;
    }

    /**
     * The person answered "Allow on This Site": kept only while the bot still holds the browser (Stop may have ended it
     * while the sheet was up). False when it was not kept (the answer then counts as denied, as on iOS).
     */
    public synchronized boolean grantSite(String bot, String origin, Collection<String> allowedBots) {
        if (!allowedBots.contains(bot)) {
            return false;
        }
        Set<String> origins = siteGrants.get(bot);
        if (origins == null) {
            origins = new TreeSet<String>();
            siteGrants.put(bot, origins);
        }
        origins.add(origin);
        return true;
    }

    public synchronized boolean hasSite(String bot, String origin) {
        Set<String> origins = siteGrants.get(bot);
        return origins != null && origins.contains(origin);
    }

    /** The origins the person allowed {@code bot} ("Allow on This Site"), sorted; empty when none. */
    public synchronized List<String> sites(String bot) {
        Set<String> origins = siteGrants.get(bot);
        return origins != null ? new ArrayList<String>(origins) : new ArrayList<String>();
    }

    /** The bot's {@code close}: its grants end with its browser permission. */
    public synchronized void clearBot(String bot) {
        siteGrants.remove(bot);
    }

    /**
     * Stop, the browser closed (also {@code LaunchActivity.onDestroy}, §8.4), the browser permission ended for every
     * bot: every grant goes.
     */
    public synchronized void clearAll() {
        siteGrants.clear();
    }

    /**
     * The bar's code line while {@code bot} drives the page at {@code url} (iOS {@code updateCodeGrantOnBar}); null for
     * none.
     */
    public synchronized String barLine(String bot, String url, Collection<String> allowedBots, Permissions permissions) {
        String origin = url != null ? EvalSites.origin(url) : null;
        if (bot == null || origin == null) {
            return null;
        }
        String site = EvalSites.displayOrigin(origin);
        if (isTrusted(bot, allowedBots, permissions)) {
            if (allowedSites != null) {
                return EvalSites.matches(url, allowedSites) ? "</> Always allowed to run code on " + site : null;
            }
            return "</> Always allowed to run code on allowed sites";
        }
        if (hasSite(bot, origin)) {
            return "</> Can run its own code on " + site + " without asking";
        }
        return null;
    }

    /** {@code siteGrants}, {@code evalAllowedSites} and {@code trustedBots} for the debug state. */
    public synchronized JsonObject debugState(Collection<String> allowedBots, Permissions permissions) {
        JsonObject o = new JsonObject();
        JsonObject grants = new JsonObject();
        for (Map.Entry<String, Set<String>> e : new TreeMap<String, Set<String>>(siteGrants).entrySet()) {
            JsonArray a = new JsonArray();
            for (String origin : e.getValue()) a.add(origin);
            grants.add(e.getKey(), a);
        }
        o.add("siteGrants", grants);
        JsonArray sites = new JsonArray();
        if (allowedSites != null) {
            for (String s : allowedSites) sites.add(s);
        }
        o.add("evalAllowedSites", sites);
        JsonArray trusted = new JsonArray();
        for (String bot : new TreeSet<String>(allowedBots)) {
            if (isTrusted(bot, allowedBots, permissions)) trusted.add(bot);
        }
        o.add("trustedBots", trusted);
        return o;
    }
}
