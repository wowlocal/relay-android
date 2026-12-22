package org.relaychat.agent.session;

import org.relaychat.agent.page.PageRuntime;
import org.relaychat.agent.wire.AgentCommand;

/** What the verbs need from the session (iOS {@code AgentBrowserHost}). Called on the runner thread; blocking. */
public interface ExecutorHost {
    /**
     * The page to act on, opening the browser at {@code url} (or a blank start) when {@code open} and none is shown;
     * null when there is none.
     */
    PageRuntime agentPage(boolean open, String url);

    /** A freshly created browser already received the URL even if a fast
     * redirect changed runtime.url() before the first observation. */
    final class PageTarget {
        final PageRuntime runtime;
        final boolean navigationStarted;

        PageTarget(PageRuntime runtime, boolean navigationStarted) {
            this.runtime = runtime;
            this.navigationStarted = navigationStarted;
        }
    }

    default PageTarget pageForCommand(boolean open, String url) {
        return new PageTarget(agentPage(open, url), false);
    }

    /**
     * Gives the page to the person (the bar shows the reason and Done; offscreen: the request card with {@code message},
     * else the reason, and the element ringed, {@code ringTop} saying where it is) and returns at once; false when no
     * browser.
     */
    boolean handOver(AgentCommand command, String reason, String message, Boolean ringTop);

    /** The agent's page is offscreen (docs/relay/AGENT-OFFSCREEN.md): what the person sees on a hand-over. */
    default boolean offscreen() {
        return false;
    }

    /** Closes the browser: the bot's {@code close}, or a page that stopped responding. */
    void closeBrowser(boolean frozen);

    /** Why the agent should stop acting now ("the person took the page over", …), or null. */
    String interruption();

    /** One short line of what the agent is doing, shown on the bar. */
    void activity(String text);

    /**
     * The step a command takes now, in the fields its wording needs (docs/relay-browser-v2.md, D2): the action, the
     * element's own text (its text, else placeholder), what is typed, chosen, pressed or opened, the page's title. The
     * host shows it in the person's words (the dock, the chip) and returns that text for the label beside the ring.
     * Hosts without wording of their own show the executor's English line and draw no label.
     */
    default String step(String action, String label, String value, String title, String english) {
        activity(english);
        return "";
    }

    /** The host whose HTTP sign-in dialog waits for the person over the page, if any. */
    String pendingHttpAuth();

    /**
     * {@code eval}: whether the bot's code may run on {@code origin} (the page at {@code url}, which the server's list
     * allows): {@code trusted} (an always-allowed bot), {@code site} (a site grant, or the person's "Allow on This
     * Site"), {@code once}, or {@code denied} (the person, the deadline, a cancel, Stop). Blocks while the code sheet
     * is up.
     */
    String approveEval(AgentCommand command, String url, String origin, String purpose, String code, String world);

    /** The page at {@code url} is the bot's own app (its code needs no permission: {@code approval: app}). */
    boolean isOwnApp(String url, String botUserId);

    /**
     * The no_browser detail. Offscreen (§4.1 rule 5): the person's own browser is never the bot's, so the detail names
     * the address it shows, if any: the bot can open it, or read it with page_text.
     */
    default String noBrowserDetail() {
        return "no browser is open on the person's device; call open (with a url) first";
    }
}
