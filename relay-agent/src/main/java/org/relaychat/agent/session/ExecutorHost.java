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

    /** Gives the page to the person (the bar shows the reason and Done) and returns at once; false when no browser. */
    boolean handOver(AgentCommand command, String reason);

    /** Closes the browser: the bot's {@code close}, or a page that stopped responding. */
    void closeBrowser(boolean frozen);

    /** Why the agent should stop acting now ("the person took the page over", …), or null. */
    String interruption();

    /** One short line of what the agent is doing, shown on the bar. */
    void activity(String text);

    /** The host whose HTTP sign-in dialog waits for the person over the page, if any. */
    String pendingHttpAuth();
}
