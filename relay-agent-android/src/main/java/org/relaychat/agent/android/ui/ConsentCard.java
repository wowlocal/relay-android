package org.relaychat.agent.android.ui;

import android.content.Context;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The permission card: "Let <bot> use your browser?", what it will do, Allow and Don't Allow (iOS
 * RelayAgentConsentSheet). A plain View; the host shows it in its own sheet (Relay: a Telegram BottomSheet). Phase 2
 * adds the touch-and-hold menu on Allow ("Always Allow <bot>"); {@link Listener#onAnswer} already takes it.
 */
public final class ConsentCard extends LinearLayout {
    public static final int DENY = 0;
    public static final int ALLOW = 1;
    public static final int ALWAYS = 2;

    public interface Listener {
        void onAnswer(int answer);
    }

    private final String title;
    private final String detail;

    public ConsentCard(Context context, SheetTheme theme, String botName, String detail, final Listener listener) {
        super(context);
        this.title = "Let " + botName + " use your browser?";
        this.detail = detail;
        setOrientation(VERTICAL);
        int pad = SheetTheme.dp(context, 20);
        setPadding(pad, pad, pad, SheetTheme.dp(context, 12));
        setContentDescription(title);

        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextColor(theme.primaryText);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setGravity(Gravity.CENTER_HORIZONTAL);
        addView(titleView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        TextView detailView = new TextView(context);
        detailView.setText(detail);
        detailView.setTextColor(theme.secondaryText);
        detailView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        detailView.setGravity(Gravity.CENTER_HORIZONTAL);
        LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.topMargin = SheetTheme.dp(context, 10);
        lp.bottomMargin = SheetTheme.dp(context, 18);
        addView(detailView, lp);

        addView(button(context, theme, "Allow", theme.accent, true, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onAnswer(ALLOW);
            }
        }), buttonParams(context));
        addView(button(context, theme, "Don't Allow", theme.accent, false, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onAnswer(DENY);
            }
        }), buttonParams(context));
    }

    private static LayoutParams buttonParams(Context context) {
        LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, SheetTheme.dp(context, 48));
        lp.topMargin = SheetTheme.dp(context, 8);
        return lp;
    }

    private static TextView button(Context context, SheetTheme theme, String text, int color, boolean filled, OnClickListener click) {
        TextView b = new TextView(context);
        b.setText(text);
        b.setGravity(Gravity.CENTER);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(SheetTheme.dp(context, 10));
        if (filled) {
            bg.setColor(color);
            b.setTextColor(0xFFFFFFFF);
        } else {
            bg.setColor(0);
            b.setTextColor(color);
        }
        b.setBackground(bg);
        b.setContentDescription(text);
        b.setClickable(true);
        b.setOnClickListener(click);
        return b;
    }

    /** The card's text as the person reads it (debug state). */
    public String debugText() {
        return title + "\n" + detail;
    }
}
