package org.relaychat.agent.cloud;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;

import java.io.UnsupportedEncodingException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The messages of docs relay-cloud-wire.md as the phone sends and reads them (iOS {@code CloudWire}). Times are Unix ms.
 * Decoding is lenient: a missing key takes its default, so a newer plugin's additions never break an older phone.
 */
public final class CloudWire {
    private CloudWire() {
    }

    // MARK: Paths (relative to /plugins/org.relaychat.browser/)

    public static final String CONFIG = "v2/config";
    public static final String SETTINGS = "v2/cloud/settings";
    public static final String TICKET = "v2/cloud/ticket";
    public static final String COMMIT = "v2/cloud/commit";
    public static final String UNFENCE = "v2/cloud/unfence";
    public static final String BRING_BACK = "v2/cloud/bringback";
    public static final String STOP = "v2/cloud/stop";
    /**
     * The bots the device lets drive pages without asking right now (relay-cloud-wire.md, "Allowed bots": allowed this
     * session or Always Allow, not stopped or ask-next, plus every bot with a live task here or in the cloud): required
     * on the commit ({@link #ALLOWED_BOTS_FIELD}, absent means none; it replaces the plugin's list), and
     * {@code PUT {device_id, bots}} → {@code {"bots": [...]}} to {@link #ALLOWED_BOTS} whenever the set changes. The
     * plugin answers other bots {@code needs_person} for a site the cloud holds (the person sees nothing new).
     */
    public static final String ALLOWED_BOTS = "v2/cloud/allowed-bots";
    public static final String ALLOWED_BOTS_FIELD = "allowed_bots";
    public static final String ALLOWED_BOTS_METHOD = "PUT";
    /**
     * The consent model (decided): {@code allowed_bots} are the bots that may start new tasks (allowed this session or
     * Always Allow, not stopped or ask-next); {@code continue_tasks} are the live task keys ({@code <bot>/<task>}) on the
     * phone or in the cloud, which go on whatever their bot's state. Both on the commit and on the PUT.
     */
    public static final String CONTINUE_TASKS_FIELD = "continue_tasks";

    /** {@code PUT /v2/cloud/allowed-bots {"device_id", "bots", "tasks"}}. */
    public static JsonObject allowedBotsRequest(String deviceId, List<String> bots) {
        return allowedBotsRequest(deviceId, bots, null);
    }

    public static JsonObject allowedBotsRequest(String deviceId, List<String> bots, List<String> tasks) {
        return allowedBotsRequest(deviceId, bots, tasks, null);
    }

    /** As above, with the device's page report (cloud-first; null: left out). */
    public static JsonObject allowedBotsRequest(String deviceId, List<String> bots, List<String> tasks, PageReport report) {
        JsonObject o = new JsonObject();
        o.addProperty("device_id", deviceId);
        o.add("bots", CloudJson.array(bots));
        if (tasks != null) o.add("tasks", CloudJson.array(tasks));
        if (report != null) report.addTo(o, true);
        return o;
    }

    // MARK: Cloud-first (docs/relay-cloud-first.md in the iOS repo, plugin 0.22.0)

    /** One task page on this device and the site it is on. */
    public static final class ReportedPage implements Comparable<ReportedPage> {
        public final String bot;
        public final String task;
        public final String site;

        public ReportedPage(String bot, String task, String site) {
            this.bot = bot != null ? bot : "";
            this.task = task != null ? task : "";
            this.site = site != null ? site : "";
        }

        @Override
        public int compareTo(ReportedPage o) {
            int c = bot.compareTo(o.bot);
            if (c != 0) return c;
            c = task.compareTo(o.task);
            return c != 0 ? c : site.compareTo(o.site);
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof ReportedPage)) return false;
            ReportedPage o = (ReportedPage) other;
            return bot.equals(o.bot) && task.equals(o.task) && site.equals(o.site);
        }

        @Override
        public int hashCode() {
            return (bot.hashCode() * 31 + task.hashCode()) * 31 + site.hashCode();
        }
    }

    /**
     * What the device tells the plugin of its pages (cloud-first, review #2, #7, #10): the truth of "a task's page is on
     * a phone", the sites a cloud-first start must leave to the phone (the person's own page on screen), and that this
     * build knows cloud-first. Sorted and without repeats, so a change is a change of the sets. On the commit and on
     * {@code PUT /v2/cloud/allowed-bots}.
     */
    public static final class PageReport {
        public static final List<String> FEATURES = java.util.Collections.unmodifiableList(java.util.Arrays.asList("cloud_first", "cloud_take_back", "handover_done_url", "cloud_choice"));
        public final List<ReportedPage> pages;
        public final List<String> visibleSites;
        public final List<String> features;
        /**
         * The eval grant of each bot that may start tasks (Always Allow for code, its site grants), as a commit's task
         * {@code eval} carries them: a task that starts in the cloud runs code as here. Only bots with something to
         * grant; sorted by bot. Sent on {@code PUT /v2/cloud/allowed-bots}, not on the commit (its tasks carry their own).
         */
        public final Map<String, EvalGrant> grants;

        public PageReport(List<ReportedPage> pages, List<String> visibleSites) {
            this(pages, visibleSites, FEATURES);
        }

        public PageReport(List<ReportedPage> pages, List<String> visibleSites, List<String> features) {
            this(pages, visibleSites, features, null);
        }

        public PageReport(List<ReportedPage> pages, List<String> visibleSites, List<String> features, Map<String, EvalGrant> grants) {
            java.util.TreeMap<String, EvalGrant> g = new java.util.TreeMap<String, EvalGrant>();
            if (grants != null) {
                for (Map.Entry<String, EvalGrant> e : grants.entrySet()) {
                    EvalGrant v = e.getValue();
                    if (e.getKey() == null || e.getKey().isEmpty() || v == null || (!v.trusted && v.origins.isEmpty())) continue;
                    List<String> origins = new ArrayList<String>(new java.util.TreeSet<String>(v.origins));
                    g.put(e.getKey(), new EvalGrant(v.trusted, origins));
                }
            }
            this.grants = java.util.Collections.unmodifiableMap(g);
            java.util.TreeSet<ReportedPage> p = new java.util.TreeSet<ReportedPage>();
            if (pages != null) p.addAll(pages);
            this.pages = java.util.Collections.unmodifiableList(new ArrayList<ReportedPage>(p));
            java.util.TreeSet<String> v = new java.util.TreeSet<String>();
            if (visibleSites != null) for (String s : visibleSites) if (s != null && !s.isEmpty()) v.add(s);
            this.visibleSites = java.util.Collections.unmodifiableList(new ArrayList<String>(v));
            this.features = java.util.Collections.unmodifiableList(new ArrayList<String>(features != null ? features : FEATURES));
        }

        /** The pages without {@code keys} ({@code <bot>/<task>}: a commit's pages, the cloud's from then on). */
        public PageReport excluding(java.util.Collection<String> keys) {
            List<ReportedPage> left = new ArrayList<ReportedPage>();
            for (ReportedPage p : pages) if (keys == null || !keys.contains(p.bot + "/" + p.task)) left.add(p);
            return new PageReport(left, visibleSites, features, grants);
        }

        void addTo(JsonObject o) {
            addTo(o, false);
        }

        void addTo(JsonObject o, boolean withGrants) {
            JsonArray a = new JsonArray();
            for (ReportedPage p : pages) {
                JsonObject j = new JsonObject();
                j.addProperty("bot", p.bot);
                j.addProperty("task", p.task);
                j.addProperty("site", p.site);
                a.add(j);
            }
            o.add("pages", a);
            o.add("visible_sites", CloudJson.array(visibleSites));
            o.add("features", CloudJson.array(features));
            if (withGrants && !grants.isEmpty()) {
                JsonObject g = new JsonObject();
                for (Map.Entry<String, EvalGrant> e : grants.entrySet()) g.add(e.getKey(), e.getValue().encode());
                o.add("grants", g);
            }
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof PageReport)) return false;
            PageReport o = (PageReport) other;
            return pages.equals(o.pages) && visibleSites.equals(o.visibleSites) && features.equals(o.features) && grants.equals(o.grants);
        }

        @Override
        public int hashCode() {
            return (pages.hashCode() * 31 + visibleSites.hashCode()) * 31 + features.hashCode();
        }
    }

    /**
     * {@code POST {service}/v1/seed/{site}} (cloud-first, with the device ticket): this device's cookies of a site the
     * plugin started in the cloud, and the jar generation of the last mailbox it applied for the site (the jar rule).
     */
    public static String seedPath(String site) {
        return "v1/seed/" + enc(site);
    }

    public static JsonObject seedRequest(long epoch, java.util.Collection<JsonObject> cookies, long appliedGen) {
        return seedRequest(epoch, cookies, appliedGen, null);
    }

    public static JsonObject seedRequest(long epoch, java.util.Collection<JsonObject> cookies, long appliedGen, JsonObject profile) {
        JsonObject o = new JsonObject();
        o.addProperty("epoch", epoch);
        JsonArray a = new JsonArray();
        if (cookies != null) for (JsonObject c : cookies) a.add(c);
        o.add("cookies", a);
        o.addProperty("applied_gen", appliedGen);
        JsonObject settings = CloudDeviceProfile.collect(profile);
        if (settings != null) o.add("deviceProfile", settings);
        return o;
    }

    /** The plugin's feature (on the command ack) for the agent's {@code take_back}. */
    public static final String FEATURE_TAKE_BACK = "cloud_take_back";

    /** {@code custom_org.relaychat.browser_cloud_route}: {@code {"route": {…}}} on every route change. */
    public static final String ROUTE_EVENT = "custom_org.relaychat.browser_cloud_route";

    public static String routesPath(String deviceId) {
        return "v2/cloud/routes?device_id=" + enc(deviceId);
    }

    static String enc(String s) {
        try {
            return URLEncoder.encode(s == null ? "" : s, "UTF-8").replace("+", "%20");
        } catch (UnsupportedEncodingException e) {
            return s;
        }
    }

    // MARK: Settings

    /** {@code GET /v2/config}'s {@code cloud} object. */
    public static final class Config {
        /** Enabled, a secret and at least one tier URL. */
        public boolean available;
        /** The person passes {@code CloudAllowedUsers}. */
        public boolean allowed;
        public boolean autoOn;
        public List<String> tiers = new ArrayList<String>();
        public boolean standardRunsCommands;
        /** Cloud-first (plugin 0.22.0): new agent pages open in the cloud; {@code defaultOn}: on unless the person turns it off. */
        public boolean cloudFirst;
        public boolean defaultOn;

        public static Config decode(JsonObject o) {
            Config c = new Config();
            if (o == null) return c;
            c.available = CloudJson.bool(o, "available", false);
            c.allowed = CloudJson.bool(o, "allowed", false);
            c.autoOn = CloudJson.bool(o, "auto_on", false);
            c.tiers = CloudJson.strings(CloudJson.arr(o, "tiers"));
            c.standardRunsCommands = CloudJson.bool(o, "standard_runs_commands", false);
            c.cloudFirst = CloudJson.bool(o, "cloud_first", false);
            c.defaultOn = CloudJson.bool(o, "default_on", false);
            return c;
        }

        /** The {@code GET /v2/config} body; null when it has no {@code cloud} (a plugin before 0.16.0: not offered). */
        public static Config fromConfigBody(String body) {
            JsonObject o = CloudJson.parseObject(body);
            JsonObject cloud = CloudJson.obj(o, "cloud");
            return cloud != null ? decode(cloud) : null;
        }

        public JsonObject encode() {
            JsonObject o = new JsonObject();
            o.addProperty("available", available);
            o.addProperty("allowed", allowed);
            o.addProperty("auto_on", autoOn);
            o.add("tiers", CloudJson.array(tiers));
            o.addProperty("standard_runs_commands", standardRunsCommands);
            o.addProperty("cloud_first", cloudFirst);
            o.addProperty("default_on", defaultOn);
            return o;
        }
    }

    /** {@code GET /v2/cloud/settings}. {@code tier}: {@code auto}, {@code standard} or {@code reliable}. */
    public static final class Settings {
        public boolean enabled;
        public String tier = "auto";
        public List<String> keptOnPhone = new ArrayList<String>();
        public boolean adminOn;
        public boolean setByPerson;
        /** Plugin 0.16.0 also answers these (null: not said): offered, allowed, on now, and the tier it resolves to. */
        public Boolean available;
        public Boolean allowed;
        public Boolean active;
        public String resolvedTier;

        /** The server may resolve auto differently after its configuration changes. */
        public String effectiveTier() {
            return "standard".equals(resolvedTier) || "reliable".equals(resolvedTier) ? resolvedTier : tier;
        }
        /** Cloud-first (plugin 0.22.0). */
        public boolean cloudFirst;
        public boolean defaultOn;

        public static Settings decode(JsonObject o) {
            Settings s = new Settings();
            if (o == null) return s;
            s.enabled = CloudJson.bool(o, "enabled", false);
            String tier = CloudJson.str(o, "tier", "auto");
            s.tier = "standard".equals(tier) || "reliable".equals(tier) ? tier : "auto";
            s.keptOnPhone = CloudJson.strings(CloudJson.arr(o, "kept_on_phone"));
            s.adminOn = CloudJson.bool(o, "admin_on", false);
            s.setByPerson = CloudJson.bool(o, "set_by_person", false);
            s.available = o.has("available") ? CloudJson.bool(o, "available", false) : null;
            s.allowed = o.has("allowed") ? CloudJson.bool(o, "allowed", false) : null;
            s.active = o.has("active") ? CloudJson.bool(o, "active", false) : null;
            s.resolvedTier = CloudJson.optStr(o, "resolved_tier");
            s.cloudFirst = CloudJson.bool(o, "cloud_first", false);
            s.defaultOn = CloudJson.bool(o, "default_on", false);
            return s;
        }

        public JsonObject encode() {
            JsonObject o = new JsonObject();
            o.addProperty("enabled", enabled);
            o.addProperty("tier", tier);
            if (resolvedTier != null) o.addProperty("resolved_tier", resolvedTier);
            o.add("kept_on_phone", CloudJson.array(keptOnPhone));
            o.addProperty("admin_on", adminOn);
            o.addProperty("set_by_person", setByPerson);
            o.addProperty("cloud_first", cloudFirst);
            o.addProperty("default_on", defaultOn);
            return o;
        }
    }

    /** {@code PUT /v2/cloud/settings}: each field optional (null leaves it out). */
    public static JsonObject settingsUpdate(Boolean enabled, String tier, List<String> keptOnPhone) {
        JsonObject o = new JsonObject();
        if (enabled != null) o.addProperty("enabled", enabled);
        if (tier != null) o.addProperty("tier", tier);
        if (keptOnPhone != null) o.add("kept_on_phone", CloudJson.array(keptOnPhone));
        return o;
    }

    /**
     * What the device keeps of the setting between launches (the account's kv {@code cloud_settings}). The server is
     * the source of truth; this is its last answer.
     */
    public static final class SettingsCache {
        public Settings settings = new Settings();
        /** null: never read (the plugin had no {@code cloud}, or it was not reached yet). */
        public Config config;
        public long savedAt;

        /** The feature runs on this device: the server offers it, the person may use it, and the setting is on. */
        public boolean isOn() {
            return config != null && config.available && config.allowed && settings.enabled;
        }

        /** Cloud-first (docs/relay-cloud-first.md): on, and the server opens new agent pages in the cloud. */
        public boolean isCloudFirst() {
            return isOn() && (settings.cloudFirst || config.cloudFirst);
        }

        public String encode() {
            JsonObject o = new JsonObject();
            o.add("settings", settings.encode());
            if (config != null) o.add("config", config.encode());
            o.addProperty("savedAt", savedAt);
            return o.toString();
        }

        public static SettingsCache decode(String text) {
            SettingsCache c = new SettingsCache();
            if (text == null || text.isEmpty()) return c;
            JsonObject o = CloudJson.parseObject(text);
            c.settings = Settings.decode(CloudJson.obj(o, "settings"));
            JsonObject config = CloudJson.obj(o, "config");
            c.config = config != null ? Config.decode(config) : null;
            c.savedAt = CloudJson.num(o, "savedAt", 0);
            return c;
        }
    }

    // MARK: Ticket

    public static JsonObject ticketRequest(String deviceId) {
        JsonObject o = new JsonObject();
        o.addProperty("device_id", deviceId);
        return o;
    }

    /** {@code POST /v2/cloud/ticket}'s answer. Valid 10 minutes; the device renews it at 8. */
    public static final class Ticket {
        public String ticket = "";
        public long expiresAt;
        public String serviceUrl = "";
        public String tier = "";

        public static Ticket decode(JsonObject o) {
            String t = CloudJson.optStr(o, "ticket");
            String url = CloudJson.optStr(o, "service_url");
            if (t == null || t.isEmpty() || url == null || url.isEmpty()) return null;
            Ticket k = new Ticket();
            k.ticket = t;
            k.serviceUrl = url;
            k.expiresAt = CloudJson.num(o, "expires_at", 0);
            k.tier = CloudJson.str(o, "tier", "");
            return k;
        }

        /** Two minutes before it ends (Unix ms). */
        public long renewAt() {
            return expiresAt - 120_000L;
        }

        private String base() {
            String s = serviceUrl.trim();
            while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
            return s;
        }

        /**
         * The service over a secure scheme, or over cleartext only on loopback (127.0.0.1, localhost, ::1: the dev
         * services through {@code adb reverse}); null for anything else ({@code http}, {@code ws} elsewhere, other
         * schemes). The ticket and the page state never cross the network in clear text.
         */
        String secureBase(boolean socket) {
            String b = base();
            int sep = b.indexOf("://");
            if (sep <= 0) return null;
            String scheme = b.substring(0, sep).toLowerCase(java.util.Locale.ROOT);
            boolean secure = scheme.equals("https") || scheme.equals("wss");
            boolean clear = scheme.equals("http") || scheme.equals("ws");
            if (!secure && !clear) return null;
            // Parsed as a URL (OkHttp's HttpUrl), never by hand: "http://evil.com#@127.0.0.1" is evil.com.
            okhttp3.HttpUrl u = okhttp3.HttpUrl.parse((secure ? "https://" : "http://") + b.substring(sep + 3));
            if (u == null || !u.username().isEmpty() || !u.password().isEmpty() || u.fragment() != null || u.query() != null) return null;
            if (clear && !isLoopback(u.host())) return null;
            String path = u.encodedPath();
            while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
            boolean defaultPort = u.port() == okhttp3.HttpUrl.defaultPort(u.scheme());
            String host = u.host().contains(":") ? "[" + u.host() + "]" : u.host();
            String rest = host + (defaultPort ? "" : ":" + u.port()) + path;
            if (socket) return (secure ? "wss://" : "ws://") + rest;
            return (secure ? "https://" : "http://") + rest;
        }

        static boolean isLoopback(String host) {
            String h = host.toLowerCase(java.util.Locale.ROOT);
            return h.equals("127.0.0.1") || h.equals("localhost") || h.equals("::1");
        }

        /** {@code {service_url}/v1/devices/ws?ticket=…} over wss (ws on loopback only); null when refused. */
        public String socketUrl() {
            String b = secureBase(true);
            return b != null ? b + "/v1/devices/ws?ticket=" + enc(ticket) : null;
        }

        /** A service URL over https (http on loopback only); null when refused. */
        public String serviceUrl(String path) {
            String b = secureBase(false);
            return b != null ? b + "/" + (path.startsWith("/") ? path.substring(1) : path) : null;
        }
    }

    // MARK: Routes

    public enum RouteState {
        PHONE, COMMITTED, MOVING, CLOUD;

        public static RouteState of(String s) {
            if ("committed".equals(s)) return COMMITTED;
            if ("moving".equals(s)) return MOVING;
            if ("cloud".equals(s)) return CLOUD;
            return PHONE;
        }

        public String wire() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    /** A hand-over the bot made in the cloud: drawn as the request card after Bring back. */
    public static final class Handover {
        public String id = "";
        public String message;
        public Integer index;
        /** Cloud-first: the hand-over's {@code done_url} (the page the person should end on). */
        public String doneUrl;

        public boolean isChoice() {
            return message != null && !message.isEmpty() && message.codePointCount(0, message.length()) <= 1400
                    && index == null && doneUrl == null && id.matches("[a-zA-Z0-9_-]{8,64}");
        }

        static Handover decode(JsonObject o) {
            if (o == null) return null;
            Handover h = new Handover();
            h.id = CloudJson.str(o, "id", "");
            h.message = CloudJson.optStr(o, "message");
            Long i = CloudJson.optNum(o, "index");
            h.index = i != null ? (int) (long) i : null;
            h.doneUrl = CloudJson.optStr(o, "done_url");
            return h;
        }
    }

    public static final class RouteTask {
        public String bot = "";
        public String botName = "";
        public String task = "";
        public String title;
        public String channel = "";
        public String root = "";
        public String url;
        public Handover handover;
        public Handover choice;
        public Long lastCommandAt;

        public static RouteTask decode(JsonObject o) {
            RouteTask t = new RouteTask();
            t.bot = CloudJson.str(o, "bot", "");
            t.botName = CloudJson.str(o, "bot_name", "");
            t.task = CloudJson.str(o, "task", "");
            t.title = CloudJson.optStr(o, "title");
            t.channel = CloudJson.str(o, "channel", "");
            t.root = CloudJson.str(o, "root", "");
            t.url = CloudJson.optStr(o, "url");
            t.handover = Handover.decode(CloudJson.obj(o, "handover"));
            t.choice = Handover.decode(CloudJson.obj(o, "choice"));
            t.lastCommandAt = CloudJson.optNum(o, "last_command_at");
            return t;
        }

        /** {@code <bot>/<task>}, as the session keys tasks. */
        public String key() {
            return bot + "/" + task;
        }
    }

    /** {@code route:<person>:<site>}, as the plugin publishes it. */
    public static final class Route {
        public String site = "";
        public RouteState state = RouteState.PHONE;
        /** {@code <device_id>} (phone, committed) or {@code cloud:<tier>} (moving, cloud). */
        public String device = "";
        public long epoch;
        public Long since;
        public Long hideAt;
        public String tier;
        public List<RouteTask> tasks = new ArrayList<RouteTask>();
        /**
         * The commit's answer for a site that was not committable (its route stays phone). The plugin clears it on the
         * next change: never read a cloud refusal from it ({@link #siteRefusedCloud}).
         */
        public String refused;
        /** Why the last change happened ({@code person}, {@code handover}, {@code task_end}, {@code idle}, {@code need}, {@code away}, …). */
        public String reason;
        /**
         * The service's failure code when a move or a cloud run ended on phone: {@code refused} (the site would not
         * continue in the cloud: kept on the phone 24 hours), {@code cloud_full}, {@code cloud_restarted} (transient).
         */
        public String failed;
        /**
         * A phone route the cloud handed back that no device has adopted yet (the site's task ran and maybe handed over
         * in the cloud while Relay was closed): the device takes it back like a Bring back, then {@code POST}s
         * {@link #ADOPTED}.
         */
        public boolean pendingTakeback;
        /**
         * Cloud-first (docs/relay-cloud-first.md): the plugin committed it in the cloud-first model; {@code origin} is what
         * committed it ({@code start}, {@code return}, {@code away}, {@code hide}); {@code seed}: a start that wants this
         * device's cookies of the site.
         */
        public boolean cloudFirst;
        public String origin;
        public String returnWait;
        public String returnSnapshot;

        public boolean confirmsReturn(String key, String wait, String snapshot) {
            if (state != RouteState.CLOUD) return false;
            if ((wait != null || snapshot != null) && (!"return".equals(origin) || !java.util.Objects.equals(wait, returnWait)
                    || snapshot == null || !snapshot.equals(returnSnapshot))) return false;
            return hasTask(key);
        }

        public boolean hasTask(String key) {
            for (RouteTask task : tasks) if (key.equals(task.key())) return true;
            return false;
        }
        public boolean seed;

        public static Route decode(JsonObject o) {
            Route r = new Route();
            if (o == null) return r;
            r.site = CloudJson.str(o, "site", "").toLowerCase(java.util.Locale.ROOT);
            r.state = RouteState.of(CloudJson.str(o, "state", "phone"));
            r.device = CloudJson.str(o, "device", "");
            r.epoch = CloudJson.num(o, "epoch", 0);
            r.since = CloudJson.optNum(o, "since");
            r.hideAt = CloudJson.optNum(o, "hide_at");
            r.tier = CloudJson.optStr(o, "tier");
            for (JsonElement e : CloudJson.arr(o, "tasks")) {
                if (e != null && e.isJsonObject()) r.tasks.add(RouteTask.decode(e.getAsJsonObject()));
            }
            r.refused = CloudJson.optStr(o, "refused");
            r.reason = CloudJson.optStr(o, "reason");
            r.failed = CloudJson.optStr(o, "failed");
            r.pendingTakeback = CloudJson.bool(o, "pending_takeback", false);
            r.cloudFirst = CloudJson.bool(o, "cloud_first", false);
            r.origin = CloudJson.optStr(o, "origin");
            r.returnWait = CloudJson.optStr(o, "return_wait");
            r.returnSnapshot = CloudJson.optStr(o, "return_snapshot");
            r.seed = CloudJson.bool(o, "seed", false);
            return r;
        }

        /**
         * The site would not continue in the cloud (relay-cloud-wire.md, "What a device reads on a route"): a change to
         * phone with {@code failed: refused}. {@code cloud_full} and {@code cloud_restarted} are transient.
         */
        public boolean siteRefusedCloud() {
            return state == RouteState.PHONE && "refused".equals(failed);
        }

        /** The route as JSON (the device's own memory of sites away: tasks without hand-over state). */
        public JsonObject encode() {
            JsonObject o = new JsonObject();
            o.addProperty("site", site);
            o.addProperty("state", state.wire());
            o.addProperty("device", device);
            o.addProperty("epoch", epoch);
            if (returnWait != null) o.addProperty("return_wait", returnWait);
            if (returnSnapshot != null) o.addProperty("return_snapshot", returnSnapshot);
            if (since != null) o.addProperty("since", since);
            if (tier != null) o.addProperty("tier", tier);
            if (cloudFirst) o.addProperty("cloud_first", true);
            if (origin != null) o.addProperty("origin", origin);
            JsonArray ts = new JsonArray();
            for (RouteTask t : tasks) {
                JsonObject j = new JsonObject();
                j.addProperty("bot", t.bot);
                j.addProperty("bot_name", t.botName);
                j.addProperty("task", t.task);
                if (t.title != null) j.addProperty("title", t.title);
                j.addProperty("channel", t.channel);
                if (t.url != null) j.addProperty("url", t.url);
                if (t.handover != null) {
                    JsonObject h = new JsonObject();
                    h.addProperty("id", t.handover.id);
                    if (t.handover.message != null) h.addProperty("message", t.handover.message);
                    if (t.handover.doneUrl != null) h.addProperty("done_url", t.handover.doneUrl);
                    j.add("handover", h);
                }
                ts.add(j);
            }
            o.add("tasks", ts);
            return o;
        }

        /** The phone of {@code deviceId} holds the site (the same as no route). */
        public boolean heldBy(String deviceId) {
            return state == RouteState.PHONE && (device.isEmpty() || device.equals(deviceId));
        }

        /** The cloud holds the site, or is taking it over. */
        public boolean inCloud() {
            return state == RouteState.MOVING || state == RouteState.CLOUD;
        }

        /** Cloud-first: a start, a return or an away commit is the cloud's from the commit: the phone never un-fences it. */
        public boolean committedToCloud() {
            return state == RouteState.COMMITTED && cloudFirst && ("start".equals(origin) || "return".equals(origin) || "away".equals(origin));
        }

        /** The task list shows its tasks as remote ones: in the cloud, or committed to it (cloud-first, review #15). */
        public boolean showsRemote() {
            return inCloud() || committedToCloud();
        }
    }

    /** {@code {"routes": [...]}} ({@code GET /v2/cloud/routes}, the commit's and unfence's answers). */
    public static boolean validRoutes(String body) {
        try {
            JsonObject obj = CloudJson.parseObject(body);
            if (obj == null || !obj.has("routes") || !obj.get("routes").isJsonArray()) return false;
            for (JsonElement el : obj.getAsJsonArray("routes")) {
                if (!el.isJsonObject()) return false;
                JsonObject item = el.getAsJsonObject();
                JsonElement epoch = item.get("epoch");
                if (!item.has("site") || !item.get("site").isJsonPrimitive() || !item.getAsJsonPrimitive("site").isString()
                        || CloudJson.str(item, "site", "").trim().isEmpty() || epoch == null || !epoch.isJsonPrimitive()
                        || !epoch.getAsJsonPrimitive().isNumber() || epoch.getAsBigDecimal().longValueExact() < 0) return false;
                String state = CloudJson.str(item, "state", "");
                if (!"phone".equals(state) && !"committed".equals(state) && !"moving".equals(state) && !"cloud".equals(state)) return false;
            }
            return true;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    public static List<Route> decodeRoutes(String body) {
        List<Route> out = new ArrayList<Route>();
        for (JsonElement e : CloudJson.arr(CloudJson.parseObject(body), "routes")) {
            if (e != null && e.isJsonObject()) out.add(Route.decode(e.getAsJsonObject()));
        }
        return out;
    }

    /** {@code GET /v2/cloud/routes}'s {@code ask_next} (plugin 0.16.0): bots the person stopped in the last day. */
    public static List<String> decodeAskNext(String body) {
        return CloudJson.strings(CloudJson.arr(CloudJson.parseObject(body), "ask_next"));
    }

    /**
     * A claim's 409 {@code routed_elsewhere} (plugin 0.16.0): the command's site is held elsewhere; the plugin publishes
     * it again with the same id when the route comes back, and the device must accept it then.
     */
    public static final String ROUTED_ELSEWHERE = "routed_elsewhere";

    /** {@code {"route": {…}}} (the cloud_route event's data and the bring-back's 202); null without one. */
    public static Route decodeRouteEnvelope(JsonObject data) {
        JsonObject route = CloudJson.obj(data, "route");
        if (route == null && data != null && data.has("route") && data.get("route").isJsonPrimitive()) {
            // A Mattermost WebSocket event may carry nested JSON as a string.
            route = CloudJson.parseObject(data.get("route").getAsString());
        }
        return route != null ? Route.decode(route) : null;
    }

    // MARK: Hide and open

    /**
     * What a committed task's bot may run without asking, as the phone decided it (relay-cloud-wire.md, the commit):
     * {@code trusted} (Always Allow, the bot still holds a page, not stopped or ask-next) or the {@code origins} the
     * person allowed it. The cloud runs {@code eval} only within it and answers anything else {@code needs_person}.
     */
    public static final class EvalGrant {
        public final boolean trusted;
        public final List<String> origins;

        public EvalGrant(boolean trusted, List<String> origins) {
            this.trusted = trusted;
            this.origins = origins != null ? new ArrayList<String>(origins) : new ArrayList<String>();
        }

        public JsonObject encode() {
            JsonObject o = new JsonObject();
            o.addProperty("trusted", trusted);
            o.add("origins", CloudJson.array(origins));
            return o;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof EvalGrant)) return false;
            EvalGrant g = (EvalGrant) other;
            return trusted == g.trusted && origins.equals(g.origins);
        }

        @Override
        public int hashCode() {
            return (trusted ? 1 : 0) * 31 + origins.hashCode();
        }
    }

    public static final class CommitTask {
        public final String bot;
        public final String task;
        public final String title;
        public final String url;
        /** The task's eval grant; null: none sent (the cloud asks). */
        public final EvalGrant eval;
        /** Cloud-first: what the person did before an immediate commit, for the agent's first cloud result (null: none). */
        public final String note;

        public CommitTask(String bot, String task, String title, String url) {
            this(bot, task, title, url, null);
        }

        public CommitTask(String bot, String task, String title, String url, EvalGrant eval) {
            this(bot, task, title, url, eval, null);
        }

        public CommitTask(String bot, String task, String title, String url, EvalGrant eval, String note) {
            this.note = note != null && !note.trim().isEmpty() ? (note.length() > 500 ? note.substring(0, 500) : note) : null;
            this.bot = bot;
            this.task = task;
            this.title = title != null ? title : "";
            this.url = url != null ? url : "";
            this.eval = eval;
        }
    }

    /** A command still running at the commit: {@code executing} or {@code delivering}. */
    public static final class Interrupted {
        public final String id;
        public final String phase;

        public Interrupted(String id, String phase) {
            this.id = id;
            this.phase = phase;
        }
    }

    /** {@code POST /v2/cloud/commit}. {@code sites}: site → its tasks, in order. */
    public static JsonObject commitRequest(String deviceId, long hideAt, Map<String, List<CommitTask>> sites,
                                           List<Interrupted> interrupted, List<String> released) {
        return commitRequest(deviceId, hideAt, sites, interrupted, released, null);
    }

    /** As above, with {@link #ALLOWED_BOTS_FIELD} (null: left out). */
    public static JsonObject commitRequest(String deviceId, long hideAt, Map<String, List<CommitTask>> sites,
                                           List<Interrupted> interrupted, List<String> released, List<String> allowedBots) {
        return commitRequest(deviceId, hideAt, sites, interrupted, released, allowedBots, null);
    }

    /** As above, with {@link #CONTINUE_TASKS_FIELD} (null: left out). */
    public static JsonObject commitRequest(String deviceId, long hideAt, Map<String, List<CommitTask>> sites,
                                           List<Interrupted> interrupted, List<String> released, List<String> allowedBots,
                                           List<String> continueTasks) {
        return commitRequest(deviceId, hideAt, sites, interrupted, released, allowedBots, continueTasks, false, null);
    }

    /**
     * As above; {@code immediate} (cloud-first): the person's part is over and the pages return now (no 10 s wait);
     * {@code report}: the device's page report (null: left out).
     */
    public static JsonObject commitRequest(String deviceId, long hideAt, Map<String, List<CommitTask>> sites,
                                           List<Interrupted> interrupted, List<String> released, List<String> allowedBots,
                                           List<String> continueTasks, boolean immediate, PageReport report) {
        JsonObject o = new JsonObject();
        o.addProperty("device_id", deviceId);
        o.addProperty("hide_at", hideAt);
        JsonArray s = new JsonArray();
        for (Map.Entry<String, List<CommitTask>> e : sites.entrySet()) {
            JsonObject site = new JsonObject();
            site.addProperty("site", e.getKey());
            JsonArray tasks = new JsonArray();
            for (CommitTask t : e.getValue()) {
                JsonObject task = new JsonObject();
                task.addProperty("bot", t.bot);
                task.addProperty("task", t.task);
                task.addProperty("title", t.title);
                task.addProperty("url", t.url);
                if (t.eval != null) task.add("eval", t.eval.encode());
                if (t.note != null) task.addProperty("note", t.note);
                tasks.add(task);
            }
            site.add("tasks", tasks);
            s.add(site);
        }
        o.add("sites", s);
        JsonArray i = new JsonArray();
        if (interrupted != null) {
            for (Interrupted x : interrupted) {
                JsonObject item = new JsonObject();
                item.addProperty("id", x.id);
                item.addProperty("phase", x.phase);
                i.add(item);
            }
        }
        o.add("interrupted", i);
        o.add("released", CloudJson.array(released != null ? released : new ArrayList<String>()));
        if (allowedBots != null) o.add(ALLOWED_BOTS_FIELD, CloudJson.array(allowedBots));
        if (continueTasks != null) o.add(CONTINUE_TASKS_FIELD, CloudJson.array(continueTasks));
        if (immediate) o.addProperty("immediate", true);
        if (report != null) report.addTo(o);
        return o;
    }

    /** {@code POST /v2/cloud/adopted}: this device takes back a {@code pending_takeback} site (409: another did). */
    public static final String ADOPTED = "v2/cloud/adopted";

    public static JsonObject adoptedRequest(String deviceId, String site, long epoch) {
        JsonObject o = new JsonObject();
        o.addProperty("device_id", deviceId);
        o.addProperty("site", site);
        o.addProperty("epoch", epoch);
        return o;
    }

    public static JsonObject unfenceRequest(String deviceId, List<String> sites) {
        JsonObject o = new JsonObject();
        o.addProperty("device_id", deviceId);
        o.add("sites", CloudJson.array(sites));
        return o;
    }

    /** {@code reason}: {@code person}, {@code handover}, {@code task_end} or {@code idle}. */
    public static JsonObject bringBackRequest(String deviceId, String site, String reason) {
        JsonObject o = new JsonObject();
        o.addProperty("device_id", deviceId);
        o.addProperty("site", site);
        o.addProperty("reason", reason);
        return o;
    }

    public static JsonObject stopRequest(String bot, String task) {
        JsonObject o = new JsonObject();
        o.addProperty("bot", bot);
        o.addProperty("task", task);
        return o;
    }

    // MARK: Device ↔ service socket

    public static String hello(String deviceId) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "hello");
        o.addProperty("device_id", deviceId);
        return CloudJson.canonical(o);
    }

    /** {@code state}: {@code active}, {@code inactive} or {@code background}. */
    public static String heartbeat(String state) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "hb");
        o.addProperty("state", state);
        return CloudJson.canonical(o);
    }

    /** {@code page}: {@code <bot>/<task>}; {@code base} null for a full sync. */
    public static String sync(String site, String page, int seq, Integer base, boolean full, JsonObject delta) {
        JsonObject o = new JsonObject();
        o.addProperty("t", "sync");
        o.addProperty("site", site);
        o.addProperty("page", page);
        o.addProperty("seq", seq);
        if (base != null) o.addProperty("base", base);
        else o.add("base", JsonNull.INSTANCE);
        o.addProperty("full", full);
        o.add("d", delta);
        return CloudJson.canonical(o);
    }

    /** One complete sync split into bounded WebSocket messages. The next
     * offset moves only on an acknowledgement for this exact attempt. */
    public static final class Upload {
        public static final int CHUNK = 512 * 1024;
        public static final int MAX_BYTES = 32 * 1024 * 1024;
        /** What a page's stores may take of it: the rest is for cookies and the form. */
        private static final int STORAGE_BYTES = 30 * 1024 * 1024;
        /** The service takes 40 MiB for all the tabs of one return. */
        private static final int BATCH_STORAGE_BYTES = 38 * 1024 * 1024;

        /** The bytes the stores of each of {@code tabs} tabs may take: Cache Storage fills what the others leave. */
        public static int storageRoom(int tabs) {
            return Math.min(STORAGE_BYTES, BATCH_STORAGE_BYTES / Math.max(1, tabs));
        }

        private final byte[] data;
        public final String site, page, token;
        public final int seq;
        private int offset;

        public interface Encoder {
            String encode(byte[] bytes, int start, int length);
        }

        public Upload(String site, String page, int seq, String token, byte[] data) {
            this.site = site;
            this.page = page;
            this.seq = seq;
            this.token = token;
            this.data = data;
        }

        public int size() { return data.length; }
        public int received() { return offset; }
        public boolean last() { return offset + CHUNK >= data.length; }

        public String frame(Encoder encoder) {
            JsonObject o = new JsonObject();
            o.addProperty("t", "sync_part");
            o.addProperty("site", site);
            o.addProperty("page", page);
            o.addProperty("seq", seq);
            o.addProperty("return_snapshot", token);
            o.addProperty("offset", offset);
            o.addProperty("total", data.length);
            o.addProperty("chunk", encoder.encode(data, offset, Math.min(CHUNK, data.length - offset)));
            return o.toString();
        }

        public boolean acknowledge(Incoming m) {
            if (last() || !"synced_part".equals(m.t) || !site.equals(m.site) || !page.equals(m.page)
                    || m.seq == null || m.seq != seq || !token.equals(m.returnSnapshot)
                    || m.received == null || m.received != offset + CHUNK) return false;
            offset += CHUNK;
            return true;
        }
    }

    /** What the service sends: synced_part, synced, need_full or over_budget. */
    public static final class Incoming {
        public String t = "";
        public String site;
        public String page;
        public Integer seq;
        public Long received;
        public String returnSnapshot;
        public String detail;

        public static Incoming decode(String text) {
            JsonElement e = CloudJson.parse(text);
            if (e == null || !e.isJsonObject()) return null;
            JsonObject o = e.getAsJsonObject();
            Incoming m = new Incoming();
            m.t = CloudJson.str(o, "t", "");
            m.site = CloudJson.optStr(o, "site");
            m.page = CloudJson.optStr(o, "page");
            Long seq = CloudJson.optNum(o, "seq");
            m.seq = seq != null ? (int) (long) seq : null;
            m.received = CloudJson.optNum(o, "received");
            m.returnSnapshot = CloudJson.optStr(o, "return_snapshot");
            JsonElement d = o.get("detail");
            if (d != null && !d.isJsonNull()) m.detail = d.isJsonPrimitive() ? d.getAsString() : CloudJson.canonical(d);
            return m;
        }
    }

    // MARK: Mailbox

    /** {@code GET {service_url}/v1/mailbox/{site}}: the final state bundle (the prototype's export). */
    public static final class Mailbox {
        public static final class Page {
            public String bot = "";
            public String task = "";
            public String url;
            public JsonElement pageState;
            public JsonObject sessionStorage;
            /** The task ended in the cloud (the bot closed it): its state comes back, its page is not reopened. */
            public boolean ended;
        }

        public String site = "";
        public long epoch;
        public String url;
        public List<Page> pages = new ArrayList<Page>();
        /** Encoded cookies (the wire's cookie objects). */
        public List<JsonObject> cookies = new ArrayList<JsonObject>();
        public List<JsonObject> deleted = new ArrayList<JsonObject>();
        /** origin → {@code {localStorage, sessionStorage, indexedDB, cacheStorage, …}}. */
        public Map<String, JsonObject> origins = new LinkedHashMap<String, JsonObject>();
        public List<String> hosts = new ArrayList<String>();
        /** The jar generation of this give-back (cloud-first: the seed says which one this device applied). */
        public long gen;
        /**
         * Other registrable domains the cloud's page was on (an identity provider, a payment page): their cookies are in
         * the bundle too and pass the import filter (docs/relay-cloud-first.md, review #11).
         */
        public List<String> extraSites = new ArrayList<String>();

        public static Mailbox decode(String body) {
            JsonObject o = CloudJson.parseObject(body);
            Mailbox m = new Mailbox();
            m.site = CloudJson.str(o, "site", "");
            m.epoch = CloudJson.num(o, "epoch", 0);
            m.url = CloudJson.optStr(o, "url");
            for (JsonElement e : CloudJson.arr(o, "pages")) {
                if (e == null || !e.isJsonObject()) continue;
                JsonObject p = e.getAsJsonObject();
                Page page = new Page();
                page.bot = CloudJson.str(p, "bot", "");
                page.task = CloudJson.str(p, "task", "");
                page.url = CloudJson.optStr(p, "url");
                page.pageState = p.get("pageState");
                page.sessionStorage = CloudJson.obj(p, "sessionStorage");
                page.ended = CloudJson.bool(p, "ended", false);
                m.pages.add(page);
            }
            for (JsonElement e : CloudJson.arr(o, "cookies")) if (e != null && e.isJsonObject()) m.cookies.add(e.getAsJsonObject());
            for (JsonElement e : CloudJson.arr(o, "deleted")) if (e != null && e.isJsonObject()) m.deleted.add(e.getAsJsonObject());
            JsonObject origins = CloudJson.obj(o, "origins");
            if (origins != null) {
                for (Map.Entry<String, JsonElement> e : origins.entrySet()) {
                    if (e.getValue() != null && e.getValue().isJsonObject()) m.origins.put(e.getKey(), e.getValue().getAsJsonObject());
                }
            }
            m.hosts = CloudJson.strings(CloudJson.arr(o, "hosts"));
            m.gen = CloudJson.num(o, "gen", 0);
            for (String x : CloudJson.strings(CloudJson.arr(o, "extra_sites"))) {
                // A public suffix (the service's rough site rule can name github.io) would let every site's cookies in.
                String site = x != null ? x.trim().toLowerCase(java.util.Locale.ROOT) : "";
                if (!site.isEmpty() && !CloudSite.isPublicSuffix(site)) m.extraSites.add(site);
            }
            return m;
        }

        /** The import filter's sites for this bundle: the route's and the extra ones. */
        public List<String> filterSites(String site) {
            List<String> out = new ArrayList<String>();
            if (site != null && !site.isEmpty()) out.add(site);
            for (String x : extraSites) if (!out.contains(x)) out.add(x);
            return out;
        }

        /** The entry of one task's page, if the cloud had one. */
        public Page page(String bot, String task) {
            for (Page p : pages) if (p.bot.equals(bot) && p.task.equals(task)) return p;
            return null;
        }
    }

    public static String mailboxPath(String site) {
        return "v1/mailbox/" + enc(site);
    }

    public static String mailboxAckPath(String site) {
        return "v1/mailbox/" + enc(site) + "/ack";
    }

    public static JsonObject mailboxAck(long epoch) {
        JsonObject o = new JsonObject();
        o.addProperty("epoch", epoch);
        return o;
    }

    public static String framePath(String site, String bot, String task) {
        return "v1/frames/" + enc(site) + "/" + enc(bot) + "/" + enc(task);
    }

    /** The ticket's HTTP header to the service. */
    public static final String TICKET_HEADER = "X-Relay-Cloud-Ticket";
}
