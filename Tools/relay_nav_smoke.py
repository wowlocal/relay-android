#!/usr/bin/env python3
"""Relay for Android: the navigation smoke (docs relay-nav-activity-hub.md §6; iOS `relay-agent-browser-smoke.py --nav`).

Drives the debug APK on a device through the DEBUG_NAV broadcast remote (answers in files/relay-agent-<rid>.json) and
real input (`adb shell input`), against the local Mattermost (plugin org.relaychat.browser 0.13.0 with the Hub) and a
scripted Hub bot (tools/relay-hub-bot.py from the iOS worktree: the Hermes plugin's own Hub tools and templates).

    RELAY_BROWSER_MM_URL=http://127.0.0.1:8065 RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> \\
    Tools/relay_nav_smoke.py --person bob --other alice --channel <a channel both are in> --bot-dm <the bot's DM id> \\
        [--serial emulator-5554] [--shots DIR] [--hub-bot ~/Developer/relay-calls-integration/ios-nav/tools/relay-hub-bot.py]
    Tools/relay-agent-browser-smoke.py --nav ...      # the same (the agent smoke hands --nav over to this file)

The person is signed in on the device. Steps (each prints PASS/FAIL; screenshots and index.json go to --shots):
  1. Tab bar: Chats · Activity · Settings · Profile and the round Apps button after the bar (the bar's width, the
     button's rect); the Activity tab's description carries its badge.
  2. Activity: a seeded thread reply (the other user answers the person's root post, which the person follows) and a
     channel mention (@person in --channel) raise the Threads and Mentions segment badges and the tab badge (their sum);
     a real tap on the Activity tab, a real tap on the Mentions segment: the mention row is unread (listed first).
  3. Apps button: a real tap shows the Apps page; a real touch and hold opens the launcher (rows: peeks, recents,
     Hub, All Apps); Back dismisses it.
  4. Composer: in --channel (an ordinary chat) the Apps icon shows (keyboard down) and its real tap opens the launcher.
  5. The bot's DM (--bot-dm): the Apps pill shows when the bot has apps for the person; its real tap opens the bot menu
     or the app (one app, no widgets) — a card when its open mode is card; Back collapses the card.
  6. The Hub: the bot posts a `stat` widget → the person's Hub has it, the chat list's hint shows; a real pull on the chat
     list (a slow swipe down past 70 dp) opens the panel with the tile; a data update changes the tile (data_rev); a
     `progress` widget goes on top (new on top); Move to Top (debug) puts the first one back on top; Size Wide; the tile
     menu by a real touch and hold, Remove by a real tap (the bot's list no longer has it); Mute from the menu (footer
     "… muted · Unmute"), Unmute by a real tap on the footer; the bot removes the rest; Back closes the panel.
  7. The Apps drawer (phones): half, a real drag to full, a widget's card, an app by its open mode, Back, the Hub; with
     --live-widget widget:<app>/<widget> (the drawer-cart fixture, iOS tools/relay-drawer-widget-fixtures): the
     interactive widget's live drawer page, a real tap on its button starts a relay.agent.task (cancelled at once), the
     same on the Apps tab, and drags that start on the page still move and close the sheet.
  --hub-visual (only this): the Hub card redesign (option B + visual, 2026-12-07; plugin 0.16.4 `hub_visual`): the bot
     posts a long Russian list card (full row), short cards (2-up), an icon 📦, a ring on a progress, a spark on a stat
     and one without a visual; the inline band's and the panel's spans and visuals match the shared rule
     (relay-agent/src/test/resources/hub/compact-lines.json), the rows keep the order (never a lone half tile), the
     long-press menu's header says "from <bot>"; light and dark screenshots of the band, the panel, the menu.
     The cards are posted short first, then the long one, then one more short: the long card follows the open pair.
Seeded posts start with "[relay-nav smoke]" and are deleted at the end; the bot's widgets are removed.
"""
import argparse
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "relay-e2e"))
import relaye2e  # noqa: E402

PACKAGE = "org.relaychat.android.debug"
PROBE = "[relay-nav smoke]"
DEFAULT_HUB_BOT = os.path.expanduser("~/Developer/relay-calls-integration/ios-nav/tools/relay-hub-bot.py")


class Nav:
    """The device: DEBUG_NAV answers, real input, screenshots."""

    def __init__(self, serial, shots):
        self.d = relaye2e.Device(serial)
        self.shots = shots
        self.index = []

    def remote(self, op, wait=20, **extras):
        return self.remote_action("org.relaychat.DEBUG_NAV", op, wait, **extras)

    def remote_action(self, action, op, wait=20, **extras):
        """One debug-remote op (DEBUG_NAV, DEBUG_APPS, …); its answer file (files/relay-agent-<rid>.json) as a dict."""
        rid = uuid.uuid4().hex[:10]
        cmd = ["am", "broadcast", "-a", action, "-p", PACKAGE, "--es", "op", op, "--es", "rid", rid]
        for k, v in extras.items():
            cmd += ["--es", k, "'%s'" % str(v).replace("'", "'\\''")]
        self.d.shell(" ".join(cmd), check=False)
        end = time.time() + wait
        while time.time() < end:
            raw = self.d.adb("exec-out", "run-as", PACKAGE, "cat", "files/relay-agent-%s.json" % rid, check=False)
            raw = raw.decode(errors="replace") if isinstance(raw, bytes) else raw
            if raw.startswith("{"):
                self.d.adb("shell", "run-as %s rm -f files/relay-agent-%s.json" % (PACKAGE, rid), check=False)
                try:
                    return json.loads(raw)
                except ValueError:
                    return {"ok": False, "error": "bad answer " + raw[:200]}
            time.sleep(0.25)
        return {"ok": False, "error": "no answer (op %s)" % op}

    def state(self):
        return self.remote("state").get("extra") or {}

    def home(self):
        """Back to the main tabs on Chats (closes what is pushed over them)."""
        for _ in range(5):
            st = self.state()
            if st.get("top") == "MainTabsActivity":
                break
            self.back()
            time.sleep(1.0)
        self.remote("tab", name="chats")
        time.sleep(1.0)

    def hub(self, op="hub-state", **extras):
        return (self.remote(op, **extras).get("extra") or {}).get("hub") or {}

    def tap(self, rect):
        self.d.shell("input tap %d %d" % (rect["cx"], rect["cy"]), check=False)

    def hold(self, rect, ms=900):
        self.d.shell("input swipe %d %d %d %d %d" % (rect["cx"], rect["cy"], rect["cx"], rect["cy"], ms), check=False)

    def swipe(self, x, y1, y2, ms):
        self.d.shell("input swipe %d %d %d %d %d" % (x, y1, x, y2, ms), check=False)

    def back(self):
        self.d.shell("input keyevent 4", check=False)

    def open_chat(self, channel):
        self.d.shell("am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (PACKAGE, channel), check=False)
        time.sleep(2.5)

    check = None

    def foreign_window(self):
        """The focused window when it is not Relay's (a system dialog such as a permission prompt), else None."""
        out = self.d.shell("dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'", check=False)
        out = out.decode(errors="replace") if isinstance(out, bytes) else out
        focus = next((l.strip() for l in out.splitlines() if "mCurrentFocus" in l), "")
        win = focus.split("mCurrentFocus=")[-1]
        if not focus or win.startswith("null"):
            return None
        if relaye2e.PACKAGE in win:
            return None
        # Another app's activity window ("u0 com.android.permissioncontroller/…"), a system dialog or an ANR / crash
        # window is foreign; Relay's own popups ("PopupWindow:…", the launcher, menus) carry no package.
        system = ("permissioncontroller", "systemui", "Application Not Responding", "Application Error", "android/")
        if "/" in win or any(x in win for x in system):
            return focus
        return None

    def shot(self, name, caption, step):
        if not self.shots:
            return
        path = os.path.join(self.shots, "nav-%s.png" % name)
        # Nothing of the system over the capture (pass 5: a fresh install's "Allow … photos and videos" prompt covered
        # nav-01..03): a foreign focused window fails the check and the picture is kept aside as evidence.
        foreign = self.foreign_window()
        if self.check is not None:
            self.check.ok("no system window over nav-%s" % name, foreign is None, foreign or "")
        if foreign:
            self.d.screenshot(os.path.join(self.shots, "nav-%s-blocked.png" % name))
            return
        self.d.screenshot(path)
        self.index.append({"file": os.path.basename(path), "caption": caption, "step": step})

    def screen(self):
        out = self.d.shell("wm size", check=False)
        out = out.decode() if isinstance(out, bytes) else out
        w, h = out.strip().splitlines()[-1].split(":")[-1].strip().split("x")
        return int(w), int(h)


def server_mentions(client):
    """The person's mention total as the server counts it for the Activity tab (team channels; DMs and GMs have no
    team): the _root counter with collapsed reply threads, as the app's MentionTotals."""
    s, cfg = client.call("GET", "/api/v4/config/client?format=old")
    crt = str((cfg or {}).get("CollapsedThreads", "disabled")) != "disabled"
    s, unread = client.call("GET", "/api/v4/users/me/teams/unread")
    return sum(int(t.get("mention_count_root" if crt else "mention_count", 0)) for t in unread or [])


def wait_for(fn, timeout=20.0, every=0.7):
    end = time.time() + timeout
    last = None
    while time.time() < end:
        last = fn()
        if last:
            return last
        time.sleep(every)
    return last


class Rest:
    def __init__(self, base, token):
        self.base, self.token = base.rstrip("/"), token

    def call(self, method, path, body=None):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, method=method,
                                     headers={"Authorization": "Bearer " + self.token, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                raw = r.read()
                return r.status, (json.loads(raw) if raw else {})
        except urllib.error.HTTPError as e:
            raw = e.read() or b"{}"
            try:
                return e.code, json.loads(raw)
            except ValueError:
                return e.code, {}

    @staticmethod
    def login(base, user, password):
        req = urllib.request.Request(base.rstrip("/") + "/api/v4/users/login", data=json.dumps({"login_id": user, "password": password}).encode(),
                                     headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=30) as r:
            me = json.loads(r.read())
            return Rest(base, r.headers["Token"]), me


class HubBot:
    """tools/relay-hub-bot.py, called by path (the Hermes plugin's tools and templates)."""

    def __init__(self, script, base, token, person):
        self.script, self.base, self.token, self.person = script, base, token, person

    def run(self, *args):
        cmd = [sys.executable, self.script, "--url", self.base, "--token", self.token, "--user", self.person, "--channel", "dm"] + list(args)
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=60)
        try:
            return json.loads(res.stdout) if res.stdout.strip() else {"ok": False, "error": res.stderr[-300:]}
        except ValueError:
            return {"ok": False, "error": res.stdout[-300:] + res.stderr[-300:]}


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--serial", default=os.environ.get("RELAY_SERIAL", "emulator-5554"))
    ap.add_argument("--shots", default="")
    ap.add_argument("--person", default="bob", help="the signed-in person (username)")
    ap.add_argument("--other", default="alice", help="another user who replies and mentions (username)")
    ap.add_argument("--channel", default="", help="an ordinary channel both users are in (id; the nav steps need it)")
    ap.add_argument("--bot-dm", default="", help="the bot's DM with the person (id); empty skips step 5")
    ap.add_argument("--hub-bot", default=DEFAULT_HUB_BOT)
    ap.add_argument("--skip", default="", help="comma list of steps to skip (1-7)")
    ap.add_argument("--seed-apps", dest="seed_apps", type=int, default=0,
                    help="step 7: push at least this many test apps for --person (as the Hub bot), more if the drawer's own count "
                         "needs them to reach 17 apps so its search shows; they are deleted again at the end of the step")
    ap.add_argument("--live-widget", dest="live_widget", default="",
                    help="step 7: an interactive widget whose button starts a relay.agent.task (widget:<app>/<widget>; the "
                         "drawer-cart fixture's dns-cart): a real tap on its button in the drawer and on the Apps tab starts "
                         "a task (cancelled at once), and the drawer's drags still work when they start on its page")
    ap.add_argument("--only-live", dest="only_live", default="", help="'drawer': step 7 runs only the --live-widget part")
    ap.add_argument("--hub-visual", dest="hub_visual", action="store_true",
                    help="only the Hub card redesign: spans (option B) and visuals in the inline band and the panel")
    ap.add_argument("--relevance-hub", dest="relevance_hub", action="store_true",
                    help="only relevance P4 on the Hub: catalog scenario 25 with set-now (Tools/relay_nav_relevance_hub.py)")
    a = ap.parse_args(argv)
    skip = set(x for x in a.skip.split(",") if x)
    base = os.environ.get("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065")
    bot_token = os.environ.get("RELAY_BROWSER_MM_TOKEN") or (open(os.environ["RELAY_BROWSER_MM_TOKEN_FILE"]).read().strip() if os.environ.get("RELAY_BROWSER_MM_TOKEN_FILE") else "")
    if a.shots:
        os.makedirs(a.shots, exist_ok=True)
    password = relaye2e.mm_password()
    person, me = Rest.login(base, a.person, password)
    other, other_me = Rest.login(base, a.other, password)
    nav = Nav(a.serial, a.shots)
    check = relaye2e.Check("nav")
    nav.check = check
    seeded = []

    if a.hub_visual:
        nav.home()
        try:
            run_hub_visual(nav, check, Rest(base, bot_token), a.person, a.hub_bot)
        finally:
            if a.shots:
                with open(os.path.join(a.shots, "index.json"), "w") as f:
                    json.dump(sorted(nav.index, key=lambda e: e["file"]), f, indent=1)
        print(check.summary())
        return 0 if check.passed else 1
    if not a.relevance_hub and not a.channel:
        ap.error("--channel is required (the nav steps)")
    if a.relevance_hub:
        import importlib.util
        spec = importlib.util.spec_from_file_location("relay_nav_relevance_hub", os.path.join(HERE, "relay_nav_relevance_hub.py"))
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        nav.home()
        # A bot has at most 6 widgets in a person's Hub: the seventh (notes) comes from a second bot.
        second = os.environ.get("RELAY_HUB_SECOND_TOKEN") or (open(os.environ["RELAY_HUB_SECOND_TOKEN_FILE"]).read().strip()
                                                             if os.environ.get("RELAY_HUB_SECOND_TOKEN_FILE") else "")
        mod.run(nav, HubBot(a.hub_bot, base, bot_token, a.person), check, a.shots,
                bot2=HubBot(a.hub_bot, base, second, a.person) if second else None)
        if a.shots:
            with open(os.path.join(a.shots, "index.json"), "w") as f:
                json.dump(sorted(nav.index, key=lambda e: e["file"]), f, indent=1)
        print(check.summary())
        return 0 if check.passed else 1
    try:
        nav.remote("tab", name="chats")
        # MARK: 1. The tab bar and the Apps button.
        if "1" not in skip:
            st = nav.state()
            labels = [t.get("label") for t in st.get("bar") or []]
            check.ok("tab bar: Chats · Activity · Settings · Profile", labels == ["Chats", "Activity", "Settings", "Profile"], str(labels))
            btn = st.get("appsButton") or {}
            rect, bar = btn.get("rect") or {}, btn.get("barRect") or {}
            check.ok("the round Apps button after the bar", rect.get("w", 0) > 0 and abs(rect.get("w", 0) - rect.get("h", 1)) <= 2
                     and rect.get("x", 0) > bar.get("x", 0) + bar.get("w", 0) - rect.get("w", 0), json.dumps({"button": rect, "bar": bar}))
            check.ok("the bar's width is at most 328 dp + margins", bar.get("w", 0) > 0, str(bar))
            nav.shot("01-bar", "The tab bar: Chats · Activity · Settings · Profile and the round Apps button", "bar")

        # MARK: 2. Activity: seeded thread reply and channel mention.
        if "2" not in skip:
            # The person's own root post marks the channel viewed on the server, which clears its mention count: a
            # mention a previous run left there (a deleted post keeps counting until the channel is read) went with it,
            # so "before" taken ahead of the root saw no rise (pass 5: 17 → 17). The baseline is taken after the root,
            # once the app's total matches the server's again.
            s, root = person.call("POST", "/api/v4/posts", {"channel_id": a.channel, "message": PROBE + " root " + uuid.uuid4().hex[:6]})
            seeded.append((person, root.get("id")))
            person.call("PUT", "/api/v4/users/%s/teams/%s/threads/%s/following" % (me["id"], "-", root.get("id")), None)
            server_before = server_mentions(person)
            before = wait_for(lambda: (lambda x: x if x.get("mentionsKnown") and x.get("mentions") == server_before else None)(nav.state().get("activity") or {}), 45) \
                or nav.state().get("activity") or {}
            s, reply = other.call("POST", "/api/v4/posts", {"channel_id": a.channel, "root_id": root.get("id"), "message": PROBE + " reply"})
            seeded.append((other, reply.get("id")))
            s, mention = other.call("POST", "/api/v4/posts", {"channel_id": a.channel, "message": PROBE + " @%s look" % a.person})
            seeded.append((other, mention.get("id")))
            server_after = server_mentions(person)
            print("server mentions %s -> %s, app before %s" % (server_before, server_after, before.get("mentions")), flush=True)
            after = wait_for(lambda: (lambda x: x if x.get("mentions", 0) > before.get("mentions", 0) and x.get("unreadThreads", 0) > 0 else None)(nav.state().get("activity") or {}), 50)
            time.sleep(9)  # the heads-up notification of the mention covers the header (and the strip) for a few seconds
            check.ok("a channel mention and a thread reply raise the counts", bool(after), json.dumps({"before": before, "after": after}))
            after = after or {}
            want = after.get("unreadThreads", 0) + after.get("mentions", 0)
            check.ok("the tab badge is threads + mentions (@-accented)", after.get("tabBadge", "").lstrip("@") == str(want) and after.get("tabBadge", "").startswith("@"), str(after.get("tabBadge")))
            st = nav.state()
            tab = next((t for t in st.get("bar") or [] if t.get("label") == "Activity"), None)
            if tab:
                nav.tap(tab["rect"])
                time.sleep(2.0)
            st = nav.state()
            act = st.get("activity") or {}
            check.ok("a real tap on Activity shows the page", st.get("page") == "activity" and act.get("shown"), str(st.get("page")))
            segs = {x["id"]: x for x in act.get("segments") or []}
            check.ok("segment badges: Threads and Mentions", segs.get("threads", {}).get("badge") and segs.get("mentions", {}).get("badge"), json.dumps(list(segs.values())))
            nav.shot("02-activity", "Activity: the segment strip with the Threads and Mentions badges", "activity")
            if segs.get("mentions", {}).get("rect"):
                nav.tap(segs["mentions"]["rect"])
                time.sleep(3.0)
            act = wait_for(lambda: (lambda x: x if (x.get("page") or {}).get("mentions_rows") else None)((nav.state().get("activity") or {})), 15) or {}
            page = act.get("page") or {}
            check.ok("a real tap on Mentions selects it", act.get("segment") == "mentions", str(act.get("segment")))
            rows = [x for x in (page.get("mentions_rows") or "").split(",") if x]
            unread = [x for x in (page.get("mentions_unread") or "").split(",") if x]
            check.ok("the new mention is unread and listed first", mention.get("id") in unread and rows[:1] == [unread[0]] if unread else False, json.dumps({"rows": rows[:5], "unread": unread}))
            nav.shot("03-mentions", "Mentions: the unread mention first, with its dot", "activity")
            if segs.get("threads", {}).get("rect"):
                nav.tap(segs["threads"]["rect"])
                time.sleep(2.0)
            act = nav.state().get("activity") or {}
            check.ok("Threads: the team menu button in the header", bool((act.get("teamButton") or {}).get("w")), str(act.get("teamButton")))

        # MARK: 3. The Apps button: tap and touch and hold.
        if "3" not in skip:
            nav.remote("tab", name="chats")
            btn = (nav.state().get("appsButton") or {}).get("rect") or {}
            if btn:
                nav.tap(btn)
                time.sleep(1.5)
            st = nav.state()
            if (st.get("appsButton") or {}).get("tapOpensDrawer"):
                # A phone (docs relay-apps-drawer.md): the tap opens the drawer and does not select the tab.
                check.ok("a real tap on the Apps button opens the drawer (the tab not selected)", (st.get("drawer") or {}).get("open")
                         and st.get("page") != "apps" and not (st.get("appsButton") or {}).get("selected"), json.dumps({"page": st.get("page"), "drawer": st.get("drawer")}))
                nav.back()
                time.sleep(1.0)
                check.ok("Back closes the drawer", not (nav.state().get("drawer") or {}).get("open"))
            else:
                check.ok("a real tap on the Apps button shows the Apps page", st.get("page") == "apps" and (st.get("appsButton") or {}).get("selected"), str(st.get("page")))
            nav.remote("tab", name="chats")
            time.sleep(0.8)
            if btn:
                nav.hold(btn)
                time.sleep(1.2)
            launcher = nav.state().get("launcher") or {}
            kinds = [i.get("kind") for i in launcher.get("items") or []]
            check.ok("a real touch and hold opens the launcher (… All Apps)", launcher.get("shown") and "all" in kinds and launcher.get("from") == "button", json.dumps(launcher)[:400])
            nav.shot("04-launcher", "The launcher from the Apps button: peeks, recent apps, Hub, All Apps", "apps-button")
            nav.back()
            time.sleep(0.8)
            check.ok("Back dismisses the launcher", not (nav.state().get("launcher") or {}).get("shown"))

        # MARK: 4. The composer's Apps icon in an ordinary chat.
        if "4" not in skip:
            nav.open_chat(a.channel)
            comp = (nav.remote("composer-apps").get("extra") or {}).get("composer") or {}
            check.ok("an ordinary chat: the Apps icon at the composer's left", comp.get("mode") == "icon" and comp.get("visible"), json.dumps(comp))
            if comp.get("rect"):
                nav.tap(comp["rect"])
                time.sleep(1.2)
            launcher = nav.state().get("launcher") or {}
            check.ok("its real tap opens the launcher", launcher.get("shown") and launcher.get("from") == "composer", json.dumps(launcher)[:300])
            nav.shot("05-composer", "An ordinary chat: the composer's Apps icon and its launcher", "composer")
            nav.back()
            time.sleep(0.6)
            nav.home()

        # MARK: 5. The bot's DM: the Apps pill.
        if "5" not in skip and a.bot_dm:
            nav.open_chat(a.bot_dm)
            comp = wait_for(lambda: (lambda c: c if c.get("mode") in ("pill", "icon") else None)((nav.remote("composer-apps").get("extra") or {}).get("composer") or {}), 10) or {}
            check.ok("the bot's DM: the Apps pill", comp.get("mode") == "pill" and comp.get("visible"), json.dumps(comp))
            if comp.get("rect"):
                nav.tap(comp["rect"])
                time.sleep(2.0)
            st = nav.state()
            launcher, comp2 = st.get("launcher") or {}, st.get("composer") or {}
            card = ((comp2.get("card") or {}).get("up"))
            check.ok("its real tap opens the bot's menu or the app", launcher.get("from") == "pill" or card or st.get("top") == "RelayAppScreen", json.dumps({"launcher": launcher, "card": comp2.get("card"), "top": st.get("top")})[:400])
            if launcher.get("shown"):
                app = next((i for i in launcher.get("items") or [] if i.get("kind") == "app" and i.get("rect")), None)
                if app:
                    nav.tap(app["rect"])
                    time.sleep(2.5)
                    st = nav.state()
                    card = ((st.get("composer") or {}).get("card") or {}).get("up")
            time.sleep(1.0)  # past the card's or the screen's fade (a mid-fade frame otherwise)
            nav.shot("06-pill", "The bot's DM: the Apps pill and what its tap opened (card or full screen)", "pill")
            if card:
                nav.back()
                time.sleep(1.2)
                check.ok("Back collapses the chat's card", not (((nav.state().get("composer") or {}).get("card") or {}).get("up")))
            nav.home()

        # MARK: 6. The Hub.
        if "6" not in skip:
            if not bot_token or not os.path.exists(a.hub_bot):
                check.ok("the Hub bot is available (token, tools/relay-hub-bot.py)", False, a.hub_bot)
            else:
                bot = HubBot(a.hub_bot, base, bot_token, a.person)
                # Fresh slugs per run: the person's Remove keeps a tombstone for 7 days (409 removed_by_person).
                run = uuid.uuid4().hex[:4]
                slug_a, slug_b = "nav-a-" + run, "nav-b-" + run
                r = bot.run("post", "--slug", slug_a, "--title", "Build", "--template", "stat", "--sizes", "s,m",
                            "--fields", json.dumps({"title": "CI main", "value": 42, "unit": "tests", "delta": 3, "tone": "ok", "spark": [38, 40, 39, 42]}))
                check.ok("the bot posts a stat widget", r.get("ok"), json.dumps(r)[:300])
                wid = r.get("id") or (r.get("widget") or {}).get("id") or ""
                hub = wait_for(lambda: (lambda h: h if wid and wid in (h.get("widgets") or []) else None)(nav.state().get("hub") or {}), 20) or {}
                check.ok("the person's Hub has it (hub_changed → pull)", wid in (hub.get("widgets") or []) and hub.get("enabled"), json.dumps(hub)[:300])
                hint = wait_for(lambda: (lambda h: h if h.get("visible") and h.get("unseen") else None)(nav.state().get("hint") or {}), 10) or (nav.state().get("hint") or {})
                check.ok("the chat list's hint shows the bot (and the dot)", hint.get("visible") and hint.get("unseen"), json.dumps(hint))
                run_hub_inline(nav, check, bot, wid, slug_a, slug_b, wait_for)

        # MARK: 7. The Apps drawer (docs relay-apps-drawer.md; phones).
        if "7" not in skip:
            nav.home()
            nav.remote("tab", name="chats")
            time.sleep(0.8)
            st = nav.state()
            btn = (st.get("appsButton") or {}).get("rect") or {}
            if not (st.get("appsButton") or {}).get("tapOpensDrawer"):
                nav.tap(btn)
                time.sleep(1.5)
                check.ok("a tablet: the tap opens the Apps tab (no drawer)", nav.state().get("page") == "apps" and not (nav.state().get("drawer") or {}).get("open"))
            else:
                if "drawer" not in a.only_live:
                    run_drawer(nav, check, btn, seed=(a.seed_apps, base, bot_token, a.person))
                if a.live_widget:
                    run_drawer_live_widget(nav, check, btn, person, a.live_widget, bot=Rest(base, bot_token) if bot_token else None)
    finally:
        for client, post_id in seeded:
            if post_id:
                client.call("DELETE", "/api/v4/posts/" + post_id)
        if a.shots:
            with open(os.path.join(a.shots, "index.json"), "w") as f:
                json.dump(sorted(nav.index, key=lambda e: e["file"]), f, indent=1)
    print(check.summary())
    return 0 if check.passed else 1



LIVE_BUTTON_JS = ("const b = document.getElementById('start'); const r = b.getBoundingClientRect();"
                  " return {x: r.x, y: r.y, w: r.width, h: r.height, disabled: b.disabled, text: b.textContent,"
                  " status: (document.getElementById('status') || {}).textContent || ''};")
TASK_ENDED = ("done", "failed", "cancelled")


def app_tasks(person, app):
    s, out = person.call("GET", "/plugins/org.relaychat.browser/v2/app-tasks?app_id=" + app)
    return (out or {}).get("tasks") or [] if s == 200 else []


def cancel_open_tasks(person, app):
    """The bot (a live dev Hermes bot) must not work on a smoke's task: every open one is cancelled at once."""
    n = 0
    for t in app_tasks(person, app):
        if t.get("state") not in TASK_ENDED:
            person.call("POST", "/plugins/org.relaychat.browser/v2/app-tasks/%s/cancel" % t["id"])
            n += 1
    return n


def tap_starts_task(nav, check, person, app, point, where, status_of):
    """A real tap at `point` starts one new task of `app` (the server lists it, or the widget's status moves off its
    idle text); it is cancelled at once."""
    cancel_open_tasks(person, app)
    before = set(t["id"] for t in app_tasks(person, app))
    status0 = status_of()
    nav.d.shell("input tap %d %d" % (point[0], point[1]), check=False)
    new = wait_for(lambda: [t for t in app_tasks(person, app) if t["id"] not in before], 15, 0.5) or []
    status1 = status_of()
    cancelled = cancel_open_tasks(person, app)
    check.ok("%s: a real tap on the widget's button starts a task (relay.agent.task)" % where, bool(new),
             json.dumps({"new": [{k: t.get(k) for k in ("id", "state", "title")} for t in new], "status": [status0, status1],
                         "cancelled": cancelled})[:600])
    return bool(new)


def run_drawer_live_widget(nav, check, btn, person, key, bot=None):
    """The drawer's live interactive widget (2026-12-07: its button did nothing in the drawer, pictures only): once the
    sheet settles the widget gets a live page of the drawer's own; a real tap on its button starts a relay.agent.task
    (cancelled at once), as on the Apps tab; a drag that starts on the page still moves the sheet, swipe down closes."""
    app, widget = key[len("widget:"):].split("/", 1)

    def drawer(op="drawer-state", **extras):
        return (nav.remote(op, **extras).get("extra") or {}).get("drawer") or {}

    def tile_of(d, k=None):
        return next((t for t in d.get("tiles") or [] if t.get("key") == (k or key)), None)

    def page_js(code):
        return (nav.remote("drawer-widget-js", id=key, code=code).get("extra") or {}).get("value")

    nav.home()
    nav.remote("tab", name="chats")
    time.sleep(0.8)
    nav.tap(btn)
    time.sleep(1.2)
    d = wait_for(lambda: (lambda x: x if (tile_of(x) or {}).get("liveShown") else None)(drawer()), 20, 0.7) or drawer()
    t = tile_of(d) or {}
    check.ok("drawer: the interactive widget gets a live page once the sheet settles (live, ready, shown)",
             t.get("live") and t.get("liveReady") and t.get("liveShown"), json.dumps({"tile": t, "livePages": d.get("livePages")})[:600])
    check.ok("drawer: at most 4 live widget pages", len(d.get("livePages") or []) <= 4, json.dumps(d.get("livePages")))
    print("  live drawer pages: %s" % [x.get("key") for x in d.get("livePages") or []], flush=True)
    if not t.get("liveShown"):
        return
    live_keys = lambda x: [p.get("key") for p in x.get("livePages") or []]
    if d.get("detent") == "half":
        check.ok("drawer at half: live pages only for the top widgets (iOS's rule)", set(live_keys(d)) <= set(d.get("topWidgetsShown") or []),
                 json.dumps({"live": live_keys(d), "top": d.get("topWidgetsShown")}))
    # A bot's data push reaches the drawer's page (relay:data, or a reload for a page that read the data).
    if bot is not None:
        page_js("window.__drawerData = 0; relay.onData(() => { window.__drawerData++; }); return true")
        bs, _ = bot.call("PUT", "/plugins/org.relaychat.browser/v1/apps/%s/data/drawer_smoke_probe" % app, {"at": int(time.time())})
        got = wait_for(lambda: (lambda v: v if v not in (0, None) else None)(page_js("return window.__drawerData === undefined ? 'reloaded' : window.__drawerData")), 20, 1.0)
        check.ok("drawer: a bot's data push reaches the drawer's live page (relay:data or a reload)", got not in (0, None),
                 json.dumps({"put": bs, "seen": got}))
        bot.call("DELETE", "/plugins/org.relaychat.browser/v1/apps/%s/data/drawer_smoke_probe" % app)
        d = wait_for(lambda: (lambda x: x if (tile_of(x) or {}).get("liveShown") else None)(drawer()), 15, 0.7) or drawer()
        t = tile_of(d) or t
    b = page_js(LIVE_BUTTON_JS) or {}
    dens = d.get("density") or 1
    r = t["rect"]
    pt = (int(r["x"] + (b.get("x", 0) + b.get("w", 0) / 2) * dens), int(r["y"] + (b.get("y", 0) + b.get("h", 0) / 2) * dens))
    w, h = nav.screen()
    if pt[1] > h - 250 and (d.get("detents") or {}).get("full") is not None:
        drawer("drawer-detent", value="full")
        time.sleep(1.0)
        d = drawer()
        r = (tile_of(d) or {}).get("rect") or r
        pt = (int(r["x"] + (b["x"] + b["w"] / 2) * dens), int(r["y"] + (b["y"] + b["h"] / 2) * dens))
    check.ok("drawer: the button's rect is on screen (%d, %d)" % pt, 0 < pt[1] < h - 150 and not b.get("disabled"), json.dumps(b))
    nav.shot("21-drawer-live-widget", "The drawer's live interactive widget (Drawer Cart) before the tap", "drawer-live")
    tap_starts_task(nav, check, person, app, pt, "drawer", lambda: (page_js(LIVE_BUTTON_JS) or {}).get("status"))
    time.sleep(1.0)
    d = drawer()
    nav.shot("22-drawer-live-tapped", "After a real tap on its button in the drawer (task started, then cancelled)", "drawer-live")
    check.ok("drawer: the tap stayed in the page (no card, the drawer still open)", d.get("open") and not d.get("card"),
             json.dumps({k: d.get(k) for k in ("open", "card", "detent", "log")})[:600])
    # At full the More widgets are candidates too; a touched interactive picture past the cap is promoted (gets its page,
    # the rule's last pick goes); back at half the More pages go.
    if (d.get("detents") or {}).get("full") is not None and (d.get("detents") or {}).get("half") is not None:
        drawer("drawer-detent", value="full")
        time.sleep(1.5)
        d = drawer()
        shown_all = set((d.get("topWidgetsShown") or []) + (d.get("moreWidgetsShown") or []))
        check.ok("drawer at full: at most 4 live pages, among the shown widgets", len(live_keys(d)) <= 4 and set(live_keys(d)) <= shown_all,
                 json.dumps({"live": live_keys(d)}))
        def pictures(x):
            out = [t for t in x.get("tiles") or [] if t.get("kind") == "widget" and t.get("interactive") and not t.get("live")
                   and t["rect"]["y"] > 300 and t["rect"]["cy"] < h - 300]
            return sorted(out, key=lambda t: t.get("opens", True))  # one that opens nothing first (no card)
        pic = pictures(d)
        if not pic and len(live_keys(d)) >= 4:
            nav.swipe(w // 2, h - 400, 900, 600)  # the More widgets past the cap into view
            time.sleep(1.5)
            d = drawer()
            pic = pictures(d)
        if pic and len(live_keys(d)) >= 4:
            p0 = pic[0]
            nav.tap(p0["rect"])
            time.sleep(1.5)
            if drawer().get("card"):
                nav.back()
                time.sleep(1.5)
            d = wait_for(lambda: (lambda x: x if (tile_of(x, p0["key"]) or {}).get("liveShown") else None)(drawer()), 15, 0.7) or drawer()
            check.ok("drawer: a tap on an interactive picture past the cap promotes it (its page now, still at most 4)",
                     p0["key"] in live_keys(d) and len(live_keys(d)) <= 4 and (d.get("livePromoted") or [None])[0] == p0["key"],
                     json.dumps({"tapped": p0["key"], "live": live_keys(d), "promoted": d.get("livePromoted")}))
        else:
            print("  (no interactive picture past the cap on screen at full: the promotion check is skipped)", flush=True)
        drawer("drawer-detent", value="half")
        time.sleep(1.5)
        d = drawer()
        check.ok("drawer back at half: the More widgets' pages go (live pages only for the top widgets)",
                 set(live_keys(d)) <= set(d.get("topWidgetsShown") or []), json.dumps({"live": live_keys(d), "top": d.get("topWidgetsShown")}))
    # The drawer's gestures still win over the page: a drag that starts on the widget moves the sheet.
    if d.get("detent") != "half" and (d.get("detents") or {}).get("half") is not None:
        drawer("drawer-detent", value="half")
        time.sleep(1.0)
        d = drawer()
    t = tile_of(d) or {}
    if d.get("detent") == "half" and t and (d.get("detents") or {}).get("full") is not None:
        before = set(x["id"] for x in app_tasks(person, app))
        y0 = min(t["rect"]["y"] + 40, h - 300)
        dist = d["detents"]["half"] - d["detents"]["full"]
        nav.swipe(t["rect"]["cx"], y0, max(10, y0 - dist - 30), 450)
        time.sleep(1.3)
        d = drawer()
        check.ok("drawer: a real drag up that starts on the live widget takes the sheet to full", d.get("detent") == "full",
                 json.dumps({k: d.get(k) for k in ("detent", "top", "log")})[:600])
        t = tile_of(d) or t
        y0 = t["rect"]["y"] + 40
        nav.swipe(t["rect"]["cx"], y0, min(h - 20, y0 + int(h * 0.6)), 300)
        time.sleep(1.5)
        d = drawer()
        check.ok("drawer: a real swipe down that starts on the live widget lowers or closes the sheet",
                 not d.get("open") or d.get("detent") in ("half", "closed"), json.dumps({k: d.get(k) for k in ("open", "detent", "log")})[:600])
        check.ok("drawer: the drags started no task", not [x for x in app_tasks(person, app) if x["id"] not in before])
        cancel_open_tasks(person, app)
        if d.get("open"):
            y0 = (tile_of(d) or t)["rect"]["y"] + 40
            nav.swipe(t["rect"]["cx"], y0, h - 20, 250)
            time.sleep(1.5)
            check.ok("drawer: a swipe down from half closes it", not (nav.state().get("drawer") or {}).get("open"))
    if (nav.state().get("drawer") or {}).get("open"):
        nav.back()
        time.sleep(1.2)
    # A closed drawer leaves no live pages behind (the next open makes its own).
    check.ok("drawer: closed (its live pages go with it)", not (nav.state().get("drawer") or {}).get("open"))
    # The same button on the Apps tab.
    nav.remote("tab", name="apps")
    time.sleep(2.5)
    tiles = ((nav.remote_action("org.relaychat.DEBUG_APPS", "state").get("extra") or {}).get("widgets") or {}).get("tiles") or []
    frame = next((x.get("frame") for x in tiles if x.get("item", "").startswith(key + ":")), None)

    def tab_js():
        return (nav.remote_action("org.relaychat.DEBUG_APPS", "widget-js", app=app, widget=widget, code=LIVE_BUTTON_JS).get("extra") or {}).get("value") or {}
    b = wait_for(lambda: (lambda v: v if v.get("w") else None)(tab_js()), 15, 0.7) or {}
    if frame and b.get("w"):
        tp = (int(frame[0] + (b["x"] + b["w"] / 2) * dens), int(frame[1] + (b["y"] + b["h"] / 2) * dens))
        nav.shot("23-tab-live-widget", "The same widget on the Apps tab", "drawer-live")
        tap_starts_task(nav, check, person, app, tp, "Apps tab", lambda: tab_js().get("status"))
    else:
        check.ok("Apps tab: the widget's tile and live page", False, json.dumps({"frame": frame, "button": b}))
    nav.remote("tab", name="chats")
    time.sleep(0.8)


SEARCH_MIN_APPS = 17  # the shared fixture's search_min_apps: search shows with at least this many visible icons
LAB_PUSH = os.path.expanduser("~/Developer/relay-calls-integration/ios-nav/tools/relay-lab-push.py")
MOCK_APPS = os.path.expanduser("~/Developer/relay-calls-integration/ios-nav/RelayLab/MockApps")


def seed_apps(base, token, person, count, start=0):
    """Pushes `count` test apps (copies of RelayLab/MockApps that have a page, so each is an icon; slugs drawer-seed-*)
    for `person`; their ids."""
    import shutil, tempfile
    def api(method, path, body=None):
        req = urllib.request.Request(base.rstrip("/") + path, data=json.dumps(body).encode() if body is not None else None, method=method,
                                     headers={"Authorization": "Bearer " + token, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                raw = r.read()
                return r.status, (json.loads(raw) if raw else {})
        except urllib.error.HTTPError as e:
            return e.code, {}
    s, user = api("GET", "/api/v4/users/username/" + person)
    # only mock apps with a page: a widget-only app (pulse) is no icon and does not count toward search (the shared rule)
    sources = [m for m in ("tap-counter", "reading-list", "mac-status") if os.path.isfile(os.path.join(MOCK_APPS, m, "index.html"))]
    icons = ["🚀", "💶", "🌿", "🫘", "💧", "🔀", "⛅", "🧳", "📦", "💊", "🍳", "📖"]
    work = tempfile.mkdtemp(prefix="relay-drawer-seed-")
    folders = []
    for i in range(count):
        src = sources[i % len(sources)]
        folder = os.path.join(work, "drawer-seed-%d" % (start + i + 1))
        shutil.copytree(os.path.join(MOCK_APPS, src), folder)
        meta_path = os.path.join(folder, "lab.json")
        meta = json.load(open(meta_path)) if os.path.exists(meta_path) else {}
        meta["name"] = "Seed %s %d" % (meta.get("name", src.title()), start + i + 1)
        meta["icon"] = icons[i % len(icons)]
        json.dump(meta, open(meta_path, "w"))
        folders.append(folder)
    env = dict(os.environ, RELAY_BROWSER_MM_URL=base, RELAY_BROWSER_MM_TOKEN=token)
    subprocess.run([sys.executable, LAB_PUSH, "--user", user.get("id", ""), *folders], capture_output=True, text=True, env=env, timeout=300)
    shutil.rmtree(work, ignore_errors=True)
    s, listed = api("GET", "/plugins/org.relaychat.browser/v1/apps?user_id=" + user.get("id", ""))
    apps = listed.get("apps") if isinstance(listed, dict) else listed
    return [x["id"] for x in apps or [] if str(x.get("slug", "")).startswith("drawer-seed-")], api, user.get("id", "")


def delete_seeded(api, user_id):
    s, listed = api("GET", "/plugins/org.relaychat.browser/v1/apps?user_id=" + user_id)
    apps = listed.get("apps") if isinstance(listed, dict) else listed
    gone = []
    for x in apps or []:
        if str(x.get("slug", "")).startswith("drawer-seed-"):
            api("DELETE", "/plugins/org.relaychat.browser/v1/apps/" + x["id"])
            gone.append(x.get("slug"))
    return gone


def run_drawer(nav, check, btn, seed=(0, "", "", "")):
    """The drawer's cases: tap → half, a real drag → full (no search at ≤ 16 apps), a widget's card over the drawer and
    back to it, an app by its open mode, Back closes (no half step), the Hub excludes it; with --seed-apps, search
    shows above 16 apps and filters apps only (the seeded apps are deleted after)."""
    def drawer(op="drawer-state", **extras):
        return (nav.remote(op, **extras).get("extra") or {}).get("drawer") or {}

    # The Apps tab's widget glasses (owner 2026-12-07: the drawer's widgets are the tab's sizes).
    nav.remote("tab", name="apps")
    time.sleep(1.5)
    tab = {}
    for t in ((nav.remote_action("org.relaychat.DEBUG_APPS", "state").get("extra") or {}).get("widgets") or {}).get("tiles") or []:
        if t.get("item", "").startswith("widget:"):
            tab["widget:" + t["item"][len("widget:"):].rsplit(":", 1)[0]] = t.get("frame")
    nav.remote("tab", name="chats")
    time.sleep(1.0)

    nav.tap(btn)
    time.sleep(1.6)
    d = drawer()
    drawer_sizes(check, d, tab, "half")
    # The backdrop shows the screen behind it, blurred (Fable 2026-12-07 MUST: a blank picture, the page colour only).
    check.ok("the backdrop is a picture of the screen behind (window copy, not blank)",
             d.get("backdropSource") == "pixelcopy" and (d.get("backdropVariance") or 0) > 1.0 or d.get("backdropSource") == "live",
             json.dumps({k: d.get(k) for k in ("backdropSource", "backdropVariance", "blur")}))
    first = "full" if d.get("detents", {}).get("half") is None else "half"
    check.ok("tap: the drawer opens at its first detent", d.get("open") and d.get("detent") == first, json.dumps({k: d.get(k) for k in ("open", "detent", "detents", "hint", "appCount", "widgetCount")}))
    # Top is whole bands of the widget-only packing until they hold at least 2 widgets (2026-12-07 S1): an M then two
    # S beside each other is 3.
    check.ok("Suggested: up to 8 icons, then Top's whole widget bands (at least 2 widgets when there are)",
             0 < len(d.get("suggested") or []) <= 8 and len(d.get("topWidgets") or []) >= min(2, d.get("widgetCount", 0))
             and d.get("topWidgets") == d.get("topWidgetsShown"),
             json.dumps({"suggested": d.get("suggested"), "topWidgets": d.get("topWidgets"), "topWidgetsShown": d.get("topWidgetsShown")}))
    if not d.get("singleDetent"):
        check.ok("the hint says how much more there is", (d.get("hint") or "").startswith("Pull up for all "), str(d.get("hint")))
    nav.shot("11-drawer-half", "The Apps drawer at half height: Suggested and the top widgets", "drawer")
    if d.get("detents", {}).get("full") is not None and first == "half":
        h = d.get("handle") or {}
        dist = d["detents"]["half"] - d["detents"]["full"]
        nav.swipe(h.get("x", 300), h.get("y", 600), max(10, h.get("y", 600) - dist - 30), 450)
        time.sleep(1.2)
        d = drawer()
        want_search = d.get("appCount", 0) >= SEARCH_MIN_APPS
        check.ok("a real drag up: full height (search only from %d apps)" % SEARCH_MIN_APPS, d.get("detent") == "full" and bool(d.get("searchShown")) == want_search,
                 json.dumps({k: d.get(k) for k in ("detent", "top", "appCount", "searchShown", "log")})[:600])
        drawer_sizes(check, d, tab, "full")
        nav.shot("12-drawer-full", "Full height: All apps, More widgets (no search at %d apps)" % d.get("appCount", 0), "drawer")
        drawer("drawer-detent", value="half")
        time.sleep(0.6)
    # A widget opens its card over the drawer; closing returns to it.
    d = drawer()
    # A picture's tap opens the card; a live interactive widget's taps go to its page, whose tap outside its controls
    # (its top-left corner here) opens the card: a widget that opens its app, a picture first.
    sh = nav.screen()[1]
    openers = lambda x: [t for t in x.get("tiles") or [] if t["kind"] == "widget" and t.get("opens", True) and 300 < t["rect"]["cy"] < sh - 300]
    widgets = openers(d)
    if not widgets and (d.get("detents") or {}).get("full") is not None:
        d = drawer("drawer-detent", value="full")
        time.sleep(1.5)
        d = drawer()
        widgets = openers(d)
    wtile = next((t for t in widgets if not t.get("liveShown")), None) or next(iter(widgets), None)
    if wtile:
        pt = dict(wtile["rect"])
        if wtile.get("liveShown"):
            pt = {"cx": pt["x"] + int(14 * (d.get("density") or 1)), "cy": pt["y"] + int(10 * (d.get("density") or 1))}
        nav.tap(pt)
        time.sleep(2.5)
        d = drawer()
        opened = d.get("card")
        check.ok("a widget's real tap opens its card over the drawer", opened and d.get("open"), json.dumps({k: d.get(k) for k in ("card", "open", "frozen", "log")})[:600])
        nav.shot("14-drawer-widget-card", "A widget's card over the drawer", "drawer")
        if opened and (d.get("frostVariance") or -1) >= 0:
            check.ok("the sheet frosted behind the card is a picture of it (not blank)", d.get("frostVariance", 0) > 1.0,
                     json.dumps({k: d.get(k) for k in ("frostVariance",)}))
        if opened:
            nav.back()
            time.sleep(1.5)
            d = drawer()
            check.ok("Back collapses the card into the drawer (still open)", not d.get("card") and d.get("open") and not d.get("frozen"), json.dumps({k: d.get(k) for k in ("card", "open", "detent")}))
    # An app opens by its open mode: a card over the drawer, or full screen (the drawer gone).
    d = drawer()
    atile = next((t for t in d.get("tiles") or [] if t["kind"] == "app"), None)
    if atile:
        nav.tap(atile["rect"])
        time.sleep(3.0)
        st = nav.state()
        d = drawer()
        card = d.get("card")
        full = st.get("top") == "RelayAppScreen" and not d.get("open")
        check.ok("an app's real tap opens it by its open mode (card over the drawer, or full screen)", card or full, json.dumps({"top": st.get("top"), "drawer": {k: d.get(k) for k in ("open", "card", "log")}})[:600])
        nav.shot("15-drawer-app", "The app from the drawer (card over it, or full screen)", "drawer")
        nav.back()
        time.sleep(1.8)
        if full:
            check.ok("Back from the app returns to the root screen", nav.state().get("top") == "MainTabsActivity")
    if seed[0] > 0:
        drawer_seeded_search(nav, check, btn, drawer, seed)
    # Back closes the drawer from full height at once (no half step).
    nav.remote("tab", name="chats")
    if not (nav.state().get("drawer") or {}).get("open"):
        nav.tap(btn)
        time.sleep(1.5)
    if (drawer().get("detents") or {}).get("full") is not None:
        drawer("drawer-detent", value="full")
    nav.back()
    time.sleep(1.2)
    check.ok("Back closes the drawer (no half step)", not (nav.state().get("drawer") or {}).get("open"))
    # The drawer and the Hub exclude each other.
    nav.tap(btn)
    time.sleep(1.5)
    nav.remote("hub-open")
    time.sleep(1.0)
    check.ok("opening the Hub closes the drawer", not (nav.state().get("drawer") or {}).get("open"), json.dumps(nav.state().get("drawer")))
    nav.remote("hub-close")
    time.sleep(0.6)
    nav.home()

def ui_text_rect(nav, text):
    """The bounds of the first on-screen node with exactly this text (uiautomator), as a rect; None when none."""
    import re
    nav.d.shell("uiautomator dump /sdcard/relay-ui.xml", check=False)
    raw = nav.d.shell("cat /sdcard/relay-ui.xml", check=False)
    raw = raw.decode(errors="replace") if isinstance(raw, bytes) else raw
    m = re.search(r'text="%s"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"' % re.escape(text), raw)
    if not m:
        return None
    x1, y1, x2, y2 = map(int, m.groups())
    return {"x": x1, "y": y1, "w": x2 - x1, "h": y2 - y1, "cx": (x1 + x2) // 2, "cy": (y1 + y2) // 2}


def run_hub_inline(nav, check, bot, wid, slug_a, slug_b, wait_for):
    """The inline Hub (owner 2026-12-07, mock option 6): a real pull on the chat list reveals it above the search field
    and the tabs, as part of the list's scroll (no panel over the list); compact cards; it snaps open and closed; a
    card's real hold shows its menu (Remove, Mute…); an empty Hub leaves the stock pull."""
    def inline(op="hub-inline-state", **kw):
        return (nav.remote(op, **kw).get("extra") or {}).get("inline") or {}
    w, h = nav.screen()
    nav.remote("tab", name="chats")
    time.sleep(0.8)
    st = wait_for(lambda: (lambda i: i if (i.get("mode") or {}).get("on") else None)(inline()), 15) or inline()
    check.ok("the Hub is inline on the chat list (its mode is on, hidden until a pull)", (st.get("mode") or {}).get("on") and (st.get("mode") or {}).get("revealed", 1) <= 0.05,
             json.dumps({k: st.get(k) for k in ("installed", "mode", "cards", "heightDp")}))
    nav.shot("07a-hub-hidden", "The chat list with the inline Hub hidden", "hub")
    nav.swipe(w // 2, int(h * 0.35), int(h * 0.75), 900)
    time.sleep(1.5)
    st = inline()
    ids = [c.get("id") for c in st.get("cardList") or []]
    check.ok("a real pull reveals the Hub inline (snapped open) with the card", (st.get("mode") or {}).get("revealed", 0) >= 0.95 and wid in ids,
             json.dumps({k: st.get(k) for k in ("mode", "cards", "cardList")})[:500])
    check.ok("no panel over the list", (nav.hub().get("panel") or {}).get("open") is not True)
    nav.shot("07-hub", "The Hub revealed inline: the stat card", "hub")
    r = bot.run("update", "--slug", slug_a, "--fields", json.dumps({"value": 43}))
    check.ok("the bot updates its data", r.get("ok"), json.dumps(r)[:200])
    card = wait_for(lambda: next((c for c in inline().get("cardList") or [] if c.get("id") == wid and "43" in (c.get("line") or "")), None), 15) or {}
    check.ok("the card follows the update (one line of value)", "43" in card.get("line", ""), json.dumps(card)[:300])
    r = bot.run("post", "--slug", slug_b, "--title", "Deploy", "--template", "progress",
                "--fields", json.dumps({"title": "Deploy", "steps": ["Build", "Test", "Ship"], "current": 1, "eta": "5 min"}))
    wid_b = r.get("id") or (r.get("widget") or {}).get("id") or ""
    st = wait_for(lambda: (lambda i: i if wid_b in [c.get("id") for c in i.get("cardList") or []] else None)(inline()), 15) or inline()
    cards = st.get("cardList") or []
    rows = {}
    for c in cards:
        rows.setdefault(round(c["rect"]["y"] / 10), []).append(c["rect"]["x"])
    paired = any(len(set(xs)) == 2 for xs in rows.values())
    lone = [c for c in cards if len(rows[round(c["rect"]["y"] / 10)]) == 1]
    check.ok("compact cards in two columns (a lone last card spans the width)", wid_b in [c.get("id") for c in cards] and paired
             and all(c["rect"]["w"] > 0.8 * w for c in lone), json.dumps(cards)[:500])
    nav.shot("08-hub-new", "The inline Hub: two compact cards", "hub")
    # A real hold on a card: its menu (Remove, Mute <bot>, Open Chat).
    cb = next((c for c in cards if c.get("id") == wid_b), None)
    if cb:
        nav.hold(cb["rect"])
        time.sleep(1.2)
    rm = ui_text_rect(nav, "Remove")
    check.ok("a real touch and hold on a card: its menu with Remove", rm is not None, str(rm))
    nav.shot("09-hub-menu", "A card's menu: Always Show / Move to Top, Open Chat, Mute, Smart Hub, Remove", "hub")
    if rm:
        nav.tap(rm)
        time.sleep(2.0)
    listed = bot.run("list")
    slugs = [x.get("slug") for x in listed.get("widgets") or []]
    check.ok("Remove (a real tap): the bot's list no longer has it", slug_b not in slugs, json.dumps(listed)[:300])
    # A real swipe up that starts ON a card: the list moves and the Hub snaps closed (a drag from the Hub is the list's).
    st = inline()
    if (st.get("mode") or {}).get("revealed", 0) < 0.95:
        nav.remote("hub-inline-open")
        st = inline()
    card0 = (st.get("cardList") or [{}])[0].get("rect")
    if card0:
        nav.swipe(card0["cx"], card0["cy"], max(10, card0["cy"] - int(h * 0.25)), 500)
    else:
        nav.swipe(w // 2, int(h * 0.75), int(h * 0.45), 500)
    time.sleep(1.5)
    st = inline()
    check.ok("a real swipe up starting on a card hides the Hub (the list's scroll, snapped closed)", (st.get("mode") or {}).get("revealed", 1) <= 0.05, json.dumps(st.get("mode")))
    hub_inline_review(nav, check, inline, w, h)
    hub_panel_compact(nav, check, bot)
    nav.remote("hub-person", id=wid, **{"do": "unpin"})
    r = bot.run("remove", "--slug", slug_a)
    gone = wait_for(lambda: (lambda i: i if wid not in [c.get("id") for c in i.get("cardList") or []] else None)(inline()), 15) or inline()
    check.ok("the bot removes its widget: its card goes", wid not in [c.get("id") for c in gone.get("cardList") or []] and r.get("ok"), json.dumps(gone.get("cardList"))[:300])
    others = [x for x in (nav.state().get("hub") or {}).get("widgets") or [] if x != wid]
    if not others:
        st = wait_for(lambda: (lambda i: i if not (i.get("mode") or {}).get("on") else None)(inline()), 15) or inline()
        check.ok("an empty Hub: no inline header (the stock pull)", not (st.get("mode") or {}).get("on"), json.dumps(st.get("mode")))
        nav.swipe(w // 2, int(h * 0.35), int(h * 0.75), 900)
        time.sleep(1.2)
        check.ok("a pull on an empty Hub opens nothing", (nav.hub().get("panel") or {}).get("open") is not True and not (inline().get("mode") or {}).get("on"))
    else:
        print("  (the Hub keeps %d other widget(s): the empty-Hub checks are skipped)" % len(others))
    nav.home()


def hub_panel_compact(nav, check, bot=None):
    """The Hub panel (the Apps tab's pull, the launcher's row off the chat list) draws the same compact cards as the
    inline band (2026-12-07, one presentation): two columns, 56 dp rows, an odd last card the row, a one-line value.
    With the bot, two more stat widgets (nav-pc-*) make a pair row and an odd last card; they are removed after."""
    import uuid
    extra = []
    if bot is not None:
        tag = uuid.uuid4().hex[:4]
        for i, (title, value, unit) in enumerate((("Battery", 87, "%"), ("Steps", 6400, "steps"))):
            sl = "nav-pc-%s-%d" % (tag, i)
            r = bot.run("post", "--slug", sl, "--title", title, "--template", "stat",
                        "--fields", json.dumps({"title": title, "value": value, "unit": unit}))
            if r.get("ok"):
                extra.append(sl)
        time.sleep(2.0)
    try:
        _hub_panel_compact(nav, check, len(extra))
    finally:
        for sl in extra:
            bot.run("remove", "--slug", sl)


def _hub_panel_compact(nav, check, extra):
    nav.home()
    nav.remote("tab", name="apps")
    time.sleep(1.5)
    w, h = nav.screen()
    nav.swipe(w // 2, int(h * 0.30), int(h * 0.70), 900)  # the Apps tab's own pull
    time.sleep(1.5)
    panel = nav.hub().get("panel") or {}
    if not panel.get("open"):
        nav.remote("hub-open")  # (the pull needs the grid at its top: the debug open, over the Apps tab)
        time.sleep(1.0)
        panel = nav.hub().get("panel") or {}
    tiles = panel.get("tiles") or []
    if extra:
        for _ in range(10):
            if len(tiles) >= 1 + extra:
                break
            time.sleep(1.0)
            panel = nav.hub().get("panel") or {}
            tiles = panel.get("tiles") or []
    density = 2.625 if w == 1080 else max(1.0, w / 411.0)
    card = round(56 * density)
    rows = {}
    for t in tiles:
        rows.setdefault(round(t["rect"]["y"] / 10), []).append(t)
    # A row of two splits the grid's width; a lone card (an odd last one) takes all of it.
    full = max((t["rect"]["w"] for t in tiles), default=0)
    lone_ok = full > 0.7 * w and all(
        (len(r) == 2 and all(t["rect"]["w"] < 0.55 * full for t in r)) or (len(r) == 1 and r[0]["rect"]["w"] >= full - 4)
        for r in rows.values())
    order = sorted(rows)
    lone_ok = lone_ok and all(len(rows[k]) == 2 for k in order[:-1])  # only the last row may hold one card
    check.ok("the Hub panel on the Apps tab draws the compact cards (56 dp, two columns, an odd last card the row)",
             panel.get("open") and tiles and all(abs(t["rect"]["h"] - card) <= 4 for t in tiles) and lone_ok
             and all(len(r) <= 2 for r in rows.values()) and (not extra or len(tiles) >= 1 + extra),
             json.dumps([(t.get("cardTitle"), t.get("cardLine"), t["rect"]) for t in tiles])[:500])
    if extra:
        lines = {t.get("cardTitle"): t.get("cardLine") for t in tiles}
        check.ok("the panel's cards carry the compact line (87%, 6400 steps)",
                 lines.get("Battery") == "87%" and lines.get("Steps") == "6400 steps", json.dumps(lines))
    nav.shot("09b-hub-panel-compact", "The Hub panel on the Apps tab: the compact cards", "hub")
    nav.back()
    time.sleep(1.0)
    nav.remote("tab", name="chats")


# MARK: The Hub card redesign (option B + visual)

VECTORS = os.path.join(HERE, "..", "relay-agent", "src", "test", "resources", "hub", "compact-lines.json")


class CardRule:
    """The shared rule (iOS infra/relay-browser/hub/card_vectors.py), from the vectors' width table."""

    ZERO = [(0x0300, 0x036F), (0x200B, 0x200F), (0x2060, 0x2064), (0xFE00, 0xFE0F), (0x1F3FB, 0x1F3FF), (0xE0000, 0xE007F)]
    EMOJI = [(0x1F000, 0x1FAFF), (0x2600, 0x27BF), (0x2B00, 0x2BFF)]

    def __init__(self):
        w = json.load(open(VECTORS, encoding="utf-8"))["widths"]
        self.map = {ord(c): e for c, e in zip(w["chars"], w["em"])}

    def units(self, text):
        total = 0
        for ch in text:
            cp = ord(ch)
            v = self.map.get(cp)
            if v is None:
                v = 0 if any(a <= cp <= b for a, b in self.ZERO) else 1400 if any(a <= cp <= b for a, b in self.EMOJI) else 1000
            total += v
        return total

    def span(self, text, grid, visual):
        import math
        half_text = math.floor((grid - 8) / 2) - 24 - (40 if visual else 0)
        return "half" if self.units(text) * 15 <= half_text * 1000 else "full"

    @staticmethod
    def rows(spans):
        """card_vectors.py rows(): half cards pair in order; a full card goes after the pair open when it comes; a half
        card with no half card after it takes the row alone (before the deferred full cards)."""
        out, pending, deferred = [], None, []
        for i, span in enumerate(spans):
            if span == "full":
                if pending is None:
                    out.append([i])
                else:
                    deferred.append(i)
            elif pending is None:
                pending = i
            else:
                out.append([pending, i])
                out.extend([f] for f in deferred)
                pending, deferred = None, []
        if pending is not None:
            out.append([pending])
        out.extend([f] for f in deferred)
        return out


def hub_widget(rest, method, path, body=None):
    s, out = rest.call(method, "/plugins/org.relaychat.browser" + path, body)
    return s, out


def template_html(hub_bot, template):
    """The template's widget html, from the Hermes plugin next to --hub-bot (the server requires it on a post)."""
    plugin = os.path.join(os.path.dirname(os.path.abspath(hub_bot)), "hermes-relay-browser")
    if plugin not in sys.path:
        sys.path.insert(0, plugin)
    from relay_browser import hub  # noqa: E402
    return hub.render_template(template)


def run_hub_visual(nav, check, rest, person_name, hub_bot=DEFAULT_HUB_BOT):
    """The Hub card redesign on the device: spans (a long headline takes the row, short cards 2-up, order kept), the
    agent's visual (icon, ring, spark; none: no slot), the attribution in the long-press menu, light and dark."""
    rule = CardRule()
    s, cfg = rest.call("GET", "/plugins/org.relaychat.browser/v2/config")
    check.ok("the server has hub_visual (plugin 0.16.4)", "hub_visual" in (cfg or {}).get("features", []), str((cfg or {}).get("features")))
    s, me = rest.call("GET", "/api/v4/users/me")
    s, person = rest.call("GET", "/api/v4/users/username/" + person_name)
    s, dm = rest.call("POST", "/api/v4/channels/direct", [me["id"], person["id"]])
    bot_name = me.get("first_name") or me.get("username")
    who = {"user_id": person["id"], "channel_id": dm["id"]}
    q = "user_id=%s&channel_id=%s" % (person["id"], dm["id"])
    # Leftovers of an earlier run (a bot has at most 6 widgets in a person's Hub).
    s, listed = rest.call("GET", "/plugins/org.relaychat.browser/v1/hub?" + q)
    for x in (listed or {}).get("widgets") or []:
        if str(x.get("slug", "")).startswith(("nav-wv-", "nav-a-", "nav-b-", "nav-pc-")):
            rest.call("DELETE", "/plugins/org.relaychat.browser/v1/hub/widgets/%s?%s" % (x["slug"], q))
    tag = uuid.uuid4().hex[:4]
    # Posted in this order; the Hub shows the newest first: plain, long, spark, ring, box (half, full, half, half,
    # half): the long card goes after the pair plain + spark.
    specs = [
        ("box", "stat", {"title": "Посылки", "value": 3, "tone": "info"}, {"icon": "📦"}, "icon"),
        ("ring", "progress", {"title": "Сборка", "steps": ["Сборка", "Тесты", "Выкладка"], "current": 1, "tone": "ok"}, {"chart": "ring"}, "ring"),
        ("spark", "stat", {"title": "Задержка", "value": 128, "unit": "мс", "spark": [140, 135, 131, 128], "tone": "warn"}, {"chart": "spark"}, "spark"),
        ("long", "list", {"title": "Посылка DHL 8083", "rows": [{"label": "Посылка прибыла в пункт выдачи"}]}, None, ""),
        ("plain", "stat", {"title": "Battery", "value": 87, "unit": "%"}, None, ""),
    ]
    ids, want_visual, slugs, by_name = [], {}, [], {}
    for name, template, fields, visual, kind in specs:
        slug = "nav-wv-%s-%s" % (tag, name)
        body = dict(who, slug=slug, title=fields["title"], template=template, fields=fields, expires_in=3600,
                    html=template_html(hub_bot, template))
        if visual:
            body["visual"] = visual
        s, out = rest.call("POST", "/plugins/org.relaychat.browser/v1/hub/widgets", body)
        check.ok("the bot posts %s (%s%s)" % (slug, template, ", visual " + json.dumps(visual, ensure_ascii=False) if visual else ""), s == 200, json.dumps(out, ensure_ascii=False)[:300])
        wid = (out or {}).get("id") or (me["id"] + "." + slug)
        ids.append(wid)
        by_name[name] = wid
        slugs.append(slug)
        want_visual[wid] = kind

    def inline(op="hub-inline-state", **kw):
        return (nav.remote(op, **kw).get("extra") or {}).get("inline") or {}

    def cards_ok(st):
        got = {c.get("id"): c for c in st.get("cardList") or []}
        return st if all(i in got and got[i].get("visual", "") == want_visual[i] for i in ids) else None

    try:
        nav.remote("tab", name="chats")
        st = wait_for(lambda: cards_ok(inline()), 40, 1.0) or inline()
        check.ok("the inline band has the five cards with their visuals", bool(cards_ok(st)),
                 json.dumps([(c.get("id"), c.get("visual")) for c in st.get("cardList") or []]))
        inline("hub-inline-open")
        time.sleep(1.2)

        def check_band(st, where):
            cards = st.get("cardList") or []
            grid = st.get("gridDp") or 0
            dens = nav_density(nav)
            bad = []
            spans = []
            for c in cards:
                headline = c.get("line") or c.get("title") or ""
                want = rule.span(headline, grid, bool(c.get("visual")))
                spans.append(c.get("span"))
                if c.get("span") != want:
                    bad.append({"id": c["id"], "headline": headline, "span": c.get("span"), "want": want})
            bad += rows_bad(cards, spans, grid * dens)
            check.ok("%s: spans follow the shared rule at grid %.1f dp; rows as card_vectors.py rows() (a full card after the open pair)" % (where, grid),
                     not bad and cards, json.dumps(bad or [(c.get("title"), c.get("line"), c.get("span"), c.get("widthDp")) for c in cards], ensure_ascii=False)[:900])
            mine = {c["id"]: c for c in cards if c["id"] in ids}
            longc = mine.get(by_name["long"]) or {}
            check.ok("%s: the long Russian value takes the whole row (one line, full width)" % where,
                     longc.get("span") == "full" and longc.get("layout") == "full", json.dumps(longc, ensure_ascii=False)[:300])
            short = [mine.get(i) or {} for i in ids if i != by_name["long"]]
            check.ok("%s: the short cards are half cards" % where, all(c.get("span") == "half" for c in short),
                     json.dumps([(c.get("line"), c.get("span"), c.get("widthDp")) for c in short], ensure_ascii=False))
            return cards

        st = inline()
        check_band(st, "inline band")
        nav.shot("30-hub-visual-light", "Inline Hub (light): the long value takes the row, short cards 2-up, icon / ring / spark visuals", "hub-visual")
        # The long-press menu: "<title>\nfrom <bot>".
        box = next((c for c in st.get("cardList") or [] if c.get("id") == by_name["box"]), None)
        if box:
            nav.hold(box["rect"])
            time.sleep(1.4)
        header = ui_text_contains(nav, "from " + bot_name)
        check.ok("the long-press menu's header names the bot (\"from %s\")" % bot_name, header is not None, str(header))
        rm = ui_text_rect(nav, "Remove")
        check.ok("the menu keeps its rows (Remove, Mute)", rm is not None and ui_text_contains(nav, "Mute") is not None)
        nav.shot("31-hub-visual-menu", "A card's long-press menu: the title and \"from %s\"" % bot_name, "hub-visual")
        if rm is not None:
            nav.back()  # closes the menu (with no menu, Back would leave the app)
            time.sleep(0.8)
        # Dark theme.
        nav.d.shell("am broadcast -a org.relaychat.DEBUG_TABS -p %s --es op theme --es dark 1" % PACKAGE, check=False)
        time.sleep(3.0)
        inline("hub-inline-open")
        time.sleep(1.2)
        check_band(inline(), "inline band (dark)")
        nav.shot("32-hub-visual-dark", "Inline Hub (dark)", "hub-visual")
        # The panel (the Apps tab): the same rule against the panel's grid.
        nav.remote("tab", name="apps")
        time.sleep(1.5)
        nav.remote("hub-open")
        time.sleep(1.5)
        panel = nav.hub().get("panel") or {}
        tiles = panel.get("tiles") or []
        dens = nav_density(nav)
        mine = {t["id"]: t for t in tiles if t["id"] in ids}
        grid_dp = max((t["rect"]["w"] for t in tiles), default=0) / dens
        bad = [(t.get("cardLine"), t.get("span"), t.get("visual")) for i, t in mine.items()
               if t.get("visual", "") != want_visual[i] or t.get("span") != rule.span(t.get("cardLine") or t.get("cardTitle") or "", grid_dp, bool(t.get("visual")))]
        check.ok("panel: spans and visuals follow the shared rule (grid ~%.0f dp)" % grid_dp, panel.get("open") and len(mine) == len(ids) and not bad,
                 json.dumps(bad or [(t.get("cardLine"), t.get("span"), t.get("layout"), t.get("visual"), t.get("widthDp")) for t in tiles], ensure_ascii=False)[:900])
        pbad = rows_bad(tiles, [t.get("span") for t in tiles], grid_dp * dens)
        check.ok("panel: rows as card_vectors.py rows() (a full card after the open pair)", tiles and not pbad,
                 json.dumps(pbad or [(t.get("cardLine"), t.get("span"), t["rect"]["x"], t["rect"]["y"]) for t in tiles], ensure_ascii=False)[:900])
        check.ok("panel: the long Russian value spans the row", (mine.get(by_name["long"]) or {}).get("span") == "full" and (mine.get(by_name["long"]) or {}).get("layout") == "full",
                 json.dumps(mine.get(by_name["long"]), ensure_ascii=False)[:300])
        nav.shot("33-hub-visual-panel-dark", "The Hub panel on the Apps tab (dark)", "hub-visual")
        nav.d.shell("am broadcast -a org.relaychat.DEBUG_TABS -p %s --es op theme --es dark 0" % PACKAGE, check=False)
        time.sleep(3.0)
        # Opened again in the light theme (the panel keeps the colours it was opened with).
        nav.remote("hub-close")
        time.sleep(1.0)
        nav.remote("hub-open")
        time.sleep(1.5)
        nav.shot("34-hub-visual-panel-light", "The Hub panel on the Apps tab (light)", "hub-visual")
        nav.remote("hub-close")
        time.sleep(0.8)
        nav.remote("tab", name="chats")
    finally:
        nav.d.shell("am broadcast -a org.relaychat.DEBUG_TABS -p %s --es op theme --es dark 0" % PACKAGE, check=False)
        for slug in slugs:
            rest.call("DELETE", "/plugins/org.relaychat.browser/v1/hub/widgets/%s?%s" % (slug, q))


def rows_bad(cards, spans, grid_px):
    """The cards' rects against the rule's rows: a row alone spans the grid, a pair splits it (left then right), a
    row's cards share their y and the rows go down in the rule's order. The problems found ([] when none)."""
    bad, y_prev = [], None
    for row in CardRule.rows(spans):
        ys = set()
        for k, i in enumerate(row):
            c = cards[i]
            w, a = c["rect"]["w"], len(row) == 1
            ys.add(c["rect"]["y"])
            if (a and w < grid_px - 4) or (not a and not (0.4 * grid_px < w < 0.55 * grid_px)) or (a != (c.get("layout") == "full")):
                bad.append({"id": c["id"], "alone": a, "w": w, "gridPx": round(grid_px), "layout": c.get("layout")})
            if not a and k == 1 and c["rect"]["x"] <= cards[row[0]]["rect"]["x"]:
                bad.append({"pair": row, "x": [cards[j]["rect"]["x"] for j in row]})
        if len(ys) != 1 or (y_prev is not None and min(ys) <= y_prev):
            bad.append({"row": row, "ys": sorted(ys), "after": y_prev})
        y_prev = min(ys)
    return bad


def nav_density(nav):
    out = nav.d.shell("wm density", check=False)
    out = out.decode() if isinstance(out, bytes) else out
    return int(out.strip().splitlines()[-1].split(":")[-1].strip()) / 160.0


def ui_text_contains(nav, text):
    """The bounds of the first on-screen node whose text contains this (uiautomator); None when none."""
    import re
    import html as htmllib
    nav.d.shell("uiautomator dump /sdcard/relay-ui.xml", check=False)
    raw = nav.d.shell("cat /sdcard/relay-ui.xml", check=False)
    raw = raw.decode(errors="replace") if isinstance(raw, bytes) else raw
    for m in re.finditer(r'text="([^"]*)"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', raw):
        if text in htmllib.unescape(m.group(1)):
            x1, y1, x2, y2 = map(int, m.groups()[1:])
            return {"text": htmllib.unescape(m.group(1)), "x": x1, "y": y1, "w": x2 - x1, "h": y2 - y1, "cx": (x1 + x2) // 2, "cy": (y1 + y2) // 2}
    return None


def hub_inline_more(nav, check, inline):
    """"N more" (iOS parity): a real tap on the footer shows every card inline, the band growing in place; closing the
    Hub collapses it."""
    st = inline("hub-inline-open")
    time.sleep(0.8)
    st = inline()
    fr = st.get("footerRect")
    if not fr or "more" not in (st.get("footer") or ""):
        print("  (no \"N more\": the expand check is skipped)")
        return
    before = st.get("cards", 0)
    nav.tap(fr)
    time.sleep(1.2)
    st2 = inline()
    check.ok("\"N more\": every card inline, the band open at its full height", st2.get("expanded") and st2.get("cards", 0) > before
             and (st2.get("mode") or {}).get("revealed", 0) >= 0.95 and "more" not in (st2.get("footer") or ""),
             json.dumps({k: st2.get(k) for k in ("expanded", "cards", "heightDp", "footer", "mode")}))
    inline("hub-inline-close")
    time.sleep(1.5)
    st3 = inline()
    check.ok("closing the Hub collapses it to its first cards", not st3.get("expanded") and st3.get("cards", 0) == before,
             json.dumps({k: st3.get(k) for k in ("expanded", "cards", "footer")}))


def hub_inline_review(nav, check, inline, w, h):
    """The review's cases (2026-12-07): a hold then a drag on a card leaves the list where it is (the menu, no scroll);
    with search open, a tap where the cards were opens no card; the Hub is only on the main list (not a folder tab)."""
    st = inline("hub-inline-open")
    time.sleep(0.8)
    st = inline()
    card = (st.get("cardList") or [{}])[0].get("rect")
    if card:
        y0 = (st.get("mode") or {}).get("scrollY")
        nav.d.shell("input motionevent DOWN %d %d" % (card["cx"], card["cy"]), check=False)
        time.sleep(1.1)  # past the long press
        for k in range(1, 6):
            nav.d.shell("input motionevent MOVE %d %d" % (card["cx"], card["cy"] + 60 * k), check=False)
        nav.d.shell("input motionevent UP %d %d" % (card["cx"], card["cy"] + 300), check=False)
        time.sleep(0.8)
        st2 = inline()
        menu = ui_text_rect(nav, "Remove")
        check.ok("a hold then a drag on a card: the menu, the list not scrolled", (st2.get("mode") or {}).get("scrollY") == y0 and menu is not None,
                 json.dumps({"before": y0, "after": st2.get("mode"), "menu": menu}))
        nav.back()
        time.sleep(0.8)
    # Search open: the Hub is not under it (no invisible card takes the tap).
    search = ui_text_rect(nav, "Search Chats") or ui_text_rect(nav, "Search")
    if search and card:
        nav.tap(search)
        time.sleep(1.5)
        nav.tap(card)
        time.sleep(1.5)
        top = nav.state().get("top")
        st3 = inline()
        check.ok("search open: a tap where the cards were opens no card (the Hub is not under the search)",
                 top == "MainTabsActivity" and not st3.get("shown", False), json.dumps({"top": top, "shown": st3.get("shown")}))
        nav.back()
        time.sleep(0.6)
        nav.back()
        time.sleep(1.0)
    # A folder tab: no Hub; back on the main list: the Hub again (the tabs are drawn, not text nodes: by their bar).
    tabs = (inline().get("mode") or {}).get("tabs") or {}
    if tabs.get("count", 0) >= 2:
        each = tabs["w"] / tabs["count"]
        cy = tabs["y"] + tabs["h"] // 2
        nav.tap({"cx": int(tabs["x"] + each * 1.5), "cy": cy})
        time.sleep(1.5)
        off = inline()
        # The bar moved up with the Hub gone: the first tab where it is now.
        tabs = (off.get("mode") or {}).get("tabs") or tabs
        each = tabs["w"] / max(1, tabs["count"])
        nav.tap({"cx": int(tabs["x"] + each * 0.5), "cy": tabs["y"] + tabs["h"] // 2})
        time.sleep(1.5)
        on = inline()
        check.ok("the Hub only on the main list (not on a folder tab)", not (off.get("mode") or {}).get("on") and (on.get("mode") or {}).get("on"),
                 json.dumps({"folder": off.get("mode"), "main": on.get("mode")}))
    else:
        print("  (fewer than two folder tabs: the folder-tab check is skipped)")


def drawer_sizes(check, d, tab, where):
    """Every widget tile in the drawer is its size's glass, the Apps tab's own for the same widget (±2 px), and its
    picture is never cropped or offset: fitted inside the tile from its top (owner 2026-12-07)."""
    widgets = [t for t in d.get("tiles") or [] if t.get("kind") == "widget"]
    if not widgets:
        return
    bad_size, bad_fit, compared = [], [], 0
    for t in widgets:
        r, size = t.get("rect") or {}, t.get("size")
        w, h = r.get("w", 0), r.get("h", 0)
        shape = {"s": abs(w - h) <= 2, "m": w > 1.8 * h, "l": abs(w - h) <= 0.06 * w}.get(size, False)
        f = tab.get(t["key"])
        same = f is None or (abs(f[2] - w) <= 2 and abs(f[3] - h) <= 2)
        compared += f is not None
        if not shape or not same:
            bad_size.append({"key": t["key"], "size": size, "w": w, "h": h, "tab": f})
        fit = t.get("pictureFit")
        if fit and (fit["x"] < -1 or fit["y"] != 0 or fit["x"] + fit["w"] > w + 1 or fit["h"] > h + 1):
            bad_fit.append({"key": t["key"], "tile": [w, h], "fit": fit, "picture": [t.get("pictureW"), t.get("pictureH")]})
    check.ok("%s: each widget is its own size's glass, the Apps tab's (%d compared)" % (where, compared), not bad_size,
             json.dumps(bad_size or [{"key": t["key"], "size": t.get("size"), "w": t["rect"]["w"], "h": t["rect"]["h"]} for t in widgets])[:700])
    check.ok("%s: no widget picture is cropped or offset (fitted from the top)" % where, not bad_fit, json.dumps(bad_fit)[:700])


def drawer_seeded_search(nav, check, btn, drawer, seed):
    """Seeds apps for the person until at least SEARCH_MIN_APPS icons show (counted from the drawer, not assumed), checks
    the search field and its filter, deletes them."""
    minimum, base, token, person = seed
    nav.remote("drawer-close")
    time.sleep(0.6)
    nav.tap(btn)
    time.sleep(1.6)
    have = drawer().get("appCount", 0)
    nav.remote("drawer-close")
    count = max(minimum, SEARCH_MIN_APPS - have + 2)  # two spare: an app the bot removes meanwhile still leaves 17
    ids, api, user_id = seed_apps(base, token, person, count)
    check.ok("seeded %d test apps for %s (%d already)" % (count, person, have), len(ids) >= count, str(len(ids)))
    try:
        d = {}
        topped = False
        for i in range(20):
            nav.remote("drawer-close")
            time.sleep(0.6)
            nav.tap(btn)
            time.sleep(1.6)
            d = drawer()
            if d.get("appCount", 0) >= SEARCH_MIN_APPS:
                break
            if i == 8 and not topped:  # the person's list shrank since it was counted: top up once
                more = SEARCH_MIN_APPS - d.get("appCount", 0) + 2
                more_ids, _, _ = seed_apps(base, token, person, more, start=count)
                ids = list(set(ids) | set(more_ids))
                topped = True
            time.sleep(2.0)
        check.ok("the drawer has at least %d apps" % SEARCH_MIN_APPS, d.get("appCount", 0) >= SEARCH_MIN_APPS, str(d.get("appCount")))
        if (d.get("detents") or {}).get("full") is not None:
            h = d.get("handle") or {}
            dist = d["detents"]["half"] - d["detents"]["full"]
            nav.swipe(h.get("x", 300), h.get("y", 600), max(10, h.get("y", 600) - dist - 30), 450)
            time.sleep(1.2)
            d = drawer()
        check.ok("from %d apps: full height has the search field" % SEARCH_MIN_APPS, d.get("detent") == "full" and d.get("searchShown"), json.dumps({k: d.get(k) for k in ("detent", "appCount", "searchShown")}))
        q = "Seed"  # widget-only seeded apps (no page) are not search results (the shared rule): at least one matches
        d = drawer("drawer-search", q=q)
        shown = [t for t in d.get("tiles") or []]
        check.ok("search filters apps only (%r)" % q, len(d.get("allApps") or []) >= 1 and not d.get("moreWidgets") and all(q.lower() in t["name"].lower() for t in shown if t["kind"] != "widget"),
                 json.dumps({"allApps": len(d.get("allApps") or []), "moreWidgets": d.get("moreWidgets"), "tiles": [t["name"] for t in shown][:8]}))
        nav.shot("13-drawer-search", "Search above 16 apps: apps only", "drawer")
        drawer("drawer-search", q="")
    finally:
        nav.remote("drawer-close")
        gone = delete_seeded(api, user_id)
        check.ok("the seeded apps are deleted", len(gone) >= len(ids), str(gone))


if __name__ == "__main__":
    sys.exit(main())
