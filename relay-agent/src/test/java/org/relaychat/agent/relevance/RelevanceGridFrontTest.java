package org.relaychat.agent.relevance;

import org.junit.Test;
import org.relaychat.agent.apps.AppManifest;
import org.relaychat.agent.apps.GridItem;
import org.relaychat.agent.apps.GridPacker;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;

/** Promoted tiles really sit at the front (design §2.5): the packer never back-fills an icon ahead of them. */
public class RelevanceGridFrontTest {
    static final GridItem I = GridItem.app("x");
    static final GridItem M = GridItem.widget("a", "m", AppManifest.Size.M);
    static final GridItem S = GridItem.widget("a", "s", AppManifest.Size.S);

    static String pack(int front, GridItem... items) {
        return GridPacker.pack(Arrays.asList(items), 4, front).toString();
    }

    @Test
    public void withoutAFrontIconsBackFillAheadOfAMediumTile() {
        // The device run's layout: Browser, a promoted M, then icons; first-fit puts the icons in row 0, ahead of M.
        assertEquals("[(0,0 1x1), (0,1 4x2), (1,0 1x1), (2,0 1x1), (3,0 1x1)]", pack(0, GridItem.BROWSER, M, I, I, I));
    }

    @Test
    public void aPromotedMediumTileComesRightAfterTheBrowserAndIconsFollowIt() {
        assertEquals("[(0,0 1x1), (0,1 4x2), (0,3 1x1), (1,3 1x1), (2,3 1x1)]", pack(2, GridItem.BROWSER, M, I, I, I));
    }

    @Test
    public void iconsFillTheCellsBesideTheBrowserAndAPromotedSmallTile() {
        // Browser, a promoted S: the icons take the cell beside the Browser and the row under it (as iOS), no empty cell.
        assertEquals("[(0,0 1x1), (2,0 2x2), (1,0 1x1), (0,1 1x1), (1,1 1x1)]", pack(2, GridItem.BROWSER, S, I, I, I));
        // Two promoted S: both lead; a later icon fills the hole beside the Browser, a later S goes below.
        assertEquals("[(0,0 1x1), (2,0 2x2), (0,1 2x2), (2,2 2x2), (1,0 1x1)]", pack(3, GridItem.BROWSER, S, S, S, I));
    }

    @Test
    public void frontZeroIsThePlainPacker() {
        assertEquals(GridPacker.pack(Arrays.asList(S, I, I, I, I), 4).toString(), pack(0, S, I, I, I, I));
    }
}
