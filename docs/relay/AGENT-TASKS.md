# Relay for Android — Agent Browser parallel tasks (as built)

The design is shared with iOS: `docs/relay-agent-tasks.md` in the iOS repo (worktree `ios-tasks`, branch
`relay/agent-tasks`), cited here as **design §<section>**. This file records what the Android build does, where it
differs, what was measured, and how it was tested. It builds on `AGENT-BROWSER.md` (the session, contract v2) and
`AGENT-OFFSCREEN.md` (the stage, the pill, the cards, keep-awake); both link here.

Branch `relay-agent-tasks` (worktree `relay-android-wt/tasks`), on `relay-agent-browser` at `4455090f1`.

## What the person sees

- One task: the pill as before. Two or more: the pill is a **stack** (the front task's thumbnail and lines, the edges of
  the others, a count; the count turns the accent colour when a task needs the person). The front task is the oldest
  request, else the one working most recently.
- Tapping the stack opens the **task list** (modal: a dim layer catches taps outside and only closes it). A row:
  thumbnail, "<bot> · <title>", "<site> · <activity>", the dot, ⚡ for Awake. Tap watches; touch and hold (or ⋯):
  Watch, Take over, Stop <bot> · <title>, and for an always-allowed bot "Stop all of <bot>'s tasks and forget". Footer:
  Stop all.
- While a task is watched and others live: "N more" at the top right under the status bar (accent dot when one needs
  the person); its tap opens the list. Picking another task puts the watched one back on the stage (it settles, ≤1.5 s)
  and shows the other.
- An eviction shows "Closed <bot> · <title> to make room" under the status bar for 4 s (announced to TalkBack).
- The foreground-service notification lists the tasks (InboxStyle, one line per task: "<bot> · <title> — <site> —
  working / needs you"; title "2 agent tasks are browsing" or "<bot> needs you"; Stop all). Attention heads-ups have an
  id per task; every agent notification's tap carries the task (data URI and request code) and watches it; a task that
  is gone opens the list.

## The device (Android map of design §"The device")

| Design | Android, as built |
| --- | --- |
| `AgentTask` per `(bot, task)` | `AgentSession.Task` (inner class; key `<bot user id>/<task id>`, default task `<bot>/`). Holds the queue, its **runner thread**, its `Executor` (the task is the `ExecutorHost`), page, bar, cover, hand-over / Take over, request card, keep-awake run, idle timers, dialogs. State stays on the session thread; the `onSession` hops are unchanged. |
| The executor's host is the task | `Task implements ExecutorHost`: `agentPage` opens the task's page through the cap; `closeBrowser` closes the task's stack only; `interruption` reads the task's own Stop, close-all, cancel and person control. |
| One command per page | A task's own page is driven only by its own runner. The shared surfaces (a bot's app, `app_open`/`app_report`, and the one visible browser with offscreen off) take a fair lock (`withPageLock`). |
| Consent per bot with waiters | `ConsentGroup` per bot: one card; each waiter leaves on its own cancel, Stop or deadline; the card goes when the last waiter does; one answer answers all. `ConsentPrompt.addHost` lets a card name every site waiting (the Android card keeps its first host; see Known gaps). |
| Code cards queued | A fair semaphore: one code card or sheet at a time; the others wait with their own deadlines. |
| Permission per bot | `allowedBots` lasts while the bot has a live page or a command (`releaseBotIfIdle`); an eviction keeps it for 5 min (`evictionGraceMs`). Per-task Stop adds the bot to `askAgain`: any new page asks, eval is not trusted (`effectivePermissions`), persisted as `askNextTime` with its last live task. |
| Person-waits carry the task | `CommandStore.PersonWait.task`; Done / I can't / Give back / Stop end only that task's waits (`takePersonWaits(task)`). Relaunch: all `app_lost` as before. |
| The cap | `AgentSession.MAX_LIVE_PAGES = 3` (measured below); per bot N − 1 (= 2) only while another bot has a live page (a bot alone may use all N, and gives its page beyond N − 1 to another bot at once, see "The independent review"); `do=max-pages n=` overrides. At its own cap a bot's own oldest evictable page goes; a full device evicts from the bot holding the most (own on a tie, oldest first); else `busy` with `reason` `bot_limit` or `device_full` (`retry_after_s` 30, `tasks_running`). Before the consent card only checked (nothing is evicted before the person's Allow); the eviction happens where the page is made. |
| Evictable | a live page, nothing running or queued, no question up, not person-held, not watched or in transit, 90 s since its last command (`evictableAfterMs`; `do=evictable-after s=`). |
| Evicted memory | 10 min: `no_browser` with `task_closed: "evicted"`, `last_url`, and the reopen hint; `status`/`close` there answer ok with `task_closed`. |
| Memory warning | `onTrimMemory` `RUNNING_LOW`, `RUNNING_CRITICAL`, `MODERATE`, `COMPLETE`: every evictable page closes; the cap is one lower for 10 min (`do=memory-warning`). |
| Throttle (Android) | an evictable staged page gets `PageLayout.pause()` (WebView `onPause`) and loses forceVisible; resumed before its next command or when watched. |
| Media hold (Android) | a document-start script on agent pages (every frame) pauses media that starts without a user gesture. |
| Person-held, unwatched 30 min | ends as the person closing it (`browser_closed`). |
| Keep-awake | `KeepAwake` runs per task (`<account>|<task key>`); holds = any task working; forceVisible per task; `Holds.lines` and `title` for the notification. Background claims: a bot whose any run holds with the service. |
| Stage | `RelayAgentStage.Entry.task`; `open/top` by task; a popup has its opener's task; `watched(account)`; per-stack transit. |
| Bar and cover | `RelayAgentUi` keeps a bar state per task page; the one bar sits on the watched page and moves with the watch; a cover per page. |
| Request cards | `RelayAgentPresence` keeps one per handed-over page; the watched task's shows. |
| Browsing context | visits record `{driver, bot, task}` (title) and coalesce only when all three match; bot visits never become `page` or the live browser; `recent` keeps driver and bot, the title only in the task's own DM (its channel); what a DM was told is keyed by channel and thread root; `page_text` reads the person's browser or the asking bot's own task page. |

### Protocol (design §"The protocol")

- The ack sends `"features": ["tasks"]` only while offscreen is on. With offscreen off a command's `task` is ignored
  (every command is the bot's default task) and the plugin's view carries `task_ignored`.
- A command naming a task this device does not hold (and not `open`/`navigate`) waits 500 ms before claiming.
- Every result of a task carries `task`; `status` adds `tasks` (the bot's own, `{task, title, url, state}`, never
  `watched`; evicted tasks as `closed`); `close` adds `channel_pages`; `close {all: true}` closes every task of the bot
  (their running and queued commands answer `no_browser` with `task_closed: "closed"`).
- A per-task Stop answers the running command `stopped` (Android before: the executor's own outcome, e.g. "waited 3s,
  then the person stopped you").

### DEBUG remote (`org.relaychat.DEBUG_AGENT`)

`op=state` gains `tasks` (`key, bot, botName, task, title, url, placement, live, evictable, idleS, watched,
personHas, attention, handOverId, takenOver, queue, running, epoch, throttled, waitingConsent, reserved, channel, bar,
requestCard, keepAwake`), `maxLivePages`, `livePages`, `evictions`, `evicted`, `askAgain`, `frontTask`,
`consentCards`, `evalWaiting`, and `keepAwake.holdCount` / `keepAwake.tasks` / `keepAwake.lines`. Ops: `watch task=`,
`stop task= [forget=1]`, `stop-all`, `takeover task=`, `giveback task=`, `done task=`, `task-list on=1|0`,
`max-pages n=|default`, `memory-warning`, `evictable-after s=|default`, `js task=` (that task's page). A key is
`<bot>/<task>` or the bare task id. Without `task=`: `stop` is Stop all (the only task when there is one), `done` acts on
the oldest hand-over, the others on the front task. `op=presence` adds `pillCount`, `pillCountAccent`, `more`,
`moreRect`, `notice`, `taskListOpen` and `taskList.rows[{key, label, rect, menuRect}]`, `stopAllRect`, `cardRect`.

## Measurements (design §"Measurements")

emulator-5554 (API 35, arm64, 4 vCPU, 4 GB, WebView 124.0.6367.219, 750x1536), Relay in front, a debug probe
(`RelayAgentStageProbe`, `Tools/relay-agent-tasks-measure.py`, commit `4f03c6ee0`) staging N pages exactly as the
stage does; per N a fresh process, 30 s idle, 30 s scrolling every 2 s. Raw data and the full tables:
`<scratchpad>/tasks-measure/android/RESULTS.md`.

- **One renderer for all pages:** every WebView of Relay shares one `sandboxed_process0` (the object returned by
  `getWebViewRenderProcess` is the same for every page). A renderer death ends every task page and the person's own
  browser at once.
- Added memory (app + renderer PSS − the app's own) with six different sites: N 1: 131 MB, 2: 194, **3: 224**, 4: 325,
  5: 501, 6: 500; with the three sites rotating: 135, 189, **234**, 266, 268, 285. The first page costs ~130 MB (WebView
  start-up); further pages 30–175 MB depending on the site.
- Added CPU idle (% of one core): 5–11 % for ordinary pages at any N; one news site with muted autoplay video: 135 %
  alone (the media hold above exists for this).
- In the background with a service: the renderer has the app's kill priority (0 in front, 50 working, 700 released).

**N = 3** (design: N pages add at most ~450 MB): 218–234 MB in both runs, room for one heavy page; a 4th page reaches
325 MB with mixed news and adds little concurrency (one renderer thread). The CPU rule cannot be met by any N (one
autoplaying page breaks it), hence the media hold and the throttle.

Unverified until a phone run: GPU memory (the emulator reports `Graphics: 0`), real-phone LMK with N pages, energy,
N pages forced visible with the screen off.

## Tests

### Commands

`SMOKE` = `RELAY_BROWSER_MM_TOKEN_FILE=<scratchpad>/mmdev-agent-browser-android.token Tools/relay-agent-browser-smoke.py
--user b4e4o4h1obfwtkep68bfxehb5w --channel gncnx4cobbfhzmfxaz9qbj46da --shots <dir>` (bob on emulator-5554, plugin
0.9.0 on mmdev). The batch that ran every suite in one pass is `<scratchpad>/tasks-final/run-suites.sh` (each suite's
exact command is the first line of its log).

- JVM: `Tools/relay-agent-check.sh` (relay-agent's tests incl. `TaskTest`, the library's assemble + NewApi lint);
  `cd relay-mattermost && RELAY_BUILD_ROOT=… ./gradlew --rerun-tasks test`; `Tools/relay-agent-goldens.py`.
- Parallel tasks: `SMOKE --tasks` (cases 1–21 of design §"Smoke --tasks"; `RELAY_TASKS_CASES=1,2` runs some).
- The real-model scenario: `Tools/relay-agent-e2e-campaign.py --only 18` (see "The real-model scenario" below);
  `--s18-selfcheck` runs its device side with the bot token instead of the model.
- Compatibility: the old APK against plugin 0.9.0: `SMOKE` and `SMOKE --one status --task compat-1` (→ `task_ignored`).
- Everything else: every smoke mode, the device contract, page checks, headless, IME hand-over, presence, keep-awake,
  and the base e2e suites A2–Tab bar (AGENT-BROWSER.md §17–§18 for the commands).

### The real-model scenario (design §"The real-model scenario"; iOS `relay-e2e-campaign.py` s18)

`s18` in `Tools/relay-agent-e2e-campaign.py`: the nonce sites (`Tools/relay-agent-tasks-sites.py`, copied from iOS)
on 8931 / 8932 (`CAMPAIGN_SITE_A_PORT` / `_B_PORT`) behind `adb reverse`; bob replies in two threads of his DM with
the relaybrowser bot (`gncnx4cobbfhzmfxaz9qbj46da`, bob ⇄ agent-browser) at the same moment (REST with his own token:
`RELAY_PERSON_MM_TOKEN_FILE`), under the two newest root posts older than a minute; the Person helper answers the
permission card by a real tap; the stack and the list are shot while both tasks are live. Checks: both nonces in the
bot's answers, two tasks (one per site), their commands overlapping in `state.commandLog`, no cross-talk, no
`person_in_control` / `stopped` / `busy`. It needs Hermes `relay_browser` 0.12.0 (sending `task`). The analysis
(`analyze_s18`, as iOS ebc6a73d3d) counts only command-log entries from just before bob's replies (`since`, saved in
results.json with the task keys) and exactly the two tasks that began after them; `--reanalyze <results.json>` runs it
again on a saved run. Its device side was first checked with `--s18-selfcheck` (the bot token drives two tasks on the
nonce pages at once). Live run (the lead, 2026-12-03 17:42, Hermes relay_browser 0.12.0 switched on for it): **8/8**
in 20 s; answers "The code word is obsidian-fjord-99." and "The Number row shows 961968."; two tasks
(`…/s.ef05972709a94e068175` on :8931, `…/s.76207a4c9f21d25393ad` on :8932) overlapping in the command log, no
cross-talk, no errors; `--reanalyze` on the saved results passes.

Command (one line):

```
cd ~/Developer/relay-android-wt/tasks && RELAY_SCRATCH=<scratchpad> RELAY_BROWSER_MM_TOKEN_FILE=<scratchpad>/mmdev-agent-browser-android.token RELAY_PERSON_MM_TOKEN_FILE=<scratchpad>/mmdev-android-bob.token Tools/relay-agent-e2e-campaign.py --only 18 --shots <scratchpad>/report-shots/tasks/android/campaign-s18
```

### Results

Device: emulator-5554 (API 35, bob), plugin 0.9.0 on mmdev. Evidence under the run's scratchpad
`report-shots/tasks/android/` (`suites/`, `suites-rest/`, `suites-final/`, `rerun/`, `campaign-s18/`; each suite's log
is `<dir>/logs/<suite>.txt` with its exact command as the first line; `index.json` lists every screenshot).

| Suite | Result | Build |
|---|---|---|
| `relay-agent-check.sh` (JVM incl. TaskTest 17, lib assemble + lint) | 254 tests, 0 failed | 2ff3921a9 |
| relay-mattermost `--rerun-tasks test` | 184 tests, 0 failed | 092619a40 |
| goldens | regenerated, unchanged | 092619a40 |
| smoke default (v2) / `--v1` / `--one status` | 14/14 / 14/14 / ok, `_client_features: ["tasks"]` | final / 092619a40 |
| **`--tasks`** (cases 1–21) | **88/88** | final (2ff3921a9) and 1e58ef167 |
| device contract / page checks / extras / permissions / eval | 16/16 / 13/13 / 34/34 / 20/20 / 22/22 | 092619a40 |
| durability / http-auth / keyboard / keyboard tablet / minimized | 30/30 / 13/13 / 7/7 / 7/7 / 8/8 | 092619a40 |
| renderer / popups / o2 / background / card placement | 17/17 / 72/72 / 27/27 / 9/9 / 13/13 | 092619a40 |
| widgets / native helpers / apps / agent / context | 55/55 / 44/44 / 51/51 / 35/35 / 37/37 | 092619a40 |
| headless (this worktree's pages on :8909) | 53/53 | final |
| ime-handover / presence-check | 12/12 / 0 of 15 offline, 0 refused | 092619a40 |
| keep-awake | 38/40: the two "Don't keep activities" rows, failing as before this work (AGENT-OFFSCREEN §18: `settings put always_finish_activities` does not reach the activity manager) | 1e58ef167 |
| e2e A2 / A3 / A4 | 27/27 / 31/31 / all pass | 092619a40 |
| e2e A5 | 34/34 | final |
| e2e A6 / A6b / A7a / A7b / A7c / A8 | 43 / 65 / 46 / 70 / 52 / 52, 0 failed | 1e58ef167 |
| e2e Polish 1 / 2a / 2b / DM threads / Tabs | 33 / 48 / 119 / 43 / 45, 0 failed | 1e58ef167 |
| s18 live (the lead, Hermes relay_browser 0.12.0) | 8/8; `--reanalyze` pass | 092619a40 |
| `--s18-selfcheck` | pass (two tasks overlapping, one site each) | final |

Two live tasks of one bot on 127.0.0.1:8931 and :8932 (final build): the pill reads "Agent Browser · 127.0.0.1:8931 |
Working… | Awake | tasks 2"; the list's rows "127.0.0.1:8931 · Working…" and "127.0.0.1:8932 · Working…"; the
service notification (InboxStyle, expanded in the shade, read by uiautomator) "2 agent tasks are browsing" with the lines
"Agent Browser — 127.0.0.1:8932 — working" and "Agent Browser — 127.0.0.1:8931 — working" and its "Stop all".

Fixed on the way: a stage-open page without a bot belonged to no task (keep-awake's screen-off rows measured a page
that was not the held one); case 20 read an earlier case's visit; TaskTest's person-held end ran its idle check too
rarely. Harness notes: :8899 was served from another worktree's older test pages (headless's share rows missing; run
here on :8909); an A5 run killed mid-way left a probe post its later runs matched (deleted; then 34/34).

### Deviations from the design and decisions (Android)

- **Stop without `task=`** (the debug remote): Stop all, as before (with one task it is that task's Stop); the design
  says "the only task, or the front one". Kept because every existing suite uses `op=stop` to end everything.
- **Per-bot cap** (iOS review A): N − 1 only while another bot has a live page; alone a bot may use all N.
- **Memory warning levels:** `UI_HIDDEN` (20) and `BACKGROUND` (40) are not warnings (every trip to the background sends
  `UI_HIDDEN`); `RUNNING_LOW`, `RUNNING_CRITICAL`, `MODERATE`, `COMPLETE` are.
- **Media hold** is a document-start script (Android has no `setAllMediaPlaybackSuspended`): it pauses media that starts
  without a user gesture, in every frame, staged or watched (a watched page's video plays after the person's tap).
- **The throttle** is lifted by the next command or a watch; a page watched and put back is not throttled again until
  its next command and 90 s more.
- **`keepAwake.holds`** stays Android's hold log (an array, read by the keep-awake suite); the count of holding tasks
  is `keepAwake.holdCount`.
- **The default debug page** (`stage-open`, no bot) belongs to the simulated run's task (`sim-bot/`), so `sim what=run`
  drives it.
- **`page_text`** while another bot's task page is watched reads the person's minimized browser (or the kept copy),
  never the watched page.

### The independent review (Android) and the iOS review: what changed

- **Another bot's pages stay out of a bot's reach** (review 1, C): agent pages are never kept (no snapshot on close,
  minimize or the bot's own `page_text`); `page_text` serves a kept copy only of a page the person visited; its
  `no_text` and `unknown_page`'s `recent` cover only the person's visits and the asking bot's own; the relay_context of a
  DM lists only the person's pages and that DM's bot's, a bot's address without its query string.
- **Nothing is evicted before Allow** (review 2): before the card the cap is only checked.
- **The pill's hold menu** acts on the task it showed when it opened (review 3).
- **A renderer death** (review 4): every WebView shares one renderer, so a frozen page's terminate or a crash ends every
  task page. The host tells the session (`rendererGone`); each task whose page closed by itself within 15 s answers
  `page_crashed` once (`task_closed: crashed`, `last_url`), then `no_browser` with the same; it reopens without a card
  for a while (as after an eviction). `task_closed: crashed` is Android's own value (iOS has a process per page).
- **A per-task Stop** persists `askNextTime` at once (review 5, B): the bot's other tasks run on, every new page asks,
  after a process death too; Allow clears it.
- **Page lock** (D): a command that waited for the shared page lock (offscreen off, a bot's app) checks for a Stop before
  it acts. **Claims** (E): no 500 ms claim delay for `page_text` and `status`. **Scenario 18** (F): the overlap is a pair
  of commands, one per task, that ran at the same time.
- **Nits:** the eviction notice is a small toast by the pill, clear of the chat header; "1 agent task is browsing".
- **A lone bot never locks out other bots** (re-review p9): when another bot needs a page and some bot holds more than
  N − 1 pages, that bot's least recently used page beyond N − 1 is evicted at once, without the 90 s idle rule (the bot
  holding the most first); never one the person holds or watches, one in transit, or one with a question up. A page in
  the middle of a command is evicted when that command ends (`Task.evictWhenDone`), the other bot's open waiting at
  most 5 s (`OVER_CAP_WAIT_MS`), then evicted anyway. Its next command answers `no_browser` with `task_closed: evicted`
  and `last_url`. Nothing qualifies: `busy` `device_full` as before. Before the other bot's consent card this is only
  checked; the eviction happens where its page is made, after Allow.
- **A handed-over page stays its task's** (review, iOS too): what the person browses on a task page, also while it is
  handed over or taken over, is that task's visit (driver bot, its bot and title): told only in that bot's own DM, never
  in another bot's relay_context or `page_text` (`--tasks` case 30).
- **Re-review nits:** a kept copy is the person's by its full address (a bot's visit of another address with the same
  key never drops it); a page counts as crashed only if it was there when the renderer died; `--tasks` case 10 waits for
  the earlier cases' runs to release before it starts and polls for the release.

### Known gaps

- TalkBack: rows carry spoken labels and the list is modal for accessibility (other children hidden), but row custom
  actions are the touch-and-hold menu, not accessibility actions; not tested with TalkBack.
- Thumbnails of the list's rows are drawn when the list opens, not refreshed while it is open.
- Unverified until a phone run (design §"Unverified until a phone run"): memory and energy of N pages on a phone,
  renderer LMK with N pages, N pages forced visible with the screen off.
