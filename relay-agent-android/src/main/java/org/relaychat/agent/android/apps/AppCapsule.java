package org.relaychat.agent.android.apps;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.view.View;
import android.widget.LinearLayout;

/**
 * The app screen's corner capsule (iOS {@code RelayAppCapsule}): ⋯ (the menu) and ✕ (close), 88 × 34 dp, a translucent
 * pill with a hairline over the app's top-right corner. Two child buttons, so each has its own content description
 * ("More", "Close") for TalkBack and uiautomator. In an expanded card (docs relay-apps-layout.md, {@link #setCard}) the
 * second is ⤢ "Full Screen" (the card closes with a tap beside it, a swipe down or Back); its click is still
 * {@link Listener#onClose}, which the card's owner routes to full screen.
 */
public final class AppCapsule extends LinearLayout {
    public interface Listener {
        void onMore(View anchor);

        void onClose();
    }

    private final float density;
    private final Glyph more;
    private final Glyph close;
    private final GradientDrawable background = new GradientDrawable();
    private boolean dark;

    public AppCapsule(Context context, final Listener listener) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        setOrientation(HORIZONTAL);
        background.setCornerRadius(dp(17));
        setBackground(background);
        setElevation(dp(2));
        more = new Glyph(context, true);
        more.setContentDescription("More");
        more.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onMore(AppCapsule.this);
            }
        });
        close = new Glyph(context, false);
        close.setContentDescription("Close");
        close.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onClose();
            }
        });
        addView(more, new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        addView(close, new LayoutParams(0, LayoutParams.MATCH_PARENT, 1f));
        setDark(false);
    }

    private float dp(float v) {
        return v * density;
    }

    public int widthPx() {
        return Math.round(dp(88));
    }

    public int heightPx() {
        return Math.round(dp(34));
    }

    public void setDark(boolean dark) {
        this.dark = dark;
        background.setColor(dark ? 0xD92C2C2E : 0xE6F7F7F8);
        background.setStroke(Math.max(1, Math.round(dp(0.5f))), dark ? 0x40FFFFFF : 0x40808080);
        more.setColor(dark ? 0xFFFFFFFF : 0xFF000000);
        close.setColor(dark ? 0xFFFFFFFF : 0xFF000000);
        invalidate();
    }

    /** In a card: ⤢ "Full Screen" instead of ✕ "Close" (the same button, the same listener). */
    public void setCard(boolean card) {
        close.expand = card;
        close.setContentDescription(card ? "Full Screen" : "Close");
        close.invalidate();
    }

    public boolean isCard() {
        return close.expand;
    }

    /** The ⋯ and ✕ halves on screen (debug remote, real taps). */
    public Rect moreRect() {
        return screenRect(more);
    }

    public Rect closeRect() {
        return screenRect(close);
    }

    static Rect screenRect(View v) {
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return new Rect(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight());
    }

    private final Paint divider = new Paint();

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        divider.setColor(dark ? 0x59FFFFFF : 0x59808080);
        float x = getWidth() / 2f;
        canvas.drawRect(x - dp(0.25f), dp(8), x + dp(0.25f), getHeight() - dp(8), divider);
    }

    /** One half: three dots or a cross. */
    static final class Glyph extends View {
        private final boolean dots;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float density;

        Glyph(Context context, boolean dots) {
            super(context);
            this.dots = dots;
            this.density = context.getResources().getDisplayMetrics().density;
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeWidth(2f * density);
            setClickable(true);
            setFocusable(true);
            android.util.TypedValue tv = new android.util.TypedValue();
            if (context.getTheme().resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, tv, true)) {
                setBackgroundResource(tv.resourceId);
            }
        }

        /** ⤢ (two arrows out to the corners) instead of ✕. */
        boolean expand;

        void setColor(int color) {
            paint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            if (dots) {
                float r = 1.9f * density, gap = 6f * density;
                for (int i = -1; i <= 1; i++) canvas.drawCircle(cx + i * gap, cy, r, paint);
            } else if (expand) {
                // Two arrows: to the top right and the bottom left.
                float s = 6f * density, h = 3.5f * density, g = 1.2f * density;
                canvas.drawLine(cx + g, cy - g, cx + s, cy - s, paint);
                canvas.drawLine(cx + s, cy - s, cx + s - h, cy - s, paint);
                canvas.drawLine(cx + s, cy - s, cx + s, cy - s + h, paint);
                canvas.drawLine(cx - g, cy + g, cx - s, cy + s, paint);
                canvas.drawLine(cx - s, cy + s, cx - s + h, cy + s, paint);
                canvas.drawLine(cx - s, cy + s, cx - s, cy + s - h, paint);
            } else {
                float s = 5.5f * density;
                canvas.drawLine(cx - s, cy - s, cx + s, cy + s, paint);
                canvas.drawLine(cx + s, cy - s, cx - s, cy + s, paint);
            }
        }
    }
}
