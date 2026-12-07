package org.relaychat.agent.relevance;

import com.google.gson.JsonParser;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * The conformance suite (relevance design §7.4): every vector of the shared files under {@code /relevance/vectors/}
 * (copied from the iOS repo's {@code infra/relay-browser/relevance/} by {@code Tools/relay-relevance-sync.sh}, which
 * records each file's SHA-256 in {@code /relevance/SOURCE}). Each field a vector names must match exactly.
 */
public class RelevanceVectorsTest {
    static final String[] FIELDS = {"show", "by", "priority", "size", "rule", "reason", "until", "reason_until"};

    static byte[] resource(String path) throws IOException {
        try (InputStream in = RelevanceVectorsTest.class.getResourceAsStream(path)) {
            if (in == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> json(String path) throws IOException {
        byte[] b = resource(path);
        assertNotNull("missing test resource " + path, b);
        return (Map<String, Object>) Relex.fromJson(JsonParser.parseString(new String(b, StandardCharsets.UTF_8)));
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> plain(String json) {
        return (Map<String, Object>) Relex.fromJson(JsonParser.parseString(json));
    }

    static String sha256(byte[] b) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
        StringBuilder sb = new StringBuilder();
        for (byte x : d) sb.append(String.format("%02x", x));
        return sb.toString();
    }

    /** The files SOURCE lists, with their hashes: {@code <sha256>  <path under relevance/>}. */
    static Map<String, String> manifest() throws IOException {
        byte[] b = resource("/relevance/SOURCE");
        assertNotNull("missing /relevance/SOURCE (run Tools/relay-relevance-sync.sh)", b);
        Map<String, String> out = new LinkedHashMap<String, String>();
        for (String line : new String(b, StandardCharsets.UTF_8).split("\n")) {
            if (line.startsWith("#") || line.trim().isEmpty()) continue;
            String[] parts = line.trim().split("\\s+", 2);
            out.put(parts[1], parts[0]);
        }
        return out;
    }

    @Test
    public void copiesMatchTheirRecordedHashes() throws Exception {
        Map<String, String> m = manifest();
        assertTrue("SOURCE lists no vector file", m.keySet().toString().contains("vectors/"));
        for (Map.Entry<String, String> en : m.entrySet()) {
            byte[] b = resource("/relevance/" + en.getKey());
            assertNotNull("SOURCE lists a missing file: " + en.getKey(), b);
            assertEquals("hash of " + en.getKey() + " (edited by hand? re-run Tools/relay-relevance-sync.sh)", en.getValue(), sha256(b));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    public void everyVectorPasses() throws Exception {
        int total = 0;
        List<String> mismatches = new ArrayList<String>();
        for (String file : manifest().keySet()) {
            if (!file.startsWith("vectors/")) continue;
            if (file.equals("vectors/compose-hub.json")) continue; // composition, not the evaluator: RelevanceComposeTest
            if (file.equals("vectors/returns.json")) continue; // "back …": RelevanceBackTest
            if (file.equals("vectors/apps-drawer.json")) continue; // the Apps drawer's sections and snaps: AppsDrawerTest
            if (file.equals("vectors/tile-geometry.json")) continue; // the Apps grid's tile sizes and rows: TileGeometryTest
            Map<String, Object> doc = json("/relevance/" + file);
            if (doc.containsKey("specs") && doc.containsKey("vectors")) {
                Map<String, Object> specs = (Map<String, Object>) doc.get("specs");
                for (Object vo : (List<Object>) doc.get("vectors")) {
                    total++;
                    Map<String, Object> vec = (Map<String, Object>) vo;
                    String scenario = (String) vec.get("scenario");
                    checkVerdict(file + " " + scenario, (Map<String, Object>) specs.get(scenario), (Map<String, Object>) vec.get("ctx"),
                            (Map<String, Object>) vec.get("want"), mismatches);
                }
            } else if (doc.containsKey("cases")) {
                for (Object co : (List<Object>) doc.get("cases")) {
                    total++;
                    Map<String, Object> c = (Map<String, Object>) co;
                    String where = file + " " + c.get("id") + " (" + c.get("src") + ")";
                    Map<String, Object> want = (Map<String, Object>) c.get("want");
                    Relex.Outcome o = Relex.evaluateExpression(c.get("ir"), (Map<String, Object>) c.get("ctx"), (Map<String, Object>) c.get("spec"));
                    if (want.containsKey("error")) {
                        if (!want.get("error").equals(o.error)) mismatches.add(where + ": want error " + want.get("error") + " got " + (o.error != null ? "error " + o.error : "value " + o.value));
                        continue;
                    }
                    if (o.error != null) {
                        mismatches.add(where + ": threw " + o.error);
                        continue;
                    }
                    if (!Relex.same(want.get("value"), o.value)) mismatches.add(where + ": value want " + want.get("value") + " got " + o.value);
                    Object wu = want.get("until");
                    Object gu = o.until == null ? null : (Object) (double) o.until;
                    if (!eq(wu, gu)) mismatches.add(where + ": until want " + wu + " got " + gu);
                }
                for (Object so : (List<Object>) doc.get("specs")) {
                    total++;
                    Map<String, Object> s = (Map<String, Object>) so;
                    checkVerdict(file + " " + s.get("id"), (Map<String, Object>) s.get("compiled"), (Map<String, Object>) s.get("ctx"),
                            (Map<String, Object>) s.get("want"), mismatches);
                }
            } else {
                fail(file + ": unknown vector format (keys " + doc.keySet() + "); teach RelevanceVectorsTest to read it");
            }
        }
        assertTrue("no vectors ran", total > 0);
        if (!mismatches.isEmpty()) {
            fail(mismatches.size() + " mismatches over " + total + " vectors:\n  "
                    + String.join("\n  ", mismatches.subList(0, Math.min(30, mismatches.size()))));
        }
        System.out.println("relevance vectors: " + total + " passed");
    }

    @Test
    @SuppressWarnings("unchecked")
    public void libraryFunctionsAreAllImplemented() throws Exception {
        if (!manifest().containsKey("library.json")) return; // until the canonical library.json is committed (P0)
        Map<String, Object> lib = json("/relevance/library.json");
        Object fns = lib.get("functions");
        List<String> names = new ArrayList<String>();
        if (fns instanceof Map) names.addAll(((Map<String, Object>) fns).keySet());
        else if (fns instanceof List) for (Object o : (List<Object>) fns) {
            if (o instanceof Map && ((Map<String, Object>) o).get("name") instanceof String) names.add((String) ((Map<String, Object>) o).get("name"));
        }
        assertTrue("library.json: no functions found", !names.isEmpty());
        List<String> known = java.util.Arrays.asList(Relex.FUNCTIONS);
        List<String> missing = new ArrayList<String>();
        for (String n : names) if (!known.contains(n)) missing.add(n);
        assertTrue("library.json functions the evaluator lacks: " + missing, missing.isEmpty());
    }

    static void checkVerdict(String where, Map<String, Object> spec, Map<String, Object> ctx, Map<String, Object> want, List<String> mismatches) {
        Relex.Verdict v;
        try {
            v = Relex.evaluate(spec, ctx);
        } catch (RuntimeException e) {
            mismatches.add(where + ": threw " + e);
            return;
        }
        for (String f : FIELDS) {
            if (!want.containsKey(f)) continue;
            Object g = got(v, f);
            if (!eq(want.get(f), g)) mismatches.add(where + " now=" + Relex.jsNum((Double) ctx.get("now")) + " " + f + ": want " + want.get(f) + " got " + g);
        }
    }

    /** Every catalog scenario's expectations (design §1) hold against the compiled specs (level 1 of §7.4). */
    @Test
    @SuppressWarnings("unchecked")
    public void catalogExpectationsHold() throws Exception {
        if (!manifest().containsKey("catalog.json")) return;
        Map<String, Object> catalog = json("/relevance/catalog.json");
        Map<String, Object> specs = (Map<String, Object>) json("/relevance/vectors/scenarios.json").get("specs");
        List<String> bad = new ArrayList<String>();
        int n = 0;
        for (Object so : (List<Object>) catalog.get("scenarios")) {
            Map<String, Object> sc = (Map<String, Object>) so;
            for (Object eo : (List<Object>) sc.get("expect")) {
                Map<String, Object> e = (Map<String, Object>) eo;
                double at = (Double) e.get("at");
                Map<String, Object> ctx = RelevanceComposeTest.hubDayCtx(sc, null, at);
                ctx.put("surface", e.get("surface") instanceof String ? e.get("surface") : ((Map<String, Object>) sc.get("base")).get("surface"));
                Relex.Verdict v = Relex.evaluate((Map<String, Object>) specs.get(sc.get("id")), ctx);
                n++;
                for (String f : new String[]{"show", "rule", "by", "size", "priority"}) {
                    if (!e.containsKey(f)) continue;
                    Object g = f.equals("priority") ? (Object) (double) v.priority : got(v, f);
                    if (!eq(e.get(f), g)) bad.add(sc.get("id") + " at " + Relex.jsNum(at) + " " + f + ": want " + e.get(f) + " got " + g);
                }
            }
        }
        assertTrue("no expectations", n > 0);
        assertTrue(bad.toString(), bad.isEmpty());
    }

    static Object got(Relex.Verdict v, String f) {
        switch (f) {
            case "show": return v.show;
            case "by": return v.by;
            case "priority": return (double) v.priority;
            case "size": return v.size;
            case "rule": return v.rule;
            case "reason": return v.reason;
            case "until": return v.until == null ? null : (double) v.until;
            default: return v.reasonUntil == null ? null : (double) v.reasonUntil;
        }
    }

    static boolean eq(Object want, Object got) {
        if (want == null || got == null) return want == got;
        if (want instanceof Double && got instanceof Double) return ((Double) want).doubleValue() == ((Double) got).doubleValue();
        return want.equals(got);
    }
}
