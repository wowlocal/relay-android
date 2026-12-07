package org.telegram.relay.agent;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Components.LayoutHelper;

import java.util.List;

import static org.telegram.messenger.AndroidUtilities.dp;

/**
 * "Hidden for Now" on the Apps tab (relevance design §5.1; iOS {@code RelayAppsHiddenSheet}): a bottom sheet listing the
 * tiles relevance took off the tab, each with its picture, name and bot, the bot's reason and when it really comes back
 * ({@link org.relaychat.agent.relevance.RelevanceBack}); a row's actions are Show Now (until midnight on this device),
 * Always Show, End Snooze for a snooze, and Open. The Suggestions on Top switch is at the bottom.
 */
final class RelayAppsHiddenSheet extends BottomSheet {
    /** One hidden tile. */
    static final class Row {
        final String key;
        final String title;
        final String bot;
        final String reason;
        /** "back …" or null. */
        final String back;
        final boolean snoozed;
        final int color;
        final String glyph;
        final boolean widget;

        Row(String key, String title, String bot, String reason, String back, boolean snoozed, int color, String glyph, boolean widget) {
            this.key = key;
            this.title = title;
            this.bot = bot;
            this.reason = reason;
            this.back = back;
            this.snoozed = snoozed;
            this.color = color;
            this.glyph = glyph;
            this.widget = widget;
        }
    }

    enum Action {
        SHOW_NOW, ALWAYS_SHOW, END_SNOOZE, OPEN
    }

    interface Listener {
        void onAction(String key, Action action);

        void onSuggestionsOnTop(boolean on);
    }

    RelayAppsHiddenSheet(Context context, List<Row> rows, boolean suggestionsOnTop, final Listener listener) {
        super(context, false);
        // A plain rounded sheet, edge to edge: Telegram's shadow drawable pads the sides, which showed as 1-2 px
        // borders down to the navigation bar (visual review A21).
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(Theme.getColor(Theme.key_dialogBackground));
        bg.setCornerRadii(new float[]{dp(16), dp(16), dp(16), dp(16), 0, 0, 0, 0});
        shadowDrawable = bg;
        backgroundPaddingLeft = 0;
        backgroundPaddingTop = 0;
        fixNavigationBar();
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);

        // The grabber (as the drawer's and iOS's sheets).
        View grabber = new View(context);
        android.graphics.drawable.GradientDrawable bar = new android.graphics.drawable.GradientDrawable();
        bar.setColor(Theme.multAlpha(Theme.getColor(Theme.key_dialogTextGray2), 0.45f));
        bar.setCornerRadius(dp(2));
        grabber.setBackground(bar);
        column.addView(grabber, LayoutHelper.createLinear(36, 4, Gravity.CENTER_HORIZONTAL, 0, 0, 0, 0));

        TextView title = new TextView(context);
        title.setText("Hidden for Now");
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 20);
        title.setTypeface(AndroidUtilities.bold());
        title.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        title.setGravity(Gravity.CENTER);
        column.addView(title, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 12, 16, 8));

        if (rows.isEmpty()) {
            TextView empty = new TextView(context);
            empty.setText("Nothing is hidden right now.");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
            empty.setTextColor(Theme.getColor(Theme.key_dialogTextGray2));
            empty.setGravity(Gravity.CENTER);
            column.addView(empty, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 16, 12, 16, 12));
        }
        for (final Row row : rows) column.addView(rowView(context, row, listener));

        final TextCheckCell suggestions = new TextCheckCell(context);
        suggestions.setBackground(Theme.getSelectorDrawable(false));
        suggestions.setTextAndValueAndCheck("Suggestions on Top", "Rules may bring a few tiles to the front", suggestionsOnTop, true, false);
        suggestions.setTag("relay-hidden-suggestions");
        suggestions.setOnClickListener(v -> {
            boolean on = !suggestions.isChecked();
            suggestions.setChecked(on);
            listener.onSuggestionsOnTop(on);
        });
        View divider = new View(context);
        divider.setBackgroundColor(Theme.getColor(Theme.key_divider));
        column.addView(divider, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 1, 0, 8, 0, 0));
        column.addView(suggestions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 0, 0, 8));

        ScrollView scroll = new ScrollView(context);
        scroll.addView(column);
        setCustomView(scroll);
    }

    private View rowView(Context context, final Row row, final Listener listener) {
        LinearLayout r = new LinearLayout(context);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setPadding(dp(16), dp(10), dp(16), dp(10));
        r.setTag("relay-hidden-" + row.key);

        r.addView(new Thumb(context, row.color, row.glyph, row.widget), LayoutHelper.createLinear(52, 52, Gravity.TOP, 0, 2, 12, 0));

        LinearLayout text = new LinearLayout(context);
        text.setOrientation(LinearLayout.VERTICAL);
        LinearLayout head = new LinearLayout(context);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = new TextView(context);
        name.setText(row.title);
        name.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        name.setTypeface(AndroidUtilities.bold());
        name.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        head.addView(name, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        // Open: a compact trailing button (the row's tap opens too), so the actions below fit one line.
        TextView open = action(context, "Open", () -> act(listener, row.key, Action.OPEN));
        head.addView(open, LayoutHelper.createLinear(LayoutHelper.WRAP_CONTENT, LayoutHelper.WRAP_CONTENT, 4, 0, -6, 0));
        text.addView(head);
        TextView detail = new TextView(context);
        StringBuilder b = new StringBuilder(row.snoozed ? "You asked to be reminded later" : row.reason != null && !row.reason.isEmpty() ? row.reason : "Hidden by its rules");
        if (row.back != null) b.append(" · ").append(row.back);
        if (row.bot != null && !row.bot.isEmpty()) b.append(" · ").append(row.bot);
        detail.setText(b);
        detail.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        detail.setTextColor(Theme.getColor(Theme.key_dialogTextGray2));
        detail.setMaxLines(3);
        detail.setEllipsize(TextUtils.TruncateAt.END);
        text.addView(detail, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, 0, 2, 0, 0));

        Wrap actions = new Wrap(context);
        if (row.snoozed) actions.addView(action(context, "End Snooze", () -> act(listener, row.key, Action.END_SNOOZE)));
        actions.addView(action(context, "Show Now", () -> act(listener, row.key, Action.SHOW_NOW)));
        actions.addView(action(context, "Always Show", () -> act(listener, row.key, Action.ALWAYS_SHOW)));
        // The actions wrap onto a second line on a narrow screen (never cut off).
        text.addView(actions, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT, -6, 4, 0, 0));

        r.addView(text, LayoutHelper.createLinear(0, LayoutHelper.WRAP_CONTENT, 1f));
        // A tap on the row opens it too (as iOS's row).
        r.setBackground(Theme.getSelectorDrawable(false));
        r.setOnClickListener(v -> act(listener, row.key, Action.OPEN));
        return r;
    }

    private void act(Listener listener, String key, Action action) {
        dismiss();
        listener.onAction(key, action);
    }

    private static TextView action(Context context, String label, Runnable run) {
        TextView t = new TextView(context);
        t.setText(label);
        t.setTag("relay-hidden-action-" + label);
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 13);
        t.setTypeface(AndroidUtilities.bold());
        t.setTextColor(Theme.getColor(Theme.key_dialogTextBlue2));
        t.setSingleLine(true);
        t.setPadding(dp(6), dp(7), dp(6), dp(7));
        t.setBackground(Theme.createRadSelectorDrawable(Theme.multAlpha(Theme.getColor(Theme.key_dialogTextBlue2), 0.12f), 8, 8));
        t.setOnClickListener(v -> run.run());
        return t;
    }

    /** Children left to right, wrapping onto the next line when the next one does not fit. */
    private static final class Wrap extends android.view.ViewGroup {
        Wrap(Context context) {
            super(context);
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int max = MeasureSpec.getSize(widthMeasureSpec);
            int x = 0, y = 0, line = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                c.measure(MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                if (x > 0 && x + c.getMeasuredWidth() > max) {
                    x = 0;
                    y += line;
                    line = 0;
                }
                x += c.getMeasuredWidth();
                line = Math.max(line, c.getMeasuredHeight());
            }
            setMeasuredDimension(max, y + line);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int max = r - l, x = 0, y = 0, line = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                if (x > 0 && x + c.getMeasuredWidth() > max) {
                    x = 0;
                    y += line;
                    line = 0;
                }
                c.layout(x, y, x + c.getMeasuredWidth(), y + c.getMeasuredHeight());
                x += c.getMeasuredWidth();
                line = Math.max(line, c.getMeasuredHeight());
            }
        }
    }

    /** The tile's picture: the app's emoji on its colour, as its icon (readable at 52 dp; no decoration). */
    private static final class Thumb extends View {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint emoji = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final String glyph;
        private final boolean widget;
        private final RectF rect = new RectF();

        Thumb(Context context, int color, String glyph, boolean widget) {
            super(context);
            this.glyph = glyph;
            this.widget = widget;
            fill.setColor(color);
            emoji.setTextAlign(Paint.Align.CENTER);
            emoji.setTextSize(dp(26));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            rect.set(0, 0, getWidth(), getHeight());
            canvas.drawRoundRect(rect, dp(12), dp(12), fill);
            Paint.FontMetrics fm = emoji.getFontMetrics();
            float y = getHeight() / 2f - (fm.ascent + fm.descent) / 2f;
            canvas.drawText(glyph, getWidth() / 2f, y, emoji);
        }
    }

    @Override
    protected boolean canDismissWithSwipe() {
        return true;
    }
}
