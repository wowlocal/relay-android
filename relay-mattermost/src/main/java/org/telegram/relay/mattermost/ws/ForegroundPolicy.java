package org.telegram.relay.mattermost.ws;

/**
 * What the WebSocket does when the app comes back to the foreground (2026-12-08, iOS: "Connecting…" for minutes after
 * returning from Settings): a socket that is down or waiting out a backoff reconnects at once, the backoff reset ({@link
 * MattermostWebSocket#reconnectNow}) instead of waiting out a delay of up to {@link BackoffPolicy#maximumDelayMillis};
 * a socket that looks connected after a while away is probed with a ping (a connection the OS dropped in the
 * background is otherwise noticed only by the next keep-alive ping, up to 30 s + its timeout later).
 */
public final class ForegroundPolicy {
    private ForegroundPolicy() {
    }

    public enum Action {
        /** Nothing to do (not started, no network, or connected after a short absence). */
        NONE,
        /** Connected: a ping with {@link #PROBE_TIMEOUT_MS}; no answer reconnects now. */
        PROBE,
        /** Down or waiting out a backoff: reconnect now. */
        RECONNECT
    }

    /** A connected socket is probed after at least this long in the background. */
    public static final long PROBE_AFTER_MS = 20_000;
    /** How long the probe's ping may take. */
    public static final long PROBE_TIMEOUT_MS = 5_000;

    /**
     * {@code state}: the socket's state now (null: no socket). A socket mid-handshake is left alone (its own handshake
     * timeout covers it; tearing it down would only start over, as iOS); unauthorized waits for the session check.
     */
    public static Action onForeground(boolean started, boolean networkAvailable, ConnectionState.Kind state, long backgroundMs) {
        if (!started || !networkAvailable || state == null) {
            return Action.NONE;
        }
        switch (state) {
            case CONNECTED:
                return backgroundMs >= PROBE_AFTER_MS ? Action.PROBE : Action.NONE;
            case WAITING_TO_RECONNECT:
            case DISCONNECTED:
                return Action.RECONNECT;
            default: // CONNECTING, UNAUTHORIZED
                return Action.NONE;
        }
    }
}
