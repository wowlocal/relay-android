package org.telegram.relay.agent;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.FrameLayout;

import org.relaychat.agent.control.AgentChats;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.R;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.Components.AvatarDrawable;
import org.telegram.ui.Components.BackupImageView;
import org.telegram.ui.Components.LayoutHelper;

/**
 * The round agent button left of the main tab bar (docs/relay-agent-control.md, "(c)", option A's root entry; iOS
 * {@code RelayTabBarLeadingAccessory}): the person's agent's avatar in a 56 dp glass circle, mirroring the Apps circle on
 * the right ({@code RelayNavBar} lays the three out as one group). A tap opens the agent's sheet over the current
 * screen. rc-4 (one agent entry at a time, the owner: «кнопка в таббаре с агентом дублирует функцию floating
 * кнопки»): shown only while the floating otter is off; then it is the way to the sheet, and a touch and hold brings
 * the otter back (and the button goes). The otter's menu has «Сказать голосом». Hidden while the person has no bot DM. The glass background is set by {@code MainTabsActivity} (the bar's glass factory).
 */
@SuppressLint("ViewConstructor")
public class RelayAgentButton extends FrameLayout implements NotificationCenter.NotificationCenterDelegate {
    private final int account;
    private final BackupImageView avatar;
    private final AvatarDrawable avatarDrawable = new AvatarDrawable();
    private AgentChats.Chat bot;

    public RelayAgentButton(Context context, int account) {
        super(context);
        this.account = account;
        avatar = new BackupImageView(context);
        avatar.setRoundRadius(dp(19));
        addView(avatar, LayoutHelper.createFrame(38, 38, Gravity.CENTER));
        setTag("relay-agent-entry-tabbar");
        setClickable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setVisibility(GONE);
        setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                RelayAgentSheet.open(RelayAgentButton.this.account, null);
            }
        });
        setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                try {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                } catch (Exception ignore) {
                }
                // The floating otter hidden: the hold brings it back (docs/relay-otter.md, decision 9); else the sheet.
                if (RelayOtter.showIfHidden()) {
                    return true;
                }
                RelayAgentSheet.open(RelayAgentButton.this.account, null);
                return true;
            }
        });
    }

    /** Looks the agent up again (its picture, its name, or none). */
    public void refresh() {
        RelayAgentSheet.lookupBot(account, new RelayAgentSheet.BotListener() {
            @Override
            public void bot(AgentChats.Chat found) {
                bot = found;
                if (found == null) {
                    applyVisibility(false);
                    return;
                }
                TLRPC.User user = found.dialogId > 0 ? MessagesController.getInstance(account).getUser(found.dialogId) : null;
                if (user != null) {
                    avatarDrawable.setInfo(account, user);
                    avatar.setForUserOrChat(user, avatarDrawable);
                } else {
                    avatarDrawable.setInfo(found.dialogId, found.title, null);
                    avatar.setImageDrawable(avatarDrawable);
                }
                setContentDescription(LocaleController.formatString(R.string.RelayAgentAsk, found.title));
                applyVisibility(false);
            }
        });
    }

    private boolean shownWithBar = true;

    /** The tab bar's own show/hide (MainTabsActivity's scroll): the button goes with it while there is an agent. */
    public void setShownWithBar(boolean shown, float alpha) {
        shownWithBar = shown;
        setAlpha(alpha);
        applyVisibility(false);
        setEnabled(alpha >= 1);
    }

    private static final java.util.Set<RelayAgentButton> LIVE = java.util.Collections.newSetFromMap(new java.util.WeakHashMap<RelayAgentButton, Boolean>());

    /** RelayOtter.setEnabled: the button and the otter swap (the bar's group moves with one transition, no jump). */
    static void otterChanged() {
        for (RelayAgentButton b : new java.util.ArrayList<>(LIVE)) {
            b.applyVisibility(true);
        }
    }

    private void applyVisibility(boolean animated) {
        int want = shownWithBar && bot != null && !RelayOtter.isEnabled() ? VISIBLE : GONE;
        if (getVisibility() == want) return;
        if (animated && getParent() instanceof android.view.ViewGroup && isAttachedToWindow()) {
            android.transition.TransitionManager.beginDelayedTransition((android.view.ViewGroup) getParent(), new android.transition.AutoTransition().setDuration(250));
        }
        setVisibility(want);
        requestLayout();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        NotificationCenter.getGlobalInstance().addObserver(this, NotificationCenter.relayAgentChanged);
        LIVE.add(this);
        refresh();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        NotificationCenter.getGlobalInstance().removeObserver(this, NotificationCenter.relayAgentChanged);
        LIVE.remove(this);
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.relayAgentChanged) {
            refresh();
            RelayOtter.agentChanged();
        }
    }
}
