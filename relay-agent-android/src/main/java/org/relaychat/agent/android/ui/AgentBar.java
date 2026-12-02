package org.relaychat.agent.android.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The agent bar over the page (iOS RelayAgentBrowserBar, minimal for phase B1): who drives and what it does ("Agent
 * Browser is using the browser · Tapping “Add to cart” button"), and Done while the bot handed the page over. Phase 2
 * adds Take over / Give back / Stop and the IME-aware placement.
 */
public final class AgentBar extends LinearLayout {
    public interface Listener {
        void onDone();
    }

    private final TextView text;
    private final TextView done;
    private String shown = "";

    public AgentBar(Context context, SheetTheme theme, final Listener listener) {
        super(context);
        setOrientation(HORIZONTAL);
        setGravity(Gravity.CENTER_VERTICAL);
        int h = SheetTheme.dp(context, 14);
        setPadding(h, SheetTheme.dp(context, 10), h, SheetTheme.dp(context, 10));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(SheetTheme.dp(context, 22));
        bg.setColor(theme.barBackground);
        setBackground(bg);
        setElevation(SheetTheme.dp(context, 6));
        setClickable(true);

        View dot = new View(context);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(theme.accent);
        dot.setBackground(dotBg);
        LayoutParams dlp = new LayoutParams(SheetTheme.dp(context, 8), SheetTheme.dp(context, 8));
        dlp.rightMargin = SheetTheme.dp(context, 10);
        addView(dot, dlp);

        text = new TextView(context);
        text.setTextColor(theme.barText);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        text.setMaxLines(2);
        text.setEllipsize(TextUtils.TruncateAt.END);
        addView(text, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

        done = new TextView(context);
        done.setText("Done");
        done.setTextColor(theme.accent);
        done.setTypeface(Typeface.DEFAULT_BOLD);
        done.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        done.setPadding(SheetTheme.dp(context, 12), 0, 0, 0);
        done.setContentDescription("Done");
        done.setVisibility(GONE);
        done.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onDone();
            }
        });
        addView(done, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        setContentDescription("relay-agent-bar");
    }

    /** {@code mode}: driving, hand_over, person_has_page. */
    public void update(String line, String mode) {
        shown = line;
        text.setText(line);
        done.setVisibility("hand_over".equals(mode) ? VISIBLE : GONE);
    }

    public String debugText() {
        return shown;
    }
}
