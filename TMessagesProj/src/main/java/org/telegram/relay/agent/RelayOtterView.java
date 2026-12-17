package org.telegram.relay.agent;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.AndroidUtilities.dpf2;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;

import org.relaychat.agent.otter.RelayOtterMood;
import org.telegram.messenger.R;

import java.util.Random;

/**
 * The floating otter's window (docs/relay-otter.md, decisions 2 and 6; iOS {@code RelayOtterWindowNode}): a rounded
 * card with Telegram's PiP shadow (the view's elevation and outline), the dark neon glass background (navy → violet,
 * soft cyan and magenta rim light; the same in both themes, it is a «video»), the cut-out mascot bottom-aligned and a
 * little wider than the window, the state rim in the agent's colours, the «!» / ✓ badge, and, tucked to the edge, the
 * dim and Telegram's pull arrow. Moods are procedural and drawn from the clock; with LiteMode's animations off nothing
 * loops (still frames with the rim and badges). Gestures go to {@link Listener} (RelayOtter).
 */
@SuppressLint("ViewConstructor")
final class RelayOtterView extends FrameLayout {
    interface Listener {
        boolean onTouch(RelayOtterView view, android.view.MotionEvent event);
    }

    /** The mascot's straw and brain in the image's normalized coordinates (~/relay-builds/mascot/out/otter-geometry.json). */
    private static final float STRAW_CUP_X = 0.6964f, STRAW_CUP_Y = 0.6f;
    private static final float STRAW_MOUTH_X = 0.6128f, STRAW_MOUTH_Y = 0.3784f;
    private static final float GLASSES_L = 0.1922f, GLASSES_T = 0.1079f, GLASSES_R = 0.7632f, GLASSES_B = 0.3237f;
    /** The mascot is drawn this much wider than the window (130 on 124): its sides clip by about 3 dp. */
    private static final float MASCOT_WIDTH_RATIO = 130f / 124f;

    static final int VIOLET = 0xff7d63ff, VIOLET_LIGHT = 0xffa48fff;
    static final int ORANGE = 0xffff8a00, ORANGE_LIGHT = 0xffffb340;
    static final int CYAN = 0xff22d3ee, CYAN_LIGHT = 0xff67e8f9;
    static final int GREEN = 0xff34c759, GREEN_LIGHT = 0xff7ee2a0;

    final Content content;
    final Badge badge;
    final TuckOverlay overlay;
    Listener listener;

    RelayOtterMood mood = RelayOtterMood.IDLE;
    long moodSince = SystemClock.uptimeMillis();
    boolean looping = true;
    boolean tucked;
    /** While dragged past a side edge: TRUE left, FALSE right, null none (the pull arrow, straight). */
    Boolean dragEdge;
    /** A one-off bounce (the sheet collapsed into the otter, or it came back): its start, 0 none. */
    long bounceAt;

    RelayOtterView(Context context) {
        super(context);
        setClipChildren(true);
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dpf2(org.relaychat.agent.otter.RelayOtterGeometry.Defaults.CORNER_RADIUS));
            }
        });
        setClipToOutline(true);
        // Telegram's PiP shadow: a soft, deep one.
        setElevation(dp(10));
        if (Build.VERSION.SDK_INT >= 28) {
            setOutlineAmbientShadowColor(0xff000000);
            setOutlineSpotShadowColor(0xff000000);
        }
        content = new Content(context);
        addView(content, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        badge = new Badge(context);
        LayoutParams bl = new LayoutParams(dp(24), dp(24));
        bl.gravity = android.view.Gravity.TOP | android.view.Gravity.RIGHT;
        bl.topMargin = dp(6);
        bl.rightMargin = dp(6);
        addView(badge, bl);
        badge.setVisibility(GONE);
        RelayOtter.exposeId(badge, "relay-otter-badge");
        overlay = new TuckOverlay(context);
        addView(overlay, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
        setClickable(true);
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        content.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        overlay.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    @Override
    public boolean onTouchEvent(android.view.MotionEvent event) {
        return listener != null ? listener.onTouch(this, event) : super.onTouchEvent(event);
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName("android.widget.Button");
        info.setLongClickable(true);
    }

    void setMood(RelayOtterMood m) {
        if (m == mood) return;
        mood = m;
        moodSince = SystemClock.uptimeMillis();
        badge.setVisibility(m == RelayOtterMood.NEEDS_YOU || m == RelayOtterMood.DONE ? VISIBLE : GONE);
        badge.setContentDescription(m == RelayOtterMood.DONE ? "✓" : "!");
        badge.invalidate();
        content.invalidate();
    }

    void setLooping(boolean on) {
        if (looping == on) return;
        looping = on;
        content.invalidate();
    }

    void setTucked(boolean on) {
        if (tucked == on) return;
        tucked = on;
        if (Build.VERSION.SDK_INT >= 31) {
            content.setRenderEffect(on ? android.graphics.RenderEffect.createBlurEffect(dp(5), dp(5), Shader.TileMode.CLAMP) : null);
        }
        overlay.invalidate();
    }

    void setDragEdge(Boolean edge) {
        if (edge == dragEdge || (edge != null && edge.equals(dragEdge))) return;
        dragEdge = edge;
        overlay.invalidate();
    }

    void bounce() {
        bounceAt = SystemClock.uptimeMillis();
        content.invalidate();
    }

    /** Draws the window's inside: background, mascot (with the mood's motion), overlays, rim, sound bars. */
    final class Content extends View {
        private final Bitmap otter;
        private final Bitmap brain;
        private final Bitmap glasses;
        private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint soft = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dstIn = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final RectF rect = new RectF();
        private final RectF dst = new RectF();
        private final Random random = new Random();
        private int shaderW, shaderH;
        private Shader background, cyanGlow, magentaGlow, softRim;
        /** Idle: the next sip and glint (uptime ms). */
        private long nextSip = SystemClock.uptimeMillis() + 2_500;
        private long sipAt;
        private long nextGlint = SystemClock.uptimeMillis() + 4_000;
        private long glintAt;

        Content(Context context) {
            super(context);
            BitmapFactory.Options o = new BitmapFactory.Options();
            otter = BitmapFactory.decodeResource(getResources(), R.drawable.relay_otter, o);
            brain = BitmapFactory.decodeResource(getResources(), R.drawable.relay_otter_brain, o);
            glasses = BitmapFactory.decodeResource(getResources(), R.drawable.relay_otter_glasses, o);
            rim.setStyle(Paint.Style.STROKE);
            soft.setStyle(Paint.Style.STROKE);
            dstIn.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.DST_IN));
        }

        private void shaders(int w, int h) {
            if (w == shaderW && h == shaderH) return;
            shaderW = w;
            shaderH = h;
            background = new LinearGradient(0, 0, w * 0.35f, h, new int[]{0xff0a0f2e, 0xff1b1650, 0xff3b1a72}, new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP);
            cyanGlow = new RadialGradient(w * 0.12f, h * 0.12f, w * 0.85f, new int[]{0x6622d3ee, 0x0022d3ee}, null, Shader.TileMode.CLAMP);
            magentaGlow = new RadialGradient(w * 0.95f, h * 0.9f, w * 0.85f, new int[]{0x66ff2bd6, 0x00ff2bd6}, null, Shader.TileMode.CLAMP);
            softRim = new LinearGradient(0, 0, w, h, new int[]{0x9922d3ee, 0x33ffffff, 0x99ff2bd6}, null, Shader.TileMode.CLAMP);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            final int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            shaders(w, h);
            final long now = SystemClock.uptimeMillis();
            final boolean live = looping;
            final long t = live ? now : 0;
            final long since = now - moodSince;
            final float radius = dpf2(org.relaychat.agent.otter.RelayOtterGeometry.Defaults.CORNER_RADIUS);
            rect.set(0, 0, w, h);

            // The neon glass.
            fill.setShader(background);
            canvas.drawRect(rect, fill);
            fill.setShader(cyanGlow);
            canvas.drawRect(rect, fill);
            fill.setShader(magentaGlow);
            canvas.drawRect(rect, fill);
            fill.setShader(null);

            // The mascot, bottom-aligned, a little wider than the window.
            float mw = w * MASCOT_WIDTH_RATIO;
            float mh = otter != null ? mw * otter.getHeight() / otter.getWidth() : 0;
            float mx = (w - mw) / 2f;
            float my = h - mh;
            float sx = 1f, sy = 1f, ty = 0f;
            float sip = -1f;
            float scale = w / (float) dp(124);
            if (live) {
                switch (mood) {
                    case IDLE: {
                        float breath = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * (t % 3200) / 3200.0));
                        sx = sy = 1f + 0.015f * breath;
                        if (now >= nextSip && sipAt == 0) {
                            sipAt = now;
                        }
                        if (sipAt != 0) {
                            sip = (now - sipAt) / 900f;
                            if (sip >= 1f) {
                                sipAt = 0;
                                sip = -1f;
                                nextSip = now + 7_000 + random.nextInt(4_000);
                            }
                        }
                        if (now >= nextGlint && glintAt == 0) glintAt = now;
                        break;
                    }
                    case THINKING:
                        sip = (since % 1100) / 900f;
                        if (sip > 1f) sip = -1f;
                        break;
                    case SPEAKING:
                        ty = -dpf2(2.5f) * scale * (float) Math.abs(Math.sin(Math.PI * (t % 700) / 350.0));
                        break;
                    case NEEDS_YOU: {
                        float u = (since % 2000) / 500f;
                        if (u < 1f) {
                            float s = (float) Math.sin(Math.PI * u);
                            ty = -dpf2(10) * scale * s;
                            sy = 1f + 0.03f * s;
                            sx = 1f - 0.02f * s;
                        }
                        break;
                    }
                    case DONE: {
                        float u = since / 800f;
                        if (u < 1f) {
                            float s = (float) Math.sin(Math.PI * u);
                            ty = -dpf2(14) * scale * s;
                            // Squash at the start and the landing, stretch in the air.
                            float stretch = u < 0.15f || u > 0.85f ? -0.05f * (float) Math.sin(Math.PI * (u < 0.15f ? u / 0.15f : (u - 0.85f) / 0.15f)) : 0.06f * s;
                            sy = 1f + stretch;
                            sx = 1f - stretch * 0.6f;
                        }
                        break;
                    }
                }
                if (bounceAt != 0) {
                    float u = (now - bounceAt) / 450f;
                    if (u < 1f) {
                        float s = (float) Math.sin(Math.PI * u);
                        sy *= 1f - 0.06f * s;
                        sx *= 1f + 0.05f * s;
                    } else {
                        bounceAt = 0;
                    }
                }
            }
            // A sip squashes the cheeks a little at its end.
            if (sip > 0.6f) {
                float s = (float) Math.sin(Math.PI * (sip - 0.6f) / 0.4f);
                sx *= 1f + 0.012f * s;
                sy *= 1f - 0.012f * s;
            }
            canvas.save();
            canvas.translate(0, ty);
            canvas.scale(sx, sy, w / 2f, h);
            if (otter != null) {
                dst.set(mx, my, mx + mw, my + mh);
                canvas.drawBitmap(otter, null, dst, bitmapPaint);
                // Thinking: the brain in the cup glows and pulses.
                if (mood == RelayOtterMood.THINKING && brain != null) {
                    float a = live ? 0.45f + 0.55f * (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * (since % 1100) / 1100.0)) : 0.85f;
                    bitmapPaint.setAlpha((int) (255 * a));
                    canvas.drawBitmap(brain, null, dst, bitmapPaint);
                    bitmapPaint.setAlpha(255);
                }
                // The sip: a pink bead runs up the striped straw.
                if (sip >= 0f && sip <= 1f) {
                    float p = Math.min(1f, sip / 0.75f);
                    float bx = mx + mw * (STRAW_CUP_X + (STRAW_MOUTH_X - STRAW_CUP_X) * p);
                    float by = my + mh * (STRAW_CUP_Y + (STRAW_MOUTH_Y - STRAW_CUP_Y) * p);
                    fill.setColor(0xffff5fb8);
                    fill.setAlpha((int) (255 * (p < 0.9f ? 1f : (1f - p) * 10f)));
                    canvas.drawCircle(bx, by, dpf2(2.6f) * scale, fill);
                    fill.setAlpha(255);
                }
                // The sunglasses' glint now and then (idle): a white band across their mask.
                if (glintAt != 0 && glasses != null) {
                    float g = (now - glintAt) / 700f;
                    if (g >= 1f || mood != RelayOtterMood.IDLE || !live) {
                        glintAt = 0;
                        nextGlint = now + 5_000 + random.nextInt(5_000);
                    } else {
                        float gl = mx + mw * GLASSES_L, gr = mx + mw * GLASSES_R;
                        float gt = my + mh * GLASSES_T, gb = my + mh * GLASSES_B;
                        float band = (gr - gl) * 0.35f;
                        float cx = gl - band + (gr - gl + 2 * band) * g;
                        int layer = canvas.saveLayer(gl, gt, gr, gb, null);
                        glint.setShader(new LinearGradient(cx - band, gt, cx + band, gb, new int[]{0x00ffffff, 0xd0ffffff, 0x00ffffff}, null, Shader.TileMode.CLAMP));
                        canvas.drawRect(gl, gt, gr, gb, glint);
                        canvas.drawBitmap(glasses, null, dst, dstIn);
                        canvas.restoreToCount(layer);
                    }
                }
            }
            canvas.restore();

            // Speaking: three sound bars in the bottom-left corner.
            if (mood == RelayOtterMood.SPEAKING) {
                fill.setColor(CYAN_LIGHT);
                float bw = dpf2(4) * scale, gap = dpf2(3) * scale;
                float x0 = dpf2(10) * scale, bottom = h - dpf2(10) * scale;
                for (int i = 0; i < 3; i++) {
                    float k = live ? (float) (0.5 + 0.5 * Math.sin(2 * Math.PI * ((t + i * 180) % 520) / 520.0)) : 0.4f + 0.3f * i;
                    float bh = dpf2(6) * scale + dpf2(12) * scale * k;
                    float x = x0 + i * (bw + gap);
                    canvas.drawRoundRect(x, bottom - bh, x + bw, bottom, bw / 2, bw / 2, fill);
                }
            }

            // The soft cyan/magenta rim light, then the state rim.
            float inset = dpf2(1);
            rect.set(inset, inset, w - inset, h - inset);
            soft.setShader(softRim);
            soft.setStrokeWidth(dpf2(2));
            canvas.drawRoundRect(rect, radius - inset, radius - inset, soft);
            int c1, c2;
            switch (mood) {
                case THINKING:
                    c1 = VIOLET;
                    c2 = VIOLET_LIGHT;
                    break;
                case NEEDS_YOU:
                    c1 = ORANGE;
                    c2 = ORANGE_LIGHT;
                    break;
                case DONE:
                    c1 = GREEN;
                    c2 = GREEN_LIGHT;
                    break;
                default:
                    c1 = CYAN;
                    c2 = CYAN_LIGHT;
                    break;
            }
            float alpha = 0.85f;
            if (live && mood == RelayOtterMood.THINKING) {
                alpha = 0.55f + 0.45f * (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * (since % 1100) / 1100.0));
            } else if (live && mood == RelayOtterMood.SPEAKING) {
                alpha = 0.6f + 0.4f * (float) Math.abs(Math.sin(Math.PI * (t % 700) / 350.0));
            } else if (mood == RelayOtterMood.IDLE) {
                alpha = 0.55f;
            }
            float sw = dpf2(mood == RelayOtterMood.IDLE ? 1.5f : 2.5f);
            float ri = sw / 2f;
            rect.set(ri, ri, w - ri, h - ri);
            rim.setShader(new LinearGradient(0, 0, w, h, c1, c2, Shader.TileMode.CLAMP));
            rim.setStrokeWidth(sw);
            rim.setAlpha((int) (255 * alpha));
            canvas.drawRoundRect(rect, radius - ri, radius - ri, rim);

            if (live && isShown() && getAlpha() > 0f) {
                // ~30 fps is plenty for a breathing face (and halves the cost over the chat list's scroll).
                postInvalidateDelayed(33);
            }
        }
    }

    /** The «!» (needs you) or ✓ (done) badge; a badge, not a control: touches go to the window. */
    final class Badge extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path check = new Path();

        Badge(Context context) {
            super(context);
            text.setColor(Color.WHITE);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(Typeface.DEFAULT_BOLD);
            text.setTextSize(dpf2(15));
            setClickable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            boolean done = mood == RelayOtterMood.DONE;
            fill.setStyle(Paint.Style.FILL);
            fill.setShader(new LinearGradient(0, 0, w, h, done ? GREEN : ORANGE, done ? GREEN_LIGHT : ORANGE_LIGHT, Shader.TileMode.CLAMP));
            canvas.drawCircle(w / 2, h / 2, w / 2, fill);
            fill.setShader(null);
            if (done) {
                fill.setStyle(Paint.Style.STROKE);
                fill.setColor(Color.WHITE);
                fill.setStrokeWidth(dpf2(2.4f));
                fill.setStrokeCap(Paint.Cap.ROUND);
                fill.setStrokeJoin(Paint.Join.ROUND);
                check.reset();
                check.moveTo(w * 0.28f, h * 0.52f);
                check.lineTo(w * 0.44f, h * 0.68f);
                check.lineTo(w * 0.73f, h * 0.36f);
                canvas.drawPath(check, fill);
            } else {
                Paint.FontMetrics fm = text.getFontMetrics();
                canvas.drawText("!", w / 2, h / 2 - (fm.ascent + fm.descent) / 2, text);
            }
        }
    }

    /**
     * Tucked to the edge: the window dims (and blurs, Android 12+) and Telegram's pull arrow shows on the visible strip,
     * bent toward the screen while tucked and straight while dragged past the edge ({@code TGEmbedPIPPullArrowView}).
     */
    final class TuckOverlay extends View {
        private final Paint dim = new Paint();
        private final Paint arrow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        TuckOverlay(Context context) {
            super(context);
            dim.setColor(0x73000000);
            arrow.setColor(Color.WHITE);
            arrow.setStyle(Paint.Style.STROKE);
            arrow.setStrokeCap(Paint.Cap.ROUND);
            arrow.setStrokeJoin(Paint.Join.ROUND);
            arrow.setStrokeWidth(dpf2(3.5f));
            setClickable(false);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            boolean dragged = dragEdge != null;
            if (!tucked && !dragged) return;
            float w = getWidth(), h = getHeight();
            canvas.drawRect(0, 0, w, h, dim);
            // Tucked on the right: the left strip shows, the arrow points left (back into the screen), and the mirror.
            boolean tuckedRight = dragged ? !dragEdge : RelayOtter.tuckedRight();
            float strip = dpf2(40);
            float cx = tuckedRight ? strip / 2f : w - strip / 2f;
            float cy = h / 2f;
            float half = dpf2(11);
            float bend = dragged ? 0f : dpf2(6);
            float dir = tuckedRight ? 1f : -1f;
            path.reset();
            path.moveTo(cx + dir * bend / 2f, cy - half);
            path.lineTo(cx - dir * bend / 2f, cy);
            path.lineTo(cx + dir * bend / 2f, cy + half);
            canvas.drawPath(path, arrow);
        }
    }
}
