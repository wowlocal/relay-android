package org.relaychat.agent.relevance;

import org.junit.Test;

import java.util.Calendar;
import java.util.TimeZone;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The "back …" label of Hidden for now (one rule and format on iOS and Android). */
public class RelevanceBackTest {
    static final TimeZone MSK = TimeZone.getTimeZone("Europe/Moscow");

    static long at(int y, int mo, int d, int h, int mi) {
        Calendar c = Calendar.getInstance(MSK);
        c.clear();
        c.set(y, mo - 1, d, h, mi);
        return c.getTimeInMillis();
    }

    @Test
    public void sameDayWithinSixDaysAndLater() {
        long now = at(2026, 12, 7, 8, 30); // Monday
        assertEquals("back at 09:00", RelevanceBack.label(at(2026, 12, 7, 9, 0), now, MSK, true, "Not now"));
        assertEquals("back at 9:00 AM", RelevanceBack.label(at(2026, 12, 7, 9, 0), now, MSK, false, "Not now"));
        assertEquals("back at 12:05 PM", RelevanceBack.label(at(2026, 12, 7, 12, 5), now, MSK, false, null));
        assertEquals("back Tue 09:00", RelevanceBack.label(at(2026, 12, 8, 9, 0), now, MSK, true, null));
        assertEquals("back Sun 11:30 PM", RelevanceBack.label(at(2026, 12, 13, 23, 30), now, MSK, false, null));
        assertEquals("back Dec 14", RelevanceBack.label(at(2026, 12, 14, 0, 0), now, MSK, true, null));
        // Across the new year: one local day.
        assertEquals("back Fri 07:00", RelevanceBack.label(at(2027, 1, 1, 7, 0), at(2026, 12, 31, 22, 0), MSK, true, null));
    }

    @Test
    public void noLabelWithoutAFutureInstantOrWhenTheReasonSaysWhen() {
        long now = at(2026, 12, 7, 8, 30);
        assertNull(RelevanceBack.label(null, now, MSK, true, null));
        assertNull(RelevanceBack.label(now, now, MSK, true, null));
        assertNull(RelevanceBack.label(at(2026, 12, 8, 7, 0), now, MSK, true, "Back on the next weekday at 07:00"));
        assertTrue(RelevanceBack.reasonHasTime("Back at 09:00"));
        assertTrue(RelevanceBack.reasonHasTime("Opens tomorrow"));
        assertTrue(RelevanceBack.reasonHasTime("Delivery on Dec 10"));
        assertTrue(RelevanceBack.reasonHasTime("again in 3 days"));
        assertTrue(RelevanceBack.reasonHasTime("after 9pm"));
        assertFalse(RelevanceBack.reasonHasTime("Bought 2 days ago"));
        assertFalse(RelevanceBack.reasonHasTime("You asked to be reminded later"));
        assertFalse(RelevanceBack.reasonHasTime("About 19 days of beans left"));
    }

    /** The shared vectors (vectors/returns.json, SPEC.md §5 "When a hidden tile returns"), as iOS RelevanceReturnTests. */
    @Test
    @SuppressWarnings("unchecked")
    public void sharedReturnVectors() throws Exception {
        java.util.Map<String, Object> doc = RelevanceVectorsTest.json("/relevance/vectors/returns.json");
        TimeZone tz = TimeZone.getTimeZone((String) doc.get("tz"));
        int n = 0;
        for (Object o : (java.util.List<Object>) doc.get("format")) {
            java.util.Map<String, Object> c = (java.util.Map<String, Object>) o;
            long now = ((Number) c.get("now")).longValue(), at = ((Number) c.get("at")).longValue();
            assertEquals(c.get("name") + " (24 h)", c.get("h24"), RelevanceBack.text(at, now, tz, true));
            assertEquals(c.get("name") + " (12 h)", c.get("h12"), RelevanceBack.text(at, now, tz, false));
            n++;
        }
        for (Object o : (java.util.List<Object>) doc.get("reasons")) {
            java.util.List<Object> c = (java.util.List<Object>) o;
            assertEquals(String.valueOf(c.get(0)), c.get(1), RelevanceBack.reasonHasTime((String) c.get(0)));
            n++;
        }
        for (Object o : (java.util.List<Object>) doc.get("back_at")) {
            final java.util.Map<String, Object> c = (java.util.Map<String, Object>) o;
            final java.util.List<Object> timeline = (java.util.List<Object>) c.get("timeline");
            Long until = c.get("until") != null ? ((Number) c.get("until")).longValue() : null;
            Long got = RelevanceBack.backAt(until, ((Number) c.get("now")).longValue(), new RelevanceBack.VerdictAt() {
                @Override
                public Relex.Verdict at(long t) {
                    java.util.Map<String, Object> hit = null;
                    for (Object e : timeline) {
                        java.util.Map<String, Object> x = (java.util.Map<String, Object>) e;
                        if (((Number) x.get("from")).longValue() <= t) hit = x;
                    }
                    if (hit == null) return null;
                    Relex.Verdict v = Relex.none();
                    v.show = Boolean.TRUE.equals(hit.get("show"));
                    v.until = hit.get("until") != null ? ((Number) hit.get("until")).longValue() : null;
                    return v;
                }
            });
            Long want = c.get("expect") != null ? ((Number) c.get("expect")).longValue() : null;
            assertEquals(String.valueOf(c.get("name")), want, got);
            n++;
        }
        assertTrue(n >= 30);
    }
}
