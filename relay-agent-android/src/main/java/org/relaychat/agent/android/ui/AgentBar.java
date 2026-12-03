package org.relaychat.agent.android.ui;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The agent bar over the page (iOS RelayAgentBrowserBar): "<bot> is using this page", what it does, Take over and Stop;
 * while the bot handed the page over, its request and Done; while the person took it over, "You have the page", who
 * waits ("it asked N times") and Give back. A line says when the bot may run its own code here without asking.
 * Touching and holding Stop offers Stop and Forget Permission when the bot is always allowed. A hint shows above the bar
 * for 2.5 s after a touch on the cover. The bar's own row takes touches; the space of the hint above it does not.
 */
public final class AgentBar extends LinearLayout {
    public interface Listener {
        void onDone();

        void onStop(boolean forget);

        void onTakeOver();

        void onGiveBack();

        /** The bar's ⌄ on a watched agent page: back offscreen, the agent goes on (docs/relay/AGENT-OFFSCREEN.md §5.4). */
        default void onHide() {
        }
    }

    public static final long HINT_MS = 2_500;

    private final SheetTheme theme;
    private final Listener listener;
    private final TextView hint;
    private final LinearLayout row;
    private final TextView title;
    private final TextView codeLine;
    private final TextView detail;
    private final TextView takeOver;
    private final TextView giveBack;
    private final TextView done;
    private final TextView stop;
    private final TextView hide;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean forgettable;
    private int hintGeneration;
    private String shown = "";

    public AgentBar(Context context, SheetTheme theme, final Listener listener) {
        super(context);
        this.theme = theme;
        this.listener = listener;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_HORIZONTAL);
        setClipChildren(false);
        setClipToPadding(false);
        // Above the page's own views in the browser's window view (the elevation of the row alone stays inside the bar).
        setElevation(SheetTheme.dp(context, 8));

        hint = new TextView(context);
        hint.setTextColor(0xFFFFFFFF);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        hint.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        hint.setGravity(Gravity.CENTER);
        hint.setMaxLines(2);
        int hp = SheetTheme.dp(context, 14);
        hint.setPadding(hp, SheetTheme.dp(context, 8), hp, SheetTheme.dp(context, 8));
        GradientDrawable hintBg = new GradientDrawable();
        hintBg.setCornerRadius(SheetTheme.dp(context, 14));
        hintBg.setColor(theme.barBackground);
        hint.setBackground(hintBg);
        hint.setVisibility(GONE);
        hint.setContentDescription("relay-agent-browser-hint");
        LayoutParams hlp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
        hlp.bottomMargin = SheetTheme.dp(context, 8);
        addView(hint, hlp);

        row = new LinearLayout(context);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int h = SheetTheme.dp(context, 14);
        row.setPadding(h, SheetTheme.dp(context, 10), SheetTheme.dp(context, 10), SheetTheme.dp(context, 10));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(SheetTheme.dp(context, 18));
        bg.setColor(theme.barBackground);
        row.setBackground(bg);
        row.setElevation(SheetTheme.dp(context, 6));
        row.setClickable(true);
        row.setContentDescription("relay-agent-browser-bar");

        hide = button(context, "⌄", theme.barText, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onHide();
            }
        });
        hide.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        hide.setContentDescription("relay-agent-browser-minimize");
        hide.setVisibility(GONE);
        row.addView(hide, new LayoutParams(SheetTheme.dp(context, 36), SheetTheme.dp(context, 40)));

        View dot = new View(context);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(theme.accent);
        dot.setBackground(dotBg);
        LayoutParams dlp = new LayoutParams(SheetTheme.dp(context, 8), SheetTheme.dp(context, 8));
        dlp.rightMargin = SheetTheme.dp(context, 10);
        row.addView(dot, dlp);

        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(VERTICAL);
        title = text(context, 14, true, theme.barText, 2);
        codeLine = text(context, 12, true, 0xFFFFB84D, 2);
        codeLine.setVisibility(GONE);
        codeLine.setContentDescription("relay-agent-browser-code-grant");
        detail = text(context, 12, false, (theme.barText & 0x00FFFFFF) | 0xB3000000, 3);
        texts.addView(title);
        texts.addView(codeLine);
        texts.addView(detail);
        row.addView(texts, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

        takeOver = button(context, "Take over", theme.accent, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onTakeOver();
            }
        });
        giveBack = button(context, "Give back", theme.accent, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onGiveBack();
            }
        });
        done = button(context, "Done", theme.accent, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onDone();
            }
        });
        stop = button(context, "Stop", 0xFFFF6B66, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onStop(false);
            }
        });
        stop.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                if (!forgettable) {
                    return false;
                }
                v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                showStopMenu();
                return true;
            }
        });
        for (TextView b : new TextView[]{takeOver, giveBack, done, stop}) {
            row.addView(b, new LayoutParams(LayoutParams.WRAP_CONTENT, SheetTheme.dp(context, 40)));
        }
        addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        setContentDescription("relay-agent-bar");
    }

    private static TextView text(Context context, int sp, boolean bold, int color, int lines) {
        TextView t = new TextView(context);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setMaxLines(lines);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    private static TextView button(Context context, String label, int color, OnClickListener click) {
        TextView b = new TextView(context);
        b.setText(label);
        b.setTextColor(color);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        int p = SheetTheme.dp(context, 8);
        b.setPadding(p, 0, p, 0);
        b.setContentDescription(label);
        b.setClickable(true);
        b.setOnClickListener(click);
        return b;
    }

    /**
     * The bar's state: {@code mode} driving, hand_over or person_has_page; {@code titleText} and {@code detailText} as
     * the session words them; {@code code} the code line or null; {@code canForget}: Stop's touch and hold offers Stop
     * and Forget Permission.
     */
    public void update(String titleText, String code, String detailText, String mode, boolean canForget) {
        update(titleText, code, detailText, mode, canForget, false, false);
    }

    /**
     * {@code hideable}: the page is an agent's offscreen page being watched, so ⌄ puts it back offscreen;
     * {@code cardCarriesDone}: a hand-over's Done is on the request card, not here.
     */
    public void update(String titleText, String code, String detailText, String mode, boolean canForget, boolean hideable, boolean cardCarriesDone) {
        hide.setVisibility(hideable ? VISIBLE : GONE);
        title.setText(titleText);
        boolean hasCode = code != null && !code.isEmpty();
        codeLine.setText(hasCode ? code : "");
        codeLine.setVisibility(hasCode ? VISIBLE : GONE);
        detail.setText(detailText);
        detail.setVisibility(detailText == null || detailText.isEmpty() ? GONE : VISIBLE);
        takeOver.setVisibility("driving".equals(mode) ? VISIBLE : GONE);
        giveBack.setVisibility("person_has_page".equals(mode) ? VISIBLE : GONE);
        done.setVisibility("hand_over".equals(mode) && !cardCarriesDone ? VISIBLE : GONE);
        forgettable = canForget;
        stop.setContentDescription(canForget ? "Stop (touch and hold: Stop and Forget Permission)" : "Stop");
        if (!"driving".equals(mode)) {
            hideHint();
        }
        if (!canForget) {
            HoldMenu current = HoldMenu.current();
            if (current != null && current.title().startsWith("Stop and Forget")) current.dismiss();
        }
        StringBuilder b = new StringBuilder(hideable ? "[⌄] " + titleText : titleText);
        if (hasCode) b.append(" | ").append(code);
        if (detailText != null && !detailText.isEmpty()) b.append(" | ").append(detailText);
        if (takeOver.getVisibility() == VISIBLE) b.append(" | [Take over]");
        if (giveBack.getVisibility() == VISIBLE) b.append(" | [Give back]");
        if (done.getVisibility() == VISIBLE) b.append(" | [Done]");
        b.append(canForget ? " | [Stop (hold: Forget)]" : " | [Stop]");
        shown = b.toString();
    }

    /** Stop's touch-and-hold menu: "Stop and Forget Permission". */
    public void showStopMenu() {
        HoldMenu.show(stop, theme, "Stop and Forget Permission", true, new Runnable() {
            @Override
            public void run() {
                listener.onStop(true);
            }
        });
    }

    /** A line above the bar for {@link #HINT_MS}. */
    public void showHint(String text) {
        hint.setText(text);
        hint.setVisibility(VISIBLE);
        hint.setAlpha(0f);
        hint.animate().alpha(1f).setDuration(200).start();
        final int generation = ++hintGeneration;
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (generation == hintGeneration) hideHint();
            }
        }, HINT_MS);
    }

    private void hideHint() {
        hintGeneration++;
        if (hint.getVisibility() == VISIBLE) {
            hint.animate().alpha(0f).setDuration(300).withEndAction(new Runnable() {
                @Override
                public void run() {
                    hint.setVisibility(GONE);
                }
            }).start();
        }
    }

    public boolean hintShown() {
        return hint.getVisibility() == VISIBLE && hint.getAlpha() > 0f;
    }

    /** A control's rect on screen (px): take-over, give-back, done, stop, bar. */
    public Rect rectOf(String name) {
        switch (name) {
            case "take-over": return HoldMenu.screenRect(takeOver);
            case "give-back": return HoldMenu.screenRect(giveBack);
            case "done": return HoldMenu.screenRect(done);
            case "stop": return HoldMenu.screenRect(stop);
            case "hide": return HoldMenu.screenRect(hide);
            default: return HoldMenu.screenRect(row);
        }
    }

    /** The bar as the person reads it (iOS's debugText), with the hint while it shows. */
    public String debugText() {
        return shown + (hintShown() ? " | hint: " + hint.getText() : "");
    }
}
