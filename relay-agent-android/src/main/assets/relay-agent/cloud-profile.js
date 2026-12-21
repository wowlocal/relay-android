// Relay cloud hand-off: the phone page's device profile for the cloud page. Evaluated as an async function body
// (CloudWebPage.snapshot) and sent with the sync delta as `deviceProfile`. Only what ordinary device emulation needs
// (the cloud engine's Playwright context options: engines.py, device_context): the User-Agent string, the languages,
// the timezone, the screen size and the device pixel ratio. Nothing about the hardware (no WebGL, CPU, memory,
// plugins, client hints): the cloud browser does not pose as the phone (docs/relay-cloud-handoff.md).
const s = (f, d = null) => { try { return f(); } catch (e) { return d; } };
return {
  ua: s(() => navigator.userAgent, ''),
  languages: s(() => Array.from(navigator.languages || []).slice(0, 4), []),
  tz: s(() => Intl.DateTimeFormat().resolvedOptions().timeZone, null),
  screen: s(() => ({width: screen.width, height: screen.height}), null),
  dpr: s(() => window.devicePixelRatio, null),
};
