package org.relaychat.agent;

import com.google.gson.JsonObject;

import org.junit.After;
import org.junit.Test;
import org.relaychat.agent.cloud.CloudJson;
import org.relaychat.agent.cloud.CloudRoutes;
import org.relaychat.agent.cloud.CloudWire;
import org.relaychat.agent.session.AgentHost;
import org.relaychat.agent.session.AgentSession;
import org.relaychat.agent.store.KeyValueStore;
import org.relaychat.agent.wire.AgentCommand;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * The session's side of the cloud hand-off (docs relay-cloud-handoff.md, "The task on the phone while its page is in
 * the cloud"; the plugin's decisions in relay-cloud-wire.md): remote tasks in the pill and the permission count, the
 * commit's released and interrupted commands and the fence on claims, a claim refused routed_elsewhere accepted again,
 * the takeover closing the phone's copy, and Bring back through the cap.
 */
public class CloudSessionTest {
    private final List<Fakes.Device> devices = new ArrayList<Fakes.Device>();
    private int ids;

    private Fakes.Device device(FakePlugin plugin) {
        Fakes.Device d = new Fakes.Device("cloud-" + devices.size(), plugin, new KeyValueStore.Memory(), new KeyValueStore.Memory(),
                Fakes.fastTiming(), null);
        d.session.setOffscreen(true);
        devices.add(d);
        return d;
    }

    @After
    public void tearDown() {
        for (Fakes.Device d : devices) d.session.stop();
    }

    private FakePlugin.Record send(FakePlugin plugin, String task, String action, String args) {
        ids++;
        return plugin.sendTask(String.format("%08d-clod-4ccc-8ddd-%012d", ids, ids), FakePlugin.BOT, task, "T " + task,
                action, args != null ? Fakes.args(args) : null, 20_000);
    }

    private static JsonObject result(final FakePlugin.Record r, long timeoutMs) {
        assertTrue("answered: " + r.id, Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return r.result != null;
            }
        }, timeoutMs));
        return r.resultJson();
    }

    static CloudRoutes routes(String state, String... tasks) {
        StringBuilder t = new StringBuilder();
        for (int i = 0; i < tasks.length; i++) {
            if (i > 0) t.append(',');
            t.append("{\"bot\":\"").append(FakePlugin.BOT).append("\",\"bot_name\":\"Vitalik\",\"task\":\"").append(tasks[i]).append("\",\"title\":\"").append(tasks[i]).append("\"}");
        }
        CloudRoutes r = new CloudRoutes();
        r.replaceAll(Collections.singletonList(CloudWire.Route.decode(CloudJson.parseObject(
                "{\"site\":\"flights.example\",\"state\":\"" + state + "\",\"device\":\"cloud:reliable\",\"epoch\":3,\"tasks\":[" + t + "]}"))));
        return r;
    }

    static AgentSession.CloudTasks tasksOf(final CloudRoutes r) {
        return new AgentSession.CloudTasks() {
            @Override
            public List<CloudRoutes.RemoteTask> remoteTasks() {
                return r.remoteTasks();
            }
        };
    }

    @Test
    public void remoteTasksAreRowsAndKeepTheBotsPermission() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        assertTrue(result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        assertEquals(1, d.ui.asked.get());
        d.session.setCloudTasks(tasksOf(routes("cloud", "flights")));
        assertTrue("a cloud row joins the pill", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                AgentHost.Presence p = d.ui.presence;
                if (p == null) return false;
                for (AgentHost.Presence t : p.tasks) if (t.cloud && t.key.equals(FakePlugin.BOT + "/flights")) return true;
                return false;
            }
        }, 3_000));
        AgentHost.Presence front = d.ui.presence;
        assertFalse("the front row is the phone's own page", front.cloud);
        AgentHost.Presence cloudRow = null;
        for (AgentHost.Presence t : front.tasks) if (t.cloud) cloudRow = t;
        assertEquals("flights.example", cloudRow.host);
        assertEquals("☁ Vitalik · flights · flights.example · in the cloud", cloudRow.text());
        // The phone's page closes: the bot's permission lasts while its task lives in the cloud (no second card).
        assertTrue(result(send(plugin, "a", "close", null), 10_000).get("ok").getAsBoolean());
        assertTrue(result(send(plugin, "b", "open", "{\"url\":\"https://shop.example/b\"}"), 10_000).get("ok").getAsBoolean());
        assertEquals("no second permission card", 1, d.ui.asked.get());
    }

    @Test
    public void commitReleasesQueuedNamesTheRunningAndFencesClaims() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        assertTrue(result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        FakePlugin.Record running = send(plugin, "a", "wait", "{\"seconds\":2}");
        final FakePlugin.Record queued = send(plugin, "a", "snapshot", null);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "claimed".equals(queued.state);
            }
        }, 3_000));
        Thread.sleep(200);
        List<AgentSession.CloudFacts> facts = d.session.cloudFacts();
        assertEquals(1, facts.size());
        assertTrue(facts.get(0).livePage);
        assertTrue(facts.get(0).busy);
        AgentSession.CloudCommitParts parts = d.session.cloudCommit(Collections.singletonList(FakePlugin.BOT + "/a"));
        // Allowed once (not Always Allow), no site grant: the eval grant rides the commit, untrusted and with no origins.
        CloudWire.EvalGrant grant = parts.eval.get(FakePlugin.BOT + "/a");
        assertNotNull(grant);
        assertFalse(grant.trusted);
        assertTrue(grant.origins.isEmpty());
        assertEquals(Collections.singletonList(queued.id), parts.released);
        assertEquals(1, parts.interrupted.size());
        assertEquals(running.id, parts.interrupted.get(0)[0]);
        assertEquals("executing", parts.interrupted.get(0)[1]);
        assertTrue(d.session.cloudFacts().get(0).fenced);
        // A command of the committed task is the plugin's to hold: the device does not claim it.
        FakePlugin.Record late = send(plugin, "a", "snapshot", null);
        Thread.sleep(600);
        assertTrue(late.requests.toString(), late.requests.isEmpty());
        assertNull("the released command got no result from the phone", queued.result);
        // Un-fenced: commands are claimed again, the released one too when the plugin publishes it again.
        d.session.cloudUnfence(Collections.singletonList(FakePlugin.BOT + "/a"));
        Thread.sleep(100);
        plugin.publish(AgentCommand.COMMAND_EVENT, plugin.commandEvents.get(queued.id));
        JsonObject res = result(queued, 10_000);
        assertTrue(res.toString(), res.get("ok").getAsBoolean());
        FakePlugin.Record again = send(plugin, "a", "snapshot", null);
        assertTrue(result(again, 10_000).get("ok").getAsBoolean());
    }

    @Test
    public void theCommitCarriesTheBotsEvalGrant() {
        // A site grant ("Allow on This Site") of a bot allowed once.
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        d.ui.evalAnswer = AgentHost.EvalAnswer.SITE;
        assertTrue(result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        JsonObject ev = result(send(plugin, "a", "eval", "{\"code\":\"return 1\",\"purpose\":\"p\"}"), 10_000);
        assertTrue(ev.toString(), ev.get("ok").getAsBoolean());
        AgentSession.CloudCommitParts parts = d.session.cloudCommit(Collections.singletonList(FakePlugin.BOT + "/a"));
        CloudWire.EvalGrant grant = parts.eval.get(FakePlugin.BOT + "/a");
        assertFalse(grant.trusted);
        assertEquals(Collections.singletonList("https://shop.example"), grant.origins);

        // Always Allow: trusted while the bot holds its page.
        FakePlugin plugin2 = new FakePlugin();
        Fakes.Device d2 = device(plugin2);
        d2.ui.answer = AgentHost.ConsentAnswer.ALWAYS;
        assertTrue(result(send(plugin2, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        CloudWire.EvalGrant trusted = d2.session.cloudCommit(Collections.singletonList(FakePlugin.BOT + "/a")).eval.get(FakePlugin.BOT + "/a");
        assertTrue(trusted.trusted);
        // The body the plugin gets.
        java.util.Map<String, List<CloudWire.CommitTask>> sites = new java.util.LinkedHashMap<String, List<CloudWire.CommitTask>>();
        sites.put("shop.example", Collections.singletonList(new CloudWire.CommitTask(FakePlugin.BOT, "a", "T a", "https://shop.example/a", grant)));
        JsonObject task = CloudWire.commitRequest("d", 1, sites, null, null).getAsJsonArray("sites").get(0).getAsJsonObject()
                .getAsJsonArray("tasks").get(0).getAsJsonObject();
        assertEquals("{\"trusted\":false,\"origins\":[\"https://shop.example\"]}", task.get("eval").toString());
    }

    @Test
    public void aFailedCommitPutsTheReleasedCommandsBack() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        assertTrue(result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        final FakePlugin.Record running = send(plugin, "a", "wait", "{\"seconds\":2}");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "claimed".equals(running.state);
            }
        }, 3_000));
        Thread.sleep(300);
        final FakePlugin.Record queued = send(plugin, "a", "snapshot", null);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "claimed".equals(queued.state);
            }
        }, 3_000));
        Thread.sleep(200);
        AgentSession.CloudCommitParts parts = d.session.cloudCommit(Collections.singletonList(FakePlugin.BOT + "/a"));
        assertEquals(Collections.singletonList(queued.id), parts.released);
        // The commit request got no answer: the queue comes back, the task takes its commands, the id is seen again.
        d.session.cloudCommitAnswered(Collections.singletonList(FakePlugin.BOT + "/a"), false);
        JsonObject res = result(queued, 10_000);
        assertTrue(res.toString(), res.get("ok").getAsBoolean());
        assertTrue(result(running, 5_000).get("ok").getAsBoolean());
        assertFalse(d.session.cloudFacts().get(0).fenced);
        // A landed commit keeps them the plugin's (nothing comes back).
        final FakePlugin.Record q2 = send(plugin, "a", "wait", "{\"seconds\":3}");
        // q3 only once q2 runs (claims go on a lane of three threads: sent together, q3 could be queued first).
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "claimed".equals(q2.state);
            }
        }, 3_000));
        Thread.sleep(300);
        final FakePlugin.Record q3 = send(plugin, "a", "snapshot", null);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return !"sent".equals(q3.state) && q2.result == null;
            }
        }, 3_000));
        Thread.sleep(200);
        assertNull("still queued behind the wait", q3.result);
        AgentSession.CloudCommitParts landed = d.session.cloudCommit(Collections.singletonList(FakePlugin.BOT + "/a"));
        assertEquals(Collections.singletonList(q3.id), landed.released);
        d.session.cloudCommitAnswered(Collections.singletonList(FakePlugin.BOT + "/a"), true);
        Thread.sleep(3_500);
        assertNull("a released command of a landed commit is not run here: " + (q3.result != null ? q3.resultJson() : null), q3.result);
    }

    @Test
    public void theAllowedBotsFollowAllowAndStop() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        final List<List<String>> sent = java.util.Collections.synchronizedList(new ArrayList<List<String>>());
        final List<List<String>> tasksSent = java.util.Collections.synchronizedList(new ArrayList<List<String>>());
        d.session.setCloudAllowedBotsListener(new AgentSession.CloudAllowedBotsListener() {
            @Override
            public void allowedBotsChanged(List<String> bots, List<String> continueTasks, List<String> trusted) {
                sent.add(bots);
                tasksSent.add(continueTasks);
            }
        });
        assertTrue(result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return !sent.isEmpty() && sent.get(sent.size() - 1).equals(Collections.singletonList(FakePlugin.BOT));
            }
        }, 3_000));
        assertEquals(Collections.singletonList(FakePlugin.BOT), d.session.cloudAllowedBots());
        // The consent model: Stop on one of two tasks makes the bot ask before a new task (it leaves allowed_bots), and
        // its other task goes on (continue_tasks).
        assertTrue(result(send(plugin, "b", "open", "{\"url\":\"https://shop.example/b\"}"), 10_000).get("ok").getAsBoolean());
        d.session.stopTask(FakePlugin.BOT + "/a", false);
        Thread.sleep(300);
        assertEquals(Collections.<String>emptyList(), d.session.cloudAllowedBots());
        assertEquals(Collections.singletonList(FakePlugin.BOT + "/b"), d.session.cloudContinueTasks());
        // A task in the cloud goes on too; it never re-allows its bot.
        d.session.setCloudTasks(tasksOf(routes("cloud", "flights")));
        Thread.sleep(300);
        assertEquals(Collections.<String>emptyList(), d.session.cloudAllowedBots());
        assertEquals(java.util.Arrays.asList(FakePlugin.BOT + "/b", FakePlugin.BOT + "/flights"), d.session.cloudContinueTasks());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return !tasksSent.isEmpty() && tasksSent.get(tasksSent.size() - 1).size() == 2;
            }
        }, 3_000));
        d.session.stopTask(FakePlugin.BOT + "/b", false);
        d.session.setCloudTasks(tasksOf(new CloudRoutes()));
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return !tasksSent.isEmpty() && tasksSent.get(tasksSent.size() - 1).isEmpty();
            }
        }, 3_000));
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return !sent.isEmpty() && sent.get(sent.size() - 1).isEmpty();
            }
        }, 3_000));
    }

    @Test
    public void aTaskBroughtBackGoesOnButItsBotIsNotReallowedForNewTasks() throws Exception {
        // A relaunch: the bot was never allowed in this process; its task is in the cloud.
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        d.session.setCloudTasks(tasksOf(routes("cloud", "flights")));
        Thread.sleep(300);
        assertEquals("a remote task does not re-allow its bot", Collections.<String>emptyList(), d.session.cloudAllowedBots());
        String[] why = new String[1];
        assertNotNull(why[0], d.session.cloudAdopt(FakePlugin.BOT, "flights", "flights", "Vitalik", FakePlugin.CHANNEL, "about:blank", why));
        d.session.cloudRestoring(FakePlugin.BOT + "/flights", false);
        d.session.setCloudTasks(tasksOf(new CloudRoutes()));
        JsonObject res = result(send(plugin, "flights", "snapshot", null), 10_000);
        assertTrue(res.toString(), res.get("ok").getAsBoolean());
        assertEquals("the task went on without a card", 0, d.ui.asked.get());
        assertTrue(result(send(plugin, "other", "open", "{\"url\":\"https://shop.example/o\"}"), 10_000).get("ok").getAsBoolean());
        assertEquals("a new task of the bot asks", 1, d.ui.asked.get());
    }

    @Test
    public void aCommandBeforeItsPageIsBackWaitsForIt() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        d.session.setCloudTasks(tasksOf(routes("cloud", "flights")));
        // The route turned phone: the task exists with its gate up before the mailbox is read.
        d.session.cloudPrepare(FakePlugin.BOT, "flights", "flights", "Vitalik", FakePlugin.CHANNEL);
        FakePlugin.Record r = send(plugin, "flights", "snapshot", null);
        Thread.sleep(800);
        assertNull("waits for the page and its state", r.result);
        String[] why = new String[1];
        assertNotNull(why[0], d.session.cloudAdopt(FakePlugin.BOT, "flights", "flights", "Vitalik", FakePlugin.CHANNEL, "about:blank", why));
        d.session.cloudRestoring(FakePlugin.BOT + "/flights", false);
        d.session.setCloudTasks(tasksOf(new CloudRoutes()));
        JsonObject res = result(r, 10_000);
        assertTrue(res.toString(), res.get("ok").getAsBoolean());
    }

    @Test
    public void commandsSkippedDuringARefusedCommitAreClaimedAfterAll() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        assertTrue(result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        d.session.cloudCommit(Collections.singletonList(FakePlugin.BOT + "/a"));
        // The commit is in flight: a command of the task is not claimed (the plugin would hold it).
        FakePlugin.Record skipped = send(plugin, "a", "snapshot", null);
        Thread.sleep(400);
        assertTrue(skipped.requests.isEmpty());
        // The plugin answered, but refused the site: it stays here, and the skipped command is claimed after all.
        d.session.cloudCommitAnswered(Collections.singletonList(FakePlugin.BOT + "/a"), true);
        d.session.cloudUnfence(Collections.singletonList(FakePlugin.BOT + "/a"));
        JsonObject res = result(skipped, 10_000);
        assertTrue(res.toString(), res.get("ok").getAsBoolean());
    }

    @Test
    public void commandsOfAPageUnderRestoreWaitForIt() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        d.session.setCloudTasks(tasksOf(routes("cloud", "flights"))); // the bot keeps its permission while in the cloud
        String[] why = new String[1];
        assertNotNull(why[0], d.session.cloudAdopt(FakePlugin.BOT, "flights", "flights", "Vitalik", FakePlugin.CHANNEL, "about:blank", why));
        d.session.setCloudTasks(tasksOf(new CloudRoutes()));
        FakePlugin.Record r = send(plugin, "flights", "snapshot", null);
        Thread.sleep(800);
        assertNull("waits while the cloud's state is applied", r.result);
        d.session.cloudRestoring(FakePlugin.BOT + "/flights", false);
        JsonObject res = result(r, 10_000);
        assertTrue(res.toString(), res.get("ok").getAsBoolean());
    }

    @Test
    public void aClaimRefusedRoutedElsewhereIsAcceptedWhenPublishedAgain() {
        FakePlugin plugin = new FakePlugin();
        device(plugin);
        plugin.routedElsewhere = true;
        final FakePlugin.Record r = send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return !r.requests.isEmpty();
            }
        }, 3_000));
        plugin.routedElsewhere = false;
        try {
            Thread.sleep(200);
        } catch (InterruptedException ignore) {
        }
        plugin.publish(AgentCommand.COMMAND_EVENT, plugin.commandEvents.get(r.id));
        JsonObject res = result(r, 10_000);
        assertTrue(res.toString(), res.get("ok").getAsBoolean());
    }

    @Test
    public void aHandOverMadeInTheCloudIsShownAfterBringBackAndEndedOnThePlugin() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        String[] why = new String[1];
        AgentHost.BrowserPage back = d.session.cloudAdopt(FakePlugin.BOT, "flights", "flights", "Vitalik", FakePlugin.CHANNEL, "about:blank", why);
        assertNotNull(why[0], back);
        assertTrue(d.session.cloudHandOver(FakePlugin.BOT + "/flights", "ho-cloud-1", "Vitalik", FakePlugin.CHANNEL, "Sign in to the airline"));
        assertNotNull("the request card is on the restored page", d.ui.card);
        assertEquals("Sign in to the airline", d.ui.card.message);
        assertTrue(d.ui.card.declinable);
        JsonObject row = null;
        for (com.google.gson.JsonElement e : d.session.debugState().getAsJsonArray("tasks")) {
            if (e.getAsJsonObject().get("key").getAsString().equals(FakePlugin.BOT + "/flights")) row = e.getAsJsonObject();
        }
        assertNotNull(row);
        assertEquals("ho-cloud-1", row.get("handOverId").getAsString());
        assertTrue(row.get("personHas").getAsBoolean());
        // The same hand-over again (a route event repeats it): no second card.
        assertTrue(d.session.cloudHandOver(FakePlugin.BOT + "/flights", "ho-cloud-1", "Vitalik", FakePlugin.CHANNEL, "Sign in to the airline"));
        // Done ends it on the plugin, as a hand-over made on the phone.
        assertTrue(d.session.finishHandOver(FakePlugin.BOT + "/flights"));
        final FakePlugin p = plugin;
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return "done".equals(p.handoverEnds.get("ho-cloud-1"));
            }
        }, 5_000));
        assertNull(d.ui.card);
        // A task with no page here gets no card.
        assertFalse(d.session.cloudHandOver(FakePlugin.BOT + "/other", "ho-cloud-2", "Vitalik", FakePlugin.CHANNEL, null));
    }

    @Test
    public void takeoverClosesThePhonesCopyAndBringBackGoesThroughTheCap() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        assertTrue(result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        final Fakes.Page page = d.screens.taskPages.get(FakePlugin.BOT + "/a");
        d.session.setCloudTasks(tasksOf(routes("cloud", "a")));
        d.session.cloudRelease(FakePlugin.BOT + "/a");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return page.closed > 0;
            }
        }, 3_000));
        assertTrue(d.session.cloudFacts().isEmpty());
        // Bring back: a page on the stage again, the bot still allowed.
        String[] why = new String[1];
        AgentHost.BrowserPage back = d.session.cloudAdopt(FakePlugin.BOT, "a", "flights", "Vitalik", FakePlugin.CHANNEL, "about:blank", why);
        assertNotNull(why[0], back);
        assertEquals(2, d.screens.agentOpened.get());
        d.session.cloudRestoring(FakePlugin.BOT + "/a", false); // the host applied the cloud's state
        d.session.setCloudTasks(tasksOf(new CloudRoutes()));
        JsonObject snap = result(send(plugin, "a", "snapshot", null), 10_000);
        assertTrue(snap.toString(), snap.get("ok").getAsBoolean());
        assertEquals("no second card after Bring back", 1, d.ui.asked.get());
    }

    @Test
    public void aTaskBroughtBackKnowsItsPagesAddressBeforeAnyCommand() throws Exception {
        // A relaunch: the task comes back from the cloud on a blank stage page and the take-back loads its page (no
        // command does). Its address (the site the hand-off matches it by) must be known once the restore ends, or a
        // later takeover of the site would not close its phone page.
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        d.session.setCloudTasks(tasksOf(routes("cloud", "gitea")));
        String[] why = new String[1];
        AgentHost.BrowserPage back = d.session.cloudAdopt(FakePlugin.BOT, "gitea", "gitea", "Vitalik", FakePlugin.CHANNEL, "about:blank", why);
        assertNotNull(why[0], back);
        ((Fakes.Page) back).runtime.url = "http://gitea.127.0.0.1.sslip.io:8981/ch-alice/handoff-test"; // the take-back's load
        d.session.cloudRestoring(FakePlugin.BOT + "/gitea", false);
        List<AgentSession.CloudFacts> facts = d.session.cloudFacts();
        assertEquals(1, facts.size());
        assertEquals("http://gitea.127.0.0.1.sslip.io:8981/ch-alice/handoff-test", facts.get(0).url);
    }

    @Test
    public void aRestoreGateLiftedOnATaskWhosePageNeverCameBackEndsIt() throws Exception {
        // The task was gated before the mailbox was read, then not reopened (it ended in the cloud): it must not linger.
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        d.session.cloudPrepare(FakePlugin.BOT, "kc", "kc", "Vitalik", FakePlugin.CHANNEL);
        assertTrue(hasTask(d, FakePlugin.BOT + "/kc"));
        d.session.cloudRestoring(FakePlugin.BOT + "/kc", false);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return !hasTask(d, FakePlugin.BOT + "/kc");
            }
        }, 3_000));
    }

    static boolean hasTask(Fakes.Device d, String key) {
        for (com.google.gson.JsonElement e : d.session.debugState().getAsJsonArray("tasks")) {
            if (e.getAsJsonObject().get("key").getAsString().equals(key)) return true;
        }
        return false;
    }

    @Test
    public void theBotsCloseSendsTheLastStateWhileThePageLivesAndBeforeItAnswers() throws Exception {
        // The pcp after-check rotates a token and the bot closes the page; the runner may end Relay right after the close
        // answers: the hand-off's flush must run before that answer, while the page still lives.
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        assertTrue(result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        final java.util.concurrent.atomic.AtomicReference<FakePlugin.Record> closeRec = new java.util.concurrent.atomic.AtomicReference<FakePlugin.Record>();
        final List<String> seen = Collections.synchronizedList(new ArrayList<String>());
        d.session.setCloudPageClosing(new AgentSession.CloudPageClosing() {
            @Override
            public void beforeClose(String key, AgentHost.BrowserPage page) {
                for (int i = 0; i < 50 && closeRec.get() == null; i++) {
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                try {
                    Thread.sleep(300); // the flush takes a while: the bot waits
                } catch (InterruptedException e) {
                    return;
                }
                FakePlugin.Record r = closeRec.get();
                seen.add(key + " open=" + (((Fakes.Page) page).closed == 0) + " answered=" + (r != null && r.result != null));
            }
        });
        closeRec.set(send(plugin, "a", "close", null));
        assertTrue(result(closeRec.get(), 10_000).get("ok").getAsBoolean());
        assertEquals(Collections.singletonList(FakePlugin.BOT + "/a open=true answered=false"), seen);
        assertTrue(((Fakes.Page) d.screens.agent).closed > 0);
    }
}
