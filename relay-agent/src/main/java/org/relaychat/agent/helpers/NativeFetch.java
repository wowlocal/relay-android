package org.relaychat.agent.helpers;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.agentcalls.AgentCalls;
import org.relaychat.agent.session.Clock;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.CookieJar;
import okhttp3.Headers;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * {@code relay.fetch}'s HTTP request (docs/relay-agent-browser.md, "Native helpers"; iOS {@code RelayAppNative.fetch};
 * docs/relay/AGENT-BROWSER.md §4.5, §8.7): OkHttp with {@link CookieJar#NO_COOKIES} (OkHttp's {@code Cookie} model drops
 * SameSite / Partitioned and some cookies before a jar sees them) and a <em>network</em> interceptor, which runs for
 * every hop of a redirect chain: it sets {@code Cookie} from the browser's store for that hop's URL (plus the page's own
 * {@code Cookie} header on the first hop) and hands every raw {@code Set-Cookie} back to the store; the store is flushed
 * at the end. No CORS, no {@code Origin}; the browser's user agent and {@code Accept: *}{@code /*} and
 * {@code Accept-Language} unless the page set them; at most 64 MB of body.
 *
 * <p>Blocking (a helper lane, never the main thread). The answer is {@link Result}: the meta the page builds its
 * {@code Response} from and the body bytes, or a failure code: {@code invalid_url}, {@code network}, {@code timeout},
 * {@code redirect}, {@code too_large}, {@code cancelled}.
 */
public final class NativeFetch {
    public static final long MAX_RESPONSE_BYTES = 64L * 1024 * 1024;

    /** What came back. */
    public static final class Result {
        /** Null when it worked. */
        public final String error;
        public final String message;
        /** {@code status, url, redirected, redirects, headers, cookies_saved, ms} (or the failure's extras). */
        public final JsonObject meta;
        public final byte[] body;

        Result(String error, String message, JsonObject meta, byte[] body) {
            this.error = error;
            this.message = message;
            this.meta = meta;
            this.body = body;
        }

        public boolean ok() {
            return error == null;
        }
    }

    private final OkHttpClient base;
    private final Clock clock;

    public NativeFetch(Clock clock) {
        this(new OkHttpClient.Builder().build(), clock);
    }

    /** {@code client}: a shared client (its pool and dispatcher are reused); cookies and redirects are set per call. */
    public NativeFetch(OkHttpClient client, Clock clock) {
        this.base = client.newBuilder()
                .cookieJar(CookieJar.NO_COOKIES)
                .cache(null)
                .retryOnConnectionFailure(true)
                .build();
        this.clock = clock;
    }

    /** The redirects of one call, the cookies it saved, its first hop (the page's own Cookie goes only there). */
    private static final class Hops implements Interceptor {
        final FetchRequest request;
        final BrowserCookies cookies;
        final boolean follow;
        final List<String> redirects = new ArrayList<String>();
        int saved;
        boolean pastFirst;

        Hops(FetchRequest request, BrowserCookies cookies, boolean follow) {
            this.request = request;
            this.cookies = cookies;
            this.follow = follow;
        }

        @Override
        public Response intercept(Chain chain) throws IOException {
            Request r = chain.request();
            String url = r.url().toString();
            String header = cookies != null ? cookies.get(url) : null;
            String own = !pastFirst ? request.ownCookie : null;
            StringBuilder cookie = new StringBuilder();
            if (header != null && !header.isEmpty()) cookie.append(header);
            if (own != null && !own.isEmpty()) {
                if (cookie.length() > 0) cookie.append("; ");
                cookie.append(own);
            }
            Request.Builder b = r.newBuilder().removeHeader("Cookie");
            if (cookie.length() > 0) b.header("Cookie", cookie.toString());
            Response response = chain.proceed(b.build());
            if (cookies != null) {
                for (String raw : response.headers("Set-Cookie")) {
                    cookies.set(url, raw);
                    saved++;
                }
            }
            String location = response.header("Location");
            if (isRedirect(response.code()) && location != null) {
                pastFirst = true;
                HttpUrl next = r.url().resolve(location);
                if (follow && next != null) redirects.add(next.toString());
            }
            return response;
        }
    }

    /** OkHttp refuses these without a body (its internal HttpMethod.requiresRequestBody). */
    static boolean requiresBody(String method) {
        return method.equals("POST") || method.equals("PUT") || method.equals("PATCH") || method.equals("PROPPATCH") || method.equals("REPORT");
    }

    static boolean isRedirect(int code) {
        return code == 300 || code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
    }

    /**
     * Makes the request. {@code cookies} null: {@code credentials: 'omit'}. {@code cancel} is checked while the body
     * streams in; {@code holder} receives the {@link Call} so another thread can cancel it at once.
     */
    public Result fetch(FetchRequest req, byte[] body, BrowserCookies cookies, String userAgent, String acceptLanguage,
                        AgentCalls.Cancel cancel, CallHolder holder) {
        long started = clock.elapsedMs();
        HttpUrl url = HttpUrl.parse(req.url.trim());
        if (url == null || !FetchRequest.isHttpUrl(req.url)) {
            return failure("invalid_url", "relay.fetch needs an absolute http(s) URL, got \"" + req.url + "\"", null);
        }
        boolean follow = "follow".equals(req.redirect);
        BrowserCookies jar = req.withCookies ? cookies : null;
        Hops hops = new Hops(req, jar, follow);
        OkHttpClient client = base.newBuilder()
                .followRedirects(follow)
                .followSslRedirects(follow)
                .connectTimeout(Math.min(req.timeoutMs, 30_000), TimeUnit.MILLISECONDS)
                .readTimeout(req.timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(req.timeoutMs, TimeUnit.MILLISECONDS)
                .callTimeout(req.timeoutMs, TimeUnit.MILLISECONDS)
                .addNetworkInterceptor(hops)
                .build();
        Request.Builder rb = new Request.Builder().url(url);
        String contentType = null;
        for (String[] h : req.headers) {
            try {
                rb.addHeader(h[0], h[1]);
            } catch (IllegalArgumentException e) {
                return failure("bad_args", "relay.fetch: the header " + h[0] + " is not allowed in a request (" + e.getMessage() + ")", null);
            }
            if (h[0].equalsIgnoreCase("content-type")) contentType = h[1];
        }
        if (req.header("User-Agent") == null && userAgent != null) rb.header("User-Agent", userAgent);
        if (req.header("Accept") == null) rb.header("Accept", "*/*");
        if (req.header("Accept-Language") == null && acceptLanguage != null) rb.header("Accept-Language", acceptLanguage);
        String method = req.method;
        RequestBody requestBody = null;
        boolean sendsBody = !method.equals("GET") && !method.equals("HEAD");
        if (sendsBody && (body != null && body.length > 0 || requiresBody(method))) {
            // The media type is the page's Content-Type as written (a multipart boundary kept), so OkHttp's bridge
            // does not replace it.
            MediaType type = contentType != null ? MediaType.parse(contentType) : null;
            requestBody = RequestBody.create(body != null ? body : new byte[0], type);
        }
        try {
            rb.method(method, requestBody);
        } catch (IllegalArgumentException e) {
            return failure("bad_args", "relay.fetch: " + e.getMessage(), null);
        }
        Call call = client.newCall(rb.build());
        if (holder != null) holder.set(call);
        if (cancel != null && cancel.isCancelled()) {
            call.cancel();
        }
        Response response = null;
        try {
            response = call.execute();
            int status = response.code();
            if ("error".equals(req.redirect) && isRedirect(status) && response.header("Location") != null) {
                HttpUrl to = response.request().url().resolve(response.header("Location"));
                return failure("redirect", "the response redirected to " + (to != null ? to : response.header("Location"))
                        + " and redirect is \"error\"", urlExtra(req.url));
            }
            byte[] bytes = readBody(response.body(), cancel);
            if (bytes == null) {
                return failure("too_large", "the response is over " + MAX_RESPONSE_BYTES + " bytes; relay.fetch returns at most "
                        + MAX_RESPONSE_BYTES, urlExtra(req.url));
            }
            if (cookies != null && jar != null) cookies.flush();
            JsonObject meta = new JsonObject();
            meta.addProperty("status", status);
            meta.addProperty("url", response.request().url().toString());
            meta.addProperty("redirected", !hops.redirects.isEmpty());
            JsonArray redirects = new JsonArray();
            for (String r : hops.redirects) redirects.add(r);
            meta.add("redirects", redirects);
            meta.add("headers", headers(response.headers()));
            meta.addProperty("cookies_saved", hops.saved);
            meta.addProperty("ms", clock.elapsedMs() - started);
            meta.addProperty("bytes", bytes.length);
            return new Result(null, null, meta, bytes);
        } catch (IOException e) {
            if (jar != null && hops.saved > 0) cookies.flush();
            String code;
            if (cancel != null && cancel.isCancelled()) {
                code = "cancelled";
            } else if (e instanceof SocketTimeoutException || e instanceof InterruptedIOException && "timeout".equals(e.getMessage())) {
                code = "timeout";
            } else {
                code = "network";
            }
            String message = code.equals("timeout") ? "no answer within " + req.timeoutMs + " ms" : describe(e);
            return failure(code, message, urlExtra(req.url));
        } finally {
            if (response != null) response.close();
        }
    }

    /** Where another thread can reach the running call (to cancel it at once). */
    public interface CallHolder {
        void set(Call call);
    }

    private static JsonObject urlExtra(String url) {
        JsonObject o = new JsonObject();
        o.addProperty("url", url);
        return o;
    }

    static String describe(IOException e) {
        if (e instanceof UnknownHostException) return "the host is unknown (" + e.getMessage() + ")";
        if (e instanceof ConnectException) return "could not connect (" + e.getMessage() + ")";
        String m = e.getMessage();
        return e.getClass().getSimpleName() + (m != null ? ": " + m : "");
    }

    /** The body, or null when it is over the cap. */
    private static byte[] readBody(ResponseBody body, AgentCalls.Cancel cancel) throws IOException {
        if (body == null) return new byte[0];
        long declared = body.contentLength();
        if (declared > MAX_RESPONSE_BYTES) return null;
        ByteArrayOutputStream out = new ByteArrayOutputStream(declared > 0 ? (int) declared : 16 * 1024);
        byte[] buf = new byte[64 * 1024];
        long total = 0;
        try (InputStream in = body.byteStream()) {
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_RESPONSE_BYTES) return null;
                out.write(buf, 0, n);
                if (cancel != null && cancel.isCancelled()) throw new IOException("Canceled");
            }
        }
        return out.toByteArray();
    }

    /** {@code [[name lowercased, value]…]}, sorted by name, without Set-Cookie (a Response never shows it). */
    static JsonArray headers(Headers headers) {
        List<String[]> list = new ArrayList<String[]>();
        for (int i = 0; i < headers.size(); i++) {
            String name = headers.name(i).toLowerCase(Locale.ROOT);
            if (name.equals("set-cookie") || name.equals("set-cookie2")) continue;
            list.add(new String[]{name, headers.value(i)});
        }
        java.util.Collections.sort(list, new java.util.Comparator<String[]>() {
            @Override
            public int compare(String[] a, String[] b) {
                return a[0].compareTo(b[0]);
            }
        });
        JsonArray out = new JsonArray();
        for (String[] p : list) {
            JsonArray pair = new JsonArray();
            pair.add(p[0]);
            pair.add(p[1]);
            out.add(pair);
        }
        return out;
    }

    private static Result failure(String code, String message, JsonObject extra) {
        JsonObject meta = extra != null ? extra : new JsonObject();
        return new Result(code, message, meta, null);
    }
}
