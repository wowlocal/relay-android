package org.relaychat.agent.apps;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The data a bot pushed for an app ({@code GET /v1/apps/{id}/data}: {@code {etag, updated_at, items: {key: {value,
 * updated_at}}}}), each value kept as its JSON text (iOS {@code RelayAppData}).
 */
public final class AppData {
    public static final class Item {
        /** The value as JSON. */
        public final String json;
        /** Unix ms. */
        public final long updatedAt;

        Item(String json, long updatedAt) {
            this.json = json;
            this.updatedAt = updatedAt;
        }
    }

    public final String etag;
    public final long updatedAt;
    /** Sorted by key. */
    public final Map<String, Item> items;

    AppData(String etag, long updatedAt, Map<String, Item> items) {
        this.etag = etag;
        this.updatedAt = updatedAt;
        this.items = Collections.unmodifiableMap(items);
    }

    /** Null when the body is not an object; items without a {@code value} are skipped. */
    public static AppData decode(byte[] body) {
        JsonObject o = Util.parseObject(body);
        if (o == null) {
            return null;
        }
        Map<String, Item> items = new TreeMap<String, Item>();
        JsonElement raw = o.get("items");
        if (raw != null && raw.isJsonObject()) {
            for (Map.Entry<String, JsonElement> e : raw.getAsJsonObject().entrySet()) {
                if (!e.getValue().isJsonObject() || !e.getValue().getAsJsonObject().has("value")) {
                    continue;
                }
                JsonObject entry = e.getValue().getAsJsonObject();
                items.put(e.getKey(), new Item(Util.toJson(entry.get("value")), Util.num(entry, "updated_at", 0)));
            }
        }
        String etag = Util.str(o, "etag");
        return new AppData(etag != null ? etag : "", Util.num(o, "updated_at", 0), items);
    }

    public List<String> keys() {
        return new ArrayList<String>(items.keySet());
    }

    /** {@code {etag, updated_at, items: {key: {value, updated_at}}}} for {@code /__data}, keys sorted. */
    public byte[] indexJson() {
        StringBuilder b = new StringBuilder();
        b.append("{\"etag\":").append(Util.toJson(new JsonPrimitive(etag)))
                .append(",\"updated_at\":").append(updatedAt).append(",\"items\":{");
        boolean first = true;
        for (Map.Entry<String, Item> e : items.entrySet()) {
            if (!first) b.append(',');
            first = false;
            b.append(Util.toJson(new JsonPrimitive(e.getKey()))).append(":{\"value\":").append(e.getValue().json)
                    .append(",\"updated_at\":").append(e.getValue().updatedAt).append('}');
        }
        return Util.utf8(b.append("}}").toString());
    }

    /** What {@code /__data} answers before any data came. */
    public static byte[] emptyIndexJson() {
        return Util.utf8("{\"etag\":\"\",\"updated_at\":0,\"items\":{}}");
    }
}
