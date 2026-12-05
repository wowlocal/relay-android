package org.relaychat.agent.agentcalls;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.PluginTransport;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;

/**
 * {@code relay.agent}: a bot app calling its bot through the plugin (docs/relay-agent-browser.md, "relay.agent", Device;
 * iOS {@code RelayAppAgent.swift}; plugin {@code agentcalls.go}). Answers the page's {@code POST /__relay/agent}
 * ({@code {op: tools|call|ask|tell|status, …}}) with {@code {ok, value, …}} or {@code {ok: false, error, detail}}:
 *
 * <ul>
 *   <li>{@code tools}, {@code call}, {@code ask}: a UUID per call, {@code POST /v2/app-calls?wait=20}, then
 *       {@code GET /v2/app-calls/{id}?wait=20} until it ends. A network failure or 5xx repeats the same request every
 *       2 s (the id never runs a call twice) until the call's time + 15 s ({@code network} / {@code timeout}). A refusal
 *       before the call was stored (503 {@code agent_unavailable}, 429 {@code rate_limited} with
 *       {@code retry_after_ms}, 400 {@code bad_args}, 404 {@code app_not_found}) is answered as the plugin worded it.</li>
 *   <li>The page going away ({@link Cancel}) cancels the call unless it writes {@code into} the app's data (that must
 *       still land); a call a worker already claimed runs to its end on the bot's side.</li>
 *   <li>{@code maxAge}: an ok answer is kept in {@link ResultCache}; the same call within maxAge answers from it.</li>
 *   <li>{@code tell}: {@link TellOutbox}. {@code status}: {@code GET /v2/app-calls/status?app_id=}.</li>
 * </ul>
 *
 * Blocking: the library calls {@link #respond} on the agent lane (never the session's lane: a call long-polls, §8.8).
 * Deadlines are on {@link Clock#elapsedMs} (§8.8); the cache and the outbox use wall time (they outlive the process).
 */
public final class AgentCalls {
    /** The page went away (an {@code AbortSignal}, the WebView destroyed). Checked between requests. */
    public interface Cancel {
        boolean isCancelled();
    }

    public static final Cancel NEVER = new Cancel() {
        @Override
        public boolean isCancelled() {
            return false;
        }
    };

    public static final long RETRY_MS = 2_000;
    public static final long GRACE_MS = 15_000;
    public static final int LONG_POLL_TIMEOUT_MS = 30_000;
    public static final int STATUS_TIMEOUT_MS = 10_000;
    public static final int CANCEL_TIMEOUT_MS = 10_000;

    private final PluginTransport transport;
    private final Clock clock;
    private final ResultCache cache;
    private final TellOutbox outbox;
    /** Where a cancel is posted (it never holds up the page's answer). */
    private final Executor background;
    private final Map<String, Integer> stats = new HashMap<String, Integer>();
    /** App tasks ({@link AppTasks}); null: the ops answer unsupported. */
    private volatile AppTasks tasks;
    private final List<String> log = new ArrayList<String>();

    public AgentCalls(PluginTransport transport, Clock clock, ResultCache cache, TellOutbox outbox, Executor background) {
        this.transport = transport;
        this.clock = clock;
        this.cache = cache;
        this.outbox = outbox;
        this.background = background;
    }

    public void setTasks(AppTasks tasks) {
        this.tasks = tasks;
    }

    public AppTasks tasks() {
        return tasks;
    }

    public ResultCache cache() {
        return cache;
    }

    public TellOutbox outbox() {
        return outbox;
    }

    /** Answers {@code POST /__relay/agent} of app {@code appId}; {@code body}: the request's bytes. */
    public AgentAnswer respond(String appId, byte[] body, Cancel cancel) {
        JsonObject descriptor = Util.parseObject(body);
        String op = Util.str(descriptor, "op");
        if (op == null) {
            return AgentAnswer.failure(400, AgentAnswer.BAD_ARGS, "relay.agent: the bridge sent no operation");
        }
        switch (op) {
            case "status":
                return status(appId);
            case "tell":
                count("tell");
                return outbox.tell(appId, descriptor);
            case "tools":
            case "call":
            case "ask":
                return call(appId, op, descriptor, cancel != null ? cancel : NEVER);
            case "task":
            case "task_status":
            case "task_list":
            case "task_cancel":
            case "task_open":
            case "task_policy": {
                AppTasks t = tasks;
                if (t == null) return AgentAnswer.failure(200, "unsupported", "app tasks are not available here");
                count(op);
                AgentAnswer a = t.respond(appId, op, descriptor);
                note(op + " " + appId + ": " + (a.ok() ? "ok" : a.error()));
                return a;
            }
            default:
                return AgentAnswer.failure(400, AgentAnswer.BAD_ARGS, "relay.agent: unknown operation " + op);
        }
    }

    private AgentAnswer status(String appId) {
        PluginTransport.Response r = transport.request("GET", "v2/app-calls/status?app_id=" + appId, null, STATUS_TIMEOUT_MS);
        if (r == null) {
            JsonObject value = new JsonObject();
            value.addProperty("agent", "unknown");
            value.addProperty("online", false);
            value.addProperty("reachable", false);
            value.addProperty("detail", "Relay could not reach the server");
            return ok(value);
        }
        JsonObject o = r.json();
        if (r.status != 200) {
            String error = Util.str(o, "error");
            String detail = Util.str(o, "detail");
            return AgentAnswer.failure(r.status, error != null ? error : "failed", detail != null ? detail : "status failed");
        }
        o.remove("ok");
        o.addProperty("reachable", true);
        return ok(o);
    }

    private static AgentAnswer ok(JsonObject value) {
        JsonObject out = new JsonObject();
        out.addProperty("ok", true);
        out.add("value", value);
        return AgentAnswer.json(200, out);
    }

    private AgentAnswer call(String appId, String kind, JsonObject descriptor, Cancel cancel) {
        long started = clock.elapsedMs();
        JsonObject body = new JsonObject();
        body.addProperty("app_id", appId);
        body.addProperty("kind", kind);
        body.addProperty("sent_at", clock.wallMs());
        String name = Util.str(descriptor, "name");
        if (kind.equals("tools")) {
            if (name != null && !name.isEmpty()) body.addProperty("name", name);
        } else if (kind.equals("call")) {
            if (name == null || name.isEmpty()) {
                return AgentAnswer.failure(400, AgentAnswer.BAD_ARGS, "relay.agent.call(name, args): name is the tool's name");
            }
            body.addProperty("name", name);
            JsonElement args = descriptor.get("args");
            body.add("args", args != null ? args.deepCopy() : new JsonObject());
        } else {
            String text = Util.str(descriptor, "text");
            if (text == null || text.isEmpty()) {
                return AgentAnswer.failure(400, AgentAnswer.BAD_ARGS, "relay.agent.ask(text, opts): text is required");
            }
            body.addProperty("text", text);
            JsonElement data = descriptor.get("data");
            if (data != null && !data.isJsonNull()) body.add("data", data.deepCopy());
            JsonElement schema = descriptor.get("schema");
            if (schema != null && schema.isJsonObject()) body.add("schema", schema.deepCopy());
        }
        String into = Util.str(descriptor, "into");
        if (into != null && into.isEmpty()) into = null;
        if (into != null) body.addProperty("into", into);
        long timeoutMs = Util.num(descriptor, "timeout", 0);
        if (timeoutMs > 0) body.addProperty("timeout_ms", timeoutMs);
        String label = kind + " " + appId + (name != null ? " " + name : "");
        // The result cache: the same call (op, tool or text, args, data, schema, into) within maxAge.
        long maxAge = Util.num(descriptor, "maxAge", 0);
        String cacheKey = null;
        if (maxAge > 0) {
            cacheKey = ResultCache.key(body);
            JsonObject cached = cache.get(cacheKey, maxAge, clock.wallMs());
            if (cached != null) {
                count("cached");
                note(label + ": from the cache, " + Util.num(cached, "age_ms", 0) + " ms old");
                return AgentAnswer.json(200, cached);
            }
        }
        String id = UUID.randomUUID().toString().toLowerCase(Locale.ROOT);
        body.addProperty("id", id);
        byte[] bytes = Util.toBytes(body);
        // How long the device waits: the call's own time plus the network.
        long callMs = timeoutMs > 0 ? timeoutMs : (kind.equals("tools") ? 20_000 : 60_000);
        long deadline = started + callMs + GRACE_MS;
        count(kind);
        boolean sent = false;
        JsonObject view = null;
        int lastStatus = 0;
        while (view == null) {
            if (cancel.isCancelled()) {
                return cancelled(id, into, label);
            }
            PluginTransport.Response r = sent
                    ? transport.request("GET", "v2/app-calls/" + id + "?wait=20", null, LONG_POLL_TIMEOUT_MS)
                    : transport.request("POST", "v2/app-calls?wait=20", bytes, LONG_POLL_TIMEOUT_MS);
            if (cancel.isCancelled()) {
                return cancelled(id, into, label);
            }
            if (r != null) {
                lastStatus = r.status;
                if (r.status == 200) {
                    view = r.json();
                } else if (r.status == 202) {
                    sent = true;
                } else if (r.status == 404 && sent) {
                    view = new JsonObject();
                    view.addProperty("error", AgentAnswer.TIMEOUT);
                    view.addProperty("detail", "the call is no longer known to the server");
                } else if (r.status >= 400 && r.status < 500 || r.status == 503) {
                    // Refused before it was stored: agent_unavailable (503), rate_limited (429), bad_args, app_not_found.
                    JsonObject failure = r.json();
                    failure.addProperty("ok", false);
                    if (!failure.has("error")) failure.addProperty("error", "http_" + r.status);
                    failure.addProperty("ms", clock.elapsedMs() - started);
                    count("refused");
                    note(label + ": refused " + r.status + " " + Util.str(failure, "error"));
                    return AgentAnswer.json(200, failure);
                }
            }
            if (view == null) {
                if (clock.elapsedMs() > deadline) {
                    note(label + ": no answer in time (last status " + lastStatus + ")");
                    JsonObject out = new JsonObject();
                    out.addProperty("ok", false);
                    out.addProperty("error", lastStatus == 0 ? AgentAnswer.NETWORK : AgentAnswer.TIMEOUT);
                    out.addProperty("detail", lastStatus == 0 ? "Relay could not reach the server" : "no answer in time");
                    out.addProperty("id", id);
                    return AgentAnswer.json(200, out);
                }
                if (r == null || r.status >= 500) {
                    try {
                        clock.sleep(RETRY_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return cancelled(id, into, label);
                    }
                }
            }
        }
        long ms = clock.elapsedMs() - started;
        JsonObject answer;
        JsonElement result = view.get("result");
        if ("done".equals(Util.str(view, "state")) && result != null && result.isJsonObject()) {
            answer = result.getAsJsonObject().deepCopy();
            if (!Util.bool(answer, "ok", false)) {
                answer.addProperty("ok", false);
                if (!answer.has("error")) answer.addProperty("error", "failed");
            }
        } else {
            answer = new JsonObject();
            answer.addProperty("ok", false);
            String error = Util.str(view, "error");
            String state = Util.str(view, "state");
            String detail = Util.str(view, "detail");
            answer.addProperty("error", error != null ? error : state != null ? state : "failed");
            answer.addProperty("detail", detail != null ? detail : "");
        }
        answer.addProperty("id", id);
        answer.addProperty("kind", kind);
        answer.addProperty("ms", ms);
        answer.addProperty("cached", false);
        if (view.has("into")) answer.add("into", view.get("into"));
        boolean ok = Util.bool(answer, "ok", false);
        if (ok) {
            count("ok");
            if (cacheKey != null) cache.put(cacheKey, answer, clock.wallMs());
        } else {
            count("failed");
        }
        note(label + ": " + (ok ? "ok" : Util.str(answer, "error")) + " in " + ms + " ms" + (into != null ? ", into " + into : ""));
        return AgentAnswer.json(200, answer);
    }

    /**
     * The page went away while a call ran: one no worker claimed yet is cancelled ({@code POST …/cancel}, in the
     * background), unless it writes {@code into} the app's data.
     */
    private AgentAnswer cancelled(final String id, String into, String label) {
        count("cancelled");
        if (into != null) {
            note(label + ": the page went away; the call goes on (into)");
        } else {
            note(label + ": the page went away; cancelling");
            background.execute(new Runnable() {
                @Override
                public void run() {
                    transport.request("POST", "v2/app-calls/" + id + "/cancel", Util.utf8("{}"), CANCEL_TIMEOUT_MS);
                }
            });
        }
        return AgentAnswer.failure(499, AgentAnswer.CANCELLED, "the page went away");
    }

    private synchronized void count(String key) {
        Integer n = stats.get(key);
        stats.put(key, n == null ? 1 : n + 1);
    }

    public synchronized int stat(String key) {
        Integer n = stats.get(key);
        return n == null ? 0 : n;
    }

    private synchronized void note(String text) {
        log.add(text);
        while (log.size() > 80) log.remove(0);
    }

    /** The debug state's {@code agent} (without presence: {@code PresencePolicy.debugState}). */
    public synchronized JsonObject debugState() {
        JsonObject o = outbox.debugState();
        o.addProperty("cacheEntries", cache.size());
        JsonObject s = new JsonObject();
        for (Map.Entry<String, Integer> e : new java.util.TreeMap<String, Integer>(stats).entrySet()) s.addProperty(e.getKey(), e.getValue());
        o.add("stats", s);
        com.google.gson.JsonArray l = new com.google.gson.JsonArray();
        for (String line : log) l.add(line);
        o.add("callLog", l);
        return o;
    }
}
