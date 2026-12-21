package org.relaychat.agent.control;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * The agent's model and provider (docs/relay-agent-models.md): what the bot's Hermes reports for Settings › Агент ›
 * Модель агента ({@code POST /v2/agent-settings} op {@code get}, server plugin 0.27.0, Hermes relay_browser 0.37.0)
 * and the words the page shows. iOS: {@code RelayBrowserKit/RelayAgentModels.swift} (same JSON, same words).
 */
public final class AgentModels {
    private AgentModels() {
    }

    public static final String SETTING = "agent.model";
    public static final String SCOPE_DEFAULT = "default";
    public static final String SCOPE_CHAT = "chat";

    /** A provider and model, as the agent names them. */
    public static final class Route {
        public final String provider;
        public final String model;
        public final String providerName;

        public Route(String provider, String model, String providerName) {
            this.provider = provider == null ? "" : provider;
            this.model = model;
            this.providerName = providerName == null ? "" : providerName;
        }

        public static Route of(JsonElement e) {
            if (e == null || !e.isJsonObject()) return null;
            JsonObject o = e.getAsJsonObject();
            String model = str(o, "model");
            if (model == null || model.isEmpty()) return null;
            return new Route(str(o, "provider"), model, str(o, "provider_name"));
        }

        /** The {@code value} of a set. */
        public JsonObject json() {
            JsonObject o = new JsonObject();
            o.addProperty("provider", provider);
            o.addProperty("model", model);
            return o;
        }

        public boolean same(Route other) {
            if (other == null) return false;
            return model.equals(other.model) && (provider.isEmpty() || other.provider.isEmpty() || provider.equals(other.provider));
        }
    }

    public static final class Model {
        public final String id;
        public final String title;
        public final int context;
        /** null: unknown. */
        public final Boolean tools;
        public final boolean reasoning;
        public final boolean vision;
        /** free, $, $$, $$$ or null. */
        public final String price;

        public Model(String id, String title, int context, Boolean tools, boolean reasoning, boolean vision, String price) {
            this.id = id;
            this.title = title;
            this.context = context;
            this.tools = tools;
            this.reasoning = reasoning;
            this.vision = vision;
            this.price = price;
        }

        static Model of(JsonElement e) {
            if (e == null || !e.isJsonObject()) return null;
            JsonObject o = e.getAsJsonObject();
            String id = str(o, "id");
            if (id == null || id.isEmpty()) return null;
            String title = str(o, "title");
            int context = o.has("context") && o.get("context").isJsonPrimitive() && o.get("context").getAsJsonPrimitive().isNumber() ? o.get("context").getAsInt() : 0;
            Boolean tools = o.has("tools") && o.get("tools").isJsonPrimitive() && o.get("tools").getAsJsonPrimitive().isBoolean() ? o.get("tools").getAsBoolean() : null;
            String price = str(o, "price");
            if (price != null && !("free".equals(price) || "$".equals(price) || "$$".equals(price) || "$$$".equals(price))) price = null;
            return new Model(id, title == null || title.isEmpty() ? null : title, context, tools, bool(o, "reasoning"), bool(o, "vision"), price);
        }

        /** The catalog's name, else the id without its vendor ({@code GigaChat/GigaChat-4-708B-A41} → {@code GigaChat-4-708B-A41}). */
        public String displayTitle() {
            if (title != null) return title;
            int slash = id.lastIndexOf('/');
            return slash >= 0 && slash < id.length() - 1 ? id.substring(slash + 1) : id;
        }

        /** «1M контекст · инструменты · бесплатно»; «200K context · no tools · $$». */
        public String subtitle(boolean russian) {
            List<String> parts = new ArrayList<String>();
            if (context > 0) parts.add(contextLabel(context) + (russian ? " контекст" : " context"));
            if (tools != null) parts.add(tools ? (russian ? "инструменты" : "tools") : (russian ? "без инструментов" : "no tools"));
            // The price before the capabilities: a narrow row cuts the end off.
            if (price != null) parts.add("free".equals(price) ? (russian ? "бесплатно" : "free") : price);
            if (reasoning) parts.add(russian ? "рассуждения" : "reasoning");
            if (vision) parts.add(russian ? "изображения" : "vision");
            StringBuilder b = new StringBuilder();
            for (String p : parts) {
                if (b.length() > 0) b.append(" · ");
                b.append(p);
            }
            return b.toString();
        }
    }

    public static final class Provider {
        public final String id;
        public final String name;
        public final List<Model> models;
        public final int total;

        Provider(String id, String name, List<Model> models, int total) {
            this.id = id;
            this.name = name;
            this.models = Collections.unmodifiableList(models);
            this.total = total;
        }

        static Provider of(JsonElement e) {
            if (e == null || !e.isJsonObject()) return null;
            JsonObject o = e.getAsJsonObject();
            String id = str(o, "id");
            if (id == null || id.isEmpty()) return null;
            String name = str(o, "name");
            List<Model> models = new ArrayList<Model>();
            JsonArray list = o.has("models") && o.get("models").isJsonArray() ? o.getAsJsonArray("models") : new JsonArray();
            for (JsonElement m : list) {
                Model model = Model.of(m);
                if (model != null) models.add(model);
            }
            int total = o.has("total") && o.get("total").isJsonPrimitive() ? o.get("total").getAsInt() : models.size();
            return new Provider(id, name == null || name.isEmpty() ? id : name, models, total);
        }
    }

    /** The agent's {@code agent.model} setting. */
    public static final class Setting {
        public final Route defaultRoute;
        /** This chat's own model (null: it follows the default). */
        public final Route chatRoute;
        public final boolean chatAvailable;
        public final List<Provider> providers;
        public final String running;
        /** Opened from a chat the agent has no conversation in yet ({@code no_session}): «Для этого чата» shown disabled. */
        public final String chatUnavailable;

        public Setting(Route defaultRoute, Route chatRoute, boolean chatAvailable, List<Provider> providers, String running) {
            this(defaultRoute, chatRoute, chatAvailable, providers, running, null);
        }

        public Setting(Route defaultRoute, Route chatRoute, boolean chatAvailable, List<Provider> providers, String running, String chatUnavailable) {
            this.defaultRoute = defaultRoute;
            this.chatRoute = chatRoute;
            this.chatAvailable = chatAvailable;
            this.providers = providers;
            this.running = running;
            this.chatUnavailable = chatUnavailable;
        }

        /** From the {@code get} answer {@code {ok, settings: [{id: "agent.model", ...}]}}, or null. */
        public static Setting parse(String json) {
            try {
                return of(JsonParser.parseString(json).getAsJsonObject());
            } catch (Exception e) {
                return null;
            }
        }

        public static Setting of(JsonObject answer) {
            if (answer == null) return null;
            JsonArray settings;
            if (answer.has("settings") && answer.get("settings").isJsonArray()) {
                settings = answer.getAsJsonArray("settings");
            } else {
                settings = new JsonArray();
                settings.add(answer);
            }
            for (JsonElement e : settings) {
                if (!e.isJsonObject() || !SETTING.equals(str(e.getAsJsonObject(), "id"))) continue;
                JsonObject s = e.getAsJsonObject();
                List<Provider> providers = new ArrayList<Provider>();
                if (s.has("providers") && s.get("providers").isJsonArray()) {
                    for (JsonElement p : s.getAsJsonArray("providers")) {
                        Provider provider = Provider.of(p);
                        if (provider != null) providers.add(provider);
                    }
                }
                String running = str(s, "running");
                String unavailable = str(s, "chat_unavailable");
                return new Setting(Route.of(s.get("default")), Route.of(s.get("chat")), bool(s, "chat_available"),
                        Collections.unmodifiableList(providers), running == null || running.isEmpty() ? null : running,
                        unavailable == null || unavailable.isEmpty() ? null : unavailable);
            }
            return null;
        }

        public Route effective() {
            return chatRoute != null ? chatRoute : defaultRoute;
        }

        /** The route the checkmark is on in a scope. */
        public Route checked(String scope) {
            return SCOPE_CHAT.equals(scope) ? effective() : defaultRoute;
        }

        public Setting withDefault(Route route) {
            return new Setting(route, chatRoute, chatAvailable, providers, running, chatUnavailable);
        }

        public Setting withChat(Route route) {
            return new Setting(defaultRoute, route, chatAvailable, providers, running, chatUnavailable);
        }

        public Model model(Route route) {
            if (route == null) return null;
            for (Provider p : providers) {
                if (!route.provider.isEmpty() && !p.id.equals(route.provider)) continue;
                for (Model m : p.models) if (m.id.equals(route.model)) return m;
            }
            return null;
        }

        public String providerName(String id) {
            for (Provider p : providers) if (p.id.equals(id)) return p.name;
            return id;
        }

        /** «GigaChat-4-708B-A41 · Cloud.ru»: the row's value and the toast's text. */
        public String label(Route route) {
            if (route == null) return "";
            Model m = model(route);
            String title = m != null ? m.displayTitle() : new Model(route.model, null, 0, null, false, false, null).displayTitle();
            String provider = !route.providerName.isEmpty() ? route.providerName : providerName(route.provider);
            return provider == null || provider.isEmpty() ? title : title + " · " + provider;
        }
    }

    /** 1000000 → «1M», 1500000 → «1.5M», 262144 → «262K», 8192 → «8K». */
    public static String contextLabel(int tokens) {
        if (tokens >= 1_000_000) {
            double rounded = Math.round(tokens / 100_000.0) / 10.0;
            return (rounded == Math.rint(rounded) ? String.valueOf((long) rounded) : String.format(Locale.US, "%.1f", rounded)) + "M";
        }
        return Math.max(1, Math.round(tokens / 1000.0)) + "K";
    }

    /** The page's and toast's words (iOS {@code RelayAgentModelTexts}). */
    public static final class Texts {
        private Texts() {
        }

        public static String title(boolean ru) { return ru ? "Модель агента" : "Agent Model"; }
        public static String scopeHeader(boolean ru) { return ru ? "Применить" : "Apply to"; }
        public static String scopeDefault(boolean ru) { return ru ? "По умолчанию" : "Default"; }
        public static String scopeDefaultSubtitle(boolean ru) { return ru ? "Во всех чатах с агентом" : "Every chat with the agent"; }
        public static String scopeChat(boolean ru) { return ru ? "Для этого чата" : "This Chat"; }
        public static String scopeChatSubtitle(boolean ru) { return ru ? "Только в этой теме" : "Only in this topic"; }
        public static String resetChat(boolean ru) { return ru ? "Как по умолчанию" : "Use Default"; }
        public static String chatUnavailable(boolean ru) {
            return ru ? "Чтобы выбрать модель только для этого чата, сначала напишите агенту здесь." : "To pick a model for this chat only, write to the agent here first.";
        }
        public static String footer(boolean ru) {
            return ru ? "Агент переключится на выбранную модель со следующего сообщения. Список — из провайдеров, настроенных у агента."
                    : "The agent switches to the chosen model from your next message. The list comes from the providers set up for the agent.";
        }
        public static String chatFooter(boolean ru, String defaultLabel) {
            return ru ? "В остальных чатах — модель по умолчанию: " + defaultLabel + "." : "Other chats use the default: " + defaultLabel + ".";
        }
        public static String loading(boolean ru) { return ru ? "Загрузка…" : "Loading…"; }
        public static String noDetails(boolean ru) { return ru ? "Нет сведений о модели" : "No details"; }
        public static String unavailable(boolean ru) {
            return ru ? "Агент сейчас недоступен: его компьютер выключен или спит. Попробуйте позже." : "The agent is not reachable right now: its computer is off or asleep. Try again later.";
        }
        public static String forbidden(boolean ru) { return ru ? "Менять модель этого агента может только его владелец." : "Only the agent's owner can change its model."; }
        public static String oldServer(boolean ru) {
            return ru ? "Сервер ещё не умеет менять модель агента: нужен плагин Relay 0.27 или новее." : "The server cannot change the agent's model yet: it needs the Relay plugin 0.27 or later.";
        }
        public static String failed(boolean ru) { return ru ? "Не удалось сменить модель" : "Could not change the model"; }
        public static String pending(boolean ru) {
            return ru ? "Агент ещё не ответил: модель может смениться чуть позже." : "The agent has not answered yet: the model may still change in a moment.";
        }
        public static String toast(boolean ru, String label, boolean chat) {
            return ru ? (chat ? "Модель в этом чате: " : "Модель агента: ") + label : (chat ? "Model in this chat: " : "Agent model: ") + label;
        }
        public static String toastReset(boolean ru, String label) {
            return ru ? "Этот чат снова на модели по умолчанию: " + label : "This chat is back on the default: " + label;
        }
        public static String undo(boolean ru) { return ru ? "Отменить" : "Undo"; }
        public static String more(boolean ru, int count) { return ru ? "и ещё " + count : "and " + count + " more"; }
    }

    private static String str(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : null;
    }

    private static boolean bool(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() && e.getAsBoolean();
    }
}
