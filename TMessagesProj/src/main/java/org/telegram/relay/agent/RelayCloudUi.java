package org.telegram.relay.agent;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.text.TextUtils;
import android.view.View;
import android.widget.ImageView;

import org.relaychat.agent.android.ui.HoldMenu;
import org.relaychat.agent.cloud.CloudRoutes;
import org.relaychat.agent.session.AgentHost;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The person's side of the cloud hand-off (docs relay-cloud-handoff.md, "What the person sees"; cloud-first:
 * docs/relay-cloud-first.md): a remote task's row menu (Watch, Take Over, Keep &lt;site&gt; on Phone, Stop), Watch (the
 * cloud's frames, read-only, one at a time every second while Relay is in front, with Take Over and Stop), and the lease
 * page of the person's browser. Main thread unless noted.
 */
final class RelayCloudUi {
    private RelayCloudUi() {
    }

    /** The Settings screen follows the setting's changes. */
    interface SettingsListener {
        void changed(int account);
    }

    private static final List<SettingsListener> LISTENERS = new CopyOnWriteArrayList<SettingsListener>();

    static void addListener(SettingsListener l) {
        LISTENERS.add(l);
    }

    static void removeListener(SettingsListener l) {
        LISTENERS.remove(l);
    }

    /** Any thread. */
    static void settingsChanged(final int account) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                for (SettingsListener l : LISTENERS) l.changed(account);
            }
        });
    }

    // MARK: A remote task's menu

    /**
     * The row (or the pill) of a remote task (cloud-first, docs/relay-cloud-first.md): «Смотреть», «Взять управление»
     * (the page comes to the phone in Take over and returns on «Вернуть»), «Оставлять &lt;site&gt; на телефоне», «Стоп».
     */
    static void rowMenu(final int account, final AgentHost.Presence row, View anchor, final Runnable closeList) {
        final RelayCloudHandoff c = RelayCloudHandoff.of(account);
        if (c == null || row == null) return;
        final String key = row.key;
        final String site = row.host;
        List<String> titles = new ArrayList<String>();
        List<Runnable> picks = new ArrayList<Runnable>();
        titles.add(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudWatch));
        picks.add(new Runnable() {
            @Override
            public void run() {
                if (closeList != null) closeList.run();
                watch(account, key);
            }
        });
        titles.add(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudTakeOver));
        picks.add(new Runnable() {
            @Override
            public void run() {
                if (closeList != null) closeList.run();
                c.takeOverRemote(key);
            }
        });
        titles.add(TextUtils.isEmpty(site) ? org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudKeepOnPhone)
                : org.telegram.messenger.LocaleController.formatString(org.telegram.messenger.R.string.RelayCloudKeepSiteOnPhone, site));
        picks.add(new Runnable() {
            @Override
            public void run() {
                if (closeList != null) closeList.run();
                c.later("keep on phone", new Runnable() {
                    @Override
                    public void run() {
                        c.keepOnPhone(site);
                    }
                });
            }
        });
        titles.add(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudStopShort));
        picks.add(new Runnable() {
            @Override
            public void run() {
                if (closeList != null) closeList.run();
                c.later("stop", new Runnable() {
                    @Override
                    public void run() {
                        c.stopTask(key);
                    }
                });
            }
        });
        boolean[] red = {false, false, false, true};
        HoldMenu.showMenu(anchor, RelayAgentUi.theme(), titles.toArray(new String[0]), red, picks.toArray(new Runnable[0]));
    }

    // MARK: Watch

    private static AlertDialog choiceDialog;
    private static String choiceId;
    private static RelayCloudHandoff choiceOwner;

    /** The phone shows the agent's question only. All browsing stays in the same live cloud tab. */
    static void refreshChoice(final RelayCloudHandoff c) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                boolean active = !org.telegram.messenger.ApplicationLoader.mainInterfacePaused
                        && c.canShowChoice() && RelayCloudHandoff.of(c.account) == c;
                CloudRoutes.RemoteTask pending = null;
                if (active) {
                    for (CloudRoutes.RemoteTask task : c.remoteTasks()) {
                        if (task.choice != null) {
                            pending = task;
                            break;
                        }
                    }
                }
                if (choiceDialog != null) {
                    if (choiceOwner != c && !active) return;
                    if (choiceOwner == c && pending != null && pending.choice.id.equals(choiceId)
                            && choiceDialog.isShowing()) return;
                    choiceDialog.dismiss();
                    choiceDialog = null;
                    choiceOwner = null;
                }
                Activity activity = LaunchActivity.instance;
                if (pending == null || activity == null || activity.isFinishing() || activity.isDestroyed()) return;
                final CloudRoutes.RemoteTask task = pending;
                AlertDialog.Builder b = new AlertDialog.Builder(activity);
                b.setTitle(org.telegram.messenger.LocaleController.formatString(
                        org.telegram.messenger.R.string.RelayCloudChoiceSource, task.botName, task.site));
                b.setMessage(task.choice.message);
                b.setPositiveButton(org.telegram.messenger.LocaleController.getString(
                        org.telegram.messenger.R.string.RelayCloudChoiceAllow), (dialog, which) -> c.answerChoice(task, true));
                b.setNegativeButton(org.telegram.messenger.LocaleController.getString(
                        org.telegram.messenger.R.string.RelayCloudChoiceDecline), (dialog, which) -> c.answerChoice(task, false));
                b.setOnCancelListener(dialog -> c.answerChoice(task, false));
                b.setOnDismissListener(dialog -> {
                    if (choiceDialog == dialog) {
                        choiceOwner = null;
                        choiceDialog = null;
                    }
                });
                choiceId = task.choice.id;
                choiceOwner = c;
                choiceDialog = b.create();
                choiceDialog.show();
            }
        });
    }

    private static AlertDialog watching;
    /** Watch's frame rate (the cloud's CSS-pixel JPEG; one request at a time). */
    static final long FRAME_EVERY_MS = 1_000;

    /**
     * The cloud's frames of a remote task's page, read-only, with «Взять управление» (the main button), «Стоп» and
     * «Закрыть». One frame at a time (never overlapping requests), only while Relay is in front and the sheet shows.
     */
    static void watch(final int account, final String key) {
        final RelayCloudHandoff c = RelayCloudHandoff.of(account);
        Activity activity = LaunchActivity.instance;
        if (c == null || activity == null) return;
        final CloudRoutes.RemoteTask t = c.routes.remoteTask(key);
        if (t == null) return;
        if (watching != null) {
            try {
                watching.dismiss();
            } catch (Throwable ignore) {
            }
        }
        final ImageView image = new ImageView(activity);
        image.setAdjustViewBounds(true);
        image.setScaleType(ImageView.ScaleType.FIT_CENTER);
        image.setMinimumHeight(AndroidUtilities.dp(240));
        image.setContentDescription(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudWatchA11y));
        AlertDialog.Builder b = new AlertDialog.Builder(activity);
        b.setTitle(org.telegram.messenger.LocaleController.formatString(org.telegram.messenger.R.string.RelayCloudWatchTitle, t.label()));
        b.setMessage(t.site + (t.handover != null && !TextUtils.isEmpty(t.handover.message) ? "\n" + org.telegram.messenger.LocaleController.formatString(org.telegram.messenger.R.string.RelayCloudNeedsYou, t.handover.message) : ""));
        b.setView(image);
        b.setPositiveButton(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudTakeOver), new AlertDialog.OnButtonClickListener() {
            @Override
            public void onClick(AlertDialog dialog, int which) {
                c.takeOverRemote(key);
            }
        });
        b.setNeutralButton(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudStopShort), new AlertDialog.OnButtonClickListener() {
            @Override
            public void onClick(AlertDialog dialog, int which) {
                c.later("stop", new Runnable() {
                    @Override
                    public void run() {
                        c.stopTask(key);
                    }
                });
            }
        });
        b.setNegativeButton(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.Close), null);
        final AlertDialog dialog = b.create();
        watching = dialog;
        dialog.show();
        // One frame at a time (this loop waits for each), only while the dialog shows and Relay is in front.
        Thread frames = new Thread(new Runnable() {
            @Override
            public void run() {
                while (watching == dialog && dialog.isShowing()) {
                    if (!org.telegram.messenger.ApplicationLoader.mainInterfacePaused) {
                        byte[] jpeg = c.frame(key);
                        if (jpeg != null && watching == dialog && dialog.isShowing()) {
                            final Bitmap bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length);
                            if (bitmap != null) {
                                RelayMain.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        image.setImageBitmap(bitmap);
                                    }
                                });
                            }
                        }
                    }
                    try {
                        Thread.sleep(FRAME_EVERY_MS);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        }, "relay-cloud-watch");
        frames.setDaemon(true);
        frames.start();
    }

    // MARK: The lease page

    /**
     * A site held elsewhere: "&lt;bot&gt; is using &lt;site&gt; in the cloud", with Use here for the person's browser
     * ({@code token}: the lease's one-time token; {@code relaycloud://use-here?t=…}, which BWVC's
     * {@code shouldOverrideUrlLoading} hands to the hand-off), without it for an agent's page ({@code token} null).
     */
    static String leaseHtml(String bot, String site, String url, String token) {
        String link = token != null ? RelayCloudHandoff.USE_HERE_SCHEME + "://use-here?t=" + android.net.Uri.encode(token) : null;
        return "<!doctype html><html><head><meta name=viewport content='width=device-width,initial-scale=1'><title>" + esc(site) + "</title>"
                + "<style>body{font:16px -apple-system,Roboto,sans-serif;margin:0;color:#222;background:#f4f4f6}"
                + ".strip{display:flex;align-items:center;gap:12px;padding:14px 16px;background:#fff;border-bottom:1px solid #ddd}"
                + ".t{flex:1;line-height:1.35}a.b{background:#2481cc;color:#fff;text-decoration:none;padding:9px 14px;border-radius:9px;font-weight:600;white-space:nowrap}"
                + "p{padding:16px;color:#666;font-size:14px}"
                + "@media (prefers-color-scheme:dark){body{background:#111;color:#eee}.strip{background:#1c1c1e;border-color:#333}p{color:#aaa}}</style></head><body>"
                + "<div class=strip><div class=t>☁ " + org.telegram.messenger.LocaleController.formatString(org.telegram.messenger.R.string.RelayCloudLeaseUsing, "<b>" + esc(bot) + "</b>", "<b>" + esc(site) + "</b>") + "</div>"
                + (link != null ? "<a class=b href=\"" + esc(link) + "\">" + esc(org.telegram.messenger.LocaleController.getString(org.telegram.messenger.R.string.RelayCloudUseHere)) + "</a>" : "") + "</div>"
                + (link != null ? "<p>" + esc(org.telegram.messenger.LocaleController.formatString(org.telegram.messenger.R.string.RelayCloudLeaseUseHereInfo, site, bot)) + "</p>"
                : "<p>" + esc(org.telegram.messenger.LocaleController.formatString(org.telegram.messenger.R.string.RelayCloudLeaseWaiting, site)) + "</p>")
                + "</body></html>";
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
