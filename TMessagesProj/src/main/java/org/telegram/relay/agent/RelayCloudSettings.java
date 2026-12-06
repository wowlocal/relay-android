package org.telegram.relay.agent;

import org.relaychat.agent.cloud.CloudRoutes;
import org.relaychat.agent.cloud.CloudWire;

import java.util.ArrayList;
import java.util.List;

/**
 * Settings › Cloud browser's view of the hand-off (docs relay-cloud-handoff.md, "What the person sees"): what the
 * screen shows and the changes it makes ({@code PUT /v2/cloud/settings}), for {@code org.telegram.relay.ui}.
 */
public final class RelayCloudSettings {
    private RelayCloudSettings() {
    }

    /** What the screen draws. */
    public static final class State {
        /** The server offers it and the person may use it: the switch is enabled. */
        public boolean usable;
        public boolean enabled;
        /** "Not available on this server", "Not enabled for your account", "Turned on by your administrator", or null. */
        public String note;
        public String tier = "auto";
        public String status = "Off";
        public List<String> keptOnPhone = new ArrayList<String>();
    }

    public static State state(int account) {
        State s = new State();
        RelayCloudHandoff h = RelayCloudHandoff.of(account);
        if (h == null) {
            s.note = "Not available on this server";
            return s;
        }
        CloudWire.SettingsCache c = h.cache();
        boolean available = c.config != null && c.config.available && !Boolean.FALSE.equals(c.settings.available);
        boolean allowed = c.config != null && c.config.allowed && !Boolean.FALSE.equals(c.settings.allowed);
        s.usable = available && allowed;
        s.enabled = c.settings.enabled && s.usable;
        if (!available) s.note = "Not available on this server";
        else if (!allowed) s.note = "Not enabled for your account";
        else if (c.settings.adminOn && !c.settings.setByPerson) s.note = "Turned on by your administrator";
        s.tier = c.settings.tier;
        s.status = h.statusLine();
        s.keptOnPhone = new ArrayList<String>(c.settings.keptOnPhone);
        return s;
    }

    public static String statusLine(int account) {
        RelayCloudHandoff h = RelayCloudHandoff.of(account);
        return h != null ? h.statusLine() : CloudRoutes.statusLine(false, false, null);
    }

    public interface Done {
        /** Main thread; {@code error} null when it worked. */
        void done(String error);
    }

    /** Reads the server's setting again. */
    public static void refresh(int account, final Done done) {
        final RelayCloudHandoff h = RelayCloudHandoff.of(account);
        if (h == null) {
            if (done != null) done.done("Not available on this server");
            return;
        }
        background(new Runnable() {
            @Override
            public void run() {
                h.refreshSettings();
                finish(done, null);
            }
        });
    }

    /** {@code enabled}, {@code tier}, {@code keptOnPhone}: each null to leave it. */
    public static void update(int account, final Boolean enabled, final String tier, final List<String> keptOnPhone, final Done done) {
        final RelayCloudHandoff h = RelayCloudHandoff.of(account);
        if (h == null) {
            if (done != null) done.done("Not available on this server");
            return;
        }
        background(new Runnable() {
            @Override
            public void run() {
                String[] error = new String[1];
                CloudWire.Settings s = h.putSettings(enabled, tier, keptOnPhone, error);
                finish(done, s == null ? (error[0] != null ? error[0] : "It did not work.") : null);
            }
        });
    }

    public interface Listener {
        void changed(int account);
    }

    public static Object addListener(final Listener l) {
        RelayCloudUi.SettingsListener w = new RelayCloudUi.SettingsListener() {
            @Override
            public void changed(int account) {
                l.changed(account);
            }
        };
        RelayCloudUi.addListener(w);
        return w;
    }

    public static void removeListener(Object token) {
        if (token instanceof RelayCloudUi.SettingsListener) RelayCloudUi.removeListener((RelayCloudUi.SettingsListener) token);
    }

    private static void background(Runnable r) {
        Thread t = new Thread(r, "relay-cloud-settings");
        t.setDaemon(true);
        t.start();
    }

    private static void finish(final Done done, final String error) {
        if (done == null) return;
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                done.done(error);
            }
        });
    }
}
