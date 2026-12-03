package org.relaychat.agent.android.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

/**
 * The attention glow (docs/relay/AGENT-OFFSCREEN.md §5.3, iOS {@code AgentEdgeGlowView}): a 2 dp accent stroke along
 * the screen's edges, breathing between 15 % and 35 % alpha. Draws only; never takes a touch.
 */
public final class EdgeGlow extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private ValueAnimator breathing;
    private float level;

    public EdgeGlow(Context context, int accent) {
        super(context);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(SheetTheme.dp(context, 2));
        paint.setColor(accent);
        setClickable(false);
        setFocusable(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        setWillNotDraw(false);
        setVisibility(GONE);
    }

    public void setGlowing(boolean on) {
        if (on == isGlowing()) return;
        if (on) {
            setVisibility(VISIBLE);
            breathing = ValueAnimator.ofFloat(0.15f, 0.35f);
            breathing.setDuration(1_600);
            breathing.setRepeatMode(ValueAnimator.REVERSE);
            breathing.setRepeatCount(ValueAnimator.INFINITE);
            breathing.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator a) {
                    level = (Float) a.getAnimatedValue();
                    invalidate();
                }
            });
            breathing.start();
        } else {
            if (breathing != null) breathing.cancel();
            breathing = null;
            setVisibility(GONE);
        }
    }

    public boolean isGlowing() {
        return getVisibility() == VISIBLE;
    }

    /** Whether the breathing animator runs (debug, the leak check). */
    public boolean isAnimating() {
        return breathing != null && breathing.isRunning();
    }

    @Override
    protected void onDetachedFromWindow() {
        // An infinite animator outliving the window would keep this view (and its activity) referenced.
        setGlowing(false);
        super.onDetachedFromWindow();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float half = paint.getStrokeWidth() / 2f;
        rect.set(half, half, getWidth() - half, getHeight() - half);
        paint.setAlpha(Math.round(255 * level));
        float r = SheetTheme.dp(getContext(), 18);
        canvas.drawRoundRect(rect, r, r, paint);
    }
}
