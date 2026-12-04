# Relay for Android — Agent Browser offscreen (port plan)

Status: **built, offscreen on by default since O4** (2026-12-03, branch `relay-ab-o4`): requirements, measurements
(pass 1, pass 2), the Android design and its binding review, then O0–O1, O2–O3 and O4 "as built" (the last sections),
and the **real-phone checklist** for the owner (the very last section). The design follows the iOS doc
`docs/relay-agent-offscreen.md` (iOS repo). `AGENT-BROWSER.md` §18 is the as-built summary with every suite's result.

## Owner requirements

1. **All agent tools offscreen** (owner: "I don't like that we have to open full height webview for agent to use the
   browser. The agent should not block other app interactions."). Bot browser commands run in a non-presented web
   view; a small non-blocking indicator the person can tap to watch live (the same view reparented, no reload);
   prompts (permission, eval, hand-over, popups) become non-blocking banners or cards; the bot-side protocol is
   unchanged. No further work on full-screen presentation of agent sessions.
2. **Keep the phone awake while the agent works** (owner: "Prevent the phone from sleep while agent is working on a
   task in a browser. If we don't, screen lock can prevent it from reaching the goal.").
   - While a session is actively working: keep the screen on (`FLAG_KEEP_SCREEN_ON` on the activity window, or a
     screen wake lock); release when idle, done, stopped, on error, or on a hand-over waiting for the person, with a
     safety timeout.
   - Android can do better than iOS: a foreground service with an ongoing notification ("<bot> is browsing…") and a
     partial wake lock, so a task keeps running after a manual screen lock or an app switch.
   - Tests: acquire and release in every end state; a run that survives `adb shell input keyevent KEYCODE_SLEEP` on
     emulator-5554 (never on real phones).
3. **Make it noticeable when the agent needs the person** (a login, captcha or confirmation):
   - while the page is hidden: a glow or pulse on the indicator, visible from any screen; when Relay is in the
     background, a notification (on Android, the foreground service's notification);
   - on the page: a card over the WebView with the bot's own message ("Please sign in to GitHub…") and
     Done / I can't / Stop; optionally the agent highlights an element;
   - protocol: an optional `message` field on the existing v2 hand-over request, defined by the iOS workstream.

## Measured already (emulator-5554, API 35, WebView 124)

From the probes (`scratchpad/android-ab/probes/RESULTS.md`, Q5) and `AGENT-BROWSER.md` §9.5:

| WebView state | rAF / 2 s | 10 ms ticks / 2 s |
|---|---|---|
| visible, full screen | 115–120 | 196–200 |
| attached: 1×1 px alpha 0.01, full size alpha 0, covered, laid out off screen, `GONE` right after `addView` | 115–121 | 199–201 |
| detached or `INVISIBLE` | 33 → 6 (decaying) | 200 |
| Telegram's minimized browser (detached + `onPause`) | 1 | 3 |
| the same moved into a 1 px holder and resumed | 120 | 200 |

- `document.visibilityState` stays `visible` in all of these; `setOffscreenPreRaster` changes nothing.
- Reparenting a live browser's window view into a 1 px holder and back works without a reload (phase 1 drives
  minimized browsers that way): the basis for "tap to watch live".
- `draw()` captures an offscreen page; PixelCopy sees only what is on screen.
- All browser WebViews share one renderer (a busy page stalls the others; `terminate()` with a second signal); the
  apps' MULTI_PROFILE profile has its own renderer.

## To measure after phase 7 (before the port)

- (a) Viewport and layout size of a window-sized WebView inside a clipped 1 px holder (`innerWidth`, layout, media
  queries) and after reparenting into a visible container.
- (b) Native MotionEvent / KeyEvent input to an offscreen WebView (synthetic events are known to work).
- (c) Relay in the background (Activity paused, another app in front): timers, network, the page script; does
  Telegram's code pause WebView timers.
- (d) Focus and IME offscreen.
- (e) Keep-awake: `FLAG_KEEP_SCREEN_ON`; a foreground service + partial wake lock through `KEYCODE_SLEEP` and an app
  switch (timers, network, PageScript), with and without the service; acquire/release in every end state.

## Measured offscreen (pass 2)

2026-12-02, emulator-5554 (API 35, WebView 124), probe app `dev.relayprobe` (`OffscreenActivity`, `AgentService`,
`Session`), confirmed in Relay's debug build through the debug remote. Full tables, commands, logs and screenshots:
session scratchpad `android-ab/probes/OFFSCREEN-RESULTS.md` and `results/off/`.

| | Result |
|---|---|
| (a) viewport | A WebView laid out at the **window size** (`LayoutParams(W, H)`) inside the clipped 1 px holder (alpha 0.01) reports exactly what the visible page does: `innerWidth/Height` 375×768, `visualViewport` 375×768 @1, same media queries and element rects. Sized by the holder (`MATCH_PARENT`) it becomes 4×4 / scale 0.25 / `(max-width:10px)` matches, and the scroll position is lost on the way back (300 → 706). Relay's own holder (§9.5, `js which=minimized resume=1`): 375×688, `visible`. |
| (a) watch live | Holder → full-screen container → holder: `removeView`+`addView` 4–15 ms, first layout/draw +5–28 ms, no reload (page id and counters kept), scroll kept; a smaller watch sheet (375×608) relayouts and keeps the scroll anchor. |
| (b) native input | `webView.dispatchTouchEvent` (DOWN/UP, finger, touchscreen) in the holder, at alpha 0, covered or detached: the full trusted sequence (`pointerdown(touch)`, `touchstart`, … `click(pointerType touch)`), `dispatchTouchEvent` returns true. A real tap at the same screen point never reaches the hidden page. Keys: `dispatchKeyEvent` types without native focus (trusted `keydown … input … keyup`); any Unicode ("héllo 👋") through the WebView's own `InputConnection.commitText`, which needs the WebView non-focusable (or natively focused). `ACTION_MULTIPLE` is ignored. |
| (d) focus / IME | With a default (focusable) WebView one native agent tap on an input **raised the soft keyboard for the person, took focus from their composer, and their next keystrokes went into the hidden page**. With the WebView `setFocusable(false)` + holder `FOCUS_BLOCK_DESCENDANTS` from creation: no keyboard, the composer keeps focus and input, the agent still types (keys + `commitText`); the page reports `activeElement`/`:focus` = the input and `hasFocus() true`. Returning `null` from `onCreateInputConnection` is not a fix (keyboard still shown). |
| (c) background | Telegram never calls `pauseTimers()` (only a logging override in `BotWebViewContainer.MyWebView` and commented-out calls); `WebView.onPause()` only when a mini app / the in-app browser is minimized (`BotWebView*Sheet`, `BotWebViewMenuContainer`, `ArticleViewer.pause()/detach()`, `WebInstantView`), never on the activity's `onPause`. Hidden page (Relay not visible): `visibilityState: hidden`, rAF 0, timers 1/s then ~1 wake-up/min after ~60 s; `evaluateJavascript` keeps answering. Relay as a **cached** app (the person opened a second app): **frozen ~10 s later, renderer included**: nothing runs (probe and Relay alike). Without an FGS the **real network is cut within ~5 s** in the background (Android 15 `APP_BACKGROUND` chain), even plugged in with the screen on. |
| background, fixed | FGS (`specialUse`) + `PARTIAL_WAKE_LOCK` + an `AgentWebView` that passes `VISIBLE` to `onWindowVisibilityChanged`/`onVisibilityChanged` while working ("forceVisible"): **100 ms timers 10/s, a fetch every second over the real network, 120/120 s** with the screen locked (`KEYCODE_SLEEP`), another app in front, and in **forced deep Doze**; rAF only 1–5/s (no frames). Without forceVisible the FGS keeps the process and network but the page still throttles to 1/min after ~60 s. A WebView in its own `TYPE_APPLICATION_OVERLAY` window also keeps rAF at 60/s but needs "Display over other apps". |
| (e)1 screen | `FLAG_KEEP_SCREEN_ON` (timeout 15 s): awake 60/60 s while the session works; asleep 15 s after release; no effect while Relay is in the background. |
| (e)2 FGS rules | `specialUse` (`FOREGROUND_SERVICE_SPECIAL_USE` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`, Play Console review), no time limit. Not `dataSync`: 6 h / 24 h shared by all of Relay's `dataSync` services on targetSdk 35. Starting the FGS from the background throws `ForegroundServiceStartNotAllowedException` (measured, also when the broadcast unfreezes a cached app); it works while Relay is visible, from a notification action, with battery optimisation off, with a visible overlay window (API 35), and (measured) while `RelayKeepAlive` already runs. |
| (e)3 states | Probe state machine IDLE → WORKING → WAITING_PERSON, checked from `dumpsys` after each step: done, stop, error, notification **Stop** (PendingIntent to the service), idle timeout, session cap, hand-over → resume → done, hand-over timeout, hand-over → stop, double start/done, process death: everything released each time (`INVARIANT ok`). Hand-over drops the wake lock and the screen flag, keeps the FGS and switches its notification to a high-importance "<bot> needs you". |

**Recommendation.** The agent's WebView stays in the activity's 1 px holder at window size (not a window or service
of its own), non-focusable while offscreen, with `forceVisible` while a session works; "watch live" reparents it.
Clicks by native `MotionEvent` (synthetic as fallback), text by `dispatchKeyEvent` / the WebView's
`InputConnection.commitText`. Keep-awake: WORKING holds the screen flag (only matters while Relay is visible), an
FGS `specialUse` with "<bot> is browsing…" (tap = watch live, action Stop) and a `PARTIAL_WAKE_LOCK` acquired with a
timeout = the session cap; WAITING_PERSON holds only the FGS with a "needs you" notification; release on done, Stop
(either), error, idle timeout (~60–120 s without a command), session cap (~30 min), hand-over timeout. Start the FGS
when a session starts (Relay visible, or keep-alive running); a command arriving in the background without
keep-alive keeps §4.10's rule (not acked → `client_unavailable` + presence wake) or asks via a notification tap.
Not proven on the emulator: OEM battery managers, real Doze timing and CPU suspend, `forceVisible` on other WebView
versions, `MutableContextWrapper` rehosting across activity recreation.

## Android design (port of the iOS offscreen design)

Status: design for review (2026-12-02), not built. It ports `docs/relay-agent-offscreen.md` in the iOS worktree
`ios-offscreen` (branch `relay/agent-offscreen`, cited as **iOS-off §<section>**), including its Review and the
owner's keep-awake override, onto what is built on `relay-agent-browser` (AGENT-BROWSER.md §9–§14) and phase 8 on
`relay-ab-p8` (popups, §15 there). AGENT-BROWSER.md §8 stays binding. Where this section contradicts §4.8 (sheets
take the keyboard) or §4.10 (no page commands in the background), this section wins once built, and only while the
offscreen setting is on.

Abbreviations as in AGENT-BROWSER.md (AV, BWVC, BST, BF, LA), plus: **RBH** `relay/agent/RelayBrowserHost.java`,
**RAU** `relay/agent/RelayAgentUi.java`, **AS** `relay-agent/…/session/AgentSession.java`, **SR**
`relay-agent-android/…/page/ScriptRuntime.java`. "tg" = `TMessagesProj/…/org/telegram/relay/agent/`, "lib" =
`relay-agent-android/`, "core" = `relay-agent/`. Line numbers are `relay-agent-browser` at `edb6e8de8`.

### 1. What changes for the person

| Today (Android, phases 1–8) | Offscreen (default on) |
|---|---|
| A bot's `open` creates a full-height ArticleViewer sheet on top (RBH:193 `openBrowser`); every command except reads maximizes a minimized browser (AS:1094-1103). | The bot's page is a **staged** ArticleViewer that is never shown. A **pill** floats over Relay (thumbnail, bot, site, activity). The person keeps chatting, typing and switching tabs. |
| The person minimizes to get back to the chat. | Nothing to minimize. Tapping the pill **watches live**: the same page moves into a normal browser sheet, no reload. Swipe-down, Back or the bar's ⌄ puts it back on the stage; the agent goes on. |
| Consent and code questions are Telegram `BottomSheet` dialogs that take the keyboard (RAU:113, §10.2). | **Cards** under the status bar, non-blocking, never touching the keyboard. Touch-and-hold Allow still gives Always Allow. The code sheet opens only on the person's **Review…**. |
| `hand_over` shows the bar's hand-over form on the browser on top. | The pill pulses (accent ring, one haptic, edge glow); in the background the FGS notification turns into "<bot> needs you" with the bot's `message`. Opening shows the page with the bot's **request card**: message, Done / I can't / Stop, the element ringed. |
| The screen locks mid-task; in the background the page is throttled at once, frozen ~10 s after Relay becomes cached, network cut in ~5 s (pass 2 (c)). | While the agent works: screen kept on in front; a `specialUse` FGS ("<bot> is browsing…", Stop) + partial wake lock + `forceVisible` keep the task running through a lock or an app switch. |

The person's own browsing (link taps, their sheets, their minimized tabs) is unchanged and is never driven by a bot.

### 2. iOS → Android map

| iOS piece (iOS-off "What was built") | Android | Where |
|---|---|---|
| `AgentOffscreenStage` (view at index 0 of the root container, alpha 0.01) | `StageHolder` (lib, a `FrameLayout`) + `RelayAgentStage` (tg: entries, placement, watch/unwatch) | index 0 of `android.R.id.content`, behind `LaunchActivity.frameLayout` (LA:472-475) |
| `BrowserScreen` staged, pushed when watched | a staged `ArticleViewer` (never `addSheet`ed while staged), shown through BST.openTab's attach sequence when watched | AV:408 `makeSheet`, BST:109-118 |
| `relayHeadless` (deny-by-default closures) | `ArticleViewer.relayAgent` + `RelayAgentHooks.headless(WebView)` checked at each BWVC/AV presenting call (§3.6) | BWVC, AV |
| `relayMinimizeOverride` | `RelayAgentHooks.onAgentSheetDismiss` first in `Sheet.dismiss(boolean)` | AV:16027 |
| `relayOpenOffscreen` (popups on the stage) | branch at the top of BWVC `onCreateWindow` for a staged opener | BWVC:4689 (p8: :4704) |
| — (WKWebView has no focus problem) | `RelayAgentWebView extends BotWebViewContainer.MyWebView`: non-focusable from creation, per-instance `forceVisible` | tg; created at BWVC:446 |
| `AgentPresenceOverlay`, `AgentPresenceChip`, `AgentPromptCard`, `AgentEdgeGlowView` | lib `ui.PresenceLayer`, `ui.AgentPill`, `ui.PromptCard`, `ui.EdgeGlow` | child of `LaunchActivity.frameLayout`, after `fireworksOverlay` (LA:516-517) |
| `AgentRequestCard`, `AgentText.clean` | lib `ui.RequestCard`; core `policy.AgentText` | on the watched page's `sheet.windowView` |
| `AgentKeepAwake` + `pushIdleTimerExtension` + `beginBackgroundTask` | core `session.KeepAwake` (state machine) + tg `RelayAgentAwake` (screen flag, wake lock, FGS, forceVisible) + tg `RelayAgentService` (FGS) | manifest §6.5 |
| local notifications | the FGS's own notification (two channels) | `RelayAgentService` |
| `AgentBrowserCommand.features` | core `wire.AgentCommand.features` | `AgentCommand.decode` (AgentCommand.java:62) |
| bar ⌄ | lib `ui.AgentBar` gains ⌄ (`onHide`) | RAU:305 |
| DEBUG `agent-browser do=watch…` | `org.relaychat.DEBUG_AGENT --es op watch…` (§10.2) | `RelayAgentDebug` |

### 3. Where the agent's page lives

#### 3.1 Options weighed

| | A. Staged ArticleViewer (**chosen**) | B. Bare WebView, adopted by an ArticleViewer when watched | C. A tab in `BottomSheetTabs` |
|---|---|---|---|
| Cookies / profile | default `CookieManager`, third-party on (BWVC:448-451): the person's sign-ins, as iOS's shared data store | same if it is a `MyWebView`; a plain `WebView` needs the same setup copied | same |
| Telegram's own hooks we already rely on | all of them: prelude (BWVC:544), HTTP sign-in (BWVC:4298 → `RelayHttpAuth`), render-gone (BWVC:4264), browsing context (AV:14978 `onBrowserPage`), p8's popup chain (BWVC:4704, `beforeBrowserDestroy`) | `MyWebView`'s clients live inside Telegram's class (BWVC:3995-5050) and read `botWebViewContainer`, null while bare; or our own clients, re-implementing all of the left column | as A |
| Popups (p8) | unchanged machinery: a second staged ArticleViewer over the opener (§3.7) | Chromium needs a new WebView per popup through `WebViewTransport`, each to be adopted later | breaks: `release()` detaches and pauses |
| Watching | BST.openTab's attach sequence (reparent 4–15 ms, measured pass 2 (a)); the person gets Telegram's browser with address bar and back for a take-over | `BWVC.replaceWebView` (BWVC:363) exists, but `setupWebView` destroys the container's own web view first (BWVC:434-437) and no AV entry point opens a page around an existing view: a new seam through AV's page stack | `openTab` as is |
| Side effects to gate | AV's `open` hides keyboards (AV:5550 ff.), `attachInternal` closes the chat composer's keyboard (AV:15968-15973), BWVC presents dialogs: a closed list (§3.6) | fewer while bare, but every one comes back at adoption | the strip itself is visible and closable |
| Viewport | staged = watched (both are the AV's web container under its action bar; Relay's holder measured 375×688, pass 2) | window-sized while bare, then the AV's smaller size: a relayout on every watch | — |

A is iOS's choice (iOS-off "The stage"; the review's B was weighed there and kept as the fallback) and on Android it is
mostly built: RBH:434-480 already moves a minimized AV's `sheet.windowView` into a 1 px holder and resumes it, measured
at 200 timer ticks and 120 frames per 2 s (§9.5). B is the fallback if the headless list in §3.6 keeps growing. C is
rejected, and the agent's page must never appear in the tab strip.

#### 3.2 The stage

`StageHolder` (lib, Telegram-free) replaces RBH's private `holder` (RBH:431, :457-480):

- `FrameLayout`, 1×1 px, `setAlpha(0.01f)`, `setClipChildren(true)`, `IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS`,
  `setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS)`, `dispatchTouchEvent` → false (a touch at pixel 0,0 must not
  reach the page);
- added at **index 0** of `android.R.id.content`, behind `LaunchActivity.frameLayout`. Measured "covered" = full rate
  (pass 2 (c) table). Index 0 also keeps it behind everything for accessibility and the (0,0) pixel;
- each child (a staged `sheet.windowView`) gets `LayoutParams(content.getWidth(), content.getHeight())`, never
  `MATCH_PARENT` (pass 2 (a): 4×4 viewport, scroll lost). An `OnLayoutChangeListener` on the content view resizes the
  children on rotation, split screen and IME-free window changes;
- `StageHolder.install(Activity)` runs before every attach (the activity can change, §3.5), the iOS review's #6;
- children are stacked in z-order: the agent page, then its staged popups on top.

The minimized-browser path of RBH (`driving`, `readerResume`) keeps its own use of the holder: the person's minimized
browser for `page_text` reads and for the offscreen-off mode.

#### 3.3 Creating the agent's page

`RelayAgentStage.open(account, url)` (tg, main thread):

1. `fragment` = the sheet fragment as in RBH:216-222.
2. `viewer = ArticleViewer.makeSheet(fragment)` (AV:408). **Not** `createArticleViewer` (BF:1595): that `addSheet`s
   (the person's Back would reach the hidden page through BF:157 `getLastSheet`) and runs
   `BottomSheetTabDialog.checkSheet` (dialog hosting, §8.5).
3. `viewer.relayAgent = account` (new public field, `// Relay`), set **before** `open`. It makes:
   - the PageLayout's `BotWebViewContainer` (AV:15117) carry `relayAgentPage = true`, so `setupWebView` creates
     `new RelayAgentWebView(…)` instead of `new MyWebView(…)` at BWVC:446 (one ternary, `// Relay`);
   - `open(…)` (AV:5550) skip both `hideKeyboard` calls and replace its `sheet.show()` (the call in the
     `sheet != null` branch near AV:5779) with `RelayAgentHooks.stage(sheet)`: `StageHolder.add(sheet.windowView)`,
     `pages[0/1].resume()`, and none of `attachInternal`: no composer `closeKeyboard` (AV:15968-15973), no
     `activeSheets` entry, no fragment layout.
4. All of it in one main-thread turn with the load, so no WebView callback ever sees a detached page (pass 2:
   a page loaded while Relay was cached laid out at 0×0, frozen).

`RelayAgentWebView` (tg, `org.telegram.relay.agent`; `MyWebView` is Telegram's class, so the subclass cannot live in
the lib):

- constructor: `setFocusable(false)`, `setFocusableInTouchMode(false)` (pass 2 (d): from creation, or a native tap
  raises the person's keyboard and steals their composer);
- `setForceVisible(boolean)`, per instance (the probe's was static): stored, then
  `onWindowVisibilityChanged(getWindowVisibility())` and `onVisibilityChanged(this, getVisibility())` are called
  again so the change reaches Chromium at once. Toggling while Relay is hidden is **not measured** (the probe set the
  flag before going to the background): O0 measures it;
- overrides `onWindowVisibilityChanged` / `onVisibilityChanged` to pass `VISIBLE` while forced (probe
  `OffscreenActivity.java:58-68`);
- `setPersonFocus(boolean on)`: on → focusable (the person has the page, §8); off → `clearFocus()`,
  `InputMethodManager.hideSoftInputFromWindow(getWindowToken(), 0)`, **then** `setFocusable(false)` (pass 2 (d): the
  other order leaves the IME attached).

#### 3.4 Placement state (iOS review #1)

`RelayAgentStage.Entry {ArticleViewer viewer; int account; Placement placement (STAGED | WATCHED | CLOSED); List<Entry>
popups}`, one root entry per account. The session's page object is `RelayAgentStage.AgentPage implements
AgentHost.BrowserPage`, compared by viewer; `isAlive()` = placement ≠ CLOSED and the viewer is not destroyed (RBH's
`Page.isAlive` reads `activeSheets`, which never holds a staged viewer). The session drops a page that is not alive
before every command (`dropClosedAgentPage`). A watched page removed by something other than our paths (a fragment
stack reset, an account switch's rebuild) goes back to the stage if its view is alive; the activity's destruction
closes it (§3.5).

#### 3.5 Lifecycle edges

- `LaunchActivity.onDestroy` (hook LA:7119, §8.4): every staged and watched agent page is CLOSED (`dismissInstant`),
  the running command fails `no_browser`, a hand-over ends `browser_closed`, keep-awake releases. Rehosting through
  `MutableContextWrapper` is not in v1 (not measured, pass 2 "What the emulator cannot tell").
- `onTrimMemory` (LA:8658 hook): an idle agent page (no command for 60 s, no hand-over, not watched) closes at
  `TRIM_MEMORY_RUNNING_CRITICAL` and above; a working one stays.
- Idle close (iOS 5 min): no command for **300 s** → the page closes as `close` would. Never during a hand-over, a
  take-over, an open card, or while watched. The bot's next command reopens it (`open`) or answers `no_browser`.
- Process death: the existing relaunch report (`app_restarted`, hand-overs `app_lost`, AS:1710).

#### 3.6 Headless while staged (deny by default)

Each Telegram call that presents something checks `RelayAgentHooks.headless(webView)` (true for a STAGED
`RelayAgentWebView`) first. What the bot learns goes into a one-shot `dialogs` array on the next result (iOS-off
"The protocol"); blockers go into the observation as today.

| Call | Today | Staged |
|---|---|---|
| `onJsAlert` BWVC:4528 | `AlertDialog` over the chat | `result.confirm()`; `dialogs += "alert: <text>"` |
| `onJsConfirm` BWVC:4549, `onJsPrompt` BWVC:4577 | `AlertDialog` | `result.cancel()`; `dialogs += "confirm (cancelled): <text>"` |
| `onReceivedHttpAuthRequest` BWVC:4298 → `RelayHttpAuth.onRequest` | dialog | kept pending (`RelayHttpAuth.pending`, :170), not shown; blocker `http_auth` and `SIGN-IN DIALOG:` as §10.4; shown when the page is watched |
| `shouldOverrideUrlLoading` BWVC:4306 (`tel:`, `Browser.openInExternalApp`, `intent:`, other schemes, `Browser.isInternalUri` → t.me/tg) | opens another app or navigates Relay | cancelled (return true without acting); `intent:` with `browser_fallback_url` still loads the fallback; `dialogs += "link to another app cancelled: <scheme>"` |
| `onShowFileChooser` BWVC:4780 | system picker | `filePathCallback.onReceiveValue(null)`, return true; `dialogs += "file picker cancelled"` |
| `onPermissionRequest` BWVC:4865 (camera, microphone), `onGeolocationPermissionsShowPrompt` BWVC:4818 | sheet | `request.deny()` / `callback.invoke(origin, false, false)` |
| `onDownloadStart` BWVC:5034 | confirmation sheet | dropped; `dialogs += "download not started: <file>"` |
| `onCreateWindow` BWVC:4689 | a visible AV (`createArticleViewer(true)`) | a staged popup (§3.7) |
| `onRenderProcessGone` BWVC:4264 | alert (already suppressed for the agent's terminate) | no alert; page CLOSED; result `page_crashed` |
| long-press menu (MyWebView ctor, BWVC:4001) | link sheet | not reachable (agent taps are 60 ms; native long-press is not an agent verb) |
| AV `open` keyboard hiding, `attachInternal` composer keyboard | hides the person's keyboard | skipped (§3.3) |
| AV programmatic minimize `sheet.dismiss(true)` (AV:3940, :3948 internal links, :15199 `onCloseToTabs`, :4963, :5126, :5160) | to the tab strip | cannot happen while staged (the links above are cancelled); while watched it is an unwatch (§4.4) |
| media | autoplays (`mediaTypesRequiringUserActionForPlayback` has no Android twin) | `WebSettings.setMediaPlaybackRequiresUserGesture(true)` while staged |
| Telegram history (`saveHistory` → `BrowserHistory.pushHistory`, BWVC:4243) | the person's Recently Visited | skipped while `isBotDriving`; the browsing context records the visit as the bot's (already, `RelayBrowsing.java:137-149`) |

A test page `Tools/relay-agent-testpage/headless.html` triggers every row (O1 exit).

#### 3.7 Popups on the stage (phase 8)

At the top of BWVC `onCreateWindow` (BWVC:4689; p8 adds its hook at :4704): if `headless(MyWebView.this)`,
`RelayAgentStage.openPopup(opener)` makes the popup exactly as §3.3 (`makeSheet`, `relayAgent`, `setOpener`,
`open((String) null)`), stacks its `windowView` over the opener in the holder, hands `getLastWebView()` to the
`WebViewTransport`, and calls p8's `RelayAgentHooks.onPopupOpened(popup, opener)`. Everything after that is p8
unchanged: `RBH.notePopup`/`openerOf`, `AgentSession.liveBrowser`/`moveTo`, `beforeBrowserDestroy` → `popupClosed`.
The opener stays attached under it, so `popup.closed` polls and `postMessage` run (p8's requirement). A staged popup
closes by `dismissInstant()`. Watching shows the top of the stack; when a watched popup closes, its opener is shown in
its place. A popup opened while the agent's page is watched is created by Telegram's normal path and belongs to the
agent's stack (its opener chain reaches the agent's root entry), so an unwatch takes it to the stage too.

#### 3.8 The rest of the comparison

- **Cookies, sign-ins:** the person's, as iOS (one website data store). A bot that wants the person's page gets its
  address from the browsing context and opens it in its own page.
- **History:** not written while a bot drives (§3.6); while the person has the page (take-over, hand-over) it is.
- **Browsing context:** visits by the bot are already tagged `bot` with its name (`RelayBrowsing.java:137-149`). The
  live browser of `relay_context` stays the person's: `RelayBrowsing.java:298` reads `shownViewer` /
  `minimizedViewer`, which never see a staged page; a watched agent page is the live one while watched.
- **HTTP auth:** §3.6; shown when watched.
- **Minimize / tabs:** an agent page never enters `BottomSheetTabs` while a session holds it. When the session ends
  while it is watched (Stop, the bot's `close` answered while watched stays the person's, iOS review #8), the page
  stays as the person's ordinary browser and `relayAgent` is cleared, so its later minimize goes to the strip as any
  browser. When the session ends while staged, the page closes.
- **Several bots:** one agent page per account (iOS). A second allowed bot takes it over, as with the one browser
  before; the pill names the bot that drives now.
- **Several accounts:** the holder is per activity, the pages per account. Only the selected account claims (§7.12).
  The pill shows the selected account's page. On an account switch the other account's staged page stays until its
  idle close; its keep-awake holds count in the process-wide hold (§6).
- **`relay.browse`, `relay.fetch`, widgets, bot apps:** unchanged. `app_open` stays visible on purpose; commands on the
  bot's own app on top stay visible with the cover. `relay.browse`'s person page (`RelayPersonPage`) stays as is.

#### 3.9 The offscreen setting

`AgentSession.offscreen` (default **on**), kv `agent_offscreen` in `relay_global`, DEBUG `op=offscreen on=0|1`. Off =
everything as phases 1–8 (the escape hatch while the stage is new on phones). `state` reports it.

### 4. Target selection and the session

#### 4.1 Rules (iOS-off "One agent page per account", review #8 precedence)

1. `open` / `navigate` with a URL → the agent's page (made on the stage if there is none). An app on top never takes a
   website (as AS:654 today).
2. `app_open` → the bot's app, visible; it becomes the last target.
3. Any other command → the **last target** if alive (the agent's page, or the app `app_open` showed).
4. No last target → the bot's own app on top (AS:651-674, no permission), else the agent's page.
5. Nothing → `no_browser`, its detail naming the person's live address from the browsing context: "…; the person's
   browser shows <url>: open it, or read it with page_text".
6. `open` without a URL and no agent page → the agent's page at the person's live address, else
   `https://duckduckgo.com/` (AS:1126 today).

The person's own browsers (shown or minimized) are never a target while offscreen is on. `screens.maximize` (AS:1098),
`personMinimized` / `personMaximized` (AS:1667-1690) and the 30 s gap apply only with offscreen off.

#### 4.2 Core changes

- `AgentHost.Screens` gains `BrowserPage agentPage()`, `BrowserPage openAgentPage(String url)`, `void watch(BrowserPage)`,
  `void unwatch(BrowserPage)`, `String placement(BrowserPage)` (`staged | watched | closed`). `topPage()` remains for
  rule 4 and offscreen off.
- `AS.agentPage(open, url)` (AS:1070-1157) branches on `offscreen`: rules above; `screens.driving(page, …)` is not
  called for an agent page (nothing to resume).
- `AgentHost.Ui` gains the presence calls (§5) and `AgentHost.Awake` (§6). The cards keep the `ConsentPrompt` /
  `EvalPrompt` contracts, so `askConsent`/`askEval` callers (AS:892, the eval path) do not change.
- `AgentCommand` gains `Set<String> features` (decoded in `decode`, AgentCommand.java:62).
- Executor `hand_over` (Executor.java:337) reads `message` and `index` (§9).

### 5. The indicator, watching, the cards

#### 5.1 The presence layer

`ui.PresenceLayer` (lib): a `FrameLayout` `MATCH_PARENT`, not clickable, added as the **last child of
`LaunchActivity.frameLayout`** (after `fireworksOverlay`, LA:516-517). A non-clickable parent returns false, so
touches outside the pill and the cards reach the siblings below (Android dispatches to the next sibling). It is over
every fragment, the person's own browser sheet (activity-hosted, inside `drawerLayoutContainer`) and the tab strip
overlay. It reads `WindowInsetsCompat` (status bar, navigation bar, `ime()`, display cutout) and the main tabs' bar
height to keep the pill and cards clear of them.

**Not over dialog windows** (Telegram `BottomSheet`s and `AlertDialog`s, a dialog-hosted browser on tablets,
§8.5): v1 accepts it; when attention starts while `AndroidUtilities.hasDialogOnTop` (RBH:184) is true, the
"needs you" notification is also posted as a heads-up (§5.6). Open decision D6.

#### 5.2 The pill

`ui.AgentPill`, about 44 dp high, capsule, elevation, Relay theme colours through `SheetTheme`:

- a 30×40 dp thumbnail: `SR.drawToBitmap` of the agent's WebView with the canvas pre-scaled to 90 px width, after
  each command and every 2 s while one runs, nothing while idle; dropped to every 5 s if one draw takes > 50 ms (cost
  unmeasured, O0 measures);
- a status dot: blue while a command runs, grey between commands, accent in attention;
- "<bot> · <host>" over the activity line (`AS.activity`, the bar's text today); "Needs you: <message>" in attention;
- an "Awake" glyph while keep-awake holds (§6);
- a card badge (count) when a card is put away.

States: **working** (a run with commands), **idle** (no command for > 20 s, still in the run), **attention**
(hand-over, an unanswered card put away, `relay.browse`'s person page is not here), **done** ("✓ <bot> finished",
2.5 s, then gone; after the bot's `close`, Stop, idle close). Visible while the account's session has an agent page
and the page is staged; hidden while watched (the bar is there instead). Default place: trailing edge, 35 % from the
top; draggable to either edge and up or down, kept above the IME and the tabs; the place is remembered per device
(`relay_global` `agent_pill_pos`). Content description: "<bot> is browsing <host>. Double-tap to watch."

- **Tap** → `screens.watch(page)`.
- **Touch and hold** → `ui.HoldMenu` (exists, §10.1): Watch, Take over (watches first, then `AS.takeOver`, iOS review
  #8), Stop, Stop and Forget Permission (always-allowed bots only).

#### 5.3 Attention

On `hand_over`: the pill's ring pulses (a `ValueAnimator` on a stroke + shadow, 1.2 s); `ui.EdgeGlow` (a 2 dp accent
stroke drawn by the presence layer, 35 % alpha, breathing); one
`performHapticFeedback(HapticFeedbackConstants.REJECT)` (API 30+, `LONG_PRESS` below; follows the system setting).
It stays until the page is watched, the hand-over ends, or the bot cancels. No repeated haptic. In the background:
§5.6.

#### 5.4 Watching

`RelayAgentStage.watch(entry)` (main thread), BST.openTab's sequence without the tab:
`StageHolder.remove(windowView)`, `BottomSheetTabDialog.checkSheet(sheet)`, `fragment.addSheet(sheet)`,
`sheet.reset()`, `viewer.setParentActivity(activity, fragment)`, `sheet.attachInternal(fragment)` (with
`relayAgent` set, its composer `closeKeyboard` is skipped: the person chose to watch, but their draft and focus stay),
`sheet.animateOpen(true, true, null)`; placement WATCHED; pending HTTP sign-in shown; the pill hides; the bar shows
(RAU:305, already attached to `sheet.windowView`). Measured: 4–15 ms reparent, no reload, scroll kept.

`unwatch(entry)`: `animateDismiss` (the close animation, not the tab one), then in its completion `fragment.removeSheet`,
`activeSheets.remove`, `StageHolder.add(windowView)`; **no** `release()` (it pauses, AV:16051-16056); the person's
focus on the page ends (`setPersonFocus(false)`; never focusable while staged, §8 rule 1: given during a hand-over or
Take over, it comes back when they watch again, `Entry.personWants`). Placement STAGED; the pill returns.

Routing in `Sheet.dismiss(boolean tabs)` (AV:16027): `if (RelayAgentHooks.onAgentSheetDismiss(viewer, tabs,
relayBackDismiss)) return;` — for an agent page held by a session: `dismiss(true)` (swipe-down, every programmatic
minimize) → unwatch; `dismiss(false)` reached from Back at the first page (AV:16134, which sets `relayBackDismiss`)
→ unwatch; the browser's own swipe-back at the first page → unwatch (`onAgentSwipeBack`; it destroyed the sheet
directly before, independent review); any other `dismiss(false)` (✕ — the action bar's left button, which on an
agent's page shows ✕ even with a back history, AV:4557 —, `close()` AV:5992, an external-app link AV:3928) → close
the page: the permission ends (`allowedBots` as AS:681-687), a hand-over ends `browser_closed`. After the session no
longer holds the page, the hook passes through.

On the watched page the person can:

| Action | Effect |
|---|---|
| look, scroll | while a command acts, the cover swallows touches with the "tap Take over to help" hint, as §10.2 |
| Take over / Give back (bar) | as today; while taken: `setPersonFocus(true)`; Give back: `setPersonFocus(false)` |
| Done / I can't / Stop (request card, §5.5) | hand-over end |
| Stop (bar, hold: Forget) | as today; the page stays as the person's ordinary browser (§3.8) |
| ⌄, swipe down, Back at the first page, the browser's swipe-back | unwatch; the agent goes on |
| ✕ | close the agent's page |

#### 5.5 Cards

`ui.PromptCard` (lib): full width minus 12 dp, under the status bar, in the presence layer, accent stripe tying it to
the pill. **No focusable children and never `requestFocus`**: the person's composer keeps focus and the keyboard
stays; the layer places cards above `ime()` when the keyboard is up. Buttons are armed 0.7 s after the card appears
(iOS review #9). Swipe up puts a card away (the pill keeps a badge; tap brings it back). One card at a time, queued.
Unanswered at the command's deadline = Don't Allow, as the sheets (AS:922-926); the result's detail says nobody
answered. Bot text (name, purpose, message) goes through `AgentText.clean` (bidi and invisible format characters
removed, capped at 300 chars) and the page's real host stands beside it.

| Card | Content | Buttons |
|---|---|---|
| permission | "<bot> wants to use your browser" / "It wants to open <host>", the old detail behind "More" | Don't Allow / Allow; touch-and-hold Allow → `HoldMenu` "Always Allow <bot>" (as `ConsentCard`, §10.2) |
| code | "<bot> wants to run code on <host>" / "The bot says: <purpose>" / first 3 lines | Don't Allow / Review… → the existing `EvalCard` in a Telegram `BottomSheet` (RAU:281), which keeps §4.8's keyboard rule because the person asked for it |

The **request card** (`ui.RequestCard`, lib) sits on the watched page's `sheet.windowView` above the bar: the bot's
avatar (Relay's, else initials), name, "on <host>", the message (else `reason`, else "<bot> needs you to finish
something on this page. Tap Done when you're finished."), and Done, **I can't** (only when the hand-over command's
`features` has `handover_declined`), Stop. At the top of the page, or at the bottom when the ringed element is in the
top half; a chevron collapses it to one line. `index` → `PageRuntime` highlight (the ring agent taps use) and scroll
into view; the ring lives in the page, so a navigation removes it. During a hand-over the bar shows no Done of its own
(the card carries it); Take over / Give back stay on the bar for a normal drive.

#### 5.6 Notifications (the background counterpart)

Owned by `RelayAgentService` (§6). Channels: `relay_agent_browsing` ("Agent browsing", `IMPORTANCE_LOW`) and
`relay_agent_needs_you` ("Agent needs you", `IMPORTANCE_HIGH`).

| State | Notification | Tap | Actions |
|---|---|---|---|
| WORKING | ongoing, `CATEGORY_PROGRESS`, `FOREGROUND_SERVICE_IMMEDIATE`, "<bot> is browsing…", text "<host> · <activity>" (updated ≤ every 2 s, `setOnlyAlertOnce`) | open Relay and watch (`LaunchActivity` intent `org.relaychat.AGENT_WATCH`, extra account, handled by a hook next to LA:1566 after resume) | Stop |
| WAITING_PERSON (hand-over) | same id, high channel, `CATEGORY_REMINDER`, "<bot> needs you", text = the cleaned `message`; lock screen `VISIBILITY_PRIVATE` with a public version "An agent needs you" | open Relay and watch with the request card | I can't (only with `handover_declined`), Stop |
| eval card waiting in the background | high channel, "<bot> wants to run code on <host>" | open Relay with the code card | — |

No "Done" action: Done means "I did it on the page" (iOS parity). Notification actions go to the service by explicit
`PendingIntent` (`FLAG_IMMUTABLE`), which also makes them an FGS start exemption. Without `POST_NOTIFICATIONS` the FGS
still runs (pass 2 (e)2) but there is no background counterpart: `state` reports `notificationsAllowed`.

### 6. Keep-awake (the owner's override)

#### 6.1 What is held when

Core `session.KeepAwake` (pure Java, JVM-tested, the probe's `Session.java` made host-agnostic), one per process,
holds counted per account session; tg `RelayAgentAwake` implements `AgentHost.Awake` over Android.

| State | Entered on | Holds | Left on |
|---|---|---|---|
| IDLE | start; every release | nothing (asserted: `INVARIANT` in `state`, as the probe) | the first command executed on the agent's page after consent (a consent wait never starts a run) |
| WORKING | a run | `FLAG_KEEP_SCREEN_ON` on LaunchActivity's window (effective only while visible; re-applied at the LA:7236 hook); FGS `specialUse` + the WORKING notification; `PARTIAL_WAKE_LOCK` `relay:agent` acquired with a timeout, re-armed at each command start to `remaining_ms + 210 s`; `forceVisible` on the agent's page and its staged popups | hand-over → WAITING_PERSON; release triggers below |
| WAITING_PERSON | `hand_over` | the FGS with the "needs you" notification only: no screen flag, no wake lock, no `forceVisible` (the owner: released during a hand-over) | Done → WORKING (re-acquire); I can't, Stop, `browser_closed` → IDLE; **10 min** → the FGS stops and a plain notification "<bot> needs you" stays (the hand-over itself stays open, as today) |

Release triggers (→ IDLE, everything released): Stop (bar, pill, notification), the bot's `close`, the page closing,
`denied`, `page_frozen` / `page_crashed`, **180 s without a command** (counted from the last result delivered;
cancelled by a claim; a running command holds), a single command running past its deadline + 30 s, the activity's
destruction, logout, the offscreen setting turned off. Held also in Battery Saver (the owner's "also in Low Power
Mode"). Not released on an app switch or a screen lock: that is the point of the FGS. A relaunch starts IDLE; process
death releases everything (measured).

Safety caps: the wake lock's own timeout (it cannot outlive a dead state machine by more than one command's
`remaining_ms` + 210 s); the 180 s gap; the hand-over FGS cap. No absolute run cap in v1 (the owner's "while working");
see D2.

DEBUG: `op=keep-awake-gap s=` shortens the gap; `state.keepAwake = {state, reason, since, screenFlag, wakeLockHeld,
fgs, fgsStartError, forceVisible, notificationsAllowed}`.

#### 6.2 FGS start rules and the fallback

A run starts with a command executed after consent, so Relay is normally in front (allowed). Other cases:

- Relay in the background with a run already WORKING or WAITING_PERSON: the FGS is already up; nothing to start.
- WAITING_PERSON → WORKING by Done: the person is in Relay (foreground), or the FGS is still up.
- The FGS was stopped by the 10 min cap or killed by an OEM, and a command must run in the background: `startForegroundService`
  may throw `ForegroundServiceStartNotAllowedException` (API 31+; `IllegalStateException` on 26–30). Measured
  exemptions: Relay visible, a notification action, battery optimisation off, a visible overlay window (API 35), and an
  FGS already running (`RelayKeepAlive`).

Fallback when the start throws or Relay is below API 26: the run continues only while Relay is in front (iOS
behaviour): screen flag only; on leaving the foreground, one notification "<bot> paused: Relay is in the background,
so the task on <host> is paused. Open Relay to let it continue." (a plain notification, low channel); page commands
are not claimed in the background (§7, row 3); coming back takes the notification away. `state.keepAwake.fgsStartError`
records why.

`RelayAgentService.onStartCommand` always calls `startForeground` first (even if the state went IDLE meanwhile, then
`stopSelf()`), or `startForegroundService` followed by an early `stopService` crashes with "did not then call
startForeground". Typing as `RelayKeepAlive` does: API 34+ `startForeground(id, n,
FOREGROUND_SERVICE_TYPE_SPECIAL_USE)`; below 34 `startForeground(id, n)` (the type constant does not exist there).

#### 6.3 Manifest (`TMessagesProj/src/main/AndroidManifest.xml`)

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
<service
    android:name="org.telegram.relay.agent.RelayAgentService"
    android:exported="false"
    android:foregroundServiceType="specialUse">
    <property
        android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
        android:value="An assistant the user allowed is operating a web page in the app on the user's behalf while the user does something else; an ongoing notification shows it and stops it." />
</service>
```

`FOREGROUND_SERVICE` (:25), `WAKE_LOCK` (:38) and `POST_NOTIFICATIONS` (:66) are declared already. No
`SYSTEM_ALERT_WINDOW`.

#### 6.4 Policy note

`specialUse` is the honest type (pass 2 (e)2): `dataSync` shares 6 h/24 h with Relay's six `dataSync` services,
`shortService` ends at ~3 min, `remoteMessaging` is for messages. On Google Play it needs a Play Console declaration
of the use case (the subtype text above), reviewed by Google; off Play (the owner's own builds) nothing is needed.
Android vitals also counts long partial wake locks: long agent runs will show there. targetSdk is 36
(`TMessagesProj/build.gradle:168`) while every measurement is API 35: O3 re-runs the FGS start matrix on an API 36
image.

### 7. Background command policy

Replaces §4.10's rule while offscreen is on. `AppState` gains `runBot()` (the bot whose run holds the FGS, or null)
and the claim gate at AS:340 becomes:

| Relay | Run | Claimed |
|---|---|---|
| in front (selected account) | any | everything, as today |
| background or screen off | WORKING or WAITING_PERSON with the FGS up | the run's bot: every page command, `hand_over` (WAITING_PERSON: answered `person_in_control` at once, as AS:1427), `eval` (trusted or site-granted runs at once; one that needs the code card is claimed, the card waits and the eval notification goes out, unanswered = `denied` at the deadline), `close`, `status`; other bots: only `page_text`, `app_report` (they need consent) |
| background | none, or the FGS failed to start | `page_text`, `app_report` only (AS:82 `BACKGROUND`, §8.9), as today |

**Watchdog.** `ForegroundWatchdog` counts only foreground time (SR `configure`, coordinator :151). With `forceVisible`
the page runs at full rate in the background, so its `Foreground` becomes `!mainInterfacePaused || KeepAwake.working()`;
otherwise a page frozen in the background never times out and a command holds the wake lock until its deadline. Without
the FGS it stays foreground-only (the page is throttled or frozen then).

**Presence (§8.1) and wake loops.** Nothing here posts `POST /v2/presence`: it stays foreground and selected-account
only. The FGS starting or stopping, a notification action, and socket reconnects under the FGS post none. The cases:

1. A run in the background claims its bot's commands, so the bot gets results, not `client_unavailable`, and no wake
   is registered.
2. The run ends in the background (gap, Stop in the notification, a crash): later commands are not claimed →
   `client_unavailable` → Hermes registers one wake → it fires only when the person opens Relay (presence on resume).
   One model turn, as today.
3. Stop clears `allowedBots` (AS:1600), so the bot's next command needs consent and is not claimed in the background:
   case 2, never a loop of prompts.
4. A notification's Stop or I can't does not open the activity, so it posts no presence; the hand-over end goes
   through `/v2/handovers/{id}/end` as today.

### 8. Input, IME, focus, screenshots, the cover

**Native input works on the stage** (pass 2 (b)): `SR.visible()` (SR:885) refuses native input for a page in the
holder (alpha product ≤ 0.5, a 1 px parent) and gates `nativeTap` (SR:849). For a `RelayAgentWebView` the gate becomes
"attached" (`isAttachedToWindow`, width/height > 0). Clicks: **native `MotionEvent` first** when the element's centre
hit-tests to it or a descendant (`elementFromPoint` in the same observation call), synthetic otherwise (an overlay on
top); **never both for one click** (§9.3: a retry ran a handler twice). The pointer-probe table is re-run offscreen in
O1 (D5).

**Keys and text.** `nativeKey` (SR:913) calls `w.requestFocus()` (SR:923) when the WebView is not focused: **removed
for agent pages** (with a non-focusable WebView it fails anyway, but while the person has the page it would move native
focus). Typing: `dispatchKeyEvent` per key for ASCII printable characters, Enter, Tab and Backspace;
`onCreateInputConnection(new EditorInfo()).commitText(text, 1)` for any other Unicode (measured "héllo 👋", trusted
`beforeinput`/`input`); the current synthetic path stays the fallback when the field's value did not change. Both
need the WebView non-focusable (or natively focused): true by construction.

**IME and focus rules.**

1. The agent's WebView is non-focusable from creation and while staged, always; the holder blocks descendant focus.
2. Watched while a bot drives: still non-focusable; the cover takes the person's touches.
3. Watched while the person has the page (Take over, hand-over): `setPersonFocus(true)`; the person types with their
   own keyboard; the bar and the request card keep clear of it (`RelayBarPlacement`).
4. Give back, Done, I can't, Stop, unwatch: `setPersonFocus(false)` in the order of §3.3.
5. Cards never take focus or the keyboard (§5.5); only the code sheet after Review hides it (§4.8).
6. AV `open`'s and `attachInternal`'s keyboard calls are skipped for agent pages (§3.3, §5.4).
7. Unmeasured: whether the person's IME shrinks a staged page's `visualViewport` (iOS: yes, everywhere). O0 measures
   it; a staged WebView is not the IME target, so Android probably does not.

**Screenshots.** Staged: `SR.drawToBitmap` (`draw()` of the WebView, SR:~1047), full size (the image is the
WebView's size = the watched viewport). Watched: PixelCopy as today (`SR.visible` true, the bar and request card
cropped through `Host.overlays`, RBH:537, which gains the request card). `draw()` in the background with no frames
(rAF 1–5/s) is unmeasured: O3 checks a screenshot taken with the screen locked.

**The cover** exists only on a watched page while a command acts (RAU:514 becomes a no-op for a staged page). The
agent's native taps go to the WebView directly, under the cover (pass 2 (b): `dispatchTouchEvent` on the WebView
bypasses siblings).

### 9. The wire

All additive; nothing the bot already sends changes meaning.

| Item | Device | Server plugin | Hermes |
|---|---|---|---|
| `hand_over {reason, message?, index?}` | reads both from `args`; `message` cleaned (`AgentText`), shown on the card and in the notification; `index` → highlight | passes `args` through unchanged (`commands.go:168`): **0.8.1 needs nothing** | `client_browser_hand_over` gains `message` and `index` + guidance (prepared in the iOS worktree, `relay_browser/__init__.py:623-626`), **not installed**; old bots send `reason` only and the card shows it |
| `features` in the command event | `AgentCommand.features`; "I can't" (card and notification) only when the `hand_over` command carried `handover_declined` | 0.8.2 sends `features: ["handover_declined"]` (`commands.go:176`, `:188`); 0.8.1 sends none | — |
| hand-over end `declined` | I can't → `POST v2/handovers/{id}/end {state: "declined"}`; the next result begins "The person tapped I can't after Ns." (`giveBackNote`) | 0.8.2 validates it and posts "<person> couldn't do it…" (`handover.go:36-37`); 0.8.1 answers 400 | the watcher's `declined` text (`__init__.py:91`); an older Hermes maps unknown states to "expired" |
| `dialogs` in results | one-shot array (§3.6) | passes results through | passes JSON through |

**Against 0.8.1 (mmdev today):** "I can't" is never shown, so `declined` is never sent; the request card offers Done
and Stop, and the person can answer in the chat. Defensive fallback (iOS parity): if `declined` gets a 4xx,
`endPersonWait` re-posts `done` once. Today it returns on any status < 500 (AS:1550), so this is a change there. No
`person_watching` field (iOS review #11).

**Flags for the frozen plugins (not assumed):**

- Rollout order for `declined` (iOS-off): Hermes first, then server 0.8.2, then devices. Installing 0.8.2 on mmdev
  needs the lead's OK; the Android device code must not depend on it.
- The Hermes `message`/`index` schema change is a Hermes edit (the relaybrowser profile loads the plugin live): until
  it is installed, Android only ever sees `reason`.
- No other server or Hermes change is needed for Android offscreen. Background claiming (§7) uses the same ack window
  and results; the plugin cannot tell offscreen from on screen.
- Frozen text that becomes inaccurate: the Hermes hand-over outcome string is the device's own (Executor.java:343,
  "they see your reason and a Done button"); it is updated on the device to "they see your message on a card over the
  page…". Nothing in Hermes is edited for it.

### 10. Migration, tests, phases

#### 10.1 Kept, changed, removed (offscreen on)

- **Kept:** the contract, claim/ack, queue, executor, consent and eval policy (only their presentation moves), the
  bar and cover (on a watched page), hand-over / take-over core, p8's popup chain, the browsing context, `relay.*`
  helpers, apps and widgets, §8.1 presence, the relaunch report, the render-gone handling, RBH's holder for the
  person's minimized browser (`page_text` reads; offscreen off).
- **Changed:** target selection (§4.1); consent and code sheets → cards (the code sheet behind Review); `hand_over` →
  attention + request card; the claim gate (§7); the watchdog's `Foreground` (§7); native input gate and `nativeKey`
  focus (§8); `endPersonWait`'s 4xx handling (§9); AV `open`/`attachInternal`/`dismiss` and BWVC `onCreateWindow`,
  `setupWebView` and the presenting callbacks gain `// Relay` checks (§3).
- **Removed (offscreen on):** maximizing a minimized browser for a command (AS:1094-1103); `openBrowser` on the main
  stack for bot commands (AS:1126); the person-minimized 30 s rule; consent hiding the keyboard (RAU:113-128 for the
  permission card).
- **The person's own browsing:** unchanged; a regression check proves it (O1 exit).

#### 10.2 Tests

JVM (core): `KeepAwakeTest` (every probe e3 sequence: done, stop, error, notification Stop, gap, a command past its
deadline, hand-over → Done → done, hand-over cap, hand-over → Stop, double start/done, consent wait does not start a
run, invariant after every IDLE); `OffscreenTargetTest` (§4.1 rules 1–6, the person's browser never chosen);
`BackgroundClaimTest` (§7 table, no claim after Stop); `HandOverWireTest` (`message`/`index` passed, `features`
gating, `declined`, the 4xx → `done` fallback once, `AgentText.clean`).

Smoke (`Tools/relay-agent-browser-smoke.py`, modes in `Tools/relay_agent_modes.py`; cards and the pill answered by
real `adb shell input tap` at rects from `op=ui`, never only `do=allow`, iOS review #12; DEBUG switches reset at the
end of each mode; evidence in scratchpad `report-shots/android/offscreen/` with `index.json`):

- **`--offscreen`** (new; iOS-off "Testing" 1–7): (1) a bot opens the test shop, searches, adds to the cart while the
  harness scrolls bob's DM and types and sends; the chat stays frontmost (`state.stage: staged`, screenshot: chat +
  pill). (1b) the IME/focus regression: composer focused, keyboard up; the bot clicks and types into a page input
  (native tap + keys + `commitText` with an emoji); the person's next `input text` lands in the composer, the page
  input holds only the bot's text, `dumpsys input_method` `mInputShown` stays true and the served view stays the
  composer. (2) `screenshot`/`snapshot` full size and right while staged. (3) tap the pill → watched, `__loadId`
  unchanged, the bar; swipe down and Back → staged while a `wait` then a `click` run, both answer; ✕ closes and the
  next command is `no_browser`. (4) the permission card over the chat while the harness types in the composer
  (keyboard stays up), Allow by tap; touch-and-hold → Always Allow; the code card → Review → code sheet → Run Once.
  (5) a hand-over with `message` and `index` while bob is in a chat: glow (screenshot), the haptic (DEBUG event), the
  pill tap shows the request card with the message and the ring, Done ends it (`done`); Relay in the background: the
  notification's text is the message (`dumpsys notification`), its tap opens the watched page. (5b) "I can't" absent
  against 0.8.1; with a `features` override (`op=features add=handover_declined`, DEBUG only) it posts `declined`, the
  4xx falls back to `done`. (6) popups on the stage (p8's `oauth-opener.html`): the popup never shows, the opener
  receives the result. (7) the headless page (§3.6): every row's answer and `dialogs` line.
- **`--keep-awake`** (new; emulator-5554 only, never a real phone): the e3 matrix inside Relay, checked from
  `dumpsys power` (wake lock), `dumpsys activity services` (FGS), `dumpsys notification` (channel), `dumpsys window`
  (`KEEP_SCREEN_ON`) after each step, `INVARIANT ok` every time; a 120 s run with `adb shell input keyevent
  KEYCODE_SLEEP` and another with an app switch (Settings, then HOME: Relay cached) on `offscreen.html` (the probe page
  copied to `Tools/relay-agent-testpage/`): 100 ms timer ~10/s, fetches over `10.0.2.2` 120/120, the bot's commands
  answered, then released in every end state; a frozen page in the background answers `page_frozen` in ~13 s; settings
  restored as pass 2 did (`screen_off_timeout`, `stay_on_while_plugged_in`, `dumpsys battery reset`, `deviceidle
  unforce`).
- **`--background`** (new): §7's table; `Tools/relay-agent-presence-check.py` extended: no presence POST from the
  background (DEBUG log), one Hermes wake after a run ended in the background, none during a run.
- **Existing modes** pass with offscreen on: default, `--extras`, `--permissions`, `--eval`, `--durability`,
  `--http-auth` (the sign-in dialog appears only when watched), `--keyboard` (now: the permission card leaves the
  keyboard up; the code sheet after Review hides it), `--context` (bot visits tagged `bot`; the person's live browser
  unchanged), `--apps`, `--native-helpers`, `--widgets`, `--popups`. Modes that tap the page (`--extras`' cover hint,
  Take over) watch first (`op=watch`). `--minimized` runs with `offscreen on=0` and, with it on, checks that the
  person's minimized browser is never touched (`__loadId`, url, still minimized).

#### 10.3 Phases

| Phase | Deliverables | Exit |
|---|---|---|
| **O0** stage | `RelayAgentWebView`, `StageHolder`, `RelayAgentStage` (open, watch, unwatch, placement), AV/BST/BWVC hooks of §3.3 and §5.4, DEBUG `offscreen`, `watch`, `unwatch`, `js which=agent`, state fields; offscreen default **off** | in Relay: staged page 10 ms timers ~200/2 s and rAF ~120/2 s; viewport staged = watched; 10 watch/unwatch round trips without reload, scroll kept; `forceVisible` toggled while hidden takes effect; the IME/focus check (1b) with a native tap and `commitText`; thumbnail `draw()` cost measured; the person's screen never shows the page (screenshots) |
| **O1** session | §4 targeting, §3.6 headless gates, §3.7 popups, §8 input and screenshots, `dialogs` | smoke default, `--extras`, `--eval`, `--http-auth`, `--popups`, `--context` pass with the chat frontmost; headless page all rows; pointer-probe p1–p7 offscreen; the person's own browser untouched |
| **O2** presence | pill, cards, attention, request card, I can't, notifications in front, ⌄ on the bar; JVM `HandOverWireTest` | `--offscreen` 1–5b with real taps; `--keyboard` as amended |
| **O3** keep-awake | `KeepAwake`, `RelayAgentAwake`, `RelayAgentService`, manifest, §7 claim gate and watchdog, background notifications, the paused fallback | JVM `KeepAwakeTest`, `BackgroundClaimTest`; `--keep-awake`, `--background`; FGS start matrix on API 36 |
| **O4** default on | offscreen default on, every existing mode green, AGENT-BROWSER.md §16 "as built", the real-phone checklist (§10.5) handed to the owner | full suite green on emulator-5554 |

#### 10.4 Risks

1. **`forceVisible` rides on WebView internals** (`AwContents` window visibility): a WebView update can change it.
   Checked on 124 only; O3 re-checks after any WebView update, and `state` reports the page's `visibilityState`.
2. **ArticleViewer is big and presents UI in many places**: a missed path shows UI over the person's chat (fail-open).
   Mitigated by the deny list, the headless test page, and a DEBUG assertion that logs any `Dialog.show()` while a
   staged page has a running command. Fallback: option B (§3.1).
3. **Battery:** a full-rate page with a partial wake lock while the screen is off. Bounded by the 180 s gap; no
   absolute cap (D2).
4. **Shared renderer** (§9.5): the agent's busy page stalls the person's browser and widgets; terminate kills theirs
   too. Unchanged, but now invisible to the person while it happens.
5. **Activity recreation** closes the agent's page mid-task (v1).
6. **OEM battery managers** kill or freeze FGS apps regardless (pass 2 "cannot tell").
7. **Play review of `specialUse`** if Relay ships on Play.
8. **Notifications denied:** no background counterpart for a hand-over; only the pill when the person returns.
9. **Dialogs over the pill** (D6).
10. **Upstream drift:** more `// Relay` lines in AV and BWVC; each stays one call into `org.telegram.relay.agent`.

#### 10.5 Only on a real phone

OEM battery managers (Samsung sleeping apps, Xiaomi autostart, Pixel adaptive battery); real Doze timing and CPU
suspend over a long run; a secure keyguard (PIN) with the screen off: does the renderer keep running and does
`FLAG_KEEP_SCREEN_ON` behave; heads-up and lock-screen display of "needs you"; the haptic; thermal and battery cost of a
120 s+ run; GPU and memory cost of a window-sized hidden WebView plus `relay.browse` pages; `forceVisible` on the
phone's WebView version; the 60 s hidden-throttling grace on that version; API 36 FGS rules if the phone runs 16.

### 11. Open decisions (for the lead)

| # | Decision | Recommendation |
|---|---|---|
| D1 | Start a new run from the background (an always-allowed bot, `RelayKeepAlive` running, so the FGS start is allowed) | **No** in v1: runs start in front; later behind a setting |
| D2 | An absolute cap on keep-awake (e.g. 60 min of WORKING with no touch from the person) | Add it (iOS left it out); the owner's override only speaks of the 3 min gap |
| D3 | WAITING_PERSON keeps the FGS for 10 min, then a plain notification | Yes |
| D4 | A Done action in the "needs you" notification | No (Done means "done on the page"); I can't and Stop only |
| D5 | Native clicks first offscreen (with the hit-test guard) instead of §9.3's synthetic default | Yes, after the O1 pointer-probe table shows no regression |
| D6 | Pill and cards over dialog windows | v1 activity window only, plus the heads-up when attention starts under a dialog |
| D7 | Watch view: Telegram's full browser sheet vs a smaller watch sheet | The full sheet (it is the take-over surface; no new full-screen work) |
| D8 | Account switch with a staged page | Leave it staged until its idle close; no claims meanwhile |
| D9 | Activity recreation | Close the page (v1); `MutableContextWrapper` rehosting later, measured first |
| D10 | Thresholds: gap 180 s (owner), idle close 300 s (iOS), hand-over FGS cap 600 s, pill idle after 20 s | As listed |
| D11 | Installing plugin 0.8.2 and the Hermes schema on mmdev | Needed only for O2's `declined` end-to-end; Android ships without it |

## Review corrections (Fable, 2026-12-02) — binding for the Android offscreen build

Verdict: Option A (a staged ArticleViewer via `makeSheet`) is sound; these corrections are required before or while
building. Abbreviations as above; BSTD = `ui/ActionBar/BottomSheetTabDialog.java`. Phase owners mark each one done.

### Blocking

- **B1 Ownership, not "a command is running".** History (§3.6) and the browsing context (§3.8) key off
  `isBotDriving` (`AgentSession.java:1376-1381`, read at `RelayBrowsing.java:137-149`), true only while a command
  executes: redirects, SPA routes and late loads during model think time are tagged `person` and land in Recently
  Visited (BWVC:4243, :5095). Classify by ownership (the viewer has `relayAgent`, a session holds it, the person does not
  have the page). `RelayAgentCoordinator.forViewer` (:301) uses `viewer.getCurrentAccount()` (fixed at
  `setParentActivity`, AV:4144): resolve the coordinator from the `relayAgent` owner instead (account switch).
- **B2 Dialog hosting on watch/unwatch** (§8.5 of AGENT-BROWSER.md is binding). `checkSheet` (BSTD:28-39) hosts the sheet
  in a dialog on tablets and whenever another window is on top, and `hadDialog` sticks; `putView` (BSTD:154-158)
  reparents `windowView`. Unwatch must `dialog.detach()` first (as `release()`, AV:16056-16058); a dialog's system Back
  (BSTD:199-201 → `sheet.dismiss(false)`) counts as unwatch, not close; a notification tap (`AGENT_WATCH`) waits for
  passcode unlock (LA:1476-1496) and no dialog on top (as RBH:196-209). O0 and O2 exits run in both hostings.
- **B3 Layout while the activity is stopped.** Views added to a stopped window are not measured or laid out (platform
  behaviour, to be confirmed): staged popups (OAuth) and reopens during a background run would be 0×0. After adding to
  the holder, `measure(EXACTLY w, h)` + `layout()` by hand. `--keep-awake` adds "open + popup + screenshot with the
  screen off".
- **B4 Telegram clears `FLAG_KEEP_SCREEN_ON`.** `destroyArticleViewer` (AV:6235, also on the agent's own staged popups),
  AV:6104, `MediaController.java:2621/3088/3433`, `PhotoViewer.java:10238/10990`. Use `setKeepScreenOn(true)` on the
  `PresenceLayer` view (view-level, independent of the window flag) and report the effective value in
  `state.keepAwake`.
- **B5 Native taps reach ungated Chromium UI.** User activation opens `<select>` and date/time/color pickers and the
  default "Leave site?" dialog (BWVC has no `onJsBeforeUnload`); autofill (dropdown, keyboard suggestions, "Save
  password?") and the tap sound are likely affected. `Browser.openInExternalApp` (BWVC:4326 → `Browser.java:672`) starts
  the activity as a side effect, and "return true without acting" would make every http(s) app link unloadable. So:
  staged http(s) never calls `openInExternalApp` and returns false (only other schemes are cancelled); add
  `onJsBeforeUnload` → confirm; `IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS` and `setSoundEffectsEnabled(false)` while
  the bot drives; never native-tap `select` or `input[type=date|time|month|week|color|file]`; cover all of it in
  `headless.html`. D5 (native-first) waits until this is closed, then native for plain elements only.

### Important

1. Back while watched: `onAttachedBackPressed` runs `pages[0].back()`/`goBack()` before `dismiss(false)`
   (AV:16118-16127) — while a bot drives, Back unwatches first. `dismissInstant` (AV:15208, from BWVC:4316/4331/4366)
   bypasses the dismiss hook. Set `dismissing` during unwatch (a second Back within 250 ms re-enters).
2. `animationsLock` is locked by `open` for the process's first WebView (AV:5626) and unlocked only by `animateOpen`
   (AV:16218): staged, NotificationCenter posts stall until the 5 s expiry. Unlock in `RelayAgentHooks.stage`.
3. `relayAgent` as a field cannot reach BWVC (the constructor builds the PageLayouts first, AV:259 → :15117): a setter
   that pushes the flag into both containers before the lazy `checkCreateWebView`.
4. Focus was measured fresh only: measure focusable → focused → non-focusable (give back, Done) for IME detach,
   `commitText` and `hasFocus()` in O0 (check 1b after a take-over round trip and after hand-over Done). `commitText`
   without focus is proven on WebView 124 only: list it beside `forceVisible` as a risk. Removing `requestFocus`
   (SR:922-924) is right.
5. Background claims: the gap timer and the claim gate are atomic on the session thread (a command claimed as the FGS
   stops must not sit queued until its deadline). In the fallback mode queued and claimed commands fail fast. With the
   watchdog counting background time, a `forceVisible` regression would make every background command `page_frozen`
   and terminate the shared renderer (`Executor.java:719`, SR:1098), killing the person's tabs: in the background, no
   terminate — release and answer an error.
6. Account switch: release the holds at the switch (a switched-away account cannot claim, `AgentSession.java:340`);
   D8 changes accordingly. A coordinator re-create (`RelayAgentCoordinator.java:172-197`) stops the session: the stage
   needs its own reaper for entries without a live session.
7. FGS: `START_NOT_STICKY` (`RelayKeepAlive.java:62` is sticky — not for this service); stop in `onTaskRemoved`; a
   dead-man timer in the service itself; `setReferenceCounted(false)` on the wake lock; `PendingIntent.getForegroundService`;
   API 23–25 use `ContextCompat.startForegroundService` (no fallback needed); the notification is dismissible on API 34+,
   which loses Stop — handle the dismiss; the keep-alive start exemption is measured on API 35 only.
8. Wire: `features` is dropped by the copy at `AgentSession.java:338` and by `CommandStore.java:101` — store it with
   the hand-over (I can't is tapped after the command ended). Fall back from `declined` to `done` only on 400
   `bad_request`; a 401/403/404 must not become `done`. The 0.8.2 lines cited exist only in the `ios-offscreen`
   worktree; `ios-device` (and mmdev) is 0.8.1.

### Minor

- The thumbnail's `draw()` runs on the UI thread: only after a result, never while the person touches; give O0's exit a
  number.
- The Sheet's `KeyboardNotifier` (AV:15899) sees the person's keyboard while staged (the first Back after watching only
  hides it).
- A run ended by the gap in the background leaves a plain "<bot> stopped" notification.
- O0 (not O3) measures FGS start, `forceVisible` and `commitText` on an API 36 image and at least two WebView versions:
  they decide the architecture (images and WebView updates per the device rules: reuse what exists).

### Tests added by the review

Both hostings and a tablet; Battery Saver (`settings put global low_power 1`); account switch mid-run; passcode with a
notification tap; process kill with the FGS up (no restart, nothing held); "Don't keep activities"; a 30 min soak; the
person's own tab after a background `page_frozen`. Real phone only (§10.5): an autofill service, touch sounds, heads-up
over the keyguard.

### Decisions after review

D1, D3, D4, D6 (with B2), D7, D9, D10, D11 agreed. D5: after B5, native for plain elements only. D8: release at the
switch. **D2 (decided by the lead within the owner's override, 2026-12-02): no time cap, as iOS.** The holds are bounded only by
the ~3 min no-command idle timeout and by done, stop, error, hand-over and close; a run that keeps issuing commands keeps
the phone working. The ongoing notification always shows "<bot> is browsing <host>" with a Stop action. No "Still
working?" prompt (the owner does not want that friction). Hold durations are logged (debug state and logcat) so the
decision can be revisited with data. The service's dead-man timer (Important 7) is tied to the idle timeout, not to a
run length.

## Offscreen O0–O1 as built (2026-12-02, branch `relay-ab-off`)

Offscreen is **off by default** (`relay_global` kv `agent_offscreen`; DEBUG `op=offscreen on=1`): with it off, every
code path is the phases 1–8 one. With it on, a bot's commands go to the account's own **agent page** on the stage.

### What was built

| Piece | Where | Notes |
|---|---|---|
| `StageHolder` | lib `android/stage/StageHolder.java` | 1×1, alpha 0.01, clipped, index 0 of `android.R.id.content`, no touches, `FOCUS_BLOCK_DESCENDANTS`, a11y and autofill hidden; children at the window size; measure + layout by hand on add and on window resize (B3) |
| `RelayAgentWebView` | tg | `MyWebView` subclass made by `setupWebView` when the container has `relayAgentPage`; non-focusable from creation; per-instance `setForceVisible`; `setPersonFocus` (off: clearFocus → hide IME → non-focusable → tell Chromium it is focused again, see below); autofill excluded and sound effects off while the bot drives (B5) |
| `RelayAgentStage` | tg | entries `{viewer, account, placement STAGED/WATCHED/CLOSED, opener}`; `open` (`makeSheet`, `setRelayAgent`, `open(url)` in one main-thread turn), `stage` (holder add, pages resume, `animateOpen(true, false)` = open progress 1 and `animationsLock` unlocked, Important 2), `watch` (BST.openTab's sequence: `checkSheet`, `addSheet`, `reset`, `setParentActivity`, `attachInternal`, `animateOpen`; pending HTTP sign-in shown), `unwatch` (watched popups first; `dismissing` set; `animateDismiss` → `dialog.detach()` (B2), `removeSheet`, `activeSheets.remove`, holder add, resume, no `release()`), `close`, `release` (watched → the person's browser), `reap` (a stopped or re-created session, Important 6), `activityDestroyed` |
| AV hooks | `ArticleViewer.java` | field `relayAgent` + `setRelayAgent` (pushes `relayAgentPage` into both containers before the lazy WebView, Important 3); `open`: no `hideKeyboard`, `stage` instead of `sheet.show()`; `attachInternal`: no composer `closeKeyboard`; `Sheet.dismiss`: `onAgentSheetDismiss` first; `onAttachedBackPressed`: `onAgentBack` first (Back unwatches while a bot drives, Important 1) and `relayBackDismiss` before its final `dismiss(false)`; `relaySetDismissing` |
| BSTD hook | `BottomSheetTabDialog.dismiss` | `onDialogBack`: the dialog's system Back unwatches (B2) |
| BWVC hooks | `BotWebViewContainer.java` | `relayAgentPage` → `newAgentWebView`; `shouldOverrideUrlLoading`, `onJsAlert/Confirm/Prompt`, new `onJsBeforeUnload`, `onShowFileChooser`, geolocation, `onPermissionRequest`, `onDownloadStart`, `onRenderProcessGone` (no alert) gated by `headless(webView)` (= a STAGED agent page); `onCreateWindow` of an agent page → `openAgentPopup`; history (`doUpdateVisitedHistory`, `saveHistory`) skipped while `botOwnsPage` (B1) |
| Targeting | core `AgentSession` | `offscreenTarget()`: the last target if alive (agent page, its popup, or an app), else a bot app on top, else the account's agent page; never the person's browser (shown or minimized: nothing maximized, `driving()` never called); `offscreenPage()`: `open`/`navigate` with an address and an app as target → the agent page; no target → `openAgentPage(url ?? person's live address ?? duckduckgo)` |
| Ownership (B1) | `AgentSession.ownedPage`, `RelayAgentCoordinator.forViewer` | the bot owns its agent page between commands until the person has it; `isBotDriving` answers true for it, so redirects and late loads are the bot's visits; a viewer's coordinator is the `relayAgent` owner's, not `getCurrentAccount()` |
| `dialogs` | `AgentSession.pageDialog` → `finish` | one-shot array in the next result (alert / confirm / prompt / leave-page / links to other apps / file picker / location / camera / download / crash) |
| Popups (§3.7) | `RelayAgentStage.openPopup` | `makeSheet` + `relayAgent` + `setOpener` + `open(null)` → staged over the opener, `onPopupOpened` (p8 chain unchanged), `WebViewTransport`; watched when its opener is watched; `window.close()` ends in `destroy()` → entry CLOSED → p8 `popupClosed` |
| Input (§8, B5, D5) | `Executor`, `ScriptRuntime`, `extras.js` | native taps reach a staged page (gate = attached, not "visible"); `tapInfo.picker` (select, option, date/time/datetime-local/month/week/color/file, their labels): never a native tap on a headless page; default stays synthetic (AUTO's native retry for links/submit only); `nativeKey` never `requestFocus` on an agent page; `type` on an agent page: native tap on a plain field (`prepareNativeText`: input of a text kind or textarea, focused and selected), `nativeText` (KeyEvents for keyable ASCII, `commitText` for the rest, each run in its own main-thread turn), checked with `fieldValue`, synthetic fallback when it does not match |
| Screenshots | `ScriptRuntime.screenshotJpeg` (unchanged) | staged: PixelCopy refuses (not visible) → `draw()` at the WebView's full size; watched: PixelCopy as before |
| HTTP sign-in | `RelayHttpAuth` | staged: the challenge stays pending (blocker `http_auth`), no dialog; shown on watch |
| Idle close | `AgentSession.idleCheck` | a staged agent page with no command for 300 s (`Timing.agentIdleCloseMs`) closes as `close` would; never while watched, running, queued, prompted, handed over or taken over |
| DEBUG | `RelayAgentDebug` | `offscreen on=0|1`, `stage`, `stage-open url=`, `watch`, `unwatch`, `stage-close`, `force-visible on=`, `person-focus on=`, `native-tap x= y=`, `native-text text=`, `native-key key=`, `thumb n=`, `js which=agent` (and `which=top` = the agent page when nothing is shown and offscreen is on); `state` gains `offscreen`, `placement`, `ownedByBot`, `pendingDialogs`, `stage {entries, holderChildren, holderIndex, watchCount, lastWatch}` |

Not built in O0–O1 (later phases): the pill, cards, attention, request card, notifications (O2); keep-awake, FGS,
`forceVisible` driven by the session, background claims, watchdog (O3). The background claim policy is unchanged
(§8.9). `onTrimMemory` closing an idle agent page and `page_crashed` as an error name are not built (a crash is a
`dialogs` line and the page closes; the next command answers `no_browser`).

### Measured: O0 on API 36 (relay-api36, WebView 133.0.6943.137, 1080×2400, alice, no bot commands)

`Tools/relay-agent-offscreen.py o0 --serial emulator-5556 --dm <alice's DM> --shots …/api36`: **29/29**.

| Check | Result |
|---|---|
| staged page, 10 ms timers / rAF per 2 s | 200 / 120, `visible` |
| viewport staged = watched | 412×807, vv 412×807 @1, dpr 2.625, same media queries |
| watch / unwatch | watch 2–6 ms (activity hosting), unwatch animation ~260 ms; 10 round trips: same `__loadId`, scroll 1500 kept, still 200/120 after |
| forceVisible toggled while Relay is hidden (HOME) | off: 3 ticks, 0 frames, `hidden`; on: 201 ticks, 23 frames, `visible`; off again: 3, 0, `hidden` |
| IME/focus 1b, fresh | composer focused with the keyboard up; agent native tap → trusted `pointerdown(touch)…focus…click(touch)`, field focused; keys + `commitText` typed "héllo 👋 abc"; the person's `input text` went to the composer; keyboard stayed up for the composer |
| 1b after a take-over round trip (Important 4) | first run: Chromium kept the page blurred after `clearFocus` (`document.hasFocus()` false) and dropped `commitText`; fixed by `onFocusChanged(true)` after making the view non-focusable; then the threaded InputConnection's commits overtook same-turn keys ("hé👋llo"); fixed by one main-thread turn per run; now passes like the fresh case |
| thumbnail `draw()` (90 px wide, main thread, 20×) | avg 0.57 ms, max 3.3 ms; full-size staged `draw()` 15 ms |
| probe app FGS start matrix (API 36) | front: FGS; background (HOME 15 s): `ForegroundServiceStartNotAllowedException`; with a keep-alive FGS running: FGS; battery optimisation off: FGS (as API 35) |

### Measured: O0 on emulator-5554 (API 35, WebView 124.0.6367.219, bob, no bot commands)

`Tools/relay-agent-offscreen.py o0 --serial emulator-5554 --dm gncnx4cobbfhzmfxaz9qbj46da --shots …` (activity
hosting at 750x1536): **30/30**; `… --hosting dialog --skip-ime --skip-background` after `wm size reset`
(2560x1600, tablet layout, dialog hosting): **17/17**, then `wm size 750x1536` restored.

| Check | Activity hosting (750x1536) | Dialog hosting (2560x1600) |
|---|---|---|
| staged, 10 ms timers / rAF per 2 s | 200 / 120, `visible` | 201 / 120 |
| watched | 201 / 120 | 200 / 111 |
| viewport staged → watched | 375×688 → 375×688 (equal) | 1280×720 → 1280×696: the dialog window is 24 CSS px shorter, one relayout on watch; width, dpr and media queries equal |
| watch (reparent) / 10 round trips | 2–3 ms; same `__loadId`, scroll 1500 kept each time | 5–7 ms; same, scroll kept |
| forceVisible toggled while hidden (HOME) | off 5 ticks / 0 frames `hidden` → on 201 / 22 `visible` → off 4 / 0 `hidden` | — |
| 1b fresh and after a take-over round trip | pass (keys + commit, composer keeps focus and keyboard) | — (no single chat on top in the tablet layout) |
| thumbnail `draw()` 90 px wide (20×), full-size staged `draw()` | avg 0.49 ms, max 2.4 ms; 6.9 ms | avg 0.94 ms, max 2.9 ms; 19 ms |

Bugs found by these runs and fixed:

1. **Dialog watch focused the page's first field and scrolled to it** (scroll 1500 → 0, `activeElement` = the first
   input). The dialog window leaving touch mode runs `restoreDefaultFocus` through every descendant; `WebView.requestFocus`
   then lets Chromium set the initial focus inside the page although the view itself refuses focus (stack in the
   commit message). `RelayAgentWebView.requestFocus` now returns false unless the person has the page.
2. **Commit order after a take-over** (WebView 133 and 124): once the WebView had native focus its InputConnection is
   the threaded one, and keys sent after a commit overtook it ("hé👋llo"; on 124 even across main-thread turns).
   `nativeText` now sends keys only for text that is all keyable ASCII and commits any other text as one
   `commitText` (as an IME commits a word). Also after a take-over Chromium kept the page blurred
   (`document.hasFocus()` false) and dropped commits until `onFocusChanged(true)` is replayed when the view becomes
   non-focusable again.

### Review corrections: status after O0–O1

| Item | Status |
|---|---|
| B1 ownership | done (`ownedPage`, `botOwnsPage` gates history, `forViewer` by `relayAgent`); device check pending (`--context`) |
| B2 dialog hosting | done for watch/unwatch and the dialog's Back (O0 dialog run 17/17); the `AGENT_WATCH` notification tap is O2 |
| B3 layout while stopped | done in `StageHolder` (measure + layout by hand); the screen-off popup check is O3's `--keep-awake` |
| B4 `FLAG_KEEP_SCREEN_ON` | deferred to O3 (keep-awake) |
| B5 headless UI | done (gates, `onJsBeforeUnload`, autofill/sound, picker taps); device check pending (`headless`) |
| Important 1, 2, 3 | done |
| Important 4 | done: measured fresh, after a take-over (API 36 and 35) and two bugs fixed; after a real hand-over Done: `ime-handover` pending |
| Important 5, 7 | deferred to O3 |
| Important 6 | partly: stage reaper for stopped/re-created sessions done; releasing holds at an account switch is O3 |
| Important 8 | deferred to O2 |
| Minor: API 36 and two WebView versions | done for forceVisible, commitText, the FGS start matrix (probe); WebView 124 and 133 |

### O1 device runs (run on the O2–O3 build: see "Bot runs and O1's pending runs" in the O2–O3 section)

Script: `scratchpad/ab-off-device-run.sh <step>` (emulator-5554, bob; steps `setup selfcheck o0 o0-dialog` done). The
rest, in this order: `ime-handover smoke-off extras-off http-off headless pointer-off popups-off eval-off context-off`
(offscreen on), then `smoke-on extras-on popups-on` (offscreen off).

## Offscreen O2–O3 as built (2026-12-03, branch `relay-ab-o23`)

Built on `relay-ab-off` at `02e3166f0`. Offscreen stays **off by default** (O4 turns it on); everything below is what
happens with it on. No server or Hermes change from Android. mmdev ran plugin 0.8.1 (no `features`) for the no-bot
passes and the first bot runs, and **0.8.3** (`declined`, `features: ["handover_declined"]`) from 2026-12-03 ~05:40 on:
the last o2-bot run (below) is the feature path end to end.

### What was built

| Piece | Where | Notes |
|---|---|---|
| `KeepAwake` | core `session/KeepAwake.java` | one per process, a run per account: IDLE → WORKING (first command executed on the agent page after consent) → WAITING_PERSON (`hand_over`) → WORKING (Done); every end state → IDLE. Holds for the host: screen, wake lock (timeout `remaining_ms + 210 s` at a command start, 210 s at a result), service + notification (`browsing` / `needs_you`), forceVisible per account, `needsYouPlain` (D3 cap), `paused` (fallback in the background), `deadManMs`. Gap 180 s from the last result; a running command, a queued one or a claim in flight holds; a command past its deadline + 30 s ends it. **No run cap (D2).** Hold durations (working / waiting / total, reason) logged and in `state.keepAwake.holds`. `INVARIANT ok` logged after every IDLE |
| Claim gate (§7) | core `AgentSession.handle` | offscreen, Relay in the background: the run's bot is claimed while its service is up (WORKING, or WAITING_PERSON before the cap; the claim restarts the gap on the session thread, review Important 5); other bots only `page_text` / `app_report`; no run / no service / Stop / another account / offscreen off: not claimed. A claimed or queued page command that can no longer run (the fallback, the run ended) answers `client_unavailable` at once (the same error the plugin gives, so the bot side registers its one wake) |
| Watchdog (§7) | tg `RelayAgentCoordinator.configureRuntime` | `Foreground` = in front **or** a run works with its service up (forceVisible); otherwise foreground time only, as before |
| No terminate in the background (Important 5) | core `AgentSession.closeBrowser` | a page that looks frozen while Relay is in the background is closed without the renderer terminate (the person's tabs share it); the holds go |
| Presence (§5.2) | core `AgentHost.Presence`, `AgentSession.updatePresence` | `working` (a command ran in the last 20 s), `idle`, `attention` (hand-over, the cleaned message), `done` ("✓ <bot> finished", 2.5 s, on Stop / close / idle close / page closed); `awake` = the account's run is WORKING; `forgettable`. Pill actions: watch, take over (watches first), stop, stop and forget |
| Request card (§5.5) | core `AgentHost.RequestCard`, `AgentSession.startHandOver` | bot name and the page's host, the message (`AgentText.clean`, else the bot's `reason`, else "<bot> needs you to finish something on this page. Tap Done when you're finished."), `declinable` (the command's `features` has `handover_declined`), `ringTop` (the ringed element is in the top half → the card goes to the bottom). The bar has no Done of its own and no request text during it |
| Wire (§9, Important 8) | core `AgentCommand.features`, `withDeadline`, `CommandStore.PersonWait.declinable`, `Executor` `hand_over` | `features` kept on the session's copy and saved with the hand-over; `message` and `index` read (the index is revealed and highlighted with the agent's ring); I can't → `POST …/end {state: declined}`; a 400 `bad_request` (0.8.1) → `done` once; 401/403/404 are never turned into done; the next result begins "The person tapped I can't after Ns."; the outcome text says "a card over the page" offscreen |
| Cards (§5.5) | core `Ui.askConsentCard` / `askEvalCard` (defaults to the sheets); lib `ui.PromptCard`; tg `RelayAgentUi` | permission: "<bot> wants to use your browser" / "It wants to open <host>", the old detail behind More, Don't Allow / Allow, touch and hold Allow → "Always Allow <bot>"; code: "<bot> wants to run code on <host>", "The bot says: …", the first 3 lines, Don't Allow / Review… → the existing `EvalCard` sheet. No focusable child, never `requestFocus`; armed 0.7 s after appearing (earlier taps counted and ignored); swipe up puts away into the pill's badge (only while the pill is there), the pill's tap brings it back; one at a time, queued. Unanswered at the deadline: `denied`, the detail says nobody answered |
| `PresenceLayer`, `AgentPill`, `EdgeGlow`, `RequestCard` | lib `ui/` | the layer: not clickable (touches pass through), `FOCUS_BLOCK_DESCENDANTS`, reads the insets (status bar + cutout, max(navigation bar, IME)) and keeps 64 dp for the main tabs; the pill: 30×40 thumbnail, status dot, "<bot> · <host>" over the activity / "Needs you: …", ⚡Awake, badge; tap, touch and hold (menu), drag (place remembered in `relay_global` `agent_pill_pos`); attention: an accent ring pulsing every 1.2 s, the 2 dp edge glow breathing 15–35 %, one `REJECT` haptic (`LONG_PRESS` below API 30) |
| `RelayAgentPresence` | tg | installs the layer as the last child of `LaunchActivity.frameLayout` (again on resume), shows the selected account's pill while its page (the top of its stack) is staged, the thumbnail (`draw()` at 90 px wide, every 2 s while working and on each change), the cards queue, the request card on the watched page's `sheet.windowView` (top, or bottom above the bar), the heads-up "needs you" when attention starts under a dialog window (D6) |
| Bar ⌄ | lib `AgentBar` (`onHide`), tg `RelayAgentUi` | shown on a watched agent page: unwatch (the stack's lowest watched entry) |
| `RelayAgentAwake` | tg | the effector: screen = `setKeepScreenOn` on the presence layer (review B4; the window manager sees `KEEP_SCREEN_ON` in the window's flags from the view, checked with `dumpsys window`); `PARTIAL_WAKE_LOCK` "relay:agent", `setReferenceCounted(false)`, re-armed with the machine's timeout; the service started once per wanted period (a refused start is not retried in a loop; again when Relay comes to the front); forceVisible on the working accounts' agent pages and on pages staged meanwhile (popups); plain notifications. Effective values in `state.keepAwake` (`screenOn`, `screenView`, `screenWindowFlag`, `wakeLockHeld`, `serviceRunning`, `forceVisiblePages`, `effectiveInvariant`, `batterySaver`, `lastFgsError`, `notificationsAllowed`, …) |
| `RelayAgentService` | tg, manifest | `specialUse` (`FOREGROUND_SERVICE_SPECIAL_USE`, `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` as §6.3), `startForeground` first on every start (API 34+ with the type), `START_NOT_STICKY`, `onTaskRemoved` → the run ends and it stops, a dead-man timer fed by every update and tied to the gap (`deadManMs` + 15 s; never a run length), Android 14+ dismiss → posted again (delete intent back to the service), actions by `PendingIntent.getForegroundService` (`getService` below 26) |
| Notifications (§5.6) | tg `RelayAgentNotifications` | channels `relay_agent_browsing` (low) and `relay_agent_needs_you` (high). WORKING: "<bot> is browsing <host>", "Tap to watch", Stop. WAITING_PERSON: "<bot> needs you", the cleaned message, I can't (only with `handover_declined`) and Stop, `VISIBILITY_PRIVATE` with a public "An agent needs you"; **quiet on the low channel while Relay is in front** (the pill asks), re-posted on the high channel when Relay goes to the background. Plain: needs you after the 10 min cap, "<bot> paused…" (fallback, background), "<bot> stopped browsing…" (gap in the background), "<bot> wants to run code on <host>" (a code card waiting in the background), the heads-up under a dialog |
| Notification tap (B2) | tg `RelayAgentWatch`, `LaunchActivity.handleIntent` (one `// Relay` line) | `org.relaychat.AGENT_WATCH` (extra account, what): watches once Relay is resumed, `SharedConfig.isWaitingForPasscodeEnter` / `appLocked` are false and no dialog window is on top; polls every 250 ms for at most 2 min; only the selected account |
| Account switch (Important 6) | tg `RelayAgentCoordinator.onAccountSelected` | the other accounts' runs end at the switch |
| Focus fix | tg `RelayAgentWebView.setPersonFocus` | see "Bugs found" |
| DEBUG | `RelayAgentDebug` | `presence`, `keep-awake`, `keep-awake-gap s=`, `keep-awake-cap s=` (`s=default`), `keep-awake-end`, `sim what=run|command|result|hand-over|close|error|consent-card|eval-card` (a session without a bot; nothing posted to the plugin), `features add=|remove=`, `card-put-away`, `request-done|cant|stop`, `notifications`, `account-switched to=`; `state` gains `keepAwake` (machine + effective), `presenceViews` (pill, glow, card, request card, menus, with rects), `presence`, `requestCard`, `handOverMessage`, `handOverDeclinable`, `claimsInFlight`, `debugFeatures`, `agentWatch` |
| Test page | `Tools/relay-agent-testpage/keepawake.html`, `serve.py` `/ping` `/pings` | a 100 ms timer and a fetch every second, logged by the server (measured from the host while the page cannot be asked) |

Take over releases the keep-awake (iOS parity; the person has the page in front); the bot's next command after Give
back starts a new run.

### Bugs found by the device runs and fixed

1. **One Back closed the chat after a hand-over** (emulator-5554, WebView 124). O0's `setPersonFocus(false)` replays
   `onFocusChanged(true)` so Chromium does not keep the page blurred after the person's native focus. Replayed on a
   WebView that never had native focus (a hand-over Done while staged, or watched but not typed into), the activity
   window was left so that with the composer's keyboard up one Back hid the keyboard **and** closed the chat
   (reproduced 4/4 with `person-focus on=1` → `on=0`; without the replay 0/4). The replay now runs only when the view
   had native focus while the person had the page: after a real take-over with typing, the agent's `commitText`
   still lands ("héllo 👋") and Back only hides the keyboard; after a staged hand-over Done, Back only hides it.
2. The needs-you notification popped up as a heads-up while Relay was in front: now quiet there, alerting in the
   background.
3. The pill sat over a card when the keyboard shrank the free band: the pill keeps clear of a shown card, and the
   cards are above it.
4. **A code card under a dialog-hosted watched page could not be answered** (bot run `--o2`, `511fdaf37`): when the
   page is watched in its own dialog window (§8.5: a window was on top, or a tablet), the card stayed in the activity's
   presence layer, under that window; Review… did nothing and the eval timed out after 90 s. Cards now follow the
   topmost window (`RelayAgentPresence.placeCard`: the watched page's `sheet.windowView`, back to the layer after
   unwatch); `presenceViews.card.window` says which. Measured in the tablet layout: Review… opened the sheet, Run Once
   ran it.
5. **No Done after a handed-over popup closed** (`popups --offscreen`, `061a7b92c`): the hand-over on a staged popup
   went on when the popup closed and the session moved back to the opener, but the request card stayed with the
   closed popup, so the watched opener had no card and no Done anywhere (O2's bar has none during a hand-over).
   `AgentSession.moveTo` now re-sends the card to the session's new page (without the ring placement, which was the
   other page's). `HandOverWireTest.theRequestCardFollowsAPopupAndBackToItsOpener` (fails without the fix); on the
   device the case is 72/72.

### Measured (emulator-5554, API 35, WebView 124, bob; no bot commands: the run is the debug remote's `sim`)

JVM: `Tools/relay-agent-check.sh` → 226 tests, 0 failed (new: `KeepAwakeTest` 13, `BackgroundClaimTest` 9,
`HandOverWireTest` 8); the library's assemble + NewApi lint ok.

`Tools/relay-agent-presence.py o2 --serial emulator-5554 --dm gncnx4cobbfhzmfxaz9qbj46da --shots …` → **43/43**:
the pill working (Awake glyph) / idle after 20 s over the DM and the chat list; the layer is `frameLayout`'s last
child; real tap → watched (no pill, the bar with ⌄), ⌄ → staged; touch and hold → Watch / Take over / Stop Gepetto;
Take over watches first; attention: ring pulse, edge glow, exactly one haptic, "Needs you: <message>", only the
service held (dumpsys); the needs-you notification quiet in front (low channel) and on the high channel in the
background; **its real tap in the shade opened Relay and watched the page** (`AGENT_WATCH`, no passcode); the request
card with the message, no I can't (0.8.1 path), at the bottom for a ring in the top half, chevron collapse, Done by a
real tap → WORKING; with `declinable` I can't on the card and in the notification, its real tap → released; the
permission card over the DM with the composer's keyboard up: keyboard and focus kept, `input text` lands in the
composer, a tap in the first 0.7 s ignored, touch and hold Allow → Always Allow, swipe up → badge 1 → the pill's tap
brings it back; the code card → Review… → the code sheet → Run Once; Stop from the pill's menu → "✓ Gepetto
finished" → gone; nothing held after every end.

`… keep-awake …` (first run, before the harness fixes) → 33/40. Passed, each checked from `dumpsys power` /
`activity services` / `window` / `notification` and `state.keepAwake` (`INVARIANT ok` every time): WORKING holds
`KEEP_SCREEN_ON` in the window's flags (from the layer's view flag; WindowManager then holds its
`SCREEN_BRIGHT_WAKE_LOCK` for Relay), `PARTIAL_WAKE_LOCK 'relay:agent'`, the service (`types=0x40000000`
specialUse), forceVisible; released on the bot's close, Stop in the app, an error, hand-over (service only) → Done
(all back) → Stop, the hand-over cap (8 s for the test: the service stops, a plain "needs you" stays, the hand-over
stays open), the gap (15 s for the test; the harness read the wrong field, the hold log says `idle`), the account
switch hook, offscreen off, a process kill with the service up (`run-as kill -9`: nothing held, **not restarted**,
the relaunch starts IDLE), swiping Relay away in Recents (`onTaskRemoved`). Measured with `keepawake.html` (60 s
windows, fetches counted by the host's server):

| | fetches / s | 100 ms timer / s | `visibilityState` |
|---|---|---|---|
| screen off (`KEYCODE_SLEEP`), holds | 1.00 (55/55) | 10.0 | visible |
| screen off, no holds | 0.51 | 1.0 | hidden |
| Settings then HOME, holds | 0.99 (56/57) | 10.0 | visible |
| Settings then HOME, no holds | 0.11 | 1.0 | hidden |

(60 s windows include Chromium's ~60 s hidden-page grace; the run script uses them as is. "No holds" still had
Relay's process: Relay's own keep-alive service runs on this emulator.)

Failed in that run and what they were:

- "Stop from the notification": the harness found no Stop in the shade (the silent notification is collapsed under
  others); the harness now scrolls and expands it. Stop through the service itself is covered by the same code path
  as the tap the o2 run made on the needs-you notification's body; **the action button tap is not yet shown**.
- "Battery Saver on": Battery Saver cannot turn on while charging; the harness now unplugs the battery for it
  (`dumpsys battery unplug`, reset after). **Not yet re-run.**
- "Don't keep activities": writing `always_finish_activities` does not reach the activity manager. Checked by hand
  with the toggle in Developer options: HOME → the activity is destroyed → `WORKING → IDLE (activity_destroyed)`,
  wake lock released, service stopped, `INVARIANT ok` (logcat). The harness now skips it unless Developer options
  are on.
- "Still awake 25 s into a 15 s screen-off timeout": failed once; not explained yet (the window's `KEEP_SCREEN_ON`
  and WindowManager's screen wake lock were both present when checked by hand right after). **Open.**

**An incident on emulator-5554:** to toggle "Don't keep activities" the run turned Developer options on and then
restored the setting by deleting it; turning Developer options off disables USB debugging, and emulator-5554 went
`offline` for adb (the emulator itself runs; its screen was driven through the emulator console afterwards, but
re-enabling USB debugging that way did not work). Its adb needs to be re-enabled by the lead (Settings → About →
Build number ×7 → Developer options → USB debugging, through a window on the emulator, or a restart if its image
re-enables adb). Nothing else on it was changed: `wm size` 750x1536, `stay_on_while_plugged_in` 2,
`screen_off_timeout`, `low_power` 0 and `always_finish_activities` 0 were restored before; bob is signed in; Relay's
`agent_offscreen` was left **on** (the debug switch; `op=offscreen on=0` turns it off); the `adb reverse`s are gone
with the connection. **Resolved by the lead** (USB debugging re-enabled through the console after a relaunch with
`-qt-hide-window`; data kept). Rule since: never touch Developer options or USB debugging; "Don't keep activities"
only through `settings put global always_finish_activities 1/0`.

### Second device pass (emulator-5554 after the lead restored adb; relay-api36)

- `keep-awake --sleep-s 120` → **37/40**; then `--parts screen` (fixed ordering) → 2/2. Passed now: Stop by a real tap
  on the notification's action in the shade; Battery Saver on (battery unplugged for it) with every hold held; the
  gap's hold log `idle`; the screen stays Awake 25 s into a 15 s screen-off timeout while WORKING
  (`Awake ×5` sampled every 5 s) and goes off after release (the first failures came from setting the 15 s timeout
  before the run started, so the screen timed out before `KEEP_SCREEN_ON` existed). 120 s windows:

  | | fetches / s | timer / s | `visibilityState` |
  |---|---|---|---|
  | screen off, holds | 1.00 (115/115) | 10.0 | visible |
  | screen off, no holds | 0.50 | 0.6 | hidden |
  | another app in front, holds | 1.00 (117/117) | 10.0 | visible |
  | another app in front, no holds | 0.06 | 1.0 | hidden |

  Still failing: "Don't keep activities" through `settings put global always_finish_activities 1` alone (the lead's
  rule; the activity manager does not pick the setting up, the activity is not destroyed). The behaviour itself was
  measured once with the Developer options toggle (above).
- `fgs-matrix` on API 35 → **6/6**: the service starts in front (`types=0x40000000`). **Relay may start it from the
  background on this emulator** (`infoAllowStartForeground … code:ACTIVITY_STARTER`, 15 s after HOME, no keep-alive
  running), so Android never refused here; the fallback was driven by the debug refusal (`op=fgs-deny on=1`, the same
  path as `ForegroundServiceStartNotAllowedException`): "Gepetto paused: Relay is in the background, so the task on
  127.0.0.1 is paused. Open Relay to let it continue." posted in the background, gone in front where the service then
  starts.
- **relay-api36:** booted headless, the APK installed, but Relay there is **not signed in** (the server screen), and
  bob must not be signed in there: no session, so no Relay run on API 36. Shut down after. The API 36 start rules
  remain those of the O0 probe (front: allowed; background: refused; keep-alive / battery optimisation off: allowed).
- **Passcode + notification tap (B2)**: a passcode set in Settings → Passcode Lock, the app locked (the chats' lock
  icon), a hand-over, HOME, a real tap on "Gepetto needs you" in the shade: Relay shows its PIN screen and the watch
  waits (`agentWatch`: "waiting: blocked"); after the PIN (real taps) "watching (request) after 12500 ms of waiting:
  watched", the request card on the page. Passcode turned off again afterwards (no lock icon).
- **Dialog hosting** (`wm size reset`, tablet layout, then `wm size 750x1536` restored) → 8/8: the pill; a real tap
  watches in a dialog window, the bar there with ⌄; ⌄ → staged; the dialog's system Back unwatches (B2), not
  closes; the request card on the dialog-hosted page, Done by a real tap; nothing held after.
- **Android 14+ dismiss** (API 35 emulator): swiping "Gepetto is browsing 127.0.0.1" away → the service posted it again
  (`serviceDismissals 1`, still running, Stop reachable).

### Bot runs and O1's pending runs (emulator-5554, bob, the Android-only bot token, 2026-12-03)

Script `scratchpad/ab-o23-device-run.sh bot` and `… o1-pending` (O1's `ab-off-device-run.sh` with this worktree, its
own shots folder and the token path substituted). Final results on the last build (`061a7b92c` + harness):

| Run | Result | Notes |
|---|---|---|
| `--offscreen --o2` (1–5b with real taps) | **26/26** | plugin 0.8.3: the card offers I can't from the plugin's own `features`; a real tap on it ends the hand-over **`declined`** in the plugin's record, no fallback, and the next result begins "The person tapped I can't". On 0.8.1 earlier the same run passed the no-feature path (no I can't; with the DEBUG override, `declined` → 400 → `done` once) |
| `--offscreen --background` | **9/9** | the run's bot claimed and answered in the background with the service (snapshot, click at full rate); no presence POST from the background; Stop from the notification (a real tap in the shade) → `client_unavailable`; no service → `client_unavailable`; one presence POST at most in front again |
| `--offscreen --keyboard` | **7/7** (twice) | |
| `ime-handover` (Important 4 after a real hand-over Done) | **11/11** ×4 | failed 3 checks once in the first pass (the composer's tap did not bring the keyboard up); not reproduced in 4 runs since, also after `--keyboard` and with a minimized browser present |
| smoke `--offscreen` | 14/14 | |
| `--extras --offscreen` | 34/34 | "Picked: Teapots" was outside the click's visible text 2/2 (the URL changed): the harness now reads the line on the page |
| `--http-auth --offscreen` | 11/11 | |
| `headless` | **47/47** | the first pass's 7 failures were the harness clicking stale indexes (each click's result re-numbers the elements in view) |
| pointer-probe offscreen | passed | |
| `--popups --offscreen` | **72/72** | after bug 5 above; the harness folds the request card (its chevron) when it covers the element the person must tap (it sits at the top when no `index` is ringed: it covered "Continue as Test User") |
| `--eval --offscreen` | **22/22** | through the code card's Review…; the strict-CSP case needed the missing `adb reverse tcp:8895` (the page had not loaded: an error page, so "origin changed" and a second sheet) |
| `--context --offscreen` | 35/37 | §4 semantics checked (the person's page is never the bot's: `wait` → `no_browser`, `open` stages its own page, the person's minimized page stays minimized; their leftover page closed before `page_text` → `unknown_page`). The 2 left are Hermes's side: the device's post carried `relay_context.app` (Tea Timer), but the turn's note did not name it and the bot did not say it, in the suite's third run against the same Hermes session (Hermes tells a thing once per session, as the suite already allows for the selection). The first run of this pass had both |
| smoke (offscreen off) | 13/13 | |
| `--extras` (offscreen off) | 33/33 | the cover check now waits for both views (session `coverVisible`, UI `coverUp`); it failed 2/2 reading only the UI's |
| `--popups` (offscreen off) | 76/76 | the first case failed once (the person's real tap opened no popup), 76/76 on the rerun |

Measured, not fixed (known risk 4, §9.5): after `--eval`'s stuck page, `page_frozen` terminates the shared renderer
and the person's own minimized page goes with it (`onRenderProcessGone` on their WebView; "untouched" fails). The
keep-awake let go at `page_frozen` (INVARIANT ok).

Finding for the design: with no `index`, the request card sits at the top of the watched page and can cover what the
person has to tap; they fold it. iOS's card is collapsible and draggable; whether the card should go to the bottom
when nothing is ringed is open.

### Not run yet

- A Relay run on API 36 (needs an account signed in there other than bob); the heads-up under a dialog (D6);
  "<bot> stopped" after a gap in the background on the device.

### Review corrections: status after O2–O3

| Item | Status |
|---|---|
| B2 notification tap | done (`RelayAgentWatch`: resumed, no passcode wait, no dialog on top); measured without a passcode (o2) and with one (watched 12.5 s after the tap, once the PIN was entered); dialog hosting watch/⌄/system Back measured |
| B4 `FLAG_KEEP_SCREEN_ON` | done: the presence layer's `setKeepScreenOn`, the window manager shows `KEEP_SCREEN_ON` and holds its screen wake lock; `state.keepAwake.screenOn/screenView/screenWindowFlag` |
| Important 5 | done: gap and claim gate on the session thread (a claim restarts the gap; claims in flight hold), fail-fast `client_unavailable` in the fallback, no terminate in the background (`BackgroundClaimTest`) |
| Important 6 | done: holds released at the account switch (JVM; on the device through the hook) |
| Important 7 | done: `START_NOT_STICKY` (process kill: not restarted, measured), `onTaskRemoved` (measured), dead-man tied to the gap, `setReferenceCounted(false)`, `getForegroundService`, API 34+ dismiss → posted again (measured on API 35) |
| Important 8 | done: `features` kept on the copy and with the hand-over, `declined` → `done` only on 400 (`HandOverWireTest`); end to end against plugin 0.8.3: I can't → `declined` recorded by the plugin (o2-bot 26/26); the 400 fallback measured against 0.8.1 |
| D2 | done: no run cap (JVM: 2 h of commands keeps WORKING), "<bot> is browsing <host>" + Stop, hold durations in `state.keepAwake.holds` and logcat |
| D3 | done: 10 min → plain "needs you" (measured with 8 s) |
| D6 | heads-up when attention starts under a dialog: built, not measured |
| Minor: "<bot> stopped" after a gap in the background | built (JVM), not measured on the device |

## Offscreen O4 as built (2026-12-03, branch `relay-ab-o4`)

Built on `relay-ab-o23` at `137c319b0`, with `relay-agent-browser`'s checkpoint regression (§17 of AGENT-BROWSER.md,
`3289e4dd2`) merged in. **Offscreen is on by default.** mmdev runs server plugin **0.8.3** (`declined`,
`features: ["handover_declined"]`): every I can't below is the plugin's own feature, not the DEBUG override. The full
results table, what changed for the person and the bot, and the known gaps are AGENT-BROWSER.md §18.

### What changed in O4

| Piece | Where | Notes |
|---|---|---|
| Default on | core `AgentSession` | `agent_offscreen` absent = on; the debug switch (`op=offscreen on=0`) stores `"0"` and brings back phases 1–8 for comparison. JVM: `OffscreenTargetTest.offscreenIsOnByDefaultAndTheSwitchTurnsItOff`; the phases 1–8 tests set the switch off explicitly (`Fakes.Device`), the offscreen tests on |
| Request card placement (lead's decision) | tg `RelayAgentPresence.refreshRequest`/`dockAtBottom`, `RelayAgentUi` bar placement, lib `RequestCard` | no `index` (or an index not in the observation): **docked at the bottom** of the watched page, 8 dp above the agent bar (the bar follows the keyboard and the navigation bar, so the card does too); with an `index`: on the side away from the ring (ring in the top half → bottom, bottom half or revealed from out of view → top). While docked at the bottom the page's WebView ends 8 dp above the card (a bottom margin, the mechanism the bar already used for the keyboard), so the card covers none of the page and a focused field scrolls into view above it. The chevron folds it to one line (pointing down to fold at the bottom); debug `requestCard.docked`, `collapsed` |
| Renderer recovery ladder (lead's addition) | lib `page/RendererRecovery`, tg `RelayBrowserHost.closePage`, `RelayAppScreen` | below |
| The person's stopped pages | lib `ui/PageStoppedView`, tg `RelayPageStopped`, one `// Relay` line in BWVC `onRenderProcessGone` | below |
| `no_browser` names the person's page | core `AgentSession.noBrowserDetail` (§4.1 rule 5, not built in O1) | "no page of yours is open; the person's own browser shows <url> (it is theirs, not yours): open that address in your own page, or read it with page_text" |
| The hand-over ring (bug) | core `Executor` | `hand_over` with an `index` ringed the element and the command's common end cleared it in the same turn: the person never saw it (O2's harness looked for it with a selector that matched nothing and did not assert). Now kept while the person has the page, cleared at the start of the bot's next command; `HandOverWireTest.messageAndIndexReachTheCardAndTheRing` fails without the fix; `--o2` and `--card-placement` check `#__gep_overlay .__gep_ring` |
| Permission card | tg `RelayAgentUi.askConsentCard` | its More has the sheet's touch-and-hold hint again ("Touch and hold Allow to always allow this bot."): the card had dropped it |
| Debug | `RelayAgentDebug`, `RelayAgentUi`, `RelayAgentPresence` | no `barRects` while the bar's page is staged (they were in the 1 px holder: a "real tap" there landed on the chat); `trust` reads the staged page; `composer` finds the tablet's right-pane chat; card `more`; `rendererRecovery`, `pageStopped`, `op=recovery grace= terminate=` (experiments), `op=page-stopped-reload-all` (cleanup) |

### The shared renderer: the ladder

Every WebView of one profile shares one renderer process (§9.5): the agent's page that spins in a loop stalls the
person's pages and the other agent pages, and terminating that renderer kills them all. Bot apps and widgets live in
the apps' profile (MULTI_PROFILE), with their own renderer. When a page fails the watchdog (no answer within its
foreground budget) **and** a trivial evaluation within 1 s (the second signal, §8.2), `page_frozen` runs this ladder
(`RendererRecovery.recover`, off the main thread, ≤ ~4.5 s):

1. **stop**: `stopLoading()` on the frozen page;
2. **close**: the frozen page closes and its WebView is destroyed (an agent page: its stage entry; offscreen off: the
   browser it drove);
3. **settle** 1 s: when the frozen page was the renderer's only page the system ends the renderer by itself
   (measured: ActivityManager "Killing … sandboxed_process0 … isolated not needed" as soon as no WebView holds it);
4. **probe**: a fresh blank WebView of the same profile, attached on the stage (a WebView never attached starts no
   renderer: measured), must answer `1+1` within 3 s. An answer means the renderer serves pages again: stop here, no
   terminate. (A probe that dies under it is made again, up to 4 times.)
5. **terminate**, the last rung: only when the probe got no answer, and only with Relay in front (review Important 5:
   in the background nothing is terminated; the page is closed and the holds go). Terminated through the probe's own
   `WebViewRenderProcess` (the stuck one).

After a terminate: every person's browser page that shared it (shown, or minimized in the tab strip, which is not told
while detached: swept 0.5 s later) keeps its place and shows **"This page stopped"** with the reason ("Relay ended its
web process to recover from an agent's page that stopped responding."), its address and **Reload**; the dead WebView is
destroyed and a blank live one takes its place (so Telegram's browser code keeps a view), Reload loads the address in
it. The same view replaces Telegram's "Chrome crashed" alert for any renderer death of a person's page. Agent pages are
closed by the session (`page_frozen`). Apps and widgets reload themselves in a new WebView (`AppWebPage.replaceWebView`,
phase 4/7), and an app page that freezes gets the same ladder in its own profile.

Measured on emulator-5554 (WebView 124), `--renderer`: **A** (the bot's page alone): `page_frozen`, the ladder
"stop → close → settle → probe answered in 265–290 ms" (1.3 s in all), **no terminate**, the next `open` works. **B** (the person has a
browser shown and one minimized): probe without an answer for 3 s → terminate (the ladder took 4.0 s); the shown page shows "This page
stopped" at once, the minimized one when opened from the tab strip; a real tap on Reload loads each again (a new load,
the same address). `--eval`'s stuck page with the person's minimized page kept: the same as B, then Reload.

**Trade-off (why not a separate profile for the agent).** Putting the agent's pages in their own WebView profile
(as bot apps are) would give them their own renderer: a stuck agent page could be terminated without touching the
person's pages. But a profile has its own cookies, storage and HTTP auth: the agent would no longer see the person's
sign-ins (the owner wants the agent to work on the sites the person is signed in to; iOS shares one website data
store for the same reason), and a hand-over sign-in would land in the agent's profile only. So the agent shares the
person's profile and renderer, and terminate is a last resort that leaves the person's pages one tap from coming back.
Revisit only if WebView gains a per-page renderer within one profile (Chromium's site isolation is off in WebView on
these devices).

### Results

See AGENT-BROWSER.md §18.2 (one APK, every suite, durations, commands) and §18.3 (API 36).

### Known gaps after O4

- The emulator's keyboard is Gboard's floating toolbar (a hardware keyboard is attached): the IME insets are small, so
  "card and bar above the keyboard" was measured with that toolbar only; the full on-screen keyboard is step 7 of the
  real-phone checklist.
- The ladder's terminate still ends the person's pages (they come back by Reload, their back history is gone).
- Telegram's in-app heads-up for a bot post covers the top of the screen for a few seconds, also over a top-docked card
  (harness waits it out before screenshots).

## iOS review probes (2026-12-03, branch `relay-ab-probe`)

An independent review of the **iOS** offscreen mode found eight bug classes. Each was probed here on emulator-5554
(API 35, WebView 124, 750x1536, bob, mmdev plugin 0.8.3, offscreen on) with a scripted bot and the person's real taps,
swipes and keys: `Tools/relay-agent-review-probes.py` (new; page `Tools/relay-agent-testpage/review.html`, which pings
its server every 500 ms, so a page that keeps running is seen from the host even when nothing can ask it). "Before" is
`relay-ab-camp2` at `3ac820efc` plus debug ops only; "after" is `b040e0351`. Screenshots and per-item checks:
session scratchpad `report-shots/android/offscreen-probes/` (`before/` holds the first run, `index.json` the captions).

| # | Probe | Before | Fix (commit `b040e0351`) or why none is needed | After |
|---|---|---|---|---|
| 1 File chooser | the bot's synthetic click on a button whose handler calls `f.click()`; the same with a native tap (user activation); the bot's click on the `<input type=file>` itself; the person's real tap on the watched page and on their own browser | 6/6: synthetic: no activation, no chooser; native: `onShowFileChooser` refused (`filePathCallback.onReceiveValue(null)`), `dialogs: ["file picker cancelled …"]`, nothing over the chat; the input itself: never a native tap on a staged picker (`lastInput` synthetic); watched and the person's own browser: Android's picker opens (Back returned to Relay) | none needed (§3.6 row, O1's `tapInfo.picker`) | 6/6 (before 6/6) |
| 2 Leaked pages | a staged stack (page + popup, both pinging), then each end: the bot's `close`, Stop from the pill's menu, Stop in the notification (real taps), Stop and Forget, the idle close (`op=idle-close s=12`), offscreen off, a renderer crash, Stop on the bar of the watched popup | **bug**: every end closed only the session's page (the popup); its opener stayed on the stage pinging (8 / 4 s) and the bot's next `snapshot` ran on it (the "closed" page came back as the agent page). Stop on a watched stack left the opener as a ghost agent entry that the next command took up. Only the crash case was clean | `RelayAgentStage.closeStack` (the bot's close, a frozen page, the idle close) and `release` (Stop, Forget, offscreen off, the session's end) end the **whole stack**, popups first; a watched page goes to the person, a staged one closes; a destroyed opener takes its popups along; `stageAgain` never re-stages a page closed or released in transit | 37/37 (before 18/37): no pings after any end, the holder empty (no orphan view), the next command `no_browser` |
| 3 Command mid-unwatch | `op=unwatch-hold ms=2500` keeps the page in transit; `snapshot`, `type`, `screenshot`, `click` sent during it; then Stop during a transit | commands ran at once on the page being moved (no `no_browser`, same page, the screenshot drew the page); **bug**: Stop during the transit left the page's view in the holder with no entry, still pinging (6 / 3 s) | `AgentHost.Screens.inTransit` + `AgentSession.settle()`: a command waits for the placement (≤ `Timing.transitWaitMs` 3 s) and runs on the same page; JVM `OffscreenTargetTest.aCommandDuringTheUnwatchWaitsForThePageToSettle` (fails without it); Stop or close in transit closes the page (#2's guard) | 9/9 (before 6/9): the first command answered after the transit (3.3 s), same load, staged at the end; Stop in transit: nothing left |
| 4 Keep-awake after Stop | a `wait 20 s` command running, then Stop from the pill, the notification, the bar (watched) and the debug remote; the app's effective holds polled every 0.3 s and Android's own (`dumpsys power` "Wake Locks", `dumpsys activity services`); then a recoverable error and a crash | released at once in every case (0.06–0.10 s after the tap: screen flag, wake lock, service, forceVisible), Android agrees, the running `wait` ended early ("the person stopped you"), nothing re-acquired at its result; a crash releases too (the first run's four "Android agrees" FAILs were the probe reading the dump's ACQ/REL history, fixed in the probe). **Bug on the side**: the stopped `wait` answered "The window closed itself (a popup that finished); the page that opened it is on top now." | holds: none needed: `stopAgent` ends the run before anything else (`awake.end(…, "stop")`); `finish` releases on `page_frozen`, `page_crashed`, `no_browser` with no page and `denied`. A recoverable error (`index` not in view) keeps the run: the bot carries on, and the 180 s gap ends it otherwise. A chat `/stop` that only cancels the bot's command looks to the device like the bot thinking: the gap (180 s) applies there, by design. The outcome text: `Executor.closedItself` asks `interruption()` first ("… The page is closed now (the person stopped you).", `page_closed`), commit `630088239`, JVM `OffscreenTargetTest.stopDuringACommandIsNotAPopupClosingItself` (fails without it) | 26/26 |
| 5 Crashes | the person has a page shown and one minimized; the staged page's renderer is ended three times (`op=renderer-kill`, a crash, not the ladder), each after a new `open`; loads counted on the server for 20 s; Reload by real taps; a watched agent page's renderer ended | staged pages: closed, `dialogs: "the page crashed …"`, **no reload** (3 opens = 3 loads, none after); **bugs**: (a) after the second crash the person's "This page stopped" had no address (the blank WebView put in its place died too and overwrote it), so Reload did nothing; (b) a watched agent page got Telegram's "Aw, Snap! … consider updating Android WebView" alert, which stayed and later blocked a card's Allow | (a) `RelayPageStopped.onRenderGone` keeps the shown view's address; (b) `headlessRenderGone` covers every agent page (staged or watched): closed quietly, the bot told, `agentCrashes` counted. Agent pages are never reloaded after a crash, so there is no loop to cap (the bot's next `open` is the only new load). The ladder (`--renderer`) re-run below | 11/11 (before 7/11) |
| 6 Card before any page | `open` with no page and the bot not always allowed: a real swipe up on the permission card; Home; the shade; back to Relay; Allow by a real tap | the swipe keeps the card (there is no pill to put it behind: `putAway` needs the pill), back in Relay the card is there; **bug**: in the background nothing told the person (no service and no pill exist before the first page), so the command ran into its deadline unseen unless they came back by themselves | a permission card waiting while Relay pauses (or queued while paused) posts "<bot> wants to use your browser — It wants to open <host>. Open Relay to allow or not." (high channel, opens Relay with the card), cancelled when answered or back in front | 7/7: the notification shows (screenshot `p6-02-shade.png`); back in Relay, Allow by a real tap ran the command; the notification went. The tap on the notification itself was not automated (uiautomator dumps no shade text over the launcher on this image); Relay came back with `am start`, the same activity the notification's intent opens. Before: 5/7 |
| 7 Typing collisions | A: the page watched while the bot types 36 characters, the person taps the other field and sends keys (`adb shell input text`) four times meanwhile; B: Take over, the person types, the bot's `type`; C: staged, the person types in the DM's composer while the bot types into the page | A: the bot's field holds exactly its text, the person's keys reach no field (the agent's WebView is not focusable while a bot drives: Android gives it no keys); B: the person's text in their field, the bot's `type` answers `person_in_control`; C: page and composer each hold only their own text | none needed (§8 rules 1-3). C failed in the first run only because #5's leftover alert covered the chat | 4/4 (before 3/4, see C) |
| 8 Deny by default | review.html staged: at load (no gesture) an AudioContext tone and an `<audio autoplay>`; the bot's native clicks (user activation) on a tone, a sound, Vibrate, Fullscreen, Notify; location and camera on headless.html; watched, then unwatched | **bugs**: WebView starts a staged page's AudioContext without a gesture (`running`, an `AudioMix` wake lock with Relay's uid in `dumpsys power`), after a native tap media plays, nothing muted; `navigator.vibrate([400,100,400])` vibrated the phone (`dumpsys vibrator_manager`: two 400 ms steps from Relay). Fine: autoplay media paused, fullscreen rejected (no custom view), Notification unsupported in WebView, location and camera denied and told | agent pages are muted from creation and while staged (`WebViewCompat.setAudioMuted`, WebView 124 supports `MUTE_AUDIO`), audible while watched or once released to the person; `navigator.vibrate` is a no-op in every frame of an agent page (a document-start script; removed when the page becomes the person's) | 11/11: `audioMuted: muted` staged, `audible` watched, `muted` again after unwatch; no vibration recorded (before 6/10) |

New debug ops (probes only): `unwatch-hold ms=`, `idle-close s=`, `renderer-kill which=agent|top|minimized`; `stage`
reports `audioMuted`, `unwatching`, `holderOrphans`, `muteAudioSupported`; `state` `agentCrashes`; `keep-awake`
`agentWebViewsForced` (every live agent WebView still forced visible, staged or not).

### Re-runs (emulator-5554, the `b040e0351` APK unless noted)

`SMOKE` = `RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> Tools/relay-agent-browser-smoke.py --user
b4e4o4h1obfwtkep68bfxehb5w --channel gncnx4cobbfhzmfxaz9qbj46da --shots <dir>`. Logs, exit codes and durations:
`report-shots/android/offscreen-probes/suites/` (`runs.tsv`, `logs/`).

| Suite | Command | Result | s |
|---|---|---|---|
| Offscreen **off**: smoke default | `SMOKE --offscreen-off` (the switch off for the run, back on after) | **13/13** | 10 |
| Offscreen off: `--extras` | `SMOKE --offscreen-off --extras` | **33/33** | 20 |
| Offscreen off: `--popups` | `SMOKE --offscreen-off --popups` | **76/76** | 80 |
| Offscreen off: `--eval --all-sites` | `SMOKE --offscreen-off --eval --all-sites` (the bot not always allowed at the start: checked) | **22/22** | 39 |
| Smoke default | `SMOKE` | **14/14** + the person's page untouched | 26 |
| `--offscreen --o2` | `SMOKE --offscreen --o2` | **27/27** + untouched | 63 |
| `--renderer` | `SMOKE --renderer` | **17/17** (A: no terminate; B: terminate, both of the person's pages "This page stopped", Reload by real taps) | 63 |
| `--background` | `SMOKE --background` | **9/9** + untouched | 66 |
| `--popups` (the stacks this branch changed) | `SMOKE --popups` | **72/72** | 82 |
| `--permissions` (Stop, Stop and Forget by real taps) | `SMOKE --permissions` | **20/20** | 69 |
| Headless page | `Tools/relay-agent-offscreen.py headless --user … --channel … --dm gncnx4cobbfhzmfxaz9qbj46da --page http://127.0.0.1:8899/offscreen.html --shots <dir>` | **47/47** | 55 |
| `--keep-awake`, the ends part | `Tools/relay-agent-presence.py keep-awake --serial emulator-5554 --dm … --parts ends --shots <dir>` | **32/34**: the same two "Don't keep activities" checks as in §18.2 (written with `settings put` alone it does not reach the activity manager; the suite wrote `always_finish_activities` and put it back to 0); Stop, close, gap, deadline, process kill, task removed all release | 217 |
| JVM + library gate | `Tools/relay-agent-check.sh` (final code) | pass: no Telegram references, **234 tests, 0 failed** (2 new), library assembles, lint (NewApi fatal) clean | 81 |
| **Final APK** (`630088239`): the eight probes | `RELAY_BROWSER_MM_TOKEN_FILE=… Tools/relay-agent-review-probes.py --user … --channel … --shots <dir>` | **111/111** (1: 6, 2: 37, 3: 9, 4: 26, 5: 11, 6: 7, 7: 4, 8: 11); the stopped `wait` now reads "… then the person stopped you The page is closed now (the person stopped you)." | ~1500 |
| Final APK: smoke default | `SMOKE` | **14/14** + untouched | 25 |
| Final APK: `--popups` | `SMOKE --popups` | **72/72** | 84 |

Known after the probes: the notification's own tap (#6) was not automated on this image; a page can still find a
pristine `vibrate` in an `about:blank` iframe it writes itself if WebView does not run document-start scripts there
(not measured); vibration is denied on a watched agent page too (the bot's page never vibrates, even watched).


## Independent review: findings and fixes (2026-12-03, branch `relay-ab-fix`)

An independent review of the offscreen build (`relay-ab-probe` at `81eb01645`) found one blocking, three important, eight minor
items and three from a sub-review, with its own probes (A–E). Each finding below: what it was, the fix, the evidence (the reviewer's
probe failing on the base APK and passing on the fixed one, or a JVM test / probe for the minor items). Device:
emulator-5554 (API 35, WebView 124, 750x1536, bob, mmdev plugin 0.8.3, offscreen on). Code: `7139ed818`, `87b5e3972`
(a destroyed browser's stopped views); probes and pages: `c482d7448`. The reviewer's probes are now regression probes
in `Tools/relay-agent-review-fixes.py` (its pages copied to `Tools/relay-agent-testpage/review-*.html`, served by
`serve.py` on 8890), with probes for the minor items. Logs and screenshots: session scratchpad
`report-shots/android/offscreen-review-fixes/` (`before/`, `after/`, `suites/`, `index.json`).

| Finding | Before (base APK `81eb01645`) | Fix | After |
|---|---|---|---|
| **Blocking 1** — a staged page raises Android's share sheet over the person's chat: `TelegramWebviewProxy.resolveShare` is on every browser page, gated only by "a touch on this WebView in the last 10 s", and the agent's own native tap stamps that window (`MyWebView.onTouchEvent`); `isAttachedToWindow()` is true on the stage | reviewer probe B 5/7: type then click Share, and the page sharing by itself 1.5 s after the bot's typing, both put `ChooserActivityLauncher` over the DM (`before/probe-b.txt`, shots `B-2-click.png`, `B-3-after-type.png`) | `RelayAgentHooks.agentBridgeDenied(webView)`: an agent's page the person does not have (staged; watched while the bot holds it; closing, its entry gone) — the person has it only while watched with their focus (Take over, a hand-over) or once released. Then: `resolveShare` answers `"security"` first and the bot is told (`dialogs: "share sheet refused …"`); `onWebEventReceived` (the bridge's `postEvent`) passes only the page's own sheet events (`actionBarColor`, `navigationBarColor`, `allowScroll`, `siteName`) and refuses the rest, `oauth_request` included (Telegram's sign-in sheet, alerts and a server request); `onTouchEvent` never stamps `lastClickMs` (nor lifts the media gesture requirement) for such a page. The audit of `TelegramWebviewProxy`: it has only `postEvent` and `resolveShare` (the file write and the activity are in `resolveShare`). `headless.html` has Share and Sign in with Telegram rows (and `?share-after-type=1`) | reviewer probe B 7/7 (`after/probe-b.txt`); `fixes share` 10/10: the four agent cases (bot's click alone, type+click, the page by itself after typing, **watched** while the bot holds it) answer `security` with no chooser and the bot told; control: the person's own browser, their real tap on Share opens the share sheet (`share-person.png`); `headless` rows below |
| **Important 2** — a page that freezes while Relay is in the background leaves the person's pages dead with no "This page stopped": `closeBrowser` passed `terminate = frozen && foreground`, so in the background the host closed the page without the ladder; the spinning shared renderer stayed, nothing remembered it | reviewer probe A 16/19: back in front the person's minimized page did not run (0 pings / 5 s), did not answer `1+1`, no "This page stopped" (`before/probe-a.txt`) | the host gets the real `frozen` (`page.close(frozen)`); `RendererRecovery.recover(…, Gate, …)` asks "Relay in front?" **right before** the terminate (and again on the main thread), so in the background the ladder runs stop → close → settle → probe and stops there with `Report.stuckLeft`; `RelayBrowserHost` remembers it and `RelayAgentCoordinator.onForeground` runs probe → terminate → `markDeadPagesStopped` (`recoverLeftStuck`); `closeNow` gets the real `frozen` (a watched frozen page closes, never released to the person). Debug state `rendererLeftStuck`. JVM: `BackgroundClaimTest.aFrozenPageInTheBackgroundIsClosedAsFrozen` (the host is told) | reviewer probe A 17/19: its "the person's page is told (This page stopped)" now passes, `1+1` answers; the two FAILs are expectations of the old code: "no ladder ran in the background (as the code says)" (the ladder now runs up to the probe there; its steps end "terminate: not done (Relay is in the background …)") and "the person's page runs again after they open it" (after the terminate it is told and comes back by Reload, which the probe does not tap); `fixes bgfreeze` 18/18: in the background no terminate (`stuckLeft`), in front the left renderer probed and terminated, the person's page shows "This page stopped — Relay ended its web process …" (`bgfreeze-01-person-page.png`), Reload by a real tap brings it back (pings), `1+1` answers, a new page runs |
| **Important 3** — ownership under a popup: `isBotDriving` owned only the session's page (the popup); the staged opener's OAuth callback (`?code=`) was the person's visit: browsing context `driver: person`, Telegram's BrowserHistory +1 (and it would go out in `relay_context`) | reviewer probe D 4/6 (`before/probe-d.txt`): `driver: person`, BrowserHistory 8 → 9 | `RelayAgentStage.botOwnsStack(c, viewer)`: the session's page and every entry of `stackOf(rootOf(e))` are the bot's while the person does not have the page; used by `RelayAgentHooks.botOwnsPage` (Telegram's history at both BWVC sites) and `RelayBrowsing.pageChanged` (the browsing context) | reviewer probe D 6/6 (run after the debug `clear-history`: the base APK's earlier runs had recorded those callbacks as the person's); `fixes popup` 6/6: `driver: bot`, `bot: Agent Browser`, BrowserHistory 17 → 17 |
| **Important 4** — "This page stopped" went only with its own Reload: the person typing another address left it over the new page, and Reload loaded the old address; `SHOWN` mapped the container to its child view, whose parent reference kept the key alive | `fixes stopped` (base APK): after typing another address in the address bar (real taps and keys) the new page ran under the overlay, which still offered the old address (`before/fixes-minor-before.txt`, the manual screenshot `before/f-typed.png`); after closing the browser the stopped views stayed registered | `RelayPageStopped`: the view is found as the container's child, the registry is a `WeakHashMap<PageStoppedView, Boolean>`; `RelayAgentHooks.onPageNavigates` (the three `MyWebView.loadUrl` overloads and `onPageStarted`, not for `about:`/`data:`) and `onContainerDestroyed` (`destroyWebView`) and `stoppedViewsGone` (the browser's destroy, whose WebViews die through `CachedWeb.destroy`) remove view and entry. A released agent page (now the person's) also gets "This page stopped" (`isPersonsPage`) | `fixes stopped` 6/6: typed address loads and runs, overlay gone, `dismissCount` 1, nothing registered; stopped again, the browser closed: no view, `registered: 0` |
| Minor — put-away card hidden while watching (`refresh()` brought a put-away card back only in `pillTapped()`) | reviewer probe E: 1 failed (watched: no card, badge 1) | `RelayAgentPresence.refresh()`: when the pill is hidden, put-away cards go back to the queue (newest first) and one shows | reviewer probe E: its finding check passes (the card is on screen while watched); its next check, "after unwatch the pill is back with its badge" (badge 0), now fails by design: the card is not put away any more but on screen, and the pill's tap still brings it (the probe's last check passes); `fixes putaway` 5/5 (answered by a real tap on the card shown over the watched page) |
| Minor — gates fail open after the entry is removed (close removes the entry; the destroy waits up to 2.5 s) | reviewer probe C passed on the base APK too (11/11: the window was not hit in practice) | `RelayAgentWebView.setPersonsPage()` (set by `releaseOne`); `headless()`, `isAgentPage()`, `headlessRenderGone()` and the bridge gate treat an agent WebView that was never released as an agent page even without its entry: `headless` true, a closing page's `window.open` opens nothing | reviewer probe C 11/11; `fixes late` 9/9 |
| Minor — activity leak: the layer was dropped without cancelling `EdgeGlow`'s and `AgentPill`'s infinite animators | code (an infinite `ValueAnimator` is held by the animation handler; its listener holds the view and the activity) | `PresenceLayer.release()` (glow off, pill pulse stopped) on `activityDestroyed` and when a new layer replaces the old; both views also stop their animator in `onDetachedFromWindow` (the pill restarts its pulse on attach in attention) | not measured on the device (recreating the activity needs "Don't keep activities", which this run must not touch); `relay-agent-check.sh` (lint) clean |
| Minor — the bot's name not cleaned in notifications (cards and pill clean it) | `fixes notify` (base APK): the code-card notification's title was `Ge‮petto​ wants to run code …` | `RelayAgentNotifications`: bot names `AgentText.clean(…, 60)` ("Agent" when empty), messages `AgentText.clean`, hosts capped, in every notification (service, needs-you, paused, stopped, code, consent, heads-up) | `fixes notify` 2/2: `Gepetto wants to run code on 127.0.0.1:8890` |
| Minor — the ladder decided "Relay in front" ~4 s before the terminate | code | the `Gate` above, asked after the probe and again on the main thread right before `terminate()` | `fixes bgfreeze` (the background run stops at the gate: "terminate: not done (Relay is in the background …)") |
| Minor — focusable while staged for a hand-over (`startHandOver` → `personFocus(true)` on a staged page) | `fixes focus` (base APK): hand_over while staged → `focusable: true`, `personFocus: true`; staged again during the hand-over: still focusable | `RelayAgentStage.personFocus` records `Entry.personWants` and applies the focus only to a watched page; `watch` applies it, `stageAgain` always clears it (§8 rule 1). The `ime-handover` mode now checks this | `fixes focus` 5/5; `ime-handover` below |
| Minor — a second bot's `denied` ended the first bot's keep-awake run | JVM `IndependentReviewTest.aSecondBotsDenialKeepsTheFirstBotsRun` fails on the base session code (`expected WORKING but was IDLE`, `before/jvm-independent-review-before.txt`) | `KeepAwake.endIfBot`: a `denied` ends the run only when it is that bot's | passes |
| Minor — the keep-awake gap check shared the single-thread hand-over lane with the hand-over end POSTs (20 s each, retried) | JVM `…theGapIsNotLateBehindASlowHandOverEndPost` fails on the base code (the run ended only after the 6 s POST) | its own `awakeTimer` (single-thread scheduled executor), shut down with the session | passes (IDLE within the 0.8 s gap) |
| Sub-review — the file-picker guard only while staged (B5: never native-tap pickers) | verified: `fixes picker` (base APK), a watched agent page in the native mode: the bot's clicks on a select, a date input and a file input were **native**, and the file input opened Android's DocumentsUI picker in front of the person; JVM `…neverANativeTapOnAPickerOfAWatchedAgentPage` fails on the base code | `Executor.tap`: pickers never get a native tap on an agent's page (`isAgentPage()`), staged or watched; the person's own browser (offscreen off) unchanged | `fixes picker` 4/4 (synthetic, nothing in front); JVM passes |
| Sub-review — swipe-back and the action bar's back arrow close a watched bot-driven page instead of unwatching | verified: (a) the **browser's own swipe-back** (from inside the page, x 150 → 720) ended in `sheet.release(); destroy()`, past `Sheet.dismiss` and its hook: the page closed, the next command `no_browser` (`before/fixes-swipe-arrow-before.txt`); the system Back gesture from the screen edge already unwatched. (b) The action bar's left button on a watched agent page is always the **✕** (screenshots `before/fixes/arrow-00-watched.png`, also with a back history): it closes the agent's page, as §5.4's table says and the O2 suite checks ("(3) ✕ closes the page") — by design, not changed; §5.4's routing paragraph, which said the action bar's back sets `relayBackDismiss`, was wrong and is corrected | (a) `ArticleViewer`'s swipe-back end: `RelayAgentHooks.onAgentSwipeBack` unwatches a watched agent page (Back at the first page) instead of destroying it; `watch`/`stageAgain` reset the sheet's back progress | (a) `fixes swipe` 4/4: staged again, the next `snapshot` on the same page |
| Sub-review — a deferred HTTP sign-in overwritten without cancelling the previous handler | verified by reading: `DEFERRED.put` replaced the older `Prompt`, whose `HttpAuthHandler` was never answered | `RelayHttpAuth.onRequest`: the older deferred prompt is cancelled first (before the new one is pending); debug `httpAuthDeferredReplaced` | `fixes httpauth` 3/3: the second challenge replaced the first (`replaced: 1`), one dialog when watched |

### Re-runs (emulator-5554, the fixed APK)

`SMOKE` = `RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> Tools/relay-agent-browser-smoke.py --user
b4e4o4h1obfwtkep68bfxehb5w --channel gncnx4cobbfhzmfxaz9qbj46da --shots <dir>`. Logs, exit codes and durations:
`report-shots/android/offscreen-review-fixes/suites/` (`runs.tsv`, `logs/`). The APK is `87b5e3972` (code) for every
row unless noted; the tools are `c482d7448`.

| Suite | Command | Result | s |
|---|---|---|---|
| JVM + library gate | `Tools/relay-agent-check.sh` | pass: no Telegram references, **237 tests, 0 failed** (3 new: `IndependentReviewTest`), library assembles, lint (NewApi fatal) clean | — |
| Smoke default | `SMOKE` | **14/14** | 27 |
| `--offscreen --o2` | `SMOKE --offscreen --o2` | **27/27** (its check (3) "✕ closes the page" included) | 66 |
| `--renderer` | `SMOKE --renderer` | **17/17** | 65 |
| `--background` | `SMOKE --background` | **9/9** | 67 |
| `--popups` | `SMOKE --popups` | **72/72** | 83 |
| `--permissions` | `SMOKE --permissions` | **20/20** | 71 |
| `--context` (real model) | `SMOKE --context --person-token-file <bob's token file>` | **37/37** | 253 |
| Headless page (with the new share / oauth rows) | `Tools/relay-agent-offscreen.py headless --user … --channel … --dm … --page http://127.0.0.1:8890/offscreen.html --shots <dir>` | **53/53** (47 + 6 new: share after the agent's native tap → `security`, oauth_request refused, the page sharing by itself after typing → `security`, nothing over the chat each time) | 64 |
| Hand-over IME | `Tools/relay-agent-offscreen.py ime-handover …` (same args) | **12/12** (staged: not focusable, `personWants`; watched: focusable; typed; Done) | 19 |
| `--keep-awake --parts ends` | `Tools/relay-agent-presence.py keep-awake --serial emulator-5554 --dm … --parts ends --only <every case but dont-keep-activities> --shots <dir>` | **31/31** | 200 |
| Offscreen **off**: smoke | `SMOKE --offscreen-off` | **13/13** | 10 |
| Offscreen off: `--extras` | `SMOKE --offscreen-off --extras` | **33/33** | 27 |
| The iOS review's eight probes | `Tools/relay-agent-review-probes.py --user … --channel … --shots <dir>` | **111/111** (1: 6, 2: 37, 3: 9, 4: 26, 5: 11, 6: 7, 7: 4, 8: 11) | 535 |
| Review fixes (all items) | `Tools/relay-agent-review-fixes.py --user … --channel … --shots <dir>` | full run (11 items, APK `7139ed818`) **70/72**: the two FAILs were the share probe reading the bot's dialogs only from `status` (they come in the click's own result; probe fixed) and the stopped views of a destroyed browser still registered (fixed in `87b5e3972`); `share,stopped` re-run on the final APK **16/16** | ~1500 |
| The reviewer's own probes, unchanged | `indep-review/probe_*.py` (reading `ab-probe`'s Tools) | B **7/7**, C **11/11**, D **6/6**, A 17/19 and E 1 failed: expectations of the old behaviour (see the table above) | — |

Settings: the run changed none of Android's settings by hand; the keep-awake suite's Battery Saver case writes
`low_power` and puts it back; its "Don't keep activities" case was **not** run (it writes `always_finish_activities`).
`settings-before.txt` and `settings-after.txt` in `logs/` match.

Not fixed or not measured: the animator leak is fixed in code but not measured on the device (see above); the action
bar's ✕ on a watched agent page closes it by design (§5.4).

## Single-page assumptions (for parallel tasks)

**Done:** parallel tasks are built on branch `relay-agent-tasks`; every place below is now per task. What was built,
the measurements (N = 3) and the tests: [AGENT-TASKS.md](AGENT-TASKS.md).

Where the build assumes one agent page, one queue, one hold or one card per account (line numbers at `630088239`), and
what keying it per `task` would take. Nothing here is refactored yet.

| Place | Assumption | Per task |
|---|---|---|
| `AgentSession.java:159` `browser`, `:158` `activeBot`, `:177` `agentHost`, `:193` `barShown`, `:156` `codeLine` | the session acts on one page for one bot | a `Task {page, bot, host, bar}` map keyed by `task`; the executor gets the task's page |
| `AgentSession.java:140` `queue`, `:141` `running`, `:142` `executing` | one FIFO and one running command per account (`runNext`) | a queue and a runner per task, a cap of 3-4 live tasks; `idleCheck`/`awakeTick` "busy" become per task |
| `AgentSession.java:166` `handOverId`, `:183` `takenOverSince`, `:178` `requestCard` | one hand-over / take-over per account; `personHasPage()` blocks every command | per task: only the handed-over task answers `person_in_control` |
| `AgentSession.java:165` `consentPrompt`, `:152` `evalPrompt`, `:148` `allowedBots` | one card of each kind waiting; permission per bot, not per task | prompts keyed by task (the card names the task's host); permission can stay per bot |
| `AgentSession.java:132` `pageDialogs`, `:128` `ownedPage`, `:112` `drivingPage` | the `dialogs` one-shot list and ownership are the account's | key by the page that produced them (`noteDialog` already knows its entry) |
| `AgentSession.java:271` `idleCheck`, `:1418` `offscreenTarget`, `:1443` `settle` | idle close, target and transit wait look at the one `browser` | loop over the tasks' pages; `settle` already takes a page |
| `KeepAwake.java:145` `runs` (one `Run` per account), `:446` `computeHolds` (one notification's bot/host) | one run per account; the service notification names one bot and host | `Run` per task, holds = any task WORKING; the notification lists the tasks ("2 tasks browsing") |
| `RelayAgentStage.java:135` `root(account)`, `:117` `open` (reuses the account's root), `:83` `top(account)`, `:474` `inTransit(account)`, `:479` `forceVisible(account, …)` | one root page (and its popup stack) per account | an `Entry.task` field; `root/top/open` by task; stacks are already handled as units (`rootOf`/`stackOf`, this branch) |
| `RelayBrowserHost.java:657` `agentPage()` / `AgentHost.java:77` | "the account's agent page" | `agentPage(task)` |
| `RelayAgentPresence.java:53` `AccountState` (one presence per account), `:82` `shownCard`, `:80` `QUEUE`, `:81` `PUT_AWAY`, `:83` `requestView` | one pill, one shown card (queue is global), one request card | a pill per task (or one pill with a count and a list), cards tagged by task (the queue already serializes them) |
| `RelayAgentNotifications.java:29` `ID_SERVICE`, `:33` `ID_EVAL`, `:35` `ID_CONSENT` | fixed ids: one notification of each kind | ids derived from the task (the service notification stays one, summarizing) |
| `RelayAgentWatch.java:21` `pendingAccount` | one pending notification-tap watch | carry the task in the intent extra |
| `RelayAgentUi.java:50` `currentBar` | one bar (on the watched page) | fine while only one page can be watched at a time |
| `RelayAgentAwake.java:45` `wakeLock`, `RelayAgentService.java:145` `feed` | one wake lock and one service for the process | fine (process-wide), fed with the union of the tasks' holds |

## Real-phone checklist (O4, for the owner)

What the emulator cannot tell (§10.5 and the review's "real phone only"), as steps of a few minutes each on your phone
with the O4 build. Setup once: the debug build installed and signed in; notifications allowed for Relay; in Relay's DM
with the browser bot. **A long task** below means sending the bot: *"Open en.wikipedia.org/wiki/Special:Random, then
open 15 more random articles one after another and tell me each title at the end."* (it keeps issuing commands for
3–6 minutes; any task that keeps the bot busy works). If something looks wrong, a screenshot plus the time is enough;
the debug state (`adb shell am broadcast -a org.relaychat.DEBUG_AGENT -p org.relaychat.android.debug --es op state`)
has the rest.

Where §10.5 and the review's real-phone items are: OEM battery managers → 5; real Doze timing and CPU suspend over a
long run → 2, 3, 5; a secure keyguard with the screen off (renderer, `FLAG_KEEP_SCREEN_ON`) → 3; heads-up and
lock-screen "needs you", heads-up over the keyguard → 6; the haptic → 6; thermal and battery cost → 9; GPU and memory of
a window-sized hidden WebView with apps and `relay.browse` pages → 10; `forceVisible` and the 60 s hidden grace on the
phone's WebView → 2, 4, 11; API 36 FGS start rules → 12; autofill and touch sounds → 8; O4's request card on a real
keyboard → 7.

1. **The pill and the cards (2 min).** Send a long task. Look for: the permission card appears under the status bar
   (not a sheet), your keyboard stays up if you were typing; Allow by a tap (touch and hold Allow offers Always Allow).
   Then the pill floats on the right edge with a thumbnail, "<bot> · <host>" and a blue dot; you can keep chatting,
   switch tabs, scroll the chat list; nothing of the web page shows unless you tap the pill. Tap it: the page opens
   live with the bar; ⌄ or a swipe down puts it away again and the bot goes on.
2. **Screen lock, no PIN (3 min).** Send a long task, then press the power button. Wait 2 minutes, unlock. Look for:
   the task kept going while locked (the bot's answer arrives or the pill shows later pages); the ongoing notification
   "<bot> is browsing <host>" with Stop was there in the shade.
3. **Screen lock with your PIN / fingerprint (secure keyguard) (3 min).** Same as 2 with your usual lock, screen off
   for 2 minutes. Look for: the same as 2 (the hidden page keeps running behind a secure keyguard). While the task
   runs with Relay in front and the screen on, the screen must not dim or turn off by itself (keep-awake); after the
   task ends it times out as usual.
4. **App switch (3 min).** Send a long task, then go to another app (a browser, a game) for 2 minutes. Look for: the
   task finishes in the background; the notification is there; coming back the pill shows "✓ <bot> finished" briefly.
5. **Your OEM's battery manager (5 min, once).** If your phone has one (Samsung "sleeping apps", Xiaomi autostart,
   Pixel adaptive battery): leave Relay at its default battery setting, send a long task, lock the phone, leave it on
   the table for 5 minutes. Look for: the task still finished, the notification did not vanish early. If it was
   killed: note the phone model and Android version.
6. **"Needs you" on the lock screen and as a heads-up (2 min).** Send: *"Open github.com/login and hand it over to me
   to sign in."* Lock the phone before the hand-over arrives. Look for: a "<bot> needs you" notification on the lock
   screen (content hidden as "An agent needs you" if your lock screen hides sensitive content); one haptic buzz when
   it starts while Relay is in front (the pill's ring pulses, a thin glow around the screen edges); with Relay in the
   background a heads-up banner. Tap it: after unlocking, the page opens with the bot's request card.
7. **The request card (2 min).** On the page from 6 (or any hand-over): the card sits at the bottom of the page above
   the bar, not over the top of the page; the page ends above the card (scroll to the bottom: the last line is not
   under the card). Tap a field: the keyboard comes up and the field stays visible above the card. The chevron folds
   the card to one line. Done ends the hand-over; I can't appears when the plugin sends it (0.8.3 does).
8. **Autofill and touch sounds (2 min).** With your password manager / Google autofill on and touch sounds on: send
   *"Open github.com/login and click the username field."* Look for: no autofill dropdown, "Save password?" or key
   click from the hidden page while you stay in the chat; when you take over and type yourself, autofill works as
   usual.
9. **Battery and heat (10 min, passive).** Send a long task twice in a row with the screen off. Look for: Settings →
   Battery shows Relay's use for those minutes (note the %); the phone is not noticeably warm. Note the drop.
10. **Memory and the shared renderer (3 min).** Open a long article in Relay's browser yourself and minimize it (the
    tab strip), open a bot app or two in the Apps tab, then send a long task. Look for: your minimized page and the
    apps still work after the task (no reload, no blank page). If one shows "This page stopped" with Reload: the
    agent's page got stuck and Relay ended the shared web process (last resort); Reload must bring the page back.
11. **WebView version (30 s).** Settings → Apps → Android System WebView → version (or `adb shell dumpsys package
    com.google.android.webview | grep versionName`). The hidden page's full speed was checked on WebView 124 and 133;
    another major version is worth one run of step 2.
12. **Android 16 (if your phone runs it) (2 min).** Send a long task, switch to another app right after you tap
    Allow, wait 1 minute. Look for: the task goes on (the service started while Relay was in front). If instead a
    notification says "<bot> paused: Relay is in the background…", note it: the start rules differ on your phone.
13. **The off switch, for comparison (1 min).** `adb shell am broadcast -a org.relaychat.DEBUG_AGENT -p
    org.relaychat.android.debug --es op offscreen --es on 0` brings back the old full-height browser for the bot;
    `--es on 1` (the default) puts offscreen back.
14. **Bot-message banners while you browse: help or annoy? (3 min, a question for you).** While the bot works, each
    of its messages in the DM (its status lines, its answer) posts a notification, and while you are outside that DM
    Android shows it as a heads-up banner over the top of the screen, also over Relay's browser and the page you watch
    (Telegram's in-app notifications, unchanged). In the emulator campaign they covered the browser's header for a few
    seconds per post. Send a long task, open a page of your own (or watch the bot's page through the pill) and stay
    there a minute. **Do the bot-message banners help (you see the bot's progress) or annoy (they cover the page)?**
    To compare, flip the switch: Settings → Notifications → In-app notifications → **Bot banners while
    browsing** (on by default = today's behaviour), or `adb shell am broadcast -a org.relaychat.DEBUG_AGENT -p
    org.relaychat.android.debug --es op bot-banners --es on 0` (`--es on 1` puts it back; without `on` it reports the
    state). Off: a bot's message arrives quietly (in the shade, no banner, no sound) only while a browser is in front of
    you in Relay; people's messages, and bot messages anywhere else, still show banners. Tell us which you prefer as
    the default.
