package org.relaychat.agent.home;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.PluginTransport;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * One account's home cards (docs relay-home-widgets.md, review decision 5; iOS {@code RelayHomeCardsStore} and the
 * extension's fetch): the cards bots made for the Home Screen, their own collection beside the Hub
 * ({@code GET v1/home[?if_rev=N]} → {@code {widgets, rev}} or 304), kept in step by
 * {@code custom_org.relaychat.browser_home_changed} (any event pulls; the list is small), the person's Delete
 * ({@code DELETE v1/home/widgets/{bot}/{slug}}) and scoreboard taps ({@link #score}: optimistic at once, then
 * {@code POST …/action {ops}} by {@link #drainOps}; failures stay queued and are sent again after every pull).
 *
 * <p>Persisted at {@code relay-home/<account>/home.json} ({@code {feature, rev, fetched_at, unauthorized, widgets}}) and
 * {@code relay-home/<account>/ops.json}, read in the constructor, so a widget drawn by a cold process has the last
 * state. {@code feature}: 1 the server has home widgets, -1 it answered 404 (an older plugin: no cards), 0 not asked.
 *
 * <p>Blocking ops run on a background lane; the readers are synchronized and cheap; the listener is called after a
 * change, never under the lock.
 */
public final class HomeStore {
    public interface Listener {
        void homeChanged();
    }

    public static final String EVENT = "custom_org.relaychat.browser_home_changed";
    public static final int REQUEST_TIMEOUT_MS = 15_000;
    public static final int ACTION_TIMEOUT_MS = 6_000;
    /** The server takes at most 50 ops in a request (and 50 per card in 10 s; more answers 429). */
    public static final int MAX_OPS_PER_REQUEST = 50;

    private final PluginTransport transport;
    private final FileStore files;
    private final String dir;
    private final Clock clock;
    private final Listener listener;

    private final Map<String, HomeCard> cards = new LinkedHashMap<String, HomeCard>();
    private final List<HomeOps.Op> ops = new ArrayList<HomeOps.Op>();
    private long rev;
    private int feature;
    /** Signed out: nothing is written any more (a request past its network call must not bring the files back). */
    private boolean closed;
    private long fetchedAt;
    private boolean unauthorized;
    private String lastStatus = "";
    private String lastReason = "";
    private final List<String> log = new ArrayList<String>();

    public HomeStore(PluginTransport transport, FileStore files, String account, Clock clock, Listener listener) {
        this.transport = transport;
        this.files = files;
        this.dir = dirOf(account);
        this.clock = clock;
        this.listener = listener;
        load();
    }

    /** The store's folder for an account (a Mattermost user id, made safe). */
    public static String dirOf(String account) {
        return "relay-home/" + safe(account);
    }

    public static String safe(String userId) {
        return userId == null ? "" : userId.replaceAll("[^A-Za-z0-9_-]", "");
    }

    private void load() {
        JsonObject o = Util.parseObject(files.read(dir + "/home.json"));
        if (o != null) {
            feature = (int) Util.num(o, "feature", 0);
            rev = Math.max(0, Util.num(o, "rev", 0));
            fetchedAt = Util.num(o, "fetched_at", 0);
            unauthorized = Util.bool(o, "unauthorized", false);
            JsonElement list = o.get("widgets");
            if (list != null && list.isJsonArray()) {
                for (JsonElement e : list.getAsJsonArray()) {
                    HomeCard c = HomeCard.fromView(e);
                    if (c != null) cards.put(c.id, c);
                }
            }
        }
        JsonObject q = Util.parseObject(files.read(dir + "/ops.json"));
        if (q != null) ops.addAll(HomeOps.listFromJson(q.get("ops")));
        // The undos of the last row ops (kept with the ops: a 10-minute undo survives a process death).
        JsonElement u = q != null ? q.get("undos") : null;
        if (u != null && u.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : u.getAsJsonObject().entrySet()) {
                if (!e.getValue().isJsonObject()) continue;
                JsonObject x = e.getValue().getAsJsonObject();
                HomeRows.Value before = HomeRows.Value.fromJson(x.get("before"));
                String row = Util.str(x, "row");
                String key = Util.str(x, "key");
                if (before != null && row != null && key != null) undos.put(e.getKey(), new Undo(row, key, before, Util.num(x, "at", 0)));
            }
        }
    }

    private void saveLocked() {
        if (closed) return; // signed out: the files are being deleted
        JsonObject o = new JsonObject();
        o.addProperty("feature", feature);
        o.addProperty("rev", rev);
        o.addProperty("fetched_at", fetchedAt);
        o.addProperty("unauthorized", unauthorized);
        JsonArray list = new JsonArray();
        for (HomeCard c : cards.values()) list.add(c.toJson());
        o.add("widgets", list);
        files.write(dir + "/home.json", Util.toBytes(o));
    }

    private void saveOpsLocked() {
        if (closed) return;
        JsonObject o = new JsonObject();
        o.add("ops", HomeOps.toJson(ops));
        JsonObject u = new JsonObject();
        for (Map.Entry<String, Undo> e : undos.entrySet()) {
            JsonObject x = new JsonObject();
            x.addProperty("row", e.getValue().row);
            x.addProperty("key", e.getValue().key);
            x.add("before", e.getValue().before.toJson());
            x.addProperty("at", e.getValue().at);
            u.add(e.getKey(), x);
        }
        o.add("undos", u);
        files.write(dir + "/ops.json", Util.toBytes(o));
    }

    /** Signs the store out: no file is written after this (the caller deletes the folder). */
    public synchronized void close() {
        closed = true;
    }

    private void changed() {
        if (listener != null) listener.homeChanged();
    }

    // MARK: Readers

    /** The cards, newest change first, with the pending score taps drawn in; expired ones left out. */
    public synchronized List<HomeCard> cards() {
        long now = clock.wallMs();
        List<HomeCard> out = new ArrayList<HomeCard>();
        for (HomeCard c : cards.values()) {
            if (!c.expired(now)) out.add(withOpsLocked(c));
        }
        Collections.sort(out, new Comparator<HomeCard>() {
            @Override
            public int compare(HomeCard a, HomeCard b) {
                if (a.updatedAt != b.updatedAt) return a.updatedAt > b.updatedAt ? -1 : 1;
                return a.id.compareTo(b.id);
            }
        });
        return out;
    }

    /** A card by id ({@code bot.slug}) with its pending taps, or null (unknown, removed or expired). */
    public synchronized HomeCard card(String id) {
        HomeCard c = id != null ? cards.get(id) : null;
        if (c == null || c.expired(clock.wallMs())) return null;
        return withOpsLocked(c);
    }

    private HomeCard withOpsLocked(HomeCard c) {
        if (!c.isScoreboard() && !"list".equals(c.template)) return c;
        List<HomeOps.Op> mine = HomeOps.of(ops, c.id);
        if (mine.isEmpty()) return c;
        if ("list".equals(c.template)) return c.withFields(HomeOps.applyRows(mine, c.fields()), 0, 0);
        return c.withFields(HomeOps.apply(mine, c.fields()), 0, 0);
    }

    /** The server has home widgets (it answered the list at least once). */
    public synchronized boolean supported() {
        return feature > 0;
    }

    /** The server has no home widgets (it answered 404: an older plugin). */
    public synchronized boolean unsupported() {
        return feature < 0;
    }

    /** The server refused the session (401/403) at the last pull. */
    public synchronized boolean unauthorized() {
        return unauthorized;
    }

    public synchronized long rev() {
        return rev;
    }

    /** ms of the last answer from the list (200 or 304); 0: never. */
    public synchronized long fetchedAt() {
        return fetchedAt;
    }

    public synchronized int pendingOps() {
        return ops.size();
    }

    // MARK: The list (a background lane)

    /**
     * {@code GET v1/home} (with {@code if_rev} once the list is known): 200 replaces the cards, 304 keeps them, 404
     * (an older plugin) clears them, 401/403 marks the session refused, anything else keeps what there is. Then the
     * queued score taps go. True when the server answered the list (200 or 304).
     */
    public boolean refresh(String reason) {
        long knownRev;
        boolean known;
        synchronized (this) {
            lastReason = reason != null ? reason : "";
            knownRev = rev;
            known = feature > 0 && fetchedAt > 0;
        }
        String path = known ? "v1/home?if_rev=" + knownRev : "v1/home";
        PluginTransport.Response r = transport.request("GET", path, null, REQUEST_TIMEOUT_MS);
        if (r == null) {
            finish(reason, "offline");
            return false;
        }
        boolean ok;
        boolean notify = false;
        synchronized (this) {
            long now = clock.wallMs();
            if (r.status == 200) {
                JsonObject body = r.json();
                JsonElement list = body.get("widgets");
                if (list == null || !list.isJsonArray()) {
                    lastStatus = "error: not a list";
                    ok = false;
                } else {
                    String before = stateKeyLocked();
                    cards.clear();
                    for (JsonElement e : list.getAsJsonArray()) {
                        HomeCard c = HomeCard.fromView(e);
                        if (c != null) cards.put(c.id, c);
                    }
                    rev = Math.max(0, Util.num(body, "rev", rev));
                    feature = 1;
                    unauthorized = false;
                    fetchedAt = now;
                    notify = !before.equals(stateKeyLocked());
                    saveLocked();
                    lastStatus = "ok";
                    ok = true;
                }
            } else if (r.status == 304) {
                fetchedAt = now;
                notify = unauthorized;
                unauthorized = false;
                saveLocked();
                lastStatus = "unchanged";
                ok = true;
            } else if (r.status == 404) {
                // An older plugin (or a passing 404): no home widgets there now. The cards kept are still drawn; a
                // widget without one says the server has none.
                notify = feature >= 0;
                feature = -1;
                saveLocked();
                lastStatus = "no home widgets (404)";
                ok = false;
            } else if (r.status == 401 || r.status == 403) {
                notify = !unauthorized;
                unauthorized = true;
                saveLocked();
                lastStatus = "unauthorized (" + r.status + ")";
                ok = false;
            } else {
                lastStatus = "error " + r.status;
                ok = false;
            }
        }
        note("refresh " + reason + ": " + lastStatus());
        if (notify) changed();
        if (ok) drainOps();
        return ok;
    }

    private String stateKeyLocked() {
        JsonArray a = new JsonArray();
        for (HomeCard c : cards.values()) a.add(Util.sorted(c.toJson()));
        return feature + "|" + unauthorized + "|" + Util.toJson(a);
    }

    private void finish(String reason, String status) {
        synchronized (this) {
            lastStatus = status;
        }
        note("refresh " + reason + ": " + status);
    }

    /**
     * {@code home_changed} (any kind): true, the caller pulls ({@link #refresh}). A remove drops its card at once, so a
     * placed widget says «removed» before the pull.
     */
    public boolean handleEvent(JsonObject data) {
        if (data == null) return false;
        String kind = Util.str(data, "kind");
        if ("remove".equals(kind)) {
            String id = Util.str(data, "id");
            if (id == null && Util.str(data, "bot") != null && Util.str(data, "slug") != null) {
                id = Util.str(data, "bot") + "." + Util.str(data, "slug");
            }
            boolean gone;
            synchronized (this) {
                gone = id != null && cards.remove(id) != null;
                if (gone) saveLocked();
            }
            if (gone) changed();
        }
        return true;
    }

    /** The person deletes a card on every device ({@code DELETE v1/home/widgets/{bot}/{slug}}): 200 or 404 drop it. */
    public boolean remove(String id) {
        String[] parts = HomeCard.splitId(id);
        if (parts == null) return false;
        PluginTransport.Response r = transport.request("DELETE", "v1/home/widgets/" + parts[0] + "/" + parts[1], null, REQUEST_TIMEOUT_MS);
        note("remove " + id + ": " + (r == null ? "no answer" : r.status));
        if (r == null || (r.status != 200 && r.status != 404)) return false;
        synchronized (this) {
            cards.remove(id);
            List<HomeOps.Op> left = new ArrayList<HomeOps.Op>();
            for (HomeOps.Op op : ops) if (!op.card.equals(id)) left.add(op);
            ops.clear();
            ops.addAll(left);
            saveLocked();
            saveOpsLocked();
        }
        changed();
        return true;
    }

    // MARK: Scoreboard taps

    /**
     * A tap on a scoreboard's ± ({@code delta} = ± its step): queued with a fresh op id and drawn at once. The card as
     * it now shows, or null when the card is not a known scoreboard or the side is not 0/1 (nothing queued).
     */
    public HomeCard score(String id, int side, int delta) {
        HomeCard shown;
        synchronized (this) {
            HomeCard c = cards.get(id);
            if (c == null || !c.isScoreboard() || (side != 0 && side != 1) || delta == 0) return null;
            ops.add(new HomeOps.Op(UUID.randomUUID().toString(), id, side, delta, clock.wallMs()));
            saveOpsLocked();
            shown = withOpsLocked(c);
        }
        note("score " + id + " side " + side + " " + (delta > 0 ? "+" : "") + delta);
        changed();
        return shown;
    }

    // MARK: Row actions (docs/relay-location-widgets.md)

    /** The last row op of a card, for its undo (10 min). */
    public static final class Undo {
        public final String row;
        public final String key;
        public final HomeRows.Value before;
        public final long at;

        Undo(String row, String key, HomeRows.Value before, long at) {
            this.row = row;
            this.key = key;
            this.before = before;
            this.at = at;
        }
    }

    public static final long UNDO_MS = 10 * 60 * 1000L;
    private final Map<String, Undo> undos = new java.util.HashMap<String, Undo>();

    /**
     * A row action's tap (a toggle or a counter, or its undo): queued with a fresh op id and drawn at once, as a score
     * tap; the value before is kept for the undo (an undo tap clears it). The card as it now shows, or null when the card
     * is not a bound list with that row and action key (nothing queued).
     */
    public HomeCard rowOp(String id, String row, String key, HomeRows.Value set, Long add, boolean undo) {
        HomeCard shown;
        synchronized (this) {
            HomeCard c = cards.get(id);
            if (c == null || !"list".equals(c.template) || row == null || key == null || (set == null && add == null)) return null;
            HomeCard current = withOpsLocked(c);
            HomeRows rows = HomeRows.parse(current.fields());
            if (rows == null || rows.action == null || !rows.action.key.equals(key) || rows.row(row) == null) return null;
            long now = clock.wallMs();
            if (undo) {
                undos.remove(id);
            } else {
                // The value before, as the action's type: a toggle's undo sets a bool back (an int would be refused,
                // and the server's 400 drops the whole batch), a counter's a number.
                HomeRows.Value before = rows.value(row, key);
                HomeRows.Value back = rows.action.toggle ? HomeRows.Value.of(before != null && before.isOn())
                        : HomeRows.Value.of(before != null ? before.asNumber() : 0);
                undos.put(id, new Undo(row, key, back, now));
            }
            ops.add(new HomeOps.Op(UUID.randomUUID().toString(), id, row, key, set, add, now));
            saveOpsLocked();
            shown = withOpsLocked(c);
        }
        note("row " + id + " " + row + " " + key + (set != null ? " = " + set : " + " + add) + (undo ? " (undo)" : ""));
        changed();
        return shown;
    }

    /** The undo of the card's last row op while it lasts, or null. */
    public synchronized Undo undo(String id) {
        Undo u = undos.get(id);
        if (u == null) return null;
        if (clock.wallMs() - u.at > UNDO_MS) {
            undos.remove(id);
            saveOpsLocked();
            return null;
        }
        return u;
    }

    /**
     * Sends the queued taps per card, at most {@link #MAX_OPS_PER_REQUEST} ops a request (the server refuses a bigger
     * one whole) and in order ({@code POST v1/home/widgets/{bot}/{slug}/action {ops}}): 200 drops the ops the server
     * took ({@code applied} + {@code duplicate}) and takes its fields, and the card's next ops go; 400/404/409 drop the
     * ops of that request; 429 or 5xx stop that card (the rest stays queued, the other cards go); no answer stops
     * everything. Ops older than a day go unsent. The number of ops left.
     */
    public int drainOps() {
        List<String> order;
        synchronized (this) {
            long now = clock.wallMs();
            boolean dropped = false;
            for (int i = ops.size() - 1; i >= 0; i--) {
                if (now - ops.get(i).at > HomeOps.MAX_AGE_MS) {
                    ops.remove(i);
                    dropped = true;
                }
            }
            if (dropped) saveOpsLocked();
            Set<String> ids = new LinkedHashSet<String>();
            for (HomeOps.Op op : ops) ids.add(op.card);
            order = new ArrayList<String>(ids);
        }
        cards:
        for (String id : order) {
            String[] parts = HomeCard.splitId(id);
            if (parts == null) {
                drop(id, null);
                continue;
            }
            Set<String> sent = new java.util.HashSet<String>();
            while (true) {
                List<HomeOps.Op> batch = new ArrayList<HomeOps.Op>();
                synchronized (this) {
                    if (closed) break cards;
                    for (HomeOps.Op op : HomeOps.of(ops, id)) {
                        // An op the server neither applied nor called a duplicate is not sent twice in one drain.
                        if (batch.size() < MAX_OPS_PER_REQUEST && !sent.contains(op.opId)) batch.add(op);
                    }
                }
                if (batch.isEmpty()) break;
                for (HomeOps.Op op : batch) sent.add(op.opId);
                JsonObject body = new JsonObject();
                JsonArray wire = new JsonArray();
                for (HomeOps.Op op : batch) wire.add(op.wire());
                body.add("ops", wire);
                PluginTransport.Response r = transport.request("POST", "v1/home/widgets/" + parts[0] + "/" + parts[1] + "/action", Util.toBytes(body), ACTION_TIMEOUT_MS);
                if (r == null) {
                    note("action " + id + ": no answer (" + batch.size() + " kept)");
                    break cards; // offline: the rest waits too
                }
                note("action " + id + ": " + r.status + " (" + batch.size() + " ops)");
                if (r.status == 200) {
                    JsonObject answer = r.json();
                    Set<String> done = new LinkedHashSet<String>();
                    readStrings(answer.get("applied"), done);
                    readStrings(answer.get("duplicate"), done);
                    synchronized (this) {
                        for (int i = ops.size() - 1; i >= 0; i--) {
                            if (done.contains(ops.get(i).opId)) ops.remove(i);
                        }
                        saveOpsLocked();
                        HomeCard c = cards.get(id);
                        JsonElement f = answer.get("fields");
                        long dataRev = Util.num(answer, "data_rev", 0);
                        if (c != null && f != null && f.isJsonObject() && dataRev >= c.dataRev) {
                            cards.put(id, c.withFields(f.getAsJsonObject(), dataRev, Util.num(answer, "updated_at", 0)));
                            saveLocked();
                        }
                    }
                    changed();
                } else if (r.status == 400 || r.status == 404 || r.status == 409) {
                    drop(id, batch);
                } else {
                    break; // 429, 5xx: this card waits for the next drain
                }
            }
        }
        synchronized (this) {
            return ops.size();
        }
    }

    private void drop(String id, List<HomeOps.Op> batch) {
        synchronized (this) {
            for (int i = ops.size() - 1; i >= 0; i--) {
                HomeOps.Op op = ops.get(i);
                if (op.card.equals(id) && (batch == null || batch.contains(op))) ops.remove(i);
            }
            saveOpsLocked();
        }
        note("action " + id + ": ops dropped");
        changed();
    }

    private static void readStrings(JsonElement e, Set<String> into) {
        if (e == null || !e.isJsonArray()) return;
        for (JsonElement x : e.getAsJsonArray()) {
            if (x.isJsonPrimitive() && x.getAsJsonPrimitive().isString()) into.add(x.getAsString());
        }
    }

    // MARK: Debug

    private void note(String line) {
        synchronized (log) {
            log.add(clock.wallMs() + " " + line);
            while (log.size() > 40) log.remove(0);
        }
    }

    public synchronized String lastStatus() {
        return lastStatus;
    }

    public JsonObject debugState() {
        JsonObject o = new JsonObject();
        synchronized (this) {
            o.addProperty("feature", feature);
            o.addProperty("rev", rev);
            o.addProperty("fetchedAt", fetchedAt);
            o.addProperty("unauthorized", unauthorized);
            o.addProperty("lastStatus", lastStatus);
            o.addProperty("lastReason", lastReason);
            JsonArray list = new JsonArray();
            for (HomeCard c : cards.values()) {
                JsonObject x = new JsonObject();
                x.addProperty("id", c.id);
                x.addProperty("title", c.title);
                x.addProperty("template", c.template);
                x.addProperty("line", withOpsLocked(c).content().line());
                x.addProperty("data_rev", c.dataRev);
                list.add(x);
            }
            o.add("cards", list);
            o.add("ops", HomeOps.toJson(ops));
        }
        JsonArray l = new JsonArray();
        synchronized (log) {
            for (String s : log) l.add(s);
        }
        o.add("log", l);
        return o;
    }
}
