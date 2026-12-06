package org.relaychat.agent.android.apps;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.GridPacker;

/**
 * A widget on the Apps tab (iOS {@code RelayWidgetCell}): its glass tile filling its 2- or 4-row slot, with no name
 * under it (docs relay-apps-layout.md: the space goes to the widget; TalkBack still reads "<widget>, <app> widget"), a
 * NEW badge on the glass's corner while the widget is fresh. A plain widget is tapped as a whole (its page takes no touches):
 * the cell's click opens the app, touch and hold is the menu, touch-down prewarms the app. An interactive widget's
 * touches go to its page (it opens the app itself for a tap outside its controls); touch and hold still opens the
 * menu, and a vertical pan still scrolls the tab (the scroll view takes it past the touch slop).
 */
public final class WidgetCellView extends FrameLayout {
    /** What the tab does for the cell. */
    public interface Listener {
        void onTouchDown(WidgetCellView cell);

        void onTap(WidgetCellView cell);

        void onLongPress(WidgetCellView cell);

        /** An interactive widget showing only its picture was touched: its live page is wanted now. */
        default void onNeedsLive(WidgetCellView cell) {
        }
    }

    public final GridItem item;
    public final WidgetTileView tile;
    private final TextView badge;
    /** Always Show (relevance design §5.2): a small pin glyph in the glass's top-left corner. */
    private final PinGlyph pin;
    private final float density;
    private float glassW, glassH;
    private boolean interactive;
    /**
     * This gesture goes to the page: an interactive widget whose live page shows. One past the live cap shows only its
     * picture: it is a button then (its tap opens the app) and its touch-down asks for its page (iOS parity).
     */
    private boolean pageTouch;
    private Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final int slop;
    private float downX, downY;
    private boolean longPressed;
    /** An interactive widget's touch turned into a vertical pan: it belongs to the tab's scroll view. */
    private boolean verticalPan;
    private float lastRawY;
    private android.view.VelocityTracker velocity;
    private final Runnable longPress = new Runnable() {
        @Override
        public void run() {
            longPressed = true;
            setPressedScale(false);
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            if (listener != null) listener.onLongPress(WidgetCellView.this);
        }
    };

    public WidgetCellView(Context context, GridItem item) {
        super(context);
        this.item = item;
        this.density = context.getResources().getDisplayMetrics().density;
        this.slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setClipChildren(false);
        setClipToPadding(false);
        tile = new WidgetTileView(context);
        addView(tile);
        badge = new TextView(context);
        badge.setText("NEW");
        badge.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 9);
        badge.setTypeface(Typeface.DEFAULT_BOLD);
        badge.setTextColor(0xFFFFFFFF);
        badge.setGravity(Gravity.CENTER);
        badge.setPadding(dp(5), 0, dp(5), 0);
        GradientDrawable pill = new GradientDrawable();
        pill.setColor(0xFF34C759);
        pill.setCornerRadius(dp(8));
        badge.setBackground(pill);
        badge.setVisibility(GONE);
        badge.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(badge);
        pin = new PinGlyph(context);
        pin.setVisibility(GONE);
        pin.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        addView(pin);
        setClickable(true);
    }

    private int dp(float v) {
        return Math.round(v * density);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** The widget's look: glass size (px; its whole slot), its app's name (for TalkBack), fresh or not, interactive or not. */
    public void configure(String appName, String widgetName, String placeholder, int textColor, float glassWidthPx, float glassHeightPx,
                          boolean fresh, boolean interactive) {
        this.glassW = glassWidthPx;
        this.glassH = glassHeightPx;
        this.interactive = interactive;
        tile.setCornerRadius(GridPacker.Metrics.cornerRadius(item.size) * density);
        tile.setPlaceholder(placeholder);
        badge.setVisibility(fresh ? VISIBLE : GONE);
        // A plain widget is one button (it opens the app); an interactive one leaves its page reachable.
        setContentDescription(widgetName + ", " + appName + " widget");
        setImportantForAccessibility(interactive ? IMPORTANT_FOR_ACCESSIBILITY_AUTO : IMPORTANT_FOR_ACCESSIBILITY_YES);
        requestLayout();
    }

    /** The person pinned the widget on this device (Always Show). */
    public void setPinned(boolean pinned) {
        pin.setVisibility(pinned ? VISIBLE : GONE);
        setContentDescription(String.valueOf(getContentDescription()).replace(", always shown", "") + (pinned ? ", always shown" : ""));
    }

    public boolean isPinned() {
        return pin.getVisibility() == VISIBLE;
    }

    public boolean isFresh() {
        return badge.getVisibility() == VISIBLE;
    }

    public boolean isInteractive() {
        return interactive;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int h = MeasureSpec.getSize(heightMeasureSpec);
        int gw = glassW > 0 ? Math.round(glassW) : w;
        int gh = glassH > 0 ? Math.round(glassH) : w;
        tile.measure(MeasureSpec.makeMeasureSpec(gw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(gh, MeasureSpec.EXACTLY));
        badge.measure(MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), MeasureSpec.makeMeasureSpec(dp(16), MeasureSpec.EXACTLY));
        pin.measure(MeasureSpec.makeMeasureSpec(PinGlyph.box(density), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(PinGlyph.box(density), MeasureSpec.EXACTLY));
        setMeasuredDimension(w, h);
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int w = r - l;
        int gw = tile.getMeasuredWidth();
        int left = (int) Math.floor((w - gw) / 2.0);
        tile.layout(left, 0, left + gw, tile.getMeasuredHeight());
        int bw = Math.max(dp(16), badge.getMeasuredWidth());
        int bx = left + gw - bw + dp(6);
        badge.layout(bx, -dp(6), bx + bw, -dp(6) + dp(16));
        // Always Show's pin straddles the glass's top-trailing corner as the NEW badge does (its centre 2 dp inside the
        // corner, a ring in the background colour); just leading of the badge on the same edge when that shows.
        int box = PinGlyph.box(density);
        // Spaced from the NEW pill: the ring's edge 4 dp before it.
        int cx = badge.getVisibility() == VISIBLE ? bx - dp(4) - Math.round(10.5f * density) : left + gw - dp(2);
        int cy = dp(2);
        pin.layout(cx - box / 2, cy - box / 2, cx - box / 2 + box, cy - box / 2 + box);
    }

    /** Always Show's mark ({@link PinMark}: the same on Hub and Apps tiles), an 18 dp disc in a 1.5 dp background ring. */
    static final class PinGlyph extends android.view.View {
        private final android.graphics.Paint ring = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);

        PinGlyph(Context c) {
            super(c);
            ring.setColor(0);
        }

        /** The view's side: the disc (18 dp) and its ring (1.5 dp each side). */
        static int box(float density) {
            return Math.round(21f * density);
        }

        void setRing(int color) {
            ring.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(android.graphics.Canvas canvas) {
            float w = getWidth(), h = getHeight(), d = getResources().getDisplayMetrics().density;
            // The view is centred on the pin; drawOnCorner takes the corner 2 dp out from that centre.
            PinMark.drawOnCorner(canvas, w / 2f + 2f * d, h / 2f - 2f * d, 9f * d, 2f * d, ring.getColor(), 1.5f * d);
        }
    }

    /** The pin's ring: the colour behind the tiles (the tab's background). */
    public void setPinRing(int color) {
        pin.setRing(color);
    }

    /** The glass's rect in this cell (the morph's source, taps). */
    public android.graphics.Rect glassRect() {
        return new android.graphics.Rect(tile.getLeft(), tile.getTop(), tile.getRight(), tile.getBottom());
    }

    private void setPressedScale(boolean pressed) {
        if (pageTouch) return;
        tile.animate().scaleX(pressed ? 0.96f : 1f).scaleY(pressed ? 0.96f : 1f).setDuration(pressed ? 80 : 220).start();
    }

    private ScrollView scrollParent() {
        android.view.ViewParent p = getParent();
        while (p != null && !(p instanceof ScrollView)) p = p.getParent();
        return (ScrollView) p;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        // A plain widget's page takes no touches: the cell handles them all.
        return !pageTouch || super.onInterceptTouchEvent(ev);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pageTouch = interactive && tile.liveShown();
                if (interactive && !pageTouch && listener != null) listener.onNeedsLive(this);
                downX = ev.getX();
                downY = ev.getY();
                longPressed = false;
                verticalPan = false;
                main.removeCallbacks(longPress);
                main.postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
                setPressedScale(true);
                if (listener != null && !pageTouch) listener.onTouchDown(this);
                break;
            case MotionEvent.ACTION_MOVE:
                if (Math.abs(ev.getX() - downX) > slop || Math.abs(ev.getY() - downY) > slop) {
                    main.removeCallbacks(longPress);
                    setPressedScale(false);
                }
                if (pageTouch && !verticalPan && Math.abs(ev.getY() - downY) > slop && Math.abs(ev.getY() - downY) > Math.abs(ev.getX() - downX)) {
                    // The page's own scrolling is off: a vertical pan scrolls the tab. The web view keeps its parents from
                    // intercepting (measured on the emulator: the tab's scroll view never took the pan), so the cell takes
                    // the gesture itself: the page gets a cancel (no click) and the scroll view is moved and flung here.
                    verticalPan = true;
                    MotionEvent cancel = MotionEvent.obtain(ev);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                    lastRawY = ev.getRawY();
                    velocity = android.view.VelocityTracker.obtain();
                    velocity.addMovement(ev);
                    return true;
                }
                if (verticalPan) {
                    ScrollView sv = scrollParent();
                    if (sv != null) sv.scrollBy(0, Math.round(lastRawY - ev.getRawY()));
                    lastRawY = ev.getRawY();
                    if (velocity != null) velocity.addMovement(ev);
                    return true;
                }
                break;
            case MotionEvent.ACTION_UP:
                main.removeCallbacks(longPress);
                setPressedScale(false);
                if (verticalPan) {
                    ScrollView sv = scrollParent();
                    if (velocity != null) {
                        velocity.addMovement(ev);
                        velocity.computeCurrentVelocity(1000);
                        if (sv != null) sv.fling(-Math.round(velocity.getYVelocity()));
                        velocity.recycle();
                        velocity = null;
                    }
                    verticalPan = false;
                    return true;
                }
                if (!longPressed && !pageTouch && Math.abs(ev.getX() - downX) <= slop && Math.abs(ev.getY() - downY) <= slop) {
                    if (listener != null) listener.onTap(this);
                }
                if (longPressed && pageTouch) {
                    // The page must not see the end of a touch and hold as a click.
                    MotionEvent cancel = MotionEvent.obtain(ev);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                    return true;
                }
                break;
            case MotionEvent.ACTION_CANCEL:
                main.removeCallbacks(longPress);
                setPressedScale(false);
                if (verticalPan) {
                    verticalPan = false;
                    if (velocity != null) {
                        velocity.recycle();
                        velocity = null;
                    }
                    return true;
                }
                break;
            default:
                break;
        }
        if (!pageTouch) {
            return true; // the cell consumes the gesture; tap and hold are handled above
        }
        return super.dispatchTouchEvent(ev);
    }
}
