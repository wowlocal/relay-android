package org.relaychat.agent.cloud;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.util.Arrays;
import java.util.List;

/**
 * The phone's side of the signed-in check (relay-cloud-wire.md, "The signed-in check (takeover)"): the
 * {@code phoneSignature} the device syncs, made from the service's own GENERIC_SIGNALS script (asset
 * {@code cloud-signals.js}) and kept to booleans, counts and short codes: transfer.js {@code pageSignature()}
 * ({@code passwordField}, {@code loginPath}, {@code path}, {@code host}, {@code title}) plus {@code loginAffordance},
 * {@code logoutAffordance}, {@code signedOutText}, {@code authFailures}, {@code apiCalls}, {@code lastAuth}
 * ({@code ok} / {@code denied}) and {@code wall} (the matched marker). Every signal the phone sends is compared by the
 * service, which makes the check strict again; anything else the script returns is dropped (no page text).
 */
public final class CloudSignals {
    private CloudSignals() {
    }

    static final List<String> BOOLEANS = Arrays.asList("passwordField", "loginPath", "loginAffordance", "logoutAffordance", "signedOutText", "authGate", "clientReady");
    static final List<String> COUNTS = Arrays.asList("authFailures", "apiCalls");
    /** The service's wall markers (GENERIC_SIGNALS): {@code wall} is one of these or null. */
    public static final List<String> WALLS = Arrays.asList("cf-chl", "challenge-platform", "just a moment", "captcha-delivery", "px-captcha",
            "press & hold", "access denied", "pardon our interruption", "verify you are human");

    /**
     * The signals script ({@code body}, after transfer.js) wrapped so that a page without the sync hooks' observer
     * reports no API signals at all ({@code authFailures}, {@code apiCalls}, {@code lastAuth} left out) instead of
     * zeros: a signal the phone did not send is not compared.
     */
    public static String wrap(String body) {
        return "const __relayHadObs = !!globalThis.__relayObs;\n"
                + "const __relaySig = await (async () => {\n" + body + "\n})();\n"
                + "if (__relaySig && !__relayHadObs) { delete __relaySig.authFailures; delete __relaySig.apiCalls; delete __relaySig.lastAuth; }\n"
                + "return __relaySig;";
    }

    /** The script's answer as the wire's {@code phoneSignature}; null when it is not one. */
    public static JsonObject phoneSignature(JsonElement raw) {
        if (raw == null || !raw.isJsonObject()) return null;
        JsonObject in = raw.getAsJsonObject();
        JsonObject out = new JsonObject();
        for (String k : BOOLEANS) {
            if (in.has(k) && in.get(k).isJsonPrimitive() && in.get(k).getAsJsonPrimitive().isBoolean()) out.addProperty(k, in.get(k).getAsBoolean());
        }
        for (String k : COUNTS) {
            Long n = CloudJson.optNum(in, k);
            if (n != null) out.addProperty(k, Math.max(0, Math.min(n, 1_000_000)));
        }
        String lastAuth = CloudJson.optStr(in, "lastAuth");
        if (in.has("lastAuth")) {
            if ("ok".equals(lastAuth) || "denied".equals(lastAuth)) out.addProperty("lastAuth", lastAuth);
            else out.add("lastAuth", JsonNull.INSTANCE);
        }
        String wall = CloudJson.optStr(in, "wall");
        if (in.has("wall")) {
            if (wall != null && WALLS.contains(wall)) out.addProperty("wall", wall);
            else out.add("wall", JsonNull.INSTANCE);
        }
        // transfer.js pageSignature()'s own fields, as the devices always sent them (short).
        String path = CloudJson.optStr(in, "path");
        if (path != null) out.addProperty("path", path.length() > 300 ? path.substring(0, 300) : path);
        String host = CloudJson.optStr(in, "host");
        if (host != null) out.addProperty("host", host.length() > 253 ? host.substring(0, 253) : host);
        String title = CloudJson.optStr(in, "title");
        if (title != null) out.addProperty("title", title.length() > 120 ? title.substring(0, 120) : title);
        return out;
    }
}
