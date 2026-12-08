package org.telegram.relay.hub;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.TextPaint;
import android.text.TextUtils;

import org.relaychat.agent.hub.HubCardFit;
import org.relaychat.agent.hub.HubCardGrid;
import org.relaychat.agent.hub.HubCardVisual;
import org.relaychat.agent.hub.HubLive;
import org.relaychat.agent.hub.HubTemplate;
import org.relaychat.agent.hub.HubWidget;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;

import java.util.Date;

/**
 * The Hub's one card (2026-12-07: the same compact native card in the chat list's inline band and in the panel): an
 * optional agent-provided visual (the widget's {@code visual}: an emoji, or a spark, bars or a ring drawn from the
 * template's fields; {@link HubCardVisual}), the widget's title (small, secondary) and one line of value
 * ({@link HubTemplate#compactLine()}); a title-only widget shows its title alone in the value's style. No bot avatar:
 * without a visual there is no slot and the text starts at the padding (the bot is named in the card's menu). A card
 * whose headline does not fit half a row takes the whole row ({@link HubCardFit}, {@link #span}). The metrics are
 * shared with iOS.
 *
 * <p>A live card (docs relay-hub-live.md §6) adds a trailing stamp in its title row: when its value was checked
 * ({@code 14:05} today, else {@code Mon} / {@code 8 Dec}; a full-width card says {@code checked 14:05}), or {@code ⚠ sign
 * in} / {@code ⚠ code} / {@code ⚠ check} / {@code ⚠ needs you} in the warn colour when the source needs the person on this
 * device. The stamp is never truncated (the title is first), the pin sits before it, and a card without a value line has
 * none. The fit ({@link HubCardFit}) measures the headline only, so it does not change.
 */
final class RelayHubCardPainter {
    static final int CARD_DP = HubCardFit.CARD, GAP_DP = HubCardFit.GAP, RADIUS_DP = 14;
    private static final int PAD_DP = HubCardFit.PADDING, VISUAL_HALF_DP = HubCardFit.VISUAL, VISUAL_FULL_DP = HubCardFit.VISUAL_FULL,
            VISUAL_GAP_DP = HubCardFit.VISUAL_GAP;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint valuePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint iconPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint stampPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path path = new Path();
    String title = "", line = "";
    /** The visual to draw, or null (no slot). */
    HubCardVisual visual;
    HubTemplate.Tone tone = HubTemplate.Tone.NEUTRAL;
    /** {@link HubCardGrid#HALF} or {@link HubCardGrid#FULL}: set by the grid that lays the card out. */
    String span = HubCardGrid.HALF;
    /** Entered since the last open (relevance §5.3): a small accent dot before the title, as the tile had it. */
    boolean entered;
    /** The card sits on the grey background (the panel): a white card in the light theme, not a grey one on grey. */
    boolean onGray;
    /** A live card's check time (wall ms; the newer of this device's value and the server's), or 0: no stamp. */
    long checkedAt;
    /** This device's needs-you ({@link HubLive#needsKind}: sign_in, code, check, needs_you), or null. */
    String needs;
    /** Always Show: the pin is drawn in the title row before the stamp (the tile skips its corner pin then). */
    boolean pinInRow;

    RelayHubCardPainter() {
        titlePaint.setTextSize(dp(12));
        stampPaint.setTextSize(dp(12));
        valuePaint.setTextSize(dp(15));
        valuePaint.setTypeface(AndroidUtilities.bold());
        iconPaint.setTextSize(dp(20));
        iconPaint.setTextAlign(Paint.Align.CENTER);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        stroke.setStrokeJoin(Paint.Join.ROUND);
    }

    /** The widget's title, value line and visual. */
    void bind(HubWidget w) {
        HubTemplate t = HubTemplate.of(w);
        title = t.title != null && !t.title.isEmpty() ? t.title : (w.title != null && !w.title.isEmpty() ? w.title : w.slug);
        line = t.compactLine();
        tone = t.tone;
        visual = HubCardVisual.of(w);
        checkedAt = w.live != null ? w.checkedAt : 0;
        needs = null;
    }

    /** {@link #bind} and this device's state of a live card ({@code local} null: none, or a static card). */
    void bind(HubWidget w, HubLive.Local local) {
        bind(w);
        if (w.live != null && local != null && HubLive.NEEDS_PERSON.equals(local.status)) needs = HubLive.needsKind(local.blockers);
    }

    /** The title row has a stamp: a live card with a value line that was checked, or needs the person. */
    boolean hasStamp() {
        return !line.isEmpty() && (needs != null || checkedAt > 0);
    }

    /** The needs-you words ("sign in", "code", "check", "needs you"). */
    static String needsWords(String kind) {
        switch (kind) {
            case "sign_in":
                return LocaleController.getString(R.string.RelayHubLiveSignIn);
            case "code":
                return LocaleController.getString(R.string.RelayHubLiveCode);
            case "check":
                return LocaleController.getString(R.string.RelayHubLiveCheck);
            default:
                return LocaleController.getString(R.string.RelayHubLiveNeedsYou);
        }
    }

    /** The check time: HH:mm (the device's 12/24 h) today, the weekday within the last 7 calendar days, else "8 Dec". */
    static String time(long at, long now) {
        Date d = new Date(at);
        long days = Math.round((startOfDay(now) - startOfDay(at)) / 86_400_000.0); // calendar days (a DST day is 23 or 25 h)
        if (days <= 0) return LocaleController.getInstance().getFormatterDay().format(d);
        if (days < 7) return LocaleController.getInstance().getFormatterWeek().format(d);
        java.util.Locale locale = LocaleController.getInstance().getCurrentLocale();
        return new java.text.SimpleDateFormat("d MMM", locale != null ? locale : java.util.Locale.getDefault()).format(d);
    }

    private static long startOfDay(long ms) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ms);
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    /** The stamp as drawn, or null: "⚠ sign in", else the time ("checked 14:05" on a full-width card). */
    String stamp(long now) {
        if (!hasStamp()) return null;
        if (needs != null) return "\u26A0 " + needsWords(needs);
        String t = time(checkedAt, now);
        return HubCardGrid.FULL.equals(span) ? LocaleController.formatString(R.string.RelayHubLiveChecked, t) : t;
    }

    /** The card's headline: the value line, else the title (drawn in the value's style). */
    String headline() {
        return HubCardFit.headline(title, line);
    }

    /** The card's span in a grid {@code gridDp} wide (dp, fractional: px / density). */
    String span(double gridDp) {
        return HubCardFit.span(headline(), gridDp, visual != null);
    }

    String visualKind() {
        return visual != null ? visual.kind.key() : "";
    }

    String description(HubWidget w) {
        String live = "";
        if (hasStamp()) {
            live = ", " + (needs != null ? LocaleController.formatString(R.string.RelayHubLiveNeedsA11y, needsWords(needs))
                    : LocaleController.formatString(R.string.RelayHubLiveCheckedAt, time(checkedAt, System.currentTimeMillis())));
        }
        return title + (line.isEmpty() ? "" : ", " + line) + live + ", " + w.botName();
    }

    void draw(Canvas canvas, int width, int height) {
        boolean dark = Theme.isCurrentThemeDark();
        fill.setColor(Theme.getColor(dark || onGray ? Theme.key_windowBackgroundWhite : Theme.key_windowBackgroundGray));
        if (dark) fill.setColor(androidx.core.graphics.ColorUtils.blendARGB(fill.getColor(), 0xFFFFFFFF, 0.08f));
        int cardColor = fill.getColor();
        rect.set(0, 0, width, height);
        canvas.drawRoundRect(rect, dp(RADIUS_DP), dp(RADIUS_DP), fill);
        int pad = dp(PAD_DP);
        float x = pad;
        if (visual != null) {
            int size = dp(HubCardGrid.FULL.equals(span) ? VISUAL_FULL_DP : VISUAL_HALF_DP);
            float top = (height - size) / 2f;
            drawVisual(canvas, pad, top, size, cardColor, dark);
            x = pad + size + dp(VISUAL_GAP_DP);
        }
        float avail = Math.max(0, width - x - pad);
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
        // A live card's stamp trails the title row whole; the title gives way first, the pin sits before the stamp.
        String stamp = twoLines ? stamp(System.currentTimeMillis()) : null;
        float trailing = 0;
        float titleBaseline = height / 2f - dp(3);
        if (stamp != null) {
            stampPaint.setColor(needs != null ? Theme.getColor(Theme.key_color_orange) : Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            float sw = stampPaint.measureText(stamp);
            float sx = width - pad - sw;
            canvas.drawText(stamp, sx, titleBaseline, stampPaint);
            trailing = sw + dp(6);
            if (pinInRow) {
                float r = dp(6.5f);
                org.relaychat.agent.android.apps.PinMark.draw(canvas, sx - dp(4) - r, titleBaseline - dp(4), r);
                trailing += 2 * r + dp(4);
            }
        }
        CharSequence t = TextUtils.ellipsize(title, twoLines ? titlePaint : valuePaint, Math.max(0, avail - (titleX - x) - trailing), TextUtils.TruncateAt.END);
        if (twoLines) {
            CharSequence v = TextUtils.ellipsize(line, valuePaint, avail, TextUtils.TruncateAt.END);
            canvas.drawText(t, 0, t.length(), titleX, titleBaseline, titlePaint);
            canvas.drawText(v, 0, v.length(), x, height / 2f + dp(14), valuePaint);
        } else {
            Paint.FontMetrics fm = valuePaint.getFontMetrics();
            canvas.drawText(t, 0, t.length(), titleX, height / 2f - (fm.ascent + fm.descent) / 2f, valuePaint);
        }
    }

    /** The tone's colour: ok green, warn orange, bad red, info blue, neutral the theme's accent. */
    private static int toneColor(HubTemplate.Tone tone) {
        switch (tone) {
            case OK:
                return Theme.getColor(Theme.key_color_green);
            case WARN:
                return Theme.getColor(Theme.key_color_orange);
            case BAD:
                return Theme.getColor(Theme.key_color_red);
            case INFO:
                return Theme.getColor(Theme.key_color_blue);
            default:
                return Theme.getColor(Theme.key_featuredStickers_addButton);
        }
    }

    private static int alpha(int color, float a) {
        return (color & 0x00FFFFFF) | (Math.round(Math.max(0, Math.min(1, a)) * Color.alpha(color)) << 24);
    }

    /** The visual in the square at ({@code left}, {@code top}), {@code size} wide, drawn with the Canvas. */
    private void drawVisual(Canvas canvas, float left, float top, int size, int cardColor, boolean dark) {
        int color = toneColor(tone);
        switch (visual.kind) {
            case ICON: {
                if (tone == HubTemplate.Tone.NEUTRAL) {
                    fill.setColor(androidx.core.graphics.ColorUtils.blendARGB(cardColor, dark ? 0xFFFFFFFF : 0xFF000000, dark ? 0.10f : 0.06f));
                } else {
                    fill.setColor(alpha(color, 0.16f));
                }
                rect.set(left, top, left + size, top + size);
                canvas.drawRoundRect(rect, dp(9), dp(9), fill);
                iconPaint.setTextSize(Math.min(dp(20), size * 0.62f));
                iconPaint.setColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
                Paint.FontMetrics fm = iconPaint.getFontMetrics();
                // The system's emoji font (a plain drawText: the app's emoji spans need a Layout).
                canvas.drawText(visual.text, left + size / 2f, top + size / 2f - (fm.ascent + fm.descent) / 2f, iconPaint);
                break;
            }
            case SPARK: {
                double[] v = visual.values;
                float inset = dp(3), w = size - 2 * inset, h = size * 0.6f;
                float y0 = top + (size - h) / 2f;
                path.reset();
                float lx = 0, ly = 0;
                for (int i = 0; i < v.length; i++) {
                    lx = left + inset + (v.length > 1 ? w * i / (v.length - 1) : w / 2);
                    ly = (float) (y0 + h * (1 - v[i]));
                    if (i == 0) path.moveTo(lx, ly);
                    else path.lineTo(lx, ly);
                }
                stroke.setColor(color);
                stroke.setStrokeWidth(dp(2));
                canvas.drawPath(path, stroke);
                fill.setColor(color);
                canvas.drawCircle(lx, ly, dp(2.5f), fill);
                break;
            }
            case BARS: {
                double[] v = visual.values;
                int n = v.length;
                float gap = dp(n > 6 ? 1 : 2);
                float h = size * 0.7f, y0 = top + (size - h) / 2f;
                float bw = Math.max(dp(1), (size - gap * (n - 1)) / n);
                float r = Math.min(bw / 2f, dp(2));
                for (int i = 0; i < n; i++) {
                    float bh = Math.max(dp(2), (float) (h * v[i]));
                    float bx = left + i * (bw + gap);
                    fill.setColor(i == n - 1 ? color : alpha(color, 0.55f));
                    path.reset();
                    rect.set(bx, y0 + h - bh, bx + bw, y0 + h);
                    // Rounded tops only.
                    path.addRoundRect(rect, new float[]{r, r, r, r, 0, 0, 0, 0}, Path.Direction.CW);
                    canvas.drawPath(path, fill);
                }
                break;
            }
            case RING: {
                float sw = dp(3.5f);
                rect.set(left + sw / 2f, top + sw / 2f, left + size - sw / 2f, top + size - sw / 2f);
                stroke.setStrokeWidth(sw);
                stroke.setColor(alpha(color, 0.20f));
                canvas.drawArc(rect, 0, 360, false, stroke);
                if (visual.value > 0) {
                    stroke.setColor(color);
                    canvas.drawArc(rect, -90, (float) (360 * visual.value), false, stroke);
                }
                break;
            }
        }
    }
}
