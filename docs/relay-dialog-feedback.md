# Feedback on agent chats

**… → Send Feedback** opens a confirmation dialog in a Mattermost bot DM, its forum tabs and ordinary reply threads. The default **Problem** needs only one tap on **Send**. The second choice is **Worked well**. The comment is optional.

On Android 14+ a system screenshot event in the foreground chat offers the same confirmation. The callback has no image payload. ADB screen grabs do not exercise the system callback. On older Android versions use the menu.

`RelayDialogFeedback` reads the cached Mattermost partner because Relay represents bot accounts as ordinary Telegram users. The server validates the channel again. `AgentDialogFeedback` constructs the request and checks the receipt. An unresolved thread ID prevents submission. The app keeps the draft on errors and reuses the retry key if the content is unchanged.

Requires the Relay server plugin `org.relaychat.browser` 0.28.0 or newer. The client posts only after explicit confirmation to `/v2/dialog-feedback`. The plugin stores conversation and optional topic IDs, category, optional comment and time. See `docs/relay-dialog-feedback.md` and `tools/relay-dialog-feedback.sql` in the server repository for the protocol and private review query.
