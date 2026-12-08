package org.telegram.relay.agent;

import android.content.Context;
import android.graphics.Color;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.relaychat.agent.helpers.BackgroundTabs;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BottomSheet;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.LaunchActivity;

import java.util.List;

/**
 * The background tabs' indicator (docs relay-background-tabs.md §5): a small capsule over the main activity, bottom
 * centre above the tab bar, at most 280 dp wide, whenever any tab lives (the owner asked never to have hidden audio).
 * One tab: its app, label or media title, play/pause (audio) and ✕ (Stop). Several: "N background tabs" and ✕ (Stop
 * all). A tap opens the list ({@code relay-background-list}): per tab its app, label, what it does, play/pause, Show page
 * (its address in Relay's browser), Open app, Stop; then Stop all. Main thread.
 */
final class RelayBackgroundTabsIndicator {
    static final String PILL_ID = "relay-background-pill";
    static final String LIST_ID = "relay-background-list";
    private static LinearLayout pill;
    private static TextView pillText;
    private static ImageView pillPlay;
    private static LaunchActivity pillActivity;
    private static BottomSheet list;
    private static LinearLayout listRows;

    private RelayBackgroundTabsIndicator() {
    }

    /** The tabs changed (or the activity resumed): the capsule and an open list follow. */
    static void refresh() {
        BackgroundTabs t = RelayBackgroundTabs.tabs();
        List<BackgroundTabs.View> views = t != null ? t.views() : java.util.Collections.<BackgroundTabs.View>emptyList();
        LaunchActivity a = LaunchActivity.instance;
        if (views.isEmpty() || a == null || a.isFinishing() || a.frameLayout == null) {
            removePill();
            if (views.isEmpty()) dismissList();
            return;
        }
        ensurePill(a);
        fillPill(views);
        if (list != null && listRows != null) fillList(listRows, views);
    }

    static void activityDestroyed() {
        removePill();
        dismissList();
    }

    private static void removePill() {
        if (pill != null) AndroidUtilities.removeFromParent(pill);
        pill = null;
        pillText = null;
        pillPlay = null;
        pillActivity = null;
    }

    private static void dismissList() {
        BottomSheet b = list;
        list = null;
        listRows = null;
        if (b != null) {
            try {
                b.dismiss();
            } catch (RuntimeException ignore) {
            }
        }
    }

    private static void ensurePill(LaunchActivity a) {
        if (pill != null && pillActivity == a && pill.getParent() == a.frameLayout) return;
        removePill();
        Context c = a;
        LinearLayout p = new LinearLayout(c) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int max = AndroidUtilities.dp(280);
                int w = MeasureSpec.getSize(widthMeasureSpec);
                super.onMeasure(MeasureSpec.makeMeasureSpec(Math.min(max, w > 0 ? w : max), MeasureSpec.AT_MOST), heightMeasureSpec);
            }
        };
        p.setOrientation(LinearLayout.HORIZONTAL);
        p.setGravity(Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(AndroidUtilities.dp(20));
        bg.setColor(0xEE222327);
        p.setBackground(bg);
        p.setPadding(AndroidUtilities.dp(14), 0, AndroidUtilities.dp(4), 0);
        p.setMinimumHeight(AndroidUtilities.dp(40));
        p.setElevation(AndroidUtilities.dp(4));
        p.setTag(PILL_ID);
        p.setOnClickListener(v -> showList());
        TextView text = new TextView(c);
        text.setTextColor(Color.WHITE);
        text.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        text.setSingleLine(true);
        text.setEllipsize(TextUtils.TruncateAt.END);
        p.addView(text, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        ImageView play = icon(c, R.drawable.ic_action_pause);
        p.addView(play, new LinearLayout.LayoutParams(AndroidUtilities.dp(36), AndroidUtilities.dp(36)));
        ImageView close = icon(c, R.drawable.ic_close_white);
        close.setContentDescription("Stop");
        close.setOnClickListener(v -> {
            BackgroundTabs t = RelayBackgroundTabs.tabs();
            List<BackgroundTabs.View> views = t != null ? t.views() : null;
            if (views == null || views.isEmpty()) return;
            if (views.size() == 1) RelayBackgroundTabs.stop(views.get(0));
            else RelayBackgroundTabs.stopAll();
        });
        p.addView(close, new LinearLayout.LayoutParams(AndroidUtilities.dp(36), AndroidUtilities.dp(36)));
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        // Above the tab bar (and clear of the agent chip, which keeps to the side edges).
        lp.bottomMargin = AndroidUtilities.dp(76) + AndroidUtilities.navigationBarHeight;
        lp.leftMargin = lp.rightMargin = AndroidUtilities.dp(16);
        a.frameLayout.addView(p, lp);
        pill = p;
        pillText = text;
        pillPlay = play;
        pillActivity = a;
    }

    private static ImageView icon(Context c, int res) {
        ImageView v = new ImageView(c);
        v.setImageResource(res);
        v.setScaleType(ImageView.ScaleType.CENTER);
        v.setColorFilter(new PorterDuffColorFilter(Color.WHITE, PorterDuff.Mode.SRC_IN));
        v.setBackground(Theme.createSelectorDrawable(0x33FFFFFF, Theme.RIPPLE_MASK_CIRCLE_20DP));
        return v;
    }

    private static void fillPill(List<BackgroundTabs.View> views) {
        if (pill == null) return;
        final BackgroundTabs.View one = views.size() == 1 ? views.get(0) : null;
        BackgroundTabs.View playing = null;
        for (BackgroundTabs.View v : views) if (v.playing) playing = v;
        String line;
        if (one != null) {
            String media = one.mediaTitle();
            line = RelayBackgroundTabs.appName(one.owner, one.app) + " · " + (media != null ? media : one.label + " · " + doing(one).toLowerCase());
        } else {
            line = views.size() + " background tabs" + (playing != null && playing.mediaTitle() != null ? " · " + playing.mediaTitle() : "");
        }
        pillText.setText(line);
        pill.setContentDescription("Background tabs: " + line);
        final BackgroundTabs.View audio = one != null && one.audio ? one : playing;
        if (audio != null) {
            pillPlay.setVisibility(View.VISIBLE);
            pillPlay.setImageResource(audio.playing ? R.drawable.ic_action_pause : R.drawable.ic_action_play);
            pillPlay.setContentDescription(audio.playing ? "Pause" : "Play");
            pillPlay.setOnClickListener(v -> RelayBackgroundTabs.toggle(audio));
        } else {
            pillPlay.setVisibility(View.GONE);
        }
    }

    /** What a tab is doing, for the person. */
    static String doing(BackgroundTabs.View v) {
        switch (v.state) {
            case BackgroundTabs.STATE_PLAYING:
                return "Playing";
            case BackgroundTabs.STATE_PAUSED:
                return "Paused";
            case BackgroundTabs.STATE_NEEDS_PERSON:
                return "Needs you";
            case BackgroundTabs.STATE_LOADING:
                return "Loading";
            default:
                return v.keepalive ? "Keeping the session" : "Open";
        }
    }

    // MARK: The list

    static void showList() {
        LaunchActivity a = LaunchActivity.instance;
        BackgroundTabs t = RelayBackgroundTabs.tabs();
        if (a == null || a.isFinishing() || t == null || t.count() == 0) return;
        dismissList();
        LinearLayout root = new LinearLayout(a);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setTag(LIST_ID);
        root.setPadding(0, AndroidUtilities.dp(8), 0, AndroidUtilities.dp(8));
        TextView title = new TextView(a);
        title.setText("Background tabs");
        title.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
        title.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 18);
        title.setTypeface(AndroidUtilities.bold());
        title.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(8), AndroidUtilities.dp(20), AndroidUtilities.dp(8));
        root.addView(title);
        LinearLayout rows = new LinearLayout(a);
        rows.setOrientation(LinearLayout.VERTICAL);
        root.addView(rows);
        TextView stopAll = button(a, "Stop all", Theme.getColor(Theme.key_text_RedRegular));
        stopAll.setOnClickListener(v -> {
            RelayBackgroundTabs.stopAll();
            dismissList();
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = AndroidUtilities.dp(12);
        lp.topMargin = AndroidUtilities.dp(4);
        root.addView(stopAll, lp);
        fillList(rows, t.views());
        BottomSheet b = new BottomSheet(a, false);
        b.setCustomView(root);
        b.setOnDismissListener(d -> {
            if (list == b) {
                list = null;
                listRows = null;
            }
        });
        list = b;
        listRows = rows;
        b.show();
    }

    private static void fillList(LinearLayout rows, List<BackgroundTabs.View> views) {
        Context c = rows.getContext();
        rows.removeAllViews();
        for (final BackgroundTabs.View v : views) {
            LinearLayout row = new LinearLayout(c);
            row.setOrientation(LinearLayout.VERTICAL);
            row.setPadding(AndroidUtilities.dp(20), AndroidUtilities.dp(8), AndroidUtilities.dp(20), AndroidUtilities.dp(4));
            TextView name = new TextView(c);
            name.setText(RelayBackgroundTabs.appName(v.owner, v.app) + " · " + v.label);
            name.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            name.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
            name.setSingleLine(true);
            name.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(name);
            TextView what = new TextView(c);
            String media = v.mediaTitle();
            what.setText(doing(v) + (media != null ? " · " + media : ""));
            what.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            what.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
            what.setSingleLine(true);
            what.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(what);
            LinearLayout buttons = new LinearLayout(c);
            buttons.setOrientation(LinearLayout.HORIZONTAL);
            int blue = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText4);
            if (v.audio) {
                TextView play = button(c, v.playing ? "Pause" : "Play", blue);
                play.setOnClickListener(x -> RelayBackgroundTabs.toggle(v));
                buttons.addView(play);
            }
            TextView show = button(c, "Show page", blue);
            show.setOnClickListener(x -> {
                dismissList();
                RelayBackgroundTabs.showPage(v);
            });
            buttons.addView(show);
            TextView open = button(c, "Open app", blue);
            open.setOnClickListener(x -> {
                dismissList();
                RelayBackgroundTabs.openApp(v);
            });
            buttons.addView(open);
            TextView stop = button(c, "Stop", Theme.getColor(Theme.key_text_RedRegular));
            stop.setOnClickListener(x -> RelayBackgroundTabs.stop(v));
            buttons.addView(stop);
            row.addView(buttons);
            rows.addView(row);
        }
    }

    private static TextView button(Context c, String text, int color) {
        TextView b = new TextView(c);
        b.setText(text);
        b.setTextColor(color);
        b.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 14);
        b.setTypeface(AndroidUtilities.bold());
        b.setGravity(Gravity.CENTER);
        b.setPadding(AndroidUtilities.dp(8), AndroidUtilities.dp(8), AndroidUtilities.dp(8), AndroidUtilities.dp(8));
        b.setBackground(Theme.createSelectorDrawable(Theme.getColor(Theme.key_listSelector), Theme.RIPPLE_MASK_ROUNDRECT_6DP));
        return b;
    }
}
