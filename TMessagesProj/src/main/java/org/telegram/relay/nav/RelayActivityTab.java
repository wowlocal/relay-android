package org.telegram.relay.nav;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.RectF;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.annotation.Nullable;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.relay.RelayConfig;
import org.telegram.relay.bridge.RelayMentions;
import org.telegram.relay.bridge.RelayThreads;
import org.telegram.relay.bridge.RelayThreadsHooks;
import org.telegram.relay.ui.RelayPostListActivity;
import org.telegram.relay.ui.RelayThreadsActivity;
import org.telegram.relay.ui.RelayThreadsUi;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.blur3.drawable.color.impl.BlurredBackgroundProviderImpl;
import org.telegram.ui.Components.glass.GlassTabView;
import org.telegram.ui.MainTabsActivity;
import org.telegram.utils.glass.BaseFragmentSimpleGlass;
import org.telegram.utils.glass.source.GlassSourceRenderNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The Activity tab (docs relay-nav-activity-hub.md §2, iOS {@code RelayActivityController}): one main-tab page with a
 * segment strip under its header, Threads · Mentions, hosting the existing pages as segments: Threads
 * ({@link RelayThreadsActivity}, following the chat list's team folder; its team switch is a menu button in the header)
 * and Mentions ({@link RelayPostListActivity}, unread rows first). Each segment page keeps its own header ("Activity")
 * and glass and shows the strip ({@link #attachStrip}); only the selected page is in the window's flow (the other is
 * GONE and paused). Segments are data ({@link #segments()}): a Reactions segment is one more entry. Opens on the last
 * segment used; selected from the tab bar while it has a badge, it opens a segment that has unread.
 *
 * <p>Badges: Threads = unread followed threads ({@link RelayThreads#totals}), Mentions = the channels' mention counts
 * ({@link RelayMentions}); the tab = their sum, "@"-accented when a mention is unread.
 */
public class RelayActivityTab extends BaseFragment implements MainTabsActivity.TabFragmentDelegate, RelayThreads.Listener, RelayMentions.Listener {
    public static final String THREADS = "threads";
    public static final String MENTIONS = "mentions";
    private static final String PREFS_KEY = "relay_activity_segment";

    /** A segment page: shows the strip under its header and gets told when the segments change. */
    public interface Page {
        void setActivityHost(RelayActivityTab host);

        /** The strip's data changed (badges, selection): redraw it. */
        void activityStripChanged();

        /** The segment shows (true) or hides. */
        default void activitySegmentShown(boolean shown) {
        }
    }

    private RelayThreadsUi.FolderProvider folderProvider;
    private FrameLayout container;
    private final List<String> order = new ArrayList<>();
    private final java.util.Map<String, BaseFragment> pages = new java.util.HashMap<>();
    private final java.util.Set<String> created = new java.util.HashSet<>();
    private final java.util.Set<String> resumed = new java.util.HashSet<>();
    private String selected;
    private boolean pageResumed;
    private RectF parentGlass;
    private Runnable parentGlassCaptured;
    /** The pages' strips (weak: a page's views go with it); pruned as they go. */
    private final List<java.lang.ref.WeakReference<RelayActivitySegments>> strips = new ArrayList<>();
    private static java.lang.ref.WeakReference<RelayActivityTab> visible;

    public RelayActivityTab(Bundle args) {
        super(args);
    }

    public static RelayActivityTab create(RelayThreadsUi.FolderProvider folderProvider) {
        Bundle args = new Bundle();
        args.putBoolean("hasMainTabs", true);
        RelayActivityTab tab = new RelayActivityTab(args);
        tab.folderProvider = folderProvider;
        return tab;
    }

    /** The Activity page shown now (debug remote). */
    @Nullable
    public static RelayActivityTab visible() {
        RelayActivityTab t = visible != null ? visible.get() : null;
        return t != null && t.fragmentView != null && t.fragmentView.isAttachedToWindow() ? t : null;
    }

    // MARK: Segments (data-driven)

    /** The segments as the strip shows them: id, title, badge. */
    public List<RelayActivitySegments.Segment> segments() {
        List<RelayActivitySegments.Segment> list = new ArrayList<>();
        String threads = threadsBadge(currentAccount);
        RelayThreads.Totals totals = RelayThreads.totals(currentAccount);
        list.add(new RelayActivitySegments.Segment(THREADS, LocaleController.getString(R.string.RelayActivityThreads), threads, totals.unreadMentions > 0));
        int mentions = RelayMentions.total(currentAccount);
        list.add(new RelayActivitySegments.Segment(MENTIONS, LocaleController.getString(R.string.RelayActivityMentions), mentions > 0 ? count(mentions) : null, mentions > 0));
        return list;
    }

    private static String count(int n) {
        return n > 99 ? "99+" : String.valueOf(n);
    }

    static String threadsBadge(int account) {
        if (!RelayThreadsHooks.collapsedThreads(account)) return null;
        int n = RelayThreads.totals(account).unreadThreads;
        return n > 0 ? count(n) : null;
    }

    private static boolean hasUnread(int account, String segment) {
        if (THREADS.equals(segment)) return threadsBadge(account) != null;
        if (MENTIONS.equals(segment)) return RelayMentions.total(account) > 0;
        return false;
    }

    /**
     * The tab's badge: unread threads + unread channel mentions, "@" in front when a mention is unread (iOS: "@N"
     * accented); null at zero. With collapsed threads off only the mentions count.
     */
    public static String tabBadge(int account) {
        int threads = 0;
        boolean threadMention = false;
        if (RelayThreadsHooks.collapsedThreads(account)) {
            RelayThreads.Totals t = RelayThreads.totals(account);
            threads = Math.max(0, t.unreadThreads);
            threadMention = t.unreadMentions > 0;
        }
        int mentions = RelayMentions.total(account);
        int n = threads + mentions;
        if (n <= 0) return null;
        return (mentions > 0 || threadMention ? "@" : "") + count(n);
    }

    private static final String[] shownBadges = new String[16];

    /** Shows the badge on the Activity tab; its content description carries it too (TalkBack, e2e). */
    public static void updateTabBadge(GlassTabView tab, int account, boolean animated) {
        if (tab == null) return;
        String badge = tabBadge(account);
        tab.setCounter(badge, false, animated);
        String title = LocaleController.getString(R.string.RelayActivityTab);
        tab.setContentDescription(badge != null ? LocaleController.formatString(R.string.RelayActivityTabUnread, badge) : title);
        if (account >= 0 && account < shownBadges.length) {
            String shown = badge != null ? badge : "";
            if (!shown.equals(shownBadges[account])) {
                shownBadges[account] = shown;
                RelayConfig.log("RelayNav", "activity tab badge account=" + account + " badge=" + shown);
            }
        }
        RelayActivityTab t = visible != null ? visible.get() : null;
        if (t != null && t.currentAccount == account) t.stripsChanged();
    }

    public static String shownTabBadge(int account) {
        return account >= 0 && account < shownBadges.length && shownBadges[account] != null ? shownBadges[account] : "";
    }

    /** The tab bar is about to show this page (a tap on Activity): a segment that has unread opens when this one has none. */
    public static void willSelectFromTabBar(@Nullable BaseFragment page) {
        if (!(page instanceof RelayActivityTab)) return;
        RelayActivityTab t = (RelayActivityTab) page;
        String current = t.selected != null ? t.selected : t.lastSegment();
        if (hasUnread(t.currentAccount, current)) return;
        for (String id : new String[]{THREADS, MENTIONS}) {
            if (!id.equals(current) && hasUnread(t.currentAccount, id)) {
                t.select(id);
                return;
            }
        }
    }

    private String lastSegment() {
        SharedPreferences p = ApplicationLoader.applicationContext.getSharedPreferences("relay_nav", Context.MODE_PRIVATE);
        String s = p.getString(PREFS_KEY + currentAccount, THREADS);
        return MENTIONS.equals(s) ? MENTIONS : THREADS;
    }

    private void rememberSegment(String id) {
        ApplicationLoader.applicationContext.getSharedPreferences("relay_nav", Context.MODE_PRIVATE).edit().putString(PREFS_KEY + currentAccount, id).apply();
    }

    public String selectedSegment() {
        return selected;
    }

    @Nullable
    public BaseFragment page(String id) {
        return pages.get(id);
    }

    @Nullable
    public BaseFragment selectedPage() {
        return selected != null ? pages.get(selected) : null;
    }

    // MARK: Lifecycle

    @Override
    public boolean onFragmentCreate() {
        order.add(THREADS);
        order.add(MENTIONS);
        selected = lastSegment();
        // The first showing (the first tap on Activity) follows the same rule as later taps: a segment with unread.
        if (!hasUnread(currentAccount, selected)) {
            for (String id : order) {
                if (!id.equals(selected) && hasUnread(currentAccount, id)) {
                    selected = id;
                    break;
                }
            }
        }
        RelayThreads.addListener(this);
        RelayMentions.addListener(this);
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        RelayThreads.removeListener(this);
        RelayMentions.removeListener(this);
        for (String id : new ArrayList<>(created)) {
            BaseFragment f = pages.get(id);
            if (f == null) continue;
            if (resumed.remove(id)) f.onPause();
            f.onFragmentDestroy();
            f.setParentLayout(null);
        }
        created.clear();
        super.onFragmentDestroy();
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    public boolean drawEdgeNavigationBar() {
        return false;
    }

    /**
     * No header of its own: each segment page draws its own ("Activity" and the team switch). The default
     * {@link org.telegram.ui.ActionBar.ActionBar} was added over the page by the tab pager and covered that header
     * with a blank band.
     */
    @Override
    public org.telegram.ui.ActionBar.ActionBar createActionBar(Context context) {
        return null;
    }

    private BaseFragment makePage(String id) {
        Bundle args = new Bundle();
        args.putBoolean("hasMainTabs", true);
        if (THREADS.equals(id)) {
            RelayThreadsActivity threads = new RelayThreadsActivity(args);
            threads.setFolderProvider(folderProvider);
            threads.setActivityHost(this);
            return threads;
        }
        RelayPostListActivity mentions = RelayPostListActivity.mentionsTab();
        mentions.setActivityHost(this);
        return mentions;
    }

    private BaseFragment ensurePage(String id) {
        BaseFragment f = pages.get(id);
        if (f == null) {
            f = makePage(id);
            pages.put(id, f);
        }
        if (!created.contains(id)) {
            f.onFragmentCreate();
            created.add(id);
        }
        f.setParentLayout(getParentLayout());
        f.setSimpleMenuOverlayHost(this);
        if (f.getFragmentView() == null && container != null) {
            f.performCreateView(container.getContext());
        }
        View v = f.getFragmentView();
        if (v != null && container != null && v.getParent() != container) {
            AndroidUtilities.removeFromParent(v);
            container.addView(v, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
            ViewCompat.requestApplyInsets(container);
        }
        if (parentGlass != null) f.setParentGlass(parentGlass, parentGlassCaptured);
        return f;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        container = new FrameLayout(context);
        // The segment pages each get the insets (a FrameLayout stops at the first child that consumes them below API 30).
        ViewCompat.setOnApplyWindowInsetsListener(container, (v, insets) -> {
            for (int i = 0; i < container.getChildCount(); i++) {
                ViewCompat.dispatchApplyWindowInsets(container.getChildAt(i), insets);
            }
            return WindowInsetsCompat.CONSUMED;
        });
        fragmentView = container;
        showSelected(false);
        return fragmentView;
    }

    private void showSelected(boolean fromUser) {
        if (container == null) return;
        BaseFragment page = ensurePage(selected);
        for (String id : order) {
            BaseFragment f = pages.get(id);
            if (f == null || f.getFragmentView() == null) continue;
            boolean on = id.equals(selected);
            f.getFragmentView().setVisibility(on ? View.VISIBLE : View.GONE);
            if (f instanceof Page) ((Page) f).activitySegmentShown(on);
            if (!on && resumed.remove(id)) f.onPause();
        }
        if (pageResumed && !resumed.contains(selected)) {
            page.onResume();
            resumed.add(selected);
        }
        stripsChanged();
        if (fromUser) RelayConfig.log("RelayNav", "activity segment " + selected);
    }

    /** Selects a segment (the strip's tap, the debug remote, the tab bar's unread hint). */
    public void select(String id) {
        if (id == null || !order.contains(id)) return;
        if (id.equals(selected)) return;
        selected = id;
        rememberSegment(id);
        showSelected(true);
    }

    @Override
    public void onResume() {
        super.onResume();
        pageResumed = true;
        visible = new java.lang.ref.WeakReference<>(this);
        RelayMentions.refreshSoon(currentAccount, 0);
        showSelected(false);
    }

    @Override
    public void onPause() {
        super.onPause();
        pageResumed = false;
        for (String id : new ArrayList<>(resumed)) {
            BaseFragment f = pages.get(id);
            if (f != null) f.onPause();
        }
        resumed.clear();
    }

    @Override
    public boolean onBackPressed(boolean invoked) {
        BaseFragment page = selectedPage();
        if (page == null) return true;
        // The segment page's header: an open menu or search closes first (the tabs only see this page's header).
        org.telegram.ui.ActionBar.SimpleActionBar bar = page.getSimpleActionBar();
        if (bar != null && bar.hasBackAction()) {
            if (invoked) bar.onBackPressed();
            return false;
        }
        return page.onBackPressed(invoked);
    }

    @Override
    public boolean isLightStatusBar() {
        BaseFragment page = selectedPage();
        return page != null ? page.isLightStatusBar() : super.isLightStatusBar();
    }

    @Override
    public void onThreadsChanged(int account) {
        if (account == currentAccount) stripsChanged();
    }

    @Override
    public void onMentionsChanged(int account) {
        if (account == currentAccount) stripsChanged();
    }

    private void stripsChanged() {
        for (BaseFragment f : pages.values()) {
            if (f instanceof Page && f.getFragmentView() != null) ((Page) f).activityStripChanged();
        }
    }

    // MARK: The strip (each page shows one under its header)

    /**
     * Builds the strip for a page: a glass pill under the page's header (where the Threads list had its team tabs),
     * added to {@code content}; the caller positions it ({@link #layoutStrip}). The list's top padding grows by
     * {@link #STRIP_DP}.
     */
    public FrameLayout attachStrip(BaseFragment page, FrameLayout content, BaseFragmentSimpleGlass glass) {
        FrameLayout box = new FrameLayout(content.getContext());
        RelayActivitySegments strip = new RelayActivitySegments(content.getContext(), page.getResourceProvider());
        strip.setListener(new RelayActivitySegments.Listener() {
            @Override
            public void onSelect(String id) {
                select(id);
            }

            @Override
            public void onReselect(String id) {
                onParentScrollToTop();
            }
        });
        box.addView(strip, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 36, Gravity.TOP));
        box.setPadding(dp(10), dp(10), dp(10), dp(10));
        box.setBackground(glass.factory.create(box)
                .setColorProvider(BlurredBackgroundProviderImpl.simpleActionBar(page.getResourceProvider()))
                .setPadding(dp(9.66f))
                .setRadius(dp(18)));
        content.addView(box, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, -4, 0, -4, 0));
        for (java.util.Iterator<java.lang.ref.WeakReference<RelayActivitySegments>> it = strips.iterator(); it.hasNext(); ) {
            RelayActivitySegments old = it.next().get();
            if (old == null || old.getParent() == null) it.remove(); // gone with its page's views
        }
        strips.add(new java.lang.ref.WeakReference<>(strip));
        strip.setSegments(segments(), selected);
        return box;
    }

    /** The list's extra top padding under the header for the strip (dp). */
    public static final int STRIP_DP = 46;

    /** Places a page's strip under its header (insetTop = the status bar). */
    public static void layoutStrip(View box, int insetTop) {
        if (box != null) box.setTranslationY(BaseFragmentSimpleGlass.getPillGlassTop(insetTop) - dp(9.66f));
    }

    /** Redraws a page's strip from the current data. */
    public void bindStrip(FrameLayout box) {
        if (box == null || box.getChildCount() == 0 || !(box.getChildAt(0) instanceof RelayActivitySegments)) return;
        ((RelayActivitySegments) box.getChildAt(0)).setSegments(segments(), selected);
    }

    /** The visible strip (debug remote: segment rects for real taps). */
    @Nullable
    public RelayActivitySegments visibleStrip() {
        for (java.util.Iterator<java.lang.ref.WeakReference<RelayActivitySegments>> it = strips.iterator(); it.hasNext(); ) {
            RelayActivitySegments s = it.next().get();
            if (s == null) {
                it.remove();
                continue;
            }
            if (s.isAttachedToWindow() && s.isShown()) return s;
        }
        return null;
    }

    // MARK: Main tab

    @Override
    public void onParentScrollToTop() {
        BaseFragment page = selectedPage();
        if (page instanceof MainTabsActivity.TabFragmentDelegate) ((MainTabsActivity.TabFragmentDelegate) page).onParentScrollToTop();
    }

    @Override
    public boolean canParentTabsSlide(MotionEvent ev, boolean forward) {
        return true;
    }

    @Override
    public GlassSourceRenderNode getGlassSource() {
        BaseFragment page = selectedPage();
        return page instanceof MainTabsActivity.TabFragmentDelegate ? ((MainTabsActivity.TabFragmentDelegate) page).getGlassSource() : null;
    }

    @Override
    public GlassSourceRenderNode getFrostedGlassSource() {
        BaseFragment page = selectedPage();
        return page instanceof MainTabsActivity.TabFragmentDelegate ? ((MainTabsActivity.TabFragmentDelegate) page).getFrostedGlassSource() : null;
    }

    @Override
    public void setParentGlass(@Nullable RectF position, @Nullable Runnable onCaptured) {
        parentGlass = position;
        parentGlassCaptured = onCaptured;
        for (BaseFragment f : pages.values()) {
            if (f.getFragmentView() != null) f.setParentGlass(position, onCaptured);
        }
    }

    @Override
    public void onThemeColorsChanged() {
        super.onThemeColorsChanged();
        for (BaseFragment f : pages.values()) {
            if (f.getFragmentView() != null) f.onThemeColorsChanged();
        }
    }

    /** Debug/e2e: segment, badges, the selected page's rows (RelayDebugTabs / DEBUG_NAV). */
    public void debugState(StringBuilder out) {
        out.append("segment\t").append(selected).append('\n');
        for (RelayActivitySegments.Segment s : segments()) {
            out.append("segment_badge_").append(s.id).append('\t').append(s.badge != null ? s.badge : "-").append('\n');
        }
    }

    public ViewGroup container() {
        return container;
    }
}
