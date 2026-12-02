package org.relaychat.agent.page;

/**
 * Whether the app is in front (Relay: {@code !ApplicationLoader.mainInterfacePaused}). The page watchdogs count only
 * that time: while the app is in the background the page may be throttled, and a wall-clock watchdog would close the
 * person's browser for nothing on the way back (iOS "Frozen pages").
 */
public interface Foreground {
    boolean isForeground();

    Foreground ALWAYS = new Foreground() {
        @Override
        public boolean isForeground() {
            return true;
        }
    };
}
