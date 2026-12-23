package org.telegram.relay.agent;

import android.app.Activity;
import android.os.Build;
import android.os.SystemClock;
import android.graphics.drawable.StateListDrawable;
import android.content.res.ColorStateList;
import android.content.DialogInterface;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.LinearLayout;
import android.widget.RadioGroup;
import android.widget.RadioButton;

import com.google.gson.JsonObject;

import org.relaychat.agent.control.AgentDialogFeedback;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.messenger.browser.Browser;
import org.telegram.relay.RelayConfig;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.account.RelayDatabase;
import org.telegram.relay.mattermost.model.User;
import org.telegram.relay.mattermost.MattermostClient;
import org.telegram.ui.ActionBar.ActionBarMenuItem;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.EditTextBoldCursor;
import org.telegram.ui.Components.LayoutHelper;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** The chat and the otter's sheet both use ChatActivity's overflow menu. */
public final class RelayDialogFeedback {
    private static final int MENU_ID = 0x52a7a14;

    public static boolean eligible(ChatActivity chat) {
        long dialog = chat.getDialogId();
        if (!RelayConfig.ENABLED || dialog <= 0 || chat.isInPreviewMode()
                || chat.getThreadId() < 0 || chat.getThreadId() > Integer.MAX_VALUE) return false;
        // RelayUsers deliberately maps real Mattermost bots as ordinary Telegram users.
        // Look up this account's cached DM partner, including agents without forum tabs.
        RelayAccount account = RelayAccount.get(chat.getCurrentAccount());
        if (account == null) return false;
        try {
            String id = account.db().mmId(RelayDatabase.KIND_USER, dialog);
            if (id == null || id.equals(account.session.userId) || RelayAccount.isSynthetic(id)) return false;
            User partner = account.cachedUser(id);
            return partner != null && id.equals(partner.id) && partner.isBot && partner.deleteAt == 0;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    public static void addToMenu(ChatActivity chat, ActionBarMenuItem menu) {
        if (eligible(chat)) {
            menu.lazilyAddSubItem(MENU_ID, R.drawable.msg_message, text(R.string.RelayFeedbackMenu));
        }
    }

    public static boolean handle(ChatActivity chat, int id) {
        if (id != MENU_ID || !RelayConfig.ENABLED) return false;
        show(chat, false);
        return true;
    }

    private static void show(ChatActivity chat, boolean screenshot) {
        if (!eligible(chat) || chat.isFinished || chat.getVisibleDialog() != null) return;
        Activity host = chat.getParentActivity();
        RelayAccount account = RelayAccount.get(chat.getCurrentAccount());
        if (host != null && account != null) {
            new RelayDialogFeedback(chat, account).confirm(host, screenshot);
        }
    }

    /** Only the system event is observed. No image, clipboard or media library access. */
    public static Runnable observe(ChatActivity chat) {
        if (Build.VERSION.SDK_INT < 34 || !eligible(chat) || chat.getParentActivity() == null) return null;
        return Capture.register(chat, chat.getParentActivity());
    }

    @android.annotation.TargetApi(34)
    private static final class Capture implements Activity.ScreenCaptureCallback {
        private final ChatActivity chat;
        private long last;
        private boolean registered;

        private Capture(ChatActivity chat) {
            this.chat = chat;
        }

        static Runnable register(ChatActivity chat, Activity activity) {
            Capture callback = new Capture(chat);
            try {
                activity.registerScreenCaptureCallback(activity.getMainExecutor(), callback);
                callback.registered = true;
            } catch (IllegalStateException | SecurityException unavailable) {
                return null;  // the manual menu stays available
            }
            return () -> {
                if (!callback.registered) return;
                callback.registered = false;
                try {
                    activity.unregisterScreenCaptureCallback(callback);
                } catch (IllegalStateException | IllegalArgumentException | SecurityException ignored) {
                    // The activity already detached.
                }
            };
        }

        @Override public void onScreenCaptured() {
            if (!registered || chat.isPaused() || !chat.isFullyVisible || !chat.isLastFragment()
                    || chat.getFragmentView() == null || !chat.getFragmentView().isShown()
                    || !chat.getFragmentView().hasWindowFocus() || chat.hasShownFullyVisibleSheet()
                    || (chat.getHeaderItem() != null && chat.getHeaderItem().isSubMenuShowing())
                    || (chat.getActionBar() != null && (chat.getActionBar().isSearchFieldVisible() || chat.getActionBar().isActionModeShowed()))
                    || (RelayAgentSheet.isInFront() && RelayAgentSheet.chat() != chat)) return;
            long now = SystemClock.elapsedRealtime();
            if (now - last < 1000) return;
            last = now;
            show(chat, true);
        }
    }

    private final ChatActivity chat;
    private final RelayAccount account;
    private final long dialogId;
    private final long threadId;
    private AgentDialogFeedback.Kind previousKind;
    private String previousText;
    private String requestId;
    private boolean sending;

    private RelayDialogFeedback(ChatActivity chat, RelayAccount account) {
        this.chat = chat;
        this.account = account;
        this.dialogId = chat.getDialogId();
        this.threadId = chat.getThreadId();
    }

    private static String text(int resource) {
        return LocaleController.getString(resource);
    }

    private boolean current() {
        return !chat.isFinished && chat.getParentActivity() != null && chat.getDialogId() == dialogId
                && chat.getThreadId() == threadId && chat.getCurrentAccount() == account.account
                && RelayAccount.get(account.account) == account;
    }

    private RadioButton option(Activity host, int label) {
        Theme.ResourcesProvider colors = chat.getResourceProvider();
        RadioButton option = new RadioButton(host);
        option.setId(View.generateViewId());
        option.setText(text(label));
        option.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        option.setGravity(Gravity.CENTER);
        option.setButtonDrawable(null);
        option.setPadding(0, 0, 0, 0);
        StateListDrawable background = new StateListDrawable();
        background.addState(new int[]{android.R.attr.state_checked}, Theme.createRoundRectDrawable(AndroidUtilities.dp(9),
                Theme.getColor(Theme.key_dialogButton, colors)));
        option.setBackground(background);
        option.setTextColor(new ColorStateList(new int[][]{{android.R.attr.state_checked}, {}}, new int[]{
                Theme.getColor(Theme.key_dialogBackground, colors), Theme.getColor(Theme.key_dialogTextBlack, colors)}));
        return option;
    }

    private void confirm(Activity host, boolean screenshot) {
        LinearLayout input = new LinearLayout(host);
        input.setOrientation(LinearLayout.VERTICAL);
        input.setPadding(AndroidUtilities.dp(20), 0, AndroidUtilities.dp(20), 0);
        input.setFocusableInTouchMode(true);
        RadioGroup options = new RadioGroup(host);
        options.setOrientation(RadioGroup.HORIZONTAL);
        options.setBackground(Theme.createRoundRectDrawable(AndroidUtilities.dp(10),
                Theme.getColor(Theme.key_dialogBackgroundGray, chat.getResourceProvider())));
        RadioButton issue = option(host, R.string.RelayFeedbackProblem);
        RadioButton positive = option(host, R.string.RelayFeedbackPositive);
        options.addView(issue, new RadioGroup.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1));
        options.addView(positive, new RadioGroup.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1));
        options.check(issue.getId());
        input.addView(options, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48));
        EditTextBoldCursor field = new EditTextBoldCursor(host);
        field.setHint(text(R.string.RelayFeedbackComment));
        field.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        field.setTextColor(Theme.getColor(Theme.key_dialogTextBlack, chat.getResourceProvider()));
        field.setHintTextColor(Theme.getColor(Theme.key_dialogTextHint, chat.getResourceProvider()));
        field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        field.setSingleLine(true);
        field.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        field.setSaveEnabled(false);
        field.setTag("relay-feedback-comment");
        input.addView(field, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 48, 0, 8, 0, 0));
        String warning = text(threadId == 0 ? R.string.RelayFeedbackPrompt : R.string.RelayFeedbackTopicPrompt)
                + (screenshot ? " " + text(R.string.RelayFeedbackNoImage) : "");
        AndroidUtilities.hideKeyboard(chat.getFragmentView());
        AlertDialog dialog = new AlertDialog.Builder(host, chat.getResourceProvider())
                .setTitle(text(R.string.RelayFeedbackTitle))
                .setMessage(warning)
                .setView(input)
                .setNegativeButton(text(R.string.Cancel), (d, which) -> d.dismiss())
                .setPositiveButton(text(R.string.Send), (d, which) -> send((AlertDialog) d, field, issue, positive, warning))
                .create();
        dialog.setDismissDialogByButtons(false);
        chat.showDialog(dialog);
        input.requestFocus();
    }

    private void send(AlertDialog dialog, EditTextBoldCursor field, RadioButton issue, RadioButton positive, String warning) {
        if (sending || !current()) return;
        String comment = field.getText().toString().trim();
        if (!AgentDialogFeedback.validComment(comment)) {
            field.setError(text(R.string.RelayFeedbackTooLong));
            return;
        }
        AgentDialogFeedback.Kind kind = positive.isChecked() ? AgentDialogFeedback.Kind.POSITIVE : AgentDialogFeedback.DEFAULT_KIND;
        if (kind != previousKind || !comment.equals(previousText)) requestId = UUID.randomUUID().toString();
        previousText = comment;
        previousKind = kind;
        final String id = requestId;
        sending = true;
        AndroidUtilities.hideKeyboard(field);
        field.setEnabled(false);
        issue.setEnabled(false);
        positive.setEnabled(false);
        View cancel = dialog.getButton(DialogInterface.BUTTON_NEGATIVE);
        cancel.setEnabled(false);
        dialog.setCancelable(false);
        Browser.Progress progress = dialog.makeButtonLoading(DialogInterface.BUTTON_POSITIVE, false, false);
        progress.init();
        new Thread(() -> {
            int error = submit(id, kind, comment);
            RelayMain.post(() -> {
                sending = false;
                progress.end();
                if (!dialog.isShowing()) return;
                if (!current()) {
                    dialog.dismiss();
                } else if (error == 0) {
                    dialog.dismiss();
                    BulletinFactory.of(chat).createSimpleBulletin(R.raw.done, text(R.string.RelayFeedbackSent)).show();
                } else {
                    field.setEnabled(true);
                    issue.setEnabled(true);
                    positive.setEnabled(true);
                    cancel.setEnabled(true);
                    dialog.setCancelable(true);
                    dialog.setMessage(text(error) + "\n\n" + warning);
                }
            });
        }, "relay-feedback").start();
    }

    /** No message text, account details, log excerpts or browser state go into the request. */
    private int submit(String id, AgentDialogFeedback.Kind kind, String comment) {
        try {
            RelayAgentModelClient.SheetTarget target = RelayAgentModelClient.sheetTarget(account.account, dialogId, threadId);
            if (target == null || RelayAccount.get(account.account) != account) return R.string.RelayFeedbackUnavailable;
            JsonObject body = AgentDialogFeedback.request(id, target.bot.channelId, threadId, target.root, kind, comment);
            if (body == null) return R.string.RelayFeedbackUnmapped;
            MattermostClient.PluginResponse response = account.client.pluginRaw("POST", "org.relaychat.browser",
                    "v2/dialog-feedback", body.toString().getBytes(StandardCharsets.UTF_8), 12_000);
            if (AgentDialogFeedback.acknowledged(response.statusCode, response.body)) return 0;
            if (response.statusCode == 403 || response.statusCode == 404) return R.string.RelayFeedbackUnavailable;
            if (response.statusCode == 429) return R.string.RelayFeedbackRateLimit;
        } catch (Exception ignored) {
            // Keep the draft in this alert only. Never log the body or a network error containing it.
        }
        return R.string.RelayFeedbackFailed;
    }
}
