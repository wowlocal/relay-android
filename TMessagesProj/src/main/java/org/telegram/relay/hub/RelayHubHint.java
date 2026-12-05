package org.telegram.relay.hub;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;

import androidx.annotation.NonNull;

import org.telegram.messenger.ImageReceiver;
import org.telegram.messenger.MessagesController;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.AvatarDrawable;

import java.util.ArrayList;
import java.util.List;

/**
 * The chat list's Hub hint (docs relay-nav-activity-hub.md §5.1): up to three stacked bot avatars left of the title
 * (the bots of the visible Hub widgets, newest change first) and a dot when a widget changed since the Hub was last
 * opened (the person's {@code rev} &gt; the seen one). A tap opens the panel. Hidden without widgets or without the
 * server's {@code hub} feature; the title moves right by the hint's width while it shows.
 */
@SuppressLint("ViewConstructor")
public class RelayHubHint extends View implements RelayHub.Listener {
    private static final int AVATAR_DP = 22;
    private static final int STEP_DP = 14;

    private final BaseFragment fragment;
    private final ActionBar actionBar;
    private final List<ImageReceiver> avatars = new ArrayList<>();
    private final List<AvatarDrawable> drawables = new ArrayList<>();
    private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int count;
    private boolean unseen;
    private List<String> shownBots = new ArrayList<>();

    private RelayHubHint(Context context, BaseFragment fragment, ActionBar actionBar) {
        super(context);
        this.fragment = fragment;
        this.actionBar = actionBar;
        for (int i = 0; i < 3; i++) {
            ImageReceiver r = new ImageReceiver(this);
            r.setRoundRadius(dp(AVATAR_DP / 2f));
            avatars.add(r);
            drawables.add(new AvatarDrawable());
        }
        setOnClickListener(v -> RelayHub.openPanel(fragment, "hint"));
        setVisibility(GONE);
    }

    /** Adds the hint to the chat list's action bar (Relay, the main chat list only). */
    public static RelayHubHint install(BaseFragment fragment, ActionBar actionBar) {
        RelayHubHint hint = new RelayHubHint(actionBar.getContext(), fragment, actionBar);
        actionBar.addView(hint, new FrameLayout.LayoutParams(dp(AVATAR_DP + STEP_DP * 2 + 14), ActionBar.getCurrentActionBarHeight(), Gravity.LEFT | Gravity.BOTTOM));
        hint.update();
        return hint;
    }

    public List<String> shownBots() {
        return shownBots;
    }

    public boolean unseen() {
        return unseen;
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        RelayHub.addListener(this);
        for (ImageReceiver r : avatars) r.onAttachedToWindow();
        update();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        RelayHub.removeListener(this);
        for (ImageReceiver r : avatars) r.onDetachedFromWindow();
    }

    @Override
    public void hubChanged(int account) {
        if (account == fragment.getCurrentAccount()) update();
    }

    void update() {
        int account = fragment.getCurrentAccount();
        boolean show = RelayHub.available(account) && !actionBar.isActionModeShowed() && !actionBar.isSearchFieldVisible();
        List<String> bots = show ? RelayHub.hintBots(account) : new ArrayList<>();
        shownBots = bots;
        count = Math.min(3, bots.size());
        unseen = show && RelayHub.hasUnseen(account);
        for (int i = 0; i < count; i++) {
            long tl = RelayHub.botTlId(account, bots.get(i));
            TLRPC.User user = tl != 0 ? MessagesController.getInstance(account).getUser(tl) : null;
            AvatarDrawable d = drawables.get(i);
            if (user != null) {
                d.setInfo(account, user);
                avatars.get(i).setForUserOrChat(user, d);
            } else {
                d.setInfo(tl, "Bot", "");
                avatars.get(i).setImageBitmap(d);
            }
        }
        boolean visible = show && count > 0;
        setVisibility(visible ? VISIBLE : GONE);
        setContentDescription(visible ? "Hub, " + count + (count == 1 ? " bot" : " bots") + (unseen ? ", new" : "") : null);
        requestLayout();
        invalidate();
        placeTitle();
    }

    private int width() {
        return count > 0 ? dp(AVATAR_DP + STEP_DP * (count - 1) + 10) : 0;
    }

    /** The hint sits where the title starts; the title moves right by the hint's width. */
    private void placeTitle() {
        View title = actionBar.getTitleTextView();
        if (title == null) return;
        int w = getVisibility() == VISIBLE ? width() : 0;
        title.setTranslationX(w);
        setTranslationX(title.getLeft());
    }

    @Override
    protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
        super.onLayout(changed, left, top, right, bottom);
        placeTitle();
    }

    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        int s = dp(AVATAR_DP);
        float cy = getHeight() / 2f;
        ring.setColor(Theme.getColor(Theme.key_actionBarDefault));
        for (int i = count - 1; i >= 0; i--) {
            float x = dp(STEP_DP) * i;
            canvas.drawCircle(x + s / 2f, cy, s / 2f + dp(1.5f), ring);
            ImageReceiver r = avatars.get(i);
            r.setImageCoords(x, cy - s / 2f, s, s);
            r.draw(canvas);
        }
        if (unseen && count > 0) {
            dot.setColor(Theme.getColor(Theme.key_chats_unreadCounter));
            float x = dp(STEP_DP) * (count - 1) + s;
            canvas.drawCircle(x - dp(2), cy - s / 2f + dp(3), dp(4), ring);
            canvas.drawCircle(x - dp(2), cy - s / 2f + dp(3), dp(3), dot);
        }
    }
}
