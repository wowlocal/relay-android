package org.relaychat.debug;

import android.content.BroadcastReceiver;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;

import org.telegram.messenger.UserConfig;

/**
 * Agent browser debug hooks (afatDebug only):
 *
 * <pre>
 * adb shell am broadcast -a org.relaychat.DEBUG_AGENT -p org.relaychat.android.debug --es op state --es rid 42
 * adb shell am broadcast -a org.relaychat.DEBUG_APPS -p org.relaychat.android.debug --es op state --es rid 43
 * </pre>
 * See {@code org.telegram.relay.agent.RelayAgentDebug} (ops run on their own thread; the answer is files/relay-agent-<rid>.json).
 */
public class RelayAgentDebugHooks extends ContentProvider {
    public static final String ACTION_AGENT = "org.relaychat.DEBUG_AGENT";
    /** Bot apps (B4): {@code org.telegram.relay.agent.RelayAppsDebug}. */
    public static final String ACTION_APPS = "org.relaychat.DEBUG_APPS";

    @Override
    public boolean onCreate() {
        Context context = getContext();
        if (context == null) {
            return false;
        }
        IntentFilter filter = new IntentFilter(ACTION_AGENT);
        filter.addAction(ACTION_APPS);
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent intent) {
                String op = intent.getStringExtra("op");
                if (ACTION_APPS.equals(intent.getAction())) {
                    org.telegram.relay.agent.RelayAgentDebug.runApps(UserConfig.selectedAccount, op, intent);
                } else {
                    org.telegram.relay.agent.RelayAgentDebug.run(UserConfig.selectedAccount, op, intent);
                }
            }
        };
        if (Build.VERSION.SDK_INT >= 33) {
            context.getApplicationContext().registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
        } else {
            context.getApplicationContext().registerReceiver(receiver, filter);
        }
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        return null;
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        return 0;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        return 0;
    }
}
