package org.telegram.relay.agent;

import android.util.Log;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.agentcalls.AgentAnswer;
import org.relaychat.agent.agentcalls.AgentCalls;
import org.relaychat.agent.agentcalls.AppTasks;
import org.relaychat.agent.agentcalls.PresencePolicy;
import org.relaychat.agent.agentcalls.ResultCache;
import org.relaychat.agent.agentcalls.TellOutbox;
import org.relaychat.agent.android.apps.AppWebPage;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.PluginTransport;
import org.telegram.messenger.ApplicationLoader;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * {@code relay.agent} for one account (docs/relay/AGENT-BROWSER.md §5 B6, §8.1, §8.8; iOS {@code RelayAppAgent}): the
 * core's {@link AgentCalls} (tools / call / ask with their long polls, the maxAge cache), its {@link TellOutbox}
 * ({@code files/relay-apps/<user>/agent-outbox.json}) and {@link PresencePolicy} (presence only while Relay is in front
 * and this is the selected account, §8.1). Lanes (§8.8): app calls on their own pool ({@code agent-call-<n>-*}: each
 * long-polls up to 20 s, never in front of the session's ack / result lanes nor of each other); the outbox and presence
 * on one lane ({@code agent-lane-<n>}).
 */
final class RelayAppAgent {
    private static final String TAG = "RelayAppAgent";

    final AgentCalls calls;
    final TellOutbox outbox;
    final ResultCache cache;
    final PresencePolicy presence;
    /** App tasks (relay.agent.task): their host is set by the coordinator. */
    final AppTasks tasks;
    private final ExecutorService callPool;
    private final ExecutorService lane;

    RelayAppAgent(int account, String userDir, PluginTransport transport, Clock clock, AgentHost.AppState state, String deviceId) {
        final AtomicInteger n = new AtomicInteger();
        final String prefix = "agent-call-" + account + "-";
        callPool = Executors.newCachedThreadPool(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, prefix + n.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        });
        final String laneName = "agent-lane-" + account;
        lane = Executors.newSingleThreadExecutor(new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, laneName);
                t.setDaemon(true);
                return t;
            }
        });
        FileStore files = new FileStore.Dir(ApplicationLoader.applicationContext.getFilesDir());
        String dir = "relay-apps/" + userDir;
        cache = new ResultCache(files, dir + "/agent-cache.json");
        outbox = new TellOutbox(transport, files, dir + "/agent-outbox.json", clock, lane);
        calls = new AgentCalls(transport, clock, cache, outbox, lane);
        tasks = new AppTasks(transport, files, dir + "/task-policies.json");
        calls.setTasks(tasks);
        presence = new PresencePolicy(transport, state, outbox, deviceId, clock, lane);
    }

    /** A page's {@code relay.agent} request (main thread): answered from the call pool. */
    void handle(final AppWebPage.NativeCall call) {
        try {
            callPool.execute(new Runnable() {
                @Override
                public void run() {
                    JsonElement req = call.message.get("request");
                    byte[] body = req != null && req.isJsonObject() ? Util.toBytes(req) : Util.utf8("{}");
                    AgentAnswer a;
                    try {
                        a = calls.respond(call.appId, body, call);
                    } catch (RuntimeException e) {
                        Log.e(TAG, "agent", e);
                        JsonObject o = new JsonObject();
                        o.addProperty("ok", false);
                        o.addProperty("error", AgentAnswer.BRIDGE);
                        o.addProperty("detail", String.valueOf(e));
                        call.answer(o, null, null);
                        return;
                    }
                    call.answer(a.body, null, null);
                }
            });
        } catch (RuntimeException e) {
            JsonObject o = new JsonObject();
            o.addProperty("ok", false);
            o.addProperty("error", AgentAnswer.BRIDGE);
            o.addProperty("detail", "relay.agent is stopped");
            call.answer(o, null, null);
        }
    }

    void stop() {
        callPool.shutdownNow();
        lane.shutdown();
    }

    /** The debug state's {@code agent}: outbox, holdOutbox, cacheEntries, stats, presence, log (+ outboxLog). */
    JsonObject debugState() {
        JsonObject s = calls.debugState();
        JsonObject o = new JsonObject();
        o.add("outbox", s.get("outbox"));
        o.add("holdOutbox", s.get("holdOutbox"));
        o.add("cacheEntries", s.get("cacheEntries"));
        JsonObject stats = s.getAsJsonObject("stats").deepCopy();
        stats.addProperty("tell_sent", Util.num(s, "sent", 0));
        stats.addProperty("tell_dropped", Util.num(s, "dropped", 0));
        o.add("stats", stats);
        o.add("presence", presence.debugState());
        o.add("log", s.get("callLog"));
        o.add("outboxLog", s.has("log") ? s.get("log") : new JsonArray());
        return o;
    }
}
