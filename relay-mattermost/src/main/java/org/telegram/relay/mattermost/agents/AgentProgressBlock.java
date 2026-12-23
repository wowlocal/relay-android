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
 * A bot's progress post in plain words (docs/relay-agent-progress.md): {@code props.relay_progress}, set by the Hermes
 * plugin on the post Hermes edits during a turn, drawn as one block quote collapsed to its first line (the current
 * step; once the turn ended the summary «✓ 14 шагов · 2 мин}) that expands into every step, each with its technical
 * detail as a secondary line and, when the person wants it, the model's reasoning between them.
 *
 * <p>Port of iOS {@code MattermostSyncCore.AgentProgressBlock}. Pure Java: unit-tested in relay-mattermost.
 */
public final class AgentProgressBlock {
    /** The app's interface language ("ru" / "en"), read when a block is parsed; null: the post's {@code lang}. */
    public interface UiLanguage {
        String get();
    }

    /** Set by the app (Relay: LocaleController's language); unset in tests. */
    public static volatile UiLanguage uiLanguage;

    public static final String PROPS_KEY = "relay_progress";
    static final int MAX_STEPS = 200;
    static final int MAX_REASONING = 40;
    static final int MAX_TEXT = 200;
    static final int MAX_DETAIL = 300;
    static final int MAX_REASONING_TEXT = 1200;

    private AgentProgressBlock() {
    }

    /** One step of the turn. */
    public static final class Step {
        public final String icon;
        public final String text;
        public final String detail;
        public final boolean note;
        public final boolean quiet;
        public final boolean error;
        public final double t;
        /** The same step repeated (shown as ×n). */
        public final int count;

        Step(String icon, String text, String detail, boolean note, boolean quiet, boolean error, double t, int count) {
            this.icon = icon;
            this.text = text;
            this.detail = detail;
            this.note = note;
            this.quiet = quiet;
            this.error = error;
            this.t = t;
            this.count = Math.max(1, count);
        }
    }

    /** The parsed props. */
    public static final class Props {
        public String id = "";
        public int seg = 1;
        /** running, done, failed or stopped. */
        public String state = "running";
        public String lang = "en";
        public boolean removeAfterAnswer;
        public long started;
        public long finished = -1;
        /** Milliseconds of the post's last write (a running line shows the minutes since {@link #started}). */
        public long updated = -1;
        public String summary;
        public String currentIcon;
        public String currentText;
        public final List<Step> steps = new ArrayList<>();
        public final List<double[]> reasoningTimes = new ArrayList<>();
        public final List<String> reasoning = new ArrayList<>();
        /** Live summaries (0.25.4, the person's opt-in): "icon text" lines and their times. */
        public final List<String> summaries = new ArrayList<>();
        public final List<double[]> summaryTimes = new ArrayList<>();
        public int dropped;

        public boolean isFinished() {
            return !"running".equals(state);
        }
    }

    /** What the person chose (Settings › Chat Settings › Agent progress). {@code keepAfterAnswer} null: the bot's default. */
    public static final class Settings {
        public final boolean showReasoning;
        public final Boolean keepAfterAnswer;
        /** Each step's technical line in the expanded history. */
        public final boolean showDetails;
        /** The live summaries between the steps in the expanded history. */
        public final boolean showSummaries;

        public Settings(boolean showReasoning, Boolean keepAfterAnswer) {
            this(showReasoning, keepAfterAnswer, true, false);
        }

        public Settings(boolean showReasoning, Boolean keepAfterAnswer, boolean showDetails, boolean showSummaries) {
            this.showReasoning = showReasoning;
            this.keepAfterAnswer = keepAfterAnswer;
            this.showDetails = showDetails;
            this.showSummaries = showSummaries;
        }
    }

    /** The message: its text and entities, and whether the person removes it (finished, steps not kept). */
    public static final class Rendered {
        public final FormattedText text;
        public final boolean hidden;
        public final boolean finished;

        Rendered(FormattedText text, boolean hidden, boolean finished) {
            this.text = text;
            this.hidden = hidden;
            this.finished = finished;
        }
    }

    /** The props of a post's {@code relay_progress} value (an object, or that object as a JSON string); null when there is none, a newer version, or nothing to show. */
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
        if (version != null && version.intValue() != 1) {
            return null;
        }
        Props props = new Props();
        String id = string(object, "id", 64);
        props.id = id != null ? id : "";
        Double seg = number(object, "seg");
        props.seg = seg != null ? Math.max(1, seg.intValue()) : 1;
        String state = string(object, "state", 16);
        if ("done".equals(state) || "failed".equals(state) || "stopped".equals(state)) {
            props.state = state;
        }
        // The block's own words (the summary, «Работаю…») follow the app's language when the app sets it, as iOS's
        // RelayProgressProps.uiLanguage (pipeline CHAT-001, rc-1 QA CHAT-024); the bot's step texts stay as written.
        UiLanguage ui = uiLanguage;
        String app = ui != null ? ui.get() : null;
        props.lang = app != null ? ("ru".equals(app) ? "ru" : "en") : ("ru".equals(string(object, "lang", 8)) ? "ru" : "en");
        props.removeAfterAnswer = "remove".equals(string(object, "after", 16));
        Double started = number(object, "started");
        props.started = started != null ? started.longValue() : 0;
        Double finished = number(object, "finished");
        props.finished = finished != null ? finished.longValue() : -1;
        Double updated = number(object, "updated");
        props.updated = updated != null ? updated.longValue() : -1;
        props.summary = string(object, "summary", 80);
        JsonElement current = object.get("current");
        if (current != null && current.isJsonObject()) {
            props.currentText = string(current.getAsJsonObject(), "text", MAX_TEXT);
            String icon = string(current.getAsJsonObject(), "icon", 8);
            props.currentIcon = icon != null ? icon : "⚙️";
        }
        JsonElement steps = object.get("steps");
        if (steps != null && steps.isJsonArray()) {
            JsonArray array = steps.getAsJsonArray();
            for (int i = Math.max(0, array.size() - MAX_STEPS); i < array.size(); i++) {
                if (!array.get(i).isJsonObject()) {
                    continue;
                }
                JsonObject step = array.get(i).getAsJsonObject();
                String text = string(step, "text", MAX_TEXT);
                if (text == null) {
                    continue;
                }
                String icon = string(step, "icon", 8);
                Double t = number(step, "t");
                Double n = number(step, "n");
                props.steps.add(new Step(icon != null ? icon : "⚙️", text, string(step, "detail", MAX_DETAIL),
                    "note".equals(string(step, "kind", 8)), bool(step, "quiet"), bool(step, "err"), t != null ? t : 0,
                    n != null ? (int) Math.max(1, Math.min(9999, n)) : 1));
            }
        }
        JsonElement reasoning = object.get("reasoning");
        if (reasoning != null && reasoning.isJsonArray()) {
            JsonArray array = reasoning.getAsJsonArray();
            for (int i = Math.max(0, array.size() - MAX_REASONING); i < array.size(); i++) {
                if (!array.get(i).isJsonObject()) {
                    continue;
                }
                JsonObject entry = array.get(i).getAsJsonObject();
                String text = string(entry, "text", MAX_REASONING_TEXT);
                if (text == null) {
                    continue;
                }
                Double t = number(entry, "t");
                props.reasoning.add(text);
                props.reasoningTimes.add(new double[] {t != null ? t : 0});
            }
        }
        JsonElement summaries = object.get("summaries");
        if (summaries != null && summaries.isJsonArray()) {
            JsonArray array = summaries.getAsJsonArray();
            for (int i = Math.max(0, array.size() - MAX_REASONING); i < array.size(); i++) {
                if (!array.get(i).isJsonObject()) {
                    continue;
                }
                JsonObject entry = array.get(i).getAsJsonObject();
                String text = string(entry, "text", 120);
                if (text == null) {
                    continue;
                }
                Double t = number(entry, "t");
                props.summaries.add(text);
                props.summaryTimes.add(new double[] {t != null ? t : 0});
            }
        }
        Double dropped = number(object, "dropped");
        props.dropped = dropped != null ? Math.max(0, dropped.intValue()) : 0;
        if (props.steps.isEmpty() && props.currentText == null) {
            return null;
        }
        return props;
    }

    /** «✓ 14 шагов · 2 мин» / "✓ 14 steps · 2 min" (the plugin sends the same as {@code summary}). */
    public static String summaryText(int steps, double seconds, String lang, String state) {
        long secs = Math.max(0, Math.round(seconds));
        String duration;
        if (secs < 60) {
            duration = "ru".equals(lang) ? secs + " с" : secs + " s";
        } else {
            long minutes = Math.round(secs / 60.0);
            duration = "ru".equals(lang) ? minutes + " мин" : minutes + " min";
        }
        String count;
        String mark;
        if ("ru".equals(lang)) {
            int n10 = steps % 10;
            int n100 = steps % 100;
            String word = (n10 == 1 && n100 != 11) ? "шаг" : (n10 >= 2 && n10 <= 4 && !(n100 >= 12 && n100 <= 14)) ? "шага" : "шагов";
            count = steps + " " + word;
            mark = "failed".equals(state) ? "!  Ошибка ·" : "stopped".equals(state) ? "■  Остановлено ·" : "✓";
        } else {
            count = steps + " step" + (steps == 1 ? "" : "s");
            mark = "failed".equals(state) ? "!  Failed ·" : "stopped".equals(state) ? "■  Stopped ·" : "✓";
        }
        return mark + " " + count + " · " + duration;
    }

    public static String summary(Props props) {
        // The plugin's summary is in the conversation's language: with the app's language set, the block words it
        // itself (CHAT-024: «✓ 1 step · 19 s» in the Russian app; iOS the same).
        if (props.summary != null && uiLanguage == null) {
            return props.summary;
        }
        int count = 0;
        for (Step step : props.steps) {
            if (!step.note) {
                count += step.count;
            }
        }
        double seconds = props.finished >= 0 ? Math.max(0, props.finished - props.started) / 1000.0 : 0;
        return summaryText(count, seconds, props.lang, props.state);
    }

    /** The first line: the summary once finished, else the current step. */
    public static String header(Props props) {
        if (props.isFinished()) {
            return summary(props);
        }
        String line = "●  " + runningHeader(props);
        if (!line.endsWith("…") && !line.endsWith("...")) line += "…";
        if (props.updated > 0 && props.started > 0 && props.updated - props.started >= 60_000) {
            long minutes = (props.updated - props.started) / 60_000;
            line += "ru".equals(props.lang) ? " · " + minutes + " мин" : " · " + minutes + " min";
        }
        return line;
    }

    private static String runningHeader(Props props) {
        if (props.currentText != null) {
            return props.currentText;
        }
        Step last = null;
        for (Step step : props.steps) {
            if (!step.quiet) {
                last = step;
            }
        }
        if (last == null && !props.steps.isEmpty()) {
            last = props.steps.get(props.steps.size() - 1);
        }
        if (last != null) {
            return last.text;
        }
        return "ru".equals(props.lang) ? "Работаю" : "Working";
    }

    private static String timed(double seconds, String value) {
        int time = (int) Math.min(1e7, Math.max(0, seconds));
        return String.format(java.util.Locale.ROOT, "%d:%02d  ", time / 60, time % 60) + value;
    }

    public static Rendered render(Props props, Settings settings) {
        boolean keep = settings != null && settings.keepAfterAnswer != null ? settings.keepAfterAnswer : !props.removeAfterAnswer;
        boolean hidden = props.isFinished() && !keep;
        boolean showReasoning = settings != null && settings.showReasoning;

        StringBuilder text = new StringBuilder(header(props));
        List<TextEntity> entities = new ArrayList<>();
        if (props.dropped > 0) {
            appendLine(text, entities, "ru".equals(props.lang) ? "… ещё " + props.dropped + " раньше" : "… " + props.dropped + " earlier", true);
        }
        boolean showDetails = settings == null || settings.showDetails;
        // Reasoning and live summaries, in time order, before the step after them (a stable merge: equal times keep
        // reasoning first, as iOS does).
        List<double[]> noteTimes = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        if (showReasoning) {
            for (int i = 0; i < props.reasoning.size(); i++) {
                noteTimes.add(props.reasoningTimes.get(i));
                notes.add(props.reasoning.get(i));
            }
        }
        if (settings != null && settings.showSummaries) {
            for (int i = 0; i < props.summaries.size(); i++) {
                int at = noteTimes.size();
                while (at > 0 && noteTimes.get(at - 1)[0] > props.summaryTimes.get(i)[0]) {
                    at--;
                }
                noteTimes.add(at, props.summaryTimes.get(i));
                notes.add(at, props.summaries.get(i));
            }
        }
        int r = 0;
        for (Step step : props.steps) {
            while (r < notes.size() && noteTimes.get(r)[0] <= step.t) {
                appendLine(text, entities, timed(noteTimes.get(r)[0], notes.get(r)), true);
                r++;
            }
            String title = step.text + (step.count > 1 ? " ×" + step.count : "")
                    + (step.error ? ("ru".equals(props.lang) ? " · Ошибка" : " · Failed") : "");
            appendLine(text, entities, timed(step.t, title), false);
            if (showDetails && step.detail != null) {
                appendLine(text, entities, step.detail, true);
            }
        }
        while (r < notes.size()) {
            appendLine(text, entities, timed(noteTimes.get(r)[0], notes.get(r)), true);
            r++;
        }
        entities.add(0, TextEntity.collapsedQuote(0, text.length(), 1));
        return new Rendered(new FormattedText(text.toString(), entities), hidden, props.isFinished());
    }

    private static void appendLine(StringBuilder text, List<TextEntity> entities, String line, boolean secondary) {
        text.append('\n');
        int start = text.length();
        text.append(line);
        if (secondary) {
            entities.add(TextEntity.of(TextEntity.Type.SECONDARY, start, text.length() - start));
        }
    }

    // MARK: JSON helpers

    private static String string(JsonObject object, String key, int limit) {
        JsonElement value = object.get(key);
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            return null;
        }
        String clean = value.getAsString().replace('\n', ' ').replace('\r', ' ').trim();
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
        if (value == null || !value.isJsonPrimitive()) {
            return null;
        }
        try {
            return value.getAsDouble();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static boolean bool(JsonObject object, String key) {
        JsonElement value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isBoolean() && value.getAsBoolean();
    }
}
