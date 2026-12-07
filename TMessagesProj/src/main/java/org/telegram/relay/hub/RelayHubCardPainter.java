package org.telegram.relay.hub;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;
import android.text.TextUtils;

import org.relaychat.agent.hub.HubTemplate;
import org.relaychat.agent.hub.HubWidget;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.MessagesController;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;

/**
 * The Hub's one card (2026-12-07: the same compact native card in the chat list's inline band and in the panel): the
 * bot's avatar, the widget's title (small, secondary), one line of value ({@link HubTemplate#compactLine()}); a
 * title-only widget shows its title alone in the value's style. The metrics are shared too.
 */
final class RelayHubCardPainter {
    static final int CARD_DP = 56, GAP_DP = 8, RADIUS_DP = 14;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint valuePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final AvatarDrawable avatarDrawable = new AvatarDrawable();
    String title = "", line = "";
    /** Entered since the last open (relevance §5.3): a small accent dot before the title, as the tile had it. */
    boolean entered;

    RelayHubCardPainter() {
        titlePaint.setTextSize(dp(12));
        valuePaint.setTextSize(dp(15));
        valuePaint.setTypeface(AndroidUtilities.bold());
    }

    /** The widget's title and value line, and the bot's avatar into {@code avatar}. */
    void bind(int account, HubWidget w, ImageReceiver avatar) {
        HubTemplate t = HubTemplate.of(w);
        title = t.title != null && !t.title.isEmpty() ? t.title : (w.title != null && !w.title.isEmpty() ? w.title : w.slug);
        line = t.compactLine();
        long tl = RelayHub.botTlId(account, w.bot);
        TLRPC.User user = tl != 0 ? MessagesController.getInstance(account).getUser(tl) : null;
        avatar.setRoundRadius(dp(9));
        if (user != null) {
            avatarDrawable.setInfo(account, user);
            avatar.setForUserOrChat(user, avatarDrawable);
        } else {
            avatarDrawable.setInfo(0, w.botName(), null);
            avatar.setImageBitmap(avatarDrawable);
        }
    }

    String description(HubWidget w) {
        return title + (line.isEmpty() ? "" : ", " + line) + ", " + w.botName();
    }

    void draw(Canvas canvas, ImageReceiver avatar, int width, int height) {
        boolean dark = Theme.isCurrentThemeDark();
        fill.setColor(Theme.getColor(dark ? Theme.key_windowBackgroundWhite : Theme.key_windowBackgroundGray));
        if (dark) fill.setColor(androidx.core.graphics.ColorUtils.blendARGB(fill.getColor(), 0xFFFFFFFF, 0.08f));
        rect.set(0, 0, width, height);
        canvas.drawRoundRect(rect, dp(RADIUS_DP), dp(RADIUS_DP), fill);
        int size = dp(32), pad = dp(12);
        int top = (height - size) / 2;
        avatar.setImageCoords(pad, top, size, size);
        avatar.draw(canvas);
        float x = pad + size + dp(10);
        float avail = width - x - pad;
        float titleX = x;
        if (entered) {
            fill.setColor(Theme.getColor(Theme.key_featuredStickers_addButton));
            float baseline = !line.isEmpty() ? height / 2f - dp(3) : height / 2f + dp(5);
            canvas.drawCircle(x + dp(3.5f), baseline - dp(4.5f), dp(3.5f), fill);
            titleX = x + dp(11);
        }
        titlePaint.setColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        valuePaint.setColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        boolean twoLines = !line.isEmpty();
        CharSequence t = TextUtils.ellipsize(title, twoLines ? titlePaint : valuePaint, avail - (titleX - x), TextUtils.TruncateAt.END);
        if (twoLines) {
            CharSequence v = TextUtils.ellipsize(line, valuePaint, avail, TextUtils.TruncateAt.END);
            canvas.drawText(t, 0, t.length(), titleX, height / 2f - dp(3), titlePaint);
            canvas.drawText(v, 0, v.length(), x, height / 2f + dp(14), valuePaint);
        } else {
            Paint.FontMetrics fm = valuePaint.getFontMetrics();
            canvas.drawText(t, 0, t.length(), titleX, height / 2f - (fm.ascent + fm.descent) / 2f, valuePaint);
        }
    }
}
