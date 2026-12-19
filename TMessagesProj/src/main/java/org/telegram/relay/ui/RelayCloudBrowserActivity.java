package org.telegram.relay.ui;

import android.content.Context;
import android.view.View;

import org.telegram.messenger.LocaleController;
import org.telegram.messenger.R;
import org.telegram.relay.agent.RelayCloudSettings;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.Components.BulletinFactory;
import org.telegram.ui.Components.RecyclerListView;
import org.telegram.ui.Components.UItem;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.Components.UniversalFragment;

import java.util.ArrayList;
import java.util.List;

import static org.telegram.messenger.LocaleController.getString;

/**
 * Settings › Cloud browser (docs relay-cloud-handoff.md, "What the person sees"; docs/relay/AGENT-CLOUD.md): the
 * switch (off by default; disabled with "Not available on this server" / "Not enabled for your account" after
 * {@code /v2/config}'s {@code cloud}), the paragraph, the engine (Automatic · Standard · Reliable), the status line and
 * the sites kept on the phone. The setting lives on the server ({@code GET/PUT /v2/cloud/settings}).
 */
public class RelayCloudBrowserActivity extends UniversalFragment {

    private static final int ID_SWITCH = 1;
    private static final int ID_AUTO = 2;
    private static final int ID_STANDARD = 3;
    private static final int ID_RELIABLE = 4;
    private static final int ID_STATUS = 5;
    private static final int ID_KEPT_BASE = 100;

    private RelayCloudSettings.State state;
    private Object listener;
    private boolean busy;

    /** The Settings row's value. */
    public static String statusLine(int account) {
        return RelayCloudSettings.statusLine(account);
    }

    @Override
    protected boolean useSimpleActionBar() {
        return true;
    }

    @Override
    public View createView(Context context) {
        setHasOwnBackground(true);
        fragmentView = super.createView(context);
        listView.setSections();
        listView.setSectionsDrawBackground(true);
        return fragmentView;
    }

    @Override
    protected RecyclerListView getListViewForSimpleGlass() {
        return listView;
    }

    @Override
    public boolean isSupportEdgeToEdge() {
        return true;
    }

    @Override
    protected CharSequence getTitle() {
        return getString(R.string.RelayCloudBrowser);
    }

    @Override
    public boolean onFragmentCreate() {
        state = RelayCloudSettings.state(currentAccount);
        listener = RelayCloudSettings.addListener(new RelayCloudSettings.Listener() {
            @Override
            public void changed(int account) {
                if (account == currentAccount) reload();
            }
        });
        RelayCloudSettings.refresh(currentAccount, new RelayCloudSettings.Done() {
            @Override
            public void done(String error) {
                reload();
            }
        });
        return super.onFragmentCreate();
    }

    @Override
    public void onFragmentDestroy() {
        RelayCloudSettings.removeListener(listener);
        super.onFragmentDestroy();
    }

    private void reload() {
        state = RelayCloudSettings.state(currentAccount);
        if (listView != null && listView.adapter != null) listView.adapter.update(true);
    }

    @Override
    protected void fillItems(ArrayList<UItem> items, UniversalAdapter adapter) {
        RelayCloudSettings.State s = state != null ? state : RelayCloudSettings.state(currentAccount);
        items.add(UItem.asCheck(ID_SWITCH, getString(R.string.RelayCloudBrowser)).setChecked(s.enabled).setEnabled(s.usable && !busy));
        // Cloud-first (docs/relay-cloud-first.md): agents open pages in the cloud; the page comes here only when needed.
        items.add(UItem.asShadow((s.note != null ? s.note + ". " : "") + getString(s.cloudFirst ? R.string.RelayCloudBrowserInfoCloudFirst : R.string.RelayCloudBrowserInfo)));
        items.add(UItem.asHeader(getString(R.string.RelayCloudEngine)));
        // Plain radio rows (asRadio with a value draws the value over the title), the explanation below the group as
        // on iOS.
        items.add(UItem.asRadio(ID_AUTO, getString(R.string.RelayCloudEngineAuto)).setChecked("auto".equals(s.tier)).setEnabled(s.usable));
        items.add(UItem.asRadio(ID_STANDARD, getString(R.string.RelayCloudEngineStandard)).setChecked("standard".equals(s.tier)).setEnabled(s.usable));
        items.add(UItem.asRadio(ID_RELIABLE, getString(R.string.RelayCloudEngineReliable)).setChecked("reliable".equals(s.tier)).setEnabled(s.usable));
        items.add(UItem.asShadow(getString(R.string.RelayCloudEngineInfo)));
        items.add(UItem.asButton(ID_STATUS, getString(R.string.RelayCloudStatus), s.status));
        items.add(UItem.asShadow(null));
        items.add(UItem.asHeader(getString(R.string.RelayCloudKeptHeader)));
        for (int i = 0; i < s.keptOnPhone.size(); i++) {
            items.add(UItem.asButton(ID_KEPT_BASE + i, s.keptOnPhone.get(i), getString(R.string.RelayCloudKeptRemove)));
        }
        items.add(UItem.asShadow(s.keptOnPhone.isEmpty() ? getString(R.string.RelayCloudKeptNone)
                : getString(R.string.RelayCloudKeptInfo)));
    }

    @Override
    protected void onClick(UItem item, View view, int position, float x, float y) {
        if (state == null) return;
        if (item.id == ID_SWITCH) {
            if (!state.usable || busy) {
                if (state.note != null) BulletinFactory.of(this).createSimpleBulletin(org.telegram.messenger.R.raw.info, state.note).show();
                return;
            }
            put(!state.enabled, null, null);
        } else if (item.id == ID_AUTO || item.id == ID_STANDARD || item.id == ID_RELIABLE) {
            if (!state.usable) return;
            put(null, item.id == ID_AUTO ? "auto" : item.id == ID_STANDARD ? "standard" : "reliable", null);
        } else if (item.id == ID_STATUS) {
            reload();
        } else if (item.id >= ID_KEPT_BASE && item.id < ID_KEPT_BASE + state.keptOnPhone.size()) {
            final String site = state.keptOnPhone.get(item.id - ID_KEPT_BASE);
            AlertDialog dialog = new AlertDialog.Builder(getContext(), getResourceProvider())
                    .setTitle(site)
                    .setMessage(LocaleController.formatString(R.string.RelayCloudKeptRemoveConfirm, site))
                    .setPositiveButton(getString(R.string.RelayCloudKeptRemove), new AlertDialog.OnButtonClickListener() {
                        @Override
                        public void onClick(AlertDialog d, int which) {
                            List<String> kept = new ArrayList<String>(state.keptOnPhone);
                            kept.remove(site);
                            put(null, null, kept);
                        }
                    })
                    .setNegativeButton(getString(R.string.Cancel), null)
                    .create();
            showDialog(dialog);
        }
    }

    private void put(Boolean enabled, String tier, List<String> kept) {
        busy = true;
        if (listView != null && listView.adapter != null) listView.adapter.update(true);
        RelayCloudSettings.update(currentAccount, enabled, tier, kept, new RelayCloudSettings.Done() {
            @Override
            public void done(String error) {
                busy = false;
                reload();
                if (error != null && getParentActivity() != null) BulletinFactory.of(RelayCloudBrowserActivity.this).createSimpleBulletin(org.telegram.messenger.R.raw.error, error).show();
            }
        });
    }

    @Override
    protected boolean onLongClick(UItem item, View view, int position, float x, float y) {
        return false;
    }
}
