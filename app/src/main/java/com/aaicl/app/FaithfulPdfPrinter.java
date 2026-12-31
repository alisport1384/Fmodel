package com.aaicl.app;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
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
 * silently. Instead this printer lays the HTML out in a dedicated WebView,
 * draws it in bitmap strips, and places each strip into the exact content
 * rectangle of a PdfDocument page sized from the DOCX sectPr.
 *
 * Blank-page history (checkpoint 39): a WebView that is never attached to a
 * window may never produce a compositor frame, so draw() paints white. The
 * printer therefore (1) temporarily attaches the WebView to the activity
 * decor (alpha 0, non-clickable) so Chromium renders it, (2) waits for
 * postVisualStateCallback after layout, and (3) verifies the rendered
 * content is not blank by sampling pixels before returning the PDF; a
 * persistently blank render raises instead of emitting a white "success"
 * (the caller then falls back to a labelled plain-text PDF).
 *
 * Tiny-page history (checkpoint 42): on device the previous printer produced
 * a "very small picture" PDF. The cause was unit soup: wide-viewport layout
 * (980 CSS px) without a meta viewport, overview-mode page scale locked at
 * the phone's screen width on first layout, CSS px vs device px vs pt
 * mixing, and WebView.getContentHeight() whose unit varies by version.
 * The sizing contract is now fully explicit and self-consistent:
 *   - the HTML gets a meta viewport with width = document CONTENT width
 *     in CSS px (96 CSS px per inch == pt * 96/72);
 *   - overview mode and wide viewport are OFF and text zoom is 100, so
 *     1 CSS px == 1/density device px exactly;
 *   - the view is measured/laid out at that width BEFORE the page loads,
 *     so the first layout already has the final geometry;
 *   - height comes from the measured height only (device px), never from
 *     getContentHeight();
 *   - strips are rasterized to bitmaps and drawn into PDF rectangles with
 *     an exact pt-per-device-px mapping, so no WebView-internal scale can
 *     shrink the output.
 * The result also reports pages and an ink ratio, which land in the tool
 * record and the diagnostic report for on-device verification.
 *
 * Threading contract: all WebView work runs on the main thread; the caller
 * (a background bridge thread) blocks on a latch with a timeout.
 */
public final class FaithfulPdfPrinter {
    private static final long TOTAL_TIMEOUT_MS = 120000L;
    private static final long VISUAL_WAIT_MS = 15000L;
    private static final int MAX_PAGES = 200;
    private static final int MAX_ATTEMPTS = 3;
    private static final int MAX_STRIP_PX = 1536;
    private static final long MAX_STRIP_BYTES = 24L * 1024 * 1024;

    private FaithfulPdfPrinter() {}

    /** Conversion output plus the measurements that prove its geometry. */
    public static final class Result {
        public final byte[] bytes;
        public final int pages;
        public final double inkRatio;
        public final int contentWidthPx;
        public final int contentHeightPx;

        Result(byte[] bytes, int pages, double inkRatio, int contentWidthPx, int contentHeightPx) {
            this.bytes = bytes;
            this.pages = pages;
            this.inkRatio = inkRatio;
            this.contentWidthPx = contentWidthPx;
            this.contentHeightPx = contentHeightPx;
        }
    }

    /** Geometry in CSS px / device px / pt, computed once per conversion. */
    private static final class Geom {
        float pageWidthPt, pageHeightPt, marginLeftPt, marginTopPt;
        float contentWidthPt, contentHeightPt;
        int contentCssWidth;      // CSS px of the content box (meta viewport width)
        int widthPx;              // device px the WebView is laid out at (css * density)
        int pageContentHeightPx;  // device px of one page's content box
        float ptPerPxX, ptPerPxY;
        int stripPx;
    }

    public static Result printHtml(Context context, String html, DocxHtml.Result meta) throws Exception {
        final Context appContext = context.getApplicationContext();
        final AtomicReference<Result> result = new AtomicReference<>();
        final AtomicReference<Throwable> error = new AtomicReference<>();
        final AtomicReference<WebView> webHolder = new AtomicReference<>();
        final CountDownLatch done = new CountDownLatch(1);
        final Handler main = new Handler(Looper.getMainLooper());

        main.post(new Runnable() {
            @Override public void run() {
                WebView webView = null;
                try {
                    Geom geom = computeGeom(meta, appContext);
                    String sizedHtml = withViewportWidth(html, geom.contentCssWidth);
                    webView = new WebView(appContext);
                    webHolder.set(webView);
                    webView.setLayerType(View.LAYER_TYPE_SOFTWARE, null);
                    webView.setBackgroundColor(Color.WHITE);
                    webView.setAlpha(0.0f);
                    webView.setClickable(false);
                    webView.setFocusable(false);
                    WebSettings settings = webView.getSettings();
                    settings.setJavaScriptEnabled(false);
                    // Checkpoint 42: the explicit meta viewport now governs
                    // layout width; overview/wide-viewport scaling is off so
                    // CSS px map to device px by density alone.
                    settings.setUseWideViewPort(false);
                    settings.setLoadWithOverviewMode(false);
                    settings.setTextZoom(100);
                    settings.setSupportZoom(false);
                    settings.setBuiltInZoomControls(false);
                    try { settings.setAllowFileAccess(false); } catch (Throwable ignored) { }
                    try { settings.setAllowContentAccess(false); } catch (Throwable ignored) { }
                    try { settings.setBlockNetworkLoads(true); } catch (Throwable ignored) { }
                    try { settings.setOffscreenPreRaster(true); } catch (Throwable ignored) { }
                    settings.setMediaPlaybackRequiresUserGesture(true);

                    attachToActivity(context, webView);
                    // Pre-layout at the final width BEFORE loading so the
                    // first Chromium layout already uses the real geometry.
                    layoutAtWidth(webView, geom);

                    final WebView viewRef = webView;
                    final AtomicBoolean finished = new AtomicBoolean(false);
                    webView.setWebViewClient(new WebViewClient() {
                        @Override public void onPageFinished(WebView view, String url) {
                            if (finished.get()) return;
                            attemptRender(view, meta, appContext, main, result, error, finished, done, 1, geom);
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
                    webView.loadDataWithBaseURL(null, sizedHtml, "text/html", "utf-8", null);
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
        Result out = result.get();
        if (out == null || out.bytes == null || out.bytes.length == 0) throw new IllegalStateException("تبدیل دقیق سند خروجی نداد.");
        return out;
    }

    /** One render attempt: layout, wait for a visual frame, verify non-blank, then build pages. */
    private static void attemptRender(final WebView view, final DocxHtml.Result meta, final Context context,
                                      final Handler main, final AtomicReference<Result> result,
                                      final AtomicReference<Throwable> error, final AtomicBoolean finished,
                                      final CountDownLatch done, final int attempt, final Geom geom) {
        final AtomicBoolean progressed = new AtomicBoolean(false);
        Runnable proceed = new Runnable() {
            @Override public void run() {
                if (!progressed.compareAndSet(false, true) || finished.get()) return;
                boolean retryScheduled = false;
                try {
                    int contentHeightPx = layoutAtWidth(view, geom);
                    BuiltPdf built = buildPdf(view, meta, context, geom, contentHeightPx);
                    if (meta.paragraphs > 0 && built.inkRatio <= 0.0) {
                        if (attempt < MAX_ATTEMPTS) {
                            retryScheduled = true;
                            try { view.invalidate(); } catch (Throwable ignored) { }
                            main.postDelayed(new Runnable() {
                                @Override public void run() {
                                    if (!finished.get()) {
                                        attemptRender(view, meta, context, main, result, error, finished, done, attempt + 1, geom);
                                    }
                                }
                            }, 300L);
                            return;
                        }
                        throw new IllegalStateException("رندر سند خالی ماند (صفحهٔ سفید)؛ تبدیل دقیق انجام نشد.");
                    }
                    result.set(built.toResult());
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

    private static Geom computeGeom(DocxHtml.Result meta, Context context) {
        Geom g = new Geom();
        g.pageWidthPt = meta.pageWidthMils / 1000.0f * 72.0f;
        g.pageHeightPt = meta.pageHeightMils / 1000.0f * 72.0f;
        g.marginLeftPt = meta.marginLeftMils / 1000.0f * 72.0f;
        g.marginTopPt = meta.marginTopMils / 1000.0f * 72.0f;
        float marginRightPt = meta.marginRightMils / 1000.0f * 72.0f;
        float marginBottomPt = meta.marginBottomMils / 1000.0f * 72.0f;
        g.contentWidthPt = Math.max(72.0f, g.pageWidthPt - g.marginLeftPt - marginRightPt);
        g.contentHeightPt = Math.max(72.0f, g.pageHeightPt - g.marginTopPt - marginBottomPt);
        float density = Math.max(1.0f, context.getResources().getDisplayMetrics().density);
        g.contentCssWidth = Math.max(240, Math.round(g.contentWidthPt * 96.0f / 72.0f));
        g.widthPx = Math.max(320, Math.round(g.contentCssWidth * density));
        g.pageContentHeightPx = Math.max(240, Math.round(g.contentHeightPt * 96.0f / 72.0f * density));
        g.ptPerPxX = g.contentWidthPt / g.widthPx;
        g.ptPerPxY = g.contentHeightPt / g.pageContentHeightPx;
        int byBytes = (int) Math.max(256, MAX_STRIP_BYTES / (4L * Math.max(1, g.widthPx)));
        g.stripPx = Math.max(128, Math.min(MAX_STRIP_PX, byBytes));
        return g;
    }

    /** Inserts an explicit viewport meta for the content width (CSS px). */
    private static String withViewportWidth(String html, int cssWidth) {
        String metaTag = "<meta name=\"viewport\" content=\"width=" + cssWidth
                + ", initial-scale=1.0, maximum-scale=1.0, user-scalable=no\">";
        String lower = html.toLowerCase(java.util.Locale.ROOT);
        int headIdx = lower.indexOf("<head");
        if (headIdx < 0) return metaTag + html;
        int tagEnd = html.indexOf('>', headIdx);
        if (tagEnd < 0) return metaTag + html;
        return html.substring(0, tagEnd + 1) + metaTag + html.substring(tagEnd + 1);
    }

    /**
     * Measures/lays out the view at exactly the content width and returns
     * the full content height in device px. Height comes from the measured
     * height with an UNSPECIFIED spec only; getContentHeight() is avoided
     * because its unit (CSS px vs device px) varies across WebView versions.
     */
    private static int layoutAtWidth(WebView view, Geom g) {
        int widthSpec = View.MeasureSpec.makeMeasureSpec(g.widthPx, View.MeasureSpec.EXACTLY);
        int heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        view.measure(widthSpec, heightSpec);
        int contentHeightPx = Math.max(1, view.getMeasuredHeight());
        view.layout(0, 0, g.widthPx, contentHeightPx);
        try {
            ViewGroup.LayoutParams lp = view.getLayoutParams();
            if (lp != null && view.getParent() instanceof ViewGroup) {
                lp.width = g.widthPx;
                lp.height = contentHeightPx;
                view.setLayoutParams(lp);
            }
        } catch (Throwable ignored) { }
        return contentHeightPx;
    }

    private static final class BuiltPdf {
        byte[] bytes;
        int pages;
        double inkRatio;
        int contentWidthPx;
        int contentHeightPx;

        Result toResult() {
            return new Result(bytes, pages, inkRatio, contentWidthPx, contentHeightPx);
        }
    }

    /**
     * Draws the laid-out view in horizontal strips (bounded memory), ink-
     * samples each strip, and writes every strip into the exact content
     * rectangle of its PDF page. Runs on the main thread.
     */
    private static BuiltPdf buildPdf(WebView view, DocxHtml.Result meta, Context context,
                                     Geom g, int contentHeightPx) throws Exception {
        int pages = (int) Math.ceil(contentHeightPx / (double) Math.max(1, g.pageContentHeightPx));
        if (pages < 1) pages = 1;
        if (pages > MAX_PAGES) throw new IllegalStateException("سند بیش از حد طولانی است (" + pages + " صفحه)؛ سقف تبدیل دقیق " + MAX_PAGES + " صفحه است.");

        File tmp = File.createTempFile("fmodel-faithful", ".pdf", context.getCacheDir());
        PdfDocument document = new PdfDocument();
        long ink = 0;
        long sampled = 0;
        // Checkpoint 47: a strip whose destination rectangle misses the page
        // produces a white page while the ink sample still reports content —
        // exactly the "successful blank PDF" the user opened. Count them so the
        // failure is named instead of silently written.
        int drawnStrips = 0;
        int offPageStrips = 0;
        try {
            Paint white = new Paint();
            white.setColor(Color.WHITE);
            white.setStyle(Paint.Style.FILL);
            Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
            for (int page = 0; page < pages; page++) {
                PdfDocument.PageInfo info = new PdfDocument.PageInfo.Builder(
                        Math.round(g.pageWidthPt), Math.round(g.pageHeightPt), page + 1).create();
                PdfDocument.Page pdfPage = document.startPage(info);
                try {
                    Canvas canvas = pdfPage.getCanvas();
                    canvas.drawRect(0, 0, g.pageWidthPt, g.pageHeightPt, white);
                    int pageTopPx = page * g.pageContentHeightPx;
                    int pageBottomPx = Math.min(contentHeightPx, pageTopPx + g.pageContentHeightPx);
                    for (int stripTop = pageTopPx; stripTop < pageBottomPx; stripTop += g.stripPx) {
                        int stripH = Math.min(g.stripPx, pageBottomPx - stripTop);
                        Bitmap strip = renderStrip(view, g.widthPx, stripTop, stripH);
                        try {
                            long[] inkStats = countInk(strip);
                            ink += inkStats[0];
                            sampled += inkStats[1];
                            int srcY = 0;
                            RectF dst = new RectF(
                                    g.marginLeftPt,
                                    g.marginTopPt + (stripTop - pageTopPx) * g.ptPerPxY,
                                    g.marginLeftPt + g.contentWidthPt,
                                    g.marginTopPt + (stripTop + stripH - pageTopPx) * g.ptPerPxY);
                            boolean placeable = dst.width() > 0 && dst.height() > 0
                                    && dst.bottom > 0 && dst.top < g.pageHeightPt
                                    && dst.right > 0 && dst.left < g.pageWidthPt;
                            if (!placeable) {
                                offPageStrips++;
                                continue;
                            }
                            canvas.drawBitmap(strip, new android.graphics.Rect(0, srcY, g.widthPx, stripH), dst, bitmapPaint);
                            drawnStrips++;
                        } finally {
                            try { strip.recycle(); } catch (Throwable ignored) { }
                        }
                    }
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
        if (drawnStrips == 0) {
            throw new IllegalStateException("هیچ نوار تصویری روی صفحهٔ PDF قرار نگرفت ("
                    + offPageStrips + " نوار بیرون از محدودهٔ صفحه بود)؛ خروجی خالی می‌شد و ساخته نشد.");
        }
        BuiltPdf built = new BuiltPdf();
        built.pages = pages;
        built.inkRatio = sampled > 0 ? (double) ink / (double) sampled : 0.0;
        built.contentWidthPx = g.widthPx;
        built.contentHeightPx = contentHeightPx;
        try {
            built.bytes = readAll(tmp);
            if (built.bytes.length == 0 || !startsWithPdf(built.bytes)) {
                throw new IllegalStateException("خروجی چاپ PDF معتبر تولید نکرد.");
            }
            return built;
        } finally {
            try { tmp.delete(); } catch (Throwable ignored) { }
        }
    }

    /** Renders one horizontal strip of the laid-out view into a bitmap. */
    private static Bitmap renderStrip(WebView view, int widthPx, int stripTopPx, int stripHeightPx) {
        Bitmap bitmap = Bitmap.createBitmap(widthPx, stripHeightPx, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.drawColor(Color.WHITE);
        canvas.translate(0, -stripTopPx);
        view.draw(canvas);
        return bitmap;
    }

    /** Counts non-(near-)white pixels, sampled every 3rd pixel. Returns {ink, sampled}. */
    private static long[] countInk(Bitmap strip) {
        int w = strip.getWidth();
        int h = strip.getHeight();
        long ink = 0;
        long sampled = 0;
        int step = 3;
        int[] row = new int[w];
        for (int y = 0; y < h; y += step) {
            strip.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x += step) {
                int px = row[x];
                sampled++;
                if (Color.alpha(px) < 10) continue;
                if (Color.red(px) < 245 || Color.green(px) < 245 || Color.blue(px) < 245) ink++;
            }
        }
        return new long[]{ink, sampled};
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
