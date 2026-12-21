// Relay bot apps: the document-start bridge (docs/relay/AGENT-BROWSER.md §4.3, §4.4, §5 B4; port of iOS
// RelayAppPage.bridgeScript). Installed with WebViewCompat.addDocumentStartJavaScript for https://*.relayapp.invalid only,
// in the top frame of an app page: console capture (log/info/warn/error/debug), uncaught errors, unhandled rejections and
// failed loads (kept natively per load, 300 lines: the load report and the agent's `console`), the scroll position
// restored across reloads (session storage), and `window.relay`:
//
//   relay.data(key) -> {value, updatedAt} | undefined     relay.allData() -> {etag, updated_at, items}
//   relay.onData(fn)  (the `relay:data` event: {keys, updatedAt, etag})
//   relay.info() -> {app, version, name, bot, data_etag, data_updated_at}     relay.age(ms) -> "5 min ago"
//   relay.fetch(input, init) -> Response, relay.browse(url, fn, opts), relay.browse.close(key), relay.log(...args)
//   (a line in the app's activity log, read by its bot with app_log; relay.log.warn / .error / .debug set the level),
//   relay.background.{open, eval, media, status, close, on} (app-owned background tabs, docs relay-background-tabs.md),
//   relay.agent.{tools, call, ask, tell, status} (docs/relay-agent-browser.md "Native helpers", "relay.agent";
//   docs/relay/AGENT-BROWSER.md §13), relay.event(type, props), relay.state.{get, set, all, onChange},
//   relay.widget.{relevance, onRelevance, snooze, dismiss, done} (relevance design §3.6),
//   relay.openLink(url, {open}) -> {ok: true} | {ok: false, error: 'invalid_url'} (open: 'in_app', the default, Relay's
//   in-app browser; 'external', the system browser; 'app', another app's link, else in-app; same as iOS).
//   relay.location(opts), relay.location.watch(fn, opts) / .clear(id) and navigator.geolocation over them.
//
// The native channel is the WebMessageListener `__relayNative` (origin-restricted to the app hosts, top frame only).
// JSON strings: {type: console|error|reset, ...} one way; requests {op, rid, ...} answered {rid, ok, ...}; {op: cancel,
// rid} (an AbortSignal). Bodies go both ways as ArrayBuffer messages, never base64 (§4.4): [uint32 rid][bytes], the
// request's sent just before its JSON, an answer's just after its JSON (which says `body: <n>`). Where ArrayBuffer
// messages are not supported, `body_b64` in the JSON instead.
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
  const b64 = (bytes) => {
    let s = '';
    for (let i = 0; i < bytes.length; i += 0x8000) s += String.fromCharCode.apply(null, bytes.subarray(i, i + 0x8000));
    return btoa(s);
  };
  const unb64 = (b) => Uint8Array.from(atob(b), (c) => c.charCodeAt(0));
  function onNative(e) {
    const d = e.data;
    if (typeof d === 'string') {
      let m;
      try { m = JSON.parse(d); } catch (err) { return; }
      const p = m && pending.get(m.rid);
      if (!p) return;
      if (m.body > 0 && m.body_b64 === undefined) { p.head = m; return; }
      pending.delete(m.rid);
      if (m.body_b64 !== undefined) { m.__bytes = unb64(m.body_b64); delete m.body_b64; }
      p.resolve(m);
    } else if (d instanceof ArrayBuffer && d.byteLength >= 4) {
      const rid = new DataView(d).getUint32(0);
      const p = pending.get(rid);
      if (!p || !p.head) return;
      pending.delete(rid);
      p.head.__bytes = new Uint8Array(d, 4);
      p.resolve(p.head);
    }
  }
  const abortError = () => new DOMException('The operation was aborted.', 'AbortError');
  // A widget page's ready gate counts relay.fetch / relay.browse calls in flight (never relay.agent): widget.js sets it.
  let requestHook = null;
  Object.defineProperty(window, '__relaySetRequestHook', {value: (fn) => { requestHook = typeof fn === 'function' ? fn : null; }});
  const request = (op, payload, body, signal) => {
    const p = requestNative(op, payload, body, signal);
    if (requestHook && op !== 'agent' && op !== 'log' && op !== 'location') { try { requestHook(p); } catch (e) {} }
    return p;
  };
  // One request to native: resolves with the answer ({ok, ...}, `__bytes` for a body); an AbortSignal rejects at once
  // with an AbortError and tells native to stop.
  const requestNative = (op, payload, body, signal) => new Promise((resolve, reject) => {
    const rid = nextId++;
    const c = native();
    if (!c) { resolve({ok: false, error: 'bridge', message: 'no native channel'}); return; }
    if (signal) {
      if (signal.aborted) { reject(abortError()); return; }
      signal.addEventListener('abort', () => {
        if (!pending.has(rid)) return;
        pending.delete(rid);
        post({op: 'cancel', rid: rid});
        reject(abortError());
      }, {once: true});
    }
    pending.set(rid, {resolve: resolve});
    const m = Object.assign({op: op, rid: rid}, payload || {});
    try {
      if (body && body.byteLength) {
        const framed = new Uint8Array(body.byteLength + 4);
        new DataView(framed.buffer).setUint32(0, rid);
        framed.set(body instanceof Uint8Array ? body : new Uint8Array(body), 4);
        try { c.postMessage(framed.buffer); m.body = body.byteLength; } catch (err) { m.body_b64 = b64(framed.subarray(4)); }
      }
      c.postMessage(JSON.stringify(m));
    } catch (err) {
      pending.delete(rid);
      resolve({ok: false, error: 'bridge', message: String(err && err.message || err)});
    }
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

  const helperError = (Kind, name, out) => {
    const e = new Kind(name + ': ' + (out.message || out.error || 'failed'));
    e.code = out.error || 'failed';
    for (const k of ['blockers', 'url', 'person', 'status', 'title', 'phase', 'session']) if (out[k] !== undefined) e[k] = out[k];
    if (out.waited_ms !== undefined) e.waitedMs = out.waited_ms;
    if (out.ms !== undefined) e.ms = out.ms;
    if (out.stack) e.pageStack = out.stack;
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
  // Native helpers (docs/relay-agent-browser.md, "Native helpers"): Relay makes the request, or loads the page, with
  // the cookies of its browser; no CORS.
  const isBodyInit = (b) => typeof b === 'string' || b instanceof Blob || b instanceof ArrayBuffer || ArrayBuffer.isView(b) || b instanceof FormData || b instanceof URLSearchParams;
  relay.fetch = async (input, init) => {
    init = init || {};
    let url = input, method = 'GET', body = init.body, signal = init.signal;
    const headers = new Map();
    const addHeaders = (h) => {
      if (!h) return;
      const list = (h instanceof Headers) ? Array.from(h.entries()) : (Array.isArray(h) ? h : Object.keys(h).map((k) => [k, h[k]]));
      for (const [k, v] of list) headers.set(String(k).toLowerCase(), [String(k), String(v)]);
    };
    if (input instanceof Request) {
      url = input.url; method = input.method; signal = signal || input.signal;
      addHeaders(input.headers);
      if (body === undefined && method !== 'GET' && method !== 'HEAD') body = await input.clone().arrayBuffer();
    }
    url = String(url instanceof URL ? url.href : url);
    if (init.method) method = String(init.method);
    method = method.toUpperCase();
    addHeaders(init.headers);
    let payload;
    if (body !== undefined && body !== null && method !== 'GET' && method !== 'HEAD') {
      if (isBodyInit(body)) {
        // The browser encodes it (a form's boundary, a string's charset), as fetch would.
        const probe = new Request(location.href, {method: 'POST', body: body});
        const type = probe.headers.get('content-type');
        if (type && (body instanceof FormData || !headers.has('content-type'))) headers.set('content-type', ['Content-Type', type]);
        payload = new Uint8Array(await probe.arrayBuffer());
      } else {
        payload = new TextEncoder().encode(JSON.stringify(body));
        if (!headers.has('content-type')) headers.set('content-type', ['Content-Type', 'application/json']);
      }
    }
    const desc = {url: url, method: method, headers: Array.from(headers.values()), redirect: init.redirect || 'follow',
      credentials: init.credentials === 'omit' || init.session === 'isolated' ? 'omit' : 'include', timeout: init.timeout || 60000};
    // session: 'isolated' is credentials: 'omit' (nothing of the person's browser session goes out or comes back).
    if (init.session !== undefined) desc.session = String(init.session);
    const m = await request('fetch', {request: desc}, payload, signal);
    if (!m.ok) throw helperError(TypeError, 'relay.fetch', m);
    const empty = [101, 103, 204, 205, 304].includes(m.status) || method === 'HEAD';
    const out = new Headers();
    for (const [k, v] of m.headers || []) { try { out.append(k, v); } catch (e) {} }
    const inRange = m.status >= 200 && m.status <= 599;
    const res = new Response(empty ? null : (m.__bytes || new Uint8Array(0)), {status: inRange ? m.status : 200, headers: out});
    Object.defineProperty(res, 'url', {value: m.url});
    Object.defineProperty(res, 'redirected', {value: !!m.redirected});
    if (!inRange) {
      Object.defineProperty(res, 'status', {value: m.status});
      Object.defineProperty(res, 'ok', {value: false});
    }
    Object.defineProperty(res, 'relay', {value: {redirects: m.redirects || [], cookiesSaved: m.cookies_saved || 0, ms: m.ms}});
    return res;
  };
  const fnSource = (fn, what) => {
    if (typeof fn === 'function') return fn.toString();
    if (typeof fn === 'string') return /^\s*(async\b|function\b|\(|[A-Za-z_$][\w$]*\s*=>)/.test(fn) ? fn : 'async function () {\n' + fn + '\n}';
    throw new TypeError('relay.browse: ' + what + ' must be a function or its source');
  };
  const strip = (out) => { delete out.rid; delete out.__bytes; delete out.body; return out; };
  relay.browse = async (url, fn, opts) => {
    opts = opts || {};
    const desc = {url: url == null ? null : String(url instanceof URL ? url.href : url), fn: fnSource(fn, 'fn'), args: opts.args || [],
      world: opts.world === 'isolated' ? 'isolated' : 'page', timeout: opts.timeout, show: !!opts.show,
      interactive: opts.interactive !== false, reload: !!opts.reload, personTimeout: opts.personTimeout};
    // session: 'shared' (the default: the person's in-app browser session) or 'isolated' (a clean throwaway store).
    if (opts.session !== undefined) desc.session = opts.session;
    if (opts.keep) desc.keep = opts.keep === true ? desc.url : String(opts.keep);
    if (opts.waitFor != null) desc.waitFor = typeof opts.waitFor === 'string' ? {selector: opts.waitFor} : {fn: fnSource(opts.waitFor, 'waitFor')};
    const out = strip(await request('browse', {request: desc}, null, opts.signal));
    if (!out.ok) {
      const e = helperError(Error, 'relay.browse', out);
      e.name = 'RelayBrowseError';
      throw e;
    }
    return opts.detail ? out : out.value;
  };
  relay.browse.close = async (key) => strip(await request('browse.close', {keep: key == null ? null : String(key)}));
  // relay.background (docs relay-background-tabs.md; iOS RelayAppPage.bridgeScript): a hidden tab the app owns, by name,
  // that outlives its screens, with declared capabilities (relay.json "background": ["audio", "keepalive"]).
  const backgroundRequest = async (op, payload, signal) => {
    const out = strip(await request('background.' + op, {request: payload}, null, signal));
    if (!out.ok) {
      const e = helperError(Error, 'relay.background.' + op, out);
      e.name = 'RelayBackgroundError';
      if (out.tab !== undefined) e.tab = out.tab;
      throw e;
    }
    return out;
  };
  const tabName = (name) => String(name == null ? '' : name);
  relay.background = {
    // → the whole answer, as iOS: {ok, created, url, title, status, ms, tab, value?}.
    open: async (name, url, opts) => {
      opts = opts || {};
      const ua = navigator.userActivation;
      const desc = {name: tabName(name), url: url == null ? null : String(url instanceof URL ? url.href : url), args: opts.args || [],
        world: opts.world === 'isolated' ? 'isolated' : 'page', timeout: opts.timeout, interactive: opts.interactive !== false,
        reload: !!opts.reload, show: !!opts.show, personTimeout: opts.personTimeout, tapped: ua ? !!(ua.isActive || ua.hasBeenActive) : true};
      // Absent: none asked for (a reattach keeps the open tab's: capabilities only grow).
      desc.capabilities = Array.isArray(opts.capabilities) ? opts.capabilities.map(String) : (opts.capabilities == null ? [] : opts.capabilities);
      if (opts.fn != null) desc.fn = fnSource(opts.fn, 'fn');
      if (opts.label != null) desc.label = String(opts.label);
      if (opts.session != null) desc.session = opts.session;
      if (opts.waitFor != null) desc.waitFor = typeof opts.waitFor === 'string' ? {selector: opts.waitFor} : {fn: fnSource(opts.waitFor, 'waitFor')};
      return backgroundRequest('open', desc, opts.signal);
    },
    // → fn's value ({detail: true}: the whole answer).
    eval: async (name, fn, opts) => {
      opts = opts || {};
      const out = await backgroundRequest('eval', {name: tabName(name), fn: fnSource(fn, 'fn'), args: opts.args || [],
        world: opts.world === 'isolated' ? 'isolated' : 'page', timeout: opts.timeout}, opts.signal);
      return opts.detail ? out : out.value;
    },
    // → the tab's Status.
    media: async (name, action, value) => {
      const p = {name: tabName(name), action: String(action)};
      if (value !== undefined && value !== null) p.value = Number(value);
      return (await backgroundRequest('media', p)).tab;
    },
    status: async (name) => {
      const out = await backgroundRequest('status', name == null ? {} : {name: tabName(name)});
      return name == null ? (out.tabs || []) : (out.tab || null);
    },
    close: async (name) => {
      const out = await backgroundRequest('close', name == null ? {} : {name: tabName(name)});
      return {ok: true, closed: out.closed || 0};
    },
    on: (fn) => {
      const h = (e) => { try { fn(e.detail); } catch (err) { console.error(err); } };
      window.addEventListener('relay:background', h);
      return () => window.removeEventListener('relay:background', h);
    }
  };
  // relay.log(...args): one line in the app's activity log on this device (its bot reads it with app_log): strings as
  // they are, anything else as JSON, joined with spaces, at most 500 characters. Never throws.
  const logLine = (level, args) => request('log', {level: level, text: args.map((v) => {
    if (typeof v === 'string') return v;
    if (v instanceof Error) return String(v.message || v);
    try { const s = JSON.stringify(v); return s === undefined ? String(v) : s; } catch (e) { return String(v); }
  }).join(' ').slice(0, 500)}).then((m) => strip(m), () => ({ok: false}));
  // relay.openLink(url, options) (docs/relay-inline-widgets.md, "Links"; iOS RelayAppPage): in Relay's browser by
  // default; {open: 'external'} the system browser, {open: 'app'} another app. The mode rides in the URL's fragment as
  // the navigation leaves the app (AppWebPage's shouldOverrideUrlLoading hands it to the host).
  relay.openLink = async (url, opts) => {
    let u;
    try { u = new URL(String(url instanceof URL ? url.href : url), location.href); } catch (e) { return {ok: false, error: 'invalid_url'}; }
    const scheme = u.protocol.slice(0, -1).toLowerCase();
    if (['javascript', 'data', 'file', 'about', 'blob', 'vbscript', 'content', 'intent', 'ftp', 'ws', 'wss'].includes(scheme)) return {ok: false, error: 'invalid_url'};
    const open = opts && opts.open;
    // With an open of its own, an earlier marker at the end of the fragment goes (never one in the query), then this
    // call's; without one, a marker the URL carries keeps its mode.
    let href = u.href; const h = href.indexOf('#'); if (h >= 0 && open) { href = href.slice(0, h) + href.slice(h).replace(/([#&])relay-open=[^&#]*$/, ''); }
    if (open === 'external' || open === 'app') {
      const i = href.indexOf('#');
      href += (i < 0 ? '#' : (i === href.length - 1 ? '' : '&')) + 'relay-open=' + open;
    }
    location.assign(href);
    return {ok: true};
  };
  relay.log = (...args) => logLine('info', args);
  for (const level of ['debug', 'info', 'warn', 'error']) relay.log[level] = (...args) => logLine(level, args);
  // relay.location (docs/relay-location-widgets.md; as iOS): the device location through Relay (LocationManager; the
  // Android permission prompt on first use), and navigator.geolocation over it, the same in every Relay app.
  const geoCodes = {PERMISSION_DENIED: 1, POSITION_UNAVAILABLE: 2, TIMEOUT: 3};
  const geoError = (code, message) => {
    const e = Object.create((typeof GeolocationPositionError === 'function' && GeolocationPositionError.prototype) || Object.prototype);
    Object.defineProperties(e, {code: {value: code, enumerable: true}, message: {value: message || '', enumerable: true}});
    for (const k in geoCodes) Object.defineProperty(e, k, {value: geoCodes[k]});
    return e;
  };
  const geoRequest = async (opts) => {
    opts = opts || {};
    const body = {enableHighAccuracy: !!(opts.enableHighAccuracy || opts.accuracy === 'high'),
      maximumAge: (() => { const a = Number(opts.maximumAge != null ? opts.maximumAge : (opts.maxAge != null ? opts.maxAge : 0)); return a === Infinity ? 1e12 : (a > 0 ? a : 0); })(),
      timeout: (opts.timeout == null || opts.timeout === Infinity) ? 20000 : Math.max(0, Number(opts.timeout) || 0)};
    let out;
    try { out = strip(await request('location', body)); }
    catch (e) { out = {ok: false, code: 2, error: 'unavailable', message: String(e && e.message || e)}; }
    if (!out || !out.ok) throw geoError((out && out.code) || 2, (out && out.message) || 'Position unavailable');
    return out;
  };
  const toPosition = (o) => {
    const coords = {latitude: o.latitude, longitude: o.longitude, accuracy: o.accuracy, altitude: o.altitude, altitudeAccuracy: o.altitudeAccuracy, heading: o.heading, speed: o.speed};
    coords.toJSON = () => Object.assign({}, coords, {toJSON: undefined});
    const position = {coords: coords, timestamp: o.timestamp};
    position.toJSON = () => ({coords: coords.toJSON(), timestamp: o.timestamp});
    return position;
  };
  relay.location = async (opts) => {
    try {
      const o = await geoRequest(opts);
      return {lat: o.latitude, lon: o.longitude, accuracy: o.accuracy, at: o.timestamp, altitude: o.altitude, heading: o.heading, speed: o.speed};
    } catch (g) {
      const e = new Error('relay.location: ' + g.message);
      e.name = 'RelayLocationError';
      e.code = g.code === 1 ? 'denied' : g.code === 3 ? 'timeout' : 'unavailable';
      e.geoCode = g.code;
      throw e;
    }
  };
  const watches = new Map();
  let watchSeq = 0;
  const startWatch = (onFix, onError, opts) => {
    const id = ++watchSeq;
    const every = Math.max(5000, Number(opts && opts.interval) || 15000);
    const tick = async () => {
      if (!watches.has(id)) return;
      if (document.visibilityState !== 'hidden') {
        try { const o = await geoRequest(Object.assign({}, opts, {maximumAge: Math.min(every, opts && opts.maximumAge != null ? Number(opts.maximumAge) || 0 : every)})); if (watches.has(id)) onFix(o); }
        catch (e) { if (watches.has(id) && onError) onError(e); if (e && e.code === 1) { watches.delete(id); return; } }
      }
      if (watches.has(id)) watches.set(id, setTimeout(tick, every));
    };
    watches.set(id, 0);
    tick();
    return id;
  };
  const stopWatch = (id) => { const t = watches.get(id); if (t) clearTimeout(t); watches.delete(id); };
  relay.location.watch = (fn, opts) => startWatch((o) => fn({lat: o.latitude, lon: o.longitude, accuracy: o.accuracy, at: o.timestamp}), opts && opts.onError, opts);
  relay.location.clear = stopWatch;
  const geolocation = {
    getCurrentPosition: (success, error, options) => {
      geoRequest(options).then((o) => { try { success(toPosition(o)); } catch (e) { console.error(e); } },
        (e) => { if (typeof error === 'function') { try { error(e); } catch (x) { console.error(x); } } });
    },
    watchPosition: (success, error, options) => startWatch((o) => { try { success(toPosition(o)); } catch (e) { console.error(e); } },
      (e) => { if (typeof error === 'function') { try { error(e); } catch (x) { console.error(x); } } }, options),
    clearWatch: (id) => stopWatch(id)
  };
  try { Object.defineProperty(Navigator.prototype, 'geolocation', {get: () => geolocation, configurable: true}); } catch (e) {}
  try { Object.defineProperty(navigator, 'geolocation', {get: () => geolocation, configurable: true}); } catch (e) {}
  // relay.agent (docs/relay-agent-browser.md, "relay.agent"): the app calls its bot through Relay.
  class RelayAgentError extends Error {
    constructor(out) {
      super('relay.agent: ' + (out.detail && typeof out.detail === 'string' ? out.detail : out.message || out.error || 'failed'));
      this.name = 'RelayAgentError';
      this.code = out.error || 'failed';
      this.detail = out;
      if (out.retry_after_ms !== undefined) this.retryAfterMs = out.retry_after_ms;
    }
  }
  const agentRequest = async (op, payload, opts) => {
    opts = opts || {};
    const out = strip(await request('agent', {request: Object.assign({op: op}, payload)}, null, opts.signal));
    if (!out.ok) throw new RelayAgentError(out);
    return opts.detail ? out : out.value;
  };
  const callOpts = (opts) => ({timeout: opts.timeout, maxAge: opts.maxAge, into: opts.into});
  relay.agent = {
    tools: (name, opts) => agentRequest('tools', {name: name ? String(name) : undefined}, opts),
    call: (name, args, opts) => { opts = opts || {}; return agentRequest('call', Object.assign({name: String(name), args: args || {}}, callOpts(opts)), opts); },
    ask: (text, opts) => { opts = opts || {}; return agentRequest('ask', Object.assign({text: String(text), data: opts.data === undefined ? null : opts.data, schema: opts.schema}, callOpts(opts)), opts); },
    tell: (event, data) => agentRequest('tell', {event: String(event), data: data === undefined ? null : data}),
    status: () => agentRequest('status', {})
  };
  // Relevance (design §3.6): the app's synced event log and state, and this widget's verdict.
  const relevanceRequest = async (op, payload) => {
    const out = strip(await request('relevance', {request: Object.assign({op: op}, payload || {})}));
    if (!out.ok) { const e = new Error('relay.' + op + ': ' + (out.message || out.error || 'failed')); e.code = out.error || 'failed'; throw e; }
    return out.value;
  };
  relay.event = (type, props) => relevanceRequest('event', {type: String(type), props: props === undefined ? null : props});
  relay.state = {
    get: (key) => relevanceRequest('state.get', {key: String(key)}),
    set: (key, value) => relevanceRequest('state.set', {key: String(key), value: value === undefined ? null : value}),
    all: () => relevanceRequest('state.all', {}),
    onChange: (fn) => window.addEventListener('relay:state', (e) => { try { fn(e.detail); } catch (err) { console.error(err); } })
  };
  let relevance = null;
  Object.defineProperty(window, '__relaySetRelevance', {value: (v) => {
    relevance = v || null;
    window.dispatchEvent(new CustomEvent('relay:relevance', {detail: relevance}));
  }});
  relay.widget = relay.widget || {};
  Object.defineProperty(relay.widget, 'relevance', {get: () => relevance, enumerable: true, configurable: true});
  Object.assign(relay.widget, {
    onRelevance: (fn) => window.addEventListener('relay:relevance', (e) => { try { fn(e.detail); } catch (err) { console.error(err); } }),
    snooze: (d) => relevanceRequest('widget.snooze', {until: d instanceof Date ? d.getTime() : undefined, ms: typeof d === 'number' ? d : undefined}),
    dismiss: () => relevanceRequest('widget.dismiss', {}),
    done: (props) => relevanceRequest('widget.done', {props: props === undefined ? null : props})
  });
  relevanceRequest('widget.relevance', {}).then((v) => { if (v && !relevance) window.__relaySetRelevance(v); }, () => {});
  // App tasks (docs/relay-widget-tasks.md in the iOS repo): a button sends the bot on a job in its own topic. The same
  // API as iOS (RelayAppPage.bridgeScript).
  const taskEnded = (s) => s === 'done' || s === 'failed' || s === 'cancelled';
  const taskWatch = new Map();
  const task = (spec) => {
    const ua = navigator.userActivation;
    return agentRequest('task', {spec: spec || {}, tapped: ua ? !!(ua.isActive || ua.hasBeenActive) : true});
  };
  task.status = (id, opts) => { opts = opts || {}; return agentRequest('task_status', {id: String(id), since: opts.since, wait: opts.wait}, opts); };
  task.list = () => agentRequest('task_list', {});
  task.cancel = (id) => agentRequest('task_cancel', {id: String(id)});
  task.open = (id) => agentRequest('task_open', {id: String(id)});
  task.policy = () => agentRequest('task_policy', {});
  const taskFollow = async (id, w) => {
    let version = -1, failures = 0;
    while (w.update.size + w.done.size > 0) {
      let v;
      try {
        v = await task.status(id, version < 0 ? {} : {since: version, wait: 20});
        failures = 0;
      } catch (e) {
        // Errors that never clear (an unknown task, an older plugin, a bad id, a refusal): stop following.
        if (e && (e.code === 'not_found' || e.code === 'unsupported' || e.code === 'bad_args' || /^http_4/.test(e.code))) break;
        failures += 1;
        await new Promise((r) => setTimeout(r, Math.min(30000, 1500 * failures)));
        continue;
      }
      if (v.version === version) continue;
      version = v.version;
      for (const fn of Array.from(w.update)) { try { fn(v); } catch (e) { console.error(e); } }
      if (taskEnded(v.state)) {
        for (const fn of Array.from(w.done)) { try { fn(v); } catch (e) { console.error(e); } }
        break;
      }
    }
    taskWatch.delete(id);
  };
  const taskListen = (kind, id, fn) => {
    id = String(id);
    let w = taskWatch.get(id);
    const start = !w;
    if (!w) { w = {update: new Set(), done: new Set()}; taskWatch.set(id, w); }
    w[kind].add(fn);
    if (start) taskFollow(id, w);
    return () => { w[kind].delete(fn); };
  };
  task.onUpdate = (id, fn) => taskListen('update', id, fn);
  task.onDone = (id, fn) => taskListen('done', id, fn);
  relay.agent.task = task;
  window.RelayAgentError = RelayAgentError;
  Object.defineProperty(window, 'relay', {value: relay, configurable: true, writable: true});
})();
