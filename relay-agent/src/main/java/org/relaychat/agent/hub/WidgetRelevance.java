package org.relaychat.agent.hub;

/**
 * The relevance hook (docs relay-nav-activity-hub.md §5.2; iOS {@code RelayWidgetRelevance}): asked per widget whether
 * it shows now and how it ranks. Hidden widgets are skipped in the panel; the score orders only the widgets the person
 * has not moved ({@link HubLayout}). No engine here: {@link #DEFAULT} says visible, no score. Implementations are
 * cheap, pure and safe on any thread (they are asked under the Hub's lock).
 */
public interface WidgetRelevance {
    /** The answer for one widget now. */
    final class Verdict {
        public final boolean visible;
        /** Higher first; null: no score (ordered after scored widgets). */
        public final Double score;
        /** Wall ms the answer may change (the UI asks again then); null: not before something else changes. */
        public final Long recheckAt;
        /** Why, for the debug state; may be null. */
        public final String reason;

        public Verdict(boolean visible, Double score, Long recheckAt, String reason) {
            this.visible = visible;
            this.score = score;
            this.recheckAt = recheckAt;
            this.reason = reason;
        }

        public static final Verdict VISIBLE = new Verdict(true, null, null, null);
    }

    /** The verdict for {@code w} at wall {@code nowMs}; null reads as {@link Verdict#VISIBLE}. */
    Verdict judge(HubWidget w, long nowMs);

    /** Always visible, no score. */
    WidgetRelevance DEFAULT = new WidgetRelevance() {
        @Override
        public Verdict judge(HubWidget w, long nowMs) {
            return Verdict.VISIBLE;
        }
    };
}
