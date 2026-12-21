package org.relaychat.agent.android.apps;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Outline;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Choreographer;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.ImageView;


import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.apps.CardGeometry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The expanded card (docs relay-apps-layout.md; iOS {@code RelayAppCardView}): a tile of the Apps tab grows in place
 * into a card over the dimmed tab, showing the app's ordinary page (its web view and capsule, which the host puts into
 * {@link #content}) laid out at the card's size before the first frame. An overlay as large as the tab: a black dim
 * (0.40 light, 0.55 dark; no blur), the card (its background, its rounded clip), the tile's picture.
 *
 * <p>One clock (the display's frames, {@link Choreographer}) moves only compositor properties: the card's scale and
 * translation (it is laid out at the rest rect and scaled down onto the tile), its outline (the clip and the corner
 * radius), the picture's scale and alpha, the dim's alpha. Open: 400 ms, a spring that overshoots about 1%
 * ({@link CardGeometry#spring}); the picture cross-fades into the page over the first 35% (or when the page first loads:
 * the 120 ms ready gate, as the morph's). Close: 360 ms, cubic-bezier(0.2, 0, 0, 1), back into the tile's current rect
 * (or a scale and fade when it is off screen), the picture fading in over the last 35%. A swipe down scrubs the close and
 * finishes or goes back on release by position and speed. Reduce motion (animator duration scale 0): a cross-fade.
 */
public final class AppCard extends FrameLayout {
    /** What the card asks of the Apps tab that expanded it (main thread). */
    public interface Host {
        /** The tile now ({@code landing}: the picture it shows when the card lands back), or null when off screen. */
        AppMorph.Source tile(boolean landing);

        void setTileHidden(boolean hidden);

        /** What the bars cover of the card's overlay: {top, bottom} px (the keyboard is the card's own business). */
        int[] bars();

        /** The grid's side inset, px. */
        float sideInset();

        /** The manifest's {@code card_height} (dp), or null. */
        Double cardHeight();

        /**
         * The page's root scroller overscrolled at its top (clamped) since {@code sinceUptimeMs}: a downward drag the
         * page did not use itself, so it may collapse the card.
         */
        boolean pageOverscrolledTop(long sinceUptimeMs);

        /** The page does not scroll at all (shorter than the card): WebView may never report an overscroll for it. */
        boolean pageCannotScroll();

        /** ⤢ or a swipe up on the grabber's band: the page goes full screen. */
        void fullScreen();

        /** The card is gone (collapsed into its tile, or closed at once): the host lets its page go. */
        void collapsed();

        boolean isDark();

        /** The card starts or ends a flight (open, close): the host holds its picture renders meanwhile. */
        default void animating(boolean on) {
        }
    }

    public static final String WAITING = "waiting", OPENING = "opening", OPEN = "open", CLOSING = "closing", CLOSED = "closed";
    /** DEBUG: slows the card down ({@code apps do=card-slow factor=}). */
    public static volatile float slowFactor = 1f;
    /** DEBUG: animate even with the system's animations off (test devices set the scale to 0). */
    public static volatile boolean forceMotion;
    /** The last card's marks and frame probes (DEBUG state). */
    public static volatile JsonObject lastMarks = new JsonObject();
    public static final JsonObject lastProbe = new JsonObject();

    private final Host host;
    private final float density;
    private final int slop;
    private final View dim;
    /** The card: laid out at the rest rect, scaled onto the tile. */
    public final FrameLayout card;
    /** The page and its capsule go in here (the host's). */
    public final FrameLayout content;
    private final View grabber;
    private final ImageView picture;
    /** The picture as it is at rest in the slot (the drawer's fade over it), over {@link #picture} near the slot only. */
    private final ImageView restPicture;
    private int plate, restPlate;
    private ImageView handoff;
    private final GradientDrawable background = new GradientDrawable();
    private final AppMorph.Source source;
    private final long tappedAt = SystemClock.elapsedRealtime();
    private final Map<String, Long> marks = new LinkedHashMap<String, Long>();

    private String state = WAITING;
    /** In this view's coordinates (px). */
    private RectF rest = new RectF();
    private RectF tile;
    private float tileRadius;
    private boolean scaleAway;
    private float progress;
    private float clipH;
    private float radius;
    private boolean pageLoaded;
    private boolean revealOnLoad;
    /** revealPage's two fades own the picture's and the page's alphas (apply leaves them alone meanwhile). */
    private boolean revealing;
    private boolean reduced;
    private int driveToken;
    private int keyboard;
    private Probe probe;
    // The swipe.
    private float downX, downY;
    private long downAt;
    private boolean inBand, tracking, decided;
    private float closeFrom = 1f;
    private float swipeFraction;
    private VelocityTracker velocity;
    private final ViewTreeObserver.OnGlobalLayoutListener keyboardWatch = new ViewTreeObserver.OnGlobalLayoutListener() {
        @Override
        public void onGlobalLayout() {
            updateKeyboard();
        }
    };

    public AppCard(Context context, AppMorph.Source source, Host host) {
        super(context);
        this.host = host;
        this.source = source;
        this.density = context.getResources().getDisplayMetrics().density;
        this.slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setClipChildren(false);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        dim = new View(context);
        dim.setBackgroundColor(0xFF000000);
        dim.setAlpha(0f);
        dim.setContentDescription("Close");
        dim.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                collapse();
            }
        });
        addView(dim, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        card = new FrameLayout(context) {
            // Its children (the page) are laid out at the rest size only, never at the 1×1 it has before begin()
            // (HUB-026): a page that commits at 1 px and is then widened is taken by Chromium for a rotation and keeps
            // its 1 px zoom (an app ~4× too big, cut at the right). A fresh web view stays 0 × 0 until the rest
            // layout; a prewarmed one keeps the rest size it was made at.
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                if (rest.isEmpty()) {
                    setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec));
                    return;
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            }

            @Override
            protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
                if (rest.isEmpty()) return;
                super.onLayout(changed, left, top, right, bottom);
            }
        };
        card.setPivotX(0);
        card.setPivotY(0);
        card.setBackground(background);
        card.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), Math.max(1, Math.round(clipH > 0 ? clipH : view.getHeight())), radius);
            }
        });
        card.setClipToOutline(true);
        card.setTag("relay-app-card");
        addView(card, new LayoutParams(1, 1));
        content = new FrameLayout(context);
        card.addView(content, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        grabber = new View(context);
        GradientDrawable g = new GradientDrawable();
        g.setColor(0x73808080);
        g.setCornerRadius(2.5f * density);
        grabber.setBackground(g);
        grabber.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LayoutParams glp = new LayoutParams(Math.round(36 * density), Math.round(5 * density));
        glp.gravity = android.view.Gravity.TOP | android.view.Gravity.CENTER_HORIZONTAL;
        glp.topMargin = Math.round(6 * density);
        card.addView(grabber, glp);
        picture = new ImageView(context);
        // Uniform scale only (pass 7: FIT_XY with a vertical scale stretched the picture ×1.1–1.2 in flight): fitted to
        // the card's width, from its top (fillPicture; iOS's rule).
        picture.setScaleType(ImageView.ScaleType.MATRIX);
        picture.setPivotX(0);
        picture.setPivotY(0);
        picture.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        if (source.picture != null) picture.setImageBitmap(source.picture);
        card.addView(picture, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        restPicture = new ImageView(context);
        restPicture.setScaleType(ImageView.ScaleType.MATRIX);
        restPicture.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        restPicture.setAlpha(0f);
        if (source.restPicture != null) restPicture.setImageBitmap(source.restPicture);
        card.addView(restPicture, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }

    // MARK: Opening

    private float dp(float v) {
        return v * density;
    }

    public void mark(String name) {
        if (marks.containsKey(name)) return;
        marks.put(name, SystemClock.elapsedRealtime() - tappedAt);
        JsonObject o = new JsonObject();
        for (Map.Entry<String, Long> e : marks.entrySet()) o.addProperty(e.getKey(), e.getValue());
        lastMarks = o;
    }

    public String state() {
        return state;
    }

    public RectF restRect() {
        return new RectF(rest);
    }

    /** Animations are off (Reduce motion: the system's animator duration scale 0): a cross-fade instead of the flight. */
    static boolean motionReduced(Context c) {
        if (forceMotion) return false;
        if (Build.VERSION.SDK_INT >= 26 && !ValueAnimator.areAnimatorsEnabled()) return true;
        try {
            return Settings.Global.getFloat(c.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The rest rect for this overlay's size now (a pure function of the layout: {@link CardGeometry#restRect}). */
    private RectF computeRest() {
        int[] bars = host.bars();
        return restPx(density, getWidth(), getHeight(), bars[0], Math.max(bars[1], keyboard), host.sideInset(), host.cardHeight());
    }

    /** The rest rect in px, rounded one way for the card and the prewarmed page (never 1 px apart). */
    static RectF restPx(float density, int width, int height, int top, int bottom, float sideInset, Double cardHeight) {
        float[] r = CardGeometry.restRect(width / density, height / density, top / density, bottom / density, sideInset / density, cardHeight);
        return new RectF(Math.round(r[0] * density), Math.round(r[1] * density), Math.round((r[0] + r[2]) * density), Math.round((r[1] + r[3]) * density));
    }

    /** The rest size (px) for an overlay of {@code width} × {@code height} with these bars: the page is made at it. */
    public static int[] restSize(float density, int width, int height, int[] bars, float sideInset, Double cardHeight) {
        RectF r = restPx(density, width, height, bars[0], bars[1], sideInset, cardHeight);
        return new int[]{Math.round(r.width()), Math.round(r.height())};
    }

    /** The card has its rest rect (begin ran in a laid-out overlay). */
    public boolean isLaidOut() {
        return !rest.isEmpty();
    }

    /**
     * The card is in its overlay (laid out: same size as the tab): lays the page out at the rest size, puts everything
     * on the tile (first frame), and opens after the ready gate.
     */
    public void begin() {
        if (!WAITING.equals(state) || !rest.isEmpty()) return;
        if (getWidth() == 0) {
            post(new Runnable() {
                @Override
                public void run() {
                    begin();
                }
            });
            return;
        }
        getViewTreeObserver().addOnGlobalLayoutListener(keyboardWatch);
        updateKeyboard();
        rest = computeRest();
        layoutCard(rest);
        tile = local(source.rect);
        tileRadius = source.radius;
        // The tile's own background (pass 5, M2: the dark plate snapped from the tile's slate to black in one frame).
        background.setColor(source.plate != 0 ? source.plate : host.isDark() ? 0xFF000000 : 0xFFFFFFFF);
        plate = source.plate;
        restPlate = source.restPlate;
        reduced = motionReduced(getContext());
        host.setTileHidden(true);
        // Hidden while the tile's picture shows, even when the page was ready before the open (A-N4/M2): apply
        // brings it in only once the picture is gone.
        content.setAlpha(pageLoaded && picture.getVisibility() != VISIBLE ? 1f : 0f);
        if (reduced) {
            apply(1f);
            card.setAlpha(0f);
        } else {
            apply(0f);
        }
        mark("start");
        HighFrameRate.hold(card, Math.round((READY_GATE_MS + CardGeometry.OPEN_MS) * slowFactor) + 300);
        final long gate = Math.round(READY_GATE_MS * slowFactor);
        final long t0 = SystemClock.uptimeMillis();
        Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
            @Override
            public void doFrame(long frameTimeNanos) {
                if (!WAITING.equals(state)) return;
                if (!pageLoaded && SystemClock.uptimeMillis() - t0 < gate) {
                    Choreographer.getInstance().postFrameCallback(this);
                    return;
                }
                runOpen();
            }
        });
    }

    static final long READY_GATE_MS = AppMorph.READY_GATE_MS;

    private RectF local(RectF window) {
        int[] loc = new int[2];
        getLocationInWindow(loc);
        return new RectF(window.left - loc[0], window.top - loc[1], window.right - loc[0], window.bottom - loc[1]);
    }

    private void layoutCard(RectF r) {
        LayoutParams lp = (LayoutParams) card.getLayoutParams();
        lp.width = Math.round(r.width());
        lp.height = Math.round(r.height());
        lp.leftMargin = Math.round(r.left);
        lp.topMargin = Math.round(r.top);
        card.setLayoutParams(lp);
        // Laid out now (before the first frame), so the page never resizes while the card moves.
        card.measure(MeasureSpec.makeMeasureSpec(lp.width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY));
        card.layout(lp.leftMargin, lp.topMargin, lp.leftMargin + lp.width, lp.topMargin + lp.height);
    }

    private void runOpen() {
        state = OPENING;
        host.animating(true);
        revealOnLoad = !pageLoaded;
        content.setAlpha(pageLoaded && picture.getVisibility() != VISIBLE ? 1f : 0f);
        probe = Probe.start("open", this);
        mark("open_start");
        if (reduced) {
            drive(0f, 1f, 250, null, new Runnable() {
                @Override
                public void run() {
                    finishOpen();
                }
            }, true);
            return;
        }
        drive(0f, 1f, CardGeometry.OPEN_MS, SPRING, new Runnable() {
            @Override
            public void run() {
                finishOpen();
            }
        }, false);
    }

    private void finishOpen() {
        state = OPEN;
        host.animating(false);
        mark("open_done");
        if (probe != null) probe.end(10);
        if (!revealOnLoad && !revealing) {
            picture.setVisibility(GONE);
            if (pageLoaded) content.setAlpha(1f);
        } else if (revealOnLoad) {
            postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (revealOnLoad && OPEN.equals(state)) revealPage();
                }
            }, 4_000);
        }
        card.setClipToOutline(true);
        card.setAlpha(1f);
        // A rotation or the keyboard may have moved the rest rect while it opened.
        relayout();
        sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED);
    }

    /**
     * The card is at rest now (an open on its way is finished at once: the agent's app_open promotes it to full
     * screen). False while it closes or is gone.
     */
    public boolean snapOpen() {
        if (OPEN.equals(state)) return true;
        if (!WAITING.equals(state) && !OPENING.equals(state)) return false;
        // Not laid out yet (begin waits for the overlay's size): no rest rect to snap to; the caller tries again.
        if (rest.isEmpty()) return false;
        driveToken++;
        if (WAITING.equals(state)) {
            revealOnLoad = !pageLoaded;
            if (probe == null) probe = Probe.start("open", this);
        }
        state = OPENING;
        if (reduced) {
            fadeTo(1f);
        } else {
            apply(1f);
        }
        if (revealing) {
            // Snapped mid-reveal: the swap ends at once (the picture goes, then the page shows: never both).
            picture.animate().cancel();
            content.animate().cancel();
            revealing = false;
        }
        finishOpen();
        return true;
    }

    /** The page finished its first load (the gate opens; a card that opened without it fades it in). */
    public void pageLoaded() {
        if (pageLoaded) return;
        pageLoaded = true;
        mark("first_load");
        if (revealOnLoad && (OPENING.equals(state) || OPEN.equals(state))) revealPage();
    }

    private void revealPage() {
        revealOnLoad = false;
        revealing = true;
        // The tile's picture goes first, then the page comes (review 3, A-N4): one after the other, never text over text.
        // The two fades own both alphas (apply, still driving the open, leaves them alone: M2 saw it set the page to 1
        // while the picture was still fading).
        content.animate().cancel();
        content.setAlpha(0f);
        picture.animate().alpha(0f).setDuration(Math.round(120 * picture.getAlpha())).withEndAction(new Runnable() {
            @Override
            public void run() {
                if (!revealing) return;
                picture.setAlpha(0f);
                if (OPEN.equals(state)) picture.setVisibility(GONE);
                content.animate().alpha(1f).setDuration(160).withEndAction(new Runnable() {
                    @Override
                    public void run() {
                        revealing = false;
                    }
                }).start();
            }
        }).start();
    }

    // MARK: The clock

    interface Curve {
        float at(float f);
    }

    static final Curve SPRING = new Curve() {
        @Override
        public float at(float f) {
            return CardGeometry.spring(f);
        }
    };

    static final Curve CLOSE = new Curve() {
        @Override
        public float at(float f) {
            return CardGeometry.closeCurve(f);
        }
    };

    /**
     * Runs the progress from {@code a} to {@code b} on the display's frames over {@code ms} (× the slow factor) with
     * {@code curve} (null: linear), its own clock (the system's animator scale does not apply: a cross-fade is chosen for
     * reduce motion instead). {@code fade}: the reduced-motion cross-fade (alpha only).
     */
    private void drive(final float a, final float b, long ms, final Curve curve, final Runnable end, final boolean fade) {
        final int token = ++driveToken;
        final long durationNs = Math.max(1, Math.round(ms * slowFactor)) * 1_000_000L;
        final long[] start = {-1};
        HighFrameRate.hold(card, Math.round(ms * slowFactor) + 200);
        Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
            @Override
            public void doFrame(long frameTimeNanos) {
                if (token != driveToken) return;
                if (start[0] < 0) start[0] = frameTimeNanos;
                float f = Math.min(1f, (frameTimeNanos - start[0]) / (float) durationNs);
                float c = curve != null ? curve.at(f) : f;
                float p = a + (b - a) * c;
                if (fade) {
                    fadeTo(p);
                } else {
                    apply(p);
                }
                if (f >= 1f) {
                    end.run();
                } else {
                    Choreographer.getInstance().postFrameCallback(this);
                }
            }
        });
    }

    private float dimScale = 1f;

    /** The dim's strength (1: the tab's). A card over the Apps drawer dims less: the drawer already dims the screen. */
    public void setDimScale(float scale) {
        dimScale = scale;
    }

    private float dimMax() {
        return (host.isDark() ? 0.55f : 0.40f) * dimScale;
    }

    /** Reduce motion: the card where it rests, fading with the dim. */
    private void fadeTo(float p) {
        progress = p;
        card.setAlpha(p);
        dim.setAlpha(dimMax() * Math.max(0f, Math.min(1f, p)));
        picture.setAlpha(pageLoaded ? 0f : 1f);
        if (!revealing) content.setAlpha(pageLoaded ? 1f : 0f); // one or the other, never both
    }

    /** Everything at progress {@code p} (0 the tile, 1 at rest; a little over 1 while the spring overshoots). */
    void apply(float p) {
        progress = p;
        float rw = rest.width(), rh = rest.height();
        if (rw <= 0 || rh <= 0) return;
        dim.setAlpha(dimMax() * Math.max(0f, Math.min(1f, p)));
        if (tile == null || (scaleAway && CLOSING.equals(state))) {
            // Off screen (or no tile at all): scale down around the centre and fade.
            float s = 0.85f + 0.15f * p;
            card.setPivotX(rw / 2f);
            card.setPivotY(rh / 2f);
            card.setScaleX(s);
            card.setScaleY(s);
            card.setTranslationX(0);
            card.setTranslationY(0);
            card.setAlpha(Math.max(0f, Math.min(1f, p)));
            clipH = rh;
            radius = dp(CardGeometry.CORNER_RADIUS);
            card.invalidateOutline();
            picture.setAlpha(0f);
            return;
        }
        card.setPivotX(0);
        card.setPivotY(0);
        card.setAlpha(1f);
        float s0 = tile.width() / rw;
        float s = s0 + (1f - s0) * p;
        card.setScaleX(s);
        card.setScaleY(s);
        card.setTranslationX((tile.left - rest.left) * (1f - p));
        card.setTranslationY((tile.top - rest.top) * (1f - p));
        clipH = Math.max(1f, (tile.height() + (rh - tile.height()) * p) / s);
        radius = (tileRadius + (dp(CardGeometry.CORNER_RADIUS) - tileRadius) * Math.min(1f, p)) / s;
        card.invalidateOutline();
        // The tile's picture over the visible part (its own aspect at the tile, stretched as the clip grows).
        fillPicture(rw, Math.min(rh, clipH));
        if (revealing) {
            // revealPage's fades own the two alphas.
        } else if (CLOSING.equals(state)) {
            // A cross-fade with no empty plate (pass 4, S1): the page stays opaque underneath while the tile's picture
            // (above it, covering the card) fades in over p 0.6 → 0.25; the page goes only under the opaque picture.
            // Before, the page faded out first and the bare card plate (white, or near-black in dark) showed between.
            // Pass 5: the page fades out faster than the picture comes in (gone at 60% of the picture's fade), so the two
            // are never both near full opacity; between them is the tile's own plate, not a stock white or black.
            // Pass 6: the page goes first (p 0.75 → 0.45), the picture comes in just after it passes ~20% (p 0.55 →
            // 0.3): a short real cross-fade, both faint where they meet, never doubled text; the plate between them is
            // the tile's own colour.
            // Pass 9: a faint overlap only (the page over p 0.75 → 0.45, the picture over 0.55 → 0.25: both about 17%
            // where they cross): no text over text at strength, and no blank card frame between them.
            if (picture.getVisibility() == VISIBLE) {
                picture.setAlpha(Math.max(0f, Math.min(1f, (0.55f - p) / 0.3f)));
                content.setAlpha(Math.max(0f, Math.min(1f, (p - 0.45f) / 0.3f)));
            }
        } else if (!revealOnLoad) {
            float pa = Math.max(0f, Math.min(1f, 1f - p / 0.35f));
            picture.setAlpha(pa);
            // The open (A-N4, M2): the page shows only once the tile's picture is fully gone, on every path (a page
            // ready before the open included): one after the other, never text over text.
            // Pass 6: the page starts once the picture is faint (alpha 0.25, p 0.26) so the two meet faint, with at most
            // one near-blank frame between them (it was an empty card for 3 frames); never the page under a strong picture.
            if (OPENING.equals(state) && pageLoaded && picture.getVisibility() == VISIBLE) {
                content.setAlpha(pa > 0.25f ? 0f : Math.max(0f, Math.min(1f, (p - 0.26f) / 0.2f)));
            } else if (picture.getVisibility() == VISIBLE && pa > 0f) {
                content.setAlpha(0f);
            } else if ((OPENING.equals(state) || OPEN.equals(state)) && pageLoaded) {
                content.setAlpha(1f);
            }
        } else {
            picture.setAlpha(1f);
            content.setAlpha(0f);
        }
        // Near the slot the card's plate is the faded tile's colour (pass 11: the plain plate showed as a lighter lip
        // under the rest picture on the way back).
        if (restPlate != 0 && plate != 0 && !scaleAway) {
            // On the rest picture's own timing (the last 10%): the plate matches the picture's bottom above it at every
            // frame (on 0.35 it led the picture and showed as a darker band under the clean one).
            background.setColor(blendColor(plate, restPlate, Math.max(0f, Math.min(1f, 1f - p / 0.1f))));
        }
        // The slot's own look (the drawer's fade) only near the slot: gone over the first 20% of the flight (pass 8).
        if (restPicture.getDrawable() != null && picture.getVisibility() == VISIBLE) {
            restPicture.setImageMatrix(pictureMatrix);
            // Only the last 10% of the way (pass 9: from 20% its hard edge showed as a band for ~140 ms).
            restPicture.setAlpha(picture.getAlpha() * Math.max(0f, Math.min(1f, 1f - p / 0.1f)));
        } else {
            restPicture.setAlpha(0f);
        }
        // Never text over text (pass 7): while the picture is above 30%, the page stays at 30% or less.
        if (!revealing && picture.getVisibility() == VISIBLE && picture.getAlpha() > 0.3f && content.getAlpha() > 0.3f) {
            content.setAlpha(0.3f);
        }
    }

    private final android.graphics.Matrix pictureMatrix = new android.graphics.Matrix();

    private static int blendColor(int a, int b, float f) {
        float g = 1f - f;
        return 0xFF000000 | ((int) (((a >> 16) & 0xFF) * g + ((b >> 16) & 0xFF) * f) << 16)
                | ((int) (((a >> 8) & 0xFF) * g + ((b >> 8) & 0xFF) * f) << 8) | (int) ((a & 0xFF) * g + (b & 0xFF) * f);
    }

    /**
     * The picture over the card's visible part ({@code w} × {@code h} of the card's own px): one scale for both axes,
     * the card's width, from the top (iOS: fit to width, top-aligned; never stretched, never cropped at the sides).
     */
    private void fillPicture(float w, float h) {
        android.graphics.drawable.Drawable d = picture.getDrawable();
        if (d == null || d.getIntrinsicWidth() <= 0 || d.getIntrinsicHeight() <= 0 || w <= 0 || h <= 0) return;
        float bw = d.getIntrinsicWidth();
        // Fit to width, from the top (iOS parity): nothing of the widget is cropped at the sides; on a card taller than
        // the picture the card's own plate shows below it.
        float k = w / bw;
        pictureMatrix.setScale(k, k);
        picture.setImageMatrix(pictureMatrix);
    }

    // MARK: Layout while it is up

    private void updateKeyboard() {
        android.view.WindowInsets insets = getRootWindowInsets();
        int imeBottom = 0;
        if (insets != null) {
            if (Build.VERSION.SDK_INT >= 30) {
                if (insets.isVisible(android.view.WindowInsets.Type.ime())) imeBottom = insets.getInsets(android.view.WindowInsets.Type.ime()).bottom;
            } else if (insets.getSystemWindowInsetBottom() > insets.getStableInsetBottom() + dp(80)) {
                imeBottom = insets.getSystemWindowInsetBottom();
            }
        }
        int k = 0;
        if (imeBottom > 0) {
            View root = getRootView();
            int[] loc = new int[2];
            getLocationInWindow(loc);
            int imeTop = root.getHeight() - imeBottom;
            k = Math.max(0, loc[1] + getHeight() - imeTop);
        }
        if (k == keyboard) return;
        keyboard = k;
        relayout();
    }

    /** The tab was laid out again (a rotation, the bars, the keyboard): the card moves to its new rest rect. */
    public void relayout() {
        if (!OPEN.equals(state) || getWidth() == 0) return;
        RectF next = computeRest();
        if (next.equals(rest)) return;
        rest = next;
        layoutCard(rest);
        apply(1f);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        post(new Runnable() {
            @Override
            public void run() {
                relayout();
            }
        });
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        getViewTreeObserver().removeOnGlobalLayoutListener(keyboardWatch);
    }

    // MARK: Collapsing

    /**
     * Back into the tile (its rect now), the picture fading in over the last 35%; or, when it is off screen, a scale down
     * and fade. Also stops an open on its way.
     */
    public void collapse() {
        if (WAITING.equals(state)) {
            handOver();
        } else if (OPENING.equals(state) || OPEN.equals(state)) {
            startClose(progress);
            runClose(0f, 1f, CardGeometry.CLOSE_MS);
        }
    }

    /** At once, no animation (the app was deleted, the tab went away). */
    public void collapseNow() {
        if (CLOSED.equals(state)) return;
        driveToken++;
        handOver();
    }

    /** The close's set-up from progress {@code from}: the tile's rect now and its landing picture; the tile hidden. */
    private void startClose(float from) {
        driveToken++;
        closeFrom = Math.max(0f, Math.min(1.05f, from));
        state = CLOSING;
        host.animating(true);
        revealOnLoad = false;
        if (revealing) {
            picture.animate().cancel();
            content.animate().cancel();
            revealing = false;
        }
        mark("close_start");
        hideKeyboard();
        AppMorph.Source target = host.tile(true);
        if (target != null) {
            tile = local(target.rect);
            tileRadius = target.radius;
            scaleAway = false;
            if (target.picture != null) picture.setImageBitmap(target.picture);
            restPicture.setImageBitmap(target.restPicture);
            restPlate = target.restPlate;
            plate = target.plate != 0 ? target.plate : plate;
            picture.setVisibility(target.picture != null || source.picture != null ? VISIBLE : GONE);
            // It lands on the tile's own background (M2: the landing plate was black where the tile is slate).
            if (target.plate != 0) background.setColor(target.plate);
        } else {
            scaleAway = true;
        }
        host.setTileHidden(true);
        if (probe != null) probe.end(0);
        probe = Probe.start("close", this);
    }

    /** Runs the close from swipe fraction {@code a} to {@code b} (1: on the tile, 0: back at rest). */
    private void runClose(final float a, final float b, long ms) {
        if (reduced) {
            final float from = progress;
            drive(from, 0f, 200, null, new Runnable() {
                @Override
                public void run() {
                    handOver();
                }
            }, true);
            return;
        }
        final int token = ++driveToken;
        final long durationNs = Math.max(1, Math.round(ms * slowFactor)) * 1_000_000L;
        final long[] start = {-1};
        HighFrameRate.hold(card, Math.round(ms * slowFactor) + 200);
        Choreographer.getInstance().postFrameCallback(new Choreographer.FrameCallback() {
            @Override
            public void doFrame(long frameTimeNanos) {
                if (token != driveToken) return;
                if (start[0] < 0) start[0] = frameTimeNanos;
                float t = Math.min(1f, (frameTimeNanos - start[0]) / (float) durationNs);
                // Continue on the close's own curve from where the finger left it.
                float ca = CardGeometry.closeCurve(a), cb = CardGeometry.closeCurve(b);
                float c = ca + (cb - ca) * CardGeometry.closeCurve(t);
                swipeFraction = a + (b - a) * t;
                apply(closeFrom * (1f - c));
                if (t < 1f) {
                    Choreographer.getInstance().postFrameCallback(this);
                } else if (b >= 1f) {
                    handOver();
                } else {
                    // The swipe went back: the card stays (and its tile stays hidden: only handOver shows it).
                    state = OPEN;
                    host.animating(false);
                    picture.setVisibility(GONE);
                    picture.setAlpha(0f);
                    content.setAlpha(1f);
                    apply(1f);
                    if (probe != null) probe.end(0);
                }
            }
        });
    }

    /** The end of the way back: the real tile shows and the card goes in the same frame. */
    private void handOver() {
        state = CLOSED;
        host.animating(false);
        mark("close_done");
        if (probe != null) probe.end(0);
        host.setTileHidden(false);
        ViewGroup parent = (ViewGroup) getParent();
        if (parent != null) parent.removeView(this);
        host.collapsed();
    }

    private void hideKeyboard() {
        View focus = findFocus();
        if (focus == null) return;
        android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) getContext()
                .getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.hideSoftInputFromWindow(focus.getWindowToken(), 0);
    }

    // MARK: Full screen

    /** The card's rect at rest in window px (the morph's source when the page goes full screen). */
    public RectF restInWindow() {
        int[] loc = new int[2];
        getLocationInWindow(loc);
        return new RectF(rest.left + loc[0], rest.top + loc[1], rest.right + loc[0], rest.bottom + loc[1]);
    }

    /**
     * The page leaves for the full screen: a picture of the card stays where it is (until the morph's own picture is in
     * place, {@link #dropHandoff}), the dim until the app covers the tab ({@link #finishFullScreen}).
     */
    public boolean beginFullScreen(Bitmap cardPicture) {
        if (!OPEN.equals(state)) return false;
        mark("fullscreen");
        hideKeyboard();
        state = CLOSED;
        driveToken++;
        if (cardPicture != null) {
            handoff = new ImageView(getContext());
            handoff.setScaleType(ImageView.ScaleType.FIT_XY);
            handoff.setImageBitmap(cardPicture);
            handoff.setOutlineProvider(card.getOutlineProvider());
            card.addView(handoff, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        return true;
    }

    /** The morph's picture is in place: the card's goes (same frame), its background too. */
    public void dropHandoff() {
        if (handoff != null) {
            card.removeView(handoff);
            handoff = null;
        }
        card.setVisibility(INVISIBLE);
    }

    /** The app covers the tab (or the screen never came): the dim goes, and the card with it. */
    public void finishFullScreen() {
        if (handoff != null) card.removeView(handoff);
        handoff = null;
        ViewGroup parent = (ViewGroup) getParent();
        if (parent != null) parent.removeView(this);
    }

    /** The full screen did not come (the stack refused it): the card is the page's again. */
    public void cancelFullScreen() {
        if (handoff != null) card.removeView(handoff);
        handoff = null;
        card.setVisibility(VISIBLE);
        state = OPEN;
        apply(1f);
    }

    // MARK: The swipe

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (!OPEN.equals(state) && !(tracking && CLOSING.equals(state))) {
            // Moving: neither the card nor the tab under it takes touches.
            return true;
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downX = ev.getX();
                downY = ev.getY();
                downAt = SystemClock.uptimeMillis();
                tracking = false;
                decided = false;
                inBand = rest.contains(downX, downY) && downY - rest.top < dp(CardGeometry.GRAB_BAND);
                if (velocity != null) velocity.recycle();
                velocity = VelocityTracker.obtain();
                velocity.addMovement(ev);
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (velocity != null) velocity.addMovement(ev);
                float dx = ev.getX() - downX, dy = ev.getY() - downY;
                if (!tracking && !decided && inBand && Math.abs(dy) > slop && Math.abs(dy) > Math.abs(dx)) {
                    // The grabber's band: down collapses, up goes full screen.
                    decided = true;
                    cancelChildren(ev);
                    if (dy < 0) {
                        host.fullScreen();
                        return true;
                    }
                    tracking = true;
                    startClose(1f);
                    swipeFraction = 0f;
                    return true;
                }
                if (!tracking && !decided && !inBand && rest.contains(downX, downY) && dy > slop && dy > Math.abs(dx)
                        && (host.pageOverscrolledTop(downAt) || (dy > 2 * slop && host.pageCannotScroll()))) {
                    // On the page: only once the page itself has hit its top on this downward drag (its root
                    // scroller clamped), so inner scrollers, sliders, maps and pull-to-refresh keep their gestures; a
                    // page that does not scroll at all (no overscroll is reported) after 2× the touch slop.
                    decided = true;
                    cancelChildren(ev);
                    tracking = true;
                    startClose(1f);
                    swipeFraction = 0f;
                    downY = ev.getY() - slop;
                    return true;
                }
                if (tracking) {
                    swipeTo(Math.max(0f, dy - slop) / dp(CardGeometry.swipeDistance(rest.height() / density)));
                    return true;
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (tracking) {
                    tracking = false;
                    float v = 0f;
                    if (velocity != null) {
                        velocity.addMovement(ev);
                        velocity.computeCurrentVelocity(1000);
                        v = velocity.getYVelocity() / density;
                    }
                    release(ev.getActionMasked() == MotionEvent.ACTION_UP && CardGeometry.finishSwipe(swipeFraction, v));
                    recycleVelocity();
                    return true;
                }
                recycleVelocity();
                break;
            }
            default:
                break;
        }
        return tracking || super.dispatchTouchEvent(ev);
    }

    private void recycleVelocity() {
        if (velocity != null) {
            velocity.recycle();
            velocity = null;
        }
    }

    private void cancelChildren(MotionEvent ev) {
        MotionEvent cancel = MotionEvent.obtain(ev);
        cancel.setAction(MotionEvent.ACTION_CANCEL);
        super.dispatchTouchEvent(cancel);
        cancel.recycle();
    }

    /** The close scrubbed to {@code fraction} (0 at rest, 1 on the tile). */
    private void swipeTo(float fraction) {
        swipeFraction = Math.max(0f, Math.min(1f, fraction));
        HighFrameRate.hold(card, 300);
        if (reduced) {
            fadeTo(1f - swipeFraction);
        } else {
            apply(closeFrom * (1f - CardGeometry.closeCurve(swipeFraction)));
        }
    }

    /** Finish (into the tile) or go back to rest, for the rest of the close's time. */
    private void release(boolean finish) {
        float f = swipeFraction;
        if (finish) {
            runClose(f, 1f, Math.max(90, Math.round(CardGeometry.CLOSE_MS * Math.max(0.25f, 1f - f))));
        } else if (reduced) {
            drive(progress, 1f, 150, null, new Runnable() {
                @Override
                public void run() {
                    state = OPEN;
                }
            }, true);
        } else {
            runClose(f, 0f, Math.max(90, Math.round(CardGeometry.CLOSE_MS * Math.max(0.25f, f))));
        }
    }

    /** DEBUG: a swipe down to {@code fraction}, as the finger does it; {@code release}: let go (finish by position). */
    public boolean debugSwipe(float fraction, boolean release) {
        if (!OPEN.equals(state) && !CLOSING.equals(state)) return false;
        if (OPEN.equals(state)) {
            startClose(1f);
        }
        swipeTo(fraction);
        if (release) release(CardGeometry.finishSwipe(fraction, 0f));
        return true;
    }

    // MARK: DEBUG

    static JsonArray list(RectF r) {
        JsonArray a = new JsonArray();
        a.add(Math.round(r.left));
        a.add(Math.round(r.top));
        a.add(Math.round(r.width()));
        a.add(Math.round(r.height()));
        return a;
    }

    /** {state, rest, tile (window px), progress, reduced, marks}. */
    public JsonObject debugState() {
        JsonObject o = new JsonObject();
        o.addProperty("state", state);
        o.addProperty("units", "px (window)");
        o.add("rest", list(restInWindow()));
        int[] loc = new int[2];
        getLocationInWindow(loc);
        if (tile != null) o.add("tile", list(new RectF(tile.left + loc[0], tile.top + loc[1], tile.right + loc[0], tile.bottom + loc[1])));
        float s = card.getScaleX();
        RectF now = new RectF(rest.left + card.getTranslationX(), rest.top + card.getTranslationY(), 0, 0);
        now.right = now.left + rest.width() * s;
        now.bottom = now.top + clipH * s;
        now.offset(loc[0], loc[1]);
        o.add("card", list(now));
        o.addProperty("progress", Math.round(progress * 1000) / 1000.0);
        o.addProperty("dim", Math.round(dim.getAlpha() * 100) / 100.0);
        o.addProperty("reduced", reduced);
        o.addProperty("keyboard", keyboard);
        o.addProperty("pageLoaded", pageLoaded);
        o.addProperty("highFrameRate", HighFrameRate.lastRate);
        o.addProperty("density", density);
        JsonObject m = new JsonObject();
        for (Map.Entry<String, Long> e : marks.entrySet()) m.addProperty(e.getKey(), e.getValue());
        o.add("marks", m);
        return o;
    }

    /**
     * DEBUG: frame times of one card animation on the display's frames: frames, the longest, the 95th percentile, and
     * those over 1.5× the display's frame (a dropped frame at 120 Hz or 60 Hz alike).
     */
    static final class Probe implements Choreographer.FrameCallback {
        private final String name;
        private final AppCard card;
        private final long started = System.nanoTime();
        private long last = -1;
        private int frames;
        private final List<Double> durations = new ArrayList<Double>();
        private int remainingAfterEnd = -1;
        private boolean done;

        private Probe(String name, AppCard card) {
            this.name = name;
            this.card = card;
        }

        static Probe start(String name, AppCard card) {
            Probe p = new Probe(name, card);
            Choreographer.getInstance().postFrameCallback(p);
            return p;
        }

        void end(int moreFrames) {
            if (remainingAfterEnd < 0) remainingAfterEnd = moreFrames;
        }

        @Override
        public void doFrame(long frameTimeNanos) {
            if (done) return;
            if (last >= 0) durations.add((frameTimeNanos - last) / 1e6);
            last = frameTimeNanos;
            frames++;
            if (remainingAfterEnd >= 0 && remainingAfterEnd-- == 0 || frames > 3000) {
                finish();
                return;
            }
            Choreographer.getInstance().postFrameCallback(this);
        }

        private void finish() {
            done = true;
            float rate = 60f;
            android.view.Display d = card.getDisplay();
            if (d != null && d.getRefreshRate() > 1f) rate = d.getRefreshRate();
            double expected = 1000.0 / rate;
            List<Double> sorted = new ArrayList<Double>(durations);
            Collections.sort(sorted);
            double max = sorted.isEmpty() ? 0 : sorted.get(sorted.size() - 1);
            double p95 = sorted.isEmpty() ? 0 : sorted.get(Math.min(sorted.size() - 1, (int) (sorted.size() * 0.95)));
            int longFrames = 0;
            for (double ms : durations) if (ms > expected * 1.5) longFrames++;
            double total = (System.nanoTime() - started) / 1e6;
            JsonObject o = new JsonObject();
            o.addProperty("frames", frames);
            o.addProperty("ms", Math.round(total));
            o.addProperty("fps", total > 0 ? Math.round(frames * 1000.0 / total * 10) / 10.0 : 0);
            o.addProperty("frameMs", Math.round(expected * 100) / 100.0);
            o.addProperty("displayHz", rate);
            o.addProperty("maxFrameMs", Math.round(max * 100) / 100.0);
            o.addProperty("p95FrameMs", Math.round(p95 * 100) / 100.0);
            o.addProperty("longFrames", longFrames);
            synchronized (lastProbe) {
                lastProbe.add(name, o);
            }
        }
    }
}
