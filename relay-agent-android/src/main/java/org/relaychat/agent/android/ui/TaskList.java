package org.relaychat.agent.android.ui;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * Parallel tasks (docs relay-agent-tasks.md "The chip and the list"): the task list, modal while open. A dimming layer
 * under it catches taps outside, which only close the list (they never act on what is underneath). One row per task:
 * thumbnail, "&lt;bot&gt; · &lt;title&gt;", "&lt;site&gt; · &lt;activity&gt;", the dot (blue working, grey idle,
 * accent needs you) and the Awake glyph. A row's tap watches the task; its touch and hold (or its ⋯) opens the row's
 * menu (the host's). The footer: Stop all. Accessibility: the list is a modal container (Back closes it); rows carry
 * their spoken label. Nothing here takes the keyboard's focus.
 */
public final class TaskList extends FrameLayout {
    public interface Listener {
        void onWatch(String key);

        void onMenu(String key, View anchor);

        void onStopAll();

        void onClosed();
    }

    /** One row as the host gives it. */
    public static final class Row {
        public final String key;
        public final String title;
        public final String line;
        /** working, idle, attention. */
        public final String state;
        public final boolean awake;
        public final Bitmap thumbnail;

        public Row(String key, String title, String line, String state, boolean awake, Bitmap thumbnail) {
            this.key = key;
            this.title = title != null ? title : "";
            this.line = line != null ? line : "";
            this.state = state != null ? state : "idle";
            this.awake = awake;
            this.thumbnail = thumbnail;
        }

        /** What a screen reader says for the row. */
        public String spoken() {
            String s = "attention".equals(state) ? "needs you" : "working".equals(state) ? "working" : "idle";
            return title + ", " + line + ", " + s + (awake ? ", keeping awake" : "");
        }
    }

    private final SheetTheme theme;
    private final LinearLayout card;
    private final LinearLayout rows;
    private final TextView stopAll;
    private final List<View> rowViews = new ArrayList<View>();
    private final List<View> menuViews = new ArrayList<View>();
    private final List<String> keys = new ArrayList<String>();
    private Listener listener;

    public TaskList(Context context, SheetTheme theme) {
        super(context);
        this.theme = theme;
        setClickable(true);
        setFocusable(false);
        setBackgroundColor(0x66000000);
        setContentDescription("relay-agent-task-list");
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(SheetTheme.dp(context, 18));
        bg.setColor(theme.card);
        card.setBackground(bg);
        card.setElevation(SheetTheme.dp(context, 16));
        card.setClickable(true);
        int p = SheetTheme.dp(context, 8);
        card.setPadding(0, p, 0, p);
        TextView header = text(context, 13, true, theme.secondaryText);
        header.setText("Agent tasks");
        header.setPadding(SheetTheme.dp(context, 16), SheetTheme.dp(context, 4), SheetTheme.dp(context, 16), SheetTheme.dp(context, 6));
        card.addView(header);
        ScrollView scroll = new ScrollView(context);
        rows = new LinearLayout(context);
        rows.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(rows);
        card.addView(scroll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        View sep = new View(context);
        sep.setBackgroundColor(theme.separator);
        card.addView(sep, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, SheetTheme.dp(context, 1)));
        stopAll = text(context, 16, false, theme.destructive);
        stopAll.setText("Stop all");
        stopAll.setGravity(Gravity.CENTER);
        stopAll.setContentDescription("Stop all agent tasks");
        stopAll.setPadding(0, SheetTheme.dp(context, 12), 0, SheetTheme.dp(context, 8));
        stopAll.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (listener != null) listener.onStopAll();
            }
        });
        card.addView(stopAll, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LayoutParams lp = new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP);
        int m = SheetTheme.dp(context, 10);
        lp.leftMargin = m;
        lp.rightMargin = m;
        addView(card, lp);
    }

    private static TextView text(Context context, int sp, boolean bold, int color) {
        TextView t = new TextView(context);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setFocusable(false);
        return t;
    }

    public void setListener(Listener l) {
        listener = l;
    }

    /** Places the card's top at {@code y} (px in this view): anchored under the pill, or under the status bar. */
    public void setCardTop(int y) {
        LayoutParams lp = (LayoutParams) card.getLayoutParams();
        if (lp.topMargin != y) {
            lp.topMargin = y;
            card.setLayoutParams(lp);
        }
    }

    /** The rows now (the front task first). */
    public void setRows(List<Row> list) {
        rows.removeAllViews();
        rowViews.clear();
        menuViews.clear();
        keys.clear();
        Context c = getContext();
        for (final Row r : list) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            int p = SheetTheme.dp(c, 12);
            row.setPadding(p, SheetTheme.dp(c, 8), SheetTheme.dp(c, 4), SheetTheme.dp(c, 8));
            row.setClickable(true);
            row.setContentDescription(r.spoken());
            FrameLayout thumbBox = new FrameLayout(c);
            ImageView thumb = new ImageView(c);
            thumb.setScaleType(ImageView.ScaleType.CENTER_CROP);
            thumb.setClipToOutline(true);
            GradientDrawable tb = new GradientDrawable();
            tb.setCornerRadius(SheetTheme.dp(c, 6));
            tb.setColor(theme.inputBackground);
            thumb.setBackground(tb);
            if (r.thumbnail != null) thumb.setImageBitmap(r.thumbnail);
            thumbBox.addView(thumb, new LayoutParams(SheetTheme.dp(c, 27), SheetTheme.dp(c, 36)));
            View dot = new View(c);
            GradientDrawable db = new GradientDrawable();
            db.setShape(GradientDrawable.OVAL);
            db.setColor("attention".equals(r.state) ? theme.accent : "working".equals(r.state) ? AgentPill.BLUE : AgentPill.GREY);
            db.setStroke(SheetTheme.dp(c, 2), theme.card);
            dot.setBackground(db);
            thumbBox.addView(dot, new LayoutParams(SheetTheme.dp(c, 11), SheetTheme.dp(c, 11), Gravity.BOTTOM | Gravity.END));
            row.addView(thumbBox, new LinearLayout.LayoutParams(SheetTheme.dp(c, 31), SheetTheme.dp(c, 38)));
            LinearLayout texts = new LinearLayout(c);
            texts.setOrientation(LinearLayout.VERTICAL);
            texts.setPadding(SheetTheme.dp(c, 10), 0, 0, 0);
            TextView title = text(c, 15, true, theme.primaryText);
            title.setText(r.title + (r.awake ? "  ⚡" : ""));
            texts.addView(title);
            TextView line = text(c, 13, false, "attention".equals(r.state) ? theme.accent : theme.secondaryText);
            line.setText(r.line);
            texts.addView(line);
            row.addView(texts, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            TextView more = text(c, 20, true, theme.secondaryText);
            more.setText("⋯");
            more.setGravity(Gravity.CENTER);
            more.setContentDescription("More actions for " + r.title);
            more.setClickable(true);
            row.addView(more, new LinearLayout.LayoutParams(SheetTheme.dp(c, 44), SheetTheme.dp(c, 44)));
            row.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (listener != null) listener.onWatch(r.key);
                }
            });
            row.setOnLongClickListener(new OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    if (listener != null) listener.onMenu(r.key, v);
                    return true;
                }
            });
            more.setOnClickListener(new OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (listener != null) listener.onMenu(r.key, v);
                }
            });
            rows.addView(row, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
            rowViews.add(row);
            menuViews.add(more);
            keys.add(r.key);
        }
    }

    /** A tap outside the card closes the list (never acts on what is underneath). */
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_UP && listener != null) listener.onClosed();
        return true;
    }

    public int rowCount() {
        return rowViews.size();
    }

    public String rowKey(int i) {
        return i >= 0 && i < keys.size() ? keys.get(i) : null;
    }

    public String rowLabel(int i) {
        return i >= 0 && i < rowViews.size() ? String.valueOf(rowViews.get(i).getContentDescription()) : "";
    }

    /** A row on screen (px), for real taps. */
    public Rect rowRect(int i) {
        return i >= 0 && i < rowViews.size() ? HoldMenu.screenRect(rowViews.get(i)) : null;
    }

    public Rect menuRect(int i) {
        return i >= 0 && i < menuViews.size() ? HoldMenu.screenRect(menuViews.get(i)) : null;
    }

    public Rect stopAllRect() {
        return HoldMenu.screenRect(stopAll);
    }

    /** The card on screen (px). */
    public Rect cardRect() {
        return HoldMenu.screenRect(card);
    }
}
