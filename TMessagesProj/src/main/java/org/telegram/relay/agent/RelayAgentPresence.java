package org.telegram.relay.agent;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.webkit.WebView;
import android.widget.FrameLayout;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.ui.AgentPill;
import org.relaychat.agent.android.ui.HoldMenu;
import org.relaychat.agent.android.ui.PresenceLayer;
import org.relaychat.agent.android.ui.PromptCard;
import org.relaychat.agent.android.ui.RequestCard;
import org.relaychat.agent.session.AgentHost;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;

/**
 * The agent's presence in Relay (docs/relay/AGENT-OFFSCREEN.md §5): the {@link PresenceLayer} as the last child of
 * {@code LaunchActivity.frameLayout} (over every fragment, the person's browser sheet and the tab strip), the pill of
 * the selected account's session while its agent page is staged (hidden while watched: the bar is there), the
 * attention glow, the question cards (one at a time, queued; swiped away into the pill's badge), and the request card
 * on a watched, handed-over page. The layer's {@code keepScreenOn} is the keep-awake's screen hold (review B4). Main
 * thread only.
 */
final class RelayAgentPresence {
    private static final String TAG = "RelayAgent";
    static final long DONE_MS = 2_500;
    static final long THUMB_MS = 2_000;

    private static PresenceLayer layer;
    private static Activity layerActivity;

    private static final class AccountState {
        AgentHost.Presence presence;
        AgentHost.PresenceActions actions;
        AgentHost.BrowserPage requestPage;
        AgentHost.RequestCard request;
        AgentHost.RequestActions requestActions;
    }

    private static final AccountState[] ACCOUNTS = new AccountState[UserConfig.MAX_ACCOUNT_COUNT];
    /** A card waiting or shown: its view, and what a dismiss (the deadline, a cancel) answers. */
    static final class Card {
        final int account;
        final PromptCard view;
        final String kind;
        final String bot;
        final String host;
        boolean answered;

        Card(int account, PromptCard view, String kind, String bot, String host) {
            this.account = account;
            this.view = view;
            this.kind = kind;
            this.bot = bot;
            this.host = host;
        }
    }

    private static final ArrayList<Card> QUEUE = new ArrayList<Card>();
    private static final ArrayList<Card> PUT_AWAY = new ArrayList<Card>();
    private static Card shownCard;
    private static RequestCard requestView;
    private static ArticleViewer requestViewer;
    private static String doneText;
    private static long doneUntil;
    private static int pillTaps;
    private static long lastThumbAt;
    private static boolean thumbScheduled;
    private static boolean headsUpPosted;

    private RelayAgentPresence() {
    }

    private static AccountState state(int account) {
        if (account < 0 || account >= ACCOUNTS.length) return null;
        if (ACCOUNTS[account] == null) ACCOUNTS[account] = new AccountState();
        return ACCOUNTS[account];
    }

    // MARK: The layer

    /** The layer in LaunchActivity's window (created and put last when needed); null without an activity. */
    static PresenceLayer layer(boolean create) {
        LaunchActivity activity = LaunchActivity.instance;
        if (activity == null || activity.isFinishing() || activity.frameLayout == null) return null;
        if (layer != null && layerActivity == activity && layer.getParent() == activity.frameLayout) {
            if (activity.frameLayout.getChildAt(activity.frameLayout.getChildCount() - 1) != layer) layer.bringToFront();
            return layer;
        }
        if (!create) return null;
        if (layer != null) {
            layer.release();
            AndroidUtilities.removeFromParent(layer);
        }
        layer = new PresenceLayer(activity, RelayAgentUi.theme());
        layerActivity = activity;
        activity.frameLayout.addView(layer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        layer.setBottomTaken(AndroidUtilities.dp(64));
        SharedPreferences prefs = ApplicationLoader.applicationContext.getSharedPreferences("relay_global", Context.MODE_PRIVATE);
        String pos = prefs.getString("agent_pill_pos", null);
        if (pos != null && pos.contains(",")) {
            try {
                layer.setPillPlace(pos.startsWith("L"), Float.parseFloat(pos.substring(pos.indexOf(',') + 1)));
            } catch (NumberFormatException ignore) {
            }
        }
        final AgentPill pill = layer.pill();
        pill.setListener(new AgentPill.Listener() {
            @Override
            public void onTap() {
                pillTapped();
            }

            @Override
            public void onHold(View anchor) {
                pillHeld(anchor);
            }

            @Override
            public void onMoved(boolean leading, float share) {
                PresenceLayer l = layer;
                if (l != null) l.setPillPlace(leading, share);
                ApplicationLoader.applicationContext.getSharedPreferences("relay_global", Context.MODE_PRIVATE).edit()
                        .putString("agent_pill_pos", (leading ? "L" : "R") + "," + share).apply();
            }
        });
        // The keep-awake's screen hold lives on this view (review B4): re-applied on a new layer.
        RelayAgentAwake.reapplyScreen();
        Log.i(TAG, "presence layer installed (child " + activity.frameLayout.indexOfChild(layer) + " of " + activity.frameLayout.getChildCount() + ")");
        return layer;
    }

    /** LaunchActivity.onResume: the layer is there and last; the pill as the selected account's state says. */
    static void onResume() {
        layer(true);
        if (headsUpPosted) {
            headsUpPosted = false;
            RelayAgentNotifications.cancelHeadsUp();
        }
        RelayAgentNotifications.cancelEvalWaiting();
        RelayAgentNotifications.cancelConsentWaiting();
        refresh();
    }

    /** LaunchActivity.onPause: a code card still waiting gets its notification (§5.6). */
    static void onPause() {
        Card c = shownCard;
        if (c == null) for (Card q : QUEUE) if ("code".equals(q.kind)) c = q;
        if (c != null && "code".equals(c.kind)) RelayAgentNotifications.evalWaiting(c.account, c.bot, c.host);
        // iOS review #6: a permission card waits while the person leaves Relay (before any page, no pill and no service
        // notification exist): a notification asks, its tap brings Relay back with the card, so the command does not
        // run into its deadline unseen.
        Card p = waitingPermission();
        if (p != null) RelayAgentNotifications.consentWaiting(p.account, p.bot, p.host);
    }

    /** A permission card not answered yet (shown, queued or put away), or null. */
    private static Card waitingPermission() {
        if (shownCard != null && "permission".equals(shownCard.kind) && !shownCard.answered) return shownCard;
        for (Card q : QUEUE) if ("permission".equals(q.kind) && !q.answered) return q;
        for (Card q : PUT_AWAY) if ("permission".equals(q.kind) && !q.answered) return q;
        return null;
    }

    // MARK: The pill

    static void setPresence(final int account, final AgentHost.Presence p, final AgentHost.PresenceActions actions) {
        AccountState s = state(account);
        if (s == null) return;
        boolean wasAttention = s.presence != null && s.presence.attention();
        if (p != null && "done".equals(p.state)) {
            s.presence = null;
            if (account == UserConfig.selectedAccount) {
                doneText = p.text();
                doneUntil = android.os.SystemClock.uptimeMillis() + DONE_MS;
                RelayMain.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refresh();
                    }
                }, DONE_MS + 50);
            }
        } else {
            s.presence = p;
            s.actions = actions;
        }
        if (account == UserConfig.selectedAccount && p != null && p.attention() && !wasAttention) {
            // §5.1 / D6: the pill and the glow are not over dialog windows: a heads-up too when one is on top.
            if (RelayBrowserHost.dialogOnTop() && !ApplicationLoader.mainInterfacePaused) {
                RelayAgentNotifications.headsUpNeedsYou(account, p.botName, p.attention);
                headsUpPosted = true;
            }
        }
        if (p == null || !p.attention()) {
            if (headsUpPosted) {
                headsUpPosted = false;
                RelayAgentNotifications.cancelHeadsUp();
            }
        }
        lastThumbAt = 0;
        refresh();
    }

    /** Whether the page of {@code p} is on the stage now (the pill shows only then). */
    private static boolean staged(AgentHost.Presence p) {
        if (p == null || !(p.page instanceof RelayBrowserHost.Page)) return false;
        ArticleViewer v = ((RelayBrowserHost.Page) p.page).viewer;
        RelayAgentStage.Entry e = RelayAgentStage.entryOf(v);
        if (e == null) return false;
        // A popup over it: the stack's top decides.
        RelayAgentStage.Entry top = RelayAgentStage.top(e.account);
        return (top != null ? top : e).placement == RelayAgentStage.Placement.STAGED;
    }

    /** Shows what the selected account's state says now. */
    static void refresh() {
        PresenceLayer l = layer(true);
        if (l == null) return;
        AccountState s = state(UserConfig.selectedAccount);
        AgentHost.Presence p = s != null ? s.presence : null;
        AgentPill pill = l.pill();
        boolean done = p == null && doneText != null && android.os.SystemClock.uptimeMillis() < doneUntil;
        boolean visible = (p != null && staged(p)) || done;
        if (visible) {
            if (done) {
                pill.update("done", doneText, "", false, doneText);
            } else {
                String title = p.botName + (p.host.isEmpty() ? "" : " · " + p.host);
                String line = p.attention() ? "Needs you: " + p.attention
                        : p.personHasPage ? "You have the page" : "working".equals(p.state) ? (p.activity.isEmpty() ? "Working…" : p.activity) : "Idle";
                pill.update(p.state, title, line, p.awake, p.botName + " is browsing " + (p.host.isEmpty() ? "a page" : p.host) + ". Double-tap to watch.");
                scheduleThumb(p);
            }
            pill.setBadge(PUT_AWAY.size());
            pill.setVisibility(View.VISIBLE);
        } else {
            if (pill.getVisibility() == View.VISIBLE && "attention".equals(pill.state())) pill.update("idle", "", "", false, "");
            pill.setVisibility(View.GONE);
            HoldMenu m = HoldMenu.current();
            if (m != null && m.title().startsWith("Watch")) m.dismiss();
            if (!done) doneText = null;
            // Independent review (minor): a card put away behind the pill's badge would be unreachable while the pill is
            // hidden (the page watched from the menu or the notification): it comes back on screen, newest first.
            if (!PUT_AWAY.isEmpty()) {
                for (Card c : PUT_AWAY) QUEUE.add(0, c);
                PUT_AWAY.clear();
                if (shownCard == null) showNextCard();
            }
        }
        l.glow().setGlowing(visible && p != null && p.attention());
        // A card follows the topmost window (watched in a dialog, or the activity again after unwatch).
        if (shownCard != null) placeCard(shownCard);
        refreshRequest();
    }

    private static void scheduleThumb(final AgentHost.Presence p) {
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastThumbAt >= THUMB_MS || lastThumbAt == 0) {
            lastThumbAt = now;
            drawThumb(p);
        }
        if ("working".equals(p.state) && !thumbScheduled) {
            thumbScheduled = true;
            RelayMain.postDelayed(new Runnable() {
                @Override
                public void run() {
                    thumbScheduled = false;
                    AccountState s = state(UserConfig.selectedAccount);
                    if (s != null && s.presence != null && "working".equals(s.presence.state)) {
                        lastThumbAt = 0;
                        refresh();
                    }
                }
            }, THUMB_MS);
        }
    }

    /** The 30×40 thumbnail: draw() of the agent's WebView at 90 px wide (O0: ~0.5 ms on the main thread). */
    private static void drawThumb(AgentHost.Presence p) {
        PresenceLayer l = layer;
        if (l == null || !(p.page instanceof RelayBrowserHost.Page)) return;
        WebView w = RelayBrowserHost.webView(((RelayBrowserHost.Page) p.page).viewer);
        if (w == null || w.getWidth() <= 0 || w.getHeight() <= 0) return;
        try {
            float scale = 90f / w.getWidth();
            int th = Math.max(1, Math.round(w.getHeight() * scale));
            Bitmap b = Bitmap.createBitmap(90, th, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(b);
            canvas.scale(scale, scale);
            canvas.translate(-w.getScrollX(), -w.getScrollY());
            w.draw(canvas);
            l.pill().setThumbnail(b);
        } catch (Throwable t) {
            Log.w(TAG, "thumbnail", t);
        }
    }

    private static void pillTapped() {
        pillTaps++;
        if (!PUT_AWAY.isEmpty()) {
            // A card put away comes back first (iOS: the badge's tap).
            Card c = PUT_AWAY.remove(PUT_AWAY.size() - 1);
            QUEUE.add(0, c);
            showNextCard();
            refresh();
            return;
        }
        AccountState s = state(UserConfig.selectedAccount);
        final AgentHost.PresenceActions a = s != null ? s.actions : null;
        if (a == null) return;
        off("watch", new Runnable() {
            @Override
            public void run() {
                a.watch();
            }
        });
    }

    private static void pillHeld(View anchor) {
        AccountState s = state(UserConfig.selectedAccount);
        if (s == null || s.presence == null) return;
        final AgentHost.PresenceActions a = s.actions;
        AgentHost.Presence p = s.presence;
        java.util.List<String> titles = new ArrayList<String>();
        java.util.List<Boolean> red = new ArrayList<Boolean>();
        java.util.List<Runnable> picks = new ArrayList<Runnable>();
        titles.add("Watch");
        red.add(false);
        picks.add(new Runnable() {
            @Override
            public void run() {
                off("watch", new Runnable() {
                    @Override
                    public void run() {
                        a.watch();
                    }
                });
            }
        });
        titles.add("Take over");
        red.add(false);
        picks.add(new Runnable() {
            @Override
            public void run() {
                off("takeover", new Runnable() {
                    @Override
                    public void run() {
                        a.takeOver();
                    }
                });
            }
        });
        titles.add("Stop " + p.botName);
        red.add(true);
        picks.add(new Runnable() {
            @Override
            public void run() {
                off("stop", new Runnable() {
                    @Override
                    public void run() {
                        a.stop(false);
                    }
                });
            }
        });
        if (p.forgettable) {
            titles.add("Stop and Forget Permission");
            red.add(true);
            picks.add(new Runnable() {
                @Override
                public void run() {
                    off("forget", new Runnable() {
                        @Override
                        public void run() {
                            a.stop(true);
                        }
                    });
                }
            });
        }
        boolean[] r = new boolean[red.size()];
        for (int i = 0; i < r.length; i++) r[i] = red.get(i);
        HoldMenu.showMenu(anchor, RelayAgentUi.theme(), titles.toArray(new String[0]), r, picks.toArray(new Runnable[0]));
    }

    /** The session's actions block on its thread: never on the main thread. */
    static void off(String what, Runnable r) {
        Thread t = new Thread(r, "agent-presence-" + what);
        t.setDaemon(true);
        t.start();
    }

    // MARK: Cards (§5.5)

    static void enqueue(Card c) {
        QUEUE.add(c);
        if (shownCard == null) showNextCard();
        if (ApplicationLoader.mainInterfacePaused && "code".equals(c.kind)) RelayAgentNotifications.evalWaiting(c.account, c.bot, c.host);
        if (ApplicationLoader.mainInterfacePaused && "permission".equals(c.kind)) RelayAgentNotifications.consentWaiting(c.account, c.bot, c.host);
    }

    private static void showNextCard() {
        PresenceLayer l = layer(true);
        if (l == null || QUEUE.isEmpty()) return;
        if (shownCard != null) removeCardView(shownCard);
        shownCard = QUEUE.remove(0);
        AndroidUtilities.removeFromParent(shownCard.view);
        placeCard(shownCard);
    }

    /**
     * The window a card must be in: the activity's (the presence layer), or, while the selected account's agent page is
     * watched in its own dialog window (tablets, or a window was on top when it was watched, §8.5), that dialog's
     * window view, which is above the activity's (measured O2: a code card under it could not be answered).
     */
    private static android.view.ViewGroup dialogCardHost() {
        RelayAgentStage.Entry top = RelayAgentStage.top(UserConfig.selectedAccount);
        if (top == null || top.placement != RelayAgentStage.Placement.WATCHED || top.viewer.sheet == null || top.viewer.sheet.dialog == null) return null;
        return top.viewer.sheet.windowView;
    }

    private static void placeCard(Card c) {
        android.view.ViewGroup host = dialogCardHost();
        if (host == null) {
            PresenceLayer l = layer(true);
            if (l != null && l.card() != c.view) {
                AndroidUtilities.removeFromParent(c.view);
                l.showCard(c.view);
            }
            return;
        }
        if (c.view.getParent() == host) return;
        AndroidUtilities.removeFromParent(c.view);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        lp.leftMargin = lp.rightMargin = AndroidUtilities.dp(6);
        lp.topMargin = AndroidUtilities.statusBarHeight + AndroidUtilities.dp(6);
        host.addView(c.view, lp);
        c.view.bringToFront();
        c.view.appeared();
    }

    private static void removeCardView(Card c) {
        PresenceLayer l = layer;
        if (l != null) l.removeCard(c.view);
        AndroidUtilities.removeFromParent(c.view);
    }

    /** The card was answered (a button, the deadline, a cancel): it goes; the next one shows. */
    static void finish(Card c) {
        c.answered = true;
        QUEUE.remove(c);
        PUT_AWAY.remove(c);
        PresenceLayer l = layer;
        if (shownCard == c) {
            removeCardView(c);
            shownCard = null;
            showNextCard();
        }
        if ("code".equals(c.kind)) RelayAgentNotifications.cancelEvalWaiting();
        if ("permission".equals(c.kind) && waitingPermission() == null) RelayAgentNotifications.cancelConsentWaiting();
        HoldMenu m = HoldMenu.current();
        if (m != null && m.title().startsWith("Always Allow")) m.dismiss();
        refresh();
    }

    /** A swipe up: the card waits behind the pill's badge (only while the pill is there to bring it back). */
    static void putAway(Card c) {
        PresenceLayer l = layer;
        if (l == null || shownCard != c || l.pill().getVisibility() != View.VISIBLE) return;
        removeCardView(c);
        shownCard = null;
        PUT_AWAY.add(c);
        showNextCard();
        refresh();
    }

    /** Takes a card off screen without answering it (Review… opens the code sheet). */
    static void hide(Card c) {
        PresenceLayer l = layer;
        if (l != null && shownCard == c) {
            removeCardView(c);
            shownCard = null;
            showNextCard();
        }
        QUEUE.remove(c);
        PUT_AWAY.remove(c);
        refresh();
    }

    // MARK: The request card (§5.5)

    static void setRequest(int account, AgentHost.BrowserPage page, AgentHost.RequestCard card, AgentHost.RequestActions actions) {
        AccountState s = state(account);
        if (s == null) return;
        s.request = card;
        s.requestPage = card != null ? page : null;
        s.requestActions = actions;
        refreshRequest();
    }

    /** The request card is on the watched page of its account, else nowhere. */
    static void refreshRequest() {
        AccountState s = state(UserConfig.selectedAccount);
        ArticleViewer viewer = null;
        if (s != null && s.request != null && s.requestPage instanceof RelayBrowserHost.Page) {
            ArticleViewer v = ((RelayBrowserHost.Page) s.requestPage).viewer;
            RelayAgentStage.Entry e = RelayAgentStage.entryOf(v);
            RelayAgentStage.Entry top = e != null ? RelayAgentStage.top(e.account) : null;
            if (top != null && top.placement == RelayAgentStage.Placement.WATCHED) viewer = top.viewer;
        }
        if (viewer == null || viewer.sheet == null) {
            if (requestView != null) AndroidUtilities.removeFromParent(requestView);
            requestView = null;
            requestViewer = null;
            return;
        }
        final AgentHost.RequestCard card = s.request;
        final AgentHost.RequestActions actions = s.requestActions;
        String key = card.text();
        if (requestView != null && requestViewer == viewer && requestView.getTag() != null && requestView.getTag().equals(key)) {
            requestView.bringToFront();
            return;
        }
        if (requestView != null) AndroidUtilities.removeFromParent(requestView);
        requestView = new RequestCard(viewer.sheet.windowView.getContext(), RelayAgentUi.theme(), card.botName, card.host, card.message, card.declinable,
                new RequestCard.Listener() {
                    @Override
                    public void onDone() {
                        off("request-done", new Runnable() {
                            @Override
                            public void run() {
                                actions.done();
                            }
                        });
                    }

                    @Override
                    public void onCantDo() {
                        off("request-cant", new Runnable() {
                            @Override
                            public void run() {
                                actions.cantDo();
                            }
                        });
                    }

                    @Override
                    public void onStop() {
                        off("request-stop", new Runnable() {
                            @Override
                            public void run() {
                                actions.stop();
                            }
                        });
                    }
                });
        requestView.setTag(key);
        requestViewer = viewer;
        // O4 (the lead's decision): docked at the bottom of the watched page unless a ringed element is in the bottom
        // half; then at the top, away from it. No ring (no index, or not in the observation) → the bottom, so the card
        // never covers the page's top content (it covered "Continue as Test User" when it sat at the top).
        boolean bottom = !Boolean.FALSE.equals(card.ringTop);
        requestView.setDockedBottom(bottom);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                bottom ? Gravity.BOTTOM : Gravity.TOP);
        lp.leftMargin = lp.rightMargin = AndroidUtilities.dp(10);
        if (bottom) {
            // Above the bar (64 dp over the navigation bar, about 76 dp tall) until the first frame places it exactly.
            lp.bottomMargin = AndroidUtilities.dp(64 + 84) + AndroidUtilities.navigationBarHeight;
        } else {
            // Under the browser's action bar.
            lp.topMargin = AndroidUtilities.statusBarHeight + AndroidUtilities.dp(64);
        }
        viewer.sheet.windowView.addView(requestView, lp);
        if (bottom) dockAtBottom(viewer.sheet.windowView, requestView);
        requestView.bringToFront();
    }

    /**
     * Keeps a bottom-docked request card right above the agent bar on the same page (8 dp gap), else above the
     * navigation bar and the keyboard; checked before every frame, the layout changes only when the place does. While
     * it is docked there the bar's placement ends the page's WebView above the card ({@link #dockedCardTop}), so the
     * card covers none of the page.
     */
    private static void dockAtBottom(final ViewGroup parent, final RequestCard card) {
        card.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
            @Override
            public boolean onPreDraw() {
                if (card.getParent() != parent || requestView != card) {
                    card.getViewTreeObserver().removeOnPreDrawListener(this);
                    return true;
                }
                int[] loc = new int[2];
                parent.getLocationInWindow(loc);
                int parentBottom = loc[1] + parent.getHeight();
                int limit;
                View bar = RelayAgentUi.currentBar();
                if (bar != null && bar.getParent() == parent && bar.isShown() && bar.getHeight() > 0) {
                    int[] bl = new int[2];
                    bar.getLocationInWindow(bl);
                    limit = bl[1] - AndroidUtilities.dp(8);
                } else {
                    WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(parent);
                    int ime = insets != null && insets.isVisible(WindowInsetsCompat.Type.ime()) ? insets.getInsets(WindowInsetsCompat.Type.ime()).bottom : 0;
                    int nav = insets != null ? insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom : AndroidUtilities.navigationBarHeight;
                    limit = parent.getRootView().getHeight() - Math.max(nav, ime) - AndroidUtilities.dp(8);
                }
                int margin = Math.max(0, parentBottom - limit);
                ViewGroup.LayoutParams lp = card.getLayoutParams();
                if (lp instanceof FrameLayout.LayoutParams && ((FrameLayout.LayoutParams) lp).bottomMargin != margin) {
                    ((FrameLayout.LayoutParams) lp).bottomMargin = margin;
                    card.setLayoutParams(lp);
                    return false;
                }
                return true;
            }
        });
    }

    /**
     * The window y of the top of a request card docked at the bottom of {@code parent} (the page's window view), or -1:
     * the agent bar's placement ends the page above it.
     */
    static int dockedCardTop(ViewGroup parent) {
        RequestCard c = requestView;
        if (c == null || c.getParent() != parent || !c.dockedBottom() || !c.isShown() || c.getHeight() <= 0) return -1;
        int[] loc = new int[2];
        c.getLocationInWindow(loc);
        return loc[1];
    }

    // MARK: Debug

    static JsonObject debugState() {
        JsonObject o = new JsonObject();
        PresenceLayer l = layer(false);
        o.addProperty("layer", l != null);
        if (l == null) return o;
        ViewGroup parent = (ViewGroup) l.getParent();
        o.addProperty("layerIsLastChild", parent != null && parent.getChildAt(parent.getChildCount() - 1) == l);
        o.addProperty("layerKeepScreenOn", l.getKeepScreenOn());
        o.addProperty("layerShown", l.isShown());
        o.addProperty("insets", l.debugInsets());
        AgentPill pill = l.pill();
        o.addProperty("pillVisible", pill.getVisibility() == View.VISIBLE && pill.isShown());
        o.addProperty("pill", pill.getVisibility() == View.VISIBLE ? pill.debugText() : "");
        o.addProperty("pillState", pill.getVisibility() == View.VISIBLE ? pill.state() : "");
        o.addProperty("pillPulsing", pill.pulsing());
        o.addProperty("pillHaptics", pill.hapticCount());
        o.addProperty("pillBadge", pill.badge());
        o.addProperty("pillTaps", pillTaps);
        o.addProperty("pillDescription", String.valueOf(pill.getContentDescription()));
        o.addProperty("pillPlace", (l.pillLeading() ? "leading" : "trailing") + " " + l.pillShare());
        Rect pr = pill.getVisibility() == View.VISIBLE ? pill.screenRect() : null;
        if (pr != null) o.add("pillRect", RelayAgentUi.rect(pr));
        o.addProperty("glow", l.glow().isGlowing());
        PromptCard card = shownCard != null ? shownCard.view : l.card();
        if (card != null) {
            JsonObject c = new JsonObject();
            c.addProperty("kind", card.kind());
            c.addProperty("text", card.debugText());
            c.addProperty("more", card.moreText());
            c.addProperty("armed", card.armed());
            c.addProperty("earlyTaps", card.earlyTaps());
            JsonObject rects = new JsonObject();
            for (String id : card.buttonIds()) {
                Rect r = card.buttonRect(id);
                if (r != null) rects.add(id, RelayAgentUi.rect(r));
            }
            c.add("rects", rects);
            Rect cr = HoldMenu.screenRect(card);
            if (cr != null) c.add("rect", RelayAgentUi.rect(cr));
            c.addProperty("window", dialogCardHost() != null && card.getParent() == dialogCardHost() ? "dialog" : "activity");
            o.add("card", c);
        }
        o.addProperty("cardsQueued", QUEUE.size());
        o.addProperty("cardsPutAway", PUT_AWAY.size());
        JsonArray kinds = new JsonArray();
        for (Card c : PUT_AWAY) kinds.add(c.kind);
        o.add("putAwayKinds", kinds);
        RequestCard rq = requestView;
        if (rq != null && rq.getParent() != null) {
            JsonObject r = new JsonObject();
            r.addProperty("text", rq.debugText());
            r.addProperty("docked", rq.dockedBottom() ? "bottom" : "top");
            r.addProperty("collapsed", rq.collapsed());
            JsonObject rects = new JsonObject();
            for (String id : new String[]{"done", "cant", "stop", "chevron", "card"}) {
                Rect rr = rq.rectOf(id);
                if (rr != null) rects.add(id, RelayAgentUi.rect(rr));
            }
            r.add("rects", rects);
            o.add("requestCard", r);
        }
        HoldMenu m = HoldMenu.current();
        if (m != null) {
            JsonObject menu = new JsonObject();
            JsonArray items = new JsonArray();
            for (String t : m.titles()) {
                JsonObject it = new JsonObject();
                it.addProperty("title", t);
                Rect r = m.itemRectOnScreen(t);
                if (r != null) it.add("rect", RelayAgentUi.rect(r));
                items.add(it);
            }
            menu.add("items", items);
            o.add("menu", menu);
        }
        return o;
    }

    /** The debug remote: a put-away card back (as the pill's tap with a badge), or the shown one put away. */
    static boolean debugPutAway() {
        Card c = shownCard;
        if (c == null) return false;
        putAway(c);
        return !PUT_AWAY.isEmpty() && PUT_AWAY.get(PUT_AWAY.size() - 1) == c;
    }

    /** The activity went: every view goes with it (the cards' prompts are answered by their sessions). */
    static void activityDestroyed() {
        if (layer != null) {
            // Its infinite animators (glow, pill) stop: they would keep the destroyed activity (independent review).
            layer.release();
            AndroidUtilities.removeFromParent(layer);
        }
        layer = null;
        layerActivity = null;
        shownCard = null;
        requestView = null;
        requestViewer = null;
    }
}
