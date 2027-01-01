// JS <-> Java native-bridge contract test (checkpoint 51).
//
// Root defect this guards: checkpoint 49 shipped captureScreenshot() in
// NativeBridge.java and nativeCall('screen.capture', ...) in app.js, but the
// dispatch case "screen.capture" was never added to handleBlocking. Every
// real screenshot call fell into the default "unknown method" reply, while
// all JS-layer tests stayed green because the e2e mock bridge implemented
// 'screen.capture' itself. The mock created false confidence in exactly the
// direction that mattered.
//
// This suite extracts the method-name literals app.js passes to nativeCall,
// the case labels in NativeBridge.java's two dispatch switches, and the
// cases implemented by the e2e mock bridge, then asserts:
//   1. every JS-called method exists in Java (no "unknown method" at runtime)
//   2. every mock-bridged method exists in Java (no mock-only phantoms)
//   3. screen.capture specifically is wired
// Java cases that neither JS nor the mock reference are printed and must be
// in the explicit allowlist below (each has a reason).
//
// Run: node tests/native-contract.test.cjs
const fs = require('fs');
const path = require('path');

const root = path.join(__dirname, '..');
const appJs = fs.readFileSync(path.join(root, 'app/src/main/assets/web/app.js'), 'utf8');
const bridgeJava = fs.readFileSync(path.join(root, 'app/src/main/java/com/aaicl/app/NativeBridge.java'), 'utf8');
const e2eJs = fs.readFileSync(path.join(root, 'tests/model-tool-e2e.test.cjs'), 'utf8');

function jsNativeMethods(source) {
  const methods = new Set();
  let idx = 0;
  while (true) {
    const at = source.indexOf('nativeCall(', idx);
    if (at < 0) break;
    // capture the balanced call span so ternary literals are included
    let depth = 0, i = at + 'nativeCall'.length, end = -1;
    for (; i < source.length; i++) {
      if (source[i] === '(') depth++;
      else if (source[i] === ')') { depth--; if (depth === 0) { end = i; break; } }
    }
    if (end < 0) break;
    const span = source.slice(at, end);
    const litRe = /'([^']+)'|"([^"]+)"/g;
    let m;
    while ((m = litRe.exec(span)) !== null) {
      const lit = m[1] || m[2];
      if (/^[a-z][a-z0-9_]*\.[a-z][a-zA-Z0-9]*$/.test(lit)) methods.add(lit);
    }
    idx = end + 1;
  }
  return methods;
}

function javaCases(source) {
  const cases = new Set();
  const re = /case\s+"([^"]+)"/g;
  let m;
  while ((m = re.exec(source)) !== null) cases.add(m[1]);
  // Two methods (fs.export, file.saveImageAs) are routed with
  // method.equals(...) before the switches in call(); they are just as wired.
  const eqRe = /method\.equals\("([^"]+)"\)/g;
  while ((m = eqRe.exec(source)) !== null) cases.add(m[1]);
  return cases;
}

function mockMethods(source) {
  const start = source.indexOf('function bridgeCall');
  const stop = source.indexOf('global.window', start);
  const region = start >= 0 && stop > start ? source.slice(start, stop) : source;
  const methods = new Set();
  const re = /case\s+'([^']+)'/g;
  let m;
  while ((m = re.exec(region)) !== null) methods.add(m[1]);
  return methods;
}

const jsMethods = jsNativeMethods(appJs);
const javaMethods = javaCases(bridgeJava);
const mock = mockMethods(e2eJs);

// Java dispatch cases that are intentionally not called with a literal from
// app.js today. Keep this list explicit and small; anything new must be
// justified here or called from JS.
const JAVA_ONLY_ALLOWLIST = new Set([
  'http.get', 'http.post', // routed by handleHttp(method, p); JS uses http.request generically
  'app.ping',              // liveness probe kept for diagnostics tooling
  'tts.isReady',           // mirrored by the JS no-native stub; the speak path probes tts.voices instead
  'device.haptic',         // no JS caller today; kept capability surface
  'mic.request',           // microphone permission is driven from the activity lifecycle
  'share.text',            // legacy text share; JS uses share.file
]);

let passed = 0, failed = 0;
function check(name, ok, detail) {
  if (ok) { passed++; console.log('  ok  ' + name); }
  else { failed++; console.log('FAIL  ' + name + (detail ? ' :: ' + detail : '')); }
}

const missingInJava = [...jsMethods].filter(m => !javaMethods.has(m)).sort();
check('every JS nativeCall method exists in NativeBridge dispatch (' + jsMethods.size + ' methods)',
  missingInJava.length === 0, missingInJava.join(', '));

const missingMockInJava = [...mock].filter(m => !javaMethods.has(m)).sort();
check('every e2e-mock bridge method exists in NativeBridge dispatch (' + mock.size + ' methods)',
  missingMockInJava.length === 0, missingMockInJava.join(', '));

check('screen.capture is wired in Java dispatch', javaMethods.has('screen.capture'));
check('screen.capture is called from JS', jsMethods.has('screen.capture'));

const unreferenced = [...javaMethods].filter(m => !jsMethods.has(m) && !mock.has(m) && !JAVA_ONLY_ALLOWLIST.has(m)).sort();
check('no unreferenced Java dispatch cases outside the allowlist (' + javaMethods.size + ' cases)',
  unreferenced.length === 0, unreferenced.join(', '));

const notMocked = [...jsMethods].filter(m => !mock.has(m)).sort();
console.log('  info  JS methods without an e2e mock case (informational): ' + (notMocked.join(', ') || '(none)'));

console.log(failed === 0 ? passed + ' checks passed' : passed + ' checks passed, ' + failed + ' FAILED');
if (failed > 0) process.exit(1);
