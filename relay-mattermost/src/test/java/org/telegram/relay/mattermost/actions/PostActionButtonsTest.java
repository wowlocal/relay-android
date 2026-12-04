package org.telegram.relay.mattermost.actions;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import org.junit.Test;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Port of iOS {@code MattermostSyncCoreTests/PostActionButtonsTests.swift} (same cases, including Hermes's real card
 * JSON and prompt text), plus the Android bridge's payloads, the answered-state store and the per-post decision.
 */
public class PostActionButtonsTest {
    private static JsonElement json(String text) {
        return JsonParser.parseString(text);
    }

    private static List<List<String>> titles(List<List<PostActionButton>> rows) {
        List<List<String>> result = new ArrayList<List<String>>();
        for (List<PostActionButton> row : rows) {
            List<String> titles = new ArrayList<String>();
            for (PostActionButton button : row) {
                titles.add(button.title);
            }
            result.add(titles);
        }
        return result;
    }

    private static List<PostActionButton.Style> styles(List<PostActionButton> buttons) {
        List<PostActionButton.Style> result = new ArrayList<PostActionButton.Style>();
        for (PostActionButton button : buttons) {
            result.add(button.style);
        }
        return result;
    }

    private static List<PostActionButton> flat(List<List<PostActionButton>> rows) {
        List<PostActionButton> result = new ArrayList<PostActionButton>();
        for (List<PostActionButton> row : rows) {
            result.addAll(row);
        }
        return result;
    }

    @SafeVarargs
    private static <T> List<T> list(T... items) {
        return Arrays.asList(items);
    }

    // Hermes's approval card with `mattermost.approval_buttons` (plugins/platforms/mattermost/adapter.py,
    // `_send_exec_approval_prompt`), as the server returns it.
    private static JsonElement hermesCardAttachments() {
        return json("[{\"id\":0,\"fallback\":\"\",\"color\":\"\",\"pretext\":\"\",\"author_name\":\"\",\"author_link\":\"\",\"author_icon\":\"\",\"title\":\"\",\"title_link\":\"\",\"text\":\"\",\"fields\":null,\"image_url\":\"\",\"thumb_url\":\"\",\"footer\":\"\",\"footer_icon\":\"\",\"ts\":null,\n"
                + "  \"actions\":[\n"
                + "    {\"id\":\"once\",\"name\":\"Allow Once\",\"type\":\"button\",\"style\":\"good\",\"integration\":{\"url\":\"/plugins/org.relaychat.agents/v1/exec-approval\",\"context\":{\"card\":\"0123456789abcdef0123456789abcdef\",\"choice\":\"once\"}}},\n"
                + "    {\"id\":\"deny\",\"name\":\"Deny\",\"type\":\"button\",\"style\":\"danger\",\"integration\":{\"url\":\"/plugins/org.relaychat.agents/v1/exec-approval\",\"context\":{\"card\":\"0123456789abcdef0123456789abcdef\",\"choice\":\"deny\"}}}\n"
                + "  ]}]");
    }

    @Test
    public void hermesApprovalCardIsOneRowOfTwoStyledButtons() {
        JsonElement attachments = hermesCardAttachments();
        assertTrue(PostActionLayout.hasActions(attachments));
        List<List<PostActionButton>> rows = PostActionLayout.rows(attachments);
        assertEquals(1, rows.size());
        assertEquals(list("Allow Once", "Deny"), titles(rows).get(0));
        assertEquals(list(PostActionButton.Style.SUCCESS, PostActionButton.Style.DANGER), styles(rows.get(0)));
        assertEquals(PostActionButton.Kind.integration(new PostActionButton.Integration("once", "Allow Once")), rows.get(0).get(0).kind);
        assertFalse(rows.get(0).get(0).isDisabled);
    }

    @Test
    public void resolvedCardHasNoButtons() {
        // Hermes patches the card to `{"attachments":[{"text":"✅ Approved once"}]}`.
        JsonElement attachments = json("[{\"text\":\"✅ Approved once\"}]");
        assertFalse(PostActionLayout.hasActions(attachments));
        assertTrue(PostActionLayout.rows(attachments).isEmpty());
        assertTrue(PostActionLayout.rows(null).isEmpty());
        assertFalse(PostActionLayout.hasActions(json("[{\"actions\":[]}]")));
    }

    @Test
    public void buttonsPairUpAndMenusTakeTheirOwnRow() {
        JsonElement attachments = json("["
                + "{\"actions\":["
                + "  {\"id\":\"a\",\"name\":\"A\"},"
                + "  {\"id\":\"b\",\"name\":\"B\",\"style\":\"primary\"},"
                + "  {\"id\":\"c\",\"name\":\"C\",\"style\":\"warning\"},"
                + "  {\"id\":\"m\",\"name\":\"Pick\",\"type\":\"select\",\"data_source\":\"users\"},"
                + "  {\"id\":\"d\",\"name\":\"D\",\"disabled\":true}"
                + "]},"
                + "{\"actions\":["
                + "  {\"id\":\"e\",\"name\":\"E\",\"type\":\"select\",\"options\":[{\"text\":\"One\",\"value\":\"1\"},{\"text\":\"Two\",\"value\":2}],\"cookie\":\"ck\"}"
                + "]}"
                + "]");
        List<List<PostActionButton>> rows = PostActionLayout.rows(attachments);
        assertEquals(list(list("A", "B"), list("C"), list("Pick ▾"), list("D"), list("E ▾")), titles(rows));
        assertEquals(list(PostActionButton.Style.PLAIN, PostActionButton.Style.PRIMARY), styles(rows.get(0)));
        assertEquals("warning has no counterpart", PostActionButton.Style.PLAIN, rows.get(1).get(0).style);
        assertTrue(rows.get(3).get(0).isDisabled);
        PostActionButton.Kind menu = rows.get(4).get(0).kind;
        assertEquals(PostActionButton.KindType.INTEGRATION, menu.type);
        assertTrue(menu.integration.isSelect);
        assertEquals("a number value is sent as the server reads it",
                list(new PostActionButton.Option("One", "1"), new PostActionButton.Option("Two", "2")), menu.integration.options);
        assertEquals("ck", menu.integration.cookie);
        PostActionButton.Kind users = rows.get(2).get(0).kind;
        assertEquals(PostActionButton.KindType.INTEGRATION, users.type);
        assertEquals("users", users.integration.dataSource);
    }

    @Test
    public void actionsWithoutIdOrNameAreSkipped() {
        List<List<PostActionButton>> rows = PostActionLayout.rows(json(
                "[{\"actions\":[{\"id\":\"\",\"name\":\"X\"},{\"id\":\"y\",\"name\":\"  \"},{\"name\":\"Z\"},\"junk\",{\"id\":7,\"name\":\"Seven\"}]}]"));
        assertEquals(list(list("Seven")), titles(rows));
    }

    @Test
    public void styles() {
        assertEquals(PostActionButton.Style.SUCCESS, PostActionLayout.style("good"));
        assertEquals(PostActionButton.Style.SUCCESS, PostActionLayout.style("Success"));
        assertEquals(PostActionButton.Style.DANGER, PostActionLayout.style("danger"));
        assertEquals(PostActionButton.Style.PRIMARY, PostActionLayout.style("primary"));
        assertEquals(PostActionButton.Style.PLAIN, PostActionLayout.style("default"));
        assertEquals(PostActionButton.Style.PLAIN, PostActionLayout.style("#ff0000"));
    }

    // MARK: - Typed approval prompts

    /**
     * Hermes's text prompt ({@code gateway.run._format_exec_approval_fallback}, {@code locales/en.yaml}), which
     * Mattermost gets while {@code approval_buttons} is off — the default.
     */
    static String hermesTextPrompt(String prefix, boolean session, boolean always) {
        List<String> choices = new ArrayList<String>();
        choices.add("Reply `" + prefix + "approve` to run it once");
        if (session) {
            choices.add("`" + prefix + "approve session` to allow this pattern for the rest of this session");
            if (always) {
                choices.add("`" + prefix + "approve always` to allow it permanently");
            }
        }
        choices.add("`" + prefix + "deny` to cancel");
        StringBuilder joined = new StringBuilder();
        for (int i = 0; i < choices.size() - 1; i++) {
            if (i > 0) {
                joined.append(", ");
            }
            joined.append(choices.get(i));
        }
        return "⚠️ **Hermes wants to run a command that needs your OK**\n```\nrm -rf /tmp/relay-approval-demo\n```\nWhy it was flagged: recursive delete\n\n"
                + joined + ", or " + choices.get(choices.size() - 1) + ".\n"
                + "If you don't answer within 5 minutes it will NOT run.";
    }

    static String hermesTextPrompt() {
        return hermesTextPrompt("/", true, true);
    }

    @Test
    public void hermesTextPromptIsTheRealMessage() {
        // The exact post Hermes sends (docs/relay-post-actions.md), so the builder above can't drift from it.
        assertEquals("⚠️ **Hermes wants to run a command that needs your OK**\n```\nrm -rf /tmp/relay-approval-demo\n```\n"
                + "Why it was flagged: recursive delete\n\n"
                + "Reply `/approve` to run it once, `/approve session` to allow this pattern for the rest of this session, "
                + "`/approve always` to allow it permanently, or `/deny` to cancel.\n"
                + "If you don't answer within 5 minutes it will NOT run.", hermesTextPrompt());
    }

    @Test
    public void hermesTextPromptGetsAllFourChoices() {
        AgentApprovalPrompt prompt = AgentApprovalPrompt.parse(hermesTextPrompt());
        assertNotNull(prompt);
        assertEquals("/", prompt.prefix);
        assertEquals(list(AgentApprovalChoice.ONCE, AgentApprovalChoice.SESSION, AgentApprovalChoice.ALWAYS, AgentApprovalChoice.DENY), prompt.choices);
        List<List<PostActionButton>> rows = prompt.rows(AgentApprovalState.OPEN);
        assertEquals(list(list("Allow Once", "Allow Session"), list("Always Allow", "Deny")), titles(rows));
        assertEquals(list(PostActionButton.Style.SUCCESS, PostActionButton.Style.PLAIN, PostActionButton.Style.PLAIN, PostActionButton.Style.DANGER), styles(flat(rows)));
        assertEquals(PostActionButton.Kind.reply("/approve always", AgentApprovalChoice.ALWAYS), rows.get(1).get(0).kind);
        assertEquals(PostActionButton.Kind.reply("/deny", AgentApprovalChoice.DENY), rows.get(1).get(1).kind);
    }

    @Test
    public void choicesFollowThePrompt() {
        AgentApprovalPrompt noPermanent = AgentApprovalPrompt.parse(hermesTextPrompt("/", true, false));
        assertNotNull(noPermanent);
        assertEquals(list(AgentApprovalChoice.ONCE, AgentApprovalChoice.SESSION, AgentApprovalChoice.DENY), noPermanent.choices);
        assertEquals(list(list("Allow Once", "Allow Session"), list("Deny")), titles(noPermanent.rows(AgentApprovalState.OPEN)));
        AgentApprovalPrompt onceOnly = AgentApprovalPrompt.parse(hermesTextPrompt("/", false, true));
        assertNotNull(onceOnly);
        assertEquals(list(AgentApprovalChoice.ONCE, AgentApprovalChoice.DENY), onceOnly.choices);
    }

    @Test
    public void bangPrefixIsKept() {
        AgentApprovalPrompt prompt = AgentApprovalPrompt.parse(hermesTextPrompt("!", true, true));
        assertNotNull(prompt);
        assertEquals("!approve", prompt.command(AgentApprovalChoice.ONCE));
        assertEquals("!approve session", prompt.command(AgentApprovalChoice.SESSION));
    }

    @Test
    public void otherLanguagesStillMatchOnTheCommands() {
        String russian = "⚠️ **Hermes хочет выполнить команду**\n```\nsudo reboot\n```\nПричина: перезагрузка\n\nОтветьте `/approve`, `/approve always` или `/deny`.";
        AgentApprovalPrompt prompt = AgentApprovalPrompt.parse(russian);
        assertNotNull(prompt);
        assertEquals(list(AgentApprovalChoice.ONCE, AgentApprovalChoice.ALWAYS, AgentApprovalChoice.DENY), prompt.choices);
    }

    @Test
    public void buttonModeTextAlsoParsesButTheCardWins() {
        // With buttons on, the message ends "`/approve` / `/deny`"; the converter shows the card's buttons instead.
        String text = "⚠️ **Hermes wants to run a command that needs your OK**\n```\nrm -rf x\n```\nWhy it was flagged: recursive delete\n\n`/approve` / `/deny`";
        AgentApprovalPrompt prompt = AgentApprovalPrompt.parse(text);
        assertNotNull(prompt);
        assertEquals(list(AgentApprovalChoice.ONCE, AgentApprovalChoice.DENY), prompt.choices);
        assertNull(AgentApprovalPrompt.parse(text, hermesCardAttachments()));
        // Resolved, the card keeps an attachment: no typed buttons come back.
        assertNull(AgentApprovalPrompt.parse(text, json("[{\"text\":\"✅ Approved once\"}]")));
        assertNotNull(AgentApprovalPrompt.parse(hermesTextPrompt(), null));
        assertNotNull(AgentApprovalPrompt.parse(hermesTextPrompt(), json("[]")));
        // The card wins (Android's per-post decision).
        List<List<PostActionButton>> rows = PostActionLayout.buttons(text, hermesCardAttachments(), true, null);
        assertEquals(list(list("Allow Once", "Deny")), titles(rows));
        assertEquals(PostActionButton.KindType.INTEGRATION, rows.get(0).get(0).kind.type);
    }

    @Test
    public void notAPrompt() {
        // No command block.
        assertNull(AgentApprovalPrompt.parse("Use `/approve` or `/deny` when I ask."));
        // Commands only inside the fenced block.
        assertNull(AgentApprovalPrompt.parse("Help:\n```\n`/approve` `/deny`\n```"));
        // Deny alone, or approve alone.
        assertNull(AgentApprovalPrompt.parse("```\nx\n```\n`/deny` to cancel."));
        assertNull(AgentApprovalPrompt.parse("```\nx\n```\n`/approve` to run."));
        // Mixed prefixes.
        assertNull(AgentApprovalPrompt.parse("```\nx\n```\n`/approve` or `!deny`"));
        // Unclosed fence.
        assertNull(AgentApprovalPrompt.parse("```\nx\n`/approve` or `/deny`"));
        // Other words after the command.
        assertNull(AgentApprovalPrompt.parse("```\nx\n```\n`/approve forever` or `/deny now`"));
        assertNull(AgentApprovalPrompt.parse(""));
    }

    @Test
    public void sentAndClosedPromptsAreOneDisabledButton() {
        AgentApprovalPrompt prompt = AgentApprovalPrompt.parse(hermesTextPrompt());
        assertNotNull(prompt);
        List<List<PostActionButton>> rows = prompt.rows(AgentApprovalState.sent(AgentApprovalChoice.ALWAYS));
        assertEquals(1, rows.size());
        assertEquals(list("✓ Sent: Always Allow"), titles(rows).get(0));
        assertTrue(rows.get(0).get(0).isDisabled);
        assertEquals(PostActionButton.Kind.answered(), rows.get(0).get(0).kind);
        List<List<PostActionButton>> closed = prompt.rows(AgentApprovalState.CLOSED);
        assertEquals(list(list("No longer pending")), titles(closed));
        assertTrue(closed.get(0).get(0).isDisabled);
        assertEquals(PostActionButton.Style.PLAIN, closed.get(0).get(0).style);
        assertEquals("This request is no longer pending.", AgentApprovalState.CLOSED_MESSAGE);
    }

    @Test
    public void choiceRawValuesMatchHermes() {
        List<String> raw = new ArrayList<String>();
        for (AgentApprovalChoice choice : AgentApprovalChoice.values()) {
            raw.add(choice.rawValue);
        }
        assertEquals(list("once", "session", "always", "deny"), raw);
        assertEquals(AgentApprovalChoice.DENY, AgentApprovalChoice.of("deny"));
        assertNull(AgentApprovalChoice.of("later"));
    }

    // MARK: - Parser hardening

    @Test
    public void onlyTheTextAfterTheLastFenceCounts() {
        // The flagged command itself contains fences and an "always" command: it can't add Always Allow.
        String sneaky = "⚠️ **Hermes wants to run a command that needs your OK**\n````\necho '\n```\n`/approve always`\n```\n'\n````\n"
                + "Why it was flagged: shell\n\nReply `/approve` to run it once, or `/deny` to cancel.";
        AgentApprovalPrompt prompt = AgentApprovalPrompt.parse(sneaky);
        assertNotNull(prompt);
        assertEquals(list(AgentApprovalChoice.ONCE, AgentApprovalChoice.DENY), prompt.choices);
        // A command between two fenced blocks doesn't count either.
        assertNull(AgentApprovalPrompt.parse("```\na\n```\n`/approve always` `/deny`\n```\nb\n```\nnothing here"));
        // A fence of three can't close a block of four; the block stays open: no prompt.
        assertNull(AgentApprovalPrompt.parse("````\nx\n```\n`/approve` or `/deny`"));
        // A closing line must be only backticks.
        assertNull(AgentApprovalPrompt.parse("```\nx\n``` `/approve` `/deny`"));
        assertEquals("\ntail", AgentApprovalPrompt.textAfterLastFence("```js\nx\n```\n\ntail"));
        assertNull(AgentApprovalPrompt.textAfterLastFence("no fences"));
    }

    @Test
    public void deadlineFollowsTheText() {
        assertEquals(300, AgentApprovalPrompt.parse(hermesTextPrompt()).deadlineSeconds);
        assertEquals(300, AgentApprovalPrompt.parse("```\nx\n```\n`/approve` `/deny`").deadlineSeconds);
        assertEquals(30, AgentApprovalPrompt.deadlineSeconds("If you don't answer within 30 seconds it will NOT run."));
        assertEquals(120, AgentApprovalPrompt.deadlineSeconds("within 2 mins"));
        assertEquals(3600, AgentApprovalPrompt.deadlineSeconds("Within 1 hour"));
        assertEquals(300, AgentApprovalPrompt.deadlineSeconds("within 0 minutes"));
        assertEquals(300, AgentApprovalPrompt.deadlineSeconds("в течение 10 минут"));
    }

    @Test
    public void fingerprintIsFnv1a64() {
        assertEquals("cbf29ce484222325", AgentApprovalPrompt.fingerprint(""));
        assertEquals("af63dc4c8601ec8c", AgentApprovalPrompt.fingerprint("a"));
        assertEquals(AgentApprovalPrompt.fingerprint(hermesTextPrompt()), AgentApprovalPrompt.fingerprint(hermesTextPrompt()));
        assertFalse(AgentApprovalPrompt.fingerprint(hermesTextPrompt()).equals(AgentApprovalPrompt.fingerprint(hermesTextPrompt("/", true, false))));
        assertEquals(16, AgentApprovalPrompt.fingerprint("⚠️").length());
    }

    @Test
    public void answersAreApproveOrDenyCommands() {
        assertTrue(AgentApprovalPrompt.isAnswer("/approve"));
        assertTrue(AgentApprovalPrompt.isAnswer("  /approve session "));
        assertTrue(AgentApprovalPrompt.isAnswer("!DENY"));
        assertTrue(AgentApprovalPrompt.isAnswer("@hermes /approve always"));
        assertTrue(AgentApprovalPrompt.isAnswer("/approve forever"));
        assertFalse(AgentApprovalPrompt.isAnswer("please /approve"));
        assertFalse(AgentApprovalPrompt.isAnswer("/approved"));
        assertFalse(AgentApprovalPrompt.isAnswer("@hermes"));
        assertFalse(AgentApprovalPrompt.isAnswer(""));
    }

    @Test
    public void channelCommandsMentionTheAgent() {
        AgentApprovalPrompt prompt = AgentApprovalPrompt.parse(hermesTextPrompt());
        assertEquals("@hermes /approve session", prompt.command(AgentApprovalChoice.SESSION, "hermes"));
        assertEquals("/deny", prompt.command(AgentApprovalChoice.DENY, ""));
        assertEquals("/deny", prompt.command(AgentApprovalChoice.DENY, null));
    }

    // MARK: - Pending (Hermes resolves the oldest open request)

    private static final String BOT = "bot";
    private static final String ME = "me";
    private static final long T = 1_000_000_000L;

    private static AgentApprovalPending.Item promptAt(String id, long at) {
        return new AgentApprovalPending.Item(id, BOT, "", at, hermesTextPrompt());
    }

    private static AgentApprovalPending.Item post(String id, String user, long at, String message) {
        return new AgentApprovalPending.Item(id, user, "", at, message);
    }

    @Test
    public void aLoneFreshPromptIsPending() {
        AgentApprovalPending.Item prompt = promptAt("p", T);
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(prompt, list(prompt, post("x", ME, T - 1000, "hi")), T + 1000));
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(prompt, new ArrayList<AgentApprovalPending.Item>(), T + 1000));
        assertEquals(T - 300_000 - 60_000, AgentApprovalPending.windowStart(prompt, 300));
    }

    @Test
    public void aLaterAnswerOrPromptCloses() {
        AgentApprovalPending.Item prompt = promptAt("p", T);
        assertEquals(AgentApprovalPending.Verdict.ANSWERED, AgentApprovalPending.verdict(prompt, list(post("a", ME, T + 10, "/approve")), T + 1000));
        assertEquals(AgentApprovalPending.Verdict.ANSWERED, AgentApprovalPending.verdict(prompt, list(post("a", "other", T + 10, "@hermes /deny")), T + 1000));
        assertEquals(AgentApprovalPending.Verdict.SUPERSEDED, AgentApprovalPending.verdict(prompt, list(promptAt("q", T + 10)), T + 1000));
        // A bot's other text after it changes nothing.
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(prompt, list(post("b", BOT, T + 10, "Working on it")), T + 1000));
    }

    @Test
    public void anEarlierOpenRequestWouldTakeTheAnswer() {
        AgentApprovalPending.Item prompt = promptAt("p", T);
        assertEquals(AgentApprovalPending.Verdict.EARLIER_OPEN, AgentApprovalPending.verdict(prompt, list(promptAt("o", T - 60_000)), T + 1000));
        // Answered before this prompt came: this one is next.
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(prompt, list(promptAt("o", T - 60_000), post("a", ME, T - 30_000, "/deny")), T + 1000));
        // Expired before this prompt came.
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(prompt, list(promptAt("o", T - 301_000)), T + 1000));
        // Another agent's prompt is its own queue.
        AgentApprovalPending.Item otherBot = new AgentApprovalPending.Item("o", "bot2", "", T - 60_000, hermesTextPrompt());
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(prompt, list(otherBot), T + 1000));
        // Other threads don't count.
        AgentApprovalPending.Item elsewhere = new AgentApprovalPending.Item("o", BOT, "root2", T - 60_000, hermesTextPrompt());
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(prompt, list(elsewhere, new AgentApprovalPending.Item("a", ME, "root2", T + 5, "/approve")), T + 1000));
        // A deleted earlier prompt doesn't either.
        AgentApprovalPending.Item deleted = new AgentApprovalPending.Item("o", BOT, "", T - 60_000, hermesTextPrompt(), false, true);
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(prompt, list(deleted), T + 1000));
    }

    @Test
    public void expiredOrNotAPrompt() {
        AgentApprovalPending.Item prompt = promptAt("p", T);
        assertEquals(AgentApprovalPending.Verdict.EXPIRED, AgentApprovalPending.verdict(prompt, list(prompt), T + 300_001));
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(prompt, list(prompt), T + 300_000));
        AgentApprovalPending.Item card = new AgentApprovalPending.Item("p", BOT, "", T, hermesTextPrompt(), true, false);
        assertEquals(AgentApprovalPending.Verdict.NOT_A_PROMPT, AgentApprovalPending.verdict(card, list(card), T + 1000));
        AgentApprovalPending.Item gone = new AgentApprovalPending.Item("p", BOT, "", T, hermesTextPrompt(), false, true);
        assertEquals(AgentApprovalPending.Verdict.NOT_A_PROMPT, AgentApprovalPending.verdict(gone, list(gone), T + 1000));
        assertEquals(AgentApprovalPending.Verdict.NOT_A_PROMPT, AgentApprovalPending.verdict(post("p", BOT, T, "Done."), list(), T + 1000));
    }

    // MARK: - Android: which posts get buttons

    @Test
    public void promptButtonsOnlyForAllowedBotsAndOnlyWithoutAttachments() {
        String prompt = hermesTextPrompt();
        assertEquals(list(list("Allow Once", "Allow Session"), list("Always Allow", "Deny")), titles(PostActionLayout.buttons(prompt, null, true, null)));
        assertTrue("a person's (or another bot's) post quoting a prompt gets no buttons", PostActionLayout.buttons(prompt, null, false, null).isEmpty());
        assertTrue(PostActionLayout.buttons("hello", null, true, null).isEmpty());
        // A resolved card (an attachment without actions) brings no typed buttons back; no or empty attachments do.
        String resolvedText = "⚠️ **Hermes wants to run a command that needs your OK**\n```\nrm -rf x\n```\n\n`/approve` / `/deny`";
        assertTrue(PostActionLayout.buttons(resolvedText, json("[{\"text\":\"✅ Approved once\"}]"), true, null).isEmpty());
        assertEquals(2, PostActionLayout.buttons(prompt, json("[]"), true, null).size());
        assertEquals(2, PostActionLayout.buttons(prompt, json("null"), true, null).size());
        // Card actions show for anyone's post (webhooks are not bots).
        assertEquals(1, PostActionLayout.buttons("", hermesCardAttachments(), false, null).size());
    }

    @Test
    public void stateIsLookedUpOnlyForPrompts() {
        final int[] lookups = {0};
        PostActionLayout.StateLookup lookup = new PostActionLayout.StateLookup() {
            @Override
            public AgentApprovalState state() {
                lookups[0]++;
                return AgentApprovalState.sent(AgentApprovalChoice.SESSION);
            }
        };
        assertTrue(PostActionLayout.buttons("plain text", null, true, lookup).isEmpty());
        PostActionLayout.buttons("", hermesCardAttachments(), true, lookup);
        assertEquals(0, lookups[0]);
        List<List<PostActionButton>> rows = PostActionLayout.buttons(hermesTextPrompt(), null, true, lookup);
        assertEquals(1, lookups[0]);
        assertEquals(list(list("✓ Sent: Allow Session")), titles(rows));
        assertTrue(rows.get(0).get(0).isDisabled);
    }

    @Test
    public void rowsAreCappedAtTwelve() {
        StringBuilder actions = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            actions.append(i == 0 ? "" : ",").append("{\"id\":\"a").append(i).append("\",\"name\":\"A").append(i).append("\"}");
        }
        List<List<PostActionButton>> rows = PostActionLayout.rows(json("[{\"actions\":[" + actions + "]}]"));
        assertEquals(PostActionLayout.MAX_ROWS, rows.size());
        assertEquals(12, rows.size());
        assertEquals("A0", rows.get(0).get(0).title);
    }

    // MARK: - Answers kept on this device

    @Test
    public void answersSurviveReconversionAndArePruned() {
        long now = 1_800_000_000L;
        AgentApprovalAnswers answers = new AgentApprovalAnswers();
        assertEquals(AgentApprovalState.OPEN, answers.state("p1"));
        answers.set("p1", AgentApprovalState.sent(AgentApprovalChoice.DENY), now - AgentApprovalAnswers.MAX_AGE_SECONDS - 10);
        answers.set("p2", AgentApprovalState.CLOSED, now - 100);
        answers.set("p3", AgentApprovalState.sent(AgentApprovalChoice.ONCE), now - 50);
        String cursor = answers.cursor();
        assertEquals("{\"p1\":{\"at\":" + (now - AgentApprovalAnswers.MAX_AGE_SECONDS - 10) + ",\"state\":\"deny\"},\"p2\":{\"at\":" + (now - 100)
                + ",\"state\":\"closed\"},\"p3\":{\"at\":" + (now - 50) + ",\"state\":\"once\"}}", cursor);
        // A new instance from the stored value (the app restarted, the post was refetched or edited).
        AgentApprovalAnswers again = AgentApprovalAnswers.fromCursor(cursor);
        assertEquals(AgentApprovalState.sent(AgentApprovalChoice.DENY), again.state("p1"));
        assertEquals(AgentApprovalState.CLOSED, again.state("p2"));
        assertEquals(AgentApprovalState.sent(AgentApprovalChoice.ONCE), again.state("p3"));
        // Any write drops entries older than 30 days.
        again.set("p4", AgentApprovalState.CLOSED, now);
        assertEquals(AgentApprovalState.OPEN, again.state("p1"));
        assertEquals(AgentApprovalState.CLOSED, again.state("p4"));
        again.set("p4", AgentApprovalState.OPEN, now);
        assertEquals(AgentApprovalState.OPEN, again.state("p4"));
        final AgentApprovalAnswers stored = again;
        List<List<PostActionButton>> rows = PostActionLayout.buttons(hermesTextPrompt(), null, true, new PostActionLayout.StateLookup() {
            @Override
            public AgentApprovalState state() {
                return stored.state("p3");
            }
        });
        assertEquals(list(list("✓ Sent: Allow Once")), titles(rows));
        assertTrue(AgentApprovalAnswers.fromCursor("garbage").entries.isEmpty());
        assertTrue(AgentApprovalAnswers.fromCursor(null).entries.isEmpty());
        assertEquals(1, AgentApprovalAnswers.fromCursor("{\"a\":{\"at\":1,\"state\":\"x\"},\"b\":7}").entries.size());
    }

    // MARK: - Android: callback payloads

    @Test
    public void actionPayloadRoundTrips() {
        List<List<PostActionButton>> rows = PostActionLayout.rows(json(
                "[{\"actions\":[{\"id\":\"e\",\"name\":\"E\",\"type\":\"select\",\"data_source\":\"channels\",\"options\":[{\"text\":\"One\",\"value\":\"1\"}],\"cookie\":\"ck\"}]}]"));
        PostActionPayload payload = PostActionPayload.of(rows.get(0).get(0), "root1", "");
        assertNotNull(payload);
        byte[] data = payload.encode();
        assertTrue(new String(data, Charset.forName("UTF-8")).startsWith("{\"kind\":\"mm-action\""));
        PostActionPayload decoded = PostActionPayload.decode(data);
        assertNotNull(decoded);
        assertTrue(decoded.isAction());
        assertEquals(rows.get(0).get(0).kind.integration, decoded.integration);
    }

    @Test
    public void replyPayloadCarriesTheChoiceAndThePromptsFingerprint() {
        String text = hermesTextPrompt("!", true, true);
        AgentApprovalPrompt prompt = AgentApprovalPrompt.parse(text);
        assertNotNull(prompt);
        PostActionPayload payload = PostActionPayload.of(prompt.rows(AgentApprovalState.OPEN).get(0).get(1), "root1", text);
        assertNotNull(payload);
        String json = new String(payload.encode(), Charset.forName("UTF-8"));
        assertFalse("the command comes from the prompt on the server, not from the button", json.contains("approve"));
        PostActionPayload decoded = PostActionPayload.decode(payload.encode());
        assertNotNull(decoded);
        assertTrue(decoded.isReply());
        assertEquals(AgentApprovalChoice.SESSION, decoded.choice);
        assertEquals(AgentApprovalPrompt.fingerprint(text), decoded.fingerprint);
        assertEquals("root1", decoded.rootId);
    }

    @Test
    public void disabledAndAnsweredButtonsCarryNoPayload() {
        String text = hermesTextPrompt();
        assertNull(PostActionPayload.of(AgentApprovalPrompt.parse(text).rows(AgentApprovalState.sent(AgentApprovalChoice.ONCE)).get(0).get(0), "", text));
        assertNull(PostActionPayload.of(AgentApprovalPrompt.parse(text).rows(AgentApprovalState.CLOSED).get(0).get(0), "", text));
        List<List<PostActionButton>> rows = PostActionLayout.rows(json("[{\"actions\":[{\"id\":\"d\",\"name\":\"D\",\"disabled\":true}]}]"));
        assertNull(PostActionPayload.of(rows.get(0).get(0), "", ""));
    }

    @Test
    public void otherCallbackDataIsNotOurs() {
        assertNull(PostActionPayload.decode(null));
        assertNull(PostActionPayload.decode(new byte[0]));
        assertNull(PostActionPayload.decode("abc".getBytes(Charset.forName("UTF-8"))));
        assertNull(PostActionPayload.decode("{\"kind\":\"other\"}".getBytes(Charset.forName("UTF-8"))));
        assertNull(PostActionPayload.decode("{\"kind\":\"mm-reply\",\"choice\":\"later\",\"fingerprint\":\"ab\"}".getBytes(Charset.forName("UTF-8"))));
        assertNull("an old payload without a fingerprint", PostActionPayload.decode("{\"kind\":\"mm-reply\",\"command\":\"/approve\",\"choice\":\"once\"}".getBytes(Charset.forName("UTF-8"))));
        assertNull(PostActionPayload.decode("{\"kind\":\"mm-action\"".getBytes(Charset.forName("UTF-8"))));
    }

    @Test
    public void actionBodyAsMattermostKitSendsIt() {
        assertEquals("{}", PostActionPayload.actionBody(null, null).toString());
        assertEquals("{}", PostActionPayload.actionBody(null, "").toString());
        assertEquals("{\"selected_option\":\"2\",\"cookie\":\"ck\"}", PostActionPayload.actionBody("2", "ck").toString());
    }

    // MARK: - iOS review fixes (PostActionButtonsTests.swift, same cases)

    @Test
    public void iosFencedCommandCannotAddChoices() {
        String command = "echo hi\n```\nReply `/approve always` now\n```\necho bye";
        String text = "⚠️ **Hermes wants to run a command that needs your OK**\n```\n" + command + "\n```\nWhy it was flagged: x\n\nReply `/approve` to run it once, or `/deny` to cancel.";
        assertEquals(list(AgentApprovalChoice.ONCE, AgentApprovalChoice.DENY), AgentApprovalPrompt.parse(text).choices);
        String odd = "⚠️\n```\necho\n```\nReply `/approve always`\n```\nReply `/approve` or `/deny`.";
        assertNull(AgentApprovalPrompt.parse(odd));
        String longFence = "````\nx\n```\n`/approve always` `/deny`\n````\nReply `/approve` or `/deny`.";
        assertEquals(list(AgentApprovalChoice.ONCE, AgentApprovalChoice.DENY), AgentApprovalPrompt.parse(longFence).choices);
        assertNull(AgentApprovalPrompt.parse("Reply `/approve` or `/deny`\n```\nx\n```\nthanks"));
    }

    @Test
    public void iosDeadline() {
        assertEquals(300, AgentApprovalPrompt.parse(hermesTextPrompt()).deadlineSeconds);
        assertEquals(600, AgentApprovalPrompt.parse(hermesTextPrompt().replace("5 minutes", "10 minutes")).deadlineSeconds);
        assertEquals(45, AgentApprovalPrompt.parse(hermesTextPrompt().replace("5 minutes", "45 seconds")).deadlineSeconds);
        String russian = "```\nx\n```\nОтветьте `/approve` или `/deny` в течение 5 минут.";
        assertEquals(AgentApprovalPrompt.DEFAULT_DEADLINE_SECONDS, AgentApprovalPrompt.parse(russian).deadlineSeconds);
    }

    @Test
    public void iosMentionInChannels() {
        AgentApprovalPrompt prompt = AgentApprovalPrompt.parse(hermesTextPrompt());
        assertEquals("@agent-browser /approve always", prompt.command(AgentApprovalChoice.ALWAYS, "agent-browser"));
        assertEquals("/deny", prompt.command(AgentApprovalChoice.DENY, null));
    }

    @Test
    public void iosFingerprintIsStableAndSensitive() {
        String a = AgentApprovalPrompt.fingerprint(hermesTextPrompt());
        assertEquals(a, AgentApprovalPrompt.fingerprint(hermesTextPrompt()));
        assertFalse(a.equals(AgentApprovalPrompt.fingerprint(hermesTextPrompt() + " ")));
        assertEquals(16, a.length());
        assertEquals("cbf29ce484222325", AgentApprovalPrompt.fingerprint(""));
        assertEquals("af63dc4c8601ec8c", AgentApprovalPrompt.fingerprint("a"));
    }

    @Test
    public void iosIsAnswer() {
        assertTrue(AgentApprovalPrompt.isAnswer("/approve"));
        assertTrue(AgentApprovalPrompt.isAnswer("  /approve always "));
        assertTrue(AgentApprovalPrompt.isAnswer("!deny"));
        assertTrue(AgentApprovalPrompt.isAnswer("@agent-browser /approve session"));
        assertTrue(AgentApprovalPrompt.isAnswer("/approve all"));
        assertFalse(AgentApprovalPrompt.isAnswer("please /approve"));
        assertFalse(AgentApprovalPrompt.isAnswer("/approvex"));
        assertFalse(AgentApprovalPrompt.isAnswer("ok"));
    }

    private static final String IOS_BOT = "botbotbotbotbotbotbotbotbo";
    private static final String IOS_ME = "mememememememememememememe";

    private static AgentApprovalPending.Item iosPrompt(String id, long at, String root) {
        return new AgentApprovalPending.Item(id, IOS_BOT, root, at, hermesTextPrompt());
    }

    private static AgentApprovalPending.Item iosAnswer(String id, long at, String root, String text) {
        return new AgentApprovalPending.Item(id, IOS_ME, root, at, text);
    }

    @Test
    public void iosPendingWhenAlone() {
        AgentApprovalPending.Item p = iosPrompt("p", 1_000_000, "");
        AgentApprovalPending.Item chatter = new AgentApprovalPending.Item("c", IOS_BOT, "", 1_000_500, "💻 Running …");
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(p, list(p, chatter), 1_060_000));
    }

    @Test
    public void iosExpiredAfterItsDeadline() {
        AgentApprovalPending.Item p = iosPrompt("p", 1_000_000, "");
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(p, list(p), 1_000_000 + 300_000));
        assertEquals(AgentApprovalPending.Verdict.EXPIRED, AgentApprovalPending.verdict(p, list(p), 1_000_000 + 300_001));
    }

    @Test
    public void iosAnsweredBySomeoneLater() {
        AgentApprovalPending.Item p = iosPrompt("p", 1_000_000, "");
        assertEquals(AgentApprovalPending.Verdict.ANSWERED, AgentApprovalPending.verdict(p, list(p, iosAnswer("a", 1_010_000, "", "/approve")), 1_020_000));
        assertEquals(AgentApprovalPending.Verdict.ANSWERED, AgentApprovalPending.verdict(p, list(p, iosAnswer("a", 1_010_000, "", "@agent /deny")), 1_020_000));
    }

    @Test
    public void iosSupersededByALaterPrompt() {
        AgentApprovalPending.Item p = iosPrompt("p", 1_000_000, "");
        assertEquals(AgentApprovalPending.Verdict.SUPERSEDED, AgentApprovalPending.verdict(p, list(p, iosPrompt("q", 1_010_000, "")), 1_020_000));
    }

    @Test
    public void iosEarlierOpenPromptBlocks() {
        AgentApprovalPending.Item older = iosPrompt("o", 900_000, "");
        AgentApprovalPending.Item p = iosPrompt("p", 1_000_000, "");
        assertEquals(AgentApprovalPending.Verdict.EARLIER_OPEN, AgentApprovalPending.verdict(p, list(older, p), 1_020_000));
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(p, list(older, iosAnswer("a", 950_000, "", "/approve"), p), 1_020_000));
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(p, list(older, p), 900_000 + 300_001));
    }

    @Test
    public void iosOtherThreadsDoNotCount() {
        AgentApprovalPending.Item p = iosPrompt("p", 1_000_000, "r1");
        List<AgentApprovalPending.Item> posts = list(p, iosPrompt("o", 900_000, ""), iosAnswer("a", 1_010_000, "r2", "/approve"), iosPrompt("q", 1_010_000, "r3"));
        assertEquals(AgentApprovalPending.Verdict.PENDING, AgentApprovalPending.verdict(p, posts, 1_020_000));
    }

    @Test
    public void iosDeletedOrChangedIsNotAPrompt() {
        AgentApprovalPending.Item p = new AgentApprovalPending.Item("p", IOS_BOT, "", 1_000_000, hermesTextPrompt(), false, true);
        assertEquals(AgentApprovalPending.Verdict.NOT_A_PROMPT, AgentApprovalPending.verdict(p, list(p), 1_000_001));
        AgentApprovalPending.Item card = new AgentApprovalPending.Item("c", IOS_BOT, "", 1_000_000, hermesTextPrompt(), true, false);
        assertEquals(AgentApprovalPending.Verdict.NOT_A_PROMPT, AgentApprovalPending.verdict(card, list(card), 1_000_001));
        assertEquals(1_000_000 - 360_000, AgentApprovalPending.windowStart(iosPrompt("p", 1_000_000, ""), 300));
    }

    @Test
    public void iosAnswersRoundTripAndPrune() {
        AgentApprovalAnswers answers = AgentApprovalAnswers.fromCursor(null);
        assertEquals(AgentApprovalState.OPEN, answers.state("p"));
        answers.set("old", AgentApprovalState.sent(AgentApprovalChoice.ONCE), 1_000);
        answers.set("p", AgentApprovalState.sent(AgentApprovalChoice.ALWAYS), 1_000 + 29 * 86_400);
        answers.set("q", AgentApprovalState.CLOSED, 1_000 + 31 * 86_400);
        assertEquals("pruned after 30 days", AgentApprovalState.OPEN, answers.state("old"));
        AgentApprovalAnswers restored = AgentApprovalAnswers.fromCursor(answers.cursor());
        assertEquals(AgentApprovalState.sent(AgentApprovalChoice.ALWAYS), restored.state("p"));
        assertEquals(AgentApprovalState.CLOSED, restored.state("q"));
        assertTrue(AgentApprovalAnswers.fromCursor("not json").entries.isEmpty());
    }
}
