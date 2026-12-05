package org.relaychat.agent.hub;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.PluginTransport;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * One account's Hub (docs relay-nav-activity-hub.md §5; iOS {@code RelayHubStore}) over the plugin
 * ({@code server/hub.go}): the person's widgets ({@code GET v1/hub}), the muted bots and the monotonic {@code rev}, kept
 * in step by the {@code custom_org.relaychat.browser_hub_changed} event, and the person's Remove and Mute.
 *
 * <p>Persisted at {@code relay-hub/<account>/hub.json} ({@code {enabled, rev, seenRev, muted_bots, widgets}}) and read in
 * the constructor, so the UI has the last state at launch. The layout ({@link HubLayout}) is
 * {@code relay-hub/<account>/layout.json}.
 *
 * <p>Feature gating: the Hub exists only when {@code GET v2/config}'s {@code features} has {@code hub} (asked once per
 * store, again after a failure or a 404) and {@code GET v1/hub} answers; an older server (no {@code hub}, or 404) is
 * disabled: no widgets, no hint, no pull.
 *
 * <p>Blocking ops ({@link #refresh}, {@link #remove}, {@link #mute}) run on a background lane; {@link #handleEvent} is
 * cheap and tells the caller when to refresh. The readers are synchronized and cheap. The listener is called on the
 * calling lane after a change, never under the lock.
 *
 * <p>Muted bots' writes neither bump the person's rev nor send events (server), so the store refreshes after the person
 * unmutes ({@link #mute}) and {@link #handleEvent} asks for a refresh on an unmute event.
 */
public final class HubStore {
    public interface Listener {
        /** The list, a widget's data, the muted bots, the rev or the enabled state changed. */
        void hubChanged();
    }

    public static final int REQUEST_TIMEOUT_MS = 20_000;
    public static final int LOG_LINES = 60;
    public static final String FEATURE = "hub";

    private final PluginTransport transport;
    private final FileStore files;
    private final String path;
    private final Clock clock;
    private final Listener listener;
    private final HubLayout layout;

    private final Map<String, HubWidget> widgets = new LinkedHashMap<String, HubWidget>();
    private final List<String> mutedBots = new ArrayList<String>();
    /** The bots' Hub scenes (relevance SPEC §4: {@code scenes: {<bot>: compiled}} on the person's list); bot → compiled. */
    private final Map<String, JsonElement> scenes = new LinkedHashMap<String, JsonElement>();
    private long rev;
    private long seenRev;
    private boolean enabled;
    private Boolean enabledOverride;
    private WidgetRelevance relevance = WidgetRelevance.DEFAULT;

    /** {@code v2/config} answered in this store's lifetime (then {@link #hubFeature} is what it said). */
    private boolean configChecked;
    private boolean hubFeature;

    private String lastReason = "";
    private String lastStatus = "";
    private String lastError = "";
    private long lastRefreshAt;
    private final List<String> log = new ArrayList<String>();

    public HubStore(PluginTransport transport, FileStore files, String account, Clock clock, Listener listener) {
        this.transport = transport;
        this.files = files;
        this.path = "relay-hub/" + account + "/hub.json";
        this.clock = clock;
        this.listener = listener;
        this.layout = new HubLayout(files, "relay-hub/" + account + "/layout.json", clock);
        load(Util.parseObject(files.read(path)));
    }

    private void load(JsonObject o) {
        if (o == null) {
            return;
        }
        enabled = Util.bool(o, "enabled", false);
        rev = Math.max(0, Util.num(o, "rev", 0));
        seenRev = Math.max(0, Util.num(o, "seenRev", 0));
        for (HubWidget w : HubWidget.listFromJson(o.get("widgets"))) widgets.put(w.id, w);
        readStrings(o.get("muted_bots"), mutedBots);
        readScenes(o.get("scenes"));
    }

    private void readScenes(JsonElement e) {
        scenes.clear();
        if (e == null || !e.isJsonObject()) return;
        for (Map.Entry<String, JsonElement> en : e.getAsJsonObject().entrySet()) {
            if (en.getValue() != null && !en.getValue().isJsonNull()) scenes.put(en.getKey(), en.getValue());
        }
    }

    private JsonObject scenesJsonLocked() {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, JsonElement> en : scenes.entrySet()) o.add(en.getKey(), en.getValue());
        return o;
    }

    /** The bots' Hub scenes as the server sent them (bot → compiled scenes); empty when none. */
    public synchronized Map<String, JsonElement> scenes() {
        return new LinkedHashMap<String, JsonElement>(scenes);
    }

    private void saveLocked() {
        JsonObject o = new JsonObject();
        o.addProperty("enabled", enabled);
        o.addProperty("rev", rev);
        o.addProperty("seenRev", seenRev);
        JsonArray m = new JsonArray();
        for (String b : mutedBots) m.add(b);
        o.add("muted_bots", m);
        o.add("scenes", scenesJsonLocked());
        JsonArray list = new JsonArray();
        for (HubWidget w : widgets.values()) list.add(w.toJson());
        o.add("widgets", list);
        files.write(path, Util.toBytes(o));
    }

    private void changed() {
        if (listener != null) {
            listener.hubChanged();
        }
    }

    // MARK: the blocking ops (a background lane)

    /**
     * Learns the {@code hub} feature (once per store; again after a failure or 404), then reads {@code GET v1/hub}.
     * A 404 or a server without the feature disables the Hub (its widgets go); no answer keeps the last state. True
     * when the list was read.
     */
    public boolean refresh(String reason) {
        boolean checked;
        synchronized (this) {
            lastReason = reason != null ? reason : "";
            lastRefreshAt = clock.wallMs();
            checked = configChecked;
        }
        if (!checked) {
            PluginTransport.Response config = transport.request("GET", "v2/config", null, REQUEST_TIMEOUT_MS);
            if (config == null) {
                finish(reason, "offline", "v2/config: no answer");
                return false;
            }
            if (config.status == 404) {
                // A plugin without v2/config: no Hub. Asked again next time.
                disable(reason, "config 404");
                return false;
            }
            if (config.status / 100 != 2) {
                finish(reason, "error", "v2/config: " + config.status);
                return false;
            }
            List<String> features = new ArrayList<String>();
            readStrings(config.json().get("features"), features);
            synchronized (this) {
                configChecked = true;
                hubFeature = features.contains(FEATURE);
            }
        }
        boolean hub;
        synchronized (this) {
            hub = hubFeature;
        }
        if (!hub) {
            disable(reason, "no hub feature");
            return false;
        }
        PluginTransport.Response r = transport.request("GET", "v1/hub", null, REQUEST_TIMEOUT_MS);
        if (r == null) {
            finish(reason, "offline", "v1/hub: no answer");
            return false;
        }
        if (r.status == 404) {
            synchronized (this) {
                configChecked = false;
            }
            disable(reason, "hub 404");
            return false;
        }
        if (r.status / 100 != 2) {
            finish(reason, "error", "v1/hub: " + r.status);
            return false;
        }
        JsonObject body = r.json();
        JsonElement list = body.get("widgets");
        if (list == null || !list.isJsonArray()) {
            finish(reason, "error", "v1/hub: not a list");
            return false;
        }
        applyList(HubWidget.listFromJson(list), body);
        finish(reason, "ok", "");
        return true;
    }

    private void applyList(List<HubWidget> next, JsonObject body) {
        String before;
        synchronized (this) {
            before = stateKeyLocked();
            Map<String, HubWidget> fresh = new LinkedHashMap<String, HubWidget>();
            for (HubWidget w : next) fresh.put(w.id, w);
            for (String id : new ArrayList<String>(widgets.keySet())) {
                if (!fresh.containsKey(id)) layout.forget(id);
            }
            widgets.clear();
            widgets.putAll(fresh);
            mutedBots.clear();
            readStrings(body.get("muted_bots"), mutedBots);
            readScenes(body.get("scenes"));
            rev = Math.max(0, Util.num(body, "rev", rev));
            if (seenRev > rev) {
                seenRev = rev; // a reset server
            }
            enabled = true;
            if (before.equals(stateKeyLocked())) {
                return;
            }
            saveLocked();
        }
        changed();
    }

    private void disable(String reason, String why) {
        boolean was;
        synchronized (this) {
            was = enabled || !widgets.isEmpty();
            enabled = false;
            widgets.clear();
            mutedBots.clear();
            scenes.clear();
            if (was) saveLocked();
        }
        finish(reason, "disabled", why);
        if (was) changed();
    }

    private void finish(String reason, String status, String error) {
        synchronized (this) {
            lastStatus = status;
            lastError = error != null ? error : "";
        }
        note("refresh " + reason + ": " + status + (error != null && !error.isEmpty() ? " (" + error + ")" : ""));
    }

    /**
     * The person removes a widget on every device ({@code DELETE v1/hub/widgets/{bot}/{slug}}): 200 or 404
     * ({@code hub_widget_not_found}) drop it here and from the layout. True on 200/404.
     */
    public boolean remove(String id) {
        String bot;
        String slug;
        long revBefore;
        synchronized (this) {
            HubWidget w = widgets.get(id);
            revBefore = rev;
            if (w != null) {
                bot = w.bot;
                slug = w.slug;
            } else {
                int dot = id != null ? id.indexOf('.') : -1;
                if (dot <= 0 || dot == id.length() - 1) {
                    return false;
                }
                bot = id.substring(0, dot);
                slug = id.substring(dot + 1);
            }
        }
        PluginTransport.Response r = transport.request("DELETE", "v1/hub/widgets/" + bot + "/" + slug, null, REQUEST_TIMEOUT_MS);
        if (r == null || (r.status != 200 && r.status != 404)) {
            note("remove " + id + ": " + (r == null ? "no answer" : r.status));
            return false;
        }
        note("remove " + id + ": " + r.status);
        synchronized (this) {
            widgets.remove(id);
            layout.forget(id);
            if (r.status == 200) {
                takeOwnRevLocked(revBefore, Util.num(r.json(), "rev", 0));
            }
            saveLocked();
        }
        changed();
        return true;
    }

    /**
     * The person mutes or unmutes a bot's widgets on every device ({@code PUT v1/hub/mute {bot, muted}}): applies the
     * answer's {@code muted_bots} and the widgets' flags. After an unmute the list is read again (the muted bot's
     * changes sent no events). True on 200.
     */
    public boolean mute(String bot, boolean muted) {
        if (bot == null || bot.isEmpty()) {
            return false;
        }
        long revBefore;
        synchronized (this) {
            revBefore = rev;
        }
        JsonObject body = new JsonObject();
        body.addProperty("bot", bot);
        body.addProperty("muted", muted);
        PluginTransport.Response r = transport.request("PUT", "v1/hub/mute", Util.toBytes(body), REQUEST_TIMEOUT_MS);
        note("mute " + bot + " " + muted + ": " + (r == null ? "no answer" : r.status));
        if (r == null || r.status != 200) {
            return false;
        }
        JsonObject answer = r.json();
        synchronized (this) {
            JsonElement list = answer.get("muted_bots");
            if (list != null && list.isJsonArray()) {
                mutedBots.clear();
                readStrings(list, mutedBots);
            } else {
                setMutedLocked(bot, muted);
            }
            flagLocked();
            takeOwnRevLocked(revBefore, Util.num(answer, "rev", 0));
            saveLocked();
        }
        changed();
        if (!muted) {
            refresh("unmute");
        }
        return true;
    }

    /**
     * The rev of the person's own change: taken when larger; the hint dot does not light for it when the person had
     * seen everything before.
     */
    private void takeOwnRevLocked(long revBefore, long answered) {
        if (answered > rev) {
            rev = answered;
        }
        if (seenRev >= revBefore && answered > seenRev) {
            seenRev = Math.min(answered, rev);
        }
    }

    // MARK: the event

    /**
     * Applies {@code custom_org.relaychat.browser_hub_changed}'s data. True when the caller should {@link #refresh}:
     * a post, an update with {@code meta}, an update of an unknown widget or without inline data, an unmute, an unknown
     * kind, or any event while the Hub is disabled. Inline {@code data}/{@code fields} are applied to a known widget
     * (an older or equal {@code data_rev} is ignored); a remove drops the widget and forgets it in the layout; a mute
     * flips the bot's widgets. A larger {@code rev} is taken. The listener hears any change.
     */
    public boolean handleEvent(JsonObject data) {
        if (data == null) {
            return false;
        }
        String kind = Util.str(data, "kind");
        String bot = Util.str(data, "bot");
        String slug = Util.str(data, "slug");
        String id = Util.str(data, "id");
        if (id == null && bot != null && slug != null) {
            id = bot + "." + slug;
        }
        long eventRev = Util.num(data, "rev", 0);
        boolean refresh = false;
        boolean changed = false;
        synchronized (this) {
            if (!enabled) {
                // A server with the Hub sent it: learn the feature again.
                configChecked = false;
                refresh = true;
            }
            if (eventRev > rev) {
                rev = eventRev;
                changed = true;
            }
            if ("post".equals(kind)) {
                refresh = true;
            } else if ("update".equals(kind)) {
                HubWidget w = id != null ? widgets.get(id) : null;
                if (w == null) {
                    refresh = true;
                } else {
                    if (data.has("data")) {
                        int dataRev = (int) Util.num(data, "data_rev", 0);
                        if (dataRev > w.dataRev) {
                            JsonElement f = data.get("fields");
                            JsonObject fields = f != null && f.isJsonObject() ? f.getAsJsonObject() : null;
                            int htmlRev = (int) Math.max(w.htmlRev, Util.num(data, "html_rev", w.htmlRev));
                            JsonElement d = data.get("data");
                            widgets.put(id, w.withData(d != null ? d : JsonNull.INSTANCE, fields, dataRev, htmlRev,
                                    Math.max(w.updatedAt, clock.wallMs())));
                            changed = true;
                        }
                    } else {
                        refresh = true;
                    }
                    if (Util.bool(data, "meta", false)) {
                        refresh = true;
                    }
                }
            } else if ("remove".equals(kind)) {
                if (id != null && widgets.remove(id) != null) {
                    changed = true;
                }
                if (id != null) {
                    layout.forget(id);
                }
            } else if ("mute".equals(kind)) {
                boolean muted = Util.bool(data, "muted", true);
                if (bot != null) {
                    changed |= setMutedLocked(bot, muted);
                    changed |= flagLocked();
                }
                if (!muted) {
                    refresh = true;
                }
            } else {
                refresh = true;
            }
            if (changed) {
                saveLocked();
            }
        }
        note("event " + kind + " " + (id != null ? id : bot) + " rev " + eventRev + (refresh ? " → refresh" : ""));
        if (changed) {
            changed();
        }
        return refresh;
    }

    private boolean setMutedLocked(String bot, boolean muted) {
        if (muted == mutedBots.contains(bot)) {
            return false;
        }
        if (muted) {
            mutedBots.add(bot);
            Collections.sort(mutedBots);
        } else {
            mutedBots.remove(bot);
        }
        return true;
    }

    /** Every widget's {@code muted} from the muted bots; true when one changed. */
    private boolean flagLocked() {
        boolean any = false;
        for (Map.Entry<String, HubWidget> e : widgets.entrySet()) {
            HubWidget w = e.getValue();
            boolean m = mutedBots.contains(w.bot);
            if (w.muted != m) {
                e.setValue(w.withMuted(m));
                any = true;
            }
        }
        return any;
    }

    // MARK: the readers

    /** The Hub exists on this server (the debug override first). */
    public synchronized boolean enabled() {
        return enabledOverride != null ? enabledOverride : enabled;
    }

    /** Debug only: forces {@link #enabled} (null: the server's answer). */
    public void setEnabledOverride(Boolean override) {
        synchronized (this) {
            enabledOverride = override;
        }
        changed();
    }

    /** Every widget as the server lists it (newest created first), muted bots' included. */
    public synchronized List<HubWidget> widgets() {
        return new ArrayList<HubWidget>(widgets.values());
    }

    public synchronized HubWidget widget(String id) {
        return widgets.get(id);
    }

    public synchronized List<String> mutedBots() {
        return new ArrayList<String>(mutedBots);
    }

    public synchronized long rev() {
        return rev;
    }

    public synchronized long seenRev() {
        return seenRev;
    }

    /** The person opened the Hub: the hint's dot ({@code rev() > seenRev()}) goes. Persisted. */
    public void markSeen() {
        synchronized (this) {
            if (seenRev == rev) {
                return;
            }
            seenRev = rev;
            saveLocked();
        }
        changed();
    }

    public HubLayout layout() {
        return layout;
    }

    public void setRelevance(WidgetRelevance r) {
        synchronized (this) {
            relevance = r != null ? r : WidgetRelevance.DEFAULT;
        }
        changed();
    }

    public synchronized WidgetRelevance relevance() {
        return relevance;
    }

    /** The panel's tiles in order ({@link HubLayout#arrange}); empty when the Hub is disabled. */
    public synchronized List<HubLayout.Tile> tiles(long nowMs) {
        if (!enabled()) {
            return new ArrayList<HubLayout.Tile>();
        }
        return layout.arrange(new ArrayList<HubWidget>(widgets.values()), nowMs, relevance);
    }

    /** The Hub is enabled and shows at least one widget (the pull, the hint and the launcher's Hub row exist). */
    public synchronized boolean hasVisible(long nowMs) {
        if (!enabled()) {
            return false;
        }
        for (HubWidget w : widgets.values()) {
            if (HubLayout.shown(w, nowMs, relevance)) return true;
        }
        return false;
    }

    /** The bots of the shown widgets, most recently updated first, distinct, at most {@code max} (the hint's avatars). */
    public synchronized List<String> hintBots(long nowMs, int max) {
        List<String> out = new ArrayList<String>();
        if (!enabled() || max <= 0) {
            return out;
        }
        List<HubWidget> shown = new ArrayList<HubWidget>();
        for (HubWidget w : widgets.values()) {
            if (HubLayout.shown(w, nowMs, relevance)) shown.add(w);
        }
        Collections.sort(shown, new Comparator<HubWidget>() {
            @Override
            public int compare(HubWidget a, HubWidget b) {
                if (a.updatedAt != b.updatedAt) return a.updatedAt > b.updatedAt ? -1 : 1;
                return a.id.compareTo(b.id);
            }
        });
        for (HubWidget w : shown) {
            if (out.size() >= max) break;
            if (!out.contains(w.bot)) out.add(w.bot);
        }
        return out;
    }

    public synchronized List<String> log() {
        return new ArrayList<String>(log);
    }

    /** The debug remote's {@code nav do=hub-state}. */
    public synchronized JsonObject debugState() {
        long now = clock.wallMs();
        JsonObject o = new JsonObject();
        o.addProperty("enabled", enabled());
        o.addProperty("serverEnabled", enabled);
        if (enabledOverride != null) o.addProperty("enabledOverride", enabledOverride);
        o.addProperty("configChecked", configChecked);
        o.addProperty("hubFeature", hubFeature);
        o.addProperty("rev", rev);
        o.addProperty("seenRev", seenRev);
        o.addProperty("hint", rev > seenRev);
        JsonArray list = new JsonArray();
        for (HubWidget w : widgets.values()) {
            JsonObject a = new JsonObject();
            a.addProperty("id", w.id);
            a.addProperty("bot", w.bot);
            a.addProperty("title", w.title);
            a.addProperty("size", w.size);
            String override = layout.sizeOverride(w.id);
            a.addProperty("sizeOverride", override != null ? override : "");
            a.addProperty("template", w.template != null ? w.template : "");
            a.addProperty("kind", HubTemplate.of(w).kind.name().toLowerCase(Locale.ROOT));
            a.addProperty("dataRev", w.dataRev);
            a.addProperty("htmlRev", w.htmlRev);
            a.addProperty("muted", w.muted);
            a.addProperty("expired", w.expired(now));
            a.addProperty("stale", w.stale(now));
            WidgetRelevance.Verdict v = HubLayout.verdict(w, now, relevance);
            a.addProperty("visible", v.visible);
            if (v.score != null) a.addProperty("score", v.score);
            if (v.reason != null) a.addProperty("reason", v.reason);
            list.add(a);
        }
        o.add("widgets", list);
        JsonArray muted = new JsonArray();
        for (String b : mutedBots) muted.add(b);
        o.add("mutedBots", muted);
        JsonObject l = layout.toJson();
        o.add("order", l.get("order"));
        o.add("sizes", l.get("sizes"));
        o.addProperty("lastMoveAt", layout.lastMoveAt());
        JsonObject refresh = new JsonObject();
        refresh.addProperty("reason", lastReason);
        refresh.addProperty("status", lastStatus);
        refresh.addProperty("error", lastError);
        refresh.addProperty("at", lastRefreshAt);
        o.add("lastRefresh", refresh);
        JsonArray lines = new JsonArray();
        for (String line : log) lines.add(line);
        o.add("log", lines);
        return o;
    }

    // MARK: helpers

    /** What a refresh compares: the list, the muted bots, the rev, enabled. */
    private String stateKeyLocked() {
        JsonObject o = new JsonObject();
        o.addProperty("enabled", enabled);
        o.addProperty("rev", rev);
        o.addProperty("seenRev", seenRev);
        JsonArray m = new JsonArray();
        for (String b : mutedBots) m.add(b);
        o.add("muted", m);
        o.add("scenes", scenesJsonLocked());
        JsonArray list = new JsonArray();
        for (HubWidget w : widgets.values()) list.add(w.toJson());
        o.add("widgets", list);
        return Util.toJson(o);
    }

    private static void readStrings(JsonElement e, List<String> into) {
        if (e == null || !e.isJsonArray()) {
            return;
        }
        for (JsonElement item : e.getAsJsonArray()) {
            if (item.isJsonPrimitive() && item.getAsJsonPrimitive().isString() && !into.contains(item.getAsString())) {
                into.add(item.getAsString());
            }
        }
    }

    private void note(String text) {
        String stamp = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(new Date(clock.wallMs()));
        synchronized (this) {
            log.add(stamp + " " + text);
            while (log.size() > LOG_LINES) log.remove(0);
        }
    }
}
