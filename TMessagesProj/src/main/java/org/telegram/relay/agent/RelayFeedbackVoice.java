package org.telegram.relay.agent;

import android.Manifest;
import android.app.Activity;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Base64;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.relaychat.agent.control.AgentDialogFeedback;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MediaController;
import org.telegram.messenger.R;
import org.telegram.messenger.voip.VoIPService;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.PermissionRequest;

import java.io.File;
import java.io.FileInputStream;
import java.util.Locale;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

/** Owns a private local draft only for as long as the feedback alert is open. */
final class RelayFeedbackVoice extends LinearLayout {
    static final int VIEW_ID = View.generateViewId();
    private final EditTextBoldCursor comment;
    private final TextView label;
    private final ImageButton action, remove;
    private final int accent, destructive;
    private MediaRecorder recorder;
    private MediaPlayer player;
    private File file;
    private static boolean sweptDrafts;
    private final File drafts;
    private boolean waiting, recording, closed, sending;
    private int permissionAttempt;
    private final Activity host;
    private long started;
    private int duration;
    private String data;
    private View send;
    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (closed) return;
            if (recording) {
                duration = (int) (SystemClock.elapsedRealtime() - started);
                if (duration >= 60000) { finishCapture(); return; }
            }
            if (recording || player != null) {
                updateTime();
                postDelayed(this, 160);
            }
        }
    };

    RelayFeedbackVoice(Activity host, EditTextBoldCursor field, Theme.ResourcesProvider colors) {
        super(host);
        this.host = host;
        drafts = new File(host.getCacheDir(), "relay-feedback-voice");
        // Constructed on the UI thread. Sweep only on the first alert in this
        // process so opening another alert never erases a live draft.
        if (!sweptDrafts) {
            sweptDrafts = true;
            File[] stale = drafts.listFiles();
            if (stale != null) {
                for (File old : stale) {
                    if (old.isFile() && old.getName().startsWith("relay-feedback-") && old.getName().endsWith(".m4a")) {
                        old.delete();
                    }
                }
            }
        }
        setId(VIEW_ID);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        setSaveEnabled(false);
        comment = field;
        accent = Theme.getColor(Theme.key_dialogButton, colors);
        destructive = Theme.getColor(Theme.key_text_RedBold, colors);
        label = new TextView(host);
        label.setTag("relay-feedback-time");
        label.setTextSize(15);
        label.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, colors));
        label.setGravity(Gravity.CENTER_VERTICAL);
        label.setSingleLine(true);
        action = button(host, "relay-feedback-voice");
        remove = button(host, "relay-feedback-remove-voice");
        remove.setImageResource(R.drawable.msg_delete);
        remove.setColorFilter(destructive);
        remove.setContentDescription(getString(R.string.RelayFeedbackDiscard));
        addView(field, new LayoutParams(0, dp(48), 1f));
        addView(label, new LayoutParams(0, dp(48), 1f));
        addView(action, new LayoutParams(dp(46), dp(48)));
        addView(remove, new LayoutParams(dp(46), dp(48)));
        action.setOnClickListener(v -> {
            if (waiting || sending || closed) return;
            if (recording) finishCapture();
            else if (player != null) stopPlayback();
            else if (data != null) play();
            else requestRecording();
        });
        remove.setOnClickListener(v -> {
            if (!sending) { discard(); render(); }
        });
        field.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence t, int s, int c, int a) {}
            @Override public void onTextChanged(CharSequence t, int s, int b, int c) {}
            @Override public void afterTextChanged(Editable s) { render(); }
        });
        render();
    }

    private ImageButton button(Activity host, String tag) {
        ImageButton b = new ImageButton(host);
        b.setBackground(Theme.createSelectorDrawable(Theme.multAlpha(accent, .12f), 1));
        b.setTag(tag);
        return b;
    }

    void bindButton(View button) {
        this.send = button;
        render();
    }

    boolean busy() { return waiting || recording; }
    boolean permissionPending() { return waiting && !closed; }
    String encoded() { return data; }

    void setSending(boolean value) {
        sending = value;
        if (value) stopPlayback();
        render();
    }

    private void updateTime() {
        int ms = duration;
        if (player != null) {
            try { ms = player.getCurrentPosition(); } catch (IllegalStateException ignored) {}
        }
        int sec = Math.max(0, Math.min(60, ms / 1000));
        label.setText(getString(recording ? R.string.RelayFeedbackRecording : R.string.RelayFeedbackAudio)
                + "  " + String.format(Locale.ROOT, "%d:%02d", sec / 60, sec % 60) + (recording ? " / 1:00" : ""));
    }

    private void render() {
        if (closed) return;
        boolean active = recording || data != null;
        comment.setVisibility(active ? GONE : VISIBLE);
        comment.setEnabled(!sending && !waiting);
        label.setVisibility(active ? VISIBLE : GONE);
        remove.setVisibility(data == null ? GONE : VISIBLE);
        remove.setEnabled(!sending);
        if (send != null) send.setEnabled(!sending && !busy());
        boolean available = !waiting && !sending && (active || comment.getText().toString().trim().isEmpty());
        action.setEnabled(available);
        action.setAlpha(available ? 1f : .45f);
        if (recording || player != null) {
            GradientDrawable stop = new GradientDrawable();
            stop.setSize(dp(17), dp(17));
            stop.setCornerRadius(dp(4));
            stop.setColor(recording ? destructive : accent);
            action.clearColorFilter();
            action.setImageDrawable(stop);
            action.setContentDescription(getString(R.string.RelayFeedbackStop));
        } else {
            action.setImageResource(data != null ? R.drawable.ic_action_play : R.drawable.input_mic);
            action.setColorFilter(accent);
            action.setContentDescription(getString(data != null ? R.string.RelayFeedbackPlay : R.string.RelayFeedbackRecord));
        }
        updateTime();
    }

    private void requestRecording() {
        if (!comment.getText().toString().trim().isEmpty()) return;
        if (VoIPService.getSharedInstance() != null || MediaController.getInstance().isRecordingAudio()) {
            showError(R.string.RelayFeedbackBusy); return;
        }
        AndroidUtilities.hideKeyboard(comment);
        if (PermissionRequest.hasPermission(Manifest.permission.RECORD_AUDIO)) {
            beginCapture();
            return;
        }
        waiting = true;
        final int request = ++permissionAttempt;
        render();
        PermissionRequest.requestPermission(Manifest.permission.RECORD_AUDIO, allowed -> {
            if (request != permissionAttempt || closed || !isAttachedToWindow()) return;
            if (allowed) {
                recordWhenActive(request, 5);
            } else {
                waiting = false;
                render();
                showError(R.string.RelayFeedbackNoMic);
            }
        });
    }

    private boolean foreground() {
        return !closed && isAttachedToWindow() && isShown() && hasWindowFocus() && getWindowVisibility() == VISIBLE
                && !host.isFinishing() && !host.isDestroyed() && !org.telegram.messenger.ApplicationLoader.mainInterfacePaused;
    }

    private void recordWhenActive(int request, int retries) {
        if (request != permissionAttempt || closed || !waiting) return;
        // The permission dialog can still own the window for a few frames.
        if (!foreground() && retries > 0 && getWindowVisibility() == VISIBLE) {
            postDelayed(() -> recordWhenActive(request, retries - 1), 100);
            return;
        }
        waiting = false;
        render();
        if (foreground()) beginCapture();
    }

    private void beginCapture() {
        if (!foreground()) return;
        if (VoIPService.getSharedInstance() != null || MediaController.getInstance().isRecordingAudio()) {
            showError(R.string.RelayFeedbackBusy); return;
        }
        try {
            if (!drafts.isDirectory() && !drafts.mkdirs()) throw new java.io.IOException();
            file = File.createTempFile("relay-feedback-", ".m4a", drafts);
            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioChannels(1);
            recorder.setAudioSamplingRate(24000);
            recorder.setAudioEncodingBitRate(32000);
            recorder.setMaxDuration(60000);
            recorder.setMaxFileSize(AgentDialogFeedback.MAX_VOICE_BYTES);
            recorder.setOutputFile(file.getAbsolutePath());
            recorder.setOnInfoListener((r, what, extra) -> {
                if (r == recorder && (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED
                        || what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED)) finishCapture();
            });
            recorder.setOnErrorListener((r, what, extra) -> {
                if (r == recorder) { discard(); render(); showError(R.string.RelayFeedbackRecordFailed); }
            });
            recorder.prepare();
            recorder.start();
            recording = true;
            duration = 0;
            started = SystemClock.elapsedRealtime();
            post(tick);
        } catch (Exception failure) {
            discard();
            showError(R.string.RelayFeedbackRecordFailed);
        }
        render();
    }

    private void finishCapture() {
        if (!recording || closed) return;
        recording = false;
        removeCallbacks(tick);
        try {
            recorder.stop();
            recorder.release();
            recorder = null;
            duration = (int)(SystemClock.elapsedRealtime() - started);
            long count = file.length();
            if (duration < 350 || count < 1 || count > AgentDialogFeedback.MAX_VOICE_BYTES) throw new IllegalStateException();
            byte[] bytes = new byte[(int)count];
            try (java.io.DataInputStream in = new java.io.DataInputStream(new FileInputStream(file))) {
                in.readFully(bytes);
            }
            data = Base64.encodeToString(bytes, Base64.NO_WRAP);
        } catch (Exception failure) {
            discard();
            showError(R.string.RelayFeedbackRecordFailed);
        }
        render();
    }

    private void play() {
        if (file == null || VoIPService.getSharedInstance() != null) {
            showError(R.string.RelayFeedbackBusy);return;
        }
        try {
            player = new MediaPlayer();
            player.setDataSource(file.getAbsolutePath());
            player.setOnCompletionListener(p -> { if (p == player) stopPlayback(); });
            player.setOnErrorListener((p, what, extra) -> {
                if (p == player) { stopPlayback(); showError(R.string.RelayFeedbackPlayFailed); }
                return true;
            });
            player.prepare();
            player.start();
            render();
            post(tick);
        } catch (Exception failure) {
            stopPlayback();
            showError(R.string.RelayFeedbackPlayFailed);
        }
    }

    private void stopPlayback() {
        removeCallbacks(tick);
        if (player != null) {
            player.release();
            player = null;
        }
        render();
    }

    private void showError(int message) {
        if (data != null) {
            android.widget.Toast.makeText(getContext(), getString(message), android.widget.Toast.LENGTH_SHORT).show();
        } else comment.setError(getString(message));
    }

    private void discard() {
        stopPlayback();
        recording = false;
        data = null;
        duration = 0;
        if (recorder != null) {
            try { recorder.release(); } catch (RuntimeException ignored) {}
            recorder = null;
        }
        if (file != null) {
            file.delete();
            file = null;
        }
    }

    void close() {
        closed = true;
        discard();
    }

    @Override public void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility != VISIBLE) {
            permissionAttempt++;
            if (waiting) { waiting = false; render(); }
            if (recording) finishCapture();
            if (player != null) stopPlayback();
        }
    }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        close();
    }
}
