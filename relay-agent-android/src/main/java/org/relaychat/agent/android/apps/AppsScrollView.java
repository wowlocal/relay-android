package org.relaychat.agent.android.apps;

import android.content.Context;
import android.view.MotionEvent;
import android.widget.ScrollView;

/**
 * The Apps tab's scroll view (iOS's collection view's scroll delegate): tells when it scrolls ({@link Listener#onScroll})
 * and when scrolling starts and stops ({@link Listener#onScrollingChanged}: a drag or a fling, over when no finger is
 * down and the position has not changed for 120 ms). The widget host applies its window only when scrolling stops. The
 * benchmark drives the position itself and suppresses the state ({@link #setStateSuppressed}).
 */
public final class AppsScrollView extends ScrollView {
    public interface Listener {
        void onScroll(int y);

        void onScrollingChanged(boolean scrolling);
    }

    private static final long SETTLE_MS = 120;
    private Listener listener;
    private boolean touching;
    private boolean scrolling;
    private boolean suppressed;
    private final Runnable settle = new Runnable() {
        @Override
        public void run() {
            if (touching) return;
            setScrolling(false);
        }
    };

    public AppsScrollView(Context context) {
        super(context);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isScrolling() {
        return scrolling;
    }

    public void setStateSuppressed(boolean suppressed) {
        this.suppressed = suppressed;
        if (suppressed) {
            removeCallbacks(settle);
            scrolling = false;
        }
    }

    private void setScrolling(boolean now) {
        if (suppressed || now == scrolling) return;
        scrolling = now;
        if (listener != null) listener.onScrollingChanged(now);
    }

    @Override
    protected void onScrollChanged(int l, int t, int oldl, int oldt) {
        super.onScrollChanged(l, t, oldl, oldt);
        if (listener != null) listener.onScroll(t);
        if (suppressed) return;
        setScrolling(true);
        removeCallbacks(settle);
        postDelayed(settle, SETTLE_MS);
    }

    /**
     * A pull at the top of the grid (the Hub's, docs relay-nav-activity-hub.md §5.1): it sees every touch first (also
     * over a tile); once it takes the gesture (true), the grid and its tiles get a CANCEL and nothing more until the
     * finger lifts.
     */
    public interface PullHandler {
        boolean onTouch(MotionEvent ev);
    }

    private PullHandler pullHandler;
    private boolean pulled;

    public void setPullHandler(PullHandler handler) {
        pullHandler = handler;
    }

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (pullHandler != null) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) pulled = false;
            boolean took = pullHandler.onTouch(ev) || (pulled && action != MotionEvent.ACTION_DOWN);
            if (took) {
                if (!pulled) {
                    pulled = true;
                    MotionEvent cancel = MotionEvent.obtain(ev);
                    cancel.setAction(MotionEvent.ACTION_CANCEL);
                    super.dispatchTouchEvent(cancel);
                    cancel.recycle();
                }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    pulled = false;
                    touching = false;
                }
                return true;
            }
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                touching = true;
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                touching = false;
                if (scrolling) {
                    removeCallbacks(settle);
                    postDelayed(settle, SETTLE_MS);
                }
                break;
            default:
                break;
        }
        return super.dispatchTouchEvent(ev);
    }
}
