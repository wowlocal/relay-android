package org.relaychat.agent.android.ui;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The permission card (iOS RelayAgentConsentSheet): "Let <bot> use your browser?", what it will do, the hint "Touch and
 * hold Allow to always allow this bot.", Allow and Don't Allow. A tap on Allow allows the bot while the browser it
 * drives stays open; touching and holding Allow opens a menu with "Always Allow <bot>", which the host saves for the
 * account. A plain View; the host shows it in its own sheet (Relay: a Telegram BottomSheet).
 */
public final class ConsentCard extends LinearLayout {
    public static final int DENY = 0;
    public static final int ALLOW = 1;
    public static final int ALWAYS = 2;
    public static final String HINT = "Touch and hold Allow to always allow this bot.";

    public interface Listener {
        void onAnswer(int answer);
    }

    private final String title;
    private final String detail;
    private final String botName;
    private final SheetTheme theme;
    private final TextView allow;
    private final TextView deny;
    private final Listener listener;

    public ConsentCard(Context context, SheetTheme theme, String botName, String detail, final Listener listener) {
        super(context);
        this.title = "Let " + botName + " use your browser?";
        this.detail = detail;
        this.botName = botName;
        this.theme = theme;
        this.listener = listener;
        setOrientation(VERTICAL);
        int pad = SheetTheme.dp(context, 20);
        setPadding(pad, pad, pad, SheetTheme.dp(context, 12));
        setContentDescription("relay-agent-consent-sheet");

        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextColor(theme.primaryText);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setGravity(Gravity.CENTER_HORIZONTAL);
        addView(titleView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        TextView detailView = new TextView(context);
        detailView.setText(detail);
        detailView.setTextColor(theme.primaryText);
        detailView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        detailView.setGravity(Gravity.CENTER_HORIZONTAL);
        LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        lp.topMargin = SheetTheme.dp(context, 8);
        addView(detailView, lp);

        TextView hintView = new TextView(context);
        hintView.setText(HINT);
        hintView.setTextColor(theme.secondaryText);
        hintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        hintView.setGravity(Gravity.CENTER_HORIZONTAL);
        LayoutParams hp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        hp.topMargin = SheetTheme.dp(context, 10);
        hp.bottomMargin = SheetTheme.dp(context, 14);
        addView(hintView, hp);

        allow = button(context, theme, "Allow", true, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onAnswer(ALLOW);
            }
        });
        allow.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                showAlwaysMenu();
                return true;
            }
        });
        addView(allow, buttonParams(context));
        deny = button(context, theme, "Don't Allow", false, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onAnswer(DENY);
            }
        });
        addView(deny, buttonParams(context));
    }

    /** The touch-and-hold menu on Allow: "Always Allow <bot>". */
    public void showAlwaysMenu() {
        HoldMenu.show(allow, theme, "Always Allow " + botName, false, new Runnable() {
            @Override
            public void run() {
                listener.onAnswer(ALWAYS);
            }
        });
    }

    private static LayoutParams buttonParams(Context context) {
        LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, SheetTheme.dp(context, 50));
        lp.topMargin = SheetTheme.dp(context, 8);
        return lp;
    }

    static TextView button(Context context, SheetTheme theme, String text, boolean filled, OnClickListener click) {
        TextView b = new TextView(context);
        b.setText(text);
        b.setGravity(Gravity.CENTER);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setTypeface(filled ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        b.setMaxLines(2);
        int h = SheetTheme.dp(context, 12);
        b.setPadding(h, 0, h, 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(SheetTheme.dp(context, 12));
        if (filled) {
            bg.setColor(theme.accent);
            b.setTextColor(0xFFFFFFFF);
        } else {
            bg.setColor(SheetTheme.blend(theme.card, theme.primaryText, 0.06f));
            b.setTextColor(theme.accent);
        }
        b.setBackground(bg);
        b.setContentDescription(text);
        b.setClickable(true);
        b.setOnClickListener(click);
        return b;
    }

    /** Allow on screen (px), for a real touch and hold in tests. */
    public Rect allowRect() {
        return HoldMenu.screenRect(allow);
    }

    public Rect denyRect() {
        return HoldMenu.screenRect(deny);
    }

    /** The card's text as the person reads it (debug state), iOS's format. */
    public String debugText() {
        return title + " | " + detail + " | " + HINT;
    }
}
