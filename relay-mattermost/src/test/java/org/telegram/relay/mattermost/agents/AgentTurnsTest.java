package org.telegram.relay.mattermost.agents;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;
import org.telegram.relay.mattermost.agents.AgentTurns.Effect;
import org.telegram.relay.mattermost.agents.AgentTurns.Footer;
import org.telegram.relay.mattermost.agents.AgentTurns.OpenTrigger;
import org.telegram.relay.mattermost.agents.AgentTurns.Phase;
import org.telegram.relay.mattermost.agents.AgentTurns.ReplyStyle;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** 1:1 port of iOS {@code AgentTurnsTests} (MattermostSyncCoreTests/AgentTurnsTests.swift). */
public class AgentTurnsTest {
    private static final String dm = "dm1";
    private static final String bot = "bot1";
    private static final long t0 = 1_000_000;

    private static AgentTurns threadBot() {
        return new AgentTurns(Collections.singletonMap("bot1", ReplyStyle.THREAD));
    }

    private static List<Effect> none() {
        return Collections.emptyList();
    }

    private static List<Effect> list(Effect... effects) {
        return Arrays.asList(effects);
    }

    @Test
    public void knownThreadBotOpensRightAfterSend() {
        AgentTurns turns = threadBot();
        List<Effect> effects = turns.ownRootPosted(dm, bot, "r1", "find flights", t0, 300.0);
        assertEquals(list(Effect.openThread(dm, "r1", OpenTrigger.SENT)), effects);
        assertEquals(Phase.WAITING, turns.phase(dm, t0 + 1_000));
        // The first reply doesn't open it again.
        List<Effect> reply = turns.botPosted(dm, bot, "p1", "r1", "🔍 Searching the web", t0 + 2_000);
        assertEquals(none(), reply);
    }

    @Test
    public void slowConfirmationOrFilesOrOtherDeviceWaitForTheFirstReply() {
        Object[][] cases = {{2_000.0, false}, {200.0, true}, {null, false}};
        for (Object[] c : cases) {
            AgentTurns turns = threadBot();
            assertEquals(none(), turns.ownRootPosted(dm, bot, "r1", "hi", t0, (Double) c[0], (Boolean) c[1]));
            assertEquals(list(Effect.openThread(dm, "r1", OpenTrigger.FIRST_REPLY)), turns.botPosted(dm, bot, "a1", "r1", "Hello!", t0 + 3_000));
        }
    }

    @Test
    public void unknownBotLearnsThreadsOnTheFirstReplyAndOpensThen() {
        AgentTurns turns = new AgentTurns();
        assertEquals(none(), turns.ownRootPosted(dm, bot, "r1", "hi", t0, 200.0));
        List<Effect> effects = turns.botPosted(dm, bot, "p1", "r1", "🐍 Running code", t0 + 1_500);
        assertEquals(list(Effect.styleLearned(bot, ReplyStyle.THREAD), Effect.openThread(dm, "r1", OpenTrigger.FIRST_REPLY)), effects);
        assertEquals(Phase.WORKING, turns.phase(dm, t0 + 2_000));
        // The next send opens at once.
        assertEquals(list(Effect.openThread(dm, "r2", OpenTrigger.SENT)), turns.ownRootPosted(dm, bot, "r2", "more", t0 + 60_000, 250.0));
    }

    @Test
    public void flatBotNeverOpensAndLearnsFlat() {
        AgentTurns turns = new AgentTurns();
        turns.ownRootPosted(dm, bot, "r1", "hi", t0, 200.0);
        // Style unknown yet: the typing may belong to a thread, so it is mirrored (unseen unless the thread is open).
        assertEquals("r1", turns.botTyping(dm, bot, "", t0 + 500));
        List<Effect> progress = turns.botPosted(dm, bot, "p1", "", "📖 client_browser_page_text...", t0 + 1_000);
        assertEquals(none(), progress);
        List<Effect> answer = turns.botPosted(dm, bot, "a1", "", "It costs $41.", t0 + 4_000);
        assertEquals(list(Effect.answeredFlat(dm, "r1", "a1"), Effect.styleLearned(bot, ReplyStyle.FLAT)), answer);
        assertEquals(Phase.ANSWERED, turns.phase(dm, t0 + 5_000));
        assertEquals(none(), turns.ownRootPosted(dm, bot, "r2", "and?", t0 + 60_000, 200.0));
        // Known flat: its typing stays in the DM.
        assertNull(turns.botTyping(dm, bot, "", t0 + 61_000));
    }

    @Test
    public void threadEvidenceWinsBackAfterAFlatTurn() {
        AgentTurns turns = new AgentTurns(Collections.singletonMap("bot1", ReplyStyle.FLAT));
        turns.ownRootPosted(dm, bot, "r1", "hi", t0, 200.0);
        List<Effect> effects = turns.botPosted(dm, bot, "a1", "r1", "Hello", t0 + 2_000);
        assertEquals(list(Effect.styleLearned(bot, ReplyStyle.THREAD), Effect.openThread(dm, "r1", OpenTrigger.FIRST_REPLY)), effects);
    }

    @Test
    public void theEchoBeforeTheSendersConfirmationStillOpensOnce() {
        AgentTurns turns = threadBot();
        assertEquals(none(), turns.ownRootPosted(dm, bot, "r1", "hi", t0, null));
        assertEquals(list(Effect.openThread(dm, "r1", OpenTrigger.SENT)), turns.ownRootPosted(dm, bot, "r1", "hi", t0 + 50, 300.0));
        assertEquals(none(), turns.ownRootPosted(dm, bot, "r1", "hi", t0 + 90, 300.0));
        assertEquals(t0, turns.turn(dm).startedAt);
    }

    @Test
    public void slashCommandsAreNoTurnAndEndThePreviousOne() {
        AgentTurns turns = threadBot();
        turns.ownRootPosted(dm, bot, "r0", "hi", t0, 100.0);
        assertEquals(none(), turns.ownRootPosted(dm, bot, "r1", "/new", t0 + 1_000, 100.0));
        assertNull(turns.turn(dm));
        assertNull(turns.botTyping(dm, bot, "", t0 + 1_500));
    }

    @Test
    public void aLateEchoOfAnOlderPostKeepsTheNewerTurn() {
        AgentTurns turns = threadBot();
        turns.ownRootPosted(dm, bot, "a", "one", t0, 100.0);
        turns.ownRootPosted(dm, bot, "b", "two", t0 + 500, 100.0);
        assertEquals(none(), turns.ownRootPosted(dm, bot, "a", "one", t0 + 900, null));
        assertEquals("b", turns.turn(dm).rootPostId);
    }

    @Test
    public void aProgressFlushAfterTheAnswerIsNotWork() {
        AgentTurns turns = threadBot();
        turns.ownRootPosted(dm, bot, "r1", "hi", t0, 100.0);
        turns.botPosted(dm, bot, "p1", "r1", "🐍 Running code", t0 + 1_000);
        turns.botPosted(dm, bot, "a1", "r1", "Done.", t0 + 5_000);
        turns.botEdited(dm, "p1", "🐍 Running code\n📖 client_browser_page_text...", t0 + 5_500);
        assertEquals(Phase.ANSWERED, turns.phase(dm, t0 + 6_000));
    }

    @Test
    public void footer() {
        AgentTurns turns = threadBot();
        turns.ownRootPosted(dm, bot, "r1", "hi", t0, 100.0);
        AgentTurns.Turn turn = turns.turn(dm);
        assertEquals(Footer.REPLYING, turns.footer(turn, t0 + 1_000));
        assertEquals(Footer.NO_REPLY, turns.footer(turn, t0 + 40_000));
        turns.botPosted(dm, bot, "a1", "r1", "Done.", t0 + 2_000);
        turn = turns.turn(dm);
        assertNull(turns.footer(turn, t0 + 3_000));
        // A bot not known yet shows nothing until it shows a sign of life; one that never answers leaves no trace.
        AgentTurns unknown = new AgentTurns();
        unknown.ownRootPosted(dm, bot, "r2", "hi", t0, 100.0);
        assertNull(unknown.footer(unknown.turn(dm), t0 + 1_000));
        assertNull(unknown.footer(unknown.turn(dm), t0 + 40_000));
        unknown.botTyping(dm, bot, "", t0 + 41_000);
        assertEquals(Footer.REPLYING, unknown.footer(unknown.turn(dm), t0 + 42_000));
        // A flat bot never shows it.
        AgentTurns flat = new AgentTurns(Collections.singletonMap("bot1", ReplyStyle.FLAT));
        flat.ownRootPosted(dm, bot, "r3", "hi", t0, 100.0);
        flat.botTyping(dm, bot, "", t0 + 500);
        assertNull(flat.footer(flat.turn(dm), t0 + 1_000));
    }

    @Test
    public void typingIsMirroredIntoTheThreadUntilTheAnswer() {
        AgentTurns turns = threadBot();
        turns.ownRootPosted(dm, bot, "r1", "hi", t0, 100.0);
        assertEquals("r1", turns.botTyping(dm, bot, "", t0 + 500));
        assertNull(turns.botTyping(dm, bot, "r1", t0 + 700)); // already in the thread
        assertNull(turns.botTyping(dm, "other", "", t0 + 800));
        assertEquals(Phase.WORKING, turns.phase(dm, t0 + 2_000));
        turns.botPosted(dm, bot, "a1", "r1", "Done: 3 flights.", t0 + 10_000);
        // The typing loop's last tick after the answer is not a new activity.
        assertNull(turns.botTyping(dm, bot, "", t0 + 11_500));
        assertEquals(Phase.ANSWERED, turns.phase(dm, t0 + 12_000));
    }

    @Test
    public void workingAfterAnInterimAnswer() {
        AgentTurns turns = threadBot();
        turns.ownRootPosted(dm, bot, "r1", "hi", t0, 100.0);
        turns.botPosted(dm, bot, "a1", "r1", "Let me check.", t0 + 2_000);
        assertEquals(Phase.ANSWERED, turns.phase(dm, t0 + 2_500));
        assertEquals("r1", turns.botTyping(dm, bot, "", t0 + 6_000));
        assertEquals(Phase.WORKING, turns.phase(dm, t0 + 7_000));
        assertEquals(Phase.ANSWERED, turns.phase(dm, t0 + 15_000));
    }

    @Test
    public void progressEditsKeepItWorkingAndSilenceEndsIt() {
        AgentTurns turns = threadBot();
        turns.ownRootPosted(dm, bot, "r1", "hi", t0, 100.0);
        turns.botPosted(dm, bot, "p1", "r1", "📖 client_browser_page_text...", t0 + 1_000);
        turns.botEdited(dm, "p1", "📖 client_browser_page_text...\n🐍 Running code", t0 + 25_000);
        assertEquals(Phase.WORKING, turns.phase(dm, t0 + 50_000));
        assertEquals(Phase.SILENT, turns.phase(dm, t0 + 56_000));
        assertNull(turns.turn(dm).answeredAt());
    }

    @Test
    public void noSignOfLifeGoesSilentAfterTheGrace() {
        AgentTurns turns = threadBot();
        turns.ownRootPosted(dm, bot, "r1", "hi", t0, 100.0);
        assertEquals(Phase.WAITING, turns.phase(dm, t0 + 29_000));
        assertEquals(Phase.SILENT, turns.phase(dm, t0 + 31_000));
    }

    @Test
    public void connectionLossShowsNothingUntilFreshEvidence() {
        AgentTurns turns = threadBot();
        turns.ownRootPosted(dm, bot, "r1", "hi", t0, 100.0);
        turns.botTyping(dm, bot, "", t0 + 500);
        turns.connectionLost();
        assertEquals(Phase.UNKNOWN, turns.phase(dm, t0 + 1_000));
        turns.botTyping(dm, bot, "", t0 + 9_000);
        assertEquals(Phase.WORKING, turns.phase(dm, t0 + 9_500));
    }

    @Test
    public void transcriptEchoIsNotTheAnswer() {
        AgentTurns turns = threadBot();
        turns.ownRootPosted(dm, bot, "r1", "", t0, null, true);
        turns.botPosted(dm, bot, "e1", "r1", "🎙️ \"book a table\"", t0 + 3_000);
        assertEquals(Phase.WORKING, turns.phase(dm, t0 + 4_000));
        assertNull(turns.turn(dm).answeredAt());
    }

    @Test
    public void aNewRootReplacesTheTurnAndOlderRootsStillTeachThreads() {
        AgentTurns turns = new AgentTurns();
        turns.ownRootPosted(dm, bot, "r1", "one", t0, null);
        turns.ownRootPosted(dm, bot, "r2", "two", t0 + 500, null);
        assertEquals("r2", turns.turn(dm).rootPostId);
        // An answer under the older root: thread evidence, no open (it isn't the newest turn).
        assertEquals(list(Effect.styleLearned(bot, ReplyStyle.THREAD)), turns.botPosted(dm, bot, "a1", "r1", "One!", t0 + 2_000));
        // A reply under someone else's root teaches nothing.
        assertEquals(none(), turns.botPosted(dm, bot, "a2", "x", "?", t0 + 2_500));
    }

    @Test
    public void deletedRootEndsTheTurn() {
        AgentTurns turns = threadBot();
        turns.ownRootPosted(dm, bot, "r1", "hi", t0, 100.0);
        turns.postDeleted(dm, "r1");
        assertNull(turns.turn(dm));
    }
}
