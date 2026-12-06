package org.relaychat.agent.android.apps;

import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;

/**
 * Always Show's mark, the same on Hub and Apps tiles (both platforms): one monochrome pin (Material's push_pin), white
 * on a small dark translucent disc, straddling the tile's top-trailing corner as the NEW badge does
 * ({@link #drawOnCorner}). No emoji.
 */
public final class PinMark {
    private static final Path PIN = new Path();
    private static final Paint DISC = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Paint MARK = new Paint(Paint.ANTI_ALIAS_FLAG);
    private static final Path scaled = new Path();
    private static final Matrix matrix = new Matrix();

    static {
        // Material Symbols "push_pin" (filled), 24 x 24.
        PIN.moveTo(16, 9);
        PIN.lineTo(16, 4);
        PIN.lineTo(17, 4);
        PIN.cubicTo(17.55f, 4, 18, 3.55f, 18, 3);
        PIN.cubicTo(18, 2.45f, 17.55f, 2, 17, 2);
        PIN.lineTo(7, 2);
        PIN.cubicTo(6.45f, 2, 6, 2.45f, 6, 3);
        PIN.cubicTo(6, 3.55f, 6.45f, 4, 7, 4);
        PIN.lineTo(8, 4);
        PIN.lineTo(8, 9);
        PIN.cubicTo(8, 10.66f, 6.66f, 12, 5, 12);
        PIN.lineTo(5, 14);
        PIN.lineTo(10.97f, 14);
        PIN.lineTo(10.97f, 21);
        PIN.lineTo(11.97f, 22);
        PIN.lineTo(12.97f, 21);
        PIN.lineTo(12.97f, 14);
        PIN.lineTo(19, 14);
        PIN.lineTo(19, 12);
        PIN.cubicTo(17.34f, 12, 16, 10.66f, 16, 9);
        PIN.close();
        DISC.setColor(0x991C1C1E);
        MARK.setColor(0xFFFFFFFF);
    }

    private PinMark() {
    }

    private static final Paint RING = new Paint(Paint.ANTI_ALIAS_FLAG);

    /**
     * As the NEW badge: the mark straddles the tile's top-trailing corner (its centre about 2 dp inside the corner,
     * partly outside the tile) with a ring of {@code ringWidth} px in the background colour around the disc. The
     * caller's parents must not clip it. Main thread.
     */
    public static void drawOnCorner(Canvas canvas, float cornerX, float cornerY, float r, float inset, int ringColor, float ringWidth) {
        float cx = cornerX - inset, cy = cornerY + inset;
        RING.setColor(ringColor);
        canvas.drawCircle(cx, cy, r + ringWidth, RING);
        draw(canvas, cx, cy, r);
    }

    /** The disc of radius {@code r} centred at ({@code cx}, {@code cy}) with the pin inside. Main thread. */
    public static void draw(Canvas canvas, float cx, float cy, float r) {
        canvas.drawCircle(cx, cy, r, DISC);
        float side = r * 1.25f; // the glyph's 24-unit box
        matrix.setScale(side / 24f, side / 24f);
        matrix.postTranslate(cx - side / 2f, cy - side / 2f);
        PIN.transform(matrix, scaled);
        canvas.drawPath(scaled, MARK);
    }
}
