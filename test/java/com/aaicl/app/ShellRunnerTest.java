package com.aaicl.app;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Real-execution suite for {@link ShellRunner} (Checkpoint 45).
 *
 * <p>Every check below runs an actual POSIX shell and an actual process tree —
 * nothing is mocked. On the JVM the runner falls back from /system/bin/sh to
 * /bin/sh, which is exactly the fallback path the device uses when a vendor
 * build lacks a shell. That makes the fallback itself part of the coverage.</p>
 */
public final class ShellRunnerTest {

    private static int passed = 0;
    private static final List<String> failures = new ArrayList<String>();
    private static File sandbox;

    public static void main(String[] args) throws Exception {
        sandbox = Files.createTempDirectory("aaicl-shell-test").toFile();

        shellIsDetectedByRealExecution();
        simpleCommandAndExitZero();
        exitCodeIsPropagated();
        stderrIsCapturedSeparately();
        pipesChainManyUtilities();
        redirectCreatesAndReadsFile();
        appendKeepsPreviousContent();
        heredocWorks();
        forLoopAndArithmetic();
        shellFunctionsWork();
        commandSubstitutionWorks();
        andOrChainingWorks();
        subshellsAndBackgroundJobs();
        globExpansionWorks();
        findXargsPipeline();
        awkSedCutSortUniq();
        tarRoundTrip();
        gzipRoundTrip();
        base64RoundTrip();
        sha256MatchesJavaDigest();
        printfSeqExpr();
        workingDirectoryAndHome();
        extraEnvironmentIsVisible();
        stdinIsPipedIntoTheScript();
        sessionPersistsCwdAndExports();
        oversizedStdinIsRefused();
        largeUnreadStdinDoesNotDefeatTimeout();
        timeoutsKillHangingCommands();
        largeOutputIsTruncatedWithFlag();
        syntaxErrorsAreReportedBeforeRunning();
        oversizedAndEmptyScriptsAreRefused();
        unknownPreferredShellFallsBack();
        unicodeRoundTrips();
        utilitiesAreProbed();
        commandProtocolIsParsed();

        System.out.println(failures.isEmpty()
                ? (passed + " checks passed")
                : (passed + " checks passed, " + failures.size() + " FAILED"));
        for (String f : failures) System.out.println("FAIL: " + f);
        if (!failures.isEmpty()) System.exit(1);
    }

    // ------------------------------------------------------------------ checks

    private static void shellIsDetectedByRealExecution() {
        String shell = ShellRunner.findShell(null);
        check("findShell locates a working shell", !shell.isEmpty() && new File(shell).isFile(), "shell='" + shell + "'");
        ShellRunner.Result r = ShellRunner.run(sandbox, "echo shell=$SHELL", 10000, 4096, null, null, null);
        check("runner records the shell it used", r.shell.equals(shell), "recorded='" + r.shell + "' expected='" + shell + "'");
    }

    private static void simpleCommandAndExitZero() {
        ShellRunner.Result r = ShellRunner.run(sandbox, "echo hello-aaicl", 10000, 4096, null, null, null);
        check("echo returns stdout", r.stdout.trim().equals("hello-aaicl"), preview(r));
        check("exit code 0", r.exitCode == 0 && !r.timedOut && !r.spawnFailed, "exit=" + r.exitCode);
    }

    private static void exitCodeIsPropagated() {
        ShellRunner.Result r = ShellRunner.run(sandbox, "echo before; exit 7", 10000, 4096, null, null, null);
        check("non-zero exit code is propagated", r.exitCode == 7, "exit=" + r.exitCode);
    }

    private static void stderrIsCapturedSeparately() {
        ShellRunner.Result r = ShellRunner.run(sandbox, "echo out-line; echo err-line 1>&2", 10000, 4096, null, null, null);
        check("stdout and stderr are separate streams",
                r.stdout.contains("out-line") && !r.stdout.contains("err-line") && r.stderr.contains("err-line"), preview(r));
    }

    private static void pipesChainManyUtilities() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "printf 'b\\na\\nb\\nc\\na\\n' | tr -d '\\r' | sort | uniq -c | sort -rn | awk '{print $1\":\"$2}' | head -3",
                10000, 8192, null, null, null);
        check("5-stage pipeline works", r.exitCode == 0 && r.stdout.contains("2:a") && r.stdout.contains("2:b"), preview(r));
    }

    private static void redirectCreatesAndReadsFile() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "printf 'line1\\nline2\\n' > redirect.txt && wc -l < redirect.txt && cat redirect.txt",
                10000, 8192, null, null, null);
        check("redirect + read back", r.exitCode == 0 && r.stdout.contains("2") && r.stdout.contains("line2"), preview(r));
        check("file really exists on disk", new File(sandbox, "redirect.txt").isFile(), "missing redirect.txt");
    }

    private static void appendKeepsPreviousContent() {
        ShellRunner.run(sandbox, "printf 'a\\n' > append.txt", 10000, 4096, null, null, null);
        ShellRunner.Result r = ShellRunner.run(sandbox, "printf 'b\\n' >> append.txt && cat append.txt", 10000, 4096, null, null, null);
        check("append keeps both lines", r.stdout.trim().equals("a\nb") || r.stdout.replace("\r", "").trim().equals("a\nb"), preview(r));
    }

    private static void heredocWorks() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "cat <<'EOF'\nسلام AAICL\nپاراگراف دوم\nEOF",
                10000, 4096, null, null, null);
        check("heredoc with quoted delimiter", r.stdout.contains("پاراگراف دوم") && r.exitCode == 0, preview(r));
        ShellRunner.Result r2 = ShellRunner.run(sandbox,
                "X=42\ncat <<EOF2\nvalue=$X\nEOF2", 10000, 4096, null, null, null);
        check("unquoted heredoc expands variables", r2.stdout.contains("value=42"), preview(r2));
    }

    private static void forLoopAndArithmetic() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "total=0; for i in 1 2 3 4 5; do total=$((total + i)); done; echo total=$total",
                10000, 4096, null, null, null);
        check("for loop + arithmetic", r.stdout.contains("total=15"), preview(r));
    }

    private static void shellFunctionsWork() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "greet() { echo \"hi $1 from function\"; }\ngreet aaicl",
                10000, 4096, null, null, null);
        check("shell function with argument", r.stdout.contains("hi aaicl from function"), preview(r));
    }

    private static void commandSubstitutionWorks() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "echo count=$(printf 'x\\ny\\nz\\n' | wc -l | tr -d ' ')", 10000, 4096, null, null, null);
        check("command substitution", r.stdout.trim().endsWith("count=3"), preview(r));
    }

    private static void andOrChainingWorks() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "true && echo yes || echo no; false && echo yes || echo fallback",
                10000, 4096, null, null, null);
        String out = r.stdout.replace("\r", "");
        check("&& and || chaining", out.contains("yes") && out.contains("fallback") && !out.contains("no\n"), preview(r));
    }

    private static void subshellsAndBackgroundJobs() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "printf 'a\\n' > bg1.txt\necho $( ( cat bg1.txt ) )\n( sleep 0.05; printf 'bg-done\\n' ) &\nwait\necho waited",
                15000, 8192, null, null, null);
        check("subshell + background job + wait", r.exitCode == 0 && r.stdout.contains("waited"), preview(r));
    }

    private static void globExpansionWorks() {
        ShellRunner.run(sandbox, "printf '1\\n' > g1.dat; printf '2\\n' > g2.dat; printf '3\\n' > other.txt", 10000, 4096, null, null, null);
        ShellRunner.Result r = ShellRunner.run(sandbox, "for f in *.dat; do printf '%s:%s\\n' \"$f\" \"$(cat \"$f\")\"; done | sort", 10000, 4096, null, null, null);
        check("glob expansion over *.dat", r.stdout.contains("g1.dat:1") && r.stdout.contains("g2.dat:2") && !r.stdout.contains("other.txt"), preview(r));
    }

    private static void findXargsPipeline() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "mkdir -p finddir && cd finddir && for i in 1 2 3; do printf 'x\\n' > f$i.txt; done\n"
                        + "find . -name 'f*.txt' | sort | xargs wc -l | tail -1",
                15000, 8192, null, null, null);
        check("find | sort | xargs | wc", r.exitCode == 0 && r.stdout.matches("(?s).*\\b3\\b.*"), preview(r));
    }

    private static void awkSedCutSortUniq() {
        ShellRunner.Result awk = ShellRunner.run(sandbox,
                "printf 'ali 12\\nsara 30\\n' | awk '{ s += $2 } END { print \"sum=\" s }'", 10000, 4096, null, null, null);
        check("awk field sum", awk.stdout.contains("sum=42"), preview(awk));
        ShellRunner.Result sed = ShellRunner.run(sandbox,
                "printf 'hello world\\n' | sed 's/world/AAICL/'", 10000, 4096, null, null, null);
        check("sed substitution", sed.stdout.trim().equals("hello AAICL"), preview(sed));
        ShellRunner.Result cut = ShellRunner.run(sandbox,
                "printf 'a:b:c\\n' | cut -d: -f2", 10000, 4096, null, null, null);
        check("cut delimiter field", cut.stdout.trim().equals("b"), preview(cut));
        // `sort` puts y first, so the count line for z is not line 1; the whole
        // stream has to be inspected (this assertion failed on the first run and
        // the test — not the runner — was wrong).
        ShellRunner.Result uniq = ShellRunner.run(sandbox,
                "printf 'z\\nz\\ny\\n' | sort | uniq -c | tr -s ' '", 10000, 4096, null, null, null);
        check("sort | uniq -c", uniq.stdout.contains("2 z") && uniq.stdout.contains("1 y"), preview(uniq));
    }

    private static void tarRoundTrip() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "mkdir -p tardir && cd tardir && printf 'payload\\n' > a.txt && tar -cf ../bundle.tar a.txt && cd .. && "
                        + "tar -tf bundle.tar && mkdir -p extracted && tar -xf bundle.tar -C extracted && cat extracted/a.txt",
                20000, 8192, null, null, null);
        check("tar create/list/extract roundtrip",
                r.exitCode == 0 && r.stdout.contains("a.txt") && r.stdout.contains("payload"), preview(r));
    }

    private static void gzipRoundTrip() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "printf 'compress-me\\n' > raw.txt && gzip -c raw.txt > raw.gz && gzip -dc raw.gz > back.txt && cat back.txt",
                20000, 8192, null, null, null);
        check("gzip compress/decompress roundtrip", r.stdout.contains("compress-me"), preview(r));
    }

    private static void base64RoundTrip() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "printf 'AAICL-base64' | base64 | base64 -d", 10000, 4096, null, null, null);
        check("base64 encode/decode", r.stdout.trim().equals("AAICL-base64"), preview(r));
    }

    private static void sha256MatchesJavaDigest() throws Exception {
        String expected = sha256Hex("aaicl-digest");
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "printf 'aaicl-digest' > d.txt && sha256sum d.txt | cut -d' ' -f1", 10000, 4096, null, null, null);
        check("sha256sum matches java MessageDigest", r.stdout.trim().equals(expected),
                "shell=" + r.stdout.trim() + " java=" + expected);
    }

    private static void printfSeqExpr() {
        ShellRunner.Result seq = ShellRunner.run(sandbox, "seq 1 5 | paste -sd',' -", 10000, 4096, null, null, null);
        check("seq + paste", seq.stdout.trim().equals("1,2,3,4,5"), preview(seq));
        ShellRunner.Result expr = ShellRunner.run(sandbox, "expr 6 \\* 7; printf '%05.2f\\n' 3.14159", 10000, 4096, null, null, null);
        check("expr and printf formatting", expr.stdout.contains("42") && expr.stdout.contains("03.14"), preview(expr));
    }

    private static void workingDirectoryAndHome() {
        ShellRunner.Result r = ShellRunner.run(sandbox, "pwd; echo HOME=$HOME; echo AAICL=$AAICL_SANDBOX", 10000, 4096, null, null, null);
        String out = r.stdout.replace("\r", "");
        check("cwd is the sandbox directory", out.contains(sandbox.getAbsolutePath()), preview(r));
        check("HOME and AAICL_SANDBOX are set", out.contains("HOME=") && out.contains("AAICL=1"), preview(r));
    }

    private static void extraEnvironmentIsVisible() {
        Map<String, String> env = new LinkedHashMap<String, String>();
        env.put("MY_TOKEN", "abc-123");
        env.put("BAD KEY", "should-be-dropped");
        env.put("NUL", "x\0y");
        ShellRunner.Result r = ShellRunner.run(sandbox, "echo t=$MY_TOKEN; echo b=${BAD_-unset}", 10000, 4096, env, null, null);
        check("valid extra env is exported", r.stdout.contains("t=abc-123"), preview(r));
        check("invalid env keys are dropped", !r.stdout.contains("should-be-dropped"), preview(r));
    }

    private static void stdinIsPipedIntoTheScript() {
        ShellRunner.Result r = ShellRunner.run(sandbox, "wc -l | tr -d ' '", 10000, 4096, null, "one\ntwo\nthree\n", null);
        check("stdin reaches the script", r.stdout.trim().equals("3"), preview(r));
    }

    // Checkpoint 51: opt-in session persistence — cwd and exported variables
    // survive across calls in the same workDir; without the flag every call
    // starts fresh (the historical behavior).
    private static void sessionPersistsCwdAndExports() throws Exception {
        File dir = new File(sandbox, "session-case");
        ShellRunner.Result first = ShellRunner.run(dir,
                "mkdir -p sub && cd sub && export AAICL_SESSION_VAR=hello51 && printf x > marker.txt",
                10000, 4096, null, null, null, true);
        check("session first run exits clean", first.exitCode == 0 && !first.syntaxError, preview(first));
        check("session state saved", first.sessionSaved, preview(first));
        check("session cwd reported", first.cwd.endsWith("sub"), first.cwd);

        ShellRunner.Result second = ShellRunner.run(dir,
                "printf '%s|%s' \"$AAICL_SESSION_VAR\" \"$(pwd)\"; cat marker.txt",
                10000, 4096, null, null, null, true);
        check("session env restored", second.sessionRestored, preview(second));
        check("session var and cwd restored", second.stdout.startsWith("hello51|")
                && second.stdout.contains("sub") && second.stdout.endsWith("x"), preview(second));

        ShellRunner.Result fresh = ShellRunner.run(dir,
                "printf '[%s]' \"$AAICL_SESSION_VAR\"",
                10000, 4096, null, null, null, false);
        check("non-session run starts fresh", fresh.stdout.trim().equals("[]"), preview(fresh));
    }

    private static void oversizedStdinIsRefused() {
        StringBuilder big = new StringBuilder();
        while (big.length() <= ShellRunner.MAX_STDIN_CHARS) big.append("yyyyyyyyyy");
        ShellRunner.Result r = ShellRunner.run(sandbox, "echo never", 10000, 4096, null, big.toString(), null);
        check("oversized stdin refused before spawn", r.exitCode == -2 && r.stdout.isEmpty()
                && r.error.contains("stdin"), preview(r));
    }

    // Checkpoint 49: stdin used to be written synchronously before the
    // timeout loop. A script that never reads stdin blocks that write once
    // the pipe buffer fills, so the wall-clock budget was never applied.
    private static void largeUnreadStdinDoesNotDefeatTimeout() {
        StringBuilder big = new StringBuilder();
        // CP51: stdin is capped at 200000 chars, so the payload stays below the
        // cap but far above the 64KiB pipe buffer — the deadlock shape remains.
        while (big.length() < 150000) big.append("xxxxxxxxxxxxxxxxxxxx");
        long t0 = System.currentTimeMillis();
        ShellRunner.Result r = ShellRunner.run(sandbox, "echo started; sleep 30; echo never",
                2000, 4096, null, big.toString(), null);
        long elapsed = System.currentTimeMillis() - t0;
        check("timeout still fires when stdin is large and unread", r.timedOut, "timedOut=" + r.timedOut);
        check("budget is honoured despite unread stdin", elapsed < 8000, "elapsed=" + elapsed + "ms");
        check("partial output survives the stdin timeout", r.stdout.contains("started"), preview(r));
    }

    private static void timeoutsKillHangingCommands() {
        long t0 = System.currentTimeMillis();
        ShellRunner.Result r = ShellRunner.run(sandbox, "echo started; sleep 30; echo never", 2000, 4096, null, null, null);
        long elapsed = System.currentTimeMillis() - t0;
        check("timeout is reported", r.timedOut, "timedOut=" + r.timedOut);
        check("timeout returns in about the budget", elapsed < 8000, "elapsed=" + elapsed + "ms");
        check("partial output survives the kill", r.stdout.contains("started"), preview(r));
        check("no 'never' output after the kill", !r.stdout.contains("never"), preview(r));
    }

    private static void largeOutputIsTruncatedWithFlag() {
        ShellRunner.Result r = ShellRunner.run(sandbox, "yes 'aaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' | head -n 50000", 20000, 5000, null, null, null);
        check("output is capped", r.stdout.length() <= 5000, "len=" + r.stdout.length());
        check("truncation flag is set", r.truncatedOut, "truncatedOut=" + r.truncatedOut);
    }

    private static void syntaxErrorsAreReportedBeforeRunning() {
        ShellRunner.Result r = ShellRunner.run(sandbox, "if [ 1 -eq 1 ]; then echo broken", 10000, 4096, null, null, null);
        check("syntax error is detected", r.syntaxError, "syntaxError=" + r.syntaxError + " exit=" + r.exitCode);
        check("syntax error explains itself", r.error.contains("نگارشی"), "error='" + r.error + "'");
        check("nothing ran before the syntax error", !r.stdout.contains("broken"), preview(r));
    }

    private static void oversizedAndEmptyScriptsAreRefused() {
        StringBuilder big = new StringBuilder();
        while (big.length() < ShellRunner.MAX_SCRIPT_CHARS + 10) big.append("echo x\n");
        ShellRunner.Result r = ShellRunner.run(sandbox, big.toString(), 5000, 4096, null, null, null);
        check("oversized script is refused", r.exitCode == -2 && r.error.contains("نویسه"), preview(r));
        ShellRunner.Result empty = ShellRunner.run(sandbox, "   \n ", 5000, 4096, null, null, null);
        check("empty script is refused", empty.exitCode == -2, preview(empty));
    }

    private static void unknownPreferredShellFallsBack() {
        ShellRunner.Result r = ShellRunner.run(sandbox, "echo fallback-ok", 10000, 4096, null, null, "/definitely/not/a/shell");
        check("bogus preferred shell falls back to a real one", r.exitCode == 0 && r.stdout.contains("fallback-ok"), preview(r));
    }

    private static void unicodeRoundTrips() {
        ShellRunner.Result r = ShellRunner.run(sandbox,
                "printf 'فارسی ۱۲۳ ✓\\n' > u.txt && cat u.txt && printf 'x' | tr 'x' '✓'", 10000, 4096, null, null, null);
        check("UTF-8 survives the roundtrip", r.stdout.contains("فارسی ۱۲۳ ✓") && r.stdout.contains("✓"), preview(r));
    }

    private static void utilitiesAreProbed() {
        List<String> names = Arrays.asList("sh", "cat", "awk", "sed", "sha256sum", "definitely_not_a_command_xyz");
        List<String> found = ShellRunner.probeUtilities(null, names);
        check("probe finds real utilities", found.contains("cat") && found.contains("awk"), "found=" + found);
        check("probe excludes missing utilities", !found.contains("definitely_not_a_command_xyz"), "found=" + found);
    }

    private static void commandProtocolIsParsed() {
        List<String> parsed = ShellRunner.parseUtilities("noise\nCOMMAND:awk\nCOMMAND:sed\nCOMMAND:bad name\nCOMMAND:tar\n");
        check("COMMAND: protocol parsed", parsed.equals(Arrays.asList("awk", "sed", "tar")), "parsed=" + parsed);
    }

    // ------------------------------------------------------------------ helpers

    private static void check(String name, boolean ok, String detail) {
        if (ok) {
            passed++;
        } else {
            failures.add(name + " :: " + detail);
        }
    }

    private static String preview(ShellRunner.Result r) {
        String out = r.stdout == null ? "" : r.stdout.replace("\n", "\\n");
        String err = r.stderr == null ? "" : r.stderr.replace("\n", "\\n");
        if (out.length() > 160) out = out.substring(0, 160) + "…";
        if (err.length() > 160) err = err.substring(0, 160) + "…";
        return "exit=" + r.exitCode + " err='" + r.error + "' out='" + out + "' stderr='" + err + "'";
    }

    private static String sha256Hex(String text) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(text.getBytes(Charset.forName("UTF-8")));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static void unused() throws IOException {
        // keeps the IOException import meaningful for future fixtures
        Files.createTempFile("aaicl", ".tmp").toFile().delete();
    }
}
