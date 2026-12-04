# Thread follow (Android): going to the bot's thread, and showing that it works

Port of the iOS feature (iOS repo `docs/relay-thread-follow.md`, worktree `relay-calls-integration/ios-threadfollow`).
The behaviour, timings and strings are the same; this file only says where each piece lives on Android and what
differs. Read the iOS document for the why (Hermes on the wire, the Fable review, owner decisions).

## Behaviour (same as iOS)

- Only a DM whose partner is a Mattermost bot (`is_bot`), while collapsed reply threads (CRT) are on. Never people,
  group messages or channels. Plugin posts (`props.from_plugin`), system posts and slash commands (`/…`) are ignored.
- Reply style learned per bot and kept in the account's kv (`agent_reply_styles`, JSON `{bot: "thread"|"flat"}`):
  *thread* when the bot replies under one of the person's recent roots; *flat* when a non-progress bot answer arrives
  top-level within 10 min of the newest root while that root has no thread reply. Unknown at first: the stored DM
  decides (`GET /channels/{dm}/posts?per_page=100`: a bot reply whose root is the person's post → thread), asked
  once per bot per run.
- Opening: a bot known to answer in threads → right after the server confirms the person's text post, when Send →
  confirmation ≤ 1.5 s. Media posts, slow confirmations, unknown style, posts from other devices → on the bot's first
  reply in that thread. Once per root; only when the DM screen is in front, the app is in the foreground, the composer
  is empty, and nothing is being recorded, selected or searched. The keyboard comes back in the thread if it was up.
  Only a send made just now opens after Send: its local message (date tagged by `SendMessagesHelper`) under 5 s
  old, so a send queued offline or resent after a relaunch never does; the confirmation time is measured from the
  write attempt's start. If the `posted` echo comes first, the confirmed send still opens the thread once.
- A slash command ends the current turn; a late echo of an older own post keeps the newer turn; a progress-post edit
  within 3 s after the answer is its last flush, not work.
- Typing: Hermes types in the channel (no `parent_id`) every ~2 s; the bridge mirrors it into the thread of the newest
  turn (not for a bot known flat), ignores ticks within 3 s after an answer, and cancels the mirrored typing when the
  turn ends.
- Phases: waiting (≤ 30 s after send, no sign of the bot), working (typing or progress within 30 s), answered,
  silent, unknown (after a WebSocket drop until fresh evidence). Footer (`AgentTurns.footer`): working → "Vitalik is
  replying…" with a spinner (also at 0 replies); waiting → the same, only for a bot known to answer in threads;
  silent with no thread reply → "No reply yet", only for a thread bot or one that showed a sign of life; nothing for
  flat bots and flat answers, and nothing for a bot of unknown style until it shows a sign of life.
- Titles: a bot's typing reads "working" in its DM (header and chat list) and "Vitalik is working" in a thread.
- Flat answer while the thread is open: "Vitalik replied in the chat" with Show (back to the DM, at the answer).
- TalkBack: "Thread with Vitalik" when the thread opens, "Vitalik replied" when the answer arrives in the open thread.
- All timing uses the device's receive time, never `create_at`.

## Where it lives

| iOS | Android |
|---|---|
| `MattermostSyncCore/Agents/AgentProgressText.swift` | `relay-mattermost/…/agents/AgentProgressText.java` |
| `MattermostSyncCore/Agents/AgentTurns.swift` | `relay-mattermost/…/agents/AgentTurns.java` |
| `AgentTurnsTests.swift` (21 tests) | `relay-mattermost/src/test/…/agents/AgentTurnsTest.java` (18) + `AgentProgressTextTest.java` (3), 1:1 |
| `MattermostSync/Sync/AgentThreadFollow.swift` | `TMessagesProj/…/relay/bridge/RelayAgentTurns.java` (one per account, owned by `RelayLive`, bridge executor) |
| `EventApplier` hooks (posted / edited / deleted / typing) | `RelayLive.onPosted` / `onEdited` / `onDeleted` / `onTyping` → `agents.*` |
| `PostSender` (Send → confirmation) | `RelayWrite.sendMessage` / `sendMedia` / `sendMultiMedia` → `agentSent` (time from the TL request reaching the bridge to `POST /posts` returning) |
| `RelayAgentTurnAttribute` (footer state on the root, per app session) | in-memory map in `relay/ui/RelayThreadFollow.java` (process memory: a killed app shows nothing stale); the bridge re-sends the root as an edit so its cell lays out again |
| `Account.mattermostRemoveRemoteInputActivity` | `updateUserTyping{top_msg_id, sendMessageCancelAction}` from the bridge |
| `TelegramUI/RelayThreadFollow.swift` | `relay/ui/RelayThreadFollow.java` (frontmost check via `LaunchActivity.getLastFragment()`, Bulletin with Show, `makeAccessibilityAnnouncement`) |
| `ChatMessageCommentFooterContentNode`, `hasCommentButton` | `RelayThreadsHooks.showRepliesFooter` (footer at 0 replies) + `ChatMessageCell` (text and spinner, 3 marked lines) |
| `ChatTitleComponent` | `MessagesController.updatePrintingStrings` (1 marked hook → `RelayThreadFollow.typingText`) |
| `Relay.Agent.*` strings | `RelayAgent*` in `values/strings.xml` |

Upstream Telegram files touched (each line marked `Relay thread follow`): `ChatMessageCell.java`,
`MessagesController.java`, `SendMessagesHelper.java`. Everything else is in Relay files.

## Differences from iOS

- The footer state is not a message attribute: Relay's TL bridge has no field for it, so it is a process-memory map
  keyed by (account, dialog, message id), and a state change re-sends the root as `updateEditMessage` (same content).
  Each reconcile compares the state with what the root carries in that map (as iOS compares with the attribute) and
  writes only differences; previous and ended roots are cleared in the same pass.
- No transaction is needed for reconcile and no re-check before the tick loop stops: events, ticks and the ID map
  reads all run on the account's one serial bridge executor. The loop clears its flag on every exit.
- Echo order: Mattermost's `posted` echo of our own send usually reaches the bridge before the write finishes. The
  write marks its post (`RelayAgentTurns.sentHere`) so the echo does not start the turn as "sent elsewhere"; the core
  also lets a confirmed send open after its echo, as on iOS.
- The send time comes from a one-line hook in `SendMessagesHelper.performSendMessageRequest`
  (`RelayHooks.tagSendDate`, the local message's date in seconds); iOS reads the local message's timestamp.
- Style inference reads the DM's newest 100 posts over REST (iOS scans its local store), once per bot per run.
- Telegram users in Relay never carry `bot=true` (Telegram's bot UI stays off), so "is a bot" is the Mattermost
  user's `is_bot` (cached per process in `RelayThreadFollow.isBot`).

## Tests

`cd relay-mattermost && ./gradlew test -PskipLive --tests '*agents*'`: 21 tests (`AgentTurnsTest` 18,
`AgentProgressTextTest` 3), the same as iOS's `AgentTurnsTests.swift`.

## Device check (bob on emulator-5554)

Use a bot that no Hermes worker serves and script it as iOS's `tools/relay_thread_follow_smoke.py` does (typing every
2 s with only `channel_id`, one progress post edited, then the answer; `root_id` = bob's post in thread mode). Cases:
flat, first (thread opens on the first reply), known (opens right after Send; "<bot> is working" in the thread title),
away (back in the DM: "<bot> is replying…" with a spinner, then "N Replies"), flatanswer (thread open, bot answers in
the DM: "<bot> replied in the chat" + Show). Logs: `adb logcat | grep RelayThreadFollow`.

## Owner decisions (2026-12-04)

Same as iOS (`docs/relay-thread-follow.md` in the iOS repo): "working" for every bot's typing; auto-open without a
setting; no Hermes change now; Hermes keeps thread mode; the dev bot stays flat (no profile change, no restart). Open:
progress-post pushes, left as is until the owner decides. Device run: the scripted bot alone is
`tools/relay_thread_follow_smoke.py --serve thread --bot-token-file <tgw-smoke token> --person bob` in the iOS tree.

## Device run (2026-12-04, emulator-5554, bob)

With the scripted `tgw-smoke` bot (`--serve thread|flat`): first contact opens on the bot's first thread reply with
the keyboard kept; a known thread bot opens 3 ms after the send's confirmation; "Widget Smoke is working" in the
thread; back in the DM mid-turn the post reads "Widget Smoke is replying…" with a spinner, then "2 Replies"; a flat
answer with the thread open shows "Widget Smoke replied in the chat" with Show; a flat bot keeps bob in the DM with
"working" in the header and no footer. Fixed during the run: "No replies here yet..." under the post while the bot
works now reads "Widget Smoke is working on a reply…". Screenshots: `~/relay-builds/threadfollow-shots/android`.

