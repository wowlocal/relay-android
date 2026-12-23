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
        volatile JsonObject snapshotOptions;
        /** Every snapshot's options, in order. */
        final List<JsonObject> snapshotCalls = Collections.synchronizedList(new ArrayList<JsonObject>());
        /** What pageMark answers (null: no answer, as a page without the extras). */
        volatile String mark;
        /** What loadState answers, in order (the last one stays). */
        final List<String> loadStates = Collections.synchronizedList(new ArrayList<String>());
        /** The page loads until this time of {@link #clock} (-1: never loading). */
        volatile long loadingUntilMs = -1;
        volatile Clock clock;
        volatile java.lang.Runnable onLoad;
        /** What settleLeft answers next, in order (then 0: settled). */
        final List<Integer> settleLeft = Collections.synchronizedList(new ArrayList<Integer>());
        final AtomicInteger changes = new AtomicInteger();
        /** Runs when the page is clicked (a popup's Continue that closes its window). */
        volatile java.lang.Runnable onClick;
        volatile java.lang.Runnable onPrepareTap;
        /** What tapInfo answers (the element's box, onScreen, picker, activation). */
        volatile String tapInfo = "{\"ok\":true,\"x\":10,\"y\":10,\"onScreen\":false}";
        /** An agent's offscreen page; staged (headless) or watched; on screen for native input. */
        volatile boolean agentPage, headless, onScreen;
        final AtomicInteger nativeTaps = new AtomicInteger();

        @Override
        public JsonElement call(String function, JsonElement... args) throws PageFrozenException {
            calls.add(function);
            if (gone && !function.equals("click")) return com.google.gson.JsonNull.INSTANCE;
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
                    snapshotOptions = args[0].getAsJsonObject();
                    snapshotCalls.add(snapshotOptions);
                    JsonObject snapshot = JsonParser.parseString("{\"url\":\"" + url + "\",\"title\":\"Shop\",\"elements\":[{\"index\":0,\"ref\":\"a-1\",\"kind\":\"button\",\"tag\":\"button\",\"text\":\"Buy\",\"box\":{\"x\":1,\"y\":2,\"w\":30,\"h\":20}}],"
                            + "\"scroll\":{\"y\":0,\"viewport\":800,\"total\":800},\"text\":\"Welcome\",\"readyState\":\"complete\",\"mutations\":1}").getAsJsonObject();
                    if (mark != null) snapshot.addProperty("mark", mark);
                    if (snapshotOptions.has("structured")) {
                        snapshot.add("blockers", new JsonArray());
                        snapshot.add("sideways", new JsonArray());
                        snapshot.getAsJsonArray("elements").get(0).getAsJsonObject().add("context",
                                JsonParser.parseString("{\"title\":\"Oat milk\",\"text\":\"Oat milk $5\"}"));
                    }
                    return snapshot;
                case "isSettled":
                    return JsonParser.parseString("true");
                case "pageMark":
                    return mark == null ? com.google.gson.JsonNull.INSTANCE : new com.google.gson.JsonPrimitive(mark);
                case "loadState": {
                    String state = loadStates.isEmpty() ? null : (loadStates.size() > 1 ? loadStates.remove(0) : loadStates.get(0));
                    return state == null ? com.google.gson.JsonNull.INSTANCE : JsonParser.parseString(state);
                }
                case "settleLeft":
                    return JsonParser.parseString(String.valueOf(settleLeft.isEmpty() ? 0 : settleLeft.remove(0)));
                case "blockers":
                case "sideways":
                    return new JsonArray();
                case "changes":
                    return JsonParser.parseString(String.valueOf(changes.get()));
                case "relaySpotlight":
                    // v2 1.4: the page found the field and drew the spotlight.
                    return JsonParser.parseString("true");
                case "prepareTap":
                    if (onPrepareTap != null) onPrepareTap.run();
                    return JsonParser.parseString(tapInfo);
                case "tapInfo":
                    return JsonParser.parseString(tapInfo);
                case "click":
                    changes.incrementAndGet();
                    if (onClick != null) onClick.run();
                    return JsonParser.parseString("{\"ok\":true,\"text\":\"Buy\",\"handled\":\"click\"}");
                default:
                    return JsonParser.parseString("{\"ok\":true}");
            }
        }

        /** What evalAsync answers next (the test plays the page); the sources it got. */
        final java.util.concurrent.LinkedBlockingQueue<Object> evalAnswers = new java.util.concurrent.LinkedBlockingQueue<Object>();
        final List<String> evalSources = Collections.synchronizedList(new ArrayList<String>());
        final List<String> evalGuards = Collections.synchronizedList(new ArrayList<String>());
        /** After the next eval, the page is at this address (it moved by itself). */
        volatile String moveTo;

        @Override
        public JsonElement evalAsync(String functionBody, long timeoutMs, String expectedOrigin) throws PageFrozenException {
            evalSources.add(functionBody);
            evalGuards.add(expectedOrigin);
            Object next = evalAnswers.poll();
            if (moveTo != null) {
                url = moveTo;
                moveTo = null;
            }
            if (next instanceof PageFrozenException) {
                frozen = true;
                throw (PageFrozenException) next;
            }
            if (next instanceof String) {
                return JsonParser.parseString((String) next);
            }
            return JsonParser.parseString("{\"ok\":true,\"value\":{\"ok\":true,\"type\":\"string\",\"json\":\"\\\"Shop\\\"\",\"stringified\":false,\"truncatedAt\":0,\"console\":[\"log: hi\"],\"dropped\":0,\"ms\":3}}");
        }

        @Override
        public JsonElement evalAsync(String functionBody, long timeoutMs) throws PageFrozenException {
            return evalAsync(functionBody, timeoutMs, null);
        }

        @Override public boolean isFrozen() { return frozen; }
        @Override public String url() { return url; }
        @Override public String title() { return "Shop"; }
        @Override public boolean isLoading() { return loadingUntilMs >= 0 && (clock == null || clock.elapsedMs() < loadingUntilMs); }
        @Override public void load(String u) { url = u; if (onLoad != null) onLoad.run(); }
        @Override public boolean canGoBack() { return false; }
        @Override public boolean canGoForward() { return false; }
        @Override public void goBack() { }
        @Override public void goForward() { }
        @Override public void reload() { }
        @Override public byte[] screenshotJpeg(int maxWidth, int quality) { return new byte[]{1, 2, 3}; }
        @Override public boolean nativeTap(double x, double y, double l, double t, double w) { if (!onScreen) return false; nativeTaps.incrementAndGet(); return true; }
        @Override public boolean isAgentPage() { return agentPage; }
        @Override public boolean isHeadless() { return headless; }
        @Override public boolean nativeKey(String key) { return false; }
        /** A bot app's console (null: a website, nothing captured). */
        volatile String[] consoleLines;

        @Override public String[] console() { return consoleLines; }
        /** setActing calls in order (true while a command acts, false after). */
        final List<Boolean> acting = Collections.synchronizedList(new ArrayList<Boolean>());

        @Override public void setActing(boolean acting) { this.acting.add(acting); }
        @Override public boolean isOnScreen() { return onScreen; }
        /** The page closed itself (a popup's window.close()). */
        volatile boolean gone;

        @Override public boolean isGone() { return gone; }
    }

    static class Page implements AgentHost.BrowserPage {
        final Runtime runtime = new Runtime();
        volatile boolean alive = true;
        volatile boolean minimized;
        volatile int closed;
        /** The task key whose agent page this is (parallel tasks). */
        volatile String task = "";

        @Override public PageRuntime runtime() { return alive ? runtime : null; }
        @Override public String appId() { return null; }
        @Override public String appBotUserId() { return null; }
        @Override public boolean isAlive() { return alive; }
        /** Whether the last close said the page is frozen (the host decides the terminate, in front only). */
        volatile Boolean closedFrozen;
        volatile boolean transferred;

        @Override public void closeAfterCloudTransfer() { transferred = true; close(false); }
        @Override public void close(boolean frozen) { alive = false; closed++; closedFrozen = frozen; }
    }

    static final class Screens implements AgentHost.Screens {
        volatile Page page;
        volatile String redirectOnOpen;
        final AtomicInteger opened = new AtomicInteger();

        @Override public AgentHost.BrowserPage topPage() { Page p = page; return p != null && p.alive ? p : null; }

        @Override
        public AgentHost.BrowserPage openBrowser(String url) {
            opened.incrementAndGet();
            Page p = new Page();
            p.runtime.url = redirectOnOpen != null ? redirectOnOpen : url;
            page = p;
            return p;
        }

        final AtomicInteger maximized = new AtomicInteger();

        @Override public boolean isMinimized(AgentHost.BrowserPage page) { return ((Page) page).minimized; }
        @Override public void maximize(AgentHost.BrowserPage page) { ((Page) page).minimized = false; maximized.incrementAndGet(); }
        @Override public String pendingHttpAuth(AgentHost.BrowserPage page) { return null; }
        /** page_text's answer (null: the host keeps none). */
        volatile java.util.concurrent.Callable<AgentResult> pageText;

        @Override
        public AgentResult pageText(AgentCommand command) {
            java.util.concurrent.Callable<AgentResult> c = pageText;
            try {
                return c != null ? c.call() : null;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        @Override public void driving(AgentHost.BrowserPage page, boolean driving) { }
        @Override public String hosting(AgentHost.BrowserPage page) { return page == null ? "none" : "activity"; }

        /** rc-3 BROW-073: the person's finger is on the page (or its sheet settles); the pages asked about. */
        volatile boolean gesture;
        final List<AgentHost.BrowserPage> gestureAsked = Collections.synchronizedList(new ArrayList<AgentHost.BrowserPage>());

        @Override
        public boolean personGesture(AgentHost.BrowserPage page) {
            gestureAsked.add(page);
            return gesture;
        }

        /** popup → the page that opened it (a sign-in popup). */
        final java.util.Map<Page, Page> openers = new java.util.concurrent.ConcurrentHashMap<Page, Page>();

        @Override
        public AgentHost.BrowserPage openerOf(AgentHost.BrowserPage page) {
            Page p = openers.get(page);
            while (p != null && !p.alive) p = openers.get(p);
            return p;
        }

        // Offscreen (AGENT-OFFSCREEN §4): the account's agent page on the stage.
        volatile Page agent;
        final AtomicInteger agentOpened = new AtomicInteger();
        final List<String> agentUrls = Collections.synchronizedList(new ArrayList<String>());
        final java.util.Set<Page> agentPages = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<Page, Boolean>());
        final List<Page> released = Collections.synchronizedList(new ArrayList<Page>());
        final List<String> focus = Collections.synchronizedList(new ArrayList<String>());
        volatile String personLive;

        @Override public AgentHost.BrowserPage agentPage() { Page p = agent; return p != null && p.alive ? p : null; }

        // Parallel tasks: a page per task key.
        final java.util.Map<String, Page> taskPages = new java.util.concurrent.ConcurrentHashMap<String, Page>();
        final List<String> throttles = Collections.synchronizedList(new ArrayList<String>());
        final java.util.Set<Page> watched = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<Page, Boolean>());

        @Override public AgentHost.BrowserPage agentPage(String task) { Page p = taskPages.get(task); return p != null && p.alive ? p : null; }

        @Override
        public AgentHost.BrowserPage openAgentPage(String task, String url) {
            Page p = (Page) openAgentPage(url);
            p.task = task;
            taskPages.put(task, p);
            return p;
        }

        @Override public void throttle(AgentHost.BrowserPage page, boolean on) { throttles.add(((Page) page).task + (on ? " on" : " off")); }
        @Override public void watch(AgentHost.BrowserPage page) { watched.clear(); watched.add((Page) page); }
        @Override public void unwatch(AgentHost.BrowserPage page) { watched.remove(page); }

        @Override
        public AgentHost.BrowserPage openAgentPage(String url) {
            agentOpened.incrementAndGet();
            agentUrls.add(url);
            Page p = new Page();
            p.runtime.url = redirectOnOpen != null ? redirectOnOpen : url;
            agentPages.add(p);
            agent = p;
            return p;
        }

        @Override
        public String placement(AgentHost.BrowserPage page) {
            if (!(page instanceof Page) || !agentPages.contains(page)) return null;
            return !((Page) page).alive ? "closed" : watched.contains(page) ? "watched" : "staged";
        }

        @Override public void releaseAgentPage(AgentHost.BrowserPage page) { released.add((Page) page); ((Page) page).alive = false; ((Page) page).runtime.gone = true; }
        /** The agent page is in transit (an unwatch animation) until this time (System.currentTimeMillis). */
        volatile long transitUntil;
        final AtomicInteger transitAsked = new AtomicInteger();

        @Override
        public boolean inTransit(AgentHost.BrowserPage page) {
            transitAsked.incrementAndGet();
            return agentPages.contains(page) && System.currentTimeMillis() < transitUntil;
        }
        @Override public void personFocus(AgentHost.BrowserPage page, boolean on) { focus.add(on ? "on" : "off"); }
        @Override public String personLiveUrl() { return personLive; }
    }

    /** answer: what the person taps (null: never answers). */
    static final class Ui implements AgentHost.Ui {
        volatile AgentHost.ConsentAnswer answer = AgentHost.ConsentAnswer.ALLOW;
        final AtomicInteger asked = new AtomicInteger();
        volatile String lastBar = "";

        /** Browser v2: the language the last question was asked in; the permission question's bot and site. */
        volatile org.relaychat.agent.browserkit.AgentLanguage askedLanguage;
        volatile String askedBot;
        volatile String askedHost;

        /**
         * The permission alert as Relay shows it (docs/relay-consent-alert.md): when set, the questions go through this
         * queue (one on screen at a time) and {@link #answer} is not used; the test answers with the presenter's alert.
         */
        volatile org.relaychat.agent.session.ConsentAlerts alerts;
        volatile AlertPresenter presenter;

        /** Switches to the alert queue with a presenter on a main thread of its own. */
        AlertPresenter useAlerts() {
            presenter = new AlertPresenter();
            alerts = new org.relaychat.agent.session.ConsentAlerts(presenter.main, presenter);
            return presenter;
        }

        @Override
        public AgentHost.EvalPrompt askEval(String botName, String origin, String purpose, String code, String world,
                                            org.relaychat.agent.browserkit.AgentLanguage language, AgentHost.EvalListener listener) {
            askedLanguage = language;
            return askEval(botName, origin, purpose, code, world, listener);
        }

        @Override
        public AgentHost.ConsentPrompt askConsent(final String botName, String host, org.relaychat.agent.browserkit.AgentLanguage language, final AgentHost.ConsentListener listener) {
            askedLanguage = language;
            askedBot = botName;
            askedHost = host;
            asked.incrementAndGet();
            org.relaychat.agent.session.ConsentAlerts q = alerts;
            if (q != null) return q.ask(0, botName, host, language, listener);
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
                    return "Allow Browser Access? | " + botName + " | [Allow] [Always Allow] [Cancel]";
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

        /** The code sheet's answer (null: never answers). */
        volatile AgentHost.EvalAnswer evalAnswer = AgentHost.EvalAnswer.ONCE;
        final AtomicInteger evalAsked = new AtomicInteger();
        volatile String lastEvalSheet = "";
        volatile boolean cover;
        final AtomicInteger coverChanges = new AtomicInteger();
        volatile AgentHost.BarActions actions;

        @Override
        public AgentHost.EvalPrompt askEval(final String botName, final String origin, String purpose, String code, String world, final AgentHost.EvalListener listener) {
            evalAsked.incrementAndGet();
            lastEvalSheet = "Let " + botName + " run code on this page? | " + origin + " | The bot says: " + purpose;
            final AgentHost.EvalPrompt prompt = new AgentHost.EvalPrompt() {
                boolean done;

                @Override
                public synchronized void answer(AgentHost.EvalAnswer a) {
                    if (!done) {
                        done = true;
                        listener.onAnswer(a);
                    }
                }

                @Override
                public String debugText() {
                    return lastEvalSheet;
                }
            };
            final AgentHost.EvalAnswer a = evalAnswer;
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

        /** The page the bar was put on last (null after removeBar); the page of the last cover change. */
        volatile AgentHost.BrowserPage barPage;
        volatile AgentHost.BrowserPage coverPage;

        @Override public void showBar(AgentHost.BrowserPage page, AgentHost.BarState state, AgentHost.BarActions actions) { lastBar = state.text(); barPage = page; this.actions = actions; }

        // Offscreen O2: the pill and the request card as pushed (the cards use the sheets' fakes through the defaults).
        volatile AgentHost.Presence presence;
        final List<String> presences = Collections.synchronizedList(new ArrayList<String>());
        volatile AgentHost.PresenceActions presenceActions;
        volatile AgentHost.RequestCard card;
        volatile AgentHost.BrowserPage cardPage;
        volatile AgentHost.RequestActions requestActions;

        @Override
        public void presence(AgentHost.Presence p, AgentHost.PresenceActions actions) {
            presence = p;
            presenceActions = actions;
            presences.add(p == null ? "none" : p.state + ": " + p.text());
        }

        @Override
        public void requestCard(AgentHost.BrowserPage page, AgentHost.RequestCard c, AgentHost.RequestActions actions) {
            card = c;
            cardPage = c != null ? page : null;
            requestActions = actions;
        }

        @Override public void removeBar() { lastBar = ""; barPage = null; }
        @Override public void setCover(AgentHost.BrowserPage page, boolean up, String botName) { cover = up; coverPage = page; coverChanges.incrementAndGet(); }
    }

    /**
     * The host's alert as the tests see it: what is on screen, every text it showed, and how many closed. Its main
     * thread is a single thread, as Android's; {@code closeDelayMs} keeps a closing alert's window for that long.
     */
    static final class AlertPresenter implements org.relaychat.agent.session.ConsentAlerts.Presenter {
        final java.util.concurrent.ScheduledExecutorService main = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        volatile org.relaychat.agent.session.ConsentAlerts.Alert onScreen;
        final List<String> shownBots = Collections.synchronizedList(new ArrayList<String>());
        final List<String> texts = Collections.synchronizedList(new ArrayList<String>());
        final AtomicInteger closes = new AtomicInteger();
        /** How many alerts were on screen at once, at most. */
        final AtomicInteger maxOnScreen = new AtomicInteger();
        volatile boolean canPresent = true;
        volatile boolean tablet;
        volatile boolean cloud;
        volatile long closeDelayMs;

        @Override
        public boolean present(org.relaychat.agent.session.ConsentAlerts.Alert alert) {
            if (!canPresent) return false;
            maxOnScreen.set(Math.max(maxOnScreen.get(), onScreen == null ? 1 : 2));
            onScreen = alert;
            shownBots.add(alert.botName);
            texts.add(alert.text());
            return true;
        }

        @Override
        public void update(org.relaychat.agent.session.ConsentAlerts.Alert alert) {
            texts.add(alert.text());
        }

        @Override
        public void close(org.relaychat.agent.session.ConsentAlerts.Alert alert, Runnable closed) {
            closes.incrementAndGet();
            if (closeDelayMs <= 0) {
                if (onScreen == alert) onScreen = null;
                closed.run();
                return;
            }
            main.schedule(() -> {
                if (onScreen == alert) onScreen = null;
                closed.run();
            }, closeDelayMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        }

        @Override
        public boolean tablet() {
            return tablet;
        }

        @Override
        public boolean cloudContinues(int account, List<String> sites) {
            return cloud;
        }

        /** The person taps a button of the alert on screen (as the dialog's listener does, on main). */
        boolean tap(final AgentHost.ConsentAnswer answer) {
            final org.relaychat.agent.session.ConsentAlerts.Alert a = onScreen;
            if (a == null) return false;
            main.execute(() -> a.choose(answer));
            return true;
        }

        String lastText() {
            synchronized (texts) {
                return texts.isEmpty() ? "" : texts.get(texts.size() - 1);
            }
        }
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
            this(name, plugin, accountKv, appKv, fastTiming());
        }

        Device(String name, FakePlugin plugin, KeyValueStore accountKv, KeyValueStore appKv, AgentSession.Timing timing) {
            this(name, plugin, accountKv, appKv, timing, null);
        }

        /** With the process's keep-awake (offscreen O3), set before the session starts. */
        Device(String name, FakePlugin plugin, KeyValueStore accountKv, KeyValueStore appKv, AgentSession.Timing timing,
               org.relaychat.agent.session.KeepAwake awake) {
            this.name = name;
            this.accountKv = accountKv;
            this.appKv = appKv;
            // Offscreen is on by default since O4 (OffscreenDefaultTest). The phases 1-8 tests drive the person's browser:
            // they run the offscreen-off path (the debug switch, still supported); the offscreen tests turn it on.
            if (appKv.get("agent_offscreen") == null) appKv.put("agent_offscreen", "0");
            this.transport = new Flaky(null);
            final PluginTransport[] holder = new PluginTransport[1];
            this.session = new AgentSession(new PluginTransport() {
                @Override
                public Response request(String method, String path, byte[] body, int timeoutMs) {
                    return holder[0].request(method, path, body, timeoutMs);
                }
            }, screens, ui, app, accountKv, appKv, Clock.SYSTEM, timing, null, name);
            final FakePlugin p = plugin;
            final AgentSession s = session;
            holder[0] = new FlakyOver(transport, p.transport(s.deviceId()));
            if (awake != null) session.setKeepAwake(awake, 0);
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

        /** The page on top opens a window: a second browser over it, which is the top page now (BWVC.onCreateWindow). */
        Page openPopup() {
            Page opener = screens.page;
            Page popup = new Page();
            popup.runtime.url = "https://accounts.example/signin";
            screens.openers.put(popup, opener);
            screens.page = popup;
            session.popupOpened(popup, opener);
            return popup;
        }

        /** The popup closes (window.close(), the person): its opener is on top again. */
        void closePopup(Page popup) {
            popup.alive = false;
            screens.page = screens.openers.get(popup);
            session.popupClosed(popup);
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
