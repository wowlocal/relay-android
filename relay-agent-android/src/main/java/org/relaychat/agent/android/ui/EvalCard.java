package org.relaychat.agent.android.ui;

import android.content.Context;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.HorizontalScrollView;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * The code sheet (iOS RelayAgentEvalSheet): whether a bot may run the JavaScript it wrote on the page. The bot, the
 * site, "The bot says: <purpose>", the code itself (scrollable, monospaced), what such code can do, and Don't Allow /
 * Run Once / Allow on This Site Until I Close the Browser. The header scrolls on its own when the purpose is long.
 * Android runs the code in the page's own world (docs/relay/AGENT-BROWSER.md §4.1), so the site line always says the
 * code has access to the site's own scripts.
 */
public final class EvalCard extends LinearLayout {
    public static final int DENY = 0;
    public static final int ONCE = 1;
    public static final int SITE = 2;
    public static final String WARNING = "This code can read everything on this page, including what you typed, and act as you on this site.";

    public interface Listener {
        void onAnswer(int answer);
    }

    private final String title;
    private final String siteLine;
    private final String purpose;
    private final String code;
    private final MaxHeightScroll header;
    private final MaxHeightScroll codeScroll;
    private final TextView codeView;
    private final HorizontalScrollView codeHorizontal;
    private final TextView deny;
    private final TextView once;
    private final TextView site;

    public EvalCard(Context context, SheetTheme theme, String botName, String origin, String purpose, String code, String world, final Listener listener) {
        super(context);
        this.title = "Let " + botName + " run code on this page?";
        int scheme = origin.indexOf("://");
        String shown = scheme >= 0 ? origin.substring(scheme + 3) : origin;
        this.siteLine = shown + ("page".equals(world) ? " · with access to the site's own scripts" : "");
        this.purpose = purpose;
        this.code = code;
        setOrientation(VERTICAL);
        int pad = SheetTheme.dp(context, 20);
        setPadding(pad, pad, pad, SheetTheme.dp(context, 12));
        setContentDescription("relay-agent-eval-sheet");

        LinearLayout head = new LinearLayout(context);
        head.setOrientation(VERTICAL);
        TextView titleView = new TextView(context);
        titleView.setText(title);
        titleView.setTextColor(theme.primaryText);
        titleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        titleView.setGravity(Gravity.CENTER_HORIZONTAL);
        head.addView(titleView);
        TextView originView = new TextView(context);
        originView.setText(siteLine);
        originView.setTypeface(Typeface.MONOSPACE);
        originView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        originView.setTextColor(theme.secondaryText);
        originView.setGravity(Gravity.CENTER_HORIZONTAL);
        LayoutParams op = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        op.topMargin = SheetTheme.dp(context, 4);
        head.addView(originView, op);
        SpannableStringBuilder says = new SpannableStringBuilder("The bot says: ");
        says.setSpan(new StyleSpan(Typeface.BOLD), 0, says.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        says.append(purpose);
        TextView purposeView = new TextView(context);
        purposeView.setText(says);
        purposeView.setTextColor(theme.primaryText);
        purposeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        LayoutParams pp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        pp.topMargin = SheetTheme.dp(context, 12);
        head.addView(purposeView, pp);
        header = new MaxHeightScroll(context, 0.22f);
        header.addView(head);
        addView(header, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        int lines = code.split("\n", -1).length;
        TextView caption = new TextView(context);
        caption.setText("JAVASCRIPT · " + lines + " LINE" + (lines == 1 ? "" : "S"));
        caption.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        caption.setTextColor(theme.secondaryText);
        caption.setTypeface(Typeface.DEFAULT_BOLD);
        LayoutParams cp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        cp.topMargin = SheetTheme.dp(context, 14);
        cp.leftMargin = SheetTheme.dp(context, 2);
        addView(caption, cp);

        // The code as written: monospaced lines that never wrap (a wrap inside a token misreads code), in a box that
        // scrolls both ways (vertical outside, horizontal inside).
        codeView = new TextView(context);
        codeView.setText(code);
        codeView.setTypeface(Typeface.MONOSPACE);
        codeView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        codeView.setTextColor(theme.inputText);
        codeView.setTextIsSelectable(true);
        codeView.setHorizontallyScrolling(true);
        int cpad = SheetTheme.dp(context, 8);
        codeView.setPadding(cpad, cpad, cpad, cpad);
        codeView.setContentDescription("relay-agent-eval-code");
        codeHorizontal = new HorizontalScrollView(context);
        codeHorizontal.setFillViewport(true);
        codeHorizontal.setHorizontalScrollBarEnabled(true);
        codeHorizontal.addView(codeView, new HorizontalScrollView.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT));
        codeScroll = new MaxHeightScroll(context, 0.30f);
        GradientDrawable codeBg = new GradientDrawable();
        codeBg.setCornerRadius(SheetTheme.dp(context, 10));
        codeBg.setColor(theme.inputBackground);
        codeScroll.setBackground(codeBg);
        codeScroll.setMinimumHeight(SheetTheme.dp(context, 64));
        codeScroll.addView(codeHorizontal);
        LayoutParams sp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        sp.topMargin = SheetTheme.dp(context, 6);
        addView(codeScroll, sp);

        TextView warning = new TextView(context);
        warning.setText(WARNING);
        warning.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        warning.setTextColor(theme.destructive);
        LayoutParams wp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT);
        wp.topMargin = SheetTheme.dp(context, 12);
        wp.bottomMargin = SheetTheme.dp(context, 8);
        addView(warning, wp);

        deny = ConsentCard.button(context, theme, "Don't Allow", true, click(listener, DENY));
        once = ConsentCard.button(context, theme, "Run Once", false, click(listener, ONCE));
        site = ConsentCard.button(context, theme, "Allow on This Site Until I Close the Browser", false, click(listener, SITE));
        for (TextView b : new TextView[]{deny, once, site}) {
            LayoutParams bp = new LayoutParams(LayoutParams.MATCH_PARENT, SheetTheme.dp(context, 50));
            bp.topMargin = SheetTheme.dp(context, 8);
            addView(b, bp);
        }
    }

    private static OnClickListener click(final Listener listener, final int answer) {
        return new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onAnswer(answer);
            }
        };
    }

    /** A button's rect on screen (px): deny, once, site. */
    public Rect buttonRect(String name) {
        return HoldMenu.screenRect("once".equals(name) ? once : "site".equals(name) ? site : deny);
    }

    /** The code box scrolls (its content is taller than the box). */
    public boolean codeScrolls() {
        return codeScroll.getChildCount() > 0 && codeScroll.getChildAt(0).getHeight() > codeScroll.getHeight();
    }

    /** The code's lines are wider than the box (it scrolls sideways). */
    public boolean codeScrollsSideways() {
        return codeView.getWidth() > codeHorizontal.getWidth();
    }

    /** The lines the code box lays out (one per line of code: nothing wraps). */
    public int codeLayoutLines() {
        return codeView.getLayout() != null ? codeView.getLayout().getLineCount() : -1;
    }

    /** The sheet's text (debug state), iOS's format. */
    public String debugText() {
        return title + " | " + siteLine + " | The bot says: " + purpose + " | " + code.length() + " chars of code | " + WARNING;
    }

    /** A ScrollView at most a share of the screen's height. */
    static final class MaxHeightScroll extends ScrollView {
        private final float share;

        MaxHeightScroll(Context context, float share) {
            super(context);
            this.share = share;
            setFillViewport(false);
            setVerticalScrollBarEnabled(true);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int max = (int) (getResources().getDisplayMetrics().heightPixels * share);
            int mode = MeasureSpec.getMode(heightMeasureSpec);
            int size = MeasureSpec.getSize(heightMeasureSpec);
            int limit = mode == MeasureSpec.UNSPECIFIED ? max : Math.min(max, size);
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST));
        }
    }
}
