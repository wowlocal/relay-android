package org.telegram.relay.ui;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessageObject;
import org.telegram.messenger.R;
import org.telegram.messenger.SendMessagesHelper;
import org.telegram.relay.bridge.RelayPostActions;
import org.telegram.relay.mattermost.actions.PostActionButton;
import org.telegram.relay.mattermost.actions.PostActionPayload;
import org.telegram.tgnet.tl.TL_keyboard;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ChatActivity;

import java.util.List;

/**
 * Menus of Mattermost's interactive message attachments (docs/relay-post-actions.md; iOS
 * {@code MattermostPostActions.swift} in TelegramUI): a tap on a {@code type: select} action's button opens a list of
 * its options (static, or the known users / channels for {@code data_source}); the chosen option is handed to the
 * bridge and the tap then goes on as Telegram's callback query ({@code RelayPostActions} performs it with
 * {@code selected_option}, the button's progress shows meanwhile). Buttons are not intercepted.
 */
public final class RelayPostActionsUi {
    private RelayPostActionsUi() {
    }

    /** {@code SendMessagesHelper.sendCallback}: true when the tap opened a menu (the callback is sent after a choice). */
    public static boolean interceptCallback(int account, MessageObject messageObject, TL_keyboard.KeyboardButtonProto button, ChatActivity fragment) {
        byte[] data = button.getData();
        PostActionPayload payload = RelayPostActions.payload(data);
        if (payload == null || !payload.isAction() || !payload.integration.isSelect) {
            return false;
        }
        long dialogId = messageObject.getDialogId();
        int msgId = messageObject.getId();
        if (RelayPostActions.hasSelection(account, dialogId, msgId, data)) {
            return false; // chosen: send it
        }
        if (fragment.getParentActivity() == null) {
            return true;
        }
        List<PostActionButton.Option> options = RelayPostActions.menuOptions(account, payload.integration);
        AlertDialog.Builder builder = new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider());
        builder.setTitle(payload.integration.name);
        if (options.isEmpty()) {
            builder.setMessage(LocaleController.getString(R.string.RelayPostActionNoOptions));
            builder.setPositiveButton(LocaleController.getString(R.string.OK), null);
        } else {
            CharSequence[] items = new CharSequence[options.size()];
            for (int i = 0; i < items.length; i++) {
                items[i] = options.get(i).text;
            }
            builder.setItems(items, (dialog, which) -> {
                if (which < 0 || which >= options.size()) {
                    return;
                }
                RelayPostActions.select(account, dialogId, msgId, data, options.get(which).value);
                SendMessagesHelper.getInstance(account).sendCallback(false, messageObject, button, fragment);
            });
            builder.setNegativeButton(LocaleController.getString(R.string.Cancel), null);
        }
        fragment.showDialog(builder.create());
        return true;
    }
}
