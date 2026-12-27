package org.telegram.relay.bridge;

import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;

import org.telegram.messenger.ApplicationLoader;
import org.telegram.SQLite.SQLiteDatabase;
import org.telegram.messenger.MediaDataController;
import org.telegram.messenger.MessagesStorage;
import org.telegram.relay.RelayConfig;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.mattermost.model.FileInfo;
import org.telegram.relay.mattermost.model.Post;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Polish 1: videos from other clients. Mattermost stores no video dimensions, duration or preview, so Telegram showed
 * such a video as a default-size bubble without a frame or a time. The bridge probes each unknown video once with
 * {@link MediaMetadataRetriever} over HTTP ({@code GET /files/{id}} with the session token; the retriever reads the
 * container header with range requests, not the whole file): width/height (rotation applied), duration and a frame
 * (JPEG, at most 320 px) under {@code files/relay-video/<account>/}. The result is kept like the sender's own values
 * ({@code kv video:<id>} = {@code w,h,duration}, as the write path stores them) and the post is re-sent as an edit, so
 * the open chat redraws the bubble with its size, time and thumbnail ({@code 'm'} thumb served from the local frame).
 *
 * <p>Songs are read the same way: duration, title and performer ({@code kv audio:<id>}, JSON).
 */
final class RelayMediaProbe {
    private static final String TAG = RelayConfig.TAG_BRIDGE;
    private static final String KV_SONGS = "songs_v1";
    private static final int THUMB_SIDE = 320;
    private static final long REEMIT_DELAY_MS = 1500;
    private static final java.util.List<String> AUDIO_EXTENSIONS = java.util.Arrays.asList("mp3", "m4a", "aac", "flac", "wav", "ogg", "oga", "opus");

    private static final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "RelayMediaProbe");
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });
    private static final Set<String> scheduled = Collections.synchronizedSet(new HashSet<String>());

    private RelayMediaProbe() {
    }

    static boolean isVideo(FileInfo file) {
        String mime = file == null || file.mimeType == null ? "" : file.mimeType.trim().toLowerCase(java.util.Locale.ROOT);
        return mime.startsWith("video/");
    }

    /** By mime type, else by extension: Mattermost has no mime type for some audio files. */
    static boolean isAudio(FileInfo file) {
        String mime = file == null || file.mimeType == null ? "" : file.mimeType.trim().toLowerCase(java.util.Locale.ROOT);
        String ext = file == null || file.extension == null ? "" : file.extension.toLowerCase(java.util.Locale.ROOT);
        return mime.startsWith("audio/") || !mime.startsWith("video/") && AUDIO_EXTENSIONS.contains(ext);
    }

    /** Keeps what is known about a song (from its tags, or from this app's sender). */
    static void rememberAudio(RelayAccount account, String fileId, double duration, String title, String performer) {
        JsonObject known = new JsonObject();
        known.addProperty("duration", duration);
        known.addProperty("title", title);
        known.addProperty("performer", performer);
        account.db().putKv("audio:" + fileId, known.toString());
    }

    /** The song attribute of an audio file, with its duration and tags once they are known. */
    static TLRPC.TL_documentAttributeAudio audioAttribute(RelayAccount account, FileInfo file) {
        TLRPC.TL_documentAttributeAudio audio = new TLRPC.TL_documentAttributeAudio();
        String known = account.db().kv("audio:" + file.id);
        if (known != null) {
            JsonObject o = JsonParser.parseString(known).getAsJsonObject();
            audio.duration = o.get("duration").getAsDouble();
            if (o.has("title") && !o.get("title").isJsonNull()) {
                audio.title = o.get("title").getAsString();
                audio.flags |= TLObject.FLAG_0;
            }
            if (o.has("performer") && !o.get("performer").isJsonNull()) {
                audio.performer = o.get("performer").getAsString();
                audio.flags |= TLObject.FLAG_1;
            }
        }
        return audio;
    }

    /** Once per account: builds without songs kept them among the shared files and Music as empty, so both lists are asked for again. */
    static void migrateSharedMedia(RelayAccount account) {
        if (account.db().kv(KV_SONGS) != null) {
            return;
        }
        final MessagesStorage storage = MessagesStorage.getInstance(account.account);
        storage.getStorageQueue().postRunnable(() -> {
            try {
                SQLiteDatabase db = storage.getDatabase();
                String songsAndFiles = " WHERE type IN (" + MediaDataController.MEDIA_FILE + ", " + MediaDataController.MEDIA_MUSIC + ")";
                for (String table : new String[]{"media_v4", "media_holes_v2", "media_topics", "media_holes_topics"}) {
                    db.executeFast("DELETE FROM " + table + songsAndFiles).stepThis().dispose();
                }
                for (String table : new String[]{"media_counts_v2", "media_counts_topics"}) {
                    db.executeFast("UPDATE " + table + " SET old = 1" + songsAndFiles).stepThis().dispose();
                }
                account.db().putKv(KV_SONGS, "1");
            } catch (Throwable t) {
                RelayConfig.logError(TAG, "shared media migration", t);
            }
        });
    }

    /** Probes a video or a song of {@code post} once when the bridge knows nothing about it yet. */
    static void schedule(RelayAccount account, Post post, FileInfo file) {
        final boolean audio = isAudio(file);
        if (account == null || post == null || !audio && !isVideo(file) || account.db().kv((audio ? "audio:" : "video:") + file.id) != null) {
            return;
        }
        String key = account.account + ":" + file.id;
        if (!scheduled.add(key)) {
            return;
        }
        final String channelId = post.channelId;
        final String postId = post.id;
        executor.execute(() -> {
            long started = System.currentTimeMillis();
            String result = probe(account, file, audio);
            RelayConfig.log(TAG, "media probe " + file.id + " (" + file.name + "): " + result + " in " + (System.currentTimeMillis() - started) + " ms");
            if (result.startsWith("ok")) {
                RelayLive live = RelayLive.peek(account);
                if (live != null) {
                    live.bridge.postDelayed(() -> live.reemitPost(channelId, postId), REEMIT_DELAY_MS);
                }
            }
        });
    }

    private static String probe(RelayAccount account, FileInfo file, boolean audio) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            Map<String, String> headers = new HashMap<>();
            headers.put("Authorization", "Bearer " + account.session.token);
            retriever.setDataSource(account.session.serverUrl + "/api/v4/files/" + file.id, headers);
            if (audio) {
                double duration = parse(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)) / 1000.0;
                rememberAudio(account, file.id, duration, retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST));
                return "ok, song of " + duration + " s";
            }
            int w = parse(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            int h = parse(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            int rotation = parse(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION));
            long durationMs = parse(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            if (rotation == 90 || rotation == 270) {
                int t = w;
                w = h;
                h = t;
            }
            if (w <= 0 || h <= 0) {
                account.db().putKv("video:" + file.id, "0,0," + Math.round(durationMs / 1000.0)); // not probed again
                return "no video track";
            }
            Bitmap frame = retriever.getFrameAtTime(Math.min(1_000_000L, durationMs * 500L), MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (frame != null) {
                int[] size = RelayFiles.fit(frame.getWidth(), frame.getHeight(), THUMB_SIDE);
                Bitmap scaled = Bitmap.createScaledBitmap(frame, size[0], size[1], true);
                ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
                scaled.compress(Bitmap.CompressFormat.JPEG, 80, jpeg);
                File out = thumbnailFile(account, file.id);
                out.getParentFile().mkdirs();
                try (FileOutputStream stream = new FileOutputStream(out)) {
                    stream.write(jpeg.toByteArray());
                }
                if (scaled != frame) {
                    scaled.recycle();
                }
                frame.recycle();
            }
            int seconds = (int) Math.max(1, Math.round(durationMs / 1000.0));
            account.db().putKv("video:" + file.id, w + "," + h + "," + seconds);
            return "ok " + w + "x" + h + " " + seconds + " s" + (frame != null ? " + thumbnail" : "");
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "media probe " + file.id, t);
            return "failed: " + t;
        } finally {
            try {
                retriever.release();
            } catch (Throwable ignore) {
            }
        }
    }

    private static int parse(String value) {
        try {
            return value == null ? 0 : Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static File thumbnailFile(RelayAccount account, String fileId) {
        return new File(new File(ApplicationLoader.getFilesDirFixed(), "relay-video/" + account.account), fileId + ".jpg");
    }

    /** The probed frame of a video file (JPEG), or null. */
    static byte[] thumbnail(RelayAccount account, String fileId) {
        File file = thumbnailFile(account, fileId);
        if (!file.isFile()) {
            return null;
        }
        try (java.io.FileInputStream in = new java.io.FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) file.length());
            byte[] buffer = new byte[16 * 1024];
            int n;
            while ((n = in.read(buffer)) > 0) {
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    /** Dimensions of the probed frame, or null (for the document's {@code 'm'} thumb size). */
    static int[] thumbnailSize(RelayAccount account, String fileId, int w, int h) {
        if (!thumbnailFile(account, fileId).isFile() || w <= 0 || h <= 0) {
            return null;
        }
        return RelayFiles.fit(w, h, THUMB_SIDE);
    }
}
