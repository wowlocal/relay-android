package org.relaychat.agent.session;

import org.relaychat.agent.browserkit.AgentLanguage;
import org.relaychat.agent.browserkit.AgentStrings;
import org.relaychat.agent.page.PageRuntime;
import org.relaychat.agent.wire.AgentCommand;
import org.relaychat.agent.wire.AgentResult;

/**
 * What the session needs from the app that hosts it (iOS {@code AgentSessionHost.swift}): its screens, how to show the
 * session's views, and the app's state. No Android types: Relay's adapter (the app's relay.agent package) implements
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
         * terminated first where the platform allows (docs/relay/AGENT-BROWSER.md §4.10, §8.2), and only with the app in
         * front at that moment; from the background the host recovers the stuck renderer when the app is in front again
         * (AGENT-OFFSCREEN.md, independent review Important 2).
         */
        void close(boolean frozen);

        /** The site moved to the cloud. Discard its stale local copy even while it is being watched. */
        default void closeAfterCloudTransfer() {
            close(false);
        }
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

        /**
         * The browser that opened {@code page} with {@code window.open} or a {@code target=_blank} form (a sign-in
         * popup), or that browser's own opener when it is gone too: the nearest one still alive; null when
         * {@code page} is not a popup or no opener lives (docs/relay/AGENT-BROWSER.md §4.9).
         */
        BrowserPage openerOf(BrowserPage page);

        // Offscreen (docs/relay/AGENT-OFFSCREEN.md §4.2): the account's own agent page, never the person's browser.

        /** The account's agent page (staged or watched; the top of its popup stack), or null. */
        default BrowserPage agentPage() {
            return null;
        }

        /** Makes the account's agent page on the stage at {@code url} (never shown); null when none can be made now. */
        default BrowserPage openAgentPage(String url) {
            return null;
        }

        /**
         * Parallel tasks: the task's agent page ({@code task}: {@code <bot>/<task id>}; the top of its popup stack), or
         * null. Hosts without tasks have one page per account.
         */
        default BrowserPage agentPage(String task) {
            return agentPage();
        }

        /** Parallel tasks: makes the task's agent page on the stage at {@code url}; null when none can be made now. */
        default BrowserPage openAgentPage(String task, String url) {
            return openAgentPage(url);
        }

        /**
         * An evictable task page with no command for a while is throttled ({@code on}: {@code WebView.onPause()},
         * forceVisible off, its media paused) and resumed before its next command (docs relay-agent-tasks.md, Android).
         */
        default void throttle(BrowserPage page, boolean on) {
        }

        /** The memory class the host reports (debug); the session's memory rule is called by the host itself. */
        default String memoryNote() {
            return "";
        }

        /** {@code staged}, {@code watched} or {@code closed} for an agent page; null for any other page. */
        default String placement(BrowserPage page) {
            return null;
        }

        /**
         * The agent page is between watched and staged now (an unwatch animation runs; iOS review #3): a command waits
         * for it to settle instead of acting on a page that is being moved.
         */
        default boolean inTransit(BrowserPage page) {
            return false;
        }

        /** Shows the agent page to the person (the same view, no reload). */
        default void watch(BrowserPage page) {
        }

        /** Puts a watched agent page back on the stage. */
        default void unwatch(BrowserPage page) {
        }

        /**
         * The session no longer holds the agent page (the person's Stop): staged, it closes; watched, it stays as the
         * person's ordinary browser.
         */
        default void releaseAgentPage(BrowserPage page) {
        }

        /** The person has the agent page now (Take over, a hand-over) or not: its native focus (§8 rules 3, 4). */
        default void personFocus(BrowserPage page, boolean on) {
        }

        /** The address the person's own browser shows (shown or minimized), or null. */
        default String personLiveUrl() {
            return null;
        }

        /**
         * rc-3 BROW-073: the person's finger is on {@code page}'s browser (a drag of its sheet or of the page), or the
         * sheet still settles after one. Page-moving commands wait for it ({@link PersonGestureWait}). Any thread.
         */
        default boolean personGesture(BrowserPage page) {
            return false;
        }
    }

    /** The person's answer to the permission prompt. */
    public enum ConsentAnswer { ALLOW, ALWAYS, DENY }

    public interface ConsentListener {
        /** Called once, on any thread. */
        void onAnswer(ConsentAnswer answer);
    }

    /** A permission question (the alert), on screen or waiting for its turn. */
    public interface ConsentPrompt {
        /** Answers as the alert's buttons do (the debug remote, a cancel, the deadline, Stop) and takes it away. */
        void answer(ConsentAnswer answer);

        /** The alert's title, text and buttons (debug state). */
        String debugText();

        /**
         * Parallel tasks: another command of the same bot waits on this question for {@code host}; the alert's text names
         * every site waiting ("… wants to open github.com and en.wikipedia.org …"). Hosts that cannot update it ignore it.
         */
        default void addHost(String host) {
        }

        /** Whether the alert is on screen now (false: it waits until the shown one closes). */
        default boolean shown() {
            return true;
        }
    }

    /** The person's answer to the code sheet (eval). */
    public enum EvalAnswer { DENY, ONCE, SITE }

    public interface EvalListener {
        /** Called once, on any thread. */
        void onAnswer(EvalAnswer answer);
    }

    /** The code sheet on screen. */
    public interface EvalPrompt {
        /** Answers as the sheet's buttons do (the debug remote, a cancel, Stop, the deadline) and takes it away. */
        void answer(EvalAnswer answer);

        /** The sheet's text (debug state). */
        String debugText();
    }

    /**
     * The agent's dock under the page (docs/relay-browser-v2.md, 1.1–1.6; iOS {@code RelayAgentBrowserBar}), as the
     * session words it in the task's language (D1): while the agent drives, the current step in the chat's words
     * («👆 Нажимаю «В корзину»…», between commands the last step) over «Виталик · DNS · корзина · на телефоне» with ✋ and
     * ■; «✋ Ваш ход» with the bot's message and «Готово» / «Не могу» while the bot handed the page over (the dock is the
     * request card: nothing covers the page); «✋ Страница у вас» with «Продолжить» alone while the person has it. The
     * code line («the bot may run its own code here») and Stop and Forget are in the dock's touch-and-hold menu.
     */
    public static final class BarState {
        /** The bot and the task: "Виталик · DNS · корзина". */
        public final String botName;
        /** driving, hand_over, person_has_page. */
        public final String mode;
        /** The headline while driving: the current step with "…", the last step between commands, or "" (thinking). */
        public final String activity;
        public final String reason;
        public final int refused;
        /** "Can run its own code on <site> without asking" (in the task's language), or null. */
        public final String codeLine;
        public final boolean forgettable;
        /** Always false since v2 (the dock carries Done); kept for hosts that still float a request card. */
        public final boolean cardCarriesDone;
        /** The task's language (the dock's words). */
        public final AgentLanguage language;
        /** The bot's cleaned hand-over message (hand_over), else "". */
        public final String message;
        /** «Не могу» is offered (the hand-over's plugin knows that end state). */
        public final boolean declinable;
        /** Null outside a cloud transfer. -1 prepares, 0 to 99 sends, 100 verifies. */
        public final Integer uploadPercent;

        public BarState(String botName, String mode, String activity, String reason, int refused) {
            this(botName, mode, activity, reason, refused, null, false);
        }

        public BarState(String botName, String mode, String activity, String reason, int refused, String codeLine, boolean forgettable) {
            this(botName, mode, activity, reason, refused, codeLine, forgettable, false);
        }

        public BarState(String botName, String mode, String activity, String reason, int refused, String codeLine, boolean forgettable,
                        boolean cardCarriesDone) {
            this(botName, mode, activity, reason, refused, codeLine, forgettable, cardCarriesDone, AgentLanguage.EN, reason, false);
        }

        public BarState(String botName, String mode, String activity, String reason, int refused, String codeLine, boolean forgettable,
                        boolean cardCarriesDone, AgentLanguage language, String message, boolean declinable) {
            this(botName, mode, activity, reason, refused, codeLine, forgettable, cardCarriesDone, language, message, declinable, null);
        }

        public BarState(String botName, String mode, String activity, String reason, int refused, String codeLine, boolean forgettable,
                        boolean cardCarriesDone, AgentLanguage language, String message, boolean declinable, Integer uploadPercent) {
            this.uploadPercent = "cloud_returning".equals(mode) ? uploadPercent : null;
            this.botName = botName != null ? botName : "";
            this.mode = mode;
            this.activity = activity != null ? activity : "";
            this.reason = reason;
            this.refused = refused;
            this.codeLine = codeLine;
            this.forgettable = forgettable;
            this.cardCarriesDone = cardCarriesDone;
            this.language = language != null ? language : AgentLanguage.EN;
            this.message = message != null ? message.trim() : "";
            this.declinable = declinable;
        }

        public AgentStrings strings() {
            return new AgentStrings(language);
        }

        /** The bot's name alone (the label is "Виталик · task"). */
        public String bot() {
            int i = botName.indexOf(" · ");
            return i >= 0 ? botName.substring(0, i) : botName;
        }

        public boolean returnFailed() {
            return "cloud_failed".equals(mode) || "cloud_unverified".equals(mode) || "cloud_size".equals(mode) || "cloud_rate".equals(mode) || "local_unconfirmed".equals(mode);
        }

        /** The dock's headline. */
        public String title() {
            AgentStrings s = strings();
            if (returnFailed()) return s.returnCloudFailed();
            if (uploadPercent != null) {
                if (uploadPercent < 0) return s.preparingCloud();
                if (uploadPercent == 100) return s.verifyingCloud();
                return s.uploadingCloud(uploadPercent);
            }
            if ("cloud_returning".equals(mode)) return s.returnCloudPending();
            if ("cloud_hand_over".equals(mode) || "hand_over".equals(mode)) return "✋ " + s.yourTurn();
            if ("cloud_person".equals(mode) || "person_has_page".equals(mode)) return "✋ " + s.youHaveThePage();
            return activity.isEmpty() ? s.thinking() : activity;
        }

        /** The dock's second line: «Виталик · DNS · корзина · на телефоне», or who waits while the person has the page. */
        public String detail() {
            if ("cloud_returning".equals(mode) || returnFailed()) return botName;
            if ("cloud_person".equals(mode) || "person_has_page".equals(mode)) {
                return strings().botWaits(bot(), refused);
            }
            return botName + " · " + strings().onPhone();
        }

        /** The hand-over's message in the dock (shown as the bot wrote it), "" in the other modes. */
        public String handOverMessage() {
            if ("cloud_size".equals(mode)) return strings().returnCloudSize();
            if ("cloud_rate".equals(mode)) return strings().returnCloudRate();
            if ("local_unconfirmed".equals(mode)) return strings().localUnconfirmed();
            if (returnFailed()) return strings().returnCloudWhy("cloud_unverified".equals(mode));
            if (!"hand_over".equals(mode) && !"cloud_hand_over".equals(mode)) return "";
            if (!message.isEmpty()) return message;
            return reason != null ? reason.trim() : "";
        }

        /**
         * The old floating bar's request (before v2): the bot's reason, and "Tap Done when you're finished." only when
         * the reason does not already say Done. Bot apps' person pages (RelayPersonPage) still float that bar.
         */
        public static String handOverDetail(String reason) {
            String r = reason != null ? reason.trim() : "";
            if (r.isEmpty()) {
                return "Tap Done when you're finished.";
            }
            if (MENTIONS_DONE.matcher(r).find()) {
                return r;
            }
            return r + "\nTap Done when you're finished.";
        }

        private static final java.util.regex.Pattern MENTIONS_DONE = java.util.regex.Pattern.compile("\\bdone\\b", java.util.regex.Pattern.CASE_INSENSITIVE);

        public boolean showsTakeOver() {
            return "driving".equals(mode);
        }

        public boolean showsGiveBack() {
            return "person_has_page".equals(mode);
        }

        public boolean showsDone() {
            return "hand_over".equals(mode) && !cardCarriesDone;
        }

        public boolean showsCant() {
            return showsDone() && declinable;
        }

        /** ■ on the dock's row: not while the person has the page (Stop is in the touch-and-hold menu then). */
        public boolean showsStop() {
            return !"person_has_page".equals(mode);
        }

        /**
         * The dock as the person reads it (iOS {@code debugText}): "title | detail | message | code | [buttons] | [Stop]".
         * The buttons keep their English names (checks key on them, not on the words).
         */
        public String text() {
            StringBuilder b = new StringBuilder(title());
            String d = detail();
            if (!d.isEmpty()) b.append(" | ").append(d);
            String m = handOverMessage();
            if (!m.isEmpty()) b.append(" | ").append(m);
            if (codeLine != null && !codeLine.isEmpty()) b.append(" | ").append(codeLine);
            if (showsTakeOver()) b.append(" | [Take over]");
            if (showsGiveBack()) b.append(" | [Give back]");
            if (showsDone()) b.append(" | [Done]");
            if (showsCant()) b.append(" | [I can't]");
            b.append(forgettable ? " | [Stop (hold: Forget)]" : " | [Stop]");
            return b.toString();
        }
    }

    /** Listeners for the bar's buttons. */
    public interface BarActions {
        default void retryReturn() {}
        default void continueHere() {}
        void done();

        void stop(boolean forget);

        void takeOver();

        void giveBack();

        /** «Не могу» on the dock (a hand-over whose plugin knows that end state). */
        default void cantDo() {
        }

        /**
         * A tap (not a scroll) on the cover or on the page (docs/relay-browser-v2.md, D4): the agent pauses and the page
         * is the person's, only while the task is live (a command runs or ran within the keep-awake gap), never while a
         * permission or code question is up. True when it paused. Never on the main thread.
         */
        default boolean pauseByTouch() {
            return false;
        }
    }

    /**
     * What the pill shows while the agent's page is offscreen (docs/relay/AGENT-OFFSCREEN.md §5.2, iOS
     * {@code AgentPresenceState}): who browses where, what it does, the keep-awake, and whether it needs the person.
     */
    public static final class Presence {
        /** {@code working} (a command runs or ran in the last 20 s), {@code idle}, {@code attention}, {@code done}. */
        public final String state;
        public final String botName;
        public final String host;
        public final String activity;
        /** The bot's cleaned message during a hand-over (attention), else null. */
        public final String attention;
        /** The phone is kept awake for this run (the "Awake" glyph). */
        public final boolean awake;
        /** The person has the page (Take over). */
        public final boolean personHasPage;
        /** Stop's touch and hold offers Stop and Forget Permission (an always-allowed bot). */
        public final boolean forgettable;
        /** The page the pill is for (the UI hides the pill while it is watched). */
        public final BrowserPage page;
        /** Parallel tasks: this task's key ({@code <bot>/<task>}) and title ("" when none). */
        public String key = "";
        public String title = "";
        /**
         * Parallel tasks: every live task of the account, the front one ({@code this}) first (the oldest request, else the
         * one working most recently). One entry: today's pill. Set by the session on the front presence only.
         */
        public java.util.List<Presence> tasks = new java.util.ArrayList<Presence>();
        /** A one-shot line the pill shows for 4 s ("Closed Vitalik · flights to make room"), or null. */
        public String notice;
        /**
         * Cloud hand-off (docs relay-cloud-handoff.md, "The task on the phone while its page is in the cloud"): a remote
         * task, whose page the cloud holds: drawn with the cloud glyph and "in the cloud"; its menu is Watch, Bring back
         * to phone, Keep on phone, Stop. {@code host} is its site; {@code page} is null.
         */
        public boolean cloud;
        /** The task's language (docs/relay-browser-v2.md, D1): the pill's, the list's and the menus' words. */
        public AgentLanguage lang = AgentLanguage.EN;
        /**
         * Cloud-first: why the task's page runs on the phone although the cloud browser is on (the command's
         * {@code cloud_fallback}: refused, kept_on_phone, site_on_phone, cloud_full, cloud_unavailable), or null. The row's
         * second line ({@code AgentStrings.cloudFallback}) while the task is not at work.
         */
        public String cloudNote;

        public AgentStrings strings() {
            return new AgentStrings(lang);
        }

        public Presence(String state, String botName, String host, String activity, String attention, boolean awake,
                        boolean personHasPage, boolean forgettable, BrowserPage page) {
            this.state = state;
            this.botName = botName != null ? botName : "Agent";
            this.host = host != null ? host : "";
            this.activity = activity != null ? activity : "";
            this.attention = attention;
            this.awake = awake;
            this.personHasPage = personHasPage;
            this.forgettable = forgettable;
            this.page = page;
        }

        public boolean attention() {
            return "attention".equals(state);
        }

        /** "Vitalik · flights" (or "Vitalik"): the first line of a task's row and card. */
        public String who() {
            return botName + (title == null || title.isEmpty() ? "" : " · " + title);
        }

        /** The list as compared (each row without its own list, so the front entry never compares itself). */
        String tasksSignature() {
            StringBuilder b = new StringBuilder();
            for (Presence p : tasks) {
                b.append(p.key).append('|').append(p.state).append('|').append(p.who()).append('|').append(p.host).append('|').append(p.activity)
                        .append('|').append(p.attention).append('|').append(p.awake).append('|').append(p.personHasPage).append('|').append(p.cloud).append('|').append(p.lang).append('|').append(p.cloudNote).append('\n');
            }
            return b.toString();
        }

        /** How many tasks the pill stands for (1 with no list). */
        public int count() {
            return Math.max(1, tasks.size());
        }

        /** One line for the debug state and the pill's content description (iOS {@code text}). */
        public String text() {
            if ("done".equals(state)) return "✓ " + who() + " finished";
            if (cloud) return "☁ " + who() + (host.isEmpty() ? "" : " · " + host) + " · in the cloud";
            StringBuilder b = new StringBuilder(who());
            if (!host.isEmpty()) b.append(personHasPage ? " · you have " : " is browsing ").append(host);
            if (attention != null) b.append(" · Needs you: ").append(attention);
            else if (!activity.isEmpty()) b.append(" · ").append(activity);
            if (awake) b.append(" · keeping awake");
            return b.toString();
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Presence)) return false;
            Presence p = (Presence) o;
            return state.equals(p.state) && botName.equals(p.botName) && host.equals(p.host) && activity.equals(p.activity)
                    && (attention == null ? p.attention == null : attention.equals(p.attention)) && awake == p.awake
                    && personHasPage == p.personHasPage && forgettable == p.forgettable
                    && (page == null ? p.page == null : page.equals(p.page))
                    && key.equals(p.key) && title.equals(p.title) && cloud == p.cloud && lang == p.lang
                    && (notice == null ? p.notice == null : notice.equals(p.notice)) && tasksSignature().equals(p.tasksSignature())
                    && (cloudNote == null ? p.cloudNote == null : cloudNote.equals(p.cloudNote));
        }

        @Override
        public int hashCode() {
            return text().hashCode();
        }
    }

    /** The pill's tap and touch-and-hold menu (§5.2). Called off the main thread by the host. */
    public interface PresenceActions {
        void watch();

        /** Watches first, then takes the page over (iOS review #8). */
        void takeOver();

        void stop(boolean forget);

        /** Parallel tasks: a row of the task list ({@code key}: {@code <bot>/<task>}). */
        default void watch(String key) {
            watch();
        }

        default void takeOver(String key) {
            takeOver();
        }

        /** Stop one task; {@code forget}: "Stop all of <bot>'s tasks and forget" (an always-allowed bot). */
        default void stop(String key, boolean forget) {
            stop(forget);
        }

        /** The list's footer and the notification's Stop: every task and bot. */
        default void stopAll() {
            stop(false);
        }
    }

    /**
     * The request card on a watched, handed-over page (§5.5): the bot, the page's real host, its cleaned message (else
     * its reason, else a default), Done / I can't (only with the plugin's {@code handover_declined}) / Stop; where the
     * ringed element is ({@code ringTop}: true in the top half, false in the bottom half, null no ring). The host docks
     * the card at the bottom of the page unless {@code ringTop} is false (then at the top, away from the ring; O4).
     */
    public static final class RequestCard {
        public final String botName;
        public final String host;
        public final String message;
        public final boolean declinable;
        public final Boolean ringTop;

        public RequestCard(String botName, String host, String message, boolean declinable, Boolean ringTop) {
            this.botName = botName;
            this.host = host != null ? host : "";
            this.message = message;
            this.declinable = declinable;
            this.ringTop = ringTop;
        }

        /** The card as the person reads it (debug state). */
        public String text() {
            return botName + (host.isEmpty() ? "" : " on " + host) + " | " + message + " | [Done]" + (declinable ? " [I can't]" : "") + " [Stop]";
        }
    }

    public interface RequestActions {
        void done();

        /** I can't (only offered with {@code handover_declined}). */
        void cantDo();

        void stop();
    }

    /** The session's views: the permission alert, the code card and sheet, the agent bar and the cover (iOS {@code AgentSessionPresenting}). */
    public interface Ui {
        /** The code card in the language of the bot's purpose (else the task's). */
        default EvalPrompt askEvalCard(String botName, String origin, String purpose, String code, String world, AgentLanguage language, EvalListener listener) {
            return askEvalCard(botName, origin, purpose, code, world, listener);
        }

        /** The code sheet in the language of the bot's purpose (else the task's). */
        default EvalPrompt askEval(String botName, String origin, String purpose, String code, String world, AgentLanguage language, EvalListener listener) {
            return askEval(botName, origin, purpose, code, world, listener);
        }

        /** Offscreen (§5.5): the code question as a card whose Review… opens the code sheet. */
        default EvalPrompt askEvalCard(String botName, String origin, String purpose, String code, String world, EvalListener listener) {
            return askEval(botName, origin, purpose, code, world, listener);
        }

        /** The pill (null: none). Called on every change; the host shows it only while the page is staged. */
        default void presence(Presence presence, PresenceActions actions) {
        }

        /** The request card for a handed-over page (null: none); shown while the page is watched. */
        default void requestCard(BrowserPage page, RequestCard card, RequestActions actions) {
        }

        /**
         * Asks whether {@code botName} may use the person's browser (docs/relay-consent-alert.md, BROW-050): Telegram's
         * alert «Разрешить доступ к браузеру?» with Allow, Always Allow and Cancel, in {@code language} (the conversation
         * that asked). {@code host}: the site the first command opens, or "" (later commands' sites come through
         * {@link ConsentPrompt#addHost}). One alert is on screen at a time: the host shows a question asked while another
         * is up once that one has closed. Null when this host can never ask (counts as no).
         */
        ConsentPrompt askConsent(String botName, String host, AgentLanguage language, ConsentListener listener);

        /**
         * The phone's permission question (docs/relay/AGENT-PHONE.md): the same alert, worded for the other apps on the
         * person's phone. Hosts without a phone question ask the browser's.
         */
        default ConsentPrompt askPhoneConsent(String botName, AgentLanguage language, ConsentListener listener) {
            return askConsent(botName, "", language, listener);
        }

        /**
         * Shows the code sheet ("Let <bot> run code on this page?"): the site ({@code origin}), the bot's purpose, the
         * code and what such code can do; {@code world} is where it will really run. Null when nothing can be
         * presented now (counts as Don't Allow).
         */
        EvalPrompt askEval(String botName, String origin, String purpose, String code, String world, EvalListener listener);

        /** Shows (or moves) the bar onto {@code page}'s screen with this state. */
        void showBar(BrowserPage page, BarState state, BarActions actions);

        void removeBar();

        /** Parallel tasks: the bar of {@code page} only (each task page has its own; one is watched at a time). */
        default void removeBar(BrowserPage page) {
            removeBar();
        }

        /** Parallel tasks: the task list is shown ({@code on}) or closed (the debug remote's {@code task-list}). */
        default void taskList(boolean on) {
        }

        /**
         * The cover over {@code page}'s web content while a command acts ({@code up}), or none: it swallows the person's
         * touches and shows "<bot> is working — tap Take over to help" above the bar for 2.5 s.
         */
        void setCover(BrowserPage page, boolean up, String botName);
    }

    /** A bot app's screen (B4): a page screen whose load reports the app verbs read. */
    public interface AppPage extends BrowserPage {
        /**
         * Waits up to {@code timeoutMs} for the page to finish loading {@code version} (reloading it when it shows
         * another version and the device's head is that one) and describes the load, iOS {@code loadReport}:
         * {@code {open: true, app, reloaded, version, load_ms, update_to_loaded_ms?, waited_ms, errors, failed?, console,
         * title}}, or {@code {open: true, app, reloaded: false, shown_version, detail, console}} when it did not.
         */
        com.google.gson.JsonObject loadReport(String version, long timeoutMs);
    }

    /**
     * The account's bot apps as the session's app verbs need them ({@code app_open}, {@code app_report}; docs
     * relay-agent-browser.md "The agent on an app"). Blocking calls; never on the main thread.
     */
    public interface Apps {
        /** The bot that made the app, or null when this device does not list it. */
        String botOf(String appId);

        /** The app's name ("" when unknown). */
        String nameOf(String appId);

        /** The app's head as the device lists it ("" before the first push), or null when unknown. */
        String headOf(String appId);

        /** The version of the head snapshot cached on this device, or "". */
        String cachedVersion(String appId);

        /** Pulls the list, heads and data now. */
        void pull(String reason);

        /** Makes {@code version} the app's head on this device (fetched if needed); false when it could not be. */
        boolean ensureVersion(String appId, String version);

        /** The app's screen shown on this device (on the main stack), or null. */
        AppPage openScreen(String appId);

        /** Shows the app's screen (its cached head) on top; null when it cannot be shown now. */
        AppPage show(String appId);

        /**
         * The report of every widget {@code version} declares (docs/relay-agent-browser.md "The agent": {@code {id, name,
         * size, sizes, interactive, shown_in_tab, rendered_by, rendered, version, ready, ready_ms, errors, console,
         * overflow, background}}), rendered by the live tile when it is on screen, else off screen, waiting at most
         * {@code timeoutMs}; null when it declares none. {@code background}: Relay is not in front, so nothing renders
         * ({@code rendered: false, reason: "relay in background"}, §8.9).
         */
        com.google.gson.JsonArray widgetReports(String appId, String version, boolean background, long timeoutMs);

        /** One contact sheet of the head's widgets at their sizes, light and dark (JPEG), or null. */
        byte[] widgetSheet(String appId);

        /** The Apps tab is on screen (Relay in front) with one of the app's widgets: this device claims a report at once. */
        boolean showsWidgetsOf(String appId);

        /**
         * False for a widget-only app ({@code relay.json} {@code "page": false} in the head this device has): it has no
         * page, so {@code app_open} answers {@code no_page}. True when the head is not known yet.
         */
        default boolean hasPage(String appId) {
            return true;
        }

        /**
         * {@code widget_snapshot} (docs/relay-widget-snapshot.md): the app's widgets ({@code widget} null: every one)
         * rendered offscreen at their tile size ({@code size} null: placed, else default) in each theme of {@code darks},
         * as one PNG with each render's report; null when this host cannot (the session answers unsupported).
         */
        default Snapshot widgetSnapshot(String appId, String widget, String size, boolean[] darks, long timeoutMs) {
            return null;
        }

        /** {@code app_snapshot}: the app's page in a fresh offscreen page at the window's size; null when this host cannot. */
        default Snapshot appSnapshot(String appId, String path, boolean[] darks, boolean full, long timeoutMs) {
            return null;
        }

        /**
         * {@code widget_snapshot} with {@code face} (relevance SPEC.md §8): the widget drawn with that face's
         * {@code relay.widget.relevance}; {@code face} null is the plain snapshot.
         */
        default Snapshot widgetSnapshot(String appId, String widget, String size, boolean[] darks, String face, long timeoutMs) {
            return face == null ? widgetSnapshot(appId, widget, size, darks, timeoutMs) : null;
        }

        /**
         * {@code app_snapshot} with {@code browse: true}: {@code relay.browse} runs in the snapshot page (never shown) and
         * the capture waits for the page's helper calls in flight, at most {@code browseWaitMs}; the report gets
         * {@code native} (the activity-log entries of the snapshot). {@code browseWaitMs} 0: as {@link #appSnapshot}.
         */
        default Snapshot appSnapshot(String appId, String path, boolean[] darks, boolean full, long timeoutMs, long browseWaitMs) {
            return appSnapshot(appId, path, darks, full, timeoutMs);
        }

        /** {@code widget_snapshot} with {@code browse: true} (as {@link #appSnapshot(String, String, boolean[], boolean, long, long)}). */
        default Snapshot widgetSnapshot(String appId, String widget, String size, boolean[] darks, String face, long timeoutMs, long browseWaitMs) {
            return widgetSnapshot(appId, widget, size, darks, face, timeoutMs);
        }

        /**
         * {@code app_log … live: true}: what the person sees of the app's tiles ({@code tiles}: widget, size, on_screen,
         * shows live/picture/nothing, picture_taken_ago_s, version, ready, text, errors, console) and, with
         * {@code picture}, one JPEG of the first tile; null when this host cannot tell.
         */
        default LiveTiles appLiveState(String appId, boolean picture) {
            return null;
        }

        /** {@link #appLiveState}'s answer. */
        final class LiveTiles {
            public final com.google.gson.JsonArray tiles;
            public final byte[] jpeg;

            public LiveTiles(com.google.gson.JsonArray tiles, byte[] jpeg) {
                this.tiles = tiles;
                this.jpeg = jpeg;
            }
        }

        /** The apps' activity log ({@code app_log}: native-helper outcomes and relay.log lines); null when this host keeps none. */
        default org.relaychat.agent.helpers.ActivityLog activityLog() {
            return null;
        }

        /** The ids of the apps {@code botUserId} made that this device lists. */
        default java.util.List<String> appsOf(String botUserId) {
            return new java.util.ArrayList<String>();
        }

        /**
         * {@code app_browse_debug}: a hidden-tab browse run now as app {@code appId} would (null: none), and its report;
         * null when this host cannot run one. Blocks (a lane thread).
         */
        default org.relaychat.agent.helpers.NativeHelpers.DebugRun browseDebug(String appId, org.relaychat.agent.helpers.BrowseDebug.Request request,
                                                                                 org.relaychat.agent.agentcalls.AgentCalls.Cancel cancel) {
            return null;
        }

        /** This host runs the relevance engine: the ack lists relevance_explain, relevance_snapshot, widget_snapshot_face. */
        default boolean supportsRelevance() {
            return false;
        }

        /** {@code relevance_explain} (SPEC.md §8): the flat answer ({@code ok}, or {@code ok: false, error, detail}); null: unsupported. */
        default com.google.gson.JsonObject relevanceExplain(com.google.gson.JsonObject args) {
            return null;
        }

        /** {@code relevance_snapshot} (SPEC.md §8): the picture and the flat report; null: unsupported. */
        default Snapshot relevanceSnapshot(com.google.gson.JsonObject args, long timeoutMs) {
            return null;
        }
    }

    /** An offscreen snapshot: the PNG (null when nothing rendered) and the report (with error/detail on a refusal). */
    public static final class Snapshot {
        public final byte[] png;
        public final int width;
        public final int height;
        public final com.google.gson.JsonObject report;

        public Snapshot(byte[] png, int width, int height, com.google.gson.JsonObject report) {
            this.png = png;
            this.width = width;
            this.height = height;
            this.report = report != null ? report : new com.google.gson.JsonObject();
        }

        public static Snapshot refused(String error, String detail) {
            com.google.gson.JsonObject r = new com.google.gson.JsonObject();
            r.addProperty("error", error);
            r.addProperty("detail", detail);
            return new Snapshot(null, 0, 0, r);
        }
    }

    /**
     * Agent control (docs/relay-agent-control.md): {@code ui_settings_list / _get / _set}, {@code ui_navigate},
     * {@code ui_screen} act on the app itself, not on a page. Blocking; never on the main thread. A host that sets one
     * lists the device feature {@code app_control} in its acks.
     */
    public interface Control {
        AgentResult run(AgentCommand command);
    }

    /**
     * Phone control (docs/relay/AGENT-PHONE.md): the {@code phone_*} verbs act on the other apps of the person's phone
     * through the accessibility service. Blocking; never on the main thread. A host that sets one lists the device
     * feature {@code phone} in its acks.
     */
    public interface Phone {
        /** The device the phone verbs command (the accessibility service, or the tests' fake). */
        org.relaychat.agent.phone.PhoneDevice device();

        /**
         * The accessibility service is off: asks the person (Relay's alert with Open Settings / Cancel), opens the
         * system's accessibility settings and waits up to {@code timeoutMs} while they turn Relay on; true when the
         * service is on now.
         */
        boolean requestAccessibility(String botName, AgentLanguage language, long timeoutMs);
    }

    /** The app's state, for what may be claimed now. */
    public interface AppState {
        /** The app is in front (Relay: !ApplicationLoader.mainInterfacePaused). */
        boolean isForeground();

        /** This account is the one shown (only it drives the browser, docs/relay/AGENT-BROWSER.md §7.12). */
        boolean isSelectedAccount();
    }
}
