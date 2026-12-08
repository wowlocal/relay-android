package org.telegram.relay.hub;

import static org.telegram.messenger.AndroidUtilities.dp;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

import androidx.annotation.NonNull;

import org.relaychat.agent.hub.HubLayout;
import org.relaychat.agent.hub.HubTemplate;
import org.relaychat.agent.hub.HubWidget;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.Theme;

/**
 * One Hub tile in the panel (docs relay-nav-activity-hub.md §5.2): the Hub's one compact card ({@link
 * RelayHubCardPainter}, as in the chat list's inline band, 2026-12-07): an optional visual, the title, one line of
 * value from the template's fields; cards of one height, two per row unless the headline needs the row (the panel's
 * grid). Stale (older than {@code stale_after})
 * dims. A tap opens the link; a touch and hold opens the card menu. Read-only: nothing inside is interactive.
 */
@SuppressLint("ViewConstructor")
public class RelayHubTileView extends View {
    /** The template picture's height (the relevance snapshots' layout); the panel's cards are {@link RelayHubCardPainter#CARD_DP}. */
    public static final int HEIGHT_DP = 96;

    public interface Listener {
        void onTap(RelayHubTileView tile);

        void onLongPress(RelayHubTileView tile);
    }

    private final int account;
    private HubLayout.Tile tile;
    private HubTemplate model;
    private Listener listener;
    private final RelayHubCardPainter painter = new RelayHubCardPainter();
    private float pressed;
    private boolean down;
    private boolean longPressed;
    private final Runnable longPress = new Runnable() {
        @Override
        public void run() {
            longPressed = true;
            down = false;
            try {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            } catch (Exception ignore) {
            }
            invalidate();
            if (listener != null) listener.onLongPress(RelayHubTileView.this);
        }
    };

    public RelayHubTileView(Context context, int account) {
        super(context);
        this.account = account;
        setClickable(true);
        painter.onGray = true; // the panel's grey background
    }

    private boolean pinned;
    private boolean entered;

    /** Always Show (a pin): a small pin glyph in the corner (relevance §5.2). */
    public void setPinned(boolean pinned) {
        if (this.pinned != pinned) {
            this.pinned = pinned;
            invalidate();
        }
    }

    /** Entered since the last open: a small accent dot (relevance §5.3, arrivals are marked, not animated). */
    public void setEntered(boolean entered) {
        if (this.entered != entered) {
            this.entered = entered;
            painter.entered = entered;
            invalidate();
        }
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void bind(HubLayout.Tile tile) {
        this.tile = tile;
        this.model = HubTemplate.of(tile.widget);
        RelayHub hub = RelayHub.of(account);
        painter.bind(tile.widget, hub != null && tile.widget.live != null ? hub.store.liveState(tile.widget.id) : null);
        setContentDescription(painter.description(tile.widget) + (tile.stale ? ", not updated recently" : ""));
        setAlpha(tile.stale ? 0.55f : 1f);
        invalidate();
    }

    /** The card's title and value line (debug, tests). */
    public String cardTitle() {
        return painter.title;
    }

    /** A live card's title-row stamp as drawn ("14:05", "⚠ sign in"), or null (debug). */
    public String cardStamp() {
        return painter.stamp(System.currentTimeMillis());
    }

    public String cardLine() {
        return painter.line;
    }

    /** The card's headline (its value line, else its title): what decides its span. */
    String headline() {
        return painter.headline();
    }

    private String fitSpan = org.relaychat.agent.hub.HubCardGrid.HALF;

    /** The span frozen while the panel is open (a new value never moves a card under the finger), and its grid's width. */
    private String frozenSpan, frozenId;
    private double frozenGridDp = -1;

    /**
     * The span in a grid {@code gridDp} wide ({@link org.relaychat.agent.hub.HubCardGrid#HALF} or FULL): the fit's, kept
     * for this tile's widget while the panel is open (relay-hub-live.md §6: a live value that would change it takes
     * effect at the next open). A new width (a rotation) fits again.
     */
    String spanFor(double gridDp) {
        String id = tile != null ? tile.widget.id : null;
        if (frozenSpan != null && frozenGridDp == gridDp && id != null && id.equals(frozenId)) {
            fitSpan = frozenSpan;
            return fitSpan;
        }
        fitSpan = painter.span(gridDp);
        frozenSpan = fitSpan;
        frozenGridDp = gridDp;
        frozenId = id;
        return fitSpan;
    }

    /** The span the fit decided (debug): "full" when the headline does not fit half a row. */
    public String span() {
        return fitSpan;
    }

    /** The width the grid laid the card out with: "full" for a row alone (a lone half card included). */
    public String layoutSpan() {
        return painter.span;
    }

    void setSpan(String span) {
        if (!span.equals(painter.span)) {
            painter.span = span;
            invalidate();
        }
    }

    /** "icon", "spark", "bars", "ring", or "" (no visual). */
    public String visualKind() {
        return painter.visualKind();
    }

    public HubLayout.Tile tile() {
        return tile;
    }

    public HubWidget widget() {
        return tile != null ? tile.widget : null;
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        AndroidUtilities.cancelRunOnUIThread(longPress);
        down = false;
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                down = true;
                longPressed = false;
                AndroidUtilities.runOnUIThread(longPress, 450);
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (ev.getX() < -dp(10) || ev.getY() < -dp(10) || ev.getX() > getWidth() + dp(10) || ev.getY() > getHeight() + dp(10)) {
                    AndroidUtilities.cancelRunOnUIThread(longPress);
                    down = false;
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_UP:
                AndroidUtilities.cancelRunOnUIThread(longPress);
                if (down && !longPressed) {
                    playSoundEffect(android.view.SoundEffectConstants.CLICK);
                    if (listener != null) listener.onTap(this);
                }
                down = false;
                invalidate();
                return true;
            case MotionEvent.ACTION_CANCEL:
                AndroidUtilities.cancelRunOnUIThread(longPress);
                down = false;
                invalidate();
                return true;
        }
        return super.onTouchEvent(ev);
    }

    /**
     * The Hub's one card (2026-12-07: the panel draws the same compact native card as the chat list's inline band;
     * the template pictures stay for snapshots and the launcher's peek), a press scale, the Always Show pin.
     */
    @Override
    protected void onDraw(@NonNull Canvas canvas) {
        if (tile == null || model == null) return;
        float target = down ? 1f : 0f;
        if (pressed != target) {
            pressed = target > pressed ? Math.min(1f, pressed + 0.2f) : Math.max(0f, pressed - 0.2f);
            invalidate();
        }
        float scale = 1f - 0.03f * pressed;
        canvas.save();
        canvas.scale(scale, scale, getWidth() / 2f, getHeight() / 2f);
        // With a stamp, the pin sits in the title row before it (relay-hub-live.md §6); else on the corner.
        painter.pinInRow = pinned && painter.hasStamp();
        painter.draw(canvas, getWidth(), getHeight());
        if (pinned && !painter.pinInRow) {
            org.relaychat.agent.android.apps.PinMark.drawOnCorner(canvas, getWidth(), 0, dp(9), dp(2),
                    Theme.getColor(Theme.key_windowBackgroundGray), dp(1.5f));
        }
        canvas.restore();
    }
}
