package org.relaychat.agent.apps;

import com.google.gson.JsonObject;

/**
 * One tile of the Apps tab (iOS {@code RelayAppsGridItem}): the Browser, an app's icon, or one of an app's widgets at a
 * size. Immutable, compared by value.
 */
public final class GridItem {
    public enum Type { BROWSER, APP, WIDGET }

    public static final GridItem BROWSER = new GridItem(Type.BROWSER, null, null, null);

    public final Type type;
    /** The app (APP, WIDGET). */
    public final String app;
    /** The widget's id (WIDGET). */
    public final String widget;
    public final AppManifest.Size size;

    private GridItem(Type type, String app, String widget, AppManifest.Size size) {
        this.type = type;
        this.app = app;
        this.widget = widget;
        this.size = size;
    }

    public static GridItem app(String id) {
        return new GridItem(Type.APP, id, null, null);
    }

    public static GridItem widget(String app, String widget, AppManifest.Size size) {
        return new GridItem(Type.WIDGET, app, widget, size);
    }

    /** Columns of the icon grid it takes. */
    public int columns() {
        return type == Type.WIDGET ? size.columns : 1;
    }

    public int rows() {
        return type == Type.WIDGET ? size.rows : 1;
    }

    /** {@code <app>/<widget>} for a widget (its place does not depend on its size), else null. */
    public String widgetKey() {
        return type == Type.WIDGET ? app + "/" + widget : null;
    }

    /** {@code browser}, {@code app:<id>}, {@code widget:<app>/<widget>:<size>} (the debug state, as iOS). */
    public String debugName() {
        switch (type) {
            case BROWSER:
                return "browser";
            case APP:
                return "app:" + app;
            default:
                return "widget:" + app + "/" + widget + ":" + size.wire;
        }
    }

    JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("type", type.name().toLowerCase(java.util.Locale.ROOT));
        if (app != null) o.addProperty("app", app);
        if (widget != null) o.addProperty("widget", widget);
        if (size != null) o.addProperty("size", size.wire);
        return o;
    }

    static GridItem fromJson(JsonObject o) {
        String type = Util.str(o, "type");
        if ("browser".equals(type)) return BROWSER;
        String app = Util.str(o, "app");
        if ("app".equals(type) && app != null) return app(app);
        String widget = Util.str(o, "widget");
        AppManifest.Size size = AppManifest.Size.of(Util.str(o, "size"));
        if ("widget".equals(type) && app != null && widget != null && size != null) return widget(app, widget, size);
        return null;
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof GridItem)) return false;
        GridItem o = (GridItem) other;
        return type == o.type && eq(app, o.app) && eq(widget, o.widget) && size == o.size;
    }

    @Override
    public int hashCode() {
        return debugName().hashCode();
    }

    @Override
    public String toString() {
        return debugName();
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }
}
