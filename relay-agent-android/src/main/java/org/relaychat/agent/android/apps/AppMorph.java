package org.relaychat.agent.android.apps;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.SystemClock;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The tile → app morph (docs/relay-agent-browser.md "The morph"; iOS {@code RelayAppMorph}, {@code RelayAppView}): a
 * tap pushes the app screen without the stack's slide and morphs it out of the tile. The screen's root is a {@link Stage}
 * (transparent, so the live tab shows under it while it morphs) holding a dim of the list colour and the app's
 * {@link Stage#card}: laid out full size from the first frame, scaled to the tile's width and placed on it with a rounded
 * clip, one animator (360 ms, {@code PathInterpolator(0.2, 0, 0, 1)}, the demo's) moving the scale, the place and the
 * clip, the tile's picture cross-fading into the app over the first 35%. The ready gate: it starts when the app has
 * loaded or after 120 ms; an app not loaded by then fades in when it is (the picture flies alone). The way back runs into
 * the tile's <i>current</i> rect (or scales to 0.85 and fades when the tile is off screen); a left-edge pan scrubs it.
 * Rects are in window coordinates, measured when used.
 */
public final class AppMorph {
    public static final long DURATION_MS = 360;
    public static final long READY_GATE_MS = 120;
    /** The way back when the tile is off screen: scale to 0.85 and fade. */
    static final long SCALE_AWAY_MS = 220;
    /** DEBUG: slows the morph down (frame captures at ×10). */
    public static volatile float slowFactor = 1f;
    /** The last morph's marks and geometry (DEBUG state). */
    public static volatile JsonObject lastMarks = new JsonObject();
    public static final JsonObject lastGeometry = new JsonObject();
    public static final JsonObject lastProbe = new JsonObject();

    public static PathInterpolator curve() {
        return new PathInterpolator(0.2f, 0f, 0f, 1f);
    }

    /** The tile: its rect in window px, its picture, its corner radius (px). */
    public static final class Source {
        public final RectF rect;
        public final Bitmap picture;
        public final float radius;
        /**
         * The tile's glyph (an app icon's emoji or symbol), drawn centred at its own size over the stretched picture
         * while the picture shows (pass 4, S3: a glyph-less plate). Null: none.
         */
        public final Bitmap glyph;
        /**
         * The tile's own background as it shows on screen (opaque; 0: unknown): the card's plate while the picture
         * fades, so the plate is never a stock black or white the tile does not have (pass 5, M2).
         */
        public final int plate;
        /**
         * The picture as the tile shows at rest when that differs (the drawer's bottom fade over it), or null: shown over
         * {@link #picture} only near the slot (the first and last 20% of a card's flight; pass 8: the fade baked into the
         * flying picture ended in a dark band and a hard line).
         */
        public Bitmap restPicture;
        /** The tile's background where the drawer's fade covers it (0: none): the card's plate near the slot. */
        public int restPlate;

        public Source(RectF rect, Bitmap picture, float radius) {
            this(rect, picture, radius, null, 0);
        }

        public Source(RectF rect, Bitmap picture, float radius, Bitmap glyph) {
            this(rect, picture, radius, glyph, 0);
        }

        public Source(RectF rect, Bitmap picture, float radius, Bitmap glyph, int plate) {
            this.rect = rect;
            this.picture = picture;
            this.radius = radius;
            this.glyph = glyph;
            this.plate = plate;
        }
    }

    /** What the morph asks of the tab. */
    public interface Tile {
        /** The tile now (for the way back): null when it is not on screen. {@code landing}: the picture the tile shows when the morph lands. */
        Source current(boolean landing);

        /** Hides the real tile's glass and widget (not its name) while its picture flies, and shows it again. */
        void setHidden(boolean hidden);

        /** DEBUG: the tile as the grid sees it ({@code inWindow}, {@code onScreen}, {@code hidden}, {@code rect}, {@code grid}). */
        JsonObject debug();
    }

    private final Source source;
    private final Tile tile;
    /**
     * Called once when the app covers the tab (the open landed, or there was no morph to run): an expanded card that went
     * full screen removes its dim then (docs relay-apps-layout.md). Main thread.
     */
    public Runnable onOpened;
    private final long tappedAt = SystemClock.elapsedRealtime();
    private final Map<String, Long> marks = new LinkedHashMap<String, Long>();

    /** The tile's own background (opaque; 0: unknown): the screen's card starts in it (pass 5). */
    public int plate() {
        return source.plate;
    }

    public AppMorph(Source source, Tile tile) {
        this.source = source;
        this.tile = tile;
        lastGeometry.entrySet().clear();
        lastProbe.entrySet().clear();
    }

    public Source source() {
        return source;
    }

    public Tile tile() {
        return tile;
    }

    /** The mark was set ({@code push}, {@code morph_start}, …). */
    public boolean hasMark(String name) {
        return marks.containsKey(name);
    }

        /** Runs {@link #onOpened} once. */
    public void opened() {
        Runnable r = onOpened;
        onOpened = null;
        if (r != null) r.run();
    }

    /** {@code push}, {@code morph_start}, {@code first_load}, {@code open_done}, {@code close_start}, {@code close_done}: ms since the tap. */
    public void mark(String name) {
        if (marks.containsKey(name)) return;
        marks.put(name, SystemClock.elapsedRealtime() - tappedAt);
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Long> e : marks.entrySet()) o.addProperty(e.getKey(), e.getValue());
        lastMarks = o;
    }

    static JsonArray list(RectF r) {
        JsonArray a = new JsonArray();
        a.add(Math.round(r.left * 100) / 100.0);
        a.add(Math.round(r.top * 100) / 100.0);
        a.add(Math.round(r.width() * 100) / 100.0);
        a.add(Math.round(r.height() * 100) / 100.0);
        return a;
    }

    static RectF windowRect(View v) {
        int[] loc = new int[2];
        v.getLocationInWindow(loc);
        return new RectF(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight());
    }

    /** A picture that draws its bitmap stretched into a rect of the card (the visible part, at any clip). */
    static final class Picture extends View {
        Bitmap bitmap;
        Bitmap glyph;
        /** The card's scale (the glyph keeps its on-screen size: drawn at 1 / scale). */
        float scale = 1f;
        final RectF rect = new RectF();
        final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
        private final RectF glyphRect = new RectF();
        private final android.graphics.Rect src = new android.graphics.Rect();
        private final RectF dst = new RectF();

        Picture(Context c) {
            super(c);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (bitmap != null && !bitmap.isRecycled() && rect.width() > 0 && rect.height() > 0) {
                // Uniform scale, fitted to the rect's width from its top (iOS parity): a short picture leaves the card
                // below it; a tall one is cut at the bottom of the rect, never at the sides.
                float bw = bitmap.getWidth(), bh = bitmap.getHeight();
                if (bw <= 16 && bh <= 16) {
                    // A flat colour plate (an icon's): it fills the card.
                    canvas.drawBitmap(bitmap, null, rect, paint);
                    drawGlyph(canvas);
                    return;
                }
                float k = rect.width() / bw;
                float shown = Math.min(bh, rect.height() / k);
                src.set(0, 0, (int) bw, Math.max(1, Math.round(shown)));
                dst.set(rect.left, rect.top, rect.right, rect.top + shown * k);
                canvas.drawBitmap(bitmap, src, dst, paint);
            }
            drawGlyph(canvas);
        }

        private void drawGlyph(Canvas canvas) {
            if (glyph != null && !glyph.isRecycled() && scale > 0f) {
                float gw = glyph.getWidth() / scale, gh = glyph.getHeight() / scale;
                glyphRect.set(rect.centerX() - gw / 2f, rect.centerY() - gh / 2f, rect.centerX() + gw / 2f, rect.centerY() + gh / 2f);
                canvas.drawBitmap(glyph, null, glyphRect, paint);
            }
        }
    }

    /**
     * An app screen's root: the dim, the card (the app: its web view and capsule go into {@link #content}) and, for the
     * pan, a picture of the tab under it. Transparent while it morphs.
     */
    public static final class Stage extends FrameLayout {
        /** What the screen does for the stage. */
        public interface Host {
            /** A picture of what the app covers (the tab), for the pan; null when there is none. */
            Bitmap underlay();

            /** The pan went far enough: close the screen (its close morph continues from where the finger left it). */
            void closeByPan();

            /** The list colour (the dim). */
            int dimColor();

            /**
             * Each frame of the morph (open and way back): the card's visible bottom edge (px, in the stage), so the host
             * gives the navigation bar's strip the page's colour as the card covers it, and back as it leaves it (pass 6
             * S4, pass 8 MUST A). {@code closing}: the way back.
             */
            default void morphFrame(float cardBottom, boolean closing) {
            }

            /**
             * Each frame of the morph: the dim's alpha over the screen below ({@link #dimColor} at that alpha), so the strip
             * under the navigation bar dims with it until the card covers it (pass 10: the drawer above whitened while the
             * strip still showed it un-dimmed). Called just before {@link #morphFrame}.
             */
            default void morphDim(float alpha) {
            }

            /**
             * Each frame of the off-screen way back (no tile: the card scales down and fades out over the screen below):
             * {@code alpha} how much of the card still shows, so the strip goes back with it (pass 9: it stayed the page's
             * colour until the end).
             */
            default void morphFade(float alpha) {
            }
        }

        public final FrameLayout card;
        public final FrameLayout content;
        private final View dim;
        private final ImageView underlay;
        private final Picture picture;
        private Host host;
        private AppMorph morph;
        /** 0 = the tile, 1 = full screen. */
        private float progress = 1f;
        private float clipH;
        private float radius;
        private float endRadius;
        private int driveToken;
        private String state = "none";
        private boolean appLoaded;
        private boolean appFadedIn = true;
        private RectF from;
        private float fromRadius;
        private boolean scalingAway;
        private Runnable onClosed;
        // The left-edge pan.
        private final float edge;
        private final int slop;
        private float downX, downY;
        private boolean edgeDown, panning;
        private VelocityTracker velocity;
        private Probe probe;

        public Stage(Context context) {
            super(context);
            float d = context.getResources().getDisplayMetrics().density;
            edge = 20 * d;
            slop = ViewConfiguration.get(context).getScaledTouchSlop();
            underlay = new ImageView(context);
            underlay.setScaleType(ImageView.ScaleType.FIT_XY);
            underlay.setVisibility(GONE);
            addView(underlay, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            dim = new View(context);
            dim.setAlpha(0f);
            addView(dim, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            card = new FrameLayout(context);
            card.setPivotX(0);
            card.setPivotY(0);
            card.setClipToOutline(false);
            card.setOutlineProvider(new ViewOutlineProvider() {
                @Override
                public void getOutline(View view, Outline outline) {
                    outline.setRoundRect(0, 0, view.getWidth(), Math.round(clipH > 0 ? clipH : view.getHeight()), radius);
                }
            });
            addView(card, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            content = new FrameLayout(context);
            card.addView(content, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            picture = new Picture(context);
            picture.setAlpha(0f);
            card.addView(picture, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }

        public void setHost(Host host) {
            this.host = host;
            dim.setBackgroundColor(host.dimColor());
        }

        public AppMorph morph() {
            return morph;
        }

        public String state() {
            return state;
        }

        public float progress() {
            return progress;
        }

        /** The app's background while it is full screen (its own colour under the page). */
        public void setCardBackground(int color) {
            if (backgroundFade != null) backgroundFade.cancel();
            cardColor = color;
            card.setBackgroundColor(color);
        }

        private int cardColor;

        /** The card's colour now (the page's, the tile's or the theme's; mid-fade the blend). */
        public int cardColor() {
            return cardColor;
        }

        static int blend(int a, int b, float f) {
            float g = 1f - f;
            return ((int) (((a >>> 24) & 0xFF) * g + ((b >>> 24) & 0xFF) * f) << 24)
                    | ((int) (((a >> 16) & 0xFF) * g + ((b >> 16) & 0xFF) * f) << 16)
                    | ((int) (((a >> 8) & 0xFF) * g + ((b >> 8) & 0xFF) * f) << 8)
                    | (int) ((a & 0xFF) * g + (b & 0xFF) * f);
        }
        private android.animation.ValueAnimator backgroundFade;

        /**
         * The page's colour, learnt while the card grows: faded to over {@code ms} from the colour it has (pass 6,
         * MUST A: the icon-green plate cut to the cream page in one frame). At once when it is not morphing.
         */
        public void changeCardBackground(final int color, long ms) {
            if (color == cardColor) return;
            if (!"waiting".equals(state) && !"opening".equals(state)) {
                setCardBackground(color);
                return;
            }
            if (backgroundFade != null) backgroundFade.cancel();
            final int from = cardColor;
            android.animation.ValueAnimator a = android.animation.ValueAnimator.ofFloat(0f, 1f);
            a.setDuration(ms);
            a.addUpdateListener(an -> {
                float f = (float) an.getAnimatedValue();
                cardColor = blend(from, color, f);
                card.setBackgroundColor(cardColor);
            });
            cardColor = from;
            backgroundFade = a;
            a.start();
        }

        /** Prepares the open: the card on the tile, the picture over it (before the first frame). */
        public void prepareOpen(AppMorph m) {
            morph = m;
            from = new RectF(m.source.rect);
            fromRadius = m.source.radius;
            picture.bitmap = m.source.picture;
            picture.glyph = m.source.glyph;
            state = "waiting";
            if (appLoaded) m.mark("first_load"); // a page prewarmed on touch-down that has loaded already
            // The real tile stays until the card first draws over it (pass 4, S2: the icon went up to 180 ms before
            // the plate showed, the stage still invisible): see dispatchDraw.
            hideTileOnDraw = true;
            dim.setAlpha(0f);
            apply(0f);
            invalidate();
        }

        private boolean hideTileOnDraw;

        @Override
        public void setAlpha(float alpha) {
            super.setAlpha(alpha);
            // A property change alone does not redraw the stage's own display list: ask for it, so dispatchDraw runs.
            if (hideTileOnDraw && alpha > 0f) invalidate();
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            if (hideTileOnDraw && morph != null && getAlpha() > 0f && getWidth() > 0 && from != null) {
                hideTileOnDraw = false;
                // In the frame the card first draws on the tile (it covers it exactly; the tile goes from the next).
                morph.tile.setHidden(true);
            }
        }

        /** The display's corner radius (px; 0 without rounded corners): the morph's radius at full screen. */
        private float screenRadius() {
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                android.view.WindowInsets insets = getRootWindowInsets();
                android.view.RoundedCorner c = insets != null ? insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT) : null;
                if (c != null) return c.getRadius();
            }
            return 0f;
        }

        /** The app's page finished its first load (the gate opens; an app that missed it fades in). */
        public void appLoaded() {
            if (appLoaded) return;
            appLoaded = true;
            if (morph != null) morph.mark("first_load");
            if (!appFadedIn) {
                appFadedIn = true;
                content.animate().alpha(1f).setDuration(200).start();
            }
        }

        public boolean isAppLoaded() {
            return appLoaded;
        }

        /** Runs the open after the gate (first load or 120 ms); {@code done} when it has landed full screen. */
        public void startOpen(final Runnable done) {
            if (morph == null) {
                done.run();
                return;
            }
            // It grows at once (pass 4, S2: the plate sat still on the tile for the ready gate): an app that has not
            // loaded yet shows the tile's picture as it grows and fades in when it loads (appLoaded).
            Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    runOpen(done);
                }
            });
        }

        private void runOpen(final Runnable done) {
            if (getWidth() == 0) {
                post(new Runnable() {
                    @Override
                    public void run() {
                        runOpen(done);
                    }
                });
                return;
            }
            morph.mark("morph_start");
            // Measured when used: the tile's rect now, in window coordinates (the stage converts it).
            Source now = morph.tile.current(false);
            if (now != null) from = new RectF(now.rect);
            geometry("open", from);
            appFadedIn = appLoaded;
            content.setAlpha(appLoaded ? 1f : 0f);
            state = "opening";
            probe = Probe.start("open", this);
            animate(progress, 1f, new Runnable() {
                @Override
                public void run() {
                    state = "open";
                    morph.mark("open_done");
                    if (appLoaded) picture.setAlpha(0f);
                    hideTileOnDraw = false;
                    morph.tile.setHidden(false);
                    card.setClipToOutline(false);
                    probe.end(20);
                    done.run();
                }
            });
        }

        /**
         * The way back: into the tile's current rect (asked now, with the tab under the app again), or, when it is off
         * screen, a scale to 0.85 and a fade. {@code done} in the frame the screen should go.
         */
        public void startClose(final Runnable done) {
            if (morph == null) {
                done.run();
                return;
            }
            morph.mark("close_start");
            state = "closing";
            underlay.setVisibility(GONE);
            Source target = morph.tile.current(true);
            if (target != null) {
                from = new RectF(target.rect);
                fromRadius = target.radius;
                if (target.picture != null) picture.bitmap = target.picture;
                picture.glyph = target.glyph;
                morph.tile.setHidden(true);
                scalingAway = false;
            } else {
                scalingAway = true;
            }
            geometry("close", target != null ? target.rect : null);
            probe = Probe.start("close", this);
            animate(progress, 0f, new Runnable() {
                @Override
                public void run() {
                    state = "gone";
                    morph.mark("close_done");
                    if (!scalingAway) {
                        JsonObject landed = new JsonObject();
                        landed.add("rect", list(currentRect()));
                        synchronized (lastGeometry) {
                            lastGeometry.add("landed", landed);
                        }
                    }
                    // The real tile comes back in the frame the picture goes.
                    morph.tile.setHidden(false);
                    probe.end(30);
                    done.run();
                }
            });
        }

        /**
         * Runs the card from {@code a} to {@code b} on the display's frames (its own clock: the morph runs whatever the
         * system's animator duration scale is, which test devices often set to 0).
         */
        private void animate(final float a, final float b, final Runnable end) {
            final int token = ++driveToken;
            float span = Math.abs(b - a);
            // Off screen (no tile to land on: the drawer that opened it is gone) the scale-and-fade is short (pass 4, S7:
            // the full 360 ms with a linear fade left the app ghosting over the chat list).
            long ms = scalingAway && "closing".equals(state) ? SCALE_AWAY_MS : DURATION_MS;
            final long durationNs = Math.max(1, Math.round(ms * slowFactor * Math.max(0.15f, span))) * 1_000_000L;
            final android.view.animation.Interpolator interpolator = span >= 0.99f ? curve() : new android.view.animation.DecelerateInterpolator();
            // The display's highest refresh rate while it moves (docs relay-apps-layout.md), as the card's.
            HighFrameRate.hold(card, durationNs / 1_000_000L + 200);
            final long[] start = {-1};
            Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    if (token != driveToken) return;
                    if (start[0] < 0) start[0] = frameTimeNanos;
                    float f = Math.min(1f, (frameTimeNanos - start[0]) / (float) durationNs);
                    apply(a + (b - a) * interpolator.getInterpolation(f));
                    if (f >= 1f) {
                        end.run();
                    } else {
                        Choreographer.getInstance().postFrameCallback(this);
                    }
                }
            });
        }

        /** The card at progress {@code p} (0 the tile, 1 full screen). */
        void apply(float p) {
            progress = p;
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0 || from == null) return;
            int[] loc = new int[2];
            getLocationInWindow(loc);
            if (scalingAway && "closing".equals(state)) {
                // Off screen: scale to 0.85 around the centre and fade.
                float s = 0.85f + 0.15f * p;
                card.setPivotX(w / 2f);
                card.setPivotY(h / 2f);
                card.setScaleX(s);
                card.setScaleY(s);
                card.setTranslationX(0);
                card.setTranslationY(0);
                // The page over the list below is gone fast (pass 7: under 30% within the first third of the way back).
                float a = Math.max(0f, Math.min(1f, (p - 0.7f) / 0.3f));
                card.setAlpha(a);
                dim.setAlpha(a);
                if (host != null) {
                    host.morphDim(a);
                    host.morphFade(a);
                }
                clipH = h;
                radius = endRadius;
                card.invalidateOutline();
                return;
            }
            card.setPivotX(0);
            card.setPivotY(0);
            card.setAlpha(1f);
            float tx = from.left - loc[0], ty = from.top - loc[1];
            float s0 = from.width() / w;
            float s = s0 + (1f - s0) * p;
            card.setScaleX(s);
            card.setScaleY(s);
            card.setTranslationX(tx * (1f - p));
            card.setTranslationY(ty * (1f - p));
            float visibleH = from.height() + (h - from.height()) * p;
            clipH = visibleH / s;
            if (endRadius <= 0f) endRadius = screenRadius();
            // The tile's radius into the screen's own corners (S3), in the card's scaled coordinates.
            radius = (fromRadius + (endRadius - fromRadius) * Math.min(1f, p)) / s;
            picture.scale = s;
            card.setClipToOutline(p < 1f);
            card.invalidateOutline();
            picture.rect.set(0, 0, w, clipH);
            // The tile's picture cross-fades into the card over the first 35% (on the way back, the last 35%), loaded or
            // not (pass 6, MUST A: held until the load, it then cut in one frame). An app not loaded yet shows its card's
            // colour (the page's when known) and fades in when it loads.
            picture.setAlpha(Math.max(0f, 1f - p / 0.35f));
            picture.invalidate();
            dim.setAlpha(Math.min(1f, p));
            if (host != null && ("closing".equals(state) || "opening".equals(state) || "waiting".equals(state))) {
                host.morphDim(Math.min(1f, Math.max(0f, p)));
                host.morphFrame(ty * (1f - p) + visibleH, "closing".equals(state));
            }
        }

        /** The card's visible rect in window coordinates. */
        RectF currentRect() {
            int[] loc = new int[2];
            getLocationInWindow(loc);
            float s = card.getScaleX();
            float x = loc[0] + card.getTranslationX() + card.getPivotX() * (1 - s);
            float y = loc[1] + card.getTranslationY() + card.getPivotY() * (1 - s);
            return new RectF(x, y, x + card.getWidth() * s, y + clipH * s);
        }

        boolean flying() {
            return ("opening".equals(state) || "closing".equals(state) || "waiting".equals(state)) && isAttachedToWindow();
        }

        private void geometry(String phase, RectF used) {
            JsonObject g = new JsonObject();
            if (used != null) g.add("rect", list(used));
            JsonObject t = morph.tile.debug();
            if (t.has("rect")) g.add("tile", t.get("rect"));
            if (t.has("grid")) g.add("grid", t.get("grid"));
            g.add("appView", list(windowRect(this)));
            View root = getRootView();
            g.add("window", list(new RectF(0, 0, root.getWidth(), root.getHeight())));
            g.addProperty("tileHidden", t.has("hidden") && t.get("hidden").getAsBoolean());
            g.addProperty("scaleAway", used == null);
            synchronized (lastGeometry) {
                lastGeometry.add(phase, g);
            }
        }

        // MARK: The left-edge pan

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            // A morph prepared before the first layout (apply needs the size): place the card now, or the page shows full
            // screen for a frame before the morph starts (Fable A-N2's blank flash).
            if (changed && morph != null && from != null) apply(progress);
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                // Gesture navigation keeps the edges for Back: the middle 200 dp of the left edge (Android's limit per
                // edge) is the pan's. Back from the rest of the edge closes the app too, with the same morph.
                float d = getResources().getDisplayMetrics().density;
                int h = b - t, half = Math.round(100 * d);
                setSystemGestureExclusionRects(morph != null
                        ? java.util.Collections.singletonList(new android.graphics.Rect(0, h / 2 - half, Math.round(edge + 4 * d), h / 2 + half))
                        : java.util.Collections.<android.graphics.Rect>emptyList());
            }
        }

        /** The strip of the left edge the pan starts in (window px), for tests: {left, top, right, bottom}. */
        public int[] panStrip() {
            int[] loc = new int[2];
            getLocationInWindow(loc);
            float d = getResources().getDisplayMetrics().density;
            int half = Math.round(100 * d);
            return new int[]{loc[0], loc[1] + getHeight() / 2 - half, loc[0] + Math.round(edge), loc[1] + getHeight() / 2 + half};
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            if (morph == null || !"open".equals(state)) return super.onInterceptTouchEvent(ev);
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    downX = ev.getX();
                    downY = ev.getY();
                    edgeDown = downX <= edge;
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (edgeDown && ev.getX() - downX > slop && Math.abs(ev.getX() - downX) > Math.abs(ev.getY() - downY)) {
                        beginPan();
                        return true;
                    }
                    break;
                default:
                    edgeDown = false;
                    break;
            }
            return super.onInterceptTouchEvent(ev);
        }

        private void beginPan() {
            panning = true;
            velocity = VelocityTracker.obtain();
            Bitmap under = host != null ? host.underlay() : null;
            if (under != null) {
                underlay.setImageBitmap(under);
                underlay.setVisibility(VISIBLE);
            }
            Source target = morph.tile.current(true);
            if (target != null) {
                from = new RectF(target.rect);
                fromRadius = target.radius;
                if (target.picture != null) picture.bitmap = target.picture;
                scalingAway = false;
            }
            state = "panning";
            morph.tile.setHidden(target != null);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (!panning) return super.onTouchEvent(ev);
            velocity.addMovement(ev);
            float w = Math.max(1, getWidth());
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_MOVE: {
                    float dx = Math.max(0, ev.getX() - downX);
                    apply(1f - Math.min(1f, dx / w));
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    velocity.computeCurrentVelocity(1000);
                    float vx = velocity.getXVelocity();
                    velocity.recycle();
                    velocity = null;
                    panning = false;
                    boolean finish = ev.getActionMasked() == MotionEvent.ACTION_UP && (1f - progress > 0.35f || vx > 1000 * getResources().getDisplayMetrics().density);
                    if (finish && host != null) {
                        state = "open";
                        host.closeByPan();
                    } else {
                        state = "closing";
                        animate(progress, 1f, new Runnable() {
                            @Override
                            public void run() {
                                state = "open";
                                underlay.setVisibility(GONE);
                                underlay.setImageDrawable(null);
                                morph.tile.setHidden(false);
                                card.setClipToOutline(false);
                            }
                        });
                    }
                    return true;
                }
                default:
                    return true;
            }
        }

        /** No morph: the stage is just the screen (a host without a tile, or a screen opened another way). */
        public void plain() {
            morph = null;
            state = "none";
            dim.setAlpha(1f);
            card.setScaleX(1);
            card.setScaleY(1);
            card.setTranslationX(0);
            card.setTranslationY(0);
            card.setClipToOutline(false);
        }

        public JsonObject debugState() {
            JsonObject o = new JsonObject();
            o.addProperty("state", state);
            o.addProperty("hasMorph", morph != null);
            o.addProperty("progress", Math.round(progress * 1000) / 1000.0);
            o.addProperty("appLoaded", appLoaded);
            JsonArray strip = new JsonArray();
            for (int v : panStrip()) strip.add(v);
            o.add("panStrip", strip);
            if (morph != null) o.add("card", list(currentRect()));
            return o;
        }
    }

    /**
     * DEBUG: checks the hand-over on every frame of a morph phase (iOS {@code RelayMorphProbe}): a frame is good when the
     * tile has exactly one picture, the flying one or the real tile, never both and never neither. Keeps the longest
     * frame (a stall of the main thread shows there).
     */
    static final class Probe implements Choreographer.FrameCallback {
        private final String name;
        private final Stage stage;
        private long last = -1;
        private int frames, violations, longFrames;
        private double maxFrameMs;
        private int remainingAfterEnd = -1;
        private final JsonObject phases = new JsonObject();
        private final JsonArray samples = new JsonArray();

        private Probe(String name, Stage stage) {
            this.name = name;
            this.stage = stage;
        }

        static Probe start(String name, Stage stage) {
            Probe p = new Probe(name, stage);
            synchronized (lastProbe) {
                lastProbe.remove(name);
            }
            Choreographer.getInstance().postFrameCallback(p);
            return p;
        }

        void end(int moreFrames) {
            if (remainingAfterEnd < 0) remainingAfterEnd = moreFrames;
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            if (last >= 0) {
                double ms = (frameTimeNanos - last) / 1e6;
                maxFrameMs = Math.max(maxFrameMs, ms);
                if (ms > 34) longFrames++;
            }
            last = frameTimeNanos;
            frames++;
            String phase = stage.isAttachedToWindow() ? stage.state : "gone";
            phases.addProperty(phase, (phases.has(phase) ? phases.get(phase).getAsInt() : 0) + 1);
            // The app view is in the window and morphing (from the tile, back to it): its picture of the tile flies.
            boolean flying = stage.flying() && stage.morph != null;
            JsonObject t = stage.morph != null ? stage.morph.tile.debug() : new JsonObject();
            boolean onScreen = t.has("onScreen") && t.get("onScreen").getAsBoolean();
            boolean real = t.has("inWindow") && t.get("inWindow").getAsBoolean() && onScreen && !(t.has("hidden") && t.get("hidden").getAsBoolean());
            boolean good = "open".equals(phase) || flying != real || (!onScreen && !flying);
            if (!good) {
                violations++;
                if (samples.size() < 12) {
                    JsonObject v = new JsonObject();
                    v.addProperty("frame", frames);
                    v.addProperty("phase", phase);
                    v.addProperty("flying", flying);
                    v.addProperty("tile", real);
                    samples.add(v);
                }
            }
            if (remainingAfterEnd >= 0 && remainingAfterEnd-- == 0 || frames > 2000) {
                JsonObject o = new JsonObject();
                o.addProperty("frames", frames);
                o.addProperty("violations", violations);
                o.add("samples", samples);
                o.addProperty("maxFrameMs", Math.round(maxFrameMs * 10) / 10.0);
                o.addProperty("longFrames", longFrames);
                o.add("phases", phases);
                synchronized (lastProbe) {
                    lastProbe.add(name, o);
                }
                return;
            }
            Choreographer.getInstance().postFrameCallback(this);
        }
    }
}
