package org.relaychat.agent.page;

/** The page did not answer one call within the watchdog's foreground time: its JavaScript is stuck. */
public final class PageFrozenException extends Exception {
    public PageFrozenException(String message) {
        super(message);
    }
}
