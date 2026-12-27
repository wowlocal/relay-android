package org.telegram.relay.mattermost.text;

import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class EmojiTableTest {
    @Test
    public void keywordsHoldNamesAndTheirWords() {
        Map<String, List<String>> keywords = EmojiTable.keywords();
        assertTrue(keywords.get("cat").contains(EmojiTable.unicode("cat")));
        assertTrue(keywords.get("cat").contains(EmojiTable.unicode("smiley_cat")));
        assertEquals(EmojiTable.unicode("smiley_cat"), keywords.get("smiley_cat").get(0));
        assertTrue(!keywords.containsKey(""));
    }
}
