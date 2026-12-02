package org.relaychat.agent.apps;

/**
 * One widget page of the Apps tab (iOS {@code RelayWidgetHost.Key}): the app, its widget and the size it is shown at. The
 * widget host pools pages by it; {@code <app>/<widget>:<s|m|l>} in debug states and logs, as iOS.
 */
public final class WidgetKey {
    public final String app;
    public final String widget;
    public final AppManifest.Size size;

    public WidgetKey(String app, String widget, AppManifest.Size size) {
        this.app = app;
        this.widget = widget;
        this.size = size;
    }

    public static WidgetKey of(GridItem item) {
        return item.type == GridItem.Type.WIDGET ? new WidgetKey(item.app, item.widget, item.size) : null;
    }

    /** {@code <app>/<widget>}: the widget's place, whatever its size. */
    public String widgetKey() {
        return app + "/" + widget;
    }

    /** {@code app/widget:s}, or null when it is not one. */
    public static WidgetKey parse(String text) {
        if (text == null) return null;
        int slash = text.indexOf('/');
        int colon = text.lastIndexOf(':');
        if (slash <= 0 || colon <= slash + 1) return null;
        AppManifest.Size size = AppManifest.Size.of(text.substring(colon + 1));
        return size == null ? null : new WidgetKey(text.substring(0, slash), text.substring(slash + 1, colon), size);
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof WidgetKey)) return false;
        WidgetKey o = (WidgetKey) other;
        return app.equals(o.app) && widget.equals(o.widget) && size == o.size;
    }

    @Override
    public int hashCode() {
        return (app.hashCode() * 31 + widget.hashCode()) * 31 + size.hashCode();
    }

    @Override
    public String toString() {
        return app + "/" + widget + ":" + size.wire;
    }
}
