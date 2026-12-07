package org.telegram.relay.agent;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.View;
import android.view.ViewGroup;

import com.google.gson.JsonObject;

import org.relaychat.agent.android.apps.AppMorph;
import org.relaychat.agent.apps.GridItem;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;

import java.lang.ref.WeakReference;

/**
 * An app expanded as a card over a chat (docs relay-nav-activity-hub.md §4.2: the Apps pill's card open mode): the
 * same {@link RelayAppCard} the Apps tab hosts, with the chat as its {@link RelayAppCard.Owner}: the card grows from
 * the pill, rests on the bottom (over the composer, above the navigation bar; the keyboard is dismissed first) and
 * collapses into the pill; ⤢ (or a swipe up) pushes the app's screen as from the tab. If that app's card is up in the
 * Apps tab, that one collapses first. One chat card at a time. Main thread.
 */
public final class RelayChatAppCard implements RelayAppCard.Owner {
    private static RelayChatAppCard current;

    private final WeakReference<ChatActivity> chat;
    private final WeakReference<View> pill;
    private final int account;
    RelayAppCard card;
    private final Handler main = new Handler(Looper.getMainLooper());

    private RelayChatAppCard(ChatActivity chat, View pill) {
        this.chat = new WeakReference<>(chat);
        this.pill = new WeakReference<>(pill);
        this.account = chat.getCurrentAccount();
    }

    /** Opens {@code app} (at {@code path}; {@code widget}: the peek it came from) as a card over the chat. False: not possible. */
    static boolean open(ChatActivity chat, RelayApps apps, String app, String widget, String path, View source) {
        if (chat == null || apps == null || chat.getFragmentView() == null || !(chat.getFragmentView() instanceof ViewGroup)) return false;
        if (!apps.sync.hasPage(app) || apps.sync.app(app) == null) return false;
        if (current != null && current.card != null && current.card.isOpen()) {
            if (current.chat.get() == chat && current.card.appId.equals(app)) return true;
            current.card.collapseNow();
        }
        // The app's card in the Apps tab goes first (one view of the app).
        if (apps.card != null && apps.card.isOpen()) apps.card.collapseNow();
        if (chat.getChatActivityEnterView() != null) chat.getChatActivityEnterView().closeKeyboard();
        AndroidUtilities.hideKeyboard(chat.getFragmentView());
        final RelayChatAppCard owner = new RelayChatAppCard(chat, source);
        GridItem item = widget != null ? GridItem.widget(app, widget, org.relaychat.agent.apps.AppManifest.Size.S) : GridItem.app(app);
        AppMorph.Source from = owner.tileSource(item, false);
        if (from == null) {
            int w = chat.getFragmentView().getWidth();
            int h = chat.getFragmentView().getHeight();
            from = new AppMorph.Source(new RectF(w / 2f - AndroidUtilities.dp(40), h - AndroidUtilities.dp(80), w / 2f + AndroidUtilities.dp(40), h - AndroidUtilities.dp(40)), null, AndroidUtilities.dp(16));
        }
        current = owner;
        final AppMorph.Source start = from;
        final RelayAppCard c = new RelayAppCard(owner, apps, item, path, start);
        owner.card = c;
        // After the keyboard has gone (the card's rest rect is measured on the chat's size without it).
        chat.getFragmentView().postDelayed(() -> {
            ChatActivity ch = owner.chat.get();
            if (current != owner || ch == null || ch.getParentLayout() == null || ch.getFragmentView() == null || !ch.getFragmentView().isAttachedToWindow()) {
                if (current == owner) current = null;
                return;
            }
            c.start((ViewGroup) ch.getFragmentView());
        }, chat.getChatActivityEnterView() != null && chat.getChatActivityEnterView().isKeyboardVisible() ? 220 : 0);
        return true;
    }

    /** Back in a chat with a card up collapses it (ChatActivity.onBackPressed). */
    public static boolean onBack(BaseFragment fragment, boolean invoked) {
        RelayChatAppCard o = current;
        if (o == null || o.chat.get() != fragment || o.card == null || !o.card.isOpen()) return false;
        if (invoked) o.card.collapse();
        return true;
    }

    /** The chat is going away: its card goes at once. */
    public static void chatDestroyed(BaseFragment fragment) {
        RelayChatAppCard o = current;
        if (o == null || o.chat.get() != fragment) return;
        if (o.card != null && o.card.view() != null) o.card.collapseNow();
        else current = null; // not started yet (the keyboard's delay): it never starts
    }

    /** The account's chat card when it is what the person sees (the chat is the top fragment). */
    static RelayAppCard topCard(int account) {
        RelayChatAppCard o = current;
        if (o == null || o.account != account || o.card == null || !o.card.isOpen()) return null;
        return LaunchActivity.getSafeLastFragment() == o.chat.get() ? o.card : null;
    }

    static RelayAppCard currentCard() {
        RelayChatAppCard o = current;
        return o != null ? o.card : null;
    }

    /** Debug remote: the chat card's state. */
    static JsonObject debugState() {
        JsonObject o = new JsonObject();
        RelayChatAppCard c = current;
        o.addProperty("up", c != null && c.card != null && c.card.isOpen());
        if (c != null && c.card != null) o.add("card", c.card.debugState());
        return o;
    }

    // MARK: RelayAppCard.Owner

    @Override
    public BaseFragment fragment() {
        return chat.get();
    }

    @Override
    public AppMorph.Source tileSource(GridItem item, boolean landing) {
        View v = pill.get();
        if (v == null || !v.isAttachedToWindow() || v.getVisibility() != View.VISIBLE || v.getWidth() == 0) return null;
        int[] loc = new int[2];
        v.getLocationInWindow(loc);
        return new AppMorph.Source(new RectF(loc[0], loc[1], loc[0] + v.getWidth(), loc[1] + v.getHeight()), null, v.getHeight() / 2f);
    }

    @Override
    public void setMorphHidden(GridItem item, boolean hidden) {
        View v = pill.get();
        if (v != null) v.setAlpha(hidden ? 0f : 1f);
    }

    @Override
    public int[] cardBars() {
        ChatActivity c = chat.get();
        int top = AndroidUtilities.statusBarHeight + ActionBar.getCurrentActionBarHeight();
        int bottom = 0;
        if (c != null && c.getFragmentView() != null && c.getFragmentView().getRootWindowInsets() != null && Build.VERSION.SDK_INT >= 23) {
            bottom = c.getFragmentView().getRootWindowInsets().getSystemWindowInsetBottom();
        }
        return new int[]{top, bottom};
    }

    @Override
    public void captureRect(RectF r, RelayAppsTab.PictureCallback then) {
        ChatActivity c = chat.get();
        final Rect rect = new Rect(Math.round(r.left), Math.round(r.top), Math.round(r.right), Math.round(r.bottom));
        if (c == null || c.getParentActivity() == null || Build.VERSION.SDK_INT < 26 || rect.width() <= 0 || rect.height() <= 0) {
            then.done(null);
            return;
        }
        final Bitmap bitmap = Bitmap.createBitmap(rect.width(), rect.height(), Bitmap.Config.ARGB_8888);
        try {
            PixelCopy.request(c.getParentActivity().getWindow(), rect, bitmap, result -> then.done(result == PixelCopy.SUCCESS ? bitmap : null), main);
        } catch (RuntimeException e) {
            then.done(null);
        }
    }

    @Override
    public boolean hostShown() {
        ChatActivity c = chat.get();
        return c != null && c.getFragmentView() != null && c.getFragmentView().isAttachedToWindow();
    }

    /** The last chat owner whose card went (kept: a full-screen app's way back still lands on its pill). */
    private static RelayChatAppCard lastGone;

    @Override
    public void cardGone(RelayAppCard c) {
        View v = pill.get();
        if (v != null) v.setAlpha(1f);
        if (current == this) current = null;
        lastGone = this; // holds the chat and the pill only weakly
    }
}
