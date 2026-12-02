package org.telegram.relay.agent;

import android.content.Context;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.AppCapsule;
import org.relaychat.agent.android.apps.AppWebPage;
import org.relaychat.agent.android.page.ScriptRuntime;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.page.PageRuntime;
import org.relaychat.agent.session.AgentHost;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ItemOptions;

import java.util.concurrent.Callable;

/**
 * A bot app on the main stack (docs/relay/AGENT-BROWSER.md §5 B4; iOS {@code RelayAppScreen} / {@code RelayAppView}):
 * the app's web view under the status bar, full width and height, with the capsule in the top-right corner (⋯: Ask
 * <bot>, Reload, Reset Data, Delete App, the version and the data's age as the menu's title; ✕ closes). A fragment, so
 * the agent's coordinator sees it as the top page: the browser tools act on it, the cover goes over its web view while a
 * command runs, and it records itself as the app used last (browsing context).
 */
public final class RelayAppScreen extends BaseFragment {
    final int accountIndex;
    final String appId;
    final AgentPage agentPage = new AgentPage();
    private AppWebPage page;
    private FrameLayout webContainer;
    private AppCapsule capsule;
    private boolean dark;
    private volatile boolean open;
    private ItemOptions menu;
    /** The confirmation on screen (debug remote: its buttons). */
    static volatile AlertDialog confirm;
    static volatile ItemOptions shownMenu;

    RelayAppScreen(int account, String appId) {
        this.accountIndex = account;
        this.appId = appId;
    }

    private RelayApps apps() {
        RelayAgentCoordinator c = RelayAgentCoordinator.of(accountIndex);
        return c != null ? c.apps : null;
    }

    AppWebPage page() {
        return page;
    }

    FrameLayout webContainer() {
        return webContainer;
    }

    AppCapsule capsule() {
        return capsule;
    }

    boolean isOpen() {
        return open && fragmentView != null && !isFinishing();
    }

    @Override
    public ActionBar createActionBar(Context context) {
        ActionBar bar = super.createActionBar(context);
        bar.setAddToContainer(false);
        return bar;
    }

    @Override
    public boolean isSwipeBackEnabled(MotionEvent event) {
        // The app's own gestures win; ✕ and Back close it.
        return false;
    }

    @Override
    public boolean isLightStatusBar() {
        return !dark;
    }

    @Override
    public View createView(Context context) {
        RelayApps apps = apps();
        dark = Theme.isCurrentThemeDark();
        FrameLayout root = new FrameLayout(context) {
            @Override
            public boolean dispatchTouchEvent(MotionEvent ev) {
                return super.dispatchTouchEvent(ev);
            }
        };
        root.setBackgroundColor(dark ? 0xFF000000 : 0xFFFFFFFF);
        webContainer = new FrameLayout(context);
        root.addView(webContainer, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        webContainer.setPadding(0, AndroidUtilities.statusBarHeight, 0, 0);
        fragmentView = root;
        if (apps == null) {
            return root;
        }
        page = AppWebPage.create(context, appId, RelayApps.safe(apps.userId), apps.source(), dark, AppWebPage.Purpose.SHOW, new AppWebPage.Host() {
            @Override
            public void openExternal(final String url) {
                RelayMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (getParentActivity() != null) {
                            org.telegram.messenger.browser.Browser.openUrl(getParentActivity(), url);
                        }
                    }
                });
            }

            @Override
            public void onLoad(AppWebPage.LoadReport report) {
                RelayApps a = apps();
                if (a != null) {
                    a.sync.noteFromHost("loaded " + appId + " " + report.version + " in " + report.durationMs() + " ms, " + report.errors.size() + " errors");
                }
            }

            @Override
            public void onWebViewReplaced(android.webkit.WebView replacement) {
                RelayApps a = apps();
                if (a != null) a.sync.noteFromHost("renderer gone: " + appId + " reloads in a new web view");
            }
        });
        // relay.fetch / relay.browse (B5) and relay.agent (B6).
        page.setNativeHandler(apps.nativeHandler);
        webContainer.addView(page.webView(), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        capsule = new AppCapsule(context, new AppCapsule.Listener() {
            @Override
            public void onMore(View anchor) {
                showMenu();
            }

            @Override
            public void onClose() {
                finishFragment();
            }
        });
        capsule.setDark(dark);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(capsule.widthPx(), capsule.heightPx(), Gravity.TOP | Gravity.RIGHT);
        lp.topMargin = AndroidUtilities.statusBarHeight + AndroidUtilities.dp(8);
        lp.rightMargin = AndroidUtilities.dp(10);
        root.addView(capsule, lp);
        open = true;
        page.load();
        apps.screenOpened(this);
        return root;
    }

    @Override
    public void onResume() {
        super.onResume();
        if (page != null && !page.isDestroyed()) page.webView().onResume();
    }

    @Override
    public void onPause() {
        super.onPause();
        if (menu != null) menu.dismiss();
    }

    @Override
    public void onFragmentDestroy() {
        open = false;
        if (menu != null) menu.dismiss();
        RelayApps apps = apps();
        if (apps != null) apps.screenClosed(this);
        if (page != null) page.destroy();
        super.onFragmentDestroy();
    }

    void closeScreen() {
        open = false;
        finishFragment();
    }

    void headChanged() {
        if (page != null) page.headChanged();
    }

    void dataChanged() {
        if (page != null) page.dataChanged();
    }

    void appChanged() {
        // The menu's title reads the list when it opens.
    }

    // MARK: The menu (⋯)

    String menuTitle() {
        RelayApps apps = apps();
        AppSummary app = apps != null ? apps.sync.app(appId) : null;
        StringBuilder title = new StringBuilder(app != null ? app.name : appId);
        String v = page != null ? page.pinnedVersion() : null;
        if (v != null) title.append(" · ").append(v);
        if (app != null && app.dataUpdatedAt > 0) title.append(" · data ").append(AppSummary.age(app.dataUpdatedAt, System.currentTimeMillis()));
        return title.toString();
    }

    void showMenu() {
        final RelayApps apps = apps();
        if (apps == null || capsule == null) return;
        AppSummary app = apps.sync.app(appId);
        String bot = app != null ? app.botName() : "the bot";
        menu = ItemOptions.makeOptions(this, capsule)
                .addText(menuTitle(), 13)
                .add(org.telegram.messenger.R.drawable.msg_discussion, "Ask " + bot, new Runnable() {
                    @Override
                    public void run() {
                        apps.askBot(appId);
                    }
                })
                .add(org.telegram.messenger.R.drawable.msg_retry, "Reload", new Runnable() {
                    @Override
                    public void run() {
                        if (page != null) page.reloadToHead();
                    }
                })
                .add(org.telegram.messenger.R.drawable.msg_clear, "Reset Data", new Runnable() {
                    @Override
                    public void run() {
                        confirmReset(RelayAppScreen.this, apps, appId);
                    }
                })
                .add(org.telegram.messenger.R.drawable.msg_delete, "Delete App", true, new Runnable() {
                    @Override
                    public void run() {
                        confirmDelete(RelayAppScreen.this, apps, appId, true);
                    }
                })
                .setGravity(Gravity.RIGHT);
        shownMenu = menu;
        menu.show();
    }

    /** "Reset <name>?" then the storage is cleared (the tile's menu and the screen's). */
    static void confirmReset(BaseFragment fragment, final RelayApps apps, final String appId) {
        AppSummary app = apps.sync.app(appId);
        String name = app != null ? app.name : appId;
        confirm(fragment, "Reset " + name + "?", "Clears what the app saved on this device (its local storage and databases). The app itself stays.", "Reset Data", new Runnable() {
            @Override
            public void run() {
                apps.onLane(new Runnable() {
                    @Override
                    public void run() {
                        apps.resetStorage(appId);
                    }
                });
            }
        });
    }

    /** "Delete <name>?" then it is deleted on the server (every device) and here. */
    static void confirmDelete(BaseFragment fragment, final RelayApps apps, final String appId, boolean fromScreen) {
        AppSummary app = apps.sync.app(appId);
        String name = app != null ? app.name : appId;
        confirm(fragment, "Delete " + name + "?", "Deletes the app and its versions for you, on every device, and what it saved here.", "Delete", new Runnable() {
            @Override
            public void run() {
                apps.onLane(new Runnable() {
                    @Override
                    public void run() {
                        apps.delete(appId);
                    }
                });
            }
        });
    }

    static void confirm(BaseFragment fragment, String title, String message, String action, final Runnable onConfirm) {
        if (fragment == null || fragment.getParentActivity() == null) return;
        AlertDialog.Builder b = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        b.setTitle(title);
        b.setMessage(message);
        b.setPositiveButton(action, (dialog, which) -> onConfirm.run());
        b.setNegativeButton(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.Cancel), null);
        AlertDialog dialog = b.create();
        confirm = dialog;
        dialog.setOnDismissListener(d -> {
            if (confirm == dialog) confirm = null;
        });
        fragment.showDialog(dialog);
        View positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (positive instanceof android.widget.TextView) {
            ((android.widget.TextView) positive).setTextColor(Theme.getColor(Theme.key_text_RedBold));
        }
    }

    // MARK: The agent's page

    /** This screen as the agent's page (compared by screen). */
    final class AgentPage implements AgentHost.AppPage {
        @Override
        public PageRuntime runtime() {
            return RelayMain.call(new Callable<PageRuntime>() {
                @Override
                public PageRuntime call() {
                    return page != null && !page.isDestroyed() ? ScriptRuntime.of(page.webView()) : null;
                }
            }, null);
        }

        @Override
        public String appId() {
            return appId;
        }

        @Override
        public String appBotUserId() {
            RelayApps apps = apps();
            AppSummary app = apps != null ? apps.sync.app(appId) : null;
            return app != null ? app.botUserId : "";
        }

        @Override
        public boolean isAlive() {
            Boolean b = RelayMain.call(new Callable<Boolean>() {
                @Override
                public Boolean call() {
                    return isOpen();
                }
            }, Boolean.FALSE);
            return b != null && b;
        }

        @Override
        public void close(final boolean frozen) {
            RelayMain.call(new Callable<Void>() {
                @Override
                public Void call() {
                    if (frozen && page != null && !page.isDestroyed()) {
                        ScriptRuntime r = ScriptRuntime.of(page.webView());
                        if (r != null && r.isFrozen()) {
                            RelayAgentHooks.agentTerminating();
                            r.terminateRenderer();
                        }
                    }
                    closeScreen();
                    return null;
                }
            }, null);
        }

        @Override
        public JsonObject loadReport(String version, long timeoutMs) {
            AppWebPage p = page;
            if (p == null) {
                JsonObject o = new JsonObject();
                o.addProperty("open", true);
                o.addProperty("app", appId);
                o.addProperty("reloaded", false);
                o.addProperty("detail", "the app's screen has no web view");
                return o;
            }
            return p.loadReport(version, timeoutMs);
        }

        RelayAppScreen screen() {
            return RelayAppScreen.this;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof AgentPage && ((AgentPage) other).screen() == RelayAppScreen.this;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(RelayAppScreen.this);
        }
    }

    /** The screen's state (debug remote). */
    JsonObject debugState() {
        JsonObject o = page != null ? page.debugState() : new JsonObject();
        o.addProperty("open", isOpen());
        o.addProperty("menuTitle", menuTitle());
        return o;
    }
}
