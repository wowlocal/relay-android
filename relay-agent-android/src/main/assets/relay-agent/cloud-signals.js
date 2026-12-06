// Relay cloud hand-off: the signed-in check's generic signals, as the phone reports them in phoneSignature
// (relay-cloud-wire.md, "The signed-in check (takeover)"). The text of the cloud service's GENERIC_SIGNALS
// (infra/relay-cloud-browser/service/handoff.py in the iOS repo, as of a3f6f10ab6), after transfer.js: evaluated with
// cloud-transfer.js as its prefix, in an async function body. It returns pageSignature() plus loginAffordance,
// logoutAffordance, signedOutText, authFailures, apiCalls, lastAuth and wall (booleans, counts and short codes); the
// device keeps only those (CloudSignals.phoneSignature). Keep it identical to the service's script.
const sleep = (ms) => new Promise(r => setTimeout(r, ms));
{ const t0 = Date.now(); let last = -1, since = Date.now();
  while (Date.now() - t0 < 1500) {
    const n = globalThis.__relayObs ? globalThis.__relayObs.counts().apiCalls : 0;
    if (n !== last) { last = n; since = Date.now(); }
    if (document.readyState === 'complete' && Date.now() - since >= 250 && Date.now() - t0 >= 150) break;
    await sleep(50);
  } }
const s = __relayT.pageSignature();
const txt = (document.body && document.body.innerText || '').slice(0, 20000);
const links = [...document.querySelectorAll('a,button,[role=button]')].map(e => (e.innerText || e.value || e.getAttribute('aria-label') || '') + ' ' + (e.getAttribute('href') || '')).join('\n');
s.logoutAffordance = /(log ?out|sign ?out|logout|signout)/i.test(links);
s.loginAffordance = /(^|\n)\s*(log ?in|sign ?in)\b/i.test(links) || /\b(log ?in|sign ?in)\b/i.test(links.slice(0, 4000));
s.signedOutText = /\b(signed out|logged out|session (has )?expired|please (log|sign) ?in|you are not (logged|signed) in)\b/i.test(txt.slice(0, 5000));
const c = globalThis.__relayObs ? globalThis.__relayObs.counts() : {authFailures: 0, apiCalls: 0};
s.authFailures = c.authFailures; s.apiCalls = c.apiCalls; s.lastAuth = c.lastAuth || null;
const html = ((document.title || '') + ' ' + (document.documentElement.outerHTML || '').slice(0, 60000)).toLowerCase();
s.wall = ['cf-chl', 'challenge-platform', 'just a moment', 'captcha-delivery', 'px-captcha', 'press & hold', 'access denied', 'pardon our interruption', 'verify you are human'].find(m => html.includes(m)) || null;
return s;
