package org.telegram.relay.mattermost.agents;

import static org.junit.Assert.assertEquals;

import org.junit.Test;
import org.telegram.relay.mattermost.agents.AgentProgressText.Kind;

/** 1:1 port of iOS {@code AgentProgressTextTests} (MattermostSyncCoreTests/AgentTurnsTests.swift). */
public class AgentProgressTextTest {
    @Test
    public void hermesProgressPostsAreProgress() {
        assertEquals(Kind.PROGRESS, AgentProgressText.kind("📖 client_browser_page_text..."));
        assertEquals(Kind.PROGRESS, AgentProgressText.kind("📖 client_browser_page_text...\n🐍 Running code import re from decimal import Decimal..."));
        assertEquals(Kind.PROGRESS, AgentProgressText.kind("🔍 Searching the web"));
        assertEquals(Kind.PROGRESS, AgentProgressText.kind("🔍 web_search: \"flights to Lisbon\" (×2)"));
        assertEquals(Kind.PROGRESS, AgentProgressText.kind("💻 terminal\n```\nls -la\n```"));
        assertEquals(Kind.PROGRESS, AgentProgressText.kind("⚙️ execute_code([\"code\"])\nprint(1)"));
        assertEquals(Kind.PROGRESS, AgentProgressText.kind("🧠 Self-improvement review: saved a skill"));
    }

    @Test
    public void answersAreAnswers() {
        assertEquals(Kind.ANSWER, AgentProgressText.kind("The kettle you selected costs **$41**."));
        assertEquals(Kind.ANSWER, AgentProgressText.kind("✅ Готово"));
        assertEquals(Kind.ANSWER, AgentProgressText.kind("👍"));
        assertEquals(Kind.ANSWER, AgentProgressText.kind("🍎 apples\n🍌 bananas"));
        assertEquals(Kind.ANSWER, AgentProgressText.kind("📖 client_browser_page_text...\nHere is what I found"));
        assertEquals(Kind.ANSWER, AgentProgressText.kind(""));
        assertEquals(Kind.ANSWER, AgentProgressText.kind("💻 terminal")); // a bare identifier only counts before a code block
    }

    @Test
    public void transcriptEcho() {
        assertEquals(Kind.TRANSCRIPT, AgentProgressText.kind("🎙️ \"what is the weather\""));
        assertEquals(Kind.TRANSCRIPT, AgentProgressText.kind("🎙 \"hi\""));
    }
}
