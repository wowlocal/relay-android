package org.relaychat.agent.apps;

import com.google.gson.JsonObject;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * What one app page's requests answer (docs/relay-agent-browser.md, "Bot apps", Handler rules; iOS
 * {@code RelayAppPage.respond} and {@code RelayAppSchemeHandler.send}), as a pure function the Android library calls from
 * {@code shouldInterceptRequest}. The app is served at {@code https://<id>.relayapp.invalid/} (§4.3) and the router
 * answers only its own host:
 *
 * <ul>
 *   <li>every response is {@code Cache-Control: no-store} and {@code Referrer-Policy: no-referrer} (§8 minor);</li>
 *   <li>a main-frame request pins the cached head for that load; its subresources come from the same snapshot;</li>
 *   <li>an extensionless path that is not a file answers {@code index.html} (client-side routes);</li>
 *   <li>{@code /__data} (all), {@code /__data/<key>} (with {@code X-Relay-Updated-At}), {@code /__relay/info.json},
 *       {@code /__relay/reset};</li>
 *   <li>the native helpers' and relay.agent's paths are not served here ({@link Kind#NATIVE}: the bridge carries them,
 *       §4.4);</li>
 *   <li>no cached version: 503 with a short page; anything else 404.</li>
 * </ul>
 *
 * One router per page (it holds the page's pinned snapshot); calls come on WebView's IO thread, so it is synchronized.
 */
public final class AppRouter {
    public static final String HOST_SUFFIX = ".relayapp.invalid";
    public static final Set<String> NATIVE_PATHS = Collections.unmodifiableSet(new HashSet<String>(Arrays.asList(
            "/__relay/fetch", "/__relay/browse", "/__relay/browse/close", "/__relay/agent", "/__relay/log",
            // Background tabs (docs relay-background-tabs.md §1): iOS's wire paths; on Android the bridge carries them.
            "/__relay/background/open", "/__relay/background/eval", "/__relay/background/media", "/__relay/background/status",
            "/__relay/background/close")));

    /** What the router reads of the account's apps ({@link AppSync} implements it through {@link #source}). */
    public interface Source {
        AppSummary app(String id);

        AppSnapshot headSnapshot(String id);

        AppData data(String id);
    }

    public enum Kind { FILE, INDEX_FALLBACK, DATA, INFO, RESET, NATIVE, NOT_CACHED, NOT_FOUND }

    /** A response, ready for {@code WebResourceResponse(mimeType(), encoding(), status, reason(), headers, body)}. */
    public static final class Response {
        public final Kind kind;
        public final int status;
        /** Content-Type, Cache-Control, Referrer-Policy and the route's own (X-Relay-Updated-At). */
        public final Map<String, String> headers;
        public final byte[] body;
        /** The file served (FILE, INDEX_FALLBACK). */
        public final String file;

        Response(Kind kind, int status, String contentType, byte[] body, String file) {
            this.kind = kind;
            this.status = status;
            this.body = body;
            this.file = file;
            Map<String, String> h = new LinkedHashMap<String, String>();
            h.put("Content-Type", contentType);
            h.put("Cache-Control", "no-store");
            h.put("Referrer-Policy", "no-referrer");
            this.headers = h;
        }

        Response header(String name, String value) {
            headers.put(name, value);
            return this;
        }

        /** The MIME type without parameters ({@code text/html}). */
        public String mimeType() {
            String type = headers.get("Content-Type");
            int semi = type.indexOf(';');
            return (semi < 0 ? type : type.substring(0, semi)).trim();
        }

        /** The charset parameter ({@code utf-8}), or null. */
        public String encoding() {
            String type = headers.get("Content-Type");
            int at = type.toLowerCase(Locale.ROOT).indexOf("charset=");
            return at < 0 ? null : type.substring(at + 8).trim();
        }

        /** The reason phrase WebResourceResponse requires (it rejects an empty one). */
        public String reason() {
            switch (status) {
                case 200: return "OK";
                case 400: return "Bad Request";
                case 404: return "Not Found";
                case 503: return "Service Unavailable";
                default: return "Status " + status;
            }
        }

        public String text() {
            return Util.string(body);
        }
    }

    public static final String NOT_CACHED_PAGE = "<!doctype html><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n"
            + "<style>body{font:17px system-ui,-apple-system,sans-serif;color:#888;display:flex;align-items:center;justify-content:center;height:90vh;text-align:center;padding:24px}</style>\n"
            + "<p>This app has no version on this device yet.<br>It appears once Relay reaches the server.</p>\n";

    /** The body of an async function that clears the origin's storage (iOS {@code clearStorageBody}). */
    public static final String CLEAR_STORAGE_BODY = "const out = {};\n"
            + "try { localStorage.clear(); out.localStorage = 'cleared'; } catch (e) { out.localStorage = String(e); }\n"
            + "try { sessionStorage.clear(); out.sessionStorage = 'cleared'; } catch (e) { out.sessionStorage = String(e); }\n"
            + "try {\n"
            + "  const dbs = indexedDB.databases ? await indexedDB.databases() : [];\n"
            + "  for (const d of dbs) {\n"
            + "    await new Promise((resolve) => { const q = indexedDB.deleteDatabase(d.name); q.onsuccess = q.onerror = q.onblocked = () => resolve(); });\n"
            + "  }\n"
            + "  out.indexedDB = dbs.length;\n"
            + "} catch (e) { out.indexedDB = String(e); }\n"
            + "try {\n"
            + "  const root = await navigator.storage.getDirectory();\n"
            + "  const names = [];\n"
            + "  for await (const [name] of root.entries()) names.push(name);\n"
            + "  for (const name of names) await root.removeEntry(name, {recursive: true});\n"
            + "  out.opfs = names.length;\n"
            + "} catch (e) { out.opfs = String(e); }\n"
            + "return out;";

    /** The reset page: clears the storage, then hands {@code out} (with {@code type: 'reset'}) to {@code postCall}. */
    public static String resetPage(String postCall) {
        return "<!doctype html><meta charset=\"utf-8\"><title>reset</title><script>\n(async () => { "
                + CLEAR_STORAGE_BODY.replace("return out;", "out.type = 'reset'; " + postCall + "(out);") + " })();\n</script>\n";
    }

    private final String appId;
    private final String host;
    private final Source source;
    private final String resetPageHtml;
    private AppSnapshot pinned;

    /**
     * {@code host}: the page's host ({@link #host}); {@code resetPostCall}: the JavaScript function the reset page hands
     * its result to (the library's bridge).
     */
    public AppRouter(String appId, String host, Source source, String resetPostCall) {
        this.appId = appId.toLowerCase(Locale.ROOT);
        this.host = host.toLowerCase(Locale.ROOT);
        this.source = source;
        this.resetPageHtml = resetPage(resetPostCall);
    }

    /** {@code <id>.relayapp.invalid}, or {@code <id>--<tag>.relayapp.invalid} when the account is in the host (§4.3 b). */
    public static String host(String appId, String accountTag) {
        return appId + (accountTag != null && !accountTag.isEmpty() ? "--" + accountTag : "") + HOST_SUFFIX;
    }

    /** The snapshot the current page load shows (null before the first load). */
    public synchronized AppSnapshot pinned() {
        return pinned;
    }

    /**
     * Answers a request to {@code requestHost} at {@code path} (decoded, as {@code Uri.getPath()} gives it, without the
     * query). {@code mainFrame}: {@code WebResourceRequest.isForMainFrame()} (a new page load).
     */
    public synchronized Response respond(String requestHost, String path, boolean mainFrame) {
        if (requestHost == null || !requestHost.toLowerCase(Locale.ROOT).equals(host)) {
            // Another app's origin: apps are separate.
            return text(Kind.NOT_FOUND, 404, "not found: apps cannot load each other's files");
        }
        if (path == null || path.isEmpty() || path.equals("/")) {
            path = "/index.html";
        }
        if (NATIVE_PATHS.contains(path)) {
            return text(Kind.NATIVE, 404, "not found: " + path + " goes through Relay's bridge");
        }
        if (path.equals("/__relay/reset")) {
            return new Response(Kind.RESET, 200, "text/html; charset=utf-8", Util.utf8(resetPageHtml), null);
        }
        if (path.equals("/__relay/info.json")) {
            AppSummary app = source.app(appId);
            JsonObject info = new JsonObject();
            info.addProperty("app", appId);
            info.addProperty("version", pinned != null ? pinned.version : "");
            info.addProperty("name", app != null ? app.name : "");
            info.addProperty("bot", app != null ? app.botName() : "");
            info.addProperty("data_etag", app != null && app.dataEtag != null ? app.dataEtag : "");
            info.addProperty("data_updated_at", app != null ? app.dataUpdatedAt : 0);
            return new Response(Kind.INFO, 200, "application/json", Util.toBytes(info), null);
        }
        if (path.equals("/__data") || path.equals("/__data/")) {
            AppData data = source.data(appId);
            if (data == null) {
                return new Response(Kind.DATA, 200, "application/json", AppData.emptyIndexJson(), null);
            }
            return new Response(Kind.DATA, 200, "application/json", data.indexJson(), null)
                    .header("X-Relay-Updated-At", String.valueOf(data.updatedAt));
        }
        if (path.startsWith("/__data/")) {
            String key = path.substring("/__data/".length());
            AppData data = source.data(appId);
            AppData.Item item = data != null ? data.items.get(key) : null;
            if (item == null) {
                return new Response(Kind.DATA, 404, "application/json", Util.utf8("{\"error\":\"no data for this key yet\"}"), null);
            }
            return new Response(Kind.DATA, 200, "application/json", Util.utf8(item.json), null)
                    .header("X-Relay-Updated-At", String.valueOf(item.updatedAt));
        }
        if (mainFrame || pinned == null) {
            // A new page load: pin the cached head for it and its subresources.
            pinned = source.headSnapshot(appId);
        }
        AppSnapshot snapshot = pinned;
        if (snapshot == null) {
            return new Response(Kind.NOT_CACHED, 503, "text/html; charset=utf-8", Util.utf8(NOT_CACHED_PAGE), null);
        }
        String file = path.substring(1);
        Kind kind = Kind.FILE;
        if (!snapshot.files.containsKey(file) && file.indexOf('.') < 0 && snapshot.files.containsKey("index.html")) {
            // A client-side route (history.pushState) reloaded: the app's index.
            file = "index.html";
            kind = Kind.INDEX_FALLBACK;
        }
        byte[] body = snapshot.files.get(file);
        if (body == null) {
            return text(Kind.NOT_FOUND, 404, "not found: " + file + " is not in version " + snapshot.version);
        }
        return new Response(kind, 200, mimeType(file), body, file);
    }

    private static Response text(Kind kind, int status, String text) {
        return new Response(kind, status, "text/plain; charset=utf-8", Util.utf8(text), null);
    }

    /** iOS {@code RelayAppPage.mimeType}. */
    public static String mimeType(String path) {
        int slash = path.lastIndexOf('/');
        String name = path.substring(slash + 1);
        int dot = name.lastIndexOf('.');
        String ext = dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
        switch (ext) {
            case "html": case "htm": return "text/html; charset=utf-8";
            case "js": case "mjs": return "text/javascript; charset=utf-8";
            case "css": return "text/css; charset=utf-8";
            case "json": case "map": case "webmanifest": return "application/json";
            case "svg": return "image/svg+xml";
            case "png": return "image/png";
            case "jpg": case "jpeg": return "image/jpeg";
            case "gif": return "image/gif";
            case "webp": return "image/webp";
            case "avif": return "image/avif";
            case "ico": return "image/x-icon";
            case "woff": return "font/woff";
            case "woff2": return "font/woff2";
            case "ttf": return "font/ttf";
            case "otf": return "font/otf";
            case "txt": case "md": return "text/plain; charset=utf-8";
            case "csv": return "text/csv; charset=utf-8";
            case "xml": return "application/xml";
            case "wasm": return "application/wasm";
            case "mp3": return "audio/mpeg";
            case "wav": return "audio/wav";
            case "mp4": return "video/mp4";
            case "webm": return "video/webm";
            default: return "application/octet-stream";
        }
    }

    /** {@link AppSync} as a router's source. */
    public static Source source(final AppSync sync) {
        return new Source() {
            @Override
            public AppSummary app(String id) {
                return sync.app(id);
            }

            @Override
            public AppSnapshot headSnapshot(String id) {
                return sync.headSnapshot(id);
            }

            @Override
            public AppData data(String id) {
                return sync.data(id);
            }
        };
    }
}
