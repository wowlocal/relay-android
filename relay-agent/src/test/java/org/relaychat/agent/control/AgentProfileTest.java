package org.relaychat.agent.control;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import static org.junit.Assert.*;

public class AgentProfileTest {
    private static JsonObject obj(String s) { return JsonParser.parseString(s).getAsJsonObject(); }

    @Test public void skillsUseLoadIdAndValidateConfirmation() {
        String row = "{'id':'work/write-docs','description':'Writing','category':'work','enabled':true}";
        AgentProfile.Skill s = AgentProfile.skills(obj("{'skills':[" + row + "]}")).get(0);
        assertEquals("Write docs", s.title());
        assertEquals("work/write-docs", s.update(false).get("id").getAsString());
        assertTrue(s.acknowledged(obj("{'ok':true,'id':'work/write-docs','enabled':false}"), false));
        assertFalse(s.acknowledged(obj("{'ok':true,'id':'work/write-docs','enabled':'false'}"), false));
        assertFalse(s.acknowledged(obj("{'ok':true,'id':'someone-else','enabled':false}"), false));
        assertFalse(s.acknowledged(null, false));
        assertNull(AgentProfile.skills(obj("{'skills':[" + row + "," + row + "]}")));
    }

    @Test public void memoryIsSplitBySourceAndDisabledDataIsRefused() {
        String user = "{'id':'user','enabled':true,'entries':['✓']}";
        String notes = "{'id':'memory','enabled':false,'entries':[]}";
        assertEquals("✓", AgentProfile.memory(obj("{'groups':[" + user + "," + notes + "]}")).get(0).entries.get(0));
        assertNull(AgentProfile.memory(obj("{'groups':[" + user + "," + user + "]}")));
        assertNull(AgentProfile.memory(obj("{'groups':[" + user + "," + notes.replace("[]","['private']") + "]}")));
    }

    @Test public void searchAllowsMixedCaseAndMultipleFields() {
        assertTrue(AgentProfile.matches(" gIgAchat  CLOUD ", "GigaChat", "Cloud.ru"));
        assertTrue(AgentProfile.matches("поиск", null, "Поиск заметок"));
        assertFalse(AgentProfile.matches("other 41", "41"));
        assertTrue(AgentProfile.matches(" ", "title"));
    }
}
