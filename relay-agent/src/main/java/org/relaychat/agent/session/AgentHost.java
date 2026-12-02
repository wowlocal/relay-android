package org.relaychat.agent.session;

import org.relaychat.agent.page.PageRuntime;
import org.relaychat.agent.wire.AgentCommand;
import org.relaychat.agent.wire.AgentResult;

/**
 * What the session needs from the app that hosts it (iOS {@code AgentSessionHost.swift}): its screens, how to show the
 * session's views, and the app's state. No Android types: Relay's adapter ({@code org.telegram.relay.agent}) implements
 * these over ArticleViewer, BottomSheetTabs and the library's views. Every method may block the calling thread (the
 * session or runner thread, never the main thread) while the host does the work on the main thread.
 */
public final class AgentHost {
    private AgentHost() {
    }

    /** A page screen the agent drives: a browser (or later a bot app). Compared with {@code equals}. */
    public interface BrowserPage {
        /** The page's runtime; null while the screen has no web view (an Instant View page). */
        PageRuntime runtime();

        /** A bot app's id, or null for the browser. */
        String appId();

        /** The bot that made the app, or null for the browser. */
        String appBotUserId();

        /** Still there: on screen or minimized, not closed or destroyed. */
        boolean isAlive();

        /**
         * Closes the screen (the bot's {@code close}); {@code frozen}: its JavaScript is stuck, so its renderer is
         * terminated first where the platform allows (docs/relay/AGENT-BROWSER.md §4.10, §8.2).
         */
        void close(boolean frozen);
    }

    /** The host's screens. */
    public interface Screens {
        /** The topmost page screen: a browser shown on top, else the browser the person minimized last. */
        BrowserPage topPage();

        /** Shows a new browser at {@code url} on top; null when none can be shown now. */
        BrowserPage openBrowser(String url);

        /** The page is a browser the person minimized (Relay's tab strip). */
        boolean isMinimized(BrowserPage page);

        /** Brings a minimized browser back on top. */
        void maximize(BrowserPage page);

        /** The host whose HTTP sign-in dialog waits for the person over the page, if any. */
        String pendingHttpAuth(BrowserPage page);

        /** {@code page_text {url?}}: the text of a page the person looked at; null when the host keeps none. */
        AgentResult pageText(AgentCommand command);

        /**
         * A command starts ({@code true}) or ends ({@code false}) on {@code page}: a minimized browser's paused page is
         * resumed while a bot drives it (docs/relay/AGENT-BROWSER.md §8.3) and paused again after.
         */
        void driving(BrowserPage page, boolean driving);

        /** How the browser is hosted now (activity, dialog, minimized, none), for the debug state. */
        String hosting(BrowserPage page);
    }

    /** The person's answer to the permission prompt. */
    public enum ConsentAnswer { ALLOW, ALWAYS, DENY }

    public interface ConsentListener {
        /** Called once, on any thread. */
        void onAnswer(ConsentAnswer answer);
    }

    /** A permission prompt on screen. */
    public interface ConsentPrompt {
        /** Answers as the prompt's buttons do (the debug remote, a cancel, the deadline) and takes it away. */
        void answer(ConsentAnswer answer);

        /** The prompt's text (debug state). */
        String debugText();
    }

    /** What the agent bar shows. */
    public static final class BarState {
        public final String botName;
        /** driving, hand_over, person_has_page. */
        public final String mode;
        public final String activity;
        public final String reason;
        public final int refused;

        public BarState(String botName, String mode, String activity, String reason, int refused) {
            this.botName = botName;
            this.mode = mode;
            this.activity = activity != null ? activity : "";
            this.reason = reason;
            this.refused = refused;
        }

        /** The bar's text as the person reads it. */
        public String text() {
            if ("hand_over".equals(mode)) {
                return botName + " handed you the page: " + (reason != null ? reason : "") + " · Done";
            }
            if ("person_has_page".equals(mode)) {
                return "You have the page" + (refused > 0 ? " · " + botName + " asked " + refused + " time" + (refused == 1 ? "" : "s") : "") + " · Give back";
            }
            return botName + " is using the browser" + (activity.isEmpty() ? "" : " · " + activity);
        }
    }

    /** Listeners for the bar's buttons (Done in a hand-over; phase 2 adds Take over, Give back and Stop). */
    public interface BarActions {
        void done();

        void stop(boolean forget);

        void takeOver();

        void giveBack();
    }

    /** The session's views: the permission sheet and the agent bar (iOS {@code AgentSessionPresenting}). */
    public interface Ui {
        /** Shows the prompt ("Let <bot> use your browser?"); null when nothing can be presented now (counts as no). */
        ConsentPrompt askConsent(String botName, String detail, ConsentListener listener);

        /** Shows (or moves) the bar onto {@code page}'s screen with this state. */
        void showBar(BrowserPage page, BarState state, BarActions actions);

        void removeBar();
    }

    /** The app's state, for what may be claimed now. */
    public interface AppState {
        /** The app is in front (Relay: !ApplicationLoader.mainInterfacePaused). */
        boolean isForeground();

        /** This account is the one shown (only it drives the browser, docs/relay/AGENT-BROWSER.md §7.12). */
        boolean isSelectedAccount();
    }
}
