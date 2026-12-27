# Relay for Android — the cloud browser hand-off (as built, track A)

The design and the wire are the iOS repo's `docs/relay-cloud-handoff.md` and `docs/relay-cloud-wire.md` (with its
"Plugin decisions where the wire was silent", plugin 0.16.0). This file records what Android builds, where, and how it
differs. Branch `relay-cloud-handoff` (worktree `relay-android-wt/cloud-handoff`), from `relay-newera` 1c71a01e0.

## When pages move on Android

Android's foreground service already keeps a working task page running in the background (forceVisible, the wake lock),
so a short absence never moves anything. A task page is **committed** only while Relay is in the background and the
service no longer keeps it running (`CloudPolicy.commitReason`):

| Reason | When |
| --- | --- |
| `service_cap` | the task's keep-awake run ended in the background (the 180 s gap, a deadline): the service stops at its cap |
| `service_off` | the run still holds but the service is not up (the person stopped it, or Android refused to start it) |
| `no_service` | no run of the task holds, Relay has been in the background 3 s (`COMMIT_DEBOUNCE_MS`: a system dialog or picker pauses the activity for a moment) |

Process death has no commit: the plugin's dead-man rule (presence) and the phone's 2 s socket fence cover it. A
relaunch reads `GET /v2/cloud/routes` before a page of a held site loads in the person's browser (the lease waits up to
2 s for the first list), and rebuilds remote tasks from it.

Opening Relay: routes are read again; a site this device committed and the cloud did not take is un-fenced (nothing
reloads); a site the cloud took stays a remote task until Bring back, a hand-over, the task's end or 180 s idle
(`CloudPolicy.returnAction`, checked every second while in front).

## Where

| Piece | Files |
| --- | --- |
| Core (plain Java, JVM tests) | `relay-agent/…/cloud/`: `CloudSite` (the site rule, the plugin's: `localhost`, sslip/nip), `CloudWire`, `CloudCookies` (Set-Cookie lines ↔ the wire's cookie), `CloudMerge` (three-way cookies, per-key storage against hashes, IndexedDB per store), `CloudSyncState` (deltas, 256 KB/origin/min and 2 MB/origin, need_full, acks), `CloudRoutes` (routes, remote tasks, lease, status line), `CloudPolicy` (committable, commit reasons, lazy return, socket fence, 24 h refusals), `CloudJson` |
| Session | `AgentSession` "Cloud hand-off" section: remote tasks as pill/list rows (`Presence.cloud`) and for the bot's permission (also after a relaunch, unless `ask_next`); `cloudFacts`, `cloudCommit` (fence, released, interrupted), `cloudUnfence`, `cloudRelease` (the cloud took over: the phone's copy closes, no cap slot), `cloudAdopt` (Bring back through the cap); claims of a fenced task are left to the plugin; a claim refused 409 `routed_elsewhere` forgets the id (`CommandStore.forgetSeen`) so the re-publish with the same id is accepted |
| Library | `relay-agent-android/…/cloud/`: `CloudCookieJar` (`CookieManagerCompat.getCookieInfo`, feature `GET_COOKIE_INFO` checked at run time; `getCookie` fallback without attributes), `CloudWebPage` (reads with a wall-clock timeout, the take-back), `CloudFence` (204 for every request of a fenced WebView), `CloudSync` (OkHttp WebSocket, ticket, 2 s poll, heartbeat, socket fence, mailbox/frames), `CloudScripts`; assets `cloud-transfer.js` (transfer.js v4, the iOS port's), `cloud-hooks.js` |
| Glue | `TMessagesProj/…/relay/agent/`: `RelayCloudHandoff` (per account), `RelayCloudUi` (row menu, Watch, the lease page), `RelayCloudSettings`; `relay/ui/RelayCloudBrowserActivity` (Settings › Cloud browser); one-line hooks in `RelayAgentCoordinator`, `RelayAgentAwake.applyNow`, `RelayAgentService.onDestroy`, `RelayAgentHooks`, `RelayAgentPresence`, `RelayAgentNotifications`, BWVC `shouldInterceptRequest`/`shouldOverrideUrlLoading`, `SettingsActivity.fillRelayItems` |

## Android choices

- **A single storage read for the page and its browser settings.** The final sync already waits for the page
  dump. When the profile needs refreshing, `CloudWebPage` includes the optional `cloud-profile.js` in that call.
  This removes an extra WebView round trip with its own four-second timeout. The profile is scoped to the origin
  and restricted to UA, languages, timezone, screen size and scale. The signed-in signals retain their separate
  settling rule. A dump from an origin other than the one requested is discarded.
- **First permission.** With a `cloud_consent_start` event, the normal Allow dialog precedes any navigation.
  Android updates the consent mirror, then yields the original claim through `/v2/commands/{id}/cloud-start`.
  The same id may be retried after a network failure. An uncertain transfer never opens another copy locally.
  Older plugins retain open-then-return. Session grants last through the last live cloud task.
- **Cloud choice.** A `cloud_choice` page report allows a structured choose question to use the normal
  `/v2/handovers/{id}/end` decision while the original tab stays in the cloud. The native dialog sends only
  the decision. An ordinary hand-over still opens the site on the phone and the site sees a new document.
  See `tools/relay-cloud-handoff/site_continuity.md` in the iOS/server repository.
- **Engine switch.** The sync socket and ticket follow the selected engine. The device measures the CSS
  viewport during a page dump. A previous response cannot override a newer ticket.
- **Structured clicks.** The page prepares the target before the session checks for cancellation or a person
  taking over. For a product with context, the page also checks the product and visibility at dispatch.
  `SessionContractTest` covers an interruption during preparation. The browser sends the legacy text alongside
  structured observations so older Hermes installations keep working.

- **Cookies are polled** every 2 s per followed page (WebView has no cookie observer), for the hosts in play: the page's,
  recent main-frame hosts (`noteVisited` from the intercept), the back list, and the origins the page talked to.
- **Page reads never use ScriptRuntime's watchdog**: its foreground-only budget waits forever in the background, and a
  timeout marks the agent's page frozen. Cloud reads evaluate with their own wall-clock timeout; the result comes back
  through a slot under a random name per call.
- **The sync hooks have no native channel** (as the prelude): they count storage/IndexedDB/Cache/scroll/input changes
  under a random name per WebView; the 2 s poll takes the counts and reads storage only when they moved.
- **A live page moves as it is** (as iOS): a return sends one copy of the page's stores, read behind the fence. The page's
  own writes (localStorage, IndexedDB, Cache Storage) never stop it. After the upload only the address, the site's
  cookies (their lifetimes aside) and what was typed are compared (`Snapshot.returnChange`). Cache Storage fills what the
  databases leave of 30 MiB (38 MiB divided between the site's tabs), the rest stays behind. Tabs of one origin send the
  stores the first of them read (`ReturnStores`). Warm sync is off from the reservation until the return is settled
  (`ReturnWindow`), so the merge base keeps describing the uploaded copy; a page that stays is then synced in full.
- **The fence**: no content rule list on Android, so `shouldInterceptRequest` answers every request of a fenced WebView
  with an empty 204, and the hooks hold new fetch/XHR. WebSocket frames and service-worker fetches are not reached.
- **The socket stays up in the background** (iOS drops it): the service keeps a working page running and its state
  changing; the heartbeat says `background`.
- **The lease** is a page served in place of the person's main-frame request ("☁ <bot> is using <site> in the cloud ·
  Use here"); Use here (`relaycloud://use-here`) un-fences or brings the site back, then loads the address.
  `relay.fetch` and `relay.browse` are not gated yet.
- **Watch** shows the cloud's last frame (`/v1/frames/…`), refreshed every 2 s, with Bring back and Stop.
- **The take-back's base** (the mirror: the last-synced hashes and the hosts seen) is kept on disk per account, in the
  account's kv `cloud_mirrors` (`CloudMirrorStore`, deleted at logout): saved every 10 s for the followed pages and when
  a page leaves the phone, restored at startup, dropped with its page. **Hashes only**: cookie values are hashed in the
  base too (`Mirror.cookieValues`), and the cookie merge compares `hash(phone)` / `hash(cloud)` against it, so no cookie
  or storage value is ever written to disk.
- **A site that refused the cloud** is read from the route's `failed` code (relay-cloud-wire.md, "What a device reads
  on a route"): a change to `phone` with `failed: refused` puts the site in the 24-hour kept-on-phone memory (account
  kv `cloud_refusals`); `cloud_full` and `cloud_restarted` are transient, and the top-level `refused` (the commit's
  answer, cleared by the plugin on the next change) is never read as a cloud refusal. A refusal is recorded once per
  route epoch: the plugin keeps `failed` until the route's next state change and publishes the route again at the same
  epoch on every task-list change, and a route read after a relaunch shows it again. The memory keeps the epoch it
  recorded per site (`#epochs` in the same kv entry, kept when the refusal expires or `cloud-forget-refused` clears it),
  and only a newer epoch counts again, for events and route reads alike (iOS: `epochBefore < route.epoch`).
- **A hand-over made in the cloud**: when a site comes back and its route task carries `handover {id, message, index}`,
  the restored page gets the request card and a person-wait under that `id` (`AgentSession.cloudHandOver`); Done, I
  can't and Stop end it with `POST /v2/handovers/{id}/end`, which also clears it from the route. The pointed element
  (`index`) is not ringed yet (the restored page has no snapshot of the cloud's indexes).
- **The eval grant rides the commit**: each task of `POST /v2/cloud/commit` carries `eval: {trusted, origins}`, taken
  on the session thread at the commit (`EvalGrants.isTrusted`: Always Allow, the bot holds a page, not stopped or
  ask-next; and the bot's "Allow on This Site" origins), so the cloud runs the bot's code within it instead of
  answering `needs_person`.
- **`hide_at`** is the commit time on Android (after the service's cap), and the 10 s takeover minimum counts from it.
- **Known limit: cookies are read per URL.** WebView cannot list its jar, so a cookie of a host no longer "in play" is
  not seen, and its deletion is not synced. The service keeps one cookie jar per site and a full sync replaces it, so
  every read of a page also covers the hosts and addresses of the site's other followed pages
  (`CloudSyncState.siblingScope`): one page's full sync (its first, or after an ack that never came) no longer drops
  another page's sign-in, such as WordPress's `/wp-admin` cookie, from the shadow.
- **A followed page sends its last state before it closes.** The bot's close does it on the command's thread before
  the close answers the bot (`AgentSession.CloudPageClosing`, `RelayCloudHandoff.beforeBotClose`): the bot, or the
  test runner, may end Relay right after that answer, and a flush on a thread of its own then never ran. Other closes
  (a Stop, an eviction, the task's end, close all: the session thread) go through `RelayCloudHandoff.closeAfterFlush`
  on a thread of its own, then close. Both run `flushClosing`: for a page the warm sync follows, not fenced and not
  frozen (`CloudPolicy.flushOnClose`), `CloudSync.flushBeforeClose` (storage and cookies read while the page lives, the
  ack awaited at most 2 s); the decision is logged for every page of the hand-off ("close …: last state
  acknowledged / not acknowledged / not sent (why) / already sent"). An unregister or a stop of the sync waits for it. Without it a refresh token the bot's last step rotated on the
  phone stayed out of the shadow (the poll is every 2 s, the close came 100 ms later) and the next cloud start used the
  spent one. iOS sends on every storage write (30 ms debounce), so it got there by timing, not by a flush.
- **A task brought back from the cloud** has its address read when the restore ends (`AgentSession.cloudRestoring`):
  the take-back loaded its page, not a command, and without an address the task had no site. A takeover of the site
  then left its phone page open, and that page joined the next commit of the site. The route's matching also takes the
  site this device committed the task to.

## The review round (client fixes, 2026-12-06)

- **sessionStorage at take-back** is the cloud's as it is (`CloudMerge.sessionTakeBack`): the phone's page closed at the
  takeover, so a merge against the base read every key as deleted on the phone and the page came back signed out.
- **One holder per site**: a site commits only when every live task on it is committable and due
  (`CloudPolicy.sitesToCommit`); a hand-over, the person's Take over, a question or a service still working one task
  keeps the whole site on the phone. `cloud-commit` follows the same rule.
- **Released commands**: kept by the task until the plugin answers the commit; a commit with no answer (or refused)
  puts them back in the queue, seen again, in order. An answered commit leaves them to the plugin (their ids are
  forgotten so the re-publish with the same ids is accepted).
- **Cookie scope**: uploaded and restored only for the route's site (same-site hosts of the page, its back list and its
  calls) plus the main frame's redirect hosts (`noteVisited` from `shouldOverrideUrlLoading`); never an iframe's or
  another site's origin. A cookie domain that is a public suffix (single label, or a listed multi-label suffix such
  as `co.uk`) is never restored. `CloudSite` follows the plugin's `siteOfHost` (`localtest.me` and `localhost` with
  their subdomains are one site each; the plugin's table is a test). The suffix list is built in, not the full public
  suffix list: a private suffix missing from it makes a site one label wider than the plugin's.
- **Cleartext**: the service over https/wss only; http/ws only on loopback (127.0.0.1, localhost, ::1: the dev
  services through `adb reverse`); anything else is refused (no socket, no mailbox).
- **The merge base on disk is hashes only**, the delta fields (`pageState` with what the person typed, the history,
  the observed origins) hashed too; saved at the commit.
- **Mailbox and restore**: acknowledged only after every page took it (else kept for the next take-back); a task's
  commands wait while its page is restored (at most 60 s, `AgentSession.cloudRestoring`); the sites this device had
  in the cloud are kept on disk (`cloud_away`) and taken back with their mailbox when their route is the phone's again
  (at launch, after a service restart, when the setting goes off; at launch only if a mailbox is there, since another
  device may have taken it); turning the setting off takes a fresh ticket first, so the take-back can read the
  mailboxes.
- **Epochs**: the newest epoch per site is kept also after its route went back to phone; an older event or an older
  `GET` answer never replaces it.
- **The bots the person allowed** (`allowed_bots`, required on the commit, and `PUT /v2/cloud/allowed-bots
  {device_id, bots}` → `{"bots"}` when the set changes; names in `CloudWire.ALLOWED_BOTS*`): the phone's permission
  mirrored: allowed this session or Always Allow and not stopped or ask-next, **plus every bot with a live task here
  or in the cloud** (a per-task Stop ends that task only, the bot's others go on; after a relaunch a bot with a task in
  the cloud counts). The set drops a bot when its last live task ends, and the PUT follows. No PUT before the first
  routes are read (a list without a bot takes its cloud tasks out). No new prompt anywhere; a bot the plugin refuses
  `needs_person` hears it, the person sees nothing new.

## After the emulator runs (2026-12-06)

- **A site handed back while Relay was closed** (`pending_takeback` on `GET /v2/cloud/routes` and `cloud_route`): at
  launch, on every routes refresh and on such an event the device claims it with `POST /v2/cloud/adopted {device_id,
  site, epoch}` (409: another device did, skipped; no answer: tried again on the next routes) and takes it back as a
  Bring back: the mailbox, the tasks' pages through the cap, the hand-over card.
- **Cookie export**: WebView's `getCookieInfo` writes a host-only cookie as `domain=<host>` without a dot (Chromium
  keeps a domain cookie's dot); it was read as a domain cookie (`.host`), and is host-only now, as the service reads it
  (a leading dot means a domain cookie). Our own Set-Cookie lines keep a domain cookie's dot. Path cookies are read at
  the page's address and at its same-host back-list addresses (WordPress's `wordpress_<hash>` lives on `/wp-admin`).
  A JVM test feeds Chromium-format lines of the lab's WordPress (`wp.127.0.0.1.sslip.io:8982`, plain http): both
  `wordpress_logged_in_*` (path /) and the `/wp-admin` auth cookie are collected, host-only, not Secure, and the take-back
  filter admits them. Neither the cookie scope nor the cleartext rule (which concerns the service's URL only) drops them.

- **The signed-in check's phone side**: the `phoneSignature` the device syncs carries the service's generic signals
  (`loginAffordance`, `logoutAffordance`, `signedOutText`, `authFailures`, `apiCalls`, `lastAuth`, `wall`) beside
  transfer.js `pageSignature()`, computed by the service's own GENERIC_SIGNALS text (asset `cloud-signals.js`, as of
  a3f6f10ab6) so every signal is compared again (strict). `CloudSignals.phoneSignature` keeps booleans, counts and the
  codes (`ok`/`denied`, a listed wall marker) only. The script waits for the page's calls to settle and reads its links
  and HTML, so it runs at most every 10 s, on a navigation, and for the commit's last delta.

## The independent review (Android client, `1c71a01e0..637c2140d`)

- **Use here** (`relaycloud://use-here?t=<token>`): acts only with a random token of a lease page this device served,
  in the WebView it was served to, while that WebView still shows it, with the feature on; the address loaded after is
  the lease's own (http(s), the lease's site). Any other `relaycloud:` navigation is consumed and ignored: no page can
  force a Bring back or an un-fence, and `javascript:` never loads.
- **Agent task pages get the lease** too (a main-frame navigation into a site held elsewhere), without Use here.
- **Pending take-backs** are `takeBackPending`'s alone (adopted first). A page that never left (a refused takeover, no
  mailbox) is kept as it is and never reloaded; its hand-over card still shows. A pending take-back reopens exactly
  its route's `tasks` (`CloudPolicy.tasksToReopen`; a route back on `phone` keeps its tasks only while pending): a task
  that ended in the cloud (the bot closed it) is not made again from the device's memory of the commit or from the
  mailbox, which would leave a page nobody closes and, by the per-site rule, hold the site on the phone. When no page
  is reopened, the mailbox's cookies come back (`CloudWebPage.applyCookies`) and so does each origin's localStorage
  (`CloudPolicy.pagelessStorageOrigins`, `CloudWebPage.writeLocalStorageWithoutPage`): a short-lived WebView of the
  app's profile loads a document of the origin that runs no site script (`loadDataWithBaseURL`, no request), and the
  usual per-key merge is written there, so a refresh token the cloud rotated replaces the used one on the phone (the
  service now gives back an ended task's last state, its mailbox page marked `ended`). An origin that does not answer
  stays cookies-only (logged). sessionStorage is the ended tab's: not written. A mailbox page marked `ended` is never
  reopened. The device's own Bring back (the route lists no tasks) reopens the tasks it remembers of the site's last
  cloud route, even none: the memory follows the route also when it loses its tasks (the bot ended them), so an online
  task-end Bring back reopens nothing and takes the pageless path. Without memory (a relaunch) the mailbox's pages that
  did not end. A task gated before the mailbox was read and not reopened ends with its gate.
- **The pageless write is bounded** (`CloudWebPage.PAGELESS_STEP_MS` 2 s for the WebView and each step of an origin,
  8 s in all): a backgrounded app's main thread or renderer may not answer. Its outcome is logged on every path
  (`storage of k/n origin(s)`, "in the background"). When it did not finish (`CloudPolicy.pagelessOutcome`), the
  mailbox and the site's memory (no tasks) are kept, and the next routes read (Relay in front reads them) tries again,
  at most 3 times; then the mailbox is acknowledged with the cookies only.
- **Turning the setting off**: adoption and take-back still run for sites away or pending, and the routes are read every
  5 s for a minute, so every give-back lands.
- **The restore gate is up when the route turns phone** (`AgentSession.cloudPrepare`), before the mailbox is read.
- **A commit with no answer** (no answer, 5xx) stays fenced, its released commands with the task, until
  `GET /v2/cloud/routes` says whether it landed. Commands skipped by the claim fence during the commit are claimed after
  all when the site stays (a refusal, a failure).
- **Redirect hosts** are hosts whose main-frame navigation committed (BWVC `doUpdateVisitedHistory`), never attempts,
  for 10 minutes, at most 8; the same-site known hosts reset when the page's site changes, at most 32.
- **The mailbox**: a failure (no answer, 5xx) is told apart from none (404): the site stays away and is taken back later.
- **The consent mirror**: `allowed_bots` are the bots that may start new tasks (allowed this session or Always Allow,
  minus stopped and ask-next); `continue_tasks` are the live task keys, here or in the cloud. Both on the commit and on
  `PUT /v2/cloud/allowed-bots {device_id, bots, tasks}`, retried until a 2xx (on the check, connect, routes and turning
  the setting on), computed once per commit. A remote task never re-allows its bot; a task brought back goes on here
  without a card, and a new task of that bot asks as usual (an Always Allow bot stays allowed).
- **Socket back**: fenced pages resume only after the routes are read and the phone holds their site.
- **Cleartext**: the service URL is parsed with OkHttp's `HttpUrl` (no user info, query or fragment; loopback for
  cleartext); the service client follows no redirects, so the ticket never crosses hosts.
- **Signals**: a page without the hooks' observer reports no `authFailures`/`apiCalls`/`lastAuth` (not zeros).
- Smaller: the hooks go into a WebView once (not on every check); fenced WebViews are weak references.

## The commit's order (the lab's rotate case, iOS 3322130072)

A page that rotated its refresh token around the hide gave the cloud the old token (the server saw it reused and
revoked the family): Android took a cookies-only delta, committed, and read storage after the commit, with the fence's
in-page pause not awaited. Now (`CloudCommitSequence`, JVM-tested):

1. **fence**, awaited: every request answered 204, and the hooks' pause in place (`CloudFence.fenceAndWait`);
2. **settle**: the hooks count fetch/XHR dispatched and not finished (held ones not); wait until none for 300 ms, at
   most 2 s;
3. the **final delta**, storage and cookies (and fresh signals), all pages in parallel, each waiting for the service's
   ack at most 2 s (`FINAL_DELTA_MS`); on no ack (the socket blackholed at the hide) the commit goes on: the shadow is
   a little behind and the take-back's merge covers it, as on iOS. The mirror saved (the last acknowledged shadow);
4. the **commit**.

A refresh fired after the fence (`visibilitychange`) stays held on the phone.

## DEBUG remote (`org.relaychat.DEBUG_AGENT`)

`cloud-state` (settings, routes, remote tasks, committed/fenced/kept, the sync's pages and log), `cloud-commit` (commit
every committable site now, whatever the foreground, by the per-site rule), `cloud-forget-refused` (clears the 24-hour
refusal memory: the lab's cases share one site), `cloud-bringback site=` (un-fence a committed site or bring a
cloud one back), `cloud-fence on=1|0` (the local fence only), `cloud-settings [enabled=1|0] [tier=]`.

## Tests

`cd relay-agent && ./gradlew test` (or `tools/relay-agent-check.sh --jvm`): `cloud/*Test` (site, cookies, merges, sync
state, routes, policy incl. the `failed: refused` memory, wire, the mirror store's round trip with no value on disk) and
`CloudSessionTest` (remote rows and permission, commit's released/interrupted and the claim fence, `routed_elsewhere`
re-acceptance, takeover and Bring back through the cap, a cloud hand-over's card and its end on the plugin).

Unverified (device, service): every WebView path (getCookieInfo's line format, the 204 fence, hooks at document
start, the blank-document restore with `loadDataWithBaseURL`), the commit timing with the service's cap, the socket
over `wss`, Watch frames, the lease page, the settings screen.
