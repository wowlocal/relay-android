package org.relaychat.agent.relevance;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pure composition (relevance design §2.4–§2.6): verdicts and the person's choices into what a surface shows. Nothing
 * here keeps state; the caller passes the stored layout (never rewritten), the verdicts, and for the Hub the tiles
 * shown at the last open (stickiness).
 *
 * <ul>
 *   <li>{@link #groups}: among the visible widgets of one bot sharing a group id, only {@code max} stay.</li>
 *   <li>{@link #scenes}: a bot's active Hub scene arranges that bot's Hub widgets.</li>
 *   <li>{@link #apps}: the Apps grid keeps its order; hidden tiles leave for "Hidden for now"; at most two (four on a
 *       tablet) promoted tiles go to the front; demoted ones to the end.</li>
 *   <li>{@link #hub}: pins first in the person's order, then visible widgets by priority into a slot budget, the rest
 *       behind "more"; the hint.</li>
 * </ul>
 * Ordering uses the priority rounded down to a multiple of 5 ({@link #band}). A target without a verdict is shown at
 * priority 50 (no spec); a verdict {@code by: "error"} is shown (fail open).
 */
public final class RelevanceCompose {
    private RelevanceCompose() {}

    /** Promoted at or above, demoted at or below (design §2.2). */
    public static final int PROMOTED = 70, DEMOTED = 30;
    /** A Hub widget at or above this breaks through a scene and carries the hint's label. */
    public static final int URGENT = 90;
    /** Hub slot units: s = 1, m = 2, l = 4 (half rows). */
    public static final int CAPACITY_PHONE = 6, CAPACITY_TABLET = 8, CAPACITY_COMPACT = 4, CAPACITY_LARGE = 10;
    public static final int STICKY = 10;
    static final String[] SIZES_DESC = {"l", "m", "s"};

    /** The priority used for ordering: rounded down to a multiple of 5. */
    public static int band(int priority) {
        return priority - ((priority % 5) + 5) % 5;
    }

    public static int units(String size) {
        return "l".equals(size) ? 4 : "m".equals(size) ? 2 : 1;
    }

    static Relex.Verdict of(Map<String, Relex.Verdict> verdicts, String key) {
        Relex.Verdict v = verdicts != null ? verdicts.get(key) : null;
        return v != null ? v : Relex.none();
    }

    // ---------- groups ----------

    /** One widget's group membership. */
    public static final class GroupMember {
        public final String key;
        public final String bot;
        public final RelevanceSpec.Group group;
        /** For the losers' reason "After: <name>". */
        public final String name;
        public final boolean pinned;

        public GroupMember(String key, String bot, RelevanceSpec.Group group, String name, boolean pinned) {
            this.key = key;
            this.bot = bot;
            this.group = group;
            this.name = name;
            this.pinned = pinned;
        }
    }

    /**
     * Design §2.3 {@code group}: among the visible, unpinned members of one bot's group, the {@code max} with the lowest
     * {@code order} ({@code pick: first}) or the highest priority ({@code pick: best}, ties by order) stay; the others are
     * hidden, {@code by: "group"}, "After: <the winner's name>". A pinned member always shows and takes no place.
     * Returns a new map (verdicts of non-members unchanged, members' copied).
     */
    public static Map<String, Relex.Verdict> groups(List<GroupMember> members, Map<String, Relex.Verdict> verdicts) {
        Map<String, Relex.Verdict> out = new LinkedHashMap<String, Relex.Verdict>(verdicts);
        Map<String, List<GroupMember>> byGroup = new LinkedHashMap<String, List<GroupMember>>();
        for (GroupMember m : members) {
            if (m.group == null) continue;
            String k = m.bot + "\u0000" + m.group.id;
            List<GroupMember> l = byGroup.get(k);
            if (l == null) byGroup.put(k, l = new ArrayList<GroupMember>());
            l.add(m);
        }
        for (List<GroupMember> l : byGroup.values()) {
            final Map<String, Relex.Verdict> vs = out;
            List<GroupMember> visible = new ArrayList<GroupMember>();
            for (GroupMember m : l) if (!m.pinned && of(vs, m.key).show) visible.add(m);
            final boolean best = "best".equals(l.get(0).group.pick);
            Collections.sort(visible, new Comparator<GroupMember>() {
                @Override
                public int compare(GroupMember a, GroupMember b) {
                    if (best) {
                        int c = Integer.compare(of(vs, b.key).priority, of(vs, a.key).priority);
                        if (c != 0) return c;
                    }
                    int c = Double.compare(a.group.order, b.group.order);
                    return c != 0 ? c : a.key.compareTo(b.key);
                }
            });
            int max = l.get(0).group.max;
            if (visible.size() <= max) continue;
            String winner = visible.get(0).name != null ? visible.get(0).name : visible.get(0).key;
            for (int i = max; i < visible.size(); i++) {
                Relex.Verdict v = of(out, visible.get(i).key).copy();
                v.show = false;
                v.by = "group";
                v.reason = "After: " + winner;
                out.put(visible.get(i).key, v);
            }
        }
        return out;
    }

    // ---------- Hub scenes ----------

    /** A bot's active scene (the engine evaluated its {@code when}). */
    public static final class ActiveScene {
        public final String bot;
        public final String id;
        public final String name;
        public final int priority;
        /** Null: "all" (the bot's widgets compose as without scenes). */
        public final List<RelevanceSpec.Scenes.Slot> slots;
        /** When the active scene can next change; null: only an input. */
        public final Long until;

        public ActiveScene(String bot, String id, String name, int priority, List<RelevanceSpec.Scenes.Slot> slots, Long until) {
            this.bot = bot;
            this.id = id;
            this.name = name;
            this.priority = priority;
            this.slots = slots;
            this.until = until;
        }
    }

    /**
     * Design §2.6 scenes over Hub items. For a bot with an active scene that lists slots: its widgets in the slots are
     * candidates at the slot's size (when declared) with the slot's priority, else the scene's (a widget's own 90 or
     * more stays); its other widgets are hidden, {@code by: "scene"}, "Not part of <name>", unless their own priority
     * is 90 or more. A widget's own hide wins. Pinned items are untouched. Returns new verdicts and each in-scene
     * widget's slot index ({@code sceneOrder}, the tie-break that keeps the scene's order).
     */
    public static Map<String, Relex.Verdict> scenes(List<HubItem> items, Map<String, Relex.Verdict> verdicts,
                                                     Map<String, ActiveScene> active, Map<String, Integer> sceneOrder) {
        Map<String, Relex.Verdict> out = new LinkedHashMap<String, Relex.Verdict>(verdicts);
        if (active == null) return out;
        for (HubItem it : items) {
            ActiveScene sc = active.get(it.bot);
            if (sc == null || sc.slots == null || it.pinned) continue;
            Relex.Verdict own = of(out, it.id);
            int at = -1;
            for (int i = 0; i < sc.slots.size(); i++) if (sc.slots.get(i).widget.equals(it.slug != null ? it.slug : it.id)) at = i;
            Relex.Verdict v = own.copy();
            if (at < 0) {
                if (own.show && own.priority >= URGENT) continue; // breaks through
                if (!own.show) continue; // already hidden by its own rule
                v.show = false;
                v.by = "scene";
                v.reason = "Not part of " + sc.name;
                v.until = min(own.until, sc.until);
            } else {
                if (!own.show) continue; // its own hide wins
                RelevanceSpec.Scenes.Slot slot = sc.slots.get(at);
                int p = slot.priority != null ? slot.priority : sc.priority;
                v.priority = own.priority >= URGENT ? Math.max(own.priority, p) : p;
                if (slot.size != null && it.sizes.contains(slot.size)) v.size = slot.size;
                v.by = "scene";
                v.until = min(own.until, sc.until);
                if (sceneOrder != null) sceneOrder.put(it.id, at);
            }
            out.put(it.id, v);
        }
        return out;
    }

    static Long min(Long a, Long b) {
        if (a == null) return b;
        if (b == null) return a;
        return Math.min(a, b);
    }

    // ---------- the Apps tab ----------

    /** One item of the stored layout, in order. */
    public static final class AppsItem {
        public final String key;
        /** The layout's size; null for an icon. */
        public final String size;
        /** The widget's declared sizes (empty for an icon). */
        public final List<String> sizes;
        /** The person's Size choice on this device; null when none. */
        public final String personSize;
        /** Always Show on this device. */
        public final boolean pinned;
        /** The bot's layout lists it under {@code hidden} (a pin overrides it). */
        public final boolean layoutHidden;
        /** The Browser: always first, untouched. */
        public final boolean fixed;

        public AppsItem(String key, String size, List<String> sizes, String personSize, boolean pinned, boolean layoutHidden, boolean fixed) {
            this.key = key;
            this.size = size;
            this.sizes = sizes != null ? sizes : Collections.<String>emptyList();
            this.personSize = personSize;
            this.pinned = pinned;
            this.layoutHidden = layoutHidden;
            this.fixed = fixed;
        }

        public static AppsItem of(String key, String size, List<String> sizes) {
            return new AppsItem(key, size, sizes, null, false, false, false);
        }
    }

    public static final class AppsTile {
        public final String key;
        public final String size;
        public final int priority;
        public final String reason;
        public final boolean pinned, promoted, demoted;

        AppsTile(String key, String size, int priority, String reason, boolean pinned, boolean promoted, boolean demoted) {
            this.key = key;
            this.size = size;
            this.priority = priority;
            this.reason = reason;
            this.pinned = pinned;
            this.promoted = promoted;
            this.demoted = demoted;
        }

        @Override
        public String toString() {
            return key + (size != null ? ":" + size : "") + (pinned ? "*" : "") + (promoted ? "^" : "") + (demoted ? "_" : "");
        }
    }

    /** A row of "Hidden for now". */
    public static final class Hidden {
        public final String key;
        public final String reason;
        /** When it can return (from the verdict); null: only an event brings it back. */
        public final Long until;
        public final String by;

        Hidden(String key, String reason, Long until, String by) {
            this.key = key;
            this.reason = reason;
            this.until = until;
            this.by = by;
        }
    }

    public static final class AppsResult {
        public final List<AppsTile> tiles;
        public final List<Hidden> hidden;

        AppsResult(List<AppsTile> tiles, List<Hidden> hidden) {
            this.tiles = Collections.unmodifiableList(tiles);
            this.hidden = Collections.unmodifiableList(hidden);
        }

        public List<String> keys() {
            List<String> out = new ArrayList<String>();
            for (AppsTile t : tiles) out.add(t.key);
            return out;
        }
    }

    /**
     * Design §2.5. {@code promote}: 2 on a phone, 4 on a tablet; {@code suggestionsOnTop} false ("Suggestions on top"
     * off): rules only hide and resize. A pinned tile is never hidden (not even by the layout's {@code hidden}), never
     * moved, and keeps the person's (else the layout's) size. Other sizes: the person's, else the verdict's when the
     * widget declares it, else the layout's.
     */
    public static AppsResult apps(List<AppsItem> items, Map<String, Relex.Verdict> verdicts, int promote, boolean suggestionsOnTop) {
        final Map<String, Integer> index = new HashMap<String, Integer>();
        for (int i = 0; i < items.size(); i++) index.put(items.get(i).key, i);
        List<AppsTile> body = new ArrayList<AppsTile>(), demoted = new ArrayList<AppsTile>(), promotedAll = new ArrayList<AppsTile>();
        List<Hidden> hidden = new ArrayList<Hidden>();
        final Map<String, Integer> bands = new HashMap<String, Integer>();
        for (AppsItem it : items) {
            Relex.Verdict v = of(verdicts, it.key);
            if (it.fixed) {
                body.add(new AppsTile(it.key, it.size, v.priority, null, false, false, false));
                continue;
            }
            if (it.pinned) {
                body.add(new AppsTile(it.key, it.personSize != null ? it.personSize : it.size, v.priority, v.reason, true, false, false));
                continue;
            }
            if (it.layoutHidden) continue;
            if (!v.show) {
                hidden.add(new Hidden(it.key, v.reason, v.until, v.by));
                continue;
            }
            String size = it.personSize != null ? it.personSize : v.size != null && it.sizes.contains(v.size) ? v.size : it.size;
            boolean promo = suggestionsOnTop && v.priority >= PROMOTED && v.less < 2;
            boolean demo = suggestionsOnTop && v.priority <= DEMOTED;
            bands.put(it.key, band(v.priority));
            if (promo) promotedAll.add(new AppsTile(it.key, size, v.priority, v.reason, false, true, false));
            else if (demo) demoted.add(new AppsTile(it.key, size, v.priority, v.reason, false, false, true));
            else body.add(new AppsTile(it.key, size, v.priority, v.reason, false, false, false));
        }
        Collections.sort(promotedAll, new Comparator<AppsTile>() {
            @Override
            public int compare(AppsTile a, AppsTile b) {
                int c = Integer.compare(bands.get(b.key), bands.get(a.key));
                return c != 0 ? c : Integer.compare(index.get(a.key), index.get(b.key));
            }
        });
        List<AppsTile> promoted = new ArrayList<AppsTile>(promotedAll.subList(0, Math.min(Math.max(0, promote), promotedAll.size())));
        // Promoted tiles that found no place at the front stay where the layout has them.
        for (int i = promoted.size(); i < promotedAll.size(); i++) {
            AppsTile t = promotedAll.get(i);
            body.add(new AppsTile(t.key, t.size, t.priority, t.reason, false, false, false));
        }
        Comparator<AppsTile> stored = new Comparator<AppsTile>() {
            @Override
            public int compare(AppsTile a, AppsTile b) {
                return Integer.compare(index.get(a.key), index.get(b.key));
            }
        };
        Collections.sort(body, stored);
        int lead = 0;
        while (lead < body.size() && (body.get(lead).pinned || isFixed(items, index, body.get(lead).key))) lead++;
        List<AppsTile> tiles = new ArrayList<AppsTile>(body.subList(0, lead));
        tiles.addAll(promoted);
        tiles.addAll(body.subList(lead, body.size()));
        tiles.addAll(demoted);
        return new AppsResult(tiles, hidden);
    }

    private static boolean isFixed(List<AppsItem> items, Map<String, Integer> index, String key) {
        return items.get(index.get(key)).fixed;
    }

    // ---------- the Hub ----------

    /** One Hub widget, in the person's manual order. */
    public static final class HubItem {
        public final String id;
        public final String bot;
        /** The bot's name for the widget in its scenes; null: {@link #id}. */
        public final String slug;
        /** Declared sizes. */
        public final List<String> sizes;
        /** The bot's size. */
        public final String size;
        /** The person's size; null when none. */
        public final String personSize;
        public final boolean pinned;
        /** {@code top}, {@code bottom} or null: the tie-break among equal priorities. */
        public final String position;
        /**
         * New to the person: the bot created it or changed its content since they last saw it (SPEC.md §4 "Hub
         * composition: new cards"): placed right after the pins whatever its rank, even past the budget.
         */
        public final boolean fresh;

        public HubItem(String id, String bot, String slug, List<String> sizes, String size, String personSize, boolean pinned, String position) {
            this(id, bot, slug, sizes, size, personSize, pinned, position, false);
        }

        public HubItem(String id, String bot, String slug, List<String> sizes, String size, String personSize, boolean pinned, String position, boolean fresh) {
            this.id = id;
            this.bot = bot;
            this.slug = slug;
            this.sizes = sizes != null && !sizes.isEmpty() ? sizes : Collections.singletonList(size != null ? size : "s");
            this.size = size != null ? size : "s";
            this.personSize = personSize;
            this.pinned = pinned;
            this.position = position;
            this.fresh = fresh;
        }

        public static HubItem of(String id, String bot, List<String> sizes, String size) {
            return new HubItem(id, bot, null, sizes, size, null, false, null);
        }

        public HubItem pinned(boolean p) {
            return new HubItem(id, bot, slug, sizes, size, personSize, p, position, fresh);
        }

        public HubItem fresh(boolean f) {
            return new HubItem(id, bot, slug, sizes, size, personSize, pinned, position, f);
        }
    }

    public static final class HubOptions {
        public int capacity = CAPACITY_PHONE;
        /** Smart Hub on (default). Off: every widget in the person's order; nothing hidden or resized by rules. */
        public boolean smart = true;
        /** The half-row back-fill (on; off only to see the plain priority order, as the shared vectors' before_backfill). */
        public boolean backfill = true;
        /** The ids shown at the last open (stickiness, the hint's dot). */
        public List<String> previous = Collections.emptyList();
        public int sticky = STICKY;
        /** The pinned ids in the person's order (the Edit sheet's Pinned list); items flagged pinned but absent go after. */
        public List<String> pinOrder = Collections.emptyList();
        /** bot → its active scene. */
        public Map<String, ActiveScene> scenes = Collections.emptyMap();
    }

    public static final class HubTile {
        public final String id;
        public final String bot;
        public final String size;
        /** {@code pinned}, {@code smart}, {@code manual} (Smart Hub off) or {@code more}. */
        public final String section;
        public final int priority;
        public final String reason;
        /** Not shown at the last open: the arrival dot. */
        public final boolean entered;

        HubTile(String id, String bot, String size, String section, int priority, String reason, boolean entered) {
            this.id = id;
            this.bot = bot;
            this.size = size;
            this.section = section;
            this.priority = priority;
            this.reason = reason;
            this.entered = entered;
        }

        @Override
        public String toString() {
            return id + ":" + size + ("pinned".equals(section) ? "*" : "") + "(" + priority + ")";
        }
    }

    /** The chat list title's hint (design §2.6). */
    public static final class Hint {
        /** The bots of the first three visible tiles, without repeats. */
        public final List<String> bots;
        /** A tile entered the visible set since the last open. */
        public final boolean dot;
        /** The reason of the most urgent visible tile with priority 90 or more; null when none. */
        public final String label;

        Hint(List<String> bots, boolean dot, String label) {
            this.bots = Collections.unmodifiableList(bots);
            this.dot = dot;
            this.label = label;
        }
    }

    public static final class HubResult {
        public final List<HubTile> tiles;
        public final List<HubTile> more;
        public final List<Hidden> hidden;
        public final int units;
        public final Hint hint;

        HubResult(List<HubTile> tiles, List<HubTile> more, List<Hidden> hidden, int units, Hint hint) {
            this.tiles = Collections.unmodifiableList(tiles);
            this.more = Collections.unmodifiableList(more);
            this.hidden = Collections.unmodifiableList(hidden);
            this.units = units;
            this.hint = hint;
        }

        public List<String> ids() {
            List<String> out = new ArrayList<String>();
            for (HubTile t : tiles) out.add(t.id);
            return out;
        }

        /** Nothing visible: no pull and no hint (a deep pull shows "Nothing right now · N hidden"). */
        public boolean empty() {
            return tiles.isEmpty() && more.isEmpty();
        }
    }

    /**
     * Design §2.6. Pins first (person's order and size, never squeezed out: the budget grows for them), then the
     * visible candidates by banded priority (+{@code sticky} for those shown at the last open; ties: the bot's position
     * top before bottom, the scene's slot order, the manual order, the id) into the remaining units; one that does not
     * fit at its size tries its smaller declared sizes, then goes to "more". Scenes apply first.
     */
    public static HubResult hub(List<HubItem> items, Map<String, Relex.Verdict> verdicts, HubOptions o) {
        if (o == null) o = new HubOptions();
        List<HubTile> tiles = new ArrayList<HubTile>(), more = new ArrayList<HubTile>();
        List<Hidden> hidden = new ArrayList<Hidden>();
        if (!o.smart) {
            // Smart Hub off is ranking off, not rules off (SPEC.md §4, "Smart Hub off"): the person's order and sizes,
            // no budget, scenes or back-fill; a hide verdict (the bot's rule, its group, the person's Hide for Now)
            // still hides (owner report 2026-12-21: a rain card with otherwise: hide over data.now == 0 showed).
            int used = 0;
            for (HubItem it : items) {
                Relex.Verdict v = verdicts != null ? verdicts.get(it.id) : null;
                if (v != null && !v.show) {
                    hidden.add(new Hidden(it.id, v.reason, v.until, v.by));
                    continue;
                }
                String size = it.personSize != null ? it.personSize : it.size;
                tiles.add(new HubTile(it.id, it.bot, size, "manual", 50, null, !o.previous.contains(it.id)));
                used += units(size);
            }
            return new HubResult(tiles, more, hidden, used, hint(tiles, o));
        }
        final Map<String, Integer> sceneOrder = new HashMap<String, Integer>();
        final Map<String, Relex.Verdict> vs = scenes(items, verdicts, o.scenes, sceneOrder);
        int used = 0;
        List<HubItem> pinned = new ArrayList<HubItem>();
        for (HubItem it : items) if (it.pinned) pinned.add(it);
        final List<String> pinOrder = o.pinOrder;
        final List<HubItem> itemsF = items;
        Collections.sort(pinned, new Comparator<HubItem>() {
            @Override
            public int compare(HubItem a, HubItem b) {
                int ia = pinOrder.indexOf(a.id), ib = pinOrder.indexOf(b.id);
                if (ia < 0) ia = Integer.MAX_VALUE;
                if (ib < 0) ib = Integer.MAX_VALUE;
                return ia != ib ? Integer.compare(ia, ib) : Integer.compare(itemsF.indexOf(a), itemsF.indexOf(b));
            }
        });
        for (HubItem it : pinned) {
            Relex.Verdict v = of(vs, it.id);
            String size = it.personSize != null ? it.personSize : it.size;
            tiles.add(new HubTile(it.id, it.bot, size, "pinned", v.priority, v.reason, !o.previous.contains(it.id)));
            used += units(size);
        }
        final class Cand {
            final HubItem it;
            final Relex.Verdict v;
            final int rank, idx;

            Cand(HubItem it, Relex.Verdict v, int rank, int idx) {
                this.it = it;
                this.v = v;
                this.rank = rank;
                this.idx = idx;
            }
        }
        List<Cand> cands = new ArrayList<Cand>();
        int idx = 0;
        for (HubItem it : items) {
            if (it.pinned) continue;
            Relex.Verdict v = of(vs, it.id);
            if (!v.show) {
                hidden.add(new Hidden(it.id, v.reason, v.until, v.by));
                continue;
            }
            int bonus = o.previous.contains(it.id) ? o.sticky : 0;
            cands.add(new Cand(it, v, band(v.priority) + bonus, idx++));
        }
        Collections.sort(cands, new Comparator<Cand>() {
            @Override
            public int compare(Cand a, Cand b) {
                // New cards first, whatever their rank (SPEC.md §4 "Hub composition: new cards").
                if (a.it.fresh != b.it.fresh) return a.it.fresh ? -1 : 1;
                int c = Integer.compare(b.rank, a.rank);
                if (c != 0) return c;
                c = Integer.compare(pos(a.it.position), pos(b.it.position));
                if (c != 0) return c;
                Integer sa = sceneOrder.get(a.it.id), sb = sceneOrder.get(b.it.id);
                if (sa != null && sb != null && a.it.bot.equals(b.it.bot)) {
                    c = Integer.compare(sa, sb);
                    if (c != 0) return c;
                }
                c = Integer.compare(a.idx, b.idx);
                return c != 0 ? c : a.it.id.compareTo(b.it.id);
            }
        });
        for (Cand c : cands) {
            String want = c.it.personSize != null ? c.it.personSize
                    : c.v.size != null && c.it.sizes.contains(c.v.size) ? c.v.size : c.it.size;
            List<String> options = new ArrayList<String>();
            if (c.it.personSize != null) {
                options.add(want);
            } else {
                boolean from = false;
                for (String s : SIZES_DESC) {
                    if (s.equals(want)) from = true;
                    if (from && c.it.sizes.contains(s)) options.add(s);
                }
                if (options.isEmpty()) options.add(want);
            }
            String fit = null;
            for (String s : options) {
                if (used + units(s) <= o.capacity) {
                    fit = s;
                    break;
                }
            }
            boolean entered = !o.previous.contains(c.it.id);
            if (fit == null && c.it.fresh) fit = options.get(options.size() - 1); // a new card shows past the budget
            if (fit != null) {
                tiles.add(new HubTile(c.it.id, c.it.bot, fit, "smart", c.v.priority, c.v.reason, entered));
                used += units(fit);
            } else {
                more.add(new HubTile(c.it.id, c.it.bot, options.get(options.size() - 1), "more", c.v.priority, c.v.reason, entered));
            }
        }
        return new HubResult(o.backfill ? backfill(tiles) : tiles, more, hidden, used, hint(tiles, o));
    }

    /**
     * The Hub's back-fill (SPEC.md §4 "Hub composition: back-fill"; iOS {@code RelevanceCompose.backfill}): the panel puts
     * two S tiles side by side and every other size on a whole row, so an S followed by a wider tile leaves a half-row
     * hole. The scan from the hole takes the first S not moved yet that is pinned itself or has passed no pinned tile, and
     * moves it into the hole: only S tiles move, each at most once and only into that hole; M and L never move; an
     * unpinned tile never passes a pin (a pinned S may pass a pinned M). Smart Hub only.
     */
    static List<HubTile> backfill(List<HubTile> in) {
        List<HubTile> out = new ArrayList<HubTile>(in);
        java.util.Set<String> moved = new java.util.HashSet<String>();
        int i = 0;
        while (i < out.size()) {
            if (!"s".equals(out.get(i).size)) {
                i++;
                continue;
            }
            if (i + 1 < out.size() && !"s".equals(out.get(i + 1).size)) {
                boolean passedPinned = false;
                for (int j = i + 1; j < out.size(); j++) {
                    HubTile c = out.get(j);
                    boolean pinned = "pinned".equals(c.section);
                    if ("s".equals(c.size) && !moved.contains(c.id) && (pinned || !passedPinned)) {
                        out.remove(j);
                        out.add(i + 1, c);
                        moved.add(c.id);
                        break;
                    }
                    if (pinned) passedPinned = true;
                }
            }
            i += i + 1 < out.size() && "s".equals(out.get(i + 1).size) ? 2 : 1;
        }
        return out;
    }

    static int pos(String position) {
        return "top".equals(position) ? 0 : "bottom".equals(position) ? 2 : 1;
    }

    static Hint hint(List<HubTile> tiles, HubOptions o) {
        List<String> bots = new ArrayList<String>();
        for (int i = 0; i < tiles.size() && i < 3; i++) if (!bots.contains(tiles.get(i).bot)) bots.add(tiles.get(i).bot);
        boolean dot = false;
        HubTile urgent = null;
        for (HubTile t : tiles) {
            if (t.entered) dot = true;
            if (t.priority >= URGENT && t.reason != null && (urgent == null || t.priority > urgent.priority)) urgent = t;
        }
        return new Hint(bots, dot, urgent != null ? urgent.reason : null);
    }
}
