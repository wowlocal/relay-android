package org.telegram.relay.agent;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Rect;
import android.text.SpannableStringBuilder;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;

import com.google.gson.JsonObject;

import org.relaychat.agent.android.ui.HoldMenu;
import org.relaychat.agent.browserkit.AgentLanguage;
import org.relaychat.agent.browserkit.AgentStrings;
import org.relaychat.agent.cloud.CloudSite;
import org.relaychat.agent.cloud.CloudWire;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.session.ConsentAlerts;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.LaunchActivity;

import java.util.List;
import java.util.concurrent.Executor;

/**
 * The bot's permission question as Telegram's alert (docs/relay-consent-alert.md, BROW-050; the owner: "make telegram
 * alert"): {@link AlertDialog.Builder} as Telegram's own bot permission dialogs, with the title «Разрешить доступ к
 * браузеру?», the text (the bot in bold), and Allow (positive), Always Allow (neutral), Cancel (negative), stacked;
 * Back or a tap outside is Cancel. One alert at a time for every account ({@link ConsentAlerts}): a second bot's question
 * comes up once the shown alert's window has gone. The deadline, the bot's cancel, Stop and an account switch take it
 * away as Cancel; Relay in the background keeps it (the dialog is there on return, and a notification asks meanwhile).
 */
final class RelayConsentAlert implements ConsentAlerts.Presenter {
    private static final Executor MAIN = new Executor() {
        @Override
        public void execute(Runnable r) {
            RelayMain.post(r);
        }
    };
    private static final ConsentAlerts QUEUE = new ConsentAlerts(MAIN, new RelayConsentAlert());

    private RelayConsentAlert() {
    }

    /** {@link AgentHost.Ui#askConsent} for {@code account}'s session. Any thread. */
    static AgentHost.ConsentPrompt ask(final int account, final String botName, final String host, AgentLanguage language,
                                       final AgentHost.ConsentListener listener) {
        AgentHost.ConsentListener heard = new AgentHost.ConsentListener() {
            @Override
            public void onAnswer(AgentHost.ConsentAnswer answer) {
                listener.onAnswer(answer);
                RelayMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (QUEUE.pending().isEmpty()) RelayAgentNotifications.cancelConsentWaiting();
                    }
                });
            }
        };
        ConsentAlerts.Alert alert = QUEUE.ask(account, botName, host, language, heard);
        // Asked while the person is away from Relay: a notification asks, its tap brings Relay back with the alert.
        if (ApplicationLoader.mainInterfacePaused) RelayAgentNotifications.consentWaiting(account, botName, host);
        return alert;
    }

    /** {@link AgentHost.Ui#askPhoneConsent} (docs/relay/AGENT-PHONE.md): the same alert, its words about other apps. */
    static AgentHost.ConsentPrompt askPhone(final int account, final String botName, AgentLanguage language,
                                            final AgentHost.ConsentListener listener) {
        AgentHost.ConsentListener heard = new AgentHost.ConsentListener() {
            @Override
            public void onAnswer(AgentHost.ConsentAnswer answer) {
                listener.onAnswer(answer);
                RelayMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (QUEUE.pending().isEmpty()) RelayAgentNotifications.cancelConsentWaiting();
                    }
                });
            }
        };
        ConsentAlerts.Alert alert = QUEUE.askPhone(account, botName, language, heard);
        if (ApplicationLoader.mainInterfacePaused) RelayAgentNotifications.consentWaiting(account, botName, "apps");
        return alert;
    }


    static void resumed() {
        QUEUE.retry();
    }

    /** LaunchActivity.onPause: a question still unanswered gets its notification (iOS review #6). Main thread. */
    static void paused() {
        List<ConsentAlerts.Alert> pending = QUEUE.pending();
        if (pending.isEmpty()) return;
        ConsentAlerts.Alert a = pending.get(0);
        List<String> sites = a.siteList();
        RelayAgentNotifications.consentWaiting(a.account, a.botName, sites.isEmpty() ? "" : sites.get(0));
    }

    /** LaunchActivity.switchToAccount: the other accounts' questions are answered Cancel. */
    static void accountSelected(int account) {
        QUEUE.accountSelected(account);
    }

    // MARK: Presenter (main thread)

    @Override
    public boolean present(final ConsentAlerts.Alert alert) {
        Activity activity = LaunchActivity.instance;
        if (activity == null || activity.isFinishing() || !AndroidUtilities.isSafeToShow(activity)) return false;
        // A tall alert stays clear of the keyboard; the composer keeps what was typed (§4.8).
        RelayAgentUi.hideKeyboardEverywhere(activity);
        final AgentHost.ConsentAnswer[] chosen = {AgentHost.ConsentAnswer.DENY};
        String[] buttons = alert.buttons();
        AlertDialog.Builder builder = new AlertDialog.Builder(activity);
        builder.setTitle(alert.title());
        builder.setMessage(message(alert));
        builder.setPositiveButton(buttons[0], (d, which) -> chosen[0] = AgentHost.ConsentAnswer.ALLOW);
        builder.setNeutralButton(buttons[1], (d, which) -> chosen[0] = AgentHost.ConsentAnswer.ALWAYS);
        builder.setNegativeButton(buttons[2], (d, which) -> chosen[0] = AgentHost.ConsentAnswer.DENY);
        // Stacked, as the spec's alert (and as Telegram stacks three long buttons anyway).
        builder.forceVerticalButtons();
        // Whatever closes it (a button, Back, a tap outside, a close from the session) answers once; Cancel unless a
        // button said otherwise.
        builder.setOnDismissListener(d -> alert.choose(chosen[0]));
        AlertDialog dialog = builder.create();
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);
        try {
            dialog.show();
        } catch (Throwable t) {
            android.util.Log.w(RelayAgentCoordinator.TAG, "consent alert not shown", t);
            return false;
        }
        if (!dialog.isShowing()) return false;
        stackInSpecOrder(dialog);
        alert.view = dialog;
        android.util.Log.i(RelayAgentCoordinator.TAG, "consent alert for " + alert.botName + " (account " + alert.account + ")");
        return true;
    }

    /** The bot's name bold, as Telegram's own alerts write it ({@code **name**}). */
    private static CharSequence message(ConsentAlerts.Alert alert) {
        return AndroidUtilities.replaceTags(new SpannableStringBuilder(alert.text()));
    }

    /**
     * Telegram-Android stacks vertical buttons with the positive one at the bottom (neutral, negative, positive from the
     * top). The spec's order (Allow, Always Allow, Cancel) is kept from the bottom up, as Telegram anchors its default
     * action there: Cancel, Always Allow, Allow from the top, Always Allow next to Allow.
     */
    private static void stackInSpecOrder(AlertDialog dialog) {
        ViewGroup layout = dialog.getButtonsLayout();
        if (!(layout instanceof LinearLayout)) return;
        View[] order = {dialog.getButton(Dialog.BUTTON_NEGATIVE), dialog.getButton(Dialog.BUTTON_NEUTRAL), dialog.getButton(Dialog.BUTTON_POSITIVE)};
        for (View v : order) if (v == null || v.getParent() != layout) return;
        for (int i = 0; i < order.length; i++) {
            View v = order[i];
            ViewGroup.LayoutParams lp = v.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) ((ViewGroup.MarginLayoutParams) lp).topMargin = i == 0 ? 0 : AndroidUtilities.dp(6);
            layout.removeView(v);
            layout.addView(v, i, lp);
        }
    }

    @Override
    public void update(ConsentAlerts.Alert alert) {
        if (alert.view instanceof AlertDialog) ((AlertDialog) alert.view).setMessage(message(alert));
    }

    @Override
    public void close(ConsentAlerts.Alert alert, Runnable closed) {
        AlertDialog dialog = alert.view instanceof AlertDialog ? (AlertDialog) alert.view : null;
        View decor = dialog != null && dialog.getWindow() != null ? dialog.getWindow().getDecorView() : null;
        if (dialog != null && dialog.isShowing()) {
            try {
                dialog.dismiss();
            } catch (Throwable ignore) {
            }
        }
        // The session hears the answer once the alert's window has gone, so a browser opened right after is not hosted
        // in a dialog because the alert was still on top (§8.5); the next question comes up after it too.
        RelayAgentUi.waitDetached(decor, 0, closed);
    }

    @Override
    public boolean tablet() {
        return AndroidUtilities.isTablet();
    }

    /** The cloud hand-off is on for the account ({@code isOn}, iOS {@code cloud.isOn}) and no site is kept on the phone. */
    @Override
    public boolean cloudContinues(int account, List<String> sites) {
        RelayCloudHandoff h = RelayCloudHandoff.of(account);
        if (h == null) return false;
        CloudWire.SettingsCache c = h.cache();
        if (c == null || !c.isOn()) return false;
        for (String host : sites) {
            String site = CloudSite.siteOfUrl("https://" + host + "/");
            if (c.settings.keptOnPhone.contains(host) || (site != null && c.settings.keptOnPhone.contains(site))) return false;
        }
        return true;
    }

    // MARK: Debug

    /** The alert on screen (title, text as read, rects of its buttons for real taps) and the questions waiting. Main thread. */
    static void debugState(JsonObject out) {
        ConsentAlerts.Alert a = QUEUE.shown();
        out.addProperty("consentAlertsWaiting", Math.max(0, QUEUE.pending().size() - (a != null ? 1 : 0)));
        if (a == null || !(a.view instanceof AlertDialog)) return;
        AlertDialog dialog = (AlertDialog) a.view;
        JsonObject o = new JsonObject();
        o.addProperty("title", a.title());
        o.addProperty("text", AgentStrings.plain(a.text()));
        o.addProperty("showing", dialog.isShowing());
        JsonObject rects = new JsonObject();
        int[] types = {Dialog.BUTTON_POSITIVE, Dialog.BUTTON_NEUTRAL, Dialog.BUTTON_NEGATIVE};
        String[] names = {"allow", "always", "deny"};
        for (int i = 0; i < types.length; i++) {
            View b = dialog.getButton(types[i]);
            Rect r = b != null && b.isShown() ? HoldMenu.screenRect(b) : null;
            if (r != null) rects.add(names[i], RelayAgentUi.rect(r));
        }
        o.add("rects", rects);
        out.add("consentAlert", o);
    }
}
