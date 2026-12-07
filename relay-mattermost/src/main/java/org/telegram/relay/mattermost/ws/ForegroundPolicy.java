package org.telegram.relay.mattermost.ws;

/**
 * What the WebSocket does when the app comes back to the foreground (2026-12-08, iOS: "Connecting…" for minutes after
 * returning from Settings): a socket that is down reconnects at once, the backoff reset ({@link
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

    public static Action onForeground(boolean started, boolean networkAvailable, boolean connected, long backgroundMs) {
        if (!started || !networkAvailable) {
            return Action.NONE;
        }
        if (!connected) {
            return Action.RECONNECT;
        }
        return backgroundMs >= PROBE_AFTER_MS ? Action.PROBE : Action.NONE;
    }
}
