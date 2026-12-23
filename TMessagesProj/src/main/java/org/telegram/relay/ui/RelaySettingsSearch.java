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
    private static final int AGENT_MEMORY = 7401;
    private static final int AGENT_SKILLS = 7402;
    private static final int AGENT_PAGE = 7403;
    private static final String[] MEMORY = {"память", "записи", "memory", "notes"};
    private static final String[] SKILLS = {"навыки", "скиллы", "skills"};
    private static final String[] AGENT = {"агент", "agent", "выдра", "otter"};
    private static final String[] WORDS = {"модель", "агента", "model", "agent", "провайдер", "provider", "gigachat", "cloud.ru"};

    public static ProfileActivity.SearchAdapter.SearchResult agentModel(BaseFragment f) {
        boolean ru = "ru".equals(RelayOtter.lang());
        return new ProfileActivity.SearchAdapter.SearchResult(AGENT_MODEL, AgentModels.Texts.title(ru), null,
                ru ? "Мой агент" : "My Agent", null,
                R.drawable.msg_bot, () -> RelayAgentNavigation.openAgentModel(f));
    }

    public static ProfileActivity.SearchAdapter.SearchResult agentSection(BaseFragment from, int index) {
        boolean ru = "ru".equals(RelayOtter.lang());
        String agent = ru ? "Мой агент" : "My Agent";
        if (index == 0) return new ProfileActivity.SearchAdapter.SearchResult(AGENT_PAGE, agent, null,
                agent, null, R.drawable.msg_bot, () -> from.presentFragment(new RelayAgentSettingsActivity()));
        boolean memory = index == 1;
        String title = memory ? (ru ? "Память" : "Memory") : (ru ? "Навыки" : "Skills");
        return new ProfileActivity.SearchAdapter.SearchResult(memory ? AGENT_MEMORY : AGENT_SKILLS, title, null,
                agent, null, R.drawable.msg_bot, () -> RelayAgentProfileActivity.open(from, memory));
    }

    /** Whether every word typed starts one of the entry's words (its title alone would miss «провайдер»). */
    public static boolean matches(int guid, String[] typed) {
        final String[] words;
        if (guid == AGENT_MODEL) words = WORDS;
        else if (guid == AGENT_MEMORY) words = MEMORY;
        else if (guid == AGENT_SKILLS) words = SKILLS;
        else if (guid == AGENT_PAGE) words = AGENT;
        else return false;
        boolean any = false;
        for (String t : typed) {
            String word = t.toLowerCase(Locale.ROOT);
            if (word.isEmpty()) continue;
            boolean found = false;
            for (String w : words) found |= w.startsWith(word);
            if (!found) return false;
            any = true;
        }
        return any;
    }
}
