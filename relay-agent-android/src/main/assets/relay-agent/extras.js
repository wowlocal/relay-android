// Relay Agent Browser extras over Gepetto's page script (see NOTICE): iOS PageScriptExtras.swift, after page-agent
// (MIT, LICENSE-page-agent). Android changes are marked "Android:". Evaluated after page-script.js in the same closure
// set-up (ScriptRuntime), so __gepetto is renamed to the WebView's random namespace here too.
(function () {
  var NS = window.__gepetto;
  if (!NS || NS.extras === true) { return; }
  var baseType = NS.type;
  var baseSnapshot = NS.snapshot;

  // Indexes mean what the agent was shown. Gepetto renumbers on every snapshot, and the native side also
  // observes the page for itself (before an action, for its receipt): those must not move the agent's
  // numbers. Only a snapshot taken with forAgent sets them; until then, in a new document, no index resolves,
  // so an index from another page is never taken for an element of this one. Gepetto's own functions resolve
  // through NS.elementForIndex, so they follow this too.
  var agentRefs = null;
  var agentContexts = null;
  NS.elementForIndex = function (index) {
    var ref = agentRefs ? agentRefs[index] : null;
    return ref ? NS.elementForRef(ref) : null;
  };

  // ---- Helpers (Gepetto's, written again: its own are private) ---------
  function flatParent(n) { return n.assignedSlot || n.parentNode || n.host || null; }
  function flatParentElement(n) {
    var p = flatParent(n);
    while (p && p.nodeType !== 1) p = flatParent(p);
    return p;
  }
  function flatContains(a, b) {
    for (var n = b; n; n = flatParent(n)) { if (n === a) return true; }
    return false;
  }
  function deepHit(doc, x, y) {
    var hit = doc.elementFromPoint(x, y);
    for (var d = 0; hit && hit.shadowRoot && d < 16; d++) {
      var inner = hit.shadowRoot.elementFromPoint ? hit.shadowRoot.elementFromPoint(x, y) : null;
      if (!inner || inner === hit) break;
      hit = inner;
    }
    return hit;
  }
  function win(el) { return el.ownerDocument.defaultView || window; }
  function probePoint(el) {
    var w = win(el), vw = w.innerWidth || 1, vh = w.innerHeight || 1;
    var rs = el.getClientRects();
    if (!rs.length) rs = [el.getBoundingClientRect()];
    for (var i = 0; i < rs.length; i++) {
      var r = rs[i];
      var l = Math.max(r.left, 0), t = Math.max(r.top, 0), rt = Math.min(r.right, vw), b = Math.min(r.bottom, vh);
      if (rt - l >= 1 && b - t >= 1) return { x: (l + rt) / 2, y: (t + b) / 2 };
    }
    var c = el.getBoundingClientRect();
    return { x: c.left + c.width / 2, y: c.top + c.height / 2 };
  }
  function resolve(target) {
    if (typeof target === 'number') return NS.elementForIndex(target);
    if (typeof target === 'string' && /^\d+$/.test(target)) return NS.elementForIndex(parseInt(target, 10));
    if (typeof target === 'string') return document.querySelector(target);
    return null;
  }
  function norm(s) { return String(s || '').replace(/ /g, ' ').replace(/\s+/g, ' ').trim(); }
  function label(el) {
    return norm(el.getAttribute('aria-label') || el.innerText || el.value || el.getAttribute('placeholder') || el.title || '').slice(0, 60);
  }
  function isSecretField(el) {
    if (el.matches('input') && (el.type || '').toLowerCase() === 'password') return true;
    var ac = (el.getAttribute('autocomplete') || '').toLowerCase().split(/\s+/);
    for (var i = 0; i < ac.length; i++) {
      if (/^cc-/.test(ac[i]) || /^(one-time-code|new-password|current-password)$/.test(ac[i])) return true;
    }
    return /card|cvv|cvc|ssn|passcode|passw(or)?d|otp|pin\b/i.test((el.getAttribute('name') || '') + ' ' + (el.id || ''));
  }

  // Associate a cart control with its nearest small product container. Ambiguous groups have no context.
  var CART_ACTION = /\badd\b.*\b(?:cart|basket)\b|в корзину/i;
  function cartContext(el) {
    var titleSelector = '[itemprop="name"],h2,h3,h4,[role="heading"]';
    for (var n = flatParentElement(el), depth = 0; n && n !== el.ownerDocument.body && depth < 5; n = flatParentElement(n), depth++) {
      var text = norm(n.innerText);
      if (!text || text === norm(el.innerText)) continue;
      if (text.length > 200 || n.querySelector('input,textarea,[contenteditable="true"]')) return null;
      var controls = n.querySelectorAll('button,a[href],[role="button"]');
      var count = 0;
      for (var i = 0; i < controls.length; i++) {
        if (CART_ACTION.test(label(controls[i])) && shown(controls[i]) && ++count > 1) return null;
      }
      if (!count) continue;
      var names = n.querySelectorAll(titleSelector);
      if (!names.length) names = n.querySelectorAll('a[href]');
      var titles = new Set();
      for (var j = 0; j < names.length; j++) {
        var title = norm(names[j].innerText);
        if (names[j] !== el && title && shown(names[j]) && !CART_ACTION.test(title)) titles.add(title);
      }
      if (titles.size > 1) return null;
      if (titles.size === 1) return { title: titles.values().next().value, text: text };
    }
    return null;
  }

  function contextStillMatches(index, el) {
    var expected = agentContexts && agentContexts[index];
    if (!expected) return true;
    var current = cartContext(el);
    return current && current.title === expected.title && current.text === expected.text;
  }

  // Into view only when it is not wholly there already (page-agent's scrollIntoViewIfNeeded): a tap on a
  // control in view does not move the page under the person. A control in a frame brings its frame along.
  function reveal(el) {
    var w = win(el), r = el.getBoundingClientRect();
    if (r.top < 0 || r.left < 0 || r.bottom > w.innerHeight || r.right > w.innerWidth) {
      el.scrollIntoView({ block: 'center', inline: 'nearest', behavior: 'instant' });
    }
    try { if (w.frameElement) reveal(w.frameElement); } catch (e) {}
  }
  NS.reveal = function (target) {
    var el = resolve(target);
    if (!el) return false;
    reveal(el);
    return true;
  };

  // ---- Pointer, mouse and touch events ----------------------------------
  // A device with a touch screen gets the events of a finger; anything else page-agent's mouse click.
  function touchScreen(w) { return (w.navigator.maxTouchPoints || 0) > 0 && typeof w.Touch === 'function' && typeof w.TouchEvent === 'function'; }
  // Android: the platform whose finger the tap copies ('android' or 'ios'); ScriptRuntime sets it before install.
  var TAP_STYLE = (window.__RELAY_TAP_STYLE__ || 'android');
  var nextTouchId = 2;   // every touch is a new pointer; the mouse is pointer 1
  // What a mouse is over: the last tap's or hover's target. As on iOS, a tap leaves it there until the next.
  var hovered = null;

  function dispatch(el, Ctor, type, init) {
    try { return el.dispatchEvent(new Ctor(type, init)); } catch (e) { return true; }
  }
  // enter / leave do not bubble and cannot be cancelled; every element entered or left gets its own.
  function eventInit(el, type, p, extra) {
    var w = win(el), bubbles = !/enter$|leave$/.test(type);
    return Object.assign({ bubbles: bubbles, cancelable: bubbles, composed: bubbles, view: w,
                           clientX: p.x, clientY: p.y, screenX: p.x, screenY: p.y }, extra || {});
  }
  function firePointer(el, type, p, extra) {
    var w = win(el), down = type === 'pointerdown';
    return dispatch(el, w.PointerEvent || w.MouseEvent, type, eventInit(el, type, p, Object.assign({
      pointerId: p.id, pointerType: p.type, isPrimary: true,
      width: p.type === 'touch' ? 20 : 1, height: p.type === 'touch' ? 20 : 1, pressure: down ? 0.5 : 0,
      button: down || type === 'pointerup' ? 0 : -1, buttons: down ? 1 : 0 }, extra || {})));
  }
  function fireMouse(el, type, p, extra) {
    var w = win(el);
    return dispatch(el, w.MouseEvent, type, eventInit(el, type, p, Object.assign({
      button: 0, buttons: type === 'mousedown' ? 1 : 0, detail: /down|up|click/.test(type) ? 1 : 0 }, extra || {})));
  }
  function fireTouch(el, type, p) {
    var w = win(el);
    try {
      var t = new w.Touch({ identifier: p.id, target: el, clientX: p.x, clientY: p.y, screenX: p.x, screenY: p.y,
                            pageX: p.x + w.scrollX, pageY: p.y + w.scrollY, radiusX: 10, radiusY: 10, force: 1 });
      var live = type === 'touchstart' ? [t] : [];
      return el.dispatchEvent(new w.TouchEvent(type, { bubbles: true, cancelable: true, composed: true, view: w,
                                                       touches: live, targetTouches: live, changedTouches: [t] }));
    } catch (e) { return true; }
  }
  function ancestors(el) {
    var out = [];
    for (var n = el; n && n.nodeType === 1; n = flatParentElement(n)) out.push(n);
    return out;
  }
  // The pointer moves from `from` to `to` (either may be null): out and leave on what it left, then over and
  // enter on what it reached (outermost first), for each kind in turn ('pointer', 'mouse'), in UI Events order.
  function move(from, to, p, kinds) {
    if (from === to) return;
    var a = from && from.isConnected ? ancestors(from) : [], b = to ? ancestors(to) : [];
    var fire = { pointer: firePointer, mouse: fireMouse };
    var k, i;
    if (a.length) {
      for (k = 0; k < kinds.length; k++) {
        fire[kinds[k]](from, kinds[k] + 'out', p, { relatedTarget: to });
        for (i = 0; i < a.length; i++) { if (b.indexOf(a[i]) === -1) fire[kinds[k]](a[i], kinds[k] + 'leave', p, { relatedTarget: to }); }
      }
    }
    if (b.length) {
      for (k = 0; k < kinds.length; k++) {
        fire[kinds[k]](to, kinds[k] + 'over', p, { relatedTarget: from && from.isConnected ? from : null });
        for (i = b.length - 1; i >= 0; i--) { if (a.indexOf(b[i]) === -1) fire[kinds[k]](b[i], kinds[k] + 'enter', p, { relatedTarget: from && from.isConnected ? from : null }); }
      }
    }
  }
  // The deepest element at the point, when it is part of the target (a label's span, a button's icon), as for
  // a real tap; otherwise the target itself.
  function hitTarget(el, p) {
    var hit = deepHit(el.ownerDocument, p.x, p.y);
    return hit && (hit === el || flatContains(el, hit)) ? hit : el;
  }
  function focusTarget(el) {
    try { if (el.focus) el.focus({ preventScroll: true }); } catch (e) {}
  }
  // Activation (follow a link, submit, toggle a checkbox, open a <summary>) runs for any dispatched click.
  // iOS's own click is a PointerEvent of type mouse (measured).
  // Android: Chrome's click after a finger's tap is a PointerEvent of type touch with the finger's id (measured,
  // docs/relay/AGENT-BROWSER.md §4.0 and the pointer-probe table).
  function fireClick(el, p, finger) {
    var w = win(el);
    return dispatch(el, w.PointerEvent || w.MouseEvent, 'click', eventInit(el, 'click', p, {
      pointerId: finger ? finger.id : 1, pointerType: finger ? 'touch' : 'mouse', isPrimary: true, button: 0, buttons: 0, detail: 1 }));
  }

  // A tap on `el`. Touch screen, as iOS WebKit sends a finger's tap: pointerover / pointerenter, pointerdown,
  // touchstart, pointerup, pointerout / pointerleave, touchend, then, unless the page cancelled the touch
  // (preventDefault on touchstart or touchend, which ends a real tap there too), the compatibility mouse
  // events mouseover / mouseenter, mousemove, mousedown, focus, mouseup and click. A cancelled pointerdown drops
  // mousedown / mouseup but keeps the click (Pointer Events). Elsewhere page-agent's mouse click: hover, then
  // pointerdown / mousedown, focus, pointerup / mouseup, click.
  function tap(el) {
    reveal(el);
    var p = probePoint(el), t = hitTarget(el, p), w = win(el);
    var mouse = { x: p.x, y: p.y, id: 1, type: 'mouse' };
    if (touchScreen(w)) {
      var finger = { x: p.x, y: p.y, id: nextTouchId++, type: 'touch' };
      move(null, t, finger, ['pointer']);
      var down = firePointer(t, 'pointerdown', finger);
      var started = fireTouch(t, 'touchstart', finger);
      firePointer(t, 'pointerup', finger);
      move(t, null, finger, ['pointer']);
      var ended = fireTouch(t, 'touchend', finger);
      if (!started || !ended) return { handled: 'touch' };
      move(hovered, t, mouse, ['mouse']);
      hovered = t;
      markHover(t);
      fireMouse(t, 'mousemove', mouse);
      if (!down || fireMouse(t, 'mousedown', mouse)) focusTarget(el);
      if (down) fireMouse(t, 'mouseup', mouse);
      fireClick(t, p, TAP_STYLE === 'android' ? finger : null);
      return { handled: 'click' };
    }
    move(hovered, t, mouse, ['pointer', 'mouse']);
    hovered = t;
    markHover(t);
    var pressed = firePointer(t, 'pointerdown', mouse);
    if (!pressed || fireMouse(t, 'mousedown', mouse)) focusTarget(el);
    firePointer(t, 'pointerup', mouse);
    if (pressed) fireMouse(t, 'mouseup', mouse);
    fireClick(t, p);
    return { handled: 'click' };
  }

  // ---- CSS :hover --------------------------------------------------------
  // Script cannot set :hover, and many menus and reveals open only with it (`nav li:hover > ul`, `.card:hover
  // .caption`). So every same-origin :hover rule is copied once into a style element of the document with
  // [data-relay-hover] in place of :hover, and the pointer marks the element it rests on and its ancestors
  // with that attribute: hover, and a tap too, which on iOS leaves :hover on the tapped element until the next
  // tap ("sticky hover"). Rules of cross-origin style sheets cannot be read and are not emulated. The elements
  // such a rule reveals something from (the part of the selector up to its :hover, when a combinator follows)
  // are listed in snapshots as kind "hoverable", since nothing else would give them an index.
  var HOVER_ATTR = 'data-relay-hover', HOVER_STYLE = '__relay_hover_css';
  function splitSelectors(text) {
    var out = [], depth = 0, start = 0, quote = null;
    for (var i = 0; i < text.length; i++) {
      var c = text[i];
      if (quote) { if (c === quote && text[i - 1] !== '\\') quote = null; continue; }
      if (c === '"' || c === "'") quote = c;
      else if (c === '(' || c === '[') depth++;
      else if (c === ')' || c === ']') depth--;
      else if (c === ',' && depth === 0) { out.push(text.slice(start, i).trim()); start = i + 1; }
    }
    out.push(text.slice(start).trim());
    return out.filter(function (s) { return s.length > 0; });
  }
  function eachStyleRule(rules, wrappers, fn) {
    for (var i = 0; i < rules.length; i++) {
      var r = rules[i];
      if (typeof r.selectorText === 'string' && r.style) fn(r, wrappers);
      else if (r.cssRules && typeof r.conditionText === 'string') {
        var at = (typeof CSSMediaRule !== 'undefined' && r instanceof CSSMediaRule) ? '@media ' : '@supports ';
        eachStyleRule(r.cssRules, wrappers.concat([at + r.conditionText]), fn);
      } else if (r.cssRules && typeof CSSLayerBlockRule !== 'undefined' && r instanceof CSSLayerBlockRule) {
        eachStyleRule(r.cssRules, wrappers, fn);
      }
    }
  }
  // The document's :hover rules: [{parts: [selectors with :hover], style, wrappers}], cached per style sheet set.
  var hoverCache = new WeakMap();
  function hoverRules(doc) {
    var sheets = doc.styleSheets, key = sheets.length;
    for (var k = 0; k < sheets.length; k++) { try { key += ':' + (sheets[k].cssRules ? sheets[k].cssRules.length : 0); } catch (e) { key += ':x'; } }
    var cached = hoverCache.get(doc);
    if (cached && cached.key === key) return cached.rules;
    var out = [];
    for (var s = 0; s < sheets.length; s++) {
      var sheet = sheets[s], rules;
      if (sheet.ownerNode && sheet.ownerNode.id === HOVER_STYLE) continue;
      try { rules = sheet.cssRules; } catch (e) { continue; }
      if (!rules) continue;
      eachStyleRule(rules, [], function (r, wrappers) {
        if (r.selectorText.indexOf(':hover') === -1) return;
        var parts = splitSelectors(r.selectorText).filter(function (p) { return p.indexOf(':hover') !== -1; });
        if (parts.length) out.push({ parts: parts, style: r.style.cssText, wrappers: wrappers });
      });
    }
    hoverCache.set(doc, { key: key, rules: out });
    return out;
  }
  // `.menu > li:hover > ul` → `.menu > li`: the element whose hover reveals something, or null when the rule
  // only restyles the hovered element itself.
  function hoverBase(part) {
    var at = part.lastIndexOf(':hover');
    var i = at + 6, depth = 0;
    for (; i < part.length; i++) {
      var c = part[i];
      if (c === '(' || c === '[') depth++;
      else if (c === ')' || c === ']') depth--;
      else if (depth === 0 && /[\s>+~]/.test(c)) break;
    }
    if (!/\S/.test(part.slice(i))) return null;
    var base = part.slice(0, i).replace(/:hover/g, '').trim();
    if (!base || /[>+~]$/.test(base)) base += '*';
    return base;
  }
  function installHoverStyle(doc) {
    var rules = hoverRules(doc);
    if (!rules.length) return false;
    var css = rules.map(function (r) {
      var rule = r.parts.map(function (p) { return p.replace(/:hover/g, '[' + HOVER_ATTR + ']'); }).join(', ') + ' { ' + r.style + ' }';
      for (var w = r.wrappers.length - 1; w >= 0; w--) rule = r.wrappers[w] + ' { ' + rule + ' }';
      return rule;
    }).join('\n');
    // Android: a constructed style sheet adopted by the document, not a <style> element, which a page's style-src CSP
    // blocks (docs/relay/AGENT-BROWSER.md §8.6); the element only where constructed sheets are missing.
    var sheet = hoverSheets.get(doc);
    var Sheet = doc.defaultView && doc.defaultView.CSSStyleSheet;
    if (!sheet && Sheet && 'adoptedStyleSheets' in doc) {
      try {
        sheet = new Sheet();
        sheet.__relayCss = '';
        hoverSheets.set(doc, sheet);
      } catch (e) { sheet = null; }
    }
    if (sheet) {
      if (doc.adoptedStyleSheets.indexOf(sheet) === -1) doc.adoptedStyleSheets = doc.adoptedStyleSheets.concat([sheet]);
      if (sheet.__relayCss !== css) { try { sheet.replaceSync(css); } catch (e) {} sheet.__relayCss = css; }
      return true;
    }
    var style = doc.getElementById(HOVER_STYLE);
    if (!style) {
      style = doc.createElement('style');
      style.id = HOVER_STYLE;
      (doc.head || doc.documentElement).appendChild(style);
    }
    if (style.textContent !== css) style.textContent = css;
    return true;
  }
  var hoverSheets = new WeakMap();
  var hoverMarked = [];
  function markHover(t) {
    for (var i = 0; i < hoverMarked.length; i++) { try { hoverMarked[i].removeAttribute(HOVER_ATTR); } catch (e) {} }
    hoverMarked = [];
    if (!t || !installHoverStyle(t.ownerDocument)) return;
    hoverMarked = ancestors(t);
    for (var j = 0; j < hoverMarked.length; j++) hoverMarked[j].setAttribute(HOVER_ATTR, '');
  }
  function hoverableName(el) {
    var img = el.querySelector ? el.querySelector('img[alt]') : null;
    return norm(el.getAttribute('aria-label') || el.title || (img && img.alt) || el.innerText || '').slice(0, 60) ||
      el.tagName.toLowerCase() + (el.classList && el.classList.length ? '.' + el.classList[0] : '');
  }
  function shown(el) {
    var r = el.getBoundingClientRect();
    if (r.width < 2 || r.height < 2) return false;
    var cs = win(el).getComputedStyle(el);
    return cs.visibility !== 'hidden' && cs.display !== 'none' && parseFloat(cs.opacity || '1') > 0.05;
  }
  // Elements a :hover rule reveals something from, on screen (or anywhere with viewportOnly false), that the
  // snapshot does not list already and that hold no listed element (hovering that one hovers them too).
  function hoverables(listed, viewportOnly, max) {
    var out = [], seen = new Set(listed);
    var rules = hoverRules(document), bases = [];
    for (var i = 0; i < rules.length; i++) {
      for (var j = 0; j < rules[i].parts.length; j++) {
        var b = hoverBase(rules[i].parts[j]);
        if (b && bases.indexOf(b) === -1) bases.push(b);
      }
    }
    for (var k = 0; k < bases.length && out.length < max; k++) {
      var found;
      try { found = document.querySelectorAll(bases[k]); } catch (e) { continue; }
      for (var m = 0; m < found.length && out.length < max; m++) {
        var el = found[m];
        if (seen.has(el) || el === document.documentElement || el === document.body) continue;
        seen.add(el);
        if (el.closest && el.closest('#__gep_overlay')) continue;
        var holds = false;
        for (var n = 0; n < listed.length && !holds; n++) holds = listed[n] && (listed[n] === el || flatContains(el, listed[n]) || flatContains(listed[n], el));
        if (holds || !shown(el)) continue;
        var r = el.getBoundingClientRect(), vw = window.innerWidth, vh = window.innerHeight;
        var inView = r.bottom > 0 && r.right > 0 && r.top < vh && r.left < vw;
        if (viewportOnly && !inView) continue;
        if (inView) {
          var p = probePoint(el), hit = deepHit(document, p.x, p.y);
          if (hit && hit !== el && !flatContains(el, hit)) continue;
        }
        out.push({ el: el, box: { x: r.left, y: r.top, w: r.width, h: r.height }, inView: inView });
      }
    }
    return out;
  }
  var hoverRefCount = 0;

  NS.click = function (target, structured) {
    var el = resolve(target);
    if (!el) return { ok: false, error: 'no element for ' + target };
    if (structured && agentContexts && agentContexts[target] && (!contextStillMatches(target, el) ||
        !NS.tapInfo(target).onScreen)) return { ok: false, error: 'element context or visibility changed; read the page again' };
    var before = location.href, r;
    try { r = tap(el); } catch (e) { return { ok: false, error: String(e) }; }
    return { ok: true, text: label(el), urlBefore: before, handled: r.handled };
  };

  // The pointer rests on `el` without pressing: menus that open on mouseenter / pointerenter. Always a mouse
  // (pointerType mouse): a finger has no hover, so pages only open such menus for a mouse. CSS :hover cannot
  // be set from script; only a real pointer does that.
  NS.hover = function (target) {
    var el = resolve(target);
    if (!el) return { ok: false, error: 'no element for ' + target };
    try {
      reveal(el);
      var p = probePoint(el), t = hitTarget(el, p), mouse = { x: p.x, y: p.y, id: 1, type: 'mouse' };
      move(hovered, t, mouse, ['pointer', 'mouse']);
      hovered = t;
      markHover(t);
      firePointer(t, 'pointermove', mouse);
      fireMouse(t, 'mousemove', mouse);
    } catch (e) { return { ok: false, error: String(e) }; }
    return { ok: true, text: label(el) };
  };

  // A synthetic key event moves no slider: on a focused <input type=range> the arrow keys, Home and End do
  // what the browser does for a real key (unless the page cancels the keydown), then input and change.
  var basePressKey = NS.pressKey;
  var RANGE_KEYS = { ArrowRight: 1, ArrowUp: 1, ArrowLeft: -1, ArrowDown: -1, Home: 'min', End: 'max' };
  NS.pressKey = function (key) {
    var el = document.activeElement;
    for (var d = 0; el && el.shadowRoot && el.shadowRoot.activeElement && d < 16; d++) el = el.shadowRoot.activeElement;
    if (!el || !el.matches || !el.matches('input[type=range]') || !(key in RANGE_KEYS) || el.disabled) return basePressKey(key);
    var codes = { ArrowRight: 39, ArrowUp: 38, ArrowLeft: 37, ArrowDown: 40, Home: 36, End: 35 };
    var opts = { bubbles: true, cancelable: true, key: key, code: key, keyCode: codes[key], which: codes[key] };
    var before = el.value;
    if (el.dispatchEvent(new KeyboardEvent('keydown', opts))) {
      var how = RANGE_KEYS[key];
      if (how === 'min') el.value = el.min || '0';
      else if (how === 'max') el.value = el.max || '100';
      else { try { how > 0 ? el.stepUp() : el.stepDown(); } catch (e) {} }
      if (el.value !== before) {
        el.dispatchEvent(new Event('input', { bubbles: true }));
        el.dispatchEvent(new Event('change', { bubbles: true }));
      }
    }
    el.dispatchEvent(new KeyboardEvent('keyup', opts));
    return { ok: true, target: 'input', value: el.value };
  };

  // ---- Rich text editors -----------------------------------------------
  // The element that takes the text: the editing host (the outermost contenteditable) of `el` or of the first
  // editable element inside it.
  function editingHost(el) {
    if (!el.isContentEditable) {
      var inner = el.querySelector ? el.querySelector('[contenteditable]:not([contenteditable="false"])') : null;
      if (!inner || !inner.isContentEditable) return null;
      el = inner;
    }
    for (var p = flatParentElement(el); p && p.isContentEditable; p = flatParentElement(p)) el = p;
    return el;
  }
  function selectContents(el) {
    var doc = el.ownerDocument, sel = win(el).getSelection(), range = doc.createRange();
    range.selectNodeContents(el);
    sel.removeAllRanges();
    sel.addRange(range);
  }
  // The agent types without a keyboard: inputmode="none" keeps the on-screen keyboard down while the field has
  // focus, and the page's own inputmode comes back when it loses focus (as Gepetto's type does).
  function keyboardOff(el) {
    if (el.__gepInputMode === undefined) {
      el.__gepInputMode = el.hasAttribute('inputmode') ? el.getAttribute('inputmode') : null;
      el.addEventListener('blur', function restore() {
        el.removeEventListener('blur', restore);
        if (el.__gepInputMode === null) el.removeAttribute('inputmode');
        else el.setAttribute('inputmode', el.__gepInputMode);
        el.__gepInputMode = undefined;
      });
    }
    el.setAttribute('inputmode', 'none');
  }
  function inputEvent(type, inputType, data) {
    return new InputEvent(type, { bubbles: true, cancelable: type === 'beforeinput', composed: true, inputType: inputType, data: data });
  }

  // Inputs, textareas and selects keep Gepetto's typing. Anything else is tapped first (an editor may set
  // itself up on a tap), then its editing host gets the text: beforeinput / input for deleteContent and
  // insertText, the DOM written only where the page did not cancel them. The native side waits for the editor
  // to take that in, then calls typeRichFinish.
  NS.type = function (target, value, submit) {
    var el = resolve(target);
    if (!el) return { ok: false, error: 'no element for ' + target };
    if (el.matches('input, textarea, select')) return baseType(target, value, submit);
    tap(el);
    var host = editingHost(el);
    if (!host) return { ok: false, error: 'not a text field; type into a field, or tap this first' };
    keyboardOff(host);
    focusTarget(host);
    selectContents(host);
    var text = String(value);
    if (host.dispatchEvent(inputEvent('beforeinput', 'deleteContent', null))) {
      host.innerText = '';
      host.dispatchEvent(inputEvent('input', 'deleteContent', null));
    }
    if (host.dispatchEvent(inputEvent('beforeinput', 'insertText', text))) {
      host.innerText = text;
      host.dispatchEvent(inputEvent('input', 'insertText', text));
    }
    return { ok: true, rich: true, label: label(host) };
  };

  // Checks that the text landed; if not, selects the editor's contents and types with the browser's editing
  // commands (execCommand delete + insertText, which editors handle like typing). Then change, Enter when
  // asked, and blur.
  NS.typeRichFinish = function (target, value, submit) {
    var el = resolve(target);
    var host = el && editingHost(el);
    if (!host) return { ok: false, error: 'the field is gone' };
    var method = 'events';
    if (norm(host.innerText) !== norm(value)) {
      method = 'execCommand';
      focusTarget(host);
      selectContents(host);
      host.ownerDocument.execCommand('delete', false);
      host.ownerDocument.execCommand('insertText', false, String(value));
    }
    var landed = norm(host.innerText) === norm(value);
    host.dispatchEvent(new Event('change', { bubbles: true }));
    if (submit) {
      var k = { bubbles: true, cancelable: true, key: 'Enter', code: 'Enter', keyCode: 13, which: 13 };
      host.dispatchEvent(new KeyboardEvent('keydown', k));
      host.dispatchEvent(new KeyboardEvent('keypress', k));
      host.dispatchEvent(new KeyboardEvent('keyup', k));
    }
    if (host.blur) host.blur();
    return { ok: true, method: method, landed: landed, shown: isSecretField(host) ? '' : norm(host.innerText).slice(0, 80) };
  };

  // Whether a rich editor still shows `value` (an editor may put its own model back a moment later).
  NS.richShows = function (target, value) {
    var el = resolve(target);
    var host = el && editingHost(el);
    if (!host) return { ok: false };
    var shown = norm(host.innerText);
    return { ok: true, matches: shown === norm(value), shown: isSecretField(host) ? '' : shown.slice(0, 80) };
  };

  // Gepetto lists a contenteditable element as a textarea but reads its value from .value, which it lacks:
  // report the text it holds as its value instead (never a secret's), and its label without that text.
  NS.snapshot = function (opts) {
    if (opts && opts.clearHighlight) NS.clearHighlight();
    var snap = baseSnapshot(opts);
    // Elements that reveal something only on CSS :hover get an index too (kind "hoverable"), in reading order.
    try {
      var listedEls = snap.elements.map(function (e) { return NS.elementForRef(e.ref); });
      var room = Math.max(0, ((opts && opts.maxElements) || 60) + 15 - snap.elements.length);
      var extra = room ? hoverables(listedEls, !opts || opts.viewportOnly !== false, Math.min(room, 15)) : [];
      if (extra.length) {
        for (var h = 0; h < extra.length; h++) {
          var hel = extra[h].el, href = hel.getAttribute('data-gep-ref');
          if (!href) { href = 'hv' + Date.now().toString(36) + '-' + (hoverRefCount++); hel.setAttribute('data-gep-ref', href); }
          snap.elements.push({ index: -1, ref: href, kind: 'hoverable', tag: hel.tagName.toLowerCase(), text: hoverableName(hel),
                               box: extra[h].box, inView: extra[h].inView });
        }
        snap.elements.sort(function (a, b) { return (a.box.y - b.box.y) || (a.box.x - b.box.x); });
        for (var q = 0; q < snap.elements.length; q++) snap.elements[q].index = q;
      }
    } catch (e) {}
    if (opts && opts.forAgent) {
      agentRefs = snap.elements.map(function (e) { return e.ref; });
      agentContexts = null;
    }
    for (var i = 0; i < snap.elements.length; i++) {
      var entry = snap.elements[i];
      if (opts && opts.structured && (entry.kind === 'button' || entry.kind === 'link') && CART_ACTION.test(entry.text)) {
        var control = NS.elementForRef(entry.ref);
        var context = null;
        try { context = control && cartContext(control); } catch (e) {}
        if (context) {
          entry.context = context;
          if (opts.forAgent) {
            if (!agentContexts) agentContexts = [];
            agentContexts[entry.index] = context;
          }
        }
      }
      if (entry.kind !== 'textarea' || entry.tag === 'textarea') continue;
      var el = NS.elementForRef(entry.ref);
      if (!el || !el.isContentEditable) continue;
      var t = norm(el.innerText);
      entry.filled = t.length > 0;
      if (isSecretField(el)) { entry.secret = true; entry.value = ''; } else { entry.value = t.slice(0, 60); }
      if (!el.getAttribute('aria-label')) entry.text = '';
      var hint = el.getAttribute('data-placeholder') || el.getAttribute('placeholder') || el.getAttribute('aria-placeholder');
      if (hint) entry.placeholder = hint.slice(0, 60);
    }
    if (opts && opts.structured) {
      try { snap.blockers = NS.blockers(); } catch (e) {}
      try { snap.sideways = NS.sideways(snap.elements.length); } catch (e) {}
    }
    // The page's mark with this very walk (docs/relay-browser-speed.md): the next action compares the page with it.
    try { snap.mark = NS.pageMark(); } catch (e) {}
    return snap;
  };

  // ---- Scrolling ------------------------------------------------------
  var OVERFLOWS = /(auto|scroll|overlay)/;
  // Can `el` scroll along `axis` ('x' or 'y'), and, with a direction (+1 / -1), still move that way?
  function canScroll(el, axis, dir) {
    var cs = win(el).getComputedStyle(el);
    if (!OVERFLOWS.test(axis === 'x' ? cs.overflowX : cs.overflowY)) return false;
    var size = axis === 'x' ? el.scrollWidth - el.clientWidth : el.scrollHeight - el.clientHeight;
    if (size <= 2) return false;
    if (!dir) return true;
    var pos = axis === 'x' ? Math.abs(el.scrollLeft) : el.scrollTop;   // RTL scrollLeft runs negative
    return dir > 0 ? pos < size - 2 : pos > 1;
  }
  function edges(el, axis) {
    var size = axis === 'x' ? el.scrollWidth - el.clientWidth : el.scrollHeight - el.clientHeight;
    var pos = axis === 'x' ? Math.abs(el.scrollLeft) : el.scrollTop;
    return { atStart: pos <= 1, atEnd: pos >= size - 2, hiddenBefore: Math.round(pos), hiddenAfter: Math.round(Math.max(0, size - pos)) };
  }
  function pageEdges(axis) {
    var se = document.scrollingElement || document.documentElement;
    var size = axis === 'x' ? se.scrollWidth - window.innerWidth : se.scrollHeight - window.innerHeight;
    var pos = axis === 'x' ? window.scrollX : window.scrollY;
    return { atStart: pos <= 1, atEnd: pos >= size - 2, size: size };
  }
  function describe(el) {
    var name = el.getAttribute('aria-label') || '';
    var by = el.getAttribute('aria-labelledby');
    if (!name && by) { var l = el.ownerDocument.getElementById(by); if (l) name = l.textContent || ''; }
    name = norm(name || el.innerText || '');
    if (!name) return '<' + el.tagName.toLowerCase() + '>';
    return '“' + (name.length > 40 ? name.slice(0, 39) + '…' : name) + '”';
  }
  function scrollEl(el, axis, delta) {
    var before = axis === 'x' ? el.scrollLeft : el.scrollTop;
    el.scrollBy(axis === 'x' ? { left: delta, top: 0, behavior: 'instant' } : { left: 0, top: delta, behavior: 'instant' });
    var after = axis === 'x' ? el.scrollLeft : el.scrollTop;
    var e = edges(el, axis);
    return { ok: true, where: 'container', label: describe(el), moved: Math.round(Math.abs(after - before)), atStart: e.atStart, atEnd: e.atEnd };
  }
  function scrollPage(axis, delta) {
    var before = axis === 'x' ? window.scrollX : window.scrollY;
    window.scrollBy(axis === 'x' ? { left: delta, top: 0, behavior: 'instant' } : { left: 0, top: delta, behavior: 'instant' });
    var after = axis === 'x' ? window.scrollX : window.scrollY;
    var e = pageEdges(axis);
    return { ok: true, where: 'page', moved: Math.round(Math.abs(after - before)), atStart: e.atStart, atEnd: e.atEnd };
  }
  // Every element that scrolls sideways, through open shadow roots.
  function sidewaysScrollers() {
    var out = [];
    (function visit(root) {
      var all = root.querySelectorAll('*');
      for (var i = 0; i < all.length; i++) {
        var el = all[i];
        if (el.scrollWidth > el.clientWidth + 2 && el.id !== '__gep_overlay' && canScroll(el, 'x', 0)) out.push(el);
        if (el.shadowRoot) visit(el.shadowRoot);
      }
    })(document);
    return out;
  }
  function onScreen(el) {
    var r = el.getBoundingClientRect();
    return r.width >= 1 && r.height >= 8 && r.bottom > 0 && r.top < window.innerHeight && r.right > 0 && r.left < window.innerWidth;
  }

  // dir +1 right / -1 left. What a finger swiping at the viewport centre would move: the innermost sideways
  // scroller there that can still move that way, else the page, else the sideways scroller on screen nearest
  // to the centre (page-agent's fallback search; Gepetto's isScroller / largestScroller sideways).
  NS.scrollX = function (dir) {
    var cx = window.innerWidth / 2, cy = window.innerHeight / 2;
    for (var n = deepHit(document, cx, cy); n && n !== document.documentElement; n = flatParentElement(n)) {
      if (canScroll(n, 'x', dir)) return scrollEl(n, 'x', dir * Math.max(80, n.clientWidth * 0.8));
    }
    var page = pageEdges('x');
    if (page.size > 2 && (dir > 0 ? !page.atEnd : !page.atStart)) return scrollPage('x', dir * window.innerWidth * 0.8);
    var best = null, bestDistance = Infinity, stuck = null;
    var list = sidewaysScrollers();
    for (var i = 0; i < list.length; i++) {
      var el = list[i];
      if (!onScreen(el)) continue;
      var r = el.getBoundingClientRect();
      var dx = Math.max(r.left - cx, 0, cx - r.right), dy = Math.max(r.top - cy, 0, cy - r.bottom);
      var distance = Math.sqrt(dx * dx + dy * dy);
      if (!canScroll(el, 'x', dir)) { if (!stuck) stuck = el; continue; }
      if (distance < bestDistance) { best = el; bestDistance = distance; }
    }
    if (best) return scrollEl(best, 'x', dir * Math.max(80, best.clientWidth * 0.8));
    if (stuck) { var e = edges(stuck, 'x'); return { ok: true, where: 'container', label: describe(stuck), moved: 0, atStart: e.atStart, atEnd: e.atEnd }; }
    return { ok: false, error: 'nothing on screen scrolls sideways' };
  };

  // The nearest container of element `target` (the element itself included) that scrolls in `direction`
  // (up, down, left, right, top, bottom) and can still move that way; the page when none can.
  NS.scrollElement = function (target, direction) {
    var el = resolve(target);
    if (!el) return { ok: false, error: 'no element for ' + target };
    var axis = direction === 'left' || direction === 'right' ? 'x' : 'y';
    var dir = direction === 'right' || direction === 'down' || direction === 'bottom' ? 1 : -1;
    var toEdge = direction === 'top' || direction === 'bottom';
    for (var n = el; n && n !== document.documentElement && n !== document.body; n = flatParentElement(n)) {
      if (!canScroll(n, axis, dir)) continue;
      var size = axis === 'x' ? n.clientWidth : n.clientHeight;
      return scrollEl(n, axis, dir * (toEdge ? 1e7 : Math.max(80, size * 0.8)));
    }
    var page = pageEdges(axis);
    if (page.size > 2 && (dir > 0 ? !page.atEnd : !page.atStart)) {
      return scrollPage(axis, dir * (toEdge ? 1e7 : (axis === 'x' ? window.innerWidth : window.innerHeight) * 0.8));
    }
    return { ok: false, error: 'nothing that holds it can scroll ' + (toEdge ? 'to the ' : '') + direction + ' any further' };
  };

  // Sideways scrollers on screen with something hidden to a side (a carousel, a wide table), with the
  // indexes of the last snapshot's elements inside them (`count` of them), so the agent knows to scroll them.
  NS.sideways = function (count) {
    var out = [];
    var list = sidewaysScrollers();
    for (var i = 0; i < list.length && out.length < 4; i++) {
      var el = list[i];
      if (!onScreen(el)) continue;
      var e = edges(el, 'x');
      if (e.hiddenBefore < 8 && e.hiddenAfter < 8) continue;
      var inside = [];
      for (var k = 0; k < count; k++) {
        var c = NS.elementForIndex(k);
        if (c && flatContains(el, c)) inside.push(k);
      }
      out.push({ label: describe(el), left: e.hiddenBefore, right: e.hiddenAfter, indexes: inside });
    }
    var page = pageEdges('x');
    if (page.size > 8) out.push({ page: true, left: Math.round(window.scrollX), right: Math.round(page.size - window.scrollX), indexes: [] });
    return out;
  };

  // ---- Android: native input and "did anything happen" ------------------
  // The page's own changes since install: DOM mutations other than the agent's (refs, hover marks, the overlay, its
  // style) and window.open calls. The native side compares it around a synthetic tap or key: unchanged means the page
  // ignored the synthetic event, and a real MotionEvent / KeyEvent follows (docs/relay/AGENT-BROWSER.md §4.2).
  var pageChanges = 0;
  function agentNode(n) {
    for (var x = n; x; x = x.parentNode) { if (x.id === '__gep_overlay' || x.id === HOVER_STYLE) return true; }
    return false;
  }
  var observedDocs = new WeakSet();
  function observeDoc(doc) {
    if (!doc || observedDocs.has(doc)) return;
    observedDocs.add(doc);
    try {
      new MutationObserver(onMutations).observe(doc.documentElement, { childList: true, subtree: true, attributes: true, characterData: true });
    } catch (e) {}
  }
  function onMutations(list) {
      for (var i = 0; i < list.length; i++) {
        var m = list[i];
        if (m.type === 'attributes' && (m.attributeName === 'data-gep-ref' || m.attributeName === HOVER_ATTR)) continue;
        if (agentNode(m.target)) continue;
        if (m.type === 'childList') {
          var mine = true, k;
          for (k = 0; k < m.addedNodes.length; k++) if (!agentNode(m.addedNodes[k])) mine = false;
          for (k = 0; k < m.removedNodes.length; k++) if (m.removedNodes[k].id !== '__gep_overlay') mine = false;
          if (mine && (m.addedNodes.length || m.removedNodes.length)) continue;
        }
        pageChanges++;
        return;
      }
  }
  // The top document now; a same-origin frame's document when the agent first aims at an element in it (tapInfo).
  observeDoc(document);
  try {
    var pageOpen = window.open;
    if (typeof pageOpen === 'function') {
      window.open = function () { pageChanges++; return pageOpen.apply(this, arguments); };
    }
  } catch (e) {}
  NS.changes = function () { return pageChanges; };

  // Where a real tap on `target` lands, in the top document's viewport (CSS px), whether it is on screen and not
  // covered there, and whether the target needs a trusted tap (a file chooser opens only for one).
  NS.tapInfo = function (target) {
    var el = resolve(target);
    if (!el) return { ok: false, error: 'no element for ' + target };
    observeDoc(el.ownerDocument);
    reveal(el);
    var p = probePoint(el), off = { x: 0, y: 0 };
    try {
      for (var w = win(el); w && w !== window.top && w.frameElement; w = w.parent) {
        var fr = w.frameElement.getBoundingClientRect();
        off.x += fr.left; off.y += fr.top;
      }
    } catch (e) {}
    var x = p.x + off.x, y = p.y + off.y;
    var vw = window.innerWidth, vh = window.innerHeight;
    var hit = deepHit(document, x, y);
    var inFrame = off.x !== 0 || off.y !== 0;
    var covered = !hit || !(hit === el || flatContains(el, hit) || (inFrame && hit.tagName === 'IFRAME'));
    var file = el.matches('input[type=file]') || (el.matches('label') && el.control && el.control.matches('input[type=file]'));
    // A second, trusted tap after a synthetic one that changed nothing only where the browser's own default action
    // was expected and did not happen (a link, a submit button, a summary): a script handler that changed nothing
    // visible (a request, an in-memory toggle) would otherwise run twice.
    var href = el.matches('a[href]') ? (el.getAttribute('href') || '').trim().toLowerCase() : null;
    var retryable = (href !== null && href !== '' && href.charAt(0) !== '#' && href.indexOf('javascript:') !== 0) ||
      (el.matches('button[type=submit], button:not([type]), input[type=submit], input[type=image]') && !!el.form) ||
      el.matches('summary');
    // A trusted tap on these opens Chromium's own UI (a picker, the file chooser): never natively on a staged page
    // (docs/relay/AGENT-OFFSCREEN.md, review B5).
    var pickers = 'select, option, input[type=date], input[type=time], input[type=datetime-local], input[type=month], ' +
      'input[type=week], input[type=color], input[type=file]';
    var picker = el.matches(pickers) || !!(el.closest && el.closest('select')) ||
      (el.matches('label') && !!el.control && el.control.matches(pickers));
    var vv = window.visualViewport;
    return { ok: true, x: x, y: y, onScreen: x >= 0 && y >= 0 && x <= vw && y <= vh && !covered, covered: covered,
             activation: !!file, retryable: retryable, picker: picker, vvLeft: vv ? vv.offsetLeft : 0, vvTop: vv ? vv.offsetTop : 0, vvWidth: vv ? vv.width : vw,
             innerWidth: vw, tag: el.tagName.toLowerCase() };
  };

  NS.prepareTap = function (index) {
    var el = resolve(index);
    if (!el) return { ok: false, error: 'no element for ' + index };
    if (!contextStillMatches(index, el)) return { ok: false, error: 'element context changed; read the page again' };
    var info = NS.tapInfo(index);
    if (info.ok) {
      NS.highlight(index, '#2AABEE', '');
      info.contextual = !!(agentContexts && agentContexts[index]);
      if (info.retryable && !info.contextual) info.changes = NS.changes();
    }
    return info;
  };

  // Native typing on an agent's offscreen page (AGENT-OFFSCREEN §8): a plain field (input of a text kind, textarea)
  // gets focus with its text selected, so the keys that follow replace it; anything else is typed synthetically.
  NS.prepareNativeText = function (target) {
    var el = resolve(target);
    if (!el) return { ok: false, error: 'no element for ' + target };
    var plain = el.matches('textarea, input:not([type]), input[type=text], input[type=search], input[type=email], ' +
      'input[type=url], input[type=tel], input[type=password], input[type=number]') && !el.readOnly && !el.disabled;
    if (!plain) return { ok: true, plain: false };
    try { el.focus(); } catch (e) {}
    try { if (typeof el.select === 'function') el.select(); } catch (e) {}
    return { ok: true, plain: true, focused: el.ownerDocument.activeElement === el };
  };
  NS.fieldValue = function (target) {
    var el = resolve(target);
    return el && typeof el.value === 'string' ? el.value : null;
  };

  // How long until the page has been quiet for quietMs (0: settled now; -1: the document is not ready). The native wait
  // sleeps exactly that long instead of polling on a fixed beat (docs/relay-browser-speed.md); isSettled's rule.
  NS.settleLeft = function (quietMs) {
    quietMs = quietMs || 300;
    if (document.readyState !== 'complete' && document.readyState !== 'interactive') return -1;
    var q = NS.quietMs();
    return q >= quietMs ? 0 : Math.ceil(quietMs - q);
  };

  // A load that runs long (docs/relay-browser-speed.md): which document this is (a new id in every document the scripts
  // go into), whether it is parsed, and how long its DOM has been quiet.
  var documentId = Date.now().toString(36) + Math.random().toString(36).slice(2, 8);
  // parsed: DOMContentLoaded has finished, so deferred and module scripts have run (an app shell's empty root before
  // its bundle is not a page yet).
  NS.loadState = function () {
    var nav = null;
    try { nav = performance.getEntriesByType('navigation')[0]; } catch (e) {}
    var parsed = document.readyState === 'complete' || (document.readyState === 'interactive' && !!nav && nav.domContentLoadedEventEnd > 0);
    return { doc: documentId, parsed: parsed, quiet: Math.round(NS.quietMs()) };
  };
  // The person's own input on this page (trusted pointer, key, wheel and touch events): part of the mark.
  var personInput = 0;
  ['pointerdown', 'keydown', 'wheel', 'touchstart', 'input'].forEach(function (t) {
    document.addEventListener(t, function (e) { if (e.isTrusted) personInput++; }, { capture: true, passive: true });
  });
  // What the page is now, cheaply: this document, its own DOM changes so far (Gepetto's count: not the agent's refs and
  // overlay), the scroll, the viewport and the address. Equal marks mean the agent's last look still shows it.
  NS.pageMark = function () {
    var vv = window.visualViewport;
    return [documentId, NS.mutationCount(), personInput, Math.round(window.scrollX), Math.round(window.scrollY), window.innerWidth,
            window.innerHeight, vv ? [Math.round(vv.scale * 100), Math.round(vv.offsetLeft), Math.round(vv.offsetTop)].join(',') : '',
            location.href].join('|');
  };

  // ---- Relay browser v2 (docs/relay-browser-v2.md, 1.4 and 1.5; iOS PageScriptExtras, the same code) ----
  // The step's label beside the ring, the "needs you" spotlight, and the focused field brought back into view when
  // the page's height changes (the dock under it, the keyboard). All of it lives in #__gep_overlay, which settle
  // and snapshots ignore, and none of it takes a touch (pointer-events: none).
  function relayOverlay() {
    var o = document.getElementById('__gep_overlay');
    if (!o) {
      o = document.createElement('div');
      o.id = '__gep_overlay';
      o.setAttribute('aria-hidden', 'true');
      o.style.cssText = 'position:fixed;inset:0;pointer-events:none;z-index:2147483646;';
      (document.body || document.documentElement).appendChild(o);
    }
    return o;
  }
  function relayRemove(cls) {
    var o = document.getElementById('__gep_overlay'); if (!o) return;
    var l = o.querySelectorAll('.' + cls); for (var i = 0; i < l.length; i++) l[i].remove();
  }
  // Where an element of a same-origin frame is in this window.
  function relayOffset(el) {
    var x = 0, y = 0, w = el.ownerDocument && el.ownerDocument.defaultView;
    try {
      while (w && w !== window && w.frameElement) {
        var fr = w.frameElement.getBoundingClientRect();
        x += fr.left + (w.frameElement.clientLeft || 0); y += fr.top + (w.frameElement.clientTop || 0);
        w = w.parent;
      }
    } catch (e) {}
    return { x: x, y: y };
  }
  function relayLabelAt(rect, text, color) {
    relayRemove('__relay_label');
    if (!text) return;
    var o = relayOverlay();
    var tag = document.createElement('div');
    tag.className = '__relay_label';
    tag.textContent = text;
    tag.style.cssText = 'position:absolute;left:0;top:0;max-width:' + Math.max(120, window.innerWidth - 24) + 'px;' +
      'white-space:nowrap;overflow:hidden;text-overflow:ellipsis;box-sizing:border-box;' +
      'font:600 13px/18px system-ui,-apple-system,Roboto,sans-serif;color:#fff;background:' + color + ';' +
      'padding:3px 10px;border-radius:12px;box-shadow:0 2px 8px rgba(0,0,0,.25);opacity:0;transition:opacity .2s ease;';
    o.appendChild(tag);
    var w = tag.offsetWidth, h = tag.offsetHeight;
    var left = Math.min(Math.max(8, rect.left + rect.width / 2 - w / 2), window.innerWidth - w - 8);
    var top = rect.top - h - 6;
    if (top < 8) top = Math.min(rect.top + rect.height + 6, window.innerHeight - h - 8);
    tag.style.left = Math.max(8, left) + 'px';
    tag.style.top = Math.max(8, top) + 'px';
    requestAnimationFrame(function () { tag.style.opacity = '1'; });
  }
  function relayRingRect() {
    var o = document.getElementById('__gep_overlay'); if (!o) return null;
    var rings = o.querySelectorAll('.__gep_ring'); if (!rings.length) return null;
    var ring = rings[rings.length - 1];
    var l = parseFloat(ring.style.left), t = parseFloat(ring.style.top), w = parseFloat(ring.style.width), h = parseFloat(ring.style.height);
    if (!isFinite(l) || !isFinite(t)) return null;
    return { left: l, top: t, width: w, height: h };
  }
  var relayBaseHighlight = NS.highlight, relayBaseHighlightAt = NS.highlightAt, relayBaseClear = NS.clearHighlight;
  function relayDropFading() {
    var o = document.getElementById('__gep_overlay'); if (!o) return;
    var l = o.querySelectorAll('.__relay_fading'); for (var i = 0; i < l.length; i++) l[i].remove();
  }
  NS.highlight = function (target, accent, label) {
    relayDropFading();
    var ok = relayBaseHighlight(target, accent, '');
    if (ok && label) { var r = relayRingRect(); if (r) relayLabelAt(r, label, accent || '#7B61FF'); }
    return ok;
  };
  // Android: Gepetto's script here has no highlightAt (no tap_at verb); the label follows it once it has one.
  if (relayBaseHighlightAt) NS.highlightAt = function (x, y, m, accent, label) {
    relayDropFading();
    var ok = relayBaseHighlightAt(x, y, m, accent);
    if (ok && label) { var r = relayRingRect(); if (r) relayLabelAt(r, label, accent || '#7B61FF'); }
    return ok;
  };
  // The ring and its label stay a moment after the step (the person reads what the agent just did), then fade;
  // `now` takes them off at once (before the bot's own screenshot).
  NS.clearHighlight = function (now) {
    var o = document.getElementById('__gep_overlay');
    var marks = o ? Array.prototype.slice.call(o.querySelectorAll('.__gep_ring, .__relay_label')) : [];
    if (now === 'now' || !marks.length) {
      if (relayBaseClear) relayBaseClear();
      relayRemove('__relay_label');
      return true;
    }
    marks.forEach(function (m) { m.classList.add('__relay_fading'); m.style.transition = 'opacity .5s ease .7s'; m.style.opacity = '0'; });
    setTimeout(function () { marks.forEach(function (m) { if (m.parentNode) m.remove(); }); }, 1300);
    return true;
  };

  // The spotlight: an orange ring that follows the field and a dim around it, until the hand-over ends. The dim
  // goes at the person's first focus inside the field; the ring stays.
  var spot = null;
  function spotPlace() {
    if (!spot) return;
    if (!spot.el.isConnected) { NS.relayClearSpotlight(); return; }
    var r = spot.el.getBoundingClientRect(), off = relayOffset(spot.el);
    var s = spot.ring.style;
    s.left = (r.left + off.x - 5) + 'px'; s.top = (r.top + off.y - 5) + 'px';
    s.width = (r.width + 10) + 'px'; s.height = (r.height + 10) + 'px';
    spot.raf = requestAnimationFrame(spotPlace);
  }
  function spotFocus(e) {
    if (!spot || !spot.dim) return;
    var t = e.target;
    if (t && (t === spot.el || (spot.el.contains && spot.el.contains(t)))) {
      spot.dim = false;
      spot.ring.style.boxShadow = '0 0 0 4px rgba(255,159,10,.35)';
    }
  }
  NS.relaySpotlight = function (index) {
    NS.relayClearSpotlight();
    var el = NS.elementForIndex(index);
    if (!el) return false;
    var ring = document.createElement('div');
    ring.className = '__relay_spot';
    ring.style.cssText = 'position:absolute;border:2.5px solid #FF9F0A;border-radius:10px;box-sizing:border-box;' +
      'box-shadow:0 0 0 4px rgba(255,159,10,.35),0 0 0 200vmax rgba(0,0,0,.35);transition:box-shadow .3s ease;';
    relayOverlay().appendChild(ring);
    spot = { el: el, ring: ring, raf: 0, dim: true };
    document.addEventListener('focusin', spotFocus, true);
    spotPlace();
    // Into the middle of the page's view once the page has its new height (the dock under it is laid out on the
    // native side; the web process learns the size a moment later).
    var h0 = window.innerHeight, t0 = Date.now();
    (function settle() {
      if (!spot || spot.el !== el) return;
      if (window.innerHeight !== h0 || Date.now() - t0 > 500) {
        try { el.scrollIntoView({ block: 'center', inline: 'nearest' }); } catch (e) {}
      } else {
        setTimeout(settle, 50);
      }
    })();
    return true;
  };
  NS.relayClearSpotlight = function () {
    if (!spot) return true;
    cancelAnimationFrame(spot.raf);
    document.removeEventListener('focusin', spotFocus, true);
    spot.ring.remove();
    spot = null;
    return true;
  };
  // The field the person types in (or the spotlit one) back into view after the page's height changed.
  NS.relayRevealFocus = function () {
    var el = document.activeElement;
    if (!el || el === document.body || el === document.documentElement) el = spot ? spot.el : null;
    if (!el || !el.getBoundingClientRect) return false;
    var r = el.getBoundingClientRect();
    if (r.bottom > window.innerHeight - 8 || r.top < 0) {
      try { el.scrollIntoView({ block: 'center', inline: 'nearest' }); } catch (e) {}
      return true;
    }
    return false;
  };
  if (!NS.relayResizeWatch) {
    NS.relayResizeWatch = true;
    var resizeTimer = 0;
    window.addEventListener('resize', function () {
      clearTimeout(resizeTimer);
      resizeTimer = setTimeout(function () {
        var el = document.activeElement;
        if (el && el.matches && el.matches('input, textarea, select, [contenteditable=""], [contenteditable="true"]')) NS.relayRevealFocus();
      }, 120);
    });
  }

  NS.extras = true;
})();
