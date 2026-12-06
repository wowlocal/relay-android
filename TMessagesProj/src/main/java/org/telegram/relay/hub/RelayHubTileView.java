package org.telegram.relay.hub;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.graphics.ColorUtils;

import org.relaychat.agent.hub.HubLayout;
import org.relaychat.agent.hub.HubTemplate;
import org.relaychat.agent.hub.HubWidget;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.MessagesController;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;

/**
 * One Hub tile (docs relay-nav-activity-hub.md §5.2), drawn natively from the widget's template fields
 * ({@link HubTemplate}: {@code stat}, {@code progress}, {@code list}; anything else, raw html included, is a title-only
 * tile): a glass-like card, {@code s} = half width × 96 dp, {@code m} = full width × 96 dp, no label under it, the bot's
 * small avatar in the corner. Stale (older than {@code stale_after}) dims. A tap opens the link; a touch and hold opens
 * the tile menu (the panel's). Read-only: nothing inside is interactive.
 */
@SuppressLint("ViewConstructor")
public class RelayHubTileView extends View {
    public static final int HEIGHT_DP = 96;

    public interface Listener {
        void onTap(RelayHubTileView tile);

        void onLongPress(RelayHubTileView tile);
    }

    private final int account;
    private HubLayout.Tile tile;
    private HubTemplate model;
    private Listener listener;
    private final Paint card = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint valuePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint smallPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint unitPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private final Path path = new Path();
    private final ImageReceiver avatar = new ImageReceiver(this);
    private final AvatarDrawable avatarDrawable = new AvatarDrawable();
    private float pressed;
    private boolean down;
    private boolean longPressed;
    private final Runnable longPress = new Runnable() {
        @Override
        public void run() {
            longPressed = true;
            down = false;
            try {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            } catch (Exception ignore) {
            }
            invalidate();
            if (listener != null) listener.onLongPress(RelayHubTileView.this);
        }
    };

    public RelayHubTileView(Context context, int account) {
        super(context);
        this.account = account;
        titlePaint.setTextSize(dp(13));
        titlePaint.setTypeface(AndroidUtilities.bold());
        valuePaint.setTextSize(dp(26));
        valuePaint.setTypeface(AndroidUtilities.bold());
        smallPaint.setTextSize(dp(12));
        unitPaint.setTextSize(dp(14));
        unitPaint.setTypeface(AndroidUtilities.bold());
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(dp(0.66f));
        line.setStyle(Paint.Style.STROKE);
        line.setStrokeWidth(dp(2));
        line.setStrokeCap(Paint.Cap.ROUND);
        line.setStrokeJoin(Paint.Join.ROUND);
        avatar.setRoundRadius(dp(9));
        setClickable(true);
    }

    private boolean pinned;
    private boolean entered;
    /** The right edge of a line near the bottom (the avatar sits in the bottom right corner). */
    private float bottomRight;
    private java.util.List<HubTemplate.Fact> facts = java.util.Collections.emptyList();

    /** Always Show (a pin): a small pin glyph in the corner (relevance §5.2). */
    public void setPinned(boolean pinned) {
        if (this.pinned != pinned) {
            this.pinned = pinned;
            invalidate();
        }
    }

    /** Entered since the last open: a small accent dot (relevance §5.3, arrivals are marked, not animated). */
    public void setEntered(boolean entered) {
        if (this.entered != entered) {
            this.entered = entered;
            invalidate();
        }
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void bind(HubLayout.Tile tile) {
        this.tile = tile;
        this.model = HubTemplate.of(tile.widget);
        this.facts = model.kind == HubTemplate.Kind.TITLE ? HubTemplate.facts(tile.widget, 2) : java.util.Collections.<HubTemplate.Fact>emptyList();
        HubWidget w = tile.widget;
        long tl = RelayHub.botTlId(account, w.bot);
        TLRPC.User user = tl != 0 ? MessagesController.getInstance(account).getUser(tl) : null;
        if (user != null) {
            avatarDrawable.setInfo(account, user);
            avatar.setForUserOrChat(user, avatarDrawable);
        } else {
            avatarDrawable.setInfo(tl, w.botName(), "");
            avatar.setImageBitmap(avatarDrawable);
        }
        StringBuilder d = new StringBuilder(model.title != null ? model.title : w.title);
        if (model.kind == HubTemplate.Kind.STAT && model.value != null) d.append(", ").append(model.value).append(model.unit != null ? " " + model.unit : "");
        if (model.kind == HubTemplate.Kind.PROGRESS && model.percent != null) d.append(", ").append(Math.round(model.percent)).append("%");
        for (HubTemplate.Fact f : facts) d.append(", ").append(f);
        d.append(", from ").append(w.botName());
        if (tile.stale) d.append(", not updated recently");
        setContentDescription(d);
        setAlpha(tile.stale ? 0.55f : 1f);
        invalidate();
    }

    public HubLayout.Tile tile() {
        return tile;
    }

    public HubWidget widget() {
        return tile != null ? tile.widget : null;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        avatar.onAttachedToWindow();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        avatar.onDetachedFromWindow();
        AndroidUtilities.cancelRunOnUIThread(longPress);
        down = false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                down = true;
                longPressed = false;
                AndroidUtilities.runOnUIThread(longPress, 450);
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (ev.getX() < -dp(10) || ev.getY() < -dp(10) || ev.getX() > getWidth() + dp(10) || ev.getY() > getHeight() + dp(10)) {
                    AndroidUtilities.cancelRunOnUIThread(longPress);
                    down = false;
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
                AndroidUtilities.cancelRunOnUIThread(longPress);
                if (down && !longPressed) {
                    playSoundEffect(android.view.SoundEffectConstants.CLICK);
                    if (listener != null) listener.onTap(this);
                }
                down = false;
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                AndroidUtilities.cancelRunOnUIThread(longPress);
                down = false;
                invalidate();
                return true;
        }
        return super.onTouchEvent(ev);
    }

    private int toneColor(HubTemplate.Tone tone, int fallback) {
        if (tone == null) return fallback;
        switch (tone) {
            case OK:
                return 0xFF34C759;
            case WARN:
                return 0xFFFF9F0A;
            case BAD:
                return 0xFFFF3B30;
            case INFO:
                return Theme.getColor(Theme.key_featuredStickers_addButton);
            default:
                return fallback;
        }
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        if (tile == null || model == null) return;
        float target = down ? 1f : 0f;
        if (pressed != target) {
            pressed = target > pressed ? Math.min(1f, pressed + 0.2f) : Math.max(0f, pressed - 0.2f);
            invalidate();
        }
        float scale = 1f - 0.03f * pressed;
        canvas.save();
        canvas.scale(scale, scale, getWidth() / 2f, getHeight() / 2f);
        boolean dark = Theme.isCurrentThemeDark();
        int bg = Theme.getColor(Theme.key_windowBackgroundWhite);
        int text = Theme.getColor(Theme.key_windowBackgroundWhiteBlackText);
        int secondary = Theme.getColor(Theme.key_windowBackgroundWhiteGrayText);
        int accent = Theme.getColor(Theme.key_featuredStickers_addButton);
        int tone = toneColor(model.tone, accent);
        rect.set(dp(1), dp(1), getWidth() - dp(1), getHeight() - dp(1));
        // Uniform glass (as iOS): the tone is a small dot by the title, not a tint.
        card.setColor(ColorUtils.blendARGB(bg, dark ? 0xFFFFFFFF : 0xFF000000, dark ? 0.08f : 0.035f));
        canvas.drawRoundRect(rect, dp(20), dp(20), card);
        stroke.setColor(dark ? 0x22FFFFFF : 0x14000000);
        canvas.drawRoundRect(rect, dp(20), dp(20), stroke);
        float pad = dp(14);
        float left = pad;
        float right = getWidth() - pad;
        // The bot's avatar: the bottom right corner (as iOS); lines near the bottom stop before it.
        int a = dp(18);
        avatar.setImageCoords(getWidth() - dp(8) - a, getHeight() - dp(8) - a, a, a);
        avatar.draw(canvas);
        bottomRight = getWidth() - dp(8) - a - dp(6);
        float titleBase = pad + dp(10);
        float titleLeft = left;
        float titleRight = right;
        if (entered) {
            // Entered since the last open: a small accent dot inside the tile, before the title (A15).
            fill.setColor(accent);
            canvas.drawCircle(titleLeft + dp(3.5f), titleBase - dp(4.5f), dp(3.5f), fill);
            titleLeft += dp(11);
        }
        String size = tile.size;
        HubTemplate.Plan plan = model.plan(size);
        titlePaint.setColor(secondary);
        String title = model.title != null ? model.title : tile.widget.title;
        // One dot by a title (A-N11): the arrival dot when the tile is new, else the tone's.
        boolean toned = !entered && model.tone != null && model.tone != HubTemplate.Tone.NEUTRAL;
        String t = ellipsize(title, titlePaint, titleRight - titleLeft - (toned ? dp(12) : 0));
        canvas.drawText(t, titleLeft, titleBase, titlePaint);
        if (toned) {
            fill.setColor(tone);
            canvas.drawCircle(titleLeft + titlePaint.measureText(t) + dp(7), titleBase - dp(4.5f), dp(3.5f), fill);
        }
        switch (model.kind) {
            case STAT:
                drawStat(canvas, plan, left, right, titleBase, text, secondary, tone);
                break;
            case PROGRESS:
                drawProgress(canvas, plan, left, right, titleBase, text, secondary, tone, accent);
                break;
            case LIST:
                drawList(canvas, plan, left, Math.min(right, bottomRight), titleBase, text, secondary);
                break;
            default:
                // No template (raw html: Android has no widget runtime in the Hub): the title and up to two scalar
                // fields of the data, so the tile is not an empty box.
                drawFacts(canvas, left, right, titleBase, text, secondary);
                break;
        }
        if (pinned) {
            // Always Show (both platforms, Hub and Apps tiles): the pin straddles the top-trailing corner like the
            // NEW badge (centre ~2 dp inside the corner, partly outside the tile, a 1.5 dp ring in the background
            // colour), so the widget's own text in both top corners stays clear. The grid does not clip it.
            org.relaychat.agent.android.apps.PinMark.drawOnCorner(canvas, getWidth(), 0, dp(9), dp(2),
                    Theme.getColor(Theme.key_windowBackgroundGray), dp(1.5f));
        }
        canvas.restore();
    }

    private static String ellipsize(String s, TextPaint p, float width) {
        if (s == null) return "";
        return TextUtils.ellipsize(s, p, Math.max(0, width), TextUtils.TruncateAt.END).toString();
    }

    private void drawFacts(Canvas canvas, float left, float right, float titleBase, int text, int secondary) {
        if (facts.isEmpty()) return;
        // The first: the value line (the template typography); the second: a caption line, before the avatar.
        HubTemplate.Fact first = facts.get(0);
        float base = titleBase + dp(30);
        if (first.key == null) {
            valuePaint.setTextSize(dp(20));
            valuePaint.setColor(text);
            canvas.drawText(ellipsize(first.value, valuePaint, right - left), left, base, valuePaint);
            valuePaint.setTextSize(dp(26));
        } else {
            smallPaint.setColor(secondary);
            String k = first.key + "  ";
            float kw = Math.min(smallPaint.measureText(k), (right - left) * 0.5f);
            canvas.drawText(ellipsize(k, smallPaint, kw), left, base, smallPaint);
            unitPaint.setTextSize(dp(17));
            unitPaint.setColor(text);
            canvas.drawText(ellipsize(first.value, unitPaint, right - left - kw), left + kw, base, unitPaint);
            unitPaint.setTextSize(dp(14));
        }
        if (facts.size() > 1) {
            smallPaint.setTextSize(dp(13));
            smallPaint.setColor(secondary);
            canvas.drawText(ellipsize(facts.get(1).toString(), smallPaint, bottomRight - left), left, base + dp(20), smallPaint);
            smallPaint.setTextSize(dp(12));
        }
    }

    private void drawStat(Canvas canvas, HubTemplate.Plan plan, float left, float right, float titleBase, int text, int secondary, int tone) {
        float valueBase = titleBase + dp(34);
        float sparkLeft = right;
        if (plan.showSpark && model.spark.length >= 2) {
            sparkLeft = right - Math.min(dp(120), (right - left) * 0.38f);
            drawSpark(canvas, sparkLeft + dp(8), titleBase + dp(10), right, getHeight() - dp(32), tone); // above the avatar
        }
        valuePaint.setColor(text);
        String value = model.value != null ? model.value : "–";
        float avail = sparkLeft - left - dp(8);
        // A long headline shrinks (to 17 dp) before it is cut (A16).
        float size = dp(26);
        valuePaint.setTextSize(size);
        while (size > dp(17) && valuePaint.measureText(value) > avail) {
            size -= dp(1);
            valuePaint.setTextSize(size);
        }
        String v = ellipsize(value, valuePaint, avail);
        canvas.drawText(v, left, valueBase, valuePaint);
        float x = left + valuePaint.measureText(v) + dp(4);
        valuePaint.setTextSize(dp(26));
        if (plan.showUnit && model.unit != null && x < sparkLeft - dp(20)) {
            unitPaint.setColor(secondary);
            String u = ellipsize(model.unit, unitPaint, sparkLeft - x - dp(4));
            canvas.drawText(u, x, valueBase, unitPaint);
            x += unitPaint.measureText(u) + dp(6);
        }
        float lineBase = valueBase + dp(20);
        if (plan.showDelta && model.delta != null) {
            String arrow = "up".equals(model.trend) ? "▲ " : "down".equals(model.trend) ? "▼ " : "";
            int c = "up".equals(model.trend) ? 0xFF34C759 : "down".equals(model.trend) ? 0xFFFF3B30 : secondary;
            smallPaint.setColor(c);
            float lineRight = Math.min(sparkLeft, bottomRight);
            String d = ellipsize(arrow + model.delta, smallPaint, lineRight - left);
            canvas.drawText(d, left, lineBase, smallPaint);
            if (plan.showCaption && model.caption != null) {
                float dx = left + smallPaint.measureText(d) + dp(6);
                smallPaint.setColor(secondary);
                canvas.drawText(ellipsize(model.caption, smallPaint, lineRight - dx - dp(4)), dx, lineBase, smallPaint);
            }
        } else if (plan.showCaption && model.caption != null) {
            smallPaint.setColor(secondary);
            canvas.drawText(ellipsize(model.caption, smallPaint, Math.min(sparkLeft, bottomRight) - left - dp(4)), left, lineBase, smallPaint);
        }
    }

    private void drawSpark(Canvas canvas, float l, float t, float r, float b, int color) {
        double[] s = model.spark;
        double min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
        for (double v : s) {
            min = Math.min(min, v);
            max = Math.max(max, v);
        }
        double span = max - min;
        path.reset();
        for (int i = 0; i < s.length; i++) {
            float x = l + (r - l) * i / (float) (s.length - 1);
            float y = span == 0 ? (t + b) / 2f : (float) (b - (b - t) * (s[i] - min) / span);
            if (i == 0) path.moveTo(x, y);
            else path.lineTo(x, y);
        }
        line.setColor(color);
        canvas.drawPath(path, line);
    }

    private void drawProgress(Canvas canvas, HubTemplate.Plan plan, float left, float right, float titleBase, int text, int secondary, int tone, int accent) {
        int barColor = model.tone != null && model.tone != HubTemplate.Tone.NEUTRAL ? tone : accent;
        // With a caption line below, everything moves up so the three lines fit the tile.
        String caption = plan.showCaption && model.caption != null ? model.caption : null;
        float y = titleBase + dp(caption != null ? 15 : 22);
        if (plan.showSteps && !model.steps.isEmpty()) {
            int n = model.steps.size();
            float step = n > 1 ? (right - left - dp(8)) / (n - 1) : 0;
            line.setColor(Theme.multAlpha(secondary, 0.35f));
            canvas.drawLine(left + dp(4), y, right - dp(4), y, line);
            if (model.current > 0 && n > 1) {
                line.setColor(barColor);
                canvas.drawLine(left + dp(4), y, left + dp(4) + step * model.current, y, line);
            }
            for (int i = 0; i < n; i++) {
                float cx = left + dp(4) + step * i;
                boolean done = model.current >= 0 && i <= model.current;
                fill.setColor(done ? barColor : ColorUtils.blendARGB(Theme.getColor(Theme.key_windowBackgroundWhite), secondary, 0.4f));
                canvas.drawCircle(cx, y, i == model.current ? dp(6) : dp(4.5f), fill);
            }
        } else {
            float pct = model.percent != null ? (float) (model.percent / 100.0) : 0f;
            rect.set(left, y - dp(4), right, y + dp(4));
            fill.setColor(Theme.multAlpha(secondary, 0.22f));
            canvas.drawRoundRect(rect, dp(4), dp(4), fill);
            if (pct > 0) {
                rect.set(left, y - dp(4), left + Math.max(dp(8), (right - left) * pct), y + dp(4));
                fill.setColor(barColor);
                canvas.drawRoundRect(rect, dp(4), dp(4), fill);
            }
        }
        // The line under the bar (as iOS): the current step's label (or the percent) with the eta at its right when
        // it fits, then the caption on one line.
        float base = y + dp(caption != null ? 23 : 26);
        // Without a caption the step line is the last one: it stops before the avatar.
        if (caption == null) right = bottomRight;
        valuePaint.setTextSize(dp(caption != null ? 16 : 17));
        valuePaint.setColor(text);
        smallPaint.setTextSize(dp(12));
        smallPaint.setColor(secondary);
        String main = null;
        if (model.current >= 0 && model.current < model.steps.size()) main = model.steps.get(model.current);
        if (main == null && model.percent != null) main = Math.round(model.percent) + "%";
        String eta = plan.showEta && model.eta != null ? model.eta : null;
        float etaW = eta != null ? smallPaint.measureText(eta) : 0;
        if (main != null) {
            float mainW = valuePaint.measureText(main);
            float room = right - left;
            if (eta != null) {
                // The eta keeps its full text when it and at least a few letters of the label fit; else it is cut.
                float etaMax = Math.max(dp(36), Math.min(etaW, room - Math.min(mainW, dp(56)) - dp(8)));
                String e = ellipsize(eta, smallPaint, etaMax);
                float ew = smallPaint.measureText(e);
                if (room - ew - dp(8) >= dp(28)) {
                    canvas.drawText(e, right - ew, base, smallPaint);
                    room -= ew + dp(8);
                }
            }
            canvas.drawText(ellipsize(main, valuePaint, room), left, base, valuePaint);
        } else if (eta != null) {
            canvas.drawText(ellipsize(eta, smallPaint, right - left), left, base, smallPaint);
        }
        valuePaint.setTextSize(dp(26));
        if (caption != null) {
            smallPaint.setColor(secondary);
            canvas.drawText(ellipsize(caption, smallPaint, bottomRight - left), left, base + dp(17), smallPaint);
        }
    }

    private void drawList(Canvas canvas, HubTemplate.Plan plan, float left, float right, float titleBase, int text, int secondary) {
        int n = Math.min(plan.maxRows, model.rows.size());
        int columns = Math.max(1, plan.columns);
        int perColumn = (n + columns - 1) / columns;
        float colW = (right - left - dp(12) * (columns - 1)) / columns;
        float top = titleBase + dp(8);
        float rowH = Math.min(dp(22), (getHeight() - dp(12) - top) / Math.max(1, perColumn));
        smallPaint.setTextSize(dp(13));
        for (int i = 0; i < n; i++) {
            HubTemplate.Row row = model.rows.get(i);
            int col = i / Math.max(1, perColumn);
            int r = i % Math.max(1, perColumn);
            float x = left + col * (colW + dp(12));
            float base = top + rowH * (r + 1) - dp(5);
            float cx = x;
            if (row.state != null) {
                fill.setColor(toneColor(row.state, secondary));
                canvas.drawCircle(x + dp(4), base - dp(4.5f), dp(4), fill);
                cx += dp(13);
            }
            float valueW = 0;
            if (row.value != null) {
                unitPaint.setColor(text);
                String v = ellipsize(row.value, unitPaint, colW * 0.45f);
                valueW = unitPaint.measureText(v);
                canvas.drawText(v, x + colW - valueW, base, unitPaint);
            }
            smallPaint.setColor(text);
            canvas.drawText(ellipsize(row.label, smallPaint, colW - (cx - x) - valueW - dp(6)), cx, base, smallPaint);
        }
        smallPaint.setTextSize(dp(12));
        if (model.rows.size() > n) {
            smallPaint.setColor(secondary);
            String more = "+" + (model.rows.size() - n);
            canvas.drawText(more, right - smallPaint.measureText(more), getHeight() - dp(10), smallPaint);
        }
    }
}
