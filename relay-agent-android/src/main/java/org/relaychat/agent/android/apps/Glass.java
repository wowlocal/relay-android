package org.relaychat.agent.android.apps;

import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.view.View;

/**
 * What sits behind a widget (docs/relay/AGENT-BROWSER.md §4.7; iOS {@code RelayTileGlass}): Telegram's liquid glass
 * where the host has it (the tab bar's {@code BlurredBackgroundDrawableViewFactory}, supplied by Relay as a
 * {@link Factory}), else a blur of the tab's static backdrop (blurred once into a bitmap: {@link BackdropBlur}), else a
 * flat translucent fill ({@link #flat}). Never a live {@code RenderEffect} over web content (§4.0: it blurs only the
 * view it is set on, and a static blur cost the emulator a lot). The backdrop itself is static: a soft gradient from
 * the first apps' colours, rendered once per theme, size and colours ({@link #backdrop}).
 */
public final class Glass {
    private Glass() {
    }

    public static final String LIQUID = "liquid";
    public static final String BLUR = "blur";
    public static final String NONE = "none";

    /** Makes the glass drawables of one tab (bound to its backdrop). */
    public interface Factory {
        /** A drawable behind {@code view}, rounded by {@code radiusPx}; the style is liquid, blur or none. */
        Drawable create(View view, String style, float radiusPx, boolean dark);

        /** What {@code style} draws here: {@code liquid}, {@code frosted} (Telegram's without the lens), {@code blur}, {@code flat}. */
        String effective(String style);
    }

    /** A flat translucent fill with a hairline (iOS {@code .none}). */
    public static Drawable flat(float radiusPx, boolean dark, float density) {
        android.graphics.drawable.GradientDrawable d = new android.graphics.drawable.GradientDrawable();
        d.setCornerRadius(radiusPx);
        d.setColor(dark ? 0x14FFFFFF : 0x99FFFFFF);
        d.setStroke(Math.max(1, Math.round(0.5f * density)), dark ? 0x29FFFFFF : 0x12000000);
        return d;
    }

    /**
     * The tab's backdrop (iOS {@code backdropImage}): a small opaque image (60 px wide, scaled up: the blobs are blurry by
     * nature) of {@code base} with three soft radial blobs from {@code colors} (pastel in light, deep in dark).
     */
    public static Bitmap backdrop(int widthPx, int heightPx, boolean dark, int base, int[] colors) {
        int w = 60;
        int h = Math.max(60, Math.round(60f * heightPx / Math.max(1, widthPx)));
        Bitmap bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bitmap);
        c.drawColor(base | 0xFF000000);
        float[][] centers = {{0.15f, 0.18f}, {0.9f, 0.45f}, {0.3f, 0.85f}};
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        for (int i = 0; i < Math.min(3, colors.length); i++) {
            float[] hsv = new float[3];
            Color.colorToHSV(colors[i], hsv);
            int tone;
            if (dark) {
                tone = Color.HSVToColor(140, new float[]{hsv[0], Math.min(1f, hsv[1] * 0.9f), 0.42f});
            } else {
                tone = Color.HSVToColor(140, new float[]{hsv[0], hsv[1] * 0.45f, 1f});
            }
            float cx = centers[i][0] * w, cy = centers[i][1] * h, r = w * 0.75f;
            p.setShader(new RadialGradient(cx, cy, r, tone, tone & 0x00FFFFFF, Shader.TileMode.CLAMP));
            c.drawCircle(cx, cy, r, p);
        }
        return bitmap;
    }

    /** A blurred copy of a small image (three box passes; the backdrop is 60 px wide, so this is cheap and done once). */
    public static Bitmap blurred(Bitmap src, int radius) {
        int w = src.getWidth(), h = src.getHeight();
        int[] px = new int[w * h];
        src.getPixels(px, 0, w, 0, 0, w, h);
        int[] tmp = new int[w * h];
        for (int pass = 0; pass < 3; pass++) {
            box(px, tmp, w, h, radius, true);
            box(tmp, px, w, h, radius, false);
        }
        Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        out.setPixels(px, 0, w, 0, 0, w, h);
        return out;
    }

    private static void box(int[] in, int[] out, int w, int h, int r, boolean horizontal) {
        int lines = horizontal ? h : w, len = horizontal ? w : h;
        for (int line = 0; line < lines; line++) {
            for (int i = 0; i < len; i++) {
                int a = 0, rr = 0, g = 0, b = 0, n = 0;
                for (int k = -r; k <= r; k++) {
                    int j = Math.min(len - 1, Math.max(0, i + k));
                    int c = in[horizontal ? line * w + j : j * w + line];
                    a += c >>> 24;
                    rr += (c >> 16) & 0xff;
                    g += (c >> 8) & 0xff;
                    b += c & 0xff;
                    n++;
                }
                out[horizontal ? line * w + i : i * w + line] = (a / n) << 24 | (rr / n) << 16 | (g / n) << 8 | (b / n);
            }
        }
    }

    /**
     * The library's default factory: {@code blur} (and {@code liquid}, which it does not have) draws the part of the
     * blurred backdrop behind the view, a translucent fill and a hairline; {@code none} the flat fill. The drawables
     * read their place against {@code anchor} (the view showing the backdrop, which does not move) when they draw: the tab
     * invalidates the glass views while it scrolls.
     */
    public static final class BackdropBlur implements Factory {
        private Bitmap blurred;
        private View anchor;
        private final float density;

        public BackdropBlur(float density) {
            this.density = density;
        }

        /** The backdrop (as shown, scaled to the anchor) and the view that shows it. */
        public void setBackdrop(Bitmap backdrop, View anchor) {
            this.blurred = backdrop != null ? blurred(backdrop, 4) : null;
            this.anchor = anchor;
        }

        @Override
        public Drawable create(View view, String style, float radiusPx, boolean dark) {
            if (NONE.equals(style) || blurred == null) {
                return flat(radiusPx, dark, density);
            }
            return new BlurDrawable(view, radiusPx, dark);
        }

        @Override
        public String effective(String style) {
            return NONE.equals(style) || blurred == null ? "flat" : "blur";
        }

        private final class BlurDrawable extends Drawable {
            private final View view;
            private final float radius;
            private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Matrix matrix = new Matrix();
            private final RectF rect = new RectF();
            private final int[] a = new int[2];
            private final int[] b = new int[2];
            private BitmapShader shader;

            BlurDrawable(View view, float radius, boolean dark) {
                this.view = view;
                this.radius = radius;
                fill.setColor(dark ? 0x0FFFFFFF : 0x47FFFFFF);
                stroke.setStyle(Paint.Style.STROKE);
                stroke.setStrokeWidth(Math.max(1f, 0.5f * density));
                stroke.setColor(dark ? 0x29FFFFFF : 0x12000000);
            }

            @Override
            public void draw(Canvas canvas) {
                Rect bounds = getBounds();
                rect.set(bounds);
                Bitmap bmp = blurred;
                View anc = anchor;
                if (bmp != null && anc != null && anc.getWidth() > 0) {
                    if (shader == null) {
                        shader = new BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP);
                        bitmapPaint.setShader(shader);
                    }
                    view.getLocationInWindow(a);
                    anc.getLocationInWindow(b);
                    float sx = anc.getWidth() / (float) bmp.getWidth();
                    float sy = anc.getHeight() / (float) bmp.getHeight();
                    matrix.setScale(sx, sy);
                    matrix.postTranslate(b[0] - a[0], b[1] - a[1]);
                    shader.setLocalMatrix(matrix);
                    canvas.drawRoundRect(rect, radius, radius, bitmapPaint);
                }
                canvas.drawRoundRect(rect, radius, radius, fill);
                rect.inset(stroke.getStrokeWidth() / 2f, stroke.getStrokeWidth() / 2f);
                canvas.drawRoundRect(rect, radius, radius, stroke);
            }

            @Override
            public void setAlpha(int alpha) {
            }

            @Override
            public void setColorFilter(ColorFilter colorFilter) {
            }

            @Override
            public int getOpacity() {
                return PixelFormat.TRANSLUCENT;
            }
        }
    }
}
