package org.relaychat.agent.wire;

import com.google.gson.JsonObject;

/**
 * The plugin's WebSocket events for this account ({@code custom_org.relaychat.browser_*}) and the connection's
 * {@code hello}. Relay: the early branch in {@code RelayLive.onEvent} (on the socket thread, before the bridge's
 * executor) and {@code RelayLive.onConnected}. A listener must return at once.
 */
public interface PluginEvents {
    interface Listener {
        void onEvent(String name, JsonObject data);

        /** The socket connected; {@code resumed} when Mattermost resumed the old connection (missed events replay). */
        void onConnected(boolean resumed);
    }
}
