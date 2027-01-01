// Node harness for the app's pure logic. Run: node tests/app-logic.test.cjs
// The web UI script is loaded with a tiny browser stub so its exported helpers
// can be tested without a WebView.

const assert = require('assert');
const path = require('path');
const fs = require('fs');

const store = {};
global.window = {
  localStorage: {
    getItem: (k) => (Object.prototype.hasOwnProperty.call(store, k) ? store[k] : null),
    setItem: (k, v) => { store[k] = String(v); },
    removeItem: (k) => { delete store[k]; }
  },
  speechSynthesis: null
};

const app = require(path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'web', 'app.js'));

let passed = 0;
function test(name, fn) {
  try { fn(); passed++; console.log('  ok  ' + name); }
  catch (e) { console.error('FAIL  ' + name + '\n      ' + e.message); process.exitCode = 1; }
}

test('formats the deployed EdgeSearch snippets response and keeps source URLs', () => {
  const text = app.formatEdgeSearchResults({query:'demo',results:[{title:'Example',url:'https://example.org',snippets:['first snippet','second snippet'],engines:['bing']}]});
  assert.ok(text.includes('Example'));
  assert.ok(text.includes('https://example.org'));
  assert.ok(text.includes('first snippet'));
  assert.ok(text.includes('\nhttps://example.org\n'), 'search result lines use real newline separators');
  assert.strictEqual(app.formatEdgeSearchResults({results:[]}), '');
});

test('code runner advertises requested languages and sandboxed Bash in every chat context', () => {
  const source = fs.readFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'web', 'app.js'), 'utf8');
  for (const language of ['python', 'javascript', 'go', 'dart', 'kotlin', 'bash']) {
    assert.ok(source.includes('value="' + language + '"'), 'language option: ' + language);
  }
  assert.ok(source.includes('[اجرای Bash در sandbox ابری]'));
});

test('workspace tools require relevant user intent; creating a space needs explicit creation intent', () => {
  assert.strictEqual(app.canUseWorkspaceTool('سلام، خوبی؟', 'ws_new_clone'), false);
  assert.strictEqual(app.canUseWorkspaceTool('این موضوع را توضیح بده', 'ws_list'), false);
  assert.strictEqual(app.canUseWorkspaceTool('فضای جدید بساز به نام آزمایش', 'ws_new_clone'), true);
  assert.strictEqual(app.canUseWorkspaceTool('در فایل notes.md بنویس سلام', 'ws_write'), true);
  assert.strictEqual(app.canUseWorkspaceTool('جستجوی وب درباره هوا', 'web_search'), true);
});

test('APIAIFree is an allowed keyless OpenAI-compatible model in defaults and auto pool', () => {
  const model = app.defaultModels.find(m => m.origin === 'https://api.apiaifree.com');
  assert.ok(model, 'provider exists in the default model list');
  assert.strictEqual(model.modelId, 'free-ai');
  assert.strictEqual(model.path, '/v1/chat/completions');
  assert.strictEqual(app.isAllowedGrexModel(model), true);
  assert.strictEqual(app.isAllowedGrexModel({...model, key:'should-not-be-used'}), false);
  assert.strictEqual(app.normalizeModel(model, 0).origin, 'https://api.apiaifree.com');
});

test('document tools are exposed only for explicit workspace Word/PDF work', () => {
  assert.strictEqual(app.needsDocumentTools('فایل Word را ویرایش کن'), true);
  assert.strictEqual(app.needsDocumentTools('متن این PDF را بخوان'), true);
  assert.strictEqual(app.needsDocumentTools('فایل پی دی اف را ویرایش کن'), true);
  assert.strictEqual(app.needsDocumentTools('خبر امروز درباره PDF چیست؟'), false);
  assert.strictEqual(app.needsDocumentTools('فایل final.docx رو به پی دی اف تبدیل کن'), true);
  assert.strictEqual(app.canUseWorkspaceTool('فایل final.docx رو به پی دی اف تبدیل کن', 'docx_to_pdf'), true);
  assert.strictEqual(app.canUseWorkspaceTool('فایل final.docx رو به پی دی اف تبدیل کن', 'docx_read'), true);
  assert.strictEqual(app.canUseWorkspaceTool('فایل final.docx رو به پی دی اف تبدیل کن', 'docx_replace'), false);
  for (const phrase of ['این فایل را PDFش کن', 'فایل Word را به PDF برگردون', 'از سند Word خروجی PDF بگیر', 'فرمت فایل Word را عوض کن']) {
    assert.strictEqual(app.needsDocumentTools(phrase), true, phrase);
    assert.strictEqual(app.canUseWorkspaceTool(phrase, 'docx_to_pdf'), true, phrase);
  }
  for (const phrase of ['فایل Word را ادیتش کن', 'فایل ورد را بازنویسی کن', 'متن Word را اصلاح کن']) {
    assert.strictEqual(app.canUseWorkspaceTool(phrase, 'docx_replace'), true, phrase);
  }
  assert.strictEqual(app.needsWorkspaceTools('این بازیگر در فیلم نقش خودش را تبدیل به قهرمان می‌کند'), false);
  assert.strictEqual(app.needsDocumentTools('فایل را تغییر بده'), false);
  assert.strictEqual(app.canUseWorkspaceTool('فایل Word را ویرایش کن', 'docx_replace'), true);
  assert.strictEqual(app.canUseWorkspaceTool('این را توضیح بده', 'pdf_append_page'), false);
  assert.strictEqual(app.canUseWorkspaceTool('فایل PDF را بخوان', 'pdf_read'), true);
  assert.strictEqual(app.canUseWorkspaceTool('فایل PDF را بخوان', 'ws_delete'), false);
  assert.strictEqual(app.canUseWorkspaceTool('فایل Word را بخوان', 'docx_create'), false);
  assert.strictEqual(app.canUseWorkspaceTool('یک صفحه به PDF اضافه کن', 'pdf_append_page'), true);
  assert.strictEqual(app.canUseWorkspaceTool('یک صفحه به PDF اضافه کن', 'pdf_replace'), false);
  assert.strictEqual(app.canUseWorkspaceTool('فایل notes.md را حذف کن', 'ws_delete'), true);
  assert.deepStrictEqual(app.parseToolBlocks('```aaicl-tool\\n{"tool":"docx_replace","args":{}}\\n```'), [{tool:'docx_replace',args:{}}]);
  assert.deepStrictEqual(app.parseToolBlocks('TOOL: pdf_append_page {"path":"a.pdf"}'), [{tool:'pdf_append_page',args:{path:'a.pdf'}}]);
});

test('legacy Iron workspace cleanup targets only the exact feature workspace', () => {
  assert.strictEqual(app.isLegacyIronSpace({id:'x',name:'آهن'}), true);
  assert.strictEqual(app.isLegacyIronSpace({id:'x',name:'آهن شخصی'}), false);
  assert.strictEqual(app.isLegacyIronSpace({id:'x',name:'فولاد'}), false);
});

test('todos can edit their prompt/title and remove the selected item', () => {
  const existing = [{id:'task-1',title:'Old',prompt:'old prompt',enabled:false},{id:'task-2',title:'Keep',prompt:''}];
  const edited = app.upsertTodo(existing,{id:'task-1',title:'New',prompt:'new prompt'});
  assert.deepStrictEqual(edited[0],{id:'task-1',title:'New',prompt:'new prompt',enabled:false});
  assert.strictEqual(existing[0].prompt,'old prompt');
  assert.deepStrictEqual(app.removeTodo(edited,'task-1'),[{id:'task-2',title:'Keep',prompt:''}]);
});

test('empty stale device search values do not mask build-time EdgeSearch or Tavily config', () => {
  const search = app.mergeSearchSettings({edgeUrl:'https://edge.example/search',tavilyKey:'secret-from-build'}, {edgeUrl:'',tavilyKey:''});
  assert.strictEqual(search.edgeUrl, 'https://edge.example/search');
  assert.strictEqual(search.tavilyKey, 'secret-from-build');
});

test('forces web pre-search for fresh facts while avoiding identity questions', () => {
  assert.strictEqual(app.shouldPreSearch('آخرین خبرهای فنلاند را بررسی کن', 0), true);
  assert.strictEqual(app.shouldPreSearch('What is the current price of gold?', 1), true);
  assert.strictEqual(app.shouldPreSearch('Find sources about Helsinki transit', 4), true);
  assert.strictEqual(app.shouldPreSearch('جست‌وجو کن و نتیجه را بگو', 4), true);
  assert.strictEqual(app.shouldPreSearch('Explain why the sky is blue', 0), true);
  assert.strictEqual(app.shouldPreSearch('اسمت چیه', 0), false);
  assert.strictEqual(app.shouldPreSearch("What's your name?", 1), false);
  assert.strictEqual(app.shouldPreSearch('این چیه؟', 0), false);
  assert.strictEqual(app.shouldPreSearch('Explain why the sky is blue', 4), false);
  assert.strictEqual(app.shouldPreSearch('2 + 2 = 4', 0), false);
});

test('workspace tools are scoped to explicit file/workspace requests', () => {
  assert.strictEqual(app.needsWorkspaceTools('قیمت نبشی را با جدول بگو'), false);
  assert.strictEqual(app.needsWorkspaceTools('این گزارش را در فایل markdown بنویس'), true);
  assert.strictEqual(app.isModelNameEcho('deepseek-v4'), true);
  assert.strictEqual(app.isModelNameEcho('deepseek v4'), true);
  assert.strictEqual(app.isModelNameEcho('deepseek/deepseek-v4:free'), true);
  assert.strictEqual(app.isModelNameEcho('قیمت ۱۱۰ هزار تومان'), false);
  assert.strictEqual(app.isIdentityQuestion('اسمت چیه'), true);
});

test('GrexLabs daily gateway cap falls through to ready models on other origins', () => {
  const models = [
    {origin:'https://api.grexlabs.in'},
    {origin:'https://api.grexlabs.in'},
    {origin:'https://worker.example'},
    {origin:'https://pages.example'}
  ];
  const order = [0,1];
  const added = app.appendAvailableCrossOriginFallbacks(order, models, 0, {0:Date.now()+60000,1:Date.now()+60000}, Date.now());
  assert.strictEqual(added, 2);
  assert.deepStrictEqual(order, [0,1,2,3]);
});

test('allows only the three named legacy model endpoints for sl1/sl2/sl3', () => {
  const origins = ['https://flash-agent.alisport1384.workers.dev','https://aaicl-flash.pages.dev','https://flash-agent.mkm-agent.workers.dev'];
  for (let i = 0; i < 3; i++) {
    assert.strictEqual(app.isAllowedCustomModel({label:'sl'+(i+1),origin:origins[i],path:'/api/v1/'+'A'.repeat(64)+'/chat',key:'present',protocol:'legacy'}), true);
  }
  assert.strictEqual(app.isAllowedCustomModel({label:'sl1',origin:'https://attacker.example',path:'/api/v1/'+'A'.repeat(64)+'/chat',key:'present',protocol:'legacy'}), false);
  assert.strictEqual(app.isAllowedCustomModel({label:'sl1',origin:origins[0],path:'/api/v1/short/chat',key:'present',protocol:'legacy'}), false);
  assert.strictEqual(app.isAllowedCustomModel({label:'sl4',origin:origins[0],path:'/api/v1/'+'A'.repeat(64)+'/chat',key:'present',protocol:'legacy'}), false);
});

test('diagnostic details redact tokens and query strings and hide custom model path keys', () => {
  assert.strictEqual(app.diagText('Bearer abc123 https://api.example.test/path?q=private', 500), 'Bearer [REDACTED] https://api.example.test/path?[REDACTED]');
  assert.strictEqual(app.diagnosticEndpoint({origin:'https://example.test',path:'/api/v1/'+'A'.repeat(64)+'/chat'}), 'https://example.test/api/v1/[REDACTED]/chat');
});

test('selected model stays first but cooling it does not mark healthy alternatives disabled', () => {
  const models = [{id:'apiaifree'},{id:'grex'},{id:'other'}];
  assert.deepStrictEqual(app.orderModelCandidates(models, 0, -1, {}, 100), [0,1,2]);
  assert.deepStrictEqual(app.orderModelCandidates(models, 0, -1, {0:200}, 100), [1,2]);
  assert.deepStrictEqual(app.orderModelCandidates(models, -1, 2, {0:200}, 100), [2,1]);
});

test('default catalog includes live-free GrexLabs IDs, APIAIFree, and ChatJimmy routes', () => {
  assert.strictEqual(app.defaultModels.filter(m => m.origin === 'https://api.grexlabs.in').length, 30);
  const ids = app.defaultModels.map(m => m.modelId);
  assert.strictEqual(new Set(ids).size, 34);
  const pollinations = app.defaultModels.find(m => m.origin === 'https://text.pollinations.ai');
  assert.ok(pollinations, 'Pollinations remains an explicitly labeled third-party mirror');
  assert.strictEqual(pollinations.label, 'Pollinations Mirror · OpenAI route');
  assert.strictEqual(pollinations.path, '/openai');
  assert.strictEqual(pollinations.modelId, 'openai');
  assert.strictEqual(app.isAllowedGrexModel(pollinations), true);
  assert.strictEqual(app.isAllowedGrexModel({...pollinations, path:'/v1/chat/completions'}), false);
  assert.strictEqual(app.isAllowedGrexModel({...pollinations, key:'unexpected'}), false);
  assert.ok(ids.includes('auto'));
  assert.ok(ids.includes('auto:free'));
  assert.ok(ids.includes('free-ai'));
  assert.ok(ids.includes('llama3.1-8B'));
  for (const m of app.defaultModels) {
    assert.ok(m.origin === 'https://api.grexlabs.in' || m.origin === 'https://api.apiaifree.com' || m.origin === 'https://chatjimmy.ai' || m.origin === 'https://cj2api.keh5.workers.dev' || m.origin === 'https://text.pollinations.ai');
    assert.strictEqual(m.key, '');
    assert.strictEqual(app.isAllowedGrexModel(m), true);
  }
  assert.strictEqual(app.isAllowedGrexModel({origin:'https://worker.example',protocol:'legacy',key:'x',modelId:'private'}), false);
  assert.strictEqual(app.isAllowedGrexModel({origin:'https://api.grexlabs.in',protocol:'openai',key:'',modelId:'openai/gpt-4o'}), false, 'paid catalog models are not in the allowlist');
  assert.strictEqual(app.isAllowedGrexModel({origin:'https://api.grexlabs.in',protocol:'openai',key:'',modelId:'anthropic/claude-sonnet-5'}), false);
});

test('ChatJimmy native route stays constrained, maps messages, and strips its stats suffix', () => {
  const model = app.defaultModels.find(m => m.protocol === 'chatjimmy');
  assert.ok(model);
  assert.strictEqual(app.normalizeModel(model, 0).protocol, 'chatjimmy');
  assert.strictEqual(app.isAllowedGrexModel({...model, path:'/v1/chat/completions'}), false);
  assert.strictEqual(app.isAllowedGrexModel({...model, modelId:'paid-model'}), false);
  const req = app.chatJimmyRequest(model, 'hello', [{role:'assistant',content:'earlier'}]);
  assert.strictEqual(req.url, 'https://chatjimmy.ai/api/chat');
  const body = JSON.parse(req.init.body);
  assert.strictEqual(body.chatOptions.selectedModel, 'llama3.1-8B');
  assert.deepStrictEqual(body.messages.map(m => m.role), ['assistant','user']);
  const parsed = app.parseChatJimmyResponse('Answer text<|stats|>{"tokens":2}<|/stats|>');
  assert.strictEqual(parsed.choices[0].message.content, 'Answer text');
  const sse = app.parseChatJimmyResponse('data: {"choices":[{"delta":{"content":"Hi"}}]}\n\ndata: [DONE]');
  assert.strictEqual(sse.choices[0].message.content, 'Hi');
  assert.strictEqual(app.isChatCompletionModel(model), true);
});

test('CJ2API is a separate keyless mirror route mapped to the actual Llama model ID', () => {
  const mirror = app.defaultModels.find(m => m.origin === 'https://cj2api.keh5.workers.dev');
  assert.ok(mirror);
  assert.strictEqual(mirror.modelId, 'cj2api/llama3.1-8B');
  assert.strictEqual(mirror.apiModelId, 'llama3.1-8B');
  assert.strictEqual(app.isAllowedGrexModel(mirror), true);
  assert.strictEqual(app.normalizeModel(mirror, 0).apiModelId, 'llama3.1-8B');
  assert.strictEqual(app.isAllowedGrexModel({...mirror, apiModelId:'gpt-4o'}), false);
  assert.strictEqual(app.isAllowedGrexModel({...mirror, key:'filled'}), false);
  assert.strictEqual(app.isAllowedGrexModel({...mirror, origin:'https://evil.example'}), false);
});

test('renders health sections by model and preserves per-check connected state', () => {
  const html = app.healthSectionHtml({label:'Pages ASG',origin:'https://aaicl-flash.pages.dev'}, {
    ok:true, checks:[{id:'ai_chat',status:'connected',message:'ready'}]
  });
  assert.ok(html.includes('Pages ASG'));
  assert.ok(html.includes('مدل چت'));
  assert.ok(html.includes('connected'));
  assert.ok(html.includes('ready'));
});

// ---------------------------------------------------------------- tool protocol
test('identical tool calls with reordered JSON keys share a per-turn repeat signature', () => {
  const seen = Object.create(null);
  const first = app.recordToolCall(seen, {tool:'web_search',args:{query:'vendors',depth:2}});
  const second = app.recordToolCall(seen, {tool:'web_search',args:{depth:2,query:'vendors'}});
  const third = app.recordToolCall(seen, {tool:'ws_list',args:{query:'vendors',depth:2}});
  assert.strictEqual(first.repeated, false);
  assert.strictEqual(second.repeated, true);
  assert.strictEqual(second.count, 2);
  assert.strictEqual(third.repeated, false);
});

test('bracket-wrapped aaicl-tool directives from providers are parsed and stripped safely', () => {
  const response = '[aaicl-tool\n{"tool":"docx_to_pdf","args":{"path":"final.docx","outputPath":"final.pdf"}}]';
  assert.deepStrictEqual(app.parseToolBlocks(response), [{tool:'docx_to_pdf',args:{path:'final.docx',outputPath:'final.pdf'}}]);
  assert.strictEqual(app.stripToolBlocks('Before ' + response + ' After'), 'Before  After');
  assert.deepStrictEqual(app.parseToolBlocks('[aaicl-tool\n{"tool":"run_shell","args":{}}]'), []);
});

test('assistant tool/Bash claims without a successful app-tool record are not trusted as history', () => {
  assert.strictEqual(app.hasUnverifiedToolClaim({role:'assistant',content:'[aaicl-tool\\n{"tool":"docx_to_pdf"}]\\nفایل آماده شد',tools:[]}), true);
  assert.strictEqual(app.hasUnverifiedToolClaim({role:'assistant',content:'[aaicl-tool\\n{"tool":"docx_to_pdf"}]',tools:[{ok:true,label:'PDF ساخته شد'}]}), false);
  assert.strictEqual(app.hasUnverifiedToolClaim({role:'assistant',content:'سلام، حالت چطور است؟',tools:[]}), false);
});

test('workspace create/download follow-ups inherit only the nearest explicit document task', () => {
  const followup = 'نمیتونم دانلودش کنم ، در فضای کاری ایجادش کن';
  const history = [
    {role:'user',content:'فایل final.docx رو به پی دی اف تبدیل کن ، نسخه دقیق باشه'},
    {role:'assistant',content:'فایل آماده شد'},
    {role:'user',content:'تبدیلش کن'}
  ];
  const intent = app.workspaceToolIntentContext(followup, history);
  assert.ok(intent.includes('final.docx'));
  assert.strictEqual(app.needsWorkspaceTools(followup), true);
  assert.strictEqual(app.needsDocumentTools(intent), true);
  assert.strictEqual(app.canUseWorkspaceTool(intent, 'docx_to_pdf'), true);
  assert.strictEqual(app.workspaceToolIntentContext('What is Helsinki weather?', history), 'What is Helsinki weather?');
});

test('plain TOOL directives are parsed as known calls instead of displayed as answer text', () => {
  const calls = app.parseToolBlocks('deepseek-v4\nTOOL: ws_list {"path":"/","depth":2}');
  assert.strictEqual(calls.length, 1);
  assert.deepStrictEqual(calls[0], {tool:'ws_list',args:{path:'/',depth:2}});
  assert.deepStrictEqual(app.parseToolBlocks('TOOL: run_shell {"command":"id"}'), []);
});

test('diagnostic model specifications include protocol and IDs but never the key', () => {
  const spec = app.diagnosticModelSpec({label:'demo',origin:'https://provider.example',path:'/v1/chat/completions',protocol:'openai',modelId:'m1',apiModelId:'upstream-m1',key:'secret-value'}, 7);
  assert.strictEqual(spec.index, 7);
  assert.strictEqual(spec.protocol, 'openai');
  assert.strictEqual(spec.modelId, 'm1');
  assert.strictEqual(spec.apiModelId, 'upstream-m1');
  assert.strictEqual(spec.credentialConfigured, true);
  assert.strictEqual(spec.credentialValueOmitted, true);
  assert.strictEqual(Object.prototype.hasOwnProperty.call(spec, 'key'), false);
  assert.ok(!JSON.stringify(spec).includes('secret-value'));
});

test('model/app access snapshot distinguishes app-mediated workspace access from direct filesystem access', () => {
  const localAsk = 'چندتا فایل در فضای کاری داریم؟ فرمتشون چیه؟';
  const localPlan = app.classifySearchIntent(localAsk, 0);
  const localAccess = app.modelAppAccess(localAsk, localPlan, 'not-started');
  assert.strictEqual(localAccess.modelReceivesNativeToolSchema, true);
  assert.ok(localAccess.appToolProtocol.includes('dual-mode'));
  assert.strictEqual(localAccess.bashToolAvailable, true);
  assert.strictEqual(localAccess.bashToolDescribedInPrompt, true);
  assert.strictEqual(localAccess.workspaceDirectFilesystemAccessForModel, false);
  assert.strictEqual(localAccess.workspaceToolsDescribedInPrompt, true);
  assert.strictEqual(localAccess.workspaceInventoryFetchedByApp, true);
  assert.strictEqual(localAccess.workspaceScope, 'active clone only; user request authorizes tool use; path policy enforced');
  const generalAccess = app.modelAppAccess('سلام، خوبی؟', app.classifySearchIntent('سلام، خوبی؟', 4), 'not-started');
  // Checkpoint 41: tools are always offered/described (compact catalog), even
  // when this particular turn has no workspace intent.
  assert.strictEqual(generalAccess.workspaceToolsDescribedInPrompt, true);
  assert.strictEqual(generalAccess.workspaceScope, 'active clone only; user request authorizes tool use; path policy enforced');
});

test('Persian workspace inventory asks bypass web search and request workspace tools', () => {
  const query = 'چندتا فایل در فضای کاری داریم؟ فرمتشون چیه؟';
  assert.strictEqual(app.classifySearchIntent(query, 0).needed, false);
  assert.strictEqual(app.needsWorkspaceTools(query), true);
  assert.strictEqual(app.isWorkspaceInventoryQuestion(query), true);
  assert.strictEqual(app.canUseWorkspaceTool(query, 'ws_list'), true);
});

test('search planner is provider-independent for explicit, fresh, and local seller lookups', () => {
  const query = 'میتونی منابعی رو که ناودانی در مشهد میفروشن رو پیدا کنی';
  const explicit = app.classifySearchIntent(query, 12);
  assert.deepStrictEqual(explicit, {needed:true,required:true,reason:'explicit-search'});
  const local = app.classifySearchIntent('کجا در مشهد ناودانی میفروشن؟', 12);
  assert.deepStrictEqual(local, {needed:true,required:true,reason:'local-business-lookup'});
  assert.strictEqual(app.shouldPreSearch('قیمت امروز ورق در هلسینکی', 12), true);
  assert.strictEqual(app.classifySearchIntent('سلام، خوبی؟', 12).needed, false);
  assert.strictEqual(app.shouldPreSearch('Explain why the sky is blue', 0), true);
  assert.strictEqual(app.shouldPreSearch('Explain why the sky is blue', 12), false);
  assert.strictEqual(app.explicitWebSearchRequest('Find sources about Helsinki transit'), true);
});

test('search status is explicit in the system context and no longer advertises duplicate web_search', () => {
  const done = app.chatSystemContext('جستجو کن فروشندگان ناودانی مشهد', 'done');
  const failed = app.chatSystemContext('قیمت امروز ناودانی', 'failed');
  assert.ok(done.includes('قبلاً توسط خود اپ انجام شده'));
  assert.ok(done.includes('جستجو را تکرار نکن'));
  // Checkpoint 50: web_search stays advertised (always offered); the done-note
  // still forbids repeating the search, and the tool loop blocks repeats.
  assert.ok(done.includes('web_search'), 'web_search must stay advertised');
  assert.ok(failed.includes('ناموفق بود'));
  assert.ok(failed.includes('دوباره ابزار را صدا نزن'));
});

test('workspace tools are hidden for unrelated web research and included for explicit file requests', () => {
  const research = app.chatSystemContext('میتونی منابعی رو که ناودانی در مشهد میفروشن رو پیدا کنی');
  assert.ok(!research.includes('[قرارداد ابزار فضای کاری]'));
  assert.strictEqual(app.canUseWorkspaceTool('میتونی منابعی رو که ناودانی در مشهد میفروشن رو پیدا کنی','ws_list'), false);
  assert.strictEqual(app.shouldPreSearch('میتونی منابعی رو که ناودانی در مشهد میفروشن رو پیدا کنی', 1), true);
  const file = app.chatSystemContext('لطفاً یک فایل گزارش بساز');
  assert.ok(file.includes('[قرارداد ابزار فضای کاری]'));
  assert.strictEqual(app.canUseWorkspaceTool('لطفاً یک فایل گزارش بساز','ws_write'), true);
});

test('parses a fenced local tool block', () => {
  const text = 'باشه انجام می‌دهم.\n```aaicl-tool\n{"tool":"ws_write","args":{"path":"plan.md","content":"سلام"}}\n```';
  const calls = app.parseToolBlocks(text);
  assert.strictEqual(calls.length, 1);
  assert.strictEqual(calls[0].tool, 'ws_write');
  assert.strictEqual(calls[0].args.path, 'plan.md');
  assert.strictEqual(calls[0].args.content, 'سلام');
});

test('parses a real model answer captured from the live service', () => {
  const answer = '```aaicl-tool\n{"tool":"ws_list","args":{"dir":"."}}\n```';
  const calls = app.parseToolBlocks(answer);
  assert.strictEqual(calls.length, 1);
  assert.strictEqual(calls[0].tool, 'ws_list');
});

test('parses a nested JSON body with backticks inside content', () => {
  const text = '```aaiicl-tool\n```aaicl-tool\n{"tool":"ws_write","args":{"path":"a.js","content":"const x = `hi`;\\nconsole.log(x)"}}\n```';
  const calls = app.parseToolBlocks(text);
  assert.strictEqual(calls.length, 1);
  assert.strictEqual(calls[0].tool, 'ws_write');
  assert.ok(calls[0].args.content.indexOf('`hi`') >= 0);
});

test('parses generic JSON-fenced tool calls and removes them from visible text', () => {
  const text = '```json\n{\n  "tool": "ws_new_clone",\n  "args": {"name": "ws_new_clone"}\n}\n```';
  const calls = app.parseToolBlocks(text);
  assert.strictEqual(calls.length, 1);
  assert.strictEqual(calls[0].tool, 'ws_new_clone');
  assert.strictEqual(app.stripToolBlocks(text), '');
  assert.strictEqual(app.parseToolBlocks('```json\n{"tool":"not_a_real_tool","args":{}}\n```').length, 0);
});

test('tolerates a bare JSON object without a fence', () => {
  const text = 'حتماً. {"tool":"ws_mkdir","args":{"path":"notes"}}';
  const calls = app.parseToolBlocks(text);
  assert.strictEqual(calls.length, 1);
  assert.strictEqual(calls[0].tool, 'ws_mkdir');
});

test('ignores non-tool JSON and malformed blocks', () => {
  assert.strictEqual(app.parseToolBlocks('```json\n{"a":1}\n```').length, 0);
  assert.strictEqual(app.parseToolBlocks('```aaicl-tool\n{not json\n```').length, 0);
  assert.strictEqual(app.parseToolBlocks('').length, 0);
});

test('stripToolBlocks removes tool and result blocks from the answer', () => {
  const text = 'متن اول\n```aaicl-tool\n{"tool":"ws_list","args":{}}\n```\nمتن دوم\n```aaicl-result\n{"ok":true}\n```\n';
  const clean = app.stripToolBlocks(text);
  assert.ok(clean.indexOf('aaicl-tool') < 0);
  assert.ok(clean.indexOf('aaicl-result') < 0);
  assert.ok(clean.indexOf('متن اول') >= 0);
  assert.ok(clean.indexOf('متن دوم') >= 0);
});

// ---------------------------------------------------------------- failure classification
test('quota fallback exhaustively appends every untried model while preserving order', () => {
  const order = Array.from({length:8}, (_, i) => i);
  const added = app.appendModelFallbacks(order, 30, 2, true);
  assert.strictEqual(added, 22);
  assert.deepStrictEqual(order, Array.from({length:30}, (_, i) => i));
});

test('non-quota fallback remains bounded', () => {
  const order = [0];
  app.appendModelFallbacks(order, 30, 0, false);
  assert.deepStrictEqual(order, [0, 1, 2, 3, 4, 5]);
});

test('Cloudflare 1027 is a shared gateway daily cap, not an individual model quota', () => {
  const f = app.classifyFailure(429, 'error code: 1027');
  assert.strictEqual(f.kind, 'gateway-daily-cap');
  assert.match(f.message, /درگاه GrexLabs/);
});

test('Pollinations per-network FREE_LIMIT cools down for retry-after, not until UTC midnight', () => {
  const f = app.classifyFailure(402, '{"error":{"code":"FREE_LIMIT","message":"Free limit reached: 1 reply every 45 seconds per network. Retry after 34s"}}');
  assert.strictEqual(f.kind, 'capacity');
  assert.strictEqual(f.cooldownMs, 34000);
  assert.ok(f.message.includes('Pollinations'));
  const noRetry = app.classifyFailure(402, '{"error":{"code":"FREE_LIMIT","message":"Free limit reached"}}');
  assert.strictEqual(noRetry.cooldownMs, 45000);
});

test('429 with daily allocation text is a quota failure until UTC midnight', () => {
  const f = app.classifyFailure(429, '{"errors":[{"code":3036,"message":"you have used up your daily free allocation of 10,000 neurons"}]}');
  assert.strictEqual(f.kind, 'quota');
  assert.ok(f.cooldownMs > 5 * 60 * 1000, 'cooldown must be longer than five minutes');
});

test('429 with 3040 capacity text is a short capacity cooldown', () => {
  const f = app.classifyFailure(429, '{"errors":[{"code":3040,"message":"Capacity temporarily exceeded, please try again."}]}');
  assert.strictEqual(f.kind, 'capacity');
  assert.ok(f.cooldownMs <= 5 * 60 * 1000);
});

test('500/502/503 are server failures with a one minute cooldown', () => {
  assert.strictEqual(app.classifyFailure(500, '').kind, 'server');
  assert.strictEqual(app.classifyFailure(502, 'bad gateway').cooldownMs, 60000);
  assert.strictEqual(app.classifyFailure(503, '').kind, 'server');
});

test('401/403 are auth failures', () => {
  assert.strictEqual(app.classifyFailure(401, '{"error":"کلید API معتبر نیست."}').kind, 'auth');
  // a rejected key is reported as such, a plain access refusal keeps its own wording
  assert.strictEqual(app.classifyFailure(401, '{"error":"کلید API معتبر نیست."}').keyError, true);
  assert.strictEqual(app.classifyFailure(401, '{"error":"کلید API معتبر نیست."}').message, 'کلید دسترسی این مدل پذیرفته نشد.');
  assert.strictEqual(app.classifyFailure(403, '').keyError, false);
  assert.strictEqual(app.classifyFailure(403, '').kind, 'auth');
});

test('400 carries the upstream message and no cooldown', () => {
  const f = app.classifyFailure(400, '{"error":"message خالیه"}');
  assert.strictEqual(f.kind, 'bad-request');
  assert.strictEqual(f.cooldownMs, 0);
  assert.strictEqual(f.message, 'message خالیه');
});

// ---------------------------------------------------------------- model config normalisation
test('rejects insecure or incomplete model entries', () => {
  assert.strictEqual(app.normalizeModel({ origin: 'http://x.test', path: '/chat', key: 'k' }, 0), null);
  assert.strictEqual(app.normalizeModel({ origin: 'https://x.test', path: '', key: 'k' }, 0), null);
  assert.strictEqual(app.normalizeModel({ origin: 'https://x.test', path: '/chat', key: '' }, 0), null);
  assert.strictEqual(app.normalizeModel(null, 0), null);
});

test('normalises a valid model entry and adds a leading slash', () => {
  const m = app.normalizeModel({ origin: 'https://svc.example/', path: 'api/chat', key: 'secret' }, 2);
  assert.ok(m);
  assert.strictEqual(m.origin, 'https://svc.example');
  assert.strictEqual(m.path, '/api/chat');
  assert.strictEqual(m.label, '3');
});

// ---------------------------------------------------------------- markdown safety
test('markdown renderer escapes html from the model', () => {
  const out = app.renderMarkdown('<img src=x onerror=alert(1)> **bold**');
  assert.ok(out.html.indexOf('<img') < 0, 'raw html must be escaped');
  assert.ok(out.html.indexOf('&lt;img') >= 0);
  assert.ok(out.html.indexOf('<b>bold</b>') >= 0);
});

test('markdown renderer extracts fenced code blocks safely', () => {
  const out = app.renderMarkdown('متن\n```python\nprint("<hi>")\n```\nپایان');
  assert.strictEqual(out.codeBlocks.length, 1);
  assert.strictEqual(out.codeBlocks[0].lang, 'python');
  assert.strictEqual(out.codeBlocks[0].code, 'print("<hi>")');
  assert.ok(out.html.indexOf('print(&quot;&lt;hi&gt;&quot;)') >= 0);
  assert.ok(out.html.indexOf('&lt;hi&gt;') >= 0);
});

test('markdown renderer handles headings, lists and links', () => {
  const out = app.renderMarkdown('# عنوان\n- یک\n- دو\n\n[لینک](https://example.com)');
  assert.ok(out.html.indexOf('<h1>عنوان</h1>') >= 0);
  assert.ok(out.html.indexOf('<ul><li>یک</li><li>دو</li></ul>') >= 0);
  assert.ok(out.html.indexOf('href="https://example.com"') >= 0);
});

// ---------------------------------------------------------------- misc helpers
test('fmtBytes produces Persian digits', () => {
  assert.strictEqual(app.fmtBytes(900), '۹۰۰ ب');
  assert.ok(app.fmtBytes(2048).indexOf('ک‌ب') >= 0);
});

test('toolSummary reports success and failure states', () => {
  assert.ok(app.toolSummary({ tool: 'ws_write', ok: true, path: 'a.md', bytes: 120 }).indexOf('a.md') >= 0);
  assert.ok(app.toolSummary({ tool: 'ws_read', ok: false, error: 'فایل پیدا نشد.' }).indexOf('ناموفق') >= 0);
});


// ---------------------------------------------------------------- image pre-check guard
test('detects a genuine image request', () => {
  assert.strictEqual(app.wantsImageRequest('یک تصویر از غروب کنار دریا بساز'), true);
  assert.strictEqual(app.wantsImageRequest('draw me a cat please'), true);
  assert.strictEqual(app.wantsImageRequest('generate an image of a robot'), true);
});

test('does not treat ordinary text as an image request', () => {
  assert.strictEqual(app.wantsImageRequest('یک فایل plan.md بساز با سه مرحله'), false);
  assert.strictEqual(app.wantsImageRequest('ساختار پروژه را توضیح بده'), false);
  assert.strictEqual(app.wantsImageRequest(''), false);
});

test('neutralizer removes the server keyword pattern while keeping code fences intact', () => {
  const serverPattern = /(?:عکس|تصویر|نقاشی|طرح|پوستر)[\s\S]{0,80}?(?:بساز|بکش|تولید|ساخت|ایجاد)/i;
  const raw = '## مرحله ۱: طراحی طرح کسب‌وکار و ساخت فروشگاه اینترنتی';
  assert.ok(serverPattern.test(raw), 'fixture must trigger the server pattern');
  const clean = app.neutralizeImageTriggers(raw);
  assert.ok(!serverPattern.test(clean), 'neutralised text must not trigger the pattern');
  assert.ok(/ط[\u200c]?رح کسب[\u200c]*وکار/.test(clean), 'visible text must be preserved');

  const fenced = 'real request\n```python\nprint("image create draw")\n```';
  assert.ok(app.neutralizeImageTriggers(fenced).indexOf('```python\nprint("image create draw")\n```') >= 0);
});

test('a business-plan request is not hijacked into image generation', () => {
  // the service turns "طرح ... بساز" into a picture; this is a document request
  assert.strictEqual(app.wantsImageRequest('یک طرح کسب‌وکار بساز'), false);
  assert.strictEqual(app.wantsImageRequest('یک طرح کسب‌وکار بساز و تصویر جلد را هم درست کن'), false);
  assert.strictEqual(app.wantsImageRequest('تصویر گزارش فروش را بساز'), false);
  // a draw that names a subject is still an image request
  assert.strictEqual(app.wantsImageRequest('یک طرح از یک گربه بکش'), true);
  assert.strictEqual(app.wantsImageRequest('یک عکس از غروب دریا بساز'), true);
});

test('the image guard never changes a visible letter', () => {
  const raw = 'یک طرح کسب‌وکار بساز و تصویر جلد را هم درست کن';
  const visible = (t) => Array.from(t).filter((c) => !/[\u200c\u200b\s]/.test(c)).join('');
  assert.strictEqual(visible(app.neutralizeImageTriggers(raw)), visible(raw));
});

test('an edit request is recognised, a plain question is not', () => {
  assert.strictEqual(app.wantsImageEdit('پیش‌زمینه را عوض کن'), true);
  assert.strictEqual(app.wantsImageEdit('رنگ سیب را به سبز تغییر بده'), true);
  assert.strictEqual(app.wantsImageEdit('این تصویر را به یک گربه تبدیل کن'), true);
  assert.strictEqual(app.wantsImageEdit('change the background to blue'), true);
  assert.strictEqual(app.wantsImageEdit('این تصویر چه چیزی است؟'), false);
  assert.strictEqual(app.wantsImageEdit('این تصویر را توضیح بده.'), false);
  assert.strictEqual(app.wantsImageEdit('what is in this picture?'), false);
  assert.strictEqual(app.wantsImageEdit(''), false);
});

test('the edit prompt keeps the caption, adds the change and stays bounded', () => {
  const prompt = app.buildEditPrompt('A shiny red apple on a wooden table.', 'Change the background to a blue sky');
  assert.ok(prompt.includes('A shiny red apple'));
  assert.ok(prompt.includes('blue sky'));
  assert.ok(/Keep the same subject/.test(prompt));
  assert.ok(prompt.length < 2100);
  const long = app.buildEditPrompt('x'.repeat(5000), 'y'.repeat(5000));
  assert.ok(long.length < 2100, 'a huge caption must be trimmed');
});

test('image data urls and file names are parsed safely', () => {
  const p = app.dataUrlParts('data:image/png;base64,AAAA');
  assert.strictEqual(p.mime, 'image/png');
  assert.strictEqual(p.ext, 'png');
  assert.strictEqual(p.base64, 'AAAA');
  assert.strictEqual(app.dataUrlParts('nope'), null);
  assert.ok(/^image-\d{8}-\d{6}\.EXT$/.test(app.imageFileName('image')));
});

test('neutralizer strips English triggers outside code', () => {
  const out = app.neutralizeImageTriggers('please create a plan and generate notes');
  assert.ok(!/(?:create|generate)/i.test(out.replace(/[\u200b]/g, ' ')));
});


test('an echoed result block is never executed as a new tool call', () => {
  const echoed = '```aaicl-result\n{"tool":"ws_list","ok":true,"entries":[]}\n```\nفایل ساخته شد.';
  assert.strictEqual(app.parseToolBlocks(echoed).length, 0);
});

test('a raw tool object survives when it is surrounded by text', () => {
  const text = 'باشه. {"tool":"ws_mkdir","args":{"path":"notes"}} انجام شد.';
  const calls = app.parseToolBlocks(text);
  assert.strictEqual(calls.length, 1);
  assert.strictEqual(calls[0].args.path, 'notes');
});

test('parses the raw web_search tool JSON emitted by DeepSeek and GLM', () => {
  const text = '\n{\n  \"tool\": \"web_search\",\n  \"arguments\": {\"query\": \"قیمت ناودانی مشهد امروز\"}\n}';
  const calls = app.parseToolBlocks(text);
  assert.strictEqual(calls.length, 1);
  assert.strictEqual(calls[0].tool, 'web_search');
  assert.strictEqual(calls[0].args.query, 'قیمت ناودانی مشهد امروز');
});

test('image sources from remote JSON cannot break out of the src attribute', () => {
  const hostile = 'https://x.example/a.png" onerror="alert(document.title)';
  const html = '<img src="' + app.esc(hostile) + '" alt="">';
  assert.ok(!/<img[^>]*"\s+onerror=/.test(html), 'no injected attribute: ' + html);
  assert.ok(html.includes('&quot;'), 'quote is escaped');
  const source = fs.readFileSync(path.join(__dirname, '..', 'app', 'src', 'main', 'assets', 'web', 'app.js'), 'utf8');
  assert.ok(!/src="' \+ (image|edited\.image|res\.data\.image|payload\.dataUrl|imageDataUrl) \+ '"/.test(source), 'no raw image src concatenation remains');
});

test('file-write success claim without a successful write tool is flagged (live defect: edit claimed without tool)', () => {
  const claimOnly = { role: 'assistant', content: 'فایل notes.md را ویرایش کردم: عنوان را تغییر دادم.', toolRecords: [{ tool: 'ws_list', ok: true }] };
  assert.strictEqual(app.claimsUnperformedFileWrite(claimOnly), true);
  assert.strictEqual(app.hasUnverifiedToolClaim(claimOnly), true);
  const backed = { role: 'assistant', content: 'فایل notes.md را ساختم.', toolRecords: [{ tool: 'ws_write', ok: true }] };
  assert.strictEqual(app.claimsUnperformedFileWrite(backed), false);
  const failedWrite = { role: 'assistant', content: 'فایل notes.md را ساختم.', toolRecords: [{ tool: 'ws_write', ok: false }] };
  assert.strictEqual(app.claimsUnperformedFileWrite(failedWrite), true);
  const control = { role: 'assistant', content: 'تست نرم‌افزار مهم است چون خطاها را زودتر پیدا می‌کند.', toolRecords: [] };
  assert.strictEqual(app.claimsUnperformedFileWrite(control), false);
  const readOnly = { role: 'assistant', content: 'فایل notes.md را خواندم و فهرست فایل‌ها ساخته شد.', toolRecords: [{ tool: 'ws_read', ok: true }] };
  assert.strictEqual(app.claimsUnperformedFileWrite(readOnly), true, 'read-only tool does not back a write claim');
});

test('echoed internal history markers are stripped from displayed answers (live defect: APIAIFree control)', () => {
  const echoed = 'تست نرم‌افزار مهم است.\n[سابقهٔ واقعی اجرای ابزارهای تو]\n- bash: ناموفق/ردشده — هیچ sandbox.\n[پایان سابقه]\n';
  const clean = app.stripToolBlocks(echoed);
  assert.ok(!clean.includes('سابقهٔ واقعی'), 'history block removed: ' + clean);
  assert.ok(!clean.includes('پایان سابقه'));
  assert.ok(clean.includes('تست نرم‌افزار مهم است.'));
  const transcript = 'پاسخ.\n[اجرای واقعی Bash در sandbox ابری در همین نوبت]\n{"ok":true}\nپایان';
  const clean2 = app.stripToolBlocks(transcript);
  assert.ok(!clean2.includes('اجرای واقعی Bash'), clean2);
  assert.ok(clean2.includes('پاسخ.') && clean2.includes('پایان'));
});

test('ws_write is allowed for edit intent of a text file (live defect: edits denied as operation-does-not-match-user-intent)', () => {
  const edit = 'فایل notes.md را ویرایش کن: عنوان را به «خرید هفتگی (ویرایش‌شده)» تغییر بده و قلم «پنیر» را به آخر فهرست اضافه کن';
  assert.strictEqual(app.canUseWorkspaceTool(edit, 'ws_write'), true);
  const create = 'در فضای کاری یک فایل تازه به نام notes.md بساز';
  assert.strictEqual(app.canUseWorkspaceTool(create, 'ws_write'), true);
  const control = 'بدون ساختن یا تغییر هیچ فایلی: در یک جمله بگو تست نرم‌افزار چرا مهم است.';
  assert.strictEqual(app.canUseWorkspaceTool(control, 'ws_write'), false, 'no write without a file operation');
  assert.strictEqual(app.canUseWorkspaceTool('فایل notes.md را بخوان', 'ws_write'), false, 'read request does not open write');
});

test('app-generated transcript headers and result lines are stripped from answers (live defect: CJ2API leak)', () => {
  const leaked = 'جواب کوتاه.\n[اجرای واقعی ابزار docx_replace در فضای کاری]\n{"ok":true}\n[نتیجه ابزار] موفق\n[اجرای ابزار]\nدرخواست: {"tool":"ws_list","args":{}}\nنتیجه: {"ok":true,"total":0}\nپایان.';
  const clean = app.stripToolBlocks(leaked);
  assert.ok(!/اجرای واقعی ابزار|نتیجه ابزار|\[اجرای ابزار\]|درخواست:\s*\{|نتیجه:\s*\{/.test(clean), clean);
  assert.ok(clean.includes('جواب کوتاه.') && clean.includes('پایان.'));
});


// ---------------------------------------------------------- checkpoint 53
// On-device reports (2027-01-01): APIAIFree showed green on the status check
// while real completions got 403 'Access from this IP address is blocked';
// models stayed sidelined across app restarts; ChatJimmy answered file/code
// tasks in prose with zero tool blocks — even echoing app fallback notices
// stored as its own earlier 'assistant' speech.

test('CP53: an IP block is classified ip-blocked (60s), never a rejected key', () => {
  const ipBlock = JSON.stringify({ error: { message: 'Access from this IP address is blocked. Use the support form on the site if you think this is a mistake.' } });
  const f = app.classifyFailure(403, ipBlock);
  assert.strictEqual(f.kind, 'ip-blocked');
  assert.strictEqual(f.cooldownMs, 60000);
  assert.ok(!f.keyError);
  assert.ok(f.message.indexOf('IP') >= 0);
});

test('CP53: genuine 401 key failure and generic 403 stay auth failures', () => {
  const key = app.classifyFailure(401, '{"error":{"message":"Invalid API key provided"}}');
  assert.strictEqual(key.kind, 'auth');
  const generic = app.classifyFailure(403, '{"error":{"message":"Forbidden: insufficient permissions"}}');
  assert.strictEqual(generic.kind, 'auth');
});

test('CP53: Router.load at app open clears every persisted cooldown', () => {
  const R = app.Router;
  R.cooldown = { 0: Date.now() + 60000, 2: Date.now() + 120000 };
  R.lastKind = { 0: 'quota', 2: 'auth' };
  R.authFault = { 2: 'key' };
  R.load();
  assert.deepStrictEqual(R.cooldown, {});
  assert.deepStrictEqual(R.lastKind, {});
  assert.deepStrictEqual(R.authFault, {});
});

test('CP53: ChatJimmy history drops app fallback notices but keeps real turns', () => {
  const notice = 'انجام شد: APIAIFree · Free AI پاسخ قابل‌استفاده نداد یا در دسترس نبود؛ پاسخ از DeepSeek V4 گرفته شد.\n[سابقهٔ واقعی اجرای ابزارهای تو]\n- bash: موفق\n[پایان سابقه]';
  assert.strictEqual(app.isAppNoticeHistory(notice), true);
  assert.strictEqual(app.isAppNoticeHistory('انجام شد: فایل ساخته شد و تست پاس شد.'), false);
  const model = app.defaultModels.find((m) => m.protocol === 'chatjimmy');
  const req = app.chatJimmyRequest(model, 'x'.repeat(300), [
    { role: 'assistant', content: notice },
    { role: 'user', content: 'پیام قبلی کاربر' },
    { role: 'assistant', content: 'پاسخ واقعی قبلی مدل با استدلال کامل.' }
  ], { toolReminder: true });
  const body = JSON.parse(req.init.body);
  assert.ok(body.messages.every((m) => m.content.indexOf('انجام شد:') !== 0), 'app notice leaked into ChatJimmy history');
  assert.ok(body.messages.some((m) => m.content === 'پیام قبلی کاربر'));
  assert.ok(body.messages.some((m) => m.content === 'پاسخ واقعی قبلی مدل با استدلال کامل.'));
});

test('CP53: ChatJimmy tool reminder sits at the end, inside the 30000 cap, and never on a ping', () => {
  const model = app.defaultModels.find((m) => m.protocol === 'chatjimmy');
  const longReq = app.chatJimmyRequest(model, 'y'.repeat(40000), [], { toolReminder: true });
  const longBody = JSON.parse(longReq.init.body);
  const last = longBody.messages[longBody.messages.length - 1].content;
  assert.ok(last.length <= 30000, 'content exceeds cap: ' + last.length);
  assert.ok(last.endsWith('ادعا نکن.'), 'reminder must be the tail');
  assert.ok(last.indexOf('[دستور اجرایی همین نوبت]') >= 0);
  const pingReq = app.chatJimmyRequest(model, 'ping', [], { toolReminder: true });
  const pingBody = JSON.parse(pingReq.init.body);
  assert.strictEqual(pingBody.messages[pingBody.messages.length - 1].content, 'ping');
});

test('CP53: textual-tool nudge fires once for ChatJimmy prose on tool tasks only', () => {
  const base = { protocol: 'chatjimmy', nudged: false, pureReviewWithDigest: false, hasModelToolRecord: false, round: 1, maxRounds: 8, answer: 'در نرم‌افزار ورد از منوی Layout استفاده کنید.', intentText: 'فایل final.docx را ویرایش کن و تست بگیر' };
  assert.strictEqual(app.textualToolNudgeNeeded(base), true);
  assert.strictEqual(app.textualToolNudgeNeeded(Object.assign({}, base, { protocol: 'openai' })), false);
  assert.strictEqual(app.textualToolNudgeNeeded(Object.assign({}, base, { hasModelToolRecord: true })), false);
  assert.strictEqual(app.textualToolNudgeNeeded(Object.assign({}, base, { nudged: true })), false);
  assert.strictEqual(app.textualToolNudgeNeeded(Object.assign({}, base, { pureReviewWithDigest: true })), false);
  assert.strictEqual(app.textualToolNudgeNeeded(Object.assign({}, base, { answer: '   ' })), false);
  assert.strictEqual(app.textualToolNudgeNeeded(Object.assign({}, base, { round: 8 })), false);
  assert.strictEqual(app.textualToolNudgeNeeded(Object.assign({}, base, { intentText: 'سلام، خوبی؟' })), false);
});

console.log('\n' + passed + ' checks passed');

// ------------------------------------------------- checkpoint 53: real-answer probes
(async () => {
  const realFetch = global.fetch;
  let probePassed = 0;
  async function ptest(name, fn) {
    try { await fn(); probePassed++; console.log('  ok  ' + name); }
    catch (e) { console.error('FAIL  ' + name + '\n      ' + e.message); process.exitCode = 1; }
  }
  function fakeRes(status, bodyText) {
    return { ok: status >= 200 && status < 300, status: status, text: async () => bodyText };
  }
  const ipBlockBody = JSON.stringify({ error: { message: 'Access from this IP address is blocked. Use the support form on the site if you think this is a mistake.' } });
  const freeModel = { protocol: 'openai', origin: 'https://api.apiaifree.com', path: '/v1/chat/completions', modelId: 'free-ai', key: 'test-key', label: 'APIAIFree · Free AI' };

  await ptest('CP53 probe: green model list + 403 IP-blocked completion is NOT healthy', async () => {
    global.fetch = async (url) => String(url).endsWith('/v1/models')
      ? fakeRes(200, JSON.stringify({ data: [{ id: 'free-ai' }] }))
      : fakeRes(403, ipBlockBody);
    const r = await app.probeModelHealth(freeModel);
    assert.strictEqual(r.ok, false);
    assert.strictEqual(r.kind, 'ip-blocked');
    assert.strictEqual(r.status, 403);
    assert.ok(r.error.indexOf('IP') >= 0, r.error);
  });

  await ptest('CP53 probe: configured model missing from the list fails without a chat ping', async () => {
    let pinged = false;
    global.fetch = async (url) => {
      if (String(url).endsWith('/v1/models')) return fakeRes(200, JSON.stringify({ data: [{ id: 'someone-else' }] }));
      pinged = true;
      return fakeRes(200, '{}');
    };
    const r = await app.probeModelHealth(freeModel);
    assert.strictEqual(r.ok, false);
    assert.strictEqual(r.kind, 'model-missing');
    assert.ok(r.error.indexOf('free-ai') >= 0, r.error);
    assert.strictEqual(pinged, false, 'chat ping must not fire for a missing model');
  });

  await ptest('CP53 probe: listed model that really answers is healthy', async () => {
    global.fetch = async (url) => String(url).endsWith('/v1/models')
      ? fakeRes(200, JSON.stringify({ data: [{ id: 'free-ai' }] }))
      : fakeRes(200, JSON.stringify({ choices: [{ message: { role: 'assistant', content: 'pong' } }] }));
    const r = await app.probeModelHealth(freeModel);
    assert.strictEqual(r.ok, true, JSON.stringify(r));
    assert.ok(r.checks[0].message.indexOf('پاسخ واقعی') >= 0, r.checks[0].message);
  });

  await ptest('CP53 probe: ChatJimmy green health + blocked chat is NOT healthy; answering chat is', async () => {
    const cjModel = { protocol: 'chatjimmy', origin: 'https://chatjimmy.ai', path: '/api/chat', modelId: 'llama3.1-8B', label: 'ChatJimmy' };
    global.fetch = async (url) => String(url).endsWith('/api/health')
      ? fakeRes(200, JSON.stringify({ status: 'ok' }))
      : fakeRes(403, ipBlockBody);
    const blocked = await app.probeModelHealth(cjModel);
    assert.strictEqual(blocked.ok, false);
    assert.strictEqual(blocked.kind, 'ip-blocked');
    global.fetch = async (url) => String(url).endsWith('/api/health')
      ? fakeRes(200, JSON.stringify({ status: 'ok' }))
      : fakeRes(200, 'pong<|stats|>{"tokens":2}<|/stats|>');
    const healthy = await app.probeModelHealth(cjModel);
    assert.strictEqual(healthy.ok, true, JSON.stringify(healthy));
  });

  global.fetch = realFetch;
  console.log('\nCP53 probe checks passed: ' + probePassed);
})();
