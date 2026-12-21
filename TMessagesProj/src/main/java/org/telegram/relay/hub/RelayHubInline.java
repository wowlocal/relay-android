package org.telegram.relay.hub;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.hub.HubComposer;
import org.relaychat.agent.hub.HubLayout;
import org.relaychat.agent.hub.HubTemplate;
import org.relaychat.agent.hub.HubWidget;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.relay.RelayConfig;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ItemOptions;

import java.util.ArrayList;
import java.util.List;

/**
 * The Hub inline in the chat list (owner 2026-12-07, the chosen mock, option 6 "Pull-down hub"): a header above the
 * search field and the folder tabs, revealed by pulling the list down and part of the list's own scroll (the chat
 * list's stories header mechanics: it tracks the finger 1:1 and snaps open or closed), never an overlay. Compact cards
 * (an optional visual, the widget's title, one line of value: {@link HubTemplate#compactLine()}), two per row; a card
 * whose headline does not fit half a row takes the row (option B, {@link org.relaychat.agent.hub.HubCardFit}); half
 * cards pair in order, a full card that comes while a half card waits goes after that pair, and a half card with no
 * half card after it takes its row alone ({@link org.relaychat.agent.hub.HubCardGrid}). Long press: Always Show / Move to Top, Open Chat,
 * Mute, Smart Hub, Remove. Empty: no cards, and the host keeps the stock pull ({@link #hasCards()}). Main thread.
 */
@SuppressLint("ViewConstructor")
public class RelayHubInline extends ViewGroup implements RelayHub.Listener {
    /** At most this many cards (four rows); the rest stays in the panel's list. */
    public static final int MAX_CARDS = 8;
    private static final int CARD_DP = RelayHubCardPainter.CARD_DP, GAP_DP = RelayHubCardPainter.GAP_DP, SIDE_DP = 12, TOP_DP = 6, BOTTOM_DP = 10;

    private static final int FOOTER_DP = 30;

    private final BaseFragment host;
    private final int account;
    private final List<Card> cards = new ArrayList<>();
    /** "N more · N hidden for now · N bots muted · Unmute": only when one applies; its tap offers them. */
    private final TextView footer;
    private int moreCount, hiddenCount;
    /** "N more" tapped: every card shown inline (no cap) until the Hub closes (iOS parity, 2026-12-07). */
    private boolean expanded;
    private final List<String> mutedBots = new ArrayList<>();
    private Runnable onChanged;
    private java.util.concurrent.Callable<View> dragTarget;
    private int clipTop;
    private int lastHeightDp = -1;

    public RelayHubInline(Context context, BaseFragment host) {
        super(context);
        this.host = host;
        this.account = host.getCurrentAccount();
        setWillNotDraw(false);
        setClipChildren(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setContentDescription(LocaleController.getString(R.string.RelayHubTitle));
        footer = new TextView(context);
        footer.setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13);
        footer.setGravity(android.view.Gravity.CENTER);
        footer.setSingleLine(true);
        footer.setEllipsize(TextUtils.TruncateAt.END);
        footer.setOnClickListener(v -> footerMenu());
        footer.setVisibility(GONE);
        addView(footer);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
    }

    /** Where a vertical drag that starts on the Hub goes: the chat list (it moves and snaps as from anywhere else). */
    public void setDragTarget(java.util.concurrent.Callable<View> target) {
        dragTarget = target;
    }

    /** Called when the cards (and so the height) change. */
    public void setOnChanged(Runnable r) {
        onChanged = r;
    }

    /** Something to show: cards, or the footer (more, hidden for now, muted bots: the way back to them). */
    public boolean hasCards() {
        return !cards.isEmpty() || footer.getVisibility() == VISIBLE;
    }

    /** The header's height in dp (0 when empty): the host's stories height while the Hub is inline. */
    public int heightDp() {
        if (!hasCards()) return 0;
        int rows = org.relaychat.agent.hub.HubCardGrid.rowCount(spans(gridWidth()));
        int h = TOP_DP + (rows > 0 ? rows * CARD_DP + (rows - 1) * GAP_DP : 0) + BOTTOM_DP;
        if (footer.getVisibility() == VISIBLE) h += FOOTER_DP - (rows > 0 ? BOTTOM_DP / 2 : 0);
        return h;
    }

    /** The grid's width in px: the view's (last measured) width, else the screen's, less the sides. */
    private int gridWidth() {
        int w = measuredWidth > 0 ? measuredWidth : AndroidUtilities.displaySize.x;
        return Math.max(0, w - dp(SIDE_DP) * 2);
    }

    private int measuredWidth;

    /**
     * Each card's span in a grid {@code gridPx} wide (the fit runs on dp: px / density); while the band is revealed a
     * card keeps the span it had (no card jumps under the finger when a live value comes), unless the width changed.
     */
    private List<String> spans(int gridPx) {
        double gridDp = gridPx / AndroidUtilities.density;
        if (gridDp != frozenGridDp) {
            frozenSpans.clear();
            frozenGridDp = gridDp;
        }
        List<String> out = new ArrayList<>();
        for (Card c : cards) {
            String fit = c.spanFor(gridDp);
            if (revealedNow && c.widget != null) {
                String kept = frozenSpans.get(c.widget.id);
                if (kept == null) frozenSpans.put(c.widget.id, fit);
                else fit = c.fitSpan = kept;
            }
            out.add(fit);
        }
        return out;
    }

    /** The cards' frames in px (and each card told whether it has the row). */
    private int[][] frames(int gridPx) {
        int[][] f = org.relaychat.agent.hub.HubCardGrid.frames(spans(gridPx), gridPx, dp(CARD_DP), dp(GAP_DP));
        for (int i = 0; i < f.length; i++) cards.get(i).painter.span = f[i][2] >= gridPx - 1 ? org.relaychat.agent.hub.HubCardGrid.FULL : org.relaychat.agent.hub.HubCardGrid.HALF;
        return f;
    }

    private int rows() {
        return org.relaychat.agent.hub.HubCardGrid.rowCount(spans(gridWidth()));
    }

    /** The part under the action bar (px from the top) is not drawn: the header scrolls up behind it. */
    public void setClipTop(int px) {
        px = Math.max(0, px);
        if (px != clipTop) {
            clipTop = px;
            invalidate();
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        RelayHub.addListener(this);
        rebuild();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        RelayHub.removeListener(this);
    }

    @Override
    public void hubChanged(int account) {
        if (account != this.account) return;
        rebuild();
        // A card that joined, or one on screen that the bot just changed, is seen after its second on screen.
        RelayHub hub = RelayHub.of(account);
        if (revealedNow && hub != null) {
            for (Card c : cards) {
                if (c.widget != null && hub.store.layout().isFresh(c.widget)) {
                    removeCallbacks(markSeen);
                    postDelayed(markSeen, 1000);
                    break;
                }
            }
        }
    }

    /** The visible widgets, in the Hub's order: the composition's tiles (relevance), else the person's layout. */
    private List<HubWidget> widgets() {
        List<HubWidget> out = new ArrayList<>();
        moreCount = 0;
        hiddenCount = 0;
        mutedBots.clear();
        RelayHub hub = RelayHub.of(account);
        if (hub == null || !hub.store.enabled()) return out;
        long now = System.currentTimeMillis();
        HubComposer.Plan plan = hub.plan();
        if (plan != null) {
            for (HubComposer.Entry e : plan.tiles) {
                HubWidget w = hub.store.widget(e.widget.id);
                if (w != null && !w.muted && !w.expired(now)) out.add(w);
            }
            for (HubComposer.Entry e : plan.more) {
                HubWidget w = hub.store.widget(e.widget.id);
                if (w == null || w.muted || w.expired(now)) continue;
                if (expanded) out.add(w);
                else moreCount++;
            }
            hiddenCount = plan.hidden.size(); // Smart Hub off hides by the rules too (SPEC.md §4, "Smart Hub off")
        } else {
            for (HubLayout.Tile t : hub.store.tiles(now)) out.add(t.widget);
        }
        mutedBots.addAll(hub.store.mutedBots());
        if (!expanded && out.size() > MAX_CARDS) {
            moreCount += out.size() - MAX_CARDS;
            out = new ArrayList<>(out.subList(0, MAX_CARDS));
        }
        return out;
    }

    /** "N more · N hidden for now · N bots muted · Unmute" (the actionable parts in the accent); hidden when none. */
    private void updateFooter() {
        android.text.SpannableStringBuilder t = new android.text.SpannableStringBuilder();
        int accent = Theme.getColor(Theme.key_windowBackgroundWhiteBlueText);
        if (moreCount > 0) span(t, LocaleController.formatString(R.string.RelayHubMore, moreCount), accent);
        if (hiddenCount > 0) span(t, LocaleController.formatPluralString("RelayHubHiddenForNow", hiddenCount), accent);
        if (!mutedBots.isEmpty()) {
            span(t, LocaleController.formatPluralString("RelayHubBotsMuted", mutedBots.size()), 0);
            span(t, LocaleController.getString(R.string.RelayHubUnmute), accent);
        }
        footer.setTextColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
        footer.setText(t);
        footer.setVisibility(t.length() > 0 ? VISIBLE : GONE);
        footer.setContentDescription(t);
    }

    private static void span(android.text.SpannableStringBuilder t, String part, int color) {
        if (t.length() > 0) t.append(" · ");
        int at = t.length();
        t.append(part);
        if (color != 0) t.setSpan(new android.text.style.ForegroundColorSpan(color), at, t.length(), android.text.Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
    }

    /** "N more": every card inline, the band growing in place (it stays open; it collapses when the Hub closes). */
    public void expand() {
        if (expanded) return;
        expanded = true;
        RelayConfig.log("RelayHub", "inline: all cards");
        rebuild();
    }

    /** The Hub closed: back to the first cards ("N more" again). */
    public void collapse() {
        if (!expanded) return;
        expanded = false;
        rebuild();
    }

    public boolean expanded() {
        return expanded;
    }

    /**
     * The footer's tap: only "N more" applies: all the cards inline at once; else a menu: N more (inline), Hidden for
     * Now (the panel's list of them), Unmute <bot>.
     */
    private void footerMenu() {
        final RelayHub hub = RelayHub.of(account);
        if (hub == null || host.getParentActivity() == null) return;
        if (moreCount > 0 && hiddenCount == 0 && mutedBots.isEmpty()) {
            expand();
            return;
        }
        ItemOptions o = ItemOptions.makeOptions(host, footer);
        o.setLongPressSelectionEnabled(false);
        if (moreCount > 0) o.add(R.drawable.relay_hub_stack, LocaleController.formatString(R.string.RelayHubMore, moreCount), this::expand);
        if (hiddenCount > 0) o.add(R.drawable.msg_mute_period, LocaleController.formatPluralString("RelayHubHiddenForNow", hiddenCount), () -> RelayHub.openPanel(host, "inline-hidden"));
        for (final String bot : new ArrayList<>(mutedBots)) {
            o.add(R.drawable.msg_unmute, LocaleController.formatString(R.string.RelayHubUnmuteBot, RelayHubPanel.botDisplayName(account, bot)), () -> {
                RelayConfig.log("RelayHub", "unmute " + bot);
                hub.onLane(() -> {
                    hub.store.mute(bot, false);
                    hub.refreshSoon("unmute");
                });
            });
        }
        o.show();
    }

    /** The cards from the Hub now; the host hears when the height changes. */
    public void rebuild() {
        List<HubWidget> list = RelayConfig.ENABLED ? widgets() : new ArrayList<>();
        while (cards.size() > list.size()) removeView(cards.remove(cards.size() - 1));
        while (cards.size() < list.size()) {
            Card c = new Card(getContext());
            cards.add(c);
            addView(c);
        }
        for (int i = 0; i < list.size(); i++) cards.get(i).bind(list.get(i));
        updateFooter();
        requestLayout();
        invalidate();
        int h = heightDp();
        if (h != lastHeightDp) {
            lastHeightDp = h;
            if (onChanged != null) onChanged.run();
        }
    }

    /** The cards' spans while the band is revealed (by widget id; relay-hub-live.md §6), for {@link #frozenGridDp}. */
    private final java.util.Map<String, String> frozenSpans = new java.util.HashMap<>();
    private double frozenGridDp = -1;
    private boolean revealedNow;

    /** The Hub was revealed (the hint's dot goes, as the panel's open); its live cards that are due run once it settles. */
    public void revealed() {
        revealedNow = true;
        RelayHub hub = RelayHub.of(account);
        if (hub == null || cards.isEmpty()) return;
        // New cards (SPEC.md §4 "Hub composition: new cards") count as seen after about a second on screen.
        removeCallbacks(markSeen);
        postDelayed(markSeen, 1000);
        if (hub.store.rev() > hub.store.seenRev()) {
            hub.store.markSeen();
            RelayHub.notifyChanged(account);
        }
        hub.refreshSoon("inline");
        hub.live.revealed("inline");
    }

    private final Runnable markSeen = this::markShownSeen;

    private void markShownSeen() {
        RelayHub hub = RelayHub.of(account);
        if (!revealedNow || hub == null || !isShown()) return;
        List<HubWidget> shown = new ArrayList<>();
        for (Card c : cards) if (c.widget != null) shown.add(c.widget);
        if (hub.store.layout().markSeen(shown)) RelayHub.notifyChanged(account);
    }

    /** The band is scrolled away: the spans are free again (a live value that changes one takes effect at the next reveal). */
    public void concealed() {
        removeCallbacks(markSeen);
        if (!revealedNow && frozenSpans.isEmpty()) return;
        revealedNow = false;
        boolean had = !frozenSpans.isEmpty();
        frozenSpans.clear();
        if (had) rebuild();
    }

    /** Spans are frozen now (the host calls {@link #concealed} when the band is away). */
    public boolean spansFrozen() {
        return revealedNow || !frozenSpans.isEmpty();
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        boolean widthChanged = width > 0 && width != measuredWidth;
        if (width > 0) measuredWidth = width;
        int inner = width - dp(SIDE_DP) * 2;
        int[][] f = frames(inner);
        for (int i = 0; i < cards.size(); i++) {
            cards.get(i).measure(MeasureSpec.makeMeasureSpec(f[i][2], MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(f[i][3], MeasureSpec.EXACTLY));
        }
        footer.measure(MeasureSpec.makeMeasureSpec(inner, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dp(FOOTER_DP), MeasureSpec.EXACTLY));
        int h = heightDp();
        setMeasuredDimension(width, dp(h));
        if (widthChanged && h != lastHeightDp) {
            // The spans follow the width (a rotation, the first real measure): the host's inset follows the height.
            lastHeightDp = h;
            if (onChanged != null) post(onChanged);
        }
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int inner = getWidth() - dp(SIDE_DP) * 2;
        int[][] f = frames(inner);
        for (int i = 0; i < cards.size(); i++) {
            int x = dp(SIDE_DP) + f[i][0], y = dp(TOP_DP) + f[i][1];
            Card c = cards.get(i);
            c.layout(x, y, x + c.getMeasuredWidth(), y + c.getMeasuredHeight());
        }
        if (footer.getVisibility() == VISIBLE) {
            int rows = rows();
            int y = dp(TOP_DP) + (rows > 0 ? rows * dp(CARD_DP) + (rows - 1) * dp(GAP_DP) + dp(BOTTOM_DP) / 2 : 0);
            footer.layout(dp(SIDE_DP), y, dp(SIDE_DP) + footer.getMeasuredWidth(), y + footer.getMeasuredHeight());
        }
    }

    // MARK: A drag that starts on the Hub moves the list (as from anywhere else on it)

    private final int touchSlop;
    private float downRawX, downRawY;
    /** The finger that went down first: only its movement goes to the list (one pointer, never a second's down/up). */
    private int pointerId = -1;
    private boolean forwarding;
    /** A card's long press happened in this gesture: its menu is up, the rest of the gesture is not a drag. */
    private boolean longPressed;

    /** Hidden (alpha 0, search over it) or clipped away: no touch starts here (as the stories row). */
    @Override
    public boolean dispatchTouchEvent(MotionEvent e) {
        if (e.getActionMasked() == MotionEvent.ACTION_DOWN && (getAlpha() <= 0f || getVisibility() != VISIBLE || e.getY() < clipTop)) return false;
        return super.dispatchTouchEvent(e);
    }

    /** Pointer {@code i}'s raw (screen) position (getRawX(i) from API 29; before it, from the first pointer's offset). */
    private static float[] raw(MotionEvent e, int i) {
        if (android.os.Build.VERSION.SDK_INT >= 29) return new float[]{e.getRawX(i), e.getRawY(i)};
        return new float[]{e.getX(i) + (e.getRawX() - e.getX()), e.getY(i) + (e.getRawY() - e.getY())};
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                pointerId = e.getPointerId(0);
                float[] r = raw(e, 0);
                downRawX = r[0];
                downRawY = r[1];
                forwarding = false;
                longPressed = false;
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (longPressed || forwarding) break;
                int i = e.findPointerIndex(pointerId);
                if (i < 0) break;
                float[] r = raw(e, i);
                float dx = r[0] - downRawX, dy = r[1] - downRawY;
                if (Math.abs(dy) > touchSlop && Math.abs(dy) > Math.abs(dx) && targetView() != null) {
                    forwarding = true;
                    // The list gets the gesture from its start: a down where the finger went down, then this move.
                    forward(e, MotionEvent.ACTION_DOWN, downRawX, downRawY);
                    forward(e, MotionEvent.ACTION_MOVE, r[0], r[1]);
                    return true;
                }
                break;
            }
        }
        return false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!forwarding) return super.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE: {
                int i = e.findPointerIndex(pointerId);
                if (i >= 0) {
                    float[] r = raw(e, i);
                    forward(e, MotionEvent.ACTION_MOVE, r[0], r[1]);
                }
                break;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                // A second finger lifting changes nothing; the tracked one lifting ends the list's gesture.
                int i = e.getActionIndex();
                if (e.getPointerId(i) == pointerId) {
                    float[] r = raw(e, i);
                    forward(e, MotionEvent.ACTION_UP, r[0], r[1]);
                    forwarding = false;
                }
                break;
            }
            case MotionEvent.ACTION_UP: {
                int i = Math.max(0, e.findPointerIndex(pointerId));
                float[] r = raw(e, i);
                forward(e, MotionEvent.ACTION_UP, r[0], r[1]);
                forwarding = false;
                break;
            }
            case MotionEvent.ACTION_CANCEL:
                forward(e, MotionEvent.ACTION_CANCEL, downRawX, downRawY);
                forwarding = false;
                break;
            default:
                break; // a second finger's down: not the list's
        }
        return true;
    }

    private View targetView() {
        try {
            return dragTarget != null ? dragTarget.call() : null;
        } catch (Exception ex) {
            return null;
        }
    }

    /** One single-pointer event to the list at a screen position. */
    private void forward(MotionEvent e, int action, float rawX, float rawY) {
        View t = targetView();
        if (t == null) return;
        int[] loc = new int[2];
        t.getLocationOnScreen(loc);
        MotionEvent m = MotionEvent.obtain(e.getDownTime(), e.getEventTime(), action, rawX - loc[0], rawY - loc[1], e.getMetaState());
        t.dispatchTouchEvent(m);
        m.recycle();
    }

    @Override
    protected void dispatchDraw(@NonNull Canvas canvas) {
        if (clipTop >= getHeight()) return;
        canvas.save();
        canvas.clipRect(0, clipTop, getWidth(), getHeight());
        super.dispatchDraw(canvas);
        canvas.restore();
    }

    // MARK: A card

    /** One widget: the Hub's one card ({@link RelayHubCardPainter}). */
    final class Card extends View {
        final RelayHubCardPainter painter = new RelayHubCardPainter();
        private String fitSpan = org.relaychat.agent.hub.HubCardGrid.HALF;
        HubWidget widget;
        String title = "", line = "";

        Card(Context c) {
            super(c);
            // Telegram's list press feedback (QA 2026-12-14, iOS H9: the cards did not react to a touch).
            setForeground(Theme.createRadSelectorDrawable(Theme.getColor(Theme.key_listSelector), RelayHubCardPainter.RADIUS_DP, RelayHubCardPainter.RADIUS_DP));
            setOnClickListener(v -> tapped());
            setOnLongClickListener(v -> {
                longPressed = true; // the rest of this gesture is not a drag of the list
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                menu();
                return true;
            });
        }

        void bind(HubWidget w) {
            widget = w;
            RelayHub hub = RelayHub.of(account);
            painter.bind(w, hub != null && w.live != null ? hub.store.liveState(w.id) : null);
            title = painter.title;
            line = painter.line;
            setContentDescription(painter.description(w));
            invalidate();
        }

        String spanFor(double gridDp) {
            fitSpan = painter.span(gridDp);
            return fitSpan;
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            painter.draw(canvas, getWidth(), getHeight());
        }

        private void tapped() {
            if (widget == null) return;
            RelayHub hub = RelayHub.of(account);
            if (hub != null && widget.live != null && hub.live.needsPerson(widget.id)) {
                // A needs-you card: the person's run (Relay shows the page with its bar; the card updates after Done).
                RelayConfig.log("RelayHub", "inline tap " + widget.id + ": the person's run");
                hub.live.personRun(widget);
                return;
            }
            RelayConfig.log("RelayHub", "inline tap " + widget.id);
            RelayHubPanel.openWidgetLink(host, account, widget, 0);
        }

        private void menu() {
            if (widget != null) cardMenu(host, account, this, widget, title, null, null, null);
        }
    }

    /** The panel's bookkeeping of a card menu (the menu shown, its rows by kind, for close/detach and the debug remote). */
    interface MenuHost {
        /** A menu (or a submenu) begins: its rows follow. */
        void start(ItemOptions o);

        void row(ItemOptions o, String kind);

        /** It is about to show. */
        void opened(ItemOptions o);
    }

    /**
     * The card menu, the same for the inline band and the panel (one presentation): the title (and, with the Smart
     * Hub, why it is shown), Always Show (Smart Hub) / Move to Top, Open Chat, Hide for Now ▸ and Show Less (Smart
     * Hub), Mute <bot>, Smart Hub ✓, Remove. {@code beforeChange}: run before an action that changes the Hub (the panel
     * adopts the next composition), or null; {@code beforeLeave}: run before Open Chat leaves the screen (the panel
     * closes first), or null; {@code menuHost}: the panel's bookkeeping, or null.
     */
    static void cardMenu(final BaseFragment host, final int account, final View anchor, final HubWidget w, String title, final Runnable beforeChange,
                         final Runnable beforeLeave, final MenuHost menuHost) {
        final RelayHub hub = RelayHub.of(account);
        final Runnable before = beforeChange != null ? beforeChange : () -> { };
        if (w == null || hub == null || host == null || host.getParentActivity() == null) return;
        ItemOptions o = ItemOptions.makeOptions(host, anchor);
        o.setLongPressSelectionEnabled(false);
        if (menuHost != null) menuHost.start(o);
        final boolean smart = hub.relevanceAccount() != null && hub.store.layout().smart();
        HubComposer.Entry entry = null;
        HubComposer.Plan plan = smart ? hub.plan() : null;
        if (plan != null) for (HubComposer.Entry e : plan.tiles) if (e.widget.id.equals(w.id)) entry = e;
        // The card names no bot (owner 2026-12-07): its menu does.
        String name = title + "\n" + LocaleController.formatString(R.string.RelayHubFrom, w.botName());
        if (entry != null && entry.reason != null && !entry.reason.isEmpty()) {
            name += "\n" + LocaleController.formatString(R.string.RelayHubShownBecause, entry.reason);
        }
        o.addText(name, 13);
        if (smart) {
            final boolean was = entry != null && entry.pinned();
            o.add(R.drawable.msg_pin, LocaleController.getString(was ? R.string.RelayHubStopAlwaysShowing : R.string.RelayHubAlwaysShow),
                    () -> {
                        before.run();
                        hub.personChoice(w, was ? "unpin" : "pin", 0);
                    });
            row(menuHost, o, was ? "unpin" : "pin");
        } else {
            o.add(R.drawable.relay_menu_move_top, LocaleController.getString(R.string.RelayHubMoveToTop), () -> {
                before.run();
                hub.store.layout().moveToTop(w.id);
                RelayConfig.log("RelayHub", "move to top " + w.id);
                hub.composeSoon("move"); // the composition reads the person's order (Smart Hub off too)
                RelayHub.notifyChanged(account);
            });
            row(menuHost, o, "move");
        }
        o.add(R.drawable.msg_discussion, LocaleController.formatString(R.string.RelayHubOpenChat, w.botName()), () -> {
            if (beforeLeave != null) beforeLeave.run();
            RelayHubPanel.openWidgetChat(account, w.bot, beforeLeave != null ? 200 : 0);
        });
        row(menuHost, o, "chat");
        if (smart) {
            // The person's relevance controls (relevance design §5.2): a snooze, and the negative signal.
            o.add(R.drawable.msg_mute_period, LocaleController.getString(R.string.RelayHubHideForNow),
                    () -> AndroidUtilities.runOnUIThread(() -> hideForNowMenu(host, account, anchor, w, before, menuHost), 200));
            View chevron = o.getLastView();
            if (chevron instanceof org.telegram.ui.ActionBar.ActionBarMenuSubItem) {
                ((org.telegram.ui.ActionBar.ActionBarMenuSubItem) chevron).setRightIcon(R.drawable.msg_arrowright);
            }
            row(menuHost, o, "snooze");
            o.add(R.drawable.relay_menu_show_less, LocaleController.getString(R.string.RelayHubShowLess), () -> {
                before.run();
                hub.personChoice(w, "less", 0);
            });
            row(menuHost, o, "less");
        }
        o.add(R.drawable.msg_mute, LocaleController.formatString(R.string.RelayHubMute, w.botName()), () -> {
            RelayConfig.log("RelayHub", "mute " + w.bot);
            hub.onLane(() -> hub.store.mute(w.bot, true));
        });
        row(menuHost, o, "mute");
        if (hub.relevanceAccount() != null) {
            // The Smart Hub switch (owner 2026-12-07: out of the Hub itself, into its menu).
            final boolean on = hub.store.layout().smart();
            o.addChecked(on, LocaleController.getString(R.string.RelayHubSmart), () -> {
                before.run();
                hub.store.layout().setSmart(!on);
                RelayConfig.log("RelayHub", "smart " + !on);
                hub.composeSoon("smart");
            });
            row(menuHost, o, "smart");
        }
        o.addGap();
        o.add(R.drawable.msg_delete, LocaleController.getString(R.string.RelayHubRemove), true, () -> {
            RelayConfig.log("RelayHub", "remove " + w.id);
            hub.onLane(() -> hub.store.remove(w.id));
        });
        row(menuHost, o, "remove");
        if (menuHost != null) menuHost.opened(o);
        o.show();
    }

    private static void row(MenuHost menuHost, ItemOptions o, String kind) {
        if (menuHost != null) menuHost.row(o, kind);
    }

    /** Hide for Now ▸ 1 Hour / Until Tomorrow / A Week (a snooze, synced; relevance §5.2). */
    private static void hideForNowMenu(BaseFragment host, int account, View anchor, final HubWidget w, final Runnable before, MenuHost menuHost) {
        final RelayHub hub = RelayHub.of(account);
        if (hub == null || host.getParentActivity() == null || !anchor.isAttachedToWindow()) return;
        ItemOptions o = ItemOptions.makeOptions(host, anchor);
        o.setLongPressSelectionEnabled(false);
        if (menuHost != null) menuHost.start(o);
        o.add(LocaleController.getString(R.string.RelayHubHideHour), () -> {
            before.run();
            hub.personChoice(w, "snooze", 3_600_000L);
        });
        row(menuHost, o, "snooze-hour");
        o.add(LocaleController.getString(R.string.RelayHubHideTomorrow), () -> {
            before.run();
            hub.personChoice(w, "snooze-tomorrow", 0);
        });
        row(menuHost, o, "snooze-tomorrow");
        o.add(LocaleController.getString(R.string.RelayHubHideWeek), () -> {
            before.run();
            hub.personChoice(w, "snooze", 7L * 86_400_000L);
        });
        row(menuHost, o, "snooze-week");
        if (menuHost != null) menuHost.opened(o);
        o.show();
    }

    // MARK: Debug

    /** A card's tap (debug remote): its link, or a needs-you card's person's run; false when no card has the id. */
    public boolean debugTap(String id) {
        for (Card c : cards) {
            if (c.widget != null && c.widget.id.equals(id)) {
                c.performClick();
                return true;
            }
        }
        return false;
    }

    /** A card's long press (debug remote); false when no card has the id. */
    public boolean debugLongPress(String id) {
        for (Card c : cards) {
            if (c.widget != null && c.widget.id.equals(id)) {
                c.performLongClick();
                return true;
            }
        }
        return false;
    }

    public JsonObject debugState() {
        JsonObject o = new JsonObject();
        o.addProperty("cards", cards.size());
        o.addProperty("expanded", expanded);
        o.addProperty("spansFrozen", spansFrozen());
        o.addProperty("heightDp", heightDp());
        o.addProperty("gridDp", gridWidth() / AndroidUtilities.density);
        o.addProperty("shown", getVisibility() == VISIBLE && isAttachedToWindow());
        o.addProperty("clipTop", clipTop);
        o.addProperty("footer", footer.getVisibility() == VISIBLE ? footer.getText().toString() : "");
        if (footer.getVisibility() == VISIBLE) {
            int[] fl = new int[2];
            footer.getLocationOnScreen(fl);
            JsonObject fr = new JsonObject();
            fr.addProperty("x", fl[0]);
            fr.addProperty("y", fl[1]);
            fr.addProperty("w", footer.getWidth());
            fr.addProperty("h", footer.getHeight());
            fr.addProperty("cx", fl[0] + footer.getWidth() / 2);
            fr.addProperty("cy", fl[1] + footer.getHeight() / 2);
            o.add("footerRect", fr);
        }
        int[] loc = new int[2];
        getLocationOnScreen(loc);
        o.addProperty("y", loc[1]);
        JsonArray list = new JsonArray();
        for (Card c : cards) {
            if (c.widget == null) continue;
            JsonObject j = new JsonObject();
            j.addProperty("id", c.widget.id);
            j.addProperty("title", c.title);
            j.addProperty("line", c.line);
            j.addProperty("span", c.fitSpan);
            j.addProperty("layout", c.painter.span);
            j.addProperty("visual", c.painter.visualKind());
            String stamp = c.painter.stamp(System.currentTimeMillis());
            if (stamp != null) j.addProperty("stamp", stamp);
            if (c.painter.needs != null) j.addProperty("needs", c.painter.needs);
            j.addProperty("widthDp", Math.round(c.getWidth() / AndroidUtilities.density));
            int[] cl = new int[2];
            c.getLocationOnScreen(cl);
            JsonObject r = new JsonObject();
            r.addProperty("x", cl[0]);
            r.addProperty("y", cl[1]);
            r.addProperty("w", c.getWidth());
            r.addProperty("h", c.getHeight());
            r.addProperty("cx", cl[0] + c.getWidth() / 2);
            r.addProperty("cy", cl[1] + c.getHeight() / 2);
            j.add("rect", r);
            list.add(j);
        }
        o.add("cardList", list);
        return o;
    }
}
