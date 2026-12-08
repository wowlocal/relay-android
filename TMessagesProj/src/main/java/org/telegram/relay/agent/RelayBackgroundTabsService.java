package org.telegram.relay.agent;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.IBinder;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import android.util.Log;

import org.relaychat.agent.android.apps.BackgroundTabPages;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.helpers.BackgroundTabs;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.R;
import org.telegram.ui.LaunchActivity;

import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;

/**
 * The background tabs' foreground service (docs relay-background-tabs.md §3, Android): one service, type
 * {@code mediaPlayback} while an audio tab lives and {@code specialUse} while a keepalive tab does (the type follows the
 * tabs with another {@code startForeground}). Started at {@code open} (the tap rule means Relay is in front), stopped
 * with the last tab that needs it. No work of its own: it keeps Relay's process, and so the tabs' pages, running.
 *
 * <ul>
 *   <li>An audio tab: a MediaStyle notification over a {@link MediaSessionCompat} mirrored from the tab's media state
 *       (title, artist, album, artwork; play/pause, next, previous, Stop). <b>No audio focus</b> (Chromium's WebView
 *       takes it when its media plays) and no wake lock.</li>
 *   <li>Only keepalive tabs: "Relay keeps &lt;label&gt; open" with Stop.</li>
 *   <li>{@code START_NOT_STICKY}: tabs never come back after the process ends.</li>
 * </ul>
 */
public class RelayBackgroundTabsService extends Service {
    private static final String TAG = "RelayBgTabs";
    static final String CHANNEL = "relay_background_tabs";
    static final int ID = 0x52424754;
    static final String ACTION_SYNC = "org.relaychat.bgtabs.SYNC";
    static final String ACTION_TOGGLE = "org.relaychat.bgtabs.TOGGLE";
    static final String ACTION_NEXT = "org.relaychat.bgtabs.NEXT";
    static final String ACTION_PREVIOUS = "org.relaychat.bgtabs.PREVIOUS";
    static final String ACTION_STOP = "org.relaychat.bgtabs.STOP";
    /** The Stop button Android 13+ builds from the session's playback state (its custom action). */
    static final String CUSTOM_STOP = "relay.stop";

    static volatile boolean running;
    /** The foreground types now ("mediaPlayback|specialUse"), for the debug state. */
    static volatile String types = "";
    private static volatile RelayBackgroundTabsService instance;
    /** startForeground was called (a started service must call it before it stops, or Android ends the app). */
    private boolean foregrounded;
    private MediaSessionCompat session;
    /** The shown tab (the playing one, else the first audio one, else the first keepalive one). */
    private BackgroundTabs.View shown;
    private String artworkUrl;
    private Bitmap artwork;

    /** Main thread: start, update or stop the service as the tabs need it. */
    static void sync() {
        BackgroundTabs t = RelayBackgroundTabs.tabs();
        boolean needed = t != null && (t.anyAudio() || t.anyKeepalive());
        RelayBackgroundTabsService s = instance;
        if (!needed) {
            if (s != null) s.stopNow();
            return;
        }
        if (s != null) {
            s.update();
            return;
        }
        Context c = ApplicationLoader.applicationContext;
        try {
            Intent i = new Intent(c, RelayBackgroundTabsService.class).setAction(ACTION_SYNC);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable e) {
            // Android 12+ refuses a start from the background: the tab runs without it (and may be cut by the OS).
            Log.w(TAG, "background tabs service: not started: " + e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        running = true;
        session = new MediaSessionCompat(this, "RelayBackgroundTab");
        session.setCallback(new MediaSessionCompat.Callback() {
            @Override
            public void onPlay() {
                act("play");
            }

            @Override
            public void onPause() {
                act("pause");
            }

            @Override
            public void onSkipToNext() {
                act("next");
            }

            @Override
            public void onSkipToPrevious() {
                act("previous");
            }

            @Override
            public void onStop() {
                stopShown();
            }

            @Override
            public void onCustomAction(String action, android.os.Bundle extras) {
                if (CUSTOM_STOP.equals(action)) stopShown();
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null && intent.getAction() != null ? intent.getAction() : ACTION_SYNC;
        // Always startForeground first, whatever happens next (a start that is not followed by it crashes the app).
        if (!goForeground()) {
            stopNow();
            return START_NOT_STICKY;
        }
        BackgroundTabs t = RelayBackgroundTabs.tabs();
        if (t == null || !(t.anyAudio() || t.anyKeepalive())) {
            // The tabs went between the start and now.
            stopNow();
            return START_NOT_STICKY;
        }
        switch (action) {
            case ACTION_TOGGLE:
                act("toggle");
                break;
            case ACTION_NEXT:
                act("next");
                break;
            case ACTION_PREVIOUS:
                act("previous");
                break;
            case ACTION_STOP:
                stopShown();
                break;
            default:
                break;
        }
        return START_NOT_STICKY;
    }

    private void act(String action) {
        BackgroundTabs.View v = shown;
        if (v != null) RelayBackgroundTabs.media(v, action);
    }

    private void stopShown() {
        BackgroundTabs.View v = shown;
        if (v != null) RelayBackgroundTabs.stop(v);
        else RelayBackgroundTabs.stopAll();
    }

    /** The tab the notification shows. */
    private static BackgroundTabs.View pick(BackgroundTabs t) {
        List<BackgroundTabs.View> all = t.views();
        for (BackgroundTabs.View v : all) if (v.playing) return v;
        for (BackgroundTabs.View v : all) if (v.audio) return v;
        for (BackgroundTabs.View v : all) if (v.keepalive) return v;
        return null;
    }

    private boolean goForeground() {
        BackgroundTabs t = RelayBackgroundTabs.tabs();
        boolean audio = t != null && t.anyAudio();
        boolean keepalive = t != null && t.anyKeepalive();
        shown = t != null ? pick(t) : null;
        Notification n = notification(shown, t != null ? t.count() : 0);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                int type = 0;
                if (audio) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
                if (keepalive) {
                    type |= Build.VERSION.SDK_INT >= 34 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE : ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST;
                }
                // Nothing needs it any more: still in the foreground once (a start must be), then it stops.
                if (type == 0) type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
                startForeground(ID, n, type);
            } else {
                startForeground(ID, n);
            }
            foregrounded = true;
            types = (audio ? "mediaPlayback" : "") + (audio && keepalive ? "|" : "") + (keepalive ? "specialUse" : "");
            return true;
        } catch (Throwable e) {
            Log.e(TAG, "background tabs service: startForeground", e);
            return false;
        }
    }

    /** The tabs changed: the type, the notification and the session follow (another startForeground). Main thread. */
    void update() {
        BackgroundTabs t = RelayBackgroundTabs.tabs();
        if (t == null || !(t.anyAudio() || t.anyKeepalive())) {
            stopNow();
            return;
        }
        if (!goForeground()) {
            // The type change was refused (in the background): at least the notification is current.
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            try {
                nm.notify(ID, notification(shown, t.count()));
            } catch (Throwable ignore) {
            }
        }
    }

    private Notification notification(BackgroundTabs.View v, int count) {
        channel(this);
        Intent open = new Intent(this, LaunchActivity.class).setAction(Intent.ACTION_MAIN).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PendingIntent content = PendingIntent.getActivity(this, 0x5242, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = action(ACTION_STOP, 1);
        String app = v != null ? RelayBackgroundTabs.appName(v.owner, v.app) : "Relay";
        if (v != null && v.audio) {
            String title = v.media != null ? Util.str(v.media, "title") : null;
            String artist = v.media != null ? Util.str(v.media, "artist") : null;
            String album = v.media != null ? Util.str(v.media, "album") : null;
            boolean next = canDo(v, "next");
            boolean previous = canDo(v, "previous");
            mirror(v, title, artist, album, next, previous);
            int[] compact = previous && next ? new int[]{0, 1, 2} : previous || next ? new int[]{0, 1} : new int[]{0};
            Notification.MediaStyle style = new Notification.MediaStyle()
                    .setMediaSession((android.media.session.MediaSession.Token) session.getSessionToken().getToken())
                    .setShowActionsInCompactView(compact);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
            b.setSmallIcon(R.drawable.player)
                    .setContentTitle(title != null && !title.isEmpty() ? title : v.label)
                    .setContentText(artist != null && !artist.isEmpty() ? artist + " · " + app : app + " · " + v.label)
                    .setSubText(count > 1 ? count + " background tabs" : null)
                    .setContentIntent(content)
                    .setOngoing(true)
                    .setShowWhen(false)
                    .setCategory(Notification.CATEGORY_TRANSPORT)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setStyle(style)
                    .setDeleteIntent(action(ACTION_STOP, 5));
            if (previous) b.addAction(new Notification.Action.Builder(R.drawable.ic_action_previous, "Previous", action(ACTION_PREVIOUS, 2)).build());
            b.addAction(new Notification.Action.Builder(v.playing ? R.drawable.ic_action_pause : R.drawable.ic_action_play,
                    v.playing ? "Pause" : "Play", action(ACTION_TOGGLE, 3)).build());
            if (next) b.addAction(new Notification.Action.Builder(R.drawable.ic_action_next, "Next", action(ACTION_NEXT, 4)).build());
            b.addAction(new Notification.Action.Builder(R.drawable.msg_cancel, "Stop", stop).build());
            Bitmap art = artworkFor(v);
            if (art != null) b.setLargeIcon(art);
            return b.build();
        }
        // No audio tab shown: the media session goes quiet (no stale player in the system's controls).
        try {
            if (session.isActive()) session.setActive(false);
        } catch (Throwable ignore) {
        }
        String label = v != null ? v.label : "a page";
        androidx.core.app.NotificationCompat.Builder b = new androidx.core.app.NotificationCompat.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.notification)
                .setContentTitle("Relay keeps " + label + " open")
                .setContentText(count > 1 ? app + " · " + count + " background tabs" : app + " · background tab")
                .setContentIntent(content)
                .setOngoing(true)
                .setShowWhen(false)
                .setPriority(androidx.core.app.NotificationCompat.PRIORITY_LOW)
                .addAction(R.drawable.msg_cancel, "Stop", stop);
        return b.build();
    }

    /** The session mirrors the tab's media (no audio focus: the WebView has it). */
    /** The page registered a Media Session handler for it ({@code media.actions}). */
    private static boolean canDo(BackgroundTabs.View v, String action) {
        if (v.media == null || !v.media.has("actions") || !v.media.get("actions").isJsonArray()) return false;
        for (com.google.gson.JsonElement e : v.media.getAsJsonArray("actions")) if (action.equals(e.getAsString())) return true;
        return false;
    }

    private void mirror(BackgroundTabs.View v, String title, String artist, String album, boolean next, boolean previous) {
        try {
            MediaMetadataCompat.Builder m = new MediaMetadataCompat.Builder()
                    .putString(MediaMetadataCompat.METADATA_KEY_TITLE, title != null && !title.isEmpty() ? title : v.label)
                    .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist != null ? artist : "")
                    .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, album != null ? album : "");
            long duration = v.media != null ? Math.round(Util.real(v.media, "duration", 0) * 1000) : 0;
            if (duration > 0) m.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, duration);
            Bitmap art = artworkFor(v);
            if (art != null) m.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art);
            session.setMetadata(m.build());
            long position = v.media != null ? Math.round(Util.real(v.media, "position", 0) * 1000) : 0;
            long actions = PlaybackStateCompat.ACTION_PLAY | PlaybackStateCompat.ACTION_PAUSE | PlaybackStateCompat.ACTION_PLAY_PAUSE
                    | PlaybackStateCompat.ACTION_STOP;
            if (next) actions |= PlaybackStateCompat.ACTION_SKIP_TO_NEXT;
            if (previous) actions |= PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS;
            // Android 13+ draws the media controls from this state, not from the notification's actions: Stop is a
            // custom action there.
            session.setPlaybackState(new PlaybackStateCompat.Builder()
                    .setState(v.playing ? PlaybackStateCompat.STATE_PLAYING : PlaybackStateCompat.STATE_PAUSED, position, v.playing ? 1f : 0f)
                    .setActions(actions)
                    .addCustomAction(new PlaybackStateCompat.CustomAction.Builder(CUSTOM_STOP, "Stop", R.drawable.msg_cancel).build())
                    .build());
            session.setActive(true);
        } catch (Throwable e) {
            Log.w(TAG, "media session", e);
        }
    }

    /** The artwork, fetched once per address off the main thread (the notification is posted again when it arrives). */
    private Bitmap artworkFor(BackgroundTabs.View v) {
        final String url = v.media != null ? Util.str(v.media, "artwork") : null;
        if (url == null || !(url.startsWith("https://") || url.startsWith("http://"))) return null;
        if (url.equals(artworkUrl)) return artwork;
        artworkUrl = url;
        artwork = null;
        BackgroundTabPages.work(() -> {
            Bitmap b = fetch(url);
            RelayMain.post(() -> {
                if (instance == RelayBackgroundTabsService.this && url.equals(artworkUrl) && b != null) {
                    artwork = b;
                    update();
                }
            });
        });
        return null;
    }

    private static Bitmap fetch(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(5_000);
            c.setReadTimeout(5_000);
            if (c.getResponseCode() != 200 || c.getContentLength() > 2_000_000) return null;
            try (InputStream in = c.getInputStream()) {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inSampleSize = 1;
                Bitmap b = BitmapFactory.decodeStream(in, null, o);
                if (b == null) return null;
                int side = Math.max(b.getWidth(), b.getHeight());
                if (side > 512) {
                    float s = 512f / side;
                    Bitmap scaled = Bitmap.createScaledBitmap(b, Math.max(1, Math.round(b.getWidth() * s)), Math.max(1, Math.round(b.getHeight() * s)), true);
                    if (scaled != b) b.recycle();
                    return scaled;
                }
                return b;
            }
        } catch (Throwable e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private PendingIntent action(String action, int request) {
        Intent i = new Intent(this, RelayBackgroundTabsService.class).setAction(action);
        return PendingIntent.getService(this, 0x5242 + request, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    static void channel(Context c) {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm.getNotificationChannel(CHANNEL) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Background tabs", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Bot apps' pages Relay keeps open: music playing, a session kept");
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    void stopNow() {
        if (!foregrounded) {
            // Started but not in the foreground yet: Android requires startForeground before the stop.
            try {
                Notification n = notification(null, 0);
                if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                else startForeground(ID, n);
                foregrounded = true;
            } catch (Throwable ignore) {
            }
        }
        if (instance == this) instance = null;
        running = false;
        types = "";
        try {
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
        } catch (Throwable ignore) {
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        running = false;
        types = "";
        if (instance == this) instance = null;
        try {
            session.setActive(false);
            session.release();
        } catch (Throwable ignore) {
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
