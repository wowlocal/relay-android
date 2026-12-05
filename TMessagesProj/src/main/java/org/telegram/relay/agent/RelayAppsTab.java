package org.telegram.relay.agent;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.view.ViewCompat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.AppMorph;
import org.relaychat.agent.android.apps.AppTileView;
import org.relaychat.agent.android.apps.AppsGridView;
import org.relaychat.agent.android.apps.AppsScrollView;
import org.relaychat.agent.android.apps.BenchApps;
import org.relaychat.agent.android.apps.Glass;
import org.relaychat.agent.android.apps.ScrollBenchmark;
import org.relaychat.agent.android.apps.WidgetCellView;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.GridPacker;
import org.relaychat.agent.apps.LayoutState;
import org.relaychat.agent.apps.ScrollBench;
import org.relaychat.agent.apps.WidgetKey;
import org.relaychat.agent.apps.WidgetPool;
import org.relaychat.agent.wire.PluginTransport;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.MainTabsActivity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Relay's Apps tab (docs/relay/AGENT-BROWSER.md §4.12, §5 B4, B7; iOS {@code RelayAppsTabController} +
 * {@code RelayAppsGridView}): a 4-column grid in the layout's stable order over a static backdrop: the Browser tile,
 * each app's icon (emoji on its colour, name, New / Updated badge, the data's age) and the apps' widgets (S 2×2, M 4×2,
 * L 4×4) on glass, live web pages of the app through the account's {@code WidgetHost}. "Offline · apps open from this
 * device" when the last pull failed. Touch and hold an app: Show Widget ▸, Hide Icon (one of its widgets on the tab),
 * Ask <bot>, Reset Data, Delete; a widget: Open <app> (its icon hidden), Size ▸, Remove Widget, Show Icon (its icon
 * hidden), Ask <bot>, Reset Data, Delete (§21, "Hidden app icons"). A tap morphs the app out of its tile. Touch and hold the title
 * (0.8 s, DEBUG builds): the scroll benchmark. Showing the tab pulls.
 */
public final class RelayAppsTab extends BaseFragment implements RelayApps.Watcher, MainTabsActivity.TabFragmentDelegate,
        org.telegram.messenger.NotificationCenter.NotificationCenterDelegate {
    private boolean hasMainTabs;
    private int additionNavigationBarHeight;
    private FrameLayout contentView;
    private ImageView backdropView;
    private AppsScrollView scrollView;
    private LinearLayout column;
    private TextView statusLabel;
    private TextView emptyLabel;
    private AppsGridView grid;
    private View titleTouch;
    /** The grid's views by item (kept across rebuilds: a widget's web view must not leave the window). */
    private final Map<String, View> views = new LinkedHashMap<String, View>();
    private final List<View> order = new ArrayList<View>();
    private boolean shown;
    static volatile ItemOptions shownMenu;
    /** The tab on screen now (debug remote: tile rects). */
    static volatile RelayAppsTab visible;
    private RelayAgentGlass glass;
    private String glassStyle = Glass.LIQUID;
    private String backdropKey = "";
    private float lastWindowY = Float.NaN;
    /** The benchmark's test grid (null: the real one). */
    private List<GridItem> benchItems;
    private boolean benchAnimated;
    private ScrollBenchmark bench;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** The tile the morph flies (hidden while it flies). */
    private GridItem morphHidden;
    /** Each tile's last rect on screen (window px), for a way back while the tab is not laid out. */
    private final Map<String, RectF> lastRects = new HashMap<String, RectF>();
    /** The app expanded in place (docs relay-apps-layout.md), while it is up. */
    private RelayAppCard card;
    /** A tile's long-press menu is up (a bot's new layout waits). */
    private boolean menuShown;
    /** What the sync was last told: a card, a morph or a menu is up. */
    private boolean layoutDeferred;
    /** A picture of a tile taken at touch-down (the morph's first frame). */
    private GridItem pictureItem;
    private Bitmap picture;
    private long pictureAt;
    private final Runnable ageTick = new Runnable() {
        @Override
        public void run() {
            if (shown) {
                refresh();
                AndroidUtilities.runOnUIThread(this, 30_000);
            }
        }
    };

    public RelayAppsTab(Bundle args) {
        super(args);
    }

    /** The tab page MainTabsActivity puts at the Apps position. */
    public static BaseFragment createTab() {
        Bundle args = new Bundle();
        args.putBoolean("hasMainTabs", true);
        return new RelayAppsTab(args);
    }

    private RelayApps apps() {
        RelayAgentCoordinator c = RelayAgentCoordinator.of(currentAccount);
        return c != null ? c.apps : null;
    }

    @Override
    public boolean onFragmentCreate() {
        hasMainTabs = arguments != null && arguments.getBoolean("hasMainTabs", false);
        additionNavigationBarHeight = hasMainTabs ? dp(DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS) : 0;
        RelayApps.addWatcher(this);
        org.telegram.messenger.NotificationCenter.getGlobalInstance().addObserver(this, org.telegram.messenger.NotificationCenter.didSetNewTheme);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        RelayApps.removeWatcher(this);
        org.telegram.messenger.NotificationCenter.getGlobalInstance().removeObserver(this, org.telegram.messenger.NotificationCenter.didSetNewTheme);
        shown = false;
        if (visible == this) visible = null;
        if (card != null) card.collapseNow();
        RelayApps apps = apps();
        if (apps != null) {
            for (View v : views.values()) {
                if (v instanceof WidgetCellView) apps.widgets.undisplay(((WidgetCellView) v).tile);
            }
        }
        super.onFragmentDestroy();
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public boolean drawEdgeNavigationBar() {
        return !hasMainTabs;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        simpleActionBar.setBackButtonDrawable(null);
        simpleActionBar.setTitle("Apps");
        glass = new RelayAgentGlass(AndroidUtilities.density);
        contentView = new FrameLayout(context) {
            @Override
            protected void onSizeChanged(int w, int h, int oldw, int oldh) {
                super.onSizeChanged(w, h, oldw, oldh);
                post(new Runnable() {
                    @Override
                    public void run() {
                        backdropKey = "";
                        refresh();
                        // The device's screen and the tab's width class, as the bots see them.
                        RelayApps apps = apps();
                        if (apps != null) apps.reportDeviceInfo(Math.round(w / AndroidUtilities.density));
                    }
                });
            }
        };
        contentView.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
        // The backdrop under everything (static: glass over a flat colour reads as grey).
        backdropView = new ImageView(context);
        backdropView.setScaleType(ImageView.ScaleType.FIT_XY);
        contentView.addView(backdropView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        scrollView = new AppsScrollView(context);
        scrollView.setClipToPadding(false);
        scrollView.setFillViewport(true);
        scrollView.setListener(new AppsScrollView.Listener() {
            @Override
            public void onScroll(int y) {
                updateWindow(false);
                // The library's blur reads its place when it draws; Telegram's glass follows its views itself.
                if ("blur".equals(glass.effective(glassStyle))) invalidateGlass();
            }

            @Override
            public void onScrollingChanged(boolean scrolling) {
                RelayApps apps = apps();
                if (apps == null) return;
                if (scrolling) apps.dropPrewarmed();
                apps.widgets.scrollingChanged(scrolling);
                if (!scrolling) updateWindow(true);
            }
        });
        column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setClipChildren(false);
        scrollView.addView(column, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        statusLabel = new TextView(context);
        statusLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        statusLabel.setGravity(Gravity.CENTER);
        statusLabel.setTypeface(AndroidUtilities.bold());
        statusLabel.setVisibility(View.GONE);
        column.addView(statusLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 4, 16, 10));

        grid = new AppsGridView(context);
        column.addView(grid, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 8, 0, 0));

        emptyLabel = new TextView(context);
        emptyLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        emptyLabel.setGravity(Gravity.CENTER);
        emptyLabel.setText("No apps yet\n\nAsk a bot in a chat to build you one: a tracker, a dashboard, a small tool. It appears here and updates as the bot works on it.");
        emptyLabel.setVisibility(View.GONE);
        column.addView(emptyLabel, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 32, 40, 32, 0));

        contentView.addView(scrollView, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        org.telegram.relay.hub.RelayHubPull.attach(scrollView, this); // nav §5.1: a pull on the grid opens the Hub
        // The header ("Apps"): the glass helper adds it only over a list, so it goes in here, over the grid.
        org.telegram.messenger.AndroidUtilities.removeFromParent(simpleActionBar);
        simpleActionBar.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
        contentView.addView(simpleActionBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
        // Touch and hold the title (0.8 s): the scroll benchmark (DEBUG builds).
        titleTouch = new View(context);
        titleTouch.setOnTouchListener(new View.OnTouchListener() {
            final Runnable hold = new Runnable() {
                @Override
                public void run() {
                    showBenchMenu();
                }
            };

            @Override
            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        main.postDelayed(hold, 800);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        return true;
                    default:
                        main.removeCallbacks(hold);
                        return true;
                }
            }
        });
        contentView.addView(titleTouch, new FrameLayout.LayoutParams(dp(200), ActionBar.getCurrentActionBarHeight(), Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        fragmentView = contentView;
        if (hasMainTabs) {
            ViewCompat.setOnApplyWindowInsetsListener(fragmentView, this::onInsetsInternal);
        }
        updatePadding();
        refresh();
        return fragmentView;
    }

    @Override
    public void onInsets(int left, int top, int right, int bottom) {
        updatePadding();
    }

    private void updatePadding() {
        if (scrollView == null) return;
        scrollView.setPadding(0, mSystemInsets.top + ActionBar.getCurrentActionBarHeight(), 0, mSystemInsets.bottom + additionNavigationBarHeight + dp(12));
        if (titleTouch != null) {
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) titleTouch.getLayoutParams();
            lp.topMargin = mSystemInsets.top;
            titleTouch.setLayoutParams(lp);
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        shown = true;
        visible = this;
        RelayApps apps = apps();
        if (apps != null) {
            apps.pullSoon("tab");
            // relay.agent (B6): the outbox goes, and presence when in front (§8.1).
            apps.owner.agent.presence.onAppsTab();
            apps.widgets.setTabVisible(true);
        }
        refresh();
        // While a card is up the widget pages behind it stay paused (their snapshots): they come back when it goes.
        if (apps != null && card == null) apps.widgets.tabAppeared();
        AndroidUtilities.cancelRunOnUIThread(ageTick);
        AndroidUtilities.runOnUIThread(ageTick, 30_000);
    }

    @Override
    public void onPause() {
        super.onPause();
        shown = false;
        AndroidUtilities.cancelRunOnUIThread(ageTick);
        if (shownMenu != null) shownMenu.dismiss();
        RelayApps apps = apps();
        if (apps != null) {
            apps.widgets.setTabVisible(false);
            apps.widgets.tabWillLeaveWindow();
        }
    }

    @Override
    public void onParentScrollToTop() {
        // The Apps tab's item tapped again: a card collapses first.
        if (card != null) {
            card.collapse();
            return;
        }
        if (scrollView != null) scrollView.smoothScrollTo(0, 0);
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        // Back collapses the card.
        if (card != null) {
            if (invoked) card.collapse();
            return false;
        }
        return super.onBackPressed(invoked);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == org.telegram.messenger.NotificationCenter.didSetNewTheme) {
            // Relay's theme changed: the backdrop, the glass and the widgets (CSS variables at once, pages again).
            backdropKey = "";
            refresh();
        }
    }

    @Override
    public void appsChanged(int account) {
        if (account == currentAccount) refresh();
    }

    int gridWidth() {
        return grid != null ? grid.getWidth() : 0;
    }

    boolean isDark() {
        return Theme.isCurrentThemeDark();
    }

    // MARK: Building the grid

    private AppManifest.Widget specOf(RelayApps apps, GridItem item, LayoutState layout) {
        if (ScrollBench.APP_ID.equals(item.app)) return ScrollBench.spec(item.widget, benchAnimated);
        return layout != null ? layout.widget(item.app, item.widget) : null;
    }

    private AppSummary summaryOf(RelayApps apps, String id) {
        if (apps == null) return null;
        return apps.sourceFor(id).app(id);
    }

    /** Rebuilds the grid from the layout (main thread), keeping the views of items that stay. */
    void refresh() {
        if (grid == null) return;
        final RelayApps apps = apps();
        int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider);
        int secondary = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourceProvider);
        int bg = Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider);
        contentView.setBackgroundColor(bg);
        if (simpleActionBar != null) simpleActionBar.setBackgroundColor(bg);
        if (apps != null) apps.widgets.setTheme(RelayApps.widgetTheme());
        final LayoutState layout = apps != null ? apps.sync.layout() : null;
        // The shown order: widgets first when the applied revision says so (docs relay-apps-layout.md §2b).
        List<GridItem> list = benchItems != null ? new ArrayList<GridItem>(benchItems) : layout != null ? layout.displayItems() : new ArrayList<GridItem>();
        if (!list.contains(GridItem.BROWSER)) list.add(0, GridItem.BROWSER);
        boolean backdropChanged = updateBackdrop(apps, list, bg);
        long now = System.currentTimeMillis();
        int appCount = 0;
        int widgetCount = 0;
        List<GridItem> items = new ArrayList<GridItem>();
        List<View> next = new ArrayList<View>();
        Map<String, View> kept = new HashMap<String, View>();
        List<WidgetCellView> toDisplay = new ArrayList<WidgetCellView>();
        boolean dark = isDark();
        for (final GridItem item : list) {
            String name = item.debugName();
            View existing = views.get(name);
            if (item.type == GridItem.Type.WIDGET) {
                final AppSummary app = summaryOf(apps, item.app);
                final AppManifest.Widget spec = apps != null ? specOf(apps, item, layout) : null;
                if (app == null || spec == null) continue;
                widgetCount++; // a widget-only app shows only widgets: the tab is not empty
                WidgetCellView cell = existing instanceof WidgetCellView ? (WidgetCellView) existing : new WidgetCellView(fragmentView.getContext(), item);
                int[] g = grid.glassSizePx(item.size);
                boolean fresh = layout != null && layout.fresh.contains(item.widgetKey());
                cell.configure(app.name, spec.name, app.icon != null && !app.icon.isEmpty() ? app.icon : app.name.substring(0, Math.min(1, app.name.length())),
                        text, g[0], g[1], fresh, spec.interactive);
                if (existing != cell || backdropChanged || !glassStyle.equals(cell.tile.glassStyle()) || cell.tile.getTag() != Boolean.valueOf(dark)) {
                    cell.tile.setGlass(glassStyle, glass.create(cell.tile.glassView(), glassStyle, GridPacker.Metrics.cornerRadius(item.size) * AndroidUtilities.density, dark));
                    cell.tile.setTag(Boolean.valueOf(dark));
                }
                cell.setListener(cellListener);
                cell.tile.setMorphHidden(item.equals(morphHidden));
                if (existing != cell || cell.tile.key == null) toDisplay.add(cell);
                items.add(item);
                next.add(cell);
                kept.put(name, cell);
                continue;
            }
            AppTileView tile = existing instanceof AppTileView ? (AppTileView) existing : new AppTileView(fragmentView.getContext(), item);
            if (item.type == GridItem.Type.BROWSER) {
                tile.configureBrowser(text);
                tile.setOnClickListener(v -> openBrowserTile());
            } else {
                final AppSummary app = summaryOf(apps, item.app);
                if (app == null) continue;
                appCount++;
                // A widget-only app's icon is only here when none of its widgets is (the fallback): a tap brings them back.
                final boolean fallback = layout != null && !layout.hasPage(item.app);
                tile.configure(app, benchItems != null ? null : apps.sync.badge(app.id), text, secondary, now);
                tile.setOnClickListener(v -> openItem(item, null));
                tile.setOnLongClickListener(v -> {
                    if (benchItems == null) showMenu(v, app.id);
                    return true;
                });
                tile.setOnTouchListener((v, ev) -> {
                    if (ev.getActionMasked() == MotionEvent.ACTION_DOWN && !fallback) touchDown(item, null);
                    return false;
                });
            }
            tile.setIconHidden(item.equals(morphHidden));
            items.add(item);
            next.add(tile);
            kept.put(name, tile);
        }
        for (Map.Entry<String, View> e : views.entrySet()) {
            if (!kept.containsKey(e.getKey()) && e.getValue() instanceof WidgetCellView && apps != null) {
                apps.widgets.undisplay(((WidgetCellView) e.getValue()).tile);
            }
        }
        views.clear();
        views.putAll(kept);
        order.clear();
        order.addAll(next);
        grid.setTiles(items, next);
        if (!toDisplay.isEmpty() && apps != null) {
            final List<WidgetCellView> cells = toDisplay;
            grid.post(new Runnable() {
                @Override
                public void run() {
                    for (WidgetCellView cell : cells) {
                        if (cell.getParent() != grid) continue;
                        AppManifest.Widget spec = specOf(apps, cell.item, layout);
                        if (spec == null) continue;
                        int[] g = grid.glassSizePx(cell.item.size);
                        apps.widgets.display(WidgetKey.of(cell.item), spec, g[0], g[1], cell.tile);
                    }
                    updateWindow(true);
                }
            });
        } else {
            grid.post(new Runnable() {
                @Override
                public void run() {
                    updateWindow(true);
                }
            });
        }
        emptyLabel.setTextColor(secondary);
        emptyLabel.setVisibility(appCount == 0 && widgetCount == 0 && benchItems == null ? View.VISIBLE : View.GONE);
        boolean offline = apps != null && apps.sync.lastSyncFailed() && benchItems == null;
        statusLabel.setText("Offline · apps open from this device");
        statusLabel.setTextColor(0xFFFF9500);
        statusLabel.setVisibility(offline ? View.VISIBLE : View.GONE);
    }

    /** The static backdrop from the first apps' colours, rendered once per theme, size and colours. True when it changed. */
    private boolean updateBackdrop(RelayApps apps, List<GridItem> items, int base) {
        int w = contentView.getWidth(), h = contentView.getHeight();
        if (w <= 0 || h <= 0) return false;
        List<Integer> colors = new ArrayList<Integer>();
        StringBuilder key = new StringBuilder().append(isDark()).append('|').append(w).append('x').append(h).append('|').append(Integer.toHexString(base));
        for (GridItem item : items) {
            if (item.type != GridItem.Type.APP || colors.size() >= 3) continue;
            AppSummary a = summaryOf(apps, item.app);
            String c = a != null && a.color != null ? a.color : item.app;
            colors.add(AppTileView.color(a != null ? a.color : null, item.app));
            key.append(c).append(',');
        }
        if (key.toString().equals(backdropKey)) return false;
        backdropKey = key.toString();
        int[] palette = colors.isEmpty() ? new int[]{0xFF007AFF, 0xFFAF52DE, 0xFF5AC8FA} : new int[colors.size()];
        for (int i = 0; i < colors.size(); i++) palette[i] = colors.get(i);
        Bitmap image = Glass.backdrop(w, h, isDark(), base, palette);
        backdropView.setImageBitmap(image);
        glass.setBackdrop(image, backdropView, contentView);
        return true;
    }

    private void invalidateGlass() {
        for (View v : order) {
            if (v instanceof WidgetCellView) ((WidgetCellView) v).tile.glassView().invalidate();
        }
    }

    /** The widgets within the viewport ±0.5 screen, nearest first, become live (at most 8). */
    private void updateWindow(boolean force) {
        RelayApps apps = apps();
        if (apps == null || scrollView == null || !grid.isAttachedToWindow()) return;
        float y = scrollView.getScrollY();
        if (!force && !Float.isNaN(lastWindowY) && Math.abs(y - lastWindowY) < dp(40)) return;
        lastWindowY = y;
        int[] sv = new int[2];
        scrollView.getLocationInWindow(sv);
        float top = sv[1] + scrollView.getPaddingTop();
        float bottom = sv[1] + scrollView.getHeight() - scrollView.getPaddingBottom();
        int[] g = new int[2];
        grid.getLocationInWindow(g);
        List<WidgetPool.Tile> tiles = new ArrayList<WidgetPool.Tile>();
        List<GridItem> items = grid.items();
        for (int i = 0; i < items.size(); i++) {
            GridItem item = items.get(i);
            Rect f = grid.slotFrame(i);
            if (f == null) continue;
            lastRects.put(item.debugName(), morphRectWindow(i, g));
            if (item.type != GridItem.Type.WIDGET) continue;
            tiles.add(new WidgetPool.Tile(WidgetKey.of(item), g[1] + f.top, g[1] + f.bottom));
        }
        apps.widgets.setWindow(WidgetPool.window(tiles, top, bottom));
    }

    private RectF morphRectWindow(int index, int[] gridLoc) {
        Rect m = grid.morphFrame(index);
        return m == null ? null : new RectF(gridLoc[0] + m.left, gridLoc[1] + m.top, gridLoc[0] + m.right, gridLoc[1] + m.bottom);
    }

    // MARK: Opening (the morph)

    private final WidgetCellView.Listener cellListener = new WidgetCellView.Listener() {
        @Override
        public void onTouchDown(WidgetCellView cell) {
            RelayApps apps = apps();
            AppManifest.Widget spec = apps != null ? specOf(apps, cell.item, apps.sync.layout()) : null;
            if (spec != null && !spec.opens) return; // nothing to prewarm: the tap opens nothing (the press scale stays)
            touchDown(cell.item, spec != null ? spec.open : null);
        }

        @Override
        public void onTap(WidgetCellView cell) {
            RelayApps apps = apps();
            AppManifest.Widget spec = apps != null ? specOf(apps, cell.item, apps.sync.layout()) : null;
            if (apps != null && benchItems == null && cell.item.type == GridItem.Type.WIDGET) apps.recents.widgetUsed(cell.item.app, cell.item.widget); // nav: launcher recents
            if (spec != null && !spec.opens) {
                if (benchItems == null) apps.tappedWithoutOpen(cell.item.app, cell.item.widget);
                return;
            }
            openItem(cell.item, spec != null ? spec.open : "/");
        }

        @Override
        public void onLongPress(WidgetCellView cell) {
            if (benchItems == null) showWidgetMenu(cell);
        }
    };

    /** Touch-down on a tile: the app's page is made off screen, and the tile's picture taken for the morph. */
    private void touchDown(GridItem item, String path) {
        RelayApps apps = apps();
        if (apps == null || benchItems != null || item.app == null) return;
        if (card != null) return;
        // An app that will expand in place is laid out at the card's size from the start.
        boolean expands = AppManifest.OPEN_EXPAND.equals(apps.sync.openMode(item.app, item.type == GridItem.Type.APP));
        apps.prewarm(item.app, path, expands ? cardPageSize(item.app) : null);
        capture(item, null);
    }

    /** A widget asked to open its app (a tap outside an interactive widget's controls, a link). */
    boolean openWidget(WidgetKey key, String path) {
        if (!shown || grid == null) return false;
        for (GridItem item : grid.items()) {
            if (item.type == GridItem.Type.WIDGET && item.app.equals(key.app) && item.widget.equals(key.widget)) {
                openItem(item, path);
                return true;
            }
        }
        return false;
    }

    /**
     * A widget's Open <app> (its app's icon is hidden, §21): the app opens at its root as its icon would, morphing out
     * of the widget's tile; also for a widget that says {@code opens: false}. False for a widget-only app.
     */
    boolean openAppFrom(final GridItem item) {
        final RelayApps apps = apps();
        if (apps == null || item.app == null || benchItems != null || apps.sync.app(item.app) == null || !apps.sync.hasPage(item.app)) return false;
        if (AppManifest.OPEN_EXPAND.equals(apps.sync.openMode(item.app, true)) && expand(apps, item, null)) return true;
        morphOpen(apps, item, null);
        return true;
    }

    /** A tap on a tile (or the debug remote's): the app's screen morphs out of it when it is on screen. */
    boolean openItem(final GridItem item, final String path) {
        final RelayApps apps = apps();
        if (apps == null || item.app == null || benchItems != null) return false;
        if (apps.sync.app(item.app) == null) return false;
        if (!apps.sync.hasPage(item.app)) {
            // A widget-only app: its fallback icon brings its widgets back; its widgets open nothing.
            if (item.type == GridItem.Type.APP) {
                apps.showAllWidgets(item.app);
                return true;
            }
            return false;
        }
        if (item.type == GridItem.Type.WIDGET) {
            AppManifest.Widget spec = specOf(apps, item, apps.sync.layout());
            if (spec != null && !spec.opens) return false;
        }
        // Open mode (docs relay-apps-layout.md): expand in place into a card, or the morph to full screen.
        if (AppManifest.OPEN_EXPAND.equals(apps.sync.openMode(item.app, item.type == GridItem.Type.APP)) && expand(apps, item, path)) return true;
        morphOpen(apps, item, path);
        return true;
    }

    // MARK: The expanded card (docs relay-apps-layout.md)

    /**
     * Expands {@code item} in place into a card over the tab. False when it cannot (its tile is not on screen, the tab is
     * not shown, a card is up for another tile): the app then opens full screen. True when this tile's card is up already.
     */
    private boolean expand(final RelayApps apps, final GridItem item, final String path) {
        if (card != null) return card.item.equals(item);
        final AppMorph.Source source = tileSource(item, false);
        if (source == null || !shown || contentView == null || !contentView.isAttachedToWindow()) return false;
        capture(item, new Runnable() {
            @Override
            public void run() {
                if (card != null || !shown || contentView == null) return;
                Bitmap pic = pictureItem != null && pictureItem.equals(item) ? picture : null;
                AppMorph.Source s = new AppMorph.Source(source.rect, pic != null ? pic : source.picture, source.radius);
                if (scrollView != null) scrollView.smoothScrollBy(0, 0); // a fling stops
                RelayAppCard c = new RelayAppCard(RelayAppsTab.this, apps, item, path, s);
                card = c;
                // The widget pages behind the dim rest (their snapshots) while the card is up.
                apps.widgets.setMorphing(true);
                apps.widgets.tabWillLeaveWindow();
                updateDeferral();
                c.start(contentView);
            }
        });
        return true;
    }

    RelayAppCard card() {
        return card;
    }

    boolean isTabShown() {
        return shown && contentView != null && contentView.isAttachedToWindow();
    }

    /** What the bars cover of the tab's content: {top (status bar + "Apps"), bottom (navigation + the tab bar)} px. */
    int[] cardBars() {
        return new int[]{mSystemInsets.top + ActionBar.getCurrentActionBarHeight(), mSystemInsets.bottom + additionNavigationBarHeight};
    }

    /** The card's page size for this tab now (px): the touch-down prewarms the page at it. */
    int[] cardPageSize(String app) {
        RelayApps apps = apps();
        if (contentView == null || contentView.getWidth() == 0 || apps == null) return null;
        return org.relaychat.agent.android.apps.AppCard.restSize(AndroidUtilities.density, contentView.getWidth(), contentView.getHeight(), cardBars(),
                dp(20), apps.sync.cardHeight(app));
    }

    /** The card went (collapsed, or its page went full screen): the tab is the tab again. */
    void cardGone(RelayAppCard c) {
        if (card != c) return;
        card = null;
        RelayApps apps = apps();
        if (apps != null) {
            apps.widgets.setMorphing(false);
            if (shown) apps.widgets.tabAppeared();
        }
        updateDeferral();
    }

    interface PictureCallback {
        void done(Bitmap picture);
    }

    /** A picture of a window rect as it is on screen (PixelCopy; null below Android 8 or when it fails). */
    void captureRect(RectF r, final PictureCallback then) {
        final Rect rect = new Rect(Math.round(r.left), Math.round(r.top), Math.round(r.right), Math.round(r.bottom));
        if (getParentActivity() == null || Build.VERSION.SDK_INT < 26 || rect.width() <= 0 || rect.height() <= 0) {
            then.done(null);
            return;
        }
        final Bitmap bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(getParentActivity().getWindow(), rect, bitmap, result -> then.done(result == PixelCopy.SUCCESS ? bitmap : null), main);
        } catch (RuntimeException e) {
            then.done(null);
        }
    }

    /** A bot's new layout waits while a card, a morph or a tile's menu is up (docs relay-apps-layout.md). */
    private void updateDeferral() {
        final boolean deferred = card != null || morphHidden != null || menuShown;
        if (deferred == layoutDeferred) return;
        layoutDeferred = deferred;
        final RelayApps apps = apps();
        if (apps != null) apps.onLane(() -> apps.sync.setLayoutApplyDeferred(deferred));
    }

    private void morphOpen(final RelayApps apps, final GridItem item, final String path) {
        final AppMorph.Source source = tileSource(item, false);
        if (source == null || !shown) {
            apps.open(item.app, path, null);
            return;
        }
        capture(item, new Runnable() {
            @Override
            public void run() {
                Bitmap pic = pictureItem != null && pictureItem.equals(item) ? picture : null;
                AppMorph.Source s = new AppMorph.Source(source.rect, pic != null ? pic : source.picture, source.radius);
                apps.open(item.app, path, new AppMorph(s, tileFor(item)));
            }
        });
    }

    /** The tile's picture as it is on screen (PixelCopy of its rect; a drawn one below Android 8). */
    private void capture(final GridItem item, final Runnable then) {
        if (item.equals(pictureItem) && picture != null && android.os.SystemClock.elapsedRealtime() - pictureAt < 400) {
            if (then != null) then.run();
            return;
        }
        final RectF r = currentRect(item);
        if (r == null || getParentActivity() == null || Build.VERSION.SDK_INT < 26) {
            pictureItem = null;
            picture = null;
            if (then != null) then.run();
            return;
        }
        final Rect rect = new Rect(Math.round(r.left), Math.round(r.top), Math.round(r.right), Math.round(r.bottom));
        if (rect.width() <= 0 || rect.height() <= 0) {
            if (then != null) then.run();
            return;
        }
        final Bitmap bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(getParentActivity().getWindow(), rect, bitmap, result -> {
                if (result == PixelCopy.SUCCESS) {
                    pictureItem = item;
                    picture = bitmap;
                    pictureAt = android.os.SystemClock.elapsedRealtime();
                }
                if (then != null) then.run();
            }, main);
        } catch (RuntimeException e) {
            if (then != null) then.run();
        }
    }

    private View viewOf(GridItem item) {
        return views.get(item.debugName());
    }

    /** The tile's rect on screen now (window px), or null when it is not laid out in the window. */
    RectF currentRect(GridItem item) {
        View v = viewOf(item);
        int index = grid != null ? grid.indexOf(item) : -1;
        if (v == null || index < 0 || !grid.isAttachedToWindow()) return null;
        int[] g = new int[2];
        grid.getLocationInWindow(g);
        return morphRectWindow(index, g);
    }

    private boolean onScreen(RectF r) {
        if (r == null || scrollView == null || !scrollView.isAttachedToWindow()) return false;
        int[] sv = new int[2];
        scrollView.getLocationInWindow(sv);
        float top = sv[1] + scrollView.getPaddingTop() - dp(8);
        float bottom = sv[1] + scrollView.getHeight() - scrollView.getPaddingBottom() + dp(8);
        return r.bottom > top + r.height() * 0.25f && r.top < bottom - r.height() * 0.25f;
    }

    AppMorph.Source tileSource(GridItem item, boolean landing) {
        RectF r = currentRect(item);
        if (r == null || !onScreen(r)) return null;
        RelayApps apps = apps();
        Bitmap pic = null;
        float radius;
        View v = viewOf(item);
        if (item.type == GridItem.Type.WIDGET) {
            radius = GridPacker.Metrics.cornerRadius(item.size) * AndroidUtilities.density;
            if (landing && apps != null) pic = apps.widgets.landingPicture(WidgetKey.of(item));
        } else {
            radius = dp(14);
            if (v instanceof AppTileView) pic = ((AppTileView) v).iconPicture();
        }
        return new AppMorph.Source(r, pic, radius);
    }

    void setMorphHidden(GridItem item, boolean hidden) {
        morphHidden = hidden ? item : (item.equals(morphHidden) ? null : morphHidden);
        View v = viewOf(item);
        if (v instanceof WidgetCellView) ((WidgetCellView) v).tile.setMorphHidden(hidden);
        if (v instanceof AppTileView) ((AppTileView) v).setIconHidden(hidden);
        updateDeferral();
    }

    /** The tile as the grid sees it (the morph's debug). */
    JsonObject tileDebug(GridItem item) {
        return tileFor(item).debug();
    }

    private AppMorph.Tile tileFor(final GridItem item) {
        return new AppMorph.Tile() {
            @Override
            public AppMorph.Source current(boolean landing) {
                return tileSource(item, landing);
            }

            @Override
            public void setHidden(boolean hidden) {
                setMorphHidden(item, hidden);
            }

            @Override
            public JsonObject debug() {
                JsonObject o = new JsonObject();
                View v = viewOf(item);
                boolean inWindow = v != null && v.isAttachedToWindow();
                o.addProperty("inWindow", inWindow);
                o.addProperty("hidden", item.equals(morphHidden));
                RectF r = inWindow ? currentRect(item) : null;
                o.addProperty("onScreen", r != null && onScreen(r));
                if (r != null) {
                    JsonArray a = new JsonArray();
                    a.add(r.left);
                    a.add(r.top);
                    a.add(r.width());
                    a.add(r.height());
                    o.add("rect", a);
                }
                if (contentView != null && contentView.isAttachedToWindow()) {
                    int[] loc = new int[2];
                    contentView.getLocationInWindow(loc);
                    JsonArray gr = new JsonArray();
                    gr.add(loc[0]);
                    gr.add(loc[1]);
                    gr.add(contentView.getWidth());
                    gr.add(contentView.getHeight());
                    o.add("grid", gr);
                }
                return o;
            }
        };
    }

    void openBrowserTile() {
        RelayAgentCoordinator c = RelayAgentCoordinator.of(currentAccount);
        if (c != null) c.screens.openBrowserTile();
    }

    // MARK: Menus

    private ItemOptions appChildren(ItemOptions menu, final RelayApps apps, final AppSummary app) {
        return menu.add(org.telegram.messenger.R.drawable.msg_discussion, "Ask " + app.botName(), () -> apps.askBot(app.id))
                .add(org.telegram.messenger.R.drawable.msg_clear, "Reset Data", () -> RelayAppScreen.confirmReset(this, apps, app.id))
                .add(org.telegram.messenger.R.drawable.msg_delete, "Delete", true, () -> RelayAppScreen.confirmDelete(this, apps, app.id, false));
    }

    void showMenu(View anchor, final String appId) {
        final RelayApps apps = apps();
        if (apps == null) return;
        AppSummary app = apps.sync.app(appId);
        if (app == null) return;
        String title = app.name + " · by " + app.botName() + (app.headVersion() != null ? " · " + app.headVersion() : "");
        final ItemOptions menu = ItemOptions.makeOptions(this, anchor, true).addText(title, 13);
        LayoutState layout = apps.sync.layout();
        List<AppManifest.Widget> hidden = new ArrayList<AppManifest.Widget>();
        for (AppManifest.Widget w : layout.widgets(appId)) {
            boolean placed = false;
            for (GridItem i : layout.items) placed |= (appId + "/" + w.id).equals(i.widgetKey());
            if (!placed) hidden.add(w);
        }
        if (!hidden.isEmpty()) {
            final ItemOptions sub = menu.makeSwipeback();
            sub.add(org.telegram.messenger.R.drawable.ic_ab_back, "Back", menu::closeSwipeback);
            sub.addGap();
            for (final AppManifest.Widget w : hidden) {
                sub.add(w.name, () -> {
                    menu.dismiss();
                    apps.onLane(() -> apps.sync.showWidget(appId, w.id));
                });
            }
            menu.add(org.telegram.messenger.R.drawable.msg_add, "Show Widget", () -> menu.openSwipeback(sub));
        }
        // Hide Icon (§21): only while one of its widgets is on the tab (else the icon would stay anyway).
        if (layout.canHideIcon(appId)) {
            menu.add(org.telegram.messenger.R.drawable.msg_archive_hide, "Hide Icon", () -> apps.onLane(() -> apps.sync.setIconChoice(appId, false)));
        }
        // Tap Opens ▸ (apps with a page) and Move to Top (docs relay-apps-layout.md).
        if (layout.hasPage(appId)) tapOpensMenu(menu, apps, appId, true);
        moveMenu(menu, apps, layout, GridItem.app(appId));
        appChildren(menu, apps, app);
        showTileMenu(menu);
    }

    /** A tile's menu: a bot's new layout waits while it is up. */
    private void showTileMenu(ItemOptions menu) {
        shownMenu = menu;
        menuShown = true;
        updateDeferral();
        menu.setOnDismiss(() -> {
            menuShown = false;
            updateDeferral();
        });
        menu.show();
    }

    /** Tap Opens ▸ Card / Full Screen: the person's choice for the app's tiles on this device; checked: the tile's mode now. */
    private void tapOpensMenu(final ItemOptions menu, final RelayApps apps, final String appId, boolean icon) {
        String mode = apps.sync.openMode(appId, icon);
        final ItemOptions sub = menu.makeSwipeback();
        sub.add(org.telegram.messenger.R.drawable.ic_ab_back, "Back", menu::closeSwipeback);
        sub.addGap();
        sub.addChecked(AppManifest.OPEN_EXPAND.equals(mode), "Card", () -> {
            menu.dismiss();
            apps.onLane(() -> apps.sync.setOpenMode(appId, AppManifest.OPEN_EXPAND));
        });
        sub.addChecked(AppManifest.OPEN_FULLSCREEN.equals(mode), "Full Screen", () -> {
            menu.dismiss();
            apps.onLane(() -> apps.sync.setOpenMode(appId, AppManifest.OPEN_FULLSCREEN));
        });
        menu.add(org.telegram.messenger.R.drawable.msg_expand, "Tap Opens", () -> menu.openSwipeback(sub));
    }

    /** Move to Top: the person's way to reorder (a bot's layout arranges the rest). The index is found when it runs. */
    private void moveMenu(ItemOptions menu, final RelayApps apps, LayoutState layout, final GridItem item) {
        if (!layout.canMoveToTop(item)) return;
        menu.add(org.telegram.messenger.R.drawable.msg_go_up, "Move to Top", () -> apps.onLane(() -> apps.sync.moveToTop(item)));
    }

    void showWidgetMenu(WidgetCellView cell) {
        final RelayApps apps = apps();
        if (apps == null) return;
        final GridItem item = cell.item;
        final AppSummary app = apps.sync.app(item.app);
        final LayoutState layout = apps.sync.layout();
        final AppManifest.Widget spec = layout.widget(item.app, item.widget);
        if (app == null || spec == null) return;
        final ItemOptions menu = ItemOptions.makeOptions(this, cell.tile, true).addText(spec.name + " · " + app.name + " · by " + app.botName(), 13);
        // The app's icon is hidden (§21): the widget's menu opens the app at its root as the icon would, and shows the icon.
        final boolean iconHidden = layout.canShowIcon(item.app);
        if (iconHidden) {
            menu.add(org.telegram.messenger.R.drawable.msg_openin, "Open " + app.name, () -> openAppFrom(item));
        }
        if (spec.sizes.size() > 1) {
            final ItemOptions sub = menu.makeSwipeback();
            sub.add(org.telegram.messenger.R.drawable.ic_ab_back, "Back", menu::closeSwipeback);
            sub.addGap();
            for (final AppManifest.Size size : spec.sizes) {
                sub.addChecked(size == item.size, size.title, () -> {
                    menu.dismiss();
                    apps.onLane(() -> apps.sync.setWidgetSize(item.app, item.widget, size));
                });
            }
            menu.add(org.telegram.messenger.R.drawable.msg_expand, "Size", () -> menu.openSwipeback(sub));
        }
        // Tap Opens ▸ for a widget that opens its app; Move to Top (docs relay-apps-layout.md).
        if (spec.opens) tapOpensMenu(menu, apps, item.app, false);
        moveMenu(menu, apps, layout, item);
        menu.add(org.telegram.messenger.R.drawable.msg_remove, "Remove Widget", () -> apps.onLane(() -> apps.sync.removeWidget(item.app, item.widget)));
        if (iconHidden) {
            menu.add(org.telegram.messenger.R.drawable.msg_archive_show, "Show Icon", () -> apps.onLane(() -> apps.sync.setIconChoice(item.app, true)));
        }
        menu.addGap();
        appChildren(menu, apps, app);
        showTileMenu(menu);
    }

    // MARK: The benchmark (DEBUG)

    private void showBenchMenu() {
        if (!org.telegram.messenger.BuildVars.DEBUG_VERSION || bench != null || titleTouch == null) return;
        ItemOptions menu = ItemOptions.makeOptions(this, titleTouch).addText("Scroll benchmark", 13)
                .add(org.telegram.messenger.R.drawable.msg_stats, "Quick (9 runs, ~3 min)", () -> startBenchmark("quick"))
                .add(org.telegram.messenger.R.drawable.msg_stats, "Full (37 runs, ~12 min)", () -> startBenchmark("full"));
        shownMenu = menu;
        menu.show();
    }

    /** Starts the scroll benchmark; false when one runs or the tab is not shown. */
    boolean startBenchmark(String matrix) {
        final RelayApps apps = apps();
        if (apps == null || bench != null || ScrollBenchmark.isRunning() || getParentActivity() == null || contentView == null) return false;
        final String savedGlass = glassStyle;
        bench = new ScrollBenchmark(new ScrollBenchmark.Grid() {
            @Override
            public void benchApply(List<GridItem> items, String g, boolean animated) {
                benchItems = items;
                benchAnimated = animated;
                if (items != null) {
                    apps.benchSource = new BenchApps();
                    scrollView.setStateSuppressed(true);
                    glassStyle = g;
                } else {
                    apps.widgets.dropEntriesOf(ScrollBench.APP_ID);
                    apps.benchSource = null;
                    scrollView.setStateSuppressed(false);
                    glassStyle = savedGlass;
                }
                refresh();
                grid.measure(View.MeasureSpec.makeMeasureSpec(grid.getWidth(), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                scrollView.scrollTo(0, 0);
                lastWindowY = Float.NaN;
            }

            @Override
            public ScrollView scrollView() {
                return scrollView;
            }

            @Override
            public void benchWindowUpdate() {
                updateWindow(false);
            }

            @Override
            public ViewGroup overlay() {
                return contentView;
            }

            @Override
            public android.app.Activity activity() {
                return getParentActivity();
            }

            @Override
            public String themeName() {
                return isDark() ? "dark" : "light";
            }
        }, apps.widgets, new ScrollBenchmark.Poster() {
            @Override
            public String post(byte[] json) {
                PluginTransport.Response r = apps.transport.request("POST", "v2/debug/bench", json, 20_000);
                if (r == null) return "not posted: the server could not be reached";
                if (r.status == 200 || r.status == 201) {
                    com.google.gson.JsonObject o = org.relaychat.agent.apps.Util.parseObject(r.body);
                    return "posted to the server (" + (o != null && o.has("id") ? o.get("id").getAsString() : "") + ")";
                }
                return "not posted: HTTP " + r.status;
            }
        }, matrix);
        bench.setOnFinish(() -> bench = null);
        bench.start();
        return true;
    }

    String benchResults() {
        return contentView != null ? ScrollBenchmark.shownResults(contentView) : null;
    }

    boolean closeBenchResults() {
        return contentView != null && ScrollBenchmark.closeResults(contentView);
    }

    void cancelBenchmark() {
        if (bench != null) bench.cancel();
    }

    // MARK: Debug

    /** The tiles on screen with rects in display px (debug remote: real taps): icons' slots, widgets' glass. */
    JsonArray debugTiles() {
        JsonArray out = new JsonArray();
        if (grid == null || !grid.isAttachedToWindow()) return out;
        int[] g = new int[2];
        grid.getLocationInWindow(g);
        List<GridItem> items = grid.items();
        for (int i = 0; i < items.size(); i++) {
            GridItem item = items.get(i);
            View v = viewOf(item);
            if (v == null) continue;
            JsonObject o = new JsonObject();
            o.addProperty("item", item.debugName());
            Rect slot = grid.slotFrame(i);
            JsonObject frame = new JsonObject();
            if (v instanceof AppTileView) {
                AppTileView t = (AppTileView) v;
                o.addProperty("label", String.valueOf(t.getContentDescription()));
                o.addProperty("badge", t.badge() != null ? t.badge() : "");
                o.addProperty("age", t.ageText());
                int[] loc = new int[2];
                t.getLocationOnScreen(loc);
                RectF icon = t.iconRect();
                frame.addProperty("x", loc[0]);
                frame.addProperty("y", loc[1]);
                frame.addProperty("width", t.getWidth());
                frame.addProperty("height", t.getHeight());
                frame.addProperty("cx", loc[0] + (int) icon.centerX());
                frame.addProperty("cy", loc[1] + (int) icon.centerY());
            } else if (v instanceof WidgetCellView) {
                WidgetCellView c = (WidgetCellView) v;
                o.addProperty("label", String.valueOf(c.getContentDescription()));
                o.addProperty("badge", c.isFresh() ? "NEW" : "");
                int[] loc = new int[2];
                c.tile.getLocationOnScreen(loc);
                frame.addProperty("x", loc[0]);
                frame.addProperty("y", loc[1]);
                frame.addProperty("width", c.tile.getWidth());
                frame.addProperty("height", c.tile.getHeight());
                frame.addProperty("cx", loc[0] + c.tile.getWidth() / 2);
                frame.addProperty("cy", loc[1] + c.tile.getHeight() / 2);
            } else if (slot != null) {
                continue;
            }
            o.add("frame", frame);
            out.add(o);
        }
        return out;
    }

    /** iOS's {@code widgets.tiles}: {item, frame: [x, y, w, h]} on screen (px), a widget's glass, an icon's slot. */
    JsonArray debugTileFrames() {
        JsonArray out = new JsonArray();
        if (grid == null || !grid.isAttachedToWindow()) return out;
        int[] g = new int[2];
        grid.getLocationOnScreen(g);
        List<GridItem> items = grid.items();
        for (int i = 0; i < items.size(); i++) {
            GridItem item = items.get(i);
            Rect f = item.type == GridItem.Type.WIDGET ? grid.morphFrame(i) : grid.slotFrame(i);
            if (f == null) continue;
            JsonObject o = new JsonObject();
            o.addProperty("item", item.debugName());
            JsonArray a = new JsonArray();
            a.add(g[0] + f.left);
            a.add(g[1] + f.top);
            a.add(f.width());
            a.add(f.height());
            o.add("frame", a);
            out.add(o);
        }
        return out;
    }

    /**
     * The card (debug remote {@code card-state}): up or not, its state, rects (window px), marks, the last open/close
     * frame stats, the slow factor, whether the grid takes touches.
     */
    JsonObject debugCardState() {
        JsonObject o = new JsonObject();
        o.addProperty("up", card != null);
        o.addProperty("units", "px (window)");
        o.add("lastMarks", org.relaychat.agent.android.apps.AppCard.lastMarks);
        synchronized (org.relaychat.agent.android.apps.AppCard.lastProbe) {
            o.add("probe", org.relaychat.agent.android.apps.AppCard.lastProbe.deepCopy());
        }
        o.addProperty("slowFactor", org.relaychat.agent.android.apps.AppCard.slowFactor);
        o.addProperty("forceMotion", org.relaychat.agent.android.apps.AppCard.forceMotion);
        o.addProperty("scrollEnabled", card == null);
        o.addProperty("layoutDeferred", layoutDeferred);
        o.addProperty("tileHidden", morphHidden != null ? morphHidden.debugName() : "");
        o.addProperty("highFrameRateHz", org.relaychat.agent.android.apps.HighFrameRate.lastRate);
        android.view.Display d = contentView != null ? contentView.getDisplay() : null;
        if (d != null) o.addProperty("displayHz", d.getRefreshRate());
        if (card != null) o.add("card", card.debugState());
        return o;
    }

    /** {@code card-collapse} (as a tap on the dim), {@code card-fullscreen} (⤢), {@code card-swipe fraction= release=}. */
    boolean debugCard(String action, float fraction, boolean release) {
        if (card == null) return false;
        switch (action) {
            case "collapse":
                card.collapse();
                return true;
            case "fullscreen":
                return card.goFullScreen();
            case "swipe":
                return card.view() != null && card.view().debugSwipe(fraction, release);
            default:
                return false;
        }
    }

    /** Debug remote {@code move app= [widget=] to=}: as the person's reorder (to = index on the tab, 1 = after the Browser). */
    boolean debugMove(String app, String widget, int to) {
        RelayApps apps = apps();
        if (apps == null) return false;
        LayoutState layout = apps.sync.layout();
        GridItem item = null;
        for (GridItem i : layout.items) {
            if (widget != null ? (app + "/" + widget).equals(i.widgetKey()) : i.equals(GridItem.app(app))) item = i;
        }
        return item != null && apps.sync.moveTile(item, to);
    }

    /** Scrolls a tile into the middle of the screen (debug remote {@code reveal}). */
    boolean reveal(String item) {
        if (grid == null) return false;
        List<GridItem> items = grid.items();
        for (int i = 0; i < items.size(); i++) {
            if (!items.get(i).debugName().equals(item) && !(item.endsWith(":") && items.get(i).debugName().startsWith(item))) continue;
            Rect f = grid.slotFrame(i);
            if (f == null) return false;
            int visibleH = scrollView.getHeight() - scrollView.getPaddingTop() - scrollView.getPaddingBottom();
            int y = grid.getTop() + f.centerY() - visibleH / 2;
            scrollTo(y);
            return true;
        }
        return false;
    }

    /** Debug remote {@code tab-scroll y=} (clamped; then the window is applied). */
    void scrollTo(int y) {
        if (scrollView == null) return;
        int max = Math.max(0, column.getHeight() + scrollView.getPaddingTop() + scrollView.getPaddingBottom() - scrollView.getHeight());
        scrollView.scrollTo(0, Math.max(0, Math.min(max, y)));
        lastWindowY = Float.NaN;
        scrollView.post(() -> updateWindow(true));
    }

    int scrollY() {
        return scrollView != null ? scrollView.getScrollY() : 0;
    }

    /** Debug remote {@code glass glass=liquid|blur|none}. */
    void setGlass(String style) {
        glassStyle = style;
        backdropKey = "";
        refresh();
    }

    String glassStyle() {
        return glassStyle;
    }

    String glassEffective() {
        return glass != null ? glass.effective(glassStyle) : "";
    }

    boolean statusShown() {
        return statusLabel != null && statusLabel.getVisibility() == View.VISIBLE;
    }

    /**
     * Debug remote {@code tap app= [widget=]}: as the UI's tap (the morph when the tile is on screen). Null when there
     * is no such tile; else {@code {opened, [shown_widgets], [reason]}}: a widget that does not open its app opens
     * nothing ({@code opened: false, reason}); a widget-only app's fallback icon brings its widgets back.
     */
    JsonObject debugTap(String app, String widget) {
        if (grid == null) return null;
        RelayApps apps = apps();
        for (GridItem item : grid.items()) {
            boolean match = widget != null ? item.type == GridItem.Type.WIDGET && item.app.equals(app) && item.widget.equals(widget)
                    : item.type == GridItem.Type.APP && item.app.equals(app);
            if (!match) continue;
            JsonObject o = new JsonObject();
            String path = null;
            if (widget != null) {
                AppManifest.Widget spec = apps != null ? specOf(apps, item, apps.sync.layout()) : null;
                if (spec != null && !spec.opens) {
                    if (apps != null) apps.tappedWithoutOpen(app, widget);
                    o.addProperty("opened", false);
                    o.addProperty("reason", apps != null && !apps.sync.hasPage(app)
                            ? "a widget-only app's widget (relay.json page: false) opens nothing"
                            : "the widget says opens: false: a tap opens nothing");
                    return o;
                }
                path = spec != null ? spec.open : "/";
            } else if (apps != null && !apps.sync.hasPage(app)) {
                o.addProperty("opened", false);
                o.addProperty("shown_widgets", apps.sync.layout().hiddenWidgets(app).size());
                o.addProperty("reason", "a widget-only app's fallback icon: its widgets come back");
                openItem(item, null);
                return o;
            }
            if (apps != null) {
                String mode = apps.sync.openMode(app, item.type == GridItem.Type.APP);
                o.addProperty("mode", AppManifest.OPEN_EXPAND.equals(mode) ? "card" : "fullscreen");
            }
            o.addProperty("opened", openItem(item, path));
            o.addProperty("card", card != null && card.item.equals(item));
            return o;
        }
        return null;
    }
}
