package org.telegram.relay.ui;

import static org.telegram.messenger.LocaleController.getString;

import android.content.Context;
import android.view.View;

import org.relaychat.agent.control.AgentChats;
import org.telegram.messenger.R;
import org.telegram.relay.agent.RelayAgentSheet;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;
import java.util.List;

/**
 * Settings › Agent progress › Agent (docs/relay-agent-control.md, setting {@code relay.agent.bot}): which bot the agent
 * button and «Спросить» open — the person's bot DMs, newest first; «Automatic» is the bot of the latest agent work, else
 * the newest bot DM. The same choice the agent's {@code ui_settings_set relay.agent.bot} makes.
 */
public class RelayAgentSettingsActivity extends UniversalFragment {
    private static final int ID_AUTO = 1;
    private static final int ID_OTTER = 2;
    private static final int ID_MODEL = 3;
    private static final int ID_MEMORY = 4;
    private static final int ID_SKILLS = 5;
    private final boolean ru = "ru".equals(org.telegram.relay.agent.RelayOtter.lang());
    private String skillCount = "";
    private int overviewRequest;
    private int selectionRequest;
    private static final int ID_BOT_BASE = 100;

    private List<AgentChats.Chat> bots = new ArrayList<AgentChats.Chat>();
    private String chosen;
    private String current;
    /** «Модель агента»'s value: the agent's default model, read from its Hermes (docs/relay-agent-models.md). */
    private String modelLabel = "";
    private String modelLabelFor;

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        fragmentView = super.createView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        // The QA runner finds the otter's switch by its id (relay-settings-otter), as iOS's accessibilityIdentifier.
        listView.addOnChildAttachStateChangeListener(new androidx.recyclerview.widget.RecyclerView.OnChildAttachStateChangeListener() {
            @Override
            public void onChildViewAttachedToWindow(View child) {
                int position = listView.getChildAdapterPosition(child);
                UItem item = position >= 0 && listView.adapter != null ? listView.adapter.getItem(position) : null;
                if (item != null && item.id == ID_OTTER && item.viewType == org.telegram.ui.Components.UniversalAdapter.VIEW_TYPE_CHECK) {
                    org.telegram.relay.agent.RelayOtter.exposeId(child, "relay-settings-otter");
                } else if ("relay-settings-otter".equals(child.getTag())) {
                    child.setTag(null);
                    child.setAccessibilityDelegate(null);
                }
            }

            @Override
            public void onChildViewDetachedFromWindow(View child) {
            }
        });
        reload();
        return fragmentView;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (listView != null) listView.adapter.update(true); // the otter's switch after a change elsewhere
        modelLabelFor = null; // back from «Модель агента»: read the agent's model again
        loadModelLabel();
    }

    private AgentChats.Chat agent() {
        String id = current != null ? current : chosen;
        for (AgentChats.Chat bot : bots) if (bot.botUserId.equals(id)) return bot;
        return null;
    }

    private void loadModelLabel() {
        final AgentChats.Chat bot = agent();
        if (bot == null || bot.botUserId.equals(modelLabelFor)) return;
        modelLabelFor = bot.botUserId;
        modelLabel = "";
        skillCount = "";
        final int request = ++overviewRequest;
        org.telegram.relay.agent.RelayAgentModelClient.call(currentAccount, bot, "profile", new com.google.gson.JsonObject(), (answer, problem) -> {
            if (isFinished || request != overviewRequest || agent() == null || !bot.botUserId.equals(agent().botUserId)) return;
            if (answer != null) {
                try {
                    org.relaychat.agent.control.AgentModels.Route route = org.relaychat.agent.control.AgentModels.Route.of(answer.get("model"));
                    int enabled = answer.get("enabled").getAsInt();
                    int total = answer.get("total").getAsInt();
                    if (enabled >= 0 && enabled <= total) skillCount = enabled + (ru ? " из " : " of ") + total;
                    if (route != null) modelLabel = route.model;
                    if (listView != null) listView.adapter.update(false);
                    return;
                } catch (RuntimeException invalid) {
                    // Older workers can still answer the model request.
                }
            }
            if (!org.telegram.relay.agent.RelayAgentModelClient.UNAVAILABLE.equals(problem)) loadLegacyLabel(bot, request);
        });
    }

    private void loadLegacyLabel(AgentChats.Chat bot, int request) {
        org.telegram.relay.agent.RelayAgentModelClient.call(currentAccount, bot, "get", new com.google.gson.JsonObject(), new org.telegram.relay.agent.RelayAgentModelClient.Done() {
            @Override
            public void done(com.google.gson.JsonObject result, String error) {
                org.relaychat.agent.control.AgentModels.Setting s = result != null ? org.relaychat.agent.control.AgentModels.Setting.of(result) : null;
                AgentChats.Chat now = agent();
                if (isFinished || request != overviewRequest || s == null || now == null || !now.botUserId.equals(bot.botUserId)) return;
                modelLabel = s.label(s.defaultRoute);
                if (listView != null) listView.adapter.update(true);
            }
        });
    }

    /** The «Floating Otter» row's view while it is laid out on screen (the otter keeps below it: OTTE-010), else null. */
    public View otterRowView() {
        if (listView == null || listView.adapter == null) return null;
        for (int i = 0; i < listView.getChildCount(); i++) {
            View child = listView.getChildAt(i);
            int position = listView.getChildAdapterPosition(child);
            UItem item = position >= 0 ? listView.adapter.getItem(position) : null;
            if (item != null && item.id == ID_OTTER) return child;
        }
        return null;
    }

    /** Settings › Agent with a row flashing (the agent's ui_settings, the otter's «Настройки»). */
    public void highlightRow(String settingId) {
        if (listView == null || !"relay.otter".equals(settingId)) return;
        listView.highlightRow(() -> {
            int position = -1;
            for (int i = 0; listView.adapter != null && i < listView.adapter.getItemCount(); i++) {
                UItem item = listView.adapter.getItem(i);
                if (item != null && item.id == ID_OTTER) {
                    position = i;
                    break;
                }
            }
            if (position >= 0 && listView.getLayoutManager() instanceof androidx.recyclerview.widget.LinearLayoutManager) {
                ((androidx.recyclerview.widget.LinearLayoutManager) listView.getLayoutManager()).scrollToPositionWithOffset(position, org.telegram.messenger.AndroidUtilities.dp(60));
            }
            return position;
        });
    }

    private void reload() {
        int request = ++selectionRequest;
        RelayAgentSheet.loadChoice(currentAccount, (list, chosenBot, currentBot) -> {
            if (isFinished || request != selectionRequest) return;
            bots = list;
            chosen = chosenBot;
            current = currentBot;
            loadModelLabel();
            if (listView != null) listView.adapter.update(true);
        });
    }

    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    protected CharSequence getTitle() {
        return ru ? "Мой агент" : "My Agent";
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (agent() != null) {
            items.add(UItem.asHeader(agent().title));
            items.add(UItem.asButton(ID_MODEL, R.drawable.msg_customize, ru ? "Модель агента" : "Agent Model", modelLabel));
            items.add(UItem.asButton(ID_MEMORY, R.drawable.msg_archive, ru ? "Память" : "Memory"));
            items.add(UItem.asButton(ID_SKILLS, R.drawable.msg_fave, ru ? "Навыки" : "Skills", skillCount));
            items.add(UItem.asShadow(null));
        }
        items.add(UItem.asHeader(getString(R.string.RelayAgentPageHeader)));
        items.add(UItem.asRadio(ID_AUTO, getString(R.string.RelayAgentAutomatic)).setChecked(chosen == null));
        for (int i = 0; i < bots.size(); i++) {
            AgentChats.Chat bot = bots.get(i);
            items.add(UItem.asRadio(ID_BOT_BASE + i, bot.title).setChecked(bot.botUserId.equals(chosen)));
        }
        String info = getString(R.string.RelayAgentPageInfo);
        if (chosen == null && current != null) {
            for (AgentChats.Chat bot : bots) {
                if (bot.botUserId.equals(current)) info = org.telegram.messenger.LocaleController.formatString(R.string.RelayAgentPageNow, bot.title) + "\n\n" + info;
            }
        }
        items.add(UItem.asShadow(bots.isEmpty() ? (ru ? "Начните диалог с агентом, чтобы настроить его здесь." : "Start a conversation with an agent to see its settings here.") : info));
        items.add(UItem.asCheck(ID_OTTER, getString(R.string.RelayOtterSetting)).setChecked(org.telegram.relay.agent.RelayOtter.isEnabled()));
        items.add(UItem.asShadow(org.telegram.messenger.LocaleController.formatString(R.string.RelayOtterSettingInfo, otterName())));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_OTTER) {
            boolean on = !org.telegram.relay.agent.RelayOtter.isEnabled();
            org.telegram.relay.agent.RelayOtter.setEnabled(on);
            if (view instanceof org.telegram.ui.Cells.TextCheckCell) ((org.telegram.ui.Cells.TextCheckCell) view).setChecked(on);
            return;
        }
        if (item.id == ID_MEMORY || item.id == ID_SKILLS) {
            AgentChats.Chat bot = agent();
            if (bot != null) presentFragment(new RelayAgentProfileActivity(bot, item.id == ID_MEMORY));
            return;
        }
        if (item.id == ID_MODEL) {
            AgentChats.Chat bot = agent();
            if (bot != null) presentFragment(new RelayAgentModelActivity(bot, null));
            return;
        }
        if (item.id == ID_AUTO) {
            RelayAgentSheet.choose(currentAccount, null);
        } else if (item.id >= ID_BOT_BASE && item.id < ID_BOT_BASE + bots.size()) {
            RelayAgentSheet.choose(currentAccount, bots.get(item.id - ID_BOT_BASE).botUserId);
        } else {
            return;
        }
        reload();
    }

    /** The agent's name for the otter's footer: the agent now, else «Виталик». */
    private String otterName() {
        if (current != null) {
            for (AgentChats.Chat bot : bots) if (bot.botUserId.equals(current)) return bot.title;
        }
        return "ru".equals(org.telegram.relay.agent.RelayOtter.lang()) ? "Виталик" : "Vitalik";
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
