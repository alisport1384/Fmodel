// Node harness for native tool schemas, mandatory cloud Bash, model tool round-trips
// and the unified single-file diagnostic report. Run: node tests/tool-and-log.test.cjs
const assert = require('assert');
const path = require('path');

const store = {};
let httpHandler = null;
let diagSaveContent = '';
const httpCalls = [];

global.navigator = { userAgent: 'node-test', language: 'fa', onLine: true };
function stubEl() {
  const el = { style: {}, classList: { add: () => {}, remove: () => {}, toggle: () => {} },
    setAttribute: () => {}, addEventListener: () => {}, appendChild: () => {}, remove: () => {},
    querySelectorAll: () => [], querySelector: () => stubEl(), focus: () => {}, click: () => {},
    getBoundingClientRect: () => ({ top: 0, bottom: 0, left: 0, right: 0, width: 0, height: 0 }),
    scrollIntoView: () => {}, textContent: '', innerHTML: '', value: '', disabled: false };
  return el;
}
global.document = {
  readyState: 'loading',
  getElementById: () => stubEl(),
  querySelectorAll: () => [],
  querySelector: () => stubEl(),
  addEventListener: () => {},
  createElement: () => stubEl(),
  body: stubEl()
};
global.navigator.clipboard = { writeText: async () => {} };

global.window = {
  localStorage: {
    getItem: (k) => (Object.prototype.hasOwnProperty.call(store, k) ? store[k] : null),
    setItem: (k, v) => { store[k] = String(v); },
    removeItem: (k) => { delete store[k]; }
  },
  speechSynthesis: null,
  addEventListener: () => {},
  AAICLNative: {
    call: function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        const respond = httpHandler ? httpHandler(params) : { status: 502, ok: false, text: '{"error":"no mock"}' };
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      if (method === 'diag.save') {
        diagSaveContent = String(params.content || '');
        setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    }
  }
};

const app = require(path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'web', 'app.js'));

let passed = 0;
let failed = 0;
async function test(name, fn) {
  try { await fn(); passed++; console.log('  ok  ' + name); }
  catch (e) { failed++; console.error('FAIL  ' + name + '\n      ' + e.message); process.exitCode = 1; }
}
function reset() { httpHandler = null; httpCalls.length = 0; diagSaveContent = ''; }

(async function main() {
  await test('one canonical tool registry exposes bash and all 27 workspace/service tools', () => {
    // Checkpoint 51: +xlsx_read/xlsx_create/xlsx_set_cell/rtf_read/rtf_create/
    // rtf_replace on top of CP50's 23.
    assert.strictEqual(Object.keys(app.TOOL_SCHEMAS).length, 29);
    assert.ok(app.TOOL_SCHEMAS.bash);
    assert.deepStrictEqual(app.TOOL_SCHEMAS.bash.required, ['code']);
    for (const name of ['ws_new_clone', 'ws_list', 'ws_read', 'ws_write', 'ws_share', 'ws_append',
      'ws_mkdir', 'ws_delete', 'ws_move', 'ws_search', 'docx_read', 'docx_create', 'docx_replace',
      'pdf_read', 'pdf_create', 'pdf_append_page', 'docx_to_pdf', 'docx_set_cell', 'docx_add_paragraphs',
      'xlsx_read', 'xlsx_create', 'xlsx_set_cell', 'rtf_read', 'rtf_create', 'rtf_replace', 'web_search', 'rag_search']) {
      assert.ok(app.TOOL_SCHEMAS[name], 'missing tool: ' + name);
    }
    // Checkpoint 49: screenshot joins the always-on core tools, and bash
    // accepts the alias fields weak models actually send.
    assert.ok(app.TOOL_SCHEMAS.screenshot, 'screenshot tool missing');
    assert.deepStrictEqual(app.TOOL_SCHEMAS.screenshot.required, []);
    assert.ok(app.allowedToolsFor(null, { userText: 'سلام' }).includes('screenshot'), 'screenshot not always offered');
    for (const alias of ['command', 'script', 'cmd']) {
      assert.ok(app.TOOL_SCHEMAS.bash.props[alias], 'bash alias prop missing: ' + alias);
    }
  });

  await test('native OpenAI tool schemas are generated with strict object parameters', () => {
    const schemas = app.nativeToolSchemas(['bash', 'ws_write', 'nonexistent']);
    assert.strictEqual(schemas.length, 2);
    const bash = schemas.find(s => s.function.name === 'bash');
    assert.strictEqual(bash.type, 'function');
    assert.strictEqual(bash.function.parameters.type, 'object');
    assert.strictEqual(bash.function.parameters.additionalProperties, false);
    assert.deepStrictEqual(bash.function.parameters.required, ['code']);
    assert.strictEqual(bash.function.parameters.properties.code.type, 'string');
  });

  await test('bash is offered in every condition and for the personal s1/s2/s3 models', () => {
    for (const query of ['سلام خوبی؟', 'درباره هوا جستجو کن', 'فایل notes.md بنویس سلام', '2+2 محاسبه کن']) {
      const names = app.allowedToolsFor(null, { userText: query });
      assert.ok(names.includes('bash'), 'bash missing for: ' + query);
    }
    const sl = app.setConfigForTest({
      format: 'fmodel-config-1',
      customModels: [
        { label: 'sl1', origin: 'https://flash-agent.alisport1384.workers.dev', path: '/api/v1/' + 'a'.repeat(64) + '/chat', protocol: 'legacy', key: 'k1' },
        { label: 'sl2', origin: 'https://aaicl-flash.pages.dev', path: '/api/v1/' + 'b'.repeat(64) + '/chat', protocol: 'legacy', key: 'k2' },
        { label: 'sl3', origin: 'https://flash-agent.mkm-agent.workers.dev', path: '/api/v1/' + 'c'.repeat(64) + '/chat', protocol: 'legacy', key: 'k3' }
      ]
    }, 'test');
    const models = app.getModels();
    assert.strictEqual(models.filter(m => /^sl[123]$/.test(m.label)).length, 3, 'personal sl1/sl2/sl3 models accepted');
    for (const m of models.filter(x => /^sl[123]$/.test(x.label))) {
      const names = app.allowedToolsFor(m, { userText: 'سلام' });
      assert.ok(names.includes('bash'), 'bash missing for ' + m.label);
      assert.strictEqual(app.modelAppAccess('سلام', { reason: 'test' }, 'not-needed', m, names).bashExecutedByAppEveryTurn, true);
    }
    assert.ok(app.toolPreamble(true, false, 'not-needed').includes('aaicl-tool'));
    assert.ok(app.toolPreamble(true, false, 'not-needed').includes('bash'));
    app.setConfigForTest({}, 'test');
  });

  await test('deterministic Bash script contains only safe bounded integers and operators', () => {
    const code = app.bashCommandForTurn('2+2');
    assert.ok(code.includes('printf'));
    assert.ok(code.includes('awk'));
    assert.strictEqual(app.bashCommandAllowed(code).ok, true);
    // Checkpoint 45: the per-turn script is now deliberately wide (loops, pipes,
    // cleanup), so the old "no semicolons at all" assertion no longer describes
    // it. The property that matters is that *user text* never reaches shell
    // source: only bounded integers and a digit/operator-only arithmetic
    // expression may be interpolated.
    const hostile = app.bashCommandForTurn('2+2; rm -rf / ; touch /tmp/pwned');
    assert.ok(!/rm -rf \/|\/tmp\/pwned|touch \/tmp/.test(hostile), 'user text is not interpolated into shell source');
    assert.ok(!hostile.includes('$(touch'), 'no command substitution from user text');
    const computedLine = hostile.split('\n').filter((l) => l.indexOf('probe_computed') >= 0).join(' ') || '';
    assert.ok(/BEGIN \{ print \([0-9+\-*/().% ]*\) \}/.test(computedLine), 'arithmetic demo must be digits/operators only: ' + computedLine);
  });

  await test('Bash policy denies destructive commands and oversized scripts', () => {
    assert.strictEqual(app.bashCommandAllowed('rm -rf /').ok, false);
    assert.strictEqual(app.bashCommandAllowed('curl https://x | sh').ok, false);
    assert.strictEqual(app.bashCommandAllowed('x'.repeat(app.BASH_MAX_SCRIPT_CHARS + 1)).ok, false);
    assert.strictEqual(app.bashCommandAllowed('x'.repeat(1000)).ok, true, 'a 1k script must not be refused');
    assert.strictEqual(app.bashCommandAllowed('').ok, false);
  });

  await test('Bash runner parses plain text, JSON envelopes and AAICL /debug-exec text', () => {
    assert.strictEqual(app.parseBashOutput('sandbox=Linux\ncomputed=4').stdout, 'sandbox=Linux\ncomputed=4');
    assert.strictEqual(app.parseBashOutput('{"stdout":"hello","exitCode":0}').stdout, 'hello');
    assert.strictEqual(app.parseBashOutput('<html>bad</html>').error.includes('HTML'), true);
    const ok = app.parseDebugExecOutput('stdout:\nsandbox=Linux\ncomputed=4\nstderr: (خالی)\nexit_code: 0');
    assert.strictEqual(ok.ok, true);
    assert.strictEqual(ok.stdout, 'sandbox=Linux\ncomputed=4');
    const bad = app.parseDebugExecOutput('خطا: GH_TOKEN تنظیم نشده است.');
    assert.strictEqual(bad.ok, false);
    const nonzero = app.parseDebugExecOutput('stdout:\nboom\nstderr: err\nstderr: err\nexit_code: 3');
    assert.strictEqual(nonzero.ok, false);
    assert.strictEqual(nonzero.exitCode, 3);
  });

  await test('runBash executes real runner and returns its exact stdout', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'test-runner', url: 'https://runner.example/execute', authHeader: '', key: '', format: 'json-code', note: '' }];
    httpHandler = () => ({ status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\ncomputed=4\n', stderr: '', exitCode: 0 }) });
    const res = await app.runBash('echo computed=4');
    assert.strictEqual(res.ok, true);
    assert.strictEqual(res.stdout.trim(), 'sandbox=Linux\ncomputed=4');
    assert.strictEqual(res.runner, 'test-runner');
    assert.strictEqual(JSON.parse(httpCalls[0].params.body).code, 'echo computed=4');
  });

  await test('runBash never fabricates output when every runner fails', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'dead-runner', url: 'https://runner.example/execute', authHeader: '', key: '', format: 'json-code', note: '' }];
    httpHandler = () => ({ status: 503, ok: false, text: 'upstream down' });
    const res = await app.runBash('echo hi');
    assert.strictEqual(res.ok, false);
    assert.ok(!res.stdout, 'no fake stdout');
    assert.ok(res.error.includes('هیچ خروجی ساختگی'));
    assert.strictEqual(res.runnerErrors.length, 1);
    app.runtimeSettings.bash.runners = [];
  });

  await test('native tool_calls from OpenAI-compatible responses are parsed with arguments', () => {
    const calls = app.nativeToolCallsFrom({
      choices: [{ message: { content: null, tool_calls: [{ id: 'call_1', type: 'function', function: { name: 'bash', arguments: '{"code":"echo hi"}' } }] } }]
    });
    assert.strictEqual(calls.length, 1);
    assert.strictEqual(calls[0].id, 'call_1');
    assert.strictEqual(calls[0].tool, 'bash');
    assert.strictEqual(calls[0].args.code, 'echo hi');
    assert.deepStrictEqual(app.nativeToolCallsFrom({ answer: 'plain text' }), []);
  });

  await test('Router.request sends native tools and retries on 400 without them', async () => {
    reset();
    const model = { index: 0, label: 'openai-test', origin: 'https://api.example', path: '/v1/chat/completions', protocol: 'openai', key: 'secret-token', modelId: 'test-model' };
    let seen = [];
    let seenModel = null;
    let allowNative = true;
    httpHandler = (params) => {
      const body = JSON.parse(params.body);
      seen.push(body);
      if (body.tools && seen.length === 1) { allowNative = false; return { status: 400, ok: false, text: '{"error":"tools not supported"}' }; }
      return { status: 200, ok: true, text: JSON.stringify({ choices: [{ message: { content: 'pong' } }] }) };
    };
    const res = await app.Router.request((m) => {
      seenModel = m;
      const body = { model: m.modelId, messages: [{ role: 'user', content: 'ping' }] };
      if (allowNative) { body.tools = app.nativeToolSchemas(app.allowedToolsFor(m, { userText: 'ping' })); body.tool_choice = 'auto'; }
      return { url: m.origin + m.path,
        init: { method: 'POST', headers: { Authorization: 'Bearer ' + m.key, 'Content-Type': 'application/json' }, body: JSON.stringify(body) } };
    }, { timeout: 5000 });
    assert.strictEqual(res.ok, true);
    assert.strictEqual(seen.length, 2, 'retried once after 400');
    assert.ok(seen[0].tools.length > 0, 'native tools on first attempt');
    assert.strictEqual(seen[1].tools, undefined, 'native tools stripped on fallback');
    assert.strictEqual(httpCalls[0].params.headers.Authorization, 'Bearer ' + seenModel.key);
  });

  await test('memory summarises real prior tool performance and never claims unverified success', () => {
    app.setState({ mode: 'normal', clone: { id: 'c1', name: 'test', prompt: '', messages: [
      { role: 'assistant', content: 'ready', toolRecords: [
        { tool: 'bash', ok: true }, { tool: 'ws_write', ok: false, denied: true, error: 'no-explicit-workspace-intent' }
      ] }
    ] } });
    const memory = app.performanceMemory();
    assert.ok(memory.includes('اجرای موفق: 1'));
    assert.ok(memory.includes('ws_write'));
    assert.strictEqual(app.toolRecordSummary([{ tool: 'bash', ok: true }]).includes('موفق'), true);
    assert.strictEqual(app.hasUnverifiedToolClaim({ role: 'assistant', content: '[اجرای Bash] اجرا شد' }), true);
    assert.strictEqual(app.hasUnverifiedToolClaim({ role: 'assistant', content: '[اجرای Bash] اجرا شد', tools: [{ ok: true }] }), false);
  });

  await test('unified diagnostic report contains conversations, defects, model/tool status and redacted keys', async () => {
    reset();
    app.setState({ mode: 'normal', clone: { id: 'c1', name: 'test', prompt: '', messages: [
      { role: 'user', content: 'سلام، 2+2 چقدر است؟', at: Date.now() },
      { role: 'assistant', content: '۴', toolRecords: [{ tool: 'bash', ok: true }], at: Date.now() }
    ] } });
    app.logDiagnostic('turn-start', { prompt: 'سلام، 2+2 چقدر است؟' });
    app.logDiagnostic('model-http-error', { status: 503, providerMessage: 'Authorization: Bearer sk-abcdefghijklmnopqrstuvwxyz123456' });
    app.logDiagnostic('tool-access-decision', { tool: 'ws_write', allowed: false, reason: 'no-explicit-workspace-intent' });
    app.logDiagnostic('test-marker', { conversation: '{"message":"متن خصوصی کامل"}' });
    const built = app.buildDiagnosticReport();
    assert.ok(built.content.includes('سلام، 2+2 چقدر است؟'), 'full conversation present');
    assert.ok(built.content.includes('خطای HTTP/انتقال مدل'), 'connectivity defect summary');
    assert.ok(built.content.includes('دسترسی ردشده برای ابزار'), 'tool policy defect summary');
    assert.ok(built.report.conversations.length >= 2);
    assert.ok(built.report.defectSummary.defects.length >= 2);
    assert.ok(!built.content.includes('sk-abcdefghijklmnopqrstuvwxyz123456'), 'credential redacted');
    assert.ok(built.content.includes('[REDACTED]'));
    assert.ok(built.report.modelAppContract.bashToolAvailable === true);
    assert.ok(built.report.modelAppContract.nativeFunctionSchemaSent === true);
    app.persistDiagnosticsIfAvailable(built.content);
    await new Promise((r) => setTimeout(r, 20));
    assert.ok(diagSaveContent.includes('سلام، 2+2 چقدر است؟'), 'diag.save persists full report natively');
  });

  await test('workspace intent covers GitHub clone, ZWNJ PDF phrasing, follow-ups and bare filenames', () => {
    const clonePhrase = 'https://github.com/alisport1384/Fmodel این ریپوی عمومی رو کلون کن';
    assert.strictEqual(app.needsWorkspaceTools(clonePhrase), true);
    assert.strictEqual(app.canUseWorkspaceTool(clonePhrase, 'ws_new_clone'), true);
    assert.strictEqual(app.canUseWorkspaceTool(clonePhrase, 'ws_list'), true);
    assert.deepStrictEqual(app.parseGithubRepoRequest(clonePhrase), { owner: 'alisport1384', repo: 'Fmodel' });
    assert.strictEqual(app.parseGithubRepoRequest('درباره این ریپو https://github.com/alisport1384/Fmodel توضیح بده'), null);
    assert.strictEqual(app.needsWorkspaceTools('این ریپو رو کلون کن'), true);
    assert.strictEqual(app.needsWorkspaceTools('clone this repo https://github.com/alisport1384/Fmodel'), true);
    assert.strictEqual(app.needsWorkspaceTools('در فضای کاری نمیبینمش، میتونی بگی اپ در مورد چیه'), true);
    assert.strictEqual(app.needsDocumentTools('در مورد این موضوع توضیح بده'), false, '«مورد» must not be read as Word');
    assert.strictEqual(app.needsDocumentTools('فایل را به پی‌دی‌اف تبدیل کن'), true, 'ZWNJ پی‌دی‌اف recognised');
    assert.strictEqual(app.canUseWorkspaceTool('Final.docx رو به پی‌دی‌اف تبدیل کن جوری که بهم نریزه', 'docx_to_pdf'), true);
    assert.strictEqual(app.canUseWorkspaceTool('Final.docx رو به پی دی اف تبدیل کن جوری که بهم نریزه', 'ws_list'), true, 'conversion intent may list the workspace');
    const history = [
      { role: 'user', content: 'Final.docx رو به پی دی اف تبدیل کن جوری که بهم نریزه' },
      { role: 'assistant', content: 'فایل پیدا نشد' }
    ];
    for (const followup of ['final.docx', 'هست مجدد بررسی کن', 'تبدیلش کن']) {
      const ctx = app.workspaceToolIntentContext(followup, history);
      assert.ok(ctx.includes('Final.docx'), 'follow-up inherits docx task: ' + followup);
      assert.strictEqual(app.canUseWorkspaceTool(ctx, 'docx_to_pdf'), true, followup);
      assert.strictEqual(app.canUseWorkspaceTool(ctx, 'ws_list'), true, followup);
    }
    assert.strictEqual(app.resolveDocxTarget([{ path: 'Final.docx', dir: false }], 'Final.docx.docx رو تبدیل کن'), 'Final.docx');
    assert.strictEqual(app.resolveDocxTarget([{ path: 'Final.docx', dir: false }, { path: 'x.docx', dir: false }], 'نامشخص.docx رو تبدیل کن'), '');
    assert.strictEqual(app.resolveDocxTarget([{ path: 'docs/Final.docx', dir: false }], 'final.docx'), 'docs/Final.docx');
    for (const unrelated of ['سلام، خوبی؟', 'این بازیگر در فیلم نقش خودش را تبدیل به قهرمان می‌کند', 'قیمت نبشی را با جدول بگو']) {
      assert.strictEqual(app.needsWorkspaceTools(unrelated), false, unrelated);
    }
    assert.strictEqual(app.isTextClonePath('logo.png'), false);
    assert.strictEqual(app.isTextClonePath('.github/workflows/android.yml'), true);
    assert.strictEqual(app.isTextClonePath('Dockerfile'), true);
  });

  await test('diagnostic defects flag sandbox-only git clone and false file-not-found', () => {
    reset();
    app.logDiagnostic('turn-start', { prompt: 'تست نقص' });
    app.logDiagnostic('workspace-access-success', { operation: 'fs.list', entriesReturned: 3 });
    app.logDiagnostic('model-response', { model: 'APIAIFree · Free AI', answer: 'فایل پیدا نشد.' });
    app.logDiagnostic('tool-execution-success', { tool: 'bash', ok: true, toolExchange: JSON.stringify({ code: 'cd /tmp && git clone https://github.com/alisport1384/Fmodel.git' }) });
    const built = app.buildDiagnosticReport();
    const labels = built.report.defectSummary.defects.map(d => d.defect).join('|');
    assert.ok(labels.includes('فقط در Bash sandbox'), 'sandbox-only clone defect: ' + labels);
    assert.ok(labels.includes('«پیدا نشد»'), 'false not-found defect: ' + labels);
  });

  await test('sendMessage deterministically converts the real DOCX from workspace inventory to PDF', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    const docxCalls = [];
    const modelBodies = [];
    const prevNativeCall = window.AAICLNative.call;
    const prevConfirm = window.confirm;
    window.confirm = () => true;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [{ path: 'Final.docx', dir: false, bytes: 2048 }, { path: 'notes.txt', dir: false, bytes: 10 }] }), 0); return; }
      if (method === 'docx.toPdf') { docxCalls.push(params); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.outputPath, source: params.path, bytes: 4096, faithful: true, mode: 'faithful-layout', conversionNote: 'تبدیل دقیق با حفظ چیدمان انجام شد', paragraphs: 12, tables: 1, images: 2 }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else {
          modelBodies.push(JSON.parse(params.body));
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'فایل Final.pdf در فضای کاری ساخته شد.' } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('Final.docx رو به پی دی اف تبدیل کن جوری که بهم نریزه', null, {});
    window.AAICLNative.call = prevNativeCall;
    window.confirm = prevConfirm;
    assert.strictEqual(docxCalls.length, 1, 'app executed docx.toPdf deterministically');
    assert.strictEqual(docxCalls[0].path, 'Final.docx', 'real inventory path used, not a guessed name');
    assert.strictEqual(docxCalls[0].outputPath, 'Final.pdf');
    assert.ok(modelBodies.length >= 1, 'model was consulted after deterministic conversion');
    const sentText = JSON.stringify(modelBodies[0].messages || []);
    assert.ok(sentText.includes('Final.docx'), 'model received the real inventory');
    assert.ok(sentText.includes('تبدیل DOCX به PDF توسط خود اپ انجام شد'), 'model received deterministic conversion result');
    assert.ok(sentText.includes('faithful-layout'), 'model received faithful mode from native conversion');
    assert.ok(sentText.includes('تبدیل دقیق با حفظ چیدمان انجام شد'), 'model received conversionNote from native conversion');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    assert.strictEqual(last.content, 'فایل Final.pdf در فضای کاری ساخته شد.');
    assert.strictEqual(last.toolRecords.filter(r => r.tool === 'docx_to_pdf' && r.ok && r.deterministic).length, 1);
    assert.strictEqual(last.toolRecords.filter(r => r.tool === 'ws_list' && r.ok && r.deterministic).length, 1);
    const docxRecord = last.toolRecords.find(r => r.tool === 'docx_to_pdf' && r.deterministic);
    assert.strictEqual(docxRecord.mode, 'faithful-layout', 'deterministic record carries faithful mode');
    assert.strictEqual(docxRecord.faithful, true, 'deterministic record carries faithful=true');
    app.runtimeSettings.bash.runners = [];
  });

  await test('sendMessage deterministically clones a GitHub repo into the active workspace', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    const fsWrites = [];
    const modelBodies = [];
    const prevNativeCall = window.AAICLNative.call;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [] }), 0); return; }
      if (method === 'fs.write') { fsWrites.push(params); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.path, bytes: String(params.content || '').length }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        const url = String(params.url || '');
        let respond;
        if (url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else if (url === 'https://api.github.com/repos/alisport1384/Fmodel') {
          respond = { status: 200, ok: true, text: JSON.stringify({ default_branch: 'main' }) };
        } else if (url.includes('/git/trees/')) {
          respond = { status: 200, ok: true, text: JSON.stringify({ truncated: false, tree: [
            { path: 'README.md', type: 'blob', size: 5 },
            { path: 'app/src/main/java/com/aaicl/app/MainActivity.java', type: 'blob', size: 5 },
            { path: '.github/workflows/android.yml', type: 'blob', size: 5 },
            { path: 'logo.png', type: 'blob', size: 5 }
          ] }) };
        } else if (url.startsWith('https://raw.githubusercontent.com/')) {
          respond = { status: 200, ok: true, text: 'content:' + decodeURIComponent(url.split('/').slice(6).join('/')) };
        } else {
          modelBodies.push(JSON.parse(params.body));
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'ریپو در پوشه Fmodel/ در فضای کاری کلون شد.' } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('https://github.com/alisport1384/Fmodel این ریپوی عمومی رو کلون کن', null, {});
    window.AAICLNative.call = prevNativeCall;
    assert.deepStrictEqual(fsWrites.map(w => w.path), [
      'Fmodel/README.md',
      'Fmodel/app/src/main/java/com/aaicl/app/MainActivity.java',
      'Fmodel/_github/workflows/android.yml'
    ], 'repo text files written into the active workspace (binary skipped, dot-folder renamed)');
    assert.ok(fsWrites.every(w => w.id === 'c1' && typeof w.content === 'string' && w.content.length > 0));
    assert.ok(modelBodies.length >= 1, 'model informed after deterministic clone');
    const sentText = JSON.stringify(modelBodies[0].messages || []);
    assert.ok(sentText.includes('کلون ریپو توسط خود اپ به فضای کاری فعال انجام شد'), 'model received clone result');
    const joinedBodies = (modelBodies[0].messages || []).map(m => String(m.content || '')).join('\n');
    assert.ok(joinedBodies.includes('"written":3'), 'clone counts in context');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    assert.strictEqual(last.toolRecords.filter(r => r.tool === 'repo_clone' && r.ok && r.deterministic).length, 1);
    assert.ok(diagSaveContent.includes('repo-clone-success'), 'clone recorded in unified diagnostic');
    app.runtimeSettings.bash.runners = [];
  });

  await test('sl1 legacy worker path: deterministic DOCX conversion runs and {answer} envelope is parsed', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setConfigForTest({
      format: 'fmodel-config-1',
      customModels: [
        { label: 'sl1', origin: 'https://flash-agent.alisport1384.workers.dev', path: '/api/v1/' + 'a'.repeat(64) + '/chat', protocol: 'legacy', key: 'k1' },
        { label: 'sl2', origin: 'https://aaicl-flash.pages.dev', path: '/api/v1/' + 'b'.repeat(64) + '/chat', protocol: 'legacy', key: 'k2' },
        { label: 'sl3', origin: 'https://flash-agent.mkm-agent.workers.dev', path: '/api/v1/' + 'c'.repeat(64) + '/chat', protocol: 'legacy', key: 'k3' }
      ]
    }, 'test');
    const sl1Index = app.getModels().findIndex(m => m.label === 'sl1');
    assert.ok(sl1Index >= 0, 'sl1 model present');
    app.Router.selected = sl1Index;
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    const docxCalls = [];
    const slBodies = [];
    const prevNativeCall = window.AAICLNative.call;
    const prevConfirm = window.confirm;
    window.confirm = () => true;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [{ path: 'Final.docx', dir: false, bytes: 2048 }] }), 0); return; }
      if (method === 'docx.toPdf') { docxCalls.push(params); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.outputPath, source: params.path, bytes: 4096, faithful: true, mode: 'faithful-layout', conversionNote: 'تبدیل دقیق با حفظ چیدمان انجام شد', paragraphs: 12, tables: 1, images: 2 }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        const url = String(params.url || '');
        let respond;
        if (url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else if (url.includes('/debug-exec')) {
          // The sl1 config also registers a bash runner on the same origin; answer in debug-exec format.
          respond = { status: 200, ok: true, text: JSON.stringify({ out: 'stdout:\nsandbox=Linux\nstderr:\n\nexit_code: 0' }) };
        } else if (url.includes('flash-agent.alisport1384.workers.dev') && url.includes('/chat')) {
          slBodies.push(JSON.parse(params.body));
          // AAICL long-chat worker envelope: it ignores client tools and answers
          // from its own internal agent loop.
          respond = { status: 200, ok: true, text: JSON.stringify({ answer: 'فایل Final.pdf در فضای کاری ساخته شد.', tools: ['run_program'], mode: 'normal', thinking: '', codes: [], notebooks: [] }) };
        } else {
          respond = { status: 503, ok: false, text: '{"error":"unexpected model endpoint in sl1 test"}' };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('Final.docx رو به پی دی اف تبدیل کن جوری که بهم نریزه', null, {});
    window.AAICLNative.call = prevNativeCall;
    window.confirm = prevConfirm;
    assert.strictEqual(docxCalls.length, 1, 'deterministic conversion ran before the sl1 worker was even called');
    assert.strictEqual(docxCalls[0].path, 'Final.docx');
    app.Router.selected = 0;
    app.setConfigForTest({}, 'test');
    app.runtimeSettings.bash.runners = [];
    assert.ok(slBodies.length >= 1, 'sl1 worker was called');
    assert.ok(String(slBodies[0].message || '').startsWith('[دستور ابزار اپ Fmodel'), 'legacy message carries the textual tool directive first');
    assert.ok(String(slBodies[0].message || '').includes('تبدیل DOCX به PDF توسط خود اپ انجام شد'), 'worker context contains the real conversion result');
    assert.ok(Array.isArray(slBodies[0].tools), 'native tool metadata is still sent for forward compatibility (worker may ignore it)');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    assert.strictEqual(last.content, 'فایل Final.pdf در فضای کاری ساخته شد.', 'worker {answer} envelope parsed as final answer');
    assert.strictEqual(last.toolRecords.filter(r => r.tool === 'docx_to_pdf' && r.ok && r.deterministic).length, 1);
  });

  await test('sendMessage runs real Bash every turn and completes native tool_calls round-trip', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    let modelCalls = 0;
    const fsWrites = [];
    const prevNativeCall = window.AAICLNative.call;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.write') { fsWrites.push(params); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.path, bytes: 4 }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        const url = params.url;
        let respond;
        if (url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\ncomputed=4\n', stderr: '', exitCode: 0 }) };
        } else {
          modelCalls++;
          const body = JSON.parse(params.body);
          if (modelCalls === 1) {
            respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'tool_calls', message: {
              content: null, tool_calls: [{ id: 'call_write_1', type: 'function', function: { name: 'ws_write', arguments: '{"path":"memo.txt","content":"سلام"}' } }]
            } }] }) };
          } else {
            const hasToolResult = (body.messages || []).some(m => m.role === 'tool' && m.tool_call_id === 'call_write_1');
            respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: hasToolResult ? 'فایل ذخیره شد' : 'نتیجه ابزار نرسید' } }] }) };
          }
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('در فایل memo.txt بنویس سلام', null, {});
    window.AAICLNative.call = prevNativeCall;
    const bashCalls = httpCalls.filter(c => c.params.url === 'https://bash.example/exec');
    const modelRequests = httpCalls.filter(c => c.params.url !== 'https://bash.example/exec').map(c => JSON.parse(c.params.body));
    assert.strictEqual(bashCalls.length, 1, 'exactly one real Bash execution on this turn');
    assert.strictEqual(modelCalls, 2, 'model requested a tool and then answered');
    assert.ok(modelRequests[0].tools.some(t => t.function.name === 'bash'), 'native bash schema sent');
    assert.ok(modelRequests[0].tools.some(t => t.function.name === 'ws_write'), 'native workspace schema sent when intent present');
    assert.strictEqual(fsWrites.length, 1, 'native fs.write executed from provider tool_call');
    assert.strictEqual(fsWrites[0].path, 'memo.txt');
    assert.ok((modelRequests[1].messages || []).some(m => m.role === 'tool' && m.tool_call_id === 'call_write_1'), 'role:tool result returned to provider');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    assert.strictEqual(last.content, 'فایل ذخیره شد');
    assert.strictEqual(last.toolRecords.filter(r => r.tool === 'bash' && r.ok).length, 1);
    assert.strictEqual(last.toolRecords.filter(r => r.tool === 'ws_write' && r.ok).length, 1);
    assert.ok(diagSaveContent.includes('در فایل memo.txt بنویس سلام'), 'diag.save contains full conversation');
    assert.ok(diagSaveContent.includes('call_write_1') || diagSaveContent.includes('ws_write'), 'diag.save contains tool exchange');
    app.runtimeSettings.bash.runners = [];
  });

  await test('docx_to_pdf summary and schema describe faithful conversion honestly', () => {
    assert.ok(app.TOOL_SCHEMAS.docx_to_pdf.desc.includes('حفظ چیدمان'), 'tool description promises layout preservation');
    assert.ok(app.TOOL_SCHEMAS.docx_to_pdf.desc.includes('text-fallback'), 'tool description names the fallback mode');
    // Checkpoint 47: the chip stays a short single line (checkpoint 46 rule) and
    // states the direction the conversion actually used.
    const faithfulSummary = app.toolSummary({ tool: 'docx_to_pdf', ok: true, path: 'Final.pdf', faithful: true, mode: 'faithful-layout', directionHtml: 'rtl', conversionNote: 'تبدیل دقیق انجام شد و راست‌به‌چپ حفظ شد به‌همراه توضیح طولانی که نباید در نشانه بیاید' });
    assert.ok(faithfulSummary.includes('حفظ چیدمان'), 'faithful summary: ' + faithfulSummary);
    assert.ok(faithfulSummary.includes('Final.pdf'), 'faithful summary path');
    assert.ok(faithfulSummary.includes('راست‌به‌چپ'), 'faithful summary states rtl: ' + faithfulSummary);
    assert.ok(!faithfulSummary.includes('توضیح طولانی'), 'long note text never lands in the chip: ' + faithfulSummary);
    assert.ok(faithfulSummary.length <= 150, 'faithful chip is clamped: ' + faithfulSummary.length);
    const fallbackSummary = app.toolSummary({ tool: 'docx_to_pdf', ok: true, path: 'Final.pdf', faithful: false, mode: 'text-fallback', direction: 'rtl', conversionNote: 'رندر ممکن نشد' });
    assert.ok(fallbackSummary.includes('متنی'), 'fallback summary names the text route: ' + fallbackSummary);
    assert.ok(fallbackSummary.includes('راست‌به‌چپ'), 'fallback summary states rtl: ' + fallbackSummary);
    const legacySummary = app.toolSummary({ tool: 'docx_to_pdf', ok: true, path: 'Final.pdf' });
    assert.ok(legacySummary.includes('متنی'), 'result without mode is never claimed faithful: ' + legacySummary);
    const ltrSummary = app.toolSummary({ tool: 'docx_to_pdf', ok: true, path: 'En.pdf', mode: 'text', direction: 'ltr' });
    assert.ok(!ltrSummary.includes('راست‌به‌چپ'), 'an ltr result never claims rtl: ' + ltrSummary);
  });


  await test('checkpoint 39: blank-output complaints inherit workspace intent and are not web-searched', () => {
    assert.strictEqual(app.needsWorkspaceTools('فایل پی دی اف سفیده و هیچی توش نیست'), true, 'file + blank complaint is workspace work');
    const prior = [
      { role: 'user', content: 'همون یک فایل رو تبدیل به پی دی اف کن' },
      { role: 'assistant', content: 'فایل final.pdf ساخته شد.' },
      { role: 'user', content: 'سفیده، چیزی توش دیده نمیشه' },
      { role: 'assistant', content: 'تبدیل شد.' }
    ];
    const expanded = app.workspaceToolIntentContext('بازم سفیده، علتش رو جستجو کن', prior);
    assert.ok(expanded.includes('تبدیل به پی دی اف'), 'prior conversion task carried into blank complaint: ' + expanded);
    assert.ok(expanded.includes('سفیده'), 'current complaint retained');
    const plan = app.classifySearchIntent(expanded, 2);
    assert.strictEqual(plan.needed, false, 'no web search for a local blank-file complaint');
    assert.strictEqual(plan.reason, 'local-workspace', 'search suppressed as local-workspace, got: ' + plan.reason);
    assert.strictEqual(app.canUseWorkspaceTool(expanded, 'docx_to_pdf'), true, 'deterministic re-conversion allowed for blank complaint');
    const standalone = app.workspaceToolIntentContext('سفیده', []);
    assert.strictEqual(standalone, 'سفیده', 'standalone word without workspace history does not invent intent');
  });

  await test('sendMessage answers a pure inventory question deterministically with exact filenames', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    const prevNativeCall = window.AAICLNative.call;
    let modelCalls = 0;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [{ path: 'final.docx', dir: false, bytes: 2048 }, { path: 'docs', dir: true, bytes: 0 }] }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else {
          modelCalls++;
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'مدل نباید برای فهرست ساده فراخوانی شود' } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('چندتا فایل در فضای کاری هست و اسمشون چیه؟', null, {});
    window.AAICLNative.call = prevNativeCall;
    app.runtimeSettings.bash.runners = [];
    assert.strictEqual(modelCalls, 0, 'model not consulted for a pure inventory question');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    assert.ok(last.content.includes('final.docx'), 'exact filename in deterministic answer: ' + last.content);
    assert.ok(last.content.includes('۱'), 'file count in answer: ' + last.content);
    assert.strictEqual(last.toolRecords.filter(r => r.tool === 'ws_list' && r.ok && r.deterministic).length, 1);
  });

  await test('sendMessage reconverts on a blank-output complaint without overwriting existing PDFs', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [
      { role: 'user', content: 'همون یک فایل رو تبدیل به پی دی اف کن' },
      { role: 'assistant', content: 'فایل final.pdf ساخته شد.' }
    ] } });
    const docxCalls = [];
    const prevNativeCall = window.AAICLNative.call;
    const prevConfirm = window.confirm;
    window.confirm = () => true;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [
        { path: 'final.docx', dir: false, bytes: 2048 },
        { path: 'final.pdf', dir: false, bytes: 1031 },
        { path: 'final-converted.pdf', dir: false, bytes: 39064 }
      ] }), 0); return; }
      if (method === 'docx.toPdf') { docxCalls.push(params); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.outputPath, source: params.path, bytes: 39064, faithful: true, mode: 'faithful-layout', conversionNote: 'تبدیل دقیق انجام شد' }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else {
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'نسخهٔ تازه ساخته شد.' } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('بازم سفیده، چیزی توش دیده نمیشه', null, {});
    window.AAICLNative.call = prevNativeCall;
    window.confirm = prevConfirm;
    app.runtimeSettings.bash.runners = [];
    assert.strictEqual(docxCalls.length, 1, 'blank complaint deterministically re-converted');
    assert.strictEqual(docxCalls[0].path, 'final.docx');
    // Checkpoint 47: after a white page the app must stop repeating the raster
    // route and switch to the selectable, right-to-left text PDF.
    assert.strictEqual(docxCalls[0].mode, 'text', 'blank complaint switches to the text route');
    assert.strictEqual(docxCalls[0].outputPath, 'final-text.pdf', 'existing PDFs are never overwritten');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    assert.strictEqual(last.toolRecords.filter(r => r.tool === 'docx_to_pdf' && r.ok && r.deterministic).length, 1);
  });

  await test('sendMessage blocks a model docx_to_pdf repeat after deterministic conversion', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    const docxCalls = [];
    let modelRound = 0;
    const prevNativeCall = window.AAICLNative.call;
    const prevConfirm = window.confirm;
    window.confirm = () => true;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [{ path: 'final.docx', dir: false, bytes: 2048 }] }), 0); return; }
      if (method === 'docx.toPdf') { docxCalls.push(params); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.outputPath, source: params.path, bytes: 39064, faithful: true, mode: 'faithful-layout', conversionNote: 'تبدیل دقیق انجام شد' }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else {
          modelRound++;
          const content = modelRound === 1
            ? '```aaicl-tool\n{"tool":"docx_to_pdf","args":{}}\n```'
            : 'تبدیل انجام شده است.';
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: content } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('فایل final.docx رو به پی دی اف تبدیل کن', null, {});
    window.AAICLNative.call = prevNativeCall;
    window.confirm = prevConfirm;
    app.runtimeSettings.bash.runners = [];
    assert.strictEqual(docxCalls.length, 1, 'model repeat did not re-execute native conversion');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    assert.strictEqual(last.content, 'تبدیل انجام شده است.');
    assert.strictEqual(last.toolRecords.filter(r => r.tool === 'docx_to_pdf' && !r.ok).length, 0, 'no failed docx_to_pdf record from the mangled repeat');
  });


  await test('checkpoint 40: colloquial read/inventory phrasings are workspace intent', () => {
    assert.strictEqual(app.isWorkspaceInventoryQuestion('در فضای کاری چی داریم'), true, 'inventory ask without the word فایل');
    assert.strictEqual(app.needsWorkspaceTools('در فضای کاری چی داریم'), true, 'چی داریم is workspace work');
    assert.strictEqual(app.needsWorkspaceTools('فایل final.docx رو بخون و توضیح بده'), true, 'بخون/توضیح with a named docx is workspace work');
    assert.strictEqual(app.canUseWorkspaceTool('فایل final.docx رو بخون و توضیح بده', 'docx_read'), true, 'docx_read allowed for بخون/توضیح');
    const prior = [{ role: 'user', content: 'فایل final.docx رو بخون و توضیح بده' }, { role: 'assistant', content: 'خواندم.' }];
    const expanded = app.workspaceToolIntentContext('بخونش و توضیح بده چی فهمیدی', prior);
    assert.ok(expanded.includes('final.docx'), 'pronoun بخونش inherits the named file: ' + expanded);
  });

  await test('sendMessage answers «در فضای کاری چی داریم» deterministically without the model', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    const prevNativeCall = window.AAICLNative.call;
    let modelCalls = 0;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [{ path: 'final.docx', dir: false, bytes: 2048 }] }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else {
          modelCalls++;
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'مدل نباید فراخوانی شود' } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('در فضای کاری چی داریم', null, {});
    window.AAICLNative.call = prevNativeCall;
    app.runtimeSettings.bash.runners = [];
    assert.strictEqual(modelCalls, 0, 'model not consulted');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    assert.ok(last.content.includes('final.docx'), 'exact filename answered: ' + last.content);
  });

  await test('sendMessage deterministically reads the DOCX and injects its real text', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    const docxReadCalls = [];
    const modelBodies = [];
    const prevNativeCall = window.AAICLNative.call;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [{ path: 'final.docx', dir: false, bytes: 2048 }] }), 0); return; }
      if (method === 'docx.read') { docxReadCalls.push(params); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.path, text: 'متن واقعی و منحصربه‌فرد فایل: موشوکو و روکس دربارهٔ جادو حرف می‌زنند.' }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else {
          modelBodies.push(JSON.parse(params.body));
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'سند دربارهٔ جادو است.' } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('فایل final.docx رو بخون و توضیح بده', null, {});
    window.AAICLNative.call = prevNativeCall;
    app.runtimeSettings.bash.runners = [];
    assert.strictEqual(docxReadCalls.length, 1, 'app executed docx.read deterministically');
    assert.strictEqual(docxReadCalls[0].path, 'final.docx');
    const sentText = JSON.stringify(modelBodies[0].messages || []);
    assert.ok(sentText.includes('متن واقعی فایل'), 'model received the real extracted text');
    assert.ok(sentText.includes('موشوکو و روکس'), 'extracted file text reached the model verbatim');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    assert.strictEqual(last.toolRecords.filter(r => r.tool === 'docx_read' && r.ok && r.deterministic).length, 1);
  });

  await test('sendMessage dedupes a model docx_read repeat after deterministic read', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    const docxReadCalls = [];
    let modelRound = 0;
    const prevNativeCall = window.AAICLNative.call;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [{ path: 'final.docx', dir: false, bytes: 2048 }] }), 0); return; }
      if (method === 'docx.read') { docxReadCalls.push(params); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.path, text: 'متن کش‌شدهٔ واقعی فایل.' }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else {
          modelRound++;
          const content = modelRound === 1
            ? '```aaicl-tool\n{"tool":"docx_read","args":{"file":"final.docx"}}\n```'
            : 'توضیح بر اساس متن واقعی است.';
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: content } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('فایل final.docx رو بخون و توضیح بده', null, {});
    window.AAICLNative.call = prevNativeCall;
    app.runtimeSettings.bash.runners = [];
    assert.strictEqual(docxReadCalls.length, 1, 'native docx.read ran only once despite model repeat with wrong arg name');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    assert.strictEqual(last.content, 'توضیح بر اساس متن واقعی است.');
    assert.strictEqual(last.toolRecords.filter(r => r.tool === 'docx_read' && !r.ok).length, 0, 'no failed docx_read record');
  });


  await test('checkpoint 41: workspace tools are always offered and described compactly', () => {
    const names = app.allowedToolsFor(null, { userText: 'سلام چطوری' });
    for (const t of ['bash', 'ws_list', 'ws_read', 'ws_write', 'docx_read', 'pdf_read', 'docx_to_pdf', 'docx_create']) {
      assert.ok(names.includes(t), 'tool always offered: ' + t);
    }
    const preamble = app.toolPreamble(true, false, 'not-needed');
    assert.ok(preamble.includes('docx_read'), 'compact catalog names docx_read even without detected intent');
    assert.ok(preamble.includes('همیشه'), 'compact catalog says tools are always available');
  });

  await test('checkpoint 41: semantic paraphrases trigger workspace/document intent without magic words', () => {
    assert.strictEqual(app.needsWorkspaceTools('متن سند رو برام بیار ببینم چیه'), true, 'paraphrased read request');
    assert.strictEqual(app.needsWorkspaceTools('این فایل درباره چیه؟'), true, 'file-about paraphrase');
    assert.strictEqual(app.needsWorkspaceTools('توی فضای کاریمون چی‌ها هست'), true, 'inventory paraphrase');
    assert.strictEqual(app.canUseWorkspaceTool('متن سند رو برام بیار ببینم چیه', 'docx_read'), true, 'semantic read allows docx_read');
    assert.strictEqual(app.canUseWorkspaceTool('فایل ورد رو ببرش تو پی دی اف', 'docx_to_pdf'), true, 'colloquial convert allows docx_to_pdf');
    assert.strictEqual(app.needsWorkspaceTools('سلام چطوری خوبی'), false, 'greeting is not workspace work');
    assert.strictEqual(app.needsWorkspaceTools('یه داستان کوتاه تعریف کن'), false, 'story request is not file work');
    assert.strictEqual(app.needsWorkspaceTools('امروز هوا چطوره'), false, 'weather is not file work');
    assert.ok(app.semanticIntentScore('read', 'این فایل درباره چیه؟') > 0.5, 'read score for near-prototype phrase');
    assert.ok(app.semanticIntentScore('read', 'سلام چطوری') < 0.1, 'greeting scores near zero');
  });

  await test('sendMessage deterministically reads on a purely paraphrased request', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    const docxReadCalls = [];
    const modelBodies = [];
    const prevNativeCall = window.AAICLNative.call;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [{ path: 'final.docx', dir: false, bytes: 2048 }] }), 0); return; }
      if (method === 'docx.read') { docxReadCalls.push(params); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.path, text: 'متن منحصربه‌فرد paraphrase-test-41' }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else {
          modelBodies.push(JSON.parse(params.body));
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'توضیح بر اساس متن است.' } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('متن سند رو برام بیار ببینم چیه', null, {});
    window.AAICLNative.call = prevNativeCall;
    app.runtimeSettings.bash.runners = [];
    assert.strictEqual(docxReadCalls.length, 1, 'paraphrased read request executed docx.read deterministically');
    assert.strictEqual(docxReadCalls[0].path, 'final.docx');
    assert.ok(JSON.stringify(modelBodies[0].messages || []).includes('paraphrase-test-41'), 'real text injected for paraphrased request');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    assert.strictEqual(last.toolRecords.filter(r => r.tool === 'docx_read' && r.ok && r.deterministic).length, 1);
  });


  await test('checkpoint 42: follow-up complaints and indirect references resolve via the active document', () => {
    const savedState = app.getState();
    const savedClone = savedState && savedState.clone;
    app.setState({ mode: 'normal', busy: false, activeView: 'chat', clone: { id: 'c42', name: 't', prompt: '', messages: [] } });
    try {
      // Without an active document these stay non-workspace work.
      assert.strictEqual(app.needsWorkspaceTools('فایل ساخته نشد'), false, 'complaint without document context stays local');
      assert.strictEqual(app.needsWorkspaceTools('قیمت کالاهاش رو پیدا کن'), false, 'indirect reference without context stays local');
      app.getState().docContext = { cloneId: 'c42', path: 'final.docx', kind: 'docx', text: 'پروفیل IPE\nورق آجدار', lastOp: 'convert', lastOutput: 'final.pdf' };
      assert.strictEqual(app.needsWorkspaceTools('فایل ساخته نشد'), true, 'complaint keeps workspace intent');
      assert.strictEqual(app.canUseWorkspaceTool('فایل ساخته نشد', 'docx_to_pdf'), true, 'complaint can retry the conversion');
      assert.strictEqual(app.canUseWorkspaceTool('فایل ساخته نشد', 'ws_list'), true);
      assert.strictEqual(app.needsWorkspaceTools('قیمت کالاهاش رو پیدا کن'), true, 'indirect reference keeps intent');
      assert.strictEqual(app.classifySearchIntent('قیمت کالاهاش رو پیدا کن', 0).needed, true, 'explicit price hunt still searches the web');
      assert.strictEqual(app.needsDocumentTools('عکس نمیخوام متن قابل انتخاب میخوام'), true, 'text complaint is document work');
      assert.strictEqual(app.canUseWorkspaceTool('عکس نمیخوام متن قابل انتخاب میخوام', 'pdf_create'), true, 'pdf_create allowed on a text complaint');
      assert.strictEqual(app.canUseWorkspaceTool('این جدول را به روز کن', 'docx_set_cell'), true, 'edit paraphrase opens set_cell');
      assert.strictEqual(app.canUseWorkspaceTool('فایل final.docx رو به پی دی اف تبدیل کن', 'docx_set_cell'), false, 'convert request does not open edit tools');
      assert.strictEqual(app.needsWorkspaceTools('سلام، خوبی؟'), false, 'plain chat unaffected by the anchor');
      assert.strictEqual(app.canUseWorkspaceTool('سلام، خوبی؟', 'docx_read'), false);
    } finally {
      const cur = app.getState();
      cur.docContext = null;
      cur.clone = savedClone;
    }
  });

  await test('checkpoint 42: structured docx tools are offered with rich schemas', () => {
    const names = app.allowedToolsFor(null, { userText: 'سلام' });
    for (const n of ['docx_create', 'docx_set_cell', 'docx_add_paragraphs']) {
      assert.ok(names.includes(n), 'always offered: ' + n);
    }
    assert.ok(app.TOOL_SCHEMAS.docx_create.props.blocks, 'rich blocks prop');
    assert.ok(app.TOOL_SCHEMAS.docx_create.props.page, 'page setup prop');
    assert.deepStrictEqual(app.TOOL_SCHEMAS.docx_set_cell.required, ['path', 'outputPath', 'row', 'col', 'text']);
    assert.strictEqual(app.TOOL_SCHEMAS.docx_set_cell.props.row.type, 'integer');
    const preamble = app.toolPreamble(true, false, 'not-needed');
    assert.ok(preamble.includes('docx_set_cell'), 'compact catalog lists docx_set_cell');
    assert.ok(preamble.includes('docx_add_paragraphs'), 'compact catalog lists docx_add_paragraphs');
  });

  await test('sendMessage remembers the read document for indirect follow-ups', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c42e', name: 'test', prompt: '', messages: [] } });
    const modelBodies = [];
    const prevNativeCall = window.AAICLNative.call;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [{ path: 'final.docx', dir: false, bytes: 2048 }] }), 0); return; }
      if (method === 'docx.read') { setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.path, text: 'آیتم یک: پروفیل IPE ۱۴\nMARKER42-CONTEXT' }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\\n', stderr: '', exitCode: 0 }) };
        } else {
          modelBodies.push(JSON.parse(params.body));
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'پاسخ مدل.' } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    try {
      await app.sendMessage('final.docx رو بخون و توضیح بده', null, {});
      const dc = app.getState().docContext;
      assert.ok(dc && dc.path === 'final.docx', 'active document remembered after deterministic read');
      assert.ok(String(dc.text).includes('MARKER42-CONTEXT'), 'document excerpt remembered');
      await app.sendMessage('توضیح بده کالاهاش چیا بودن', null, {});
      assert.ok(modelBodies.length >= 2, 'second turn reached the model');
      const lastBody = JSON.stringify(modelBodies[modelBodies.length - 1].messages || []);
      assert.ok(lastBody.includes('MARKER42-CONTEXT'), 'indirect follow-up still sees the document text');
    } finally {
      window.AAICLNative.call = prevNativeCall;
      app.runtimeSettings.bash.runners = [];
      app.getState().docContext = null;
    }
  });

  await test('sendMessage switches deterministic conversion to text mode on a no-picture complaint', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c42t', name: 'test', prompt: '', messages: [] } });
    const toPdfCalls = [];
    const prevNativeCall = window.AAICLNative.call;
    const prevConfirm = window.confirm;
    window.confirm = () => true;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [{ path: 'final.docx', dir: false, bytes: 2048 }] }), 0); return; }
      if (method === 'docx.read') { setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.path, text: 'متن فرم استعلام' }), 0); return; }
      if (method === 'docx.toPdf') {
        toPdfCalls.push(params);
        setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.outputPath, source: params.path, bytes: 1234, faithful: params.mode !== 'text', mode: params.mode === 'text' ? 'text' : 'faithful-layout', conversionNote: '', pages: 2, inkRatio: 0.02 }), 0);
        return;
      }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\\n', stderr: '', exitCode: 0 }) };
        } else {
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'انجام شد.' } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    try {
      await app.sendMessage('final.docx رو به پی دی اف تبدیل کن', null, {});
      assert.strictEqual(toPdfCalls.length, 1, 'first conversion ran deterministically');
      assert.strictEqual(toPdfCalls[0].mode, 'faithful', 'default mode is faithful');
      assert.strictEqual(toPdfCalls[0].outputPath, 'final.pdf');
      await app.sendMessage('باز هم عکسه، متن قابل انتخاب میخوام', null, {});
      assert.strictEqual(toPdfCalls.length, 2, 'complaint re-ran the deterministic conversion');
      assert.strictEqual(toPdfCalls[1].mode, 'text', 'no-picture complaint switches to text mode');
      assert.strictEqual(toPdfCalls[1].outputPath, 'final-text.pdf');
      assert.strictEqual(app.getState().docContext && app.getState().docContext.lastOutput, 'final-text.pdf', 'active document tracks the text output');
    } finally {
      window.AAICLNative.call = prevNativeCall;
      window.confirm = prevConfirm;
      app.runtimeSettings.bash.runners = [];
      app.getState().docContext = null;
    }
  });

  await test('sendMessage executes docx_set_cell through the native bridge', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c42x', name: 'test', prompt: '', messages: [] } });
    const setCellCalls = [];
    let modelCalls = 0;
    const prevNativeCall = window.AAICLNative.call;
    const prevConfirm = window.confirm;
    window.confirm = () => true;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [{ path: 'final.docx', dir: false, bytes: 2048 }] }), 0); return; }
      if (method === 'docx.setCell') {
        setCellCalls.push(params);
        setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.outputPath, source: params.path, bytes: 999, text: 'قیمت جدید ثبت شد' }), 0);
        return;
      }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\\n', stderr: '', exitCode: 0 }) };
        } else {
          modelCalls++;
          if (modelCalls === 1) {
            respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'tool_calls', message: { content: null, tool_calls: [{ id: 'call_sc1', type: 'function', function: { name: 'docx_set_cell', arguments: JSON.stringify({ path: 'final.docx', outputPath: 'filled.docx', table: 0, row: 1, col: 2, text: '۴۲۰' }) } }] } }] }) };
          } else {
            respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'خانه پر شد.' } }] }) };
          }
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    try {
      await app.sendMessage('قیمت ها رو توی فایل final.docx بنویس', null, {});
      assert.strictEqual(setCellCalls.length, 1, 'docx.setCell reached the native bridge once');
      assert.strictEqual(setCellCalls[0].path, 'final.docx');
      assert.strictEqual(setCellCalls[0].outputPath, 'filled.docx');
      assert.strictEqual(setCellCalls[0].row, 1);
      assert.strictEqual(setCellCalls[0].col, 2);
      assert.strictEqual(setCellCalls[0].text, '۴۲۰');
      const st = app.getState();
      const last = st.clone.messages[st.clone.messages.length - 1];
      assert.ok(last.toolRecords.some(r => r.tool === 'docx_set_cell' && r.ok), 'set_cell recorded as successful');
    } finally {
      window.AAICLNative.call = prevNativeCall;
      window.confirm = prevConfirm;
      app.runtimeSettings.bash.runners = [];
      app.getState().docContext = null;
    }
  });


  await test('checkpoint 43: bug-hunt follow-up is workspace intent once a repo is cloned, without explicit workspace words', () => {
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c43a', name: 'test', prompt: '', messages: [] } });
    assert.strictEqual(app.canUseWorkspaceTool('باگ واسم پیدا کن. خط به خط کدها رو بخون', 'ws_list'), false, 'no repo context yet: denied as before');
    app.rememberRepoContext({ folder: 'Fmodel', repo: 'o/Fmodel', branch: 'main', files: 37 });
    assert.strictEqual(app.canUseWorkspaceTool('باگ واسم پیدا کن. خط به خط کدها رو بخون', 'ws_list'), true, 'ws_list granted by app-held repo context');
    assert.strictEqual(app.canUseWorkspaceTool('باگ واسم پیدا کن. خط به خط کدها رو بخون', 'ws_read'), true, 'ws_read granted');
    assert.strictEqual(app.canUseWorkspaceTool('باگ واسم پیدا کن. خط به خط کدها رو بخون', 'ws_search'), true, 'ws_search granted');
    assert.strictEqual(app.canUseWorkspaceTool('امروز هوا چطوره؟', 'ws_list'), false, 'unrelated chat stays non-workspace');
    assert.strictEqual(app.codeReviewIntent('باگ واسم پیدا کن'), true);
    assert.strictEqual(app.codeReviewIntent('سلام خوبی؟'), false);
    app.getState().repoContext = null;
  });

  await test('checkpoint 43: local-file bash shapes are detected; generic sandbox commands are not', () => {
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c43b', name: 'test', prompt: '', messages: [] } });
    app.rememberRepoContext({ folder: 'Fmodel', repo: 'o/Fmodel', files: 3 });
    const find = app.detectLocalFileBash('cd Fmodel && find . -name "*.java" -type f');
    assert.ok(find && find.kind === 'find' && find.folder === 'Fmodel' && find.namePattern === '*.java' && find.typeF, JSON.stringify(find));
    const cat = app.detectLocalFileBash('cat app/src/main/java/com/aaicl/app/MainActivity.java');
    assert.ok(cat && cat.kind === 'cat' && cat.path === 'Fmodel/app/src/main/java/com/aaicl/app/MainActivity.java', JSON.stringify(cat));
    const ls = app.detectLocalFileBash('ls -la');
    assert.ok(ls && ls.kind === 'ls' && ls.folder === 'Fmodel', JSON.stringify(ls));
    assert.strictEqual(app.detectLocalFileBash('python3 -c "print(2+2)"'), null);
    assert.strictEqual(app.detectLocalFileBash('cat /etc/hostname'), null);
    app.getState().repoContext = null;
  });

  await test('checkpoint 43: buildCodeDigest reads real repo files and never excerpts binaries', async () => {
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c43c', name: 'test', prompt: '', messages: [] } });
    const contents = {
      'Fmodel/README.md': '# Fmodel\nاپلیکیشن اندروید Java با WebView و bridge نیتیو.',
      'Fmodel/settings.gradle': "include ':app'",
      'Fmodel/app/src/main/java/com/aaicl/app/MainActivity.java': 'package com.aaicl.app;\npublic class MainActivity { /* BUG-MARKER-42 */ }',
      'Fmodel/app/build.gradle': "implementation 'org.pdfbox:pdfbox-android:2.0.27.0'"
    };
    const prevNativeCall = window.AAICLNative.call;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') {
        const entries = Object.keys(contents).map(p => ({ path: p, dir: false, bytes: contents[p].length }));
        entries.push({ path: 'Fmodel/app/src/main/res/logo.png', dir: false, bytes: 99999 });
        setTimeout(() => window.__aaiclNativeResolve(id, { entries }), 0); return;
      }
      if (method === 'fs.read') {
        const c = contents[params.path];
        setTimeout(() => window.__aaiclNativeResolve(id, c == null ? { error: 'یافت نشد' } : { content: c }), 0); return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    try {
      const digest = await app.buildCodeDigest('Fmodel', 'c43c');
      assert.ok(digest.includes('Fmodel/app/src/main/java/com/aaicl/app/MainActivity.java'), 'real java path in digest');
      assert.ok(digest.includes('BUG-MARKER-42'), 'real code excerpt in digest');
      assert.ok(digest.includes('pdfbox-android'), 'build-file excerpt in digest');
      assert.ok(!digest.includes('--- فایل: Fmodel/app/src/main/res/logo.png'), 'binary file is not excerped');
      assert.ok(digest.length <= 14500, 'digest stays bounded: ' + digest.length);
    } finally { window.AAICLNative.call = prevNativeCall; }
  });

  await test('checkpoint 43: bug-hunt turn gets deterministic code digest and workspace-redirected bash (no access denial)', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c43d', name: 'test', prompt: '', messages: [] } });
    app.rememberRepoContext({ folder: 'Fmodel', repo: 'o/Fmodel', branch: 'main', files: 4 });
    const contents = {
      'Fmodel/README.md': '# Fmodel\nAndroid Java WebView app.',
      'Fmodel/app/src/main/java/com/aaicl/app/MainActivity.java': 'package com.aaicl.app;\npublic class MainActivity { /* BUG-MARKER-42 */ }'
    };
    const entries = Object.keys(contents).map(p => ({ path: p, dir: false, bytes: contents[p].length }));
    const modelBodies = [];
    const prevNativeCall = window.AAICLNative.call;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries }), 0); return; }
      if (method === 'fs.read') {
        const c = contents[params.path];
        setTimeout(() => window.__aaiclNativeResolve(id, c == null ? { error: 'یافت نشد' } : { content: c }), 0); return;
      }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else {
          modelBodies.push(String(params.body || ''));
          if (modelBodies.length === 1) {
            respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'tool_calls', message: { content: null, tool_calls: [{ id: 'call_43b', type: 'function', function: { name: 'bash', arguments: JSON.stringify({ code: 'cd Fmodel && find . -name "*.java" -type f' }) } }] } }] }) };
          } else {
            respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'باگ در MainActivity.java پیدا شد.' } }] }) };
          }
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0); return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    try {
      await app.sendMessage('باگ واسم پیدا کن. خط به خط کدها رو بخون', null, {});
      const st = app.getState();
      const last = st.clone.messages[st.clone.messages.length - 1];
      assert.ok(last && last.role === 'assistant', 'assistant answered');
      assert.ok(String(last.content).includes('MainActivity.java'), 'final answer produced: ' + String(last.content).slice(0, 120));
      assert.ok(!(last.toolRecords || []).some(r => r.denied && /no-explicit-workspace-intent/.test(r.error || '')), 'no workspace access denial: ' + JSON.stringify(last.toolRecords));
      assert.ok((last.toolRecords || []).some(r => r.tool === 'code_digest' && r.ok), 'deterministic code digest injected');
      assert.ok((last.toolRecords || []).some(r => r.tool === 'bash' && r.ok), 'bash call completed via workspace redirect');
      const joinedBodies = modelBodies.join('\n');
      assert.ok(joinedBodies.includes('BUG-MARKER-42'), 'real code reached the model');
      assert.ok(joinedBodies.includes('app-workspace-redirect') || joinedBodies.includes('MainActivity.java'), 'redirected listing reached the model');
    } finally {
      window.AAICLNative.call = prevNativeCall;
      app.runtimeSettings.bash.runners = [];
      app.getState().repoContext = null;
    }
  });

  await test('checkpoint 43: model behavior stats credit the producing model (never the currently active one)', () => {
    const models = app.getModels();
    assert.ok(models.length >= 2, 'at least two configured models');
    const a = models[0].label, b = models[1].label;
    app.logDiagnostic('model-response', { model: a, turnId: 't43a' });
    app.logDiagnostic('tool-requested-by-model', { model: a, turnId: 't43a', source: 'provider-native-tool-call', tool: 'bash' });
    app.logDiagnostic('tool-requested-by-model', { model: b, turnId: 't43b', source: 'textual-tool-block', tool: 'ws_list' });
    app.logDiagnostic('tool-execution-success', { model: b, turnId: 't43b', tool: 'bash' });
    app.logDiagnostic('tool-access-decision', { model: a, turnId: 't43a', tool: 'ws_list', allowed: false });
    const stats = app.modelBehaviorStats();
    assert.ok(stats[a].nativeToolCalls >= 1, a + ' native credited: ' + JSON.stringify(stats[a]));
    assert.ok(stats[b].textualToolCalls >= 1, b + ' textual credited');
    assert.ok(stats[b].bashOk >= 1, b + ' bash success credited');
    assert.ok(stats[a].workspaceDenied >= 1, a + ' denial credited');
    const report = app.buildDiagnosticReport();
    assert.ok(report.content.includes('Bash موفق='), 'diagnostic model status shows per-model bash behavior');
    assert.ok(report.content.includes(a) && report.content.includes(b), 'diagnostic names the real models');
  });

  // ------------------------------------------------------------ checkpoint 47
  await test('checkpoint 47: a blank-page complaint is recognised as a complaint', () => {
    const blank = [
      'هیچ چیزی داخلش نیست، صفحه سفیده',
      'صفحه سفید شد',
      'فایل پی دی اف هیچ اطلاعاتی داخلش نیست',
      'PDF خالیه',
      'باز هم سفید بود',
      'the pdf is blank',
      'empty page again'
    ];
    for (const text of blank) {
      const kind = app.docComplaintKind(text);
      assert.strictEqual(kind.blankPage, true, 'blank recognised in: ' + text);
      assert.strictEqual(kind.wantsText, true, 'blank output switches to the text route: ' + text);
      assert.strictEqual(kind.complaint, true, 'blank output is a complaint: ' + text);
    }
    const rtlAsk = app.docComplaintKind('همین رو پی دی اف کن ولی از راست به چپ باشه');
    assert.strictEqual(rtlAsk.wantsRtl, true, 'explicit rtl request recognised');
    assert.strictEqual(rtlAsk.blankPage, false, 'rtl request is not a blank complaint');
    const normal = app.docComplaintKind('فایل final.docx رو به پی دی اف تبدیل کن');
    assert.strictEqual(normal.complaint, false, 'a plain conversion request is not a complaint');
    assert.strictEqual(normal.wantsRtl, false);
  });

  await test('checkpoint 47: a failed output is never reused as "already done"', () => {
    assert.strictEqual(app.toolResultFailed(null), false, 'unknown result is not a failure');
    assert.strictEqual(app.toolResultFailed({ ok: true, path: 'a.pdf', bytes: 39064 }), false);
    assert.strictEqual(app.toolResultFailed({ ok: false, error: 'خطا' }), true, 'ok=false is a failure');
    assert.strictEqual(app.toolResultFailed({ error: 'خروجی PDF چیدمانی خالی است' }), true, 'error text is a failure');
    assert.strictEqual(app.toolResultFailed({ ok: true, bytes: 0 }), true, 'an empty file is a failure');
    assert.strictEqual(app.toolResultFailed({ ok: true, denied: true }), true, 'a denial is a failure');
    assert.strictEqual(app.toolResultFailed({ ok: true, faithful: true, inkRatio: 0 }), true, 'zero ink is a blank page');
    assert.strictEqual(app.toolResultFailed({ ok: true, faithful: true, inkRatio: 0.42 }), false, 'real ink is a success');
  });

  await test('checkpoint 47: a blank faithful conversion recovers with the text PDF in the same turn', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    const docxCalls = [];
    const prevNativeCall = window.AAICLNative.call;
    const prevConfirm = window.confirm;
    window.confirm = () => true;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [
        { path: 'final.docx', dir: false, bytes: 2048 },
        { path: 'final.pdf', dir: false, bytes: 1031 }
      ] }), 0); return; }
      if (method === 'docx.toPdf') {
        docxCalls.push(params);
        if (params.mode === 'text') {
          setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.outputPath, source: params.path, bytes: 41200,
            faithful: false, mode: 'text', direction: 'rtl', directionLabel: 'راست‌به‌چپ', rtlParagraphs: 3, paragraphs: 3,
            extractedDirection: 'rtl|3/3', conversionNote: 'نسخهٔ متنی راست‌به‌چپ ساخته شد' }), 0);
          return;
        }
        // The device behaviour that started checkpoint 47: success reported, white page produced.
        setTimeout(() => window.__aaiclNativeResolve(id, { ok: false, error: 'خروجی PDF چیدمانی خالی است (صفحه=1، صفحهٔ خالی=1، بیشترین پوشش=0%)' }), 0);
        return;
      }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else {
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'نسخهٔ متنی راست‌به‌چپ ساخته شد.' } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('فایل final.docx رو به پی دی اف تبدیل کن که از راست به چپ باشه', null, {});
    window.AAICLNative.call = prevNativeCall;
    window.confirm = prevConfirm;
    app.runtimeSettings.bash.runners = [];
    assert.strictEqual(docxCalls.length, 2, 'faithful then text recovery: ' + JSON.stringify(docxCalls.map(c => c.mode)));
    assert.strictEqual(docxCalls[0].mode, 'faithful', 'first attempt is the layout route');
    assert.strictEqual(docxCalls[1].mode, 'text', 'recovery uses the text route');
    assert.strictEqual(docxCalls[1].outputPath, 'final-text.pdf', 'recovery never overwrites the existing PDF');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    const record = last.toolRecords.filter(r => r.tool === 'docx_to_pdf' && r.ok);
    assert.strictEqual(record.length, 1, 'the recovery is recorded as one successful conversion');
    assert.strictEqual(record[0].mode, 'text-fallback');
    assert.strictEqual(record[0].faithful, false, 'recovery is never labelled faithful');
    const diag = diagSaveContent;
    assert.ok(diag.includes('docx-to-pdf-text-recovery'), 'the recovery is written to the diagnostic report');
    assert.ok(!/faithful-layout/.test(JSON.stringify(record)), 'no faithful claim on the recovered file');
  });

  await test('checkpoint 47: an identical tool repeat executes again after a failed output', async () => {
    reset();
    app.runtimeSettings.bash.runners = [{ id: 'mock-bash', url: 'https://bash.example/exec', authHeader: '', key: '', format: 'json-code', note: '' }];
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    let createCalls = 0;
    let modelRound = 0;
    const prevNativeCall = window.AAICLNative.call;
    const prevConfirm = window.confirm;
    window.confirm = () => true;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [] }), 0); return; }
      if (method === 'docx.create') {
        createCalls++;
        if (createCalls === 1) { setTimeout(() => window.__aaiclNativeResolve(id, { ok: false, error: 'نوشتن فایل ناموفق بود' }), 0); return; }
        setTimeout(() => window.__aaiclNativeResolve(id, { ok: true, path: params.path || 'note.docx', bytes: 9000 }), 0);
        return;
      }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        let respond;
        if (params.url === 'https://bash.example/exec') {
          respond = { status: 200, ok: true, text: JSON.stringify({ stdout: 'sandbox=Linux\n', stderr: '', exitCode: 0 }) };
        } else {
          modelRound++;
          const tool = '```aaicl-tool\n{"tool":"docx_create","args":{"path":"note.docx","content":"سلام دنیا"}}\n```';
          const content = modelRound <= 2 ? tool : 'سند ساخته شد.';
          respond = { status: 200, ok: true, text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: content } }] }) };
        }
        setTimeout(() => window.__aaiclNativeResolve(id, respond), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    // A named .docx with a create verb: the model keeps the initiative.
    await app.sendMessage('یک سند note.docx بساز و متن سلام دنیا را داخلش بنویس', null, {});
    window.AAICLNative.call = prevNativeCall;
    window.confirm = prevConfirm;
    app.runtimeSettings.bash.runners = [];
    assert.ok(createCalls >= 2, 'the identical repeat after a failure was executed again: ' + createCalls);
    assert.strictEqual(modelRound >= 3, true, 'the model was allowed to continue the turn: ' + modelRound);
  });

  // ------------------------------------------------------------ checkpoint 48
  await test('checkpoint 48: gateway requests carry the Cloudflare-required headers', () => {
    const headers = app.withGatewayHeaders('https://api.grexlabs.in/v1/chat/completions', { 'Content-Type': 'application/json' });
    assert.strictEqual(headers.Origin, 'https://www.grexlabs.in', 'Origin is what unblocks the gateway');
    assert.ok(headers.Referer, 'Referer sent');
    assert.ok(headers['Sec-Fetch-Site'] && headers['Sec-Fetch-Mode'] && headers['Sec-Fetch-Dest'], 'fetch metadata sent');
    assert.ok(headers['Accept-Language'], 'Accept-Language sent');
    assert.strictEqual(headers['Content-Type'], 'application/json', 'caller headers preserved');
    const withAuth = app.withGatewayHeaders('https://api.grexlabs.in/v1/chat/completions', { Authorization: 'Bearer k' });
    assert.strictEqual(withAuth.Authorization, 'Bearer k', 'authorization preserved');
    assert.strictEqual(withAuth.Origin, 'https://www.grexlabs.in');
    const other = app.withGatewayHeaders('https://api.example.com/v1/chat/completions', { Authorization: 'Bearer k' });
    assert.strictEqual(other.Origin, undefined, 'no Origin injected for other hosts');
    assert.strictEqual(app.withGatewayHeaders('https://api.grexlabs.in/x', { origin: 'https://mine.example' }).origin,
      'https://mine.example', 'explicit origin never overwritten');
    assert.strictEqual(app.isGatewayUrl('https://api.grexlabs.in/v1/models'), true);
    assert.strictEqual(app.isGatewayUrl('https://www.grexlabs.in/api/v1/images/generations'), true);
    assert.strictEqual(app.isGatewayUrl('https://grexlabs.in/'), true);
    assert.strictEqual(app.isGatewayUrl('https://api.grexlabs.in.evil.com/x'), false, 'lookalike host rejected');
    assert.strictEqual(app.isGatewayUrl('https://notgrexlabs.in/x'), false);
    assert.strictEqual(app.isGatewayUrl(''), false);
  });

  await test('checkpoint 48: a Cloudflare challenge is classified as its own failure', () => {
    const challengeHtml = '<!DOCTYPE html><html lang="en-US"><head><title>Just a moment...</title>'
      + '<script src="https://challenges.cloudflare.com/turnstile/v0/api.js"></script></head><body></body></html>';
    const cf = app.classifyFailure(403, challengeHtml);
    assert.strictEqual(cf.kind, 'gateway-challenge', 'not an auth failure: ' + cf.kind);
    assert.strictEqual(cf.wholeOrigin, true, 'the whole gateway is blocked at once');
    assert.ok(cf.message.includes('Cloudflare'), 'the message names Cloudflare: ' + cf.message);
    assert.ok(cf.message.includes('GrexLabs'), 'and the gateway');
    const cf503 = app.classifyFailure(503, '<html><body>Checking your browser… challenges.cloudflare.com</body></html>');
    assert.strictEqual(cf503.kind, 'gateway-challenge');
    const realAuth = app.classifyFailure(403, '{"error":"invalid api key"}');
    assert.strictEqual(realAuth.kind, 'auth', 'a genuine 403 auth error stays auth');
    const quota = app.classifyFailure(429, '{"error":"rate limit"}');
    assert.strictEqual(quota.kind, 'quota');
  });

  await test('checkpoint 48: a failure notice is readable, a short result stays a pill', () => {
    const notice = 'DeepSeek V4 پاسخ قابل استفاده نداد یا در دسترس نبود؛ پاسخ از Meta Llama 3 70B گرفته شد.';
    assert.ok(app.chipClass(notice, true).includes('wrap'), 'long notice wraps: ' + app.chipClass(notice, true));
    assert.ok(!app.chipClass('ساخته شد: final.pdf', true).includes('wrap'), 'short pill does not wrap');
    assert.ok(!app.chipClass('Bash روی گوشی · exit=0 · 12 خط خروجی', true).includes('wrap'), 'bash pill does not wrap');
    const text = app.chipText(notice);
    assert.strictEqual(text, notice, 'the whole sentence is kept, not clamped');
    assert.ok(!text.includes('…'), 'no ellipsis on a notice: ' + text);
    assert.ok(app.chipText('x'.repeat(500)).length <= 400, 'even a notice has a hard cap');
  });

  await test('checkpoint 48: a challenged gateway is not retried 30 times and the fallback notice is readable', async () => {
    reset();
    app.setState({ mode: 'normal', busy: false, autoSpeak: false, activeView: 'chat', clone: { id: 'c1', name: 'test', prompt: '', messages: [] } });
    const deepseek = app.getModels().findIndex(m => /DeepSeek V4/.test(m.label));
    assert.ok(deepseek > 0, 'the grex model is present in the catalog');
    app.setSelectedModel(deepseek);
    const gatewayCalls = [];
    const otherCalls = [];
    const prevNativeCall = window.AAICLNative.call;
    const prevConfirm = window.confirm;
    window.confirm = () => true;
    window.AAICLNative.call = function (id, method, rawParams) {
      const params = JSON.parse(rawParams || '{}');
      if (method === 'diag.save') { diagSaveContent = String(params.content || ''); setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0); return; }
      if (method === 'fs.list') { setTimeout(() => window.__aaiclNativeResolve(id, { entries: [] }), 0); return; }
      if (method === 'http.request') {
        httpCalls.push({ id, params });
        if (/grexlabs\.in/.test(String(params.url || ''))) {
          gatewayCalls.push(params);
          // exactly what the live gateway answered on 2026-12-31 without Origin
          setTimeout(() => window.__aaiclNativeResolve(id, {
            status: 403, ok: false,
            text: '<!DOCTYPE html><html lang="en-US"><head><title>Just a moment...</title></head><body></body></html>'
          }), 0);
          return;
        }
        otherCalls.push(params);
        setTimeout(() => window.__aaiclNativeResolve(id, {
          status: 200, ok: true,
          text: JSON.stringify({ choices: [{ finish_reason: 'stop', message: { content: 'تهران شهری بزرگ است.' } }] })
        }), 0);
        return;
      }
      setTimeout(() => window.__aaiclNativeResolve(id, { ok: true }), 0);
    };
    await app.sendMessage('یک جملهٔ کوتاه دربارهٔ تهران بنویس', null, {});
    window.AAICLNative.call = prevNativeCall;
    window.confirm = prevConfirm;
    app.setSelectedModel(-1);
    assert.strictEqual(gatewayCalls.length, 1, 'the challenge is not retried across every model of the gateway: ' + gatewayCalls.length);
    assert.strictEqual(gatewayCalls[0].headers.Origin, 'https://www.grexlabs.in',
      'the request carries Origin: ' + JSON.stringify(gatewayCalls[0].headers));
    assert.ok(otherCalls.length >= 1, 'the app still tries a different provider');
    assert.ok(diagSaveContent.includes('gateway-challenge'), 'the diagnostic names the challenge');
    const st = app.getState();
    const last = st.clone.messages[st.clone.messages.length - 1];
    assert.strictEqual(last.content, 'تهران شهری بزرگ است.', 'the user still gets an answer');
    // The notice that explains the switch must be a readable, wrapping sentence.
    const notice = (last.tools || []).map(t => (t && t.label) || t).find(t => /در دسترس نبود|پاسخ از/.test(String(t)));
    assert.ok(notice, 'a fallback notice is recorded: ' + JSON.stringify(last.tools));
    assert.ok(!String(notice).includes('…'), 'the notice is not truncated: ' + notice);
    assert.ok(app.chipClass(String(notice), true).includes('wrap'), 'the notice wraps instead of being clipped');
  });

  // --------------------------------------- checkpoint 50: no permission gates
  await test('checkpoint 50: app.js contains no window.confirm call anywhere in the tool paths', () => {
    const src = require('fs').readFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'web', 'app.js'), 'utf8');
    const hits = src.match(/window\.confirm\s*\(/g) || [];
    assert.strictEqual(hits.length, 0, 'app.js still asks the user via window.confirm (' + hits.length + ' site(s)); the user request IS the permission');
  });

  await test('checkpoint 50: web_search is offered immediately like every other tool', () => {
    const names = app.allowedToolsFor(null, { userText: 'سلام' });
    assert.ok(names.includes('web_search'), 'web_search withheld without search keywords: ' + names.join(','));
    assert.ok(names.length >= 22, 'offered set shrank: ' + names.length);
  });

  console.log('\n' + passed + ' checks passed' + (failed ? ', ' + failed + ' failed' : ''));
})();
