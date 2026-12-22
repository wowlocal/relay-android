package org.relaychat.agent.android.cloud;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

/**
 * The page-side scripts of the cloud hand-off ({@code assets/relay-agent/}): {@code cloud-transfer.js} (the shared
 * transfer library, v4 with {@code seedStores}, the same code iOS and the cloud engines run) and {@code cloud-hooks.js}
 * (the sync hooks: counts only, polled; a random name per WebView).
 */
public final class CloudScripts {
    private static String transfer;
    private static String hooks;
    private static String signals;
    private static String deviceProfile;

    private CloudScripts() {
    }

    /** Once per process with the app's context. */
    public static synchronized void configure(Context context) {
        if (transfer != null) return;
        transfer = asset(context, "relay-agent/cloud-transfer.js");
        hooks = asset(context, "relay-agent/cloud-hooks.js");
        signals = asset(context, "relay-agent/cloud-signals.js");
        try {
            deviceProfile = asset(context, "relay-agent/cloud-profile.js");
        } catch (IllegalStateException missing) {
            // Older asset bundles can still transfer the page using the cloud engine's defaults.
            deviceProfile = null;
        }
    }

    public static synchronized boolean configured() {
        return transfer != null;
    }

    /** transfer.js, to be followed by statements of an async function body ({@code return await __relayT.dump(…)}). */
    public static synchronized String transfer() {
        return transfer != null ? transfer : "";
    }

    /**
     * The signed-in check's generic signals (the service's GENERIC_SIGNALS text), to follow {@link #transfer} in an
     * async function body; it returns the signature.
     */
    public static synchronized String signals() {
        return signals != null ? signals : "return __relayT.pageSignature();";
    }

    /**
     * The page's device profile for the cloud engine (User-Agent string, languages, timezone, screen, device pixel
     * ratio: CloudDeviceProfile), as a synchronous function body returning it, or null when absent.
     */
    public static synchronized String deviceProfile() {
        return deviceProfile;
    }

    /** The sync hooks under {@code name}. */
    public static synchronized String hooks(String name) {
        return hooks != null ? hooks.replace("__RELAY_CLOUD__", name) : "";
    }

    static String asset(Context context, String name) {
        try (InputStream in = context.getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("missing asset " + name, e);
        }
    }

    /** A random JavaScript name ({@code __rc} + 16 hex). */
    public static String randomName() {
        byte[] b = new byte[8];
        new SecureRandom().nextBytes(b);
        StringBuilder s = new StringBuilder("__rc");
        for (byte x : b) s.append(String.format("%02x", x & 0xff));
        return s.toString();
    }
}
