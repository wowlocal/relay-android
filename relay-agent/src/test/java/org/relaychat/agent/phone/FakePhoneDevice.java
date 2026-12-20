package org.relaychat.agent.phone;

import org.relaychat.agent.session.Clock;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A phone the tests command: apps, screens per package, recorded gestures. */
final class FakePhoneDevice implements PhoneDevice {
    interface TapHandler {
        /** Returns true when the tap changed the screen (the fake then records the change time). */
        boolean onTap(FakePhoneDevice d, float x, float y);
    }

    private final Clock clock;
    boolean ready = true;
    String notReadyCode = "";
    final List<App> apps = new ArrayList<App>();
    final Map<String, List<Node>> screens = new LinkedHashMap<String, List<Node>>();
    String foreground = "";
    final List<String> taps = new ArrayList<String>();
    final List<String> swipes = new ArrayList<String>();
    final List<String> globals = new ArrayList<String>();
    final List<String> texts = new ArrayList<String>();
    int enters;
    byte[] screenshot;
    int shotEdge;
    int width = 1080, height = 2280;
    long lastChange;
    TapHandler tapHandler;
    /** Text typed into the focused field by setText; null: refuse. */
    String focusField;

    FakePhoneDevice(Clock clock) {
        this.clock = clock;
        this.lastChange = clock.elapsedMs() - 10_000;
    }

    void screen(String pkg, Node... nodes) {
        List<Node> list = new ArrayList<Node>();
        for (Node n : nodes) list.add(n);
        screens.put(pkg, list);
    }

    void change() {
        lastChange = clock.elapsedMs();
    }

    @Override
    public boolean ready() {
        return ready;
    }

    @Override
    public String notReadyCode() {
        return notReadyCode;
    }

    @Override
    public List<App> apps() {
        List<App> copy = new ArrayList<App>();
        for (App a : apps) {
            if (screens.containsKey(a.packageName)) copy.add(a);
        }
        return copy;
    }

    @Override
    public boolean openApp(String packageName) {
        if (!screens.containsKey(packageName)) return false;
        foreground = packageName;
        change();
        return true;
    }

    @Override
    public String foregroundApp() {
        return foreground;
    }

    @Override
    public Observation observe() {
        if (!ready) return null;
        String label = "";
        for (App a : apps) if (a.packageName.equals(foreground)) label = a.label;
        List<Node> nodes = screens.get(foreground);
        return new Observation(foreground, label, "", width, height, nodes != null ? nodes : new ArrayList<Node>());
    }

    @Override
    public boolean tap(float x, float y) {
        taps.add(Math.round(x) + "," + Math.round(y));
        if (tapHandler != null && tapHandler.onTap(this, x, y)) change();
        return true;
    }

    @Override
    public boolean longPress(float x, float y, long ms) {
        return tap(x, y);
    }

    @Override
    public boolean swipe(float x1, float y1, float x2, float y2, long ms) {
        swipes.add(Math.round(x1) + "," + Math.round(y1) + "→" + Math.round(x2) + "," + Math.round(y2));
        return true;
    }

    @Override
    public boolean setText(String text) {
        if (focusField == null) return false;
        texts.add(text);
        return true;
    }

    @Override
    public boolean imeEnter() {
        enters++;
        return true;
    }

    @Override
    public boolean global(String action) {
        globals.add(action);
        if (action.equals("back")) {
            // A back from a second screen returns to the first; the tests set foreground themselves for more.
            change();
        }
        return true;
    }

    @Override
    public int width() {
        return width;
    }

    @Override
    public int height() {
        return height;
    }

    @Override
    public byte[] screenshotJpeg(int maxEdge, int quality) {
        if (screenshot == null) return null;
        shotEdge = maxEdge;
        return screenshot;
    }

    @Override
    public long lastChangeMs() {
        return lastChange;
    }

    @Override
    public long nowMs() {
        return clock.elapsedMs();
    }
}
