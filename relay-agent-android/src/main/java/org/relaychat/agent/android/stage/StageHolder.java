package org.relaychat.agent.android.stage;

import android.app.Activity;
import android.content.Context;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

/**
 * The stage of the agent's offscreen pages (docs/relay/AGENT-OFFSCREEN.md §3.2): a 1×1 px, alpha 0.01, clipped holder at
 * index 0 of the activity's {@code android.R.id.content}, behind everything the person sees. Each child (a staged
 * browser's window view) is laid out at the <b>window size</b>, never {@code MATCH_PARENT} (measured: a holder-sized
 * WebView reports a 4×4 viewport and loses its scroll position), so a staged page has the viewport it has when watched.
 *
 * <p>It takes no touches (a touch at pixel 0,0 never reaches a page), hides its children from accessibility and blocks
 * their focus (a native agent tap must never move the person's focus or raise their keyboard, pass 2 (d)). Views added
 * while the activity is stopped are measured and laid out by hand (review B3: a stopped window runs no traversal).
 * Telegram-free; main thread only.
 */
public final class StageHolder extends FrameLayout {
    private final View.OnLayoutChangeListener contentListener = new View.OnLayoutChangeListener() {
        @Override
        public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
            if (r - l != or - ol || b - t != ob - ot) resizeChildren();
        }
    };
    private ViewGroup content;

    private StageHolder(Context context) {
        super(context);
        setAlpha(0.01f);
        setClipChildren(true);
        setClipToPadding(true);
        setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        setFocusable(false);
        setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        if (android.os.Build.VERSION.SDK_INT >= 26) setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
    }

    /**
     * The stage of {@code activity}: the one already in its content view, else a new one added at index 0. Called
     * before every add (the activity can change).
     */
    public static StageHolder install(Activity activity) {
        if (activity == null) return null;
        ViewGroup content = activity.findViewById(android.R.id.content);
        if (content == null) return null;
        for (int i = 0; i < content.getChildCount(); i++) {
            if (content.getChildAt(i) instanceof StageHolder) return (StageHolder) content.getChildAt(i);
        }
        StageHolder holder = new StageHolder(activity);
        holder.content = content;
        content.addView(holder, 0, new FrameLayout.LayoutParams(1, 1));
        content.addOnLayoutChangeListener(holder.contentListener);
        return holder;
    }

    /** The window size the children get: the content view's, else the decor's, else the display's. */
    public int[] windowSize() {
        int w = content != null ? content.getWidth() : 0, h = content != null ? content.getHeight() : 0;
        if ((w <= 0 || h <= 0) && getRootView() != null) {
            w = getRootView().getWidth();
            h = getRootView().getHeight();
        }
        if (w <= 0 || h <= 0) {
            android.util.DisplayMetrics m = getResources().getDisplayMetrics();
            w = m.widthPixels;
            h = m.heightPixels;
        }
        return new int[]{w, h};
    }

    /** Puts {@code view} on the stage, on top of the other staged views (a popup over its opener). */
    public void add(View view) {
        if (view == null) return;
        if (view.getParent() == this) {
            bringChildToFront(view);
            return;
        }
        if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
        int[] size = windowSize();
        addView(view, new FrameLayout.LayoutParams(size[0], size[1]));
        layoutByHand(view, size);
    }

    /** Takes {@code view} off the stage (watching it, closing it). */
    public void remove(View view) {
        if (view != null && view.getParent() == this) removeView(view);
    }

    public boolean holds(View view) {
        return view != null && view.getParent() == this;
    }

    /** The window changed size (rotation, split screen): every staged page follows. */
    void resizeChildren() {
        int[] size = windowSize();
        for (int i = 0; i < getChildCount(); i++) {
            View child = getChildAt(i);
            ViewGroup.LayoutParams lp = child.getLayoutParams();
            if (lp.width != size[0] || lp.height != size[1]) {
                lp.width = size[0];
                lp.height = size[1];
                child.setLayoutParams(lp);
            }
            layoutByHand(child, size);
        }
    }

    /** Review B3: a stopped window runs no traversal, so a view added then would stay 0×0. */
    private static void layoutByHand(View view, int[] size) {
        view.measure(MeasureSpec.makeMeasureSpec(size[0], MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(size[1], MeasureSpec.EXACTLY));
        view.layout(0, 0, size[0], size[1]);
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        return false;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        return true;
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (content != null) content.removeOnLayoutChangeListener(contentListener);
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (content != null) {
            content.removeOnLayoutChangeListener(contentListener);
            content.addOnLayoutChangeListener(contentListener);
        }
    }
}
