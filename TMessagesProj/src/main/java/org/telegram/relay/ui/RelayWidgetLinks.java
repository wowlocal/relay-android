package org.telegram.relay.ui;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.SystemClock;
import android.webkit.WebView;

import org.relaychat.agent.links.LinkOpen;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.messenger.browser.Browser;
import org.telegram.relay.RelayConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.LaunchActivity;

import java.util.Map;
import java.util.WeakHashMap;

/**
 * Opens a link a bot put in a widget (Telegram-format widgets in chats, Hub tiles, Home Screen widgets, bot apps) by its
 * open mode ({@link LinkOpen}, the same rules as iOS): in Relay's in-app browser by default, never handed to an
 * installed app that claims the host; {@code external}: the system browser; {@code app}: another app's link handler,
 * else in-app. Other schemes ({@code tel:}, {@code mailto:}, an app's scheme) are the system's, as in Telegram, with
 * Telegram's "no app" alert when nothing takes one. Mattermost links of a signed-in server keep Relay's own routing
 * ({@link RelayLinks#interceptOpenUrl}) unless {@code external} asks for the browser.
 *
 * <p>Only widget, Hub, home and app links come here: Telegram's chat-message links keep {@code Browser.openUrl}.
 */
public final class RelayWidgetLinks {
    private RelayWidgetLinks() {
    }

    private static final String TAG = "RelayWidgetLinks";

    /** {@code url} by the marker in its fragment (none: in-app). Main thread. */
    public static boolean open(Context context, String url) {
        return open(context, url, null);
    }

    /**
     * {@code url} by {@code open} ({@code in_app}, {@code external}, {@code app}; null or empty: the marker in the url's
     * fragment, else in-app). The marker never reaches the site. False when nothing opened (refused or no handler).
     * Main thread.
     */
    public static boolean open(Context context, String url, String open) {
        return open(context, LinkOpen.resolve(url, open));
    }

    public static boolean open(Context context, LinkOpen.Target target) {
        Context ctx = context != null ? context : LaunchActivity.instance;
        if (ctx == null) ctx = ApplicationLoader.applicationContext;
        // A non-ASCII or spaced address is encoded rather than refused (iOS RelayLinkOpen.parse).
        String url = LinkOpen.normalize(target.url);
        LinkOpen.Kind kind = LinkOpen.classify(url);
        LinkOpen.Action action = LinkOpen.decide(target.mode, kind, true);
        RelayConfig.log(TAG, target.mode.value + " " + kind + " -> " + action + " " + hostOf(url));
        switch (action) {
            case REFUSE:
                return false;
            case SYSTEM: {
                Uri uri = Uri.parse(url);
                // relay:, mattermost:, tg:, ton: stay Relay's (its own screens, or ignored).
                if (RelayLinks.interceptOpenUrl(ctx, uri)) return true;
                return openSystem(ctx, url);
            }
            case SYSTEM_BROWSER:
                if (openSystemBrowser(ctx, url)) return true;
                return openInApp(ctx, url);
            case OTHER_APP: {
                if (relayRoutes(ctx, url)) return true;
                if (Browser.openInExternalApp(ctx, url, false)) return true;
                // No non-browser app took it: what the table says then, the same way as an in-app link.
                LinkOpen.Action then = LinkOpen.decide(target.mode, kind, false);
                RelayConfig.log(TAG, "no app for " + hostOf(url) + " -> " + then);
                return then == LinkOpen.Action.IN_APP_BROWSER && openInAppUnlessThePersonChoseABrowser(ctx, url);
            }
            case IN_APP_BROWSER:
            default:
                if (relayRoutes(ctx, url)) return true;
                return openInAppUnlessThePersonChoseABrowser(ctx, url);
        }
    }

    /**
     * Relay's own routing of a web link ({@link RelayLinks#interceptOpenUrl}: a signed-in server's Mattermost link opens
     * its chat). A t.me link is not handed to it (it would go to the system browser): a widget's t.me link opens in
     * Relay's browser as any other (iOS: openTelegramLink through the same opener).
     */
    private static boolean relayRoutes(Context ctx, String url) {
        Uri uri = Uri.parse(url);
        if (RelayLinks.isTelegramHost(uri.getHost())) return false;
        return RelayLinks.interceptOpenUrl(ctx, uri);
    }

    /**
     * The person's own Settings ▸ Chat Settings ▸ in-app browser choice wins over the bot's default: Relay's browser
     * unless they turned it off (or made this site an external exception). Before the settings are known (Relay's stub
     * answers in-app on), Relay's browser.
     */
    private static boolean openInAppUnlessThePersonChoseABrowser(Context ctx, String url) {
        if (MessagesController.getInstance(UserConfig.selectedAccount).isWebBrowserOpenInExternalChosen(url)) {
            RelayConfig.log(TAG, "external (the person's setting) " + hostOf(url));
            return openSystemBrowser(ctx, url);
        }
        return openInApp(ctx, url);
    }

    // MARK: Asking first

    private static boolean confirmShown;

    /**
     * A widget's link (sdk-v1 §5.2; a Telegram-format widget's openLink and openTelegramLink, an Apps-tab or drawer
     * web widget's link): «Open link?» with the whole address without the relay-open marker, Cancel / Open; on Open,
     * {@code opened} runs (the tap for relevance) and the link opens by its mode. One dialog at a time. Main thread.
     */
    public static void confirmAndOpen(String url, Runnable opened) {
        if (url == null || url.trim().isEmpty() || confirmShown) return;
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment == null || fragment.getParentActivity() == null) return;
        final Context context = fragment.getParentActivity();
        final LinkOpen.Target target = LinkOpen.split(url.trim());
        confirmShown = true;
        AlertDialog dialog = new AlertDialog.Builder(context, fragment.getResourceProvider())
                .setTitle(LocaleController.getString(R.string.WidgetOpenLinkTitle))
                .setMessage(LocaleController.formatString(R.string.WidgetOpenLinkText, target.url))
                .setPositiveButton(LocaleController.getString(R.string.Open), (d, w) -> {
                    if (opened != null) opened.run();
                    open(context, target);
                })
                .setNegativeButton(LocaleController.getString(R.string.Cancel), null)
                .create();
        // BaseFragment.showDialog installs its own dismiss listener (ours would be replaced, and no link would ask again
        // until a restart): it gets ours to call; the direct one stays for a host that shows it another way.
        dialog.setOnDismissListener(d -> confirmShown = false);
        if (fragment.showDialog(dialog, d -> confirmShown = false) == null) confirmShown = false;
        RelayConfig.log(TAG, "asking: " + target.mode.value + " " + hostOf(target.url));
    }

    /** Telegram's in-app browser (the bottom-sheet web tabs), else the system browser when there is no screen for it. */
    private static boolean openInApp(Context ctx, String url) {
        pendingInApp = url;
        pendingUntil = SystemClock.elapsedRealtime() + PENDING_MS;
        if (Browser.openInTelegramBrowser(ctx, url, null)) return true;
        pendingInApp = null;
        RelayConfig.log(TAG, "no screen for the in-app browser: the system browser");
        return openSystemBrowser(ctx, url);
    }

    /**
     * The system's default browser: an ACTION_VIEW whose selector is a bare https: intent, so only browsers are
     * candidates (the default one when set; else the chooser of browsers), never an app with an app link for the host.
     */
    static boolean openSystemBrowser(Context ctx, String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            Intent browsers = new Intent(Intent.ACTION_VIEW, Uri.parse("https:"));
            browsers.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.setSelector(browsers);
            intent.putExtra(android.provider.Browser.EXTRA_CREATE_NEW_TAB, true);
            intent.putExtra(android.provider.Browser.EXTRA_APPLICATION_ID, ctx.getPackageName());
            if (!(ctx instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException e) {
            RelayConfig.log(TAG, "no browser by selector, plain ACTION_VIEW");
        } catch (Exception e) {
            RelayConfig.logError(TAG, "system browser", e);
        }
        return Browser.openInExternalBrowser(ctx, url, false);
    }

    /** A non-http(s) scheme: the system's handler; none: Telegram's "no app" alert. */
    private static boolean openSystem(Context ctx, String url) {
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            // Only activities that take links from the web (as a browser hands a page's link to an app).
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            if (!(ctx instanceof Activity)) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException e) {
            RelayConfig.log(TAG, "no app for a " + LinkOpen.scheme(url) + ": link");
        } catch (Exception e) {
            RelayConfig.logError(TAG, "system handler", e);
        }
        noApp();
        return false;
    }

    /** Telegram's own "no app for this link" alert (its payment deep-link text, EN and RU in the packs). */
    private static void noApp() {
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment == null || fragment.getParentActivity() == null) return;
        AlertDialog dialog = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                .setMessage(LocaleController.getString(R.string.PaymentAppNotFoundForDeeplink))
                .setPositiveButton(LocaleController.getString(R.string.OK), null)
                .create();
        fragment.showDialog(dialog);
    }

    // MARK: The in-app page's first load

    private static final long PENDING_MS = 15_000;
    private static String pendingInApp;
    private static long pendingUntil;
    private static final Map<WebView, Boolean> keptInApp = new WeakHashMap<>();

    /**
     * Telegram's in-app browser hands every navigation to an app that claims its host first ({@code
     * BotWebViewContainer.MyWebView.shouldOverrideUrlLoading}), redirects included: {@code www.youtube.com} redirecting
     * to {@code m.youtube.com} went to the YouTube app. For a page opened here in-app, the navigations of its first load
     * (redirects, before the page finished) stay in the page; afterwards a link the person taps is Telegram's as
     * always. True: the WebView loads {@code url} itself. Main thread.
     */
    public static boolean keepInBrowser(WebView view, String url, boolean pageLoaded) {
        if (view == null || url == null || LinkOpen.classify(url) != LinkOpen.Kind.WEB) return false;
        if (pageLoaded) {
            pageFinished(view);
            return false;
        }
        if (keptInApp.containsKey(view)) return true;
        String pending = pendingInApp;
        if (pending == null || SystemClock.elapsedRealtime() > pendingUntil) return false;
        // Only the tab that loads the armed address (a chat-message link's tab opened meanwhile keeps Telegram's way).
        if (!sameHost(view.getUrl(), pending) && !sameHost(view.getOriginalUrl(), pending)) {
            RelayConfig.log(TAG, "first-load hold not taken by another page (" + hostOf(view.getUrl()) + ", " + hostOf(view.getOriginalUrl()) + ")");
            return false;
        }
        pendingInApp = null;
        keptInApp.put(view, Boolean.TRUE);
        RelayConfig.log(TAG, "the in-app page's first load stays in it: " + hostOf(url));
        return true;
    }

    /**
     * A page finished loading ({@code BotWebViewContainer.MyWebView}'s onPageFinished): its first load is over, and the
     * address armed for it (when it loaded without a redirect) is no longer waiting for another page to claim it.
     */
    public static void pageFinished(WebView view) {
        if (view == null) return;
        keptInApp.remove(view);
        String pending = pendingInApp;
        if (pending != null && (sameHost(view.getUrl(), pending) || sameHost(view.getOriginalUrl(), pending))) {
            pendingInApp = null;
        }
    }

    private static boolean sameHost(String a, String b) {
        if (a == null || b == null) return false;
        try {
            String ha = Uri.parse(a).getHost(), hb = Uri.parse(b).getHost();
            return ha != null && ha.equalsIgnoreCase(hb);
        } catch (Exception e) {
            return false;
        }
    }

    private static String hostOf(String url) {
        if (url == null) return "(none)";
        try {
            Uri u = Uri.parse(url);
            return u.getScheme() + "://" + (u.getHost() != null ? u.getHost() : "");
        } catch (Exception e) {
            return "(unparsable)";
        }
    }
}
