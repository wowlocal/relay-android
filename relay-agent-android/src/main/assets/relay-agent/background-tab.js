// Relay background tabs (docs relay-background-tabs.md §1, §3; iOS RelayAppBackgroundScripts): the document-start
// script of a background tab, every frame. The native channel is the WebMessageListener `__relayTab` (any origin; native
// takes posts from the top frame only).
//
//   relayTab.post(data)   (top frame) a JSON value for the app's open surfaces (`relay:background` {kind: 'message'})
//                          and the tab's `last_message`: at most 64 KB of UTF-8 JSON; over 4 a second Relay keeps the
//                          newest and delivers it when the second ends (a burst ends on its last value).
//                          Android has no isolated world: the site's own scripts can see relayTab too.
//
// In an audio tab (__RELAY_AUDIO__ true), the media observer: navigator.mediaSession's metadata, action handlers and
// playbackState (a stand-in mediaSession where the WebView has none), HTMLMediaElement.prototype.play, the elements'
// events and AudioContext state, posted as {type: 'media', media: {playing, title, artist, album, artwork, position,
// duration, actions}} (display only: the site can say anything); window.__relayMediaAction(action, value) runs the page's
// Media Session handler for it, else the element (play, pause, toggle, next, previous, seek).
(function () {
  if (window.__relayBackgroundTab) return;
  try { Object.defineProperty(window, '__relayBackgroundTab', {value: true}); } catch (e) { return; }
  const AUDIO = __RELAY_AUDIO__;
  const send = (m) => { try { const c = window.__relayTab; if (c) c.postMessage(JSON.stringify(m)); } catch (e) {} };

  const post = (data) => {
    let s;
    try { s = JSON.stringify(data === undefined ? null : data); } catch (e) { throw new TypeError('relayTab.post: data must be JSON (' + (e && e.message || e) + ')'); }
    if (s === undefined) s = 'null';
    if (new TextEncoder().encode(s).length > 65536) throw new RangeError('relayTab.post: at most 64 KB of JSON');
    // The rate is native's (it keeps the newest post over 4 a second and sends it when the second ends).
    send({type: 'post', data: s});
    return true;
  };
  if (window.top === window) {
    try { Object.defineProperty(window, 'relayTab', {value: Object.freeze({post: post}), enumerable: false}); } catch (e) {}
  }
  if (!AUDIO) {
    // A tab without `audio` never makes sound (iOS: the same refusal). Media elements already need a gesture here
    // (setMediaPlaybackRequiresUserGesture), and Android's evaluateJavascript is never one; Web Audio and speech do
    // not ask for one, so they are refused at document start, every frame. A same-origin about:blank or srcdoc frame
    // gets no document-start script in the WebView, so its window is silenced too when the page reaches it through
    // the frame element (contentWindow / contentDocument). Left open: window[i] / window.frames[i] of such a frame.
    const refuse = function () { throw new DOMException('This background tab has no audio (relay.json "background": ["audio"])', 'NotAllowedError'); };
    const silence = (w) => {
      try {
        if (!w || w.__relaySilenced) return;
        Object.defineProperty(w, '__relaySilenced', {value: true});
        for (const k of ['AudioContext', 'webkitAudioContext']) {
          if (w[k]) { try { Object.defineProperty(w, k, {value: refuse, configurable: false, writable: false}); } catch (e) {} }
        }
        if (w.speechSynthesis) {
          try { Object.defineProperty(w.speechSynthesis, 'speak', {value: function () {}, configurable: false, writable: false}); } catch (e) {}
        }
      } catch (e) {}
    };
    silence(window);
    try {
      const proto = HTMLIFrameElement.prototype;
      const win = Object.getOwnPropertyDescriptor(proto, 'contentWindow');
      const doc = Object.getOwnPropertyDescriptor(proto, 'contentDocument');
      if (win && win.get) Object.defineProperty(proto, 'contentWindow', {configurable: true, enumerable: win.enumerable, get() { const w = win.get.call(this); silence(w); return w; }});
      if (doc && doc.get) Object.defineProperty(proto, 'contentDocument', {configurable: true, enumerable: doc.enumerable, get() { const d = doc.get.call(this); if (d) silence(d.defaultView); return d; }});
    } catch (e) {}
    return;
  }

  // MARK: Media Session
  const handlers = {};
  let metadata = null, sessionState = 'none';
  let ms = navigator.mediaSession;
  if (!ms) {
    // The WebView has no Media Session: a stand-in that records what the site sets (it changes nothing else).
    if (typeof window.MediaMetadata !== 'function') {
      window.MediaMetadata = function MediaMetadata(init) {
        init = init || {};
        this.title = String(init.title || ''); this.artist = String(init.artist || ''); this.album = String(init.album || '');
        this.artwork = Array.isArray(init.artwork) ? init.artwork.slice() : [];
      };
    }
    ms = {metadata: null, playbackState: 'none', setActionHandler() {}, setPositionState() {}};
    try { Object.defineProperty(navigator, 'mediaSession', {value: ms, configurable: true}); } catch (e) {}
  }
  const wrap = (obj, key, onSet) => {
    let proto = obj, d = null;
    while (proto && !(d = Object.getOwnPropertyDescriptor(proto, key))) proto = Object.getPrototypeOf(proto);
    if (!d) return;
    const get = d.get ? () => d.get.call(obj) : () => d.value;
    const set = d.set ? (v) => d.set.call(obj, v) : (v) => { d.value = v; };
    try {
      Object.defineProperty(obj, key, {configurable: true, enumerable: true, get: get, set: (v) => { set(v); onSet(v); }});
    } catch (e) {}
  };
  wrap(ms, 'metadata', (v) => { metadata = v || null; schedule(); });
  wrap(ms, 'playbackState', (v) => { sessionState = String(v); schedule(); });
  const setHandler = ms.setActionHandler;
  ms.setActionHandler = function (action, handler) {
    if (handler) handlers[action] = handler; else delete handlers[action];
    schedule();
    try { return setHandler.call(ms, action, handler); } catch (e) { if (handler) throw e; }
  };

  // MARK: Elements and Web Audio
  const elements = new Set();
  let last = null;
  const EVENTS = ['play', 'playing', 'pause', 'ended', 'emptied', 'durationchange', 'loadedmetadata', 'seeked'];
  const onEvent = (e) => {
    if (e.type === 'play' || e.type === 'playing') last = e.target;
    schedule();
  };
  const track = (el) => {
    if (!el || elements.has(el)) return;
    elements.add(el);
    // Events of an element outside the document (new Audio()) never reach the document: listen on it.
    for (const t of EVENTS) el.addEventListener(t, onEvent);
  };
  const play = HTMLMediaElement.prototype.play;
  HTMLMediaElement.prototype.play = function () {
    track(this);
    last = this;
    const p = play.apply(this, arguments);
    schedule();
    return p;
  };
  document.addEventListener('play', (e) => { if (e.target instanceof HTMLMediaElement) { track(e.target); last = e.target; schedule(); } }, true);
  document.addEventListener('loadedmetadata', (e) => { if (e.target instanceof HTMLMediaElement) track(e.target); }, true);
  const contexts = new Set();
  const AC = window.AudioContext || window.webkitAudioContext;
  if (AC) {
    const Wrapped = function () {
      const c = new AC(...arguments);
      contexts.add(c);
      try { c.addEventListener('statechange', schedule); } catch (e) {}
      schedule();
      return c;
    };
    Wrapped.prototype = AC.prototype;
    try { Object.setPrototypeOf(Wrapped, AC); } catch (e) {}
    window.AudioContext = Wrapped;
    if (window.webkitAudioContext) window.webkitAudioContext = Wrapped;
  }

  // MARK: State
  const playingElement = () => {
    for (const el of elements) if (!el.paused && !el.ended) return el;
    return null;
  };
  const contextRunning = () => {
    for (const c of contexts) if (c.state === 'running') return true;
    return false;
  };
  const absolute = (u) => { try { return u ? new URL(u, location.href).href : ''; } catch (e) { return ''; } };
  const state = () => {
    const playingEl = playingElement();
    const el = playingEl || last;
    const m = metadata || (ms && ms.metadata) || null;
    const art = m && m.artwork && m.artwork.length ? m.artwork[m.artwork.length - 1].src : '';
    const playing = !!playingEl || (elements.size === 0 && (sessionState === 'playing' || contextRunning()));
    const actions = ['play', 'pause', 'toggle'];
    if (handlers.nexttrack) actions.push('next');
    if (handlers.previoustrack) actions.push('previous');
    if (handlers.seekto || el) actions.push('seek');
    return {
      playing: playing,
      title: (m && m.title) || (el ? document.title : '') || '',
      artist: (m && m.artist) || '',
      album: (m && m.album) || '',
      artwork: absolute(art),
      position: el && isFinite(el.currentTime) ? el.currentTime : 0,
      duration: el && isFinite(el.duration) ? el.duration : 0,
      actions: actions
    };
  };
  let timer = 0, sent = '';
  const schedule = () => {
    if (timer) return;
    timer = setTimeout(() => {
      timer = 0;
      let s;
      try { s = state(); } catch (e) { return; }
      const j = JSON.stringify(s);
      if (j === sent) return;
      sent = j;
      send({type: 'media', media: s});
    }, 250);
  };
  // The position while it plays (Relay keeps it for status; no event for the position alone).
  setInterval(() => { if (playingElement()) schedule(); }, 5000);

  // MARK: Actions from Relay
  const NAMES = {play: 'play', pause: 'pause', next: 'nexttrack', previous: 'previoustrack', seek: 'seekto'};
  Object.defineProperty(window, '__relayMediaAction', {value: (action, value) => {
    const playingEl = playingElement();
    if (action === 'toggle') action = playingEl ? 'pause' : 'play';
    const name = NAMES[action];
    const h = name && handlers[name];
    if (h) {
      try {
        h(action === 'seek' ? {action: name, seekTime: Number(value)} : {action: name});
        schedule();
        return 'handler';
      } catch (e) {}
    }
    const el = playingEl || last || document.querySelector('audio, video');
    if (!el) return 'none';
    try {
      if (action === 'play') { const p = el.play(); if (p && p.catch) p.catch(() => {}); }
      else if (action === 'pause') el.pause();
      else if (action === 'seek' && isFinite(Number(value))) el.currentTime = Number(value);
      else return 'none';
    } catch (e) { return 'none'; }
    schedule();
    return 'element';
  }});
})();
