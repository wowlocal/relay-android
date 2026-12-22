package org.relaychat.agent.cloud;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The person's routes as this device knows them (docs relay-cloud-handoff.md, "Open → phone" and "The task on the
 * phone while its page is in the cloud"; iOS {@code CloudRouteTable}): {@code GET /v2/cloud/routes} at launch and on
 * coming to the front, then every {@code cloud_route} event. A route in state {@code phone} is the same as none
 * (dropped). An event older than what is known (a lower epoch) is ignored. Thread-safe (synchronized): the socket
 * thread applies events, the main thread and the WebView threads read the lease.
 */
public final class CloudRoutes {
    /**
     * A task whose page the cloud holds (finding 6): drawn in the chip and the task list with the cloud glyph, counted
     * for its bot's permission, without a cap slot.
     */
    public static final class RemoteTask {
        /** {@code <bot>/<task>}. */
        public final String key;
        public final String bot;
        public final String botName;
        public final String task;
        public final String title;
        public final String site;
        public final String url;
        public final String channel;
        public final CloudWire.RouteState state;
        public final String tier;
        public final CloudWire.Handover handover;
        public final CloudWire.Handover choice;
        public final Long lastCommandAt;
        public final long epoch;

        RemoteTask(CloudWire.Route route, CloudWire.RouteTask t) {
            this.key = t.key();
            this.bot = t.bot;
            this.botName = t.botName;
            this.task = t.task;
            this.title = t.title;
            this.site = route.site;
            this.url = t.url;
            this.channel = t.channel;
            this.state = route.state;
            this.tier = route.tier;
            this.handover = t.handover;
            this.choice = route.state == CloudWire.RouteState.CLOUD && t.handover == null
                    && t.choice != null && t.choice.isChoice() ? t.choice : null;
            this.lastCommandAt = t.lastCommandAt;
            this.epoch = route.epoch;
        }

        /** "Vitalik · flights", or "Vitalik". */
        public String label() {
            String name = botName == null || botName.isEmpty() ? "Agent" : botName;
            return title != null && !title.isEmpty() ? name + " · " + title : name;
        }
    }

    private final Map<String, CloudWire.Route> routes = new LinkedHashMap<String, CloudWire.Route>();
    /** Phone routes the cloud handed back that no device has adopted yet ({@code pending_takeback}), by site. */
    private final Map<String, CloudWire.Route> pending = new LinkedHashMap<String, CloudWire.Route>();
    /** Site → the newest epoch seen (kept when the route went back to phone): an older event never replaces a newer one. */
    private final Map<String, Long> epochs = new java.util.HashMap<String, Long>();
    /** The full list was read at least once (the lease waits for it at launch). */
    private boolean loaded;

    /** The full list from {@code GET /v2/cloud/routes} (routes not in state phone). */
    public synchronized void replaceAll(List<CloudWire.Route> list) {
        Map<String, CloudWire.Route> known = new LinkedHashMap<String, CloudWire.Route>(routes);
        routes.clear();
        pending.clear();
        for (CloudWire.Route r : list) {
            if (r.site.isEmpty()) continue;
            Long seen = epochs.get(r.site);
            if (seen != null && seen > r.epoch) {
                // An event newer than this answer arrived meanwhile: it stands.
                CloudWire.Route newer = known.get(r.site);
                if (newer != null) routes.put(r.site, newer);
                continue;
            }
            epochs.put(r.site, r.epoch);
            if (r.state != CloudWire.RouteState.PHONE) routes.put(r.site, r);
            else if (r.pendingTakeback) pending.put(r.site, r);
        }
        loaded = true;
        notifyAll();
    }

    /** One route (an event, a commit's or unfence's answer). False when it was older than what is known. */
    public synchronized boolean apply(CloudWire.Route route) {
        if (route == null || route.site.isEmpty()) return false;
        Long seen = epochs.get(route.site);
        if (seen != null && seen > route.epoch) return false;
        epochs.put(route.site, route.epoch);
        if (route.state == CloudWire.RouteState.PHONE) {
            routes.remove(route.site);
            if (route.pendingTakeback) pending.put(route.site, route);
            else pending.remove(route.site);
        } else {
            routes.put(route.site, route);
            pending.remove(route.site);
        }
        notifyAll();
        return true;
    }

    /** The {@code pending_takeback} routes (handed back to the phone, not adopted yet). */
    public synchronized List<CloudWire.Route> pendingTakebacks() {
        return new ArrayList<CloudWire.Route>(pending.values());
    }

    /** The site was taken back (or another device did): no longer pending. */
    public synchronized void takenBack(String site) {
        pending.remove(site);
    }

    public synchronized void remove(String site) {
        routes.remove(site);
        notifyAll();
    }

    public synchronized void clear() {
        routes.clear();
        pending.clear();
        epochs.clear();
        loaded = false;
    }

    /** The newest epoch seen for the site, or -1. */
    public synchronized long epoch(String site) {
        Long e = epochs.get(site);
        return e != null ? e : -1;
    }

    public synchronized boolean isLoaded() {
        return loaded;
    }

    /** Waits (a WebView thread, never the main thread) at most {@code ms} for the first full list. */
    public synchronized boolean awaitLoaded(long ms) {
        long end = System.currentTimeMillis() + ms;
        while (!loaded) {
            long left = end - System.currentTimeMillis();
            if (left <= 0) return false;
            try {
                wait(left);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return loaded;
            }
        }
        return true;
    }

    public synchronized CloudWire.Route route(String site) {
        return site != null ? routes.get(site) : null;
    }

    public synchronized CloudWire.Route routeForUrl(String url) {
        String site = CloudSite.siteOfUrl(url);
        return site != null ? routes.get(site) : null;
    }

    /** The route that keeps this device from loading the site (the lease): any route but this phone's own. */
    public synchronized CloudWire.Route lease(String site, String deviceId) {
        CloudWire.Route r = site != null ? routes.get(site) : null;
        // Committed by this device too: until the un-fence lands the cloud may take it over (one holder per site).
        if (r == null || r.heldBy(deviceId)) return null;
        return r;
    }

    public synchronized List<CloudWire.Route> all() {
        return new ArrayList<CloudWire.Route>(routes.values());
    }

    /** The tasks whose pages the cloud holds or is taking over, oldest site first. */
    public synchronized List<RemoteTask> remoteTasks() {
        List<CloudWire.Route> list = new ArrayList<CloudWire.Route>(routes.values());
        Collections.sort(list, new Comparator<CloudWire.Route>() {
            @Override
            public int compare(CloudWire.Route a, CloudWire.Route b) {
                long sa = a.since != null ? a.since : 0, sb = b.since != null ? b.since : 0;
                if (sa != sb) return sa < sb ? -1 : 1;
                return a.site.compareTo(b.site);
            }
        });
        List<RemoteTask> out = new ArrayList<RemoteTask>();
        for (CloudWire.Route r : list) {
            // In the cloud, or committed to it (cloud-first: a start's task is the cloud's from the commit).
            if (!r.showsRemote()) continue;
            for (CloudWire.RouteTask t : r.tasks) out.add(new RemoteTask(r, t));
        }
        return out;
    }

    public synchronized RemoteTask remoteTask(String key) {
        for (RemoteTask t : remoteTasks()) if (t.key.equals(key)) return t;
        return null;
    }

    /** The bot has a task in the cloud (its permission lasts, finding 6). */
    public synchronized boolean botInCloud(String bot) {
        for (RemoteTask t : remoteTasks()) if (t.bot.equals(bot)) return true;
        return false;
    }

    /** The sites in the cloud (the Settings status line). */
    public synchronized List<String> cloudSites() {
        List<String> out = new ArrayList<String>();
        for (CloudWire.Route r : routes.values()) if (r.inCloud()) out.add(r.site);
        Collections.sort(out);
        return out;
    }

    /** The Settings status line (docs relay-cloud-handoff.md, "What the person sees"). */
    public static String statusLine(boolean on, boolean unreachable, List<String> cloudSites) {
        if (!on) return "Off";
        if (unreachable) return "Cloud unreachable · pages stay on the phone";
        if (cloudSites == null || cloudSites.isEmpty()) return "On · nothing in the cloud";
        int n = cloudSites.size();
        StringBuilder b = new StringBuilder();
        for (String s : cloudSites) {
            if (b.length() > 0) b.append(", ");
            b.append(s);
        }
        return "On · " + n + " page" + (n == 1 ? "" : "s") + " in the cloud (" + b + ")";
    }
}
