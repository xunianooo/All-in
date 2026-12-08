package com.gaeul.allin;

import java.io.File;
import java.io.IOException;
import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Process-local coordination identity and authoritative shared state for all gateways and
 * backup/restore operations targeting the same canonical fence directory.
 *
 * <p>Lock order invariant: {@code ENGINE_SERIAL -> provider stripe lock -> GatewayServer.this ->
 * RefreshFenceDirectoryCoordinator}. This coordinator MUST always be acquired as the innermost
 * leaf lock; code holding it may only manipulate fence memory state and fence/archive files
 * (including directory fsync) and MUST NEVER acquire outer locks or perform network I/O.
 */
final class RefreshFenceDirectoryCoordinator {
    static final int PLAN_B_UNKNOWN_PROBE_LIMIT = 1024;

    /** Isolated per-provider fence state shared across instances on the same directory. */
    static final class ProviderFenceState {
        final LinkedHashMap<String, String> own = new LinkedHashMap<String, String>();
        final LinkedHashMap<String, String> archived = new LinkedHashMap<String, String>();
        final LinkedHashMap<String, String> legacy = new LinkedHashMap<String, String>();
        final Map<String, Long> activeReservations = new HashMap<String, Long>();
        // Separate from durable fence bookkeeping: settlement may remove activeReservations
        // while the exchange or account commit is still unwinding.
        final Map<String, Long> inFlight = new HashMap<String, Long>();
        int archiveSegmentCount;
        int maxArchiveIndex;
        boolean loaded;
        boolean corrupt;
    }

    private static final Map<String, Entry> DIRECTORIES = new HashMap<String, Entry>();
    private static final ReferenceQueue<RefreshFenceDirectoryCoordinator> COLLECTED =
            new ReferenceQueue<RefreshFenceDirectoryCoordinator>();
    /** Strong pin while any physical refresh is in flight so GC cannot drop active inFlight guards. */
    private static final Set<RefreshFenceDirectoryCoordinator> ACTIVE_IN_FLIGHT =
            new HashSet<RefreshFenceDirectoryCoordinator>();

    private static final class Entry extends WeakReference<RefreshFenceDirectoryCoordinator> {
        final String key;
        Entry(String key, RefreshFenceDirectoryCoordinator value) {
            super(value, COLLECTED);
            this.key = key;
        }
    }

    final Map<String, ProviderFenceState> compartments = new LinkedHashMap<String, ProviderFenceState>();
    final LinkedHashMap<String, String> legacyUntaggedFences = new LinkedHashMap<String, String>();
    final LinkedHashMap<String, Boolean> planBUnknownProbed = new LinkedHashMap<String, Boolean>(16, 0.75f, true);
    boolean legacyRefreshFenceLoaded;
    boolean legacyRefreshFenceCorrupt;
    long refreshFenceAttemptSeq;
    private int inFlightCount;

    private RefreshFenceDirectoryCoordinator() { }

    /** Standalone unregistered coordinator used only when no fence directory is configured. */
    static RefreshFenceDirectoryCoordinator standalone() {
        return new RefreshFenceDirectoryCoordinator();
    }

    /** Callers retain the returned object for the entire lifetime of their operations. */
    static synchronized RefreshFenceDirectoryCoordinator forDirectory(File directory) throws IOException {
        if (directory == null) throw new IOException("refresh fence directory unavailable");
        Entry stale;
        while ((stale = (Entry) COLLECTED.poll()) != null) {
            if (DIRECTORIES.get(stale.key) == stale) DIRECTORIES.remove(stale.key);
        }
        String key = directory.getCanonicalPath();
        Entry entry = DIRECTORIES.get(key);
        RefreshFenceDirectoryCoordinator coordinator = entry == null ? null : entry.get();
        if (coordinator == null) {
            coordinator = new RefreshFenceDirectoryCoordinator();
            DIRECTORIES.put(key, new Entry(key, coordinator));
        }
        return coordinator;
    }

    ProviderFenceState state(String bucket) {
        ProviderFenceState state = compartments.get(bucket);
        if (state == null) {
            state = new ProviderFenceState();
            compartments.put(bucket, state);
        }
        return state;
    }

    long nextAttemptId() {
        return ++refreshFenceAttemptSeq;
    }

    synchronized void markInFlight(ProviderFenceState state, String digest, long attemptId) {
        if (state == null || digest == null) return;
        Long previous = state.inFlight.put(digest, attemptId);
        if (previous == null) {
            inFlightCount++;
            if (inFlightCount == 1) {
                synchronized (RefreshFenceDirectoryCoordinator.class) {
                    ACTIVE_IN_FLIGHT.add(this);
                }
            }
        }
    }

    synchronized void clearInFlight(String bucket, String digest, long attemptId) {
        if (bucket == null || digest == null) return;
        ProviderFenceState state = compartments.get(bucket);
        if (state == null) return;
        Long current = state.inFlight.get(digest);
        if (current != null && current.longValue() == attemptId) {
            state.inFlight.remove(digest);
            if (inFlightCount > 0) inFlightCount--;
            if (inFlightCount == 0) {
                synchronized (RefreshFenceDirectoryCoordinator.class) {
                    ACTIVE_IN_FLIGHT.remove(this);
                }
            }
        }
    }

    synchronized int inFlightCount() {
        return inFlightCount;
    }

    /**
     * Invalidate cached on-disk fence state after a backup restore mutates fence files on disk,
     * forcing every live/restarting gateway sharing this directory to reload from disk while
     * preserving active {@code inFlight} entries from any retiring gateway instance and any
     * in-memory-only SPENT(s) records (which {@code loadProviderRefreshFenceLocked} monotonically
     * merges with on-disk files).
     */
    synchronized void invalidateDiskCachePreservingInFlight() {
        legacyUntaggedFences.clear();
        legacyRefreshFenceLoaded = false;
        legacyRefreshFenceCorrupt = false;
        planBUnknownProbed.clear();
        for (ProviderFenceState state : compartments.values()) {
            LinkedHashMap<String, String> retainedSpent = new LinkedHashMap<String, String>();
            for (Map.Entry<String, String> entry : state.own.entrySet()) {
                String label = entry.getValue();
                if (label != null && label.trim().startsWith("s ")) {
                    retainedSpent.put(entry.getKey(), label);
                }
            }
            state.own.clear();
            state.own.putAll(retainedSpent);
            state.archived.clear();
            state.legacy.clear();
            state.activeReservations.clear();
            state.archiveSegmentCount = 0;
            state.maxArchiveIndex = 0;
            state.loaded = false;
            state.corrupt = false;
        }
    }

    /**
     * Returns any in-memory spent records held in this coordinator grouped by provider bucket
     * so backup restore merges them monotonically onto disk before reloading.
     */
    synchronized Map<String, Map<String, String>> memorySpentByProvider() {
        Map<String, Map<String, String>> byProvider = new LinkedHashMap<String, Map<String, String>>();
        for (Map.Entry<String, ProviderFenceState> bucketEntry : compartments.entrySet()) {
            Map<String, String> spent = null;
            for (Map.Entry<String, String> entry : bucketEntry.getValue().own.entrySet()) {
                String label = entry.getValue();
                if (label != null && label.trim().startsWith("s ")) {
                    if (spent == null) spent = new LinkedHashMap<String, String>();
                    spent.put(entry.getKey(), "spent");
                }
            }
            if (spent != null && !spent.isEmpty()) {
                byProvider.put(bucketEntry.getKey(), spent);
            }
        }
        return byProvider;
    }

    /**
     * Returns any in-memory spent records held in this coordinator (e.g. after a transient disk
     * write failure) so backup capture never misses a known-spent refresh token even if no
     * live GatewayServer instance is currently attached.
     */
    synchronized Map<String, String> memorySpentOverlay() {
        Map<String, String> overlay = new LinkedHashMap<String, String>();
        for (ProviderFenceState state : compartments.values()) {
            for (Map.Entry<String, String> entry : state.own.entrySet()) {
                String label = entry.getValue();
                if (label != null && label.trim().startsWith("s ")) {
                    overlay.put(entry.getKey(), "spent");
                }
            }
        }
        return overlay;
    }
}
