package org.relaychat.agent.wire;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;

/**
 * The account's requests to the {@code org.relaychat.browser} plugin ({@code <server>/plugins/org.relaychat.browser/<path>}
 * with the session token). Relay: {@code MattermostClient.plugin} on the coordinator's own executors, never the
 * bridge's. Blocking: callers run it on a transport lane.
 */
public interface PluginTransport {
    final class Response {
        public final int status;
        public final byte[] body;

        public Response(int status, byte[] body) {
            this.status = status;
            this.body = body != null ? body : new byte[0];
        }

        public String text() {
            return new String(body, StandardCharsets.UTF_8);
        }

        /** The body as a JSON object; empty when it is not one. */
        public JsonObject json() {
            try {
                return JsonParser.parseString(text()).getAsJsonObject();
            } catch (RuntimeException e) {
                return new JsonObject();
            }
        }
    }

    /**
     * {@code method path} with a JSON body (or none) and a read timeout for this call; the status and body (non-2xx
     * is returned, not thrown), or null when the request did not get an answer (network, timeout).
     */
    Response request(String method, String path, byte[] body, int timeoutMs);
}
