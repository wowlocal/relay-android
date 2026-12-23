package org.relaychat.agent.control;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** The live settings for one agent. Never persisted in device preferences. */
public final class AgentProfile {
    private AgentProfile() {}

    public static boolean matches(String query, String... fields) {
        StringBuilder text = new StringBuilder();
        for (String field : fields) if (field != null) text.append(field).append(' ');
        String value = text.toString().toLowerCase(Locale.ROOT);
        for (String word : query.trim().toLowerCase(Locale.ROOT).split("\\s+")) {
            if (!value.contains(word)) return false;
        }
        return true;
    }

    private static String text(JsonObject obj, String key) {
        JsonElement v = obj.get(key);
        if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isString()) throw new IllegalArgumentException();
        return v.getAsString();
    }

    private static boolean flag(JsonObject obj, String key) {
        JsonElement v = obj.get(key);
        if (v == null || !v.isJsonPrimitive() || !v.getAsJsonPrimitive().isBoolean()) throw new IllegalArgumentException();
        return v.getAsBoolean();
    }

    public static final class Skill {
        public final String id, description, category, locked;
        public final boolean enabled;

        private Skill(JsonObject obj) {
            id = text(obj, "id");
            if (id.isEmpty()) throw new IllegalArgumentException();
            description = text(obj, "description");
            category = text(obj, "category");
            locked = obj.has("locked") ? text(obj, "locked") : null;
            enabled = flag(obj, "enabled");
        }

        private Skill(Skill source, boolean value) {
            id = source.id;
            category = source.category;
            description = source.description;
            locked = source.locked;
            enabled = value;
        }

        public Skill withEnabled(boolean value) {
            return new Skill(this, value);
        }

        public String title() {
            String name = id.substring(id.lastIndexOf('/') + 1).replace('-', ' ');
            return name.isEmpty() ? id : name.substring(0, 1).toUpperCase(Locale.ROOT) + name.substring(1);
        }

        public JsonObject update(boolean on) {
            JsonObject args = new JsonObject();
            args.addProperty("id", id);
            args.addProperty("enabled", on);
            return args;
        }

        public boolean acknowledged(JsonObject result, boolean on) {
            try {
                return result != null && flag(result, "ok") && id.equals(text(result, "id")) && on == flag(result, "enabled");
            } catch (RuntimeException invalid) {
                return false;
            }
        }
    }

    public static final class Memory {
        public final String id;
        public final boolean enabled;
        public final List<String> entries = new ArrayList<>();

        private Memory(JsonObject obj) {
            id = text(obj, "id");
            if (!"user".equals(id) && !"memory".equals(id)) throw new IllegalArgumentException();
            enabled = flag(obj, "enabled");
            for (JsonElement e : obj.getAsJsonArray("entries")) {
                if (!enabled || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString()) throw new IllegalArgumentException();
                entries.add(e.getAsString());
            }
        }
    }

    public static List<Skill> skills(JsonObject response) {
        try {
            ArrayList<Skill> rows = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (JsonElement o : response.getAsJsonArray("skills")) {
                Skill row = new Skill(o.getAsJsonObject());
                if (rows.size() >= 1000 || !seen.add(row.id)) return null;
                rows.add(row);
            }
            return rows;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    public static List<Memory> memory(JsonObject response) {
        try {
            ArrayList<Memory> groups = new ArrayList<>();
            for (JsonElement o : response.getAsJsonArray("groups")) groups.add(new Memory(o.getAsJsonObject()));
            if (groups.size() != 2 || groups.get(0).id.equals(groups.get(1).id)) return null;
            return groups;
        } catch (RuntimeException invalid) {
            return null;
        }
    }
}
