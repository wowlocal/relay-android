package org.relaychat.agent;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.relaychat.agent.page.PageFrozenException;
import org.relaychat.agent.page.PageRuntime;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.session.AgentSession;
import org.relaychat.agent.session.Clock;
import org.relaychat.agent.store.KeyValueStore;
import org.relaychat.agent.wire.AgentCommand;
import org.relaychat.agent.wire.AgentResult;
import org.relaychat.agent.wire.PluginTransport;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Fake host pieces for the session tests: a page, the screens, the UI, a flaky transport. */
final class Fakes {
    private Fakes() {
    }

    /** A page that answers Gepetto's calls with a fixed shop page. */
    static final class Runtime implements PageRuntime {
        volatile String url = "https://shop.example/";
        volatile long callDelayMs;
        volatile boolean freezeNext;
        volatile boolean frozen;
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
        final AtomicInteger changes = new AtomicInteger();

        @Override
        public JsonElement call(String function, JsonElement... args) throws PageFrozenException {
            calls.add(function);
            if (frozen) throw new PageFrozenException("frozen");
            if (freezeNext) {
                frozen = true;
                throw new PageFrozenException("frozen");
            }
            if (callDelayMs > 0) {
                try {
                    Thread.sleep(callDelayMs);
                } catch (InterruptedException ignore) {
                }
            }
            switch (function) {
                case "snapshot":
                    return JsonParser.parseString("{\"url\":\"" + url + "\",\"title\":\"Shop\",\"elements\":[{\"index\":0,\"ref\":\"a-1\",\"kind\":\"button\",\"tag\":\"button\",\"text\":\"Buy\",\"box\":{\"x\":1,\"y\":2,\"w\":30,\"h\":20}}],"
                            + "\"scroll\":{\"y\":0,\"viewport\":800,\"total\":800},\"text\":\"Welcome\",\"readyState\":\"complete\",\"mutations\":1}");
                case "isSettled":
                    return JsonParser.parseString("true");
                case "blockers":
                case "sideways":
                    return new JsonArray();
                case "changes":
                    return JsonParser.parseString(String.valueOf(changes.get()));
                case "tapInfo":
                    return JsonParser.parseString("{\"ok\":true,\"x\":10,\"y\":10,\"onScreen\":false}");
                case "click":
                    changes.incrementAndGet();
                    return JsonParser.parseString("{\"ok\":true,\"text\":\"Buy\",\"handled\":\"click\"}");
                default:
                    return JsonParser.parseString("{\"ok\":true}");
            }
        }

        @Override
        public JsonElement evalAsync(String functionBody, long timeoutMs) {
            return JsonNull.INSTANCE;
        }

        @Override public boolean isFrozen() { return frozen; }
        @Override public String url() { return url; }
        @Override public String title() { return "Shop"; }
        @Override public boolean isLoading() { return false; }
        @Override public void load(String u) { url = u; }
        @Override public boolean canGoBack() { return false; }
        @Override public boolean canGoForward() { return false; }
        @Override public void goBack() { }
        @Override public void goForward() { }
        @Override public void reload() { }
        @Override public byte[] screenshotJpeg(int maxWidth, int quality) { return new byte[]{1, 2, 3}; }
        @Override public boolean nativeTap(double x, double y, double l, double t, double w) { return false; }
        @Override public boolean nativeKey(String key) { return false; }
        @Override public String[] console() { return null; }
        @Override public void setActing(boolean acting) { }
        @Override public boolean isOnScreen() { return false; }
    }

    static final class Page implements AgentHost.BrowserPage {
        final Runtime runtime = new Runtime();
        volatile boolean alive = true;
        volatile int closed;

        @Override public PageRuntime runtime() { return alive ? runtime : null; }
        @Override public String appId() { return null; }
        @Override public String appBotUserId() { return null; }
        @Override public boolean isAlive() { return alive; }
        @Override public void close(boolean frozen) { alive = false; closed++; }
    }

    static final class Screens implements AgentHost.Screens {
        volatile Page page;
        final AtomicInteger opened = new AtomicInteger();

        @Override public AgentHost.BrowserPage topPage() { Page p = page; return p != null && p.alive ? p : null; }

        @Override
        public AgentHost.BrowserPage openBrowser(String url) {
            opened.incrementAndGet();
            Page p = new Page();
            p.runtime.url = url;
            page = p;
            return p;
        }

        @Override public boolean isMinimized(AgentHost.BrowserPage page) { return false; }
        @Override public void maximize(AgentHost.BrowserPage page) { }
        @Override public String pendingHttpAuth(AgentHost.BrowserPage page) { return null; }
        @Override public AgentResult pageText(AgentCommand command) { return null; }
        @Override public void driving(AgentHost.BrowserPage page, boolean driving) { }
        @Override public String hosting(AgentHost.BrowserPage page) { return page == null ? "none" : "activity"; }
    }

    /** answer: what the person taps (null: never answers). */
    static final class Ui implements AgentHost.Ui {
        volatile AgentHost.ConsentAnswer answer = AgentHost.ConsentAnswer.ALLOW;
        final AtomicInteger asked = new AtomicInteger();
        volatile String lastBar = "";

        @Override
        public AgentHost.ConsentPrompt askConsent(String botName, String detail, final AgentHost.ConsentListener listener) {
            asked.incrementAndGet();
            final AgentHost.ConsentPrompt prompt = new AgentHost.ConsentPrompt() {
                boolean done;

                @Override
                public synchronized void answer(AgentHost.ConsentAnswer a) {
                    if (!done) {
                        done = true;
                        listener.onAnswer(a);
                    }
                }

                @Override
                public String debugText() {
                    return "Let " + botName + " use your browser?";
                }
            };
            final AgentHost.ConsentAnswer a = answer;
            if (a != null) {
                new Thread(new java.lang.Runnable() {
                    @Override
                    public void run() {
                        prompt.answer(a);
                    }
                }).start();
            }
            return prompt;
        }

        @Override public void showBar(AgentHost.BrowserPage page, AgentHost.BarState state, AgentHost.BarActions actions) { lastBar = state.text(); }
        @Override public void removeBar() { lastBar = ""; }
    }

    static final class App implements AgentHost.AppState {
        volatile boolean foreground = true;
        volatile boolean selected = true;

        @Override public boolean isForeground() { return foreground; }
        @Override public boolean isSelectedAccount() { return selected; }
    }

    /** Drops the next {@code failures} requests matching {@code match} (no answer), or answers them {@code status}. */
    static final class Flaky implements PluginTransport {
        final PluginTransport inner;
        volatile String match = "";
        final AtomicInteger failures = new AtomicInteger();
        volatile int status;
        volatile long delayMs;
        final List<byte[]> bodies = Collections.synchronizedList(new ArrayList<byte[]>());

        Flaky(PluginTransport inner) {
            this.inner = inner;
        }

        @Override
        public Response request(String method, String path, byte[] body, int timeoutMs) {
            if (path.contains(match)) {
                if (body != null) bodies.add(body);
                if (delayMs > 0) {
                    try {
                        Thread.sleep(delayMs);
                    } catch (InterruptedException ignore) {
                    }
                }
                if (failures.getAndDecrement() > 0) {
                    return status == 0 ? null : new Response(status, "{}".getBytes());
                }
            }
            return inner.request(method, path, body, timeoutMs);
        }
    }

    static AgentSession.Timing fastTiming() {
        AgentSession.Timing t = new AgentSession.Timing();
        t.ackWindowMs = 1_500;
        t.ackFirstDelayMs = 50;
        t.ackMaxDelayMs = 200;
        t.resultFirstDelayMs = 50;
        t.resultMaxDelayMs = 200;
        t.handoverFirstDelayMs = 50;
        t.handoverMaxDelayMs = 200;
        t.handoverEndForMs = 2_000;
        t.personCheckMs = 100;
        t.appReportDelayMs = 50;
        t.openWaitMs = 1_000;
        return t;
    }

    /** One device: a session over the plugin with its own stores. */
    static final class Device {
        final String name;
        final Screens screens = new Screens();
        final Ui ui = new Ui();
        final App app = new App();
        final KeyValueStore accountKv;
        final KeyValueStore appKv;
        final Flaky transport;
        AgentSession session;

        Device(String name, FakePlugin plugin, KeyValueStore accountKv, KeyValueStore appKv) {
            this.name = name;
            this.accountKv = accountKv;
            this.appKv = appKv;
            this.transport = new Flaky(null);
            final PluginTransport[] holder = new PluginTransport[1];
            this.session = new AgentSession(new PluginTransport() {
                @Override
                public Response request(String method, String path, byte[] body, int timeoutMs) {
                    return holder[0].request(method, path, body, timeoutMs);
                }
            }, screens, ui, app, accountKv, appKv, Clock.SYSTEM, fastTiming(), null, name);
            final FakePlugin p = plugin;
            final AgentSession s = session;
            holder[0] = new FlakyOver(transport, p.transport(s.deviceId()));
            plugin.subscribe(session);
            session.start();
        }

        Device(String name, FakePlugin plugin) {
            this(name, plugin, new KeyValueStore.Memory(), new KeyValueStore.Memory());
        }

        Page openPage() {
            Page p = new Page();
            screens.page = p;
            return p;
        }
    }

    /** The device's flaky rules over the plugin's per-device transport. */
    static final class FlakyOver implements PluginTransport {
        final Flaky rules;
        final PluginTransport plugin;

        FlakyOver(Flaky rules, PluginTransport plugin) {
            this.rules = rules;
            this.plugin = plugin;
        }

        @Override
        public Response request(String method, String path, byte[] body, int timeoutMs) {
            if (!rules.match.isEmpty() && path.contains(rules.match)) {
                if (body != null) rules.bodies.add(body);
                if (rules.delayMs > 0) {
                    try {
                        Thread.sleep(rules.delayMs);
                    } catch (InterruptedException ignore) {
                    }
                }
                if (rules.failures.getAndDecrement() > 0) {
                    return rules.status == 0 ? null : new Response(rules.status, "{}".getBytes());
                }
            }
            return plugin.request(method, path, body, timeoutMs);
        }
    }

    interface Condition {
        boolean holds();
    }

    static boolean await(Condition c, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (c.holds()) return true;
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                return false;
            }
        }
        return c.holds();
    }

    static JsonObject args(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }
}
