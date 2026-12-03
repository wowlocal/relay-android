package org.relaychat.agent.android.ui;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The agent's pill (docs/relay/AGENT-OFFSCREEN.md §5.2, iOS {@code AgentPresenceChip}): a capsule about 44 dp high with
 * a 30×40 thumbnail of the page, a status dot (blue working, grey idle, accent attention), "&lt;bot&gt; · &lt;host&gt;" over
 * the activity ("Needs you: …" in attention), an "Awake" glyph while the phone is kept awake, and a badge for cards
 * put away. Tap: watch; touch and hold: the menu; drag: move it (the host remembers the place). Attention pulses a
 * ring around it (1.2 s) and fires one haptic. Nothing here is focusable.
 */
public final class AgentPill extends LinearLayout {
    public interface Listener {
        void onTap();

        void onHold(View anchor);

        /** Dragged and let go: the edge it rests on and its centre's height as a share of the free height. */
        void onMoved(boolean leading, float heightShare);
    }

    public static final int BLUE = 0xFF2F7BF6;
    public static final int GREY = 0xFF9AA0A6;

    private final SheetTheme theme;
    private final ImageView thumb;
    private final View dot;
    private final GradientDrawable dotBg;
    private final TextView title;
    private final TextView line;
    private final TextView awake;
    private final TextView badge;
    private final GradientDrawable bg;
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF ringRect = new RectF();
    private ValueAnimator pulse;
    private float pulseLevel;
    private Listener listener;
    private String state = "";
    private String text = "";
    private int hapticCount;
    private int badgeCount;
    // Touch: tap, long press, drag.
    private float downX, downY, startTx, startTy;
    private boolean dragging, held;
    private final int slop;
    private final Runnable longPress = new Runnable() {
        @Override
        public void run() {
            held = true;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            if (listener != null) listener.onHold(AgentPill.this);
        }
    };

    public AgentPill(Context context, SheetTheme theme) {
        super(context);
        this.theme = theme;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        int p = SheetTheme.dp(context, 6);
        setPadding(p, p, SheetTheme.dp(context, 12), p);
        bg = new GradientDrawable();
        bg.setCornerRadius(SheetTheme.dp(context, 26));
        bg.setColor(theme.card);
        bg.setStroke(SheetTheme.dp(context, 1), theme.separator);
        setBackground(bg);
        setElevation(SheetTheme.dp(context, 10));
        setFocusable(false);
        setClickable(true);
        setWillNotDraw(false);
        setContentDescription("relay-agent-pill");

        FrameLayout thumbBox = new FrameLayout(context);
        thumb = new ImageView(context);
        thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumb.setClipToOutline(true);
        GradientDrawable thumbBg = new GradientDrawable();
        thumbBg.setCornerRadius(SheetTheme.dp(context, 8));
        thumbBg.setColor(theme.inputBackground);
        thumb.setBackground(thumbBg);
        thumbBox.addView(thumb, new FrameLayout.LayoutParams(SheetTheme.dp(context, 30), SheetTheme.dp(context, 40)));
        dot = new View(context);
        dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(GREY);
        dotBg.setStroke(SheetTheme.dp(context, 2), theme.card);
        dot.setBackground(dotBg);
        FrameLayout.LayoutParams dl = new FrameLayout.LayoutParams(SheetTheme.dp(context, 12), SheetTheme.dp(context, 12), Gravity.BOTTOM | Gravity.END);
        thumbBox.addView(dot, dl);
        addView(thumbBox, new LayoutParams(SheetTheme.dp(context, 34), SheetTheme.dp(context, 42)));

        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(VERTICAL);
        texts.setPadding(SheetTheme.dp(context, 8), 0, 0, 0);
        LinearLayout top = new LinearLayout(context);
        top.setOrientation(HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        title = text(context, 13, true, theme.primaryText);
        top.addView(title, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        awake = text(context, 11, true, 0xFFFFB300);
        awake.setText(" ⚡Awake");
        awake.setContentDescription("relay-agent-pill-awake");
        awake.setVisibility(GONE);
        top.addView(awake);
        badge = text(context, 11, true, 0xFFFFFFFF);
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setCornerRadius(SheetTheme.dp(context, 9));
        badgeBg.setColor(theme.destructive);
        badge.setBackground(badgeBg);
        badge.setGravity(Gravity.CENTER);
        badge.setMinWidth(SheetTheme.dp(context, 18));
        badge.setPadding(SheetTheme.dp(context, 5), 0, SheetTheme.dp(context, 5), 0);
        badge.setVisibility(GONE);
        LayoutParams bl = new LayoutParams(LayoutParams.WRAP_CONTENT, SheetTheme.dp(context, 18));
        bl.leftMargin = SheetTheme.dp(context, 4);
        top.addView(badge, bl);
        texts.addView(top, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        line = text(context, 12, false, theme.secondaryText);
        texts.addView(line);
        addView(texts, new LayoutParams(SheetTheme.dp(context, 170), LayoutParams.WRAP_CONTENT));

        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(SheetTheme.dp(context, 3));
        ring.setColor(theme.accent);
    }

    private static TextView text(Context context, int sp, boolean bold, int color) {
        TextView t = new TextView(context);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setFocusable(false);
        return t;
    }

    public void setListener(Listener l) {
        listener = l;
    }

    /**
     * Shows the state: {@code state} working | idle | attention | done; {@code titleText} "&lt;bot&gt; · &lt;host&gt;";
     * {@code lineText} the activity or "Needs you: …"; {@code description} the content description.
     */
    public void update(String state, String titleText, String lineText, boolean awakeOn, String description) {
        boolean attentionNow = "attention".equals(state);
        boolean was = "attention".equals(this.state);
        this.state = state;
        title.setText(titleText);
        line.setText(lineText);
        line.setTextColor(attentionNow ? theme.accent : theme.secondaryText);
        awake.setVisibility(awakeOn ? VISIBLE : GONE);
        dotBg.setColor(attentionNow ? theme.accent : "working".equals(state) ? BLUE : "done".equals(state) ? 0xFF34C759 : GREY);
        setContentDescription(description);
        text = titleText + " | " + lineText + (awakeOn ? " | Awake" : "") + (badgeCount > 0 ? " | badge " + badgeCount : "");
        if (attentionNow && !was) {
            startPulse();
            // One haptic, following the system setting (no repeat).
            hapticCount++;
            performHapticFeedback(Build.VERSION.SDK_INT >= 30 ? HapticFeedbackConstants.REJECT : HapticFeedbackConstants.LONG_PRESS);
        } else if (!attentionNow && was) {
            stopPulse();
        }
    }

    public void setThumbnail(Bitmap b) {
        if (b != null) thumb.setImageBitmap(b);
    }

    public void setBadge(int count) {
        badgeCount = count;
        badge.setText(String.valueOf(count));
        badge.setVisibility(count > 0 ? VISIBLE : GONE);
    }

    public int badge() {
        return badgeCount;
    }

    public String state() {
        return state;
    }

    public boolean pulsing() {
        return pulse != null;
    }

    public int hapticCount() {
        return hapticCount;
    }

    public String debugText() {
        return state + ": " + text;
    }

    private void startPulse() {
        stopPulse();
        pulse = ValueAnimator.ofFloat(0f, 1f);
        pulse.setDuration(1_200);
        pulse.setRepeatMode(ValueAnimator.RESTART);
        pulse.setRepeatCount(ValueAnimator.INFINITE);
        pulse.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
            @Override
            public void onAnimationUpdate(ValueAnimator a) {
                pulseLevel = (Float) a.getAnimatedValue();
                invalidate();
            }
        });
        pulse.start();
    }

    /** Every animation of the pill stops (the layer is dropped with its activity). */
    public void stopAnimations() {
        stopPulse();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if ("attention".equals(state) && pulse == null) startPulse();
    }

    @Override
    protected void onDetachedFromWindow() {
        // An infinite animator outliving the window would keep this view (and its activity) referenced.
        stopPulse();
        super.onDetachedFromWindow();
    }

    private void stopPulse() {
        if (pulse != null) pulse.cancel();
        pulse = null;
        pulseLevel = 0;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (pulse != null) {
            // The accent ring breathes out from the capsule's edge.
            float grow = SheetTheme.dp(getContext(), 1) + pulseLevel * SheetTheme.dp(getContext(), 2);
            ringRect.set(grow, grow, getWidth() - grow, getHeight() - grow);
            ring.setAlpha(Math.round(255 * (1f - 0.6f * pulseLevel)));
            float r = getHeight() / 2f;
            canvas.drawRoundRect(ringRect, r, r, ring);
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = e.getRawX();
                downY = e.getRawY();
                startTx = getTranslationX();
                startTy = getTranslationY();
                dragging = false;
                held = false;
                postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = e.getRawX() - downX, dy = e.getRawY() - downY;
                if (!dragging && !held && Math.hypot(dx, dy) > slop) {
                    dragging = true;
                    removeCallbacks(longPress);
                }
                if (dragging) {
                    setTranslationX(startTx + dx);
                    setTranslationY(startTy + dy);
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                removeCallbacks(longPress);
                if (dragging) {
                    dragging = false;
                    if (listener != null && getParent() instanceof View) {
                        View parent = (View) getParent();
                        float cx = getLeft() + getTranslationX() + getWidth() / 2f;
                        float cy = getTop() + getTranslationY() + getHeight() / 2f;
                        listener.onMoved(cx < parent.getWidth() / 2f, Math.max(0f, Math.min(1f, cy / Math.max(1, parent.getHeight()))));
                    }
                } else if (!held && listener != null) {
                    listener.onTap();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPress);
                dragging = false;
                return true;
            default:
                return true;
        }
    }

    /** The pill on screen (px), for real taps. */
    public Rect screenRect() {
        return HoldMenu.screenRect(this);
    }
}
