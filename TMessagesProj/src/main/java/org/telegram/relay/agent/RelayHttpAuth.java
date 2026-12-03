package org.telegram.relay.agent;

import android.app.Activity;
import android.content.Context;
import android.graphics.Rect;
import android.text.InputType;
import android.util.TypedValue;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.webkit.HttpAuthHandler;
import android.webkit.WebView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.gson.JsonObject;

import org.relaychat.agent.android.ui.HoldMenu;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.LaunchActivity;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * HTTP sign-in (Basic / Digest) in Relay's browser (iOS "HTTP sign-in"): upstream Telegram has no
 * {@code onReceivedHttpAuthRequest}, so WebView cancelled the challenge and the site showed its 401 page. Now a native
 * dialog asks for a user name (no capitals, no corrections: "admin" must stay "admin") and a password and proceeds;
 * while it waits, the challenged host is pending for that page, so the agent stops waiting for the load and its results
 * carry the blocker {@code http_auth} with an observation that starts {@code SIGN-IN DIALOG:} (the dialog is not part
 * of the page). Only the person can answer it; the agent never types into it.
 */
final class RelayHttpAuth {
    /** The challenged host per page while its dialog waits (main thread). */
    private static final Map<WebView, String> PENDING = new WeakHashMap<WebView, String>();
    private static WeakReference<Prompt> shown = new WeakReference<Prompt>(null);

    private RelayHttpAuth() {
    }

    static final class Prompt {
        final WeakReference<WebView> view;
        final HttpAuthHandler handler;
        final String host;
        final String realm;
        AlertDialog dialog;
        EditText user;
        EditText password;
        boolean answered;

        Prompt(WebView view, HttpAuthHandler handler, String host, String realm) {
            this.view = new WeakReference<WebView>(view);
            this.handler = handler;
            this.host = host;
            this.realm = realm;
        }

        void proceed(String name, String pass) {
            if (answered) return;
            answered = true;
            clear();
            try {
                handler.proceed(name, pass);
            } catch (Throwable ignore) {
                // the page went away
            }
            dismissDialog();
        }

        void cancel() {
            if (answered) return;
            answered = true;
            clear();
            try {
                handler.cancel();
            } catch (Throwable ignore) {
            }
            dismissDialog();
        }

        private void clear() {
            WebView w = view.get();
            if (w != null && host.equals(PENDING.get(w))) PENDING.remove(w);
        }

        private void dismissDialog() {
            try {
                if (dialog != null && dialog.isShowing()) dialog.dismiss();
            } catch (Throwable ignore) {
            }
        }
    }

    /** BWVC's onReceivedHttpAuthRequest for a browser page (main thread): true when the dialog is up. */
    static boolean onRequest(WebView view, HttpAuthHandler handler, String host, String realm) {
        Context context = view.getContext();
        Activity activity = AndroidUtilities.findActivity(context);
        if (activity == null) activity = LaunchActivity.instance;
        if (activity == null || activity.isFinishing() || !AndroidUtilities.isSafeToShow(activity)) {
            return false;
        }
        final Prompt prompt = new Prompt(view, handler, host != null ? host : "", realm != null ? realm : "");
        // A newer challenge for the same page replaces a deferred one: the older handler is cancelled first (its
        // request would otherwise wait forever; independent review, sub-review item), before the new one is pending.
        Prompt older = DEFERRED.remove(view);
        if (older != null && older != prompt) {
            older.cancel();
            deferredReplaced++;
            android.util.Log.i(RelayAgentCoordinator.TAG, "HTTP sign-in for " + older.host + " replaced by a newer one: the older cancelled");
        }
        PENDING.put(view, prompt.host);
        if (RelayAgentHooks.headless(view)) {
            // An agent's staged page (AGENT-OFFSCREEN §3.6): the challenge stays pending (blocker http_auth) and the
            // dialog shows only when the person watches the page.
            DEFERRED.put(view, prompt);
            android.util.Log.i(RelayAgentCoordinator.TAG, "HTTP sign-in for " + prompt.host + " kept for when the page is watched");
            return true;
        }
        present(activity, prompt);
        return true;
    }

    /** Deferred challenges replaced by a newer one of the same page (their handler cancelled; debug state). */
    private static int deferredReplaced;

    /** Sign-in challenges of staged pages, shown when the page is watched (main thread). */
    private static final Map<WebView, Prompt> DEFERRED = new WeakHashMap<WebView, Prompt>();

    /** The agent's page is watched now: its waiting sign-in dialog shows. */
    static void showDeferred(WebView view) {
        Prompt prompt = view != null ? DEFERRED.remove(view) : null;
        Activity activity = LaunchActivity.instance;
        if (prompt == null || prompt.answered || activity == null || activity.isFinishing()) return;
        present(activity, prompt);
    }

    private static void present(Activity activity, final Prompt prompt) {
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = AndroidUtilities.dp(24);
        box.setPadding(pad, AndroidUtilities.dp(4), pad, 0);
        TextView message = new TextView(activity);
        message.setText(prompt.host + " asks for a user name and password" + (prompt.realm.isEmpty() ? "." : " (“" + prompt.realm + "”)."));
        message.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        message.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 15);
        box.addView(message);
        prompt.user = field(activity, "User Name");
        // No capitals, no corrections, no suggestions: a user name is typed as is.
        prompt.user.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        prompt.user.setTypeface(android.graphics.Typeface.DEFAULT); // the visible-password variation would make it monospaced
        prompt.user.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        if (android.os.Build.VERSION.SDK_INT >= 26) prompt.user.setAutofillHints(View.AUTOFILL_HINT_USERNAME);
        prompt.password = field(activity, "Password");
        prompt.password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        prompt.password.setTypeface(android.graphics.Typeface.DEFAULT);
        prompt.password.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        if (android.os.Build.VERSION.SDK_INT >= 26) prompt.password.setAutofillHints(View.AUTOFILL_HINT_PASSWORD);
        prompt.password.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                prompt.proceed(prompt.user.getText().toString(), prompt.password.getText().toString());
                return true;
            }
            return false;
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(48));
        lp.topMargin = AndroidUtilities.dp(12);
        box.addView(prompt.user, lp);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, AndroidUtilities.dp(48));
        lp2.topMargin = AndroidUtilities.dp(8);
        box.addView(prompt.password, lp2);

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("Sign in to " + prompt.host)
                .setView(box)
                .setPositiveButton("Sign In", (d, which) -> prompt.proceed(prompt.user.getText().toString(), prompt.password.getText().toString()))
                .setNegativeButton("Cancel", (d, which) -> prompt.cancel())
                .create();
        dialog.setOnDismissListener(d -> prompt.cancel());
        dialog.setCanceledOnTouchOutside(false);
        prompt.dialog = dialog;
        shown = new WeakReference<Prompt>(prompt);
        dialog.show();
        prompt.user.requestFocus();
        android.util.Log.i(RelayAgentCoordinator.TAG, "HTTP sign-in dialog for " + prompt.host);
    }

    private static EditText field(Context context, String hint) {
        EditText e = new EditText(context);
        e.setHint(hint);
        e.setSingleLine(true);
        e.setTextSize(TypedValue.COMPLEX_UNIT_DIP, 16);
        e.setTextColor(Theme.getColor(Theme.key_dialogTextBlack));
        e.setHintTextColor(Theme.getColor(Theme.key_dialogTextGray3));
        e.setContentDescription(hint);
        return e;
    }

    /** The host whose dialog waits over {@code view}, or null (main thread). */
    static String pending(WebView view) {
        return view != null ? PENDING.get(view) : null;
    }

    /** The dialog up now (debug). */
    static Prompt current() {
        Prompt p = shown.get();
        return p != null && !p.answered ? p : null;
    }

    /** Debug state: the dialog, its fields' text and rects (main thread). */
    static void debugState(JsonObject out) {
        Prompt p = current();
        out.addProperty("httpAuthDeferredReplaced", deferredReplaced);
        out.addProperty("httpAuthDialog", p != null);
        if (p == null) return;
        out.addProperty("httpAuthHost", p.host);
        out.addProperty("httpAuthUser", p.user.getText().toString());
        out.addProperty("httpAuthUserInputType", p.user.getInputType());
        Rect u = HoldMenu.screenRect(p.user);
        Rect w = HoldMenu.screenRect(p.password);
        if (u != null) out.add("httpAuthUserRect", RelayAgentUi.rect(u));
        if (w != null) out.add("httpAuthPasswordRect", RelayAgentUi.rect(w));
    }
}
