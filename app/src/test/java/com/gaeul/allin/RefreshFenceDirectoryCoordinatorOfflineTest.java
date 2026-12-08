package com.gaeul.allin;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class RefreshFenceDirectoryCoordinatorOfflineTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("fence-coordinator-").toFile();
        try {
            File first = new File(root, "first");
            File second = new File(root, "second");
            check(first.mkdir() && second.mkdir(), "create directories");
            RefreshFenceDirectoryCoordinator a = RefreshFenceDirectoryCoordinator.forDirectory(first);
            check(a == RefreshFenceDirectoryCoordinator.forDirectory(new File(first, ".")), "canonical aliases share identity");
            check(a != RefreshFenceDirectoryCoordinator.forDirectory(second), "different directories are isolated");
            try {
                RefreshFenceDirectoryCoordinator.forDirectory(null);
                throw new AssertionError("null directory accepted");
            } catch (IOException expected) { }

            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(16);
            AtomicReference<Throwable> failure = new AtomicReference<Throwable>();
            for (int i = 0; i < 16; i++) {
                new Thread(() -> {
                    try {
                        start.await();
                        for (int j = 0; j < 100; j++) {
                            if (RefreshFenceDirectoryCoordinator.forDirectory(first) != a)
                                throw new AssertionError("concurrent identity split");
                        }
                    } catch (Throwable t) { failure.compareAndSet(null, t); }
                    finally { done.countDown(); }
                }).start();
            }
            start.countDown();
            check(done.await(10, TimeUnit.SECONDS), "concurrent lookup timed out");
            if (failure.get() != null) throw new AssertionError(failure.get());

            // Verify active inFlight pins the coordinator strongly while clearing it drains to 0.
            File pinnedDir = new File(root, "pinned");
            check(pinnedDir.mkdir(), "create pinned dir");
            RefreshFenceDirectoryCoordinator pinned = RefreshFenceDirectoryCoordinator.forDirectory(pinnedDir);
            int pinnedIdentity = System.identityHashCode(pinned);
            synchronized (pinned) {
                RefreshFenceDirectoryCoordinator.ProviderFenceState st = pinned.state("cline");
                long id = pinned.nextAttemptId();
                pinned.markInFlight(st, "a".repeat(64), id);
                check(pinned.inFlightCount() == 1, "inFlight count incremented");
                pinned = null;
                System.gc();
                RefreshFenceDirectoryCoordinator lookedUp = RefreshFenceDirectoryCoordinator.forDirectory(pinnedDir);
                check(System.identityHashCode(lookedUp) == pinnedIdentity && lookedUp.inFlightCount() == 1,
                        "active inFlight must strongly pin directory coordinator");
                lookedUp.clearInFlight("cline", "a".repeat(64), id);
                check(lookedUp.inFlightCount() == 0, "clearing inFlight drains count to zero");
            }

            System.out.println("RefreshFenceDirectoryCoordinatorOfflineTest passed");
            Files.delete(pinnedDir.toPath());
            Files.delete(first.toPath());
            Files.delete(second.toPath());
        } finally { Files.delete(root.toPath()); }
    }
}
