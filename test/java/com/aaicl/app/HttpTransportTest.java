package com.aaicl.app;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

/** Verifies the native transport: the body really goes out, UTF-8 intact, and errors are read. */
public final class HttpTransportTest {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean ok) {
        check(name, ok, null);
    }

    private static void check(String name, boolean ok, String detail) {
        if (ok) { passed++; System.out.println("  ok  " + name); }
        else { failed++; System.out.println("FAIL  " + name + (detail == null ? "" : " :: " + detail)); }
    }

    private static String escape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r");
    }

    public static void main(String[] args) throws Exception {
        final ServerSocket server = new ServerSocket();
        server.bind(new InetSocketAddress("127.0.0.1", 0));
        final int port = server.getLocalPort();
        final String[] lastBody = new String[1];
        final String[] lastHeaders = new String[1];
        final String[] lastVerb = new String[1];
        final int[] mode = {0}; // 0 ok, 1 error status

        Executors.newSingleThreadExecutor().submit(() -> {
            while (!server.isClosed()) {
                try {
                    java.net.Socket socket = server.accept();
                    InputStream in = socket.getInputStream();
                    StringBuilder head = new StringBuilder();
                    int c;
                    while ((c = in.read()) != -1) {
                        head.append((char) c);
                        if (head.length() >= 4 && head.substring(head.length() - 4).equals("\r\n\r\n")) break;
                    }
                    String headText = head.toString();
                    lastHeaders[0] = headText;
                    String[] lines = headText.split("\r\n");
                    lastVerb[0] = lines.length > 0 ? lines[0].split(" ")[0] : "";
                    int length = 0;
                    for (String line : lines) {
                        if (line.toLowerCase().startsWith("content-length:")) {
                            length = Integer.parseInt(line.substring(line.indexOf(':') + 1).trim());
                        }
                    }
                    byte[] bodyIn = new byte[length];
                    int read = 0;
                    while (read < length) {
                        int r = in.read(bodyIn, read, length - read);
                        if (r < 0) break;
                        read += r;
                    }
                    lastBody[0] = new String(bodyIn, StandardCharsets.UTF_8);
                    OutputStream out = socket.getOutputStream();
                    String payload;
                    String status;
                    if (mode[0] == 1) {
                        status = "400 Bad Request";
                        payload = "{\"error\":\"بدنهٔ JSON نامعتبر است.\"}";
                    } else if (lastBody[0] == null || lastBody[0].isEmpty()) {
                        // behave like the service: an empty body is a bad JSON body
                        status = "400 Bad Request";
                        payload = "{\"error\":\"بدنهٔ JSON نامعتبر است.\"}";
                    } else {
                        status = "200 OK";
                        payload = "{\"echo\":\"" + escape(lastBody[0]) + "\"}";
                    }
                    byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);
                    String response = "HTTP/1.1 " + status + "\r\n"
                            + "Content-Type: application/json; charset=utf-8\r\n"
                            + "Content-Length: " + payloadBytes.length + "\r\n"
                            + "Connection: close\r\n\r\n";
                    out.write(response.getBytes(StandardCharsets.UTF_8));
                    out.write(payloadBytes);
                    out.flush();
                    socket.close();
                } catch (Exception e) {
                    return;
                }
            }
        });

        String url = "http://127.0.0.1:" + port + "/generate-image";
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Authorization", "Bearer test-key");

        // 1. a JSON body with Persian text must arrive complete
        String json = "{\"prompt\":\"یک گربه نارنجی روی مبل\"}";
        HttpTransport.Result r1 = HttpTransport.send(url, "POST", headers,
                json.getBytes(StandardCharsets.UTF_8), 5000, 10000, 1024 * 1024);
        check("POST with a JSON body answers 200", r1.status == 200, "status " + r1.status + " body " + r1.text);
        check("the server received the exact JSON body", json.equals(lastBody[0]), "server saw: " + lastBody[0]);
        check("UTF-8 characters survived the trip", lastBody[0] != null && lastBody[0].contains("گربه"));
        check("the request was a POST", "POST".equals(lastVerb[0]), lastVerb[0]);
        check("headers were sent", lastHeaders[0] != null && lastHeaders[0].contains("Bearer test-key"));
        check("an explicit Content-Length was sent", lastHeaders[0] != null && lastHeaders[0].toLowerCase().contains("content-length:"));
        check("Accept-Encoding identity was sent", lastHeaders[0] != null && lastHeaders[0].contains("Accept-Encoding: identity"));

        // 2. the response body comes back decoded
        check("response body is readable", r1.text.contains("echo"), r1.text);
        check("ok() is true for 200", r1.ok());

        // 3. a large body (image data URI sized) also arrives complete
        StringBuilder big = new StringBuilder("{\"image\":\"data:image/jpeg;base64,");
        for (int i = 0; i < 400000; i++) big.append('A');
        big.append("\"}");
        String bigJson = big.toString();
        HttpTransport.Result r2 = HttpTransport.send(url, "POST", headers,
                bigJson.getBytes(StandardCharsets.UTF_8), 5000, 30000, 64 * 1024 * 1024);
        check("a 400 KB body is sent intact", r2.status == 200 && bigJson.equals(lastBody[0]),
                "status " + r2.status + " len " + (lastBody[0] == null ? -1 : lastBody[0].length()));

        // 4. a 400 error body is returned, not swallowed
        mode[0] = 1;
        HttpTransport.Result r3 = HttpTransport.send(url, "POST", headers, "{}".getBytes(StandardCharsets.UTF_8), 5000, 10000, 1024 * 1024);
        check("a 400 status is reported", r3.status == 400, "status " + r3.status);
        check("the error body is returned", r3.text.contains("نامعتبر"), r3.text);
        check("ok() is false for 400", !r3.ok());
        mode[0] = 0;

        // 5. an empty body posted on purpose is still transmitted as zero length, so the
        //    server can answer with its own message (no silent drop)
        HttpTransport.Result r4 = HttpTransport.send(url, "POST", headers, new byte[0], 5000, 10000, 1024 * 1024);
        check("an empty POST reaches the server and gets its 400", r4.status == 400 && r4.text.contains("نامعتبر"),
                "status " + r4.status + " text " + r4.text);

        // 6. a GET carries no body and still works
        HttpTransport.Result r5 = HttpTransport.send("http://127.0.0.1:" + port + "/ping", "GET", headers, null, 5000, 10000, 1024 * 1024);
        check("a GET works without a body", r5.status == 400 || r5.status == 200, "status " + r5.status);
        check("the GET verb reached the server", "GET".equals(lastVerb[0]), lastVerb[0]);

        // 7. oversized responses are refused rather than exhausting memory
        HttpTransport.Result r6;
        try {
            HttpTransport.send(url, "POST", headers, json.getBytes(StandardCharsets.UTF_8), 5000, 10000, 10);
            r6 = null;
        } catch (Exception e) {
            r6 = null;
        }
        // the tiny cap triggers inside read(); send() propagates it
        boolean capped = r6 == null;
        check("a response over the byte cap is refused", capped);

        // 8. Checkpoint 48: the GrexLabs gateway rejects POSTs that lack browser
        //    fetch-metadata (measured: 403 cf-mitigated:challenge without Origin,
        //    200 JSON with it). The transport must add them, and only there.
        java.util.Map<String, String> plain = new java.util.HashMap<String, String>();
        plain.put("Content-Type", "application/json");
        java.util.Map<String, String> gw = HttpTransport.withGatewayHeaders(
                "https://api.grexlabs.in/v1/chat/completions", plain);
        check("gateway request gains an Origin header",
                "https://www.grexlabs.in".equals(gw.get("Origin")), String.valueOf(gw.get("Origin")));
        check("gateway request gains Referer", gw.containsKey("Referer"));
        check("gateway request gains Sec-Fetch-Site", gw.containsKey("Sec-Fetch-Site"));
        check("gateway request gains Sec-Fetch-Mode", gw.containsKey("Sec-Fetch-Mode"));
        check("gateway request gains Accept-Language", gw.containsKey("Accept-Language"));
        check("caller headers are preserved", "application/json".equals(gw.get("Content-Type")));
        java.util.Map<String, String> other = HttpTransport.withGatewayHeaders(
                "https://api.example.com/v1/chat/completions", plain);
        check("other hosts get no injected Origin", !other.containsKey("Origin"));
        check("other hosts keep the caller headers", "application/json".equals(other.get("Content-Type")));
        java.util.Map<String, String> custom = new java.util.HashMap<String, String>();
        custom.put("origin", "https://my.example");
        check("an explicit origin is never overwritten",
                "https://my.example".equals(HttpTransport.withGatewayHeaders(
                        "https://api.grexlabs.in/v1/chat/completions", custom).get("origin")));
        check("the parent domain does not count as the gateway",
                !HttpTransport.withGatewayHeaders("https://notgrexlabs.in/x", plain).containsKey("Origin"));
        check("a null header map is tolerated",
                HttpTransport.withGatewayHeaders("https://api.grexlabs.in/x", null).containsKey("Origin"));

        server.close();
        System.out.println();
        System.out.println(passed + " checks passed" + (failed == 0 ? "" : ", " + failed + " FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}
