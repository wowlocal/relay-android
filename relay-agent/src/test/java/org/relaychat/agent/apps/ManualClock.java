package org.relaychat.agent.apps;

import org.relaychat.agent.session.Clock;

/** A clock the test moves: {@link #sleep} advances it at once; elapsed and wall time move together. */
public final class ManualClock implements Clock {
    private long elapsed = 1_000_000;
    private long wall;
    public int sleeps;

    public ManualClock(long wallMs) {
        this.wall = wallMs;
    }

    @Override
    public synchronized long elapsedMs() {
        return elapsed;
    }

    @Override
    public synchronized long wallMs() {
        return wall;
    }

    @Override
    public synchronized void sleep(long ms) {
        sleeps++;
        advance(ms);
    }

    public synchronized void advance(long ms) {
        if (ms > 0) {
            elapsed += ms;
            wall += ms;
        }
    }

    /** Moves only the wall clock (the person changed the time, or a relaunch days later). */
    public synchronized void advanceWall(long ms) {
        wall += ms;
    }
}
