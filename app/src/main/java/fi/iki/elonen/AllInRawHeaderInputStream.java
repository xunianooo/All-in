package fi.iki.elonen;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Validates HTTP/1.x request framing before headers reach the application layer, bounds header and
 * body read durations on a monotonic clock, supports headers up to {@link #MAX_HEADER} (64 KiB)
 * and {@code Transfer-Encoding: chunked} with exact keep-alive boundary tracking.
 */
public final class AllInRawHeaderInputStream extends InputStream {
    static final int MAX_HEADER = 65536;
    static final int MAX_CHUNK_LINE = 4096;
    static final int MAX_TRAILER_BYTES = 16384;
    /**
     * Absolute budget for one complete request header (aligned with magpie ReadHeaderTimeout = 30s).
     */
    static final long HEADER_DEADLINE_MILLIS = 30_000L;
    private static final ScheduledThreadPoolExecutor HEADER_DEADLINES = new ScheduledThreadPoolExecutor(1, runnable -> {
        Thread thread = new Thread(runnable, "allin-header-deadline");
        thread.setDaemon(true);
        return thread;
    });
    static {
        HEADER_DEADLINES.setRemoveOnCancelPolicy(true);
        HEADER_DEADLINES.setKeepAliveTime(30L, TimeUnit.SECONDS);
        HEADER_DEADLINES.allowCoreThreadTimeOut(true);
    }
    /** Absolute budget for uploading one request body (120s for large mobile/LAN contexts). */
    static final long BODY_DEADLINE_MILLIS = 120_000L;
    private static final ScheduledThreadPoolExecutor BODY_DEADLINES = new ScheduledThreadPoolExecutor(1, runnable -> {
        Thread thread = new Thread(runnable, "allin-body-deadline");
        thread.setDaemon(true);
        return thread;
    });
    static {
        BODY_DEADLINES.setRemoveOnCancelPolicy(true);
        BODY_DEADLINES.setKeepAliveTime(30L, TimeUnit.SECONDS);
        BODY_DEADLINES.allowCoreThreadTimeOut(true);
    }

    private static final int CHUNK_SIZE_LINE = 0;
    private static final int CHUNK_SIZE_LF = 1;
    private static final int CHUNK_DATA = 2;
    private static final int CHUNK_DATA_CR = 3;
    private static final int CHUNK_DATA_LF = 4;
    private static final int CHUNK_TRAILER_START = 5;
    private static final int CHUNK_TRAILER_LINE = 6;
    private static final int CHUNK_TRAILER_LF = 7;
    private static final int CHUNK_TRAILER_END_LF = 8;

    static final class ParsedHeader {
        final String method;
        final String target;
        final String protocolVersion;
        final Map<String, String> headers;
        final boolean expectContinue;

        ParsedHeader(String method, String target, String protocolVersion,
                     Map<String, String> headers, boolean expectContinue) {
            this.method = method;
            this.target = target;
            this.protocolVersion = protocolVersion;
            this.headers = headers;
            this.expectContinue = expectContinue;
        }
    }

    private final long bodyDeadlineMillis;
    private long armedBodyGeneration;
    private ScheduledFuture<?> bodyDeadline;
    private volatile boolean bodyDeadlineExceeded;
    private final InputStream source;
    private final OutputStream response;
    private final long headerDeadlineMillis;
    private final byte[] rawBuf = new byte[8192];
    private int rawPos;
    private int rawLimit;
    private final Object deadlineGuard = new Object();
    private long armedGeneration;
    private long generationCounter;
    private byte[] header;
    private int headerPosition;
    private ParsedHeader lastParsedHeader;
    private long bodyRemaining;
    private boolean chunkedBody;
    private int chunkState;
    private long chunkRemaining;
    private int chunkLineLen;
    private int chunkTrailerBytes;
    private final StringBuilder chunkSizeBuf = new StringBuilder();
    private final StringBuilder chunkTrailerBuf = new StringBuilder();
    private boolean pendingContinue;
    private volatile boolean closed;
    private volatile boolean headerDeadlineExceeded;

    public AllInRawHeaderInputStream(InputStream source, OutputStream response) {
        this(source, response, HEADER_DEADLINE_MILLIS);
    }

    AllInRawHeaderInputStream(InputStream source, OutputStream response, long headerDeadlineMillis) {
        this(source, response, headerDeadlineMillis, BODY_DEADLINE_MILLIS);
    }

    AllInRawHeaderInputStream(InputStream source, OutputStream response, long headerDeadlineMillis, long bodyDeadlineMillis) {
        this.source = source;
        this.response = response;
        this.headerDeadlineMillis = headerDeadlineMillis;
        this.bodyDeadlineMillis = Math.max(1L, bodyDeadlineMillis);
    }

    /**
     * Reads and validates the next HTTP request header directly, bypassing NanoHTTPD's 8 KiB
     * {@code HTTPSession.BUFSIZE} limit while leaving the stream positioned at byte 0 of the body.
     */
    ParsedHeader readParsedHeader() throws IOException {
        if (closed) {
            if (bodyDeadlineExceeded) throw bodyDeadlineFailure(null);
            return null;
        }
        if (!loadHeader()) return null;
        headerPosition = header == null ? 0 : header.length;
        return lastParsedHeader;
    }

    boolean hasUnreadBody() {
        return bodyRemaining > 0 || chunkedBody;
    }

    boolean isPendingContinue() {
        return pendingContinue;
    }

    boolean mustCloseConnection() {
        return bodyRemaining > 0 || chunkedBody || closed;
    }

    /** Returns a bounded view limited strictly to the current request body (never advances into the next header). */
    InputStream currentBodyView() {
        return new InputStream() {
            @Override public int read() throws IOException {
                if (!hasUnreadBody()) {
                    if (bodyDeadlineExceeded) throw bodyDeadlineFailure(null);
                    return -1;
                }
                return AllInRawHeaderInputStream.this.read();
            }
            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (b == null) throw new NullPointerException();
                if (off < 0 || len < 0 || off > b.length - len) throw new IndexOutOfBoundsException();
                if (len == 0) return 0;
                if (!hasUnreadBody()) {
                    if (bodyDeadlineExceeded) throw bodyDeadlineFailure(null);
                    return -1;
                }
                return AllInRawHeaderInputStream.this.read(b, off, len);
            }
            @Override public void close() throws IOException {
                // Closing body view must not prematurely destroy keep-alive transport unless caller closes stream.
            }
        };
    }

    private void sendContinueIfPending() throws IOException {
        if (!pendingContinue) return;
        pendingContinue = false;
        response.write("HTTP/1.1 100 Continue\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        response.flush();
    }

    @Override public int read() throws IOException {
        byte[] one = new byte[1];
        int count = read(one, 0, 1);
        return count < 0 ? -1 : one[0] & 255;
    }

    @Override public int read(byte[] bytes, int offset, int length) throws IOException {
        if (bytes == null) throw new NullPointerException();
        if (offset < 0 || length < 0 || offset > bytes.length - length) throw new IndexOutOfBoundsException();
        if (length == 0) return 0;
        if (closed) { if (bodyDeadlineExceeded) throw bodyDeadlineFailure(null); return -1; }
        if (header != null && headerPosition < header.length) {
            int count = Math.min(length, header.length - headerPosition);
            System.arraycopy(header, headerPosition, bytes, offset, count);
            headerPosition += count;
            return count;
        }
        if (bodyRemaining > 0) {
            if (bodyDeadlineExceeded) throw bodyDeadlineFailure(null);
            sendContinueIfPending();
            try {
                int count = readSource(bytes, offset, (int) Math.min((long) length, bodyRemaining));
                if (bodyDeadlineExceeded) throw bodyDeadlineFailure(null);
                if (count < 0) { retireBodyDeadline(); closed = true; return -1; }
                bodyRemaining -= count;
                if (bodyRemaining == 0 && !retireBodyDeadline()) throw bodyDeadlineFailure(null);
                return count;
            } catch (IOException failure) {
                if (bodyDeadlineExceeded) throw bodyDeadlineFailure(failure);
                retireBodyDeadline();
                throw failure;
            }
        }
        if (chunkedBody) {
            if (bodyDeadlineExceeded) throw bodyDeadlineFailure(null);
            sendContinueIfPending();
            return readChunkedWire(bytes, offset, length);
        }
        if (!loadHeader()) return -1;
        return read(bytes, offset, length);
    }

    private int readSourceByte() throws IOException {
        while (rawPos >= rawLimit) {
            int n = source.read(rawBuf, 0, rawBuf.length);
            if (n < 0) return -1;
            rawPos = 0;
            rawLimit = n;
        }
        return rawBuf[rawPos++] & 255;
    }

    private int readSource(byte[] dest, int offset, int length) throws IOException {
        if (rawPos < rawLimit) {
            int n = Math.min(length, rawLimit - rawPos);
            System.arraycopy(rawBuf, rawPos, dest, offset, n);
            rawPos += n;
            return n;
        }
        return source.read(dest, offset, length);
    }

    /**
     * Passes raw chunked body bytes through to the caller while tracking exact chunk boundaries so
     * the body deadline retires and keep-alive advances cleanly at the terminating {@code 0\r\n\r\n}.
     */
    private int readChunkedWire(byte[] bytes, int offset, int length) throws IOException {
        try {
            if (chunkState == CHUNK_DATA && chunkRemaining > 0) {
                int want = (int) Math.min((long) length, chunkRemaining);
                int count = readSource(bytes, offset, want);
                if (bodyDeadlineExceeded) throw bodyDeadlineFailure(null);
                if (count < 0) { retireBodyDeadline(); chunkedBody = false; closed = true; return -1; }
                chunkRemaining -= count;
                if (chunkRemaining == 0) chunkState = CHUNK_DATA_CR;
                return count;
            }
            int b = readSourceByte();
            if (bodyDeadlineExceeded) throw bodyDeadlineFailure(null);
            if (b < 0) { retireBodyDeadline(); chunkedBody = false; closed = true; return -1; }
            bytes[offset] = (byte) b;
            advanceChunkState(b);
            if (!chunkedBody && !retireBodyDeadline()) throw bodyDeadlineFailure(null);
            return 1;
        } catch (IOException failure) {
            if (bodyDeadlineExceeded) throw bodyDeadlineFailure(failure);
            retireBodyDeadline();
            chunkedBody = false;
            closed = true;
            throw failure;
        }
    }

    private void advanceChunkState(int b) throws IOException {
        switch (chunkState) {
            case CHUNK_SIZE_LINE:
                if (b == '\r') {
                    chunkState = CHUNK_SIZE_LF;
                } else {
                    if (++chunkLineLen > MAX_CHUNK_LINE) throw new IOException("Chunk size line too long");
                    if ((b < 32 && b != '\t') || b == 127) throw new IOException("Invalid chunk size line");
                    chunkSizeBuf.append((char) b);
                }
                break;
            case CHUNK_SIZE_LF:
                if (b != '\n') throw new IOException("Invalid chunk size CRLF");
                long size = parseChunkSize(chunkSizeBuf.toString());
                chunkSizeBuf.setLength(0);
                chunkLineLen = 0;
                if (size == 0L) {
                    chunkTrailerBytes = 0;
                    chunkState = CHUNK_TRAILER_START;
                } else {
                    chunkRemaining = size;
                    chunkState = CHUNK_DATA;
                }
                break;
            case CHUNK_DATA_CR:
                if (b != '\r') throw new IOException("Missing CR after chunk data");
                chunkState = CHUNK_DATA_LF;
                break;
            case CHUNK_DATA_LF:
                if (b != '\n') throw new IOException("Missing LF after chunk data");
                chunkState = CHUNK_SIZE_LINE;
                break;
            case CHUNK_TRAILER_START:
                if (++chunkTrailerBytes > MAX_TRAILER_BYTES) throw new IOException("Chunk trailers too large");
                if (b == '\r') chunkState = CHUNK_TRAILER_END_LF;
                else if (b == '\n') throw new IOException("Invalid trailer CRLF");
                else {
                    if ((b < 32 && b != '\t') || b == 127) reject(400);
                    chunkTrailerBuf.append((char) b);
                    chunkState = CHUNK_TRAILER_LINE;
                }
                break;
            case CHUNK_TRAILER_LINE:
                if (++chunkTrailerBytes > MAX_TRAILER_BYTES) throw new IOException("Chunk trailers too large");
                if (b == '\r') chunkState = CHUNK_TRAILER_LF;
                else if (b == '\n') throw new IOException("Invalid trailer CRLF");
                else {
                    if ((b < 32 && b != '\t') || b == 127) reject(400);
                    chunkTrailerBuf.append((char) b);
                }
                break;
            case CHUNK_TRAILER_LF:
                if (b != '\n') throw new IOException("Invalid trailer CRLF");
                validateTrailerLine(chunkTrailerBuf.toString());
                chunkTrailerBuf.setLength(0);
                chunkState = CHUNK_TRAILER_START;
                break;
            case CHUNK_TRAILER_END_LF:
                if (b != '\n') throw new IOException("Invalid terminating CRLF");
                chunkedBody = false;
                chunkState = CHUNK_SIZE_LINE;
                break;
            default:
                throw new IOException("Invalid chunked state");
        }
    }

    private static long parseChunkSize(String rawLine) throws IOException {
        int semi = rawLine.indexOf(';');
        String sizePart = semi < 0 ? rawLine : rawLine.substring(0, semi);
        if (semi >= 0) {
            for (int i = semi + 1; i < rawLine.length(); i++) {
                char c = rawLine.charAt(i);
                if ((c < 32 && c != '\t') || c == 127) throw new IOException("Invalid chunk size");
            }
        }
        int end = sizePart.length();
        while (end > 0 && (sizePart.charAt(end - 1) == ' ' || sizePart.charAt(end - 1) == '\t')) {
            end--;
        }
        if (end == 0 || end > 16) throw new IOException("Invalid chunk size");
        long value = 0L;
        for (int i = 0; i < end; i++) {
            int digit = hexDigit(sizePart.charAt(i));
            if (digit < 0 || value > (Long.MAX_VALUE - digit) / 16L) throw new IOException("Invalid chunk size");
            value = (value << 4) | digit;
        }
        return value;
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private void validateTrailerLine(String line) throws IOException {
        int colon = line.indexOf(':');
        if (colon <= 0) reject(400);
        for (int j = 0; j < colon; j++) {
            if (!token(line.charAt(j))) reject(400);
        }
        for (int j = colon + 1; j < line.length(); j++) {
            char ch = line.charAt(j);
            if ((ch < 32 && ch != '\t') || ch == 127) reject(400);
        }
    }

    private boolean loadHeader() throws IOException {
        long generation = armHeaderDeadline();
        ScheduledFuture<?> deadline = scheduleHeaderDeadline(generation);
        try {
            boolean complete = readHeader();
            if (!disarmHeaderDeadline(generation)) {
                throw headerDeadlineFailure(null);
            }
            if (complete && (bodyRemaining > 0 || chunkedBody)) armBodyDeadline();
            return complete;
        } catch (RejectedHeader invalid) {
            if (!disarmHeaderDeadline(generation)) throw headerDeadlineFailure(invalid);
            if (deadline != null) deadline.cancel(false);
            writeRejection(invalid.status);
            throw invalid;
        } catch (IOException | RuntimeException | Error failure) {
            disarmHeaderDeadline(generation);
            throw failure;
        } finally {
            if (deadline != null) deadline.cancel(false);
        }
    }

    private void armBodyDeadline() throws IOException {
        synchronized (deadlineGuard) {
            if (closed) throw new IOException("Connection closed");
            bodyDeadlineExceeded = false;
            final long generation = ++generationCounter;
            armedBodyGeneration = generation;
            try {
                bodyDeadline = BODY_DEADLINES.schedule(() -> bodyDeadlineExpired(generation), bodyDeadlineMillis, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException unavailable) {
                armedBodyGeneration = 0L;
                closed = true;
                throw new IOException("Request body deadline unavailable");
            }
        }
    }

    private boolean retireBodyDeadline() {
        synchronized (deadlineGuard) {
            boolean complete = !bodyDeadlineExceeded;
            armedBodyGeneration = 0L;
            if (bodyDeadline != null) { bodyDeadline.cancel(false); bodyDeadline = null; }
            return complete;
        }
    }

    void bodyDeadlineExpired(long generation) {
        synchronized (deadlineGuard) {
            if (generation != armedBodyGeneration || armedBodyGeneration == 0L) return;
            armedBodyGeneration = 0L;
            bodyDeadlineExceeded = true;
            closed = true;
        }
        try { source.close(); } catch (IOException ignored) { }
    }

    long armedBodyGeneration() { synchronized (deadlineGuard) { return armedBodyGeneration; } }
    static int pendingBodyDeadlines() { return BODY_DEADLINES.getQueue().size(); }

    private SocketTimeoutException bodyDeadlineFailure(Throwable cause) {
        SocketTimeoutException failure = new SocketTimeoutException("Request body not complete within " + bodyDeadlineMillis + " ms");
        if (cause != null) failure.initCause(cause);
        return failure;
    }

    private long armHeaderDeadline() {
        synchronized (deadlineGuard) {
            headerDeadlineExceeded = false;
            armedGeneration = ++generationCounter;
            return armedGeneration;
        }
    }

    private boolean disarmHeaderDeadline(long generation) {
        synchronized (deadlineGuard) {
            if (armedGeneration != generation) return false;
            armedGeneration = 0L;
            return true;
        }
    }

    private ScheduledFuture<?> scheduleHeaderDeadline(long generation) {
        try {
            return HEADER_DEADLINES.schedule(() -> headerDeadlineExpired(generation),
                    headerDeadlineMillis, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException unavailable) {
            return null;
        }
    }

    void headerDeadlineExpired(long generation) {
        synchronized (deadlineGuard) {
            if (armedGeneration != generation) return;
            armedGeneration = 0L;
            headerDeadlineExceeded = true;
            closed = true;
        }
        try { source.close(); } catch (IOException ignored) { }
    }

    long armedHeaderGeneration() {
        synchronized (deadlineGuard) { return armedGeneration; }
    }

    private int readHeaderByte() throws IOException {
        if (headerDeadlineExceeded) throw headerDeadlineFailure(null);
        try {
            return readSourceByte();
        } catch (IOException failure) {
            if (headerDeadlineExceeded) throw headerDeadlineFailure(failure);
            throw failure;
        }
    }

    private SocketTimeoutException headerDeadlineFailure(Throwable cause) {
        SocketTimeoutException failure =
                new SocketTimeoutException("Request header not complete within " + headerDeadlineMillis + " ms");
        if (cause != null) failure.initCause(cause);
        return failure;
    }

    private boolean readHeader() throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int state = 0;
        while (true) {
            int c = readHeaderByte();
            if (c < 0) {
                if (buffer.size() != 0) reject(400);
                closed = true;
                return false;
            }
            buffer.write(c);
            if (buffer.size() > MAX_HEADER) reject(431);
            if (state == 0) state = c == '\r' ? 1 : 0;
            else if (state == 1) state = c == '\n' ? 2 : -1;
            else if (state == 2) state = c == '\r' ? 3 : 0;
            else if (state == 3) { if (c == '\n') break; state = -1; }
            if (state == -1 || (c == '\n' && state != 2)) reject(400);
        }
        byte[] candidate = buffer.toByteArray();
        String text = new String(candidate, StandardCharsets.ISO_8859_1);
        String[] lines = text.substring(0, text.length() - 4).split("\\r\\n", -1);
        if (lines.length == 0 || !validRequestLine(lines[0])) reject(400);
        int sp1 = lines[0].indexOf(' ');
        int sp2 = lines[0].indexOf(' ', sp1 + 1);
        String method = lines[0].substring(0, sp1);
        String target = lines[0].substring(sp1 + 1, sp2);
        String version = lines[0].substring(sp2 + 1);
        boolean hasLength = false, hasTransfer = false, hasExpect = false, expectContinue = false;
        String transfer = null;
        long parsedLength = 0;
        Map<String, String> parsedHeaders = new LinkedHashMap<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon <= 0) reject(400);
            for (int j = 0; j < colon; j++) if (!token(line.charAt(j))) reject(400);
            for (int j = colon + 1; j < line.length(); j++) {
                char ch = line.charAt(j);
                if ((ch < 32 && ch != '\t') || ch == 127) reject(400);
            }
            String name = line.substring(0, colon);
            String lower = name.toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).trim();
            if ("content-length".equals(lower)) {
                if (hasLength || value.isEmpty()) reject(400);
                hasLength = true;
                for (int j = 0; j < value.length(); j++) {
                    char c = value.charAt(j);
                    if (c < '0' || c > '9' || parsedLength > (Long.MAX_VALUE - (c - '0')) / 10) reject(400);
                    parsedLength = parsedLength * 10 + c - '0';
                }
            } else if ("transfer-encoding".equals(lower)) {
                if (hasTransfer) reject(400);
                hasTransfer = true;
                transfer = value;
            } else if ("expect".equals(lower)) {
                if (hasExpect || !"100-continue".equalsIgnoreCase(value) || !"HTTP/1.1".equals(version)) reject(417);
                hasExpect = true;
                expectContinue = true;
            }
            if ("host".equals(lower) && parsedHeaders.containsKey(lower)) {
                reject(400);
            }
            if (parsedHeaders.containsKey(lower)) {
                String existing = parsedHeaders.get(lower);
                parsedHeaders.put(lower, "cookie".equals(lower) ? (existing + "; " + value) : (existing + ", " + value));
            } else {
                parsedHeaders.put(lower, value);
            }
        }
        if (hasTransfer && hasLength) reject(400);
        if (hasTransfer && !"HTTP/1.1".equals(version)) reject(400);
        if (hasTransfer && !"chunked".equalsIgnoreCase(transfer)) reject(400);
        header = candidate;
        headerPosition = 0;
        bodyRemaining = hasTransfer ? 0L : parsedLength;
        chunkedBody = hasTransfer;
        chunkState = CHUNK_SIZE_LINE;
        chunkRemaining = 0L;
        chunkLineLen = 0;
        chunkTrailerBytes = 0;
        chunkSizeBuf.setLength(0);
        chunkTrailerBuf.setLength(0);
        pendingContinue = expectContinue && (bodyRemaining > 0 || chunkedBody);
        lastParsedHeader = new ParsedHeader(method, target, version, parsedHeaders, expectContinue);
        return true;
    }

    private static boolean validRequestLine(String line) {
        int first = line.indexOf(' '), second = first < 0 ? -1 : line.indexOf(' ', first + 1);
        if (first <= 0 || second <= first + 1 || line.indexOf(' ', second + 1) >= 0) return false;
        for (int i = 0; i < first; i++) if (!token(line.charAt(i))) return false;
        for (int i = first + 1; i < second; i++) {
            char c = line.charAt(i); if (c <= 32 || c >= 127) return false;
        }
        String version = line.substring(second + 1);
        return "HTTP/1.1".equals(version) || "HTTP/1.0".equals(version);
    }

    private static boolean token(char c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'
                || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
    }

    private static final class RejectedHeader extends IOException {
        final int status;
        RejectedHeader(int status) { super("Invalid HTTP request framing"); this.status = status; }
    }

    private void reject(int status) throws RejectedHeader { throw new RejectedHeader(status); }

    private void writeRejection(int status) throws IOException {
        closed = true;
        String reason = status == 417 ? "Expectation Failed"
                : status == 431 ? "Request Header Fields Too Large"
                : status == 501 ? "Not Implemented" : "Bad Request";
        byte[] message = ("HTTP/1.1 " + status + " " + reason + "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
        response.write(message);
        response.flush();
    }

    static int pendingHeaderDeadlines() { return HEADER_DEADLINES.getQueue().size(); }

    @Override public int available() { return 0; }
    @Override public void close() throws IOException {
        synchronized (deadlineGuard) { closed = true; armedGeneration = 0L; }
        retireBodyDeadline();
        chunkedBody = false;
        source.close();
    }
}
