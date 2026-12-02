package org.telegram.relay.agent;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.core.view.ViewCompat;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.AppTileView;
import org.relaychat.agent.android.apps.AppsGridView;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.LayoutState;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.MainTabsActivity;

import java.util.ArrayList;
import java.util.List;

/**
 * Relay's Apps tab (docs/relay/AGENT-BROWSER.md §4.12, §5 B4; iOS {@code RelayAppsTabController} + {@code
 * RelayAppsGridView}): a 4-column grid in the layout's stable order, the Browser tile first (a globe: Relay's browser on
 * a blank page with the address field focused), then each app's icon (emoji on its colour, name, New / Updated badge, the
 * data's age), "Offline · apps open from this device" when the last pull failed. Touch and hold an app: Ask <bot>,
 * Reset Data, Delete (both confirmed), "by <bot>" in the menu's title. Showing the tab pulls. Widgets (phase 7) are in
 * the layout and the packing but not drawn yet.
 */
public final class RelayAppsTab extends BaseFragment implements RelayApps.Watcher, MainTabsActivity.TabFragmentDelegate {
    private boolean hasMainTabs;
    private int additionNavigationBarHeight;
    private FrameLayout contentView;
    private ScrollView scrollView;
    private LinearLayout column;
    private TextView statusLabel;
    private TextView emptyLabel;
    private AppsGridView grid;
    private final List<AppTileView> tiles = new ArrayList<AppTileView>();
    private boolean shown;
    static volatile ItemOptions shownMenu;
    /** The tab on screen now (debug remote: tile rects). */
    static volatile RelayAppsTab visible;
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
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        RelayApps.removeWatcher(this);
        shown = false;
        if (visible == this) visible = null;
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
        contentView = new FrameLayout(context);
        contentView.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));

        scrollView = new ScrollView(context);
        scrollView.setClipToPadding(false);
        scrollView.setFillViewport(true);
        column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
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
        // The header ("Apps"): the glass helper adds it only over a list, so it goes in here, over the grid.
        org.telegram.messenger.AndroidUtilities.removeFromParent(simpleActionBar);
        simpleActionBar.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
        contentView.addView(simpleActionBar, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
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
        }
        refresh();
        AndroidUtilities.cancelRunOnUIThread(ageTick);
        AndroidUtilities.runOnUIThread(ageTick, 30_000);
    }

    @Override
    public void onPause() {
        super.onPause();
        shown = false;
        AndroidUtilities.cancelRunOnUIThread(ageTick);
        if (shownMenu != null) shownMenu.dismiss();
    }

    @Override
    public void onParentScrollToTop() {
        if (scrollView != null) scrollView.smoothScrollTo(0, 0);
    }

    @Override
    public void appsChanged(int account) {
        if (account == currentAccount) refresh();
    }

    /** Rebuilds the tiles from the layout (main thread). */
    void refresh() {
        if (grid == null) return;
        RelayApps apps = apps();
        int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, resourceProvider);
        int secondary = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText, resourceProvider);
        contentView.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
        if (simpleActionBar != null) simpleActionBar.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, resourceProvider));
        List<GridItem> items = new ArrayList<GridItem>();
        List<View> views = new ArrayList<View>();
        tiles.clear();
        LayoutState layout = apps != null ? apps.sync.layout() : null;
        List<GridItem> order = layout != null ? layout.items : new ArrayList<GridItem>();
        if (!order.contains(GridItem.BROWSER)) order.add(0, GridItem.BROWSER);
        long now = System.currentTimeMillis();
        int appCount = 0;
        for (final GridItem item : order) {
            if (item.type == GridItem.Type.WIDGET) {
                continue; // phase 7: widget tiles
            }
            AppTileView tile = new AppTileView(fragmentView.getContext(), item);
            if (item.type == GridItem.Type.BROWSER) {
                tile.configureBrowser(text);
                tile.setOnClickListener(v -> openBrowserTile());
            } else {
                final AppSummary app = apps != null ? apps.sync.app(item.app) : null;
                if (app == null) continue;
                appCount++;
                tile.configure(app, apps.sync.badge(app.id), text, secondary, now);
                tile.setOnClickListener(v -> openApp(app.id));
                tile.setOnLongClickListener(v -> {
                    showMenu(v, app.id);
                    return true;
                });
            }
            items.add(item);
            views.add(tile);
            tiles.add(tile);
        }
        grid.setTiles(items, views);
        emptyLabel.setTextColor(secondary);
        emptyLabel.setVisibility(appCount == 0 ? View.VISIBLE : View.GONE);
        boolean offline = apps != null && apps.sync.lastSyncFailed();
        statusLabel.setText("Offline · apps open from this device");
        statusLabel.setTextColor(0xFFFF9500);
        statusLabel.setVisibility(offline ? View.VISIBLE : View.GONE);
    }

    void openApp(String app) {
        RelayApps apps = apps();
        if (apps != null) apps.open(app);
    }

    void openBrowserTile() {
        RelayAgentCoordinator c = RelayAgentCoordinator.of(currentAccount);
        if (c != null) c.screens.openBrowserTile();
    }

    void showMenu(View anchor, final String appId) {
        final RelayApps apps = apps();
        if (apps == null) return;
        AppSummary app = apps.sync.app(appId);
        if (app == null) return;
        String title = app.name + " · by " + app.botName() + (app.headVersion() != null ? " · " + app.headVersion() : "");
        ItemOptions menu = ItemOptions.makeOptions(this, anchor)
                .addText(title, 13)
                .add(org.telegram.messenger.R.drawable.msg_discussion, "Ask " + app.botName(), () -> apps.askBot(appId))
                .add(org.telegram.messenger.R.drawable.msg_clear, "Reset Data", () -> RelayAppScreen.confirmReset(this, apps, appId))
                .add(org.telegram.messenger.R.drawable.msg_delete, "Delete", true, () -> RelayAppScreen.confirmDelete(this, apps, appId, false));
        shownMenu = menu;
        menu.show();
    }

    /** The tiles on screen with rects in display px (debug remote: real taps). */
    JsonArray debugTiles() {
        JsonArray out = new JsonArray();
        for (AppTileView t : tiles) {
            if (!t.isAttachedToWindow()) continue;
            int[] loc = new int[2];
            t.getLocationOnScreen(loc);
            JsonObject o = new JsonObject();
            o.addProperty("item", t.item.debugName());
            o.addProperty("label", String.valueOf(t.getContentDescription()));
            o.addProperty("badge", t.badge() != null ? t.badge() : "");
            o.addProperty("age", t.ageText());
            android.graphics.RectF icon = t.iconRect();
            JsonObject frame = new JsonObject();
            frame.addProperty("x", loc[0]);
            frame.addProperty("y", loc[1]);
            frame.addProperty("width", t.getWidth());
            frame.addProperty("height", t.getHeight());
            frame.addProperty("cx", loc[0] + (int) icon.centerX());
            frame.addProperty("cy", loc[1] + (int) icon.centerY());
            o.add("frame", frame);
            out.add(o);
        }
        return out;
    }

    /** Scrolls a tile into view (debug remote {@code reveal}). */
    boolean reveal(String item) {
        for (AppTileView t : tiles) {
            if (t.item.debugName().equals(item)) {
                int y = t.getTop() + grid.getTop() - dp(40);
                scrollView.smoothScrollTo(0, Math.max(0, y));
                return true;
            }
        }
        return false;
    }

    boolean statusShown() {
        return statusLabel != null && statusLabel.getVisibility() == View.VISIBLE;
    }
}
