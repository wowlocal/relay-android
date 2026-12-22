package org.telegram.relay.ui;

import org.relaychat.agent.control.AgentModels;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.relay.agent.RelayAgentNavigation;
import org.telegram.relay.agent.RelayOtter;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ProfileActivity;

import java.util.Locale;

/** Relay's own page in Settings search (iOS {@code relaySettingsSearchableItems}): «Модель агента». */
public final class RelaySettingsSearch {
    private RelaySettingsSearch() {
    }

    private static final int AGENT_MODEL = 7400;
    private static final String[] WORDS = {"модель", "агента", "model", "agent", "провайдер", "provider", "gigachat", "cloud.ru"};

    public static ProfileActivity.SearchAdapter.SearchResult agentModel(BaseFragment f) {
        boolean ru = "ru".equals(RelayOtter.lang());
        return new ProfileActivity.SearchAdapter.SearchResult(AGENT_MODEL, AgentModels.Texts.title(ru), null,
                RelayAgentProgressActivity.screenTitle(), LocaleController.getString(R.string.RelayAgentPage),
                R.drawable.msg_bot, () -> RelayAgentNavigation.openAgentModel(f));
    }

    /** Whether every word typed starts one of the entry's words (its title alone would miss «провайдер»). */
    public static boolean matches(int guid, String[] typed) {
        if (guid != AGENT_MODEL) return false;
        boolean any = false;
        for (String t : typed) {
            String word = t.toLowerCase(Locale.ROOT);
            if (word.isEmpty()) continue;
            boolean found = false;
            for (String w : WORDS) found |= w.startsWith(word);
            if (!found) return false;
            any = true;
        }
        return any;
    }
}
