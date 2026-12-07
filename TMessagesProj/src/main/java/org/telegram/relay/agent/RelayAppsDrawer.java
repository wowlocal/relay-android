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
import org.relaychat.agent.android.apps.WidgetHost;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.AppsComposition;
import org.relaychat.agent.apps.AppsDrawerDetents;
import org.relaychat.agent.apps.AppsDrawerModel;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.LayoutState;
import org.relaychat.agent.apps.WidgetKey;
import org.relaychat.agent.relevance.RelevanceAccount;
import org.relaychat.agent.relevance.RelevanceCompose;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.LayoutHelper;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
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
 * while open. Widgets are pictures only (the tab's saved snapshots, refreshed one at a time after the sheet settles); an
 * icon opens by its open mode (a card over the drawer, or full screen with the morph, the drawer removed when the app
 * covers it), a widget opens its card over the drawer. Back: the card, then the drawer (closed, no half step), then the
 * Hub. Detents and sections are the shared pure halves ({@link AppsDrawerDetents}, {@link AppsDrawerModel}). Main
 * thread.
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

    /** The root screen paused (a push): a drawer that did not start it goes at once. */
    public static void hostPaused(View container) {
        RelayAppsDrawer d = shown(container);
        if (d == null || d.openingFullScreen) return;
        // The app going to the background pauses the root too: only a screen pushed over it closes the drawer.
        if (org.telegram.ui.LaunchActivity.getSafeLastFragment() == d.host) return;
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
        // The blurred backdrop (pass 6, MUST B): one picture of what the drawer covers, blurred once and faded with the
        // sheet's progress (a blur radius changed per frame re-blurred the whole screen every frame).
        backdrop = new android.widget.ImageView(context);
        backdrop.setScaleType(android.widget.ImageView.ScaleType.FIT_XY);
        backdrop.setAlpha(0f);
        backdrop.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(backdrop, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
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
        title.setText("Apps");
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
                return t == Row.ICON ? 1 : t == Row.WIDGET ? 2 : 4;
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
        emptyLabel.setText("No apps yet. Bots add their apps here.");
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
        items = itemsOf(shownItems, base, r != null ? r.plan : null, layout);
        applyModel(AppsDrawerModel.of(items, null));
        post(() -> {
            if (closing) return;
            makeDetents();
            hideSiblings(true);
            placeSheet(detents.closedY);
            sheet.setVisibility(VISIBLE);
            if (Build.VERSION.SDK_INT >= 28) sheet.setAccessibilityPaneTitle("Apps");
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
        if (it.type == GridItem.Type.BROWSER) return new AppsDrawerModel.Item(key, AppsDrawerModel.Kind.BROWSER, "Browser", null, hiddenIcon, relevanceHidden, it);
        AppSummary app = apps.sync.app(it.app);
        if (app == null) return null;
        if (it.type == GridItem.Type.WIDGET) {
            AppManifest.Widget spec = layout != null ? layout.widget(it.app, it.widget) : null;
            if (spec == null) return null;
            return new AppsDrawerModel.Item(key, AppsDrawerModel.Kind.WIDGET, spec.name, app.name, hiddenIcon, relevanceHidden, it);
        }
        // A widget-only app (no page) is never a search result (the shared rule).
        return new AppsDrawerModel.Item(key, AppsDrawerModel.Kind.APP, app.name, null, hiddenIcon, relevanceHidden, it, !apps.sync.hasPage(it.app));
    }

    /** The search field shows at full (at least 17 visible icons, AppsDrawerModel.searchable). */
    private boolean searchEnabled;

    private void applyModel(AppsDrawerModel m) {
        model = m;
        searchEnabled = m.searchable;
        hint.setText(m.hint != null ? m.hint : "");
        if (m.query.isEmpty()) search.setHint(m.searchPlaceholder());
        adapter.build(m);
        emptyLabel.setText(m.query.isEmpty() ? "No apps yet. Bots add their apps here." : "Nothing found");
        emptyLabel.setVisibility(m.empty ? VISIBLE : GONE);
        loadPictures();
    }

    public void close(boolean animated) {
        if (closing) return;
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
        getViewTreeObserver().removeOnGlobalLayoutListener(insetWatch);
        org.telegram.messenger.NotificationCenter.getGlobalInstance().removeObserver(themeWatch, org.telegram.messenger.NotificationCenter.didSetNewTheme);
        super.onDetachedFromWindow();
        // Its screen went away with the drawer up (a push removed the root's view, the tabs recreated): nothing keeps
        // it, nor its card; it leaves the container so nothing finds a dead drawer there later.
        if (animator != null) animator.cancel();
        closing = true;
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
        int contentHalf = contentHalfPx() + Math.max(0, scrimH - safe[1] - dp(18)) + dp(4);
        boolean single = model.singleDetent && contentHalf + safe[1] <= 0.62f * h;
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

    /** The content through the top widgets (the half detent's sheet, without the bottom inset), px. */
    private int contentHalfPx() {
        int header = dp(8 + 5 + 8) + Math.max(dp(22), title.getLineHeight()) + dp(18);
        int icons = model.suggested.size();
        int rows = (icons + 3) / 4;
        int h = header + dp(4) + dp(36) + rows * dp(ICON_ROW_DP);
        if (!model.topWidgets.isEmpty()) h += widgetHeightPx() + dp(12);
        return h + dp(12);
    }

    private static final int ICON_ROW_DP = 104; // the icon, two lines of name

    /**
     * A widget tile's height: its width, the S widget's square (the home screen's proportions; owner 2026-12-06: the
     * tiles had grown taller than wide once their names went).
     */
    private int widgetHeightPx() {
        int w = (getWidth() > 0 ? getWidth() : container.getWidth()) - dp(10) * 2;
        return w / 2 - dp(12);
    }

    private void placeSheet(float y) {
        top = y;
        sheet.setTranslationY(y);
        float span = detents != null ? detents.closedY - detents.lowestY() : 1;
        float p = detents != null ? Math.max(0, Math.min(1, (detents.closedY - y) / Math.max(1, span))) : 0;
        dim.setAlpha((Build.VERSION.SDK_INT >= 31 ? 0.22f : 0.36f) * p);
        blur(p);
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
    private android.widget.ImageView frost;
    private boolean backdropTaken;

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
     * pages and the tab bar), blurred with the sheet's progress on Android 12+ (the dim alone before). Pass 6: a
     * picture blurred once and faded (the per-frame radius re-blurred the screen each frame).
     */
    private void blur(float p) {
        if (Build.VERSION.SDK_INT < 31) return;
        float a = closing && p <= 0.001f ? 0 : Math.max(0, Math.min(1, p));
        if (!backdropTaken && a > 0f) {
            backdropTaken = true;
            java.util.List<View> covered = new ArrayList<>();
            for (int i = 0; i < container.getChildCount(); i++) {
                View v = container.getChildAt(i);
                if (v != this) covered.add(v);
            }
            Bitmap b = blurredPicture(covered, container.getWidth(), container.getHeight(), 8, 7, true);
            if (b != null) {
                backdrop.setImageBitmap(b);
            } else {
                // Not drawable in software: the live views blurred at one fixed radius (set once, never per frame).
                liveBlur = true;
                android.graphics.RenderEffect effect = android.graphics.RenderEffect.createBlurEffect(dp(22), dp(22), Shader.TileMode.CLAMP);
                for (View v : covered) v.setRenderEffect(effect);
            }
        }
        backdrop.setAlpha(a);
        blurApplied = dp(22) * a;
    }

    private boolean liveBlur;

    /** The pictures' bitmaps are let go (the drawer left, or they are re-taken). */
    private void releasePictures() {
        releasePicture(backdrop);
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
            backdropTaken = false;
            blur(blurApplied >= 0 ? blurApplied / Math.max(1f, dp(22)) : 0f);
            if (frosted && card != null) {
                releasePicture(frost);
                frostSheet(true, 0);
            }
        });
    }

    private void clearBlur() {
        blurApplied = 0;
        if (backdrop != null) backdrop.setAlpha(0f);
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

    /** DEBUG: the backdrop blur's radius now (px; 0 without, -1 before Android 12). */
    float blurRadius() {
        return Build.VERSION.SDK_INT >= 31 ? Math.max(0, blurApplied) : -1;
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
        if (d != AppsDrawerDetents.Detent.CLOSED) startRefresh();
        note("detent " + d.name().toLowerCase(java.util.Locale.ROOT));
    }

    // MARK: Gestures (one pan drives the sheet: Fable's decisions)

    /** The sheet's frosted gradient, top and bottom (a light variant for the light theme). */
    private int[] sheetColors() {
        return dark ? new int[]{0xF5303E4E, 0xF8201E34} : new int[]{0xF7F4F6FA, 0xF8E9E8F3};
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

        Row(int type, String text, AppsDrawerModel.Item item) {
            this.type = type;
            this.text = text;
            this.item = item;
        }
    }

    private final class Adapter extends RecyclerView.Adapter<RecyclerView.ViewHolder> {
        final List<Row> rows = new ArrayList<>();

        void build(AppsDrawerModel m) {
            rows.clear();
            if (m.query.isEmpty()) {
                if (!m.suggested.isEmpty()) {
                    rows.add(new Row(Row.SECTION, "Suggested", null));
                    for (AppsDrawerModel.Item i : m.suggested) rows.add(new Row(Row.ICON, null, i));
                }
                for (AppsDrawerModel.Item i : m.topWidgets) rows.add(new Row(Row.WIDGET, null, i));
                if (!m.allApps.isEmpty()) {
                    rows.add(new Row(Row.SECTION, "All apps · " + m.appCount, null));
                    for (AppsDrawerModel.Item i : m.allApps) rows.add(new Row(Row.ICON, null, i));
                }
                if (!m.moreWidgets.isEmpty()) {
                    rows.add(new Row(Row.SECTION, "More widgets", null));
                    for (AppsDrawerModel.Item i : m.moreWidgets) rows.add(new Row(Row.WIDGET, null, i));
                }
            } else {
                if (!m.allApps.isEmpty()) {
                    rows.add(new Row(Row.SECTION, "Apps · " + m.allApps.size(), null));
                    for (AppsDrawerModel.Item i : m.allApps) rows.add(new Row(Row.ICON, null, i));
                }
                if (!m.moreWidgets.isEmpty()) {
                    rows.add(new Row(Row.SECTION, "Widgets · " + m.moreWidgets.size(), null));
                    for (AppsDrawerModel.Item i : m.moreWidgets) rows.add(new Row(Row.WIDGET, null, i));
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
                v = new WidgetView(parent.getContext());
                v.setLayoutParams(new RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, widgetHeightPx() + dp(12)));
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
                int want = widgetHeightPx() + dp(12);
                if (lp.height != want) {
                    lp.height = want;
                    holder.itemView.setLayoutParams(lp);
                }
                ((WidgetView) holder.itemView).bind(r.item);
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
            setContentDescription(i.name + (badge != null ? ", " + badge : ""));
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
                nameLayout = android.text.StaticLayout.Builder.obtain(item.name, 0, item.name.length(), namePaint, avail)
                        .setAlignment(android.text.Layout.Alignment.ALIGN_CENTER).setMaxLines(2)
                        .setEllipsize(TextUtils.TruncateAt.END).setIncludePad(false).build();
            }
            canvas.save();
            canvas.translate(dp(3), ic.bottom + dp(5));
            nameLayout.draw(canvas);
            canvas.restore();
            if (badge != null && !badge.isEmpty() && !hidden) {
                // One "New" style everywhere (23): the Apps tab's green caps NEW (blue for an update).
                String text = badge.toUpperCase(java.util.Locale.ROOT);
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
    private final class WidgetView extends View {
        private final Paint glass = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final TextPaint namePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint emojiPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final Path clip = new Path();
        AppsDrawerModel.Item item;
        boolean hidden;

        WidgetView(Context c) {
            super(c);
            glass.setColor(glassColor());
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(dp(1));
            stroke.setColor(dark ? 0x1FFFFFFF : 0x14000000);
            namePaint.setTextSize(dp(12));
            namePaint.setColor(dark ? 0x99FFFFFF : 0x99000000);
            emojiPaint.setTextSize(dp(34));
            emojiPaint.setTextAlign(Paint.Align.CENTER);
            setOnClickListener(v -> tapped(item, this));
        }

        void bind(AppsDrawerModel.Item i) {
            item = i;
            hidden = i.tag.equals(morphHidden);
            setContentDescription(i.name + ", " + (i.app != null ? i.app : "") + " widget");
            invalidate();
        }

        RectF tileRect() {
            return new RectF(dp(6), dp(6), getWidth() - dp(6), getHeight() - dp(6));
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
            glass.setColor(glassWas);
            hidden = h;
            return b;
        }

        private void drawTile(Canvas canvas, RectF t) {
            drawTile(canvas, t, dp(20));
        }

        private void drawTile(Canvas canvas, RectF t, float radius) {
            Bitmap pic = item != null ? pictures.get(item.key) : null;
            canvas.drawRoundRect(t, radius, radius, glass);
            if (pic != null) {
                clip.reset();
                clip.addRoundRect(t, radius, radius, Path.Direction.CW);
                canvas.save();
                canvas.clipPath(clip);
                // Fit to width from the top (pass 8): one scale, never stretched; an S picture fits exactly.
                float scale = t.width() / pic.getWidth();
                float w = pic.getWidth() * scale, h = pic.getHeight() * scale;
                RectF dst = new RectF(t.centerX() - w / 2f, t.top, t.centerX() + w / 2f, t.top + h);
                canvas.drawBitmap(pic, null, dst, bitmapPaint);
                canvas.restore();
            } else if (item != null) {
                GridItem g = (GridItem) item.tag;
                AppSummary app = apps.sync.app(g.app);
                String glyph = app != null && app.icon != null && !app.icon.isEmpty() ? app.icon : "▦";
                Paint.FontMetrics fm = emojiPaint.getFontMetrics();
                canvas.drawText(glyph, t.centerX(), t.centerY() - (fm.ascent + fm.descent) / 2f, emojiPaint);
                canvas.drawText(TextUtils.ellipsize(item.name, namePaint, t.width() - dp(24), TextUtils.TruncateAt.END).toString(), t.left + dp(12), t.top + dp(22), namePaint);
            }
            if (radius > 0f) canvas.drawRoundRect(t, radius, radius, stroke);
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            if (item == null || hidden) return;
            drawTile(canvas, tileRect());
        }
    }

    // MARK: Pictures (the tab's saved snapshots; refreshed one at a time after the sheet settles)

    private WidgetKey pictureKey(GridItem g) {
        LayoutState layout = apps.sync.layout();
        AppManifest.Widget spec = layout != null ? layout.widget(g.app, g.widget) : null;
        AppManifest.Size size = spec != null && spec.sizes.contains(AppManifest.Size.S) ? AppManifest.Size.S : g.size;
        return new WidgetKey(g.app, g.widget, size);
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
                if (p == null && g.size != key.size) {
                    // No S picture yet: the placed one (scaled to fill) until the S render is written.
                    interim = host.diskPicture(new WidgetKey(g.app, g.widget, g.size));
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
        for (int i = 0; i < list.getChildCount(); i++) list.getChildAt(i).invalidate();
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

    // MARK: Taps

    private void tapped(AppsDrawerModel.Item item, View view) {
        if (item == null || frozen || closing || detents == null) return;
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
            openCard(g, path);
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
        for (int i = 0; i < list.getChildCount(); i++) {
            View v = list.getChildAt(i);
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
            radius = dp(20);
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
        return detent == AppsDrawerDetents.Detent.FULL ? "full height" : detent == AppsDrawerDetents.Detent.HALF ? "half height" : "closed";
    }

    private void setupAccessibility() {
        sheet.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        sheet.setAccessibilityDelegate(new AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setContentDescription("Apps");
                if (Build.VERSION.SDK_INT >= 30) info.setStateDescription(detentText());
                else info.setContentDescription("Apps, " + detentText());
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(closeActionId, "Close"));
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
        for (int i = 0; i < list.getChildCount(); i++) {
            View v = list.getChildAt(i);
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
        for (int i = 0; i < list.getChildCount(); i++) {
            View v = list.getChildAt(i);
            AppsDrawerModel.Item it = v instanceof IconView ? ((IconView) v).item : v instanceof WidgetView ? ((WidgetView) v).item : null;
            if (it == null) continue;
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            if (loc[1] + v.getHeight() < l[1] || loc[1] > l[1] + list.getHeight()) continue;
            JsonObject t = new JsonObject();
            t.addProperty("key", it.key);
            t.addProperty("kind", it.kind.name().toLowerCase(java.util.Locale.ROOT));
            t.addProperty("name", it.name);
            if (v instanceof WidgetView) t.addProperty("picture", pictures.containsKey(it.key));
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
