package com.aaicl.app;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.pdf.PdfDocument;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Renders converted HTML to a faithful, page-by-page PDF on device.
 *
 * Why not WebView's print adapter? android.print.PrintDocumentAdapter's
 * LayoutResultCallback/WriteResultCallback constructors are package-private
 * in the SDK stub, so app code cannot supply callbacks to drive onLayout /
 * onWrite manually (verified with javac against android-35), and
 * PrintManager.print would open the system print UI instead of converting
 * silently. Instead this printer lays the HTML out in a dedicated WebView at
 * the document's content width, then draws it slice by slice into
 * PdfDocument pages sized from the DOCX sectPr.
 *
 * Blank-page history (checkpoint 39): a WebView that is never attached to a
 * window may never produce a compositor frame, so draw() paints white. The
 * printer therefore (1) temporarily attaches the WebView to the activity
 * decor (alpha 0, non-clickable) so Chromium renders it, (2) waits for
 * postVisualStateCallback after layout, and (3) verifies the rendered
 * content is not blank by sampling pixels before building the PDF; a
 * persistently blank render raises instead of emitting a white "success"
 * (the caller then falls back to a labelled plain-text PDF).
 *
 * Threading contract: all WebView work runs on the main thread; the caller
 * (a background bridge thread) blocks on a latch with a timeout.
 */
public final class FaithfulPdfPrinter {
    private static final long TOTAL_TIMEOUT_MS = 120000L;
    private static final long VISUAL_WAIT_MS = 15000L;
    private static final int MAX_PAGES = 200;
    private static final int MAX_ATTEMPTS = 3;

    private FaithfulPdfPrinter() {}

    public static byte[] printHtml(Context context, String html, DocxHtml.Result meta) throws Exception {
        final Context appContext = context.getApplicationContext();
        final AtomicReference<byte[]> result = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicReference<WebView> webHolder = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
        final Handler main = new Handler(Looper.getMainLooper());

        main.post(new Runnable() {
            @Override public void run() {
                WebView webView = null;
                try {
                    webView = new WebView(appContext);
                    webHolder.set(webView);
                    webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
                    webView.setBackgroundColor(Color.WHITE);
                    webView.setAlpha(0.0f);
                    webView.setClickable(false);
                    webView.setFocusable(false);
                    WebSettings settings = webView.getSettings();
                    settings.setJavaScriptEnabled(false);
                    settings.setLoadWithOverviewMode(true);
                    settings.setUseWideViewPort(true);
                    settings.setSupportZoom(false);
                    settings.setBuiltInZoomControls(false);
                    try { settings.setAllowFileAccess(false); } catch (Throwable ignored) { }
                    try { settings.setAllowContentAccess(false); } catch (Throwable ignored) { }
                    try { settings.setBlockNetworkLoads(true); } catch (Throwable ignored) { }
                    try { settings.setOffscreenPreRaster(true); } catch (Throwable ignored) { }
                    settings.setMediaPlaybackRequiresUserGesture(true);

                    attachToActivity(context, webView);

                    final WebView viewRef = webView;
                    final AtomicBoolean finished = new AtomicBoolean(false);
                    webView.setWebViewClient(new WebViewClient() {
                        @Override public void onPageFinished(WebView view, String url) {
                            if (finished.get()) return;
                            attemptRender(view, meta, appContext, main, result, error, finished, done, 1);
                        }

                        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                            return true;
                        }

                        @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError webError) {
                            if (request != null && request.isForMainFrame() && finished.compareAndSet(false, true)) {
                                error.compareAndSet(null, new IllegalStateException("بارگذاری سند در چاپگر ناموفق بود."));
                                destroyQuietly(viewRef);
                                done.countDown();
                            }
                        }
                    });
                    webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null);
                } catch (Throwable t) {
                    error.compareAndSet(null, t);
                    destroyQuietly(webView);
                    done.countDown();
                }
            }
        });

        boolean completed = done.await(TOTAL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        if (!completed) {
            final WebView orphan = webHolder.get();
            main.post(new Runnable() {
                @Override public void run() { destroyQuietly(orphan); }
            });
            throw new IllegalStateException("تبدیل دقیق سند بیش از حد طول کشید.");
        }
        Throwable err = error.get();
        if (err != null) {
            if (err instanceof Exception) throw (Exception) err;
            throw new IllegalStateException(String.valueOf(err));
        }
        byte[] out = result.get();
        if (out == null || out.length == 0) throw new IllegalStateException("تبدیل دقیق سند خروجی نداد.");
        return out;
    }

    /** One render attempt: layout, wait for a visual frame, verify non-blank, then build pages. */
    private static void attemptRender(final WebView view, final DocxHtml.Result meta, final Context context,
                                      final Handler main, final AtomicReference<byte[]> result,
                                      final AtomicReference<Throwable> error, final AtomicBoolean finished,
                                      final CountDownLatch done, final int attempt) {
        final int[] dims;
        try {
            dims = layoutAndMeasure(view, meta);
        } catch (Throwable t) {
            fail(error, finished, done, view, t);
            return;
        }
        final AtomicBoolean progressed = new AtomicBoolean(false);
        Runnable proceed = new Runnable() {
            @Override public void run() {
                if (!progressed.compareAndSet(false, true) || finished.get()) return;
                boolean retryScheduled = false;
                try {
                    int[] fresh = layoutAndMeasure(view, meta);
                    if (meta.paragraphs > 0 && isBlank(view, fresh[0], fresh[1])) {
                        if (attempt < MAX_ATTEMPTS) {
                            retryScheduled = true;
                            try { view.invalidate(); } catch (Throwable ignored) { }
                            main.postDelayed(new Runnable() {
                                @Override public void run() {
                                    if (!finished.get()) {
                                        attemptRender(view, meta, context, main, result, error, finished, done, attempt + 1);
                                    }
                                }
                            }, 300L);
                            return;
                        }
                        throw new IllegalStateException("رندر سند خالی ماند (صفحهٔ سفید)؛ تبدیل دقیق انجام نشد.");
                    }
                    result.set(renderPages(view, meta, context, fresh[0], fresh[1], fresh[2]));
                } catch (Throwable t) {
                    error.compareAndSet(null, t);
                } finally {
                    if (!retryScheduled && finished.compareAndSet(false, true)) {
                        destroyQuietly(view);
                        done.countDown();
                    }
                }
            }
        };
        try {
            view.postVisualStateCallback(1L, new WebView.VisualStateCallback() {
                @Override public void onComplete(long requestId) {
                    proceed.run();
                }
            });
        } catch (Throwable ignored) {
            // proceed.run() will be triggered by the watchdog below
        }
        // Watchdog: if the visual-state callback never fires, try drawing anyway.
        main.postDelayed(proceed, VISUAL_WAIT_MS);
    }

    private static void fail(AtomicReference<Throwable> error, AtomicBoolean finished, CountDownLatch done, WebView view, Throwable t) {
        error.compareAndSet(null, t);
        if (finished.compareAndSet(false, true)) {
            destroyQuietly(view);
            done.countDown();
        }
    }

    /** Temporarily attach to the activity window so Chromium produces frames. Best-effort. */
    private static void attachToActivity(Context context, WebView webView) {
        try {
            if (!(context instanceof Activity)) return;
            Activity activity = (Activity) context;
            ViewGroup parent = (ViewGroup) activity.findViewById(android.R.id.content);
            if (parent == null) return;
            ViewGroup.LayoutParams lp = new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            parent.addView(webView, lp);
        } catch (Throwable ignored) {
            // Detached fallback still works sometimes; blank detection guards the result.
        }
    }

    /**
     * Measures/lays out the WebView at the document content width and returns
     * {contentWidthPx, contentHeightPx, pageContentHeightPx}.
     */
    private static int[] layoutAndMeasure(WebView view, DocxHtml.Result meta) {
        float pageWidthPt = meta.pageWidthMils / 1000.0f * 72.0f;
        float pageHeightPt = meta.pageHeightMils / 1000.0f * 72.0f;
        float marginLeftPt = meta.marginLeftMils / 1000.0f * 72.0f;
        float marginRightPt = meta.marginRightMils / 1000.0f * 72.0f;
        float marginTopPt = meta.marginTopMils / 1000.0f * 72.0f;
        float marginBottomPt = meta.marginBottomMils / 1000.0f * 72.0f;
        float contentWidthPt = Math.max(72.0f, pageWidthPt - marginLeftPt - marginRightPt);
        float contentHeightPt = Math.max(72.0f, pageHeightPt - marginTopPt - marginBottomPt);

        float density = Math.max(1.0f, view.getResources().getDisplayMetrics().density);
        float pxPerPt = density * 160.0f / 72.0f;
        int webWidthPx = Math.max(320, Math.round(contentWidthPt * pxPerPt));
        int pageHeightPx = Math.max(320, Math.round(contentHeightPt * pxPerPt));

        int widthSpec = View.MeasureSpec.makeMeasureSpec(webWidthPx, View.MeasureSpec.EXACTLY);
        int heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        view.measure(widthSpec, heightSpec);
        int contentHeightPx = Math.max(1, view.getMeasuredHeight());
        try {
            contentHeightPx = Math.max(contentHeightPx, view.getContentHeight());
        } catch (Throwable ignored) { }
        if (contentHeightPx != view.getMeasuredHeight()) {
            view.measure(widthSpec, View.MeasureSpec.makeMeasureSpec(contentHeightPx, View.MeasureSpec.EXACTLY));
        }
        view.layout(0, 0, webWidthPx, contentHeightPx);
        try {
            ViewGroup.LayoutParams lp = view.getLayoutParams();
            if (lp != null && view.getParent() instanceof ViewGroup) {
                lp.width = webWidthPx;
                lp.height = contentHeightPx;
                view.setLayoutParams(lp);
            }
        } catch (Throwable ignored) { }
        return new int[]{webWidthPx, contentHeightPx, pageHeightPx};
    }

    /** Downscaled whole-content sample; true when every sampled pixel is (near-)white. */
    private static boolean isBlank(WebView view, int contentWidthPx, int contentHeightPx) {
        float scale = Math.min(512.0f / Math.max(1, contentWidthPx), 4096.0f / Math.max(1, contentHeightPx));
        if (scale <= 0) scale = 0.01f;
        int sampleW = Math.max(1, Math.round(contentWidthPx * scale));
        int sampleH = Math.max(1, Math.round(contentHeightPx * scale));
        Bitmap bitmap = Bitmap.createBitmap(sampleW, sampleH, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(bitmap);
            canvas.drawColor(Color.WHITE);
            canvas.scale(scale, scale);
            view.draw(canvas);
            int[] pixels = new int[sampleW * sampleH];
            bitmap.getPixels(pixels, 0, sampleW, 0, 0, sampleW, sampleH);
            for (int px : pixels) {
                int a = Color.alpha(px);
                if (a < 10) continue;
                int r = Color.red(px);
                int g = Color.green(px);
                int b = Color.blue(px);
                if (r < 245 || g < 245 || b < 245) return false;
            }
            return true;
        } finally {
            try { bitmap.recycle(); } catch (Throwable ignored) { }
        }
    }

    /** Runs on the main thread. Builds the PDF into a temp file and returns its bytes. */
    private static byte[] renderPages(WebView view, DocxHtml.Result meta, Context context,
                                      int webWidthPx, int contentHeightPx, int pageHeightPx) throws Exception {
        float pageWidthPt = meta.pageWidthMils / 1000.0f * 72.0f;
        float pageHeightPt = meta.pageHeightMils / 1000.0f * 72.0f;
        float marginLeftPt = meta.marginLeftMils / 1000.0f * 72.0f;
        float marginTopPt = meta.marginTopMils / 1000.0f * 72.0f;

        int pages = (int) Math.ceil(contentHeightPx / (double) Math.max(1, pageHeightPx));
        if (pages < 1) pages = 1;
        if (pages > MAX_PAGES) throw new IllegalStateException("سند بیش از حد طولانی است (" + pages + " صفحه)؛ سقف تبدیل دقیق " + MAX_PAGES + " صفحه است.");

        File tmp = File.createTempFile("fmodel-faithful", ".pdf", context.getCacheDir());
        PdfDocument document = new PdfDocument();
        try {
            Paint white = new Paint();
            white.setColor(Color.WHITE);
            white.setStyle(Paint.Style.FILL);
            float contentWidthPt = Math.max(72.0f, pageWidthPt - marginLeftPt - meta.marginRightMils / 1000.0f * 72.0f);
            float scale = contentWidthPt / webWidthPx;
            for (int page = 0; page < pages; page++) {
                PdfDocument.PageInfo info = new PdfDocument.PageInfo.Builder(
                        Math.round(pageWidthPt), Math.round(pageHeightPt), page + 1).create();
                PdfDocument.Page pdfPage = document.startPage(info);
                try {
                    Canvas canvas = pdfPage.getCanvas();
                    canvas.drawRect(0, 0, pageWidthPt, pageHeightPt, white);
                    canvas.save();
                    canvas.translate(marginLeftPt, marginTopPt);
                    canvas.scale(scale, scale);
                    canvas.translate(0, -page * pageHeightPx);
                    view.draw(canvas);
                    canvas.restore();
                } finally {
                    document.finishPage(pdfPage);
                }
            }
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                document.writeTo(out);
            }
        } finally {
            try { document.close(); } catch (Throwable ignored) { }
        }
        try {
            byte[] bytes = readAll(tmp);
            if (bytes.length == 0 || !startsWithPdf(bytes)) {
                throw new IllegalStateException("خروجی چاپ PDF معتبر تولید نکرد.");
            }
            return bytes;
        } finally {
            try { tmp.delete(); } catch (Throwable ignored) { }
        }
    }

    private static void destroyQuietly(WebView view) {
        if (view == null) return;
        try {
            ViewGroup parent = (ViewGroup) view.getParent();
            if (parent != null) parent.removeView(view);
        } catch (Throwable ignored) { }
        try { view.stopLoading(); } catch (Throwable ignored) { }
        try { view.destroy(); } catch (Throwable ignored) { }
    }

    private static byte[] readAll(File file) throws Exception {
        try (FileInputStream in = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static boolean startsWithPdf(byte[] bytes) {
        return bytes.length >= 4 && bytes[0] == '%' && bytes[1] == 'P' && bytes[2] == 'D' && bytes[3] == 'F';
    }
}
