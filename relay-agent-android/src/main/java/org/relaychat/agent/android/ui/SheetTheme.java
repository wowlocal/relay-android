package org.relaychat.agent.android.ui;

import android.content.Context;
import android.util.TypedValue;

/** The colours of the agent's cards and bar (Relay: Telegram's action sheet and theme keys; iOS AgentSheetTheme). */
public final class SheetTheme {
    public final int card;
    public final int separator;
    public final int accent;
    public final int primaryText;
    public final int secondaryText;
    public final int destructive;
    public final int barBackground;
    public final int barText;

    public SheetTheme(int card, int separator, int accent, int primaryText, int secondaryText, int destructive, int barBackground, int barText) {
        this.card = card;
        this.separator = separator;
        this.accent = accent;
        this.primaryText = primaryText;
        this.secondaryText = secondaryText;
        this.destructive = destructive;
        this.barBackground = barBackground;
        this.barText = barText;
    }

    /** Light defaults for hosts without a theme. */
    public static SheetTheme fallback() {
        return new SheetTheme(0xFFFFFFFF, 0x1F000000, 0xFF2AABEE, 0xFF000000, 0xFF8A8A8E, 0xFFE53935, 0xF0202124, 0xFFFFFFFF);
    }

    static int dp(Context context, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }
}
