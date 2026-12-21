package org.relaychat.agent.control;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** The agent's model setting as Hermes reports it (docs/relay-agent-models.md); iOS RelayAgentModelsTests. */
public class AgentModelsTest {
    static final String ANSWER = "{\"ok\": true, \"settings\": [{\"id\": \"agent.model\", \"type\": \"model\", \"scopes\": [\"default\", \"chat\"],"
            + " \"default\": {\"provider\": \"openai-codex\", \"model\": \"gpt-6.2-sol\", \"provider_name\": \"ChatGPT\"},"
            + " \"chat\": {\"provider\": \"custom:cloudru\", \"model\": \"GigaChat/GigaChat-4-708B-A41\", \"provider_name\": \"Cloud.ru\"},"
            + " \"chat_available\": true, \"running\": \"gpt-6.2-sol\", \"providers\": ["
            + " {\"id\": \"openai-codex\", \"name\": \"ChatGPT\", \"current\": true, \"total\": 2, \"models\": ["
            + "   {\"id\": \"gpt-6.2-sol\", \"title\": \"GPT-6.2 Sol\", \"context\": 400000, \"tools\": true, \"reasoning\": true, \"price\": \"$$$\"},"
            + "   {\"id\": \"gpt-6-luna\", \"tools\": null}]},"
            + " {\"id\": \"custom:cloudru\", \"name\": \"Cloud.ru\", \"current\": false, \"total\": 3, \"models\": ["
            + "   {\"id\": \"GigaChat/GigaChat-4-708B-A41\", \"context\": 1000000, \"tools\": true, \"price\": \"free\"},"
            + "   {\"id\": \"GigaChat/GigaChat-4-37B-A3\", \"context\": 262144, \"tools\": true, \"reasoning\": true, \"price\": \"$$\"},"
            + "   {\"id\": \"openai/gpt-oss-120b\", \"context\": 131072, \"tools\": false, \"vision\": true, \"price\": \"weird\"}]}]}]}";

    @Test
    public void decodes() {
        AgentModels.Setting s = AgentModels.Setting.parse(ANSWER);
        assertNotNull(s);
        assertEquals("gpt-6.2-sol", s.defaultRoute.model);
        assertEquals("ChatGPT", s.defaultRoute.providerName);
        assertEquals("GigaChat/GigaChat-4-708B-A41", s.chatRoute.model);
        assertTrue(s.chatAvailable);
        assertEquals("gpt-6.2-sol", s.running);
        assertEquals(2, s.providers.size());
        assertEquals(3, s.providers.get(1).total);
        AgentModels.Model oss = s.providers.get(1).models.get(2);
        assertEquals(Boolean.FALSE, oss.tools);
        assertNull(oss.price);
        assertNull(s.providers.get(0).models.get(1).tools);
    }

    @Test
    public void checkedPerScope() {
        AgentModels.Setting s = AgentModels.Setting.parse(ANSWER);
        assertEquals("gpt-6.2-sol", s.checked(AgentModels.SCOPE_DEFAULT).model);
        assertEquals("GigaChat/GigaChat-4-708B-A41", s.checked(AgentModels.SCOPE_CHAT).model);
        assertEquals("gpt-6.2-sol", s.withChat(null).checked(AgentModels.SCOPE_CHAT).model);
        assertTrue(new AgentModels.Route("", "gpt-6.2-sol", null).same(s.defaultRoute));
        assertFalse(new AgentModels.Route("nous", "gpt-6.2-sol", null).same(s.defaultRoute));
    }

    @Test
    public void words() {
        AgentModels.Setting s = AgentModels.Setting.parse(ANSWER);
        AgentModels.Model giga = s.providers.get(1).models.get(0);
        assertEquals("GigaChat-4-708B-A41", giga.displayTitle());
        assertEquals("1M контекст · инструменты · бесплатно", giga.subtitle(true));
        assertEquals("1M context · tools · free", giga.subtitle(false));
        assertEquals("262K контекст · инструменты · $$ · рассуждения", s.providers.get(1).models.get(1).subtitle(true));
        assertEquals("131K context · no tools · vision", s.providers.get(1).models.get(2).subtitle(false));
        assertEquals("GPT-6.2 Sol", s.providers.get(0).models.get(0).displayTitle());
        assertEquals("", s.providers.get(0).models.get(1).subtitle(true));
        assertEquals("GigaChat-4-708B-A41 · Cloud.ru", s.label(s.chatRoute));
        assertEquals("GigaChat-4-37B-A3 · Cloud.ru", s.label(new AgentModels.Route("custom:cloudru", "GigaChat/GigaChat-4-37B-A3", null)));
        assertEquals("1.5M", AgentModels.contextLabel(1_500_000));
        assertEquals("8K", AgentModels.contextLabel(8192));
        assertEquals("Модель агента: X", AgentModels.Texts.toast(true, "X", false));
        assertEquals("Model in this chat: X", AgentModels.Texts.toast(false, "X", true));
        assertEquals("{\"provider\":\"custom:cloudru\",\"model\":\"m\"}", new AgentModels.Route("custom:cloudru", "m", "x").json().toString());
    }

    @Test
    public void chatUnavailableAndCopies() {
        AgentModels.Setting s = AgentModels.Setting.parse("{\"ok\": true, \"settings\": [{\"id\": \"agent.model\", \"default\": {\"provider\": \"p\", \"model\": \"m\"}, \"chat_available\": false, \"chat_unavailable\": \"no_session\", \"providers\": []}]}");
        assertEquals("no_session", s.chatUnavailable);
        assertFalse(s.chatAvailable);
        AgentModels.Setting moved = s.withChat(new AgentModels.Route("p", "x", null));
        assertEquals("x", moved.chatRoute.model);
        assertEquals("no_session", moved.chatUnavailable);
        assertNull(moved.withDefault(null).defaultRoute);
    }

    @Test
    public void rejectsOtherAnswers() {
        assertNull(AgentModels.Setting.parse("{\"ok\": true, \"settings\": [{\"id\": \"agent.voice\"}]}"));
        assertNull(AgentModels.Setting.parse("{\"ok\": false, \"error\": \"forbidden\"}"));
        assertNull(AgentModels.Setting.parse("not json"));
    }
}
