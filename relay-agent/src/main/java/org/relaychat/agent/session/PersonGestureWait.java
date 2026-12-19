package org.relaychat.agent.session;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * rc-3 BROW-073 (owner: «сложно смахнуть, особенно когда агент управляет страницей и скроллит где-то вниз»): the
 * person's gesture wins over the agent. While the person's finger is on the agent's page (a drag of the browser sheet or
 * of the page) or the sheet still settles after it, a command that moves the page waits until the gesture ends, at most
 * {@link #MAX_WAIT_MS}, then acts anyway. Reads never wait, and the session is neither paused nor stopped: the command
 * just starts a moment later. iOS: {@code AgentBrowserExecutor.actionsAfterPersonGesture} and
 * {@code AgentBrowserSession.agentWaitForPersonGesture}.
 */
public final class PersonGestureWait {
    private PersonGestureWait() {
    }

    /** The longest a command waits for the person's gesture; then it acts (a finger resting on the page never blocks). */
    public static final long MAX_WAIT_MS = 15_000;
    /** How often the gesture is looked at while a command waits. */
    public static final long POLL_MS = 50;

    /** The commands that move or change the page: they wait for the person's gesture. */
    public static final Set<String> ACTIONS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "open", "navigate", "click", "tap_at", "hover", "type", "select", "set_checked", "scroll", "scroll_to", "press",
            "back", "forward", "reload")));

    /** Whether {@code action} waits for the person's gesture (reads, wait, hand_over, close and console do not). */
    public static boolean waits(String action) {
        return action != null && ACTIONS.contains(action);
    }

    /** What the wait looks at. Any thread. */
    public interface Probe {
        /** The person's finger is on the page's browser, or its sheet still settles. */
        boolean gesture();

        /** The command should stop waiting (cancelled, the task stopped, the page gone). */
        boolean interrupted();
    }

    /**
     * Waits while {@code probe} reports a gesture, at most {@code maxMs}; returns the milliseconds waited (0 when there
     * was no gesture). Stops early when the probe says the command was interrupted. The runner's thread.
     */
    public static long await(Probe probe, Clock clock, long maxMs, long pollMs) throws InterruptedException {
        if (!probe.gesture()) return 0;
        final long started = clock.elapsedMs();
        while (true) {
            long waited = clock.elapsedMs() - started;
            if (waited >= maxMs || probe.interrupted()) return waited;
            clock.sleep(Math.max(1, Math.min(pollMs, maxMs - waited)));
            if (!probe.gesture()) return clock.elapsedMs() - started;
        }
    }
}
