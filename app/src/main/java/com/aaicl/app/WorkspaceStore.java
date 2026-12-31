package com.aaicl.app;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * On-device storage for clones. Every clone owns an isolated folder on the
 * device's private storage plus a JSON document for its name, prompt and chat.
 */
public final class WorkspaceStore {

    public static final int MAX_FILE_BYTES = 2 * 1024 * 1024;
    public static final int MAX_FILES_PER_CLONE = 400;
    public static final int MAX_TOTAL_BYTES_PER_CLONE = 24 * 1024 * 1024;
    public static final int MAX_SEARCH_HITS = 60;
    public static final int MAX_TRANSFER_BYTES = 48 * 1024 * 1024;
    public static final int MAX_BINARY_BYTES = 16 * 1024 * 1024;

    private static final String DEFAULT_CLONE_NAME = "فضای من";
    private static final long DEFAULT_CLONE_TIME = 1700000000000L;

    private final File clonesRoot;
    private final File filesRoot;
    private final Object lock = new Object();

    public WorkspaceStore(Context context) {
        File base = new File(context.getFilesDir(), "clones");
        clonesRoot = new File(base, "meta");
        filesRoot = new File(base, "files");
        //noinspection ResultOfMethodCallIgnored
        clonesRoot.mkdirs();
        //noinspection ResultOfMethodCallIgnored
        filesRoot.mkdirs();
    }

    public File clonesRoot() {
        return clonesRoot;
    }

    public File filesRoot() {
        return filesRoot;
    }

    // ------------------------------------------------------------------ clone metadata

    private File metaFile(String id) {
        if (!PathPolicy.isSafeCloneId(id)) throw new PathPolicy.InvalidPathException("شناسهٔ فضا معتبر نیست.");
        return new File(clonesRoot, id.toLowerCase(Locale.ROOT) + ".json");
    }

    public File workspaceDir(String id) {
        if (!PathPolicy.isSafeCloneId(id)) throw new PathPolicy.InvalidPathException("شناسهٔ فضا معتبر نیست.");
        return new File(filesRoot, id.toLowerCase(Locale.ROOT));
    }

    private void writeMeta(JSONObject meta) throws Exception {
        String id = meta.getString("id");
        AtomicFile file = new AtomicFile(metaFile(id));
        FileOutputStream out = file.startWrite();
        try {
            out.write(meta.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(out);
        } catch (Exception e) {
            file.failWrite(out);
            throw e;
        }
    }

    public JSONObject readMeta(String id) throws Exception {
        File file = metaFile(id);
        if (!file.isFile()) throw new IOException("فضای موردنظر پیدا نشد.");
        try (InputStream in = new FileInputStream(file)) {
            return new JSONObject(readText(in, MAX_FILE_BYTES));
        }
    }

    public JSONArray listClones() {
        JSONArray result = new JSONArray();
        synchronized (lock) {
            File[] files = clonesRoot.listFiles((d, n) -> n.endsWith(".json"));
            if (files == null) return result;
            List<File> sorted = new ArrayList<>(Arrays.asList(files));
            sorted.sort((a, b) -> Long.compare(b.lastModified(), a.lastModified()));
            for (File file : sorted) {
                String id = file.getName().substring(0, file.getName().length() - 5);
                if (!PathPolicy.isSafeCloneId(id)) continue;
                try {
                    JSONObject meta = readMeta(id);
                    JSONArray messages = meta.optJSONArray("messages");
                    JSONObject row = new JSONObject();
                    row.put("id", id);
                    row.put("name", meta.optString("name", DEFAULT_CLONE_NAME));
                    row.put("createdAt", meta.optLong("createdAt", DEFAULT_CLONE_TIME));
                    row.put("updatedAt", meta.optLong("updatedAt", DEFAULT_CLONE_TIME));
                    row.put("messages", messages == null ? 0 : messages.length());
                    row.put("files", countFilesTree(workspaceDir(id)));
                    row.put("preview", preview(meta));
                    result.put(row);
                } catch (Exception ignored) {
                    // A damaged record is skipped instead of breaking the whole list.
                }
            }
        }
        return result;
    }

    private static String preview(JSONObject meta) {
        JSONArray messages = meta.optJSONArray("messages");
        if (messages == null) return "";
        for (int i = messages.length() - 1; i >= 0; i--) {
            JSONObject message = messages.optJSONObject(i);
            if (message == null) continue;
            if (!"assistant".equals(message.optString("role"))) continue;
            String content = message.optString("content", "").replaceAll("\\s+", " ").trim();
            if (!content.isEmpty()) return content.length() > 90 ? content.substring(0, 90) + "…" : content;
        }
        return "";
    }

    public int countFiles(String id) {
        try {
            return countFilesTree(workspaceDir(id));
        } catch (Exception ignored) {
            return 0;
        }
    }

    private int countFilesTree(File dir) {
        int[] counter = new int[] { 0 };
        try {
            walk(dir, counter);
        } catch (Exception ignored) {
            return 0;
        }
        return counter[0];
    }

    private void walk(File dir, int[] counter) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                walk(child, counter);
            } else if (counter[0] < 100000) {
                counter[0]++;
            }
        }
    }

    public JSONObject createClone(String requestedName, String systemPrompt) throws Exception {
        String name = PathPolicy.validateCloneName(requestedName);
        String prompt = sanitizePrompt(systemPrompt);
        String id = UUID.randomUUID().toString();
        long now = System.currentTimeMillis();
        JSONObject meta = new JSONObject();
        meta.put("id", id);
        meta.put("name", name);
        meta.put("prompt", prompt);
        meta.put("createdAt", now);
        meta.put("updatedAt", now);
        meta.put("messages", new JSONArray());
        synchronized (lock) {
            if (listClones().length() >= 200) throw new IllegalStateException("حداکثر ۲۰۰ فضا مجاز است.");
            if (!workspaceDir(id).mkdirs()) throw new IOException("ساخت پوشهٔ فضا ممکن نشد.");
            writeMeta(meta);
        }
        return meta;
    }

    public JSONObject updateClone(String id, String name, String systemPrompt) throws Exception {
        synchronized (lock) {
            JSONObject meta = readMeta(id);
            if (name != null) meta.put("name", PathPolicy.validateCloneName(name));
            if (systemPrompt != null) meta.put("prompt", sanitizePrompt(systemPrompt));
            meta.put("updatedAt", System.currentTimeMillis());
            writeMeta(meta);
            return meta;
        }
    }

    public void saveMessages(String id, JSONArray messages) throws Exception {
        synchronized (lock) {
            JSONObject meta = readMeta(id);
            JSONArray safe = new JSONArray();
            if (messages != null) {
                int from = Math.max(0, messages.length() - 400);
                for (int i = from; i < messages.length(); i++) {
                    JSONObject message = messages.optJSONObject(i);
                    if (message == null) continue;
                    JSONObject row = new JSONObject();
                    row.put("role", "assistant".equals(message.optString("role")) ? "assistant" : "user");
                    row.put("content", clip(message.optString("content", ""), 20000));
                    if (message.has("thinking")) row.put("thinking", clip(message.optString("thinking", ""), 6000));
                    if (message.has("tools")) row.put("tools", message.optJSONArray("tools"));
                    JSONArray images = message.optJSONArray("images");
                    if (images != null && images.length() > 0) {
                        JSONArray kept = new JSONArray();
                        for (int k = 0; k < images.length() && k < 3; k++) {
                            kept.put(clip(images.optString(k, ""), 300000));
                        }
                        row.put("images", kept);
                    } else if (message.has("image")) {
                        row.put("image", clip(message.optString("image", ""), 300000));
                    }
                    if (message.has("imagePath")) row.put("imagePath", clip(message.optString("imagePath", ""), 500));
                    if (message.has("codes")) row.put("codes", message.optJSONArray("codes"));
                    if (message.has("notebooks")) row.put("notebooks", message.optJSONArray("notebooks"));
                    if (message.has("mode")) row.put("mode", message.optString("mode", "normal"));
                    row.put("at", message.optLong("at", System.currentTimeMillis()));
                    safe.put(row);
                }
            }
            meta.put("messages", safe);
            meta.put("updatedAt", System.currentTimeMillis());
            writeMeta(meta);
        }
    }

    public void deleteClone(String id) {
        synchronized (lock) {
            File meta = metaFile(id);
            if (meta.exists()) //noinspection ResultOfMethodCallIgnored
                meta.delete();
            deleteTree(workspaceDir(id));
        }
    }

    private static void deleteTree(File target) {
        if (target == null || !target.exists()) return;
        File[] children = target.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        //noinspection ResultOfMethodCallIgnored
        target.delete();
    }

    // ------------------------------------------------------------------ workspace files

    private File fileFor(String id, String rawPath) {
        return PathPolicy.resolve(workspaceDir(id), rawPath);
    }

    private String relPath(String id, File target) {
        // Compare canonical paths: Android may expose the app data directory through
        // a symlink, so an absolute-path comparison can reject valid workspace files.
        return PathPolicy.relativePath(workspaceDir(id), target);
    }

    public JSONObject writeFile(String id, String rawPath, String content, boolean append) throws Exception {
        String normalized = PathPolicy.normalize(rawPath);
        if (normalized.isEmpty()) throw new PathPolicy.InvalidPathException("مسیر فایل مشخص نیست.");
        byte[] bytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FILE_BYTES) throw new IOException("حجم فایل از سقف ۲ مگابایت بیشتر است.");
        synchronized (lock) {
            File target = fileFor(id, normalized);
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory()) {
                if (!parent.mkdirs()) throw new IOException("ساخت پوشه ممکن نشد.");
            }
            if (target.isDirectory()) throw new IOException("این مسیر یک پوشه است.");
            if (append && target.isFile() && target.length() + bytes.length > MAX_FILE_BYTES) {
                throw new IOException("حجم فایل از سقف ۲ مگابایت بیشتر می‌شود.");
            }
            long total = 0;
            int files = 0;
            long before = target.isFile() ? target.length() : 0;
            int beforeCount = target.isFile() ? 1 : 0;
            Stats stats = stats(id);
            total = stats.bytes - before + (append ? before : 0) + bytes.length;
            files = stats.files - beforeCount + 1;
            if (files > MAX_FILES_PER_CLONE) throw new IOException("تعداد فایل‌های این فضا به سقف رسیده است.");
            if (total > MAX_TOTAL_BYTES_PER_CLONE) throw new IOException("حجم کل فضای کاری به سقف رسیده است.");
            try (FileOutputStream out = new FileOutputStream(target, append)) {
                out.write(bytes);
            }
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("path", relPath(id, target));
            result.put("bytes", target.length());
            result.put("appended", append);
            return result;
        }
    }

    public JSONObject writeBytes(String id, String rawPath, byte[] bytes) throws Exception {
        return writeBytes(id, rawPath, bytes, MAX_FILE_BYTES);
    }

    public JSONObject writeBytes(String id, String rawPath, byte[] bytes, int maxBytes) throws Exception {
        String normalized = PathPolicy.normalize(rawPath);
        if (normalized.isEmpty()) throw new PathPolicy.InvalidPathException("مسیر فایل مشخص نیست.");
        if (bytes == null) throw new IOException("دادهٔ خالی است.");
        int cap = Math.max(1, Math.min(maxBytes, MAX_BINARY_BYTES));
        if (bytes.length > cap) throw new IOException("حجم فایل از سقف مجاز (" + (cap / (1024 * 1024)) + " مگابایت) بیشتر است.");
        synchronized (lock) {
            File target = fileFor(id, normalized);
            File parent = target.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("ساخت پوشه ممکن نشد.");
            if (target.isDirectory()) throw new IOException("این مسیر یک پوشه است.");
            Stats stats = stats(id);
            long before = target.isFile() ? target.length() : 0;
            int beforeCount = target.isFile() ? 1 : 0;
            if (stats.files - beforeCount + 1 > MAX_FILES_PER_CLONE) throw new IOException("تعداد فایل‌های این فضا به سقف رسیده است.");
            if (stats.bytes - before + bytes.length > MAX_TOTAL_BYTES_PER_CLONE) throw new IOException("حجم کل فضای کاری به سقف رسیده است.");
            try (FileOutputStream out = new FileOutputStream(target, false)) {
                out.write(bytes);
            }
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("path", relPath(id, target));
            result.put("bytes", target.length());
            return result;
        }
    }

    public String readFile(String id, String rawPath, int maxBytes) throws Exception {
        String normalized = PathPolicy.normalize(rawPath);
        if (normalized.isEmpty()) throw new PathPolicy.InvalidPathException("مسیر فایل مشخص نیست.");
        File target = fileFor(id, normalized);
        if (!target.isFile()) throw new IOException("فایل پیدا نشد.");
        int limit = maxBytes <= 0 ? MAX_FILE_BYTES : Math.min(maxBytes, MAX_FILE_BYTES);
        try (InputStream in = new FileInputStream(target)) {
            return readText(in, limit);
        }
    }

    public byte[] readBytes(String id, String rawPath) throws Exception {
        return readBytes(id, rawPath, MAX_FILE_BYTES);
    }

    public byte[] readBytes(String id, String rawPath, int maxBytes) throws Exception {
        String normalized = PathPolicy.normalize(rawPath);
        if (normalized.isEmpty()) throw new PathPolicy.InvalidPathException("مسیر فایل مشخص نیست.");
        File target = fileFor(id, normalized);
        if (!target.isFile()) throw new IOException("فایل پیدا نشد.");
        int cap = Math.max(1, Math.min(maxBytes, MAX_BINARY_BYTES));
        if (target.length() > cap) throw new IOException("حجم فایل بیش از حد مجاز است.");
        try (InputStream in = new FileInputStream(target)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[16 * 1024];
            int read;
            while ((read = in.read(chunk)) != -1) buffer.write(chunk, 0, read);
            return buffer.toByteArray();
        }
    }

    public JSONObject makeDir(String id, String rawPath) throws Exception {
        String normalized = PathPolicy.normalize(rawPath);
        if (normalized.isEmpty()) throw new PathPolicy.InvalidPathException("مسیر پوشه مشخص نیست.");
        File target = fileFor(id, normalized);
        if (target.isFile()) throw new IOException("این مسیر یک فایل است.");
        if (!target.isDirectory() && !target.mkdirs()) throw new IOException("ساخت پوشه ممکن نشد.");
        JSONObject result = new JSONObject();
        result.put("ok", true);
        result.put("path", normalized);
        return result;
    }

    public JSONObject deletePath(String id, String rawPath) throws Exception {
        String normalized = PathPolicy.normalize(rawPath);
        if (normalized.isEmpty()) throw new PathPolicy.InvalidPathException("حذف ریشهٔ فضای کاری مجاز نیست.");
        File target = fileFor(id, normalized);
        if (!target.exists()) throw new IOException("مسیر پیدا نشد.");
        deleteTree(target);
        JSONObject result = new JSONObject();
        result.put("ok", true);
        result.put("deleted", normalized);
        return result;
    }

    public JSONObject movePath(String id, String from, String to) throws Exception {
        String source = PathPolicy.normalize(from);
        String target = PathPolicy.normalize(to);
        if (source.isEmpty() || target.isEmpty()) throw new PathPolicy.InvalidPathException("مسیر مبدأ و مقصد لازم است.");
        synchronized (lock) {
            File a = fileFor(id, source);
            File b = fileFor(id, target);
            if (!a.exists()) throw new IOException("مسیر مبدأ پیدا نشد.");
            File parent = b.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("ساخت پوشه ممکن نشد.");
            if (a.equals(b)) throw new IOException("مبدأ و مقصد یکی هستند.");
            if (b.exists()) throw new IOException("مقصد از قبل وجود دارد؛ برای جلوگیری از بازنویسی، جابه‌جایی انجام نشد.");
            if (!a.renameTo(b)) throw new IOException("جابه‌جایی ممکن نشد.");
            JSONObject result = new JSONObject();
            result.put("ok", true);
            result.put("from", source);
            result.put("to", target);
            return result;
        }
    }

    public JSONArray listDir(String id, String rawPath, int depth) throws Exception {
        String normalized = PathPolicy.normalize(rawPath);
        File root = fileFor(id, normalized);
        if (!root.exists()) throw new IOException("پوشه پیدا نشد.");
        JSONArray rows = new JSONArray();
        collect(id, root, depth <= 0 ? 1 : Math.min(depth, 4), rows);
        return rows;
    }

    private void collect(String id, File dir, int depth, JSONArray rows) {
        File[] children = dir.listFiles();
        if (children == null) return;
        List<File> sorted = new ArrayList<>(Arrays.asList(children));
        sorted.sort(Comparator.comparing(File::getName, String.CASE_INSENSITIVE_ORDER));
        for (File child : sorted) {
            if (rows.length() >= 300) return;
            try {
                JSONObject row = new JSONObject();
                row.put("path", relPath(id, child));
                row.put("dir", child.isDirectory());
                row.put("bytes", child.isDirectory() ? 0 : child.length());
                row.put("modified", child.lastModified());
                rows.put(row);
            } catch (Exception ignored) {
                // skip entries that cannot be described
            }
            if (child.isDirectory() && depth > 1) collect(id, child, depth - 1, rows);
        }
    }

    public JSONArray search(String id, String query) {
        JSONArray hits = new JSONArray();
        String needle = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (needle.isEmpty()) return hits;
        searchInto(id, workspaceDir(id), needle, hits);
        return hits;
    }

    private void searchInto(String id, File dir, String needle, JSONArray hits) {
        if (hits.length() >= MAX_SEARCH_HITS) return;
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (hits.length() >= MAX_SEARCH_HITS) return;
            try {
                if (child.isDirectory()) {
                    searchInto(id, child, needle, hits);
                    continue;
                }
                if (child.length() > 512 * 1024) continue;
                String text;
                try (InputStream in = new FileInputStream(child)) {
                    text = readText(in, 512 * 1024);
                }
                // Offsets must come from the original text: lowercasing can change
                // the length of a string (e.g. 'İ' -> 'i̇'), which would misplace the snippet.
                int at = indexOfIgnoreCase(text, needle);
                String path = relPath(id, child);
                if (at < 0 && !path.toLowerCase(Locale.ROOT).contains(needle)) continue;
                JSONObject hit = new JSONObject();
                hit.put("path", path);
                hit.put("bytes", child.length());
                if (at >= 0) {
                    int from = Math.max(0, at - 90);
                    int to = Math.min(text.length(), at + needle.length() + 170);
                    hit.put("snippet", text.substring(from, to).replaceAll("\\s+", " ").trim());
                } else {
                    hit.put("snippet", "");
                }
                hits.put(hit);
            } catch (Exception ignored) {
                // unreadable or binary file: not a hit
            }
        }
    }

    private static int indexOfIgnoreCase(String text, String needle) {
        int max = text.length() - needle.length();
        for (int i = 0; i <= max; i++) {
            if (text.regionMatches(true, i, needle, 0, needle.length())) return i;
        }
        return -1;
    }

    public Stats stats(String id) {
        Stats stats = new Stats();
        statsInto(workspaceDir(id), stats);
        return stats;
    }

    /** Total bytes used by every space's files, for the storage screen. */
    public long totalBytes() {
        long total = 0;
        synchronized (lock) {
            File[] files = clonesRoot.listFiles((d, n) -> n.endsWith(".json"));
            if (files == null) return 0;
            for (File file : files) {
                String id = file.getName().substring(0, file.getName().length() - 5);
                if (!PathPolicy.isSafeCloneId(id)) continue;
                total += stats(id).bytes;
            }
        }
        return total;
    }

    private void statsInto(File dir, Stats stats) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                stats.folders++;
                statsInto(child, stats);
            } else {
                stats.files++;
                stats.bytes += child.length();
            }
        }
    }

    public static final class Stats {
        public int files;
        public int folders;
        public long bytes;
    }

    // ------------------------------------------------------------------ backup / restore

    public String exportAll() throws Exception {
        synchronized (lock) {
            JSONObject root = new JSONObject();
            root.put("format", "aaiicl-backup-1");
            root.put("exportedAt", System.currentTimeMillis());
            JSONArray clones = new JSONArray();
            JSONArray rows = listClones();
            for (int i = 0; i < rows.length(); i++) {
                JSONObject row = rows.optJSONObject(i);
                if (row == null) continue;
                String id = row.optString("id");
                JSONObject meta = readMeta(id);
                JSONArray files = new JSONArray();
                JSONArray skipped = new JSONArray();
                collectFilesForBackup(id, workspaceDir(id), files, skipped);
                meta.put("files", files);
                meta.put("skippedFiles", skipped);
                clones.put(meta);
                if (root.toString().length() > MAX_TRANSFER_BYTES) throw new IOException("حجم پشتیبان بیش از حد مجاز است.");
            }
            root.put("clones", clones);
            String json = root.toString();
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_TRANSFER_BYTES) {
                throw new IOException("حجم پشتیبان بیش از حد مجاز است.");
            }
            return json;
        }
    }

    private void collectFilesForBackup(String id, File dir, JSONArray out, JSONArray skipped) {
        File[] children = dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child.isDirectory()) {
                collectFilesForBackup(id, child, out, skipped);
                continue;
            }
            String path = relPath(id, child);
            try {
                if (child.length() > 512 * 1024) { addSkipped(skipped, path, "too-large-for-text-backup"); continue; }
                String text;
                try (InputStream in = new FileInputStream(child)) {
                    text = readText(in, 512 * 1024);
                }
                if (!isProbablyText(text)) { addSkipped(skipped, path, "binary-not-in-text-backup"); continue; }
                JSONObject entry = new JSONObject();
                entry.put("path", path);
                entry.put("content", text);
                out.put(entry);
            } catch (Exception e) {
                addSkipped(skipped, path, "unreadable");
            }
        }
    }

    // Files left out of a text backup are listed, never dropped silently.
    private static void addSkipped(JSONArray skipped, String path, String reason) {
        JSONObject item = new JSONObject();
        try {
            item.put("path", path);
            item.put("reason", reason);
        } catch (Exception ignored) {
            return;
        }
        skipped.put(item);
    }

    public JSONObject importAll(String json) throws Exception {
        if (json == null || json.length() > MAX_TRANSFER_BYTES) throw new IOException("فایل پشتیبان معتبر نیست.");
        JSONObject root = new JSONObject(json);
        if (!"aaiicl-backup-1".equals(root.optString("format"))) throw new IOException("قالب پشتیبان پشتیبانی نمی‌شود.");
        JSONArray clones = root.optJSONArray("clones");
        if (clones == null) throw new IOException("پشتیبان شامل فضایی نیست.");
        int imported = 0;
        int skippedFiles = 0;
        synchronized (lock) {
            for (int i = 0; i < clones.length(); i++) {
                JSONObject source = clones.optJSONObject(i);
                if (source == null) continue;
                String name = source.optString("name", DEFAULT_CLONE_NAME) + " (بازیابی)";
                JSONObject meta = createClone(name, source.optString("prompt", ""));
                String id = meta.getString("id");
                JSONArray messages = source.optJSONArray("messages");
                if (messages != null) saveMessages(id, messages);
                JSONArray files = source.optJSONArray("files");
                if (files != null) {
                    for (int f = 0; f < files.length(); f++) {
                        JSONObject file = files.optJSONObject(f);
                        if (file == null) continue;
                        try {
                            writeFile(id, file.optString("path"), file.optString("content", ""), false);
                        } catch (Exception ignored) {
                            // one bad file should not abort the whole restore, but it is reported
                            skippedFiles++;
                        }
                    }
                }
                imported++;
            }
        }
        JSONObject result = new JSONObject();
        result.put("ok", true);
        result.put("imported", imported);
        result.put("skippedFiles", skippedFiles);
        return result;
    }

    // ------------------------------------------------------------------ helpers

    public static String readText(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[16 * 1024];
        int total = 0;
        int read;
        while ((read = in.read(chunk)) != -1) {
            total += read;
            if (total > maxBytes) {
                buffer.write(chunk, 0, read - (total - maxBytes));
                break;
            }
            buffer.write(chunk, 0, read);
        }
        return buffer.toString("UTF-8");
    }

    private static boolean isProbablyText(String text) {
        int suspicious = 0;
        int limit = Math.min(text.length(), 4096);
        for (int i = 0; i < limit; i++) {
            char c = text.charAt(i);
            if (c == 0) return false;
            if (c == '\uFFFD') suspicious++;
        }
        return limit == 0 || suspicious * 10 < limit;
    }

    private static String sanitizePrompt(String prompt) {
        String value = prompt == null ? "" : prompt.trim();
        if (value.length() > 4000) value = value.substring(0, 4000);
        return value;
    }

    private static String clip(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max);
    }
}
