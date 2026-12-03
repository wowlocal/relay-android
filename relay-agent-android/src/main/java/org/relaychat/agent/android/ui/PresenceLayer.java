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
    private boolean pillLeading;
    private float pillShare = 0.35f;
    private int bottomTaken;
    private int lastTop = -1, lastBottom = -1;

    public PresenceLayer(Context context, SheetTheme theme) {
        super(context);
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
