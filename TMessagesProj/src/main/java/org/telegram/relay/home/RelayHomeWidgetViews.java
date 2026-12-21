package org.telegram.relay.home;

import android.app.PendingIntent;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.RemoteViews;

import org.relaychat.agent.home.HomeCard;
import org.relaychat.agent.home.HomeContent;
import org.relaychat.agent.home.HomeStamp;
import org.relaychat.agent.home.HomeWidgetRules;
import org.telegram.messenger.R;

import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/**
 * The {@link RemoteViews} of one widget at one size (docs relay-home-widgets.md D2's table, Android's three buckets):
 * the header (visual and title), the template's body and the «Updated at» footer with ↻, or one of the states (no
 * card yet, removed, signed out). Light and dark come from the resources ({@code values-night}), so the launcher's
 * own configuration picks them.
 */
final class RelayHomeWidgetViews {
    static final int ACCENT = 0xFF007AFF;
    static final int OK = 0xFF34C759;
    static final int WARN = 0xFFFF9500;
    static final int BAD = 0xFFFF3B30;
    /** Telegram's widget secondary text (the «+N» row; the same grey reads in light and dark). */
    static final int SECONDARY = 0xFF8D949B;

    /** Everything a widget is drawn from. */
    static final class Model {
        HomeWidgetRules.State state;
        HomeCard card;
        /** The card's title when it was chosen (removed/signed-out states). */
        String chosenTitle;
        long now;
        RelayHomeStrings strings;
        PendingIntent open;
        PendingIntent refresh;
        /** [side][0 minus, 1 plus]; null without buttons. */
        PendingIntent[][] score;
        /** The pin dialog's preview: no bitmaps (one binder call). */
        boolean preview;
        /** The widget's width (dp, portrait), for the spark's aspect; 0: unknown. */
        int widthDp;
        /** A bound list (docs/relay-location-widgets.md): its rows as the phone orders them, or null. */
        org.relaychat.agent.home.HomeRows rows;
        /** The rows to draw (at most the large size's 6), nearest first when the card sorts by distance. */
        java.util.List<org.relaychat.agent.home.HomeRows.Drawn> drawn;
        /** The card needs the location and has none: null (fine), "ask" (never asked) or "denied". */
        String locationBlocked;
        /** The location's time when old (ms), else 0. */
        long fixAt;
        /** Per drawn row: its link's tap and its action's tap (null: none). */
        PendingIntent[] rowOpen;
        PendingIntent[] rowAction;
        /** The undo of the card's last row op, and the row's label (null: none). */
        PendingIntent undo;
        String undoLabel;
        /** When the undo goes (wall ms), else 0. */
        long undoUntil;
        /** The location state's tap: Relay asks for it. */
        PendingIntent askLocation;
    }

    private RelayHomeWidgetViews() {
    }

    static RemoteViews build(Context ctx, Model m, HomeWidgetRules.Size size) {
        String pkg = ctx.getPackageName();
        boolean scoreboard = m.state == HomeWidgetRules.State.CARD && m.card != null && m.card.isScoreboard()
                && m.card.content().kind == HomeContent.Kind.SCOREBOARD;
        // A scoreboard's body is part of its layout (no removeAllViews/addView): its ± keep their views on every update.
        RemoteViews rv = new RemoteViews(pkg, scoreboard ? R.layout.relay_home_widget_score : R.layout.relay_home_widget);
        boolean small = size == HomeWidgetRules.Size.SMALL;
        boolean large = size == HomeWidgetRules.Size.LARGE;
        rv.setViewPadding(R.id.relay_home_frame, dp(ctx, small ? 14 : 16), dp(ctx, small ? 12 : 14), dp(ctx, small ? 10 : 12), dp(ctx, 8));
        if (!scoreboard) rv.removeAllViews(R.id.relay_home_body);
        if (m.open != null) rv.setOnClickPendingIntent(android.R.id.background, m.open);
        RelayHomeStrings s = m.strings;
        if (m.state != HomeWidgetRules.State.CARD || m.card == null) {
            String title = m.chosenTitle != null && !m.chosenTitle.isEmpty() ? m.chosenTitle : "Relay";
            header(rv, title, null, HomeContent.Tone.NEUTRAL);
            String text;
            String sub = null;
            switch (m.state) {
                case LOADING:
                    // The list is not read yet on this device: the chosen card's title and nothing it cannot know.
                    rv.setViewVisibility(R.id.relay_home_footer, View.GONE);
                    rv.setContentDescription(android.R.id.background, title);
                    return rv;
                case LOCKED:
                    text = s.locked();
                    break;
                case REMOVED:
                    text = s.removed();
                    sub = s.longPressToEdit();
                    break;
                case SIGNED_OUT:
                    text = s.signedOut();
                    break;
                case UNSUPPORTED:
                    text = s.unsupported();
                    break;
                default:
                    header(rv, "Relay", null, HomeContent.Tone.NEUTRAL);
                    text = s.askBot();
                    break;
            }
            rv.addView(R.id.relay_home_body, message(pkg, text, sub, small ? 15 : 17));
            rv.setViewVisibility(R.id.relay_home_footer, View.GONE);
            rv.setContentDescription(android.R.id.background, title + ", " + text);
            return rv;
        }

        if (m.rows != null) return rows(ctx, rv, m, size);
        HomeContent c = m.card.content();
        header(rv, c.title, c.icon, c.tone);
        HomeStamp stamp = HomeStamp.make(m.card.dataTime(), m.card.staleAfterSec, m.now, s.russian, TimeZone.getDefault(), formats(ctx));
        boolean stale = stamp != null && stamp.stale;
        RemoteViews body;
        switch (c.kind) {
            case STAT:
                body = stat(ctx, c, size, m.preview ? -1 : m.widthDp);
                break;
            case PROGRESS:
                body = progress(ctx, c, size);
                break;
            case LIST:
                body = list(pkg, c, size);
                break;
            case NOTE:
                body = note(ctx, c, size, m.now, s);
                break;
            case SCOREBOARD:
                body = scoreboard(rv, c, size, small ? null : m.score);
                break;
            case PICTURE:
                body = message(pkg, c.title, s.noPicture(), small ? 15 : 17);
                break;
            default:
                body = message(pkg, c.title, m.card.botName(), small ? 15 : 20);
                break;
        }
        // Every view state is set both ways: the launcher reapplies onto the views of the last update.
        body.setFloat(R.id.relay_home_body_root, "setAlpha", stale ? 0.7f : 1f);
        if (body != rv) rv.addView(R.id.relay_home_body, body);
        rv.setViewVisibility(R.id.relay_home_footer, View.VISIBLE);
        int stampView = stale ? R.id.relay_home_stamp_stale : R.id.relay_home_stamp;
        rv.setViewVisibility(R.id.relay_home_stamp, stale ? View.GONE : View.VISIBLE);
        rv.setViewVisibility(R.id.relay_home_stamp_stale, stale ? View.VISIBLE : View.GONE);
        rv.setTextViewText(stampView, stamp != null ? stamp.text : "");
        rv.setTextViewTextSize(stampView, TypedValue.COMPLEX_UNIT_SP, small ? 11 : 12);
        rv.setViewVisibility(R.id.relay_home_refresh, small || m.refresh == null ? View.GONE : View.VISIBLE);
        if (m.refresh != null) rv.setOnClickPendingIntent(R.id.relay_home_refresh, m.refresh);
        rv.setContentDescription(R.id.relay_home_refresh, m.strings != null ? m.strings.s("Обновить", "Refresh") : "Refresh"); // TalkBack (HOME-007)
        String spoken = c.spoken() + (stamp != null ? ", " + stamp.text : "");
        rv.setContentDescription(android.R.id.background, spoken);
        rv.setTextViewTextSize(R.id.relay_home_title, TypedValue.COMPLEX_UNIT_SP, large ? 14 : 13);
        return rv;
    }

    // MARK: bound lists (docs/relay-location-widgets.md)

    private static RemoteViews rows(Context ctx, RemoteViews rv, Model m, HomeWidgetRules.Size size) {
        String pkg = ctx.getPackageName();
        RelayHomeStrings s = m.strings;
        boolean small = size == HomeWidgetRules.Size.SMALL;
        boolean large = size == HomeWidgetRules.Size.LARGE;
        org.relaychat.agent.home.HomeRows rows = m.rows;
        HomeContent c = m.card.content();
        header(rv, rows.title != null ? rows.title : m.card.title, c.icon, c.tone);
        rv.setTextViewTextSize(R.id.relay_home_title, TypedValue.COMPLEX_UNIT_SP, large ? 14 : 13);
        rv.setViewVisibility(R.id.relay_home_refresh, View.GONE);
        rv.setViewVisibility(R.id.relay_home_stamp_stale, View.GONE);
        if (m.locationBlocked != null) {
            String text = "ask".equals(m.locationBlocked) ? s.s("Нажмите, чтобы разрешить геопозицию", "Tap to allow location")
                    : s.s("Геопозиция для Relay выключена · Нажмите, чтобы открыть настройки", "Location is off for Relay · Tap to open Settings");
            RemoteViews b = message(pkg, text, null, small ? 13 : 15);
            rv.addView(R.id.relay_home_body, b);
            if (m.askLocation != null) rv.setOnClickPendingIntent(android.R.id.background, m.askLocation);
            rv.setViewVisibility(R.id.relay_home_footer, View.GONE);
            rv.setContentDescription(android.R.id.background, (rows.title != null ? rows.title : m.card.title) + ", " + text);
            return rv;
        }
        RemoteViews body = new RemoteViews(pkg, R.layout.relay_home_body_rows);
        body.removeAllViews(R.id.relay_home_rows);
        int cap = small ? 1 : large ? 6 : 2;
        java.util.List<org.relaychat.agent.home.HomeRows.Drawn> drawn = m.drawn != null ? m.drawn : java.util.Collections.<org.relaychat.agent.home.HomeRows.Drawn>emptyList();
        int n = Math.min(cap, drawn.size());
        StringBuilder spoken = new StringBuilder(rows.title != null ? rows.title : m.card.title);
        if (n == 0) {
            String text = rows.hiddenCount() > 0 ? s.s("Всё отмечено", "All done") : s.s("Пусто", "Empty");
            body.addView(R.id.relay_home_rows, message(pkg, text, null, 15));
            spoken.append(", ").append(text);
        }
        for (int i = 0; i < n; i++) {
            org.relaychat.agent.home.HomeRows.Drawn d = drawn.get(i);
            String measure = measure(rows, d, s.russian);
            String action = actionTitle(rows, d.row, i > 0);
            if (i == 0) {
                RemoteViews lead = new RemoteViews(pkg, R.layout.relay_home_rows_lead);
                lead.setTextViewText(R.id.relay_home_lead_label, d.row.label);
                lead.setTextViewTextSize(R.id.relay_home_lead_label, TypedValue.COMPLEX_UNIT_SP, small ? 15 : 17);
                lead.setViewVisibility(R.id.relay_home_lead_measure, measure != null ? View.VISIBLE : View.GONE);
                if (measure != null) lead.setTextViewText(R.id.relay_home_lead_measure, (d.meters != null ? "🚶 " : "") + measure);
                boolean detail = !small && d.row.detail != null;
                lead.setViewVisibility(R.id.relay_home_lead_detail, detail ? View.VISIBLE : View.GONE);
                if (detail) lead.setTextViewText(R.id.relay_home_lead_detail, d.row.detail);
                boolean act = !small && action != null && m.rowAction != null && m.rowAction[i] != null;
                lead.setViewVisibility(R.id.relay_home_lead_action, act ? View.VISIBLE : View.GONE);
                if (act) {
                    lead.setTextViewText(R.id.relay_home_lead_action, action);
                    lead.setOnClickPendingIntent(R.id.relay_home_lead_action, m.rowAction[i]);
                    lead.setContentDescription(R.id.relay_home_lead_action, d.row.label + ": " + rows.action.label);
                }
                if (m.rowOpen != null && m.rowOpen[i] != null) lead.setOnClickPendingIntent(R.id.relay_home_lead_text, m.rowOpen[i]);
                body.addView(R.id.relay_home_rows, lead);
            } else {
                RemoteViews row = new RemoteViews(pkg, R.layout.relay_home_rows_row);
                row.setTextViewText(R.id.relay_home_row_label, d.row.label);
                String right = d.meters != null && rows.needsLocation() ? org.relaychat.agent.home.HomeRows.Walk.minutesText((long) d.walk()[1], s.russian) : d.row.value;
                row.setViewVisibility(R.id.relay_home_row_value, right != null ? View.VISIBLE : View.GONE);
                if (right != null) row.setTextViewText(R.id.relay_home_row_value, right);
                boolean act = large && action != null && m.rowAction != null && m.rowAction[i] != null;
                row.setViewVisibility(R.id.relay_home_row_action, act ? View.VISIBLE : View.GONE);
                if (act) {
                    row.setTextViewText(R.id.relay_home_row_action, action);
                    row.setOnClickPendingIntent(R.id.relay_home_row_action, m.rowAction[i]);
                    row.setContentDescription(R.id.relay_home_row_action, d.row.label + ": " + rows.action.label);
                }
                if (m.rowOpen != null && m.rowOpen[i] != null) row.setOnClickPendingIntent(R.id.relay_home_row_text, m.rowOpen[i]);
                body.addView(R.id.relay_home_rows, row);
            }
            spoken.append(", ").append(d.row.label).append(measure != null ? " " + measure : "");
        }
        boolean undo = !small && m.undo != null && m.undoLabel != null;
        body.setViewVisibility(R.id.relay_home_undo_line, undo ? View.VISIBLE : View.GONE);
        if (undo) {
            body.setTextViewText(R.id.relay_home_undo_label, m.undoLabel);
            body.setTextViewText(R.id.relay_home_undo, "↩ " + s.s("Вернуть", "Undo"));
            body.setOnClickPendingIntent(R.id.relay_home_undo, m.undo);
            body.setContentDescription(R.id.relay_home_undo, s.s("Вернуть: ", "Undo: ") + m.undoLabel);
        }
        rv.addView(R.id.relay_home_body, body);
        // The footer: the action's tally («Уже есть: 3 из 10», «Всего: 12») or the caption; an old fix's time.
        String tally = tally(rows, s);
        if (tally == null) tally = rows.caption;
        if (!small && m.fixAt > 0) {
            String time = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(m.fixAt));
            tally = (tally != null ? tally + " · " : "") + s.s("Геопозиция в ", "Location at ") + time;
        }
        rv.setViewVisibility(R.id.relay_home_footer, tally != null ? View.VISIBLE : View.GONE);
        rv.setViewVisibility(R.id.relay_home_stamp, View.VISIBLE);
        rv.setTextViewText(R.id.relay_home_stamp, tally != null ? tally : "");
        rv.setTextViewTextSize(R.id.relay_home_stamp, TypedValue.COMPLEX_UNIT_SP, small ? 11 : 12);
        if (tally != null) spoken.append(", ").append(tally);
        rv.setContentDescription(android.R.id.background, spoken.toString());
        return rv;
    }

    /** The measure under a row's label: the walk (and distance) when the card shows it, else the row's value. */
    static String measure(org.relaychat.agent.home.HomeRows rows, org.relaychat.agent.home.HomeRows.Drawn d, boolean russian) {
        if ((rows.showWalk || rows.showDistance || rows.sortByDistance) && d.meters != null) {
            double[] w = d.walk();
            if (rows.showWalk || !rows.showDistance) {
                return org.relaychat.agent.home.HomeRows.Walk.minutesText((long) w[1], russian) + " · " + org.relaychat.agent.home.HomeRows.Walk.distanceText(w[0], russian);
            }
            return org.relaychat.agent.home.HomeRows.Walk.distanceText(w[0], russian);
        }
        return d.row.value;
    }

    /** The action's button text for a row (null: no action); compact: the counter's number or a check. */
    static String actionTitle(org.relaychat.agent.home.HomeRows rows, org.relaychat.agent.home.HomeRows.Row row, boolean compact) {
        org.relaychat.agent.home.HomeRows.Action a = rows.action;
        if (a == null) return null;
        org.relaychat.agent.home.HomeRows.Value v = rows.value(row.id, a.key);
        if (a.toggle) {
            boolean on = v != null && v.isOn();
            if (compact) return "✓";
            return on ? (a.onLabel != null ? a.onLabel : "✓ " + a.label) : a.label;
        }
        long count = v != null ? v.asNumber() : 0;
        return compact ? String.valueOf(count) : a.label + " · " + count;
    }

    static String tally(org.relaychat.agent.home.HomeRows rows, RelayHomeStrings s) {
        org.relaychat.agent.home.HomeRows.Action a = rows.action;
        if (a == null) return null;
        if (a.toggle) {
            int on = 0;
            for (org.relaychat.agent.home.HomeRows.Row r : rows.rows) {
                org.relaychat.agent.home.HomeRows.Value v = rows.value(r.id, a.key);
                if (v != null && v.isOn()) on++;
            }
            return a.label + ": " + on + s.s(" из ", " of ") + rows.rows.size();
        }
        long sum = 0;
        for (org.relaychat.agent.home.HomeRows.Row r : rows.rows) {
            org.relaychat.agent.home.HomeRows.Value v = rows.value(r.id, a.key);
            if (v != null) sum += v.asNumber();
        }
        return s.s("Всего: ", "Total: ") + sum;
    }

    private static void header(RemoteViews rv, String title, String icon, HomeContent.Tone tone) {
        rv.setTextViewText(R.id.relay_home_title, title);
        if (icon != null) {
            rv.setViewVisibility(R.id.relay_home_visual, View.VISIBLE);
            rv.setTextViewText(R.id.relay_home_visual, icon);
            rv.setInt(R.id.relay_home_visual, "setBackgroundResource", visualBackground(tone));
        } else {
            rv.setViewVisibility(R.id.relay_home_visual, View.GONE);
        }
    }

    private static RemoteViews message(String pkg, String text, String sub, int sp) {
        RemoteViews b = new RemoteViews(pkg, R.layout.relay_home_body_message);
        b.setTextViewText(R.id.relay_home_message, text);
        b.setTextViewTextSize(R.id.relay_home_message, TypedValue.COMPLEX_UNIT_SP, sp);
        if (sub != null && !sub.isEmpty()) {
            b.setTextViewText(R.id.relay_home_message_sub, sub);
            b.setViewVisibility(R.id.relay_home_message_sub, View.VISIBLE);
        } else {
            b.setViewVisibility(R.id.relay_home_message_sub, View.GONE);
        }
        return b;
    }

    // MARK: stat

    /** {@code widthDp}: the widget's width for the spark's aspect (0: a typical one), -1: no spark (the preview). */
    private static RemoteViews stat(Context ctx, HomeContent c, HomeWidgetRules.Size size, int widthDp) {
        RemoteViews b = new RemoteViews(ctx.getPackageName(), R.layout.relay_home_body_stat);
        boolean small = size == HomeWidgetRules.Size.SMALL;
        boolean large = size == HomeWidgetRules.Size.LARGE;
        int valueSp = small ? 30 : large ? 44 : 36;
        int len = c.value.codePointCount(0, c.value.length()) + (c.unit != null ? c.unit.length() : 0);
        if (len > 7) valueSp = Math.max(20, valueSp * 7 / len + 4);
        b.setTextViewText(R.id.relay_home_value, c.value);
        b.setTextViewTextSize(R.id.relay_home_value, TypedValue.COMPLEX_UNIT_SP, valueSp);
        if (c.unit != null) {
            b.setViewVisibility(R.id.relay_home_unit, View.VISIBLE);
            b.setTextViewText(R.id.relay_home_unit, c.tight ? c.unit : " " + c.unit);
            b.setTextViewTextSize(R.id.relay_home_unit, TypedValue.COMPLEX_UNIT_SP, Math.max(13, valueSp / 2));
        } else {
            b.setViewVisibility(R.id.relay_home_unit, View.GONE);
        }
        StringBuilder sub = new StringBuilder();
        if (c.delta != null) {
            String arrow = "up".equals(c.trend) ? "▲ " : "down".equals(c.trend) ? "▼ " : "";
            sub.append(arrow).append(c.delta);
        }
        if (c.caption != null) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append(c.caption);
        }
        if (sub.length() > 0) {
            b.setTextViewText(R.id.relay_home_sub, sub);
            b.setInt(R.id.relay_home_sub, "setMaxLines", small ? 2 : 1);
            if (c.delta != null && c.trend != null && !"flat".equals(c.trend)) {
                b.setTextColor(R.id.relay_home_sub, toneColor(c.tone == HomeContent.Tone.NEUTRAL ? ("up".equals(c.trend) ? HomeContent.Tone.OK : HomeContent.Tone.BAD) : c.tone));
            }
        } else {
            b.setViewVisibility(R.id.relay_home_sub, View.GONE);
        }
        b.setViewVisibility(R.id.relay_home_spark, View.GONE);
        b.setViewVisibility(R.id.relay_home_spark_large, View.GONE);
        if (!small && c.spark.length >= 2 && widthDp >= 0) {
            int view = large ? R.id.relay_home_spark_large : R.id.relay_home_spark;
            b.setViewVisibility(view, View.VISIBLE);
            // Drawn at the chart's own size (the widget's width less the padding), so fitXY barely scales it.
            int chartWidth = widthDp > 0 ? Math.max(120, widthDp - 28) : 280;
            b.setImageViewBitmap(view, spark(ctx, c.spark, toneColor(c.tone), chartWidth, large ? 150 : 56));
        }
        if (small) b.setInt(R.id.relay_home_body_root, "setGravity", Gravity.CENTER_VERTICAL);
        return b;
    }

    /** The spark line (tone colour, a soft fill under it) on a transparent bitmap. */
    static Bitmap spark(Context ctx, double[] points, int color, int widthDp, int heightDp) {
        int w = dp(ctx, widthDp);
        int h = dp(ctx, heightDp);
        float pad = dp(ctx, 2);
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        double min = points[0];
        double max = points[0];
        for (double p : points) {
            min = Math.min(min, p);
            max = Math.max(max, p);
        }
        double span = max - min;
        Path line = new Path();
        for (int i = 0; i < points.length; i++) {
            float x = pad + (w - 2 * pad) * i / (points.length - 1);
            float y = span == 0 ? h / 2f : (float) (pad + (h - 2 * pad) * (1 - (points[i] - min) / span));
            if (i == 0) line.moveTo(x, y);
            else line.lineTo(x, y);
        }
        Path fill = new Path(line);
        fill.lineTo(w - pad, h);
        fill.lineTo(pad, h);
        fill.close();
        Paint fp = new Paint(Paint.ANTI_ALIAS_FLAG);
        fp.setShader(new LinearGradient(0, 0, 0, h, (color & 0x00FFFFFF) | 0x40000000, color & 0x00FFFFFF, Shader.TileMode.CLAMP));
        canvas.drawPath(fill, fp);
        Paint lp = new Paint(Paint.ANTI_ALIAS_FLAG);
        lp.setStyle(Paint.Style.STROKE);
        lp.setStrokeWidth(dp(ctx, 2));
        lp.setStrokeJoin(Paint.Join.ROUND);
        lp.setStrokeCap(Paint.Cap.ROUND);
        lp.setColor(color);
        canvas.drawPath(line, lp);
        return bmp;
    }

    // MARK: progress

    /** A medium widget lists every step up to this many (else the first and last under the bar). */
    static final int MEDIUM_STEPS = 4;

    private static final int[] SEGMENTS = {R.id.relay_home_seg0, R.id.relay_home_seg1, R.id.relay_home_seg2, R.id.relay_home_seg3, R.id.relay_home_seg4, R.id.relay_home_seg5};

    private static RemoteViews progress(Context ctx, HomeContent c, HomeWidgetRules.Size size) {
        String pkg = ctx.getPackageName();
        RemoteViews b = new RemoteViews(pkg, R.layout.relay_home_body_progress);
        boolean small = size == HomeWidgetRules.Size.SMALL;
        boolean large = size == HomeWidgetRules.Size.LARGE;
        String percent = c.percentText();
        String label = c.current != null ? c.steps.get(c.current) : percent != null ? percent : c.eta != null ? c.eta : "";
        b.setTextViewText(R.id.relay_home_step, label);
        b.setTextViewTextSize(R.id.relay_home_step, TypedValue.COMPLEX_UNIT_SP, small ? 17 : large ? 28 : 22);
        // Small and large keep the block in the middle (a progress has a fixed height; the widget's varies).
        if (small || large) b.setInt(R.id.relay_home_body_root, "setGravity", Gravity.CENTER_VERTICAL);
        boolean percentAside = percent != null && !percent.equals(label);
        b.setViewVisibility(R.id.relay_home_percent, percentAside ? View.VISIBLE : View.GONE);
        if (percentAside) {
            b.setTextViewText(R.id.relay_home_percent, percent);
            b.setTextViewTextSize(R.id.relay_home_percent, TypedValue.COMPLEX_UNIT_SP, small ? 13 : large ? 17 : 15);
        }
        int segmentRes = segment(c.tone);
        if (!c.steps.isEmpty()) {
            int n = c.steps.size();
            int filled = c.current != null ? c.current + 1 : 0;
            for (int i = 0; i < SEGMENTS.length; i++) {
                if (i >= n) {
                    b.setViewVisibility(SEGMENTS[i], View.GONE);
                } else {
                    b.setImageViewResource(SEGMENTS[i], i < filled ? segmentRes : R.drawable.relay_home_segment_track);
                }
            }
        } else if (c.percent != null) {
            // A percent alone: the six segments as one bar (RemoteViews has no tinted progress bar below API 31).
            int filled = (int) Math.round(c.percent / 100.0 * SEGMENTS.length);
            for (int i = 0; i < SEGMENTS.length; i++) b.setImageViewResource(SEGMENTS[i], i < filled ? segmentRes : R.drawable.relay_home_segment_track);
        } else {
            b.setViewVisibility(R.id.relay_home_segments, View.GONE);
        }
        // Every step: large, and medium when they fit (a 4×2 widget on Android is taller than iOS's medium).
        boolean everyStep = large || (!small && c.steps.size() <= MEDIUM_STEPS);
        boolean ends = !small && c.steps.size() > 1 && !everyStep;
        b.setViewVisibility(R.id.relay_home_ends, ends ? View.VISIBLE : View.GONE);
        if (ends) {
            b.setTextViewText(R.id.relay_home_first, c.steps.get(0));
            b.setTextViewText(R.id.relay_home_last, c.steps.get(c.steps.size() - 1));
        }
        b.removeAllViews(R.id.relay_home_steps);
        if (everyStep && !c.steps.isEmpty()) {
            for (int i = 0; i < c.steps.size(); i++) {
                RemoteViews row = new RemoteViews(pkg, R.layout.relay_home_row);
                row.setViewVisibility(R.id.relay_home_row_dot, View.GONE);
                row.setViewVisibility(R.id.relay_home_row_value, View.GONE);
                boolean done = c.current != null && i < c.current;
                boolean now = c.current != null && i == c.current;
                row.setTextViewText(R.id.relay_home_row_mark, done ? "✓" : now ? "●" : "○");
                if (done || now) row.setTextColor(R.id.relay_home_row_mark, toneColor(c.tone));
                row.setTextViewText(R.id.relay_home_row_label, c.steps.get(i));
                row.setTextViewTextSize(R.id.relay_home_row_label, TypedValue.COMPLEX_UNIT_SP, large ? 17 : 14);
                row.setTextViewTextSize(R.id.relay_home_row_mark, TypedValue.COMPLEX_UNIT_SP, large ? 15 : 13);
                b.addView(R.id.relay_home_steps, row);
            }
            b.setViewVisibility(R.id.relay_home_steps, View.VISIBLE);
        } else {
            b.setViewVisibility(R.id.relay_home_steps, View.GONE);
        }
        String sub = c.eta != null && !c.eta.equals(label) ? c.eta : null;
        if (c.caption != null) sub = sub != null ? sub + " · " + c.caption : c.caption;
        b.setViewVisibility(R.id.relay_home_eta, sub != null ? View.VISIBLE : View.GONE);
        if (sub != null) {
            b.setTextViewText(R.id.relay_home_eta, sub);
            b.setInt(R.id.relay_home_eta, "setMaxLines", small || large ? 2 : 1);
            if (large) b.setTextViewTextSize(R.id.relay_home_eta, TypedValue.COMPLEX_UNIT_SP, 15);
        }
        return b;
    }

    // MARK: list

    /** A small widget's rows (the last one «+N» when there are more). */
    static final int SMALL_ROWS = 4;

    private static RemoteViews list(String pkg, HomeContent c, HomeWidgetRules.Size size) {
        RemoteViews b = new RemoteViews(pkg, R.layout.relay_home_body_list);
        b.removeAllViews(R.id.relay_home_col0);
        b.removeAllViews(R.id.relay_home_col1);
        List<HomeContent.Row> rows = c.rows;
        int first;
        int second;
        if (size == HomeWidgetRules.Size.SMALL) {
            first = Math.min(SMALL_ROWS, rows.size());
            second = 0;
        } else if (size == HomeWidgetRules.Size.LARGE) {
            first = rows.size();
            second = 0;
        } else {
            first = Math.min(4, rows.size());
            second = Math.min(4, rows.size() - first);
        }
        int more = rows.size() - first - second;
        // The rows that do not fit: the last place says «+N» (the medium's second column, or the one column).
        int shownFirst = more > 0 && second == 0 ? first - 1 : first;
        int shownSecond = more > 0 && second > 0 ? second - 1 : second;
        for (int i = 0; i < shownFirst; i++) b.addView(R.id.relay_home_col0, row(pkg, rows.get(i), size));
        for (int i = first; i < first + shownSecond; i++) b.addView(R.id.relay_home_col1, row(pkg, rows.get(i), size));
        if (more > 0) {
            RemoteViews plus = new RemoteViews(pkg, R.layout.relay_home_row);
            plus.setViewVisibility(R.id.relay_home_row_dot, View.GONE);
            plus.setViewVisibility(R.id.relay_home_row_mark, View.GONE);
            plus.setViewVisibility(R.id.relay_home_row_value, View.GONE);
            plus.setTextViewText(R.id.relay_home_row_label, "+" + (rows.size() - shownFirst - shownSecond));
            plus.setTextColor(R.id.relay_home_row_label, SECONDARY);
            b.addView(second > 0 ? R.id.relay_home_col1 : R.id.relay_home_col0, plus);
        }
        b.setViewVisibility(R.id.relay_home_col1, second > 0 ? View.VISIBLE : View.GONE);
        return b;
    }

    private static RemoteViews row(String pkg, HomeContent.Row r, HomeWidgetRules.Size size) {
        RemoteViews row = new RemoteViews(pkg, R.layout.relay_home_row);
        row.setViewVisibility(R.id.relay_home_row_mark, View.GONE);
        if (r.state != null) {
            row.setImageViewResource(R.id.relay_home_row_dot, dot(r.state));
        } else {
            row.setViewVisibility(R.id.relay_home_row_dot, View.GONE);
        }
        row.setTextViewText(R.id.relay_home_row_label, r.label);
        int sp = size == HomeWidgetRules.Size.SMALL ? 13 : size == HomeWidgetRules.Size.LARGE ? 15 : 14;
        row.setTextViewTextSize(R.id.relay_home_row_label, TypedValue.COMPLEX_UNIT_SP, sp);
        if (r.value != null) {
            row.setTextViewText(R.id.relay_home_row_value, r.value);
            row.setTextViewTextSize(R.id.relay_home_row_value, TypedValue.COMPLEX_UNIT_SP, sp);
        } else {
            row.setViewVisibility(R.id.relay_home_row_value, View.GONE);
        }
        return row;
    }

    // MARK: note

    private static RemoteViews note(Context ctx, HomeContent c, HomeWidgetRules.Size size, long now, RelayHomeStrings s) {
        RemoteViews b = new RemoteViews(ctx.getPackageName(), R.layout.relay_home_body_note);
        boolean small = size == HomeWidgetRules.Size.SMALL;
        boolean large = size == HomeWidgetRules.Size.LARGE;
        if (c.whenMs != null) {
            b.setTextViewText(R.id.relay_home_when, moment(ctx, c.whenMs, now, s));
            b.setTextColor(R.id.relay_home_when, c.tone == HomeContent.Tone.NEUTRAL ? ACCENT : toneColor(c.tone));
        } else {
            b.setViewVisibility(R.id.relay_home_when, View.GONE);
        }
        StringBuilder text = new StringBuilder();
        for (String l : c.lines) {
            if (text.length() > 0) text.append('\n');
            text.append(l);
        }
        b.setTextViewText(R.id.relay_home_text, text);
        b.setTextViewTextSize(R.id.relay_home_text, TypedValue.COMPLEX_UNIT_SP, small ? 13 : large ? 16 : 14);
        b.setInt(R.id.relay_home_text, "setMaxLines", small ? (c.whenMs == null ? 5 : 4) : large ? 16 : 7);
        if (c.caption != null && !small) {
            b.setTextViewText(R.id.relay_home_note_caption, c.caption);
        } else {
            b.setViewVisibility(R.id.relay_home_note_caption, View.GONE);
        }
        return b;
    }

    /**
     * A note's moment as a plain time («Сегодня в 14:30», «Завтра в 09:00», «15.12 14:30»): honest without a redraw
     * every minute (iOS counts down «через 25 мин» with per-minute timeline entries; a widget here redraws only on
     * changes and every 30 min).
     */
    static String moment(Context ctx, long when, long now, RelayHomeStrings s) {
        String time = timeFormat(ctx).format(new Date(when));
        Calendar a = Calendar.getInstance();
        a.setTimeInMillis(when);
        Calendar b = Calendar.getInstance();
        b.setTimeInMillis(now);
        int days = dayNumber(a) - dayNumber(b);
        if (days == 0) return s.today(time);
        if (days == 1) return s.tomorrow(time);
        if (days == -1) return s.yesterday(time);
        return new SimpleDateFormat("dd.MM", Locale.US).format(new Date(when)) + " " + time;
    }

    private static int dayNumber(Calendar c) {
        return c.get(Calendar.YEAR) * 400 + c.get(Calendar.DAY_OF_YEAR);
    }

    // MARK: scoreboard

    private static final int[][] SCORE_IDS = {
            {R.id.relay_home_name0, R.id.relay_home_score0, R.id.relay_home_buttons0, R.id.relay_home_minus0, R.id.relay_home_plus0},
            {R.id.relay_home_name1, R.id.relay_home_score1, R.id.relay_home_buttons1, R.id.relay_home_minus1, R.id.relay_home_plus1}};

    /** Sets the scoreboard's views in {@code b}, the widget's own views (relay_home_widget_score), and returns it. */
    private static RemoteViews scoreboard(RemoteViews b, HomeContent c, HomeWidgetRules.Size size, PendingIntent[][] buttons) {
        boolean small = size == HomeWidgetRules.Size.SMALL;
        boolean large = size == HomeWidgetRules.Size.LARGE;
        for (int i = 0; i < 2; i++) {
            int[] ids = SCORE_IDS[i];
            HomeContent.Side side = c.sides.get(i);
            boolean serving = c.serving != null && c.serving == i;
            CharSequence name = side.name;
            if (serving) {
                // The serving side in the tone, as a span: a plain colour set here would stay on the other side's
                // view after the serve moves (the views are reapplied, and the default is a night-aware resource).
                android.text.SpannableString sp = new android.text.SpannableString("● " + side.name);
                sp.setSpan(new android.text.style.ForegroundColorSpan(c.tone == HomeContent.Tone.NEUTRAL ? ACCENT : toneColor(c.tone)), 0, sp.length(), 0);
                name = sp;
            }
            b.setTextViewText(ids[0], name);
            b.setViewVisibility(ids[0], side.name.isEmpty() && !serving ? View.GONE : View.VISIBLE);
            b.setTextViewTextSize(ids[0], TypedValue.COMPLEX_UNIT_SP, small ? 13 : large ? 16 : 14);
            b.setTextViewText(ids[1], String.valueOf(side.score));
            b.setTextViewTextSize(ids[1], TypedValue.COMPLEX_UNIT_SP, small ? 34 : large ? 64 : 40);
            if (buttons != null) {
                b.setViewVisibility(ids[2], View.VISIBLE);
                b.setOnClickPendingIntent(ids[3], buttons[i][0]);
                b.setOnClickPendingIntent(ids[4], buttons[i][1]);
                b.setContentDescription(ids[3], side.name + ", −" + c.step);
                b.setContentDescription(ids[4], side.name + ", +" + c.step);
            } else {
                b.setViewVisibility(ids[2], View.GONE);
            }
        }
        b.setTextViewTextSize(R.id.relay_home_colon, TypedValue.COMPLEX_UNIT_SP, small ? 22 : large ? 40 : 26);
        b.setViewVisibility(R.id.relay_home_score_caption, c.caption != null && !small ? View.VISIBLE : View.GONE);
        if (c.caption != null && !small) b.setTextViewText(R.id.relay_home_score_caption, c.caption);
        return b;
    }

    // MARK: colours, sizes, formats

    static int toneColor(HomeContent.Tone t) {
        switch (t) {
            case OK:
                return OK;
            case WARN:
                return WARN;
            case BAD:
                return BAD;
            default:
                return ACCENT;
        }
    }

    private static int segment(HomeContent.Tone t) {
        switch (t) {
            case OK:
                return R.drawable.relay_home_segment_ok;
            case WARN:
                return R.drawable.relay_home_segment_warn;
            case BAD:
                return R.drawable.relay_home_segment_bad;
            default:
                return R.drawable.relay_home_segment_accent;
        }
    }

    private static int dot(HomeContent.Tone t) {
        switch (t) {
            case OK:
                return R.drawable.relay_home_dot_ok;
            case WARN:
                return R.drawable.relay_home_dot_warn;
            case BAD:
                return R.drawable.relay_home_dot_bad;
            default:
                return R.drawable.relay_home_dot_accent;
        }
    }

    private static int visualBackground(HomeContent.Tone t) {
        switch (t) {
            case OK:
                return R.drawable.relay_home_visual_bg_ok;
            case WARN:
                return R.drawable.relay_home_visual_bg_warn;
            case BAD:
                return R.drawable.relay_home_visual_bg_bad;
            default:
                return R.drawable.relay_home_visual_bg_accent;
        }
    }

    static int dp(Context ctx, float dp) {
        return Math.round(dp * ctx.getResources().getDisplayMetrics().density);
    }

    static DateFormat timeFormat(Context ctx) {
        return android.text.format.DateFormat.getTimeFormat(ctx);
    }

    /** The stamp's formats: the system's 12/24-hour time, the date as «12.12.26» (Telegram's widget). */
    static HomeStamp.Formats formats(final Context ctx) {
        return new HomeStamp.Formats() {
            @Override
            public String time(long ms) {
                return timeFormat(ctx).format(new Date(ms));
            }

            @Override
            public String date(long ms) {
                return new SimpleDateFormat("dd.MM.yy", Locale.US).format(new Date(ms));
            }
        };
    }
}
