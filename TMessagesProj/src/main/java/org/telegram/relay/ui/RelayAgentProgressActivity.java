package org.telegram.relay.ui;

import android.content.Context;
import android.view.View;

import org.telegram.messenger.LocaleController;
import org.telegram.relay.agent.RelayAgentProgressPrefs;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

/**
 * Settings › Agent progress (docs/relay-agent-progress.md §5): an agent's progress post is one line (what it is doing
 * now; after the answer the summary «✓ 14 шагов · 2 мин») that expands into every step. The person chooses whether the
 * steps stay after the answer and whether the expanded list shows the model's reasoning. A change applies to posts
 * mapped or edited after it (iOS re-renders the newest messages; here the chat's next load).
 */
public class RelayAgentProgressActivity extends UniversalFragment {
    private static final int ID_KEEP = 1;
    private static final int ID_REASONING = 2;

    static boolean russian() {
        java.util.Locale locale = LocaleController.getInstance().getCurrentLocale();
        return locale != null && "ru".equals(locale.getLanguage());
    }

    /** The Settings row's title. */
    public static String title() {
        return russian() ? "Ход работы агентов" : "Agent progress";
    }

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
        return fragmentView;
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
        return title();
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        boolean ru = russian();
        items.add(UItem.asCheck(ID_KEEP, ru ? "Оставлять шаги после ответа" : "Keep steps after the answer").setChecked(RelayAgentProgressPrefs.keepAfterAnswer()));
        items.add(UItem.asShadow(ru
                ? "Пока агент работает, в чате видна одна строка: что он делает сейчас. Нажмите на неё, чтобы увидеть все шаги. После ответа строка сворачивается в итог («✓ 14 шагов · 2 мин»); если выключить, шаги удаляются с этого устройства."
                : "While an agent works, the chat shows one line: what it is doing now. Tap it to see every step. After the answer the line collapses to a summary (“✓ 14 steps · 2 min”); turn this off to remove the steps from this device instead."));
        items.add(UItem.asCheck(ID_REASONING, ru ? "Показывать рассуждения" : "Show reasoning").setChecked(RelayAgentProgressPrefs.showReasoning()));
        items.add(UItem.asShadow(ru ? "В развёрнутом списке шагов — ещё и рассуждения модели, если агент их присылает."
                : "The expanded list of steps also shows the model's reasoning, when the agent sends it."));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (item.id == ID_KEEP) {
            RelayAgentProgressPrefs.setKeepAfterAnswer(!RelayAgentProgressPrefs.keepAfterAnswer());
        } else if (item.id == ID_REASONING) {
            RelayAgentProgressPrefs.setShowReasoning(!RelayAgentProgressPrefs.showReasoning());
        } else {
            return;
        }
        if (listView != null && listView.adapter != null) listView.adapter.update(true);
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
