package org.telegram.relay.agent;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.os.Build;
import android.util.Log;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.FrameLayout;

import org.relaychat.agent.android.ui.StartPageView;
import org.relaychat.agent.browserkit.AgentLanguage;
import org.relaychat.agent.browserkit.AgentStrings;
import org.relaychat.agent.browserkit.BrowserFavorites;
import org.relaychat.agent.browserkit.StartPageModel;
import org.relaychat.agent.context.BrowsingContext;
import org.relaychat.agent.session.AgentSession;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.UserConfig;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ArticleViewer;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.WeakHashMap;

/**
 * Relay browser v2, Phase 1 in Relay's browser (docs/relay-browser-v2.md; iOS {@code RelayBrowserV2.swift}): the
 * agent's language memory (D1), the start page over a blank page of a browser opened as the Browser tile or from the
 * drawer (1.7: «Сейчас идёт», «Избранное», «Недавние», no keyboard), favourites (D6: SharedPreferences, per account,
 * starts empty; the ⋮ item «В избранное / Убрать из избранного»), a tap on the page pausing a live agent (D4) and close
 * ≠ stop (review 14: ✕ on a page an agent drives asks «Свернуть / Остановить задачу»). Main thread unless said.
 */
public final class RelayBrowserV2 {
    private static final String TAG = "RelayBrowserV2";
    private static final String PREFS = "relay_global";
    private static final String KEY_LANGUAGE = "relay.agent.language";
    private static final String KEY_FAVORITES = "relay.browser.favorites.";
    /** A navigation from the start page that never commits leaves a blank page: the start page comes back then. */
    private static final long START_RETRY_MS = 4_000;
    private static final long REFRESH_MS = 2_000;

    private RelayBrowserV2() {
    }

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    // MARK: Language (D1, review 9)

    /** The session's language sources: the system's languages (never the app's forced English) and the memory. */
    static void wireLanguage(AgentSession session) {
        try {
            session.preferredLanguages = systemLanguages();
            // The agent's words follow Telegram's language (Settings › Language), as on iOS since rc-1.
            session.appLanguage = RelayBrowserV2::appLanguage;
            // The progress block's own words too (CHAT-024: «✓ 1 step · 36 s» in the Russian app).
            org.telegram.relay.mattermost.agents.AgentProgressBlock.uiLanguage = () -> appLanguage().code;
            session.restoreLanguage(AgentLanguage.fromCode(prefs().getString(KEY_LANGUAGE, null)));
            session.languageMemory = new AgentSession.LanguageMemory() {
                @Override
                public void remember(AgentLanguage language) {
                    prefs().edit().putString(KEY_LANGUAGE, language.code).apply();
                }
            };
        } catch (Throwable t) {
            Log.e(TAG, "language", t);
        }
    }

    /** The device's preferred languages, first first, from the system (LocaleController forces the app's own to English). */
    static List<String> systemLanguages() {
        List<String> out = new ArrayList<String>();
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                android.os.LocaleList list = Resources.getSystem().getConfiguration().getLocales();
                for (int i = 0; i < list.size(); i++) out.add(list.get(i).toLanguageTag());
            } else {
                out.add(Resources.getSystem().getConfiguration().locale.toLanguageTag());
            }
        } catch (Throwable ignore) {
        }
        if (out.isEmpty()) out.add("en");
        return out;
    }

    /** Telegram's interface language (LocaleController: Settings › Language, else the phone's), as the agent's words. */
    static AgentLanguage appLanguage() {
        java.util.Locale locale = org.telegram.messenger.LocaleController.getInstance().getCurrentLocale();
        return locale != null && "ru".equals(locale.getLanguage()) ? AgentLanguage.RU : AgentLanguage.EN;
    }

    /** The chrome's language: Telegram's (the account's session applies its override first). */
    static AgentLanguage chromeLanguage(int account) {
        RelayAgentCoordinator c = RelayAgentCoordinator.of(account);
        if (c != null) return c.session.chromeLanguage();
        return appLanguage();
    }

    static AgentStrings strings(int account) {
        return new AgentStrings(chromeLanguage(account));
    }

    // MARK: Favourites (D6)

    static BrowserFavorites favorites(int account) {
        return BrowserFavorites.fromJson(prefs().getString(KEY_FAVORITES + account, null));
    }

    private static void saveFavorites(int account, BrowserFavorites f) {
        prefs().edit().putString(KEY_FAVORITES + account, f.toJson()).apply();
    }

    static boolean isBlank(String url) {
        return url == null || url.isEmpty() || url.startsWith("about:");
    }

    /** WebActionBar: the page is the blank start page (an unknown address, null, is not). */
    public static boolean isBlankPage(String url) {
        return url != null && (url.isEmpty() || url.startsWith("about:"));
    }

    /**
     * The ⋮ menu's bookmark item in Relay: «В избранное» / «Убрать из избранного» for a web page (one concept with the
     * start page), null on a blank page (no item; nor Share and Open in…). WebActionBar, main thread.
     */
    public static String favoriteMenuTitle(String url) {
        if (isBlank(url) || !StartPageModel.isWebSite(url)) return null;
        int account = UserConfig.selectedAccount;
        // The menu's other rows are Telegram's: this one follows Telegram's language too, never the conversation's
        // (iOS QA 2026-12-14: a mixed-language menu; English-only until the Russian interface, rc-1).
        AgentStrings s = new AgentStrings(appLanguage());
        return favorites(account).contains(url) ? s.removeFromFavorites() : s.addToFavorites();
    }

    /** The ⋮ item: adds the page to (or removes it from) the favourites; true when handled (the page is a web site). */
    public static boolean onFavoriteItem(ArticleViewer viewer) {
        try {
            String[] page = viewer.relayPage();
            if (page == null || !StartPageModel.isWebSite(page[0])) return false;
            int account = viewer.getCurrentAccount();
            BrowserFavorites f = favorites(account);
            if (f.contains(page[0])) f.remove(page[0]);
            else f.add(page[0], page[1]);
            saveFavorites(account, f);
            refreshStartPages();
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "favorite", t);
            return false;
        }
    }

    /** Debug remote: adds a favourite, or clears them all ({@code url} null). */
    static void debugFavorite(int account, String url, String title) {
        BrowserFavorites f = favorites(account);
        if (url == null) f.clear();
        else f.add(url, title != null ? title : "");
        saveFavorites(account, f);
        refreshStartPages();
    }

    // MARK: The start page (1.7)

    /** Browsers that asked for a start page (the Browser tile, the drawer, the debug remote). */
    private static final WeakHashMap<ArticleViewer, Boolean> WANTED = new WeakHashMap<ArticleViewer, Boolean>();
    private static final WeakHashMap<ArticleViewer, StartPageView> SHOWN = new WeakHashMap<ArticleViewer, StartPageView>();
    private static final WeakHashMap<ArticleViewer, Long> OPENED_AT = new WeakHashMap<ArticleViewer, Long>();
    private static boolean refreshing;

    /**
     * Whether the browser shows its start page now: the address field then opens over it without Telegram's address
     * list (which covered the start page with an «about:blank» row and Telegram's recents; iOS QA 2026-12-14). The start
     * page already lists the person's favourites and sites.
     */
    public static boolean showsStartPage(ArticleViewer viewer) {
        StartPageView view = viewer != null ? SHOWN.get(viewer) : null;
        return view != null && view.getParent() != null;
    }

    /** The browser shows the start page while it is blank (RelayBrowserHost.openBrowserTile). */
    static void wantStartPage(ArticleViewer viewer) {
        WANTED.put(viewer, Boolean.TRUE);
        // Attach the native surface before the first draw. Keep the delayed retry for
        // viewers that have not attached their WebView container yet.
        updateStartPage(viewer);
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                updateStartPage(viewer);
            }
        }, 300);
    }

    /**
     * The start page goes on or off the browser's page: on while the browser asked for it, is no agent's page, shows a
     * blank web page with no history, and no live task drives it; off at the first navigation. ArticleViewer.updateTitle
     * (via RelayAgentHooks.onBrowserPage) and the periodic refresh.
     */
    static void updateStartPage(ArticleViewer viewer) {
        try {
            if (viewer == null || !WANTED.containsKey(viewer)) return;
            ViewGroup container = viewer.pages != null && viewer.pages[0] != null && viewer.pages[0].isWeb() ? viewer.pages[0].webViewContainer : null;
            WebView web = container != null ? viewer.pages[0].getWebView() : null;
            boolean want = container != null && web != null && viewer.relayAgent < 0 && isBlank(web.getUrl()) && !web.canGoBack();
            Long opened = OPENED_AT.get(viewer);
            if (want && opened != null && android.os.SystemClock.elapsedRealtime() - opened < START_RETRY_MS) want = false;
            RelayAgentCoordinator c = RelayAgentCoordinator.forViewer(viewer);
            if (want && c != null && c.session.liveTaskOn(c.screens.new Page(viewer)) != null) want = false;
            StartPageView view = SHOWN.get(viewer);
            if (!want) {
                if (view != null) {
                    AndroidUtilities.removeFromParent(view);
                    SHOWN.remove(viewer);
                }
                if (web != null && !isBlank(web.getUrl())) WANTED.remove(viewer); // navigated: a browser like any other now
                return;
            }
            if (view == null || view.getParent() != container) {
                if (view != null) AndroidUtilities.removeFromParent(view);
                view = newStartPage(viewer);
                container.addView(view, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
                SHOWN.put(viewer, view);
            }
            view.bringToFront();
            int account = c != null ? c.account : viewer.getCurrentAccount();
            view.update(model(c, account), strings(account));
            scheduleRefresh();
        } catch (Throwable t) {
            Log.e(TAG, "start page", t);
        }
    }

    private static StartPageView newStartPage(final ArticleViewer viewer) {
        return new StartPageView(viewer.pages[0].webViewContainer.getContext(), RelayAgentUi.theme(), new StartPageView.Listener() {
            @Override
            public void openUrl(String url) {
                OPENED_AT.put(viewer, android.os.SystemClock.elapsedRealtime());
                StartPageView v = SHOWN.remove(viewer);
                if (v != null) AndroidUtilities.removeFromParent(v);
                viewer.relayOpen(url);
            }

            @Override
            public void openTask(final String id) {
                final RelayAgentCoordinator c = RelayAgentCoordinator.forViewer(viewer);
                if (c == null) return;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        c.session.watchTask(id);
                    }
                }, "relay-start-open").start();
            }

            @Override
            public void removeFavorite(String url) {
                int account = viewer.getCurrentAccount();
                BrowserFavorites f = favorites(account);
                f.remove(url);
                saveFavorites(account, f);
                refreshStartPages();
            }
        });
    }

    /** The start page's model: live tasks (the session), favourites, the person's own visits (never a bot's). */
    static StartPageModel model(RelayAgentCoordinator c, int account) {
        List<StartPageModel.LiveTask> live = c != null ? c.session.startPageTasks() : Collections.<StartPageModel.LiveTask>emptyList();
        List<StartPageModel.Site> recent = new ArrayList<StartPageModel.Site>();
        if (c != null) {
            List<BrowsingContext.Visit> visits = c.browsing.context.visits();
            for (int i = visits.size() - 1; i >= 0; i--) {
                BrowsingContext.Visit v = visits.get(i);
                if ("bot".equals(v.driver) || !"web".equals(v.kind)) continue;
                recent.add(new StartPageModel.Site(v.url, v.title));
            }
        }
        return new StartPageModel(live, favorites(account).sites(), recent);
    }

    static void refreshStartPages() {
        for (ArticleViewer v : new ArrayList<ArticleViewer>(WANTED.keySet())) updateStartPage(v);
    }

    private static void scheduleRefresh() {
        if (refreshing) return;
        refreshing = true;
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                refreshing = false;
                if (SHOWN.isEmpty() && WANTED.isEmpty()) return;
                refreshStartPages();
            }
        }, REFRESH_MS);
    }

    /** The start page's text on the browser shown on top (debug state), "" when none. */
    static String startPageText(ArticleViewer viewer) {
        StartPageView v = viewer != null ? SHOWN.get(viewer) : null;
        return v != null && v.getParent() != null ? v.debugText() : "";
    }

    // MARK: Touch pauses the agent (D4)

    private static final WeakHashMap<ArticleViewer, GestureDetector> TAPS = new WeakHashMap<ArticleViewer, GestureDetector>();

    /**
     * Every touch on a browser page's container (ArticleViewer's BotWebViewContainer.dispatchTouchEvent), never
     * consumed: a tap (not a scroll, a pinch or a long press) on a page with the agent's dock pauses a live task.
     */
    public static void onPageTouch(final ArticleViewer viewer, MotionEvent ev) {
        try {
            if (viewer == null) return;
            GestureDetector d = TAPS.get(viewer);
            if (d == null) {
                d = new GestureDetector(viewer.pages[0].webViewContainer.getContext(), new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onSingleTapUp(MotionEvent e) {
                        RelayAgentCoordinator c = RelayAgentCoordinator.forViewer(viewer);
                        if (c != null) c.ui.pageTapped(viewer);
                        return false;
                    }
                });
                TAPS.put(viewer, d);
            }
            d.onTouchEvent(ev);
        } catch (Throwable t) {
            Log.e(TAG, "page touch", t);
        }
    }

    // MARK: Close ≠ stop (review 14)

    /**
     * ✕ (the back button with nothing to go back to) on a page a live task drives: asks «Свернуть / Остановить задачу»
     * instead of closing. True when it asked (the caller does not close).
     */
    public static boolean onClose(final ArticleViewer viewer) {
        try {
            if (viewer == null || viewer.sheet == null) return false;
            final RelayAgentCoordinator c = RelayAgentCoordinator.forViewer(viewer);
            if (c == null) return false;
            final String[] live = c.session.liveTaskOn(c.screens.new Page(viewer));
            if (live == null) return false;
            android.app.Activity activity = LaunchActivity.instance;
            if (activity == null) return false;
            AgentStrings s = new AgentStrings(AgentLanguage.fromCode(live[2]));
            AlertDialog.Builder b = new AlertDialog.Builder(activity);
            b.setTitle(s.closeAgentPageTitle(live[1]));
            b.setMessage(s.closeAgentPageText());
            b.setPositiveButton(s.minimize(), new AlertDialog.OnButtonClickListener() {
                @Override
                public void onClick(AlertDialog dialog, int which) {
                    // Minimized (an agent's watched page: back offscreen); the task goes on.
                    if (viewer.sheet != null) viewer.sheet.dismiss(true);
                }
            });
            b.setNegativeButton(s.stopTask(), new AlertDialog.OnButtonClickListener() {
                @Override
                public void onClick(AlertDialog dialog, int which) {
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            c.session.stopTask(live[0], false);
                            AndroidUtilities.runOnUIThread(new Runnable() {
                                @Override
                                public void run() {
                                    if (viewer.sheet != null) viewer.sheet.dismiss(false);
                                }
                            });
                        }
                    }, "relay-close-stop").start();
                }
            });
            b.setNeutralButton(s.cancel(), null);
            AlertDialog dialog = b.create();
            dialog.show();
            android.view.View stop = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
            if (stop instanceof android.widget.TextView) {
                ((android.widget.TextView) stop).setTextColor(org.telegram.ui.ActionBar.Theme.getColor(org.telegram.ui.ActionBar.Theme.key_text_RedBold));
            }
            return true;
        } catch (Throwable t) {
            Log.e(TAG, "close", t);
            return false;
        }
    }
}
