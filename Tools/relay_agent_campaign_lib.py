"""Plumbing for Tools/relay-agent-e2e-campaign.py (Python 3 stdlib only):

- `Rest`: Mattermost REST and the org.relaychat.browser plugin as the bot (contract v2 commands as in
  Tools/relay-agent-browser-smoke.py). The token is never printed or written anywhere.
- `StateDb`: Hermes's profile state.db, opened read-only (`file:…?mode=ro`); the trajectory reader unwraps Hermes's
  deferred `tool_call` wrapper into the real tool names, as iOS tools/relay-e2e-campaign.py does.
- `Phone`: the emulator through adb (relay-e2e/relaye2e.py's `Device`): the DEBUG_AGENT / DEBUG_APPS broadcast
  remotes with per-request `rid` answer files, uiautomator dumps that know which nodes are web content, real
  `input tap/swipe/text`, screencap, force-stop + relaunch.
"""
import json, os, re, sqlite3, subprocess, sys, threading, time, urllib.error, urllib.parse, urllib.request, uuid
import xml.etree.ElementTree as ET

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay-e2e"))
import relaye2e  # noqa: E402

PLUGIN = "/plugins/org.relaychat.browser"
PACKAGE = relaye2e.PACKAGE
LAUNCHER = relaye2e.LAUNCHER
AGENT_ACTION = "org.relaychat.DEBUG_AGENT"
APPS_ACTION = "org.relaychat.DEBUG_APPS"


def short(value, n=160):
    s = value if isinstance(value, str) else json.dumps(value, ensure_ascii=False)
    s = re.sub(r"\s+", " ", s or "")
    return s if len(s) <= n else s[:n] + "…"


# ------------------------------------------------------------------------------------------------------------ REST

class Rest:
    """Mattermost as the bot (agent-browser)."""

    def __init__(self, base, token):
        self.base = base.rstrip("/")
        self._token = token

    def http(self, method, path, body=None, timeout=30):
        """(status, JSON); status 0 when the request failed."""
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, method=method,
                                     headers={"Authorization": "Bearer " + self._token, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                raw = r.read()
                return r.status, (json.loads(raw) if raw else {})
        except urllib.error.HTTPError as e:
            raw = e.read() or b"{}"
            try:
                return e.code, json.loads(raw)
            except ValueError:
                return e.code, {"raw": raw[:300].decode(errors="replace")}
        except Exception as e:
            return 0, {"error": str(e)[:200]}

    def posts_since(self, channel, since_ms):
        _, posts = self.http("GET", f"/api/v4/channels/{channel}/posts?since={int(since_ms)}")
        return list((posts.get("posts") or {}).values())

    def recent_posts(self, channel, n=10):
        _, posts = self.http("GET", f"/api/v4/channels/{channel}/posts?per_page={int(n)}")
        return [posts["posts"][i] for i in posts.get("order") or [] if i in (posts.get("posts") or {})]

    def command(self, user, channel, action, args=None, timeout=60, task=None):
        """One plugin command as the bot (contract v2: POST ?wait=20, then GET ?wait=20 until it ends); `task`: the
        command's task (plugin 0.9.0, parallel tasks)."""
        cid = str(uuid.uuid4())
        body = {"id": cid, "user_id": user, "channel_id": channel, "action": action, "args": args or {},
                "timeout_ms": timeout * 1000}
        if task:
            body["task"] = task
        started = time.time()
        status, view = self.http("POST", PLUGIN + "/v2/commands?wait=20", body)
        while (status in (0, 202) or status >= 500) and time.time() - started < timeout + 30:
            if status != 202:
                time.sleep(1.0)
                status, view = self.http("POST", PLUGIN + "/v2/commands?wait=20", body)
            else:
                status, view = self.http("GET", PLUGIN + f"/v2/commands/{cid}?wait=20")
        if status == 200 and view.get("state") == "done":
            return dict(view.get("result") or {})
        return {"ok": False, "http": status, **(view if isinstance(view, dict) else {})}


# -------------------------------------------------------------------------------------------------------- state.db

class StateDb:
    """Hermes's state.db, read-only. Never written: every connection is `mode=ro`, opened and closed per query."""

    def __init__(self, path):
        self.path = os.path.expanduser(path)
        self.uri = "file:" + urllib.parse.quote(self.path) + "?mode=ro"

    def rows(self, sql, params=()):
        con = sqlite3.connect(self.uri, uri=True, timeout=10)
        try:
            return con.execute(sql, params).fetchall()
        finally:
            con.close()

    def user_row(self, post_id):
        """(row id, session id, timestamp) of the user turn the Mattermost post started, or None."""
        rows = self.rows("select id, session_id, timestamp from messages where platform_message_id = ? and role = 'user' "
                         "order by id desc limit 1", (post_id,))
        return rows[0] if rows else None

    def turn_rows(self, session, after_id):
        return self.rows("select id, role, tool_calls, content from messages where session_id = ? and id > ? "
                         "and role in ('user', 'assistant', 'tool') order by id", (session, after_id))

    def tool_results(self, session, after_id, name):
        return self.rows("select count(*) from messages where session_id = ? and id > ? and role = 'tool' and tool_name = ?",
                         (session, after_id, name))[0][0]

    def injected_after(self, session, after_id):
        """The plugin's injected turn ([relay_browser] …) after `after_id`, or None."""
        rows = self.rows("select id from messages where session_id = ? and id > ? and role = 'user' "
                         "and content like '[relay_browser]%' order by id limit 1", (session, after_id))
        return rows[0][0] if rows else None

    def recent_sessions(self, n=3):
        return self.rows("select id, source, chat_id, started_at, message_count from sessions order by started_at desc limit ?", (n,))

    def trajectory(self, session, from_id, to_id=None):
        """The session's rows from `from_id` on: user turns, tool calls (args), tool results, assistant texts."""
        rows = self.rows("select id, role, tool_calls, tool_name, content, timestamp from messages where session_id = ? and id >= ? "
                         "and role in ('user', 'assistant', 'tool')" + (" and id <= ?" if to_id else "") + " order by id",
                         (session, from_id) + ((to_id,) if to_id else ()))
        out, t0 = [], rows[0][5] if rows else 0
        for rid, role, calls, tname, content, ts in rows:
            t = round(ts - t0, 1)
            if role == "assistant" and calls:
                try:
                    for c in json.loads(calls):
                        fn = c.get("function") or {}
                        inner = None
                        if fn.get("name") == "tool_call":
                            # Hermes's deferred tools: tool_call {"calls": [{"name", "arguments"}, …]} runs the real ones.
                            try:
                                inner = json.loads(fn.get("arguments") or "{}").get("calls")
                            except ValueError:
                                inner = None
                        for sub in inner or [{"name": fn.get("name"), "arguments": fn.get("arguments")}]:
                            out.append({"t": t, "id": rid, "kind": "call", "tool": sub.get("name"), "args": short(sub.get("arguments"), 220)})
                except ValueError:
                    out.append({"t": t, "id": rid, "kind": "call", "tool": "?", "args": short(calls)})
                if content and content.strip():
                    out.append({"t": t, "id": rid, "kind": "say", "text": short(content, 300)})
            elif role == "tool":
                out.append({"t": t, "id": rid, "kind": "result", "tool": tname, "text": short(content, 240)})
            elif role == "assistant":
                out.append({"t": t, "id": rid, "kind": "say", "text": short(content, 600)})
            elif role == "user":
                out.append({"t": t, "id": rid, "kind": "user", "text": short(content, 200)})
        return out


def summarize(traj, person="bob"):
    """open → snapshot → click×2 | (injected) snapshot … — the tools in order, runs collapsed."""
    parts, last, count = [], None, 0

    def flush():
        if last:
            parts.append(last + (f"×{count}" if count > 1 else ""))
    for e in traj:
        if e["kind"] == "user" and parts:
            flush()
            last, count = None, 0
            parts.append("| " + ("[injected] " if e["text"].startswith("[relay_browser]") else f"[{person}] "))
            continue
        if e["kind"] != "call":
            continue
        name = (e["tool"] or "?").replace("client_browser_", "").replace("relay_app_", "app_")
        if name == last:
            count += 1
        else:
            flush()
            last, count = name, 1
    flush()
    return " → ".join(parts).replace("→ | ", "| ").replace("| → ", "| ")


# ----------------------------------------------------------------------------------------------------------- phone

class Node:
    """A uiautomator node with `web` = inside a WebView (page content: asserted through `js`, never uiautomator)."""

    def __init__(self, el, web):
        self.text = el.get("text", "")
        self.desc = el.get("content-desc", "")
        self.cls = el.get("class", "")
        self.resource_id = el.get("resource-id", "")
        self.hint = el.get("hint", "")   # uiautomator reports an empty field's hint as its text too
        self.web = web
        m = re.match(r"\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]", el.get("bounds", "[0,0][0,0]"))
        self.bounds = tuple(int(x) for x in m.groups()) if m else (0, 0, 0, 0)

    @property
    def center(self):
        x1, y1, x2, y2 = self.bounds
        return (x1 + x2) // 2, (y1 + y2) // 2

    def label(self):
        return self.text or self.desc

    def __repr__(self):
        return "Node(%r, desc=%r, %s, %s%s)" % (self.text, self.desc, self.cls.split(".")[-1], self.bounds, ", web" if self.web else "")


TYPEABLE = re.compile(r"^[\x20-\x7e]*$")


class Phone:
    """emulator-5554 through adb. Debug remote answers are files/relay-agent-<rid>.json (one rid per request)."""

    def __init__(self, serial):
        self.dev = relaye2e.Device(serial)
        self.serial = serial
        self.lock = threading.Lock()
        self._size = None

    # adb

    def shell(self, command, timeout=60):
        return self.dev.shell(command, timeout=timeout, check=False)

    def remote(self, action, op, wait=25, **extras):
        """One op of a broadcast remote (DEBUG_AGENT or DEBUG_APPS) → its answer {ok, op, error?, extra}."""
        rid = uuid.uuid4().hex[:10]
        cmd = ["am", "broadcast", "-a", action, "-p", PACKAGE, "--es", "op", op, "--es", "rid", rid]
        for key, value in extras.items():
            cmd += ["--es", key, "'%s'" % str(value).replace("'", "'\\''")]
        with self.lock:
            self.shell(" ".join(cmd))
        end = time.time() + wait
        while time.time() < end:
            raw = self.shell("run-as %s cat files/relay-agent-%s.json" % (PACKAGE, rid))
            if raw.startswith("{"):
                self.shell("run-as %s rm -f files/relay-agent-%s.json" % (PACKAGE, rid))
                try:
                    return json.loads(raw)
                except ValueError:
                    return {"ok": False, "error": "bad answer: " + raw[:200]}
            time.sleep(0.25)
        return {"ok": False, "error": "no answer from the debug remote (%s op %s)" % (action.rsplit(".", 1)[-1], op)}

    def open_chat(self, channel):
        """DEBUG_OPEN_CHAT (the A-series hook): pushes the chat on top, like a notification tap."""
        self.dev.broadcast("org.relaychat.DEBUG_OPEN_CHAT", channel=channel)

    def force_stop(self):
        self.shell("am force-stop " + PACKAGE)

    def launch(self):
        self.shell("am start -W -n " + LAUNCHER, timeout=60)

    def reverse(self, port):
        self.dev.adb("reverse", "tcp:%d" % port, "tcp:%d" % port, check=False)

    def screenshot(self, path):
        data = self.dev.adb("exec-out", "screencap", "-p", binary=True, timeout=60, check=False)
        with open(path, "wb") as f:
            f.write(data)
        return path

    def size(self):
        """(width, height) of the display the app sees (the `wm size` override when there is one)."""
        if not self._size:
            out = self.shell("wm size")
            m = re.search(r"Override size: (\d+)x(\d+)", out) or re.search(r"Physical size: (\d+)x(\d+)", out)
            self._size = (int(m.group(1)), int(m.group(2))) if m else (750, 1536)
        return self._size

    # the screen (native Views only: Relay's sheets, the bar, the composer, dialogs)

    def dump(self):
        for _ in range(3):
            self.shell("uiautomator dump /sdcard/relay-ui.xml", timeout=60)
            xml = self.shell("cat /sdcard/relay-ui.xml")
            if "<?xml" in xml:
                try:
                    root = ET.fromstring(xml[xml.index("<?xml"):].encode())
                except ET.ParseError:
                    time.sleep(1)
                    continue
                nodes = []

                def walk(el, web):
                    for child in el:
                        if child.tag != "node":
                            continue
                        n = Node(child, web)
                        nodes.append(n)
                        walk(child, web or n.cls == "android.webkit.WebView")
                walk(root, False)
                return nodes
            time.sleep(1)
        return []

    def find(self, text=None, desc=None, prefix=False, contains=False, nodes=None, native=True):
        """First native node whose text or content-desc matches (exact, prefix or substring; case-insensitive and
        with ’ read as ')."""
        def norm(s):
            return (s or "").replace("’", "'").strip().lower()
        for n in nodes if nodes is not None else self.dump():
            if native and n.web:
                continue
            for want, have in ((text, n.text), (desc, n.desc)):
                if want is None:
                    continue
                w, h = norm(want), norm(have)
                if h == w or (prefix and h.startswith(w)) or (contains and w in h):
                    return n
        return None

    def composer(self, nodes=None):
        for n in nodes if nodes is not None else self.dump():
            if not n.web and n.cls.endswith("EditText"):
                return n
        return None

    # Relay (Telegram's NotificationsController) posts a heads-up for a bot message while the person is outside its
    # DM; it covers the top of the screen for a few seconds, and a tap there lands on it (its inline Reply, or the
    # shade). A tap in that band waits until no heads-up is pinned, as a person would (at most `HEADS_UP_WAIT` s).
    HEADS_UP_BAND = 420
    HEADS_UP_WAIT = 12.0
    heads_up_waits = 0

    def heads_up(self):
        out = self.shell("dumpsys activity service com.android.systemui/.SystemUIService | grep -m1 headsUpPinned=")
        return "headsUpPinned=true" in out

    def wait_heads_up(self):
        began = time.time()
        while self.heads_up() and time.time() - began < self.HEADS_UP_WAIT:
            time.sleep(0.5)
        waited = time.time() - began
        if waited > 0.4:
            Phone.heads_up_waits += 1
            print("    (waited %.1f s for a heads-up notification to go before a tap at the top)" % waited)

    def tap(self, x, y):
        if y < self.HEADS_UP_BAND:
            self.wait_heads_up()
        self.shell("input tap %d %d" % (x, y))

    def tap_node(self, node):
        self.tap(*node.center)

    def hold(self, x, y, ms=800):
        """Touch and hold: a swipe that does not move."""
        self.shell("input swipe %d %d %d %d %d" % (x, y, x, y, ms))

    def swipe(self, x1, y1, x2, y2, ms=400):
        self.shell("input swipe %d %d %d %d %d" % (x1, y1, x2, y2, ms))

    def key(self, code):
        self.shell("input keyevent %s" % code)

    def type_text(self, text):
        """Types `text` with `input text`: spaces become %s, the rest is single-quoted for the device shell, sent in
        chunks (long strings are slow and some images drop characters past ~100). Printable ASCII only: `input text`
        goes through the virtual keyboard's key map, which has no other characters."""
        if not TYPEABLE.match(text):
            raise ValueError("input text types printable ASCII only: %r" % text)
        if "%s" in text:
            raise ValueError("a literal %%s cannot be typed with input text: %r" % text)
        for i in range(0, len(text), 60):
            chunk = text[i:i + 60].replace(" ", "%s")
            self.shell("input text '%s'" % chunk.replace("'", "'\\''"))

    def clear_field(self, node, max_chars=120):
        self.tap_node(node)
        self.key("KEYCODE_MOVE_END")
        self.shell("input keyevent " + " ".join(["KEYCODE_DEL"] * max_chars))
        self.shell("input keyevent " + " ".join(["KEYCODE_FORWARD_DEL"] * max_chars))
