package org.telegram.relay.mattermost.agents;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.util.ArrayList;
import java.util.List;

import org.telegram.relay.mattermost.text.FormattedText;
import org.telegram.relay.mattermost.text.TextEntity;

/**
 * The transcript of a voice call with an agent: after the call (and the plugin's {@code custom_relay_call} record) the
 * voice worker posts, as the bot, a normal post whose {@code props.relay_voice_transcript} is
 * <pre>{"v":1,"call_id":"…","record_post_id":"…","duration_ms":123000,"agent_name":"Agent Browser",
 *  "lines":[{"role":"user","text":"…"},{"role":"agent","text":"…"}]}</pre>
 * and whose {@code message} is a markdown fallback. Relay draws it Telegram-like: a first line «Расшифровка звонка ·
 * 2 мин» ("Call transcript · 2 min", in the app's language) and under it one expandable block quote, collapsed, with
 * every line, each starting with its speaker in bold («Вы» / "You", or the agent's name). Any other version, or
 * nothing to show, keeps the markdown message.
 *
 * <p>Pure Java: unit-tested in relay-mattermost. The same contract as iOS.
 */
public final class AgentVoiceTranscript {
    public static final String PROPS_KEY = "relay_voice_transcript";
    static final int MAX_LINES = 400;
    static final int MAX_LINE_TEXT = 2000;
    static final int MAX_NAME = 64;
    /** Telegram draws long messages in blocks; Mattermost posts end at 16383 characters. */
    static final int MAX_TEXT = 16000;

    private AgentVoiceTranscript() {
    }

    public static final class Line {
        /** {@code user} or {@code agent}. */
        public final boolean agent;
        public final String text;

        Line(boolean agent, String text) {
            this.agent = agent;
            this.text = text;
        }
    }

    public static final class Props {
        public String callId;
        public String recordPostId;
        /** -1: not given. */
        public long durationMs = -1;
        public String agentName;
        public final List<Line> lines = new ArrayList<>();
    }

    /** The props of a post's {@code relay_voice_transcript} (an object or that object as a JSON string); null for any other version or no lines. */
    public static Props parse(JsonElement value) {
        JsonObject object = null;
        try {
            if (value != null && value.isJsonObject()) {
                object = value.getAsJsonObject();
            } else if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) {
                JsonElement parsed = JsonParser.parseString(value.getAsString());
                if (parsed.isJsonObject()) {
                    object = parsed.getAsJsonObject();
                }
            }
        } catch (RuntimeException e) {
            return null;
        }
        if (object == null) {
            return null;
        }
        Double version = number(object, "v");
        if (version == null || version != 1.0) {
            return null;
        }
        Props props = new Props();
        props.callId = string(object, "call_id", 64);
        props.recordPostId = string(object, "record_post_id", 64);
        Double duration = number(object, "duration_ms");
        props.durationMs = duration != null && duration >= 0 ? duration.longValue() : -1;
        props.agentName = string(object, "agent_name", MAX_NAME);
        JsonElement lines = object.get("lines");
        if (lines != null && lines.isJsonArray()) {
            JsonArray array = lines.getAsJsonArray();
            for (int i = 0; i < array.size() && props.lines.size() < MAX_LINES; i++) {
                if (!array.get(i).isJsonObject()) {
                    continue;
                }
                JsonObject line = array.get(i).getAsJsonObject();
                String role = string(line, "role", 16);
                String text = string(line, "text", MAX_LINE_TEXT);
                if (text == null || !("user".equals(role) || "agent".equals(role))) {
                    continue;
                }
                props.lines.add(new Line("agent".equals(role), text));
            }
        }
        return props.lines.isEmpty() ? null : props;
    }

    /** «Расшифровка звонка · 2 мин» / "Call transcript · 2 min"; without a duration only the title. */
    public static String header(Props props, String lang) {
        boolean ru = "ru".equals(lang);
        String title = ru ? "Расшифровка звонка" : "Call transcript";
        if (props.durationMs < 0) {
            return title;
        }
        long secs = Math.round(props.durationMs / 1000.0);
        String duration;
        if (secs < 60) {
            duration = ru ? secs + " с" : secs + " s";
        } else {
            long minutes = Math.round(secs / 60.0);
            duration = ru ? minutes + " мин" : minutes + " min";
        }
        return title + " · " + duration;
    }

    /** The message: the header line, then one collapsed quote holding every line ("<b>Вы</b>: …"). */
    public static FormattedText render(Props props, String lang) {
        boolean ru = "ru".equals(lang);
        String you = ru ? "Вы" : "You";
        String agent = props.agentName != null ? props.agentName : (ru ? "Агент" : "Agent");
        StringBuilder text = new StringBuilder(header(props, lang));
        List<TextEntity> entities = new ArrayList<>();
        int quoteStart = text.length() + 1;
        for (Line line : props.lines) {
            String speaker = line.agent ? agent : you;
            if (text.length() + 1 + speaker.length() + 2 + line.text.length() > MAX_TEXT) {
                text.append('\n').append('…');
                break;
            }
            text.append('\n');
            int start = text.length();
            text.append(speaker);
            entities.add(TextEntity.of(TextEntity.Type.BOLD, start, speaker.length()));
            text.append(": ").append(line.text);
        }
        // Telegram's expandable quote, collapsed to its first three lines until tapped.
        entities.add(0, TextEntity.collapsedQuote(quoteStart, text.length() - quoteStart, 3));
        return new FormattedText(text.toString(), entities);
    }

    // MARK: JSON helpers

    private static String string(JsonObject object, String key, int limit) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            return null;
        }
        String clean = value.getAsString().replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').trim();
        if (clean.isEmpty()) {
            return null;
        }
        int count = clean.codePointCount(0, clean.length());
        if (count > limit) {
            clean = clean.substring(0, clean.offsetByCodePoints(0, limit - 1)) + "…";
        }
        return clean;
    }

    private static Double number(JsonObject object, String key) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            return null;
        }
        try {
            return value.getAsDouble();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
