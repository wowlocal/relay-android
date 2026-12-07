package org.relaychat.agent.helpers;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A bot check or interstitial in a hidden page (the {@code challenge} blocker): what the page shows, and whether it
 * counts. Relay never tries to get past one (the owner's rule: no bot-wall evasion); it only says so, so the app and
 * its bot learn why the page never showed what they waited for, and with {@code interactive: true} the person may
 * complete it themselves.
 *
 * <p>A page is a challenge when it holds a visible captcha frame or widget (then also {@code captcha}), or when it
 * shows little text (under {@link #LITTLE_TEXT} characters) and its main document answered 403, 429 or 503, or its
 * title or text says so ({@link #WORDING}). JavaScript checks often resolve by themselves, so it only counts
 * once it has lasted {@link #PERSIST_MS} while the call waits ({@link Watch}), or when it is there as the wait times out.
 */
public final class Challenge {
    public static final int LITTLE_TEXT = 3_000;
    public static final long PERSIST_MS = 6_000;
    /** Lower case; matched in the title and the first {@link #LITTLE_TEXT} characters of the page's text. */
    public static final String[] WORDING = {
            "just a moment", "checking your browser", "verify you are human", "are you a robot",
            "доступ ограничен", "подтвердите, что вы не робот", "antibot"
    };

    /** What the page's probe read (HiddenPage#challengeSignals). */
    public static final class Signals {
        public final int status;
        public final int textLength;
        /** The title and the start of the visible text. */
        public final String sample;
        /** A recaptcha / hcaptcha / turnstile / smartcaptcha frame or widget. */
        public final boolean captchaFrame;

        public Signals(int status, int textLength, String sample, boolean captchaFrame) {
            this.status = status;
            this.textLength = textLength;
            this.sample = sample != null ? sample : "";
            this.captchaFrame = captchaFrame;
        }
    }

    public final boolean present;
    public final boolean captcha;
    /** Why (for the log and the debug report): {@code status 403}, {@code wording "just a moment"}, {@code captcha frame}. */
    public final String why;

    private Challenge(boolean present, boolean captcha, String why) {
        this.present = present;
        this.captcha = captcha;
        this.why = why;
    }

    public static final Challenge NONE = new Challenge(false, false, null);

    public static Challenge detect(Signals s) {
        if (s == null) return NONE;
        if (s.captchaFrame) return new Challenge(true, true, "captcha frame");
        // Only a short page: a long one that mentions "доступ ограничен" is an article, not a check.
        if (s.textLength >= LITTLE_TEXT) return NONE;
        String sample = s.sample.length() > LITTLE_TEXT + 300 ? s.sample.substring(0, LITTLE_TEXT + 300) : s.sample;
        String lower = sample.toLowerCase(Locale.ROOT);
        for (String w : WORDING) {
            if (lower.contains(w)) return new Challenge(true, false, "wording \"" + w + "\"");
        }
        if (s.status == 403 || s.status == 429 || s.status == 503) {
            return new Challenge(true, false, "status " + s.status + " with little text");
        }
        return NONE;
    }

    /** {@code challenge}, and {@code captcha} for a captcha frame. */
    public List<String> blockers() {
        List<String> out = new ArrayList<String>();
        if (!present) return out;
        out.add("challenge");
        if (captcha) out.add("captcha");
        return out;
    }

    /** Whether a challenge has lasted long enough to count, as the call waits (a monotonic clock's ms). */
    public static final class Watch {
        private long since = -1;
        private Challenge last = NONE;

        public void observe(Challenge c, long nowMs) {
            if (c == null || !c.present) {
                since = -1;
                last = NONE;
                return;
            }
            if (since < 0) since = nowMs;
            last = c;
        }

        public boolean persisted(long nowMs) {
            return since >= 0 && nowMs - since >= PERSIST_MS;
        }

        public Challenge last() {
            return last;
        }

        public void reset() {
            since = -1;
            last = NONE;
        }
    }

    /** Adds {@code more} to {@code list} without repeats. */
    public static List<String> union(List<String> list, List<String> more) {
        List<String> out = new ArrayList<String>(list != null ? list : new ArrayList<String>());
        if (more != null) {
            for (String s : more) if (!out.contains(s)) out.add(s);
        }
        return out;
    }
}
