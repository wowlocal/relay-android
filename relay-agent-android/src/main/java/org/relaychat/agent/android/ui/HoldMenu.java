package org.relaychat.agent.android.ui;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.TextView;

/**
 * The menu a touch and hold opens on a button (iOS: a {@code UIButton} menu): one item over the button, e.g. "Always
 * Allow <bot>" on Allow, "Stop and Forget Permission" on Stop. A tap anywhere else closes it. It sits in its own popup
 * window, attached to the button's window, so it is above a sheet or a dialog-hosted browser too.
 */
public final class HoldMenu {
    private static HoldMenu shown;

    private final PopupWindow window;
    private final TextView item;
    private final String title;

    private HoldMenu(Context context, SheetTheme theme, String title, boolean destructive, final Runnable onPick) {
        this.title = title;
        LinearLayout box = new LinearLayout(context);
        box.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(SheetTheme.dp(context, 14));
        bg.setColor(theme.menuBackground);
        box.setBackground(bg);
        box.setElevation(SheetTheme.dp(context, 12));
        item = new TextView(context);
        item.setText(title);
        item.setTextColor(destructive ? theme.destructive : theme.menuText);
        item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        item.setTypeface(Typeface.DEFAULT, Typeface.NORMAL);
        item.setGravity(Gravity.CENTER_VERTICAL);
        int h = SheetTheme.dp(context, 18);
        item.setPadding(h, 0, h, 0);
        item.setMinHeight(SheetTheme.dp(context, 50));
        item.setMinWidth(SheetTheme.dp(context, 220));
        item.setContentDescription(title);
        item.setClickable(true);
        item.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                dismiss();
                onPick.run();
            }
        });
        box.addView(item, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        window = new PopupWindow(box, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true);
        window.setBackgroundDrawable(new ColorDrawable(0));
        window.setOutsideTouchable(true);
        window.setElevation(SheetTheme.dp(context, 12));
        window.setOnDismissListener(new PopupWindow.OnDismissListener() {
            @Override
            public void onDismiss() {
                if (shown == HoldMenu.this) shown = null;
            }
        });
    }

    /** Opens the menu just above {@code anchor} (below it when there is no room). */
    public static HoldMenu show(View anchor, SheetTheme theme, String title, boolean destructive, Runnable onPick) {
        dismissShown();
        HoldMenu menu = new HoldMenu(anchor.getContext(), theme, title, destructive, onPick);
        View content = menu.window.getContentView();
        content.measure(View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        int w = content.getMeasuredWidth(), h = content.getMeasuredHeight();
        int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        int gap = SheetTheme.dp(anchor.getContext(), 8);
        int x = Math.max(gap, loc[0] + anchor.getWidth() / 2 - w / 2);
        View root = anchor.getRootView();
        if (root != null && x + w > root.getWidth() - gap) x = Math.max(gap, root.getWidth() - gap - w);
        int y = loc[1] - h - gap;
        if (y < gap) y = loc[1] + anchor.getHeight() + gap;
        menu.window.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y);
        shown = menu;
        return menu;
    }

    public static HoldMenu current() {
        HoldMenu m = shown;
        return m != null && m.window.isShowing() ? m : null;
    }

    public static void dismissShown() {
        HoldMenu m = shown;
        if (m != null) m.dismiss();
    }

    public void dismiss() {
        try {
            if (window.isShowing()) window.dismiss();
        } catch (RuntimeException ignore) {
            // its window is gone
        }
    }

    public String title() {
        return title;
    }

    /** The item on screen (px), for a real tap in tests; null when not laid out. */
    public Rect itemRectOnScreen() {
        if (!item.isAttachedToWindow() || item.getWidth() == 0) return null;
        int[] loc = new int[2];
        item.getLocationOnScreen(loc);
        return new Rect(loc[0], loc[1], loc[0] + item.getWidth(), loc[1] + item.getHeight());
    }

    /** A view's rect on screen (px), or null. */
    public static Rect screenRect(View v) {
        if (v == null || !v.isAttachedToWindow() || v.getWidth() == 0 || v.getVisibility() != View.VISIBLE) return null;
        int[] loc = new int[2];
        v.getLocationOnScreen(loc);
        return new Rect(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight());
    }
}
