package org.relaychat.agent.phone;

import com.google.gson.JsonObject;

import org.junit.Test;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.wire.AgentCommand;
import org.relaychat.agent.wire.AgentResult;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The phone verbs over a fake device: what the model reads, what the device is asked to do, what is refused. */
public class PhoneExecutorTest {
    private static final String CLOCK = "com.android.deskclock";
    private static final String SETTINGS = "com.android.settings";
    private static final String CALC = "com.android.calculator2";
    private final ManualClock clock = new ManualClock(1_700_000_000_000L);

    private FakePhoneDevice device() {
        FakePhoneDevice d = new FakePhoneDevice(clock);
        d.apps.add(new PhoneDevice.App(CLOCK, "Clock"));
        d.apps.add(new PhoneDevice.App(SETTINGS, "Settings"));
        d.apps.add(new PhoneDevice.App(CALC, "Calculator"));
        d.apps.add(new PhoneDevice.App("com.android.calendar", "Calendar"));
        d.screen(CLOCK,
                selectedTab("Alarm", 0, 0, 270, 120),
                node("Stopwatch", "tab", "Stopwatch", 270, 0, 540, 120, false, false),
                node("Add alarm", "button", "Add alarm", 900, 2000, 1080, 2180, true, false),
                text("No alarms", 40, 300, 600, 360));
        d.screen(SETTINGS,
                node("Wi‑Fi", "item", "Wi‑Fi", 0, 200, 1080, 320, true, false),
                node("Bluetooth", "item", "Bluetooth", 0, 320, 1080, 440, true, false),
                node("Pay", "button", "Pay now", 0, 2000, 1080, 2180, true, false));
        d.screen(CALC, text("0", 0, 400, 1080, 600), node("5", "button", "5", 0, 800, 1000, 1000, true, false));
        d.screen("com.android.calendar", text("No events", 40, 300, 600, 360));
        d.foreground = CLOCK;
        return d;
    }

    private static PhoneDevice.Node node(String text, String kind, String label, int l, int t, int r, int b, boolean clickable, boolean editable) {
        return new PhoneDevice.Node(label, null, kind, l, t, r, b, clickable, false, editable, false, false, false, false, true, false, false, false, null, "", true, false);
    }

    private static PhoneDevice.Node selectedTab(String label, int l, int t, int r, int b) {
        return new PhoneDevice.Node(label, null, "tab", l, t, r, b, true, false, false, false, false, true, false, true, false, false, true, null, "", true, false);
    }

    private static PhoneDevice.Node text(String text, int l, int t, int r, int b) {
        return new PhoneDevice.Node(text, null, "text", l, t, r, b, false, false, false, false, false, false, false, true, false, false, false, null, "", false, false);
    }

    private static PhoneDevice.Node field(String value, String hint, int l, int t, int r, int b) {
        return new PhoneDevice.Node(value, hint, "field", l, t, r, b, true, false, true, false, false, true, false, true, false, false, false, null, "", true, false);
    }

    private static PhoneDevice.Node checkable(String label, String kind, boolean checked, int l, int t, int r, int b) {
        return new PhoneDevice.Node(label, null, kind, l, t, r, b, true, false, false, true, checked, true, false, true, false, false, false, null, "", true, false);
    }

    private static AgentCommand cmd(String action, String args) {
        JsonObject o = com.google.gson.JsonParser.parseString(args).getAsJsonObject();
        return new AgentCommand("id-" + action, action, o, "bot-1", "bot", "Bob Bot", "chan", 10_000_000L, 2, null);
    }

    @Test
    public void snapshotNumbersElementsAndShowsText() {
        FakePhoneDevice d = device();
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        AgentResult r = ex.execute(cmd("phone_snapshot", "{}"));
        assertTrue(r.ok);
        assertTrue(r.observation, r.observation.startsWith("APP: Clock (com.android.deskclock)"));
        assertTrue(r.observation, r.observation.contains("[0]<tab selected>Alarm</tab>"));
        assertTrue(r.observation, r.observation.contains("[1]<tab>Stopwatch</tab>"));
        assertTrue(r.observation, r.observation.contains("[2]<button>Add alarm</button>"));
        assertTrue(r.observation, r.observation.contains("VISIBLE TEXT:\nNo alarms"));
        assertEquals(3, r.extra.get("elements").getAsInt());
        assertEquals(CLOCK, r.extra.get("app").getAsString());
    }

    @Test
    public void clickTapsTheIndexedElementCentreAndReportsTheNewScreen() {
        FakePhoneDevice d = device();
        d.tapHandler = new FakePhoneDevice.TapHandler() {
            @Override
            public boolean onTap(FakePhoneDevice dev, float x, float y) {
                dev.screen(CLOCK, text("7:30 AM", 100, 300, 500, 400), node("Save", "button", "Save", 800, 2000, 1080, 2180, true, false));
                return true;
            }
        };
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        ex.execute(cmd("phone_snapshot", "{}"));
        AgentResult r = ex.execute(cmd("phone_click", "{\"index\":2}"));
        assertTrue(r.ok);
        assertEquals(Arrays.asList("990,2090"), d.taps);
        assertTrue(r.outcome, r.outcome.contains("tapped “Add alarm” button [2]"));
        assertTrue(r.observation, r.observation.contains("[0]<button>Save</button>"));
        assertFalse(r.extra.has("unchanged"));
    }

    @Test
    public void clickOnRiskyButtonNeedsConfirmation() {
        FakePhoneDevice d = device();
        d.foreground = SETTINGS;
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        ex.execute(cmd("phone_snapshot", "{}"));
        AgentResult refused = ex.execute(cmd("phone_click", "{\"index\":2}"));
        assertFalse(refused.ok);
        assertEquals("needs_approval", refused.error);
        assertTrue(refused.outcome, refused.outcome.contains("confirm: true"));
        assertTrue(d.taps.isEmpty());
        AgentResult allowed = ex.execute(cmd("phone_click", "{\"index\":2,\"confirm\":true}"));
        assertTrue(allowed.ok);
        assertEquals(1, d.taps.size());
    }

    @Test
    public void holdLongPressesTheIndexedElement() {
        FakePhoneDevice d = device();
        d.tapHandler = new FakePhoneDevice.TapHandler() {
            @Override
            public boolean onTap(FakePhoneDevice dev, float x, float y) {
                dev.screen(CLOCK, text("Alarm options", 0, 300, 500, 360));
                return true;
            }
        };
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        ex.execute(cmd("phone_snapshot", "{}"));
        AgentResult r = ex.execute(cmd("phone_hold", "{\"index\":0,\"ms\":900}"));
        assertTrue(r.outcome, r.ok);
        assertEquals(Arrays.asList("135,60"), d.taps);
        assertTrue(r.outcome, r.outcome.contains("long-pressed “Alarm” tab [0]"));
        assertTrue(r.observation, r.observation.contains("Alarm options"));
        AgentResult missing = ex.execute(cmd("phone_hold", "{}"));
        assertEquals("bad_args", missing.error);
        AgentResult stale = ex.execute(cmd("phone_hold", "{\"index\":5}"));
        assertEquals("unknown_element", stale.error);
        // A dangerous label still asks the person first.
        d.screen(SETTINGS, node("Pay", "button", "Pay now", 0, 2000, 1080, 2180, true, false));
        d.foreground = SETTINGS;
        ex.execute(cmd("phone_snapshot", "{}"));
        AgentResult risky = ex.execute(cmd("phone_hold", "{\"index\":0}"));
        assertEquals("needs_approval", risky.error);
        assertTrue(ex.execute(cmd("phone_hold", "{\"index\":0,\"confirm\":true}")).ok);
    }

    @Test
    public void clickOnStaleIndexIsRefused() {
        FakePhoneDevice d = device();
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        AgentResult r = ex.execute(cmd("phone_click", "{\"index\":0}"));
        assertFalse(r.ok);
        assertEquals("unknown_element", r.error);
        assertTrue(r.outcome, r.outcome.contains("phone_snapshot"));
        assertTrue(d.taps.isEmpty());
    }

    @Test
    public void typeIntoIndexedFieldReplacesTextAndSubmits() {
        FakePhoneDevice d = device();
        d.screen(CALC, field("", "Search", 100, 100, 900, 200), text("0", 0, 400, 1080, 600));
        d.foreground = CALC;
        d.focusField = "on";
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        ex.execute(cmd("phone_snapshot", "{}"));
        AgentResult r = ex.execute(cmd("phone_type", "{\"index\":0,\"text\":\"12+7\",\"submit\":true}"));
        assertTrue(r.outcome, r.ok);
        assertEquals(Arrays.asList("500,150"), d.taps);
        assertEquals(Arrays.asList("12+7"), d.texts);
        assertEquals(1, d.enters);
        assertTrue(r.outcome, r.outcome.contains("pressed Enter"));
    }

    @Test
    public void typeWithoutFocusedFieldIsRefused() {
        FakePhoneDevice d = device();
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        AgentResult r = ex.execute(cmd("phone_type", "{\"text\":\"abc\"}"));
        assertFalse(r.ok);
        assertEquals("no_field", r.error);
        assertTrue(d.texts.isEmpty());
    }

    @Test
    public void openResolvesNamesPackagesAndAmbiguity() {
        FakePhoneDevice d = device();
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        AgentResult opened = ex.execute(cmd("phone_open", "{\"app\":\"Calculator\"}"));
        assertTrue(opened.outcome, opened.ok);
        assertEquals(CALC, d.foreground);
        assertTrue(opened.observation, opened.observation.startsWith("APP: Calculator (com.android.calculator2)"));
        AgentResult missing = ex.execute(cmd("phone_open", "{\"app\":\"telegram\"}"));
        assertFalse(missing.ok);
        assertEquals("app_not_found", missing.error);
        AgentResult pkg = ex.execute(cmd("phone_open", "{\"app\":\"com.android.calendar\"}"));
        assertTrue(pkg.outcome, pkg.ok);
        // "com.android." matches three packages: the agent is told to be exact.
        d.foreground = CALC;
        AgentResult ambiguous = ex.execute(cmd("phone_open", "{\"app\":\"com.android.c\"}"));
        assertFalse(ambiguous.ok);
        assertEquals("ambiguous_app", ambiguous.error);
    }

    @Test
    public void openResolvesRussianAndEnglishNamesOfSystemApps() {
        FakePhoneDevice d = device();
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        for (String name : new String[]{"Часы", "будильник", "Clock", "clock", "Будильник"}) {
            d.foreground = CALC;
            AgentResult r = ex.execute(cmd("phone_open", "{\"app\":\"" + name + "\"}"));
            assertTrue(name + ": " + r.outcome, r.ok);
            assertEquals(name, CLOCK, d.foreground);
        }
        d.foreground = CALC;
        AgentResult settings = ex.execute(cmd("phone_open", "{\"app\":\"Настройки\"}"));
        assertTrue(settings.outcome, settings.ok);
        assertEquals(SETTINGS, d.foreground);
        // "часы" in phone_apps finds Clock too.
        AgentResult listed = ex.execute(cmd("phone_apps", "{\"query\":\"часы\"}"));
        assertTrue(listed.observation, listed.observation.contains("APPS (1):"));
        assertTrue(listed.observation, listed.observation.contains("Clock — " + CLOCK));
        // A name that is neither a label, a package nor a known word stays not found and says so.
        AgentResult none = ex.execute(cmd("phone_open", "{\"app\":\"Банк\"}"));
        assertFalse(none.ok);
        assertEquals("app_not_found", none.error);
    }

    @Test
    public void appsListsLaunchableAppsAndFilters() {
        FakePhoneDevice d = device();
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        AgentResult all = ex.execute(cmd("phone_apps", "{}"));
        assertTrue(all.ok);
        assertTrue(all.observation, all.observation.contains("- Clock — com.android.deskclock"));
        assertTrue(all.observation, all.observation.contains("- Calculator — com.android.calculator2"));
        AgentResult one = ex.execute(cmd("phone_apps", "{\"query\":\"calen\"}"));
        assertTrue(one.observation, one.observation.contains("APPS (1):"));
        assertTrue(one.observation, one.observation.contains("com.android.calendar"));
    }

    @Test
    public void screenshotThenTapAtScalesThePixels() {
        FakePhoneDevice d = device();
        d.screenshot = new byte[]{1, 2, 3};
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        AgentResult stale = ex.execute(cmd("phone_tap_at", "{\"x\":100,\"y\":100}"));
        assertFalse(stale.ok);
        assertEquals("stale_screenshot", stale.error);
        AgentResult shot = ex.execute(cmd("phone_screenshot", "{}"));
        assertTrue(shot.ok);
        assertNotNull(shot.imageJpeg);
        assertEquals(1024, d.shotEdge);
        // 1080×2280 scaled to long edge 1024 → 485×1024; (240, 460) → device (534, 1024).
        assertTrue(shot.outcome, shot.outcome.contains("485×1024"));
        AgentResult tap = ex.execute(cmd("phone_tap_at", "{\"x\":240,\"y\":460}"));
        assertTrue(tap.outcome, tap.ok);
        assertEquals(Arrays.asList("534,1024"), d.taps);
        AgentResult after = ex.execute(cmd("phone_snapshot", "{}"));
        assertTrue(after.ok);
        AgentResult again = ex.execute(cmd("phone_tap_at", "{\"x\":10,\"y\":10}"));
        assertFalse(again.ok);
        assertEquals("stale_screenshot", again.error);
    }

    @Test
    public void scrollBackHomeRecentsAndWait() {
        FakePhoneDevice d = device();
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        AgentResult down = ex.execute(cmd("phone_scroll", "{\"direction\":\"down\"}"));
        assertTrue(down.ok);
        assertEquals(1, d.swipes.size());
        assertTrue(down.outcome, down.outcome.contains("scrolled down"));
        assertTrue(ex.execute(cmd("phone_back", "{}")).ok);
        assertTrue(ex.execute(cmd("phone_home", "{}")).ok);
        assertTrue(ex.execute(cmd("phone_recents", "{}")).ok);
        assertEquals(Arrays.asList("back", "home", "recents"), d.globals);
        int sleeps = clock.sleeps;
        AgentResult waited = ex.execute(cmd("phone_wait", "{\"ms\":1500}"));
        assertTrue(waited.ok);
        assertTrue(clock.sleeps > sleeps);
        AgentResult bad = ex.execute(cmd("phone_scroll", "{\"direction\":\"sideways\"}"));
        assertFalse(bad.ok);
        assertEquals("bad_args", bad.error);
    }

    @Test
    public void notReadyIsReportedWithTheReason() {
        FakePhoneDevice d = device();
        d.ready = false;
        d.notReadyCode = "accessibility_off";
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        AgentResult r = ex.execute(cmd("phone_snapshot", "{}"));
        assertFalse(r.ok);
        assertEquals("accessibility_off", r.error);
        assertTrue(r.outcome, r.outcome.contains("accessibility"));
        AgentResult status = ex.execute(cmd("phone_status", "{}"));
        assertEquals("accessibility_off", status.error);
    }

    @Test
    public void statusCloseAndUnknownAction() {
        FakePhoneDevice d = device();
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        AgentResult status = ex.execute(cmd("phone_status", "{}"));
        assertTrue(status.ok);
        assertTrue(status.outcome, status.outcome.contains("Clock (com.android.deskclock)"));
        AgentResult unknown = ex.execute(cmd("phone_fly", "{}"));
        assertFalse(unknown.ok);
        assertEquals("unknown_action", unknown.error);
        AgentResult close = ex.execute(cmd("phone_close", "{}"));
        assertTrue(close.ok);
        assertNull(close.observation);
        // A closed executor forgets its indexes.
        AgentResult after = ex.execute(cmd("phone_click", "{\"index\":0}"));
        assertEquals("unknown_element", after.error);
        assertFalse(close.toJson().toString().isEmpty());
    }

    @Test
    public void phoneDoRunsSeveralLabelStepsInOneCommand() {
        FakePhoneDevice d = device();
        final String[] expr = {""};
        d.screen(CALC, text("0", 0, 400, 1080, 600),
                node("2", "button", "2", 0, 800, 200, 1000, true, false),
                node("7", "button", "7", 200, 800, 400, 1000, true, false),
                node("×", "button", "×", 400, 800, 600, 1000, true, false),
                node("4", "button", "4", 0, 1000, 200, 1200, true, false),
                node("3", "button", "3", 200, 1000, 400, 1200, true, false),
                node("=", "button", "=", 400, 1000, 600, 1200, true, false),
                node("C", "button", "C", 600, 1000, 800, 1200, true, false));
        d.tapHandler = new FakePhoneDevice.TapHandler() {
            @Override
            public boolean onTap(FakePhoneDevice dev, float x, float y) {
                int col = (int) (x / 200), row = (int) ((y - 800) / 200);
                String[] grid = {"2", "7", "×", "", "4", "3", "=", "C"};
                int k = row * 4 + col;
                if (k < 0 || k >= grid.length || grid[k].isEmpty()) return false;
                String ch = grid[k];
                String display;
                if (ch.equals("C")) {
                    expr[0] = "";
                    display = "0";
                } else if (ch.equals("=")) {
                    display = expr[0].equals("27×43") ? "1161" : "?";
                } else {
                    expr[0] = expr[0] + ch;
                    display = expr[0];
                }
                dev.screen(CALC, text(display, 0, 400, 1080, 600),
                        node("2", "button", "2", 0, 800, 200, 1000, true, false),
                        node("7", "button", "7", 200, 800, 400, 1000, true, false),
                        node("×", "button", "×", 400, 800, 600, 1000, true, false),
                        node("4", "button", "4", 0, 1000, 200, 1200, true, false),
                        node("3", "button", "3", 200, 1000, 400, 1200, true, false),
                        node("=", "button", "=", 400, 1000, 600, 1200, true, false),
                        node("C", "button", "C", 600, 1000, 800, 1200, true, false));
                return true;
            }
        };
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        String steps = "[{\"action\":\"open\",\"app\":\"Калькулятор\"},"
                + "{\"action\":\"click\",\"label\":\"2\"},{\"action\":\"click\",\"label\":\"7\"},{\"action\":\"click\",\"label\":\"×\"},"
                + "{\"action\":\"phone_click\",\"label\":\"4\"},{\"action\":\"click\",\"label\":\"3\"},{\"action\":\"click\",\"label\":\"=\"}]";
        AgentResult r = ex.execute(cmd("phone_do", "{\"steps\":" + steps + "}"));
        assertTrue(r.outcome, r.ok);
        assertEquals(CALC, d.foreground);
        assertEquals(6, d.taps.size());
        assertTrue(r.observation, r.observation.contains("1161"));
        assertTrue(r.outcome, r.outcome.contains("did 7 steps: opened Calculator"));
        assertTrue(r.outcome, r.outcome.contains("tapped “=” button [5]"));
        assertEquals(7, r.extra.get("steps_done").getAsInt());
        assertEquals(7, r.extra.getAsJsonArray("did").size());
        assertEquals(CALC, r.extra.get("app").getAsString());
        assertFalse(r.extra.has("failed_step"));
        // After the batch the screen's indexes are the last screen's, like after any command.
        AgentResult snap = ex.execute(cmd("phone_snapshot", "{}"));
        assertTrue(snap.observation, snap.observation.contains("[0]<button>2</button>"));
    }

    @Test
    public void phoneDoStopsAtRiskyStepAndResumesWithConfirm() {
        FakePhoneDevice d = device();
        d.foreground = SETTINGS;
        d.tapHandler = new FakePhoneDevice.TapHandler() {
            @Override
            public boolean onTap(FakePhoneDevice dev, float x, float y) {
                if (y > 1500) {
                    dev.screen(SETTINGS, text("Paid", 0, 300, 400, 360));
                }
                return true;
            }
        };
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        ex.execute(cmd("phone_snapshot", "{}"));
        String all = "[{\"action\":\"click\",\"label\":\"Wi‑Fi\"},{\"action\":\"click\",\"label\":\"Pay now\"},{\"action\":\"back\"}]";
        AgentResult r = ex.execute(cmd("phone_do", "{\"steps\":" + all + "}"));
        assertFalse(r.ok);
        assertEquals("needs_approval", r.error);
        assertEquals(1, r.extra.get("steps_done").getAsInt());
        assertEquals(2, r.extra.get("failed_step").getAsInt());
        assertTrue(r.outcome, r.outcome.contains("stopped at step 2"));
        assertEquals("Pay now", r.extra.get("label").getAsString());
        assertNotNull(r.observation);
        assertTrue(r.observation, r.observation.contains("APP: Settings"));
        assertEquals(1, d.taps.size());
        assertEquals(1, r.extra.getAsJsonArray("did").size());
        // The person said yes: the rest again with confirm: true (the first step already happened).
        AgentResult rest = ex.execute(cmd("phone_do", "{\"confirm\":true,\"steps\":[{\"action\":\"click\",\"label\":\"Pay now\"},{\"action\":\"back\"}]}"));
        assertTrue(rest.outcome, rest.ok);
        assertEquals(2, d.taps.size());
        assertTrue(rest.observation, rest.observation.contains("Paid"));
        assertEquals(Arrays.asList("back"), d.globals);
    }

    @Test
    public void riskyLabelsAreMoneySendingCallingAndDeletingOnly() {
        // Android's regex (ICU) throws on UNICODE_CHARACTER_CLASS: PhoneScreen's class init failed on the device
        // (ExceptionInInitializerError on phone_open) while the JVM accepted it.
        assertEquals(0, PhoneScreen.RISKY.flags() & java.util.regex.Pattern.UNICODE_CHARACTER_CLASS);
        for (String l : new String[]{"Pay now", "Buy", "Place order", "Send", "Delete", "Call", "Оплатить", "Оплата 500 ₽",
                "Купить", "Оформить заказ", "Перевести", "Отправить", "Удалить", "Позвонить", "Опубликовать", "Подписаться"}) {
            assertTrue(l, PhoneScreen.risky(l));
        }
        for (String l : new String[]{"Confirm", "Подтвердить", "Orders", "Заказы", "Набор текста", "Remove from list",
                "Сбросить фильтр", "Очистить поиск", "Add alarm", "Сохранить", "Готово", "Payments history"}) {
            assertFalse(l, PhoneScreen.risky(l));
        }
    }

    @Test
    public void tapAtOnARiskyButtonAsksFirst() {
        FakePhoneDevice d = device();
        d.foreground = SETTINGS;
        d.screenshot = new byte[]{1, 2, 3};
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        ex.execute(cmd("phone_snapshot", "{}"));
        assertTrue(ex.execute(cmd("phone_screenshot", "{}")).ok);
        // (240, 940) in the 485×1024 shot → device (534, 2092): inside «Pay now» (0,2000)-(1080,2180).
        AgentResult r = ex.execute(cmd("phone_tap_at", "{\"x\":240,\"y\":940}"));
        assertEquals("needs_approval", r.error);
        assertTrue(d.taps.isEmpty());
        assertTrue(ex.execute(cmd("phone_screenshot", "{}")).ok);
        assertTrue(ex.execute(cmd("phone_tap_at", "{\"x\":240,\"y\":940,\"confirm\":true}")).ok);
        assertEquals(1, d.taps.size());
        // a point on Wi‑Fi taps at once
        assertTrue(ex.execute(cmd("phone_screenshot", "{}")).ok);
        assertTrue(ex.execute(cmd("phone_tap_at", "{\"x\":240,\"y\":120}")).ok);
    }

    @Test
    public void phoneDoConfirmCoversOnlyItsFirstStep() {
        FakePhoneDevice d = device();
        d.screen(SETTINGS, node("Pay", "button", "Pay now", 0, 2000, 1080, 2180, true, false),
                node("Delete", "button", "Delete account", 0, 1800, 1080, 1980, true, false));
        d.foreground = SETTINGS;
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        ex.execute(cmd("phone_snapshot", "{}"));
        AgentResult r = ex.execute(cmd("phone_do", "{\"confirm\":true,\"steps\":[{\"action\":\"click\",\"label\":\"Pay now\"},"
                + "{\"action\":\"click\",\"label\":\"Delete account\",\"confirm\":true}]}"));
        assertFalse(r.ok);
        assertEquals("needs_approval", r.error);
        assertEquals(2, r.extra.get("failed_step").getAsInt());
        assertEquals(1, d.taps.size());
    }

    @Test
    public void phoneDoNamesUnknownAndAmbiguousLabelsAndTypesByLabel() {
        FakePhoneDevice d = device();
        d.screen(SETTINGS, node("AM", "item", "AM", 0, 100, 100, 200, true, false),
                node("AM", "switch", "AM", 200, 100, 300, 200, true, false),
                node("More", "button", "More", 0, 300, 200, 400, true, false),
                node("More", "button", "More", 0, 400, 200, 500, true, false));
        d.foreground = SETTINGS;
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        ex.execute(cmd("phone_snapshot", "{}"));
        AgentResult none = ex.execute(cmd("phone_do", "{\"steps\":[{\"action\":\"click\",\"label\":\"Save\"}]}"));
        assertFalse(none.ok);
        assertEquals("unknown_label", none.error);
        assertTrue(none.outcome, none.outcome.contains("the screen shows"));
        assertTrue(none.observation, none.observation.contains("APP: Settings"));
        assertEquals(0, none.extra.get("steps_done").getAsInt());
        AgentResult kindedNone = ex.execute(cmd("phone_do", "{\"steps\":[{\"action\":\"click\",\"label\":\"More\",\"kind\":\"tab\"}]}"));
        assertEquals("unknown_label", kindedNone.error);
        AgentResult ambiguous = ex.execute(cmd("phone_do", "{\"steps\":[{\"action\":\"click\",\"label\":\"AM\"}]}"));
        assertEquals("ambiguous_label", ambiguous.error);
        assertTrue(ambiguous.outcome, ambiguous.outcome.contains("[0]<item>AM"));
        assertTrue(ambiguous.outcome, ambiguous.outcome.contains("[1]<switch>AM"));
        AgentResult kinded = ex.execute(cmd("phone_do", "{\"steps\":[{\"action\":\"click\",\"label\":\"AM\",\"kind\":\"switch\"}]}"));
        assertTrue(kinded.outcome, kinded.ok);
        assertEquals(Arrays.asList("250,150"), d.taps);
        // Two buttons with the same label: an index from the latest observation picks one.
        AgentResult ambiguous2 = ex.execute(cmd("phone_do", "{\"steps\":[{\"action\":\"click\",\"label\":\"More\"}]}"));
        assertEquals("ambiguous_label", ambiguous2.error);
        AgentResult index = ex.execute(cmd("phone_do", "{\"steps\":[{\"action\":\"click\",\"index\":3}]}"));
        assertTrue(index.outcome, index.ok);
        assertEquals(Arrays.asList("250,150", "100,450"), d.taps);
        // type names its field by label, and scroll by the list item it holds.
        d.screen(SETTINGS, field("", "Search settings", 0, 100, 1000, 200), node("Wi‑Fi", "item", "Wi‑Fi", 0, 400, 1080, 600, true, false));
        d.focusField = "s";
        ex.execute(cmd("phone_snapshot", "{}"));
        AgentResult typed = ex.execute(cmd("phone_do", "{\"steps\":[{\"action\":\"type\",\"label\":\"Search settings\",\"text\":\"wifi\"},{\"action\":\"scroll\",\"label\":\"Wi‑Fi\",\"direction\":\"down\"}]}"));
        assertTrue(typed.outcome, typed.ok);
        assertEquals(Arrays.asList("wifi"), d.texts);
        assertEquals(1, d.swipes.size());
    }

    @Test
    public void phoneDoValidatesItsSteps() {
        FakePhoneDevice d = device();
        PhoneExecutor ex = new PhoneExecutor(clock, d);
        assertEquals("bad_args", ex.execute(cmd("phone_do", "{}")).error);
        assertEquals("bad_args", ex.execute(cmd("phone_do", "{\"steps\":[]}")).error);
        assertEquals("bad_step", ex.execute(cmd("phone_do", "{\"steps\":[\"click\"]}")).error);
        assertEquals("bad_step", ex.execute(cmd("phone_do", "{\"steps\":[{\"label\":\"Alarm\"}]}")).error);
        assertEquals("bad_step", ex.execute(cmd("phone_do", "{\"steps\":[{\"action\":\"do\",\"steps\":[]}]}")).error);
        assertEquals("bad_step", ex.execute(cmd("phone_do", "{\"steps\":[{\"action\":\"fly\"}]}")).error);
        assertTrue(d.taps.isEmpty());
        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i <= PhoneExecutor.MAX_STEPS; i++) {
            if (i > 0) many.append(',');
            many.append("{\"action\":\"back\"}");
        }
        many.append(']');
        AgentResult big = ex.execute(cmd("phone_do", "{\"steps\":" + many + "}"));
        assertEquals("bad_args", big.error);
        assertTrue(big.outcome, big.outcome.contains("at most 40"));
    }
}
