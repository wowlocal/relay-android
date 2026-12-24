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
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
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
import org.relaychat.agent.otter.RelayOtterMotion;
import org.telegram.messenger.R;

import java.util.Random;

/**
 * The floating otter's window (docs/relay-otter.md, decisions 2 and 6; iOS {@code RelayOtterWindowNode}): a rounded
 * card with Telegram's PiP shadow (the view's elevation and outline), the dark neon glass background (navy → violet,
 * soft cyan and magenta rim light; the same in both themes, it is a «video»), the otter with headroom above the ears
 * and a contact shadow below the feet, the state rim in the agent's colours, the «!» / ✓ badge, and, tucked to the edge, the
 * dim and Telegram's pull arrow. Moods are procedural and drawn from the clock; with LiteMode's animations off nothing
 * loops (still frames with the rim and badges). Gestures go to {@link Listener} (RelayOtter).
 */
@SuppressLint("ViewConstructor")
final class RelayOtterView extends FrameLayout {
    interface Listener {
        boolean onTouch(RelayOtterView view, android.view.MotionEvent event);
    }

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
    private long jumpAt = -1;
    private long awakeUntil;
    private float interruptedAt = -1;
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
        if (event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) wake();
        return listener != null ? listener.onTouch(this, event) : super.onTouchEvent(event);
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName("android.widget.Button");
        info.setLongClickable(true);
    }

    void wake() {
        if (looping) {
            awakeUntil = SystemClock.uptimeMillis() + 8_000;
            content.invalidate();
        }
    }

    void stopMotion() {
        jumpAt = -1;
        interruptedAt = -1;
        bounceAt = 0;
        awakeUntil = 0;
        content.invalidate();
        badge.invalidate();
    }

    void setMood(RelayOtterMood m, boolean visible) {
        if (m == mood) return;
        mood = m;
        moodSince = SystemClock.uptimeMillis();
        float previous = jumpAt < 0 ? RelayOtterMotion.DURATION : (moodSince - jumpAt) / 1000f;
        interruptedAt = visible && looping && !tucked && previous < RelayOtterMotion.DURATION
                && m != RelayOtterMood.NEEDS_YOU ? previous : -1;
        jumpAt = m == RelayOtterMood.DONE && visible && looping && !tucked ? moodSince : -1;
        content.sipAt = content.glintAt = 0;
        content.nextSip = moodSince + 2_500;
        content.nextGlint = moodSince + 3_000;
        wake();
        badge.setVisibility(m == RelayOtterMood.NEEDS_YOU || m == RelayOtterMood.DONE ? VISIBLE : GONE);
        badge.setContentDescription(m == RelayOtterMood.DONE ? "✓" : "!");
        badge.invalidate();
        content.invalidate();
    }

    void setLooping(boolean on) {
        if (looping == on) return;
        looping = on;
        if (on) wake();
        else stopMotion();
    }

    void setTucked(boolean on) {
        if (tucked == on) return;
        tucked = on;
        if (on) stopMotion();
        else wake();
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
        if (!looping || tucked) return;
        bounceAt = SystemClock.uptimeMillis();
        wake();
    }

    /** Draws the window's inside: background, mascot (with the mood's motion), overlays, rim, sound bars. */
    final class Content extends View {
        private final Bitmap otter;
        private final Part tail, leftPaw, rightPaw, torso;
        private final Matrix shineMatrix = new Matrix();
        private final Path lenses = new Path();
        private final RectF unit = new RectF(0, 0, 1, 1);
        private final RelayOtterMotion pose = new RelayOtterMotion();
        private final RadialGradient contact = new RadialGradient(0, 0, 1f, 0xb8000000, 0x00000000, Shader.TileMode.CLAMP);
        private final RadialGradient smoothie = new RadialGradient(.710f, .57f, .114f,
                new int[]{0xffffc7e9, 0x80ff4ba9, 0x00ff4ba9}, null, Shader.TileMode.CLAMP);
        private final LinearGradient beam = new LinearGradient(-.066f, -.021f, .066f, .021f,
                new int[]{0x00ffffff, 0xd1ffffff, 0x00ffffff}, null, Shader.TileMode.CLAMP);
        private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint soft = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final java.util.EnumMap<RelayOtterMood, Shader> rims = new java.util.EnumMap<>(RelayOtterMood.class);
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
            // The pivots are in a unit square, in overlapping fur.
            tail = new Part(.316f, .835f, 0, .74f, .32f, .74f, .35f, .91f, .34f, 1, 0, 1);
            leftPaw = new Part(.408f, .93f, .319f, .908f, .52f, .908f, .52f, 1, .319f, 1);
            rightPaw = new Part(.755f, .927f, .673f, .91f, .86f, .91f, .86f, 1, .673f, 1);
            torso = new Part(.5f, .5f, 0, 0, 1, 0, 1, .94f, .688f, .94f, .66f, .955f,
                    .504f, .955f, .313f, .938f, .278f, .767f, 0, .74f);
            lenses.moveTo(.436f, .122f);
            lenses.cubicTo(.446f, .101f, .533f, .085f, .564f, .107f);
            lenses.cubicTo(.569f, .159f, .538f, .18f, .472f, .182f);
            lenses.cubicTo(.453f, .184f, .441f, .147f, .436f, .122f);
            lenses.close();
            lenses.moveTo(.621f, .095f);
            lenses.cubicTo(.636f, .078f, .678f, .07f, .698f, .072f);
            lenses.cubicTo(.712f, .088f, .718f, .13f, .71f, .145f);
            lenses.cubicTo(.67f, .17f, .625f, .13f, .621f, .095f);
            lenses.close();
            rim.setStyle(Paint.Style.STROKE);
            soft.setStyle(Paint.Style.STROKE);
        }

        /** Rasterize the four overlapping cutouts once at resource resolution.
         * Flight then only rotates cached bitmaps, without a stencil pass per joint. */
        private final class Part {
            private final Bitmap texture;
            private final RectF area;
            private final float pivotX, pivotY;

            Part(float x, float y, float... xy) {
                pivotX = x;
                pivotY = y;
                float minX = 1, minY = 1, maxX = 0, maxY = 0;
                Path path = new Path();
                for (int i = 0; i < xy.length; i += 2) {
                    float px = xy[i], py = xy[i + 1];
                    minX = Math.min(minX, px);
                    minY = Math.min(minY, py);
                    maxX = Math.max(maxX, px);
                    maxY = Math.max(maxY, py);
                    if (i == 0) path.moveTo(px, py);
                    else path.lineTo(px, py);
                }
                path.close();
                if (otter == null) {
                    texture = null;
                    area = unit;
                    return;
                }
                int w = otter.getWidth(), h = otter.getHeight();
                int l = (int) (minX * w), t = (int) (minY * h);
                int r = (int) Math.ceil(maxX * w), b = (int) Math.ceil(maxY * h);
                texture = Bitmap.createBitmap(r - l, b - t, Bitmap.Config.ARGB_8888);
                area = new RectF((float) l / w, (float) t / h, (float) r / w, (float) b / h);
                Canvas layer = new Canvas(texture);
                layer.translate(-l, -t);
                layer.scale(w, h);
                layer.clipPath(path);
                layer.drawBitmap(otter, null, unit, bitmapPaint);
            }

            void draw(Canvas canvas, float radians) {
                canvas.save();
                canvas.rotate((float) Math.toDegrees(radians), pivotX, pivotY);
                canvas.drawBitmap(texture, null, area, bitmapPaint);
                canvas.restore();
            }
        }

        /** Draw one articulated pose and the two highlights in local coordinates. */
        private void drawOtter(Canvas canvas, float sip, float shine, float glow) {
            if (otter == null) return;
            if (pose.tail == 0 && pose.feet == 0) {
                canvas.drawBitmap(otter, null, unit, bitmapPaint);
            } else {
                tail.draw(canvas, pose.tail);
                leftPaw.draw(canvas, pose.feet * .26f);
                rightPaw.draw(canvas, -pose.feet * .24f);
                torso.draw(canvas, 0);
            }

            if (glow > 0) {
                fill.setShader(smoothie);
                fill.setAlpha(Math.round(255 * glow));
                canvas.drawRect(unit, fill);
                fill.setShader(null);
                fill.setAlpha(255);
            }
            if (sip >= 0f && sip < 1f) {
                float u = Math.min(1f, sip / .74f);
                float v = Math.max(0f, (sip - .74f) / .26f);
                float x = .709f - .022f * u - .010f * v - .040f * v * v;
                float y = .459f - .176f * u - .034f * v - .004f * v * v;
                fill.setColor(0xffff8fc8);
                fill.setAlpha(Math.round(255 * Math.min(1f, Math.min(sip / .15f, (1 - sip) / .2f))));
                canvas.drawCircle(x, y, .0215f, fill);
                fill.setAlpha(255);
            }
            if (shine >= 0 && shine <= 1) {
                shineMatrix.setTranslate(.26f + .56f * shine, .1f);
                beam.setLocalMatrix(shineMatrix);
                fill.setShader(beam);
                canvas.drawPath(lenses, fill);
                fill.setShader(null);
            }
        }

        private void shaders(int w, int h) {
            if (w == shaderW && h == shaderH) return;
            rims.clear();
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
            final boolean live = looping && !tucked && now < awakeUntil;
            final long t = live ? now - moodSince : 0;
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

            final float side = h * RelayOtterMotion.SIZE;
            final float ground = h * RelayOtterMotion.GROUND;
            final float mx = (w - side) * .30f;
            final float scale = w / (float) dp(124);
            final boolean attention = mood == RelayOtterMood.NEEDS_YOU;
            final float jumpTime = live && jumpAt >= 0 ? (now - jumpAt) / 1000f : RelayOtterMotion.DURATION;
            final boolean jumping = jumpTime >= 0 && jumpTime < RelayOtterMotion.DURATION;
            float seconds = live && attention ? (since % 2000) / 1000f : jumpTime;
            boolean settling = live && interruptedAt >= 0 && since < 180;
            pose.sample(settling ? interruptedAt : seconds, attention);
            if (settling) pose.settle(since / 180f);
            if (live && attention && awakeUntil - now < 320) pose.settle(1f - (awakeUntil - now) / 320f);
            float sx = pose.width, sy = pose.height;
            float rotation = pose.tilt;
            float lift = pose.lift;
            float sip = -1f, shine = -1f;
            float glow = mood == RelayOtterMood.THINKING ? .7f : 0f;
            if (live) {
                if (mood == RelayOtterMood.IDLE || mood == RelayOtterMood.DONE) {
                    sy *= 1f + .015f * (float) (.5 - .5 * Math.cos(2 * Math.PI * (t % 3200) / 3200.0));
                    if (jumping) {
                        shine = (jumpTime - .2f) / .41f;
                    } else {
                        if (now >= nextSip && sipAt == 0) sipAt = now;
                        if (sipAt != 0) {
                            sip = (now - sipAt) / 600f;
                            if (sip >= 1f) {
                                sipAt = 0;
                                sip = -1f;
                                nextSip = now + 7_000 + random.nextInt(4_000);
                            }
                        }
                        if (now >= nextGlint && glintAt == 0) glintAt = now;
                        if (glintAt != 0) {
                            shine = (now - glintAt) / 750f;
                            if (shine >= 1) {
                                glintAt = 0;
                                nextGlint = now + 5_000 + random.nextInt(5_000);
                            }
                        }
                    }
                } else if (mood == RelayOtterMood.THINKING) {
                    sip = ((since % 1100) - 200) / 450f;
                    glow = .25f + .65f * (float) (.5 - .5 * Math.cos(2 * Math.PI * (since % 1200) / 1200.0));
                    sy *= 1f + .015f * (float) (.5 - .5 * Math.cos(2 * Math.PI * (t % 1800) / 1800.0));
                } else if (mood == RelayOtterMood.SPEAKING) {
                    double phase = 2 * Math.PI * (since % 680) / 680.0;
                    rotation += .022f * (float) Math.sin(phase);
                    lift += .014f * (float) (.5 - .5 * Math.cos(2 * phase));
                }
                if (bounceAt != 0 && !jumping) {
                    float u = (now - bounceAt) / 450f;
                    if (u < 1f) {
                        float s = (float) Math.sin(Math.PI * u);
                        sy *= 1f - .045f * s;
                        sx *= 1f + .025f * s;
                    } else {
                        bounceAt = 0;
                    }
                }
            }

            // The contact shadow stays on the floor when the paws lift.
            canvas.save();
            canvas.translate(w * .505f, ground - side * .0215f);
            canvas.scale(w * .39f * pose.shadowSize, side * .0525f);
            fill.setShader(contact);
            fill.setAlpha(Math.round(255 * pose.shadowOpacity));
            canvas.drawRect(-1, -1, 1, 1, fill);
            fill.setAlpha(255);
            fill.setShader(null);
            canvas.restore();

            canvas.save();
            canvas.translate(mx + .54f * side + pose.drift * h, ground - lift * h);
            canvas.rotate((float) Math.toDegrees(rotation));
            canvas.scale(sx * side, sy * side);
            canvas.translate(-.54f, -1);
            drawOtter(canvas, sip, shine, glow);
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
            if (!rims.containsKey(mood)) rims.put(mood, new LinearGradient(0, 0, w, h, c1, c2, Shader.TileMode.CLAMP));
            rim.setShader(rims.get(mood));
            rim.setStrokeWidth(sw);
            rim.setAlpha((int) (255 * alpha));
            canvas.drawRoundRect(rect, radius - ri, radius - ri, rim);

            if (live && isShown() && getAlpha() > 0f) {
                // Render a one-shot jump on vsync. Keep slower loops at most 30 fps.
                if (jumping || settling) postInvalidateOnAnimation();
                else postInvalidateDelayed(33);
            }
        }
    }

    /** The «!» (needs you) or ✓ (done) badge; a badge, not a control: touches go to the window. */
    final class Badge extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path check = new Path();
        private LinearGradient success, alert;
        private final RelayOtterMotion pose = new RelayOtterMotion();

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
            int alpha = 255;
            if (done) {
                float t = jumpAt < 0 ? RelayOtterMotion.DURATION : (SystemClock.uptimeMillis() - jumpAt) / 1000f;
                pose.sample(t, false);
                canvas.scale(.93f * pose.badgeScale, .93f * pose.badgeScale, w / 2, h / 2);
                alpha = Math.round(255 * pose.badgeOpacity);
                if (t < .56f && isShown()) postInvalidateOnAnimation();
            }
            fill.setAlpha(alpha);
            fill.setStyle(Paint.Style.FILL);
            if (success == null) {
                success = new LinearGradient(0, 0, w, h, GREEN, GREEN_LIGHT, Shader.TileMode.CLAMP);
                alert = new LinearGradient(0, 0, w, h, ORANGE, ORANGE_LIGHT, Shader.TileMode.CLAMP);
            }
            fill.setShader(done ? success : alert);
            canvas.drawCircle(w / 2, h / 2, w / 2, fill);
            fill.setShader(null);
            if (done) {
                fill.setStyle(Paint.Style.STROKE);
                fill.setColor(Color.WHITE);
                fill.setAlpha(alpha);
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
