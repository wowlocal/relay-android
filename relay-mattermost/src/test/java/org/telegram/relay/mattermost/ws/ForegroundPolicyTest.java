package org.telegram.relay.mattermost.ws;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.telegram.relay.mattermost.ws.ConnectionState.Kind;
import org.telegram.relay.mattermost.ws.ForegroundPolicy.Action;

public class ForegroundPolicyTest {
    @Test
    public void aSocketThatIsDownReconnectsAtOnceInTheForeground() {
        // 2026-12-08: "Connecting…" for minutes after returning from Settings while a backoff ran out.
        assertEquals(Action.RECONNECT, ForegroundPolicy.onForeground(true, true, Kind.WAITING_TO_RECONNECT, 0));
        assertEquals(Action.RECONNECT, ForegroundPolicy.onForeground(true, true, Kind.WAITING_TO_RECONNECT, 600_000));
        assertEquals(Action.RECONNECT, ForegroundPolicy.onForeground(true, true, Kind.DISCONNECTED, 600_000));
    }

    @Test
    public void aHandshakeInProgressIsLeftAlone() {
        // Review: tearing a connecting socket down on every foreground return only starts it over (iOS leaves it).
        assertEquals(Action.NONE, ForegroundPolicy.onForeground(true, true, Kind.CONNECTING, 600_000));
        assertEquals(Action.NONE, ForegroundPolicy.onForeground(true, true, Kind.UNAUTHORIZED, 600_000));
    }

    @Test
    public void aConnectedSocketIsProbedOnlyAfterAWhileAway() {
        assertEquals(Action.NONE, ForegroundPolicy.onForeground(true, true, Kind.CONNECTED, 3_000));
        assertEquals(Action.PROBE, ForegroundPolicy.onForeground(true, true, Kind.CONNECTED, ForegroundPolicy.PROBE_AFTER_MS));
        assertEquals(Action.PROBE, ForegroundPolicy.onForeground(true, true, Kind.CONNECTED, 270_000));
    }

    @Test
    public void nothingWithoutNetworkOrBeforeStart() {
        assertEquals(Action.NONE, ForegroundPolicy.onForeground(true, false, Kind.DISCONNECTED, 600_000));
        assertEquals(Action.NONE, ForegroundPolicy.onForeground(false, true, Kind.DISCONNECTED, 600_000));
        assertEquals(Action.NONE, ForegroundPolicy.onForeground(true, true, null, 600_000));
    }
}
