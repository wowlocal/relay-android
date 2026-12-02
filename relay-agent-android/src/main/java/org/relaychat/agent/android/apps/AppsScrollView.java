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

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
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
