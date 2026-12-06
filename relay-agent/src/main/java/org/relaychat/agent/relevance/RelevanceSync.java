package org.relaychat.agent.relevance;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.Util;
import org.relaychat.agent.wire.PluginTransport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The relevance inputs' sync with the plugin (SPEC.md §7, plugin 0.13.1): the outbox (events in batches of 50, state
 * writes), the person's synced choices, the pull ({@code GET /v1/relevance}, then each app's events after its sequence
 * and its state when they moved), and the device report. Blocking: run it on the apps lane. A plugin without the routes
 * (404) turns relevance sync off for the session; the engine keeps working locally.
 */
public final class RelevanceSync {
    public static final int BATCH = 50;
    public static final int TIMEOUT_MS = 20_000;
    /** The plugin's target keys (server/relevance.go): anything else is refused with 400, so it stays on this device. */
    public static final java.util.regex.Pattern TARGET = java.util.regex.Pattern.compile(
            "^(widget:[a-z0-9-]{1,40}/[A-Za-z0-9_-]{1,40}|app:[a-z0-9-]{1,40}|hub:[a-z0-9]{26}\\.[a-z0-9-]{1,30})$");

    public static boolean syncable(String target) {
        return target != null && TARGET.matcher(target).matches();
    }

    /** The members of an object whose keys are plugin targets. */
    static JsonObject targetsOnly(JsonElement o) {
        JsonObject out = new JsonObject();
        if (o != null && o.isJsonObject()) for (Map.Entry<String, JsonElement> en : o.getAsJsonObject().entrySet()) if (syncable(en.getKey())) out.add(en.getKey(), en.getValue());
        return out;
    }

    private final PluginTransport transport;
    private final RelevanceStore store;
    private final RelevancePerson person;
    private final RelevanceEngine engine;
    private boolean unsupported;
    private String lastReport;
    private final List<String> log = new ArrayList<String>();

    public RelevanceSync(PluginTransport transport, RelevanceStore store, RelevancePerson person, RelevanceEngine engine) {
        this.transport = transport;
        this.store = store;
        this.person = person;
        this.engine = engine;
    }

    public synchronized boolean unsupported() {
        return unsupported;
    }

    /** The last lines of what the sync did (debug state). */
    public synchronized List<String> log() {
        return new ArrayList<String>(log);
    }

    private synchronized void note(String line) {
        log.add(line);
        while (log.size() > 40) log.remove(0);
    }

    private PluginTransport.Response call(String method, String path, JsonElement body) {
        PluginTransport.Response r = transport.request(method, path, body != null ? Util.toBytes(body) : null, TIMEOUT_MS);
        if (r != null && r.status == 404 && r.text().contains("Not Found") && path.startsWith("v1/relevance")) {
            synchronized (this) {
                unsupported = true;
            }
        }
        return r;
    }

    static boolean ok(PluginTransport.Response r) {
        return r != null && r.status >= 200 && r.status < 300;
    }

    /** Everything in order: push, the person, pull, the report. False when something did not reach the plugin. */
    public boolean sync(String deviceName, String reason) {
        if (unsupported()) return false;
        boolean ok = pushOutbox();
        ok &= pushPerson();
        ok &= pull();
        ok &= pushReport(deviceName, false);
        note("sync (" + reason + "): " + (ok ? "ok" : "incomplete"));
        return ok;
    }

    /** POST the outbox's events (per app, ≤ 50 at a time) and PUT its state writes; acks what the plugin took. */
    public boolean pushOutbox() {
        List<JsonObject> out = store.outbox();
        if (out.isEmpty()) return true;
        boolean ok = true;
        Map<String, List<JsonObject>> events = new LinkedHashMap<String, List<JsonObject>>();
        for (JsonObject item : out) {
            String app = Util.str(item, "app");
            if ("event".equals(Util.str(item, "kind"))) {
                List<JsonObject> l = events.get(app);
                if (l == null) events.put(app, l = new ArrayList<JsonObject>());
                l.add(item.getAsJsonObject("event"));
            } else if ("state".equals(Util.str(item, "kind"))) {
                ok &= putState(item);
            }
        }
        for (Map.Entry<String, List<JsonObject>> en : events.entrySet()) {
            List<JsonObject> l = en.getValue();
            for (int i = 0; i < l.size(); i += BATCH) ok &= postEvents(en.getKey(), l.subList(i, Math.min(l.size(), i + BATCH)));
        }
        return ok;
    }

    private boolean postEvents(String app, List<JsonObject> events) {
        JsonObject body = new JsonObject();
        body.addProperty("device", store.device());
        JsonArray a = new JsonArray();
        for (JsonObject e : events) {
            JsonObject x = new JsonObject();
            for (String f : new String[]{"id", "t", "type", "widget", "props"}) if (e.has(f)) x.add(f, e.get(f));
            a.add(x);
        }
        body.add("events", a);
        PluginTransport.Response r = call("POST", "v1/apps/" + app + "/events", body);
        if (r == null) return false;
        if (r.status == 400 || r.status == 403 || r.status == 404) {
            // The app is gone, or the batch can never be taken: drop it rather than retry forever.
            List<String> ids = new ArrayList<String>();
            for (JsonObject e : events) ids.add(Util.str(e, "id"));
            store.ack(ids);
            note("events " + app + ": " + r.status + ", dropped " + ids.size());
            return r.status != 404;
        }
        if (!ok(r)) return false;
        JsonObject o = r.json();
        List<String> done = new ArrayList<String>();
        for (String f : new String[]{"accepted", "duplicates"}) {
            JsonElement l = o.get(f);
            if (l != null && l.isJsonArray()) for (JsonElement id : l.getAsJsonArray()) if (id.isJsonPrimitive()) done.add(id.getAsString());
        }
        JsonElement rej = o.get("rejected");
        if (rej != null && rej.isJsonArray()) {
            for (JsonElement x : rej.getAsJsonArray()) {
                if (x.isJsonObject() && Util.str(x.getAsJsonObject(), "id") != null) {
                    done.add(Util.str(x.getAsJsonObject(), "id"));
                    note("event rejected: " + x);
                }
            }
        }
        store.ack(done);
        return true;
    }

    private boolean putState(JsonObject item) {
        String app = Util.str(item, "app"), key = Util.str(item, "key");
        JsonObject body = new JsonObject();
        body.add("value", item.get("value"));
        body.add("t", item.get("t"));
        body.addProperty("device", store.device());
        PluginTransport.Response r = call("PUT", "v1/apps/" + app + "/state/" + encode(key), body);
        if (r == null) return false;
        List<String> id = new ArrayList<String>();
        id.add(Util.str(item, "id"));
        if (r.status == 400 || r.status == 403 || r.status == 404 || r.status == 413) {
            store.ack(id);
            note("state " + app + "/" + key + ": " + r.status + ", dropped");
            return r.status != 404;
        }
        if (!ok(r)) return false;
        JsonObject o = r.json();
        store.ack(id);
        JsonElement won = o.get("item");
        if (won != null && won.isJsonObject()) {
            JsonObject items = new JsonObject();
            items.add(key, won);
            store.mergeState(app, items, Util.str(o, "etag"));
        }
        return true;
    }

    static String encode(String key) {
        try {
            return java.net.URLEncoder.encode(key, "UTF-8").replace("+", "%20");
        } catch (java.io.UnsupportedEncodingException e) {
            return key;
        }
    }

    /** PUT the person's synced choices while they changed; merges the answer. */
    public boolean pushPerson() {
        if (!person.dirty()) return true;
        JsonObject sent = person.syncPayload();
        JsonObject body = new JsonObject();
        body.addProperty("device", store.device());
        body.add("targets", targetsOnly(sent.get("targets")));
        PluginTransport.Response r = call("PUT", "v1/relevance/person", body);
        if (r != null && r.status == 400) {
            note("person: 400 " + r.text());
            person.synced(sent); // never accepted as it is: do not loop on it
            return true;
        }
        if (!ok(r)) return false;
        person.synced(sent);
        JsonElement p = r.json().get("person");
        if (p != null && p.isJsonObject()) person.merge(p.getAsJsonObject());
        return true;
    }

    /**
     * {@code GET /v1/relevance}: the person's choices and the other devices' counters; then the events and the state of
     * every app whose {@code events_seq} or {@code state_etag} moved.
     */
    public boolean pull() {
        PluginTransport.Response r = call("GET", "v1/relevance", null);
        if (!ok(r)) return false;
        JsonObject o = r.json();
        JsonElement p = o.get("person");
        if (p != null && p.isJsonObject()) person.mergeFull(p.getAsJsonObject());
        JsonElement devices = o.get("devices");
        if (devices != null && devices.isJsonArray()) store.mergeCounters(devices.getAsJsonArray());
        boolean all = true;
        JsonElement apps = o.get("apps");
        if (apps != null && apps.isJsonObject()) {
            for (Map.Entry<String, JsonElement> en : apps.getAsJsonObject().entrySet()) {
                if (!en.getValue().isJsonObject()) continue;
                JsonObject a = en.getValue().getAsJsonObject();
                long seq = Util.num(a, "events_seq", 0);
                if (seq != store.eventsSeq(en.getKey())) all &= pullEvents(en.getKey());
                String etag = Util.str(a, "state_etag");
                if (etag != null && !etag.equals(store.stateEtag(en.getKey()))) all &= pullState(en.getKey());
            }
        }
        return all;
    }

    /** {@code GET /v1/apps/{id}/events?after=<seq>} (the whole rest of the log; {@code reset} replaces the local copy). */
    public boolean pullEvents(String app) {
        long after = store.eventsSeq(app);
        PluginTransport.Response r = call("GET", "v1/apps/" + app + "/events?after=" + after, null);
        if (!ok(r)) return false;
        JsonObject o = r.json();
        JsonElement ev = o.get("events");
        store.mergeEvents(app, ev != null && ev.isJsonArray() ? ev.getAsJsonArray() : new JsonArray(), Util.num(o, "seq", after),
                Util.bool(o, "reset", false));
        return true;
    }

    /** {@code GET /v1/apps/{id}/state}. */
    public boolean pullState(String app) {
        PluginTransport.Response r = call("GET", "v1/apps/" + app + "/state", null);
        if (!ok(r)) return false;
        JsonObject o = r.json();
        JsonElement items = o.get("items");
        store.mergeState(app, items != null && items.isJsonObject() ? items.getAsJsonObject() : new JsonObject(), Util.str(o, "etag"));
        return true;
    }

    /**
     * {@code PUT /v1/relevance/device} when the report changed (or {@code force}); marks the counters flushed when it
     * carried them.
     */
    public boolean pushReport(String deviceName, boolean force) {
        JsonObject report = engine.deviceReport(deviceName);
        report.add("verdicts", targetsOnly(report.get("verdicts")));
        report.add("shown_now", targetsOnly(report.get("shown_now")));
        if (report.has("counters")) report.add("counters", targetsOnly(report.get("counters")));
        JsonArray pins = new JsonArray();
        for (JsonElement p : report.getAsJsonArray("pins")) if (p.isJsonPrimitive() && syncable(p.getAsString())) pins.add(p);
        report.add("pins", pins);
        String text = Util.toJson(report);
        synchronized (this) {
            if (!force && text.equals(lastReport)) return true;
        }
        PluginTransport.Response r = call("PUT", "v1/relevance/device", report);
        if (r != null && r.status == 400) note("report: 400 " + r.text());
        if (!ok(r)) return false;
        synchronized (this) {
            lastReport = text;
        }
        if (report.has("counters")) store.countersFlushed();
        return true;
    }

    /**
     * The plugin's WebSocket events: {@code app_changed {app, kind: events|state}} pulls that app's events or state;
     * {@code relevance_changed {kind: person|counters}} pulls the person's choices and the counters. Returns whether it
     * was one of them. Blocking.
     */
    public boolean handleEvent(String name, JsonObject data) {
        if (name == null || data == null) return false;
        if (name.endsWith("app_changed")) {
            String app = Util.str(data, "app"), kind = Util.str(data, "kind");
            if (app == null) return false;
            if ("events".equals(kind)) {
                pullEvents(app);
                return true;
            }
            if ("state".equals(kind)) {
                pullState(app);
                return true;
            }
            return false;
        }
        if (name.endsWith("relevance_changed")) {
            pull();
            return true;
        }
        return false;
    }
}
