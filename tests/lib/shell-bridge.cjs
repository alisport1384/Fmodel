// Real shell bridge for the Node test harnesses (Checkpoint 45).
//
// The app talks to the device shell through `shell.run` / `shell.capabilities`
// on the native bridge. This module implements the same contract on top of a
// host shell with child_process, so the JavaScript layer can be exercised
// against *real execution* (real pipes, real files, real exit codes) instead of
// a canned string. It is a second, independent implementation of the host side;
// the Java implementation is covered by test/java/com/aaicl/app/ShellRunnerTest.
const { spawnSync, execFileSync } = require('child_process');
const fs = require('fs');
const os = require('os');
const path = require('path');

const MAX_SCRIPT = 60000;

const PROBE_UTILITIES = [
  'awk', 'sed', 'grep', 'egrep', 'fgrep', 'cut', 'sort', 'uniq', 'tr', 'wc', 'head', 'tail', 'cat', 'nl',
  'tac', 'rev', 'paste', 'join', 'fold', 'tee', 'split', 'comm', 'cmp', 'diff', 'patch', 'xxd', 'od',
  'strings', 'iconv', 'find', 'xargs', 'stat', 'ls', 'du', 'df', 'realpath', 'readlink', 'basename',
  'dirname', 'mkdir', 'rmdir', 'cp', 'mv', 'ln', 'touch', 'chmod', 'mktemp', 'tar', 'gzip', 'gunzip',
  'zcat', 'bzip2', 'base64', 'md5sum', 'sha1sum', 'sha256sum', 'cksum', 'seq', 'expr', 'printf', 'yes',
  'timeout', 'sleep', 'date', 'uname', 'id', 'whoami', 'env', 'printenv', 'nproc', 'ps', 'pgrep',
  'pkill', 'kill', 'nohup', 'setsid', 'time', 'file', 'which', 'truncate', 'sync', 'bc', 'shuf',
  'toybox', 'busybox'
];

let cachedShell = null;
function findShell() {
  if (cachedShell !== null) return cachedShell;
  const candidates = ['/system/bin/sh', '/bin/sh', '/usr/bin/sh', '/usr/local/bin/sh'];
  for (const candidate of candidates) {
    try {
      if (!fs.existsSync(candidate)) continue;
      const probe = spawnSync(candidate, ['-c', 'printf aaicl-shell-ok'], { encoding: 'utf8', timeout: 4000 });
      if (probe.status === 0 && String(probe.stdout || '').indexOf('aaicl-shell-ok') >= 0) {
        cachedShell = candidate;
        return cachedShell;
      }
    } catch (e) { /* try next */ }
  }
  cachedShell = '';
  return cachedShell;
}

function makeWorkdir(base) {
  const dir = base || fs.mkdtempSync(path.join(os.tmpdir(), 'aaicl-bridge-'));
  fs.mkdirSync(dir, { recursive: true });
  return dir;
}

function shellRun(params) {
  const p = params || {};
  const code = String(p.code == null ? '' : p.code);
  const workdir = makeWorkdir(p.workdir);
  const started = Date.now();
  if (!code.trim()) {
    return { ok: false, exitCode: -2, stdout: '', stderr: '', error: 'دستور Bash خالی است.', shell: '', timedOut: false, elapsedMs: 0 };
  }
  if (code.length > MAX_SCRIPT) {
    return { ok: false, exitCode: -2, stdout: '', stderr: '', error: 'اسکریپت Bash بیش از ' + MAX_SCRIPT + ' نویسه است.', shell: '', timedOut: false, elapsedMs: 0 };
  }
  const shell = findShell();
  if (!shell) {
    return { ok: false, exitCode: -2, spawnFailed: true, stdout: '', stderr: '', error: 'هیچ shell قابل اجرایی پیدا نشد.', shell: '', elapsedMs: Date.now() - started };
  }
  let cwd = workdir;
  if (p.cwd) {
    const rel = String(p.cwd).replace(/^\.\/+/, '').replace(/\/+$/, '');
    if (rel.split('/').indexOf('..') >= 0 || rel.startsWith('/') || rel.startsWith('~')) {
      return { ok: false, exitCode: -2, stdout: '', stderr: '', error: 'پوشهٔ اجرا باید نسبی و داخل فضای کاری باشد.', shell: shell, elapsedMs: Date.now() - started };
    }
    cwd = path.join(workdir, rel);
  }
  fs.mkdirSync(cwd, { recursive: true });

  const tmp = fs.mkdtempSync(path.join(cwd, '.aaicl-shell-'));
  const scriptFile = path.join(tmp, 'run.sh');
  fs.writeFileSync(scriptFile, code, 'utf8');

  const syntax = spawnSync(shell, ['-n', scriptFile], { encoding: 'utf8', timeout: 8000 });
  if (syntax.status !== 0) {
    const text = String(syntax.stdout || syntax.stderr || '').trim();
    fs.rmSync(tmp, { recursive: true, force: true });
    return {
      ok: false, syntaxError: true, exitCode: 2, stdout: '', stderr: text, shell: shell,
      error: 'خطای نگارشی اسکریپت: ' + (text.split('\n')[0] || 'unknown'),
      timedOut: false, elapsedMs: Date.now() - started
    };
  }

  const env = Object.assign({}, process.env, {
    PATH: process.env.PATH || '/usr/bin:/bin',
    HOME: cwd, PWD: cwd, TMPDIR: tmp, LANG: 'C.UTF-8', LC_ALL: 'C.UTF-8', AAICL_SANDBOX: '1', AAICL_WORKDIR: cwd
  }, p.env && typeof p.env === 'object' ? p.env : {});
  const timeout = Math.max(1000, Math.min(300000, Number(p.timeoutMs) || 45000));
  const res = spawnSync(shell, [scriptFile], {
    cwd: cwd, env: env, encoding: 'utf8', timeout: timeout, killSignal: 'SIGKILL',
    input: p.stdin != null ? String(p.stdin) : undefined, maxBuffer: 8 * 1024 * 1024
  });
  fs.rmSync(tmp, { recursive: true, force: true });

  const timedOut = !!(res.error && (res.error.code === 'ETIMEDOUT' || res.signal === 'SIGKILL'));
  const cap = Math.min(200000, Math.max(1024, Number(p.maxOutput) || 200000));
  let stdout = String(res.stdout == null ? '' : res.stdout);
  let stderr = String(res.stderr == null ? '' : res.stderr);
  const truncatedOut = stdout.length > cap;
  const truncatedErr = stderr.length > cap;
  if (truncatedOut) stdout = stdout.slice(0, cap);
  if (truncatedErr) stderr = stderr.slice(0, cap);
  const exitCode = timedOut ? -1 : (typeof res.status === 'number' ? res.status : -1);
  const ok = !timedOut && exitCode === 0;
  const utilities = [];
  stdout.split('\n').forEach(function (line) {
    const t = line.trim();
    if (t.indexOf('COMMAND:') === 0) {
      const name = t.slice(8).trim().toLowerCase();
      if (name && utilities.indexOf(name) < 0) utilities.push(name);
    }
  });
  return {
    ok: ok, stdout: stdout, stderr: stderr, exitCode: exitCode,
    timedOut: timedOut, truncatedOut: truncatedOut, truncatedErr: truncatedErr,
    syntaxError: false, spawnFailed: false, shell: shell, cwd: cwd,
    elapsedMs: Date.now() - started, utilities: utilities,
    error: timedOut ? ('زمان اجرا (' + timeout + 'ms) تمام شد و فرایند متوقف شد.') : (ok ? '' : ('Bash exit=' + exitCode)),
    runner: 'device-shell'
  };
}

function shellCapabilities(params) {
  const shell = findShell();
  if (!shell) return { ok: false, error: 'هیچ shell قابل اجرایی پیدا نشد.', utilities: [], missing: PROBE_UTILITIES.slice() };
  const script = 'for u in ' + PROBE_UTILITIES.join(' ') + '; do command -v "$u" >/dev/null 2>&1 && echo "COMMAND:$u"; done';
  const workdir = makeWorkdir(params && params.workdir);
  const res = spawnSync(shell, ['-c', script], { encoding: 'utf8', cwd: workdir, timeout: 20000 });
  const utilities = [];
  String(res.stdout || '').split('\n').forEach(function (line) {
    const t = line.trim();
    if (t.indexOf('COMMAND:') === 0) {
      const name = t.slice(8).trim().toLowerCase();
      if (name && utilities.indexOf(name) < 0) utilities.push(name);
    }
  });
  return {
    ok: true, shell: shell, utilities: utilities, sandboxWritable: true,
    missing: PROBE_UTILITIES.filter(function (u) { return utilities.indexOf(u) < 0; })
  };
}

/** Handles a bridge method, or returns undefined when it is not a shell method. */
function handle(method, params) {
  if (method === 'shell.run') return shellRun(params);
  if (method === 'shell.capabilities') return shellCapabilities(params);
  return undefined;
}

module.exports = { handle: handle, shellRun: shellRun, shellCapabilities: shellCapabilities, findShell: findShell, PROBE_UTILITIES: PROBE_UTILITIES };
