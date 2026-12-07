package org.telegram.relay.bridge;

import org.telegram.relay.RelayConfig;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.mattermost.MattermostClient;
import org.telegram.relay.mattermost.MattermostException;
import org.telegram.relay.mattermost.forward.ForwardCopy;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Forwards the server copies (iOS {@code ForwardCopies.swift}, docs/relay-forward-copy.md in the iOS repo): whether the
 * account's server offers {@code forward_copy} ({@code GET /v2/config}, asked again after 10 minutes), and the
 * {@code POST /v2/forward} call that copies a post's files for a forward. Called on the write queue's thread.
 */
final class RelayForwardCopies {
    private static final String TAG = "RelayForwardCopies";
    private static final String PLUGIN = "org.relaychat.browser";
    private static final long TTL_MS = 10 * 60 * 1000;

    private static final class State {
        volatile Boolean available;
        volatile long checkedAt;
    }

    private static final ConcurrentHashMap<Integer, State> STATES = new ConcurrentHashMap<>();

    private RelayForwardCopies() {
    }

    private static State state(RelayAccount account) {
        return STATES.computeIfAbsent(account.account, k -> new State());
    }

    /** Tries of one copy (no answer, 5xx, 429) before the forward fails: a lasting server error must not hold the write queue. */
    static final int MAX_ATTEMPTS = 6;

    /**
     * Whether the server copies forwards; asks it when the last answer is older than 10 minutes (blocking). Without any
     * answer yet, a transport error throws (the write queue retries) rather than send a re-upload copy.
     */
    static boolean available(RelayAccount account) throws MattermostException {
        State s = state(account);
        if (s.available == null || System.currentTimeMillis() - s.checkedAt > TTL_MS) {
            try {
                MattermostClient.PluginResponse r = account.client.pluginRaw("GET", PLUGIN, "v2/config", null, 10_000);
                if (r.isSuccessful()) {
                    s.available = ForwardCopy.isAvailable(r.body);
                    s.checkedAt = System.currentTimeMillis();
                } else if (ForwardCopy.isUnsupported(r.statusCode, r.body)) {
                    s.available = false;
                    s.checkedAt = System.currentTimeMillis();
                }
            } catch (MattermostException e) {
                RelayConfig.log(TAG, "v2/config: " + e.getMessage());
                if (s.available == null) {
                    throw e;
                }
            }
        }
        return Boolean.TRUE.equals(s.available);
    }

    /**
     * The server's copy of {@code postId}'s files {@code fileIds} for {@code targetChannelId}, or null when the server has
     * no forward copy (the caller copies another way). A refusal throws (the write fails); a server error or 429 throws
     * a transient error (the write queue retries).
     */
    static ForwardCopy.Copy copy(RelayAccount account, String postId, String targetChannelId, List<String> fileIds, int attempt) throws MattermostException {
        byte[] body = ForwardCopy.requestBody(postId, targetChannelId, fileIds).getBytes(StandardCharsets.UTF_8);
        MattermostClient.PluginResponse r;
        try {
            r = account.client.pluginRaw("POST", PLUGIN, ForwardCopy.PATH, body, 30_000);
        } catch (MattermostException e) {
            if (attempt + 1 >= MAX_ATTEMPTS) {
                throw MattermostException.decoding("v2/forward: gave up after " + (attempt + 1) + " attempts: " + e.getMessage(), e);
            }
            throw e;
        }
        if (r.isSuccessful()) {
            ForwardCopy.Copy copy = ForwardCopy.parseCopy(r.body);
            if (copy == null) {
                throw MattermostException.decoding("v2/forward: an answer without a copy", null);
            }
            return copy;
        }
        if (ForwardCopy.isUnsupported(r.statusCode, r.body)) {
            RelayConfig.log(TAG, "v2/forward: no forward copy on this server (" + r.statusCode + ")");
            State s = state(account);
            s.available = false;
            s.checkedAt = System.currentTimeMillis();
            return null;
        }
        RelayConfig.log(TAG, "v2/forward " + postId + ": " + r.statusCode + " " + r.body);
        MattermostException e = MattermostException.http(r.statusCode, null, ForwardCopy.retryAfter(r.body));
        if (e.isTransient() && attempt + 1 >= MAX_ATTEMPTS) {
            throw MattermostException.decoding("v2/forward: gave up after " + (attempt + 1) + " attempts: HTTP " + r.statusCode, null);
        }
        throw e;
    }
}
