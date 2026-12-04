package org.telegram.relay.mattermost.agents;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * What a bot's post in an agent turn is (thread follow, docs/relay/THREAD-FOLLOW.md, "Turns"). Port of iOS
 * {@code MattermostSyncCore/Agents/AgentProgressText.swift}, itself a port of {@code is_status_post} in
 * {@code tools/hermes-relay-browser/relay_browser/thread_context.py}; keep the three in step.
 *
 * <p>Hermes posts its tool progress as one post it edits as tools run ({@code gateway/run_turn_progress.py}, the
 * {@code gateway.progress.*} and {@code display.verb.*} lines): "📖 client_browser_page_text...", "🐍 Running code
 * import re…", "💻 terminal" before a code block. Such a post shows the bot is still working; it is not the answer.
 * The voice transcript echo ("🎙️ \"…\"") is not an answer either.
 */
public final class AgentProgressText {
    private AgentProgressText() {
    }

    public enum Kind {
        /** Every line is a Hermes progress line (a code block after a tool header counts with it). */
        PROGRESS,
        /** The gateway's transcript of the person's voice message. */
        TRANSCRIPT,
        /** Anything else: an answer, a question, an approval card. */
        ANSWER
    }

    static final int TRANSCRIPT_MARK = 0x1F399;

    /** {@code display.verb.*} (English: the gateway's locale is English for every profile here). */
    static final String[] VERBS = {"Searching the web", "Reading skill", "Listing skills", "Updating skill", "Searching past sessions",
            "Searching files", "Running code", "Generating image", "Generating video", "Generating speech",
            "Looking at the image", "Updating memory", "Updating tasks", "Delegating", "Scheduling", "Browsing",
            "Clicking", "Typing", "Reading", "Writing", "Editing", "Running", "Asking"};

    private static final String TOOL = "[a-z][a-z0-9]*(?:_[a-z0-9]+)*";
    private static final String REPEAT = "(?:\\s*\\(×\\d+\\))?";
    private static final Pattern[] PROGRESS_PATTERNS = {
            Pattern.compile("^" + TOOL + "(?:\\.\\.\\.|…)" + REPEAT + "$"), // tool_pending
            Pattern.compile("^" + TOOL + ": [\"“].*" + REPEAT + "$"),       // tool_preview
            Pattern.compile("^" + TOOL + "\\(\\[.*$"),                       // tool_verbose
    };
    private static final Pattern TOOL_WITH_UNDERSCORE = Pattern.compile("^[a-z][a-z0-9]*(?:_[a-z0-9]+)+" + REPEAT + "$");
    private static final Pattern BARE_TOOL = Pattern.compile("^" + TOOL + REPEAT + "$");
    private static final Pattern VERBOSE_HEAD = Pattern.compile("^" + TOOL + "\\(\\[");
    private static final Pattern SUMMARY = Pattern.compile("^Self-improvement review:");
    private static final Pattern NEWLINES = Pattern.compile("\r\n|[\n\r\u000B\u000C\u0085  ]");

    private static boolean matches(Pattern pattern, String text) {
        return pattern.matcher(text).find();
    }

    /**
     * The length (in code points) of the emoji prefix of a line: symbols, variation selectors, joiners, skin tones. 0
     * when the line starts otherwise.
     */
    static int leadingSymbolCount(String line) {
        int count = 0;
        int i = 0;
        while (i < line.length()) {
            int cp = line.codePointAt(i);
            boolean symbol;
            if (cp == 0xFE0F || cp == 0xFE0E || cp == 0x200D || (cp >= 0x1F3FB && cp <= 0x1F3FF)) {
                symbol = true;
            } else {
                int type = Character.getType(cp);
                symbol = type == Character.OTHER_SYMBOL || type == Character.MODIFIER_SYMBOL
                        || (cp >= 0x1F000 && cp <= 0x1FAFF) || (cp >= 0x2600 && cp <= 0x27BF);
            }
            if (!symbol) {
                break;
            }
            count++;
            i += Character.charCount(cp);
        }
        return count;
    }

    private static boolean isSpace(int cp, boolean newlines) {
        if (!newlines && (cp == '\n' || cp == '\r' || cp == 0x0B || cp == 0x0C || cp == 0x85 || cp == 0x2028 || cp == 0x2029)) {
            return false;
        }
        return Character.isWhitespace(cp) || Character.isSpaceChar(cp);
    }

    /** Swift's {@code trimmingCharacters(in: .whitespacesAndNewlines)} / {@code .whitespaces}. */
    static String trim(String s, boolean newlines) {
        int start = 0;
        int end = s.length();
        while (start < end) {
            int cp = s.codePointAt(start);
            if (!isSpace(cp, newlines)) {
                break;
            }
            start += Character.charCount(cp);
        }
        while (end > start) {
            int cp = s.codePointBefore(end);
            if (!isSpace(cp, newlines)) {
                break;
            }
            end -= Character.charCount(cp);
        }
        return s.substring(start, end);
    }

    /** The line after its emoji prefix (trimmed), whether that prefix was followed by whitespace, and its length. */
    private static final class AfterSymbol {
        final String rest;
        final boolean hasSymbol;
        final int symbolCount;

        AfterSymbol(String line) {
            int n = leadingSymbolCount(line);
            String tail = line.substring(line.offsetByCodePoints(0, n));
            boolean spaced = !tail.isEmpty() && isSpace(tail.codePointAt(0), true);
            this.rest = trim(tail, true);
            this.hasSymbol = n > 0 && spaced;
            this.symbolCount = n;
        }
    }

    static boolean isProgressLine(String line) {
        AfterSymbol after = new AfterSymbol(line);
        String rest = after.rest;
        if (!after.hasSymbol || rest.isEmpty()) {
            return false;
        }
        for (Pattern pattern : PROGRESS_PATTERNS) {
            if (matches(pattern, rest)) {
                return true;
            }
        }
        if (matches(TOOL_WITH_UNDERSCORE, rest) || matches(SUMMARY, rest)) {
            return true;
        }
        for (String verb : VERBS) {
            if (rest.equals(verb) || rest.startsWith(verb + " ")) {
                return true;
            }
        }
        return false;
    }

    /** The kind of a bot post by its text. */
    public static Kind kind(String text) {
        if (text == null) {
            return Kind.ANSWER;
        }
        List<String> lines = new ArrayList<>();
        for (String raw : NEWLINES.split(text, -1)) {
            String line = trim(raw, false);
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        if (lines.isEmpty()) {
            return Kind.ANSWER;
        }
        String first = lines.get(0);
        if (first.codePointAt(0) == TRANSCRIPT_MARK) {
            return Kind.TRANSCRIPT;
        }
        AfterSymbol firstAfter = new AfterSymbol(first);
        if (firstAfter.symbolCount > 0 && matches(VERBOSE_HEAD, firstAfter.rest)) {
            return Kind.PROGRESS; // tool_verbose: "{emoji} {tool}({keys})" and the arguments below it
        }
        boolean hasCode = text.contains("```");
        boolean inCode = false;
        for (String line : lines) {
            if (line.startsWith("```")) {
                inCode = !inCode;
                continue;
            }
            if (inCode) {
                continue;
            }
            AfterSymbol after = new AfterSymbol(line);
            // tool_head before a code block ("💻 terminal" + ```cmd```): a bare identifier is a tool name there.
            if (after.symbolCount > 0 && hasCode && matches(BARE_TOOL, after.rest)) {
                continue;
            }
            if (!isProgressLine(line)) {
                return Kind.ANSWER;
            }
        }
        return Kind.PROGRESS;
    }
}
