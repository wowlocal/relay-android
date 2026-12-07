package org.relaychat.agent.apps;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** iOS {@code RelayAppsLayoutState}, {@code RelayAppsGridPacker}, {@code RelayAppsGridMetrics} and the reload debounce. */
public class LayoutAndGridTest {
    static AppManifest.Widget widget(String id, AppManifest.Size... sizes) {
        return new AppManifest.Widget(id, id, "w.html", Arrays.asList(sizes), sizes[0], "/", false);
    }

    static List<LayoutState.AppRef> apps(String... ids) {
        List<LayoutState.AppRef> out = new ArrayList<LayoutState.AppRef>();
        for (String id : ids) out.add(new LayoutState.AppRef(id, 0));
        return out;
    }

    @Test
    public void firstLaunchNewestFirstWidgetsBeforeTheirIcon() {
        LayoutState s = new LayoutState();
        s.manifests.put("b", new LayoutState.AppWidgets("v1", Arrays.asList(widget("w", AppManifest.Size.S))));
        assertTrue(s.reconcile(apps("b", "a")));
        assertEquals("[browser, widget:b/w:s, app:b, app:a]", s.debugNames().toString());
        assertTrue("first launch: nothing is fresh", s.fresh.isEmpty());
        assertFalse("nothing changed", s.reconcile(apps("b", "a")));
    }

    @Test
    public void newThingsGoOnTopOnceThenStay() {
        LayoutState s = new LayoutState();
        s.reconcile(apps("a", "b"));
        // The person's order is kept; a bot's push (b now newest) does not reshuffle.
        s.items.remove(GridItem.app("a"));
        s.items.add(GridItem.app("a"));
        s.reconcile(apps("b", "a"));
        assertEquals("[browser, app:b, app:a]", s.debugNames().toString());
        // A new app and a new widget of an existing app go in at the top, after the Browser; the widget is fresh.
        s.manifests.put("a", new LayoutState.AppWidgets("v2", Arrays.asList(widget("w", AppManifest.Size.M, AppManifest.Size.L))));
        s.reconcile(apps("c", "b", "a"));
        assertEquals("[browser, app:c, widget:a/w:m, app:b, app:a]", s.debugNames().toString());
        assertEquals("[a/w]", s.fresh.toString());
        assertTrue(s.hasFresh("a"));
        assertTrue(s.markSeen("a"));
        assertFalse(s.hasFresh("a"));
    }

    @Test
    public void removeShowSizeAndFallback() {
        LayoutState s = new LayoutState();
        s.manifests.put("a", new LayoutState.AppWidgets("v1", Arrays.asList(widget("w", AppManifest.Size.S, AppManifest.Size.L))));
        s.reconcile(apps("a"));
        s.setSize("a", "w", AppManifest.Size.L);
        assertEquals("[browser, widget:a/w:l, app:a]", s.debugNames().toString());
        s.removeWidget("a", "w");
        s.reconcile(apps("a"));
        assertEquals("a removed widget stays removed", "[browser, app:a]", s.debugNames().toString());
        s.showWidget("a", "w");
        assertEquals("[browser, widget:a/w:s, app:a]", s.debugNames().toString());
        s.setSize("a", "w", AppManifest.Size.L);
        // The head no longer offers L: the default size.
        s.manifests.put("a", new LayoutState.AppWidgets("v2", Arrays.asList(widget("w", AppManifest.Size.M))));
        s.reconcile(apps("a"));
        assertEquals("[browser, widget:a/w:m, app:a]", s.debugNames().toString());
        // The app gone: its tiles, manifest and removed keys go.
        s.removeWidget("a", "w");
        s.reconcile(apps());
        assertEquals("[browser]", s.debugNames().toString());
        assertTrue(s.manifests.isEmpty());
        assertTrue(s.removed.isEmpty());
        // Round trip through the layout file.
        LayoutState t = new LayoutState();
        t.manifests.put("x", new LayoutState.AppWidgets("v1", Arrays.asList(widget("w", AppManifest.Size.S))));
        t.reconcile(apps("x"));
        t.removed.add("x/old");
        LayoutState back = LayoutState.fromJson(t.toJson());
        assertEquals(Util.toJson(t.toJson()), Util.toJson(back.toJson()));
    }

    static String pack(int columns, GridItem... items) {
        return GridPacker.pack(Arrays.asList(items), columns).toString();
    }

    @Test
    public void packer() {
        GridItem s = GridItem.widget("a", "s", AppManifest.Size.S);
        GridItem m = GridItem.widget("a", "m", AppManifest.Size.M);
        GridItem l = GridItem.widget("a", "l", AppManifest.Size.L);
        GridItem i = GridItem.app("x");
        // "S + four icons" packs into a 4×2 block.
        assertEquals("[(0,0 2x2), (2,0 1x1), (3,0 1x1), (2,1 1x1), (3,1 1x1)]", pack(4, s, i, i, i, i));
        // An icon then S: S starts at an even column, icons fill the hole after it.
        assertEquals("[(0,0 1x1), (2,0 2x2), (1,0 1x1), (0,1 1x1), (1,1 1x1)]", pack(4, i, s, i, i, i));
        // M and L start at column 0 on a phone; an icon before M pushes it to the next row.
        assertEquals("[(0,0 1x1), (0,1 4x2), (1,0 1x1), (0,3 4x4)]", pack(4, i, m, i, l));
        // 8 columns (wide): M at 0 or 4.
        assertEquals("[(0,0 4x2), (4,0 4x2), (0,2 2x2), (2,2 1x1)]", pack(8, m, m, s, i));
        // The Browser is an icon.
        assertEquals("[(0,0 1x1)]", pack(4, GridItem.BROWSER));
    }

    @Test
    public void metrics() {
        GridPacker.Metrics phone = new GridPacker.Metrics(362);
        assertEquals(4, phone.columns);
        assertEquals(75.5f, phone.columnWidth, 0.001);
        assertEquals(171f, phone.spanWidth(2), 0.001);
        assertEquals(210f, phone.rowsHeight(2), 0.001);
        float[] glassL = phone.glassSize(AppManifest.Size.L);
        assertEquals(362f, glassL[0], 0.001);
        assertEquals(358f, glassL[1], 0.001); // two S and a row gap (the home screen's proportions)
        // As iOS: 1 block of 4 under 700 dp of content, then one more per 360 dp (8 to 1060, 12 to 1420, then 16);
        // each block at most 600 wide, so a wide grid is centred.
        assertEquals(4, new GridPacker.Metrics(699.5f).columns);
        assertEquals(8, new GridPacker.Metrics(700f).columns);
        assertEquals(70f, new GridPacker.Metrics(700f).columnWidth, 0.001);
        assertEquals(8, new GridPacker.Metrics(1059f).columns);
        assertEquals(12, new GridPacker.Metrics(1060f).columns);
        assertEquals(16, new GridPacker.Metrics(1420f).columns);
        assertEquals(16, new GridPacker.Metrics(3000f).columns);
        GridPacker.Metrics huge = new GridPacker.Metrics(3000f);
        assertEquals(4 * 600f + 3 * 20f, huge.width, 0.001);
        float[] centred = huge.frame(new GridPacker.Placement(0, 0, 1, 1), 3040f);
        assertEquals(Math.floor((3040f - huge.spanWidth(16)) / 2f), centred[0], 0.5);
        float[] f = phone.frame(new GridPacker.Placement(2, 1, 2, 2), 402);
        assertEquals(20f + 2 * 95.5f, f[0], 0.001);
        assertEquals(113f, f[1], 0.001);
    }

    static final class FakeScheduler implements ReloadPolicy.Scheduler {
        final List<Object[]> queue = new ArrayList<Object[]>();
        long now;

        @Override
        public ReloadPolicy.Cancellable schedule(Runnable work, long delayMs) {
            final Object[] job = {now + delayMs, work, false};
            queue.add(job);
            return new ReloadPolicy.Cancellable() {
                @Override
                public void cancel() {
                    job[2] = true;
                }
            };
        }

        void advance(long ms) {
            now += ms;
            for (Object[] job : new ArrayList<Object[]>(queue)) {
                if (!(Boolean) job[2] && (Long) job[0] <= now) {
                    queue.remove(job);
                    ((Runnable) job[1]).run();
                }
            }
        }
    }

    @Test
    public void aBurstOfPushesReloadsOnce() {
        FakeScheduler scheduler = new FakeScheduler();
        final String[] pinned = {"v1"};
        final String[] head = {"v1"};
        final int[] counts = {0, 0};
        ReloadPolicy policy = new ReloadPolicy(scheduler, new ReloadPolicy.Page() {
            @Override public String pinnedVersion() { return pinned[0]; }
            @Override public String headVersion() { return head[0]; }
            @Override public void reloadToHead() { counts[0]++; pinned[0] = head[0]; }
            @Override public void dispatchData() { counts[1]++; }
        });
        for (int i = 2; i <= 5; i++) {
            head[0] = "v" + i;
            policy.headChanged();
            scheduler.advance(50);
        }
        assertEquals(0, counts[0]);
        scheduler.advance(ReloadPolicy.RELOAD_DEBOUNCE_MS);
        assertEquals(1, counts[0]);
        assertEquals("v5", pinned[0]);
        // Already showing the head: no reload.
        policy.headChanged();
        scheduler.advance(200);
        assertEquals(1, counts[0]);
        policy.dataChanged();
        policy.dataChanged();
        scheduler.advance(79);
        assertEquals(0, counts[1]);
        scheduler.advance(1);
        assertEquals(1, counts[1]);
        policy.headChanged();
        head[0] = "v6";
        policy.cancel();
        scheduler.advance(500);
        assertEquals(1, counts[0]);
    }

    private static GridPacker.Layout layout(GridPacker.Metrics m, GridItem... items) {
        return GridPacker.Layout.of(m, java.util.Arrays.asList(items), 0);
    }

    private static GridItem icon(String id) {
        return GridItem.app(id);
    }

    private static GridItem tile(String id, AppManifest.Size size) {
        return GridItem.widget(id, "w", size);
    }

    /** Owner 2026-12-06: widgets keep the home screen's proportions; their rows never grow for a name they do not have. */
    @Test
    public void widgetsHaveHomeScreenProportions() {
        GridPacker.Metrics phone = new GridPacker.Metrics(362);
        assertEquals(171f, phone.unit(), 0.001);
        float[] s = phone.glassSize(AppManifest.Size.S), m = phone.glassSize(AppManifest.Size.M), l = phone.glassSize(AppManifest.Size.L);
        assertEquals(s[0], s[1], 0.001); // S is square
        assertEquals(2 * s[0] + GridPacker.Metrics.GUTTER, m[0], 0.001); // M: two S and a gutter wide
        assertEquals(s[1], m[1], 0.001); // ... one S high
        assertEquals(m[0], l[0], 0.001); // L: two S and a gap each way
        assertEquals(2 * s[1] + GridPacker.Metrics.ROW_GAP, l[1], 0.001);
        // A tablet's block keeps the same unit square at its column width.
        GridPacker.Metrics tablet = new GridPacker.Metrics(1000);
        float[] ts = tablet.glassSize(AppManifest.Size.S);
        assertEquals(ts[0], ts[1], 0.001);
        assertEquals(tablet.spanWidth(2), ts[0], 0.001);
    }

    @Test
    public void rowsOfWidgetsAreAsTallAsTheWidgets() {
        GridPacker.Metrics phone = new GridPacker.Metrics(362);
        // Two S side by side, then an M: no icon rows, so the grid is S + gap + M + gap.
        GridPacker.Layout g = layout(phone, tile("a", AppManifest.Size.S), tile("b", AppManifest.Size.S), tile("c", AppManifest.Size.M));
        assertEquals(171f + 16f + 171f + 16f, g.height, 0.001);
        float[] first = g.frame(0, 362, AppManifest.Size.S);
        assertEquals(171f, first[2], 0.001);
        assertEquals(171f, first[3], 0.001);
        float[] m = g.frame(2, 362, AppManifest.Size.M);
        assertEquals(171f + 16f, m[1], 0.001);
        assertEquals(362f, m[2], 0.001);
        assertEquals(171f, m[3], 0.001);
        // An L is two S and a gap tall.
        GridPacker.Layout big = layout(phone, tile("l", AppManifest.Size.L));
        assertEquals(358f + 16f, big.height, 0.001);
        assertEquals(358f, big.slot(0, 362)[3], 0.001);
    }

    @Test
    public void iconRowsKeepTheirNamesAndAWidgetBesideThemKeepsItsSquare() {
        GridPacker.Metrics phone = new GridPacker.Metrics(362);
        // "S + four icons": the icons' two rows (97 each, their names) hold the S square at their top.
        GridPacker.Layout g = layout(phone, tile("s", AppManifest.Size.S), icon("1"), icon("2"), icon("3"), icon("4"));
        assertEquals(2, g.rows());
        assertEquals(97f, g.rowHeight(0), 0.001);
        assertEquals(97f, g.rowHeight(1), 0.001);
        assertEquals(2 * (97f + 16f), g.height, 0.001);
        float[] s = g.frame(0, 362, AppManifest.Size.S);
        assertEquals(171f, s[2], 0.001);
        assertEquals(171f, s[3], 0.001); // never stretched to the 210 dp slot
        assertEquals(210f, g.slot(0, 362)[3], 0.001);
        float[] icon = g.frame(3, 362, null);
        assertEquals(97f + 16f, icon[1], 0.001);
        assertEquals(97f, icon[3], 0.001);
    }

    @Test
    public void aWideColumnsSquareTallerThanTwoIconRowsGrowsThem() {
        // A tablet block: S is wider than two icon rows are tall; the rows beside it grow to hold the square.
        GridPacker.Metrics tablet = new GridPacker.Metrics(1000);
        float side = tablet.unit();
        org.junit.Assume.assumeTrue(side > 2 * 97f + 16f);
        GridPacker.Layout g = layout(tablet, tile("s", AppManifest.Size.S), icon("1"), icon("2"), icon("3"), icon("4"));
        float[] s = g.frame(0, 1000, AppManifest.Size.S);
        assertEquals(side, s[3], 0.001);
        assertEquals(side, g.slot(0, 1000)[3], 0.001);
    }
}
