package org.telegram.relay.agent;

import android.app.Activity;
import android.content.SharedPreferences;

import org.relaychat.agent.control.AgentChats;
import org.relaychat.agent.control.AgentControl;
import org.relaychat.agent.control.SettingsCatalog;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.LiteMode;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.MessagesController;
import org.telegram.messenger.NotificationsController;
import org.telegram.messenger.SharedConfig;
import org.telegram.messenger.UserConfig;
import org.telegram.relay.bridge.RelayNotifications;
import org.telegram.relay.bridge.RelayProfile;
import org.telegram.relay.mattermost.model.CustomStatus;
import org.telegram.relay.mattermost.model.UserStatus;
import org.telegram.relay.mattermost.text.EmojiTable;
import org.telegram.tgnet.TLRPC;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.DataSettingsActivity;
import org.telegram.ui.ThemeActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Agent control's settings registry on Android (docs/relay-agent-control.md, "(a)", "(e)"; iOS
 * {@code RelaySettingsRegistry} / {@code RelaySettingsEntries}): every catalog id ({@link SettingsCatalog}) with how this
 * app reads it and changes it. A change goes through the same code the Settings row runs (the theme reveal, LiteMode,
 * the DownloadController presets, Mattermost's notify props, NotificationsController's mute), so it applies live and
 * persists exactly as a tap would. Reads and writes of app state run on the main thread; server writes run on the
 * calling (control lane) thread and wait for their answer.
 */
final class RelaySettingsRegistry {
    private final int account;
    private final Map<String, AgentControl.Entry> entries = new LinkedHashMap<String, AgentControl.Entry>();

    RelaySettingsRegistry(int account) {
        this.account = account;
        build();
    }

    AgentControl.Entry entry(String id) {
        return entries.get(id);
    }

    int size() {
        return entries.size();
    }

    // MARK: - Helpers

    /** {@code body} on the main thread (5 s at most). */
    static <T> T main(Callable<T> body, T fallback) {
        return RelayMain.call(body, fallback, 5_000);
    }

    static void main(final Runnable body) {
        RelayMain.call(new Callable<Boolean>() {
            @Override
            public Boolean call() {
                body.run();
                return true;
            }
        }, false, 5_000);
    }

    /** Waits up to {@code ms} for {@code check} (read on the main thread) to hold: a change that lands after a frame. */
    static boolean waitFor(Callable<Boolean> check, long ms) {
        long end = System.currentTimeMillis() + ms;
        while (true) {
            if (Boolean.TRUE.equals(main(check, false))) return true;
            if (System.currentTimeMillis() > end) return false;
            try {
                Thread.sleep(80);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** A server call that answers on the UI thread (RelayProfile's callbacks): the error text, or null when it worked. */
    interface Async {
        void run(Done done);
    }

    interface Done {
        void done(String error);
    }

    static String await(final Async job, long timeoutMs) {
        final String[] error = {"timeout"};
        final CountDownLatch latch = new CountDownLatch(1);
        RelayMain.post(new Runnable() {
            @Override
            public void run() {
                try {
                    job.run(new Done() {
                        @Override
                        public void done(String e) {
                            error[0] = e;
                            latch.countDown();
                        }
                    });
                } catch (Throwable t) {
                    error[0] = String.valueOf(t.getMessage());
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return error[0];
    }

    static AgentControl.Applied result(String error) {
        return error == null ? AgentControl.Applied.OK : AgentControl.Applied.failed(error.isEmpty() ? "failed" : error);
    }

    interface Read {
        Object read(AgentChats.Chat chat) throws Exception;
    }

    interface Apply {
        AgentControl.Applied apply(SettingsCatalog.Input input, AgentChats.Chat chat) throws Exception;
    }

    interface Check {
        boolean holds();
    }

    interface Blocker {
        String blockedBy();
    }

    interface Options {
        List<SettingsCatalog.Option> options();
    }

    /** One entry from closures; reads and applies run where the closures say (the main thread for app state). */
    final class E implements AgentControl.Entry {
        final SettingsCatalog.Setting setting;
        final Read read;
        final Apply apply;
        Check available;
        Blocker blocker;
        Options options;

        E(String id, Read read, Apply apply) {
            this.setting = SettingsCatalog.setting(id);
            if (setting == null) throw new IllegalArgumentException("no catalog id " + id);
            this.read = read;
            this.apply = apply;
            entries.put(id, this);
        }

        E available(Check c) {
            this.available = c;
            return this;
        }

        E blockedBy(Blocker b) {
            this.blocker = b;
            return this;
        }

        E options(Options o) {
            this.options = o;
            return this;
        }

        @Override
        public SettingsCatalog.Setting setting() {
            return setting;
        }

        @Override
        public Object read(AgentChats.Chat chat) {
            if (read == null) return null;
            try {
                return read.read(chat);
            } catch (Throwable t) {
                return null;
            }
        }

        @Override
        public AgentControl.Applied apply(SettingsCatalog.Input input, AgentChats.Chat chat) {
            if (apply == null) return AgentControl.Applied.NEEDS_PERSON;
            try {
                AgentControl.Applied applied = apply.apply(input, chat);
                if (applied != null && applied.failure == null && !applied.needsPerson) {
                    // An open settings screen shows the new value at once (they read their storage on bind).
                    RelayMain.post(new Runnable() {
                        @Override
                        public void run() {
                            RelayAgentNavigation.refreshOpenSettings();
                        }
                    });
                }
                return applied;
            } catch (Throwable t) {
                return AgentControl.Applied.failed(String.valueOf(t.getMessage()));
            }
        }

        @Override
        public List<SettingsCatalog.Option> options() {
            return options != null ? options.options() : null;
        }

        @Override
        public boolean available() {
            return available == null || available.holds();
        }

        @Override
        public String blockedBy() {
            return blocker != null ? blocker.blockedBy() : null;
        }
    }

    /** A device switch read and written on the main thread. */
    interface BoolGet {
        boolean get();
    }

    interface BoolSet {
        void set(boolean on);
    }

    private E bool(String id, final BoolGet get, final BoolSet set) {
        return new E(id, new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return main(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return get.get();
                    }
                }, null);
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, AgentChats.Chat chat) {
                Boolean done = main(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        if (get.get() != input.bool) set.set(input.bool);
                        return get.get() == input.bool;
                    }
                }, false);
                return Boolean.TRUE.equals(done) ? AgentControl.Applied.OK : AgentControl.Applied.failed("not applied");
            }
        });
    }

    private SharedPreferences notificationPrefs() {
        return MessagesController.getNotificationsSettings(account);
    }

    private E notifyPrefBool(String id, final String key) {
        return bool(id, new BoolGet() {
            @Override
            public boolean get() {
                return notificationPrefs().getBoolean(key, true);
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                // NotificationsSettingsActivity's in-app rows: the same key, committed.
                notificationPrefs().edit().putBoolean(key, on).commit();
            }
        });
    }

    private E liteFlag(String id, final int flags) {
        return bool(id, new BoolGet() {
            @Override
            public boolean get() {
                return LiteMode.isEnabledSetting(flags);
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                // LiteModeSettingsActivity's switch.
                LiteMode.toggleFlag(flags, on);
            }
        });
    }

    /** A Mattermost notify_props key (server): read from the cached user, written with a patch. */
    private E serverNotify(String id, final String key, final String trueValue, final String falseValue) {
        return new E(id, new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                String v = RelayNotifications.userNotifyProp(account, key);
                if (trueValue != null) return v == null ? null : trueValue.equals(v);
                return v;
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(SettingsCatalog.Input input, AgentChats.Chat chat) throws Exception {
                Map<String, String> change = new HashMap<String, String>();
                change.put(key, trueValue != null ? (input.bool ? trueValue : falseValue) : input.text);
                RelayNotifications.setUserNotifyProps(account, change);
                return AgentControl.Applied.OK;
            }
        });
    }

    // MARK: - Themes

    static final String[][] THEMES = {{"day_classic", "Blue"}, {"day", "Day"}, {"night", "Night"}, {"night_tinted", "Dark Blue"}, {"arctic", "Arctic Blue"}};

    static String themeValue(String key) {
        for (String[] t : THEMES) if (t[1].equals(key)) return t[0];
        return key;
    }

    static String themeKey(String value) {
        for (String[] t : THEMES) if (t[0].equals(value)) return t[1];
        return value;
    }

    /** ThemesHorizontalListCell.selectTheme: remember it as the last day/dark theme, switch with the reveal, auto-night off. */
    static void selectTheme(Theme.ThemeInfo theme) {
        SharedPreferences.Editor editor = ApplicationLoader.applicationContext.getSharedPreferences("themeconfig", Activity.MODE_PRIVATE).edit();
        editor.putString(theme.isDark() ? "lastDarkTheme" : "lastDayTheme", theme.getKey());
        editor.commit();
        if (theme != Theme.getCurrentTheme()) {
            Theme.switchThemeWithReveal(theme, false, -1, null);
        }
        org.telegram.ui.ActionBar.EmojiThemes.saveCustomTheme(theme, theme.currentAccentId);
        Theme.turnOffAutoNight((org.telegram.ui.Components.BulletinFactory) null, null);
    }

    /** The chat list's day/night switch (DialogsActivity): the last day theme and the last dark theme. */
    static Theme.ThemeInfo dayNightTarget(boolean dark) {
        SharedPreferences preferences = ApplicationLoader.applicationContext.getSharedPreferences("themeconfig", Activity.MODE_PRIVATE);
        String dayThemeName = preferences.getString("lastDayTheme", "Blue");
        if (Theme.getTheme(dayThemeName) == null || Theme.getTheme(dayThemeName).isDark()) {
            dayThemeName = "Blue";
        }
        String nightThemeName = preferences.getString("lastDarkTheme", "Dark Blue");
        if (Theme.getTheme(nightThemeName) == null || !Theme.getTheme(nightThemeName).isDark()) {
            nightThemeName = "Dark Blue";
        }
        if (dayThemeName.equals(nightThemeName)) {
            if (Theme.getActiveTheme().isDark() || dayThemeName.equals("Dark Blue") || dayThemeName.equals("Night")) {
                dayThemeName = "Blue";
            } else {
                nightThemeName = "Dark Blue";
            }
        }
        return Theme.getTheme(dark ? nightThemeName : dayThemeName);
    }

    static final int[] AUTO_NIGHT_TYPES = {Theme.AUTO_NIGHT_TYPE_SYSTEM, Theme.AUTO_NIGHT_TYPE_NONE, Theme.AUTO_NIGHT_TYPE_SCHEDULED, Theme.AUTO_NIGHT_TYPE_AUTOMATIC};
    static final String[] AUTO_NIGHT_VALUES = {"system", "off", "scheduled", "brightness"};

    // MARK: - The entries

    private void build() {
        // Appearance (Settings › Chat Settings)
        new E("appearance.theme", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return main(new Callable<String>() {
                    @Override
                    public String call() {
                        return themeValue(Theme.getActiveTheme().getKey());
                    }
                }, null);
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, AgentChats.Chat chat) {
                final String key = themeKey(input.text);
                Boolean found = main(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        Theme.ThemeInfo theme = Theme.getTheme(key);
                        if (theme == null) return false;
                        selectTheme(theme);
                        return true;
                    }
                }, false);
                if (!Boolean.TRUE.equals(found)) return AgentControl.Applied.failed("no theme " + input.text + " here");
                waitFor(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return key.equals(Theme.getActiveTheme().getKey());
                    }
                }, 2_000);
                return AgentControl.Applied.OK;
            }
        });

        new E("appearance.night_mode", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return main(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return Theme.isCurrentThemeDark();
                    }
                }, null);
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, AgentChats.Chat chat) {
                main(new Runnable() {
                    @Override
                    public void run() {
                        if (Theme.isCurrentThemeDark() == input.bool) return;
                        Theme.ThemeInfo target = dayNightTarget(input.bool);
                        if (target != null) Theme.switchThemeWithReveal(target, false, -1, null);
                    }
                });
                boolean done = waitFor(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return Theme.isCurrentThemeDark() == input.bool;
                    }
                }, 2_000);
                return done ? AgentControl.Applied.OK : AgentControl.Applied.failed("the theme did not switch");
            }
        }).blockedBy(new Blocker() {
            @Override
            public String blockedBy() {
                // Auto-night decides the theme while it is on (the switch would be undone at its next check).
                return Theme.selectedAutoNightType != Theme.AUTO_NIGHT_TYPE_NONE ? "appearance.auto_night" : null;
            }
        });

        new E("appearance.auto_night", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return main(new Callable<String>() {
                    @Override
                    public String call() {
                        for (int i = 0; i < AUTO_NIGHT_TYPES.length; i++) if (AUTO_NIGHT_TYPES[i] == Theme.selectedAutoNightType) return AUTO_NIGHT_VALUES[i];
                        return "off";
                    }
                }, null);
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, AgentChats.Chat chat) {
                main(new Runnable() {
                    @Override
                    public void run() {
                        for (int i = 0; i < AUTO_NIGHT_VALUES.length; i++) {
                            if (AUTO_NIGHT_VALUES[i].equals(input.text)) {
                                // ThemeActivity (THEME_TYPE_NIGHT)'s rows.
                                Theme.selectedAutoNightType = AUTO_NIGHT_TYPES[i];
                                Theme.saveAutoNightThemeConfig();
                                Theme.checkAutoNightThemeConditions(true);
                            }
                        }
                    }
                });
                return AgentControl.Applied.OK;
            }
        });

        new E("appearance.text_size", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return main(new Callable<Integer>() {
                    @Override
                    public Integer call() {
                        return SharedConfig.fontSize;
                    }
                }, null);
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, AgentChats.Chat chat) {
                main(new Runnable() {
                    @Override
                    public void run() {
                        ThemeActivity.applyFontSize(input.number);
                    }
                });
                return AgentControl.Applied.OK;
            }
        });

        new E("appearance.message_corners", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return main(new Callable<Integer>() {
                    @Override
                    public Integer call() {
                        return SharedConfig.bubbleRadius;
                    }
                }, null);
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, AgentChats.Chat chat) {
                main(new Runnable() {
                    @Override
                    public void run() {
                        ThemeActivity.applyBubbleRadius(input.number);
                    }
                });
                return AgentControl.Applied.OK;
            }
        });

        bool("appearance.next_media_on_tap", new BoolGet() {
            @Override
            public boolean get() {
                return SharedConfig.nextMediaTap;
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                SharedConfig.toggleNextMediaTap();
            }
        });

        bool("appearance.send_by_enter", new BoolGet() {
            @Override
            public boolean get() {
                return MessagesController.getGlobalMainSettings().getBoolean("send_by_enter", false);
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                MessagesController.getGlobalMainSettings().edit().putBoolean("send_by_enter", on).commit();
            }
        });

        // Notifications: Mattermost's own (server)
        serverNotify("notifications.push", "push", null, null);
        serverNotify("notifications.push_when", "push_status", null, null);
        serverNotify("notifications.thread_replies", "push_threads", "all", "mention");
        serverNotify("notifications.mention_first_name", "first_name", "true", "false");
        serverNotify("notifications.mention_channel", "channel", "true", "false");
        serverNotify("notifications.keywords", "mention_keys", null, null);

        // Notifications: this device
        notifyPrefBool("notifications.in_app_sounds", "EnableInAppSounds");
        notifyPrefBool("notifications.in_app_vibrate", "EnableInAppVibrate");
        notifyPrefBool("notifications.in_app_preview", "EnableInAppPreview");
        bool("notifications.all_accounts", new BoolGet() {
            @Override
            public boolean get() {
                return MessagesController.getGlobalNotificationsSettings().getBoolean("AllAccounts", true);
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                // NotificationsSettingsActivity's All Accounts row.
                MessagesController.getGlobalNotificationsSettings().edit().putBoolean("AllAccounts", on).commit();
                SharedConfig.showNotificationsForAllAccounts = on;
                for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
                    if (on || a == account) {
                        NotificationsController.getInstance(a).showNotifications();
                    } else {
                        NotificationsController.getInstance(a).hideNotifications();
                    }
                }
            }
        }).available(new Check() {
            @Override
            public boolean holds() {
                return UserConfig.getActivatedAccountsCount() > 1;
            }
        });
        bool("notifications.badge_messages", new BoolGet() {
            @Override
            public boolean get() {
                return NotificationsController.getInstance(account).showBadgeMessages;
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                NotificationsController nc = NotificationsController.getInstance(account);
                nc.showBadgeMessages = on;
                notificationPrefs().edit().putBoolean("badgeNumberMessages", on).commit();
                nc.updateBadge();
            }
        });
        bool("notifications.keep_connected", new BoolGet() {
            @Override
            public boolean get() {
                return RelayNotifications.keepConnected();
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                RelayNotifications.setKeepConnected(on);
            }
        });
        bool("notifications.bot_banners", new BoolGet() {
            @Override
            public boolean get() {
                return RelayBotBanners.showWhileBrowsing();
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                RelayBotBanners.setShowWhileBrowsing(on);
            }
        });
        new E("notifications.reset", null, null);

        // Per chat
        new E("chat.mute", new Read() {
            @Override
            public Object read(final AgentChats.Chat chat) {
                if (chat == null) return null;
                return main(new Callable<String>() {
                    @Override
                    public String call() {
                        return muteValue(chat.dialogId);
                    }
                }, null);
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, final AgentChats.Chat chat) {
                Boolean ok = main(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        return setMute(chat.dialogId, input.text);
                    }
                }, false);
                return Boolean.TRUE.equals(ok) ? AgentControl.Applied.OK : AgentControl.Applied.failed("bad_value");
            }
        });
        new E("chat.notifications", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return chat == null ? null : RelayNotifications.channelPushLevel(account, chat.channelId);
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(SettingsCatalog.Input input, AgentChats.Chat chat) throws Exception {
                RelayNotifications.setChannelPushLevel(account, chat.channelId, input.text);
                return AgentControl.Applied.OK;
            }
        });
        new E("chat.pin", new Read() {
            @Override
            public Object read(final AgentChats.Chat chat) {
                if (chat == null) return null;
                return main(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        TLRPC.Dialog d = MessagesController.getInstance(account).dialogs_dict.get(chat.dialogId);
                        return d != null && d.pinned;
                    }
                }, null);
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, final AgentChats.Chat chat) {
                Boolean ok = main(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        // The chat list's Pin (messages.toggleDialogPin → Mattermost Favorites, RelayFavorites).
                        return MessagesController.getInstance(account).pinDialog(chat.dialogId, input.bool, null, 0);
                    }
                }, false);
                return Boolean.TRUE.equals(ok) ? AgentControl.Applied.OK : AgentControl.Applied.failed("the chat is not in the chat list");
            }
        });

        // Data and storage
        autoDownload("data.autodownload_cellular", 0);
        autoDownload("data.autodownload_wifi", 1);
        autoDownload("data.autodownload_roaming", 2);
        new E("data.autodownload_reset", null, null);
        bool("data.pause_music_on_recording", new BoolGet() {
            @Override
            public boolean get() {
                return SharedConfig.pauseMusicOnRecord;
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                SharedConfig.togglePauseMusicOnRecord();
            }
        });
        bool("data.raise_to_listen", new BoolGet() {
            @Override
            public boolean get() {
                return SharedConfig.raiseToListen;
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                SharedConfig.toggleRaiseToListen();
            }
        });
        bool("data.raise_to_speak", new BoolGet() {
            @Override
            public boolean get() {
                return SharedConfig.raiseToSpeak;
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                SharedConfig.toggleRaiseToSpeak();
            }
        }).blockedBy(new Blocker() {
            @Override
            public String blockedBy() {
                // Chat Settings shows the row only while Raise to Listen is on.
                return SharedConfig.raiseToListen ? null : "data.raise_to_listen";
            }
        });
        new E("storage.clear_cache", null, null);

        // Power saving
        new E("power.mode", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                int level = LiteMode.getPowerSaverLevel();
                return level <= 0 ? "off" : level >= 100 ? "always" : "auto";
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, AgentChats.Chat chat) {
                main(new Runnable() {
                    @Override
                    public void run() {
                        // LiteModeSettingsActivity's battery slider: 0 never, 100 always, else below that charge.
                        LiteMode.setPowerSaverLevel("off".equals(input.text) ? 0 : "always".equals(input.text) ? 100 : 15);
                    }
                });
                return AgentControl.Applied.OK;
            }
        });
        liteFlag("power.autoplay_video", LiteMode.FLAG_AUTOPLAY_VIDEOS);
        liteFlag("power.autoplay_gif", LiteMode.FLAG_AUTOPLAY_GIFS);
        liteFlag("power.animated_stickers", LiteMode.FLAGS_ANIMATED_STICKERS);
        liteFlag("power.animated_emoji", LiteMode.FLAGS_ANIMATED_EMOJI);
        liteFlag("power.interface_effects", org.telegram.messenger.AndroidUtilities.isTablet() ? (LiteMode.FLAGS_CHAT & ~LiteMode.FLAG_CHAT_FORUM_TWOCOLUMN) : LiteMode.FLAGS_CHAT);

        // Language
        new E("language.app", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return main(new Callable<String>() {
                    @Override
                    public String call() {
                        LocaleController.LocaleInfo info = LocaleController.getInstance().getCurrentLocaleInfo();
                        return info != null && info.shortName != null && info.shortName.startsWith("ru") ? "ru" : "en";
                    }
                }, null);
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, AgentChats.Chat chat) {
                Boolean ok = main(new Callable<Boolean>() {
                    @Override
                    public Boolean call() {
                        LocaleController.LocaleInfo info = LocaleController.getInstance().languagesDict.get(input.text);
                        if (info == null) return false;
                        // LanguageSelectActivity's row (the bundled pack: Relay never asks Telegram's servers).
                        LocaleController.getInstance().applyLanguage(info, true, false, false, true, account, null);
                        return true;
                    }
                }, false);
                return Boolean.TRUE.equals(ok) ? AgentControl.Applied.OK : AgentControl.Applied.failed("no language " + input.text);
            }
        });

        // Privacy: the passcode is the person's own
        new E("privacy.passcode", null, null);
        // The agent's model is picked on its page (docs/relay-agent-models.md)
        new E("relay.agent.model", null, null);

        // Account (Mattermost)
        new E("account.status", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return RelayProfile.cachedStatus(account);
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, AgentChats.Chat chat) {
                return result(await(new Async() {
                    @Override
                    public void run(final Done done) {
                        RelayProfile.setStatus(account, input.text, 0, (status, error) -> done.done(status != null ? null : (error != null ? error : "")));
                    }
                }, 15_000));
            }
        });
        new E("account.dnd", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                if (!UserStatus.DND.equals(RelayProfile.cachedStatus(account))) return "off";
                org.telegram.relay.account.RelayAccount a = org.telegram.relay.account.RelayAccount.get(account);
                UserStatus s = a != null ? a.status(a.session.userId) : null;
                if (s != null && s.dndEndTime > 0) {
                    return "until " + LocaleController.formatDateTime(s.dndEndTime, true);
                }
                return "on";
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, AgentChats.Chat chat) {
                if ("off".equals(input.text)) {
                    if (!UserStatus.DND.equals(RelayProfile.cachedStatus(account))) return AgentControl.Applied.OK;
                    return result(await(new Async() {
                        @Override
                        public void run(final Done done) {
                            RelayProfile.setStatus(account, UserStatus.ONLINE, 0, (status, error) -> done.done(status != null ? null : (error != null ? error : "")));
                        }
                    }, 15_000));
                }
                final long end = org.telegram.relay.ui.RelayStatusActivity.dndEndForPreset(input.text);
                return result(await(new Async() {
                    @Override
                    public void run(final Done done) {
                        RelayProfile.setStatus(account, UserStatus.DND, end, (status, error) -> done.done(status != null ? null : (error != null ? error : "")));
                    }
                }, 15_000));
            }
        });
        new E("account.custom_status", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                CustomStatus s = RelayProfile.cachedCustomStatus(account);
                if (s == null) return "";
                String emoji = s.emoji != null ? EmojiTable.unicode(s.emoji) : null;
                String e = emoji != null ? emoji : (s.emoji != null && !s.emoji.isEmpty() ? ":" + s.emoji + ":" : "");
                String text = s.text != null ? s.text : "";
                return (e + " " + text).trim();
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(SettingsCatalog.Input input, AgentChats.Chat chat) {
                final String value = input.text.trim();
                if (value.isEmpty()) {
                    return result(await(new Async() {
                        @Override
                        public void run(final Done done) {
                            RelayProfile.clearCustomStatus(account, (user, error) -> done.done(user != null ? null : (error != null ? error : "")));
                        }
                    }, 15_000));
                }
                final String[] parts = customStatusParts(value);
                return result(await(new Async() {
                    @Override
                    public void run(final Done done) {
                        // RelayCustomStatusActivity's Set with «Don't clear».
                        RelayProfile.setCustomStatus(account, parts[0], parts[1], "", 0, (user, error) -> done.done(user != null ? null : (error != null ? error : "")));
                    }
                }, 15_000));
            }
        });
        new E("account.logout", null, null);
        new E("devices.terminate_others", null, null);
        new E("account.server", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                org.telegram.relay.account.RelaySession session = org.telegram.relay.account.RelaySessionStore.get(account);
                return session != null ? org.telegram.relay.auth.RelayAuth.displayHost(session.serverUrl) : null;
            }
        }, null);

        // Relay
        new E("relay.cloud_browser", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return RelayCloudSettings.state(account).enabled;
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, AgentChats.Chat chat) {
                return result(await(new Async() {
                    @Override
                    public void run(final Done done) {
                        RelayCloudSettings.update(account, input.bool, null, null, error -> done.done(error));
                    }
                }, 15_000));
            }
        }).available(cloudAvailable()).blockedBy(cloudBlocked());
        new E("relay.cloud_browser.engine", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return RelayCloudSettings.state(account).tier;
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(final SettingsCatalog.Input input, AgentChats.Chat chat) {
                return result(await(new Async() {
                    @Override
                    public void run(final Done done) {
                        RelayCloudSettings.update(account, null, input.text, null, error -> done.done(error));
                    }
                }, 15_000));
            }
        }).available(cloudAvailable()).blockedBy(cloudBlocked());

        new E("relay.agent_progress.summary", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return RelayAgentProgressPrefs.liveSummary();
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(SettingsCatalog.Input input, AgentChats.Chat chat) {
                RelayAgentProgressPrefs.setLiveSummary(input.text);
                return AgentControl.Applied.OK;
            }
        });
        new E("relay.agent_progress.cadence", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return String.valueOf(RelayAgentProgressPrefs.cadence());
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(SettingsCatalog.Input input, AgentChats.Chat chat) {
                RelayAgentProgressPrefs.setCadence("5".equals(input.text) ? 5 : 10);
                return AgentControl.Applied.OK;
            }
        });
        new E("relay.agent_progress.reasoning", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return RelayAgentProgressPrefs.reasoningMode();
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(SettingsCatalog.Input input, AgentChats.Chat chat) {
                RelayAgentProgressPrefs.setReasoningMode(input.text);
                return AgentControl.Applied.OK;
            }
        });
        new E("relay.agent_progress.after_answer", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return RelayAgentProgressPrefs.keepAfterAnswer() ? "collapse" : "remove";
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(SettingsCatalog.Input input, AgentChats.Chat chat) {
                RelayAgentProgressPrefs.setKeepAfterAnswer("collapse".equals(input.text));
                return AgentControl.Applied.OK;
            }
        });
        new E("relay.agent_progress.details", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                return RelayAgentProgressPrefs.showDetails();
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(SettingsCatalog.Input input, AgentChats.Chat chat) {
                RelayAgentProgressPrefs.setShowDetails(input.bool);
                return AgentControl.Applied.OK;
            }
        });

        // The floating otter (docs/relay-otter.md, decision 10): on by default, this device; the window follows at once.
        bool("relay.otter", new BoolGet() {
            @Override
            public boolean get() {
                return RelayOtter.isEnabled();
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                RelayOtter.setEnabled(on);
            }
        });

        new E("relay.agent.bot", new Read() {
            @Override
            public Object read(AgentChats.Chat chat) {
                AgentChats.Chat bot = RelayAgentSheet.agentBot(account);
                return bot != null ? bot.botUserId : null;
            }
        }, new Apply() {
            @Override
            public AgentControl.Applied apply(SettingsCatalog.Input input, AgentChats.Chat chat) {
                RelayAgentSheet.setChosenBot(account, input.text);
                return AgentControl.Applied.OK;
            }
        }).options(new Options() {
            @Override
            public List<SettingsCatalog.Option> options() {
                List<SettingsCatalog.Option> out = new ArrayList<SettingsCatalog.Option>();
                for (AgentChats.Chat c : AgentChats.bots(RelayAgentSheet.chats(account))) {
                    out.add(new SettingsCatalog.Option(c.botUserId, c.title, c.title));
                }
                return out;
            }
        });
    }

    private Check cloudAvailable() {
        return new Check() {
            @Override
            public boolean holds() {
                return RelayCloudHandoff.of(account) != null;
            }
        };
    }

    private Blocker cloudBlocked() {
        return new Blocker() {
            @Override
            public String blockedBy() {
                // The switch is greyed while the server does not offer it or the person may not use it.
                return RelayCloudSettings.state(account).usable ? null : "server";
            }
        };
    }

    private void autoDownload(String id, final int num) {
        bool(id, new BoolGet() {
            @Override
            public boolean get() {
                return DataSettingsActivity.relayAutoDownloadOn(account, num);
            }
        }, new BoolSet() {
            @Override
            public void set(boolean on) {
                DataSettingsActivity.relayToggleAutoDownload(account, num, DataSettingsActivity.relayAutoDownloadOn(account, num));
            }
        });
    }

    /** {@code "☕ busy"} or {@code ":coffee: busy"} → {emoji name, text}; no emoji: speech_balloon. */
    static String[] customStatusParts(String value) {
        String first = value;
        String rest = "";
        int space = value.indexOf(' ');
        if (space > 0) {
            first = value.substring(0, space);
            rest = value.substring(space + 1).trim();
        }
        String name = null;
        if (first.length() > 2 && first.startsWith(":") && first.endsWith(":")) {
            name = first.substring(1, first.length() - 1);
        } else {
            name = EmojiTable.name(first);
        }
        if (name == null) {
            return new String[]{"speech_balloon", value};
        }
        return new String[]{name, rest};
    }

    // MARK: - Chat mute (ChatActivity / ProfileActivity's mute menu)

    private String muteValue(long dialogId) {
        MessagesController mc = MessagesController.getInstance(account);
        if (!mc.isDialogMuted(dialogId, 0)) return "off";
        SharedPreferences prefs = notificationPrefs();
        int type = prefs.getInt("notify2_" + dialogId, -1);
        int until = prefs.getInt("notifyuntil_" + dialogId, 0);
        if (type == 3 && until > 0 && until < Integer.MAX_VALUE - 1) {
            return "until " + LocaleController.formatDateTime(until, true);
        }
        return "forever";
    }

    private boolean setMute(long dialogId, String value) {
        NotificationsController nc = NotificationsController.getInstance(account);
        switch (value) {
            case "off":
                nc.setDialogNotificationsSettings(dialogId, 0, NotificationsController.SETTING_MUTE_UNMUTE);
                return true;
            case "1h":
                nc.setDialogNotificationsSettings(dialogId, 0, NotificationsController.SETTING_MUTE_HOUR);
                return true;
            case "8h":
                nc.setDialogNotificationsSettings(dialogId, 0, NotificationsController.SETTING_MUTE_8_HOURS);
                return true;
            case "1d":
                nc.muteUntil(dialogId, 0, 86400);
                return true;
            case "7d":
                nc.muteUntil(dialogId, 0, 7 * 86400);
                return true;
            case "forever":
                nc.setDialogNotificationsSettings(dialogId, 0, NotificationsController.SETTING_MUTE_FOREVER);
                return true;
            default:
                return false;
        }
    }

    /** The ids this app answers (debug state). */
    List<String> ids() {
        return Collections.unmodifiableList(new ArrayList<String>(entries.keySet()));
    }
}
