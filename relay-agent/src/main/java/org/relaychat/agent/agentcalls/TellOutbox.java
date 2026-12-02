package org.relaychat.agent.agentcalls;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.PluginTransport;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executor;

/**
 * relay.agent's {@code tell} (iOS {@code RelayAppAgent} "tell and the outbox"): written to the account's outbox
 * ({@code relay-apps/<account>/agent-outbox.json}) first and answered at once ({@code {queued, id}}), then sent with
 * {@code POST /v2/app-calls?wait=0}: right away and on every trigger ({@code PresencePolicy}). Each tell keeps its id, so
 * a replay after a relaunch is never delivered twice (the plugin answers the same id with the stored call). 429, 5xx
 * and no network keep it; any other refusal (a deleted app, bad data) drops it; older than 24 h it is dropped.
 */
public final class TellOutbox {
    public static final int LIMIT = 500;
    public static final long LIFETIME_MS = 24L * 3600 * 1000;
    public static final int MAX_DATA_BYTES = 512 * 1024;
    public static final int SEND_TIMEOUT_MS = 15_000;

    /** One tell waiting to be sent. */
    public static final class Item {
        public final String id;
        public final String app;
        public final String event;
        /** The event's data (null: none). */
        public final JsonElement data;
        /** Wall ms when the page told it. */
        public final long sentAt;
        public final int attempts;

        Item(String id, String app, String event, JsonElement data, long sentAt, int attempts) {
            this.id = id;
            this.app = app;
            this.event = event;
            this.data = data;
            this.sentAt = sentAt;
            this.attempts = attempts;
        }

        JsonObject toJson() {
            JsonObject o = new JsonObject();
            o.addProperty("id", id);
            o.addProperty("app", app);
            o.addProperty("event", event);
            if (data != null) o.add("data", data);
            o.addProperty("sentAt", sentAt);
            o.addProperty("attempts", attempts);
            return o;
        }
    }

    private final PluginTransport transport;
    private final FileStore files;
    private final String path;
    private final Clock clock;
    private final Executor executor;
    private final List<Item> items = new ArrayList<Item>();
    private final List<String> log = new ArrayList<String>();
    private boolean flushing;
    private boolean flushAgain;
    private boolean hold;
    private int sentTotal;
    private int droppedTotal;

    /** {@code executor}: where a flush started by a tell runs (the agent lane). */
    public TellOutbox(PluginTransport transport, FileStore files, String path, Clock clock, Executor executor) {
        this.transport = transport;
        this.files = files;
        this.path = path;
        this.clock = clock;
        this.executor = executor;
        byte[] raw = files.read(path);
        if (raw != null) {
            try {
                JsonElement e = com.google.gson.JsonParser.parseString(Util.string(raw));
                if (e.isJsonArray()) {
                    for (JsonElement v : e.getAsJsonArray()) {
                        if (!v.isJsonObject()) continue;
                        JsonObject o = v.getAsJsonObject();
                        String id = Util.str(o, "id");
                        String app = Util.str(o, "app");
                        String event = Util.str(o, "event");
                        if (id != null && app != null && event != null) {
                            items.add(new Item(id, app, event, o.get("data"), Util.num(o, "sentAt", 0), (int) Util.num(o, "attempts", 0)));
                        }
                    }
                }
            } catch (RuntimeException ignored) {
            }
        }
    }

    /** {@code relay.agent.tell(event, data)} of app {@code appId}: queued (and a send started), or refused. */
    public AgentAnswer tell(String appId, JsonObject descriptor) {
        String event = Util.str(descriptor, "event");
        if (event == null || event.isEmpty() || Util.length(event) > 64) {
            return AgentAnswer.failure(400, AgentAnswer.BAD_ARGS, "relay.agent.tell(event, data): event is a short name (at most 64 characters)");
        }
        JsonElement data = descriptor.get("data");
        if (data != null && data.isJsonNull()) {
            data = null;
        }
        if (data != null && Util.toBytes(data).length > MAX_DATA_BYTES) {
            return AgentAnswer.failure(400, AgentAnswer.BAD_ARGS, "relay.agent.tell: data must be JSON, at most 512 KB");
        }
        Item item;
        synchronized (this) {
            if (items.size() >= LIMIT) {
                return AgentAnswer.failure(429, AgentAnswer.RATE_LIMITED, "the outbox is full (" + LIMIT + " events wait to be sent)");
            }
            item = new Item(UUID.randomUUID().toString().toLowerCase(java.util.Locale.ROOT), appId, event,
                    data != null ? data.deepCopy() : null, clock.wallMs(), 0);
            items.add(item);
            save();
            note("tell " + appId + " " + event + ": queued (" + items.size() + " in the outbox" + (hold ? ", held" : "") + ")");
        }
        flushLater("tell");
        JsonObject value = new JsonObject();
        value.addProperty("queued", true);
        value.addProperty("id", item.id);
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.add("value", value);
        out.addProperty("id", item.id);
        out.addProperty("kind", "tell");
        return AgentAnswer.json(200, out);
    }

    /** Starts a send on the executor. */
    public void flushLater(final String reason) {
        executor.execute(new Runnable() {
            @Override
            public void run() {
                flush(reason);
            }
        });
    }

    /** Sends what the outbox holds (blocking). A flush while one runs makes it go round once more, and returns. */
    public void flush(String reason) {
        synchronized (this) {
            if (flushing) {
                flushAgain = true;
                return;
            }
            flushing = true;
        }
        try {
            while (true) {
                synchronized (this) {
                    flushAgain = false;
                }
                flushOnce(reason);
                synchronized (this) {
                    if (!flushAgain) break;
                }
            }
        } finally {
            synchronized (this) {
                flushing = false;
            }
        }
    }

    private void flushOnce(String reason) {
        List<Item> pending;
        synchronized (this) {
            if (hold || items.isEmpty()) return;
            pending = new ArrayList<Item>(items);
        }
        long now = clock.wallMs();
        int sent = 0;
        int dropped = 0;
        for (Item item : pending) {
            if (now - item.sentAt > LIFETIME_MS) {
                remove(item.id);
                dropped++;
                continue;
            }
            JsonObject body = new JsonObject();
            body.addProperty("id", item.id);
            body.addProperty("app_id", item.app);
            body.addProperty("kind", "tell");
            body.addProperty("event", item.event);
            body.addProperty("sent_at", item.sentAt);
            if (item.data != null) body.add("data", item.data);
            PluginTransport.Response r = transport.request("POST", "v2/app-calls?wait=0", Util.toBytes(body), SEND_TIMEOUT_MS);
            if (r == null) {
                bump(item.id);
                note("outbox (" + reason + "): the server is unreachable; " + size() + " wait");
                return;
            }
            if (r.status == 200 || r.status == 202) {
                remove(item.id);
                sent++;
            } else if (r.status == 429 || r.status >= 500) {
                bump(item.id);
                note("outbox (" + reason + "): " + r.status + ", later; " + size() + " wait");
                return;
            } else {
                // Refused for good (the app was deleted, bad data): it would never go through.
                remove(item.id);
                dropped++;
                String error = Util.str(r.json(), "error");
                note("outbox (" + reason + "): " + item.event + " refused " + r.status + " " + (error != null ? error : ""));
            }
        }
        synchronized (this) {
            sentTotal += sent;
            droppedTotal += dropped;
        }
        note("outbox (" + reason + "): sent " + sent + ", dropped " + dropped + ", " + size() + " left");
    }

    private synchronized void remove(String id) {
        for (int i = 0; i < items.size(); i++) {
            if (items.get(i).id.equals(id)) {
                items.remove(i);
                save();
                return;
            }
        }
    }

    private synchronized void bump(String id) {
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            if (it.id.equals(id)) {
                items.set(i, new Item(it.id, it.app, it.event, it.data, it.sentAt, it.attempts + 1));
                save();
                return;
            }
        }
    }

    private void save() {
        JsonArray a = new JsonArray();
        for (Item it : items) a.add(it.toJson());
        files.write(path, Util.toBytes(a));
    }

    public synchronized int size() {
        return items.size();
    }

    public synchronized List<Item> items() {
        return new ArrayList<Item>(items);
    }

    /** DEBUG {@code agent-hold}: tells stay in the outbox and are not sent. */
    public synchronized void setHold(boolean hold) {
        this.hold = hold;
    }

    public synchronized boolean isHeld() {
        return hold;
    }

    private synchronized void note(String text) {
        log.add(text);
        while (log.size() > 80) log.remove(0);
    }

    public synchronized JsonObject debugState() {
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        for (Item it : items) {
            JsonObject e = new JsonObject();
            e.addProperty("id", it.id);
            e.addProperty("app", it.app);
            e.addProperty("event", it.event);
            e.addProperty("sent_at", it.sentAt);
            e.addProperty("attempts", it.attempts);
            a.add(e);
        }
        o.add("outbox", a);
        o.addProperty("holdOutbox", hold);
        o.addProperty("sent", sentTotal);
        o.addProperty("dropped", droppedTotal);
        JsonArray l = new JsonArray();
        for (String line : log) l.add(line);
        o.add("log", l);
        return o;
    }
}
