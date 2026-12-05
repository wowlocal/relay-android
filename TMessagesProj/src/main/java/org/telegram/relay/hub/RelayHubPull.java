package org.telegram.relay.hub;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;

import org.telegram.relay.RelayConfig;
import org.telegram.ui.ActionBar.BaseFragment;

/**
 * The Hub's pull (docs relay-nav-activity-hub.md §5.1): an overscroll at the top of the chat list (DialogsActivity's
 * unused stories overscroll path) or the Apps grid drives the panel down with the finger; past {@link #THRESHOLD_DP}
 * one haptic, and the release opens it (snap); short of it the panel springs back. Only when the Hub has widgets on a
 * server with the {@code hub} feature. Main thread.
 */
public final class RelayHubPull {
    public static final int THRESHOLD_DP = 70;
    /** The finger's travel → the panel's (a little resistance, as a rubber band). */
    private static final float DRAG = 0.85f;

    private RelayHubPanel panel;
    private float distance;
    private boolean armed;
    private View hapticView;

    /** A pull of {@code px} (finger travel, down) while the list is at its top. True when the pull took it. */
    public boolean pull(BaseFragment host, View haptic, float px) {
        if (host == null || px <= 0) return false;
        if (panel == null) {
            if (!RelayHub.reachable(host.getCurrentAccount())) return false;
            FrameLayout container = RelayHub.containerFor(host);
            RelayHub hub = RelayHub.of(host.getCurrentAccount());
            if (container == null || hub == null) return false;
            panel = RelayHubPanel.attach(container, host, hub);
            if (panel.isOpen()) {
                panel = null;
                return false;
            }
            distance = 0;
            armed = false;
            RelayConfig.log("RelayHub", "pull begins");
        }
        hapticView = haptic;
        distance += px * DRAG;
        update();
        return true;
    }

    /**
     * The finger goes back up during a pull: the panel follows; back at zero the pull ends (the panel goes) and the
     * list scrolls again. True while the pull still takes it.
     */
    public boolean pullBack(float px) {
        if (panel == null) return false;
        distance = Math.max(0, distance - px * DRAG);
        if (distance <= 0) {
            panel.releasePull(false);
            panel = null;
            armed = false;
            return false;
        }
        update();
        return true;
    }

    public boolean active() {
        return panel != null;
    }

    public float distance() {
        return distance;
    }

    private void update() {
        boolean past = distance >= dp(THRESHOLD_DP);
        if (past != armed) {
            armed = past;
            if (past && hapticView != null) {
                try {
                    hapticView.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
                } catch (Exception ignore) {
                }
            }
        }
        if (panel != null) panel.setPull(distance);
    }

    /** The finger lifted: open past the threshold, else spring back. */
    public void release() {
        if (panel == null) return;
        boolean open = distance >= dp(THRESHOLD_DP);
        RelayConfig.log("RelayHub", "pull released distance=" + Math.round(distance / org.telegram.messenger.AndroidUtilities.density) + "dp open=" + open);
        panel.releasePull(open);
        panel = null;
        distance = 0;
        armed = false;
    }

    /**
     * The Apps grid's pull: the grid's {@code AppsScrollView} hands every touch here first (also over a tile); a
     * downward drag past the touch slop while the grid is at its top becomes the pull, the rest stays the grid's.
     */
    public static void attach(final org.relaychat.agent.android.apps.AppsScrollView scroll, final BaseFragment host) {
        final RelayHubPull pull = new RelayHubPull();
        final float[] start = {0, 0};
        final float[] last = {0};
        final int slop = android.view.ViewConfiguration.get(scroll.getContext()).getScaledTouchSlop();
        scroll.setPullHandler(ev -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    start[0] = ev.getRawX();
                    start[1] = ev.getRawY();
                    last[0] = ev.getRawY();
                    return false;
                case MotionEvent.ACTION_MOVE: {
                    float dy = ev.getRawY() - last[0];
                    last[0] = ev.getRawY();
                    if (pull.active()) {
                        if (dy >= 0) pull.pull(host, scroll, dy);
                        else pull.pullBack(-dy);
                        return true;
                    }
                    float total = ev.getRawY() - start[1];
                    if (total > slop && Math.abs(ev.getRawX() - start[0]) < total && scroll.getScrollY() <= 0 && !scroll.canScrollVertically(-1)) {
                        return pull.pull(host, scroll, total - slop);
                    }
                    return false;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (pull.active()) {
                        pull.release();
                        return true;
                    }
                    return false;
            }
            return false;
        });
    }
}
