/**
 * The widget relevance engine's device core (relevance design {@code ~/prototypes/relay-relevance/design.md} §2–§5,
 * phase P1; the normative rules are the iOS repo's {@code infra/relay-browser/relevance/SPEC.md}). Pure Java, no
 * Android, no Telegram; no UI.
 *
 * <ul>
 *   <li>{@link org.relaychat.agent.relevance.Relex}: the IR evaluator (a port of the Python reference
 *       {@code relay_browser/relex/evaluator.py}), the function table, exact horizons.</li>
 *   <li>{@link org.relaychat.agent.relevance.RelevanceTrack}: stocks.</li>
 *   <li>{@link org.relaychat.agent.relevance.RelevanceSpec}: compiled specs, {@code relevance.lock.json}, Hub scenes;
 *       limits; fail-open errors.</li>
 *   <li>{@link org.relaychat.agent.relevance.RelevanceStore}: the event log, state, engagement counters, the outbox.</li>
 *   <li>{@link org.relaychat.agent.relevance.RelevancePerson}: pins, Show Now, snoozes, Show Less.</li>
 *   <li>{@link org.relaychat.agent.relevance.RelevanceEngine}: inputs, the cache, the one timer, dependency order,
 *       groups, the Hub answer, the device report.</li>
 *   <li>{@link org.relaychat.agent.relevance.RelevanceCompose}: the pure Apps and Hub composition.</li>
 * </ul>
 *
 * <p>Conformance: {@code RelevanceVectorsTest} runs every vector of the shared files, copied into
 * {@code src/test/resources/relevance/} by {@code Tools/relay-relevance-sync.sh} (SHA-256 recorded in {@code SOURCE}
 * and re-checked by the test). Re-run the script whenever the iOS repo's {@code infra/relay-browser/relevance/}
 * changes ({@code --check} reports drift).
 *
 * <h2>Integration notes for P3 (Apps tab) and P4 (Hub)</h2>
 *
 * <p><b>Wired in the app (P3):</b> {@code RelayApps} holds a {@link org.relaychat.agent.relevance.RelevanceAccount} per
 * account (heads, data, removal, the sync after every pull, the WebSocket kinds, the page bridge's {@code relevance}
 * op, impressions and uses from {@code WidgetHost}, the one timer on the main looper); {@code RelayAppsTab} composes when
 * it appears ({@code composeRelevance}), shows "N hidden for now ›" and its sheet, the tile menus' Always Show / Hide for
 * Now / Show Less, and the pin glyph; {@code RelayHub} takes {@link org.relaychat.agent.relevance.RelevanceHubProvider};
 * {@code RelayAppsDebug} answers {@code op=relevance do=…}; {@code Tools/relay-agent-browser-smoke.py --relevance}.
 * The notes below are the API those use.
 *
 * <p><b>Wiring</b> (one of each per account, on the apps lane):
 * <pre>
 * RelevanceStore  store  = new RelevanceStore(files, account, deviceId, clock);
 * RelevancePerson person = new RelevancePerson(files, account, clock, TimeZone.getDefault());
 * RelevanceEngine engine = new RelevanceEngine(store, person, inputs, clock, files, account);
 * engine.setScheduler(…)        // post engine.tick() at atWallMs on the apps lane (replace any earlier post)
 * engine.setListener(…)         // verdicts changed: refresh the Hub hint; surfaces still apply on appearance only
 * engine.setZone(tz); engine.setDevice("phone" | "tablet", "compact" | "regular"); engine.setForeground(…)
 * </pre>
 * {@code inputs} ({@link org.relaychat.agent.relevance.RelevanceEngine.Inputs}) reads {@code AppData}: the app's data
 * record and each key's update time. Call {@code engine.dataChanged(app)} on {@code app_changed kind=data}.
 *
 * <p><b>Specs.</b> On every head (AppSync's cached version): read the version's {@code relevance.lock.json} and call
 * {@code engine.setLock(app, RelevanceSpec.Lock.parse(bytes))} ({@code null} bytes: no specs). Hub list
 * ({@code GET /v1/hub}): {@code engine.setHubWidget(bot, slug, widget.relevance, widget.data, widget.updatedAt)} for
 * every widget (scenes read every widget's data), {@code removeHubWidget} for those gone, and
 * {@code engine.setScenes(bot, scenes)} from the list's {@code scenes: {<bot>: compiled}}.
 *
 * <p><b>Apps tab</b> ({@code RelayAppsTab} / {@code LayoutState}, not touched in P1). In {@code currentItems()} (when the
 * tab is about to appear, never while it is on screen; reuse {@code layoutApplyDeferred}):
 * <pre>
 * targets  = for each layout item: Target.widget(app, widget, botId, title, size) or Target.icon(app, botId, title)
 * verdicts = engine.evaluate(targets, "apps")
 * result   = RelevanceCompose.apps(items, verdicts, tablet ? 4 : 2, suggestionsOnTop)
 * </pre>
 * {@code items} are the stored layout in order ({@code AppsItem(key, size, declaredSizes, personSize,
 * person.pinned("apps", key), layoutHidden, isBrowser)}); {@code result.tiles} is the grid, {@code result.hidden} the
 * "Hidden for now" sheet (reason, {@code until} for "back …", {@code by}). The stored layout is never rewritten.
 * "Suggestions on top" is a per-device setting P3 adds. A pin survives a bot's new layout revision because pins live in
 * {@code RelevancePerson}, not in {@code LayoutState}; pass {@code layoutHidden} through and compose keeps a pinned tile.
 *
 * <p><b>Menus.</b> Always Show: {@code person.pin("apps", key)} / {@code unpin}. Hide for Now: {@code engine.snooze(target,
 * until)} ({@code person.tomorrowMorning(now)} for "Until Tomorrow"); End Snooze: {@code engine.endSnooze(target)}.
 * Show Less: {@code person.showLess(key)}. Show Now (Hidden for now sheet): {@code person.showNow(key)}. The ✕ on a
 * suggestion: {@code engine.dismiss(target)}.
 *
 * <p><b>Page bridge</b> ({@code AppWebPage}, P3): {@code relay.event(type, props)} → {@code store.append(app, type,
 * widget, props)}; {@code relay.state.set} → {@code store.putState} ({@code "too_large"} answers the page);
 * {@code relay.widget.relevance} / {@code onRelevance} → {@code engine.verdict(target, surface)} ({@code face},
 * {@code reason}); {@code relay.widget.snooze/dismiss/done} → {@code engine.snooze}, {@code engine.dismiss},
 * {@code store.append(app, widget + ".done", …)}. Agent tasks: {@code engine.taskEvent(app, name, state, props)} for
 * {@code started / needs_you / done / failed / cancelled}.
 *
 * <p><b>Engagement.</b> {@code store.recordSeen(app, widget)} when a tile has been on screen for a second (once per
 * appearance, {@code WidgetHost}); {@code store.recordUsed(app, widget, "tap" | "open" | "action")}.
 *
 * <p><b>Sync</b> (the transport, P3; SPEC.md §7): push {@code store.outbox()} ({@code POST /v1/apps/{id}/events} in
 * batches of 50 with the device id; {@code PUT /v1/apps/{id}/state/{key}}) and {@code store.ack(ids)} the accepted and
 * duplicate ids. Pull {@code GET /v1/apps/{id}/events?after=store.eventsSeq(app)} → {@code store.mergeEvents(app,
 * events, seq, reset)}; {@code GET /v1/apps/{id}/state} → {@code store.mergeState(app, items, etag)}; both when
 * {@code GET /v1/relevance}'s {@code events_seq} / {@code state_etag} differ, and on {@code app_changed kind=events|state}.
 * {@code GET /v1/relevance}: {@code person.merge(person)} and {@code store.mergeCounters(devices)}. While
 * {@code person.dirty()}: {@code PUT /v1/relevance/person} with {@code person.syncPayload()} plus {@code device}, then
 * {@code person.synced(sent)} and {@code person.merge(answer.person)}. Every few seconds while something changed:
 * {@code PUT /v1/relevance/device} with {@code engine.deviceReport(name)}, then {@code store.countersFlushed()} when it
 * carried {@code counters}. Reset Data: {@code store.clear(app)}.
 *
 * <p><b>The Hub</b> (P4; the nav work's {@code org.relaychat.agent.hub.WidgetRelevance}):
 * {@link org.relaychat.agent.relevance.RelevanceHubProvider} is the provider ({@code new RelevanceHubProvider(engine)}
 * where the Hub takes its {@code WidgetRelevance}; {@code provider.sync(widgets)} whenever the Hub list changes, outside
 * the Hub's lock). It gives visibility and order only. The full dynamic Hub of design §2.6 (pins, slots, More, scenes,
 * stickiness, the hint's label) is {@code RelevanceCompose.hub(items, engine.evaluate(hubTargets, "hub"), options)}
 * with {@code options.scenes = engine.activeScenes()}, {@code options.previous} = the ids shown at the last open and
 * {@code options.pinOrder = person.pins("hub")}; P4 decides how {@code HubLayout}'s own order (Move to Top) maps onto
 * the Pinned list. A Hub widget of format {@code app}: {@code engine.judgeHubApp(app, widget, bot, name, size)}.
 *
 * <p><b>Not here yet:</b> places ({@code place}, P6); the Hub's Edit sheet; transitions; the flapping report; a stock's
 * rolled-up starting level when the 500-event ring drops its oldest purchases (needs a server rule first).
 */
package org.relaychat.agent.relevance;
