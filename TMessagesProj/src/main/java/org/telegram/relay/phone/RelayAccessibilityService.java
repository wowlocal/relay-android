package org.telegram.relay.phone;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Path;
import android.graphics.Rect;
import android.hardware.HardwareBuffer;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.relaychat.agent.phone.PhoneDevice;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Relay's accessibility service (docs/relay/AGENT-PHONE.md): the phone's side of the phone verbs. While the person has
 * turned it on in Settings → Accessibility it may read the screen's accessibility tree, perform gestures and (Android
 * 11+) take screenshots, so an agent the person allowed can open another app and use it for them. It does nothing at
 * all until a phone command arrives: events only keep the time of the last screen change for the settle rule.
 *
 * <p>Everything that touches the accessibility APIs is here; {@code RelayPhoneHost} turns the result into the
 * Telegram-free {@link PhoneDevice} the session's phone lane calls from a background thread.
 */
public class RelayAccessibilityService extends AccessibilityService {
    private static final String TAG = "RelayPhoneA11y";
    private static volatile RelayAccessibilityService instance;

    /** When the screen last changed, on {@link SystemClock#elapsedRealtime()} (the session's clock). */
    private static volatile long lastChangeMs;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor shotExecutor = new Executor() {
        @Override
        public void execute(Runnable r) {
            new Thread(r, "relay-phone-shot").start();
        }
    };

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        lastChangeMs = SystemClock.elapsedRealtime();
        Log.i(TAG, "service connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        lastChangeMs = SystemClock.elapsedRealtime();
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (instance == this) instance = null;
        Log.i(TAG, "service unbound");
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    // MARK: Static accessors (any thread)

    public static boolean connected() {
        return instance != null;
    }

    /** The connected service, or null (RelayPhoneHost's look at windows and screens). */
    public static RelayAccessibilityService current() {
        return instance;
    }

    public static long lastChangeElapsedMs() {
        return lastChangeMs;
    }

    // MARK: The screen's tree

    /**
     * The visible windows' nodes in reading order: the focused (active) window first, then the other application and
     * system windows above it (a dialog, a permission prompt). Input method and Relay's own assisted windows are
     * skipped.
     */
    public List<PhoneDevice.Node> flatten() {
        List<PhoneDevice.Node> out = new ArrayList<PhoneDevice.Node>();
        List<AccessibilityNodeInfo> roots = new ArrayList<AccessibilityNodeInfo>();
        AccessibilityNodeInfo active = null;
        try {
            active = getRootInActiveWindow();
        } catch (Throwable t) {
            Log.w(TAG, "rootInActiveWindow: " + t);
        }
        if (active != null) roots.add(active);
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null) {
                // getWindows is ordered topmost first: append the application/system windows below the active one.
                for (int i = windows.size() - 1; i >= 0; i--) {
                    AccessibilityWindowInfo w = windows.get(i);
                    if (w == null) continue;
                    if (w.getType() == AccessibilityWindowInfo.TYPE_INPUT_METHOD) continue;
                    if (w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION && w.getType() != AccessibilityWindowInfo.TYPE_SYSTEM) continue;
                    if (w.getType() == AccessibilityWindowInfo.TYPE_SYSTEM) {
                        // The status and navigation bars are thin strips of the system window type: their nodes
                        // ("Back", "Home", "More options", the clock, notifications) are not the app's controls. A dialog
                        // of the system is a real window, not a strip.
                        Rect wb = new Rect();
                        w.getBoundsInScreen(wb);
                        if (wb.height() < 180 || wb.width() < 180) continue;
                    }
                    if (w.isActive() && active != null) continue;
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r == null) continue;
                    if (active != null && sameNode(active, r)) continue;
                    roots.add(r);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "getWindows: " + t);
        }
        int[] budget = {1600};
        for (AccessibilityNodeInfo root : roots) {
            if (budget[0] <= 0) break;
            walk(root, out, 0, budget);
        }
        return out;
    }

    private static boolean sameNode(AccessibilityNodeInfo a, AccessibilityNodeInfo b) {
        return a.getWindowId() == b.getWindowId() && a.getPackageName() != null && b.getPackageName() != null
                && a.getPackageName().equals(b.getPackageName()) && a.hashCode() == b.hashCode();
    }

    private void walk(AccessibilityNodeInfo node, List<PhoneDevice.Node> out, int depth, int[] budget) {
        if (node == null || depth > 60 || budget[0] <= 0) return;
        budget[0]--;
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        boolean visible = node.isVisibleToUser() && r.width() > 0 && r.height() > 0;
        String cls = node.getClassName() != null ? node.getClassName().toString() : "";
        String pkg = node.getPackageName() != null ? node.getPackageName().toString() : "";
        CharSequence textCs = node.getText();
        CharSequence descCs = node.getContentDescription();
        CharSequence hintCs = node.getHintText();
        String text = textCs != null ? textCs.toString().trim() : "";
        String desc = descCs != null ? descCs.toString().trim() : "";
        String hint = hintCs != null ? hintCs.toString().trim() : "";
        boolean editable = node.isEditable();
        boolean clickable = node.isClickable();
        boolean longClickable = node.isLongClickable();
        boolean checkable = node.isCheckable();
        boolean checked = node.isChecked();
        boolean focusable = node.isFocusable();
        boolean focused = node.isFocused();
        boolean enabled = node.isEnabled();
        boolean scrollable = node.isScrollable();
        boolean password = node.isPassword();
        boolean selected = node.isSelected();
        String viewId = null;
        try {
            viewId = node.getViewIdResourceName();
        } catch (Throwable ignore) {
        }
        String kind = kindOf(cls, editable, checkable, clickable);
        boolean actionable = clickable || longClickable || editable || checkable || (scrollable && (kind.equals("slider") || kind.equals("tab")));
        String own = !text.isEmpty() ? text : desc;
        int childCount = node.getChildCount();
        if (visible) {
            if (actionable) {
                String label = own;
                List<CharSequence> merged = new ArrayList<CharSequence>();
                if (label.isEmpty()) {
                    collectTexts(node, merged, 0);
                    StringBuilder b = new StringBuilder();
                    for (int i = 0; i < merged.size(); i++) {
                        if (b.length() > 0) b.append(' ');
                        b.append(merged.get(i));
                        if (b.length() > 120) break;
                    }
                    label = b.toString().trim();
                }
                if (!label.isEmpty() || editable || checkable || scrollable) {
                    out.add(newNode(label, hint, kind, r, clickable, longClickable, editable, checkable, checked, focusable, focused,
                            enabled, scrollable, password, selected, viewId, pkg, true, false));
                }
            } else if (!own.isEmpty()) {
                out.add(newNode(own, hint, "text", r, false, false, false, false, false, focusable, focused, enabled, scrollable,
                        password, selected, viewId, pkg, false, false));
            }
        }
        if (childCount > 0 && depth < 60) {
            for (int i = 0; i < childCount && budget[0] > 0; i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) walk(child, out, depth + 1, budget);
            }
        }
    }

    private static void collectTexts(AccessibilityNodeInfo node, List<CharSequence> out, int depth) {
        if (node == null || depth > 12 || out.size() >= 12) return;
        if (depth > 0) {
            CharSequence t = node.getText();
            if (t == null || t.length() == 0) t = node.getContentDescription();
            if (t != null && t.length() > 0) out.add(t.toString().trim());
        }
        int n = node.getChildCount();
        for (int i = 0; i < n && out.size() < 12; i++) {
            AccessibilityNodeInfo c = node.getChild(i);
            if (c == null) continue;
            if (c.isVisibleToUser()) collectTexts(c, out, depth + 1);
        }
    }

    private static String kindOf(String cls, boolean editable, boolean checkable, boolean clickable) {
        if (editable) return "field";
        if (checkable) {
            String c = cls.toLowerCase(java.util.Locale.ROOT);
            if (c.contains("checkbox")) return "checkbox";
            if (c.contains("radio")) return "radio";
            return "switch";
        }
        if (cls.contains("TabLayout") && cls.contains("Tab")) return "tab";
        if (cls.contains("SeekBar") || cls.contains("Slider")) return "slider";
        if (cls.contains("ImageButton") || cls.equals("android.widget.ImageView") || cls.contains("ImageView")) return "icon";
        if (cls.endsWith("Button")) return "button";
        return clickable ? "item" : "text";
    }

    private PhoneDevice.Node newNode(String text, String hint, String kind, Rect r, boolean clickable, boolean longClickable,
                                     boolean editable, boolean checkable, boolean checked, boolean focusable, boolean focused,
                                     boolean enabled, boolean scrollable, boolean password, boolean selected, String viewId,
                                     String pkg, boolean actionable, boolean absorbed) {
        return new PhoneDevice.Node(text, hint != null && !hint.isEmpty() ? hint : null, kind, r.left, r.top, r.right, r.bottom,
                clickable, longClickable, editable, checkable, checked, focusable, focused, enabled, scrollable, password, selected,
                viewId, pkg, actionable, absorbed);
    }

    // MARK: Gestures

    /** One tap, long press or swipe; false when the gesture could not be dispatched or the system refused it. */
    public boolean gesture(float x1, float y1, long duration, final float x2, final float y2) {
        try {
            Path path = new Path();
            path.moveTo(x1, y1);
            if (x1 != x2 || y1 != y2) path.lineTo(x2, y2);
            GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(path, 0, Math.max(1, duration));
            GestureDescription desc = new GestureDescription.Builder().addStroke(stroke).build();
            final CountDownLatch done = new CountDownLatch(1);
            final boolean[] ok = {false};
            boolean dispatched = dispatchGesture(desc, new GestureResultCallback() {
                @Override
                public void onCompleted(GestureDescription g) {
                    ok[0] = true;
                    done.countDown();
                }

                @Override
                public void onCancelled(GestureDescription g) {
                    done.countDown();
                }
            }, main);
            if (!dispatched) return false;
            done.await(Math.max(1_500, duration + 1_500), TimeUnit.MILLISECONDS);
            return ok[0];
        } catch (Throwable t) {
            Log.w(TAG, "gesture: " + t);
            return false;
        }
    }

    // MARK: Keyboard and navigation

    /** Replaces the text of the focused editable field (ACTION_SET_TEXT); false when the focus is not a field. */
    public boolean setText(String text) {
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return false;
            AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focused == null || !focused.isEditable()) {
                // Some keyboards keep the field without input focus: accept an editable node that has focus of any kind.
                if (focused == null || !focused.isEditable()) return false;
            }
            return setTextOn(focused, text);
        } catch (Throwable t) {
            Log.w(TAG, "setText: " + t);
            return false;
        }
    }

    private boolean setTextOn(AccessibilityNodeInfo field, String text) {
        if (field == null || !field.isEditable()) return false;
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        boolean ok = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
        if (ok) lastChangeMs = SystemClock.elapsedRealtime();
        return ok;
    }

    /** The IME action of the focused field (Enter, Search, Go, Done); Android 11+ (ACTION_IME_ENTER). */
    public boolean imeEnter() {
        if (Build.VERSION.SDK_INT < 30) return false;
        try {
            AccessibilityNodeInfo root = getRootInActiveWindow();
            if (root == null) return false;
            AccessibilityNodeInfo focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
            if (focused == null) return false;
            return focused.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId());
        } catch (Throwable t) {
            Log.w(TAG, "imeEnter: " + t);
            return false;
        }
    }

    public boolean global(String action) {
        int id;
        switch (action) {
            case "back": id = GLOBAL_ACTION_BACK; break;
            case "home": id = GLOBAL_ACTION_HOME; break;
            case "recents": id = GLOBAL_ACTION_RECENTS; break;
            case "notifications": id = GLOBAL_ACTION_NOTIFICATIONS; break;
            default: return false;
        }
        try {
            return performGlobalAction(id);
        } catch (Throwable t) {
            Log.w(TAG, "global: " + t);
            return false;
        }
    }

    // MARK: The screen as a picture

    /**
     * The screen as a JPEG, at most {@code maxEdge} px on its long side. Android 11+: {@code takeScreenshot} (no
     * permission dialog); older versions answer null. {@code HardwareBuffer} is closed after the copy.
     */
    public byte[] screenshotJpeg(int maxEdge, int quality) {
        if (Build.VERSION.SDK_INT < 30) return null;
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<byte[]> out = new AtomicReference<byte[]>();
        try {
            takeScreenshot(Display.DEFAULT_DISPLAY, shotExecutor, new TakeScreenshotCallback() {
                @Override
                public void onSuccess(ScreenshotResult result) {
                    try {
                        Bitmap bmp = null;
                        HardwareBuffer buffer = result.getHardwareBuffer();
                        if (buffer != null) {
                            Bitmap hw = Bitmap.wrapHardwareBuffer(buffer, result.getColorSpace());
                            if (hw != null) bmp = hw.copy(Bitmap.Config.ARGB_8888, false);
                            buffer.close();
                        }
                        out.set(encode(bmp, maxEdge, quality));
                    } catch (Throwable t) {
                        Log.w(TAG, "screenshot encode: " + t);
                    } finally {
                        done.countDown();
                    }
                }

                @Override
                public void onFailure(int errorCode) {
                    Log.w(TAG, "takeScreenshot failed: " + errorCode);
                    done.countDown();
                }
            });
            done.await(6, TimeUnit.SECONDS);
        } catch (Throwable t) {
            Log.w(TAG, "screenshot: " + t);
        }
        return out.get();
    }

    private static byte[] encode(Bitmap src, int maxEdge, int quality) {
        if (src == null) return null;
        Bitmap scaled = scale(src, maxEdge);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, Math.max(1, Math.min(100, quality)), bytes);
        if (scaled != src) scaled.recycle();
        src.recycle();
        return bytes.toByteArray();
    }

    private static Bitmap scale(Bitmap src, int maxEdge) {
        int w = src.getWidth(), h = src.getHeight();
        int longEdge = Math.max(w, h);
        if (longEdge <= maxEdge || longEdge <= 0) return src;
        double s = maxEdge / (double) longEdge;
        int nw = Math.max(1, (int) Math.round(w * s)), nh = Math.max(1, (int) Math.round(h * s));
        return Bitmap.createScaledBitmap(src, nw, nh, true);
    }

}
