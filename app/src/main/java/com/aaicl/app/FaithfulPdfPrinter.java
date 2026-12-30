package com.aaicl.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.pdf.PdfDocument;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceError;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Renders converted HTML to a faithful, page-by-page PDF on device.
 *
 * Why not WebView's print adapter? android.print.PrintDocumentAdapter's
 * LayoutResultCallback/WriteResultCallback constructors are package-private
 * in the SDK stub, so app code cannot supply callbacks to drive onLayout /
 * onWrite manually (verified with javac against android-35), and
 * PrintManager.print would open the system print UI instead of converting
 * silently. Instead this printer lays the HTML out in a dedicated offscreen
 * WebView at the document's content width, then draws it slice by slice into
 * PdfDocument pages sized from the DOCX sectPr. Shaping (Persian/Arabic RTL),
 * fonts, tables, images and colors are rendered by Chromium exactly as the
 * on-device WebView displays them; the trade-off is that page text is raster
 * (not selectable) inside the PDF.
 *
 * Threading contract: all WebView work runs on the main thread; the caller
 * (a background bridge thread) blocks on a latch with a timeout.
 */
public final class FaithfulPdfPrinter {
    private static final long TOTAL_TIMEOUT_MS = 120000L;
    private static final int MAX_PAGES = 200;

    private FaithfulPdfPrinter() {}

    public static byte[] printHtml(Context context, String html, DocxHtml.Result meta) throws Exception {
        final Context appContext = context.getApplicationContext();
        final AtomicReference<byte[]> result = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicReference<WebView> webHolder = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
        Handler main = new Handler(Looper.getMainLooper());

        main.post(new Runnable() {
            @Override public void run() {
                WebView webView = null;
                try {
                    webView = new WebView(appContext);
                    webHolder.set(webView);
                    webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
                    webView.setBackgroundColor(Color.WHITE);
                    WebSettings settings = webView.getSettings();
                    settings.setJavaScriptEnabled(false);
                    settings.setLoadWithOverviewMode(true);
                    settings.setUseWideViewPort(true);
                    settings.setSupportZoom(false);
                    settings.setBuiltInZoomControls(false);
                    try { settings.setAllowFileAccess(false); } catch (Throwable ignored) { }
                    try { settings.setAllowContentAccess(false); } catch (Throwable ignored) { }
                    try { settings.setBlockNetworkLoads(true); } catch (Throwable ignored) { }
                    settings.setMediaPlaybackRequiresUserGesture(true);

                    final WebView viewRef = webView;
                    webView.setWebViewClient(new WebViewClient() {
                        @Override public void onPageFinished(WebView view, String url) {
                            try {
                                byte[] bytes = renderPages(view, meta, appContext);
                                result.set(bytes);
                            } catch (Throwable t) {
                                error.compareAndSet(null, t);
                            } finally {
                                destroyQuietly(viewRef);
                                done.countDown();
                            }
                        }

                        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                            return true;
                        }

                        @Override public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError webError) {
                            if (request != null && request.isForMainFrame()) {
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

        boolean finished = done.await(TOTAL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        if (!finished) {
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

    /** Runs on the main thread inside onPageFinished. */
    private static byte[] renderPages(WebView view, DocxHtml.Result meta, Context context) throws Exception {
        float pageWidthPt = meta.pageWidthMils / 1000.0f * 72.0f;
        float pageHeightPt = meta.pageHeightMils / 1000.0f * 72.0f;
        float marginLeftPt = meta.marginLeftMils / 1000.0f * 72.0f;
        float marginTopPt = meta.marginTopMils / 1000.0f * 72.0f;
        float contentWidthPt = Math.max(72.0f, pageWidthPt - marginLeftPt - meta.marginRightMils / 1000.0f * 72.0f);
        float contentHeightPt = Math.max(72.0f, pageHeightPt - marginTopPt - meta.marginBottomMils / 1000.0f * 72.0f);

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

        int pages = (int) Math.ceil(contentHeightPx / (double) pageHeightPx);
        if (pages < 1) pages = 1;
        if (pages > MAX_PAGES) throw new IllegalStateException("سند بیش از حد طولانی است (" + pages + " صفحه)؛ سقف تبدیل دقیق " + MAX_PAGES + " صفحه است.");

        File tmp = File.createTempFile("fmodel-faithful", ".pdf", context.getCacheDir());
        PdfDocument document = new PdfDocument();
        try {
            Paint white = new Paint();
            white.setColor(Color.WHITE);
            white.setStyle(Paint.Style.FILL);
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
