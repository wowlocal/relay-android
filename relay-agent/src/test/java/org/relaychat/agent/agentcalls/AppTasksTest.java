package org.relaychat.agent.agentcalls;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonObject;

import org.junit.Before;
import org.junit.Test;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.wire.PluginTransport;

import java.util.ArrayList;
import java.util.List;

/** App tasks (docs/relay-widget-tasks.md in the iOS repo; iOS {@code AppTaskTests}): the bridge's task operations. */
public class AppTasksTest {
    static final class Plugin implements PluginTransport {
        Boolean policy;
        final List<String[]> requests = new ArrayList<String[]>();

        @Override
        public Response request(String method, String path, byte[] body, int timeoutMs) {
            JsonObject o = body != null ? Util.parseObject(body) : new JsonObject();
            requests.add(new String[]{method, path, Util.toJson(o)});
            JsonObject out = new JsonObject();
            if (method.equals("POST") && path.equals("v2/app-tasks")) {
                if ("none".equals(Util.str(o, "confirm")) && policy == null) {
                    out.addProperty("error", "confirm_needed");
                    out.addProperty("app_name", "Coffee");
                    return new Response(409, Util.toBytes(out));
                }
                out.addProperty("id", Util.str(o, "id"));
                out.addProperty("state", "queued");
                out.addProperty("confirm", "none".equals(Util.str(o, "confirm")) && Boolean.TRUE.equals(policy) ? "none" : "before_payment");
                return new Response(200, Util.toBytes(out));
            }
            if (method.equals("PUT") && path.equals("v2/app-tasks/policy")) {
                policy = Util.bool(o, "auto_confirm", false);
                out.addProperty("auto_confirm", policy);
                return new Response(200, Util.toBytes(out));
            }
            if (path.equals("v2/app-tasks/t-1")) {
                out.addProperty("id", "t-1");
                out.addProperty("state", "needs_you");
                out.addProperty("page_task", "s.x");
                return new Response(200, Util.toBytes(out));
            }
            if (path.equals("v2/app-tasks?app_id=old")) {
                out.addProperty("error", "not_found");
                out.addProperty("detail", "unknown route");
                return new Response(404, Util.toBytes(out));
            }
            out.addProperty("error", "not_found");
            return new Response(404, Util.toBytes(out));
        }
    }

    static final class Host implements AppTasks.Host {
        Boolean answer;
        int asked;
        JsonObject opened;

        @Override
        public boolean open(String appId, JsonObject task) {
            opened = task;
            return true;
        }

        @Override
        public Boolean askAutoConfirm(String appId, String appName) {
            asked++;
            return answer;
        }
    }

    Plugin plugin;
    Host host;
    AppTasks tasks;
    FileStore files;

    @Before
    public void setUp() {
        plugin = new Plugin();
        host = new Host();
        files = new FileStore.Memory();
        tasks = new AppTasks(plugin, files, "relay-apps/u/task-policies.json");
        tasks.setHost(host);
    }

    private JsonObject start(String confirm, Boolean tapped) {
        JsonObject spec = new JsonObject();
        spec.addProperty("title", "Buy beans");
        spec.addProperty("url", "http://127.0.0.1:8899/");
        if (confirm != null) spec.addProperty("confirm", confirm);
        JsonObject d = new JsonObject();
        d.add("spec", spec);
        if (tapped != null) d.addProperty("tapped", tapped);
        return tasks.respond("coffee", "task", d).body;
    }

    @Test
    public void startSendsTheSpecWithAnId() {
        JsonObject out = start(null, true);
        assertTrue(Util.bool(out, "ok", false));
        JsonObject sent = Util.parseObject(plugin.requests.get(0)[2]);
        assertEquals("coffee", Util.str(sent, "app_id"));
        assertEquals(36, Util.str(sent, "id").length());
        assertEquals("queued", Util.str(out.getAsJsonObject("value"), "state"));
    }

    @Test
    public void noTapNoTask() {
        assertEquals("needs_tap", Util.str(start(null, false), "error"));
        assertTrue(plugin.requests.isEmpty());
    }

    @Test
    public void automaticPurchaseAsksOnceAndKeepsTheId() {
        host.answer = true;
        JsonObject out = start("none", true);
        assertEquals("none", Util.str(out.getAsJsonObject("value"), "confirm"));
        assertEquals(1, host.asked);
        assertEquals(Boolean.TRUE, tasks.policy("coffee"));
        String first = Util.str(Util.parseObject(plugin.requests.get(0)[2]), "id");
        String retry = Util.str(Util.parseObject(plugin.requests.get(2)[2]), "id");
        assertEquals(first, retry);
        // The choice survives a new instance (the file).
        assertEquals(Boolean.TRUE, new AppTasks(plugin, files, "relay-apps/u/task-policies.json").policy("coffee"));
    }

    @Test
    public void declinedAutomaticPurchase() {
        host.answer = false;
        assertEquals("confirm_declined", Util.str(start("none", true), "error"));
        assertEquals(Boolean.FALSE, plugin.policy);
    }

    @Test
    public void openAsksTheHost() {
        JsonObject d = new JsonObject();
        d.addProperty("id", "t-1");
        JsonObject out = tasks.respond("coffee", "task_open", d).body;
        assertTrue(out.get("value").getAsBoolean());
        assertEquals("s.x", Util.str(host.opened, "page_task"));
    }

    @Test
    public void olderPluginAndBadIds() {
        assertEquals("unsupported", Util.str(tasks.respond("old", "task_list", new JsonObject()).body, "error"));
        JsonObject d = new JsonObject();
        d.addProperty("id", "../x");
        assertEquals("bad_args", Util.str(tasks.respond("coffee", "task_status", d).body, "error"));
        assertFalse(AppTasks.isTaskOp("tell"));
    }
}
