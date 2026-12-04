package org.relaychat.agent.android.ui;

import android.content.Context;
import android.os.Build;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowInsets;
import android.widget.FrameLayout;

/**
 * The agent's presence over the host's screens (docs/relay/AGENT-OFFSCREEN.md §5.1, iOS {@code AgentPresenceOverlay}):
 * a full-size layer that is not clickable, so every touch outside the pill and the cards reaches the views below it,
 * with the attention glow, the pill and one card at a time under the status bar. It keeps the pill clear of the
 * status bar, the navigation bar, the keyboard and the host's bottom bar ({@link #setBottomTaken}). The host also uses
 * it as the view whose {@code keepScreenOn} keeps the screen on while an agent works (review B4: Telegram clears the
 * window flag in several places; a view's flag is independent of it). Nothing here is focusable.
 */
public final class PresenceLayer extends FrameLayout {
    private final EdgeGlow glow;
    private final AgentPill pill;
    private final FrameLayout cards;
    /** Parallel tasks: "2 more" while one task is watched (top trailing corner, under the status bar). */
    private final android.widget.TextView more;
    private final android.graphics.drawable.GradientDrawable moreBg;
    /** The task list while it is open (modal), or null. */
    private TaskList list;
    /** A one-shot line ("Closed Vitalik · flights to make room"), shown under the status bar for a few seconds. */
    private final android.widget.TextView notice;
    private boolean pillLeading;
    private float pillShare = 0.35f;
    private int bottomTaken;
    private int lastTop = -1, lastBottom = -1;

    public PresenceLayer(Context context, SheetTheme theme) {
        super(context);
        this.accentColor = theme.accent;
        this.primaryColor = theme.primaryText;
        setClickable(false);
        setFocusable(false);
        setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        setClipChildren(false);
        setContentDescription("relay-agent-presence");
        glow = new EdgeGlow(context, theme.accent);
        addView(glow, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        pill = new AgentPill(context, theme);
        pill.setVisibility(GONE);
        addView(pill, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END));
        cards = new FrameLayout(context);
        cards.setClickable(false);
        cards.setClipChildren(false);
        // A card is above the pill (both are lifted; siblings draw by elevation).
        cards.setElevation(SheetTheme.dp(context, 14));
        addView(cards, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP));
        more = new android.widget.TextView(context);
        more.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
        more.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        more.setTextColor(theme.primaryText);
        moreBg = new android.graphics.drawable.GradientDrawable();
        moreBg.setCornerRadius(SheetTheme.dp(context, 16));
        moreBg.setColor(theme.card);
        moreBg.setStroke(SheetTheme.dp(context, 1), theme.separator);
        more.setBackground(moreBg);
        more.setPadding(SheetTheme.dp(context, 12), SheetTheme.dp(context, 6), SheetTheme.dp(context, 12), SheetTheme.dp(context, 6));
        more.setElevation(SheetTheme.dp(context, 10));
        more.setClickable(true);
        more.setFocusable(false);
        more.setVisibility(GONE);
        more.setContentDescription("relay-agent-more");
        addView(more, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.END));
        notice = new android.widget.TextView(context);
        notice.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13);
        notice.setTextColor(0xFFFFFFFF);
        android.graphics.drawable.GradientDrawable nb = new android.graphics.drawable.GradientDrawable();
        nb.setCornerRadius(SheetTheme.dp(context, 14));
        nb.setColor(0xE0202124);
        notice.setBackground(nb);
        notice.setPadding(SheetTheme.dp(context, 14), SheetTheme.dp(context, 8), SheetTheme.dp(context, 14), SheetTheme.dp(context, 8));
        notice.setElevation(SheetTheme.dp(context, 12));
        notice.setVisibility(GONE);
        notice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        addView(notice, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
    }

    /** The "N more" pill (parallel tasks): {@code n} other live tasks, {@code accent} when one needs the person; 0 hides it. */
    public void setMore(int n, boolean accent, View.OnClickListener tap) {
        if (n <= 0) {
            more.setVisibility(GONE);
            return;
        }
        more.setText((accent ? "● " : "") + n + " more");
        more.setTextColor(accent ? accent() : primaryText());
        more.setContentDescription(n + " more agent task" + (n == 1 ? "" : "s") + (accent ? ", one needs you" : "") + ". Double-tap to show them.");
        more.setOnClickListener(tap);
        more.setVisibility(VISIBLE);
        more.bringToFront();
    }

    private int accentColor = 0xFF2AABEE;
    private int primaryColor = 0xFF000000;

    private int accent() {
        return accentColor;
    }

    private int primaryText() {
        return primaryColor;
    }

    public boolean moreShown() {
        return more.getVisibility() == VISIBLE;
    }

    public String moreText() {
        return moreShown() ? more.getText().toString() : "";
    }

    public android.graphics.Rect moreRect() {
        return moreShown() ? HoldMenu.screenRect(more) : null;
    }

    /** The eviction notice on screen (px), null when hidden. */
    public android.graphics.Rect noticeRect() {
        return notice.getVisibility() == VISIBLE ? HoldMenu.screenRect(notice) : null;
    }

    /** A one-shot line for a few seconds (the eviction notice); null hides it. Announced to a screen reader. */
    public void setNotice(String text) {
        if (text == null || text.isEmpty()) {
            notice.setVisibility(GONE);
            return;
        }
        if (!text.contentEquals(notice.getText()) || notice.getVisibility() != VISIBLE) {
            notice.setText(text);
            notice.setVisibility(VISIBLE);
            notice.bringToFront();
            notice.announceForAccessibility(text);
        }
    }

    public String noticeText() {
        return notice.getVisibility() == VISIBLE ? notice.getText().toString() : "";
    }

    /** Opens the task list (modal) with {@code rows}; the card's top at {@code top} (px), or under the status bar if negative. */
    public TaskList showList(SheetTheme theme, java.util.List<TaskList.Row> rows, int top, TaskList.Listener listener) {
        if (list == null) {
            list = new TaskList(getContext(), theme);
            addView(list, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            list.setElevation(SheetTheme.dp(getContext(), 20));
        }
        list.setListener(listener);
        list.setRows(rows);
        int[] in = insets();
        list.setCardTop(top >= 0 ? top : in[0] + SheetTheme.dp(getContext(), 8));
        list.bringToFront();
        // The list is modal for a screen reader too.
        for (int i = 0; i < getChildCount(); i++) {
            View c = getChildAt(i);
            if (c != list) c.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        }
        list.announceForAccessibility(rows.size() + " agent tasks");
        return list;
    }

    public TaskList list() {
        return list;
    }

    public void closeList() {
        if (list != null) {
            removeView(list);
            list = null;
            for (int i = 0; i < getChildCount(); i++) getChildAt(i).setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        }
    }

    public AgentPill pill() {
        return pill;
    }

    /**
     * The layer is dropped (its activity went): the infinite animators stop. A running ValueAnimator is held by the
     * process's animation handler, and its listener holds the view and so the activity (independent review, minor).
     */
    public void release() {
        glow.setGlowing(false);
        pill.stopAnimations();
    }

    public EdgeGlow glow() {
        return glow;
    }

    /** Where the pill rests: the edge and its centre's height as a share of the free height (remembered by the host). */
    public void setPillPlace(boolean leading, float share) {
        pillLeading = leading;
        pillShare = Math.max(0f, Math.min(1f, share));
        pill.setTranslationX(0);
        pill.setTranslationY(0);
        requestLayout();
    }

    public boolean pillLeading() {
        return pillLeading;
    }

    public float pillShare() {
        return pillShare;
    }

    /** What the host's own bottom bar takes (the main tabs), px. */
    public void setBottomTaken(int px) {
        if (px != bottomTaken) {
            bottomTaken = px;
            requestLayout();
        }
    }

    /** The card shown now (one at a time), or null. */
    public PromptCard card() {
        return cards.getChildCount() > 0 ? (PromptCard) cards.getChildAt(0) : null;
    }

    public void showCard(PromptCard card) {
        cards.removeAllViews();
        if (card == null) return;
        int m = SheetTheme.dp(getContext(), 6);
        LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP);
        lp.leftMargin = m;
        lp.rightMargin = m;
        cards.addView(card, lp);
        card.appeared();
        requestLayout();
    }

    public void removeCard(PromptCard card) {
        if (card != null && card.getParent() == cards) cards.removeView(card);
    }

    private int[] insets() {
        int top = 0, bottom = 0;
        WindowInsets wi = getRootWindowInsets();
        if (wi != null) {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets bars = wi.getInsets(WindowInsets.Type.statusBars() | WindowInsets.Type.displayCutout());
                android.graphics.Insets nav = wi.getInsets(WindowInsets.Type.navigationBars());
                android.graphics.Insets ime = wi.getInsets(WindowInsets.Type.ime());
                top = bars.top;
                bottom = Math.max(nav.bottom, ime.bottom);
            } else {
                top = wi.getSystemWindowInsetTop();
                bottom = wi.getSystemWindowInsetBottom();
            }
        }
        return new int[]{top, bottom};
    }

    /** The keyboard's height over the window now (px), 0 without one. */
    public int imeHeight() {
        WindowInsets wi = getRootWindowInsets();
        if (wi == null || Build.VERSION.SDK_INT < 30) return 0;
        return wi.isVisible(WindowInsets.Type.ime()) ? wi.getInsets(WindowInsets.Type.ime()).bottom : 0;
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int[] in = insets();
        lastTop = in[0];
        lastBottom = in[1];
        // Cards under the status bar.
        LayoutParams cl = (LayoutParams) cards.getLayoutParams();
        int ctop = in[0] + SheetTheme.dp(getContext(), 6);
        if (cl.topMargin != ctop) {
            cl.topMargin = ctop;
            cards.setLayoutParams(cl);
        }
        super.onLayout(changed, l, t, r, b);
        // The pill: its edge, its height share of the free band between the status bar and what the bottom takes.
        int m = SheetTheme.dp(getContext(), 8);
        int freeTop = in[0] + m;
        if (cards.getChildCount() > 0 && cards.getHeight() > 0) {
            // The pill stays clear of a card shown under the status bar.
            freeTop = Math.max(freeTop, cards.getBottom() + m);
        }
        int freeBottom = (b - t) - Math.max(in[1], bottomTaken) - m;
        int h = pill.getMeasuredHeight(), w = pill.getMeasuredWidth();
        int cy = freeTop + Math.round((freeBottom - freeTop) * pillShare);
        int top = Math.max(freeTop, Math.min(freeBottom - h, cy - h / 2));
        int left = pillLeading ? m : (r - l) - m - w;
        pill.layout(left, top, left + w, top + h);
        // "N more" at the top trailing corner under the status bar (clear of the watched page's bar at the bottom and
        // of a request card docked there); the notice centred under it.
        if (more.getVisibility() == VISIBLE) {
            int mw = more.getMeasuredWidth(), mh = more.getMeasuredHeight();
            int mt = in[0] + SheetTheme.dp(getContext(), 56);
            more.layout((r - l) - m - mw, mt, (r - l) - m, mt + mh);
        }
        if (notice.getVisibility() == VISIBLE) {
            // A small toast by the pill (above it, else under it), on the pill's side: never over the chat's header
            // (independent review nit: centred under the status bar it covered the header for 4 s).
            int nw = Math.min(notice.getMeasuredWidth(), (r - l) - 2 * m), nh = notice.getMeasuredHeight();
            int nt = top - m - nh;
            if (nt < freeTop) nt = top + h + m;
            int nl = pillLeading ? m : (r - l) - m - nw;
            notice.layout(nl, nt, nl + nw, nt + nh);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasWindowFocus) {
        super.onWindowFocusChanged(hasWindowFocus);
        requestLayout();
    }

    @Override
    public WindowInsets onApplyWindowInsets(WindowInsets insets) {
        // Read only: the insets go on to the siblings untouched.
        requestLayout();
        return insets;
    }

    /** Touches go through except on the pill and a card (a non-clickable parent returns false). */
    @Override
    public boolean onTouchEvent(MotionEvent event) {
        return false;
    }

    /** The insets used by the last layout (debug state): status bar + cutout, max(navigation bar, keyboard). */
    public String debugInsets() {
        return "top=" + lastTop + " bottom=" + lastBottom + " bottomTaken=" + bottomTaken + " ime=" + imeHeight();
    }
}
