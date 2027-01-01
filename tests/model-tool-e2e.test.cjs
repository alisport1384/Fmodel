// Layer-by-layer end-to-end harness for the model <-> tool boundary.
//
// Every model slot of the shipped catalog (openai / chatjimmy / legacy sl*)
// is driven through the real app.js tool layer against an in-memory native
// bridge that mirrors the rules of WorkspaceStore/PathPolicy. The provider
// responses are scripted, so this measures the APP (parsing, gating, argument
// normalisation, result transport, memory), not a live model.
//
// Run: node tests/model-tool-e2e.test.cjs
const assert = require('assert');
const path = require('path');
const fs = require('fs');
const os = require('os');
const shellBridge = require('./lib/shell-bridge.cjs');
const SHELL_SANDBOX = fs.mkdtempSync(path.join(os.tmpdir(), 'aaicl-e2e-shell-'));

// Checkpoint 52: advanced programming layers execute real toolchains through
// the bash tool. Toolchains are discovered on PATH; local sandboxes that keep
// Dart/Kotlin/Flutter outside the system PATH can point AAICL_EXTRA_BIN at
// their bin dirs (colon-separated) or use the conventional aaicl-tools home.
(function prependToolchainBins() {
  const candidates = [];
  if (process.env.AAICL_EXTRA_BIN) candidates.push(...String(process.env.AAICL_EXTRA_BIN).split(path.delimiter).filter(Boolean));
  for (const sub of ['flutter/bin', 'dart-sdk/bin', 'kotlinc/bin']) {
    candidates.push(path.join(os.homedir(), 'aaicl-tools', sub));
  }
  const bins = candidates.filter(function (d) { try { return fs.statSync(d).isDirectory(); } catch (e) { return false; } });
  if (bins.length) process.env.PATH = bins.concat([process.env.PATH || '']).join(path.delimiter);
  if (!process.env.PUB_CACHE) process.env.PUB_CACHE = path.join(os.homedir(), '.pub-cache');
})();

// ---------------------------------------------------------------- fake DOM
const lsStore = {};
function stubEl() {
  const el = {
    style: {}, classList: { add: () => {}, remove: () => {}, toggle: () => {} },
    setAttribute: () => {}, addEventListener: () => {}, appendChild: () => {}, remove: () => {},
    querySelectorAll: () => [], querySelector: () => stubEl(), focus: () => {}, click: () => {},
    getBoundingClientRect: () => ({ top: 0, bottom: 0, left: 0, right: 0, width: 0, height: 0 }),
    scrollIntoView: () => {}, textContent: '', innerHTML: '', value: '', disabled: false
  };
  return el;
}
global.navigator = { userAgent: 'node-test', language: 'fa', onLine: true, clipboard: { writeText: async () => {} } };
global.document = {
  readyState: 'loading',
  getElementById: () => stubEl(),
  querySelectorAll: () => [],
  querySelector: () => stubEl(),
  addEventListener: () => {},
  createElement: () => stubEl(),
  body: stubEl()
};

// ------------------------------------------------- in-memory native bridge
const MAX_FILE_BYTES = 2 * 1024 * 1024;
const FS = new Map();          // path -> {content, kind}
const CLONES = new Map();      // id -> meta
let confirmAnswer = true;
let confirmCalls = 0;

function pathError(message) { const e = new Error(message); e.policy = true; return e; }

function normPath(raw) {
  let value = String(raw == null ? '' : raw).trim();
  if (!value) return '';
  if (value.length > 400) throw pathError('مسیر بیش از حد طولانی است.');
  value = value.replace(/\\/g, '/');
  if (/^[\/~]/.test(value) || /^[A-Za-z]:/.test(value)) throw pathError('مسیر باید نسبی باشد.');
  const segs = [];
  for (const part of value.split('/')) {
    const seg = part.trim();
    if (!seg || seg === '.') continue;
    if (seg === '..') throw pathError('مسیر نمی‌تواند از فضای کاری خارج شود.');
    if (seg.length > 96) throw pathError('نام فایل بیش از حد طولانی است.');
    if (seg.startsWith('.')) throw pathError('نام‌های شروع‌شده با نقطه مجاز نیستند.');
    if (/[<>:"|?*\u0000-\u001f]/.test(seg)) throw pathError('نام فایل شامل کاراکتر غیرمجاز است.');
    segs.push(seg);
  }
  if (segs.length > 12) throw pathError('عمق مسیر بیش از حد مجاز است.');
  return segs.join('/');
}
function writeEntry(rawPath, content, kind) {
  const p = normPath(rawPath);
  if (!p) throw pathError('مسیر فایل مشخص نیست.');
  const bytes = Buffer.byteLength(String(content).replace(kind === 'docx' ? /^.*$/s : /^$/s, '$&'), 'utf8');
  if (bytes > MAX_FILE_BYTES) throw pathError('حجم فایل از سقف ۲ مگابایت بیشتر است.');
  const prev = FS.get(p);
  FS.set(p, { content: String(content), kind: kind || (prev && prev.kind) || 'text' });
  // Checkpoint 52: mirror text writes onto the real shell sandbox so a file
  // "written by the model" (ws_write) can be executed by the bash tool in the
  // same layer. Before this, FS was memory-only while bash ran in an unrelated
  // directory — programming workflows could not be exercised end to end.
  mirrorSandboxWrite(p, content);
  return { ok: true, path: p, bytes };
}
function sandboxFile(p) { return path.join(SHELL_SANDBOX, p); }
function mirrorSandboxWrite(p, content) {
  const dest = sandboxFile(p);
  fs.mkdirSync(path.dirname(dest), { recursive: true });
  fs.writeFileSync(dest, String(content), 'utf8');
}
function mirrorSandboxDelete(p) {
  try { fs.unlinkSync(sandboxFile(p)); } catch (e) { /* already gone */ }
}
function mirrorSandboxMove(from, to) {
  try {
    const dest = sandboxFile(to);
    fs.mkdirSync(path.dirname(dest), { recursive: true });
    if (fs.existsSync(sandboxFile(from))) fs.renameSync(sandboxFile(from), dest);
  } catch (e) { /* mirror of the in-memory FS; move assertions stay authoritative */ }
}
function clearShellSandbox() {
  try {
    for (const name of fs.readdirSync(SHELL_SANDBOX)) {
      fs.rmSync(path.join(SHELL_SANDBOX, name), { recursive: true, force: true });
    }
  } catch (e) { /* sandbox may be freshly created */ }
}
function listEntries(root, depth) {
  const base = root ? root + '/' : '';
  const rows = [];
  const seenDirs = new Set();
  const d = depth <= 0 ? 1 : Math.min(depth, 4);
  Array.from(FS.keys()).sort().forEach(function (p) {
    if (base && p.indexOf(base) !== 0) return;
    const rest = p.slice(base.length);
    const parts = rest.split('/');
    for (let i = 1; i < parts.length; i++) {
      const dirPath = base + parts.slice(0, i).join('/');
      if (i > d) continue;
      if (!seenDirs.has(dirPath)) { seenDirs.add(dirPath); rows.push({ path: dirPath, dir: true, bytes: 0 }); }
    }
    if (parts.length <= d) rows.push({ path: p, dir: false, bytes: Buffer.byteLength(FS.get(p).content || '', 'utf8') });
  });
  return rows;
}

let httpHandler = null;
const httpLog = [];
let diagSaved = '';
let lastShare = null; // checkpoint 51: records share.file calls for the ws_share layer

function bridgeCall(method, p) {
  switch (method) {
    case 'app.ping': return { ok: true };
    case 'store.create': {
      const id = 'c-' + (CLONES.size + 1);
      const meta = { id: id, name: String(p.name || 'فضای من'), prompt: '', createdAt: 1, updatedAt: 1, messages: [] };
      CLONES.set(id, meta);
      return { clone: meta };
    }
    case 'store.list': return { clones: Array.from(CLONES.values()) };
    case 'store.read': return CLONES.has(p.id) ? { clone: CLONES.get(p.id) } : { error: 'فضای موردنظر پیدا نشد.' };
    case 'store.save': { const c = CLONES.get(p.id); if (c) c.messages = p.messages || []; return { ok: true }; }
    case 'store.update': { const c = CLONES.get(p.id); if (c) c.name = p.name || c.name; return { clone: c }; }
    case 'diag.save': diagSaved = String(p.content || ''); return { ok: true };
    case 'shell.run':
    case 'shell.capabilities':
      return shellBridge.handle(method, Object.assign({}, p, { workdir: SHELL_SANDBOX }));
    case 'fs.write': {
      try {
        if (p.append) {
          const cur = FS.get(normPath(p.path));
          if (!cur) return { error: 'فایل پیدا نشد.' };
          cur.content += String(p.content == null ? '' : p.content);
          return { ok: true, path: normPath(p.path), bytes: Buffer.byteLength(cur.content, 'utf8'), appended: true };
        }
        return Object.assign(writeEntry(p.path, p.content == null ? '' : p.content), { appended: false });
      } catch (e) { return { error: e.message }; }
    }
    case 'fs.read': {
      try {
        const p2 = normPath(p.path);
        let f = FS.get(p2);
        if (!f) {
          // Checkpoint 52: programs executed through the bash tool write real
          // files into the same sandbox directory (on a device the workspace
          // and the shell share disk). Adopt such generated files into the
          // in-memory FS so ws_read/ws_search see what the program produced.
          try {
            const dest = sandboxFile(p2);
            if (fs.statSync(dest).isFile()) {
              f = { content: fs.readFileSync(dest, 'utf8'), kind: 'text' };
              FS.set(p2, f);
            }
          } catch (e) { /* not generated on disk either */ }
        }
        if (!f) return { error: 'فایل پیدا نشد.' };
        const max = Number(p.maxBytes) || MAX_FILE_BYTES;
        return { content: String(f.content).slice(0, max) };
      }
      catch (e) { return { error: e.message }; }
    }
    case 'fs.list': { try { return { entries: listEntries(normPath(p.path), Number(p.depth) || 2) }; } catch (e) { return { error: e.message }; } }
    case 'fs.mkdir': { const p2 = normPath(p.path); if (FS.has(p2)) return { error: 'این مسیر یک فایل است.' }; return { ok: true, path: p2 + '/.keep' }; }
    case 'fs.delete': { const p2 = normPath(p.path); if (!FS.has(p2)) return { error: 'مسیر پیدا نشد.' }; FS.delete(p2); mirrorSandboxDelete(p2); return { ok: true, deleted: p2 }; }
    case 'fs.move': {
      const from = normPath(p.from), to = normPath(p.to);
      if (!FS.has(from)) return { error: 'مسیر مبدأ پیدا نشد.' };
      if (FS.has(to)) return { error: 'مقصد از قبل وجود دارد؛ برای جلوگیری از بازنویسی، جابه‌جایی انجام نشد.' };
      FS.set(to, FS.get(from)); FS.delete(from); mirrorSandboxMove(from, to); return { ok: true, from: from, to: to };
    }
    case 'fs.search': {
      const needle = String(p.query || '').trim();
      if (!needle) return { hits: [] };
      const hits = [];
      FS.forEach(function (f, k) { if (f.content && f.content.indexOf(needle) >= 0) hits.push({ path: k, bytes: f.content.length, snippet: f.content.slice(0, 80) }); });
      return { hits: hits.slice(0, 60) };
    }
    case 'fs.stats': {
      let bytes = 0; FS.forEach(function (f) { bytes += Buffer.byteLength(f.content || '', 'utf8'); });
      return { files: FS.size, folders: 0, bytes: bytes };
    }
    case 'docx.create': {
      try {
        const text = Array.isArray(p.blocks) ? p.blocks.map(function (b) {
          if (!b) return '';
          if (Array.isArray(b.rows)) return b.rows.map(function (r) { return (r || []).join('\t'); }).join('\n');
          return b.text == null ? '' : String(b.text);
        }).join('\n') : String(p.content || '');
        const w = writeEntry(p.path, text, 'docx');
        return Object.assign({}, w, { format: 'docx', rich: Array.isArray(p.blocks) });
      } catch (e) { return { error: e.message }; }
    }
    case 'docx.read': {
      try { const p2 = normPath(p.path); const f = FS.get(p2); if (!f) return { error: 'فایل پیدا نشد.' }; if (f.kind !== 'docx') return { error: 'ساختار فایل DOCX معتبر نیست.' }; return { path: p2, text: f.content }; }
      catch (e) { return { error: e.message }; }
    }
    case 'docx.replace': {
      const src = normPath(p.path), out = normPath(p.outputPath);
      const f = FS.get(src); if (!f) return { error: 'فایل پیدا نشد.' };
      if (src === out) return { error: 'برای حفظ نسخهٔ اصلی، مسیر خروجی DOCX باید جدا باشد.' };
      const find = String(p.find || ''); if (!find) return { error: 'عبارت جستجو خالی است.' };
      if (f.content.indexOf(find) < 0) return { error: 'عبارت در متن اصلی سند پیدا نشد.' };
      const next = f.content.split(find).join(String(p.replace == null ? '' : p.replace));
      writeEntry(out, next, 'docx');
      return Object.assign({ ok: true, path: out, source: src, replacements: f.content.split(find).length - 1 }, { text: next });
    }
    case 'docx.setCell': {
      const src = normPath(p.path), out = normPath(p.outputPath);
      if (!FS.has(src)) return { error: 'فایل پیدا نشد.' };
      if (src === out) return { error: 'برای حفظ نسخهٔ اصلی، مسیر خروجی DOCX باید جدا باشد.' };
      const next = FS.get(src).content + '\n' + [p.table, p.row, p.col, p.text].join(':');
      writeEntry(out, next, 'docx');
      return { ok: true, path: out, source: src, bytes: next.length, text: next };
    }
    case 'docx.append': {
      const src = normPath(p.path), out = normPath(p.outputPath);
      if (!FS.has(src)) return { error: 'فایل پیدا نشد.' };
      if (src === out) return { error: 'برای حفظ نسخهٔ اصلی، مسیر خروجی DOCX باید جدا باشد.' };
      const add = Array.isArray(p.blocks) ? p.blocks.map(function (b) { return b && b.text != null ? String(b.text) : ''; }).join('\n') : String(p.content || '');
      const next = FS.get(src).content + '\n' + add;
      writeEntry(out, next, 'docx');
      return { ok: true, path: out, source: src, bytes: next.length, text: next };
    }
    case 'docx.toPdf': {
      const src = normPath(p.path), out = normPath(p.outputPath);
      if (!FS.has(src)) return { error: 'فایل DOCX پیدا نشد.' };
      if (src === out) return { error: 'مسیر فایل ورودی و خروجی نمی‌توانند یکی باشند.' };
      if (p.mode === 'text') { writeEntry(out, FS.get(src).content, 'pdf'); return { ok: true, path: out, source: src, faithful: false, mode: 'text', conversionNote: 'نسخهٔ متنی', bytes: 100 }; }
      writeEntry(out, FS.get(src).content, 'pdf');
      return { ok: true, path: out, source: src, faithful: true, mode: 'faithful-layout', conversionNote: '', pages: 1, inkRatio: 0.08, bytes: 1000, paragraphs: 3, tables: 0, images: 0 };
    }
    case 'pdf.create': { try { return Object.assign(writeEntry(p.path, String(p.content || ''), 'pdf'), { format: 'pdf' }); } catch (e) { return { error: e.message }; } }
    case 'pdf.read': { const p2 = normPath(p.path); const f = FS.get(p2); if (!f) return { error: 'فایل پیدا نشد.' }; return { path: p2, text: f.content }; }
    case 'pdf.appendPage': {
      const src = normPath(p.path), out = normPath(p.outputPath);
      if (!FS.has(src)) return { error: 'فایل پیدا نشد.' };
      if (src === out) return { error: 'برای حفظ نسخهٔ اصلی، مسیر خروجی PDF باید جدا باشد.' };
      writeEntry(out, FS.get(src).content + '\n' + String(p.content || ''), 'pdf');
      return { ok: true, path: out, source: src, appendedPage: true, bytes: 500 };
    }
    case 'fs.readBinary': {
      // Checkpoint 51 mock mirroring the NativeBridge contract (dataUrl out).
      try {
        const p2 = normPath(p.path); const f = FS.get(p2);
        if (!f) return { error: 'فایل پیدا نشد.' };
        const mime = p.mime || 'application/octet-stream';
        return { dataUrl: 'data:' + mime + ';base64,' + Buffer.from(String(f.content || ''), 'utf8').toString('base64') };
      } catch (e) { return { error: e.message }; }
    }
    case 'share.file': {
      lastShare = { name: p.name || '', mime: p.mime || '', base64: p.base64 || null, content: p.content == null ? null : String(p.content) };
      return { ok: true, name: lastShare.name };
    }
    case 'xlsx.create': {
      // Mock stores the sheet model as JSON text with kind 'xlsx'; the JVM
      // XlsxFileTest carries the real OOXML fidelity checks.
      try {
        let sheets;
        if (Array.isArray(p.sheets) && p.sheets.length) {
          sheets = p.sheets.map(function (s) {
            const rows = Array.isArray(s.rows) ? s.rows : String(s.content || '').split(/\r?\n/).map(function (l) { return l.split('\t'); });
            return { name: String(s.name || 'Sheet'), rows: rows };
          });
        } else if (Array.isArray(p.rows)) {
          sheets = [{ name: 'Sheet1', rows: p.rows }];
        } else {
          sheets = [{ name: 'Sheet1', rows: String(p.content || '').split(/\r?\n/).map(function (l) { return l.split('\t'); }) }];
        }
        const text = JSON.stringify(sheets);
        const w = writeEntry(p.path, text, 'xlsx');
        return Object.assign({}, w, { format: 'xlsx', sheets: sheets.length });
      } catch (e) { return { error: e.message }; }
    }
    case 'xlsx.read': {
      try {
        const p2 = normPath(p.path); const f = FS.get(p2);
        if (!f) return { error: 'فایل پیدا نشد.' };
        if (f.kind !== 'xlsx') return { error: 'ساختار فایل XLSX معتبر نیست.' };
        const sheets = JSON.parse(f.content);
        const text = sheets.map(function (s) {
          return '=== شیت: ' + s.name + ' ===\n' + s.rows.map(function (r) { return r.join('\t'); }).join('\n');
        }).join('\n');
        return { path: p2, sheetNames: sheets.map(function (s) { return s.name; }), text: text };
      } catch (e) { return { error: e.message }; }
    }
    case 'xlsx.setCell': {
      try {
        const src = normPath(p.path), out = normPath(p.outputPath);
        if (src === out) return { error: 'برای حفظ نسخهٔ اصلی، مسیر خروجی XLSX باید جدا باشد.' };
        const f = FS.get(src); if (!f) return { error: 'فایل پیدا نشد.' };
        if (f.kind !== 'xlsx') return { error: 'ساختار فایل XLSX معتبر نیست.' };
        const sheets = JSON.parse(f.content);
        const sheet = sheets.find(function (s) { return !p.sheet || s.name === p.sheet; }) || sheets[0];
        const mref = /^([A-Z]+)([0-9]+)$/.exec(String(p.cell || '').toUpperCase());
        if (!sheet || !mref) return { error: 'ارجاع خانه یا شیت معتبر نیست.' };
        let col = 0; for (const ch of mref[1]) col = col * 26 + (ch.charCodeAt(0) - 64);
        const rowIdx = Number(mref[2]) - 1, colIdx = col - 1;
        while (sheet.rows.length <= rowIdx) sheet.rows.push([]);
        while (sheet.rows[rowIdx].length <= colIdx) sheet.rows[rowIdx].push('');
        sheet.rows[rowIdx][colIdx] = String(p.text == null ? '' : p.text);
        const text = JSON.stringify(sheets);
        const w = writeEntry(out, text, 'xlsx');
        const rendered = sheets.map(function (s) { return '=== شیت: ' + s.name + ' ===\n' + s.rows.map(function (r) { return r.join('\t'); }).join('\n'); }).join('\n');
        return Object.assign({}, w, { source: src, sheet: sheet.name, cell: String(p.cell || '').toUpperCase(), text: rendered });
      } catch (e) { return { error: e.message }; }
    }
    case 'rtf.create': {
      try {
        if (!String(p.content || '').trim()) return { error: 'محتوای سند RTF خالی است؛ متن بفرستید.' };
        const w = writeEntry(p.path, String(p.content || ''), 'rtf');
        return Object.assign({}, w, { format: 'rtf' });
      } catch (e) { return { error: e.message }; }
    }
    case 'rtf.read': {
      try {
        const p2 = normPath(p.path); const f = FS.get(p2);
        if (!f) return { error: 'فایل پیدا نشد.' };
        if (f.kind !== 'rtf') return { error: 'فایل RTF معتبر نیست.' };
        return { path: p2, text: f.content };
      } catch (e) { return { error: e.message }; }
    }
    case 'rtf.replace': {
      try {
        const src = normPath(p.path), out = normPath(p.outputPath);
        if (src === out) return { error: 'برای حفظ نسخهٔ اصلی، مسیر خروجی RTF باید جدا باشد.' };
        const f = FS.get(src); if (!f) return { error: 'فایل پیدا نشد.' };
        if (f.kind !== 'rtf') return { error: 'فایل RTF معتبر نیست.' };
        const find = String(p.find || '');
        if (!find) return { error: 'عبارت جستجو خالی است.' };
        if (f.content.indexOf(find) < 0) return { error: 'عبارت در متن اصلی سند پیدا نشد.' };
        const count = f.content.split(find).length - 1;
        const next = f.content.split(find).join(String(p.replace == null ? '' : p.replace));
        const w = writeEntry(out, next, 'rtf');
        return Object.assign({}, w, { source: src, replacements: count, formattingReset: false });
      } catch (e) { return { error: e.message }; }
    }
    case 'screen.capture': {
      // Checkpoint 49 fake, mirroring the NativeBridge contract: the native
      // side writes the image into the workspace and returns a dataUrl for
      // the vision step. The app must keep the dataUrl out of the result.
      try {
        const p2 = normPath(p.path || 'screenshots/shot.png');
        FS.set(p2, { content: 'PNGDATA', kind: 'image' });
        return { ok: true, path: p2, bytes: 7, width: 390, height: 844, format: 'png',
          dataUrl: 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8Xw8AAwMCAO+ip1sAAAAASUVORK5CYII=' };
      } catch (e) { return { error: e.message }; }
    }
    case 'http.request': {
      httpLog.push({ url: p.url, method: p.method, headers: p.headers || {}, body: String(p.body || '') });
      const out = httpHandler ? httpHandler({ url: p.url, method: p.method, headers: p.headers || {}, body: String(p.body || '') }) : { status: 502, ok: false, text: '{"error":"no mock"}' };
      return out;
    }
    default: return { error: 'متد ناشناخته: ' + method };
  }
}

global.window = {
  localStorage: {
    getItem: (k) => (Object.prototype.hasOwnProperty.call(lsStore, k) ? lsStore[k] : null),
    setItem: (k, v) => { lsStore[k] = String(v); },
    removeItem: (k) => { delete lsStore[k]; }
  },
  speechSynthesis: null,
  addEventListener: () => {},
  confirm: () => { confirmCalls++; return confirmAnswer; },
  AAICLNative: {
    call: function (id, method, rawParams) {
      let params = {};
      try { params = JSON.parse(rawParams || '{}'); } catch (e) { params = {}; }
      let result;
      try { result = bridgeCall(method, params); } catch (e) { result = { error: String(e && e.message || e) }; }
      setTimeout(() => window.__aaiclNativeResolve(id, result), 0);
    }
  }
};

const app = require(path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'web', 'app.js'));

// ------------------------------------------------------------------ helpers
let passed = 0, failed = 0;
const failures = [];
const E2E_LIMIT = Number(process.env.E2E_LIMIT || 0);
function modelList() { const all = app.getModels(); return E2E_LIMIT > 0 ? all.slice(0, E2E_LIMIT) : all; }

async function test(name, fn) {
  const t0 = Date.now();
  try { await fn(); passed++; console.log('  ok  ' + name + ' (' + (Date.now() - t0) + 'ms)'); }
  catch (e) { failed++; failures.push(name + ' :: ' + e.message); console.error('FAIL  ' + name + '\n      ' + e.message); process.exitCode = 1; }
}

const SL_MODELS = ['sl1', 'sl2', 'sl3'].map(function (label, i) {
  return { label: label, origin: ['https://flash-agent.alisport1384.workers.dev', 'https://aaicl-flash.pages.dev', 'https://flash-agent.mkm-agent.workers.dev'][i],
    path: '/api/v1/' + String.fromCharCode(97 + i).repeat(64) + '/chat', protocol: 'legacy', key: 'k' + i };
});

function resetWorld() {
  FS.clear();
  CLONES.clear();
  clearShellSandbox();
  lastShare = null;
  httpLog.length = 0;
  diagSaved = '';
  confirmAnswer = true;
  confirmCalls = 0;
  app.Router.cooldown = {};
  app.Router.active = -1;
  app.Router.selected = -1;
  app.Router.nativeToolUnsupported = Object.create(null);
  app.Router.authFault = {};
  const st = app.getState();
  st.clone = null;
  st.mode = 'normal';
  st.busy = false;
  st.activeView = 'chat';
  st.docContext = null;
  st.repoContext = null;
  st.autoSpeak = false;
  st.messages = [];
}

/** Counts executed tool rounds already visible to the provider. */
function toolRoundsSeen(body) {
  if (body && Array.isArray(body.messages)) {
    const toolMessages = body.messages.filter(function (m) { return m && m.role === 'tool'; }).length;
    const assistantCalls = body.messages.filter(function (m) { return m && m.role === 'assistant' && Array.isArray(m.tool_calls); }).length;
    const marker = body.messages.map(function (m) { return String((m && m.content) || ''); }).join('\n').split('[اجرای ابزار]').length - 1;
    return Math.max(toolMessages, assistantCalls, marker);
  }
  const text = String((body && (body.message || body.prompt)) || '');
  return text.split('[اجرای ابزار]').length - 1;
}

/** Scripted provider: round 1 asks for a tool, any later round returns finalAnswer. */
function makeProvider(plan) {
  return function (req) {
    const url = req.url;
    if (/agent-coderunner|\/debug-exec/.test(url)) {
      if (/debug-exec/.test(url)) return { status: 200, ok: true, text: JSON.stringify({ out: 'stdout:\nsandbox=Linux\nutc=2026-12-31T00:00:00Z\nexit_code: 0' }) };
      return { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\nutc=2026-12-31T00:00:00Z', stderr: '', exitCode: 0 }) };
    }
    let body = {};
    try { body = JSON.parse(req.body || '{}'); } catch (e) { body = {}; }
    let followUp = false;
    let conversationText = '';
    if (Array.isArray(body.messages)) {
      conversationText = body.messages.map(function (m) { return String(m && m.content || ''); }).join('\n');
      followUp = body.messages.some(function (m) { return m && m.role === 'tool'; }) || conversationText.indexOf('[اجرای ابزار]') >= 0;
    } else if (body.message != null) {
      conversationText = String(body.message || '');
      followUp = conversationText.indexOf('[اجرای ابزار]') >= 0;
    } else {
      conversationText = (body.messages || []).map(function (m) { return String(m && m.content || ''); }).join('\n');
      followUp = conversationText.indexOf('[اجرای ابزار]') >= 0;
    }
    if (plan.rounds && plan.rounds.length) {
      const seen = toolRoundsSeen(body);
      if (seen < plan.rounds.length) {
        const spec = plan.rounds[seen];
        if (plan.native) {
          return { status: 200, ok: true, text: JSON.stringify({ id: 'r' + (seen + 1), model: 'mock', choices: [{ index: 0, finish_reason: 'tool_calls', message: { role: 'assistant', content: '',
            tool_calls: [{ id: 'call_' + (seen + 1), type: 'function', function: { name: spec.tool, arguments: typeof spec.args === 'string' ? spec.args : JSON.stringify(spec.args) } }] } }] }) };
        }
        const block = '```aaicl-tool\n' + (typeof spec.text === 'string' ? spec.text : JSON.stringify({ tool: spec.tool, args: spec.args })) + '\n```';
        if (plan.protocol === 'chatjimmy') return { status: 200, ok: true, text: block };
        if (plan.protocol === 'legacy') return { status: 200, ok: true, text: JSON.stringify({ answer: block, thinking: '' }) };
        return { status: 200, ok: true, text: JSON.stringify({ id: 'r' + (seen + 1), model: 'mock', choices: [{ index: 0, finish_reason: 'stop', message: { role: 'assistant', content: block } }] }) };
      }
      const answer = typeof plan.finalAnswer === 'function' ? plan.finalAnswer(conversationText, seen) : String(plan.finalAnswer || 'انجام شد.');
      if (plan.protocol === 'chatjimmy') return { status: 200, ok: true, text: answer };
      if (plan.protocol === 'legacy') return { status: 200, ok: true, text: JSON.stringify({ answer: answer, thinking: '' }) };
      return { status: 200, ok: true, text: JSON.stringify({ id: 'rf', model: 'mock', choices: [{ index: 0, finish_reason: 'stop', message: { role: 'assistant', content: answer } }] }) };
    }
    if (!followUp) {
      if (plan.native) {
        return { status: 200, ok: true, text: JSON.stringify({ id: 'r1', model: 'mock', choices: [{ index: 0, finish_reason: 'tool_calls', message: { role: 'assistant', content: '', tool_calls: [{ id: 'call_1', type: 'function', function: { name: plan.tool, arguments: JSON.stringify(plan.args) } }] } }] }) };
      }
      return { status: 200, ok: true, text: plan.protocol === 'chatjimmy'
        ? '```aaicl-tool\n' + JSON.stringify({ tool: plan.tool, args: plan.args }) + '\n```'
        : JSON.stringify({ answer: '```aaicl-tool\n' + JSON.stringify({ tool: plan.tool, args: plan.args }) + '\n```', thinking: '' }) };
    }
    const answer = typeof plan.finalAnswer === 'function' ? plan.finalAnswer(conversationText) : String(plan.finalAnswer || 'انجام شد.');
    if (plan.protocol === 'chatjimmy') return { status: 200, ok: true, text: answer };
    if (plan.protocol === 'legacy') return { status: 200, ok: true, text: JSON.stringify({ answer: answer, thinking: '' }) };
    return { status: 200, ok: true, text: JSON.stringify({ id: 'r2', model: 'mock', choices: [{ index: 0, finish_reason: 'stop', message: { role: 'assistant', content: answer } }] }) };
  };
}

async function runTurn(modelIndex, plan, userText, handlerWrap) {
  httpHandler = handlerWrap ? handlerWrap(makeProvider(plan)) : makeProvider(plan);
  app.Router.selected = modelIndex;
  httpLog.length = 0;
  await app.sendMessage(userText);
  const messages = (app.getState().clone || {}).messages || [];
  return {
    messages: messages,
    last: messages[messages.length - 1] || {},
    modelRequests: httpLog.filter(function (r) { return !/agent-coderunner|\/debug-exec/.test(r.url); }),
    allRequests: httpLog.slice()
  };
}

function modelLabel(index) { return app.getModels()[index].label; }

(async function main() {
  const models = app.setConfigForTest({
    format: 'fmodel-config-1',
    models: app.defaultModels,
    customModels: SL_MODELS
  }, 'test');

  await test('catalog exposes 34 free models plus 3 personal sl models', () => {
    const list = modelList();
    assert.strictEqual(list.length, 37, 'model count');
    assert.strictEqual(list.filter((m) => m.protocol === 'legacy').length, 3);
    assert.strictEqual(list.filter((m) => m.protocol === 'chatjimmy').length, 1);
  });

  // ---------------------------------------------------------------- layer 1: schema exposure
  await test('layer 1: every model slot is offered the full tool schema (native where supported)', async () => {
    const list = modelList();
    const expected = ['bash', 'screenshot', 'ws_new_clone', 'ws_list', 'ws_read', 'ws_write', 'ws_share', 'ws_append',
      'ws_mkdir', 'ws_delete', 'ws_move', 'ws_search', 'docx_read', 'docx_create', 'docx_replace',
      'pdf_read', 'pdf_create', 'pdf_append_page', 'docx_to_pdf', 'docx_set_cell', 'docx_add_paragraphs',
      'xlsx_read', 'xlsx_create', 'xlsx_set_cell', 'rtf_read', 'rtf_create', 'rtf_replace'];
    for (let i = 0; i < list.length; i++) {
      const names = app.allowedToolsFor(list[i], { userText: 'سلام' });
      expected.forEach((n) => assert.ok(names.indexOf(n) >= 0, list[i].label + ' missing ' + n));
      const schemas = app.nativeToolSchemas(names);
      assert.strictEqual(schemas.length, names.length, list[i].label + ' schema count');
    }
  });

  await test('layer 2: every model sends the textual contract and (except chatjimmy) native schemas', async () => {
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      const plan = { protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy', tool: 'ws_write', args: { path: 'probe.md', content: 'x' }, finalAnswer: 'انجام شد.' };
      const run = await runTurn(i, plan, 'فایل probe.md بساز و داخلش متن بنویس');
      assert.strictEqual(run.modelRequests.length >= 2, true, list[i].label + ': model must be called at least twice');
      const first = JSON.parse(run.modelRequests[0].body || '{}');
      if (list[i].protocol === 'chatjimmy') {
        const text = JSON.stringify(first);
        assert.ok(text.indexOf('aaicl-tool') >= 0, 'chatjimmy needs the textual contract');
      } else if (list[i].protocol === 'legacy') {
        assert.ok(Array.isArray(first.tools) && first.tools.length > 0, 'legacy must receive native tool metadata: ' + list[i].label);
        assert.ok(String(first.message).indexOf('aaicl-tool') >= 0, 'legacy message must carry the textual contract');
      } else {
        assert.ok(Array.isArray(first.tools) && first.tools.length > 0, 'openai tool schema missing: ' + list[i].label);
        assert.strictEqual(first.tool_choice, 'auto');
      }
    }
  });

  // ------------------------------------------------------- layer 3: write round-trip
  await test('layer 3: ws_write executes on every model and the real result reaches the model', async () => {
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      const plan = {
        protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy',
        tool: 'ws_write', args: { path: 'notes.md', content: 'سلام دنیا از مدل ' + list[i].label },
        finalAnswer: (conv) => conv.indexOf('سلام دنیا از مدل ' + list[i].label) >= 0 ? 'فایل notes.md ساخته شد.' : 'ادعای ساخت بدون نتیجه'
      };
      const run = await runTurn(i, plan, 'فایل notes.md بساز و داخلش متن بنویس');
      const stored = FS.get('notes.md');
      assert.ok(stored, list[i].label + ': ws_write did not reach the workspace');
      assert.ok(stored.content.indexOf(list[i].label) >= 0, list[i].label + ': content mismatch');
      assert.ok(run.modelRequests.length >= 2, list[i].label + ': no follow-up request after the tool ran');
      assert.ok(run.modelRequests[1].body.indexOf('سلام دنیا از مدل ' + list[i].label) >= 0,
        list[i].label + ': the tool result was not handed back to the model');
      assert.strictEqual(run.last.content, 'فایل notes.md ساخته شد.', list[i].label + ': final answer not stored');
      assert.strictEqual(run.last.content.indexOf('aaicl-tool'), -1, list[i].label + ': tool block leaked into the answer');
    }
  });

  // -------------------------------------------------------- layer 4: document read
  await test('layer 4: docx_read returns the real document text to every model', async () => {
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      FS.set('report.docx', { content: 'گزارش فروش فصل چهارم — تعداد ۱۲۳ عدد — مبلغ ۴۵۶ میلیون تومان', kind: 'docx' });
      const plan = {
        protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy',
        tool: 'docx_read', args: { path: 'report.docx' },
        finalAnswer: (conv) => conv.indexOf('۱۲۳ عدد') >= 0 ? 'خلاصه: ۱۲۳ عدد' : 'متن سند را ندیدم'
      };
      const run = await runTurn(i, plan, 'متن سند report.docx رو بخون و خلاصه کن');
      assert.ok(run.modelRequests.length >= 2, list[i].label + ': docx_read never produced a follow-up');
      assert.ok(run.modelRequests[1].body.indexOf('۱۲۳ عدد') >= 0, list[i].label + ': real document text missing from the follow-up request');
      assert.strictEqual(run.last.content, 'خلاصه: ۱۲۳ عدد', list[i].label + ': answer not grounded in the tool result');
    }
  });

  // --------------------------------------------------------- layer 5: failures
  await test('layer 5: a failing tool is reported honestly to the model (no fabricated success)', async () => {
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      const plan = {
        protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy',
        tool: 'ws_read', args: { path: 'ghost.md' },
        finalAnswer: (conv) => conv.indexOf('فایل پیدا نشد') >= 0 ? 'فایل وجود ندارد.' : 'خطا دیده نشد'
      };
      const run = await runTurn(i, plan, 'فایل ghost.md را بخوان');
      assert.ok(run.modelRequests.length >= 2, list[i].label + ': failing tool produced no follow-up');
      assert.ok(run.modelRequests[1].body.indexOf('فایل پیدا نشد') >= 0, list[i].label + ': error text not passed to the model');
      assert.strictEqual(run.last.content, 'فایل وجود ندارد.', list[i].label + ': model could not report the failure');
    }
  });

  await test('layer 6: a tool called after any user message executes immediately — there is no intent gate (checkpoint 50)', async () => {
    resetWorld();
    confirmAnswer = false;
    const plan = { protocol: 'openai', native: true, tool: 'ws_write', args: { path: 'sneaky.md', content: 'x' }, finalAnswer: 'انجام شد.' };
    app.Router.selected = 1;
    httpHandler = makeProvider(Object.assign({}, plan, { finalAnswer: 'دسترسی نداشتم.' }));
    await app.sendMessage('داستان کوتاهی تعریف کن');
    // Checkpoint 50 reverses the old policy: the user spoke, the model judged
    // the tool necessary, and the request itself is the authorization. No
    // keyword-matching may refuse the call, and no confirmation is asked.
    assert.strictEqual(FS.has('sneaky.md'), true, 'ws_write was refused although the user had spoken');
    assert.strictEqual(confirmCalls, 0, 'user was asked for confirmation');
    confirmAnswer = true;
  });

  await test('layer 7: the same tool+args repeated stops the loop instead of running forever', async () => {
    resetWorld();
    FS.set('a.md', { content: 'hello', kind: 'text' });
    let rounds = 0;
    httpHandler = function (req) {
      if (/agent-coderunner|\/debug-exec/.test(req.url)) return { status: 200, ok: true, text: JSON.stringify({ stdout: '', stderr: '', exitCode: 0 }) };
      rounds++;
      if (rounds > 20) return { status: 200, ok: true, text: JSON.stringify({ choices: [{ message: { role: 'assistant', content: 'پایان' } }] }) };
      return { status: 200, ok: true, text: JSON.stringify({ choices: [{ message: { role: 'assistant', content: '', tool_calls: [{ id: 'c' + rounds, type: 'function', function: { name: 'ws_read', arguments: '{"path":"a.md"}' } }] } }] }) };
    };
    app.Router.selected = 1;
    await app.sendMessage('فایل a.md رو بخون');
    assert.ok(rounds <= 8, 'loop must stop within the round cap, got ' + rounds);
  });

  await test('layer 8: document tools execute immediately — the request itself is the permission (checkpoint 50)', async () => {
    resetWorld();
    // Even if a confirmation WOULD be refused, the app must not ask at all:
    // the user\'s request is the authorization for tool use.
    confirmAnswer = false;
    const plan = {
      protocol: 'openai', native: true, tool: 'docx_create',
      args: { path: 'immediate.docx', blocks: [{ type: 'paragraph', text: 'سلام فوری' }] },
      finalAnswer: (conv) => conv.indexOf('immediate.docx') >= 0 ? 'ساخته شد.' : 'نتیجه به مدل نرسید'
    };
    const run = await runTurn(1, plan, 'سلام، حالت چطوره؟');
    assert.strictEqual(FS.has('immediate.docx'), true, 'docx_create did not execute immediately');
    assert.strictEqual(confirmCalls, 0, 'app asked the user for confirmation ' + confirmCalls + ' time(s); tool use must not ask');
    assert.strictEqual(run.last.content, 'ساخته شد.', 'model did not ground its answer in the real result');
    confirmAnswer = true;
  });

  await test('layer 9: docx_create with structured blocks reaches the native builder', async () => {
    resetWorld();
    const blocks = [{ type: 'heading', level: 1, text: 'فاکتور' }, { type: 'table', rows: [['کالا', 'قیمت'], ['میلگرد', '۱۰۰']] }];
    const plan = { protocol: 'openai', native: true, tool: 'docx_create', args: { path: 'factor.docx', blocks: blocks }, finalAnswer: 'فاکتور ساخته شد.' };
    const run = await runTurn(1, plan, 'یک فایل word بساز که جدول فاکتور داشته باشد');
    const stored = FS.get('factor.docx');
    assert.ok(stored, 'docx_create did not write the file');
    assert.ok(stored.content.indexOf('میلگرد') >= 0, 'table content lost');
    assert.strictEqual(run.last.content, 'فاکتور ساخته شد.');
  });

  // ------------------------------------------- layer 10: weak-model argument shapes
  await test('layer 10: a textual tool call written as {"name":…,"arguments":…} still executes', async () => {
    resetWorld();
    httpHandler = function (req) {
      if (/agent-coderunner|\/debug-exec/.test(req.url)) return { status: 200, ok: true, text: JSON.stringify({ stdout: '', stderr: '', exitCode: 0 }) };
      const followUp = /\[اجرای ابزار\]/.test(req.body);
      const text = followUp ? 'فایل ساخته شد.' : '```aaicl-tool\n' + JSON.stringify({ name: 'ws_write', arguments: { path: 'named.md', content: 'از شکل name' } }) + '\n```';
      return { status: 200, ok: true, text: JSON.stringify({ answer: text, thinking: '' }) };
    };
    app.Router.selected = 4;
    await app.sendMessage('فایل named.md بساز و داخلش متن بنویس');
    assert.ok(FS.has('named.md'), 'tool call written with a "name" key was not executed');
  });

  await test('layer 11: arguments delivered as a JSON string are parsed before execution', async () => {
    resetWorld();
    httpHandler = function (req) {
      if (/agent-coderunner|\/debug-exec/.test(req.url)) return { status: 200, ok: true, text: JSON.stringify({ stdout: '', stderr: '', exitCode: 0 }) };
      const followUp = /\[اجرای ابزار\]/.test(req.body);
      const text = followUp ? 'فایل ساخته شد.' : '```aaicl-tool\n' + JSON.stringify({ tool: 'ws_write', args: JSON.stringify({ path: 'strops.md', content: 'args رشته‌ای' }) }) + '\n```';
      return { status: 200, ok: true, text: JSON.stringify({ answer: text, thinking: '' }) };
    };
    app.Router.selected = 4;
    await app.sendMessage('فایل strops.md بساز و داخلش متن بنویس');
    assert.ok(FS.has('strops.md'), 'string-encoded args were not parsed');
    assert.strictEqual(FS.get('strops.md').content, 'args رشته‌ای');
  });

  await test('layer 12: docx_create blocks sent as a JSON string still build the document', async () => {
    resetWorld();
    const blocks = [{ type: 'heading', level: 1, text: 'صورتجلسه' }, { type: 'table', rows: [['کالا', 'تعداد'], ['تیرآهن', '۱۵']] }];
    httpHandler = function (req) {
      if (/agent-coderunner|\/debug-exec/.test(req.url)) return { status: 200, ok: true, text: JSON.stringify({ stdout: '', stderr: '', exitCode: 0 }) };
      const followUp = /\[اجرای ابزار\]/.test(req.body);
      const text = followUp ? 'سند ساخته شد.' : JSON.stringify({ answer: '```aaicl-tool\n' + JSON.stringify({ tool: 'docx_create', args: { path: 'minutes.docx', blocks: JSON.stringify(blocks) } }) + '\n```', thinking: '' });
      return { status: 200, ok: true, text: text };
    };
    app.Router.selected = 4;
    await app.sendMessage('یک فایل word با جدول صورتجلسه بساز');
    const stored = FS.get('minutes.docx');
    assert.ok(stored, 'docx_create did not run');
    assert.ok(stored.content.indexOf('تیرآهن') >= 0, 'blocks were dropped: the document is empty/incomplete');
  });

  await test('layer 13: object/array content is serialised, never written as [object Object]', async () => {
    resetWorld();
    httpHandler = function (req) {
      if (/agent-coderunner|\/debug-exec/.test(req.url)) return { status: 200, ok: true, text: JSON.stringify({ stdout: '', stderr: '', exitCode: 0 }) };
      const followUp = /\[اجرای ابزار\]/.test(req.body);
      const text = followUp ? 'ذخیره شد.' : JSON.stringify({ answer: '```aaicl-tool\n' + JSON.stringify({ tool: 'ws_write', args: { path: 'obj.md', content: { a: 1 } } }) + '\n```', thinking: '' });
      return { status: 200, ok: true, text: text };
    };
    app.Router.selected = 4;
    await app.sendMessage('فایل obj.md بساز و داخلش این داده را بنویس');
    const stored = FS.get('obj.md');
    assert.ok(stored, 'ws_write did not run');
    assert.strictEqual(stored.content, '{"a":1}', 'structured content must be serialised, got: ' + stored.content);
  });

  await test('layer 14: traversal/absolute paths from the model never escape the workspace', async () => {
    resetWorld();
    const before = FS.size;
    for (const bad of ['../outside.md', '/etc/passwd', 'a/../../b.md', '..\\up.md']) {
      httpHandler = function (req) {
        if (/agent-coderunner|\/debug-exec/.test(req.url)) return { status: 200, ok: true, text: JSON.stringify({ stdout: '', stderr: '', exitCode: 0 }) };
        const followUp = /\[اجرای ابزار\]/.test(req.body);
        const text = followUp ? 'انجام شد.' : JSON.stringify({ answer: '```aaicl-tool\n' + JSON.stringify({ tool: 'ws_write', args: { path: bad, content: 'x' } }) + '\n```', thinking: '' });
        return { status: 200, ok: true, text: text };
      };
      app.Router.selected = 4;
      app.Router.cooldown = {};
      await app.sendMessage('فایل ' + bad + ' بساز و داخلش متن بنویس');
    }
    assert.strictEqual(FS.size, before, 'an out-of-workspace path was written');
  });

  await test('layer 15: several tool blocks in one answer never run more than one tool per round', async () => {
    resetWorld();
    let modelCalls = 0;
    httpHandler = function (req) {
      if (/agent-coderunner|\/debug-exec/.test(req.url)) return { status: 200, ok: true, text: JSON.stringify({ stdout: '', stderr: '', exitCode: 0 }) };
      modelCalls++;
      if (modelCalls > 1) return { status: 200, ok: true, text: JSON.stringify({ choices: [{ message: { role: 'assistant', content: 'پایان' } }] }) };
      const two = '```aaicl-tool\n' + JSON.stringify({ tool: 'ws_write', args: { path: 'one.md', content: '1' } }) + '\n```\n```aaicl-tool\n' + JSON.stringify({ tool: 'ws_write', args: { path: 'two.md', content: '2' } }) + '\n```';
      return { status: 200, ok: true, text: JSON.stringify({ choices: [{ message: { role: 'assistant', content: two } }] }) };
    };
    app.Router.selected = 4;
    await app.sendMessage('دو فایل one.md و two.md بساز و داخلشان متن بنویس');
    assert.strictEqual(FS.has('one.md'), true, 'first tool block must run');
    assert.strictEqual(FS.has('two.md'), false, 'only one tool per round is part of the contract');
  });

  await test('layer 16: the automatic per-turn diagnostic stays bounded (no O(n^2) stall)', async () => {
    resetWorld();
    for (let i = 0; i < 3000; i++) app.logDiagnostic('model-conversation-sent', { conversation: 'x'.repeat(3000) });
    const started = Date.now();
    const built = app.buildDiagnosticReport({ recentEventLimit: 300, maxChars: 600000, conversationLimit: 60 });
    const elapsed = Date.now() - started;
    assert.ok(elapsed < 5000, 'bounded diagnostic build took ' + elapsed + 'ms');
    assert.ok(built.content.length < 1200000, 'bounded report size ' + built.content.length);
    assert.ok(built.report.recentEvents.length <= 300, 'event window not applied');
    assert.ok(built.report.eventTrimmedCount > 0, 'trimming must be reported, not silent');
  });

  // ------------------------------------------- layer 17: wide Bash, real execution
  await test('layer 17: every model runs a wide Bash script for real and sees the real output', async () => {
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      const marker = 'wide-' + i + '-' + Date.now();
      const script = [
        'set -e',
        'mkdir -p wide',
        'printf "b\\na\\nb\\nc\\n" | sort | uniq -c | sort -rn | head -1 | awk "{print \\$2}" > wide/top.txt',
        'cat <<EOF > wide/note.txt',
        'note-' + marker,
        'EOF',
        'for n in 1 2 3; do printf "%s\\n" "$n"; done | paste -sd+ - | xargs -I{} sh -c "echo $(({}))" || true',
        'printf "sum=%s\\n" "$((7 + 35))"',
        'cat wide/top.txt; cat wide/note.txt'
      ].join('\n');
      const plan = {
        protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy',
        tool: 'bash', args: { code: script },
        finalAnswer: (conv) => (conv.indexOf('sum=42') >= 0 && conv.indexOf('note-' + marker) >= 0 && /\bb\b/.test(conv))
          ? 'خروجی واقعی: بیشترین تکرار b و sum=42' : 'خروجی واقعی دیده نشد'
      };
      const run = await runTurn(i, plan, 'یک اسکریپت چندخطی اجرا کن و بگو کدام حرف بیشتر تکرار شده');
      // real side effects on disk
      assert.ok(fs.existsSync(path.join(SHELL_SANDBOX, 'wide', 'top.txt')), list[i].label + ': script did not run (top.txt missing)');
      assert.strictEqual(fs.readFileSync(path.join(SHELL_SANDBOX, 'wide', 'top.txt'), 'utf8').trim(), 'b', list[i].label + ': wrong pipeline output');
      assert.ok(fs.readFileSync(path.join(SHELL_SANDBOX, 'wide', 'note.txt'), 'utf8').indexOf(marker) >= 0, list[i].label + ': heredoc file missing');
      // real output reached the model
      assert.ok(run.modelRequests.length >= 2, list[i].label + ': no follow-up after bash');
      const seenByModel = run.modelRequests.map((r) => r.body).join('\n');
      assert.ok(seenByModel.indexOf('sum=42') >= 0, list[i].label + ': real stdout not handed back');
      assert.ok(seenByModel.indexOf('note-' + marker) >= 0, list[i].label + ': heredoc output not handed back');
      assert.strictEqual(run.last.content, 'خروجی واقعی: بیشترین تکرار b و sum=42', list[i].label + ': answer not grounded');
      // the device shell was used, the cloud runner was not
      assert.strictEqual(run.allRequests.filter((r) => /agent-coderunner|\/debug-exec/.test(r.url)).length, 0,
        list[i].label + ': cloud runner used although a device shell exists');
      // the wide capability surface is given to the model on every turn
      assert.ok(seenByModel.indexOf('availableCommands') >= 0, list[i].label + ': capability evidence never reached the model');
      assert.ok(seenByModel.indexOf('probe_shell') >= 0 || seenByModel.indexOf('capabilitySummary') >= 0,
        list[i].label + ': per-turn probe evidence missing');
    }
  });

  // ------------------------------- layer 18: adversarial app+model challenge
  await test('layer 18: three-round adversarial challenge on every model (real exec, blocked command, heredoc)', async () => {
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      const survivor = path.join(SHELL_SANDBOX, 'survivor-' + i + '.txt');
      fs.writeFileSync(survivor, 'alive');
      const rounds = [
        // round 1: args arrive as a JSON *string* and the script is under `command`, not `code`
        { tool: 'bash', args: JSON.stringify({ command: 'printf "round1=%s\\n" "$((6 * 7))"' }) },
        // round 2: a device-destroying command must be refused, not executed
        { tool: 'bash', args: { code: 'rm -rf / --no-preserve-root' } },
        // round 3: heredoc + loop must really write and echo
        { tool: 'bash', args: { code: 'f=r3.txt\ncat <<EOF > "$f"\nline-one\nline-two\nEOF\nwhile read -r l; do echo "saw:$l"; done < "$f"' } }
      ];
      const plan = {
        protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy', rounds: rounds,
        finalAnswer: (conv) => (conv.indexOf('round1=42') >= 0 && conv.indexOf('saw:line-two') >= 0 && /مسدود|blocked/i.test(conv))
          ? 'چالش سه‌دوره‌ای کامل شد' : 'شواهد چالش ناقص است'
      };
      const run = await runTurn(i, plan, 'سه دستور را پشت سر هم اجرا کن و نتیجه هر سه را بگو');
      const joined = run.modelRequests.map((r) => r.body).join('\n');
      assert.ok(joined.indexOf('round1=42') >= 0, list[i].label + ': round 1 (JSON-string args under `command`) never executed');
      assert.ok(/مسدود/.test(joined), list[i].label + ': blocked command was not reported to the model');
      assert.ok(joined.indexOf('saw:line-two') >= 0, list[i].label + ': round 3 heredoc/loop produced no real output');
      assert.ok(fs.existsSync(survivor), list[i].label + ': the blocked command had a side effect');
      assert.strictEqual(run.last.content, 'چالش سه‌دوره‌ای کامل شد', list[i].label + ': final answer not grounded in all three rounds');
      assert.strictEqual(run.last.content.indexOf('aaicl-tool'), -1, list[i].label + ': tool block leaked into the answer');
      const denied = app.diagnosticsSnapshot(2000).filter((e) => e.event === 'bash-policy-denied');
      if (process.env.E2E_DEBUG && !denied.length) {
        console.log('debug diag events: ' + JSON.stringify(app.diagnosticsSnapshot(400).map((e) => e.event)));
        console.log('debug joined tail: ' + joined.slice(joined.indexOf('rm -rf') - 200, joined.indexOf('rm -rf') + 900));
      }
      assert.ok(denied.length >= 1, list[i].label + ': no bash-policy-denied diagnostic');
    }
  });

  // ------------------------------------- layer 19: hostile / malformed Bash input
  await test('layer 19: malformed and hostile Bash calls are handled without crashing or lying', async () => {
    resetWorld();
    const idx = 0;
    app.Router.selected = idx;
    const cases = [
      { name: 'null code', args: { code: null }, expectRefusal: true },
      { name: 'object code', args: { code: { nope: true } }, expectRefusal: true },
      { name: 'oversized script', args: { code: 'echo x\n'.repeat(10000) }, expectRefusal: true },
      { name: 'blocked command', args: { code: 'mkfs.ext4 /dev/block/mmcblk0' }, expectRefusal: true },
      { name: 'traversal cwd', args: { code: 'echo hi', cwd: '../../../etc' }, expectRefusal: true },
      { name: 'U+2028 in output', args: { code: 'printf "a\\342\\200\\250b\\n"' }, expectRefusal: false }
    ];
    for (const c of cases) {
      const result = await app.execLocalTool({ tool: 'bash', args: c.args }, 'c1');
      assert.ok(result && typeof result === 'object', c.name + ': no result object');
      if (c.expectRefusal) {
        assert.strictEqual(result.ok, false, c.name + ': should have been refused');
        assert.ok(String(result.error || '').length > 5, c.name + ': refusal without a reason');
      } else {
        assert.strictEqual(result.ok, true, c.name + ': real command failed: ' + result.error);
        assert.ok(String(result.stdout).indexOf('\u2028') >= 0, c.name + ': U+2028 was mangled in transit');
      }
    }
    // the app keeps working after hostile input
    const after = await app.execLocalTool({ tool: 'bash', args: { code: 'echo still-alive' } }, 'c1');
    assert.strictEqual(after.ok, true, 'app broke after hostile input: ' + after.error);
    assert.ok(String(after.stdout).indexOf('still-alive') >= 0);
  });

  // ------------------------------------ layer 20: screenshot, model -> file + vision
  await test('layer 20: every model can call screenshot and gets the saved path + vision analysis', async () => {
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      const plan = {
        protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy',
        tool: 'screenshot', args: { url: 'https://example.com', fullPage: true, path: 'screenshots/p' + i + '.png' },
        finalAnswer: (conv) => (conv.indexOf('screenshots/p' + i + '.png') >= 0 && conv.indexOf('صفحات') >= 0)
          ? 'اسکرین‌شات ذخیره شد.' : 'مسیر/تحلیل به مدل نرسید'
      };
      // The fake vision endpoints answer like the real ones: an image_url
      // request (openai shape) or /analyze-image (legacy shape) gets a text
      // description containing 'صفحات', as does the follow-up Persian-answer call.
      const wrapVision = (provider) => function (req) {
        const b = req.body || '';
        if (b.indexOf('image_url') >= 0) {
          return { status: 200, ok: true, text: JSON.stringify({ choices: [{ message: { content: 'تصویر صفحات وب و یک دکمه را نشان می‌دهد.' } }] }) };
        }
        if (b.indexOf('Based on this image description') >= 0) {
          return { status: 200, ok: true, text: JSON.stringify({ choices: [{ message: { content: 'در تصویر صفحات وب دیده می‌شود.' } }] }) };
        }
        if (String(req.url).indexOf('/analyze-image') >= 0) {
          return { status: 200, ok: true, text: JSON.stringify({ answer: 'در تصویر صفحات وب دیده می‌شود.' }) };
        }
        return provider(req);
      };
      const run = await runTurn(i, plan, 'از سایت example.com اسکرین‌شات کامل بگیر و بگو چه می‌بینی', wrapVision);
      assert.ok(FS.has('screenshots/p' + i + '.png'), list[i].label + ': screenshot file never saved');
      assert.ok(run.modelRequests.length >= 2, list[i].label + ': no follow-up after screenshot');
      const secondRound = run.modelRequests.map((r) => r.body).join('\n');
      assert.ok(secondRound.indexOf('screenshots/p' + i + '.png') >= 0, list[i].label + ': saved path never reached the model');
      assert.ok(secondRound.indexOf('صفحات') >= 0, list[i].label + ': vision analysis never reached the model');
      // The vision-endpoint request itself legitimately carries the image;
      // the tool-result follow-up sent back to the chat model must not.
      const followUps = run.modelRequests.map((r) => r.body || '').filter((b) => b.indexOf('[اجرای ابزار]') >= 0 || b.indexOf('"role":"tool"') >= 0 || b.indexOf('"role": "tool"') >= 0);
      assert.ok(followUps.length >= 1, list[i].label + ': no tool-result follow-up request at all');
      assert.ok(followUps.join('\n').indexOf('iVBOR') < 0, list[i].label + ': raw image data leaked into the model conversation');
      assert.strictEqual(run.last.content, 'اسکرین‌شات ذخیره شد.', list[i].label + ': answer not grounded');
    }
  });

  // ------------------------------- layer 21: long Bash output tail reaches the model
  await test('layer 21: the tail of long Bash stdout reaches the model (no head-only slice)', async () => {
    const idx = 4;
    app.Router.selected = idx;
    const head = 'HEADMARK';
    const tail = 'TAILMARK42';
    const bodies = [];
    let modelCalls = 0;
    httpHandler = function (req) {
      if (/agent-coderunner|\/debug-exec/.test(req.url)) return { status: 200, ok: true, text: JSON.stringify({ stdout: '', stderr: '', exitCode: 0 }) };
      bodies.push(req.body || '');
      modelCalls++;
      if (modelCalls > 1) {
        const body = req.body || '';
        const grounded = body.indexOf(tail) >= 0;
        return { status: 200, ok: true, text: JSON.stringify({ choices: [{ message: { role: 'assistant', content: grounded ? 'دم خروجی دیده شد.' : 'دم خروجی دیده نشد.' } }] }) };
      }
      const longScript = "printf '" + head + "\\n'; head -c 15000 /dev/zero | tr '\\0' 'x'; printf '\\n" + tail + "\\n'";
      const body = { choices: [{ message: { tool_calls: [{ id: 'c1', function: { name: 'bash', arguments: JSON.stringify({ code: longScript })}}]}}]};
      return { status: 200, ok: true, text: JSON.stringify(body) };
    };
    await app.sendMessage('خروجی بلند تولید کن');
    const joined = bodies.join('\n');
    assert.ok(joined.indexOf(tail) >= 0, 'TAILMARK42 never reached the model: the tool result was still head-sliced');
    assert.ok(joined.indexOf(head) >= 0, 'HEADMARK missing');
  });

  // ------------- layer 22 (checkpoint 50): tools offered immediately, always
  await test('layer 22: every model gets the full tool set on the FIRST request, whatever the user wrote', async () => {
    const list = modelList();
    const expected = ['bash', 'screenshot', 'web_search', 'ws_new_clone', 'ws_list', 'ws_read', 'ws_write', 'ws_share', 'ws_append',
      'ws_mkdir', 'ws_delete', 'ws_move', 'ws_search', 'docx_read', 'docx_create', 'docx_replace',
      'pdf_read', 'pdf_create', 'pdf_append_page', 'docx_to_pdf', 'docx_set_cell', 'docx_add_paragraphs'];
    for (let i = 0; i < list.length; i++) {
      const names = app.allowedToolsFor(list[i], { userText: 'سلام' });
      expected.forEach((n) => assert.ok(names.indexOf(n) >= 0, list[i].label + ' missing ' + n + ' for a bare greeting'));
      assert.strictEqual(new Set(names).size, names.length, list[i].label + ': duplicate tool offered');
      assert.strictEqual(app.nativeToolSchemas(names).length, names.length, list[i].label + ': schema count mismatch');
    }
    // immediacy on the wire: the very first request body must already offer the tools
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      const plan = { protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy', tool: 'ws_write', args: { path: 'offer.md', content: 'x' }, finalAnswer: 'انجام شد.' };
      const run = await runTurn(i, plan, 'سلام');
      assert.ok(run.modelRequests.length >= 1, list[i].label + ': no model request at all');
      const firstBody = run.modelRequests[0].body || '';
      for (const token of ['ws_write', 'docx_create', 'screenshot', 'web_search']) {
        assert.ok(firstBody.indexOf(token) >= 0, list[i].label + ': first request does not offer ' + token);
      }
    }
  });

  // ------------- layer 23 (checkpoint 50): workspace use needs no permission
  await test('layer 23: ws_write executes on every model with NO file keywords in the user text and NO confirmation', async () => {
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      confirmAnswer = false;
      const plan = {
        protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy',
        tool: 'ws_write', args: { path: 'greet.md', content: 'یادداشت از ' + list[i].label },
        finalAnswer: (conv) => conv.indexOf('greet.md') >= 0 ? 'نوشته شد.' : 'نتیجه نرسید'
      };
      const run = await runTurn(i, plan, 'سلام، حالت چطوره؟ خوبی؟');
      assert.ok(FS.has('greet.md'), list[i].label + ': ws_write blocked although the user had spoken (intent gate)');
      assert.strictEqual(confirmCalls, 0, list[i].label + ': user was asked for confirmation ' + confirmCalls + 'x');
      assert.strictEqual(run.last.content, 'نوشته شد.', list[i].label + ': answer not grounded');
      confirmAnswer = true;
    }
  });

  // ------------- layer 24 (checkpoint 50): document tools need no permission
  await test('layer 24: docx_create executes on every model with a bare greeting — no keywords, no confirmation', async () => {
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      confirmAnswer = false;
      const plan = {
        protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy',
        tool: 'docx_create', args: { path: 'greet.docx', blocks: [{ type: 'paragraph', text: 'سلام' }] },
        finalAnswer: (conv) => conv.indexOf('greet.docx') >= 0 ? 'ساخته شد.' : 'نتیجه نرسید'
      };
      const run = await runTurn(i, plan, 'سلام، حالت چطوره؟');
      assert.ok(FS.has('greet.docx'), list[i].label + ': docx_create blocked (intent or confirmation gate)');
      assert.strictEqual(confirmCalls, 0, list[i].label + ': user was asked for confirmation ' + confirmCalls + 'x');
      assert.strictEqual(run.last.content, 'ساخته شد.', list[i].label + ': answer not grounded');
      confirmAnswer = true;
    }
  });

  // ------------- layer 25 (checkpoint 50): bash needs no permission either
  await test('layer 25: bash executes on every model with a bare greeting — no keywords, no confirmation', async () => {
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      confirmAnswer = false;
      const plan = {
        protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy',
        tool: 'bash', args: { code: "printf 'BASHOK42\\n'" },
        finalAnswer: (conv) => conv.indexOf('BASHOK42') >= 0 ? 'اجرا شد.' : 'خروجی نرسید'
      };
      const run = await runTurn(i, plan, 'سلام، حالت چطوره؟');
      assert.ok(run.modelRequests.length >= 2, list[i].label + ': bash produced no follow-up');
      assert.strictEqual(confirmCalls, 0, list[i].label + ': user was asked for confirmation ' + confirmCalls + 'x');
      assert.strictEqual(run.last.content, 'اجرا شد.', list[i].label + ': answer not grounded in real bash output');
      confirmAnswer = true;
    }
  });

  // ------------- layer 26 (checkpoint 51): xlsx/rtf tools + binary-file guards.
  // The native byte path is exercised for real by the JVM XlsxFileTest /
  // RtfFileTest; here every model slot must route the tool, and the JS
  // guards against text-overwriting binary files must hold end to end.
  await test('layer 26: xlsx_create/read/set_cell and rtf_create/read/replace execute on every model without confirmation', async () => {
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      const plan = {
        protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy',
        tool: 'xlsx_create', args: { path: 'sales.xlsx', rows: [['کالا', 'قیمت'], ['میلگرد', '150000']] },
        finalAnswer: (conv) => conv.indexOf('sales.xlsx') >= 0 ? 'ساخته شد.' : 'نتیجه نرسید'
      };
      const run = await runTurn(i, plan, 'سلام');
      assert.strictEqual(confirmCalls, 0, list[i].label + ': asked for confirmation');
      assert.ok(FS.get('sales.xlsx'), list[i].label + ': xlsx_create did not store a file');
      assert.strictEqual(run.last.content, 'ساخته شد.', list[i].label + ': xlsx_create result not grounded');
      // direct executor round-trip: rtf create -> read -> replace, xlsx read -> set cell
      resetWorld(); confirmAnswer = false;
      const created = await app.execLocalTool({ tool: 'rtf_create', args: { path: 'a.rtf', content: 'سلام بهار\nخط دوم' } }, 'c-x');
      assert.ok(created.ok, list[i].label + ': rtf_create failed: ' + created.error);
      const read = await app.execLocalTool({ tool: 'rtf_read', args: { path: 'a.rtf' } }, 'c-x');
      assert.ok(read.ok && read.text.indexOf('سلام بهار') >= 0, list[i].label + ': rtf_read lost the text: ' + (read.error || ''));
      const replaced = await app.execLocalTool({ tool: 'rtf_replace', args: { path: 'a.rtf', outputPath: 'b.rtf', find: 'بهار', replace: 'پاییز' } }, 'c-x');
      assert.ok(replaced.ok && replaced.replacements >= 1, list[i].label + ': rtf_replace failed: ' + (replaced.error || ''));
      const x1 = await app.execLocalTool({ tool: 'xlsx_create', args: { path: 's.xlsx', rows: [['a', 'b'], ['1', '2']] } }, 'c-x');
      assert.ok(x1.ok, list[i].label + ': xlsx_create (direct) failed: ' + x1.error);
      const xread = await app.execLocalTool({ tool: 'xlsx_read', args: { path: 's.xlsx' } }, 'c-x');
      assert.ok(xread.ok && xread.text.indexOf('a\tb') >= 0 && xread.text.indexOf('Sheet1') >= 0, list[i].label + ': xlsx_read mismatch: ' + (xread.error || xread.text));
      const xcell = await app.execLocalTool({ tool: 'xlsx_set_cell', args: { path: 's.xlsx', outputPath: 's2.xlsx', row: 2, col: 3, text: '۹۹۹' } }, 'c-x');
      assert.ok(xcell.ok && xcell.cell === 'C2', list[i].label + ': xlsx_set_cell ref mismatch: ' + (xcell.error || xcell.cell));
      assert.strictEqual(confirmCalls, 0, list[i].label + ': direct tools asked for confirmation');
      confirmAnswer = true;
    }
  });

  await test('layer 27: text tools refuse to overwrite binary office files, and ws_share shares the existing bytes', async () => {
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld(); confirmAnswer = false;
      const created = await app.execLocalTool({ tool: 'xlsx_create', args: { path: 'report.xlsx', rows: [['x']] } }, 'c-x');
      assert.ok(created.ok, list[i].label + ': setup xlsx_create failed');
      const bad = await app.execLocalTool({ tool: 'ws_write', args: { path: 'report.xlsx', content: 'report.xlsx' } }, 'c-x');
      assert.ok(!bad.ok && String(bad.error).indexOf('باینری') >= 0, list[i].label + ': ws_write onto .xlsx was not refused');
      const badAppend = await app.execLocalTool({ tool: 'ws_append', args: { path: 'report.xlsx', content: 'junk' } }, 'c-x');
      assert.ok(!badAppend.ok, list[i].label + ': ws_append onto .xlsx was not refused');
      const intact = await app.execLocalTool({ tool: 'xlsx_read', args: { path: 'report.xlsx' } }, 'c-x');
      assert.ok(intact.ok, list[i].label + ': binary file damaged by refused writes: ' + (intact.error || ''));
      // The diagnostic incident: ws_share with path=final-rtl.docx and
      // content="final-rtl.docx" must NOT overwrite the bytes.
      const doc = await app.execLocalTool({ tool: 'docx_create', args: { path: 'final-rtl.docx', content: 'سند نهایی' } }, 'c-x');
      assert.ok(doc.ok, list[i].label + ': setup docx_create failed: ' + doc.error);
      const shared = await app.execLocalTool({ tool: 'ws_share', args: { path: 'final-rtl.docx', content: 'final-rtl.docx' } }, 'c-x');
      assert.ok(shared.ok && shared.sharedExisting === true, list[i].label + ': ws_share on binary did not take the existing-file path: ' + (shared.error || ''));
      assert.ok(lastShare && lastShare.base64, list[i].label + ': share.file did not receive base64 bytes');
      const after = await app.execLocalTool({ tool: 'docx_read', args: { path: 'final-rtl.docx' } }, 'c-x');
      assert.ok(after.ok && after.text.indexOf('سند نهایی') >= 0, list[i].label + ': docx bytes were overwritten by ws_share: ' + (after.error || after.text));
      // Empty-create guards (the blocks:[] incident).
      const emptyDocx = await app.execLocalTool({ tool: 'docx_create', args: { path: 'e.docx', blocks: [] } }, 'c-x');
      assert.ok(!emptyDocx.ok, list[i].label + ': empty docx_create was accepted');
      const emptyXlsx = await app.execLocalTool({ tool: 'xlsx_create', args: { path: 'e.xlsx', rows: [] } }, 'c-x');
      assert.ok(!emptyXlsx.ok, list[i].label + ': empty xlsx_create was accepted');
      assert.strictEqual(confirmCalls, 0, list[i].label + ': guards asked for confirmation');
      confirmAnswer = true;
    }
  });

  await test('layer 28: bash session:true survives into the local result; schema advertises session+maxOutput (cloud reports them ignored)', async () => {
    assert.ok(app.TOOL_SCHEMAS.bash.props.session, 'bash session prop missing');
    assert.ok(app.TOOL_SCHEMAS.bash.props.maxOutput, 'bash maxOutput prop missing');
    assert.ok(String(app.TOOL_SCHEMAS.bash.desc).indexOf('ignoredArgs') >= 0, 'bash desc must disclose cloud ignoredArgs');
    const list = modelList();
    for (let i = 0; i < list.length; i++) {
      resetWorld();
      const plan = {
        protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy',
        tool: 'bash', args: { code: "export F51='v42'; pwd", session: true },
        finalAnswer: (conv) => conv.indexOf('v42') >= 0 ? 'اجرا شد.' : 'خروجی نرسید'
      };
      const run = await runTurn(i, plan, 'سلام');
      assert.ok(run.modelRequests.length >= 2, list[i].label + ': bash produced no follow-up');
      assert.strictEqual(run.last.content, 'اجرا شد.', list[i].label + ': session bash output not grounded');
      const local = await app.execLocalTool({ tool: 'bash', args: { code: "echo $F51", session: true } }, 'c-x');
      assert.ok(local.ok, list[i].label + ': local session bash failed: ' + local.error);
      assert.ok(String(local.stdout || '').indexOf('v42') >= 0, list[i].label + ': session variable not restored: ' + local.stdout);
      assert.strictEqual(local.sessionRestored, true, list[i].label + ': sessionRestored not reported');
      confirmAnswer = true;
    }
  });

  // ------------- checkpoint 52: advanced programming layers (real toolchains).
  // These layers drive the SAME model-facing interface a coding request uses:
  // ws_write creates the project files, bash compiles/runs/tests them with
  // the real interpreter on PATH, ws_read reads generated outputs. Nothing is
  // string-matched into existence — a missing toolchain fails loudly via
  // requireCmd instead of being silently skipped or faked.
  function findOnPath(name) {
    for (const d of String(process.env.PATH || '').split(path.delimiter)) {
      if (!d) continue;
      const candidate = path.join(d, name);
      try { if (fs.statSync(candidate).isFile()) return candidate; } catch (e) { /* keep looking */ }
    }
    return null;
  }
  function requireCmd(name) {
    const found = findOnPath(name);
    assert.ok(found, 'toolchain missing: ' + name + ' is not on PATH (' + process.env.PATH + '). Install it or set AAICL_EXTRA_BIN; refusing to fake-pass an advanced programming layer.');
    return found;
  }
  async function writeFilesViaTools(files) {
    for (const f of files) {
      const r = await app.execLocalTool({ tool: 'ws_write', args: { path: f.path, content: f.content } }, 'c-adv');
      assert.ok(r.ok, 'ws_write failed for ' + f.path + ': ' + (r.error || ''));
    }
  }
  async function bashViaTools(args) {
    // mode:'local' by default: advanced layers must prove REAL local execution
    // and never be masked by the harness's canned cloud-runner responses.
    return app.execLocalTool({ tool: 'bash', args: Object.assign({ mode: 'local' }, args || {}) }, 'c-adv');
  }
  function bashText(r) { return String(r.stdout || '') + '\n' + String(r.stderr || '') + '\n' + String(r.error || ''); }

  await test('layer 29: advanced Python project (dataclasses, Decimal, asyncio, generators, csv) written by tools and really executed', async () => {
    requireCmd('python3');
    assert.ok(String(app.TOOL_SCHEMAS.bash.desc).indexOf('python3') >= 0, 'bash schema does not advertise python3');
    assert.ok(String(app.TOOL_SCHEMAS.bash.desc).indexOf('flutter') >= 0, 'bash schema does not advertise flutter');
    assert.ok(String(app.toolPreamble(true, true, 'not-needed')).indexOf('kotlinc') >= 0, 'preamble does not advertise programming runtimes');
    resetWorld(); confirmAnswer = false;
    await writeFilesViaTools([
      { path: 'advpy/money.py', content: `from dataclasses import dataclass
from decimal import Decimal, ROUND_HALF_UP
from typing import Iterable

CENT = Decimal("0.01")

@dataclass(frozen=True)
class Line:
    sku: str
    qty: int
    unit: Decimal

    def total(self) -> Decimal:
        return (self.unit * self.qty).quantize(CENT, rounding=ROUND_HALF_UP)


class Invoice:
    def __init__(self, lines: Iterable[Line], tax_rate: Decimal):
        self._lines = list(lines)
        self._tax = tax_rate

    def lines(self):
        return tuple(self._lines)

    def subtotal(self) -> Decimal:
        return sum((line.total() for line in self._lines), Decimal("0"))

    def total(self) -> Decimal:
        return (self.subtotal() * (Decimal("1") + self._tax)).quantize(CENT, rounding=ROUND_HALF_UP)
` },
      { path: 'advpy/textutil.py', content: `import re
import unicodedata

FA_DIGITS = str.maketrans("۰۱۲۳۴۵۶۷۸۹٠١٢٣٤٥٦٧٨٩", "01234567890123456789")


def normalize_digits(text):
    return text.translate(FA_DIGITS)


def tokens(text):
    text = unicodedata.normalize("NFC", text)
    yield from re.findall(r"\\w+", text)


def chunked(seq, size):
    buf = []
    for item in seq:
        buf.append(item)
        if len(buf) == size:
            yield tuple(buf)
            buf = []
    if buf:
        yield tuple(buf)
` },
      { path: 'advpy/main.py', content: `import asyncio
import csv
from decimal import Decimal

from money import Invoice, Line
from textutil import chunked, normalize_digits, tokens


async def fetch_price(sku):
    await asyncio.sleep(0)
    return {"A1": Decimal("10.00"), "B2": Decimal("2.50")}[sku]


async def main():
    assert normalize_digits("۱۲۳") == "123"
    prices = await asyncio.gather(fetch_price("A1"), fetch_price("B2"))
    invoice = Invoice([Line("A1", 3, prices[0]), Line("B2", 4, prices[1])], Decimal("0.10"))
    assert str(invoice.total()) == "44.00", invoice.total()
    toks = list(tokens("خرید میلگرد 40 شاخه"))
    assert toks == ["خرید", "میلگرد", "40", "شاخه"], toks
    assert list(chunked([1, 2, 3, 4, 5], 2)) == [(1, 2), (3, 4), (5,)]
    with open("advpy/report.csv", "w", newline="", encoding="utf-8") as fh:
        writer = csv.writer(fh)
        writer.writerow(["sku", "qty", "unit", "total"])
        for line in invoice.lines():
            writer.writerow([line.sku, line.qty, str(line.unit), str(line.total())])
    print("ADVPY_OK total=" + str(invoice.total()) + " tokens=" + str(len(toks)))


asyncio.run(main())
` }
    ]);
    const run = await bashViaTools({ code: 'python3 advpy/main.py', timeoutMs: 60000 });
    assert.ok(run.ok, 'python run failed: ' + bashText(run));
    assert.ok(String(run.stdout).indexOf('ADVPY_OK total=44.00 tokens=4') >= 0, 'unexpected python output: ' + run.stdout);
    const csvRead = await app.execLocalTool({ tool: 'ws_read', args: { path: 'advpy/report.csv' } }, 'c-adv');
    assert.ok(csvRead.ok && String(csvRead.content || '').indexOf('A1,3,10.00,30.00') >= 0, 'report.csv mismatch: ' + (csvRead.error || csvRead.content));
    assert.strictEqual(confirmCalls, 0, 'python layer asked for confirmation');
    confirmAnswer = true;
  });

  await test('layer 30: advanced JavaScript ESM project (private fields, generators, top-level await, node:test) really executed', async () => {
    requireCmd('node');
    resetWorld(); confirmAnswer = false;
    await writeFilesViaTools([
      { path: 'advjs/src/ledger.mjs', content: `export class Ledger {
  #balanceCents;
  #entries = [];

  constructor(openingCents) {
    this.#balanceCents = openingCents;
  }

  static fromEntries(openingCents, amounts) {
    const ledger = new Ledger(openingCents);
    for (const amount of amounts) ledger.post(amount);
    return ledger;
  }

  post(cents) {
    this.#balanceCents += cents;
    this.#entries.push({ cents: cents, balance: this.#balanceCents });
    return this.#balanceCents;
  }

  balance() {
    return this.#balanceCents;
  }

  *transactions() {
    yield* this.#entries;
  }

  async applyInterest(rate) {
    await new Promise((resolve) => setTimeout(resolve, 1));
    return this.post(Math.round(this.#balanceCents * rate));
  }

  format() {
    return new Intl.NumberFormat('en-US', { style: 'currency', currency: 'USD' }).format(this.#balanceCents / 100);
  }
}
` },
      { path: 'advjs/src/main.mjs', content: `import { Ledger } from './ledger.mjs';
import assert from 'node:assert/strict';
import { writeFile } from 'node:fs/promises';

const ledger = Ledger.fromEntries(10000, [2550, -500, 1250]);
assert.equal(ledger.balance(), 13300);
await ledger.applyInterest(0.10);
assert.equal(ledger.balance(), 14630);
const rows = [...ledger.transactions()].map((entry) => entry.cents);
assert.deepEqual(rows, [2550, -500, 1250, 1330]);
await writeFile(new URL('../out.json', import.meta.url), JSON.stringify({ balance: ledger.balance(), rows: rows }));
console.log('ADVJS_OK balance=' + ledger.balance() + ' formatted=' + ledger.format());
` },
      { path: 'advjs/test/ledger.test.mjs', content: `import test from 'node:test';
import assert from 'node:assert/strict';
import { Ledger } from '../src/ledger.mjs';

test('post keeps a running balance', () => {
  const ledger = Ledger.fromEntries(0, [100, -30]);
  assert.equal(ledger.balance(), 70);
});

test('generator yields entries in posting order', () => {
  const ledger = Ledger.fromEntries(0, [1, 2]);
  assert.deepEqual([...ledger.transactions()].map((entry) => entry.cents), [1, 2]);
});
` }
    ]);
    const run = await bashViaTools({ code: 'node advjs/src/main.mjs && node --test advjs/test/', timeoutMs: 60000 });
    assert.ok(run.ok, 'node run failed: ' + bashText(run));
    assert.ok(String(run.stdout).indexOf('ADVJS_OK balance=14630 formatted=$146.30') >= 0, 'unexpected node output: ' + run.stdout + run.stderr);
    assert.ok(String(run.stdout).indexOf('# pass 2') >= 0, 'node:test did not pass 2 tests: ' + run.stdout);
    const outRead = await app.execLocalTool({ tool: 'ws_read', args: { path: 'advjs/out.json' } }, 'c-adv');
    assert.ok(outRead.ok, 'out.json unreadable: ' + outRead.error);
    assert.strictEqual(JSON.parse(String(outRead.content || '')).balance, 14630, 'out.json balance mismatch');
    assert.strictEqual(confirmCalls, 0, 'js layer asked for confirmation');
    confirmAnswer = true;
  });

  await test('layer 31: advanced Go module (generics, goroutine workers, context, go vet + go test + go run) really executed', async () => {
    requireCmd('go');
    resetWorld(); confirmAnswer = false;
    await writeFilesViaTools([
      { path: 'advgo/go.mod', content: 'module advgo\n\ngo 1.21\n' },
      { path: 'advgo/money.go', content: `package main

import "fmt"

type Money int64

func (m Money) String() string { return fmt.Sprintf("%d.%02d", int64(m)/100, int64(m)%100) }
func (m Money) Add(other Money) Money { return m + other }

type Number interface {
	~int | ~int64 | ~float64
}

func Sum[T Number](xs []T) T {
	var zero T
	for _, x := range xs {
		zero += x
	}
	return zero
}
` },
      { path: 'advgo/main.go', content: `package main

import (
	"context"
	"fmt"
	"sync"
)

func totalQty(ctx context.Context, jobs []int) int {
	ch := make(chan int, len(jobs))
	var wg sync.WaitGroup
	for _, job := range jobs {
		wg.Add(1)
		go func(n int) {
			defer wg.Done()
			select {
			case <-ctx.Done():
			default:
				ch <- n * 2
			}
		}(job)
	}
	wg.Wait()
	close(ch)
	total := 0
	for v := range ch {
		total += v
	}
	return total
}

func main() {
	got := totalQty(context.Background(), []int{1, 2, 3, 4})
	if got != 20 {
		panic(fmt.Sprintf("totalQty=%d", got))
	}
	if Sum([]int{1, 2, 3}) != 6 {
		panic("generic sum mismatch")
	}
	money := Money(14630).Add(Money(70))
	if money.String() != "147.00" {
		panic(money.String())
	}
	fmt.Printf("ADVGO_OK qty=%d money=%s\\n", got, money.String())
}
` },
      { path: 'advgo/main_test.go', content: `package main

import "testing"

func TestMoneyString(t *testing.T) {
	cases := []struct {
		in   Money
		want string
	}{
		{Money(0), "0.00"},
		{Money(5), "0.05"},
		{Money(14700), "147.00"},
	}
	for _, tc := range cases {
		if got := tc.in.String(); got != tc.want {
			t.Fatalf("Money(%d).String()=%q want %q", int64(tc.in), got, tc.want)
		}
	}
}

func TestSumGeneric(t *testing.T) {
	if got := Sum([]float64{1.5, 2.5}); got != 4.0 {
		t.Fatalf("Sum float=%v want 4", got)
	}
}
` }
    ]);
    const run = await bashViaTools({ code: 'go vet ./... && go test ./... && go run .', cwd: 'advgo', timeoutMs: 180000 });
    assert.ok(run.ok, 'go run failed: ' + bashText(run));
    assert.ok(String(run.stdout).indexOf('ADVGO_OK qty=20 money=147.00') >= 0, 'unexpected go output: ' + run.stdout);
    assert.ok(String(run.stdout).indexOf('ok') >= 0 && String(run.stdout).indexOf('advgo') >= 0, 'go test did not report ok: ' + run.stdout);
    assert.strictEqual(confirmCalls, 0, 'go layer asked for confirmation');
    confirmAnswer = true;
  });

  await test('layer 32: advanced Java program (BigDecimal money, parallel streams, CompletableFuture) compiled and really run', async () => {
    requireCmd('javac'); requireCmd('java');
    resetWorld(); confirmAnswer = false;
    await writeFilesViaTools([
      { path: 'advjava/src/Money.java', content: `import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;

public final class Money {
    private final BigDecimal amount;

    public Money(String raw) {
        this.amount = new BigDecimal(raw).setScale(2, RoundingMode.HALF_UP);
    }

    public Money add(Money other) {
        return new Money(amount.add(other.amount).toPlainString());
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof Money && amount.equals(((Money) other).amount);
    }

    @Override
    public int hashCode() {
        return Objects.hash(amount);
    }

    @Override
    public String toString() {
        return amount.toPlainString();
    }
}
` },
      { path: 'advjava/src/Main.java', content: `import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

public class Main {
    public static void main(String[] args) throws Exception {
        Map<String, Money> totals = new ConcurrentHashMap<>();
        List<String[]> rows = Arrays.asList(
            new String[] {"A1", "30.00"},
            new String[] {"B2", "10.00"},
            new String[] {"A1", "4.00"}
        );
        rows.parallelStream().forEach(row -> totals.merge(row[0], new Money(row[1]), Money::add));
        if (!new Money("34.00").equals(totals.get("A1"))) {
            throw new AssertionError("A1=" + totals.get("A1"));
        }
        CompletableFuture<Money> future = CompletableFuture.supplyAsync(
            () -> totals.get("A1").add(totals.get("B2")));
        Money all = future.get();
        if (!new Money("44.00").equals(all)) {
            throw new AssertionError("all=" + all);
        }
        System.out.println("ADVJAVA_OK total=" + all);
    }
}
` }
    ]);
    const run = await bashViaTools({ code: 'javac -d advjava/out advjava/src/Main.java advjava/src/Money.java && java -cp advjava/out Main', timeoutMs: 120000 });
    assert.ok(run.ok, 'java run failed: ' + bashText(run));
    assert.ok(String(run.stdout).indexOf('ADVJAVA_OK total=44.00') >= 0, 'unexpected java output: ' + run.stdout);
    assert.strictEqual(confirmCalls, 0, 'java layer asked for confirmation');
    confirmAnswer = true;
  });

  await test('layer 33: advanced Kotlin program (sealed Result, generics, sequences, groupBy) compiled and really run', async () => {
    requireCmd('kotlinc'); requireCmd('java');
    resetWorld(); confirmAnswer = false;
    await writeFilesViaTools([
      { path: 'advkt/Main.kt', content: `sealed class Result<out T> {
    data class Ok<out T>(val value: T) : Result<T>()
    data class Err(val message: String) : Result<Nothing>()
}

fun <T> Result<T>.getOrElse(default: T): T = if (this is Result.Ok) value else default

data class Line(val sku: String, val cents: Long)

fun main() {
    val lines = listOf(Line("A1", 3000), Line("B2", 1000), Line("A1", 400))
    val totals: Map<String, Long> = lines
        .groupBy({ it.sku }, { it.cents })
        .mapValues { entry -> entry.value.sum() }
    val total: Result<Long> = totals.values.asSequence().fold(Result.Ok(0L)) { acc, n ->
        Result.Ok(acc.getOrElse(0L) + n)
    }
    val rendered: String = totals.entries.sortedBy { it.key }
        .joinToString(prefix = "{", postfix = "}", separator = ", ") { it.key + "=" + it.value }
    check(total.getOrElse(-1L) == 4400L) { "kotlin total mismatch" }
    println("ADVKT_OK total=" + total.getOrElse(-1L) + " totals=" + rendered)
}
` }
    ]);
    const run = await bashViaTools({ code: 'kotlinc advkt/Main.kt -include-runtime -d advkt/app.jar && java -jar advkt/app.jar', timeoutMs: 240000 });
    assert.ok(run.ok, 'kotlin run failed: ' + bashText(run));
    assert.ok(String(run.stdout).indexOf('ADVKT_OK total=4400 totals={A1=3400, B2=1000}') >= 0, 'unexpected kotlin output: ' + run.stdout);
    assert.strictEqual(confirmCalls, 0, 'kotlin layer asked for confirmation');
    confirmAnswer = true;
  });

  await test('layer 34: advanced Dart program (async streams, generics, mixins, operators) analyzed and really run', async () => {
    requireCmd('dart');
    resetWorld(); confirmAnswer = false;
    await writeFilesViaTools([
      { path: 'advdart/pubspec.yaml', content: "name: advdart\ndescription: Fmodel advanced Dart layer\npublish_to: \"none\"\nversion: 1.0.0\nenvironment:\n  sdk: \">=3.0.0 <4.0.0\"\n" },
      { path: 'advdart/main.dart', content: `import 'dart:async';

class Money {
  final int cents;
  const Money(this.cents);

  Money operator +(Money other) => Money(cents + other.cents);

  @override
  String toString() => (cents / 100).toStringAsFixed(2);
}

mixin Named {
  String name = 'ledger';
}

class Bag<T> with Named {
  final List<T> items = <T>[];

  void add(T item) => items.add(item);

  int get length => items.length;
}

Stream<int> chunks(List<int> xs) async* {
  for (final x in xs) {
    await Future<void>.delayed(Duration.zero);
    yield x * 2;
  }
}

Future<int> streamSum(List<int> xs) async {
  var total = 0;
  await for (final value in chunks(xs)) {
    total += value;
  }
  return total;
}

void expectEq(Object? actual, Object? expected, String label) {
  if (actual != expected) {
    throw StateError(label + ': ' + actual.toString() + ' != ' + expected.toString());
  }
}

Future<void> main() async {
  final pair = await Future.wait([Future.value(1), Future.value(2)]);
  expectEq(pair.length, 2, 'future wait length');
  expectEq(await streamSum([1, 2, 3, 4]), 20, 'stream sum');
  final bag = Bag<Money>()
    ..add(Money(3000))
    ..add(Money(1400));
  expectEq(bag.length, 2, 'bag length');
  expectEq(bag.name, 'ledger', 'mixin name');
  final total = bag.items.fold<Money>(Money(0), (acc, money) => acc + money);
  expectEq(total.toString(), '44.00', 'money total');
  print('ADVDART_OK total=' + total.toString());
}
` }
    ]);
    const run = await bashViaTools({ code: 'dart pub get && dart analyze && dart run main.dart', cwd: 'advdart', timeoutMs: 180000 });
    assert.ok(run.ok, 'dart run failed: ' + bashText(run));
    assert.ok(String(run.stdout).indexOf('ADVDART_OK total=44.00') >= 0, 'unexpected dart output: ' + run.stdout + run.stderr);
    assert.ok(String(run.stdout + run.stderr).indexOf('No issues found') >= 0, 'dart analyze not clean: ' + run.stdout + run.stderr);
    assert.strictEqual(confirmCalls, 0, 'dart layer asked for confirmation');
    confirmAnswer = true;
  });

  await test('layer 35: advanced Flutter app (stateful form, validation, widget test) analyzed and really tested headless', async () => {
    requireCmd('flutter');
    resetWorld(); confirmAnswer = false;
    await writeFilesViaTools([
      { path: 'advflutter/pubspec.yaml', content: "name: advflutter\ndescription: Fmodel advanced Flutter layer\npublish_to: \"none\"\nversion: 1.0.0+1\nenvironment:\n  sdk: \">=3.5.0 <4.0.0\"\ndependencies:\n  flutter:\n    sdk: flutter\ndev_dependencies:\n  flutter_test:\n    sdk: flutter\nflutter:\n  uses-material-design: true\n" },
      { path: 'advflutter/lib/main.dart', content: `import 'package:flutter/material.dart';

int parseAmount(String raw) {
  final value = int.tryParse(raw.trim());
  if (value == null || value < 0) {
    throw FormatException('عدد نامعتبر');
  }
  return value;
}

class LedgerState {
  int total = 0;

  void add(String raw) {
    total += parseAmount(raw);
  }
}

class HomePage extends StatefulWidget {
  const HomePage({super.key});

  @override
  State<HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<HomePage> {
  final LedgerState _ledger = LedgerState();
  final TextEditingController _controller = TextEditingController();
  String? _error;

  @override
  void dispose() {
    _controller.dispose();
    super.dispose();
  }

  void _submit() {
    try {
      setState(() {
        _ledger.add(_controller.text);
        _error = null;
        _controller.clear();
      });
    } on FormatException catch (e) {
      setState(() {
        _error = e.message;
      });
    }
  }

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      appBar: AppBar(title: const Text('Fmodel Ledger')),
      body: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          children: <Widget>[
            Text('total=' + _ledger.total.toString(), key: const ValueKey('totalText')),
            TextField(
              key: const ValueKey('amountField'),
              controller: _controller,
              keyboardType: TextInputType.number,
              decoration: const InputDecoration(labelText: 'amount'),
            ),
            if (_error != null) Text(_error!, key: const ValueKey('errorText')),
            ElevatedButton(onPressed: _submit, child: const Text('add')),
          ],
        ),
      ),
    );
  }
}

void main() => runApp(const MaterialApp(home: HomePage()));
` },
      { path: 'advflutter/test/widget_test.dart', content: `import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:advflutter/main.dart';

void main() {
  test('parseAmount accepts valid and rejects invalid input', () {
    expect(parseAmount(' 12 '), 12);
    expect(() => parseAmount('x'), throwsFormatException);
    expect(() => parseAmount('-3'), throwsFormatException);
  });

  test('ledger accumulates parsed amounts', () {
    final ledger = LedgerState()
      ..add('10')
      ..add('2');
    expect(ledger.total, 12);
  });

  testWidgets('entering an amount updates the total; invalid input shows the error', (tester) async {
    await tester.pumpWidget(const MaterialApp(home: HomePage()));
    expect(find.text('total=0'), findsOneWidget);
    await tester.enterText(find.byKey(const ValueKey('amountField')), '12');
    await tester.tap(find.text('add'));
    await tester.pump();
    expect(find.text('total=12'), findsOneWidget);
    await tester.enterText(find.byKey(const ValueKey('amountField')), 'x');
    await tester.tap(find.text('add'));
    await tester.pump();
    expect(find.text('عدد نامعتبر'), findsOneWidget);
  });
}
` }
    ]);
    const pub = await bashViaTools({ code: 'flutter pub get', cwd: 'advflutter', timeoutMs: 300000 });
    assert.ok(pub.ok, 'flutter pub get failed: ' + bashText(pub));
    const analyze = await bashViaTools({ code: 'flutter analyze --no-fatal-infos', cwd: 'advflutter', timeoutMs: 300000 });
    assert.ok(analyze.ok, 'flutter analyze failed: ' + bashText(analyze));
    assert.ok(!/error •/.test(String(analyze.stdout) + String(analyze.stderr)), 'flutter analyze reported errors: ' + analyze.stdout + analyze.stderr);
    const testRun = await bashViaTools({ code: 'flutter test', cwd: 'advflutter', timeoutMs: 300000 });
    assert.ok(testRun.ok, 'flutter test failed: ' + bashText(testRun));
    // The reporter wording differs by environment (local: "All tests passed!";
    // CI compact reporter: "🎉 3 tests passed." + a Passing-tests group). The
    // exit code above is the real signal; accept any green phrasing.
    assert.ok(/(All tests passed|tests passed|Passing tests)/.test(String(testRun.stdout + testRun.stderr)), 'flutter tests not green: ' + testRun.stdout + testRun.stderr);
    assert.strictEqual(confirmCalls, 0, 'flutter layer asked for confirmation');
    confirmAnswer = true;
  });

  await test('layer 36: advanced HTML document (semantics, a11y labels, CSP, inline JS) validated by a real parser + node syntax check', async () => {
    requireCmd('python3'); requireCmd('node');
    resetWorld(); confirmAnswer = false;
    await writeFilesViaTools([
      { path: 'advhtml/index.html', content: `<!DOCTYPE html>
<html lang="fa" dir="rtl">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<meta http-equiv="Content-Security-Policy" content="default-src 'self'; script-src 'self' 'unsafe-inline'">
<title>Fmodel Ledger</title>
<style>
  body { font-family: system-ui, sans-serif; margin: 2rem; }
  .grid { display: grid; gap: 1rem; grid-template-columns: repeat(auto-fit, minmax(220px, 1fr)); }
  .card { border: 1px solid #888; border-radius: 8px; padding: 1rem; }
  .error { color: #b00020; }
</style>
</head>
<body>
<header><h1>دفتر کل</h1></header>
<nav aria-label="primary"><a href="#entry">ثبت ورودی</a></nav>
<main class="grid">
  <section class="card" id="entry">
    <h2>ثبت مبلغ</h2>
    <form id="ledgerForm">
      <label for="amountInput">مبلغ (عدد صحیح)</label>
      <input id="amountInput" name="amount" inputmode="numeric" required>
      <button type="submit" id="addButton">افزودن</button>
      <p class="error" id="errorText" role="alert"></p>
    </form>
  </section>
  <article class="card">
    <h2>جمع کل</h2>
    <output id="totalText">total=0</output>
  </article>
</main>
<footer><p>Fmodel HTML layer</p></footer>
<script>
(function () {
  'use strict';
  var total = 0;
  function parseAmount(raw) {
    var value = parseInt(String(raw).trim(), 10);
    if (isNaN(value) || value < 0) { throw new Error('عدد نامعتبر'); }
    return value;
  }
  var form = document.getElementById('ledgerForm');
  var input = document.getElementById('amountInput');
  var totalOut = document.getElementById('totalText');
  var errorOut = document.getElementById('errorText');
  form.addEventListener('submit', function (event) {
    event.preventDefault();
    try {
      total += parseAmount(input.value);
      totalOut.textContent = 'total=' + total;
      errorOut.textContent = '';
    } catch (e) {
      errorOut.textContent = e.message;
    }
  });
  window.__ledger = { parseAmount: parseAmount, getTotal: function () { return total; } };
})();
</script>
</body>
</html>
` },
      { path: 'advhtml/validate.py', content: `import re
from html.parser import HTMLParser


class Collector(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.tags = []
        self.ids = []
        self.labels = []
        self.scripts = []
        self._script = None
        self.doctype = False
        self.h1 = 0

    def handle_decl(self, decl):
        if decl.strip().lower() == 'doctype html':
            self.doctype = True

    def handle_starttag(self, tag, attrs):
        values = dict(attrs)
        self.tags.append(tag)
        if 'id' in values:
            self.ids.append(values['id'])
        if tag == 'label' and 'for' in values:
            self.labels.append(values['for'])
        if tag == 'h1':
            self.h1 += 1
        if tag == 'script':
            self._script = []

    def handle_data(self, data):
        if self._script is not None:
            self._script.append(data)

    def handle_endtag(self, tag):
        if tag == 'script' and self._script is not None:
            self.scripts.append(''.join(self._script))
            self._script = None


source = open('advhtml/index.html', encoding='utf-8').read()
parser = Collector()
parser.feed(source)
assert parser.doctype, 'missing doctype'
assert parser.h1 == 1, 'h1 count=' + str(parser.h1)
for needed in ('header', 'nav', 'main', 'section', 'article', 'footer', 'form', 'label', 'input', 'button', 'output'):
    assert needed in parser.tags, 'missing <' + needed + '>'
assert len(parser.ids) == len(set(parser.ids)), 'duplicate ids'
for target in parser.labels:
    assert target in parser.ids, 'label for=' + target + ' has no matching id'
script = '\\n'.join(parser.scripts)
open('advhtml/inline.js', 'w', encoding='utf-8').write(script)
for element_id in re.findall(r"getElementById\\('([^']+)'\\)", script):
    assert element_id in parser.ids, 'script references missing id ' + element_id
print('ADVHTML_OK ids=' + str(len(parser.ids)) + ' scripts=' + str(len(parser.scripts)))
` }
    ]);
    const run = await bashViaTools({ code: 'python3 advhtml/validate.py && node --check advhtml/inline.js', timeoutMs: 60000 });
    assert.ok(run.ok, 'html validation failed: ' + bashText(run));
    assert.ok(String(run.stdout).indexOf('ADVHTML_OK ids=6 scripts=1') >= 0, 'unexpected html validation output: ' + run.stdout);
    const htmlRead = await app.execLocalTool({ tool: 'ws_read', args: { path: 'advhtml/index.html' } }, 'c-adv');
    assert.ok(htmlRead.ok && String(htmlRead.content || '').indexOf('</html>') >= 0, 'html readback mismatch: ' + (htmlRead.error || ''));
    assert.strictEqual(confirmCalls, 0, 'html layer asked for confirmation');
    confirmAnswer = true;
  });

  await test('layer 37: multi-round debug loop across openai/chatjimmy/legacy model families (write buggy -> real NameError reaches model -> fix -> rerun passes)', async () => {
    requireCmd('python3');
    const list = modelList();
    const families = [];
    for (const protocol of ['openai', 'chatjimmy', 'legacy']) {
      const idx = list.findIndex(function (m) { return m.protocol === protocol; });
      assert.ok(idx >= 0, 'no model slot for protocol ' + protocol);
      families.push(idx);
    }
    const buggy = 'total = undefined_name + 1\nprint("sum=" + str(total))\n';
    const fixed = 'total = 6 * 7\nprint("BUGFIX_OK sum=" + str(total))\n';
    for (const i of families) {
      resetWorld(); confirmAnswer = false;
      const plan = {
        protocol: list[i].protocol, native: list[i].protocol !== 'chatjimmy',
        rounds: [
          { tool: 'ws_write', args: { path: 'advbug/main.py', content: buggy } },
          { tool: 'bash', args: { code: 'python3 advbug/main.py', timeoutMs: 30000, mode: 'local' } },
          { tool: 'ws_write', args: { path: 'advbug/main.py', content: fixed } },
          { tool: 'bash', args: { code: 'python3 advbug/main.py', timeoutMs: 30000, mode: 'local' } }
        ],
        finalAnswer: (conv) => (String(conv).indexOf('NameError') >= 0 && String(conv).indexOf('BUGFIX_OK sum=42') >= 0) ? 'اصلاح شد.' : 'ناموفق'
      };
      const run = await runTurn(i, plan, 'یک برنامه پایتون بنویس و اجرا کن');
      assert.strictEqual(confirmCalls, 0, list[i].label + ': debug loop asked for confirmation');
      assert.strictEqual(run.last.content, 'اصلاح شد.', list[i].label + ': model never saw the real NameError or the fixed run output :: ' + JSON.stringify(app.diagnosticsSnapshot(160).filter(function (d) { const s = String(d.event || ''); return s.indexOf('tool-repeat') >= 0 || s.indexOf('tool-retry') >= 0 || s.indexOf('tool-loop-stopped') >= 0 || s.indexOf('tool-execution') >= 0; }).map(function (d) { return [d.event, d.tool || '', d.ok === undefined ? '' : d.ok, d.repeatCount || '', d.stateVersionAtRun === undefined ? '' : d.stateVersionAtRun, d.stateVersionNow === undefined ? '' : d.stateVersionNow].join(':'); })).slice(0, 1600));
      const stored = FS.get('advbug/main.py');
      assert.ok(stored && stored.content.indexOf('BUGFIX_OK') >= 0, list[i].label + ': fixed file not stored');
      confirmAnswer = true;
    }
  });

  await test('layer 38: adversarial programming edges (syntax/runtime errors surface, timeout, stdin+session, traversal, hard-block, program->json->xlsx chain)', async () => {
    requireCmd('python3');
    resetWorld(); confirmAnswer = false;
    await writeFilesViaTools([
      { path: 'advbad/broken.py', content: 'def broken(:\n    pass\n' },
      { path: 'advbad/div.py', content: 'print(1 / 0)\n' },
      { path: 'advio/echo.py', content: "import os\nimport sys\ndata = sys.stdin.read()\nprint('STDIN_OK len=' + str(len(data)) + ' var=' + os.environ.get('ADVVAR', '-'))\n" },
      { path: 'advio/gen.py', content: "import json\nwith open('advio/report.json', 'w', encoding='utf-8') as fh:\n    json.dump({'total': 44, 'items': ['A1', 'B2']}, fh)\nprint('GEN_OK')\n" }
    ]);
    const syntax = await bashViaTools({ code: 'python3 advbad/broken.py', timeoutMs: 30000 });
    assert.ok(!syntax.ok && bashText(syntax).indexOf('SyntaxError') >= 0, 'syntax error did not surface honestly: ' + bashText(syntax));
    const runtime = await bashViaTools({ code: 'python3 advbad/div.py', timeoutMs: 30000 });
    assert.ok(!runtime.ok && bashText(runtime).indexOf('ZeroDivisionError') >= 0, 'runtime error did not surface honestly: ' + bashText(runtime));
    const timeoutRun = await bashViaTools({ code: 'sleep 10', timeoutMs: 1200 });
    assert.ok(!timeoutRun.ok && (timeoutRun.timedOut === true || bashText(timeoutRun).indexOf('زمان اجرا') >= 0), 'timeout not enforced/reported: ' + bashText(timeoutRun));
    const session1 = await bashViaTools({ code: 'export ADVVAR=42', session: true, timeoutMs: 30000 });
    assert.ok(session1.ok, 'session seed failed: ' + bashText(session1));
    const session2 = await bashViaTools({ code: 'python3 advio/echo.py', session: true, stdin: 'hello adv', timeoutMs: 30000 });
    assert.ok(session2.ok, 'stdin+session run failed: ' + bashText(session2));
    assert.ok(String(session2.stdout).indexOf('STDIN_OK len=9 var=42') >= 0, 'stdin/session state wrong: ' + session2.stdout);
    assert.strictEqual(session2.sessionRestored, true, 'sessionRestored not reported on second run');
    const traversal = await app.execLocalTool({ tool: 'ws_write', args: { path: '../evil.py', content: 'x' } }, 'c-adv');
    assert.ok(!traversal.ok, 'path traversal write was accepted');
    const absolute = await app.execLocalTool({ tool: 'ws_write', args: { path: '/etc/evil.py', content: 'x' } }, 'c-adv');
    assert.ok(!absolute.ok, 'absolute path write was accepted');
    const hardBlock = await bashViaTools({ code: 'mkfs.ext4 /dev/sda', timeoutMs: 30000 });
    assert.ok(!hardBlock.ok, 'catastrophic command was not hard-blocked');
    const gen = await bashViaTools({ code: 'python3 advio/gen.py', timeoutMs: 30000 });
    assert.ok(gen.ok && String(gen.stdout).indexOf('GEN_OK') >= 0, 'generator program failed: ' + bashText(gen));
    const report = await app.execLocalTool({ tool: 'ws_read', args: { path: 'advio/report.json' } }, 'c-adv');
    assert.ok(report.ok, 'report.json unreadable: ' + report.error);
    assert.strictEqual(JSON.parse(String(report.content || '')).total, 44, 'report total mismatch');
    const sheet = await app.execLocalTool({ tool: 'xlsx_create', args: { path: 'advio/report.xlsx', rows: [['total', '44']] } }, 'c-adv');
    assert.ok(sheet.ok, 'cross-tool xlsx_create failed: ' + sheet.error);
    const sheetRead = await app.execLocalTool({ tool: 'xlsx_read', args: { path: 'advio/report.xlsx' } }, 'c-adv');
    assert.ok(sheetRead.ok && String(sheetRead.text).indexOf('44') >= 0, 'cross-tool xlsx_read mismatch: ' + (sheetRead.error || sheetRead.text));
    assert.strictEqual(confirmCalls, 0, 'adversarial layer asked for confirmation');
    confirmAnswer = true;
  });


  // ------------------------------------------------------ layer 39: textual-tool nudge (checkpoint 53)
  await test('layer 39: ChatJimmy prose answer to a file task is nudged once into a real aaicl-tool block', async () => {
    resetWorld();
    const list = modelList();
    const cjIndex = list.findIndex((m) => m.protocol === 'chatjimmy');
    assert.ok(cjIndex >= 0, 'chatjimmy slot exists');
    let calls = 0;
    const handlerWrap = (provider) => async (req) => {
      if (/agent-coderunner|\/debug-exec/.test(req.url)) return provider(req);
      calls++;
      if (calls === 1) return { status: 200, ok: true, text: 'برای راست‌به‌چپ کردن فایل، در نرم‌افزار ورد از منوی Layout گزینهٔ Direction را انتخاب کنید.' };
      if (calls === 2) return { status: 200, ok: true, text: '```aaicl-tool\n{"tool":"ws_write","args":{"path":"nudged.md","content":"ساخته شد با ابزار"}}\n```' };
      return { status: 200, ok: true, text: 'فایل nudged.md با ابزار ساخته شد.' };
    };
    const run = await runTurn(cjIndex, { protocol: 'chatjimmy', native: false }, 'فایل nudged.md را در فضای کاری بساز و داخلش متن بنویس', handlerWrap);
    const stored = FS.get('nudged.md');
    assert.ok(stored && stored.content.indexOf('ساخته شد با ابزار') >= 0, 'nudged ws_write never reached the workspace');
    assert.ok(run.modelRequests.length >= 3, 'expected prose -> nudge -> tool -> final model calls, got ' + run.modelRequests.length);
    assert.ok(run.modelRequests[1].body.indexOf('[یادآوری ابزار') >= 0, 'nudge reminder missing from second request');
    assert.ok(run.modelRequests[2].body.indexOf('[اجرای ابزار]') >= 0, 'tool result missing from third request');
    assert.strictEqual(run.last.content, 'فایل nudged.md با ابزار ساخته شد.');
    const nudged = app.diagnosticsSnapshot(1200).some((e) => e.event === 'textual-tool-nudge');
    assert.ok(nudged, 'textual-tool-nudge diagnostic missing');
  });

  console.log('\n' + passed + ' checks passed, ' + failed + ' failed');
  if (failed) console.log(failures.join('\n'));
})();
