package org.relaychat.agent.hub;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;

/**
 * What a tap on a Hub tile opens (docs relay-nav-activity-hub.md §5.2; {@code hubLink} in {@code server/hub.go}):
 * exactly one of {@code {chat: true}} (the bot's DM, the default), {@code {post: <id>}}, {@code {app: <id>, path?}}
 * (close the Hub, then open the app full screen), {@code {url, open?}} (by {@code open}, {@link
 * org.relaychat.agent.links.LinkOpen}: the in-app browser by default, {@code external} the system browser, {@code app}
 * another app's link; a marker in the url's fragment when there is no {@code open}). Immutable.
 */
public final class HubLink {
    public static final String CHAT = "chat";
    public static final String POST = "post";
    public static final String APP = "app";
    public static final String URL = "url";

    /** {@link #CHAT}, {@link #POST}, {@link #APP} or {@link #URL}. */
    public final String kind;
    /** The post id ({@link #POST}); null otherwise. */
    public final String post;
    /** The app id ({@link #APP}); null otherwise. */
    public final String app;
    /** The app's path ({@link #APP}, optional); null otherwise. */
    public final String path;
    /** The address ({@link #URL}); null otherwise. */
    public final String url;
    /**
     * How the address opens ({@link #URL}): the server's {@code open} as it came ({@code in_app}, {@code external},
     * {@code app}, or a value this client does not know), kept so the cached card round-trips; null when absent.
     * {@link #target} reads it.
     */
    public final String open;

    public static final HubLink DEFAULT = new HubLink(CHAT, null, null, null, null, null);

    private HubLink(String kind, String post, String app, String path, String url, String open) {
        this.kind = kind;
        this.post = post;
        this.app = app;
        this.path = path;
        this.url = url;
        this.open = open;
    }

    public static HubLink post(String id) {
        return new HubLink(POST, id, null, null, null, null);
    }

    public static HubLink app(String id, String path) {
        return new HubLink(APP, null, id, nonEmpty(path), null, null);
    }

    public static HubLink url(String url) {
        return url(url, null);
    }

    /** {@code open}: {@code in_app}, {@code external}, {@code app} (others are kept and open in-app); null: none. */
    public static HubLink url(String url, String open) {
        return new HubLink(URL, null, null, null, url, nonEmpty(open));
    }

    /** What a {@link #URL} link opens and how: {@code open} wins over a marker in the url; neither is in-app. */
    public org.relaychat.agent.links.LinkOpen.Target target() {
        return org.relaychat.agent.links.LinkOpen.resolve(url, open);
    }

    /**
     * The link as the server writes it; absent, null, empty or unreadable is the chat. When several kinds are set (the
     * server refuses that) the first of post, app, url wins.
     */
    public static HubLink fromJson(JsonElement e) {
        if (e == null || !e.isJsonObject()) {
            return DEFAULT;
        }
        JsonObject o = e.getAsJsonObject();
        String post = nonEmpty(Util.str(o, "post"));
        if (post != null) {
            return post(post);
        }
        String app = nonEmpty(Util.str(o, "app"));
        if (app != null) {
            return app(app, Util.str(o, "path"));
        }
        String url = nonEmpty(Util.str(o, "url"));
        if (url != null) {
            return url(url, Util.str(o, "open"));
        }
        return DEFAULT;
    }

    public JsonObject toJson() {
        JsonObject o = new JsonObject();
        if (POST.equals(kind)) {
            o.addProperty("post", post);
        } else if (APP.equals(kind)) {
            o.addProperty("app", app);
            if (path != null) o.addProperty("path", path);
        } else if (URL.equals(kind)) {
            o.addProperty("url", url);
            if (open != null) o.addProperty("open", open);
        } else {
            o.addProperty("chat", true);
        }
        return o;
    }

    public boolean isChat() {
        return CHAT.equals(kind);
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof HubLink && Util.toJson(toJson()).equals(Util.toJson(((HubLink) other).toJson()));
    }

    @Override
    public int hashCode() {
        return Util.toJson(toJson()).hashCode();
    }

    @Override
    public String toString() {
        return Util.toJson(toJson());
    }

    private static String nonEmpty(String s) {
        return s != null && !s.isEmpty() ? s : null;
    }
}
