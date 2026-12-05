package org.relaychat.agent.relevance;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Stocks (relevance design §3.5): a level derived from the app's event log each time, so it has no stored value and
 * cannot drift between devices. Pure; the evaluator ({@link Relex}) calls {@link #compute} once per stock per verdict.
 *
 * <pre>
 * "beans": { "kind": "stock", "unit": "g",
 *            "add": { "on": "buy-beans.done", "amount": "grams", "default": 1000, "at": "delivery_at" },
 *            "set": { "on": "counted", "amount": "grams" },
 *            "use": { "on": "brewed", "amount": 18 },
 *            "rate": { "per_day": 36, "learn": true } }
 * </pre>
 *
 * <ul>
 *   <li>{@code add}: an event adds {@code amount} (a number, or the name of a prop, with {@code default}); {@code at}
 *       names a prop holding the instant the goods arrive;</li>
 *   <li>{@code set}: an event states the level outright;</li>
 *   <li>consumption by rate (linear; with {@code learn} and two or more adds the median of the last three implied
 *       rates, intervals under a day ignored), or by {@code use} events (a step function; the rate is the last 14 days'
 *       use ÷ 14 with three or more uses in the window, else {@code rate.per_day});</li>
 *   <li>unknown (nothing added or set yet): a null level.</li>
 * </ul>
 * The algorithm is the reference's ({@code relex.js} {@code track()}), pinned by the conformance vectors.
 */
public final class RelevanceTrack {
    private RelevanceTrack() {}

    static final double D = 86_400_000d;
    static final double INF = Double.POSITIVE_INFINITY;

    /** The stock now. */
    public static final class Result {
        /** The level now; null when unknown (nothing added or set yet). */
        public final Double level;
        /** Units used per day; null when unknown. */
        public final Double perDay;
        /** d(level)/d(ms) now: the negative of the rate while the level is above zero, else 0. */
        public final double slope;
        /** The next instant the level stops moving smoothly (a future move, the level reaching 0, a use leaving the window). */
        public final double horizon;

        Result(Double level, Double perDay, double slope, double horizon) {
            this.level = level;
            this.perDay = perDay;
            this.slope = slope;
            this.horizon = horizon;
        }
    }

    private static final class Move {
        final double t;
        final int kind; // 0 set, 1 add, 2 use
        final double n;

        Move(double t, int kind, double n) {
            this.t = t;
            this.kind = kind;
            this.n = n;
        }
    }

    /**
     * The stock declared by {@code cfg} over {@code events} (each {@code {t, type, props}}; any order: moves are sorted
     * by their effective time, stably) at {@code now}.
     */
    public static Result compute(Map<String, Object> cfg, List<Object> events, double now) {
        Map<String, Object> cset = Relex.asMap(cfg.get("set"));
        Map<String, Object> cadd = Relex.asMap(cfg.get("add"));
        Map<String, Object> cuse = Relex.asMap(cfg.get("use"));
        Map<String, Object> crate = Relex.asMap(cfg.get("rate"));
        boolean hasUse = cuse != null;
        List<Move> moves = new ArrayList<Move>();
        for (Object e : events) {
            double t = Relex.evT(e);
            if (!(t <= now)) continue;
            Object ty = Relex.evType(e);
            if (cset != null && Relex.strictEq(ty, cset.get("on"))) moves.add(new Move(t, 0, amount(cset, e)));
            if (cadd != null && Relex.strictEq(ty, cadd.get("on"))) moves.add(new Move(effective(cadd, e), 1, amount(cadd, e)));
            if (cuse != null && Relex.strictEq(ty, cuse.get("on"))) moves.add(new Move(t, 2, amount(cuse, e)));
        }
        Collections.sort(moves, new Comparator<Move>() {
            @Override
            public int compare(Move a, Move b) {
                return Double.compare(a.t, b.t);
            }
        });
        Double perDay = crate != null && Relex.isNum(crate.get("per_day")) ? (Double) crate.get("per_day") : null;
        double horizon = INF;
        List<Move> past = new ArrayList<Move>();
        for (Move m : moves) {
            if (m.t > now) horizon = Math.min(horizon, m.t);
            else past.add(m);
        }
        if (hasUse) {
            double win = 14 * D;
            List<Move> used = new ArrayList<Move>();
            for (Move m : past) if (m.kind == 2 && m.t > now - win) used.add(m);
            if (used.size() >= 3) {
                double sum = 0;
                for (Move m : used) sum += m.n;
                perDay = sum / 14;
                for (Move m : used) horizon = Math.min(horizon, m.t + win);
            }
        } else if (crate != null && Boolean.TRUE.equals(crate.get("learn"))) {
            List<Move> adds = new ArrayList<Move>();
            for (Move m : past) if (m.kind == 1) adds.add(m);
            List<Double> implied = new ArrayList<Double>();
            for (int i = 0; i + 1 < adds.size(); i++) {
                double dt = adds.get(i + 1).t - adds.get(i).t;
                if (dt >= D) implied.add(adds.get(i).n / (dt / D));
            }
            List<Double> last = new ArrayList<Double>(implied.subList(Math.max(0, implied.size() - 3), implied.size()));
            Collections.sort(last);
            if (!last.isEmpty()) perDay = last.get((last.size() - 1) / 2);
        }
        double level = 0, at = past.isEmpty() ? now : past.get(0).t;
        boolean known = false;
        double perMs = perDay != null && !hasUse ? perDay / D : 0;
        for (Move m : past) {
            level = Math.max(0, level - perMs * (m.t - at));
            at = m.t;
            if (m.kind == 0) {
                level = m.n;
                known = true;
            } else if (m.kind == 1) {
                level += m.n;
                known = true;
            } else {
                level = Math.max(0, level - m.n);
            }
        }
        Double nowLevel = known ? Math.max(0, level - perMs * (now - at)) : null;
        double slope = nowLevel != null && nowLevel > 0 ? -perMs : 0;
        if (nowLevel != null && nowLevel > 0 && perMs > 0) horizon = Math.min(horizon, now + nowLevel / perMs);
        return new Result(nowLevel, perDay, slope, horizon);
    }

    private static double amount(Map<String, Object> rule, Object e) {
        Object a = rule.get("amount");
        if (Relex.isNum(a)) return Relex.num(a);
        Object props = Relex.evProps(e);
        Object v = a instanceof String && props instanceof Map ? Relex.ownGet(props, a) : null;
        if (Relex.isNum(v)) return Relex.num(v);
        Object df = rule.get("default");
        return Relex.isNum(df) ? Relex.num(df) : 0;
    }

    private static double effective(Map<String, Object> rule, Object e) {
        Object at = rule.get("at");
        Object props = Relex.evProps(e);
        if (at instanceof String && props instanceof Map) {
            Object v = Relex.ownGet(props, at);
            if (Relex.isNum(v)) return Relex.num(v);
        }
        return Relex.evT(e);
    }
}
