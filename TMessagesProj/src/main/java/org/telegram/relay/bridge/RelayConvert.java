package org.telegram.relay.bridge;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.telegram.relay.RelayConfig;
import org.telegram.relay.account.RelayAccount;
import org.telegram.relay.mattermost.agents.AgentProgressBlock;
import org.telegram.relay.mattermost.agents.AgentVoiceTranscript;
import org.telegram.relay.mattermost.model.FileInfo;
import org.telegram.relay.mattermost.model.Post;
import org.telegram.relay.mattermost.model.Reaction;
import org.telegram.relay.mattermost.text.EmojiTable;
import org.telegram.relay.mattermost.text.FormattedText;
import org.telegram.relay.mattermost.text.MarkdownToEntities;
import org.telegram.relay.mattermost.text.TextEntity;
import org.telegram.tgnet.TLObject;
import org.telegram.tgnet.TLRPC;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Mattermost posts → {@code TL_message} / {@code TL_messageService} (PLAN "Domain mapping", iOS
 * {@code PostConverter}).
 *
 * <ul>
 *   <li>A post with N files is N messages ({@link Layout}): images first (one album, {@code grouped_id}),
 *       then the other files (a second group); the text goes on the last file, or on the first image of
 *       an images-only post. Reactions, the reply counter and the pinned flag sit on part 0.</li>
 *   <li>Text: Mattermost markdown → plain text + entities ({@code org.telegram.relay.mattermost.text});
 *       plain text when the converter fails.</li>
 *   <li>System posts ({@code system_*}) → service messages with the server's text
 *       ({@code messageActionCustomAction}).</li>
 *   <li>Webhook/bot posts with {@code override_username} are sent by a synthetic user of that name.</li>
 * </ul>
 */
final class RelayConvert {
    private static final String TAG = RelayConfig.TAG_BRIDGE;

    /** How a post is split into messages. */
    static final class Layout {
        final Post post;
        /** Files in part order (images first); empty for text-only posts. */
        final List<FileInfo> files;
        final int imageCount;
        final int parts;
        final int textPart;
        final boolean service;
        /** A8: the calls plugin's record post ({@code custom_relay_call}): Telegram's call service message. */
        final org.telegram.relay.calls.RelayCallRecord callRecord;

        Layout(Post post) {
            this.post = post;
            List<FileInfo> images = new ArrayList<>();
            List<FileInfo> others = new ArrayList<>();
            callRecord = org.telegram.relay.calls.RelayCallRecord.of(post);
            service = post.isSystemMessage() || callRecord != null;
            if (!service) {
                // Polish 1: a plain forward shows the forwarded post's files too (iOS PostLayout, ForwardedPost.content).
                for (FileInfo file : orderedFiles(RelayForwards.content(post))) {
                    if (RelayFiles.isPhoto(file)) {
                        images.add(file);
                    } else {
                        others.add(file);
                    }
                }
            }
            files = new ArrayList<>(images);
            files.addAll(others);
            imageCount = images.size();
            parts = Math.max(1, Math.min(files.size(), 100));
            textPart = others.isEmpty() ? 0 : parts - 1;
        }

        FileInfo file(int part) {
            return part < files.size() ? files.get(part) : null;
        }

        long groupedId(int part) {
            boolean image = part < imageCount;
            int groupSize = image ? imageCount : files.size() - imageCount;
            if (groupSize < 2) {
                return 0;
            }
            long hash = org.telegram.relay.account.RelayUsers.accessHash(post.id + (image ? "#img" : "#file"));
            return hash == 0 ? 1 : hash & Long.MAX_VALUE;
        }
    }

    /**
     * {@code metadata.files} in their own (upload) order, as iOS {@code PostLayout} does: the server
     * reorders {@code file_ids}, so an album would come out reversed.
     */
    private static List<FileInfo> orderedFiles(Post post) {
        List<FileInfo> files = new ArrayList<>();
        for (FileInfo file : post.getFiles()) {
            if (file.deleteAt == 0) {
                files.add(file);
            }
        }
        return files;
    }

    private final RelayAccount account;
    private final RelayFiles files;

    RelayConvert(RelayAccount account, RelayFiles files) {
        this.account = account;
        this.files = files;
    }

    /** The Mattermost user a post is shown from (a synthetic one for overridden names). */
    String senderOf(Post post, boolean directMessage) {
        String override = post.prop("override_username");
        if (!directMessage && override != null && !override.trim().isEmpty() && (post.isFromWebhook() || post.isFromBot())) {
            return account.overrideUser(post.userId, override.trim());
        }
        return post.userId;
    }

    /**
     * One message of a post.
     *
     * @param peer        the chat ({@code peerUser} for DMs, {@code peerChannel} otherwise)
     * @param collapsed   collapsed reply threads apply to the chat (megagroups and DMs, not the self-DM)
     * @param replyToId   local id of the thread root (part 0), or 0
     * @param replyCount  replies of a root post (0: none / unknown)
     * @param repliers    the root's latest repliers (Mattermost user ids, newest first), or null
     */
    TLRPC.Message message(Layout layout, int part, int localId, TLRPC.Peer peer, boolean directMessage, boolean collapsed, int replyToId, int replyCount,
                          List<String> repliers, Collection<String> usersOut) {
        Post post = layout.post;
        String sender = senderOf(post, directMessage);
        usersOut.add(sender);
        boolean out = sender.equals(account.session.userId);
        int date = (int) (post.createAt / 1000);

        TLRPC.TL_peerUser from = new TLRPC.TL_peerUser();
        from.user_id = account.userTlId(sender);

        if (layout.service) {
            TLRPC.TL_messageService service = new TLRPC.TL_messageService();
            service.id = localId;
            service.peer_id = peer;
            service.from_id = from;
            service.flags |= TLObject.FLAG_8;
            service.date = date;
            service.out = out;
            if (layout.callRecord != null) {
                service.action = layout.callRecord.action(account);
                return service;
            }
            TLRPC.TL_messageActionCustomAction action = new TLRPC.TL_messageActionCustomAction();
            action.message = serviceText(post);
            service.action = action;
            return service;
        }

        TLRPC.TL_message m = new TLRPC.TL_message();
        m.id = localId;
        m.peer_id = peer;
        m.from_id = from;
        m.flags |= TLObject.FLAG_8;
        m.date = date;
        m.out = out;

        // A7a: a plain forward (only a permalink, with the server's permalink embed) shows as Telegram's
        // "Forwarded from <author>" with the forwarded post's text (RelayForwards).
        Post forwarded = RelayForwards.forwardedPost(post);
        if (forwarded != null) {
            RelayForwards.setHeader(m, forwarded, account, usersOut);
        } else {
            // A forward the server copied (props.relay_forward): the post's own text and files under the original's
            // "Forwarded from" header.
            RelayForwards.setCopiedHeader(m, post, account, usersOut);
        }
        // An agent's progress post in plain words (docs/relay-agent-progress.md): a bot's own post with
        // props.relay_progress is drawn from the props (one quote collapsed to the current step), not from its text.
        AgentProgressBlock.Rendered progress = part == layout.textPart && forwarded == null ? progress(post, account) : null;
        if (part == layout.textPart) {
            // A voice call's transcript (props.relay_voice_transcript, written by the agent's voice worker as the
            // bot): «Call transcript · 2 min» over one collapsed quote of the lines; any other version: the markdown.
            FormattedText transcript = progress == null && forwarded == null ? voiceTranscript(post, account) : null;
            FormattedText text = progress != null ? progress.text : transcript != null ? transcript : formatWithAttachments(forwarded != null ? forwarded : post);
            m.message = text.getText();
            ArrayList<TLRPC.MessageEntity> entities = entities(text);
            RelayEmoji.of(account).addCustomEmojiEntities(text, entities); // A7c: custom emoji images in text
            if (!entities.isEmpty()) {
                m.entities = entities;
                m.flags |= TLObject.FLAG_7;
            }
            if (!out && mentionsMe(text, directMessage)) {
                // (Mattermost counts "@alice added to the channel by @bob" as a mention of alice too.)
                m.mentioned = true;
                // Polish 2a (QA-16): Telegram counts a mention (the chat list's "@") only for mentioned messages that
                // are also "media unread" (MessagesStorage.putMessages); a read message is not counted either way.
                m.media_unread = true;
            }
            if (forwarded == null) {
                RelayPostActions.apply(account, post, directMessage, m); // buttons under posts (docs/relay-post-actions.md)
                org.telegram.relay.home.RelayHomeChatButton.apply(account, post, m); // «Add to Home Screen» (docs/relay/HOME-WIDGETS.md)
            }
        } else {
            m.message = "";
        }

        FileInfo file = layout.file(part);
        if (file == null && part == layout.textPart && forwarded == null) {
            TLRPC.TL_messageMediaWidget widget = widgetMedia(post, account);
            if (widget != null) {
                m.media = widget;
                m.flags |= TLObject.FLAG_9;
                // Keep the full post in the normal Markdown layout above its controls.
                com.google.gson.JsonElement above = post.props.getAsJsonObject("relay_widget").get("caption_above");
                if (above != null && above.isJsonPrimitive() && above.getAsJsonPrimitive().isBoolean() && above.getAsBoolean()) {
                    m.invert_media = true;
                    m.flags |= TLObject.FLAG_27;
                }
            }
        }
        if (file != null) {
            m.media = files.media(file, date);
            if (!markVoice(forwarded != null ? forwarded : post, layout, file, m.media)) {
                RelayMediaProbe.schedule(account, post, file); // Polish 1: size, duration, frame of other clients' videos; songs' tags
            }
            m.flags |= TLObject.FLAG_9;
            long grouped = layout.groupedId(part);
            if (grouped != 0) {
                m.grouped_id = grouped;
                m.flags |= TLObject.FLAG_17;
            }
        }

        if (post.isEdited()) {
            m.edit_date = (int) (post.editAt / 1000);
            m.flags |= TLObject.FLAG_15;
            // A progress post is edited all the time: that is how it shows the steps. A bot's widget card is updated the
            // same way (its caption patched on a tap, GENU-210): Telegram shows no «edited» there.
            if (org.telegram.relay.mattermost.widgets.EditedMark.hidden(forwarded == null && isBotAuthor(post, account), progress != null, post.props)) {
                m.edit_hide = true;
            }
        }
        if (replyToId != 0) {
            TLRPC.TL_messageReplyHeader reply = new TLRPC.TL_messageReplyHeader();
            if (!collapsed) {
                reply.reply_to_msg_id = replyToId;
                reply.flags |= TLObject.FLAG_4;
            }
            if (!directMessage || collapsed) {
                // A7a: the thread root is the reply's top message (Telegram's thread view keys on it). With
                // collapsed threads the reply shows only in its thread, so it quotes nothing (as iOS); DMs too
                // since the DM threads change (with CRT off a DM reply quotes its root, as before).
                reply.reply_to_top_id = replyToId;
                reply.flags |= TLObject.FLAG_1;
            }
            m.reply_to = reply;
            m.flags |= TLObject.FLAG_3;
        }
        if (part == 0) {
            m.pinned = post.isPinned;
            if (replyCount > 0 && (!directMessage || collapsed)) {
                TLRPC.TL_messageReplies replies = new TLRPC.TL_messageReplies();
                replies.replies = replyCount;
                replies.replies_pts = 0;
                replies.comments = false;
                // DM threads + replier avatars: the latest repliers' avatars in front of "N Replies" (flag 1).
                if (collapsed && repliers != null && !repliers.isEmpty()) {
                    for (String userId : repliers) {
                        TLRPC.TL_peerUser replier = new TLRPC.TL_peerUser();
                        replier.user_id = account.userTlId(userId);
                        replies.recent_repliers.add(replier);
                    }
                    replies.flags |= TLObject.FLAG_1;
                }
                m.replies = replies;
                m.flags |= TLObject.FLAG_23;
            }
            TLRPC.TL_messageReactions reactions = reactions(post);
            if (reactions != null) {
                m.reactions = reactions;
                m.flags |= TLObject.FLAG_20;
            }
        }
        return m;
    }

    /**
     * A bot's chat widget (iOS docs/relay-telegram-widgets.md §3.1): {@code props.relay_widget {v, html, width, height,
     * public_data?, chat_data?, allow_queries}} on a post written by a bot account is drawn natively as Telegram's
     * widget message ({@code messageMediaWidget}, Telegram-Android's own twidget renderer), the post's text as its
     * caption. The payload is the HTML zlib-compressed at level 9, as Telegram's server sends it. A state edit arrives
     * as {@code post_edited} and converts again. With {@code allow_queries} the widget's requests reach the bot
     * ({@code can_query}; RelayWidgetQueries). Null when the post carries no valid widget.
     */
    /** A bot's progress post, rendered with the person's settings; null for any other post. */
    static AgentProgressBlock.Rendered progress(Post post, RelayAccount account) {
        AgentProgressBlock.Props props = progressProps(post, account);
        return props != null ? AgentProgressBlock.render(props, org.telegram.relay.agent.RelayAgentProgressPrefs.settings()) : null;
    }

    /** {@code props.relay_progress} of a bot's own post (the widget's author rule), or null. */
    static AgentProgressBlock.Props progressProps(Post post, RelayAccount account) {
        if (post == null || post.props == null || !post.props.has(AgentProgressBlock.PROPS_KEY) || (post.type != null && !post.type.isEmpty())) {
            return null;
        }
        org.telegram.relay.mattermost.model.User user = account != null ? account.cachedUser(post.userId) : null;
        boolean bot = user != null ? user.isBot : post.isFromBot();
        return bot ? AgentProgressBlock.parse(post.props.get(AgentProgressBlock.PROPS_KEY)) : null;
    }

    /** Whether a bot wrote the post: the author's account when it is known, the server's from_bot prop until then. */
    static boolean isBotAuthor(Post post, RelayAccount account) {
        org.telegram.relay.mattermost.model.User user = account != null ? account.cachedUser(post.userId) : null;
        return user != null ? user.isBot : post.isFromBot();
    }

    /** A voice bot's own post with {@code props.relay_voice_transcript} v1, in the app's language; null for any other post. */
    static FormattedText voiceTranscript(Post post, RelayAccount account) {
        if (post == null || post.props == null || !post.props.has(AgentVoiceTranscript.PROPS_KEY) || (post.type != null && !post.type.isEmpty())) {
            return null;
        }
        // Only the voice bot's own transcripts (the calls plugin's voice_bots), never another bot's that carries the props.
        boolean voiceBot = isBotAuthor(post, account) && account != null && org.telegram.relay.calls.RelayCallManager.isVoiceBot(account.account, post.userId);
        AgentVoiceTranscript.Props props = voiceBot ? AgentVoiceTranscript.parse(post.props.get(AgentVoiceTranscript.PROPS_KEY)) : null;
        if (props == null) {
            return null;
        }
        java.util.Locale locale = org.telegram.messenger.LocaleController.getInstance().getCurrentLocale();
        return AgentVoiceTranscript.render(props, locale != null && "ru".equals(locale.getLanguage()) ? "ru" : "en");
    }

    /** Whether the person removes this (finished) progress post from the device (Settings › Agent progress). */
    static boolean progressHidden(Post post, RelayAccount account) {
        AgentProgressBlock.Rendered rendered = progress(post, account);
        return rendered != null && rendered.hidden;
    }

    static TLRPC.TL_messageMediaWidget widgetMedia(Post post, RelayAccount account) {
        if (post.props == null || !post.props.has("relay_widget") || !post.props.get("relay_widget").isJsonObject()) {
            return null;
        }
        // Who wrote it is the post's own user_id (iOS §3.1): the author's account decides when it is known; the
        // server's from_bot prop only while the author is not cached yet.
        org.telegram.relay.mattermost.model.User user = account != null ? account.cachedUser(post.userId) : null;
        boolean bot = user != null ? user.isBot : post.isFromBot();
        if (!bot) {
            return null; // only bots' widgets render (Telegram's rule, as on iOS): a person's shows its caption
        }
        JsonObject w = post.props.getAsJsonObject("relay_widget");
        String html = string(w, "html");
        if (html == null || html.isEmpty() || html.length() > 32 * 1024 * 4) {
            return null;
        }
        byte[] raw = html.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (raw.length > 32 * 1024) {
            return null;
        }
        java.util.zip.Deflater deflater = new java.util.zip.Deflater(9);
        deflater.setInput(raw);
        deflater.finish();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(raw.length / 2 + 64);
        byte[] buf = new byte[8192];
        while (!deflater.finished()) {
            out.write(buf, 0, deflater.deflate(buf));
        }
        deflater.end();
        TLRPC.TL_messageMediaWidget media = new TLRPC.TL_messageMediaWidget();
        media.width = anchor(w, "width");
        media.height = anchor(w, "height");
        media.payload = out.toByteArray();
        String publicData = string(w, "public_data");
        if (publicData != null && !publicData.isEmpty()) {
            media.public_data = publicData;
            media.flags |= TLObject.FLAG_3;
        }
        String chatData = string(w, "chat_data");
        if (chatData != null && !chatData.isEmpty()) {
            media.chat_data = chatData;
            media.flags |= TLObject.FLAG_4;
        }
        // Requests reach the bot through the plugin (RelayWidgetQueries) when the bot allowed them; a forward never
        // shows a widget, so no copy can ask.
        JsonElement allow = w.get("allow_queries");
        media.can_query = allow != null && allow.isJsonPrimitive() && allow.getAsJsonPrimitive().isBoolean() && allow.getAsBoolean();
        return media;
    }

    private static int anchor(JsonObject o, String key) {
        try {
            JsonElement e = o.get(key);
            int v = e != null && e.isJsonPrimitive() ? e.getAsInt() : 0;
            return Math.max(0, Math.min(v, 600));
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /**
     * Relay voice messages (iOS wire format, plan V1): a post with exactly one audio file and
     * {@code props.relay_voice {v, duration, waveform}} is a voice message (Telegram's voice bubble);
     * audio files without the marker are songs ({@link RelayMediaProbe}). Returns whether it is a voice message.
     */
    private static boolean markVoice(Post post, Layout layout, FileInfo file, TLRPC.MessageMedia media) {
        if (layout.files.size() != 1 || post.props == null || !(media instanceof TLRPC.TL_messageMediaDocument) || media.document == null) {
            return false;
        }
        JsonElement raw = post.props.get("relay_voice");
        if (raw == null || !raw.isJsonObject() || !RelayMediaProbe.isAudio(file)) {
            return false;
        }
        String mime = file.mimeType == null ? "" : file.mimeType.toLowerCase(java.util.Locale.ROOT);
        String ext = file.extension == null ? "" : file.extension.toLowerCase(java.util.Locale.ROOT);
        JsonObject marker = raw.getAsJsonObject();
        TLRPC.TL_documentAttributeAudio audio = new TLRPC.TL_documentAttributeAudio();
        audio.voice = true;
        try {
            audio.duration = marker.has("duration") ? marker.get("duration").getAsDouble() : 0;
        } catch (Exception ignore) {
        }
        try {
            if (marker.has("waveform") && marker.get("waveform").isJsonPrimitive()) {
                audio.waveform = android.util.Base64.decode(marker.get("waveform").getAsString(), android.util.Base64.DEFAULT);
                audio.flags |= TLObject.FLAG_2;
            }
        } catch (Exception ignore) {
        }
        if (mime.isEmpty() || mime.equals("application/octet-stream")) {
            media.document.mime_type = ext.equals("m4a") ? "audio/mp4" : "audio/ogg";
        }
        for (int i = media.document.attributes.size() - 1; i >= 0; i--) {
            if (media.document.attributes.get(i) instanceof TLRPC.TL_documentAttributeAudio) {
                media.document.attributes.remove(i); // the song attribute of an audio file
            }
        }
        media.document.attributes.add(audio);
        return true;
    }

    // MARK: - Text

    private String serviceText(Post post) {
        String text = RelaySystemPosts.text(post).trim(); // in the app's language (ru-locale)
        if (!text.isEmpty()) {
            return text;
        }
        return post.type.replace("system_", "").replace('_', ' ');
    }

    /** The post text, or the text of its message attachments (bots, webhooks) when the post has none. */
    static String messageText(Post post) {
        String text = post.message != null ? post.message : "";
        String attachments = attachmentsText(post);
        if (attachments.isEmpty()) {
            return text;
        }
        return text.trim().isEmpty() ? attachments : text + "\n\n" + attachments;
    }

    private static String attachmentsText(Post post) {
        if (post.props == null) {
            return "";
        }
        JsonElement raw = post.props.get("attachments");
        if (raw == null || !raw.isJsonArray()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (JsonElement element : (JsonArray) raw) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject a = element.getAsJsonObject();
            StringBuilder block = new StringBuilder();
            appendLine(block, string(a, "pretext"));
            String title = string(a, "title");
            if (!title.isEmpty()) {
                appendLine(block, "**" + title + "**");
            }
            appendLine(block, string(a, "text"));
            JsonElement fields = a.get("fields");
            if (fields != null && fields.isJsonArray()) {
                for (JsonElement f : (JsonArray) fields) {
                    if (f.isJsonObject()) {
                        String name = string(f.getAsJsonObject(), "title");
                        String value = string(f.getAsJsonObject(), "value");
                        appendLine(block, name.isEmpty() ? value : "**" + name + ":** " + value);
                    }
                }
            }
            if (block.length() == 0) {
                appendLine(block, string(a, "fallback"));
            }
            if (block.length() > 0) {
                if (out.length() > 0) {
                    out.append("\n\n");
                }
                out.append(block);
            }
        }
        return out.toString();
    }

    /**
     * The post's text with its message attachments as cards (iOS {@code AttachmentConverter}): each attachment's
     * pretext, then a block quote (standing in for Mattermost's colour bar; Telegram has no per-quote colour) with the
     * author, the title (a link with {@code title_link}), the text, the fields and the footer (italic). Same content as
     * {@link #messageText}, which previews and notifications keep using.
     */
    private FormattedText formatWithAttachments(Post post) {
        JsonElement raw = post.props != null ? post.props.get("attachments") : null;
        if (raw == null || !raw.isJsonArray() || ((JsonArray) raw).size() == 0) {
            return format(messageText(post));
        }
        StringBuilder text = new StringBuilder();
        List<TextEntity> entities = new ArrayList<>();
        String message = post.message != null ? post.message : "";
        if (!message.trim().isEmpty()) {
            appendFormatted(text, entities, format(message), false);
        }
        for (JsonElement element : (JsonArray) raw) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject a = element.getAsJsonObject();
            String pretext = string(a, "pretext").trim();
            if (!pretext.isEmpty()) {
                separate(text);
                appendFormatted(text, entities, format(pretext), false);
            }
            StringBuilder body = new StringBuilder();
            String author = string(a, "author_name").trim();
            if (!author.isEmpty()) {
                String link = string(a, "author_link").trim();
                appendLine(body, link.isEmpty() ? "**" + author + "**" : "**[" + author + "](" + link + ")**");
            }
            String title = string(a, "title").trim();
            if (!title.isEmpty()) {
                String link = string(a, "title_link").trim();
                appendLine(body, link.isEmpty() ? "**" + title + "**" : "**[" + title + "](" + link + ")**");
            }
            appendLine(body, string(a, "text"));
            JsonElement fields = a.get("fields");
            if (fields != null && fields.isJsonArray()) {
                for (JsonElement f : (JsonArray) fields) {
                    if (f.isJsonObject()) {
                        String name = string(f.getAsJsonObject(), "title").trim();
                        String value = string(f.getAsJsonObject(), "value").trim();
                        appendLine(body, name.isEmpty() ? value : value.isEmpty() ? "**" + name + "**" : "**" + name + ":** " + value);
                    }
                }
            }
            String footer = string(a, "footer").trim();
            if (body.length() == 0 && footer.isEmpty() && !hasActions(a) && string(a, "image_url").isEmpty()) {
                appendLine(body, string(a, "fallback"));
            }
            if (body.length() == 0 && footer.isEmpty()) {
                continue;
            }
            separate(text);
            int quoteStart = text.length();
            int quoteIndex = entities.size();
            if (body.length() > 0) {
                appendFormatted(text, entities, format(body.toString()), true);
            }
            if (!footer.isEmpty()) {
                if (text.length() > quoteStart) {
                    text.append('\n');
                }
                int start = text.length();
                text.append(footer);
                entities.add(TextEntity.of(TextEntity.Type.ITALIC, start, footer.length()));
            }
            if (text.length() > quoteStart) {
                entities.add(quoteIndex, TextEntity.of(TextEntity.Type.BLOCKQUOTE, quoteStart, text.length() - quoteStart));
            }
        }
        return new FormattedText(text.toString(), entities);
    }

    private static boolean hasActions(JsonObject attachment) {
        JsonElement actions = attachment.get("actions");
        return actions != null && actions.isJsonArray() && ((JsonArray) actions).size() > 0;
    }

    private static void separate(StringBuilder text) {
        if (text.length() > 0 && text.charAt(text.length() - 1) != '\n') {
            text.append('\n');
        }
    }

    /** Appends formatted text, shifting its entities; inside a quote its own quotes are dropped (Telegram doesn't nest them). */
    private static void appendFormatted(StringBuilder text, List<TextEntity> entities, FormattedText piece, boolean inQuote) {
        int offset = text.length();
        text.append(piece.getText());
        for (TextEntity e : piece.getEntities()) {
            if (inQuote && e.getType() == TextEntity.Type.BLOCKQUOTE) {
                continue;
            }
            entities.add(e.withRange(e.getOffset() + offset, e.getLength()));
        }
    }

    private static void appendLine(StringBuilder block, String line) {
        if (line == null || line.trim().isEmpty()) {
            return;
        }
        if (block.length() > 0) {
            block.append('\n');
        }
        block.append(line);
    }

    private static String string(JsonObject o, String key) {
        JsonElement e = o.get(key);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : "";
    }

    private FormattedText format(String markdown) {
        if (markdown == null || markdown.isEmpty()) {
            return new FormattedText("");
        }
        try {
            MarkdownToEntities.Options options = new MarkdownToEntities.Options();
            org.telegram.relay.mattermost.model.User me = account.cachedUser(account.session.userId);
            if (me != null && me.username != null) {
                options.setCurrentUsername(me.username);
            }
            return MarkdownToEntities.convert(markdown, options);
        } catch (Throwable t) {
            RelayConfig.logError(TAG, "markdown conversion failed, using plain text", t);
            return new FormattedText(markdown);
        }
    }

    private boolean mentionsMe(FormattedText text, boolean directMessage) {
        if (directMessage) {
            return false;
        }
        try {
            org.telegram.relay.mattermost.model.User me = account.cachedUser(account.session.userId);
            return me != null && MarkdownToEntities.mentions(text, me.username, true);
        } catch (Throwable t) {
            return false;
        }
    }

    static ArrayList<TLRPC.MessageEntity> entities(FormattedText text) {
        ArrayList<TLRPC.MessageEntity> result = new ArrayList<>();
        for (TextEntity e : text.getEntities()) {
            TLRPC.MessageEntity entity;
            switch (e.getType()) {
                case BOLD:
                    entity = new TLRPC.TL_messageEntityBold();
                    break;
                case ITALIC:
                    entity = new TLRPC.TL_messageEntityItalic();
                    break;
                case STRIKETHROUGH:
                    entity = new TLRPC.TL_messageEntityStrike();
                    break;
                case UNDERLINE:
                    entity = new TLRPC.TL_messageEntityUnderline();
                    break;
                case CODE:
                    entity = new TLRPC.TL_messageEntityCode();
                    break;
                case PRE: {
                    TLRPC.TL_messageEntityPre pre = new TLRPC.TL_messageEntityPre();
                    pre.language = e.getLanguage() != null ? e.getLanguage() : "";
                    entity = pre;
                    break;
                }
                case TEXT_URL: {
                    TLRPC.TL_messageEntityTextUrl url = new TLRPC.TL_messageEntityTextUrl();
                    url.url = e.getUrl() != null ? e.getUrl() : "";
                    entity = url;
                    break;
                }
                case URL:
                    entity = new TLRPC.TL_messageEntityUrl();
                    break;
                case EMAIL:
                    entity = new TLRPC.TL_messageEntityEmail();
                    break;
                case MENTION:
                    entity = new TLRPC.TL_messageEntityMention();
                    break;
                case SPECIAL_MENTION:
                    entity = new TLRPC.TL_messageEntityBold();
                    break;
                case BLOCKQUOTE:
                    entity = new TLRPC.TL_messageEntityBlockquote();
                    break;
                case COLLAPSED_QUOTE: {
                    // An agent's progress (docs/relay-agent-progress.md): Telegram's expandable quote; MessageObject
                    // collapses a Relay message's whole-text collapsed quote to one line.
                    TLRPC.TL_messageEntityBlockquote quote = new TLRPC.TL_messageEntityBlockquote();
                    quote.collapsed = true;
                    entity = quote;
                    break;
                }
                case SECONDARY:
                    entity = new TLRPC.TL_messageEntityItalic(); // a step's technical detail
                    break;
                case HASHTAG:
                    entity = new TLRPC.TL_messageEntityHashtag();
                    break;
                default:
                    // CHANNEL_MENTION, CUSTOM_EMOJI, HEADING (paired with BOLD): plain text for now.
                    continue;
            }
            entity.offset = e.getOffset();
            entity.length = e.getLength();
            if (entity.length > 0) {
                result.add(entity);
            }
        }
        return result;
    }

    // MARK: - Reactions

    /** Mattermost reactions → {@code messageReactions} (counts; {@code chosen_order} for the user's own). Read-only in A3. */
    TLRPC.TL_messageReactions reactions(Post post) {
        List<Reaction> list = post.getReactions();
        if (list.isEmpty()) {
            return null;
        }
        LinkedHashMap<String, int[]> counts = new LinkedHashMap<>();
        Map<String, Boolean> mine = new HashMap<>();
        List<Reaction> sorted = new ArrayList<>(list);
        java.util.Collections.sort(sorted, (a, b) -> Long.compare(a.createAt, b.createAt));
        for (Reaction r : sorted) {
            if (r.deleteAt > 0 || r.emojiName == null || r.emojiName.isEmpty()) {
                continue;
            }
            int[] count = counts.get(r.emojiName);
            if (count == null) {
                counts.put(r.emojiName, count = new int[1]);
            }
            count[0]++;
            if (r.userId.equals(account.session.userId)) {
                mine.put(r.emojiName, Boolean.TRUE);
            }
        }
        if (counts.isEmpty()) {
            return null;
        }
        TLRPC.TL_messageReactions reactions = new TLRPC.TL_messageReactions();
        int order = 0;
        for (Map.Entry<String, int[]> entry : counts.entrySet()) {
            TLRPC.TL_reactionCount count = new TLRPC.TL_reactionCount();
            count.reaction = RelayReactions.tlReaction(account, entry.getKey()); // A7c: custom emoji as documents
            count.count = entry.getValue()[0];
            if (mine.containsKey(entry.getKey())) {
                count.chosen_order = ++order;
                count.flags |= TLObject.FLAG_0;
            }
            reactions.results.add(count);
        }
        return reactions;
    }

    /** A Mattermost emoji name as Unicode, or {@code :name:} for custom emoji. */
    static String emoticon(String name) {
        try {
            String unicode = EmojiTable.unicode(name);
            if (unicode != null && !unicode.isEmpty()) {
                return unicode;
            }
        } catch (Throwable ignore) {
        }
        return ":" + name + ":";
    }
}
