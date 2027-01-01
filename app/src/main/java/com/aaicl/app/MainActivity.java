package com.aaicl.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Single-activity shell. Everything the user sees is the bundled web UI, served
 * from a secure fake HTTPS origin so CORS against the model services works the
 * same way it would from a real web app.
 */
public class MainActivity extends Activity implements NativeBridge.Host {

    private static final String ASSET_HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + ASSET_HOST + "/assets/web/index.html";

    private WebView webView;
    private NativeBridge bridge;
    private WorkspaceStore store;
    private FrameLayout root;

    private PermissionRequest pendingWebPermission;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window window = getWindow();
        window.setStatusBarColor(Color.rgb(11, 18, 32));
        window.setNavigationBarColor(Color.rgb(11, 18, 32));

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.rgb(11, 18, 32));
        webView = new WebView(this);
        webView.setBackgroundColor(Color.rgb(11, 18, 32));
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setTextZoom(100);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        settings.setUserAgentString(settings.getUserAgentString() + " AAICLapp/2.0");
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);

        store = new WorkspaceStore(this);
        bridge = new NativeBridge(this, webView, store, this);
        webView.addJavascriptInterface(bridge, "AAICLNative");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri != null && ASSET_HOST.equals(uri.getHost())) {
                    return serveAsset(uri);
                }
                return super.shouldInterceptRequest(view, request);
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                if (uri == null) return false;
                if (ASSET_HOST.equals(uri.getHost())) return false;
                if ("https".equals(uri.getScheme())) {
                    startActivity(new Intent(Intent.ACTION_VIEW, uri));
                }
                return true;
            }
        });

        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> handleWebPermission(request));
            }

            @Override
            public boolean onJsConfirm(WebView view, String url, String message, android.webkit.JsResult result) {
                if (!START_URL.equals(url)) { result.cancel(); return true; }
                new AlertDialog.Builder(MainActivity.this)
                        .setTitle("تأیید عملیات سند")
                        .setMessage(message)
                        .setNegativeButton("لغو", (dialog, which) -> result.cancel())
                        .setPositiveButton("اجازه می‌دهم", (dialog, which) -> result.confirm())
                        .setOnCancelListener(dialog -> result.cancel())
                        .show();
                return true;
            }
        });

        webView.setOnLongClickListener(v -> true);
        webView.setLongClickable(false);
        webView.setHapticFeedbackEnabled(false);
        webView.loadUrl(START_URL);
    }

    // ------------------------------------------------------------------ asset serving

    private WebResourceResponse serveAsset(Uri uri) {
        String path = uri.getPath();
        if (path == null || !path.startsWith("/assets/")) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", simpleHeaders(), null);
        }
        String relative = path.substring("/assets/".length());
        if (relative.contains("..") || relative.startsWith("/")) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", simpleHeaders(), null);
        }
        try (InputStream in = getAssets().open(relative)) {
            byte[] bytes = readAll(in);
            String mime = mimeFor(relative);
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-cache");
            headers.put("X-Content-Type-Options", "nosniff");
            headers.put("Access-Control-Allow-Origin", "https://" + ASSET_HOST);
            return new WebResourceResponse(mime, "utf-8", 200, "OK", headers, new ByteArrayInputStream(bytes));
        } catch (IOException e) {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", simpleHeaders(), null);
        }
    }

    private static Map<String, String> simpleHeaders() {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        return headers;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
        byte[] chunk = new byte[16 * 1024];
        int read;
        while ((read = in.read(chunk)) != -1) buffer.write(chunk, 0, read);
        return buffer.toByteArray();
    }

    private static String mimeFor(String name) {
        String lower = name.toLowerCase();
        if (lower.endsWith(".html")) return "text/html";
        if (lower.endsWith(".js")) return "application/javascript";
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".webp")) return "image/webp";
        if (lower.endsWith(".woff2")) return "font/woff2";
        return "application/octet-stream";
    }

    // ------------------------------------------------------------------ permissions

    private void handleWebPermission(PermissionRequest request) {
        String origin = request.getOrigin() == null ? "" : request.getOrigin().toString();
        if (!origin.startsWith("https://" + ASSET_HOST)) {
            request.deny();
            return;
        }
        boolean wantsAudio = false;
        for (String resource : request.getResources()) {
            if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) wantsAudio = true;
        }
        if (!wantsAudio) {
            request.deny();
            return;
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            request.grant(new String[] { PermissionRequest.RESOURCE_AUDIO_CAPTURE });
            return;
        }
        pendingWebPermission = request;
        requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, 4201);
    }

    @Override
    public void requestMicrophonePermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            bridge.onMicrophonePermissionResult(true);
            return;
        }
        requestPermissions(new String[] { Manifest.permission.RECORD_AUDIO }, 4202);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (requestCode == 4201) {
            if (pendingWebPermission != null) {
                if (granted) pendingWebPermission.grant(new String[] { PermissionRequest.RESOURCE_AUDIO_CAPTURE });
                else pendingWebPermission.deny();
                pendingWebPermission = null;
            }
            bridge.onMicrophonePermissionResult(granted);
        } else if (requestCode == 4202) {
            bridge.onMicrophonePermissionResult(granted);
        }
    }

    private void emitPickCancelled(String kind) {
        try {
            bridge.emitEvent("pick", new org.json.JSONObject().put("kind", kind).put("cancelled", true));
        } catch (Exception ignored) {
            // the picker was not opened; the page stays in its previous state
        }
    }

    @Override
    public void launchDocumentPicker(int requestCode) {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, requestCode);
        } catch (Exception e) {
            emitPickCancelled("document");
        }
    }

    @Override
    public void launchSaveBackupPicker(int requestCode) {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("application/json");
        intent.putExtra(Intent.EXTRA_TITLE, "aaiicl-backup-" + new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(new java.util.Date()) + ".json");
        try {
            startActivityForResult(intent, requestCode);
        } catch (Exception e) {
            bridge.onBackupSaved(null);
        }
    }

    @Override
    public void launchSaveImagePicker(int requestCode, String name, String mime) {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mime == null || mime.isEmpty() ? "image/*" : mime);
        intent.putExtra(Intent.EXTRA_TITLE, name == null || name.isEmpty() ? "aaicl-image" : name);
        try {
            startActivityForResult(intent, requestCode);
        } catch (Exception e) {
            bridge.onImageSaved(null);
        }
    }

    @Override
    public void launchSaveWorkspaceFilePicker(int requestCode, String name, String mime) {
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(mime == null || mime.isEmpty() ? "application/octet-stream" : mime);
        intent.putExtra(Intent.EXTRA_TITLE, name == null || name.isEmpty() ? "workspace-file" : name);
        try { startActivityForResult(intent, requestCode); }
        catch (Exception e) { bridge.onWorkspaceFileSaved(null); }
    }

    @Override
    public void launchImagePicker(int requestCode) {
        Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
        intent.setType("image/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(Intent.createChooser(intent, "انتخاب تصویر"), requestCode);
        } catch (Exception e) {
            emitPickCancelled("image");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        Uri uri = resultCode == RESULT_OK && data != null ? data.getData() : null;
        if (requestCode == NativeBridge.REQUEST_PICK_DOCUMENT) {
            bridge.onDocumentPicked(uri);
        } else if (requestCode == NativeBridge.REQUEST_PICK_IMAGE) {
            bridge.onImagePicked(uri);
        } else if (requestCode == NativeBridge.REQUEST_SAVE_BACKUP) {
            bridge.onBackupSaved(uri);
        } else if (requestCode == NativeBridge.REQUEST_SAVE_IMAGE) {
            bridge.onImageSaved(uri);
        } else if (requestCode == NativeBridge.REQUEST_SAVE_WORKSPACE_FILE) {
            bridge.onWorkspaceFileSaved(uri);
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.evaluateJavascript(
                    "(function(){try{return window.__aaiclBack && window.__aaiclBack();}catch(e){return false;}})()",
                    value -> {
                        if (!"true".equals(value)) finish();
                    });
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        if (bridge != null) bridge.shutdown();
        if (webView != null) {
            webView.removeJavascriptInterface("AAICLNative");
            webView.destroy();
        }
        super.onDestroy();
    }
}
