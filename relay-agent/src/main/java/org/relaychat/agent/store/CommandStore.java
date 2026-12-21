package org.relaychat.agent.store;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.AgentCommand;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What the session keeps across launches (iOS {@code RelayAgentBrowserStore}): this device's id (app-wide, for
 * claims), the phase of every claimed command (a relaunch reports it, {@code app_restarted}), the hand-overs bots wait on
 * (a relaunch ends them, {@code app_lost}), and the last 500 command ids seen (a WebSocket replay never runs one
 * twice). Small JSON values in the account's key-value store. Used from the session thread only.
 */
public final class CommandStore {
    public static final int SEEN_LIMIT = 500;
    static final String KEY_DEVICE = "agent_device_id";
    static final String KEY_PENDING = "agent_pending";
    static final String KEY_WAITS = "agent_person_waits";
    static final String KEY_SEEN = "agent_seen_ids";

    public enum Phase {
        QUEUED("queued", "waiting to run"),
        CONSENT("consent", "waiting for the person to allow the bot"),
        EXECUTING("executing", "running"),
        DELIVERING("delivering", "done, while its result was being sent");

        public final String wire;
        public final String description;

        Phase(String wire, String description) {
            this.wire = wire;
            this.description = description;
        }

        static Phase of(String wire) {
            for (Phase p : values()) {
                if (p.wire.equals(wire)) return p;
            }
            return QUEUED;
        }
    }

    /** A claimed command as saved: enough to answer it after a relaunch. */
    public static final class Pending {
        public final String id;
        public final Phase phase;
        /** The device's deadline on the wall clock (Unix ms), only for the relaunch report. */
        public final long deadlineWallMs;
        public final String action;
        public final String bot;
        public final String botUsername;
        public final String channel;
        public final int contractVersion;
        /** The command's task id ("" for the default task). */
        public final String task;

        Pending(String id, Phase phase, long deadlineWallMs, String action, String bot, String botUsername, String channel, int contractVersion) {
            this(id, phase, deadlineWallMs, action, bot, botUsername, channel, contractVersion, "");
        }

        Pending(String id, Phase phase, long deadlineWallMs, String action, String bot, String botUsername, String channel, int contractVersion, String task) {
            this.task = task != null ? task : "";
            this.id = id;
            this.phase = phase;
            this.deadlineWallMs = deadlineWallMs;
            this.action = action;
            this.bot = bot;
            this.botUsername = botUsername;
            this.channel = channel;
            this.contractVersion = contractVersion;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("phase", phase.wire);
            o.addProperty("deadline", deadlineWallMs);
            o.addProperty("action", action);
            o.addProperty("bot", bot);
            o.addProperty("botUsername", botUsername);
            o.addProperty("channel", channel);
            o.addProperty("contractVersion", contractVersion);
            if (!task.isEmpty()) o.addProperty("task", task);
            return o;
        }

        static Pending fromJson(JsonObject o) {
            return new Pending(str(o, "id"), Phase.of(str(o, "phase")), o.has("deadline") ? o.get("deadline").getAsLong() : 0L,
                    str(o, "action"), str(o, "bot"), str(o, "botUsername"), str(o, "channel"),
                    o.has("contractVersion") ? o.get("contractVersion").getAsInt() : 2, str(o, "task"));
        }

        /** The command as far as the relaunch report needs it, with its deadline on `clock`'s monotonic time. */
        public AgentCommand command(Clock clock) {
            long deadline = clock.elapsedMs() + (deadlineWallMs - clock.wallMs());
            return new AgentCommand(id, action, null, bot, botUsername, botUsername, channel, deadline, contractVersion, null, null, task, null);
        }
    }

    /** A hand-over (or a take-over record) a bot waits on: its end is posted to the plugin. */
    public static final class PersonWait {
        public final String id;
        public final String kind;
        public final String bot;
        public final String channel;
        /**
         * The hand-over command carried the plugin's {@code handover_declined}: I can't may end it {@code declined}
         * (review Important 8: kept with the hand-over, since I can't is tapped after the command ended).
         */
        public final boolean declinable;
        /** The task key ({@code <bot>/<task>}) whose person-control this is: Done, I can't, Give back, Stop end only its own. */
        public final String task;

        public PersonWait(String id, String kind, String bot, String channel) {
            this(id, kind, bot, channel, false);
        }

        public PersonWait(String id, String kind, String bot, String channel, boolean declinable) {
            this(id, kind, bot, channel, declinable, null);
        }

        public PersonWait(String id, String kind, String bot, String channel, boolean declinable, String task) {
            this.task = task != null ? task : (bot != null ? bot + "/" : "/");
            this.id = id;
            this.kind = kind;
            this.bot = bot;
            this.channel = channel;
            this.declinable = declinable;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("kind", kind);
            o.addProperty("bot", bot);
            o.addProperty("channel", channel);
            if (declinable) o.addProperty("declinable", true);
            o.addProperty("task", task);
            return o;
        }

        static PersonWait fromJson(JsonObject o) {
            return new PersonWait(str(o, "id"), str(o, "kind"), str(o, "bot"), str(o, "channel"),
                    o.has("declinable") && o.get("declinable").getAsBoolean(), str(o, "task"));
        }
    }

    private final KeyValueStore account;
    private final Clock clock;
    public final String deviceId;
    private final LinkedHashMap<String, Pending> pending = new LinkedHashMap<String, Pending>();
    private final LinkedHashMap<String, PersonWait> waits = new LinkedHashMap<String, PersonWait>();
    private final ArrayDeque<String> seen = new ArrayDeque<String>();
    private final Set<String> seenSet = new HashSet<String>();

    /** {@code account}: the account's store; {@code app}: the app-wide one (the device id is per install, as on iOS). */
    public CommandStore(KeyValueStore account, KeyValueStore app, Clock clock) {
        this.account = account;
        this.clock = clock;
        String id = app.get(KEY_DEVICE);
        if (id == null || id.isEmpty()) {
            id = "android-" + UUID.randomUUID().toString().toLowerCase();
            app.put(KEY_DEVICE, id);
        }
        this.deviceId = id;
        for (JsonElement e : array(account.get(KEY_PENDING))) {
            Pending p = Pending.fromJson(e.getAsJsonObject());
            if (p.id != null) pending.put(p.id, p);
        }
        for (JsonElement e : array(account.get(KEY_WAITS))) {
            PersonWait w = PersonWait.fromJson(e.getAsJsonObject());
            if (w.id != null) waits.put(w.id, w);
        }
        for (JsonElement e : array(account.get(KEY_SEEN))) {
            String id2 = e.getAsString();
            if (seenSet.add(id2)) seen.addLast(id2);
        }
    }

    // MARK: Seen ids

    /** Records the id; false when it was seen before (a replay). */
    public boolean markSeen(String id) {
        if (seenSet.contains(id)) {
            return false;
        }
        seen.addLast(id);
        seenSet.add(id);
        while (seen.size() > SEEN_LIMIT) {
            seenSet.remove(seen.removeFirst());
        }
        JsonArray a = new JsonArray();
        for (String s : seen) a.add(s);
        account.put(KEY_SEEN, a.toString());
        return true;
    }

    /**
     * The id may be delivered again (cloud hand-off, plugin 0.16.0): a claim refused {@code routed_elsewhere} is
     * published again with the same id when its site's route comes back to the phone.
     */
    public void forgetSeen(String id) {
        if (!seenSet.remove(id)) {
            return;
        }
        seen.remove(id);
        JsonArray a = new JsonArray();
        for (String s : seen) a.add(s);
        account.put(KEY_SEEN, a.toString());
    }

    public int seenCount() {
        return seen.size();
    }

    // MARK: Phases

    public void setPhase(Phase phase, AgentCommand command) {
        long wall = clock.wallMs() + (command.deadlineMs() - clock.elapsedMs());
        pending.put(command.id, new Pending(command.id, phase, wall, command.action, command.botUserId, command.botUsername, command.channelId, command.contractVersion, command.task));
        savePending();
    }

    /** The command is over on this device. */
    public void clearPhase(String id) {
        if (pending.remove(id) != null) {
            savePending();
        }
    }

    public Phase phase(String id) {
        Pending p = pending.get(id);
        return p != null ? p.phase : null;
    }

    public Map<String, String> phases() {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (Pending p : pending.values()) out.put(p.id, p.phase.wire);
        return out;
    }

    /** Everything the last launch left, removed from the store. */
    public List<Pending> takePending() {
        List<Pending> all = new ArrayList<Pending>(pending.values());
        pending.clear();
        savePending();
        return all;
    }

    // MARK: Hand-overs

    public void addPersonWait(PersonWait wait) {
        waits.put(wait.id, wait);
        saveWaits();
    }

    public List<PersonWait> takePersonWaits() {
        if (waits.isEmpty()) {
            return Collections.emptyList();
        }
        List<PersonWait> all = new ArrayList<PersonWait>(waits.values());
        waits.clear();
        ending.clear();
        saveWaits();
        return all;
    }

    /** One wait by id, removed (null when none): the phone's hand-over and the browser's end independently. */
    public PersonWait takePersonWait(String id) {
        PersonWait w = waits.remove(id);
        if (w != null) saveWaits();
        return w;
    }

    /**
     * The waits of one task ({@code <bot>/<task>}), removed from the store (the others stay). Waits marked ending
     * ({@link #endingPersonWaits}) are not taken again: their end is on its way.
     */
    public List<PersonWait> takePersonWaits(String task) {
        List<PersonWait> out = new ArrayList<PersonWait>();
        for (PersonWait w : new ArrayList<PersonWait>(waits.values())) {
            if (w.task.equals(task) && !ending.contains(w.id)) {
                out.add(w);
                waits.remove(w.id);
            }
        }
        if (!out.isEmpty()) saveWaits();
        return out;
    }

    /** Ids of waits whose end is owed (cloud-first: told once the page's return is committed). In memory only. */
    private final java.util.Set<String> ending = new java.util.HashSet<String>();

    /**
     * Cloud-first: the waits of one task whose end is owed but not sent yet (the page's return to the cloud is being
     * committed): they stay in the store, marked ending, so a relaunch still ends them {@code app_lost}; each goes with
     * {@link #removePersonWait} once its end was sent.
     */
    public List<PersonWait> endingPersonWaits(String task) {
        List<PersonWait> out = new ArrayList<PersonWait>();
        for (PersonWait w : waits.values()) {
            if (w.task.equals(task) && ending.add(w.id)) out.add(w);
        }
        return out;
    }

    /** A wait's end was sent (or given up): it leaves the store. */
    public void removePersonWait(String id) {
        ending.remove(id);
        if (waits.remove(id) != null) saveWaits();
    }

    public Map<String, String> personWaits() {
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (PersonWait w : waits.values()) out.put(w.id, w.kind);
        return out;
    }

    private void savePending() {
        JsonArray a = new JsonArray();
        for (Pending p : pending.values()) a.add(p.toJson());
        account.put(KEY_PENDING, a.toString());
    }

    private void saveWaits() {
        JsonArray a = new JsonArray();
        for (PersonWait w : waits.values()) a.add(w.toJson());
        account.put(KEY_WAITS, a.toString());
    }

    private static JsonArray array(String raw) {
        if (raw == null || raw.isEmpty()) {
            return new JsonArray();
        }
        try {
            JsonElement e = JsonParser.parseString(raw);
            return e.isJsonArray() ? e.getAsJsonArray() : new JsonArray();
        } catch (RuntimeException e) {
            return new JsonArray();
        }
    }

    private static String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && !e.isJsonNull() ? e.getAsString() : null;
    }
}
