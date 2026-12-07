package org.telegram.relay.mattermost.ws;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.telegram.relay.mattermost.ws.ForegroundPolicy.Action;

public class ForegroundPolicyTest {
    @Test
    public void aSocketThatIsDownReconnectsAtOnceInTheForeground() {
        // 2026-12-08: "Connecting…" for minutes after returning from Settings while a backoff ran out.
        assertEquals(Action.RECONNECT, ForegroundPolicy.onForeground(true, true, false, 0));
        assertEquals(Action.RECONNECT, ForegroundPolicy.onForeground(true, true, false, 600_000));
    }

    @Test
    public void aConnectedSocketIsProbedOnlyAfterAWhileAway() {
        assertEquals(Action.NONE, ForegroundPolicy.onForeground(true, true, true, 3_000));
        assertEquals(Action.PROBE, ForegroundPolicy.onForeground(true, true, true, ForegroundPolicy.PROBE_AFTER_MS));
        assertEquals(Action.PROBE, ForegroundPolicy.onForeground(true, true, true, 270_000));
    }

    @Test
    public void nothingWithoutNetworkOrBeforeStart() {
        assertEquals(Action.NONE, ForegroundPolicy.onForeground(true, false, false, 600_000));
        assertEquals(Action.NONE, ForegroundPolicy.onForeground(false, true, false, 600_000));
    }
}
