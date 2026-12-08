package org.relaychat.agent.hub;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Live Hub cards (docs relay-hub-live.md §3, §4; iOS {@code RelayHubLive}): when a card's source widget is due for a run
 * ({@link #due}), what a run's messages and helper answers mean ({@link #outcome}), and the per-device local state of a
 * live card ({@link Local}). Pure: the shared vectors ({@code infra/relay-browser/hub/live-vectors.json}) pin both rules on
 * iOS and here.
 */
public final class HubLive {
    public static final String NONE = "none";
    public static final String OK = "ok";
    public static final String NEEDS_PERSON = "needs_person";
    public static final String ERROR = "error";

    /** The Hub was revealed (the band whole, or the panel opened). */
    public static final String REVEAL = "reveal";
    /** A background refresh (iOS only in this build; Android background is a later step). */
    public static final String BACKGROUND = "background";
    /** The source app's head or data changed. */
    public static final String APP_CHANGE = "app_change";
    /** The person tapped a needs-you card. */
    public static final String TAP = "tap";

    /** No run within a minute of the last attempt (any trigger but the person's tap). */
    public static final long MIN_GAP_MS = 60_000;
    /** A reveal refreshes a card older than this even when its {@code every} is longer. */
    public static final long REVEAL_FRESH_MS = 300_000;
    public static final long ERROR_BACKOFF_MS = 120_000;
    public static final long NEEDS_BACKOFF_MS = 1_800_000;
    public static final long NEEDS_BACKOFF_CAP_MS = 86_400_000;
    /** A foreground run's budget. */
    public static final long BUDGET_MS = 25_000;
    /** A run ends this long after card() / needsPerson() once no helper call is in flight. */
    public static final long QUIET_MS = 400;
    /** At most this many runs per reveal (visible cards first). */
    public static final int REVEAL_CAP = 4;
    /** A tile on screen updates its bound cards at most this often. */
    public static final long TILE_GAP_MS = 60_000;

    private HubLive() {
    }

    // MARK: the due rule

    /**
     * Whether a card's source should run now (relay-hub-live.md §3). {@code every} in seconds; {@code lastGood}: the newer
     * of the local value's time and the server's {@code checked_at} (another device's value counts), null when none;
     * {@code lastAttempt}: this device's last run, null when none; {@code failures}: consecutive failures of the current
     * status (below 1 counts as 1).
     */
    public static boolean due(long now, long every, Long lastGood, Long lastAttempt, String status, int failures, String trigger, boolean excluded) {
        if (excluded) return false;
        if (TAP.equals(trigger)) return true;
        if (lastAttempt != null && now - lastAttempt < MIN_GAP_MS) return false;
        int f = Math.max(1, failures);
        if (NEEDS_PERSON.equals(status)) {
            // A site that needs the person is asked again only when the person looks, ever more rarely.
            if (!REVEAL.equals(trigger)) return false;
            return lastAttempt == null || now - lastAttempt >= backoff(NEEDS_BACKOFF_MS, f, NEEDS_BACKOFF_CAP_MS);
        }
        long everyMs = Math.max(0, every) * 1000L;
        long errorBackoff = backoff(ERROR_BACKOFF_MS, f, everyMs);
        if (APP_CHANGE.equals(trigger)) {
            // A new version or new data: the value may differ now, whatever every says.
            return !ERROR.equals(status) || lastAttempt == null || now - lastAttempt >= errorBackoff;
        }
        long threshold = REVEAL.equals(trigger) ? Math.min(everyMs, REVEAL_FRESH_MS) : everyMs;
        if (lastGood != null && now - lastGood < threshold) return false;
        if (ERROR.equals(status)) return lastAttempt == null || now - lastAttempt >= errorBackoff;
        return true;
    }

    /** {@code base × 2^(failures − 1)}, at most {@code cap}. */
    static long backoff(long base, int failures, long cap) {
        long v = base;
        for (int i = 1; i < failures && v < cap; i++) v *= 2;
        return Math.min(v, cap);
    }

    // MARK: a run's outcome

    /** One {@code relay.widget.card(fields, {at})}: when it was called, and the value's own time (null: none given). */
    public static final class Card {
        public final JsonObject fields;
        public final long calledAt;
        public final Long at;

        public Card(JsonObject fields, long calledAt, Long at) {
            this.fields = fields;
            this.calledAt = calledAt;
            this.at = at;
        }
    }

    /** One {@code relay.widget.needsPerson({blocker, url})}. */
    public static final class Needs {
        public final String blocker;
        public final String url;

        public Needs(String blocker, String url) {
            this.blocker = blocker;
            this.url = url;
        }
    }

    /** One helper call's answer: {@code fetch} or {@code browse}, its code ({@code ok}, {@code needs_person}, {@code http_403} …). */
    public static final class Helper {
        public final String kind;
        public final String code;
        public final List<String> blockers;
        public final String url;

        public Helper(String kind, String code, List<String> blockers, String url) {
            this.kind = kind;
            this.code = code;
            this.blockers = blockers != null ? blockers : Collections.<String>emptyList();
            this.url = url;
        }
    }

    /** What a run collected (the runner adds from any thread). */
    public static final class Run {
        private final List<Card> cards = new ArrayList<Card>();
        private final List<Needs> needs = new ArrayList<Needs>();
        private final List<Helper> helpers = new ArrayList<Helper>();
        private boolean timedOut;

        public synchronized void card(Card c) {
            cards.add(c);
        }

        public synchronized void needs(Needs n) {
            needs.add(n);
        }

        public synchronized void helper(Helper h) {
            helpers.add(h);
        }

        public synchronized void setTimedOut(boolean t) {
            timedOut = t;
        }

        /** It called card() or needsPerson(). */
        public synchronized boolean spoke() {
            return !cards.isEmpty() || !needs.isEmpty();
        }

        public synchronized int helperCount() {
            return helpers.size();
        }

        public synchronized List<Card> cards() {
            return new ArrayList<Card>(cards);
        }

        public synchronized List<Needs> needs() {
            return new ArrayList<Needs>(needs);
        }

        public synchronized List<Helper> helpers() {
            return new ArrayList<Helper>(helpers);
        }

        public synchronized boolean timedOut() {
            return timedOut;
        }

        /** A helper answered needs_person: the outcome is decided whatever the page says next. */
        public synchronized boolean helperNeedsPerson() {
            for (Helper h : helpers) if (NEEDS_PERSON.equals(h.code)) return true;
            return false;
        }
    }

    /** A run's result: ok (fields, at), needs_person (blockers, url) or error (reason). */
    public static final class Outcome {
        public final String status;
        public final JsonObject fields;
        public final long at;
        public final List<String> blockers;
        public final String url;
        public final String reason;

        Outcome(String status, JsonObject fields, long at, List<String> blockers, String url, String reason) {
            this.status = status;
            this.fields = fields;
            this.at = at;
            this.blockers = blockers != null ? blockers : Collections.<String>emptyList();
            this.url = url;
            this.reason = reason;
        }

        public static Outcome ok(JsonObject fields, long at) {
            return new Outcome(OK, fields, at, null, null, null);
        }

        public static Outcome needsPerson(List<String> blockers, String url) {
            return new Outcome(NEEDS_PERSON, null, 0, blockers, url, null);
        }

        public static Outcome error(String reason) {
            return new Outcome(ERROR, null, 0, null, null, reason);
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("status", status);
            if (fields != null) o.add("fields", fields.deepCopy());
            if (at > 0) o.addProperty("at", at);
            if (!blockers.isEmpty()) o.add("blockers", strings(blockers));
            if (url != null) o.addProperty("url", url);
            if (reason != null) o.addProperty("reason", reason);
            return o;
        }
    }

    /**
     * The outcome rules (relay-hub-live.md §4): a helper that needed the person or the page's needsPerson() wins and its
     * card() is ignored (a failure branch often re-sends a cached value); then helpers called and none ok is an error
     * (card() ignored); then the last card() is the value; else no card (or the budget).
     */
    public static Outcome outcome(Run run) {
        List<Card> cards = run.cards();
        List<Needs> needs = run.needs();
        List<Helper> helpers = run.helpers();
        List<String> blockers = new ArrayList<String>();
        String url = null;
        boolean needsPerson = !needs.isEmpty();
        for (Helper h : helpers) {
            if (!NEEDS_PERSON.equals(h.code)) continue;
            needsPerson = true;
            for (String b : h.blockers) if (b != null && !blockers.contains(b)) blockers.add(b);
            if (url == null && h.url != null && !h.url.isEmpty()) url = h.url;
        }
        for (Needs n : needs) {
            if (n.blocker != null && !n.blocker.isEmpty() && !blockers.contains(n.blocker)) blockers.add(n.blocker);
            if (url == null && n.url != null && !n.url.isEmpty()) url = n.url;
        }
        if (needsPerson) return Outcome.needsPerson(blockers, url);
        if (!helpers.isEmpty()) {
            boolean anyOk = false;
            for (Helper h : helpers) anyOk |= OK.equals(h.code);
            if (!anyOk) return Outcome.error(helpers.get(0).code != null ? helpers.get(0).code : "error");
        }
        if (!cards.isEmpty()) {
            Card last = cards.get(cards.size() - 1);
            long at = last.at != null ? Math.min(last.at, last.calledAt) : last.calledAt;
            return Outcome.ok(last.fields, at);
        }
        return Outcome.error(run.timedOut() ? "timeout" : "no_card");
    }

    /**
     * The card's needs-you words for its blockers, by rank whatever their order (as iOS): login → sign in, then
     * two_factor → code, then captcha / challenge → check, else needs you.
     */
    public static String needsKind(List<String> blockers) {
        if (blockers == null) return "needs_you";
        if (blockers.contains("login")) return "sign_in";
        if (blockers.contains("two_factor")) return "code";
        if (blockers.contains("captcha") || blockers.contains("challenge")) return "check";
        return "needs_you";
    }

    /**
     * A {@code card(fields, {at})} time as the page gave it (iOS parity): absent or ≤ 0 is none; below 1e11 it is
     * seconds (a Unix time), else ms.
     */
    public static Long cardTime(Double raw) {
        if (raw == null || raw.isNaN() || raw <= 0) return null;
        return raw < 1e11 ? Long.valueOf((long) (raw * 1000)) : Long.valueOf(raw.longValue());
    }

    // MARK: the local state

    /**
     * One live card's state on this device (relay-hub-live.md §1; {@code relay-hub/<account>/live.json}), keyed by
     * widget id + {@code createdAt} ({@link #key}), so a removed and re-posted slug starts clean. {@code needs_person}
     * and errors stay here: they are facts about this device's session and network.
     */
    public static final class Local {
        /** The last good value's fields, until the server has caught up with them; null: none (or caught up). */
        public JsonObject fields;
        /** The last good value's time (wall ms); 0: never. */
        public long at;
        public String status = NONE;
        public List<String> blockers = new ArrayList<String>();
        public String url;
        public String reason;
        /** This device's last run (wall ms); 0: never. */
        public long lastAttempt;
        /** Consecutive runs that ended in the current {@code needs_person} / {@code error} status. */
        public int failures;
        /** {@link #fields} wait for a PUT the server has not accepted yet. */
        public boolean pending;
        /** The last free update from a tile on screen (wall ms; at most one a minute). Not persisted. */
        public long lastTile;

        public Local copy() {
            Local l = new Local();
            l.fields = fields != null ? fields.deepCopy() : null;
            l.at = at;
            l.status = status;
            l.blockers = new ArrayList<String>(blockers);
            l.url = url;
            l.reason = reason;
            l.lastAttempt = lastAttempt;
            l.failures = failures;
            l.pending = pending;
            l.lastTile = lastTile;
            return l;
        }

        /** {@link #apply(Outcome, long, long, boolean)} for an automatic run. */
        public void apply(Outcome o, long now, long serverCheckedAt) {
            apply(o, now, serverCheckedAt, false);
        }

        /**
         * A run ended: the outcome goes in. An ok value replaces the fields only when it is newer than the last good one
         * (this device's and the server's {@code checked_at}: a widget re-sending an old cached value moves nothing); a
         * failure keeps the last good value. {@code person}: the person's own tap; when it still needs the person the
         * backoff starts again (their attempt is not one more automatic failure).
         */
        public void apply(Outcome o, long now, long serverCheckedAt, boolean person) {
            lastAttempt = now;
            if (OK.equals(o.status)) {
                if (o.at > Math.max(at, serverCheckedAt)) {
                    fields = o.fields != null ? o.fields.deepCopy() : new JsonObject();
                    at = o.at;
                    pending = true;
                }
                status = OK;
                failures = 0;
                blockers = new ArrayList<String>();
                url = null;
                reason = null;
                return;
            }
            failures = person && NEEDS_PERSON.equals(o.status) ? 1 : o.status.equals(status) ? failures + 1 : 1;
            status = o.status;
            blockers = new ArrayList<String>(o.blockers);
            url = o.url;
            reason = o.reason;
        }

        public JsonObject toJson() {
            JsonObject o = new JsonObject();
            if (fields != null) o.add("fields", fields.deepCopy());
            if (at > 0) o.addProperty("at", at);
            o.addProperty("status", status);
            if (!blockers.isEmpty()) o.add("blockers", strings(blockers));
            if (url != null) o.addProperty("url", url);
            if (reason != null) o.addProperty("reason", reason);
            if (lastAttempt > 0) o.addProperty("lastAttempt", lastAttempt);
            o.addProperty("failures", failures);
            if (pending) o.addProperty("pending", true);
            return o;
        }

        public static Local fromJson(JsonObject o) {
            Local l = new Local();
            if (o == null) return l;
            JsonElement f = o.get("fields");
            l.fields = f != null && f.isJsonObject() ? f.getAsJsonObject().deepCopy() : null;
            l.at = Math.max(0, Util.num(o, "at", 0));
            String s = Util.str(o, "status");
            l.status = OK.equals(s) || NEEDS_PERSON.equals(s) || ERROR.equals(s) ? s : NONE;
            JsonElement b = o.get("blockers");
            if (b != null && b.isJsonArray()) {
                for (JsonElement e : b.getAsJsonArray()) if (e.isJsonPrimitive()) l.blockers.add(e.getAsString());
            }
            l.url = Util.str(o, "url");
            l.reason = Util.str(o, "reason");
            l.lastAttempt = Math.max(0, Util.num(o, "lastAttempt", 0));
            l.failures = (int) Math.max(0, Util.num(o, "failures", 0));
            l.pending = Util.bool(o, "pending", false) && l.fields != null;
            return l;
        }
    }

    /** The local state's key: widget id + its {@code created_at}. */
    public static String key(HubWidget w) {
        return w.id + "@" + w.createdAt;
    }

    static JsonArray strings(List<String> list) {
        JsonArray a = new JsonArray();
        for (String s : list) a.add(s);
        return a;
    }
}
