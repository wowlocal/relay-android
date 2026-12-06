package org.telegram.relay.nav;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.View;
import android.widget.FrameLayout;

import org.telegram.ui.DialogsActivity;
import org.telegram.ui.MainTabsLayout;

/**
 * The main tab bar's wrapper with the round Apps button (docs relay-nav-activity-hub.md §1, §7): the bar (Chats ·
 * Activity · Settings · Profile, {@link MainTabsLayout}) and the 56 dp Apps circle after it, centred as one group at the
 * bottom. Bar width = min(328 dp, width − button − margins): the bar's own measure takes its max width from here.
 * Both views carry the bar's 8 dp glass margins; the button overlaps the bar's right margin by {@link #OVERLAP_DP} so the
 * glass gap reads as one.
 */
@SuppressLint("ViewConstructor")
public class RelayNavBar extends FrameLayout {
    public static final int BUTTON_DP = DialogsActivity.MAIN_TABS_HEIGHT_WITH_MARGINS; // 72: 56 dp glass + 8 dp margins
    static final int OVERLAP_DP = 6;
    private static final int BAR_MAX_DP = 328 + DialogsActivity.MAIN_TABS_MARGIN * 2;

    private final MainTabsLayout bar;
    private final RelayAppsButton button;

    public RelayNavBar(Context context, MainTabsLayout bar, RelayAppsButton button) {
        super(context);
        this.bar = bar;
        this.button = button;
        setClipToPadding(false);
        setClipChildren(false);
    }

    public RelayAppsButton button() {
        return button;
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec) - getPaddingLeft() - getPaddingRight();
        int forBar = width - dp(BUTTON_DP) + dp(OVERLAP_DP);
        bar.setMaxWidth(Math.max(dp(200), Math.min(dp(BAR_MAX_DP), forBar)));
        super.onMeasure(widthMeasureSpec, heightMeasureSpec);
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        if (bar.getVisibility() == View.GONE && button.getVisibility() == View.GONE) return;
        int width = right - left - getPaddingLeft() - getPaddingRight();
        int barW = bar.getMeasuredWidth();
        int buttonW = button.getMeasuredWidth();
        int group = barW + buttonW - dp(OVERLAP_DP);
        int x = getPaddingLeft() + Math.max(0, (width - group) / 2);
        int barBottom = bar.getBottom();
        bar.layout(x, barBottom - bar.getMeasuredHeight(), x + barW, barBottom);
        int bx = x + barW - dp(OVERLAP_DP);
        button.layout(bx, barBottom - button.getMeasuredHeight(), bx + buttonW, barBottom);
    }
}
