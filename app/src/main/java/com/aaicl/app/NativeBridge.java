package com.aaicl.app;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.provider.OpenableColumns;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.Map;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * JavaScript <-> Java bridge. Every call is asynchronous: JS passes a request id
 * and receives the result through window.__aaiclNativeResolve(id, payload).
 */
public final class NativeBridge {

    public interface Host {
        void launchDocumentPicker(int requestCode);

        void launchImagePicker(int requestCode);

        void launchSaveBackupPicker(int requestCode);

        void launchSaveImagePicker(int requestCode, String name, String mime);

        void launchSaveWorkspaceFilePicker(int requestCode, String name, String mime);

        void requestMicrophonePermission();
    }

    public static final int REQUEST_PICK_DOCUMENT = 4101;
    public static final int REQUEST_SAVE_BACKUP = 4103;
    public static final int REQUEST_PICK_IMAGE = 4102;
    public static final int REQUEST_SAVE_IMAGE = 4104;
    public static final int REQUEST_SAVE_WORKSPACE_FILE = 4105;

    private final Activity activity;
    private final WebView webView;
    private final WorkspaceStore store;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newFixedThreadPool(2);
    private final ExecutorService single = Executors.newSingleThreadExecutor();
    private final ExecutorService http = Executors.newFixedThreadPool(4);

    private TextToSpeech tts;
    private boolean ttsReady;
    private boolean ttsInitDone;
    private String lastUtteranceId = "";

    public NativeBridge(Activity activity, WebView webView, WorkspaceStore store, Host host) {
        this.activity = activity;
        this.webView = webView;
        this.store = store;
        this.host = host;
        initTts();
    }

    public void shutdown() {
        io.shutdownNow();
        single.shutdownNow();
        if (tts != null) {
            try {
                tts.stop();
                tts.shutdown();
            } catch (Exception ignored) {
                // releasing a broken engine must not crash the app
            }
            tts = null;
        }
    }

    // ------------------------------------------------------------------ TTS

    private void initTts() {
        try {
            tts = new TextToSpeech(activity, status -> {
                ttsInitDone = true;
                ttsReady = status == TextToSpeech.SUCCESS;
                if (ttsReady && tts != null) {
                    tts.setLanguage(new Locale("fa", "IR"));
                    tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                        @Override
                        public void onStart(String utteranceId) {
                            emitTtsState("start", utteranceId);
                        }

                        @Override
                        public void onDone(String utteranceId) {
                            emitTtsState("done", utteranceId);
                        }

                        @Override
                        @SuppressWarnings("deprecation")
                        public void onError(String utteranceId) {
                            emitTtsState("error", utteranceId);
                        }
                    });
                }
            });
        } catch (Exception e) {
            ttsReady = false;
            ttsInitDone = true;
        }
    }

    /**
     * Enumerates installed TTS voices. The nested Voice type is not present in
     * every compile-time android.jar, so this goes through reflection and
     * degrades to an empty list instead of failing to compile.
     */
    private JSONArray ttsVoices() {
        JSONArray rows = new JSONArray();
        if (tts == null || !ttsReady) return rows;
        for (Object voice : rawVoices()) {
            try {
                Class<?> type = voice.getClass();
                Object locale = type.getMethod("getLocale").invoke(voice);
                String name = String.valueOf(type.getMethod("getName").invoke(voice));
                String tag = locale instanceof Locale ? ((Locale) locale).toLanguageTag() : "";
                String language = locale instanceof Locale ? ((Locale) locale).getLanguage() : "";
                boolean network = Boolean.TRUE.equals(type.getMethod("isNetworkConnectionRequired").invoke(voice));
                JSONObject row = new JSONObject();
                row.put("name", name);
                row.put("locale", tag);
                row.put("language", language);
                row.put("farsi", "fa".equals(language));
                row.put("network", network);
                rows.put(row);
            } catch (Throwable ignored) {
                // a voice we cannot describe is skipped
            }
        }
        return rows;
    }

    private java.util.List<Object> rawVoices() {
        java.util.List<Object> out = new java.util.ArrayList<>();
        if (tts == null) return out;
        try {
            Object result = tts.getClass().getMethod("getVoices").invoke(tts);
            if (result instanceof Iterable) {
                for (Object voice : (Iterable<?>) result) {
                    if (voice != null) out.add(voice);
                }
            }
        } catch (Throwable ignored) {
            // engine without getVoices: the default voice is used
        }
        return out;
    }

    /** Applies a voice chosen in the UI. Returns false when it is unavailable. */
    private boolean applyVoice(String voiceName) {
        if (voiceName == null || voiceName.isEmpty()) return false;
        for (Object voice : rawVoices()) {
            try {
                if (!voiceName.equals(String.valueOf(voice.getClass().getMethod("getName").invoke(voice)))) continue;
                tts.getClass().getMethod("setVoice", voice.getClass()).invoke(tts, voice);
                return true;
            } catch (Throwable ignored) {
                // keep looking for a usable match
            }
        }
        return false;
    }

    // ------------------------------------------------------------------ JS interface

    @JavascriptInterface
    public void call(final String requestId, final String method, final String paramsJson) {
        if (requestId == null || method == null) return;
        JSONObject params;
        try {
            params = paramsJson == null || paramsJson.trim().isEmpty() ? new JSONObject() : new JSONObject(paramsJson);
        } catch (Exception e) {
            params = new JSONObject();
        }
        final JSONObject p = params;
        if (method.equals("fs.export")) {
            io.execute(() -> {
                try {
                    String path = p.optString("path", "");
                    byte[] bytes = store.readBytes(p.getString("id"), path);
                    String name = path.substring(path.lastIndexOf('/') + 1);
                    String lower = name.toLowerCase(Locale.ROOT);
                    String mime = lower.endsWith(".pdf") ? "application/pdf" : lower.endsWith(".docx") ? "application/vnd.openxmlformats-officedocument.wordprocessingml.document" : lower.endsWith(".json") ? "application/json" : lower.endsWith(".png") ? "image/png" : lower.endsWith(".jpg") || lower.endsWith(".jpeg") ? "image/jpeg" : lower.endsWith(".zip") ? "application/zip" : "application/octet-stream";
                    main.post(() -> {
                        pendingWorkspaceBytes = bytes; pendingWorkspaceName = name;
                        try { host.launchSaveWorkspaceFilePicker(REQUEST_SAVE_WORKSPACE_FILE, name, mime); respond(requestId, new JSONObject().put("requested", true)); }
                        catch (Exception e) { pendingWorkspaceBytes = null; pendingWorkspaceName = ""; respond(requestId, error(e)); }
                    });
                } catch (Exception e) { respond(requestId, error(e)); }
            });
            return;
        }
        if (method.equals("file.saveImageAs")) {
            main.post(() -> {
                pendingImageBase64 = p.optString("base64", "");
                pendingImageName = p.optString("name", "aaicl-image.jpg");
                JSONObject result;
                try {
                    host.launchSaveImagePicker(REQUEST_SAVE_IMAGE, pendingImageName, p.optString("mime", "image/jpeg"));
                    result = new JSONObject().put("requested", true);
                } catch (Exception e) {
                    result = error(e);
                }
                respond(requestId, result);
            });
            return;
        }
        if (method.startsWith("tts.") || method.startsWith("device.") || method.startsWith("mic.") || method.startsWith("pick.") || method.equals("share.text") || method.equals("share.file") || method.equals("open.url")) {
            main.post(() -> handleFast(requestId, method, p));
            return;
        }
        if (method.startsWith("http.")) {
            http.execute(() -> {
                JSONObject result;
                try {
                    result = handleHttp(method, p);
                } catch (Exception e) {
                    result = error(e);
                }
                respond(requestId, result);
            });
            return;
        }
        io.execute(() -> {
            JSONObject result;
            try {
                result = handleBlocking(method, p);
            } catch (Exception e) {
                result = error(e);
            }
            respond(requestId, result);
        });
    }

    private void emitPickCancelled(String kind) {
        try {
            emitEvent("pick", new JSONObject().put("kind", kind).put("cancelled", true));
        } catch (Exception ignored) {
            // picker dismissed; nothing else to report
        }
    }

    private void emitTtsState(String state, String utteranceId) {
        try {
            emitEvent("tts", new JSONObject().put("state", state).put("id", utteranceId));
        } catch (Exception ignored) {
            // progress events are best effort
        }
    }

    private void emitSimpleEvent(String name, String key, Object value) {
        try {
            emitEvent(name, new JSONObject().put(key, value));
        } catch (Exception ignored) {
            // best effort
        }
    }

    /** Lets the host activity hand results back to JS. */
    public void onMicrophonePermissionResult(boolean granted) {
        emitSimpleEvent("microphone", "granted", granted);
    }

    public void onDocumentPicked(Uri uri) {
        if (uri == null) {
            emitPickCancelled("document");
            return;
        }
        io.execute(() -> {
            JSONObject payload = new JSONObject();
            try {
                String name = "document";
                Cursor cursor = activity.getContentResolver().query(uri, new String[] { OpenableColumns.DISPLAY_NAME }, null, null, null);
                if (cursor != null) {
                    try { if (cursor.moveToFirst()) { int col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (col >= 0) name = cursor.getString(col); } }
                    finally { cursor.close(); }
                }
                String lowerName = name == null ? "" : name.toLowerCase(Locale.ROOT);
                String mime = activity.getContentResolver().getType(uri);
                boolean pdfDoc = lowerName.endsWith(".pdf") || "application/pdf".equalsIgnoreCase(mime);
                boolean wordDoc = lowerName.endsWith(".docx") || "application/vnd.openxmlformats-officedocument.wordprocessingml.document".equalsIgnoreCase(mime);
                if (pdfDoc || wordDoc) {
                    if (!lowerName.endsWith(".pdf") && !lowerName.endsWith(".docx")) name = name + (pdfDoc ? ".pdf" : ".docx");
                    try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
                        if (in == null) throw new IllegalStateException("سند قابل خواندن نیست.");
                        byte[] bytes = readLimited(in, WorkspaceStore.MAX_FILE_BYTES);
                        if (mime == null) mime = pdfDoc ? "application/pdf" : "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
                        payload.put("kind", "binary-document").put("name", name).put("mime", mime).put("base64", Base64.encodeToString(bytes, Base64.NO_WRAP));
                    }
                } else {
                    try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
                        if (in == null) throw new IllegalStateException("فایل قابل خواندن نیست.");
                        String text = WorkspaceStore.readText(in, WorkspaceStore.MAX_TRANSFER_BYTES);
                        payload.put("kind", "document").put("name", name).put("content", text);
                    }
                }
            } catch (Exception e) {
                payload = error(e);
                try {
                    payload.put("kind", "document");
                } catch (Exception ignored) {
                    // best effort
                }
            }
            emitEvent("pick", payload);
        });
    }

    public void onImagePicked(Uri uri) {
        if (uri == null) {
            emitPickCancelled("image");
            return;
        }
        io.execute(() -> {
            JSONObject payload = new JSONObject();
            try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
                if (in == null) throw new IllegalStateException("تصویر قابل خواندن نیست.");
                byte[] bytes = readLimited(in, 3 * 1024 * 1024);
                String mime = activity.getContentResolver().getType(uri);
                if (mime == null || !mime.startsWith("image/")) mime = "image/jpeg";
                if (!mime.equals("image/jpeg") && !mime.equals("image/png") && !mime.equals("image/webp")) {
                    throw new IllegalStateException("فقط JPG، PNG یا WebP پذیرفته می‌شود.");
                }
                String base64 = Base64.encodeToString(bytes, Base64.NO_WRAP);
                payload.put("kind", "image");
                payload.put("mime", mime);
                payload.put("bytes", bytes.length);
                payload.put("dataUrl", "data:" + mime + ";base64," + base64);
            } catch (Exception e) {
                payload = error(e);
                try {
                    payload.put("kind", "image");
                } catch (Exception ignored) {
                    // best effort
                }
            }
            emitEvent("pick", payload);
        });
    }

    private static byte[] readLimited(InputStream in, int max) throws Exception {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[16 * 1024];
        int total = 0;
        int read;
        while ((read = in.read(chunk)) != -1) {
            total += read;
            if (total > max) throw new IllegalStateException("حجم فایل بیش از حد مجاز است.");
            buffer.write(chunk, 0, read);
        }
        return buffer.toByteArray();
    }

    // ------------------------------------------------------------------ handlers

    private void handleFast(final String requestId, final String method, final JSONObject p) {
        JSONObject result;
        try {
            switch (method) {
                case "tts.isReady": {
                    result = new JSONObject();
                    result.put("ready", ttsReady);
                    result.put("initializing", !ttsInitDone);
                    break;
                }
                case "tts.voices": {
                    result = new JSONObject();
                    result.put("ready", ttsReady);
                    result.put("voices", ttsVoices());
                    break;
                }
                case "tts.speak": {
                    result = new JSONObject();
                    String text = p.optString("text", "").trim();
                    if (text.isEmpty()) {
                        result.put("ok", false);
                        result.put("error", "متنی برای خواندن نیست.");
                        break;
                    }
                    if (!ttsReady || tts == null) {
                        result.put("ok", false);
                        result.put("error", "موتور صوتی دستگاه آماده نیست.");
                        break;
                    }
                    String voiceName = p.optString("voice", "");
                    if (!voiceName.isEmpty()) applyVoice(voiceName);
                    float rate = (float) Math.max(0.5, Math.min(2.0, p.optDouble("rate", 1.0)));
                    float pitch = (float) Math.max(0.5, Math.min(2.0, p.optDouble("pitch", 1.0)));
                    tts.setSpeechRate(rate);
                    tts.setPitch(pitch);
                    lastUtteranceId = "u" + System.currentTimeMillis();
                    int status = tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, lastUtteranceId);
                    result.put("ok", status == TextToSpeech.SUCCESS);
                    if (status != TextToSpeech.SUCCESS) result.put("error", "خواندن متن ممکن نشد.");
                    break;
                }
                case "tts.stop": {
                    if (tts != null) tts.stop();
                    result = new JSONObject().put("ok", true);
                    break;
                }
                case "device.info": {
                    result = deviceInfo();
                    break;
                }
                case "device.clipboard": {
                    String text = p.optString("text", "");
                    ClipboardManager clipboard = (ClipboardManager) activity.getSystemService(Context.CLIPBOARD_SERVICE);
                    if (clipboard != null) clipboard.setPrimaryClip(ClipData.newPlainText("AAICL", text));
                    result = new JSONObject().put("ok", clipboard != null);
                    break;
                }
                case "device.haptic":
                    result = new JSONObject().put("ok", true);
                    break;
                case "mic.request": {
                    host.requestMicrophonePermission();
                    result = new JSONObject().put("requested", true);
                    break;
                }
                case "pick.document": {
                    host.launchDocumentPicker(REQUEST_PICK_DOCUMENT);
                    result = new JSONObject().put("requested", true);
                    break;
                }
                case "pick.image": {
                    host.launchImagePicker(REQUEST_PICK_IMAGE);
                    result = new JSONObject().put("requested", true);
                    break;
                }
                case "share.text": {
                    Intent send = new Intent(Intent.ACTION_SEND);
                    send.setType("text/plain");
                    send.putExtra(Intent.EXTRA_TEXT, p.optString("text", ""));
                    activity.startActivity(Intent.createChooser(send, "اشتراک‌گذاری"));
                    result = new JSONObject().put("ok", true);
                    break;
                }
                case "share.file": {
                    String name=p.optString("name","notes.md").replaceAll("[^A-Za-z0-9._-]","_");
                    if(name.isEmpty() || name.startsWith(".")) name="notes.md";
                    File root=new File(activity.getCacheDir(),"shared"); if(!root.exists() && !root.mkdirs()) throw new IOException("ساخت فایل موقت ممکن نشد.");
                    File out=new File(root,name);
                    // Checkpoint 51: "base64" shares an existing binary workspace
                    // file byte-for-byte; "content" keeps the legacy text path.
                    byte[] payloadBytes;
                    String b64 = p.optString("base64", "");
                    if (!b64.isEmpty()) {
                        try {
                            payloadBytes = Base64.decode(b64, Base64.DEFAULT);
                        } catch (Exception e) {
                            throw new IllegalArgumentException("دادهٔ باینری اشتراک معتبر نیست.");
                        }
                    } else {
                        payloadBytes = p.optString("content","").getBytes(StandardCharsets.UTF_8);
                    }
                    try(FileOutputStream stream=new FileOutputStream(out,false)){stream.write(payloadBytes);stream.flush();}
                    Uri uri=new Uri.Builder().scheme("content").authority(activity.getPackageName()+".sharefiles").appendPath(name).build();
                    Intent send=new Intent(Intent.ACTION_SEND); send.setType(p.optString("mime","text/markdown"));
                    send.putExtra(Intent.EXTRA_STREAM,uri); send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    send.setClipData(ClipData.newUri(activity.getContentResolver(),name,uri));
                    activity.startActivity(Intent.createChooser(send,"اشتراک‌گذاری فایل"));
                    result=new JSONObject().put("ok",true).put("name",name); break;
                }
                case "open.url": {
                    String url = p.optString("url", "");
                    if (!url.startsWith("https://")) throw new IllegalArgumentException("فقط نشانی HTTPS مجاز است.");
                    activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                    result = new JSONObject().put("ok", true);
                    break;
                }
                case "diag.save": {
                    String content = p.optString("content", "");
                    if (content.length() > 8 * 1024 * 1024) {
                        content = content.substring(0, 8 * 1024 * 1024);
                    }
                    File dir = new File(activity.getFilesDir(), "diagnostics");
                    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("ساخت پوشهٔ گزارش ممکن نشد.");
                    File out = new File(dir, "fmodel-diagnostics.md");
                    try (FileOutputStream stream = new FileOutputStream(out, false)) {
                        stream.write(content.getBytes(StandardCharsets.UTF_8));
                        stream.flush();
                    }
                    result = new JSONObject().put("ok", true).put("name", out.getName()).put("bytes", out.length());
                    break;
                }
                default:
                    result = new JSONObject().put("error", "متد ناشناخته: " + method);
            }
        } catch (Exception e) {
            result = error(e);
        }
        respond(requestId, result);
    }

    // ------------------------------------------------- DOCX builder JSON input

    private static DocxBuilder.Para parseDocxPara(JSONObject o) {
        DocxBuilder.Para para = new DocxBuilder.Para();
        if (o == null) return para;
        para.text = o.optString("text", "");
        if (o.has("bold")) para.bold = o.optBoolean("bold");
        if (o.has("italic")) para.italic = o.optBoolean("italic");
        if (o.has("size")) para.sizePt = o.optDouble("size");
        if (o.has("align")) para.align = o.optString("align");
        if (o.has("rtl")) para.rtl = o.optBoolean("rtl");
        if (o.has("color")) para.color = o.optString("color");
        if (o.has("spaceBefore")) para.spaceBeforePt = o.optDouble("spaceBefore");
        if (o.has("spaceAfter")) para.spaceAfterPt = o.optDouble("spaceAfter");
        return para;
    }

    private static DocxBuilder.Cell parseDocxCell(Object raw) {
        DocxBuilder.Cell cell = new DocxBuilder.Cell();
        if (raw instanceof JSONObject) {
            JSONObject o = (JSONObject) raw;
            cell.text = o.optString("text", "");
            if (o.has("bold")) cell.bold = o.optBoolean("bold");
            if (o.has("align")) cell.align = o.optString("align");
            if (o.has("shade")) cell.shade = o.optString("shade");
            if (o.has("rtl")) cell.rtl = o.optBoolean("rtl");
            if (o.has("size")) cell.sizePt = o.optDouble("size");
        } else if (raw != null) {
            cell.text = String.valueOf(raw);
        }
        return cell;
    }

    private static DocxBuilder.Table parseDocxTable(JSONObject o) throws Exception {
        DocxBuilder.Table table = new DocxBuilder.Table();
        if (o == null) return table;
        JSONArray rows = o.optJSONArray("rows");
        if (rows != null) {
            for (int i = 0; i < rows.length(); i++) {
                List<DocxBuilder.Cell> row = new ArrayList<>();
                JSONArray cells = rows.optJSONArray(i);
                if (cells != null) {
                    for (int j = 0; j < cells.length(); j++) row.add(parseDocxCell(cells.opt(j)));
                }
                table.rows.add(row);
            }
        }
        JSONArray widths = o.optJSONArray("colWidthsPt");
        if (widths != null) {
            table.colWidthsPt = new ArrayList<>();
            for (int i = 0; i < widths.length(); i++) table.colWidthsPt.add(widths.optDouble(i));
        }
        if (o.has("headerRows")) table.headerRows = o.optInt("headerRows");
        if (o.has("shadeHeader")) table.shadeHeader = o.optString("shadeHeader");
        if (o.has("borderColor")) table.borderColor = o.optString("borderColor");
        if (o.has("fontSize")) table.fontSizePt = o.optDouble("fontSize");
        if (o.has("align")) table.align = o.optString("align");
        return table;
    }

    private static java.util.List<DocxBuilder.Block> parseDocxBlocks(JSONArray arr) throws Exception {
        java.util.List<DocxBuilder.Block> blocks = new ArrayList<>();
        if (arr == null) return blocks;
        for (int i = 0; i < arr.length(); i++) {
            Object raw = arr.opt(i);
            DocxBuilder.Block block = new DocxBuilder.Block();
            if (raw instanceof JSONObject) {
                JSONObject o = (JSONObject) raw;
                String type = o.optString("type", "paragraph");
                block.kind = type;
                if ("table".equalsIgnoreCase(type)) {
                    block.table = parseDocxTable(o);
                } else {
                    block.para = parseDocxPara(o);
                    block.headingLevel = o.optInt("level", 1);
                }
            } else if (raw != null) {
                block.kind = "paragraph";
                block.para = new DocxBuilder.Para();
                block.para.text = String.valueOf(raw);
            }
            blocks.add(block);
        }
        return blocks;
    }

    private static DocxBuilder.Page parseDocxPage(JSONObject o) {
        DocxBuilder.Page page = new DocxBuilder.Page();
        if (o == null) return page;
        if (o.has("size")) page.size = o.optString("size", "A4");
        double uniform = o.has("marginMm") ? o.optDouble("marginMm") : -1;
        if (uniform >= 0) {
            page.marginTopMm = page.marginRightMm = page.marginBottomMm = page.marginLeftMm = uniform;
        }
        if (o.has("marginTopMm")) page.marginTopMm = o.optDouble("marginTopMm");
        if (o.has("marginRightMm")) page.marginRightMm = o.optDouble("marginRightMm");
        if (o.has("marginBottomMm")) page.marginBottomMm = o.optDouble("marginBottomMm");
        if (o.has("marginLeftMm")) page.marginLeftMm = o.optDouble("marginLeftMm");
        return page;
    }

    private static DocxBuilder.Fonts parseDocxFonts(JSONObject p) {
        DocxBuilder.Fonts fonts = new DocxBuilder.Fonts();
        if (p == null) return fonts;
        if (p.has("fontAscii") && p.optString("fontAscii").length() > 0) fonts.ascii = p.optString("fontAscii");
        if (p.has("fontCs") && p.optString("fontCs").length() > 0) fonts.cs = p.optString("fontCs");
        if (p.has("font") && p.optString("font").length() > 0) {
            fonts.ascii = p.optString("font");
            fonts.cs = p.optString("font");
        }
        return fonts;
    }

    // ------------------------------------------------- XLSX builder JSON input (checkpoint 51)

    private static List<List<String>> parseXlsxRows(JSONArray rowsJson) {
        List<List<String>> rows = new ArrayList<List<String>>();
        if (rowsJson == null) return rows;
        for (int i = 0; i < rowsJson.length(); i++) {
            List<String> row = new ArrayList<String>();
            JSONArray cells = rowsJson.optJSONArray(i);
            if (cells != null) {
                for (int j = 0; j < cells.length(); j++) {
                    Object v = cells.opt(j);
                    row.add(v == null || v == JSONObject.NULL ? "" : String.valueOf(v));
                }
            }
            rows.add(row);
        }
        return rows;
    }

    /**
     * xlsx.create inputs, in priority order: sheets:[{name, rows|content}],
     * a bare rows array (one sheet), or TSV content (one sheet). Strings that
     * look numeric are stored as numbers by XlsxFile; everything else as text.
     */
    private static List<XlsxFile.Sheet> parseXlsxSheets(JSONObject p) {
        List<XlsxFile.Sheet> sheets = new ArrayList<XlsxFile.Sheet>();
        JSONArray sheetsJson = p.optJSONArray("sheets");
        if (sheetsJson != null && sheetsJson.length() > 0) {
            for (int i = 0; i < sheetsJson.length(); i++) {
                JSONObject s = sheetsJson.optJSONObject(i);
                if (s == null) continue;
                XlsxFile.Sheet sheet = new XlsxFile.Sheet();
                String name = s.optString("name", "");
                if (!name.trim().isEmpty()) sheet.name = name.trim();
                if (s.optJSONArray("rows") != null) {
                    sheet.rows.addAll(parseXlsxRows(s.optJSONArray("rows")));
                } else if (s.has("content")) {
                    sheet.rows.addAll(XlsxFile.rowsFromTsv(s.optString("content", "")));
                }
                sheets.add(sheet);
            }
            return sheets;
        }
        XlsxFile.Sheet only = new XlsxFile.Sheet();
        if (p.optJSONArray("rows") != null) {
            only.rows.addAll(parseXlsxRows(p.optJSONArray("rows")));
        } else if (p.has("content")) {
            only.rows.addAll(XlsxFile.rowsFromTsv(p.optString("content", "")));
        }
        sheets.add(only);
        return sheets;
    }

    /** Sheet-text rendering for xlsx_read/setCell results: tab-joined rows under a sheet header. */
    private static String xlsxSheetsText(List<XlsxFile.Sheet> sheets) {
        StringBuilder sb = new StringBuilder();
        for (XlsxFile.Sheet sheet : sheets) {
            if (sb.length() > 0) sb.append('\n');
            sb.append("=== شیت: ").append(sheet.name).append(" ===\n");
            for (List<String> row : sheet.rows) {
                for (int c = 0; c < row.size(); c++) {
                    if (c > 0) sb.append('\t');
                    sb.append(row.get(c) == null ? "" : row.get(c));
                }
                sb.append('\n');
                if (sb.length() > DocumentEditor.MAX_TEXT_CHARS) {
                    return sb.substring(0, DocumentEditor.MAX_TEXT_CHARS) + DocumentEditor.TRUNCATION_NOTE;
                }
            }
        }
        return sb.toString();
    }

    private static String documentPath(String raw, String extension) {
        String path = String.valueOf(raw == null ? "" : raw).trim();
        if (path.isEmpty() || !path.toLowerCase(Locale.ROOT).endsWith(extension)) {
            throw new IllegalArgumentException("مسیر فایل باید پسوند " + extension + " داشته باشد.");
        }
        return path;
    }

    /**
     * Utilities the device shell is asked about. Android ships toybox with
     * roughly this set in /system/bin (see system/core shell_and_utilities);
     * anything missing is reported honestly instead of being promised.
     */
    // ONE canonical list, mirrored verbatim in app.js BASH_PROBE_UTILITIES
    // (checkpoint 49 unified the two copies; tests/bash-range asserts equality).
    private static final List<String> SHELL_PROBE_COMMANDS = java.util.Arrays.asList(
            "sh", "awk", "sed", "grep", "egrep", "fgrep", "cut", "sort", "uniq", "tr", "wc", "head", "tail", "cat", "nl",
            "tac", "rev", "paste", "join", "fold", "fmt", "expand", "unexpand", "tee", "split", "csplit", "comm", "cmp",
            "diff", "patch", "xxd", "od", "strings", "iconv", "dos2unix", "unix2dos", "find", "xargs", "stat", "ls", "du",
            "df", "realpath", "readlink", "basename", "dirname", "mkdir", "rmdir", "rm", "cp", "mv", "ln", "touch",
            "chmod", "chown", "chgrp", "umask", "mktemp", "install", "tar", "gzip", "gunzip", "zcat", "bzip2", "bzcat",
            "xz", "cpio", "unzip", "zip", "base64", "base32", "md5sum", "sha1sum", "sha256sum", "sha512sum", "cksum",
            "sum", "uuidgen", "seq", "expr", "printf", "yes", "true", "false", "test", "timeout", "sleep", "usleep",
            "date", "cal", "uname", "hostname", "id", "whoami", "logname", "groups", "env", "printenv", "getconf", "nproc",
            "ps", "top", "pgrep", "pkill", "kill", "killall", "nice", "nohup", "setsid", "time", "watch", "file", "which",
            "clear", "truncate", "fallocate", "sync", "fsync", "less", "more", "vi", "ed", "bc", "dc", "factor", "shuf",
            "toybox", "busybox", "curl", "wget", "openssl", "nc", "ping", "python3", "python", "node", "php",
            "go", "java", "javac", "kotlin", "kotlinc", "dart", "flutter", "rustc", "cargo", "git", "dd",
            "mkfifo", "shred", "hexdump");

    private JSONObject handleBlocking(String method, JSONObject p) throws Exception {
        switch (method) {
            case "http.request":
            case "http.get":
            case "http.post":
                return handleHttp(method, p);
            case "app.ping":
                return new JSONObject().put("ok", true).put("pong", System.currentTimeMillis());
            case "store.list":
                return new JSONObject().put("clones", store.listClones());
            case "store.create":
                return new JSONObject().put("clone", store.createClone(p.optString("name", "فضای من"), p.optString("prompt", "")));
            case "store.read":
                return new JSONObject().put("clone", store.readMeta(p.getString("id")));
            case "store.update":
                return new JSONObject().put("clone", store.updateClone(
                        p.getString("id"),
                        p.has("name") ? p.getString("name") : null,
                        p.has("prompt") ? p.getString("prompt") : null));
            case "store.save":
                store.saveMessages(p.getString("id"), p.optJSONArray("messages"));
                return new JSONObject().put("ok", true);
            case "store.delete": {
                store.deleteClone(p.getString("id"));
                return new JSONObject().put("ok", true);
            }
            case "fs.list":
                return new JSONObject().put("entries", store.listDir(p.getString("id"), p.optString("path", ""), p.optInt("depth", 2)));
            case "fs.read": {
                String content = store.readFile(p.getString("id"), p.optString("path", ""), p.optInt("maxBytes", WorkspaceStore.MAX_FILE_BYTES));
                return new JSONObject().put("content", content);
            }
            case "fs.write":
                return store.writeFile(p.getString("id"), p.optString("path", ""), p.optString("content", ""), p.optBoolean("append", false));
            case "fs.writeBinary": {
                byte[] bytes;
                try {
                    bytes = Base64.decode(p.optString("base64", ""), Base64.DEFAULT);
                } catch (Exception e) {
                    throw new IllegalArgumentException("دادهٔ تصویری معتبر نیست.");
                }
                return store.writeBytes(p.getString("id"), p.optString("path", ""), bytes);
            }
            case "fs.readBinary": {
                byte[] bytes = store.readBytes(p.getString("id"), p.optString("path", ""));
                String mime = p.optString("mime", "image/jpeg");
                return new JSONObject().put("dataUrl", "data:" + mime + ";base64," + Base64.encodeToString(bytes, Base64.NO_WRAP));
            }
            case "docx.read": {
                String path = documentPath(p.optString("path", ""), ".docx");
                return new JSONObject().put("path", path).put("text", DocumentEditor.readDocx(store.readBytes(p.getString("id"), path)));
            }
            case "docx.create": {
                String path = documentPath(p.optString("path", ""), ".docx");
                // Checkpoint 42: structured blocks get the precise builder
                // (headings, alignment, RTL, framed tables, page setup);
                // a bare content string keeps the legacy plain-text path.
                if (p.has("blocks") && p.optJSONArray("blocks") != null) {
                    java.util.List<DocxBuilder.Block> blocks = parseDocxBlocks(p.optJSONArray("blocks"));
                    byte[] bytes = DocxBuilder.create(blocks, parseDocxPage(p.optJSONObject("page")), parseDocxFonts(p));
                    return store.writeBytes(p.getString("id"), path, bytes)
                            .put("format", "docx").put("rich", true).put("blocks", blocks.size());
                }
                // Checkpoint 51: an empty legacy content used to succeed and
                // silently write an empty document (diagnostic turn 4: the
                // model passed blocks:[] and no content; the app reported
                // success for a contentless file). The JS layer guards too.
                String legacyContent = p.optString("content", "");
                if (legacyContent.trim().isEmpty()) {
                    throw new IllegalArgumentException("محتوای سند خالی است؛ متن یا بلوک بفرستید.");
                }
                byte[] bytes = DocumentEditor.createDocx(legacyContent);
                return store.writeBytes(p.getString("id"), path, bytes).put("format", "docx").put("rich", false);
            }
            case "docx.toPdf": {
                String source = documentPath(p.optString("path", ""), ".docx");
                String output = documentPath(p.optString("outputPath", ""), ".pdf");
                if (source.equals(output)) throw new IllegalArgumentException("مسیر فایل ورودی و خروجی نمی‌توانند یکی باشند.");
                String cloneId = p.getString("id");
                byte[] docxBytes = store.readBytes(cloneId, source, 8 * 1024 * 1024);
                // Checkpoint 42: an explicit mode:"text" (the user complained
                // the output is a picture / wants selectable text) builds the
                // honest plain-text PDF directly instead of repeating the
                // faithful picture route. Default remains faithful-first.
                if ("text".equals(p.optString("mode", "faithful"))) {
                    String text = DocumentEditor.readDocx(docxBytes);
                    byte[] pdf = DocumentEditor.createPdf(text);
                    // Checkpoint 47: the direction is reported from the source text
                    // and re-checked against the text the PDF actually carries, so
                    // "right-to-left" is evidence and not a promise.
                    String extracted = "unverified";
                    try { extracted = DocumentEditor.pdfTextDirection(pdf); } catch (Throwable ignored) { }
                    return store.writeBytes(cloneId, output, pdf)
                            .put("source", source)
                            .put("format", "pdf")
                            .put("faithful", false)
                            .put("mode", "text")
                            .put("direction", RtlText.documentDirection(text))
                            .put("directionLabel", RtlText.directionLabel(text))
                            .put("rtlParagraphs", RtlText.rtlParagraphCount(text))
                            .put("paragraphs", RtlText.nonEmptyParagraphCount(text))
                            .put("extractedDirection", extracted)
                            .put("conversionNote", "نسخهٔ متنی راست‌به‌چپ ساخته شد (متن واقعی و قابل انتخاب/کپی)؛ "
                                    + "جهت: " + RtlText.directionLabel(text)
                                    + "؛ چیدمان تصویری سند اصلی مثل جدول و قاب‌ها به‌صورت خطوط متن آمده و ظاهر دقیق Word را ندارد.");
                }
                // Faithful route first: DOCX -> HTML (DocxHtml) -> on-device WebView
                // raster pages -> PDF sized from the document's own sectPr.
                // Any failure falls back to the honest plain-text route, labelled
                // text-fallback; nothing is ever claimed faithful unless it is.
                try {
                    DocxHtml.Result meta = DocxHtml.convert(docxBytes);
                    FaithfulPdfPrinter.Result printed = FaithfulPdfPrinter.printHtml(activity, meta.html, meta);
                    // Checkpoint 47: the ink check inside the printer samples the
                    // bitmaps it drew, not the file it wrote. On the user's device
                    // that gap produced a "successful" white page twice. Verify the
                    // produced bytes before anything is called faithful.
                    PdfContentCheck.Report content = PdfContentCheck.inspect(printed.bytes);
                    if (!content.usable()) {
                        throw new IllegalStateException("خروجی PDF چیدمانی خالی است (" + content.summary() + ")");
                    }
                    String noteText = "تبدیل دقیق با حفظ چیدمان انجام شد (فونت، اندازه، جدول، تصویر، تراز و راست‌به‌چپ)؛ متن صفحات به‌صورت تصویر است و قابل انتخاب نیست.";
                    if (meta.note != null && !meta.note.isEmpty()) noteText += " تقریب‌های اعمال‌شده: " + meta.note;
                    return store.writeBytes(cloneId, output, printed.bytes, WorkspaceStore.MAX_BINARY_BYTES)
                            .put("source", source)
                            .put("format", "pdf")
                            .put("faithful", true)
                            .put("mode", "faithful-layout")
                            .put("conversionNote", noteText)
                            .put("paragraphs", meta.paragraphs)
                            .put("tables", meta.tables)
                            .put("images", meta.images)
                            .put("pages", printed.pages)
                            .put("inkRatio", Math.round(printed.inkRatio * 10000.0) / 10000.0)
                            .put("contentCheck", content.summary())
                            .put("directionHtml", meta.html != null && meta.html.contains("dir=\"rtl\"") ? "rtl" : "ltr")
                            .put("approximations", meta.note == null ? "" : meta.note);
                } catch (Throwable faithfulError) {
                    String reason = String.valueOf(faithfulError.getMessage());
                    if (reason.length() > 240) reason = reason.substring(0, 240);
                    String text = DocumentEditor.readDocx(docxBytes);
                    byte[] pdf = DocumentEditor.createPdf(text);
                    String extracted = "unverified";
                    try { extracted = DocumentEditor.pdfTextDirection(pdf); } catch (Throwable ignored) { }
                    return store.writeBytes(cloneId, output, pdf)
                            .put("source", source)
                            .put("format", "pdf")
                            .put("faithful", false)
                            .put("mode", "text-fallback")
                            .put("direction", RtlText.documentDirection(text))
                            .put("directionLabel", RtlText.directionLabel(text))
                            .put("rtlParagraphs", RtlText.rtlParagraphCount(text))
                            .put("paragraphs", RtlText.nonEmptyParagraphCount(text))
                            .put("extractedDirection", extracted)
                            .put("conversionNote", "تبدیل دقیق ممکن نشد (" + reason + ")؛ نسخهٔ متنی "
                                    + RtlText.directionLabel(text) + " ساخته شد و چیدمان/تصاویر/جدول‌ها حفظ نشده‌اند.")
                            .put("fallbackReason", reason);
                }
            }
            case "docx.replace": {
                String source = documentPath(p.optString("path", ""), ".docx");
                String output = documentPath(p.optString("outputPath", ""), ".docx");
                if (source.equals(output)) throw new IllegalArgumentException("برای حفظ نسخهٔ اصلی، مسیر خروجی DOCX باید جدا باشد.");
                DocumentEditor.EditResult result = DocumentEditor.replaceDocx(store.readBytes(p.getString("id"), source), p.optString("find", ""), p.optString("replace", ""));
                JSONObject replaced = store.writeBytes(p.getString("id"), output, result.data).put("replacements", result.replacements).put("source", source);
                try { replaced.put("text", DocumentEditor.readDocx(result.data)); } catch (Throwable ignored) { }
                return replaced;
            }
            case "docx.setCell": {
                // Fill one table cell (even an empty form cell) in a copy of
                // the document; the original is never overwritten.
                String source = documentPath(p.optString("path", ""), ".docx");
                String output = documentPath(p.optString("outputPath", ""), ".docx");
                if (source.equals(output)) throw new IllegalArgumentException("برای حفظ نسخهٔ اصلی، مسیر خروجی DOCX باید جدا باشد.");
                DocxBuilder.Cell cell = new DocxBuilder.Cell();
                cell.text = p.optString("text", "");
                if (p.has("bold")) cell.bold = p.optBoolean("bold");
                cell.align = p.has("align") ? p.optString("align") : null;
                cell.shade = p.has("shade") ? p.optString("shade") : null;
                if (p.has("rtl")) cell.rtl = p.optBoolean("rtl");
                if (p.has("size")) cell.sizePt = p.optDouble("size");
                byte[] changed = DocxBuilder.setCellText(store.readBytes(p.getString("id"), source, 8 * 1024 * 1024),
                        p.optInt("table", 0), p.optInt("row", 0), p.optInt("col", 0), cell);
                JSONObject setCell = store.writeBytes(p.getString("id"), output, changed)
                        .put("source", source).put("table", p.optInt("table", 0))
                        .put("row", p.optInt("row", 0)).put("col", p.optInt("col", 0));
                try { setCell.put("text", DocumentEditor.readDocx(changed)); } catch (Throwable ignored) { }
                return setCell;
            }
            case "docx.append": {
                String source = documentPath(p.optString("path", ""), ".docx");
                String output = documentPath(p.optString("outputPath", ""), ".docx");
                if (source.equals(output)) throw new IllegalArgumentException("برای حفظ نسخهٔ اصلی، مسیر خروجی DOCX باید جدا باشد.");
                java.util.List<DocxBuilder.Block> blocks;
                if (p.has("blocks") && p.optJSONArray("blocks") != null) {
                    blocks = parseDocxBlocks(p.optJSONArray("blocks"));
                } else {
                    // Legacy plain content: one paragraph per line.
                    blocks = new ArrayList<>();
                    for (String line : p.optString("content", "").split("\\r?\\n", -1)) {
                        DocxBuilder.Block b = new DocxBuilder.Block();
                        b.para = new DocxBuilder.Para();
                        b.para.text = line;
                        blocks.add(b);
                    }
                }
                byte[] changed = DocxBuilder.appendBlocks(store.readBytes(p.getString("id"), source, 8 * 1024 * 1024),
                        blocks, parseDocxFonts(p));
                JSONObject appended = store.writeBytes(p.getString("id"), output, changed)
                        .put("source", source).put("appendedBlocks", blocks.size());
                try { appended.put("text", DocumentEditor.readDocx(changed)); } catch (Throwable ignored) { }
                return appended;
            }
            case "pdf.read": {
                String path = documentPath(p.optString("path", ""), ".pdf");
                return new JSONObject().put("path", path).put("text", DocumentEditor.readPdf(activity, store.readBytes(p.getString("id"), path)));
            }
            case "pdf.create": {
                String path = documentPath(p.optString("path", ""), ".pdf");
                return store.writeBytes(p.getString("id"), path, DocumentEditor.createPdf(p.optString("content", ""))).put("format", "pdf");
            }
            case "pdf.appendPage": {
                String source = documentPath(p.optString("path", ""), ".pdf");
                String output = documentPath(p.optString("outputPath", ""), ".pdf");
                if (source.equals(output)) throw new IllegalArgumentException("برای حفظ نسخهٔ اصلی، مسیر خروجی PDF باید جدا باشد.");
                byte[] changed = DocumentEditor.appendPdfPage(activity, store.readBytes(p.getString("id"), source), p.optString("content", ""));
                return store.writeBytes(p.getString("id"), output, changed).put("source", source).put("appendedPage", true);
            }
            // ---- Checkpoint 51: XLSX / RTF office tools (XlsxFile / RtfFile) ----
            case "xlsx.read": {
                String path = documentPath(p.optString("path", ""), ".xlsx");
                java.util.List<XlsxFile.Sheet> sheets = XlsxFile.read(
                        store.readBytes(p.getString("id"), path, XlsxFile.MAX_XLSX_BYTES));
                JSONArray names = new JSONArray();
                for (XlsxFile.Sheet s : sheets) names.put(s.name);
                return new JSONObject().put("path", path).put("sheetNames", names)
                        .put("text", xlsxSheetsText(sheets));
            }
            case "xlsx.create": {
                String path = documentPath(p.optString("path", ""), ".xlsx");
                java.util.List<XlsxFile.Sheet> sheets = parseXlsxSheets(p);
                return store.writeBytes(p.getString("id"), path, XlsxFile.create(sheets))
                        .put("format", "xlsx").put("sheets", sheets.size());
            }
            case "xlsx.setCell": {
                String source = documentPath(p.optString("path", ""), ".xlsx");
                String output = documentPath(p.optString("outputPath", ""), ".xlsx");
                if (source.equals(output)) throw new IllegalArgumentException("برای حفظ نسخهٔ اصلی، مسیر خروجی XLSX باید جدا باشد.");
                byte[] changed = XlsxFile.setCell(
                        store.readBytes(p.getString("id"), source, XlsxFile.MAX_XLSX_BYTES),
                        p.optString("sheet", ""), p.optString("cell", ""), p.optString("text", ""));
                JSONObject written = store.writeBytes(p.getString("id"), output, changed)
                        .put("source", source).put("sheet", p.optString("sheet", "")).put("cell", p.optString("cell", ""));
                try { written.put("text", xlsxSheetsText(XlsxFile.read(changed))); } catch (Throwable ignored) { }
                return written;
            }
            case "rtf.read": {
                String path = documentPath(p.optString("path", ""), ".rtf");
                String text = RtfFile.read(store.readBytes(p.getString("id"), path, RtfFile.MAX_RTF_BYTES));
                if (text.length() > DocumentEditor.MAX_TEXT_CHARS) {
                    text = text.substring(0, DocumentEditor.MAX_TEXT_CHARS) + DocumentEditor.TRUNCATION_NOTE;
                }
                return new JSONObject().put("path", path).put("text", text);
            }
            case "rtf.create": {
                String path = documentPath(p.optString("path", ""), ".rtf");
                String content = p.optString("content", "");
                if (content.trim().isEmpty()) {
                    throw new IllegalArgumentException("محتوای سند RTF خالی است؛ متن بفرستید.");
                }
                return store.writeBytes(p.getString("id"), path, RtfFile.create(content)).put("format", "rtf");
            }
            case "rtf.replace": {
                String source = documentPath(p.optString("path", ""), ".rtf");
                String output = documentPath(p.optString("outputPath", ""), ".rtf");
                if (source.equals(output)) throw new IllegalArgumentException("برای حفظ نسخهٔ اصلی، مسیر خروجی RTF باید جدا باشد.");
                RtfFile.ReplaceResult replaced = RtfFile.replace(
                        store.readBytes(p.getString("id"), source, RtfFile.MAX_RTF_BYTES),
                        p.optString("find", ""), p.optString("replace", ""));
                return store.writeBytes(p.getString("id"), output, replaced.bytes)
                        .put("source", source).put("replacements", replaced.replacements)
                        .put("formattingReset", replaced.formattingReset);
            }
            case "file.saveImage": {
                byte[] bytes = Base64.decode(p.optString("base64", ""), Base64.DEFAULT);
                if (bytes.length == 0) throw new IllegalArgumentException("تصویری برای ذخیره نیست.");
                String name = p.optString("name", "aaicl-image.jpg");
                String mime = p.optString("mime", "image/jpeg");
                return saveImageToGallery(name, mime, bytes);
            }
            case "fs.mkdir":
                return store.makeDir(p.getString("id"), p.optString("path", ""));
            case "fs.delete":
                return store.deletePath(p.getString("id"), p.optString("path", ""));
            case "fs.move":
                return store.movePath(p.getString("id"), p.optString("from", ""), p.optString("to", ""));
            case "fs.search":
                return new JSONObject().put("hits", store.search(p.getString("id"), p.optString("query", "")));
            case "fs.stats": {
                WorkspaceStore.Stats stats = store.stats(p.getString("id"));
                return new JSONObject().put("files", stats.files).put("folders", stats.folders).put("bytes", stats.bytes);
            }
            case "backup.export":
                return new JSONObject().put("json", store.exportAll());
            case "backup.import":
                return store.importAll(p.optString("json", ""));
            case "storage.info":
                return storageInfo();
            // ---- Checkpoint 45: real on-device shell (wide command surface) ----
            case "shell.run": {
                String id = p.getString("id");
                File workdir = store.workspaceDir(id);
                String cwdRaw = p.optString("cwd", "").trim();
                File cwd = cwdRaw.isEmpty() ? workdir : PathPolicy.resolve(workdir, cwdRaw);
                if (!cwd.isDirectory() && !cwd.mkdirs()) throw new IllegalArgumentException("پوشهٔ اجرای دستور پیدا نشد.");
                Map<String, String> env = new java.util.LinkedHashMap<String, String>();
                JSONObject envObj = p.optJSONObject("env");
                if (envObj != null) {
                    java.util.Iterator<String> keys = envObj.keys();
                    while (keys.hasNext()) {
                        String key = keys.next();
                        Object value = envObj.opt(key);
                        if (value != null && value != JSONObject.NULL) env.put(key, String.valueOf(value));
                    }
                }
                ShellRunner.Result run = ShellRunner.run(cwd, p.optString("code", ""),
                        p.optLong("timeoutMs", 30000L), p.optInt("maxOutput", ShellRunner.MAX_OUTPUT_CHARS),
                        env, p.has("stdin") ? p.optString("stdin", "") : null, p.optString("shell", ""),
                        p.optBoolean("session", false));
                JSONObject out = new JSONObject();
                boolean ok = !run.spawnFailed && !run.syntaxError && !run.timedOut && run.exitCode == 0;
                out.put("ok", ok);
                out.put("stdout", run.stdout);
                out.put("stderr", run.stderr);
                out.put("exitCode", run.exitCode);
                out.put("timedOut", run.timedOut);
                out.put("truncatedOut", run.truncatedOut);
                out.put("truncatedErr", run.truncatedErr);
                out.put("syntaxError", run.syntaxError);
                out.put("spawnFailed", run.spawnFailed);
                out.put("childrenKilled", run.childrenKilled);
                out.put("session", p.optBoolean("session", false));
                out.put("sessionRestored", run.sessionRestored);
                out.put("sessionSaved", run.sessionSaved);
                out.put("elapsedMs", run.elapsedMs);
                out.put("shell", run.shell);
                out.put("cwd", run.cwd);
                out.put("error", run.error);
                JSONArray utils = new JSONArray();
                for (String u : run.utilities) utils.put(u);
                out.put("utilities", utils);
                out.put("runner", "device-shell");
                return out;
            }
            case "shell.capabilities": {
                List<String> probed = ShellRunner.probeUtilities(p.optString("shell", ""), SHELL_PROBE_COMMANDS);
                JSONObject out = new JSONObject();
                out.put("ok", true);
                out.put("shell", ShellRunner.findShell(p.optString("shell", "")));
                // Capability discovery must work even before a workspace exists,
                // otherwise a missing clone would look like a missing shell.
                boolean sandboxWritable = false;
                try {
                    String cloneId = p.optString("id", "");
                    if (!cloneId.isEmpty()) sandboxWritable = store.workspaceDir(cloneId).isDirectory();
                } catch (Exception ignored) {
                    sandboxWritable = false;
                }
                out.put("sandboxWritable", sandboxWritable);
                JSONArray found = new JSONArray();
                for (String u : probed) found.put(u);
                out.put("utilities", found);
                JSONArray missing = new JSONArray();
                for (String u : SHELL_PROBE_COMMANDS) if (!probed.contains(u)) missing.put(u);
                out.put("missing", missing);
                return out;
            }
            case "screen.capture":
                // Checkpoint 51: captureScreenshot existed since checkpoint 49
                // but this dispatch case was never written, so every model
                // screenshot call fell into the default "unknown method" reply
                // (diagnostic 2027-01-01: 4 failed calls, loop stopped). The
                // JS-side mock tests passed because the mock implemented the
                // method itself; tests/native-contract.test.cjs now asserts
                // that every JS-called method exists in this switch.
                return captureScreenshot(p);
            case "backup.saveFile": {
                pendingBackup = p.optString("json", "");
                if (host == null) return new JSONObject().put("error", "ذخیره‌سازی فایل در این محیط ممکن نیست.");
                host.launchSaveBackupPicker(REQUEST_SAVE_BACKUP);
                return new JSONObject().put("requested", true);
            }
            default:
                return new JSONObject().put("error", "متد ناشناخته: " + method);
        }
    }

    /**
     * Saves an image where the user can find it again with the phone's own apps:
     * the Pictures collection on API 29+, and the app's pictures folder before that
     * (no storage permission is required on either path).
     */
    private JSONObject saveImageToGallery(String name, String mime, byte[] bytes) throws Exception {
        String safeName = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (safeName.isEmpty()) safeName = "aaicl-image.jpg";
        JSONObject result = new JSONObject();
        if (Build.VERSION.SDK_INT >= 29) {
            android.content.ContentValues values = new android.content.ContentValues();
            values.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, safeName);
            values.put(android.provider.MediaStore.Images.Media.MIME_TYPE, mime);
            values.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
                    android.os.Environment.DIRECTORY_PICTURES + "/AAICL");
            android.net.Uri target = activity.getContentResolver()
                    .insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
            if (target == null) throw new java.io.IOException("ساخت فایل در گالری ممکن نشد.");
            try (java.io.OutputStream out = activity.getContentResolver().openOutputStream(target)) {
                if (out == null) throw new java.io.IOException("نوشتن در گالری ممکن نشد.");
                out.write(bytes);
                out.flush();
            }
            result.put("ok", true);
            result.put("name", safeName);
            result.put("bytes", bytes.length);
            result.put("where", "گالری تصاویر");
            result.put("uri", String.valueOf(target));
            return result;
        }
        java.io.File dir = activity.getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES);
        if (dir == null) dir = new java.io.File(activity.getFilesDir(), "pictures");
        java.io.File folder = new java.io.File(dir, "AAICL");
        if (!folder.isDirectory() && !folder.mkdirs()) throw new java.io.IOException("ساخت پوشه ممکن نشد.");
        java.io.File file = new java.io.File(folder, safeName);
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
            out.write(bytes);
        }
        result.put("ok", true);
        result.put("name", safeName);
        result.put("bytes", bytes.length);
        result.put("where", folder.getAbsolutePath());
        result.put("path", file.getAbsolutePath());
        return result;
    }

    /** Device storage numbers plus the space the app itself uses. */
    private JSONObject storageInfo() {
        JSONObject info = new JSONObject();
        try {
            java.io.File dir = activity.getFilesDir();
            android.os.StatFs stat = new android.os.StatFs(dir.getPath());
            long free = stat.getAvailableBytes();
            long total = stat.getTotalBytes();
            info.put("freeBytes", free);
            info.put("totalBytes", total);
            info.put("filesDir", dir.getAbsolutePath());
        } catch (Exception ignored) {
            // storage numbers are informational only
        }
        try {
            info.put("spaces", store.listClones().length());
            info.put("appBytes", store.totalBytes());
        } catch (Exception ignored) {
            // remaining fields are informational only
        }
        return info;
    }

    private String pendingBackup = "";
    private String pendingImageBase64 = "";
    private String pendingImageName = "";
    private byte[] pendingWorkspaceBytes;
    private String pendingWorkspaceName = "";

    /** Writes one workspace file to a user-selected destination via SAF. */
    public void onWorkspaceFileSaved(Uri uri) {
        if (uri == null) {
            pendingWorkspaceBytes = null; pendingWorkspaceName = "";
            emitSimpleEvent("workspaceexport", "cancelled", true); return;
        }
        final byte[] bytes = pendingWorkspaceBytes; final String name = pendingWorkspaceName;
        pendingWorkspaceBytes = null; pendingWorkspaceName = "";
        io.execute(() -> {
            JSONObject payload = new JSONObject();
            try (OutputStream out = activity.getContentResolver().openOutputStream(uri, "wt")) {
                if (out == null) throw new IllegalStateException("فایل برای نوشتن باز نشد.");
                if (bytes == null) throw new IllegalStateException("دادهٔ فایل آماده نیست.");
                out.write(bytes); out.flush();
                payload.put("ok", true).put("bytes", bytes.length).put("name", name);
            } catch (Exception e) { payload = error(e); try { payload.put("ok", false); } catch (Exception ignored) { } }
            emitEvent("workspaceexport", payload);
        });
    }

    /** Writes the pending image bytes to the file the user picked. */
    public void onImageSaved(Uri uri) {
        if (uri == null) {
            pendingImageBase64 = "";
            pendingImageName = "";
            emitSimpleEvent("filesave", "cancelled", true);
            return;
        }
        final String base64 = pendingImageBase64;
        final String name = pendingImageName;
        pendingImageBase64 = "";
        pendingImageName = "";
        io.execute(() -> {
            JSONObject payload = new JSONObject();
            try {
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                try (java.io.OutputStream out = activity.getContentResolver().openOutputStream(uri, "wt")) {
                    if (out == null) throw new IllegalStateException("فایل برای نوشتن باز نشد.");
                    out.write(bytes);
                    out.flush();
                }
                payload.put("ok", true);
                payload.put("bytes", bytes.length);
                payload.put("name", name);
                payload.put("uri", String.valueOf(uri));
            } catch (Exception e) {
                payload = error(e);
                try {
                    payload.put("ok", false);
                } catch (Exception ignored) {
                    // best effort
                }
            }
            emitEvent("filesave", payload);
        });
    }

    /** Writes the pending backup JSON to a file the user picked. */
    public void onBackupSaved(Uri uri) {
        if (uri == null) {
            emitSimpleEvent("backup", "cancelled", true);
            return;
        }
        final String json = pendingBackup;
        pendingBackup = "";
        io.execute(() -> {
            JSONObject payload = new JSONObject();
            try (java.io.OutputStream out = activity.getContentResolver().openOutputStream(uri, "wt")) {
                if (out == null) throw new IllegalStateException("فایل برای نوشتن باز نشد.");
                out.write(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                out.flush();
                payload.put("ok", true);
                payload.put("bytes", json.length());
                payload.put("name", String.valueOf(uri.getLastPathSegment()));
            } catch (Exception e) {
                payload = error(e);
                try {
                    payload.put("ok", false);
                } catch (Exception ignored) {
                    // best effort
                }
            }
            emitEvent("backup", payload);
        });
    }

    private JSONObject deviceInfo() {
        JSONObject info = new JSONObject();
        try {
            PackageInfo pkg = activity.getPackageManager().getPackageInfo(activity.getPackageName(), 0);
            info.put("versionName", pkg.versionName == null ? "" : pkg.versionName);
            info.put("versionCode", Build.VERSION.SDK_INT >= 28 ? pkg.getLongVersionCode() : pkg.versionCode);
        } catch (Exception ignored) {
            // version info is optional
        }
        try {
            List<String> abis = new ArrayList<>();
            if (Build.VERSION.SDK_INT >= 21) {
                for (String abi : Build.SUPPORTED_ABIS) abis.add(abi);
            }
            info.put("abis", new JSONArray(abis));
        } catch (Exception ignored) {
            // ABIs are informational only
        }
        try {
            info.put("sdk", Build.VERSION.SDK_INT);
            info.put("manufacturer", Build.MANUFACTURER == null ? "" : Build.MANUFACTURER);
            info.put("model", Build.MODEL == null ? "" : Build.MODEL);
            info.put("package", activity.getPackageName());
            info.put("ttsReady", ttsReady);
        } catch (Exception ignored) {
            // remaining fields are informational only
        }
        return info;
    }

    // ------------------------------------------------------------------ native HTTP
    // Requests made from the WebView are subject to CORS. The service answers the
    // image endpoints without an Access-Control-Allow-Origin header, so the browser
    // drops those responses before the page can read them. A native request is not
    // subject to CORS, so the app performs its API calls here and returns the body.
    private static final int HTTP_CONNECT_TIMEOUT_MS = 20000;
    private static final int HTTP_READ_TIMEOUT_MS = 300000;
    private static final int HTTP_MAX_BYTES = 24 * 1024 * 1024;

    /**
     * Checkpoint 49 screenshot capture. Contract:
     * <ul>
     *   <li>params: {@code id} (clone), {@code url} (empty = current app page),
     *       {@code fullPage}, {@code path} (workspace-relative image path)</li>
     *   <li>result: WorkspaceStore.writeBytes fields (ok/path/bytes) plus
     *       width/height/format and a {@code dataUrl} for the JS vision step.
     *       Space is capped by MAX_BINARY_BYTES; every wait is bounded and
     *       every failure is an exception the JS side surfaces verbatim.</li>
     * </ul>
     * This runs on a background pool thread. WebView work is posted to the UI
     * thread and awaited with latches; the page-load wait therefore never
     * blocks the UI thread (which must stay free to deliver onPageFinished).
     */
    private JSONObject captureScreenshot(JSONObject p) throws Exception {
        final String url = p.optString("url", "").trim();
        final boolean fullPage = p.optBoolean("fullPage", false);
        final String path = p.optString("path", "");
        final String cloneId = p.optString("id", "");
        if (cloneId.isEmpty()) {
            throw new IllegalArgumentException("فضای کاری فعالی برای ذخیرهٔ اسکرین‌شات نیست.");
        }
        final Bitmap[] holder = new Bitmap[1];
        final Exception[] failure = new Exception[1];
        final ScreenCapture.Offscreen[] offscreen = new ScreenCapture.Offscreen[1];

        if (!url.isEmpty()) {
            CountDownLatch posted = new CountDownLatch(1);
            main.post(() -> {
                try {
                    offscreen[0] = ScreenCapture.startOffscreen(activity, url);
                } catch (Throwable t) {
                    failure[0] = asException(t);
                } finally {
                    posted.countDown();
                }
            });
            if (!posted.await(15, TimeUnit.SECONDS)) {
                throw new IOException("ساخت وب‌ویو برای اسکرین‌شات بیش از حد طول کشید.");
            }
            if (failure[0] != null) throw failure[0];
            boolean loaded = offscreen[0].awaitLoaded(45000L);
            String loadError = offscreen[0].error();
            if (!loaded || !loadError.isEmpty()) {
                final ScreenCapture.Offscreen dead = offscreen[0];
                main.post(() -> ScreenCapture.destroyQuietly(dead.webView));
                throw new IOException(!loaded
                        ? "صفحه در ۴۵ ثانیه بارگذاری نشد؛ اسکرین‌شات گرفته نشد."
                        : loadError);
            }
        }

        CountDownLatch captured = new CountDownLatch(1);
        main.post(() -> {
            try {
                holder[0] = offscreen[0] != null
                        ? offscreen[0].captureAndDestroy(fullPage)
                        : ScreenCapture.capture(webView, fullPage);
            } catch (Throwable t) {
                failure[0] = asException(t);
            } finally {
                captured.countDown();
            }
        });
        if (!captured.await(30, TimeUnit.SECONDS)) {
            throw new IOException("گرفتن اسکرین‌شات بیش از حد طول کشید.");
        }
        if (failure[0] != null) throw failure[0];

        Bitmap bmp = holder[0];
        if (bmp == null) throw new IOException("اسکرین‌شات نتیجه‌ای برنگرداند.");
        try {
            String lower = path.toLowerCase(Locale.ROOT);
            boolean jpeg = lower.endsWith(".jpg") || lower.endsWith(".jpeg");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            boolean compressed = bmp.compress(
                    jpeg ? Bitmap.CompressFormat.JPEG : Bitmap.CompressFormat.PNG,
                    jpeg ? 88 : 100, bos);
            if (!compressed) throw new IOException("فشرده‌سازی تصویر اسکرین‌شات ممکن نشد.");
            byte[] bytes = bos.toByteArray();
            if (bytes.length == 0) throw new IOException("تصویر اسکرین‌شات خالی است.");
            String mime = jpeg ? "image/jpeg" : "image/png";
            JSONObject written = store.writeBytes(cloneId, path, bytes, WorkspaceStore.MAX_BINARY_BYTES);
            return written
                    .put("width", bmp.getWidth())
                    .put("height", bmp.getHeight())
                    .put("format", jpeg ? "jpeg" : "png")
                    .put("dataUrl", "data:" + mime + ";base64," + Base64.encodeToString(bytes, Base64.NO_WRAP));
        } finally {
            bmp.recycle();
        }
    }

    private static Exception asException(Throwable t) {
        return t instanceof Exception ? (Exception) t : new Exception(String.valueOf(t));
    }

    private JSONObject handleHttp(String method, JSONObject p) throws Exception {
        String url = p.optString("url", "");
        String verb = p.optString("method", "GET").toUpperCase(Locale.ROOT);
        if (!url.startsWith("https://") && !url.startsWith("http://")) {
            return new JSONObject().put("error", "نشانی درخواست معتبر نیست.");
        }
        try {
            Map<String, String> headers = new java.util.LinkedHashMap<>();
            JSONObject given = p.optJSONObject("headers");
            if (given != null) {
                Iterator<String> keys = given.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    headers.put(key, given.optString(key, ""));
                }
            }
            byte[] body = new byte[0];
            String bodyBase64 = p.optString("bodyBase64", "");
            String bodyText = p.optString("body", "");
            if (!bodyBase64.isEmpty()) {
                body = Base64.decode(bodyBase64, Base64.DEFAULT);
            } else if (!bodyText.isEmpty()) {
                body = bodyText.getBytes(StandardCharsets.UTF_8);
            }
            HttpTransport.Result result = HttpTransport.send(url, verb, headers, body,
                    HTTP_CONNECT_TIMEOUT_MS, HTTP_READ_TIMEOUT_MS, HTTP_MAX_BYTES);
            JSONObject out = new JSONObject();
            out.put("status", result.status);
            out.put("ok", result.ok());
            out.put("text", result.text);
            return out;
        } catch (Exception e) {
            JSONObject out = error(e);
            out.put("status", 0);
            out.put("ok", false);
            out.put("errorType", e.getClass().getSimpleName());
            out.put("causeChain", exceptionCauseChain(e));
            return out;
        }
    }

    private static String exceptionCauseChain(Throwable error) {
        StringBuilder out = new StringBuilder();
        Throwable current = error;
        int depth = 0;
        while (current != null && depth < 4) {
            if (depth > 0) out.append(" <- ");
            out.append(current.getClass().getSimpleName());
            String message = current.getMessage();
            if (message != null && !message.trim().isEmpty()) {
                out.append(": ").append(message.trim(), 0, Math.min(message.trim().length(), 180));
            }
            current = current.getCause();
            depth++;
        }
        return out.toString();
    }

    // ------------------------------------------------------------------ plumbing

    private static JSONObject error(Exception e) {
        JSONObject result = new JSONObject();
        String message = e.getMessage();
        if (message == null || message.trim().isEmpty()) message = e.getClass().getSimpleName();
        try {
            result.put("error", message);
        } catch (Exception ignored) {
            // cannot happen for a fresh object
        }
        return result;
    }

    /**
     * JSON allows U+2028/U+2029 inside strings; a JavaScript string literal does
     * not. A tool result that contains one of them would make this whole script
     * fail to parse and the page would wait for a reply that never arrives.
     */
    private static String jsLiteral(String json) {
        return json.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
    }

    private void respond(String requestId, JSONObject payload) {
        final String script = "window.__aaiclNativeResolve && window.__aaiclNativeResolve("
                + JSONObject.quote(requestId) + "," + jsLiteral(payload.toString()) + ");";
        main.post(() -> {
            try {
                webView.evaluateJavascript(script, null);
            } catch (Exception ignored) {
                // the page may be gone
            }
        });
    }

    public void emitEvent(String name, JSONObject payload) {
        final String script = "window.__aaiclNativeEvent && window.__aaiclNativeEvent("
                + JSONObject.quote(name) + "," + jsLiteral(payload.toString()) + ");";
        main.post(() -> {
            try {
                webView.evaluateJavascript(script, null);
            } catch (Exception ignored) {
                // the page may be gone
            }
        });
    }

    public ExecutorService background() {
        return single;
    }
}
