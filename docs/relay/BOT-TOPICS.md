# Bot topics (Android): a bot's DM as Telegram's native bot forum

Port of the shared design (iOS repo `docs/relay-bot-topics.md`, owner's pick "Native bot topics, user-managed, top
tabs"). A DM with a bot that answers in threads is Telegram-Android's bot forum in its user-managed form
(`TLRPC.User.bot_forum_view` + `bot_forum_can_manage_topics`): top tabs (`TopicsTabsView`), "New Chat" first, one tab
per Mattermost thread. The rules, mapping and review decisions are the shared document's; this file says where each
piece lives on Android and where it differs.

## Rules (same as iOS)

- **Which DMs** (`RelayBotTopics.isForum`, pure `BotTopics.decide`): a DM with a Mattermost bot (`is_bot`), collapsed
  reply threads on; the debug override (global, then per bot) wins; else the bot's learned style (thread follow's
  `agent_reply_styles`): thread → forum, flat → not; unknown → the bridge's post cache shows a bot reply in the thread of
  an own post. Sticky (`bot_topics_forums` in the account kv): a forum DM stays one in `auto`; only `off` ends it.
- **Topic roots**: every top-level post of the person (not a slash command), and every top-level post with replies.
  A bot's top-level post without replies stays in "New Chat" only. Topic id = the root's local message id.
- **Titles**: the server plugin's (`GET/PUT /plugins/org.relaychat.browser/v2/topics…`, live
  `custom_org.relaychat.browser_topic_title`), else the first 16 characters of the root's first line, else the first
  file's name, else "New Thread". Loaded when a DM becomes a forum, on first `getForumTopics`, after every (re)connect;
  kept in the account kv (`bot_topics_titles:<channel>`) for offline starts.
- **Unread**: a topic's count is the followed thread's `unread_replies`; the chat list badge is unread root posts +
  Σ topic unread, so flat bot posts still badge. Reading "New Chat" marks the channel viewed only; reading a topic
  marks its thread read (`readDiscussion`).
- **Thread follow**: in a forum DM nothing auto-opens and no footer is drawn; the bot's typing is mirrored into the topic
  of its newest turn (`updateUserTyping.top_msg_id`): "<bot> is working" in the topic header and typing dots on its tab.
- **Menu**: rename → plugin `PUT`; delete (own topics) → delete the root post; pin, reorder, mute local; no "close", no
  header "New Topic" (no empty thread in Mattermost).

## Where it lives

| Piece | Android |
|---|---|
| Pure rules (iOS `BotTopics.swift` 1:1 + Android extras) | `relay-mattermost/…/agents/BotTopics.java`, tests `BotTopicsTest.java` (10) |
| Forum set, titles, topic records, forum TL handlers | `relay/bridge/RelayBotTopics.java` |
| Bot user flags | `RelayAccount.tlUser` → `RelayBotTopics.decorate` (`bot_forum_view`, `bot_forum_can_manage_topics`) |
| Topic header on messages | `RelayReadPath.messages` → `topicHeader`: `reply_to {forum_topic, reply_to_top_id}` on roots (own id) and replies (root id); roots lose "N Replies" |
| "New Chat" = the whole DM | `RelayReadPath.getHistory` (`rootsOnly` off), `previewUnit` (newest of any kind), `RelayThreadsHooks.hidesReplies` off |
| Topic history | `RelayThreads.getReplies`: a forum topic includes its root (Telegram adds no starter message to a topic) |
| `getForumTopics` / `getForumTopicsByID` | newest 200 posts + followed threads (`RelayThreads.followedIn`), paged by `BotTopics.page` |
| `editForumTopic` / `deleteTopicHistory` / pin | plugin `PUT` + `updateEditForumTopic` / `DELETE /posts/{root}` / empty answer |
| Create on send | `BotForumHelper.beforeSendingFinalRequest` (Relay branch: no `createForumTopic`), `RelayWrite.sent` → `RelayBotTopics.ownRootSent` (`TopicsController.onTopicCreated` + `botForumTopicDidCreate` with the root's real id) |
| Badge | `MessagesStorage.relayRecomputeBotForumBadge` (Σ topics + unread posts outside topics), after live posts, topic reads, feed reads; `updateTopicsWithReadFromAllInternal` skipped |
| Topic read in a topic view | `ChatActivity` read scan uses the topic's own read mark for a Relay bot forum (it used the DM's) |
| Tabs | `TopicsTabsView`: "New Chat" as text, typing dots (`updateTyping`), Delete for own topics |
| "New Chat" topic headers | `ChatMessageCell` topic separator also for Relay bot forums; tapping one opens the topic |
| Chat list row | `DialogCell`: "<topic title>: <text>" for a bot forum's newest message (`RelayBotTopics.dialogTopicName`) |
| Renumber | `RelayRenumber.apply` → `RelayBotTopics.onRenumbered`: the dialog's topic records are dropped and reloaded |
| Debug override | `DEBUG_AGENT op=bot-topics` (below) |

Upstream files touched (each line marked `Relay bot topics`): `BotForumHelper`, `MessagesStorage`, `ChatActivity`,
`ChatMessageCell`, `DialogCell`, `TopicsTabsView`.

## Differences from iOS (and why)

- **No provisional topic id** (review MUST 1): Telegram-Android creates the topic first and rewrites the send's
  `reply_to`; every bridge lookup is by local id and the allocator cannot reserve one, so the Relay branch skips
  `createForumTopic`: the message goes out top-level, the bridge answers it with its topic header and then completes
  the topic with the root's real id (the open "New Chat" view moves into it, as upstream after creation).
- **Sends while the root is in flight**: a second send from "New Chat" before the bridge confirmed the first root waits
  (`BotForumHelper` keeps it with upstream's pending-topic callbacks) and goes out as a reply in the new topic once
  `ownRootSent` reports the root (`relayRootSent`); unconfirmed after 60 s, the waiting sends go out as they are.
  Slash commands never wait.
- **A failed rename** (plugin `PUT` fails or the server is unreachable) sends the stored title back
  (`updateEditForumTopic`), so the typed title does not stick. Debug: `--es fail-rename 1` on `op=bot-topics`.
- **Roots carry their own topic header** (MUST 2): Android keys topic membership on `reply_to.forum_topic`, so roots
  get `{forum_topic, reply_to_top_id = own id}` (no `reply_to_msg_id`, so no quote is drawn), `getReplies` includes the
  root, and the CRT hooks (`hidesReplies`, `notCountedAsUnread`, `filterMainHistory`, …) are off for bot forums. The
  topic composer shows no "Reply to" panel for its root (`ChatActivity.showFieldPanel`).
- **`bot` stays false** on the TL user: the forum UI keys on the forum flags only, and `bot = true` would bring
  Telegram's bot UI (Start button, bot info row, "bot" status). Human DMs and non-forum bot DMs look as before.
- **"New Chat" has topic headers** (cheap: one condition in `ChatMessageCell`); the review allowed roots-only.
- **Tab label**: upstream 13.2.2 draws the first tab as "All"; Relay shows "New Chat" (iOS's strip).
- **Badge**: Telegram's forum rule (cleared when every topic is read, never lowered by reading one) is replaced by
  Σ topics + unread posts outside topics, counted from the client's topic records.
- **Opening the DM** lands in "New Chat" (Android upstream), with "Continue last thread"; iOS lands in the latest topic.
- **Read anchor**: a topic never viewed reads up to its root (the root counts as read, unread starts after it; never
  ≤ 1), as iOS.

## Debug override (debug builds)

```sh
adb -s emulator-5554 shell am broadcast -a org.relaychat.DEBUG_AGENT -p org.relaychat.android.debug \
  --es op bot-topics --es mode on|off|auto [--es bot <username or user id>] --es rid bt1
adb -s emulator-5554 shell run-as org.relaychat.android.debug cat files/relay-agent-bt1.json   # override, forums, styles
```

Without `mode` it answers the state only. A switch reloads the DM's cached history and topics from the bridge.

## Tests and smoke

- `cd relay-mattermost && ./gradlew test -PskipLive --tests '*BotTopicsTest*'`: which DMs, sticky, roots and thread
  ids, reply header shape, titles/placeholder, icon colour, read state, badge, topic paging, plugin JSON.
- `Tools/relay-bot-topics-smoke.sh --bot-token-file <tgw-smoke token> [--force]`: with the scripted bot's DM open on
  "New Chat", sends one message and checks topic creation, mirrored typing, the live title, the thread answer and the
  stored title (6 checks). The bot is `tools/relay_bot_topics_smoke.py serve` from the iOS tree.

## Device run (2026-12-05, emulator-5554, bob, dev server)

Learned path: `tgw-smoke` was learned "thread" by thread follow, so its DM became a forum at start. New topic from
"New Chat" (placeholder "Plan a trip to R", "Widget Smoke is working" in the header and dots on the tab, answer in the
topic, bot title "Plan a trip to"); a second topic; back to the first and continued (the reply went into the first
thread on the server); per-tab unread while in another topic and from the chat list; chat list row
"<topic>: <text>" with badge Σ topics; old threads seeded with the app stopped show as topics, the flat digest stays in
"New Chat"; rename from the tab menu stored by the plugin; delete of an own topic deletes the root; the override
forces the flat `agent-browser` DM into a forum and back; human DM unchanged; a table, formatting and Approve/Deny
buttons render in a topic; a forced renumber in the forum DM reloads the topics. Screenshots:
`~/relay-builds/bot-topics-shots/android/` (outside the repository).

## Live updates

- A title change (rename here, or the plugin's `topic_title` event) redraws the "New Chat" headers on screen
  (`TopicSeparator.refresh` from `ChatActivity` on `topicsDidLoaded`).
- Mattermost's `thread_updated` / `thread_read_changed` for a followed thread of a forum DM set the topic's read mark and
  unread count (`RelayBotTopics.onThreadState` → `MessagesStorage.updateRepliesMaxReadId`, forward only), so a read on
  another device clears the tab and lowers the chat list badge at once.

## Known gaps

- Typing for a turn is attributed to the newest turn only (as iOS); two topics working at once show one.
