package org.relaychat.agent.apps;

import org.relaychat.agent.relevance.RelevanceAccount;
import org.relaychat.agent.relevance.RelevanceCompose;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The Apps tab's composed order, shared by the tab and the Apps drawer (docs relay-apps-drawer.md, Fable's decision:
 * one composition, not two): the stored layout in display order ({@code widgets_first}), the Browser first, then
 * relevance's plan (hidden items leave, promoted ones go to the front, demoted ones to the end, sizes follow the
 * verdict; items new since the plan keep their layout place). Fails open: no plan, the layout as it is.
 */
public final class AppsComposition {
    private AppsComposition() {
    }

    /** The layout's items as the tab shows them before relevance: display order, the Browser first. */
    public static List<GridItem> base(LayoutState layout) {
        List<GridItem> list = layout != null ? layout.displayItems() : new ArrayList<GridItem>();
        if (!list.contains(GridItem.BROWSER)) list.add(0, GridItem.BROWSER);
        return list;
    }

    /** What relevance's {@code composeApps} needs per app: its bot, its name, its widgets. */
    public static final class Inputs {
        public final Map<String, String> bots = new HashMap<String, String>();
        public final Map<String, String> names = new HashMap<String, String>();
        public final Map<String, List<AppManifest.Widget>> widgets = new HashMap<String, List<AppManifest.Widget>>();
    }

    public static Inputs inputs(AppSync sync, LayoutState layout, List<GridItem> list) {
        Inputs in = new Inputs();
        for (GridItem it : list) {
            if (it.app == null || in.bots.containsKey(it.app)) continue;
            AppSummary a = sync != null ? sync.app(it.app) : null;
            in.bots.put(it.app, a != null && a.botUserId != null ? a.botUserId : it.app);
            in.names.put(it.app, a != null ? a.name : it.app);
            if (layout != null) in.widgets.put(it.app, layout.widgets(it.app));
        }
        return in;
    }

    /** Makes the plan (the relevance engine; not on the main thread once the account runs). Null on failure. */
    public static RelevanceAccount.AppsTab plan(RelevanceAccount ra, AppSync sync, LayoutState layout, List<GridItem> list, boolean tablet) {
        if (ra == null) return null;
        Inputs in = inputs(sync, layout, list);
        try {
            return ra.composeApps(list, in.bots, in.names, in.widgets, tablet);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** {@code list} as {@code plan} shows it (the tab's order). A null plan: the list unchanged. */
    public static List<GridItem> apply(RelevanceAccount.AppsTab plan, List<GridItem> list) {
        if (plan == null) return new ArrayList<GridItem>(list);
        Map<String, Integer> rank = new HashMap<String, Integer>();
        for (int i = 0; i < plan.items.size(); i++) rank.put(RelevanceAccount.key(plan.items.get(i)), i);
        Set<String> hidden = new HashSet<String>();
        for (RelevanceCompose.Hidden h : plan.hidden) hidden.add(h.key);
        List<GridItem> kept = new ArrayList<GridItem>();
        for (GridItem it : list) if (!hidden.contains(RelevanceAccount.key(it))) kept.add(it);
        final Map<String, Integer> r = rank;
        List<GridItem> inPlan = new ArrayList<GridItem>();
        for (GridItem it : kept) if (rank.containsKey(RelevanceAccount.key(it))) inPlan.add(it);
        Collections.sort(inPlan, (a, b) -> Integer.compare(r.get(RelevanceAccount.key(a)), r.get(RelevanceAccount.key(b))));
        List<GridItem> out = new ArrayList<GridItem>(inPlan);
        for (int i = 0; i < kept.size(); i++) {
            GridItem it = kept.get(i);
            if (!rank.containsKey(RelevanceAccount.key(it))) out.add(Math.min(i, out.size()), it);
        }
        for (int i = 0; i < out.size(); i++) {
            GridItem it = out.get(i);
            AppManifest.Size size = plan.sizes.get(RelevanceAccount.key(it));
            if (it.type == GridItem.Type.WIDGET && size != null) out.set(i, GridItem.widget(it.app, it.widget, size));
        }
        return out;
    }

    /** One fresh composition: the shown list and the plan behind it (null: fail open). */
    public static final class Result {
        public final List<GridItem> items;
        public final RelevanceAccount.AppsTab plan;

        Result(List<GridItem> items, RelevanceAccount.AppsTab plan) {
            this.items = items;
            this.plan = plan;
        }
    }

    public static Result compose(RelevanceAccount ra, AppSync sync, boolean tablet) {
        LayoutState layout = sync != null ? sync.layout() : null;
        List<GridItem> list = base(layout);
        RelevanceAccount.AppsTab plan = plan(ra, sync, layout, list, tablet);
        return new Result(apply(plan, list), plan);
    }
}
