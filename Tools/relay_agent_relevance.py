"""--relevance mode of Tools/relay-agent-browser-smoke.py: the widget relevance engine on the device (relevance design
§7.4 level 4, P3). No model: the bot side is the plugin's REST API as the bot (create an app, push relay.json,
relevance.json and the relevance.lock.json that Hermes' compiler makes from it, read the app's event log); the device
side is the DEBUG_APPS remote (`op=relevance do=…`: the engine's clock, events, pins, snoozes, Show Less, the tab's
composition) and the Apps tab.

Cases (the coffee story, time injected): the lock arrives with the head and runs (no fail-open errors); the buy widget is
promoted to the front at the verdict's size; buying (an event from the page's bridge path) sends it to "Hidden for now"
with the bot's reason and a return date, and the event reaches the plugin's log; three days later (set-now) it is back;
Always Show beats the hiding rule; Hide for Now hides it until it ends, End Snooze brings it back; Show Less drops it out
of the promoted tiles; Suggestions on Top off keeps the layout's order; another device's event pulled from the plugin
hides it here too; a widget without a spec is untouched. Needs the plugin with relevance (0.13.1+) and the Hermes
compiler from the iOS checkout (RELAY_HERMES_DIR, default ~/Developer/relay-calls-integration/ios-nav/tools/
hermes-relay-browser).
"""
import base64, importlib.util, json, os, sys, time, uuid

HERMES = os.environ.get("RELAY_HERMES_DIR", os.path.expanduser("~/Developer/relay-calls-integration/ios-nav/tools/hermes-relay-browser"))
DAY = 86_400_000

WIDGET_HTML = """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<style>body{font:15px system-ui;margin:0;padding:10px}</style></head><body><b id="t">Beans</b><p id="face">…</p>
<script>
const show = (v) => { document.getElementById('face').textContent = v ? (v.face + ': ' + (v.reason || '')) : 'no verdict'; };
relay.widget.onRelevance(show); show(relay.widget.relevance); relay.widget.ready && relay.widget.ready();
</script></body></html>"""

RELAY_JSON = {"name": "Beans", "widgets": [
    {"id": "buy", "name": "Buy beans", "entry": "w.html", "sizes": ["s", "m"]},
    {"id": "log", "name": "Log", "entry": "w.html", "sizes": ["s"]}]}

# The coffee rules, cut down: hidden for three days after a purchase, else promoted at medium size.
RELEVANCE_JSON = {"widgets": {"buy": {
    "rules": [{"id": "stocked", "when": "since('buy-beans.done') < 3d", "do": "hide",
               "reason": "Bought {ago(since('buy-beans.done'))} ago"}],
    "otherwise": {"do": "show", "priority": 85, "size": "m", "reason": "Time to buy beans"}}}}


def relex():
    path = os.path.join(HERMES, "relay_browser", "relex")
    spec = importlib.util.spec_from_file_location("relex", os.path.join(path, "__init__.py"), submodule_search_locations=[path])
    mod = importlib.util.module_from_spec(spec)
    sys.modules["relex"] = mod
    spec.loader.exec_module(mod)
    return mod


def files_with_lock():
    raw = json.dumps(RELEVANCE_JSON, separators=(",", ":")).encode()
    res = relex().build_lock(raw, {"widgets": [w["id"] for w in RELAY_JSON["widgets"]], "events": ["buy-beans.done"]})
    if not res["ok"]:
        raise SystemExit("relevance.json does not compile: %s" % res["diagnostics"])
    lock = json.dumps(res["lock"], separators=(",", ":")).encode()
    b64 = lambda b: base64.b64encode(b).decode()
    return {"index.html": b64(b"<!doctype html><p>Beans</p>"), "w.html": b64(WIDGET_HTML.encode()),
            "relay.json": b64(json.dumps(RELAY_JSON).encode()), "relevance.json": b64(raw), "relevance.lock.json": b64(lock)}


def relevance(r):
    """--relevance: the engine on the device, its composition of the Apps tab, its sync with the plugin."""
    here = os.path.dirname(os.path.abspath(__file__))
    spec = importlib.util.spec_from_file_location("relay_agent_apps", os.path.join(here, "relay_agent_apps.py"))
    apps_mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(apps_mod)
    x = apps_mod.Apps(r)
    created = []

    def rel(what, **extras):
        res = x.remote("relevance", wait=30, **dict(extras, do=what))
        return res, res.get("extra") or {}

    def tab():
        return rel("compose")[1].get("tab") or {}

    def keys(t):
        return [i["key"] for i in t.get("items", [])]

    def hidden(t, key):
        return next((h for h in t.get("hidden", []) if h["key"] == key), None)

    def item(t, key):
        return next((i for i in t.get("items", []) if i["key"] == key), None)

    try:
        st = x.state()
        r.check("the DEBUG_APPS remote answers", bool(st), st.get("profile") if st else "no state")
        if not st:
            return r.finish("relevance")
        res, ex = rel("state")
        r.check("relevance do=state answers (the engine is wired)", res.get("ok") and "report" in ex, res.get("error"))
        if ex.get("sync_unsupported"):
            r.check("the plugin has the relevance routes (0.13.1+)", False, "sync turned off")
            return r.finish("relevance")

        slug = "rel-smoke-" + uuid.uuid4().hex[:6]
        status, made = x.create(slug, "Beans", "☕", "#8B5A2B")
        app = (made or {}).get("id")
        r.check("the bot creates an app", status == 201 and bool(app), {"status": status, "app": made})
        if not app:
            return r.finish("relevance")
        created.append(app)
        status, pushed = x.api("POST", f"/{app}/versions", {"files": files_with_lock(), "message": "relevance smoke"})
        r.check("the bot pushes relay.json + relevance.json + the compiled lock (the plugin validates it)", status in (200, 201),
                {"status": status, "body": pushed})
        x.remote("tab")
        x.remote("pull")
        buy, log = f"widget:{app}/buy", f"widget:{app}/log"
        end = time.time() + 30
        t = {}
        while time.time() < end:
            t = tab()
            if buy in keys(t) or hidden(t, buy):
                break
            time.sleep(1)
        res, ex = rel("explain", target=buy)
        v = ex.get("verdict") or {}
        r.check("the lock arrived with the head and runs (no fail-open)", v.get("by") == "rule" and v.get("rule") == "otherwise", v)
        r.check("the buy widget is promoted to the front (after the Browser) at the verdict's size",
                keys(t)[:2] == ["browser", buy] and (item(t, buy) or {}).get("promoted") and (item(t, buy) or {}).get("size") == "m",
                keys(t)[:4])
        r.check("a widget without a spec is untouched", (item(t, log) or {}).get("promoted") is False, item(t, log))

        res, _ = rel("event", app=app, widget="buy", type="buy-beans.done")
        t = tab()
        h = hidden(t, buy)
        r.check("buying sends it to Hidden for now with the bot's reason and a return date",
                h is not None and (h.get("reason") or "").startswith("Bought") and h.get("until"), h)
        rel("sync")
        status, body = x.api("GET", f"/{app}/events?after=0")
        types = [e.get("type") for e in (body or {}).get("events", [])]
        r.check("the event reached the plugin's log (outbox → POST /v1/apps/{id}/events)", "buy-beans.done" in types, types)

        now = int(time.time() * 1000)
        rel("set-now", at=now + 3 * DAY + 60_000)
        t = tab()
        r.check("three days later (set-now) it is back and promoted", hidden(t, buy) is None and (item(t, buy) or {}).get("promoted"), keys(t)[:3])

        rel("set-now", at=0)
        rel("pin", target=buy)
        t = tab()
        r.check("Always Show beats the hiding rule", hidden(t, buy) is None and (item(t, buy) or {}).get("pinned"), item(t, buy))
        rel("pin", target=buy, on="0")

        rel("set-now", at=now + 3 * DAY + 60_000)
        rel("snooze", target=buy, ms=3_600_000)
        t = tab()
        h = hidden(t, buy)
        r.check("Hide for Now hides it until the snooze ends", h is not None and h.get("by") == "snooze", h)
        rel("snooze", target=buy, ms=0)
        t = tab()
        r.check("End Snooze brings it back", hidden(t, buy) is None, keys(t)[:3])

        rel("less", target=buy)
        t = tab()
        r.check("Show Less Like This scales the priority (85 → 51): no longer promoted",
                (item(t, buy) or {}).get("priority") == 51 and not (item(t, buy) or {}).get("promoted"), item(t, buy))

        rel("suggestions", on="0")
        t = tab()
        r.check("Suggestions on Top off: the layout's order", not any(i.get("promoted") for i in t.get("items", [])), keys(t)[:3])
        rel("suggestions", on="1")

        # Another device buys: the plugin's log (posted as the bot here) reaches this device and hides the tile.
        rel("set-now", at=0)
        x.api("POST", f"/{app}/events", {"events": [{"id": "smoke:" + uuid.uuid4().hex[:12], "t": now, "type": "buy-beans.done"}]})
        rel("sync")
        res, ex = rel("explain", target=buy)
        r.check("an event from elsewhere (pulled after its seq) hides it here too", (ex.get("verdict") or {}).get("show") is False, ex.get("verdict"))
    finally:
        try:
            rel("set-now", at=0)
            rel("suggestions", on="1")
        except Exception:
            pass
        for app in created:
            x.api("DELETE", f"/{app}")
    return r.finish("relevance")
