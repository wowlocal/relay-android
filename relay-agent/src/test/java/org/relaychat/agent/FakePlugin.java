package org.relaychat.agent;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.relaychat.agent.wire.AgentCommand;
import org.relaychat.agent.wire.PluginEvents;
import org.relaychat.agent.wire.PluginTransport;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The plugin's contract v2 command records as the device sees them (a client-side model of
 * {@code infra/relay-browser/server/commands.go}, checked by the same cases as its {@code v2_test.go}): sent → claimed
 * (the first ack within the ack window) → done (one result, the same bytes again are fine), expiry judged when a request
 * arrives, cancel before and after the claim, v1 acks, and hand-over ends. Sessions subscribe as devices.
 */
public final class FakePlugin {
    public static final String BOT = "botbotbotbotbotbotbotbotbo";
    public static final String CHANNEL = "chanchanchanchanchanchanch";

    public static final class Record {
        public final String id;
        public String state = "sent";
        public String claimedBy;
        public long ackBy;
        public long deadline;
        public boolean cancelRequested;
        public byte[] result;
        public int clientVersion = 2;
        public int contractVersion = 2;
        public final List<String> requests = new ArrayList<String>();

        Record(String id) {
            this.id = id;
        }

        public JsonObject resultJson() {
            return result == null ? null : JsonParser.parseString(new String(result, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    final Map<String, Record> records = Collections.synchronizedMap(new HashMap<String, Record>());
    /** Cloud hand-off (plugin 0.16.0): while set, every ack is refused 409 {@code routed_elsewhere}. */
    public volatile boolean routedElsewhere;
    /** A non-empty queue offers cloud-first consent and scripts the cloud-start replies. */
    public final java.util.Queue<Integer> consentStarts = new java.util.concurrent.ConcurrentLinkedQueue<Integer>();
    /** The command events as published, by id (a held command is published again with the same id). */
    public final Map<String, JsonObject> commandEvents = Collections.synchronizedMap(new HashMap<String, JsonObject>());
    final List<PluginEvents.Listener> devices = new CopyOnWriteArrayList<PluginEvents.Listener>();
    public final List<String> log = Collections.synchronizedList(new ArrayList<String>());
    /** The server's EvalAllowedSites (parsed). */
    public volatile List<String> evalAllowedSites = new ArrayList<String>(java.util.Arrays.asList("shop.example"));
    public final Map<String, String> handoverEnds = Collections.synchronizedMap(new HashMap<String, String>());
    /** Every hand-over end posted, in order: "id state status" (the declined fallback's two posts). */
    public final List<String> handoverPosts = Collections.synchronizedList(new ArrayList<String>());
    /** The last end body posted per hand-over id (cloud-first's {@code auto}). */
    public final Map<String, String> handoverBodies = Collections.synchronizedMap(new HashMap<String, String>());
    /**
     * Plugin 0.8.2 (the iOS worktree's infra/relay-browser/server: commands.go {@code pluginFeatures}, handover.go
     * {@code handOverEnds}): every command event carries {@code features: ["handover_declined"]} and the hand-over end
     * state {@code declined} is known. False is 0.8.1 (mmdev): no {@code features}, and {@code declined} answers 400
     * bad_request ("state is one of …").
     */
    public volatile boolean v082;
    /** The hand-over end answers this status instead (a 401/403/404 must never become done). */
    public volatile int handoverEndStatus;
    /** How long each hand-over end POST takes (0: at once). */
    public volatile long handoverEndDelayMs;

    public void subscribe(PluginEvents.Listener device) {
        devices.add(device);
    }

    public Record record(String id) {
        return records.get(id);
    }

    long now() {
        return System.currentTimeMillis();
    }

    /** The bot's {@code POST /v2/commands}: the record and the {@code command} event to every device of the person. */
    /** The bot that sends the next commands (another bot of the same person: §7's "other bots"). */
    public volatile String bot = BOT;

    /** Parallel tasks (plugin 0.9.0): the next commands' {@code task} and {@code task_title} (null: none). */
    public volatile String task;
    public volatile String taskTitle;
    /** Every ack body the devices sent (their {@code features}). */
    public final List<String> ackBodies = Collections.synchronizedList(new ArrayList<String>());

    /** One command of {@code bot}'s task {@code task} (null: the default task). */
    public synchronized Record sendTask(String id, String bot, String task, String title, String action, JsonObject args, long timeoutMs) {
        String b = this.bot, t = this.task, tt = this.taskTitle;
        this.bot = bot;
        this.task = task;
        this.taskTitle = title;
        try {
            return send(id, action, args, timeoutMs);
        } finally {
            this.bot = b;
            this.task = t;
            this.taskTitle = tt;
        }
    }

    public Record send(String id, String action, JsonObject args, long timeoutMs, long ackWindowMs, int contractVersion) {
        Record r = new Record(id);
        r.deadline = now() + timeoutMs;
        r.ackBy = now() + Math.min(ackWindowMs, timeoutMs);
        r.contractVersion = contractVersion;
        records.put(id, r);
        JsonObject data = new JsonObject();
        data.addProperty("id", id);
        data.addProperty("action", action);
        data.addProperty("args", (args != null ? args : new JsonObject()).toString());
        data.addProperty("bot_user_id", bot);
        data.addProperty("bot_username", "agent-browser");
        data.addProperty("bot_display_name", "Agent Browser");
        data.addProperty("channel_id", CHANNEL);
        data.addProperty("deadline", r.deadline);
        data.addProperty("ack_by", r.ackBy);
        if (contractVersion >= 2) {
            data.addProperty("contract_version", contractVersion);
        }
        if (task != null) data.addProperty("task", task);
        if (taskTitle != null) data.addProperty("task_title", taskTitle);
        if (v082 || !consentStarts.isEmpty()) {
            com.google.gson.JsonArray features = new com.google.gson.JsonArray();
            features.add("handover_declined");
            if (!consentStarts.isEmpty()) {
                data.addProperty("cloud_first", true);
                features.add("cloud_consent_start");
            }
            data.add("features", features);
        }
        if (action.equals("eval")) {
            // The server's EvalAllowedSites, sent with eval commands only.
            com.google.gson.JsonArray sites = new com.google.gson.JsonArray();
            for (String site : evalAllowedSites) sites.add(site);
            data.add("eval_allowed_sites", sites);
        }
        commandEvents.put(id, data);
        publish(AgentCommand.COMMAND_EVENT, data);
        return r;
    }

    public Record send(String id, String action, JsonObject args, long timeoutMs) {
        return send(id, action, args, timeoutMs, 8_000, 2);
    }

    /** A WebSocket replay of an event already sent. */
    public void publish(String name, JsonObject data) {
        for (PluginEvents.Listener d : devices) {
            d.onEvent(name, data);
        }
    }

    /** The bot's {@code POST /v2/commands/{id}/cancel}. */
    public synchronized String cancel(String id) {
        Record r = records.get(id);
        settle(r);
        JsonObject data = new JsonObject();
        data.addProperty("id", id);
        if (r.state.equals("sent")) {
            r.state = "cancelled";
            publish(AgentCommand.RESOLVED_EVENT, data);
            return "cancelled_before_run";
        }
        if (r.state.equals("claimed")) {
            r.cancelRequested = true;
            publish(AgentCommand.CANCEL_EVENT, data);
            return "cancel_requested_running";
        }
        return "already_finished";
    }

    /** Expiry is judged by whoever reads the record after its time. */
    void settle(Record r) {
        if (r.state.equals("sent") && now() > r.ackBy) {
            r.state = "expired";
        } else if (r.state.equals("claimed") && now() > r.deadline) {
            r.state = "expired";
        }
    }

    /** The device's requests. */
    public PluginTransport transport(final String device) {
        return new PluginTransport() {
            @Override
            public Response request(String method, String path, byte[] body, int timeoutMs) {
                long hold = handoverEndDelayMs;
                if (hold > 0 && path.contains("handovers/")) {
                    // A slow hand-over end POST (outside the plugin's lock: other requests go on meanwhile).
                    try {
                        Thread.sleep(hold);
                    } catch (InterruptedException ignore) {
                        Thread.currentThread().interrupt();
                    }
                }
                return handle(device, method, path, body);
            }
        };
    }

    synchronized PluginTransport.Response handle(String device, String method, String path, byte[] body) {
        log.add(device + " " + method + " " + path);
        String[] parts = path.split("\\?")[0].split("/");
        List<String> p = Arrays.asList(parts);
        if (p.size() >= 4 && p.get(1).equals("handovers") && p.get(3).equals("end")) {
            JsonObject b = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
            String state = b.get("state").getAsString();
            handoverBodies.put(p.get(2), b.toString());
            if (handoverEndStatus != 0) {
                handoverPosts.add(p.get(2) + " " + state + " " + handoverEndStatus);
                return json(handoverEndStatus, "{\"error\":\"not_found\"}");
            }
            java.util.Set<String> known = new java.util.HashSet<String>(Arrays.asList("done", "stopped", "browser_closed", "app_lost"));
            if (v082) known.add("declined");
            if (!known.contains(state)) {
                handoverPosts.add(p.get(2) + " " + state + " 400");
                return json(400, "{\"error\":\"bad_request\",\"detail\":\"state is one of done, declined, stopped, browser_closed, app_lost\"}");
            }
            handoverPosts.add(p.get(2) + " " + state + " 200");
            handoverEnds.put(p.get(2), state);
            if (b.has("local_only") && b.get("local_only").getAsBoolean()) {
                JsonObject reply = new JsonObject();
                reply.addProperty("id", p.get(2));
                reply.addProperty("state", state);
                reply.add("task", b.get("task"));
                reply.add("bot", b.get("bot_user_id"));
                reply.add("channel", b.get("channel_id"));
                reply.add("local_device", b.get("device_id"));
                return json(200, reply.toString());
            }
            return json(200, "{\"state\":\"" + state + "\"}");
        }
        if (p.size() < 4 || !p.get(1).equals("commands")) {
            return json(404, "{}");
        }
        Record r = records.get(p.get(2));
        if (r == null) {
            return json(404, "{\"error\":\"not_found\"}");
        }
        r.requests.add(device + " " + p.get(0) + "/" + p.get(3));
        settle(r);
        String op = p.get(3);
        if (op.equals("cloud-start") && method.equals("POST")) {
            if (r.claimedBy == null || !path.endsWith("?device_id=" + r.claimedBy)) return json(409, "{}");
            Integer status = consentStarts.poll();
            return status == null ? json(500, "{}") : json(status, "{}");
        }
        if (p.get(0).equals("v1")) {
            if (op.equals("ack")) {
                if (r.state.equals("sent")) {
                    r.state = "claimed";
                    r.claimedBy = "v1";
                    r.clientVersion = 1;
                }
                return json(204, "");
            }
            if (op.equals("result")) {
                if (r.state.equals("claimed") && r.result == null) {
                    r.result = body;
                    r.state = "done";
                    return json(204, "");
                }
                return json(409, "{\"error\":\"" + r.state + "\"}");
            }
        }
        if (op.equals("ack")) {
            JsonObject b = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
            ackBodies.add(b.toString());
            if (!b.has("device_id")) {
                return json(400, "{\"error\":\"bad_args\"}");
            }
            String dev = b.get("device_id").getAsString();
            if (routedElsewhere && r.state.equals("sent")) {
                return json(409, "{\"ok\":false,\"error\":\"routed_elsewhere\"}");
            }
            if (r.state.equals("sent")) {
                r.state = "claimed";
                r.claimedBy = dev;
            }
            if (r.state.equals("claimed")) {
                if (!dev.equals(r.claimedBy)) {
                    return json(409, "{\"error\":\"claimed_by_other_device\"}");
                }
                return json(200, "{\"ok\":true,\"remaining_ms\":" + Math.max(0, r.deadline - now()) + ",\"cancel_requested\":" + r.cancelRequested + "}");
            }
            return json(409, "{\"error\":\"" + r.state + "\"}");
        }
        if (op.equals("result")) {
            String dev = path.contains("device_id=") ? path.substring(path.indexOf("device_id=") + 10) : "";
            if (r.state.equals("done") && dev.equals(r.claimedBy) && Arrays.equals(r.result, body)) {
                return json(204, "");
            }
            if (!r.state.equals("claimed") || !dev.equals(r.claimedBy)) {
                return json(409, "{\"error\":\"" + r.state + "\"}");
            }
            r.result = body;
            r.state = "done";
            JsonObject data = new JsonObject();
            data.addProperty("id", r.id);
            data.addProperty("reason", "answered");
            return json(204, "");
        }
        return json(404, "{}");
    }

    static PluginTransport.Response json(int status, String body) {
        return new PluginTransport.Response(status, body.getBytes(StandardCharsets.UTF_8));
    }
}
