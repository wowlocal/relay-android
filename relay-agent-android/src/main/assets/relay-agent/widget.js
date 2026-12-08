// Relay widgets: a widget page's additions at document start, after the bridge (docs/relay/AGENT-BROWSER.md §5 B7;
// port of iOS RelayAppPage.widgetScript). Installed with WebViewCompat.addDocumentStartJavaScript on a widget's own
// WebView only (https://*.relayapp.invalid, top frame); the native side fills __RELAY_WIDGET_CONFIG__ ({id, size,
// interactive, open, opens}), __RELAY_WIDGET_THEME__ ({"--relay-text": …}) and __RELAY_WIDGET_DARK__.
//
// - <html class="relay-widget relay-s|m|l"> (+ relay-interactive, relay-dark), a viewport tag, zero-specificity
//   defaults (transparent, no margin, nothing scrolls or selects), Relay's colours as CSS variables (updated in place:
//   window.__relayWidgetTheme(vars, dark));
// - relay.widget = {id, size, interactive, opens, ready(), onRefresh(fn), onSize(fn), open(path), card(fields, opts),
//   needsPerson({blocker, url})}; opens false (relay.json "page": false or the widget's "opens": false): open() and a
//   click outside the controls do nothing (open() warns);
// - card() / needsPerson() (docs relay-hub-live.md §2): the fields of the Hub card bound to this widget, posted at once
//   (no animation frame: a card run in the background has none) as {type: 'widget-card', fields, at} (at: opts.at as ms,
//   a Date's time, else null) and {type: 'widget-needs-person', blocker, url}; both return nothing. A card run takes
//   them, a tile on screen updates its cards for free, a snapshot drops them;
// - the ready gate: relay.widget.ready(), or else load + document.fonts.ready + two frames + no /__data or /__relay/*
//   request (and no relay.fetch / relay.browse call) in flight for 50 ms, at most 5 s (timeout); relay.agent never
//   counts. A ready() after an automatic one is reported again. Each report carries the layout (viewport, content
//   size, backgrounds) for the agent's overflow and background;
// - __relayWidgetSettled(maxMs): 'settled' after two frames in a row with nothing in flight for 50 ms and no CSS
//   transition or finite animation running, else 'timeout' (the snapshot waits for it);
// - relay:data listeners are counted (__relayDataListeners) and a read of the data is noted (__relayReadData), so the
//   native side sends the event, reloads, or leaves the page alone;
// - an interactive widget: a click on a control (or one the page cancelled) stays in the widget (widget-used), any
//   other click opens the app (widget-tap).
(function () {
  if (window.top !== window || window.__relayWidgetInstalled) return;
  Object.defineProperty(window, '__relayWidgetInstalled', {value: true});
  const W = __RELAY_WIDGET_CONFIG__;
  const post = (m) => { try { const c = window.__relayNative; if (c) c.postMessage(JSON.stringify(m)); } catch (e) {} };
  const t0 = performance.now();
  const css = ':where(html.relay-widget), :where(html.relay-widget) body { background: transparent; margin: 0; overflow: hidden; -webkit-user-select: none; user-select: none; -webkit-touch-callout: none; -webkit-tap-highlight-color: transparent; -webkit-text-size-adjust: 100%; overscroll-behavior: none; } :where(html.relay-widget) { color: var(--relay-text); color-scheme: light dark; } :where(html.relay-interactive) { cursor: pointer; }';
  const setTheme = (vars, dark) => {
    const root = document.documentElement;
    if (!root) return;
    for (const k in vars) root.style.setProperty(k, vars[k]);
    root.classList.toggle('relay-dark', !!dark);
  };
  Object.defineProperty(window, '__relayWidgetTheme', {value: setTheme});
  let installed = false;
  const install = () => {
    const root = document.documentElement;
    if (!root || installed) return;
    installed = true;
    root.classList.add('relay-widget', 'relay-' + W.size);
    if (W.interactive) root.classList.add('relay-interactive');
    const style = document.createElement('style');
    style.id = '__relay_widget_css';
    style.textContent = css;
    root.insertBefore(style, root.firstChild);
    // A widget is laid out at its tile's size; a page's own tag, parsed later, still wins.
    const viewport = document.createElement('meta');
    viewport.name = 'viewport';
    viewport.content = 'width=device-width, initial-scale=1, maximum-scale=1, user-scalable=no';
    root.insertBefore(viewport, root.firstChild);
    setTheme(__RELAY_WIDGET_THEME__, __RELAY_WIDGET_DARK__);
    if (W.interactive) attachClicks();
  };
  window.__relayDataListeners = 0;
  window.__relayRefresh = [];
  const addListener = window.addEventListener;
  window.addEventListener = function (type) {
    if (type === 'relay:data') window.__relayDataListeners++;
    return addListener.apply(this, arguments);
  };
  let inflight = 0, quietSince = performance.now();
  const track = (p) => {
    inflight++;
    const done = () => { inflight--; quietSince = performance.now(); };
    Promise.resolve(p).then(done, done);
  };
  const nativeFetch = window.fetch;
  window.fetch = function (input) {
    let u = null;
    try { u = new URL(input instanceof Request ? input.url : String(input), location.href); } catch (e) {}
    const own = u && u.host === location.host && u.protocol === location.protocol;
    const tracked = own && (u.pathname.indexOf('/__data') === 0 || (u.pathname.indexOf('/__relay/') === 0 && u.pathname !== '/__relay/agent'));
    const p = nativeFetch.apply(this, arguments);
    if (own && u.pathname.indexOf('/__data') === 0) window.__relayReadData = true;
    if (tracked) track(p);
    return p;
  };
  // relay.fetch and relay.browse go over the native channel (not /__relay/*): the bridge tells us of each call.
  try { if (window.__relaySetRequestHook) window.__relaySetRequestHook(track); } catch (e) {}
  const metrics = () => {
    const de = document.documentElement, b = document.body;
    const bg = (el) => { try { return el ? getComputedStyle(el).backgroundColor : ''; } catch (e) { return ''; } };
    return {w: window.innerWidth, h: window.innerHeight, sw: Math.max(de ? de.scrollWidth : 0, b ? b.scrollWidth : 0),
      sh: Math.max(de ? de.scrollHeight : 0, b ? b.scrollHeight : 0), bg: bg(b), htmlBg: bg(de)};
  };
  let reported = null;
  const report = (how) => {
    if (reported === 'signal' || (reported && how !== 'signal')) return;
    reported = how;
    post(Object.assign({type: 'widget-ready', how: how, ms: Math.round(performance.now() - t0)}, metrics()));
  };
  const frame = () => new Promise((r) => requestAnimationFrame(() => r()));
  addListener.call(window, 'load', async () => {
    try { await Promise.race([document.fonts.ready, new Promise((r) => setTimeout(r, 1500))]); } catch (e) {}
    await frame(); await frame();
    const check = () => {
      if (reported) return;
      if (inflight === 0 && performance.now() - quietSince >= 50) report('auto'); else setTimeout(check, 50);
    };
    check();
  });
  setTimeout(() => report('timeout'), 5000);
  const busy = () => {
    if (inflight > 0 || performance.now() - quietSince < 50) return true;
    try {
      return document.getAnimations().some((a) => {
        if (a.playState !== 'running') return false;
        const timing = a.effect && a.effect.getComputedTiming ? a.effect.getComputedTiming() : null;
        return !timing || isFinite(timing.endTime);
      });
    } catch (e) { return false; }
  };
  Object.defineProperty(window, '__relayWidgetSettled', {value: (maxMs) => new Promise((resolve) => {
    const start = performance.now();
    let quietFrames = 0;
    const tick = () => {
      if (performance.now() - start >= maxMs) { resolve('timeout'); return; }
      quietFrames = busy() ? 0 : quietFrames + 1;
      if (quietFrames >= 2) { resolve('settled'); return; }
      requestAnimationFrame(tick);
    };
    requestAnimationFrame(tick);
    setTimeout(() => resolve('timeout'), maxMs + 300);
  })});
  // The native side asks: settled (with a token), deliver data, refresh.
  Object.defineProperty(window, '__relayWidgetAsk', {value: (what, token, arg) => {
    if (what === 'settled') {
      window.__relayWidgetSettled(arg || 2500).then((v) => post({type: 'widget-answer', token: token, value: v}));
      return 'asked';
    }
    if (what === 'data') {
      if ((window.__relayDataListeners | 0) > 0) { window.dispatchEvent(new CustomEvent('relay:data', {detail: arg})); return 'event'; }
      return window.__relayReadData ? 'reload' : 'none';
    }
    if (what === 'refresh') {
      const fns = window.__relayRefresh || [];
      if (!fns.length) return 'reload';
      for (const fn of fns) { try { fn(); } catch (e) { console.error(e); } }
      return 'event';
    }
    return 'unknown';
  }});
  const relay = window.relay || {};
  const opens = W.opens !== false;
  const noOpen = 'relay.widget.open: this widget does not open its app (relay.json page: false / opens: false)';
  // Merged into the bridge's relay.widget (it holds relevance, onRelevance, snooze, dismiss, done).
  relay.widget = Object.assign(relay.widget || {}, {
    id: W.id, size: W.size, interactive: !!W.interactive, opens: opens,
    ready: () => { requestAnimationFrame(() => requestAnimationFrame(() => report('signal'))); },
    onRefresh: (fn) => { if (typeof fn === 'function') window.__relayRefresh.push(fn); },
    onSize: (fn) => { if (typeof fn === 'function') addListener.call(window, 'resize', () => fn({width: window.innerWidth, height: window.innerHeight, size: W.size})); },
    open: (path) => {
      if (!opens) { console.warn(noOpen); return; }
      post({type: 'widget-open', path: path == null ? W.open : String(path)});
    },
    card: (fields, opts) => {
      const a = opts ? opts.at : null;
      const at = a instanceof Date ? a.getTime() : (typeof a === 'number' && isFinite(a) ? a : null);
      post({type: 'widget-card', fields: fields, at: at});
    },
    needsPerson: (o) => {
      o = o || {};
      post({type: 'widget-needs-person', blocker: o.blocker == null ? null : String(o.blocker), url: o.url == null ? null : String(o.url)});
    }
  });
  const controls = 'a, button, input, select, textarea, label, summary, [data-relay-action], [role=button], [onclick], [contenteditable]';
  const onClick = (e) => {
    const t = e.target && e.target.closest ? e.target.closest(controls) : null;
    if (t || e.defaultPrevented) { post({type: 'widget-used'}); return; }
    if (opens) post({type: 'widget-tap'});
  };
  // On <html> (as iOS, where WebKit sends a tap's click only to an element that looks clickable); after the page's own
  // listeners, so a click it cancelled is seen as handled.
  function attachClicks() { document.documentElement.addEventListener('click', onClick); }
  if (document.documentElement) {
    install();
  } else {
    const mo = new MutationObserver(() => { if (document.documentElement) { mo.disconnect(); install(); } });
    mo.observe(document, {childList: true});
    document.addEventListener('readystatechange', install, {once: true});
  }
})();
