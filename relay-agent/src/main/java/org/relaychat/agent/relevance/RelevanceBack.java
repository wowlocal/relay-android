package org.relaychat.agent.relevance;

import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Pattern;

/**
 * The "back …" of a hidden tile (Hidden for now, Apps and Hub; same rule as iOS {@code RelevanceBack}): shown only for
 * the instant the tile really comes back ({@link RelevanceEngine#backAt}), never for a mere re-check, and left out when
 * the reason already names a time. One format: the same local day "back at 09:00", within six days "back Tue 09:00",
 * later "back Dec 10"; 24 h or 12 h ("9:00 AM") as the device is set; English names (the UI's language).
 */
public final class RelevanceBack {
    private RelevanceBack() {
    }

    private static final String[] DAYS = {"Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"};
    private static final String[] MONTHS = {"Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};

    /** A reason that already says when: a clock time, a weekday or day word, a month and day, "in N minutes/hours/days". */
    static final Pattern TIME_IN_REASON = Pattern.compile(
            "\\b\\d{1,2}[:.]\\d{2}\\b"
                    + "|\\b\\d{1,2}\\s?(am|pm|a\\.m\\.|p\\.m\\.)"
                    + "|\\b(today|tonight|tomorrow|monday|tuesday|wednesday|thursday|friday|saturday|sunday|weekday|weekend|midnight|noon)\\b"
                    + "|\\b(jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)[a-z]*\\.?\\s+\\d{1,2}\\b"
                    + "|\\bin\\s+\\d+\\s*(min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days|week|weeks)\\b",
            Pattern.CASE_INSENSITIVE);

    /** Weekday abbreviations, case-sensitive ("arriving Tue" names a time, "sat down" does not). */
    static final Pattern WEEKDAY_ABBREVIATION = Pattern.compile("\\b(Mon|Tue|Tues|Wed|Thu|Thur|Thurs|Fri|Sat|Sun)\\b");

    public static boolean reasonHasTime(String reason) {
        return reason != null && (TIME_IN_REASON.matcher(reason).find() || WEEKDAY_ABBREVIATION.matcher(reason).find());
    }

    /** How far ahead {@link #backAt} looks (30 days, inclusive) and how many verdicts it follows. */
    public static final long HORIZON_MS = 30L * 86_400_000L;
    public static final int STEPS = 12;

    /** A target's verdict at an instant (pure). */
    public interface VerdictAt {
        Relex.Verdict at(long t);
    }

    /**
     * The instant a hidden tile really shows again: from {@code until}, the first re-check whose verdict shows it; null
     * when {@code until} is absent or past, when a verdict at t has no later re-check, beyond 30 days, or after 12
     * verdicts (only an event brings it back then).
     */
    public static Long backAt(Long until, long now, VerdictAt verdictAt) {
        if (until == null || until <= now) return null;
        long t = until;
        for (int i = 0; i < STEPS && t <= now + HORIZON_MS; i++) {
            Relex.Verdict v = verdictAt.at(t);
            if (v == null) return null;
            if (v.show) return t;
            if (v.until == null || v.until <= t) return null;
            t = v.until;
        }
        return null;
    }

    /** The "back …" text alone (null when {@code at} is absent or not after now). */
    public static String text(Long at, long now, TimeZone zone, boolean is24h) {
        return label(at, now, zone, is24h, null);
    }

    /** The label, or null (no return instant, already past, or the reason names the time). */
    public static String label(Long backAt, long now, TimeZone zone, boolean is24h, String reason) {
        if (backAt == null || backAt <= now || reasonHasTime(reason)) return null;
        long days = localDay(backAt, zone) - localDay(now, zone);
        Calendar c = Calendar.getInstance(zone, Locale.US);
        c.setTimeInMillis(backAt);
        String time = time(c, is24h);
        if (days == 0) return "back at " + time;
        if (days <= 6) return "back " + DAYS[c.get(Calendar.DAY_OF_WEEK) - 1] + " " + time;
        return "back " + MONTHS[c.get(Calendar.MONTH)] + " " + c.get(Calendar.DAY_OF_MONTH);
    }

    /** Days since the epoch on the local calendar. */
    static long localDay(long ms, TimeZone zone) {
        long local = ms + zone.getOffset(ms);
        return local >= 0 ? local / 86_400_000L : (local - 86_399_999L) / 86_400_000L;
    }

    static String time(Calendar c, boolean is24h) {
        int h = c.get(Calendar.HOUR_OF_DAY), m = c.get(Calendar.MINUTE);
        if (is24h) return String.format(Locale.US, "%02d:%02d", h, m);
        int h12 = h % 12 == 0 ? 12 : h % 12;
        return String.format(Locale.US, "%d:%02d %s", h12, m, h < 12 ? "AM" : "PM");
    }
}
