package org.telegram.relay.agent;

import android.content.Context;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.AppCapsule;
import org.relaychat.agent.android.apps.AppMorph;
import org.relaychat.agent.android.apps.AppWebPage;
import org.relaychat.agent.android.page.ScriptRuntime;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.page.PageRuntime;
import org.relaychat.agent.session.AgentHost;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ItemOptions;

import java.util.concurrent.Callable;

/**
 * A bot app on the main stack (docs/relay/AGENT-BROWSER.md §5 B4; iOS {@code RelayAppScreen} / {@code RelayAppView}):
 * the app's web view under the status bar, full width and height, with the capsule in the top-right corner (⋯: Ask
 * <bot>, Reload, Reset Data, Delete App, the version and the data's age as the menu's title; ✕ closes). A fragment, so
 * the agent's coordinator sees it as the top page: the browser tools act on it, the cover goes over its web view while a
 * command runs, and it records itself as the app used last (browsing context).
 */
public final class RelayAppScreen extends BaseFragment {
    final int accountIndex;
    final String appId;
    final AgentPage agentPage = new AgentPage();
    /** The route a widget opens (its {@code open}), or null for the app's root. */
    final String startPath;
    /** The morph out of the tile the person tapped (null: the stack's own transition). */
    private final AppMorph morph;
    private AppMorph.Stage stage;
    private AppWebPage page;
    private FrameLayout webContainer;
    private AppCapsule capsule;
    private boolean dark;
    private volatile boolean open;
    private ItemOptions menu;
    /** The confirmation on screen (debug remote: its buttons). */
    static volatile AlertDialog confirm;
    static volatile ItemOptions shownMenu;

    RelayAppScreen(int account, String appId) {
        this(account, appId, null, null);
    }

    RelayAppScreen(int account, String appId, String startPath, AppMorph morph) {
        this.accountIndex = account;
        this.appId = appId;
        this.startPath = startPath;
        this.morph = morph;
    }

    /** The page's host, forwarding to the screen that shows it (a prewarmed page is made before its screen). */
    static final class PageHost implements AppWebPage.Host {
        volatile AppWebPage.Host target;

        @Override
        public void openExternal(String url) {
            AppWebPage.Host t = target;
            if (t != null) t.openExternal(url);
        }

        @Override
        public void onLoad(AppWebPage.LoadReport report) {
            AppWebPage.Host t = target;
            if (t != null) t.onLoad(report);
        }

        @Override
        public void onWebViewReplaced(android.webkit.WebView replacement) {
            AppWebPage.Host t = target;
            if (t != null) t.onWebViewReplaced(replacement);
        }
    }

    AppMorph.Stage stage() {
        return stage;
    }

    /** A close asked for while the open morph runs (the stack ignores it then): it runs when the open lands. */
    private boolean closeAfterOpen;

    @Override
    public void finishFragment() {
        String state = stage != null ? stage.state() : "none";
        if (morph != null && ("waiting".equals(state) || "opening".equals(state))) {
            closeAfterOpen = true;
            return;
        }
        super.finishFragment();
    }

    private RelayApps apps() {
        RelayAgentCoordinator c = RelayAgentCoordinator.of(accountIndex);
        return c != null ? c.apps : null;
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

    boolean isOpen() {
        return open && fragmentView != null && !isFinishing();
    }

    @Override
    public ActionBar createActionBar(Context context) {
        ActionBar bar = super.createActionBar(context);
        bar.setAddToContainer(false);
        return bar;
    }

    @Override
    public boolean isSwipeBackEnabled(MotionEvent event) {
        // The app's own gestures win; ✕ and Back close it.
        return false;
    }

    /** The page's own background colour (A13): the status and navigation bars match it; 0 until it is known. */
    private int pageColor;
    /**
     * The page colour each app showed last, per theme ("dark:" / "light:" + app id): the next open's card starts in it,
     * so the morph's plate fades into the page's own colour instead of the theme's black or white (pass 4, S3).
     */
    private static final android.util.LruCache<String, Integer> PAGE_COLORS = new android.util.LruCache<>(48);

    private String colorKey() {
        return (dark ? "dark:" : "light:") + appId;
    }

    /** The page colour seen last for {@code key}: the memory cache, else the one kept across launches (pass 7). */
    private static Integer seenColor(String key) {
        Integer c = PAGE_COLORS.get(key);
        if (c != null) return c;
        int stored = org.telegram.messenger.ApplicationLoader.applicationContext.getSharedPreferences("relay_page_colors", android.content.Context.MODE_PRIVATE).getInt(key, 0);
        if (stored == 0) return null;
        PAGE_COLORS.put(key, stored);
        return stored;
    }

    private static void rememberColor(String key, int color) {
        PAGE_COLORS.put(key, color);
        org.telegram.messenger.ApplicationLoader.applicationContext.getSharedPreferences("relay_page_colors", android.content.Context.MODE_PRIVATE).edit().putInt(key, color).apply();
    }

    @Override
    public boolean isLightStatusBar() {
        if (pageColor != 0) return androidx.core.graphics.ColorUtils.calculateLuminance(pageColor) > 0.5;
        return !dark;
    }

    @Override
    public int getNavigationBarColor() {
        if (navNow != 0) return navNow;
        return pageColor != 0 ? pageColor : super.getNavigationBarColor();
    }

    /** The navigation bar strip's colour now (it follows the card during the morph), 0 before any. */
    private int navNow;
    /** No page colour known for this app and theme yet (a first open): the card leaves the icon's colour early. */
    private boolean coldColor;
    private int belowNav;

    /**
     * The strip's colour, applied so it shows (pass 8, MUST A: setting it alone left the strip unchanged: the layout
     * that draws the strip draws it from its cached display list until it is invalidated).
     */
    private void applyNav(int color) {
        if (color == 0 || getParentActivity() == null) return;
        navNow = color;
        setNavigationBarColor(color);
        for (android.view.ViewParent v = stage != null ? stage.getParent() : null; v instanceof View; v = v.getParent()) {
            ((View) v).invalidate();
        }
    }

    /**
     * The strip's colour before the card covers it: what showed there at the tap. The screen below draws edge to edge (the
     * drawer's sheet, the tab's content show through the strip), so it is clear (its colour with no alpha) and the page's
     * colour comes in over it (pass 9: an opaque strip of the below screen's colour snapped in at the tap).
     */
    /** The stage's dim colour and its alpha now (the strip under the navigation bar dims with it). */
    private int stageDimColor;
    private float stageDim;

    /** The strip's base before the card covers it: clear, or the dim over what shows through at its alpha. */
    private int stripBase() {
        int clear = belowNav();
        if (stageDimColor == 0 || clear == 0) return clear;
        int a = Math.round(255 * Math.max(0f, Math.min(1f, stageDim)));
        return a <= 1 ? clear : (stageDimColor & 0x00FFFFFF) | (a << 24);
    }

    private int belowNav() {
        if (belowNav == 0) {
            int c = belowNavigationBarColor();
            belowNav = c != 0 ? (c & 0x00FFFFFF) | 0x01000000 : 0;
        }
        return belowNav;
    }

    /** The colour the strip takes when the card covers it: the page's, else the card's own. */
    private int pageNav() {
        return pageColor != 0 ? pageColor : stage != null ? stage.cardColor() : 0;
    }

    /**
     * Reads the page's background (body, else html) and paints the strips under the status and navigation bars with
     * it, with matching icon colours, so a mint page has no white or grey band above and below it (Fable A13).
     */
    private void samplePageColor() {
        if (page == null || page.isDestroyed() || webContainer == null) return;
        try {
            page.webView().evaluateJavascript("(function(){function c(e){if(!e)return '';var v=getComputedStyle(e).backgroundColor;"
                    + "return (!v||v==='transparent'||/rgba\\(.*,\\s*0\\)$/.test(v))?'':v;}return c(document.body)||c(document.documentElement);})()", value -> {
                int color = parseCssColor(value);
                if (color == 0 || color == pageColor || getParentActivity() == null) return;
                pageColor = color;
                rememberColor(colorKey(), color);
                // The card's colour shows under the status bar's padding too (webContainer is transparent): faded to
                // while it grows (pass 6, MUST A), at once otherwise.
                if (stage != null) stage.changeCardBackground(color, 120);
                AndroidUtilities.setLightStatusBar(getParentActivity().getWindow(), isLightStatusBar());
                // During the morph the frames carry it to the strip; at rest it goes there now.
                if (stage != null && "open".equals(stage.state())) applyNav(color);
            });
        } catch (RuntimeException ignore) {
        }
    }

    /**
     * The bars of the screen under this one, in the frame the close morph ends (pass 5: the nav-bar strip kept the
     * page's colour for about 130 ms after the app had gone, until the stack restored it).
     */
    private int belowNavigationBarColor() {
        if (getParentLayout() == null) return 0;
        java.util.List<BaseFragment> stack = getParentLayout().getFragmentStack();
        int i = stack.indexOf(this);
        BaseFragment below = i > 0 ? stack.get(i - 1) : null;
        return below != null ? below.getNavigationBarColor() : 0;
    }

    private void restoreBarsBelow() {
        if (getParentActivity() == null || getParentLayout() == null) return;
        java.util.List<BaseFragment> stack = getParentLayout().getFragmentStack();
        int i = stack.indexOf(this);
        BaseFragment below = i > 0 ? stack.get(i - 1) : null;
        if (below == null) return;
        pageColor = 0;
        applyNav(below.getNavigationBarColor());
        AndroidUtilities.setLightStatusBar(getParentActivity().getWindow(), below.isLightStatusBar());
    }

    /** "rgb(r, g, b)" / "rgba(r, g, b, a)" (a JSON string) → an opaque colour, 0 when it is none. */
    static int parseCssColor(String json) {
        if (json == null) return 0;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("rgba?\\((\\d+),\\s*(\\d+),\\s*(\\d+)(?:,\\s*([0-9.]+))?\\)").matcher(json);
        if (!m.find()) return 0;
        if (m.group(4) != null && Float.parseFloat(m.group(4)) < 0.95f) return 0;
        return 0xFF000000 | (Integer.parseInt(m.group(1)) << 16) | (Integer.parseInt(m.group(2)) << 8) | Integer.parseInt(m.group(3));
    }

    @Override
    public View createView(Context context) {
        final RelayApps apps = apps();
        dark = Theme.isCurrentThemeDark();
        setHasOwnBackground(true);
        // The stage: transparent while it morphs, so the live tab shows under the app; the app is its card.
        stage = new AppMorph.Stage(context);
        Integer seen = seenColor(colorKey());
        // Known from the start: the card, the strip under the status bar and the navigation bar are the page's colour
        // from the first frame (pass 7, MUST 1: the icon's green lagged the growth on a cold cache).
        if (seen != null) pageColor = seen;
        coldColor = seen == null;
        // The strip keeps the screen below's colour at the tap (pass 8: it snapped while the drawer still showed).
        if (morph != null) navNow = belowNav();
        // The page's colour when known, else the tile's own (pass 5: the dark morph started from a pure black plate and
        // a black strip under the status bar until the page colour came).
        int plate = morph != null ? morph.plate() : 0;
        stage.setCardBackground(seen != null ? seen : plate != 0 ? plate : dark ? 0xFF000000 : 0xFFFFFFFF);
        final int dimColor = Theme.getColor(Theme.key_windowBackgroundWhite);
        stageDimColor = dimColor;
        stage.setHost(new AppMorph.Stage.Host() {
            @Override
            public android.graphics.Bitmap underlay() {
                return tabPicture();
            }

            @Override
            public void closeByPan() {
                finishFragment();
            }

            @Override
            public int dimColor() {
                return dimColor;
            }

            @Override
            public void morphDim(float alpha) {
                stageDim = alpha;
            }

            @Override
            public void morphFade(float alpha) {
                // The off-screen way back: the strip fades with the card (pass 9: it held the page's colour ~185 ms).
                if (stage == null || getParentActivity() == null) return;
                // The card still covers the strip as it fades (centred, 0.85–1 of the screen): the page's colour at the
                // card's alpha over the dim (pass 11: the dim alone snapped in while the app was still opaque).
                int target = pageNav(), base = stripBase();
                if (target == 0 || base == 0) return;
                applyNav(androidx.core.graphics.ColorUtils.blendARGB(base, target, Math.max(0f, Math.min(1f, alpha))));
            }

            @Override
            public void morphFrame(float cardBottom, boolean closing) {
                // The navigation bar's strip takes the page's colour as the card's bottom edge covers it, and gives it
                // back to the screen below as it leaves (pass 6 S4; pass 8 MUST A: it never changed, nor on the open).
                if (stage == null || getParentActivity() == null) return;
                int target = pageNav(), base = stripBase();
                if (target == 0 || base == 0) return;
                int nav = Math.max(1, AndroidUtilities.navigationBarHeight);
                // In window coordinates (pass 11: from the stage's own height the blend began ~24 px early).
                int[] at = new int[2];
                stage.getLocationInWindow(at);
                View root = stage.getRootView();
                float stripTop = (root != null ? root.getHeight() : stage.getHeight() + at[1]) - nav;
                float f = Math.max(0f, Math.min(1f, (cardBottom + at[1] - stripTop) / nav));
                // The dim over what shows through (as above the strip), then the page as the card's edge covers it.
                applyNav(androidx.core.graphics.ColorUtils.blendARGB(base, target, f));
            }
        });
        FrameLayout root = stage.content;
        webContainer = new FrameLayout(context);
        root.addView(webContainer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webContainer.setPadding(0, AndroidUtilities.statusBarHeight, 0, 0);
        fragmentView = stage;
        if (apps == null) {
            stage.plain();
            return stage;
        }
        AppWebPage.Host host = new AppWebPage.Host() {
            @Override
            public void openExternal(final String url) {
                RelayMain.post(new Runnable() {
                    @Override
                    public void run() {
                        // By its relay-open marker (relay.openLink's mode): Relay's in-app browser by default.
                        // Never dropped: without this screen's activity, over the main screen.
                        org.telegram.relay.ui.RelayWidgetLinks.open(getParentActivity(), url);
                    }
                });
            }

            @Override
            public void onLinkNotOpened(String url, org.relaychat.agent.links.LinkTapRule.Verdict why) {
                RelayApps a = apps();
                if (a != null) a.logLinkNotOpened(appId, url, why);
            }

            @Override
            public void onLoad(AppWebPage.LoadReport report) {
                RelayApps a = apps();
                if (a != null) {
                    a.sync.noteFromHost("loaded " + appId + " " + report.version + " in " + report.durationMs() + " ms, " + report.errors.size() + " errors");
                }
                RelayMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (stage != null) stage.appLoaded();
                        samplePageColor(); // at once: the strip under the status bar takes it before the morph lands
                    }
                });
            }

            @Override
            public void onWebViewReplaced(android.webkit.WebView replacement) {
                RelayApps a = apps();
                if (a != null) a.sync.noteFromHost("renderer gone: " + appId + " reloads in a new web view");
            }
        };
        RelayApps.Prewarmed warm = apps.takePrewarmed(appId, startPath);
        if (warm != null) {
            page = warm.page;
            warm.host.target = host;
            org.telegram.messenger.AndroidUtilities.removeFromParent(page.webView());
        } else {
            PageHost forward = new PageHost();
            forward.target = host;
            page = AppWebPage.create(context, appId, RelayApps.safe(apps.userId), apps.source(), dark, AppWebPage.Purpose.SHOW, forward);
            if (startPath != null) page.setStartPath(startPath);
        }
        // relay.fetch / relay.browse (B5) and relay.agent (B6).
        page.setNativeHandler(apps.nativeHandler);
        webContainer.addView(page.webView(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        capsule = new AppCapsule(context, new AppCapsule.Listener() {
            @Override
            public void onMore(View anchor) {
                showMenu();
            }

            @Override
            public void onClose() {
                finishFragment();
            }
        });
        capsule.setDark(dark);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(capsule.widthPx(), capsule.heightPx(), Gravity.TOP | Gravity.RIGHT);
        lp.topMargin = AndroidUtilities.statusBarHeight + AndroidUtilities.dp(8);
        lp.rightMargin = AndroidUtilities.dp(10);
        root.addView(capsule, lp);
        open = true;
        if (warm == null) {
            page.load();
        } else if (page.loads() > 0) {
            stage.appLoaded();
            stage.post(this::samplePageColor);
        }
        if (morph == null) {
            stage.plain();
        } else {
            // Nothing of the screen shows before its morph is set up (Fable A-N2: a blank white frame came first). The
            // transition shows it; a transition that never comes shows it after 600 ms.
            stage.setAlpha(0f);
            stage.postDelayed(() -> {
                if (stage.getAlpha() == 0f) stage.setAlpha(1f);
            }, 600);
        }
        apps.screenOpened(this);
        return stage;
    }

    /** A picture of what the app covers (the tab), for the left-edge pan. Main thread. */
    android.graphics.Bitmap tabPicture() {
        if (getParentLayout() == null) return null;
        java.util.List<BaseFragment> stack = getParentLayout().getFragmentStack();
        int i = stack.indexOf(this);
        BaseFragment below = i > 0 ? stack.get(i - 1) : null;
        View v = below != null ? below.getFragmentView() : null;
        if (v == null || v.getWidth() <= 0 || v.getHeight() <= 0) return null;
        try {
            android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(v.getWidth(), v.getHeight(), android.graphics.Bitmap.Config.ARGB_8888);
            v.draw(new android.graphics.Canvas(b));
            return b;
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public android.animation.AnimatorSet onCustomTransitionAnimation(boolean isOpen, final Runnable callback) {
        final RelayApps apps = apps();
        if (stage == null || morph == null || apps == null) {
            return null;
        }
        if (isOpen) {
            stage.prepareOpen(morph);
            if (belowNav() != 0) applyNav(belowNav()); // the strip follows the card from the screen below's colour
            if (coldColor && pageColor == 0) {
                // A first open (pass 8): the card goes from the icon's colour to the theme's plain page colour over the
                // first 30% of the growth (no icon-coloured slab), then to the page's own when it is sampled.
                stage.changeCardBackground(Theme.getColor(Theme.key_windowBackgroundWhite), Math.round(AppMorph.DURATION_MS * 0.3f));
            }
            // The page colour as early as it can be read (a prewarmed page has loaded): the fade to it ends early.
            if (page != null && page.loads() > 0) samplePageColor();
            // Shown once the card is placed on the tile (a stage not laid out yet places it in its first layout).
            if (stage.getWidth() > 0) {
                stage.setAlpha(1f);
            } else {
                stage.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                    @Override
                    public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                        if (r - l <= 0) return;
                        v.removeOnLayoutChangeListener(this);
                        v.post(() -> v.setAlpha(1f));
                    }
                });
            }
            apps.widgets.setMorphing(true);
            stage.startOpen(new Runnable() {
                @Override
                public void run() {
                    apps.widgets.setMorphing(false);
                    callback.run();
                    applyNav(pageNav()); // landed: the strip is the page's
                    // An expanded card that went full screen: its dim goes now that the app covers the tab.
                    morph.opened();
                    if (closeAfterOpen) {
                        closeAfterOpen = false;
                        // After the stack has ended its transition (the callback), in the next frame.
                        stage.post(new Runnable() {
                            @Override
                            public void run() {
                                finishFragment();
                            }
                        });
                    }
                }
            });
        } else {
            String state = stage.state();
            if (!"open".equals(state) && !"panning".equals(state)) {
                return null;
            }
            apps.widgets.setMorphing(true);
            // The tab is back under the app in this frame: its tile's rect is read in the next one.
            stage.post(new Runnable() {
                @Override
                public void run() {
                    stage.startClose(new Runnable() {
                        @Override
                        public void run() {
                            restoreBarsBelow();
                            callback.run();
                            apps.widgets.setMorphing(false);
                        }
                    });
                }
            });
        }
        // The layout keeps it as its current animation (never started: the stage runs the morph and calls back).
        android.animation.AnimatorSet set = new android.animation.AnimatorSet();
        set.playTogether(android.animation.ValueAnimator.ofFloat(0f, 1f));
        return set;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (page != null && !page.isDestroyed()) page.webView().onResume();
        // The page's colour once it has drawn (and again a little later: a page that paints after its first load).
        if (fragmentView != null) {
            fragmentView.postDelayed(this::samplePageColor, 250);
            fragmentView.postDelayed(this::samplePageColor, 700);
            fragmentView.postDelayed(this::samplePageColor, 2500);
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        if (menu != null) menu.dismiss();
    }

    @Override
    public void onFragmentDestroy() {
        open = false;
        if (menu != null) menu.dismiss();
        RelayApps apps = apps();
        if (apps != null) apps.screenClosed(this);
        if (page != null) page.destroy();
        super.onFragmentDestroy();
    }

    void closeScreen() {
        open = false;
        finishFragment();
    }

    void headChanged() {
        if (page != null) page.headChanged();
    }

    void dataChanged() {
        if (page != null) page.dataChanged();
    }

    void appChanged() {
        // The menu's title reads the list when it opens.
    }

    // MARK: The menu (⋯)

    String menuTitle() {
        return menuTitle(apps(), appId, page);
    }

    static String menuTitle(RelayApps apps, String appId, AppWebPage page) {
        AppSummary app = apps != null ? apps.sync.app(appId) : null;
        StringBuilder title = new StringBuilder(app != null ? app.name : appId);
        String v = page != null ? page.pinnedVersion() : null;
        if (v != null) title.append(" · ").append(v);
        if (app != null && app.dataUpdatedAt > 0) title.append(" · data ").append(AppSummary.age(app.dataUpdatedAt, System.currentTimeMillis()));
        return title.toString();
    }

    void showMenu() {
        final RelayApps apps = apps();
        if (apps == null || capsule == null) return;
        menu = appMenu(this, capsule, apps, appId, menuTitle(), new Runnable() {
            @Override
            public void run() {
                if (page != null) page.reloadToHead();
            }
        }, null);
        shownMenu = menu;
        menu.show();
    }

    /**
     * The ⋯ menu of an app's page (the screen's, and an expanded card's): Ask <bot>, Reload, Reset Data, Delete App, the
     * version and the data's age as its title. {@code beforeLeaving}: run before Ask <bot> leaves (a card collapses).
     */
    static ItemOptions appMenu(final BaseFragment fragment, View anchor, final RelayApps apps, final String appId, String title, final Runnable reload,
                               final Runnable beforeLeaving) {
        AppSummary app = apps.sync.app(appId);
        String bot = app != null ? app.botName() : "the bot";
        // Automatic Purchases (app tasks) when the app has a stored choice, in every place this menu opens.
        return RelayBackgroundTabs.addMenuItem(RelayAppTasksHost.addMenuItem(ItemOptions.makeOptions(fragment, anchor)
                .addText(title, 13), apps, appId), apps, appId)
                .add(org.telegram.messenger.R.drawable.msg_discussion, "Ask " + bot, new Runnable() {
                    @Override
                    public void run() {
                        if (beforeLeaving != null) beforeLeaving.run();
                        apps.askBot(appId);
                    }
                })
                .add(org.telegram.messenger.R.drawable.msg_retry, "Reload", reload)
                .add(org.telegram.messenger.R.drawable.msg_clear, "Reset Data", new Runnable() {
                    @Override
                    public void run() {
                        confirmReset(fragment, apps, appId);
                    }
                })
                .add(org.telegram.messenger.R.drawable.msg_delete, "Delete App", true, new Runnable() {
                    @Override
                    public void run() {
                        confirmDelete(fragment, apps, appId, true);
                    }
                })
                .setGravity(Gravity.RIGHT);
    }

    /** "Reset <name>?" then the storage is cleared (the tile's menu and the screen's). */
    static void confirmReset(BaseFragment fragment, final RelayApps apps, final String appId) {
        AppSummary app = apps.sync.app(appId);
        String name = app != null ? app.name : appId;
        confirm(fragment, "Reset " + name + "?", "Clears what the app saved on this device (its local storage and databases). The app itself stays.", "Reset Data", new Runnable() {
            @Override
            public void run() {
                apps.onLane(new Runnable() {
                    @Override
                    public void run() {
                        apps.resetStorage(appId);
                    }
                });
            }
        });
    }

    /** "Delete <name>?" then it is deleted on the server (every device) and here. */
    static void confirmDelete(BaseFragment fragment, final RelayApps apps, final String appId, boolean fromScreen) {
        AppSummary app = apps.sync.app(appId);
        String name = app != null ? app.name : appId;
        confirm(fragment, "Delete " + name + "?", "Deletes the app and its versions for you, on every device, and what it saved here.", "Delete", new Runnable() {
            @Override
            public void run() {
                apps.onLane(new Runnable() {
                    @Override
                    public void run() {
                        apps.delete(appId);
                    }
                });
            }
        });
    }

    static void confirm(BaseFragment fragment, String title, String message, String action, final Runnable onConfirm) {
        if (fragment == null || fragment.getParentActivity() == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        b.setTitle(title);
        b.setMessage(message);
        b.setPositiveButton(action, (dialog, which) -> onConfirm.run());
        b.setNegativeButton(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.Cancel), null);
        AlertDialog dialog = b.create();
        confirm = dialog;
        dialog.setOnDismissListener(d -> {
            if (confirm == dialog) confirm = null;
        });
        fragment.showDialog(dialog);
        View positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (positive instanceof android.widget.TextView) {
            ((android.widget.TextView) positive).setTextColor(Theme.getColor(Theme.key_text_RedBold));
        }
    }

    // MARK: The agent's page

    /** This screen as the agent's page (compared by screen). */
    final class AgentPage implements AgentHost.AppPage {
        @Override
        public PageRuntime runtime() {
            return RelayMain.call(new Callable<PageRuntime>() {
                @Override
                public PageRuntime call() {
                    return page != null && !page.isDestroyed() ? ScriptRuntime.of(page.webView()) : null;
                }
            }, null);
        }

        @Override
        public String appId() {
            return appId;
        }

        @Override
        public String appBotUserId() {
            RelayApps apps = apps();
            AppSummary app = apps != null ? apps.sync.app(appId) : null;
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
        public void close(final boolean frozen) {
            final android.webkit.WebView[] stuck = new android.webkit.WebView[1];
            final String[] profile = new String[1];
            RelayMain.call(new Callable<Void>() {
                @Override
                public Void call() {
                    if (frozen && page != null && !page.isDestroyed()) {
                        ScriptRuntime r = ScriptRuntime.of(page.webView());
                        if (r != null && r.isFrozen()) {
                            stuck[0] = page.webView();
                            if (androidx.webkit.WebViewFeature.isFeatureSupported(androidx.webkit.WebViewFeature.MULTI_PROFILE)) {
                                profile[0] = androidx.webkit.WebViewCompat.getProfile(stuck[0]).getName();
                            }
                        }
                    }
                    if (stuck[0] == null) closeScreen();
                    return null;
                }
            }, null);
            if (stuck[0] == null) return;
            // O4: the app's renderer (its profile's, shared with the account's other apps and widgets) is terminated
            // only as the ladder's last rung; apps and widgets that die with it reload themselves in a new WebView.
            Runnable ladder = new Runnable() {
                @Override
                public void run() {
                    org.relaychat.agent.android.page.RendererRecovery.recover(new org.relaychat.agent.android.page.RendererRecovery.Main() {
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
                    }, stuck[0], new Runnable() {
                        @Override
                        public void run() {
                            closeScreen();
                        }
                    }, new org.relaychat.agent.android.page.RendererRecovery.ProbeFactory() {
                        @Override
                        public android.webkit.WebView create() {
                            android.app.Activity activity = org.telegram.ui.LaunchActivity.instance;
                            android.webkit.WebView w = new android.webkit.WebView(activity != null ? activity : stuck[0].getContext());
                            if (profile[0] != null) androidx.webkit.WebViewCompat.setProfile(w, profile[0]);
                            // Attached (a WebView never attached starts no renderer), unseen on the stage.
                            org.relaychat.agent.android.stage.StageHolder holder = RelayAgentStage.holder();
                            if (holder != null) holder.add(w);
                            return w;
                        }
                    }, true, new Runnable() {
                        @Override
                        public void run() {
                            RelayAgentHooks.agentTerminating();
                        }
                    });
                }
            };
            if (RelayMain.isMain()) {
                new Thread(ladder, "relay-renderer-recovery").start();
            } else {
                ladder.run();
            }
        }

        @Override
        public JsonObject loadReport(String version, long timeoutMs) {
            AppWebPage p = page;
            if (p == null) {
                JsonObject o = new JsonObject();
                o.addProperty("open", true);
                o.addProperty("app", appId);
                o.addProperty("reloaded", false);
                o.addProperty("detail", "the app's screen has no web view");
                return o;
            }
            return p.loadReport(version, timeoutMs);
        }

        RelayAppScreen screen() {
            return RelayAppScreen.this;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof AgentPage && ((AgentPage) other).screen() == RelayAppScreen.this;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(RelayAppScreen.this);
        }
    }

    /** The screen's state (debug remote). */
    JsonObject debugState() {
        JsonObject o = page != null ? page.debugState() : new JsonObject();
        o.addProperty("open", isOpen());
        o.addProperty("menuTitle", menuTitle());
        o.addProperty("startPath", startPath != null ? startPath : "");
        if (page != null && !page.isDestroyed()) {
            String url = page.webView().getUrl();
            o.addProperty("url", url != null ? url : "");
        }
        return o;
    }

    /** The morph's state (debug remote's morph-state). */
    JsonObject morphState() {
        return stage != null ? stage.debugState() : new JsonObject();
    }
}
