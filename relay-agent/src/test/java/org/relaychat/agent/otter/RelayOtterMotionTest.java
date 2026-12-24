package org.relaychat.agent.otter;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public final class RelayOtterMotionTest {
    @Test
    public void oneArcAndGroundContact() {
        RelayOtterMotion pose = new RelayOtterMotion();
        pose.sample(0.115f, false);
        assertTrue(pose.height < 0.95f);
        assertEquals(0f, pose.lift, 0f);
        assertEquals(0f, pose.badgeOpacity, 0f);
        pose.sample(0.28f, false);
        assertTrue(pose.tail < 0);
        pose.sample(0.39f, false);
        assertEquals(0.098f, pose.lift, 0.00001f);
        assertTrue(pose.feet > 0.99f && pose.shadowOpacity < 0.34f);
        assertEquals(1f, pose.badgeOpacity, 0f);
        assertTrue(pose.badgeScale > 1f);
        pose.sample(0.53f, false);
        assertTrue(pose.tail > 0.30f);
        pose.sample(0.68f, false);
        assertTrue(pose.height < 0.95f);
        assertEquals(0f, pose.lift, 0f);
        for (float end : new float[]{RelayOtterMotion.DURATION, 20f}) {
            pose.sample(end, false);
            assertEquals(1f, pose.width, 0f);
            assertEquals(1f, pose.height, 0f);
            assertEquals(0f, pose.tilt, 0f);
            assertEquals(0f, pose.tail, 0f);
            assertEquals(0f, pose.feet, 0f);
            assertEquals(1f, pose.badgeScale, 0f);
        }
    }

    @Test
    public void interruptedJumpReturnsToRestWithoutAnotherLaunch() {
        RelayOtterMotion pose = new RelayOtterMotion();
        float last = 1;
        for (int step = 0; step <= 60; step++) {
            pose.sample(.39f, false);
            pose.settle(step / 60f);
            assertTrue(pose.lift <= last);
            last = pose.lift;
        }
        assertEquals(0f, pose.lift, 0f);
        assertEquals(0f, pose.tail, 0f);
        assertEquals(0f, pose.feet, 0f);
        assertEquals(1f, pose.shadowOpacity, 0f);
    }

    @Test
    public void flightFitsAtEveryScale() {
        RelayOtterMotion pose = new RelayOtterMotion();
        for (boolean attention : new boolean[]{true, false}) {
            pose.sample(0, attention);
            for (int ms = 1; ms <= 1000; ms++) {
                float last = pose.lift, height = pose.height, tail = pose.tail;
                pose.sample(ms / 1000f, attention);
                assertTrue(ms <= 390 ? pose.lift >= last - 1e-7f : pose.lift <= last + 1e-7f);
                assertTrue(RelayOtterMotion.GROUND - pose.lift - RelayOtterMotion.SIZE * pose.height > 0.02f);
                assertTrue(pose.lift >= 0);
                assertTrue(Math.abs(pose.lift - last) < 0.0013f);
                assertTrue(Math.abs(pose.height - height) < 0.002f);
                assertTrue(Math.abs(pose.tail - tail) < 0.0032f);
            }
        }
        pose.sample(0.39f, true);
        assertEquals(0.05096f, pose.lift, 0.00001f);
    }
}
