// Relay cloud hand-off: the sync hooks of a task page on Android (document start, main frame, page world). Port of the
// prototype's shared/observer.js and iOS RelayCloudHandoff CloudScripts.syncHooks, without a native channel the page
// could reach (as ScriptRuntime's prelude: no addJavascriptInterface, no message listener). The hooks only count what
// changed; the app polls the counts (CloudWebPage, every 2 s with the cookie poll) through evaluateJavascript under a
// random name per WebView (__RELAY_CLOUD__ is replaced at install). Nothing is ever sent or logged from here.
//
//   origins the page talks to (fetch, XHR, WebSocket): cookies of sibling API hosts move too (__relayObs.report);
//   Authorization headers seen: whether a token lives only in page memory (transfer.js dump's `observed`);
//   storage / IndexedDB / Cache Storage writes, scroll and input: counted (storage, big, state);
//   revision(): the document and what was typed into it. A transfer to the cloud stops when it changes. The page's own
//   writes are not in it: a live page never stops writing;
//   pause(on): new fetch/XHR wait while the page is fenced (a refresh-token rotation must not happen behind the
//   cloud's back); the app also blocks every load in shouldInterceptRequest;
//   inflight(): fetch/XHR calls dispatched and not finished (held ones not counted): the commit settles on it, so a
//   refresh answered just before the fence writes its new token before the final delta reads storage.
(function () {
  var NAME = '__RELAY_CLOUD__';
  if (Object.prototype.hasOwnProperty.call(window, NAME)) return;
  var counts = {storage: 0, big: 0, state: 0};
  var revision = 0;
  var paused = false, release = null, gate = null;
  var inflight = 0;
  var done = function () { if (inflight > 0) inflight--; };
  if (!globalThis.__relayObs) {
    var origins = new Set(), auth = [];
    var authFailures = 0, apiCalls = 0, lastAuth = null;
    var note = function (url) { try { origins.add(new URL(url, location.href).origin); } catch (e) {} };
    var noteAuth = function (v) { if (typeof v === 'string' && v.length > 12) { var t = v.replace(/^(Bearer|DPoP|Token)\s+/i, ''); if (auth.indexOf(t) < 0) { auth.push(t); if (auth.length > 8) auth.shift(); } } };
    var f0 = globalThis.fetch;
    if (f0) globalThis.fetch = function (input, init) {
      try {
        note(typeof input === 'string' ? input : (input && input.url));
        var h = (init && init.headers) || (input && input.headers);
        if (h) { var a = (typeof Headers !== 'undefined' && h instanceof Headers) ? h.get('Authorization') : (h.Authorization || h.authorization); noteAuth(a); }
      } catch (e) {}
      var p = f0.apply(this, arguments);
      p.then(function (r) { apiCalls++; if (r.status === 401 || r.status === 403) { authFailures++; lastAuth = 'denied'; } else if (r.status < 300) lastAuth = 'ok'; }, function () {});
      return p;
    };
    var xo = XMLHttpRequest.prototype.open, xs = XMLHttpRequest.prototype.setRequestHeader;
    XMLHttpRequest.prototype.open = function (m, u) {
      note(u);
      var x = this;
      this.addEventListener('loadend', function () { apiCalls++; if (x.status === 401 || x.status === 403) { authFailures++; lastAuth = 'denied'; } else if (x.status && x.status < 300) lastAuth = 'ok'; });
      return xo.apply(this, arguments);
    };
    XMLHttpRequest.prototype.setRequestHeader = function (k, v) { if (/^authorization$/i.test(k)) noteAuth(v); return xs.apply(this, arguments); };
    if (globalThis.WebSocket) {
      var W = globalThis.WebSocket;
      globalThis.WebSocket = function (u, p) { note(String(u).replace(/^ws/, 'http')); return p === undefined ? new W(u) : new W(u, p); };
      globalThis.WebSocket.prototype = W.prototype;
      Object.assign(globalThis.WebSocket, W);
    }
    globalThis.__relayObs = {
      report: function (dumped) {
        var hay = [JSON.stringify(dumped.ls || {}), JSON.stringify(dumped.ss || {}), JSON.stringify(dumped.idb || []), document.cookie].join('\n');
        var cacheText = '';
        try { cacheText = (dumped.cache || []).map(function (c) { return c.entries.map(function (e) { return atob(e.b); }).join(''); }).join(''); } catch (e) {}
        var memoryOnly = auth.filter(function (t) { return hay.indexOf(t) < 0 && cacheText.indexOf(t) < 0; }).length;
        return {origins: Array.from(origins), authHeaders: auth.length, memoryOnlyTokens: memoryOnly, authFailures: authFailures, apiCalls: apiCalls};
      },
      counts: function () { return {authFailures: authFailures, apiCalls: apiCalls, lastAuth: lastAuth}; }
    };
  }
  var S = Storage.prototype;
  ['setItem', 'removeItem', 'clear'].forEach(function (m) { var o = S[m]; S[m] = function () { var r = o.apply(this, arguments); counts.storage++; return r; }; });
  if (globalThis.IDBObjectStore) ['put', 'add', 'delete', 'clear'].forEach(function (m) { var o = IDBObjectStore.prototype[m]; if (o) IDBObjectStore.prototype[m] = function () { var r = o.apply(this, arguments); counts.big++; return r; }; });
  if (globalThis.Cache) ['put', 'add', 'addAll', 'delete'].forEach(function (m) { var o = Cache.prototype[m]; if (o) Cache.prototype[m] = function () { var p = o.apply(this, arguments); Promise.resolve(p).then(function () { counts.big++; }, function () {}); return p; }; });
  addEventListener('scroll', function () { counts.state++; }, {passive: true, capture: true});
  addEventListener('input', function () { counts.state++; revision++; }, {capture: true});
  addEventListener('storage', function () { counts.storage++; });
  var pf = globalThis.fetch;
  if (pf) globalThis.fetch = function () {
    var a = arguments, t = this;
    var go = function () {
      inflight++;
      var p;
      try { p = pf.apply(t, a); } catch (e) { done(); throw e; }
      Promise.resolve(p).then(done, done);
      return p;
    };
    return paused ? gate.then(go) : go();
  };
  var xsend = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.send = function () {
    var a = arguments, x = this;
    var go = function () {
      inflight++;
      x.addEventListener('loadend', done, {once: true});
      try { return xsend.apply(x, a); } catch (e) { done(); throw e; }
    };
    if (paused) { gate.then(go); return; }
    return go();
  };
  var api = {
    take: function () { var c = {storage: counts.storage, big: counts.big, state: counts.state}; counts.storage = counts.big = counts.state = 0; return c; },
    inflight: function () { return inflight; },
    revision: function () { return performance.timeOrigin + '/' + revision; },
    pause: function (on) {
      paused = !!on;
      if (paused && !gate) gate = new Promise(function (r) { release = r; });
      if (!paused && release) { release(); gate = null; release = null; }
      return paused;
    }
  };
  try { Object.defineProperty(window, NAME, {value: api, enumerable: false, configurable: false, writable: false}); } catch (e) {}
})();
