package org.telegram.relay.ui;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.TextPaint;
import android.text.style.CharacterStyle;
import android.text.style.ForegroundColorSpan;
import android.text.style.LineHeightSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.Theme;

/** The one-line, whole-message Relay progress quote. Ordinary quotes keep their own spans and background. */
public final class RelayProgressStyle {
    private static final Paint background = new Paint(Paint.ANTI_ALIAS_FLAG);

    private RelayProgressStyle() {}

    public static void draw(Canvas canvas, android.graphics.RectF bounds, int ink, float alpha) {
        background.setColor(Theme.multAlpha(ink, .065f * alpha));
        float r = AndroidUtilities.dp(9);
        canvas.drawRoundRect(bounds, r, r, background);
    }

    private static final class Muted extends CharacterStyle {
        private final float opacity;
        Muted(float opacity) { this.opacity = opacity; }
        @Override public void updateDrawState(TextPaint paint) {
            paint.setAlpha(Math.round(paint.getAlpha() * opacity));
        }
    }

    private static final class Gap implements LineHeightSpan {
        private final int lineStart;
        Gap(int lineStart) { this.lineStart = lineStart; }
        @Override public void chooseHeight(CharSequence text, int start, int end, int spanstartv, int v, Paint.FontMetricsInt fm) {
            if (start == lineStart) {
                int gap = AndroidUtilities.dp(7);
                fm.top -= gap;
                fm.ascent -= gap;
            }
        }
    }

    public static CharSequence styled(CharSequence source) {
        if (source == null || source.length() == 0) return source;
        String raw = source.toString();
        SpannableString out = new SpannableString(source);
        int flags = Spannable.SPAN_EXCLUSIVE_EXCLUSIVE;
        int line = 0;
        while (line < raw.length()) {
            int end = raw.indexOf('\n', line);
            if (end < 0) end = raw.length();
            if (line == 0 && end > 0) {
                out.setSpan(new StyleSpan(Typeface.BOLD), 0, end, flags);
                out.setSpan(new RelativeSizeSpan(.94f), 0, end, flags);
                int color = raw.charAt(0) == '✓' ? 0xff28a372 : raw.charAt(0) == '●' ? 0xff3096ed : raw.charAt(0) == '!' ? 0xffe75d54 : 0;
                if (color != 0) out.setSpan(new ForegroundColorSpan(color), 0, 1, flags);
                if (end > 1) out.setSpan(new Muted(.88f), color != 0 ? 1 : 0, end, flags);
            } else if (line < end) {
                String value = raw.substring(line, end);
                int stamp = value.indexOf("  ");
                if (stamp > 0 && stamp <= 10 && value.substring(0, stamp).matches("[0-9]+:[0-9]{2}")) {
                    int split = line + stamp;
                    out.setSpan(new TypefaceSpan("monospace"), line, split, flags);
                    out.setSpan(new RelativeSizeSpan(.8f), line, split, flags);
                    if (value.endsWith(" · Ошибка") || value.endsWith(" · Failed")) {
                        out.setSpan(new ForegroundColorSpan(0xffe75d54), line, split, flags);
                    } else {
                        out.setSpan(new Muted(.65f), line, split, flags);
                    }
                    out.setSpan(new Gap(line), line, end, flags);
                    out.setSpan(new RelativeSizeSpan(.93f), split, end, flags);
                } else {
                    out.setSpan(new RelativeSizeSpan(.84f), line, end, flags);
                    out.setSpan(new Muted(.65f), line, end, flags);
                }
            }
            line = end + 1;
        }
        return out;
    }
}
