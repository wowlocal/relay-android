package org.telegram.relay.ui;

import android.content.Context;
import android.view.View;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import org.relaychat.agent.control.AgentChats;
import org.relaychat.agent.control.AgentModels;
import org.relaychat.agent.control.AgentProfile;
import org.telegram.messenger.R;
import org.telegram.relay.agent.RelayAgentModelClient;
import org.telegram.relay.agent.RelayOtter;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;

/**
 * Settings › Agent progress › Agent › «Модель агента» (docs/relay-agent-models.md): the agent's own model and provider,
 * read from and changed through its Hermes ({@code POST /v2/agent-settings}). Telegram's list page: a scope section
 * when opened from the agent's chat («По умолчанию» / «Для этого чата»), a section per provider with its models
 * (the radio on the current one, context · tools · price under the name); a pick applies at once with an Undo bulletin.
 * iOS: {@code RelayAgentModelController}.
 */
public class RelayAgentModelActivity extends UniversalFragment {
    private static final int ID_SCOPE_DEFAULT = 1;
    private static final int ID_SCOPE_CHAT = 2;
    private static final int ID_RESET = 3;
    private static final int ID_MODEL_BASE = 1000;

    private final AgentChats.Chat bot;
    /** The topic it was opened from: null from Settings (default only), "" the DM's top level. */
    private final String chatRoot;
    private final boolean ru = "ru".equals(RelayOtter.lang());

    private AgentModels.Setting setting;
    private String scope;
    private String query = "";
    private RelayAgentFilter filter;
    private boolean loading = true;
    private boolean applying;
    private String error;
    /** The rows' routes by item id. */
    private final ArrayList<AgentModels.Route> rows = new ArrayList<AgentModels.Route>();

    public RelayAgentModelActivity(AgentChats.Chat bot, String chatRoot) {
        this.bot = bot;
        this.chatRoot = chatRoot;
        this.scope = chatRoot != null ? AgentModels.SCOPE_CHAT : AgentModels.SCOPE_DEFAULT;
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        filter = new RelayAgentFilter(context, getResourceProvider(), ru ? "Поиск модели или провайдера" : "Find a model or provider", query, text -> {
            query = text;
            if (listView != null && listView.adapter != null) listView.adapter.update(true);
        });
        fragmentView = super.createView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        load(false);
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
        return AgentModels.Texts.title(ru);
    }

    private JsonObject chatArgs() {
        if (chatRoot == null) return null;
        JsonObject chat = new JsonObject();
        chat.addProperty("root_id", chatRoot);
        return chat;
    }

    private void load(boolean refresh) {
        JsonObject args = new JsonObject();
        if (chatRoot != null) args.add("chat", chatArgs());
        if (refresh) args.addProperty("refresh", true);
        RelayAgentModelClient.call(currentAccount, bot, "get", args, new RelayAgentModelClient.Done() {
            @Override
            public void done(JsonObject result, String err) {
                loading = false;
                if (isFinished) return;
                if (result != null) {
                    AgentModels.Setting s = AgentModels.Setting.of(result);
                    if (s != null) {
                        setting = s;
                        error = null;
                        if (!s.chatAvailable) scope = AgentModels.SCOPE_DEFAULT;
                    } else if (setting == null) {
                        error = RelayAgentModelClient.OLD_SERVER;
                    }
                } else if (setting == null) {
                    error = err;
                }
                update();
            }
        });
    }

    private void update() {
        if (listView != null && listView.adapter != null) listView.adapter.update(true);
    }

    private String errorText(String err) {
        if (RelayAgentModelClient.UNAVAILABLE.equals(err)) return AgentModels.Texts.unavailable(ru);
        if (RelayAgentModelClient.FORBIDDEN.equals(err)) return AgentModels.Texts.forbidden(ru);
        if (RelayAgentModelClient.OLD_SERVER.equals(err)) return AgentModels.Texts.oldServer(ru);
        if (RelayAgentModelClient.PENDING.equals(err)) return AgentModels.Texts.pending(ru);
        return AgentModels.Texts.failed(ru) + ": " + err;
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        rows.clear();
        if (setting == null) {
            items.add(UItem.asShadow(loading ? AgentModels.Texts.loading(ru) : errorText(error)));
            return;
        }
        if (setting.chatAvailable || setting.chatUnavailable != null) {
            items.add(UItem.asHeader(AgentModels.Texts.scopeHeader(ru)));
            items.add(UItem.asRadio2(ID_SCOPE_DEFAULT, AgentModels.Texts.scopeDefault(ru), AgentModels.Texts.scopeDefaultSubtitle(ru)).setChecked(AgentModels.SCOPE_DEFAULT.equals(scope)));
            items.add(UItem.asRadio2(ID_SCOPE_CHAT, AgentModels.Texts.scopeChat(ru), AgentModels.Texts.scopeChatSubtitle(ru)).setChecked(AgentModels.SCOPE_CHAT.equals(scope)).setEnabled(setting.chatAvailable));
            if (!setting.chatAvailable) {
                items.add(UItem.asShadow(AgentModels.Texts.chatUnavailable(ru)));
            }
            if (AgentModels.SCOPE_CHAT.equals(scope) && setting.chatRoute != null) {
                items.add(UItem.asButton(ID_RESET, AgentModels.Texts.resetChat(ru)).accent());
            }
            items.add(UItem.asShadow(AgentModels.SCOPE_CHAT.equals(scope) ? AgentModels.Texts.chatFooter(ru, setting.label(setting.defaultRoute)) : null));
        }
        AgentModels.Route checked = setting.checked(scope);
        items.add(UItem.asCustom(-10, filter));
        String current = setting.label(checked);
        if (!current.isEmpty()) items.add(UItem.asShadow((ru ? "Сейчас у агента «" + bot.title + "» — " : "Current model for " + bot.title + " · ") + current));
        int missing = 0;
        for (AgentModels.Provider provider : setting.providers) {
            missing += Math.max(0, provider.total - provider.models.size());
            ArrayList<AgentModels.Model> visible = new ArrayList<>();
            for (AgentModels.Model model : provider.models) {
                if (AgentProfile.matches(query, provider.name, provider.id, model.displayTitle(), model.id, model.subtitle(ru))) visible.add(model);
            }
            if (visible.isEmpty()) continue;
            items.add(UItem.asHeader(provider.name + "  ·  " + visible.size()));
            for (AgentModels.Model model : visible) {
                AgentModels.Route route = new AgentModels.Route(provider.id, model.id, provider.name);
                rows.add(route);
                boolean on = checked != null && checked.model.equals(model.id) && (checked.provider.isEmpty() || checked.provider.equals(provider.id));
                String subtitle = model.subtitle(ru);
                // Every row is a two-line radio (one radio side for the whole list); RadioButtonCell needs a value.
                int id = ID_MODEL_BASE + rows.size() - 1;
                items.add(UItem.asRadio2(id, model.displayTitle(), subtitle.isEmpty() ? AgentModels.Texts.noDetails(ru) : subtitle).setChecked(on));
            }
            if (query.isEmpty() && provider.total > provider.models.size()) {
                items.add(UItem.asShadow(AgentModels.Texts.more(ru, provider.total - provider.models.size())));
            } else {
                items.add(UItem.asShadow(null));
            }
        }
        if (missing > 0 && !query.trim().isEmpty()) {
            items.add(UItem.asShadow(ru ? "Поиск по загруженным моделям. Не загружено " + missing + "." : "Searching loaded models only. " + missing + " not loaded."));
        } else {
            items.add(UItem.asShadow(rows.isEmpty() ? (ru ? "Модели не найдены." : "No matching models.") : AgentModels.Texts.footer(ru)));
        }
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (setting == null || applying) return;
        if (item.id == ID_SCOPE_CHAT && !setting.chatAvailable) return;
        if (item.id == ID_SCOPE_DEFAULT || item.id == ID_SCOPE_CHAT) {
            scope = item.id == ID_SCOPE_CHAT ? AgentModels.SCOPE_CHAT : AgentModels.SCOPE_DEFAULT;
            update();
            return;
        }
        if (item.id == ID_RESET) {
            if (setting.chatRoute != null) apply(AgentModels.SCOPE_CHAT, null, null, false);
            return;
        }
        int index = item.id - ID_MODEL_BASE;
        if (index < 0 || index >= rows.size()) return;
        AgentModels.Route route = rows.get(index);
        if (route.same(setting.checked(scope)) && (AgentModels.SCOPE_DEFAULT.equals(scope) || setting.chatRoute != null)) return;
        apply(scope, route, null, false);
    }

    /** One set: the radio moves at once, the agent applies it, the bulletin offers Undo; a refusal moves it back. */
    private void apply(final String applyScope, final AgentModels.Route value, String undoId, final boolean isUndo) {
        final AgentModels.Setting before = setting;
        if (before == null || applying) return;
        applying = true;
        setting = AgentModels.SCOPE_CHAT.equals(applyScope) ? before.withChat(value) : before.withDefault(value != null ? value : before.defaultRoute);
        update();
        JsonObject args = new JsonObject();
        args.addProperty("setting", AgentModels.SETTING);
        args.addProperty("scope", applyScope);
        args.add("value", value != null ? value.json() : JsonNull.INSTANCE);
        if (undoId != null) args.addProperty("undo_id", undoId);
        if (AgentModels.SCOPE_CHAT.equals(applyScope) && chatRoot != null) args.add("chat", chatArgs());
        RelayAgentModelClient.call(currentAccount, bot, "set", args, new RelayAgentModelClient.Done() {
            @Override
            public void done(JsonObject result, String err) {
                applying = false;
                if (isFinished || getParentActivity() == null) return;
                if (result == null) {
                    setting = before;
                    update();
                    // What the agent has now decides (a slow answer may still have applied): read it again.
                    load(false);
                    BulletinFactory.of(RelayAgentModelActivity.this).createSimpleBulletin(R.raw.error, errorText(err)).show();
                    return;
                }
                load(false);
                if (isUndo || (result.has("unchanged") && result.get("unchanged").getAsBoolean())) return;
                final AgentModels.Route previous = AgentModels.Route.of(result.get("previous"));
                final String newUndo = result.has("undo_id") && result.get("undo_id").isJsonPrimitive() ? result.get("undo_id").getAsString() : null;
                String text;
                if (AgentModels.SCOPE_CHAT.equals(applyScope) && value == null) {
                    text = AgentModels.Texts.toastReset(ru, before.label(before.defaultRoute));
                } else {
                    AgentModels.Route applied = AgentModels.Route.of(result.get("value"));
                    text = AgentModels.Texts.toast(ru, before.label(applied != null ? applied : value), AgentModels.SCOPE_CHAT.equals(applyScope));
                }
                showUndo(text, new Runnable() {
                    @Override
                    public void run() {
                        apply(applyScope, previous, AgentModels.SCOPE_DEFAULT.equals(applyScope) ? newUndo : null, true);
                    }
                });
            }
        });
    }

    private void showUndo(String text, final Runnable undo) {
        Bulletin b = BulletinFactory.of(this).createUndoBulletin(text, undo, null);
        View layout = b.getLayout();
        if (layout instanceof Bulletin.ButtonLayout && ((Bulletin.ButtonLayout) layout).getButton() instanceof Bulletin.UndoButton) {
            // «Отменить», as the agent's change bulletins (rc-2 QA AGEN-015).
            ((Bulletin.UndoButton) ((Bulletin.ButtonLayout) layout).getButton()).setText(AgentModels.Texts.undo(ru));
        }
        if (layout != null) layout.setTag("relay-agent-model-toast");
        b.show();
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
