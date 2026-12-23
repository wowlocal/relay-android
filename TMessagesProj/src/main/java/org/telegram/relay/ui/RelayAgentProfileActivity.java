package org.telegram.relay.ui;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.content.Context;
import android.view.View;
import android.widget.TextView;

import org.relaychat.agent.control.AgentChats;
import org.relaychat.agent.control.AgentProfile;
import org.telegram.relay.agent.RelayAgentModelClient;
import org.telegram.relay.agent.RelayAgentSheet;
import org.telegram.relay.agent.RelayOtter;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** A private settings request goes to one bot DM. No content is cached in preferences. */
public final class RelayAgentProfileActivity extends UniversalFragment {
    private static final int RELOAD = 1, SKILL_BASE = 100;
    private final AgentChats.Chat bot;
    private final boolean memory;
    private final boolean ru = "ru".equals(RelayOtter.lang());
    private boolean loading = true;
    private int generation;
    private String pending, error;
    private String query = "";
    private RelayAgentFilter filter;
    private List<AgentProfile.Memory> groups = Collections.emptyList();
    private List<AgentProfile.Skill> skills = Collections.emptyList();

    public RelayAgentProfileActivity(AgentChats.Chat bot, boolean memory) {
        this.bot = bot;
        this.memory = memory;
    }

    /** Settings search may be opened before the sheet has looked up the current bot. */
    public static void open(BaseFragment from, boolean memory) {
        int account = from.getCurrentAccount();
        RelayAgentSheet.loadChoice(account, (bots, chosen, current) -> {
            if (from.isFinished || !from.isLastFragment() || from.getCurrentAccount() != account) return;
            for (AgentChats.Chat bot : bots) {
                if (bot.botUserId.equals(current)) {
                    from.presentFragment(new RelayAgentProfileActivity(bot, memory));
                    return;
                }
            }
            from.presentFragment(new RelayAgentSettingsActivity());
        });
    }

    @Override protected boolean useSimpleActionBar() { return true; }
    @Override public boolean isSupportEdgeToEdge() { return true; }
    @Override protected RecyclerListView getListViewForSimpleGlass() { return listView; }
    @Override protected CharSequence getTitle() {
        return memory ? (ru ? "Память" : "Memory") : (ru ? "Навыки" : "Skills");
    }

    @Override public View createView(Context context) {
        setHasOwnBackground(true);
        if (!memory) filter = new RelayAgentFilter(context, getResourceProvider(), ru ? "Поиск по навыкам" : "Search skills", query, text -> {
            query = text;
            update(true);
        });
        fragmentView = super.createView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        load();
        return fragmentView;
    }

    @Override public void onFragmentDestroy() {
        generation++;
        groups = Collections.emptyList();
        skills = Collections.emptyList();
        super.onFragmentDestroy();
    }

    private void update(boolean animated) {
        if (!isFinished && listView != null && listView.adapter != null) listView.adapter.update(animated);
    }

    private void load() {
        if (pending != null) return;
        error = null;
        loading = true;
        int request = ++generation;
        update(false);
        RelayAgentModelClient.call(currentAccount, bot, memory ? "memory" : "skills", new JsonObject(), (result, problem) -> {
            if (isFinished || generation != request) return;
            loading = false;
            groups = Collections.emptyList();
            skills = Collections.emptyList();
            if (result != null) {
                if (memory) {
                    List<AgentProfile.Memory> value = AgentProfile.memory(result);
                    if (value != null) groups = value; else error = updateHint();
                } else {
                    List<AgentProfile.Skill> value = AgentProfile.skills(result);
                    if (value != null) skills = value; else error = updateHint();
                }
            } else if (RelayAgentModelClient.FORBIDDEN.equals(problem)) {
                error = ru ? "Этот раздел доступен только владельцу личного агента." : "Only the owner of a personal agent can open this section.";
            } else if (RelayAgentModelClient.OLD_SERVER.equals(problem)) {
                error = updateHint();
            } else {
                error = ru ? "Нет ответа от агента. Попробуйте ещё раз." : "No response from the agent. Please try again.";
            }
            update(false);
        });
    }

    private String updateHint() {
        return ru ? "Нужно обновить плагин агента." : "Update the agent’s plugin.";
    }

    @Override protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        if (loading) {
            items.add(UItem.asShadow(ru ? "Получаем данные от агента…" : "Loading from the agent…"));
            return;
        }
        if (error != null) {
            items.add(UItem.asShadow(error));
            items.add(UItem.asButton(RELOAD, ru ? "Обновить" : "Reload").accent());
            if (groups.isEmpty() && skills.isEmpty()) return;
        }
        if (memory) {
            items.add(UItem.asShadow(ru ? "Долговременные записи агента «" + bot.title + "». Сначала показаны последние добавленные." : "Long-term notes from " + bot.title + ", most recently added first."));
            for (AgentProfile.Memory group : groups) {
                String title = "user".equals(group.id) ? (ru ? "О вас" : "About you") : (ru ? "Заметки агента" : "Agent notes");
                items.add(UItem.asHeader(title + "  ·  " + group.entries.size()));
                if (!group.enabled) {
                    items.add(UItem.asShadow(ru ? "Этот раздел памяти отключён." : "This part of memory is turned off."));
                } else if (group.entries.isEmpty()) {
                    items.add(UItem.asShadow(ru ? "Пока нет записей." : "No notes yet."));
                } else {
                    for (String text : group.entries) {
                        TextView note = new TextView(listView.getContext());
                        note.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText, getResourceProvider()));
                        note.setTextSize(16);
                        note.setLineSpacing(dp(2), 1f);
                        note.setPadding(dp(20), dp(12), dp(20), dp(12));
                        note.setText(text);
                        note.setSaveEnabled(false);
                        items.add(UItem.asCustom(note));
                    }
                    items.add(UItem.asShadow(null));
                }
            }
        } else {
            items.add(UItem.asCustom(-10, filter));
            int count = 0;
            for (AgentProfile.Skill skill : skills) if (skill.enabled) count++;
            items.add(UItem.asShadow(ru ? "Изменения действуют в Relay для всех чатов с агентом «" + bot.title + "»." : "Changes apply to all Relay chats with " + bot.title + "."));
            items.add(UItem.asHeader(ru ? "Включено " + count + " из " + skills.size() : "Enabled " + count + " of " + skills.size()));
            int visible = 0;
            for (int i = 0; i < skills.size(); i++) {
                AgentProfile.Skill s = skills.get(i);
                if (!AgentProfile.matches(query, s.id, s.title(), s.category, s.description)) continue;
                String detail = s.description.isEmpty() ? s.category : s.description;
                if (s.locked != null) detail = "essential".equals(s.locked)
                        ? (ru ? "Обязательный навык Hermes" : "Required by Hermes")
                        : (ru ? "Отключён в настройках Hermes" : "Disabled in Hermes settings");
                if (s.id.equals(pending)) detail = ru ? "Сохраняем…" : "Saving…";
                items.add(UItem.asButtonCheck(SKILL_BASE + i, s.title(), detail)
                        .setChecked(s.id.equals(pending) ? !s.enabled : s.enabled)
                        .setEnabled(s.locked == null && pending == null));
                visible++;
            }
            if (visible == 0) {
                items.add(UItem.asShadow(skills.isEmpty() ? (ru ? "У агента пока нет навыков." : "No skills yet.") : (ru ? "Навыки не найдены." : "No matching skills.")));
            }
        }
        if (error == null) items.add(UItem.asButton(RELOAD, ru ? "Обновить" : "Refresh").accent().setEnabled(pending == null));
        items.add(UItem.asShadow(null));
    }

    @Override protected void onClick(UItem item, View view, int position, float x, float y) {
        if (loading || pending != null) return;
        if (item.id == RELOAD) { load(); return; }
        int index = item.id - SKILL_BASE;
        if (memory || index < 0 || index >= skills.size()) return;
        AgentProfile.Skill skill = skills.get(index);
        if (skill.locked != null) return;
        boolean on = !skill.enabled;
        pending = skill.id;
        error = null;
        update(true);
        int request = ++generation;
        RelayAgentModelClient.call(currentAccount, bot, "set_skill", skill.update(on), (reply, problem) -> {
            if (isFinished || generation != request) return;
            pending = null;
            if (skill.acknowledged(reply, on)) {
                skills.set(index, skill.withEnabled(on));
            } else if (RelayAgentModelClient.PENDING.equals(problem)) {
                load();
                return;
            } else {
                error = ru ? "Агент не подтвердил изменение. Обновите список навыков." : "Change unconfirmed. Reload the skill list.";
            }
            update(true);
        });
    }

    @Override protected boolean onLongClick(UItem item, View view, int position, float x, float y) { return false; }
}
