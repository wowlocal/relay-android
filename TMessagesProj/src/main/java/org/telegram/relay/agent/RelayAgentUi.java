package org.telegram.relay.agent;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Rect;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.gson.JsonObject;

import org.relaychat.agent.android.ui.AgentBar;
import org.relaychat.agent.android.ui.AgentCover;
import org.relaychat.agent.android.ui.ConsentCard;
import org.relaychat.agent.android.ui.EvalCard;
import org.relaychat.agent.android.ui.HoldMenu;
import org.relaychat.agent.android.ui.SheetTheme;
import org.relaychat.agent.session.AgentHost;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.LaunchActivity;

import java.lang.ref.WeakReference;
import java.util.concurrent.Callable;

/**
 * The session's views in Relay (iOS RelayAgentSheetController + the bar + the cover):
 *
 * <ul>
 *   <li>the permission and code cards in a Telegram {@link BottomSheet} (its own Dialog window, so it sits over a
 *       dialog-hosted browser too; shown with its own show(), never BaseFragment.showDialog, §8.5). The answer reaches
 *       the session only once the sheet's window has gone, so a browser opened right after is not hosted in a dialog
 *       because a sheet was still on top (§8.5);</li>
 *   <li>the keyboard (§4.8, §8.5): a sheet puts it away when it appears (the composer keeps its draft: only the focus's
 *       keyboard goes), and again if it comes back while the sheet is up (at most five times); the BottomSheet lays its
 *       card out above the keyboard's height anyway;</li>
 *   <li>the agent bar on the browser sheet's window view, above {@code max(navigation bar, ime)} so Done and Give back
 *       stay reachable while the person types on the page;</li>
 *   <li>the cover over the page's web content while a command acts, with the hint on the bar.</li>
 * </ul>
 */
final class RelayAgentUi implements AgentHost.Ui {
    private static WeakReference<AgentBar> currentBar = new WeakReference<AgentBar>(null);
    /** The account whose session this is (presence and cards are per account; only the selected one shows). */
    final int account;

    RelayAgentUi(int account) {
        this.account = account;
    }
    private AgentBar bar;
    private AgentHost.BarActions barActions;
    /**
     * Parallel tasks: each task page's bar state and actions. The one bar view sits on the watched agent page (or, with
     * none watched, on the page last shown); watching another task moves it there with that task's state.
     */
    private final java.util.WeakHashMap<ArticleViewer, Object[]> barStates = new java.util.WeakHashMap<ArticleViewer, Object[]>();
    /** The cover per page (two tasks may act at once). */
    private final java.util.WeakHashMap<ViewGroup, AgentCover> covers = new java.util.WeakHashMap<ViewGroup, AgentCover>();
    private AgentCover cover;
    private String coverBot = "";
    private Sheet<?> sheet;
    private int keyboardDismissals;
    private ViewTreeObserver.OnPreDrawListener barPlacement;
    private int barMargin = -1;
    /** The browser the bar is on, and the WebView whose visible area is inset above the bar while a keyboard is up. */
    private WeakReference<ArticleViewer> barViewer = new WeakReference<ArticleViewer>(null);
    private WeakReference<android.webkit.WebView> insetWebView = new WeakReference<android.webkit.WebView>(null);
    private int webInset;

    /** The browser the bar is on now (null when it is on none), for the debug state. Main thread. */
    ArticleViewer barViewer() {
        return currentBar() != null && bar != null && bar.getParent() != null ? barViewer.get() : null;
    }

    static AgentBar currentBar() {
        AgentBar b = currentBar.get();
        return b != null && b.getParent() != null ? b : null;
    }

    static SheetTheme theme() {
        return new SheetTheme(Theme.getColor(Theme.key_dialogBackground), Theme.getColor(Theme.key_divider),
                Theme.getColor(Theme.key_featuredStickers_addButton), Theme.getColor(Theme.key_dialogTextBlack),
                Theme.getColor(Theme.key_dialogTextGray2), Theme.getColor(Theme.key_text_RedBold), 0xF0202124, 0xFFFFFFFF,
                Theme.getColor(Theme.key_windowBackgroundGray), Theme.getColor(Theme.key_dialogTextBlack),
                Theme.getColor(Theme.key_actionBarDefaultSubmenuBackground), Theme.getColor(Theme.key_actionBarDefaultSubmenuItem));
    }

    // MARK: Sheets (permission, code)

    /** One card in a BottomSheet: answered once (a button, the debug remote, a cancel, the deadline, a dismiss). */
    private abstract class Sheet<A> {
        BottomSheet bottomSheet;
        View card;
        boolean answered;

        abstract void report(A answer);

        abstract A dismissAnswer();

        void answerWith(final A answer) {
            RelayMain.post(new Runnable() {
                @Override
                public void run() {
                    if (answered) return;
                    answered = true;
                    if (sheet == Sheet.this) sheet = null;
                    HoldMenu.dismissShown();
                    final View decor = bottomSheet != null && bottomSheet.getWindow() != null ? bottomSheet.getWindow().getDecorView() : null;
                    try {
                        if (bottomSheet != null) bottomSheet.dismiss();
                    } catch (Throwable ignore) {
                    }
                    waitDetached(decor, 0, new Runnable() {
                        @Override
                        public void run() {
                            report(answer);
                        }
                    });
                }
            });
        }

        /** Main thread: shows {@code view} in a BottomSheet over everything, with the keyboard away. */
        boolean show(Activity activity, View view) {
            hideKeyboardEverywhere(activity);
            keyboardDismissals = 0;
            card = view;
            BottomSheet b = new BottomSheet(activity, false);
            b.setCustomView(view);
            b.setCanDismissWithSwipe(false);
            b.setOnDismissListener(d -> answerWith(dismissAnswer()));
            bottomSheet = b;
            sheet = this;
            b.show();
            watchKeyboard(this);
            return true;
        }
    }

    /** Calls {@code then} once the sheet's window is off screen (at most ~1.5 s). */
    static void waitDetached(final View decor, final int tries, final Runnable then) {
        if (decor == null || !decor.isAttachedToWindow() || tries >= 50) {
            // One more frame: the window manager has removed the window when the decor view says so.
            RelayMain.postDelayed(then, 32);
            return;
        }
        RelayMain.postDelayed(new Runnable() {
            @Override
            public void run() {
                waitDetached(decor, tries + 1, then);
            }
        }, 30);
    }

    private static Activity activity() {
        Activity activity = LaunchActivity.instance;
        if (activity == null || activity.isFinishing() || !AndroidUtilities.isSafeToShow(activity)) {
            return null;
        }
        return activity;
    }

    /** The windows a keyboard may belong to: the activity's and a dialog-hosted browser's. */
    private static android.view.Window[] keyboardWindows(Activity activity) {
        java.util.ArrayList<android.view.Window> out = new java.util.ArrayList<android.view.Window>();
        if (activity != null && activity.getWindow() != null) out.add(activity.getWindow());
        for (ArticleViewer v : ArticleViewer.activeSheets) {
            Dialog d = v.sheet != null ? v.sheet.dialog : null;
            if (d != null && d.getWindow() != null && d.isShowing()) out.add(d.getWindow());
        }
        return out.toArray(new android.view.Window[0]);
    }

    /** Puts the keyboard away from every window it may be up for; the text fields keep what was typed. */
    static void hideKeyboardEverywhere(Activity activity) {
        for (android.view.Window window : keyboardWindows(activity)) {
            View focus = window.getCurrentFocus();
            if (focus != null) {
                AndroidUtilities.hideKeyboard(focus);
            }
            try {
                androidx.core.view.WindowCompat.getInsetsController(window, window.getDecorView()).hide(WindowInsetsCompat.Type.ime());
            } catch (Throwable ignore) {
            }
        }
    }

    /** Whether a keyboard is up for one of the windows behind the sheets. */
    static boolean keyboardShown(Activity activity) {
        for (android.view.Window window : keyboardWindows(activity)) {
            WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(window.getDecorView());
            if (insets != null && insets.isVisible(WindowInsetsCompat.Type.ime())) return true;
        }
        return false;
    }

    /** While {@code s} is up: a keyboard that comes back is put away again, five times at most. */
    private void watchKeyboard(final Sheet<?> s) {
        RelayMain.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (s.answered || sheet != s) return;
                Activity activity = LaunchActivity.instance;
                if (keyboardDismissals < 5 && keyboardShown(activity)) {
                    keyboardDismissals++;
                    android.util.Log.i(RelayAgentCoordinator.TAG, "a keyboard came back under a sheet: put away again (" + keyboardDismissals + ")");
                    hideKeyboardEverywhere(activity);
                }
                RelayMain.postDelayed(this, 250);
            }
        }, 250);
    }

    private final class ConsentSheet extends Sheet<AgentHost.ConsentAnswer> implements AgentHost.ConsentPrompt {
        final AgentHost.ConsentListener listener;

        ConsentSheet(AgentHost.ConsentListener listener) {
            this.listener = listener;
        }

        @Override
        void report(AgentHost.ConsentAnswer answer) {
            listener.onAnswer(answer);
        }

        @Override
        AgentHost.ConsentAnswer dismissAnswer() {
            return AgentHost.ConsentAnswer.DENY;
        }

        @Override
        public void answer(AgentHost.ConsentAnswer answer) {
            answerWith(answer);
        }

        @Override
        public String debugText() {
            return card instanceof ConsentCard ? ((ConsentCard) card).debugText() : "";
        }
    }

    @Override
    public AgentHost.ConsentPrompt askConsent(final String botName, final String detail, AgentHost.ConsentListener listener) {
        final ConsentSheet prompt = new ConsentSheet(listener);
        Boolean shown = RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                Activity activity = activity();
                if (activity == null) return false;
                ConsentCard card = new ConsentCard(activity, theme(), botName, detail, new ConsentCard.Listener() {
                    @Override
                    public void onAnswer(int answer) {
                        prompt.answer(answer == ConsentCard.ALLOW ? AgentHost.ConsentAnswer.ALLOW
                                : answer == ConsentCard.ALWAYS ? AgentHost.ConsentAnswer.ALWAYS : AgentHost.ConsentAnswer.DENY);
                    }
                });
                return prompt.show(activity, card);
            }
        }, Boolean.FALSE);
        return shown != null && shown ? prompt : null;
    }

    private final class EvalSheet extends Sheet<AgentHost.EvalAnswer> implements AgentHost.EvalPrompt {
        final AgentHost.EvalListener listener;

        EvalSheet(AgentHost.EvalListener listener) {
            this.listener = listener;
        }

        @Override
        void report(AgentHost.EvalAnswer answer) {
            listener.onAnswer(answer);
        }

        @Override
        AgentHost.EvalAnswer dismissAnswer() {
            return AgentHost.EvalAnswer.DENY;
        }

        @Override
        public void answer(AgentHost.EvalAnswer answer) {
            answerWith(answer);
        }

        @Override
        public String debugText() {
            return card instanceof EvalCard ? ((EvalCard) card).debugText() : "";
        }
    }

    @Override
    public AgentHost.EvalPrompt askEval(final String botName, final String origin, final String purpose, final String code, final String world,
                                        AgentHost.EvalListener listener) {
        final EvalSheet prompt = new EvalSheet(listener);
        Boolean shown = RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                Activity activity = activity();
                if (activity == null) return false;
                EvalCard card = new EvalCard(activity, theme(), botName, origin, purpose, code, world, new EvalCard.Listener() {
                    @Override
                    public void onAnswer(int answer) {
                        prompt.answer(answer == EvalCard.ONCE ? AgentHost.EvalAnswer.ONCE
                                : answer == EvalCard.SITE ? AgentHost.EvalAnswer.SITE : AgentHost.EvalAnswer.DENY);
                    }
                });
                return prompt.show(activity, card);
            }
        }, Boolean.FALSE);
        return shown != null && shown ? prompt : null;
    }

    // MARK: Offscreen presence and cards (docs/relay/AGENT-OFFSCREEN.md §5)

    @Override
    public void presence(final AgentHost.Presence presence, final AgentHost.PresenceActions actions) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                RelayAgentPresence.setPresence(account, presence, actions);
            }
        });
    }

    @Override
    public void requestCard(final AgentHost.BrowserPage page, final AgentHost.RequestCard card, final AgentHost.RequestActions actions) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                RelayAgentPresence.setRequest(account, page, card, actions);
            }
        });
    }

    /** A card's answer: reported once, the card goes (a button, the debug remote, the deadline, a cancel). */
    private abstract class CardPrompt<A> {
        RelayAgentPresence.Card card;
        boolean answered;

        abstract void report(A answer);

        void answerWith(final A answer) {
            RelayMain.post(new Runnable() {
                @Override
                public void run() {
                    if (answered) return;
                    answered = true;
                    if (card != null) RelayAgentPresence.finish(card);
                    report(answer);
                }
            });
        }
    }

    private final class ConsentCardPrompt extends CardPrompt<AgentHost.ConsentAnswer> implements AgentHost.ConsentPrompt {
        final AgentHost.ConsentListener listener;

        ConsentCardPrompt(AgentHost.ConsentListener listener) {
            this.listener = listener;
        }

        @Override
        void report(AgentHost.ConsentAnswer answer) {
            listener.onAnswer(answer);
        }

        @Override
        public void answer(AgentHost.ConsentAnswer answer) {
            answerWith(answer);
        }

        @Override
        public String debugText() {
            return card != null ? card.view.debugText() : "";
        }

        /** The hosts waiting on this card (parallel tasks: commands of several tasks of one bot). */
        final java.util.LinkedHashSet<String> hosts = new java.util.LinkedHashSet<String>();

        @Override
        public void addHost(final String host) {
            RelayMain.post(new Runnable() {
                @Override
                public void run() {
                    if (host == null || host.isEmpty() || !hosts.add(host) || card == null) return;
                    StringBuilder b = new StringBuilder("It wants to open ");
                    int i = 0;
                    for (String h : hosts) {
                        if (i > 0) b.append(i == hosts.size() - 1 ? " and " : ", ");
                        b.append(h);
                        i++;
                    }
                    card.view.setSubtitle(b.toString());
                }
            });
        }
    }

    @Override
    public AgentHost.ConsentPrompt askConsentCard(final String botName, final String host, final String detail, AgentHost.ConsentListener listener) {
        final ConsentCardPrompt prompt = new ConsentCardPrompt(listener);
        Boolean shown = RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                Activity activity = activity();
                if (activity == null) return false;
                // Never over the person's screen as a sheet, never taking the keyboard (§5.5).
                org.relaychat.agent.android.ui.PromptCard view = new org.relaychat.agent.android.ui.PromptCard(activity, theme(), "permission",
                        botName + " wants to use your browser", host != null && !host.isEmpty() ? "It wants to open " + host : "It wants to open pages for you",
                        // Behind More: the sheet's text with its touch-and-hold hint (Always Allow is still a touch and hold).
                        detail + "\n\n" + org.relaychat.agent.android.ui.ConsentCard.HINT, null, new String[]{"deny", "allow"}, new String[]{"Don't Allow", "Allow"});
                final RelayAgentPresence.Card card = new RelayAgentPresence.Card(account, view, "permission", botName, host);
                prompt.card = card;
                if (host != null && !host.isEmpty()) prompt.hosts.add(host);
                view.setListener(new org.relaychat.agent.android.ui.PromptCard.Listener() {
                    @Override
                    public void onButton(String id) {
                        prompt.answer("allow".equals(id) ? AgentHost.ConsentAnswer.ALLOW : AgentHost.ConsentAnswer.DENY);
                    }

                    @Override
                    public void onHold(String id, View anchor) {
                        HoldMenu.show(anchor, theme(), "Always Allow " + botName, false, new Runnable() {
                            @Override
                            public void run() {
                                prompt.answer(AgentHost.ConsentAnswer.ALWAYS);
                            }
                        });
                    }

                    @Override
                    public void onPutAway() {
                        RelayAgentPresence.putAway(card);
                    }
                });
                RelayAgentPresence.enqueue(card);
                return true;
            }
        }, Boolean.FALSE);
        return shown != null && shown ? prompt : null;
    }

    private final class EvalCardPrompt extends CardPrompt<AgentHost.EvalAnswer> implements AgentHost.EvalPrompt {
        final AgentHost.EvalListener listener;
        /** The code sheet the person opened with Review… (answers this same prompt). */
        EvalSheet sheet;

        EvalCardPrompt(AgentHost.EvalListener listener) {
            this.listener = listener;
        }

        @Override
        void report(AgentHost.EvalAnswer answer) {
            listener.onAnswer(answer);
        }

        @Override
        public void answer(AgentHost.EvalAnswer answer) {
            EvalSheet s = sheet;
            if (s != null) {
                s.answer(answer);
            } else {
                answerWith(answer);
            }
        }

        @Override
        public String debugText() {
            EvalSheet s = sheet;
            if (s != null) return s.debugText();
            return card != null ? card.view.debugText() : "";
        }
    }

    @Override
    public AgentHost.EvalPrompt askEvalCard(final String botName, final String origin, final String purpose, final String code, final String world,
                                            AgentHost.EvalListener listener) {
        final EvalCardPrompt prompt = new EvalCardPrompt(listener);
        Boolean shown = RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                final Activity activity = activity();
                if (activity == null) return false;
                int scheme = origin.indexOf("://");
                final String host = scheme >= 0 ? origin.substring(scheme + 3) : origin;
                String[] lines = code != null ? code.split("\n", -1) : new String[0];
                StringBuilder first = new StringBuilder();
                for (int i = 0; i < Math.min(3, lines.length); i++) {
                    if (i > 0) first.append('\n');
                    first.append(lines[i]);
                }
                if (lines.length > 3) first.append(" …");
                String says = purpose != null && !purpose.isEmpty() ? "The bot says: " + org.relaychat.agent.policy.AgentText.clean(purpose) : "";
                org.relaychat.agent.android.ui.PromptCard view = new org.relaychat.agent.android.ui.PromptCard(activity, theme(), "code",
                        botName + " wants to run code on " + host, says, null, first.toString(),
                        new String[]{"deny", "review"}, new String[]{"Don't Allow", "Review…"});
                final RelayAgentPresence.Card card = new RelayAgentPresence.Card(account, view, "code", botName, host);
                prompt.card = card;
                view.setListener(new org.relaychat.agent.android.ui.PromptCard.Listener() {
                    @Override
                    public void onButton(String id) {
                        if (!"review".equals(id)) {
                            prompt.answer(AgentHost.EvalAnswer.DENY);
                            return;
                        }
                        // Review…: the code sheet (it keeps §4.8's keyboard rule: the person asked for it).
                        Activity a = activity();
                        if (a == null) return;
                        RelayAgentPresence.hide(card);
                        final EvalSheet sheetPrompt = new EvalSheet(new AgentHost.EvalListener() {
                            @Override
                            public void onAnswer(AgentHost.EvalAnswer answer) {
                                prompt.sheet = null;
                                prompt.answerWith(answer);
                            }
                        });
                        EvalCard evalCard = new EvalCard(a, theme(), botName, origin, purpose, code, world, new EvalCard.Listener() {
                            @Override
                            public void onAnswer(int answer) {
                                sheetPrompt.answer(answer == EvalCard.ONCE ? AgentHost.EvalAnswer.ONCE
                                        : answer == EvalCard.SITE ? AgentHost.EvalAnswer.SITE : AgentHost.EvalAnswer.DENY);
                            }
                        });
                        prompt.sheet = sheetPrompt;
                        sheetPrompt.show(a, evalCard);
                    }

                    @Override
                    public void onHold(String id, View anchor) {
                    }

                    @Override
                    public void onPutAway() {
                        RelayAgentPresence.putAway(card);
                    }
                });
                RelayAgentPresence.enqueue(card);
                return true;
            }
        }, Boolean.FALSE);
        return shown != null && shown ? prompt : null;
    }

    // MARK: Bar

    @Override
    public void showBar(final AgentHost.BrowserPage page, final AgentHost.BarState state, final AgentHost.BarActions actions) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                if (!(page instanceof RelayBrowserHost.Page)) return;
                ArticleViewer viewer = ((RelayBrowserHost.Page) page).viewer;
                barStates.put(viewer, new Object[]{state, actions});
                // Another task page is watched now: its bar stays; this page's state is shown when it is watched.
                ArticleViewer on = barViewer.get();
                RelayAgentStage.Entry mine = RelayAgentStage.entryOf(viewer);
                RelayAgentStage.Entry current = on != null && on != viewer && bar != null && bar.getParent() != null ? RelayAgentStage.entryOf(on) : null;
                if (current != null && current.placement == RelayAgentStage.Placement.WATCHED
                        && (mine == null || mine.placement != RelayAgentStage.Placement.WATCHED)) {
                    return;
                }
                attachBar(viewer, state, actions);
            }
        });
    }

    /** A task page is watched now (RelayAgentStage.watch): the bar goes onto it with its own state. Main thread. */
    void watched(ArticleViewer viewer) {
        Object[] st = barStates.get(viewer);
        if (st != null) attachBar(viewer, (AgentHost.BarState) st[0], (AgentHost.BarActions) st[1]);
    }

    private void attachBar(ArticleViewer viewer, final AgentHost.BarState state, final AgentHost.BarActions actions) {
        {
            {
                barActions = actions;
                if (viewer.sheet == null || viewer.sheet.windowView == null) return;
                ViewGroup parent = viewer.sheet.windowView;
                if (bar == null) {
                    bar = new AgentBar(parent.getContext(), theme(), new AgentBar.Listener() {
                        @Override
                        public void onDone() {
                            AgentHost.BarActions a = barActions;
                            if (a != null) runOff(a, "done", false);
                        }

                        @Override
                        public void onStop(boolean forget) {
                            AgentHost.BarActions a = barActions;
                            if (a != null) runOff(a, "stop", forget);
                        }

                        @Override
                        public void onTakeOver() {
                            AgentHost.BarActions a = barActions;
                            if (a != null) runOff(a, "takeover", false);
                        }

                        @Override
                        public void onGiveBack() {
                            AgentHost.BarActions a = barActions;
                            if (a != null) runOff(a, "giveback", false);
                        }

                        @Override
                        public void onHide() {
                            // ⌄: the watched agent page goes back offscreen; the agent goes on (§5.4).
                            ArticleViewer v = barViewer.get();
                            RelayAgentStage.Entry e = RelayAgentStage.entryOf(v);
                            if (e != null) {
                                while (e.opener != null && e.opener.placement == RelayAgentStage.Placement.WATCHED) e = e.opener;
                                RelayAgentStage.unwatch(e);
                            }
                        }
                    });
                }
                if (bar.getParent() != parent) {
                    detachBar();
                    FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
                    lp.leftMargin = AndroidUtilities.dp(12);
                    lp.rightMargin = AndroidUtilities.dp(12);
                    barMargin = -1;
                    lp.bottomMargin = AndroidUtilities.dp(64) + AndroidUtilities.navigationBarHeight;
                    parent.addView(bar, lp);
                    barViewer = new WeakReference<ArticleViewer>(viewer);
                    placeAboveKeyboard(parent);
                    currentBar = new WeakReference<AgentBar>(bar);
                }
                bar.update(state.title(), state.codeLine, state.detail(), state.mode, state.forgettable,
                        RelayAgentStage.entryOf(viewer) != null, state.cardCarriesDone);
                bar.bringToFront();
            }
        }
    }

    /** The session's bar actions block on its thread: never on the main thread. */
    private static void runOff(final AgentHost.BarActions a, final String what, final boolean forget) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                switch (what) {
                    case "done": a.done(); break;
                    case "stop": a.stop(forget); break;
                    case "takeover": a.takeOver(); break;
                    default: a.giveBack(); break;
                }
            }
        }, "agent-bar-" + what).start();
    }

    /**
     * Keeps the bar over the browser's bottom edge (64 dp above the navigation bar) and above the keyboard while one
     * is up (8 dp above its top, as iOS's keyboardLayoutGuide constraint), in either hosting: the activity (adjustResize may already have shrunk the window
     * view) or a dialog window. Checked before every frame; the layout changes only when the place does.
     */
    private void placeAboveKeyboard(final ViewGroup parent) {
        final AgentBar b = bar;
        if (barPlacement != null) {
            b.getViewTreeObserver().removeOnPreDrawListener(barPlacement);
        }
        barPlacement = new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                if (b.getParent() != parent) return true;
                WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(parent);
                int ime = insets != null && insets.isVisible(WindowInsetsCompat.Type.ime()) ? insets.getInsets(WindowInsetsCompat.Type.ime()).bottom : 0;
                int nav = insets != null ? insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom : AndroidUtilities.navigationBarHeight;
                int resting = AndroidUtilities.dp(64) + nav;
                int[] loc = new int[2];
                parent.getLocationInWindow(loc);
                int parentBottom = loc[1] + parent.getHeight();
                int windowHeight = parent.getRootView().getHeight();
                // iOS: the bar's bottom is min(the resting place, the keyboard's top - 8), the resting place measured
                // from the window's bottom (the window view may have shrunk with the keyboard already: adjustResize).
                int bottom = parentBottom - resting;
                if (ime > 0) {
                    bottom = Math.min(windowHeight - resting, windowHeight - ime - AndroidUtilities.dp(8));
                }
                int margin = Math.max(0, parentBottom - bottom);
                if (margin != barMargin) {
                    barMargin = margin;
                    ViewGroup.LayoutParams lp = b.getLayoutParams();
                    if (lp instanceof FrameLayout.LayoutParams) {
                        ((FrameLayout.LayoutParams) lp).bottomMargin = margin;
                        b.setLayoutParams(lp);
                        return false;
                    }
                }
                // While the keyboard is up the bar sits on the page right above it: the page's visible area ends above
                // the bar, so the field the person types into is scrolled into view above it, not under it.
                int barTop = parentBottom - margin - b.getHeight();
                int limit = ime > 0 && b.isShown() && b.getHeight() > 0 ? barTop - AndroidUtilities.dp(8) : -1;
                // O4: a request card docked at the bottom sits above the bar; the page ends above the card (keyboard
                // up or not), so the card covers none of it and the field the person types into stays in view.
                int cardTop = RelayAgentPresence.dockedCardTop(parent);
                if (cardTop >= 0) limit = limit < 0 ? cardTop - AndroidUtilities.dp(8) : Math.min(limit, cardTop - AndroidUtilities.dp(8));
                return !insetWebView(limit);
            }
        };
        b.getViewTreeObserver().addOnPreDrawListener(barPlacement);
    }

    /**
     * Ends the browser's WebView at {@code limit} (a y in the window; -1: no limit) with a bottom margin, so Chrome
     * keeps the focused field within what is left; true when the layout changed (the frame is skipped). Main thread.
     */
    private boolean insetWebView(int limit) {
        ArticleViewer viewer = barViewer.get();
        android.webkit.WebView w = viewer != null && viewer.pages != null && viewer.pages[0] != null && viewer.pages[0].isWeb()
                ? viewer.pages[0].getWebView() : null;
        android.webkit.WebView previous = insetWebView.get();
        if (previous != null && previous != w) {
            setWebInset(previous, 0);
            insetWebView = new WeakReference<android.webkit.WebView>(null);
            webInset = 0;
        }
        if (w == null || !(w.getParent() instanceof ViewGroup)) {
            return false;
        }
        int inset = 0;
        if (limit >= 0) {
            ViewGroup container = (ViewGroup) w.getParent();
            int[] loc = new int[2];
            container.getLocationInWindow(loc);
            int containerBottom = loc[1] + container.getHeight() - container.getPaddingBottom();
            inset = Math.max(0, containerBottom - limit);
            if (inset > container.getHeight() / 2) inset = container.getHeight() / 2;
        }
        if (inset == webInset && insetWebView.get() == w) {
            return false;
        }
        boolean grew = inset > webInset;
        webInset = inset;
        insetWebView = new WeakReference<android.webkit.WebView>(w);
        if (!setWebInset(w, inset)) {
            return false;
        }
        if (grew) {
            final android.webkit.WebView view = w;
            AndroidUtilities.runOnUIThread(new Runnable() {
                @Override
                public void run() {
                    // Chrome scrolls a focused field into view when its viewport shrinks for the keyboard; this one
                    // shrank again for the bar, so the field is brought into the smaller viewport here.
                    view.evaluateJavascript("(function(){var e=document.activeElement;if(e&&e!==document.body&&e.scrollIntoView)"
                            + "e.scrollIntoView({block:'nearest',inline:'nearest'});})()", null);
                }
            }, 120);
        }
        return true;
    }

    private static boolean setWebInset(android.webkit.WebView w, int inset) {
        ViewGroup.LayoutParams lp = w.getLayoutParams();
        if (!(lp instanceof ViewGroup.MarginLayoutParams) || ((ViewGroup.MarginLayoutParams) lp).bottomMargin == inset) {
            return false;
        }
        ((ViewGroup.MarginLayoutParams) lp).bottomMargin = inset;
        w.setLayoutParams(lp);
        return true;
    }

    /** The WebView's inset (debug state, px). */
    int webInset() {
        return insetWebView.get() != null ? webInset : 0;
    }

    private void detachBar() {
        if (bar == null) return;
        android.webkit.WebView inset = insetWebView.get();
        if (inset != null) setWebInset(inset, 0);
        insetWebView = new WeakReference<android.webkit.WebView>(null);
        webInset = 0;
        if (barPlacement != null) {
            bar.getViewTreeObserver().removeOnPreDrawListener(barPlacement);
            barPlacement = null;
        }
        HoldMenu current = HoldMenu.current();
        if (current != null && current.title().startsWith("Stop and Forget")) current.dismiss();
        AndroidUtilities.removeFromParent(bar);
    }

    @Override
    public void removeBar() {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                barStates.clear();
                detachBar();
            }
        });
    }

    @Override
    public void removeBar(final AgentHost.BrowserPage page) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                if (!(page instanceof RelayBrowserHost.Page)) {
                    detachBar();
                    return;
                }
                ArticleViewer viewer = ((RelayBrowserHost.Page) page).viewer;
                barStates.remove(viewer);
                if (barViewer.get() == viewer) {
                    detachBar();
                    // The watched page of another task keeps its bar.
                    for (java.util.Map.Entry<ArticleViewer, Object[]> e : barStates.entrySet()) {
                        RelayAgentStage.Entry x = RelayAgentStage.entryOf(e.getKey());
                        if (x != null && x.placement == RelayAgentStage.Placement.WATCHED) {
                            attachBar(e.getKey(), (AgentHost.BarState) e.getValue()[0], (AgentHost.BarActions) e.getValue()[1]);
                            break;
                        }
                    }
                }
            }
        });
    }

    @Override
    public void taskList(final boolean on) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                RelayAgentPresence.showTaskList(account, on);
            }
        });
    }

    // MARK: Cover

    @Override
    public void setCover(final AgentHost.BrowserPage page, final boolean up, final String botName) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                if (!up) {
                    ViewGroup own = coverContainer(page);
                    AgentCover c = own != null ? covers.remove(own) : null;
                    if (c != null) AndroidUtilities.removeFromParent(c);
                    if (c == cover || own == null) {
                        if (own == null && cover != null) AndroidUtilities.removeFromParent(cover);
                        cover = null;
                        for (AgentCover other : covers.values()) if (other.getParent() != null) cover = other;
                    }
                    return;
                }
                ViewGroup container;
                if (page instanceof RelayAppScreen.AgentPage) {
                    // A bot app (B4): no bar, but the cover over its web view while a command runs.
                    container = ((RelayAppScreen.AgentPage) page).screen().webContainer();
                    if (container == null) return;
                } else if (page instanceof RelayAppCard.AgentPage) {
                    // A bot app expanded in place on the Apps tab: the cover over the card's web view.
                    container = ((RelayAppCard.AgentPage) page).card().webContainer();
                    if (container == null) return;
                } else {
                    if (!(page instanceof RelayBrowserHost.Page)) return;
                    ArticleViewer viewer = ((RelayBrowserHost.Page) page).viewer;
                    if (viewer.pages == null || viewer.pages[0] == null || !viewer.pages[0].isWeb()) return;
                    container = viewer.pages[0].webViewContainer;
                }
                AgentCover existing = covers.get(container);
                if (existing != null && existing.getParent() == container) {
                    cover = existing;
                    return;
                }
                coverBot = botName;
                cover = new AgentCover(container.getContext(), botName, new AgentCover.Listener() {
                    @Override
                    public void onTouched() {
                        AgentBar b = currentBar();
                        if (b != null) b.showHint(coverBot + " is working — tap Take over to help");
                    }
                });
                container.addView(cover, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                cover.bringToFront();
                covers.put(container, cover);
            }
        });
    }

    /** The container a page's cover goes into (the web view container, or a bot app's). Main thread. */
    private static ViewGroup coverContainer(AgentHost.BrowserPage page) {
        if (page instanceof RelayAppScreen.AgentPage) return ((RelayAppScreen.AgentPage) page).screen().webContainer();
        if (page instanceof RelayAppCard.AgentPage) return ((RelayAppCard.AgentPage) page).card().webContainer();
        if (!(page instanceof RelayBrowserHost.Page)) return null;
        ArticleViewer viewer = ((RelayBrowserHost.Page) page).viewer;
        if (viewer.pages == null || viewer.pages[0] == null || !viewer.pages[0].isWeb()) return null;
        return viewer.pages[0].webViewContainer;
    }

    // MARK: Debug

    /** Which browser the cover is over: none, top, opener or other (debug state, B8). Main thread. */
    String coverOn(ArticleViewer top, ArticleViewer opener) {
        if (cover == null || cover.getParent() == null) return "none";
        if (top != null && top.pages != null && top.pages[0] != null && cover.getParent() == top.pages[0].webViewContainer) return "top";
        if (opener != null && opener.pages != null && opener.pages[0] != null && cover.getParent() == opener.pages[0].webViewContainer) return "opener";
        return "other";
    }

    /** The bar's text (debug state). */
    String barText() {
        AgentBar b = bar;
        return b != null && b.getParent() != null && b.isAttachedToWindow() ? b.debugText() : "";
    }

    /** What is on screen now, with rects (px on the display) for real taps (debug state). Main thread. */
    void debugViews(JsonObject out) {
        AgentBar b = bar;
        // A bar left on a closed browser's (detached) window view is not on screen: not reported.
        boolean barUp = b != null && b.getParent() != null && b.isAttachedToWindow();
        out.addProperty("barView", barUp ? b.debugText() : "");
        // Offscreen: a bar on a staged page is in the 1 px holder, not on screen: no rects to tap (O4).
        RelayAgentStage.Entry barEntry = barUp ? RelayAgentStage.entryOf(barViewer.get()) : null;
        boolean barStaged = barEntry != null && barEntry.placement == RelayAgentStage.Placement.STAGED;
        out.addProperty("barStaged", barStaged);
        if (barUp && !barStaged) {
            JsonObject rects = new JsonObject();
            for (String name : new String[]{"take-over", "give-back", "done", "stop", "hide", "bar"}) {
                Rect r = b.rectOf(name);
                if (r != null) rects.add(name, rect(r));
            }
            out.add("barRects", rects);
            if (b.getParent() instanceof ViewGroup) {
                ViewGroup parent = (ViewGroup) b.getParent();
                StringBuilder z = new StringBuilder();
                for (int i = 0; i < parent.getChildCount(); i++) {
                    View c = parent.getChildAt(i);
                    z.append(c.getClass().getSimpleName()).append(':').append(c.getZ()).append(c.getVisibility() == View.VISIBLE ? "" : "(hidden)").append(' ');
                }
                out.addProperty("barSiblings", z.toString().trim());
                out.addProperty("barAlpha", b.getAlpha() + "/" + parent.getAlpha());
            }
            out.addProperty("barWindow", b.getRootView() == (LaunchActivity.instance != null ? LaunchActivity.instance.getWindow().getDecorView() : null) ? "activity" : "dialog");
        }
        out.addProperty("coverUp", cover != null && cover.getParent() != null);
        out.addProperty("coverTouches", cover != null ? cover.touches() : 0);
        Sheet<?> s = sheet;
        if (s != null && s.card != null) {
            JsonObject rects = new JsonObject();
            if (s.card instanceof ConsentCard) {
                Rect allow = ((ConsentCard) s.card).allowRect();
                Rect deny = ((ConsentCard) s.card).denyRect();
                if (allow != null) rects.add("allow", rect(allow));
                if (deny != null) rects.add("deny", rect(deny));
            } else if (s.card instanceof EvalCard) {
                for (String name : new String[]{"deny", "once", "site"}) {
                    Rect r = ((EvalCard) s.card).buttonRect(name);
                    if (r != null) rects.add(name, rect(r));
                }
                out.addProperty("evalCodeScrolls", ((EvalCard) s.card).codeScrolls());
                out.addProperty("evalCodeScrollsSideways", ((EvalCard) s.card).codeScrollsSideways());
                out.addProperty("evalCodeLayoutLines", ((EvalCard) s.card).codeLayoutLines());
            }
            out.add("sheetRects", rects);
            Rect card = HoldMenu.screenRect(s.card);
            if (card != null) out.add("sheetCard", rect(card));
        }
        HoldMenu menu = HoldMenu.current();
        if (menu != null) {
            JsonObject m = new JsonObject();
            m.addProperty("title", menu.title());
            Rect r = menu.itemRectOnScreen();
            if (r != null) m.add("rect", rect(r));
            out.add("holdMenu", m);
        }
        Activity activity = LaunchActivity.instance;
        out.addProperty("keyboardShown", keyboardShown(activity));
        out.addProperty("keyboardDismissals", keyboardDismissals);
        out.addProperty("webInset", webInset());
        android.webkit.WebView iw = insetWebView.get();
        if (iw != null) out.add("webViewRect", RelayAgentDebug.rect(iw));
        if (activity != null) {
            WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(activity.getWindow().getDecorView());
            out.addProperty("imeHeight", insets != null ? insets.getInsets(WindowInsetsCompat.Type.ime()).bottom : 0);
        }
    }

    static JsonObject rect(Rect r) {
        JsonObject o = new JsonObject();
        o.addProperty("x", r.left);
        o.addProperty("y", r.top);
        o.addProperty("w", r.width());
        o.addProperty("h", r.height());
        o.addProperty("cx", r.centerX());
        o.addProperty("cy", r.centerY());
        return o;
    }

    /** Opens a touch-and-hold menu as the person's gesture would (debug remote; real tests use a real long press). */
    boolean openHoldMenu(final String which) {
        if ("allow".equals(which)) {
            Sheet<?> s = sheet;
            if (s != null && s.card instanceof ConsentCard) {
                ((ConsentCard) s.card).showAlwaysMenu();
                return true;
            }
            return false;
        }
        AgentBar b = bar;
        if (b != null && b.getParent() != null) {
            b.showStopMenu();
            return true;
        }
        return false;
    }

    /** Every browser went with the activity: drop the views (§8.4). */
    void forgetViews() {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                detachBar();
                bar = null;
                barStates.clear();
                for (AgentCover c : covers.values()) AndroidUtilities.removeFromParent(c);
                covers.clear();
                if (cover != null) AndroidUtilities.removeFromParent(cover);
                cover = null;
            }
        });
    }
}
