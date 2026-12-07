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
import android.view.View;
import android.view.ViewGroup;

import androidx.annotation.NonNull;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.hub.HubComposer;
import org.relaychat.agent.hub.HubLayout;
import org.relaychat.agent.hub.HubTemplate;
import org.relaychat.agent.hub.HubWidget;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.relay.RelayConfig;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.ItemOptions;

import java.util.ArrayList;
import java.util.List;

/**
 * The Hub inline in the chat list (owner 2026-12-07, the chosen mock, option 6 "Pull-down hub"): a header above the
 * search field and the folder tabs, revealed by pulling the list down and part of the list's own scroll (the chat
 * list's stories header mechanics: it tracks the finger 1:1 and snaps open or closed), never an overlay. Compact
 * two-column cards (the bot's avatar, the widget's title, one line of value: {@link HubTemplate#compactLine()}), rows
 * only as tall as they need; an odd last card spans the width. Long press: Always Show / Move to Top, Open Chat,
 * Mute, Smart Hub, Remove. Empty: no cards, and the host keeps the stock pull ({@link #hasCards()}). Main thread.
 */
@SuppressLint("ViewConstructor")
public class RelayHubInline extends ViewGroup implements RelayHub.Listener {
    /** At most this many cards (four rows); the rest stays in the panel's list. */
    public static final int MAX_CARDS = 8;
    private static final int CARD_DP = 56, GAP_DP = 8, SIDE_DP = 12, TOP_DP = 6, BOTTOM_DP = 10;

    private final BaseFragment host;
    private final int account;
    private final List<Card> cards = new ArrayList<>();
    private Runnable onChanged;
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
    }

    /** Called when the cards (and so the height) change. */
    public void setOnChanged(Runnable r) {
        onChanged = r;
    }

    public boolean hasCards() {
        return !cards.isEmpty();
    }

    /** The header's height in dp (0 without cards): the host's stories height while the Hub is inline. */
    public int heightDp() {
        if (cards.isEmpty()) return 0;
        int rows = rows();
        return TOP_DP + rows * CARD_DP + (rows - 1) * GAP_DP + BOTTOM_DP;
    }

    private int rows() {
        return (cards.size() + 1) / 2;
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
        if (account == this.account) rebuild();
    }

    /** The visible widgets, in the Hub's order: the composition's tiles (relevance), else the person's layout. */
    private List<HubWidget> widgets() {
        List<HubWidget> out = new ArrayList<>();
        RelayHub hub = RelayHub.of(account);
        if (hub == null || !hub.store.enabled()) return out;
        long now = System.currentTimeMillis();
        HubComposer.Plan plan = hub.plan();
        if (plan != null) {
            for (HubComposer.Entry e : plan.tiles) {
                HubWidget w = hub.store.widget(e.widget.id);
                if (w != null && !w.muted && !w.expired(now)) out.add(w);
            }
        } else {
            for (HubLayout.Tile t : hub.store.tiles(now)) out.add(t.widget);
        }
        return out.size() > MAX_CARDS ? new ArrayList<>(out.subList(0, MAX_CARDS)) : out;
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
        requestLayout();
        invalidate();
        int h = heightDp();
        if (h != lastHeightDp) {
            lastHeightDp = h;
            if (onChanged != null) onChanged.run();
        }
    }

    /** The Hub was revealed (the hint's dot goes, as the panel's open). */
    public void revealed() {
        RelayHub hub = RelayHub.of(account);
        if (hub == null || cards.isEmpty()) return;
        if (hub.store.rev() > hub.store.seenRev()) {
            hub.store.markSeen();
            RelayHub.notifyChanged(account);
        }
        hub.refreshSoon("inline");
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int width = MeasureSpec.getSize(widthMeasureSpec);
        int inner = width - dp(SIDE_DP) * 2;
        int half = (inner - dp(GAP_DP)) / 2;
        for (int i = 0; i < cards.size(); i++) {
            boolean full = i == cards.size() - 1 && cards.size() % 2 == 1;
            cards.get(i).measure(MeasureSpec.makeMeasureSpec(full ? inner : half, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(dp(CARD_DP), MeasureSpec.EXACTLY));
        }
        setMeasuredDimension(width, dp(heightDp()));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int inner = getWidth() - dp(SIDE_DP) * 2;
        int half = (inner - dp(GAP_DP)) / 2;
        for (int i = 0; i < cards.size(); i++) {
            int row = i / 2, col = i % 2;
            int x = dp(SIDE_DP) + col * (half + dp(GAP_DP));
            int y = dp(TOP_DP) + row * (dp(CARD_DP) + dp(GAP_DP));
            Card c = cards.get(i);
            c.layout(x, y, x + c.getMeasuredWidth(), y + c.getMeasuredHeight());
        }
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

    /** One widget: the bot's avatar, the title, one line of value. */
    final class Card extends View {
        private final ImageReceiver avatar = new ImageReceiver(this);
        private final AvatarDrawable avatarDrawable = new AvatarDrawable();
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint titlePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint valuePaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        HubWidget widget;
        String title = "", line = "";

        Card(Context c) {
            super(c);
            avatar.setRoundRadius(dp(9));
            titlePaint.setTextSize(dp(12));
            valuePaint.setTextSize(dp(15));
            valuePaint.setTypeface(AndroidUtilities.bold());
            setOnClickListener(v -> tapped());
            setOnLongClickListener(v -> {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                menu();
                return true;
            });
        }

        void bind(HubWidget w) {
            widget = w;
            HubTemplate t = HubTemplate.of(w);
            title = t.title != null && !t.title.isEmpty() ? t.title : (w.title != null && !w.title.isEmpty() ? w.title : w.slug);
            line = t.compactLine();
            long tl = RelayHub.botTlId(account, w.bot);
            TLRPC.User user = tl != 0 ? MessagesController.getInstance(account).getUser(tl) : null;
            if (user != null) {
                avatarDrawable.setInfo(account, user);
                avatar.setForUserOrChat(user, avatarDrawable);
            } else {
                avatarDrawable.setInfo(0, w.botName(), null);
                avatar.setImageBitmap(avatarDrawable);
            }
            setContentDescription(title + (line.isEmpty() ? "" : ", " + line) + ", " + w.botName());
            invalidate();
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            avatar.onAttachedToWindow();
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            avatar.onDetachedFromWindow();
        }

        @Override
        protected void onDraw(@NonNull Canvas canvas) {
            fill.setColor(Theme.getColor(Theme.isCurrentThemeDark() ? Theme.key_windowBackgroundWhite : Theme.key_windowBackgroundGray));
            if (Theme.isCurrentThemeDark()) fill.setColor(androidx.core.graphics.ColorUtils.blendARGB(fill.getColor(), 0xFFFFFFFF, 0.08f));
            rect.set(0, 0, getWidth(), getHeight());
            canvas.drawRoundRect(rect, dp(14), dp(14), fill);
            int size = dp(32), pad = dp(12);
            int top = (getHeight() - size) / 2;
            avatar.setImageCoords(pad, top, size, size);
            avatar.draw(canvas);
            float x = pad + size + dp(10);
            float avail = getWidth() - x - pad;
            titlePaint.setColor(Theme.getColor(Theme.key_windowBackgroundWhiteGrayText));
            valuePaint.setColor(Theme.getColor(Theme.key_windowBackgroundWhiteBlackText));
            boolean twoLines = !line.isEmpty();
            CharSequence t = TextUtils.ellipsize(title, twoLines ? titlePaint : valuePaint, avail, TextUtils.TruncateAt.END);
            if (twoLines) {
                CharSequence v = TextUtils.ellipsize(line, valuePaint, avail, TextUtils.TruncateAt.END);
                canvas.drawText(t, 0, t.length(), x, getHeight() / 2f - dp(3), titlePaint);
                canvas.drawText(v, 0, v.length(), x, getHeight() / 2f + dp(14), valuePaint);
            } else {
                Paint.FontMetrics fm = valuePaint.getFontMetrics();
                canvas.drawText(t, 0, t.length(), x, getHeight() / 2f - (fm.ascent + fm.descent) / 2f, valuePaint);
            }
        }

        private void tapped() {
            if (widget == null) return;
            RelayConfig.log("RelayHub", "inline tap " + widget.id);
            RelayHubPanel.openWidgetLink(host, account, widget, 0);
        }

        /** Always Show (Smart Hub) / Move to Top, Open Chat, Mute <bot>, Smart Hub ✓, Remove. */
        private void menu() {
            final HubWidget w = widget;
            final RelayHub hub = RelayHub.of(account);
            if (w == null || hub == null || host.getParentActivity() == null) return;
            ItemOptions o = ItemOptions.makeOptions(host, this);
            o.setLongPressSelectionEnabled(false);
            o.addText(title + " · " + w.botName(), 13);
            final boolean smart = hub.relevanceAccount() != null && hub.store.layout().smart();
            if (smart) {
                HubComposer.Plan plan = hub.plan();
                boolean pinned = false;
                if (plan != null) for (HubComposer.Entry e : plan.tiles) if (e.widget.id.equals(w.id)) pinned = e.pinned();
                final boolean was = pinned;
                o.add(R.drawable.msg_pin, LocaleController.getString(was ? R.string.RelayHubStopAlwaysShowing : R.string.RelayHubAlwaysShow),
                        () -> hub.personChoice(w, was ? "unpin" : "pin", 0));
            } else {
                o.add(R.drawable.relay_menu_move_top, LocaleController.getString(R.string.RelayHubMoveToTop), () -> {
                    hub.store.layout().moveToTop(w.id);
                    RelayHub.notifyChanged(account);
                });
            }
            o.add(R.drawable.msg_discussion, LocaleController.formatString(R.string.RelayHubOpenChat, w.botName()),
                    () -> RelayHubPanel.openWidgetChat(account, w.bot, 0));
            o.add(R.drawable.msg_mute, LocaleController.formatString(R.string.RelayHubMute, w.botName()), () -> {
                RelayConfig.log("RelayHub", "mute " + w.bot);
                hub.onLane(() -> hub.store.mute(w.bot, true));
            });
            if (hub.relevanceAccount() != null) {
                // The Smart Hub switch (owner 2026-12-07: out of the Hub itself, into its menu).
                final boolean on = hub.store.layout().smart();
                o.addChecked(on, LocaleController.getString(R.string.RelayHubSmart), () -> {
                    hub.store.layout().setSmart(!on);
                    RelayConfig.log("RelayHub", "smart " + !on);
                    hub.composeSoon("smart");
                });
            }
            o.addGap();
            o.add(R.drawable.msg_delete, LocaleController.getString(R.string.RelayHubRemove), true, () -> {
                RelayConfig.log("RelayHub", "remove " + w.id);
                hub.onLane(() -> hub.store.remove(w.id));
            });
            o.show();
        }
    }

    // MARK: Debug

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
        o.addProperty("heightDp", heightDp());
        o.addProperty("shown", getVisibility() == VISIBLE && isAttachedToWindow());
        o.addProperty("clipTop", clipTop);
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
