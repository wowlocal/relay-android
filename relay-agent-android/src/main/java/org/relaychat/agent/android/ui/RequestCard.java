package org.relaychat.agent.android.ui;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * The bot's request over a handed-over page (docs/relay/AGENT-OFFSCREEN.md §5.5, iOS {@code AgentRequestCard}): the
 * bot's initial and name, "on &lt;host&gt;" (the page's real host), its message, and Done, I can't (only when the plugin
 * carries {@code declined}) and Stop. A chevron collapses it to one line. The host docks it at the bottom of the page
 * (above the bar, the navigation bar and the keyboard), or at the top when the ringed element is in the bottom half.
 * Nothing here is focusable: the person types into the page.
 */
public final class RequestCard extends LinearLayout {
    public interface Listener {
        void onDone();

        void onCantDo();

        void onStop();
    }

    private final TextView message;
    private final LinearLayout buttons;
    private final TextView chevron;
    private final TextView done;
    private final TextView cant;
    private final TextView stop;
    private final String text;
    private boolean collapsed;
    private boolean dockedBottom;

    public RequestCard(Context context, SheetTheme theme, String botName, String host, String messageText, boolean declinable, final Listener listener) {
        super(context);
        setOrientation(VERTICAL);
        int pad = SheetTheme.dp(context, 14);
        setPadding(pad, SheetTheme.dp(context, 12), pad, SheetTheme.dp(context, 12));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(SheetTheme.dp(context, 20));
        bg.setColor(theme.card);
        bg.setStroke(SheetTheme.dp(context, 2), theme.accent);
        setBackground(bg);
        setElevation(SheetTheme.dp(context, 14));
        setFocusable(false);
        setClickable(true);
        setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        setContentDescription("relay-agent-request-card");

        LinearLayout head = new LinearLayout(context);
        head.setOrientation(HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView avatar = new TextView(context);
        String initial = botName != null && !botName.isEmpty() ? botName.substring(0, Character.charCount(botName.codePointAt(0))).toUpperCase() : "?";
        avatar.setText(initial);
        avatar.setTextColor(0xFFFFFFFF);
        avatar.setTypeface(Typeface.DEFAULT_BOLD);
        avatar.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        avatar.setGravity(Gravity.CENTER);
        GradientDrawable avBg = new GradientDrawable();
        avBg.setShape(GradientDrawable.OVAL);
        avBg.setColor(theme.accent);
        avatar.setBackground(avBg);
        head.addView(avatar, new LayoutParams(SheetTheme.dp(context, 32), SheetTheme.dp(context, 32)));
        LinearLayout names = new LinearLayout(context);
        names.setOrientation(VERTICAL);
        names.setPadding(SheetTheme.dp(context, 10), 0, 0, 0);
        TextView name = label(context, botName, 15, true, theme.primaryText, 1);
        names.addView(name);
        if (host != null && !host.isEmpty()) {
            TextView on = label(context, "on " + host, 12, false, theme.secondaryText, 1);
            on.setContentDescription("relay-agent-request-host");
            names.addView(on);
        }
        head.addView(names, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));
        chevron = label(context, "⌃", 20, true, theme.secondaryText, 1);
        chevron.setGravity(Gravity.CENTER);
        chevron.setClickable(true);
        chevron.setContentDescription("relay-agent-request-chevron");
        chevron.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                setCollapsed(!collapsed);
            }
        });
        head.addView(chevron, new LayoutParams(SheetTheme.dp(context, 40), SheetTheme.dp(context, 36)));
        addView(head);

        message = label(context, messageText, 15, false, theme.primaryText, 8);
        message.setContentDescription("relay-agent-request-message");
        LayoutParams ml = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        ml.topMargin = SheetTheme.dp(context, 8);
        addView(message, ml);

        buttons = new LinearLayout(context);
        buttons.setOrientation(HORIZONTAL);
        stop = ConsentCard.button(context, theme, "Stop", false, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onStop();
            }
        });
        stop.setTextColor(theme.destructive);
        cant = ConsentCard.button(context, theme, "I can't", false, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onCantDo();
            }
        });
        done = ConsentCard.button(context, theme, "Done", true, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onDone();
            }
        });
        for (TextView b : new TextView[]{stop, cant, done}) {
            b.setFocusable(false);
            b.setFocusableInTouchMode(false);
        }
        stop.setContentDescription("relay-agent-request-stop");
        cant.setContentDescription("relay-agent-request-cant");
        done.setContentDescription("relay-agent-request-done");
        buttons.addView(stop, buttonParams(context, false));
        if (declinable) buttons.addView(cant, buttonParams(context, true));
        buttons.addView(done, buttonParams(context, true));
        LayoutParams bl = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        bl.topMargin = SheetTheme.dp(context, 12);
        addView(buttons, bl);
        text = botName + (host != null && !host.isEmpty() ? " on " + host : "") + " | " + messageText + " | [Stop]"
                + (declinable ? " [I can't]" : "") + " [Done]";
    }

    private static LayoutParams buttonParams(Context context, boolean gap) {
        LayoutParams lp = new LayoutParams(0, SheetTheme.dp(context, 42), 1f);
        if (gap) lp.leftMargin = SheetTheme.dp(context, 8);
        return lp;
    }

    private static TextView label(Context context, String text, int sp, boolean bold, int color, int lines) {
        TextView t = new TextView(context);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setMaxLines(lines);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setFocusable(false);
        return t;
    }

    /** Collapsed: one line (the head with the message's first line), no buttons. */
    public void setCollapsed(boolean c) {
        collapsed = c;
        message.setMaxLines(c ? 1 : 8);
        buttons.setVisibility(c ? GONE : VISIBLE);
        updateChevron();
    }

    /** Docked at the bottom edge: the chevron points down to fold the card towards that edge, up to unfold it. */
    public void setDockedBottom(boolean bottom) {
        dockedBottom = bottom;
        updateChevron();
    }

    public boolean dockedBottom() {
        return dockedBottom;
    }

    private void updateChevron() {
        boolean pointsUp = dockedBottom ? collapsed : !collapsed;
        chevron.setText(pointsUp ? "⌃" : "⌄");
    }

    public boolean collapsed() {
        return collapsed;
    }

    /** A control on screen (px): done, cant, stop, chevron, card. */
    public Rect rectOf(String name) {
        switch (name) {
            case "done": return HoldMenu.screenRect(done);
            case "cant": return cant.getParent() != null ? HoldMenu.screenRect(cant) : null;
            case "stop": return HoldMenu.screenRect(stop);
            case "chevron": return HoldMenu.screenRect(chevron);
            default: return HoldMenu.screenRect(this);
        }
    }

    public String debugText() {
        return text + (collapsed ? " (collapsed)" : "");
    }
}
