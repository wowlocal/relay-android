package org.relaychat.agent.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Warm sync (docs relay-cloud-handoff.md, "What moves, and when" step 1; iOS {@code CloudDelta} and
 * {@code CloudSync}'s page loop): one read of a task page ({@link Snapshot}), what the cloud's shadow has of it as far
 * as the phone knows ({@link Mirror}, also the base of the take-back's merges), the delta between them
 * ({@link #compute}), the byte budgets ({@link Budget}: 256 KB per origin per minute, 2 MB per origin in the shadow) and
 * the per-page state machine ({@link PageSync}: seq, acknowledgements, {@code need_full}, {@code over_budget}). Pure and
 * single-threaded: the Android engine drives it from its one cloud thread.
 */
public final class CloudSyncState {
    private CloudSyncState() {
    }

    /**
     * A final upload, its acknowledgement and the document recheck form one operation.
     * Reserve every sibling before taking any snapshots. A background poll between
     * those steps would change the mirror, or make a warm budget refusal look like
     * a failed final upload. Shared by the commit worker and the sync thread.
     */
    public static final class ReturnWindow {
        private final Map<String, String> owners = new HashMap<>();

        public synchronized boolean reserve(List<String> keys, String token) {
            if (token == null || token.isEmpty() || keys.isEmpty()) return false;
            for (String key : keys) if (owners.containsKey(key)) return false;
            for (String key : keys) owners.put(key, token);
            return true;
        }

        /** A null token is a warm read. Late reads from an earlier return cannot join a retry. */
        public synchronized boolean permits(String key, String token) {
            return java.util.Objects.equals(owners.get(key), token);
        }

        public synchronized void release(List<String> keys, String token) {
            for (String key : keys) if (token != null && token.equals(owners.get(key))) owners.remove(key);
        }

        /** The page is gone. */
        public synchronized void forget(String key) {
            owners.remove(key);
        }

        /** How many tabs move together under {@code token}. */
        public synchronized int tabs(String token) {
            int n = 0;
            for (String owner : owners.values()) if (owner.equals(token)) n++;
            return n;
        }
    }

    /**
     * The stores of each origin as the current return read them first. Its tabs share one storage, and the service takes
     * them together only when they agree, while a live page writes between two reads. The sync thread's.
     */
    public static final class ReturnStores {
        private String token;
        private final Set<String> pages = new HashSet<String>();
        private final Map<String, Snapshot> origins = new HashMap<String, Snapshot>();

        /** Gives {@code read} the stores another tab of {@code token} read first, or keeps its own for the others. */
        public void share(Snapshot read, String page, String token) {
            if (!token.equals(this.token)) {
                clear();
                this.token = token;
            }
            pages.add(page);
            Snapshot first = origins.get(read.origin);
            if (first == null) {
                origins.put(read.origin, read);
                return;
            }
            read.localStorage = first.localStorage;
            read.indexedDB = first.indexedDB;
            read.cacheStorage = first.cacheStorage;
            read.nonExtractableKeys = first.nonExtractableKeys;
        }

        /** A tab of the attempt failed, was let go or is gone: the next one reads everything again. */
        public void drop(String page) {
            if (pages.contains(page)) clear();
        }

        private void clear() {
            token = null;
            pages.clear();
            origins.clear();
        }
    }

    /**
     * One read of a task page. A null part was not read this time (a cheap read: cookies and the URL only; IndexedDB
     * and Cache Storage only when they changed).
     */
    public static final class Snapshot {
        public final String url;
        /** {@code scheme://host[:port]} of the page. */
        public final String origin;
        /** Cookie key → the wire's cookie object, of the hosts in play. */
        public final Map<String, JsonObject> cookies = new LinkedHashMap<String, JsonObject>();
        public Map<String, String> localStorage;
        public Map<String, String> sessionStorage;
        public JsonArray indexedDB;
        public JsonArray cacheStorage;
        public Boolean nonExtractableKeys;
        /** The wire's delta fields besides cookies and origins ({@code pageState}, {@code hosts}, {@code history}, …). */
        public final Map<String, JsonElement> misc = new LinkedHashMap<String, JsonElement>();

        public Snapshot(String url, String origin) {
            this.url = url;
            this.origin = origin;
        }

        // The local document and input counter. It never travels in a sync frame.
        public String returnRevision;

        private JsonElement draft() {
            JsonElement state = misc.get("pageState");
            return state != null && state.isJsonObject() ? state.getAsJsonObject().get("fields") : null;
        }

        /**
         * Why the page read again after a protected upload is no longer the one that was sent (null: it still is): another
         * address ({@code page}), other cookies ({@code cookies}) or something typed ({@code input}). The page's stores are
         * left out on purpose: they are sent as one copy taken behind the network fence, a live page never stops writing to
         * them, and the cloud checks the sign-in before it takes the page over (a refusal leaves the tab here).
         */
        public String returnChange(Snapshot current) {
            if (current == null || !url.equals(current.url) || !origin.equals(current.origin)) return "page";
            if (!signIn(cookies).equals(signIn(current.cookies))) return "cookies";
            if (returnRevision == null || !returnRevision.equals(current.returnRevision)
                    || !java.util.Objects.equals(draft(), current.draft())) return "input";
            return null;
        }

        /** The cookies without their lifetimes: sites renew those on a timer, and the sign-in stays the same. */
        private static Map<String, JsonObject> signIn(Map<String, JsonObject> cookies) {
            Map<String, JsonObject> out = new HashMap<String, JsonObject>();
            for (Map.Entry<String, JsonObject> e : cookies.entrySet()) {
                JsonObject cookie = e.getValue().deepCopy();
                cookie.remove("expires");
                out.put(e.getKey(), cookie);
            }
            return out;
        }

        /** The hosts in play the snapshot named ({@code misc.hosts}). */
        public List<String> hosts() {
            JsonElement h = misc.get("hosts");
            return h != null && h.isJsonArray() ? CloudJson.strings(h.getAsJsonArray()) : new ArrayList<String>();
        }
    }

    /** What the shadow holds of one origin (bytes of JSON). */
    public static final class OriginSize {
        public int localStorage;
        public int sessionStorage;
        public int indexedDB;
        public int cacheStorage;

        public int total() {
            return localStorage + sessionStorage + indexedDB + cacheStorage;
        }

        OriginSize copy() {
            OriginSize s = new OriginSize();
            s.localStorage = localStorage;
            s.sessionStorage = sessionStorage;
            s.indexedDB = indexedDB;
            s.cacheStorage = cacheStorage;
            return s;
        }
    }

    /**
     * What the cloud's shadow of one page has, as far as the phone knows (what it sent and the service acknowledged):
     * enough to send only what changed, and the base of the take-back's merges.
     */
    public static final class Mirror {
        /** Cookie key → hash of the cookie's canonical JSON (any change of value, expiry or flags is a change). */
        public final Map<String, String> cookies = new HashMap<String, String>();
        /**
         * Cookie key → {@code CloudJson.hash(value)}: the base of the three-way cookie merge. Hashes only, like every other
         * field, so the mirror can be kept on disk across a process death ({@link CloudMirrorStore}): no cookie value is
         * ever written there.
         */
        public final Map<String, String> cookieValues = new HashMap<String, String>();
        /** Origin → key → hash of the value. */
        public final Map<String, Map<String, String>> localStorage = new HashMap<String, Map<String, String>>();
        public final Map<String, Map<String, String>> sessionStorage = new HashMap<String, Map<String, String>>();
        /** Origin → store key → hash. */
        public final Map<String, Map<String, String>> stores = new HashMap<String, Map<String, String>>();
        /** Origin → hash of its Cache Storage dump. */
        public final Map<String, String> caches = new HashMap<String, String>();
        /** Delta field → hash of its canonical JSON (pageState carries field values: never kept as text). */
        public final Map<String, String> misc = new HashMap<String, String>();
        public final Map<String, OriginSize> sizes = new HashMap<String, OriginSize>();
        /** Every host the page named while synced (the import filter's hosts). */
        public final Set<String> hosts = new TreeSet<String>();

        public int size(String origin) {
            OriginSize s = sizes.get(origin);
            return s != null ? s.total() : 0;
        }

        public Mirror copy() {
            Mirror m = new Mirror();
            m.cookies.putAll(cookies);
            m.cookieValues.putAll(cookieValues);
            for (Map.Entry<String, Map<String, String>> e : localStorage.entrySet()) m.localStorage.put(e.getKey(), new HashMap<String, String>(e.getValue()));
            for (Map.Entry<String, Map<String, String>> e : sessionStorage.entrySet()) m.sessionStorage.put(e.getKey(), new HashMap<String, String>(e.getValue()));
            for (Map.Entry<String, Map<String, String>> e : stores.entrySet()) m.stores.put(e.getKey(), new HashMap<String, String>(e.getValue()));
            m.caches.putAll(caches);
            m.misc.putAll(misc);
            for (Map.Entry<String, OriginSize> e : sizes.entrySet()) m.sizes.put(e.getKey(), e.getValue().copy());
            m.hosts.addAll(hosts);
            return m;
        }

        /** The mirror as JSON: hashes, sizes and hosts only (never a value). */
        public JsonObject encode() {
            JsonObject o = new JsonObject();
            o.add("cookies", CloudJson.toObject(cookies));
            o.add("cookieValues", CloudJson.toObject(cookieValues));
            o.add("localStorage", nested(localStorage));
            o.add("sessionStorage", nested(sessionStorage));
            o.add("stores", nested(stores));
            o.add("caches", CloudJson.toObject(caches));
            o.add("misc", CloudJson.toObject(misc));
            JsonObject sz = new JsonObject();
            for (Map.Entry<String, OriginSize> e : sizes.entrySet()) {
                JsonObject x = new JsonObject();
                x.addProperty("localStorage", e.getValue().localStorage);
                x.addProperty("sessionStorage", e.getValue().sessionStorage);
                x.addProperty("indexedDB", e.getValue().indexedDB);
                x.addProperty("cacheStorage", e.getValue().cacheStorage);
                sz.add(e.getKey(), x);
            }
            o.add("sizes", sz);
            o.add("hosts", CloudJson.array(hosts));
            return o;
        }

        public static Mirror decode(JsonObject o) {
            Mirror m = new Mirror();
            if (o == null) return m;
            m.cookies.putAll(CloudJson.stringMap(o.get("cookies")));
            m.cookieValues.putAll(CloudJson.stringMap(o.get("cookieValues")));
            unnest(o.get("localStorage"), m.localStorage);
            unnest(o.get("sessionStorage"), m.sessionStorage);
            unnest(o.get("stores"), m.stores);
            m.caches.putAll(CloudJson.stringMap(o.get("caches")));
            m.misc.putAll(CloudJson.stringMap(o.get("misc")));
            JsonObject sz = CloudJson.obj(o, "sizes");
            if (sz != null) {
                for (Map.Entry<String, JsonElement> e : sz.entrySet()) {
                    if (!e.getValue().isJsonObject()) continue;
                    JsonObject x = e.getValue().getAsJsonObject();
                    OriginSize s = new OriginSize();
                    s.localStorage = (int) CloudJson.num(x, "localStorage", 0);
                    s.sessionStorage = (int) CloudJson.num(x, "sessionStorage", 0);
                    s.indexedDB = (int) CloudJson.num(x, "indexedDB", 0);
                    s.cacheStorage = (int) CloudJson.num(x, "cacheStorage", 0);
                    m.sizes.put(e.getKey(), s);
                }
            }
            m.hosts.addAll(CloudJson.strings(CloudJson.arr(o, "hosts")));
            return m;
        }

        private static JsonObject nested(Map<String, Map<String, String>> in) {
            JsonObject o = new JsonObject();
            for (Map.Entry<String, Map<String, String>> e : in.entrySet()) o.add(e.getKey(), CloudJson.toObject(e.getValue()));
            return o;
        }

        private static void unnest(JsonElement in, Map<String, Map<String, String>> out) {
            if (in == null || !in.isJsonObject()) return;
            for (Map.Entry<String, JsonElement> e : in.getAsJsonObject().entrySet()) {
                out.put(e.getKey(), new HashMap<String, String>(CloudJson.stringMap(e.getValue())));
            }
        }

        /** Key → hash of an origin's area (the merge's base); empty when none was synced. */
        public Map<String, String> localStorageOf(String origin) {
            Map<String, String> m = localStorage.get(origin);
            return m != null ? m : new HashMap<String, String>();
        }

        public Map<String, String> sessionStorageOf(String origin) {
            Map<String, String> m = sessionStorage.get(origin);
            return m != null ? m : new HashMap<String, String>();
        }

        public Map<String, String> storesOf(String origin) {
            Map<String, String> m = stores.get(origin);
            return m != null ? m : new HashMap<String, String>();
        }
    }

    /** A delta and the mirror it leads to once the service acknowledges it. */
    public static final class Delta {
        /** The wire's {@code d}. */
        public final JsonObject delta;
        public final Mirror mirror;
        /** The JSON size of the whole delta. */
        public final int bytes;
        /** The JSON size of its origin part (what the per-origin budget counts). */
        public final int originBytes;

        Delta(JsonObject delta, Mirror mirror, int bytes, int originBytes) {
            this.delta = delta;
            this.mirror = mirror;
            this.bytes = bytes;
            this.originBytes = originBytes;
        }

        public boolean isEmpty() {
            return delta.size() == 0;
        }
    }

    /**
     * The delta from {@code old} to {@code snapshot}. {@code full}: everything again (the service asked, the socket
     * reconnected, an acknowledgement timed out), replacing the shadow.
     */
    public static Delta compute(Snapshot snapshot, Mirror old, boolean full) {
        return compute(snapshot, old, full, true);
    }

    private static Delta compute(Snapshot snapshot, Mirror old, boolean full, boolean measureFrame) {
        Mirror mirror = old.copy();
        JsonObject delta = new JsonObject();
        if (full) {
            mirror.cookies.clear();
            mirror.cookieValues.clear();
            mirror.misc.clear();
        }
        // Cookies of the hosts in play.
        JsonArray up = new JsonArray();
        List<String> keys = new ArrayList<String>(snapshot.cookies.keySet());
        Collections.sort(keys);
        for (String key : keys) {
            JsonObject cookie = snapshot.cookies.get(key);
            String text = CloudJson.hash(CloudJson.canonical(cookie));
            if (!text.equals(mirror.cookies.get(key))) {
                JsonObject c = cookie.deepCopy();
                c.addProperty("key", key);
                up.add(c);
                mirror.cookies.put(key, text);
            }
            mirror.cookieValues.put(key, CloudJson.hash(CloudJson.str(cookie, "value", "")));
        }
        List<String> gone = new ArrayList<String>();
        for (String key : mirror.cookies.keySet()) if (!snapshot.cookies.containsKey(key)) gone.add(key);
        Collections.sort(gone);
        for (String key : gone) {
            mirror.cookies.remove(key);
            mirror.cookieValues.remove(key);
        }
        if (up.size() > 0) delta.add("cookies_up", up);
        if (!gone.isEmpty()) delta.add("cookies_del", CloudJson.array(gone));
        // The page's origin.
        String origin = snapshot.origin;
        JsonObject part = new JsonObject();
        OriginSize size = mirror.sizes.containsKey(origin) ? mirror.sizes.get(origin).copy() : new OriginSize();
        if (snapshot.localStorage != null) {
            size.localStorage = area(snapshot.localStorage, origin, "ls", "localStorage_full", mirror.localStorage, full, part);
        }
        if (snapshot.sessionStorage != null) {
            size.sessionStorage = area(snapshot.sessionStorage, origin, "ss", "sessionStorage_full", mirror.sessionStorage, full, part);
        }
        if (snapshot.indexedDB != null) {
            Map<String, String> hashes = CloudMerge.storeHashes(snapshot.indexedDB);
            if (full || !hashes.equals(mirror.stores.get(origin))) {
                part.add("indexedDB", snapshot.indexedDB);
                if (snapshot.nonExtractableKeys != null) part.addProperty("nonExtractableKeys", snapshot.nonExtractableKeys);
            }
            mirror.stores.put(origin, hashes);
            size.indexedDB = CloudJson.size(snapshot.indexedDB);
        }
        if (snapshot.cacheStorage != null) {
            String hash = CloudJson.hashJson(snapshot.cacheStorage);
            if (full || !hash.equals(mirror.caches.get(origin))) part.add("cacheStorage", snapshot.cacheStorage);
            mirror.caches.put(origin, hash);
            size.cacheStorage = CloudJson.size(snapshot.cacheStorage);
        }
        mirror.sizes.put(origin, size);
        int originBytes = 0;
        if (part.size() > 0) {
            JsonObject origins = new JsonObject();
            origins.add(origin, part);
            delta.add("origins", origins);
            // The two potentially large arrays were already measured for
            // the merge base. Count them once, not again per envelope.
            JsonObject measured = new JsonObject();
            int payloadBytes = 0;
            for (Map.Entry<String, JsonElement> field : part.entrySet()) {
                String name = field.getKey();
                if (name.equals("indexedDB") || name.equals("cacheStorage")) {
                    measured.add(name, new JsonArray());
                    payloadBytes += (name.equals("indexedDB") ? size.indexedDB : size.cacheStorage) - 2;
                } else {
                    measured.add(name, field.getValue());
                }
            }
            JsonObject envelope = new JsonObject();
            envelope.add(origin, measured);
            originBytes = payloadBytes + CloudJson.size(envelope);
        }
        // The page's address, its state, the hosts in play, …
        Map<String, JsonElement> misc = new LinkedHashMap<String, JsonElement>(snapshot.misc);
        misc.put("url", new com.google.gson.JsonPrimitive(snapshot.url));
        List<String> miscKeys = new ArrayList<String>(misc.keySet());
        Collections.sort(miscKeys);
        for (String key : miscKeys) {
            JsonElement value = misc.get(key);
            if (value == null) continue;
            String text = CloudJson.hash(CloudJson.canonical(value));
            if (full || !text.equals(mirror.misc.get(key))) {
                delta.add(key, value);
                mirror.misc.put(key, text);
            }
        }
        for (String host : snapshot.hosts()) mirror.hosts.add(host.toLowerCase(java.util.Locale.ROOT));
        String host = CloudSite.httpHost(snapshot.url);
        if (host != null) mirror.hosts.add(host);
        int bytes = !measureFrame || delta.size() == 0 ? 0 : CloudJson.size(delta);
        return new Delta(delta, mirror, bytes, originBytes);
    }

    private static int area(Map<String, String> now, String origin, String prefix, String fullName,
                            Map<String, Map<String, String>> hashes, boolean full, JsonObject part) {
        Map<String, String> sent = full || !hashes.containsKey(origin) ? new HashMap<String, String>() : hashes.get(origin);
        Map<String, String> nowHashes = new HashMap<String, String>();
        int bytes = 0;
        JsonObject set = new JsonObject();
        List<String> keys = new ArrayList<String>(now.keySet());
        Collections.sort(keys);
        for (String key : keys) {
            String value = now.get(key);
            String hash = CloudJson.hash(value);
            nowHashes.put(key, hash);
            bytes += key.getBytes(StandardCharsets.UTF_8).length + (value != null ? value.getBytes(StandardCharsets.UTF_8).length : 0);
            if (!hash.equals(sent.get(key))) set.addProperty(key, value);
        }
        if (full) {
            part.add(fullName, CloudJson.toObject(now));
        } else {
            List<String> removed = new ArrayList<String>();
            for (String key : sent.keySet()) if (!now.containsKey(key)) removed.add(key);
            Collections.sort(removed);
            if (set.size() > 0) part.add(prefix + "_set", set);
            if (!removed.isEmpty()) part.add(prefix + "_del", CloudJson.array(removed));
        }
        hashes.put(origin, nowHashes);
        return bytes;
    }

    // MARK: Budgets (finding 10)

    /** 256 KB per origin per minute, and 2 MB per origin in the shadow. Over either, the page is kept on the phone. */
    public static final class Budget {
        public static final int BYTES_PER_MINUTE = 256 * 1024;
        public static final int SHADOW_LIMIT = 2 * 1024 * 1024;
        public static final long WINDOW_MS = 60_000;

        /** {@code ok}, or why not (the row's words). */
        public static final class Verdict {
            public final boolean ok;
            public final boolean overRate;
            public final int bytes;

            Verdict(boolean ok, boolean overRate, int bytes) {
                this.ok = ok;
                this.overRate = overRate;
                this.bytes = bytes;
            }

            public String reason() {
                if (ok) return null;
                return overRate ? "too much page data (over 256 KB a minute)" : "too much page data (over 2 MB)";
            }
        }

        public enum Lane {
            WARM(BYTES_PER_MINUTE), INITIAL(SHADOW_LIMIT), RETURN(Integer.MAX_VALUE);

            final int limit;
            Lane(int limit) { this.limit = limit; }

            static Lane frame(boolean full, String token, int bytes) {
                if (token != null) return RETURN;
                return full && bytes > BYTES_PER_MINUTE ? INITIAL : WARM;
            }
        }

        private final Map<String, List<long[]>> sent = new HashMap<String, List<long[]>>();

        /** What the origin sent within the window before {@code nowMs}. */
        public int sentInWindow(String origin, long nowMs) {
            return sentInWindow(origin, nowMs, Lane.WARM);
        }

        private int sentInWindow(String origin, long nowMs, Lane lane) {
            List<long[]> list = sent.get(origin);
            if (list == null) return 0;
            int n = 0;
            for (long[] s : list) if (s[2] == lane.ordinal() && nowMs - s[0] < WINDOW_MS) n += (int) s[1];
            return n;
        }

        /** May a delta of {@code bytes} for {@code origin} go out, with the shadow then holding {@code shadowSize} of it. */
        public Verdict check(String origin, int bytes, int shadowSize, long nowMs) {
            return check(origin, bytes, shadowSize, nowMs, Lane.WARM);
        }

        public Verdict check(String origin, int bytes, int shadowSize, long nowMs, Lane lane) {
            // The one-shot receipt, not a warm shadow, owns a protected return.
            if (lane == Lane.RETURN) return new Verdict(true, false, 0);
            int largest = Math.max(bytes, shadowSize);
            if (largest > SHADOW_LIMIT) return new Verdict(false, false, largest);
            int total = sentInWindow(origin, nowMs, lane) + bytes;
            if (total > lane.limit) return new Verdict(false, true, total);
            return new Verdict(true, false, 0);
        }

        public void record(String origin, int bytes, long nowMs) {
            record(origin, bytes, nowMs, Lane.WARM);
        }

        public void record(String origin, int bytes, long nowMs, Lane lane) {
            if (lane == Lane.RETURN || bytes <= 0) return;
            List<long[]> list = sent.get(origin);
            List<long[]> kept = new ArrayList<long[]>();
            if (list != null) for (long[] s : list) if (nowMs - s[0] < WINDOW_MS) kept.add(s);
            kept.add(new long[]{nowMs, bytes, lane.ordinal()});
            sent.put(origin, kept);
        }
    }

    // MARK: One page's sync

    /** The hosts and addresses whose cookies a page's read covers besides its own. */
    public static final class Scope {
        public final Set<String> hosts = new TreeSet<String>();
        public final List<String> urls = new ArrayList<String>();
    }

    /**
     * What a read of {@code self} covers of the other followed pages of its site: their hosts and their addresses (a path
     * cookie, WordPress's {@code /wp-admin} one, is read only at an address under its path). The shadow keeps one
     * cookie jar per site and a full sync replaces it, so a page's read carries the site's cookies its siblings hold
     * too; else one page's full sync (its first, or after an acknowledgement that never came) would drop another
     * page's sign-in from the shadow, and a takeover would land signed out.
     */
    public static Scope siblingScope(PageSync self, Iterable<PageSync> pages) {
        Scope out = new Scope();
        if (self == null || self.site == null) return out;
        for (PageSync p : pages) {
            if (p == null || p == self || !self.site.equals(p.site)) continue;
            out.hosts.addAll(p.mirror.hosts);
            String h = p.lastUrl != null ? CloudSite.httpHost(p.lastUrl) : null;
            if (h != null) {
                out.hosts.add(h);
                if (!out.urls.contains(p.lastUrl)) out.urls.add(p.lastUrl);
            }
        }
        return out;
    }

    /**
     * One task page's warm sync, as the engine drives it: {@link #prepare} reads a snapshot into the frame to send
     * (or a budget refusal), {@link #sent} records it, and the service's {@code synced} ({@link #acked}),
     * {@code need_full}, {@code over_budget}, an acknowledgement that never came ({@link #ackTimedOut}) or a socket drop
     * ({@link #socketDropped}) move it on. A page counts as synced (the committable rule) when a sync went through on
     * this socket and none is owed in full.
     */
    public static final class PageSync {
        public final String key;
        public String site;
        public Mirror mirror = new Mirror();
        public int seq;
        public boolean needFull = true;
        public boolean everSynced;
        public String overBudget;
        public long lastSyncedAt = -1;
        public int syncs;
        public long bytesSent;
        public final Budget budget = new Budget();
        /** The frame waiting for its acknowledgement: its seq, the mirror it leads to, when it went. */
        public int pendingSeq = -1;
        public String pendingSnapshot;
        public String confirmedSnapshot;
        Mirror pendingMirror;
        public long pendingAt = -1;
        /** IndexedDB / Cache Storage changed (or a navigation): the next read includes them. */
        public boolean bigDirty = true;
        /** The shadow is behind since a refresh in flight at the commit (the cloud re-reads that origin). */
        public boolean dirtyAtCommit;
        /** The page's address at its last read (its siblings read its path cookies there: {@link #siblingScope}). */
        public String lastUrl;

        public PageSync(String key, String site) {
            this.key = key;
            this.site = site;
        }

        /** What {@link #prepare} decided. */
        public static final class Outgoing {
            /** The text frame to send, or null (nothing changed, or refused). */
            public final String frame;
            /** The budget's refusal ("too much page data …"), else null. */
            public final String refused;
            /** The refusal is a rate one: try again after the window. */
            public final boolean retryAfterWindow;
            public final int originBytes;
            public final String origin;
            final Delta delta;

            Outgoing(String frame, String refused, boolean retryAfterWindow, int originBytes, String origin, Delta delta) {
                this.frame = frame;
                this.refused = refused;
                this.retryAfterWindow = retryAfterWindow;
                this.originBytes = originBytes;
                this.origin = origin;
                this.delta = delta;
            }
        }

        /** Whether a sync is waiting for its acknowledgement (one delta at a time per page). */
        public boolean inFlight() {
            return pendingSeq >= 0;
        }

        /** Builds the next frame from {@code snapshot}; null frame when nothing changed. */
        public Outgoing prepare(Snapshot snapshot, long nowMs) {
            return prepare(snapshot, nowMs, null);
        }

        public Outgoing prepare(Snapshot snapshot, long nowMs, String returnSnapshot) {
            lastUrl = snapshot.url;
            boolean full = needFull || returnSnapshot != null;
            Delta d = compute(snapshot, mirror, full, false);
            if (d.isEmpty() && !full) return new Outgoing(null, null, false, 0, snapshot.origin, d);
            Budget.Lane lane = Budget.Lane.frame(full, returnSnapshot, d.originBytes);
            Budget.Verdict verdict = budget.check(snapshot.origin, d.originBytes, d.mirror.size(snapshot.origin), nowMs, lane);
            if (!verdict.ok) {
                overBudget = verdict.reason();
                // The shadow is behind now: the next sync that fits goes in full.
                needFull = true;
                return new Outgoing(null, overBudget, verdict.overRate, d.originBytes, snapshot.origin, d);
            }
            if (returnSnapshot != null) d.delta.addProperty("returnSnapshot", returnSnapshot);
            int base = seq;
            String frame = CloudWire.sync(site, key, base + 1, full ? null : base, full, d.delta);
            return new Outgoing(frame, null, false, d.originBytes, snapshot.origin, d);
        }

        /** The frame of {@code out} went out at {@code nowMs}. */
        public void sent(Outgoing out, long nowMs) {
            seq += 1;
            pendingSeq = seq;
            pendingMirror = out.delta.mirror;
            pendingAt = nowMs;
            pendingSnapshot = CloudJson.optStr(out.delta.delta, "returnSnapshot");
            budget.record(out.origin, out.originBytes, nowMs, Budget.Lane.frame(needFull, pendingSnapshot, out.originBytes));
            bytesSent += out.frame != null ? out.frame.length() : 0;
            syncs++;
        }

        /** The send failed: nothing is known to be there. */
        public void sendFailed() {
            needFull = true;
        }

        /** {@code synced} for {@code ackSeq}; true when it acknowledged the pending frame (the mirror moves on). */
        public boolean acked(int ackSeq, long nowMs) {
            return acked(ackSeq, nowMs, null);
        }

        public boolean acked(int ackSeq, long nowMs, String returned) {
            if (ackSeq != pendingSeq || pendingMirror == null) return false;
            if (!java.util.Objects.equals(pendingSnapshot, returned)) {
                ackTimedOut();
                return false;
            }
            if (returned != null) confirmedSnapshot = returned;
            pendingSnapshot = null;
            mirror = pendingMirror;
            pendingMirror = null;
            pendingSeq = -1;
            everSynced = true;
            needFull = false;
            lastSyncedAt = nowMs;
            overBudget = null;
            return true;
        }

        /** No acknowledgement within the timeout: the next sync is a full one. */
        public void ackTimedOut() {
            pendingSnapshot = null;
            pendingMirror = null;
            pendingSeq = -1;
            needFull = true;
        }

        public void needFull() {
            needFull = true;
            bigDirty = true;
        }

        /** {@code over_budget} from the service. */
        public void overBudgetFromService(String detail) {
            overBudget = "too much page data" + (detail != null && !detail.isEmpty() ? " (" + (detail.length() > 80 ? detail.substring(0, 80) : detail) + ")" : "");
            needFull = true;
        }

        /** The socket went: the next socket starts from a full sync (the shadow may be gone). */
        public void socketDropped() {
            pendingSnapshot = null;
            confirmedSnapshot = null;
            pendingMirror = null;
            pendingSeq = -1;
            needFull = true;
            bigDirty = true;
        }

        /** The shadow has the page (the committable rule's {@code synced}), given the socket is up. */
        public boolean isSynced(boolean connected) {
            return connected && everSynced && !needFull && overBudget == null;
        }

        public JsonObject debugState() {
            JsonObject o = new JsonObject();
            o.addProperty("page", key);
            o.addProperty("site", site);
            o.addProperty("seq", seq);
            o.addProperty("needFull", needFull);
            o.addProperty("everSynced", everSynced);
            o.addProperty("inFlight", inFlight());
            if (overBudget != null) o.addProperty("overBudget", overBudget);
            o.addProperty("syncs", syncs);
            o.addProperty("bytesSent", bytesSent);
            o.addProperty("cookies", mirror.cookies.size());
            JsonObject sizes = new JsonObject();
            for (Map.Entry<String, OriginSize> e : mirror.sizes.entrySet()) sizes.addProperty(e.getKey(), e.getValue().total());
            o.add("originBytes", sizes);
            o.add("hosts", CloudJson.array(mirror.hosts));
            return o;
        }
    }

    /** The hosts a snapshot reads cookies for: the page's, the recent visits', the observed origins'. Lower case. */
    public static Set<String> hostsInPlay(String pageUrl, Iterable<String> visited, Iterable<String> observedOrigins, Iterable<String> known) {
        Set<String> hosts = new HashSet<String>();
        String h = CloudSite.httpHost(pageUrl);
        if (h != null) hosts.add(h);
        if (visited != null) for (String v : visited) if (v != null && !v.isEmpty()) hosts.add(v.toLowerCase(java.util.Locale.ROOT));
        if (observedOrigins != null) {
            for (String o : observedOrigins) {
                String oh = CloudSite.httpHost(o);
                if (oh != null) hosts.add(oh);
            }
        }
        if (known != null) for (String k : known) if (k != null && !k.isEmpty()) hosts.add(k.toLowerCase(java.util.Locale.ROOT));
        return hosts;
    }
}
