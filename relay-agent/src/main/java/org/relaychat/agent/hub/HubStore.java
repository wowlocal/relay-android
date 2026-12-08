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
 *
 * <p>Live cards (docs relay-hub-live.md §1): a per-account local state ({@code relay-hub/<account>/live.json}, {@link
 * HubLive.Local} keyed by widget id + {@code createdAt}). The widgets the readers hand out have this device's value
 * applied when it is newer than the server's {@code checked_at} ({@link #applied}); the stored list stays the server's.
 * A good value goes to the server with {@code PUT v1/hub/widgets/{bot}/{slug}/live} ({@link #pushLive}) when the
 * {@code hub_live} feature is there; device writes come back as {@code hub_changed} without {@code rev}, merged without a
 * pull and without moving the person's rev.
 */
public final class HubStore {
    public interface Listener {
        /** The list, a widget's data, the muted bots, the rev or the enabled state changed. */
        void hubChanged();
    }

    public static final int REQUEST_TIMEOUT_MS = 20_000;
    public static final int LOG_LINES = 60;
    public static final String FEATURE = "hub";
    public static final String LIVE_FEATURE = "hub_live";

    private final PluginTransport transport;
    private final FileStore files;
    private final String path;
    private final Clock clock;
    private final Listener listener;
    private final HubLayout layout;
    private final String livePath;
    /** Live cards' local state by {@link HubLive#key}. */
    private final Map<String, HubLive.Local> live = new LinkedHashMap<String, HubLive.Local>();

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
    /** The server takes device live writes ({@code hub_live}); without it live values stay on this device. */
    private boolean liveFeature;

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
        this.livePath = "relay-hub/" + account + "/live.json";
        load(Util.parseObject(files.read(path)));
        loadLive(Util.parseObject(files.read(livePath)));
    }

    private void loadLive(JsonObject o) {
        if (o == null) return;
        JsonElement cards = o.get("cards");
        if (cards == null || !cards.isJsonObject()) return;
        for (Map.Entry<String, JsonElement> e : cards.getAsJsonObject().entrySet()) {
            if (e.getValue().isJsonObject()) live.put(e.getKey(), HubLive.Local.fromJson(e.getValue().getAsJsonObject()));
        }
        liveFeature = Util.bool(o, "feature", false);
    }

    private void saveLiveLocked() {
        JsonObject o = new JsonObject();
        o.addProperty("feature", liveFeature);
        JsonObject cards = new JsonObject();
        for (Map.Entry<String, HubLive.Local> e : live.entrySet()) cards.add(e.getKey(), e.getValue().toJson());
        o.add("cards", cards);
        files.write(livePath, Util.toBytes(o));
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
                if (liveFeature != features.contains(LIVE_FEATURE)) {
                    liveFeature = features.contains(LIVE_FEATURE);
                    saveLiveLocked();
                }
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
        // Live values the server has not taken yet (429, no network) are sent again on every pull.
        pushPending();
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
            boolean liveChanged = reconcileLiveLocked();
            if (before.equals(stateKeyLocked())) {
                if (!liveChanged) return;
            } else {
                saveLocked();
            }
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
            } else if ("update".equals(kind) && !data.has("rev") && data.has("checked_at") && !Util.bool(data, "meta", false)
                    && id != null && widgets.get(id) != null) {
                // A device's live write (relay-hub-live.md §1: no rev, a checked_at): the person's rev did not move, so no
                // "updated" dot and no pull; it carries the new value or checked_at only.
                HubWidget w = widgets.get(id);
                HubWidget next = w;
                if (data.has("data")) {
                    int dataRev = (int) Util.num(data, "data_rev", 0);
                    if (dataRev > w.dataRev) {
                        JsonElement f = data.get("fields");
                        JsonObject fields = f != null && f.isJsonObject() ? f.getAsJsonObject() : null;
                        JsonElement d = data.get("data");
                        next = w.withData(d != null ? d : JsonNull.INSTANCE, fields, dataRev, w.htmlRev, w.updatedAt);
                    }
                }
                long checked = Util.num(data, "checked_at", 0);
                if (checked > next.checkedAt) next = next.withLive(null, checked);
                if (next != w) {
                    widgets.put(id, next);
                    changed = true;
                }
                changed |= reconcileLiveLocked();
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
                    reconcileLiveLocked();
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

    /** Every widget as the server lists it (newest created first), muted bots' included; live values applied. */
    public synchronized List<HubWidget> widgets() {
        return appliedLocked();
    }

    /** The widget with this device's live value applied ({@link #applied}), or null. */
    public synchronized HubWidget widget(String id) {
        HubWidget w = widgets.get(id);
        return w != null ? applied(w) : null;
    }

    /** The widget as the server last said it (no local live value), or null. */
    public synchronized HubWidget serverWidget(String id) {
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
        return layout.arrange(appliedLocked(), nowMs, relevance);
    }

    /** The Hub is enabled and shows at least one widget (the pull, the hint and the launcher's Hub row exist). */
    public synchronized boolean hasVisible(long nowMs) {
        if (!enabled()) {
            return false;
        }
        for (HubWidget w : appliedLocked()) {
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
        for (HubWidget w : appliedLocked()) {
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
        o.addProperty("liveFeature", liveFeature);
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
            a.addProperty("stale", applied(w).stale(now));
            if (w.live != null) a.add("live", liveDebugLocked(w, now));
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

    // MARK: live cards (docs relay-hub-live.md)

    /**
     * The widget with this device's live value applied: the local fields (and their {@code data} mirror) when their time
     * is newer than the server's {@code checked_at}, and {@code checkedAt} as the newer of the two; {@code dataRev}
     * untouched. Anything else as the server said it.
     */
    synchronized HubWidget applied(HubWidget w) {
        if (w.live == null) return w;
        HubLive.Local l = live.get(HubLive.key(w));
        if (l == null || l.fields == null || l.at <= w.checkedAt) return w;
        // The stored title stays when the widget's fields lack one (as the server keeps it; iOS RelayHubLive.merged).
        return w.withLive(withTitle(l.fields, w.fields), l.at);
    }

    private List<HubWidget> appliedLocked() {
        List<HubWidget> out = new ArrayList<HubWidget>(widgets.size());
        for (HubWidget w : widgets.values()) out.add(applied(w));
        return out;
    }

    /**
     * Local values the server caught up with (its {@code checked_at} not older) are dropped; the state of a widget that is
     * gone, re-posted (another {@code created_at}) or no longer live goes. True when anything changed (saved).
     */
    private boolean reconcileLiveLocked() {
        boolean any = false;
        java.util.Set<String> keys = new java.util.HashSet<String>();
        for (HubWidget w : widgets.values()) {
            if (w.live == null) continue;
            String k = HubLive.key(w);
            keys.add(k);
            HubLive.Local l = live.get(k);
            if (l != null && l.fields != null && w.checkedAt >= l.at) {
                l.fields = null;
                l.pending = false;
                any = true;
            }
        }
        for (String k : new ArrayList<String>(live.keySet())) {
            if (!keys.contains(k)) {
                live.remove(k);
                any = true;
            }
        }
        if (any) saveLiveLocked();
        return any;
    }

    /** The server takes device live writes ({@code hub_live} in {@code v2/config}'s features). */
    public synchronized boolean liveFeature() {
        return liveFeature;
    }

    /** A copy of the live card's local state on this device (a fresh one when it has none); null when it is not live. */
    public synchronized HubLive.Local liveState(String id) {
        HubWidget w = widgets.get(id);
        if (w == null || w.live == null) return null;
        HubLive.Local l = live.get(HubLive.key(w));
        return l != null ? l.copy() : new HubLive.Local();
    }

    private HubLive.Local liveLocked(HubWidget w) {
        String k = HubLive.key(w);
        HubLive.Local l = live.get(k);
        if (l == null) {
            l = new HubLive.Local();
            live.put(k, l);
        }
        return l;
    }

    /**
     * A card run ended ({@link HubLive#outcome}): its result goes into the local state; the card shows a new value at
     * once. False when the widget is gone or no longer live. Then {@link #pushLive} (off the main thread).
     */
    public boolean recordRun(String id, HubLive.Outcome outcome) {
        return recordRun(id, outcome, false);
    }

    /** {@link #recordRun} of the person's own run ({@code person}: their tap on a needs-you card). */
    public boolean recordRun(String id, HubLive.Outcome outcome, boolean person) {
        synchronized (this) {
            HubWidget w = widgets.get(id);
            if (w == null || w.live == null || outcome == null) return false;
            liveLocked(w).apply(outcome, clock.wallMs(), w.checkedAt, person);
            saveLiveLocked();
        }
        note("live " + id + ": " + outcome.status + (outcome.reason != null ? " (" + outcome.reason + ")" : "")
                + (!outcome.blockers.isEmpty() ? " " + outcome.blockers : ""));
        changed();
        return true;
    }

    /**
     * A tile on screen called {@code relay.widget.card} (relay-hub-live.md §2): a free update, at most once a minute per
     * card, never a run. A card that needs the person keeps saying so (a tile's card() cannot tell whether its own fetch
     * met a sign-in); only a run clears that. True when taken.
     */
    public boolean recordTile(String id, JsonObject fields, Long at) {
        long now = clock.wallMs();
        synchronized (this) {
            HubWidget w = widgets.get(id);
            if (w == null || w.live == null || fields == null) return false;
            HubLive.Local l = liveLocked(w);
            if (HubLive.NEEDS_PERSON.equals(l.status) || (l.lastTile > 0 && now - l.lastTile < HubLive.TILE_GAP_MS)) return false;
            long when = at != null ? Math.min(at, now) : now;
            if (when <= Math.max(l.at, w.checkedAt)) return false; // not newer than what the card has
            l.lastTile = now;
            l.fields = fields.deepCopy();
            l.at = when;
            l.pending = true;
            l.status = HubLive.OK;
            l.failures = 0;
            l.blockers = new ArrayList<String>();
            l.url = null;
            l.reason = null;
            saveLiveLocked();
        }
        note("live " + id + ": tile value");
        changed();
        return true;
    }

    /** Hears a live value the server refused (400/404/409), wherever the PUT was sent from (a run, a pull). */
    public interface LiveRejected {
        void rejected(HubWidget widget, String detail);
    }

    private volatile LiveRejected liveRejected;

    public void setLiveRejected(LiveRejected l) {
        liveRejected = l;
    }

    /** What a {@link #pushLive} did: {@code sent}, {@code skipped}, {@code local} (no feature), {@code kept} (retry), {@code stale}, {@code rejected}. */
    public static final class Push {
        public final String outcome;
        /** The server's error and detail for a rejected value (the app's log gets it), or null. */
        public final String detail;
        /** The server has a newer value than ours: the caller pulls the list. */
        public final boolean pull;

        Push(String outcome, String detail, boolean pull) {
            this.outcome = outcome;
            this.detail = detail;
            this.pull = pull;
        }
    }

    /**
     * Sends the card's pending local value ({@code PUT v1/hub/widgets/{bot}/{slug}/live {fields, age_ms}}) when the fields
     * differ from the server's or its {@code checked_at} is older than {@code every / 2}; blocking (a background lane).
     * 200 applies the answer ({@code checked_at}, {@code data_rev}, the fields when changed) and drops the local copy;
     * {@code stale} drops it and asks for a pull; 400/404/409 drop the pending value (the detail is for the app's log);
     * 429, other errors and no answer keep it pending for the next pull. Without {@code hub_live} the value stays local.
     */
    public Push pushLive(String id) {
        HubWidget w;
        JsonObject fields;
        long age;
        final long sentAt;
        long now = clock.wallMs();
        synchronized (this) {
            w = widgets.get(id);
            HubLive.Local l = w != null && w.live != null ? live.get(HubLive.key(w)) : null;
            if (l == null || !l.pending || l.fields == null) return new Push("skipped", null, false);
            if (!configChecked) {
                // The server's features are not known yet (a run before the first pull): sent by the pull that learns them.
                return new Push("kept", null, false);
            }
            if (!liveFeature) {
                l.pending = false;
                saveLiveLocked();
                return new Push("local", null, false);
            }
            boolean differs = !withTitle(l.fields, w.fields).equals(w.fields != null ? w.fields : new JsonObject());
            boolean old = w.checkedAt <= 0 || now - w.checkedAt >= w.live.every * 1000L / 2;
            if (!differs && !old) {
                // The server has this value and checked it lately: nothing to say (the card shows ours meanwhile).
                l.pending = false;
                saveLiveLocked();
                return new Push("skipped", null, false);
            }
            fields = l.fields.deepCopy();
            age = Math.max(0, now - l.at);
            sentAt = l.at;
        }
        JsonObject body = new JsonObject();
        body.add("fields", fields);
        body.addProperty("age_ms", age);
        PluginTransport.Response r = transport.request("PUT", "v1/hub/widgets/" + w.bot + "/" + w.slug + "/live", Util.toBytes(body), REQUEST_TIMEOUT_MS);
        if (r == null || r.status == 429 || (r.status / 100 != 2 && r.status != 400 && r.status != 404 && r.status != 409)) {
            note("live put " + id + ": " + (r == null ? "no answer" : r.status) + ", kept");
            return new Push("kept", null, false);
        }
        JsonObject answer = r.json();
        Push result;
        boolean changed = false;
        synchronized (this) {
            HubWidget cur = widgets.get(id);
            HubLive.Local l = cur != null && cur.live != null ? live.get(HubLive.key(cur)) : null;
            // A newer value came while the PUT was out (a run, a tile): the local state is that one's, not this answer's.
            if (l != null && l.at != sentAt) l = null;
            if (r.status / 100 != 2) {
                String detail = Util.str(answer, "error");
                String more = Util.str(answer, "detail");
                if (more == null) more = Util.str(answer, "message");
                detail = (detail != null ? detail : "http_" + r.status) + (more != null ? ": " + more : "");
                if (l != null) {
                    // Dropped whole: the card shows the server's value and stamp again, and the due rule its check.
                    l.fields = null;
                    l.at = 0;
                    l.pending = false;
                    l.reason = "put " + detail;
                    saveLiveLocked();
                    changed = true;
                }
                result = new Push("rejected", detail, r.status == 404 || r.status == 409);
            } else if (Util.bool(answer, "stale", false)) {
                // Another device's value is newer: ours is dropped and the list pulled (its event may follow too).
                if (l != null) {
                    l.fields = null;
                    l.pending = false;
                    saveLiveLocked();
                    changed = true;
                }
                result = new Push("stale", null, true);
            } else {
                long checked = Util.num(answer, "checked_at", 0);
                if (cur != null) {
                    HubWidget next = cur;
                    if (Util.bool(answer, "changed", false)) {
                        JsonObject f = withTitle(fields, cur.fields);
                        int dataRev = (int) Math.max(cur.dataRev, Util.num(answer, "data_rev", cur.dataRev));
                        next = cur.withData(f, f, dataRev, cur.htmlRev, Math.max(cur.updatedAt, checked));
                    }
                    if (checked > next.checkedAt) next = next.withLive(null, checked);
                    widgets.put(id, next);
                    saveLocked();
                }
                if (l != null) {
                    // The server has it: the record shows it now (fields kept only for an unknown answer).
                    if (checked > 0) l.fields = null;
                    l.pending = false;
                    saveLiveLocked();
                }
                changed = true;
                result = new Push("sent", null, false);
            }
        }
        note("live put " + id + ": " + r.status + " " + result.outcome + (result.detail != null ? " (" + result.detail + ")" : ""));
        if (changed) changed();
        LiveRejected rejected = liveRejected;
        if (rejected != null && "rejected".equals(result.outcome)) rejected.rejected(w, result.detail);
        return result;
    }

    /** {@link #pushLive} for every card with a pending value; true when one asks for a pull. */
    public boolean pushPending() {
        List<String> ids = new ArrayList<String>();
        synchronized (this) {
            for (HubWidget w : widgets.values()) {
                HubLive.Local l = w.live != null ? live.get(HubLive.key(w)) : null;
                if (l != null && l.pending) ids.add(w.id);
            }
        }
        boolean pull = false;
        for (String id : ids) pull |= pushLive(id).pull;
        return pull;
    }

    /** The device's fields with the stored {@code title} when they lack one (as the server keeps it). */
    static JsonObject withTitle(JsonObject device, JsonObject stored) {
        JsonObject f = device.deepCopy();
        if (!f.has("title") && stored != null && stored.has("title")) f.add("title", stored.get("title").deepCopy());
        return f;
    }

    private JsonObject liveDebugLocked(HubWidget w, long now) {
        JsonObject o = new JsonObject();
        o.addProperty("app", w.live.app);
        o.addProperty("widget", w.live.widget);
        o.addProperty("every", w.live.every);
        o.addProperty("serverCheckedAt", w.checkedAt);
        o.addProperty("checkedAt", applied(w).checkedAt);
        HubLive.Local l = live.get(HubLive.key(w));
        o.add("local", l != null ? l.toJson() : new JsonObject());
        return o;
    }

    /** Every live card: the server's binding, its times and the local state (the debug remote's {@code hub-live}). */
    public synchronized JsonArray liveDebug() {
        long now = clock.wallMs();
        JsonArray a = new JsonArray();
        for (HubWidget w : widgets.values()) {
            if (w.live == null) continue;
            JsonObject o = liveDebugLocked(w, now);
            o.addProperty("id", w.id);
            o.addProperty("title", w.title);
            a.add(o);
        }
        return a;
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
