package org.relaychat.agent.apps;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Assume;
import org.junit.Test;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;

/**
 * The Apps grid's tile geometry against the shared fixture (ios-nav infra/relay-browser/relevance/vectors/
 * tile-geometry.json, tools/relay-tile-geometry-vectors.py): the home screen's proportions (S square, M 2 S + gutter
 * by S, L 2 S + gap each way), rows sized to what they hold, a glass at its slot's top. Both platforms land on these.
 */
public class TileGeometryTest {
    private static final double EPS = 0.01;

    private static JsonObject fixture() throws Exception {
        try (InputStream in = TileGeometryTest.class.getResourceAsStream("/relevance/vectors/tile-geometry.json")) {
            Assume.assumeTrue("tile-geometry.json not synced yet (Tools/relay-relevance-sync.sh)", in != null);
            return JsonParser.parseReader(new InputStreamReader(in, StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    private static void assertArray(String what, JsonArray want, float[] have) {
        assertEquals(what + " length", want.size(), have.length);
        for (int i = 0; i < have.length; i++) assertEquals(what + "[" + i + "]", want.get(i).getAsDouble(), have[i], EPS);
    }

    @Test
    public void constants() throws Exception {
        JsonObject c = fixture().getAsJsonObject("constants");
        assertEquals(c.get("gutter").getAsDouble(), GridPacker.Metrics.GUTTER, EPS);
        assertEquals(c.get("row_gap").getAsDouble(), GridPacker.Metrics.ROW_GAP, EPS);
        assertEquals(c.get("icon_row_height").getAsDouble(), GridPacker.Metrics.ICON_ROW_HEIGHT, EPS);
        assertEquals(c.get("max_block_width").getAsDouble(), GridPacker.Metrics.MAX_BLOCK_WIDTH, EPS);
    }

    @Test
    public void sizes() throws Exception {
        int n = 0;
        for (JsonElement e : fixture().getAsJsonArray("sizes")) {
            JsonObject v = e.getAsJsonObject();
            String at = v.get("device").getAsString();
            GridPacker.Metrics m = new GridPacker.Metrics(v.get("content_width").getAsFloat());
            assertEquals(at + " blocks", v.get("blocks").getAsInt(), GridPacker.Metrics.blocks(v.get("content_width").getAsFloat()));
            assertEquals(at + " columns", v.get("columns").getAsInt(), m.columns);
            assertEquals(at + " column width", v.get("column_width").getAsDouble(), m.columnWidth, EPS);
            assertEquals(at + " unit", v.get("unit").getAsDouble(), m.unit(), EPS);
            // Two widget-only rows and their gap make one unit.
            assertEquals(at + " widget row", v.get("widget_row_height").getAsDouble(), (m.unit() - GridPacker.Metrics.ROW_GAP) / 2f, EPS);
            assertArray(at + " s", v.getAsJsonArray("s"), m.glassSize(AppManifest.Size.S));
            assertArray(at + " m", v.getAsJsonArray("m"), m.glassSize(AppManifest.Size.M));
            assertArray(at + " l", v.getAsJsonArray("l"), m.glassSize(AppManifest.Size.L));
            n++;
        }
        assertEquals(true, n > 0);
    }

    @Test
    public void packing() throws Exception {
        int n = 0;
        for (JsonElement e : fixture().getAsJsonArray("packing")) {
            JsonObject c = e.getAsJsonObject();
            String name = c.get("name").getAsString();
            float width = c.get("content_width").getAsFloat();
            GridPacker.Metrics m = new GridPacker.Metrics(width);
            assertEquals(name + " columns", c.get("columns").getAsInt(), m.columns);
            List<GridItem> items = new ArrayList<GridItem>();
            int k = 0;
            for (JsonElement it : c.getAsJsonArray("items")) {
                String kind = it.getAsString();
                if ("icon".equals(kind)) items.add(GridItem.app("app" + (k++)));
                else items.add(GridItem.widget("app" + (k++), "w", AppManifest.Size.of(kind)));
            }
            GridPacker.Layout g = GridPacker.Layout.of(m, items, 0);
            JsonArray heights = c.getAsJsonArray("row_heights"), tops = c.getAsJsonArray("row_tops");
            assertEquals(name + " rows", heights.size(), g.rows());
            for (int r = 0; r < g.rows(); r++) {
                assertEquals(name + " row height " + r, heights.get(r).getAsDouble(), g.rowHeight(r), EPS);
                if (tops != null) assertEquals(name + " row top " + r, tops.get(r).getAsDouble(), g.rowTop(r), EPS);
            }
            assertEquals(name + " content height", c.get("content_height").getAsDouble(), g.contentHeight(), EPS);
            JsonArray tiles = c.getAsJsonArray("tiles");
            for (int i = 0; i < tiles.size(); i++) {
                JsonObject t = tiles.get(i).getAsJsonObject();
                GridPacker.Placement p = g.placements.get(i);
                assertEquals(name + " tile " + i + " column", t.get("column").getAsInt(), p.column);
                assertEquals(name + " tile " + i + " row", t.get("row").getAsInt(), p.row);
                assertEquals(name + " tile " + i + " columns", t.get("columns").getAsInt(), p.columns);
                assertEquals(name + " tile " + i + " rows", t.get("rows").getAsInt(), p.rows);
                assertArray(name + " tile " + i + " slot", t.getAsJsonArray("slot"), g.slot(i, width));
                if (t.has("glass")) {
                    assertArray(name + " tile " + i + " glass", t.getAsJsonArray("glass"), g.frame(i, width, items.get(i).size));
                }
            }
            n++;
        }
        assertEquals(true, n > 0);
    }
}
