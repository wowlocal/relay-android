package org.relaychat.agent.agentcalls;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.wire.PluginTransport;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * App tasks (docs/relay-widget-tasks.md in the iOS repo; iOS {@code RelayAppTasks.swift}): {@code relay.agent.task(spec)}
 * and its functions, forwarded to the plugin's {@code /v2/app-tasks} routes. A {@code confirm: none} task the person has
 * not decided on asks them once through the {@link Host} (natively), stores the answer on the server and is sent again
 * with the same id. The page's {@code onUpdate} long-polls {@code task_status}. Blocking: runs on the agent's call pool.
 */
public final class AppTasks {
    /** What the tasks ask of Relay. Called on the agent's call pool (never the main thread). */
    public interface Host {
        /** Shows the task: its page while it waits on the person, else its topic. False when neither can be shown. */
        boolean open(String appId, JsonObject task);

        /** Asks the person once per app whether its tasks may pay without stopping; null when nobody could be asked. */
        Boolean askAutoConfirm(String appId, String appName);
    }

    public static final int TIMEOUT_MS = 15_000;
    public static final int START_TIMEOUT_MS = 30_000;

    private final PluginTransport transport;
    private final FileStore files;
    private final String policiesPath;
    private final Map<String, Boolean> policies = new HashMap<String, Boolean>();
    private volatile Host host;

    public AppTasks(PluginTransport transport, FileStore files, String policiesPath) {
        this.transport = transport;
        this.files = files;
        this.policiesPath = policiesPath;
        byte[] raw = files != null ? files.read(policiesPath) : null;
        if (raw != null) {
            JsonObject o = Util.parseObject(raw);
            for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                if (e.getValue().isJsonPrimitive()) policies.put(e.getKey(), e.getValue().getAsBoolean());
            }
        }
    }

    public void setHost(Host host) {
        this.host = host;
    }

    static boolean isTaskOp(String op) {
        return op.equals("task") || op.equals("task_status") || op.equals("task_list") || op.equals("task_cancel")
                || op.equals("task_open") || op.equals("task_policy");
    }

    /** The person's purchase choice for an app as this device knows it (null: never decided here). */
    public synchronized Boolean policy(String appId) {
        return policies.get(appId);
    }

    /** PUT the person's purchase choice (also the app menu's switch). False when it did not reach the server. */
    public boolean setPolicy(String appId, boolean auto) {
        JsonObject body = new JsonObject();
        body.addProperty("app_id", appId);
        body.addProperty("auto_confirm", auto);
        PluginTransport.Response r = transport.request("PUT", "v2/app-tasks/policy", Util.toBytes(body), TIMEOUT_MS);
        if (r == null || r.status != 200) return false;
        remember(appId, auto);
        return true;
    }

    private synchronized void remember(String appId, boolean auto) {
        Boolean old = policies.get(appId);
        if (old != null && old == auto) return;
        policies.put(appId, auto);
        if (files == null) return;
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Boolean> e : policies.entrySet()) o.addProperty(e.getKey(), e.getValue());
        files.write(policiesPath, Util.toBytes(o));
    }

    public AgentAnswer respond(String appId, String op, JsonObject descriptor) {
        switch (op) {
            case "task":
                return start(appId, descriptor);
            case "task_list": {
                PluginTransport.Response r = transport.request("GET", "v2/app-tasks?app_id=" + appId, null, TIMEOUT_MS);
                if (r == null) return network();
                JsonObject o = r.json();
                if (r.status == 200) rememberFrom(appId, o);
                return answer(r.status, o, r.status == 200 && o.has("tasks") ? o.get("tasks") : new com.google.gson.JsonArray());
            }
            case "task_policy": {
                PluginTransport.Response r = transport.request("GET", "v2/app-tasks/policy?app_id=" + appId, null, TIMEOUT_MS);
                if (r == null) return network();
                JsonObject o = r.json();
                if (r.status == 200) rememberFrom(appId, o);
                JsonObject value = new JsonObject();
                value.add("auto_confirm", o.has("auto_confirm") ? o.get("auto_confirm") : JsonNull.INSTANCE);
                return answer(r.status, o, value);
            }
            default:
                break;
        }
        String id = Util.str(descriptor, "id");
        if (id == null || id.isEmpty() || id.length() > 64 || !id.matches("[A-Za-z0-9_-]+")) {
            return fail("bad_args", "the task's id is required");
        }
        switch (op) {
            case "task_status": {
                String path = "v2/app-tasks/" + id;
                int timeout = TIMEOUT_MS;
                JsonElement since = descriptor.get("since");
                if (since != null && since.isJsonPrimitive() && since.getAsJsonPrimitive().isNumber()) {
                    double wait = Math.min(20, Math.max(0, Util.num(descriptor, "wait", 20)));
                    path += "?since=" + since.getAsLong() + "&wait=" + (long) wait;
                    timeout = (int) (wait * 1000) + 10_000;
                }
                PluginTransport.Response r = transport.request("GET", path, null, timeout);
                if (r == null) return network();
                JsonObject o = r.json();
                return answer(r.status, o, o);
            }
            case "task_cancel": {
                PluginTransport.Response r = transport.request("POST", "v2/app-tasks/" + id + "/cancel", Util.utf8("{}"), TIMEOUT_MS);
                if (r == null) return network();
                JsonObject o = r.json();
                return answer(r.status, o, o);
            }
            case "task_open": {
                PluginTransport.Response r = transport.request("GET", "v2/app-tasks/" + id, null, TIMEOUT_MS);
                if (r == null) return network();
                JsonObject o = r.json();
                if (r.status != 200) return answer(r.status, o, new JsonPrimitive(false));
                Host h = host;
                boolean opened = h != null && h.open(appId, o);
                return answer(200, o, new JsonPrimitive(opened));
            }
            default:
                return fail("bad_args", "unknown task operation " + op);
        }
    }

    private void rememberFrom(String appId, JsonObject o) {
        JsonElement auto = o.get("auto_confirm");
        if (auto != null && auto.isJsonPrimitive() && auto.getAsJsonPrimitive().isBoolean()) remember(appId, auto.getAsBoolean());
    }

    private AgentAnswer start(String appId, JsonObject descriptor) {
        JsonElement specElement = descriptor.get("spec");
        if (specElement == null || !specElement.isJsonObject()) {
            return fail("bad_args", "relay.agent.task(spec): spec is an object");
        }
        // The page says whether a tap led here (navigator.userActivation): a task never starts on its own.
        JsonElement tapped = descriptor.get("tapped");
        if (tapped != null && tapped.isJsonPrimitive() && !tapped.getAsBoolean()) {
            return fail("needs_tap", "relay.agent.task() starts a task only after the person tapped the page");
        }
        JsonObject spec = specElement.getAsJsonObject().deepCopy();
        spec.addProperty("app_id", appId);
        spec.addProperty("id", UUID.randomUUID().toString().toLowerCase(Locale.ROOT));
        byte[] body = Util.toBytes(spec);
        for (int attempt = 0; attempt < 2; attempt++) {
            PluginTransport.Response r = transport.request("POST", "v2/app-tasks", body, START_TIMEOUT_MS);
            if (r == null) return network();
            JsonObject o = r.json();
            if (r.status == 409 && "confirm_needed".equals(Util.str(o, "error")) && attempt == 0) {
                Host h = host;
                String name = Util.str(o, "app_name");
                Boolean allowed = h != null ? h.askAutoConfirm(appId, name != null ? name : appId) : null;
                if (allowed == null) return fail("confirm_declined", "nobody could be asked about automatic purchases");
                if (!setPolicy(appId, allowed)) return network();
                if (!allowed) {
                    return fail("confirm_declined", "the person keeps asking before paying for this app; start the task with confirm: before_payment");
                }
                continue;
            }
            return answer(r.status, o, o);
        }
        return fail("confirm_needed", "the purchase policy was not stored");
    }

    private static AgentAnswer network() {
        return fail(AgentAnswer.NETWORK, "Relay could not reach the server");
    }

    private static AgentAnswer fail(String code, String detail) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("error", code);
        o.addProperty("detail", detail);
        return AgentAnswer.json(200, o);
    }

    /** The plugin's answer as the bridge's: ok with value, or the error (an older plugin's unknown route: unsupported). */
    private static AgentAnswer answer(int status, JsonObject o, JsonElement value) {
        JsonObject out = new JsonObject();
        if (status == 200) {
            out.addProperty("ok", true);
            out.add("value", value);
            return AgentAnswer.json(200, out);
        }
        for (Map.Entry<String, JsonElement> e : o.entrySet()) out.add(e.getKey(), e.getValue());
        out.addProperty("ok", false);
        if (status == 404 && "unknown route".equals(Util.str(o, "detail"))) {
            out.addProperty("error", "unsupported");
            out.addProperty("detail", "the server's Relay plugin is older and has no app tasks");
        }
        if (!out.has("error")) out.addProperty("error", "http_" + status);
        if (!out.has("detail") && out.has("message")) out.add("detail", out.get("message"));
        return AgentAnswer.json(200, out);
    }
}
