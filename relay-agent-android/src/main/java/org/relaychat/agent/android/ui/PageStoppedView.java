package org.relaychat.agent.android.ui;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * What a person's page shows after its renderer died (docs/relay/AGENT-OFFSCREEN.md "Offscreen as built": the shared
 * renderer): "This page stopped", why, its address, and Reload. Never a blank page. It covers the page's container and
 * takes its touches; Reload loads the address again in a new WebView (the host's job).
 */
public final class PageStoppedView extends FrameLayout {
    private final TextView reload;
    private final String url;

    public PageStoppedView(Context context, SheetTheme theme, String url, String why, final Runnable onReload) {
        super(context);
        this.url = url != null ? url : "";
        setBackgroundColor(theme.card);
        setClickable(true);
        setFocusable(false);
        setContentDescription("relay-page-stopped");

        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = SheetTheme.dp(context, 28);
        column.setPadding(pad, 0, pad, 0);

        TextView icon = text(context, "⟳", 40, false, theme.secondaryText);
        column.addView(icon);
        TextView title = text(context, "This page stopped", 20, true, theme.primaryText);
        LinearLayout.LayoutParams tl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tl.topMargin = SheetTheme.dp(context, 8);
        column.addView(title, tl);
        TextView body = text(context, why, 15, false, theme.secondaryText);
        LinearLayout.LayoutParams bl = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bl.topMargin = SheetTheme.dp(context, 8);
        column.addView(body, bl);
        if (!this.url.isEmpty()) {
            TextView address = text(context, this.url, 13, false, theme.secondaryText);
            address.setMaxLines(2);
            address.setContentDescription("relay-page-stopped-url");
            LinearLayout.LayoutParams al = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            al.topMargin = SheetTheme.dp(context, 6);
            column.addView(address, al);
        }
        reload = ConsentCard.button(context, theme, "Reload", true, new OnClickListener() {
            @Override
            public void onClick(View v) {
                onReload.run();
            }
        });
        reload.setFocusable(false);
        reload.setContentDescription("relay-page-stopped-reload");
        LinearLayout.LayoutParams rl = new LinearLayout.LayoutParams(SheetTheme.dp(context, 180), SheetTheme.dp(context, 46));
        rl.topMargin = SheetTheme.dp(context, 20);
        column.addView(reload, rl);
        addView(column, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER));
    }

    private static TextView text(Context context, String s, int sp, boolean bold, int color) {
        TextView t = new TextView(context);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setFocusable(false);
        return t;
    }

    public String url() {
        return url;
    }

    /** Reload on screen (px), for a real tap in tests; null while not laid out. */
    public Rect reloadRect() {
        return reload.isShown() && reload.getWidth() > 0 ? HoldMenu.screenRect(reload) : null;
    }
}
