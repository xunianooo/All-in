package com.gaeul.allin;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.zip.GZIPInputStream;

/**
 * Bounded request-body reader supporting fixed {@code Content-Length}, {@code Transfer-Encoding: chunked},
 * and bounded {@code Content-Encoding: gzip / zstd} decompression under process memory & time budgets.
 */
final class IngressBody {
    static final int MIN_LIMIT = 65536;
    static final int DEFAULT_LIMIT = 32 * 1024 * 1024;
    static final int MAX_LIMIT = 128 * 1024 * 1024;
    static final long DEFAULT_TIMEOUT_MS = 120_000L;
    private static final int MAX_CHUNK_LINE = 4096;
    private static final int MAX_TRAILER_BYTES = 16384;
    private static final Semaphore ZSTD_CONCURRENCY = new Semaphore(4);

    enum Classification { OK, INVALID_FRAMING, UNSUPPORTED_TRANSFER_ENCODING, UNSUPPORTED_CONTENT_ENCODING,
        TOO_LARGE, INCOMPLETE, TIMEOUT, INVALID_UTF8, IO_ERROR }

    static final class Result implements AutoCloseable {
        private IngressMemoryBudget.Lease memory;
        final String text;
        final int status;
        final String message;
        final Classification classification;
        final long bytesRead;
        final boolean mustClose;
        private Result(String text, int status, String message, Classification classification, long bytesRead) {
            this.text = text; this.status = status; this.message = message;
            this.classification = classification; this.bytesRead = bytesRead; this.mustClose = status != 200;
        }
        boolean ok() { return status == 200; }
        public void close() { if (memory != null) memory.close(); }
    }

    /** Transfers a prepared body to a held-response worker without freeing a running worker's lease. */
    static final class Handoff {
        private Result result;
        private boolean started;
        Handoff(Result result) { this.result = result; }
        synchronized Result begin() {
            if (result == null) return null;
            started = true;
            return result;
        }
        synchronized void cancelPending() {
            if (!started && result != null) { result.close(); result = null; }
        }
        synchronized void finish() {
            if (result != null) { result.close(); result = null; }
        }
    }

    private IngressBody() { }

    /**
     * 单调收敛配置字节上限：
     * {@code configured <= 0} 使用默认上限 {@link #DEFAULT_LIMIT}；
     * 正值夹在 {@code [MIN_LIMIT, MAX_LIMIT]} 之间，绝不因值偏小反向跳升至默认上限。
     */
    static int effectiveLimit(long configured) {
        if (configured <= 0L) return DEFAULT_LIMIT;
        if (configured < (long) MIN_LIMIT) return MIN_LIMIT;
        return (int) Math.min(configured, (long) MAX_LIMIT);
    }

    /** 将配置上限与设备内存单请求可达上限做单调取小，保证放行上限一定过得去预算层。 */
    static int effectiveLimit(long configured, long budgetMaxBody) {
        int base = effectiveLimit(configured);
        long budgetCap = Math.max(1L, Math.min((long) MAX_LIMIT, budgetMaxBody));
        return (int) Math.min((long) base, budgetCap);
    }

    /** limit is an already selected byte limit; clamp it again to the absolute cap. */
    static Result read(InputStream in, Map<String, String> headers, String method, int limit) {
        return read(in, headers, method, limit, null);
    }
    static Result read(InputStream in, Map<String, String> headers, String method, int limit, OutboundLimiter.Cancellation cancellation) {
        return read(in, headers, method, limit, cancellation, DEFAULT_TIMEOUT_MS);
    }
    static Result read(InputStream in, Map<String, String> headers, String method, int limit, OutboundLimiter.Cancellation cancellation, long timeoutMillis) {
        return read(in, headers, method, limit, cancellation, timeoutMillis, false);
    }
    static Result read(InputStream in, Map<String, String> headers, String method, int limit,
                       OutboundLimiter.Cancellation cancellation, long timeoutMillis, boolean binary) {
        if (cancellation != null && cancellation.isCancelled())
            return fail(408, "Request body cancelled or deadline exceeded", Classification.TIMEOUT, 0);
        long budgetMax = IngressMemoryBudget.maxSingleBodyBytes();
        int bound = limit > 0
                ? (int) Math.min((long) Math.min(limit, MAX_LIMIT), Math.max(1L, budgetMax))
                : effectiveLimit(0L, budgetMax);
        String cl = null, te = null, ce = null;
        boolean hasCl = false, hasTe = false, hasCe = false;
        if (headers != null) for (Map.Entry<String, String> e : headers.entrySet()) {
            String key = e.getKey();
            if (key == null) continue;
            if (key.equalsIgnoreCase("content-length")) {
                if (hasCl) return fail(400, "Invalid request framing", Classification.INVALID_FRAMING, 0);
                hasCl = true; cl = e.getValue();
            } else if (key.equalsIgnoreCase("transfer-encoding")) {
                if (hasTe) return fail(400, "Invalid request framing", Classification.INVALID_FRAMING, 0);
                hasTe = true; te = e.getValue();
            } else if (key.equalsIgnoreCase("content-encoding")) {
                if (hasCe) return fail(415, "Unsupported content encoding", Classification.UNSUPPORTED_CONTENT_ENCODING, 0);
                hasCe = true; ce = e.getValue();
            }
        }
        if (hasCl && hasTe) return fail(400, "Invalid request framing", Classification.INVALID_FRAMING, 0);
        boolean chunked = false;
        if (hasTe) {
            if (te != null && trimOws(te).equalsIgnoreCase("chunked")) {
                chunked = true;
            } else {
                return fail(400, "Invalid or unsupported transfer encoding", Classification.INVALID_FRAMING, 0);
            }
        }
        String encoding = "identity";
        if (hasCe) {
            String normalized = ce == null ? "" : trimOws(ce).toLowerCase(Locale.ROOT);
            if ("identity".equals(normalized) || "gzip".equals(normalized) || "zstd".equals(normalized)) {
                encoding = normalized;
            } else {
                return fail(415, "Unsupported content encoding", Classification.UNSUPPORTED_CONTENT_ENCODING, 0);
            }
        }
        long length = 0;
        if (hasCl) {
            if (cl == null) return fail(400, "Invalid request framing", Classification.INVALID_FRAMING, 0);
            String value = trimOws(cl);
            if (value.isEmpty()) return fail(400, "Invalid request framing", Classification.INVALID_FRAMING, 0);
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c < '0' || c > '9' || length > (Long.MAX_VALUE - (c - '0')) / 10)
                    return fail(400, "Invalid request framing", Classification.INVALID_FRAMING, 0);
                length = length * 10 + c - '0';
            }
        }
        if (!chunked && length > bound) return fail(413, "Request body too large", Classification.TOO_LARGE, 0);
        if (!chunked && length == 0) return success("", 0);
        if (!"POST".equalsIgnoreCase(method) && !"PUT".equalsIgnoreCase(method) && !"PATCH".equalsIgnoreCase(method))
            return fail(400, "Request body not supported for method", Classification.INVALID_FRAMING, 0);
        if (in == null) return fail(400, "Incomplete request body", Classification.INCOMPLETE, 0);

        long initialAllocation = chunked
                ? IngressMemoryBudget.allocationBytes(Math.min(bound, 65536L))
                : IngressMemoryBudget.allocationBytes(length);
        if (initialAllocation > IngressMemoryBudget.MAX_BYTES)
            return fail(413, "Request body exceeds device memory budget", Classification.TOO_LARGE, 0);
        IngressMemoryBudget.Lease memory = IngressMemoryBudget.acquire(initialAllocation);
        if (memory == null) return fail(503, "Concurrent request body capacity exhausted", Classification.IO_ERROR, 0);

        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                Math.max(1L, Math.min(DEFAULT_TIMEOUT_MS, timeoutMillis)));
        long wireCount = 0;
        boolean retained = false;
        try {
            byte[] wireBytes;
            int wireLen;
            if (chunked) {
                ChunkedRead chunkedRead = readChunked(in, bound, memory, cancellation, deadline);
                if (chunkedRead.error != null) return chunkedRead.error;
                wireBytes = chunkedRead.bytes;
                wireLen = chunkedRead.length;
                wireCount = wireLen;
            } else {
                byte[] buffer = new byte[(int) length];
                while (wireCount < length) {
                    if (System.nanoTime() - deadline >= 0L)
                        return fail(408, "Request body deadline exceeded", Classification.TIMEOUT, wireCount);
                    if (cancellation != null && cancellation.isCancelled())
                        return fail(408, "Request body cancelled or deadline exceeded", Classification.TIMEOUT, wireCount);
                    int n = in.read(buffer, (int) wireCount, (int) Math.min(8192L, length - wireCount));
                    if (System.nanoTime() - deadline >= 0L)
                        return fail(408, "Request body deadline exceeded", Classification.TIMEOUT, wireCount + Math.max(0, n));
                    if (cancellation != null && cancellation.isCancelled())
                        return fail(408, "Request body cancelled or deadline exceeded", Classification.TIMEOUT, wireCount);
                    if (n < 0) return fail(400, "Incomplete request body", Classification.INCOMPLETE, wireCount);
                    if (n == 0) return fail(400, "Unable to read request body", Classification.IO_ERROR, wireCount);
                    wireCount += n;
                }
                wireBytes = buffer;
                wireLen = buffer.length;
            }

            byte[] decodedBytes = wireBytes;
            int decodedLen = wireLen;
            if ("gzip".equals(encoding)) {
                DecompressResult decomp = decompressGzip(wireBytes, wireLen, bound, memory, cancellation, deadline);
                if (decomp.error != null) return decomp.error;
                decodedBytes = decomp.bytes;
                decodedLen = decomp.length;
                wireBytes = null;
            } else if ("zstd".equals(encoding)) {
                DecompressResult decomp = decompressZstd(wireBytes, wireLen, bound, memory, cancellation, deadline);
                if (decomp.error != null) return decomp.error;
                decodedBytes = decomp.bytes;
                decodedLen = decomp.length;
                wireBytes = null;
            }

            if (decodedLen == 0) {
                return success("", wireCount);
            }
            long liveDecodedBytes = Math.max((long) decodedLen, (long) decodedBytes.length);
            long liveAllocation = IngressMemoryBudget.allocationBytes(liveDecodedBytes);
            long finalAllocation = IngressMemoryBudget.allocationBytes(decodedLen);
            if (finalAllocation > IngressMemoryBudget.MAX_BYTES)
                return fail(413, "Request body exceeds device memory budget", Classification.TOO_LARGE, decodedLen);
            long targetLive = Math.min(IngressMemoryBudget.MAX_BYTES, Math.max(finalAllocation, liveAllocation));
            if (!memory.expandTo(targetLive))
                return fail(503, "Concurrent request body capacity exhausted", Classification.IO_ERROR, decodedLen);

            try {
                String text = binary
                        ? new String(decodedBytes, 0, decodedLen, StandardCharsets.ISO_8859_1)
                        : StandardCharsets.UTF_8.newDecoder()
                                .onMalformedInput(CodingErrorAction.REPORT)
                                .onUnmappableCharacter(CodingErrorAction.REPORT)
                                .decode(ByteBuffer.wrap(decodedBytes, 0, decodedLen)).toString();
                // 峰值解码窗口已覆盖存活数组容量，解码完成并释放字节数组引用后再回落有效长度租约
                wireBytes = null;
                decodedBytes = null;
                memory.shrinkTo(finalAllocation);
                Result result = success(text, decodedLen);
                result.memory = memory;
                retained = true;
                return result;
            } catch (CharacterCodingException e) {
                return fail(400, "Invalid UTF-8 request body", Classification.INVALID_UTF8, decodedLen);
            }
        } catch (SocketTimeoutException e) {
            return fail(408, "Request body read timed out", Classification.TIMEOUT, wireCount);
        } catch (IOException e) {
            if (cancellation != null && cancellation.isCancelled())
                return fail(408, "Request body cancelled or deadline exceeded", Classification.TIMEOUT, wireCount);
            return fail(400, "Unable to read request body", Classification.IO_ERROR, wireCount);
        } finally {
            memory.readComplete();
            if (!retained) memory.close();
        }
    }

    private static final class ExposedByteArrayOutputStream extends ByteArrayOutputStream {
        private final int maxCap;
        ExposedByteArrayOutputStream(int size, int maxCap) {
            super(Math.max(0, Math.min(size, Math.max(0, maxCap))));
            this.maxCap = Math.max(0, maxCap);
        }
        byte[] buffer() { return buf; }
        int capacity() { return buf.length; }
        long projectedCapacity(long nextSize) {
            if (nextSize <= buf.length) return buf.length;
            long doubled = (long) buf.length << 1;
            long target = Math.max(nextSize, doubled);
            return maxCap > 0 ? Math.min((long) maxCap, target) : target;
        }
        @Override public synchronized void write(byte[] b, int off, int len) {
            if (b != null && off >= 0 && len > 0 && off <= b.length - len && (long) count + len > buf.length) {
                int target = (int) projectedCapacity((long) count + len);
                if (target > buf.length) {
                    buf = java.util.Arrays.copyOf(buf, target);
                }
            }
            super.write(b, off, len);
        }
    }

    private static final class ChunkedRead {
        final byte[] bytes;
        final int length;
        final Result error;
        ChunkedRead(byte[] bytes, int length, Result error) { this.bytes = bytes; this.length = length; this.error = error; }
    }

    private static final class DecompressResult {
        final byte[] bytes;
        final int length;
        final Result error;
        DecompressResult(byte[] bytes, int length, Result error) { this.bytes = bytes; this.length = length; this.error = error; }
    }

    private static ChunkedRead readChunked(InputStream in, int bound, IngressMemoryBudget.Lease memory,
                                           OutboundLimiter.Cancellation cancellation, long deadline) throws IOException {
        int maxCap = (int) Math.min((long) bound, IngressMemoryBudget.maxSingleBodyBytes());
        ExposedByteArrayOutputStream out = new ExposedByteArrayOutputStream(Math.min(maxCap, 8192), maxCap);
        byte[] scratch = new byte[8192];
        while (true) {
            String sizeLine = readCrLfLine(in, MAX_CHUNK_LINE, cancellation, deadline);
            if (sizeLine == null) {
                return new ChunkedRead(null, 0, fail(400, "Incomplete chunked request body", Classification.INCOMPLETE, out.size()));
            }
            long chunkSize = parseChunkSizeLine(sizeLine);
            if (chunkSize < 0L) {
                return new ChunkedRead(null, 0, fail(400, "Invalid chunked request framing", Classification.INVALID_FRAMING, out.size()));
            }
            if (chunkSize == 0L) {
                int trailerBytes = 0;
                while (true) {
                    String trailer = readCrLfLine(in, MAX_TRAILER_BYTES - trailerBytes, cancellation, deadline);
                    if (trailer == null) {
                        return new ChunkedRead(null, 0, fail(400, "Incomplete chunked trailers", Classification.INCOMPLETE, out.size()));
                    }
                    if (trailer.isEmpty()) break;
                    trailerBytes += trailer.length() + 2;
                    if (trailerBytes > MAX_TRAILER_BYTES) {
                        return new ChunkedRead(null, 0, fail(400, "Chunked trailers too large", Classification.INVALID_FRAMING, out.size()));
                    }
                    if (!isValidTrailerLine(trailer)) {
                        return new ChunkedRead(null, 0, fail(400, "Invalid chunked trailer", Classification.INVALID_FRAMING, out.size()));
                    }
                }
                return new ChunkedRead(out.buffer(), out.size(), null);
            }
            if (chunkSize > (long) bound - out.size()) {
                return new ChunkedRead(null, 0, fail(413, "Request body too large", Classification.TOO_LARGE, out.size()));
            }
            long nextSize = out.size() + chunkSize;
            long nextCap = out.projectedCapacity(nextSize);
            long needed = IngressMemoryBudget.allocationBytes(nextCap);
            if (needed > IngressMemoryBudget.MAX_BYTES) {
                return new ChunkedRead(null, 0, fail(413, "Request body exceeds device memory budget", Classification.TOO_LARGE, out.size()));
            }
            if (!memory.expandTo(needed)) {
                return new ChunkedRead(null, 0, fail(503, "Concurrent request body capacity exhausted", Classification.IO_ERROR, out.size()));
            }
            long remaining = chunkSize;
            while (remaining > 0) {
                checkDeadline(cancellation, deadline);
                int n = in.read(scratch, 0, (int) Math.min(scratch.length, remaining));
                checkDeadline(cancellation, deadline);
                if (n < 0) {
                    return new ChunkedRead(null, 0, fail(400, "Incomplete chunked request body", Classification.INCOMPLETE, out.size()));
                }
                if (n == 0) {
                    return new ChunkedRead(null, 0, fail(400, "Unable to read request body", Classification.IO_ERROR, out.size()));
                }
                out.write(scratch, 0, n);
                remaining -= n;
            }
            String afterChunk = readCrLfLine(in, 2, cancellation, deadline);
            if (afterChunk == null || !afterChunk.isEmpty()) {
                return new ChunkedRead(null, 0, fail(400, "Invalid chunked terminator", Classification.INVALID_FRAMING, out.size()));
            }
        }
    }

    private static long parseChunkSizeLine(String sizeLine) {
        int semi = sizeLine.indexOf(';');
        String sizePart = semi < 0 ? sizeLine : sizeLine.substring(0, semi);
        if (semi >= 0) {
            for (int i = semi + 1; i < sizeLine.length(); i++) {
                char c = sizeLine.charAt(i);
                if ((c < 32 && c != '\t') || c == 127) return -1L;
            }
        }
        int end = sizePart.length();
        while (end > 0 && (sizePart.charAt(end - 1) == ' ' || sizePart.charAt(end - 1) == '\t')) {
            end--;
        }
        if (end == 0 || end > 16) return -1L;
        long value = 0L;
        for (int i = 0; i < end; i++) {
            int d = hexDigit(sizePart.charAt(i));
            if (d < 0 || value > (Long.MAX_VALUE - d) / 16L) return -1L;
            value = (value << 4) | d;
        }
        return value;
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static boolean isValidTrailerLine(String line) {
        int colon = line.indexOf(':');
        if (colon <= 0) return false;
        for (int i = 0; i < colon; i++) {
            char c = line.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z'
                    || "!#$%&'*+-.^_`|~".indexOf(c) >= 0)) {
                return false;
            }
        }
        for (int i = colon + 1; i < line.length(); i++) {
            char c = line.charAt(i);
            if ((c < 32 && c != '\t') || c == 127) return false;
        }
        return true;
    }

    private static String readCrLfLine(InputStream in, int maxLen,
                                       OutboundLimiter.Cancellation cancellation, long deadline) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int prev = -1;
        while (true) {
            checkDeadline(cancellation, deadline);
            int b = in.read();
            checkDeadline(cancellation, deadline);
            if (b < 0) return null;
            if (b == '\n') {
                if (prev != '\r') throw new IOException("Invalid CRLF");
                byte[] arr = buf.toByteArray();
                return new String(arr, 0, arr.length - 1, StandardCharsets.ISO_8859_1);
            }
            if (prev == '\r' || buf.size() > maxLen) throw new IOException("Invalid or oversized chunk line");
            buf.write(b);
            prev = b;
        }
    }

    private static void checkDeadline(OutboundLimiter.Cancellation cancellation, long deadline) throws IOException {
        if (System.nanoTime() - deadline >= 0L) throw new SocketTimeoutException("Request body deadline exceeded");
        if (cancellation != null && cancellation.isCancelled()) throw new SocketTimeoutException("Request body cancelled");
    }

    private static DecompressResult decompressStream(InputStream decompIn, int compressedLen, int liveCompressedBytes, int bound,
                                                     IngressMemoryBudget.Lease memory,
                                                     OutboundLimiter.Cancellation cancellation, long deadline) throws IOException {
        long liveWire = Math.max((long) compressedLen, (long) liveCompressedBytes);
        long maxAllowed = Math.min((long) bound, IngressMemoryBudget.maxSingleBodyBytes());
        int maxCap = (int) Math.max(0L, Math.min((long) Integer.MAX_VALUE, maxAllowed));
        int initialCap = Math.min(maxCap, Math.max(8192, (int) Math.min(Integer.MAX_VALUE, (long) compressedLen * 2L)));
        long initialNeeded = liveWire + IngressMemoryBudget.allocationBytes(initialCap);
        if (initialNeeded > IngressMemoryBudget.MAX_BYTES) {
            initialCap = Math.min(maxCap, 8192);
            initialNeeded = liveWire + IngressMemoryBudget.allocationBytes(initialCap);
        }
        if (initialNeeded > IngressMemoryBudget.MAX_BYTES) {
            return new DecompressResult(null, 0, fail(413, "Request body exceeds device memory budget", Classification.TOO_LARGE, 0));
        }
        if (!memory.expandTo(initialNeeded)) {
            return new DecompressResult(null, 0, fail(503, "Concurrent request body capacity exhausted", Classification.IO_ERROR, 0));
        }
        try (ExposedByteArrayOutputStream out = new ExposedByteArrayOutputStream(initialCap, maxCap)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = decompIn.read(buf)) != -1) {
                checkDeadline(cancellation, deadline);
                if (out.size() + (long) n > bound) {
                    return new DecompressResult(null, 0, fail(413, "Decompressed request body too large", Classification.TOO_LARGE, out.size()));
                }
                if (out.size() + (long) n > maxAllowed) {
                    return new DecompressResult(null, 0, fail(413, "Request body exceeds device memory budget", Classification.TOO_LARGE, out.size()));
                }
                long nextCap = out.projectedCapacity(out.size() + (long) n);
                long needed = liveWire + IngressMemoryBudget.allocationBytes(nextCap);
                if (needed > IngressMemoryBudget.MAX_BYTES) {
                    return new DecompressResult(null, 0, fail(413, "Request body exceeds device memory budget", Classification.TOO_LARGE, out.size()));
                }
                if (!memory.expandTo(needed)) {
                    return new DecompressResult(null, 0, fail(503, "Concurrent request body capacity exhausted", Classification.IO_ERROR, out.size()));
                }
                out.write(buf, 0, n);
            }
            return new DecompressResult(out.buffer(), out.size(), null);
        }
    }

    private static DecompressResult decompressGzip(byte[] compressed, int compressedLen, int bound,
                                                   IngressMemoryBudget.Lease memory,
                                                   OutboundLimiter.Cancellation cancellation, long deadline) {
        if (compressedLen == 0) return new DecompressResult(new byte[0], 0, null);
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(compressed, 0, compressedLen))) {
            return decompressStream(gis, compressedLen, compressed.length, bound, memory, cancellation, deadline);
        } catch (SocketTimeoutException timeout) {
            return new DecompressResult(null, 0, fail(408, "Request body deadline exceeded", Classification.TIMEOUT, compressedLen));
        } catch (IOException bad) {
            return new DecompressResult(null, 0, fail(400, "Invalid gzip request body", Classification.INVALID_FRAMING, compressedLen));
        }
    }

    /** RFC 8878 §3.1.1.1.2 recommended decoder windowLog cap (2^23 = 8 MiB native ring buffer). */
    static final int ZSTD_MAX_WINDOW_LOG = 23;

    private static DecompressResult decompressZstd(byte[] compressed, int compressedLen, int bound,
                                                   IngressMemoryBudget.Lease memory,
                                                   OutboundLimiter.Cancellation cancellation, long deadline) {
        if (compressedLen == 0) return new DecompressResult(new byte[0], 0, null);
        if (!ZSTD_CONCURRENCY.tryAcquire()) {
            return new DecompressResult(null, 0, fail(503, "Concurrent zstd decompression capacity exhausted", Classification.IO_ERROR, 0));
        }
        try (com.github.luben.zstd.ZstdInputStream zis = new com.github.luben.zstd.ZstdInputStream(new ByteArrayInputStream(compressed, 0, compressedLen))) {
            zis.setLongMax(ZSTD_MAX_WINDOW_LOG);
            return decompressStream(zis, compressedLen, compressed.length, bound, memory, cancellation, deadline);
        } catch (SocketTimeoutException timeout) {
            return new DecompressResult(null, 0, fail(408, "Request body deadline exceeded", Classification.TIMEOUT, compressedLen));
        } catch (IOException | RuntimeException bad) {
            return new DecompressResult(null, 0, fail(400, "Invalid zstd request body", Classification.INVALID_FRAMING, compressedLen));
        } catch (LinkageError unavailable) {
            return new DecompressResult(null, 0, fail(415, "Unsupported content encoding", Classification.UNSUPPORTED_CONTENT_ENCODING, compressedLen));
        } finally {
            ZSTD_CONCURRENCY.release();
        }
    }

    private static String trimOws(String s) {
        int a = 0, b = s.length();
        while (a < b && (s.charAt(a) == ' ' || s.charAt(a) == '\t')) a++;
        while (b > a && (s.charAt(b - 1) == ' ' || s.charAt(b - 1) == '\t')) b--;
        return s.substring(a, b);
    }
    private static Result success(String text, long count) { return new Result(text, 200, "", Classification.OK, count); }
    private static Result fail(int status, String message, Classification c, long count) { return new Result("", status, message, c, count); }
}
