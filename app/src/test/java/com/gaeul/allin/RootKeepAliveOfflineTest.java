package com.gaeul.allin;

import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import fi.iki.elonen.NanoHTTPD;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * Root 三档完全保活离线与接口边界回归测试：
 * 1) 严格输入白名单（拒绝所有 shell 注入字符、路径穿越、非法 UID）；
 * 2) 档位 A（系统白名单命令）、档位 B（cgroup 逃逸 + cgroup v2/v1 + SIGSTOP + 期望态守卫 + 原子状态文件 + 零 WakeLock）、
 *    档位 C（Magisk/KSU/APatch 开机模块）生成契约；
 * 3) 状态文件解析（在线、超时过期、用户主动停服、包名不匹配、坏 JSON）；
 * 4) /api/keepalive/root HTTP 边界（非回环 403、错方法 405、回环 GET 200 + no-store、未知动作拦截）。
 */
public final class RootKeepAliveOfflineTest {
    static int checks = 0;

    static void check(boolean ok, String why) {
        checks++;
        if (!ok) throw new AssertionError(why);
    }

    static void expectThrows(Runnable r, String why) {
        try {
            r.run();
            throw new AssertionError("expected exception: " + why);
        } catch (IllegalArgumentException expected) {
            checks++;
        }
    }

    public static void main(String[] args) throws Exception {
        // 1. 严格参数白名单防注入
        check("com.gaeul.allin".equals(RootKeepAlive.validatePackageName("com.gaeul.allin")), "valid pkg");
        for (String badPkg : new String[]{"", "allin", "com.gaeul.allin;rm -rf /", "com.gaeul.$(id)", "com.gaeul.allin\nid", "../bad"}) {
            expectThrows(() -> RootKeepAlive.validatePackageName(badPkg), "bad pkg " + badPkg);
        }
        check("/data/user/0/com.gaeul.allin/files".equals(
                RootKeepAlive.validateFilesDirPath("/data/user/0/com.gaeul.allin/files/")), "valid filesDir trimmed");
        for (String badDir : new String[]{"", "relative/path", "/data/../etc", "/data/user/0/a;id", "/data/user/0/a'b", "/data/user/0/a b"}) {
            expectThrows(() -> RootKeepAlive.validateFilesDirPath(badDir), "bad dir " + badDir);
        }
        expectThrows(() -> RootKeepAlive.validateUid(0), "root uid rejected as app uid");
        expectThrows(() -> RootKeepAlive.validateUid(-1), "negative uid rejected");
        check(RootKeepAlive.validateUid(10181) == 10181, "valid app uid");

        // 2. Root 管理器识别
        check("magisk".equals(RootKeepAlive.detectRootManager("27.0:MAGISKSU")), "detect magisk");
        check("kernelsu".equals(RootKeepAlive.detectRootManager("11872:KernelSU")), "detect kernelsu");
        check("apatch".equals(RootKeepAlive.detectRootManager("10763:APatch")), "detect apatch");
        check("generic".equals(RootKeepAlive.detectRootManager("SuperSU 2.82")), "detect generic");
        check("unknown".equals(RootKeepAlive.detectRootManager("")), "detect unknown");

        // 3. 档位 A：系统白名单命令契约
        List<String> wl = RootKeepAlive.buildWhitelistCommands("com.gaeul.allin");
        String wlScript = RootKeepAlive.buildWhitelistShellScript("com.gaeul.allin");
        check(wl.contains("dumpsys deviceidle whitelist +com.gaeul.allin"), "deviceidle whitelist");
        check(wl.contains("cmd appops set com.gaeul.allin RUN_IN_BACKGROUND allow"), "RUN_IN_BACKGROUND");
        check(wl.contains("cmd appops set com.gaeul.allin RUN_ANY_IN_BACKGROUND allow"), "RUN_ANY_IN_BACKGROUND");
        check(wl.contains("cmd appops set com.gaeul.allin START_FOREGROUND allow"), "START_FOREGROUND");
        check(wl.contains("cmd appops set com.gaeul.allin WAKE_LOCK allow"), "WAKE_LOCK");
        check(wl.contains("cmd appops set com.gaeul.allin SCHEDULE_EXACT_ALARM allow"), "SCHEDULE_EXACT_ALARM");
        check(wl.contains("am set-standby-bucket com.gaeul.allin active"), "standby bucket active");
        check(wlScript.contains("WHITELIST_OK="), "whitelist reports summary");

        // 4. 档位 B：守护脚本覆盖全部 6 大防坑特性
        String script = RootKeepAlive.buildWatchdogScript("com.gaeul.allin", 10181, "/data/user/0/com.gaeul.allin/files");
        check(script.contains("/sys/fs/cgroup/cgroup.procs"), "watchdog escapes app cgroup");
        check(script.contains("printf '%s000\\n' \"$S\"") && !script.contains("$((S * 1000))"),
                "watchdog generates decimal milliseconds without overflowing Android mksh");
        check(script.contains("''|0*|*[!0-9]*) printf '0\\n'")
                && script.contains("NOW_MS=$(now_ms)") && script.contains("LAST_UNFREEZE_MS=$(now_ms)")
                && script.contains("LAST_REVIVE_MS=$(now_ms)"),
                "heartbeat, thaw and revive use the same JSON-safe timestamp conversion");
        check(script.contains("kill -CONT"), "watchdog counters SIGSTOP freeze");
        check(script.contains("cgroup.freeze"), "watchdog counters cgroup v2 freeze");
        check(script.contains("/dev/freezer/thawed/cgroup.procs"), "watchdog counters cgroup v1 freezer");
        check(script.contains("root_keepalive.desired") && script.contains("stopped_by_user"), "watchdog respects user desired state");
        check(script.contains("pm path \"$PKG\""), "watchdog exits if package uninstalled");
        check(script.contains("am start-foreground-service -n \"$PKG/.GatewayService\""), "watchdog revives gateway service");
        check(script.contains("chown -h \"$APP_UID:$APP_UID\"") && script.contains("[ ! -L \"$TMP\" ]")
                && script.contains(RootKeepAlive.ROOT_PID_FILE) && script.contains("revive_failed")
                && script.contains("chmod 0600") && script.contains("mv -f \"$TMP\" \"$STATE_FILE\""),
                "watchdog writes atomic owner-readable state file with symlink protection, root pid dir & revive_failed guard");
        check(script.contains("/proc/uptime") && script.contains("NEXT_REVIVE_AT=$((UP_S + REVIVE_DELAY))")
                && script.contains("REVIVE_DELAY=$((REVIVE_DELAY * 2))")
                && script.contains("[ \"$REVIVE_DELAY\" -le 120 ] || REVIVE_DELAY=120")
                && script.contains("$((UP_S - STABLE_AT)) -ge 30"), "restart backoff is monotonic, bounded and resets after stable process");
        check(!script.contains("/sys/power/wake_lock"), "watchdog holds zero kernel wakelocks");

        String launch = RootKeepAlive.buildWatchdogLaunchScript("/data/user/0/com.gaeul.allin/files", script);
        String stop = RootKeepAlive.buildWatchdogStopScript("/data/user/0/com.gaeul.allin/files", 10181);
        check(script.contains("flock -n 9") && script.indexOf("flock -n 9") < script.indexOf("echo \"$SELF_PID\" > \"$PID_FILE\""),
                "acquire single-instance lock before publishing PID or heartbeat");
        check(script.contains("proc_uid_is \"$1\" \"$APP_UID\"")
                && script.contains("read -r -d '' -n 256 app_name")
                && script.contains("find_pkg_pid \"$STABLE_PID\"")
                && !script.contains("$(tr "), "verify exact app argv and UID without spawning tr");
        check(launch.contains("stop_watchdogs || exit 16") && stop.contains("stop_watchdogs || exit 16")
                && stop.contains("stop_watchdog_session \"$pid\"") && stop.contains("stop_tree \"$pid\"")
                && !stop.contains("$(tr "), "both start and stop reclaim scoped watchdog groups or legacy trees");
        check(stop.contains("[ \"$4\" = \"$sid\" ] && [ \"$3\" != \"$sid\" ]")
                && stop.contains("session_has_live_process \"$sid\" || return 0"),
                "stop includes different process groups in the verified watchdog session and confirms quiescence");
        check(stop.contains("[ \"$script_arg\" = \"$WATCHDOG_PATH\" ]")
                && stop.contains("proc_uid_is \"$1\" 0")
                && !stop.contains("watchdog.lock"),
                "scope cleanup to exact root watchdogs and preserve the lock inode");

        String upgradeIdle = RootKeepAlive.buildWatchdogUpgradeScript("/data/user/0/com.gaeul.allin/files", script, false);
        String upgradeActive = RootKeepAlive.buildWatchdogUpgradeScript("/data/user/0/com.gaeul.allin/files", script, true);
        check(upgradeIdle.contains("stop_watchdogs || exit 16") && upgradeIdle.contains("DEPLOYED=1")
                && !upgradeIdle.contains("setsid /system/bin/sh"),
                "an upgrade can replace and clean up a legacy watchdog without launching it");
        check(upgradeActive.contains("root_keepalive.desired") && upgradeActive.contains("setsid /system/bin/sh"),
                "enabled upgrade rechecks desired state before launching");
        check(RootKeepAlive.shouldResumeWatchdog(true, true, "1")
                && !RootKeepAlive.shouldResumeWatchdog(true, true, "")
                && !RootKeepAlive.shouldResumeWatchdog(true, true, "0")
                && !RootKeepAlive.shouldResumeWatchdog(true, false, "1")
                && !RootKeepAlive.shouldResumeWatchdog(false, true, "1"),
                "never resume an upgrade without both settings and a positive desired marker");

        // 5. 档位 C：开机自启模块契约
        String prop = RootKeepAlive.buildBootModuleProp();
        String bootSvc = RootKeepAlive.buildBootModuleServiceScript("com.gaeul.allin", "/data/user/0/com.gaeul.allin/files");
        check(prop.contains("id=allin-keepalive") && prop.contains("name=All In Gateway KeepAlive"), "module.prop metadata");
        check(bootSvc.contains("sys.boot_completed") && bootSvc.contains("root_gateway.desired")
                && bootSvc.contains("root_keepalive.desired")
                && bootSvc.contains("am start-foreground-service") && bootSvc.contains("root_keepalive_watchdog.sh"),
                "boot service.sh waits boot, checks gateway desired & separate watchdog desired, starts gateway & watchdog");

        // A-027: whitelist ok count parser
        check(RootKeepAlive.parseWhitelistOkCount("WHITELIST_OK=0 FAIL=7\n") == 0, "whitelist 0 ok count parsed");
        check(RootKeepAlive.parseWhitelistOkCount("WHITELIST_OK=7 FAIL=0\n") == 7, "whitelist 7 ok count parsed");
        check(RootKeepAlive.parseWhitelistOkCount("") == 0, "empty whitelist output returns 0");

        // 6. 期望态原子落盘与主动停止状态立即落盘
        File tmpDir = Files.createTempDirectory("root-ka-desired").toFile();
        RootKeepAlive.writeGatewayDesiredFile(tmpDir, true);
        check("1".equals(new String(Files.readAllBytes(new File(tmpDir, "root_gateway.desired").toPath()), StandardCharsets.UTF_8).trim()), "gw desired=1");
        RootKeepAlive.writeDesiredFile(tmpDir, true);
        check("1".equals(new String(Files.readAllBytes(new File(tmpDir, "root_keepalive.desired").toPath()), StandardCharsets.UTF_8).trim()), "desired=1");
        RootKeepAlive.writeDesiredFile(tmpDir, false);
        check("0".equals(new String(Files.readAllBytes(new File(tmpDir, "root_keepalive.desired").toPath()), StandardCharsets.UTF_8).trim()), "desired=0");

        // 交互式 su 超时必须宽于 Magisk 10s 默认倒计时与生物识别耗时
        check(RootKeepAlive.SU_INTERACTIVE_TIMEOUT_MS >= 30000L, "su interactive timeout >= 30s");

        // markWatchdogStoppedState 立即消除 UI 滞留「守护在线」并保留历史统计
        long preBeat = System.currentTimeMillis() - 3000L;
        String activeState = "{\"ok\":true,\"targetPackage\":\"com.gaeul.allin\",\"watchdogPid\":4047,\"targetPid\":\"3561\","
                + "\"unfreezeCount\":4,\"reviveCount\":2,\"lastUnfreezeAt\":" + preBeat + ",\"lastReviveAt\":" + preBeat
                + ",\"lastBeatAt\":" + preBeat + ",\"lastEvent\":\"started\"}\n";
        Files.write(new File(tmpDir, "root_watchdog_state.json").toPath(), activeState.getBytes(StandardCharsets.UTF_8));
        RootKeepAlive.markWatchdogStoppedState(tmpDir, "com.gaeul.allin");
        String afterStopRaw = new String(Files.readAllBytes(new File(tmpDir, "root_watchdog_state.json").toPath()), StandardCharsets.UTF_8);
        JSONObject afterStop = RootKeepAlive.parseWatchdogState(afterStopRaw, "com.gaeul.allin", System.currentTimeMillis());
        check(afterStop.getBoolean("available") && !afterStop.getBoolean("alive"), "stopped state immediately not alive");
        check(afterStop.getInt("unfreezeCount") == 4 && afterStop.getInt("reviveCount") == 2, "stopped state preserves counters");
        check("stopped_by_user".equals(afterStop.getString("lastEvent")) && afterStop.getInt("watchdogPid") == 0, "stopped_by_user & pid=0");

        // 7. 守护状态文件解析边界
        long now = 1_700_000_000_000L;
        String liveJson = "{\"ok\":true,\"targetPackage\":\"com.gaeul.allin\",\"watchdogPid\":999,\"targetPid\":\"1234\","
                + "\"unfreezeCount\":3,\"reviveCount\":1,\"lastUnfreezeAt\":" + (now - 12000) + ",\"lastReviveAt\":" + (now - 30000)
                + ",\"lastBeatAt\":" + (now - 5000) + ",\"lastEvent\":\"beat\"}";
        JSONObject live = RootKeepAlive.parseWatchdogState(liveJson, "com.gaeul.allin", now);
        check(live.getBoolean("available") && live.getBoolean("alive") && live.getBoolean("reportedTargetMatches"), "live watchdog state");
        check(live.getInt("unfreezeCount") == 3 && live.getInt("reviveCount") == 1 && live.getLong("beatAgeSeconds") == 5, "counters & age");

        JSONObject stale = RootKeepAlive.parseWatchdogState(liveJson, "com.gaeul.allin", now + RootKeepAlive.HEARTBEAT_STALE_MS + 1000L);
        check(stale.getBoolean("available") && !stale.getBoolean("alive"), "stale heartbeat marked not alive");

        JSONObject stopped = RootKeepAlive.parseWatchdogState(liveJson.replace("\"beat\"", "\"stopped_by_user\""), "com.gaeul.allin", now);
        check(!stopped.getBoolean("alive"), "stopped_by_user marked not alive");

        JSONObject wrongPkg = RootKeepAlive.parseWatchdogState(liveJson.replace("com.gaeul.allin", "com.other.app"), "com.gaeul.allin", now);
        check(!wrongPkg.getBoolean("alive") && !wrongPkg.getBoolean("reportedTargetMatches"), "wrong pkg rejected");

        JSONObject broken = RootKeepAlive.parseWatchdogState("{not-json", "com.gaeul.allin", now);
        check(!broken.getBoolean("available") && !broken.getBoolean("alive"), "malformed json safe fallback");

        // 8. 未知动作拒绝与 ColorOS 固定白名单直达命令边界
        expectThrows(() -> RootKeepAlive.handleAction(null, "exec; id"), "unknown action rejected");
        expectThrows(() -> RootKeepAlive.handleAction(null, ""), "empty action rejected");
        String oplusCmd = RootKeepAlive.buildOplusPowerControlCommand("com.gaeul.allin");
        check(oplusCmd.contains("com.oplus.battery/com.oplus.powermanager.fuelgaue.PowerControlActivity")
                && oplusCmd.contains("--es pkgName 'com.gaeul.allin'")
                && oplusCmd.contains("--es drainType APP"), "oplus power control command valid");
        expectThrows(() -> RootKeepAlive.buildOplusPowerControlCommand("com.gaeul.allin; id"), "oplus command rejects injection");
        check(!RootKeepAlive.openOplusPowerControlAsyncIfGranted(null, null), "null context safely rejected");

        // 9. /api/keepalive/root HTTP 边界验证
        JSONObject cfg = new JSONObject()
                .put("server", new JSONObject().put("authKey", "fixture"))
                .put("setup", new JSONObject().put("done", true))
                .put("providers", new JSONArray());
        GatewayServer server = RoutingSetupOfflineTest.server(cfg);
        check(RoutingSetupOfflineTest.status(server, "192.168.1.2", "/api/keepalive/root", "GET", "", GatewayManagementCredential.get()) == 403,
                "remote GET blocked with 403");
        check(RoutingSetupOfflineTest.status(server, "192.168.1.2", "/api/keepalive/root", "POST", "{\"action\":\"probe\"}", GatewayManagementCredential.get()) == 403,
                "remote POST blocked with 403");
        check(RoutingSetupOfflineTest.status(server, "127.0.0.1", "/api/keepalive/root", "DELETE", "", null) == 405,
                "DELETE rejected with 405");
        try (NanoHTTPD.Response resp = server.serve(RoutingSetupOfflineTest.request("127.0.0.1", "/api/keepalive/root", "GET", "", null))) {
            check(resp.getStatus().getRequestStatus() == 200 && "no-store".equals(resp.getHeader("Cache-Control")),
                    "loopback GET 200 with no-store");
        }
        NanoHTTPD.IHTTPSession baseGet = RoutingSetupOfflineTest.request("127.0.0.1", "/api/keepalive/root", "GET", "", null);
        NanoHTTPD.IHTTPSession probeGet = (NanoHTTPD.IHTTPSession) java.lang.reflect.Proxy.newProxyInstance(
                RootKeepAliveOfflineTest.class.getClassLoader(),
                new Class<?>[]{NanoHTTPD.IHTTPSession.class},
                (proxy, method, methodArgs) -> {
                    if ("getQueryParameterString".equals(method.getName())) return "probe=1";
                    if ("getParameters".equals(method.getName())) {
                        return java.util.Collections.singletonMap("probe", java.util.Collections.singletonList("1"));
                    }
                    return method.invoke(baseGet, methodArgs);
                });
        try (NanoHTTPD.Response respProbe = server.serve(probeGet)) {
            check(respProbe.getStatus().getRequestStatus() == 200 && "no-store".equals(respProbe.getHeader("Cache-Control")),
                    "A-026 loopback GET ?probe=1 returns passive status with no-store without invoking su");
        }

        System.out.println("RootKeepAliveOfflineTest PASS (" + checks + " checks)");
    }
}
