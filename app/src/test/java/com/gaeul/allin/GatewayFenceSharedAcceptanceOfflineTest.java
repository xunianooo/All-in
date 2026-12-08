package com.gaeul.allin;

import com.gaeul.allin.json.JSONObject;
import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;

/** Acceptance checks for two live gateways sharing one on-disk fence directory. */
public final class GatewayFenceSharedAcceptanceOfflineTest {
    private static final String PROVIDER = "cline";
    private static final Class<?>[] VALUE = {String.class, String.class};

    private static GatewayServer server(File config) throws Exception {
        return GatewayReleaseHardeningOfflineTest.fixture(new JSONObject("{\"providers\":[]}"), config);
    }
    private static Object call(GatewayServer server, String method, String value) throws Exception {
        return GatewayReleaseHardeningOfflineTest.invoke(server, method, VALUE, PROVIDER, value);
    }
    private static boolean hit(GatewayServer server, String value) throws Exception {
        return (Boolean) call(server, "refreshFenceHit", value);
    }
    private static void reserve(GatewayServer server, String value) throws Exception {
        call(server, "reserveRefreshFence", value);
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private static void remove(File dir) throws Exception {
        File[] children = dir.listFiles();
        if (children != null) for (File child : children) {
            if (child.isDirectory()) remove(child); else Files.delete(child.toPath());
        }
        Files.delete(dir.toPath());
    }
    public static void main(String[] args) throws Exception {
        File root = Files.createTempDirectory("gateway-shared-acceptance-").toFile();
        try {
            File same = new File(root, "same");
            check(same.mkdir(), "create directory");
            File config = new File(same, "config.json");
            GatewayServer first = server(config), second = server(config);
            check(!hit(first, "one") && !hit(second, "one"), "initial fence empty");
            reserve(first, "one");
            boolean blocked = false;
            try { reserve(second, "one"); }
            catch (InvocationTargetException failure) {
                if (!(failure.getCause() instanceof GatewayServer.RefreshBlocked)) throw failure;
                blocked = true;
            } catch (GatewayServer.RefreshBlocked expected) { blocked = true; }
            check(blocked, "second gateway must not reserve the same value");

            File different = new File(root, "different");
            check(different.mkdir(), "create directory");
            config = new File(different, "config.json");
            first = server(config); second = server(config);
            check(!hit(first, "old") && !hit(second, "new"), "initial fence empty");
            reserve(first, "old");
            reserve(second, "new");
            call(first, "noteSpentRefreshFence", "old");
            GatewayServer reloaded = server(config);
            check(hit(reloaded, "old") && hit(reloaded, "new"),
                    "late settlement must preserve both durable reservations");
            System.out.println("GatewayFenceSharedAcceptanceOfflineTest: passed");
        } finally { remove(root); }
    }
}
