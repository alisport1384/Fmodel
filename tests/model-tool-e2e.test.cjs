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
  return { ok: true, path: p, bytes };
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
      try { const p2 = normPath(p.path); const f = FS.get(p2); if (!f) return { error: 'فایل پیدا نشد.' }; const max = Number(p.maxBytes) || MAX_FILE_BYTES; return { content: f.content.slice(0, max) }; }
      catch (e) { return { error: e.message }; }
    }
    case 'fs.list': { try { return { entries: listEntries(normPath(p.path), Number(p.depth) || 2) }; } catch (e) { return { error: e.message }; } }
    case 'fs.mkdir': { const p2 = normPath(p.path); if (FS.has(p2)) return { error: 'این مسیر یک فایل است.' }; return { ok: true, path: p2 + '/.keep' }; }
    case 'fs.delete': { const p2 = normPath(p.path); if (!FS.has(p2)) return { error: 'مسیر پیدا نشد.' }; FS.delete(p2); return { ok: true, deleted: p2 }; }
    case 'fs.move': {
      const from = normPath(p.from), to = normPath(p.to);
      if (!FS.has(from)) return { error: 'مسیر مبدأ پیدا نشد.' };
      if (FS.has(to)) return { error: 'مقصد از قبل وجود دارد؛ برای جلوگیری از بازنویسی، جابه‌جایی انجام نشد.' };
      FS.set(to, FS.get(from)); FS.delete(from); return { ok: true, from: from, to: to };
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
      'pdf_read', 'pdf_create', 'pdf_append_page', 'docx_to_pdf', 'docx_set_cell', 'docx_add_paragraphs'];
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

  console.log('\n' + passed + ' checks passed, ' + failed + ' failed');
  if (failed) console.log(failures.join('\n'));
})();
