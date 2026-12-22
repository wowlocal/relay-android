package org.telegram.relay.agent;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.RectF;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.AppCapsule;
import org.relaychat.agent.android.apps.AppCard;
import org.relaychat.agent.android.apps.AppMorph;
import org.relaychat.agent.android.apps.AppWebPage;
import org.relaychat.agent.android.page.ScriptRuntime;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.page.PageRuntime;
import org.relaychat.agent.session.AgentHost;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.LaunchActivity;

import java.lang.ref.WeakReference;
import java.util.concurrent.Callable;

/**
 * An app expanded in place on the Apps tab (docs relay-apps-layout.md; iOS {@code RelayAppCardView} + the card's
 * {@code RelayAppView}): the tab's {@link AppCard} overlay showing the app's ordinary page (the same {@link AppWebPage}
 * a screen shows, made at the card's size: the touch-down's prewarmed page when there is one) and its capsule (⋯ and ⤢
 * Full Screen). The card counts as the app being open: data events and new heads reach its page, the agent sees it
 * ({@link AgentPage}), the browsing context records the app. ⤢ (or a swipe up on the grabber, or the agent's
 * {@code app_open}) moves the same page, without a reload, into an {@link RelayAppScreen} with the existing morph from
 * the card's rect; its way back later lands on the tile. Main thread.
 */
final class RelayAppCard implements AppCard.Host {
    /**
     * Where a card is hosted (nav, docs relay-nav-activity-hub.md §4.2): the Apps tab (over its tile) or a chat (over
     * the composer, from the Apps pill, {@link RelayChatAppCard}). The card asks it for its tile, the bars and the way
     * back.
     */
    interface Owner {
        /** A link of the card's app is about to open: the browser over the card is no reason to close it or what is under it. */
        default void linkOpening() {
        }

        BaseFragment fragment();

        AppMorph.Source tileSource(GridItem item, boolean landing);

        void setMorphHidden(GridItem item, boolean hidden);

        int[] cardBars();

        void captureRect(RectF r, RelayAppsTab.PictureCallback then);

        /** The host is on screen (a morph can land on it). */
        boolean hostShown();

        void cardGone(RelayAppCard c);

        /** The card starts its way back to the tile (its landing follows in the close's duration). */
        default void cardClosing(RelayAppCard c) {
        }
    }

    /** The Apps tab as a card's owner (its package-private API). */
    private static final class TabOwner implements Owner {
        final RelayAppsTab tab;

        TabOwner(RelayAppsTab tab) {
            this.tab = tab;
        }

        @Override
        public BaseFragment fragment() {
            return tab;
        }

        @Override
        public AppMorph.Source tileSource(GridItem item, boolean landing) {
            return tab.tileSource(item, landing);
        }

        @Override
        public void setMorphHidden(GridItem item, boolean hidden) {
            tab.setMorphHidden(item, hidden);
        }

        @Override
        public int[] cardBars() {
            return tab.cardBars();
        }

        @Override
        public void captureRect(RectF r, RelayAppsTab.PictureCallback then) {
            tab.captureRect(r, then);
        }

        @Override
        public boolean hostShown() {
            return tab.isTabShown();
        }

        @Override
        public void cardGone(RelayAppCard c) {
            tab.cardGone(c);
        }
    }

    /** The Apps tab hosting this card, or null (a chat's card). */
    final RelayAppsTab tab;
    final Owner owner;
    final RelayApps apps;
    final GridItem item;
    final String appId;
    final String path;
    final AgentPage agentPage = new AgentPage();
    private final AppMorph.Source source;
    private AppCard view;
    private AppWebPage page;
    private FrameLayout webContainer;
    private AppCapsule capsule;
    private RelayAppScreen.PageHost forward;
    private boolean dark;
    /** Collapsed, or handed to the full screen: the card no longer owns the page. */
    private boolean gone;
    private boolean fullScreenPending;

    RelayAppCard(RelayAppsTab tab, RelayApps apps, GridItem item, String path, AppMorph.Source source) {
        this(ownerOf(tab), tab, apps, item, path, source);
    }

    /**
     * The tab's one owner (kept by the tab): the morph and the hand-off hold their owner only weakly, so a throwaway
     * owner would be gone before the way back from full screen looks for the tile.
     */
    static Owner ownerOf(RelayAppsTab tab) {
        if (!(tab.cardOwner instanceof TabOwner) || ((TabOwner) tab.cardOwner).tab != tab) tab.cardOwner = new TabOwner(tab);
        return (Owner) tab.cardOwner;
    }

    /** A card hosted elsewhere (a chat, nav §4.2). */
    RelayAppCard(Owner owner, RelayApps apps, GridItem item, String path, AppMorph.Source source) {
        this(owner, null, apps, item, path, source);
    }

    private RelayAppCard(Owner owner, RelayAppsTab tab, RelayApps apps, GridItem item, String path, AppMorph.Source source) {
        this.owner = owner;
        this.tab = tab;
        this.apps = apps;
        this.item = item;
        this.appId = item.app;
        this.path = path;
        this.source = source;
    }

    AppCard view() {
        return view;
    }

    AppWebPage page() {
        return page;
    }

    FrameLayout webContainer() {
        return webContainer;
    }

    AppCapsule capsule() {
        return capsule;
    }

    /** On its way to full screen (⤢ pending, or the page handed to a screen whose morph has not landed yet). */
    boolean isHandingOff() {
        return fullScreenPending || (gone && view == null);
    }

    /** Up and still the page's owner (not collapsing, not gone full screen). */
    boolean isOpen() {
        return !gone && view != null && !AppCard.CLOSED.equals(view.state()) && !AppCard.CLOSING.equals(view.state());
    }

    /** Builds the card over {@code container} (the tab's content) and starts it on the tile. */
    void start(ViewGroup container) {
        Context context = container.getContext();
        dark = Theme.isCurrentThemeDark();
        view = new AppCard(context, source, this);
        AppWebPage.Host host = new AppWebPage.Host() {
            @Override
            public void openExternal(final String url) {
                RelayMain.post(new Runnable() {
                    @Override
                    public void run() {
                        // By its relay-open marker (relay.openLink's mode): Relay's in-app browser by default. Never
                        // dropped: without the owner's activity, over the main screen.
                        owner.linkOpening();
                        org.telegram.relay.ui.RelayWidgetLinks.open(owner.fragment().getParentActivity(), url);
                    }
                });
            }

            @Override
            public void onLinkNotOpened(String url, org.relaychat.agent.links.LinkTapRule.Verdict why) {
                apps.logLinkNotOpened(appId, url, why);
            }

            @Override
            public void onLoad(AppWebPage.LoadReport report) {
                apps.sync.noteFromHost("loaded " + appId + " (card) " + report.version + " in " + report.durationMs() + " ms, " + report.errors.size() + " errors");
                RelayMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (view != null && !gone) view.pageLoaded();
                    }
                });
            }

            @Override
            public void onWebViewReplaced(android.webkit.WebView replacement) {
                apps.sync.noteFromHost("renderer gone: " + appId + " (card) reloads in a new web view");
            }
        };
        RelayApps.Prewarmed warm = apps.takePrewarmed(appId, path);
        if (warm != null) {
            page = warm.page;
            forward = warm.host;
            forward.target = host;
            AndroidUtilities.removeFromParent(page.webView());
        } else {
            forward = new RelayAppScreen.PageHost();
            forward.target = host;
            page = AppWebPage.create(context, appId, RelayApps.safe(apps.userId), apps.source(), dark, AppWebPage.Purpose.SHOW, forward);
            if (path != null) page.setStartPath(path);
        }
        page.setNativeHandler(apps.nativeHandler);
        page.setPresentation("card");
        webContainer = new FrameLayout(context);
        view.content.addView(webContainer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webContainer.addView(page.webView(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        capsule = new AppCapsule(context, new AppCapsule.Listener() {
            @Override
            public void onMore(View anchor) {
                showMenu();
            }

            @Override
            public void onClose() {
                // ⤢ in the card.
                goFullScreen();
            }
        });
        capsule.setDark(dark);
        capsule.setCard(true);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(capsule.widthPx(), capsule.heightPx(), Gravity.TOP | Gravity.RIGHT);
        lp.topMargin = AndroidUtilities.dp(10);
        lp.rightMargin = AndroidUtilities.dp(10);
        view.content.addView(capsule, lp);
        container.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        apps.cardOpened(this);
        if (warm == null) {
            page.load();
        } else if (page.loads() > 0) {
            view.pageLoaded();
        }
        view.begin();
    }

    void showMenu() {
        if (capsule == null || gone) return;
        org.telegram.ui.Components.ItemOptions menu = RelayAppScreen.appMenu(owner.fragment(), capsule, apps, appId, RelayAppScreen.menuTitle(apps, appId, page),
                new Runnable() {
                    @Override
                    public void run() {
                        if (page != null && !gone) page.reloadToHead();
                    }
                }, new Runnable() {
                    @Override
                    public void run() {
                        collapseNow();
                    }
                });
        RelayAppScreen.shownMenu = menu;
        menu.show();
    }

    void collapse() {
        if (view != null) view.collapse();
    }

    void collapseNow() {
        if (view != null) view.collapseNow();
    }

    void headChanged() {
        if (page != null && !gone) page.headChanged();
    }

    void dataChanged() {
        if (page != null && !gone) page.dataChanged();
    }

    // MARK: AppCard.Host

    @Override
    public AppMorph.Source tile(boolean landing) {
        // landing: asked once, as the close starts (AppCard.startClose).
        if (landing) owner.cardClosing(this);
        return owner.tileSource(item, landing);
    }

    @Override
    public void setTileHidden(boolean hidden) {
        owner.setMorphHidden(item, hidden);
    }

    @Override
    public int[] bars() {
        return owner.cardBars();
    }

    @Override
    public float sideInset() {
        return AndroidUtilities.dp(20);
    }

    @Override
    public Double cardHeight() {
        return apps.sync.cardHeight(appId);
    }

    @Override
    public boolean pageOverscrolledTop(long sinceUptimeMs) {
        return page != null && !page.isDestroyed() && page.overscrolledTopSince(sinceUptimeMs);
    }

    @Override
    public boolean pageCannotScroll() {
        if (page == null || page.isDestroyed()) return false;
        android.webkit.WebView w = page.webView();
        return !w.canScrollVertically(-1) && !w.canScrollVertically(1);
    }

    @Override
    public void fullScreen() {
        goFullScreen();
    }

    @Override
    public void collapsed() {
        if (gone) return;
        gone = true;
        apps.cardClosed(this);
        if (page != null) page.destroy();
        owner.cardGone(this);
    }

    @Override
    public boolean isDark() {
        return dark;
    }

    @Override
    public void animating(boolean on) {
        // No picture renders while the card flies (pass 7: re-renders during the flight made it stutter).
        if (apps != null && apps.widgets != null) apps.widgets.holdRenders("card", on);
    }

    // MARK: Full screen

    /**
     * ⤢, a swipe up on the grabber's band, the agent's app_open: the same page (no reload) goes full screen with the
     * existing morph, from the card's rect and picture; its way back lands on the tile. An open on its way is finished
     * first; a card that is closing does not go. True when it is on its way.
     */
    boolean goFullScreen() {
        if (gone || view == null || fullScreenPending) return fullScreenPending;
        if (!view.isLaidOut() && AppCard.WAITING.equals(view.state())) {
            // Not laid out yet (begin waits for the overlay's size): again on the next frame.
            fullScreenPending = true;
            view.post(new Runnable() {
                @Override
                public void run() {
                    fullScreenPending = false;
                    goFullScreen();
                }
            });
            return true;
        }
        if (!view.snapOpen()) return false;
        fullScreenPending = true;
        final RectF rect = view.restInWindow();
        owner.captureRect(rect, new RelayAppsTab.PictureCallback() {
            @Override
            public void done(Bitmap picture) {
                handOff(rect, picture);
            }
        });
        return true;
    }

    private void handOff(RectF rect, Bitmap picture) {
        fullScreenPending = false;
        if (gone || view == null || !view.beginFullScreen(picture)) return;
        gone = true;
        final AppCard card = view;
        // The page leaves the card: the screen takes it as a prewarmed page (loaded: no reload). The app stays open the
        // whole time (its kept relay.browse pages, the browsing context): the card is only let go once the screen has it.
        page.setPresentation("screen");
        AndroidUtilities.removeFromParent(page.webView());
        final AppMorph morph = owner.hostShown() && card.isAttachedToWindow() ? cardMorph(owner, item, new AppMorph.Source(rect, picture, AndroidUtilities.dp(28)), card, this) : null;
        apps.handOff(new RelayApps.Prewarmed(appId, path, page, forward));
        RelayAppScreen screen = apps.open(appId, path, morph);
        if (screen == null) {
            // The stack refused it: the card is the page's again.
            RelayApps.Prewarmed back = apps.takePrewarmed(appId, path);
            if (back != null) {
                gone = false;
                page.setPresentation("card");
                webContainer.addView(page.webView(), 0, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                card.cancelFullScreen();
                return;
            }
            // The page is gone too: the card really goes (the app is closed).
            apps.cardClosed(this);
            card.finishFullScreen();
            owner.setMorphHidden(item, false);
            owner.cardGone(this);
            return;
        }
        // The screen has the page and counts as the app open: the card lets go without closing the app.
        apps.cardHandedOff(this);
        if (morph == null) {
            card.finishFullScreen();
            owner.setMorphHidden(item, false);
            owner.cardGone(this);
            view = null;
            capsule = null;
            return;
        }
        // A screen whose morph never starts (its transition did not run): the card does not stay over the tab. A morph
        // that has started removes it itself when it lands (onOpened).
        final WeakReference<Owner> weakTab = new WeakReference<Owner>(owner);
        final WeakReference<RelayAppCard> weakOwner = new WeakReference<RelayAppCard>(this);
        final WeakReference<AppMorph> weakMorph = new WeakReference<AppMorph>(morph);
        final GridItem it = item;
        card.postDelayed(new Runnable() {
            @Override
            public void run() {
                AppMorph m = weakMorph.get();
                if (card.getParent() == null || (m != null && m.hasMark("morph_start"))) return;
                card.finishFullScreen();
                Owner t = weakTab.get();
                RelayAppCard o = weakOwner.get();
                if (t != null) {
                    t.setMorphHidden(it, false);
                    if (o != null) t.cardGone(o);
                }
            }
        }, 2_500);
        view = null;
        capsule = null;
    }

    /**
     * The morph of a card going full screen: it starts from the card's rect and picture, and its way back (much later)
     * lands on the tile. It holds the tab, the card and its owner weakly, never the card's page or views.
     */
    private static AppMorph cardMorph(Owner tab, final GridItem item, final AppMorph.Source from, AppCard card, RelayAppCard owner) {
        final WeakReference<Owner> weakTab = new WeakReference<Owner>(tab);
        final WeakReference<AppCard> weakCard = new WeakReference<AppCard>(card);
        final WeakReference<RelayAppCard> weakOwner = new WeakReference<RelayAppCard>(owner);
        AppMorph morph = new AppMorph(from, new AppMorph.Tile() {
            @Override
            public AppMorph.Source current(boolean landing) {
                Owner t = weakTab.get();
                // The open starts from the card's rect; the way back goes to the tile.
                return !landing ? from : t != null ? t.tileSource(item, true) : null;
            }

            @Override
            public void setHidden(boolean hidden) {
                AppCard c = weakCard.get();
                if (hidden && c != null) c.dropHandoff();
                Owner t = weakTab.get();
                if (t != null) t.setMorphHidden(item, hidden);
            }

            @Override
            public JsonObject debug() {
                Owner t = weakTab.get();
                return t instanceof TabOwner ? ((TabOwner) t).tab.tileDebug(item) : new JsonObject();
            }
        });
        morph.onOpened = new Runnable() {
            @Override
            public void run() {
                AppCard c = weakCard.get();
                if (c != null) c.finishFullScreen();
                Owner t = weakTab.get();
                RelayAppCard o = weakOwner.get();
                if (t != null && o != null) t.cardGone(o);
            }
        };
        return morph;
    }

    // MARK: The agent's page

    /** The card as the agent's page (compared by card). */
    final class AgentPage implements AgentHost.AppPage {
        @Override
        public PageRuntime runtime() {
            return RelayMain.call(new Callable<PageRuntime>() {
                @Override
                public PageRuntime call() {
                    return page != null && !page.isDestroyed() && !gone ? ScriptRuntime.of(page.webView()) : null;
                }
            }, null);
        }

        @Override
        public String appId() {
            return appId;
        }

        @Override
        public String appBotUserId() {
            AppSummary app = apps.sync.app(appId);
            return app != null ? app.botUserId : "";
        }

        @Override
        public boolean isAlive() {
            Boolean b = RelayMain.call(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return isOpen();
                }
            }, Boolean.FALSE);
            return b != null && b;
        }

        @Override
        public void close(boolean frozen) {
            RelayMain.post(new Runnable() {
                @Override
                public void run() {
                    collapseNow();
                }
            });
        }

        @Override
        public JsonObject loadReport(String version, long timeoutMs) {
            AppWebPage p = page;
            if (p == null) {
                JsonObject o = new JsonObject();
                o.addProperty("open", true);
                o.addProperty("app", appId);
                o.addProperty("reloaded", false);
                o.addProperty("detail", "the app's card has no web view");
                return o;
            }
            return p.loadReport(version, timeoutMs);
        }

        RelayAppCard card() {
            return RelayAppCard.this;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof AgentPage && ((AgentPage) other).card() == RelayAppCard.this;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(RelayAppCard.this);
        }
    }

    /** The account's card that is the top of what the person sees (the Apps tab in front, no screen over it), or null. */
    static RelayAppCard top(int account) {
        RelayAppCard chat = RelayChatAppCard.topCard(account); // nav: a card over a chat (the Apps pill)
        if (chat != null) return chat;
        RelayAppCard drawer = RelayAppsDrawer.topCard(account); // the Apps drawer's card
        if (drawer != null) return drawer;
        RelayAppsTab t = RelayAppsTab.visible;
        if (t == null || !t.isTabShown() || t.getCurrentAccount() != account) return null;
        RelayAppCard card = t.card();
        if (card == null || !card.isOpen()) return null;
        return LaunchActivity.getSafeLastFragment() instanceof org.telegram.ui.MainTabsActivity ? card : null;
    }

    JsonObject debugState() {
        JsonObject o = view != null ? view.debugState() : new JsonObject();
        o.addProperty("item", item.debugName());
        o.addProperty("app", appId);
        o.addProperty("path", path != null ? path : "");
        o.addProperty("presentation", page != null ? page.presentation() : "");
        o.addProperty("gone", gone);
        if (page != null && !page.isDestroyed()) {
            o.addProperty("loads", page.loads());
            String url = page.webView().getUrl();
            o.addProperty("url", url != null ? url : "");
            o.addProperty("pageWidth", page.webView().getWidth());
            o.addProperty("pageHeight", page.webView().getHeight());
        }
        if (capsule != null && capsule.isAttachedToWindow()) {
            o.add("fullScreenRect", rect(capsule.closeRect()));
            o.add("moreRect", rect(capsule.moreRect()));
        }
        return o;
    }

    private static com.google.gson.JsonArray rect(android.graphics.Rect r) {
        com.google.gson.JsonArray a = new com.google.gson.JsonArray();
        a.add(r.left);
        a.add(r.top);
        a.add(r.width());
        a.add(r.height());
        return a;
    }
}
