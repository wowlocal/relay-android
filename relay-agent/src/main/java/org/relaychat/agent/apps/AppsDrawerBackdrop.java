package org.relaychat.agent.apps;

/**
 * What the Apps drawer does to the screen behind it: a blur radius and a black dim, per theme and per detent (owner
 * 2026-12-07: "background blur is too much when drawer appears"). Pure.
 *
 * <p>The sheet's progress picks the values: from closed to the lowest detent everything fades in (the half detent's
 * values times the progress); from half to full they move to the full detent's values. Without a blur (before Android
 * 12) the dim is {@code dimWithoutBlur} instead (one value per theme and detent too).
 */
public final class AppsDrawerBackdrop {
    /** One detent's look: the blur radius (dp, 0 = none) and the dim's alpha (0–1). */
    public static final class Look {
        public final float blurDp;
        public final float dim;
        public final float dimWithoutBlur;

        public Look(float blurDp, float dim, float dimWithoutBlur) {
            this.blurDp = Math.max(0f, blurDp);
            this.dim = clamp(dim);
            this.dimWithoutBlur = clamp(dimWithoutBlur);
        }

        @Override
        public String toString() {
            return "blur " + blurDp + " dp, dim " + dim + " (" + dimWithoutBlur + " without blur)";
        }
    }

    public final Look lightHalf, lightFull, darkHalf, darkFull;

    public AppsDrawerBackdrop(Look lightHalf, Look lightFull, Look darkHalf, Look darkFull) {
        this.lightHalf = lightHalf;
        this.lightFull = lightFull;
        this.darkHalf = darkHalf;
        this.darkFull = darkFull;
    }

    /**
     * The Fable design call (2026-12-07, the mock): a black dim of 0.30 in dark and 0.22 in light, no tint; the same at
     * half and at full. The blur is calibrated to the call's target renders (target-android-{light,dark}.png): fitted on
     * the unblurred frame they were made from, they are a Gaussian of sigma 16.5 px at 420 dpi (6.3 dp; rmse 1.0 of 255,
     * both themes); this picture's pipeline (1/8, stack blur, scaled back) is sigma 17.5 px at radius 4 and 20.5 px at
     * radius 5, so 6 dp (radius 4 at 420 dpi), as iOS's 6 pt. 0.36 without a blur (no picture and no RenderEffect).
     */
    public static final AppsDrawerBackdrop DESIGN = new AppsDrawerBackdrop(
            new Look(6f, 0.22f, 0.36f), new Look(6f, 0.22f, 0.36f),
            new Look(6f, 0.30f, 0.36f), new Look(6f, 0.30f, 0.36f));

    /** The blur is all in by this part of the way from closed to the lowest detent. */
    public static final float BLUR_IN = 0.6f;

    /** The blurred picture's opacity at {@code shown} (0 closed → 1 at the lowest detent). */
    public static float pictureAlpha(float shown) {
        return clamp(shown / BLUR_IN);
    }

    /**
     * The stack blur's radius on the 1/8-scale picture for {@code blurDp} at {@code density}: the design call's
     * {@code max(2, round(2.45 · density − 1))} for 8 dp, scaled (6 dp: 4 at 2.625, 5 at 3, 6 at 3.5); 0 for no blur.
     */
    public static int stackRadius(float blurDp, float density) {
        if (blurDp <= 0f) return 0;
        return Math.max(2, Math.round((2.45f * density - 1f) * blurDp / 8f));
    }

    /** The live views' RenderEffect radius (dp) for {@code blurDp} when there is no picture: 13 for 8 (9.75 for 6). */
    public static float renderEffectDp(float blurDp) {
        return blurDp * 13f / 8f;
    }

    public Look half(boolean dark) {
        return dark ? darkHalf : lightHalf;
    }

    public Look full(boolean dark) {
        return dark ? darkFull : lightFull;
    }

    /**
     * The look between the detents ({@code towardsFull}: 0 at half → 1 at full). The dim is then times the progress
     * from closed ({@link #dim}); the blur fades in by its picture's opacity ({@link #pictureAlpha}).
     */
    public Look at(boolean dark, float towardsFull) {
        Look h = half(dark), f = full(dark);
        float t = clamp(towardsFull);
        return new Look(mix(h.blurDp, f.blurDp, t), mix(h.dim, f.dim, t), mix(h.dimWithoutBlur, f.dimWithoutBlur, t));
    }

    /** The dim's alpha at {@code shown} (0 closed → 1 at the lowest detent) and {@code towardsFull}. */
    public float dim(boolean dark, float shown, float towardsFull, boolean blurred) {
        Look l = at(dark, towardsFull);
        return clamp(shown) * (blurred ? l.dim : l.dimWithoutBlur);
    }

    /** Both detents blur alike for this theme (one blurred picture is enough). */
    public boolean oneBlur(boolean dark) {
        return Math.abs(half(dark).blurDp - full(dark).blurDp) < 0.5f;
    }

    private static float mix(float a, float b, float t) {
        return a + (b - a) * t;
    }

    private static float clamp(float v) {
        return Math.max(0f, Math.min(1f, v));
    }
}
