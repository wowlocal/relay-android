package org.relaychat.agent.browserkit;

import java.util.List;

/**
 * Relay's own words around the agent (docs/relay-browser-v2.md, D1; iOS {@code RelayBrowserKit.AgentStrings}), in the
 * conversation's language: the dock, the cover, the chip and the task list, the sheets, the start page, the close
 * question. The bot's own texts (its hand-over message, its task title) are shown as written. The same table as iOS.
 */
public final class AgentStrings {
    public final AgentLanguage language;

    public AgentStrings(AgentLanguage language) {
        this.language = language != null ? language : AgentLanguage.EN;
    }

    public static AgentStrings of(AgentLanguage language) {
        return new AgentStrings(language);
    }

    private String t(String ru, String en) {
        return language == AgentLanguage.RU ? ru : en;
    }

    // Where the page runs

    public String onPhone() { return t("на телефоне", "on your phone"); }
    public String inCloud() { return t("в облаке", "in the cloud"); }

    // Cloud-first (docs/relay-cloud-first.md in the iOS repo; iOS AgentStrings, the same words)

    /** The toast when a page goes back to the cloud after the person's part: «Виталик продолжает в облаке». */
    public String continuesInCloud(String bot) { return t(bot + " продолжает в облаке", bot + " continues in the cloud"); }
    /** The toast when the agent took the page back (take_back). */
    public String takenToCloud(String bot) { return t(bot + " забрал страницу в облако", bot + " took the page back to the cloud"); }
    /** The cloud task's menu: the page comes here in Take over. */
    public String cloudTakeOver() { return t("Взять управление", "Take Over"); }
    /** The cloud task's menu: keep this site's agent pages on the phone from now on. */
    public String keepOnPhone(String site) {
        return site == null || site.isEmpty() ? t("Оставлять на телефоне", "Keep on Phone") : t("Оставлять " + site + " на телефоне", "Keep " + site + " on Phone");
    }
    /** A task row's second line when its page runs on the phone although the cloud browser is on. */
    public String cloudFallback(String code) {
        if ("login_required".equals(code)) return t("в облаке нужен вход · на телефоне", "sign-in needed in the cloud · on your phone");
        if ("snapshot_size".equals(code)) return t("слишком много данных · на телефоне", "page too large · on your phone");
        if ("snapshot_rate".equals(code)) return t("пауза синхронизации · на телефоне", "sync paused · on your phone");
        if ("refused".equals(code)) return t("сайт не работает в облаке · на телефоне", "the site won't run in the cloud · on your phone");
        if ("kept_on_phone".equals(code)) return t("оставлено на телефоне", "kept on your phone");
        if ("site_on_phone".equals(code)) return t("сайт открыт на телефоне", "the site is open on your phone");
        if ("cloud_full".equals(code)) return t("облако занято · на телефоне", "the cloud is full · on your phone");
        return t("облако недоступно · на телефоне", "the cloud is unreachable · on your phone");
    }

    // The dock (Phase 1: the bar and the request card, docked under the page)

    /** The headline while a command runs and no step is known yet. */
    public String working() { return t("Работаю на странице", "Working on the page"); }
    /** Between commands. */
    public String thinking() { return t("Думаю над следующим шагом", "Thinking about the next step"); }
    public String takeOver() { return t("Взять управление", "Take over"); }
    public String stop() { return t("Стоп", "Stop"); }
    public String stopAndForget() { return t("Остановить и забыть разрешение", "Stop and Forget Permission"); }
    public String hidePage() { return t("Скрыть страницу; агент продолжит", "Hide the page; the agent goes on"); }
    public String yourTurn() { return t("Ваш ход", "Your turn"); }
    public String done() { return t("Готово", "Done"); }
    public String continueCloud() { return t("Продолжить в облаке", "Continue in cloud"); }
    public String preparingCloud() { return t("Подготовка вкладки…", "Preparing tab…"); }
    public String verifyingCloud() { return t("Проверка сессии…", "Verifying session…"); }
    public String uploadingCloud(int percent) { return t("Выгрузка · " + percent + "%", "Uploading · " + percent + "%"); }
    public String returnCloudPending() { return t("Передаём управление…", "Transferring control…"); }
    public String returnCloudFailed() { return t("Агент ждёт", "Agent paused"); }
    public String localUnconfirmed() {
        return t("Не удалось подтвердить это устройство. Вкладка у вас. Ещё раз нажмите «Разрешить здесь».",
                "Couldn’t confirm this device. You still have the tab. Tap Allow here again.");
    }
    public String returnCloudSize() {
        return t("Не удалось передать все данные сайта. Вкладка осталась здесь. Агент ждёт вашего разрешения.",
                "Couldn’t transfer all site data. You still have the tab. The agent is waiting for your permission.");
    }
    public String returnCloudRate() {
        return t("Превышен лимит передачи. Вкладка осталась здесь. Повторите через минуту.",
                "Transfer limit reached. The tab stayed here. Retry in a minute.");
    }
    public String returnCloudWhy(boolean auth) {
        return auth
                ? t("Не удалось подтвердить вход в облаке. Повторите перенос или разрешите агенту работать на этом устройстве.",
                    "Couldn’t verify sign-in in the cloud. Retry or allow the agent to use this device.")
                : t("Не удалось вернуть вкладку в облако. Повторите перенос или разрешите агенту работать на этом устройстве.",
                    "Couldn’t return the tab to the cloud. Retry or allow the agent to use this device.");
    }
    public String retryCloud() { return t("Повторить", "Retry"); }
    public String allowHere() { return t("Разрешить здесь", "Allow here"); }
    public String cant() { return t("Не могу", "I can't"); }
    public String youHaveThePage() { return t("Страница у вас", "You have the page"); }
    public String resume() { return t("Продолжить", "Resume"); }
    public String giveBack() { return t("Вернуть", "Give back"); }
    public String collapse() { return t("Свернуть", "Collapse"); }
    public String expand() { return t("Развернуть", "Expand"); }

    /** «Виталик ждёт, пока вы не продолжите · спрашивал 2 раза». */
    public String botWaits(String bot, int asked) {
        String base = t(bot + " ждёт, пока вы не продолжите", bot + " waits until you resume");
        if (asked <= 0) return base;
        return base + " · " + t("спрашивал " + asked + " " + ruTimes(asked), "asked " + asked + " time" + (asked == 1 ? "" : "s"));
    }

    /** «на dns-shop.ru» beside the bot's name. */
    public String onSite(String site) { return t("на " + site, "on " + site); }

    /** The long-press line: the bot may run its own code here without asking (a permission, not a status). */
    public String codeGrant(String site) { return t("Может выполнять свой код на " + site + " без вопросов", "Always allowed to run code on " + site); }

    /** The cover's spoken label and hint (TalkBack). */
    public String coverLabel(String bot) { return t(bot + " работает на этой странице", bot + " is working on this page"); }
    public String coverHint() { return t("Коснитесь страницы, чтобы взять управление.", "Touch the page to take over."); }

    // The chip and the task list

    public String needsYou() { return t("Нужны вы", "Needs you"); }
    public String needsYou(String what) { return t("Нужны вы: " + what, "Needs you: " + what); }
    public String stateWorking() { return t("работает", "working"); }
    public String stateWaiting() { return t("ждёт", "waiting"); }
    public String stateIdle() { return t("ждёт", "idle"); }
    public String stateNeedsYou() { return t("нужны вы", "needs you"); }
    public String stateYouHavePage() { return t("страница у вас", "you have the page"); }
    public String stateInCloud() { return t("в облаке", "in the cloud"); }
    public String workingEllipsis() { return t("Работаю…", "Working…"); }
    public String idle() { return t("Ждёт", "Idle"); }
    public String watch() { return t("Смотреть", "Watch"); }
    public String bringBack() { return t("На телефон", "Bring back to phone"); }
    public String stopAll() { return t("Остановить все", "Stop all"); }
    public String more() { return t("Ещё", "More"); }
    public String moreTasks(int count) { return t("ещё " + count, count + " more"); }
    public String doubleTapToWatch() { return t("Дважды коснитесь, чтобы смотреть.", "Double-tap to watch."); }
    public String stopAllOf(String bot) { return t("Остановить все задачи " + bot + " и забыть", "Stop all of " + bot + "'s tasks and forget"); }

    // Permission and code questions

    /**
     * The permission question is Telegram's alert (docs/relay-consent-alert.md, BROW-050; iOS {@code consentAlertTitle}):
     * Telegram's title form («Разрешить отправку сообщений?»).
     */
    public String consentAlertTitle() { return t("Разрешить доступ к\u00A0браузеру?", "Allow Browser Access?"); }

    /**
     * The alert's text with the bot's name in Telegram's bold markers ({@code **bot**}; the host turns them into bold with
     * {@code AndroidUtilities.replaceTags}): who asks, the sites its waiting commands open (none: what it does), where
     * ({@code tablet}: this tablet, else this phone), the password promise, the strip, and {@code cloud}: the cloud
     * browser may continue the task. The same words as iOS (its device word aside).
     */
    public String consentAlertText(String bot, List<String> sites, boolean tablet, boolean cloud) {
        String name = "**" + markdownSafe(bot) + "**";
        String where = tablet ? t("на этом планшете", "on this tablet") : t("на этом телефоне", "on this phone");
        String text;
        if (sites == null || sites.isEmpty()) {
            text = t(name + " хочет пользоваться браузером Relay " + where + ": открывать и читать страницы, нажимать и вводить текст.",
                    name + " wants to use Relay's browser " + where + ": open and read pages, tap and type.");
        } else {
            java.util.ArrayList<String> safe = new java.util.ArrayList<String>();
            for (String site : sites) safe.add(markdownSafe(site));
            String list = list(safe);
            text = t(name + " хочет открыть " + list + " в браузере Relay " + where + ": читать страницы, нажимать и вводить текст.",
                    name + " wants to open " + list + " in Relay's browser " + where + ": read pages, tap and type.");
        }
        // The agent's state is the strip at the top (BROW-060: the bar, not the island).
        text += " " + t("То, что вы вводите в поля паролей, он не видит. Коснитесь полоски вверху экрана, чтобы смотреть или взять управление.",
                "It doesn't see what you type in password fields. Tap the bar at the top of the screen to watch or take over.");
        if (cloud) {
            text += " " + t("Если вы выйдете из Relay, он сможет продолжить в облачном браузере.", "If you leave Relay, it can go on in the cloud browser.");
        }
        return text;
    }

    /** The permission question for the phone's other apps (docs/relay/AGENT-PHONE.md): the same alert form. */
    public String phoneConsentTitle() { return t("Разрешить доступ к\u00A0приложениям?", "Allow Access to Phone Apps?"); }

    /**
     * The phone alert's text with the bot in bold markers: who asks, what it may do with other apps, where (this
     * tablet / this phone), and the password promise.
     */
    public String phoneConsentText(String bot, boolean tablet) {
        String name = "**" + markdownSafe(bot) + "**";
        String where = tablet ? t("на этом планшете", "on this tablet") : t("на этом телефоне", "on this phone");
        return t(name + " хочет открывать другие приложения " + where + " и действовать в них: смотреть экран, нажимать, листать и вводить текст.",
                name + " wants to open other apps " + where + " and act in them: see the screen, tap, scroll and type.")
                + " " + t("То, что вы вводите в поля паролей, он не видит.", "It doesn't see what you type in password fields.");
    }

    /** The alert when the accessibility service is off: what to turn on and where. */
    public String phoneAccessibilityText(String bot) {
        return t("Чтобы " + markdownSafe(bot) + " мог открывать приложения на этом телефоне и действовать в них, включите Relay в настройках: Специальные возможности \u2192 Relay.",
                "To let " + markdownSafe(bot) + " open apps on this phone and act in them, turn Relay on in Settings \u2192 Accessibility.");
    }

    /** A name or site inside the alert's text: Telegram's markers ({@code **} bold, {@code [} a link) are dropped. */
    static String markdownSafe(String text) {
        if (text == null) return "";
        StringBuilder b = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c != '*' && c != '[' && c != ']') b.append(c);
        }
        return b.toString();
    }

    /** The alert's text as the person reads it (the bold markers gone): debug state and tests. */
    public static String plain(String markedText) {
        return markedText == null ? "" : markedText.replace("**", "");
    }

    /** «a, b и c» / "a, b and c". */
    public String list(List<String> items) {
        if (items == null || items.isEmpty()) return "";
        if (items.size() == 1) return items.get(0);
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < items.size() - 1; i++) {
            if (i > 0) b.append(", ");
            b.append(items.get(i));
        }
        return b + t(" и ", " and ") + items.get(items.size() - 1);
    }

    /** The alert's buttons: Allow (the default), Always Allow, Cancel (deny; as a tap outside or Back). */
    public String allow() { return t("Разрешить", "Allow"); }
    public String alwaysAllow() { return t("Разрешить всегда", "Always Allow"); }
    /** The code card's no. */
    public String dontAllow() { return t("Не разрешать", "Don't Allow"); }
    public String evalTitle(String bot) { return t("Разрешить " + bot + " выполнить код на этой странице?", "Let " + bot + " run code on this page?"); }
    public String withSiteScripts() { return t(" · с доступом к скриптам сайта", " · with access to the site's own scripts"); }
    public String botSays() { return t("Бот говорит: ", "The bot says: "); }
    public String codeLines(int n) {
        if (language == AgentLanguage.RU) {
            int mod10 = n % 10, mod100 = n % 100;
            String word = mod10 == 1 && mod100 != 11 ? "СТРОКА" : (mod10 >= 2 && mod10 <= 4 && !(mod100 >= 12 && mod100 <= 14) ? "СТРОКИ" : "СТРОК");
            return "JAVASCRIPT · " + n + " " + word;
        }
        return "JAVASCRIPT · " + n + " LINE" + (n == 1 ? "" : "S");
    }
    public String evalWarning() {
        return t("Этот код может прочитать всё на этой странице, включая то, что вы ввели, и действовать от вашего имени на этом сайте.",
                "This code can read everything on this page, including what you typed, and act as you on this site.");
    }
    public String runOnce() { return t("Выполнить один раз", "Run Once"); }
    public String allowOnSite() { return t("Разрешить на этом сайте до закрытия браузера", "Allow on This Site Until I Close the Browser"); }

    // Confirming a consequential step (docs/relay-browser-v2.md, 2.4; iOS 8d460f6aa1)

    /** «Виталик спрашивает · dns-shop.ru». */
    public String asks(String bot, String site) {
        String who = t(bot + " спрашивает", bot + " asks");
        return site == null || site.isEmpty() ? who : who + " · " + site;
    }
    public String whatHappens() { return t("Что произойдёт: ", "What happens: "); }
    public String allowOnce() { return t("Разрешить один раз", "Allow Once"); }
    public String decline() { return t("Отклонить", "Decline"); }

    // The done panel (2.2)

    public String toChat() { return t("В чат", "To Chat"); }
    public String closePage() { return t("Закрыть", "Close"); }

    // Closing an agent's page (docs/relay-browser-v2.md, review 14)

    public String closeAgentPageTitle(String label) { return t(label + " работает на этой странице", label + " is working on this page"); }
    public String closeAgentPageText() { return t("Свернуть страницу — задача продолжится. Остановить — бот прекратит работу.", "Minimize the page and the task goes on, or stop the bot."); }
    public String minimize() { return t("Свернуть", "Minimize"); }
    public String stopTask() { return t("Остановить задачу", "Stop the Task"); }
    public String cancel() { return t("Отмена", "Cancel"); }

    // The bottom bar and its ⋯ menu (Phase 2, 2.1; Telegram's own items keep Telegram's strings)

    public String minimizeToChat() { return t("Свернуть в чат", "Minimize to Chat"); }
    public String tabs() { return t("Вкладки", "Tabs"); }
    public String menu() { return t("Меню", "Menu"); }
    public String addressBar() { return t("Адрес", "Address"); }
    public String showBar() { return t("Показать панель", "Show the toolbar"); }
    public String clearBrowsingHistory() { return t("Очистить историю", "Clear Browsing History"); }
    public String browsingHistoryCleared() { return t("История очищена. Боты больше не видят страницы, которые вы открывали.", "Browsing history cleared. Bots no longer see the pages you visited."); }
    public String noOtherTabs() { return t("Других вкладок пока нет", "No other tabs yet"); }
    public String noOtherTabsText() { return t("Здесь появятся страницы, которые открывают боты.", "Pages that bots open will appear here."); }
    public String ok() { return t("ОК", "OK"); }

    // The start page

    public String happeningNow() { return t("Сейчас идёт", "Happening now"); }
    public String favorites() { return t("Избранное", "Favorites"); }
    public String recent() { return t("Недавние", "Recent"); }
    public String searchOrAddress() { return t("Поиск или адрес", "Search or address"); }
    public String open() { return t("Открыть", "Open"); }
    public String backgroundTab() { return t("Фоновая вкладка", "Background tab"); }
    public String playing() { return t("Играет", "Playing"); }
    public String paused() { return t("На паузе", "Paused"); }
    public String addToFavorites() { return t("В избранное", "Add to Favorites"); }
    public String removeFromFavorites() { return t("Убрать из избранного", "Remove from Favorites"); }
    public String startEmpty() { return t("Откройте сайт или попросите бота в чате что-нибудь сделать в браузере.", "Open a site, or ask a bot in a chat to do something in the browser."); }

    /** «1 раз», «2 раза», «5 раз». */
    static String ruTimes(int n) {
        int mod10 = n % 10;
        int mod100 = n % 100;
        if (mod10 >= 2 && mod10 <= 4 && !(mod100 >= 12 && mod100 <= 14)) return "раза";
        return "раз";
    }
}
