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
}
