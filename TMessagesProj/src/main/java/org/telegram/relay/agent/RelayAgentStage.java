package org.telegram.relay.agent;

import android.app.Activity;
import android.util.Log;
import android.view.View;
import android.webkit.WebView;

import org.relaychat.agent.android.page.ScriptRuntime;
import org.relaychat.agent.android.stage.StageHolder;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.ActionBarLayout;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheetTabDialog;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.web.BotWebViewContainer;

import java.util.ArrayList;

/**
 * The agent's offscreen pages (docs/relay/AGENT-OFFSCREEN.md §3, §5.4; review B2, B3, Important 1-3): each is a
 * Telegram browser ({@link ArticleViewer} made by {@code makeSheet}, never {@code addSheet}ed while staged) whose window
 * view lives in the activity's {@link StageHolder}, laid out at the window size and resumed, so it runs at full rate
 * while the person keeps using Relay. <b>Watch</b> moves the same view into a normal browser sheet (BottomSheetTabs.openTab's
 * attach sequence, so the page is not reloaded); <b>unwatch</b> puts it back. Popups a staged page opens are staged
 * over their opener (§3.7). Parallel tasks (docs/relay/AGENT-TASKS.md): one root page per task ({@code <bot>/<task>}),
 * at most the session's cap per account; a popup belongs to its opener's task. Main thread only.
 */
final class RelayAgentStage {
    private static final String TAG = "RelayAgent";

    enum Placement { STAGED, WATCHED, CLOSED }

    static final class Entry {
        final ArticleViewer viewer;
        final int account;
        Placement placement = Placement.STAGED;
        /** The page whose window.open made this one (a popup), or null for the account's root page. */
        final Entry opener;
        /** An unwatch animation runs (a second Back meanwhile is ignored, review Important 1). */
        boolean unwatching;
        /**
         * The session gave the person the page (Take over, a hand-over): their focus applies while it is watched and
         * never while staged (§8 rule 1; independent review, minor "focusable while staged").
         */
        boolean personWants;
        final long createdAt = android.os.SystemClock.elapsedRealtime();
        /** The task key ({@code <bot>/<task>}) the page belongs to; a popup has its opener's. */
        final String task;
        /** Throttled while evictable (WebView paused, forceVisible off). */
        boolean throttled;

        Entry(ArticleViewer viewer, int account, Entry opener) {
            this(viewer, account, opener, opener != null ? opener.task : "");
        }

        Entry(ArticleViewer viewer, int account, Entry opener, String task) {
            this.viewer = viewer;
            this.account = account;
            this.opener = opener;
            this.task = task != null ? task : "";
        }

        String placementName() {
            return placement.name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    private static final ArrayList<Entry> ENTRIES = new ArrayList<Entry>();
    private static int watchCount;
    private static int unwatchCount;
    private static String lastWatch = "";

    private RelayAgentStage() {
    }

    // MARK: Lookups

    static Entry entryOf(ArticleViewer viewer) {
        if (viewer == null) return null;
        for (Entry e : ENTRIES) if (e.viewer == viewer) return e;
        return null;
    }

    /** The entry whose page shows {@code webView} (page 0 or the one under it). */
    static Entry entryOf(WebView webView) {
        if (webView == null) return null;
        for (Entry e : ENTRIES) {
            if (e.viewer.pages == null) continue;
            for (ArticleViewer.PageLayout p : e.viewer.pages) {
                if (p != null && p.isWeb() && p.getWebView() == webView) return e;
            }
        }
        return null;
    }

    /** The top of the account's newest stack (its newest live popup, else its root page), or null. */
    static Entry top(int account) {
        Entry top = null;
        for (Entry e : ENTRIES) if (e.account == account && e.placement != Placement.CLOSED) top = e;
        return top;
    }

    /** The top of the task's stack (its newest live popup, else its root page), or null. */
    static Entry top(int account, String task) {
        Entry top = null;
        for (Entry e : ENTRIES) if (e.account == account && e.task.equals(task) && e.placement != Placement.CLOSED) top = e;
        return top;
    }

    /** The watched entry of the account (the top of the watched stack), or null. */
    static Entry watched(int account) {
        Entry w = null;
        for (Entry e : ENTRIES) if (e.account == account && e.placement == Placement.WATCHED) w = e;
        return w;
    }

    static boolean isLive(ArticleViewer viewer) {
        Entry e = entryOf(viewer);
        return e != null && e.placement != Placement.CLOSED;
    }

    static ArrayList<Entry> entries() {
        return new ArrayList<Entry>(ENTRIES);
    }

    /** Staged now: nothing on it may present UI (§3.6). */
    static boolean isStaged(WebView webView) {
        Entry e = entryOf(webView);
        return e != null && e.placement == Placement.STAGED;
    }

    // MARK: Opening

    /** The fragment a browser sheet belongs to (as RelayBrowserHost.openBrowser). */
    static BaseFragment sheetFragment() {
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment != null && fragment.getParentLayout() instanceof ActionBarLayout) {
            BaseFragment sheetFragment = ((ActionBarLayout) fragment.getParentLayout()).getSheetFragment();
            if (sheetFragment != null) fragment = sheetFragment;
        }
        return fragment;
    }

    /** Makes the account's agent page on the stage at {@code url} (§3.3); the existing one when there is one. */
    static ArticleViewer open(int account, String url) {
        return open(account, "", url);
    }

    /** Makes the task's agent page on the stage at {@code url}; the task's existing page when there is one. */
    static ArticleViewer open(int account, String task, String url) {
        Entry existing = root(account, task);
        if (existing != null) {
            WebView w = RelayBrowserHost.webView(existing.viewer);
            if (w != null && url != null) w.loadUrl(url);
            return existing.viewer;
        }
        BaseFragment fragment = sheetFragment();
        if (fragment == null || fragment.getParentActivity() == null) return null;
        ArticleViewer viewer = ArticleViewer.makeSheet(fragment);
        viewer.setRelayAgent(account);
        ENTRIES.add(new Entry(viewer, account, null, task));
        // All in this main-thread turn: no WebView callback ever sees a detached page.
        viewer.open(url);
        Log.i(TAG, "[" + account + "] agent page of " + task + " staged at " + url);
        return viewer;
    }

    private static Entry root(int account, String task) {
        for (Entry e : ENTRIES) if (e.account == account && e.task.equals(task) && e.opener == null && e.placement != Placement.CLOSED) return e;
        return null;
    }

    /** ArticleViewer.open of an agent's page, where it would {@code sheet.show()}: the page goes on the stage instead. */
    static void stage(ArticleViewer viewer) {
        if (RelayAgentStageProbe.owns(viewer)) { // DEBUG probe pages (parallel tasks, phase 0): staged alike, no entry
            RelayAgentStageProbe.stage(viewer);
            return;
        }
        Entry e = entryOf(viewer);
        if (e == null) {
            // A viewer that carries relayAgent but was not made here: stage it as the account's root.
            e = new Entry(viewer, viewer.relayAgent, null);
            ENTRIES.add(e);
        }
        StageHolder holder = holder();
        if (holder == null || viewer.sheet == null) {
            Log.w(TAG, "no stage (no activity): the agent page closes");
            close(e);
            return;
        }
        holder.add(viewer.sheet.windowView);
        if (viewer.pages[0] != null) viewer.pages[0].resume();
        if (viewer.pages[1] != null) viewer.pages[1].resume();
        // Open at once without the animation: the container is in place (the viewport is the watched one), and the
        // notification lock taken by open() for the first WebView is released (review Important 2).
        viewer.sheet.animateOpen(true, false, null);
        e.placement = Placement.STAGED;
        markAgentRuntime(viewer);
        audible(viewer, false);
        // A page made while its task works (a staged popup) runs at full rate in the background at once (§6.1).
        if (RelayAgentAwake.forceVisibleFor(e.account, e.task)) forceVisible(e.account, e.task, true);
        RelayAgentPresence.refresh();
    }

    /** The WebView's runtime knows it is an agent's page (native input on the stage, no requestFocus). */
    static void markAgentRuntime(ArticleViewer viewer) {
        if (viewer.pages == null) return;
        for (ArticleViewer.PageLayout p : viewer.pages) {
            if (p != null && p.isWeb() && p.getWebView() != null) ScriptRuntime.of(p.getWebView()).setAgentPage(true);
        }
    }

    static StageHolder holder() {
        Activity activity = LaunchActivity.instance;
        if (activity == null || activity.isFinishing()) return null;
        return StageHolder.install(activity);
    }

    /**
     * A staged (or watched) agent page opened a window (§3.7): the popup is an agent page too, staged over its opener
     * (which stays attached, so {@code popup.closed} polls and {@code postMessage} work); shown when its opener is.
     */
    static boolean openPopup(BotWebViewContainer.MyWebView openerView, android.os.Message resultMsg, String fromUrl) {
        Entry opener = entryOf(openerView);
        BaseFragment fragment = sheetFragment();
        if (opener == null || fragment == null || fragment.getParentActivity() == null) return false;
        ArticleViewer popup = ArticleViewer.makeSheet(fragment);
        popup.setRelayAgent(opener.account);
        Entry entry = new Entry(popup, opener.account, opener);
        ENTRIES.add(entry);
        popup.setOpener(openerView);
        popup.open((String) null);
        RelayAgentHooks.onPopupOpened(popup, openerView);
        BotWebViewContainer.MyWebView newWebView = popup.getLastWebView();
        if (newWebView == null) {
            close(entry);
            return false;
        }
        markAgentRuntime(popup);
        if (fromUrl != null && !fromUrl.isEmpty()) newWebView.urlFallback = fromUrl;
        WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
        transport.setWebView(newWebView);
        resultMsg.sendToTarget();
        Log.i(TAG, "[" + opener.account + "] agent popup staged over its opener (" + opener.placementName() + ")");
        if (opener.placement == Placement.WATCHED) watch(entry);
        return true;
    }

    // MARK: Watch / unwatch (§5.4)

    /** Shows the page to the person: BottomSheetTabs.openTab's attach sequence without a tab (no reload). */
    static boolean watch(Entry e) {
        if (e == null || e.placement != Placement.STAGED || e.viewer.sheet == null) return false;
        BaseFragment fragment = sheetFragment();
        if (fragment == null || fragment.getParentActivity() == null) return false;
        // Its opener first (a popup is watched over the page that opened it).
        if (e.opener != null && e.opener.placement == Placement.STAGED) watch(e.opener);
        long started = android.os.SystemClock.elapsedRealtime();
        ArticleViewer viewer = e.viewer;
        ArticleViewer.Sheet sheet = viewer.sheet;
        StageHolder holder = holder();
        if (holder != null) holder.remove(sheet.windowView);
        AndroidUtilities.removeFromParent(sheet.windowView);
        // BROW-079: the stage lays the window view out at the window's size (StageHolder.add); watched, it fills the
        // fragment's container as every sheet does (the default parameters attachInternal's addView would give it). The
        // container ends above Telegram's web-tabs strip; the window's size ran under it, so after «Стоп» the page left
        // to the person had its bottom cut by the sheet's edge above the person's minimized tab.
        sheet.windowView.setLayoutParams(new android.widget.FrameLayout.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        // §8.5 / review B2: hosted in its own dialog window on tablets or when a window is on top, as openTab does.
        BottomSheetTabDialog.checkSheet(sheet);
        fragment.addSheet(sheet);
        sheet.reset();
        sheet.setBackProgress(0f); // a swipe-back unwatch left it slid away
        sheet.relayBackDismiss = false;
        viewer.setParentActivity(fragment.getParentActivity(), fragment);
        sheet.attachInternal(fragment); // with relayAgent set: the person's composer keyboard is left alone
        sheet.animateOpen(true, true, null);
        e.placement = Placement.WATCHED;
        e.unwatching = false;
        // Parallel tasks: the bar goes onto this task's page with this task's state (one bar, one watched page).
        RelayAgentCoordinator owner = RelayAgentCoordinator.of(e.account);
        if (owner != null) owner.ui.watched(viewer);
        // A throttled page runs again while the person watches it.
        if (e.throttled) throttle(e, false);
        // The person hears the page they watch (iOS review #8: never while it is staged).
        audible(viewer, true);
        // A hand-over or Take over given while staged: their focus now that they see the page (§8 rule 1).
        if (e.personWants) applyPersonFocus(viewer, true);
        watchCount++;
        lastWatch = "watch " + (android.os.SystemClock.elapsedRealtime() - started) + " ms, " + (sheet.dialog != null ? "dialog" : "activity");
        RelayHttpAuth.showDeferred(RelayBrowserHost.webView(viewer));
        Log.i(TAG, "[" + e.account + "] agent page watched: " + lastWatch);
        // The pill hides (the bar is on the page), the request card goes on the page.
        RelayAgentPresence.refresh();
        return true;
    }

    /** Puts a watched page back on the stage; the agent goes on. A popup's opener goes back with it. */
    static boolean unwatch(final Entry e) {
        if (e == null || e.placement != Placement.WATCHED || e.unwatching || e.viewer.sheet == null) return false;
        // The stack goes together: a watched popup over this page first.
        for (Entry other : entries()) {
            if (other.opener == e && other.placement == Placement.WATCHED) unwatch(other);
        }
        final ArticleViewer.Sheet sheet = e.viewer.sheet;
        e.unwatching = true;
        sheet.relaySetDismissing(true);
        final long started = android.os.SystemClock.elapsedRealtime();
        sheet.animateDismiss(true, true, new Runnable() {
            @Override
            public void run() {
                if (debugUnwatchHoldMs > 0) {
                    // The debug remote holds the page in transit (iOS review probe #3).
                    AndroidUtilities.runOnUIThread(new Runnable() {
                        @Override
                        public void run() {
                            stageAgain(e);
                            lastWatch = "unwatch " + (android.os.SystemClock.elapsedRealtime() - started) + " ms (held)";
                        }
                    }, debugUnwatchHoldMs);
                    return;
                }
                stageAgain(e);
                lastWatch = "unwatch " + (android.os.SystemClock.elapsedRealtime() - started) + " ms";
            }
        });
        return true;
    }

    /** The debug remote: how long an unwatch stays in transit after its animation (0 = as built). */
    static volatile long debugUnwatchHoldMs;

    /** The end of unwatch: out of the fragment and its dialog (review B2), onto the stage, resumed (no release()). */
    private static void stageAgain(Entry e) {
        ArticleViewer viewer = e.viewer;
        ArticleViewer.Sheet sheet = viewer.sheet;
        if (!ENTRIES.contains(e) || e.placement == Placement.CLOSED) {
            // Closed or released while in transit (Stop, the bot's close, the page's own end; iOS review #2/#3): never
            // back onto the stage, where nothing owns it and it would keep running.
            Log.i(TAG, "[" + e.account + "] an unwatch ended after the page left the stage: not staged again");
            e.unwatching = false;
            return;
        }
        if (sheet.dialog != null) sheet.dialog.detach();
        if (sheet.fragment != null) sheet.fragment.removeSheet(sheet);
        ArticleViewer.activeSheets.remove(viewer);
        StageHolder holder = holder();
        e.unwatching = false;
        if (holder == null) {
            close(e);
            return;
        }
        holder.add(sheet.windowView);
        sheet.relaySetDismissing(false);
        sheet.animateDismiss(false, false, null);
        sheet.relayResetPull(); // rc-3 BROW-073: unwatched by a pull (the header's or the page's), watched again full height
        sheet.setBackProgress(0f);
        if (viewer.pages[0] != null) viewer.pages[0].resume();
        if (viewer.pages[1] != null) viewer.pages[1].resume();
        e.placement = Placement.STAGED;
        audible(viewer, false);
        unwatchCount++;
        // Never focusable while staged (§8 rule 1; independent review): the focus ends here and comes back when the
        // person watches again while they still have the page (personWants).
        applyPersonFocus(viewer, false);
        Log.i(TAG, "[" + e.account + "] agent page back on the stage");
        RelayAgentPresence.refresh();
    }

    // MARK: Closing

    /** Closes the page (the bot's close, Stop while staged, idle, the activity's end). */
    static void close(Entry e) {
        if (e == null || e.placement == Placement.CLOSED) return;
        // Its popups go first.
        for (Entry other : entries()) if (other.opener == e) close(other);
        e.placement = Placement.CLOSED;
        ENTRIES.remove(e);
        ArticleViewer.Sheet sheet = e.viewer.sheet;
        if (sheet == null) return;
        StageHolder holder = holder();
        if (holder != null) holder.remove(sheet.windowView);
        sheet.reset();
        sheet.dismissInstant();
        RelayAgentPresence.refresh();
    }

    /** The root of {@code e}'s stack (the page that opened the first popup), {@code e} itself for a root. */
    static Entry rootOf(Entry e) {
        Entry r = e;
        while (r != null && r.opener != null) r = r.opener;
        return r;
    }

    /** {@code root} and every popup above it (any depth), root first. */
    static ArrayList<Entry> stackOf(Entry root) {
        ArrayList<Entry> out = new ArrayList<Entry>();
        for (Entry e : ENTRIES) if (rootOf(e) == root) out.add(e);
        return out;
    }

    /**
     * The session's page ends (the bot's close, a frozen page, the idle close): its whole stack closes, the opener under
     * a popup included (iOS review #2: closing only the session's page, a popup, left its opener staged and running,
     * and the next command took it up again as the agent's page).
     */
    static void closeStack(Entry e) {
        close(rootOf(e));
    }

    /**
     * The session no longer holds the page (the person's Stop, Stop and Forget, offscreen turned off, the session's
     * end): its whole stack goes. A staged page closes; a watched one stays as the person's ordinary browser (§3.8),
     * which later minimizes into the tab strip as any browser; a page in transit (an unwatch animation) closes, as
     * the person had put it away (iOS review #2/#3).
     */
    static void release(Entry e) {
        if (e == null) return;
        ArrayList<Entry> stack = stackOf(rootOf(e));
        if (!stack.contains(e)) stack.add(e);
        // Popups first (the newest on top), then their openers.
        for (int i = stack.size() - 1; i >= 0; i--) {
            Entry x = stack.get(i);
            if (x.placement == Placement.CLOSED || !ENTRIES.contains(x)) continue;
            if (x.placement == Placement.WATCHED && !x.unwatching) {
                releaseOne(x);
            } else {
                close(x);
            }
        }
    }

    /** One watched page becomes the person's browser. */
    private static void releaseOne(Entry e) {
        markPersonsPage(e.viewer);
        ENTRIES.remove(e);
        e.viewer.setRelayAgent(-1);
        personFocus(e.viewer, true);
        forceVisibleOf(e.viewer, false);
        audible(e.viewer, true);
        WebView w = RelayBrowserHost.webView(e.viewer);
        if (w != null) ScriptRuntime.of(w).setAgentPage(false);
        RelayAgentHooks.personPage(w);
        Log.i(TAG, "[" + e.account + "] agent page released: the person's browser now");
    }

    /** ArticleViewer.destroy (every way a browser closes ends there): the entry is closed. */
    static void onDestroyed(ArticleViewer viewer) {
        Entry e = entryOf(viewer);
        if (e == null) return;
        e.placement = Placement.CLOSED;
        ENTRIES.remove(e);
        StageHolder holder = holder();
        if (holder != null && viewer.sheet != null) holder.remove(viewer.sheet.windowView);
        // A page that opened popups went by itself (a crash, ✕): its popups have no opener left; staged ones close,
        // watched ones are the person's now (iOS review #2: nothing of the stack keeps running unowned).
        for (Entry other : entries()) {
            if (other.opener != e) continue;
            if (other.placement == Placement.WATCHED && !other.unwatching) releaseOne(other);
            else close(other);
        }
    }

    /**
     * The account's session stopped or was re-created (logout, RelayLive restart): its agent pages have no owner any
     * more (review Important 6). Staged ones close; a watched one stays as the person's browser. Any thread.
     */
    static void reap(final int account) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                for (Entry e : entries()) {
                    if (e.account == account && e.opener == null) release(e);
                }
            }
        });
    }

    /** The activity went (§3.5): every staged and watched agent page closes. */
    static void activityDestroyed() {
        for (Entry e : entries()) {
            try {
                close(e);
            } catch (Throwable t) {
                Log.e(TAG, "stage close", t);
            }
        }
        ENTRIES.clear();
    }

    // MARK: The person's focus, forceVisible

    /**
     * The session gives the person the page ({@code on}) or takes it back. §8 rule 1 (independent review): an agent's
     * page is never focusable while staged; given while staged, the focus applies when the person watches it. A page
     * without an entry (released to the person) takes it at once.
     */
    static void personFocus(ArticleViewer viewer, boolean on) {
        Entry e = entryOf(viewer);
        if (e != null) e.personWants = on;
        applyPersonFocus(viewer, on && (e == null || (e.placement == Placement.WATCHED && !e.unwatching)));
    }

    private static void applyPersonFocus(ArticleViewer viewer, boolean on) {
        if (viewer == null || viewer.pages == null) return;
        for (ArticleViewer.PageLayout p : viewer.pages) {
            if (p != null && p.isWeb() && p.getWebView() instanceof RelayAgentWebView) {
                ((RelayAgentWebView) p.getWebView()).setPersonFocus(on);
            }
        }
    }

    /** The viewer's agent WebViews are the person's from now on (released, §3.8): the gates open for them. */
    private static void markPersonsPage(ArticleViewer viewer) {
        if (viewer == null || viewer.pages == null) return;
        for (ArticleViewer.PageLayout p : viewer.pages) {
            if (p != null && p.isWeb() && p.getWebView() instanceof RelayAgentWebView) ((RelayAgentWebView) p.getWebView()).setPersonsPage();
        }
    }

    /**
     * Whether the session of {@code c} owns {@code viewer} now (iOS isBotDriving, review B1). Independent review
     * (Important 3): the session's page is one entry of a stack (a popup over its opener); every page of that stack is
     * the bot's while the person does not have it: an OAuth opener going to its callback under the session's popup is
     * the bot's visit, never the person's Recently Visited or browsing context. Main thread.
     */
    static boolean botOwnsStack(RelayAgentCoordinator c, ArticleViewer viewer) {
        if (c == null || viewer == null) return false;
        if (c.session.isBotDriving(c.screens.new Page(viewer))) return true;
        Entry e = entryOf(viewer);
        if (e == null) return false;
        // The person holds this task's page (parallel tasks: only that task's, not another's).
        for (Entry x : stackOf(rootOf(e))) {
            if (c.session.personHasPageNow(c.screens.new Page(x.viewer))) return false;
        }
        for (Entry x : stackOf(rootOf(e))) {
            if (x != e && c.session.isBotDriving(c.screens.new Page(x.viewer))) return true;
        }
        return false;
    }

    private static void forceVisibleOf(ArticleViewer viewer, boolean on) {
        if (viewer.pages == null) return;
        for (ArticleViewer.PageLayout p : viewer.pages) {
            if (p != null && p.isWeb() && p.getWebView() instanceof RelayAgentWebView) ((RelayAgentWebView) p.getWebView()).setForceVisible(on);
        }
    }

    /**
     * Sound of an agent's page (iOS review #8): muted while staged (WebView starts a page's AudioContext without a
     * gesture, and a bot's native tap is a gesture for media), audible while the person watches it or once it is theirs.
     */
    static void audible(ArticleViewer viewer, boolean on) {
        if (viewer == null || viewer.pages == null || !muteSupported()) return;
        for (ArticleViewer.PageLayout p : viewer.pages) {
            if (p != null && p.isWeb() && p.getWebView() != null) {
                try {
                    androidx.webkit.WebViewCompat.setAudioMuted(p.getWebView(), !on);
                } catch (Throwable t) {
                    Log.w(TAG, "audio mute", t);
                }
            }
        }
    }

    /** Whether an agent page of the account is between watched and staged now (an unwatch animation runs). */
    static boolean inTransit(int account) {
        for (Entry e : ENTRIES) if (e.account == account && e.unwatching) return true;
        return false;
    }

    /** Whether a page of {@code e}'s stack is in transit now. */
    static boolean inTransit(Entry e) {
        Entry root = rootOf(e);
        for (Entry x : ENTRIES) if (rootOf(x) == root && x.unwatching) return true;
        return false;
    }

    /** forceVisible on the pages of one task (keep-awake: a task that works; a throttled page stays off). */
    static void forceVisible(int account, String task, boolean on) {
        for (Entry e : ENTRIES) {
            if (e.account != account || !e.task.equals(task)) continue;
            forceVisibleOf(e.viewer, on && !e.throttled);
        }
    }

    /**
     * An evictable task page with no command for a while (docs relay-agent-tasks.md, Android): {@code on} pauses its
     * stack (WebView.onPause(): no timers, no frames, measured in AGENT-OFFSCREEN.md) and drops forceVisible; off resumes
     * it before the task's next command. A watched page is never paused.
     */
    static void throttle(Entry e, boolean on) {
        if (e == null) return;
        for (Entry x : stackOf(rootOf(e))) {
            x.throttled = on;
            if (x.viewer.pages == null) continue;
            if (on && x.placement != Placement.STAGED) continue;
            for (ArticleViewer.PageLayout p : x.viewer.pages) {
                if (p == null) continue;
                if (on) p.pause();
                else p.resume();
            }
            forceVisibleOf(x.viewer, !on && RelayAgentAwake.forceVisibleFor(x.account, x.task));
        }
        Log.i(TAG, "[" + e.account + "] " + e.task + (on ? " throttled" : " resumed"));
    }

    static void forceVisible(int account, boolean on) {
        for (Entry e : ENTRIES) {
            if (e.account != account || e.viewer.pages == null) continue;
            for (ArticleViewer.PageLayout p : e.viewer.pages) {
                if (p != null && p.isWeb() && p.getWebView() instanceof RelayAgentWebView) {
                    ((RelayAgentWebView) p.getWebView()).setForceVisible(on);
                }
            }
        }
    }

    // MARK: Audio (iOS review #8: nothing of a staged page is heard)

    static boolean muteSupported() {
        try {
            return androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MUTE_AUDIO);
        } catch (Throwable t) {
            return false;
        }
    }

    /** "muted", "audible" or "unsupported" (debug state). */
    static String audioMuted(WebView w) {
        if (!muteSupported()) return "unsupported";
        try {
            return androidx.webkit.WebViewCompat.isAudioMuted(w) ? "muted" : "audible";
        } catch (Throwable t) {
            return "error";
        }
    }

    // MARK: Debug

    static com.google.gson.JsonObject debugState() {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        com.google.gson.JsonArray list = new com.google.gson.JsonArray();
        for (Entry e : ENTRIES) {
            com.google.gson.JsonObject j = new com.google.gson.JsonObject();
            j.addProperty("account", e.account);
            j.addProperty("task", e.task);
            j.addProperty("throttled", e.throttled);
            j.addProperty("placement", e.placementName());
            j.addProperty("popup", e.opener != null);
            WebView w = RelayBrowserHost.webView(e.viewer);
            j.addProperty("url", w != null ? String.valueOf(w.getUrl()) : "");
            j.addProperty("hosting", e.placement == Placement.WATCHED ? (e.viewer.sheet.dialog != null ? "dialog" : "activity") : e.placementName());
            if (w != null) {
                j.addProperty("webView", w.getWidth() + "x" + w.getHeight());
                j.addProperty("attached", w.isAttachedToWindow());
                j.addProperty("focusable", w.isFocusable());
                j.addProperty("hasFocus", w.hasFocus());
                j.addProperty("windowVisibility", w.getWindowVisibility());
                if (android.os.Build.VERSION.SDK_INT >= 26) {
                    j.addProperty("autofill", w.getImportantForAutofill() == View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS ? "excluded" : "auto");
                }
                j.addProperty("soundEffects", w.isSoundEffectsEnabled());
                if (w instanceof RelayAgentWebView) {
                    j.addProperty("forceVisible", ((RelayAgentWebView) w).isForceVisible());
                    j.addProperty("personFocus", ((RelayAgentWebView) w).hasPersonFocus());
                    j.addProperty("agentWebView", true);
                }
                j.addProperty("audioMuted", audioMuted(w));
                j.addProperty("unwatching", e.unwatching);
                j.addProperty("personWants", e.personWants);
                View root = w.getRootView();
                j.addProperty("inActivityWindow", LaunchActivity.instance != null && root == LaunchActivity.instance.getWindow().getDecorView());
            }
            list.add(j);
        }
        o.add("entries", list);
        StageHolder holder = holder();
        o.addProperty("holderChildren", holder != null ? holder.getChildCount() : -1);
        if (holder != null) {
            // Views on the stage that no entry owns: a leaked page (iOS review #2).
            int orphans = 0;
            for (int i = 0; i < holder.getChildCount(); i++) {
                View child = holder.getChildAt(i);
                boolean owned = false;
                for (Entry e : ENTRIES) if (e.viewer.sheet != null && e.viewer.sheet.windowView == child) owned = true;
                if (!owned) orphans++;
            }
            o.addProperty("holderOrphans", orphans);
        }
        o.addProperty("muteAudioSupported", muteSupported());
        if (holder != null && holder.getParent() instanceof android.view.ViewGroup) {
            o.addProperty("holderIndex", ((android.view.ViewGroup) holder.getParent()).indexOfChild(holder));
        }
        o.addProperty("watchCount", watchCount);
        o.addProperty("unwatchCount", unwatchCount);
        o.addProperty("lastWatch", lastWatch);
        return o;
    }
}
