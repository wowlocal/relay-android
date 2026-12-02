package org.relaychat.agent.policy;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.relaychat.agent.store.KeyValueStore;

import java.util.ArrayList;
import java.util.List;

/**
 * The bots an account always allows to use the browser (Always Allow on the permission prompt; iOS
 * {@code RelayAgentBrowserPermissions}), and the always-allowed bots the person stopped, whose next command asks again.
 * Saved as JSON under {@code agent_permissions} in the account's store (Relay: {@code RelayDatabase.kv}, deleted at
 * logout as iOS's account Postbox is). Immutable; the session saves a changed copy.
 */
public final class Permissions {
    static final String KEY = "agent_permissions";

    public final List<String> alwaysAllowed;
    public final List<String> askNextTime;

    public Permissions(List<String> alwaysAllowed, List<String> askNextTime) {
        this.alwaysAllowed = alwaysAllowed != null ? alwaysAllowed : new ArrayList<String>();
        this.askNextTime = askNextTime != null ? askNextTime : new ArrayList<String>();
    }

    public static Permissions empty() {
        return new Permissions(new ArrayList<String>(), new ArrayList<String>());
    }

    public Permissions copy() {
        return new Permissions(new ArrayList<String>(alwaysAllowed), new ArrayList<String>(askNextTime));
    }

    public static Permissions load(KeyValueStore store) {
        String raw = store.get(KEY);
        if (raw == null) {
            return empty();
        }
        try {
            JsonObject o = JsonParser.parseString(raw).getAsJsonObject();
            return new Permissions(list(o, "alwaysAllowed"), list(o, "askNextTime"));
        } catch (RuntimeException e) {
            return empty();
        }
    }

    public void save(KeyValueStore store) {
        JsonObject o = new JsonObject();
        o.add("alwaysAllowed", array(alwaysAllowed));
        o.add("askNextTime", array(askNextTime));
        store.put(KEY, o.toString());
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Permissions && ((Permissions) other).alwaysAllowed.equals(alwaysAllowed)
                && ((Permissions) other).askNextTime.equals(askNextTime);
    }

    @Override
    public int hashCode() {
        return alwaysAllowed.hashCode() * 31 + askNextTime.hashCode();
    }

    static JsonArray array(List<String> values) {
        JsonArray a = new JsonArray();
        for (String v : values) a.add(v);
        return a;
    }

    static List<String> list(JsonObject o, String key) {
        List<String> out = new ArrayList<String>();
        JsonElement e = o.get(key);
        if (e != null && e.isJsonArray()) {
            for (JsonElement v : e.getAsJsonArray()) out.add(v.getAsString());
        }
        return out;
    }
}
