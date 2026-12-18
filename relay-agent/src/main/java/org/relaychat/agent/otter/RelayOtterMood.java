package org.relaychat.agent.otter;

/**
 * What the floating otter shows (docs/relay-otter.md, decision 6; iOS {@code RelayBrowserKit.RelayOtterMood} /
 * {@code RelayOtterMoodState}, ported with the same windows and priority): the agent's state as the app already tracks
 * it (on Android the agent pill's presence: working, attention «Нужны вы», done), the agent bot typing in its DM, and
 * its answer streaming in (Hermes streams by editing the answer post). Pure: the app feeds the inputs as they arrive and
 * asks for the mood at a time (milliseconds on any monotonic clock).
 */
public enum RelayOtterMood {
    IDLE("idle"), THINKING("thinking"), SPEAKING("speaking"), NEEDS_YOU("needsYou"), DONE("done");

    /** The id the debug remote, the accessibility value and the iOS side use. */
    public final String raw;

    RelayOtterMood(String raw) {
        this.raw = raw;
    }

    /** {@code idle|thinking|speaking|needsYou|done}; null for anything else. */
    public static RelayOtterMood parse(String raw) {
        for (RelayOtterMood m : values()) if (m.raw.equalsIgnoreCase(raw)) return m;
        return null;
    }

    /** What TalkBack and the debug state say for a mood. */
    public static String label(RelayOtterMood mood, boolean ru) {
        switch (mood) {
            case THINKING:
                return ru ? "думает" : "thinking";
            case SPEAKING:
                return ru ? "отвечает" : "answering";
            case NEEDS_YOU:
                return ru ? "нужны вы" : "needs you";
            case DONE:
                return ru ? "готово" : "done";
            case IDLE:
            default:
                return ru ? "ассистент" : "assistant";
        }
    }

    /** The agent's state strip (iOS {@code RelayAgentStrip.Kind}; Android: the agent pill's presence). */
    public enum Strip {
        WORKING, NEEDS_YOU, DONE, BACKGROUND
    }

    /** The inputs over time (iOS {@code RelayOtterMoodState}). Not thread-safe: the app feeds it on its main thread. */
    public static final class State {
        /** An answer edited within this long is being spoken. */
        public static final long SPEAKING_WINDOW_MS = 2_500;
        /** A progress post keeps the otter thinking this long (Hermes edits it every few seconds while it works). */
        public static final long PROGRESS_WINDOW_MS = 6_000;
        /** The happy bounce and its ✓. */
        public static final long DONE_DURATION_MS = 2_400;

        private Strip strip;
        private Long stripDoneAt;
        private boolean typing;
        private Long lastProgressAt;
        private Long lastAnswerAt;
        /**
         * The answer of the run going on (or just ended) that has not had its «done» yet (OTTE-013, iOS
         * {@code RelayOtterMoodState.pendingAnswerAt}): a real turn keeps working after its answer, so the 2.4 s after
         * the answer passed under «thinking» and the turn ended without the ✓.
         */
        private Long pendingAnswerAt;
        /** When the strip stopped working / needing the person, and when the bot stopped typing. */
        private Long stripEndedAt;
        private Long typingEndedAt;
        /** Debug remote only: the drawn mood is pinned (screenshots of each state). */
        public RelayOtterMood forced;

        public Strip strip() {
            return strip;
        }

        public boolean typing() {
            return typing;
        }

        public void noteStrip(Strip kind, long now) {
            boolean busy = kind == Strip.WORKING || kind == Strip.NEEDS_YOU;
            if (busy) noteActivityStarts(now);
            if (kind == Strip.DONE && strip != Strip.DONE) {
                stripDoneAt = now;
            }
            if ((strip == Strip.WORKING || strip == Strip.NEEDS_YOU) && !busy) {
                stripEndedAt = now;
            }
            strip = kind;
        }

        /** Another session (logout, login, account switch): nothing of the previous one's agent carries over (OTTE-008). */
        public void reset() {
            strip = null;
            stripDoneAt = null;
            typing = false;
            lastProgressAt = null;
            lastAnswerAt = null;
            pendingAnswerAt = null;
            stripEndedAt = null;
            typingEndedAt = null;
        }

        public void noteTyping(boolean typing) {
            this.typing = typing;
        }

        /** The typing state with its run boundaries (iOS {@code noteTyping(_:now:)}). */
        public void noteTyping(boolean typing, long now) {
            if (typing) {
                noteActivityStarts(now);
            } else if (this.typing) {
                typingEndedAt = now;
            }
            this.typing = typing;
        }

        public void noteProgress(long now) {
            noteActivityStarts(now);
            lastProgressAt = now;
        }

        public void noteAnswer(long now) {
            noteActivityStarts(now);
            lastAnswerAt = now;
            pendingAnswerAt = now;
        }

        /** Work comes in after the last run had ended: that run's answer is not this run's; this one ends with a ✓ only if it answers too. */
        private void noteActivityStarts(long now) {
            if (pendingAnswerAt != null && !busy(now)) {
                Long end = activityEnd();
                if (end != null && end <= now) pendingAnswerAt = null;
            }
        }

        private boolean busy(long now) {
            return within(lastAnswerAt, SPEAKING_WINDOW_MS, now) || thinking(now) || strip == Strip.NEEDS_YOU;
        }

        /** When the last run's signs of work end: the answer's speaking window, the progress window, the strip, typing. */
        private Long activityEnd() {
            Long end = null;
            if (lastAnswerAt != null) end = max(end, lastAnswerAt + SPEAKING_WINDOW_MS);
            if (lastProgressAt != null) end = max(end, lastProgressAt + PROGRESS_WINDOW_MS);
            if (stripEndedAt != null) end = max(end, stripEndedAt);
            if (typingEndedAt != null) end = max(end, typingEndedAt);
            return end;
        }

        private static Long max(Long a, long b) {
            return a == null || b > a ? Long.valueOf(b) : a;
        }

        private static boolean within(Long at, long window, long now) {
            if (at == null) return false;
            long elapsed = now - at;
            return elapsed >= 0 && elapsed < window;
        }

        private boolean thinking(long now) {
            return strip == Strip.WORKING || typing || within(lastProgressAt, PROGRESS_WINDOW_MS, now);
        }

        /** needsYou > speaking > thinking > done > idle. */
        public RelayOtterMood mood(long now) {
            if (forced != null) {
                return forced;
            }
            if (strip == Strip.NEEDS_YOU) {
                return NEEDS_YOU;
            }
            if (within(lastAnswerAt, SPEAKING_WINDOW_MS, now)) {
                return SPEAKING;
            }
            if (thinking(now)) {
                return THINKING;
            }
            if (within(stripDoneAt, DONE_DURATION_MS, now)) {
                return DONE;
            }
            // The run that answered has ended (the answer stopped streaming and nothing else is going on): done, once.
            Long end = pendingAnswerAt != null ? activityEnd() : null;
            if (end != null) {
                long elapsed = now - end;
                if (elapsed >= 0 && elapsed < DONE_DURATION_MS) {
                    return DONE;
                }
            }
            return IDLE;
        }

        /** When the mood changes by itself (a window ends); null when nothing timed is pending. */
        public Long nextChange(long now) {
            Long best = null;
            long[] candidates = new long[6];
            int n = 0;
            if (lastAnswerAt != null) {
                candidates[n++] = lastAnswerAt + SPEAKING_WINDOW_MS;
            }
            Long end = pendingAnswerAt != null ? activityEnd() : null;
            if (end != null) {
                candidates[n++] = end;
                candidates[n++] = end + DONE_DURATION_MS;
            }
            if (lastProgressAt != null) {
                candidates[n++] = lastProgressAt + PROGRESS_WINDOW_MS;
            }
            if (stripDoneAt != null) {
                candidates[n++] = stripDoneAt + DONE_DURATION_MS;
            }
            for (int i = 0; i < n; i++) {
                if (candidates[i] > now && (best == null || candidates[i] < best)) best = candidates[i];
            }
            return best;
        }
    }
}
