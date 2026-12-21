package org.relaychat.agent.otter;

import org.junit.Test;
import org.relaychat.agent.control.SettingsCatalog;
import org.relaychat.agent.otter.RelayOtterGeometry.Bounds;
import org.relaychat.agent.otter.RelayOtterGeometry.Corner;
import org.relaychat.agent.otter.RelayOtterGeometry.Place;
import org.relaychat.agent.otter.RelayOtterGeometry.Rect;
import org.relaychat.agent.otter.RelayOtterGeometry.Release;
import org.relaychat.agent.otter.RelayOtterGeometry.Size;

import java.util.Arrays;
import java.util.Collections;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The floating otter (docs/relay-otter.md, OTTER-F1…F4, F10, F11; iOS {@code RelayOtterTests.swift}, the same cases and
 * numbers): Telegram's PiP corners and flings plus the bottom limit per side, the moods, and the setting in the catalog.
 */
public class RelayOtterTest {
    /** An iPhone 17 Pro-like overlay: 402×874, status bar 62 (+44 navigation bar), the floating tab bar's top at 780. */
    private static final Bounds BOUNDS = new Bounds(new Size(402, 874), 106, 0, 0, 780, 780);
    private static final Size SIZE = new Size(124, 136);

    private static Release rel(float cx, float cy, float vx, float vy) {
        return RelayOtterGeometry.release(cx, cy, vx, vy, BOUNDS);
    }

    private static Release r(Corner c, boolean tuck) {
        return new Release(c, tuck);
    }

    // MARK: - Geometry

    @Test
    public void windowSizes() {
        // rc-3 defaults (RelayOtterGeometry.Defaults): about 25 % smaller than the first 124x136 / 148x162.
        assertEquals(new Size(96, 104), RelayOtterGeometry.windowSize(false, 1f));
        assertEquals(new Size(112, 122), RelayOtterGeometry.windowSize(true, 1f));
        assertEquals(new Size(125, 135), RelayOtterGeometry.windowSize(false, 1.3f));
        assertEquals(new Size(77, 83), RelayOtterGeometry.windowSize(false, 0.8f));
        // The pinch is clamped.
        assertEquals(RelayOtterGeometry.windowSize(false, 1.3f), RelayOtterGeometry.windowSize(false, 3f));
        assertEquals(RelayOtterGeometry.windowSize(false, 0.8f), RelayOtterGeometry.windowSize(false, 0.1f));
    }

    @Test
    public void cornerFrames() {
        Rect tr = RelayOtterGeometry.frame(new Place(Corner.TOP_RIGHT, false), SIZE, BOUNDS);
        assertEquals(new Rect(402 - 4 - 124, 110, 124, 136), tr);
        Rect bl = RelayOtterGeometry.frame(new Place(Corner.BOTTOM_LEFT, false), SIZE, BOUNDS);
        assertEquals(new Rect(4, 780 - 4 - 136, 124, 136), bl);
        // Above the tab bar: the window's bottom never passes the limit.
        assertTrue(bl.maxY() <= BOUNDS.bottomLeft - RelayOtterGeometry.MARGIN);
    }

    @Test
    public void safeInsetsOnEachSide() {
        Bounds b = BOUNDS.withInsets(59, 84);
        assertEquals(63f, RelayOtterGeometry.frame(new Place(Corner.TOP_LEFT, false), SIZE, b).minX(), 0f);
        assertEquals(402f - 88f, RelayOtterGeometry.frame(new Place(Corner.TOP_RIGHT, false), SIZE, b).maxX(), 0f);
    }

    @Test
    public void tuckedLeavesFortyPoints() {
        Rect left = RelayOtterGeometry.frame(new Place(Corner.TOP_LEFT, true), SIZE, BOUNDS);
        assertEquals(4f + 40f, left.maxX(), 0f);
        Rect right = RelayOtterGeometry.frame(new Place(Corner.BOTTOM_RIGHT, true), SIZE, BOUNDS);
        assertEquals(402f - 4f - 40f, right.minX(), 0f);
        assertEquals(780f - 4f, right.maxY(), 0f);
    }

    @Test
    public void hiddenIsOffTheSide() {
        Rect f = RelayOtterGeometry.frame(Place.INITIAL, SIZE, BOUNDS, true);
        assertTrue(f.minX() >= 402);
        Rect l = RelayOtterGeometry.frame(new Place(Corner.BOTTOM_LEFT, false), SIZE, BOUNDS, true);
        assertTrue(l.maxX() <= 0);
    }

    /** The composer on the right side only (a tablet's split): only a right-side window moves up. */
    @Test
    public void bottomPerSide() {
        Bounds b = BOUNDS.withBottoms(780, 500);
        Rect bl = RelayOtterGeometry.frame(new Place(Corner.BOTTOM_LEFT, false), SIZE, b);
        Rect br = RelayOtterGeometry.frame(new Place(Corner.BOTTOM_RIGHT, false), SIZE, b);
        assertEquals(776f, bl.maxY(), 0f);
        assertEquals(496f, br.maxY(), 0f);
    }

    @Test
    public void noRoomKeepsTheTop() {
        Bounds b = BOUNDS.withBottoms(780, 200);
        assertFalse(RelayOtterGeometry.hasRoom(Corner.BOTTOM_RIGHT, SIZE, b));
        assertTrue(RelayOtterGeometry.hasRoom(Corner.BOTTOM_LEFT, SIZE, b));
        Rect br = RelayOtterGeometry.frame(new Place(Corner.BOTTOM_RIGHT, false), SIZE, b);
        assertEquals(110f, br.minY(), 0f);
    }

    @Test
    public void releaseWithoutVelocityPicksTheQuarter() {
        assertEquals(r(Corner.TOP_LEFT, false), rel(80, 200, 0, 0));
        assertEquals(r(Corner.TOP_RIGHT, false), rel(300, 200, 0, 0));
        assertEquals(r(Corner.BOTTOM_LEFT, false), rel(80, 700, 0, 0));
        assertEquals(r(Corner.BOTTOM_RIGHT, false), rel(300, 700, 0, 0));
        // Slow (under 500/s): still the quarter.
        assertEquals(r(Corner.TOP_RIGHT, false), rel(300, 200, -300, 0));
    }

    /** The PiP's sectors: from the top right, thrown left → top left, down → bottom right, down-left → bottom left, right → tucked. */
    @Test
    public void flingsFromTopRight() {
        assertEquals(r(Corner.TOP_LEFT, false), rel(300, 200, -1200, 0));
        assertEquals(r(Corner.BOTTOM_RIGHT, false), rel(300, 200, 0, 1200));
        assertEquals(r(Corner.BOTTOM_LEFT, false), rel(300, 200, -900, 900));
        assertEquals(r(Corner.TOP_RIGHT, true), rel(300, 200, 1200, 0));
    }

    @Test
    public void flingsFromBottomLeft() {
        assertEquals(r(Corner.TOP_LEFT, false), rel(80, 700, 0, -1200));
        assertEquals(r(Corner.BOTTOM_RIGHT, false), rel(80, 700, 1200, 0));
        assertEquals(r(Corner.TOP_RIGHT, false), rel(80, 700, 900, -900));
        assertEquals(r(Corner.BOTTOM_LEFT, true), rel(80, 700, -1200, 0));
    }

    /** Android only: the other two corners' sectors too (the iOS port's cases above cover two of four). */
    @Test
    public void flingsFromTopLeftAndBottomRight() {
        // A little upward: an exactly horizontal throw is the PiP's 0°, on the open boundary of its sector.
        assertEquals(r(Corner.TOP_RIGHT, false), rel(80, 200, 1200, -100));
        assertEquals(r(Corner.BOTTOM_LEFT, false), rel(80, 200, 0, 1200));
        assertEquals(r(Corner.BOTTOM_RIGHT, false), rel(80, 200, 900, 900));
        assertEquals(r(Corner.TOP_LEFT, true), rel(80, 200, -1200, 0));
        assertEquals(r(Corner.TOP_RIGHT, false), rel(300, 700, 0, -1200));
        assertEquals(r(Corner.BOTTOM_LEFT, false), rel(300, 700, -1200, 0));
        assertEquals(r(Corner.TOP_LEFT, false), rel(300, 700, -900, -900));
        assertEquals(r(Corner.BOTTOM_RIGHT, true), rel(300, 700, 1200, 0));
    }

    @Test
    public void letGoPastTheEdgeTucks() {
        assertEquals(r(Corner.TOP_LEFT, true), rel(-10, 200, 0, 0));
        assertEquals(r(Corner.BOTTOM_RIGHT, true), rel(420, 700, 0, 0));
        assertEquals(Boolean.TRUE, RelayOtterGeometry.dragEdgeIsLeft(-1, 402));
        assertEquals(Boolean.FALSE, RelayOtterGeometry.dragEdgeIsLeft(403, 402));
        assertNull(RelayOtterGeometry.dragEdgeIsLeft(200, 402));
    }

    /** The bottom limit reads only what is under the window's side. */
    @Test
    public void topLimitClearsTheSearchFieldAndFolderTabs() {
        Rect search = new Rect(11, 110, 388, 39);
        Rect tabs = new Rect(0, 155, 411, 44);
        float[] right = RelayOtterGeometry.span(false, 96, new Size(411, 914), 0, 0);
        assertEquals(199f, RelayOtterGeometry.topLimit(right[0], right[1], Arrays.asList(search, tabs), 108, 457), 0f);
        // Scrolled away under the action bar, beside the window, or down the page: the action bar's limit stays.
        assertEquals(108f, RelayOtterGeometry.topLimit(right[0], right[1],
                Arrays.asList(new Rect(11, 60, 388, 39), new Rect(0, 155, 200, 44), new Rect(0, 600, 411, 44)), 108, 457), 0f);
        assertEquals(108f, RelayOtterGeometry.topLimit(right[0], right[1], Collections.<Rect>emptyList(), 108, 457), 0f);
    }

    @Test
    public void bottomLimitPerSpan() {
        Rect tabBar = new Rect(20, 790, 362, 64);
        Rect composer = new Rect(420, 1200, 600, 60);
        Rect keyboard = new Rect(0, 900, 1024, 400);
        Size tablet = new Size(1024, 1366);
        float[] left = RelayOtterGeometry.span(true, 148, tablet, 0, 0);
        float[] right = RelayOtterGeometry.span(false, 148, tablet, 0, 0);
        assertEquals(790f, RelayOtterGeometry.bottomLimit(left[0], left[1], Arrays.asList(tabBar, composer), 1346), 0f);
        assertEquals(1200f, RelayOtterGeometry.bottomLimit(right[0], right[1], Arrays.asList(tabBar, composer), 1346), 0f);
        assertEquals(900f, RelayOtterGeometry.bottomLimit(right[0], right[1], Arrays.asList(tabBar, composer, keyboard), 1346), 0f);
        // Empty and off-screen rects do not count.
        assertEquals(1346f, RelayOtterGeometry.bottomLimit(right[0], right[1],
                Arrays.asList(new Rect(0, 0, 0, 0), new Rect(0, 2000, 1024, 10)), 1346), 0f);
        assertEquals(1346f, RelayOtterGeometry.bottomLimit(right[0], right[1], Collections.<Rect>emptyList(), 1346), 0f);
    }

    @Test
    public void cornerIds() {
        for (Corner c : Corner.values()) assertEquals(c, Corner.parse(c.raw));
        assertNull(Corner.parse("middle"));
        // rc-3 default: bottom right, above the bottom limit (the tab bar here), far from the search field.
        assertEquals(Corner.BOTTOM_RIGHT, Place.INITIAL.corner);
        assertFalse(Place.INITIAL.tucked);
        Rect f = RelayOtterGeometry.frame(Place.INITIAL, RelayOtterGeometry.windowSize(false, 1f), BOUNDS);
        assertEquals(398f, f.maxX(), 0f);
        assertEquals(776f, f.maxY(), 0f);
        assertTrue(f.minY() > BOUNDS.top + 300);
    }

    // MARK: - In a chat (OTTE-015)

    /** A chat's header under the action bar: a pinned message panel, its bottom at 160. */
    private static final float HEADER = 160f;

    @Test
    public void chatLiftsABottomCornerToTheSameSidesTopBelowTheHeader() {
        assertEquals(new Place(Corner.TOP_LEFT, false), RelayOtterGeometry.inChat(new Place(Corner.BOTTOM_LEFT, false)));
        assertEquals(new Place(Corner.TOP_RIGHT, false), RelayOtterGeometry.inChat(Place.INITIAL));
        // Tucked is not lifted (only its pull tab is on screen; iOS skips the visit when tucked).
        assertEquals(new Place(Corner.BOTTOM_RIGHT, true), RelayOtterGeometry.inChat(new Place(Corner.BOTTOM_RIGHT, true)));
        assertEquals(new Place(Corner.BOTTOM_LEFT, true), RelayOtterGeometry.inChat(new Place(Corner.BOTTOM_LEFT, true)));
        Bounds chat = BOUNDS.withTop(RelayOtterGeometry.chatTop(BOUNDS.top, HEADER));
        Size size = RelayOtterGeometry.windowSize(false, 1f);
        Rect f = RelayOtterGeometry.frame(RelayOtterGeometry.inChat(new Place(Corner.BOTTOM_LEFT, false)), size, chat);
        assertEquals(new Rect(4, HEADER + 4, 96, 104), f);
        // Clear of the newest rows over the composer (the bottom limit), at every pinch scale.
        for (float s : new float[]{0.8f, 1f, 1.3f}) {
            Rect g = RelayOtterGeometry.frame(RelayOtterGeometry.inChat(Place.INITIAL), RelayOtterGeometry.windowSize(false, s), chat);
            assertEquals(HEADER + 4, g.minY(), 0f);
            assertEquals(398f, g.maxX(), 0f);
            assertTrue(g.maxY() < chat.bottomRight - 300);
        }
        // Never above the action bar: a header not laid out yet (0) keeps the usual top.
        assertEquals(BOUNDS.top, RelayOtterGeometry.chatTop(BOUNDS.top, 0f), 0f);
    }

    @Test
    public void chatKeepsATopCorner() {
        for (Corner c : new Corner[]{Corner.TOP_LEFT, Corner.TOP_RIGHT}) {
            for (boolean tucked : new boolean[]{false, true}) {
                Place p = new Place(c, tucked);
                assertEquals(p, RelayOtterGeometry.inChat(p));
            }
        }
    }

    @Test
    public void leavingTheChatRestoresTheSavedCorner() {
        RelayOtterGeometry.ChatVisit visit = new RelayOtterGeometry.ChatVisit();
        Place saved = new Place(Corner.BOTTOM_LEFT, false);
        visit.onScreen(null);
        assertEquals(saved, visit.place(saved));
        visit.onScreen(7); // a chat comes to the front
        assertTrue(visit.inChat());
        assertEquals(new Place(Corner.TOP_LEFT, false), visit.place(saved));
        visit.onScreen(7); // the 4 Hz update, a dialog over it: the same visit
        assertEquals(new Place(Corner.TOP_LEFT, false), visit.place(saved));
        visit.onScreen(null); // back to the list: the first update without the chat may be a transient one
        visit.onScreen(null); // the second ends the visit
        assertFalse(visit.inChat());
        assertEquals(saved, visit.place(saved));
        // The default corner, untouched by any of it.
        assertEquals(Corner.BOTTOM_RIGHT, Place.INITIAL.corner);
        visit.onScreen(8);
        assertEquals(new Place(Corner.TOP_RIGHT, false), visit.place(Place.INITIAL));
    }

    @Test
    public void aDragInTheChatWinsForThatVisit() {
        RelayOtterGeometry.ChatVisit visit = new RelayOtterGeometry.ChatVisit();
        visit.onScreen(7);
        // Lifted to the top right, the person drags it back down: their drop (saved, as every drag) stays.
        Place dropped = new Place(Corner.BOTTOM_RIGHT, false);
        visit.dragged();
        assertTrue(visit.draggedThisVisit());
        assertEquals(dropped, visit.place(dropped));
        visit.onScreen(7);
        assertEquals(dropped, visit.place(dropped));
        // Another chat (opened from this one) is a new visit: lifted again.
        visit.onScreen(9);
        assertFalse(visit.draggedThisVisit());
        assertEquals(new Place(Corner.TOP_RIGHT, false), visit.place(dropped));
        // A drag off a chat marks nothing.
        visit.onScreen(null);
        visit.onScreen(null);
        visit.dragged();
        assertFalse(visit.draggedThisVisit());
        visit.onScreen(7);
        assertEquals(new Place(Corner.TOP_LEFT, false), visit.place(new Place(Corner.BOTTOM_LEFT, false)));
        visit.reset();
        assertFalse(visit.inChat());
    }

    /** The agent sheet over the chat closes: one update with no chat in front is not a leave (the drag is kept). */
    @Test
    public void oneUpdateWithoutTheChatKeepsTheVisit() {
        RelayOtterGeometry.ChatVisit visit = new RelayOtterGeometry.ChatVisit();
        Place dropped = new Place(Corner.BOTTOM_LEFT, false);
        visit.onScreen(7);
        visit.dragged();
        visit.onScreen(null); // transient: still the same visit, nothing moves
        assertTrue(visit.inChat());
        assertTrue(visit.draggedThisVisit());
        assertEquals(dropped, visit.place(dropped));
        visit.onScreen(7);
        assertTrue(visit.draggedThisVisit());
        assertEquals(dropped, visit.place(dropped));
        // Undragged, a transient null keeps the lift too (no bob down and up).
        RelayOtterGeometry.ChatVisit lifted = new RelayOtterGeometry.ChatVisit();
        lifted.onScreen(7);
        lifted.onScreen(null);
        assertEquals(new Place(Corner.TOP_LEFT, false), lifted.place(dropped));
        // A transient null then another chat: a new visit.
        visit.onScreen(null);
        visit.onScreen(9);
        assertFalse(visit.draggedThisVisit());
        assertEquals(new Place(Corner.TOP_LEFT, false), visit.place(dropped));
    }

    // MARK: - Moods

    private static final long T0 = 1_800_000_000_000L;

    @Test
    public void idleByDefault() {
        RelayOtterMood.State s = new RelayOtterMood.State();
        assertEquals(RelayOtterMood.IDLE, s.mood(T0));
        assertNull(s.nextChange(T0));
    }

    @Test
    public void stripDrivesThinkingAndNeedsYou() {
        RelayOtterMood.State s = new RelayOtterMood.State();
        s.noteStrip(RelayOtterMood.Strip.WORKING, T0);
        assertEquals(RelayOtterMood.THINKING, s.mood(T0));
        s.noteStrip(RelayOtterMood.Strip.NEEDS_YOU, T0);
        assertEquals(RelayOtterMood.NEEDS_YOU, s.mood(T0));
        // «Нужны вы» wins over everything, even a streaming answer.
        s.noteAnswer(T0);
        assertEquals(RelayOtterMood.NEEDS_YOU, s.mood(T0));
    }

    /** OTTE-007: the agent's run ends with its page left open and idle: thinking stops; the answered run is done once. */
    @Test
    public void workEndingWithItsAnswerIsDoneThenIdle() {
        RelayOtterMood.State s = new RelayOtterMood.State();
        s.noteStrip(RelayOtterMood.Strip.WORKING, T0);
        assertEquals(RelayOtterMood.THINKING, s.mood(T0 + 1_000));
        s.noteAnswer(T0 + 8_000);
        s.noteStrip(null, T0 + 10_000);
        assertEquals(RelayOtterMood.DONE, s.mood(T0 + 10_600));
        assertEquals(RelayOtterMood.IDLE, s.mood(T0 + 10_500 + RelayOtterMood.State.DONE_DURATION_MS + 100));
        // A run without an answer ends without a ✓ (as iOS).
        RelayOtterMood.State quiet = new RelayOtterMood.State();
        quiet.noteStrip(RelayOtterMood.Strip.WORKING, T0);
        quiet.noteStrip(null, T0 + 5_000);
        assertEquals(RelayOtterMood.IDLE, quiet.mood(T0 + 5_100));
    }

    /** OTTE-013 (iOS RelayOtterTests.aTurnThatWorksOnAfterItsAnswerEndsDone): «done» once when the answering turn ends. */
    @Test
    public void aTurnThatWorksOnAfterItsAnswerEndsDone() {
        RelayOtterMood.State s = new RelayOtterMood.State();
        s.noteTyping(true, T0);
        s.noteStrip(RelayOtterMood.Strip.WORKING, T0);
        s.noteProgress(T0 + 2_000);
        assertEquals(RelayOtterMood.THINKING, s.mood(T0 + 3_000));
        s.noteAnswer(T0 + 37_000);
        assertEquals(RelayOtterMood.SPEAKING, s.mood(T0 + 38_000));
        s.noteProgress(T0 + 41_000);
        assertEquals(RelayOtterMood.THINKING, s.mood(T0 + 42_000));
        s.noteTyping(false, T0 + 44_000);
        s.noteStrip(null, T0 + 55_000);
        assertEquals(RelayOtterMood.DONE, s.mood(T0 + 55_500));
        assertEquals(Long.valueOf(T0 + 55_000 + RelayOtterMood.State.DONE_DURATION_MS), s.nextChange(T0 + 55_500));
        assertEquals(RelayOtterMood.IDLE, s.mood(T0 + 55_000 + RelayOtterMood.State.DONE_DURATION_MS + 100));
        s.noteTyping(true, T0 + 70_000);
        assertEquals(RelayOtterMood.THINKING, s.mood(T0 + 71_000));
        s.noteTyping(false, T0 + 72_000);
        assertEquals(RelayOtterMood.IDLE, s.mood(T0 + 72_500));
    }

    @Test
    public void doneComesWhenTheProgressWindowEnds() {
        RelayOtterMood.State s = new RelayOtterMood.State();
        s.noteAnswer(T0);
        s.noteProgress(T0 + 1_000);
        assertEquals(RelayOtterMood.THINKING, s.mood(T0 + 4_000));
        assertEquals(Long.valueOf(T0 + 1_000 + RelayOtterMood.State.PROGRESS_WINDOW_MS), s.nextChange(T0 + 4_000));
        assertEquals(RelayOtterMood.DONE, s.mood(T0 + 1_000 + RelayOtterMood.State.PROGRESS_WINDOW_MS + 500));
    }

    /** OTTE-008: a logout or another account starts the mood from nothing. */
    @Test
    public void resetForgetsTheSession() {
        RelayOtterMood.State s = new RelayOtterMood.State();
        s.noteStrip(RelayOtterMood.Strip.WORKING, T0);
        s.noteTyping(true);
        s.noteProgress(T0);
        s.reset();
        assertEquals(RelayOtterMood.IDLE, s.mood(T0 + 1));
        assertNull(s.strip());
    }

    @Test
    public void stripDoneBouncesOnce() {
        RelayOtterMood.State s = new RelayOtterMood.State();
        s.noteStrip(RelayOtterMood.Strip.WORKING, T0);
        s.noteStrip(RelayOtterMood.Strip.DONE, T0 + 10_000);
        assertEquals(RelayOtterMood.DONE, s.mood(T0 + 10_100));
        assertEquals(Long.valueOf(T0 + 10_000 + RelayOtterMood.State.DONE_DURATION_MS), s.nextChange(T0 + 10_100));
        assertEquals(RelayOtterMood.IDLE, s.mood(T0 + 13_000));
        // Still done: no second bounce.
        s.noteStrip(RelayOtterMood.Strip.DONE, T0 + 13_000);
        assertEquals(RelayOtterMood.IDLE, s.mood(T0 + 13_000));
    }

    @Test
    public void typingThinksAndTheAnswerSpeaks() {
        RelayOtterMood.State s = new RelayOtterMood.State();
        s.noteTyping(true);
        assertEquals(RelayOtterMood.THINKING, s.mood(T0));
        s.noteAnswer(T0);
        assertEquals(RelayOtterMood.SPEAKING, s.mood(T0 + 1_000));
        s.noteTyping(false);
        s.noteAnswer(T0 + 2_000);
        assertEquals(RelayOtterMood.SPEAKING, s.mood(T0 + 4_000));
        assertEquals(Long.valueOf(T0 + 2_000 + RelayOtterMood.State.SPEAKING_WINDOW_MS), s.nextChange(T0 + 4_000));
        // Stopped streaming: done, then idle.
        assertEquals(RelayOtterMood.DONE, s.mood(T0 + 5_000));
        assertEquals(RelayOtterMood.IDLE, s.mood(T0 + 2_000 + RelayOtterMood.State.SPEAKING_WINDOW_MS + RelayOtterMood.State.DONE_DURATION_MS + 100));
    }

    @Test
    public void typingAfterAnAnswerThinksAgain() {
        RelayOtterMood.State s = new RelayOtterMood.State();
        s.noteAnswer(T0);
        s.noteTyping(true);
        assertEquals(RelayOtterMood.THINKING, s.mood(T0 + 3_000));
    }

    @Test
    public void progressThinksForAWhile() {
        RelayOtterMood.State s = new RelayOtterMood.State();
        s.noteProgress(T0);
        assertEquals(RelayOtterMood.THINKING, s.mood(T0 + 5_000));
        assertEquals(RelayOtterMood.IDLE, s.mood(T0 + 7_000));
        assertEquals(Long.valueOf(T0 + RelayOtterMood.State.PROGRESS_WINDOW_MS), s.nextChange(T0));
    }

    @Test
    public void forcedMood() {
        RelayOtterMood.State s = new RelayOtterMood.State();
        s.forced = RelayOtterMood.SPEAKING;
        assertEquals(RelayOtterMood.SPEAKING, s.mood(T0));
    }

    @Test
    public void labelsAndIds() {
        assertEquals("нужны вы", RelayOtterMood.label(RelayOtterMood.NEEDS_YOU, true));
        assertEquals("thinking", RelayOtterMood.label(RelayOtterMood.THINKING, false));
        for (RelayOtterMood m : RelayOtterMood.values()) assertEquals(m, RelayOtterMood.parse(m.raw));
        assertEquals("needsYou", RelayOtterMood.NEEDS_YOU.raw);
    }

    /** The setting is in the catalog so the agent can list, read and set it (decision 10). */
    @Test
    public void catalogHasTheOtter() {
        SettingsCatalog.Setting d = SettingsCatalog.setting("relay.otter");
        assertNotNull(d);
        assertEquals("agent", d.page);
        assertEquals("Плавающая выдра", d.ru);
        assertEquals("Floating Otter", d.en);
        assertEquals(SettingsCatalog.Kind.BOOL, d.kind);
        assertEquals(SettingsCatalog.Scope.DEVICE, d.scope);
        assertTrue(d.synonyms.contains("выдра"));
        assertTrue(d.synonyms.contains("otter"));
        // The agent finds it by its word.
        assertEquals("Настройки › Ход работы агентов › Агент › Плавающая выдра", SettingsCatalog.path(d, "ru"));
    }
}
