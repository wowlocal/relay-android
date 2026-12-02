package org.telegram.relay.mattermost.live;

import static org.junit.Assert.assertEquals;

import org.junit.Assume;
import org.junit.Test;
import org.telegram.relay.mattermost.MattermostClient;
import org.telegram.relay.mattermost.model.User;
import org.telegram.relay.mattermost.model.UserStatus;
import org.telegram.relay.mattermost.ws.ConnectionState;
import org.telegram.relay.mattermost.ws.MattermostWebSocket;
import org.telegram.relay.mattermost.ws.PresenceKeeper;
import org.telegram.relay.mattermost.ws.WebSocketEvent;
import org.telegram.relay.mattermost.ws.WebSocketListener;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

/**
 * The own presence after fast WebSocket reconnects on the dev server (docs/relay/AGENT-BROWSER.md §10.6), as alice
 * (bob is the emulator's user, carol and dave are the iOS runs'). Without {@link PresenceKeeper} a resumed
 * {@code reconnectNow()} leaves the user offline while connected (Mattermost queues the old connection's offline
 * after the new connection's online); with it every reconnect ends online.
 *
 * <p>The reproduction half needs alice to have no other connection (another client would keep her online); it is
 * skipped, not failed, when nothing reproduced.
 */
public class PresenceLiveTest {
    private static final int ROUNDS = 5;

    @Test
    public void fastReconnectsEndOnlineWithTheKeeper() throws Exception {
        LiveServer.assumeAvailable();
        final MattermostClient alice = LiveServer.login("alice");
        final User me = alice.me();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        final MattermostWebSocket[] socketBox = new MattermostWebSocket[1];
        final boolean[] keep = {false};
        final PresenceKeeper keeper = new PresenceKeeper(new PresenceKeeper.Server() {
            @Override
            public boolean isConnected() {
                return socketBox[0] != null && socketBox[0].isConnected();
            }

            @Override
            public PresenceKeeper.Status ownStatus() throws Exception {
                UserStatus s = status(alice, me.id);
                return s != null ? new PresenceKeeper.Status(s.status, s.manual) : null;
            }

            @Override
            public void sayActive() throws Exception {
                socketBox[0].updateActiveStatus(true);
            }
        }, scheduler, message -> System.out.println("  " + message));
        MattermostWebSocket socket = alice.createWebSocket(new WebSocketListener() {
            @Override
            public void onStateChanged(MattermostWebSocket s, ConnectionState state) {
                if (state.kind == ConnectionState.Kind.CONNECTED && keep[0]) {
                    keeper.onConnected();
                }
            }

            @Override
            public void onEvent(MattermostWebSocket s, WebSocketEvent event) {
            }
        });
        socketBox[0] = socket;
        try {
            socket.connect();
            awaitConnected(socket);
            Thread.sleep(2_000);

            int offlineWithout = 0;
            for (int i = 0; i < ROUNDS; i++) {
                socket.reconnectNow();
                Thread.sleep(200);
                awaitConnected(socket);
                Thread.sleep(3_000);
                String s = status(alice, me.id).status;
                System.out.println("without the keeper, reconnect " + (i + 1) + ": " + s);
                if (UserStatus.OFFLINE.equals(s)) offlineWithout++;
            }

            keep[0] = true;
            int onlineWith = 0;
            for (int i = 0; i < ROUNDS; i++) {
                socket.reconnectNow();
                Thread.sleep(200);
                awaitConnected(socket);
                Thread.sleep(PresenceKeeper.CHECKS_AFTER_CONNECT_MS[1] + 1_500);
                String s = status(alice, me.id).status;
                System.out.println("with the keeper, reconnect " + (i + 1) + ": " + s);
                if (!UserStatus.OFFLINE.equals(s)) onlineWith++;
            }
            System.out.println("offline without the keeper: " + offlineWithout + "/" + ROUNDS + "; not offline with it: " + onlineWith + "/" + ROUNDS
                    + "; corrections: " + keeper.corrections());
            assertEquals("every reconnect with the keeper ends online", ROUNDS, onlineWith);
            Assume.assumeTrue("the race did not reproduce (another connection of alice?)", offlineWithout > 0);
        } finally {
            socket.shutdown();
            scheduler.shutdownNow();
            LiveServer.logoutQuietly(alice);
        }
    }

    private static UserStatus status(MattermostClient client, String userId) throws Exception {
        List<UserStatus> list = client.userStatuses(Collections.singletonList(userId));
        return list.isEmpty() ? null : list.get(0);
    }

    private static void awaitConnected(MattermostWebSocket socket) throws InterruptedException {
        long end = System.currentTimeMillis() + 15_000;
        while (!socket.isConnected() && System.currentTimeMillis() < end) {
            Thread.sleep(50);
        }
        if (!socket.isConnected()) {
            throw new AssertionError("the socket did not connect");
        }
    }
}
