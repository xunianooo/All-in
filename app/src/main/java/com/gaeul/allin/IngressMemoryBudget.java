package com.gaeul.allin;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

/** Process-wide ingress allocation budget. Acquisition happens before body buffers. */
final class IngressMemoryBudget {
    static final int ALLOCATION_MULTIPLIER = 3;
    static final int MAX_CONCURRENT_READERS = 8;
    static final long MAX_BYTES = Math.max(32L * 1024 * 1024,
            Math.min(128L * 1024 * 1024, (Runtime.getRuntime().maxMemory() / 100L) * 35L));

    // Exact input buffer + decoded String headroom without overly conservative 6x blocking.
    static long allocationBytes(long bodyBytes) {
        if (bodyBytes <= 0L) return 8192L;
        if (bodyBytes > (Long.MAX_VALUE - 8192L) / ALLOCATION_MULTIPLIER) return Long.MAX_VALUE;
        return bodyBytes * (long) ALLOCATION_MULTIPLIER + 8192L;
    }

    static long maxSingleBodyBytes() {
        return Math.max(0L, (MAX_BYTES - 8192L) / ALLOCATION_MULTIPLIER);
    }

    private static final Semaphore READERS = new Semaphore(MAX_CONCURRENT_READERS);
    private static final AtomicLong USED = new AtomicLong();

    private IngressMemoryBudget() {}

    static Lease acquire(long bytes) {
        if (bytes <= 0 || bytes > MAX_BYTES || !READERS.tryAcquire()) return null;
        while (true) {
            long old = USED.get();
            if (bytes > MAX_BYTES - old) { READERS.release(); return null; }
            if (USED.compareAndSet(old, old + bytes)) return new Lease(bytes);
        }
    }

    static long usedBytes() { return USED.get(); }

    static final class Lease implements AutoCloseable {
        private long bytes;
        private final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        private final java.util.concurrent.atomic.AtomicBoolean reading = new java.util.concurrent.atomic.AtomicBoolean(true);

        Lease(long bytes) { this.bytes = bytes; }

        synchronized boolean expandTo(long targetBytes) {
            if (closed.get() || targetBytes <= bytes) return !closed.get();
            long delta = targetBytes - bytes;
            if (targetBytes > MAX_BYTES) return false;
            while (true) {
                long old = USED.get();
                if (delta > MAX_BYTES - old) return false;
                if (USED.compareAndSet(old, old + delta)) {
                    bytes = targetBytes;
                    return true;
                }
            }
        }

        synchronized void shrinkTo(long targetBytes) {
            if (closed.get() || targetBytes < 0L || targetBytes >= bytes) return;
            long delta = bytes - targetBytes;
            while (true) {
                long old = USED.get();
                long next = Math.max(0L, old - delta);
                if (USED.compareAndSet(old, next)) {
                    bytes = targetBytes;
                    return;
                }
            }
        }

        void readComplete() { if (reading.compareAndSet(true, false)) READERS.release(); }

        public void close() {
            readComplete();
            long toRelease;
            synchronized (this) {
                if (!closed.compareAndSet(false, true)) return;
                toRelease = bytes;
                bytes = 0L;
            }
            if (toRelease > 0L) USED.addAndGet(-toRelease);
        }
    }
}
