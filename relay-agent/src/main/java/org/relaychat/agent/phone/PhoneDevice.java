package org.relaychat.agent.phone;

import java.util.List;

/**
 * The phone as the phone verbs act on it (docs/relay/AGENT-PHONE.md): the apps the person can open, the screen as the
 * accessibility service sees it, and the gestures, text and navigation a bot's command sends to whatever app is in
 * front. No Android types here: Relay's adapter ({@code RelayPhoneHost} over {@code RelayAccessibilityService})
 * implements this; the JVM tests use a fake.
 *
 * <p>Every method blocks the calling thread (the session's phone lane, never the main thread) until the device
 * answered, and may be called from any thread.
 */
public interface PhoneDevice {
    /** One app the person can open from the launcher. */
    final class App {
        public final String packageName;
        public final String label;

        public App(String packageName, String label) {
            this.packageName = packageName != null ? packageName : "";
            this.label = label != null ? label : "";
        }
    }

    /**
     * One node of the screen's accessibility tree, flattened by the host in reading order. A node that can be acted on
     * (clickable, long-clickable, checkable, editable) carries its own label, else the text of its descendants
     * ({@link #text}); a node that is only text carries that text.
     */
    final class Node {
        /** The visible label: the node's text, else its content description; for an actionable container, its texts joined. */
        public final String text;
        /** The hint (placeholder) of an editable field; null when none. */
        public final String hint;
        /** button, field, switch, checkbox, radio, tab, slider, icon, item or text. */
        public final String kind;
        public final int left, top, right, bottom;
        public final boolean clickable, longClickable, editable, checkable, checked, focusable, focused, enabled, scrollable, password, selected;
        /** The view's resource id ("com.example:id/ok"); null when none. Never shown to the model. */
        public final String viewId;
        /** The package of the window the node belongs to. */
        public final String packageName;
        /** True for a node that can be acted on (what a [index] may name). */
        public final boolean actionable;
        /** True for a text node whose text was merged into an actionable ancestor's label. */
        public final boolean absorbed;

        public Node(String text, String hint, String kind, int left, int top, int right, int bottom,
                    boolean clickable, boolean longClickable, boolean editable, boolean checkable, boolean checked,
                    boolean focusable, boolean focused, boolean enabled, boolean scrollable, boolean password, boolean selected,
                    String viewId, String packageName, boolean actionable, boolean absorbed) {
            this.text = text != null ? text : "";
            this.hint = hint;
            this.kind = kind != null ? kind : "text";
            this.left = left;
            this.top = top;
            this.right = right;
            this.bottom = bottom;
            this.clickable = clickable;
            this.longClickable = longClickable;
            this.editable = editable;
            this.checkable = checkable;
            this.checked = checked;
            this.focusable = focusable;
            this.focused = focused;
            this.enabled = enabled;
            this.scrollable = scrollable;
            this.password = password;
            this.selected = selected;
            this.viewId = viewId;
            this.packageName = packageName != null ? packageName : "";
            this.actionable = actionable;
            this.absorbed = absorbed;
        }

        public int width() {
            return Math.max(0, right - left);
        }

        public int height() {
            return Math.max(0, bottom - top);
        }

        public int centerX() {
            return (left + right) / 2;
        }

        public int centerY() {
            return (top + bottom) / 2;
        }
    }

    /** One look at the screen: the app in front and the nodes of its visible windows, in reading order. */
    final class Observation {
        public final String packageName;
        public final String appLabel;
        /** The window's title (the activity label or the window title); "" when the platform gives none. */
        public final String windowTitle;
        public final int width, height;
        public final List<Node> nodes;

        public Observation(String packageName, String appLabel, String windowTitle, int width, int height, List<Node> nodes) {
            this.packageName = packageName != null ? packageName : "";
            this.appLabel = appLabel != null ? appLabel : "";
            this.windowTitle = windowTitle != null ? windowTitle : "";
            this.width = width;
            this.height = height;
            this.nodes = nodes;
        }
    }

    /** The accessibility service is connected and may act (and, on Android 11+, take screenshots). */
    boolean ready();

    /** Why not ready: {@code accessibility_off} (the service is off), {@code no_screen} (no display), or "". */
    String notReadyCode();

    /** The apps the person can open from the launcher, sorted by label; empty when not ready. */
    List<App> apps();

    /** Launches the app's launcher activity; false when nothing could be started. */
    boolean openApp(String packageName);

    /** The package of the app in front ("" when unknown). */
    String foregroundApp();

    /** One look at the screen as it is now; null when not ready. */
    Observation observe();

    /** A tap at a point of the screen in device pixels. */
    boolean tap(float x, float y);

    /** A press that lasts {@code ms} at a point of the screen. */
    boolean longPress(float x, float y, long ms);

    /** A swipe from one point to another, over {@code ms}. */
    boolean swipe(float x1, float y1, float x2, float y2, long ms);

    /** Replaces the text of the focused editable field (false when none, or the platform refused). */
    boolean setText(String text);

    /** The IME action (Enter / Search / Go) of the focused field; false when none. */
    boolean imeEnter();

    /** back, home, recents or notifications. */
    boolean global(String action);

    int width();

    int height();

    /**
     * The visible screen as a JPEG at most {@code maxEdge} px on its long side; null when it cannot be taken (no
     * screenshot support: Android 11+ shows it, older versions or a missing MediaProjection-consent-free path do not).
     */
    byte[] screenshotJpeg(int maxEdge, int quality);

    /** The clock the settle rule reads (same base as the session's clock): when the screen last changed. */
    long lastChangeMs();

    /** The same clock's now. */
    long nowMs();
}
