package com.aaicl.app;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Pure-Java path rules for a clone workspace. Kept free of Android imports so it
 * can be compiled and exercised on a desktop JVM.
 */
public final class PathPolicy {

    public static final int MAX_PATH_CHARS = 400;
    public static final int MAX_SEGMENTS = 12;
    public static final int MAX_SEGMENT_CHARS = 96;
    public static final int MAX_CLONE_NAME_CHARS = 60;

    private static final Set<String> RESERVED = new HashSet<>(Arrays.asList(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    ));

    private static final String FORBIDDEN_CHARS = "<>:\"|?*\\";

    public static final class InvalidPathException extends IllegalArgumentException {
        public InvalidPathException(String message) {
            super(message);
        }
    }

    private PathPolicy() {
    }

    /**
     * Normalise a workspace-relative path. Returns "" for the workspace root.
     * Throws InvalidPathException for anything that could escape the workspace or
     * is not a sane file name.
     */
    public static String normalize(String raw) {
        if (raw == null) return "";
        String value = raw.trim();
        if (value.isEmpty()) return "";
        if (value.length() > MAX_PATH_CHARS) throw new InvalidPathException("مسیر بیش از حد طولانی است.");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c == 0x7f) throw new InvalidPathException("مسیر شامل کاراکتر کنترلی است.");
        }
        value = value.replace('\\', '/');
        if (value.startsWith("/") || value.startsWith("~")) {
            throw new InvalidPathException("مسیر باید نسبی و داخل همین فضای کاری باشد.");
        }
        if (value.length() >= 2 && value.charAt(1) == ':') {
            throw new InvalidPathException("مسیر باید نسبی و داخل همین فضای کاری باشد.");
        }
        String[] parts = value.split("/");
        List<String> segments = new ArrayList<>();
        for (String part : parts) {
            String segment = part.trim();
            if (segment.isEmpty() || segment.equals(".")) continue;
            if (segment.equals("..")) throw new InvalidPathException("مسیر نمی‌تواند از فضای کاری خارج شود.");
            validateSegment(segment);
            segments.add(segment);
        }
        if (segments.size() > MAX_SEGMENTS) throw new InvalidPathException("عمق مسیر بیش از حد مجاز است.");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < segments.size(); i++) {
            if (i > 0) out.append('/');
            out.append(segments.get(i));
        }
        return out.toString();
    }

    public static void validateSegment(String segment) {
        if (segment.isEmpty()) throw new InvalidPathException("نام فایل خالی است.");
        if (segment.length() > MAX_SEGMENT_CHARS) throw new InvalidPathException("نام فایل بیش از حد طولانی است.");
        if (segment.startsWith(".")) throw new InvalidPathException("نام‌های شروع‌شده با نقطه مجاز نیستند.");
        if (segment.endsWith(".") || segment.endsWith(" ")) {
            throw new InvalidPathException("نام فایل نمی‌تواند با نقطه یا فاصله تمام شود.");
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c < 0x20 || c == 0x7f) throw new InvalidPathException("نام فایل شامل کاراکتر کنترلی است.");
            if (FORBIDDEN_CHARS.indexOf(c) >= 0) {
                throw new InvalidPathException("نام فایل شامل کاراکتر غیرمجاز است: " + c);
            }
        }
        String stem = segment;
        int dot = stem.indexOf('.');
        if (dot >= 0) stem = stem.substring(0, dot);
        if (RESERVED.contains(stem.toLowerCase(Locale.ROOT))) {
            throw new InvalidPathException("این نام در سیستم‌عامل رزرو شده است.");
        }
    }

    /** Return a slash-separated path relative to the workspace after canonical containment checks. */
    public static String relativePath(File workspaceRoot, File target) {
        if (workspaceRoot == null || target == null) throw new InvalidPathException("فضای کاری مشخص نیست.");
        try {
            String root = workspaceRoot.getCanonicalPath();
            String candidate = target.getCanonicalPath();
            if (candidate.equals(root)) return "";
            if (candidate.startsWith(root + File.separator)) return candidate.substring(root.length() + 1).replace(File.separatorChar, '/');
        } catch (IOException e) {
            throw new InvalidPathException("مسیر فضای کاری قابل بررسی نیست.");
        }
        throw new InvalidPathException("مسیر خارج از فضای کاری است.");
    }

    /** Resolve a normalised relative path inside the workspace, verifying containment. */
    public static File resolve(File workspaceRoot, String rawPath) {
        if (workspaceRoot == null) throw new InvalidPathException("فضای کاری مشخص نیست.");
        String relative = normalize(rawPath);
        File root;
        try {
            root = workspaceRoot.getCanonicalFile();
        } catch (IOException e) {
            throw new InvalidPathException("دسترسی به فضای کاری ممکن نیست.");
        }
        File target = relative.isEmpty() ? root : new File(root, relative);
        File canonical;
        try {
            canonical = target.getCanonicalFile();
        } catch (IOException e) {
            throw new InvalidPathException("مسیر قابل استفاده نیست.");
        }
        String rootPrefix = root.getPath();
        String candidate = canonical.getPath();
        if (!candidate.equals(rootPrefix) && !candidate.startsWith(rootPrefix + File.separator)) {
            throw new InvalidPathException("مسیر از فضای کاری خارج می‌شود.");
        }
        return canonical;
    }

    public static String validateCloneName(String raw) {
        if (raw == null) throw new InvalidPathException("نام فضا خالی است.");
        String name = raw.trim().replaceAll("\\s+", " ");
        if (name.isEmpty()) throw new InvalidPathException("نام فضا خالی است.");
        if (name.length() > MAX_CLONE_NAME_CHARS) throw new InvalidPathException("نام فضا بیش از حد طولانی است.");
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7f) throw new InvalidPathException("نام فضا شامل کاراکتر کنترلی است.");
        }
        return name;
    }

    public static boolean isSafeCloneId(String id) {
        return id != null && id.matches("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    }
}
