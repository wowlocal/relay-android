package org.telegram.relay.agent;

import android.app.Activity;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import org.relaychat.agent.android.ui.AgentBar;
import org.relaychat.agent.android.ui.ConsentCard;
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
 * The session's views in Relay (iOS RelayAgentSheetController + the bar): the permission card in a Telegram
 * {@link BottomSheet} (its own Dialog window, so it sits over a dialog-hosted browser too; shown with its own show(),
 * never BaseFragment.showDialog, §8.5), and the agent bar on the browser sheet's window view. The answer reaches the
 * session only once the sheet's window has gone, so a browser opened right after is not hosted in a dialog because a
 * sheet was still on top (§8.5).
 */
final class RelayAgentUi implements AgentHost.Ui {
    private static WeakReference<AgentBar> currentBar = new WeakReference<AgentBar>(null);
    private AgentBar bar;
    private AgentHost.BarActions barActions;

    static AgentBar currentBar() {
        AgentBar b = currentBar.get();
        return b != null && b.getParent() != null ? b : null;
    }

    static SheetTheme theme() {
        return new SheetTheme(Theme.getColor(Theme.key_dialogBackground), Theme.getColor(Theme.key_divider),
                Theme.getColor(Theme.key_featuredStickers_addButton), Theme.getColor(Theme.key_dialogTextBlack),
                Theme.getColor(Theme.key_dialogTextGray2), Theme.getColor(Theme.key_text_RedBold), 0xF0202124, 0xFFFFFFFF);
    }

    // MARK: Consent

    private final class Prompt implements AgentHost.ConsentPrompt {
        final AgentHost.ConsentListener listener;
        BottomSheet sheet;
        ConsentCard card;
        boolean answered;

        Prompt(AgentHost.ConsentListener listener) {
            this.listener = listener;
        }

        @Override
        public void answer(final AgentHost.ConsentAnswer answer) {
            RelayMain.post(new Runnable() {
                @Override
                public void run() {
                    if (answered) return;
                    answered = true;
                    final View decor = sheet != null && sheet.getWindow() != null ? sheet.getWindow().getDecorView() : null;
                    try {
                        if (sheet != null) sheet.dismiss();
                    } catch (Throwable ignore) {
                    }
                    waitDetached(decor, 0, new Runnable() {
                        @Override
                        public void run() {
                            listener.onAnswer(answer);
                        }
                    });
                }
            });
        }

        @Override
        public String debugText() {
            ConsentCard c = card;
            return c != null ? c.debugText() : "";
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

    @Override
    public AgentHost.ConsentPrompt askConsent(final String botName, final String detail, AgentHost.ConsentListener listener) {
        final Prompt prompt = new Prompt(listener);
        Boolean shown = RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                Activity activity = LaunchActivity.instance;
                if (activity == null || activity.isFinishing() || !AndroidUtilities.isSafeToShow(activity)) {
                    return false;
                }
                // The keyboard goes away first (§4.8): a sheet must never sit under it.
                View focus = activity.getCurrentFocus();
                if (focus != null) AndroidUtilities.hideKeyboard(focus);
                ConsentCard card = new ConsentCard(activity, theme(), botName, detail, new ConsentCard.Listener() {
                    @Override
                    public void onAnswer(int answer) {
                        prompt.answer(answer == ConsentCard.ALLOW ? AgentHost.ConsentAnswer.ALLOW
                                : answer == ConsentCard.ALWAYS ? AgentHost.ConsentAnswer.ALWAYS : AgentHost.ConsentAnswer.DENY);
                    }
                });
                BottomSheet sheet = new BottomSheet(activity, false);
                sheet.setCustomView(card);
                sheet.setCanDismissWithSwipe(false);
                sheet.setOnDismissListener(d -> prompt.answer(AgentHost.ConsentAnswer.DENY));
                prompt.card = card;
                prompt.sheet = sheet;
                sheet.show();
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
                barActions = actions;
                if (!(page instanceof RelayBrowserHost.Page)) return;
                ArticleViewer viewer = ((RelayBrowserHost.Page) page).viewer;
                if (viewer.sheet == null || viewer.sheet.windowView == null) return;
                ViewGroup parent = viewer.sheet.windowView;
                if (bar == null) {
                    bar = new AgentBar(parent.getContext(), theme(), new AgentBar.Listener() {
                        @Override
                        public void onDone() {
                            AgentHost.BarActions a = barActions;
                            if (a != null) a.done();
                        }
                    });
                }
                if (bar.getParent() != parent) {
                    AndroidUtilities.removeFromParent(bar);
                    FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
                    lp.leftMargin = AndroidUtilities.dp(12);
                    lp.rightMargin = AndroidUtilities.dp(12);
                    // Over the browser's bottom edge, above the navigation bar (phase 2: above the IME, §4.8).
                    lp.bottomMargin = AndroidUtilities.dp(64) + AndroidUtilities.navigationBarHeight;
                    parent.addView(bar, lp);
                    currentBar = new WeakReference<AgentBar>(bar);
                }
                String line = state.text();
                if ("hand_over".equals(state.mode) && line.endsWith(" · Done")) {
                    line = line.substring(0, line.length() - " · Done".length());
                }
                bar.update(line, state.mode);
                bar.bringToFront();
            }
        });
    }

    @Override
    public void removeBar() {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                if (bar != null) {
                    AndroidUtilities.removeFromParent(bar);
                }
            }
        });
    }

    /** The bar's text (debug state). */
    String barText() {
        AgentBar b = bar;
        return b != null && b.getParent() != null ? b.debugText() : "";
    }

    /** Every browser went with the activity: drop the view (§8.4). */
    void forgetViews() {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                if (bar != null) AndroidUtilities.removeFromParent(bar);
                bar = null;
            }
        });
    }
}
