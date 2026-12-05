package org.relaychat.agent.relevance;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.junit.Test;
import org.relaychat.agent.apps.FileStore;
import org.relaychat.agent.apps.ManualClock;
import org.relaychat.agent.apps.Util;
import org.relaychat.agent.hub.HubWidget;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * The lock order (review M1): the store and the person tell their listeners only after releasing their own locks, and
 * the Hub provider's judge never takes the engine's lock. Threads hammer the store and the person (the apps lane:
 * impressions, page events, synced choices) against evaluate (the tab) and the Hub provider (judge under a stand-in for
 * HubStore's lock, sync on the Hub lane), with the engine's listener taking the engine's lock as in the app. A deadlock
 * fails the test within its timeout instead of hanging it.
 */
public class RelevanceConcurrencyTest {
    static final long T0 = 1_796_450_400_000L;

    @Test(timeout = 60_000)
    public void noDeadlockBetweenTheLanesTheTabAndTheHub() throws Exception {
        FileStore.Memory files = new FileStore.Memory();
        ManualClock clock = new ManualClock(T0);
        final RelevanceStore store = new RelevanceStore(files, "acc", "phone", clock);
        final RelevancePerson person = new RelevancePerson(files, "acc", clock, TimeZone.getTimeZone("Europe/Moscow"));
        final RelevanceEngine engine = new RelevanceEngine(store, person, null, clock, files, "acc");
        final AtomicInteger heard = new AtomicInteger();
        engine.setListener(new RelevanceEngine.Listener() {
            @Override
            public void changed(String surface, Set<String> targets) {
                synchronized (engine) { // as the app's listener may: it reads the engine again
                    heard.incrementAndGet();
                }
            }
        });
        engine.setLock("coach", RelevanceSpec.Lock.parse(Util.utf8(RelevanceEngineTest.WATER)));
        final RelevanceEngine.Target water = RelevanceEngineTest.water();
        final Object hubStoreLock = new Object();
        final ExecutorService hubLane = Executors.newSingleThreadExecutor();
        final RelevanceHubProvider provider = new RelevanceHubProvider(engine);
        provider.setAsync(hubLane, new Runnable() {
            @Override
            public void run() {
                synchronized (hubStoreLock) { // the Hub's listener reads its store
                    heard.incrementAndGet();
                }
            }
        });
        final HubWidget hub = HubWidget.fromJson(JsonParser.parseString("{\"id\":\"w\",\"bot\":\"abcdefghijklmnopqrstuvwxyz\",\"slug\":\"notes\","
                + "\"relevance\":{\"v\":1,\"rules\":[{\"id\":\"r\",\"when\":[\">\",[\"var\",\"now\"],0],\"priority\":60}]}}").getAsJsonObject());

        final AtomicBoolean stop = new AtomicBoolean();
        final ConcurrentLinkedQueue<Throwable> errors = new ConcurrentLinkedQueue<Throwable>();
        final CountDownLatch done = new CountDownLatch(5);
        List<Thread> threads = new ArrayList<Thread>();
        threads.add(worker("apps-lane", stop, errors, done, new Runnable() {
            int i;

            @Override
            public void run() {
                store.recordSeen("coach", "water");
                store.recordUsed("coach", "water", "tap");
                if (++i % 5 == 0) store.append("coach", "drank", null, null);
                store.putState("coach", "k", new com.google.gson.JsonPrimitive(i));
            }
        }));
        threads.add(worker("person", stop, errors, done, new Runnable() {
            int i;

            @Override
            public void run() {
                if (++i % 2 == 0) person.snooze(water.key, T0 + 3_600_000);
                else person.endSnooze(water.key);
                JsonObject p = JsonParser.parseString("{\"targets\":{\"" + water.key + "\":{\"show_less\":" + (i % 3) + ",\"t\":" + (T0 + i) + "}}}").getAsJsonObject();
                person.mergeFull(p);
                person.pin("apps", water.key);
                person.unpin("apps", water.key);
            }
        }));
        threads.add(worker("tab", stop, errors, done, new Runnable() {
            @Override
            public void run() {
                Map<String, Relex.Verdict> v = engine.evaluate(Arrays.asList(water), "apps");
                if (v.get(water.key) == null) throw new AssertionError("no verdict");
            }
        }));
        threads.add(worker("hub-ui", stop, errors, done, new Runnable() {
            @Override
            public void run() {
                synchronized (hubStoreLock) { // HubStore.tiles() asks the provider under its lock
                    provider.judge(hub, T0);
                }
            }
        }));
        threads.add(worker("hub-lane", stop, errors, done, new Runnable() {
            @Override
            public void run() {
                provider.sync(Arrays.asList(hub));
                engine.tick();
            }
        }));
        for (Thread t : threads) t.start();
        Thread.sleep(2_000);
        stop.set(true);
        if (!done.await(20, TimeUnit.SECONDS)) {
            StringBuilder dump = new StringBuilder();
            for (ThreadInfo ti : ManagementFactory.getThreadMXBean().dumpAllThreads(true, true)) dump.append(ti);
            throw new AssertionError("deadlock: the workers did not finish\\n" + dump);
        }
        hubLane.shutdown();
        assertTrue(hubLane.awaitTermination(10, TimeUnit.SECONDS));
        assertTrue(errors.toString(), errors.isEmpty());
        assertTrue(heard.get() > 0);
        long[] deadlocked = ManagementFactory.getThreadMXBean().findDeadlockedThreads();
        assertEquals(null, deadlocked == null ? null : Arrays.toString(deadlocked));
    }

    static Thread worker(String name, final AtomicBoolean stop, final ConcurrentLinkedQueue<Throwable> errors, final CountDownLatch done,
                         final Runnable step) {
        return new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    while (!stop.get()) step.run();
                } catch (Throwable t) {
                    errors.add(t);
                } finally {
                    done.countDown();
                }
            }
        }, name);
    }
}
