package org.relaychat.agent.android.ui;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * A question as a card at the top (docs/relay/AGENT-OFFSCREEN.md §5.5, iOS {@code AgentPromptCard}): the permission
 * ("&lt;bot&gt; wants to use your browser") or the code ("&lt;bot&gt; wants to run code on &lt;host&gt;"). Non-blocking: no
 * child is focusable and the card never asks for focus, so the person's composer keeps its focus and keyboard. The
 * buttons are armed 0.7 s after the card appears (iOS review #9: a card dropping in must not catch a tap meant for
 * what was under it). Swipe up puts it away (the pill keeps a badge). Touch and hold on the primary button can offer
 * a menu (Always Allow).
 */
public final class PromptCard extends LinearLayout {
    public static final long ARM_MS = 700;

    public interface Listener {
        void onButton(String id);

        /** The primary button's touch and hold (null: none). */
        void onHold(String id, View anchor);

        void onPutAway();
    }

    private final String kind;
    private final String titleText;
    private String detailText;
    private TextView subtitleView;
    private final LinearLayout buttons;
    private final TextView more;
    private final TextView detail;
    private final java.util.LinkedHashMap<String, TextView> byId = new java.util.LinkedHashMap<String, TextView>();
    private Listener listener;
    private long shownAt = -1;
    private int earlyTaps;
    private float downY;
    private boolean swiping;
    private final int slop;

    /**
     * {@code kind}: permission or code; {@code moreText}: behind "More" (null: none); {@code code}: monospaced lines
     * (null: none); {@code ids}/{@code labels}: the buttons, the last one primary.
     */
    public PromptCard(Context context, SheetTheme theme, String kind, String title, String subtitle, String moreText, String code,
                      String[] ids, String[] labels) {
        super(context);
        this.kind = kind;
        this.titleText = title;
        this.detailText = subtitle;
        slop = ViewConfiguration.get(context).getScaledTouchSlop();
        setOrientation(VERTICAL);
        int pad = SheetTheme.dp(context, 14);
        setPadding(pad + SheetTheme.dp(context, 4), SheetTheme.dp(context, 12), pad, SheetTheme.dp(context, 12));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(SheetTheme.dp(context, 18));
        bg.setColor(theme.card);
        bg.setStroke(SheetTheme.dp(context, 2), theme.accent);
        setBackground(bg);
        setElevation(SheetTheme.dp(context, 12));
        setFocusable(false);
        setClickable(true);
        setDescendantFocusability(FOCUS_BLOCK_DESCENDANTS);
        setContentDescription("relay-agent-card-" + kind);

        TextView t = label(context, title, 15, true, theme.primaryText, 3);
        addView(t);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = label(context, subtitle, 13, false, theme.secondaryText, 4);
            LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            lp.topMargin = SheetTheme.dp(context, 3);
            addView(s, lp);
            subtitleView = s;
        }
        if (code != null && !code.isEmpty()) {
            TextView c = label(context, code, 12, false, theme.inputText, 3);
            c.setTypeface(Typeface.MONOSPACE);
            c.setEllipsize(TextUtils.TruncateAt.END);
            int cp = SheetTheme.dp(context, 8);
            c.setPadding(cp, cp / 2, cp, cp / 2);
            GradientDrawable cbg = new GradientDrawable();
            cbg.setCornerRadius(SheetTheme.dp(context, 8));
            cbg.setColor(theme.inputBackground);
            c.setBackground(cbg);
            c.setContentDescription("relay-agent-card-code");
            LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            lp.topMargin = SheetTheme.dp(context, 8);
            addView(c, lp);
        }
        detail = label(context, moreText != null ? moreText : "", 13, false, theme.secondaryText, 12);
        detail.setVisibility(GONE);
        more = label(context, "More", 13, true, theme.accent, 1);
        if (moreText != null && !moreText.isEmpty()) {
            more.setClickable(true);
            more.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    boolean open = detail.getVisibility() != VISIBLE;
                    detail.setVisibility(open ? VISIBLE : GONE);
                    more.setText(open ? "Less" : "More");
                }
            });
            LayoutParams lp = new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            lp.topMargin = SheetTheme.dp(context, 4);
            addView(more, lp);
            LayoutParams dl = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
            dl.topMargin = SheetTheme.dp(context, 4);
            addView(detail, dl);
        }

        buttons = new LinearLayout(context);
        buttons.setOrientation(HORIZONTAL);
        buttons.setGravity(Gravity.END);
        for (int i = 0; i < ids.length; i++) {
            final String id = ids[i];
            boolean primary = i == ids.length - 1;
            TextView b = ConsentCard.button(context, theme, labels[i], primary, new OnClickListener() {
                @Override
                public void onClick(View v) {
                    press(id);
                }
            });
            b.setFocusable(false);
            b.setFocusableInTouchMode(false);
            b.setContentDescription("relay-agent-card-" + id);
            if (primary) {
                b.setOnLongClickListener(new OnLongClickListener() {
                    @Override
                    public boolean onLongClick(View v) {
                        if (!armed() || listener == null) return false;
                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                        listener.onHold(id, v);
                        return true;
                    }
                });
            }
            LayoutParams lp = new LayoutParams(0, SheetTheme.dp(context, 42), 1f);
            if (i > 0) lp.leftMargin = SheetTheme.dp(context, 8);
            buttons.addView(b, lp);
            byId.put(id, b);
        }
        LayoutParams blp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        blp.topMargin = SheetTheme.dp(context, 12);
        addView(buttons, blp);
        setArmedLook(false);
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

    public void setListener(Listener l) {
        listener = l;
    }

    /** The card is on screen now: the arming starts (again after it comes back from being put away). */
    public void appeared() {
        shownAt = SystemClock.uptimeMillis();
        setArmedLook(false);
        postDelayed(new Runnable() {
            @Override
            public void run() {
                setArmedLook(true);
            }
        }, ARM_MS);
    }

    public boolean armed() {
        return shownAt >= 0 && SystemClock.uptimeMillis() - shownAt >= ARM_MS;
    }

    private void setArmedLook(boolean on) {
        buttons.setAlpha(on ? 1f : 0.5f);
    }

    private void press(String id) {
        if (!armed()) {
            earlyTaps++;
            return;
        }
        if (listener != null) listener.onButton(id);
    }

    /** Taps that came before the card was armed (and did nothing). */
    public int earlyTaps() {
        return earlyTaps;
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        // A swipe up on the card (buttons included) puts it away.
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downY = e.getRawY();
                swiping = false;
                return false;
            case MotionEvent.ACTION_MOVE:
                if (downY - e.getRawY() > slop * 2) {
                    swiping = true;
                    return true;
                }
                return false;
            default:
                return false;
        }
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downY = e.getRawY();
                return true;
            case MotionEvent.ACTION_MOVE: {
                float up = downY - e.getRawY();
                if (up > slop * 2) swiping = true;
                if (swiping) setTranslationY(-Math.max(0, up));
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                float up = downY - e.getRawY();
                boolean away = swiping && up > SheetTheme.dp(getContext(), 40);
                swiping = false;
                setTranslationY(0);
                if (away && listener != null) listener.onPutAway();
                return true;
            }
            default:
                return true;
        }
    }

    public String kind() {
        return kind;
    }

    /** A new subtitle (parallel tasks: a permission card names every site waiting on it). */
    public void setSubtitle(String subtitle) {
        detailText = subtitle;
        if (subtitleView != null) subtitleView.setText(subtitle);
    }

    /** A button on screen (px) by id, for real taps; null when not shown. */
    public Rect buttonRect(String id) {
        TextView b = byId.get(id);
        return b != null ? HoldMenu.screenRect(b) : null;
    }

    public java.util.Set<String> buttonIds() {
        return byId.keySet();
    }

    /** The card as the person reads it (debug state). */
    /** The text behind "More" (the old sheet's detail), for the debug state. */
    public String moreText() {
        CharSequence t = detail != null ? detail.getText() : null;
        return t != null ? t.toString() : "";
    }

    public String debugText() {
        StringBuilder b = new StringBuilder(titleText);
        if (detailText != null && !detailText.isEmpty()) b.append(" | ").append(detailText);
        for (TextView t : byId.values()) b.append(" | [").append(t.getText()).append(']');
        if (!armed()) b.append(" | (arming)");
        return b.toString();
    }
}
