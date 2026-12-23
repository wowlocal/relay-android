package org.telegram.relay.agent;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PixelCopy;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.GridLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.AppMorph;
import org.relaychat.agent.android.apps.AppTileView;
import org.relaychat.agent.android.apps.AppWebPage;
import org.relaychat.agent.android.apps.WidgetHost;
import org.relaychat.agent.android.apps.WidgetTheme;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.AppsComposition;
import org.relaychat.agent.apps.AppsDrawerBackdrop;
import org.relaychat.agent.apps.AppsDrawerDetents;
import org.relaychat.agent.apps.AppsDrawerModel;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.GridPacker;
import org.relaychat.agent.apps.LayoutState;
import org.relaychat.agent.apps.WidgetKey;
import org.relaychat.agent.apps.WidgetReports;
import org.relaychat.agent.relevance.RelevanceAccount;
import org.relaychat.agent.relevance.RelevanceCompose;
import org.telegram.messenger.R;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The Apps drawer (docs relay-apps-drawer.md, the owner's mock "1 · Pull up for everything"; iOS
 * {@code RelayAppsDrawerView}): a tap on the round Apps button (phones) opens a sheet over the root screen, covering the
 * tab bar, at half height with the Apps tab's first 8 icons and first 2 widgets ("Suggested"), and grows to full height
 * with search, "All apps" and "More widgets". One fresh composition at open ({@link AppsComposition}, the tab's), frozen
 * while open. Widgets show pictures (the tab's saved snapshots, refreshed one at a time after the sheet settles); the
 * web-rendered ones also get a live page of the drawer's own once the sheet has settled (never the tab's pooled pages;
 * interactive ones first, every web tile on screen up to 10, else 4: {@link AppsDrawerModel#liveLimit}), shown over the
 * tile's glass when ready. An interactive widget's taps go to its page (a button works as on the Apps tab), the page's
 * "open" opens the card; any other widget's page is only looked at (2026-12-21: a picture of the owner's watch read
 * 19:05 at 21:00), its tile keeps the tap and opens it. A saved picture older than 120 s is made again. An icon opens by its open mode (a
 * card over the drawer, or full screen with the morph, the drawer removed when the app covers it), a widget's picture
 * opens its card over the drawer. Back: the card, then the drawer (closed, no half step), then the Hub. Detents and
 * sections are the shared pure halves ({@link AppsDrawerDetents}, {@link AppsDrawerModel}). Main thread.
 */
@SuppressLint("ViewConstructor")
public final class RelayAppsDrawer extends FrameLayout implements RelayAppCard.Owner {
    private static final String TAG = "RelayAppsDrawer";
    /** Disk reads of saved pictures (quick), apart from the refreshes (a page each, seconds). */
    private static final ExecutorService READS = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "relay-drawer-reads");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private static final ExecutorService REFRESHES = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "relay-drawer-refresh");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    private final BaseFragment host;
    private final int account;
    private final RelayApps apps;
    private final ViewGroup container;
    private final View dim;
    private final Sheet sheet;
    private final TextView title;
    private final TextView hint;
    private final EditText search;
    private final DrawerList list;
    private final Adapter adapter;
    private final TextView emptyLabel;
    private final View bottomScrim;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final boolean dark;

    /** The composed items (frozen while open) and their sections now. */
    private List<AppsDrawerModel.Item> items = new ArrayList<>();
    private AppsDrawerModel model = AppsDrawerModel.of(new ArrayList<AppsDrawerModel.Item>(), null);
    private AppsDrawerDetents detents;
    private AppsDrawerDetents.Detent detent = AppsDrawerDetents.Detent.CLOSED;
    private float top;
    private ValueAnimator animator;
    private boolean closing;
    private boolean opened;
    /** A card is up over the drawer: no pan, no scroll. */
    private boolean frozen;
    private ItemOptions widgetMenu;
    private RelevanceAccount.AppsTab widgetPlan;
    private int widgetLayoutRequest;
    /** The drawer opened an app full screen: the root's pause is expected (it goes at the morph's onOpened). */
    private boolean openingFullScreen;
    private RelayAppCard card;
    private final Map<View, Integer> hiddenSiblings = new HashMap<>();
    private final Map<String, Bitmap> pictures = new HashMap<>();
    private final Set<String> stalePictures = new HashSet<>();
    private final Set<String> refreshing = new HashSet<>();
    private boolean refreshStarted;
    private GridItem morphHidden;
    private final int closeActionId = View.generateViewId();
    private final List<String> log = new ArrayList<>();
    /** The drawer's own live pages of interactive widgets (by item key, in drawer order), and where they wait off a tile. */
    private final Map<String, Live> live = new LinkedHashMap<>();
    private final FrameLayout liveHolder;

    // MARK: Open / close

    /** The drawer shown over {@code container}, or null. */
    public static RelayAppsDrawer shown(View container) {
        if (!(container instanceof ViewGroup)) return null;
        ViewGroup g = (ViewGroup) container;
        for (int i = g.getChildCount() - 1; i >= 0; i--) {
            View v = g.getChildAt(i);
            if (v instanceof RelayAppsDrawer && !((RelayAppsDrawer) v).closing) return (RelayAppsDrawer) v;
        }
        return null;
    }

    /** The drawer's card when it is what the person sees (the agent's top page), or null. */
    static RelayAppCard topCard(int account) {
        RelayAppsDrawer d = current();
        if (d == null || d.account != account || d.card == null || !d.card.isOpen()) return null;
        return org.telegram.ui.LaunchActivity.getSafeLastFragment() == d.host ? d.card : null;
    }

    private static RelayAppsDrawer closingIn(View container) {
        if (!(container instanceof ViewGroup)) return null;
        ViewGroup g = (ViewGroup) container;
        for (int i = g.getChildCount() - 1; i >= 0; i--) {
            View v = g.getChildAt(i);
            if (v instanceof RelayAppsDrawer && ((RelayAppsDrawer) v).closing && v.isAttachedToWindow()) return (RelayAppsDrawer) v;
        }
        return null;
    }

    /** The account's drawer on screen now (the debug remote), or null. */
    public static RelayAppsDrawer current() {
        RelayAppsDrawer d = last != null ? last.get() : null;
        return d != null && !d.closing && d.isAttachedToWindow() ? d : null;
    }

    private static WeakReference<RelayAppsDrawer> last;

    /**
     * Phones only: the device's smallest width (the largest display's, so a foldable's inner screen counts as a tablet)
     * under 600 dp. A phone in landscape keeps the drawer (its compact height gives the full detent only, as iOS); a
     * tablet's tap on the Apps button opens the tab.
     */
    public static boolean usesDrawer(Context context) {
        android.content.res.Configuration c = context.getResources().getConfiguration();
        return RelayApps.largestDisplaySmallestWidthDp(c) < 600;
    }

    /** Opens the drawer over the root screen's {@code container} (the Apps button's tap). Null: not possible. */
    public static RelayAppsDrawer open(BaseFragment host, FrameLayout container) {
        if (host == null || container == null || host.getParentActivity() == null) return null;
        RelayAgentCoordinator c = RelayAgentCoordinator.of(host.getCurrentAccount());
        if (c == null || c.apps == null) return null;
        RelayAppsDrawer existing = shown(container);
        if (existing != null) return existing;
        // The drawer and the Hub exclude each other.
        org.telegram.relay.hub.RelayHubPanel.closeIfOpen(container, true);
        RelayAppsDrawer d = new RelayAppsDrawer(host, container, c.apps);
        container.addView(d, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        last = new WeakReference<>(d);
        d.load();
        return d;
    }

    /** Closes the drawer over {@code container} (the Hub opening, the tabs going away). */
    public static void closeIn(View container, boolean animated) {
        RelayAppsDrawer d = shown(container);
        if (d != null) d.close(animated);
    }

    /**
     * Back on the root screen (MainTabsActivity, before the Hub): the drawer's card collapses, else the drawer closes (no
     * half step). {@code invoked} false is the predictive-back probe: it only reports.
     */
    public static boolean onBack(View container, boolean invoked) {
        RelayAppsDrawer d = shown(container);
        if (d == null) {
            // Back during the close animation is the drawer's too (it does not fall through to the Hub or the tabs).
            RelayAppsDrawer closingOne = closingIn(container);
            return closingOne != null;
        }
        if (invoked) {
            if (d.card != null && d.card.isOpen()) d.card.collapse();
            else d.close(true);
        }
        return true;
    }

    private static final long LINK_OPENS_MS = 3_000;
    private long linkOpenedAt = -LINK_OPENS_MS;

    @Override
    public void linkOpening() {
        linkOpenedAt = android.os.SystemClock.uptimeMillis();
    }

    /** The root screen paused (a push): a drawer that did not start it goes at once. */
    public static void hostPaused(View container) {
        RelayAppsDrawer d = shown(container);
        if (d == null || d.openingFullScreen) return;
        // The app going to the background pauses the root too: only a screen pushed over it closes the drawer.
        if (org.telegram.ui.LaunchActivity.getSafeLastFragment() == d.host) return;
        // A link of the drawer's that pushed a screen (a signed-in server's link opens its chat; the browser is a sheet and
        // pauses nothing): the drawer, with its card, is there again when that closes. Once per link.
        boolean ownLink = android.os.SystemClock.uptimeMillis() - d.linkOpenedAt < LINK_OPENS_MS;
        d.linkOpenedAt = -LINK_OPENS_MS;
        if (ownLink) return;
        // The drawer's card going full screen (⤢) pushes too: the drawer goes when the app covers it (cardGone).
        if (d.card != null && d.card.isHandingOff()) return;
        if (d.card != null && d.card.isOpen()) d.card.collapseNow();
        d.removeNow("a screen was pushed");
    }

    private RelayAppsDrawer(BaseFragment host, FrameLayout container, RelayApps apps) {
        super(container.getContext());
        this.host = host;
        this.account = host.getCurrentAccount();
        this.apps = apps;
        this.container = container;
        Context context = getContext();
        dark = Theme.isCurrentThemeDark();
        setClipChildren(false);
        // Live widget pages not on a tile (their tile scrolled off) wait here, laid out at their size, nearly transparent
        // (WidgetHost's holder): a page off the window would not run as one on screen.
        liveHolder = new FrameLayout(context);
        liveHolder.setAlpha(0.01f);
        liveHolder.setClickable(false);
        liveHolder.setFocusable(false);
        liveHolder.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        addView(liveHolder, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        // The blurred backdrop (pass 6, MUST B): one picture of what the drawer covers, blurred once and faded with the
        // sheet's progress (a blur radius changed per frame re-blurred the whole screen every frame).
        backdrop = new android.widget.ImageView(context);
        backdrop.setScaleType(android.widget.ImageView.ScaleType.FIT_XY);
        backdrop.setAlpha(0f);
        backdrop.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(backdrop, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        // The full detent's blur when it differs from the half's (AppsDrawerBackdrop): over the half's, faded in towards full.
        backdropFull = new android.widget.ImageView(context);
        backdropFull.setScaleType(android.widget.ImageView.ScaleType.FIT_XY);
        backdropFull.setAlpha(0f);
        backdropFull.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(backdropFull, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        dim = new View(context);
        dim.setBackgroundColor(0xFF000000);
        dim.setAlpha(0f);
        dim.setOnClickListener(v -> close(true));
        dim.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(dim, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        sheet = new Sheet(context);
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        View handle = new View(context);
        GradientDrawable hd = new GradientDrawable();
        hd.setCornerRadius(dp(3));
        hd.setColor(dark ? 0x59FFFFFF : 0x33000000);
        handle.setBackground(hd);
        handle.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        column.addView(handle, LayoutHelper.createLinear(40, 5, Gravity.CENTER_HORIZONTAL, 0, 8, 0, 8));
        int text = dark ? 0xFFFFFFFF : 0xFF111216;
        int secondary = dark ? 0x80FFFFFF : 0x8A000000;
        title = new TextView(context);
        title.setText(LocaleController.getString(R.string.RelayAppsTab));
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 17);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(text);
        title.setGravity(Gravity.CENTER);
        column.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        hint = new TextView(context);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        hint.setTextColor(secondary);
        hint.setGravity(Gravity.CENTER);
        hint.setSingleLine(true);
        column.addView(hint, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 18));
        search = new EditText(context);
        search.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        search.setTextColor(text);
        search.setHintTextColor(secondary);
        search.setSingleLine(true);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        search.setPadding(dp(12), 0, dp(12), 0);
        GradientDrawable sd = new GradientDrawable();
        sd.setCornerRadius(dp(12));
        sd.setColor(dark ? 0x1AFFFFFF : 0x12000000);
        search.setBackground(sd);
        search.setVisibility(GONE);
        // A clear button while there is text (A8, as iOS).
        final android.graphics.drawable.Drawable clear = context.getResources().getDrawable(org.telegram.messenger.R.drawable.msg_clear_input).mutate();
        clear.setColorFilter(new android.graphics.PorterDuffColorFilter(secondary, android.graphics.PorterDuff.Mode.SRC_IN));
        clear.setBounds(0, 0, dp(20), dp(20));
        search.setOnTouchListener((v, ev) -> {
            if (ev.getActionMasked() == MotionEvent.ACTION_UP && search.length() > 0 && ev.getX() > v.getWidth() - dp(40)) {
                search.setText("");
                return true;
            }
            return false;
        });
        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            @Override
            public void afterTextChanged(Editable s) {
                search.setCompoundDrawables(null, null, s.length() > 0 ? clear : null, null);
                applyModel(AppsDrawerModel.of(items, s.toString()));
            }
        });
        column.addView(search, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 38, 16, 8, 16, 0));
        list = new DrawerList(context);
        GridLayoutManager glm = new GridLayoutManager(context, 4);
        adapter = new Adapter();
        glm.setSpanSizeLookup(new GridLayoutManager.SpanSizeLookup() {
            @Override
            public int getSpanSize(int position) {
                int t = adapter.getItemViewType(position);
                return t == Row.ICON ? 1 : 4; // a widget row is a band of the Apps tab's grid, the full width
            }
        });
        list.setLayoutManager(glm);
        list.setAdapter(adapter);
        list.setItemAnimator(null);
        list.setClipToPadding(false);
        list.setOverScrollMode(OVER_SCROLL_NEVER);
        // Rows scrolled under the header fade instead of a hard cut (review 3); only the top edge fades.
        list.setVerticalFadingEdgeEnabled(true);
        list.setFadingEdgeLength(dp(18));
        list.setPadding(dp(10), dp(4), dp(10), dp(16));
        column.addView(list, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));
        sheet.addView(column, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        emptyLabel = new TextView(context);
        emptyLabel.setText(LocaleController.getString(R.string.RelayAppsDrawerEmpty));
        emptyLabel.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        emptyLabel.setTextColor(secondary);
        emptyLabel.setGravity(Gravity.CENTER);
        emptyLabel.setVisibility(GONE);
        sheet.addView(emptyLabel, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP, 24, 110, 24, 0));
        addView(sheet, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP));
        // The sheet frosted behind a card: a blurred picture of it over it, faded in and out (MUST B).
        frost = new android.widget.ImageView(context);
        frost.setScaleType(android.widget.ImageView.ScaleType.FIT_XY);
        frost.setAlpha(0f);
        frost.setVisibility(GONE);
        frost.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        frost.setOutlineProvider(sheet.getOutlineProvider());
        frost.setClipToOutline(true);
        addView(frost, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT, Gravity.TOP));
        // The bottom scrim (A5): content fades out under the gesture handle instead of running under it.
        bottomScrim = new View(context);
        // Solid under the navigation bar (the gesture handle never crosses text), then a gradient above it (A5).
        bottomScrim.setBackground(new GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP,
                dark ? new int[]{0xFF201E34, 0xFF201E34, 0x00201E34} : new int[]{0xFFE9E8F3, 0xFFE9E8F3, 0x00E9E8F3}));
        bottomScrim.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        bottomScrim.setAlpha(0f);
        addView(bottomScrim, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 40, Gravity.BOTTOM));
        sheet.setVisibility(INVISIBLE);
        setupAccessibility();
    }

    /** One fresh composition on the apps lane (the relevance engine), then the sheet opens at its first detent. */
    private void load() {
        // The pictures of the theme shown now (Fable A-N1): the host's theme follows Relay's before anything is read.
        apps.widgets.setTheme(RelayApps.widgetTheme());
        final boolean tablet = RelayApps.largestDisplaySmallestWidthDp(getResources().getConfiguration()) >= 600;
        final long started = android.os.SystemClock.elapsedRealtime();
        final Runnable[] fallback = new Runnable[1];
        final boolean[] done = new boolean[1];
        apps.onLane(() -> {
            AppsComposition.Result r;
            try {
                r = AppsComposition.compose(apps.relevance, apps.sync, tablet);
            } catch (RuntimeException e) {
                r = null;
            }
            final AppsComposition.Result made = r;
            AndroidUtilities.runOnUIThread(() -> {
                if (done[0]) return;
                done[0] = true;
                main.removeCallbacks(fallback[0]);
                note("composed in " + (android.os.SystemClock.elapsedRealtime() - started) + " ms" + (made == null ? " (failed: the layout)" : ""));
                show(made);
            });
        });
        // The lane busy: the layout as it is after 400 ms (fail open), so the tap always answers.
        fallback[0] = () -> {
            if (done[0]) return;
            done[0] = true;
            note("composition late: the layout");
            show(null);
        };
        main.postDelayed(fallback[0], 400);
    }

    private void show(AppsComposition.Result r) {
        if (closing) return;
        LayoutState layout = apps.sync.layout();
        List<GridItem> base = AppsComposition.base(layout);
        List<GridItem> shownItems = r != null ? r.items : base;
        widgetPlan = r != null ? r.plan : null;
        items = itemsOf(shownItems, base, widgetPlan, layout);
        applyModel(AppsDrawerModel.of(items, null));
        post(() -> {
            if (closing) return;
            makeDetents();
            hideSiblings(true);
            // The backdrop's picture first: the window as it is now (the drawer shows nothing yet).
            takeBackdrop();
            placeSheet(detents.closedY);
            sheet.setVisibility(VISIBLE);
            if (Build.VERSION.SDK_INT >= 28) sheet.setAccessibilityPaneTitle(LocaleController.getString(R.string.RelayAppsTab));
            animateTo(detents.opening(), 0);
            opened = true;
            // TalkBack: the siblings are hidden now; focus goes to the sheet's header (it would be lost otherwise).
            title.postDelayed(() -> {
                if (closing) return;
                title.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
                title.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED);
            }, 350);
        });
    }

    /** The drawer's items: the composed ones in order, then those only search reaches (hidden icons, relevance-hidden). */
    private List<AppsDrawerModel.Item> itemsOf(List<GridItem> shownItems, List<GridItem> base, RelevanceAccount.AppsTab plan, LayoutState layout) {
        List<AppsDrawerModel.Item> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (GridItem it : shownItems) {
            AppsDrawerModel.Item i = item(it, layout, false, false);
            if (i != null && seen.add(i.key)) out.add(i);
        }
        if (plan != null) {
            Set<String> hidden = new HashSet<>();
            for (RelevanceCompose.Hidden h : plan.hidden) hidden.add(h.key);
            for (GridItem it : base) {
                if (!hidden.contains(RelevanceAccount.key(it))) continue;
                AppsDrawerModel.Item i = item(it, layout, false, true);
                if (i != null && seen.add(i.key)) out.add(i);
            }
        }
        for (AppSummary a : apps.sync.apps()) {
            GridItem it = GridItem.app(a.id);
            if (seen.contains(RelevanceAccount.key(it))) continue;
            AppsDrawerModel.Item i = item(it, layout, true, false);
            if (i != null && seen.add(i.key)) out.add(i);
        }
        return out;
    }

    private AppsDrawerModel.Item item(GridItem it, LayoutState layout, boolean hiddenIcon, boolean relevanceHidden) {
        String key = RelevanceAccount.key(it);
        if (it.type == GridItem.Type.BROWSER) return new AppsDrawerModel.Item(key, AppsDrawerModel.Kind.BROWSER, LocaleController.getString(R.string.RelayAppsBrowser), null, hiddenIcon, relevanceHidden, it);
        AppSummary app = apps.sync.app(it.app);
        if (app == null) return null;
        if (it.type == GridItem.Type.WIDGET) {
            AppManifest.Widget spec = layout != null ? layout.widget(it.app, it.widget) : null;
            if (spec == null) return null;
            return new AppsDrawerModel.Item(key, AppsDrawerModel.Kind.WIDGET, spec.name, app.name, hiddenIcon, relevanceHidden, it, false, it.size);
        }
        // A widget-only app (no page) is never a search result (the shared rule).
        return new AppsDrawerModel.Item(key, AppsDrawerModel.Kind.APP, app.name, null, hiddenIcon, relevanceHidden, it, !apps.sync.hasPage(it.app));
    }

    /** The model's pull-up hint in the app's language: "Pull up for all N apps and M widgets". */
    private static String pullUpHint(AppsDrawerModel m) {
        return LocaleController.formatString(R.string.RelayAppsPullUpHint, LocaleController.formatPluralString("RelayAppsHintApps", m.appCount),
                LocaleController.formatPluralString("RelayAppsHintWidgets", m.widgetCount));
    }

    /** An item's shown name: the Browser in the app's language (the shared model names it in English). */
    static String displayName(AppsDrawerModel.Item i) {
        return i.kind == AppsDrawerModel.Kind.BROWSER ? LocaleController.getString(R.string.RelayAppsBrowser) : i.name;
    }

    /** A badge key from the manager ("New", "Updated") as shown; other values as they are. */
    static String badgeText(String key) {
        if ("New".equalsIgnoreCase(key)) return LocaleController.getString(R.string.RelayAppsBadgeNew);
        if ("Updated".equalsIgnoreCase(key)) return LocaleController.getString(R.string.RelayAppsBadgeUpdated);
        return key;
    }

    /** The search field shows at full (at least 17 visible icons, AppsDrawerModel.searchable). */
    private boolean searchEnabled;

    private void applyModel(AppsDrawerModel m) {
        model = m;
        searchEnabled = m.searchable;
        hint.setText(m.hint != null ? pullUpHint(m) : "");
        if (m.query.isEmpty()) search.setHint(LocaleController.formatPluralString("RelayAppsSearch", m.appCount));
        adapter.build(m);
        emptyLabel.setText(LocaleController.getString(m.query.isEmpty() ? R.string.RelayAppsDrawerEmpty : R.string.RelayAppsNothingFound));
        emptyLabel.setVisibility(m.empty ? VISIBLE : GONE);
        loadPictures();
    }

    public void close(boolean animated) {
        if (closing) return;
        if (widgetMenu != null) widgetMenu.dismiss();
        closingRequested = true; // a card collapsing now must not restart refreshes
        if (card != null && card.isOpen()) card.collapseNow();
        AndroidUtilities.hideKeyboard(search);
        if (!animated || detents == null) {
            removeNow("close");
            return;
        }
        animateTo(AppsDrawerDetents.Detent.CLOSED, 0);
    }

    private void removeNow(String why) {
        if (animator != null) animator.cancel();
        closing = true;
        note("removed: " + why);
        apps.widgets.removePictureListener(pictureWatch);
        releaseLive();
        clearBlur();
        releasePictures();
        hideSiblings(false);
        AndroidUtilities.hideKeyboard(search);
        AndroidUtilities.removeFromParent(this);
    }

    private final android.view.ViewTreeObserver.OnGlobalLayoutListener insetWatch = this::updateBottomInset;

    /** A theme change while it is up: the drawer comes back in the new theme at the same detent (its colours are set once). */
    private final org.telegram.messenger.NotificationCenter.NotificationCenterDelegate themeWatch = (id, account, args) -> {
        if (id != org.telegram.messenger.NotificationCenter.didSetNewTheme || closing || Theme.isCurrentThemeDark() == RelayAppsDrawer.this.dark) return;
        final AppsDrawerDetents.Detent at = detent;
        final BaseFragment h = RelayAppsDrawer.this.host;
        final ViewGroup parent = RelayAppsDrawer.this.container;
        final FrameLayout c = parent instanceof FrameLayout ? (FrameLayout) parent : null;
        if (card != null && card.isOpen()) card.collapseNow();
        removeNow("theme changed");
        if (c == null) return;
        AndroidUtilities.runOnUIThread(() -> {
            RelayAppsDrawer again = open(h, c);
            if (again != null && at == AppsDrawerDetents.Detent.FULL) again.postDelayed(() -> again.debugDetent("full"), 700);
        });
    };

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        retakePictures(w, h, oldw, oldh);
        // The widgets' bands follow the width (the tab's metrics for it).
        if (oldw > 0 && w != oldw && !closing) post(() -> {
            if (!closing) adapter.build(model);
        });
        // A rotation (configChanges keeps the activity): new detents; the sheet goes to its detent there at once.
        if (oldh > 0 && h != oldh && detents != null && !closing) {
            post(() -> {
                if (closing) return;
                if (animator != null) animator.cancel();
                makeDetents();
                AppsDrawerDetents.Detent d = detents.has(detent) ? detent : detents.opening();
                placeSheet(detents.y(d));
                settled(d);
            });
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        getViewTreeObserver().addOnGlobalLayoutListener(insetWatch);
        apps.widgets.addPictureListener(pictureWatch);
        org.telegram.messenger.NotificationCenter.getGlobalInstance().addObserver(themeWatch, org.telegram.messenger.NotificationCenter.didSetNewTheme);
    }

    /** The keyboard's height (search) as the list's bottom inset, else the navigation bar's. */
    private void updateBottomInset() {
        int bottom = safeInsets()[1];
        if (Build.VERSION.SDK_INT >= 30 && getRootWindowInsets() != null) {
            bottom = Math.max(bottom, getRootWindowInsets().getInsets(android.view.WindowInsets.Type.ime()).bottom);
        }
        // The sheet is as tall as full: its bottom is the window's; at half the lower part is off screen.
        int want = bottom + dp(16);
        if (list.getPaddingBottom() != want) list.setPadding(dp(10), dp(4), dp(10), want);
    }

    @Override
    protected void onDetachedFromWindow() {
        if (widgetMenu != null) widgetMenu.dismiss();
        getViewTreeObserver().removeOnGlobalLayoutListener(insetWatch);
        apps.widgets.removePictureListener(pictureWatch);
        org.telegram.messenger.NotificationCenter.getGlobalInstance().removeObserver(themeWatch, org.telegram.messenger.NotificationCenter.didSetNewTheme);
        super.onDetachedFromWindow();
        // Its screen went away with the drawer up (a push removed the root's view, the tabs recreated): nothing keeps
        // it, nor its card; it leaves the container so nothing finds a dead drawer there later.
        if (animator != null) animator.cancel();
        closing = true;
        releaseLive();
        clearBlur();
        releasePictures();
        hideSiblings(false);
        if (card != null && card.isOpen()) card.collapseNow();
        final ViewGroup parent = getParent() instanceof ViewGroup ? (ViewGroup) getParent() : null;
        if (parent != null) main.post(() -> {
            if (getParent() == parent) parent.removeView(this);
        });
    }

    // MARK: Geometry

    private void makeDetents() {
        int h = getHeight() > 0 ? getHeight() : container.getHeight();
        int[] safe = safeInsets();
        android.content.res.Configuration c = getResources().getConfiguration();
        boolean compactHeight = c.screenHeightDp < 480;
        // In px: the rule is unit-free (fractions of the window, a projection time, a band over the window's height)
        // except full's 8 (dp): passed as safeTop + dp(8) - 8.
        // "Everything fits" (the model: ≤ 8 apps, ≤ 2 widgets) keeps one detent only when its content really fits the
        // half's 62% cap; otherwise a full detent stays so nothing is cut off (a short phone, a large font).
        // The bottom fade's height first: the half detent's content ends above it, so it never washes out the top
        // widgets' lower part (Fable final pass: ~80 px of the two widgets sat under it at half).
        int scrimH = Math.max(dp(40), safe[1] * 2 + dp(24)); // the solid half covers the navigation bar
        int extra = Math.max(0, scrimH - safe[1] - dp(18)) + dp(4);
        // Half: Suggested and the top widgets' FIRST band (owner 2026-12-07: an M or L there shows whole, within 45–80%,
        // the shared fixture's rule); the rest of the top widgets come with a pull up.
        int contentHalf = contentHalfPx(1) + extra;
        // One detent only when everything (all the top widgets' bands) fits that half.
        boolean single = model.singleDetent && contentHalfPx() + extra + safe[1] <= AppsDrawerDetents.halfHeight(h, safe[1], (float) contentHalf) + 0.5f;
        detents = new AppsDrawerDetents(h, safe[0] + dp(8) - 8, safe[1], (float) contentHalf, compactHeight, single);
        LayoutParams lp = (LayoutParams) sheet.getLayoutParams();
        int sheetH = Math.round(h - (detents.has(AppsDrawerDetents.Detent.FULL) ? detents.fullY : detents.halfY));
        if (lp.height != sheetH) {
            lp.height = sheetH;
            sheet.setLayoutParams(lp);
        }
        list.setPadding(dp(10), dp(4), dp(10), safe[1] + dp(16));
        LayoutParams sl = (LayoutParams) bottomScrim.getLayoutParams();
        if (sl.height != scrimH) {
            sl.height = scrimH;
            bottomScrim.setLayoutParams(sl);
        }
    }

    /** {top (the status bar), bottom (the navigation bar)} px. */
    private int[] safeInsets() {
        int topInset = AndroidUtilities.statusBarHeight;
        int bottom = 0;
        if (Build.VERSION.SDK_INT >= 23 && getRootWindowInsets() != null) {
            topInset = Math.max(topInset, getRootWindowInsets().getSystemWindowInsetTop());
            bottom = getRootWindowInsets().getSystemWindowInsetBottom();
        }
        return new int[]{topInset, bottom};
    }

    /** The content through all the top widgets (without the bottom inset), px. */
    private int contentHalfPx() {
        return contentHalfPx(Integer.MAX_VALUE);
    }

    /** The content through the first {@code bandsAtMost} bands of the top widgets, px. */
    private int contentHalfPx(int bandsAtMost) {
        int header = dp(8 + 5 + 8) + Math.max(dp(22), title.getLineHeight()) + dp(18);
        int icons = model.suggested.size();
        int rows = (icons + 3) / 4;
        int h = header + dp(4) + dp(36) + rows * dp(ICON_ROW_DP);
        List<Band> top = widgetBands(model)[0];
        // Through the band's bottom and the row gap under it (header + the first band's bottom + 16).
        for (int i = 0; i < top.size() && i < bandsAtMost; i++) h += bandRowPx(top.get(i));
        return top.isEmpty() ? h + dp(12) : h;
    }

    private static final int ICON_ROW_DP = 104; // the icon, two lines of name

    // MARK: Widget sizes (owner 2026-12-07: "the widget sizes should be the same on the all apps page and in drawer")

    /**
     * Widgets packed as on the Apps tab: each at its own size in this device's layout (S, M, L), with the tab's
     * {@link GridPacker} and metrics for this width (so a tile is exactly the tab's), in rows of the packing that no
     * widget spans out of ({@link GridPacker.Layout#bands()}). Each band is one row of the list.
     */
    static final class Band {
        final List<AppsDrawerModel.Item> items = new ArrayList<>();
        /** {x (from the grid's left), y (from the band's top), w, h} in dp, one per item. */
        final List<float[]> frames = new ArrayList<>();
        final List<AppManifest.Size> sizes = new ArrayList<>();
        /** The grid's width and the band's height (dp). */
        float gridWidth;
        float height;
    }

    /** The grid's metrics for the drawer's width: the Apps tab's for the same window width (its side gutters). */
    private GridPacker.Metrics gridMetrics() {
        int w = getWidth() > 0 ? getWidth() : container.getWidth();
        if (w <= 0) w = getResources().getDisplayMetrics().widthPixels;
        return org.relaychat.agent.android.apps.AppsGridView.metricsFor(w, AndroidUtilities.density);
    }

    /**
     * {Top, More} as bands: the model splits the widgets by whole bands of one widget-only packing (2026-12-07 S1:
     * at least 2 widgets in Top); each part packed on its own lays out exactly as in that packing (Top's bands are
     * whole, so nothing of More back-fills them).
     */
    @SuppressWarnings("unchecked")
    private List<Band>[] widgetBands(AppsDrawerModel m) {
        return new List[]{bands(m.topWidgets), bands(m.moreWidgets)};
    }

    private List<Band> bands(List<AppsDrawerModel.Item> widgets) {
        List<Band> out = new ArrayList<>();
        if (widgets.isEmpty()) return out;
        GridPacker.Metrics m = gridMetrics();
        List<GridItem> grid = new ArrayList<>();
        for (AppsDrawerModel.Item i : widgets) grid.add((GridItem) i.tag);
        GridPacker.Layout layout = GridPacker.Layout.of(m, grid, 0);
        for (int[] rows : layout.bands()) {
            Band b = new Band();
            b.gridWidth = m.width;
            float top = layout.rowTop(rows[0]);
            b.height = layout.bandHeight(rows[0], rows[1]);
            for (int i = 0; i < grid.size(); i++) {
                GridPacker.Placement p = layout.placements.get(i);
                if (p.row < rows[0] || p.row > rows[1]) continue;
                float[] f = layout.frame(i, m.width, grid.get(i).size);
                b.items.add(widgets.get(i));
                b.sizes.add(grid.get(i).size);
                b.frames.add(new float[]{f[0], f[1] - top, f[2], f[3]});
            }
            out.add(b);
        }
        return out;
    }

    /** A band's row in the list: the band and the row gap under it (the tab's), px. */
    private int bandRowPx(Band b) {
        return Math.round((b.height + GridPacker.Metrics.ROW_GAP) * AndroidUtilities.density);
    }

    private void placeSheet(float y) {
        top = y;
        sheet.setTranslationY(y);
        float span = detents != null ? detents.closedY - detents.lowestY() : 1;
        float p = detents != null ? Math.max(0, Math.min(1, (detents.closedY - y) / Math.max(1, span))) : 0;
        float toFull = towardsFull(y);
        blur(p, toFull);
        // The design call's dim (black, no tint), times the progress; the stronger one when nothing blurs.
        dim.setAlpha(BACKDROP.dim(dark, p, toFull, blurs()));
        // The search field and the hint trade places towards full.
        bottomScrim.setAlpha(p);
        if (detents != null && detents.has(AppsDrawerDetents.Detent.FULL) && detents.has(AppsDrawerDetents.Detent.HALF)) {
            float f = Math.max(0, Math.min(1, (detents.halfY - y) / Math.max(1, detents.halfY - detents.fullY)));
            hint.setAlpha(1 - f);
            // Its row collapses on the way to full (A7): no empty band between "Apps" and the list.
            ViewGroup.LayoutParams hl = hint.getLayoutParams();
            int want = Math.round(dp(18) * (1 - f));
            if (hl != null && hl.height != want) {
                hl.height = want;
                hint.setLayoutParams(hl);
            }
        }
    }

    private float blurApplied = -1;
    private android.widget.ImageView backdrop;
    private android.widget.ImageView backdropFull;
    private android.widget.ImageView frost;
    private boolean backdropTaken;
    /** The last progress shown ({@link #placeSheet}): a retaken picture fades to it. */
    private float lastShown, lastTowardsFull;

    /** The backdrop's blur and dim (owner 2026-12-07: "background blur is to much"; Fable's design call). */
    static final AppsDrawerBackdrop BACKDROP = AppsDrawerBackdrop.DESIGN;

    /** 0 at half → 1 at full (0 without both). */
    private float towardsFull(float y) {
        if (detents == null || !detents.has(AppsDrawerDetents.Detent.FULL) || !detents.has(AppsDrawerDetents.Detent.HALF)) return 0f;
        return Math.max(0, Math.min(1, (detents.halfY - y) / Math.max(1, detents.halfY - detents.fullY)));
    }

    /** Something blurs the backdrop (a picture, or the live views' RenderEffect): the lighter dim goes with it. */
    private boolean blurs() {
        return backdrop.getDrawable() != null || liveBlur || backdropPending;
    }

    /**
     * A blurred picture of {@code views} (drawn at their places in {@code w} × {@code h}), made small and blurred once
     * (cheap to show and to fade); null when it cannot be drawn in software.
     */
    private static Bitmap blurredPicture(java.util.List<View> views, int w, int h, int shrink, int radius, boolean atPlace) {
        Bitmap b = smallPicture(views, w, h, shrink, atPlace);
        if (b != null) org.telegram.messenger.Utilities.stackBlurBitmap(b, radius);
        return b;
    }

    /** {@link #blurredPicture} without the blur (main thread: the views draw); the blur can then run elsewhere. */
    private static Bitmap smallPicture(java.util.List<View> views, int w, int h, int shrink, boolean atPlace) {
        if (w <= 0 || h <= 0) return null;
        try {
            Bitmap b = Bitmap.createBitmap(Math.max(1, w / shrink), Math.max(1, h / shrink), Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            c.scale(1f / shrink, 1f / shrink);
            for (View v : views) {
                if (v.getVisibility() != VISIBLE || v.getAlpha() <= 0f) continue;
                int save = c.save();
                if (atPlace) c.translate(v.getLeft() + v.getTranslationX(), v.getTop() + v.getTranslationY());
                v.draw(c);
                c.restoreToCount(save);
            }
            return b;
        } catch (Throwable t) {
            android.util.Log.w(TAG, "blurred picture: " + t);
            return null;
        }
    }

    /**
     * The backdrop blur (the spec, the mock's frosted backdrop): what the drawer covers (the root's other children: the
     * pages and the tab bar), a picture blurred once and faded in with the sheet's progress, all in by 60% of the way
     * (pass 6: the per-frame radius re-blurred the screen each frame). The radius and the dim are the design call's
     * ({@link AppsDrawerBackdrop}: about 8 dp; the stack blur's radius on the 1/8 picture follows the density). A
     * software picture: any API level; where it cannot be drawn, the live views blurred with a RenderEffect (12+).
     */
    private void blur(float p, float towardsFull) {
        lastShown = p;
        lastTowardsFull = towardsFull;
        float a = closing && p <= 0.001f ? 0 : AppsDrawerBackdrop.pictureAlpha(p);
        if (!backdropTaken && a > 0f) {
            // Not taken before the sheet showed (a re-take after a size change): the live views blurred instead (a
            // window copy now would hold the sheet).
            backdropTaken = true;
            liveBlurCovered();
        }
        backdrop.setAlpha(a);
        backdropFull.setAlpha(backdropFull.getDrawable() != null ? a * Math.max(0, Math.min(1, towardsFull)) : 0f);
        blurApplied = dp(AppsDrawerBackdrop.renderEffectDp(BACKDROP.at(dark, towardsFull).blurDp)) * a;
    }

    /** The backdrop picture's luma standard deviation (0–255; -1 without one): a blank picture shows as ~0 (debug). */
    private float backdropVariance = -1f;
    private volatile float frostVariance = -1f;
    private String backdropSource = "none";
    /** The window copy is on its way (the lighter dim meanwhile: it lands within a frame or two). */
    private boolean backdropPending;
    private static final java.util.concurrent.ExecutorService BACKDROP_WORK = java.util.concurrent.Executors.newSingleThreadExecutor();

    /**
     * The backdrop picture: the window as it is composited (PixelCopy), taken before the sheet shows, made 1/8 in three
     * halvings and stack-blurred once off the main thread (Fable, 2026-12-07 MUST: a software draw of the covered
     * views came out blank, the page colour only: the pager's pages, RecyclerViews and RenderNodes do not draw into a
     * software canvas). Where PixelCopy is not there or fails: the covered views blurred live (RenderEffect, 12+);
     * before 12 the stronger dim alone.
     */
    private void takeBackdrop() {
        if (backdropTaken) return;
        backdropTaken = true;
        android.app.Activity activity = host.getParentActivity();
        int w = container.getWidth(), h = container.getHeight();
        if (Build.VERSION.SDK_INT < 26 || activity == null || activity.getWindow() == null || w <= 0 || h <= 0) {
            liveBlurCovered();
            return;
        }
        int[] loc = new int[2];
        container.getLocationInWindow(loc);
        final Rect src = new Rect(loc[0], loc[1], loc[0] + w, loc[1] + h);
        final Bitmap shot;
        try {
            shot = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        } catch (Throwable t) {
            liveBlurCovered();
            return;
        }
        final boolean wasDark = dark;
        backdropPending = true;
        try {
            PixelCopy.request(activity.getWindow(), src, shot, result -> {
                if (result != PixelCopy.SUCCESS || closing) {
                    backdropPending = false;
                    shot.recycle();
                    if (!closing) liveBlurCovered();
                    return;
                }
                BACKDROP_WORK.execute(() -> {
                    Bitmap small = eighth(shot);
                    Bitmap other = small != null && !BACKDROP.oneBlur(wasDark) ? small.copy(Bitmap.Config.ARGB_8888, true) : null;
                    if (small != null) {
                        int r = AppsDrawerBackdrop.stackRadius(BACKDROP.half(wasDark).blurDp, AndroidUtilities.density);
                        if (r > 0) org.telegram.messenger.Utilities.stackBlurBitmap(small, r);
                    }
                    if (other != null) {
                        int r = AppsDrawerBackdrop.stackRadius(BACKDROP.full(wasDark).blurDp, AndroidUtilities.density);
                        if (r > 0) org.telegram.messenger.Utilities.stackBlurBitmap(other, r);
                    }
                    final float variance = small != null ? lumaDeviation(small) : -1f;
                    AndroidUtilities.runOnUIThread(() -> {
                        backdropPending = false;
                        if (closing || small == null) {
                            if (!closing) liveBlurCovered();
                            return;
                        }
                        backdrop.setImageBitmap(small);
                        if (other != null) backdropFull.setImageBitmap(other);
                        backdropVariance = variance;
                        backdropSource = "pixelcopy";
                        blur(lastShown, lastTowardsFull);
                    });
                });
            }, main);
        } catch (RuntimeException e) {
            backdropPending = false;
            shot.recycle();
            liveBlurCovered();
        }
    }

    /** A picture at 1/8 of {@code full}'s size in three filtered halvings (close to an area average); recycles it. */
    private static Bitmap eighth(Bitmap full) {
        try {
            Bitmap b = full;
            for (int i = 0; i < 3; i++) {
                Bitmap next = Bitmap.createScaledBitmap(b, Math.max(1, b.getWidth() / 2), Math.max(1, b.getHeight() / 2), true);
                if (b != next) b.recycle();
                b = next;
            }
            return b.isMutable() ? b : b.copy(Bitmap.Config.ARGB_8888, true);
        } catch (Throwable t) {
            android.util.Log.w(TAG, "backdrop picture: " + t);
            return null;
        }
    }

    /** The luma standard deviation of {@code b} (0–255). */
    private static float lumaDeviation(Bitmap b) {
        int w = b.getWidth(), h = b.getHeight();
        int[] px = new int[w * h];
        b.getPixels(px, 0, w, 0, 0, w, h);
        double sum = 0, sq = 0;
        for (int c : px) {
            double y = 0.299 * ((c >> 16) & 0xFF) + 0.587 * ((c >> 8) & 0xFF) + 0.114 * (c & 0xFF);
            sum += y;
            sq += y * y;
        }
        double n = Math.max(1, px.length), mean = sum / n;
        return (float) Math.sqrt(Math.max(0, sq / n - mean * mean));
    }

    /** The covered views blurred live at one fixed radius (set once, never per frame), Android 12+. */
    private void liveBlurCovered() {
        AppsDrawerBackdrop.Look half = BACKDROP.half(dark);
        if (Build.VERSION.SDK_INT < 31 || half.blurDp <= 0f || liveBlur) {
            if (!liveBlur) backdropSource = "none";
            return;
        }
        liveBlur = true;
        backdropSource = "live";
        float r = dp(AppsDrawerBackdrop.renderEffectDp(half.blurDp));
        android.graphics.RenderEffect effect = android.graphics.RenderEffect.createBlurEffect(r, r, Shader.TileMode.CLAMP);
        for (int i = 0; i < container.getChildCount(); i++) {
            View v = container.getChildAt(i);
            if (v != this) v.setRenderEffect(effect);
        }
    }

    private boolean liveBlur;

    /** The pictures' bitmaps are let go (the drawer left, or they are re-taken). */
    private void releasePictures() {
        releasePicture(backdrop);
        releasePicture(backdropFull);
        releasePicture(frost);
        backdropTaken = false;
    }

    private static void releasePicture(android.widget.ImageView v) {
        if (v == null) return;
        android.graphics.drawable.Drawable d = v.getDrawable();
        v.setImageBitmap(null);
        if (d instanceof android.graphics.drawable.BitmapDrawable) {
            Bitmap b = ((android.graphics.drawable.BitmapDrawable) d).getBitmap();
            if (b != null && !b.isRecycled()) b.recycle();
        }
    }

    /** After a size change (called by onSizeChanged). */
    private void retakePictures(int w, int h, int oldw, int oldh) {
        if (oldw == 0 || oldh == 0 || (w == oldw && h == oldh)) return;
        // What the pictures show changed size (a rotation, a window resize): they are taken again after this layout.
        // (A theme switch reopens the drawer: a new one takes its own.)
        final boolean frosted = frost != null && frost.getVisibility() == VISIBLE;
        post(() -> {
            if (closing) return;
            releasePicture(backdrop);
            releasePicture(backdropFull);
            backdropTaken = false;
            blur(lastShown, lastTowardsFull);
            if (frosted && card != null) {
                releasePicture(frost);
                frostSheet(true, 0);
            }
        });
    }

    private void clearBlur() {
        blurApplied = 0;
        if (backdrop != null) backdrop.setAlpha(0f);
        if (backdropFull != null) backdropFull.setAlpha(0f);
        if (liveBlur && Build.VERSION.SDK_INT >= 31) {
            liveBlur = false;
            for (int i = 0; i < container.getChildCount(); i++) {
                View v = container.getChildAt(i);
                if (v != this) v.setRenderEffect(null);
            }
        }
    }

    /** The sheet frosted behind a card: in ({@code on}) or out over {@code ms}. */
    private static final java.util.concurrent.ExecutorService FROST = java.util.concurrent.Executors.newSingleThreadExecutor();
    private int frostToken;

    private void frostSheet(boolean on, final long ms) {
        if (Build.VERSION.SDK_INT < 31) return;
        frost.animate().cancel();
        if (on) {
            releasePicture(frost);
            // Drawn small here (a few ms), blurred off the main thread (pass 8: the open's first frames waited for the
            // blur), then faded in: the card's flight starts at once.
            final Bitmap b = smallPicture(java.util.Collections.singletonList((View) sheet), sheet.getWidth(), sheet.getHeight(), 6, false);
            if (b == null) return;
            final int token = ++frostToken;
            final float at = sheet.getTranslationY();
            FROST.execute(() -> {
                frostVariance = lumaDeviation(b); // debug: a blank (page-colour-only) picture shows as ~0
                org.telegram.messenger.Utilities.stackBlurBitmap(b, 6);
                main.post(() -> {
                    if (token != frostToken || closing || card == null) {
                        b.recycle();
                        return;
                    }
                    // The picture is of the sheet at its own origin: placed where the sheet is (it does not move under a card).
                    frost.setImageBitmap(b);
                    frost.setTranslationY(at);
                    frost.setVisibility(VISIBLE);
                    if (ms <= 0) {
                        frost.setAlpha(1f);
                    } else {
                        frost.setAlpha(0f);
                        frost.animate().alpha(1f).setDuration(ms).start();
                    }
                });
            });
        } else if (frost.getVisibility() == VISIBLE || frostToken > 0) {
            frostToken++; // a blur still on its way is dropped
            frost.animate().alpha(0f).setDuration(ms).withEndAction(() -> {
                frost.setVisibility(GONE);
                releasePicture(frost);
            }).start();
        }
    }

    /** DEBUG: the backdrop blur's radius now (px, the RenderEffect-equivalent; 0 without). */
    float blurRadius() {
        return Math.max(0, blurApplied);
    }

    private boolean reduceMotion() {
        return Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled();
    }

    private void animateTo(final AppsDrawerDetents.Detent target, float velocity) {
        if (detents == null) return;
        if (closing && target != AppsDrawerDetents.Detent.CLOSED) return; // a close is never undone
        if (animator != null) animator.cancel();
        final float to = detents.y(target);
        if (target == AppsDrawerDetents.Detent.CLOSED) closing = true;
        if (reduceMotion()) {
            // Reduce motion: a crossfade, never a slide (detent changes too).
            sheet.animate().cancel();
            sheet.setAlpha(target == AppsDrawerDetents.Detent.CLOSED ? 1f : 0f);
            placeSheet(to);
            settled(target);
            if (target == AppsDrawerDetents.Detent.CLOSED) {
                removeNow("closed");
            } else {
                sheet.animate().alpha(1f).setDuration(150).start();
            }
            return;
        }
        final float from = top;
        float dist = Math.abs(to - from);
        long duration = (long) Math.max(180, Math.min(380, dist / Math.max(1f, getHeight()) * 700));
        if (Math.abs(velocity) > 0) duration = (long) Math.max(160, Math.min(duration, dist / Math.abs(velocity) * 1000 * 2.2f));
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(duration);
        animator.setInterpolator(target == AppsDrawerDetents.Detent.CLOSED ? CubicBezierInterpolator.EASE_OUT : CubicBezierInterpolator.EASE_OUT_QUINT);
        animator.addUpdateListener(a -> placeSheet(from + (to - from) * (float) a.getAnimatedValue()));
        animator.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationStart(Animator animation) {
                apps.widgets.holdRenders("drawer", true); // no picture renders while the sheet moves (pass 7)
            }

            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled = true;
                apps.widgets.holdRenders("drawer", false);
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (cancelled) return;
                apps.widgets.holdRenders("drawer", false);
                animator = null;
                settled(target);
                if (target == AppsDrawerDetents.Detent.CLOSED) removeNow("closed");
            }
        });
        animator.start();
    }

    private void settled(AppsDrawerDetents.Detent d) {
        AppsDrawerDetents.Detent before = detent;
        detent = d;
        boolean full = d == AppsDrawerDetents.Detent.FULL;
        boolean showSearch = full && searchEnabled;
        if (showSearch && search.getVisibility() != VISIBLE) {
            // Fades in (review 3: it popped in within one frame) and opens its height with the fade (pass 4, S5: the
            // grid dropped 46 dp in one frame, leaving an empty gap until the field drew).
            search.setAlpha(0f);
            final android.widget.LinearLayout.LayoutParams lp = (android.widget.LinearLayout.LayoutParams) search.getLayoutParams();
            final int h = dp(38), top = dp(8);
            if (reduceMotion()) {
                lp.height = h;
                lp.topMargin = top;
                search.setLayoutParams(lp);
                search.setVisibility(VISIBLE);
                search.setAlpha(1f);
            } else {
                lp.height = 0;
                lp.topMargin = 0;
                search.setLayoutParams(lp);
                search.setVisibility(VISIBLE);
                android.animation.ValueAnimator grow = android.animation.ValueAnimator.ofFloat(0f, 1f);
                grow.setDuration(200);
                grow.setInterpolator(new android.view.animation.DecelerateInterpolator());
                grow.addUpdateListener(a -> {
                    float f = (float) a.getAnimatedValue();
                    lp.height = Math.round(h * f);
                    lp.topMargin = Math.round(top * f);
                    search.setLayoutParams(lp);
                    search.setAlpha(Math.max(0f, (f - 0.3f) / 0.7f));
                });
                grow.start();
            }
        } else if (!showSearch) {
            search.setVisibility(GONE);
        }
        if (!full && before == AppsDrawerDetents.Detent.FULL) {
            // Leaving full resigns and clears the search.
            AndroidUtilities.hideKeyboard(search);
            search.clearFocus();
            if (search.length() > 0) search.setText("");
            list.scrollToPosition(0);
        }
        updateAccessibility();
        if (d != AppsDrawerDetents.Detent.CLOSED) {
            startRefresh();
            syncLive();
        }
        note("detent " + d.name().toLowerCase(java.util.Locale.ROOT));
    }

    // MARK: Gestures (one pan drives the sheet: Fable's decisions)

    /** The sheet's frosted gradient, top and bottom (a light variant for the light theme). */
    private int[] sheetColors() {
        // Opaque (iOS Fable pass S2: the real backdrop ghosted through the sheet by about 1 luma here, 4.5 on iOS).
        return dark ? new int[]{0xFF303E4E, 0xFF201E34} : new int[]{0xFFF4F6FA, 0xFFE9E8F3};
    }

    /** A widget tile's glass over the sheet. */
    private int glassColor() {
        return dark ? 0x17FFFFFF : 0x0D000000;
    }

    /**
     * What a widget tile's background is on screen at {@code v} (opaque): the sheet's gradient there with the tile's
     * glass over it. The card's plate and the tile's picture use it (pass 5, M2: they were a stock black where the
     * tile is slate).
     */
    private int tilePlate(View v) {
        int[] c = sheetColors();
        int[] lv = new int[2], ls = new int[2];
        v.getLocationInWindow(lv);
        sheet.getLocationInWindow(ls);
        float f = sheet.getHeight() > 0 ? (lv[1] + v.getHeight() / 2f - ls[1]) / sheet.getHeight() : 0f;
        int base = androidx.core.graphics.ColorUtils.blendARGB(c[0], c[1], Math.max(0f, Math.min(1f, f))) | 0xFF000000;
        return androidx.core.graphics.ColorUtils.compositeColors(glassColor(), base);
    }

    /**
     * The drawer's bottom fade over a tile's picture where the tile sits under it (pass 6, S4: the card's plate, above
     * the fade, jumped brighter with a hard edge at the tap and on landing).
     */
    /** Where the drawer's bottom fade starts in a tile picture (px from its top). */
    private float scrimTop(Bitmap b, View v, RectF t) {
        int[] lv = new int[2], ls = new int[2];
        v.getLocationInWindow(lv);
        bottomScrim.getLocationInWindow(ls);
        return Math.max(0f, ls[1] - (lv[1] + t.top));
    }

    private boolean scrimOver(Bitmap b, View v, RectF t) {
        android.graphics.drawable.Drawable d = bottomScrim.getBackground();
        if (d == null || bottomScrim.getAlpha() <= 0f || bottomScrim.getHeight() <= 0) return false;
        int[] lv = new int[2], ls = new int[2];
        v.getLocationInWindow(lv);
        bottomScrim.getLocationInWindow(ls);
        float dx = ls[0] - (lv[0] + t.left), dy = ls[1] - (lv[1] + t.top);
        if (dy >= b.getHeight()) return false;
        Canvas c = new Canvas(b);
        c.translate(dx, dy);
        c.saveLayerAlpha(0, 0, bottomScrim.getWidth(), bottomScrim.getHeight(), Math.round(255 * bottomScrim.getAlpha()));
        d.setBounds(0, 0, bottomScrim.getWidth(), bottomScrim.getHeight());
        d.draw(c);
        c.restore();
        return true;
    }

    private final class Sheet extends FrameLayout {
        private final int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
        private final Path clip = new Path();
        private final RectF rect = new RectF();
        private final Paint bg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float downY, startTop;
        private boolean dragging;
        private boolean decided;
        private AppsDrawerDetents.Detent from;
        private VelocityTracker velocity;

        Sheet(Context c) {
            super(c);
            setWillNotDraw(false);
            setClickable(true);
            setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight() + dp(30), dp(30));
                }
            });
            setClipToOutline(true);
            // No elevation: an elevated sheet draws over the card the drawer hosts above it (the card has none).
        }

        private final Paint hairline = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int hairlineFor = -1;

        /**
         * A 1 px hairline along the top edge and its corners (the design call: white 0.12 in dark, black 0.08 in
         * light), fading out down the sides below the corners.
         */
        @Override
        public void draw(@NonNull Canvas canvas) {
            super.draw(canvas);
            int r = dp(30);
            if (hairlineFor != getWidth()) {
                hairlineFor = getWidth();
                int c = dark ? 0x1FFFFFFF : 0x14000000;
                hairline.setStyle(Paint.Style.STROKE);
                hairline.setStrokeWidth(1f);
                hairline.setShader(new LinearGradient(0, 0, 0, r + dp(12), new int[]{c, c, c & 0x00FFFFFF}, new float[]{0f, r / (float) (r + dp(12)), 1f},
                        Shader.TileMode.CLAMP));
            }
            rect.set(0.5f, 0.5f, getWidth() - 0.5f, getHeight() + r);
            canvas.drawRoundRect(rect, r, r, hairline);
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            // The mock's frosted gradient (a light variant for the light theme).
            if (bg.getShader() == null || bg.getShader() instanceof LinearGradient && getTag() != (Object) getHeight()) {
                int[] colors = sheetColors();
                bg.setShader(new LinearGradient(0, 0, 0, Math.max(1, getHeight()), colors[0], colors[1], Shader.TileMode.CLAMP));
                setTag(getHeight());
            }
            canvas.drawRect(0, 0, getWidth(), getHeight(), bg);
        }

        boolean atFull() {
            return detents != null && detents.has(AppsDrawerDetents.Detent.FULL) && Math.abs(top - detents.fullY) < dp(2);
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            if (frozen || detents == null || closing) return false;
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    begin(ev.getRawY());
                    track(ev);
                    if (animator != null) {
                        // A touch on a moving sheet takes it where it is.
                        animator.cancel();
                        animator = null;
                        dragging = true;
                        decided = true;
                        return true;
                    }
                    return false;
                case MotionEvent.ACTION_MOVE: {
                    track(ev);
                    if (decided) return dragging;
                    float dy = ev.getRawY() - downY;
                    if (Math.abs(dy) < slop) return false;
                    decided = true;
                    if (!atFull()) {
                        dragging = true; // at half any drag (or scroll) on the content moves the sheet
                    } else {
                        // At full the content scrolls; a downward drag from the top of the list moves the sheet.
                        dragging = dy > 0 && (!list.canScrollVertically(-1) || ev.getY() < list.getTop());
                    }
                    if (dragging) {
                        downY = ev.getRawY();
                        AndroidUtilities.hideKeyboard(search);
                    }
                    return dragging;
                }
                default:
                    return false;
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (frozen || detents == null || closing) return false;
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    begin(ev.getRawY());
                    track(ev);
                    return true;
                case MotionEvent.ACTION_MOVE:
                    track(ev);
                    if (!dragging && Math.abs(ev.getRawY() - downY) > slop) {
                        dragging = true;
                        downY = ev.getRawY();
                    }
                    if (dragging) move(ev.getRawY());
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    track(ev);
                    if (dragging) release();
                    reset();
                    return true;
            }
            return true;
        }

        void begin(float rawY) {
            downY = rawY;
            startTop = top;
            from = detents.nearest(top);
            dragging = false;
            decided = false;
            if (velocity != null) velocity.recycle();
            velocity = VelocityTracker.obtain();
        }

        void track(MotionEvent ev) {
            if (velocity == null) return;
            MotionEvent copy = MotionEvent.obtain(ev);
            copy.setLocation(ev.getRawX(), ev.getRawY());
            velocity.addMovement(copy);
            copy.recycle();
        }

        void move(float rawY) {
            placeSheet(detents.rubber(startTop + (rawY - downY)));
        }

        void release() {
            float v = 0;
            if (velocity != null) {
                velocity.computeCurrentVelocity(1000);
                v = velocity.getYVelocity();
            }
            // In dp/s for the shared rule's units (the projection is unit-free, the threshold too).
            AppsDrawerDetents.Detent target = detents.snap(from, top, v);
            note("release " + Math.round(top) + " v " + Math.round(v) + " from " + from + " → " + target);
            animateTo(target, v);
        }

        void reset() {
            dragging = false;
            decided = false;
            if (velocity != null) {
                velocity.recycle();
                velocity = null;
            }
        }
    }

    /** The list: at full, a scroll that reaches the top and keeps going down hands over to the sheet (one gesture). */
    private final class DrawerList extends RecyclerView {
        private float lastY;
        private boolean handedOff;

        DrawerList(Context c) {
            super(c);
        }

        @Override
        public void onScrollStateChanged(int state) {
            super.onScrollStateChanged(state);
            if (state == SCROLL_STATE_IDLE) listSettled();
        }

        @Override
        protected float getBottomFadingEdgeStrength() {
            return 0f;
        }

        // The list draws into its padding (clipToPadding false: the pins straddle tile corners), so the top fade must
        // start at the view's own top edge, not below the top padding: otherwise a padding-high band of rows scrolled
        // under the title draws at full opacity above the fade (M1). Same for the sides, so a pin in the side padding fades.
        @Override
        protected boolean isPaddingOffsetRequired() {
            return true;
        }

        @Override
        protected int getTopPaddingOffset() {
            return -getPaddingTop();
        }

        @Override
        protected int getLeftPaddingOffset() {
            return -getPaddingLeft();
        }

        @Override
        protected int getRightPaddingOffset() {
            return getPaddingRight();
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent e) {
            // The down position for the hand-off: a touch that starts on a tile never reaches onTouchEvent's DOWN.
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) {
                lastY = e.getRawY();
                handedOff = false;
            }
            return super.dispatchTouchEvent(e);
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            if (frozen) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    lastY = e.getRawY();
                    handedOff = false;
                    break;
                case MotionEvent.ACTION_MOVE: {
                    float dy = e.getRawY() - lastY;
                    lastY = e.getRawY();
                    if (handedOff) {
                        sheet.track(e);
                        sheet.move(e.getRawY());
                        return true;
                    }
                    if (dy > 0 && !canScrollVertically(-1) && sheet.atFull() && getScrollState() == SCROLL_STATE_DRAGGING) {
                        handedOff = true;
                        stopScroll();
                        sheet.begin(e.getRawY());
                        sheet.track(e);
                        return true;
                    }
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (handedOff) {
                        sheet.track(e);
                        sheet.release();
                        sheet.reset();
                        handedOff = false;
                        MotionEvent cancel = MotionEvent.obtain(e);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        super.onTouchEvent(cancel);
                        cancel.recycle();
                        return true;
                    }
                    break;
            }
            return super.onTouchEvent(e);
        }
    }

    // MARK: Content

    private static final class Row {
        static final int SECTION = 0, ICON = 1, WIDGET = 2, SPACE = 3;
        final int type;
        final String text;
        final AppsDrawerModel.Item item;
        /** A widget row: its band of tiles. */
        final Band band;

        Row(int type, String text, AppsDrawerModel.Item item) {
            this(type, text, item, null);
        }

        Row(int type, String text, AppsDrawerModel.Item item, Band band) {
            this.type = type;
            this.text = text;
            this.item = item;
            this.band = band;
        }
    }

    private void addWidgets(List<Row> rows, List<Band> bands) {
        for (Band b : bands) rows.add(new Row(Row.WIDGET, null, null, b));
    }

    /** The widgets the list shows in Top and in More (debug). */
    private List<AppsDrawerModel.Item> shownWidgets(boolean top) {
        List<AppsDrawerModel.Item> out = new ArrayList<>();
        for (Band b : widgetBands(model)[top ? 0 : 1]) out.addAll(b.items);
        return out;
    }

    private final class Adapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        final List<Row> rows = new ArrayList<>();

        void build(AppsDrawerModel m) {
            rows.clear();
            if (m.query.isEmpty()) {
                if (!m.suggested.isEmpty()) {
                    rows.add(new Row(Row.SECTION, LocaleController.getString(R.string.RelayAppsSuggested), null));
                    for (AppsDrawerModel.Item i : m.suggested) rows.add(new Row(Row.ICON, null, i));
                }
                List<Band>[] widgets = widgetBands(m);
                addWidgets(rows, widgets[0]);
                if (!m.allApps.isEmpty()) {
                    rows.add(new Row(Row.SECTION, LocaleController.formatString(R.string.RelayAppsAllAppsCount, m.appCount), null));
                    for (AppsDrawerModel.Item i : m.allApps) rows.add(new Row(Row.ICON, null, i));
                }
                if (!widgets[1].isEmpty()) {
                    rows.add(new Row(Row.SECTION, LocaleController.getString(R.string.RelayAppsMoreWidgets), null));
                    addWidgets(rows, widgets[1]);
                }
            } else {
                if (!m.allApps.isEmpty()) {
                    rows.add(new Row(Row.SECTION, LocaleController.formatString(R.string.RelayAppsAppsCount, m.allApps.size()), null));
                    for (AppsDrawerModel.Item i : m.allApps) rows.add(new Row(Row.ICON, null, i));
                }
                if (!m.moreWidgets.isEmpty()) {
                    rows.add(new Row(Row.SECTION, LocaleController.formatString(R.string.RelayAppsWidgetsCount, m.moreWidgets.size()), null));
                    addWidgets(rows, bands(m.moreWidgets));
                }
            }
            notifyDataSetChanged();
        }

        @Override
        public int getItemViewType(int position) {
            return rows.get(position).type;
        }

        @Override
        public int getItemCount() {
            return rows.size();
        }

        @NonNull
        @Override
        public RecyclerView.ViewHolder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            View v;
            if (viewType == Row.SECTION) {
                TextView t = new TextView(parent.getContext());
                t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
                t.setTypeface(AndroidUtilities.bold());
                t.setAllCaps(true);
                t.setLetterSpacing(0.04f);
                t.setTextColor(dark ? 0x8CFFFFFF : 0x8C000000);
                t.setPadding(dp(6), dp(12), dp(6), dp(6)); // the list's 10 + 6 = the tiles' left edge (A6)
                androidx.core.view.ViewCompat.setAccessibilityHeading(t, true);
                v = t;
                v.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36)));
            } else if (viewType == Row.ICON) {
                v = new IconView(parent.getContext());
                v.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(ICON_ROW_DP)));
            } else {
                v = new BandView(parent.getContext());
                v.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            return new RecyclerView.ViewHolder(v) {
            };
        }

        @Override
        public void onBindViewHolder(@NonNull RecyclerView.ViewHolder holder, int position) {
            Row r = rows.get(position);
            if (r.type == Row.SECTION) {
                ((TextView) holder.itemView).setText(r.text);
            } else if (r.type == Row.ICON) {
                ((IconView) holder.itemView).bind(r.item);
            } else {
                ViewGroup.LayoutParams lp = holder.itemView.getLayoutParams();
                int want = bandRowPx(r.band);
                if (lp.height != want) {
                    lp.height = want;
                    holder.itemView.setLayoutParams(lp);
                }
                ((BandView) holder.itemView).bind(r.band);
            }
        }
    }

    /** An app icon (60 dp, its name, its badge), the Browser's globe. */
    private final class IconView extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint emojiPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint namePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint badgePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final Paint globe = new Paint(Paint.ANTI_ALIAS_FLAG);
        private android.text.StaticLayout nameLayout;
        private int nameWidth;
        AppsDrawerModel.Item item;
        private int color;
        private String glyph;
        private String badge;
        boolean hidden;

        IconView(Context c) {
            super(c);
            emojiPaint.setTextSize(dp(30));
            emojiPaint.setTextAlign(Paint.Align.CENTER);
            namePaint.setTextSize(dp(12));
            namePaint.setColor(dark ? 0xFFE9EAEE : 0xFF1C1C1E);
            namePaint.setTextAlign(Paint.Align.CENTER);
            badgePaint.setTextSize(dp(9));
            badgePaint.setTypeface(AndroidUtilities.bold());
            globe.setStyle(Paint.Style.STROKE);
            globe.setStrokeWidth(dp(2.2f));
            globe.setColor(0xFFFFFFFF);
            badgePaint.setColor(0xFFFFFFFF);
            badgePaint.setTextAlign(Paint.Align.CENTER);
            setOnClickListener(v -> tapped(item, this));
        }

        void bind(AppsDrawerModel.Item i) {
            item = i;
            GridItem g = i.tag instanceof GridItem ? (GridItem) i.tag : GridItem.BROWSER; // the model may put the Browser first itself
            if (i.kind == AppsDrawerModel.Kind.BROWSER) {
                color = 0xFF7B808A;
                glyph = null; // the white globe glyph, as iOS (X6)
                badge = null;
            } else {
                AppSummary app = apps.sync.app(g.app);
                color = app != null ? AppTileView.color(app.color, app.id) : 0xFF7B808A;
                glyph = app != null && app.icon != null && !app.icon.isEmpty() ? app.icon : (i.name.isEmpty() ? "?" : i.name.substring(0, 1).toUpperCase(java.util.Locale.ROOT));
                badge = app != null ? apps.sync.badge(app.id) : null;
                emojiPaint.setColor(0xFFFFFFFF);
            }
            hidden = g.equals(morphHidden);
            nameLayout = null;
            setContentDescription(displayName(i) + (badge != null ? ", " + badgeText(badge) : ""));
            invalidate();
        }

        RectF iconRect() {
            float s = dp(60);
            float l = (getWidth() - s) / 2f;
            return new RectF(l, dp(8), l + s, dp(8) + s);
        }

        /** The icon's colour as a full plate (the morph's picture). */
        Bitmap plate() {
            Bitmap b = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888);
            b.eraseColor(color);
            return b;
        }

        Bitmap picture() {
            RectF ic = iconRect();
            Bitmap b = Bitmap.createBitmap(Math.max(1, Math.round(ic.width())), Math.max(1, Math.round(ic.height())), Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            c.translate(-ic.left, -ic.top);
            drawIcon(c, ic);
            return b;
        }

        /** The icon's glyph alone (no plate), at the icon's size: the morph draws it centred while the plate grows (S3). */
        Bitmap glyphPicture() {
            RectF ic = iconRect();
            Bitmap b = Bitmap.createBitmap(Math.max(1, Math.round(ic.width())), Math.max(1, Math.round(ic.height())), Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            c.translate(-ic.left, -ic.top);
            drawIcon(c, ic, false);
            return b;
        }

        private void drawIcon(Canvas canvas, RectF ic) {
            drawIcon(canvas, ic, true);
        }

        private void drawIcon(Canvas canvas, RectF ic, boolean withPlate) {
            fill.setColor(color);
            if (withPlate) canvas.drawRoundRect(ic, dp(15), dp(15), fill);
            if (glyph == null) {
                // The Browser: a white globe (a circle, its meridian and equator, two parallels).
                float cx = ic.centerX(), cy = ic.centerY(), rr = ic.width() * 0.3f;
                canvas.drawCircle(cx, cy, rr, globe);
                r.set(cx - rr * 0.45f, cy - rr, cx + rr * 0.45f, cy + rr);
                canvas.drawOval(r, globe);
                canvas.drawLine(cx - rr, cy, cx + rr, cy, globe);
                return;
            }
            Paint.FontMetrics fm = emojiPaint.getFontMetrics();
            canvas.drawText(glyph, ic.centerX(), ic.centerY() - (fm.ascent + fm.descent) / 2f, emojiPaint);
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            if (item == null) return;
            RectF ic = iconRect();
            if (!hidden) drawIcon(canvas, ic);
            // The name on up to two lines (A8: no identical cut prefixes).
            int avail = Math.max(1, getWidth() - dp(6));
            if (nameLayout == null || nameWidth != avail) {
                nameWidth = avail;
                namePaint.setTextAlign(Paint.Align.LEFT);
                String shown = displayName(item);
                nameLayout = android.text.StaticLayout.Builder.obtain(shown, 0, shown.length(), namePaint, avail)
                        .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER).setMaxLines(2)
                        .setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build();
            }
            canvas.save();
            canvas.translate(dp(3), ic.bottom + dp(5));
            nameLayout.draw(canvas);
            canvas.restore();
            if (badge != null && !badge.isEmpty() && !hidden) {
                // One "New" style everywhere (23): the Apps tab's green caps NEW (blue for an update).
                String text = badgeText(badge).toUpperCase(java.util.Locale.ROOT);
                float w = Math.max(dp(16), badgePaint.measureText(text) + dp(10));
                r.set(ic.right - w + dp(8), ic.top - dp(6), ic.right + dp(8), ic.top + dp(10));
                fill.setColor("New".equalsIgnoreCase(badge) ? 0xFF34C759 : 0xFF007AFF);
                canvas.drawRoundRect(r, dp(8), dp(8), fill);
                Paint.FontMetrics bfm = badgePaint.getFontMetrics();
                canvas.drawText(text, r.centerX(), r.centerY() - (bfm.ascent + bfm.descent) / 2f, badgePaint);
            }
        }
    }

    /** A widget: its saved picture (fitted to fill, rounded), or the app's icon on glass while there is none. */
    /**
     * Where a picture goes in a tile, never cropped or offset (owner 2026-12-07): its own size's picture fills the tile;
     * another size's is fitted to the width from the top, or, when that would run past the tile's bottom, to the height
     * (top-aligned, centred across).
     */
    static RectF fitPicture(float pw, float ph, RectF t) {
        pw = Math.max(1f, pw);
        ph = Math.max(1f, ph);
        float scale = t.width() / pw;
        if (ph * scale > t.height() * 1.02f) scale = t.height() / ph;
        float w = pw * scale, h = ph * scale;
        return new RectF(t.centerX() - w / 2f, t.top, t.centerX() + w / 2f, t.top + h);
    }

    /** One band of widget tiles (a row of the list), laid out at the Apps tab's frames, the grid centred. */
    private final class BandView extends ViewGroup {
        Band band;

        BandView(Context c) {
            super(c);
            setClipChildren(false);
        }

        void bind(Band b) {
            band = b;
            while (getChildCount() < b.items.size()) addView(new WidgetView(getContext()));
            while (getChildCount() > b.items.size()) removeViewAt(getChildCount() - 1);
            for (int i = 0; i < b.items.size(); i++) ((WidgetView) getChildAt(i)).bind(b.items.get(i), b.sizes.get(i));
            requestLayout();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int width = MeasureSpec.getSize(widthMeasureSpec);
            float d = AndroidUtilities.density;
            for (int i = 0; band != null && i < getChildCount() && i < band.frames.size(); i++) {
                float[] f = band.frames.get(i);
                getChildAt(i).measure(MeasureSpec.makeMeasureSpec(Math.round(f[2] * d), MeasureSpec.EXACTLY),
                        MeasureSpec.makeMeasureSpec(Math.round(f[3] * d), MeasureSpec.EXACTLY));
            }
            setMeasuredDimension(width, band != null ? bandRowPx(band) : 0);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            if (band == null) return;
            float d = AndroidUtilities.density;
            // The grid centred in the window as on the tab: this row spans the list's width inside its padding.
            int left = (int) Math.floor((getWidth() - band.gridWidth * d) / 2f);
            for (int i = 0; i < getChildCount() && i < band.frames.size(); i++) {
                float[] f = band.frames.get(i);
                View v = getChildAt(i);
                int x = left + Math.round(f[0] * d), y = Math.round(f[1] * d);
                v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
            }
        }
    }

    /** Recompose only in response to an explicit menu action. Background updates keep the drawer order frozen. */
    static void appRemoved(RelayApps owner, String app) {
        RelayAppsDrawer d = current();
        if (d == null || d.apps != owner || d.items == null) return;
        for (AppsDrawerModel.Item tile : d.items) {
            if (tile.tag instanceof GridItem && app.equals(((GridItem) tile.tag).app)) {
                if (d.widgetMenu != null) d.widgetMenu.dismiss();
                d.widgetLayoutChanged();
                return;
            }
        }
    }

    private void widgetLayoutChanged() {
        if (closing || closingRequested || frozen || !isAttachedToWindow()) return;
        final boolean tablet = RelayApps.largestDisplaySmallestWidthDp(getResources().getConfiguration()) >= 600;
        int request = ++widgetLayoutRequest;
        apps.onLane(() -> {
            AppsComposition.Result result;
            try {
                result = AppsComposition.compose(apps.relevance, apps.sync, tablet);
            } catch (RuntimeException unavailable) {
                result = null;
            }
            final AppsComposition.Result plan = result;
            main.post(() -> {
                if (closing || closingRequested || frozen || !isAttachedToWindow() || request != widgetLayoutRequest) return;
                LayoutState layout = apps.sync.layout();
                List<GridItem> base = AppsComposition.base(layout);
                widgetPlan = plan == null ? null : plan.plan;
                items = itemsOf(plan == null ? base : plan.items, base, widgetPlan, layout);
                applyModel(AppsDrawerModel.of(items, search.getText().toString()));
                makeDetents();
                animateTo(detents.has(detent) ? detent : detents.opening(), 0);
            });
        });
    }

    private boolean showWidgetMenu(WidgetView anchor) {
        if (closing || closingRequested || frozen || !opened || widgetMenu != null || !anchor.isShown()
                || anchor.item == null || !(anchor.item.tag instanceof GridItem) || host.getParentActivity() == null) return false;
        final GridItem shown = (GridItem) anchor.item.tag;
        GridItem stored = null;
        for (GridItem entry : apps.sync.layout().items) {
            if (entry.type == GridItem.Type.WIDGET && entry.widgetKey().equals(shown.widgetKey())) {
                stored = entry;
                break;
            }
        }
        if (stored == null) return false;
        ItemOptions menu = RelayAppsTab.widgetMenu(host, ItemOptions.makeOptions(this, host.getResourceProvider(), anchor, true),
                apps, stored, widgetPlan, () -> {
                    if (closing || closingRequested || !apps.sync.hasPage(shown.app)) return;
                    openWidgetDestination(shown, null);
                }, this::widgetLayoutChanged);
        if (menu == null) return false;
        AndroidUtilities.hideKeyboard(search);
        widgetMenu = menu;
        menu.setOnDismiss(() -> { if (widgetMenu == menu) widgetMenu = null; });
        menu.show();
        if (!menu.isShown()) widgetMenu = null;
        return widgetMenu != null;
    }

    private final class WidgetView extends FrameLayout {
        private final Paint glass = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final TextPaint namePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint emojiPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        AppsDrawerModel.Item item;
        /** Its size in this device's layout (the tile is that size's glass, as on the Apps tab). */
        AppManifest.Size size = AppManifest.Size.S;
        boolean hidden;
        /** The drawer's live page this tile shows (its web view a child of this view), or null. */
        Live liveIn;
        private MotionEvent down;
        private boolean consumedHold;
        private final Runnable hold = () -> {
            if (down == null || !isAttachedToWindow() || closing || frozen) return;
            // Deliver CANCEL to whichever surface received DOWN, including an interactive WebView.
            MotionEvent cancel = MotionEvent.obtain(down);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            resetHold();
            super.dispatchTouchEvent(cancel);
            cancel.recycle();
            consumedHold = true;
            performLongClick();
        };

        private void resetHold() {
            removeCallbacks(hold);
            if (down != null) {
                down.recycle();
                down = null;
            }
        }

        @Override public boolean dispatchTouchEvent(MotionEvent event) {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                resetHold();
                consumedHold = false;
                if (item != null && !frozen && !closing) {
                    down = MotionEvent.obtain(event);
                    postDelayed(hold, ViewConfiguration.getLongPressTimeout());
                }
            } else if (action == MotionEvent.ACTION_MOVE && down != null) {
                int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
                if (Math.abs(event.getX() - down.getX()) > slop || Math.abs(event.getY() - down.getY()) > slop) {
                    resetHold();
                    cancelLongPress();
                }
            } else if (action != MotionEvent.ACTION_MOVE) {
                resetHold();
                // View.onTouchEvent(UP) still needs its pre-pressed state for a quick tap.
                if (action != MotionEvent.ACTION_UP) cancelLongPress();
            }
            return consumedHold || super.dispatchTouchEvent(event);
        }

        @Override protected void onDetachedFromWindow() {
            resetHold();
            super.onDetachedFromWindow();
        }

        WidgetView(Context c) {
            super(c);
            setWillNotDraw(false);
            // The live page is clipped to the tile's rounded glass.
            setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius());
                }
            });
            setClipToOutline(true);
            glass.setColor(glassColor());
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(dp(1));
            stroke.setColor(dark ? 0x1FFFFFFF : 0x14000000);
            namePaint.setTextSize(dp(12));
            namePaint.setColor(dark ? 0x99FFFFFF : 0x99000000);
            emojiPaint.setTextSize(dp(34));
            emojiPaint.setTextAlign(Paint.Align.CENTER);
            setOnClickListener(v -> tapped(item, this));
            setOnLongClickListener(v -> showWidgetMenu(this));
        }

        void bind(AppsDrawerModel.Item i, AppManifest.Size s) {
            if (item != null && !item.key.equals(i.key)) {
                if (down != null) consumedHold = true;
                resetHold();
                cancelLongPress();
            }
            item = i;
            size = s != null ? s : AppManifest.Size.S;
            hidden = i.tag.equals(morphHidden);
            setContentDescription(LocaleController.formatString(R.string.RelayAppsWidgetA11y, i.name, i.app != null ? i.app : ""));
            Live now = live.get(i.key);
            if (liveIn != null && liveIn != now && liveIn.page != null && liveIn.page.webView().getParent() == this) toLiveHolder(liveIn);
            liveIn = null;
            if (now != null) adoptLive(now);
            invalidateOutline();
            liveChanged();
        }

        /** The live page's web view moves into this tile (hidden until the page is ready). */
        void adoptLive(Live l) {
            if (l.page == null || l.page.isDestroyed()) return;
            android.webkit.WebView w = l.page.webView();
            if (w.getParent() != this) {
                if (w.getParent() instanceof ViewGroup) ((ViewGroup) w.getParent()).removeView(w);
                addView(w, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            }
            liveIn = l;
            liveChanged();
        }

        /** The live page shows here: ready, its web view in this tile. */
        boolean liveShown() {
            return liveIn != null && liveIn.ready && liveIn.page != null && !liveIn.page.isDestroyed() && liveIn.page.webView().getParent() == this;
        }

        /**
         * A page only looked at is not in the accessibility tree (the web view's own nodes ignore its importance): the
         * tile is the one button, as on iOS.
         */
        @Override
        public void addChildrenForAccessibility(java.util.ArrayList<View> outChildren) {
            if (liveIn != null && liveIn.page != null && liveIn.page.webView().getParent() == this && !liveTakesTouches()) return;
            super.addChildrenForAccessibility(outChildren);
        }

        /** The live page shows here and takes the touches (an interactive widget's). */
        boolean liveTakesTouches() {
            return liveShown() && liveIn.takesTouches();
        }

        /** The page's readiness or place changed: the picture or the page. */
        void liveChanged() {
            if (liveIn != null && liveIn.page != null && liveIn.page.webView().getParent() == this) {
                liveIn.page.webView().setAlpha(liveShown() ? 1f : 0f);
            } else {
                liveIn = null;
            }
            // A live interactive widget's controls are reachable; a picture, or a page only looked at, is one button.
            boolean touchable = liveTakesTouches();
            setImportantForAccessibility(touchable ? IMPORTANT_FOR_ACCESSIBILITY_AUTO : IMPORTANT_FOR_ACCESSIBILITY_YES);
            if (liveIn != null && liveIn.page != null && liveIn.page.webView().getParent() == this) {
                liveIn.page.webView().setImportantForAccessibility(touchable ? IMPORTANT_FOR_ACCESSIBILITY_AUTO : IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            }
            invalidate();
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            // Reattached without a rebind (the list's cache) while the page waited elsewhere: it comes back.
            post(() -> {
                if (item == null || closing) return;
                Live l = live.get(item.key);
                if (l != null && l.page != null && l.page.webView().getParent() != this) adoptLive(l);
            });
        }

        /**
         * Until the live page is ready (and while a card is up or the drawer closes) the tile takes the touch itself: a
         * tap is a picture tap. Once it shows, touches go to the page.
         */
        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            boolean shown = liveShown();
            // A touch on an interactive widget showing only its picture asks for its page (the tab's promotion).
            // (Posted: the selection may move web views between tiles, never in the middle of this dispatch.)
            if (!shown && ev.getActionMasked() == MotionEvent.ACTION_DOWN && item != null) {
                final AppsDrawerModel.Item touched = item;
                post(() -> promoteLive(touched));
            }
            // A page only looked at (a widget that is not interactive) leaves the touch to the tile: a tap opens it.
            return !shown || !liveIn.takesTouches() || frozen || closing;
        }

        /**
         * The web view asks its parents not to intercept; the sheet (drag at half, down from the top at full) and the
         * list (scroll at full) must still take a drag that starts on the page, which then gets a cancel (no click).
         */
        @Override
        public void requestDisallowInterceptTouchEvent(boolean disallow) {
        }

        @Override
        protected void dispatchDraw(@NonNull Canvas canvas) {
            if (hidden) return;
            super.dispatchDraw(canvas);
            float r = radius();
            if (liveShown() && r > 0f) drawStroke(canvas, tileRect(), r);
        }

        /** The tile: the whole view (sized to its glass by its band). */
        RectF tileRect() {
            return new RectF(0, 0, getWidth(), getHeight());
        }

        /** The Apps tab's corner radius for its size (px). */
        float radius() {
            return dp(GridPacker.Metrics.cornerRadius(size));
        }

        Bitmap picture() {
            RectF t = tileRect();
            Bitmap b = Bitmap.createBitmap(Math.max(1, Math.round(t.width())), Math.max(1, Math.round(t.height())), Bitmap.Config.ARGB_8888);
            // Opaque, on the tile's own background (the sheet with its glass), as the tile shows: the card scales it
            // over its plate, and a transparent picture showed that plate (black in dark) where the tile is slate.
            b.eraseColor(tilePlate(this));
            int glassWas = glass.getColor();
            glass.setColor(0);
            Canvas c = new Canvas(b);
            c.translate(-t.left, -t.top);
            boolean h = hidden;
            hidden = false;
            // Square: the card's own outline rounds it (tile radius at the tile, the card's at rest). A picture with
            // its own rounded corners, scaled up in a card with a smaller radius, left the card's plate showing in the
            // corners (pass 4, S4: black wedges in dark).
            drawTile(c, t, 0f);
            if (liveShown()) {
                // The live page as it is now (the card flies from what the tile shows).
                try {
                    android.webkit.WebView w = liveIn.page.webView();
                    int save = c.save();
                    c.translate(-w.getScrollX(), -w.getScrollY());
                    w.draw(c);
                    c.restoreToCount(save);
                } catch (RuntimeException e) {
                    android.util.Log.w(TAG, "live picture: " + e);
                }
            }
            glass.setColor(glassWas);
            hidden = h;
            return b;
        }

        private void drawTile(Canvas canvas, RectF t) {
            drawTile(canvas, t, radius());
        }

        private void drawTile(Canvas canvas, RectF t, float radius) {
            boolean showsLive = liveShown();
            Bitmap pic = item != null && !showsLive ? pictures.get(item.key) : null;
            canvas.drawRoundRect(t, radius, radius, glass);
            if (showsLive) {
                // The live page draws over the glass (its stroke after it, dispatchDraw).
                return;
            } else if (pic != null) {
                clip.reset();
                clip.addRoundRect(t, radius, radius, Path.Direction.CW);
                canvas.save();
                canvas.clipPath(clip);
                canvas.drawBitmap(pic, null, fitPicture(pic.getWidth(), pic.getHeight(), t), bitmapPaint);
                canvas.restore();
            } else if (item != null) {
                GridItem g = (GridItem) item.tag;
                AppSummary app = apps.sync.app(g.app);
                String glyph = app != null && app.icon != null && !app.icon.isEmpty() ? app.icon : "▦";
                Paint.FontMetrics fm = emojiPaint.getFontMetrics();
                canvas.drawText(glyph, t.centerX(), t.centerY() - (fm.ascent + fm.descent) / 2f, emojiPaint);
                canvas.drawText(TextUtils.ellipsize(item.name, namePaint, t.width() - dp(24), TextUtils.TruncateAt.END).toString(), t.left + dp(12), t.top + dp(22), namePaint);
            }
            if (radius > 0f) drawStroke(canvas, t, radius);
        }

        /** The glass's hairline, inside the tile (the tile clips to its rounded outline). */
        private void drawStroke(Canvas canvas, RectF t, float radius) {
            float in = stroke.getStrokeWidth() / 2f;
            RectF r = new RectF(t.left + in, t.top + in, t.right - in, t.bottom - in);
            canvas.drawRoundRect(r, Math.max(0f, radius - in), Math.max(0f, radius - in), stroke);
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            if (item == null || hidden) return;
            drawTile(canvas, tileRect());
        }
    }

    // MARK: Pictures (the tab's saved snapshots; refreshed one at a time after the sheet settles)

    /** The tile's picture: at its own size in this device's layout (the tab's, the same files). */
    private WidgetKey pictureKey(GridItem g) {
        return new WidgetKey(g.app, g.widget, g.size);
    }

    /**
     * The pictures shown before, per theme, across opens (review 3: dark tiles were fallbacks for a second at each
     * open): a reopened drawer draws them at once; the disk read and the refresh then only replace stale ones.
     */
    private static final android.util.LruCache<String, Bitmap> SHOWN = new android.util.LruCache<>(32);

    private String cacheKey(String itemKey) {
        return itemKey + "@" + (dark ? "dark" : "light");
    }

    private void remember(String itemKey, Bitmap b) {
        if (b == null) return;
        pictures.put(itemKey, b);
        SHOWN.put(cacheKey(itemKey), b);
    }

    /**
     * While the drawer is open (2026-12-08: a bot's push left the old head's pictures until relaunch): a new head or new
     * data makes the app's pictures again (even ones already refreshed in this opening), and a newer picture taken
     * elsewhere (a tile, an off-screen render) replaces the one shown.
     */
    private final WidgetHost.PictureListener pictureWatch = new WidgetHost.PictureListener() {
        @Override
        public void appChanged(String app) {
            if (closing) return;
            List<String> keys = AppsDrawerModel.widgetKeysOf(visibleWidgets(), app);
            if (keys.isEmpty()) return;
            for (String k : keys) {
                stalePictures.add(k);
                SHOWN.remove(cacheKey(k));
            }
            note("app changed " + app + ": " + keys.size() + " picture(s) again");
            if (refreshStarted) refreshNext();
        }

        @Override
        public void pictureChanged(WidgetKey key, String themeName, Bitmap image, WidgetReports.SnapshotMeta meta) {
            if (closing || image == null || key == null) return;
            WidgetTheme t = apps.widgets.theme();
            if (t == null || !t.name().equals(themeName)) return;
            AppSummary a = apps.sync.app(key.app);
            if (a != null && !WidgetReports.SnapshotMeta.current(meta, a.headVersion(), a.dataEtag != null ? a.dataEtag : "")) return;
            boolean changed = false;
            for (AppsDrawerModel.Item i : visibleWidgets()) {
                if (!(i.tag instanceof GridItem) || !key.equals(pictureKey((GridItem) i.tag))) continue;
                remember(i.key, image);
                changed = true;
            }
            if (changed) invalidateWidgets();
        }
    };

    private void loadPictures() {
        final List<AppsDrawerModel.Item> want = new ArrayList<>();
        for (AppsDrawerModel.Item i : visibleWidgets()) {
            if (pictures.containsKey(i.key)) continue;
            Bitmap cached = SHOWN.get(cacheKey(i.key));
            if (cached != null) pictures.put(i.key, cached);
            want.add(i); // still read: the file may be newer, or stale (then refreshed)
        }
        if (want.isEmpty()) return;
        final WidgetHost host = apps.widgets;
        READS.execute(() -> {
            for (final AppsDrawerModel.Item i : want) {
                final GridItem g = (GridItem) i.tag;
                final WidgetKey key = pictureKey(g);
                WidgetHost.DiskPicture p = host.diskPicture(key);
                WidgetHost.DiskPicture interim = null;
                if (p == null) {
                    // None at its size yet: another size's, fitted (never cropped), until its own is rendered.
                    for (AppManifest.Size other : new AppManifest.Size[]{AppManifest.Size.M, AppManifest.Size.L, AppManifest.Size.S}) {
                        if (other == key.size) continue;
                        interim = host.diskPicture(new WidgetKey(g.app, g.widget, other));
                        if (interim != null) break;
                    }
                }
                final WidgetHost.DiskPicture read = p, placed = interim;
                AndroidUtilities.runOnUIThread(() -> {
                    if (closing) return;
                    if (read != null) remember(i.key, read.image);
                    else if (placed != null && !pictures.containsKey(i.key)) pictures.put(i.key, placed.image);
                    if (read == null || read.stale) stalePictures.add(i.key);
                    invalidateWidgets();
                    if (refreshStarted) refreshNext();
                });
            }
        });
    }

    private List<AppsDrawerModel.Item> visibleWidgets() {
        List<AppsDrawerModel.Item> out = new ArrayList<>(model.topWidgets);
        out.addAll(model.moreWidgets);
        return out;
    }

    private void invalidateWidgets() {
        for (View v : tileViews()) v.invalidate();
    }

    /** The list's icon and widget views on screen (widgets inside their bands). */
    private List<View> tileViews() {
        List<View> out = new ArrayList<>();
        for (int i = 0; i < list.getChildCount(); i++) {
            View v = list.getChildAt(i);
            if (v instanceof BandView) {
                for (int k = 0; k < ((BandView) v).getChildCount(); k++) out.add(((BandView) v).getChildAt(k));
            } else {
                out.add(v);
            }
        }
        return out;
    }

    /** After the sheet settles: missing or stale pictures, one at a time, in the widget host's hidden holder. */
    private void startRefresh() {
        refreshStarted = true;
        refreshNext();
    }

    private boolean closingRequested;

    private void refreshNext() {
        if (closing || closingRequested || frozen || !refreshing.isEmpty()) return;
        AppsDrawerModel.Item next = null;
        for (AppsDrawerModel.Item i : visibleWidgets()) {
            if (stalePictures.contains(i.key)) {
                next = i;
                break;
            }
        }
        if (next == null) return;
        final AppsDrawerModel.Item item = next;
        stalePictures.remove(item.key);
        refreshing.add(item.key);
        final GridItem g = (GridItem) item.tag;
        final LayoutState layout = apps.sync.layout();
        final AppManifest.Widget spec = layout != null ? layout.widget(g.app, g.widget) : null;
        final WidgetKey key = pictureKey(g);
        final WidgetHost host = apps.widgets;
        if (spec == null) {
            refreshing.remove(item.key);
            return;
        }
        note("refresh " + item.key);
        REFRESHES.execute(() -> {
            if (closing) {
                AndroidUtilities.runOnUIThread(() -> refreshing.remove(item.key));
                return;
            }
            Bitmap image = null;
            try {
                image = host.refreshPicture(key.app, spec, key.size, 8_000);
            } catch (RuntimeException e) {
                android.util.Log.w(TAG, "refresh " + item.key + ": " + e);
            }
            final Bitmap made = image;
            AndroidUtilities.runOnUIThread(() -> {
                refreshing.remove(item.key);
                if (closing) return;
                if (made != null) remember(item.key, made);
                invalidateWidgets();
                refreshNext();
            });
        });
    }

    // MARK: Live widget pages (interactive widgets: their controls work in the drawer as on the Apps tab)

    /** One of the drawer's own live widget pages. */
    private static final class Live {
        final String key;
        final GridItem item;
        final AppManifest.Widget spec;
        final int width, height;
        AppWebPage page;
        boolean ready;

        /**
         * Its page takes touches (an interactive widget's controls). Any other web widget's page is only looked at
         * (live so time does not stand still in it): its tile keeps the touch and TalkBack, and a tap opens it as its
         * picture did.
         */
        boolean takesTouches() {
            return spec != null && spec.interactive;
        }

        Live(String key, GridItem item, AppManifest.Widget spec, int width, int height) {
            this.key = key;
            this.item = item;
            this.spec = spec;
            this.width = width;
            this.height = height;
        }
    }

    /**
     * The interactive widgets the person touched while they showed only their picture (most recent first): they go
     * first in the selection (the Apps tab's promotion), so the next tap reaches them.
     */
    private final List<String> promotedLive = new ArrayList<>();

    /**
     * After every settle (never during the opening animation), as iOS: the widgets shown at the detent (the top widgets
     * at half; the top and More widgets at full) pick up to {@link AppsDrawerModel#liveLimit} live pages of the
     * drawer's own ({@link AppsDrawerModel#liveWidgets}: web-rendered, the touched ones first, then those on screen,
     * interactive ones first in each;
     * {@link WidgetHost#createPage}, never the tab's pooled pages) at the tile's size and the current widget theme.
     * Pages no longer picked go (back at half, the More ones). The tile shows its picture until its page is ready.
     */
    private void syncLive() {
        if (closing || closingRequested || frozen || detents == null || detent == AppsDrawerDetents.Detent.CLOSED) return;
        AppsDrawerModel base = AppsDrawerModel.of(items, null);
        boolean withMore = detent == AppsDrawerDetents.Detent.FULL || !detents.has(AppsDrawerDetents.Detent.HALF);
        List<AppsDrawerModel.Item> order = new ArrayList<>();
        Map<String, float[]> frames = new HashMap<>();
        List<Band> all = new ArrayList<>(bands(base.topWidgets));
        if (withMore) all.addAll(bands(base.moreWidgets));
        for (Band b : all) {
            for (int i = 0; i < b.items.size(); i++) {
                order.add(b.items.get(i));
                frames.put(b.items.get(i).key, b.frames.get(i));
            }
        }
        LayoutState layout = apps.sync.layout();
        // Every web widget may be live (2026-12-21: a picture of the owner's watch read 19:05 at 21:00), interactive
        // ones first; every web tile on screen gets one, up to 10 (AppsDrawerModel.liveLimit).
        Set<String> web = new HashSet<>();
        Set<String> interactive = new HashSet<>();
        for (AppsDrawerModel.Item i : order) {
            if (!webRendered(i, layout)) continue;
            web.add(i.key);
            if (liveCapable(i, layout)) interactive.add(i.key);
        }
        Set<String> onScreen = onScreenWidgets();
        int webOnScreen = 0;
        for (String k : onScreen) if (web.contains(k)) webOnScreen++;
        List<String> want = AppsDrawerModel.liveWidgets(order, web, interactive, promotedLive, onScreen, AppsDrawerModel.liveLimit(webOnScreen));
        // Pages no longer picked go first (the cap holds while new ones are made).
        for (java.util.Iterator<Map.Entry<String, Live>> it = live.entrySet().iterator(); it.hasNext(); ) {
            Live l = it.next().getValue();
            if (want.contains(l.key)) continue;
            it.remove();
            if (l.page != null) l.page.destroy();
            WidgetView v = widgetViewOf(l.key);
            if (v != null) v.liveChanged();
            note("live dropped " + l.key);
        }
        for (String key : want) {
            if (live.containsKey(key)) continue;
            AppsDrawerModel.Item i = null;
            for (AppsDrawerModel.Item x : order) if (x.key.equals(key)) i = x;
            if (i == null) continue;
            GridItem g = (GridItem) i.tag;
            AppManifest.Widget spec = layout.widget(g.app, g.widget);
            float[] f = frames.get(i.key);
            int w = Math.round(f[2] * AndroidUtilities.density), h = Math.round(f[3] * AndroidUtilities.density);
            final Live l = new Live(i.key, g, spec, w, h);
            AppWebPage page = apps.widgets.createPage(new WidgetKey(g.app, g.widget, g.size), spec, new WidgetHost.PageListener() {
                @Override
                public void onReady() {
                    liveReady(l);
                }

                @Override
                public void onOpen(String path) {
                    liveOpen(l, path);
                }

                @Override
                public void onLink(String url) {
                    liveLink(l, url);
                }

                @Override
                public void onReplaced(android.webkit.WebView replacement) {
                    // The page put the new web view where the old one was; it shows the picture until ready again.
                    liveNotReady(l);
                }

                @Override
                public void onReloading() {
                    // A new head or data it had read: the picture until it is ready again.
                    liveNotReady(l);
                }
            });
            if (page == null) continue;
            l.page = page;
            live.put(l.key, l);
            WidgetView v = widgetViewOf(l.key);
            if (v != null) v.adoptLive(l);
            else toLiveHolder(l);
            page.load();
            note("live " + l.key);
        }
    }

    /** Interactive and rendered by a web page (a picture tap cannot reach its controls). */
    private boolean liveCapable(AppsDrawerModel.Item i, LayoutState layout) {
        if (!webRendered(i, layout)) return false;
        GridItem g = (GridItem) i.tag;
        return layout.widget(g.app, g.widget).interactive;
    }

    /** Rendered by a web page (it can have a live page in the drawer, so time moves in it: a clock, a countdown). */
    private boolean webRendered(AppsDrawerModel.Item i, LayoutState layout) {
        if (i == null || i.kind != AppsDrawerModel.Kind.WIDGET || !(i.tag instanceof GridItem)) return false;
        GridItem g = (GridItem) i.tag;
        AppManifest.Widget spec = layout != null ? layout.widget(g.app, g.widget) : null;
        return spec != null && spec.entry != null && !spec.entry.isEmpty() && apps.sync.app(g.app) != null;
    }

    /**
     * An interactive widget showing only its picture was touched (past the cap, or its page not ready): it goes first
     * in the selection and gets its page now; this touch stays a picture tap, the next one reaches the widget.
     */
    private void promoteLive(AppsDrawerModel.Item i) {
        if (i == null || closing || frozen || !liveCapable(i, apps.sync.layout())) return;
        Live l = live.get(i.key);
        if (l != null && l.ready) return;
        promotedLive.remove(i.key);
        promotedLive.add(0, i.key);
        while (promotedLive.size() > AppsDrawerModel.MAX_LIVE_WIDGETS) promotedLive.remove(promotedLive.size() - 1);
        note("live promoted " + i.key);
        syncLive();
    }

    private void liveNotReady(Live l) {
        if (live.get(l.key) != l) return;
        l.ready = false;
        WidgetView v = widgetViewOf(l.key);
        if (v != null) v.liveChanged();
    }

    private void toLiveHolder(Live l) {
        android.webkit.WebView w = l.page != null ? l.page.webView() : null;
        if (w == null || w.getParent() == liveHolder) return;
        if (w.getParent() instanceof ViewGroup) ((ViewGroup) w.getParent()).removeView(w);
        w.setAlpha(1f);
        liveHolder.addView(w, new FrameLayout.LayoutParams(l.width, l.height));
    }

    private void liveReady(Live l) {
        if (closing || live.get(l.key) != l) return;
        if (!l.ready) note("live ready " + l.key);
        l.ready = true;
        WidgetView v = widgetViewOf(l.key);
        if (v != null) v.liveChanged();
    }

    /**
     * The live page's "open" (a tap outside its controls, a link, relay.widget.open; only for a widget that opens its
     * app): what a picture tap does in the drawer, the widget's card.
     */
    private void liveOpen(Live l, String path) {
        if (closing || frozen || widgetMenu != null || detents == null || live.get(l.key) != l) return;
        note("live open " + l.key + " " + path);
        if (apps.sync.app(l.item.app) == null || !apps.sync.hasPage(l.item.app)) return;
        AndroidUtilities.hideKeyboard(search);
        openWidgetDestination(l.item, path != null && !path.isEmpty() ? path : l.spec.open);
    }

    /**
     * A live page's link out of its app (iOS RelayAppsDrawerLiveWidgets.onLink): only from a page its tile shows (never
     * one still loading, parked in the holder, or while the drawer closes). The page saw the person's tap: the link
     * opens at once by its mode (Relay's browser by default), over the drawer.
     */
    private void liveLink(Live l, String url) {
        WidgetView v = widgetViewOf(l.key);
        if (closing || frozen || widgetMenu != null || live.get(l.key) != l || v == null || !v.liveShown() || !v.isShown()) {
            note("live link dropped " + l.key + " (not shown)");
            if (l.page != null) l.page.noteLinkNotOpened(url, org.relaychat.agent.links.LinkTapRule.Verdict.OFF_SCREEN);
            return;
        }
        note("live link " + l.key);
        linkOpening();
        org.telegram.relay.ui.RelayWidgetLinks.openTapped(url);
    }

    /** All live pages go (the drawer closes or is removed). */
    private void releaseLive() {
        if (live.isEmpty()) return;
        for (Live l : live.values()) {
            if (l.page != null) l.page.destroy();
        }
        live.clear();
        liveHolder.removeAllViews();
        for (View v : tileViews()) if (v instanceof WidgetView) ((WidgetView) v).liveChanged();
    }

    /** The widget tiles the list shows now (any part on screen). */
    private Set<String> onScreenWidgets() {
        Set<String> out = new HashSet<>();
        android.graphics.Rect r = new android.graphics.Rect();
        for (View v : tileViews()) {
            if (v instanceof WidgetView && ((WidgetView) v).item != null && v.isShown() && v.getGlobalVisibleRect(r)) out.add(((WidgetView) v).item.key);
        }
        return out;
    }

    /** The list came to rest: a web tile on screen that still shows its picture gets a page now. */
    private void listSettled() {
        LayoutState layout = apps.sync.layout();
        for (String key : onScreenWidgets()) {
            if (live.containsKey(key)) continue;
            WidgetView v = widgetViewOf(key);
            if (v != null && v.item != null && webRendered(v.item, layout)) {
                syncLive();
                return;
            }
        }
    }

    private WidgetView widgetViewOf(String key) {
        for (View v : tileViews()) {
            if (v instanceof WidgetView && ((WidgetView) v).item != null && key.equals(((WidgetView) v).item.key)) return (WidgetView) v;
        }
        return null;
    }

    /** The web view of the drawer's live page of {@code key} (debug: drawer-widget-js), or null. */
    public android.webkit.WebView liveWebView(String key) {
        Live l = live.get(key);
        return l != null && l.page != null && !l.page.isDestroyed() ? l.page.webView() : null;
    }

    // MARK: Taps

    private void openWidgetDestination(GridItem item, String path) {
        if (AppManifest.OPEN_EXPAND.equals(apps.sync.openMode(item.app, false))) openCard(item, path);
        else openFullScreen(item, path);
    }

    private void tapped(AppsDrawerModel.Item item, View view) {
        if (item == null || frozen || closing || widgetMenu != null || detents == null) return;
        GridItem g = item.tag instanceof GridItem ? (GridItem) item.tag : GridItem.BROWSER;
        AndroidUtilities.hideKeyboard(search); // resign before a card
        note("tap " + item.key);
        if (g.type == GridItem.Type.BROWSER) {
            RelayAgentCoordinator c = RelayAgentCoordinator.of(account);
            removeNow("browser");
            if (c != null) c.screens.openBrowserTile();
            return;
        }
        if (apps.sync.app(g.app) == null) return;
        if (!apps.sync.hasPage(g.app)) {
            // A widget-only app: its icon brings its widgets back (as in the tab); its widgets open nothing.
            if (g.type == GridItem.Type.APP) {
                apps.showAllWidgets(g.app);
                close(true);
            }
            return;
        }
        String path = null;
        if (g.type == GridItem.Type.WIDGET) {
            LayoutState layout = apps.sync.layout();
            AppManifest.Widget spec = layout != null ? layout.widget(g.app, g.widget) : null;
            if (spec == null || !spec.opens) return;
            path = spec.open;
            openWidgetDestination(g, path);
            return;
        }
        if (AppManifest.OPEN_EXPAND.equals(apps.sync.openMode(g.app, true))) openCard(g, null);
        else openFullScreen(g, null);
    }

    /** The expand-in-place card over the drawer (the drawer stays underneath, frozen; closing returns to it). */
    private void openCard(GridItem g, String path) {
        AppMorph.Source source = tileSource(g, false);
        if (source == null) {
            openFullScreen(g, path);
            return;
        }
        frozen = true;
        RelayAppCard c = new RelayAppCard(this, apps, g, path, source);
        card = c;
        sheet.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS); // the card is its own modal
        c.start(this);
        // The drawer behind the card is blurred (A2, as iOS): no sharp fragments or nested corners ring the card. Before
        // Android 12 there is no blur: the card's full dim instead of the lighter one.
        if (Build.VERSION.SDK_INT >= 31) {
            // The sheet frosted (a picture blurred once, faded in with the card: pass 6), without the tile (the card
            // covers its slot); the tile itself stays until the card first draws over it.
            boolean wasHidden = g.equals(morphHidden);
            if (!wasHidden) setMorphHidden(g, true);
            frostSheet(true, 200);
            if (!wasHidden) setMorphHidden(g, false);
            if (c.view() != null) c.view().setDimScale(0.55f);
        }
        note("card " + RelevanceAccount.key(g));
    }

    /** Full screen with the morph from the tile; the drawer goes (no animation) when the app covers the root. */
    private void openFullScreen(final GridItem g, String path) {
        AppMorph.Source source = tileSource(g, false);
        openingFullScreen = true;
        if (source == null) {
            removeNow("full screen (no tile)");
            apps.open(g.app, path, null);
            return;
        }
        AppMorph morph = new AppMorph(source, new AppMorph.Tile() {
            @Override
            public AppMorph.Source current(boolean landing) {
                return isAttachedToWindow() && !closing ? tileSource(g, landing) : null;
            }

            @Override
            public void setHidden(boolean hidden) {
                setMorphHidden(g, hidden);
            }

            @Override
            public JsonObject debug() {
                JsonObject o = new JsonObject();
                o.addProperty("drawer", true);
                o.addProperty("inWindow", isAttachedToWindow());
                return o;
            }
        });
        morph.onOpened = () -> removeNow("full screen opened");
        note("full screen " + RelevanceAccount.key(g));
        if (apps.open(g.app, path, morph) == null) {
            openingFullScreen = false;
            return;
        }
        // A screen whose morph never runs (its transition did not start): the drawer still goes (RelayAppCard's rule).
        final AppMorph m = morph;
        main.postDelayed(() -> {
            if (!closing && !m.hasMark("morph_start")) removeNow("full screen (no morph)");
        }, 2_500);
    }

    private View viewOf(GridItem g) {
        for (View v : tileViews()) {
            if (v instanceof IconView && ((IconView) v).item != null && g.equals(((IconView) v).item.tag)) return v;
            if (v instanceof WidgetView && ((WidgetView) v).item != null && g.equals(((WidgetView) v).item.tag)) return v;
        }
        return null;
    }

    // MARK: RelayAppCard.Owner

    @Override
    public BaseFragment fragment() {
        return host;
    }

    @Override
    public AppMorph.Source tileSource(GridItem item, boolean landing) {
        View v = viewOf(item);
        if (v == null || !v.isAttachedToWindow()) return null;
        int[] loc = new int[2];
        v.getLocationInWindow(loc);
        RectF r;
        Bitmap pic;
        Bitmap glyph = null;
        int plate;
        float radius;
        if (v instanceof IconView) {
            RectF ic = ((IconView) v).iconRect();
            r = new RectF(loc[0] + ic.left, loc[1] + ic.top, loc[0] + ic.right, loc[1] + ic.bottom);
            // The morph's picture is the icon's flat colour plate, edge to edge (Fable A-N3): scaled up it stays one clean
            // shape, with no pixelated squircle in a square and no giant glyph ghosting over the page.
            pic = ((IconView) v).plate();
            glyph = ((IconView) v).glyphPicture();
            plate = ((IconView) v).color | 0xFF000000;
            radius = dp(15);
        } else {
            RectF t = ((WidgetView) v).tileRect();
            r = new RectF(loc[0] + t.left, loc[1] + t.top, loc[0] + t.right, loc[1] + t.bottom);
            pic = ((WidgetView) v).picture();
            plate = tilePlate(v);
            radius = ((WidgetView) v).radius();
        }
        int[] l = new int[2];
        list.getLocationInWindow(l);
        if (r.bottom < l[1] || r.top > l[1] + list.getHeight()) return null;
        AppMorph.Source src = new AppMorph.Source(r, pic, radius, glyph, plate);
        if (v instanceof WidgetView && pic != null) {
            // The tile under the drawer's bottom fade: its at-rest look, shown only near the slot (pass 8).
            Bitmap rest = pic.copy(Bitmap.Config.ARGB_8888, true);
            float top = scrimTop(rest, v, ((WidgetView) v).tileRect());
            if (scrimOver(rest, v, ((WidgetView) v).tileRect())) {
                // Only the faded part, with a soft top edge (pass 10: the rest picture's own edge showed as a band):
                // clear above the fade, ramping in over 24 dp from its top.
                Canvas mc = new Canvas(rest);
                Paint mask = new Paint();
                mask.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN));
                mask.setShader(new LinearGradient(0, top, 0, top + dp(24), 0x00000000, 0xFF000000, Shader.TileMode.CLAMP));
                mc.drawRect(0, 0, rest.getWidth(), rest.getHeight(), mask);
                src.restPicture = rest;
                // The faded tile's own colour at its bottom (the card's plate there near the slot).
                src.restPlate = rest.getPixel(rest.getWidth() / 2, rest.getHeight() - 1) | 0xFF000000;
            } else {
                rest.recycle();
            }
        }
        return src;
    }

    @Override
    public void setMorphHidden(GridItem item, boolean hidden) {
        morphHidden = hidden ? item : (item.equals(morphHidden) ? null : morphHidden);
        View v = viewOf(item);
        if (v instanceof IconView) {
            ((IconView) v).hidden = hidden;
            v.invalidate();
        } else if (v instanceof WidgetView) {
            ((WidgetView) v).hidden = hidden;
            v.invalidate();
        }
    }

    @Override
    public int[] cardBars() {
        // The card rests on the safe areas (the drawer covers the tab bar).
        int[] s = safeInsets();
        return new int[]{s[0] + dp(8), s[1]};
    }

    @Override
    public void captureRect(RectF r, RelayAppsTab.PictureCallback then) {
        final Rect rect = new Rect(Math.round(r.left), Math.round(r.top), Math.round(r.right), Math.round(r.bottom));
        if (host.getParentActivity() == null || Build.VERSION.SDK_INT < 26 || rect.width() <= 0 || rect.height() <= 0) {
            then.done(null);
            return;
        }
        final Bitmap bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(host.getParentActivity().getWindow(), rect, bitmap, result -> then.done(result == PixelCopy.SUCCESS ? bitmap : null), main);
        } catch (RuntimeException e) {
            then.done(null);
        }
    }

    @Override
    public boolean hostShown() {
        return isAttachedToWindow() && !closing;
    }

    @Override
    public void cardClosing(RelayAppCard c) {
        // The blur clears while the card flies back, done before it lands (pass 5: the landed tile went sharp, blurred,
        // sharp when the blur cleared only after the card was gone).
        frostSheet(false, 200);
    }

    @Override
    public void cardGone(RelayAppCard c) {
        if (card == c) card = null;
        frostSheet(false, 120); // a card closed at once (no close flight): the frost still goes

        if (org.telegram.ui.LaunchActivity.getSafeLastFragment() instanceof RelayAppScreen) {
            // The card went full screen and the app covers the root now: the drawer goes without animation.
            removeNow("card went full screen");
            return;
        }
        frozen = false;
        sheet.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        note("card gone");
        // What the person did in the card changes the widget (pass 4, S6: the Coffee tile kept its old picture after
        // the card opened and closed): its picture is re-rendered now.
        if (c != null && c.item != null && c.item.type == GridItem.Type.WIDGET) stalePictures.add(RelevanceAccount.key(c.item));
        refreshNext();
    }

    // MARK: Accessibility (a modal: the rest hidden; Close; the detent as the sheet's value with increment/decrement)

    private void hideSiblings(boolean hide) {
        if (hide) {
            for (int i = 0; i < container.getChildCount(); i++) {
                View v = container.getChildAt(i);
                if (v == this || hiddenSiblings.containsKey(v)) continue;
                hiddenSiblings.put(v, v.getImportantForAccessibility());
                v.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            }
        } else {
            for (Map.Entry<View, Integer> e : hiddenSiblings.entrySet()) e.getKey().setImportantForAccessibility(e.getValue());
            hiddenSiblings.clear();
        }
    }

    private String detentText() {
        return LocaleController.getString(detent == AppsDrawerDetents.Detent.FULL ? R.string.RelayAppsDrawerFullHeight
                : detent == AppsDrawerDetents.Detent.HALF ? R.string.RelayAppsDrawerHalfHeight : R.string.RelayAppsDrawerClosed);
    }

    private void setupAccessibility() {
        sheet.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        sheet.setAccessibilityDelegate(new AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setContentDescription(LocaleController.getString(R.string.RelayAppsTab));
                if (Build.VERSION.SDK_INT >= 30) info.setStateDescription(detentText());
                else info.setContentDescription(LocaleController.getString(R.string.RelayAppsTab) + ", " + detentText());
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(closeActionId, LocaleController.getString(R.string.Close)));
                if (detents != null && detent == AppsDrawerDetents.Detent.HALF && detents.has(AppsDrawerDetents.Detent.FULL)) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
                }
                if (detents != null && detent == AppsDrawerDetents.Detent.FULL && detents.has(AppsDrawerDetents.Detent.HALF)) {
                    info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
                }
            }

            @Override
            public boolean performAccessibilityAction(View host, int action, Bundle args) {
                if (action == closeActionId) {
                    close(true);
                    return true;
                }
                if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD && detents != null && detents.has(AppsDrawerDetents.Detent.FULL)) {
                    animateTo(AppsDrawerDetents.Detent.FULL, 0);
                    return true;
                }
                if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD && detents != null && detents.has(AppsDrawerDetents.Detent.HALF)) {
                    animateTo(AppsDrawerDetents.Detent.HALF, 0);
                    return true;
                }
                return super.performAccessibilityAction(host, action, args);
            }
        });
    }

    private void updateAccessibility() {
        if (Build.VERSION.SDK_INT >= 30) sheet.setStateDescription(detentText());
        sheet.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED);
    }

    // MARK: Debug remote (DEBUG_NAV drawer-*)

    private void note(String s) {
        if (log.size() > 40) log.remove(0);
        log.add(new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.ROOT).format(new java.util.Date()) + " " + s);
    }

    /** drawer-detent value=half|full|closed. */
    public boolean debugDetent(String value) {
        if (detents == null) return false;
        AppsDrawerDetents.Detent d;
        try {
            d = AppsDrawerDetents.Detent.valueOf(value.toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException e) {
            return false;
        }
        if (!detents.has(d) && d != AppsDrawerDetents.Detent.CLOSED) return false;
        animateTo(d, 0);
        return true;
    }

    /** drawer-search q= (the field shows at full only: the drawer goes full first). */
    public boolean debugSearch(String q) {
        if (detents == null || !searchEnabled) return false;
        if (detent != AppsDrawerDetents.Detent.FULL && detents.has(AppsDrawerDetents.Detent.FULL)) {
            if (animator != null) animator.cancel();
            placeSheet(detents.fullY);
            settled(AppsDrawerDetents.Detent.FULL);
        }
        search.setText(q != null ? q : "");
        return true;
    }

    /** drawer-tap id= (an item key: browser, app:<id>, widget:<app>/<widget>): as a tap on its tile. */
    public boolean debugTap(String key) {
        for (View v : tileViews()) {
            AppsDrawerModel.Item it = v instanceof IconView ? ((IconView) v).item : v instanceof WidgetView ? ((WidgetView) v).item : null;
            if (it != null && it.key.equals(key)) {
                tapped(it, v);
                return true;
            }
        }
        return false;
    }

    public JsonObject debugState() {
        JsonObject o = new JsonObject();
        o.addProperty("open", !closing && isAttachedToWindow());
        o.addProperty("opened", opened);
        o.addProperty("detent", detent.name().toLowerCase(java.util.Locale.ROOT));
        o.addProperty("top", Math.round(top));
        o.addProperty("animating", animator != null);
        o.addProperty("frozen", frozen);
        o.addProperty("reduceMotion", reduceMotion());
        o.addProperty("blur", Math.round(blurRadius()));
        o.addProperty("backdropSource", backdropSource);
        o.addProperty("backdropVariance", Math.round(backdropVariance * 100f) / 100f);
        o.addProperty("frostVariance", Math.round(frostVariance * 100f) / 100f);
        o.addProperty("hint", model.hint);
        o.addProperty("query", model.query);
        o.addProperty("searchShown", search.getVisibility() == VISIBLE);
        o.addProperty("searchEnabled", searchEnabled);
        o.addProperty("searchPlaceholder", String.valueOf(search.getHint()));
        o.addProperty("appCount", model.appCount);
        o.addProperty("widgetCount", model.widgetCount);
        o.addProperty("singleDetent", model.singleDetent);
        o.addProperty("empty", model.empty);
        o.add("suggested", keys(model.suggested));
        o.add("topWidgets", keys(model.topWidgets));
        // What the list shows: Top's whole bands (at least 2 widgets), More the rest (the packing, not the model's split).
        o.add("topWidgetsShown", keys(shownWidgets(true)));
        o.add("moreWidgetsShown", keys(shownWidgets(false)));
        o.add("allApps", keys(model.allApps));
        o.add("moreWidgets", keys(model.moreWidgets));
        if (detents != null) {
            JsonObject d = new JsonObject();
            d.addProperty("height", Math.round(detents.height));
            if (detents.has(AppsDrawerDetents.Detent.FULL)) d.addProperty("full", Math.round(detents.fullY));
            if (detents.has(AppsDrawerDetents.Detent.HALF)) d.addProperty("half", Math.round(detents.halfY));
            d.addProperty("closed", Math.round(detents.closedY));
            o.add("detents", d);
        }
        JsonArray tiles = new JsonArray();
        int[] l = new int[2];
        list.getLocationOnScreen(l);
        for (View v : tileViews()) {
            AppsDrawerModel.Item it = v instanceof IconView ? ((IconView) v).item : v instanceof WidgetView ? ((WidgetView) v).item : null;
            if (it == null) continue;
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            if (loc[1] + v.getHeight() < l[1] || loc[1] > l[1] + list.getHeight()) continue;
            JsonObject t = new JsonObject();
            t.addProperty("key", it.key);
            t.addProperty("kind", it.kind.name().toLowerCase(java.util.Locale.ROOT));
            t.addProperty("name", it.name);
            if (v instanceof WidgetView) {
                Live lv = live.get(it.key);
                t.addProperty("live", lv != null);
                t.addProperty("liveReady", lv != null && lv.ready);
                t.addProperty("liveShown", ((WidgetView) v).liveShown());
                LayoutState ls = apps.sync.layout();
                AppManifest.Widget spec = ls != null ? ls.widget(((GridItem) it.tag).app, ((GridItem) it.tag).widget) : null;
                if (spec != null) {
                    t.addProperty("interactive", spec.interactive);
                    t.addProperty("opens", spec.opens && apps.sync.hasPage(((GridItem) it.tag).app));
                }
                t.addProperty("picture", pictures.containsKey(it.key));
                t.addProperty("size", ((WidgetView) v).size.wire);
                Bitmap pic = pictures.get(it.key);
                if (pic != null) {
                    t.addProperty("pictureW", pic.getWidth());
                    t.addProperty("pictureH", pic.getHeight());
                    RectF dst = fitPicture(pic.getWidth(), pic.getHeight(), ((WidgetView) v).tileRect());
                    JsonObject fit = new JsonObject();
                    fit.addProperty("x", Math.round(dst.left));
                    fit.addProperty("y", Math.round(dst.top));
                    fit.addProperty("w", Math.round(dst.width()));
                    fit.addProperty("h", Math.round(dst.height()));
                    t.add("pictureFit", fit);
                }
            }
            JsonObject r = new JsonObject();
            r.addProperty("x", loc[0]);
            r.addProperty("y", loc[1]);
            r.addProperty("w", v.getWidth());
            r.addProperty("h", v.getHeight());
            r.addProperty("cx", loc[0] + v.getWidth() / 2);
            r.addProperty("cy", loc[1] + Math.min(v.getHeight() / 2, dp(38)));
            t.add("rect", r);
            tiles.add(t);
        }
        o.add("tiles", tiles);
        JsonArray lp = new JsonArray();
        for (Live lv : live.values()) {
            JsonObject x = new JsonObject();
            x.addProperty("key", lv.key);
            x.addProperty("ready", lv.ready);
            android.webkit.WebView w = lv.page != null ? lv.page.webView() : null;
            x.addProperty("where", w == null || w.getParent() == null ? "nothing" : w.getParent() == liveHolder ? "holder" : w.getParent() instanceof WidgetView ? "tile" : "elsewhere");
            lp.add(x);
        }
        o.add("livePages", lp);
        JsonArray pr = new JsonArray();
        for (String k : promotedLive) pr.add(k);
        o.add("livePromoted", pr);
        o.addProperty("density", AndroidUtilities.density);
        int[] s = new int[2];
        sheet.getLocationOnScreen(s);
        JsonObject handle = new JsonObject();
        handle.addProperty("x", s[0] + sheet.getWidth() / 2);
        handle.addProperty("y", s[1] + dp(24));
        o.add("handle", handle);
        if (search.getVisibility() == VISIBLE) {
            int[] q = new int[2];
            search.getLocationOnScreen(q);
            JsonObject r = new JsonObject();
            r.addProperty("cx", q[0] + search.getWidth() / 2);
            r.addProperty("cy", q[1] + search.getHeight() / 2);
            o.add("searchRect", r);
        }
        o.addProperty("card", card != null && card.isOpen());
        if (card != null) o.add("cardState", card.debugState());
        o.addProperty("a11yState", detentText());
        JsonArray lg = new JsonArray();
        for (String x : log) lg.add(x);
        o.add("log", lg);
        return o;
    }

    private static JsonArray keys(List<AppsDrawerModel.Item> items) {
        JsonArray a = new JsonArray();
        for (AppsDrawerModel.Item i : items) a.add(i.key);
        return a;
    }
}
