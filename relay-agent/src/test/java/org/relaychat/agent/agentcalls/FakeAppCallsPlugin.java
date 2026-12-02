package org.relaychat.agent.agentcalls;

import com.google.gson.JsonObject;

import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.wire.PluginTransport;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The plugin's app calls as the device sees them, a client-side model of {@code agentcalls.go} checked by the cases of
 * {@code agentcalls_test.go}: {@code pending → claimed → done}, a call (not a tell) no worker claims within 10 s ends
 * {@code expired / no_worker} ({@code agent_unavailable}), the deadline ends it {@code timeout}, the same id again answers
 * the stored call ({@code duplicate}), cancel before the claim, 503 at once without a polling worker, 429 per app and
 * minute, presence. A long poll ({@code ?wait=20}) moves the shared {@link ManualClock} to the next event or the end of
 * the wait, as the real request would take that long.
 */
public final class FakeAppCallsPlugin implements PluginTransport {
    /** What the bot's worker does with each new call. */
    public static final class Worker {
        /** Claims this long after the call is stored (-1: never). */
        public long claimAfterMs = 300;
        /** Posts the result this long after the claim (-1: never). */
        public long resultAfterMs = 700;
        /** The result's JSON for a call ({@code {ok, value}}). */
        public String result = "{\"ok\":true,\"value\":42}";
    }

    static final class Call {
        String id;
        String kind;
        String app;
        String state = "pending";
        String reason;
        String into;
        long created;
        long claimBy;
        long deadline;
        long claimAt = -1;
        long resultAt = -1;
        String result;
        JsonObject request;
    }

    final ManualClock clock;
    public final Worker worker = new Worker();
    /** Whether the bot's worker polls now (503 agent_unavailable otherwise). */
    public volatile boolean online = true;
    public final Map<String, Call> calls = new LinkedHashMap<String, Call>();
    public final List<String> requests = Collections.synchronizedList(new ArrayList<String>());
    /** The next requests get no answer (network). */
    public int dropNext;
    /** The next requests answer this status (e.g. 502) before reaching the store. */
    public int failNextStatus;
    public int failNextCount;
    /** The next creations answer 429. */
    public int rateLimitNext;
    /** Tells delivered to the worker, by id (each must be 1). */
    public final Map<String, Integer> tellsDelivered = new HashMap<String, Integer>();
    /** Presence posts and their device ids. */
    public final List<String> presence = Collections.synchronizedList(new ArrayList<String>());
    public long claimWindowMs = 10_000;

    public FakeAppCallsPlugin(ManualClock clock) {
        this.clock = clock;
    }

    public int count(String prefix) {
        int n = 0;
        synchronized (requests) {
            for (String r : requests) if (r.startsWith(prefix)) n++;
        }
        return n;
    }

    @Override
    public synchronized Response request(String method, String path, byte[] body, int timeoutMs) {
        requests.add(method + " " + path);
        if (dropNext > 0) {
            dropNext--;
            // The request took its read timeout before failing.
            clock.advance(1000);
            return null;
        }
        if (failNextCount > 0) {
            failNextCount--;
            return json(failNextStatus, "{\"ok\":false,\"error\":\"bad_gateway\"}");
        }
        String bare = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
        long wait = path.contains("wait=20") ? 20_000 : 0;
        if (method.equals("POST") && bare.equals("v2/presence")) {
            presence.add(Util.str(Util.parseObject(body), "device_id"));
            return json(200, "{\"ok\":true,\"settled\":[\"w1\"]}");
        }
        if (method.equals("GET") && bare.equals("v2/app-calls/status")) {
            return json(200, "{\"ok\":true,\"app\":\"water\",\"agent\":\"" + (online ? "online" : "offline") + "\",\"online\":" + online
                    + ",\"last_poll_ms_ago\":12,\"bot_user_id\":\"bot\",\"bot_username\":\"water-bot\"}");
        }
        if (method.equals("POST") && bare.equals("v2/app-calls")) {
            JsonObject in = Util.parseObject(body);
            String id = Util.str(in, "id");
            Call existing = calls.get(id);
            if (existing != null) {
                return await(existing, wait, true);
            }
            String kind = Util.str(in, "kind");
            if (Util.str(in, "app_id").equals("gone")) {
                return json(404, "{\"ok\":false,\"error\":\"app_not_found\",\"detail\":\"no such app\"}");
            }
            if (!"tell".equals(kind) && !online) {
                return json(503, "{\"ok\":false,\"error\":\"agent_unavailable\",\"detail\":\"the bot's Hermes is not reachable\",\"last_poll_ms_ago\":40000}");
            }
            if (rateLimitNext > 0) {
                rateLimitNext--;
                return json(429, "{\"ok\":false,\"error\":\"rate_limited\",\"detail\":\"this app made too many calls this minute\",\"retry_after_ms\":41000}");
            }
            Call c = new Call();
            c.id = id;
            c.kind = kind;
            c.app = Util.str(in, "app_id");
            c.into = Util.str(in, "into");
            c.request = in;
            c.created = clock.wallMs();
            long timeout = "tools".equals(kind) ? 20_000 : "tell".equals(kind) ? 24 * 3600_000L : 60_000;
            long asked = Util.num(in, "timeout_ms", 0);
            if (asked > 0 && !"tell".equals(kind)) timeout = Math.min(Math.max(asked, 2000), "ask".equals(kind) ? 180_000 : 600_000);
            c.deadline = c.created + timeout;
            c.claimBy = "tell".equals(kind) ? c.deadline : c.created + Math.min(claimWindowMs, timeout);
            if (worker.claimAfterMs >= 0) {
                c.claimAt = c.created + worker.claimAfterMs;
                if (worker.resultAfterMs >= 0) c.resultAt = c.claimAt + worker.resultAfterMs;
            }
            c.result = worker.result;
            calls.put(id, c);
            if ("tell".equals(kind)) {
                Integer n = tellsDelivered.get(id);
                tellsDelivered.put(id, n == null ? 1 : n + 1);
            }
            return await(c, wait, false);
        }
        if (bare.startsWith("v2/app-calls/")) {
            String[] parts = bare.substring("v2/app-calls/".length()).split("/");
            Call c = calls.get(parts[0]);
            if (c == null) {
                return json(404, "{\"ok\":false,\"error\":\"not_found\"}");
            }
            if (method.equals("GET") && parts.length == 1) {
                return await(c, wait, false);
            }
            if (method.equals("POST") && parts.length == 2 && parts[1].equals("cancel")) {
                settle(c);
                String outcome = c.state.equals("pending") ? "cancelled_before_run" : c.state.equals("claimed") ? "running" : "already_finished";
                if (c.state.equals("pending")) {
                    c.state = "cancelled";
                    c.reason = "cancelled";
                }
                return json(200, "{\"ok\":true,\"id\":\"" + c.id + "\",\"outcome\":\"" + outcome + "\",\"state\":\"" + c.state + "\"}");
            }
        }
        return json(404, "{\"ok\":false,\"error\":\"not_found\"}");
    }

    /** settleCall in agentcalls.go. */
    void settle(Call c) {
        long now = clock.wallMs();
        if (c.state.equals("pending") && c.claimAt >= 0 && now >= c.claimAt && c.claimAt < c.claimBy && c.claimAt < c.deadline) {
            c.state = "claimed";
        }
        if (c.state.equals("claimed")) {
            if (c.resultAt >= 0 && now >= c.resultAt && c.resultAt < c.deadline) {
                c.state = "done";
            } else if (now >= c.deadline) {
                c.state = "expired";
                c.reason = "timeout";
            }
        } else if (c.state.equals("pending")) {
            if (now >= c.deadline) {
                c.state = "expired";
                c.reason = "timeout";
            } else if (now >= c.claimBy) {
                c.state = "expired";
                c.reason = "no_worker";
            }
        }
    }

    boolean terminal(Call c) {
        return c.state.equals("done") || c.state.equals("expired") || c.state.equals("cancelled");
    }

    /** awaitCall: waits up to {@code wait} (moving the clock) for the call to end, then callView. */
    Response await(Call c, long wait, boolean duplicate) {
        long end = clock.wallMs() + wait;
        settle(c);
        while (!terminal(c) && clock.wallMs() < end) {
            long next = end;
            for (long t : new long[]{c.claimAt, c.resultAt, c.claimBy, c.deadline}) {
                if (t > clock.wallMs() && t < next) next = t;
            }
            clock.advance(next - clock.wallMs());
            settle(c);
        }
        JsonObject view = new JsonObject();
        view.addProperty("id", c.id);
        view.addProperty("state", c.state);
        view.addProperty("kind", c.kind);
        if (duplicate) view.addProperty("duplicate", true);
        if (c.state.equals("done")) {
            view.add("result", Util.parseObject(c.result));
            if (c.into != null) {
                JsonObject into = new JsonObject();
                into.addProperty("key", c.into);
                into.addProperty("written", true);
                view.add("into", into);
            }
            return json(200, Util.toJson(view));
        }
        if (c.state.equals("expired")) {
            view.addProperty("reason", c.reason);
            view.addProperty("error", c.reason.equals("no_worker") ? "agent_unavailable" : "timeout");
            view.addProperty("detail", c.reason.equals("no_worker") ? "the bot's Hermes did not pick the call up" : "the bot did not answer in time");
            return json(200, Util.toJson(view));
        }
        if (c.state.equals("cancelled")) {
            view.addProperty("error", "cancelled");
            view.addProperty("detail", "the call was cancelled before the bot ran it");
            return json(200, Util.toJson(view));
        }
        view.addProperty("claimed", c.state.equals("claimed"));
        view.addProperty("remaining_ms", Math.max(0, c.deadline - clock.wallMs()));
        return json(202, Util.toJson(view));
    }

    static Response json(int status, String body) {
        return new Response(status, Util.utf8(body));
    }
}
