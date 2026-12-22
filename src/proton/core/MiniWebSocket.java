package proton.core;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

public final class MiniWebSocket implements Closeable {
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private final Socket socket;
    private final BufferedInputStream in;
    private final BufferedOutputStream out;
    private final Object writeLock = new Object();
    private final SecureRandom rng = new SecureRandom();
    private final AtomicInteger nextRpcId = new AtomicInteger(1);
    private final ConcurrentHashMap<Integer, CompletableFuture<String>> pending =
            new ConcurrentHashMap<>();
    private final Consumer<String> onEvent;
    private final BiConsumer<Integer, String> onClose;
    private volatile boolean open = true;
    private volatile boolean closing = false;
    private volatile boolean closeNotified = false;
    private final Thread readerThread;

    public MiniWebSocket(String wsUrl, int connectTimeoutMs, Consumer<String> onEvent) throws IOException {
        this(wsUrl, connectTimeoutMs, onEvent, null);
    }

    public MiniWebSocket(String wsUrl, int connectTimeoutMs, Consumer<String> onEvent,
                         BiConsumer<Integer, String> onClose) throws IOException {
        this.onEvent = onEvent;
        this.onClose = onClose;
        URI uri = URI.create(wsUrl);
        String scheme = uri.getScheme() == null ? "ws" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"ws".equals(scheme) && !"wss".equals(scheme)) {
            throw new IOException("Unsupported WebSocket scheme: " + scheme);
        }
        boolean tls = "wss".equals(scheme);
        String host = uri.getHost();
        if (host == null || host.isEmpty()) host = "127.0.0.1";
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
        String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty()) ? "/" : uri.getRawPath();
        if (uri.getRawQuery() != null && !uri.getRawQuery().isEmpty()) {
            path += "?" + uri.getRawQuery();
        }

        Socket plain = new Socket();
        plain.connect(new InetSocketAddress(host, port), Math.max(1500, connectTimeoutMs));
        plain.setTcpNoDelay(true);
        Socket sock;
        if (tls) {
            SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(plain, host, port, true);
            SSLParameters params = ssl.getSSLParameters();
            if (!host.matches("^\\d+\\.\\d+\\.\\d+\\.\\d+$") && !host.contains(":")) {
                params.setServerNames(Collections.singletonList(new SNIHostName(host)));
            }
            params.setEndpointIdentificationAlgorithm("HTTPS");
            ssl.setSSLParameters(params);
            ssl.setTcpNoDelay(true);
            ssl.setSoTimeout(Math.max(3000, connectTimeoutMs));
            ssl.startHandshake();
            sock = ssl;
        } else {
            plain.setSoTimeout(Math.max(3000, connectTimeoutMs));
            sock = plain;
        }
        this.socket = sock;
        this.in = new BufferedInputStream(sock.getInputStream(), 32768);
        this.out = new BufferedOutputStream(sock.getOutputStream(), 32768);

        byte[] nonce = new byte[16];
        rng.nextBytes(nonce);
        String wsKey = Base64.getEncoder().encodeToString(nonce);
        String hostHdr = ((tls && port == 443) || (!tls && port == 80)) ? host : (host + ":" + port);
        String req = "GET " + path + " HTTP/1.1\r\n"
                + "Host: " + hostHdr + "\r\n"
                + "Upgrade: websocket\r\n"
                + "Connection: Upgrade\r\n"
                + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                + "Sec-WebSocket-Version: 13\r\n\r\n";
        try {
            out.write(req.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String hdrBlock = readHttpResponseHeader(in);
            String[] hdrLines = hdrBlock.split("\r\n");
            String statusLine = hdrLines.length > 0 ? hdrLines[0].trim() : "EOF";
            if (!statusLine.matches("^HTTP/\\S+\\s+101(?:\\s.*|$)")) {
                String bodySnippet = readHttpErrorBodySnippet(sock, in, hdrLines);
                String errSummary = bodySnippet.isEmpty() ? statusLine : (statusLine + " | " + bodySnippet);
                System.out.println("[proton] ws handshake failed: " + errSummary);
                closeQuiet(1002, errSummary);
                throw new IOException("WebSocket handshake rejected: " + errSummary);
            }
            String expectedAccept = computeAcceptKey(wsKey);
            String actualAccept = null;
            for (int i = 1; i < hdrLines.length; i++) {
                int col = hdrLines[i].indexOf(':');
                if (col > 0) {
                    String k = hdrLines[i].substring(0, col).trim();
                    if ("sec-websocket-accept".equalsIgnoreCase(k)) {
                        actualAccept = hdrLines[i].substring(col + 1).trim();
                    }
                }
            }
            if (actualAccept == null || !actualAccept.equals(expectedAccept)) {
                closeQuiet(1002, "Invalid Sec-WebSocket-Accept");
                throw new IOException("Invalid Sec-WebSocket-Accept from endpoint");
            }
            sock.setSoTimeout(0);
        } catch (IOException ioe) {
            try { sock.close(); } catch (Throwable ignored) {}
            throw ioe;
        }

        this.readerThread = new Thread(this::readLoop, "proton-ws-rx");
        this.readerThread.setDaemon(true);
        this.readerThread.start();
    }

    public static String computeAcceptKey(String wsKey) throws IOException {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] dig = md.digest((wsKey + WS_GUID).getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(dig);
        } catch (Exception e) {
            throw new IOException("SHA-1 unavailable", e);
        }
    }

    private static String readHttpResponseHeader(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(512);
        int state = 0;
        while (buf.size() < 16384) {
            int b = in.read();
            if (b < 0) throw new EOFException("Unexpected EOF during WebSocket handshake");
            buf.write(b);
            if ((state == 0 && b == '\r') || (state == 2 && b == '\r')) state++;
            else if ((state == 1 && b == '\n') || (state == 3 && b == '\n')) state++;
            else state = (b == '\r') ? 1 : 0;
            if (state == 4) break;
        }
        return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static String readHttpErrorBodySnippet(Socket sock, InputStream in, String[] hdrLines) {
        try {
            int contentLen = -1;
            for (int i = 1; i < hdrLines.length; i++) {
                int col = hdrLines[i].indexOf(':');
                if (col > 0 && "content-length".equalsIgnoreCase(hdrLines[i].substring(0, col).trim())) {
                    try {
                        contentLen = Integer.parseInt(hdrLines[i].substring(col + 1).trim());
                    } catch (NumberFormatException ignored) {}
                }
            }
            int maxRead = contentLen >= 0 ? Math.min(contentLen, 512) : 512;
            if (maxRead <= 0) return "";
            sock.setSoTimeout(450);
            byte[] buf = new byte[maxRead];
            int total = 0;
            while (total < maxRead) {
                int n = in.read(buf, total, maxRead - total);
                if (n <= 0) break;
                total += n;
            }
            if (total <= 0) return "";
            return new String(buf, 0, total, StandardCharsets.UTF_8)
                    .replaceAll("\\s+", " ")
                    .trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    public boolean isOpen() {
        return open && !socket.isClosed();
    }

    public void sendText(String text) throws IOException {
        writeFrame(0x1, (text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
    }

    public void sendPong(byte[] payload) throws IOException {
        writeFrame(0xA, payload == null ? new byte[0] : payload);
    }

    public void sendClose(int code, String reason) throws IOException {
        byte[] reasonBytes = (reason == null || reason.isEmpty())
                ? new byte[0]
                : reason.getBytes(StandardCharsets.UTF_8);
        int maxReason = Math.min(reasonBytes.length, 123);
        byte[] payload = new byte[2 + maxReason];
        payload[0] = (byte) ((code >>> 8) & 0xFF);
        payload[1] = (byte) (code & 0xFF);
        if (maxReason > 0) System.arraycopy(reasonBytes, 0, payload, 2, maxReason);
        writeFrame(0x8, payload);
    }

    public String sendCdp(String method, String paramsJson, long timeoutMs) throws Exception {
        if (!isOpen()) throw new IOException("CDP WebSocket closed");
        int id = nextRpcId.getAndIncrement();
        CompletableFuture<String> fut = new CompletableFuture<>();
        pending.put(id, fut);
        String p = (paramsJson == null || paramsJson.trim().isEmpty()) ? "{}" : paramsJson.trim();
        String payload = "{\"id\":" + id + ",\"method\":" + AppState.quoteJson(method) + ",\"params\":" + p + "}";
        try {
            sendText(payload);
            return fut.get(Math.max(500L, timeoutMs), TimeUnit.MILLISECONDS);
        } finally {
            pending.remove(id);
        }
    }

    private void writeFrame(int opcode, byte[] payload) throws IOException {
        synchronized (writeLock) {
            if (!open) throw new IOException("WebSocket closed");
            int len = payload == null ? 0 : payload.length;
            out.write(0x80 | (opcode & 0x0F));
            if (len < 126) {
                out.write(0x80 | len);
            } else if (len <= 0xFFFF) {
                out.write(0x80 | 126);
                out.write((len >>> 8) & 0xFF);
                out.write(len & 0xFF);
            } else {
                out.write(0x80 | 127);
                long l64 = len;
                for (int s = 56; s >= 0; s -= 8) out.write((int) ((l64 >>> s) & 0xFF));
            }
            byte[] mask = new byte[4];
            rng.nextBytes(mask);
            out.write(mask);
            if (len > 0) {
                byte[] masked = new byte[len];
                for (int i = 0; i < len; i++) masked[i] = (byte) (payload[i] ^ mask[i & 3]);
                out.write(masked);
            }
            out.flush();
        }
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        readFully(in, buf, 0, len);
        return buf;
    }

    private static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        int total = 0;
        while (total < len) {
            int n = in.read(buf, off + total, len - total);
            if (n < 0) throw new EOFException("WebSocket EOF");
            total += n;
        }
    }

    private void readLoop() {
        ByteArrayOutputStream fragBuf = new ByteArrayOutputStream();
        int fragOpcode = -1;
        int closeCode = 1006;
        String closeReason = "";
        try {
            while (open) {
                int b0 = in.read();
                if (b0 < 0) { closeReason = "EOF"; break; }
                int b1 = in.read();
                if (b1 < 0) { closeReason = "EOF"; break; }
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long len = b1 & 0x7F;
                if (len == 126) {
                    byte[] ext = readExact(in, 2);
                    len = ((ext[0] & 0xFF) << 8) | (ext[1] & 0xFF);
                } else if (len == 127) {
                    byte[] ext = readExact(in, 8);
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | (ext[i] & 0xFFL);
                }
                if (len < 0 || len > 32L * 1024L * 1024L) {
                    throw new IOException("WebSocket frame too large: " + len);
                }
                byte[] mask = masked ? readExact(in, 4) : null;
                byte[] payload = len == 0 ? new byte[0] : readExact(in, (int) len);
                if (mask != null) {
                    for (int i = 0; i < payload.length; i++) payload[i] = (byte) (payload[i] ^ mask[i & 3]);
                }

                if (opcode == 0x8) { // CLOSE
                    closeCode = 1000;
                    closeReason = "";
                    if (payload.length >= 2) {
                        closeCode = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
                        if (payload.length > 2) {
                            closeReason = new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8);
                        }
                    }
                    System.out.println("[proton] ws close (" + closeCode + "): " + closeReason);
                    if (!closing) {
                        try { sendClose(closeCode, ""); } catch (Throwable ignored) {}
                    }
                    break;
                } else if (opcode == 0x9) { // PING -> masked PONG
                    try { sendPong(payload); } catch (Throwable ignored) {}
                    continue;
                } else if (opcode == 0xA) { // PONG
                    continue;
                }

                if (opcode == 0x1 || opcode == 0x2) {
                    if (fin && fragOpcode == -1) {
                        dispatchText(new String(payload, StandardCharsets.UTF_8));
                    } else {
                        fragOpcode = opcode;
                        fragBuf.reset();
                        fragBuf.write(payload);
                        if (fin) {
                            String msg = new String(fragBuf.toByteArray(), StandardCharsets.UTF_8);
                            fragBuf.reset();
                            fragOpcode = -1;
                            dispatchText(msg);
                        }
                    }
                } else if (opcode == 0x0 && fragOpcode != -1) {
                    fragBuf.write(payload);
                    if (fin) {
                        String msg = new String(fragBuf.toByteArray(), StandardCharsets.UTF_8);
                        fragBuf.reset();
                        fragOpcode = -1;
                        dispatchText(msg);
                    }
                }
            }
        } catch (Throwable ex) {
            if (closeReason.isEmpty()) closeReason = String.valueOf(ex.getMessage());
        } finally {
            closeQuiet(closeCode, closeReason);
        }
    }

    private void dispatchText(String json) {
        if (json == null || json.isEmpty()) return;
        if (!pending.isEmpty()) {
            Integer rpcId = extractTopLevelId(json);
            if (rpcId != null) {
                CompletableFuture<String> fut = pending.remove(rpcId);
                if (fut != null) {
                    fut.complete(json);
                    return;
                }
            }
        }
        if (onEvent != null) {
            try { onEvent.accept(json); } catch (Throwable ignored) {}
        }
    }

    private static Integer extractTopLevelId(String json) {
        Matcher m = Pattern
                .compile("^\\s*\\{[^\\{\\}]*?\"id\"\\s*:\\s*(\\d+)")
                .matcher(json);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (Throwable ignored) {}
        }
        return null;
    }

    private void closeQuiet(int code, String reason) {
        open = false;
        IOException ex = new IOException("WebSocket closed (" + code + "): " + reason);
        for (Integer k : new ArrayList<>(pending.keySet())) {
            CompletableFuture<String> f = pending.remove(k);
            if (f != null) f.completeExceptionally(ex);
        }
        try { socket.close(); } catch (Throwable ignored) {}
        if (!closeNotified && onClose != null) {
            closeNotified = true;
            try { onClose.accept(code, reason == null ? "" : reason); } catch (Throwable ignored) {}
        }
    }

    @Override
    public void close() {
        closing = true;
        if (open) {
            try { sendClose(1000, "closed"); } catch (Throwable ignored) {}
        }
        closeQuiet(1000, "closed");
    }
}
