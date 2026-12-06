package org.relaychat.agent.android.apps;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.MotionEvent;
import android.view.View;

import org.relaychat.agent.apps.AppSummary;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.GridPacker;

/**
 * One icon of the Apps tab (iOS {@code RelayAppCell}): the app's emoji on its colour (60 dp, 14 dp corners), its name,
 * a New / Updated badge, and one status line: the data's age ("● data 3m", green under 15 minutes, orange under 2 hours,
 * red after), else "updated 2h", or "no version yet". The Browser tile is a globe on grey, "Browser", nothing else.
 * Drawn, not composed of child views; its content description carries what the person reads (TalkBack, uiautomator).
 */
public final class AppTileView extends View {
    public final GridItem item;
    private final float density;
    private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint emojiPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint namePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint agePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint badgePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint badgeFill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint globePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private int iconColor = 0xFF767D8A;
    private String emoji = "";
    private String name = "";
    private String age = "";
    private String badge;
    private float pressed;
    private boolean iconHidden;
    /** Always Show on this device: {@link PinMark} at the icon's top-trailing corner. */
    private boolean pinned;
    private int pinRing;
    private final Paint pinRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    public AppTileView(Context context, GridItem item) {
        super(context);
        this.item = item;
        this.density = context.getResources().getDisplayMetrics().density;
        emojiPaint.setTextSize(sp(30));
        emojiPaint.setTextAlign(Paint.Align.CENTER);
        namePaint.setTextSize(sp(12));
        namePaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        namePaint.setTextAlign(Paint.Align.CENTER);
        agePaint.setTextSize(sp(10));
        agePaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        agePaint.setTextAlign(Paint.Align.CENTER);
        badgePaint.setTextSize(sp(9));
        badgePaint.setTypeface(Typeface.DEFAULT_BOLD);
        badgePaint.setColor(Color.WHITE);
        badgePaint.setTextAlign(Paint.Align.CENTER);
        globePaint.setStyle(Paint.Style.STROKE);
        globePaint.setColor(Color.WHITE);
        globePaint.setStrokeWidth(dp(1.8f));
        setClickable(true);
        setLongClickable(item.type != GridItem.Type.BROWSER);
        setFocusable(true);
    }

    private float dp(float v) {
        return v * density;
    }

    private float sp(float v) {
        return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, getResources().getDisplayMetrics());
    }

    /** The Browser tile. */
    public void configureBrowser(int textColor) {
        iconColor = 0xFF767D8A;
        emoji = null;
        name = "Browser";
        age = "";
        badge = null;
        namePaint.setColor(textColor);
        setContentDescription("Browser");
        invalidate();
    }

    /** An app's tile. {@code nowMs}: wall clock for the data's age. */
    public void configure(AppSummary app, String badge, int textColor, int secondaryColor, long nowMs) {
        iconColor = color(app.color, app.id);
        emoji = app.icon != null && !app.icon.isEmpty() ? app.icon : (app.name.isEmpty() ? "?" : app.name.substring(0, 1).toUpperCase(java.util.Locale.ROOT));
        name = app.name;
        this.badge = badge;
        namePaint.setColor(textColor);
        if (app.dataUpdatedAt > 0) {
            age = "● data " + AppSummary.age(app.dataUpdatedAt, nowMs);
            double minutes = (nowMs - app.dataUpdatedAt) / 60000.0;
            agePaint.setColor(minutes < 15 ? 0xFF34C759 : (minutes < 120 ? 0xFFFF9500 : 0xFFFF3B30));
        } else if (app.headVersion() == null) {
            age = "no version yet";
            agePaint.setColor(secondaryColor);
        } else {
            age = "updated " + AppSummary.age(app.updatedAt, nowMs);
            agePaint.setColor(secondaryColor);
        }
        StringBuilder d = new StringBuilder(app.name).append(", by ").append(app.botName());
        if (badge != null) d.append(", ").append(badge);
        if (!age.isEmpty()) d.append(", ").append(age);
        setContentDescription(d.toString());
        invalidate();
    }

    public String badge() {
        return badge;
    }

    public String ageText() {
        return age;
    }

    /** iOS {@code RelayAppCell.color}: the app's hex colour, else one of eight by the id's hash. */
    public static int color(String raw, String seed) {
        if (raw != null) {
            String hex = raw.trim();
            if (hex.startsWith("#")) hex = hex.substring(1);
            if (hex.length() == 3) {
                hex = "" + hex.charAt(0) + hex.charAt(0) + hex.charAt(1) + hex.charAt(1) + hex.charAt(2) + hex.charAt(2);
            }
            if (hex.length() == 6) {
                try {
                    return 0xFF000000 | Integer.parseInt(hex, 16);
                } catch (NumberFormatException ignore) {
                    // the palette
                }
            }
        }
        int[] palette = {0x2A9DF4, 0x34C759, 0xFF9500, 0xAF52DE, 0xFF2D55, 0x5AC8FA, 0x5856D6, 0xFFCC00};
        long hash = 5381;
        for (int i = 0; i < seed.length(); i++) {
            hash = ((hash * 33) + seed.charAt(i)) & 0xFFFFFFFFL;
        }
        return 0xFF000000 | palette[(int) (hash % palette.length)];
    }

    /** The icon's rect in this view (for the morph later, and for taps). */
    public RectF iconRect() {
        float icon = dp(GridPacker.Metrics.ICON_SIZE);
        float left = (getWidth() - icon) / 2f;
        return new RectF(left, 0, left + icon, icon);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                animatePressed(1f);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                animatePressed(0f);
                break;
            default:
                break;
        }
        return super.onTouchEvent(event);
    }

    private void animatePressed(final float to) {
        android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(pressed, to);
        a.setDuration(to > 0 ? 80 : 200);
        a.addUpdateListener(new android.animation.ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(android.animation.ValueAnimator animation) {
                pressed = (Float) animation.getAnimatedValue();
                invalidate();
            }
        });
        a.start();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float w = getWidth();
        RectF icon = iconRect();
        if (!iconHidden) drawIcon(canvas, icon, 1f - 0.08f * pressed, (int) (255 * (1f - 0.15f * pressed)));

        if (badge != null) {
            String text = badge.toUpperCase(java.util.Locale.ROOT);
            float tw = badgePaint.measureText(text) + dp(10);
            float bw = Math.max(dp(16), tw);
            float right = Math.min(w, icon.right + dp(8));
            rect.set(right - bw, -dp(0), right, dp(16));
            badgeFill.setColor("New".equals(badge) ? 0xFF34C759 : 0xFF007AFF);
            canvas.drawRoundRect(rect, dp(8), dp(8), badgeFill);
            Paint.FontMetrics fm = badgePaint.getFontMetrics();
            canvas.drawText(text, rect.centerX(), rect.centerY() - (fm.ascent + fm.descent) / 2f, badgePaint);
        }
        if (pinned && !iconHidden) {
            // Always Show's pin straddles the icon's top-trailing corner as the badge does (its centre 2 dp inside the
            // corner, a ring in the background colour); just leading of the badge on the same edge when one shows.
            float cx = badge != null ? rect.left - dp(2) - dp(9) : icon.right - dp(2);
            float cy = icon.top + dp(2);
            if (pinRing != 0) {
                pinRingPaint.setColor(pinRing);
                canvas.drawCircle(cx, cy, dp(10.5f), pinRingPaint);
            }
            PinMark.draw(canvas, cx, cy, dp(9));
        }
        float y = icon.bottom + dp(6);
        CharSequence shown = TextUtils.ellipsize(name, namePaint, w + dp(12), TextUtils.TruncateAt.END);
        canvas.drawText(shown, 0, shown.length(), w / 2f, y - namePaint.getFontMetrics().ascent, namePaint);
        if (!age.isEmpty()) {
            float ay = y + dp(15) + dp(2);
            CharSequence a = TextUtils.ellipsize(age, agePaint, w + dp(16), TextUtils.TruncateAt.END);
            canvas.drawText(a, 0, a.length(), w / 2f, ay - agePaint.getFontMetrics().ascent, agePaint);
        }
    }

    private void drawIcon(Canvas canvas, RectF icon, float scale, int alpha) {
        canvas.save();
        canvas.scale(scale, scale, icon.centerX(), icon.centerY());
        iconPaint.setColor(iconColor);
        iconPaint.setAlpha(alpha);
        canvas.drawRoundRect(icon, dp(14), dp(14), iconPaint);
        if (emoji != null) {
            Paint.FontMetrics fm = emojiPaint.getFontMetrics();
            canvas.drawText(emoji, icon.centerX(), icon.centerY() - (fm.ascent + fm.descent) / 2f, emojiPaint);
        } else {
            drawGlobe(canvas, icon.centerX(), icon.centerY(), dp(15));
        }
        canvas.restore();
    }

    /** The morph flies this icon's picture: the icon hides meanwhile (its name and status stay). */
    /** The person pinned the app on this device (Always Show): the pin at the icon's top-trailing corner, as widgets. */
    public void setPinned(boolean pinned) {
        if (this.pinned == pinned) return;
        this.pinned = pinned;
        String d = String.valueOf(getContentDescription() != null ? getContentDescription() : "").replace(", always shown", "");
        setContentDescription(pinned ? d + ", always shown" : d);
        invalidate();
    }

    public boolean isPinned() {
        return pinned;
    }

    /** The pin's ring: the colour behind the tiles (the tab's background). */
    public void setPinRing(int color) {
        if (pinRing == color) return;
        pinRing = color;
        invalidate();
    }

    public void setIconHidden(boolean hidden) {
        if (iconHidden != hidden) {
            iconHidden = hidden;
            invalidate();
        }
    }

    public boolean iconHidden() {
        return iconHidden;
    }

    /** The icon alone as a picture (the morph's picture of it). */
    public android.graphics.Bitmap iconPicture() {
        RectF icon = iconRect();
        android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(Math.max(1, Math.round(icon.width())), Math.max(1, Math.round(icon.height())), android.graphics.Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.translate(-icon.left, -icon.top);
        drawIcon(c, icon, 1f, 255);
        return b;
    }

    private void drawGlobe(Canvas canvas, float cx, float cy, float r) {
        canvas.drawCircle(cx, cy, r, globePaint);
        rect.set(cx - r * 0.45f, cy - r, cx + r * 0.45f, cy + r);
        canvas.drawOval(rect, globePaint);
        canvas.drawLine(cx - r, cy, cx + r, cy, globePaint);
        canvas.drawLine(cx, cy - r, cx, cy + r, globePaint);
        float k = r * 0.5f;
        float half = (float) Math.sqrt(r * r - k * k);
        canvas.drawLine(cx - half, cy - k, cx + half, cy - k, globePaint);
        canvas.drawLine(cx - half, cy + k, cx + half, cy + k, globePaint);
    }
}
