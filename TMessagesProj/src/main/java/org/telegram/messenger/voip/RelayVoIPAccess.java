package org.telegram.messenger.voip;

/**
 * Relay (A8): the few VoIPService callbacks tgcalls' Java capturer used (package-private there), for the LiveKit
 * capturer in {@code org.telegram.relay.calls}.
 */
public final class RelayVoIPAccess {
    private RelayVoIPAccess() {
    }

    public static void cameraFirstFrame() {
        VoIPService service = VoIPService.getSharedInstance();
        if (service != null) {
            service.onCameraFirstFrameAvailable();
        }
    }

    public static void cameraSwitched(boolean front) {
        VoIPService service = VoIPService.getSharedInstance();
        if (service != null) {
            service.setSwitchingCamera(false, front);
        }
    }

    /** The system ended the screen share: the call screen turns it off too, so it can be started again. */
    public static void screenShareStopped() {
        VoIPService service = VoIPService.getSharedInstance();
        if (service != null) {
            service.onScreenCaptureEnded();
        }
    }
}
