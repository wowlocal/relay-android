package org.relaychat.agent.policy;

/**
 * Bot text shown in Relay's own chrome (the request card, the cards, the pill, the notification): the bot is an
 * untrusted model, so its text loses bidi controls and invisible format characters (which can reorder or hide what the
 * person reads), its lines are joined, and it is capped (iOS {@code AgentText.clean}, docs/relay/AGENT-OFFSCREEN.md
 * §5.5, iOS review #9). The page's real host always stands beside it.
 */
public final class AgentText {
    /** The cap for the bot's message on the request card and in the notification (§5.5). */
    public static final int MESSAGE_MAX = 300;

    private AgentText() {
    }

    /** {@code text} without U+200B-200F, U+202A-202E, U+2060-2069, U+061C, U+FEFF; lines trimmed and joined; capped. */
    public static String clean(String text, int max) {
        if (text == null) {
            return "";
        }
        StringBuilder b = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            if ((cp >= 0x200B && cp <= 0x200F) || (cp >= 0x202A && cp <= 0x202E) || (cp >= 0x2060 && cp <= 0x2069)
                    || cp == 0x061C || cp == 0xFEFF) {
                continue;
            }
            b.appendCodePoint(cp);
        }
        StringBuilder out = new StringBuilder();
        for (String line : b.toString().split("\\r\\n|[\\n\\r\\u0085\\u2028\\u2029]")) {
            String t = line.trim();
            if (t.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(t);
        }
        String cleaned = out.toString();
        int count = cleaned.codePointCount(0, cleaned.length());
        if (max > 0 && count > max) {
            int end = cleaned.offsetByCodePoints(0, max - 1);
            cleaned = cleaned.substring(0, end) + "…";
        }
        return cleaned;
    }

    public static String clean(String text) {
        return clean(text, MESSAGE_MAX);
    }
}
