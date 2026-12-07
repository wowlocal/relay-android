package org.relaychat.agent.hub;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import org.junit.Assume;
import org.junit.Test;

import java.awt.Font;
import java.awt.font.FontRenderContext;
import java.io.File;

import static org.junit.Assert.assertEquals;

/**
 * The shared width table never under-measures Android's bold (Roboto Medium, assets/fonts/rmedium.ttf, the value's
 * {@code AndroidUtilities.bold()}): for every fit text and every case's headline, the estimate (units × 15 / 1000) is at
 * least the font's advance at 15, so a card that "fits half" is never ellipsized on Android. Skipped only when the
 * font file is not in the checkout.
 */
public class HubCardFontTest {
    @Test
    public void estimateCoversRobotoMedium() throws Exception {
        File file = new File("../TMessagesProj/src/main/assets/fonts/rmedium.ttf");
        Assume.assumeTrue("rmedium.ttf not in this checkout", file.isFile());
        System.setProperty("java.awt.headless", "true");
        Font font = Font.createFont(Font.TRUETYPE_FONT, file).deriveFont(15f);
        FontRenderContext frc = new FontRenderContext(null, true, true);
        JsonObject root = HubCompactLinesVectorsTest.root();
        StringBuilder failures = new StringBuilder();
        int n = 0;
        for (JsonElement fe : root.getAsJsonArray("fit")) {
            n += check(font, frc, fe.getAsJsonObject().get("text").getAsString(), failures);
        }
        for (JsonElement ce : root.getAsJsonArray("cases")) {
            JsonObject x = ce.getAsJsonObject().getAsJsonObject("expect");
            n += check(font, frc, HubCardFit.headline(x.get("title").getAsString(), x.get("line").getAsString()), failures);
        }
        assertEquals("", failures.toString());
        assertEquals(22 + 62, n);
    }

    private static int check(Font font, FontRenderContext frc, String text, StringBuilder failures) {
        double real = font.createGlyphVector(frc, text).getLogicalBounds().getWidth();
        double estimate = HubCardFit.units(text) * 15 / 1000.0;
        if (estimate + 1e-6 < real) {
            failures.append(String.format("%s: estimate %.2f < Roboto Medium %.2f%n", text, estimate, real));
        }
        return 1;
    }
}
