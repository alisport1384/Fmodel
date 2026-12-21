package com.aaicl.app;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Plain HTTP transport used by the app shell.
 *
 * A request made from the WebView is subject to CORS, and the service serves the
 * image endpoints without an Access-Control-Allow-Origin header, so the page can
 * never read those responses. A native request has no such restriction, so the
 * app performs its API calls here and hands the body back to the page.
 *
 * Kept free of Android types so the same code is exercised by the JVM test.
 */
public final class HttpTransport {

    public static final class Result {
        public final int status;
        public final String text;

        public Result(int status, String text) {
            this.status = status;
            this.text = text;
        }

        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /**
     * Performs one request and returns the status with the response body as text.
     * {@code body} may be null or empty; it is still written as a zero-length body
     * for methods that carry one, because a flagged-but-unwritten body reaches the
     * server as nothing at all and is rejected as an invalid JSON body.
     */
    public static Result send(String url, String verb, Map<String, String> headers, byte[] body,
                              int connectTimeoutMs, int readTimeoutMs, int maxBytes) throws Exception {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod(verb == null ? "GET" : verb.toUpperCase());
            conn.setConnectTimeout(connectTimeoutMs);
            conn.setReadTimeout(readTimeoutMs);
            conn.setInstanceFollowRedirects(false);
            conn.setUseCaches(false);
            conn.setRequestProperty("Accept", "application/json");
            // an explicit Accept-Encoding switches transparent decompression off; the
            // response is read as-is, so nothing has to be un-gzipped
            conn.setRequestProperty("Accept-Encoding", "identity");
            if (headers != null) {
                for (Map.Entry<String, String> entry : headers.entrySet()) {
                    if (entry.getKey() != null && entry.getValue() != null) {
                        conn.setRequestProperty(entry.getKey(), entry.getValue());
                    }
                }
            }
            boolean carriesBody = !"GET".equalsIgnoreCase(conn.getRequestMethod())
                    && !"HEAD".equalsIgnoreCase(conn.getRequestMethod());
            if (carriesBody) {
                byte[] payload = body == null ? new byte[0] : body;
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(payload.length);
                // opening the stream is what sends the body
                try (OutputStream out = conn.getOutputStream()) {
                    if (payload.length > 0) out.write(payload);
                    out.flush();
                }
            }
            int status = conn.getResponseCode();
            InputStream stream = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String text = "";
            if (stream != null) {
                try (InputStream in = stream) {
                    text = read(in, maxBytes);
                }
            }
            return new Result(status, text);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String read(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int read;
        while ((read = in.read(chunk)) > 0) {
            if (buffer.size() + read > maxBytes) {
                throw new IllegalStateException("پاسخ سرویس بیش از حد بزرگ است.");
            }
            buffer.write(chunk, 0, read);
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }
}
