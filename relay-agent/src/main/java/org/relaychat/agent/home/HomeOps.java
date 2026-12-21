package org.relaychat.agent.home;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.List;

/**
 * Scoreboard taps not yet acknowledged by the server (docs relay-home-widgets.md, review decision 2; iOS
 * {@code RelayHomeOverlay}): commutative ops, each with its id, drawn over the server's fields until the server answers
 * for them ({@code POST v1/home/widgets/{bot}/{slug}/action {ops: [{op_id, side, delta}]}}, idempotent by
 * {@code op_id}, clamped at 0). Pure.
 */
public final class HomeOps {
    /** Ops older than this are dropped unsent (the card was gone for a day; the server's score shows again). */
    public static final long MAX_AGE_MS = 24L * 3600 * 1000;
    public static final int MAX_SCORE = 9999;

    public static final class Op {
        public final String opId;
        /** The card's id ({@code bot.slug}). */
        public final String card;
        public final int side;
        public final int delta;
        /** ms since 1970. */
        public final long at;
        /**
         * A list card's row action (docs/relay-location-widgets.md): the row, the state key and either the value it is
         * set to (a toggle: set, not flip, so a replayed or undone op is still exact) or a counter's delta. A null row:
         * a scoreboard op.
         */
        public final String row;
        public final String key;
        public final HomeRows.Value set;
        public final Long add;

        public Op(String opId, String card, int side, int delta, long at) {
            this(opId, card, side, delta, at, null, null, null, null);
        }

        public Op(String opId, String card, String row, String key, HomeRows.Value set, Long add, long at) {
            this(opId, card, 0, 0, at, row, key, set, add);
        }

        private Op(String opId, String card, int side, int delta, long at, String row, String key, HomeRows.Value set, Long add) {
            this.opId = opId;
            this.card = card;
            this.side = side;
            this.delta = delta;
            this.at = at;
            this.row = row;
            this.key = key;
            this.set = set;
            this.add = add;
        }

        public boolean isRow() {
            return row != null && key != null;
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("op_id", opId);
            o.addProperty("card", card);
            o.addProperty("side", side);
            o.addProperty("delta", delta);
            o.addProperty("at", at);
            if (isRow()) {
                o.addProperty("row", row);
                o.addProperty("key", key);
                if (set != null) o.add("set", set.toJson());
                else o.addProperty("add", add != null ? add : 0);
            }
            return o;
        }

        /** The op as the action's body carries it: {op_id, side, delta} or {op_id, row, key, set | add}. */
        public JsonObject wire() {
            JsonObject o = new JsonObject();
            o.addProperty("op_id", opId);
            if (isRow()) {
                o.addProperty("row", row);
                o.addProperty("key", key);
                if (set != null) o.add("set", set.toJson());
                else o.addProperty("add", add != null ? add : 0);
                return o;
            }
            o.addProperty("side", side);
            o.addProperty("delta", delta);
            return o;
        }

        static Op fromJson(JsonElement e) {
            if (e == null || !e.isJsonObject()) return null;
            JsonObject o = e.getAsJsonObject();
            String id = Util.str(o, "op_id");
            String card = Util.str(o, "card");
            if (id == null || card == null) return null;
            String row = Util.str(o, "row");
            String key = Util.str(o, "key");
            if (row != null && key != null) {
                HomeRows.Value set = HomeRows.Value.fromJson(o.get("set"));
                Long add = set == null ? Util.num(o, "add", 0) : null;
                return new Op(id, card, row, key, set, add, Util.num(o, "at", 0));
            }
            return new Op(id, card, (int) Util.num(o, "side", -1), (int) Util.num(o, "delta", 0), Util.num(o, "at", 0));
        }
    }

    private HomeOps() {
    }

    /** A scoreboard's fields with {@code ops} applied: each side's score moved by its deltas, kept within 0…9999. */
    public static JsonObject apply(List<Op> ops, JsonObject fields) {
        if (fields == null || ops == null || ops.isEmpty()) return fields;
        JsonObject out = fields.deepCopy();
        JsonElement raw = out.get("sides");
        if (raw == null || !raw.isJsonArray() || raw.getAsJsonArray().size() != 2) return fields;
        JsonArray sides = raw.getAsJsonArray();
        for (Op op : ops) {
            if (op.isRow() || (op.side != 0 && op.side != 1)) continue;
            JsonElement s = sides.get(op.side);
            if (!s.isJsonObject()) continue;
            JsonObject side = s.getAsJsonObject();
            long score = Util.num(side, "score", 0);
            side.addProperty("score", Math.max(0, Math.min(MAX_SCORE, score + op.delta)));
        }
        return out;
    }

    /** A list card's fields with its row ops applied in order. */
    public static JsonObject applyRows(List<Op> ops, JsonObject fields) {
        if (fields == null || ops == null || ops.isEmpty()) return fields;
        HomeRows rows = HomeRows.parse(fields);
        HomeRows.Action action = rows != null ? rows.action : null;
        JsonObject out = fields;
        for (Op op : ops) {
            if (op.isRow()) out = HomeRows.apply(op.row, op.key, op.set, op.add, action, out);
        }
        return out;
    }

    public static JsonArray toJson(List<Op> ops) {
        JsonArray a = new JsonArray();
        for (Op op : ops) a.add(op.toJson());
        return a;
    }

    public static List<Op> listFromJson(JsonElement e) {
        List<Op> out = new ArrayList<Op>();
        if (e == null || !e.isJsonArray()) return out;
        for (JsonElement x : e.getAsJsonArray()) {
            Op op = Op.fromJson(x);
            if (op != null) out.add(op);
        }
        return out;
    }

    /** The ops of one card, in order. */
    public static List<Op> of(List<Op> ops, String card) {
        List<Op> out = new ArrayList<Op>();
        for (Op op : ops) {
            if (op.card.equals(card)) out.add(op);
        }
        return out;
    }
}
