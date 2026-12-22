package org.relaychat.agent.control;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The settings an agent can read and change on Relay for Android (docs/relay-agent-control.md, "(a) Settings control",
 * "(e) Android parity"; iOS {@code RelayBrowserKit.RelaySettingsCatalog}): ids, titles in Russian and English, types,
 * allowed values, the page each lives on. The ids are the contract shared with iOS
 * ({@code src/test/resources/control/settings_catalog.json} is the iOS copy the tests compare against); where Android's
 * setting differs the entry says so with its own type or values (text size is Telegram-Android's point size, the
 * themes are Android's). {@link #ANDROID_ONLY} lists the settings iOS has no row for. Pure: what reads and writes each
 * one lives in the app ({@code org.telegram.relay.agent.RelaySettingsRegistry}), keyed by these ids.
 */
public final class SettingsCatalog {
    private SettingsCatalog() {
    }

    public enum Kind {
        BOOL("bool"), ENUM("enum"), INT("int"), STRING("string"), ACTION("action"), PAGE("page");

        public final String raw;

        Kind(String raw) {
            this.raw = raw;
        }
    }

    public enum Scope {
        DEVICE, ACCOUNT, SERVER;

        public String raw() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    public static final class Option {
        public final String value;
        public final String ru;
        public final String en;

        public Option(String value, String ru, String en) {
            this.value = value;
            this.ru = ru;
            this.en = en;
        }

        public String title(String lang) {
            return "ru".equals(lang) ? ru : en;
        }
    }

    public static final class Setting {
        public final String id;
        public final String section;
        public final String ru;
        public final String en;
        public final Kind kind;
        public final List<Option> options;
        /** int range (inclusive), or null. */
        public final Integer min;
        public final Integer max;
        /** {@code larger} / {@code smaller} move this much (int settings). */
        public final int step;
        public final Scope scope;
        public final boolean settable;
        public final boolean destructive;
        public final boolean perChat;
        /** The page it lives on (a route's settings page id). */
        public final String page;
        /** The row on that page: the screen's row field ({@code AndroidUtilities.scrollToFragmentRow}), or "". */
        public final String row;
        /** Extra words the list query matches (both languages). */
        public final List<String> synonyms;

        Setting(Builder b) {
            this.id = b.id;
            this.section = b.section;
            this.ru = b.ru;
            this.en = b.en;
            this.kind = b.kind;
            this.options = Collections.unmodifiableList(new ArrayList<Option>(b.options));
            this.min = b.min;
            this.max = b.max;
            this.step = b.step;
            this.scope = b.scope;
            this.settable = b.settable;
            this.destructive = b.destructive;
            this.perChat = b.perChat;
            this.page = b.page;
            this.row = b.row;
            this.synonyms = Collections.unmodifiableList(new ArrayList<String>(b.synonyms));
        }

        public String title(String lang) {
            return "ru".equals(lang) ? ru : en;
        }

        public Option option(String value) {
            for (Option o : options) if (o.value.equals(value)) return o;
            return null;
        }

        /** Reads {@code raw} (a JSON value) as this setting's type against {@code options} (the catalog's or the run time's). */
        public Coerced coerce(JsonElement raw, List<Option> runtimeOptions) {
            List<Option> opts = runtimeOptions != null ? runtimeOptions : options;
            if (!settable) return Coerced.notSettable();
            JsonPrimitive p = raw != null && raw.isJsonPrimitive() ? raw.getAsJsonPrimitive() : null;
            switch (kind) {
                case BOOL: {
                    if (p != null && p.isBoolean()) return Coerced.of(Input.bool(p.getAsBoolean()));
                    if (p != null && p.isNumber()) return Coerced.of(Input.bool(p.getAsDouble() != 0));
                    if (p != null && p.isString()) {
                        String s = p.getAsString().trim().toLowerCase(Locale.ROOT);
                        if (TRUE_WORDS.contains(s)) return Coerced.of(Input.bool(true));
                        if (FALSE_WORDS.contains(s)) return Coerced.of(Input.bool(false));
                    }
                    return Coerced.bad("true or false");
                }
                case ENUM: {
                    String text = p == null ? null : p.isNumber() ? numberText(p) : p.isString() ? p.getAsString() : null;
                    if (text != null) {
                        String key = text.trim();
                        for (Option o : opts) if (o.value.equals(key)) return Coerced.of(Input.option(o.value));
                        String lower = fold(key);
                        for (Option o : opts) {
                            if (fold(o.value).equals(lower) || fold(o.ru).equals(lower) || fold(o.en).equals(lower)) {
                                return Coerced.of(Input.option(o.value));
                            }
                        }
                    }
                    return Coerced.bad(values(opts));
                }
                case INT: {
                    Integer v = null;
                    if (p != null && p.isNumber()) {
                        double d = p.getAsDouble();
                        if (d == Math.rint(d)) v = (int) d;
                    } else if (p != null && p.isString()) {
                        try {
                            v = Integer.parseInt(p.getAsString().trim());
                        } catch (NumberFormatException ignore) {
                        }
                    }
                    if (v == null || (min != null && v < min) || (max != null && v > max)) {
                        return Coerced.bad(min != null && max != null ? min + "…" + max : "an integer");
                    }
                    return Coerced.of(Input.integer(v));
                }
                case STRING:
                    if (p != null && p.isString()) return Coerced.of(Input.string(p.getAsString()));
                    return Coerced.bad("a string");
                case ACTION:
                    if (p != null && p.isString() && "run".equals(p.getAsString())) return Coerced.of(Input.run());
                    if (p != null && p.isBoolean() && p.getAsBoolean()) return Coerced.of(Input.run());
                    return Coerced.bad("\"run\"");
                default:
                    return Coerced.notSettable();
            }
        }

        public Coerced coerce(JsonElement raw) {
            return coerce(raw, null);
        }

        /** How a value reads in the person's language (the toast). */
        public String valueTitle(Object value, String lang, List<Option> runtimeOptions) {
            boolean ru = "ru".equals(lang);
            if (value instanceof JsonPrimitive) value = unwrap((JsonPrimitive) value);
            if (value instanceof Boolean) return (Boolean) value ? (ru ? "Вкл" : "On") : (ru ? "Выкл" : "Off");
            if (value instanceof String) {
                String s = (String) value;
                List<Option> opts = runtimeOptions != null ? runtimeOptions : options;
                for (Option o : opts) if (o.value.equals(s)) return o.title(lang);
                return s.isEmpty() ? "—" : s;
            }
            if (value instanceof Number) return String.valueOf(((Number) value).longValue());
            return "—";
        }

        public String valueTitle(Object value, String lang) {
            return valueTitle(value, lang, null);
        }

        /** Whether the list query matches this setting (any word of the query in an id, title, section or synonym). */
        public boolean matches(String query) {
            StringBuilder hay = new StringBuilder();
            hay.append(id).append(' ').append(ru).append(' ').append(en).append(' ').append(section).append(' ')
                    .append(sectionTitle(section, "ru")).append(' ').append(sectionTitle(section, "en"));
            for (String s : synonyms) hay.append(' ').append(s);
            for (Option o : options) hay.append(' ').append(o.ru).append(' ').append(o.en);
            String h = fold(hay.toString());
            List<String> words = words(query);
            if (words.isEmpty()) return true;
            for (String word : words) {
                // A word matches by its stem (a longer word loses its last two letters: «тёмную» finds «тёмная»).
                String stem = word.length() > 5 ? word.substring(0, word.length() - 2) : word;
                if (h.contains(stem)) return true;
            }
            return false;
        }

        /**
         * {@code larger} / {@code smaller} (and the Russian words) for ordered settings: the next option or one step
         * from {@code current}; anything else comes back unchanged.
         */
        public JsonElement relative(JsonElement raw, Object current) {
            if (raw == null || !raw.isJsonPrimitive() || !raw.getAsJsonPrimitive().isString()) return raw;
            String word = raw.getAsString().trim().toLowerCase(Locale.ROOT);
            boolean up = UP_WORDS.contains(word);
            if (!up && !DOWN_WORDS.contains(word)) return raw;
            if (kind == Kind.INT) {
                int now = current instanceof Number ? ((Number) current).intValue() : min != null ? min : 0;
                int next = now + (up ? step : -step);
                if (min != null) next = Math.max(min, next);
                if (max != null) next = Math.min(max, next);
                return new JsonPrimitive(next);
            }
            if (kind == Kind.ENUM) {
                List<String> ordered = new ArrayList<String>();
                for (Option o : options) {
                    if (!o.value.equals("system") && !o.value.equals("off") && !o.value.equals("default")) ordered.add(o.value);
                }
                if (ordered.isEmpty()) return raw;
                int now = current instanceof String ? ordered.indexOf(current) : -1;
                if (now < 0) now = Math.max(0, ordered.indexOf("regular"));
                int next = Math.min(Math.max(now + (up ? 1 : -1), 0), ordered.size() - 1);
                return new JsonPrimitive(ordered.get(next));
            }
            return raw;
        }
    }

    /** A value the agent sent, checked against a setting. */
    public static final class Input {
        public final Kind kind;
        public final Boolean bool;
        public final String text;
        public final Integer number;

        private Input(Kind kind, Boolean bool, String text, Integer number) {
            this.kind = kind;
            this.bool = bool;
            this.text = text;
            this.number = number;
        }

        public static Input bool(boolean b) {
            return new Input(Kind.BOOL, b, null, null);
        }

        public static Input option(String s) {
            return new Input(Kind.ENUM, null, s, null);
        }

        public static Input integer(int i) {
            return new Input(Kind.INT, null, null, i);
        }

        public static Input string(String s) {
            return new Input(Kind.STRING, null, s, null);
        }

        public static Input run() {
            return new Input(Kind.ACTION, null, "run", null);
        }

        /** The input from a value read back (Undo sets the previous value again). Null when it is not one. */
        public static Input from(Object value, Kind kind) {
            if (value instanceof JsonPrimitive) value = unwrap((JsonPrimitive) value);
            if (value instanceof Boolean) return kind == Kind.BOOL ? bool((Boolean) value) : null;
            if (value instanceof Number) return kind == Kind.BOOL ? bool(((Number) value).intValue() != 0) : integer(((Number) value).intValue());
            if (value instanceof String) return kind == Kind.STRING ? string((String) value) : option((String) value);
            return null;
        }

        /** As it goes back in results. */
        public JsonPrimitive json() {
            switch (kind) {
                case BOOL: return new JsonPrimitive(bool);
                case INT: return new JsonPrimitive(number);
                default: return new JsonPrimitive(text);
            }
        }

        /** Boolean, String or Integer. */
        public Object value() {
            switch (kind) {
                case BOOL: return bool;
                case INT: return number;
                default: return text;
            }
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Input)) return false;
            Input i = (Input) o;
            return i.kind == kind && eq(i.bool, bool) && eq(i.text, text) && eq(i.number, number);
        }

        @Override
        public int hashCode() {
            return kind.hashCode();
        }

        @Override
        public String toString() {
            return kind.raw + ":" + value();
        }

        private static boolean eq(Object a, Object b) {
            return a == null ? b == null : a.equals(b);
        }
    }

    /** {@link Setting#coerce}'s answer: an input, or why not. */
    public static final class Coerced {
        public final Input input;
        /** The allowed values ("true or false", "12…30", "a, b, c"), or null. */
        public final String badValue;
        public final boolean notSettable;

        private Coerced(Input input, String badValue, boolean notSettable) {
            this.input = input;
            this.badValue = badValue;
            this.notSettable = notSettable;
        }

        static Coerced of(Input input) {
            return new Coerced(input, null, false);
        }

        static Coerced bad(String allowed) {
            return new Coerced(null, allowed, false);
        }

        static Coerced notSettable() {
            return new Coerced(null, null, true);
        }

        public boolean ok() {
            return input != null;
        }
    }

    static final Set<String> TRUE_WORDS = new HashSet<String>(Arrays.asList("true", "on", "yes", "1", "вкл", "вкл.", "да", "включить", "enable", "enabled"));
    static final Set<String> FALSE_WORDS = new HashSet<String>(Arrays.asList("false", "off", "no", "0", "выкл", "выкл.", "нет", "выключить", "disable", "disabled"));
    static final Set<String> UP_WORDS = new HashSet<String>(Arrays.asList("larger", "больше", "крупнее"));
    static final Set<String> DOWN_WORDS = new HashSet<String>(Arrays.asList("smaller", "меньше", "мельче"));

    static Object unwrap(JsonPrimitive p) {
        if (p.isBoolean()) return p.getAsBoolean();
        if (p.isNumber()) return p.getAsInt();
        return p.getAsString();
    }

    static String numberText(JsonPrimitive p) {
        double d = p.getAsDouble();
        return d == Math.rint(d) && Math.abs(d) < 1e15 ? String.valueOf((long) d) : p.getAsString();
    }

    static String values(List<Option> opts) {
        StringBuilder b = new StringBuilder();
        for (Option o : opts) {
            if (b.length() > 0) b.append(", ");
            b.append(o.value);
        }
        return b.toString();
    }

    /** Lower case, ё as е (the queries and chat titles compare this way). */
    public static String fold(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replace('ё', 'е');
    }

    /** The query's words of two or more letters or digits, folded. */
    public static List<String> words(String query) {
        List<String> out = new ArrayList<String>();
        StringBuilder w = new StringBuilder();
        String f = fold(query);
        for (int i = 0; i < f.length(); ) {
            int cp = f.codePointAt(i);
            if (Character.isLetterOrDigit(cp)) {
                w.appendCodePoint(cp);
            } else if (w.length() > 0) {
                if (w.codePointCount(0, w.length()) >= 2) out.add(w.toString());
                w.setLength(0);
            }
            i += Character.charCount(cp);
        }
        if (w.length() > 0 && w.codePointCount(0, w.length()) >= 2) out.add(w.toString());
        return out;
    }

    // MARK: - The catalog

    static final class Builder {
        final String id;
        final String section;
        final String ru;
        final String en;
        final Kind kind;
        final List<Option> options = new ArrayList<Option>();
        Integer min;
        Integer max;
        int step = 1;
        Scope scope = Scope.DEVICE;
        boolean settable = true;
        boolean destructive;
        boolean perChat;
        String page = "settings";
        String row = "";
        final List<String> synonyms = new ArrayList<String>();

        Builder(String id, String section, String ru, String en, Kind kind) {
            this.id = id;
            this.section = section;
            this.ru = ru;
            this.en = en;
            this.kind = kind;
        }

        Builder o(String value, String ru, String en) {
            options.add(new Option(value, ru, en));
            return this;
        }

        Builder range(int min, int max) {
            this.min = min;
            this.max = max;
            return this;
        }

        Builder scope(Scope s) {
            this.scope = s;
            return this;
        }

        Builder readOnly() {
            this.settable = false;
            return this;
        }

        Builder destructive() {
            this.destructive = true;
            return this;
        }

        Builder perChat() {
            this.perChat = true;
            return this;
        }

        Builder page(String page, String row) {
            this.page = page;
            this.row = row;
            return this;
        }

        Builder syn(String... words) {
            synonyms.addAll(Arrays.asList(words));
            return this;
        }

        Setting build() {
            return new Setting(this);
        }
    }

    private static Builder s(String id, String section, String ru, String en, Kind kind) {
        return new Builder(id, section, ru, en, kind);
    }

    public static final String[][] SECTIONS = {
            {"appearance", "Оформление", "Appearance"}, {"notifications", "Уведомления", "Notifications"},
            {"chat", "Чат", "Chat"}, {"data", "Данные и память", "Data and Storage"}, {"power", "Энергосбережение", "Power Saving"},
            {"language", "Язык", "Language"}, {"privacy", "Конфиденциальность", "Privacy and Security"},
            {"account", "Аккаунт", "Account"}, {"relay", "Relay", "Relay"}, {"pages", "Разделы", "Pages"},
    };

    public static String sectionTitle(String id, String lang) {
        for (String[] s : SECTIONS) if (s[0].equals(id)) return "ru".equals(lang) ? s[1] : s[2];
        return id;
    }

    /** Settings Android has and iOS has no row for (the iOS catalog can mark them android-only). */
    public static final List<String> ANDROID_ONLY = Collections.unmodifiableList(Arrays.asList(
            "appearance.send_by_enter", "data.raise_to_speak", "data.autodownload_roaming",
            "notifications.keep_connected", "notifications.bot_banners", "notifications.all_accounts"));

    /** Settings whose type differs from iOS's (the list reports each one's own). */
    public static final List<String> ANDROID_TYPE_DIFFERS = Collections.unmodifiableList(Collections.singletonList(
            "appearance.text_size"));

    public static final List<Setting> ALL = Collections.unmodifiableList(Arrays.asList(
            // Appearance (Settings › Chat Settings on Android)
            s("appearance.theme", "appearance", "Цветовая тема", "Color Theme", Kind.ENUM)
                    .o("day_classic", "Классическая", "Classic").o("day", "Дневная", "Day").o("night", "Ночная", "Night")
                    .o("night_tinted", "Тёмно-синяя", "Tinted").o("arctic", "Холодная", "Arctic")
                    .page("appearance", "themeListRow").syn("тема", "theme", "цвет", "color").build(),
            s("appearance.night_mode", "appearance", "Ночной режим", "Night Mode", Kind.BOOL)
                    .page("appearance", "nightThemeRow")
                    .syn("темная тема", "тёмная тема", "dark mode", "dark theme", "темный режим", "ночная").build(),
            s("appearance.auto_night", "appearance", "Автоматическая ночная тема", "Auto-Night Mode", Kind.ENUM)
                    .o("system", "Как в системе", "System").o("off", "Выкл", "Disabled")
                    .o("scheduled", "По расписанию", "Scheduled").o("brightness", "По яркости", "Brightness")
                    .page("auto_night", "nightTypeInfoRow").syn("автоночь", "auto night", "расписание").build(),
            s("appearance.text_size", "appearance", "Размер текста", "Text Size", Kind.INT).range(12, 30)
                    .page("text_size", "textSizeRow").syn("шрифт", "font", "крупнее", "мельче", "bigger").build(),
            s("appearance.message_corners", "appearance", "Углы блоков с сообщениями", "Message Corners", Kind.INT).range(0, 17)
                    .page("appearance", "bubbleRadiusRow").syn("скругление", "radius", "bubble").build(),
            s("appearance.next_media_on_tap", "appearance", "Листать медиа по нажатию", "Show Next Media on Tap", Kind.BOOL)
                    .page("appearance", "nextMediaTapRow").build(),
            s("appearance.send_by_enter", "appearance", "Отправка по Enter", "Send by Enter", Kind.BOOL)
                    .page("appearance", "sendByEnterRow").syn("enter", "клавиатура", "keyboard").build(),
            // Notifications (Mattermost, server)
            s("notifications.push", "notifications", "Push-уведомления", "Push Notifications", Kind.ENUM)
                    .o("all", "Обо всём", "All Activity").o("mention", "Упоминания и личные", "Mentions, Direct and Group Messages")
                    .o("none", "Ничего", "Nothing")
                    .scope(Scope.SERVER).page("notifications", "privateRow").syn("уведомления", "notifications", "пуши", "push").build(),
            s("notifications.push_when", "notifications", "Отправлять, когда я", "Send When I Am", Kind.ENUM)
                    .o("online", "В сети, отошёл или не в сети", "Online, Away or Offline")
                    .o("away", "Отошёл или не в сети", "Away or Offline").o("offline", "Не в сети", "Offline")
                    .scope(Scope.SERVER).page("notifications", "").build(),
            s("notifications.thread_replies", "notifications", "Ответы в тредах, на которые я подписан", "Replies to Threads I Follow", Kind.BOOL)
                    .scope(Scope.SERVER).page("notifications", "").syn("треды", "threads").build(),
            s("notifications.mention_first_name", "notifications", "Упоминание моего имени", "My First Name", Kind.BOOL)
                    .scope(Scope.SERVER).page("notifications", "").build(),
            s("notifications.mention_channel", "notifications", "@channel, @all и @here", "@channel, @all and @here", Kind.BOOL)
                    .scope(Scope.SERVER).page("notifications", "").build(),
            s("notifications.keywords", "notifications", "Ключевые слова", "Keywords", Kind.STRING)
                    .scope(Scope.SERVER).page("notifications", "").syn("keywords", "слова").build(),
            s("notifications.in_app_sounds", "notifications", "Звук в приложении", "In-App Sounds", Kind.BOOL)
                    .page("notifications", "inappSoundRow").syn("звук", "sound").build(),
            s("notifications.in_app_vibrate", "notifications", "Вибрация в приложении", "In-App Vibrate", Kind.BOOL)
                    .page("notifications", "inappVibrateRow").syn("вибрация", "vibrate").build(),
            s("notifications.in_app_preview", "notifications", "Показывать текст", "In-App Preview", Kind.BOOL)
                    .page("notifications", "inappPreviewRow").build(),
            s("notifications.all_accounts", "notifications", "Всех аккаунтов", "All Accounts", Kind.BOOL)
                    .page("notifications", "accountsAllRow").build(),
            s("notifications.badge_messages", "notifications", "Число сообщений на значке", "Count Unread Messages", Kind.BOOL)
                    .page("notifications", "badgeNumberMessagesRow").syn("значок", "badge").build(),
            s("notifications.keep_connected", "notifications", "Оставаться на связи в фоне", "Keep Connected in Background", Kind.BOOL)
                    .page("notifications", "notificationsServiceRow").syn("фон", "background", "соединение", "connection").build(),
            s("notifications.bot_banners", "notifications", "Баннеры ботов во время просмотра", "Bot Banners While Browsing", Kind.BOOL)
                    .page("notifications", "relayBotBannersRow").syn("баннеры", "banners", "браузер", "browser").build(),
            s("notifications.reset", "notifications", "Сбросить настройки уведомлений", "Reset All Notifications", Kind.ACTION)
                    .destructive().page("notifications", "resetNotificationsRow").build(),
            // Per chat
            s("chat.mute", "chat", "Уведомления чата", "Mute", Kind.ENUM)
                    .o("1h", "Без звука на 1 час", "Muted for 1 hour").o("8h", "Без звука на 8 часов", "Muted for 8 hours")
                    .o("1d", "Без звука на 1 день", "Muted for 1 day").o("7d", "Без звука на 7 дней", "Muted for 7 days")
                    .o("forever", "Без звука", "Muted").o("off", "Со звуком", "Unmuted")
                    .scope(Scope.SERVER).perChat().page("chats", "").syn("выключи уведомления", "заглушить", "mute", "без звука").build(),
            s("chat.notifications", "chat", "Push-уведомления чата", "Chat Push Notifications", Kind.ENUM)
                    .o("default", "По умолчанию", "Default").o("all", "Обо всём", "All")
                    .o("mention", "Только упоминания", "Mentions").o("none", "Ничего", "Nothing")
                    .scope(Scope.SERVER).perChat().page("chats", "").build(),
            s("chat.pin", "chat", "Закрепить чат", "Pin Chat", Kind.BOOL).scope(Scope.SERVER).perChat()
                    .page("chats", "").syn("закрепить", "pin", "избранное").build(),
            // Data and storage
            s("data.autodownload_cellular", "data", "Автозагрузка через мобильную сеть", "Auto-Download Using Cellular", Kind.BOOL)
                    .page("data", "mobileRow").syn("автозагрузка", "auto-download").build(),
            s("data.autodownload_wifi", "data", "Автозагрузка через Wi-Fi", "Auto-Download Using Wi-Fi", Kind.BOOL)
                    .page("data", "wifiRow").syn("автозагрузка", "auto-download").build(),
            s("data.autodownload_roaming", "data", "Автозагрузка в роуминге", "Auto-Download When Roaming", Kind.BOOL)
                    .page("data", "roamingRow").syn("автозагрузка", "auto-download", "роуминг", "roaming").build(),
            s("data.autodownload_reset", "data", "Сбросить настройки автозагрузки", "Reset Auto-Download Settings", Kind.ACTION)
                    .destructive().page("data", "resetDownloadRow").build(),
            s("data.pause_music_on_recording", "data", "Пауза музыки при записи", "Pause Music While Recording", Kind.BOOL)
                    .page("appearance", "pauseOnRecordRow").build(),
            s("data.raise_to_listen", "data", "Поднести к уху, чтобы слушать", "Raise to Listen", Kind.BOOL)
                    .page("appearance", "raiseToListenRow").build(),
            s("data.raise_to_speak", "data", "Поднести к уху, чтобы говорить", "Raise to Speak", Kind.BOOL)
                    .page("appearance", "raiseToSpeakRow").build(),
            s("storage.clear_cache", "data", "Очистить кэш", "Clear Cache", Kind.ACTION)
                    .destructive().page("storage", "").syn("кэш", "cache", "очистить").build(),
            // Power saving
            s("power.mode", "power", "Энергосбережение", "Power Saving", Kind.ENUM)
                    .o("off", "Выкл", "Off").o("auto", "При низком заряде", "When Low").o("always", "Всегда", "Always")
                    .page("power", "").syn("батарея", "battery", "энергия").build(),
            s("power.autoplay_video", "power", "Автовоспроизведение видео", "Autoplay Videos", Kind.BOOL).page("power", "").build(),
            s("power.autoplay_gif", "power", "Автовоспроизведение GIF", "Autoplay GIFs", Kind.BOOL).page("power", "").build(),
            s("power.animated_stickers", "power", "Анимация стикеров", "Sticker Animations", Kind.BOOL).page("power", "").build(),
            s("power.animated_emoji", "power", "Анимация эмодзи", "Emoji Animations", Kind.BOOL).page("power", "").build(),
            s("power.interface_effects", "power", "Эффекты интерфейса", "Interface Effects", Kind.BOOL)
                    .page("power", "").syn("прозрачность", "translucency", "blur").build(),
            // Language
            s("language.app", "language", "Язык", "Language", Kind.ENUM).o("en", "English", "English").o("ru", "Русский", "Russian")
                    .page("language", "").syn("язык", "language", "русский", "english", "английский").build(),
            // Privacy and security
            s("privacy.passcode", "privacy", "Код-пароль", "Passcode Lock", Kind.PAGE).readOnly()
                    .page("passcode", "").syn("пароль", "passcode", "отпечаток", "fingerprint", "блокировка").build(),
            // Account
            s("account.status", "account", "Статус", "Status", Kind.ENUM)
                    .o("online", "В сети", "Online").o("away", "Отошёл", "Away").o("dnd", "Не беспокоить", "Do Not Disturb")
                    .scope(Scope.SERVER).page("status", "").syn("статус", "status", "онлайн").build(),
            s("account.dnd", "account", "Не беспокоить", "Do Not Disturb", Kind.ENUM)
                    .o("off", "Выкл", "Off").o("30m", "30 минут", "30 minutes").o("1h", "1 час", "1 hour")
                    .o("2h", "2 часа", "2 hours").o("tomorrow", "До завтра", "Until tomorrow")
                    .scope(Scope.SERVER).page("status", "").syn("dnd", "не беспокоить").build(),
            s("account.custom_status", "account", "Свой статус", "Custom Status", Kind.STRING)
                    .scope(Scope.SERVER).page("custom_status", "").syn("статус", "status").build(),
            s("account.logout", "account", "Выйти", "Log Out", Kind.ACTION).scope(Scope.SERVER).destructive()
                    .page("settings", "").syn("выход", "logout", "sign out").build(),
            s("devices.terminate_others", "account", "Завершить другие сеансы", "Terminate All Other Sessions", Kind.ACTION)
                    .scope(Scope.SERVER).destructive().page("devices", "").syn("сеансы", "sessions", "устройства").build(),
            // Relay
            s("relay.cloud_browser", "relay", "Облачный браузер", "Cloud Browser", Kind.BOOL).scope(Scope.SERVER)
                    .page("cloud_browser", "").build(),
            s("relay.cloud_browser.engine", "relay", "Движок облачного браузера", "Cloud Browser Engine", Kind.ENUM)
                    .o("auto", "Автоматически", "Automatic").o("standard", "Стандартный", "Standard").o("reliable", "Надёжный", "Reliable")
                    .scope(Scope.SERVER).page("cloud_browser", "").build(),
            s("relay.agent_progress.summary", "relay", "Сводка хода работы", "Live Summary", Kind.ENUM)
                    .o("off", "Выкл", "Off").o("rules", "По правилам", "Rules").o("llm", "Нейросетью", "Model")
                    .scope(Scope.ACCOUNT).page("agent_progress", "").build(),
            s("relay.agent_progress.cadence", "relay", "Частота сводки", "Summary Cadence", Kind.ENUM)
                    .o("5", "5 с", "5 s").o("10", "10 с", "10 s").scope(Scope.ACCOUNT).page("agent_progress", "").build(),
            s("relay.agent_progress.reasoning", "relay", "Ход рассуждений", "Reasoning", Kind.ENUM)
                    .o("hidden", "Скрыт", "Hidden").o("short", "Кратко", "Short").o("full", "Полностью", "Full")
                    .scope(Scope.ACCOUNT).page("agent_progress", "").build(),
            s("relay.agent_progress.after_answer", "relay", "После ответа", "After the Answer", Kind.ENUM)
                    .o("collapse", "Свернуть", "Collapse").o("remove", "Убрать", "Remove")
                    .scope(Scope.ACCOUNT).page("agent_progress", "").build(),
            s("relay.agent_progress.details", "relay", "Технические подробности", "Technical Details", Kind.BOOL)
                    .scope(Scope.ACCOUNT).page("agent_progress", "").build(),
            // The floating otter (docs/relay-otter.md, decision 10): the agent's face in a PiP-style window on every screen.
            s("relay.otter", "relay", "Плавающая выдра", "Floating Otter", Kind.BOOL)
                    .page("agent", "relay/agent/otter").syn("выдра", "выдру", "otter", "маскот", "mascot", "виталик в окне", "плавающ").build(),
            s("relay.agent.bot", "relay", "Агент", "Agent", Kind.ENUM)
                    .page("agent", "").syn("виталик", "бот", "bot", "агент").build(),
            // The agent's own model and provider (docs/relay-agent-models.md): picked on its page.
            s("relay.agent.model", "relay", "Модель агента", "Agent Model", Kind.PAGE).scope(Scope.SERVER).readOnly()
                    .page("agent_model", "").syn("модель", "model", "провайдер", "provider", "gigachat", "cloud.ru", "llm").build(),
            s("account.server", "account", "Сервер", "Server", Kind.STRING).scope(Scope.SERVER).readOnly()
                    .page("settings", "").build()
    ));

    /** A page a route can open: id, Russian and English titles. */
    public static final class Page {
        public final String id;
        public final String ru;
        public final String en;

        Page(String id, String ru, String en) {
            this.id = id;
            this.ru = ru;
            this.en = en;
        }

        public String title(String lang) {
            return "ru".equals(lang) ? ru : en;
        }
    }

    public static final List<Page> PAGES = Collections.unmodifiableList(Arrays.asList(
            new Page("settings", "Настройки", "Settings"), new Page("notifications", "Уведомления и звуки", "Notifications and Sounds"),
            new Page("appearance", "Настройки чатов", "Chat Settings"), new Page("text_size", "Размер текста", "Text Size"),
            new Page("auto_night", "Ночная тема", "Auto-Night Theme"),
            new Page("data", "Данные и память", "Data and Storage"), new Page("storage", "Память", "Storage Usage"),
            new Page("power", "Энергосбережение", "Power Saving"), new Page("language", "Язык", "Language"),
            new Page("passcode", "Код-пароль", "Passcode"), new Page("folders", "Папки с чатами", "Chat Folders"),
            new Page("edit_profile", "Изменить профиль", "Edit Profile"), new Page("devices", "Устройства", "Devices"),
            new Page("cloud_browser", "Облачный браузер", "Cloud Browser"),
            new Page("agent_progress", "Ход работы агентов", "Agent Progress"), new Page("agent", "Агент", "Agent"),
            new Page("agent_model", "Модель агента", "Agent Model"),
            new Page("status", "Статус", "Status"), new Page("custom_status", "Свой статус", "Custom Status"),
            new Page("saved_posts", "Сохранённые", "Saved Posts"), new Page("about", "О Relay", "About Relay")
    ));

    public static Setting setting(String id) {
        for (Setting s : ALL) if (s.id.equals(id)) return s;
        return null;
    }

    public static Page page(String id) {
        for (Page p : PAGES) if (p.id.equals(id)) return p;
        return null;
    }

    /** «Настройки › Оформление › Ночной режим»; a per-chat setting is its title. */
    public static String path(Setting s, String lang) {
        if (s.perChat) return s.title(lang);
        String root = "ru".equals(lang) ? "Настройки" : "Settings";
        Page p = page(s.page);
        String page = p != null ? p.title(lang) : sectionTitle(s.section, lang);
        if ("settings".equals(s.page)) return root + " › " + s.title(lang);
        // Its model's page is a setting of its own, named once.
        if ("agent_model".equals(s.page)) {
            return root + " › " + page("agent_progress").title(lang) + " › " + page("agent").title(lang) + " › " + page;
        }
        // Relay's Agent page lives under «Ход работы агентов» (iOS RelaySettingsCatalog.parentPage; rc-3: the toasts
        // named «Настройки › Агент», a path that does not exist).
        if ("agent".equals(s.page)) {
            Page parent = page("agent_progress");
            if (parent != null) return root + " › " + parent.title(lang) + " › " + page + " › " + s.title(lang);
        }
        return root + " › " + page + " › " + s.title(lang);
    }

    /** The catalog in the shared vectors' shape (iOS {@code RelaySettingsCatalog.json()}). */
    public static JsonArray json() {
        JsonArray out = new JsonArray();
        for (Setting s : ALL) {
            JsonObject o = new JsonObject();
            o.addProperty("id", s.id);
            o.addProperty("section", s.section);
            o.addProperty("ru", s.ru);
            o.addProperty("en", s.en);
            o.addProperty("type", s.kind.raw);
            o.addProperty("scope", s.scope.raw());
            o.addProperty("settable", s.settable);
            o.addProperty("destructive", s.destructive);
            o.addProperty("per_chat", s.perChat);
            o.addProperty("page", s.page);
            if (!s.options.isEmpty()) {
                JsonArray values = new JsonArray();
                for (Option opt : s.options) {
                    JsonObject v = new JsonObject();
                    v.addProperty("value", opt.value);
                    v.addProperty("ru", opt.ru);
                    v.addProperty("en", opt.en);
                    values.add(v);
                }
                o.add("values", values);
            }
            if (s.min != null && s.max != null) {
                JsonObject r = new JsonObject();
                r.addProperty("min", s.min);
                r.addProperty("max", s.max);
                o.add("range", r);
            }
            out.add(o);
        }
        return out;
    }
}
