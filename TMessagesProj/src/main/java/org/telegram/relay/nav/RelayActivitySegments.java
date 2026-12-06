package org.telegram.relay.nav;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.Theme;

import java.util.ArrayList;
import java.util.List;

/**
 * The Activity tab's segment strip (docs relay-nav-activity-hub.md §2): data-driven segments ({@link Segment}: id,
 * title, badge), each an equal share of the strip with its title and a badge pill; the selected one in a bubble that
 * slides. A tap selects; a tap on the selected segment reselects (scroll to top). The glass container is the host's.
 */
@SuppressLint("ViewConstructor")
public class RelayActivitySegments extends View {
    public static final class Segment {
        public final String id;
        public final String title;
        /** Null: no badge. */
        public final String badge;
        /** The badge is accented (a mention). */
        public final boolean accent;

        public Segment(String id, String title, String badge, boolean accent) {
            this.id = id;
            this.title = title;
            this.badge = badge;
            this.accent = accent;
        }
    }

    public interface Listener {
        void onSelect(String id);

        void onReselect(String id);
    }

    private final Theme.ResourcesProvider resourcesProvider;
    private final List<Segment> segments = new ArrayList<>();
    private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint badgePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private String selected;
    private float bubble = -1;
    private Listener listener;
    private int downIndex = -1;

    public RelayActivitySegments(Context context, Theme.ResourcesProvider resourcesProvider) {
        super(context);
        this.resourcesProvider = resourcesProvider;
        titlePaint.setTextSize(dp(15));
        titlePaint.setTypeface(AndroidUtilities.bold());
        titlePaint.setTextAlign(Paint.Align.CENTER);
        badgePaint.setTextSize(dp(12));
        badgePaint.setTypeface(AndroidUtilities.bold());
        badgePaint.setTextAlign(Paint.Align.CENTER);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setSegments(List<Segment> list, String selectedId) {
        segments.clear();
        segments.addAll(list);
        boolean jump = !TextUtils.equals(selected, selectedId) && bubble < 0;
        selected = selectedId;
        if (jump) bubble = indexOf(selectedId);
        StringBuilder d = new StringBuilder();
        for (Segment s : segments) {
            if (d.length() > 0) d.append(", ");
            d.append(s.title);
            if (s.badge != null) d.append(" ").append(s.badge);
            if (s.id.equals(selectedId)) d.append(" (selected)");
        }
        setContentDescription(d);
        invalidate();
    }

    public List<Segment> segments() {
        return segments;
    }

    public String selected() {
        return selected;
    }

    private int indexOf(String id) {
        for (int i = 0; i < segments.size(); i++) {
            if (segments.get(i).id.equals(id)) return i;
        }
        return 0;
    }

    /** A segment's rect in this view (px), for the debug remote's real taps. */
    public RectF segmentRect(String id) {
        int n = Math.max(1, segments.size());
        int i = indexOf(id);
        float w = (getWidth() - getPaddingLeft() - getPaddingRight()) / (float) n;
        return new RectF(getPaddingLeft() + w * i, 0, getPaddingLeft() + w * (i + 1), getHeight());
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(dp(36), MeasureSpec.EXACTLY));
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        int n = segments.size();
        if (n == 0) return false;
        float w = (getWidth() - getPaddingLeft() - getPaddingRight()) / (float) n;
        int index = (int) Math.max(0, Math.min(n - 1, (ev.getX() - getPaddingLeft()) / w));
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downIndex = index;
                return true;
            case MotionEvent.ACTION_UP:
                if (index == downIndex) {
                    String id = segments.get(index).id;
                    playSoundEffect(android.view.SoundEffectConstants.CLICK);
                    if (id.equals(selected)) {
                        if (listener != null) listener.onReselect(id);
                    } else {
                        selected = id;
                        invalidate();
                        if (listener != null) listener.onSelect(id);
                    }
                }
                downIndex = -1;
                return true;
            case MotionEvent.ACTION_CANCEL:
                downIndex = -1;
                return true;
        }
        return true;
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        int n = segments.size();
        if (n == 0) return;
        float w = (getWidth() - getPaddingLeft() - getPaddingRight()) / (float) n;
        float target = indexOf(selected);
        if (bubble < 0) bubble = target;
        if (bubble != target) {
            float step = 0.18f;
            bubble = Math.abs(target - bubble) < step ? target : bubble + Math.signum(target - bubble) * step;
            invalidate();
        }
        int selectedText = Theme.getColor(Theme.key_glass_tabSelectedText, resourcesProvider);
        int selectedTint = Theme.getColor(Theme.key_glass_tabSelected, resourcesProvider);
        int unselected = Theme.getColor(Theme.key_glass_tabUnselected, resourcesProvider);
        float h = getHeight();
        rect.set(getPaddingLeft() + w * bubble + dp(2), dp(2), getPaddingLeft() + w * (bubble + 1) - dp(2), h - dp(2));
        fill.setColor(Theme.multAlpha(selectedTint, 0.12f));
        canvas.drawRoundRect(rect, (h - dp(4)) / 2f, (h - dp(4)) / 2f, fill);
        Paint.FontMetrics fm = titlePaint.getFontMetrics();
        for (int i = 0; i < n; i++) {
            Segment s = segments.get(i);
            float t = Math.max(0, 1f - Math.abs(bubble - i));
            titlePaint.setColor(ColorUtils.blendARGB(unselected, selectedText, t));
            float badgeW = 0;
            if (s.badge != null) badgeW = Math.max(dp(20), badgePaint.measureText(s.badge) + dp(10)) + dp(6);
            float titleW = titlePaint.measureText(s.title);
            float cx = getPaddingLeft() + w * i + w / 2f;
            float left = cx - (titleW + badgeW) / 2f;
            float baseline = h / 2f - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(s.title, left + titleW / 2f, baseline, titlePaint);
            if (s.badge != null) {
                float bw = badgeW - dp(6);
                rect.set(left + titleW + dp(6), h / 2f - dp(10), left + titleW + dp(6) + bw, h / 2f + dp(10));
                fill.setColor(Theme.getColor(s.accent ? Theme.key_chats_unreadCounter : Theme.key_chats_unreadCounterMuted, resourcesProvider));
                canvas.drawRoundRect(rect, dp(10), dp(10), fill);
                badgePaint.setColor(Theme.getColor(Theme.key_chats_unreadCounterText, resourcesProvider));
                Paint.FontMetrics bm = badgePaint.getFontMetrics();
                canvas.drawText(s.badge, rect.centerX(), rect.centerY() - (bm.ascent + bm.descent) / 2f, badgePaint);
            }
        }
    }
}
