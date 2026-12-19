package org.telegram.relay.mattermost.agents;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;

import java.util.ArrayList;
import java.util.List;

import org.junit.Test;
import org.telegram.relay.mattermost.text.FormattedText;
import org.telegram.relay.mattermost.text.TextEntity;

/** {@code props.relay_voice_transcript}: a voice call's transcript, drawn as a header over one collapsed quote. */
public class AgentVoiceTranscriptTest {
    private static final String SAMPLE = "{\"v\":1,\"call_id\":\"c1\",\"record_post_id\":\"p1\",\"duration_ms\":123000,"
        + "\"agent_name\":\"Agent Browser\",\"lines\":["
        + "{\"role\":\"user\",\"text\":\"Открой настройки\"},"
        + "{\"role\":\"agent\",\"text\":\"Открываю.\\nГотово.\"},"
        + "{\"role\":\"user\",\"text\":\"Спасибо\"}]}";

    private static JsonObject sample() {
        return JsonParser.parseString(SAMPLE).getAsJsonObject();
    }

    private static List<TextEntity> of(FormattedText text, TextEntity.Type type) {
        List<TextEntity> out = new ArrayList<>();
        for (TextEntity e : text.getEntities()) {
            if (e.getType() == type) {
                out.add(e);
            }
        }
        return out;
    }

    private static String covered(FormattedText text, TextEntity e) {
        return text.getText().substring(e.getOffset(), e.getOffset() + e.getLength());
    }

    @Test
    public void parsesTheContract() {
        AgentVoiceTranscript.Props props = AgentVoiceTranscript.parse(sample());
        assertNotNull(props);
        assertEquals("c1", props.callId);
        assertEquals("p1", props.recordPostId);
        assertEquals(123000, props.durationMs);
        assertEquals("Agent Browser", props.agentName);
        assertEquals(3, props.lines.size());
        assertTrue(props.lines.get(1).agent);
        assertEquals("Открываю. Готово.", props.lines.get(1).text); // one line per turn
    }

    @Test
    public void russianHeaderOverACollapsedQuoteOfBoldSpeakers() {
        FormattedText text = AgentVoiceTranscript.render(AgentVoiceTranscript.parse(sample()), "ru");
        assertEquals("Расшифровка звонка · 2 мин\nВы: Открой настройки\nAgent Browser: Открываю. Готово.\nВы: Спасибо", text.getText());
        List<TextEntity> quotes = of(text, TextEntity.Type.COLLAPSED_QUOTE);
        assertEquals(1, quotes.size());
        assertEquals(text.getText().indexOf("Вы:"), quotes.get(0).getOffset());
        assertEquals(text.getText().length(), quotes.get(0).getOffset() + quotes.get(0).getLength());
        assertTrue("the header stays outside the quote", quotes.get(0).getOffset() > 0);
        List<TextEntity> bold = of(text, TextEntity.Type.BOLD);
        assertEquals(3, bold.size());
        assertEquals("Вы", covered(text, bold.get(0)));
        assertEquals("Agent Browser", covered(text, bold.get(1)));
        assertEquals("Вы", covered(text, bold.get(2)));
    }

    @Test
    public void englishWords() {
        FormattedText text = AgentVoiceTranscript.render(AgentVoiceTranscript.parse(sample()), "en");
        assertTrue(text.getText().startsWith("Call transcript · 2 min\nYou: Открой настройки\n"));
    }

    @Test
    public void durations() {
        AgentVoiceTranscript.Props props = AgentVoiceTranscript.parse(sample());
        props.durationMs = 42_400;
        assertEquals("Расшифровка звонка · 42 с", AgentVoiceTranscript.header(props, "ru"));
        assertEquals("Call transcript · 42 s", AgentVoiceTranscript.header(props, "en"));
        props.durationMs = 150_000;
        assertEquals("Call transcript · 3 min", AgentVoiceTranscript.header(props, "en"));
        props.durationMs = -1;
        assertEquals("Call transcript", AgentVoiceTranscript.header(props, "en"));
    }

    @Test
    public void agentWithoutANameIsTheAgent() {
        JsonObject o = sample();
        o.remove("agent_name");
        FormattedText text = AgentVoiceTranscript.render(AgentVoiceTranscript.parse(o), "ru");
        assertTrue(text.getText().contains("\nАгент: Открываю."));
    }

    @Test
    public void otherVersionsAndEmptyTranscriptsKeepTheMarkdown() {
        JsonObject v2 = sample();
        v2.addProperty("v", 2);
        assertNull(AgentVoiceTranscript.parse(v2));
        JsonObject noVersion = sample();
        noVersion.remove("v");
        assertNull(AgentVoiceTranscript.parse(noVersion));
        JsonObject stringVersion = sample();
        stringVersion.addProperty("v", "1");
        assertNull(AgentVoiceTranscript.parse(stringVersion));
        assertNull(AgentVoiceTranscript.parse(JsonParser.parseString("{\"v\":1,\"lines\":[]}")));
        assertNull(AgentVoiceTranscript.parse(JsonParser.parseString("{\"v\":1,\"lines\":[{\"role\":\"system\",\"text\":\"x\"},{\"role\":\"user\",\"text\":\"  \"}]}")));
        assertNull(AgentVoiceTranscript.parse(new JsonPrimitive("not json")));
        assertNull(AgentVoiceTranscript.parse(null));
    }

    @Test
    public void acceptsTheObjectAsAJsonString() {
        assertNotNull(AgentVoiceTranscript.parse(new JsonPrimitive(SAMPLE)));
    }

    @Test
    public void aVeryLongTranscriptIsCutAndStaysOneQuote() {
        StringBuilder json = new StringBuilder("{\"v\":1,\"duration_ms\":3600000,\"lines\":[");
        for (int i = 0; i < 1000; i++) {
            json.append(i == 0 ? "" : ",").append("{\"role\":\"").append(i % 2 == 0 ? "user" : "agent").append("\",\"text\":\"");
            for (int k = 0; k < 30; k++) {
                json.append("слово ");
            }
            json.append("\"}");
        }
        json.append("]}");
        AgentVoiceTranscript.Props props = AgentVoiceTranscript.parse(JsonParser.parseString(json.toString()));
        assertEquals(AgentVoiceTranscript.MAX_LINES, props.lines.size());
        FormattedText text = AgentVoiceTranscript.render(props, "en");
        assertTrue(text.getText().length() <= AgentVoiceTranscript.MAX_TEXT + 2);
        assertTrue(text.getText().endsWith("\n…"));
        assertEquals(1, of(text, TextEntity.Type.COLLAPSED_QUOTE).size());
        assertTrue(text.getText().startsWith("Call transcript · 60 min\n"));
    }
}
