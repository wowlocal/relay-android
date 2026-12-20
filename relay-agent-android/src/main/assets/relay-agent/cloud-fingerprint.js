// Relay cloud hand-off: the phone WebView's browser profile for the cloud page. Evaluated as an async function body
// (CloudWebPage.snapshot) and sent with the sync delta as `fingerprint`; the cloud engine builds its Playwright context
// from it (engines.py: stealth_for) so the page served to the site after the move has the phone's UA, UA-CH, languages,
// screen/DPR, CPU/memory, touch, WebGL adapter, plugins and worker navigator instead of the lab's static defaults.
const s = (f, d = null) => { try { return f(); } catch (e) { return d; } };
const nav = navigator;
let uad = null;
if (nav.userAgentData) {
  const brands = s(() => (nav.userAgentData.brands || []).map(b => ({brand: b.brand, version: b.version})), []);
  uad = {brands, mobile: !!nav.userAgentData.mobile, platform: nav.userAgentData.platform || ''};
  if (typeof nav.userAgentData.getHighEntropyValues === 'function') {
    try {
      const hi = await nav.userAgentData.getHighEntropyValues(['architecture', 'bitness', 'brands', 'fullVersionList', 'mobile', 'model', 'platform', 'platformVersion', 'uaFullVersion', 'wow64']);
      uad = Object.assign(uad, hi);
    } catch (e) {}
  }
}
const gl = s(() => {
  const c = document.createElement('canvas');
  const g = c.getContext('webgl2') || c.getContext('webgl');
  if (!g) return null;
  const d = g.getExtension('WEBGL_debug_renderer_info');
  const vp = s(() => g.getParameter(g.MAX_VIEWPORT_DIMS), null);
  const lr = s(() => g.getParameter(g.ALIASED_LINE_WIDTH_RANGE), null);
  const pr = s(() => g.getParameter(g.ALIASED_POINT_SIZE_RANGE), null);
  return {ver: s(() => g.getParameter(g.VERSION), ''), sl: s(() => g.getParameter(g.SHADING_LANGUAGE_VERSION), ''),
          vendor: s(() => g.getParameter(g.VENDOR), ''), renderer: s(() => g.getParameter(g.RENDERER), ''),
          umv: d ? s(() => g.getParameter(d.UNMASKED_VENDOR_WEBGL), '') : '', umr: d ? s(() => g.getParameter(d.UNMASKED_RENDERER_WEBGL), '') : '',
          exts: s(() => g.getSupportedExtensions() || [], []), maxTex: s(() => g.getParameter(g.MAX_TEXTURE_SIZE), 0),
          maxVA: s(() => g.getParameter(g.MAX_VERTEX_ATTRIBS), 0), maxVU: s(() => g.getParameter(g.MAX_VERTEX_UNIFORM_VECTORS), 0),
          maxFU: s(() => g.getParameter(g.MAX_FRAGMENT_UNIFORM_VECTORS), 0), maxTIU: s(() => g.getParameter(g.MAX_TEXTURE_IMAGE_UNITS), 0),
          vp: vp ? [+vp[0], +vp[1]] : [0, 0], lineRange: lr ? [+lr[0], +lr[1]] : [1, 1], pointRange: pr ? [+pr[0], +pr[1]] : [1, 1],
          webgl2: typeof WebGL2RenderingContext !== 'undefined' && g instanceof WebGL2RenderingContext};
}, null);
const plugins = s(() => Array.from(nav.plugins || []).map(p => ({name: p.name || '', filename: p.filename || '', description: p.description || ''})), []);
const mimeTypes = s(() => Array.from(nav.mimeTypes || []).map(m => m.type || ''), []);
let worker = null;
try {
  const code = 'self.postMessage(JSON.stringify({userAgent: navigator.userAgent, platform: navigator.platform, hardwareConcurrency: navigator.hardwareConcurrency, deviceMemory: navigator.deviceMemory, languages: navigator.languages ? Array.from(navigator.languages) : null, language: navigator.language, maxTouchPoints: navigator.maxTouchPoints, webdriver: navigator.webdriver}));';
  const w = new Worker(URL.createObjectURL(new Blob([code], {type: 'application/javascript'})));
  worker = await new Promise((resolve) => {
    const t = setTimeout(() => resolve(null), 800);
    w.onmessage = (e) => { clearTimeout(t); try { resolve(JSON.parse(e.data)); } catch (err) { resolve(null); } w.terminate(); };
    w.onerror = () => { clearTimeout(t); resolve(null); };
  });
} catch (e) {}
if (!worker) {
  worker = {userAgent: nav.userAgent, platform: nav.platform, hardwareConcurrency: s(() => nav.hardwareConcurrency, 4), deviceMemory: s(() => nav.deviceMemory, null), languages: s(() => Array.from(nav.languages || []), []), language: nav.language};
}
return {
  ua: nav.userAgent, uad,
  platform: nav.platform, hardwareConcurrency: s(() => nav.hardwareConcurrency, 4), deviceMemory: s(() => nav.deviceMemory, null),
  maxTouchPoints: s(() => nav.maxTouchPoints, 0), languages: s(() => Array.from(nav.languages || []), []), language: nav.language,
  plugins, mimeTypes, pdfViewerEnabled: s(() => !!nav.pdfViewerEnabled, false),
  chrome: typeof window.chrome, notification: typeof Notification, mediaDevices: typeof nav.mediaDevices,
  vendor: nav.vendor, vendorSub: nav.vendorSub, productSub: nav.productSub, appName: nav.appName, appCodeName: nav.appCodeName, appVersion: nav.appVersion,
  doNotTrack: nav.doNotTrack, cookieEnabled: nav.cookieEnabled, onLine: nav.onLine,
  connection: s(() => nav.connection ? {effectiveType: nav.connection.effectiveType, rtt: nav.connection.rtt, downlink: nav.connection.downlink} : null, null),
  tz: s(() => Intl.DateTimeFormat().resolvedOptions().timeZone, ''),
  screen: {width: screen.width, height: screen.height, availWidth: screen.availWidth, availHeight: screen.availHeight, colorDepth: screen.colorDepth, pixelDepth: screen.pixelDepth, orientation: s(() => screen.orientation && screen.orientation.type, '')},
  window: {innerWidth: innerWidth, innerHeight: innerHeight, outerWidth: outerWidth, outerHeight: outerHeight, devicePixelRatio: devicePixelRatio, screenX: screenX, screenY: screenY},
  gl,
  worker
};
