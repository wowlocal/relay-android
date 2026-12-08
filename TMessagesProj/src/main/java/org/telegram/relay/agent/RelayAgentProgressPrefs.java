package org.telegram.relay.agent;

import android.content.Context;
import android.content.SharedPreferences;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.relay.mattermost.agents.AgentProgressBlock;

/**
 * Settings › Agent progress (docs/relay-agent-progress.md §5): whether an agent's progress post shows the model's
 * reasoning when expanded, and whether its steps stay (collapsed to «✓ 14 шагов · 2 мин») after the answer. Device-wide,
 * as {@link RelayBotBanners}; read by RelayConvert when it maps a progress post.
 */
public final class RelayAgentProgressPrefs {
    private static final String PREFS = "relay_global";
    private static final String KEY_REASONING = "relay_progress_show_reasoning";
    private static final String KEY_KEEP = "relay_progress_keep_after_answer";

    private RelayAgentProgressPrefs() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean showReasoning() {
        return prefs().getBoolean(KEY_REASONING, false);
    }

    public static boolean keepAfterAnswer() {
        return prefs().getBoolean(KEY_KEEP, true);
    }

    public static void setShowReasoning(boolean value) {
        prefs().edit().putBoolean(KEY_REASONING, value).apply();
    }

    public static void setKeepAfterAnswer(boolean value) {
        prefs().edit().putBoolean(KEY_KEEP, value).apply();
    }

    /** The settings the renderer takes (an unset switch follows the bot's default). */
    public static AgentProgressBlock.Settings settings() {
        SharedPreferences prefs = prefs();
        Boolean keep = prefs.contains(KEY_KEEP) ? prefs.getBoolean(KEY_KEEP, true) : null;
        return new AgentProgressBlock.Settings(prefs.getBoolean(KEY_REASONING, false), keep);
    }
}
