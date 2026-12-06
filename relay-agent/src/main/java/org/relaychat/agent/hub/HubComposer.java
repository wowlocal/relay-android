package org.relaychat.agent.hub;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.relevance.RelevanceCompose;
import org.relaychat.agent.relevance.Relex;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Hub panel's arrangement when relevance is on (relevance design §2.6, P4): the store's widgets, the person's
 * per-device layout ({@link HubLayout}: manual order, sizes, the Smart Hub switch, the tiles shown at the last open)
 * and pins ({@code hub} surface), and the engine's verdicts and active scenes go to the pure
 * {@link RelevanceCompose#hub}: pins first in the person's order, then the visible widgets by priority into the slot
 * budget (6 half-row units on a phone, 8 on a tablet), the rest behind "N more", the hidden ones with their reasons.
 * Muted and expired widgets never take part. A Hub with no specs at all composes as the nav design's static Hub (no
 * stickiness, so new widgets stay on top). Pure: the engine is asked by the caller, on a lane.
 */
public final class HubComposer {
    private HubComposer() {
    }

    /** The relevance target of a Hub widget ({@code hub:<bot>.<slug>}, SPEC §7). */
    public static String target(HubWidget w) {
        return "hub:" + w.bot + "." + w.slug;
    }

    public static final class Input {
        /** The store's widgets (muted and expired ones are left out here). */
        public List<HubWidget> widgets = Collections.emptyList();
        public long nowMs;
        /** The person's pins on the Hub (targets), in order. */
        public List<String> pins = Collections.emptyList();
        public HubLayout layout;
        public boolean tablet;
        /** target → verdict (surface {@code hub}); a widget without one is a candidate at priority 50. */
        public Map<String, Relex.Verdict> verdicts = Collections.emptyMap();
        /** bot → its active scene. */
        public Map<String, RelevanceCompose.ActiveScene> scenes = Collections.emptyMap();
    }

    public static final class Entry {
        public final HubWidget widget;
        public final String target;
        public final String size;
        /** {@code pinned}, {@code smart}, {@code manual} (Smart Hub off) or {@code more}. */
        public final String section;
        public final int priority;
        public final String reason;
        /** Not shown at the last open (the arrival dot). */
        public final boolean entered;
        public final boolean stale;

        Entry(HubWidget widget, String target, String size, String section, int priority, String reason, boolean entered, boolean stale) {
            this.widget = widget;
            this.target = target;
            this.size = size;
            this.section = section;
            this.priority = priority;
            this.reason = reason;
            this.entered = entered;
            this.stale = stale;
        }

        public boolean pinned() {
            return "pinned".equals(section);
        }
    }

    public static final class Hidden {
        public final HubWidget widget;
        public final String target;
        public final String reason;
        public final Long until;
        public final String by;

        Hidden(HubWidget widget, String target, String reason, Long until, String by) {
            this.widget = widget;
            this.target = target;
            this.reason = reason;
            this.until = until;
            this.by = by;
        }
    }

    public static final class Plan {
        public final List<Entry> tiles;
        public final List<Entry> more;
        public final List<Hidden> hidden;
        public final int units;
        public final boolean smart;
        /** The hint: bots of the first three tiles, the arrival dot, the label of a priority 90+ tile (null: none). */
        public final List<String> hintBots;
        public final boolean hintDot;
        public final String hintLabel;
        /** bot → the active scene's name (only bots with a scene that lists slots). */
        public final Map<String, String> scenes;
        public final long at;

        Plan(List<Entry> tiles, List<Entry> more, List<Hidden> hidden, int units, boolean smart, List<String> hintBots,
             boolean hintDot, String hintLabel, Map<String, String> scenes, long at) {
            this.tiles = Collections.unmodifiableList(tiles);
            this.more = Collections.unmodifiableList(more);
            this.hidden = Collections.unmodifiableList(hidden);
            this.units = units;
            this.smart = smart;
            this.hintBots = Collections.unmodifiableList(hintBots);
            this.hintDot = hintDot;
            this.hintLabel = hintLabel;
            this.scenes = Collections.unmodifiableMap(scenes);
            this.at = at;
        }

        /** Nothing to show: no pull, no hint. */
        public boolean empty() {
            return tiles.isEmpty() && more.isEmpty();
        }

        /** The targets shown (for the next open's stickiness). */
        public List<String> shownTargets() {
            List<String> out = new ArrayList<String>();
            for (Entry e : tiles) out.add(e.target);
            return out;
        }

        public Entry entry(String widgetId) {
            for (Entry e : tiles) if (e.widget.id.equals(widgetId)) return e;
            for (Entry e : more) if (e.widget.id.equals(widgetId)) return e;
            return null;
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.add("tiles", entries(tiles));
            o.add("more", entries(more));
            JsonArray h = new JsonArray();
            for (Hidden x : hidden) {
                JsonObject j = new JsonObject();
                j.addProperty("id", x.widget.id);
                j.addProperty("target", x.target);
                j.addProperty("reason", x.reason);
                if (x.until != null) j.addProperty("until", x.until);
                j.addProperty("by", x.by);
                h.add(j);
            }
            o.add("hidden", h);
            o.addProperty("units", units);
            o.addProperty("smart", smart);
            JsonObject hint = new JsonObject();
            JsonArray bots = new JsonArray();
            for (String b : hintBots) bots.add(b);
            hint.add("bots", bots);
            hint.addProperty("dot", hintDot);
            if (hintLabel != null) hint.addProperty("label", hintLabel);
            o.add("hint", hint);
            JsonObject sc = new JsonObject();
            for (Map.Entry<String, String> en : scenes.entrySet()) sc.addProperty(en.getKey(), en.getValue());
            o.add("scenes", sc);
            o.addProperty("at", at);
            return o;
        }

        private static JsonArray entries(List<Entry> list) {
            JsonArray a = new JsonArray();
            for (Entry e : list) {
                JsonObject j = new JsonObject();
                j.addProperty("id", e.widget.id);
                j.addProperty("target", e.target);
                j.addProperty("size", e.size);
                j.addProperty("section", e.section);
                j.addProperty("priority", e.priority);
                if (e.reason != null) j.addProperty("reason", e.reason);
                j.addProperty("entered", e.entered);
                j.addProperty("stale", e.stale);
                a.add(j);
            }
            return a;
        }
    }

    /** Whether any widget carries a relevance spec (a Hub without specs composes as the static Hub). */
    static boolean anySpec(List<HubWidget> widgets, Map<String, Relex.Verdict> verdicts) {
        for (HubWidget w : widgets) {
            Relex.Verdict v = verdicts.get(target(w));
            if (v != null && v.by != null && !"none".equals(v.by)) return true;
        }
        return false;
    }

    public static Plan compose(Input in) {
        HubLayout layout = in.layout;
        List<HubWidget> live = new ArrayList<HubWidget>();
        for (HubWidget w : in.widgets) {
            if (!w.muted && !w.expired(in.nowMs)) live.add(w);
        }
        // The person's manual order: today's static arrangement (new on top, moved ones, the rest by newest).
        List<HubWidget> ordered = new ArrayList<HubWidget>();
        if (layout != null) {
            for (HubLayout.Tile t : layout.arrange(live, in.nowMs, WidgetRelevance.DEFAULT)) ordered.add(t.widget);
        } else {
            ordered.addAll(live);
        }
        Map<String, HubWidget> byTarget = new LinkedHashMap<String, HubWidget>();
        List<RelevanceCompose.HubItem> items = new ArrayList<RelevanceCompose.HubItem>();
        for (HubWidget w : ordered) {
            String t = target(w);
            byTarget.put(t, w);
            String personSize = layout != null ? layout.sizeOverride(w.id) : null;
            if (personSize != null && !w.allowsSize(personSize)) personSize = null;
            items.add(new RelevanceCompose.HubItem(t, w.bot, w.slug, w.sizes, w.size, personSize, in.pins.contains(t), null));
        }
        RelevanceCompose.HubOptions o = new RelevanceCompose.HubOptions();
        o.capacity = in.tablet ? RelevanceCompose.CAPACITY_TABLET : RelevanceCompose.CAPACITY_PHONE;
        o.smart = layout == null || layout.smart();
        o.previous = layout != null ? layout.lastShown() : Collections.<String>emptyList();
        o.pinOrder = in.pins;
        o.scenes = in.scenes != null ? in.scenes : Collections.<String, RelevanceCompose.ActiveScene>emptyMap();
        Map<String, Relex.Verdict> verdicts = in.verdicts != null ? in.verdicts : Collections.<String, Relex.Verdict>emptyMap();
        if (!anySpec(live, verdicts) && o.scenes.isEmpty()) o.sticky = 0; // the static Hub: new widgets stay on top
        RelevanceCompose.HubResult r = RelevanceCompose.hub(items, verdicts, o);
        List<Entry> tiles = new ArrayList<Entry>(), more = new ArrayList<Entry>();
        for (RelevanceCompose.HubTile t : r.tiles) tiles.add(entry(byTarget, t, in.nowMs));
        for (RelevanceCompose.HubTile t : r.more) more.add(entry(byTarget, t, in.nowMs));
        List<Hidden> hidden = new ArrayList<Hidden>();
        for (RelevanceCompose.Hidden h : r.hidden) {
            HubWidget w = byTarget.get(h.key);
            if (w != null) hidden.add(new Hidden(w, h.key, h.reason, h.until, h.by));
        }
        Map<String, String> sceneNames = new HashMap<String, String>();
        for (Map.Entry<String, RelevanceCompose.ActiveScene> en : o.scenes.entrySet()) {
            if (en.getValue().slots != null) sceneNames.put(en.getKey(), en.getValue().name);
        }
        return new Plan(tiles, more, hidden, r.units, o.smart, r.hint.bots, r.hint.dot, r.hint.label, sceneNames, in.nowMs);
    }

    private static Entry entry(Map<String, HubWidget> byTarget, RelevanceCompose.HubTile t, long now) {
        HubWidget w = byTarget.get(t.id);
        return new Entry(w, t.id, t.size, t.section, t.priority, t.reason, t.entered, w != null && w.stale(now));
    }
}
