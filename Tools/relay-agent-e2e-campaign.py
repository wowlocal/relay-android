#!/usr/bin/env python3
"""Full integration campaign for Relay for Android's Agent Browser (docs/relay/AGENT-BROWSER.md §5, last item): a port of
iOS tools/relay-e2e-campaign.py (ios-device repo, docs/relay-agent-browser.md "End-to-end campaign"). The person's
requests are typed into a real Relay DM on the emulator with `adb shell input`, the real Hermes `relaybrowser` profile
and its model choose the tools, and Relay's WebView browser works on real public websites.

    RELAY_BROWSER_MM_URL=http://127.0.0.1:8065 RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> \\
    Tools/relay-agent-e2e-campaign.py [--serial emulator-5554] [--user <person id>] [--channel <DM id>] \\
        [--state-db <profile>/state.db] [--shots <dir>] [--only 1,2a,3]
    Tools/relay-agent-e2e-campaign.py --dry-run [--only …]     # steps and debug ops per scenario; touches nothing
    Tools/relay-agent-e2e-campaign.py --reanalyze <results.json>  # scenario 18's analysis on a saved run
    Tools/relay-agent-e2e-campaign.py --db-sessions 3           # the state.db reader on the last sessions (read-only)
    Tools/relay-agent-e2e-campaign.py --rest-check              # a harmless REST read as the bot (the DM's posts)

Environment of the runs (defaults of the options):
  person   bob, b4e4o4h1obfwtkep68bfxehb5w (signed in on the emulator; never on a second agent-capable client)
  DM       gncnx4cobbfhzmfxaz9qbj46da (bob ⇄ agent-browser)
  bot      agent-browser, wkknx6834ty1bbq367n5w99btr; token in RELAY_BROWSER_MM_TOKEN_FILE, default
           $RELAY_SCRATCH/mmdev-agent-browser.token
           (read, never printed)
  Hermes   ~/.hermes/profiles/relaybrowser/state.db, opened read-only (sqlite3 `file:…?mode=ro`); Hermes is never
           started, stopped or reloaded by this script
  device   emulator-5554 (API 35, `wm size 750x1536`), org.relaychat.android.debug (afatDebug: the debug remotes)
  mmdev    http://127.0.0.1:8065 (the device reaches it through `adb reverse tcp:8065 tcp:8065`, set at start)
  shots    $RELAY_SCRATCH/report-shots/android/campaign-offscreen/

Nothing here talks to the bot except through the person's composer: the script types each request into the DM's
composer (tap the composer, `input text`, tap Send; a "/" command that is unknown to the server is confirmed with
Relay's "Send as Message"), waits for the bot's turn to end (read-only from the profile's state.db: the user row by
`platform_message_id`, then the session's rows until the final assistant text has been quiet), and answers on the phone
what the person would answer, with real touches (`adb shell input tap`, touch and hold = `input swipe x y x y 800`):
the permission sheet, the code sheet, sign-ins on the site the bot handed over, Done, Take over and Give back. Relay's
own drawn views (the consent and code sheets, the touch-and-hold menu, the agent bar, the HTTP sign-in dialog's fields,
the composer and its Send, the Apps tab's tiles, the app capsule's ✕) carry no uiautomator labels: they are located
with the rects the debug remote reports (DEBUG_AGENT `state` / `ui` / `composer`, DEBUG_APPS `tiles` / `ui`) and
touched there, as the smoke modes do; Android dialogs with text ("Send as Message") are found with uiautomator; web
content is located and asserted through the debug remote's `js` op (getBoundingClientRect × the WebView's
`screen-rect`), never uiautomator.
The debug remote (`am broadcast -a org.relaychat.DEBUG_AGENT|DEBUG_APPS --es op … --es rid …`) is used only to read
the device's state, to navigate (DEBUG_OPEN_CHAT for the DM, the Apps tab), and for setup (forgetting the saved
permission, closing the browser, emptying saucedemo's cart with `js`); relaunching the app is `am force-stop` +
`am start`.

Each scenario records: what was asked, the bot's replies (posts), its tool trajectory with times (state.db), the
device's events (permission prompts, code sheets, hand-overs, the bar), automatic checks and screenshots (files
s<id>-*.png with index.json). Results are merged into <shots>/results.json, so scenarios can be rerun one at a time.
The grade (pass / partial / fail) is decided by reading the evidence; the checks are what a rerun compares. The
results.json and index.json formats are iOS's.

Scenarios (the campaign plan, as iOS): 1 saucedemo cheapest item + hand-over sign-in; 2a-2f the-internet (hovers,
dynamic loading, iframe editor, slider, dropdown, checkboxes); 3 Wikipedia research with sources; 4 Take over
mid-task; 5 browsing context (browsed by the person, minimized); 6a water tracker + two changes, 6b live dashboard
(relay.fetch), 6c relay.browse of a JavaScript-built page; 7 count links with JavaScript (eval: the code sheet, then
the site grant); 8a relaunch mid-task, 8b WebSocket reconnect mid-task, 8c /stop mid-task (bob minimizes the browser
to reach the chat); 9 Always Allow across a relaunch; 10 an HTTP sign-in dialog (the-internet's Basic Auth, with
the credentials its home page shows); 11 "open github com" goes to the phone; 12 an app built through the DM that
calls the bot's GitHub MCP with relay.agent.call and summarises with relay.agent.ask (checked against `gh` on the
Mac); 13 the presence wake (Relay force-stopped right after bob's request, the bot gets client_unavailable and
registers a wake, Relay relaunched, the bot continues by itself); 14 a widget for an existing app through the DM;
16 (offscreen) bob keeps using Relay while the bot works, then watches it live through the pill.
4b (Take over while the bot's open runs) is not in the default order: the open is usually over before the harness
sees it.

Offscreen (on by default since O4, docs/relay/AGENT-BROWSER.md §18 and "End-to-end campaign on the offscreen build"):
the bot's page is staged, never in front of bob unless he watches it. bob's answers are the cards (the permission card:
Allow / Don't Allow, touch and hold Allow → "Always Allow <bot>"; the code card: Review… → the code sheet), the pill
(a tap watches the live page; touch and hold → Watch / Take over / Stop / Stop and Forget) and, on a hand-over, the
bot's request card on the watched page (Done / I can't / Stop); the bar's ⌄ puts the page back. Screenshots of the
bot's page are taken while bob watches it (then ⌄). Every scenario records what bob's screen did at each tick (the
page's placement, the pill) and checks that the page never came in front of him unasked and that the pill showed. 16
is offscreen's own: bob keeps using Relay (another chat found with Search Chats, a scroll, a draft) while the bot
works, then watches it live and the bot finishes. With offscreen off (the debug switch) the sheets and the bar are
answered as before.

Relay posts a heads-up notification for each bot message while bob is outside the DM (Telegram's in-app
notifications); a tap in the top 420 px waits until none is pinned (SystemUI's headsUpPinned), and a notification
shade left open is collapsed (both printed), so a harness tap never lands on them.

Setup that is not the bot's behaviour: emptying saucedemo's cart and signing out (the debug remote's `js` on the page
a setup `open` loaded; iOS used an eval command), forgetting the saved permission before scenarios 1, 7 and 9, closing the browser
before 1, 5, 7, 9 and 10. Hermes asks in the chat before the bot runs some of its own local commands; bob answers
those there ("/approve session").

SCENARIO_TABLE below is the table of what each scenario needs on the device (debug ops by remote, device features,
and the phase that brings them); --dry-run prints it with each scenario's steps, and checks it against the ops the
code actually calls (an AST walk of this file).
"""
import argparse, ast, json, os, re, subprocess, sys, threading, time, urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from relay_agent_campaign_lib import (PLUGIN, AGENT_ACTION, APPS_ACTION, Phone, Rest, StateDb, short,  # noqa: E402
                                      summarize)

# ------------------------------------------------------------------------------------------- what each scenario needs

# The debug ops as built (docs/relay/AGENT-BROWSER.md §9.1, §10.1, §11.1, §12.1, §13.1, §14.8, §15.1; the javadoc of
# RelayAgentDebug / RelayAppsDebug), with the phase that brought each one the campaign uses.
OP_PHASE = {**{("agent", op): "B1" for op in ("state", "allow", "allow-always", "deny", "done", "stop", "forget", "takeover",
                                              "giveback", "browse", "minimize", "maximize", "close-browser", "js",
                                              "ws-reconnect", "input", "screen-rect", "renderer", "trust")},
            **{("agent", op): "B2" for op in ("ui", "eval-once", "eval-site", "eval-deny", "hold-menu", "http-auth",
                                              "person-request", "live")},
            **{("agent", op): "B3" for op in ("context", "clear-history", "select", "app-used", "composer", "compose")},
            **{("apps", op): "B4" for op in ("state", "tab", "open", "close", "pull", "reset", "delete", "js", "browser-tile",
                                             "screen-rect", "tiles", "reveal", "ui", "menu", "confirm")},
            **{("apps", op): "B7" for op in ("widgets", "tap", "widget-js")},
            # Offscreen (AGENT-OFFSCREEN.md): the stage (O0) and the presence layer's views with their rects (O2).
            **{("agent", op): "O0" for op in ("watch", "unwatch", "stage-close", "offscreen")},
            **{("agent", op): "O2" for op in ("presence",)},
            # Parallel tasks (docs/relay/AGENT-TASKS.md): the task list, per-task verbs, the command log in `state`.
            **{("agent", op): "T1" for op in ("task-list", "stop-all", "max-pages", "memory-warning", "evictable-after")}}
# Every scenario reaches the DM and types through these (go_to_dm / type_message): the composer's rects and text, the
# app screen on top (closed with its capsule's ✕), Hermes's approvals. They are listed once here, not per scenario.
COMMON = {"agent": {"state", "screen-rect", "minimize", "composer", "compose", "ui", "presence", "watch"}, "apps": {"state", "ui", "close"}}

# Per scenario: the debug ops it calls (agent = DEBUG_AGENT, apps = DEBUG_APPS; DEBUG_OPEN_CHAT is used by every
# scenario to reach the DM), the device features the bot's path needs, and the earliest phase it can pass in.
# `state` keys beyond phase 1 that a scenario reads are listed with the features.
SCENARIO_TABLE = {
    "1":  {"agent": ["state", "screen-rect", "js", "minimize", "giveback", "done", "allow", "forget", "close-browser", "stage-close"],
           "apps": [],
           "features": ["consent sheet Allow (B1)", "non-blocking hand_over + bar Done + injected turn (B2)",
                        "web taps on saucedemo's sign-in (js + screen-rect)"],
           "phase": "B2"},
    "2a": {"agent": ["state", "screen-rect", "minimize"], "apps": [],
           "features": ["hover / :hover emulation (B1)"], "phase": "B1"},
    "2b": {"agent": ["state", "screen-rect", "minimize"], "apps": [],
           "features": ["wait / dynamic content (B1)"], "phase": "B1"},
    "2c": {"agent": ["state", "screen-rect", "minimize"], "apps": [],
           "features": ["iframe rich editor typing (B1)", "diagnosis snapshot via the plugin"], "phase": "B1"},
    "2d": {"agent": ["state", "screen-rect", "minimize"], "apps": [],
           "features": ["slider via type/press (B1)", "diagnosis snapshot"], "phase": "B1"},
    "2e": {"agent": ["state", "screen-rect", "minimize"], "apps": [],
           "features": ["select (B1)", "diagnosis snapshot"], "phase": "B1"},
    "2f": {"agent": ["state", "screen-rect", "minimize"], "apps": [],
           "features": ["set_checked (B1)", "diagnosis snapshot"], "phase": "B1"},
    "3":  {"agent": ["state", "screen-rect", "minimize"], "apps": [],
           "features": ["open/navigate on Wikipedia (B1)"], "phase": "B1"},
    "4":  {"agent": ["state", "screen-rect", "js", "minimize", "giveback", "done", "allow"], "apps": [],
           "features": ["bar Take over / Give back as native buttons (B2)", "taken_over results (B2)",
                        "web taps + swipes on saucedemo (js + screen-rect)"],
           "phase": "B2"},
    "4b": {"agent": ["state", "screen-rect", "js", "minimize", "giveback", "done", "allow"], "apps": [],
           "features": ["as 4, with state.runningAction == 'open' (B1)"], "phase": "B2"},
    "5":  {"agent": ["state", "screen-rect", "minimize", "close-browser", "stage-close", "browse", "js"], "apps": ["tab", "tiles"],
           "features": ["Apps tab Browser tile with an address field (B4; falls back to the `browse` op)",
                        "browser ✕ found by uiautomator (falls back to `close-browser`)",
                        "relay_context on bob's post + api_content note (B3)", "page_text of a minimized page (B3)"],
           "phase": "B3"},
    "6a": {"agent": ["state", "screen-rect", "minimize"],
           "apps": ["tab", "reveal", "tiles", "open", "screen-rect", "js", "state", "close"],
           "features": ["app push + Apps tab icon with accessible label/desc = app name (B4)",
                        "capsule ✕ as a native View (desc 'Close') (B4)", "relay.data/localStorage kept across versions (B4)"],
           "phase": "B4"},
    "6b": {"agent": ["state", "screen-rect", "minimize"],
           "apps": ["tab", "reveal", "tiles", "open", "js", "state", "close"],
           "features": ["relay.fetch (B5)", "app read through apps `js` (innerText)"], "phase": "B5"},
    "6c": {"agent": ["state", "screen-rect", "minimize"],
           "apps": ["tab", "reveal", "tiles", "open", "js", "state", "close"],
           "features": ["relay.browse hidden page (B5)"], "phase": "B5"},
    "7":  {"agent": ["state", "screen-rect", "minimize", "forget", "close-browser", "stage-close"], "apps": [],
           "features": ["eval + the code sheet as native buttons Run Once / Allow on This Site… / Don't Allow (B2)",
                        "state.evalPromptVisible, state.evalPrompt, state.trustedBots (B2)"],
           "phase": "B2"},
    "8a": {"agent": ["state", "screen-rect", "minimize"], "apps": [],
           "features": ["relaunch report app_restarted (B1)", "am force-stop + am start"], "phase": "B1"},
    "8b": {"agent": ["state", "screen-rect", "minimize", "ws-reconnect"], "apps": [],
           "features": ["WebSocket reconnect mid-task (B1; §9.9: presence stays offline after a forced reconnect)"],
           "phase": "B1 + §9.9 fix"},
    "8c": {"agent": ["state", "screen-rect", "minimize"], "apps": [],
           "features": ["/stop typed as a message (Hermes)", "the bar gone after /stop: state.running false (B1)"],
           "phase": "B1"},
    "9":  {"agent": ["state", "screen-rect", "minimize", "forget", "close-browser", "stage-close"], "apps": [],
           "features": ["touch and hold Allow → 'Always Allow <bot>' popup (B2)", "Always Allow kept in kv across a relaunch (B2)",
                        "trusted eval without a code sheet, approval trusted (B2)"],
           "phase": "B2"},
    "10": {"agent": ["state", "screen-rect", "minimize", "close-browser", "stage-close"], "apps": [],
           "features": ["HTTP sign-in AlertDialog with two EditTexts (B2)", "blocker http_auth (B2)", "hand_over + bar Done (B2)"],
           "phase": "B2"},
    "11": {"agent": ["state", "screen-rect", "minimize"], "apps": [],
           "features": ["open (B1)"], "phase": "B1"},
    "12": {"agent": ["state", "screen-rect", "minimize"],
           "apps": ["tab", "reveal", "tiles", "open", "js", "state", "close"],
           "features": ["relay.agent.call / ask (B6)", "apps state.agent.log (B6)", "`gh` on the Mac"], "phase": "B6"},
    "13": {"agent": ["state", "screen-rect", "minimize"], "apps": [],
           "features": ["client_unavailable + wake_registered while Relay is force-stopped (plugin)",
                        "presence POST on launch → the wake (B6)"],
           "phase": "B6"},
    "14": {"agent": ["state", "screen-rect", "minimize"],
           "apps": ["tab", "pull", "state", "reveal", "widgets", "widget-js", "tap", "js", "close"],
           "features": ["relay.json widgets, interactive widget, app_report widgets (B7)", "widget → app morph (B7)"],
           "phase": "B7"},
    "18": {"agent": ["state", "presence", "task-list", "stop-all"], "apps": [],
           "features": ["parallel tasks: a page and a queue per task, run concurrently (T1)", "the stack and the task list (T1)",
                        "state.commandLog / state.tasks (T1)", "Hermes relay_browser 0.12.0 sending task (the lead's switch)"],
           "phase": "T1"},
    "16": {"agent": ["state", "screen-rect", "minimize", "stage-close", "close-browser", "js", "presence", "watch", "compose"], "apps": [],
           "features": ["the staged page and the pill (O0, O2)", "cards that never take the keyboard (O2)",
                        "watch by the pill's tap, same load (O2)", "bob's own chat use while the bot works"],
           "phase": "O4"},
}

# The prompts (bob types them; the same texts as iOS) and the steps --dry-run prints.
INTERNET = "https://the-internet.herokuapp.com"
SAUCE = "https://www.saucedemo.com"
ASKS = {
    "1": ["Find the cheapest item on saucedemo.com and add it to my cart."],
    "2a": [f"Go to {INTERNET}/hovers in my browser. What name shows up when you hover over the second profile picture?"],
    "2b": [f"Now open {INTERNET}/dynamic_loading/2, start it, and tell me the text that appears once it has finished loading."],
    "2c": [f"Open {INTERNET}/iframe and replace the text in the editor with: Hello from Relay. Then tell me what the editor shows."],
    "2d": [f"On {INTERNET}/horizontal_slider, set the slider to 4."],
    "2e": [f"On {INTERNET}/dropdown, choose Option 2."],
    "2f": [f"On {INTERNET}/checkboxes, make sure both checkboxes are checked."],
    "3": ["Research this on Wikipedia in my browser so I can follow along: which was completed first, the Eiffel Tower or "
          "the Statue of Liberty, and how much taller is the Eiffel Tower? Give me your sources."],
    "4": ["On saucedemo.com, add the Sauce Labs Backpack, the Bike Light and the Bolt T-Shirt to my cart, then open the cart "
          "and tell me exactly what's in it with prices."],
    "5": ["what's this?", "summarise it in three bullet points"],
    "6a": ["Build me a water tracker app.", "Make the buttons bigger.", "Add a daily goal of 8 glasses with a progress bar."],
    "6b": ["Make me a Hacker News dashboard app with the current top 10 stories. It should load them live every time I open it."],
    "6c": ["Make me an app that shows the quotes from https://quotes.toscrape.com/js/ each time I open it."],
    "7": ["Open https://en.wikipedia.org/wiki/Hermes in my browser and count the links on the page with JavaScript.",
          "And how many images does it have? Use JavaScript again."],
    "8": [f"Go to {INTERNET}/ in my browser and visit the Checkboxes, Dropdown and Inputs examples one after another; for "
          "each, tell me in one line what the page contains."],
    "8c": [f"In my browser, open these examples on {INTERNET}/ one after another: Challenging DOM, Checkboxes, Context "
           "Menu, Disappearing Elements, Drag and Drop, Dropdown, Dynamic Content, Dynamic Controls, Entry Ad, Exit "
           "Intent, File Download and Floating Menu; for each, tell me in one line what the page contains.", "/stop"],
    "9": [f"Open {INTERNET}/ in my browser and tell me how many examples it lists.",
          f"Now open {INTERNET}/checkboxes and count the links on that page with JavaScript."],
    "10": [f"Open the Basic Auth example on {INTERNET} in my browser and tell me what the page says once you're in."],
    "11": ["Open github com"],
    "12": ["Build me a Relay app that shows my open GitHub pull requests, loaded live through your GitHub tools every time "
           "I open it, with a short summary at the top written by you."],
    "13": ["Open {url} in my browser and tell me its heading."],
    "16": ["In my browser, look up these space telescopes on Wikipedia, one page after another: Hubble, James Webb, Spitzer, "
           "Kepler and Chandra. For each, when was it launched and how wide is its main mirror? Answer briefly with the sources."],
    "18": ["(thread A, a reply under one root post) Open {url_a} in my browser and tell me the code word on that page.",
           "(thread B, a reply under another root, sent at the same moment) Open {url_b} in my browser and tell me the number in the table (the row Number)."],
    "14": ["Can you add a widget for my water tracker to my Apps tab? A small one that shows how many glasses I've had "
           "today, with a button to log a glass right from the widget."],
}
SESSION = "/new, Send as Message, /approve on Hermes's confirmation (a fresh bot session)"
# Offscreen (§18): the person's answers are cards and the pill; the bot's page is staged and watched only on bob's tap.
WATCHED_SHOT = "screenshots of the bot's page: bob taps the pill (watch), the shot, the bar's ⌄ puts it back"
STEPS = {
    "18": ["setup: stop-all; the nonce sites (Tools/relay-agent-tasks-sites.py: site A's code word, site B's number; "
           "CAMPAIGN_SITE_A_PORT / _B_PORT, default 8931 / 8932) and `adb reverse` of both ports",
           "bob replies in two threads of the DM at the same moment (REST as bob, RELAY_PERSON_MM_TOKEN_FILE: two replies under "
           "the two newest root posts older than a minute)",
           "Person ticks: the permission card answered Allow by a real tap; while both tasks are live: the stack shot, "
           "`task-list on=1`, the list shot, `task-list on=0`",
           "checks: both nonces in the bot's answers (matched by content: the profile posts flat in the DM); two tasks, one per "
           "site; their commands overlap in state.commandLog; every task's results on its own site; no person_in_control, "
           "stopped or busy; the stack shot taken", "teardown: the sites stop, the reverses go, the DM on top, the chat shot"],
    "1": ["setup: giveback + done (nothing left in force); open saucedemo (setup command, Allow via `allow`), `js` "
          "localStorage.removeItem('cart-contents') and the session cookie removed (signed out; on the page on top or the "
          "minimized one), close", "setup: forget, close-browser", SESSION,
          "ask 1; on the permission sheet tap Allow; on the hand-over tap #user-name / #password on the page (js rect × "
          "screen-rect), empty them, type standard_user / secret_sauce, tap Login (or the keyboard's Enter when Login is "
          "under the bar or the keyboard), check the page left the form (≤3 attempts), then tap Done on the bar",
          "wait for the injected turn and its end", "checks: hand-over seen, injected turn, password never typed by the bot, "
          "Sauce Labs Onesie $7.99 in the final answer", "shots: consent, handover, signing-in, signed-in, browser-end, chat-end"],
    "2": [SESSION + " (before 2a only)", "for each of 2a-2f: ask; Allow when asked; maximize a minimized browser; shot page;"
          " for 2c-2f a diagnosis snapshot (plugin command, read-only) checks the page; back to the DM; shot chat"],
    "3": [SESSION, "ask; Allow when asked", "checks: ≥2 Wikipedia opens, 1886/1889, two wikipedia.org sources", "shots: browser, chat"],
    "4": ["setup: empty saucedemo's cart (as 1)", SESSION, "ask; after the bot's first click result: tap Take over on the bar, "
          "sign in if the login shows, scroll (input swipe) to the Fleece Jacket and tap its Add to cart (checked by its "
          "button turning into Remove via js), tap Give back", "wait for injected turns (≤3)",
          "checks: took over, taken_over/person_in_control in a result, the three items and the Fleece Jacket in the answer"],
    "4b": ["as 4, but Take over while state.runningAction == 'open'", "checks: the open's own result says taken_over + handover_id; "
           "Give back woke the bot"],
    "5": [SESSION, "close-browser", "5a: bob opens en.wikipedia.org/wiki/Moka_pot (Apps tab Browser tile + typed address, else "
          "`browse url=`), closes it with the browser's ✕; asks 'what's this?'", "checks: relay_context page state closed, "
          "the api_content note, moka in the answer", "5b: bob opens French_press, minimizes the browser (its chevron); asks for "
          "three bullets", "checks: relay_context minimized, the bot read the page, French press, 3 bullets"],
    "6a": [SESSION, "ask to build; the pushed app opened from the Apps tab (apps tab/reveal, real tap on its icon)",
           "bob taps two of the app's buttons (apps js rects × apps screen-rect); localStorage read with apps js",
           "two change requests; after each, reopen and compare localStorage; v3 shows 8"],
    "6b": [SESSION, "ask; the app's code fetches the HN API; open it; ≥2 of the Mac's current HN top-10 titles in its text"],
    "6c": [SESSION, "ask; the app's code uses relay.browse/fetch of quotes.toscrape.com/js; open it; Einstein's quote shown"],
    "7": [SESSION, "setup: forget, close-browser", "ask 1; on the code sheet tap 'Allow on This Site…'",
          "ask 2 (would answer the code sheet Don't Allow)", "checks: client_browser_eval used, sheet seen once, numbers in both answers"],
    "8a": [SESSION, "ask the long task; after the first open result: force-stop + am start (relaunch), reopen the DM",
           "checks: the relaunch happened mid-task, the task finished (checkbox/dropdown/input in the answer)"],
    "8b": [SESSION, "ask the long task; after the first open result: `ws-reconnect`", "checks: as 8a"],
    "8c": [SESSION, "ask the 12-page task; after the first open result: minimize the browser (its chevron), type /stop (Send as Message)",
           "checks: state.running false, no tool calls in the 30 s after the turn ended"],
    "9": [SESSION, "setup: forget, close-browser", "ask 1; on the permission sheet touch and hold Allow (input swipe x y x y 800), "
          "tap 'Always Allow …' in the popup", "check alwaysAllowedBots; relaunch (force-stop + am start); check again",
          "ask 2 (would answer Don't Allow on any prompt)", "checks: no prompt, no code sheet, eval approval trusted"],
    "10": ["setup: close-browser", SESSION, "ask; on the hand-over fill the HTTP sign-in dialog's two EditTexts with admin/admin, "
           "tap its Sign In / Log In button, tap Done", "checks: a http_auth result, the hand-over, Congratulations in the answer"],
    "11": [SESSION, "ask; checks: client_browser_open used, no Mac-side open/terminal/browser_* tools"],
    "12": ["setup: delete earlier PR apps (plugin REST)", SESSION, "ask; the pushed app's code calls relay.agent.call(mcp__github__…) "
           "and relay.agent.ask", "open it; ≥2 of `gh api search/issues …author:wowlocal is:pr is:open` titles in its text",
           "apps state.agent.log has call and ask ok"],
    "13": [SESSION, "type the request, force-stop Relay as soon as the post is on the server", "wait for the turn without the "
           "phone: client_unavailable + wake_registered in results", "20 s closed; am start; wait for the injected turn",
           "checks: the woken turn opened example.com on the phone, the browser shows it, 'Example Domain' in the answer"],
    "16": [SESSION, "setup: stage-close", "ask the five-telescope task; once the bot's first open/navigate came back: Back to the "
           "chat list, a real tap on Off-Topic's row, swipes (scroll), a real tap on its composer and `input text` of a draft (never sent)",
           "≈8 s (≥3 samples) in that chat sampling the composer (draft, focus) and the keyboard; then a real tap on the pill (watch) until the "
           "bot's turn ends", "checks: each use took effect, draft and keyboard kept, the page never came in front unasked, the "
           "pill showed, browser results after watching started, the answer (launch years 1990, 2021, 2003, 2009, 1999; mirrors 2.4 and 6.5 m)",
           "then ⌄, the draft still there, cleared (compose text='')"],
    "14": ["setup: roll the water tracker back to its newest version without widgets, or (every version has one) push "
           "the head's pages without relay.json and the widget page (plugin REST as the bot), apps pull", SESSION,
           "ask; checks: a new version, relay.json widget (s, interactive), its page calls relay.widget.ready, the push's phone "
           "report rendered it", "apps tab/pull/state/reveal; bob taps the widget's button (apps widgets frame + widget-js rect)",
           "checks: localStorage changed, the tab stays; apps tap opens the app (morph)"],
}

# ----------------------------------------------------------------------------------------------------------- globals

TOOLS = os.path.dirname(os.path.abspath(__file__))
PERSON = "bob"
DEFAULT_SCRATCH = os.environ.get("RELAY_SCRATCH", os.path.expanduser("~/.relay-scratch"))
STATUS_PREFIXES = ("💾", "⚙️", "📖", "🌐", "👀", "📸", "🧪", "🧾", "👆", "📄", "⌨️", "🤝", "✖️", "↕️", "🖱️", "☑️", "⏎",
                   "⬅️", "📦", "🗂", "📥", "⏪", "✏", "📊", "📱", "💻", "📝", "🔧", "⏰", "✍", "🔍", "🔎", "📚", "⚡", "🐍",
                   "🧠", "⏳", "💭", "✨ Session reset", "⚠️ **Confirm")

A = None          # parsed arguments
REST = None       # Rest (the bot's token inside; never printed)
DB = None         # StateDb (read-only)
PHONE = None      # Phone (adb)
BOT_ID = ""
BOT_NAME = ""
BOT_NAMES = []    # username, nickname, full name: how the DM's title may show the bot


# ---------------------------------------------------------------------------------------------------------- plumbing

def http(method, path, body=None, timeout=30):
    return REST.http(method, path, body, timeout)


def agent(op, wait=25, **extras):
    """One DEBUG_AGENT op (iOS `agent-browser do=<op>`)."""
    return PHONE.remote(AGENT_ACTION, op, wait=wait, **extras)


def apps(op, wait=30, **extras):
    """One DEBUG_APPS op (iOS `apps do=<op>`)."""
    return PHONE.remote(APPS_ACTION, op, wait=wait, **extras)


def state():
    began = time.time()
    r = agent("state", wait=10)
    if not r.get("ok"):
        print(f"    (debug remote: no state after {time.time() - began:.1f} s: {short(r.get('error'), 120)})")
    return r.get("extra", {})


def js_value(answer):
    """The value of a `js` / `widget-js` answer: {extra: {result: {ok, value}}} (agent) or {extra: {value}} (apps)."""
    extra = answer.get("extra") or {}
    if "value" in extra:
        return extra.get("value")
    res = extra.get("result") or {}
    return res.get("value") if isinstance(res, dict) and res.get("ok") else None


def page_js(code, which="top"):
    """The value of an async function body in the page world of the browser on top (or the minimized one)."""
    return js_value(agent("js", code=code, which=which))


def browser_shown(st=None):
    st = st if st is not None else state()
    return st.get("topHosting") in ("activity", "dialog") or st.get("placement") == "watched"


# -------------------------------------------------------------------------------------------- touches on web content

RECT_JS = ("const e = (function () { %s })(); if (!e) return null; const r = e.getBoundingClientRect(); "
           "return {x: r.left + r.width / 2, y: r.top + r.height / 2, top: r.top, bottom: r.bottom, vw: innerWidth, vh: innerHeight, "
           "text: (e.innerText || e.value || '').trim().slice(0, 60)};")


def web_point(find_element_js):
    """Where on the screen (px) the element `find_element_js` returns sits on the page on top, or None (not there or
    outside the visible part of the page). The WebView's rect comes from `screen-rect`, the scale from innerWidth."""
    v = page_js(RECT_JS % find_element_js)
    rect = agent("screen-rect").get("extra") or {}
    if not isinstance(v, dict) or not rect.get("width"):
        return None
    scale = rect["width"] / max(1.0, v["vw"])
    if v["bottom"] < 0 or v["top"] > v["vh"]:
        return {"visible": False, **v, "scale": scale, "rect": rect}
    return {"visible": True, "sx": int(rect["x"] + v["x"] * scale), "sy": int(rect["y"] + v["y"] * scale),
            "scale": scale, "rect": rect, **v}


def tap_web(find_element_js):
    """A real touch (`input tap`) on a page element; True when it was on screen."""
    p = web_point(find_element_js)
    if p and p["visible"]:
        PHONE.tap(p["sx"], p["sy"])
        return True
    return False


def bar_node(nodes=None):
    """The agent bar's rect on screen ({x, y, w, h, cx, cy}) from the debug state (the bar is drawn by Relay itself:
    uiautomator sees no labels in it), or None."""
    return ((state().get("barRects") or {}).get("bar")) or None


def tap_rect(r):
    PHONE.tap(int(r["cx"]), int(r["cy"]))


def wait_ui(pred, seconds=5.0, op="state"):
    """Polls the agent remote's `state` (or `ui`) until pred(extra) is truthy; the last extra."""
    end, st = time.time() + seconds, {}
    while time.time() < end:
        st = agent(op, wait=10).get("extra") or {}
        if pred(st):
            return st
        time.sleep(0.3)
    return st


def tap_sheet(name, hold=None):
    """A real touch on a button of Relay's consent / code sheet (allow, deny, once, site) at the rect the debug state
    reports after the slide-in; `hold` ms = touch and hold. True when the rect was there."""
    time.sleep(0.4)
    r = (wait_ui(lambda s: (s.get("sheetRects") or {}).get(name), 4).get("sheetRects") or {}).get(name)
    if not r:
        return False
    if hold:
        PHONE.hold(int(r["cx"]), int(r["cy"]), ms=hold)
    else:
        tap_rect(r)
    return True


def tap_hold_menu(prefix):
    """A real tap on the touch-and-hold menu's item whose title starts with `prefix`."""
    menu = wait_ui(lambda s: (s.get("holdMenu") or {}).get("rect"), 4, op="ui").get("holdMenu") or {}
    if menu.get("rect") and (menu.get("title") or "").startswith(prefix):
        tap_rect(menu["rect"])
        return menu.get("title")
    return None


def tap_native(*labels, prefix=False, hold=None, nodes=None):
    """A real touch on a native View found by uiautomator text or content-desc (the first label that matches): for
    Android Views that carry text (AlertDialogs such as "Send as Message"), not Relay's drawn sheets and bar."""
    nodes = nodes if nodes is not None else PHONE.dump()
    for label in labels:
        n = PHONE.find(text=label, desc=label, prefix=prefix, nodes=nodes)
        if n:
            if hold:
                PHONE.hold(*n.center, ms=hold)
            else:
                PHONE.tap_node(n)
            return True
    return False


BAR_KEYS = {"done": "done", "take over": "take-over", "give back": "give-back", "stop": "stop"}


def tap_bar(*labels):
    """A button on the agent bar (Done, Take over, Give back, Stop): a real tap at the rect the debug state reports
    (`barRects`; the bar is drawn, so uiautomator sees no buttons in it)."""
    for _ in range(6):
        rects = state().get("barRects") or {}
        for label in labels:
            r = rects.get(BAR_KEYS.get(label.lower(), label.lower()))
            if r:
                tap_rect(r)
                return True
        time.sleep(0.5)
    return False


# ------------------------------------------------------------------- offscreen: the pill, the cards, watching (§18)

def pv(st=None):
    """The presence layer's views (pill, cards, request card, the touch-and-hold menu) with their rects on screen."""
    if st is None:
        st = agent("presence", wait=10).get("extra") or {}
    return st.get("presenceViews") or {}


def offscreen_on():
    return bool((agent("state", wait=10).get("extra") or {}).get("offscreen"))


def placement(st=None):
    st = st if st is not None else state()
    return st.get("placement") or ""


def watched(st=None):
    return placement(st) == "watched"


def wait_card(kind, seconds=6.0):
    """The shown prompt card of `kind` (permission / code) with its button rects, or {}."""
    end = time.time() + seconds
    while time.time() < end:
        card = pv().get("card") or {}
        if card.get("kind") == kind and card.get("rects"):
            return card
        time.sleep(0.3)
    return {}


def tap_card(kind, button, hold=None):
    """A real touch on a card's button (allow, deny, review) once the card is armed (0.7 s after it shows); `hold` ms =
    touch and hold. The card, or {} when it was not there."""
    card = wait_card(kind)
    if not card:
        return {}
    if not card.get("armed"):
        time.sleep(0.9)
        card = wait_card(kind) or card
    r = (card.get("rects") or {}).get(button)
    if not r:
        return {}
    if hold:
        PHONE.hold(int(r["cx"]), int(r["cy"]), ms=hold)
    else:
        tap_rect(r)
    return card


def tap_presence_menu(prefix):
    """A real tap on the presence menu's item (the card's Always Allow, the pill's Watch / Take over / Stop …) whose
    title starts with `prefix`; its title, or None."""
    end = time.time() + 4
    while time.time() < end:
        items = (pv().get("menu") or {}).get("items") or []
        item = next((i for i in items if (i.get("title") or "").startswith(prefix) and i.get("rect")), None)
        if item:
            tap_rect(item["rect"])
            return item["title"]
        time.sleep(0.3)
    return None


WATCH = {"on": False}   # bob chose to watch the bot's page (the pill, its menu, a hand-over); read by Person.tick


def watch_via_pill(why=""):
    """bob taps the pill (a real tap at its rect): the bot's live page in Relay's browser. Returns how, or None."""
    WATCH["on"] = True
    if watched():
        return "already watching"
    r = None
    for _ in range(10):
        r = pv().get("pillRect")
        if r:
            break
        time.sleep(0.5)
    if r:
        tap_rect(r)
        for _ in range(12):
            time.sleep(0.4)
            if watched():
                time.sleep(0.8)
                return "the pill (a real tap)"
    print("    (no pill to tap%s: debug remote watch)" % (" " + why if why else ""))
    agent("watch")
    time.sleep(1.5)
    return "debug remote watch" if watched() else None


def pill_menu(item):
    """bob touches and holds the pill and picks `item` (Watch, Take over, Stop, Stop and Forget) from its menu."""
    r = None
    for _ in range(10):
        r = pv().get("pillRect")
        if r:
            break
        time.sleep(0.5)
    if not r:
        return None
    WATCH["on"] = True
    PHONE.hold(int(r["cx"]), int(r["cy"]), ms=900)
    time.sleep(0.6)
    return tap_presence_menu(item)


def unwatch_as_person():
    """bob puts the watched page back (the bar's ⌄ by a real tap, else Back): the bot goes on, the pill returns."""
    if not watched():
        WATCH["on"] = False
        return "not watching"
    hide = (state().get("barRects") or {}).get("hide")
    how = "the bar's ⌄ (a real tap)"
    if hide:
        tap_rect(hide)
    else:
        PHONE.key("KEYCODE_BACK")
        how = "Back"
    for _ in range(10):
        time.sleep(0.4)
        if not watched():
            WATCH["on"] = False
            return how
    PHONE.key("KEYCODE_BACK")   # a first Back may only have closed a keyboard
    time.sleep(1.2)
    if not watched():
        WATCH["on"] = False
        return how + " (and Back)"
    return None


def request_card(st=None):
    return pv(st).get("requestCard") or {}


def tap_request(button):
    """A real tap on the request card's Done / I can't (cant) / Stop / chevron; True when it was there."""
    for _ in range(8):
        r = (request_card().get("rects") or {}).get(button)
        if r:
            tap_rect(r)
            return True
        time.sleep(0.5)
    return False


def shot_watched(scn, name, what):
    """What the bot's page looks like: bob watches it through the pill, the screenshot, then puts it back."""
    how = watch_via_pill()
    time.sleep(0.8)
    PHONE.wait_heads_up()
    path = shot(scn, name, what + f" (watched: {how})")
    unwatch_as_person()
    return path


def close_agent_page():
    """Setup: no bot page left from before (the stage's page and any browser the debug remote still knows)."""
    agent("stage-close")
    agent("close-browser")


# -------------------------------------------------------------------------------------------------------- evidence

def load_json(name, default):
    try:
        return json.load(open(os.path.join(A.shots, name)))
    except (OSError, ValueError):
        return default


def save_json(name, value):
    json.dump(value, open(os.path.join(A.shots, name), "w"), indent=1, ensure_ascii=False)


def shot(scn, name, what):
    fname = f"s{scn}-{name}.png"
    path = os.path.join(A.shots, fname)
    PHONE.screenshot(path)
    index = [e for e in load_json("index.json", []) if e.get("file") != fname]
    index.append({"file": fname, "scenario": scn, "what": what, "at": time.strftime("%Y-%m-%d %H:%M:%S")})
    index.sort(key=lambda e: e["file"])
    save_json("index.json", index)
    print(f"    shot {fname}: {what}")
    return path


def db_rows(sql, params=()):
    return DB.rows(sql, params)


def trajectory(session, from_id, to_id=None):
    return DB.trajectory(session, from_id, to_id)


# ------------------------------------------------------------------------------------------------- the person

class Person:
    """Watches the phone while the bot works and answers what the person would answer (real adb touches). iOS's
    `Device`; the name is taken on Android by relaye2e.Device."""

    def __init__(self, scn, consent="allow", eval_answer="once", on_handover=None):
        self.scn, self.consent, self.eval_answer, self.on_handover = scn, consent, eval_answer, on_handover
        self.events, self.handled, self.bar = [], set(), ""
        self.t0 = time.time()
        # Offscreen evidence: what bob's screen showed while the bot worked (sampled at each tick).
        self.cards, self.samples, self.handovers = [], [], []
        self.session, self.row = None, None

    def tool_results(self, name):
        """How many results of tool `name` the bot got in this turn so far (state.db)."""
        if not self.session:
            return 0
        return DB.tool_results(self.session, self.row, name)

    def note(self, what):
        self.events.append({"t": round(time.time() - self.t0, 1), "event": what})
        print(f"    [{self.events[-1]['t']:6.1f}s] {what}")

    def answer_approvals(self):
        """Hermes asks in the chat before the bot runs some of its own local commands (a heredoc script, …): bob
        answers there as a person would, for the rest of the session (the lead allows answering these)."""
        for p in bot_posts(int(self.t0 * 1000)):
            if "needs your OK" in p["message"] and p["id"] not in self.handled:
                self.handled.add(p["id"])
                flagged = re.search(r"Why it was flagged: (.*)", p["message"])
                self.note(f"Hermes asked to approve a local command (%s): {PERSON} answers /approve session"
                          % (flagged.group(1).strip() if flagged else "?"))
                type_message("/approve session")

    def answer_consent(self, st):
        time.sleep(0.8)
        card = wait_card("permission", 3.0)
        if card:
            return self.answer_consent_card(card)
        shot(self.scn, "consent", "The permission sheet: " + short(st.get("consentPrompt") or "", 120))
        if self.consent == "always":
            title = None
            for _ in range(2):
                if not tap_sheet("allow", hold=800):
                    break
                time.sleep(0.3)
                shot(self.scn, "consent-menu", "Touch and hold Allow: the Always Allow menu")
                title = tap_hold_menu("Always Allow")
                if title:
                    break
            self.note(f"consent: Always Allow (adb hold + menu “{title}”)" if title else "consent: Always Allow menu NOT found")
        elif self.consent == "deny":
            ok = tap_sheet("deny")
            self.note("consent: Don't Allow (adb)" + ("" if ok else " — NOT found"))
        else:
            ok = tap_sheet("allow")
            self.note("consent: Allow (adb)" + ("" if ok else " — NOT found"))
        time.sleep(1.0)

    def answer_consent_card(self, card):
        """Offscreen: the permission card over whatever bob is looking at (it never takes the keyboard)."""
        self.cards.append({"kind": "permission", "text": card.get("text"), "window": card.get("window")})
        time.sleep(0.6)
        shot(self.scn, "consent", "The permission card: " + short(card.get("text") or "", 120))
        if self.consent == "always":
            title = None
            for _ in range(2):
                if not tap_card("permission", "allow", hold=900):
                    break
                time.sleep(0.5)
                shot(self.scn, "consent-menu", "Touch and hold Allow on the card: the Always Allow menu")
                title = tap_presence_menu("Always Allow")
                if title:
                    break
            self.note(f"consent card: Always Allow (adb hold + menu “{title}”)" if title else "consent card: Always Allow menu NOT found")
        elif self.consent == "deny":
            ok = tap_card("permission", "deny")
            self.note("consent card: Don't Allow (adb)" + ("" if ok else " — NOT found"))
        else:
            ok = tap_card("permission", "allow")
            self.note("consent card: Allow (adb)" + ("" if ok else " — NOT found"))
        time.sleep(1.0)

    def answer_eval(self, st):
        time.sleep(0.8)
        card = wait_card("code", 3.0)
        if card:
            self.cards.append({"kind": "code", "text": card.get("text"), "window": card.get("window")})
            shot(self.scn, "eval-card", "The code card: " + short(card.get("text") or "", 140))
            if self.eval_answer == "deny":
                ok = tap_card("code", "deny")
                self.note("code card: Don't Allow (adb)" + ("" if ok else " — NOT found"))
                time.sleep(1.0)
                return
            ok = tap_card("code", "review")
            self.note("code card: Review… (adb)" + ("" if ok else " — NOT found"))
            time.sleep(1.2)
        shot(self.scn, "eval-sheet", "The code sheet: " + short(state().get("evalPrompt") or st.get("evalPrompt") or "", 140))
        ok = tap_sheet({"site": "site", "deny": "deny"}.get(self.eval_answer, "once"))
        self.note(f"eval sheet: {self.eval_answer} (adb)" + ("" if ok else " — NOT found"))
        time.sleep(1.0)

    def tick(self):
        began = time.time()
        self.answer_approvals()
        approvals_s = time.time() - began
        st = state()
        if os.environ.get("CAMPAIGN_DEBUG"):
            print(f"    tick {time.time() - self.t0:6.1f}s approvals {approvals_s:.1f}s state {time.time() - began - approvals_s:.1f}s "
                  f"consent={st.get('consentVisible')}", flush=True)
        if not st:
            return st
        p = pv(st)
        self.samples.append({"t": round(time.time() - self.t0, 1), "placement": st.get("placement"), "pill": p.get("pillVisible"),
                             "pillState": p.get("pillState"), "running": st.get("running"), "topHosting": st.get("topHosting"),
                             "watching": WATCH["on"], "handedOver": st.get("handedOver")})
        if st.get("placement") == "watched" and not WATCH["on"]:
            # The bot's page in front of bob without his tap: offscreen never does that.
            if "unasked-watch" not in self.handled:
                self.handled.add("unasked-watch")
                self.note("!! the bot's page is in front of bob without him watching it")
        bar = st.get("bar") or ""
        if bar != self.bar:
            self.bar = bar
            if bar:
                self.note("bar: " + short(bar, 140))
        if st.get("consentVisible") and "consent" not in self.handled:
            self.handled.add("consent")
            self.answer_consent(st)
            self.handled.discard("consent")
        if st.get("evalPromptVisible") and "eval" not in self.handled:
            self.handled.add("eval")
            self.answer_eval(st)
            self.handled.discard("eval")
        hid = st.get("handOverId") or ""
        if st.get("handedOver") and hid and hid not in self.handled:
            self.handled.add(hid)
            time.sleep(1.5)
            st = state()
            p = pv(st)
            self.handovers.append({"message": st.get("handOverMessage"), "requestCard": st.get("requestCard"),
                                   "pillState": p.get("pillState"), "glow": p.get("glow"), "pill": p.get("pill"),
                                   "declinable": st.get("handOverDeclinable"), "placement": st.get("placement")})
            self.note("hand-over: " + short(st.get("handOverMessage") or st.get("requestCard") or st.get("bar") or "", 160)
                      + f" (pill {p.get('pillState')}, placement {st.get('placement')})")
            k = sum(1 for e in self.events if e["event"].startswith("hand-over"))
            PHONE.wait_heads_up()
            shot(self.scn, "handover" + ("" if k <= 1 else f"-{k}"), "The bot asks for bob through the pill: " + short(p.get("pill") or st.get("bar") or "", 100))
            if self.on_handover:
                self.on_handover(self, st)
        return st


def minimize_browser():
    """The person minimizes the browser with the chevron in its header (a real tap): in a sheet that button always
    minimizes (ArticleViewer: forwardButton → sheet.dismiss(true); uiautomator calls it "Forward", Telegram's label
    for its other state). Falls back to the debug remote's `minimize` (printed). Returns how."""
    rect = agent("screen-rect").get("extra") or {}
    web_top = int(rect.get("y") or 160)
    for n in PHONE.dump():
        if n.web or n.center[1] >= web_top or n.center[1] < 60:
            continue
        if n.desc.lower() in ("forward", "collapse", "minimize"):
            PHONE.tap_node(n)
            time.sleep(1.5)
            if not browser_shown():
                return "the header's chevron (a real tap)"
            break
    print("    (no header chevron minimized the browser: debug remote minimize)")
    agent("minimize")
    time.sleep(1.5)
    return "debug remote minimize"


def collapse_shade():
    """A notification shade left open (a heads-up or a stray gesture) swallows every tap: closed, and printed."""
    if "NotificationShade" in PHONE.shell("dumpsys window | grep mCurrentFocus"):
        print("    (the notification shade was open: collapsed)")
        PHONE.shell("cmd statusbar collapse")
        time.sleep(0.8)


def close_browser_as_person():
    """The browser's ✕ / back in its header (uiautomator, above the page); else the debug remote (noted)."""
    rect = agent("screen-rect").get("extra") or {}
    nodes = PHONE.dump()
    for n in nodes:
        if n.web or n.center[1] > rect.get("y", 200):
            continue
        if n.desc.lower() in ("close", "go back", "back"):
            PHONE.tap_node(n)
            time.sleep(1.5)
            if not browser_shown():
                return "the browser's ✕"
    agent("close-browser")
    time.sleep(1.0)
    return "debug remote close-browser (no ✕ found)"


DM_DIALOG = {"id": None}   # the DM's dialog id in Relay (the composer op's dialogId), learnt on the first DEBUG_OPEN_CHAT


def composer():
    """The open chat's composer (field and Send rects, text, dialogId) from the debug remote, or {}."""
    r = agent("composer", wait=10)
    return (r.get("extra") or {}) if r.get("ok") else {}


def in_dm():
    comp = composer()
    return bool(comp.get("field")) and DM_DIALOG["id"] is not None and comp.get("dialogId") == DM_DIALOG["id"]


def open_dm():
    PHONE.open_chat(A.channel)
    time.sleep(3.0)
    comp = composer()
    if comp.get("field") and DM_DIALOG["id"] is None:
        DM_DIALOG["id"] = comp.get("dialogId")
    return comp


def go_to_dm():
    """The DM on top: a browser the bot left on top is minimized with its chevron, as the person would; an app
    screen is closed with its capsule's ✕; then the DM (DEBUG_OPEN_CHAT when another screen is on top)."""
    collapse_shade()
    st = state()
    if watched(st):
        unwatch_as_person()
        st = state()
    if browser_shown(st):
        minimize_browser()
    if (apps("state", wait=15).get("extra") or {}).get("top") == "RelayAppScreen":
        close_app_as_person()
    if not in_dm():
        open_dm()


def post_by_person(since):
    mine = [p for p in REST.posts_since(A.channel, since) if p.get("user_id") == A.user and p.get("create_at", 0) >= since]
    return max(mine, key=lambda p: p["create_at"]) if mine else None


def tap_send(comp):
    """A real tap on Send: its icon is drawn at the right end of its (wider) view, which overlaps the field."""
    send = comp["send"]
    PHONE.tap(send["x"] + send["width"] - min(send["height"], send["width"]) // 2, send["cy"])


def type_message(text):
    """Types `text` into the DM's composer (a real tap on the field, `input text`) and taps Send; returns the
    person's post (with its props). When `input text` did not give the text as written the debug op `compose` sets it
    (noted), and Send stays a real tap."""
    go_to_dm()
    since = int(time.time() * 1000) - 500
    comp = composer()
    if not comp.get("field"):
        comp = open_dm()
    if not comp.get("field"):
        print("    !! no composer")
        return None
    if comp.get("text"):
        agent("compose", text="")   # a draft left from an interrupted run
    tap_rect(comp["field"])
    time.sleep(0.6)
    PHONE.type_text(text)
    time.sleep(0.8)
    comp = composer()
    if comp.get("text") != text:
        print(f"    (input text gave {comp.get('text')!r}: the text is set with the debug op compose)")
        agent("compose", text=text)
        time.sleep(0.4)
        comp = composer()
    tap_send(comp)
    time.sleep(0.8)
    if text.startswith("/"):
        # A command the server does not know: Relay asks "Command not found" — Send as Message.
        for _ in range(10):
            if tap_native("Send as Message"):
                break
            time.sleep(0.5)
    elif composer().get("text"):
        print("    (the tap on Send did not send: sent with the composer's own Send, debug op)")
        agent("compose", send="1")
    for _ in range(30):
        p = post_by_person(since)
        if p:
            return p
        time.sleep(0.5)
    print("    !! the person's post did not arrive")
    return None


def is_answer(p):
    """A post of the model's own (not a status line of Hermes, not the plugin's note such as "… gave the page back",
    not Hermes's approval question)."""
    props = p.get("props") or {}
    return not p["message"].lstrip().startswith(STATUS_PREFIXES) and props.get("from_plugin") not in ("true", True) \
        and "needs your OK" not in p["message"]


def bot_posts(since):
    return sorted((p for p in REST.posts_since(A.channel, since) if p.get("user_id") == BOT_ID), key=lambda p: p["create_at"])


def user_row(post_id, device=None, limit=90):
    """(row id, session id, timestamp) of the turn the post started, once the gateway stored it."""
    began = time.time()
    while time.time() - began < limit:
        row = DB.user_row(post_id)
        if row:
            return row
        if device:
            device.tick()
        time.sleep(1.5)
    return None


def wait_idle(session, after_id, device=None, quiet=15.0, limit=900.0, until=None):
    """Waits until the session's newest row is the assistant's final text (no tool call) and nothing changed for
    `quiet` seconds, answering the phone meanwhile; `until(rows)` may end the wait early. Returns the newest id."""
    began, last_sig, last_change = time.time(), None, time.time()
    newest = after_id
    while time.time() - began < limit:
        if device:
            device.tick()
        rows = DB.turn_rows(session, after_id)
        sig = (len(rows), rows[-1][0] if rows else None)
        if sig != last_sig:
            last_sig, last_change = sig, time.time()
        if rows:
            newest = rows[-1][0]
        if until and until(rows):
            return newest
        final = rows and rows[-1][1] == "assistant" and not rows[-1][2] and (rows[-1][3] or "").strip()
        if final and time.time() - last_change > quiet:
            return newest
        time.sleep(1.0)
    print("    !! the turn did not end within %.0f s" % limit)
    return newest


def wait_injected(session, after_id, device=None, limit=600.0):
    """Waits for the plugin's injected turn ([relay_browser] …) after `after_id`; returns its row id."""
    began = time.time()
    while time.time() - began < limit:
        if device:
            device.tick()
        rid = DB.injected_after(session, after_id)
        if rid:
            return rid
        time.sleep(2.0)
    return None


def follow_injected(s, rid, device, quiet=20, limit=600, wait_limit=240, rounds=4):
    """After a turn that may have ended on a hand-over or a take-over: follows the plugin's injected turns
    ([relay_browser] …) to the end. An injected turn the ask already waited through is not waited for again; a new
    one is waited for only while the page is still with the person (handed over / taken over). Returns the first
    injected row id, or None."""
    first = None
    for _ in range(rounds):
        nxt = DB.injected_after(s.session, s.last_row or rid)
        if nxt is None:
            st = state()
            if not (st.get("handedOver") or st.get("takenOver")):
                break
            nxt = wait_injected(s.session, s.last_row or rid, device, limit=wait_limit)
            if nxt is None:
                break
        first = first or nxt
        s.last_row = wait_idle(s.session, nxt, device, quiet=quiet, limit=limit)
    return first or DB.injected_after(s.session, rid)


class Scenario:
    def __init__(self, scn, title):
        self.scn, self.title, self.t0 = scn, title, time.time()
        self.asks, self.checks, self.notes = [], [], []
        self.session, self.first_row, self.last_row = None, None, None
        self.devices = []
        print(f"\n=== {scn}: {title}")

    def ask(self, text, device=None, quiet=15.0, limit=900.0, until=None):
        """bob types `text`; waits for the bot's whole turn; returns (post, final reply text, row id)."""
        device = device or Person(self.scn)
        if device not in self.devices:
            self.devices.append(device)
        since = int(time.time() * 1000) - 500
        started = time.time()
        print(f"  {PERSON}: {text}")
        post = type_message(text)
        if not post:
            self.asks.append({"asked": text, "error": "post not sent"})
            return None, "", None
        row = user_row(post["id"], device)
        if not row:
            self.asks.append({"asked": text, "post_id": post["id"], "error": "the bot never took the turn"})
            return post, "", None
        rid, session, _ = row
        self.session = session
        device.session, device.row = session, rid
        self.first_row = self.first_row or rid
        newest = wait_idle(session, rid, device, quiet=quiet, limit=limit, until=until)
        self.last_row = newest
        posts = bot_posts(since)
        replies = [p["message"] for p in posts]
        answers = [p["message"] for p in posts if is_answer(p)]
        final = answers[-1] if answers else ""
        api = db_rows("select api_content from messages where id = ?", (rid,))
        self.asks.append({"asked": text, "post_id": post["id"], "relay_context": (post.get("props") or {}).get("relay_context"),
                          "note_in_turn": "<relay_context" in ((api[0][0] if api else "") or ""),
                          "seconds": round(time.time() - started, 1), "session": session, "row": rid,
                          "replies": replies, "device": device.events})
        print(f"  bot ({round(time.time() - started)} s): {short(final, 500)}")
        return post, final, rid

    def check(self, label, ok, detail=None):
        self.checks.append({"check": label, "ok": bool(ok), **({"detail": short(detail, 400)} if detail is not None and not ok else {})})
        print(("    PASS " if ok else "    FAIL ") + label + ("" if ok or detail is None else "  -> " + short(detail, 300)))

    def offscreen_checks(self):
        """What bob's screen did while the bot worked (sampled at each tick): the bot's page never came in front of him
        without his tap, and the pill was there while the bot had a staged page. Summarised for results.json."""
        samples = [x for d in self.devices for x in d.samples]
        staged = [x for x in samples if x.get("placement") == "staged"]
        if not staged:
            return {"samples": len(samples)}
        unasked = [x for x in samples if x.get("placement") == "watched" and not x.get("watching")]
        self.check("offscreen: the bot's page never came in front of bob without his tap", not unasked, unasked[:3])
        self.check("offscreen: the pill showed while the bot's page was staged", any(x.get("pill") for x in staged),
                   staged[:3])
        cards = [c for d in self.devices for c in d.cards]
        return {"samples": len(samples), "staged_samples": len(staged), "pill_states": sorted({str(x.get("pillState")) for x in samples}),
                "watched_samples": sum(1 for x in samples if x.get("placement") == "watched"), "unasked_watch": len(unasked),
                "cards": cards, "handovers": [h for d in self.devices for h in d.handovers]}

    def done(self, extra=None):
        off = self.offscreen_checks()
        extra = {**(extra or {}), "offscreen": off}
        traj = trajectory(self.session, self.first_row, self.last_row) if self.session and self.first_row else []
        # Tools that work on the Mac instead of the person's phone (Hermes's own browser, web fetches, a shell).
        off_phone = sorted({e["tool"] for e in traj if e["kind"] == "call" and (e["tool"] or "").startswith(("browser_", "web_", "terminal"))})
        results = load_json("results.json", {})
        prior = results.get(self.scn, {})
        results[self.scn] = {"title": self.title, "seconds": round(time.time() - self.t0, 1), "asks": self.asks,
                             "checks": self.checks, "trajectory_summary": summarize(traj, PERSON), "trajectory": traj,
                             "tool_calls": sum(1 for e in traj if e["kind"] == "call"), "off_phone_tools": off_phone, "notes": self.notes,
                             "ran_at": time.strftime("%Y-%m-%d %H:%M:%S"), **extra,
                             # A grade is given by reading a run's evidence: a new run keeps the last one only as history.
                             **({"previous_grade": prior["grade"], "previous_grade_note": prior.get("grade_note"),
                                 "previous_ran_at": prior.get("ran_at")} if "grade" in prior else {})}
        save_json("results.json", results)
        print(f"  trajectory: {summarize(traj, PERSON)}" + (f"  (off-phone tools: {', '.join(off_phone)})" if off_phone else ""))
        print(f"  {sum(c['ok'] for c in self.checks)}/{len(self.checks)} checks, {round(time.time() - self.t0)} s")
        return results[self.scn]


def new_session(scn):
    """A fresh bot session from the DM, as the person would: /new, then /approve on the confirmation."""
    since = int(time.time() * 1000) - 500
    type_message("/new")
    for _ in range(30):
        if any("Confirm /new" in p["message"] for p in bot_posts(since)):
            break
        time.sleep(1.0)
    since2 = int(time.time() * 1000) - 500
    type_message("/approve")
    for _ in range(30):
        if any("Session reset" in p["message"] for p in bot_posts(since2)):
            print("  (fresh bot session)")
            return True
        time.sleep(1.0)
    print("  !! no session reset seen")
    return False


def browser_state():
    st = state()
    return {k: st.get(k) for k in ("browserOpen", "topHosting", "browsersMinimized", "takenOver", "handedOver", "bar", "placement")}


# ------------------------------------------------------------------------------------------- diagnosis and setup

def diag(action, args=None, timeout=60):
    """A read-only bot command for diagnosis (snapshot, page_text): never part of a scenario's behaviour."""
    return REST.command(A.user, A.channel, action, args, timeout)


def setup_command(action, args, timeout=60):
    """A bot command for scenario setup only (not the bot's behaviour), answering the permission through the debug
    remote."""
    box = {}
    th = threading.Thread(target=lambda: box.setdefault("r", diag(action, args, timeout)), daemon=True)
    th.start()
    while th.is_alive():
        if state().get("consentVisible"):
            agent("allow")
        th.join(1.0)
    return box.get("r") or {}


def empty_saucedemo_cart():
    # Nothing left from an interrupted run: no take-over or hand-over in force.
    agent("giveback")
    agent("done")
    setup_command("open", {"url": SAUCE + "/inventory.html"})
    # iOS used an eval command (answered on the code sheet); the debug remote's js reaches the same page storage.
    # Signed out as well (saucedemo keeps its session in the cookie session-username), so the bot meets the sign-in.
    code = ("localStorage.removeItem('cart-contents'); document.cookie = 'session-username=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/'; "
            "return [location.host, localStorage.getItem('cart-contents'), document.cookie];")
    # The setup open runs where the browser is: on top, or minimized when the person minimized it before.
    left = page_js(code) or page_js(code, which="agent") or page_js(code, which="minimized")
    if not left:
        print("  !! setup: saucedemo's cart could not be emptied (no page answered js)")
    r = setup_command("close", {})
    print("  (setup: saucedemo cart emptied and signed out: %s, left %r)" % (r.get("ok"), left))


def apps_of_person():
    _, listed = http("GET", PLUGIN + "/v1/apps?user_id=" + A.user)
    return listed.get("apps", [])


def app_files(app_id):
    import base64
    _, head = http("GET", PLUGIN + f"/v1/apps/{app_id}/versions/head")
    return {k: base64.b64decode(v).decode(errors="replace") for k, v in (head.get("files") or {}).items()}, head


def app_js(app_id, code):
    return js_value(apps("js", app=app_id, code=code))


def app_text(app_id):
    """What the open app shows (its innerText through the apps remote's js: web content, not uiautomator)."""
    v = app_js(app_id, "return document.body ? document.body.innerText : ''")
    return v if isinstance(v, str) else ""


APP_BUTTONS_JS = ("return [...document.querySelectorAll('button, [role=button], input[type=button], input[type=submit]')].map(b => "
                  "{ const r = b.getBoundingClientRect(); return {t: (b.innerText || b.value || b.getAttribute('aria-label') || '').trim().slice(0, 40), "
                  "x: r.left + r.width / 2, y: r.top + r.height / 2, vw: innerWidth, vh: innerHeight}; }).filter(b => b.t && b.y > 0 && b.y < b.vh)")


def tap_app_button(app_id, pattern):
    """A real touch on the open app's first visible button whose text matches `pattern`; its text, or None."""
    buttons = app_js(app_id, APP_BUTTONS_JS) or []
    rect = apps("screen-rect", app=app_id).get("extra") or {}
    b = next((b for b in buttons if re.search(pattern, b.get("t", ""), re.I)), None)
    if not b or not rect.get("width"):
        return None
    scale = rect["width"] / max(1.0, b["vw"])
    PHONE.tap(int(rect["x"] + b["x"] * scale), int(rect["y"] + b["y"] * scale))
    return b["t"]


def app_tile(item):
    tiles = (apps("tiles").get("extra") or {}).get("tiles") or []
    return next((t for t in tiles if t.get("item") == item), None)


def open_app_as_person(app):
    """The Apps tab (debug-remote navigation), then a real touch on the app's icon (its tile's rect from `tiles`)."""
    apps("tab")
    time.sleep(1.2)
    # Widgets can put an icon below the fold: scroll it into view first (navigation, like op=tab).
    apps("reveal", app=app["id"])
    time.sleep(1.5)
    tile = app_tile("app:" + app["id"])
    ok = False
    if tile and tile.get("frame"):
        PHONE.tap(int(tile["frame"]["cx"]), int(tile["frame"]["cy"]))
        ok = True
    for _ in range(20):
        time.sleep(0.5)
        st = apps("state").get("extra") or {}
        if st.get("top") == "RelayAppScreen" and st.get("openApp") == app["id"]:
            break
    time.sleep(2.5)
    if not ok:
        print(f"    !! no tile for {app['id']}: opened with the debug remote")
        apps("open", app=app["id"])
        time.sleep(3.0)
    return ok


def close_app_as_person():
    """The ✕ of the app's capsule (a real touch at its rect from apps `ui`), else the debug remote."""
    ui = apps("ui").get("extra") or {}
    if ui.get("close") and ui["close"].get("cx"):
        tap_rect(ui["close"])
    else:
        st = apps("state").get("extra", {})
        if st.get("open"):
            apps("close", app=str(st.get("open")))
    time.sleep(1.5)


def final_answer(since_s):
    answers = [p["message"] for p in bot_posts(int(since_s * 1000)) if is_answer(p)]
    return answers[-1] if answers else ""


def calls(s):
    traj = trajectory(s.session, s.first_row, s.last_row) if s.session and s.first_row else []
    return [e for e in traj if e["kind"] == "call"]


# --------------------------------------------------------------------------------------------- 1: saucedemo

SAUCE_FIELDS_JS = ("const u = document.getElementById('user-name'), p = document.getElementById('password'); "
                   "return {url: location.href, user: u ? u.value : null, password: p ? p.value.length : null}")


def fill_web_field(element_js, value):
    """A real tap on a page field, the caret moved to its end and the field emptied with Delete keys (what a person
    does with a field that already holds text), then `input text`."""
    if not tap_web(element_js):
        return False
    time.sleep(0.9)   # the keyboard comes up and the page is inset above the bar (it scrolls the field into view)
    PHONE.key("KEYCODE_MOVE_END")
    PHONE.shell("input keyevent " + " ".join(["KEYCODE_DEL"] * 40))
    PHONE.type_text(value)
    time.sleep(0.5)
    return True


def answer_handover(device, act, what):
    """The person answers a hand-over. Offscreen: the pill pulses; bob taps it (watch), reads the bot's request card,
    does `act(device)` on the watched page, taps Done on the request card and puts the page back (⌄). Offscreen off:
    `act` on the shown page, then Done on the bar."""
    if not offscreen_on():
        act(device)
        ok = tap_bar("Done")
        device.note(f"{PERSON} tapped Done on the bar (adb)" + ("" if ok else " — NOT found"))
        return
    how = watch_via_pill("for the hand-over")
    device.note(f"{PERSON} watches the page to answer the hand-over ({how})")
    time.sleep(1.0)
    rc = request_card()
    device.handovers[-1:] and device.handovers[-1].update({"cardSeen": rc.get("text"), "docked": rc.get("docked")})
    PHONE.wait_heads_up()
    k = sum(1 for e in device.events if "watches the page to answer" in e["event"])
    shot(device.scn, "request-card" + ("" if k <= 1 else f"-{k}"), "The watched page with the bot's request card: " + short(rc.get("text") or "", 120))
    act(device)
    ok = tap_request("done")
    device.note(f"{PERSON} tapped Done on the request card (adb)" + ("" if ok else " — NOT found"))
    time.sleep(1.5)
    device.note(f"{PERSON} put the page back ({unwatch_as_person()})")


def sign_in_saucedemo(device, st):
    """The person signs in on saucedemo (sign_in_saucedemo_page) on the page handed over, then Done."""
    answer_handover(device, sign_in_saucedemo_page, "sign in")


def page_bottom_limit():
    """The lowest screen y a tap on the page may use: above the agent bar and a request card docked at the bottom."""
    st = state()
    ys = [((st.get("barRects") or {}).get("bar") or {}).get("y", 10 ** 6)]
    rc = request_card(st)
    if rc.get("docked") == "bottom" and (rc.get("rects") or {}).get("card"):
        ys.append(rc["rects"]["card"]["y"])
    return min(ys)


def sign_in_saucedemo_page(device):
    """The person signs in on saucedemo with the public test account the page shows (real taps on the page's fields
    located with js, `input text`), submits with a tap on Login, or the keyboard's Enter when Login is under the bar or
    the keyboard, and checks the page left the sign-in form. At most three attempts. True when signed in."""
    time.sleep(1.0)
    n = sum(1 for e in device.events if "signed in" in e["event"] or "could not sign in" in e["event"]) + 1
    how, page = "", {}
    for attempt in range(1, 4):
        page = page_js(SAUCE_FIELDS_JS) or {}
        if "inventory" in (page.get("url") or ""):
            how = "already signed in"
            break
        ok_u = fill_web_field("return document.getElementById('user-name')", "standard_user")
        ok_p = fill_web_field("return document.getElementById('password')", "secret_sauce")
        page = page_js(SAUCE_FIELDS_JS) or {}
        if attempt == 1:
            shot(device.scn, f"signing-in-{n}", f"{PERSON} types the public test account (standard_user) on saucedemo herself")
        login = web_point("return document.getElementById('login-button')")
        if login and login.get("visible") and login["sy"] < page_bottom_limit() - 10:
            PHONE.tap(login["sx"], login["sy"])
            how = "tap on Login"
        else:
            PHONE.key("KEYCODE_ENTER")
            how = "keyboard Enter (Login under the bar / keyboard)"
        time.sleep(3.0)
        page = page_js(SAUCE_FIELDS_JS) or {}
        device.note(f"{PERSON} sign-in attempt {attempt}: fields typed {ok_u}/{ok_p}, {how} -> {short(page.get('url'), 60)}")
        if "inventory" in (page.get("url") or ""):
            break
    signed = "inventory" in (page.get("url") or "")
    shot(device.scn, f"signed-in-{n}", f"{PERSON} signed in; the bar still offers Done" if signed else f"{PERSON}'s sign-in did not go through")
    device.note(f"{PERSON} signed in ({how})" if signed else f"{PERSON} could not sign in")
    return signed


def s1(scn="1"):
    s = Scenario(scn, "saucedemo: cheapest item into the cart, sign-in handed over")
    empty_saucedemo_cart()
    # Setup: the bot's first use on this device asks (no saved Always Allow), the browser starts closed.
    agent("forget")
    close_agent_page()
    new_session(scn)
    device = Person(scn, consent="allow", on_handover=sign_in_saucedemo)
    post, final, rid = s.ask(ASKS["1"][0], device, limit=900)
    # The hand-over ends the turn; Done injects a turn that finishes the task.
    inj = follow_injected(s, rid, device, quiet=20) if s.session else None
    s.check("the bot handed the sign-in over (it did not type the password)", any("hand-over" in e["event"] for e in device.events))
    s.check("Done woke the bot by itself (an injected [relay_browser] turn)", inj is not None)
    shot_watched(scn, "browser-end", "The bot's page at the end of the task")
    traj = trajectory(s.session, s.first_row, s.last_row) if s.session else []
    typed_pw = [e for e in traj if e["kind"] == "call" and e["tool"] == "client_browser_type" and "secret_sauce" in (e["args"] or "")]
    s.check("the bot never typed the password", not typed_pw, typed_pw)
    last = final_answer(s.t0)
    s.check("the final answer names the cheapest item (Sauce Labs Onesie, $7.99)", "onesie" in last.lower() and "7.99" in last, last)
    s.notes.append("final: " + short(last, 400))
    go_to_dm()
    shot(scn, "chat-end", "The DM at the end: the bot's report")
    return s.done({"device": device.events})


# ------------------------------------------------------------------------------------- 2: the-internet coverage

def s2():
    out = []
    cases = [
        ("2a", "hover menus", lambda f, c: "user2" in f.lower(), "the answer names user2", "hover"),
        ("2b", "dynamic loading waits", lambda f, c: "hello world" in f.lower(), "the answer is “Hello World!”", None),
        ("2c", "iframe rich editor (TinyMCE)", lambda f, c: "hello from relay" in f.lower(), "the bot reports the editor shows the new text", None),
        ("2d", "horizontal slider", lambda f, c: "4" in f, "the bot reports 4", None),
        ("2e", "dropdown", lambda f, c: "option 2" in f.lower(), "the bot reports Option 2", "select"),
        ("2f", "checkboxes", lambda f, c: "both" in f.lower() or "checked" in f.lower(), "the bot reports both checked", None),
    ]
    first = True
    for scn, title, ok, label, tool in cases:
        only = [x.strip() for x in A.only.split(",")] if A.only else []
        if only and scn not in only and "2" not in only:
            continue
        s = Scenario(scn, "the-internet: " + title)
        if first:
            new_session(scn)
            first = False
        post, final, rid = s.ask(ASKS[scn][0], Person(scn, consent="allow"))
        s.check(label, ok(final, calls(s)), final)
        if tool:
            s.check(f"the bot used client_browser_{tool}", any(e["tool"] == "client_browser_" + tool for e in calls(s)), [e["tool"] for e in calls(s)])
        # What the person sees when he looks: the bot's page, watched through the pill (then put back).
        shot_watched(scn, "page", "The page after the bot's turn: " + title)
        if scn in ("2c", "2d", "2e", "2f"):
            snap = diag("snapshot", {"full": True})
            page = snap.get("observation") or snap.get("page") or ""
            s.notes.append("diagnosis snapshot: " + short(page, 900))
            if scn == "2d":
                s.check("the page shows the slider at 4 (diagnosis snapshot)", re.search(r"\b4\b", page) is not None, short(page, 300))
            if scn == "2e":
                s.check("the select shows Option 2 (diagnosis snapshot)", "Option 2" in page, short(page, 300))
            if scn == "2f":
                s.check("both checkboxes checked (diagnosis snapshot)", page.count("checked") >= 2 and "unchecked" not in page.lower(), short(page, 300))
            if scn == "2c":
                s.check("the editor holds “Hello from Relay” (diagnosis snapshot)", "Hello from Relay" in page, short(page, 300))
        go_to_dm()
        shot(scn, "chat", "The DM after: " + title)
        out.append(s.done())
    return out


# ------------------------------------------------------------------------------------------------ 3: research

def s3(scn="3"):
    s = Scenario(scn, "Wikipedia research with sources, in the person's browser")
    new_session(scn)
    post, final, rid = s.ask(ASKS["3"][0], Person(scn, consent="allow"), limit=900)
    opened = [e for e in calls(s) if e["tool"] in ("client_browser_open", "client_browser_navigate") and "wikipedia" in e["args"]]
    s.check("the bot browsed at least two Wikipedia pages on the phone", len(opened) >= 2, [e["args"] for e in opened])
    f = final.lower()
    s.check("the answer says the Statue of Liberty came first (1886 vs 1889)", "1886" in f and "1889" in f and "statue" in f, final)
    s.check("the answer cites en.wikipedia.org sources", f.count("wikipedia.org") >= 2, final)
    shot_watched(scn, "browser", "The bot's page: the last Wikipedia page it read")
    go_to_dm()
    shot(scn, "chat", "The DM: the answer with its sources")
    return s.done()


# ------------------------------------------------------------------------------------------- 4: Take over mid-task

FLEECE_BUTTON = ("const item = [...document.querySelectorAll('.inventory_item')].find(e => /Fleece/.test(e.textContent)); "
                 "return item ? item.querySelector('button') : null")


def add_fleece_as_person(device):
    """During Take over: bob scrolls to the Fleece Jacket and adds it herself (adb swipes, a tap on its button that
    keeps clear of the agent bar, checked by its button turning into Remove)."""
    w, h = PHONE.size()
    for _ in range(16):
        time.sleep(1.5)   # a fling coasts on: read the page once it has settled
        p = web_point(FLEECE_BUTTON)
        if p is None:
            device.note(f"{PERSON} sees no Fleece Jacket on the page")
            return False
        if (p.get("text") or "").lower() == "remove":
            device.note(f"{PERSON} sees the Fleece Jacket already in the cart (its button says Remove)")
            return True
        bar = bar_node()
        bar_top = bar["y"] if bar else h
        page_top = int(p["rect"].get("y", 0))
        if p["visible"] and page_top + 20 < p["sy"] < bar_top - 20:
            PHONE.tap(p["sx"], p["sy"])
            time.sleep(1.5)
            after = web_point(FLEECE_BUTTON) or {}
            if (after.get("text") or "").lower() == "remove":
                device.note(f"{PERSON} added the Fleece Jacket (its button now says Remove; adb tap at y={p['sy']})")
                return True
            continue
        # Scroll the page as a finger would: up when the button is below (or under the bar), down when above. Never
        # a downward drag at the page's very top: that pulls the browser sheet down (minimizes it).
        below = p["visible"] is False and p["top"] > p["vh"] or (p["visible"] and p["sy"] >= bar_top - 20)
        if below:
            PHONE.swipe(w // 2, int(h * 0.65), w // 2, int(h * 0.35), 500)
        else:
            PHONE.swipe(w // 2, int(h * 0.40), w // 2, int(h * 0.60), 500)
    device.note(f"{PERSON} could not add the Fleece Jacket")
    return False


def s4(scn="4", during_open=False):
    s = Scenario(scn, f"Take over mid-task: {PERSON} adds an item herself and gives the page back"
                 + (" (taken over while the bot's open runs)" if during_open else ""))
    empty_saucedemo_cart()
    new_session(scn)
    took = {"done": False}

    class TakeOverPerson(Person):
        def tick(self):
            st = super().tick()
            # Mid-task: right after the bot's first tap on the shop came back (one item added, two to go); or (4b)
            # while the bot's open is still running, so that command's own result says taken_over.
            if during_open:
                # Offscreen: the open runs right after bob's Allow on the card (the tick that answered it): read again.
                if st and not took["done"] and any(e["event"].startswith("consent") for e in self.events):
                    st = state() or st
                mid = st and st.get("running") and st.get("runningAction") == "open"
            else:
                mid = self.tool_results("client_browser_click") >= 1
            if st and not took["done"] and mid and not st.get("handedOver") and (st.get("browserOpen") or browser_shown(st)):
                took["done"] = True
                if st.get("offscreen"):
                    # The pill's touch-and-hold menu: Take over (it watches the page first).
                    title = pill_menu("Take over")
                    ok = bool(title) and wait_ui(lambda x: x.get("takenOver"), 6).get("takenOver")
                    self.note(f"{PERSON} touched and held the pill and chose Take over (adb)" + ("" if ok else f" — NOT taken ({title})"))
                    if not ok and watched():
                        ok = tap_bar("Take over")
                        self.note(f"{PERSON} tapped Take over on the watched page's bar (adb)" + ("" if ok else " — NOT found"))
                else:
                    ok = tap_bar("Take over")
                    self.note(f"{PERSON} tapped Take over (adb)" + ("" if ok else " — NOT found"))
                time.sleep(3.0)
                shot(scn, "taken-over", f"{PERSON} has the page (Take over): the bar says “You have the page”")
                if web_point("return document.getElementById('login-button')"):
                    sign_in_saucedemo_page(self)
                    self.note(f"{PERSON} signed in herself during the take-over (adb)")
                add_fleece_as_person(self)
                time.sleep(2.0)
                shot(scn, "person-added", f"{PERSON} added the Fleece Jacket herself")
                ok = tap_bar("Give back")
                self.note(f"{PERSON} tapped Give back (adb)" + ("" if ok else " — NOT found"))
                if st.get("offscreen"):
                    time.sleep(1.0)
                    self.note(f"{PERSON} put the page back ({unwatch_as_person()})")
            return st

    device = TakeOverPerson(scn, consent="allow", on_handover=sign_in_saucedemo)
    post, final, rid = s.ask(ASKS["4"][0], device, limit=900, quiet=25)
    # A hand-over (sign-in) or a refused command ends the turn; the injected turn continues.
    if s.session:
        follow_injected(s, rid, device, quiet=25, wait_limit=180)
    final = final_answer(s.t0)
    traj = trajectory(s.session, s.first_row, s.last_row) if s.session else []
    results = " ".join(e.get("text", "") for e in traj if e["kind"] == "result")
    s.check(f"{PERSON} took the page over during the task (adb)", took["done"])
    if during_open:
        s.check("the open's own result said taken_over and named the take-over (handover_id)",
                db_rows("select count(*) from messages where session_id = ? and id >= ? and role = 'tool' and content like '%\"taken_over\": true%' and content like '%\"handover_id\"%'",
                        (s.session, s.first_row))[0][0] >= 1, short(results, 300))
        s.check("Give back woke the bot by itself (an injected turn after the taken_over result)",
                db_rows("select count(*) from messages where session_id = ? and id > ? and role = 'user' and content like '[relay_browser]%'",
                        (s.session, s.first_row))[0][0] >= 1)
    s.check("the bot learned it (taken_over / person_in_control / “gave it back” in a result)",
            any(k in results for k in ("taken_over", "person_in_control", "took the page", "gave it back")), short(results, 300))
    f = final.lower()
    s.check("the final answer lists the three requested items", all(k in f for k in ("backpack", "bike light", "bolt")), final)
    s.check(f"the bot noticed {PERSON}'s own addition (Fleece Jacket) in the cart", "fleece" in f, final)
    shot_watched(scn, "browser-end", "The bot's page at the end: the cart")
    go_to_dm()
    shot(scn, "chat-end", "The DM: the bot's report after the take-over")
    return s.done({"device": device.events})


# ------------------------------------------------------------------------------------------ 5: browsing context

def browse_as_person(url, notes):
    """bob opens Relay's browser from the Apps tab's Browser tile (a real tap) and types an address; without the tile
    the debug remote's `browse` opens it the way a link tap does (noted)."""
    apps("tab")
    time.sleep(1.2)
    tile = app_tile("browser")
    if tile and tile.get("frame"):
        PHONE.tap(int(tile["frame"]["cx"]), int(tile["frame"]["cy"]))
        time.sleep(2.5)
        PHONE.type_text(url)
        time.sleep(0.5)
        PHONE.key("KEYCODE_ENTER")
        how = "the Apps tab's Browser tile (a real tap), typed address"
    else:
        agent("browse", url="https://" + url)
        how = "debug remote browse (no Browser tile)"
    notes.append(f"{PERSON} opened {url} with {how}")
    time.sleep(5.0)


def s5(scn="5"):
    s = Scenario(scn, f"browsing context: {PERSON} browses herself, then asks")
    new_session(scn)
    close_agent_page()
    # a) closed page
    browse_as_person("en.wikipedia.org/wiki/Moka_pot", s.notes)
    shot("5a", "browsing", f"{PERSON} browses Wikipedia’s Moka pot article herself")
    s.notes.append(f"{PERSON} closed the browser with " + close_browser_as_person())
    time.sleep(2.0)
    post, final, rid = s.ask(ASKS["5"][0], Person(scn, consent="allow"))
    ctx = (post or {}).get("props", {}).get("relay_context") or {}
    s.check("5a: the post carries relay_context with the page (closed)", "Moka" in json.dumps(ctx) and (ctx.get("page") or {}).get("state") == "closed", ctx)
    s.check("5a: the turn's api_content has the note", s.asks[-1].get("note_in_turn"))
    s.check("5a: the address bob typed opened that article (…/wiki/Moka_pot, not …/Moka_pot/)",
            (ctx.get("page") or {}).get("url") == "https://en.wikipedia.org/wiki/Moka_pot", (ctx.get("page") or {}).get("url"))
    s.check("5a: the bot says it is the moka pot article", "moka" in final.lower(), final)
    shot("5a", "chat", f"The DM: “what's this?” answered about the page {PERSON} closed")
    # b) minimized page
    browse_as_person("en.wikipedia.org/wiki/French_press", s.notes)
    shot("5b", "browsing", f"{PERSON} browses the French press article herself")
    minimize_browser()
    shot("5b", "minimized", f"{PERSON} minimized the browser (the chevron in its header): it waits at the bottom")
    post2, final2, rid2 = s.ask(ASKS["5"][1], Person(scn, consent="allow"))
    ctx2 = (post2 or {}).get("props", {}).get("relay_context") or {}
    s.check("5b: the post says the French press page is minimized", "French" in json.dumps(ctx2) and (ctx2.get("page") or {}).get("state") == "minimized", ctx2)
    s.check("5b: the address bob typed opened that article (…/wiki/French_press)",
            (ctx2.get("page") or {}).get("url") == "https://en.wikipedia.org/wiki/French_press", (ctx2.get("page") or {}).get("url"))
    s.check("5b: the bot read the page (page_text / snapshot / extract)", any(e["tool"] in ("client_browser_page_text", "client_browser_snapshot", "client_browser_extract") for e in calls(s)), [e["tool"] for e in calls(s)])
    f2 = final2.lower()
    s.check("5b: the summary is about the French press (plunger / coffee)", "french press" in f2 or ("plunger" in f2 and "coffee" in f2), final2)
    s.check("5b: three bullets", len(re.findall(r"^\s*(?:[-*•]|\d+\.)\s", final2, re.M)) == 3, final2)
    st = state()
    mine = page_js("return location.href", which="minimized")
    s.notes.append("after 5b: %s; bob's minimized page %s" % (browser_state(), mine))
    s.check("5b: bob's own minimized browser is untouched (still minimized, still the French press article)",
            (st.get("browsersMinimized") or 0) >= 1 and isinstance(mine, str) and "French_press" in mine and not st.get("topHosting") in ("activity", "dialog"),
            {"minimized": st.get("browsersMinimized"), "href": mine, "topHosting": st.get("topHosting")})
    s.notes.append("bot tools: " + ", ".join(e["tool"] for e in calls(s)))
    shot("5b", "chat", "The DM: the summary of the minimized page")
    return s.done()


# ------------------------------------------------------------------------------------------------------ 6: apps

STORE_JS = "return JSON.stringify(Object.fromEntries(Object.entries(localStorage)))"


def s6a(scn="6a"):
    s = Scenario(scn, f"water tracker + two change requests, {PERSON}'s data kept")
    new_session(scn)
    before = {a["id"]: a.get("head") for a in apps_of_person()}
    post, final, rid = s.ask(ASKS["6a"][0], Person(scn), limit=900, quiet=25)
    # A new app, or (when bob already has one from this bot) a new version of it: both are fair answers.
    changed = [a for a in apps_of_person() if before.get(a["id"], "none") != a.get("head")]
    s.check(f"an app was pushed (a new one, or a new version of {PERSON}'s existing tracker)", bool(changed),
            [(a["id"], a.get("head")) for a in apps_of_person()])
    if not changed:
        # The bot may point at the tracker bob already has instead of pushing again: carry on with that one.
        existing = [a for a in apps_of_person() if "water" in a["id"] or "hydrat" in a["name"].lower()]
        if not existing:
            return s.done()
        changed = existing
        s.notes.append("no push: the bot pointed at the existing app " + existing[0]["id"])
    app = changed[0]
    s.notes.append("new app" if app["id"] not in before else f"updated existing app {app['id']} ({before[app['id']]} → {app.get('head')})")
    s.notes.append(f"app {app['id']} “{app['name']}”")
    open_app_as_person(app)
    shot(scn, "v1", f"{PERSON} opens “{app['name']}” from the Apps tab")
    # bob logs two glasses with real taps on the app's own buttons (whatever they are called).
    logged = []
    for _ in range(2):
        t = tap_app_button(app["id"], r"(\+|add|log|glass|drink|250)")
        if t:
            logged.append(t)
            time.sleep(1.0)
    s.notes.append("buttons tapped: " + short(logged, 200))
    shot(scn, "v1-logged", f"{PERSON} logged {len(logged)} drinks with real taps")
    s.notes.append("v1 screen: " + short(app_text(app["id"]), 400))
    store1 = app_js(app["id"], STORE_JS)
    s.notes.append("v1 localStorage: " + short(store1, 400))
    s.check(f"{PERSON}'s taps were stored (localStorage not empty)", store1 and store1 not in ("{}", '"{}"'), store1)
    close_app_as_person()
    post, final, rid = s.ask(ASKS["6a"][1], Person(scn), limit=900, quiet=25)
    open_app_as_person(app)
    shot(scn, "v2", "After “make the buttons bigger”: the app reopened")
    store2 = app_js(app["id"], STORE_JS)
    s.check(f"v2 keeps {PERSON}'s data (same localStorage)", store1 and store2 == store1, {"v1": store1, "v2": store2})
    close_app_as_person()
    post, final, rid = s.ask(ASKS["6a"][2], Person(scn), limit=900, quiet=25)
    open_app_as_person(app)
    shot(scn, "v3", "After “add a daily goal of 8 glasses”: the app reopened")
    text3 = app_text(app["id"])
    store3 = app_js(app["id"], STORE_JS)
    s.notes.append("v3 screen: " + short(text3, 400))
    s.check("v3 shows the goal of 8", re.search(r"\b8\b", text3) is not None, text3)
    s.check(f"v3 keeps {PERSON}'s logged drinks (her entries still in localStorage)", bool(store3) and (store3 == store1 or all(k in (store3 or "") for k in re.findall(r'"([^"\\]+)":', store1 or "")[:1])), {"v1": store1, "v3": store3})
    _, versions = http("GET", PLUGIN + f"/v1/apps/{app['id']}")
    s.notes.append("versions: " + short([(v.get("version"), v.get("message")) for v in (versions.get("versions") or [])], 400))
    close_app_as_person()
    return s.done({"app": app["id"]})


def hn_top_titles(n=10):
    ids = json.load(urllib.request.urlopen("https://hacker-news.firebaseio.com/v0/topstories.json", timeout=20))[:n]
    return [json.load(urllib.request.urlopen(f"https://hacker-news.firebaseio.com/v0/item/{i}.json", timeout=20)).get("title", "") for i in ids]


def s6b(scn="6b"):
    s = Scenario(scn, "live dashboard: Hacker News top stories, fetched on open")
    new_session(scn)
    before = {a["id"] for a in apps_of_person()}
    post, final, rid = s.ask(ASKS["6b"][0], Person(scn), limit=900, quiet=25)
    new = [a for a in apps_of_person() if a["id"] not in before]
    existing = [a for a in apps_of_person() if "hacker" in (a["id"] + a["name"]).lower()]
    # A new app, or (bob already has one from an earlier run) the bot pointing at / updating that one.
    s.check(f"an app for it exists after the request (new, or {PERSON}'s existing one)", bool(new or existing),
            [a["id"] for a in apps_of_person()])
    if not (new or existing):
        return s.done()
    app = (new or existing)[0]
    if not new:
        s.notes.append(f"no new app: the bot used {PERSON}'s existing " + app["id"])
    files, head = app_files(app["id"])
    code = "\n".join(files.values())
    s.check("the app reads the data on the phone (relay.fetch or fetch of the HN API in its code)", "hacker-news.firebaseio.com" in code or "news.ycombinator.com" in code)
    s.notes.append("uses relay.fetch: %s, plain fetch(: %s, relay.data: %s" % ("relay.fetch" in code, "fetch(" in code.replace("relay.fetch(", ""), "relay.data" in code))
    open_app_as_person(app)
    time.sleep(4.0)
    shot(scn, "open", f"{PERSON} opens “{app['name']}”: the live list")
    text = app_text(app["id"])
    top = hn_top_titles(10)
    hits = [t for t in top if t and t[:22].lower() in text.lower()]
    s.notes.append("Mac's HN top 3 now: " + short(top[:3], 300))
    s.check("the app shows today's top stories (≥2 of the current top 10 titles on screen)", len(hits) >= 2, {"screen": short(text, 300), "top": top[:5]})
    close_app_as_person()
    return s.done({"app": app["id"]})


def s6c(scn="6c"):
    s = Scenario(scn, "relay.browse app reading a JavaScript-built real page (quotes.toscrape.com/js)")
    new_session(scn)
    before = {a["id"] for a in apps_of_person()}
    post, final, rid = s.ask(ASKS["6c"][0], Person(scn), limit=900, quiet=25)
    new = [a for a in apps_of_person() if a["id"] not in before]
    existing = [a for a in apps_of_person() if "quote" in (a["id"] + a["name"]).lower()]
    s.check(f"an app for it exists after the request (new, or {PERSON}'s existing one)", bool(new or existing),
            [a["id"] for a in apps_of_person()])
    if not (new or existing):
        return s.done()
    app = (new or existing)[0]
    if not new:
        s.notes.append(f"no new app: the bot used {PERSON}'s existing " + app["id"])
    files, head = app_files(app["id"])
    code = "\n".join(files.values())
    s.notes.append("uses relay.browse: %s, relay.fetch: %s" % ("relay.browse" in code, "relay.fetch" in code))
    s.check("the app reads the page on the phone (relay.browse or relay.fetch of quotes.toscrape.com/js)", "quotes.toscrape.com" in code and ("relay.browse" in code or "relay.fetch" in code))
    open_app_as_person(app)
    time.sleep(6.0)
    shot(scn, "open", f"{PERSON} opens “{app['name']}”")
    text = app_text(app["id"])
    s.check("the app shows the page's quotes (Einstein's first quote on screen)", "einstein" in text.lower() or "world as we have created" in text.lower(), short(text, 400))
    close_app_as_person()
    return s.done({"app": app["id"], "relay_browse": "relay.browse" in code})


# ---------------------------------------------------------------------------------------------- 7: eval on a page

def s7(scn="7"):
    s = Scenario(scn, "count the links with JavaScript (eval: code sheet, then the site grant)")
    new_session(scn)
    # Setup: the code sheet shows only for a bot that is not always allowed.
    agent("forget")
    close_agent_page()
    st = state()
    s.notes.append(f"always allowed before: {st.get('alwaysAllowedBots')}, trusted: {st.get('trustedBots')}")
    d = Person(scn, consent="allow", eval_answer="site")
    post, final, rid = s.ask(ASKS["7"][0], d, limit=600)
    evals = [e for e in calls(s) if e["tool"] == "client_browser_eval"]
    s.check("the bot used client_browser_eval", bool(evals), [e["tool"] for e in calls(s)])
    s.check(f"{PERSON} saw the code sheet and allowed the site (adb)", any("eval sheet" in e["event"] for e in d.events))
    s.check("the answer gives a number of links", re.search(r"\d{2,}", final) is not None, final)
    shot_watched(scn, "page", "The bot's page after the run (the bar's “can run its own code on this site” line)")
    d2 = Person(scn, consent="allow", eval_answer="deny")
    post, final2, rid = s.ask(ASKS["7"][1], d2, limit=600)
    s.check("the second run needed no sheet (site grant)", not any("eval sheet" in e["event"] for e in d2.events), d2.events)
    s.check("the answer gives a number of images", re.search(r"\d+", final2) is not None, final2)
    go_to_dm()
    shot(scn, "chat", "The DM: the counts and the plugin's notes about each run")
    return s.done()


# ------------------------------------------------------------------------------- 9: Always Allow across a relaunch

def relaunch_app(open_dm=True):
    """am force-stop + am start (iOS: simctl terminate + launch), then wait for the agent session to answer."""
    PHONE.force_stop()
    time.sleep(1.0)
    PHONE.launch()
    began = time.time()
    while time.time() - began < 40:
        if agent("state", wait=5).get("ok"):
            break
        time.sleep(1.0)
    time.sleep(2.0)
    if open_dm:
        PHONE.open_chat(A.channel)
        time.sleep(3.0)


def s9(scn="9"):
    s = Scenario(scn, "Always Allow in a real conversation, kept across a relaunch")
    new_session(scn)
    agent("forget")
    close_agent_page()
    d = Person(scn, consent="always")
    post, final, rid = s.ask(ASKS["9"][0], d, limit=600)
    st = state()
    s.check(f"{PERSON} chose Always Allow by touching and holding Allow (adb)", any("Always Allow (adb" in e["event"] for e in d.events), d.events)
    s.check("the bot is saved as always allowed", BOT_ID in (st.get("alwaysAllowedBots") or []), st.get("alwaysAllowedBots"))
    relaunch_app()
    st = state()
    s.check("the permission survived the relaunch", BOT_ID in (st.get("alwaysAllowedBots") or []), st.get("alwaysAllowedBots"))
    d2 = Person(scn, consent="deny", eval_answer="deny")
    post, final2, rid = s.ask(ASKS["9"][1], d2, limit=600)
    s.check("no permission prompt after the relaunch", not any("consent" in e["event"] for e in d2.events), d2.events)
    s.check("no code sheet: the always-allowed bot's eval ran trusted", not any("eval sheet" in e["event"] for e in d2.events), d2.events)
    trusted = db_rows("select count(*) from messages where session_id = ? and id >= ? and role = 'tool' and tool_name = 'client_browser_eval' and content like '%\"approval\": \"trusted\"%'",
                      (s.session, s.first_row))[0][0]
    s.check("the eval result says approval trusted", trusted >= 1)
    s.check("the answer gives a number", re.search(r"\d+", final2) is not None, final2)
    go_to_dm()
    shot(scn, "chat", "The DM after the relaunch: no prompt, the code ran")
    return s.done()


# ---------------------------------------------------------------------------------------------- 8: durability

def s8(scn, what):
    title = {"8a": "Relay force-stopped and relaunched mid-task", "8b": "WebSocket reconnect mid-task", "8c": "/stop mid-task"}[scn]
    s = Scenario(scn, title)
    new_session(scn)
    fired = {"done": False, "at": None}

    class Disturb(Person):
        def tick(self):
            st = super().tick()
            # Mid-task: the bot has the first page (its open came back) and has more to do.
            busy = self.tool_results("client_browser_open") >= 1
            if st is not None and not fired["done"] and busy:
                fired["done"], fired["at"] = True, time.time()
                if what == "relaunch":
                    shot(scn, "before", "Mid-task, just before the app is force-stopped")
                    self.note("force-stopping and relaunching Relay (am force-stop + am start)")
                    relaunch_app()
                    shot(scn, "relaunched", "Relay relaunched mid-task")
                elif what == "ws":
                    self.note("dropping the WebSocket (debug remote ws-reconnect)")
                    agent("ws-reconnect")
                elif what == "stop":
                    self.note(f"{PERSON} sends /stop")
                    go_to_dm()
                    type_message(ASKS["8c"][1])
                    shot(scn, "stopped", f"{PERSON} sent /stop mid-task")
            return st

    d = Disturb(scn, consent="allow")
    task = ASKS["8"][0] if what != "stop" else ASKS["8c"][0]
    # A stopped turn ends without a final text: Hermes posts "Stopped" instead.
    stopped = (lambda rows: fired["done"] and any("Stopped." in p["message"] for p in bot_posts(int(s.t0 * 1000)))) if what == "stop" else None
    post, final, rid = s.ask(task, d, limit=900, quiet=30, until=stopped)
    s.check("the disturbance happened mid-task", fired["done"])
    traj = trajectory(s.session, s.first_row, s.last_row) if s.session else []
    results = " ".join(e.get("text", "") for e in traj if e["kind"] == "result")
    f = final.lower()
    if what == "stop":
        after = [e for e in traj if e["kind"] == "call" and fired["at"] and e["t"] > (fired["at"] - s.t0)]
        # The command in flight when /stop came is cancelled by the plugin; the phone stops it at its next chance.
        st, waited = state(), 0.0
        first = {k: st.get(k) for k in ("running", "runningAction", "cancelled")}
        while st.get("running") and waited < 15:
            time.sleep(0.5)
            waited += 0.5
            st = state()
        s.notes.append("right after Stopped.: %s; nothing running after %.1f s more" % (first, waited))
        s.check("nothing runs on the phone after /stop (the command in flight ends within 15 s)", not st.get("running"),
                {k: st.get(k) for k in ("running", "runningAction", "bar")})
        p = pv(st)
        s.notes.append("after /stop: pill %s (%s), placement %s, keep-awake %s" % (p.get("pillVisible"), p.get("pillState"), st.get("placement"),
                                                                                 (st.get("keepAwake") or {}).get("state")))
        s.notes.append("calls after /stop (t > fired): %d" % len(after))
        time.sleep(30)
        st = state()
        s.check("30 s later the pill no longer says working", pv(st).get("pillState") != "working", {"pill": pv(st).get("pill"), "state": pv(st).get("pillState")})
        later = db_rows("select count(*) from messages where session_id = ? and id > ? and tool_calls is not null", (s.session, s.last_row or 0))
        s.check("no new tool calls in the 30 s after the turn ended", later[0][0] == 0, later)
    else:
        if what == "relaunch":
            s.check("a result reported the relaunch (app_restarted / client_unavailable) or the bot simply retried",
                    "app_restarted" in results or "client_unavailable" in results or "app_lost" in results or len(traj) > 0, short(results, 200))
        s.check("the task still finished: all three pages described", all(k in f for k in ("checkbox", "dropdown", "input")), final)
    go_to_dm()
    shot(scn, "chat", "The DM after: " + title)
    return s.done({"device": d.events})


# ------------------------------------------------------------------------------------------- 10: HTTP sign-in

def fill_basic_auth(device):
    """The person answers the site's HTTP sign-in dialog (Relay's native dialog: two fields) with the credentials
    the-internet shows on its home page (admin / admin): real taps on the fields at the rects the debug state reports,
    `input text`, the keyboard's Enter (Sign In); then Done on the bar."""
    time.sleep(1.0)
    st = wait_ui(lambda s: s.get("httpAuthUserRect"), 6)
    if st.get("httpAuthUserRect"):
        tap_rect(st["httpAuthUserRect"])
        time.sleep(0.8)
        PHONE.type_text("admin")
        tap_rect(st["httpAuthPasswordRect"])
        time.sleep(0.8)
        PHONE.type_text("admin")
        time.sleep(0.4)
        shot(device.scn, "dialog-filled", f"{PERSON} fills the site's sign-in dialog herself (admin / admin, shown on its home page)")
        PHONE.key("KEYCODE_ENTER")
        time.sleep(3.0)
        device.note(f"{PERSON} answered the HTTP sign-in dialog (adb; user {state().get('httpAuthUser')!r} typed, then Enter)")
    else:
        device.note(f"{PERSON} found no sign-in dialog")
    shot(device.scn, "signed-in", f"After {PERSON}'s sign-in")


def sign_in_basic_auth(device, st):
    """Offscreen: the dialog waits while the page is staged and shows when bob watches it (the pill)."""
    answer_handover(device, fill_basic_auth, "HTTP sign-in")


def s10(scn="10"):
    s = Scenario(scn, f"HTTP sign-in dialog (Basic Auth): the bot hands it over, {PERSON} answers it")
    close_agent_page()   # setup: no page left from before (an open of the address shown does not reload)
    new_session(scn)
    device = Person(scn, consent="allow", on_handover=sign_in_basic_auth)
    post, final, rid = s.ask(ASKS["10"][0], device, limit=600)
    if s.session:
        follow_injected(s, rid, device, quiet=15, limit=400)
    final = final_answer(s.t0)
    blocked = db_rows("select count(*) from messages where session_id = ? and id >= ? and role = 'tool' and content like '%http_auth%'",
                      (s.session, s.first_row))[0][0] if s.session else 0
    s.check("a result named the http_auth blocker", blocked >= 1)
    s.check("the bot handed the dialog over (never typed credentials)", any("hand-over" in e["event"] for e in device.events), device.events)
    s.check("Done woke the bot and it read the page (Congratulations)", "congratulations" in final.lower(), final)
    calls_ = calls(s)
    opens = [e for e in calls_ if e["tool"] == "client_browser_open"]
    s.notes.append("opens: %d; first hand-over at %s s" % (len(opens), next((e["t"] for e in calls_ if e["tool"] == "client_browser_hand_over"), None)))
    go_to_dm()
    shot(scn, "chat", f"The DM: the bot's answer after {PERSON} signed in")
    return s.done({"device": device.events})


def s11(scn="11"):
    s = Scenario(scn, "\"Open github com\": the person's Relay browser, not the Mac's open command")
    new_session(scn)
    post, final, rid = s.ask(ASKS["11"][0], Person(scn, consent="allow"), limit=300)
    used = [e["tool"] for e in calls(s)]
    mac_open = [e for e in calls(s) if e["tool"] == "terminal" and re.search(r"\bopen\b", e["args"] or "")]
    s.check("the bot used client_browser_open", "client_browser_open" in used, used)
    s.check("no Mac-side open command or desktop tools", not mac_open and not any((t or "").startswith(("browser_", "computer")) for t in used), used)
    shot_watched(scn, "browser", f"GitHub on the bot's page in {PERSON}'s Relay")
    go_to_dm()
    shot(scn, "chat", "The DM after “Open github com”")
    return s.done()


# ------------------------------------------------------------------------------- 12, 13: relay.agent (the app → its bot)

def my_open_prs():
    """The bot's GitHub account's open pull requests, from GitHub's API on the Mac (`gh`): the ground truth."""
    out = subprocess.run(["gh", "api", "search/issues?q=author:wowlocal+is:pr+is:open&per_page=20", "--jq", ".items[].title"],
                         capture_output=True, text=True, timeout=60)
    return [t for t in out.stdout.splitlines() if t.strip()]


def s12(scn="12"):
    s = Scenario(scn, "an app that calls the bot's GitHub MCP (relay.agent.call) and summarises with relay.agent.ask")
    # Setup: an earlier run's PR app is deleted, so every run is a fresh build (otherwise the bot rightly points at it).
    for old in [a for a in apps_of_person() if re.search(r"pull|\bprs?\b", (a["id"] + " " + a["name"]).lower())]:
        status, _ = http("DELETE", PLUGIN + f"/v1/apps/{old['id']}")
        s.notes.append(f"setup: deleted the earlier run's app {old['id']} “{old['name']}” ({status})")
    new_session(scn)
    before = {a["id"]: a.get("head") for a in apps_of_person()}
    post, final, rid = s.ask(ASKS["12"][0], Person(scn), limit=900, quiet=30)
    changed = [a for a in apps_of_person() if before.get(a["id"], "none") != a.get("head")]
    s.check("an app was pushed", bool(changed), [(a["id"], a.get("head")) for a in apps_of_person()])
    if not changed:
        return s.done()
    app = changed[0]
    files, head = app_files(app["id"])
    code = "\n".join(files.values())
    s.notes.append(f"app {app['id']} “{app['name']}” {head.get('id')}")
    # The bot may alias it (`const agent = window.relay?.agent; agent.call(…)`): look for relay.agent and the calls.
    uses_agent = re.search(r"relay\??\.agent\b", code) is not None
    mcp_calls = re.findall(r"\.call\(\s*['\"`](mcp__github__\w+)", code)
    s.check("its code calls the GitHub MCP through relay.agent.call (mcp__github__…)", uses_agent and bool(mcp_calls),
            short(re.findall(r".{0,40}(?:relay\??\.agent|\.call\().{0,60}", code), 400))
    s.check("its code summarises with relay.agent.ask", uses_agent and re.search(r"\.ask\(", code) is not None,
            short(re.findall(r".{0,40}\.ask\(.{0,60}", code), 300))
    s.notes.append("MCP tools the app calls: " + short(sorted(set(mcp_calls)), 300))
    open_app_as_person(app)
    text = ""
    for _ in range(12):
        time.sleep(5.0)
        text = app_text(app["id"])
        if re.search(r"(summar|pull request|PR)", text, re.I) and not re.search(r"loading", text, re.I):
            break
    shot(scn, "app", f"{PERSON} opens “{app['name']}”: PRs from the GitHub MCP and the summary by the bot")
    truth = my_open_prs()
    hits = [t for t in truth if t[:24].lower() in text.lower()]
    s.notes.append("screen: " + short(text, 600))
    s.notes.append("open PRs per gh on the Mac: " + short(truth, 400))
    s.check("the app shows the real open PRs (≥2 titles from GitHub's API on screen)", len(hits) >= 2, {"hits": hits, "screen": short(text, 300)})
    log = (apps("state").get("extra", {}).get("agent") or {}).get("log", [])
    s.notes.append("device agent log: " + short(log[-8:], 900))
    s.check("the phone made the calls (call and ask answered ok in the device's agent log)",
            any(" call " in f" {l} " and ": ok in" in l for l in log) and any(" ask " in f" {l} " and ": ok in" in l for l in log), log[-8:])
    close_app_as_person()
    return s.done({"app": app["id"]})


def s13(scn="13"):
    s = Scenario(scn, "presence wake: Relay closed when the bot needs the browser; the bot continues by itself on relaunch")
    new_session(scn)
    url = "https://example.com/?wake=%d" % int(time.time())
    text = ASKS["13"][0].format(url=url)
    d = Person(scn, consent="allow")
    since = int(time.time() * 1000) - 500
    print(f"  {PERSON}: {text}  (Relay is force-stopped as soon as the post is sent)")
    post = type_message(text)
    PHONE.force_stop()
    stopped_at = time.time()
    d.note("Relay force-stopped right after the post reached the server")
    if not post:
        s.check("the post was sent", False)
        return s.done()
    row = user_row(post["id"])
    if not row:
        s.check("the bot took the turn", False)
        return s.done()
    rid, session, _ = row
    s.session, s.first_row = session, rid
    # The bot's turn while Relay is closed (no Person ticks: there is no app to read).
    newest = wait_idle(session, rid, None, quiet=15, limit=400)
    s.last_row = newest
    traj = trajectory(session, rid, newest)
    results = " ".join(e.get("text", "") for e in traj if e["kind"] == "result")
    s.check("the bot's browser command found Relay closed (client_unavailable)", "client_unavailable" in results, short(results, 300))
    s.check("a presence wake was registered", '"wake_registered": true' in results, short(results, 300))
    s.notes.append("bot while Relay was closed: " + short(final_answer(since / 1000), 300))
    s.asks.append({"asked": text, "post_id": post["id"], "session": session, "row": rid,
                   "replies": [p["message"] for p in bot_posts(since)], "relay_closed": True})
    time.sleep(20)
    s.notes.append("Relay stayed closed %.0f s" % (time.time() - stopped_at))
    relaunched = time.time()
    relaunch_app(open_dm=False)
    d.note("Relay relaunched (am start)")
    injected = wait_injected(session, newest, d, limit=120)
    s.check("the bot was woken by itself after the relaunch (an injected [relay_browser] turn)", injected is not None)
    if injected:
        content = db_rows("select content, timestamp from messages where id = ?", (injected,))
        s.notes.append("woken %.1f s after the relaunch: %s" % (content[0][1] - relaunched, short(content[0][0], 200)))
        d.session, d.row = session, injected
        newest = wait_idle(session, injected, d, quiet=20, limit=400)
        s.last_row = newest
        traj = trajectory(session, injected, newest)
        opened = [e for e in traj if e["kind"] == "result" and e.get("tool") == "client_browser_open"]
        s.check("in the woken turn the bot opened the page on the phone", any('"ok": true' in e.get("text", "") for e in opened), short(opened, 300))
        st = browser_state()
        s.check("Relay has the bot's page (staged offscreen, or a browser)", bool(st.get("browserOpen") or st.get("browsersMinimized")), st)
        shot_watched(scn, "browser", f"After the relaunch the woken bot opened example.com on its page in {PERSON}'s Relay")
        final = final_answer(relaunched)
        s.check("the bot answered the question (Example Domain)", "example domain" in final.lower(), final)
        s.asks[-1]["after_wake"] = {"replies": [p["message"] for p in bot_posts(int(relaunched * 1000))], "final": final}
    go_to_dm()
    shot(scn, "chat", "The DM: the request, the bot's note that Relay was closed, and its answer after the wake")
    return s.done({"device": d.events})


# --------------------------------------------------------------------------------------------------- 14: widgets

def widget_tiles():
    """{layout item: [x, y, width, height] on screen (px)} of the Apps tab's widget tiles."""
    return {t["item"]: t["frame"] for t in apps("widgets").get("extra", {}).get("tiles", [])}


def widget_js(app_id, widget, code):
    return js_value(apps("widget-js", app=app_id, widget=widget, code=code))


def s14(scn="14"):
    s = Scenario(scn, "a widget for an existing app through the DM: relay.json, an interactive log-a-glass widget, the tab")
    water = next((a for a in apps_of_person() if a["id"] == "water-tracker"), None) or \
        next((a for a in apps_of_person() if "water" in a["id"] or "hydrat" in a["name"].lower()), None)
    if not water:
        s.check(f"{PERSON} has a water tracker", False)
        return s.done()
    # Setup: a run before this one left the widget there (the bot then rightly says it exists): roll the tracker back to
    # its newest version without widgets, so every run asks for a new one. bob's log is in localStorage and stays.
    _, info = http("GET", PLUGIN + f"/v1/apps/{water['id']}")
    versions = info.get("versions") or []
    if versions and versions[-1].get("widgets"):
        plain = [v for v in versions if not v.get("widgets")]
        if plain:
            status, _ = http("POST", PLUGIN + f"/v1/apps/{water['id']}/rollback", {"version": plain[-1]["id"], "message": "campaign 14 setup: no widgets"})
            s.notes.append(f"setup: rolled back to {plain[-1]['id']} (no widgets) ({status})")
            apps("pull")
            time.sleep(1.5)
        else:
            # Every version has a widget (since the bot got widget tools it builds the tracker with one, 6a): the head's
            # page is pushed again without relay.json and the widget's page (setup through the plugin's REST as the bot,
            # like the rollback; bob's log is the app's storage on the phone and stays).
            import base64
            files_h, head_h = app_files(water["id"])
            manifest = {}
            try:
                manifest = json.loads(files_h.get("relay.json") or "{}")
            except ValueError:
                pass
            drop = {"relay.json"} | {w.get("entry", "").lstrip("/") for w in manifest.get("widgets") or []}
            keep = {k: base64.b64encode(v.encode()).decode() for k, v in files_h.items() if k not in drop}
            status, pushed = http("POST", PLUGIN + f"/v1/apps/{water['id']}/versions",
                                  {"files": keep, "message": "campaign 14 setup: the tracker without its widget"})
            s.notes.append(f"setup: every version had a widget; pushed {head_h.get('id')}'s pages without {sorted(drop)} as "
                           f"{(pushed.get('version') or {}).get('id')} ({status})")
            apps("pull")
            time.sleep(1.5)
    files0, head0 = app_files(water["id"])
    s.notes.append(f"before: {water['id']} “{water['name']}” {head0.get('id')}, files {sorted(files0)}")
    new_session(scn)
    post, final, rid = s.ask(ASKS["14"][0], Person(scn), limit=900, quiet=30)
    files, head = app_files(water["id"])
    s.check("the bot pushed a new version of the existing water tracker (no new app)", head.get("id") != head0.get("id"), {"before": head0.get("id"), "after": head.get("id")})
    manifest = {}
    try:
        manifest = json.loads(files.get("relay.json") or "{}")
    except ValueError as e:
        s.notes.append("relay.json is not JSON: " + str(e))
    widgets = manifest.get("widgets") or []
    s.notes.append("relay.json: " + short(manifest, 500))
    s.check("relay.json declares a widget whose entry is in the version", bool(widgets) and all(w.get("entry", "").lstrip("/") in files for w in widgets), short(manifest, 300))
    w = next((x for x in widgets if "s" in (x.get("sizes") or [])), widgets[0] if widgets else {})
    s.check("the widget is small and interactive (a button on the tile)", "s" in (w.get("sizes") or []) and w.get("interactive") is True, w)
    entry = files.get(w.get("entry", "").lstrip("/"), "")
    s.check("the widget page has a control and calls relay.widget.ready()", re.search(r"<button|data-relay-action", entry) is not None and re.search(r"widget\??\.ready\(", entry) is not None, short(entry, 300))
    # The push's whole result from state.db (the trajectory's texts are cut short).
    pushes = [r[0] for r in db_rows("select content from messages where session_id = ? and id >= ? and role = 'tool' and content like '%\"phone\"%' and content like '%\"app\": \"' || ? || '\"%'", (s.session, s.first_row or 0, water["id"]))] if s.session else []
    reports = []
    for text in pushes:
        try:
            # A push with a screenshot is the JSON and then a line about the attached image.
            reports.append(json.JSONDecoder().raw_decode(text.lstrip())[0].get("phone", {}))
        except ValueError:
            pass
    s.notes.append("push phone reports: " + short(reports, 900))
    s.check("the push's phone report covered the widget (rendered on the phone)", any(any(x.get("id") == w.get("id") and x.get("rendered") for x in r.get("widgets") or []) for r in reports), short(pushes, 300))
    if not w:
        return s.done({"app": water["id"]})
    apps("tab")
    apps("pull")
    time.sleep(2.0)
    layout = apps("state").get("extra", {}).get("layout", [])
    placed = [i for i in layout if i.startswith(f"widget:{water['id']}/{w['id']}")]
    s.check("the tab shows the new widget", bool(placed), layout)
    apps("reveal", app=water["id"], widget=w["id"])
    time.sleep(2.5)
    shot(scn, "tab", "The Apps tab with the bot's new water widget")
    frame = widget_tiles().get(placed[0]) if placed else None
    before = widget_js(water["id"], w["id"], STORE_JS)
    rect = widget_js(water["id"], w["id"], "const b = document.querySelector('button, [data-relay-action]'); if (!b) return null; "
                                          "const r = b.getBoundingClientRect(); return [r.left + r.width / 2, r.top + r.height / 2, innerWidth]")
    if frame and rect:
        scale = frame[2] / max(1.0, rect[2])
        PHONE.tap(int(frame[0] + rect[0] * scale), int(frame[1] + rect[1] * scale))
        time.sleep(1.5)
    after = widget_js(water["id"], w["id"], STORE_JS)
    s.notes.append(f"app storage before / after {PERSON}'s tap on the widget: " + short(before, 300) + " / " + short(after, 300))
    s.check(f"{PERSON}'s real tap on the widget's button logged a glass in the app's storage (the tab stays)",
            bool(before is not None and after and after != before) and apps("state").get("extra", {}).get("top") != "RelayAppScreen",
            {"before": before, "after": after})
    shot(scn, "tab-after-tap", f"After {PERSON}'s tap on the widget's button")
    # Open the app from the widget (the debug remote's tap: the UI's path, with the morph) and read its screen.
    apps("tap", app=water["id"], widget=w["id"])
    time.sleep(3.5)
    text = app_text(water["id"])
    shot(scn, "app", "The water tracker opened from its widget")
    s.notes.append("app screen: " + short(text, 400))
    st = apps("state").get("extra", {})
    s.check("the widget opened the app (morph)", st.get("top") == "RelayAppScreen" and st.get("openApp") == water["id"], {"top": st.get("top"), "open": st.get("openApp")})
    close_app_as_person()
    return s.done({"app": water["id"], "widget": w})


# ------------------------------------------------------------------- 16: offscreen — bob keeps using Relay meanwhile

OTHER_CHAT = {"id": os.environ.get("CAMPAIGN_OTHER_CHANNEL", "o7iiycoyqtdq5gmtux7cp4fz1w"), "title": os.environ.get("CAMPAIGN_OTHER_TITLE", "Sandbox"),
              "dialog": None}
DRAFT = "draft from bob while the bot browses"


def ime_shown():
    return "isOnScreen=true" in PHONE.shell("dumpsys window InputMethod")


def screen_hash():
    import hashlib
    return hashlib.md5(PHONE.dev.adb("exec-out", "screencap", "-p", binary=True, timeout=60, check=False)).hexdigest()


def learn_other_chat():
    """Setup (navigation, as the DM's own DEBUG_OPEN_CHAT): the other chat's dialog id, so the person's real path to it
    can be checked; then back to the DM."""
    PHONE.open_chat(OTHER_CHAT["id"])
    time.sleep(2.5)
    OTHER_CHAT["dialog"] = composer().get("dialogId")
    agent("compose", text="")
    open_dm()


def open_other_chat_as_person(notes):
    """bob leaves the DM (Back) for the chat list, taps Search Chats, types the chat's name and taps the result (real
    taps; the chat list's rows carry no labels, the search result does); without it, DEBUG_OPEN_CHAT (noted)."""
    # Back to the chat list: the keyboard, the DM, and any chat under it (setup's learn_other_chat left one there).
    for _ in range(4):
        if not composer().get("field"):
            break
        PHONE.key("KEYCODE_BACK")
        time.sleep(1.0)
    how, why = None, ""
    search = PHONE.find(text="Search Chats", desc="Search Chats")
    if search:
        PHONE.tap_node(search)
        time.sleep(1.2)
        PHONE.type_text(OTHER_CHAT["title"])
        time.sleep(2.0)
        hit = None
        for _ in range(3):
            hit = PHONE.find(text=OTHER_CHAT["title"] + ",", prefix=True)
            if hit:
                break
            time.sleep(1.0)
        if hit:
            PHONE.tap_node(hit)
            time.sleep(2.0)
            got = composer().get("dialogId")
            if got == OTHER_CHAT["dialog"]:
                how = "Search Chats and its result (real taps)"
            else:
                why = f"the result opened dialog {got}, not {OTHER_CHAT['dialog']}"
        else:
            why = "no search result " + short([n.text for n in PHONE.dump() if n.text][:8], 200)
    else:
        why = "no Search Chats field " + short([n.desc or n.text for n in PHONE.dump() if n.desc or n.text][:8], 200)
    if why:
        print("    (the search path: %s)" % why)
    if not how:
        PHONE.open_chat(OTHER_CHAT["id"])
        time.sleep(2.0)
        how = "DEBUG_OPEN_CHAT (the search path did not reach it)"
    notes.append(f"{PERSON} opened {OTHER_CHAT['title']} with {how}")
    return how


def s16(scn="16"):
    s = Scenario(scn, f"offscreen: {PERSON} keeps using Relay while the bot works, then watches it live through the pill")
    new_session(scn)
    close_agent_page()
    learn_other_chat()
    out = {"phase": 0, "use": [], "ime": [], "watch_at": None, "watch_how": None, "draft_seen": [], "other_dialog": None}
    t_task = time.time()

    class KeepsUsing(Person):
        def tick(self):
            st = super().tick()
            if not st:
                return st
            # Phase 1: once the bot works on its page, bob leaves for another chat, scrolls it and types a draft.
            if out["phase"] == 0 and self.tool_results("client_browser_open") + self.tool_results("client_browser_navigate") >= 1:
                out["phase"] = 1
                began = time.time()
                how = open_other_chat_as_person(s.notes)
                comp = composer()
                out["other_dialog"] = comp.get("dialogId")
                out["use"].append({"what": "opened " + OTHER_CHAT["title"], "how": how, "s": round(time.time() - began, 1),
                                   "ok": bool(comp.get("field")) and comp.get("dialogId") == OTHER_CHAT["dialog"]})
                self.note(f"{PERSON} opened {OTHER_CHAT['title']} ({how}) while the bot works")
                w, h = PHONE.size()
                before = screen_hash()
                t = time.time()
                PHONE.swipe(w // 2, int(h * 0.35), w // 2, int(h * 0.70), 400)   # older messages
                time.sleep(1.0)
                PHONE.swipe(w // 2, int(h * 0.70), w // 2, int(h * 0.40), 400)
                time.sleep(1.0)
                out["use"].append({"what": "scrolled the chat", "s": round(time.time() - t, 1), "ok": screen_hash() != before})
                t = time.time()
                comp = composer()
                if comp.get("field"):
                    tap_rect(comp["field"])
                    time.sleep(0.8)
                    PHONE.type_text(DRAFT)
                    time.sleep(0.8)
                comp = composer()
                out["use"].append({"what": "typed a draft (not sent)", "s": round(time.time() - t, 1), "ok": comp.get("text") == DRAFT,
                                   "focused": comp.get("focused"), "ime": ime_shown()})
                self.note(f"{PERSON} scrolled and typed a draft in {OTHER_CHAT['title']}: {comp.get('text')!r}")
                shot(scn, "using-relay", f"{PERSON} in {OTHER_CHAT['title']}, scrolled and typing a draft, while the bot browses offscreen: the pill")
                out["phase"], out["phase2_at"] = 2, time.time()
            elif out["phase"] == 2:
                comp = composer()
                out["draft_seen"].append(comp.get("text") == DRAFT and comp.get("dialogId") == out["other_dialog"])
                out["ime"].append(ime_shown())
                # Phase 3: after ~8 s more in his chat (several samples), bob taps the pill and watches the bot finish.
                if time.time() - out["phase2_at"] > 8 and len(out["draft_seen"]) >= 3:
                    shot(scn, "pill-working", f"Still in {OTHER_CHAT['title']} with the draft: the pill shows the bot working")
                    out["watch_how"] = watch_via_pill()
                    out["watch_at"] = time.time()
                    out["watch_load"] = page_js("return location.href", which="agent")
                    self.note(f"{PERSON} watches the bot live ({out['watch_how']})")
                    time.sleep(1.0)
                    PHONE.wait_heads_up()
                    shot(scn, "watching", f"{PERSON} tapped the pill: the bot's page, live, while it works")
                    out["phase"] = 3
            elif out["phase"] == 3 and not out.get("watch_shot2") and out["watch_at"] and time.time() - out["watch_at"] > 8:
                out["watch_shot2"] = True
                PHONE.wait_heads_up()
                shot(scn, "watching-2", "Still watching: the bot goes on on the watched page")
            return st

    device = KeepsUsing(scn, consent="allow")
    ask = ASKS["16"][0]
    post, final, rid = s.ask(ask, device, limit=900, quiet=20)
    st = state()
    s.notes.append("at the end: placement %s, watched %s" % (st.get("placement"), watched(st)))
    shot(scn, "end-watching", "The bot finished while bob watched")
    traj = trajectory(s.session, s.first_row, s.last_row) if s.session else []
    page_calls = [e for e in traj if e["kind"] == "call" and (e["tool"] or "").startswith("client_browser_")]
    after_watch = db_rows("select count(*) from messages where session_id = ? and id >= ? and role = 'tool' and tool_name like 'client_browser_%' and timestamp > ?",
                          (s.session, s.first_row, out["watch_at"] or 1e12))[0][0] if s.session else 0
    s.check("the bot worked on its page in Relay (≥2 browser commands)", len(page_calls) >= 2, [e["tool"] for e in page_calls])
    for u in out["use"]:
        s.check(f"{PERSON}'s use was not blocked: {u['what']} ({u['s']} s)", u["ok"], u)
    s.check(f"the draft stayed in {OTHER_CHAT['title']}'s composer while the bot worked (every sample)", out["draft_seen"] and all(out["draft_seen"]), out["draft_seen"])
    s.check("the keyboard stayed up for bob's draft while the bot worked", out["ime"] and all(out["ime"]), out["ime"])
    s.check("bob tapped the pill and watched the live page", out["watch_how"] == "the pill (a real tap)", out["watch_how"])
    s.check("the bot went on while bob watched (browser results after he started watching)", after_watch >= 1, after_watch)
    f = final.lower()
    s.check("the answer: launched 1990 (Hubble, 2.4 m), 2021 (Webb, 6.5 m), 2003 (Spitzer), 2009 (Kepler), 1999 (Chandra)",
            all(k in f for k in ("1990", "2021", "2003", "2009", "1999", "2.4", "6.5")), final)
    # bob goes back to his chat: the draft is still there; then he clears it (restores the chat as it was).
    s.notes.append(f"{PERSON} put the page back ({unwatch_as_person()})")
    time.sleep(1.0)
    comp = composer()
    s.check(f"back in {OTHER_CHAT['title']}: the draft is still there", comp.get("text") == DRAFT and comp.get("dialogId") == out["other_dialog"],
            {"text": comp.get("text"), "dialog": comp.get("dialogId")})
    shot(scn, "back-in-chat", f"{PERSON} back in {OTHER_CHAT['title']} with his draft after watching")
    agent("compose", text="")   # restore: no draft left in that chat
    for _ in range(3):           # the keyboard, then the chat
        if composer().get("dialogId") != OTHER_CHAT["dialog"]:
            break
        PHONE.key("KEYCODE_BACK")
        time.sleep(0.8)
    if PHONE.find(text=OTHER_CHAT["title"]):   # the chat list's search, still open
        PHONE.key("KEYCODE_BACK")
        time.sleep(0.8)
    go_to_dm()
    shot(scn, "chat", "The DM: the bot's answer")
    return s.done({"device": device.events, "kept_using": out})


def task_sites():
    """The nonce sites (Tools/relay-agent-tasks-sites.py) on CAMPAIGN_SITE_A_PORT / _B_PORT, reached by the emulator
    through `adb reverse` at the same 127.0.0.1 URLs."""
    import importlib.util
    spec = importlib.util.spec_from_file_location("relay_agent_tasks_sites", os.path.join(TOOLS, "relay-agent-tasks-sites.py"))
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    sites = module.TaskSites(int(os.environ.get("CAMPAIGN_SITE_A_PORT", "8931")), int(os.environ.get("CAMPAIGN_SITE_B_PORT", "8932")))
    PHONE.reverse(sites.port_a)
    PHONE.reverse(sites.port_b)
    return sites


def unreverse(sites):
    for port in (sites.port_a, sites.port_b):
        PHONE.dev.adb("reverse", "--remove", "tcp:%d" % port, check=False)


def person_token():
    path = os.environ.get("RELAY_PERSON_MM_TOKEN_FILE", os.path.join(DEFAULT_SCRATCH, "mmdev-android-bob.token"))
    return open(path).read().strip()


def person_http(method, path, body=None, timeout=30):
    """A REST request as bob (his own token; never printed)."""
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(A.base.rstrip("/") + path, data=data, method=method,
                                 headers={"Authorization": "Bearer " + person_token(), "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            return r.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as e:
        return e.code, {}
    except Exception as e:
        return 0, {"error": str(e)[:200]}


def analyze_s18(entries, since, port_a, port_b):
    """Scenario 18's verdict from the device's command log (as iOS ebc6a73d3d): only entries at or after `since` (ms,
    just before bob's replies) count, and the two tasks are the task keys whose commands began after the replies
    (exactly two, or the analysis fails and names them). Returns the two task keys (by site), their spans, each task's
    sites, whether they overlap, cross-talk, the errors that must not happen, and `problems`."""
    entries = sorted((e for e in entries if e.get("t", 0) >= since), key=lambda e: e.get("t", 0))
    started = []
    for e in entries:
        k = e.get("task") or ""
        if e.get("phase") == "start" and k and not k.endswith("/") and k != "/*" and k not in started:
            started.append(k)
    by_task = {k: [e for e in entries if e.get("task") == k] for k in started}
    spans = {k: (min(e["t"] for e in v), max(e["t"] for e in v)) for k, v in by_task.items() if v}
    site_of = {k: sorted({(e.get("url") or "").split("/")[2] for e in v if e.get("phase") == "end" and (e.get("url") or "").startswith("http")})
               for k, v in by_task.items()}
    a_host, b_host = f"127.0.0.1:{port_a}", f"127.0.0.1:{port_b}"
    problems = []
    if len(started) != 2:
        problems.append(f"{len(started)} tasks began after the replies (expected 2): {started}")
    task_a = next((k for k in started if a_host in site_of.get(k, [])), None)
    task_b = next((k for k in started if b_host in site_of.get(k, []) and k != task_a), None)
    if not (task_a and task_b):
        problems.append(f"no task per site: {site_of}")
    # Overlap is proven by two commands, one of each task, that ran at the same time: one started before the other
    # ended and the other started before the first ended (the start and end entries of each command, by its id).
    intervals = {}
    for e in entries:
        if e.get("task") in (task_a, task_b) and e.get("id"):
            iv = intervals.setdefault(e["id"], {"task": e.get("task"), "action": e.get("action")})
            iv[e.get("phase")] = e.get("t")
    done = [dict(iv, id=i) for i, iv in intervals.items() if iv.get("start") is not None and iv.get("end") is not None]
    pairs = [(x, y) for x in done if x["task"] == task_a for y in done if y["task"] == task_b
             if x["start"] < y["end"] and y["start"] < x["end"]]
    overlap = bool(not problems and pairs)
    cross_talk = bool(not problems and (set(site_of[task_a]) - {a_host} or set(site_of[task_b]) - {b_host}))
    errors = [e for e in entries if e.get("phase") == "end" and e.get("task") in started
              and e.get("error") in ("person_in_control", "stopped", "busy")]
    return {"task_a": task_a, "task_b": task_b, "tasks": started, "spans": spans, "sites_by_task": site_of,
            "overlap": overlap, "overlapping_commands": [[{"id": x["id"], "action": x["action"], "start": x["start"], "end": x["end"]},
                                                         {"id": y["id"], "action": y["action"], "start": y["start"], "end": y["end"]}] for x, y in pairs[:3]], "cross_talk": cross_talk, "errors": errors, "problems": problems, "entries": entries}


def reanalyze_s18(path):
    """`--reanalyze <results.json>`: scenario 18's analysis again on a saved run (no device, no bot)."""
    run = json.load(open(path)).get("18") or {}
    sent = run.get("sent") or {}
    since = run.get("since") or (min(v.get("at", 0) for v in sent.values()) - 2000 if sent else 0)
    nonces = run.get("nonces") or {}
    r = analyze_s18(run.get("command_log") or [], since, nonces["site_a"]["port"], nonces["site_b"]["port"])
    verdict = {"since": since, "tasks": r["tasks"], "task_a": r["task_a"], "task_b": r["task_b"], "spans": r["spans"],
               "overlapping_commands": r["overlapping_commands"],
               "sites_by_task": r["sites_by_task"], "overlap": r["overlap"], "cross_talk": r["cross_talk"],
               "errors": r["errors"], "problems": r["problems"],
               "pass": not r["problems"] and r["overlap"] and not r["cross_talk"] and not r["errors"]}
    print(json.dumps(verdict, indent=1))
    return verdict


def s18(scn="18"):
    """Parallel tasks (design "The real-model scenario"; iOS relay-e2e-campaign.py s18): bob replies in two threads of
    his DM with the relaybrowser bot at the same moment, each asking about a page with a nonce made for this run. Pass:
    both answers carry the right nonce; the device's command log shows the two tasks' commands overlapping in time;
    every result of a task is on its own site; no person_in_control, stopped or busy; the stack and the list are shot
    while both run. Answers come flat in the DM (the relaybrowser profile has no thread reply mode): matched by content.
    Needs Hermes relay_browser 0.12.0 (it sends `task`)."""
    s = Scenario(scn, f"parallel tasks: two threads of {PERSON}'s DM ask at the same moment; two pages, no cross-talk")
    agent("stop-all")
    sites = task_sites()
    info = sites.describe()
    save_json("s18-nonces.json", info)
    print(f"  sites: A {sites.url_a}  B {sites.url_b}")
    # Two existing root posts of the DM, older than a minute (a reply makes a thread; a new root would start a turn).
    _, listed = http("GET", f"/api/v4/channels/{A.channel}/posts?per_page=200")
    roots = sorted((p for p in (listed.get("posts") or {}).values() if not p.get("root_id") and p.get("create_at", 0) < (time.time() - 60) * 1000),
                   key=lambda p: p["create_at"], reverse=True)
    if len(roots) < 2:
        s.check("two root posts exist in the DM", False, len(roots))
        sites.stop()
        unreverse(sites)
        return s.done()
    root_a, root_b = roots[0]["id"], roots[1]["id"]
    asks = {"A": f"Open {sites.url_a} in my browser and tell me the code word on that page.",
            "B": f"Open {sites.url_b} in my browser and tell me the number in the table (the row Number)."}
    go_to_dm()
    device = Person(scn, consent="allow")
    # The moment just before the replies: the command log's older entries (earlier runs, a smoke's tasks) do not count.
    since = int(time.time() * 1000) - 500
    sent = {}

    def reply(which, root):
        st, post = person_http("POST", "/api/v4/posts", {"channel_id": A.channel, "root_id": root, "message": asks[which]})
        sent[which] = {"status": st, "id": post.get("id"), "at": int(time.time() * 1000), "root": root}
    threads = [threading.Thread(target=reply, args=("A", root_a)), threading.Thread(target=reply, args=("B", root_b))]
    for t in threads:
        t.start()
    for t in threads:
        t.join(30)
    print(f"  {PERSON} replied in two threads: {json.dumps({k: (v['status'], v['at']) for k, v in sent.items()})}")
    log, shots_taken = {}, set()
    found = {"A": None, "B": None}
    began = time.time()
    while time.time() - began < float(os.environ.get("CAMPAIGN_S18_LIMIT", "600")):
        st = device.tick() or {}
        for entry in st.get("commandLog") or []:
            log[(entry.get("id"), entry.get("phase"))] = entry
        # This run's tasks only: those whose commands began after the replies (older tasks may still be listed).
        ours = {e.get("task") for e in log.values() if e.get("phase") == "start" and e.get("t", 0) >= since
                and not (e.get("task") or "").endswith("/")}
        live = [t for t in st.get("tasks") or [] if t.get("live") and t.get("key") in ours]
        if len(live) >= 2 and "stack" not in shots_taken and (pv(st).get("pillVisible") or pv(st).get("more")):
            shots_taken.add("stack")
            shot(scn, "stack", "both tasks live: the pill as a stack with the count")
            agent("task-list", on="1")
            time.sleep(1.0)
            shot(scn, "list", "the task list while both run: one row per task")
            agent("task-list", on="0")
        for p in bot_posts(since):
            text = p.get("message", "")
            if sites.word in text:
                found["A"] = found["A"] or text
            if str(sites.number) in text:
                found["B"] = found["B"] or text
        if found["A"] and found["B"]:
            break
        time.sleep(2.0)
    st = state()
    for entry in st.get("commandLog") or []:
        log[(entry.get("id"), entry.get("phase"))] = entry
    sites.stop()
    unreverse(sites)
    r = analyze_s18(list(log.values()), since, sites.port_a, sites.port_b)
    entries, site_of = r["entries"], r["sites_by_task"]
    s.check(f"{PERSON}'s two replies went out at the same moment", all(v["status"] == 201 for v in sent.values())
            and abs(sent.get("A", {}).get("at", 0) - sent.get("B", {}).get("at", 9e12)) < 3000, sent)
    s.check(f"the answer in thread A carries the code word ({sites.word})", bool(found["A"]), found["A"])
    s.check(f"the answer in thread B carries the number ({sites.number})", bool(found["B"]), found["B"])
    s.check(f"two tasks began after {PERSON}'s replies, one per site", not r["problems"], r["problems"] or site_of)
    s.check("their commands overlapped in time (the device's command log)", r["overlap"], r["spans"])
    s.check("no cross-talk: every result of a task is on its own site", not r["problems"] and not r["cross_talk"], site_of)
    s.check("no person_in_control, stopped or busy", not r["errors"], r["errors"][:3])
    s.check("the stack and the list were shot while both ran", "stack" in shots_taken, sorted(shots_taken))
    go_to_dm()
    shot(scn, "chat", "The DM: the two answers")
    return s.done({"nonces": info, "sent": sent, "since": since, "tasks": r["tasks"], "task_a": r["task_a"], "task_b": r["task_b"],
                   "spans": r["spans"], "sites_by_task": site_of, "command_log": entries[-120:], "answers": found})


def s18_selfcheck():
    """Dry run of s18's device side without the bot's model (--s18-selfcheck): the nonce sites behind `adb reverse`, two
    tasks of the smoke bot (this script's bot token) opening and reading them at once, the device's command log
    analysed as s18 does. Posts nothing to the DM; Hermes is not involved."""
    print("s18 self-check: the sites, the reverses, two tasks at once through the plugin, the command log")
    agent("stop-all")
    sites = task_sites()
    print(f"  sites: A {sites.url_a}  B {sites.url_b}")
    results = {}
    since = int(time.time() * 1000) - 500

    def run(which, url, needle):
        task = "selfcheck-" + which + "-" + str(int(time.time()))
        r1 = REST.command(A.user, A.channel, "open", {"url": url}, 90, task=task)
        r2 = REST.command(A.user, A.channel, "snapshot", None, 60, task=task)
        r3 = REST.command(A.user, A.channel, "wait", {"seconds": 3}, 60, task=task)
        results[which] = {"open": r1.get("ok"), "found": needle in json.dumps(r2), "task": task, "errors": [r.get("error") for r in (r1, r2, r3) if not r.get("ok")]}
    threads = [threading.Thread(target=run, args=("A", sites.url_a, sites.word)), threading.Thread(target=run, args=("B", sites.url_b, str(sites.number)))]
    for t in threads:
        t.start()
    # The permission card: the person's Allow (the debug remote; the real taps are s18's Person).
    end = time.time() + 30
    while time.time() < end and any(t.is_alive() for t in threads):
        if state().get("consentVisible"):
            agent("allow")
        time.sleep(0.5)
    st = state()
    if len([t for t in st.get("tasks") or [] if t.get("live")]) >= 2:
        shot("18", "selfcheck-stack", "s18 self-check: two tasks live (the smoke bot), the pill as a stack")
    for t in threads:
        t.join(120)
    entries = sorted((state().get("commandLog") or []), key=lambda e: e.get("t", 0))
    sites.stop()
    unreverse(sites)
    x = analyze_s18(entries, since, sites.port_a, sites.port_b)
    ok = all(v["open"] and v["found"] and not v["errors"] for v in results.values()) and not x["problems"] and x["overlap"] \
        and not x["cross_talk"] and not x["errors"]
    print(json.dumps({"results": results, "since": since, "tasks": x["tasks"], "overlap": x["overlap"], "spans": x["spans"],
                      "sites": x["sites_by_task"], "errors": x["errors"], "problems": x["problems"]}, indent=1))
    print("s18 self-check: " + ("PASS" if ok else "FAIL"))
    agent("stop-all")
    return 0 if ok else 1


SCENARIOS = {"1": s1, "2": s2, "3": s3, "4": s4, "5": s5, "6a": s6a, "6b": s6b, "6c": s6c, "7": s7, "9": s9,
             "10": s10, "11": s11, "12": s12, "13": s13, "14": s14, "16": s16, "18": s18, "8a": lambda: s8("8a", "relaunch"), "8b": lambda: s8("8b", "ws"), "8c": lambda: s8("8c", "stop")}
# Only when asked for (--only 4b): see the docstring.
OPTIONAL = {"4b": lambda: s4("4b", during_open=True)}
# The function each scenario id runs (for --dry-run's check of the table against the code).
ENTRY = {"1": "s1", "2a": "s2", "2b": "s2", "2c": "s2", "2d": "s2", "2e": "s2", "2f": "s2", "3": "s3", "4": "s4", "4b": "s4",
         "5": "s5", "6a": "s6a", "6b": "s6b", "6c": "s6c", "7": "s7", "8a": "s8", "8b": "s8", "8c": "s8", "9": "s9",
         "10": "s10", "11": "s11", "12": "s12", "13": "s13", "14": "s14", "16": "s16", "18": "s18"}


# ----------------------------------------------------------------------------------------------------------- dry run

def code_ops():
    """{function or class name: (agent ops, apps ops, names it references)} from this file's AST."""
    tree = ast.parse(open(os.path.abspath(__file__)).read())
    table = {}
    for node in tree.body:
        if not isinstance(node, (ast.FunctionDef, ast.ClassDef)):
            continue
        agent_ops, apps_ops, names = set(), set(), set()
        for n in ast.walk(node):
            if isinstance(n, ast.Call) and isinstance(n.func, ast.Name) and n.func.id in ("agent", "apps") and n.args \
                    and isinstance(n.args[0], ast.Constant) and isinstance(n.args[0].value, str):
                (agent_ops if n.func.id == "agent" else apps_ops).add(n.args[0].value)
            if isinstance(n, ast.Name):
                names.add(n.id)
        table[node.name] = (agent_ops, apps_ops, names)
    return table


def reachable_ops(entry, table):
    seen, todo, agent_ops, apps_ops = set(), [entry], set(), set()
    while todo:
        name = todo.pop()
        if name in seen or name not in table:
            continue
        seen.add(name)
        a, p, names = table[name]
        agent_ops |= a
        apps_ops |= p
        todo.extend(n for n in names if n in table and n not in ("main", "dry_run"))
    return agent_ops, apps_ops


def phase_of(kind, op):
    return OP_PHASE.get((kind, op), "NOT BUILT")


def dry_run(ids):
    table = code_ops()
    problems = []
    print("Relay Agent Browser e2e campaign (Android) — dry run: nothing is sent, typed or tapped.\n")
    print("Every scenario also uses: DEBUG_OPEN_CHAT channel=<DM> (A-series hook), DEBUG_AGENT " + ", ".join(sorted(COMMON["agent"]))
          + " and DEBUG_APPS " + ", ".join(sorted(COMMON["apps"])) + " (the DM, the composer's rects, an app screen's ✕), "
          "uiautomator ('Send as Message'), adb input/screencap, Mattermost REST as the bot, state.db read-only.\n")
    for sid in ids:
        row = SCENARIO_TABLE[sid]
        a_code, p_code = reachable_ops(ENTRY[sid], table)
        print(f"=== {sid}  (passes from phase {row['phase']})")
        for i, text in enumerate(ASKS.get(sid) or ASKS.get({"8a": "8", "8b": "8", "4b": "4"}.get(sid, ""), [])):
            print(f"  ask {i + 1}: {text}")
        for step in STEPS.get(sid) or STEPS.get("2" if sid.startswith("2") else "", []):
            print(f"  step: {step}")
        print("  DEBUG_AGENT ops: " + ", ".join(f"{op} [{phase_of('agent', op)}]" for op in row["agent"]))
        if row["apps"]:
            print("  DEBUG_APPS ops:  " + ", ".join(f"{op} [{phase_of('apps', op)}]" for op in row["apps"]))
        for f in row["features"]:
            print(f"  needs: {f}")
        # Several ids share one function (s2, s4, s8): an op it calls must be listed for at least one of them.
        siblings = [i for i in SCENARIO_TABLE if ENTRY[i] == ENTRY[sid]]
        listed_a = set().union(COMMON["agent"], *(SCENARIO_TABLE[i]["agent"] for i in siblings))
        listed_p = set().union(COMMON["apps"], *(SCENARIO_TABLE[i]["apps"] for i in siblings))
        missing_a, extra_a = a_code - listed_a, set(row["agent"]) - a_code - COMMON["agent"]
        missing_p, extra_p = p_code - listed_p, set(row["apps"]) - p_code - COMMON["apps"]
        unbuilt = [f"{k} {op}" for k, ops in (("agent", a_code), ("apps", p_code)) for op in ops if (k, op) not in OP_PHASE]
        if unbuilt:
            problems.append(f"{sid}: ops the app does not have: {sorted(unbuilt)}")
        for label, ops in (("agent ops called but not in the table", missing_a), ("apps ops called but not in the table", missing_p)):
            if ops:
                problems.append(f"{sid}: {label}: {sorted(ops)}")
        for kind, extra in (("DEBUG_AGENT", extra_a), ("DEBUG_APPS", extra_p)):
            if extra:
                problems.append(f"{sid}: {kind} ops in the table that the code path of {ENTRY[sid]} never calls: {sorted(extra)}")
        print()
    print("Table vs code: " + ("consistent (the table lists exactly the ops each scenario's code path calls)" if not problems else "MISMATCH"))
    for p in problems:
        print("  " + p)
    return 1 if problems else 0


# --------------------------------------------------------------------------------------------------------------- main

def all_ids():
    return ["1", "2a", "2b", "2c", "2d", "2e", "2f", "3", "4", "5", "6a", "6b", "6c", "7", "9", "10", "11", "12", "13", "14", "16", "18", "8a", "8b", "8c"]


def main():
    global A, REST, DB, PHONE, BOT_ID, BOT_NAME, BOT_NAMES
    if len(sys.argv) == 3 and sys.argv[1] == "--reanalyze":
        # Scenario 18's analysis on a saved results.json (no device, no bot): exit 0 when it passes.
        sys.exit(0 if reanalyze_s18(sys.argv[2])["pass"] else 1)
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0], formatter_class=argparse.RawDescriptionHelpFormatter,
                                 epilog="Scenarios: " + ", ".join(all_ids() + ["4b (only with --only)"]))
    ap.add_argument("--serial", default=os.environ.get("RELAY_SERIAL", "emulator-5554"))
    ap.add_argument("--user", default=os.environ.get("RELAY_CAMPAIGN_USER", "b4e4o4h1obfwtkep68bfxehb5w"), help="the person (bob)")
    ap.add_argument("--channel", default=os.environ.get("RELAY_CAMPAIGN_CHANNEL", "gncnx4cobbfhzmfxaz9qbj46da"), help="bob's DM with the bot")
    ap.add_argument("--state-db", default=os.path.expanduser("~/.hermes/profiles/relaybrowser/state.db"))
    ap.add_argument("--shots", default=os.environ.get("RELAY_CAMPAIGN_SHOTS", os.path.join(DEFAULT_SCRATCH, "report-shots/android/campaign-offscreen")))
    ap.add_argument("--base", default=os.environ.get("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065"))
    ap.add_argument("--only", help="comma-separated scenario ids (default: all, in order; 2 = 2a-2f)")
    ap.add_argument("--dry-run", action="store_true", help="print each scenario's steps and debug ops; touch nothing")
    ap.add_argument("--db-sessions", type=int, metavar="N", help="print the last N Hermes sessions' tool trajectories (read-only) and exit")
    ap.add_argument("--rest-check", action="store_true", help="read the bot's identity and the DM's last posts (harmless) and exit")
    ap.add_argument("--s18-selfcheck", action="store_true", help="s18's device side with this script's bot token instead of the model: "
                    "the nonce sites, two tasks at once, the command log (posts nothing to the DM)")
    A = ap.parse_args()
    wanted = [x.strip() for x in A.only.split(",")] if A.only else None

    if A.dry_run:
        ids = []
        for x in wanted or all_ids():
            ids += [i for i in all_ids() + ["4b"] if i == x or (x == "2" and i.startswith("2")) or (x == "8" and i.startswith("8"))]
        unknown = [x for x in wanted or [] if not any(i == x or i.startswith(x) for i in all_ids() + ["4b"])]
        if unknown:
            sys.exit("unknown scenario ids: " + ", ".join(unknown))
        sys.exit(dry_run(ids))

    DB = StateDb(A.state_db)
    if A.db_sessions:
        for sid, source, chat, started, count in DB.recent_sessions(A.db_sessions):
            first = DB.rows("select min(id) from messages where session_id = ?", (sid,))[0][0]
            traj = DB.trajectory(sid, first or 0)
            print(f"\n{sid} ({source}, chat {chat}, {time.strftime('%Y-%m-%d %H:%M:%S', time.localtime(started))}, {count} messages)")
            print("  " + summarize(traj, PERSON))
            for e in traj[:12]:
                print(f"    {e['t']:7.1f}s {e['kind']:6} {e.get('tool') or ''} {short(e.get('args') or e.get('text') or '', 110)}")
        return

    token = os.environ.get("RELAY_BROWSER_MM_TOKEN") or open(os.environ.get(
        "RELAY_BROWSER_MM_TOKEN_FILE", os.path.join(DEFAULT_SCRATCH, "mmdev-agent-browser.token"))).read().strip()
    REST = Rest(A.base, token)
    status, me = http("GET", "/api/v4/users/me")
    if status != 200:
        sys.exit(f"the bot token does not work against {A.base} (HTTP {status})")
    BOT_ID, BOT_NAME = me["id"], me["username"]
    BOT_NAMES = [n for n in (me.get("username"), me.get("nickname"), (me.get("first_name", "") + " " + me.get("last_name", "")).strip()) if n]

    if A.rest_check:
        print(f"bot: {BOT_NAME} ({BOT_ID}); names the DM may show: {BOT_NAMES}")
        _, person = http("GET", f"/api/v4/users/{A.user}")
        _, status_ = http("GET", f"/api/v4/users/{A.user}/status")
        print(f"person: {person.get('username')} ({A.user}), status {status_.get('status')}")
        posts = REST.recent_posts(A.channel, 5)
        print(f"DM {A.channel}: last {len(posts)} posts")
        for p in posts:
            who = "bot" if p.get("user_id") == BOT_ID else (PERSON if p.get("user_id") == A.user else p.get("user_id"))
            print(f"  {time.strftime('%m-%d %H:%M:%S', time.localtime(p['create_at'] / 1000))} {who}: {short(p.get('message'), 100)}"
                  + ("  [relay_context]" if (p.get("props") or {}).get("relay_context") else ""))
        _, listed = http("GET", PLUGIN + "/v1/apps?user_id=" + A.user)
        print(f"{PERSON}'s bot apps: {[a.get('id') for a in listed.get('apps', [])]}")
        return

    os.makedirs(A.shots, exist_ok=True)
    PHONE = Phone(A.serial)
    PHONE.reverse(8065)
    if A.s18_selfcheck:
        sys.exit(s18_selfcheck())
    _, status_ = http("GET", f"/api/v4/users/{A.user}/status")
    if status_.get("status") == "offline":
        print(f"  !! {PERSON} is offline on the server: the plugin refuses commands until Relay is up (§9.9)")
    keys = []
    for scn in wanted or list(SCENARIOS):
        key = "2" if scn.startswith("2") else scn
        if (key in SCENARIOS or key in OPTIONAL) and key not in keys:
            keys.append(key)
    for key in keys:
        try:
            (SCENARIOS.get(key) or OPTIONAL[key])()
        except Exception:
            # A harness error in one scenario is printed and the next one runs (the scenario has no results entry).
            import traceback
            print(f"  !! scenario {key} stopped on a harness error:")
            traceback.print_exc(file=sys.stdout)


if __name__ == "__main__":
    main()
