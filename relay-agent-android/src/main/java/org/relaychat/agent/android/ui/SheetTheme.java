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
    /** The code box of the code sheet. */
    public final int inputBackground;
    public final int inputText;
    /** The touch-and-hold menus (Always Allow, Stop and Forget Permission). */
    public final int menuBackground;
    public final int menuText;

    public SheetTheme(int card, int separator, int accent, int primaryText, int secondaryText, int destructive, int barBackground, int barText) {
        this(card, separator, accent, primaryText, secondaryText, destructive, barBackground, barText,
                blend(card, primaryText, 0.06f), primaryText, card, primaryText);
    }

    public SheetTheme(int card, int separator, int accent, int primaryText, int secondaryText, int destructive, int barBackground, int barText,
                      int inputBackground, int inputText, int menuBackground, int menuText) {
        this.card = card;
        this.separator = separator;
        this.accent = accent;
        this.primaryText = primaryText;
        this.secondaryText = secondaryText;
        this.destructive = destructive;
        this.barBackground = barBackground;
        this.barText = barText;
        this.inputBackground = inputBackground;
        this.inputText = inputText;
        this.menuBackground = menuBackground;
        this.menuText = menuText;
    }

    /** Light defaults for hosts without a theme. */
    public static SheetTheme fallback() {
        return new SheetTheme(0xFFFFFFFF, 0x1F000000, 0xFF2AABEE, 0xFF000000, 0xFF8A8A8E, 0xFFE53935, 0xF0202124, 0xFFFFFFFF);
    }

    /** {@code a} moved towards {@code b} by {@code t} (0..1), alpha of {@code a}. */
    static int blend(int a, int b, float t) {
        int r = Math.round(((a >> 16) & 0xff) * (1 - t) + ((b >> 16) & 0xff) * t);
        int g = Math.round(((a >> 8) & 0xff) * (1 - t) + ((b >> 8) & 0xff) * t);
        int bl = Math.round((a & 0xff) * (1 - t) + (b & 0xff) * t);
        return (a & 0xff000000) | (r << 16) | (g << 8) | bl;
    }

    public static int dp(Context context, float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.getResources().getDisplayMetrics()));
    }
}
