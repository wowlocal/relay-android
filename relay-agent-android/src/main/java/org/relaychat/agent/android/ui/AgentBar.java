package org.relaychat.agent.android.ui;

import android.content.Context;
import android.graphics.Color;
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
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.relaychat.agent.browserkit.AgentLanguage;
import org.relaychat.agent.browserkit.AgentStrings;

import java.util.ArrayList;
import java.util.List;

/**
 * The agent's panel on the page (docs/relay-browser-v2.md, 1.1–1.6; iOS {@code RelayAgentBrowserBar}): docked
 * <b>under</b> the page, full width, so the page gets shorter instead of covered (the host ends the WebView above it).
 * One line while the agent drives (the current step in the chat's words over «Виталик · DNS · корзина · на телефоне»,
 * ✋ and ■); «✋ Ваш ход» in orange with the bot's message and «Готово» / «Не могу» while the bot handed the page over
 * (the dock is the request card); «✋ Страница у вас» with «Продолжить» alone while the person has it. Touching and
 * holding the panel shows the code permission, Stop (when ■ is hidden) and Stop and Forget Permission. Not docked (a
 * bot app's person page) it floats over the page as before, with the same parts.
 */
public final class AgentBar extends LinearLayout {
    public interface Listener {
        void onDone();
        default void onRetryReturn() {}
        default void onContinueHere() {}

        void onStop(boolean forget);

        void onTakeOver();

        void onGiveBack();

        /** «Не могу» (a hand-over whose plugin knows that end state). */
        default void onCant() {
        }

        /** The bar's ⌄ on a watched agent page: back offscreen, the agent goes on (docs/relay/AGENT-OFFSCREEN.md §5.4). */
        default void onHide() {
        }

        /** The panel's height changed (a state, the message): the host lays the page out again. */
        default void onHeightChange() {
        }
    }

    public static final long HINT_MS = 2_500;
    /** The agent's purple and the "needs you" orange (the lab's; iOS RelayAgentBrowserBar.accent / .attention). */
    public static final int ACCENT = 0xFF7B61FF;
    public static final int ATTENTION = 0xFFFF9F0A;

    private final SheetTheme theme;
    private final Listener listener;
    private final TextView hint;
    private final LinearLayout panel;
    private final TextView avatar;
    private final TextView title;
    private final TextView subtitle;
    private final TextView message;
    private final TextView hide;
    private final TextView takeOver;
    private final TextView resume;
    private final TextView stop;
    private final android.widget.ProgressBar uploadBar;
    private final LinearLayout actions;
    private final TextView done;
    private final TextView cant;
    private final Handler main = new Handler(Looper.getMainLooper());
    private AgentStrings strings = new AgentStrings(AgentLanguage.EN);
    private boolean docked = true;
    private boolean forgettable;
    private String codeLine;
    private String mode = "driving";
    private int hintGeneration;
    private String shown = "";
    private int reportedHeight = -1;

    public AgentBar(Context context, SheetTheme theme, final Listener listener) {
        super(context);
        this.theme = theme;
        this.listener = listener;
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_HORIZONTAL);
        setClipChildren(false);
        setClipToPadding(false);
        // Above the page's own views in the browser's window view.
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

        panel = new LinearLayout(context);
        panel.setOrientation(VERTICAL);
        panel.setClickable(true);
        panel.setContentDescription("relay-agent-browser-bar");
        panel.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                return showHoldMenu();
            }
        });

        LinearLayout row = new LinearLayout(context);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        int side = SheetTheme.dp(context, 16);
        row.setPadding(side, SheetTheme.dp(context, 12), SheetTheme.dp(context, 12), SheetTheme.dp(context, 12));

        // rc-3 BROW-073 (owner: «может кнопку добавить снизу?»): ⌄, Telegram's minimize arrow, at the dock's leading
        // end, in thumb reach and away from the otter's bottom-right corner; a 48 dp target around its 36 dp circle.
        // It does what the sheet's swipe down does: the page goes back offscreen, the agent goes on (never close, never
        // stop). The uiautomator id is relay-browser-minimize (iOS's identifier).
        hide = new TextView(context);
        hide.setBackground(new MinimizeDrawable(context, theme.secondaryText));
        hide.setClickable(true);
        hide.setFocusable(true);
        hide.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onHide();
            }
        });
        hide.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.Button.class.getName());
                info.setViewIdResourceName(host.getContext().getPackageName() + ":id/relay-browser-minimize");
            }
        });
        int target = SheetTheme.dp(context, MINIMIZE_TARGET_DP), inset = (target - SheetTheme.dp(context, 36)) / 2;
        LayoutParams mlp = new LayoutParams(target, target);
        // The circle lines up with the row's 16 dp edge; the row keeps its height (the target overhangs its padding).
        mlp.leftMargin = -inset;
        mlp.rightMargin = SheetTheme.dp(context, 10) - inset;
        mlp.topMargin = -inset;
        mlp.bottomMargin = -inset;
        row.addView(hide, mlp);

        avatar = new TextView(context);
        avatar.setTextColor(0xFFFFFFFF);
        avatar.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        avatar.setTypeface(Typeface.DEFAULT_BOLD);
        avatar.setGravity(Gravity.CENTER);
        GradientDrawable avatarBg = new GradientDrawable();
        avatarBg.setShape(GradientDrawable.OVAL);
        avatarBg.setColor(ACCENT);
        avatar.setBackground(avatarBg);
        avatar.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        LayoutParams alp = new LayoutParams(SheetTheme.dp(context, 36), SheetTheme.dp(context, 36));
        alp.rightMargin = SheetTheme.dp(context, 10);
        row.addView(avatar, alp);

        LinearLayout texts = new LinearLayout(context);
        texts.setOrientation(VERTICAL);
        title = text(context, 16, true, theme.primaryText, 1);
        title.setContentDescription(null);
        subtitle = text(context, 12.5f, false, theme.secondaryText, 1);
        texts.addView(title);
        texts.addView(subtitle);
        row.addView(texts, new LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f));

        takeOver = circle(context, "✋", ACCENT, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onTakeOver();
            }
        });
        resume = new TextView(context);
        resume.setTextColor(0xFFFFFFFF);
        resume.setTypeface(Typeface.DEFAULT_BOLD);
        resume.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        resume.setGravity(Gravity.CENTER);
        resume.setSingleLine(true);
        int rp = SheetTheme.dp(context, 14);
        resume.setPadding(rp, 0, rp, 0);
        GradientDrawable resumeBg = new GradientDrawable();
        resumeBg.setCornerRadius(SheetTheme.dp(context, 18));
        resumeBg.setColor(ACCENT);
        resume.setBackground(resumeBg);
        resume.setClickable(true);
        resume.setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onGiveBack();
            }
        });
        stop = circle(context, "■", 0xFFFF3B30, new OnClickListener() {
            @Override
            public void onClick(View v) {
                listener.onStop(false);
            }
        });
        stop.setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                return showHoldMenu();
            }
        });
        int gap = SheetTheme.dp(context, 8);
        for (TextView b : new TextView[]{takeOver, resume, stop}) {
            LayoutParams lp = new LayoutParams(b == resume ? LayoutParams.WRAP_CONTENT : SheetTheme.dp(context, 36), SheetTheme.dp(context, 36));
            lp.leftMargin = gap;
            row.addView(b, lp);
        }
        panel.addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        message = text(context, 15, false, theme.primaryText, 5);
        message.setPadding(side, 0, side, 0);
        message.setVisibility(GONE);
        panel.addView(message, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        uploadBar = new android.widget.ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal);
        uploadBar.setMax(100);
        uploadBar.setVisibility(GONE);
        LayoutParams uploadLayout = new LayoutParams(LayoutParams.MATCH_PARENT, SheetTheme.dp(context, 16));
        uploadLayout.setMargins(side, 0, side, SheetTheme.dp(context, 6));
        panel.addView(uploadBar, uploadLayout);

        actions = new LinearLayout(context);
        actions.setOrientation(HORIZONTAL);
        actions.setPadding(side, SheetTheme.dp(context, 12), side, SheetTheme.dp(context, 14));
        done = big(context, true, new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (returnFailed()) listener.onRetryReturn();
                else listener.onDone();
            }
        });
        cant = big(context, false, new OnClickListener() {
            @Override
            public void onClick(View v) {
                if (returnFailed()) listener.onContinueHere();
                else listener.onCant();
            }
        });
        actions.addView(done, new LayoutParams(0, SheetTheme.dp(context, 46), 1f));
        LayoutParams clp = new LayoutParams(0, SheetTheme.dp(context, 46), 1f);
        clp.leftMargin = SheetTheme.dp(context, 10);
        actions.addView(cant, clp);
        actions.setVisibility(GONE);
        panel.addView(actions, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));

        addView(panel, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
        setContentDescription("relay-agent-bar");
        applyStrings();
        applyStyle();
    }

    private static TextView text(Context context, float sp, boolean bold, int color, int lines) {
        TextView t = new TextView(context);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setMaxLines(lines);
        if (lines == 1) t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    /** ⌄'s touch target (dp): Android's 48 dp minimum, around the 36 dp circle the other buttons have. */
    public static final int MINIMIZE_TARGET_DP = 48;

    /**
     * ⌄ as Telegram draws its browser's minimize (WebActionBar.ForwardDrawable in its collapse state: a 2 dp chevron
     * pointing down) on the dock's 36 dp circle, a 16 % tint of the colour, centred in the 48 dp target.
     */
    static final class MinimizeDrawable extends android.graphics.drawable.Drawable {
        private final android.graphics.Paint fill = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Paint stroke = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path path = new android.graphics.Path();
        private final float circle, glyph;

        MinimizeDrawable(Context context, int color) {
            fill.setColor((color & 0x00FFFFFF) | 0x29000000);
            stroke.setColor(color);
            stroke.setStyle(android.graphics.Paint.Style.STROKE);
            stroke.setStrokeCap(android.graphics.Paint.Cap.ROUND);
            stroke.setStrokeJoin(android.graphics.Paint.Join.ROUND);
            stroke.setStrokeWidth(SheetTheme.dp(context, 2));
            circle = SheetTheme.dp(context, 36);
            glyph = SheetTheme.dp(context, 24);
        }

        @Override
        public void draw(android.graphics.Canvas canvas) {
            Rect b = getBounds();
            float cx = b.exactCenterX(), cy = b.exactCenterY();
            canvas.drawCircle(cx, cy, circle / 2f, fill);
            // Telegram's arms: .27 of the 24 dp glyph each way, the tip a little below the centre.
            float arm = glyph * .27f, tip = cy + arm / 2f;
            path.rewind();
            path.moveTo(cx - arm, tip - arm);
            path.lineTo(cx, tip);
            path.lineTo(cx + arm, tip - arm);
            canvas.drawPath(path, stroke);
        }

        @Override public void setAlpha(int alpha) { }
        @Override public void setColorFilter(android.graphics.ColorFilter filter) { }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    /** A round icon button (✋, ■): the colour on a 16 % tint of itself. */
    private static TextView circle(Context context, String glyph, int color, OnClickListener click) {
        TextView b = new TextView(context);
        b.setText(glyph);
        b.setTextColor(color);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setGravity(Gravity.CENTER);
        b.setIncludeFontPadding(false);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor((color & 0x00FFFFFF) | 0x29000000);
        b.setBackground(bg);
        b.setClickable(true);
        b.setOnClickListener(click);
        return b;
    }

    /** «Готово» (orange, filled) and «Не могу» (grey). */
    private TextView big(Context context, boolean filled, OnClickListener click) {
        TextView b = new TextView(context);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setGravity(Gravity.CENTER);
        b.setSingleLine(true);
        b.setTextColor(filled ? 0xFF000000 : theme.primaryText);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(SheetTheme.dp(context, 12));
        bg.setColor(filled ? ATTENTION : SheetTheme.blend(theme.card, theme.primaryText, 0.10f));
        b.setBackground(bg);
        b.setClickable(true);
        b.setOnClickListener(click);
        return b;
    }

    // MARK: Content

    /** Docked under the page (flat on the page's bottom edge, full width) or floating over it (a bot app's page). */
    public void setDocked(boolean docked) {
        if (this.docked == docked) return;
        this.docked = docked;
        applyStyle();
        refreshHeight();
    }

    public boolean isDocked() {
        return docked;
    }

    /**
     * The dock's state, as the session words it (docs/relay-browser-v2.md): {@code mode} driving, hand_over or
     * person_has_page; {@code headline} the step, «✋ Ваш ход» or «✋ Страница у вас»; {@code detail} «bot · task · на
     * телефоне» or who waits; {@code handOverMessage} the bot's message (hand_over); {@code code} the code permission
     * line or null (in the hold menu); {@code canForget}: the hold menu offers Stop and Forget Permission;
     * {@code declinable}: «Не могу»; {@code hideable}: ⌄ (a watched agent page).
     */
    private boolean returnFailed() {
        return "cloud_failed".equals(mode) || "cloud_unverified".equals(mode) || "cloud_size".equals(mode) || "cloud_rate".equals(mode) || "local_unconfirmed".equals(mode);
    }

    public void updateDock(AgentStrings strings, String botName, String headline, String detail, String handOverMessage, String code,
                           String mode, boolean canForget, boolean declinable, boolean hideable) {
        updateDock(strings, botName, headline, detail, handOverMessage, code, mode, canForget, declinable, hideable, null);
    }

    public void updateDock(AgentStrings strings, String botName, String headline, String detail, String handOverMessage, String code,
                           String mode, boolean canForget, boolean declinable, boolean hideable, Integer uploadPercent) {
        uploadBar.setVisibility(uploadPercent != null ? VISIBLE : GONE);
        if (uploadPercent != null) {
            uploadBar.setIndeterminate(uploadPercent < 0);
            if (uploadPercent >= 0) uploadBar.setProgress(uploadPercent);
            uploadBar.setContentDescription(headline);
        }
        if (strings != null && strings.language != this.strings.language) {
            this.strings = strings;
            applyStrings();
        }
        this.mode = mode;
        this.codeLine = code != null && !code.isEmpty() ? code : null;
        this.forgettable = canForget;
        String bot = botName != null ? botName : "";
        int dot = bot.indexOf(" · ");
        String name = dot >= 0 ? bot.substring(0, dot) : bot;
        avatar.setText(name.isEmpty() ? "•" : new String(Character.toChars(name.codePointAt(0))).toUpperCase(java.util.Locale.ROOT));
        title.setText(headline);
        subtitle.setText(detail);
        subtitle.setVisibility(detail == null || detail.isEmpty() ? GONE : VISIBLE);
        boolean retry = returnFailed();
        boolean cloud = "cloud_hand_over".equals(mode) || "cloud_person".equals(mode);
        boolean handOver = "hand_over".equals(mode) || "cloud_hand_over".equals(mode) || retry;
        boolean personHas = "person_has_page".equals(mode) || "cloud_person".equals(mode);
        AgentStrings words = this.strings;
        done.setText(retry ? words.retryCloud() : cloud ? words.continueCloud() : words.done());
        cant.setText(retry ? words.allowHere() : words.cant());
        resume.setText(cloud ? words.continueCloud() : words.resume());
        done.setContentDescription(done.getText());
        cant.setContentDescription(cant.getText());
        resume.setContentDescription(resume.getText());
        String text = handOverMessage != null ? handOverMessage : "";
        message.setText(text);
        message.setVisibility(handOver && !text.isEmpty() ? VISIBLE : GONE);
        actions.setVisibility(handOver ? VISIBLE : GONE);
        cant.setVisibility(handOver && (declinable || retry) ? VISIBLE : GONE);
        hide.setVisibility(hideable ? VISIBLE : GONE);
        takeOver.setVisibility("driving".equals(mode) ? VISIBLE : GONE);
        resume.setVisibility(personHas ? VISIBLE : GONE);
        // While the person has the page, «Продолжить» stands alone; Stop is in the hold menu (the lab's dock).
        stop.setVisibility(personHas ? GONE : VISIBLE);
        if (!"driving".equals(mode)) hideHint();
        if (!canForget) {
            HoldMenu current = HoldMenu.current();
            if (current != null && current.title().equals(strings().stopAndForget())) current.dismiss();
        }
        applyStyle();
        StringBuilder b = new StringBuilder(hideable ? "[⌄] " + headline : headline);
        if (detail != null && !detail.isEmpty()) b.append(" | ").append(detail);
        if (handOver && !text.isEmpty()) b.append(" | ").append(text);
        if (codeLine != null) b.append(" | ").append(codeLine);
        if (takeOver.getVisibility() == VISIBLE) b.append(" | [Take over]");
        if (resume.getVisibility() == VISIBLE) b.append(" | [Give back]");
        if (handOver) b.append(" | [Done]");
        if (cant.getVisibility() == VISIBLE) b.append(" | [I can't]");
        b.append(canForget ? " | [Stop (hold: Forget)]" : " | [Stop]");
        b.append(docked ? " | (docked)" : " | (floating)");
        shown = b.toString();
        refreshHeight();
    }

    /**
     * The bar of a page that does not dock (a bot app's person page, RelayPersonPage), with the old words: the title,
     * the detail (its request), Done.
     */
    public void update(String titleText, String code, String detailText, String mode, boolean canForget) {
        boolean handOver = "hand_over".equals(mode);
        updateDock(strings, titleText, titleText, handOver ? "" : detailText, handOver ? detailText : "", code, mode, canForget, false, false);
    }

    private AgentStrings strings() {
        return strings;
    }

    private void applyStrings() {
        AgentStrings s = strings;
        done.setText(s.done());
        cant.setText(s.cant());
        resume.setText(s.resume());
        takeOver.setContentDescription(s.takeOver());
        stop.setContentDescription(s.stop());
        hide.setContentDescription(s.minimize());
        done.setContentDescription(s.done());
        cant.setContentDescription(s.cant());
        resume.setContentDescription(s.resume());
    }

    private static boolean dark(int color) {
        double l = 0.2126 * Color.red(color) + 0.7152 * Color.green(color) + 0.0722 * Color.blue(color);
        return l < 128;
    }

    private void applyStyle() {
        boolean attention = "hand_over".equals(mode) || "cloud_hand_over".equals(mode) || returnFailed();
        boolean isDark = dark(theme.card);
        int background = attention ? (isDark ? 0xFA33240D : 0xFAFFF5E3) : ((theme.card & 0x00FFFFFF) | 0xFA000000);
        GradientDrawable bg = new GradientDrawable();
        float r = SheetTheme.dp(getContext(), docked ? 20 : 18);
        bg.setCornerRadii(docked ? new float[]{r, r, r, r, 0, 0, 0, 0} : new float[]{r, r, r, r, r, r, r, r});
        bg.setColor(background);
        bg.setStroke(SheetTheme.dp(getContext(), attention ? 1.5f : 0.5f), attention ? ATTENTION : theme.separator);
        panel.setBackground(bg);
        panel.setElevation(SheetTheme.dp(getContext(), docked ? 4 : 6));
        title.setTextColor(attention ? ATTENTION : theme.primaryText);
    }

    private void refreshHeight() {
        post(new Runnable() {
            @Override
            public void run() {
                int h = getHeight();
                if (h != reportedHeight) {
                    reportedHeight = h;
                    listener.onHeightChange();
                }
            }
        });
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (h != reportedHeight) {
            reportedHeight = h;
            listener.onHeightChange();
        }
    }

    /**
     * Touch and hold: Stop while ■ is hidden, Stop and Forget Permission for an always-allowed bot, and the bot's code
     * permission here (a permission, not a status: docs/relay-browser-v2.md, 1.2). False when there is nothing to offer.
     */
    public boolean showHoldMenu() {
        final List<String> titles = new ArrayList<String>();
        List<Boolean> destructive = new ArrayList<Boolean>();
        List<Runnable> picks = new ArrayList<Runnable>();
        if (stop.getVisibility() != VISIBLE) {
            titles.add(strings.stop());
            destructive.add(true);
            picks.add(new Runnable() {
                @Override
                public void run() {
                    listener.onStop(false);
                }
            });
        }
        if (forgettable) {
            titles.add(strings.stopAndForget());
            destructive.add(true);
            picks.add(new Runnable() {
                @Override
                public void run() {
                    listener.onStop(true);
                }
            });
        }
        // The permission line last: an item to read, not to pick (the actions come first, under the finger).
        if (codeLine != null) {
            titles.add(codeLine);
            destructive.add(false);
            picks.add(new Runnable() {
                @Override
                public void run() {
                }
            });
        }
        if (titles.isEmpty()) return false;
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        boolean[] d = new boolean[destructive.size()];
        for (int i = 0; i < d.length; i++) d[i] = destructive.get(i);
        HoldMenu.showMenu(panel, theme, titles.toArray(new String[0]), d, picks.toArray(new Runnable[0]));
        return true;
    }

    /** Stop's touch-and-hold menu (the debug remote's {@code hold stop}): the dock's hold menu. */
    public void showStopMenu() {
        showHoldMenu();
    }

    /** A line above a floating bar for {@link #HINT_MS} (the dock has none: a tap on the page pauses). */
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

    /** A control's rect on screen (px): take-over, give-back, done, cant, stop, hide, bar. */
    public Rect rectOf(String name) {
        switch (name) {
            case "take-over": return HoldMenu.screenRect(takeOver);
            case "give-back": return HoldMenu.screenRect(resume);
            case "done": return HoldMenu.screenRect(done);
            case "cant": return HoldMenu.screenRect(cant);
            case "stop": return HoldMenu.screenRect(stop);
            case "hide": return HoldMenu.screenRect(hide);
            default: return HoldMenu.screenRect(panel);
        }
    }

    /** The panel's own height (px), without the hint above a floating bar. */
    public int panelHeight() {
        return panel.getHeight();
    }

    /** The dock as the person reads it (iOS's debugText), with the hint while it shows. */
    public String debugText() {
        return shown + (hintShown() ? " | hint: " + hint.getText() : "");
    }

    /** Layout params for the dock in a FrameLayout: full width at the bottom (the host sets the bottom margin). */
    public static FrameLayout.LayoutParams dockedParams() {
        return new FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
    }
}
