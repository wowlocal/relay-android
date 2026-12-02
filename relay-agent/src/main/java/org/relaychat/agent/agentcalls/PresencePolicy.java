package org.relaychat.agent.agentcalls;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.wire.PluginTransport;

import java.util.concurrent.Executor;

/**
 * When the device tells the plugin that Relay is open ({@code POST /v2/presence {device_id}}, which settles every bot's
 * waiting presence wake and makes Hermes inject a turn) and when the tell outbox is sent (iOS
 * {@code RelayAppAgent.cameOnline}, on launch, foreground, the WebSocket's hello and the Apps tab).
 *
 * <p>§8.1 (binding): presence only while Relay is in front <em>and</em> this is the selected account. Under
 * {@code RelayKeepAlive} {@code onConnected} fires on every background reconnect; presence then would settle wakes whose
 * retried commands end {@code client_unavailable} again (no acks in the background), registering new wakes: a loop of
 * model turns. The outbox flush has no such loop and runs on every trigger, in front or not.
 *
 * <p>One per account; the triggers are method calls from the wiring. Requests run on {@code executor} (the agent lane).
 */
public final class PresencePolicy {
    public static final int PRESENCE_TIMEOUT_MS = 10_000;

    private final PluginTransport transport;
    private final AgentHost.AppState state;
    private final TellOutbox outbox;
    private final String deviceId;
    private final Clock clock;
    private final Executor executor;
    private JsonObject last = new JsonObject();
    private int posted;
    private int skipped;

    public PresencePolicy(PluginTransport transport, AgentHost.AppState state, TellOutbox outbox, String deviceId, Clock clock,
                          Executor executor) {
        this.transport = transport;
        this.state = state;
        this.outbox = outbox;
        this.deviceId = deviceId;
        this.clock = clock;
        this.executor = executor;
    }

    /** The process started (launch; with the keep-alive service it may start in the background). */
    public void onLaunch() {
        trigger("launch");
    }

    /** Relay came to the front ({@code LaunchActivity.onResume}). */
    public void onForeground() {
        trigger("foreground");
    }

    /** The WebSocket's hello ({@code RelayLive.onConnected}), in front or not. */
    public void onConnected() {
        trigger("connected");
    }

    /** The Apps tab was shown. */
    public void onAppsTab() {
        trigger("tab");
    }

    /** The person switched to this account. */
    public void onAccountSelected() {
        trigger("account");
    }

    /** Relay went to the background: send the outbox (Android may keep the process; iOS uses a background task). */
    public void onBackground() {
        outbox.flushLater("background");
    }

    /** Whether a trigger now would post presence. */
    public boolean presenceAllowed() {
        return state.isForeground() && state.isSelectedAccount();
    }

    private void trigger(final String reason) {
        outbox.flushLater(reason);
        if (!presenceAllowed()) {
            synchronized (this) {
                skipped++;
                last = new JsonObject();
                last.addProperty("reason", reason);
                last.addProperty("skipped", state.isForeground() ? "not the selected account" : "in the background");
                last.addProperty("at", clock.wallMs());
            }
            return;
        }
        executor.execute(new Runnable() {
            @Override
            public void run() {
                post(reason);
            }
        });
    }

    private void post(String reason) {
        // Checked again on the lane: Relay may have gone to the background meanwhile.
        if (!presenceAllowed()) {
            synchronized (this) {
                skipped++;
            }
            return;
        }
        JsonObject body = new JsonObject();
        body.addProperty("device_id", deviceId);
        PluginTransport.Response r = transport.request("POST", "v2/presence", Util.toBytes(body), PRESENCE_TIMEOUT_MS);
        synchronized (this) {
            posted++;
            last = new JsonObject();
            last.addProperty("reason", reason);
            last.addProperty("status", r != null ? r.status : 0);
            JsonArray settled = new JsonArray();
            if (r != null) {
                JsonElement s = r.json().get("settled");
                if (s != null && s.isJsonArray()) settled = s.getAsJsonArray();
            }
            last.add("settled", settled);
            last.addProperty("at", clock.wallMs());
        }
    }

    public synchronized int posted() {
        return posted;
    }

    public synchronized int skipped() {
        return skipped;
    }

    /** The debug state's {@code presence}. */
    public synchronized JsonObject debugState() {
        JsonObject o = last.deepCopy();
        o.addProperty("posted", posted);
        o.addProperty("skipped", skipped);
        return o;
    }
}
