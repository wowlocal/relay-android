package org.telegram.relay.agent;

import android.text.TextUtils;

import androidx.recyclerview.widget.RecyclerView;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.relaychat.agent.control.AgentChats;
import org.relaychat.agent.control.AgentControl;
import org.relaychat.agent.control.Interruption;
import org.relaychat.agent.control.RelayRoute;
import org.relaychat.agent.control.SettingsCatalog;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.UserObject;
import org.telegram.relay.RelayConfig;
import org.telegram.relay.bridge.RelayHooks;
import org.telegram.relay.bridge.RelayPermalinks;
import org.telegram.relay.ui.RelayLinkOpener;
import org.telegram.relay.ui.RelayLinks;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.INavigationLayout;
import org.telegram.ui.CacheControlActivity;
import org.telegram.ui.ChatActivity;
import org.telegram.ui.Components.UniversalAdapter;
import org.telegram.ui.DataSettingsActivity;
import org.telegram.ui.DialogsActivity;
import org.telegram.ui.FiltersSetupActivity;
import org.telegram.ui.LanguageSelectActivity;
import org.telegram.ui.LaunchActivity;
import org.telegram.ui.LiteModeSettingsActivity;
import org.telegram.ui.MainTabsActivity;
import org.telegram.ui.NotificationsSettingsActivity;
import org.telegram.ui.PasscodeActivity;
import org.telegram.ui.ProfileActivity;
import org.telegram.ui.SessionsActivity;
import org.telegram.ui.SettingsActivity;
import org.telegram.ui.ThemeActivity;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Agent control's navigation and screen on Android (docs/relay-agent-control.md, "(b) Navigation", "(e)"; iOS
 * {@code RelayAgentNavigation.swift}): one executor for the agent's {@code ui_navigate} and {@code relay://go} links
 * (pushed on the current stack, as Telegram's deep links), the «never yank» state, what {@code ui_screen} reports,
 * the settings pages with a row flashing.
 */
public final class RelayAgentNavigation {
    private RelayAgentNavigation() {
    }

    static final String TAG = "RelayAgentControl";

    // MARK: - The stacks

    static INavigationLayout mainLayout() {
        return LaunchActivity.instance != null ? LaunchActivity.instance.getActionBarLayout() : null;
    }

    /** The top of the main stack (not a sheet). */
    static BaseFragment mainTop() {
        INavigationLayout layout = mainLayout();
        return layout != null ? layout.getLastFragment() : null;
    }

    static MainTabsActivity mainTabs() {
        INavigationLayout layout = mainLayout();
        if (layout == null) return null;
        for (BaseFragment f : layout.getFragmentStack()) {
            if (f instanceof MainTabsActivity) return (MainTabsActivity) f;
        }
        return null;
    }

    /** What the person sees on the main stack: the tab's page under MainTabsActivity, else the top fragment. */
    static BaseFragment visible(BaseFragment top) {
        if (top instanceof MainTabsActivity) {
            BaseFragment page = ((MainTabsActivity) top).getCurrentVisibleFragment();
            return page != null ? page : top;
        }
        return top;
    }

    /** Closes what is pushed over the tab bar (a tab switch shows the tab, as iOS's openChats pops to the root). */
    static MainTabsActivity popToTabs() {
        INavigationLayout layout = mainLayout();
        MainTabsActivity tabs = mainTabs();
        if (layout == null || tabs == null) return tabs;
        List<BaseFragment> stack = new ArrayList<BaseFragment>(layout.getFragmentStack());
        int at = stack.indexOf(tabs);
        for (int i = stack.size() - 2; i > at; i--) layout.removeFragmentFromStack(stack.get(i));
        if (stack.size() - 1 > at) stack.get(stack.size() - 1).finishFragment();
        return tabs;
    }

    /** Pushes on the current main stack (the agent's sheet steps aside first). */
    static boolean push(BaseFragment fragment) {
        RelayAgentSheet.minimizeIfInFront();
        BaseFragment top = mainTop();
        if (top == null) return false;
        return top.presentFragment(fragment);
    }

    // MARK: - Settings pages

    /** A settings page's screen, or null for the Settings tab itself or an unknown page. */
    static BaseFragment pageFragment(String page) {
        switch (page) {
            case "notifications": return new NotificationsSettingsActivity();
            case "appearance":
            case "text_size": return new ThemeActivity(ThemeActivity.THEME_TYPE_BASIC);
            case "auto_night": return new ThemeActivity(ThemeActivity.THEME_TYPE_NIGHT);
            case "data": return new DataSettingsActivity();
            case "storage": return new CacheControlActivity();
            case "power": return new LiteModeSettingsActivity();
            case "language": return new LanguageSelectActivity();
            case "passcode": return PasscodeActivity.determineOpenFragment();
            case "folders": return new FiltersSetupActivity();
            case "devices": return new SessionsActivity(0);
            case "cloud_browser": return new org.telegram.relay.ui.RelayCloudBrowserActivity();
            case "agent_progress": return new org.telegram.relay.ui.RelayAgentProgressActivity();
            case "agent": return new org.telegram.relay.ui.RelayAgentSettingsActivity();
            case "agent_model": return agentModelPage(org.telegram.messenger.UserConfig.selectedAccount);
            case "status": return new org.telegram.relay.ui.RelayStatusActivity();
            case "custom_status": return new org.telegram.relay.ui.RelayCustomStatusActivity();
            case "saved_posts": return org.telegram.relay.ui.RelayPostListActivity.saved();
            case "about": return new org.telegram.relay.ui.RelayAboutActivity();
            case "edit_profile": return ProfileActivity.of(org.telegram.messenger.UserConfig.getInstance(org.telegram.messenger.UserConfig.selectedAccount).getClientUserId());
            default: return null;
        }
    }

    /** The chosen agent's «Модель агента» page, as its row on the Агент page opens it; null without an agent. */
    public static BaseFragment agentModelPage(int account) {
        org.relaychat.agent.control.AgentChats.Chat bot = RelayAgentSheet.agentBot(account);
        return bot != null ? new org.telegram.relay.ui.RelayAgentModelActivity(bot, null) : null;
    }

    /** «Модель агента» from Settings search: the chats are read off the main thread; without an agent, the Агент page. */
    public static void openAgentModel(final BaseFragment from) {
        final int account = from.getCurrentAccount();
        new Thread(() -> {
            RelayAgentSheet.agentBot(account); // fills the chats' cache agentModelPage reads
            RelayMain.post(() -> {
                BaseFragment page = agentModelPage(account);
                from.presentFragment(page != null ? page : new org.telegram.relay.ui.RelayAgentSettingsActivity());
            });
        }, "relay-agent-model").start();
    }

    /** The page id of a screen this file knows (ui_screen), or null. */
    static String pageOf(BaseFragment f) {
        if (f instanceof NotificationsSettingsActivity) return "notifications";
        if (f instanceof ThemeActivity) return ((ThemeActivity) f).relayIsNightPage() ? "auto_night" : "appearance";
        if (f instanceof DataSettingsActivity) return "data";
        if (f instanceof CacheControlActivity) return "storage";
        if (f instanceof LiteModeSettingsActivity) return "power";
        if (f instanceof LanguageSelectActivity) return "language";
        if (f instanceof PasscodeActivity) return "passcode";
        if (f instanceof FiltersSetupActivity) return "folders";
        if (f instanceof SessionsActivity) return "devices";
        if (f instanceof org.telegram.relay.ui.RelayCloudBrowserActivity) return "cloud_browser";
        if (f instanceof org.telegram.relay.ui.RelayAgentProgressActivity) return "agent_progress";
        if (f instanceof org.telegram.relay.ui.RelayAgentSettingsActivity) return "agent";
        if (f instanceof org.telegram.relay.ui.RelayAgentModelActivity) return "agent_model";
        if (f instanceof org.telegram.relay.ui.RelayStatusActivity) return "status";
        if (f instanceof org.telegram.relay.ui.RelayCustomStatusActivity) return "custom_status";
        if (f instanceof org.telegram.relay.ui.RelayPostListActivity) return "saved_posts";
        if (f instanceof org.telegram.relay.ui.RelayAboutActivity) return "about";
        if (f instanceof SettingsActivity) return "settings";
        return null;
    }

    /** The row a flashed page shows (ui_screen's {@code row}). */
    private static final java.util.WeakHashMap<BaseFragment, String> flashedRows = new java.util.WeakHashMap<BaseFragment, String>();

    /**
     * Opens a settings page on the current stack with {@code setting}'s row in view and flashing (Telegram's search hit
     * highlight). Main thread. True when something opened.
     */
    static boolean openPage(String page, SettingsCatalog.Setting setting) {
        if ("settings".equals(page) || page == null) {
            RelayAgentSheet.minimizeIfInFront();
            MainTabsActivity tabs = popToTabs();
            return tabs != null && tabs.relaySelectTab("settings");
        }
        final BaseFragment fragment = pageFragment(page);
        if (fragment == null || !push(fragment)) return false;
        final String row = setting != null ? setting.row : "";
        if (setting != null) flashedRows.put(fragment, setting.id);
        if (!TextUtils.isEmpty(row)) {
            AndroidUtilities.runOnUIThread(new Runnable() {
                @Override
                public void run() {
                    INavigationLayout layout = fragment.getParentLayout();
                    if (layout != null && layout.getLastFragment() == fragment) {
                        if (fragment instanceof org.telegram.relay.ui.RelayAgentSettingsActivity) {
                            // A UItem screen: its rows are not fields (the otter's row, docs/relay-otter.md).
                            ((org.telegram.relay.ui.RelayAgentSettingsActivity) fragment).highlightRow(setting.id);
                        } else {
                            AndroidUtilities.scrollToFragmentRow(layout, row);
                        }
                    }
                }
            }, 450);
        }
        return true;
    }

    /** The setting's page with its row flashing (destructive rows: the person's tap brings Telegram's confirm). */
    static void openSetting(SettingsCatalog.Setting setting) {
        if (setting.perChat) {
            return;
        }
        openPage(setting.page, setting);
    }

    /** Every settings screen on the stacks shows its storage again (an agent change while it is open, AC-SET-F10). */
    static void refreshOpenSettings() {
        List<BaseFragment> all = new ArrayList<BaseFragment>();
        INavigationLayout layout = mainLayout();
        if (layout != null) all.addAll(layout.getFragmentStack());
        MainTabsActivity tabs = mainTabs();
        if (tabs != null && tabs.getCurrentVisibleFragment() != null) all.add(tabs.getCurrentVisibleFragment());
        for (BaseFragment f : all) {
            if (pageOf(f) == null) continue;
            try {
                Field field = findField(f.getClass(), "listView");
                if (field == null) continue;
                field.setAccessible(true);
                Object list = field.get(f);
                if (list instanceof RecyclerView && ((RecyclerView) list).getAdapter() != null) {
                    RecyclerView.Adapter<?> adapter = ((RecyclerView) list).getAdapter();
                    if (adapter instanceof UniversalAdapter) {
                        ((UniversalAdapter) adapter).update(true);
                    } else {
                        adapter.notifyDataSetChanged();
                    }
                }
            } catch (Throwable t) {
                RelayConfig.log(TAG, "refresh " + f.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }
    }

    private static Field findField(Class<?> c, String name) {
        for (Class<?> k = c; k != null && k != Object.class; k = k.getSuperclass()) {
            try {
                return k.getDeclaredField(name);
            } catch (NoSuchFieldException ignore) {
            }
        }
        return null;
    }

    // MARK: - What is on screen (ui_screen)

    /** One screen as ui_screen describes it, with what needs the bridge (post ids) filled in off the main thread. */
    static final class Described {
        final JsonObject json = new JsonObject();
        long dialogId;
        int threadRoot;
    }

    static Described describe(int account, BaseFragment f, String lang) {
        Described d = new Described();
        JsonObject o = d.json;
        if (f instanceof ChatActivity) {
            ChatActivity chat = (ChatActivity) f;
            long did = chat.getDialogId();
            d.dialogId = did;
            o.addProperty("kind", "chat");
            o.addProperty("title", chatTitle(account, did));
            long thread = chat.getThreadId();
            if (chat.getThreadMessage() != null || (chat.isTopic && chat.getTopicId() != 0)) {
                o.addProperty("kind", "thread");
                d.threadRoot = (int) (chat.isTopic ? chat.getTopicId() : thread);
            }
            CharSequence text = chat.getChatActivityEnterView() != null ? chat.getChatActivityEnterView().getFieldText() : null;
            o.addProperty("draft", !TextUtils.isEmpty(text));
            return d;
        }
        if (f instanceof DialogsActivity) {
            o.addProperty("kind", "chats");
            return d;
        }
        if (f instanceof ProfileActivity) {
            ProfileActivity p = (ProfileActivity) f;
            long did = p.getDialogId();
            if (did == org.telegram.messenger.UserConfig.getInstance(account).getClientUserId()) {
                o.addProperty("kind", "settings");
                o.addProperty("page", "edit_profile");
            } else {
                o.addProperty("kind", "profile");
                o.addProperty("title", chatTitle(account, did));
                d.dialogId = did;
            }
            return d;
        }
        if (f instanceof RelayAppScreen) {
            o.addProperty("kind", "app");
            o.addProperty("app", ((RelayAppScreen) f).appId);
            return d;
        }
        if (f instanceof org.telegram.relay.nav.RelayActivityTab) {
            o.addProperty("kind", "activity");
            return d;
        }
        if (f instanceof RelayAppsTab) {
            o.addProperty("kind", "apps");
            return d;
        }
        String page = pageOf(f);
        if (page != null) {
            o.addProperty("kind", "settings");
            o.addProperty("page", page);
            String row = flashedRows.get(f);
            if (row != null) o.addProperty("row", row);
            SettingsCatalog.Page p = SettingsCatalog.page(page);
            o.addProperty("title", p != null ? p.title(lang) : f.getClass().getSimpleName());
            return d;
        }
        o.addProperty("kind", "other");
        o.addProperty("title", f != null ? f.getClass().getSimpleName() : "");
        return d;
    }

    static String chatTitle(int account, long did) {
        MessagesController mc = MessagesController.getInstance(account);
        if (did > 0) {
            TLRPC.User u = mc.getUser(did);
            return u != null ? UserObject.getUserName(u) : "";
        }
        TLRPC.Chat c = mc.getChat(-did);
        return c != null ? c.title : "";
    }

    /** The bridge's half (off the main thread): the channel and the thread's root post. */
    static void fill(int account, Described d) {
        if (d.dialogId == 0) return;
        String channel = RelayHooks.channelIdOfDialog(account, d.dialogId);
        if (channel != null) d.json.addProperty("channel", channel);
        if (d.threadRoot > 0) {
            String post = RelayHooks.postIdOfMessage(account, d.dialogId, d.threadRoot);
            if (post != null) d.json.addProperty("post", post);
        }
    }

    /** {@code ui_screen}: {@code {screen, tab, typing, in_call, lang, under?}}. Off the main thread. */
    static JsonObject screen(final int account, final String lang, final Interruption interruption) {
        final Described[] parts = RelayMain.call(new Callable<Described[]>() {
            @Override
            public Described[] call() {
                BaseFragment top = mainTop();
                Described under = describe(account, visible(top), lang);
                if (RelayAgentSheet.isInFront()) {
                    Described sheet = describe(account, RelayAgentSheet.chat(), lang);
                    sheet.json.addProperty("kind", "agent_sheet");
                    return new Described[]{sheet, under};
                }
                return new Described[]{under};
            }
        }, null);
        JsonObject out = new JsonObject();
        if (parts == null) return out;
        for (Described d : parts) fill(account, d);
        out.add("screen", parts[0].json);
        if (parts.length > 1) out.add("under", parts[1].json);
        MainTabsActivity tabs = RelayMain.call(new Callable<MainTabsActivity>() {
            @Override
            public MainTabsActivity call() {
                return mainTabs();
            }
        }, null);
        String tab = tabs != null ? RelayMain.call(new Callable<String>() {
            @Override
            public String call() {
                return tabs.relayPageName();
            }
        }, "-") : "-";
        out.addProperty("tab", tab);
        out.addProperty("typing", interruption.typingRecently(null, System.currentTimeMillis()));
        out.addProperty("in_call", inCall());
        out.addProperty("lang", lang);
        return out;
    }

    static boolean inCall() {
        return org.telegram.messenger.voip.VoIPService.getSharedInstance() != null;
    }

    // MARK: - Never yank

    /** The composer on top, sampled once a second while the control host lives (text changes are typing). */
    static void sample(Interruption interruption) {
        BaseFragment top = RelayAgentSheet.isInFront() ? RelayAgentSheet.chat() : visible(mainTop());
        if (top instanceof ChatActivity) {
            ChatActivity chat = (ChatActivity) top;
            CharSequence text = chat.getChatActivityEnterView() != null ? chat.getChatActivityEnterView().getFieldText() : null;
            interruption.sample(chat.getDialogId(), text != null ? text.toString() : "", System.currentTimeMillis());
        } else {
            interruption.sample(null, "", System.currentTimeMillis());
        }
    }

    /** What is in front now (main thread). */
    static Interruption.State state(int account) {
        Interruption.State s = new Interruption.State();
        s.inCall = inCall();
        BaseFragment top = mainTop();
        BaseFragment visible = visible(top);
        s.agentSheetInFront = RelayAgentSheet.isInFront();
        ChatActivity chat = s.agentSheetInFront ? RelayAgentSheet.chat() : visible instanceof ChatActivity ? (ChatActivity) visible : null;
        if (chat != null) {
            s.topChat = chat.getDialogId();
            s.recording = chat.getChatActivityEnterView() != null && chat.getChatActivityEnterView().isRecordingAudioVideo();
        }
        org.telegram.ui.PhotoViewer viewer = org.telegram.ui.PhotoViewer.hasInstance() ? org.telegram.ui.PhotoViewer.getInstance() : null;
        s.media = viewer != null && viewer.isVisible();
        boolean sheets = LaunchActivity.instance != null && !LaunchActivity.instance.sheetFragmentsStack.isEmpty() && !s.agentSheetInFront;
        s.modal = sheets || (top != null && top.getVisibleDialog() != null && !s.agentSheetInFront)
                || org.telegram.relay.hub.RelayHub.panelShown(account) || RelayAppsDrawer.current() != null;
        return s;
    }

    // MARK: - Routes

    interface Wait<T> {
        void start(Done<T> done);
    }

    interface Done<T> {
        void done(T value, String error);
    }

    /** Waits for a bridge answer that comes on the UI thread (RelayPermalinks). */
    static <T> Object[] await(final Wait<T> job, long ms) {
        final Object[] out = {null, "timeout"};
        final CountDownLatch latch = new CountDownLatch(1);
        AndroidUtilities.runOnUIThread(new Runnable() {
            @Override
            public void run() {
                job.start(new Done<T>() {
                    @Override
                    public void done(T value, String error) {
                        out[0] = value;
                        out[1] = error;
                        latch.countDown();
                    }
                });
            }
        });
        try {
            latch.await(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return out;
    }

    static String linkError(Object[] answer) {
        RelayPermalinks.Destination d = (RelayPermalinks.Destination) answer[0];
        if (d == null) return answer[1] instanceof String && "offline".equals(answer[1]) ? "offline" : "not_found";
        if (d.kind == RelayPermalinks.Destination.Kind.ERROR) return d.error != null ? d.error : "not_found";
        return null;
    }

    static AgentControl.Target destination(final RelayLinks.Link link, final Object[] answer, String title) {
        String error = linkError(answer);
        if (error != null) return AgentControl.Target.failed(error, null);
        final RelayPermalinks.Destination d = (RelayPermalinks.Destination) answer[0];
        return AgentControl.Target.ready(title, new AgentControl.Opener() {
            @Override
            public boolean open() {
                RelayAgentSheet.minimizeIfInFront();
                RelayLinkOpener.showDestination(link, d, null);
                return false;
            }
        });
    }

    static Object[] resolvePost(final int account, final String post, final boolean thread) {
        return await(new Wait<RelayPermalinks.Destination>() {
            @Override
            public void start(final Done<RelayPermalinks.Destination> done) {
                RelayPermalinks.resolvePost(account, post, thread, (d, error) -> done.done(d, error));
            }
        }, 15_000);
    }

    static Object[] resolveLink(final int account, final RelayLinks.Link link) {
        return await(new Wait<RelayPermalinks.Destination>() {
            @Override
            public void start(final Done<RelayPermalinks.Destination> done) {
                RelayPermalinks.resolve(account, link, (d, error) -> done.done(d, error));
            }
        }, 15_000);
    }

    /** Resolves a route (blocking, off the main thread); nothing moves until its opener runs. */
    static AgentControl.Target resolve(final int account, RelayRoute route, List<AgentChats.Chat> chats, String lang) {
        final boolean ru = "ru".equals(lang);
        switch (route.to) {
            case CHATS:
                return AgentControl.Target.ready(ru ? "Чаты" : "Chats", tab("chats"));
            case APPS:
                return AgentControl.Target.ready(ru ? "Приложения" : "Apps", new AgentControl.Opener() {
                    @Override
                    public boolean open() {
                        RelayAgentSheet.minimizeIfInFront();
                        MainTabsActivity tabs = popToTabs();
                        if (tabs == null) return false;
                        tabs.relayShowApps();
                        return true;
                    }
                });
            case CHAT: {
                String reference = route.get("channel") != null ? route.get("channel")
                        : route.get("user") != null ? (route.get("user").startsWith("@") ? route.get("user") : "@" + route.get("user"))
                        : route.get("query") != null ? route.get("query") : "";
                List<AgentChats.Chat> found = AgentChats.match(chats, reference);
                if (found.size() > 1) {
                    JsonObject extra = new JsonObject();
                    extra.add("candidates", candidates(found));
                    return AgentControl.Target.failed("ambiguous", extra);
                }
                if (found.size() == 1) {
                    final AgentChats.Chat c = found.get(0);
                    return AgentControl.Target.ready(c.title, new AgentControl.Opener() {
                        @Override
                        public boolean open() {
                            return push(ChatActivity.of(c.dialogId));
                        }
                    });
                }
                if (reference.startsWith("@") || reference.startsWith("~")) {
                    RelayLinks.Link link = RelayLinks.link(account, reference.startsWith("@") ? RelayLinks.Route.DIRECT_MESSAGE : RelayLinks.Route.CHANNEL,
                            route.get("team"), reference.substring(1));
                    return destination(link, resolveLink(account, link), reference);
                }
                return AgentControl.Target.failed("not_found", null);
            }
            case THREAD:
            case MESSAGE: {
                String post = route.get("post");
                if (post != null) {
                    boolean thread = route.to == RelayRoute.Destination.THREAD;
                    RelayLinks.Link link = RelayLinks.link(account, thread ? RelayLinks.Route.THREAD : RelayLinks.Route.POST, null, post);
                    return destination(link, resolvePost(account, post, thread),
                            thread ? (ru ? "тред" : "the thread") : (ru ? "сообщение" : "the message"));
                }
                // A thread by words: the server's search; one clear result opens, several come back as candidates.
                String query = route.get("query");
                List<RelayHooks.FoundPost> posts = RelayHooks.agentSearchPosts(account, query, 6);
                if (posts.isEmpty()) return AgentControl.Target.failed("not_found", null);
                JsonArray candidates = new JsonArray();
                for (RelayHooks.FoundPost p : posts) {
                    if (candidates.size() >= 5) break;
                    JsonObject o = new JsonObject();
                    o.addProperty("post", p.postId);
                    o.addProperty("text", p.text.length() > 120 ? p.text.substring(0, 120) : p.text);
                    o.addProperty("channel", p.channelId);
                    for (AgentChats.Chat c : chats) if (c.channelId.equals(p.channelId)) o.addProperty("chat", c.title);
                    candidates.add(o);
                }
                RelayHooks.FoundPost only = posts.size() == 1 ? posts.get(0) : null;
                if (only != null && SettingsCatalog.fold(only.text).contains(SettingsCatalog.fold(query))) {
                    RelayLinks.Link link = RelayLinks.link(account, RelayLinks.Route.POST, null, only.postId);
                    Object[] answer = resolvePost(account, only.postId, false);
                    if (linkError(answer) == null) {
                        return destination(link, answer, only.text.length() > 40 ? only.text.substring(0, 40) : only.text);
                    }
                }
                JsonObject extra = new JsonObject();
                extra.add("candidates", candidates);
                return AgentControl.Target.failed("ambiguous", extra);
            }
            case PROFILE: {
                String user = route.get("user");
                long did = 0;
                for (AgentChats.Chat c : AgentChats.match(chats, user.startsWith("@") ? user : "@" + user)) {
                    if (c.dialogId > 0) did = c.dialogId;
                }
                if (did == 0) did = RelayHooks.agentUserDialogId(account, user);
                if (did == 0) return AgentControl.Target.failed("not_found", null);
                final long target = did;
                String title = RelayMain.call(new Callable<String>() {
                    @Override
                    public String call() {
                        return chatTitle(account, target);
                    }
                }, user);
                return AgentControl.Target.ready(TextUtils.isEmpty(title) ? user : title, new AgentControl.Opener() {
                    @Override
                    public boolean open() {
                        return push(ProfileActivity.of(target));
                    }
                });
            }
            case SETTINGS: {
                SettingsCatalog.Setting setting = route.get("setting") != null ? SettingsCatalog.setting(route.get("setting")) : null;
                if (route.get("setting") != null && setting == null) {
                    JsonObject extra = new JsonObject();
                    extra.addProperty("detail", "no setting " + route.get("setting"));
                    return AgentControl.Target.failed("not_found", extra);
                }
                final String pageId = route.get("page") != null ? route.get("page") : setting != null && !setting.perChat ? setting.page : "settings";
                SettingsCatalog.Page page = SettingsCatalog.page(pageId);
                if (page == null) {
                    JsonObject extra = new JsonObject();
                    extra.addProperty("detail", "no settings page " + pageId);
                    return AgentControl.Target.failed("not_found", extra);
                }
                final SettingsCatalog.Setting row = setting != null && pageId.equals(setting.page) ? setting : null;
                return AgentControl.Target.ready(page.title(lang), new AgentControl.Opener() {
                    @Override
                    public boolean open() {
                        openPage(pageId, row);
                        return "settings".equals(pageId);
                    }
                });
            }
            case HUB:
                return AgentControl.Target.ready(ru ? "Хаб" : "Hub", new AgentControl.Opener() {
                    @Override
                    public boolean open() {
                        RelayAgentSheet.minimizeIfInFront();
                        BaseFragment top = mainTop();
                        if (top != null) org.telegram.relay.hub.RelayHub.show(top, "agent");
                        return false;
                    }
                });
            case APP: {
                final String app = route.get("app");
                return AgentControl.Target.ready(app, new AgentControl.Opener() {
                    @Override
                    public boolean open() {
                        RelayAgentSheet.minimizeIfInFront();
                        BaseFragment top = mainTop();
                        if (top != null) RelayAppsLauncher.openApp(top, app, null);
                        return false;
                    }
                });
            }
            case BROWSER: {
                final String url = route.get("url");
                return AgentControl.Target.ready(url, new AgentControl.Opener() {
                    @Override
                    public boolean open() {
                        RelayAgentSheet.minimizeIfInFront();
                        if (LaunchActivity.instance != null) {
                            org.telegram.messenger.browser.Browser.openInTelegramBrowser(LaunchActivity.instance, url, null);
                        }
                        return false;
                    }
                });
            }
            case SEARCH: {
                final String query = route.get("query");
                return AgentControl.Target.ready(query, new AgentControl.Opener() {
                    @Override
                    public boolean open() {
                        RelayAgentSheet.minimizeIfInFront();
                        MainTabsActivity tabs = popToTabs();
                        if (tabs == null) return false;
                        tabs.relaySelectTab("chats");
                        final DialogsActivity dialogs = tabs.getDialogsActivity();
                        if (dialogs != null) {
                            AndroidUtilities.runOnUIThread(new Runnable() {
                                @Override
                                public void run() {
                                    dialogs.search(query, true);
                                }
                            }, 250);
                        }
                        return true;
                    }
                });
            }
            case FOLDER: {
                final String reference = route.get("folder");
                Object[] folder = RelayMain.call(new Callable<Object[]>() {
                    @Override
                    public Object[] call() {
                        for (MessagesController.DialogFilter f : MessagesController.getInstance(account).getDialogFilters()) {
                            String name = f.name != null ? f.name : "";
                            if (String.valueOf(f.id).equals(reference) || SettingsCatalog.fold(name).equals(SettingsCatalog.fold(reference))) {
                                return new Object[]{f.id, name};
                            }
                        }
                        return null;
                    }
                }, null);
                if (folder == null) return AgentControl.Target.failed("not_found", null);
                final int fid = (Integer) folder[0];
                return AgentControl.Target.ready((String) folder[1], new AgentControl.Opener() {
                    @Override
                    public boolean open() {
                        RelayAgentSheet.minimizeIfInFront();
                        MainTabsActivity tabs = popToTabs();
                        if (tabs == null) return false;
                        tabs.relaySelectTab("chats");
                        DialogsActivity dialogs = tabs.getDialogsActivity();
                        if (dialogs != null) dialogs.scrollToFolder(fid);
                        return true;
                    }
                });
            }
            case AGENT:
                return AgentControl.Target.ready(ru ? "Агент" : "Agent", new AgentControl.Opener() {
                    @Override
                    public boolean open() {
                        RelayAgentSheet.open(account, null);
                        return false;
                    }
                });
            default:
                return AgentControl.Target.failed("bad_route", null);
        }
    }

    private static AgentControl.Opener tab(final String name) {
        return new AgentControl.Opener() {
            @Override
            public boolean open() {
                RelayAgentSheet.minimizeIfInFront();
                MainTabsActivity tabs = popToTabs();
                return tabs != null && tabs.relaySelectTab(name);
            }
        };
    }

    static JsonArray candidates(List<AgentChats.Chat> found) {
        JsonArray a = new JsonArray();
        for (int i = 0; i < found.size() && i < 5; i++) {
            AgentChats.Chat c = found.get(i);
            JsonObject o = new JsonObject();
            o.addProperty("title", c.title);
            o.addProperty("channel", c.channelId);
            o.addProperty("handle", c.handle);
            a.add(o);
        }
        return a;
    }

    // MARK: - relay://go

    /** {@code relay://go?…}: the route opened as a tap opens it (the person tapped, so nothing is «busy»). */
    static void installLinks() {
        RelayLinks.setGoHandler(new RelayLinks.GoHandler() {
            @Override
            public boolean open(String url) {
                final RelayRoute.Parsed parsed = RelayRoute.parseUrl(url);
                if (parsed == null) return false;
                if (!parsed.ok()) {
                    RelayConfig.log(TAG, "bad relay://go link: " + parsed.error);
                    return true;
                }
                final int account = org.telegram.messenger.UserConfig.selectedAccount;
                final RelayAgentControlHost host = RelayAgentControlHost.of(account);
                if (host == null) return true;
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        final AgentControl.Target target = host.resolve(parsed.route);
                        if (target != null && target.opener != null) {
                            RelayMain.post(new Runnable() {
                                @Override
                                public void run() {
                                    target.opener.open();
                                }
                            });
                        } else {
                            RelayConfig.log(TAG, "relay://go " + parsed.route + ": " + (target != null ? target.error : "not_found"));
                        }
                    }
                }, "relay-go").start();
                return true;
            }
        });
    }

    /** The dialog the person asked from (the bot DM of the command). Off the main thread. */
    static Long originDialog(int account, String channelId) {
        if (TextUtils.isEmpty(channelId)) return null;
        long did = RelayHooks.dialogIdOfChannel(account, channelId);
        return did != 0 ? did : null;
    }
}
