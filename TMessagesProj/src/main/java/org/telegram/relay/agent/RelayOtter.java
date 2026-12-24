package org.telegram.relay.agent;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.os.SystemClock;
import android.text.TextUtils;
import androidx.collection.LongSparseArray;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.webkit.WebView;
import android.widget.FrameLayout;

import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.dynamicanimation.animation.DynamicAnimation;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;
import androidx.recyclerview.widget.RecyclerView;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.android.ui.PresenceLayer;
import org.relaychat.agent.control.AgentChats;
import org.relaychat.agent.control.SettingsCatalog;
import org.relaychat.agent.otter.RelayOtterGeometry;
import org.relaychat.agent.otter.RelayOtterGeometry.Bounds;
import org.relaychat.agent.otter.RelayOtterGeometry.Corner;
import org.relaychat.agent.otter.RelayOtterGeometry.Place;
import org.relaychat.agent.otter.RelayOtterGeometry.Size;
import org.relaychat.agent.otter.RelayOtterMood;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LiteMode;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.R;
import org.telegram.messenger.UserConfig;
import org.telegram.relay.RelayConfig;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.BottomSheetTabs;
import org.telegram.ui.Components.Bulletin;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.ChatActivityEnterView;
import org.telegram.ui.Components.ItemOptions;
import org.telegram.ui.Components.PipRoundVideoView;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.PhotoViewer;

import java.util.ArrayList;
import java.util.List;

/**
 * The floating otter on Android (docs/relay-otter.md; iOS {@code RelayOtterController}): the agent's face in a
 * Telegram-PiP-like window on every screen. A view in {@code LaunchActivity.frameLayout} (the activity's own window,
 * above every fragment, under the agent's presence layer; no system overlay, no permission), placed by
 * {@link RelayOtterGeometry} (Telegram's PiP corners, flings and tuck), never over the composer, the bottom tabs,
 * Telegram's minimized bar or the keyboard (their rects re-read on every layout change and four times a second), and
 * out of the way of whatever is in front of the activity (dialogs, menus of others, the media viewer, stories, the call
 * screen, the agent's sheet). Tap: the agent's sheet; hold: Telegram's {@link ItemOptions} menu; pinch: 0.8–1.3×.
 * The mood ({@link RelayOtterMood}) mirrors the agent pill's presence (the Android status strip), the agent bot's typing
 * in its DM, and its progress and answer posts there. Main thread only.
 */
public final class RelayOtter {
    static final String TAG = "RelayOtter";
    private static final String PREFS = "relay_otter";
    private static final long TICK_MS = 250;

    private static RelayOtterView view;
    private static LaunchActivity viewActivity;
    private static ViewTreeObserver.OnGlobalLayoutListener layoutListener;
    /** rc-4 OTTE-016: a window in front (a chat's ⋮ menu, a dialog) takes the focus; re-read at once, not on the tick. */
    private static ViewTreeObserver.OnWindowFocusChangeListener focusListener;

    private static Place place;
    private static float scale = -1f;
    private static final RelayOtterMood.State MOODS = new RelayOtterMood.State();
    /** The account and user the mood belongs to ({@code account:userId}). */
    private static String moodSession;

    /** The agent the otter stands for: the selected account's agent bot (null: none, no otter). */
    private static AgentChats.Chat bot;
    private static int botAccount = -1;
    private static long botLookedUpAt;
    private static boolean botLookup;

    private static boolean resumed;
    private static boolean ticking;
    private static boolean menuUp;
    private static boolean leaving;
    private static boolean shown;
    private static String whyHidden = "not started";
    private static Bounds lastBounds;
    private static final List<RelayOtterGeometry.Rect> lastObstructions = new ArrayList<RelayOtterGeometry.Rect>();
    private static RelayOtterGeometry.Rect lastFrame;
    private static boolean bounceOnShow;
    /** The sheet collapsed into the otter (and came back from it): debug state. */
    private static int collapses;

    private static SpringAnimation springX, springY;

    /** OTTE-015: the chat in front and the person's drag in it (the otter goes up to the top while there). */
    private static final RelayOtterGeometry.ChatVisit CHAT_VISIT = new RelayOtterGeometry.ChatVisit();
    /** The chat in front at the last update: {left, right, header bottom} (dp, frameLayout's coordinates); null: none. */
    private static float[] chatArea;

    private RelayOtter() {
    }

    // MARK: - The setting and the place (relay.otter, SharedPreferences relay_otter.*)

    private static SharedPreferences prefs() {
        return ApplicationLoader.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled() {
        return prefs().getBoolean("enabled", RelayOtterGeometry.Defaults.ENABLED);
    }

    /** Settings › Agent, the agent's relay.otter, the bulletin's «Вернуть», the sheet's «Показать выдру». */
    public static void setEnabled(boolean on) {
        boolean was = isEnabled();
        prefs().edit().putBoolean("enabled", on).apply();
        RelayConfig.log(TAG, "otter " + (on ? "on" : "off"));
        if (on && !was) {
            leaving = false;
            bounceOnShow = true;
        }
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                update();
                RelayAgentButton.otterChanged();   // rc-4: one agent entry at a time
                RelayAgentSheet.otterSettingChanged();
                RelayAgentNavigation.refreshOpenSettings();
            }
        });
    }

    static Place place() {
        if (place == null) {
            SharedPreferences p = prefs();
            Corner c = Corner.parse(p.getString("corner", Place.INITIAL.corner.raw));
            place = new Place(c != null ? c : Place.INITIAL.corner, p.getBoolean("tucked", false));
        }
        return place;
    }

    static float scale() {
        if (scale < 0f) scale = RelayOtterGeometry.clampScale(prefs().getFloat("scale", 1f));
        return scale;
    }

    private static void savePlace(Place p) {
        place = p;
        prefs().edit().putString("corner", p.corner.raw).putBoolean("tucked", p.tucked).apply();
    }

    private static void saveScale(float s) {
        scale = RelayOtterGeometry.clampScale(s);
        prefs().edit().putFloat("scale", scale).apply();
    }

    static boolean tuckedRight() {
        return !place().corner.isLeft();
    }

    /**
     * Where the otter sits now: its saved place, or in a chat (OTTE-015) the same side's top while the chat is under
     * that side and the person has not dragged it in this visit. Never saved.
     */
    static Place placed() {
        Place saved = place();
        if (chatArea == null || !overChat(saved.corner.isLeft())) return saved;
        return CHAT_VISIT.place(saved);
    }

    /** Whether the chat in front lies under the otter's column on that side (a tablet's chat is the right pane only). */
    private static boolean overChat(boolean left) {
        float[] area = chatArea;
        if (area == null || lastBounds == null || viewActivity == null) return area != null;
        Size size = windowSize(viewActivity);
        float[] span = RelayOtterGeometry.span(left, size.width, lastBounds.size, lastBounds.leftInset, lastBounds.rightInset);
        return span[1] > area[0] && span[0] < area[1];
    }

    // MARK: - Lifecycle (RelayAgentHooks)

    static void onResume() {
        resumed = true;
        botLookedUpAt = 0;
        startTicking();
        update();
    }

    static void onPause() {
        resumed = false;
        update();
    }

    static void onAccountSelected() {
        bot = null;
        botAccount = -1;
        botLookedUpAt = 0;
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                update();
            }
        });
    }

    /** The agent changed (another bot, a new bot DM): looked up again. */
    static void agentChanged() {
        botLookedUpAt = 0;
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                update();
            }
        });
    }

    static void activityDestroyed() {
        detach();
    }

    private static final Runnable TICK = new Runnable() {
        @Override
        public void run() {
            ticking = false;
            update();
            if (resumed && isEnabled()) startTicking();
        }
    };

    private static void startTicking() {
        if (ticking) return;
        ticking = true;
        RelayMain.postDelayed(TICK, TICK_MS);
    }

    private static boolean layoutPending;

    private static void scheduleUpdate() {
        if (layoutPending) return;
        layoutPending = true;
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                layoutPending = false;
                update();
            }
        }, 32);
    }

    // MARK: - The view in the activity's window

    private static RelayOtterView ensureView(LaunchActivity a) {
        if (view != null && viewActivity == a && view.getParent() == a.frameLayout) {
            keepOrder(a.frameLayout);
            return view;
        }
        detach();
        final RelayOtterView v = new RelayOtterView(a);
        v.setVisibility(View.GONE);
        v.setAlpha(0f);
        exposeId(v, "relay-otter");
        v.listener = new RelayOtterView.Listener() {
            @Override
            public boolean onTouch(RelayOtterView view, MotionEvent event) {
                return touch(view, event);
            }
        };
        // TalkBack's activate and long press (touches go through RelayOtterView.onTouchEvent, never these).
        v.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View view) {
                tapped();
            }
        });
        v.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                showMenu();
                return true;
            }
        });
        Size size = windowSize(a);
        a.frameLayout.addView(v, new FrameLayout.LayoutParams(dp(size.width), dp(size.height)));
        view = v;
        viewActivity = a;
        layoutListener = new ViewTreeObserver.OnGlobalLayoutListener() {
            @Override
            public void onGlobalLayout() {
                scheduleUpdate();
            }
        };
        a.frameLayout.getViewTreeObserver().addOnGlobalLayoutListener(layoutListener);
        // rc-4 OTTE-016: the chat's ⋮ menu is a popup window that grows from the top right corner, where the otter
        // sits during a chat visit; waiting for the 4 Hz re-read (and then the fade) left the otter on screen while the
        // menu grew over it. A window that takes the activity's focus is in front: re-read right away.
        focusListener = new ViewTreeObserver.OnWindowFocusChangeListener() {
            @Override
            public void onWindowFocusChanged(boolean hasFocus) {
                update();
            }
        };
        a.frameLayout.getViewTreeObserver().addOnWindowFocusChangeListener(focusListener);
        keepOrder(a.frameLayout);
        return v;
    }

    /** Last child, or just under the agent's presence layer (its pill and cards stay above the otter). */
    private static void keepOrder(ViewGroup parent) {
        int n = parent.getChildCount();
        View last = parent.getChildAt(n - 1);
        if (last == view) return;
        if (last instanceof PresenceLayer && n >= 2 && parent.getChildAt(n - 2) == view) return;
        view.bringToFront();
        if (last instanceof PresenceLayer) last.bringToFront();
    }

    private static void detach() {
        if (view != null) {
            if (viewActivity != null && viewActivity.frameLayout != null && layoutListener != null) {
                viewActivity.frameLayout.getViewTreeObserver().removeOnGlobalLayoutListener(layoutListener);
            }
            if (viewActivity != null && viewActivity.frameLayout != null && focusListener != null) {
                viewActivity.frameLayout.getViewTreeObserver().removeOnWindowFocusChangeListener(focusListener);
            }
            AndroidUtilities.removeFromParent(view);
        }
        if (springX != null) springX.cancel();
        if (springY != null) springY.cancel();
        springX = springY = null;
        view = null;
        viewActivity = null;
        layoutListener = null;
        focusListener = null;
        shown = false;
    }

    private static Size windowSize(LaunchActivity a) {
        return RelayOtterGeometry.windowSize(AndroidUtilities.isTablet(), scale());
    }

    /** The QA runner's id (uiautomator's resource-id, as {@code relay-*} ids on iOS) and the view's tag. */
    public static void exposeId(View v, final String id) {
        v.setTag(id);
        v.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setViewIdResourceName(host.getContext().getPackageName() + ":id/" + id);
            }
        });
    }

    // MARK: - What is on screen

    private static float density() {
        return AndroidUtilities.density;
    }

    /**
     * The room the window has (dp, in frameLayout's coordinates): below the action bar, beside the system bars and the
     * cutout, above whatever is under each side.
     */
    private static Bounds bounds(LaunchActivity a, Size size, Place p) {
        FrameLayout root = a.frameLayout;
        float d = density();
        float w = root.getWidth() / d, h = root.getHeight() / d;
        WindowInsetsCompat insets = ViewCompat.getRootWindowInsets(root);
        float left = 0, right = 0, bottomInset = 0, ime = 0, statusBar = AndroidUtilities.statusBarHeight / d;
        if (insets != null) {
            androidx.core.graphics.Insets bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() | WindowInsetsCompat.Type.displayCutout());
            left = bars.left / d;
            right = bars.right / d;
            bottomInset = bars.bottom / d;
            statusBar = Math.max(statusBar, bars.top / d);
            ime = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom / d;
        }
        float top = statusBar + ActionBar.getCurrentActionBarHeight() / d;
        // A chat (OTTE-015): below its header, the action bar and the pinned message or other panels under it.
        if (chatArea != null && overChat(p.corner.isLeft())) top = RelayOtterGeometry.chatTop(top, chatArea[2]);
        // Settings › Agent (its own menu's «Settings»): a top-corner otter keeps below the «Floating Otter» row, the one
        // control the person came for (OTTE-010; on iOS the blocks style's section inset leaves it clear).
        BaseFragment front = LaunchActivity.getSafeLastFragment();
        if (p.corner.isTop() && front instanceof org.telegram.relay.ui.RelayAgentSettingsActivity) {
            View row = ((org.telegram.relay.ui.RelayAgentSettingsActivity) front).otterRowView();
            if (row != null && row.isShown()) {
                int[] at = new int[2];
                int[] rootAt = new int[2];
                row.getLocationInWindow(at);
                root.getLocationInWindow(rootAt);
                float rowBottom = (at[1] - rootAt[1] + row.getHeight()) / d;
                if (rowBottom > top) top = rowBottom;
            }
        }
        float screenBottom = h - bottomInset;
        lastObstructions.clear();
        TOP_CONTROLS.clear();
        collect(root, root, lastObstructions, 0);
        if (ime > 0) lastObstructions.add(new RelayOtterGeometry.Rect(0, h - ime, w, ime));
        Size full = new Size(w, h);
        float[] ls = RelayOtterGeometry.span(true, size.width, full, left, right);
        float[] rs = RelayOtterGeometry.span(false, size.width, full, left, right);
        float bl = RelayOtterGeometry.bottomLimit(ls[0], ls[1], lastObstructions, screenBottom);
        float br = RelayOtterGeometry.bottomLimit(rs[0], rs[1], lastObstructions, screenBottom);
        // OTTE-019: a top-corner otter keeps below the chat list's search field and folder tabs (they scroll away under
        // the action bar, and it goes up with them).
        if (p.corner.isTop()) {
            float[] s = p.corner.isLeft() ? ls : rs;
            top = RelayOtterGeometry.topLimit(s[0], s[1], TOP_CONTROLS, top, h / 2f);
        }
        return new Bounds(full, top, left, right, bl, br);
    }

    private static final Rect TMP = new Rect();
    private static final int[] ROOT_AT = new int[2];
    private static final int[] FAB_PARENT_AT = new int[2];
    /** When each of Telegram's floating buttons was last seen shown (uptime ms). */
    private static final java.util.WeakHashMap<View, Long> FAB_SEEN = new java.util.WeakHashMap<>();

    private static void collectFloatingButton(View root, org.telegram.ui.Components.FragmentFloatingButton v, List<RelayOtterGeometry.Rect> out) {
        if (!v.isAttachedToWindow() || !(v.getParent() instanceof View) || !((View) v.getParent()).isShown()) return;
        long now = SystemClock.uptimeMillis();
        if (v.getButtonVisible() && v.getVisibility() == View.VISIBLE && v.getAlpha() >= 0.05f) FAB_SEEN.put(v, now);
        Long seen = FAB_SEEN.get(v);
        if (seen == null || now - seen >= 1000 || v.getWidth() <= 0) return;
        // The resting place: the parent's position plus the button's layout and its resting lift (its getTranslationY()
        // is the resting offset above the tabs, without the hide animation's part), unscaled by the hide.
        View parent = (View) v.getParent();
        parent.getLocationInWindow(FAB_PARENT_AT);
        root.getLocationInWindow(ROOT_AT);
        float d = density();
        float x = FAB_PARENT_AT[0] + v.getLeft() + v.getTranslationX() - ROOT_AT[0];
        float y = FAB_PARENT_AT[1] + v.getTop() + v.getTranslationY() - ROOT_AT[1];
        out.add(new RelayOtterGeometry.Rect(x / d, y / d, v.getWidth() / d, v.getHeight() / d));
    }

    /** Under the action bar, for a top-corner otter (OTTE-019): search fields and folder tabs, filled by {@link #collect}. */
    private static final List<RelayOtterGeometry.Rect> TOP_CONTROLS = new java.util.ArrayList<>();

    /** The part of {@code v} on screen, in dp in the overlay's coordinates. */
    private static void addVisible(View root, View v, List<RelayOtterGeometry.Rect> out) {
        if (!v.isShown() || !v.getGlobalVisibleRect(TMP)) return;
        root.getLocationInWindow(ROOT_AT);
        float d = density();
        out.add(new RelayOtterGeometry.Rect((TMP.left - ROOT_AT[0]) / d, (TMP.top - ROOT_AT[1]) / d, TMP.width() / d, TMP.height() / d));
    }

    /**
     * What must not be covered, visible in the activity's window: each chat's composer ({@link ChatActivityEnterView}),
     * the bottom tabs ({@code RelayNavBar}: the tab bar with the agent and Apps buttons), Telegram's minimized bar
     * ({@link BottomSheetTabs} while it has tabs), Telegram's floating buttons (the chat list's pencil). Lists and web views are not walked (nothing of these is inside them).
     */
    private static void collect(View root, View v, List<RelayOtterGeometry.Rect> out, int depth) {
        if (v == null || v == view || depth > 48) return;
        if (v instanceof org.telegram.ui.Components.FragmentFloatingButton) {
            // Telegram's floating buttons (the chat list's «Новое сообщение» pencil): with the rc-3 default corner
            // (bottom right) the otter sat right on the pencil. The list fades the pencil out (alpha, then GONE) on
            // every downward scroll and back on the way up: the otter keeps above its resting place until that button
            // has been hidden for a second, so it does not bob with each change of direction. Checked before the
            // visibility guard below, which a hidden pencil would never pass (rc-3 review).
            collectFloatingButton(root, (org.telegram.ui.Components.FragmentFloatingButton) v, out);
            return;
        }
        if (v.getVisibility() != View.VISIBLE || v.getAlpha() < 0.05f) return;
        if (v instanceof PresenceLayer) return;
        if (v instanceof org.telegram.ui.Components.FragmentSearchField || v instanceof org.telegram.ui.Components.FilterTabsView) {
            addVisible(root, v, TOP_CONTROLS);
            return;
        }
        boolean wanted = v instanceof ChatActivityEnterView || v instanceof org.telegram.relay.nav.RelayNavBar;
        // rc-3 BROW-073: the agent's dock under a watched page (its ⌄, ✋ and ■ are in thumb reach): the otter keeps above it.
        if (v instanceof org.relaychat.agent.android.ui.AgentBar) wanted = ((org.relaychat.agent.android.ui.AgentBar) v).isDocked();
        if (v instanceof BottomSheetTabs) {
            BottomSheetTabs tabs = (BottomSheetTabs) v;
            wanted = !tabs.getTabs().isEmpty() && tabs.getHeight(true) > 0;
        }
        if (wanted) {
            addVisible(root, v, out);
            return;
        }
        if (v instanceof RecyclerView || v instanceof WebView || !(v instanceof ViewGroup)) return;
        ViewGroup g = (ViewGroup) v;
        for (int i = 0; i < g.getChildCount(); i++) collect(root, g.getChildAt(i), out, depth + 1);
    }

    /**
     * The conversation on screen (OTTE-015): Telegram's {@link ChatActivity} at the front of the activity's stack (the
     * agent's DM too), the right pane's on a tablet. While the agent's sheet is up the otter is hidden under it and the
     * sheet shrinks into the otter's frame over the screen under it, so that screen's chat counts, not the sheet's.
     * Dialogs, menus and other windows over the chat do not change it (they hide the otter, the visit goes on); a chat
     * that is closing (back, a swipe let go) is not one any more: {@code getSafeLastFragment} skips it.
     */
    private static ChatActivity frontChat(LaunchActivity a) {
        BaseFragment f;
        if (RelayAgentSheet.isInFront()) {
            f = a.actionBarLayout != null ? a.actionBarLayout.getSafeLastFragment() : null;
        } else {
            f = LaunchActivity.getSafeLastFragment();
            // A sheet whose fragment has finished but whose layout is still on the sheet stack (the agent's sheet after
            // its collapse, before it leaves): the screen under it is what is in front.
            if (f == null && !a.sheetFragmentsStack.isEmpty() && a.actionBarLayout != null) {
                f = a.actionBarLayout.getSafeLastFragment();
            }
        }
        if (!(f instanceof ChatActivity) && AndroidUtilities.isTablet() && a.rightActionBarLayout != null
                && (RelayAgentSheet.isInFront() || a.sheetFragmentsStack.isEmpty())) {
            f = a.rightActionBarLayout.getSafeLastFragment();
        }
        if (!(f instanceof ChatActivity)) return null;
        ChatActivity chat = (ChatActivity) f;
        if (chat.isInPreviewMode() || chat.getFragmentView() == null || !chat.getFragmentView().isAttachedToWindow()) return null;
        return chat;
    }

    /**
     * The chat's room, {left, right, header bottom} in dp in the overlay's coordinates: its layout's width (not the
     * chat's own, which slides while it opens or is swiped back) and the top of its messages, Telegram's own
     * {@code chatListViewPaddingTop} (the action bar, the pinned message, the top panels, topic tabs) over its list.
     */
    private static float[] measureChat(FrameLayout root, ChatActivity chat) {
        float d = density();
        root.getLocationInWindow(ROOT_AT);
        int[] at = new int[2];
        View pane = chat.getParentLayout() != null ? chat.getParentLayout().getView() : null;
        if (pane == null || pane.getWidth() <= 0) pane = root;
        pane.getLocationInWindow(at);
        float left = (at[0] - ROOT_AT[0]) / d, right = left + pane.getWidth() / d;
        float header = 0f;
        View list = chat.getChatListView();
        if (list != null && list.getHeight() > 0) {
            list.getLocationInWindow(at);
            header = (at[1] - ROOT_AT[1] + chat.chatListViewPaddingTop) / d - 4f; // the padding's own dp(4) under the panels
        }
        return new float[]{left, right, header};
    }

    private static boolean isAgentChat(ChatActivity chat) {
        return chat != null && RelayAgentSheet.isAgentDialog(UserConfig.selectedAccount, chat.getDialogId());
    }

    /** A window of the app above the activity's (a dialog, a popup menu, the media viewer, the agent's sheet, a call). */
    private static boolean windowInFront(LaunchActivity a) {
        List<View> all = AndroidUtilities.allGlobalViews();
        if (all == null || all.isEmpty()) return false;
        View decor = a.getWindow() != null ? a.getWindow().getDecorView() : null;
        for (int i = all.size() - 1; i >= 0; i--) {
            View v = all.get(i);
            if (v == decor) return false;
            if (v == null || !v.isShown() || v.getWidth() <= 1 || v.getHeight() <= 1 || v.getAlpha() < 0.05f) continue;
            if (v instanceof PipRoundVideoView.PipFrameLayout) continue;
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp instanceof WindowManager.LayoutParams && (((WindowManager.LayoutParams) lp).flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * Telegram's menus drawn in the activity's own window (a chat's ⋯ menu, a message's menu, ItemOptions without a
     * window of their own): a shown {@link org.telegram.ui.ActionBar.ActionBarPopupWindow.ActionBarPopupWindowLayout}.
     */
    private static boolean menuInWindow(View v, int depth) {
        if (v == null || v == view || v.getVisibility() != View.VISIBLE || v.getAlpha() < 0.05f || depth > 48) return false;
        if (v instanceof org.telegram.ui.ActionBar.ActionBarPopupWindow.ActionBarPopupWindowLayout) {
            return v.isShown() && v.getWidth() > 0 && v.getHeight() > 0;
        }
        if (v instanceof RecyclerView || v instanceof WebView || v instanceof PresenceLayer || !(v instanceof ViewGroup)) return false;
        ViewGroup g = (ViewGroup) v;
        for (int i = g.getChildCount() - 1; i >= 0; i--) {
            if (menuInWindow(g.getChildAt(i), depth + 1)) return true;
        }
        return false;
    }

    /** Why the otter is not up now (null: it is). */
    private static String hiddenBecause(LaunchActivity a) {
        if (!isEnabled()) return "off";
        int account = UserConfig.selectedAccount;
        if (!UserConfig.getInstance(account).isClientActivated()) return "logged out";
        if (bot == null || botAccount != account) return "no agent bot";
        if (!resumed) return "paused";
        if (leaving) return "leaving";
        if (RelayAgentSheet.isInFront()) return "sheet";
        if (RelayAppsDrawer.current() != null) return "apps drawer";
        // rc-4 (the owner: «когда мы зашли в виталика нет смысла показывать floating кнопку»): inside an agent's chat
        // (its DM, a topic or thread of it; on a tablet the chat in the right column) the chat shows what the agent
        // does. The otter fades out where it is and back in when the person leaves.
        if (isAgentChat(frontChat(a))) return "agent chat";
        if (PhotoViewer.hasInstance() && PhotoViewer.getInstance().isVisible()) return "media viewer";
        BaseFragment top = LaunchActivity.getSafeLastFragment();
        if (top instanceof org.telegram.relay.ui.RelayAgentProfileActivity
                || top instanceof org.telegram.relay.ui.RelayAgentModelActivity) return "agent settings";
        if (top != null && top.getLastStoryViewer() != null && top.getLastStoryViewer().isShown()) return "stories";
        if (org.telegram.ui.VoIPFragment.getInstance() != null) return "call";
        if (!menuUp && windowInFront(a)) return "window in front";
        if (!menuUp && a.getWindow() != null && menuInWindow(a.getWindow().getDecorView(), 0)) return "menu in front";
        return null;
    }

    // MARK: - The update (layout changes, 4 Hz, every input)

    /** RelayAuth.onTelegramLogout: the session's agent state goes; the mood starts from nothing (OTTE-008). */
    public static void onLoggedOut(final int account) {
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                RelayAgentPresence.forget(account);
                // Only the visible account's mood (another account's logout leaves it alone; review).
                if (account == UserConfig.selectedAccount) {
                    MOODS.reset();
                    moodSession = null;
                }
            }
        });
    }

    static void update() {
        LaunchActivity a = LaunchActivity.instance;
        if (a == null || a.isFinishing() || a.frameLayout == null) {
            whyHidden = "no activity";
            return;
        }
        if (!isEnabled()) {
            whyHidden = "off";
            if (view != null && !leaving) setShown(false, false);
            return;
        }
        // rc-4 OTTE-016: the 4 Hz re-read stops while the otter is off (TICK); turned on again it must start again, or
        // only layout changes and input update it, and a menu in a window of its own (a chat's ⋮) never hides it.
        if (resumed) startTicking();
        lookupBot();
        RelayOtterView v = ensureView(a);
        if (a.frameLayout.getWidth() <= 0) return;
        Size size = windowSize(a);
        int pw = dp(size.width), ph = dp(size.height);
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp.width != pw || lp.height != ph) {
            lp.width = pw;
            lp.height = ph;
            v.setLayoutParams(lp);
        }
        ChatActivity chat = frontChat(a);
        if (isAgentChat(chat)) chat = null;   // rc-4: no visit to an agent's chat (hidden there, it stays in its corner)
        CHAT_VISIT.onScreen(chat != null ? (Object) chat.getClassGuid() : null);
        chatArea = chat != null ? measureChat(a.frameLayout, chat) : null;
        Place p = placed();
        Bounds b = bounds(a, size, p);
        lastBounds = b;
        String why = hiddenBecause(a);
        if (why == null && !p.tucked && !RelayOtterGeometry.hasRoom(p.corner, size, b)) why = "no room";
        whyHidden = why == null ? "" : why;
        // The mood.
        String session = UserConfig.selectedAccount + ":" + UserConfig.getInstance(UserConfig.selectedAccount).getClientUserId();
        if (!session.equals(moodSession)) {
            // A logout, a login or another account: the mood starts from nothing (OTTE-008).
            MOODS.reset();
            moodSession = session;
        }
        MOODS.noteStrip(RelayAgentPresence.otterStrip(), SystemClock.uptimeMillis());
        MOODS.noteTyping(botTyping(), SystemClock.uptimeMillis());
        RelayOtterMood m = MOODS.mood(SystemClock.uptimeMillis());
        if (m != v.mood) RelayConfig.log(TAG, "mood " + v.mood.raw + " -> " + m.raw);
        v.setLooping(LiteMode.isEnabled(LiteMode.FLAG_ANIMATED_STICKERS_CHAT)
                && (android.os.Build.VERSION.SDK_INT >= 26 ? android.animation.ValueAnimator.areAnimatorsEnabled()
                        : AndroidUtilities.getAnimatorDurationScale() > 0f));
        v.setTucked(p.tucked);
        v.setMood(m, shown && why == null && !dragging);
        describe(v, m, p);
        if (dragging) return;
        RelayOtterGeometry.Rect f = RelayOtterGeometry.frame(p, size, b);
        boolean wasShown = shown;
        setShown(why == null, true);
        if (why == null) {
            if (wasShown && openTappedAt != 0 && SystemClock.uptimeMillis() - openTappedAt > 1_500) {
                // The tap's shrink, and no sheet came (no agent, an error): back as it was.
                openTappedAt = 0;
                v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).setListener(null).start();
            }
            moveTo(f, wasShown && view.getVisibility() == View.VISIBLE);
            if (!wasShown && bounceOnShow) {
                bounceOnShow = false;
                v.bounce();
            }
        }
        lastFrame = f;
    }

    private static void describe(RelayOtterView v, RelayOtterMood m, Place p) {
        boolean ru = "ru".equals(lang());
        String name = bot != null && !TextUtils.isEmpty(bot.title) ? bot.title : (ru ? "Виталик" : "Vitalik");
        String d = name + ", " + RelayOtterMood.label(m, ru) + (p.tucked ? (ru ? ", спрятана у края" : ", tucked") : "");
        if (!d.equals(v.getContentDescription())) v.setContentDescription(d);
    }

    public static String lang() {
        String l = LocaleController.getInstance().getCurrentLocaleInfo() != null ? LocaleController.getInstance().getCurrentLocaleInfo().shortName : "en";
        return l != null && l.startsWith("ru") ? "ru" : "en";
    }

    private static void setShown(boolean on, boolean animated) {
        final RelayOtterView v = view;
        if (v == null) return;
        if (on == shown && (on ? v.getVisibility() == View.VISIBLE : true)) return;
        shown = on;
        if (on) v.wake();
        else v.stopMotion();
        v.animate().cancel();
        if (on) {
            openTappedAt = 0;
            v.setVisibility(View.VISIBLE);
            if (animated) {
                v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).setListener(null).start();
            } else {
                v.setAlpha(1f);
                v.setScaleX(1f);
                v.setScaleY(1f);
            }
            v.content.invalidate();
        } else if (animated && v.getVisibility() == View.VISIBLE) {
            v.animate().alpha(0f).setDuration(200).setListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    if (!shown) v.setVisibility(View.GONE);
                }
            }).start();
        } else {
            v.setAlpha(0f);
            v.setVisibility(View.GONE);
        }
    }

    private static void moveTo(RelayOtterGeometry.Rect f, boolean animated) {
        RelayOtterView v = view;
        if (v == null) return;
        float x = f.x * density(), y = f.y * density();
        if (!animated) {
            if (springX != null) springX.cancel();
            if (springY != null) springY.cancel();
            v.setTranslationX(x);
            v.setTranslationY(y);
            return;
        }
        if (Math.abs(v.getTranslationX() - x) < 0.5f && Math.abs(v.getTranslationY() - y) < 0.5f) return;
        springX = spring(springX, v, DynamicAnimation.TRANSLATION_X, x, 0f);
        springY = spring(springY, v, DynamicAnimation.TRANSLATION_Y, y, 0f);
    }

    /** The PiP's 0.3 s spring. */
    private static SpringAnimation spring(SpringAnimation s, View v, DynamicAnimation.ViewProperty prop, float to, float velocity) {
        if (s == null) {
            s = new SpringAnimation(v, prop);
            s.setSpring(new SpringForce().setStiffness(700f).setDampingRatio(0.78f));
        }
        if (s.getSpring() == null) s.setSpring(new SpringForce().setStiffness(700f).setDampingRatio(0.78f));
        s.getSpring().setFinalPosition(to);
        if (velocity != 0f) s.setStartVelocity(velocity);
        s.start();
        return s;
    }

    // MARK: - The agent and its signals

    private static void lookupBot() {
        final int account = UserConfig.selectedAccount;
        long now = SystemClock.uptimeMillis();
        if (botLookup || (botAccount == account && now - botLookedUpAt < (bot == null ? 5_000 : 60_000))) return;
        botLookup = true;
        RelayAgentSheet.lookupBot(account, new RelayAgentSheet.BotListener() {
            @Override
            public void bot(AgentChats.Chat found) {
                botLookup = false;
                botLookedUpAt = SystemClock.uptimeMillis();
                if (account != UserConfig.selectedAccount) return;
                boolean changed = (found == null) != (bot == null) || (found != null && !found.botUserId.equals(bot.botUserId));
                bot = found;
                botAccount = account;
                if (changed) update();
            }
        });
    }

    /** The agent bot is typing in its DM (any topic of it). */
    private static boolean botTyping() {
        if (bot == null || bot.dialogId == 0) return false;
        LongSparseArray<CharSequence> threads = MessagesController.getInstance(UserConfig.selectedAccount).printingStrings.get(bot.dialogId);
        return threads != null && threads.size() > 0;
    }

    /**
     * The bridge (RelayAgentTurns, its serial executor): a post or an edit of a bot in its DM; the otter's agent only.
     * {@code progress}: a progress post (thinking), else the answer (speaking while it streams by edits).
     */
    public static void notePost(final int account, final String botUserId, final boolean progress) {
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                if (bot == null || account != UserConfig.selectedAccount || !bot.botUserId.equals(botUserId)) return;
                long now = SystemClock.uptimeMillis();
                if (progress) MOODS.noteProgress(now);
                else MOODS.noteAnswer(now);
                if (view != null && shown) view.wake();
                update();
            }
        });
    }

    /** RelayAgentPresence.refresh: the strip's state may have changed. */
    static void presenceChanged() {
        if (view != null) update();
    }

    // MARK: - Touches: tap, hold, drag, fling, pinch

    private static boolean dragging;
    private static boolean pressed;
    private static boolean longPressed;
    private static boolean pinching;
    private static float downRawX, downRawY, startTx, startTy;
    private static float pinchStartDist, pinchStartScale;
    private static VelocityTracker velocity;

    private static final Runnable LONG_PRESS = new Runnable() {
        @Override
        public void run() {
            if (!pressed || dragging || pinching || view == null) return;
            longPressed = true;
            showMenu();
        }
    };

    private static boolean touch(RelayOtterView v, MotionEvent e) {
        int slop = ViewConfiguration.get(v.getContext()).getScaledTouchSlop();
        if (velocity == null) velocity = VelocityTracker.obtain();
        MotionEvent abs = MotionEvent.obtain(e);
        abs.setLocation(e.getRawX(), e.getRawY());
        velocity.addMovement(abs);
        abs.recycle();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressed = true;
                longPressed = false;
                dragging = false;
                pinching = false;
                downRawX = e.getRawX();
                downRawY = e.getRawY();
                startTx = v.getTranslationX();
                startTy = v.getTranslationY();
                if (springX != null) springX.cancel();
                if (springY != null) springY.cancel();
                AndroidUtilities.runOnUIThread(LONG_PRESS, ViewConfiguration.getLongPressTimeout());
                v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(120).start();
                return true;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (e.getPointerCount() == 2) {
                    pinching = true;
                    AndroidUtilities.cancelRunOnUIThread(LONG_PRESS);
                    pinchStartDist = distance(e);
                    pinchStartScale = scale();
                }
                return true;
            case MotionEvent.ACTION_MOVE: {
                if (pinching && e.getPointerCount() >= 2) {
                    float k = distance(e) / Math.max(1f, pinchStartDist);
                    float s = RelayOtterGeometry.clampScale(pinchStartScale * k);
                    v.setScaleX(s / scale());
                    v.setScaleY(s / scale());
                    return true;
                }
                if (pinching || longPressed) return true;
                float dx = e.getRawX() - downRawX, dy = e.getRawY() - downRawY;
                if (!dragging && Math.hypot(dx, dy) > slop) {
                    dragging = true;
                    AndroidUtilities.cancelRunOnUIThread(LONG_PRESS);
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                    if (place().tucked) {
                        v.setTucked(false);
                    }
                }
                if (dragging) {
                    v.setTranslationX(startTx + dx);
                    v.setTranslationY(startTy + dy);
                    float cx = (v.getTranslationX() + v.getWidth() / 2f) / density();
                    float width = lastBounds != null ? lastBounds.size.width : v.getRootView().getWidth() / density();
                    v.setDragEdge(RelayOtterGeometry.dragEdgeIsLeft(cx, width));
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP:
                if (pinching && e.getPointerCount() <= 2) {
                    float s = RelayOtterGeometry.clampScale(pinchStartScale * distance(e) / Math.max(1f, pinchStartDist));
                    saveScale(s);
                    v.setScaleX(1f);
                    v.setScaleY(1f);
                    update();
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                AndroidUtilities.cancelRunOnUIThread(LONG_PRESS);
                boolean wasDragging = dragging, wasLong = longPressed, wasPinch = pinching;
                pressed = false;
                dragging = false;
                pinching = false;
                if (!wasPinch) v.animate().scaleX(1f).scaleY(1f).setDuration(150).start();
                v.setDragEdge(null);
                velocity.computeCurrentVelocity(1000);
                float vx = velocity.getXVelocity() / density(), vy = velocity.getYVelocity() / density();
                velocity.recycle();
                velocity = null;
                if (e.getActionMasked() == MotionEvent.ACTION_CANCEL) {
                    update();
                    return true;
                }
                if (wasDragging) {
                    release(v, vx, vy);
                } else if (!wasLong && !wasPinch) {
                    tapped();
                }
                return true;
            }
        }
        return true;
    }

    private static float distance(MotionEvent e) {
        if (e.getPointerCount() < 2) return 1f;
        return (float) Math.hypot(e.getX(0) - e.getX(1), e.getY(0) - e.getY(1));
    }

    /** Let go after a drag: the PiP's corner or tuck, with the finger's speed carried into the spring. */
    private static void release(RelayOtterView v, float vx, float vy) {
        Bounds b = lastBounds;
        if (b == null) {
            update();
            return;
        }
        float cx = (v.getTranslationX() + v.getWidth() / 2f) / density();
        float cy = (v.getTranslationY() + v.getHeight() / 2f) / density();
        RelayOtterGeometry.Release r = RelayOtterGeometry.release(cx, cy, vx, vy, b);
        Place p = new Place(r.corner, r.tuck);
        savePlace(p);
        // In a chat the person's drop wins for the rest of the visit (OTTE-015); like any drag it is their corner now.
        CHAT_VISIT.dragged();
        RelayConfig.log(TAG, "released at " + p + " (v " + Math.round(vx) + "," + Math.round(vy) + ")");
        v.setTucked(p.tucked);
        try {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
        } catch (Exception ignore) {
        }
        Size size = windowSize(viewActivity);
        RelayOtterGeometry.Rect f = RelayOtterGeometry.frame(p, size, b);
        springX = spring(springX, v, DynamicAnimation.TRANSLATION_X, f.x * density(), vx * density());
        springY = spring(springY, v, DynamicAnimation.TRANSLATION_Y, f.y * density(), vy * density());
        lastFrame = f;
        update();
    }

    /** A tap: tucked, it comes back to its corner; else the agent's sheet, with the screen under it as context. */
    private static void tapped() {
        Place p = place();
        if (p.tucked) {
            savePlace(new Place(p.corner, false));
            if (view != null) view.setTucked(false);
            update();
            return;
        }
        openSheet(null);
    }

    private static long openTappedAt;

    private static void openSheet(final String prefill) {
        final RelayOtterView v = view;
        openTappedAt = SystemClock.uptimeMillis();
        if (v != null) {
            // The otter shrinks and fades into the sheet.
            v.animate().scaleX(0.6f).scaleY(0.6f).alpha(0f).setDuration(180).setListener(null).start();
        }
        RelayAgentSheet.open(UserConfig.selectedAccount, null, prefill);
    }

    // MARK: - The menu (Telegram's ItemOptions)

    private static void showMenu() {
        final RelayOtterView v = view;
        BaseFragment fragment = LaunchActivity.getSafeLastFragment();
        if (v == null || fragment == null || fragment.getParentActivity() == null) return;
        try {
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
        } catch (Exception ignore) {
        }
        v.animate().scaleX(1f).scaleY(1f).setDuration(150).start();
        menuUp = true;
        ItemOptions o = ItemOptions.makeOptions(fragment, v);
        o.add(R.drawable.msg_discussion, LocaleController.getString(R.string.RelayOtterAskScreen), new Runnable() {
            @Override
            public void run() {
                openSheet(LocaleController.getString(R.string.RelayOtterWhatsHere));
            }
        });
        // rc-4: the tab bar's agent button shows only while the otter is off; its «hold to speak» lives here now.
        o.add(R.drawable.msg_voice_unmuted, LocaleController.getString(R.string.RelayOtterSpeak), new Runnable() {
            @Override
            public void run() {
                speak();
            }
        });
        o.add(R.drawable.msg_archive_hide, LocaleController.getString(R.string.RelayOtterHide), new Runnable() {
            @Override
            public void run() {
                hideByPerson();
            }
        });
        o.add(R.drawable.msg_settings, LocaleController.getString(R.string.RelayOtterSettings), new Runnable() {
            @Override
            public void run() {
                openSettings();
            }
        });
        o.setOnDismiss(new Runnable() {
            @Override
            public void run() {
                menuUp = false;
                update();
            }
        });
        o.setDimAlpha(0x50);
        o.show();
    }

    /** «Сказать голосом» (rc-4): the agent's sheet with the voice recorder running, locked. */
    static void speak() {
        RelayAgentSheet.openRecording(UserConfig.selectedAccount);
    }

    /** «Настройки»: Settings › Agent with the otter's row flashing. */
    static void openSettings() {
        RelayAgentNavigation.openPage("agent", SettingsCatalog.setting("relay.otter"));
    }

    /** «Скрыть выдру»: it flies off its edge, the setting goes off, and «Выдра спряталась · Вернуть». */
    static void hideByPerson() {
        final RelayOtterView v = view;
        Bounds b = lastBounds;
        leaving = true;
        Runnable off = new Runnable() {
            @Override
            public void run() {
                leaving = false;
                setEnabled(false);
                setShown(false, false);
                Bulletin bulletin = BulletinFactory.global().createSimpleBulletin(R.raw.chats_hide,
                        LocaleController.getString(R.string.RelayOtterHidden), LocaleController.getString(R.string.RelayOtterUndo),
                        Bulletin.DURATION_PROLONG, new Runnable() {
                            @Override
                            public void run() {
                                setEnabled(true);
                            }
                        });
                if (bulletin.getLayout() != null) exposeId(bulletin.getLayout(), "relay-otter-hidden-toast");
                bulletin.show();
            }
        };
        if (v != null && b != null && v.getVisibility() == View.VISIBLE) {
            RelayOtterGeometry.Rect f = RelayOtterGeometry.frame(placed(), windowSize(viewActivity), b, true);
            v.animate().translationX(f.x * density()).alpha(0.4f).setDuration(260).setListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    off.run();
                }
            }).start();
        } else {
            off.run();
        }
    }

    /** The round agent button's hold while the otter is hidden: it comes back (true: handled). */
    public static boolean showIfHidden() {
        if (isEnabled()) return false;
        setEnabled(true);
        return true;
    }

    // MARK: - The sheet collapses into the otter

    /** Whether the agent's sheet minimizes into the otter (it is on, and has an agent and a place on screen). */
    static boolean canCollapseInto() {
        return RelayOtterGeometry.Defaults.SHEET_COLLAPSES_INTO_OTTER && isEnabled() && view != null && viewActivity != null
                && lastFrame != null && bot != null;
    }

    /** The otter's frame on screen (px), where the sheet shrinks to. */
    static Rect frameOnScreen() {
        if (view == null || lastFrame == null || viewActivity == null) return null;
        int[] at = new int[2];
        viewActivity.frameLayout.getLocationOnScreen(at);
        float d = density();
        int x = at[0] + Math.round(lastFrame.x * d), y = at[1] + Math.round(lastFrame.y * d);
        return new Rect(x, y, x + Math.round(lastFrame.width * d), y + Math.round(lastFrame.height * d));
    }

    /** The sheet went into the otter: it takes it with a small bounce when it shows again. */
    static void collapsedInto() {
        collapses++;
        bounceOnShow = true;
        if (view != null) {
            view.setScaleX(1f);
            view.setScaleY(1f);
        }
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                update();
                if (shown && view != null) {
                    bounceOnShow = false;
                    view.bounce();
                }
            }
        }, 60);
    }

    // MARK: - Debug remote (RelayAgentDebug op otter; setup only)

    static JsonObject debugState() {
        JsonObject o = new JsonObject();
        o.addProperty("enabled", isEnabled());
        o.addProperty("visible", view != null && shown && view.getVisibility() == View.VISIBLE);
        o.addProperty("whyHidden", whyHidden);
        o.addProperty("mood", view != null ? view.mood.raw : MOODS.mood(SystemClock.uptimeMillis()).raw);
        o.addProperty("forced", MOODS.forced != null ? MOODS.forced.raw : "");
        RelayOtterMood.Strip strip = MOODS.strip();
        o.addProperty("strip", strip != null ? strip.name().toLowerCase() : "");
        o.addProperty("typing", MOODS.typing());
        o.addProperty("corner", place().corner.raw);
        o.addProperty("tucked", place().tucked);
        // OTTE-015: where it sits now (a chat lifts a bottom corner to the top without saving it).
        o.addProperty("placedCorner", placed().corner.raw);
        o.addProperty("inChat", chatArea != null);
        o.addProperty("chatDragged", CHAT_VISIT.draggedThisVisit());
        if (chatArea != null) o.addProperty("chatHeaderBottom", chatArea[2]);
        o.addProperty("scale", scale());
        o.addProperty("bot", bot != null ? bot.title : "");
        o.addProperty("looping", view != null && view.looping);
        o.addProperty("collapses", collapses);
        o.addProperty("menuUp", menuUp);
        if (lastFrame != null) {
            JsonObject f = new JsonObject();
            f.addProperty("x", lastFrame.x);
            f.addProperty("y", lastFrame.y);
            f.addProperty("w", lastFrame.width);
            f.addProperty("h", lastFrame.height);
            o.add("frame", f);
        }
        if (view != null) {
            JsonObject now = new JsonObject();
            now.addProperty("x", view.getTranslationX() / density());
            now.addProperty("y", view.getTranslationY() / density());
            now.addProperty("alpha", view.getAlpha());
            o.add("drawnAt", now);
        }
        if (lastBounds != null) {
            JsonObject b = new JsonObject();
            b.addProperty("top", lastBounds.top);
            b.addProperty("bottomLeft", lastBounds.bottomLeft);
            b.addProperty("bottomRight", lastBounds.bottomRight);
            b.addProperty("width", lastBounds.size.width);
            b.addProperty("height", lastBounds.size.height);
            o.add("bounds", b);
        }
        JsonArray obs = new JsonArray();
        for (RelayOtterGeometry.Rect r : lastObstructions) obs.add(r.toString());
        o.add("obstructions", obs);
        o.addProperty("sheetInFront", RelayAgentSheet.isInFront());
        return o;
    }

    static void debugPlace(Corner corner, boolean tucked) {
        savePlace(new Place(corner, tucked));
        if (view != null) view.setTucked(tucked);
        update();
    }

    static void debugMood(RelayOtterMood mood) {
        MOODS.forced = mood;
        update();
    }

    static void debugReset() {
        MOODS.forced = null;
        savePlace(Place.INITIAL);
        CHAT_VISIT.reset();
        saveScale(1f);
        prefs().edit().putBoolean("enabled", RelayOtterGeometry.Defaults.ENABLED).apply();
        leaving = false;
        update();
        RelayAgentSheet.otterSettingChanged();
    }
}
