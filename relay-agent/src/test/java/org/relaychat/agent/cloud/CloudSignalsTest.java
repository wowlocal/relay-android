package org.relaychat.agent.cloud;

import com.google.gson.JsonObject;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The phone's phoneSignature for the signed-in check: the service's generic signals, booleans and short codes only. */
public class CloudSignalsTest {
    @Test
    public void keepsTheSignalsAndDropsEverythingElse() {
        JsonObject raw = CloudJson.parseObject("{\"passwordField\":false,\"loginPath\":false,\"path\":\"/wp-admin/\",\"host\":\"wp.127.0.0.1.sslip.io:8982\","
                + "\"title\":\"Dashboard ‹ Lab — WordPress\",\"logoutAffordance\":true,\"loginAffordance\":true,\"signedOutText\":false,"
                + "\"authFailures\":0,\"apiCalls\":7,\"lastAuth\":\"ok\",\"wall\":null,"
                + "\"txt\":\"Howdy, admin — secret draft text\",\"links\":\"Log Out wp-login.php?action=logout\",\"html\":\"<html>…\"}");
        JsonObject s = CloudSignals.phoneSignature(raw);
        assertTrue(s.get("logoutAffordance").getAsBoolean());
        assertTrue(s.get("loginAffordance").getAsBoolean());
        assertFalse(s.get("signedOutText").getAsBoolean());
        assertEquals(0, s.get("authFailures").getAsInt());
        assertEquals(7, s.get("apiCalls").getAsInt());
        assertEquals("ok", s.get("lastAuth").getAsString());
        assertTrue(s.has("wall") && s.get("wall").isJsonNull());
        assertEquals("/wp-admin/", s.get("path").getAsString());
        // No page text beyond pageSignature's own short fields.
        assertFalse(s.has("txt"));
        assertFalse(s.has("links"));
        assertFalse(s.has("html"));
        assertFalse(s.toString().contains("secret draft"));
    }

    @Test
    public void codesAreKeptToTheirValues() {
        JsonObject s = CloudSignals.phoneSignature(CloudJson.parseObject("{\"lastAuth\":\"Bearer abc\",\"wall\":\"some page text\",\"authFailures\":-3,"
                + "\"signedOutText\":\"yes\"}"));
        assertTrue(s.get("lastAuth").isJsonNull());
        assertTrue(s.get("wall").isJsonNull());
        assertEquals(0, s.get("authFailures").getAsInt());
        assertFalse("a non-boolean is not a signal", s.has("signedOutText"));
        assertEquals("cf-chl", CloudSignals.phoneSignature(CloudJson.parseObject("{\"wall\":\"cf-chl\"}")).get("wall").getAsString());
        assertNull(CloudSignals.phoneSignature(CloudJson.parse("[]")));
    }

    @Test
    public void aPageWithoutTheObserverReportsNoApiSignals() {
        String w = CloudSignals.wrap("return s;");
        assertTrue(w.contains("!!globalThis.__relayObs"));
        assertTrue(w.contains("delete __relaySig.authFailures") && w.contains("delete __relaySig.apiCalls") && w.contains("delete __relaySig.lastAuth"));
        // Left out, not zero: the service compares only what the phone sent.
        JsonObject s = CloudSignals.phoneSignature(CloudJson.parseObject("{\"loginAffordance\":false}"));
        assertFalse(s.has("authFailures"));
        assertFalse(s.has("lastAuth"));
    }

    /** The asset is the service's GENERIC_SIGNALS text: its signals and its wall markers are the ones kept here. */
    @Test
    public void theAssetComputesTheseSignals() throws Exception {
        File f = new File("../relay-agent-android/src/main/assets/relay-agent/cloud-signals.js");
        String js = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        for (String k : new String[]{"logoutAffordance", "loginAffordance", "signedOutText", "authGate", "clientReady", "authFailures", "apiCalls", "lastAuth", "wall"}) {
            assertTrue(k, js.contains("s." + k + " ="));
        }
        assertTrue(js.contains("__relayT.pageSignature()"));
        StringBuilder walls = new StringBuilder();
        for (String w : CloudSignals.WALLS) {
            if (walls.length() > 0) walls.append(", ");
            walls.append('\'').append(w).append('\'');
        }
        assertTrue("the same wall markers, in order", js.contains("[" + walls + "]"));
        assertTrue(js.trim().endsWith("return s;"));
    }
}
