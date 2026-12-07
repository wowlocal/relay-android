package org.relaychat.agent.hub;

import java.util.HashMap;
import java.util.Map;

/**
 * Whether a Hub card's headline fits a half-width card (option B, owner 2026-12-07; the same rule on iOS:
 * RelayHubCardFit, reference infra/relay-browser/hub/card_vectors.py). The headline (the value line, else the title,
 * drawn in the value's style) is measured with a shared width table, not the platform's font, so both platforms decide
 * alike: per code point the table's value in 1/1000 em at {@link #FONT_SIZE}, else zero-width marks 0, emoji
 * {@link #EMOJI_UNITS}, anything else {@link #DEFAULT_UNITS}. A headline that does not fit takes the whole row (one
 * line still). Grid widths are dp, possibly fractional ({@code px / density}). Pure.
 */
public final class HubCardFit {
    public static final int FONT_SIZE = 15;
    public static final int GAP = 8;
    public static final int CARD = 56;
    public static final int PADDING = 12;
    /** The visual's slot on a half card (34 on a full card; the fit always reserves this one). */
    public static final int VISUAL = 30;
    public static final int VISUAL_FULL = 34;
    public static final int VISUAL_GAP = 10;
    public static final int EMOJI_UNITS = 1400;
    public static final int DEFAULT_UNITS = 1000;

    private static final int[][] ZERO = {{0x0300, 0x036F}, {0x200B, 0x200F}, {0x2060, 0x2064}, {0xFE00, 0xFE0F}, {0x1F3FB, 0x1F3FF}, {0xE0000, 0xE007F}};
    private static final int[][] EMOJI = {{0x1F000, 0x1FAFF}, {0x2600, 0x27BF}, {0x2B00, 0x2BFF}};
    private static final Map<Integer, Integer> TABLE = new HashMap<Integer, Integer>();

    static {
        for (int i = 0; i < HubCardWidths.CHARS.length(); i++) {
            TABLE.put((int) HubCardWidths.CHARS.charAt(i), HubCardWidths.EM[i]);
        }
    }

    private HubCardFit() {
    }

    /** The embedded table's characters and widths (tests compare them with the vectors). */
    public static String tableChars() {
        return HubCardWidths.CHARS;
    }

    public static int[] tableEm() {
        return HubCardWidths.EM.clone();
    }

    /** The text's width in 1/1000 em, summed over code points. */
    public static int units(String text) {
        if (text == null) return 0;
        int total = 0;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            Integer w = TABLE.get(cp);
            if (w != null) total += w;
            else if (in(ZERO, cp)) total += 0;
            else if (in(EMOJI, cp)) total += EMOJI_UNITS;
            else total += DEFAULT_UNITS;
        }
        return total;
    }

    /** The headline's room on a half card of a {@code grid} dp wide grid: floor((grid − 8) / 2) − 24 (− 40 with a visual). */
    public static int halfText(double grid, boolean visual) {
        return (int) Math.floor((grid - GAP) / 2) - 2 * PADDING - (visual ? VISUAL + VISUAL_GAP : 0);
    }

    /** The headline fits a half card: units * 15 <= halfText * 1000. */
    public static boolean fitsHalf(String text, double grid, boolean visual) {
        return (long) units(text) * FONT_SIZE <= (long) halfText(grid, visual) * 1000L;
    }

    /** The card's headline: its value line, else its title. */
    public static String headline(String title, String line) {
        return line != null && !line.isEmpty() ? line : (title != null ? title : "");
    }

    /** {@link HubCardGrid#HALF} or {@link HubCardGrid#FULL} for a card's headline. */
    public static String span(String headline, double grid, boolean visual) {
        return fitsHalf(headline, grid, visual) ? HubCardGrid.HALF : HubCardGrid.FULL;
    }

    private static boolean in(int[][] ranges, int cp) {
        for (int[] r : ranges) {
            if (cp >= r[0] && cp <= r[1]) return true;
        }
        return false;
    }
}
