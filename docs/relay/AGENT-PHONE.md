# Relay for Android — Phone control (design)

Status: implemented on branch `relay-agent-phone` (local), 2026-12-20. Android side of the phone verbs: an agent
the person allowed in Relay opens the *other* apps on their phone and acts on their screens through Relay's
accessibility service (docs/relay-agent-phone.md in the Relay plugin repo is the bot's side).

## 1. Goal and scope

The bot's browser tools act inside Relay's WebView. Phone control acts on everything else on the person's phone:
Clock (будильник), Calendar, Settings, a calculator, a bank or shop app — "open the app and do X there".

- **Opt-in.** Relay's accessibility service is off until the person turns it on in Settings → Accessibility → Relay
  phone control. Nothing is read or sent while no phone command runs; accessibility events only stamp a clock
  (`lastChangeMs`) used by the settle rule.
- **Per-bot permission.** The first phone command of a bot on an account shows Relay's consent alert: «Allow Access
  to Phone Apps?» with Allow / Always Allow / Cancel (the browser's alert wording for the other apps). Always Allow
  is saved in the account's permissions (`phoneAlwaysAllowed`); Stop puts it back on the asking list
  (`phoneAskNextTime`).
- **The same command channel.** Phone commands are ordinary contract-v2 commands (`phone_*` actions) the bot sends
  through `org.relaychat.browser`; the plugin only adds a device feature: the ack lists `phone`, and a device without
  it (an older Relay) is refused the claim instead of answering `unknown_action`. Nothing about the browser page
  changes.
- **Verbs** (the rest of this doc): `phone_apps`, `phone_open`, `phone_snapshot`, `phone_click`, `phone_hold`,
  `phone_tap_at`, `phone_type`, `phone_scroll`, `phone_back`, `phone_home`, `phone_recents`, `phone_wait`,
  `phone_screenshot`, `phone_hand_over`, `phone_status`, `phone_close`, `phone_do`.

## 2. Where the code is

| Piece | Module | Role |
|---|---|---|
| `org.relaychat.agent.phone.PhoneDevice` | `relay-agent` (pure Java) | The phone as the verbs reach it: apps, an observation (nodes), gestures, text, IME, global actions, screenshot, change clock. No Android types. |
| `org.relaychat.agent.phone.PhoneScreen` | `relay-agent` | One observation read as numbered elements (`[0]<button>Alarm</button>`) and visible text, with a digest and the risky-label rule. |
| `org.relaychat.agent.phone.PhoneExecutor` | `relay-agent` | Runs one phone command against a `PhoneDevice`: indexes from the last observation, risky taps (`needs_approval`), screenshot pixels for `phone_tap_at` (`stale_screenshot`), app-name resolution (labels, packages, common Russian/English names of system apps), the settle rule (quiet window after a change). |
| `AgentSession` (`PHONE` set, `phoneLane`) | `relay-agent` | Claims `phone_*` (foreground, or in the background while the bot's keep-awake run is up), runs them one at a time on the phone lane after the bot's phone consent, the service check, the active hand-over and the keep-awake run. `finishHandOver` / `declineHandOver` also end a phone hand-over. |
| `AgentHost.Phone`, `AgentHost.Ui.askPhoneConsent`, `ConsentAlerts.askPhone` (`KIND_PHONE`), `AgentStrings.phoneConsent*` / `phoneAccessibilityText` | `relay-agent` | The host contract for phone control and the two questions (consent; turn the service on), in the person's language. |
| `Permissions` (`phoneAlwaysAllowed`, `phoneAskNextTime`), `CommandStore.takePersonWait(id)` | `relay-agent` | The phone permission record and ending one hand-over by id (the browser's `takePersonWaits(task)` would end a browser hand-over of the same task). |
| `KeepAwake` (`commandStarted(..., phone)`, `Holds.phone`) | `relay-agent` | While a phone command runs the run's service holds: the app the bot works in is in front, not Relay, so this is what keeps its next phone commands claimable; the notification says «is using <app>» and a phone hand-over's needs-you notification offers Done. |
| `RelayAccessibilityService`, `org.telegram.relay.phone` | `TMessagesProj` | The accessibility service: window tree flattening (the status and navigation bars' thin system windows skipped), gestures, `ACTION_SET_TEXT`, the IME action, global actions, `takeScreenshot` (Android 11+), the change clock. |
| `RelayPhoneHost` | `TMessagesProj` | `PhoneDevice` + `AgentHost.Phone` over the service: launchable apps, launching, the screen observation (active window's package, title, label), the "turn on the accessibility service" alert (Open Settings / Cancel, waits while the person turns Relay on). |
| Manifest, `res/xml/relay_accessibility_service.xml`, strings | `TMessagesProj` | `<service>` with `BIND_ACCESSIBILITY_SERVICE`, the LAUNCHER `<queries>` intent (package visibility on Android 11+), the service config (`canRetrieveWindowContent`, `canPerformGestures`, `canTakeScreenshot`, `flagRetrieveInteractiveWindows`, `flagReportViewIds`, `flagIncludeNotImportantViews`), labels and texts (en, ru). |
| `RelayConsentAlert.askPhone`, `RelayAgentUi.askPhoneConsent` | `TMessagesProj` | The consent alert in the phone wording; its waiting notification says "apps". |
| `RelayAgentNotifications` / `RelayAgentService` / `RelayAgentAwake` (`ACTION_DONE`, `notificationDone`) | `TMessagesProj` | «is using <app>», Done / I can't / Stop on a phone hand-over's needs-you notification; Done ends the phone hand-over (`session.finishHandOver(task)`). |
| `RelayAgentDebug` `op=phone` | `TMessagesProj` (afatDebug) | Runs one phone command as a bot would (no plugin, consent granted) and returns its result JSON: `--es action phone_snapshot [--es args '{json}']`. |

## 3. The verbs as the bot sees them

| Action | Args | What it does |
|---|---|---|
| `phone_apps` | `query?` | Launchable apps (label — package, sorted by label), filtered by query (label, package, common names). |
| `phone_open` | `app` | Opens an app by package or label (or a common name: «Часы», «будильник», «Clock» → Clock; «Настройки» → Settings). Ambiguous → `ambiguous_app` with the packages; none → `app_not_found`. Waits for the package to be in front, settles, observes. |
| `phone_snapshot` | — | The screen as `APP: Label (package) — Window`, numbered `ELEMENTS`, `VISIBLE TEXT`. |
| `phone_click` | `index`, `confirm?` | Taps the centre of element `[index]` from the last observation; a label matching the risky rule (money, sending to other people, calls, deleting: pay, buy, place order, transfer, send, post, delete, call…, Russian forms) answers `needs_approval` until `confirm: true`. |
| `phone_hold` | `index`, `ms?`, `confirm?` | Long press (400…5000 ms, default 700) on element `[index]`'s centre: a context menu, moving an icon, deleting a list item; risky labels ask first like `phone_click`. |
| `phone_tap_at` | `x`, `y`, `confirm?` | Taps a pixel of the latest `phone_screenshot` (scaled to the device's screen); `stale_screenshot` without a fresh screenshot; a point on a risky element of the last observation answers `needs_approval` like `phone_click`. |
| `phone_type` | `text`, `index?`, `submit?` | Replaces the text of the field `[index]` (focused first) or of the focused field; `submit: true` presses Enter/Go/Search (Android 11+ `ACTION_IME_ENTER`). `text: ""` clears. |
| `phone_scroll` | `direction`, `index?` | Swipes inside the screen (or element `[index]`): down, up, left, right. |
| `phone_back`, `phone_home`, `phone_recents` | — | Global actions. |
| `phone_wait` | `ms?` | Sleeps (max 10 s), then observes. |
| `phone_screenshot` | `max_edge?` | The visible screen as JPEG (1024 px long edge by default, quality 70; Android 11+). |
| `phone_hand_over` | `reason`, `message?` | Gives the phone to the person (sign-in, password, permission dialog, a choice that is theirs): the needs-you notification with their message and Done; until Done (or Stop) phone commands answer `person_in_control`; its result carries `handover_id` = the command's id and `handover_kind: hand_over`, the plugin stores the hand-over record like the browser's, and Done ends it (`POST /v2/handovers/{id}/end`). |
| `phone_status` | — | Whether Relay can act now and the app in front (no consent, no keep-awake). |
| `phone_close` | — | Ends the phone run (keep-awake releases, hand-over ends if any); the app stays as the person left it. |
| `phone_do` | `steps`, `confirm?` | Runs up to 40 single steps (`open`, `click`, `hold`, `type`, `scroll`, `back`, `home`, `recents`, `wait`, `snapshot`, `screenshot`, `tap_at`) in one command — one round trip for the bot instead of one per tap. A step names its element by `label` (exact label or hint first, then a part of one; `kind` narrows: button, item, field, switch, icon, tab, checkbox, radio) from the screen right before the step, or by `index` of the latest observation; `confirm: true` passes the risky gate to the batch's first step only (the step the person said yes to; a step's own `confirm` is ignored). Each step runs as the single verb would (its own settle and observation, indexes renumber). The result's `outcome` is `did N steps: …`, `extra.did` lists each step's outcome, `extra.steps_done` counts them; a step that fails stops the batch with that step's error, `extra.failed_step` (1-based), `steps_done`, `did` and the observation of the screen it stopped on (`needs_approval` carries the step's `index`/`label`; the bot retries with only the steps from `failed_step` on, with `confirm: true` after the person's yes). Label errors: `unknown_label` (the detail lists what the screen has), `ambiguous_label` (lists the matching `[index]<kind>label`), `bad_step` (a step is not an object, has no action or an action not in the list). |
| `phone_do` validation | | `steps` missing/empty/not an array or more than 40 → `bad_args`; errors before any step ran carry `steps_done: 0` and the current screen. |

Each acting verb answers with a fresh observation (the screen after it). Elements are numbered per observation, like
a page: `[3]<button>Add alarm</button>`, `[1]<field placeholder="Search" focused>…</field>`,
`[2]<switch checked>Repeat</switch>`, `[0]<tab selected>Alarm</tab>`, `[7]<item>7:30 AM</item>`, `[4]<icon>…</icon>`.
A tap whose observation's digest did not change says «; the screen looks unchanged».

Error codes: `accessibility_off` (the service is off and the person did not turn it on), `denied` (the person did not
allow the bot / did not answer), `needs_approval`, `unknown_element` (index not in the latest observation),
`stale_screenshot`, `app_not_found`, `ambiguous_app`, `did_not_open`, `no_field`, `not_a_field`, `disabled`,
`gesture_failed`, `screenshot_unavailable`, `person_in_control`, `timeout`, `cancelled`, `unsupported`,
`unknown_action`, `action_failed`; `phone_do`'s own: `unknown_label`, `ambiguous_label`, `bad_step`.

## 4. Life of a phone command

1. **Claim.** `handle()` lets `phone_*` be claimed in the background only while the bot's keep-awake run is up
   (`awake.claimsInBackground`); in the foreground as usual. Phone commands never wait for a task page
   (`defer` skips them). The ack lists the `phone` feature when the host is set.
2. **Phone lane** (`agent-phone-<n>`, one thread). `phone_close` ends the task's phone run. `phone_status` looks
   without consent. Anything else: **consent** (`phoneConsent`: session's `phoneAllowedBots`, or
   `permissions.phoneAlwaysAllowed` and not in `phoneAskNextTime`; else the alert, one at a time per bot, its
   waiters share it; Allow → allowed for this session, Always Allow → saved, Cancel → `denied`).
3. **Service check.** `device.ready()` false → `host.requestAccessibility(...)`: the alert «Allow access to apps?»
   with Open Settings → `Settings.ACTION_ACCESSIBILITY_SETTINGS`; it waits (up to the command deadline) for the
   service to connect; not on → `accessibility_off`.
4. **Hand-over.** If the task has an active phone hand-over, `person_in_control` (with `handover_id`,
   `handover_kind`). `phone_hand_over` stores `CommandStore.PersonWait` (kind `hand_over`, its id the command's),
   calls `awake.handOver(account, task, message, declinable)`, answers with the hand-over extras.
5. **Keep-awake.** `awake.commandStarted(..., phone: true)` (idempotent per title/host; the run stays WORKING), then
   `executor.execute(command)`; after it `awake.hostChanged(<app>)` and `awake.commandEnded(...)` (the gap starts).
6. **Result** delivered on the session thread like any other. `finishHandOver(task)` with no browser hand-over of that
   task ends the phone hand-over (`done`): keep-awake back to WORKING, the plugin told. `stopAgent`, `stopTask`, a
   gone activity and `phone_close` end the run's hand-over `stopped` / `app_lost` / `closed`.

The phone run (the executor with the last observation's elements and the active hand-over) is per task key
(`<bot>/<task>`), like a page: parallel tasks do not see each other's indexes.

## 5. Safety

- **The person's yes per bot** (the phone consent alert) before any acting verb; `phone_status` and `phone_close`
  need none.
- **The accessibility service itself** is a system-level opt-in; the alert explains what it is for and opens the
  settings screen.
- **Risky taps wait for the person** (`needs_approval`, then `confirm: true` after they confirm in the chat): labels
  matching `PhoneScreen.RISKY`, which since rc-4 covers only money, sending to other people, calls and deleting (pay,
  buy, purchase, checkout, place order, transfer, send, post, publish, delete, erase, uninstall, call, dial, subscribe and
  the Russian оплат-, купить, оформить заказ, заказать, перевести/перевод, отправ-, удалить, стереть, позвонить,
  набрать, вызвать, опубликова-, подписаться, each from a word start). Plain "Confirm"/«Подтвердить», «Заказы»,
  "Remove", «Сбросить», «Очистить» no longer ask (no friction beyond those); `phone_tap_at` on a risky element asks too.
- **Hand-over for what only the person should do** (passwords, card numbers, codes, captchas, permission dialogs).
- **Secrets never read out**: password fields show `(hidden)` in the observation (`PhoneScreen.Element.modelLine`).
- **No lock screen**: when the phone's keyguard is in front the active window is SystemUI's; the bot reads it and
  can ask the person to unlock (`phone_hand_over`).
- **Package visibility**: the LAUNCHER `<queries>` intent only (not `QUERY_ALL_PACKAGES`): Relay sees the apps a
  launcher shows.

## 6. Known limits

- Screenshots need Android 11+ (`AccessibilityService.takeScreenshot`); older versions answer
  `screenshot_unavailable` and elements still work.
- The IME action (`submit`) needs Android 11+ (`ACTION_IME_ENTER`).
- Custom-drawn surfaces (games, maps, some canvas views) have no nodes: the model uses `phone_screenshot` +
  `phone_tap_at`.
- A tap is `dispatchGesture` at the element's centre: an element whose centre is covered (a snackbar over a list)
  taps what is on top.
- The accessibility tree comes from the active window and other application/system windows (dialogs); the thin
  system bar windows are skipped; a heads-up notification or a bubble that is a real window appears as elements.
- A very large screen returns at most 80 elements and about 1800 characters of text per observation; scrolling
  shows the rest.
- The service is one per phone: several Relay accounts' phone runs share it; the session's phone lane serialises
  one account, and the accessibility service itself serves gestures from whichever command runs now.

## 7. Tests (as built, 2026-12-20)

- **JVM:** `relay-agent` `./gradlew test` — 853 tests, 0 failures, 1 skipped (the live relevance test; one
  intermediate run had a transient `TaskTest.codeCardsComeOneAtATime` failure that passed on rerun and in the final
  run); the phone
  ones (`--tests 'org.relaychat.agent.phone.*'`, 18 tests) over the fake device:
  observation and numbering, tap by index and its fresh screen, long press (`phone_hold`), the risky-tap gate,
  stale index, typing into a field and submitting, no focused field, opening by name/package/ambiguity/packages,
  the Russian and English names of the system apps, `phone_apps` and its query, screenshot → `phone_tap_at` pixel
  scaling and staleness, scroll, back/home/recents, wait, the `accessibility_off` answers, status, close and unknown
  actions; `phone_do`: a batch of label-addressed steps in one command (open by Russian alias, digits, prefix
  `phone_click`, indexes of the last screen kept after the batch), the risky step stopping the batch
  (`needs_approval`, `steps_done`, `failed_step`, the settings screen) and the rest resumed with `confirm: true`,
  `unknown_label`/`ambiguous_label` with the candidates listed, `kind` narrowing, inline `index`, `type` and
  `scroll` by label, and the step validation (`bad_args`, `bad_step`, 41 steps).
- **Android build:** `:TMessagesProj_App:assembleAfatRelease` (x86_64) on the `relay-local` emulator (Android 11,
  x86_64): test builds with minify off, and the release build with R8 (`minifyEnabled true`, `shrinkResources true`,
  53 MB) built and smoke-checked on the emulator (service bound; `phone_status`, `phone_open`, `phone_hold` ok).
- **Emulator, through the real server plugin and the Hermes bot (relay-lab):** see the QA table in
  docs/relay-agent-phone.md (relay plugin repo); the same commands were also run with `botcmd`/`pcmd` against the
  debug device path.
