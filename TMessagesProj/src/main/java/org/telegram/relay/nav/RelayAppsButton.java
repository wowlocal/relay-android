package org.telegram.relay.nav;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.ColorUtils;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.Theme;

/**
 * The round Apps button at the end of the main tab bar (docs relay-nav-activity-hub.md §1, §7): the Apps tab drawn as a
 * 56 dp glass circle (a 72 dp view with the bar's 8 dp margins), the Apps icon tinted like a tab's (selected while the
 * Apps page shows), the Apps badge (New / Updated apps) at its top right. A tap selects the Apps page; a touch and hold
 * opens the launcher menu. The glass background is set by {@code MainTabsActivity} (the bar's glass factory).
 */
@SuppressLint("ViewConstructor")
public class RelayAppsButton extends View {
    public interface Listener {
        void onTap(RelayAppsButton button);

        void onLongPress(RelayAppsButton button);
    }

    private final Theme.ResourcesProvider resourcesProvider;
    private final Drawable icon;
    private final Paint badgePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint badgeText = new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();
    private Listener listener;
    private boolean selected;
    private float selectedProgress;
    private String badge;
    private int lastColor;
    private boolean longPressed;
    private final Runnable longPress = new Runnable() {
        @Override
        public void run() {
            longPressed = true;
            try {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            } catch (Exception ignore) {
            }
            animate().scaleX(1f).scaleY(1f).setDuration(160).start();
            if (listener != null) listener.onLongPress(RelayAppsButton.this);
        }
    };

    public RelayAppsButton(Context context, Theme.ResourcesProvider resourcesProvider) {
        super(context);
        this.resourcesProvider = resourcesProvider;
        icon = ContextCompat.getDrawable(context, R.drawable.relay_tab_apps).mutate();
        badgeText.setTextSize(dp(11));
        badgeText.setTypeface(AndroidUtilities.bold());
        badgeText.setTextAlign(Paint.Align.CENTER);
        setContentDescription("Apps");
        setClickable(true);
        setLongClickable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setTabSelected(boolean selected, boolean animated) {
        if (this.selected == selected) return;
        this.selected = selected;
        if (!animated) {
            selectedProgress = selected ? 1f : 0f;
        }
        invalidate();
    }

    public boolean isTabSelected() {
        return selected;
    }

    /** The badge text (null: none); the content description carries it too. */
    public void setBadge(String badge) {
        if (TextUtils.equals(this.badge, badge)) return;
        this.badge = badge;
        setContentDescription(badge != null ? org.telegram.messenger.LocaleController.formatString(R.string.RelayAppsButtonBadge, badge) : "Apps");
        invalidate();
    }

    public String badge() {
        return badge;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!isEnabled()) return false; // the bar is hiding
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                longPressed = false;
                animate().scaleX(0.92f).scaleY(0.92f).setDuration(120).start();
                AndroidUtilities.runOnUIThread(longPress, 450);
                return true;
            case MotionEvent.ACTION_MOVE:
                if (ev.getX() < -dp(16) || ev.getY() < -dp(16) || ev.getX() > getWidth() + dp(16) || ev.getY() > getHeight() + dp(16)) {
                    AndroidUtilities.cancelRunOnUIThread(longPress);
                    animate().scaleX(1f).scaleY(1f).setDuration(160).start();
                }
                return true;
            case MotionEvent.ACTION_UP:
                AndroidUtilities.cancelRunOnUIThread(longPress);
                animate().scaleX(1f).scaleY(1f).setDuration(160).start();
                if (!longPressed && ev.getX() >= -dp(16) && ev.getX() <= getWidth() + dp(16) && ev.getY() >= -dp(16) && ev.getY() <= getHeight() + dp(16)) {
                    performClick();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                AndroidUtilities.cancelRunOnUIThread(longPress);
                animate().scaleX(1f).scaleY(1f).setDuration(160).start();
                return true;
        }
        return super.onTouchEvent(ev);
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        AndroidUtilities.cancelRunOnUIThread(longPress);
    }

    @Override
    public boolean performClick() {
        super.performClick();
        if (listener != null) listener.onTap(this);
        return true;
    }

    @Override
    public boolean performLongClick() {
        if (listener != null) listener.onLongPress(this);
        return true;
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        super.onDraw(canvas);
        float target = selected ? 1f : 0f;
        if (selectedProgress != target) {
            selectedProgress = target > selectedProgress ? Math.min(target, selectedProgress + 0.12f) : Math.max(target, selectedProgress - 0.12f);
            invalidate();
        }
        int unselected = Theme.getColor(Theme.key_glass_tabUnselected, resourcesProvider);
        int selectedColor = Theme.getColor(Theme.key_glass_tabSelected, resourcesProvider);
        int color = ColorUtils.blendARGB(unselected, selectedColor, selectedProgress);
        if (color != lastColor) {
            lastColor = color;
            icon.setColorFilter(new PorterDuffColorFilter(color, PorterDuff.Mode.SRC_IN));
        }
        float cx = getWidth() / 2f;
        float cy = getHeight() / 2f;
        if (selectedProgress > 0) {
            // The selected tab's pill, as a circle inside the glass.
            badgePaint.setColor(Theme.multAlpha(selectedColor, 0.09f * selectedProgress));
            canvas.drawCircle(cx, cy, dp(24), badgePaint);
        }
        int s = dp(26);
        icon.setBounds((int) (cx - s / 2f), (int) (cy - s / 2f), (int) (cx + s / 2f), (int) (cy + s / 2f));
        icon.draw(canvas);
        if (badge != null) {
            float w = Math.max(dp(18), badgeText.measureText(badge) + dp(10));
            float right = cx + dp(24);
            float top = cy - dp(25);
            rect.set(right - w, top, right, top + dp(18));
            badgePaint.setColor(Theme.getColor(Theme.key_chats_unreadCounter, resourcesProvider));
            canvas.drawRoundRect(rect, dp(9), dp(9), badgePaint);
            badgeText.setColor(Theme.getColor(Theme.key_chats_unreadCounterText, resourcesProvider));
            Paint.FontMetrics fm = badgeText.getFontMetrics();
            canvas.drawText(badge, rect.centerX(), rect.centerY() - (fm.ascent + fm.descent) / 2f, badgeText);
        }
    }
}
