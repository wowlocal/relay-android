package org.relaychat.agent.apps;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * One immutable whole-app snapshot ({@code GET /v1/apps/{id}/versions/{ver}}: {@code {id, app, created_at, files: {path:
 * base64}}}), files decoded (iOS {@code RelayAppSnapshot}). Its {@code relay.json} is parsed once, on first use.
 */
public final class AppSnapshot {
    public final String app;
    public final String version;
    public final Map<String, byte[]> files;
    private AppManifest manifest;

    public AppSnapshot(String app, String version, Map<String, byte[]> files) {
        this.app = app;
        this.version = version;
        this.files = Collections.unmodifiableMap(files);
    }

    /** The plugin's JSON; null when it is not a snapshot (or a file is not base64). */
    public static AppSnapshot decode(byte[] body) {
        JsonObject o = Util.parseObject(body);
        String id = Util.str(o, "id");
        String app = Util.str(o, "app");
        JsonElement f = o != null ? o.get("files") : null;
        if (id == null || app == null || f == null || !f.isJsonObject()) {
            return null;
        }
        Map<String, byte[]> files = new HashMap<String, byte[]>();
        for (Map.Entry<String, JsonElement> e : f.getAsJsonObject().entrySet()) {
            if (!e.getValue().isJsonPrimitive()) {
                return null;
            }
            byte[] data = Util.base64Decode(e.getValue().getAsString());
            if (data == null) {
                return null;
            }
            files.put(e.getKey(), data);
        }
        return new AppSnapshot(app, id, files);
    }

    public int totalBytes() {
        int n = 0;
        for (byte[] b : files.values()) n += b.length;
        return n;
    }

    /** The version's widgets; an app without {@code relay.json} has none. */
    public synchronized AppManifest manifest() {
        if (manifest == null) {
            byte[] raw = files.get(AppManifest.FILE_NAME);
            manifest = raw == null ? AppManifest.EMPTY : AppManifest.parse(raw, files.keySet()).manifest;
        }
        return manifest;
    }
}
