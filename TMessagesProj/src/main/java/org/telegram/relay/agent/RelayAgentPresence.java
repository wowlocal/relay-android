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
        /** The account's user the presence belongs to (a logout and another login reuse the account's slot; OTTE-008). */
        long userId;
        AgentHost.Presence presence;
        AgentHost.PresenceActions actions;
        AgentHost.BrowserPage requestPage;
        AgentHost.RequestCard request;
        AgentHost.RequestActions requestActions;
        /** Parallel tasks: the request card of each handed-over task page ({@code page → [card, actions]}). */
        final java.util.LinkedHashMap<AgentHost.BrowserPage, Object[]> requests = new java.util.LinkedHashMap<AgentHost.BrowserPage, Object[]>();
        /** The tasks needing the person now (their heads-up notifications). */
        final java.util.Set<String> attention = new java.util.HashSet<String>();
    }

    /** The task list is open (modal) for the selected account. */
    private static boolean listOpen;
    private static String noticeShown;
    private static long noticeUntil;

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

    /** The account logged out: its agent's presence, cards and done line go with it (OTTE-008). Main thread. */
    static void forget(int account) {
        if (account < 0 || account >= ACCOUNTS.length || ACCOUNTS[account] == null) return;
        AccountState s = ACCOUNTS[account];
        for (String k : s.attention) RelayAgentNotifications.cancelHeadsUp(account, k);
        ACCOUNTS[account] = null;
        // Its question cards go too (they were only hidden by the user check until the next login's first presence).
        for (java.util.Iterator<Card> it = QUEUE.iterator(); it.hasNext(); ) {
            if (it.next().account == account) it.remove();
        }
        for (java.util.Iterator<Card> it = PUT_AWAY.iterator(); it.hasNext(); ) {
            if (it.next().account == account) it.remove();
        }
        if (shownCard != null && shownCard.account == account) hide(shownCard);
        if (account == UserConfig.selectedAccount) doneText = null;
        refresh();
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
        // A permission question that could not be shown while the activity was away comes up now.
        RelayConsentAlert.resumed();
        refresh();
    }

    /** LaunchActivity.onPause: a code card or a permission question still waiting gets its notification (§5.6). */
    static void onPause() {
        Card c = shownCard;
        if (c == null) for (Card q : QUEUE) if ("code".equals(q.kind)) c = q;
        if (c != null && "code".equals(c.kind)) RelayAgentNotifications.evalWaiting(c.account, c.bot, c.host);
        // iOS review #6: a permission question waits while the person leaves Relay (before any page, no pill and no
        // service notification exist): a notification asks, its tap brings Relay back with the alert, so the command
        // does not run into its deadline unseen.
        RelayConsentAlert.paused();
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
        s.userId = UserConfig.getInstance(account).getClientUserId();
        // Attention per task (parallel tasks): a heads-up per task that starts needing the person while a dialog window is
        // on top (the pill and glow are not over it; §5.1 / D6); a task's heads-up goes when its request ends.
        java.util.List<AgentHost.Presence> all = p == null || "done".equals(p.state) ? new ArrayList<AgentHost.Presence>()
                : p.tasks.isEmpty() ? java.util.Collections.singletonList(p) : p.tasks;
        java.util.Set<String> now = new java.util.HashSet<String>();
        for (AgentHost.Presence t : all) {
            if (!t.attention()) continue;
            now.add(t.key);
            if (!s.attention.contains(t.key) && account == UserConfig.selectedAccount && RelayBrowserHost.dialogOnTop() && !ApplicationLoader.mainInterfacePaused) {
                RelayAgentNotifications.headsUpNeedsYou(account, t.who(), t.attention, t.key);
                headsUpPosted = true;
            }
        }
        for (String k : s.attention) if (!now.contains(k)) RelayAgentNotifications.cancelHeadsUp(account, k);
        s.attention.clear();
        s.attention.addAll(now);
        if (now.isEmpty() && headsUpPosted) {
            headsUpPosted = false;
            RelayAgentNotifications.cancelHeadsUp();
        }
        if (p != null && p.notice != null) {
            noticeShown = p.notice;
            noticeUntil = android.os.SystemClock.uptimeMillis() + 4_000;
            RelayMain.postDelayed(new Runnable() {
                @Override
                public void run() {
                    refresh();
                }
            }, 4_050);
        }
        lastThumbAt = 0;
        refresh();
    }

    /** Whether the page of {@code p} is on the stage now (the pill shows only then). */
    private static boolean staged(AgentHost.Presence p) {
        if (p != null && p.cloud) {
            // A task in the cloud (cloud-first: every new agent task) has no page here: its pill shows while no task page
            // of the account is watched; its tap is Watch, its hold the cloud menu (Смотреть, Взять управление, …).
            return RelayAgentStage.watched(UserConfig.selectedAccount) == null;
        }
        if (p == null || !(p.page instanceof RelayBrowserHost.Page)) return false;
        ArticleViewer v = ((RelayBrowserHost.Page) p.page).viewer;
        RelayAgentStage.Entry e = RelayAgentStage.entryOf(v);
        if (e == null) return false;
        // Parallel tasks: no task page of the account is watched (one is watched: the "N more" pill instead).
        if (RelayAgentStage.watched(e.account) != null) return false;
        // A popup over it: the stack's top decides.
        RelayAgentStage.Entry top = RelayAgentStage.top(e.account, e.task);
        return (top != null ? top : e).placement == RelayAgentStage.Placement.STAGED;
    }

    /** The presences of every live task of the account (the front first). */
    private static java.util.List<AgentHost.Presence> tasksOf(AgentHost.Presence p) {
        if (p == null || "done".equals(p.state)) return new ArrayList<AgentHost.Presence>();
        return p.tasks.isEmpty() ? java.util.Collections.singletonList(p) : p.tasks;
    }

    private static boolean anyAttention(java.util.List<AgentHost.Presence> all) {
        for (AgentHost.Presence t : all) if (t.attention()) return true;
        return false;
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
        java.util.List<AgentHost.Presence> all = tasksOf(p);
        boolean anyNeeds = anyAttention(all);
        // While one task is watched and others live: "N more" (accent when one needs the person); its tap opens the list.
        RelayAgentStage.Entry watchedNow = RelayAgentStage.watched(UserConfig.selectedAccount);
        int others = 0;
        boolean othersNeed = false;
        if (watchedNow != null) {
            String watchedTask = watchedNow.task;
            for (AgentHost.Presence t : all) {
                if (!t.key.equals(watchedTask)) {
                    others++;
                    othersNeed |= t.attention();
                }
            }
        }
        l.setMore(watchedNow != null ? others : 0, othersNeed, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openList();
            }
        });
        l.setNotice(noticeShown != null && android.os.SystemClock.uptimeMillis() < noticeUntil ? noticeShown : null);
        if (listOpen) {
            if (all.isEmpty()) closeList();
            else showListRows(all);
        }
        if (visible) {
            if (done) {
                pill.update("done", doneText, "", false, doneText);
            } else {
                String title = p.who() + (p.title.isEmpty() && !p.host.isEmpty() ? " · " + p.host : "");
                // Browser v2 (D1): the task's language (iOS AgentPresenceState.activityLine).
                org.relaychat.agent.browserkit.AgentStrings words = p.strings();
                String line = activityLine(p, words);
                if (p.cloud) {
                    // A task in the cloud: «☁ в облаке», as its row in the task list.
                    title = "☁ " + title;
                    line = p.attention() ? words.needsYou(p.attention) : words.inCloud();
                }
                if (!p.title.isEmpty() && !p.host.isEmpty() && !p.attention()) line = p.host + " · " + line;
                String description;
                if (all.size() >= 2) {
                    StringBuilder d = new StringBuilder(all.size() + " agent tasks: ");
                    for (int i = 0; i < all.size(); i++) {
                        AgentHost.Presence t = all.get(i);
                        if (i > 0) d.append("; ");
                        org.relaychat.agent.browserkit.AgentStrings ts = t.strings();
                        d.append(t.botName).append(t.title.isEmpty() ? (t.host.isEmpty() ? "" : ", " + t.host) : ", " + t.title)
                                .append(", ").append(t.attention() ? ts.stateNeedsYou() : "working".equals(t.state) ? ts.stateWorking() : ts.stateIdle());
                    }
                    d.append(". Double-tap to show them.");
                    description = d.toString();
                } else {
                    description = words.language == org.relaychat.agent.browserkit.AgentLanguage.RU
                            ? words.coverLabel(p.who()) + (p.host.isEmpty() ? "" : " · " + p.host) + ". " + words.doubleTapToWatch()
                            : p.who() + " is browsing " + (p.host.isEmpty() ? "a page" : p.host) + ". " + words.doubleTapToWatch();
                }
                pill.update(p.state, title, line, p.awake, description);
                scheduleThumb(p);
            }
            pill.setBadge(PUT_AWAY.size());
            pill.setCount(done ? 1 : all.size(), anyNeeds);
            pill.setVisibility(View.VISIBLE);
        } else {
            if (pill.getVisibility() == View.VISIBLE && "attention".equals(pill.state())) pill.update("idle", "", "", false, "");
            pill.setVisibility(View.GONE);
            HoldMenu m = HoldMenu.current();
            if (m != null && (m.title().startsWith("Watch") || m.title().startsWith("Смотреть"))) m.dismiss();
            if (!done) doneText = null;
            // Independent review (minor): a card put away behind the pill's badge would be unreachable while the pill is
            // hidden (the page watched from the menu or the notification): it comes back on screen, newest first.
            if (!PUT_AWAY.isEmpty()) {
                for (Card c : PUT_AWAY) QUEUE.add(0, c);
                PUT_AWAY.clear();
                if (shownCard == null) showNextCard();
            }
        }
        // The glow is an OR over the tasks (on while any needs the person), with the pill or the "more" pill up.
        l.glow().setGlowing((visible && p != null && anyNeeds) || (watchedNow != null && othersNeed));
        // A card follows the topmost window (watched in a dialog, or the activity again after unwatch).
        if (shownCard != null) placeCard(shownCard);
        refreshRequest();
        RelayOtter.presenceChanged(); // the floating otter mirrors the same state (docs/relay-otter.md)
    }

    /**
     * The floating otter's strip (docs/relay-otter.md, decision 6; iOS {@code RelayAgentStrip.make}): the selected
     * account's agent state as the pill shows it: a task needing the person or a question card waiting → needsYou, a live
     * task → working, «✓ finished» for its few seconds → done, else none.
     */
    static org.relaychat.agent.otter.RelayOtterMood.Strip otterStrip() {
        int account = UserConfig.selectedAccount;
        AccountState s = state(account);
        // Only this session's agent: a presence left from before a logout (or another user of the slot) is not it.
        boolean mine = s != null && s.userId == UserConfig.getInstance(account).getClientUserId();
        AgentHost.Presence p = mine ? s.presence : null;
        java.util.List<AgentHost.Presence> all = tasksOf(p);
        if (anyAttention(all)) return org.relaychat.agent.otter.RelayOtterMood.Strip.NEEDS_YOU;
        if (mine && shownCard != null && shownCard.account == account && !shownCard.answered) return org.relaychat.agent.otter.RelayOtterMood.Strip.NEEDS_YOU;
        if (mine) for (Card c : QUEUE) if (c.account == account && !c.answered) return org.relaychat.agent.otter.RelayOtterMood.Strip.NEEDS_YOU;
        // Working while a task does a step; an agent page that stays open, idle, after its command is not work (OTTE-007:
        // the otter thought for minutes under an «Idle» pill).
        // Not `awake`: the keep-awake stays on for the 3 min gap after the last command, so the otter thought on under
        // «Thinking about the next step» long after the answer (rc-3 review). The bot's typing and progress posts are
        // the mood model's own signs of a turn going on.
        for (AgentHost.Presence t : all) {
            if ("working".equals(t.state)) return org.relaychat.agent.otter.RelayOtterMood.Strip.WORKING;
        }
        if (p == null && doneText != null && android.os.SystemClock.uptimeMillis() < doneUntil) return org.relaychat.agent.otter.RelayOtterMood.Strip.DONE;
        return null;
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
        // Tap precedence: a put-away question first (above); one task: watch it; two or more: the list.
        if (s.presence != null && tasksOf(s.presence).size() >= 2) {
            openList();
            return;
        }
        if (s.presence != null && s.presence.cloud) { // cloud hand-off: the one task is in the cloud
            RelayCloudUi.watch(UserConfig.selectedAccount, s.presence.key);
            return;
        }
        off("watch", new Runnable() {
            @Override
            public void run() {
                a.watch();
            }
        });
    }

    // MARK: The task list (parallel tasks)

    /** The debug remote's {@code task-list on=}: the list as the pill's tap opens it. */
    static void showTaskList(int account, boolean on) {
        if (account != UserConfig.selectedAccount) return;
        if (on) openList();
        else closeList();
    }

    static void openList() {
        AccountState s = state(UserConfig.selectedAccount);
        java.util.List<AgentHost.Presence> all = tasksOf(s != null ? s.presence : null);
        if (all.isEmpty()) return;
        listOpen = true;
        showListRows(all);
    }

    static void closeList() {
        listOpen = false;
        PresenceLayer l = layer(false);
        if (l != null) l.closeList();
        HoldMenu.dismissShown();
    }

    private static void showListRows(java.util.List<AgentHost.Presence> all) {
        PresenceLayer l = layer(true);
        if (l == null) return;
        java.util.List<org.relaychat.agent.android.ui.TaskList.Row> rows = new ArrayList<org.relaychat.agent.android.ui.TaskList.Row>();
        for (AgentHost.Presence t : all) {
            if (t.cloud) { // cloud hand-off: a remote task, with the glyph and "in the cloud"
                org.relaychat.agent.browserkit.AgentStrings cs = t.strings();
                rows.add(new org.relaychat.agent.android.ui.TaskList.Row(t.key, "☁ " + t.who(), (t.host.isEmpty() ? "" : t.host + " · ") + cs.inCloud()
                        + (t.attention() ? " · " + cs.needsYou() : ""), t.state, false, null));
                continue;
            }
            String line = (t.host.isEmpty() ? "" : t.host + " · ") + activityLine(t, t.strings());
            rows.add(new org.relaychat.agent.android.ui.TaskList.Row(t.key, t.who(), line, t.state, t.awake, thumbOf(t)));
        }
        AgentPill pill = l.pill();
        int top = -1;
        // Under the pill when it rests in the upper half; else under the status bar (the list never runs off the bottom).
        if (pill.getVisibility() == View.VISIBLE && pill.getHeight() > 0 && pill.getBottom() < l.getHeight() / 2) top = pill.getBottom() + AndroidUtilities.dp(6);
        l.showList(RelayAgentUi.theme(), rows, top, new org.relaychat.agent.android.ui.TaskList.Listener() {
            @Override
            public void onWatch(final String key) {
                closeList();
                AgentHost.Presence row = rowOf(key);
                if (row != null && row.cloud) { // cloud hand-off: the cloud's frames
                    RelayCloudUi.watch(UserConfig.selectedAccount, key);
                    return;
                }
                final AgentHost.PresenceActions a = actionsNow();
                if (a != null) off("watch-task", new Runnable() {
                    @Override
                    public void run() {
                        a.watch(key);
                    }
                });
            }

            @Override
            public void onMenu(String key, View anchor) {
                rowMenu(key, anchor);
            }

            @Override
            public void onStopAll() {
                closeList();
                final AgentHost.PresenceActions a = actionsNow();
                if (a != null) off("stop-all", new Runnable() {
                    @Override
                    public void run() {
                        a.stopAll();
                    }
                });
            }

            @Override
            public void onClosed() {
                closeList();
            }
        });
    }

    /** The list's row {@code key} as shown now, or null. */
    private static AgentHost.Presence rowOf(String key) {
        AccountState s = state(UserConfig.selectedAccount);
        for (AgentHost.Presence t : tasksOf(s != null ? s.presence : null)) if (t.key.equals(key)) return t;
        return null;
    }

    private static AgentHost.PresenceActions actionsNow() {
        AccountState s = state(UserConfig.selectedAccount);
        return s != null ? s.actions : null;
    }

    /** A row's thumbnail (drawn while the list is open; docs: thumbnails refresh for the front card and the open list's rows). */
    private static Bitmap thumbOf(AgentHost.Presence t) {
        if (!(t.page instanceof RelayBrowserHost.Page)) return null;
        WebView w = RelayBrowserHost.webView(((RelayBrowserHost.Page) t.page).viewer);
        if (w == null || w.getWidth() <= 0 || w.getHeight() <= 0) return null;
        try {
            float scale = 81f / w.getWidth();
            int th = Math.max(1, Math.round(w.getHeight() * scale));
            Bitmap b = Bitmap.createBitmap(81, th, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(b);
            canvas.scale(scale, scale);
            canvas.translate(-w.getScrollX(), -w.getScrollY());
            w.draw(canvas);
            return b;
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * The second line without the site (iOS AgentPresenceState.activityLine), in the task's language: the request, the
     * person's page, the step, or what it does between steps.
     */
    static String activityLine(AgentHost.Presence p, org.relaychat.agent.browserkit.AgentStrings s) {
        if (p.attention()) return s.needsYou(p.attention);
        if (p.personHasPage) return s.youHaveThePage();
        if (!p.activity.isEmpty() && "working".equals(p.state)) return p.activity;
        // Cloud-first: why the page runs on the phone although the cloud browser is on (the command's cloud_fallback).
        if (p.cloudNote != null && !"working".equals(p.state)) return s.cloudFallback(p.cloudNote);
        return "working".equals(p.state) ? s.workingEllipsis() : (p.awake ? s.thinking() : s.idle());
    }

    /** A row's menu: Watch, Take over, Stop, and for an always-allowed bot "Stop all of <bot>'s tasks and forget". */
    private static void rowMenu(final String key, View anchor) {
        AccountState s = state(UserConfig.selectedAccount);
        AgentHost.Presence row = null;
        for (AgentHost.Presence t : tasksOf(s != null ? s.presence : null)) if (t.key.equals(key)) row = t;
        final AgentHost.PresenceActions a = actionsNow();
        if (row == null || a == null) return;
        if (row.cloud) { // cloud hand-off: Watch, Bring back to phone, Keep on phone, Stop
            RelayCloudUi.rowMenu(UserConfig.selectedAccount, row, anchor, new Runnable() {
                @Override
                public void run() {
                    closeList();
                }
            });
            return;
        }
        final org.relaychat.agent.browserkit.AgentStrings words = row.strings();
        java.util.List<String> titles = new ArrayList<String>();
        java.util.List<Boolean> red = new ArrayList<Boolean>();
        java.util.List<Runnable> picks = new ArrayList<Runnable>();
        titles.add(words.watch());
        red.add(false);
        picks.add(new Runnable() {
            @Override
            public void run() {
                closeList();
                off("watch-task", new Runnable() {
                    @Override
                    public void run() {
                        a.watch(key);
                    }
                });
            }
        });
        titles.add(words.takeOver());
        red.add(false);
        picks.add(new Runnable() {
            @Override
            public void run() {
                closeList();
                off("takeover-task", new Runnable() {
                    @Override
                    public void run() {
                        a.takeOver(key);
                    }
                });
            }
        });
        titles.add(words.stop() + " · " + row.who());
        red.add(true);
        picks.add(new Runnable() {
            @Override
            public void run() {
                off("stop-task", new Runnable() {
                    @Override
                    public void run() {
                        a.stop(key, false);
                    }
                });
            }
        });
        if (row.forgettable) {
            titles.add(words.stopAllOf(row.botName));
            red.add(true);
            picks.add(new Runnable() {
                @Override
                public void run() {
                    closeList();
                    off("forget-task", new Runnable() {
                        @Override
                        public void run() {
                            a.stop(key, true);
                        }
                    });
                }
            });
        }
        boolean[] r = new boolean[red.size()];
        for (int i = 0; i < r.length; i++) r[i] = red.get(i);
        HoldMenu.showMenu(anchor, RelayAgentUi.theme(), titles.toArray(new String[0]), r, picks.toArray(new Runnable[0]));
    }

    private static void pillHeld(View anchor) {
        AccountState s = state(UserConfig.selectedAccount);
        if (s == null || s.presence == null) return;
        if (s.presence.cloud) { // cloud hand-off
            RelayCloudUi.rowMenu(UserConfig.selectedAccount, s.presence, anchor, null);
            return;
        }
        final AgentHost.PresenceActions a = s.actions;
        AgentHost.Presence p = s.presence;
        // Every item acts on the task the pill showed when the menu opened, not the one in front when it is picked
        // (another task may come to the front meanwhile: independent review 3).
        final String frontKey = p.key;
        final org.relaychat.agent.browserkit.AgentStrings words = p.strings();
        java.util.List<String> titles = new ArrayList<String>();
        java.util.List<Boolean> red = new ArrayList<Boolean>();
        java.util.List<Runnable> picks = new ArrayList<Runnable>();
        titles.add(words.watch());
        red.add(false);
        picks.add(new Runnable() {
            @Override
            public void run() {
                off("watch", new Runnable() {
                    @Override
                    public void run() {
                        if (frontKey.isEmpty()) a.watch();
                        else a.watch(frontKey);
                    }
                });
            }
        });
        titles.add(words.takeOver());
        red.add(false);
        picks.add(new Runnable() {
            @Override
            public void run() {
                off("takeover", new Runnable() {
                    @Override
                    public void run() {
                        if (frontKey.isEmpty()) a.takeOver();
                        else a.takeOver(frontKey);
                    }
                });
            }
        });
        titles.add(words.stop() + " · " + p.who());
        red.add(true);
        picks.add(new Runnable() {
            @Override
            public void run() {
                off("stop", new Runnable() {
                    @Override
                    public void run() {
                        if (frontKey.isEmpty()) a.stop(false);
                        else a.stop(frontKey, false);
                    }
                });
            }
        });
        if (tasksOf(p).size() >= 2) {
            titles.add(words.stopAll());
            red.add(true);
            picks.add(new Runnable() {
                @Override
                public void run() {
                    off("stop-all", new Runnable() {
                        @Override
                        public void run() {
                            a.stopAll();
                        }
                    });
                }
            });
        }
        if (p.forgettable) {
            titles.add(words.stopAndForget());
            red.add(true);
            picks.add(new Runnable() {
                @Override
                public void run() {
                    off("forget", new Runnable() {
                        @Override
                        public void run() {
                            if (frontKey.isEmpty()) a.stop(true);
                            else a.stop(frontKey, true);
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
        RelayAgentStage.Entry top = RelayAgentStage.watched(UserConfig.selectedAccount);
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
        // Parallel tasks: one request card per handed-over task page; the watched task's shows.
        if (page != null) {
            if (card != null) s.requests.put(page, new Object[]{card, actions});
            else s.requests.remove(page);
        }
        refreshRequest();
    }

    /** The request card is on the watched page of its account, else nowhere. */
    static void refreshRequest() {
        AccountState s = state(UserConfig.selectedAccount);
        ArticleViewer viewer = null;
        if (s != null) {
            s.request = null;
            s.requestActions = null;
            for (java.util.Map.Entry<AgentHost.BrowserPage, Object[]> en : s.requests.entrySet()) {
                if (!(en.getKey() instanceof RelayBrowserHost.Page)) continue;
                ArticleViewer v = ((RelayBrowserHost.Page) en.getKey()).viewer;
                RelayAgentStage.Entry e = RelayAgentStage.entryOf(v);
                RelayAgentStage.Entry top = e != null ? RelayAgentStage.top(e.account, e.task) : null;
                if (top != null && top.placement == RelayAgentStage.Placement.WATCHED) {
                    viewer = top.viewer;
                    s.request = (AgentHost.RequestCard) en.getValue()[0];
                    s.requestActions = (AgentHost.RequestActions) en.getValue()[1];
                    s.requestPage = en.getKey();
                }
            }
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
        o.addProperty("pillCount", pill.getVisibility() == View.VISIBLE ? pill.count() : 0);
        o.addProperty("pillCountAccent", pill.countAccent());
        o.addProperty("more", l.moreText());
        Rect mr = l.moreRect();
        if (mr != null) o.add("moreRect", RelayAgentUi.rect(mr));
        o.addProperty("notice", l.noticeText());
        Rect nr = l.noticeRect();
        if (nr != null) o.add("noticeRect", RelayAgentUi.rect(nr));
        org.relaychat.agent.android.ui.TaskList tl = l.list();
        o.addProperty("taskListOpen", tl != null);
        if (tl != null) {
            JsonArray rows = new JsonArray();
            for (int i = 0; i < tl.rowCount(); i++) {
                JsonObject r = new JsonObject();
                r.addProperty("key", tl.rowKey(i));
                r.addProperty("label", tl.rowLabel(i));
                Rect rr = tl.rowRect(i);
                if (rr != null) r.add("rect", RelayAgentUi.rect(rr));
                Rect mm = tl.menuRect(i);
                if (mm != null) r.add("menuRect", RelayAgentUi.rect(mm));
                rows.add(r);
            }
            JsonObject list = new JsonObject();
            list.add("rows", rows);
            Rect sa = tl.stopAllRect();
            if (sa != null) list.add("stopAllRect", RelayAgentUi.rect(sa));
            Rect cr = tl.cardRect();
            if (cr != null) list.add("cardRect", RelayAgentUi.rect(cr));
            o.add("taskList", list);
        }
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
        } else {
            // Browser v2 (docs/relay-browser-v2.md, 1.1): the dock under the watched page is the request card (the bot's
            // message, Done, I can't, Stop): reported in its place so the checks of the card read the dock.
            org.relaychat.agent.android.ui.AgentBar dock = RelayAgentUi.currentBar();
            if (dock != null && dock.isShown() && dock.debugText().contains("[Done]")) {
                JsonObject r = new JsonObject();
                r.addProperty("text", dock.debugText());
                r.addProperty("docked", "dock");
                r.addProperty("collapsed", false);
                JsonObject rects = new JsonObject();
                for (String id : new String[]{"done", "cant", "stop"}) {
                    Rect rr = dock.rectOf(id);
                    if (rr != null && !rr.isEmpty()) rects.add(id, RelayAgentUi.rect(rr));
                }
                Rect whole = dock.rectOf("bar");
                if (whole != null) rects.add("card", RelayAgentUi.rect(whole));
                r.add("rects", rects);
                o.add("requestCard", r);
            }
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
