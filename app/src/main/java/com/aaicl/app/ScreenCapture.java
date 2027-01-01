package com.aaicl.app;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.PixelCopy;
import android.view.View;
import android.view.Window;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Real screenshot capture for the {@code screenshot} model tool (checkpoint 49).
 *
 * <p>Two capture strategies, chosen by availability:
 * <ul>
 *   <li><b>PixelCopy</b> (API 26+, attached views only): copies the actual
 *       composited window surface (there is no View overload; the window
 *       bitmap is cropped to the WebView rect), so HTML canvas/WebGL/video
 *       paint correctly. The callback runs on a dedicated handler thread so
 *       the UI thread — which calls this code — can wait without deadlock.</li>
 *   <li><b>Software draw</b> (fallback): renders the view into a bitmap with
 *       {@code View.draw(Canvas)} through Chromium's software path. This is
 *       the only option for a detached (offscreen) WebView and for API &lt; 26.
 *       MainActivity enables slow whole-document draw before creating any
 *       WebView so long pages rasterise completely instead of leaving tiles
 *       blank.</li>
 * </ul>
 *
 * <p>Full-page capture measures and lays the WebView out at its full content
 * height, draws, then restores the previous layout with {@code requestLayout}.
 * Sizes are capped (height and total pixels) because a pathological page must
 * not be able to exhaust memory; exceeding a cap is an honest error, never a
 * silently clipped image.
 *
 * <p>Every method here must be called on the UI thread (WebView rule), except
 * {@link Offscreen#awaitLoaded} which blocks the <em>calling</em> background
 * thread while the page loads on the UI thread.
 */
final class ScreenCapture {

    static final int MAX_HEIGHT_PX = 16000;
    static final int MAX_PIXELS = 25_000_000;
    private static final long PIXEL_COPY_TIMEOUT_MS = 10000L;

    private static HandlerThread pixelCopyThread;
    private static Handler pixelCopyHandler;

    private ScreenCapture() {
        // utility class
    }

    // ------------------------------------------------------------------ API

    /**
     * Captures {@code webView} now. Must run on the UI thread.
     *
     * @param fullPage true to capture the whole document height, false for the
     *                 currently laid-out viewport-sized rectangle
     */
    static Bitmap capture(WebView webView, boolean fullPage) throws Exception {
        if (webView == null) throw new IllegalStateException("لا webView موجود نیست.");
        return fullPage ? captureFullPage(webView) : captureViewport(webView);
    }

    /** One offscreen WebView used for URL screenshots; load is asynchronous. */
    static final class Offscreen {
        final WebView webView;
        private final CountDownLatch loaded = new CountDownLatch(1);
        private final AtomicReference<String> loadError = new AtomicReference<>("");

        Offscreen(WebView webView) {
            this.webView = webView;
        }

        /** Blocks the calling (background) thread until the page finishes or the timeout passes. */
        boolean awaitLoaded(long timeoutMs) throws InterruptedException {
            return loaded.await(timeoutMs, TimeUnit.MILLISECONDS);
        }

        String error() {
            return loadError.get();
        }

        void finishLoad(String error) {
            if (error != null && !error.isEmpty()) loadError.compareAndSet("", error);
            loaded.countDown();
        }

        /** Captures and destroys the offscreen view. UI thread only. */
        Bitmap captureAndDestroy(boolean fullPage) throws Exception {
            try {
                return capture(webView, fullPage);
            } finally {
                destroyQuietly(webView);
            }
        }
    }

    /**
     * Creates a detached WebView and starts loading {@code url}. UI thread only.
     * The caller awaits {@link Offscreen#awaitLoaded} on a background thread,
     * then posts {@link Offscreen#captureAndDestroy} back to the UI thread.
     */
    static Offscreen startOffscreen(Context context, String url) {
        WebView view = new WebView(context);
        WebSettings settings = view.getSettings();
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
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);

        // Give the detached view a realistic phone-sized viewport before the
        // page lays out; full-page capture re-measures to the content height.
        DisplayMetrics metrics = context.getResources().getDisplayMetrics();
        int width = Math.max(1, metrics.widthPixels);
        int height = Math.max(1, metrics.heightPixels);
        view.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY));
        view.layout(0, 0, width, height);

        final Offscreen offscreen = new Offscreen(view);
        view.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView finished, String finishedUrl) {
                // A short settle delay lets first paint/raster finish; the
                // poster thread is released via the main handler so a slow
                // device still gets the rendered frame, not a blank shell.
                new Handler(Looper.getMainLooper()).postDelayed(
                        () -> offscreen.finishLoad(""), 700L);
            }

            @Override
            public void onReceivedError(WebView failed, int errorCode, String description, String failingUrl) {
                super.onReceivedError(failed, errorCode, description, failingUrl);
                if (failingUrl != null && failingUrl.equals(url)) {
                    offscreen.finishLoad("خطای بارگذاری صفحه (" + errorCode + "): " + description);
                }
            }

            @Override
            public void onReceivedError(WebView failed, WebResourceRequest request, WebResourceError error) {
                super.onReceivedError(failed, request, error);
                if (error != null && request != null && request.getUrl() != null
                        && url.equals(request.getUrl().toString())) {
                    offscreen.finishLoad("خطای بارگذاری صفحه (" + error.getErrorCode() + "): " + error.getDescription());
                }
            }
        });
        view.loadUrl(url);
        return offscreen;
    }

    static void destroyQuietly(WebView view) {
        if (view == null) return;
        try {
            view.stopLoading();
        } catch (Throwable ignored) {
            // destroying anyway
        }
        try {
            view.loadUrl("about:blank");
        } catch (Throwable ignored) {
            // destroying anyway
        }
        try {
            view.destroy();
        } catch (Throwable ignored) {
            // process is going away anyway
        }
    }

    // ------------------------------------------------------------------ viewport

    private static Bitmap captureViewport(WebView webView) throws Exception {
        int width = webView.getWidth();
        int height = webView.getHeight();
        if (width <= 0 || height <= 0) {
            throw new IllegalStateException("وب‌ویو هنوز اندازهٔ چیده‌شده ندارد؛ اسکرین‌شات ممکن نشد.");
        }
        checkSize(width, height);
        // PixelCopy has no View overload (verified against android.jar): the
        // usable form for a window-filling WebView is the Window overload
        // (API 26+), cropped back to the WebView's own rectangle. Attached
        // views only; detached/offscreen views and older APIs use draw().
        if (Build.VERSION.SDK_INT >= 26 && isAttached(webView)) {
            Bitmap copied = pixelCopyWindow(webView, width, height);
            if (copied != null) return copied;
        }
        return drawSoftware(webView, width, height);
    }

    private static boolean isAttached(View view) {
        // Attached views render into the window surface PixelCopy reads.
        // getParent() is the cheap, API-23-safe attachment signal available
        // without an AttachInfo dance.
        return view.getParent() != null;
    }

    /**
     * Copies the activity window (the composited surface Android actually
     * shows, GPU content included) and crops it to the WebView rectangle.
     * Returns null on any failure so the caller falls back to software draw.
     */
    private static Bitmap pixelCopyWindow(WebView webView, int width, int height) {
        Window window;
        try {
            window = ((Activity) webView.getContext()).getWindow();
        } catch (Throwable t) {
            return null;
        }
        if (window == null) return null;
        View decor = window.getDecorView();
        int windowWidth = decor.getWidth();
        int windowHeight = decor.getHeight();
        if (windowWidth <= 0 || windowHeight <= 0) return null;
        if ((long) windowWidth * (long) windowHeight > MAX_PIXELS) return null;

        Bitmap full = Bitmap.createBitmap(windowWidth, windowHeight, Bitmap.Config.ARGB_8888);
        CountDownLatch done = new CountDownLatch(1);
        AtomicInteger result = new AtomicInteger(Integer.MIN_VALUE);
        try {
            PixelCopy.request(window, full, copyResult -> {
                result.set(copyResult);
                done.countDown();
            }, pixelCopyHandler());
        } catch (Throwable t) {
            full.recycle();
            return null;
        }
        boolean finished;
        try {
            finished = done.await(PIXEL_COPY_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            full.recycle();
            return null;
        }
        if (!finished || result.get() != PixelCopy.SUCCESS) {
            full.recycle();
            return null;
        }
        int[] location = new int[2];
        webView.getLocationOnScreen(location);
        int x = location[0];
        int y = location[1];
        if (x < 0 || y < 0 || x + width > windowWidth || y + height > windowHeight) {
            full.recycle();
            return null;
        }
        Bitmap cropped = Bitmap.createBitmap(full, x, y, width, height);
        full.recycle();
        return cropped;
    }

    private static Handler pixelCopyHandler() {
        if (pixelCopyHandler == null) {
            pixelCopyThread = new HandlerThread("aaicl-screen-capture");
            pixelCopyThread.start();
            pixelCopyHandler = new Handler(pixelCopyThread.getLooper());
        }
        return pixelCopyHandler;
    }

    // ------------------------------------------------------------------ full page

    private static Bitmap captureFullPage(WebView webView) throws Exception {
        int width = webView.getWidth();
        if (width <= 0) {
            throw new IllegalStateException("وب‌ویو هنوز پهنای چیده‌شده ندارد؛ اسکرین‌شات ممکن نشد.");
        }
        int contentHeight = webView.getContentHeight();
        if (contentHeight <= 0) {
            // Nothing laid out yet: the viewport capture is the honest result.
            return captureViewport(webView);
        }
        float scale = webView.getScale();
        if (scale <= 0.01f) {
            DisplayMetrics metrics = webView.getContext().getResources().getDisplayMetrics();
            scale = metrics.density > 0 ? metrics.density : 1f;
        }
        long targetHeightLong = (long) Math.ceil(contentHeight * (double) scale);
        int targetHeight = (int) Math.min(Integer.MAX_VALUE, targetHeightLong);
        if (targetHeight <= webView.getHeight()) {
            // Content fits the viewport already; a plain viewport shot is exact.
            return captureViewport(webView);
        }
        checkSize(width, targetHeight);

        int left = webView.getLeft();
        int top = webView.getTop();
        // View.draw translates the canvas by -scrollY: a page the user has
        // scrolled down would be captured shifted up with a blank tail.
        // Park the scroll at the top for the capture and restore it after.
        int savedScrollY = webView.getScrollY();
        if (savedScrollY != 0) webView.scrollTo(0, 0);
        try {
            webView.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(targetHeight, View.MeasureSpec.EXACTLY));
            webView.layout(left, top, left + width, top + targetHeight);
            return drawSoftware(webView, width, targetHeight);
        } finally {
            if (savedScrollY != 0) webView.scrollTo(0, savedScrollY);
            // Restore the normal layout; the parent re-measures on the next frame.
            View parent = webView.getParent() instanceof View ? (View) webView.getParent() : null;
            if (parent != null) {
                parent.requestLayout();
            } else {
                webView.requestLayout();
            }
        }
    }

    // ------------------------------------------------------------------ drawing

    private static Bitmap drawSoftware(WebView webView, int width, int height) {
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        webView.draw(canvas);
        return bitmap;
    }

    private static void checkSize(int width, int heightPx) {
        if (heightPx > MAX_HEIGHT_PX || (long) width * (long) heightPx > MAX_PIXELS) {
            throw new IllegalArgumentException(
                    "صفحه برای اسکرین‌شات کامل بیش از سقف ایمن است (" + width + "×" + heightPx
                            + " پیکسل)؛ با fullPage=false فقط نمای جاری گرفته شود.");
        }
    }
}
