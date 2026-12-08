package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** Verifies cross-generation fence safety, in-flight isolation, and backup restore interleaving. */
public final class GatewayFenceInterleavingOfflineTest {
    private static final Class<?>[] VALUE = {String.class, String.class};
    private static final String PROVIDER = "cline";

    private static Object call(GatewayServer server, String method, Object... args) throws Exception {
        return GatewayReleaseHardeningOfflineTest.invoke(server, method, VALUE, args);
    }
    private static GatewayServer server(File config) throws Exception {
        return GatewayReleaseHardeningOfflineTest.fixture(new JSONObject("{\"providers\":[]}"), config);
    }
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
    private static boolean hit(GatewayServer server, String value) throws Exception {
        return (Boolean) call(server, "refreshFenceHit", PROVIDER, value);
    }
    private static boolean spent(GatewayServer server, String value) throws Exception {
        return (Boolean) call(server, "refreshValueRecordedAsSpent", PROVIDER, value);
    }
    private static boolean planBBlocked(GatewayServer server, String value) throws Exception {
        return (Boolean) call(server, "planBRefreshBlockedByFence", PROVIDER, value);
    }
    private static void reserve(GatewayServer server, String value) throws Exception {
        call(server, "reserveRefreshFence", PROVIDER, value);
    }
    private static Object reserveInFlight(GatewayServer server, String value) throws Exception {
        return call(server, "reserveRefreshFenceToken", PROVIDER, value);
    }
    private static void finishInFlight(GatewayServer server, Object reservation) throws Exception {
        Method m = GatewayServer.class.getDeclaredMethod("finishRefreshInFlight", reservation.getClass());
        m.setAccessible(true);
        m.invoke(server, reservation);
    }
    private static void expectRefreshBlocked(Runnable action, String message) throws Exception {
        boolean blocked = false;
        try {
            action.run();
        } catch (RuntimeException wrapped) {
            Throwable cause = wrapped.getCause();
            if (cause instanceof InvocationTargetException) cause = cause.getCause();
            if (cause instanceof GatewayServer.RefreshBlocked) blocked = true;
            else throw wrapped;
        }
        check(blocked, message);
    }
    private static void remove(File dir) throws Exception {
        File[] children = dir.listFiles();
        if (children != null) for (File child : children) {
            if (child.isDirectory()) remove(child); else Files.delete(child.toPath());
        }
        Files.delete(dir.toPath());
    }
    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("gateway-fence-interleaving-").toFile();
        try {
            // 1. Same digest across two live instances: duplicate reservation must be rejected.
            File same = new File(root, "same");
            check(same.mkdir(), "create same-digest directory");
            File config = new File(same, "config.json");
            GatewayServer old = server(config), next = server(config);
            check(!hit(old, "one") && !hit(next, "one"), "both start with empty fence");
            reserve(old, "one");
            final GatewayServer secondSame = next;
            expectRefreshBlocked(() -> {
                try { reserve(secondSame, "one"); }
                catch (Exception e) { throw new RuntimeException(e); }
            }, "second gateway must reject duplicate reservation on same digest");
            check(hit(server(config), "one"), "reservation persisted on disk");

            // 2. Different digests across two live instances: neither write may overwrite the other.
            File different = new File(root, "different");
            check(different.mkdir(), "create different-digest directory");
            config = new File(different, "config.json");
            old = server(config); next = server(config);
            check(!hit(old, "old") && !hit(next, "new"), "both start with empty fence");
            reserve(old, "old");
            reserve(next, "new");
            GatewayServer reloaded = server(config);
            check(hit(reloaded, "old") && hit(reloaded, "new"), "both digests must survive on disk");

            // 3. Late settlement from old instance after new instance reserved another digest.
            File late = new File(root, "late");
            check(late.mkdir(), "create late-settlement directory");
            config = new File(late, "config.json");
            old = server(config);
            reserve(old, "old");
            next = server(config);
            reserve(next, "new");
            call(old, "noteSpentRefreshFence", PROVIDER, "old");
            reloaded = server(config);
            check(hit(reloaded, "old") && spent(reloaded, "old") && hit(reloaded, "new"),
                    "late old settlement must preserve new digest and promote old to spent");

            // 4. Full restore interleaving: retireForRestore + mergeMonotonically + new instance + old late settlement.
            File restoreDir = new File(root, "restore-interleave");
            check(restoreDir.mkdir(), "create restore directory");
            config = new File(restoreDir, "config.json");
            GatewayServer retiring = server(config);
            Object oldInFlight = reserveInFlight(retiring, "old-in-flight");
            RefreshFenceDirectoryCoordinator coord = RefreshFenceDirectoryCoordinator.forDirectory(restoreDir);
            check(coord.inFlightCount() == 1, "inFlight active before retire");
            retiring.retireForRestore();

            String restoredSpentDigest = AccountTransferProtection.digest(PROVIDER, "restored-spent");
            String restoredUnknownDigest = AccountTransferProtection.digest(PROVIDER, "restored-unknown");
            byte[] restoreCfg = new JSONObject()
                    .put("server", new JSONObject().put("host", "127.0.0.1").put("port", 3425))
                    .put("providers", new JSONArray())
                    .toString().getBytes(StandardCharsets.UTF_8);
            byte[] restoreProt = new JSONObject()
                    .put("schemaVersion", BackupProtectionState.SCHEMA_VERSION)
                    .put("scope", BackupProtectionState.SCOPE)
                    .put("fences", new JSONObject().put(PROVIDER, new JSONObject()
                            .put(restoredSpentDigest, "spent")
                            .put(restoredUnknownDigest, "unknown")))
                    .toString().getBytes(StandardCharsets.UTF_8);
            BackupProtectionState.mergeMonotonically(restoreDir, restoreCfg, restoreProt);
            check(coord.inFlightCount() == 1, "restore must preserve retiring instance inFlight");

            GatewayServer fresh = server(config);
            check(hit(fresh, "restored-spent") && spent(fresh, "restored-spent"), "fresh gateway sees restored spent");
            check(hit(fresh, "restored-unknown") && !spent(fresh, "restored-unknown"), "fresh gateway sees restored unknown");
            check(planBBlocked(fresh, "old-in-flight"), "fresh gateway must block Plan B while retiring attempt is still in flight");
            expectRefreshBlocked(() -> {
                try { call(fresh, "beginPlanBRecoveryProbe", PROVIDER, "old-in-flight"); }
                catch (Exception e) { throw new RuntimeException(e); }
            }, "fresh gateway must not start Plan B probe while retiring attempt is in flight");

            // Retiring instance settles late: must merge spent without losing restored records and clear inFlight.
            call(retiring, "noteSpentRefreshFence", PROVIDER, "old-in-flight");
            finishInFlight(retiring, oldInFlight);
            check(coord.inFlightCount() == 0, "inFlight must drain to zero after retiring attempt finishes");

            GatewayServer afterAll = server(config);
            check(hit(afterAll, "restored-spent") && spent(afterAll, "restored-spent"), "restored spent preserved after late settlement");
            check(hit(afterAll, "restored-unknown") && !spent(afterAll, "restored-unknown"), "restored unknown preserved after late settlement");
            check(hit(afterAll, "old-in-flight") && spent(afterAll, "old-in-flight"), "old late spent persisted on disk");

            // 5. Memory-only SPENT(s) survives BackupProtectionState.mergeMonotonically (persisted & preserved).
            File memSpentDir = new File(root, "mem-spent-restore");
            check(memSpentDir.mkdir(), "create mem-spent directory");
            File memCfg = new File(memSpentDir, "config.json");
            GatewayServer memServer = server(memCfg);
            check(!hit(memServer, "mem-only-spent"), "starts clean");
            RefreshFenceDirectoryCoordinator memCoord = RefreshFenceDirectoryCoordinator.forDirectory(memSpentDir);
            String memDigest = AccountTransferProtection.digest(PROVIDER, "mem-only-spent");
            synchronized (memCoord) {
                RefreshFenceDirectoryCoordinator.ProviderFenceState st = memCoord.state(PROVIDER);
                st.loaded = true;
                st.own.put(memDigest, "s " + PROVIDER);
            }
            check(spent(memServer, "mem-only-spent"), "memory-only spent visible before restore");
            byte[] emptyProt = new JSONObject()
                    .put("schemaVersion", BackupProtectionState.SCHEMA_VERSION)
                    .put("scope", BackupProtectionState.SCOPE)
                    .put("fences", new JSONObject())
                    .toString().getBytes(StandardCharsets.UTF_8);
            BackupProtectionState.mergeMonotonically(memSpentDir, restoreCfg, emptyProt);
            GatewayServer afterMemRestore = server(memCfg);
            check(hit(afterMemRestore, "mem-only-spent") && spent(afterMemRestore, "mem-only-spent"),
                    "memory-only spent must survive restore and be persisted on disk");

            // 6. releaseUnknownRefreshFence must not disturb an active in-flight reservation.
            File relDir = new File(root, "release-in-flight");
            check(relDir.mkdir(), "create release-in-flight directory");
            File relCfg = new File(relDir, "config.json");
            GatewayServer relServer = server(relCfg);
            Object activeRel = reserveInFlight(relServer, "active-flight");
            RefreshFenceDirectoryCoordinator relCoord = RefreshFenceDirectoryCoordinator.forDirectory(relDir);
            call(relServer, "releaseUnknownRefreshFence", PROVIDER, "active-flight");
            check(relCoord.inFlightCount() == 1 && hit(relServer, "active-flight") && planBBlocked(relServer, "active-flight"),
                    "releaseUnknownRefreshFence must be a no-op while in-flight");
            finishInFlight(relServer, activeRel);
            call(relServer, "releaseUnknownRefreshFence", PROVIDER, "active-flight");
            check(!hit(relServer, "active-flight"), "releaseUnknownRefreshFence succeeds once in-flight finishes");

            // 7. Corrupt legacy fence recovery clears stale cached entries when legacy file is removed.
            File legDir = new File(root, "legacy-corrupt-clear");
            check(legDir.mkdir(), "create legacy-corrupt-clear directory");
            File legCfg = new File(legDir, "config.json");
            File legFile = new File(legDir, "refresh-uncertain.fence");
            String staleDigest = AccountTransferProtection.digest(PROVIDER, "stale-legacy");
            Files.write(legFile.toPath(), ("u " + PROVIDER + " " + staleDigest + "\n").getBytes(StandardCharsets.US_ASCII));
            GatewayServer legServer = server(legCfg);
            check(hit(legServer, "stale-legacy"), "legacy fence loaded");
            Files.write(legFile.toPath(), "corrupt-line\n".getBytes(StandardCharsets.US_ASCII));
            RefreshFenceDirectoryCoordinator.forDirectory(legDir).invalidateDiskCachePreservingInFlight();
            check(hit(legServer, "any-while-corrupt"), "corrupt legacy fence fails closed");
            Files.delete(legFile.toPath());
            check(!hit(legServer, "stale-legacy"), "deleting repaired legacy fence must clear stale cached entry");

            System.out.println("GatewayFenceInterleavingOfflineTest: all cross-instance & restore safety checks passed");
        } finally { remove(root); }
    }
}
