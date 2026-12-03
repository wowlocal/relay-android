package org.relaychat.agent.context;

import com.google.gson.JsonObject;

/**
 * {@code props.relay_context} on the person's posts (docs/relay-agent-browser.md "Browsing context", "On the post"):
 * only a post in a direct message ({@code type "D"}) whose other member is a bot carries it, and only when the context
 * changed since the last post that carried it there. The DM counts as told only once the post went out: a post that
 * failed leaves the context for the next one (iOS counted it while building the post, so a post that then failed went
 * without it and the rebuilt one did too).
 */
public final class ContextPost {
    public static final String PROP = "relay_context";

    /** Sends one post with the props it is given; throws when the server did not take it. */
    public interface Sender<T, E extends Exception> {
        T send(JsonObject props) throws E;
    }

    private ContextPost() {
    }

    /** Whether a post in this channel may carry the context: a DM ({@code "D"}) with a bot. Groups never do. */
    public static boolean carries(String channelType, boolean otherMemberIsBot) {
        return "D".equals(channelType) && otherMemberIsBot;
    }

    /**
     * Sends a post the person wrote: with the context when {@link #carries} and it changed for that DM ({@code context}
     * may be null: none is kept), counting it as told after {@code sender} returned. The given props are not changed.
     */
    public static <T, E extends Exception> T send(BrowsingContext context, String channelId, String channelType, boolean otherMemberIsBot,
                                                  JsonObject props, Sender<T, E> sender) throws E {
        return send(context, channelId, null, channelType, otherMemberIsBot, props, sender);
    }

    /**
     * As above for a post in a thread ({@code rootId}): what a DM was told is kept per channel and thread root, so the
     * second thread of a DM gets the context too (docs relay-agent-tasks.md "The browsing context").
     */
    public static <T, E extends Exception> T send(BrowsingContext context, String channelId, String rootId, String channelType, boolean otherMemberIsBot,
                                                  JsonObject props, Sender<T, E> sender) throws E {
        String toldKey = rootId == null || rootId.isEmpty() ? channelId : channelId + "/" + rootId;
        BrowsingContext.Prepared prepared = context != null && carries(channelType, otherMemberIsBot) ? context.prepare(toldKey) : null;
        JsonObject withContext = props;
        if (prepared != null) {
            withContext = props != null ? props.deepCopy() : new JsonObject();
            withContext.add(PROP, prepared.json.deepCopy());
        }
        T sent = sender.send(withContext);
        if (prepared != null) {
            context.commit(prepared);
        }
        return sent;
    }
}
