package org.relaychat.agent.android.apps;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.util.Log;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;

/**
 * The device location for Relay Apps (docs/relay-location-widgets.md, «Location API»; port of iOS
 * {@code RelayAppLocation}): the {@code location} request of {@code app-bridge.js} answers {@code relay.location(...)}
 * and the page's {@code navigator.geolocation} (the bridge polyfills it over this, as on iOS).
 *
 * <p>The only permission is Android's runtime prompt (fine + coarse), asked the first time a page on screen asks
 * ({@link #setAsker}: Relay's activity asks). A page nobody sees (a bot's snapshot, a Hub card's run) never prompts.
 * Errors carry the standard GeolocationPositionError codes (1 denied, 2 unavailable, 3 timeout). Every fix is also kept
 * in this app's preferences ({@link #lastFix}) for the Home Screen widgets that sort by distance; it never leaves the
 * phone. LocationManager only (no Play Services in this module). Main thread.
 */
public final class AppLocation {
    private static final String TAG = "RelayLocation";
    public static final String PREFS = "relay_location";
    /** The longest wait for the person's answer to the system prompt; the page's own timeout starts after it. */
    static final long PROMPT_WAIT_MS = 90_000;

    /** Asks Android for the location permission; {@code done} runs (main thread) once the person answered. */
    public interface Asker {
        void ask(Runnable done);
    }

    /** What the page gets: the answer's head. */
    public interface Callback {
        void answer(JsonObject head);
    }

    private static volatile Asker asker;
    private static AppLocation shared;

    public static void setAsker(Asker a) {
        asker = a;
    }

    /** Shows the system prompt now (a widget's location tap in Relay); {@code done} runs once answered. Main thread. */
    public static void askNow(Runnable done) {
        Asker a = asker;
        if (a == null) {
            done.run();
            return;
        }
        a.ask(done);
    }

    /** The system prompt was shown once (a page or a widget asked): a later refusal is for good when Android says so. */
    public static void noteAsked(Context context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("asked", true).apply();
    }

    public static boolean askedBefore(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("asked", false);
    }

    public static synchronized AppLocation get(Context context) {
        if (shared == null) shared = new AppLocation(context.getApplicationContext());
        return shared;
    }

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Runnable> askWaiters = new ArrayList<Runnable>();
    private boolean asking;

    private AppLocation(Context context) {
        this.context = context;
    }

    public boolean granted() {
        return context.checkPermission(Manifest.permission.ACCESS_FINE_LOCATION, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED
                || context.checkPermission(Manifest.permission.ACCESS_COARSE_LOCATION, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED;
    }

    /** {@code {enableHighAccuracy, maximumAge (ms), timeout (ms)}} → the fix or the error, on the main thread. */
    public void request(final JsonObject message, final boolean mayAsk, final Callback cb) {
        main.post(new Runnable() {
            @Override
            public void run() {
                final boolean high = bool(message, "enableHighAccuracy");
                final long maxAge = Math.max(0, num(message, "maximumAge", 0));
                final long timeout = Math.min(60000, Math.max(500, num(message, "timeout", 20000)));
                if (granted()) {
                    locate(high, maxAge, timeout, cb);
                    return;
                }
                if (!mayAsk || asker == null) {
                    cb.answer(failure(1));
                    return;
                }
                // The person answers the prompt in their own time: the page's timeout starts after it (as on iOS,
                // as in Chrome), the prompt itself waited for at most PROMPT_WAIT_MS.
                final long askedAt = android.os.SystemClock.elapsedRealtime();
                ask(new Runnable() {
                    @Override
                    public void run() {
                        Log.i(TAG, "prompt answered after " + (android.os.SystemClock.elapsedRealtime() - askedAt) + " ms: " + (granted() ? "granted" : "denied") + "; the page's " + timeout + " ms start now");
                        if (granted()) {
                            locate(high, maxAge, timeout, cb);
                        } else {
                            cb.answer(failure(1));
                        }
                    }
                });
            }
        });
    }

    private void ask(Runnable done) {
        askWaiters.add(done);
        if (asking) return;
        asking = true;
        Runnable finish = new Runnable() {
            private boolean ran;

            @Override
            public void run() {
                if (ran) return;
                ran = true;
                asking = false;
                List<Runnable> waiters = new ArrayList<Runnable>(askWaiters);
                askWaiters.clear();
                for (Runnable r : waiters) r.run();
            }
        };
        try {
            asker.ask(finish);
        } catch (RuntimeException e) {
            Log.w(TAG, "ask", e);
            finish.run();
        }
        // Never hang on a prompt that never answers (the activity went away): at most 90 s, as iOS.
        main.postDelayed(finish, PROMPT_WAIT_MS);
    }

    @SuppressLint("MissingPermission")
    private void locate(boolean high, long maxAge, long timeout, final Callback cb) {
        final LocationManager lm = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
        if (lm == null) {
            cb.answer(failure(2));
            return;
        }
        List<String> providers = new ArrayList<String>();
        boolean fine = context.checkPermission(Manifest.permission.ACCESS_FINE_LOCATION, Process.myPid(), Process.myUid()) == PackageManager.PERMISSION_GRANTED;
        List<String> candidates = new ArrayList<String>();
        if (android.os.Build.VERSION.SDK_INT >= 31) candidates.add("fused"); // LocationManager.FUSED_PROVIDER
        candidates.add(LocationManager.GPS_PROVIDER);
        candidates.add(LocationManager.NETWORK_PROVIDER);
        candidates.add(LocationManager.PASSIVE_PROVIDER);
        for (String p : candidates) {
            if (LocationManager.GPS_PROVIDER.equals(p) && !fine) continue;
            try {
                if (lm.isProviderEnabled(p)) providers.add(p);
            } catch (RuntimeException ignored) {
            }
        }
        if (providers.isEmpty()) {
            // Location Services off: denied, as iOS answers (only the person's settings can change it).
            cb.answer(failure(1));
            return;
        }
        Location best = null;
        for (String p : providers) {
            try {
                Location l = lm.getLastKnownLocation(p);
                if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
            } catch (RuntimeException ignored) {
            }
        }
        if (maxAge > 0 && best != null && System.currentTimeMillis() - best.getTime() <= maxAge) {
            keep(best);
            cb.answer(success(best));
            return;
        }
        final boolean[] done = new boolean[1];
        final List<LocationListener> listeners = new ArrayList<LocationListener>();
        final Runnable stop = new Runnable() {
            @Override
            public void run() {
                for (LocationListener l : listeners) {
                    try {
                        lm.removeUpdates(l);
                    } catch (RuntimeException ignored) {
                    }
                }
                listeners.clear();
            }
        };
        LocationListener listener = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                if (done[0] || location == null) return;
                done[0] = true;
                stop.run();
                keep(location);
                cb.answer(success(location));
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {
            }

            @Override
            public void onProviderEnabled(String provider) {
            }

            @Override
            public void onProviderDisabled(String provider) {
            }
        };
        // Every active provider at once, the first fix wins: GPS alone can take minutes indoors, and a phone or an
        // emulator may have no network provider (the QA emulator's tile timed out on network alone).
        for (String p : providers) {
            if (LocationManager.PASSIVE_PROVIDER.equals(p)) continue;
            try {
                lm.requestLocationUpdates(p, 0L, 0f, listener, Looper.getMainLooper());
                if (!listeners.contains(listener)) listeners.add(listener);
            } catch (RuntimeException e) {
                Log.w(TAG, "requestLocationUpdates " + p, e);
            }
        }
        if (listeners.isEmpty()) {
            // Only the passive provider: the last fix there is, else unavailable.
            if (best != null) {
                keep(best);
                cb.answer(success(best));
            } else {
                cb.answer(failure(2));
            }
            return;
        }
        final Location known = best;
        Log.i(TAG, "locating: providers " + providers + ", timeout " + timeout + " ms, last known " + (known != null ? (System.currentTimeMillis() - known.getTime()) + " ms old" : "none"));
        main.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (done[0]) return;
                done[0] = true;
                stop.run();
                // No new fix in time: the newest one the phone has (its own timestamp tells its age), as CoreLocation
                // answers on iOS at once; a timeout only when the phone never had one.
                if (known != null) {
                    Log.i(TAG, "no new fix in " + timeout + " ms: the last known one");
                    keep(known);
                    cb.answer(success(known));
                } else {
                    Log.i(TAG, "no fix in " + timeout + " ms: timeout");
                    cb.answer(failure(3));
                }
            }
        }, timeout);
    }

    private void keep(Location l) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        prefs.edit()
                .putString("lat", String.valueOf(l.getLatitude()))
                .putString("lon", String.valueOf(l.getLongitude()))
                .putFloat("accuracy", l.hasAccuracy() ? l.getAccuracy() : 0f)
                .putLong("at", l.getTime())
                .apply();
    }

    /** The last fix any page or Relay itself got ({lat, lon, accuracy, at}), or null. Any thread. */
    public static double[] lastFix(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String lat = prefs.getString("lat", null);
        String lon = prefs.getString("lon", null);
        if (lat == null || lon == null) return null;
        try {
            return new double[] {Double.parseDouble(lat), Double.parseDouble(lon), prefs.getFloat("accuracy", 0f), prefs.getLong("at", 0L)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** A fresh fix for the widgets (Relay's foreground, the widget job): no prompt; {@code done} runs either way. */
    public void refresh(final Runnable done) {
        if (!granted()) {
            if (done != null) main.post(done);
            return;
        }
        JsonObject m = new JsonObject();
        m.addProperty("maximumAge", 120000);
        m.addProperty("timeout", 15000);
        request(m, false, new Callback() {
            @Override
            public void answer(JsonObject head) {
                if (done != null) done.run();
            }
        });
    }

    static JsonObject success(Location l) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", true);
        o.addProperty("latitude", l.getLatitude());
        o.addProperty("longitude", l.getLongitude());
        o.addProperty("accuracy", l.hasAccuracy() ? l.getAccuracy() : 0f);
        if (l.hasAltitude()) o.addProperty("altitude", l.getAltitude());
        else o.add("altitude", com.google.gson.JsonNull.INSTANCE);
        o.add("altitudeAccuracy", com.google.gson.JsonNull.INSTANCE);
        if (l.hasBearing()) o.addProperty("heading", l.getBearing());
        else o.add("heading", com.google.gson.JsonNull.INSTANCE);
        if (l.hasSpeed()) o.addProperty("speed", l.getSpeed());
        else o.add("speed", com.google.gson.JsonNull.INSTANCE);
        o.addProperty("timestamp", l.getTime());
        return o;
    }

    static JsonObject failure(int code) {
        JsonObject o = new JsonObject();
        o.addProperty("ok", false);
        o.addProperty("code", code);
        o.addProperty("error", code == 1 ? "denied" : code == 3 ? "timeout" : "unavailable");
        o.addProperty("message", code == 1 ? "User denied Geolocation" : code == 3 ? "Timeout expired" : "Position unavailable");
        return o;
    }

    private static boolean bool(JsonObject m, String key) {
        try {
            return m != null && m.has(key) && m.get(key).isJsonPrimitive() && m.get(key).getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static long num(JsonObject m, String key, long fallback) {
        try {
            if (m == null || !m.has(key) || !m.get(key).isJsonPrimitive() || !m.get(key).getAsJsonPrimitive().isNumber()) return fallback;
            double v = m.get(key).getAsDouble();
            return Double.isNaN(v) || Double.isInfinite(v) ? fallback : (long) v;
        } catch (RuntimeException e) {
            return fallback;
        }
    }
}
