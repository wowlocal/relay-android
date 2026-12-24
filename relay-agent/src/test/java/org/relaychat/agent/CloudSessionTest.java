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
    public void theReportsGrantsAreTheCommitsEvalGrants() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        d.ui.evalAnswer = AgentHost.EvalAnswer.SITE;
        assertTrue(result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        assertTrue(result(send(plugin, "a", "eval", "{\"code\":\"return 1\",\"purpose\":\"p\"}"), 10_000).get("ok").getAsBoolean());
        java.util.Map<String, CloudWire.EvalGrant> grants = d.session.cloudGrants();
        CloudWire.EvalGrant commit = d.session.cloudCommit(Collections.singletonList(FakePlugin.BOT + "/a")).eval.get(FakePlugin.BOT + "/a");
        assertEquals(commit, grants.get(FakePlugin.BOT));
        assertEquals(Collections.singletonList("https://shop.example"), grants.get(FakePlugin.BOT).origins);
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
            public void allowedBotsChanged(List<String> bots, List<String> continueTasks) {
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
        assertTrue("handoff must discard the watched tab instead of keeping a personal copy", page.transferred);
        assertEquals(Boolean.FALSE, page.closedFrozen);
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
    // MARK: Cloud-first (docs/relay-cloud-first.md in the iOS repo): the return after the person's part

    /** The host's return, recorded: the test answers it. */
    @Test
    public void firstOpenWaitsForConsentAndOnlyCloudNavigates() {
        FakePlugin plugin = new FakePlugin();
        plugin.consentStarts.add(425);
        plugin.consentStarts.add(204);
        final Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        FakePlugin.Record r = send(plugin, "a", "open", "{\"url\":\"https://shop.example/once\"}");
        assertTrue(Fakes.await(() -> plugin.consentStarts.isEmpty(), 5000));
        d.session.setCloudTasks(tasksOf(routes("cloud", "a")));
        assertTrue(Fakes.await(() -> d.session.debugState().getAsJsonArray("tasks").size() == 0, 5000));
        assertEquals(1, d.ui.asked.get());
        assertEquals(0, d.screens.agentOpened.get());
        assertEquals(0, ret.calls.get());
        assertNull("only the cloud answers", r.result);
        assertTrue(d.session.cloudAllowedBots().contains(FakePlugin.BOT));
    }

    @Test
    public void deniedConsentNeverRequestsACloudStart() {
        FakePlugin plugin = new FakePlugin();
        plugin.consentStarts.add(204);
        Fakes.Device d = device(plugin);
        d.session.setCloudReturn(new FakeReturn());
        d.ui.answer = AgentHost.ConsentAnswer.DENY;
        JsonObject r = result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/once\"}"), 5000);
        assertEquals("denied", r.get("error").getAsString());
        assertEquals(1, plugin.consentStarts.size());
        assertEquals(0, d.screens.agentOpened.get());
    }

    @Test
    public void localOpenOnlyAfterAnUnambiguousCloudRefusal() {
        for (boolean ambiguous : new boolean[]{true, false}) {
            FakePlugin plugin = new FakePlugin();
            if (ambiguous) plugin.consentStarts.add(503);
            plugin.consentStarts.add(412);
            Fakes.Device d = device(plugin);
            FakeReturn ret = new FakeReturn();
            d.session.setCloudReturn(ret);
            JsonObject r = result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/once\"}"), 5000);
            assertEquals(!ambiguous, r.get("ok").getAsBoolean());
            assertTrue(plugin.consentStarts.isEmpty());
            assertEquals(ambiguous ? 0 : 1, d.screens.agentOpened.get());
            assertEquals(0, ret.calls.get());
        }
    }

    @org.junit.Test
    public void transferBarSeparatesUploadFromCloudVerification() {
        for (int percent : new int[]{-1, 0, 76, 100}) {
            AgentHost.BarState bar = new AgentHost.BarState("Agent", "cloud_returning", "", "", 0, null,
                    false, false, org.relaychat.agent.browserkit.AgentLanguage.EN, "", false, percent);
            assertEquals(Integer.valueOf(percent), bar.uploadPercent);
            assertEquals(percent < 0 ? "Preparing tab…" : percent == 100 ? "Verifying session…" :
                    "Uploading · " + percent + "%", bar.title());
        }
        AgentHost.BarState failed = new AgentHost.BarState("Agent", "cloud_failed", "", "", 0, null,
                false, false, org.relaychat.agent.browserkit.AgentLanguage.EN, "", false, 100);
        assertNull(failed.uploadPercent);
    }

    static final class FakeReturn implements AgentSession.CloudReturn {
        volatile boolean on = true;
        volatile String key;
        volatile String note;
        volatile boolean byAgent;
        volatile AgentSession.ReturnOutcome done;
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public boolean cloudFirst() {
            return on;
        }

        @Override
        public boolean shouldReturn(String key, String url) {
            return on;
        }

        @Override
        public void returnToCloud(String key, String note, boolean byAgent, org.relaychat.agent.browserkit.AgentLanguage lang, AgentSession.ReturnOutcome done) {
            this.key = key;
            this.note = note;
            this.byAgent = byAgent;
            calls.incrementAndGet();
            this.done = done;
        }

        void awaitCall() {
            assertTrue("the return was asked", Fakes.await(new Fakes.Condition() {
                @Override
                public boolean holds() {
                    return done != null;
                }
            }, 5_000));
        }
    }

    private String handOver(FakePlugin plugin, final Fakes.Device d, String args) {
        assertTrue(result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        FakePlugin.Record h = send(plugin, "a", "hand_over", args);
        JsonObject r = result(h, 10_000);
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                for (AgentSession.CloudFacts f : d.session.cloudFacts()) if (f.key.equals(FakePlugin.BOT + "/a") && f.personHasPage) return true;
                return false;
            }
        }, 3_000));
        return h.id;
    }

    private static boolean ended(final FakePlugin plugin, final String id, final String state, long ms) {
        return Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return state.equals(plugin.handoverEnds.get(id));
            }
        }, ms);
    }

    @Test
    public void destinationChangeNeverLetsAnExplicitCloudButtonResumeHere() {
        FakePlugin plugin = new FakePlugin();
        Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        String id = handOver(plugin, d, "{\"reason\":\"sign in\"}");
        ret.on = false;
        String key = FakePlugin.BOT + "/a";
        assertTrue(d.session.finishHandOver(key));
        assertNull(plugin.handoverEnds.get(id));
        assertEquals("person_in_control", result(send(plugin, "a", "snapshot", null), 5_000).get("error").getAsString());
        assertTrue(d.session.decideCloudReturn(key,true));
        assertTrue(ended(plugin,id,"done",3000));
    }

    @Test
    public void doneKeepsPersonControlUntilTheCloudOwnsTheTask() throws Exception {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        String id = handOver(plugin, d, "{\"reason\":\"sign in\",\"done_url\":\"https://shop.example/done\"}");
        for (AgentSession.CloudFacts f : d.session.cloudFacts()) if (f.key.equals(FakePlugin.BOT + "/a")) assertEquals("https://shop.example/done", f.doneUrl);
        assertTrue(d.session.finishHandOver(FakePlugin.BOT + "/a"));
        ret.awaitCall();
        assertEquals(FakePlugin.BOT + "/a", ret.key);
        assertTrue(ret.note, ret.note.contains("tapped Done"));
        assertFalse(ret.byAgent);
        assertTrue(d.session.cloudFacts().get(0).returning);
        assertFalse("a double tap must not start another return", d.session.finishHandOver(ret.key));
        assertFalse("local opt-in only after a failure", d.session.decideCloudReturn(ret.key, true));
        assertTrue("the person still holds the page", d.session.cloudFacts().get(0).personHasPage);
        JsonObject blocked = result(send(plugin, "a", "snapshot", null), 5_000);
        assertEquals(blocked.toString(), "person_in_control", blocked.get("error").getAsString());
        assertNull("no early wake", plugin.handoverEnds.get(id));
        ret.done.done(AgentSession.ReturnOutcome.LANDED, null);
        assertTrue(ended(plugin, id, "done", 3_000));
        assertFalse(plugin.handoverBodies.get(id), plugin.handoverBodies.get(id).contains("auto"));
        assertEquals("one return", 1, ret.calls.get());
    }

    @Test
    public void failedReturnRequiresExplicitLocalChoice() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        String id = handOver(plugin, d, "{\"reason\":\"sign in\"}");
        assertTrue(d.session.finishHandOver(FakePlugin.BOT + "/a"));
        ret.awaitCall();
        ret.done.done(AgentSession.ReturnOutcome.FAILED, null);
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                return !d.session.cloudFacts().get(0).returning;
            }
        }, 3_000));
        assertNull(plugin.handoverEnds.get(id));
        assertEquals("person_in_control", result(send(plugin, "a", "snapshot", null), 5_000).get("error").getAsString());
        assertFalse(d.session.decideCloudReturn("another/page", true));
        assertTrue(d.session.decideCloudReturn(ret.key, true));
        assertFalse(d.session.decideCloudReturn(ret.key, true));
        assertTrue(ended(plugin, id, "done", 3_000));
        assertTrue(Fakes.await(() -> !d.session.cloudFacts().get(0).personHasPage, 3000));
        assertTrue(result(send(plugin, "a", "snapshot", null), 10_000).get("ok").getAsBoolean());
        assertTrue("the row says why", Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                AgentHost.Presence p = d.ui.presence;
                return p != null && "cloud_unavailable".equals(p.cloudNote);
            }
        }, 3_000));
    }

    @Test
    public void rejectedLocalChoiceLeavesTheWaitAndSourceIntact() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        String id = handOver(plugin, d, "{\"reason\":\"sign in\"}");
        assertTrue(d.session.finishHandOver(FakePlugin.BOT + "/a"));
        ret.awaitCall();
        ret.done.done(AgentSession.ReturnOutcome.FAILED, null);
        assertTrue(Fakes.await(() -> !d.session.cloudFacts().get(0).returning, 3000));
        plugin.handoverEndStatus = 409;
        assertTrue(d.session.decideCloudReturn(ret.key, true));
        assertTrue(Fakes.await(() -> plugin.handoverBodies.containsKey(id)
                && !d.session.cloudFacts().get(0).returning, 3000));
        assertTrue(d.session.cloudFacts().get(0).personHasPage);
        assertNull(plugin.handoverEnds.get(id));
        assertEquals("person_in_control", result(send(plugin, "a", "snapshot", null), 5000).get("error").getAsString());
        plugin.handoverEndStatus = 0;
        assertTrue(d.session.decideCloudReturn(ret.key, true));
        assertTrue(ended(plugin, id, "done", 3000));
        assertTrue(Fakes.await(() -> !d.session.cloudFacts().get(0).personHasPage, 3000));
    }

    @Test
    public void doneUrlEndsTheHandOverByItself() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        String id = handOver(plugin, d, "{\"reason\":\"sign in\",\"done_url\":\"https://shop.example/account/*\"}");
        d.session.cloudDoneUrlReached(FakePlugin.BOT + "/a", "https://shop.example/login");
        d.session.cloudDoneUrlReached(FakePlugin.BOT + "/a", "*");
        try {
            Thread.sleep(300);
        } catch (InterruptedException ignore) {
        }
        assertNull("another address does nothing", ret.done);
        d.session.cloudDoneUrlReached(FakePlugin.BOT + "/a", "https://shop.example/account/home");
        ret.awaitCall();
        assertTrue(ret.note, ret.note.contains("done_url"));
        ret.done.done(AgentSession.ReturnOutcome.LANDED, null);
        assertTrue(ended(plugin, id, "done", 3_000));
        assertTrue(plugin.handoverBodies.get(id), plugin.handoverBodies.get(id).contains("\"auto\":\"done_url\""));
    }

    @Test
    public void takeBackEndsTheHandOverAndAnswersOnceCommitted() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        String id = handOver(plugin, d, "{\"reason\":\"sign in\"}");
        FakePlugin.Record take = send(plugin, "a", "take_back", null);
        ret.awaitCall();
        assertTrue(ret.byAgent);
        assertNull("answered once the commit is", take.result);
        ret.done.done(AgentSession.ReturnOutcome.LANDED, null);
        JsonObject r = result(take, 5_000);
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("cloud", r.get("moved_to").getAsString());
        assertTrue(ended(plugin, id, "done", 3_000));
        assertTrue(plugin.handoverBodies.get(id), plugin.handoverBodies.get(id).contains("\"auto\":\"agent\""));
        assertTrue(plugin.ackBodies.toString(), plugin.ackBodies.toString().contains("cloud_take_back"));
    }

    @Test
    public void takeBackOfTheirOwnTakeOverIsThePersons() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        assertTrue(result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        assertTrue(d.session.cloudTakeOver(FakePlugin.BOT + "/a"));
        JsonObject r = result(send(plugin, "a", "take_back", null), 5_000);
        assertEquals(r.toString(), "person_in_control", r.get("error").getAsString());
        // Give back returns it.
        assertTrue(d.session.giveBackPage(FakePlugin.BOT + "/a"));
        ret.awaitCall();
        assertTrue(ret.note, ret.note.contains("gave it back"));
        // Already in the cloud: ok at once.
        ret.done.done(AgentSession.ReturnOutcome.LANDED, null);
        d.session.setCloudTasks(tasksOf(routes("cloud", "flights")));
        JsonObject in = result(send(plugin, "flights", "take_back", null), 5_000);
        assertTrue(in.toString(), in.get("ok").getAsBoolean());
        assertEquals("cloud", in.get("moved_to").getAsString());
        // Off: not moved.
        ret.on = false;
        JsonObject off = result(send(plugin, "a", "take_back", null), 5_000);
        assertEquals("not_moved", off.get("error").getAsString());
    }
    @Test
    public void theHandOversOwnPageIsNoDoneUrlEnd() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        handOver(plugin, d, "{\"reason\":\"sign in\",\"done_url\":\"https://shop.example/a\"}");
        d.session.cloudDoneUrlReached(FakePlugin.BOT + "/a", "https://shop.example/a");
        try {
            Thread.sleep(400);
        } catch (InterruptedException ignore) {
        }
        assertNull("the page the hand-over began on", ret.done);
        d.session.cloudDoneUrlReached(FakePlugin.BOT + "/a", "https://shop.example/a/next");
        ret.awaitCall();
    }

    @Test
    public void aFailedReturnSaysWhyAndALandedOneClearsTheNote() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        String id = handOver(plugin, d, "{\"reason\":\"sign in\"}");
        assertTrue(d.session.finishHandOver(FakePlugin.BOT + "/a"));
        ret.awaitCall();
        ret.done.done(AgentSession.ReturnOutcome.FAILED, "kept_on_phone");
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                AgentHost.Presence p = d.ui.presence;
                return p != null && "kept_on_phone".equals(p.cloudNote);
            }
        }, 3_000));
        assertNull(plugin.handoverEnds.get(id));
        assertEquals("person_in_control", result(send(plugin, "a", "take_back", null), 5_000).get("error").getAsString());
        AgentSession.ReturnOutcome old = ret.done;
        ret.done = null;
        assertTrue(d.session.decideCloudReturn(ret.key, false));
        ret.awaitCall();
        old.done(AgentSession.ReturnOutcome.LANDED, null);
        assertNull(plugin.handoverEnds.get(id));
        assertTrue(d.session.cloudFacts().get(0).returning);
        ret.done.done(AgentSession.ReturnOutcome.LANDED, null);
        assertTrue(ended(plugin, id, "done", 3_000));
        assertFalse(d.session.decideCloudReturn(ret.key, true));
        assertTrue(Fakes.await(new Fakes.Condition() {
            @Override
            public boolean holds() {
                AgentHost.Presence p = d.ui.presence;
                return p != null && p.cloudNote == null;
            }
        }, 3_000));
    }

    @Test
    public void anotherPageOfTheSiteThePersonHoldsKeepsThisOneHere() {
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        assertTrue(result(send(plugin, "b", "open", "{\"url\":\"https://shop.example/b\"}"), 10_000).get("ok").getAsBoolean());
        assertTrue(d.session.cloudTakeOver(FakePlugin.BOT + "/b"));
        handOver(plugin, d, "{\"reason\":\"sign in\"}");
        assertTrue(d.session.finishHandOver(FakePlugin.BOT + "/a"));
        try {
            Thread.sleep(400);
        } catch (InterruptedException ignore) {
        }
        assertNull("two holders of shop.example otherwise", ret.done);
        assertEquals("person_in_control", result(send(plugin, "a", "snapshot", null), 5_000).get("error").getAsString());
    }
    @Test
    public void takeBackIsClaimedInTheBackgroundToo() {
        // Android restores a hand-over's give-back while Relay is in the background: the agent's take_back returns it
        // from there (the hand-over ends auto=agent after the commit lands).
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        String id = handOver(plugin, d, "{\"reason\":\"sign in\"}");
        d.app.foreground = false;
        FakePlugin.Record take = send(plugin, "a", "take_back", null);
        ret.awaitCall();
        assertTrue(ret.byAgent);
        ret.done.done(AgentSession.ReturnOutcome.LANDED, null);
        JsonObject r = result(take, 5_000);
        assertTrue(r.toString(), r.get("ok").getAsBoolean());
        assertEquals("cloud", r.get("moved_to").getAsString());
        assertTrue(ended(plugin, id, "done", 3_000));
        assertTrue(plugin.handoverBodies.get(id), plugin.handoverBodies.get(id).contains("\"auto\":\"agent\""));
    }

    @Test
    public void aStagedPageBroughtBackCanBeTakenOverAndGivenBackToTheCloud() {
        // The debug takeover and «Взять управление»: watch first, then Take over; a bot command is refused; Give back
        // returns the page (finishPersonPart).
        FakePlugin plugin = new FakePlugin();
        final Fakes.Device d = device(plugin);
        FakeReturn ret = new FakeReturn();
        d.session.setCloudReturn(ret);
        assertTrue(result(send(plugin, "a", "open", "{\"url\":\"https://shop.example/a\"}"), 10_000).get("ok").getAsBoolean());
        assertTrue(d.session.cloudTakeOver(FakePlugin.BOT + "/a"));
        JsonObject snap = result(send(plugin, "a", "snapshot", null), 5_000);
        assertEquals(snap.toString(), "person_in_control", snap.get("error").getAsString());
        assertTrue(d.session.giveBackPage(FakePlugin.BOT + "/a"));
        ret.awaitCall();
        assertFalse(ret.byAgent);
    }
}
