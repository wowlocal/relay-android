package org.relaychat.agent.relevance;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;

/**
 * The relevance engine on this device (relevance design §4): assembles each target's inputs, evaluates its spec
 * ({@link Relex}), applies groups and the person's choices, caches verdicts while their inputs and {@code until} hold,
 * and keeps <b>one</b> timer at the earliest {@code until} (floored at 60 s, foreground only).
 *
 * <p>Order of a verdict: the spec's rules (with the person's pin and Show Less, and a {@code snooze} event in the app's
 * log) → the group → the person's synced snooze → Show Now. Scenes are the Hub's ({@link #activeScenes} +
 * {@link RelevanceCompose#hub}). A spec the device cannot run fails open ({@code by: "error"}).
 *
 * <p>Triggers (§4.1) reach it as: {@link #evaluate} when a surface is about to appear (cached targets cost nothing);
 * {@link #setForeground}; the timer ({@link #tick}); {@link #dataChanged} for {@code app_changed kind=data}; the store's
 * and the person's own listeners for events, state, engagement and choices; {@link #setLock} for a new head;
 * {@link #setZone}, {@link #setDevice}, {@link #setPlace}, {@link #setOnline} for device changes. After a trigger the
 * targets last asked for are evaluated again and {@link Listener#changed} names those whose verdict changed (for the
 * Hub hint; surfaces still apply verdicts only when they appear).
 *
 * <p>Thread-safe; everything is in memory except the mirror {@code relay-apps/<account>/relevance.json} (the last
 * verdicts, for the first frame after launch: {@link #lastVerdicts}).
 */
public final class RelevanceEngine {
    /** The timer is never set nearer than this (design §4.4). */
    public static final long MIN_RECHECK_MS = 60_000L;
    /** Reported as {@code engine.version}. */
    public static final String ENGINE_VERSION = "1.0";

    /** The app data the bot pushes ({@code appdata:<id>}); the host (P3: AppSync) supplies it. */
    public interface Inputs {
        /** The app's data record {key: value}; null when none. */
        JsonObject data(String app);

        /** Wall ms each data key was last pushed; null when unknown. */
        Map<String, Long> dataUpdated(String app);
    }

    /** The single timer: the host posts {@link #tick} at {@code atWallMs} (replacing any earlier post), or cancels. */
    public interface Scheduler {
        void schedule(long atWallMs);

        void cancel();
    }

    public interface Listener {
        /** Verdicts of these target keys changed (on {@code surface}). */
        void changed(String surface, Set<String> targets);
    }

    /** What a verdict is about (design §2.1). */
    public static final class Target {
        /** {@code widget:<app>/<widget>}, {@code app:<app>} or {@code hub:<bot>.<slug>}. */
        public final String key;
        /** Null for a Hub widget without an app. */
        public final String app;
        /** Null for an app icon. */
        public final String widget;
        /** The bot the target belongs to (groups, scenes). */
        public final String bot;
        /** A short name for "After: <name>". */
        public final String name;
        /** The tile's current size, for {@code self.size}; may be null. */
        public final String size;

        Target(String key, String app, String widget, String bot, String name, String size) {
            this.key = key;
            this.app = app;
            this.widget = widget;
            this.bot = bot;
            this.name = name;
            this.size = size;
        }

        public static Target widget(String app, String widget, String bot, String name, String size) {
            return new Target("widget:" + app + "/" + widget, app, widget, bot, name, size);
        }

        public static Target icon(String app, String bot, String name) {
            return new Target("app:" + app, app, null, bot, name, null);
        }

        /** A Hub widget: {@code hub:<bot user id>.<slug>} (SPEC.md §7). */
        public static Target hub(String bot, String slug, String name, String size) {
            return new Target("hub:" + bot + "." + slug, null, null, bot, name, size);
        }

        public String surfaceKey(String surface) {
            return surface + "|" + key;
        }
    }

    /** The answer for a Hub provider ({@code WidgetRelevance}): visible, a score (the priority), when to ask again, why. */
    public static final class HubAnswer {
        public final boolean visible;
        public final Double score;
        public final Long recheckAt;
        public final String reason;
        public final Relex.Verdict verdict;

        HubAnswer(Relex.Verdict v) {
            this.visible = v.show;
            this.score = "none".equals(v.by) ? null : Double.valueOf(v.priority);
            this.recheckAt = v.until;
            this.reason = v.reason;
            this.verdict = v;
        }
    }

    /** A Hub widget's record: its bot, its spec (null: none), its data. */
    private static final class HubSpec {
        final String bot;
        final String slug;
        final RelevanceSpec spec;
        final JsonElement data;
        final long updatedAt;
        final String etag;

        HubSpec(String bot, String slug, RelevanceSpec spec, JsonElement data, long updatedAt) {
            this.bot = bot;
            this.slug = slug;
            this.spec = spec;
            this.data = data;
            this.updatedAt = updatedAt;
            this.etag = (spec != null ? spec.hash : "-") + "|" + (data != null ? Util.sha256Hex(Util.toBytes(data)) : "") + "|" + updatedAt;
            // spec.hash is the SHA-256 of the sorted JSON, as judgeHubWidget computes it.
        }
    }

    private static final class Entry {
        final String inputsKey;
        final Relex.Verdict verdict;

        Entry(String inputsKey, Relex.Verdict verdict) {
            this.inputsKey = inputsKey;
            this.verdict = verdict;
        }
    }

    private final RelevanceStore store;
    private final RelevancePerson person;
    private final Inputs inputs;
    private final Clock clock;
    private final FileStore files;
    private final String mirrorPath;
    private Scheduler scheduler;
    private Listener listener;

    private final Map<String, RelevanceSpec.Lock> locks = new HashMap<String, RelevanceSpec.Lock>();
    private final Map<String, HubSpec> hubSpecs = new HashMap<String, HubSpec>();
    private final Map<String, RelevanceSpec.Scenes> scenes = new HashMap<String, RelevanceSpec.Scenes>();
    private final Map<String, Entry> cache = new HashMap<String, Entry>();
    private final Map<String, Object[]> plainData = new HashMap<String, Object[]>();
    /** surface → the targets last asked for (re-evaluated on triggers and the timer). */
    private final Map<String, List<Target>> watched = new LinkedHashMap<String, List<Target>>();
    private final Map<String, Long> dataRev = new HashMap<String, Long>();
    private long personRev, deviceRev, revSeq;

    private TimeZone zone = TimeZone.getDefault();
    private String form = "phone", deviceId = "", sizeClass = "compact";
    private String place;
    private boolean online = true;
    private boolean foreground;
    private Long scheduledAt;

    public RelevanceEngine(RelevanceStore store, RelevancePerson person, Inputs inputs, Clock clock, FileStore files, String account) {
        this.store = store;
        this.person = person;
        this.inputs = inputs;
        this.clock = clock;
        this.files = files;
        this.mirrorPath = "relay-apps/" + account + "/relevance.json";
        this.deviceId = store.device();
        store.setListener(new RelevanceStore.Listener() {
            @Override
            public void changed(String app, String kind) {
                inputsChanged(app);
            }
        });
        person.setListener(new RelevancePerson.Listener() {
            @Override
            public void changed(String target) {
                synchronized (RelevanceEngine.this) {
                    personRev = ++revSeq;
                }
                inputsChanged(null);
            }
        });
    }

    public synchronized void setScheduler(Scheduler s) {
        this.scheduler = s;
    }

    public synchronized void setListener(Listener l) {
        this.listener = l;
    }

    // ---------- specs ----------

    /** The app's {@code relevance.lock.json} from its current head (null: none, every target has no spec). */
    public void setLock(String app, RelevanceSpec.Lock lock) {
        synchronized (this) {
            locks.put(app, lock != null ? lock : RelevanceSpec.Lock.EMPTY);
        }
        inputsChanged(app);
    }

    /**
     * A Hub widget's record (every one, with or without a spec: scenes read every widget's data): its bot, its
     * {@code relevance} (compiled; null: none), its data and the time it was pushed ({@code data_at}).
     */
    public void setHubWidget(String bot, String slug, JsonElement relevance, JsonElement data, long updatedAt) {
        synchronized (this) {
            // An object with neither "v" nor "rules" is a 0.13.0 opaque hint: no spec (SPEC.md §7).
            boolean compiled = relevance != null && relevance.isJsonObject()
                    && (relevance.getAsJsonObject().has("v") || relevance.getAsJsonObject().has("rules"));
            RelevanceSpec spec = compiled ? RelevanceSpec.parse(relevance) : null;
            hubSpecs.put(bot + "." + slug, new HubSpec(bot, slug, spec, data, updatedAt));
        }
        inputsChanged(null);
    }

    /** The Hub widget left the list (removed, expired). */
    public void removeHubWidget(String bot, String slug) {
        synchronized (this) {
            hubSpecs.remove(bot + "." + slug);
        }
        inputsChanged(null);
    }

    /** A bot's Hub scenes (target {@code hub}; null: none). */
    public void setScenes(String bot, JsonElement scenesJson) {
        synchronized (this) {
            if (scenesJson == null || scenesJson.isJsonNull()) scenes.remove(bot);
            else scenes.put(bot, RelevanceSpec.Scenes.parse(scenesJson));
        }
        inputsChanged(null);
    }

    /** {@code app_changed kind=data}: the app's data changed. */
    public void dataChanged(String app) {
        synchronized (this) {
            dataRev.put(app, ++revSeq);
            plainData.remove(app);
        }
        inputsChanged(app);
    }

    // ---------- device ----------

    public void setZone(TimeZone z) {
        synchronized (this) {
            if (z == null || z.getID().equals(zone.getID())) return;
            zone = z;
            deviceRev = ++revSeq;
        }
        person.setZone(z);
        store.setZone(z);
        inputsChanged(null);
    }

    /** {@code form}: phone or tablet; {@code sizeClass}: compact or regular. */
    public void setDevice(String form, String sizeClass) {
        synchronized (this) {
            this.form = form;
            this.sizeClass = sizeClass;
            deviceRev = ++revSeq;
        }
        inputsChanged(null);
    }

    public void setPlace(String place) {
        synchronized (this) {
            this.place = place;
            deviceRev = ++revSeq;
        }
        inputsChanged(null);
    }

    public void setOnline(boolean online) {
        synchronized (this) {
            if (this.online == online) return;
            this.online = online;
            deviceRev = ++revSeq;
        }
        inputsChanged(null);
    }

    /** The app came to the foreground (true: everything is evaluated again, the timer runs) or left it (the timer stops). */
    public void setForeground(boolean fg) {
        synchronized (this) {
            foreground = fg;
            if (!fg) {
                cancelTimer();
                return;
            }
        }
        reevaluateWatched(null, true);
    }

    // ---------- evaluation ----------

    /** One target's verdict on {@code surface} (with the other targets of its app evaluated first when it reads them). */
    public Relex.Verdict verdict(Target t, String surface) {
        List<Target> one = new ArrayList<Target>();
        one.add(t);
        return evaluate(one, surface, false).get(t.key);
    }

    /**
     * The verdicts of the targets about to show on {@code surface} ({@code apps} or {@code hub}), keyed by target key:
     * cached ones as they are, the rest evaluated in dependency order ({@code visible()}), then groups and the person.
     * Remembers the list for later triggers and sets the timer.
     */
    public Map<String, Relex.Verdict> evaluate(List<Target> targets, String surface) {
        return evaluate(targets, surface, true);
    }

    private Map<String, Relex.Verdict> evaluate(List<Target> targets, String surface, boolean watch) {
        Map<String, Relex.Verdict> out;
        synchronized (this) {
            if (watch) watched.put(surface, new ArrayList<Target>(targets));
            out = compute(targets, surface, new HashSet<String>());
            if (watch) mirror(surface, out);
            reschedule();
        }
        return out;
    }

    /** {@code changed} collects the keys whose verdict differs from the cached one. */
    private Map<String, Relex.Verdict> compute(List<Target> targets, String surface, Set<String> changed) {
        long now = clock.wallMs();
        List<Target> ordered = dependencyOrder(targets);
        Map<String, Relex.Verdict> raw = new LinkedHashMap<String, Relex.Verdict>();
        Map<String, Object> visibleMap = new LinkedHashMap<String, Object>();
        Set<String> recomputed = new HashSet<String>();
        for (Target t : ordered) {
            RelevanceSpec spec = specOf(t);
            String key = inputsKey(t, spec, surface, recomputed);
            Entry e = cache.get(t.surfaceKey(surface));
            Relex.Verdict v;
            if (e != null && e.inputsKey.equals(key) && (e.verdict.until == null || now < e.verdict.until)
                    && (e.verdict.reasonUntil == null || now < e.verdict.reasonUntil)) {
                v = e.verdict;
            } else {
                v = rules(t, spec, surface, now, visibleMap);
                recomputed.add(t.key);
                if (e == null || !same(e.verdict, v)) changed.add(t.key);
                cache.put(t.surfaceKey(surface), new Entry(key, v));
            }
            raw.put(t.key, v);
            if (t.app != null && t.widget != null) {
                Map<String, Object> vm = new LinkedHashMap<String, Object>();
                vm.put("show", v.show);
                visibleMap.put(t.app + "/" + t.widget, vm);
            }
        }
        // Groups over the batch (the pre-group verdicts are what is cached).
        Map<String, Relex.Verdict> grouped = groups(ordered, raw, surface);
        Map<String, Relex.Verdict> out = new LinkedHashMap<String, Relex.Verdict>();
        for (Target t : targets) out.put(t.key, personal(t, grouped.get(t.key), surface, now, false));
        return out;
    }

    private Map<String, Relex.Verdict> groups(List<Target> ordered, Map<String, Relex.Verdict> raw, String surface) {
        List<RelevanceCompose.GroupMember> members = new ArrayList<RelevanceCompose.GroupMember>();
        for (Target t : ordered) {
            RelevanceSpec spec = specOf(t);
            if (spec != null && spec.runnable() && spec.group != null) {
                members.add(new RelevanceCompose.GroupMember(t.key, t.bot != null ? t.bot : String.valueOf(t.app), spec.group, t.name,
                        person.pinned(surface, t.key)));
            }
        }
        return members.isEmpty() ? raw : RelevanceCompose.groups(members, raw);
    }

    /**
     * SPEC.md §8: the targets' verdicts as they would be at {@code at} with the real inputs plus {@code with} (events
     * added, data, state and Hub data replaced), the person's choices and this device's pins. Nothing is cached, watched,
     * mirrored, reported or told; nothing is written. {@code traceKey}: the target whose rules and lets are traced
     * ({@link Relex.Verdict#traceRules}); null: none.
     */
    public synchronized Map<String, Relex.Verdict> evaluateWith(List<Target> targets, String surface, long at, RelevanceWith with, String traceKey) {
        RelevanceWith w = with != null ? with : RelevanceWith.NONE;
        List<Target> ordered = dependencyOrder(targets);
        Map<String, Relex.Verdict> raw = new LinkedHashMap<String, Relex.Verdict>();
        Map<String, Object> visibleMap = new LinkedHashMap<String, Object>();
        for (Target t : ordered) {
            RelevanceSpec spec = specOf(t);
            Relex.Verdict v;
            if (spec == null) {
                v = Relex.none();
            } else if (!spec.runnable()) {
                v = Relex.failOpen(spec.error);
            } else {
                Map<String, Object> ctx = context(t, surface, at, visibleMap, w);
                if (t.key.equals(traceKey)) ctx.put("trace", Boolean.TRUE);
                try {
                    v = Relex.evaluate(spec.ir, ctx);
                } catch (RuntimeException e) {
                    v = Relex.failOpen("evaluate: " + e);
                }
            }
            raw.put(t.key, v);
            if (t.app != null && t.widget != null) {
                Map<String, Object> vm = new LinkedHashMap<String, Object>();
                vm.put("show", v.show);
                visibleMap.put(t.app + "/" + t.widget, vm);
            }
        }
        Map<String, Relex.Verdict> grouped = groups(ordered, raw, surface);
        Map<String, Relex.Verdict> out = new LinkedHashMap<String, Relex.Verdict>();
        for (Target t : targets) out.put(t.key, personal(t, grouped.get(t.key), surface, at, true));
        return out;
    }

    /**
     * When a hidden target really comes back (the "back …" of Hidden for now, SPEC.md §5 "When a hidden tile returns"):
     * {@link RelevanceBack#backAt} over this target's verdicts at each re-check (the batch's groups, the person's snooze
     * and Show Now, with today's inputs). Pure: nothing is cached or written.
     */
    public synchronized Long backAt(final List<Target> batch, final String key, final String surface, Long until, long now) {
        return RelevanceBack.backAt(until, now, new RelevanceBack.VerdictAt() {
            @Override
            public Relex.Verdict at(long t) {
                return evaluateWith(batch, surface, t, RelevanceWith.NONE, null).get(key);
            }
        });
    }

    /** A substitute compiled spec evaluated on the target's real inputs at {@code at} (widget_snapshot's face). */
    public synchronized Relex.Verdict evaluateSpec(Target t, Map<String, Object> compiled, String surface, long at) {
        return Relex.evaluate(compiled, context(t, surface, at, new LinkedHashMap<String, Object>(), RelevanceWith.NONE));
    }

    /** The spec a target runs (null: none): for explain's {@code spec} field. */
    public synchronized RelevanceSpec spec(Target t) {
        return specOf(t);
    }

    private static boolean same(Relex.Verdict a, Relex.Verdict b) {
        return a.show == b.show && a.priority == b.priority && eq(a.by, b.by) && eq(a.rule, b.rule) && eq(a.size, b.size) && eq(a.reason, b.reason);
    }

    private static boolean eq(Object a, Object b) {
        return a == null ? b == null : a.equals(b);
    }

    /** The person's synced snooze and this device's Show Now, over the rules and the group. */
    private Relex.Verdict personal(Target t, Relex.Verdict v, String surface, long now, boolean pure) {
        if ("pin".equals(v.by)) return v;
        Long snoozed = person.snoozedUntil(t.key, now);
        if (snoozed != null) {
            Relex.Verdict s = v.copy();
            s.show = false;
            s.by = "snooze";
            s.reason = "You asked to be reminded later";
            s.until = RelevanceCompose.min(v.until, snoozed);
            return s;
        }
        if (!v.show && ("rule".equals(v.by) || "group".equals(v.by))) {
            Long shown = pure ? person.shownNowEnd(t.key, now) : person.shownNowUntil(t.key, now);
            if (shown != null) {
                Relex.Verdict s = v.copy();
                s.show = true;
                s.by = "show_now";
                s.until = RelevanceCompose.min(v.until, shown);
                return s;
            }
        }
        return v;
    }

    private RelevanceSpec specOf(Target t) {
        if (t.key.startsWith("hub:")) {
            HubSpec h = hubSpecs.get(t.key.substring(4));
            return h != null ? h.spec : null;
        }
        RelevanceSpec.Lock lock = t.app != null ? locks.get(t.app) : null;
        if (lock == null) return null;
        if (lock.error != null) return RelevanceSpec.failed("", lock.error);
        return t.widget != null ? lock.widgets.get(t.widget) : lock.icon;
    }

    private String inputsKey(Target t, RelevanceSpec spec, String surface, Set<String> recomputedDeps) {
        StringBuilder k = new StringBuilder();
        k.append(spec != null ? spec.hash + (spec.error != null ? "!" : "") : "-");
        if (t.app != null) k.append('|').append(store.rev(t.app)).append('|').append(dataRev.containsKey(t.app) ? dataRev.get(t.app) : 0);
        if (t.key.startsWith("hub:")) {
            HubSpec h = hubSpecs.get(t.key.substring(4));
            k.append('|').append(h != null ? h.etag : "");
        }
        k.append('|').append(personRev).append('|').append(deviceRev).append('|').append(surface).append('|').append(t.size);
        // A dependency evaluated again (visible()) makes this one stale too.
        if (spec != null) for (String ref : spec.visibleRefs) {
            String full = ref.contains("/") ? "widget:" + ref : "widget:" + t.app + "/" + ref;
            if (recomputedDeps.contains(full)) k.append("|dep:").append(++revSeq);
        }
        return k.toString();
    }

    /** Targets after the ones they read through {@code visible()}; a cycle keeps the given order. */
    private List<Target> dependencyOrder(List<Target> targets) {
        Map<String, Target> byKey = new LinkedHashMap<String, Target>();
        for (Target t : targets) byKey.put(t.key, t);
        List<Target> out = new ArrayList<Target>();
        Set<String> done = new HashSet<String>(), visiting = new HashSet<String>();
        for (Target t : targets) visit(t, byKey, done, visiting, out);
        return out;
    }

    private void visit(Target t, Map<String, Target> byKey, Set<String> done, Set<String> visiting, List<Target> out) {
        if (done.contains(t.key) || visiting.contains(t.key)) return;
        visiting.add(t.key);
        RelevanceSpec spec = specOf(t);
        if (spec != null && spec.runnable()) {
            for (String ref : spec.visibleRefs) {
                Target d = byKey.get(ref.contains("/") ? "widget:" + ref : "widget:" + t.app + "/" + ref);
                if (d != null) visit(d, byKey, done, visiting, out);
            }
        }
        visiting.remove(t.key);
        done.add(t.key);
        out.add(t);
    }

    /** The spec's rules over the target's inputs (or no spec / fail open). */
    private Relex.Verdict rules(Target t, RelevanceSpec spec, String surface, long now, Map<String, Object> visibleMap) {
        if (spec == null) return Relex.none();
        if (!spec.runnable()) return Relex.failOpen(spec.error);
        Map<String, Object> ctx = context(t, surface, now, visibleMap, RelevanceWith.NONE);
        try {
            return Relex.evaluate(spec.ir, ctx);
        } catch (RuntimeException e) {
            return Relex.failOpen("evaluate: " + e);
        }
    }

    Map<String, Object> context(Target t, String surface, long now, Map<String, Object> visibleMap, RelevanceWith w) {
        Map<String, Object> ctx = base(now, surface);
        if (t.app != null) {
            Object[] d = w.data(t.app, plain(t.app));
            ctx.put("data", d[0]);
            ctx.put("dataUpdated", d[1]);
            ctx.put("state", w.state(t.app, store.state(t.app)));
            ctx.put("events", w.events(t.app, store.events(t.app)));
            ctx.put("app", t.app);
        } else if (t.key.startsWith("hub:")) {
            HubSpec h = hubSpecs.get(t.key.substring(4));
            JsonElement data = w.hubData(t.key.substring(4), h != null ? h.data : null);
            if (data != null && data.isJsonObject()) {
                ctx.put("data", Relex.fromJson(data));
                Map<String, Object> upd = new LinkedHashMap<String, Object>();
                for (String k : data.getAsJsonObject().keySet()) upd.put(k, (double) (h != null && data == h.data ? h.updatedAt : now));
                ctx.put("dataUpdated", upd);
            }
        }
        if (t.widget != null) ctx.put("widget", t.widget);
        boolean pinned = person.pinned(surface, t.key);
        Map<String, Object> self = new LinkedHashMap<String, Object>();
        self.put("size", t.size);
        self.put("pinned", pinned);
        ctx.put("self", self);
        ctx.put("verdicts", visibleMap);
        Map<String, Object> p = new LinkedHashMap<String, Object>();
        p.put("pinned", pinned);
        int less = person.lessLevel(t.key);
        if (less > 0) p.put("less", (double) less);
        Long snoozed = person.snoozedUntil(t.key, now);
        if (snoozed != null) p.put("snoozed_until", (double) snoozed);
        ctx.put("person", p);
        return ctx;
    }

    private Map<String, Object> base(long now, String surface) {
        Map<String, Object> ctx = new LinkedHashMap<String, Object>();
        ctx.put("now", (double) now);
        ctx.put("tz", zone.getID());
        ctx.put("tzOffsetMin", (double) (zone.getOffset(now) / 60_000));
        ctx.put("surface", surface);
        Map<String, Object> device = new LinkedHashMap<String, Object>();
        device.put("form", form);
        device.put("platform", "android");
        device.put("id", deviceId);
        device.put("size_class", sizeClass);
        ctx.put("device", device);
        ctx.put("place", place);
        ctx.put("online", online);
        return ctx;
    }

    private Object[] plain(String app) {
        Object[] d = plainData.get(app);
        if (d != null) return d;
        JsonObject data = inputs != null ? inputs.data(app) : null;
        Map<String, Long> upd = inputs != null ? inputs.dataUpdated(app) : null;
        Map<String, Object> u = new LinkedHashMap<String, Object>();
        if (upd != null) for (Map.Entry<String, Long> en : upd.entrySet()) if (en.getValue() != null) u.put(en.getKey(), (double) en.getValue());
        d = new Object[]{data != null ? Relex.fromJson(data) : new LinkedHashMap<String, Object>(), u};
        plainData.put(app, d);
        return d;
    }

    // ---------- scenes ----------

    /**
     * The active scene of each bot with scenes (design §2.6; SPEC.md §4): the first whose {@code when} is true, with
     * {@code data} = {@code {<slug>: that Hub widget's data}} over the bot's widgets. A bot whose scenes cannot be read,
     * or whose {@code otherwise} is "all", is absent (its widgets compose as without scenes).
     */
    public Map<String, RelevanceCompose.ActiveScene> activeScenes() {
        return activeScenes(clock.wallMs(), RelevanceWith.NONE);
    }

    /** {@link #activeScenes()} at {@code now} with hypothetical Hub data (SPEC.md §8). */
    public synchronized Map<String, RelevanceCompose.ActiveScene> activeScenes(long now, RelevanceWith w) {
        Map<String, RelevanceCompose.ActiveScene> out = new LinkedHashMap<String, RelevanceCompose.ActiveScene>();
        for (Map.Entry<String, RelevanceSpec.Scenes> en : scenes.entrySet()) {
            RelevanceSpec.Scenes s = en.getValue();
            if (s.error != null) continue;
            Map<String, Object> ctx = base(now, "hub");
            Map<String, Object> data = new LinkedHashMap<String, Object>();
            for (Map.Entry<String, HubSpec> h : hubSpecs.entrySet()) {
                if (en.getKey().equals(h.getValue().bot)) data.put(h.getValue().slug, Relex.fromJson(w.hubData(h.getKey(), h.getValue().data)));
            }
            ctx.put("data", data);
            Relex.SceneOutcome o = Relex.evaluateScenes(s.compiled, ctx);
            List<RelevanceSpec.Scenes.Slot> slots = RelevanceSpec.Scenes.slots(o.slots);
            if (slots == null) continue;
            out.put(en.getKey(), new RelevanceCompose.ActiveScene(en.getKey(), o.scene != null ? o.scene : "otherwise",
                    o.name != null ? o.name : "the current arrangement", o.priority, slots, o.until));
        }
        return out;
    }

    // ---------- the Hub provider ----------

    /**
     * The answer for a Hub widget (the nav work's {@code WidgetRelevance.judge}): its spec ({@link #setHubWidget}) on
     * surface {@code hub}. A widget without a spec: visible, no score.
     */
    public HubAnswer judgeHub(String bot, String slug, String name, String size) {
        return new HubAnswer(verdict(Target.hub(bot, slug, name, size), "hub"));
    }

    /**
     * {@link #judgeHub} for a widget as the Hub list carries it, keeping the engine's record current without notifying
     * anyone (safe under the Hub's lock: no listener, no scheduler call).
     */
    public synchronized HubAnswer judgeHubWidget(String bot, String slug, String name, String size, JsonElement relevance,
                                                 JsonElement data, long updatedAt) {
        boolean compiled = relevance != null && relevance.isJsonObject()
                && (relevance.getAsJsonObject().has("v") || relevance.getAsJsonObject().has("rules"));
        String key = bot + "." + slug;
        HubSpec old = hubSpecs.get(key);
        String specHash = compiled ? Util.sha256Hex(Util.toBytes(Util.sorted(relevance))) : "-";
        String etag = specHash + "|" + (data != null ? Util.sha256Hex(Util.toBytes(data)) : "") + "|" + updatedAt;
        if (old == null || !old.etag.equals(etag)) {
            hubSpecs.put(key, new HubSpec(bot, slug, compiled ? RelevanceSpec.parse(relevance) : null, data, updatedAt));
        }
        List<Target> one = new ArrayList<Target>();
        one.add(Target.hub(bot, slug, name, size));
        return new HubAnswer(compute(one, "hub", new HashSet<String>()).get(one.get(0).key));
    }

    /** A Hub widget of format {@code app}: its app widget's spec, evaluated with {@code surface == "hub"}. */
    public HubAnswer judgeHubApp(String app, String widget, String bot, String name, String size) {
        return new HubAnswer(verdict(Target.widget(app, widget, bot, name, size), "hub"));
    }

    // ---------- person actions that write the log ----------

    /** Hide for now: synced in the person's record and, for an app's widget, a {@code snooze} event in its log. */
    public void snooze(Target t, long untilMs) {
        person.snooze(t.key, untilMs);
        if (t.app != null) {
            JsonObject props = new JsonObject();
            props.addProperty("until", untilMs);
            store.append(t.app, "snooze", t.widget, props);
        }
    }

    public void endSnooze(Target t) {
        person.endSnooze(t.key);
        if (t.app != null) {
            JsonObject props = new JsonObject();
            props.addProperty("until", 0);
            store.append(t.app, "snooze", t.widget, props);
        }
    }

    /** The ✕ on a suggestion ({@code relay.widget.dismiss}). */
    public void dismiss(Target t) {
        if (t.app != null) store.append(t.app, "dismiss", t.widget, null);
    }

    /** An agent task's lifecycle (design §3.6): {@code <name>.started|needs_you|done|failed|cancelled}. */
    public JsonObject taskEvent(String app, String name, String state, JsonObject props) {
        if (name == null || name.isEmpty()) return null;
        boolean known = false;
        for (String s : Relex.TASK_STATES) if (s.equals(state)) known = true;
        if (!known) return null;
        return store.append(app, name + "." + state, null, props);
    }

    // ---------- triggers and the timer ----------

    private void inputsChanged(String app) {
        generation++;
        reevaluateWatched(app, false);
    }

    /** Moves on every input change (store, person, specs, Hub records, device): readers of cached answers compare it. */
    private volatile long generation;

    public long generation() {
        return generation;
    }

    /** Evaluates the watched targets again (those of {@code app}, or all) and reports changed verdicts. */
    private void reevaluateWatched(String app, boolean all) {
        Map<String, Set<String>> changes = new LinkedHashMap<String, Set<String>>();
        Listener l;
        synchronized (this) {
            for (Map.Entry<String, List<Target>> en : watched.entrySet()) {
                List<Target> ts = en.getValue();
                if (!all && app != null) {
                    boolean any = false;
                    for (Target t : ts) if (app.equals(t.app)) any = true;
                    if (!any) continue;
                }
                Set<String> changed = new LinkedHashSet<String>();
                Map<String, Relex.Verdict> out = compute(ts, en.getKey(), changed);
                mirror(en.getKey(), out);
                if (!changed.isEmpty()) changes.put(en.getKey(), changed);
            }
            reschedule();
            l = listener;
        }
        if (l != null) for (Map.Entry<String, Set<String>> en : changes.entrySet()) l.changed(en.getKey(), en.getValue());
    }

    /** Drops every cached verdict and evaluates the watched targets again (the clock moved backwards: debug set-now). */
    public void invalidate() {
        synchronized (this) {
            cache.clear();
            plainData.clear();
        }
        reevaluateWatched(null, true);
    }

    /** The timer fired: the watched targets whose {@code until} passed are evaluated again. */
    public void tick() {
        synchronized (this) {
            scheduledAt = null;
        }
        reevaluateWatched(null, true);
    }

    /** The earliest {@code until} over the cached verdicts of watched targets (person ends included); null: none. */
    public synchronized Long nextRecheck() {
        Long best = null;
        long now = clock.wallMs();
        for (Map.Entry<String, List<Target>> en : watched.entrySet()) {
            for (Target t : en.getValue()) {
                Entry e = cache.get(t.surfaceKey(en.getKey()));
                if (e != null && e.verdict.until != null) best = RelevanceCompose.min(best, e.verdict.until);
                Long s = person.snoozedUntil(t.key, now);
                if (s != null) best = RelevanceCompose.min(best, s);
                Long n = person.shownNowUntil(t.key, now);
                if (n != null) best = RelevanceCompose.min(best, n);
            }
        }
        return best;
    }

    private void reschedule() {
        if (!foreground || scheduler == null) return;
        Long next = nextRecheck();
        if (next == null) {
            cancelTimer();
            return;
        }
        long at = Math.max(next, clock.wallMs() + MIN_RECHECK_MS);
        if (scheduledAt != null && scheduledAt == at) return;
        scheduledAt = at;
        scheduler.schedule(at);
    }

    private void cancelTimer() {
        if (scheduledAt != null && scheduler != null) scheduler.cancel();
        scheduledAt = null;
    }

    /** When the single timer is set for; null when none. */
    public synchronized Long scheduledAt() {
        return scheduledAt;
    }

    // ---------- the mirror and the device report ----------

    private final Map<String, JsonObject> mirrored = new LinkedHashMap<String, JsonObject>();

    private void mirror(String surface, Map<String, Relex.Verdict> verdicts) {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Relex.Verdict> en : verdicts.entrySet()) o.add(en.getKey(), toJson(en.getValue()));
        if (o.equals(mirrored.get(surface))) return;
        mirrored.put(surface, o);
        JsonObject file = Util.parseObject(files.read(mirrorPath));
        if (file == null) file = new JsonObject();
        file.add(surface, o);
        files.write(mirrorPath, Util.toBytes(file));
    }

    /** The verdicts last mirrored for {@code surface} (also across a restart): the first frame's composition. */
    public synchronized Map<String, Relex.Verdict> lastVerdicts(String surface) {
        Map<String, Relex.Verdict> out = new LinkedHashMap<String, Relex.Verdict>();
        JsonObject file = Util.parseObject(files.read(mirrorPath));
        JsonElement s = file != null ? file.get(surface) : null;
        if (s == null || !s.isJsonObject()) return out;
        for (Map.Entry<String, JsonElement> en : s.getAsJsonObject().entrySet()) {
            if (en.getValue().isJsonObject()) out.put(en.getKey(), fromJson(en.getValue().getAsJsonObject()));
        }
        return out;
    }

    public static JsonObject toJson(Relex.Verdict v) {
        JsonObject o = new JsonObject();
        o.addProperty("show", v.show);
        o.addProperty("by", v.by);
        o.addProperty("rule", v.rule);
        o.addProperty("face", v.face);
        o.addProperty("priority", v.priority);
        o.addProperty("size", v.size);
        o.addProperty("reason", v.reason);
        o.addProperty("until", v.until);
        o.addProperty("reason_until", v.reasonUntil);
        if (v.less > 0) o.addProperty("less", v.less);
        if (v.error != null) o.addProperty("error", v.error);
        return o;
    }

    static Relex.Verdict fromJson(JsonObject o) {
        Relex.Verdict v = new Relex.Verdict();
        v.show = Util.bool(o, "show", true);
        v.by = Util.str(o, "by");
        v.rule = Util.str(o, "rule");
        v.face = Util.str(o, "face");
        v.priority = (int) Util.num(o, "priority", 50);
        v.size = Util.str(o, "size");
        v.reason = Util.str(o, "reason");
        long u = Util.num(o, "until", -1), ru = Util.num(o, "reason_until", -1);
        v.until = u >= 0 ? Long.valueOf(u) : null;
        v.reasonUntil = ru >= 0 ? Long.valueOf(ru) : null;
        v.less = (int) Util.num(o, "less", 0);
        v.error = Util.str(o, "error");
        return v;
    }

    /**
     * {@code PUT /v1/relevance/device} (SPEC.md §7; the host debounces it 5 s): {@code {device: {id, name, form, platform,
     * tz}, engine: {ir, version}, verdicts: {"<target>": {show, by, rule, priority, size, reason, until, error}}, pins,
     * shown_now, counters}} ({@code counters} only when due: call {@link RelevanceStore#countersFlushed} after the PUT
     * succeeds). A target evaluated on both surfaces reports its Apps verdict.
     */
    public synchronized JsonObject deviceReport(String deviceName) {
        JsonObject o = new JsonObject();
        JsonObject device = new JsonObject();
        device.addProperty("id", deviceId);
        if (deviceName != null) device.addProperty("name", deviceName);
        device.addProperty("form", form);
        device.addProperty("platform", "android");
        device.addProperty("tz", zone.getID());
        o.add("device", device);
        JsonObject engine = new JsonObject();
        engine.addProperty("ir", Relex.IR_VERSION);
        engine.addProperty("version", ENGINE_VERSION);
        o.add("engine", engine);
        JsonObject verdicts = new JsonObject();
        for (String surface : new String[]{"apps", "hub"}) {
            JsonObject m = mirrored.get(surface);
            if (m == null) continue;
            for (Map.Entry<String, JsonElement> en : m.entrySet()) {
                if (verdicts.has(en.getKey()) || !en.getValue().isJsonObject()) continue;
                JsonObject src = en.getValue().getAsJsonObject(), v = new JsonObject();
                for (String f : new String[]{"show", "by", "rule", "priority", "size", "reason", "until", "error"}) if (src.has(f)) v.add(f, src.get(f));
                verdicts.add(en.getKey(), v);
            }
        }
        o.add("verdicts", verdicts);
        long now = clock.wallMs();
        o.add("pins", person.reportPins());
        o.add("shown_now", person.reportShownNow(now));
        if (store.countersDue()) o.add("counters", store.countersReport());
        return o;
    }

    /** Why specs fail open on this device (for the debug state and the report's {@code error} fields). */
    public synchronized List<String> errors() {
        List<String> out = new ArrayList<String>();
        for (Map.Entry<String, RelevanceSpec.Lock> en : locks.entrySet()) {
            RelevanceSpec.Lock lock = en.getValue();
            if (lock.error != null) out.add("app:" + en.getKey() + ": " + lock.error);
            for (Map.Entry<String, RelevanceSpec> w : lock.widgets.entrySet()) {
                if (w.getValue().error != null) out.add("widget:" + en.getKey() + "/" + w.getKey() + ": " + w.getValue().error);
            }
        }
        for (Map.Entry<String, HubSpec> en : hubSpecs.entrySet()) {
            if (en.getValue().spec != null && en.getValue().spec.error != null) out.add("hub:" + en.getKey() + ": " + en.getValue().spec.error);
        }
        return out;
    }

    /** The targets last asked for on {@code surface}. */
    public synchronized List<Target> watched(String surface) {
        List<Target> l = watched.get(surface);
        return l != null ? Collections.unmodifiableList(new ArrayList<Target>(l)) : Collections.<Target>emptyList();
    }
}
