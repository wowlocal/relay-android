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
