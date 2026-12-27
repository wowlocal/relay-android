package org.relaychat.agent.android.cloud;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.webkit.ValueCallback;
import android.webkit.WebBackForwardList;
import android.webkit.WebHistoryItem;
import android.webkit.WebView;

import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import org.relaychat.agent.cloud.CloudDeviceProfile;
import org.relaychat.agent.cloud.CloudJson;
import org.relaychat.agent.cloud.CloudMerge;
import org.relaychat.agent.cloud.CloudSignals;
import org.relaychat.agent.cloud.CloudSite;
import org.relaychat.agent.cloud.CloudSyncState;
import org.relaychat.agent.cloud.CloudWire;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A task page as the hand-off reads and writes it (iOS {@code CloudWebPage} and {@code CloudTransfer}): its snapshot
 * (cookies of the hosts in play through {@link CloudCookieJar}, storage through transfer.js), the sync hooks' counts,
 * the fetch/XHR pause, and the take-back ({@link #apply}). Page scripts are evaluated with a wall-clock timeout on the
 * caller's thread, never through {@code ScriptRuntime}'s watchdog: a slow IndexedDB dump must never mark the agent's
 * page frozen. Results come back through a slot under a random name per call (the page could read its own storage
 * anyway). Never called on the main thread, except {@link #installHooks} and {@link #noteCommitted}.
 */
public final class CloudWebPage {
    private static final String TAG = "RelayCloud";
    private static final Map<WebView, CloudWebPage> PAGES = Collections.synchronizedMap(new WeakHashMap<WebView, CloudWebPage>());
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private final WeakReference<WebView> ref;
    /** The hooks' name in this WebView's documents. */
    public final String hooksName = CloudScripts.randomName();
    private volatile boolean hooksInstalled;
    /** Committed main-frame navigations of another site (a sign-in's identity provider): host → when (elapsed ms). */
    private final java.util.LinkedHashMap<String, Long> visitedHosts = new java.util.LinkedHashMap<String, Long>();
    /** Same-site hosts seen (the page's site's own hosts), reset when the page's site changes. */
    private final Set<String> knownHosts = Collections.synchronizedSet(new TreeSet<String>());
    private volatile String knownSite;
    /** A redirect host counts this long after its navigation committed. */
    static final long VISIT_TTL_MS = 10 * 60_000L;
    static final int MAX_VISITS = 8;
    static final int MAX_KNOWN_HOSTS = 32;
    /** The last generic signals (phoneSignature) and when they were read: the script waits for the page's API calls to
     * settle and reads its links and HTML, so it runs at most every 10 s, on a navigation, and for the commit's delta. */
    private volatile JsonObject lastSignals;
    private volatile long lastSignalsAt = -1;
    static final long SIGNALS_EVERY_MS = 10_000;
    /** The page's device profile for the cloud engine (CloudDeviceProfile); read rarely (it does not change in a WebView). */
    private volatile JsonObject lastDeviceProfile;
    private volatile String lastDeviceProfileOrigin;
    private volatile long lastDeviceProfileAt = -1;
    static final long DEVICE_PROFILE_EVERY_MS = 60_000;

    private CloudWebPage(WebView webView) {
        this.ref = new WeakReference<WebView>(webView);
    }

    public static CloudWebPage of(WebView webView) {
        synchronized (PAGES) {
            CloudWebPage p = PAGES.get(webView);
            if (p == null) {
                p = new CloudWebPage(webView);
                PAGES.put(webView, p);
            }
            return p;
        }
    }

    public WebView webView() {
        return ref.get();
    }

    // MARK: Hooks

    /**
     * Main thread: the sync hooks at document start for every later document of this WebView (once), and now in the
     * current one (the counts start from here).
     */
    public void installHooks() {
        WebView w = ref.get();
        if (w == null || !CloudScripts.configured()) return;
        String script = CloudScripts.hooks(hooksName);
        if (!hooksInstalled) {
            hooksInstalled = true;
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                try {
                    WebViewCompat.addDocumentStartJavaScript(w, script, Collections.singleton("*"));
                } catch (RuntimeException e) {
                    Log.w(TAG, "cloud hooks at document start", e);
                }
            }
        }
        try {
            w.evaluateJavascript(script, null);
        } catch (RuntimeException ignore) {
        }
    }

    public boolean hooksInstalled() {
        return hooksInstalled;
    }

    /**
     * A main-frame navigation of the page committed (BWVC's {@code doUpdateVisitedHistory}): only a host whose page was
     * actually shown counts, never an attempt (a page that sets {@code location} and cancels names nothing). Kept
     * {@link #VISIT_TTL_MS}, at most {@link #MAX_VISITS}. Any thread.
     */
    public void noteCommitted(String url) {
        String h = CloudSite.httpHost(url);
        if (h == null) return;
        synchronized (visitedHosts) {
            visitedHosts.remove(h);
            visitedHosts.put(h, SystemClock.elapsedRealtime());
            while (visitedHosts.size() > MAX_VISITS) visitedHosts.remove(visitedHosts.keySet().iterator().next());
        }
    }

    /** The redirect hosts now: committed, not expired, of another site than {@code site}. */
    List<String> redirectHosts(String site) {
        List<String> out = new ArrayList<String>();
        long now = SystemClock.elapsedRealtime();
        synchronized (visitedHosts) {
            for (java.util.Iterator<Map.Entry<String, Long>> it = visitedHosts.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<String, Long> e = it.next();
                if (now - e.getValue() > VISIT_TTL_MS) {
                    it.remove();
                    continue;
                }
                if (!site.equals(CloudSite.siteOfHost(e.getKey()))) out.add(e.getKey());
            }
        }
        return out;
    }

    /** The hooks' counts since the last take ({@code storage}, {@code big}, {@code state}); null without hooks. */
    public JsonObject takeChanges(long timeoutMs) {
        JsonElement r = evaluate("(function(){var a=window['" + hooksName + "'];return a?a.take():null;})()", timeoutMs);
        return r != null && r.isJsonObject() ? r.getAsJsonObject() : null;
    }

    /** Holds (or lets go of) the page's new fetch/XHR calls. Any thread; asynchronous. */
    public void pause(final boolean on) {
        final WebView w = ref.get();
        if (w == null) return;
        final String js = "(function(){var a=window['" + hooksName + "'];return a?a.pause(" + on + "):null;})()";
        runOnMain(new Runnable() {
            @Override
            public void run() {
                try {
                    w.evaluateJavascript(js, null);
                } catch (RuntimeException ignore) {
                }
            }
        });
    }

    /**
     * The pause, awaited (the commit's first step): true when the page answered (its new fetch/XHR are held now), false
     * when it has no hooks or did not answer in time. Never on the main thread.
     */
    public boolean pauseNow(boolean on, long timeoutMs) {
        JsonElement r = evaluate("(function(){var a=window['" + hooksName + "'];return a?a.pause(" + on + "):null;})()", timeoutMs);
        return r != null && r.isJsonPrimitive() && r.getAsJsonPrimitive().isBoolean();
    }

    /** The page's fetch/XHR calls in flight (held ones not counted); -1 when the page has no hooks or did not answer. */
    public int inFlight(long timeoutMs) {
        JsonElement r = evaluate("(function(){var a=window['" + hooksName + "'];return a&&a.inflight?a.inflight():null;})()", timeoutMs);
        if (r == null || !r.isJsonPrimitive() || !r.getAsJsonPrimitive().isNumber()) return -1;
        return r.getAsInt();
    }

    /** The document and what was typed into it, independent of the warm poll resetting its counts. The page's writes are not in it. */
    public String returnRevision(long timeoutMs) {
        JsonElement r = evaluate("(function(){var a=window['" + hooksName + "'];return a&&a.revision?a.revision():null;})()", timeoutMs);
        return r != null && r.isJsonPrimitive() && r.getAsJsonPrimitive().isString() ? r.getAsString() : null;
    }

    // MARK: Snapshot

    /**
     * One read of the page: cookies of the hosts in play always; {@code storage}: localStorage, sessionStorage, the page
     * state and the observed origins; {@code big}: IndexedDB and Cache Storage too. Null when the page is not an http(s)
     * page or did not answer within {@code timeoutMs}.
     */
    public CloudSyncState.Snapshot snapshot(boolean storage, boolean big, long timeoutMs) {
        return snapshot(storage, big, false, timeoutMs);
    }

    /** As above; {@code freshSignals}: the phoneSignature is read now (the commit's last delta). */
    public CloudSyncState.Snapshot snapshot(boolean storage, boolean big, boolean freshSignals, long timeoutMs) {
        return snapshot(storage, big, freshSignals, null, timeoutMs);
    }

    /**
     * As above; {@code siblings}: the hosts and addresses of the other followed pages of the site, whose cookies this
     * read carries too (CloudSyncState.siblingScope: the shadow's jar is one per site).
     */
    public CloudSyncState.Snapshot snapshot(boolean storage, boolean big, boolean freshSignals, CloudSyncState.Scope siblings, long timeoutMs) {
        return snapshot(storage, big, freshSignals, siblings, timeoutMs, Collections.emptySet());
    }

    CloudSyncState.Snapshot snapshot(boolean storage, boolean big, boolean freshSignals, CloudSyncState.Scope siblings,
                                     long timeoutMs, Set<String> phoneOnly) {
        return snapshot(storage, big, freshSignals, siblings, timeoutMs, phoneOnly, 0, false);
    }

    /** Everything, for a protected return that moves {@code tabs} tabs together. */
    CloudSyncState.Snapshot snapshotForReturn(CloudSyncState.Scope siblings, long timeoutMs, Set<String> phoneOnly, int tabs) {
        return snapshot(true, true, true, siblings, timeoutMs, phoneOnly, CloudWire.Upload.storageRoom(tabs), false);
    }

    /** After a protected upload: the address, cookies and form fields alone, for {@code Snapshot.returnChange}. */
    CloudSyncState.Snapshot snapshotForReturnCheck(CloudSyncState.Scope siblings, long timeoutMs, Set<String> phoneOnly) {
        return snapshot(true, false, false, siblings, timeoutMs, phoneOnly, 0, true);
    }

    CloudSyncState.Snapshot snapshot(boolean storage, boolean big, boolean freshSignals, CloudSyncState.Scope siblings,
                                     long timeoutMs, Set<String> phoneOnly, int room, boolean verificationOnly) {
        final WebView w = ref.get();
        if (w == null) return null;
        String[] urlAndHistory = onMain(new Callable<String[]>() {
            @Override
            public String[] call() {
                List<String> back = new ArrayList<String>();
                try {
                    WebBackForwardList list = w.copyBackForwardList();
                    int from = Math.max(0, list.getCurrentIndex() - 5);
                    for (int i = from; i < list.getCurrentIndex(); i++) {
                        WebHistoryItem item = list.getItemAtIndex(i);
                        if (item != null && item.getUrl() != null && item.getUrl().startsWith("http")) back.add(item.getUrl());
                    }
                } catch (RuntimeException ignore) {
                }
                float density = w.getResources().getDisplayMetrics().density;
                String[] out = new String[back.size() + 3];
                out[0] = w.getUrl();
                out[1] = String.valueOf(Math.round(w.getWidth() / density));
                out[2] = String.valueOf(Math.round(w.getHeight() / density));
                for (int i = 0; i < back.size(); i++) out[i + 3] = back.get(i);
                return out;
            }
        }, 3_000);
        if (urlAndHistory == null || urlAndHistory[0] == null) return null;
        String url = urlAndHistory[0];
        String origin = CloudSite.origin(url);
        if (origin == null || !CloudSite.exportUrl(url, phoneOnly)) return null;
        CloudSyncState.Snapshot s = new CloudSyncState.Snapshot(url, origin);
        List<String> history = new ArrayList<String>();
        for (int i = 3; i < urlAndHistory.length; i++) {
            if (CloudSite.exportUrl(urlAndHistory[i], phoneOnly)) history.add(urlAndHistory[i]);
        }
        // The hosts in play: the page's site (its own host, same-site hosts of the back list and of the page's calls) plus
        // the main frame's redirect hosts (a sign-in's identity provider). Never an iframe's or another site's origin.
        Set<String> hosts = new LinkedHashSet<String>();
        String host = CloudSite.httpHost(url);
        if (host == null) return null;
        String site = CloudSite.siteOfHost(host);
        hosts.add(host);
        if (!site.equals(knownSite)) {
            // The page went to another site: what it named for the old one goes.
            knownHosts.clear();
            knownSite = site;
        }
        for (String h : redirectHosts(site)) if (CloudSite.exportHost(h, phoneOnly)) hosts.add(h);
        for (String h : history) {
            String hh = CloudSite.httpHost(h);
            if (hh != null && site.equals(CloudSite.siteOfHost(hh))) hosts.add(hh);
        }
        synchronized (knownHosts) {
            hosts.addAll(knownHosts);
        }
        if (storage) {
            // Read the optional profile with the page. A separate evalAsync here used to add up to
            // four seconds to the final background sync, even after the page dump had succeeded.
            long nowProfile = SystemClock.elapsedRealtime();
            boolean readProfile = freshSignals || big || !origin.equals(lastDeviceProfileOrigin)
                    || lastDeviceProfileAt < 0 || nowProfile - lastDeviceProfileAt >= DEVICE_PROFILE_EVERY_MS;
            String body = CloudScripts.transfer()
                    + "\nconst hooks = window['" + hooksName + "']; const before = hooks && hooks.revision && hooks.revision();\n"
                    + "const d = await __relayT.dump({idb: " + big + ", cache: " + big + (room > 0 ? ", room: " + room : "") + "});\n"
                    + "if (before && before === hooks.revision()) d.returnRevision = before;\n"
                    + "try { d.signature = __relayT.pageSignature(); } catch (e) {}\n"
                    + "try { d.viewport = {width: innerWidth, height: innerHeight}; } catch (e) {}\n"
                    + (readProfile ? CloudDeviceProfile.attachToDump(CloudScripts.deviceProfile()) : "") + "return d;";
            // The transfer script already encodes its output as JSON values.
            // Avoid wrapping a large IDB dump in a second escaped JSON string.
            JsonElement r = evalAsync(body, timeoutMs, true);
            if (r == null || !r.isJsonObject()) return null;
            JsonObject dump = r.getAsJsonObject();
            s.returnRevision = CloudJson.optStr(dump, "returnRevision");
            String pageURL = CloudJson.optStr(CloudJson.obj(dump, "pageState"), "url");
            if (pageURL != null && !url.equals(pageURL)) return null;
            JsonObject observed = CloudJson.obj(dump, "observed");
            List<String> permitted = new ArrayList<>();
            for (String o : CloudJson.strings(CloudJson.arr(observed, "origins"))) {
                if (!CloudSite.exportUrl(o, phoneOnly)) continue;
                permitted.add(o);
                // Same-site API hosts only (the dump also lists iframe origins: never uploaded).
                String oh = CloudSite.httpHost(o);
                if (oh != null && site.equals(CloudSite.siteOfHost(oh))) hosts.add(oh);
            }
            if (observed != null && observed.has("origins")) observed.add("origins", CloudJson.array(permitted));
            s.localStorage = CloudJson.stringMap(dump.get("localStorage"));
            s.sessionStorage = CloudJson.stringMap(dump.get("sessionStorage"));
            if (big) {
                s.indexedDB = CloudJson.arr(dump, "indexedDB");
                s.cacheStorage = CloudJson.arr(dump, "cacheStorage");
                s.nonExtractableKeys = CloudJson.bool(dump, "nonExtractableKeys", false);
                boolean partial = CloudJson.bool(dump, "storageIncomplete", false) || s.nonExtractableKeys
                        || !dump.has("idbSkipped") || CloudJson.arr(dump, "idbSkipped").size() != 0
                        || !dump.has("indexedDB") || !dump.has("localStorage") || !dump.has("sessionStorage");
                s.misc.put("storageIncomplete", new com.google.gson.JsonPrimitive(partial));
            }
            s.misc.put("pageState", dump.has("pageState") ? dump.get("pageState") : JsonNull.INSTANCE);
            s.misc.put("observed", observed != null ? observed : new JsonObject());
            s.misc.put("history", CloudJson.array(history));
            // The signed-in check's signals, as the service computes them (its GENERIC_SIGNALS text): booleans and codes.
            JsonObject sig = lastSignals;
            long nowSig = SystemClock.elapsedRealtime();
            if (!verificationOnly && (sig == null || freshSignals || big || lastSignalsAt < 0 || nowSig - lastSignalsAt >= SIGNALS_EVERY_MS)) {
                // Wrapped: a page without the hooks' observer reports no API signals (not zeros).
                JsonObject read = CloudSignals.phoneSignature(evalAsync(CloudScripts.transfer() + "\n" + CloudSignals.wrap(CloudScripts.signals()), 5_000));
                if (freshSignals && read == null) return null;
                if (read != null) {
                    sig = read;
                    lastSignals = read;
                    lastSignalsAt = nowSig;
                }
            }
            if (sig == null) sig = CloudSignals.phoneSignature(dump.get("signature"));
            s.misc.put("phoneSignature", sig != null ? sig : JsonNull.INSTANCE);
            JsonObject profile = lastDeviceProfile;
            if (readProfile) {
                profile = CloudDeviceProfile.collect(dump.get("deviceProfile"));
                lastDeviceProfile = profile;
                lastDeviceProfileOrigin = origin;
                lastDeviceProfileAt = nowProfile;
            }
            s.misc.put("deviceProfile", profile != null ? profile : JsonNull.INSTANCE);
            s.misc.put("viewport", CloudDeviceProfile.viewport(dump.get("viewport"),
                    Integer.parseInt(urlAndHistory[1]), Integer.parseInt(urlAndHistory[2])));
            synchronized (knownHosts) {
                // Known hosts of this site only (bounded); the redirect hosts are added fresh on every read.
                for (String h : hosts) {
                    if (knownHosts.size() >= MAX_KNOWN_HOSTS) break;
                    if (site.equals(CloudSite.siteOfHost(h))) knownHosts.add(h);
                }
                java.util.TreeSet<String> named = new java.util.TreeSet<String>(knownHosts);
                for (String h : redirectHosts(site)) if (CloudSite.exportHost(h, phoneOnly)) named.add(h);
                s.misc.put("hosts", CloudJson.array(named));
            }
        }
        Set<String> cookieHosts = hosts;
        List<String> cookieUrls = history;
        if (siblings != null && (!siblings.hosts.isEmpty() || !siblings.urls.isEmpty())) {
            cookieHosts = new LinkedHashSet<String>(hosts);
            for (String h : siblings.hosts) if (CloudSite.exportHost(h, phoneOnly)) cookieHosts.add(h);
            cookieUrls = new ArrayList<String>(history);
            for (String u : siblings.urls) if (CloudSite.exportUrl(u, phoneOnly) && !cookieUrls.contains(u)) cookieUrls.add(u);
        }
        s.cookies.putAll(CloudCookieJar.export(cookieHosts, url, cookieUrls, System.currentTimeMillis()));
        return s;
    }

    // MARK: The take-back

    /** What {@link #apply} did (counts and names, never values). */
    public static final class Applied {
        public int cookiesSet;
        public int cookiesDeleted;
        public final List<String> keptPhone = new ArrayList<String>();
        public final List<String> conflicts = new ArrayList<String>();
        public int origins;
        public int stores;
        public int filtered;
        public String url;
        public int fieldsRestored;
        /** Every write went through (the mailbox is acknowledged only then). */
        public boolean ok = true;

        public String summary() {
            return "cookies " + cookiesSet + " set, " + cookiesDeleted + " deleted; " + origins + " origin(s), " + stores + " store(s); kept on phone "
                    + keptPhone.size() + ", conflicts " + conflicts.size() + ", filtered " + filtered + (url != null ? "; at " + CloudSite.httpHost(url) : "");
        }
    }

    /**
     * The cookie part of a take-back (the jar is the app's: once per site), three-way against the mirror's values. Also
     * alone, for a mailbox page whose task ended in the cloud (no page is reopened for it). The caller's thread.
     */
    public static Applied applyCookies(CloudWire.Mailbox mailbox, CloudSyncState.Mirror mirror, CloudSite.ImportFilter filter) {
        Applied applied = new Applied();
        CloudSyncState.Mirror base = mirror != null ? mirror : new CloudSyncState.Mirror();
        long now = System.currentTimeMillis();
        Set<String> hosts = new TreeSet<String>(filter.hosts);
        for (JsonObject c : mailbox.cookies) {
            String d = CloudJson.str(c, "domain", "");
            if (filter.allowsCookieDomain(d)) hosts.add(d.startsWith(".") ? d.substring(1) : d);
        }
        for (JsonObject c : mailbox.deleted) {
            String d = CloudJson.str(c, "domain", "");
            if (filter.allowsCookieDomain(d)) hosts.add(d.startsWith(".") ? d.substring(1) : d);
        }
        Map<String, JsonObject> phoneCookies = CloudCookieJar.export(hosts, null, now);
        Map<String, String> phoneValues = new HashMap<String, String>();
        for (Map.Entry<String, JsonObject> e : phoneCookies.entrySet()) phoneValues.put(e.getKey(), CloudJson.str(e.getValue(), "value", ""));
        CloudMerge.CookieOutcome cookies = CloudMerge.cookies(mailbox.cookies, mailbox.deleted, phoneValues, base.cookieValues, filter);
        for (JsonObject c : cookies.set) {
            CloudCookieJar.set(c, now);
            applied.cookiesSet++;
        }
        for (String key : cookies.delete) {
            JsonObject c = phoneCookies.get(key);
            if (c != null) {
                CloudCookieJar.delete(c);
                applied.cookiesDeleted++;
            }
        }
        CloudCookieJar.flush();
        for (String k : cookies.keptPhone) applied.keptPhone.add("cookie " + k.split("\\|")[0]);
        applied.filtered += cookies.filtered;
        return applied;
    }

    /**
     * Applies the cloud's final state into {@code webView} (a task's staged page, before its page loads): cookies
     * three-way against the mirror's values; each origin's storage written from a blank document of it (sessionStorage
     * lands in this tab), per key against the mirror's hashes, IndexedDB per store and Cache Storage when the cloud
     * changed it; the final page's origin last. Then the page ({@code page}'s address, else the bundle's) with its
     * scroll and fields. Only what {@code filter} allows is applied. The caller's thread (never the main thread).
     */
    public static Applied apply(CloudWire.Mailbox mailbox, CloudWire.Mailbox.Page page, CloudSyncState.Mirror mirror,
                                CloudSite.ImportFilter filter, final WebView webView) {
        Applied applied = applyCookies(mailbox, mirror, filter);
        CloudSyncState.Mirror base = mirror != null ? mirror : new CloudSyncState.Mirror();
        CloudWebPage target = of(webView);
        String finalUrl = page != null && page.url != null ? page.url : mailbox.url;
        String finalOrigin = finalUrl != null ? CloudSite.origin(finalUrl) : null;
        List<String> origins = new ArrayList<String>(mailbox.origins.keySet());
        Collections.sort(origins);
        if (finalOrigin != null && origins.remove(finalOrigin)) origins.add(finalOrigin);
        final boolean emptyTab = Boolean.TRUE.equals(onMain(() -> {
            String current = webView.getUrl();
            return (current == null || "about:blank".equals(current)) && !webView.canGoBack() && !webView.canGoForward();
        }, 2_000));
        final List<String> bootstrap = new ArrayList<>();
        for (String origin : origins) {
            JsonObject data = mailbox.origins.get(origin);
            if (data == null || data.has("error")) continue;
            if (!filter.allowsOrigin(origin)) {
                applied.filtered++;
                continue;
            }
            // A path of its own: with the origin root as base URL, a page URL that differs only by its #fragment would be
            // a same-document navigation and the real page would never load.
            final String blank = origin + "/__relay_restore__";
            bootstrap.add(blank);
            target.loadAndWait(blank, new Runnable() {
                @Override
                public void run() {
                    // Set historyUrl as well. Without it WebView.getUrl() says about:blank even
                    // though the document runs at the correct storage origin.
                    webView.loadDataWithBaseURL(blank, "<!doctype html><meta name=referrer content=no-referrer><title>restore</title>", "text/html", "utf-8", blank);
                }
            }, 15_000);
            JsonElement phoneDump = target.evalAsync(CloudScripts.transfer() + "\nreturn await __relayT.dump({idb: false, cache: false, page: false});", 15_000);
            if (phoneDump == null || !phoneDump.isJsonObject()) applied.ok = false;
            JsonObject phone = phoneDump != null && phoneDump.isJsonObject() ? phoneDump.getAsJsonObject() : new JsonObject();
            CloudMerge.StorageOutcome local = CloudMerge.storage(CloudJson.stringMap(phone.get("localStorage")), CloudJson.stringMap(data.get("localStorage")),
                    base.localStorageOf(origin));
            for (String k : local.keptPhone) applied.keptPhone.add("storage " + k);
            applied.conflicts.addAll(local.conflicts);
            JsonObject seed = new JsonObject();
            seed.add("localStorage", CloudJson.toObject(local.merged));
            // sessionStorage is the tab's: the phone's page closed at the takeover, so this fresh page reads it empty, and a
            // merge would read that as the phone deleting every key. The phone cannot have changed it since: the cloud's.
            JsonElement session = data.get("sessionStorage");
            if ((page != null && page.sessionStorage != null) || mailbox.pages.size() > 1) {
                session = page != null && origin.equals(finalOrigin) ? page.sessionStorage : null;
            }
            seed.add("sessionStorage", CloudJson.toObject(CloudMerge.sessionTakeBack(CloudJson.stringMap(session))));
            JsonArray caches = CloudJson.arr(data, "cacheStorage");
            if (caches.size() > 0 && !CloudJson.hashJson(caches).equals(base.caches.get(origin))) seed.add("cacheStorage", caches);
            if (target.evalAsync(CloudScripts.transfer() + "\nconst data = " + seed + ";\nreturn await __relayT.seed(data, {replace: true});", 20_000) == null) applied.ok = false;
            CloudMerge.IndexedDBOutcome stores = CloudMerge.indexedDB(CloudJson.arr(data, "indexedDB"), base.storesOf(origin));
            if (stores.write.size() > 0) {
                if (target.evalAsync(CloudScripts.transfer() + "\nconst dbs = " + stores.write + ";\nreturn await __relayT.seedStores(dbs);", 30_000) == null) applied.ok = false;
            }
            applied.stores += stores.tookCloud.size();
            applied.origins++;
        }
        if (finalUrl != null && filter.allowsUrl(finalUrl)) {
            final String url = finalUrl;
            target.loadAndWait(url, new Runnable() {
                @Override
                public void run() {
                    String from = webView.getUrl();
                    if (applied.origins > 0 && bootstrap.contains(from)) {
                        // The storage bootstrap page is internal. Do not retain it in the user's back stack.
                        if (emptyTab && !webView.canGoForward()) discardBootstrapHistory(webView, bootstrap);
                        webView.evaluateJavascript("location.replace(" + new com.google.gson.JsonPrimitive(url) + ")", null);
                    } else {
                        webView.loadUrl(url);
                    }
                }
            }, 25_000);
            applied.url = url;
            JsonElement state = page != null ? page.pageState : null;
            if (state != null && !state.isJsonNull()) {
                JsonElement r = target.evalAsync(CloudScripts.transfer() + "\nconst ps = " + state + ";\nreturn await __relayT.restoreState(ps);", 10_000);
                if (r != null && r.isJsonObject()) applied.fieldsRestored = (int) CloudJson.num(r.getAsJsonObject(), "fields", 0);
            }
        }
        return applied;
    }

    /**
     * localStorage of a take-back that reopens no page (every task ended in the cloud: CloudPolicy.pagelessStorageOrigins),
     * written in a short-lived WebView of the app's profile: for each origin a document of it that runs no site script
     * ({@code loadDataWithBaseURL}: no request; the origin's own storage), the phone's localStorage read there, merged
     * per key against the mirror's hashes (CloudMerge.storage, as for a page), written back. A refresh token the cloud
     * rotated reaches the phone instead of the phone keeping the used one. Bounded: the WebView within
     * {@link #PAGELESS_STEP_MS}, each step of an origin (its document, the read, the write) within it, all of it within
     * {@code timeoutMs} (a backgrounded app's main thread or renderer may not answer). The origins written, or -1 when no
     * WebView could be made; an origin that did not answer in time is skipped. Never on the main thread.
     */
    public static final long PAGELESS_STEP_MS = 2_000;

    public static int writeLocalStorageWithoutPage(final Context context, CloudWire.Mailbox mailbox, List<String> origins,
                                                   CloudSyncState.Mirror mirror, long timeoutMs) {
        if (origins.isEmpty()) return 0;
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        final WebView w = onMain(new Callable<WebView>() {
            @Override
            public WebView call() {
                WebView v = new WebView(context);
                v.getSettings().setJavaScriptEnabled(true);
                v.getSettings().setDomStorageEnabled(true);
                return v;
            }
        }, PAGELESS_STEP_MS);
        if (w == null) {
            Log.w(TAG, "pageless take-back: no WebView within " + PAGELESS_STEP_MS + " ms");
            return -1;
        }
        CloudSyncState.Mirror base = mirror != null ? mirror : new CloudSyncState.Mirror();
        CloudWebPage target = of(w);
        int written = 0;
        try {
            for (String origin : origins) {
                if (SystemClock.elapsedRealtime() + 3 * PAGELESS_STEP_MS > end) {
                    Log.w(TAG, "pageless take-back: out of time before " + CloudSite.httpHost(origin));
                    break;
                }
                JsonObject data = mailbox.origins.get(origin);
                if (data == null) continue;
                final String blank = origin + "/__relay_restore__";
                target.loadAndWait(blank, new Runnable() {
                    @Override
                    public void run() {
                        w.loadDataWithBaseURL(blank, "<!doctype html><title>restore</title>", "text/html", "utf-8", null);
                    }
                }, PAGELESS_STEP_MS);
                JsonElement phoneDump = target.evalAsync(CloudScripts.transfer() + "\nreturn await __relayT.dump({idb: false, cache: false, page: false});", PAGELESS_STEP_MS);
                if (phoneDump == null || !phoneDump.isJsonObject()) {
                    Log.w(TAG, "pageless take-back: " + CloudSite.httpHost(origin) + " did not answer; its storage not written");
                    continue;
                }
                CloudMerge.StorageOutcome local = CloudMerge.storage(CloudJson.stringMap(phoneDump.getAsJsonObject().get("localStorage")),
                        CloudJson.stringMap(data.get("localStorage")), base.localStorageOf(origin));
                JsonObject seed = new JsonObject();
                seed.add("localStorage", CloudJson.toObject(local.merged));
                if (target.evalAsync(CloudScripts.transfer() + "\nconst data = " + seed + ";\nreturn await __relayT.seed(data, {replace: true});", PAGELESS_STEP_MS) != null) written++;
                else Log.w(TAG, "pageless take-back: " + CloudSite.httpHost(origin) + " did not take the write in time");
            }
        } finally {
            runOnMain(new Runnable() {
                @Override
                public void run() {
                    try {
                        w.stopLoading();
                        w.destroy();
                    } catch (RuntimeException ignore) {
                    }
                }
            });
        }
        return written;
    }

    /** A new task may start with about:blank before the storage pages. Clear only that synthetic
     * history. Never clear a user's navigation, a forward stack, or an entry we cannot identify. */
    private static void discardBootstrapHistory(WebView view, List<String> bootstrap) {
        WebBackForwardList list = view.copyBackForwardList();
        if (list == null || list.getSize() < 2 || list.getCurrentIndex() != list.getSize() - 1) return;
        for (int i = 0; i < list.getSize(); i++) {
            WebHistoryItem item = list.getItemAtIndex(i);
            if (item == null) return;
            String url = item.getUrl();
            // Chromium records the internal loadDataWithBaseURL entry using an empty data URL.
            if (!"about:blank".equals(url) && !"data:text/html;charset=utf-8;base64,".equals(url)
                    && !bootstrap.contains(url)) return;
        }
        view.clearHistory();
    }

    /** Starts a load on the main thread and waits until it settled on {@code target}'s host and path, or anywhere for 1 s. */
    void loadAndWait(String target, final Runnable start, long timeoutMs) {
        final WebView w = ref.get();
        if (w == null) return;
        runOnMain(start);
        String targetHost = CloudSite.httpHost(target);
        String targetPath = pathOf(target);
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        long idleSince = -1;
        sleep(120);
        while (SystemClock.elapsedRealtime() < end) {
            String[] state = onMain(new Callable<String[]>() {
                @Override
                public String[] call() {
                    return new String[]{w.getUrl(), String.valueOf(w.getProgress())};
                }
            }, 2_000);
            if (state == null) return;
            boolean loaded = "100".equals(state[1]);
            if (loaded) {
                String url = state[0];
                if (url != null && targetHost != null && targetHost.equals(CloudSite.httpHost(url)) && targetPath.equals(pathOf(url))) return;
                if (idleSince < 0) idleSince = SystemClock.elapsedRealtime();
                else if (SystemClock.elapsedRealtime() - idleSince > 1_000) return;
            } else {
                idleSince = -1;
            }
            sleep(60);
        }
    }

    private static String pathOf(String url) {
        try {
            String p = new java.net.URI(url).getPath();
            return p == null || p.isEmpty() ? "/" : p;
        } catch (Exception e) {
            return "/";
        }
    }

    // MARK: Evaluation (wall clock, off the main thread)

    /** An async function body's value ({@code return …}), or null on a timeout or an error. */
    public JsonElement evalAsync(String functionBody, long timeoutMs) {
        return evalAsync(functionBody, timeoutMs, false);
    }

    private JsonElement evalAsync(String functionBody, long timeoutMs, boolean direct) {
        String slot = CloudScripts.randomName();
        String start = "(function(){var K='" + slot + "';var put=function(o){try{Object.defineProperty(window,K,{value:" + (direct ? "o" : "JSON.stringify(o)") + ",configurable:true,enumerable:false});}catch(e){}};"
                + "(async function(){\n" + functionBody + "\n})().then(function(v){put({ok:true,value:v===undefined?null:v});},function(e){put({ok:false,error:String(e&&e.name||e)});});return true;})()";
        String take = "(function(){var K='" + slot + "';if(!Object.prototype.hasOwnProperty.call(window,K))return null;var v=window[K];try{delete window[K];}catch(e){}return v;})()";
        long end = SystemClock.elapsedRealtime() + timeoutMs;
        JsonElement started = evaluate(start, Math.min(timeoutMs, 5_000));
        if (started == null || !started.isJsonPrimitive()) return null;
        while (SystemClock.elapsedRealtime() < end) {
            JsonElement r = evaluate(take, Math.max(500, end - SystemClock.elapsedRealtime()));
            if (direct && r != null && r.isJsonObject()) {
                JsonObject result = r.getAsJsonObject();
                return CloudJson.bool(result, "ok", false) ? result.get("value") : null;
            }
            if (r != null && r.isJsonPrimitive()) {
                JsonElement o;
                try {
                    o = JsonParser.parseString(r.getAsString());
                } catch (RuntimeException e) {
                    return null;
                }
                if (o.isJsonObject() && CloudJson.bool(o.getAsJsonObject(), "ok", false)) return o.getAsJsonObject().get("value");
                return null;
            }
            sleep(50);
        }
        return null;
    }

    /** evaluateJavascript's value (parsed), or null when the page did not answer within {@code timeoutMs}. */
    public JsonElement evaluate(final String script, long timeoutMs) {
        final WebView w = ref.get();
        if (w == null || Looper.myLooper() == Looper.getMainLooper()) return null;
        final String[] out = new String[1];
        final CountDownLatch latch = new CountDownLatch(1);
        runOnMain(new Runnable() {
            @Override
            public void run() {
                try {
                    w.evaluateJavascript(script, new ValueCallback<String>() {
                        @Override
                        public void onReceiveValue(String value) {
                            out[0] = value;
                            latch.countDown();
                        }
                    });
                } catch (RuntimeException e) {
                    latch.countDown();
                }
            }
        });
        try {
            if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (out[0] == null) return null;
        try {
            return JsonParser.parseString(out[0]);
        } catch (RuntimeException e) {
            return new JsonPrimitive(out[0]);
        }
    }

    static void runOnMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) r.run();
        else MAIN.post(r);
    }

    static <T> T onMain(final Callable<T> body, long timeoutMs) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                return body.call();
            } catch (Exception e) {
                return null;
            }
        }
        final Object[] out = new Object[1];
        final CountDownLatch latch = new CountDownLatch(1);
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    out[0] = body.call();
                } catch (Throwable t) {
                    Log.w(TAG, "main-thread call", t);
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        @SuppressWarnings("unchecked") T t = (T) out[0];
        return t;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
