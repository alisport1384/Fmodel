package com.aaicl.app;

import java.io.File;
import java.nio.file.Files;

/** Plain JVM checks for the workspace path rules (no Android imports). */
public class PathPolicyTest {

    private static int passed = 0;

    private static void check(String name, boolean condition) {
        if (!condition) throw new AssertionError("FAILED: " + name);
        passed++;
        System.out.println("  ok  " + name);
    }

    private static boolean rejectsRelativePath(File root, File target) {
        try {
            PathPolicy.relativePath(root, target);
            return false;
        } catch (PathPolicy.InvalidPathException e) {
            return true;
        }
    }

    private static void expectInvalid(String name, Runnable body) {
        try {
            body.run();
        } catch (PathPolicy.InvalidPathException e) {
            passed++;
            System.out.println("  ok  " + name);
            return;
        }
        throw new AssertionError("FAILED (expected rejection): " + name);
    }

    public static void main(String[] args) throws Exception {
        check("normalises a simple relative path", PathPolicy.normalize("notes/plan.md").equals("notes/plan.md"));
        check("collapses dot segments", PathPolicy.normalize("./notes//plan.md").equals("notes/plan.md"));
        check("keeps unicode names", PathPolicy.normalize("گزارش/متن.md").equals("گزارش/متن.md"));
        check("empty path is the workspace root", PathPolicy.normalize("").isEmpty());

        expectInvalid("rejects parent traversal", () -> PathPolicy.normalize("../secret.txt"));
        expectInvalid("rejects nested traversal", () -> PathPolicy.normalize("a/../../secret.txt"));
        expectInvalid("rejects absolute paths", () -> PathPolicy.normalize("/etc/passwd"));
        expectInvalid("rejects windows drive paths", () -> PathPolicy.normalize("C:/Windows/system32"));
        expectInvalid("rejects backslash escapes", () -> PathPolicy.normalize("a\\..\\..\\b"));
        expectInvalid("rejects null bytes", () -> PathPolicy.normalize("a\u0000b"));
        expectInvalid("rejects hidden dot files", () -> PathPolicy.normalize(".bashrc"));
        expectInvalid("rejects reserved device names", () -> PathPolicy.normalize("con.txt"));
        expectInvalid("rejects reserved device names in folders", () -> PathPolicy.normalize("lpt1/notes.md"));
        expectInvalid("rejects forbidden characters", () -> PathPolicy.normalize("bad|name.txt"));
        expectInvalid("rejects overly deep paths", () -> {
            StringBuilder deep = new StringBuilder();
            for (int i = 0; i < 20; i++) deep.append("d").append(i).append("/");
            PathPolicy.normalize(deep + "file.txt");
        });
        expectInvalid("rejects overly long names", () -> {
            StringBuilder longName = new StringBuilder();
            for (int i = 0; i < 120; i++) longName.append('a');
            PathPolicy.normalize(longName.toString());
        });

        // resolve() containment
        File root = Files.createTempDirectory("aaiicl-ws").toFile();
        File inside = PathPolicy.resolve(root, "notes/plan.md");
        check("resolve keeps files inside the workspace", inside.getCanonicalPath().startsWith(root.getCanonicalPath() + File.separator));
        check("resolve of empty path is the root itself", PathPolicy.resolve(root, "").getCanonicalPath().equals(root.getCanonicalPath()));
        File alias = new File(root.getParentFile(), root.getName() + "-alias");
        Files.createSymbolicLink(alias.toPath(), root.toPath());
        check("relative path compares canonical roots when workspace root is a symlink", PathPolicy.relativePath(alias, inside).equals("notes/plan.md"));
        check("relative path rejects targets outside the workspace", rejectsRelativePath(root, new File(root.getParentFile(), "outside.txt")));
        try {
            PathPolicy.resolve(root, "../outside.txt");
            throw new AssertionError("FAILED: traversal was accepted by resolve");
        } catch (PathPolicy.InvalidPathException e) {
            passed++;
            System.out.println("  ok  resolve rejects traversal");
        }

        // clone ids and names
        check("accepts a standard uuid", PathPolicy.isSafeCloneId("8f14e45f-ceea-467a-9c1e-0f0d0f0d0f0d"));
        check("rejects a non-uuid id", !PathPolicy.isSafeCloneId("../../etc"));
        check("rejects an empty id", !PathPolicy.isSafeCloneId(""));
        check("trims clone names", PathPolicy.validateCloneName("  پروژه من  ").equals("پروژه من"));
        expectInvalid("rejects empty clone names", () -> PathPolicy.validateCloneName("   "));
        expectInvalid("rejects overly long clone names", () -> {
            StringBuilder n = new StringBuilder();
            for (int i = 0; i < 80; i++) n.append('a');
            PathPolicy.validateCloneName(n.toString());
        });

        System.out.println("\n" + passed + " checks passed");
    }
}
