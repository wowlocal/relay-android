package org.telegram.relay.agent;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.View;

import androidx.core.content.ContextCompat;

import com.google.gson.JsonObject;

import org.relaychat.agent.apps.AppSummary;
import org.telegram.messenger.R;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.account.RelayDatabase;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.ChatActivityEnterView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Apps in chats (docs relay-nav-activity-hub.md §4): what Telegram's bot-menu slot at the composer's left shows.
 * <ul>
 *   <li>{@link #MODE_PILL}: a DM with a bot that has apps for this person ({@code RelayThreadFollow.isBot}: Relay bots
 *       are {@code bot=false} as TL users), in every topic of a bot-topic forum DM too: a labelled "Apps" pill that stays
 *       with the keyboard up; a dot when one of the bot's apps has a badge; a tap opens the bot's menu.</li>
 *   <li>{@link #MODE_ICON}: any other chat while the person has any apps: a small Apps icon, hidden while the keyboard
 *       is up; a tap opens the launcher menu.</li>
 * </ul>
 * The composers showing a slot are told when the apps change ({@code relayRefreshAppsSlot}). Main thread.
 */
public final class RelayChatApps {
    private RelayChatApps() {
    }

    public static final int MODE_ICON = 1;
    public static final int MODE_PILL = 2;

    private static final List<WeakReference<ChatActivityEnterView>> views = new ArrayList<>();
    private static Object watch;
    private static Drawable icon;

    /** The slot's mode for a chat (0: nothing); registers the composer for refreshes. */
    public static int mode(int account, long dialogId, ChatActivityEnterView view) {
        register(view);
        RelayAgentCoordinator c = RelayAgentCoordinator.of(account);
        if (c == null || dialogId == 0) return 0;
        List<AppSummary> all = c.apps.sync.apps();
        if (all.isEmpty()) return 0;
        String bot = botUserId(account, dialogId);
        if (bot != null && !RelayAppsLauncher.botApps(c.apps, bot).isEmpty()) return MODE_PILL;
        String retryKey = account + ":" + dialogId;
        Integer tries = retries.get(retryKey);
        if (dialogId > 0 && bot == null && !known(account, dialogId) && view != null && (tries == null || tries < 4)) {
            retries.put(retryKey, tries == null ? 1 : tries + 1);
            // The DM's user is not in the cache yet (a cold start): decided again shortly (the pill, if a bot).
            final ChatActivityEnterView v = view;
            v.postDelayed(v::relayRefreshAppsSlot, 2500);
        }
        return MODE_ICON;
    }

    /** dialog id → the DM user's Mattermost id ("" = none); bots by user id (main thread, so no lookup per frame). */
    private static final java.util.Map<String, String> mmIds = new java.util.HashMap<>();
    private static final java.util.Map<String, Boolean> bots = new java.util.HashMap<>();
    private static final java.util.Map<String, Integer> retries = new java.util.HashMap<>();

    private static boolean known(int account, long dialogId) {
        return bots.containsKey(account + ":" + dialogId);
    }

    /** The bot's Mattermost user id when the chat is a DM with a bot, else null (Relay bots are bot=false as TL users). */
    public static String botUserId(int account, long dialogId) {
        if (dialogId <= 0) return null;
        String key = account + ":" + dialogId;
        Boolean isBot = bots.get(key);
        if (isBot != null) return isBot ? mmIds.get(key) : null;
        try {
            RelayAccount a = RelayAccount.get(account);
            if (a == null) return null;
            String mmId = mmIds.get(key);
            if (mmId == null) {
                mmId = a.db().mmId(RelayDatabase.KIND_USER, dialogId);
                mmIds.put(key, mmId != null ? mmId : "");
            }
            if (mmId == null || mmId.isEmpty()) return null;
            org.telegram.relay.mattermost.model.User user = a.cachedUser(mmId);
            if (user == null) return null; // not known yet: asked again later (not remembered)
            bots.put(key, user.isBot);
            return user.isBot ? mmId : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** A dot on the pill: one of the bot's apps is New or Updated. */
    public static boolean hasDot(int account, long dialogId) {
        RelayAgentCoordinator c = RelayAgentCoordinator.of(account);
        String bot = c != null ? botUserId(account, dialogId) : null;
        if (bot == null) return false;
        for (AppSummary a : RelayAppsLauncher.botApps(c.apps, bot)) {
            if (c.apps.sync.badge(a.id) != null) return true;
        }
        return false;
    }

    public static Drawable icon(Context context) {
        if (icon == null) icon = ContextCompat.getDrawable(context, R.drawable.relay_tab_apps).mutate();
        return icon;
    }

    /** The slot's tap: the bot's menu (pill) or the launcher (icon). */
    public static void onTap(ChatActivity chat, View anchor, int account, long dialogId, int mode) {
        if (chat == null) return;
        if (mode == MODE_PILL) {
            String bot = botUserId(account, dialogId);
            if (bot != null && RelayAppsLauncher.showBot(chat, anchor, bot)) return;
        }
        RelayAppsLauncher.show(chat, anchor, RelayAppsLauncher.FROM_COMPOSER);
    }

    private static void register(ChatActivityEnterView view) {
        if (view == null) return;
        for (Iterator<WeakReference<ChatActivityEnterView>> it = views.iterator(); it.hasNext(); ) {
            ChatActivityEnterView v = it.next().get();
            if (v == null) it.remove();
            else if (v == view) return;
        }
        views.add(new WeakReference<>(view));
        if (watch == null) {
            watch = RelayAppsTabs.watch(() -> {
                for (WeakReference<ChatActivityEnterView> ref : new ArrayList<>(views)) {
                    ChatActivityEnterView v = ref.get();
                    if (v != null) v.relayRefreshAppsSlot();
                }
            });
        }
    }

    /** Debug remote ({@code composer-apps}): the top chat's slot: mode, bot, rect on screen. */
    public static JsonObject debugState(ChatActivity chat) {
        JsonObject o = new JsonObject();
        ChatActivityEnterView enter = chat != null ? chat.getChatActivityEnterView() : null;
        if (enter == null) {
            o.addProperty("chat", false);
            return o;
        }
        o.addProperty("chat", true);
        o.addProperty("dialogId", chat.getDialogId());
        int mode = enter.relayAppsMode();
        o.addProperty("mode", mode == MODE_PILL ? "pill" : mode == MODE_ICON ? "icon" : "none");
        String bot = botUserId(chat.getCurrentAccount(), chat.getDialogId());
        o.addProperty("bot", bot != null ? bot : "");
        View v = enter.relayAppsSlotView();
        o.addProperty("visible", v != null && v.getVisibility() == View.VISIBLE && v.getTag() != null);
        o.addProperty("keyboard", enter.isKeyboardVisible());
        if (v != null && v.isAttachedToWindow()) {
            int[] loc = new int[2];
            v.getLocationOnScreen(loc);
            JsonObject r = new JsonObject();
            r.addProperty("x", loc[0]);
            r.addProperty("y", loc[1]);
            r.addProperty("w", v.getWidth());
            r.addProperty("h", v.getHeight());
            r.addProperty("cx", loc[0] + v.getWidth() / 2);
            r.addProperty("cy", loc[1] + v.getHeight() / 2);
            o.add("rect", r);
        }
        o.add("card", RelayChatAppCard.debugState());
        return o;
    }
}
