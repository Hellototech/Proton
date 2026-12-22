package proton.live;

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
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import proton.live.LiveContracts.SocketListener;

/**
 * Pure {@code java.base} RFC 6455 WebSocket ({@code wss://}) transport client
 * delivering lifecycle and UTF-8 message events to {@link SocketListener}.
 */
public final class LiveSocketClient implements Closeable {
    private static final String WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    private static final int DEFAULT_CONNECT_TIMEOUT_MS = 10_000;
    private static final int MAX_HTTP_HEADER_BYTES = 32_768;
    private static final int MAX_ERROR_BODY_BYTES = 1_024;
    private static final int MAX_FRAME_BYTES = 32 * 1024 * 1024;
    private static final int IO_BUFFER_BYTES = 32_768;

    private final Object lifecycleLock = new Object();
    private final Object writeLock = new Object();
    private final SecureRandom rng = new SecureRandom();
    private volatile Connection activeConnection;

    /** Creates an idle WebSocket client ready for {@link #connect(String, int, SocketListener)}. */
    public LiveSocketClient() {}

    /**
     * Creates a new {@link LiveSocketClient} and starts an asynchronous connection.
     */
    public static LiveSocketClient open(String wssUrl, int connectTimeoutMs, SocketListener listener) {
        LiveSocketClient client = new LiveSocketClient();
        client.connect(wssUrl, connectTimeoutMs, listener);
        return client;
    }

    /**
     * Asynchronously connects to {@code wssUrl}, completes TLS + SNI and the RFC 6455
     * HTTP/1.1 upgrade handshake, notifies {@link SocketListener#onOpen()}, and runs
     * the frame reader loop on a daemon thread.
     */
    public void connect(String wssUrl, int connectTimeoutMs, SocketListener listener) {
        Objects.requireNonNull(listener, "listener");
        Connection conn = new Connection(listener);
        Connection previous;
        synchronized (lifecycleLock) {
            previous = activeConnection;
            activeConnection = conn;
        }
        if (previous != null) {
            closeConnection(previous, 1000, "replaced", true, false);
        }

        Thread worker = new Thread(() -> runConnectAndRead(conn, wssUrl, connectTimeoutMs), "proton-live-ws");
        worker.setDaemon(true);
        conn.readerThread = worker;
        worker.start();
    }

    /**
     * Returns {@code true} when the WebSocket upgrade is complete and the underlying socket is open.
     */
    public boolean isOpen() {
        Connection conn = activeConnection;
        if (conn == null || !conn.open.get()) {
            return false;
        }
        Socket sock = conn.socket;
        return sock != null && !sock.isClosed();
    }

    /**
     * Thread-safely sends a masked UTF-8 text frame ({@code 0x1}) across the active connection.
     */
    public void sendText(String utf8Json) {
        Connection conn = activeConnection;
        if (conn == null || !conn.open.get()) {
            return;
        }
        byte[] payload = (utf8Json == null ? "" : utf8Json).getBytes(StandardCharsets.UTF_8);
        try {
            writeFrame(conn, 0x1, payload, true);
        } catch (IOException ioe) {
            if (!conn.closing.get()) {
                notifyError(conn, ioe);
                closeConnection(conn, 1006, safeMessage(ioe), false, true);
            }
        }
    }

    /**
     * Thread-safely sends a masked PONG control frame ({@code 0xA}).
     */
    public void sendPong(byte[] payload) {
        sendPong(activeConnection, payload);
    }

    private void sendPong(Connection conn, byte[] payload) {
        if (conn == null || !conn.open.get()) {
            return;
        }
        byte[] body = payload == null ? new byte[0] : payload;
        if (body.length > 125) {
            byte[] truncated = new byte[125];
            System.arraycopy(body, 0, truncated, 0, 125);
            body = truncated;
        }
        try {
            writeFrame(conn, 0xA, body, true);
        } catch (IOException ioe) {
            if (!conn.closing.get()) {
                notifyError(conn, ioe);
                closeConnection(conn, 1006, safeMessage(ioe), false, true);
            }
        }
    }

    /**
     * Cleanly closes the WebSocket connection, sending a CLOSE frame if open.
     */
    @Override
    public void close() {
        Connection conn;
        synchronized (lifecycleLock) {
            conn = activeConnection;
            activeConnection = null;
        }
        if (conn != null) {
            closeConnection(conn, 1000, "closed", true, true);
        }
    }

    /**
     * Computes the RFC 6455 {@code Sec-WebSocket-Accept} header value for {@code wsKey}.
     */
    public static String computeAcceptKey(String wsKey) throws IOException {
        Objects.requireNonNull(wsKey, "wsKey");
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] digest = md.digest((wsKey + WS_GUID).getBytes(StandardCharsets.US_ASCII));
            return Base64.getEncoder().encodeToString(digest);
        } catch (Exception e) {
            throw new IOException("SHA-1 unavailable for WebSocket handshake", e);
        }
    }

    /**
     * Strictly reads {@code len} bytes from {@code in} into {@code buf} at {@code off},
     * looping until all requested bytes are read or throwing {@link EOFException}.
     */
    public static void readFully(InputStream in, byte[] buf, int off, int len) throws IOException {
        Objects.requireNonNull(in, "in");
        Objects.requireNonNull(buf, "buf");
        if (off < 0 || len < 0 || off > buf.length || len > buf.length - off) {
            throw new IndexOutOfBoundsException("Invalid readFully bounds");
        }
        int total = 0;
        while (total < len) {
            int n = in.read(buf, off + total, len - total);
            if (n < 0) {
                throw new EOFException("Unexpected WebSocket EOF (" + total + "/" + len + " bytes)");
            }
            total += n;
        }
    }

    private void runConnectAndRead(Connection conn, String wssUrl, int connectTimeoutMs) {
        try {
            if (wssUrl == null || wssUrl.trim().isEmpty()) {
                throw new IllegalArgumentException("WebSocket URL is empty");
            }
            URI uri = URI.create(wssUrl.trim());
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"wss".equals(scheme) && !"ws".equals(scheme)) {
                throw new IOException("Unsupported WebSocket scheme: " + scheme);
            }
            boolean tls = "wss".equals(scheme);
            String host = uri.getHost();
            if (host == null || host.isEmpty()) {
                throw new IOException("WebSocket URL missing host: " + wssUrl);
            }
            int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
            String pathAndQuery = buildPathAndQuery(uri);
            int timeoutMs = connectTimeoutMs > 0 ? connectTimeoutMs : DEFAULT_CONNECT_TIMEOUT_MS;

            if (conn.closing.get() || activeConnection != conn) {
                return;
            }

            Socket plain = new Socket();
            conn.socket = plain;
            if (conn.closing.get() || activeConnection != conn) {
                quietCloseSocket(plain);
                return;
            }
            plain.connect(new InetSocketAddress(host, port), timeoutMs);
            plain.setTcpNoDelay(true);
            plain.setSoTimeout(timeoutMs);

            Socket sock;
            if (tls) {
                SSLSocketFactory factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
                SSLSocket ssl = (SSLSocket) factory.createSocket(plain, host, port, true);
                conn.socket = ssl;
                if (conn.closing.get() || activeConnection != conn) {
                    quietCloseSocket(ssl);
                    return;
                }
                SSLParameters params = ssl.getSSLParameters();
                if (!isIpAddress(host)) {
                    params.setServerNames(List.of(new SNIHostName(host)));
                }
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.setTcpNoDelay(true);
                ssl.setSoTimeout(timeoutMs);
                ssl.startHandshake();
                sock = ssl;
            } else {
                sock = plain;
            }

            if (conn.closing.get() || activeConnection != conn) {
                quietCloseSocket(sock);
                return;
            }

            BufferedInputStream in = new BufferedInputStream(sock.getInputStream(), IO_BUFFER_BYTES);
            BufferedOutputStream out = new BufferedOutputStream(sock.getOutputStream(), IO_BUFFER_BYTES);
            conn.in = in;
            conn.out = out;

            byte[] nonce = new byte[16];
            rng.nextBytes(nonce);
            String wsKey = Base64.getEncoder().encodeToString(nonce);
            String hostHeader = ((tls && port == 443) || (!tls && port == 80)) ? host : (host + ":" + port);

            String request = "GET " + pathAndQuery + " HTTP/1.1\r\n"
                    + "Host: " + hostHeader + "\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + wsKey + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n";

            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            String headerBlock = readHttpResponseHeader(in);
            String[] lines = headerBlock.split("\r\n");
            String statusLine = lines.length > 0 ? lines[0].trim() : "EOF";
            if (!statusLine.matches("(?i)^HTTP/\\S+\\s+101(?:\\s.*|$)")) {
                String bodySnippet = readHttpErrorBodySnippet(sock, in, lines);
                String errSummary = bodySnippet.isEmpty() ? statusLine : (statusLine + " | " + bodySnippet);
                throw new IOException("WebSocket upgrade failed: " + errSummary);
            }

            String expectedAccept = computeAcceptKey(wsKey);
            String actualAccept = findHeaderValue(lines, "Sec-WebSocket-Accept");
            if (actualAccept == null || !actualAccept.equals(expectedAccept)) {
                throw new IOException("Invalid Sec-WebSocket-Accept header from server");
            }

            sock.setSoTimeout(0);
            synchronized (conn) {
                if (conn.closing.get() || activeConnection != conn) {
                    quietCloseSocket(sock);
                    return;
                }
                conn.open.set(true);
                conn.opened = true;
            }
            try {
                conn.listener.onOpen();
            } catch (Throwable listenerErr) {
                notifyError(conn, listenerErr);
            }

            readLoop(conn);
        } catch (Throwable err) {
            if (!conn.closing.get()) {
                notifyError(conn, err);
                closeConnection(conn, 1006, safeMessage(err), false, conn.opened);
            } else {
                closeConnection(conn, 1000, "closed", false, conn.opened);
            }
        }
    }

    private void readLoop(Connection conn) {
        ByteArrayOutputStream fragBuf = new ByteArrayOutputStream();
        int fragOpcode = -1;
        int closeCode = 1006;
        String closeReason = "";
        boolean notifyClose = true;

        try {
            BufferedInputStream in = conn.in;
            while (conn.open.get() && !conn.closing.get()) {
                int b0 = in.read();
                if (b0 < 0) {
                    closeReason = "EOF";
                    break;
                }
                int b1 = in.read();
                if (b1 < 0) {
                    throw new EOFException("Truncated WebSocket frame header");
                }

                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                boolean masked = (b1 & 0x80) != 0;
                long payloadLen = b1 & 0x7F;

                if (payloadLen == 126) {
                    byte[] ext = readExact(in, 2);
                    payloadLen = ((ext[0] & 0xFFL) << 8) | (ext[1] & 0xFFL);
                } else if (payloadLen == 127) {
                    byte[] ext = readExact(in, 8);
                    payloadLen = 0L;
                    for (int i = 0; i < 8; i++) {
                        payloadLen = (payloadLen << 8) | (ext[i] & 0xFFL);
                    }
                }

                if (payloadLen < 0 || payloadLen > MAX_FRAME_BYTES) {
                    throw new IOException("WebSocket frame length out of bounds: " + payloadLen);
                }

                byte[] maskKey = masked ? readExact(in, 4) : null;
                byte[] payload = payloadLen == 0 ? new byte[0] : readExact(in, (int) payloadLen);
                if (maskKey != null) {
                    for (int i = 0; i < payload.length; i++) {
                        payload[i] = (byte) (payload[i] ^ maskKey[i & 3]);
                    }
                }

                // Control frames (0x8..0xA) may appear between fragmented data frames.
                if (opcode >= 0x8) {
                    if (!fin || payload.length > 125) {
                        throw new IOException("Invalid WebSocket control frame (opcode=" + opcode + ")");
                    }
                    if (opcode == 0x9) { // PING -> immediate masked PONG
                        sendPong(conn, payload);
                        continue;
                    }
                    if (opcode == 0xA) { // PONG -> ignore
                        continue;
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
                        int echoCode = (closeCode == 1000 || closeCode == 1001 || closeCode == 1002 || closeCode == 1003
                                || (closeCode >= 1007 && closeCode <= 1014)
                                || (closeCode >= 3000 && closeCode <= 4999)) ? closeCode : 1000;
                        if (!conn.closing.get()) {
                            try {
                                sendCloseFrame(conn, echoCode, "");
                            } catch (IOException ignored) {}
                        }
                        closeConnection(conn, closeCode, closeReason, false, true);
                        notifyClose = false;
                        break;
                    }
                    throw new IOException("Unsupported WebSocket control opcode: " + opcode);
                }

                if (opcode == 0x1 || opcode == 0x2) {
                    if (fragOpcode != -1) {
                        throw new IOException("Received new data frame before previous fragment completed");
                    }
                    if (fin) {
                        deliverMessage(conn, new String(payload, StandardCharsets.UTF_8));
                    } else {
                        fragOpcode = opcode;
                        fragBuf.reset();
                        fragBuf.write(payload);
                    }
                } else if (opcode == 0x0) {
                    if (fragOpcode == -1) {
                        throw new IOException("Unexpected WebSocket continuation frame");
                    }
                    if (fragBuf.size() + payload.length > MAX_FRAME_BYTES) {
                        throw new IOException("Reassembled WebSocket message exceeds limit");
                    }
                    fragBuf.write(payload);
                    if (fin) {
                        String message = new String(fragBuf.toByteArray(), StandardCharsets.UTF_8);
                        if (fragBuf.size() > 65_536) {
                            fragBuf = new ByteArrayOutputStream();
                        } else {
                            fragBuf.reset();
                        }
                        fragOpcode = -1;
                        deliverMessage(conn, message);
                    }
                } else {
                    throw new IOException("Unsupported WebSocket data opcode: " + opcode);
                }
            }
        } catch (Throwable err) {
            if (!conn.closing.get()) {
                closeReason = safeMessage(err);
                notifyError(conn, err);
            } else {
                closeCode = 1000;
                closeReason = "closed";
            }
        } finally {
            if (notifyClose) {
                closeConnection(conn, conn.closing.get() ? 1000 : closeCode,
                        conn.closing.get() ? "closed" : closeReason, false, true);
            }
        }
    }

    private void deliverMessage(Connection conn, String utf8Message) {
        try {
            conn.listener.onMessage(utf8Message);
        } catch (Throwable listenerErr) {
            notifyError(conn, listenerErr);
        }
    }

    private void writeFrame(Connection conn, int opcode, byte[] payload, boolean requireOpen) throws IOException {
        synchronized (writeLock) {
            if (conn.out == null || (requireOpen && !conn.open.get())) {
                throw new IOException("WebSocket is not open");
            }
            byte[] data = payload == null ? new byte[0] : payload;
            int len = data.length;
            BufferedOutputStream out = conn.out;

            out.write(0x80 | (opcode & 0x0F));
            if (len <= 125) {
                out.write(0x80 | len);
            } else if (len <= 0xFFFF) {
                out.write(0x80 | 126);
                out.write((len >>> 8) & 0xFF);
                out.write(len & 0xFF);
            } else {
                out.write(0x80 | 127);
                long len64 = len;
                for (int shift = 56; shift >= 0; shift -= 8) {
                    out.write((int) ((len64 >>> shift) & 0xFFL));
                }
            }

            byte[] mask = new byte[4];
            rng.nextBytes(mask);
            out.write(mask);
            if (len > 0) {
                byte[] masked = new byte[len];
                for (int i = 0; i < len; i++) {
                    masked[i] = (byte) (data[i] ^ mask[i & 3]);
                }
                out.write(masked);
            }
            out.flush();
        }
    }

    private void sendCloseFrame(Connection conn, int code, String reason) throws IOException {
        byte[] reasonBytes = (reason == null || reason.isEmpty())
                ? new byte[0]
                : reason.getBytes(StandardCharsets.UTF_8);
        int maxReason = truncateUtf8Boundary(reasonBytes, 123);
        byte[] payload = new byte[2 + maxReason];
        payload[0] = (byte) ((code >>> 8) & 0xFF);
        payload[1] = (byte) (code & 0xFF);
        if (maxReason > 0) {
            System.arraycopy(reasonBytes, 0, payload, 2, maxReason);
        }
        writeFrame(conn, 0x8, payload, false);
    }

    private static int truncateUtf8Boundary(byte[] utf8, int maxBytes) {
        if (utf8.length <= maxBytes) {
            return utf8.length;
        }
        int end = maxBytes;
        while (end > 0 && (utf8[end] & 0xC0) == 0x80) {
            end--;
        }
        return end;
    }

    private void closeConnection(Connection conn, int code, String reason,
                                 boolean sendCloseIfOpen, boolean invokeOnClose) {
        boolean wasOpen;
        boolean wasOpened;
        synchronized (conn) {
            conn.closing.set(true);
            wasOpen = conn.open.getAndSet(false);
            wasOpened = conn.opened;
        }

        if (sendCloseIfOpen && wasOpen) {
            try {
                sendCloseFrame(conn, code, reason);
            } catch (Throwable ignored) {}
        }

        quietCloseSocket(conn.socket);

        synchronized (lifecycleLock) {
            if (activeConnection == conn) {
                activeConnection = null;
            }
        }

        if (invokeOnClose && wasOpened && conn.closeNotified.compareAndSet(false, true)) {
            try {
                conn.listener.onClose(code, reason == null ? "" : reason);
            } catch (Throwable ignored) {}
        }
    }

    private static void notifyError(Connection conn, Throwable err) {
        if (conn.closing.get()) {
            return;
        }
        try {
            conn.listener.onError(err);
        } catch (Throwable ignored) {}
    }

    private static void quietCloseSocket(Socket sock) {
        if (sock != null) {
            try {
                sock.close();
            } catch (Throwable ignored) {}
        }
    }

    private static byte[] readExact(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        readFully(in, buf, 0, len);
        return buf;
    }

    private static String buildPathAndQuery(URI uri) {
        String rawPath = uri.getRawPath();
        String path = (rawPath == null || rawPath.isEmpty()) ? "/" : rawPath;
        String rawQuery = uri.getRawQuery();
        if (rawQuery != null && !rawQuery.isEmpty()) {
            return path + "?" + rawQuery;
        }
        return path;
    }

    private static boolean isIpAddress(String host) {
        return host.matches("^\\d+\\.\\d+\\.\\d+\\.\\d+$") || host.contains(":");
    }

    private static String readHttpResponseHeader(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(512);
        int state = 0;
        while (buf.size() < MAX_HTTP_HEADER_BYTES) {
            int b = in.read();
            if (b < 0) {
                throw new EOFException("Unexpected EOF during WebSocket HTTP handshake");
            }
            buf.write(b);
            if ((state == 0 && b == '\r') || (state == 2 && b == '\r')) {
                state++;
            } else if ((state == 1 && b == '\n') || (state == 3 && b == '\n')) {
                state++;
            } else {
                state = (b == '\r') ? 1 : 0;
            }
            if (state == 4) {
                return new String(buf.toByteArray(), StandardCharsets.ISO_8859_1);
            }
        }
        throw new IOException("WebSocket HTTP response header exceeded " + MAX_HTTP_HEADER_BYTES + " bytes");
    }

    private static String readHttpErrorBodySnippet(Socket sock, InputStream in, String[] hdrLines) {
        try {
            int contentLen = -1;
            String lenVal = findHeaderValue(hdrLines, "Content-Length");
            if (lenVal != null) {
                try {
                    contentLen = Integer.parseInt(lenVal);
                } catch (NumberFormatException ignored) {}
            }
            int maxRead = contentLen >= 0 ? Math.min(contentLen, MAX_ERROR_BODY_BYTES) : MAX_ERROR_BODY_BYTES;
            if (maxRead <= 0) {
                return "";
            }
            sock.setSoTimeout(300);
            byte[] buf = new byte[maxRead];
            int total = 0;
            while (total < maxRead) {
                int n;
                try {
                    n = in.read(buf, total, maxRead - total);
                } catch (IOException ignored) {
                    break;
                }
                if (n <= 0) {
                    break;
                }
                total += n;
            }
            if (total <= 0) {
                return "";
            }
            return new String(buf, 0, total, StandardCharsets.UTF_8)
                    .replaceAll("\\s+", " ")
                    .trim();
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String findHeaderValue(String[] hdrLines, String targetName) {
        for (int i = 1; i < hdrLines.length; i++) {
            int col = hdrLines[i].indexOf(':');
            if (col > 0) {
                String name = hdrLines[i].substring(0, col).trim();
                if (targetName.equalsIgnoreCase(name)) {
                    return hdrLines[i].substring(col + 1).trim();
                }
            }
        }
        return null;
    }

    private static String safeMessage(Throwable err) {
        if (err == null) {
            return "";
        }
        String msg = err.getMessage();
        return (msg == null || msg.isEmpty()) ? err.getClass().getSimpleName() : msg;
    }

    private static final class Connection {
        final SocketListener listener;
        final AtomicBoolean open = new AtomicBoolean(false);
        final AtomicBoolean closing = new AtomicBoolean(false);
        final AtomicBoolean closeNotified = new AtomicBoolean(false);
        volatile boolean opened;
        volatile Socket socket;
        volatile BufferedInputStream in;
        volatile BufferedOutputStream out;
        volatile Thread readerThread;

        Connection(SocketListener listener) {
            this.listener = listener;
        }
    }
}
