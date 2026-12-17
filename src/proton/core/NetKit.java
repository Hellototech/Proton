package proton.core;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Proxy;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import javax.net.ssl.HttpsURLConnection;

public final class NetKit {
    public static final class HttpRes {
        public final int statusCode;
        public final String body;
        public HttpRes(int statusCode, String body) {
            this.statusCode = statusCode;
            this.body = body == null ? "" : body;
        }
    }

    @FunctionalInterface
    public interface ApiErrorFactory {
        Exception create(String provider, int status, String body);
    }

    public static volatile ApiErrorFactory apiErrorFactory;

    private static final Set<HttpURLConnection> ACTIVE_CONNS =
            Collections.synchronizedSet(new HashSet<>());

    private NetKit() {}

    public static String readStr(InputStream in) throws IOException {
        if (in == null) return "";
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    public static void abortAll() {
        List<HttpURLConnection> snapshot;
        synchronized (ACTIVE_CONNS) {
            snapshot = new ArrayList<>(ACTIVE_CONNS);
        }
        for (HttpURLConnection c : snapshot) {
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    public static HttpRes get(String url, Map<String, String> headers,
                              int connectTimeoutMs, int readTimeoutMs,
                              boolean followRedirects, boolean noProxy,
                              BooleanSupplier abortCheck) throws Exception {
        return request("GET", url, null, headers, connectTimeoutMs, readTimeoutMs,
                followRedirects, noProxy, abortCheck);
    }

    public static HttpRes postJson(String url, String jsonBody, Map<String, String> headers,
                                   int connectTimeoutMs, int readTimeoutMs,
                                   boolean noProxy, BooleanSupplier abortCheck) throws Exception {
        Map<String, String> merged = new LinkedHashMap<>();
        merged.put("Content-Type", "application/json");
        merged.put("Accept", "application/json");
        if (headers != null) merged.putAll(headers);
        return request("POST", url, jsonBody == null ? "" : jsonBody, merged,
                connectTimeoutMs, readTimeoutMs, false, noProxy, abortCheck);
    }

    public static String postStream(String url, Map<String, String> headers, String jsonBody,
                                    long runEpoch, Consumer<String> onDelta) throws Exception {
        return postStream(url, headers, jsonBody, runEpoch, false, 60_000, onDelta);
    }

    public static String postStream(String url, Map<String, String> headers, String jsonBody,
                                    long runEpoch, boolean noProxy, int readTimeoutMs,
                                    Consumer<String> onDelta) throws Exception {
        if (!AppState.isEpochCurrent(runEpoch)) {
            throw new CancellationException("Stale epoch");
        }
        URL target = URI.create(url).toURL();
        HttpURLConnection c = (HttpURLConnection) (noProxy
                ? target.openConnection(Proxy.NO_PROXY)
                : target.openConnection());
        if (c instanceof HttpsURLConnection) {
            ((HttpsURLConnection) c).setInstanceFollowRedirects(false);
        } else {
            c.setInstanceFollowRedirects(false);
        }
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(15_000);
        c.setReadTimeout(Math.max(2000, readTimeoutMs));
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "text/event-stream, application/x-ndjson, application/json");
        if (headers != null) {
            for (Map.Entry<String, String> e : headers.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    c.setRequestProperty(e.getKey(), e.getValue());
                }
            }
        }

        ACTIVE_CONNS.add(c);
        StringBuilder full = new StringBuilder();
        try {
            byte[] bytes = (jsonBody == null ? "" : jsonBody).getBytes(StandardCharsets.UTF_8);
            try (OutputStream os = c.getOutputStream()) {
                os.write(bytes);
            }
            int code = c.getResponseCode();
            if (code >= 400) {
                String err = readStr(c.getErrorStream());
                ApiErrorFactory errFactory = apiErrorFactory;
                if (errFactory != null) throw errFactory.create("stream", code, err);
                throw new IOException("stream " + code + ": " + AppState.shortStr(err));
            }
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (!AppState.isEpochCurrent(runEpoch) || Thread.currentThread().isInterrupted()) {
                        try { c.disconnect(); } catch (Throwable ignored) {}
                        throw new CancellationException("Epoch invalidated");
                    }
                    String trimmed = line.trim();
                    if (trimmed.isEmpty() || trimmed.startsWith(":")) continue;
                    String jsonLine = trimmed;
                    if (trimmed.startsWith("data:")) {
                        jsonLine = trimmed.substring(5).trim();
                        if (jsonLine.isEmpty() || "[DONE]".equals(jsonLine)) continue;
                    }
                    String delta = extractStreamDeltaText(jsonLine);
                    if (delta != null && !delta.isEmpty()) {
                        full.append(delta);
                        if (onDelta != null) {
                            try { onDelta.accept(delta); } catch (Throwable ignored) {}
                        }
                    }
                }
            }
            return full.toString();
        } finally {
            ACTIVE_CONNS.remove(c);
            try { c.disconnect(); } catch (Throwable ignored) {}
        }
    }

    private static String extractStreamDeltaText(String jsonLine) {
        if (jsonLine == null || jsonLine.isEmpty() || jsonLine.charAt(0) != '{') return "";
        AppState.JsonBridge jb = AppState.jsonBridge;
        if (jb == null) return "";
        try {
            Object root = jb.parse(jsonLine);
            // 1) Google Gemini SSE
            Object gParts = jb.dig(root, "candidates", 0, "content", "parts");
            if (gParts instanceof List) {
                StringBuilder sb = new StringBuilder();
                for (Object po : (List<?>) gParts) {
                    if (!(po instanceof Map)) continue;
                    Map<?, ?> pm = (Map<?, ?>) po;
                    if (Boolean.TRUE.equals(pm.get("thought"))) continue;
                    Object t = pm.get("text");
                    if (t != null) sb.append(t.toString());
                }
                if (sb.length() > 0) return sb.toString();
            }
            // 2) OpenAI / OpenRouter SSE
            Object oaDelta = jb.dig(root, "choices", 0, "delta", "content");
            if (oaDelta != null) return oaDelta.toString();
            // 3) Local Ollama NDJSON (/api/chat or /api/generate)
            Object olMsg = jb.dig(root, "message", "content");
            if (olMsg != null) return olMsg.toString();
            Object olResp = jb.dig(root, "response");
            if (olResp != null) return olResp.toString();
        } catch (Throwable ignored) {}
        return "";
    }

    public static HttpRes request(String method, String url, String body, Map<String, String> headers,
                                  int connectTimeoutMs, int readTimeoutMs,
                                  boolean followRedirects, boolean noProxy,
                                  BooleanSupplier abortCheck) throws Exception {
        if (abortCheck != null && abortCheck.getAsBoolean()) {
            throw new CancellationException("Cancelled by user");
        }
        final AtomicReference<HttpURLConnection> connRef = new AtomicReference<>();
        if (abortCheck == null) {
            return executeBlocking(method, url, body, headers, connectTimeoutMs, readTimeoutMs,
                    followRedirects, noProxy, connRef);
        }
        CompletableFuture<HttpRes> fut = CompletableFuture.supplyAsync(() -> {
            try {
                return executeBlocking(method, url, body, headers, connectTimeoutMs, readTimeoutMs,
                        followRedirects, noProxy, connRef);
            } catch (Exception ex) {
                throw new RuntimeException(ex);
            }
        });
        while (true) {
            if (abortCheck.getAsBoolean() || Thread.currentThread().isInterrupted()) {
                HttpURLConnection c = connRef.getAndSet(null);
                if (c != null) { try { c.disconnect(); } catch (Throwable ignored) {} }
                fut.cancel(true);
                throw new CancellationException(Thread.currentThread().isInterrupted()
                        ? "Interrupted" : "Cancelled by user");
            }
            try {
                return fut.get(100, TimeUnit.MILLISECONDS);
            } catch (TimeoutException te) {
                // Keep polling abortCheck every 100ms until the connection returns or cancels.
            } catch (ExecutionException ee) {
                Throwable cause = ee.getCause();
                if (cause instanceof RuntimeException && cause.getCause() instanceof Exception) {
                    throw (Exception) cause.getCause();
                }
                if (cause instanceof Exception) throw (Exception) cause;
                throw new IOException(String.valueOf(cause));
            } catch (InterruptedException ie) {
                HttpURLConnection c = connRef.getAndSet(null);
                if (c != null) { try { c.disconnect(); } catch (Throwable ignored) {} }
                fut.cancel(true);
                Thread.currentThread().interrupt();
                throw new CancellationException("Interrupted");
            }
        }
    }

    private static HttpRes executeBlocking(String method, String url, String body,
                                           Map<String, String> headers,
                                           int connectTimeoutMs, int readTimeoutMs,
                                           boolean followRedirects, boolean noProxy,
                                           AtomicReference<HttpURLConnection> connRef) throws Exception {
        String curUrl = url;
        String curMethod = method == null ? "GET" : method.toUpperCase(Locale.ROOT);
        String curBody = body;
        int hops = followRedirects ? 5 : 0;

        for (int i = 0; i <= hops; i++) {
            URL target = URI.create(curUrl).toURL();
            HttpURLConnection c = (HttpURLConnection) (noProxy
                    ? target.openConnection(Proxy.NO_PROXY)
                    : target.openConnection());
            if (c instanceof HttpsURLConnection) {
                HttpsURLConnection https = (HttpsURLConnection) c;
                https.setInstanceFollowRedirects(false);
            } else {
                c.setInstanceFollowRedirects(false);
            }
            c.setRequestMethod(curMethod);
            c.setConnectTimeout(Math.max(100, connectTimeoutMs));
            c.setReadTimeout(Math.max(100, readTimeoutMs));
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if (e.getKey() != null && e.getValue() != null) {
                        c.setRequestProperty(e.getKey(), e.getValue());
                    }
                }
            }

            ACTIVE_CONNS.add(c);
            connRef.set(c);
            try {
                if ("POST".equals(curMethod) || "PUT".equals(curMethod) || "PATCH".equals(curMethod)) {
                    c.setDoOutput(true);
                    byte[] bytes = (curBody == null ? "" : curBody).getBytes(StandardCharsets.UTF_8);
                    try (OutputStream os = c.getOutputStream()) {
                        os.write(bytes);
                    }
                }
                int code = c.getResponseCode();
                if (followRedirects && i < hops
                        && (code == 301 || code == 302 || code == 303 || code == 307 || code == 308)) {
                    String loc = c.getHeaderField("Location");
                    if (loc != null && !loc.trim().isEmpty()) {
                        curUrl = URI.create(curUrl).resolve(loc.trim()).toString();
                        if (code == 301 || code == 302 || code == 303) {
                            curMethod = "GET";
                            curBody = null;
                        }
                        continue;
                    }
                }
                InputStream in = (code >= 400) ? c.getErrorStream() : c.getInputStream();
                String respBody = readStr(in);
                return new HttpRes(code, respBody);
            } finally {
                ACTIVE_CONNS.remove(c);
                connRef.compareAndSet(c, null);
                try { c.disconnect(); } catch (Throwable ignored) {}
            }
        }
        throw new IOException("Too many redirects for " + url);
    }

    /** Optional in-process JDK compiler invoked reflectively so java.compiler is not required at compile time. */
    public static int trySystemJavaCompiler(OutputStream errOut, String... args) {
        try {
            Class<?> tp = Class.forName("javax.tools.ToolProvider");
            Object jc = tp.getMethod("getSystemJavaCompiler").invoke(null);
            if (jc == null) return Integer.MIN_VALUE;
            Object rc = jc.getClass()
                    .getMethod("run", InputStream.class, OutputStream.class, OutputStream.class, String[].class)
                    .invoke(jc, null, errOut, errOut, args);
            return rc instanceof Integer ? (Integer) rc : -1;
        } catch (Throwable ignored) {
            return Integer.MIN_VALUE;
        }
    }
}
