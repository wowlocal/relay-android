package org.telegram.relay.hub;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Bundle;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.hub.HubLayout;
import org.relaychat.agent.hub.HubLink;
import org.relaychat.agent.hub.HubWidget;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.relay.RelayConfig;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.CubicBezierInterpolator;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The Hub panel (docs relay-nav-activity-hub.md §5.1, §5.3): drops from under the navigation bar over the current root
 * screen (the main tabs' content, or a chat) with a dim behind; follows the finger during a pull ({@link RelayHubPull},
 * rubber band past its height) and opens (snap) or springs back; closed by a tap on the dim, a swipe up, or Back. The
 * tiles ({@link RelayHubTileView}) in the person's per-device order and sizes ({@link HubLayout}): {@code s} two per
 * row, {@code m} the full width, 96 dp high. Tile menu: Move to Top, Size ▸ Small / Wide (when the bot allows both),
 * Open Chat with the bot, Remove (server: every device), Mute the bot (server). Footer: "N muted · Unmute". Links: the
 * bot's chat, a post, an app (full screen, after the panel closed), a URL. Opening marks the Hub seen (the hint's dot).
 */
@SuppressLint("ViewConstructor")
public class RelayHubPanel extends FrameLayout implements RelayHub.Listener {
    private static final List<RelayHubPanel> attached = new ArrayList<>();

    private final RelayHub hub;
    private final BaseFragment host;
    private final View dim;
    private final FrameLayout panel;
    private final ScrollView scroll;
    private final Grid grid;
    private final TextView empty;
    private final TextView footer;
    private final Map<String, RelayHubTileView> tiles = new HashMap<>();
    private float progress; // 0 closed … 1 open
    private float pullPx = -1;
    private ValueAnimator animator;
    private boolean opened;
    private boolean closing;
    private String state = "closed";
    private ItemOptions menu;
    private HubWidget menuWidget;
    private final List<View> menuRows = new ArrayList<>();
    private final List<String> menuTitles = new ArrayList<>();
    private final Path clip = new Path();
    private final RectF clipRect = new RectF();
    // Relevance P4 (design §2.6): the composition adopted for this open, "N more", "Hidden for now", the Smart switch.
    private org.relaychat.agent.hub.HubComposer.Plan frozen;
    private long adoptUntil;
    private boolean adoptNext;
    /** The last open's tiles (targets), read at this open; the arrival dots are against these, not the plan's. */
    private final java.util.Set<String> shownBefore = new java.util.HashSet<>();
    /** Widgets that arrived while this panel was open (on top, marked). */
    private final java.util.Set<String> arrivedWhileOpen = new java.util.HashSet<>();
    /** The plan current when adoptNext was asked for: the one to adopt is the next one. */
    private org.relaychat.agent.hub.HubComposer.Plan adoptBefore;
    private boolean moreExpanded;
    private boolean hiddenExpanded;
    private final TextView smartToggle;
    /** The "Smart Hub" row (X1, as iOS): the label and a switch; the whole row toggles. */
    private final FrameLayout smartRow;
    private final org.telegram.ui.Components.Switch smartSwitch;
    private final TextView moreRow;
    private final TextView hiddenHeader;
    private final LinearLayout hiddenList;
    private final Map<String, org.relaychat.agent.hub.HubComposer.Entry> shownEntries = new HashMap<>();
    private final List<org.relaychat.agent.hub.HubComposer.Hidden> shownHidden = new ArrayList<>();

    private RelayHubPanel(Context context, BaseFragment host, RelayHub hub) {
        super(context);
        this.hub = hub;
        this.host = host;
        dim = new View(context);
        dim.setBackgroundColor(0xFF000000);
        dim.setAlpha(0f);
        dim.setOnClickListener(v -> close(true));
        addView(dim, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        panel = new FrameLayout(context) {
            @Override
            protected void dispatchDraw(@NonNull Canvas canvas) {
                clipRect.set(0, 0, getWidth(), getHeight());
                clip.reset();
                clip.addRoundRect(clipRect, new float[]{0, 0, 0, 0, dp(28), dp(28), dp(28), dp(28)}, Path.Direction.CW);
                canvas.save();
                canvas.clipPath(clip);
                super.dispatchDraw(canvas);
                canvas.restore();
            }
        };
        panel.setClickable(true);
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        // No title row (as iOS): the tiles start at the top; the Smart Hub switch is a footer row.
        smartToggle = new TextView(context);
        smartToggle.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        smartToggle.setGravity(Gravity.CENTER_VERTICAL | Gravity.LEFT);
        smartToggle.setPadding(dp(20), dp(8), dp(72), dp(8));
        smartToggle.setText("Smart Hub");
        smartToggle.setOnClickListener(v -> toggleSmart());
        smartRow = new FrameLayout(context);
        smartRow.setVisibility(GONE);
        smartRow.addView(smartToggle, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, 44));
        smartSwitch = new org.telegram.ui.Components.Switch(context);
        smartSwitch.setClickable(false);
        smartSwitch.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        smartRow.addView(smartSwitch, LayoutHelper.createFrame(37, 20, Gravity.RIGHT | Gravity.CENTER_VERTICAL, 0, 0, 20, 0));
        column.addView(new View(context), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 6));
        scroll = new ScrollView(context);
        scroll.setOverScrollMode(OVER_SCROLL_NEVER);
        scroll.setVerticalScrollBarEnabled(false);
        // Tiles cut by the panel's height fade out instead of a hard edge above the grabber (A16).
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(dp(28));
        grid = new Grid(context);
        LinearLayout scrollColumn = new LinearLayout(context);
        scrollColumn.setOrientation(LinearLayout.VERTICAL);
        scrollColumn.addView(grid, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        moreRow = new TextView(context);
        moreRow.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        moreRow.setGravity(Gravity.CENTER);
        moreRow.setPadding(dp(16), dp(8), dp(16), dp(8));
        moreRow.setVisibility(GONE);
        moreRow.setOnClickListener(v -> {
            moreExpanded = !moreExpanded;
            rebuild();
        });
        scrollColumn.addView(moreRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        hiddenHeader = new TextView(context);
        hiddenHeader.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        hiddenHeader.setGravity(Gravity.CENTER);
        hiddenHeader.setPadding(dp(16), dp(8), dp(16), dp(8));
        hiddenHeader.setVisibility(GONE);
        hiddenHeader.setOnClickListener(v -> {
            hiddenExpanded = !hiddenExpanded;
            rebuild();
        });
        scrollColumn.addView(hiddenHeader, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        hiddenList = new LinearLayout(context);
        hiddenList.setOrientation(LinearLayout.VERTICAL);
        scrollColumn.addView(hiddenList, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        footer = new TextView(context);
        footer.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        footer.setGravity(Gravity.CENTER);
        footer.setPadding(dp(16), dp(8), dp(16), dp(8));
        footer.setVisibility(GONE);
        footer.setOnClickListener(v -> unmuteAll());
        scrollColumn.addView(footer, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        scrollColumn.addView(smartRow, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 44));
        scroll.addView(scrollColumn, new ScrollView.LayoutParams(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        column.addView(scroll, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));
        empty = new TextView(context);
        empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        empty.setGravity(Gravity.CENTER);
        empty.setText(LocaleController.getString(R.string.RelayHubEmpty));
        empty.setVisibility(GONE);
        column.addView(empty, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 32, 12, 32, 12));
        // The grabber.
        View grabber = new View(context) {
            private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

            @Override
            protected void onDraw(@NonNull Canvas canvas) {
                p.setColor(Theme.multAlpha(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText), 0.4f));
                canvas.drawRoundRect(getWidth() / 2f - dp(18), dp(4), getWidth() / 2f + dp(18), dp(8), dp(2), dp(2), p);
            }
        };
        column.addView(grabber, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 14));
        panel.addView(column, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));
        addView(panel, LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, Gravity.TOP));
        applyColors();
        setClipChildren(false);
    }

    /** The panel over {@code container} (an existing one is reused). Main thread. */
    static RelayHubPanel attach(FrameLayout container, BaseFragment host, RelayHub hub) {
        for (int i = 0; i < container.getChildCount(); i++) {
            View v = container.getChildAt(i);
            if (v instanceof RelayHubPanel && !((RelayHubPanel) v).closing) return (RelayHubPanel) v;
        }
        RelayHubPanel p = new RelayHubPanel(container.getContext(), host, hub);
        container.addView(p, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        attached.add(p);
        RelayHub.addListener(p);
        // Composed at the touch-down (relevance §2.6): the plan that arrives while it opens is this open's.
        p.adoptUntil = android.os.SystemClock.elapsedRealtime() + 2_000;
        // The tiles of the last open: a tile not among them is marked as entered (none on a first open).
        p.shownBefore.addAll(hub.store.layout().lastShown());
        hub.composeSoon("open");
        p.rebuild();
        p.setProgress(0);
        return p;
    }

    /** The panel shown for an account (debug remote), or null. */
    static RelayHubPanel shown(int account) {
        for (int i = attached.size() - 1; i >= 0; i--) {
            RelayHubPanel p = attached.get(i);
            if (p.hub.account == account && p.isAttachedToWindow() && !p.closing) return p;
        }
        return null;
    }

    /** Back: closes a panel over this root (MainTabsActivity / ChatActivity onBackPressed). True when there was one. */
    public static boolean closeIfOpen(View root, boolean invoked) {
        if (!(root instanceof ViewGroup)) return false;
        ViewGroup g = (ViewGroup) root;
        for (int i = g.getChildCount() - 1; i >= 0; i--) {
            View v = g.getChildAt(i);
            if (v instanceof RelayHubPanel && !((RelayHubPanel) v).closing) {
                if (invoked) ((RelayHubPanel) v).close(true);
                return true;
            }
        }
        return false;
    }

    static void closeAll(int account) {
        for (RelayHubPanel p : new ArrayList<>(attached)) {
            if (p.hub.account == account) p.close(false);
        }
    }

    // MARK: Geometry and motion

    private int topInset() {
        return AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        int maxW = Math.min(w, dp(640));
        int side = (w - maxW) / 2;
        LayoutParams lp = (LayoutParams) panel.getLayoutParams();
        lp.leftMargin = side;
        lp.rightMargin = side;
        lp.topMargin = topInset();
        // The panel takes what its tiles need, at most ~72% of the space under the header.
        grid.setAvailableWidth(maxW - dp(24));
        int content = grid.measureHeight() + dp(6) + dp(14) + dp(8) + (footer.getVisibility() == VISIBLE ? dp(36) : 0) + (empty.getVisibility() == VISIBLE ? dp(80) : 0)
                + (moreRow.getVisibility() == VISIBLE ? dp(36) : 0) + (hiddenHeader.getVisibility() == VISIBLE ? dp(36) : 0) + hiddenList.getChildCount() * dp(58)
                + (smartRow.getVisibility() == VISIBLE ? dp(44) : 0);
        int max = (int) ((h - topInset()) * 0.72f);
        panel.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(Math.max(dp(140), Math.min(max, content)), MeasureSpec.EXACTLY));
        lp.height = panel.getMeasuredHeight();
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        applyProgress();
    }

    private float panelHeight() {
        return Math.max(dp(140), panel.getHeight() > 0 ? panel.getHeight() : panel.getMeasuredHeight());
    }

    private void setProgress(float p) {
        progress = p;
        applyProgress();
    }

    private void applyProgress() {
        float h = panelHeight() + topInset();
        float p = Math.max(0, progress);
        float over = p > 1 ? (p - 1) : 0;
        panel.setTranslationY(-h * (1f - Math.min(1f, p)) + dp(24) * (float) (1 - Math.exp(-over * 2)));
        dim.setAlpha(0.4f * Math.min(1f, p));
        panel.setAlpha(p > 0 ? 1f : 0f);
        setVisibility(p > 0 || pullPx >= 0 || opened ? VISIBLE : INVISIBLE);
    }

    /** During a pull: the finger's distance (px) moves the panel (a rubber band past its height). */
    void setPull(float px) {
        if (closing) return;
        if (animator != null) animator.cancel();
        pullPx = Math.max(0, px);
        state = "pulling";
        float h = panelHeight();
        float p = pullPx <= h ? pullPx / h : 1f + (pullPx - h) / h;
        setProgress(p);
    }

    void releasePull(boolean open) {
        pullPx = -1;
        if (open) open(true);
        else close(true);
    }

    public void open(boolean animated) {
        if (closing) return;
        boolean was = opened;
        opened = true;
        state = "open";
        animateTo(1f, animated ? 340 : 0, null);
        if (!was) {
            hub.store.markSeen();
            hub.refreshSoon("panel");
            RelayConfig.log("RelayHub", "panel open account=" + hub.account);
            RelayHub.notifyChanged(hub.account);
        }
        AndroidUtilities.runOnUIThread(this::rebuild);
    }

    public void close(boolean animated) {
        if (closing) return;
        closing = true;
        state = "closing";
        if (menu != null) menu.dismiss();
        animateTo(0f, animated ? 260 : 0, () -> {
            state = "closed";
            rememberShown();
            RelayHub.removeListener(this);
            attached.remove(this);
            AndroidUtilities.removeFromParent(this);
            RelayConfig.log("RelayHub", "panel closed account=" + hub.account);
        });
    }

    public boolean isOpen() {
        return opened && !closing;
    }

    private void animateTo(float target, long duration, Runnable end) {
        if (animator != null) animator.cancel();
        if (duration <= 0) {
            setProgress(target);
            if (end != null) end.run();
            return;
        }
        animator = ValueAnimator.ofFloat(progress, target);
        animator.setDuration(duration);
        animator.setInterpolator(target > progress ? CubicBezierInterpolator.EASE_OUT_QUINT : CubicBezierInterpolator.DEFAULT);
        animator.addUpdateListener(a -> setProgress((float) a.getAnimatedValue()));
        animator.addListener(new android.animation.AnimatorListenerAdapter() {
            boolean cancelled;

            @Override
            public void onAnimationCancel(android.animation.Animator animation) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                if (!cancelled && end != null) end.run();
            }
        });
        animator.start();
    }

    // A swipe up on the panel closes it.
    private float downY;
    private boolean swiping;
    private VelocityTracker velocity;

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (!opened || closing) return super.onInterceptTouchEvent(ev);
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downY = ev.getY();
                swiping = false;
                break;
            case MotionEvent.ACTION_MOVE:
                float dy = ev.getY() - downY;
                boolean atBottom = !scroll.canScrollVertically(1);
                if (dy < -ViewConfiguration.get(getContext()).getScaledTouchSlop() * 2 && (atBottom || ev.getY() > panel.getBottom() - dp(40))) {
                    swiping = true;
                    return true;
                }
                break;
        }
        return super.onInterceptTouchEvent(ev);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (swiping) {
            if (velocity == null) velocity = VelocityTracker.obtain();
            velocity.addMovement(ev);
            float dy = Math.min(0, ev.getY() - downY);
            float h = panelHeight();
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_MOVE:
                    if (animator != null) animator.cancel();
                    setProgress(1f + dy / h);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    velocity.computeCurrentVelocity(1000);
                    float vy = velocity.getYVelocity();
                    velocity.recycle();
                    velocity = null;
                    swiping = false;
                    if (progress < 0.7f || vy < -dp(600)) close(true);
                    else animateTo(1f, 200, null);
                    return true;
            }
            return true;
        }
        return super.onTouchEvent(ev);
    }

    // MARK: Content

    /** Expiry and staleness go by the clock: an open panel looks again every 30 s. */
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!isAttachedToWindow() || closing) return;
            rebuild();
            postDelayed(this, 30_000);
        }
    };

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        postDelayed(tick, 30_000);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        removeCallbacks(tick);
        // Its screen went away with the panel up (a chat swiped back, the tabs recreated): nothing keeps it.
        if (animator != null) animator.cancel();
        if (menu != null) menu.dismiss();
        RelayHub.removeListener(this);
        attached.remove(this);
        closing = true;
    }

    @Override
    public void hubChanged(int account) {
        if (account == hub.account && !closing) rebuild();
    }

    private void applyColors() {
        // Rounded bottom corners (X3, as iOS): the background is drawn by the panel itself, outside dispatchDraw's clip.
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(Theme.getColor(Theme.key_windowBackgroundGray));
        float r = dp(28);
        bg.setCornerRadii(new float[]{0, 0, 0, 0, r, r, r, r});
        // A hairline edge in dark, where the panel's grey barely parts from the dimmed screen (A-N12).
        if (Theme.isCurrentThemeDark()) bg.setStroke(Math.max(1, dp(0.66f)), 0x33FFFFFF);
        panel.setBackground(bg);
        smartSwitch.setColors(Theme.key_switchTrack, Theme.key_switchTrackChecked, Theme.key_windowBackgroundWhite, Theme.key_windowBackgroundWhite);
        int accent = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText);
        empty.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        // Footer rows (as iOS): "N more" and "N hidden for now ›" in the accent (they read as buttons, with
        // contrast), the muted line in the secondary text with its Unmute in the accent, "Smart Hub" in the text.
        footer.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        moreRow.setTextColor(accent);
        hiddenHeader.setTextColor(accent);
        smartToggle.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        int selector = Theme.getColor(Theme.key_listSelector);
        for (TextView v : new TextView[]{moreRow, hiddenHeader, footer, smartToggle}) {
            if (v.getBackground() == null) v.setBackground(Theme.createSelectorDrawable(selector, Theme.RIPPLE_MASK_ALL));
        }
    }

    /** The tiles from the store and the layout (main thread). */
    void rebuild() {
        applyColors();
        long now = System.currentTimeMillis();
        org.relaychat.agent.hub.HubComposer.Plan current = hub.plan();
        List<HubLayout.Tile> list = current != null ? composed(current) : hub.store.tiles(now);
        if (current == null) {
            moreRow.setVisibility(GONE);
            hiddenHeader.setVisibility(GONE);
            hiddenList.removeAllViews();
            smartRow.setVisibility(GONE);
            shownEntries.clear();
        }
        List<RelayHubTileView> views = new ArrayList<>();
        Map<String, RelayHubTileView> keep = new HashMap<>();
        for (HubLayout.Tile t : list) {
            RelayHubTileView v = tiles.get(t.widget.id);
            if (v == null) {
                v = new RelayHubTileView(getContext(), hub.account);
                v.setListener(tileListener);
            }
            v.bind(t);
            org.relaychat.agent.hub.HubComposer.Entry e = shownEntries.get(t.widget.id);
            v.setPinned(e != null && e.pinned());
            // The arrival dot: a widget that arrived while open, or one the last open did not show (no dots on a
            // first open, when every tile would be "new"; the plan's own entered flag follows lastShown, which this
            // panel rewrites at each adoption).
            v.setEntered(e != null && e.priority >= 0 && (arrivedWhileOpen.contains(t.widget.id)
                    || (!shownBefore.isEmpty() && !shownBefore.contains(e.target))));
            keep.put(t.widget.id, v);
            views.add(v);
        }
        tiles.clear();
        tiles.putAll(keep);
        grid.setTiles(views);
        // "Nothing here yet…" only when the Hub is truly empty (no widget at all, muted ones included); otherwise the
        // footer rows say what there is (hidden for now, muted bots).
        empty.setVisibility(list.isEmpty() && hub.store.widgets().isEmpty() ? VISIBLE : GONE);
        List<String> muted = hub.store.mutedBots();
        if (!muted.isEmpty()) {
            String lead = muted.size() == 1 ? LocaleController.getString(R.string.RelayHubOneBotMuted)
                    : LocaleController.formatString(R.string.RelayHubBotsMuted, muted.size());
            android.text.SpannableStringBuilder t = new android.text.SpannableStringBuilder(lead + " · ");
            int at = t.length();
            t.append(LocaleController.getString(R.string.RelayHubUnmute));
            t.setSpan(new android.text.style.ForegroundColorSpan(Theme.getColor(Theme.key_windowBackgroundWhiteBlueText)), at, t.length(), android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            footer.setText(t);
            footer.setVisibility(VISIBLE);
        } else {
            footer.setVisibility(GONE);
        }
        requestLayout();
    }

    // MARK: Relevance P4: the composed Hub

    /**
     * The tiles of this open from the composition (relevance design §2.6, §5.3): the plan adopted while the panel opens
     * (or after the person's own action) keeps its order; nothing moves under the person's eyes. Widgets that arrive
     * while it is open go on top (marked), removed or muted ones leave, data updates show. Fills "N more", "Hidden for
     * now" and the Smart switch.
     */
    private List<HubLayout.Tile> composed(org.relaychat.agent.hub.HubComposer.Plan current) {
        long nowEl = android.os.SystemClock.elapsedRealtime();
        org.relaychat.agent.hub.HubComposer.Plan before = frozen;
        if (frozen == null || nowEl < adoptUntil || current.smart != frozen.smart) {
            frozen = current;
        } else if (adoptNext && current != adoptBefore) {
            // The person's action: adopt the first plan composed after it (a rebuild with the plan from before the
            // action, e.g. a data update, must not spend it).
            frozen = current;
            adoptNext = false;
            adoptBefore = null;
        }
        if (frozen != before) {
            // As iOS (noteShown at each adoption): the shown tiles are recorded now, not only at a clean close, so a
            // panel that goes away without close() does not leave every tile "new" at the next open.
            rememberShown();
        }
        long now = System.currentTimeMillis();
        java.util.Map<String, HubWidget> live = new java.util.LinkedHashMap<>();
        for (HubWidget w : hub.store.widgets()) {
            if (!w.muted && !w.expired(now)) live.put(w.id, w);
        }
        java.util.Set<String> inFrozen = new java.util.HashSet<>();
        for (org.relaychat.agent.hub.HubComposer.Entry e : frozen.tiles) inFrozen.add(e.widget.id);
        for (org.relaychat.agent.hub.HubComposer.Entry e : frozen.more) inFrozen.add(e.widget.id);
        for (org.relaychat.agent.hub.HubComposer.Hidden h : frozen.hidden) inFrozen.add(h.widget.id);
        List<org.relaychat.agent.hub.HubComposer.Entry> order = new ArrayList<>();
        // Arrivals while open: on top, after the pins.
        List<org.relaychat.agent.hub.HubComposer.Entry> arrivals = new ArrayList<>();
        for (org.relaychat.agent.hub.HubComposer.Entry e : current.tiles) {
            if (!inFrozen.contains(e.widget.id) && live.containsKey(e.widget.id)) {
                arrivals.add(e);
                arrivedWhileOpen.add(e.widget.id);
            }
        }
        int pins = 0;
        for (org.relaychat.agent.hub.HubComposer.Entry e : frozen.tiles) {
            if (live.containsKey(e.widget.id)) {
                order.add(e);
                if (e.pinned()) pins++;
            }
        }
        order.addAll(Math.min(pins, order.size()), arrivals);
        List<org.relaychat.agent.hub.HubComposer.Entry> more = new ArrayList<>();
        for (org.relaychat.agent.hub.HubComposer.Entry e : frozen.more) if (live.containsKey(e.widget.id)) more.add(e);
        if (moreExpanded) order.addAll(more);
        shownEntries.clear();
        List<HubLayout.Tile> tiles = new ArrayList<>();
        for (org.relaychat.agent.hub.HubComposer.Entry e : order) {
            HubWidget w = live.get(e.widget.id);
            shownEntries.put(w.id, e);
            tiles.add(HubLayout.placed(w, w.allowsSize(e.size) ? e.size : w.size, w.stale(now), e.pinned(), (double) e.priority));
        }
        // "N more"
        if (!more.isEmpty()) {
            moreRow.setText(moreExpanded ? LocaleController.getString(R.string.RelayHubFewer)
                    : LocaleController.formatString(R.string.RelayHubMore, more.size()));
            moreRow.setVisibility(VISIBLE);
        } else {
            moreRow.setVisibility(GONE);
        }
        // "Hidden for now" (the current verdicts: reasons and return times are information, not layout)
        shownHidden.clear();
        for (org.relaychat.agent.hub.HubComposer.Hidden h : current.hidden) if (live.containsKey(h.widget.id)) shownHidden.add(h);
        hiddenList.removeAllViews();
        if (!shownHidden.isEmpty() && current.smart) {
            hiddenHeader.setText(LocaleController.formatString(R.string.RelayHubHiddenForNow, shownHidden.size()) + (hiddenExpanded ? " ⌄" : " ›"));
            hiddenHeader.setVisibility(VISIBLE);
            if (hiddenExpanded) {
                for (final org.relaychat.agent.hub.HubComposer.Hidden h : shownHidden) hiddenList.addView(hiddenRow(h));
            }
        } else {
            hiddenHeader.setVisibility(GONE);
        }
        smartSwitch.setChecked(current.smart, smartRow.getVisibility() == VISIBLE);
        smartToggle.setContentDescription("Smart Hub, " + (current.smart ? "On" : "Off"));
        // The Smart Hub switch is in the tile menu now (owner 2026-12-07: not a row in the Hub).
        smartRow.setVisibility(GONE);
        return tiles;
    }

    private View hiddenRow(final org.relaychat.agent.hub.HubComposer.Hidden h) {
        LinearLayout row = new LinearLayout(getContext());
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(20), dp(6), dp(20), dp(6));
        TextView name = new TextView(getContext());
        name.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        name.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        name.setText(h.widget.title + " · " + h.widget.botName());
        row.addView(name);
        TextView why = new TextView(getContext());
        why.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        why.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        why.setSingleLine(true);
        why.setEllipsize(TextUtils.TruncateAt.END);
        // The shared "back …" rule (SPEC §5): when the tile really returns, unless the reason already names a time.
        org.relaychat.agent.relevance.RelevanceAccount ra = hub.relevanceAccount();
        long nowMs = ra != null ? ra.clock.wallMs() : System.currentTimeMillis();
        String back = org.relaychat.agent.relevance.RelevanceBack.label(hub.backAt(h.widget.id), nowMs, java.util.TimeZone.getDefault(),
                android.text.format.DateFormat.is24HourFormat(getContext()), h.reason);
        why.setText((h.reason != null ? h.reason : "Hidden for now") + (back != null ? " · " + back : ""));
        row.addView(why);
        row.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), Theme.RIPPLE_MASK_ALL));
        row.setOnClickListener(v -> hiddenMenu(v, h));
        row.setTag(h.widget.id);
        return row;
    }

    private void hiddenMenu(View anchor, final org.relaychat.agent.hub.HubComposer.Hidden h) {
        if (host == null || host.getParentActivity() == null) return;
        menuRows.clear();
        menuTitles.clear();
        menuWidget = h.widget;
        final ItemOptions o = ItemOptions.makeOptions(this, host.getResourceProvider(), anchor);
        o.add(R.drawable.msg_openin, LocaleController.getString(R.string.RelayHubShowNow), () -> personAction(h.widget, "show-now", 0));
        note(o, "show-now");
        o.add(R.drawable.msg_pin, LocaleController.getString(R.string.RelayHubAlwaysShow), () -> personAction(h.widget, "pin", 0));
        note(o, "pin");
        if ("snooze".equals(h.by)) {
            o.add(R.drawable.msg_mute_period, LocaleController.getString(R.string.RelayHubEndSnooze), () -> personAction(h.widget, "snooze", 0));
            note(o, "end-snooze");
        }
        o.setOnDismiss(() -> {
            if (menu == o) menu = null;
            menuGone();
        });
        menu = o;
        menuShown();
        o.show();
    }

    /** The person's own choice: applied at once (the next plan is adopted while the panel is open). */
    public void personAction(HubWidget w, String what, long ms) {
        requestAdopt();
        hub.personChoice(w, what, ms);
    }

    private void toggleSmart() {
        HubLayout layout = hub.store.layout();
        layout.setSmart(!layout.smart());
        RelayConfig.log("RelayHub", "smart " + layout.smart());
        requestAdopt();
        hub.composeSoon("smart");
    }

    private void requestAdopt() {
        adoptNext = true;
        adoptBefore = hub.plan();
    }

    /** Debug remote: adopt the current composition now (as a new open would), and redraw. */
    public void debugAdopt() {
        adoptNext = true;
        adoptBefore = null; // the plan just composed is the one
        rebuild();
    }

    /** At close: what this open showed, for the next open's stickiness and the hint's dot. */
    private void rememberShown() {
        if (frozen == null) return;
        List<String> shown = new ArrayList<>();
        for (org.relaychat.agent.hub.HubComposer.Entry e : frozen.tiles) shown.add(e.target);
        hub.store.layout().setLastShown(shown);
    }

    private String botName(String bot) {
        return botDisplayName(hub.account, bot);
    }

    /** A bot's name for the Hub's rows (its widgets' bot name, else its cached username). */
    static String botDisplayName(int account, String bot) {
        RelayHub hub = RelayHub.of(account);
        if (hub != null) {
            for (HubWidget w : hub.store.widgets()) {
                if (w.bot.equals(bot)) return w.botName();
            }
        }
        try {
            org.telegram.relay.account.RelayAccount a = org.telegram.relay.account.RelayAccount.get(account);
            org.telegram.relay.mattermost.model.User u = a != null ? a.cachedUser(bot) : null;
            if (u != null) return u.username;
        } catch (Throwable ignore) {
        }
        return "1 bot";
    }

    private void unmuteAll() {
        final List<String> muted = new ArrayList<>(hub.store.mutedBots());
        hub.onLane(() -> {
            for (String b : muted) hub.store.mute(b, false);
            hub.refreshSoon("unmute");
        });
    }

    private final RelayHubTileView.Listener tileListener = new RelayHubTileView.Listener() {
        @Override
        public void onTap(RelayHubTileView tile) {
            HubWidget w = tile.widget();
            if (w != null) openLink(w);
        }

        @Override
        public void onLongPress(RelayHubTileView tile) {
            showMenu(tile);
        }
    };

    // MARK: Links

    /** A tile's tap: the bot's chat (the default), a post, an app (full screen, after the panel closed), a URL. */
    void openLink(HubWidget w) {
        RelayConfig.log("RelayHub", "tap " + w.id + " link=" + (w.link != null ? w.link.kind : "chat"));
        close(true);
        openWidgetLink(host, hub.account, w, 200);
    }

    /**
     * Opens what a Hub widget links to, {@code delayMs} after now (the panel's close first; the inline Hub: 0): an app
     * full screen, a URL, a post, else the bot's chat.
     */
    static void openWidgetLink(final BaseFragment from, final int account, HubWidget w, long delayMs) {
        HubLink link = w.link;
        String kind = link != null ? link.kind : "chat";
        switch (kind) {
            case "app": {
                final String app = link.app;
                final String path = link.path;
                AndroidUtilities.runOnUIThread(() -> org.telegram.relay.agent.RelayAppsLauncher.openApp(LaunchActivity.getSafeLastFragment() != null ? LaunchActivity.getSafeLastFragment() : from, app, path), delayMs > 0 ? delayMs + 80 : 0);
                return;
            }
            case "url": {
                final String url = link.url;
                AndroidUtilities.runOnUIThread(() -> {
                    if (LaunchActivity.instance != null) org.telegram.messenger.browser.Browser.openUrl(LaunchActivity.instance, url);
                }, delayMs);
                return;
            }
            case "post": {
                final String post = link.post;
                AndroidUtilities.runOnUIThread(() -> {
                    org.telegram.relay.account.RelaySession s = org.telegram.relay.account.RelaySessionStore.get(account);
                    if (s != null && LaunchActivity.instance != null) org.telegram.relay.ui.RelayLinks.openFromMessage(LaunchActivity.instance, s.serverUrl + "/_redirect/pl/" + post);
                }, delayMs);
                return;
            }
            default:
                openWidgetChat(account, w.bot, delayMs);
        }
    }

    private void openChat(String bot) {
        openWidgetChat(hub.account, bot, 200);
    }

    /** The bot's chat, {@code delayMs} after now (not again when it is the screen already). */
    static void openWidgetChat(int account, String bot, long delayMs) {
        final long tl = RelayHub.botTlId(account, bot);
        if (tl == 0) return;
        AndroidUtilities.runOnUIThread(() -> {
            BaseFragment last = LaunchActivity.getSafeLastFragment();
            if (last instanceof ChatActivity && ((ChatActivity) last).getDialogId() == tl) return;
            if (last == null) return;
            Bundle args = new Bundle();
            args.putLong("user_id", tl);
            last.presentFragment(new ChatActivity(args));
        }, delayMs);
    }

    // MARK: The tile menu (§5.3)

    void showMenu(RelayHubTileView tile) {
        final HubWidget w = tile.widget();
        if (w == null || host == null || host.getParentActivity() == null) return;
        menuRows.clear();
        menuTitles.clear();
        menuWidget = w;
        final ItemOptions o = ItemOptions.makeOptions(this, host.getResourceProvider(), tile);
        // The menu is tall (up to 10 rows) and can open over the finger that held the tile: with the stock
        // hold-and-slide selection, lifting that finger without moving ran the row under it (Open Chat, Remove…).
        o.setLongPressSelectionEnabled(false);
        final boolean relevance = hub.relevanceAccount() != null && hub.store.layout().smart();
        final org.relaychat.agent.hub.HubComposer.Entry entry = shownEntries.get(w.id);
        // The title line (as iOS): "<the tile's title> · <bot>" (the template's title, A14), and why a rule placed it.
        org.relaychat.agent.hub.HubTemplate model = org.relaychat.agent.hub.HubTemplate.of(w);
        String tileTitle = model.title != null && !model.title.isEmpty() ? model.title : (w.title != null && !w.title.isEmpty() ? w.title : w.slug);
        String name = tileTitle + " · " + w.botName();
        if (relevance && entry != null && entry.reason != null && !entry.reason.isEmpty()) {
            name += "\n" + LocaleController.formatString(R.string.RelayHubShownBecause, entry.reason);
        }
        o.addText(name, 13);
        // The order of both platforms (X5): Always Show, Hide for Now ›, Show Less Like This, Move to Top, Size ›,
        // Open Chat, Mute <bot>, Remove (only Remove red).
        if (relevance) {
            final boolean pinned = entry != null && entry.pinned();
            o.add(R.drawable.msg_pin, LocaleController.getString(pinned ? R.string.RelayHubStopAlwaysShowing : R.string.RelayHubAlwaysShow),
                    () -> personAction(w, pinned ? "unpin" : "pin", 0));
            note(o, pinned ? "unpin" : "pin");
            o.add(R.drawable.msg_mute_period, LocaleController.getString(R.string.RelayHubHideForNow), () -> AndroidUtilities.runOnUIThread(() -> hideForNowMenu(tile, w), 200));
            chevron(o);
            note(o, "snooze");
            o.add(R.drawable.relay_menu_show_less, LocaleController.getString(R.string.RelayHubShowLess), () -> personAction(w, "less", 0));
            note(o, "less");
        }
        // Move to Top: with the Smart Hub, "pin at the top" (one concept: the person's manual order is the pinned list).
        o.add(R.drawable.relay_menu_move_top, LocaleController.getString(R.string.RelayHubMoveToTop), () -> {
            if (relevance) personAction(w, "pin", 0);
            else moveToTop(w.id);
        });
        note(o, "move");
        if (w.allowsSize("s") && w.allowsSize("m")) {
            // Size ▸ Small / Wide (a submenu, as iOS).
            o.add(R.drawable.relay_menu_size, LocaleController.getString(R.string.RelayHubSizeMenu), () -> AndroidUtilities.runOnUIThread(() -> sizeMenu(tile, w), 200));
            chevron(o);
            note(o, "size");
        }
        o.add(R.drawable.msg_discussion, LocaleController.formatString(R.string.RelayHubOpenChat, w.botName()), () -> {
            close(true);
            openChat(w.bot);
        });
        note(o, "chat");
        o.add(R.drawable.msg_mute, LocaleController.formatString(R.string.RelayHubMute, w.botName()), () -> mute(w.bot, true));
        note(o, "mute");
        if (hub.relevanceAccount() != null) {
            o.addChecked(hub.store.layout().smart(), LocaleController.getString(R.string.RelayHubSmart), this::toggleSmart);
            note(o, "smart");
        }
        o.addGap();
        o.add(R.drawable.msg_delete, LocaleController.getString(R.string.RelayHubRemove), true, () -> remove(w.id));
        note(o, "remove");
        o.setOnDismiss(() -> {
            if (menu == o) menu = null;
            menuGone();
        });
        menu = o;
        menuShown();
        o.show();
    }

    /** A real chevron at the row's end (a submenu follows). */
    private static void chevron(ItemOptions o) {
        View v = o.getLastView();
        if (v instanceof org.telegram.ui.ActionBar.ActionBarMenuSubItem) {
            ((org.telegram.ui.ActionBar.ActionBarMenuSubItem) v).setRightIcon(R.drawable.msg_arrowright);
        }
    }

    /** Size ▸ Small / Wide, the current one checked. */
    void sizeMenu(View anchor, final HubWidget w) {
        if (host == null || host.getParentActivity() == null || !anchor.isAttachedToWindow()) return;
        RelayHubTileView tv = tiles.get(w.id);
        final String current = tv != null && tv.tile() != null ? tv.tile().size : w.size;
        menuRows.clear();
        menuTitles.clear();
        menuWidget = w;
        final ItemOptions o = ItemOptions.makeOptions(this, host.getResourceProvider(), anchor);
        o.addChecked(!"m".equals(current), LocaleController.getString(R.string.RelayHubSizeSmall), () -> setSize(w.id, "s"));
        note(o, "size-s");
        o.addChecked("m".equals(current), LocaleController.getString(R.string.RelayHubSizeWide), () -> setSize(w.id, "m"));
        note(o, "size-m");
        o.setOnDismiss(() -> {
            if (menu == o) menu = null;
            menuGone();
        });
        menu = o;
        menuShown();
        o.show();
    }

    /**
     * A menu is up: the Smart Hub row goes (nav-09: the menu, narrower than the panel, covered its label and left the
     * switch poking out at its right). It comes back once no menu follows (a submenu opens 200 ms after its row).
     */
    private void menuShown() {
        smartRow.animate().cancel();
        smartRow.animate().alpha(0f).setDuration(120).start();
    }

    private void menuGone() {
        postDelayed(() -> {
            if (menu != null) return;
            smartRow.animate().cancel();
            smartRow.animate().alpha(1f).setDuration(160).start();
        }, 320);
    }

    private void note(ItemOptions o, String kind) {
        menuRows.add(o.getLastView());
        menuTitles.add(kind);
    }

    /** Hide for Now ▸ 1 Hour / Until Tomorrow / A Week (a snooze, synced; relevance §5.2). */
    void hideForNowMenu(View anchor, final HubWidget w) {
        if (host == null || host.getParentActivity() == null || !anchor.isAttachedToWindow()) return;
        menuRows.clear();
        menuTitles.clear();
        menuWidget = w;
        final ItemOptions o = ItemOptions.makeOptions(this, host.getResourceProvider(), anchor);
        o.add(LocaleController.getString(R.string.RelayHubHideHour), () -> personAction(w, "snooze", 3_600_000L));
        note(o, "snooze-hour");
        o.add(LocaleController.getString(R.string.RelayHubHideTomorrow), () -> personAction(w, "snooze-tomorrow", 0));
        note(o, "snooze-tomorrow");
        o.add(LocaleController.getString(R.string.RelayHubHideWeek), () -> personAction(w, "snooze", 7L * 86_400_000L));
        note(o, "snooze-week");
        o.setOnDismiss(() -> {
            if (menu == o) menu = null;
            menuGone();
        });
        menu = o;
        menuShown();
        o.show();
    }

    /** Move to Top as the tile menu does it (debug remote): with the Smart Hub, a pin at the top. */
    public void moveToTopAsMenu(String id) {
        HubWidget w = hub.store.widget(id);
        if (w != null && hub.relevanceAccount() != null && hub.store.layout().smart()) personAction(w, "pin", 0);
        else moveToTop(id);
    }

    public void moveToTop(String id) {
        hub.store.layout().moveToTop(id);
        RelayConfig.log("RelayHub", "move to top " + id);
        if (hub.relevanceAccount() != null) {
            // The composed Hub (Smart Hub off too: the manual order is its input): adopt the plan composed after it.
            requestAdopt();
            hub.composeSoon("move");
        }
        rebuild();
        scroll.smoothScrollTo(0, 0);
    }

    public void setSize(String id, String size) {
        hub.store.layout().setSize(id, size);
        RelayConfig.log("RelayHub", "size " + id + " " + size);
        if (hub.relevanceAccount() != null) {
            // The composed Hub: the person's size is an input of the composition; adopt the new one when it lands
            // (the open panel otherwise keeps its frozen plan, with the old size).
            // No rebuild here: it would adopt the old plan and spend adoptNext before the new one lands.
            requestAdopt();
            hub.composeSoon("size");
            return;
        }
        rebuild();
    }

    public void remove(final String id) {
        RelayConfig.log("RelayHub", "remove " + id);
        hub.onLane(() -> hub.store.remove(id));
    }

    public void mute(final String bot, final boolean muted) {
        RelayConfig.log("RelayHub", (muted ? "mute " : "unmute ") + bot);
        hub.onLane(() -> {
            hub.store.mute(bot, muted);
            if (!muted) hub.refreshSoon("unmute");
        });
    }

    // MARK: Debug

    JsonObject debugState() {
        JsonObject o = new JsonObject();
        o.addProperty("state", state);
        o.addProperty("progress", progress);
        o.addProperty("open", isOpen());
        o.addProperty("host", host != null ? host.getClass().getSimpleName() : "");
        JsonArray list = new JsonArray();
        for (int i = 0; i < grid.getChildCount(); i++) {
            View v = grid.getChildAt(i);
            if (!(v instanceof RelayHubTileView)) continue;
            RelayHubTileView t = (RelayHubTileView) v;
            JsonObject j = new JsonObject();
            j.addProperty("id", t.widget().id);
            j.addProperty("size", t.tile().size);
            j.addProperty("stale", t.tile().stale);
            j.addProperty("moved", t.tile().moved);
            j.addProperty("template", t.widget().template != null ? t.widget().template : "");
            j.addProperty("title", t.widget().title);
            j.addProperty("dataRev", t.widget().dataRev);
            j.addProperty("description", String.valueOf(t.getContentDescription()));
            org.relaychat.agent.hub.HubComposer.Entry e = shownEntries.get(t.widget().id);
            if (e != null) {
                j.addProperty("section", e.section);
                j.addProperty("priority", e.priority);
                if (e.reason != null) j.addProperty("reason", e.reason);
            }
            j.add("rect", rect(t));
            list.add(j);
        }
        o.add("tiles", list);
        o.addProperty("empty", empty.getVisibility() == VISIBLE);
        o.addProperty("footer", footer.getVisibility() == VISIBLE ? String.valueOf(footer.getText()) : "");
        if (footer.getVisibility() == VISIBLE) o.add("footerRect", rect(footer));
        o.add("panelRect", rect(panel));
        if (moreRow.getVisibility() == VISIBLE) {
            o.addProperty("moreText", String.valueOf(moreRow.getText()));
            o.add("moreRect", rect(moreRow));
        }
        if (hiddenHeader.getVisibility() == VISIBLE) {
            o.addProperty("hiddenText", String.valueOf(hiddenHeader.getText()));
            o.add("hiddenRect", rect(hiddenHeader));
            JsonArray rows = new JsonArray();
            for (int i = 0; i < hiddenList.getChildCount(); i++) {
                View r = hiddenList.getChildAt(i);
                JsonObject j = new JsonObject();
                j.addProperty("id", String.valueOf(r.getTag()));
                j.add("rect", rect(r));
                rows.add(j);
            }
            o.add("hiddenRows", rows);
        }
        if (smartRow.getVisibility() == VISIBLE) {
            org.relaychat.agent.hub.HubComposer.Plan pl = hub.plan();
            o.addProperty("smartText", LocaleController.getString(pl != null && pl.smart ? R.string.RelayHubSmartOn : R.string.RelayHubSmartOff));
            o.add("smartRect", rect(smartToggle));
        }
        o.add("frozen", frozen != null ? frozen.toJson() : new JsonObject());
        o.add("dimRect", rect(dim));
        JsonObject m = new JsonObject();
        m.addProperty("shown", menu != null);
        if (menu != null && menuWidget != null) {
            m.addProperty("widget", menuWidget.id);
            JsonArray rows = new JsonArray();
            for (int i = 0; i < menuRows.size(); i++) {
                JsonObject r = new JsonObject();
                r.addProperty("kind", menuTitles.get(i));
                View v = menuRows.get(i);
                if (v != null) r.add("rect", rect(v));
                rows.add(r);
            }
            m.add("rows", rows);
        }
        o.add("menu", m);
        return o;
    }

    /** Debug remote: a tile's view by widget id. */
    @Nullable
    RelayHubTileView tileView(String id) {
        return tiles.get(id);
    }

    /** Debug remote: a tile's menu, as its touch and hold. */
    public boolean debugShowMenu(String id) {
        RelayHubTileView t = tiles.get(id);
        if (t == null) return false;
        showMenu(t);
        return true;
    }

    /** Debug remote: a tile's tap (its link). */
    public boolean debugTap(String id) {
        RelayHubTileView t = tiles.get(id);
        if (t == null || t.widget() == null) return false;
        openLink(t.widget());
        return true;
    }

    public boolean debugMenuTapPublic(String kind) {
        return debugMenuTap(kind);
    }

    /** Debug remote: taps a tile menu row (performClick) by kind. */
    boolean debugMenuTap(String kind) {
        for (int i = 0; i < menuTitles.size(); i++) {
            if (menuTitles.get(i).equals(kind) && menuRows.get(i) != null && menu != null) {
                menuRows.get(i).performClick();
                return true;
            }
        }
        return false;
    }

    static JsonObject rect(View v) {
        JsonObject r = new JsonObject();
        if (v == null || !v.isAttachedToWindow()) return r;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        r.addProperty("x", loc[0]);
        r.addProperty("y", loc[1]);
        r.addProperty("w", v.getWidth());
        r.addProperty("h", v.getHeight());
        r.addProperty("cx", loc[0] + v.getWidth() / 2);
        r.addProperty("cy", loc[1] + v.getHeight() / 2);
        return r;
    }

    /** The tiles: {@code s} half width (two per row), {@code m} the full width; 96 dp high, 10 dp gaps. */
    private static final class Grid extends ViewGroup {
        private int available;
        private final List<RelayHubTileView> tiles = new ArrayList<>();
        private final List<int[]> frames = new ArrayList<>();

        Grid(Context context) {
            super(context);
            // Room above the first row for a pin that straddles a tile's corner; the tiles are not clipped.
            setPadding(dp(12), dp(10), dp(12), dp(8));
            setClipChildren(false);
            setClipToPadding(false); // the padding is that room: a clip at it cut the pin's top half
        }

        void setAvailableWidth(int w) {
            available = w;
        }

        void setTiles(List<RelayHubTileView> list) {
            removeAllViews();
            tiles.clear();
            tiles.addAll(list);
            for (RelayHubTileView t : list) {
                AndroidUtilities.removeFromParent(t);
                addView(t);
            }
            requestLayout();
        }

        private int layoutFrames(int width) {
            frames.clear();
            int gap = dp(10);
            int h = dp(RelayHubTileView.HEIGHT_DP);
            int half = (width - gap) / 2;
            int x = 0, y = 0;
            boolean rowOpen = false;
            for (RelayHubTileView t : tiles) {
                boolean wide = "m".equals(t.tile().size);
                if (wide) {
                    if (rowOpen) {
                        y += h + gap;
                        rowOpen = false;
                    }
                    frames.add(new int[]{0, y, width, h});
                    y += h + gap;
                    x = 0;
                } else if (!rowOpen) {
                    frames.add(new int[]{0, y, half, h});
                    rowOpen = true;
                    x = half + gap;
                } else {
                    frames.add(new int[]{x, y, width - x, h});
                    rowOpen = false;
                    y += h + gap;
                    x = 0;
                }
            }
            if (rowOpen) y += h + gap;
            return Math.max(0, y - (tiles.isEmpty() ? 0 : gap));
        }

        int measureHeight() {
            int w = available > 0 ? available : dp(338);
            return layoutFrames(w) + getPaddingTop() + getPaddingBottom();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int w = MeasureSpec.getSize(widthMeasureSpec) - getPaddingLeft() - getPaddingRight();
            int h = layoutFrames(w);
            for (int i = 0; i < tiles.size(); i++) {
                int[] f = frames.get(i);
                tiles.get(i).measure(MeasureSpec.makeMeasureSpec(f[2], MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(f[3], MeasureSpec.EXACTLY));
            }
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), h + getPaddingTop() + getPaddingBottom());
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            for (int i = 0; i < tiles.size() && i < frames.size(); i++) {
                int[] f = frames.get(i);
                int x = getPaddingLeft() + f[0];
                int y = getPaddingTop() + f[1];
                tiles.get(i).layout(x, y, x + f[2], y + f[3]);
            }
        }
    }
}
