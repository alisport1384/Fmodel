package com.aaicl.app;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Real on-device shell executor (Checkpoint 45).
 *
 * <p>Why this class exists: the app used to reach Bash only through an optional
 * cloud runner, and the per-turn script it produced itself contained a handful
 * of utilities. Android ships a full toybox userland in /system/bin (150+
 * applets: awk, sed, grep, cut, sort, uniq, tr, wc, head, tail, find, xargs,
 * tar, gzip, base64, sha256sum, stat, seq, expr, printf, od, xxd, ...) and
 * /system/bin/sh (mksh below Android 6, toybox sh above). A normal, non-rooted
 * app may execute those read-only system binaries; the API 29+ W^X restriction
 * only covers app-writable files (app_data_file), not /system.</p>
 *
 * <p>Design constraints that shaped the code:</p>
 * <ul>
 *   <li>minSdk is 23, so {@code Process.waitFor(long, TimeUnit)},
 *       {@code Process.isAlive()} and {@code Process.destroyForcibly()} are all
 *       unavailable (they arrived in API 26) and would throw
 *       {@code NoSuchMethodError} on Android 6/7. Timeouts therefore poll
 *       {@code exitValue()}, and force-kill is attempted through reflection
 *       with a {@code destroy()} fallback.</li>
 *   <li>{@code File.canExecute()} reports the mode bits only and knows nothing
 *       about noexec mounts or SELinux, so a shell is accepted only after a real
 *       probe run.</li>
 *   <li>Killing the shell does not kill its children ({@code a | b}, {@code cmd &}),
 *       so a best-effort {@code pkill -P} follows the kill and the result says
 *       whether it was possible.</li>
 * </ul>
 *
 * <p>The class is deliberately free of android.* imports so the same code can be
 * compiled and exercised by the JVM test suite against a host shell.</p>
 */
public final class ShellRunner {

    public static final int MAX_SCRIPT_CHARS = 60000;
    public static final int MAX_OUTPUT_CHARS = 200000;
    public static final int MAX_STDIN_CHARS = 200000;
    public static final long MAX_TIMEOUT_MS = 300000L;
    public static final long MIN_TIMEOUT_MS = 1000L;

    /** Shell candidates, in order. First one that really executes wins. */
    public static final String[] SHELL_CANDIDATES = {
            "/system/bin/sh", "/bin/sh", "/usr/bin/sh", "/usr/local/bin/sh", "/system/xbin/sh"
    };

    public static final String DEFAULT_PATH = "/system/bin:/system/xbin:/vendor/bin:/product/bin:/bin:/usr/bin:/usr/local/bin";

    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final int READ_CHUNK = 8192;

    private ShellRunner() {
    }

    /** Outcome of one shell invocation. All fields are plain values. */
    public static final class Result {
        public String stdout = "";
        public String stderr = "";
        public String shell = "";
        public String cwd = "";
        public int exitCode = -1;
        public long elapsedMs = 0;
        public boolean timedOut = false;
        public boolean truncatedOut = false;
        public boolean truncatedErr = false;
        public boolean syntaxError = false;
        public boolean spawnFailed = false;
        public boolean childrenKilled = false;
        /** Checkpoint 51: a previous session state file was restored before this run. */
        public boolean sessionRestored = false;
        /** Checkpoint 51: this run saved its cwd/exported vars for the next session run. */
        public boolean sessionSaved = false;
        public String error = "";
        public String scriptPath = "";
        /** Utility names the shell found while probing ({@code command -v}). */
        public final List<String> utilities = new ArrayList<String>();
        public final List<String> shellCandidatesTried = new ArrayList<String>();
    }

    /**
     * Locates a working POSIX shell. A candidate counts as working only after a
     * real {@code -c} execution, because {@link File#canExecute()} lies under
     * noexec mounts and SELinux.
     */
    public static String findShell(String preferred) {
        List<String> candidates = new ArrayList<String>();
        if (preferred != null && preferred.trim().length() > 0) candidates.add(preferred.trim());
        for (String c : SHELL_CANDIDATES) if (!candidates.contains(c)) candidates.add(c);
        for (String candidate : candidates) {
            File f = new File(candidate);
            if (!f.isFile()) continue;
            if (probe(candidate)) return candidate;
        }
        return "";
    }

    private static boolean probe(String shell) {
        try {
            ProcessBuilder pb = new ProcessBuilder(shell, "-c", "printf aaicl-shell-ok");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder sb = new StringBuilder();
            drain(p.getInputStream(), sb, 4096, new boolean[1], 4000);
            int code = waitFor(p, 4000);
            return code == 0 && sb.toString().contains("aaicl-shell-ok");
        } catch (Exception e) {
            return false;
        }
    }

    public static Result run(File workDir, String script) {
        return run(workDir, script, 30000L, MAX_OUTPUT_CHARS, null, null, null);
    }

    /**
     * Executes {@code script} inside {@code workDir}.
     *
     * @param workDir   sandbox directory (created when missing); becomes cwd and HOME
     * @param script    POSIX sh script; may contain pipes, redirects, loops, functions, heredocs
     * @param timeoutMs wall-clock budget; the process tree is killed when it expires
     * @param maxOutput per-stream character cap
     * @param env       extra environment variables (validated keys, values &lt; 8192 chars)
     * @param stdin     text piped to the script's stdin (may be null)
     * @param shell     preferred shell path (null = autodetect)
     */
    public static Result run(File workDir, String script, long timeoutMs, int maxOutput,
                             Map<String, String> env, String stdin, String shell) {
        return run(workDir, script, timeoutMs, maxOutput, env, stdin, shell, false);
    }

    /**
     * Same as the 7-arg run, plus optional session persistence (checkpoint 51):
     * when {@code session} is true, the exported variables and working directory
     * left behind by the previous session run in the same workDir are restored
     * before the script starts, and this run's end state is saved for the next
     * one. A script that calls {@code exit} (or aborts under {@code set -e})
     * ends the run before the save epilogue, so the previous state survives.
     */
    public static Result run(File workDir, String script, long timeoutMs, int maxOutput,
                             Map<String, String> env, String stdin, String shell, boolean session) {
        Result r = new Result();
        long started = System.currentTimeMillis();
        String code = script == null ? "" : script;
        if (code.trim().isEmpty()) {
            r.error = "دستور Bash خالی است.";
            r.exitCode = -2;
            return r;
        }
        if (code.length() > MAX_SCRIPT_CHARS) {
            r.error = "اسکریپت Bash بیش از " + MAX_SCRIPT_CHARS + " نویسه است.";
            r.exitCode = -2;
            return r;
        }
        if (stdin != null && stdin.length() > MAX_STDIN_CHARS) {
            r.error = "ورودی استاندارد (stdin) بیش از " + MAX_STDIN_CHARS + " نویسه است.";
            r.exitCode = -2;
            return r;
        }
        long timeout = timeoutMs <= 0 ? 30000L : Math.min(MAX_TIMEOUT_MS, Math.max(MIN_TIMEOUT_MS, timeoutMs));
        int cap = maxOutput <= 0 ? MAX_OUTPUT_CHARS : Math.min(MAX_OUTPUT_CHARS, Math.max(1024, maxOutput));

        File dir = workDir == null ? new File(".") : workDir;
        if (!dir.isDirectory() && !dir.mkdirs()) {
            r.error = "پوشهٔ sandbox ساخته نشد.";
            r.spawnFailed = true;
            r.exitCode = -2;
            return r;
        }
        r.cwd = dir.getAbsolutePath();

        String shellPath = findShell(shell);
        if (shellPath.isEmpty()) {
            r.shellCandidatesTried.addAll(java.util.Arrays.asList(SHELL_CANDIDATES));
            r.error = "هیچ shell قابل اجرایی روی این دستگاه پیدا نشد.";
            r.spawnFailed = true;
            r.exitCode = -2;
            r.elapsedMs = System.currentTimeMillis() - started;
            return r;
        }
        r.shell = shellPath;

        File scriptFile = null;
        File tmpDir = new File(dir, ".aaicl-shell");
        try {
            if (!tmpDir.isDirectory() && !tmpDir.mkdirs()) throw new IOException("tmp dir");
            scriptFile = File.createTempFile("run-", ".sh", tmpDir);
            String codeToRun = code;
            File sessionEnv = null;
            File sessionCwd = null;
            if (session) {
                sessionEnv = new File(tmpDir, "session.env");
                sessionCwd = new File(tmpDir, "session.cwd");
                r.sessionRestored = sessionEnv.isFile() && sessionEnv.length() > 0;
                codeToRun = sessionPrelude(dir, sessionEnv, sessionCwd) + code
                        + "\n_aaicl_rc=$?\n{ pwd > " + shQuote(sessionCwd.getAbsolutePath())
                        + "; export -p > " + shQuote(sessionEnv.getAbsolutePath())
                        + "; } 2>/dev/null || true\nexit $_aaicl_rc\n";
            }
            writeFile(scriptFile, codeToRun);
            r.scriptPath = scriptFile.getName();

            // 1) Syntax pre-check: `sh -n` turns a broken script into a precise
            //    error instead of a half-executed mess.
            String syntax = syntaxCheck(shellPath, scriptFile, dir);
            if (syntax != null) {
                r.syntaxError = true;
                r.stderr = syntax;
                r.error = "خطای نگارشی اسکریپت: " + firstLine(syntax);
                r.exitCode = 2;
                r.elapsedMs = System.currentTimeMillis() - started;
                return r;
            }

            // 2) Real run.
            ProcessBuilder pb = new ProcessBuilder(shellPath, scriptFile.getAbsolutePath());
            pb.directory(dir);
            Map<String, String> pbEnv = pb.environment();
            pbEnv.clear();
            pbEnv.putAll(buildEnv(dir, shellPath, env));
            Process process;
            try {
                process = pb.start();
            } catch (Exception e) {
                r.spawnFailed = true;
                r.error = "اجرای shell ممکن نشد: " + String.valueOf(e.getMessage());
                r.exitCode = -2;
                r.elapsedMs = System.currentTimeMillis() - started;
                return r;
            }

            StringBuilder out = new StringBuilder();
            StringBuilder err = new StringBuilder();
            boolean[] outTrunc = new boolean[1];
            boolean[] errTrunc = new boolean[1];
            Thread tOut = startDrain(process.getInputStream(), out, cap, outTrunc);
            Thread tErr = startDrain(process.getErrorStream(), err, cap, errTrunc);
            // Stdin MUST be written from its own thread (checkpoint 49): a
            // large payload blocks once the pipe buffer fills if the script
            // never reads it, and a synchronous write would postpone the
            // timeout loop below forever — the deadline could never fire.
            Thread tIn = null;
            if (stdin != null && stdin.length() > 0) {
                final Process proc = process;
                final String payload = stdin;
                tIn = new Thread(() -> writeStdin(proc, payload));
                tIn.setDaemon(true);
                tIn.start();
            }

            long deadline = System.currentTimeMillis() + timeout;
            int exit = Integer.MIN_VALUE;
            while (true) {
                try {
                    exit = process.exitValue();
                    break;
                } catch (IllegalThreadStateException alive) {
                    if (System.currentTimeMillis() >= deadline) {
                        r.timedOut = true;
                        r.childrenKilled = killTree(process);
                        break;
                    }
                    try {
                        Thread.sleep(25L);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        killTree(process);
                        break;
                    }
                }
            }
            if (r.timedOut) exit = -1;
            if (tIn != null) join(tIn, 1500L);
            join(tOut, 1500L);
            join(tErr, 1500L);
            closeQuietly(process.getInputStream());
            closeQuietly(process.getErrorStream());
            closeQuietly(process.getOutputStream());

            r.stdout = out.toString();
            r.stderr = err.toString();
            r.truncatedOut = outTrunc[0];
            r.truncatedErr = errTrunc[0];
            r.exitCode = exit;
            r.elapsedMs = System.currentTimeMillis() - started;
            if (r.timedOut) {
                r.error = "زمان اجرا (" + timeout + "ms) تمام شد و فرایند متوقف شد.";
            }
            if (session && !r.timedOut && sessionCwd != null) {
                r.sessionSaved = sessionEnv != null && sessionEnv.isFile() && sessionEnv.length() > 0;
                String savedCwd = readSmallText(sessionCwd, 4096);
                if (savedCwd != null) {
                    String dirAbs = dir.getAbsolutePath();
                    savedCwd = savedCwd.trim();
                    if (savedCwd.equals(dirAbs) || savedCwd.startsWith(dirAbs + File.separator)) {
                        r.cwd = savedCwd;
                    }
                }
            }
            r.utilities.addAll(parseUtilities(r.stdout));
            return r;
        } catch (Exception e) {
            r.error = "خطای اجرای shell: " + String.valueOf(e.getMessage());
            r.spawnFailed = true;
            r.exitCode = r.exitCode == 0 ? -2 : r.exitCode;
            r.elapsedMs = System.currentTimeMillis() - started;
            return r;
        } finally {
            if (scriptFile != null) {
                try {
                    // keep the file when the caller may want to inspect it
                    scriptFile.deleteOnExit();
                    scriptFile.delete();
                } catch (Exception ignored) {
                    // best effort
                }
            }
        }
    }

    /** Runs the script and returns only stdout (convenience for callers/tests). */
    public static String runForStdout(File workDir, String script) {
        Result r = run(workDir, script);
        return r.stdout;
    }

    /** Reports which of {@code names} the shell can resolve, without executing them. */
    public static List<String> probeUtilities(String shellPath, List<String> names) {
        List<String> found = new ArrayList<String>();
        if (names == null || names.isEmpty()) return found;
        String shell = findShell(shellPath);
        if (shell.isEmpty()) return found;
        StringBuilder list = new StringBuilder();
        for (String n : names) {
            if (n == null) continue;
            String name = n.trim();
            if (name.isEmpty() || !name.matches("[A-Za-z0-9_.+-]{1,40}")) continue;
            list.append(name).append(' ');
        }
        if (list.length() == 0) return found;
        File tmp = new File(System.getProperty("java.io.tmpdir", "."));
        Result r = run(tmp, "for u in " + list.toString().trim() + "; do command -v \"$u\" >/dev/null 2>&1 && echo \"$u\"; done",
                15000L, 40000, null, null, shell);
        String[] lines = r.stdout.split("\n");
        for (String line : lines) {
            String name = line.trim();
            if (!name.isEmpty() && !found.contains(name)) found.add(name);
        }
        return found;
    }

    // --------------------------------------------------------------- internals

    static Map<String, String> buildEnv(File dir, String shellPath, Map<String, String> extra) {
        Map<String, String> env = new LinkedHashMap<String, String>();
        env.put("PATH", DEFAULT_PATH);
        env.put("HOME", dir.getAbsolutePath());
        env.put("PWD", dir.getAbsolutePath());
        env.put("TMPDIR", new File(dir, ".aaicl-shell").getAbsolutePath());
        env.put("TMP", new File(dir, ".aaicl-shell").getAbsolutePath());
        env.put("SHELL", shellPath);
        env.put("LANG", "C.UTF-8");
        env.put("LC_ALL", "C.UTF-8");
        env.put("TERM", "dumb");
        env.put("USER", "aaicl");
        env.put("LOGNAME", "aaicl");
        env.put("AAICL_SANDBOX", "1");
        env.put("AAICL_WORKDIR", dir.getAbsolutePath());
        if (extra != null) {
            for (Map.Entry<String, String> e : extra.entrySet()) {
                String key = e.getKey() == null ? "" : e.getKey().trim();
                String value = e.getValue() == null ? "" : e.getValue();
                if (!key.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) continue;
                if (value.length() > 8192) continue;
                if (key.indexOf('\0') >= 0 || value.indexOf('\0') >= 0) continue;
                env.put(key, value);
            }
        }
        return env;
    }

    private static String syntaxCheck(String shellPath, File scriptFile, File dir) {
        try {
            ProcessBuilder pb = new ProcessBuilder(shellPath, "-n", scriptFile.getAbsolutePath());
            pb.directory(dir);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            StringBuilder sb = new StringBuilder();
            drain(p.getInputStream(), sb, 8000, new boolean[1], 6000);
            int code = waitFor(p, 8000);
            if (code == 0) return null;
            String text = sb.toString().trim();
            return text.isEmpty() ? ("exit " + code) : text;
        } catch (Exception e) {
            // A shell without -n support is not a reason to refuse execution.
            return null;
        }
    }

    /**
     * Session restore prologue (checkpoint 51). The env file is written by the
     * shell's own {@code export -p}, so sourcing it reproduces exactly the
     * exported state the previous run left; the cwd file is honored only when
     * it points at or below this run's workDir (checked again on the shell side
     * so a stale or edited file can never move execution outside the sandbox).
     */
    private static String sessionPrelude(File dir, File sessionEnv, File sessionCwd) {
        String dirAbs = dir.getAbsolutePath();
        return "# aaicl session restore\n"
                + "if [ -f " + shQuote(sessionEnv.getAbsolutePath()) + " ]; then . "
                + shQuote(sessionEnv.getAbsolutePath()) + " 2>/dev/null || true; fi\n"
                + "if [ -f " + shQuote(sessionCwd.getAbsolutePath()) + " ]; then _aaicl_saved_cwd=$(cat "
                + shQuote(sessionCwd.getAbsolutePath()) + " 2>/dev/null); case \"$_aaicl_saved_cwd\" in "
                + shQuote(dirAbs) + "|" + shQuote(dirAbs) + "/*"
                + ") cd \"$_aaicl_saved_cwd\" 2>/dev/null || true;; esac; unset _aaicl_saved_cwd; fi\n";
    }

    private static String shQuote(String value) {
        return "'" + value.replace("'", "'\\''") + "'";
    }

    private static String readSmallText(File file, int maxChars) {
        if (file == null || !file.isFile()) return null;
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            FileInputStream in = new FileInputStream(file);
            try {
                byte[] buf = new byte[1024];
                int total = 0;
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > maxChars * 4) break;
                    out.write(buf, 0, n);
                }
            } finally {
                closeQuietly(in);
            }
            String text = new String(out.toByteArray(), UTF8);
            return text.length() > maxChars ? text.substring(0, maxChars) : text;
        } catch (Exception e) {
            return null;
        }
    }

    private static void writeFile(File target, String content) throws IOException {
        FileOutputStream fos = new FileOutputStream(target);
        try {
            fos.write(content.getBytes(UTF8));
            fos.flush();
        } finally {
            closeQuietly(fos);
        }
    }

    private static void writeStdin(Process process, String stdin) {
        Writer w = null;
        try {
            w = new OutputStreamWriter(process.getOutputStream(), UTF8);
            w.write(stdin);
            w.flush();
        } catch (Exception ignored) {
            // the script may have exited without reading stdin
        } finally {
            closeQuietly(w);
        }
    }

    private static Thread startDrain(final InputStream stream, final StringBuilder sink,
                                     final int cap, final boolean[] truncated) {
        Thread t = new Thread(() -> drain(stream, sink, cap, truncated, 0));
        t.setDaemon(true);
        t.start();
        return t;
    }

    /**
     * Reads until EOF (or until {@code limitMs} elapses when positive), keeping at
     * most {@code cap} chars but still counting the rest so truncation is exact.
     */
    private static void drain(InputStream stream, StringBuilder sink, int cap, boolean[] truncated, long limitMs) {
        BufferedReader reader = null;
        long deadline = limitMs > 0 ? System.currentTimeMillis() + limitMs : 0;
        try {
            reader = new BufferedReader(new InputStreamReader(stream, UTF8));
            char[] buf = new char[READ_CHUNK];
            int read;
            int kept = 0;
            while ((read = reader.read(buf)) != -1) {
                if (kept < cap) {
                    int take = Math.min(read, cap - kept);
                    sink.append(buf, 0, take);
                    kept += take;
                    if (take < read) truncated[0] = true;
                } else {
                    truncated[0] = true;
                }
                if (deadline > 0 && System.currentTimeMillis() > deadline) break;
            }
        } catch (Exception ignored) {
            // stream closed by a kill; whatever was read stays
        } finally {
            closeQuietly(reader);
        }
    }

    /** minSdk-23-safe bounded wait. */
    private static int waitFor(Process process, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (true) {
            try {
                return process.exitValue();
            } catch (IllegalThreadStateException alive) {
                if (System.currentTimeMillis() >= deadline) {
                    forceKill(process);
                    return -1;
                }
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    forceKill(process);
                    return -1;
                }
            }
        }
    }

    private static boolean killTree(Process process) {
        // Signal by pid FIRST (checkpoint 49): every Java-level destroy path
        // flushes stdin before signalling and can park on a full pipe while
        // the stdin writer is blocked (measured). A tiny killer shell signals
        // the whole tree directly — `pkill -P` for children, `kill -9` for the
        // shell itself — without touching this process's streams. Killing the
        // shell also closes the pipe read end, which releases any blocked
        // stdin writer with EPIPE instead of a hang.
        long pid = pidOf(process);
        boolean signalled = false;
        if (pid > 0) {
            String shell = findShell(null);
            if (!shell.isEmpty()) {
                try {
                    // STOP the shell first so it cannot run ahead and emit
                    // output (or spawn more) while its children are killed,
                    // then KILL the children, then KILL the shell itself.
                    ProcessBuilder pb = new ProcessBuilder(shell, "-c",
                            "kill -STOP " + pid + " 2>/dev/null; pkill -KILL -P " + pid
                                    + " 2>/dev/null; kill -9 " + pid + " 2>/dev/null; true");
                    Process p = pb.start();
                    waitFor(p, 2000);
                    signalled = true;
                } catch (Exception ignored) {
                    signalled = false;
                }
            }
        }
        forceKill(process);
        return signalled;
    }

    /** {@code Process.pid()} is API 26+, so the pid is read reflectively. */
    static long pidOf(Process process) {
        try {
            Object value = Process.class.getMethod("pid").invoke(process);
            if (value instanceof Number) return ((Number) value).longValue();
        } catch (Throwable ignored) {
            // API < 26 has no pid() at all; the field fallback below is the path.
        }
        try {
            java.lang.reflect.Field f = process.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            Object value = f.get(process);
            if (value instanceof Integer) return ((Integer) value).longValue();
            if (value instanceof Long) return ((Long) value).longValue();
        } catch (Throwable ignored) {
            // not a UNIXProcess, or the field name changed
        }
        return -1L;
    }

    private static boolean pollExited(Process process, long budgetMs) {
        long deadline = System.currentTimeMillis() + Math.max(0L, budgetMs);
        while (true) {
            try {
                process.exitValue();
                return true;
            } catch (IllegalThreadStateException alive) {
                if (System.currentTimeMillis() >= deadline) return false;
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            } catch (Exception ignored) {
                return true;
            }
        }
    }

    private static void tryDestroyForcibly(Process process) {
        // destroyForcibly() is API 26+: reflection keeps Android 6/7 from crashing
        // with NoSuchMethodError while still using SIGKILL where it exists.
        try {
            java.lang.reflect.Method m = Process.class.getMethod("destroyForcibly");
            m.invoke(process);
        } catch (Throwable ignored) {
            // fall back to destroy() only
        }
    }

    private static void forceKill(Process process) {
        // Checkpoint 49, measured on a real process tree: BOTH destroy() and
        // destroyForcibly() flush/close stdin before signalling
        // (ProcessImpl.destroyForcibly delegates to the same path), which
        // parks on the StreamEncoder lock while the stdin-writer thread is
        // blocked on a full pipe — the kill deadlocked until the grandchild
        // (`sleep 30`) exited on its own. killTree therefore signals by pid
        // first; this fallback runs every stream-touching attempt on a daemon
        // thread with a bounded join, so it can never park the caller. Every
        // wait is bounded; the method returns within ~3s no matter what.
        if (pollExited(process, 50)) return;
        Thread killer = new Thread(() -> {
            tryDestroyForcibly(process);
            if (!pollExited(process, 300)) {
                try {
                    process.destroy();
                } catch (Throwable ignored) {
                    // best effort
                }
            }
        });
        killer.setDaemon(true);
        killer.start();
        join(killer, 1500);
        pollExited(process, 1200);
    }

    private static void join(Thread t, long ms) {
        if (t == null) return;
        try {
            t.join(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Object closeable) {
        try {
            if (closeable instanceof java.io.Closeable) ((java.io.Closeable) closeable).close();
        } catch (Exception ignored) {
            // best effort
        }
    }

    private static String firstLine(String text) {
        String t = text == null ? "" : text.trim();
        int nl = t.indexOf('\n');
        String line = nl >= 0 ? t.substring(0, nl) : t;
        return line.length() > 300 ? line.substring(0, 300) : line;
    }

    /**
     * The probing protocol: scripts print {@code COMMAND:name} lines and the app
     * turns them into a capability list. Kept here so tests can assert on it.
     */
    public static List<String> parseUtilities(String stdout) {
        List<String> found = new ArrayList<String>();
        if (stdout == null || stdout.isEmpty()) return found;
        String[] lines = stdout.split("\n");
        for (String line : lines) {
            String t = line.trim();
            if (!t.startsWith("COMMAND:")) continue;
            String name = t.substring("COMMAND:".length()).trim();
            if (name.isEmpty() || name.length() > 40) continue;
            if (!name.matches("[A-Za-z0-9_.:+-]+")) continue;
            String key = name.toLowerCase(Locale.ROOT);
            if (!found.contains(key)) found.add(key);
        }
        return found;
    }
}
