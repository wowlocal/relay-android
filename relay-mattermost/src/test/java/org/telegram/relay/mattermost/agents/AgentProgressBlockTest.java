package org.telegram.relay.mattermost.agents;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.util.List;

import org.junit.Test;
import org.telegram.relay.mattermost.text.TextEntity;

/** Port of iOS {@code AgentProgressBlockTests} (docs/relay-agent-progress.md). */
public class AgentProgressBlockTest {
    private static JsonObject sample(String state, String after, boolean reasoning) {
        String json = "{\"v\":1,\"id\":\"t1\",\"seg\":1,\"state\":\"" + state + "\",\"lang\":\"ru\",\"after\":\"" + after + "\",\"started\":1000000,"
            + "\"current\":{\"icon\":\"👆\",\"text\":\"Нажимаю «В корзину»\"},"
            + "\"steps\":["
            + "{\"icon\":\"🌐\",\"text\":\"Открываю dns-shop.ru\",\"detail\":\"client_browser_open: dns-shop.ru\",\"kind\":\"tool\",\"t\":0.4,\"dur\":3.1},"
            + "{\"icon\":\"💬\",\"text\":\"Ищу iPhone 18 Pro в каталоге DNS\",\"kind\":\"note\",\"t\":5.0},"
            + "{\"icon\":\"👀\",\"text\":\"Смотрю на страницу\",\"detail\":\"client_browser_snapshot\",\"kind\":\"tool\",\"quiet\":true,\"t\":6.2,\"err\":true},"
            + "{\"icon\":\"👆\",\"text\":\"Нажимаю «В корзину»\",\"detail\":\"client_browser_click: 7\",\"kind\":\"tool\",\"t\":9.0}]"
            + (state.equals("running") ? "" : ",\"finished\":1125000,\"summary\":\"✓ 3 шага · 2 мин\"")
            + (reasoning ? ",\"reasoning\":[{\"t\":4.8,\"text\":\"The results list has two models\"}]" : "")
            + "}";
        return JsonParser.parseString(json).getAsJsonObject();
    }

    @Test
    public void theBlocksOwnWordsFollowTheAppsLanguage() {
        // rc-1 QA CHAT-024: a Russian app showed «✓ 1 step · 36 s» for an English conversation (iOS follows Telegram).
        try {
            AgentProgressBlock.uiLanguage = () -> "en";
            assertEquals("en", AgentProgressBlock.parse(sample("done", "collapse", false)).lang);
            AgentProgressBlock.uiLanguage = () -> "ru";
            JsonObject english = sample("done", "collapse", false);
            english.addProperty("lang", "en");
            assertEquals("ru", AgentProgressBlock.parse(english).lang);
            english.addProperty("summary", "✓ 3 steps · 2 min");
            assertTrue(AgentProgressBlock.header(AgentProgressBlock.parse(english)), AgentProgressBlock.header(AgentProgressBlock.parse(english)).startsWith("✓ 3 шага"));
            AgentProgressBlock.uiLanguage = null;
            assertEquals("without the app's language, the post's", "en", AgentProgressBlock.parse(english).lang);
        } finally {
            AgentProgressBlock.uiLanguage = null;
        }
    }

    @Test
    public void parsesObjectAndString() {
        AgentProgressBlock.Props props = AgentProgressBlock.parse(sample("running", "collapse", false));
        assertNotNull(props);
        assertEquals(4, props.steps.size());
        assertTrue(props.steps.get(1).note);
        assertTrue(props.steps.get(2).quiet);
        assertTrue(props.steps.get(2).error);
        assertNotNull(AgentProgressBlock.parse(new JsonPrimitive(sample("running", "collapse", false).toString())));
        assertNull(AgentProgressBlock.parse(null));
        assertNull(AgentProgressBlock.parse(JsonParser.parseString("{\"v\":2,\"steps\":[{\"text\":\"x\"}]}")));
        assertNull(AgentProgressBlock.parse(JsonParser.parseString("{\"v\":1,\"steps\":[]}")));
        assertNull(AgentProgressBlock.parse(new JsonPrimitive("not json")));
    }

    @Test
    public void timelineUsesRelativeMinutesAndOneEllipsis() {
        JsonObject source = sample("running", "collapse", false);
        source.getAsJsonObject("current").addProperty("text", "Проверяю…");
        source.getAsJsonArray("steps").get(0).getAsJsonObject().addProperty("t", 65.8);
        String[] lines = AgentProgressBlock.render(AgentProgressBlock.parse(source), null).text.getText().split("\n");
        assertEquals("●  Проверяю…", lines[0]);
        assertEquals("1:05  Открываю dns-shop.ru", lines[1]);
    }

    @Test
    public void runningShowsTheCurrentStepInOneCollapsedQuote() {
        AgentProgressBlock.Rendered rendered = AgentProgressBlock.render(AgentProgressBlock.parse(sample("running", "collapse", false)), new AgentProgressBlock.Settings(false, null));
        String[] lines = rendered.text.getText().split("\n");
        assertEquals("●  Нажимаю «В корзину»…", lines[0]);
        assertEquals("0:00  Открываю dns-shop.ru", lines[1]);
        assertEquals("client_browser_open: dns-shop.ru", lines[2]);
        assertEquals("0:06  Смотрю на страницу · Ошибка", lines[4]);
        assertFalse(rendered.hidden);
        List<TextEntity> entities = rendered.text.getEntities();
        assertEquals(TextEntity.Type.COLLAPSED_QUOTE, entities.get(0).getType());
        assertEquals(1, entities.get(0).getLevel());
        assertEquals(rendered.text.getText().length(), entities.get(0).getLength());
        int secondary = 0;
        for (TextEntity e : entities) {
            if (e.getType() == TextEntity.Type.SECONDARY) {
                secondary++;
            }
        }
        assertEquals(3, secondary);
    }

    @Test
    public void finishedShowsTheSummary() {
        AgentProgressBlock.Props done = AgentProgressBlock.parse(sample("done", "collapse", false));
        assertEquals("✓ 3 шага · 2 мин", AgentProgressBlock.render(done, null).text.getText().split("\n")[0]);
        done.summary = null;
        done.state = "failed";
        assertEquals("!  Ошибка · 3 шага · 2 мин", AgentProgressBlock.header(done));
    }

    @Test
    public void runningShowsMinutesAndRepeats() {
        JsonObject object = sample("running", "collapse", false);
        object.addProperty("updated", 1000000 + 185000);
        object.getAsJsonArray("steps").get(0).getAsJsonObject().addProperty("n", 3);
        String[] lines = AgentProgressBlock.render(AgentProgressBlock.parse(object), null).text.getText().split("\n");
        assertEquals("●  Нажимаю «В корзину»… · 3 мин", lines[0]);
        assertEquals("0:00  Открываю dns-shop.ru ×3", lines[1]);
        object.addProperty("n", "nan");
        object.addProperty("started", 1e300);
        assertNotNull(AgentProgressBlock.parse(object));
    }

    @Test
    public void plurals() {
        assertEquals("✓ 1 шаг · 30 с", AgentProgressBlock.summaryText(1, 30, "ru", "done"));
        assertEquals("✓ 14 шагов · 2 мин", AgentProgressBlock.summaryText(14, 125, "ru", "done"));
        assertEquals("✓ 22 шага · 2 мин", AgentProgressBlock.summaryText(22, 125, "ru", "done"));
        assertEquals("■  Stopped · 1 step · 5 s", AgentProgressBlock.summaryText(1, 5, "en", "stopped"));
    }

    @Test
    public void reasoningOnlyWhenWanted() {
        AgentProgressBlock.Props props = AgentProgressBlock.parse(sample("running", "collapse", true));
        assertFalse(AgentProgressBlock.render(props, new AgentProgressBlock.Settings(false, null)).text.getText().contains("The results list has two models"));
        String[] lines = AgentProgressBlock.render(props, new AgentProgressBlock.Settings(true, null)).text.getText().split("\n");
        assertEquals("0:04  The results list has two models", lines[3]);
        assertEquals("0:05  Ищу iPhone 18 Pro в каталоге DNS", lines[4]);
    }

    @Test
    public void hiddenAfterTheAnswer() {
        AgentProgressBlock.Props kept = AgentProgressBlock.parse(sample("done", "collapse", false));
        assertFalse(AgentProgressBlock.render(kept, null).hidden);
        assertTrue(AgentProgressBlock.render(kept, new AgentProgressBlock.Settings(false, false)).hidden);
        AgentProgressBlock.Props botRemoves = AgentProgressBlock.parse(sample("done", "remove", false));
        assertTrue(AgentProgressBlock.render(botRemoves, null).hidden);
        assertFalse(AgentProgressBlock.render(botRemoves, new AgentProgressBlock.Settings(false, true)).hidden);
        AgentProgressBlock.Props running = AgentProgressBlock.parse(sample("running", "remove", false));
        assertFalse(AgentProgressBlock.render(running, new AgentProgressBlock.Settings(false, false)).hidden);
    }

    @Test
    public void summariesAndDetailsFollowTheSettings() {
        JsonObject object = sample("running", "collapse", true);
        object.add("summaries", JsonParser.parseString("[{\"t\":4.8,\"text\":\"Сравниваю варианты\",\"icon\":\"💭\",\"src\":\"rules\"}]"));
        AgentProgressBlock.Props props = AgentProgressBlock.parse(object);
        assertNotNull(props);
        assertEquals(1, props.summaries.size());
        assertFalse(AgentProgressBlock.render(props, new AgentProgressBlock.Settings(false, null)).text.getText().contains("Сравниваю"));
        String[] lines = AgentProgressBlock.render(props, new AgentProgressBlock.Settings(true, null, true, true)).text.getText().split("\n");
        // Same time: the reasoning first, then the summary, then the step after them (as iOS).
        assertEquals("0:04  The results list has two models", lines[3]);
        assertEquals("0:04  Сравниваю варианты", lines[4]);
        String noDetails = AgentProgressBlock.render(props, new AgentProgressBlock.Settings(false, null, false, false)).text.getText();
        assertFalse(noDetails.contains("client_browser"));
    }
}
