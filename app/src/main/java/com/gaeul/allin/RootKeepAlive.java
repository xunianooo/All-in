package com.gaeul.allin;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;
import com.gaeul.allin.json.JSONArray;
import com.gaeul.allin.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Root 三档完全保活核心控制器（仅执行硬编码白名单操作，零任意 Shell 执行面）。
 *
 * <p>安全边界：
 * <ul>
 *   <li>All In 网关本体与 WebView 始终运行在普通非特权 UID，绝不以 Root 身份运行业务代码；</li>
 *   <li>严禁接受前端或网络传入任意命令字符串，所有 su 操作限定在固定白名单动作内；</li>
 *   <li>独立守护脚本启动即脱离 App cgroup（避免连带被冻死），同时对抗 cgroup v2/v1 与 SIGSTOP，
 *       尊重用户手动停服标记，绝不持有内核 WakeLock，通过原子状态文件回传心跳与解冻/拉活计数。</li>
 * </ul>
 */
public final class RootKeepAlive {
    private static final String PREFS = "allin_root_keepalive";
    private static final String SCRIPT_NAME = "root_keepalive_watchdog.sh";
    private static final String DESIRED_FILE = "root_keepalive.desired";
    private static final String GATEWAY_DESIRED_FILE = "root_gateway.desired";
    private static final String PID_FILE = "root_watchdog.pid";
    private static final String STATE_FILE = "root_watchdog_state.json";
    private static final String WATCHDOG_SCHEMA_PREF = "watchdogSchema";
    private static final int WATCHDOG_SCHEMA = 3;
    private static final long WATCHDOG_UPGRADE_TIMEOUT_MS = 6500L;
    static final String ROOT_SCRIPT_DIR = "/data/adb/allin-keepalive";
    static final String ROOT_PID_FILE = ROOT_SCRIPT_DIR + "/" + PID_FILE;
    static final String BOOT_MODULE_DIR = "/data/adb/modules/allin-keepalive";
    static final long HEARTBEAT_STALE_MS = 10L * 60L * 1000L;
    /** 覆盖 Magisk 默认 10s 倒计时与生物识别确认耗时（已授权下仍毫秒级返回，不拖慢）。 */
    static final long SU_INTERACTIVE_TIMEOUT_MS = 35000L;
    static final long SU_CLEANUP_TIMEOUT_MS = 12000L;
    static final long SU_QUICK_UI_TIMEOUT_MS = 4000L;

    private static final ReentrantLock SU_LOCK = new ReentrantLock();
    private static final Object DESIRED_LOCK = new Object();
    private static final AtomicLong GATEWAY_DESIRED_SEQ = new AtomicLong(0L);
    private static final ExecutorService DESIRED_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "allin-root-desired");
        t.setDaemon(true);
        return t;
    });

    static final class ExecResult {
        final int exitCode;
        final String stdout;
        final String stderr;
        final boolean timedOut;

        ExecResult(int exitCode, String stdout, String stderr, boolean timedOut) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
            this.timedOut = timedOut;
        }

        boolean ok() {
            return !timedOut && exitCode == 0;
        }
    }

    interface ShellRunner {
        ExecResult runRoot(String script, long timeoutMs);
    }

    private static volatile ShellRunner shellRunner = RootKeepAlive::execSuDefault;

    private RootKeepAlive() { }

    static void setShellRunnerForTest(ShellRunner runner) {
        shellRunner = runner == null ? RootKeepAlive::execSuDefault : runner;
    }

    static String validatePackageName(String pkg) {
        if (pkg == null) throw new IllegalArgumentException("package name empty");
        String p = pkg.trim();
        if (p.isEmpty() || p.length() > 128 || !p.matches("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+")) {
            throw new IllegalArgumentException("invalid package name");
        }
        return p;
    }

    static String validateFilesDirPath(String path) {
        if (path == null) throw new IllegalArgumentException("filesDir empty");
        String p = path.trim();
        if (p.isEmpty() || p.length() > 512 || !p.startsWith("/") || p.contains("..")
                || !p.matches("[/a-zA-Z0-9._-]+")) {
            throw new IllegalArgumentException("invalid filesDir path");
        }
        while (p.length() > 1 && p.endsWith("/")) p = p.substring(0, p.length() - 1);
        return p;
    }

    static int validateUid(int uid) {
        if (uid < 1000 || uid > 99999999) throw new IllegalArgumentException("invalid app uid");
        return uid;
    }

    static String detectRootManager(String suVersionOutput) {
        String s = suVersionOutput == null ? "" : suVersionOutput.toLowerCase(Locale.US);
        if (s.contains("magisk")) return "magisk";
        if (s.contains("kernelsu") || s.contains("ksu")) return "kernelsu";
        if (s.contains("apatch")) return "apatch";
        return s.trim().isEmpty() ? "unknown" : "generic";
    }

    /** 档位 A：硬编码系统白名单与防降级命令集（全设备通用 + OEM 温和兼容）。 */
    static List<String> buildWhitelistCommands(String pkg) {
        String p = validatePackageName(pkg);
        return Collections.unmodifiableList(Arrays.asList(
                "dumpsys deviceidle whitelist +" + p,
                "cmd appops set " + p + " RUN_IN_BACKGROUND allow",
                "cmd appops set " + p + " RUN_ANY_IN_BACKGROUND allow",
                "cmd appops set " + p + " START_FOREGROUND allow",
                "cmd appops set " + p + " WAKE_LOCK allow",
                "cmd appops set " + p + " SCHEDULE_EXACT_ALARM allow",
                "am set-standby-bucket " + p + " active"
        ));
    }

    static List<String> buildOptionalOemWhitelistCommands(String pkg) {
        String p = validatePackageName(pkg);
        return Collections.unmodifiableList(Arrays.asList(
                "cmd appops set " + p + " AUTO_START allow",
                "cmd appops set " + p + " BOOT_COMPLETED allow",
                "cmd activity set-bg-restriction-level " + p + " 0"
        ));
    }

    static String buildWhitelistShellScript(String pkg) {
        StringBuilder sb = new StringBuilder();
        sb.append("OK=0; FAIL=0\n");
        for (String cmd : buildWhitelistCommands(pkg)) {
            sb.append(cmd).append(" >/dev/null 2>&1 && OK=$((OK+1)) || FAIL=$((FAIL+1))\n");
        }
        for (String cmd : buildOptionalOemWhitelistCommands(pkg)) {
            sb.append(cmd).append(" >/dev/null 2>&1 || true\n");
        }
        sb.append("echo \"WHITELIST_OK=$OK FAIL=$FAIL\"\n");
        return sb.toString();
    }

    /**
     * 档位 B：生成独立防冻防杀 Root 守护脚本。
     * 核心特性：
     * 1) 启动即逃离 App cgroup，防陪葬；
     * 2) 严格遵循 files/root_keepalive.desired（用户停服或卸载自动退出，不误复活）；
     * 3) 同时对抗 cgroup v2 freeze、cgroup v1 freezer、SIGSTOP(T 状态) 三套冻结机制；
     * 4) 进程被杀后带 15s 冷却用 am start-foreground-service 秒拉活；
     * 5) 零内核 WakeLock + 纯内置 read 巡检 + 原子状态文件（chown 为 App UID，无需 HTTP 密钥）。
     */
    private static final String PROC_UID_SCRIPT =
                "proc_uid_is() {\n"
                + "  while read -r key real effective rest; do\n"
                + "    [ \"$key\" = Uid: ] || continue\n"
                + "    [ \"$real\" = \"$2\" ] && [ \"$effective\" = \"$2\" ]\n"
                + "    return\n"
                + "  done 2>/dev/null < \"/proc/$1/status\"\n"
                + "  return 1\n"
                + "}\n";

    // mksh's bounded read can consume buffered bytes past NUL. Only bound the last field.
    private static final String WATCHDOG_IDENTITY_SCRIPT = PROC_UID_SCRIPT
                + "is_watchdog() {\n"
                + "  case \"$1\" in ''|0|1|*[!0-9]*) return 1 ;; esac\n"
                + "  proc_uid_is \"$1\" 0 || return 1\n"
                + "  {\n"
                + "    IFS= read -r -d '' executable &&\n"
                + "    IFS= read -r -d '' -n 256 script_arg\n"
                + "  } 2>/dev/null < \"/proc/$1/cmdline\" || return 1\n"
                + "  case \"$executable\" in /system/bin/sh|sh) ;; *) return 1 ;; esac\n"
                + "  [ \"$script_arg\" = \"$WATCHDOG_PATH\" ] ||\n"
                + "    { [ -n \"$LEGACY_PATH\" ] && [ \"$script_arg\" = \"$LEGACY_PATH\" ]; }\n"
                + "}\n";

    private static final String STOP_WATCHDOGS_SCRIPT =
                "stop_tree() {\n"
                + "  typeset parent=\"$1\" candidate key ppid rest failed=0\n"
                + "  # Keep the parent frozen while its children are identified and stopped.\n"
                + "  kill -STOP \"$parent\" 2>/dev/null || { [ ! -d \"/proc/$parent\" ]; return; }\n"
                + "  for candidate in /proc/[0-9]*; do\n"
                + "    [ \"${candidate#/proc/}\" != \"$parent\" ] || continue\n"
                + "    while read -r key ppid rest; do\n"
                + "      [ \"$key\" = PPid: ] || continue\n"
                + "      if [ \"$ppid\" = \"$parent\" ]; then stop_tree \"${candidate#/proc/}\" || failed=1; fi\n"
                + "      break\n"
                + "    done 2>/dev/null < \"$candidate/status\"\n"
                + "  done\n"
                + "  kill -KILL \"$parent\" 2>/dev/null || [ ! -d \"/proc/$parent\" ] || return 1\n"
                + "  [ \"$failed\" = 0 ]\n"
                + "}\n"
                + "session_has_live_process() {\n"
                + "  typeset sid=\"$1\" entry stat\n"
                + "  for entry in /proc/[0-9]*/stat; do\n"
                + "    IFS= read -r stat 2>/dev/null < \"$entry\" || continue\n"
                + "    set -- ${stat##*) }\n"
                + "    [ \"$4\" = \"$sid\" ] && [ \"$1\" != Z ] && return 0\n"
                + "  done\n"
                + "  return 1\n"
                + "}\n"
                + "stop_watchdog_session() {\n"
                + "  typeset sid=\"$1\" entry stat remaining attempt=0\n"
                + "  # Freeze the leader group before sweeping other groups (e.g. legacy timeout).\n"
                + "  kill -STOP -- \"-$sid\" 2>/dev/null || { ! is_watchdog \"$sid\"; return; }\n"
                + "  while [ \"$attempt\" -lt 10 ]; do\n"
                + "    remaining=0\n"
                + "    for entry in /proc/[0-9]*; do\n"
                + "      IFS= read -r stat 2>/dev/null < \"$entry/stat\" || continue\n"
                + "      set -- ${stat##*) }\n"
                + "      [ \"$4\" = \"$sid\" ] && [ \"$3\" != \"$sid\" ] && [ \"$1\" != Z ] || continue\n"
                + "      remaining=1\n"
                + "      kill -KILL \"${entry#/proc/}\" 2>/dev/null || true\n"
                + "    done\n"
                + "    [ \"$remaining\" = 0 ] && break\n"
                + "    attempt=$((attempt + 1))\n"
                + "    sleep 0.2\n"
                + "  done\n"
                + "  kill -KILL -- \"-$sid\" 2>/dev/null || ! is_watchdog \"$sid\" || return 1\n"
                + "  attempt=0\n"
                + "  while [ \"$attempt\" -lt 10 ]; do\n"
                + "    session_has_live_process \"$sid\" || return 0\n"
                + "    attempt=$((attempt + 1))\n"
                + "    sleep 0.2\n"
                + "  done\n"
                + "  return 1\n"
                + "}\n"
                + "stop_watchdogs() {\n"
                + "  typeset candidate pid stat remaining attempt\n"
                + "  for candidate in /proc/[0-9]*; do\n"
                + "    pid=${candidate#/proc/}\n"
                + "    is_watchdog \"$pid\" || continue\n"
                + "    IFS= read -r stat 2>/dev/null < \"$candidate/stat\" || continue\n"
                + "    set -- ${stat##*) }\n"
                + "    is_watchdog \"$pid\" || continue\n"
                + "    # setsid launches give the watchdog a dedicated session.\n"
                + "    if [ \"$3\" = \"$pid\" ] && [ \"$4\" = \"$pid\" ]; then\n"
                + "      stop_watchdog_session \"$pid\" || return 1\n"
                + "    else\n"
                + "      # Older nohup launches can share a group with unrelated processes.\n"
                + "      stop_tree \"$pid\" || return 1\n"
                + "    fi\n"
                + "  done\n"
                + "  attempt=0\n"
                + "  while [ \"$attempt\" -lt 10 ]; do\n"
                + "    remaining=0\n"
                + "    for candidate in /proc/[0-9]*; do\n"
                + "      if is_watchdog \"${candidate#/proc/}\"; then remaining=1; break; fi\n"
                + "    done\n"
                + "    [ \"$remaining\" = 0 ] && return 0\n"
                + "    attempt=$((attempt + 1))\n"
                + "    sleep 0.2\n"
                + "  done\n"
                + "  return 1\n"
                + "}\n";

    private static String watchdogProcessScript(String legacyPath) {
        return "WATCHDOG_PATH='" + ROOT_SCRIPT_DIR + "/" + SCRIPT_NAME + "'\n"
                + "LEGACY_PATH='" + legacyPath + "'\n"
                + WATCHDOG_IDENTITY_SCRIPT;
    }

    static String buildWatchdogScript(String pkg, int appUid, String filesDirPath) {
        String p = validatePackageName(pkg);
        int uid = validateUid(appUid);
        String dir = validateFilesDirPath(filesDirPath);
        StringBuilder sb = new StringBuilder();
        sb.append("#!/system/bin/sh\n");
        sb.append("# All In Root KeepAlive Watchdog (hardcoded, no arbitrary exec)\n");
        sb.append("PKG='").append(p).append("'\n");
        sb.append("APP_UID='").append(uid).append("'\n");
        sb.append("FILES_DIR='").append(dir).append("'\n");
        sb.append("DESIRED_FILE=\"$FILES_DIR/").append(DESIRED_FILE).append("\"\n");
        sb.append("PID_FILE='").append(ROOT_PID_FILE).append("'\n");
        sb.append("STATE_FILE=\"$FILES_DIR/").append(STATE_FILE).append("\"\n");
        sb.append("SELF_PID=$$\n");
        sb.append("\n");
        sb.append("# 1. Escape App cgroup immediately so OEM freezer cannot freeze/kill the watchdog itself\n");
        sb.append("for cg in /sys/fs/cgroup/cgroup.procs /dev/freezer/cgroup.procs /dev/cpuset/cgroup.procs; do\n");
        sb.append("  [ -w \"$cg\" ] && echo \"$SELF_PID\" > \"$cg\" 2>/dev/null\n");
        sb.append("done\n");
        sb.append("\n");
        sb.append("# Keep the lock on one persistent inode across start, stop and upgrades.\n");
        sb.append("[ \"$(cat \"$DESIRED_FILE\" 2>/dev/null)\" = '1' ] || exit 0\n");
        sb.append("LOCK_FILE=\"${PID_FILE%/*}/watchdog.lock\"\n");
        sb.append("[ ! -L \"$LOCK_FILE\" ] || exit 1\n");
        sb.append("umask 077\n");
        sb.append("exec 9>> \"$LOCK_FILE\" || exit 1\n");
        sb.append("if command -v flock >/dev/null 2>&1; then\n");
        sb.append("  flock -n 9 9>&9 || exit 0\n");
        sb.append("elif command -v busybox >/dev/null 2>&1; then\n");
        sb.append("  busybox flock -n 9 9>&9 || exit 0\n");
        sb.append("else\n");
        sb.append("  exit 1\n");
        sb.append("fi\n");
        sb.append("[ \"$(cat \"$DESIRED_FILE\" 2>/dev/null)\" = '1' ] || exit 0\n");
        sb.append("[ ! -L \"$PID_FILE\" ] || exit 1\n");
        sb.append("echo \"$SELF_PID\" > \"$PID_FILE\" || exit 1\n");
        sb.append("\n");
        sb.append("UNFREEZE_COUNT=0\n");
        sb.append("REVIVE_COUNT=0\n");
        sb.append("LAST_UNFREEZE_MS=0\n");
        sb.append("LAST_REVIVE_MS=0\n");
        sb.append("NEXT_REVIVE_AT=0\n");
        sb.append("REVIVE_DELAY=15\n");
        sb.append("STABLE_PID=\"\"\n");
        sb.append("STABLE_AT=0\n");
        sb.append("LAST_EVENT='started'\n");
        sb.append("LAST_BEAT_SEC=0\n");
        sb.append("IDLE_TICKS=0\n");
        sb.append("\n");
        sb.append("now_sec() { date +%s 2>/dev/null || echo 0; }\n");
        // Android mksh arithmetic is 32-bit. Keep epoch milliseconds as decimal text.
        sb.append("now_ms() {\n");
        sb.append("  S=$(now_sec)\n");
        sb.append("  case \"$S\" in ''|0*|*[!0-9]*) printf '0\\n' ;; *) printf '%s000\\n' \"$S\" ;; esac\n");
        sb.append("}\n");
        sb.append("\n");
        sb.append("write_state() {\n");
        sb.append("  NOW_MS=$(now_ms)\n");
        sb.append("  TMP=\"$STATE_FILE.tmp.$SELF_PID\"\n");
        sb.append("  rm -f \"$TMP\" 2>/dev/null || true\n");
        sb.append("  [ ! -L \"$TMP\" ] || return 1\n");
        sb.append("  printf '{\"ok\":true,\"targetPackage\":\"%s\",\"watchdogPid\":%s,\"targetPid\":\"%s\",\"unfreezeCount\":%s,\"reviveCount\":%s,\"lastUnfreezeAt\":%s,\"lastReviveAt\":%s,\"lastBeatAt\":%s,\"lastEvent\":\"%s\"}\\n' \\\n");
        sb.append("    \"$PKG\" \"$SELF_PID\" \"$1\" \"$UNFREEZE_COUNT\" \"$REVIVE_COUNT\" \"$LAST_UNFREEZE_MS\" \"$LAST_REVIVE_MS\" \"$NOW_MS\" \"$LAST_EVENT\" > \"$TMP\" 2>/dev/null\n");
        sb.append("  if [ -f \"$TMP\" ] && [ ! -L \"$TMP\" ]; then\n");
        sb.append("    chown -h \"$APP_UID:$APP_UID\" \"$TMP\" 2>/dev/null || chown \"$APP_UID:$APP_UID\" \"$TMP\" 2>/dev/null || true\n");
        sb.append("    chmod 0600 \"$TMP\" 2>/dev/null || true\n");
        sb.append("    [ ! -L \"$STATE_FILE\" ] || rm -f \"$STATE_FILE\" 2>/dev/null || true\n");
        sb.append("    [ ! -L \"$TMP\" ] && mv -f \"$TMP\" \"$STATE_FILE\" 2>/dev/null || rm -f \"$TMP\" 2>/dev/null || true\n");
        sb.append("  else\n");
        sb.append("    rm -f \"$TMP\" 2>/dev/null || true\n");
        sb.append("  fi\n");
        sb.append("}\n");
        sb.append("\n");
        sb.append(PROC_UID_SCRIPT);
        sb.append("is_app_pid() {\n");
        sb.append("  proc_uid_is \"$1\" \"$APP_UID\" || return 1\n");
        sb.append("  IFS= read -r -d '' -n 256 app_name 2>/dev/null < \"/proc/$1/cmdline\" &&\n");
        sb.append("    [ \"$app_name\" = \"$PKG\" ]\n");
        sb.append("}\n");
        sb.append("find_pkg_pid() {\n");
        sb.append("  if [ -n \"$1\" ] && is_app_pid \"$1\"; then printf '%s\\n' \"$1\"; return; fi\n");
        sb.append("  # The steady-state path reads only the last verified PID. Probe only on change.\n");
        sb.append("  for d in /proc/[0-9]*; do\n");
        sb.append("    pid=${d#/proc/}\n");
        sb.append("    if is_app_pid \"$pid\"; then printf '%s\\n' \"$pid\"; return; fi\n");
        sb.append("  done\n");
        sb.append("  return 1\n");
        sb.append("}\n");
        sb.append("\n");
        sb.append("unfreeze_pid() {\n");
        sb.append("  TPID=\"$1\"\n");
        sb.append("  DID=0\n");
        sb.append("  # A) SIGSTOP check (HyperOS Millet / ColorOS Hans)\n");
        sb.append("  if [ -r \"/proc/$TPID/stat\" ]; then\n");
        sb.append("    STAT_LINE=$(cat \"/proc/$TPID/stat\" 2>/dev/null)\n");
        sb.append("    REST=${STAT_LINE##*) }\n");
        sb.append("    STATE=${REST%% *}\n");
        sb.append("    if [ \"$STATE\" = 'T' ] || [ \"$STATE\" = 't' ]; then\n");
        sb.append("      kill -CONT \"$TPID\" 2>/dev/null && DID=1\n");
        sb.append("    fi\n");
        sb.append("  fi\n");
        sb.append("  # B) cgroup v2 & v1 freeze check via /proc/<pid>/cgroup\n");
        sb.append("  if [ -r \"/proc/$TPID/cgroup\" ]; then\n");
        sb.append("    while IFS=: read -r HIER SUBSYS CGPATH; do\n");
        sb.append("      if [ \"$HIER\" = '0' ] && [ -n \"$CGPATH\" ]; then\n");
        sb.append("        F1=\"/sys/fs/cgroup${CGPATH}/cgroup.freeze\"\n");
        sb.append("        if [ -r \"$F1\" ] && [ \"$(cat \"$F1\" 2>/dev/null)\" = '1' ]; then\n");
        sb.append("          echo 0 > \"$F1\" 2>/dev/null && DID=1\n");
        sb.append("        fi\n");
        sb.append("        PARENT=\"${CGPATH%/*}\"\n");
        sb.append("        F2=\"/sys/fs/cgroup${PARENT}/cgroup.freeze\"\n");
        sb.append("        if [ -n \"$PARENT\" ] && [ -r \"$F2\" ] && [ \"$(cat \"$F2\" 2>/dev/null)\" = '1' ]; then\n");
        sb.append("          echo 0 > \"$F2\" 2>/dev/null && DID=1\n");
        sb.append("        fi\n");
        sb.append("      elif [ \"$SUBSYS\" = 'freezer' ]; then\n");
        sb.append("        case \"$CGPATH\" in\n");
        sb.append("          /frozen|/frozen/*)\n");
        sb.append("            if [ -w /dev/freezer/thawed/cgroup.procs ]; then\n");
        sb.append("              echo \"$TPID\" > /dev/freezer/thawed/cgroup.procs 2>/dev/null && DID=1\n");
        sb.append("            elif [ -w /dev/freezer/cgroup.procs ]; then\n");
        sb.append("              echo \"$TPID\" > /dev/freezer/cgroup.procs 2>/dev/null && DID=1\n");
        sb.append("            elif [ -w \"/dev/freezer${CGPATH}/freezer.state\" ]; then\n");
        sb.append("              echo THAWED > \"/dev/freezer${CGPATH}/freezer.state\" 2>/dev/null && DID=1\n");
        sb.append("            fi ;;\n");
        sb.append("          *)\n");
        sb.append("            FSTATE=\"/dev/freezer${CGPATH}/freezer.state\"\n");
        sb.append("            if [ -r \"$FSTATE\" ] && [ \"$(cat \"$FSTATE\" 2>/dev/null)\" = 'FROZEN' ]; then\n");
        sb.append("              echo THAWED > \"$FSTATE\" 2>/dev/null && DID=1\n");
        sb.append("            fi ;;\n");
        sb.append("        esac\n");
        sb.append("      fi\n");
        sb.append("    done < \"/proc/$TPID/cgroup\"\n");
        sb.append("  fi\n");
        sb.append("  # C) Direct UID cgroup fallback\n");
        sb.append("  FUID=\"/sys/fs/cgroup/uid_${APP_UID}/cgroup.freeze\"\n");
        sb.append("  if [ -r \"$FUID\" ] && [ \"$(cat \"$FUID\" 2>/dev/null)\" = '1' ]; then\n");
        sb.append("    echo 0 > \"$FUID\" 2>/dev/null && DID=1\n");
        sb.append("  fi\n");
        sb.append("  return $DID\n");
        sb.append("}\n");
        sb.append("\n");
        sb.append("write_state ''\n");
        sb.append("LAST_BEAT_SEC=$(now_sec)\n");
        sb.append("\n");
        sb.append("while true; do\n");
        sb.append("  # Stop cleanly if app uninstalled or user disabled gateway/root keepalive\n");
        sb.append("  [ -d \"$FILES_DIR\" ] || exit 0\n");
        sb.append("  DESIRED=$(cat \"$DESIRED_FILE\" 2>/dev/null)\n");
        sb.append("  if [ \"$DESIRED\" != '1' ]; then\n");
        sb.append("    LAST_EVENT='stopped_by_user'\n");
        sb.append("    write_state ''\n");
        sb.append("    exit 0\n");
        sb.append("  fi\n");
        sb.append("  CUR_PID=$(find_pkg_pid \"$STABLE_PID\")\n");
        sb.append("  NOW_S=$(now_sec)\n");
        sb.append("  read -r UPTIME UNUSED < /proc/uptime\n");
        sb.append("  UP_S=${UPTIME%%.*}\n");
        sb.append("  case \"$UP_S\" in ''|*[!0-9]*) UP_S=$NOW_S ;; esac\n");
        sb.append("  if [ -n \"$CUR_PID\" ]; then\n");
        sb.append("    if [ \"$CUR_PID\" != \"$STABLE_PID\" ]; then\n");
        sb.append("      STABLE_PID=\"$CUR_PID\"\n");
        sb.append("      STABLE_AT=\"$UP_S\"\n");
        sb.append("    elif [ $((UP_S - STABLE_AT)) -ge 30 ]; then\n");
        sb.append("      NEXT_REVIVE_AT=0\n");
        sb.append("      REVIVE_DELAY=15\n");
        sb.append("    fi\n");
        sb.append("    unfreeze_pid \"$CUR_PID\"\n");
        sb.append("    if [ \"$?\" = '1' ]; then\n");
        sb.append("      UNFREEZE_COUNT=$((UNFREEZE_COUNT+1))\n");
        sb.append("      LAST_UNFREEZE_MS=$(now_ms)\n");
        sb.append("      LAST_EVENT='unfrozen'\n");
        sb.append("      IDLE_TICKS=0\n");
        sb.append("      write_state \"$CUR_PID\"\n");
        sb.append("      LAST_BEAT_SEC=$NOW_S\n");
        sb.append("    else\n");
        sb.append("      IDLE_TICKS=$((IDLE_TICKS+1))\n");
        sb.append("      if [ $((NOW_S - LAST_BEAT_SEC)) -ge 60 ]; then\n");
        sb.append("        LAST_EVENT='beat'\n");
        sb.append("        write_state \"$CUR_PID\"\n");
        sb.append("        LAST_BEAT_SEC=$NOW_S\n");
        sb.append("      fi\n");
        sb.append("    fi\n");
        sb.append("  else\n");
        sb.append("    STABLE_PID=\"\"\n");
        sb.append("    # The same backoff applies if am succeeds but the new process keeps dying.\n");
        sb.append("    sleep 1\n");
        sb.append("    if [ \"$(cat \"$DESIRED_FILE\" 2>/dev/null)\" != '1' ]; then\n");
        sb.append("      LAST_EVENT='stopped_by_user'\n");
        sb.append("      write_state ''\n");
        sb.append("      exit 0\n");
        sb.append("    fi\n");
        sb.append("    if [ \"$UP_S\" -ge \"$NEXT_REVIVE_AT\" ]; then\n");
        sb.append("      if pm path \"$PKG\" >/dev/null 2>&1; then\n");
        sb.append("        if am start-foreground-service -n \"$PKG/.GatewayService\" --ez root_watchdog_revive true >/dev/null 2>&1 \\\n");
        sb.append("          || am startservice -n \"$PKG/.GatewayService\" >/dev/null 2>&1; then\n");
        sb.append("          REVIVE_COUNT=$((REVIVE_COUNT+1))\n");
        sb.append("          LAST_REVIVE_MS=$(now_ms)\n");
        sb.append("          LAST_EVENT='revived'\n");
        sb.append("        else\n");
        sb.append("          LAST_EVENT='revive_failed'\n");
        sb.append("        fi\n");
        sb.append("        NEXT_REVIVE_AT=$((UP_S + REVIVE_DELAY))\n");
        sb.append("        REVIVE_DELAY=$((REVIVE_DELAY * 2))\n");
        sb.append("        [ \"$REVIVE_DELAY\" -le 120 ] || REVIVE_DELAY=120\n");
        sb.append("        IDLE_TICKS=0\n");
        sb.append("        write_state ''\n");
        sb.append("        LAST_BEAT_SEC=$NOW_S\n");
        sb.append("      else\n");
        sb.append("        exit 0\n");
        sb.append("      fi\n");
        sb.append("    fi\n");
        sb.append("  fi\n");
        sb.append("  if [ \"$IDLE_TICKS\" -ge 24 ]; then\n");
        sb.append("    sleep 15\n");
        sb.append("  else\n");
        sb.append("    sleep 5\n");
        sb.append("  fi\n");
        sb.append("done\n");
        return sb.toString();
    }

    /** 档位 C：标准 Magisk / KernelSU / APatch 开机自启模块定义（透明可见，可在管理器内直接开关或卸载）。 */
    static String buildBootModuleProp() {
        return "id=allin-keepalive\n"
                + "name=All In Gateway KeepAlive\n"
                + "version=v1.0\n"
                + "versionCode=1\n"
                + "author=All In\n"
                + "description=Restores All In local gateway whitelist and watchdog after device boot when user enabled.\n";
    }

    static String buildBootModuleServiceScript(String pkg, String filesDirPath) {
        return buildBootModuleServiceScript(pkg, -1, filesDirPath);
    }

    static String buildBootModuleServiceScript(String pkg, int uid, String filesDirPath) {
        String p = validatePackageName(pkg);
        String dir = validateFilesDirPath(filesDirPath);
        int userId = uid >= 0 ? (uid / 100000) : 0;
        StringBuilder sb = new StringBuilder();
        sb.append("#!/system/bin/sh\n");
        sb.append("# Wait for Android boot completion (max 180s)\n");
        sb.append("TRIES=0\n");
        sb.append("while [ \"$(getprop sys.boot_completed 2>/dev/null)\" != '1' ] && [ \"$TRIES\" -lt 90 ]; do\n");
        sb.append("  sleep 2\n");
        sb.append("  TRIES=$((TRIES+1))\n");
        sb.append("done\n");
        sb.append("sleep 10\n");
        sb.append("PKG='").append(p).append("'\n");
        sb.append("FILES_DIR='").append(dir).append("'\n");
        sb.append("GATEWAY_DESIRED_FILE=\"$FILES_DIR/").append(GATEWAY_DESIRED_FILE).append("\"\n");
        sb.append("WATCHDOG_DESIRED_FILE=\"$FILES_DIR/").append(DESIRED_FILE).append("\"\n");
        sb.append("SCRIPT='").append(ROOT_SCRIPT_DIR).append("/").append(SCRIPT_NAME).append("'\n");
        sb.append("# Wait for FBE credential-encrypted storage unlock (max 600s)\n");
        sb.append("UNLOCK_TRIES=0\n");
        sb.append("while [ ! -f \"$GATEWAY_DESIRED_FILE\" ] && [ ! -f \"$WATCHDOG_DESIRED_FILE\" ] && [ \"$UNLOCK_TRIES\" -lt 120 ]; do\n");
        sb.append("  sleep 5\n");
        sb.append("  UNLOCK_TRIES=$((UNLOCK_TRIES+1))\n");
        sb.append("done\n");
        sb.append("if [ -f \"$GATEWAY_DESIRED_FILE\" ]; then\n");
        sb.append("  GW_DESIRED=$(cat \"$GATEWAY_DESIRED_FILE\" 2>/dev/null)\n");
        sb.append("elif [ -f \"$WATCHDOG_DESIRED_FILE\" ]; then\n");
        sb.append("  GW_DESIRED=$(cat \"$WATCHDOG_DESIRED_FILE\" 2>/dev/null)\n");
        sb.append("else\n");
        sb.append("  GW_DESIRED='0'\n");
        sb.append("fi\n");
        sb.append("[ \"$GW_DESIRED\" = '1' ] || exit 0\n");
        sb.append("pm path \"$PKG\" >/dev/null 2>&1 || exit 0\n");
        for (String cmd : buildWhitelistCommands(p)) {
            sb.append(cmd).append(" >/dev/null 2>&1 || true\n");
        }
        sb.append("(am start-foreground-service --user ").append(userId).append(" -n \"$PKG/.GatewayService\" --ez root_boot_start true >/dev/null 2>&1 || am startservice --user ").append(userId).append(" -n \"$PKG/.GatewayService\" --ez root_boot_start true >/dev/null 2>&1 || am start-foreground-service -n \"$PKG/.GatewayService\" --ez root_boot_start true >/dev/null 2>&1 || am startservice -n \"$PKG/.GatewayService\" --ez root_boot_start true >/dev/null 2>&1 || true)\n");
        sb.append("if [ -f \"$SCRIPT\" ] && [ -f \"$WATCHDOG_DESIRED_FILE\" ] && [ \"$(cat \"$WATCHDOG_DESIRED_FILE\" 2>/dev/null)\" = '1' ]; then\n");
        sb.append("  if command -v setsid >/dev/null 2>&1; then\n");
        sb.append("    setsid /system/bin/sh \"$SCRIPT\" </dev/null >/dev/null 2>&1 &\n");
        sb.append("  else\n");
        sb.append("    nohup /system/bin/sh \"$SCRIPT\" </dev/null >/dev/null 2>&1 &\n");
        sb.append("  fi\n");
        sb.append("fi\n");
        return sb.toString();
    }

    static JSONObject parseWatchdogState(String jsonText, String expectedPkg, long nowMs) {
        JSONObject out = new JSONObject();
        try {
            out.put("available", false);
            out.put("alive", false);
            out.put("unfreezeCount", 0);
            out.put("reviveCount", 0);
            out.put("lastBeatAt", 0L);
            out.put("lastUnfreezeAt", 0L);
            out.put("lastReviveAt", 0L);
            out.put("beatAgeSeconds", -1L);
            out.put("watchdogPid", 0);
            out.put("targetPid", "");
            out.put("lastEvent", "");
            out.put("targetPackage", "");
            out.put("reportedTargetMatches", false);
            if (jsonText == null || jsonText.trim().isEmpty()) return out;
            JSONObject raw = new JSONObject(jsonText);
            String pkg = raw.optString("targetPackage", "");
            boolean match = expectedPkg != null && expectedPkg.equals(pkg);
            long lastBeat = Math.max(0L, raw.optLong("lastBeatAt", 0L));
            String lastEvent = raw.optString("lastEvent", "");
            long ageSec = (lastBeat > 0L && nowMs >= lastBeat) ? (nowMs - lastBeat) / 1000L : -1L;
            boolean stopped = "stopped_by_user".equals(lastEvent);
            boolean alive = match && !stopped && lastBeat > 0L && nowMs >= lastBeat && (nowMs - lastBeat) < HEARTBEAT_STALE_MS;
            out.put("available", true);
            out.put("alive", alive);
            out.put("unfreezeCount", Math.max(0, raw.optInt("unfreezeCount", 0)));
            out.put("reviveCount", Math.max(0, raw.optInt("reviveCount", 0)));
            out.put("lastBeatAt", lastBeat);
            out.put("lastUnfreezeAt", Math.max(0L, raw.optLong("lastUnfreezeAt", 0L)));
            out.put("lastReviveAt", Math.max(0L, raw.optLong("lastReviveAt", 0L)));
            out.put("beatAgeSeconds", ageSec);
            out.put("watchdogPid", Math.max(0, raw.optInt("watchdogPid", 0)));
            out.put("targetPid", raw.optString("targetPid", ""));
            out.put("lastEvent", lastEvent);
            out.put("targetPackage", pkg);
            out.put("reportedTargetMatches", match);
        } catch (Throwable ignored) { }
        return out;
    }

    // -------------------------------------------------------- Android 持久化与控制

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static File filesDir(Context c) {
        Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        return app.getFilesDir();
    }

    static boolean needsWatchdogUpgrade(Context c) {
        SharedPreferences p = prefs(c);
        File dir = filesDir(c);
        return p.getBoolean("rootGranted", false) && p.getInt(WATCHDOG_SCHEMA_PREF, 0) < WATCHDOG_SCHEMA
                && (p.getBoolean("watchdogEnabled", false) || p.getBoolean("bootModuleInstalled", false)
                || "1".equals(readSmallText(new File(dir, DESIRED_FILE), 8).trim()) || new File(dir, STATE_FILE).isFile()
                || new File(dir, SCRIPT_NAME).isFile());
    }

    static void upgradeWatchdogAsync(Context c, Runnable finished) {
        Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        try {
            DESIRED_EXECUTOR.execute(() -> {
                try {
                    if (!SU_LOCK.tryLock()) return;
                    try {
                        if (!needsWatchdogUpgrade(app)) return;
                        SharedPreferences p = prefs(app);
                        if (finished == null && p.getBoolean("watchdogCleanupPending", false)) return;
                        File dir = filesDir(app);
                        String path = validateFilesDirPath(dir.getAbsolutePath());
                        String pkg = app.getPackageName();
                        String script = buildWatchdogScript(pkg, Process.myUid(), path);
                        boolean gatewayEnabled = GatewayService.isGatewayEnabled(app);
                        boolean enabled = p.getBoolean("watchdogEnabled", false);
                        String desired = readSmallText(new File(dir, DESIRED_FILE), 8).trim();
                        boolean resume = shouldResumeWatchdog(enabled, gatewayEnabled, desired);
                        if (enabled && gatewayEnabled && !resume) {
                            // A missing/disabled legacy marker must not be recreated as enabled by startup.
                            p.edit().putBoolean("watchdogEnabled", false).commit();
                        }
                        boolean desiredSaved = true;
                        if (!resume) {
                            try { writeDesiredFile(dir, false); }
                            catch (IOException e) { desiredSaved = false; }
                        }
                        ExecResult result = shellRunner.runRoot(buildWatchdogUpgradeScript(path, script, resume),
                                WATCHDOG_UPGRADE_TIMEOUT_MS);
                        boolean started = parseLiveWatchdogPid(result.stdout) > 0;
                        boolean ready = desiredSaved && result.ok() && (started || result.stdout.contains("DEPLOYED=1"));
                        SharedPreferences.Editor editor = p.edit().putBoolean("watchdogCleanupPending", !ready);
                        if (ready) {
                            editor.putInt(WATCHDOG_SCHEMA_PREF, WATCHDOG_SCHEMA).putString("lastError", "");
                            if (!started) markWatchdogStoppedState(dir, pkg);
                        } else {
                            editor.putString("lastError", "升级后未能确认旧 Root 守护已清理。请检查 Root 授权，再停止或重启守护。");
                        }
                        editor.commit();
                    } finally {
                        SU_LOCK.unlock();
                    }
                } finally {
                    if (finished != null) finished.run();
                }
            });
        } catch (RuntimeException e) {
            if (finished != null) finished.run();
        }
    }

    static boolean shouldResumeWatchdog(boolean watchdogEnabled, boolean gatewayEnabled, String desired) {
        return watchdogEnabled && gatewayEnabled && "1".equals(desired);
    }

    static void syncDesiredState(Context c, boolean gatewayEnabled) {
        if (c == null) return;
        final Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        final long seq = GATEWAY_DESIRED_SEQ.incrementAndGet();
        try {
            DESIRED_EXECUTOR.execute(() -> {
                synchronized (DESIRED_LOCK) {
                    if (seq != GATEWAY_DESIRED_SEQ.get()) return;
                    try {
                        File dir = filesDir(app);
                        writeFlagFileLocked(dir, GATEWAY_DESIRED_FILE, gatewayEnabled);
                        boolean wdEnabled = prefs(app).getBoolean("watchdogEnabled", false);
                        writeFlagFileLocked(dir, DESIRED_FILE, gatewayEnabled && wdEnabled);
                    } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable ignored) { }
    }

    static void writeDesiredFile(File dir, boolean active) throws IOException {
        writeFlagFileLocked(dir, DESIRED_FILE, active);
    }

    static void writeGatewayDesiredFile(File dir, boolean gatewayEnabled) throws IOException {
        writeFlagFileLocked(dir, GATEWAY_DESIRED_FILE, gatewayEnabled);
    }

    private static void writeFlagFileLocked(File dir, String fileName, boolean active) throws IOException {
        if (dir == null) return;
        synchronized (DESIRED_LOCK) {
            File tmp = new File(dir, fileName + ".tmp");
            File dst = new File(dir, fileName);
            try {
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write((active ? "1\n" : "0\n").getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                    fos.getFD().sync();
                }
                AtomicConfigFile.replace(tmp, dst);
            } finally {
                if (tmp.exists()) tmp.delete();
            }
        }
    }

    /**
     * 主动 kill 守护后进程无法自行回写退出状态；由 Java 层原子覆盖为 stopped_by_user，
     * 保留历史解冻/拉活计数，同时让 UI 立刻切回未运行态而不滞留 10 分钟。
     */
    static void markWatchdogStoppedState(File dir, String pkg) {
        if (dir == null) return;
        File dst = new File(dir, STATE_FILE);
        int prevUnfreeze = 0;
        int prevRevive = 0;
        long prevUnfreezeAt = 0L;
        long prevReviveAt = 0L;
        try {
            if (dst.exists() && dst.canRead()) {
                JSONObject prev = new JSONObject(readSmallText(dst, 16384));
                prevUnfreeze = Math.max(0, prev.optInt("unfreezeCount", 0));
                prevRevive = Math.max(0, prev.optInt("reviveCount", 0));
                prevUnfreezeAt = Math.max(0L, prev.optLong("lastUnfreezeAt", 0L));
                prevReviveAt = Math.max(0L, prev.optLong("lastReviveAt", 0L));
            }
        } catch (Throwable ignored) { }
        try {
            JSONObject st = new JSONObject();
            st.put("ok", true);
            st.put("targetPackage", pkg == null ? "" : pkg);
            st.put("watchdogPid", 0);
            st.put("targetPid", "");
            st.put("unfreezeCount", prevUnfreeze);
            st.put("reviveCount", prevRevive);
            st.put("lastUnfreezeAt", prevUnfreezeAt);
            st.put("lastReviveAt", prevReviveAt);
            st.put("lastBeatAt", System.currentTimeMillis());
            st.put("lastEvent", "stopped_by_user");
            byte[] data = (st.toString() + "\n").getBytes(StandardCharsets.UTF_8);
            File tmp = new File(dir, STATE_FILE + ".stop.tmp");
            try {
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(data);
                    fos.flush();
                    fos.getFD().sync();
                }
                AtomicConfigFile.replace(tmp, dst);
            } finally {
                if (tmp.exists()) tmp.delete();
            }
        } catch (Throwable ignored) { }
    }

    static JSONObject readWatchdogState(Context c) {
        if (c == null) return parseWatchdogState("", "com.gaeul.allin", System.currentTimeMillis());
        String pkg = c.getPackageName();
        File f = new File(filesDir(c), STATE_FILE);
        if (!f.exists() || !f.canRead()) {
            return parseWatchdogState("", pkg, System.currentTimeMillis());
        }
        return parseWatchdogState(readSmallText(f, 16384), pkg, System.currentTimeMillis());
    }

    /**
     * 被动状态读取（不调用 su，绝不在打开页面或定时刷新时误弹 Root 授权弹窗）。
     */
    public static JSONObject passiveStatus(Context c) {
        JSONObject out = new JSONObject();
        if (c == null) return out;
        try {
            SharedPreferences p = prefs(c);
            JSONObject wd = readWatchdogState(c);
            out.put("probed", p.getBoolean("probed", false));
            out.put("rootGranted", p.getBoolean("rootGranted", false));
            out.put("suFound", p.getBoolean("suFound", false));
            out.put("rootManager", p.getString("rootManager", "unknown"));
            out.put("lastError", p.getString("lastError", ""));
            out.put("whitelistAppliedAt", p.getLong("whitelistAppliedAt", 0L));
            out.put("watchdogEnabled", p.getBoolean("watchdogEnabled", false));
            out.put("watchdogCleanupPending", p.getBoolean("watchdogCleanupPending", false));
            out.put("bootModuleInstalled", p.getBoolean("bootModuleInstalled", false));
            out.put("watchdog", wd);
            out.put("watchdogAlive", wd.optBoolean("alive", false));
        } catch (Throwable ignored) { }
        return out;
    }

    /** 统一动作入口（严格枚举白名单，拒绝任何未知动作）。 */
    public static JSONObject handleAction(Context c, String action) {
        String act = action == null ? "" : action.trim().toLowerCase(Locale.US);
        switch (act) {
            case "probe": return probe(c);
            case "whitelist": return applySystemWhitelist(c);
            case "watchdog_start": return startWatchdog(c);
            case "watchdog_stop": return stopWatchdog(c);
            case "module_install": return installBootModule(c);
            case "module_remove": return removeBootModule(c);
            case "apply_all": return applyAll(c);
            case "disable_all": return disableAll(c);
            default:
                throw new IllegalArgumentException("unsupported root keepalive action");
        }
    }

    private static JSONObject busyResult(Context c) {
        JSONObject res = new JSONObject();
        try {
            res.put("ok", false);
            res.put("busy", true);
            res.put("error", "Root 操作正在执行中，请稍候");
            res.put("status", passiveStatus(c));
        } catch (Throwable ignored) { }
        return res;
    }

    public static JSONObject probe(Context c) {
        if (!SU_LOCK.tryLock()) return busyResult(c);
        try {
            return probeLocked(c);
        } finally {
            SU_LOCK.unlock();
        }
    }

    private static JSONObject probeLocked(Context c) {
        JSONObject res = new JSONObject();
        if (c == null) return res;
        String pkg = validatePackageName(c.getPackageName());
        validateFilesDirPath(filesDir(c).getAbsolutePath());
        String cmd = watchdogProcessScript("") + "echo \"UID=$(id -u 2>/dev/null)\"\n"
                + "echo \"SUVER=$(su -v 2>/dev/null || su -V 2>/dev/null || echo generic)\"\n"
                + "if [ -f '" + BOOT_MODULE_DIR + "/service.sh' ]; then echo 'MOD=1'; else echo 'MOD=0'; fi\n"
                + "WPID_OUT=0\n"
                + "if [ -f '" + ROOT_PID_FILE + "' ] && [ ! -L '" + ROOT_PID_FILE + "' ]; then\n"
                + "  WP=$(cat '" + ROOT_PID_FILE + "' 2>/dev/null)\n"
                + "  case \"$WP\" in ''|*[!0-9]*) WP='' ;; esac\n"
                + "  if is_watchdog \"$WP\"; then WPID_OUT=\"$WP\"; fi\n"
                + "fi\n"
                + "echo \"WPID=$WPID_OUT\"\n";
        ExecResult r = shellRunner.runRoot(cmd, SU_INTERACTIVE_TIMEOUT_MS);
        SharedPreferences.Editor ed = prefs(c).edit().putBoolean("probed", true);
        boolean granted = r.ok() && r.stdout.contains("UID=0");
        String manager = "unknown";
        boolean modInstalled = false;
        int wpid = 0;
        if (granted) {
            for (String line : r.stdout.split("\n")) {
                if (line.startsWith("SUVER=")) manager = detectRootManager(line.substring(6));
                else if ("MOD=1".equals(line.trim())) modInstalled = true;
                else if (line.startsWith("WPID=")) {
                    try { wpid = Integer.parseInt(line.substring(5).trim()); } catch (Exception ignored) { }
                }
            }
            ed.putBoolean("rootGranted", true).putBoolean("suFound", true)
                    .putString("rootManager", manager)
                    .putBoolean("bootModuleInstalled", modInstalled)
                    .putString("lastError", "");
        } else {
            boolean suFound = hasSuBinary();
            String err = r.timedOut ? "Root 授权超时（若授权框已关闭，请前往 Magisk / KernelSU / APatch「超级用户」列表中为 All In 开启权限后重试）"
                    : (suFound
                    ? "未获得 Root 授权（请在 Magisk / KernelSU / APatch 管理器「超级用户」列表中为 All In 开启超级用户权限后再试）"
                    : "当前设备未检测到 su（未 Root）");
            ed.putBoolean("rootGranted", false).putBoolean("suFound", suFound)
                    .putString("lastError", err);
        }
        ed.commit();
        try {
            res.put("ok", granted);
            res.put("rootGranted", granted);
            res.put("rootManager", manager);
            res.put("bootModuleInstalled", modInstalled);
            res.put("watchdogPidLive", wpid);
            res.put("packageName", pkg);
            res.put("status", passiveStatus(c));
            if (!granted) res.put("error", prefs(c).getString("lastError", "未获得 Root 授权"));
        } catch (Throwable ignored) { }
        return res;
    }

    static int parseWhitelistOkCount(String stdout) {
        if (stdout == null || stdout.isEmpty()) return 0;
        for (String line : stdout.split("\\r?\\n")) {
            for (String token : line.trim().split("\\s+")) {
                if (token.startsWith("WHITELIST_OK=")) {
                    String num = token.substring("WHITELIST_OK=".length()).trim();
                    if (num.matches("[0-9]{1,9}")) {
                        try { return Integer.parseInt(num); } catch (NumberFormatException ignored) { }
                    }
                    return 0;
                }
            }
        }
        return 0;
    }

    public static JSONObject applySystemWhitelist(Context c) {
        if (!SU_LOCK.tryLock()) return busyResult(c);
        try {
            return applySystemWhitelistLocked(c);
        } finally {
            SU_LOCK.unlock();
        }
    }

    private static JSONObject applySystemWhitelistLocked(Context c) {
        return applySystemWhitelistLocked(c, SU_INTERACTIVE_TIMEOUT_MS);
    }

    private static JSONObject applySystemWhitelistLocked(Context c, long timeoutMs) {
        JSONObject res = new JSONObject();
        String pkg = validatePackageName(c.getPackageName());
        ExecResult r = shellRunner.runRoot(buildWhitelistShellScript(pkg), timeoutMs);
        int okCount = parseWhitelistOkCount(r.stdout);
        boolean ok = r.ok() && okCount > 0;
        if (ok) {
            prefs(c).edit().putBoolean("probed", true).putBoolean("rootGranted", true)
                    .putBoolean("suFound", true)
                    .putLong("whitelistAppliedAt", System.currentTimeMillis())
                    .putString("lastError", "").commit();
        } else if (r.ok()) {
            String err = "系统白名单未成功应用（0 项生效）";
            prefs(c).edit().putBoolean("probed", true)
                    .putString("lastError", err).commit();
            try { res.put("error", err); } catch (Throwable ignored) { }
        } else {
            String err = formatRootError(r, "系统白名单下发失败");
            prefs(c).edit().putBoolean("probed", true).putBoolean("rootGranted", false)
                    .putString("lastError", err).commit();
            try { res.put("error", err); } catch (Throwable ignored) { }
        }
        try {
            res.put("ok", ok);
            res.put("detail", r.stdout.trim());
            res.put("status", passiveStatus(c));
        } catch (Throwable ignored) { }
        return res;
    }

    public static JSONObject startWatchdog(Context c) {
        if (!SU_LOCK.tryLock()) return busyResult(c);
        try {
            return startWatchdogLocked(c);
        } finally {
            SU_LOCK.unlock();
        }
    }

    private static JSONObject startWatchdogLocked(Context c) {
        return startWatchdogLocked(c, SU_INTERACTIVE_TIMEOUT_MS);
    }

    private static JSONObject startWatchdogLocked(Context c, long timeoutMs) {
        JSONObject res = new JSONObject();
        if (!GatewayService.isGatewayEnabled(c)) {
            String err = "本地网关当前处于关闭状态，请先开启网关后再启动 Root 守护";
            prefs(c).edit().putString("lastError", err).commit();
            try {
                res.put("ok", false);
                res.put("error", err);
                res.put("status", passiveStatus(c));
            } catch (Throwable ignored) { }
            return res;
        }
        String pkg = validatePackageName(c.getPackageName());
        int uid = validateUid(Process.myUid());
        File dir = filesDir(c);
        String dirPath = validateFilesDirPath(dir.getAbsolutePath());
        String script;
        try {
            script = buildWatchdogScript(pkg, uid, dirPath);
            synchronized (DESIRED_LOCK) {
                GATEWAY_DESIRED_SEQ.incrementAndGet();
                prefs(c).edit().putBoolean("watchdogEnabled", true).commit();
                writeGatewayDesiredFile(dir, true);
                writeDesiredFile(dir, true);
            }
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", "准备守护状态失败：" + e.getMessage());
                res.put("status", passiveStatus(c));
            } catch (Throwable ignored) { }
            return res;
        }
        String launch = buildWatchdogLaunchScript(dirPath, script);
        ExecResult r = shellRunner.runRoot(launch, timeoutMs);
        boolean hasLivePid = parseLiveWatchdogPid(r.stdout) > 0;
        boolean ok = r.ok() && hasLivePid;
        if (ok) {
            prefs(c).edit().putBoolean("probed", true).putBoolean("rootGranted", true)
                    .putBoolean("suFound", true).putString("lastError", "")
                    .putInt(WATCHDOG_SCHEMA_PREF, WATCHDOG_SCHEMA).putBoolean("watchdogCleanupPending", false).commit();
        } else {
            String err = r.ok() && !hasLivePid
                    ? "Root 守护启动后未检测到存活进程（请确认设备支持 setsid/nohup 且网关已开启）"
                    : formatRootError(r, "启动 Root 守护进程失败");
            prefs(c).edit().putBoolean("watchdogEnabled", false).putString("lastError", err).commit();
            try { writeDesiredFile(dir, false); } catch (Throwable ignored) { }
            try { res.put("error", err); } catch (Throwable ignored) { }
        }
        try {
            res.put("ok", ok);
            res.put("status", passiveStatus(c));
        } catch (Throwable ignored) { }
        return res;
    }

    static String buildWatchdogLaunchScript(String dirPath, String script) {
        return buildWatchdogDeployScript(dirPath, script) + WATCHDOG_LAUNCH_SCRIPT;
    }

    static String buildWatchdogUpgradeScript(String dirPath, String script, boolean resume) {
        String deploy = buildWatchdogDeployScript(dirPath, script);
        if (!resume) return deploy + "rm -f '" + ROOT_PID_FILE + "' || exit 16\n"
                + "echo 'DEPLOYED=1'\n";
        // Recheck on the device after cleanup in case the gateway was just switched off.
        return deploy
                + "if [ \"$(cat '" + dirPath + "/" + DESIRED_FILE + "' 2>/dev/null)\" != 1 ]; then\n"
                + "  echo 'DEPLOYED=1'; exit 0\n"
                + "fi\n" + WATCHDOG_LAUNCH_SCRIPT;
    }

    private static String buildWatchdogDeployScript(String dirPath, String script) {
        String rootScriptPath = ROOT_SCRIPT_DIR + "/" + SCRIPT_NAME;
        return watchdogProcessScript(dirPath + "/" + SCRIPT_NAME) + STOP_WATCHDOGS_SCRIPT
                + "(mkdir -p '" + ROOT_SCRIPT_DIR + "' && chown 0:0 '" + ROOT_SCRIPT_DIR + "' && chmod 0700 '" + ROOT_SCRIPT_DIR + "') || exit 11\n"
                + "rm -f '" + rootScriptPath + ".tmp' 2>/dev/null || exit 12\n"
                + "cat <<'ALLIN_EOF_WD' > '" + rootScriptPath + ".tmp' || exit 12\n"
                + script
                + "ALLIN_EOF_WD\n"
                + "(chown 0:0 '" + rootScriptPath + ".tmp' && chmod 0700 '" + rootScriptPath + ".tmp' && mv -f '" + rootScriptPath + ".tmp' '" + rootScriptPath + "') || exit 13\n"
                + "stop_watchdogs || exit 16\n"
                + "rm -f '" + dirPath + "/" + SCRIPT_NAME + "' '" + dirPath + "/" + SCRIPT_NAME + ".tmp' '" + dirPath + "/" + PID_FILE + "' 2>/dev/null || true\n";
    }

    private static final String WATCHDOG_LAUNCH_SCRIPT =
                "if command -v setsid >/dev/null 2>&1; then\n"
                + "  (setsid /system/bin/sh \"$WATCHDOG_PATH\" </dev/null >/dev/null 2>&1 &)\n"
                + "else\n"
                + "  (nohup /system/bin/sh \"$WATCHDOG_PATH\" </dev/null >/dev/null 2>&1 &)\n"
                + "fi\n"
                + "I=0; while [ \"$I\" -lt 15 ]; do\n"
                + "  if [ -f '" + ROOT_PID_FILE + "' ] && [ ! -L '" + ROOT_PID_FILE + "' ]; then\n"
                + "    read -r WP < '" + ROOT_PID_FILE + "'\n"
                + "    if is_watchdog \"$WP\"; then echo \"WPID=$WP\"; exit 0; fi\n"
                + "  fi\n"
                + "  sleep 0.2; I=$((I + 1))\n"
                + "done\n"
                + "exit 17\n";

    static int parseLiveWatchdogPid(String stdout) {
        if (stdout == null || stdout.isEmpty()) return 0;
        for (String line : stdout.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("WPID=")) {
                String num = trimmed.substring(5).trim();
                if (num.matches("[1-9][0-9]{0,8}")) {
                    try { return Integer.parseInt(num); } catch (NumberFormatException ignored) { }
                }
            }
        }
        return 0;
    }

    public static JSONObject stopWatchdog(Context c) {
        if (!SU_LOCK.tryLock()) return busyResult(c);
        try {
            return stopWatchdogLocked(c);
        } finally {
            SU_LOCK.unlock();
        }
    }

    private static JSONObject stopWatchdogLocked(Context c) {
        JSONObject res = new JSONObject();
        File dir = filesDir(c);
        String dirPath = validateFilesDirPath(dir.getAbsolutePath());
        String pkg = validatePackageName(c.getPackageName());
        int uid = validateUid(Process.myUid());
        boolean desiredSaved = false;
        synchronized (DESIRED_LOCK) {
            GATEWAY_DESIRED_SEQ.incrementAndGet();
            prefs(c).edit().putBoolean("watchdogEnabled", false).commit();
            try {
                writeDesiredFile(dir, false);
                desiredSaved = true;
            } catch (IOException ignored) { }
        }
        String stopCmd = buildWatchdogStopScript(dirPath, uid);
        ExecResult r = shellRunner.runRoot(stopCmd, SU_CLEANUP_TIMEOUT_MS);
        boolean rootConfirmed = r.ok() && r.stdout.contains("STOPPED=1");
        boolean stopped = desiredSaved && rootConfirmed;
        if (rootConfirmed) markWatchdogStoppedState(dir, pkg);
        String error = !desiredSaved ? "未能保存 Root 守护停用状态"
                : !rootConfirmed ? "Root 守护已设为停用，但未能确认进程已清理。请检查 Root 授权后重试。" : "";
        prefs(c).edit().putString("lastError", error).putBoolean("watchdogCleanupPending", !stopped).commit();
        try {
            res.put("ok", stopped);
            res.put("rootConfirmed", rootConfirmed);
            if (!stopped) res.put("error", error);
            res.put("status", passiveStatus(c));
        } catch (Throwable ignored) { }
        return res;
    }

    static String buildWatchdogStopScript(String dirPath, int uid) {
        return watchdogProcessScript(dirPath + "/" + SCRIPT_NAME) + STOP_WATCHDOGS_SCRIPT
                + "stop_watchdogs || exit 16\n"
                + "rm -f '" + ROOT_PID_FILE + "' '" + dirPath + "/" + PID_FILE + "' 2>/dev/null || true\n"
                + "rm -f '" + dirPath + "/" + STATE_FILE + ".tmp.'* '" + dirPath + "/" + SCRIPT_NAME + "' 2>/dev/null || true\n"
                + "if [ -L '" + dirPath + "/" + STATE_FILE + "' ]; then rm -f '" + dirPath + "/" + STATE_FILE + "' 2>/dev/null || true;\n"
                + "elif [ -f '" + dirPath + "/" + STATE_FILE + "' ]; then chown -h " + uid + ":" + uid + " '" + dirPath + "/" + STATE_FILE + "' 2>/dev/null || chown " + uid + ":" + uid + " '" + dirPath + "/" + STATE_FILE + "' 2>/dev/null || true; fi\n"
                + "echo 'STOPPED=1'\n";
    }

    public static JSONObject installBootModule(Context c) {
        if (!SU_LOCK.tryLock()) return busyResult(c);
        try {
            return installBootModuleLocked(c);
        } finally {
            SU_LOCK.unlock();
        }
    }

    private static JSONObject installBootModuleLocked(Context c) {
        return installBootModuleLocked(c, SU_INTERACTIVE_TIMEOUT_MS);
    }

    private static JSONObject installBootModuleLocked(Context c, long timeoutMs) {
        JSONObject res = new JSONObject();
        String pkg = validatePackageName(c.getPackageName());
        int uid = validateUid(Process.myUid());
        File dir = filesDir(c);
        String dirPath = validateFilesDirPath(dir.getAbsolutePath());
        try { writeGatewayDesiredFile(dir, GatewayService.isGatewayEnabled(c)); } catch (Throwable ignored) { }
        String prop = buildBootModuleProp();
        String serviceSh = buildBootModuleServiceScript(pkg, uid, dirPath);
        String installCmd = "if [ ! -d /data/adb/modules ]; then echo 'NO_MODULES_DIR'; exit 20; fi\n"
                + "(mkdir -p '" + BOOT_MODULE_DIR + "' && chown 0:0 '" + BOOT_MODULE_DIR + "' && chmod 0755 '" + BOOT_MODULE_DIR + "') || exit 11\n"
                + "rm -f '" + BOOT_MODULE_DIR + "/module.prop.tmp' '" + BOOT_MODULE_DIR + "/service.sh.tmp' 2>/dev/null || true\n"
                + "cat <<'ALLIN_EOF_PROP' > '" + BOOT_MODULE_DIR + "/module.prop.tmp' || exit 12\n"
                + prop
                + "ALLIN_EOF_PROP\n"
                + "(chown 0:0 '" + BOOT_MODULE_DIR + "/module.prop.tmp' && chmod 0644 '" + BOOT_MODULE_DIR + "/module.prop.tmp' && mv -f '" + BOOT_MODULE_DIR + "/module.prop.tmp' '" + BOOT_MODULE_DIR + "/module.prop') || exit 13\n"
                + "cat <<'ALLIN_EOF_SVC' > '" + BOOT_MODULE_DIR + "/service.sh.tmp' || exit 14\n"
                + serviceSh
                + "ALLIN_EOF_SVC\n"
                + "(chown 0:0 '" + BOOT_MODULE_DIR + "/service.sh.tmp' && chmod 0755 '" + BOOT_MODULE_DIR + "/service.sh.tmp' && mv -f '" + BOOT_MODULE_DIR + "/service.sh.tmp' '" + BOOT_MODULE_DIR + "/service.sh') || exit 15\n"
                + "echo 'MODULE_INSTALLED=1'\n";
        ExecResult r = shellRunner.runRoot(installCmd, timeoutMs);
        boolean ok = r.ok() && r.stdout.contains("MODULE_INSTALLED=1");
        if (ok) {
            prefs(c).edit().putBoolean("probed", true).putBoolean("rootGranted", true)
                    .putBoolean("bootModuleInstalled", true).putString("lastError", "").commit();
        } else {
            String err = r.stdout.contains("NO_MODULES_DIR")
                    ? "未找到 /data/adb/modules 目录（仅 Magisk / KernelSU / APatch 支持开机模块）"
                    : formatRootError(r, "安装开机自启模块失败");
            prefs(c).edit().putString("lastError", err).commit();
            try { res.put("error", err); } catch (Throwable ignored) { }
        }
        try {
            res.put("ok", ok);
            res.put("status", passiveStatus(c));
        } catch (Throwable ignored) { }
        return res;
    }

    public static JSONObject removeBootModule(Context c) {
        if (!SU_LOCK.tryLock()) return busyResult(c);
        try {
            return removeBootModuleLocked(c);
        } finally {
            SU_LOCK.unlock();
        }
    }

    private static JSONObject removeBootModuleLocked(Context c) {
        JSONObject res = new JSONObject();
        String rmCmd = "rm -rf '" + BOOT_MODULE_DIR + "' && echo 'MODULE_REMOVED=1'\n";
        ExecResult r = shellRunner.runRoot(rmCmd, SU_CLEANUP_TIMEOUT_MS);
        boolean ok = r.ok() && r.stdout.contains("MODULE_REMOVED=1");
        if (ok) {
            prefs(c).edit().putBoolean("bootModuleInstalled", false).putString("lastError", "").commit();
        } else {
            String err = formatRootError(r, "卸载开机模块失败");
            prefs(c).edit().putString("lastError", err).commit();
            try { res.put("error", err); } catch (Throwable ignored) { }
        }
        try {
            res.put("ok", ok);
            res.put("status", passiveStatus(c));
        } catch (Throwable ignored) { }
        return res;
    }

    public static JSONObject applyAll(Context c) {
        if (!SU_LOCK.tryLock()) return busyResult(c);
        try {
            return applyAllLocked(c);
        } finally {
            SU_LOCK.unlock();
        }
    }

    private static JSONObject applyAllLocked(Context c) {
        JSONObject p = probeLocked(c);
        if (!p.optBoolean("ok", false)) return p;
        // Authorization already confirmed by probeLocked; use bounded step timeout so 4 steps stay under bridge limit.
        JSONObject w = applySystemWhitelistLocked(c, SU_CLEANUP_TIMEOUT_MS);
        if (!w.optBoolean("ok", false)) return w;
        JSONObject d = startWatchdogLocked(c, SU_CLEANUP_TIMEOUT_MS);
        if (!d.optBoolean("ok", false)) return d;
        // 开机模块仅在存在 /data/adb/modules 时尽力安装，失败不回滚档位 A/B
        JSONObject m = installBootModuleLocked(c, SU_CLEANUP_TIMEOUT_MS);
        boolean modOk = m.optBoolean("ok", false);
        if (!modOk && m.optString("error", "").contains("/data/adb/modules")) {
            prefs(c).edit().putString("lastError", "").commit();
        }
        JSONObject out = new JSONObject();
        try {
            out.put("ok", true);
            out.put("whitelistOk", true);
            out.put("watchdogOk", true);
            out.put("moduleOk", modOk);
            if (!modOk && m.has("error")) out.put("moduleNote", m.optString("error", ""));
            out.put("status", passiveStatus(c));
        } catch (Throwable ignored) { }
        return out;
    }

    static String buildOplusPowerControlCommand(String pkg) {
        String p = validatePackageName(pkg);
        return "am start --user current -n com.oplus.battery/com.oplus.powermanager.fuelgaue.PowerControlActivity"
                + " --es title 'All In' --es pkgName '" + p + "' --es drainType APP >/dev/null 2>&1";
    }

    /**
     * 仅当用户此前已授予 Root 权限时，在后台线程以固定白名单命令直达 ColorOS 耗电详情页；
     * 未获 Root 授权时直接返回 false（绝不触发 su 弹窗），命令失败自动回调 fallback。
     */
    static boolean openOplusPowerControlAsyncIfGranted(final Context c, final Runnable fallback) {
        if (c == null) return false;
        try {
            if (!prefs(c).getBoolean("rootGranted", false)) return false;
            final String cmd = buildOplusPowerControlCommand(c.getPackageName());
            new Thread(new Runnable() {
                @Override public void run() {
                    ExecResult r = shellRunner.runRoot(cmd, SU_QUICK_UI_TIMEOUT_MS);
                    if (!r.ok() && fallback != null) {
                        try { fallback.run(); } catch (Throwable ignored) { }
                    }
                }
            }, "allin-oem-open").start();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static JSONObject disableAll(Context c) {
        if (!SU_LOCK.tryLock()) return busyResult(c);
        try {
            return disableAllLocked(c);
        } finally {
            SU_LOCK.unlock();
        }
    }

    private static JSONObject disableAllLocked(Context c) {
        JSONObject stopRes = stopWatchdogLocked(c);
        boolean hadModule = prefs(c).getBoolean("bootModuleInstalled", false);
        JSONObject modRes = hadModule ? removeBootModuleLocked(c) : null;
        boolean stopOk = stopRes.optBoolean("ok", false);
        boolean modOk = !hadModule || (modRes != null && modRes.optBoolean("ok", false));
        boolean allOk = stopOk && modOk;
        JSONObject out = new JSONObject();
        try {
            out.put("ok", allOk);
            out.put("watchdogOk", stopOk);
            out.put("rootConfirmed", stopRes.optBoolean("rootConfirmed", false));
            out.put("moduleOk", modOk);
            out.put("moduleRemoved", hadModule && modOk);
            if (!allOk) {
                String err = "";
                if (modRes != null && modRes.has("error")) err = modRes.optString("error", "");
                if (err.isEmpty() && stopRes.has("error")) err = stopRes.optString("error", "");
                if (!err.isEmpty()) {
                    prefs(c).edit().putString("lastError", err).commit();
                    out.put("error", err);
                }
            }
            out.put("status", passiveStatus(c));
        } catch (Throwable ignored) { }
        return out;
    }

    private static boolean hasSuBinary() {
        String[] paths = {"/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
                "/vendor/bin/su", "/data/adb/ksu/bin/su", "/data/adb/ap/bin/su"};
        for (String p : paths) {
            try { if (new File(p).exists()) return true; } catch (Throwable ignored) { }
        }
        return false;
    }

    private static String formatRootError(ExecResult r, String fallback) {
        if (r == null) return fallback;
        if (r.timedOut) return "Root 操作超时，请确认授权管理器状态";
        String err = r.stderr.trim();
        if (!err.isEmpty()) {
            if (err.length() > 140) err = err.substring(0, 140) + "…";
            return fallback + "：" + err;
        }
        return fallback + "（exit=" + r.exitCode + "）";
    }

    private static ExecResult execSuDefault(String script, long timeoutMs) {
        // 优先尝试标准 su（Magisk / KernelSU / APatch 均支持 stdin 传脚本，避免命令行转义风险）
        ExecResult r = execProcess(new String[]{"su", "-mm"}, script, timeoutMs);
        String lowerErr = r.stderr == null ? "" : r.stderr.toLowerCase(java.util.Locale.ROOT);
        boolean hasAppOutput = r.stdout != null && !r.stdout.trim().isEmpty();
        if (!r.ok() && !r.timedOut && !hasAppOutput && (lowerErr.contains("invalid option") || lowerErr.contains("unknown")
                || lowerErr.contains("usage") || r.exitCode == 64 || r.exitCode == 2)) {
            r = execProcess(new String[]{"su"}, script, timeoutMs);
        }
        return r;
    }

    private static ExecResult execProcess(String[] cmd, String stdinScript, long timeoutMs) {
        java.lang.Process proc = null;
        Thread tOut = null;
        Thread tErr = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            proc = pb.start();
            final java.lang.Process pRef = proc;
            final ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
            final ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
            tOut = new Thread(() -> drainBounded(pRef.getInputStream(), outBuf, 32768), "su-out");
            tErr = new Thread(() -> drainBounded(pRef.getErrorStream(), errBuf, 16384), "su-err");
            tOut.setDaemon(true);
            tErr.setDaemon(true);
            tOut.start();
            tErr.start();
            try (OutputStream os = proc.getOutputStream()) {
                os.write((stdinScript + "\nexit\n").getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (Throwable ignored) { }
            // API 24-safe bounded wait (Process.waitFor(long, TimeUnit) and destroyForcibly() require API 26).
            final int[] exitHolder = new int[]{-1};
            final boolean[] doneHolder = new boolean[]{false};
            Thread waiter = new Thread(() -> {
                try {
                    exitHolder[0] = pRef.waitFor();
                    doneHolder[0] = true;
                } catch (InterruptedException ignored) { }
            }, "su-wait");
            waiter.setDaemon(true);
            waiter.start();
            try { waiter.join(Math.max(1L, timeoutMs)); } catch (InterruptedException ignored) { }
            if (!doneHolder[0]) {
                try { proc.destroy(); } catch (Throwable ignored) { }
                closeProcessStreams(proc);
                waiter.interrupt();
                try { tOut.join(200); } catch (InterruptedException ignored) { }
                try { tErr.join(200); } catch (InterruptedException ignored) { }
                return new ExecResult(-1, outBuf.toString("UTF-8"), errBuf.toString("UTF-8"), true);
            }
            try { tOut.join(500); } catch (InterruptedException ignored) { }
            try { tErr.join(500); } catch (InterruptedException ignored) { }
            return new ExecResult(exitHolder[0], outBuf.toString("UTF-8"), errBuf.toString("UTF-8"), false);
        } catch (Throwable t) {
            return new ExecResult(-1, "", t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage(), false);
        } finally {
            if (proc != null) {
                try { proc.destroy(); } catch (Throwable ignored) { }
                closeProcessStreams(proc);
            }
        }
    }

    private static void closeProcessStreams(java.lang.Process proc) {
        try { proc.getInputStream().close(); } catch (Throwable ignored) { }
        try { proc.getErrorStream().close(); } catch (Throwable ignored) { }
        try { proc.getOutputStream().close(); } catch (Throwable ignored) { }
    }

    private static void drainBounded(InputStream in, ByteArrayOutputStream dst, int maxBytes) {
        byte[] buf = new byte[1024];
        int total = 0;
        try {
            int n;
            while ((n = in.read(buf)) >= 0) {
                int take = Math.min(n, maxBytes - total);
                if (take > 0) {
                    dst.write(buf, 0, take);
                    total += take;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            try { in.close(); } catch (Throwable ignored) { }
        }
    }

    private static String readSmallText(File file, int maxBytes) {
        try (FileInputStream fis = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            drainBounded(fis, out, maxBytes);
            return out.toString("UTF-8");
        } catch (Throwable ignored) {
            return "";
        }
    }
}
