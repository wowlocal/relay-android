package org.telegram.relay.mattermost.ws;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * {@link PresenceKeeper} against a fake of Mattermost 11.7's presence on a fast reconnect: the new connection sets the
 * user online at once, the old connection's unregister queues an offline that lands later (web_hub.go
 * {@code QueueSetStatusOffline}).
 */
public class PresenceKeeperTest {
    private ScheduledExecutorService scheduler;
    private ScheduledExecutorService serverQueue;

    /** The server's view of one user with one client. */
    static final class FakeServer implements PresenceKeeper.Server {
        volatile String status = "offline";
        volatile boolean manual;
        volatile boolean connected;
        volatile int saidActive;

        @Override
        public boolean isConnected() {
            return connected;
        }

        @Override
        public PresenceKeeper.Status ownStatus() {
            return new PresenceKeeper.Status(status, manual);
        }

        @Override
        public void sayActive() {
            saidActive++;
            // SetStatusOnline(user, manual=false): a manual status always wins.
            if (!manual) {
                status = "online";
            }
        }
    }

    @Before
    public void setUp() {
        scheduler = Executors.newSingleThreadScheduledExecutor();
        serverQueue = Executors.newSingleThreadScheduledExecutor();
    }

    @After
    public void tearDown() {
        scheduler.shutdownNow();
        serverQueue.shutdownNow();
    }

    /** A fast reconnect: online now (NewWebConn), the old connection's offline queued for {@code offlineAfterMs}. */
    private void fastReconnect(final FakeServer server, long offlineAfterMs) {
        server.connected = true;
        if (!server.manual) {
            server.status = "online";
        }
        serverQueue.schedule(new Runnable() {
            @Override
            public void run() {
                if (!server.manual) {
                    server.status = "offline";
                }
            }
        }, offlineAfterMs, TimeUnit.MILLISECONDS);
    }

    @Test
    public void withoutTheKeeperAFastReconnectEndsOffline() throws Exception {
        FakeServer server = new FakeServer();
        fastReconnect(server, 50);
        Thread.sleep(300);
        assertEquals("the queued offline lands after the new connection's online", "offline", server.status);
        assertTrue(server.connected);
    }

    @Test
    public void theKeeperCorrectsTheQueuedOffline() throws Exception {
        FakeServer server = new FakeServer();
        PresenceKeeper keeper = new PresenceKeeper(server, scheduler, null, new long[]{150, 400, 900});
        for (int i = 0; i < 5; i++) {
            fastReconnect(server, 50);
            keeper.onConnected();
            Thread.sleep(1_100);
            assertEquals("reconnect " + (i + 1), "online", server.status);
        }
        assertEquals(5, keeper.corrections());
    }

    @Test
    public void aLateOfflineIsCaughtByALaterCheck() throws Exception {
        FakeServer server = new FakeServer();
        PresenceKeeper keeper = new PresenceKeeper(server, scheduler, null, new long[]{100, 400, 900});
        fastReconnect(server, 250); // after the first check
        keeper.onConnected();
        Thread.sleep(1_100);
        assertEquals("online", server.status);
        assertEquals(1, keeper.corrections());
    }

    @Test
    public void onlineAwayAndDndAreLeftAlone() throws Exception {
        FakeServer server = new FakeServer();
        PresenceKeeper keeper = new PresenceKeeper(server, scheduler, null);
        server.connected = true;
        for (String s : new String[]{"online", "away", "dnd"}) {
            server.status = s;
            assertFalse(s, keeper.check("test"));
            assertEquals(s, server.status);
        }
        assertEquals(0, server.saidActive);
    }

    @Test
    public void aManualOfflineIsThePersonsChoice() throws Exception {
        FakeServer server = new FakeServer();
        PresenceKeeper keeper = new PresenceKeeper(server, scheduler, null);
        server.connected = true;
        server.manual = true;
        server.status = "offline";
        assertFalse(keeper.check("test"));
        assertEquals(0, server.saidActive);
    }

    @Test
    public void nothingIsSaidWhileDisconnected() throws Exception {
        FakeServer server = new FakeServer();
        PresenceKeeper keeper = new PresenceKeeper(server, scheduler, null);
        server.connected = false;
        server.status = "offline";
        assertFalse(keeper.check("test"));
        assertEquals(0, server.saidActive);
    }

    @Test
    public void checksOfAnEarlierConnectionDoNothing() throws Exception {
        FakeServer server = new FakeServer();
        PresenceKeeper keeper = new PresenceKeeper(server, scheduler, null, new long[]{300});
        server.connected = true;
        server.status = "offline";
        keeper.onConnected();
        keeper.onConnected(); // a second connect before the first one's check: one generation checks
        Thread.sleep(600);
        assertEquals(1, keeper.checks());
        assertEquals("online", server.status);
    }

    @Test
    public void theServersOwnStatusEventCorrectsAtOnce() throws Exception {
        FakeServer server = new FakeServer();
        PresenceKeeper keeper = new PresenceKeeper(server, scheduler, null, new long[]{60_000});
        server.connected = true;
        server.status = "offline";
        keeper.onOwnStatus("online");
        Thread.sleep(100);
        assertEquals("offline", server.status);
        keeper.onOwnStatus("offline");
        Thread.sleep(150);
        assertEquals("online", server.status);
    }

    @Test
    public void theTickChecksToo() throws Exception {
        FakeServer server = new FakeServer();
        PresenceKeeper keeper = new PresenceKeeper(server, scheduler, null);
        server.connected = true;
        server.status = "offline";
        keeper.onTick();
        Thread.sleep(200);
        assertEquals("online", server.status);
    }
}
