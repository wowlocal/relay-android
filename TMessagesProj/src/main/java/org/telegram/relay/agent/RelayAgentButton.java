package org.telegram.relay.agent;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffColorFilter;
import android.widget.FrameLayout;
import android.widget.ImageView;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.LaunchActivity;

/**
 * The round button left of the main tab bar, rc-4: the person's browser (docs/relay-browser-tabs-spec.md, TABS-F9; the
 * owner: «слева снизу где сейчас в таббаре кнопка с виталиком вставим кнопку для открытия браузера»; iOS
 * {@code RelayTabBarLeadingAccessory} with Telegram's browser glyph). A 56 dp glass circle mirroring the Apps circle on
 * the right ({@code RelayNavBar} lays the three out as one group) with Telegram's globe. Tap: the browser where the person
 * left off (the one tab, the tabs view for several, a start page for none); touch and hold: Telegram's menu «Новая
 * вкладка», «Все вкладки» and, while the otter is hidden, «Показать выдру» (the otter is the only agent entry). The class
 * keeps its name (MainTabsActivity's wiring); the glass background is set there.
 */
@SuppressLint("ViewConstructor")
public class RelayAgentButton extends FrameLayout {
    private final int account;
    private final ImageView icon;

    public RelayAgentButton(Context context, int account) {
        super(context);
        this.account = account;
        icon = new ImageView(context);
        icon.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
        icon.setImageResource(R.drawable.msg_language);
        addView(icon, LayoutHelper.createFrame(28, 28, Gravity.CENTER));
        setTag("relay-browser-entry-tabbar");
        setClickable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setContentDescription(LocaleController.getString(R.string.RelayBrowserButton));
        setOnClickListener(new OnClickListener() {
            @Override
            public void onClick(View v) {
                RelayAgentCoordinator c = RelayAgentCoordinator.of(RelayAgentButton.this.account);
                if (c != null) c.screens.openFromTabBar();
            }
        });
        setOnLongClickListener(new OnLongClickListener() {
            @Override
            public boolean onLongClick(View v) {
                try {
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                } catch (Exception ignore) {
                }
                showMenu();
                return true;
            }
        });
        updateColors();
    }

    /** The icon in the bar's unselected tab colour (as the Apps circle's). */
    public void updateColors() {
        icon.setColorFilter(new PorterDuffColorFilter(Theme.getColor(Theme.key_glass_tabUnselected), PorterDuff.Mode.SRC_IN));
    }

    private void showMenu() {
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (fragment == null || fragment.getParentActivity() == null) return;
        final int acc = account;
        ItemOptions o = ItemOptions.makeOptions(fragment, this);
        o.add(R.drawable.msg_add, LocaleController.getString(R.string.RelayBrowserNewTab), new Runnable() {
            @Override
            public void run() {
                RelayAgentCoordinator c = RelayAgentCoordinator.of(acc);
                if (c != null) c.screens.openBrowserTile();
            }
        });
        o.add(R.drawable.msg_language, LocaleController.getString(R.string.RelayBrowserAllTabs), new Runnable() {
            @Override
            public void run() {
                RelayAgentCoordinator c = RelayAgentCoordinator.of(acc);
                if (c != null) c.screens.showAllTabs();
            }
        });
        if (!RelayOtter.isEnabled()) {
            o.add(R.drawable.msg_fave, LocaleController.getString(R.string.RelayOtterShow), new Runnable() {
                @Override
                public void run() {
                    RelayOtter.setEnabled(true);
                }
            });
        }
        o.show();
    }

    /** Kept for MainTabsActivity: the agent changing no longer changes this button. */
    public void refresh() {
    }

    private boolean shownWithBar = true;

    /** The tab bar's own show/hide (MainTabsActivity's scroll): the button goes with it. */
    public void setShownWithBar(boolean shown, float alpha) {
        shownWithBar = shown;
        setAlpha(alpha);
        int want = shown ? VISIBLE : GONE;
        if (getVisibility() != want) setVisibility(want);
        setEnabled(alpha >= 1);
    }

    /** RelayOtter.setEnabled: nothing to swap any more (the menu reads the otter's state when it opens). */
    static void otterChanged() {
    }
}
