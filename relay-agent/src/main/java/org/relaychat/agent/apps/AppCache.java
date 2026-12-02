package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The apps' files of one account (iOS {@code RelayAppsManager}'s cache, Application Support/relay-apps/<account>/):
 *
 * <pre>
 *   relay-apps/&lt;account&gt;/apps.json            the list as the last pull got it (the plugin's shape)
 *   relay-apps/&lt;account&gt;/state.json           the head each app had when the person last opened it (badges)
 *   relay-apps/&lt;account&gt;/layout.json          the Apps tab's order (LayoutState)
 *   relay-apps/&lt;account&gt;/&lt;app&gt;/&lt;version&gt;.json   a version as the plugin answered it (files base64)
 *   relay-apps/&lt;account&gt;/&lt;app&gt;/data.json      the app's data as the plugin answered it
 *   relay-apps/&lt;account&gt;/&lt;app&gt;/widgets/       the widgets' snapshots (the Android library's)
 *   relay-apps/&lt;account&gt;/agent-cache.json     relay.agent's result cache
 *   relay-apps/&lt;account&gt;/agent-outbox.json    relay.agent's tell outbox
 * </pre>
 *
 * Only the head and the version before it stay on disk (a screen may show the old one until it reloads). App ids and
 * version names are checked before they become paths.
 */
public final class AppCache {
    public final FileStore files;
    /** {@code relay-apps/<account>}. */
    public final String dir;

    public AppCache(FileStore files, String account) {
        this.files = files;
        this.dir = "relay-apps/" + account;
    }

    /** The plugin's {@code validAppID}: 1-40 of a-z, 0-9 and inner hyphens. */
    public static boolean validAppId(String id) {
        if (id == null || id.isEmpty() || id.length() > 40 || id.charAt(0) == '-' || id.charAt(id.length() - 1) == '-') {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '-')) return false;
        }
        return true;
    }

    /** A version name safe as a file name (the plugin numbers them v1, v2, …). */
    static boolean validVersion(String v) {
        if (v == null || v.isEmpty() || v.length() > 64 || v.equals("data")) {
            return false;
        }
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '_')) return false;
        }
        return true;
    }

    public String listPath() {
        return dir + "/apps.json";
    }

    public String statePath() {
        return dir + "/state.json";
    }

    public String layoutPath() {
        return dir + "/layout.json";
    }

    public String appDir(String app) {
        return dir + "/" + app;
    }

    public String versionPath(String app, String version) {
        return appDir(app) + "/" + version + ".json";
    }

    public String dataPath(String app) {
        return appDir(app) + "/data.json";
    }

    public String widgetsDir(String app) {
        return appDir(app) + "/widgets";
    }

    public String agentCachePath() {
        return dir + "/agent-cache.json";
    }

    public String agentOutboxPath() {
        return dir + "/agent-outbox.json";
    }

    // MARK: list, badges, layout

    public List<AppSummary> readList() {
        byte[] raw = files.read(listPath());
        if (raw == null) {
            return new java.util.ArrayList<AppSummary>();
        }
        try {
            JsonElement e = com.google.gson.JsonParser.parseString(Util.string(raw));
            return e.isJsonArray() ? AppSummary.fromArray(e.getAsJsonArray()) : new java.util.ArrayList<AppSummary>();
        } catch (RuntimeException ex) {
            return new java.util.ArrayList<AppSummary>();
        }
    }

    public void writeList(List<AppSummary> apps) {
        JsonArray a = new JsonArray();
        for (AppSummary s : apps) a.add(s.toJson());
        files.write(listPath(), Util.toBytes(a));
    }

    public Map<String, String> readSeenHeads() {
        Map<String, String> out = new TreeMap<String, String>();
        JsonObject o = Util.parseObject(files.read(statePath()));
        if (o != null) {
            for (Map.Entry<String, JsonElement> e : o.entrySet()) {
                if (e.getValue().isJsonPrimitive()) out.put(e.getKey(), e.getValue().getAsString());
            }
        }
        return out;
    }

    public void writeSeenHeads(Map<String, String> seen) {
        JsonObject o = new JsonObject();
        for (Map.Entry<String, String> e : new TreeMap<String, String>(seen).entrySet()) o.addProperty(e.getKey(), e.getValue());
        files.write(statePath(), Util.toBytes(o));
    }

    public LayoutState readLayout() {
        return LayoutState.fromJson(Util.parseObject(files.read(layoutPath())));
    }

    public void writeLayout(LayoutState layout) {
        files.write(layoutPath(), Util.toBytes(layout.toJson()));
    }

    // MARK: versions and data

    public boolean hasVersion(String app, String version) {
        return validAppId(app) && validVersion(version) && files.exists(versionPath(app, version));
    }

    public AppSnapshot readVersion(String app, String version) {
        if (!validAppId(app) || !validVersion(version)) {
            return null;
        }
        byte[] raw = files.read(versionPath(app, version));
        return raw != null ? AppSnapshot.decode(raw) : null;
    }

    /**
     * Saves a fetched version (the plugin's bytes) and deletes every other version of the app except {@code keep} (the
     * head the device showed until now). False when it could not be written.
     */
    public boolean writeVersion(String app, String version, byte[] body, String keep) {
        if (!validAppId(app) || !validVersion(version)) {
            return false;
        }
        for (String name : files.list(appDir(app))) {
            if (!name.endsWith(".json") || name.equals("data.json")) continue;
            String v = name.substring(0, name.length() - 5);
            if (!v.equals(version) && !v.equals(keep)) files.delete(appDir(app) + "/" + name);
        }
        return files.write(versionPath(app, version), body);
    }

    /** The version files on disk (tests, debug). */
    public List<String> versionsOnDisk(String app) {
        List<String> out = new java.util.ArrayList<String>();
        for (String name : files.list(appDir(app))) {
            if (name.endsWith(".json") && !name.equals("data.json")) out.add(name.substring(0, name.length() - 5));
        }
        return out;
    }

    public AppData readData(String app) {
        if (!validAppId(app)) {
            return null;
        }
        byte[] raw = files.read(dataPath(app));
        return raw != null ? AppData.decode(raw) : null;
    }

    public boolean writeData(String app, byte[] body) {
        return validAppId(app) && files.write(dataPath(app), body);
    }

    /** Everything of one app on this device (versions, data, widget snapshots). */
    public void forget(String app) {
        if (validAppId(app)) {
            files.delete(appDir(app));
        }
    }
}
