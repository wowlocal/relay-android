package org.telegram.relay.agent;

import android.view.View;
import android.view.Window;
import android.webkit.WebView;

import org.relaychat.agent.android.page.RendererRecovery;
import org.relaychat.agent.android.page.ScriptRuntime;
import org.relaychat.agent.page.PageRuntime;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.wire.AgentCommand;
import org.relaychat.agent.wire.AgentResult;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ActionBar.ActionBarLayout;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheetTabs;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;

/**
 * Relay's browser as the agent session's screens (docs/relay/AGENT-BROWSER.md §2.1, §3): one browser is one
 * {@link ArticleViewer} shown as a sheet (in the activity, or in its own BottomSheetTabDialog window); minimized, it lives
 * in {@link BottomSheetTabs} for its account, detached and paused ({@code release()}). {@code open} reuses the browser on
 * top, else the minimized one, else opens a new one; the session maximizes for every command but the read-only ones.
 * While a bot drives a minimized browser, its paused page is resumed (§8.3) and paused again after.
 */
final class RelayBrowserHost implements AgentHost.Screens, ScriptRuntime.Host {
    private final int account;
    /** Pages the agent resumed while minimized (paused again when the command ends). */
    private final WeakHashMap<ArticleViewer, Boolean> resumed = new WeakHashMap<ArticleViewer, Boolean>();

    RelayBrowserHost(int account) {
        this.account = account;
    }

    /** A browser screen: compared by its ArticleViewer. */
    final class Page implements AgentHost.BrowserPage {
        final ArticleViewer viewer;

        Page(ArticleViewer viewer) {
            this.viewer = viewer;
        }

        @Override
        public PageRuntime runtime() {
            return RelayMain.call(new Callable<PageRuntime>() {
                @Override
                public PageRuntime call() {
                    WebView w = webView(viewer);
                    return w != null ? ScriptRuntime.of(w) : null;
                }
            }, null);
        }

        @Override
        public String appId() {
            return null;
        }

        @Override
        public String appBotUserId() {
            return null;
        }

        @Override
        public boolean isAlive() {
            Boolean b = RelayMain.call(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return ArticleViewer.activeSheets.contains(viewer) || tab(viewer) != null || RelayAgentStage.isLive(viewer);
                }
            }, Boolean.TRUE);
            return b != null && b;
        }

        @Override
        public void close(boolean frozen) {
            // Relay: a page the cloud hand-off follows sends its last state before it goes (a token it just rotated).
            if (!frozen && RelayCloudHandoff.closeAfterFlush(account, viewer, new Runnable() {
                @Override
                public void run() {
                    closePage(Page.this, false);
                }
            })) return;
            closePage(this, frozen);
        }

        @Override
        public void closeAfterCloudTransfer() {
            // The final delta was already flushed before commit. An ordinary close releases a watched
            // page to the person, leaving two live copies and pinning the next task to the phone.
            RelayMain.call(new Callable<Void>() {
                @Override
                public Void call() {
                    RelayAgentStage.Entry entry = RelayAgentStage.entryOf(viewer);
                    if (entry != null) RelayAgentStage.closeStack(entry);
                    return null;
                }
            }, null);
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Page && ((Page) other).viewer == viewer;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(viewer);
        }
    }

    // MARK: Sign-in popups (docs/relay/AGENT-BROWSER.md §4.9, §15; main thread)

    /** popup → the browser whose page opened it (BWVC.onCreateWindow). Weak both ways: a closed browser goes. */
    private static final WeakHashMap<ArticleViewer, java.lang.ref.WeakReference<ArticleViewer>> OPENERS =
            new WeakHashMap<ArticleViewer, java.lang.ref.WeakReference<ArticleViewer>>();

    /** The browser showing {@code webView} (its page on top or the one under it), or null. */
    static ArticleViewer viewerOf(WebView webView) {
        if (webView == null) return null;
        RelayAgentStage.Entry staged = RelayAgentStage.entryOf(webView);
        if (staged != null) return staged.viewer;
        for (ArticleViewer v : ArticleViewer.activeSheets) {
            if (v.pages == null) continue;
            for (ArticleViewer.PageLayout page : v.pages) {
                if (page != null && page.isWeb() && page.getWebView() == webView) return v;
            }
        }
        return null;
    }

    /** Records that {@code openerView}'s page opened {@code popup}; its browser, or null when it is not one. */
    static ArticleViewer notePopup(ArticleViewer popup, WebView openerView) {
        ArticleViewer opener = viewerOf(openerView);
        if (opener != null && opener != popup) {
            OPENERS.put(popup, new java.lang.ref.WeakReference<ArticleViewer>(opener));
            return opener;
        }
        return null;
    }

    /** The browser that opened {@code viewer} (alive or not), or null when it is not a popup. */
    static ArticleViewer openerViewer(ArticleViewer viewer) {
        java.lang.ref.WeakReference<ArticleViewer> ref = viewer != null ? OPENERS.get(viewer) : null;
        return ref != null ? ref.get() : null;
    }

    boolean alive(ArticleViewer v) {
        return ArticleViewer.activeSheets.contains(v) || tab(v) != null || RelayAgentStage.isLive(v);
    }

    @Override
    public AgentHost.BrowserPage openerOf(final AgentHost.BrowserPage page) {
        if (!(page instanceof Page)) return null;
        return RelayMain.call(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                ArticleViewer v = openerViewer(((Page) page).viewer);
                // The nearest opener still alive (a popup's popup whose opener closed: its opener).
                for (int i = 0; v != null && i < 8; i++) {
                    if (alive(v)) return new Page(v);
                    v = openerViewer(v);
                }
                return null;
            }
        }, null);
    }

    // MARK: Lookups (main thread)

    static WebView webView(ArticleViewer viewer) {
        if (viewer == null || viewer.pages == null || viewer.pages[0] == null || !viewer.pages[0].isWeb()) {
            return null;
        }
        // getWebView(), never getLastWebView(): looking must not create one (§2.1).
        return viewer.pages[0].getWebView();
    }

    static boolean shown(ArticleViewer viewer) {
        return viewer != null && viewer.sheet != null && viewer.sheet.isShown();
    }

    BottomSheetTabs tabs() {
        return LaunchActivity.instance != null ? LaunchActivity.instance.getBottomSheetTabs() : null;
    }

    BottomSheetTabs.WebTabData tab(ArticleViewer viewer) {
        BottomSheetTabs tabs = tabs();
        if (tabs == null) {
            return null;
        }
        ArrayList<BottomSheetTabs.WebTabData> list = tabs.getTabs(account);
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).articleViewer == viewer) return list.get(i);
        }
        return null;
    }

    /** The browser shown on top (activity- or dialog-hosted), on the main thread. */
    ArticleViewer shownViewer() {
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        ArticleViewer viewer = fragment != null ? fragment.getArticleViewer() : null;
        if (viewer != null) {
            return viewer;
        }
        ArticleViewer last = null;
        for (ArticleViewer v : ArticleViewer.activeSheets) {
            if (shown(v)) last = v;
        }
        return last;
    }

    /** The browser the person minimized last, on the main thread. */
    ArticleViewer minimizedViewer() {
        BottomSheetTabs tabs = tabs();
        if (tabs == null) {
            return null;
        }
        ArrayList<BottomSheetTabs.WebTabData> list = tabs.getTabs(account);
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).articleViewer != null) return list.get(i).articleViewer;
        }
        return null;
    }

    // MARK: Screens

    @Override
    public AgentHost.BrowserPage topPage() {
        return RelayMain.call(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                ArticleViewer v = shownViewer();
                if (v == null) {
                    // A bot app on top of the stack (B4): the agent's tools act on it.
                    RelayAppScreen app = RelayApps.topScreen();
                    if (app != null && app.accountIndex == account) return app.agentPage;
                    // A bot app expanded in place on the Apps tab in front: it counts as the app open.
                    RelayAppCard card = app == null ? RelayAppCard.top(account) : null;
                    if (card != null) return card.agentPage;
                }
                if (v == null) v = minimizedViewer();
                return v != null ? new Page(v) : null;
            }
        }, null);
    }

    /** What is on top of the fragment's window (diagnostics for §8.5): the global windows' root views, last on top. */
    static String windowsOnTop() {
        java.util.List<View> views = org.telegram.messenger.AndroidUtilities.allGlobalViews();
        StringBuilder b = new StringBuilder();
        if (views != null) {
            for (View v : views) {
                if (b.length() > 0) b.append(" < ");
                b.append(v.getClass().getSimpleName());
            }
        }
        return b.toString();
    }

    /** Whether a new browser would be hosted in its own dialog window now (BottomSheetTabDialog.checkSheet). */
    static boolean dialogOnTop() {
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        return fragment != null && org.telegram.messenger.AndroidUtilities.hasDialogOnTop(fragment);
    }

    /** The hosting decision's inputs at the last openBrowser (debug state). */
    volatile String lastOpenDiagnostics = "";

    @Override
    public AgentHost.BrowserPage openBrowser(final String url) {
        // §8.5: a window still on top (a sheet dismissing) would put the browser in its own dialog for good; wait for
        // it to go (at most 1.5 s), off the main thread.
        long until = android.os.SystemClock.elapsedRealtime() + 1_500;
        int waits = 0;
        while (android.os.SystemClock.elapsedRealtime() < until && Boolean.TRUE.equals(RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return dialogOnTop() && !org.telegram.messenger.AndroidUtilities.isTablet();
            }
        }, Boolean.FALSE))) {
            waits++;
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        final int waited = waits;
        return RelayMain.call(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                BaseFragment fragment = LaunchActivity.getSafeLastFragment();
                if (fragment == null) {
                    return null;
                }
                if (fragment.getParentLayout() instanceof ActionBarLayout) {
                    fragment = ((ActionBarLayout) fragment.getParentLayout()).getSheetFragment();
                }
                if (fragment == null) {
                    return null;
                }
                lastOpenDiagnostics = "dialogOnTop=" + dialogOnTop() + " waited=" + (waited * 50) + "ms windows=" + windowsOnTop();
                android.util.Log.i("RelayAgent", "openBrowser: " + lastOpenDiagnostics);
                ArticleViewer viewer = fragment.createArticleViewer(false);
                viewer.open(url);
                return new Page(viewer);
            }
        }, null);
    }

    @Override
    public boolean isMinimized(final AgentHost.BrowserPage page) {
        Boolean b = RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                if (!(page instanceof Page)) return false;
                ArticleViewer v = ((Page) page).viewer;
                return !shown(v) && tab(v) != null;
            }
        }, Boolean.FALSE);
        return b != null && b;
    }

    @Override
    public void maximize(final AgentHost.BrowserPage page) {
        RelayMain.call(new Callable<Void>() {
            @Override
            public Void call() {
                if (!(page instanceof Page)) return null;
                BottomSheetTabs.WebTabData tab = tab(((Page) page).viewer);
                BottomSheetTabs tabs = tabs();
                if (tab != null && tabs != null) {
                    tabs.openTab(tab);
                }
                return null;
            }
        }, null);
    }

    /**
     * The Apps tab's Browser tile (B4) and the drawer: Relay's browser on a blank page under the start page (browser v2:
     * «Сейчас идёт», «Избранное», «Недавние»), without the keyboard; the blank start is not a visit. Main thread.
     */
    void openBrowserTile() {
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment == null) {
            return;
        }
        if (fragment.getParentLayout() instanceof ActionBarLayout && ((ActionBarLayout) fragment.getParentLayout()).getSheetFragment() != null) {
            fragment = ((ActionBarLayout) fragment.getParentLayout()).getSheetFragment();
        }
        final ArticleViewer viewer = fragment.createArticleViewer(false);
        viewer.open("about:blank");
        // Browser v2 (docs/relay-browser-v2.md, 1.7): the start page over the blank page, and no keyboard on open (F11);
        // the address bar is one tap away.
        RelayBrowserV2.wantStartPage(viewer);
    }

    // MARK: The round browser button left of the tab bar (rc-4, TABS-F9; iOS RelayAgentBrowserCoordinator.openPersonBrowser)

    /** The person's own browser tabs of this account (minimized; never an agent's page, never a mini app). */
    java.util.List<BottomSheetTabs.WebTabData> personTabs() {
        java.util.List<BottomSheetTabs.WebTabData> out = new ArrayList<BottomSheetTabs.WebTabData>();
        BottomSheetTabs tabs = tabs();
        if (tabs == null) return out;
        for (BottomSheetTabs.WebTabData t : tabs.getTabs(account)) {
            if (t == null || t.articleViewer == null) continue;
            WebView w = webView(t.articleViewer);
            if (w != null && RelayAgentHooks.isAgentPage(w)) continue;
            out.add(t);
        }
        return out;
    }

    /** Tap: where the person left off: the one tab, the tabs view for several, a new start page for none. Main thread. */
    void openFromTabBar() {
        java.util.List<BottomSheetTabs.WebTabData> mine = personTabs();
        BottomSheetTabs tabs = tabs();
        if (mine.size() > 1 && LaunchActivity.instance != null && LaunchActivity.instance.getBottomSheetTabsOverlay() != null) {
            LaunchActivity.instance.getBottomSheetTabsOverlay().openTabsView();
        } else if (mine.size() == 1 && tabs != null) {
            tabs.openTab(mine.get(0));
        } else {
            openBrowserTile();
        }
    }

    /** The menu's «Все вкладки»: Telegram's tabs view (with no tab, a new start page: there is nothing to list). */
    void showAllTabs() {
        if (!tabsShown().isEmpty() && LaunchActivity.instance != null && LaunchActivity.instance.getBottomSheetTabsOverlay() != null) {
            LaunchActivity.instance.getBottomSheetTabsOverlay().openTabsView();
        } else {
            openBrowserTile();
        }
    }

    private java.util.List<BottomSheetTabs.WebTabData> tabsShown() {
        BottomSheetTabs tabs = tabs();
        return tabs != null ? tabs.getTabs(account) : new ArrayList<BottomSheetTabs.WebTabData>();
    }

    /** Opens the address mode once the page has its web view (at most 3 s). */
    private void focusAddress(final ArticleViewer viewer, final int tries) {
        RelayMain.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!viewer.relayOpenAddress() && tries < 30 && shown(viewer)) {
                    focusAddress(viewer, tries + 1);
                }
            }
        }, tries == 0 ? 350 : 100);
    }

    /** Whether the browser shown on top is in address mode now (debug state). */
    Boolean addressFocused() {
        return RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                ArticleViewer v = shownViewer();
                return v != null && v.relayAddressing();
            }
        }, Boolean.FALSE);
    }

    /** Minimizes the browser on top (debug remote: as the person's swipe down does). */
    boolean minimizeShown() {
        Boolean b = RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                ArticleViewer v = shownViewer();
                if (v == null) return false;
                v.sheet.dismiss(true);
                return true;
            }
        }, Boolean.FALSE);
        return b != null && b;
    }

    /**
     * Closes a browser: shown (dismiss), or minimized (its tab goes). {@code frozen} (a stuck page): the recovery ladder
     * of {@link RendererRecovery} runs, and the shared renderer is terminated only as its last rung, only with Relay in
     * front at that moment. In the background the ladder stops before it (review Important 5) and the stuck renderer is
     * remembered: the person's pages share it, so the ladder runs again when Relay is in front (independent review,
     * Important 2: they were left dead with no "This page stopped").
     */
    void closePage(final Page page, final boolean frozen) {
        if (frozen) {
            final WebView[] frozenView = new WebView[1];
            Boolean stuck = RelayMain.call(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    WebView w = webView(page.viewer);
                    ScriptRuntime r = w != null ? ScriptRuntime.of(w) : null;
                    frozenView[0] = w;
                    return r != null && r.isFrozen();
                }
            }, Boolean.FALSE);
            if (stuck != null && stuck) {
                if (RelayMain.isMain()) {
                    // The ladder waits for the probe: never on the main thread.
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            recoverFrozen(page, frozenView[0]);
                        }
                    }, "relay-renderer-recovery").start();
                } else {
                    recoverFrozen(page, frozenView[0]);
                }
                return;
            }
        }
        RelayMain.call(new Callable<Void>() {
            @Override
            public Void call() {
                // The real frozen (independent review): a watched frozen page is closed, never released to the person.
                closeNow(page.viewer, frozen);
                return null;
            }
        }, null);
    }

    /** Relay is in front now (main or any thread): the terminate's gate, asked right before it runs. */
    private static final RendererRecovery.Gate IN_FRONT = new RendererRecovery.Gate() {
        @Override
        public boolean mayTerminate() {
            return !ApplicationLoader.mainInterfacePaused;
        }
    };

    /** A frozen page closed in the background left the shared renderer stuck (Important 2): recovered in front. */
    private static volatile boolean stuckLeft;
    private static volatile boolean recoveringLeft;
    private static volatile int leftRecoveries;
    private static volatile String lastLeftOutcome = "";

    static boolean stuckLeft() {
        return stuckLeft;
    }

    static com.google.gson.JsonObject leftDebug() {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("stuckLeft", stuckLeft);
        o.addProperty("recovering", recoveringLeft);
        o.addProperty("recoveries", leftRecoveries);
        o.addProperty("lastOutcome", lastLeftOutcome);
        return o;
    }

    /**
     * RelayAgentCoordinator.onForeground: a renderer left stuck in the background is probed again; still stuck, it is
     * terminated (Relay is in front) and the person's pages that shared it show "This page stopped — Reload".
     */
    void recoverLeftStuck() {
        if (!stuckLeft || recoveringLeft) return;
        recoveringLeft = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    recoverFrozen(null, null);
                } finally {
                    recoveringLeft = false;
                }
            }
        }, "relay-renderer-recovery-front").start();
    }

    /** Main thread: the plain close (no renderer work). */
    private void closeNow(ArticleViewer v, boolean frozen) {
        RelayAgentStage.Entry agent = RelayAgentStage.entryOf(v);
        if (agent != null) {
            // An agent's page: the bot's close while the person watches leaves it to them (iOS review #8). Either way
            // the whole stack goes (a popup's opener too, iOS review #2): nothing staged is left running.
            if (!frozen && agent.placement == RelayAgentStage.Placement.WATCHED && !agent.unwatching) {
                RelayAgentStage.release(agent);
            } else {
                RelayAgentStage.closeStack(agent);
            }
        } else if (shown(v)) {
            v.sheet.dismiss(false);
        } else {
            BottomSheetTabs tabs = tabs();
            if (tabs == null || !tabs.tryRemoveTabWith(v)) {
                if (v.sheet != null) v.sheet.dismissInstant();
            }
        }
    }

    /**
     * The ladder for a frozen browser page (off the main thread); {@code page} null: only the probe and the terminate,
     * for a renderer left stuck in the background.
     */
    private void recoverFrozen(final Page page, final WebView frozen) {
        final android.content.Context context = frozen != null ? frozen.getContext() : ApplicationLoader.applicationContext;
        RendererRecovery.Report report = RendererRecovery.recover(new RendererRecovery.Main() {
            @Override
            public void run(final Runnable r) {
                RelayMain.call(new Callable<Void>() {
                    @Override
                    public Void call() {
                        r.run();
                        return null;
                    }
                }, null, 5_000);
            }
        }, frozen, page == null ? null : new Runnable() {
            @Override
            public void run() {
                closeNow(page.viewer, true);
            }
        }, new RendererRecovery.ProbeFactory() {
            @Override
            public WebView create() {
                // The browsers' profile: the default one (BWVC's pages use the default CookieManager). On the stage
                // (attached, unseen): a WebView never attached starts no renderer.
                android.app.Activity activity = LaunchActivity.instance;
                WebView w = new WebView(activity != null ? activity : context);
                org.relaychat.agent.android.stage.StageHolder holder = RelayAgentStage.holder();
                if (holder != null) holder.add(w);
                return w;
            }
        }, IN_FRONT, new Runnable() {
            @Override
            public void run() {
                RelayAgentHooks.agentTerminating();
            }
        });
        if (page == null) {
            leftRecoveries++;
            lastLeftOutcome = report.outcome;
        }
        // Still stuck and not terminated because Relay is not in front: again at the next onForeground.
        stuckLeft = report.stuckLeft;
        if (report.stuckLeft) android.util.Log.w("RelayAgent", "the shared renderer is left stuck (Relay in the background): recovered when Relay is in front");
        if (report.terminated) {
            // Every browser shared the renderer (§4.10): a minimized one is not told while detached. Its page shows
            // "This page stopped — Reload" when the person opens it again, as a shown one does at once.
            RelayMain.postDelayed(new Runnable() {
                @Override
                public void run() {
                    markDeadPagesStopped();
                }
            }, 500);
        }
    }

    /** Main thread: the person's browsers (shown and minimized) whose WebView lost its renderer get the stopped view. */
    void markDeadPagesStopped() {
        ArrayList<ArticleViewer> viewers = new ArrayList<ArticleViewer>(ArticleViewer.activeSheets);
        BottomSheetTabs tabs = tabs();
        if (tabs != null) {
            for (BottomSheetTabs.WebTabData t : tabs.getTabs(account)) {
                if (t.articleViewer != null && !viewers.contains(t.articleViewer)) viewers.add(t.articleViewer);
            }
        }
        int n = RelayPageStopped.sweep(viewers, "Relay ended its web process to recover from an agent's page that stopped responding.");
        if (n > 0) android.util.Log.w("RelayAgent", n + " of the person's pages show \"This page stopped\" after the terminate");
    }

    @Override
    public String pendingHttpAuth(final AgentHost.BrowserPage page) {
        if (!(page instanceof Page)) return null;
        return RelayMain.call(new Callable<String>() {
            @Override
            public String call() {
                return RelayHttpAuth.pending(webView(((Page) page).viewer));
            }
        }, null);
    }

    /** The account's browsing context (set by the coordinator). */
    volatile RelayBrowsing browsing;

    @Override
    public AgentResult pageText(AgentCommand command) {
        RelayBrowsing b = browsing;
        return b != null ? b.pageText(command) : null;
    }

    /** Minimized pages a page_text read resumed (counted; the session's own resume is {@link #resumed}). */
    private final WeakHashMap<ArticleViewer, Integer> readers = new WeakHashMap<ArticleViewer, Integer>();

    /**
     * A page_text read on a minimized page that did not answer (§8.3): resumed in the 1 px holder while {@code on},
     * as while a bot drives it; left alone when the session already resumed it.
     */
    void readerResume(final Page page, final boolean on) {
        RelayMain.call(new Callable<Void>() {
            @Override
            public Void call() {
                ArticleViewer v = page.viewer;
                if (v.pages == null || v.pages[0] == null) return null;
                Integer n = readers.get(v);
                if (on) {
                    readers.put(v, n == null ? 1 : n + 1);
                    if (n == null && !resumed.containsKey(v) && !shown(v) && tab(v) != null) {
                        attachToHolder(v);
                        v.pages[0].resume();
                    }
                } else if (n != null) {
                    if (n > 1) {
                        readers.put(v, n - 1);
                    } else {
                        readers.remove(v);
                        if (!resumed.containsKey(v)) {
                            detachFromHolder(v);
                            if (!shown(v)) v.pages[0].pause();
                        }
                    }
                }
                return null;
            }
        }, null);
    }

    /** The 1 px holder a minimized browser's window view is attached to while a bot drives it (§8.3). */
    private android.widget.FrameLayout holder;

    @Override
    public void driving(final AgentHost.BrowserPage page, final boolean driving) {
        RelayMain.call(new Callable<Void>() {
            @Override
            public Void call() {
                if (!(page instanceof Page)) return null; // a bot app's screen is on the stack, never paused
                ArticleViewer v = ((Page) page).viewer;
                if (v.pages == null || v.pages[0] == null) return null;
                if (driving && !shown(v) && tab(v) != null) {
                    // §8.3, measured: a minimized browser is detached and paused (3 timer ticks and 1 frame in 2 s
                    // instead of 200 and 121); resuming alone does not help while it is detached. So its window view
                    // goes into a 1 px holder in the activity (attached, invisible, no touches) and the page resumes.
                    attachToHolder(v);
                    v.pages[0].resume();
                    resumed.put(v, Boolean.TRUE);
                } else if (!driving && resumed.remove(v) != null && !readers.containsKey(v)) {
                    detachFromHolder(v);
                    if (!shown(v)) v.pages[0].pause();
                }
                return null;
            }
        }, null);
    }

    private void attachToHolder(ArticleViewer v) {
        if (v.sheet == null || v.sheet.windowView == null || v.sheet.windowView.getParent() != null || LaunchActivity.instance == null) {
            return;
        }
        android.view.ViewGroup content = LaunchActivity.instance.findViewById(android.R.id.content);
        if (content == null) return;
        if (holder == null || holder.getParent() != content) {
            org.telegram.messenger.AndroidUtilities.removeFromParent(holder);
            holder = new android.widget.FrameLayout(content.getContext());
            holder.setAlpha(0.01f);
            holder.setClipChildren(true);
            holder.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            holder.setFocusable(false);
            content.addView(holder, new android.widget.FrameLayout.LayoutParams(1, 1));
        }
        int w = Math.max(1, content.getWidth()), h = Math.max(1, content.getHeight());
        holder.addView(v.sheet.windowView, new android.widget.FrameLayout.LayoutParams(w, h));
    }

    private void detachFromHolder(ArticleViewer v) {
        if (holder != null && v.sheet != null && v.sheet.windowView != null && v.sheet.windowView.getParent() == holder) {
            holder.removeView(v.sheet.windowView);
        }
    }

    /** The activity went (§8.4): no view of it is kept. */
    void forgetViews() {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                if (holder != null) {
                    holder.removeAllViews();
                    org.telegram.messenger.AndroidUtilities.removeFromParent(holder);
                }
                holder = null;
                resumed.clear();
                readers.clear();
            }
        });
    }

    /** Whether a minimized browser is in the holder now (debug state). */
    boolean inHolder() {
        Boolean b = RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                return holder != null && holder.getChildCount() > 0;
            }
        }, Boolean.FALSE);
        return b != null && b;
    }

    @Override
    public String hosting(final AgentHost.BrowserPage page) {
        return RelayMain.call(new Callable<String>() {
            @Override
            public String call() {
                if (page == null) return "none";
                if (page instanceof RelayAppScreen.AgentPage) return "app";
                if (page instanceof RelayAppCard.AgentPage) return "app-card";
                ArticleViewer v = ((Page) page).viewer;
                RelayAgentStage.Entry agent = RelayAgentStage.entryOf(v);
                if (agent != null) {
                    if (agent.placement != RelayAgentStage.Placement.WATCHED) return agent.placementName();
                    return v.sheet.dialog != null ? "watched-dialog" : "watched-activity";
                }
                if (shown(v)) return v.sheet.dialog != null ? "dialog" : "activity";
                if (tab(v) != null) return "minimized";
                return ArticleViewer.activeSheets.contains(v) ? "attached-hidden" : "closed";
            }
        }, "unknown");
    }

    // MARK: Offscreen (docs/relay/AGENT-OFFSCREEN.md §4.2; any thread but main)

    @Override
    public AgentHost.BrowserPage agentPage() {
        return RelayMain.call(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                RelayAgentStage.Entry e = RelayAgentStage.top(account);
                return e != null ? new Page(e.viewer) : null;
            }
        }, null);
    }

    @Override
    public AgentHost.BrowserPage openAgentPage(final String url) {
        return RelayMain.call(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                ArticleViewer v = RelayAgentStage.open(account, url);
                return v != null ? new Page(v) : null;
            }
        }, null);
    }

    @Override
    public AgentHost.BrowserPage agentPage(final String task) {
        return RelayMain.call(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                RelayAgentStage.Entry e = RelayAgentStage.top(account, task);
                return e != null ? new Page(e.viewer) : null;
            }
        }, null);
    }

    @Override
    public AgentHost.BrowserPage openAgentPage(final String task, final String url) {
        return RelayMain.call(new Callable<AgentHost.BrowserPage>() {
            @Override
            public AgentHost.BrowserPage call() {
                ArticleViewer v = RelayAgentStage.open(account, task, url);
                return v != null ? new Page(v) : null;
            }
        }, null);
    }

    @Override
    public void throttle(final AgentHost.BrowserPage page, final boolean on) {
        if (!(page instanceof Page)) return;
        RelayMain.call(new Callable<Void>() {
            @Override
            public Void call() {
                RelayAgentStage.throttle(RelayAgentStage.entryOf(((Page) page).viewer), on);
                return null;
            }
        }, null);
    }

    @Override
    public String placement(final AgentHost.BrowserPage page) {
        if (!(page instanceof Page)) return null;
        return RelayMain.call(new Callable<String>() {
            @Override
            public String call() {
                RelayAgentStage.Entry e = RelayAgentStage.entryOf(((Page) page).viewer);
                if (e != null) return e.placementName();
                // An agent's page that closed (its viewer still says so until it is released).
                return ((Page) page).viewer.relayAgent >= 0 ? "closed" : null;
            }
        }, null);
    }

    @Override
    public boolean inTransit(final AgentHost.BrowserPage page) {
        if (!(page instanceof Page)) return false;
        Boolean b = RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                RelayAgentStage.Entry e = RelayAgentStage.entryOf(((Page) page).viewer);
                return e != null && RelayAgentStage.inTransit(e);
            }
        }, Boolean.FALSE);
        return b != null && b;
    }

    @Override
    public void watch(final AgentHost.BrowserPage page) {
        if (!(page instanceof Page)) return;
        RelayMain.call(new Callable<Void>() {
            @Override
            public Void call() {
                RelayAgentStage.watch(RelayAgentStage.entryOf(((Page) page).viewer));
                return null;
            }
        }, null);
    }

    @Override
    public void unwatch(final AgentHost.BrowserPage page) {
        if (!(page instanceof Page)) return;
        RelayMain.call(new Callable<Void>() {
            @Override
            public Void call() {
                RelayAgentStage.unwatch(RelayAgentStage.entryOf(((Page) page).viewer));
                return null;
            }
        }, null);
    }

    @Override
    public void releaseAgentPage(final AgentHost.BrowserPage page) {
        if (!(page instanceof Page)) return;
        final Runnable release = new Runnable() {
            @Override
            public void run() {
                RelayMain.post(new Runnable() {
                    @Override
                    public void run() {
                        RelayAgentStage.release(RelayAgentStage.entryOf(((Page) page).viewer));
                    }
                });
            }
        };
        // Relay: a page the cloud hand-off follows sends its last state before it goes.
        if (RelayCloudHandoff.closeAfterFlush(account, ((Page) page).viewer, release)) return;
        release.run();
    }

    @Override
    public void personFocus(final AgentHost.BrowserPage page, final boolean on) {
        if (!(page instanceof Page)) return;
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                RelayAgentStage.personFocus(((Page) page).viewer, on);
            }
        });
    }

    @Override
    public String personLiveUrl() {
        return RelayMain.call(new Callable<String>() {
            @Override
            public String call() {
                ArticleViewer v = shownViewer();
                if (v != null && RelayAgentStage.entryOf(v) != null) v = null;
                if (v == null) v = minimizedViewer();
                WebView w = webView(v);
                return w != null ? w.getUrl() : null;
            }
        }, null);
    }

    /** rc-3 BROW-073: the person's finger is on the page's sheet, or it settles (volatile reads, any thread). */
    @Override
    public boolean personGesture(AgentHost.BrowserPage page) {
        return page instanceof Page && ((Page) page).viewer.relayPersonGesture();
    }

    /**
     * Cloud-first's page report: the address of the person's own browser page that is actually on screen now (the top
     * browser, shown, not minimized, not under another window or screen, not an agent's page), or null. A minimized or
     * background own page does not count: it would keep its site off the cloud for every new task. Not on the main thread.
     */
    String personShownUrl() {
        return RelayMain.call(new Callable<String>() {
            @Override
            public String call() {
                if (ApplicationLoader.mainInterfacePaused || LaunchActivity.instance == null) return null;
                ArticleViewer v = shownViewer();
                // A minimized browser is no shown sheet (its tab only).
                if (v == null || RelayAgentStage.entryOf(v) != null || (v.sheet != null && !shown(v))) return null;
                WebView w = webView(v);
                if (w == null || w instanceof RelayAgentWebView && !((RelayAgentWebView) w).isPersonsPage()) return null;
                // On screen: attached, visible up its hierarchy, its window focused (no chat or dialog over it).
                if (!w.isShown() || w.getWindowToken() == null || !w.hasWindowFocus()) return null;
                String url = w.getUrl();
                return url == null || url.startsWith("about:") ? null : url;
            }
        }, null, 2_000);
    }

    // MARK: ScriptRuntime.Host (main thread)

    @Override
    public Window windowFor(View view) {
        for (ArticleViewer v : ArticleViewer.activeSheets) {
            if (webView(v) == view && v.sheet != null && v.sheet.dialog != null) {
                return v.sheet.dialog.getWindow();
            }
        }
        return LaunchActivity.instance != null ? LaunchActivity.instance.getWindow() : null;
    }

    @Override
    public View[] overlays() {
        View bar = RelayAgentUi.currentBar();
        return bar != null ? new View[]{bar} : new View[0];
    }

    /** Browsers shown now (debug state; iOS browsersOnStack). */
    int shownCount() {
        Integer n = RelayMain.call(new Callable<Integer>() {
            @Override
            public Integer call() {
                int count = 0;
                for (ArticleViewer v : ArticleViewer.activeSheets) if (shown(v)) count++;
                return count;
            }
        }, 0);
        return n != null ? n : 0;
    }

    /** The minimized browsers of this account, newest last (debug state). */
    int minimizedCount() {
        Integer n = RelayMain.call(new Callable<Integer>() {
            @Override
            public Integer call() {
                BottomSheetTabs tabs = tabs();
                int count = 0;
                if (tabs != null) {
                    for (BottomSheetTabs.WebTabData t : tabs.getTabs(account)) if (t.articleViewer != null) count++;
                }
                return count;
            }
        }, 0);
        return n != null ? n : 0;
    }
}
