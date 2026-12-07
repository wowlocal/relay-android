package org.telegram.relay.agent;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.AppTileView;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.AppsRecents;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.LayoutState;
import org.relaychat.agent.apps.WidgetKey;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBarMenuSubItem;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.MainTabsActivity;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/**
 * The launcher menu (docs relay-nav-activity-hub.md §3, §4): a Telegram context menu ({@link ItemOptions}, the folder
 * selector's pattern) with two widget peeks (their snapshots; a tap opens per open mode), up to four recent apps
 * ({@link AppsRecents}; none yet: the bots' apps, newest first), "Hub" (when the Hub has widgets) and "All Apps".
 * Shown from the Apps button's touch and hold and the composer's Apps icon in an ordinary chat. The bot menu (the Apps
 * pill in a bot's DM): up to 2 of the bot's widgets as peeks (last used first), its apps (icon, name, updated) and
 * "All Apps"; one app and no widgets opens it directly. Main thread.
 */
public final class RelayAppsLauncher {
    private RelayAppsLauncher() {
    }

    public static final String FROM_BUTTON = "button";
    public static final String FROM_COMPOSER = "composer";
    public static final String FROM_PILL = "pill";

    private static ItemOptions shown;
    /** The menus' width (the launcher, the pill's bot menu): app names and "Bot · updated 4m ago" fit. */
    static final int MENU_MIN_WIDTH_DP = 288; // "Agent Browser · updated 40m ago" fits a row
    private static String shownFrom = "";
    /** The shown menu's rows: {kind, title, app, widget} + the row's view (debug remote: real taps). */
    private static final List<Object[]> rows = new ArrayList<>();

    private static RelayApps apps(int account) {
        RelayAgentCoordinator c = RelayAgentCoordinator.of(account);
        return c != null ? c.apps : null;
    }

    /** The person has apps (the composer's icon shows). */
    public static boolean hasApps(int account) {
        RelayApps apps = apps(account);
        return apps != null && !apps.sync.apps().isEmpty();
    }

    /** The bot's apps for this person (by the bot's Mattermost user id). */
    static List<AppSummary> botApps(RelayApps apps, String botUserId) {
        List<AppSummary> out = new ArrayList<>();
        if (apps == null || botUserId == null) return out;
        for (AppSummary a : apps.sync.apps()) {
            if (botUserId.equals(a.botUserId)) out.add(a);
        }
        return out;
    }

    // MARK: The menus

    /** The launcher menu at {@code anchor} (the Apps button, the composer's Apps icon). */
    public static boolean show(final BaseFragment fragment, final View anchor, final String from) {
        if (fragment == null || anchor == null || fragment.getParentActivity() == null) return false;
        preparePeeks(apps(fragment.getCurrentAccount()), () -> {
            if (fragment.getParentActivity() != null && anchor.isAttachedToWindow()) showNow(fragment, anchor, from);
        });
        return true;
    }

    private static void showNow(final BaseFragment fragment, View anchor, String from) {
        final RelayApps apps = apps(fragment.getCurrentAccount());
        dismiss();
        rows.clear();
        final ItemOptions o = ItemOptions.makeOptions(fragment, anchor);
        boolean any = false;
        if (apps != null) {
            // Two widget peeks: the recent ones still on the tab, else the tab's first widgets.
            List<String[]> peeks = new ArrayList<>();
            LayoutState layout = apps.sync.layout();
            for (String[] w : apps.recents.widgets()) {
                if (peeks.size() < 2 && opens(apps, w[0], w[1]) && snapshot(apps, w[0], w[1]) != null) peeks.add(w);
            }
            for (GridItem item : layout.items) {
                if (peeks.size() >= 2) break;
                if (item.type != GridItem.Type.WIDGET || contains(peeks, item.app, item.widget)) continue;
                if (opens(apps, item.app, item.widget) && snapshot(apps, item.app, item.widget) != null) peeks.add(new String[]{item.app, item.widget});
            }
            // Up to four recent apps (with a page); none yet: the bots' apps, newest first.
            List<AppSummary> withPage = new ArrayList<>();
            for (AppSummary a : apps.sync.apps()) {
                if (apps.sync.hasPage(a.id)) withPage.add(a);
            }
            List<String> recent = AppsRecents.launcherApps(apps.recents.apps(), withPage, 4);
            // Everything fits without scrolling (the last rows are never cut): peeks only while they fit.
            int fixed = recent.size() * APP_ROW_DP + 2 * PLAIN_ROW_DP + 3 * GAP_DP;
            peeks = fitPeeks(fragment, apps, peeks, fixed);
            for (String[] w : peeks) {
                addPeek(o, fragment, apps, w[0], w[1], from);
                any = true;
            }
            if (!recent.isEmpty() && any) o.addGap();
            for (String id : recent) {
                AppSummary a = apps.sync.app(id);
                if (a == null) continue;
                addApp(o, fragment, apps, a, from);
                any = true;
            }
        }
        if (any) o.addGap();
        if (org.telegram.relay.hub.RelayHub.reachable(fragment.getCurrentAccount())) {
            o.add(R.drawable.relay_hub_stack, LocaleController.getString(R.string.RelayLauncherHub), () -> org.telegram.relay.hub.RelayHub.show(fragment, "launcher"));
            noteLast(o, "hub", LocaleController.getString(R.string.RelayLauncherHub), null, null);
        }
        o.add(R.drawable.relay_tab_apps, LocaleController.getString(R.string.RelayLauncherAllApps), () -> showAllApps(fragment));
        noteLast(o, "all", LocaleController.getString(R.string.RelayLauncherAllApps), null, null);
        style(o, fragment, FROM_BUTTON.equals(from));
        shown = o;
        shownFrom = from;
        // The chat list's new-chat button pokes out under the menu's corner (Fable A9): hidden while it is up.
        final View fab = FROM_BUTTON.equals(from) && fragment instanceof MainTabsActivity && ((MainTabsActivity) fragment).getDialogsActivity() != null
                ? ((MainTabsActivity) fragment).getDialogsActivity().relayFloatingButton() : null;
        if (fab != null) fab.animate().alpha(0f).setDuration(120).start();
        // From the composer: the chat's scroll-to-bottom button stays lit beside the menu (A-N10): hidden while it is up.
        final View side = fragment instanceof org.telegram.ui.ChatActivity ? ((org.telegram.ui.ChatActivity) fragment).relaySideControls() : null;
        if (side != null) side.animate().alpha(0f).setDuration(120).start();
        final Runnable release = holdRenders(apps, o);
        o.setOnDismiss(() -> {
            release.run();
            if (fab != null) fab.animate().alpha(1f).setDuration(160).start();
            if (side != null) side.animate().alpha(1f).setDuration(160).start();
            if (shown == o) {
                shown = null;
                rows.clear(); // the rows hold the menu's views (and the activity)
            }
        });
        o.show();
        if (!o.isShown()) release.run();
    }

    /** Row heights (dp) for the no-scroll budget: an app row with its subtitle, a plain row, a gap. */
    private static final int APP_ROW_DP = 56, PLAIN_ROW_DP = 48, GAP_DP = 8;

    /** A peek's frame: the row's width, the snapshot's aspect, 72–160 dp tall (Fable A11: the picture fills it). */
    static int peekFrameHeightPx(Bitmap pic) {
        float w = dp(MENU_MIN_WIDTH_DP - 24);
        float aspect = pic != null && pic.getWidth() > 0 ? pic.getHeight() / (float) pic.getWidth() : 0.5f;
        return Math.round(Math.max(dp(72), Math.min(dp(160), w * aspect)));
    }

    /** The peeks that still fit above {@code fixedDp} of other rows on this screen (none rather than a cut menu). */
    private static List<String[]> fitPeeks(BaseFragment fragment, RelayApps apps, List<String[]> peeks, int fixedDp) {
        int screen = fragment.getParentActivity() != null ? fragment.getParentActivity().getResources().getConfiguration().screenHeightDp : 640;
        // The menu sits above its anchor (the bar or the composer): about 150 dp of the screen is not its own.
        int budget = Math.min(560, screen - 150) - fixedDp;
        List<String[]> out = new ArrayList<>();
        for (String[] w : peeks) {
            int h = Math.round(peekFrameHeightPx(snapshot(apps, w[0], w[1])) / AndroidUtilities.density) + 34;
            if (h > budget) break;
            budget -= h;
            out.add(w);
        }
        return out;
    }

    /** The bot's menu at the Apps pill (a bot's DM). One app and no widgets: opens it at once. */
    public static boolean showBot(final ChatActivity chat, final View anchor, final String botUserId) {
        if (chat == null || anchor == null || chat.getParentActivity() == null) return false;
        final RelayApps apps = apps(chat.getCurrentAccount());
        if (apps == null) return false;
        preparePeeks(apps, () -> {
            if (chat.getParentActivity() != null && anchor.isAttachedToWindow()) showBotNow(chat, anchor, botUserId);
        });
        return true;
    }

    private static void showBotNow(final ChatActivity chat, final View anchor, String botUserId) {
        final RelayApps apps = apps(chat.getCurrentAccount());
        if (apps == null) return;
        List<AppSummary> bot = botApps(apps, botUserId);
        List<String[]> peeks = new ArrayList<>();
        LayoutState layout = apps.sync.layout();
        for (String[] w : apps.recents.widgets()) {
            if (peeks.size() < 2 && inList(bot, w[0]) && opens(apps, w[0], w[1]) && snapshot(apps, w[0], w[1]) != null) peeks.add(w);
        }
        for (GridItem item : layout.items) {
            if (peeks.size() >= 2) break;
            if (item.type != GridItem.Type.WIDGET || !inList(bot, item.app) || contains(peeks, item.app, item.widget)) continue;
            if (opens(apps, item.app, item.widget) && snapshot(apps, item.app, item.widget) != null) peeks.add(new String[]{item.app, item.widget});
        }
        List<AppSummary> withPage = new ArrayList<>();
        for (AppSummary a : bot) {
            if (apps.sync.hasPage(a.id)) withPage.add(a);
        }
        if (withPage.size() == 1 && peeks.isEmpty()) {
            open(chat, apps, withPage.get(0).id, null, anchor);
            return;
        }
        dismiss();
        rows.clear();
        final ItemOptions o = ItemOptions.makeOptions(chat, anchor);
        java.util.Collections.sort(withPage, (a, b) -> Long.compare(b.updatedAt, a.updatedAt));
        // As iOS: at most 5 apps, "All Apps" always the last row; peeks only while the menu fits without scrolling
        // (Fable A10: the last app was cut through its icon and "All Apps" pushed off).
        if (withPage.size() > BOT_MENU_APPS) withPage = new ArrayList<>(withPage.subList(0, BOT_MENU_APPS));
        peeks = fitPeeks(chat, apps, peeks, withPage.size() * APP_ROW_DP + PLAIN_ROW_DP + 2 * GAP_DP);
        for (String[] w : peeks) addPeek(o, chat, apps, w[0], w[1], FROM_PILL);
        if (!peeks.isEmpty() && !withPage.isEmpty()) o.addGap();
        for (AppSummary a : withPage) addApp(o, chat, apps, a, FROM_PILL);
        o.addGap();
        o.add(R.drawable.relay_tab_apps, LocaleController.getString(R.string.RelayLauncherAllApps), () -> showAllApps(chat));
        noteLast(o, "all", LocaleController.getString(R.string.RelayLauncherAllApps), null, null);
        style(o, chat, false);
        shown = o;
        shownFrom = FROM_PILL;
        // The chat's scroll-to-bottom button stays lit beside the menu (A-N10): hidden while it is up.
        final View side = chat.relaySideControls();
        if (side != null) side.animate().alpha(0f).setDuration(120).start();
        final Runnable release = holdRenders(apps, o);
        o.setOnDismiss(() -> {
            release.run();
            if (side != null) side.animate().alpha(1f).setDuration(160).start();
            if (shown == o) {
                shown = null;
                rows.clear();
            }
        });
        o.show();
        if (!o.isShown()) release.run();
    }

    /** The bot menu's app rows at most (iOS: 5 apps + All Apps). */
    static final int BOT_MENU_APPS = 5;

    private static final java.util.concurrent.ExecutorService DECODE = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "launcher-peeks");
        t.setDaemon(true);
        return t;
    });

    /**
     * The peeks' pictures off the main thread: the snapshots on disk of the candidate widgets (recent ones, then the
     * tab's) that the live host has not in memory are decoded first; then {@code then} builds the menu (main thread).
     */
    private static void preparePeeks(RelayApps apps, Runnable then) {
        // The pictures of the theme shown now (Fable A-N1): the widget host follows Relay's theme even when the Apps tab
        // has not refreshed since the theme changed (it reads the snapshots of that theme).
        if (apps != null) apps.widgets.setTheme(RelayApps.widgetTheme());
        if (apps == null) {
            then.run();
            return;
        }
        List<String[]> candidates = new ArrayList<>(apps.recents.widgets());
        for (GridItem item : apps.sync.layout().items) {
            if (candidates.size() >= 8) break;
            if (item.type == GridItem.Type.WIDGET && !contains(candidates, item.app, item.widget)) candidates.add(new String[]{item.app, item.widget});
        }
        final List<File> files = new ArrayList<>();
        for (String[] w : candidates) {
            if (!opens(apps, w[0], w[1])) continue;
            WidgetKey key = apps.widgets.find(w[0], w[1], null);
            if (key != null && apps.widgets.snapshot(key) != null) continue;
            // Not of the app's head or data (2026-12-08): a current one is rendered off screen (once the menu no longer
            // holds renders) and the key stays among those a new head renders again; the newest file shows meanwhile.
            if (key != null) apps.widgets.requestPicture(key);
            File f = snapshotFile(apps, w[0], w[1]);
            if (f != null && peeks.get(peekKey(f)) == null) files.add(f);
        }
        if (files.isEmpty()) {
            then.run();
            return;
        }
        DECODE.execute(() -> {
            for (File f : files) decodePeek(f);
            AndroidUtilities.runOnUIThread(then);
        });
    }

    /**
     * No widget picture renders while the menu opens, is up and closes (Fable, light: a picture refresh drew a page on the
     * main thread as the menu opened, and the dim jumped on in two frames): as a card, the drawer and a morph, renders
     * resume 300 ms after it is dismissed. The returned release runs once.
     */
    private static Runnable holdRenders(final RelayApps apps, ItemOptions o) {
        if (apps == null) return () -> {};
        final String source = "launcher@" + System.identityHashCode(o);
        apps.widgets.holdRenders(source, true);
        final boolean[] released = {false};
        return () -> {
            if (released[0]) return;
            released[0] = true;
            apps.widgets.holdRenders(source, false);
        };
    }

    private static void style(ItemOptions o, BaseFragment fragment, boolean fromBar) {
        // The dim comes and goes with the menu, and the open menu does not redraw every frame (Fable final pass: in
        // light the dim snapped on before the menu showed and the dismiss popped).
        o.setDimFollowsMenu(true);
        o.translate(0, -dp(4));
        o.setMaxHeight(dp(560));
        o.setGravity(fromBar ? Gravity.RIGHT : Gravity.LEFT);
        final android.graphics.drawable.ShapeDrawable bg;
        if (fromBar) {
            // The round Apps button (Fable A9): a circle the size of its glass, inside the margins (not a squircle that
            // runs into the screen edge).
            bg = new android.graphics.drawable.ShapeDrawable(new android.graphics.drawable.shapes.OvalShape());
            bg.getPaint().setColor(fragment.getThemedColor(Theme.key_windowBackgroundWhite));
            int d = dp(org.telegram.ui.DialogsActivity.MAIN_TABS_HEIGHT);
            bg.setIntrinsicWidth(d);
            bg.setIntrinsicHeight(d);
        } else {
            bg = Theme.createRoundRectDrawable(dp(28), fragment.getThemedColor(Theme.key_windowBackgroundWhite));
        }
        bg.getPaint().setShadowLayer(dp(6), 0, dp(1), Theme.multAlpha(0xFF000000, 0.15f));
        o.setScrimViewBackground(bg);
    }

    private static GridItem findWidget(LayoutState layout, String app, String widget) {
        for (GridItem item : layout.items) {
            if (item.type == GridItem.Type.WIDGET && app.equals(item.app) && widget.equals(item.widget)) return item;
        }
        return null;
    }

    /** "updated 4m ago" (the app row's subtitle, iOS's wording: {@link AppSummary#age}; "updated just now"). */
    static String updated(long atMs) {
        String age = AppSummary.age(atMs, System.currentTimeMillis());
        return "now".equals(age) ? "updated just now" : "updated " + age + " ago";
    }

    /** "Widget · App", or the name once when both are the same ("Focus Timer", not "Focus Timer · Focus Timer"). */
    static String named(String first, String second) {
        boolean a = first != null && !first.trim().isEmpty();
        boolean b = second != null && !second.trim().isEmpty();
        if (!a) return b ? second : "";
        if (!b || first.trim().equalsIgnoreCase(second.trim())) return first;
        return first + " · " + second;
    }

    /** A peek is offered only for a widget whose tap opens something (its app has a page, the widget opens it). */
    private static boolean opens(RelayApps apps, String app, String widget) {
        AppManifest.Widget spec = apps.sync.layout().widget(app, widget);
        return spec != null && spec.opens && apps.sync.app(app) != null && apps.sync.hasPage(app);
    }

    private static boolean contains(List<String[]> list, String app, String widget) {
        for (String[] w : list) {
            if (w[0].equals(app) && w[1].equals(widget)) return true;
        }
        return false;
    }

    private static boolean inList(List<AppSummary> list, String app) {
        for (AppSummary a : list) {
            if (a.id.equals(app)) return true;
        }
        return false;
    }

    private static void noteLast(ItemOptions o, String kind, String title, String app, String widget) {
        View last = o.getLastView();
        rows.add(new Object[]{kind, title, app, widget, last});
    }

    private static void addApp(final ItemOptions o, final BaseFragment fragment, final RelayApps apps, final AppSummary a, String from) {
        ActionBarMenuSubItem item = new ActionBarMenuSubItem(fragment.getParentActivity(), false, false, fragment.getResourceProvider());
        item.setPadding(dp(18), 0, dp(18), 0);
        String name = a.name != null && !a.name.isEmpty() ? a.name : a.id;
        long at = Math.max(a.updatedAt, a.dataUpdatedAt);
        item.setTextAndIcon(name, 0, new IconDrawable(AppTileView.color(a.color, a.id), a.icon != null && !a.icon.isEmpty() ? a.icon : name.substring(0, 1).toUpperCase(java.util.Locale.ROOT)));
        item.getImageView().clearColorFilter();
        String sub = at > 0 ? updated(at) : null;
        if (!FROM_PILL.equals(from)) sub = named(a.botName(), sub);
        if (sub != null && !sub.isEmpty()) item.setSubtext(sub);
        item.setMinimumWidth(dp(MENU_MIN_WIDTH_DP));
        final String id = a.id;
        item.setOnClickListener(v -> {
            o.dismiss();
            open(fragment, apps, id, null, v);
        });
        o.addView(item, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        rows.add(new Object[]{"app", name, id, null, item});
    }

    private static void addPeek(final ItemOptions o, final BaseFragment fragment, final RelayApps apps, final String app, final String widget, String from) {
        Bitmap pic = snapshot(apps, app, widget);
        if (pic == null) return;
        LinearLayout box = new LinearLayout(fragment.getParentActivity());
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(8), dp(12), dp(4));
        RoundedImage image = new RoundedImage(fragment.getParentActivity(), pic,
                Theme.multAlpha(fragment.getThemedColor(Theme.key_divider), 0.35f));
        // The row's width and the snapshot's aspect (72–160 dp tall): the picture fills its rounded frame, no grey bands
        // (Fable A11); a very tall or wide one is fitted, never cropped.
        box.setMinimumWidth(dp(MENU_MIN_WIDTH_DP));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(MENU_MIN_WIDTH_DP - 24), peekFrameHeightPx(pic));
        ilp.gravity = Gravity.CENTER_HORIZONTAL;
        box.addView(image, ilp);
        TextView label = new TextView(fragment.getParentActivity());
        label.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 12);
        label.setTextColor(fragment.getThemedColor(Theme.key_windowBackgroundWhiteGrayText));
        AppSummary a = apps.sync.app(app);
        AppManifest.Widget spec = apps.sync.layout().widget(app, widget);
        String title = named(spec != null && spec.name != null && !spec.name.isEmpty() ? spec.name : widget, a != null ? a.name : app);
        label.setText(title);
        label.setSingleLine(true);
        label.setEllipsize(android.text.TextUtils.TruncateAt.END);
        box.addView(label, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 2, 6, 0, 0));
        box.setBackground(Theme.createSelectorDrawable(fragment.getThemedColor(Theme.key_listSelector), Theme.RIPPLE_MASK_ALL));
        box.setContentDescription(title);
        box.setOnClickListener(v -> {
            o.dismiss();
            open(fragment, apps, app, widget, image);
        });
        o.addView(box, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT));
        rows.add(new Object[]{"widget", title, app, widget, box});
    }

    /** A widget's last picture: the live host's, else the snapshot on disk (any size, the current theme). */
    static Bitmap snapshot(RelayApps apps, String app, String widget) {
        WidgetKey key = apps.widgets.find(app, widget, null);
        Bitmap b = key != null ? apps.widgets.snapshot(key) : null;
        if (b != null) return b;
        File png = snapshotFile(apps, app, widget);
        return png != null ? peeks.get(peekKey(png)) : null; // decoded off the main thread (preparePeeks)
    }

    /**
     * The widget's snapshot on disk (the current theme), or null: its placed size first (the tile's own picture, as the
     * tab and the drawer show it, owner 2026-12-07), then a wide one (M, L), then S (pass 4, S6: a narrow S picture
     * showed as a small centred block). The peek fits it, never cropped.
     */
    static File snapshotFile(RelayApps apps, String app, String widget) {
        String theme = apps.widgets.theme() != null ? apps.widgets.theme().name() : "light";
        File dir = new File(new File(new File(new File(ApplicationLoader.applicationContext.getFilesDir(), "relay-apps"), RelayApps.safe(apps.userId)), app), "widgets");
        LayoutState layout = apps.sync.layout();
        GridItem placed = layout != null ? findWidget(layout, app, widget) : null;
        if (placed != null && placed.size != null) {
            File png = new File(dir, widget + "-" + placed.size.wire + "-" + theme + ".png");
            if (png.exists()) return png;
        }
        for (String size : new String[]{"m", "l", "s"}) {
            File png = new File(dir, widget + "-" + size + "-" + theme + ".png");
            if (png.exists()) return png;
        }
        return null;
    }

    private static String peekKey(File png) {
        return png.getPath() + "@" + png.lastModified();
    }

    /** Decoded peeks by file + mtime (a few, downsampled to the peek's width). */
    private static final android.util.LruCache<String, Bitmap> peeks = new android.util.LruCache<>(6);

    private static Bitmap decodePeek(File png) {
        String key = peekKey(png);
        Bitmap cached = peeks.get(key);
        if (cached != null) return cached;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(png.getPath(), bounds);
        int sample = 1;
        while (bounds.outWidth / (sample * 2) >= dp(224)) sample *= 2;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        Bitmap b = BitmapFactory.decodeFile(png.getPath(), opts);
        if (b != null) peeks.put(key, b);
        return b;
    }

    // MARK: Opening

    /**
     * Opens an app (or a widget's app at the widget's route) per its open mode: a card where one can be hosted (the
     * Apps tab when it shows, a chat), else full screen.
     */
    static void open(BaseFragment from, RelayApps apps, String app, String widget, View source) {
        if (apps == null || app == null) return;
        String path = null;
        if (widget != null) {
            AppManifest.Widget spec = apps.sync.layout().widget(app, widget);
            if (spec != null && spec.open != null) path = spec.open;
            apps.noteWidgetUsed(app, widget);
        }
        boolean card = AppManifest.OPEN_EXPAND.equals(apps.sync.openMode(app, widget == null));
        if (card && from instanceof ChatActivity && RelayChatAppCard.open((ChatActivity) from, apps, app, widget, path, source)) return;
        if (card && from instanceof MainTabsActivity && ((MainTabsActivity) from).relayAppsShown()) {
            RelayAppsTab tab = RelayAppsTab.visible;
            GridItem item = widget != null ? findWidget(apps.sync.layout(), app, widget) : GridItem.app(app);
            if (tab != null && item != null && tab.openItem(item, path)) return;
        }
        apps.open(app, path, null);
    }

    /** Opens the app by id per its open mode (public: the Hub's {app} link, after the panel closed). */
    public static void openApp(BaseFragment from, String app, String path) {
        if (from == null) return;
        RelayApps apps = apps(from.getCurrentAccount());
        if (apps == null || app == null) return;
        if (path != null) {
            apps.open(app, path, null);
            return;
        }
        apps.open(app, null, null);
    }

    /** "All Apps": the Apps page of the main tabs (from a chat: back to the tabs first). */
    public static void showAllApps(BaseFragment from) {
        if (from instanceof MainTabsActivity) {
            ((MainTabsActivity) from).relayShowApps();
            return;
        }
        INavigationLayout layout = from != null ? from.getParentLayout() : null;
        if (layout == null) return;
        List<BaseFragment> stack = new ArrayList<>(layout.getFragmentStack());
        MainTabsActivity main = null;
        for (BaseFragment f : stack) {
            if (f instanceof MainTabsActivity) {
                main = (MainTabsActivity) f;
                break;
            }
        }
        if (main == null) return;
        main.relayShowApps();
        for (int i = stack.size() - 1; i >= 0; i--) {
            BaseFragment f = stack.get(i);
            if (f == main) break;
            if (f != from) layout.removeFragmentFromStack(f);
        }
        from.finishFragment();
    }

    public static void dismiss() {
        ItemOptions o = shown;
        shown = null;
        rows.clear();
        if (o != null) o.dismiss();
    }

    public static boolean isShown() {
        return shown != null;
    }

    /** Debug remote: the shown menu (from, rows with kind, title, app, widget, rect in screen px). */
    public static JsonObject debugState() {
        JsonObject o = new JsonObject();
        o.addProperty("shown", shown != null);
        o.addProperty("from", shownFrom);
        JsonArray items = new JsonArray();
        if (shown != null) {
            for (Object[] r : rows) {
                JsonObject i = new JsonObject();
                i.addProperty("kind", (String) r[0]);
                i.addProperty("title", (String) r[1]);
                if (r[2] != null) i.addProperty("app", (String) r[2]);
                if (r[3] != null) i.addProperty("widget", (String) r[3]);
                View v = (View) r[4];
                if (v != null && v.isAttachedToWindow()) {
                    int[] loc = new int[2];
                    v.getLocationOnScreen(loc);
                    JsonObject rect = new JsonObject();
                    rect.addProperty("x", loc[0]);
                    rect.addProperty("y", loc[1]);
                    rect.addProperty("w", v.getWidth());
                    rect.addProperty("h", v.getHeight());
                    rect.addProperty("cx", loc[0] + v.getWidth() / 2);
                    rect.addProperty("cy", loc[1] + v.getHeight() / 2);
                    i.add("rect", rect);
                }
                items.add(i);
            }
        }
        o.add("items", items);
        return o;
    }

    /** Debug remote: taps a row of the shown menu (performClick) by its kind and optional title / app. */
    public static boolean debugTap(String kind, String title) {
        if (shown == null) return false;
        for (Object[] r : rows) {
            if (kind != null && !kind.equals(r[0])) continue;
            if (title != null && !title.equals(r[1]) && !title.equals(r[2])) continue;
            View v = (View) r[4];
            if (v != null) {
                v.performClick();
                return true;
            }
        }
        return false;
    }

    // MARK: Views

    /** An app's icon in a menu row: its emoji on its colour (iOS: the app cell's icon, small). */
    static final class IconDrawable extends Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint text = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final String emoji;
        private final RectF rect = new RectF();

        IconDrawable(int color, String emoji) {
            fill.setColor(color);
            this.emoji = emoji;
            text.setTextSize(dp(15));
            text.setTextAlign(Paint.Align.CENTER);
            text.setColor(0xFFFFFFFF);
        }

        @Override
        public void draw(@NonNull Canvas canvas) {
            rect.set(getBounds());
            canvas.drawRoundRect(rect, dp(7), dp(7), fill);
            Paint.FontMetrics fm = text.getFontMetrics();
            canvas.drawText(emoji, rect.centerX(), rect.centerY() - (fm.ascent + fm.descent) / 2f, text);
        }

        @Override
        public int getIntrinsicWidth() {
            return dp(26);
        }

        @Override
        public int getIntrinsicHeight() {
            return dp(26);
        }

        @Override
        public void setAlpha(int alpha) {
            fill.setAlpha(alpha);
            text.setAlpha(alpha);
        }

        @Override
        public void setColorFilter(ColorFilter colorFilter) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    /**
     * A widget's peek (iOS's {@code RelayWidgetPeekContextItemNode}): a rounded frame with a faint fill, the snapshot
     * fitted into it and centred (never cropped), the frame's corners clipping it; the picture's own corners are
     * rounded too, so a snapshot narrower than the frame shows no square (white) box.
     */
    static final class RoundedImage extends View {
        private final Bitmap bitmap;
        private final android.graphics.Path clip = new android.graphics.Path();
        private final android.graphics.Path picClip = new android.graphics.Path();
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final RectF frame = new RectF();
        private final RectF dst = new RectF();

        RoundedImage(android.content.Context context, Bitmap bitmap, int frameColor) {
            super(context);
            this.bitmap = bitmap;
            fill.setColor(frameColor);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            frame.set(0, 0, w, h);
            clip.reset();
            clip.addRoundRect(frame, dp(14), dp(14), android.graphics.Path.Direction.CW);
            float bw = Math.max(1, bitmap.getWidth()), bh = Math.max(1, bitmap.getHeight());
            float scale = Math.min(w / bw, h / bh);
            float fw = bw * scale, fh = bh * scale;
            dst.set((w - fw) / 2f, (h - fh) / 2f, (w + fw) / 2f, (h + fh) / 2f);
            picClip.reset();
            picClip.addRoundRect(dst, dp(12), dp(12), android.graphics.Path.Direction.CW);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.save();
            canvas.clipPath(clip);
            canvas.drawRect(frame, fill);
            canvas.clipPath(picClip);
            if (!bitmap.isRecycled()) canvas.drawBitmap(bitmap, null, dst, paint);
            canvas.restore();
        }
    }
}
