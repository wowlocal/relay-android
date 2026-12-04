package org.telegram.relay.mattermost.actions;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import org.junit.Test;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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
        List<List<PostActionButton>> rows = prompt.rows(null);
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
        assertEquals(list(list("Allow Once", "Allow Session"), list("Deny")), titles(noPermanent.rows(null)));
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
    public void answeredPromptIsOneDisabledButton() {
        AgentApprovalPrompt prompt = AgentApprovalPrompt.parse(hermesTextPrompt());
        assertNotNull(prompt);
        List<List<PostActionButton>> rows = prompt.rows(AgentApprovalChoice.ALWAYS);
        assertEquals(1, rows.size());
        assertEquals(list("✓ Always Allow"), titles(rows).get(0));
        assertTrue(rows.get(0).get(0).isDisabled);
        assertEquals(PostActionButton.Kind.answered(), rows.get(0).get(0).kind);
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

    // MARK: - Android: which posts get buttons

    @Test
    public void promptButtonsOnlyForBotsAndOnlyWithoutCardActions() {
        String prompt = hermesTextPrompt();
        assertEquals(list(list("Allow Once", "Allow Session"), list("Always Allow", "Deny")), titles(PostActionLayout.buttons(prompt, null, true, null)));
        assertTrue("a person's post quoting a prompt gets no buttons", PostActionLayout.buttons(prompt, null, false, null).isEmpty());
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
    public void answeredStateIsLookedUpOnlyForPrompts() {
        final int[] lookups = {0};
        PostActionLayout.AnswerLookup lookup = new PostActionLayout.AnswerLookup() {
            @Override
            public AgentApprovalChoice answered() {
                lookups[0]++;
                return AgentApprovalChoice.SESSION;
            }
        };
        assertTrue(PostActionLayout.buttons("plain text", null, true, lookup).isEmpty());
        PostActionLayout.buttons("", hermesCardAttachments(), true, lookup);
        assertEquals(0, lookups[0]);
        List<List<PostActionButton>> rows = PostActionLayout.buttons(hermesTextPrompt(), null, true, lookup);
        assertEquals(1, lookups[0]);
        assertEquals(list(list("✓ Allow Session")), titles(rows));
        assertTrue(rows.get(0).get(0).isDisabled);
    }

    @Test
    public void answersSurviveReconversion() {
        final Map<String, String> kv = new HashMap<String, String>();
        PostActionAnswers.Store store = new PostActionAnswers.Store() {
            @Override
            public String get(String key) {
                return kv.get(key);
            }

            @Override
            public void put(String key, String value) {
                kv.put(key, value);
            }
        };
        final PostActionAnswers answers = new PostActionAnswers(store);
        assertNull(answers.answered("p1"));
        answers.remember("p1", AgentApprovalChoice.DENY);
        assertEquals("answered: deny", kv.get("post_action_answer:p1"));
        // A new instance over the same store (the app restarted, the post was refetched or edited).
        final PostActionAnswers again = new PostActionAnswers(store);
        assertEquals(AgentApprovalChoice.DENY, again.answered("p1"));
        assertNull(again.answered("p2"));
        List<List<PostActionButton>> rows = PostActionLayout.buttons(hermesTextPrompt(), null, true, new PostActionLayout.AnswerLookup() {
            @Override
            public AgentApprovalChoice answered() {
                return again.answered("p1");
            }
        });
        assertEquals(list(list("✓ Deny")), titles(rows));
        assertEquals(PostActionButton.Style.DANGER, rows.get(0).get(0).style);
        kv.put("post_action_answer:p3", "garbage");
        assertNull(again.answered("p3"));
    }

    @Test
    public void replyIsSentOnlyWhileThePromptStillAsksForIt() {
        String prompt = hermesTextPrompt();
        assertTrue(AgentApprovalPrompt.stillAsks(prompt, null, "/approve session", AgentApprovalChoice.SESSION));
        assertFalse("another command than the prompt names", AgentApprovalPrompt.stillAsks(prompt, null, "!approve session", AgentApprovalChoice.SESSION));
        assertFalse("a choice the prompt doesn't offer", AgentApprovalPrompt.stillAsks(hermesTextPrompt("/", true, false), null, "/approve always", AgentApprovalChoice.ALWAYS));
        assertFalse("the prompt was edited away", AgentApprovalPrompt.stillAsks("Done.", null, "/deny", AgentApprovalChoice.DENY));
        assertFalse("the card was resolved", AgentApprovalPrompt.stillAsks(prompt, json("[{\"text\":\"✅ Approved once\"}]"), "/deny", AgentApprovalChoice.DENY));
        assertFalse(AgentApprovalPrompt.stillAsks(prompt, null, "/deny", null));
    }

    // MARK: - Android: callback payloads

    @Test
    public void actionPayloadRoundTrips() {
        List<List<PostActionButton>> rows = PostActionLayout.rows(json(
                "[{\"actions\":[{\"id\":\"e\",\"name\":\"E\",\"type\":\"select\",\"data_source\":\"channels\",\"options\":[{\"text\":\"One\",\"value\":\"1\"}],\"cookie\":\"ck\"}]}]"));
        PostActionPayload payload = PostActionPayload.of(rows.get(0).get(0), "root1");
        assertNotNull(payload);
        byte[] data = payload.encode();
        assertTrue(new String(data, Charset.forName("UTF-8")).startsWith("{\"kind\":\"mm-action\""));
        PostActionPayload decoded = PostActionPayload.decode(data);
        assertNotNull(decoded);
        assertTrue(decoded.isAction());
        assertEquals(rows.get(0).get(0).kind.integration, decoded.integration);
    }

    @Test
    public void replyPayloadRoundTrips() {
        AgentApprovalPrompt prompt = AgentApprovalPrompt.parse(hermesTextPrompt("!", true, true));
        assertNotNull(prompt);
        PostActionPayload payload = PostActionPayload.of(prompt.rows(null).get(0).get(1), "root1");
        assertNotNull(payload);
        PostActionPayload decoded = PostActionPayload.decode(payload.encode());
        assertNotNull(decoded);
        assertTrue(decoded.isReply());
        assertEquals("!approve session", decoded.command);
        assertEquals(AgentApprovalChoice.SESSION, decoded.choice);
        assertEquals("root1", decoded.rootId);
    }

    @Test
    public void disabledAndAnsweredButtonsCarryNoPayload() {
        assertNull(PostActionPayload.of(AgentApprovalPrompt.parse(hermesTextPrompt()).rows(AgentApprovalChoice.ONCE).get(0).get(0), ""));
        List<List<PostActionButton>> rows = PostActionLayout.rows(json("[{\"actions\":[{\"id\":\"d\",\"name\":\"D\",\"disabled\":true}]}]"));
        assertNull(PostActionPayload.of(rows.get(0).get(0), ""));
    }

    @Test
    public void otherCallbackDataIsNotOurs() {
        assertNull(PostActionPayload.decode(null));
        assertNull(PostActionPayload.decode(new byte[0]));
        assertNull(PostActionPayload.decode("abc".getBytes(Charset.forName("UTF-8"))));
        assertNull(PostActionPayload.decode("{\"kind\":\"other\"}".getBytes(Charset.forName("UTF-8"))));
        assertNull(PostActionPayload.decode("{\"kind\":\"mm-reply\",\"command\":\"/approve\",\"choice\":\"later\"}".getBytes(Charset.forName("UTF-8"))));
        assertNull(PostActionPayload.decode("{\"kind\":\"mm-action\"".getBytes(Charset.forName("UTF-8"))));
    }

    @Test
    public void actionBodyAsMattermostKitSendsIt() {
        assertEquals("{}", PostActionPayload.actionBody(null, null).toString());
        assertEquals("{}", PostActionPayload.actionBody(null, "").toString());
        assertEquals("{\"selected_option\":\"2\",\"cookie\":\"ck\"}", PostActionPayload.actionBody("2", "ck").toString());
    }
}
