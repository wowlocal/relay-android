# Relay for Android — Agent Browser offscreen (port plan)

Status: requirements and measurement plan (2026-12-02). The design follows the iOS doc `docs/relay-agent-offscreen.md`
(iOS repo, being written and reviewed); this file collects what the owner asked for Android and what is measured
already, so the port can start as soon as that design lands. `AGENT-BROWSER.md` is the spec of what is built.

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
