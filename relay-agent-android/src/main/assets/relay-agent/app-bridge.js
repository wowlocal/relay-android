// Relay bot apps: the document-start bridge (docs/relay/AGENT-BROWSER.md §4.3, §4.4, §5 B4; port of iOS
// RelayAppPage.bridgeScript). Installed with WebViewCompat.addDocumentStartJavaScript for https://*.relayapp.invalid only,
// in the top frame of an app page: console capture (log/info/warn/error/debug), uncaught errors, unhandled rejections and
// failed loads (kept natively per load, 300 lines: the load report and the agent's `console`), the scroll position
// restored across reloads (session storage), and `window.relay`:
//
//   relay.data(key) -> {value, updatedAt} | undefined     relay.allData() -> {etag, updated_at, items}
//   relay.onData(fn)  (the `relay:data` event: {keys, updatedAt, etag})
//   relay.info() -> {app, version, name, bot, data_etag, data_updated_at}     relay.age(ms) -> "5 min ago"
//   relay.fetch / relay.browse / relay.browse.close / relay.agent: through the native channel (phases 5 and 6);
//   until then they answer not_supported.
//
// The native channel is the WebMessageListener `__relayNative` (origin-restricted to the app hosts; ArrayBuffer-capable).
// Messages are JSON strings: {type: console|error|reset, ...} one way, {op, id, ...} requests answered {id, ok, ...}.
(function () {
  if (window.top !== window || window.__relayAppBridge) return;
  Object.defineProperty(window, '__relayAppBridge', {value: true});
  let channel = null;
  const native = () => {
    if (!channel) {
      channel = window.__relayNative || null;
      if (channel) {
        channel.addEventListener('message', onNative);
      }
    }
    return channel;
  };
  const post = (m) => { try { const c = native(); if (c) c.postMessage(JSON.stringify(m)); } catch (e) {} };
  const pending = new Map();
  let nextId = 1;
  function onNative(e) {
    if (typeof e.data !== 'string') return;
    let m;
    try { m = JSON.parse(e.data); } catch (err) { return; }
    const p = m && pending.get(m.id);
    if (p) { pending.delete(m.id); p(m); }
  }
  const request = (op, payload) => new Promise((resolve) => {
    const id = nextId++;
    pending.set(id, resolve);
    if (!native()) { pending.delete(id); resolve({id: id, ok: false, error: 'bridge', message: 'no native channel'}); return; }
    post(Object.assign({op: op, id: id}, payload || {}));
  });
  // Native-initiated work (Reset Data in the page) hands its result back here.
  Object.defineProperty(window, '__relayReport', {value: (o) => post(Object.assign({}, o || {}, {type: 'reset'}))});

  const fmt = (v) => {
    if (typeof v === 'string') return v;
    if (v instanceof Error) return String(v.stack || v);
    try { const s = JSON.stringify(v); return s === undefined ? String(v) : s; } catch (e) { return String(v); }
  };
  for (const level of ['log', 'info', 'warn', 'error', 'debug']) {
    const original = console[level];
    console[level] = function (...args) {
      try { post({type: 'console', level: level, text: args.map(fmt).join(' ').slice(0, 2000)}); } catch (e) {}
      return original.apply(console, args);
    };
  }
  const here = (u) => String(u || '').replace(location.origin, '');
  window.addEventListener('error', (e) => {
    const t = e.target;
    if (t && t !== window && (t.src || t.href)) {
      post({type: 'error', kind: 'resource', text: 'failed to load ' + here(t.src || t.href)});
      return;
    }
    post({type: 'error', kind: 'uncaught', text: String(e.message || 'error') + (e.filename ? ' at ' + here(e.filename) + ':' + e.lineno + ':' + e.colno : '')});
  }, true);
  window.addEventListener('unhandledrejection', (e) => post({type: 'error', kind: 'unhandledrejection', text: fmt(e.reason)}));
  try {
    const saved = sessionStorage.getItem('__relay_scroll');
    if (saved) {
      sessionStorage.removeItem('__relay_scroll');
      const xy = JSON.parse(saved);
      const restore = () => window.scrollTo(xy[0], xy[1]);
      document.addEventListener('DOMContentLoaded', restore);
      window.addEventListener('load', () => { restore(); setTimeout(restore, 60); });
    }
  } catch (e) {}

  const notSupported = (Kind, name, out) => {
    const e = new Kind(name + ': ' + (out.message || out.error || 'failed'));
    e.code = out.error || 'failed';
    return e;
  };
  const relay = {
    app: location.host.split('.')[0].split('--')[0],
    info: async () => (await fetch('/__relay/info.json')).json(),
    data: async (key) => {
      const r = await fetch('/__data/' + encodeURIComponent(key));
      if (!r.ok) return undefined;
      return {value: await r.json(), updatedAt: Number(r.headers.get('X-Relay-Updated-At')) || 0};
    },
    allData: async () => (await fetch('/__data')).json(),
    onData: (fn) => window.addEventListener('relay:data', (e) => fn(e.detail)),
    age: (ms) => {
      const s = Math.max(0, (Date.now() - ms) / 1000);
      if (s < 45) return 'just now';
      if (s < 3600) return Math.round(s / 60) + ' min ago';
      if (s < 86400) return Math.floor(s / 3600) + ' h ago';
      return Math.floor(s / 86400) + ' d ago';
    }
  };
  // The native helpers and relay.agent go through the native channel; Relay for Android answers not_supported until
  // they are built (relay.fetch / relay.browse: phase 5, relay.agent: phase 6).
  relay.fetch = async (input, init) => {
    const out = await request('fetch', {url: String(input && input.url || input)});
    if (!out.ok) throw notSupported(TypeError, 'relay.fetch', out);
    return out;
  };
  relay.browse = async (url, fn, opts) => {
    const out = await request('browse', {url: url == null ? null : String(url)});
    if (!out.ok) { const e = notSupported(Error, 'relay.browse', out); e.name = 'RelayBrowseError'; throw e; }
    return out.value;
  };
  relay.browse.close = async (key) => request('browse.close', {keep: key == null ? null : String(key)});
  class RelayAgentError extends Error {
    constructor(out) {
      super('relay.agent: ' + (out.detail || out.message || out.error || 'failed'));
      this.name = 'RelayAgentError';
      this.code = out.error || 'failed';
      this.detail = out;
    }
  }
  const agentRequest = async (op, payload) => {
    const out = await request('agent', Object.assign({agent_op: op}, payload));
    if (!out.ok) throw new RelayAgentError(out);
    return out.value;
  };
  relay.agent = {
    tools: (name) => agentRequest('tools', {name: name ? String(name) : undefined}),
    call: (name, args) => agentRequest('call', {name: String(name), args: args || {}}),
    ask: (text, opts) => agentRequest('ask', {text: String(text)}),
    tell: (event, data) => agentRequest('tell', {event: String(event)}),
    status: () => agentRequest('status', {})
  };
  window.RelayAgentError = RelayAgentError;
  Object.defineProperty(window, 'relay', {value: relay, configurable: true, writable: true});
})();
