package org.relaychat.agent.android.apps;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Display;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

/**
 * Asks for the display's highest refresh rate while the expanded card moves (docs relay-apps-layout.md; iOS
 * {@code RelayHighFrameRate}): the window's preferred display mode is the one of the current resolution with the highest
 * refresh rate (a 120 Hz panel that idles at 60 Hz goes to 120 Hz), and on Android 15+ the animating view asks for the
 * high frame rate category too. Held for a time (a later call extends it), then the window's own preference comes back.
 * Main thread. Measure with {@code adb shell dumpsys gfxinfo <pkg> framestats}.
 */
public final class HighFrameRate {
    private HighFrameRate() {
    }

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static Window held;
    private static int savedModeId;
    private static View heldView;
    private static long until;
    /** The mode asked for last (debug): {@code {modeId, refreshRate}}, 0 when none. */
    public static volatile float lastRate;
    public static volatile int lastModeId;

    private static final Runnable release = new Runnable() {
        @Override
        public void run() {
            long now = SystemClock.uptimeMillis();
            if (now < until) {
                main.postDelayed(this, until - now);
                return;
            }
            releaseNow();
        }
    };

    /** Holds the highest rate for {@code ms} from now, for {@code view}'s window. */
    public static void hold(View view, long ms) {
        if (view == null) return;
        until = Math.max(until, SystemClock.uptimeMillis() + ms);
        Window window = windowOf(view.getContext());
        if (window != null && held != window) {
            releaseNow();
            try {
                Display display = view.getDisplay();
                if (display != null) {
                    Display.Mode current = display.getMode();
                    Display.Mode best = current;
                    for (Display.Mode m : display.getSupportedModes()) {
                        if (m.getPhysicalWidth() == current.getPhysicalWidth() && m.getPhysicalHeight() == current.getPhysicalHeight()
                                && m.getRefreshRate() > best.getRefreshRate()) {
                            best = m;
                        }
                    }
                    WindowManager.LayoutParams lp = window.getAttributes();
                    savedModeId = lp.preferredDisplayModeId;
                    lastRate = best.getRefreshRate();
                    lastModeId = best.getModeId();
                    if (lp.preferredDisplayModeId != best.getModeId()) {
                        lp.preferredDisplayModeId = best.getModeId();
                        window.setAttributes(lp);
                    }
                    held = window;
                }
            } catch (RuntimeException ignore) {
                // a window that refuses: the system's rate
            }
        }
        if (Build.VERSION.SDK_INT >= 35 && heldView != view) {
            if (heldView != null) heldView.setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT);
            view.setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_HIGH);
            heldView = view;
        }
        main.removeCallbacks(release);
        main.postDelayed(release, Math.max(0, until - SystemClock.uptimeMillis()));
    }

    private static void releaseNow() {
        if (held != null) {
            try {
                WindowManager.LayoutParams lp = held.getAttributes();
                if (lp.preferredDisplayModeId != savedModeId) {
                    lp.preferredDisplayModeId = savedModeId;
                    held.setAttributes(lp);
                }
            } catch (RuntimeException ignore) {
                // the window went
            }
            held = null;
        }
        if (Build.VERSION.SDK_INT >= 35 && heldView != null) {
            heldView.setRequestedFrameRate(View.REQUESTED_FRAME_RATE_CATEGORY_DEFAULT);
        }
        heldView = null;
    }

    /** Whether a hold is in effect now (debug). */
    public static boolean holding() {
        return held != null && SystemClock.uptimeMillis() < until;
    }

    static Window windowOf(Context c) {
        while (c instanceof ContextWrapper) {
            if (c instanceof Activity) return ((Activity) c).getWindow();
            c = ((ContextWrapper) c).getBaseContext();
        }
        return null;
    }
}
