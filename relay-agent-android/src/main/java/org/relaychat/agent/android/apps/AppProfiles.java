package org.relaychat.agent.android.apps;

import android.os.Build;
import android.util.Log;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;

import androidx.webkit.Profile;
import androidx.webkit.ProfileStore;
import androidx.webkit.ServiceWorkerClientCompat;
import androidx.webkit.ServiceWorkerControllerCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import org.relaychat.agent.apps.AppRouter;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;

/**
 * Where an account's bot apps keep their storage (docs/relay/AGENT-BROWSER.md §4.3, §8.10): one WebView profile per
 * account, {@code relay-apps-<account>} ({@code WebViewFeature.MULTI_PROFILE}), separate from the browser's default
 * profile, as iOS keeps one {@code WKWebsiteDataStore(forIdentifier:)} per account. Where the WebView has no profiles,
 * the account goes into the host instead ({@code <app>--<tag>.relayapp.invalid}, §4.3 b), on the default profile.
 *
 * <p>Service workers are blocked for app hosts on the apps' profile (its own controller, not the global one): a worker
 * script request answers 404, so a worker never bypasses the router. The profile is deleted at logout.
 *
 * <p>Main thread only (WebView's profile API).
 */
public final class AppProfiles {
    private static final String TAG = "RelayApps";
    private static final Set<String> blocked = new HashSet<String>();
    private static boolean fallbackBlocked;
    /** For tests and the debug state: force the host-encoded fallback. */
    public static volatile boolean forceFallback;

    private AppProfiles() {
    }

    /** The WebView supports one profile per account. */
    public static boolean multiProfile() {
        return !forceFallback && WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE);
    }

    public static String profileName(String account) {
        return "relay-apps-" + account;
    }

    /** The host part that names the account when profiles are not available ({@code userId[0:8]}), else null. */
    public static String hostTag(String account) {
        if (multiProfile()) {
            return null;
        }
        return account.length() > 8 ? account.substring(0, 8).toLowerCase(java.util.Locale.ROOT) : account.toLowerCase(java.util.Locale.ROOT);
    }

    /** {@code <app>.relayapp.invalid} on the account's profile, else {@code <app>--<tag>.relayapp.invalid}. */
    public static String host(String appId, String account) {
        return AppRouter.host(appId, hostTag(account));
    }

    /**
     * Puts a new WebView on the account's profile (before anything else is done with it) and blocks service workers
     * there; true when it is on its own profile, false on the default one (the host carries the account then).
     */
    public static boolean apply(WebView webView, String account) {
        if (!multiProfile()) {
            blockOnDefaultProfile();
            return false;
        }
        try {
            String name = profileName(account);
            Profile profile = ProfileStore.getInstance().getOrCreateProfile(name);
            WebViewCompat.setProfile(webView, name);
            if (Build.VERSION.SDK_INT >= 24 && blocked.add(name)) {
                ServiceWorkerController controller = profile.getServiceWorkerController();
                controller.setServiceWorkerClient(new ServiceWorkerClient() {
                    @Override
                    public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                        return blockedWorker(request.getUrl() != null ? request.getUrl().getHost() : null);
                    }
                });
            }
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "profile for " + account + " failed; the default profile with the account in the host", e);
            forceFallback = true;
            blockOnDefaultProfile();
            return false;
        }
    }

    /** The fallback: the global controller answers 404 for app hosts only and leaves every other request alone. */
    private static void blockOnDefaultProfile() {
        if (fallbackBlocked || !WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_BASIC_USAGE)
                || !WebViewFeature.isFeatureSupported(WebViewFeature.SERVICE_WORKER_SHOULD_INTERCEPT_REQUEST)) {
            return;
        }
        fallbackBlocked = true;
        ServiceWorkerControllerCompat.getInstance().setServiceWorkerClient(new ServiceWorkerClientCompat() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebResourceRequest request) {
                return blockedWorker(request.getUrl() != null ? request.getUrl().getHost() : null);
            }
        });
    }

    /** Worker script requests refused (debug state). */
    public static volatile int blockedWorkers;

    static WebResourceResponse blockedWorker(String host) {
        if (host == null || !host.toLowerCase(java.util.Locale.ROOT).endsWith(AppRouter.HOST_SUFFIX)) {
            return null;
        }
        blockedWorkers++;
        Log.i(TAG, "service worker request refused for " + host);
        java.util.Map<String, String> headers = new java.util.HashMap<String, String>();
        headers.put("Cache-Control", "no-store");
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers,
                new ByteArrayInputStream("service workers are not available to Relay apps".getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * Logout: deletes the account's profile and its storage. Every WebView on it must be destroyed first (WebView
     * refuses to delete a profile in use); false when it could not be deleted now.
     */
    public static boolean delete(String account) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            return false;
        }
        String name = profileName(account);
        try {
            boolean deleted = ProfileStore.getInstance().deleteProfile(name);
            blocked.remove(name);
            return deleted;
        } catch (RuntimeException e) {
            Log.w(TAG, "delete profile " + name + ": " + e.getMessage());
            return false;
        }
    }

    /** The profiles WebView keeps (debug state). */
    public static java.util.List<String> all() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)) {
            return new java.util.ArrayList<String>();
        }
        try {
            return ProfileStore.getInstance().getAllProfileNames();
        } catch (RuntimeException e) {
            return new java.util.ArrayList<String>();
        }
    }
}
