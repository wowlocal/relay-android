package org.telegram.relay.mattermost.ws;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Keeps the signed-in user's own Mattermost presence right after the WebSocket reconnects.
 *
 * <p>Why (Mattermost 11.7, {@code server/channels/app/platform}): a new WebSocket sets the user online at once
 * ({@code NewWebConn} → {@code SetStatusOnline} in a goroutine), but when the previous connection of the same client
 * is unregistered while no other connection of the user is active ({@code web_hub.go}: {@code areAllInactive} →
 * {@code QueueSetStatusOffline}), its offline is <em>queued</em> and lands about half a second later, after the new
 * connection's online. A client that drops its socket and connects again at once (a forced reconnect, a network
 * change, a ping timeout) therefore stays {@code offline} on the server while it is connected and receives events,
 * and nothing sets it online again until the next fresh connection (an app restart). Measured on mmdev with Relay for
 * Android: 15 of 15 resumed reconnects ended offline (docs/relay/AGENT-BROWSER.md §10.6); the agent-browser plugin
 * then refuses the person's commands (409 "the person has no Relay client online").
 *
 * <p>What: after every connect, and on every periodic tick, the user's own status is read; when the server says
 * {@code offline} (not set by the person: {@code manual} false) while the socket is connected, the client says it is
 * active over the socket ({@code user_update_active_status}, {@code manual: false}: the server's non-manual
 * {@code SetStatusOnline}, what Mattermost's own clients send). The checks after a connect run at
 * {@link #CHECKS_AFTER_CONNECT_MS}, so a queued offline that lands late is corrected too, and at once when the server's
 * own {@code status_change} event says offline ({@link #onOwnStatus}). A connect starts a new
 * generation: checks of an earlier connection do nothing.
 */
public final class PresenceKeeper {
    /** When the own status is checked after a connect (ms): the queued offline lands ~0.5 s after the online. */
    public static final long[] CHECKS_AFTER_CONNECT_MS = {300, 600, 1_000, 1_500, 4_000, 10_000};

    /** What the keeper needs; every method may block (it is called on the scheduler's thread). */
    public interface Server {
        /** The socket is connected now (the handshake completed). */
        boolean isConnected();

        /** The user's own status as the server has it: {status, manual}; null when it could not be read. */
        Status ownStatus() throws Exception;

        /** {@code user_update_active_status {user_is_active: true, manual: false}} over the socket. */
        void sayActive() throws Exception;
    }

    public static final class Status {
        public final String status;
        public final boolean manual;

        public Status(String status, boolean manual) {
            this.status = status;
            this.manual = manual;
        }
    }

    public interface Log {
        void log(String message);
    }

    private final Server server;
    private final ScheduledExecutorService scheduler;
    private final Log log;
    private final long[] checksAfterConnect;
    private final AtomicInteger generation = new AtomicInteger();
    private final AtomicInteger corrections = new AtomicInteger();
    private final AtomicInteger checks = new AtomicInteger();

    public PresenceKeeper(Server server, ScheduledExecutorService scheduler, Log log) {
        this(server, scheduler, log, CHECKS_AFTER_CONNECT_MS);
    }

    public PresenceKeeper(Server server, ScheduledExecutorService scheduler, Log log, long[] checksAfterConnect) {
        this.server = server;
        this.scheduler = scheduler;
        this.log = log;
        this.checksAfterConnect = checksAfterConnect.clone();
    }

    /** The socket connected (resumed or not): checks the own status a few times over the next seconds. */
    public void onConnected() {
        final int g = generation.incrementAndGet();
        for (long delay : checksAfterConnect) {
            try {
                scheduler.schedule(new Runnable() {
                    @Override
                    public void run() {
                        if (generation.get() == g) {
                            check("after connect");
                        }
                    }
                }, delay, TimeUnit.MILLISECONDS);
            } catch (RuntimeException e) {
                return; // shut down
            }
        }
    }

    /** The periodic tick (RelayLive's 15 s): one check now, off the caller's thread. */
    public void onTick() {
        try {
            scheduler.execute(new Runnable() {
                @Override
                public void run() {
                    check("tick");
                }
            });
        } catch (RuntimeException ignore) {
            // shut down
        }
    }

    /**
     * The server's {@code status_change} for the user (Mattermost sends it to the user's own connections): an
     * {@code offline} while connected is checked (and corrected) at once, which closes the window between the queued
     * offline landing and the next scheduled check.
     */
    public void onOwnStatus(String status) {
        if (!"offline".equals(status)) {
            return;
        }
        try {
            scheduler.execute(new Runnable() {
                @Override
                public void run() {
                    // No read first (the event is the server's word, and it holds only while we are connected): a
                    // manual offline is safe, the server's non-manual SetStatusOnline leaves a manual status alone.
                    if (!server.isConnected()) {
                        return;
                    }
                    try {
                        server.sayActive();
                        int n = corrections.incrementAndGet();
                        if (log != null) log.log("presence: the server set us offline while connected (status_change); said active (" + n + ")");
                    } catch (Exception e) {
                        check("status_change");
                    }
                }
            });
        } catch (RuntimeException ignore) {
            // shut down
        }
    }

    /** Reads the own status and corrects a wrong {@code offline}; true when it said active. Blocking. */
    public boolean check(String why) {
        checks.incrementAndGet();
        if (!server.isConnected()) {
            return false;
        }
        Status status;
        try {
            status = server.ownStatus();
        } catch (Exception e) {
            return false;
        }
        if (status == null || status.manual || !"offline".equals(status.status) || !server.isConnected()) {
            return false;
        }
        try {
            server.sayActive();
            int n = corrections.incrementAndGet();
            if (log != null) {
                log.log("presence: the server had us offline while connected (" + why + "); said active (" + n + ")");
            }
            return true;
        } catch (Exception e) {
            if (log != null) {
                log.log("presence: saying active failed: " + e);
            }
            return false;
        }
    }

    /** How often an offline was corrected (debug state, tests). */
    public int corrections() {
        return corrections.get();
    }

    public int checks() {
        return checks.get();
    }
}
