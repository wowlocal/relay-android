# Android: стартовая страница браузера как на iOS

Статус: отложено (27.12.2026), доработка через Codex. Не регрессия: на Android осталась первая версия от 12.12 (8ab685c97).

## Чего не хватает
1. «Из ваших чатов»: ссылки, которые присылали люди, список «Все», долгое нажатие открывает меню.
2. «Попросить агента»: готовые просьбы для сайтов человека, вводятся в чат бота.
3. «Приложения».
4. «Сейчас идёт»: ещё и фоновые вкладки, «Все · N».
5. «Избранное»: «Изменить», перестановка и удаление (сейчас только удаление).

## Где смотреть
iOS (репозиторий mattermost-tg-client, ветка main):
- submodules/RelayAgentSession/Sources/RelayAgentSession/RelayStartPageView.swift: вид
- submodules/RelayBrowserKit/Sources/RelayBrowserKit/StartPageModel.swift: разделы и их порядок, тесты в StartPageModelTests.swift
- submodules/RelayAgentSession/Sources/RelayAgentSessionRelay/RelayBrowserV2.swift: откуда берутся данные
- submodules/RelayAgentSession/Sources/RelayAgentSessionRelay/RelayChatLinksList.swift: список «Все»
- docs/relay-browser-v2.md, разделы 1.7 и 3.3

Android (репозиторий relay-android, ветка relay):
- relay-agent-android/src/main/java/org/relaychat/agent/android/ui/StartPageView.java: вид
- relay-agent/src/main/java/org/relaychat/agent/browserkit/StartPageModel.java: модель
- TMessagesProj/src/main/java/org/telegram/relay/agent/RelayBrowserV2.java: данные, model() около строки 275

## Условия
- Ветку начинать от origin/relay.
- Сборки и эмуляторы не запускать на Mac mini, только на рабочих машинах.
- Проверить тёмную тему, русский и английский, пустую страницу и страницу с данными.
