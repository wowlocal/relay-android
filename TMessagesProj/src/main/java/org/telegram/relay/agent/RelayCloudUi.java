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
 * The person's side of the cloud hand-off (docs relay-cloud-handoff.md, "What the person sees"): a remote task's row
 * menu (Watch, Bring back to phone, Keep on phone, Stop), Watch (the cloud's last frame, read-only, refreshed every
 * 2 s, with Bring back and Stop), and the lease page of the person's browser. Main thread unless noted.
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

    /** The row (or the pill) of a remote task: Watch, Bring back to phone, Keep on phone, Stop. */
    static void rowMenu(final int account, final AgentHost.Presence row, View anchor, final Runnable closeList) {
        final RelayCloudHandoff c = RelayCloudHandoff.of(account);
        if (c == null || row == null) return;
        final String key = row.key;
        final String site = row.host;
        List<String> titles = new ArrayList<String>();
        List<Runnable> picks = new ArrayList<Runnable>();
        titles.add("Watch");
        picks.add(new Runnable() {
            @Override
            public void run() {
                if (closeList != null) closeList.run();
                watch(account, key);
            }
        });
        titles.add("Bring back to phone");
        picks.add(new Runnable() {
            @Override
            public void run() {
                if (closeList != null) closeList.run();
                c.later("bring back", new Runnable() {
                    @Override
                    public void run() {
                        c.bringBack(site, "person");
                    }
                });
            }
        });
        titles.add("Keep on phone");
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
        titles.add("Stop " + row.who());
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

    private static AlertDialog watching;

    /** The cloud's frames of a remote task's page, read-only, with Bring back and Stop. */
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
        image.setContentDescription("The page in the cloud (read-only)");
        AlertDialog.Builder b = new AlertDialog.Builder(activity);
        b.setTitle(t.label() + " · in the cloud");
        b.setMessage(t.site + (t.handover != null && !TextUtils.isEmpty(t.handover.message) ? "\nNeeds you: " + t.handover.message : ""));
        b.setView(image);
        b.setPositiveButton("Bring back", new AlertDialog.OnButtonClickListener() {
            @Override
            public void onClick(AlertDialog dialog, int which) {
                c.later("bring back", new Runnable() {
                    @Override
                    public void run() {
                        c.bringBack(t.site, "person");
                    }
                });
            }
        });
        b.setNeutralButton("Stop", new AlertDialog.OnButtonClickListener() {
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
        b.setNegativeButton("Close", null);
        final AlertDialog dialog = b.create();
        watching = dialog;
        dialog.show();
        // Frames every 2 s while the dialog shows.
        Thread frames = new Thread(new Runnable() {
            @Override
            public void run() {
                while (watching == dialog && dialog.isShowing()) {
                    byte[] jpeg = c.frame(key);
                    if (jpeg != null) {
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
                    try {
                        Thread.sleep(2_000);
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
                + "<div class=strip><div class=t>☁ <b>" + esc(bot) + "</b> is using <b>" + esc(site) + "</b> in the cloud</div>"
                + (link != null ? "<a class=b href=\"" + esc(link) + "\">Use here</a>" : "") + "</div>"
                + (link != null ? "<p>The page loads here after Use here brings " + esc(site) + " back to this phone. " + esc(bot) + "'s task there moves back with it.</p>"
                : "<p>" + esc(site) + " is in use in the cloud right now; this page waits until it is back on this phone.</p>")
                + "</body></html>";
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;");
    }
}
