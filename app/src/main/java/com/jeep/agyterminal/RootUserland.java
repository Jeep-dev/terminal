package com.jeep.agyterminal;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Connects the standalone Terminal app to Antigravity's root Debian chroot via {@code su}.
 * Automatically resolves the active Antigravity userland (local or release) and caches it.
 */
final class RootUserland {
    private static final String HOST_PATH =
            "/system/bin:/system/xbin:/vendor/bin:/sbin:/debug_ramdisk:/data/adb/ksu/bin:/data/adb/ap/bin";
    private static final String CHROOT_EXEC = "chroot-exec.sh";
    private static final String PREF_BASE = "userland_base";
    private static final String PREF_UID = "userland_uid";
    private static final AtomicLong SESSION_SEQ = new AtomicLong(1L);

    /** Pure POSIX sh helpers (zero forks while watching; works in Android mksh, dash, and bash). */
    private static final String KILL_TREE_HELPERS =
            "read_stat() {\n"
            + "  _rs_pid=\"$1\"\n"
            + "  [ -r \"/proc/$_rs_pid/stat\" ] || return 1\n"
            + "  IFS= read -r _rs_line < \"/proc/$_rs_pid/stat\" 2>/dev/null || return 1\n"
            + "  _rs_rest=\"${_rs_line##*) }\"\n"
            + "  set -- $_rs_rest\n"
            + "  [ $# -ge 20 ] || return 1\n"
            + "  RS_STATE=\"$1\"\n"
            + "  RS_PPID=\"$2\"\n"
            + "  RS_SID=\"$4\"\n"
            + "  RS_START=\"${20}\"\n"
            + "  return 0\n"
            + "}\n"
            + "collect_tree() {\n"
            + "  _ct_root=\"$1\"; _ct_rstart=\"$2\"; _ct_rsid=\"$3\"; _ct_self=\"$4\"; _ct_owner=\"$5\"\n"
            + "  _ct_q=\"\"; _ct_seen=\" \"; TREE_PAIRS=\"\"\n"
            + "  if read_stat \"$_ct_root\" && [ \"$RS_START\" = \"$_ct_rstart\" ]; then\n"
            + "    _ct_q=\"$_ct_root\"; _ct_seen=\" $_ct_root \"; TREE_PAIRS=\"$_ct_root:$RS_START\"\n"
            + "  fi\n"
            + "  _ct_all=\"\"\n"
            + "  for _ct_d in /proc/[0-9]*; do\n"
            + "    _ct_p=\"${_ct_d#/proc/}\"\n"
            + "    [ \"$_ct_p\" -gt 1 ] 2>/dev/null || continue\n"
            + "    [ \"$_ct_p\" = \"$_ct_self\" ] && continue\n"
            + "    [ \"$_ct_p\" = \"$_ct_owner\" ] && continue\n"
            + "    if read_stat \"$_ct_p\"; then\n"
            + "      _ct_all=\"$_ct_all $_ct_p:$RS_PPID:$RS_SID:$RS_START\"\n"
            + "      if [ \"$_ct_rsid\" = \"$_ct_root\" ] && [ \"$_ct_rsid\" -gt 1 ] 2>/dev/null && [ \"$RS_SID\" = \"$_ct_rsid\" ]; then\n"
            + "        case \"$_ct_seen\" in\n"
            + "          *\" $_ct_p \"*) ;;\n"
            + "          *) _ct_q=\"$_ct_q $_ct_p\"; _ct_seen=\"$_ct_seen$_ct_p \"; TREE_PAIRS=\"$TREE_PAIRS $_ct_p:$RS_START\" ;;\n"
            + "        esac\n"
            + "      fi\n"
            + "    fi\n"
            + "  done\n"
            + "  while [ -n \"$_ct_q\" ]; do\n"
            + "    _ct_next=\"\"\n"
            + "    for _ct_cur in $_ct_q; do\n"
            + "      for _ct_e in $_ct_all; do\n"
            + "        _ct_ep=\"${_ct_e%%:*}\"\n"
            + "        _ct_r1=\"${_ct_e#*:}\"\n"
            + "        _ct_eppid=\"${_ct_r1%%:*}\"\n"
            + "        _ct_r2=\"${_ct_r1#*:}\"\n"
            + "        _ct_estart=\"${_ct_r2#*:}\"\n"
            + "        if [ \"$_ct_eppid\" = \"$_ct_cur\" ]; then\n"
            + "          case \"$_ct_seen\" in\n"
            + "            *\" $_ct_ep \"*) ;;\n"
            + "            *) _ct_next=\"$_ct_next $_ct_ep\"; _ct_seen=\"$_ct_seen$_ct_ep \"; TREE_PAIRS=\"$TREE_PAIRS $_ct_ep:$_ct_estart\" ;;\n"
            + "          esac\n"
            + "        fi\n"
            + "      done\n"
            + "    done\n"
            + "    _ct_q=\"$_ct_next\"\n"
            + "  done\n"
            + "}\n"
            + "sig_pairs() {\n"
            + "  _sp_sig=\"$1\"; _sp_pairs=\"$2\"; _sp_self=\"$3\"; _sp_owner=\"$4\"; SP_ALIVE=0\n"
            + "  for _sp_item in $_sp_pairs; do\n"
            + "    _sp_p=\"${_sp_item%%:*}\"; _sp_s=\"${_sp_item#*:}\"\n"
            + "    [ \"$_sp_p\" -gt 1 ] 2>/dev/null || continue\n"
            + "    [ \"$_sp_p\" = \"$_sp_self\" ] && continue\n"
            + "    [ \"$_sp_p\" = \"$_sp_owner\" ] && continue\n"
            + "    if read_stat \"$_sp_p\" && [ \"$RS_START\" = \"$_sp_s\" ] && [ \"$RS_STATE\" != \"Z\" ]; then\n"
            + "      if [ \"$_sp_sig\" = \"0\" ]; then\n"
            + "        SP_ALIVE=1\n"
            + "      else\n"
            + "        kill \"-$_sp_sig\" \"$_sp_p\" 2>/dev/null && SP_ALIVE=1 || true\n"
            + "      fi\n"
            + "    fi\n"
            + "  done\n"
            + "}\n"
            + "terminate_tree() {\n"
            + "  _tt_root=\"$1\"; _tt_rstart=\"$2\"; _tt_rsid=\"$3\"; _tt_self=\"$4\"; _tt_owner=\"$5\"\n"
            + "  collect_tree \"$_tt_root\" \"$_tt_rstart\" \"$_tt_rsid\" \"$_tt_self\" \"$_tt_owner\"\n"
            + "  _tt_orig=\"$TREE_PAIRS\"\n"
            + "  sig_pairs 15 \"$_tt_orig\" \"$_tt_self\" \"$_tt_owner\"\n"
            + "  if [ \"$SP_ALIVE\" = \"0\" ]; then return 0; fi\n"
            + "  _tt_i=0\n"
            + "  while [ \"$_tt_i\" -lt 5 ]; do\n"
            + "    sleep 0.1 2>/dev/null || sleep 1\n"
            + "    sig_pairs 0 \"$_tt_orig\" \"$_tt_self\" \"$_tt_owner\"\n"
            + "    [ \"$SP_ALIVE\" = \"0\" ] && break\n"
            + "    _tt_i=$((_tt_i + 1))\n"
            + "  done\n"
            + "  collect_tree \"$_tt_root\" \"$_tt_rstart\" \"$_tt_rsid\" \"$_tt_self\" \"$_tt_owner\"\n"
            + "  _tt_kill=\"$_tt_orig\"\n"
            + "  for _tt_item in $TREE_PAIRS; do\n"
            + "    case \" $_tt_kill \" in\n"
            + "      *\" $_tt_item \"*) ;;\n"
            + "      *) _tt_kill=\"$_tt_kill $_tt_item\" ;;\n"
            + "    esac\n"
            + "  done\n"
            + "  sig_pairs 9 \"$_tt_kill\" \"$_tt_self\" \"$_tt_owner\"\n"
            + "}\n"
            + "capture_chroot_ns() {\n"
            + "  _cn_pid=\"$1\"; _cn_host=\"$2\"; _cn_base=\"$3\"\n"
            + "  CAPTURED_NS=\"\"\n"
            + "  [ -n \"$_cn_host\" ] && [ -n \"$_cn_base\" ] || return 1\n"
            + "  _cn_root=$(readlink \"/proc/$_cn_pid/root\" 2>/dev/null || true)\n"
            + "  [ -n \"$_cn_root\" ] && [ \"$_cn_root\" != \"/\" ] || return 1\n"
            + "  _cn_ns=$(readlink \"/proc/$_cn_pid/ns/mnt\" 2>/dev/null || true)\n"
            + "  [ -n \"$_cn_ns\" ] || return 1\n"
            + "  [ \"$_cn_ns\" != \"$_cn_host\" ] && [ \"$_cn_ns\" != \"$_cn_base\" ] || return 1\n"
            + "  CAPTURED_NS=\"$_cn_ns\"\n"
            + "  return 0\n"
            + "}\n"
            + "reap_mount_ns() {\n"
            + "  _rm_ns=\"$1\"; _rm_host=\"$2\"; _rm_base=\"$3\"; _rm_self=\"$4\"; _rm_owner=\"$5\"\n"
            + "  [ -n \"$_rm_ns\" ] && [ -n \"$_rm_host\" ] && [ -n \"$_rm_base\" ] || return 0\n"
            + "  [ \"$_rm_ns\" != \"$_rm_host\" ] && [ \"$_rm_ns\" != \"$_rm_base\" ] || return 0\n"
            + "  _rm_strag=\"\"\n"
            + "  for _rm_d in /proc/[0-9]*; do\n"
            + "    _rm_p=\"${_rm_d#/proc/}\"\n"
            + "    [ \"$_rm_p\" -gt 1 ] 2>/dev/null || continue\n"
            + "    [ \"$_rm_p\" = \"$_rm_self\" ] && continue\n"
            + "    [ \"$_rm_p\" = \"$_rm_owner\" ] && continue\n"
            + "    [ \"$_rm_p\" = \"$PPID\" ] && continue\n"
            + "    _rm_pns=$(readlink \"$_rm_d/ns/mnt\" 2>/dev/null || true)\n"
            + "    [ -n \"$_rm_pns\" ] && [ \"$_rm_pns\" = \"$_rm_ns\" ] || continue\n"
            + "    _rm_strag=\"$_rm_strag $_rm_p\"\n"
            + "  done\n"
            + "  [ -n \"$_rm_strag\" ] || return 0\n"
            + "  for _rm_p in $_rm_strag; do kill -15 \"$_rm_p\" 2>/dev/null || true; done\n"
            + "  _rm_i=0\n"
            + "  while [ \"$_rm_i\" -lt 15 ] && [ -n \"$_rm_strag\" ]; do\n"
            + "    _rm_left=\"\"\n"
            + "    for _rm_p in $_rm_strag; do\n"
            + "      _rm_pns=$(readlink \"/proc/$_rm_p/ns/mnt\" 2>/dev/null || true)\n"
            + "      if [ -n \"$_rm_pns\" ] && [ \"$_rm_pns\" = \"$_rm_ns\" ]; then _rm_left=\"$_rm_left $_rm_p\"; fi\n"
            + "    done\n"
            + "    _rm_strag=\"$_rm_left\"\n"
            + "    [ -z \"$_rm_strag\" ] && break\n"
            + "    sleep 0.1 2>/dev/null || sleep 1\n"
            + "    _rm_i=$((_rm_i + 1))\n"
            + "  done\n"
            + "  for _rm_p in $_rm_strag; do kill -9 \"$_rm_p\" 2>/dev/null || true; done\n"
            + "}\n";

    static String killTreeHelpersForTest() { return KILL_TREE_HELPERS; }

    private static final String WATCHER_SCRIPT =
            "trap '' HUP INT QUIT TERM\n"
            + "OWNER_PID=\"$1\"; OWNER_START=\"$2\"; TARGET_PID=\"$3\"; TARGET_START=\"$4\"; TARGET_SID=\"$5\"; PIDFILE=\"$6\"\n"
            + "WATCH_PID=\"$$\"\n"
            + KILL_TREE_HELPERS
            + "HOST_NS=$(readlink /proc/1/ns/mnt 2>/dev/null || true)\n"
            + "BASE_NS=$(readlink /proc/self/ns/mnt 2>/dev/null || true)\n"
            + "TARGET_NS=\"\"\n"
            + "while :; do\n"
            + "  if ! read_stat \"$TARGET_PID\" || [ \"$RS_START\" != \"$TARGET_START\" ]; then\n"
            + "    [ -n \"$PIDFILE\" ] && rm -f \"$PIDFILE\" 2>/dev/null || true\n"
            + "    exit 0\n"
            + "  fi\n"
            + "  if [ -z \"$TARGET_NS\" ] && capture_chroot_ns \"$TARGET_PID\" \"$HOST_NS\" \"$BASE_NS\"; then\n"
            + "    TARGET_NS=\"$CAPTURED_NS\"\n"
            + "  fi\n"
            + "  if ! read_stat \"$OWNER_PID\" || [ \"$RS_START\" != \"$OWNER_START\" ]; then\n"
            + "    if [ -z \"$TARGET_NS\" ] && capture_chroot_ns \"$TARGET_PID\" \"$HOST_NS\" \"$BASE_NS\"; then\n"
            + "      TARGET_NS=\"$CAPTURED_NS\"\n"
            + "    fi\n"
            + "    terminate_tree \"$TARGET_PID\" \"$TARGET_START\" \"$TARGET_SID\" \"$WATCH_PID\" \"$OWNER_PID\"\n"
            + "    reap_mount_ns \"$TARGET_NS\" \"$HOST_NS\" \"$BASE_NS\" \"$WATCH_PID\" \"$OWNER_PID\"\n"
            + "    [ -n \"$PIDFILE\" ] && rm -f \"$PIDFILE\" 2>/dev/null || true\n"
            + "    exit 0\n"
            + "  fi\n"
            + "  sleep 1\n"
            + "done\n";

    static final class Target {
        final String base;
        final String rootfs;
        final String chrootExec;
        final int ownerUid;

        Target(String base, int ownerUid) {
            this.base = base;
            this.rootfs = new File(base, "rootfs").getPath();
            this.chrootExec = new File(base, CHROOT_EXEC).getPath();
            this.ownerUid = ownerUid;
        }
    }

    private final Context context;

    RootUserland(Context context) {
        this.context = context.getApplicationContext();
    }

    void rememberHint(String hintBase, int hintUid) {
        if (hintBase == null || hintBase.trim().isEmpty()) return;
        SharedPreferences.Editor ed = context.getSharedPreferences("app", Context.MODE_PRIVATE).edit();
        ed.putString(PREF_BASE, hintBase.trim());
        if (hintUid > 0) ed.putInt(PREF_UID, hintUid);
        ed.apply();
    }

    String workingDir() {
        File dir = context.getFilesDir();
        if (!dir.exists()) dir.mkdirs();
        return dir.getPath();
    }

    String[] env() {
        return new String[]{"PATH=" + HOST_PATH, "HOME=" + workingDir()};
    }

    Target resolve(String hintBase, int hintUid) throws IOException {
        if (!hasRoot()) {
            throw new IOException("未获得 Root 权限：请在 SukiSU / KernelSU 中授予「terminal」Root 权限");
        }
        SharedPreferences p = context.getSharedPreferences("app", Context.MODE_PRIVATE);
        LinkedHashSet<String> candidates = new LinkedHashSet<>();
        if (hintBase != null && !hintBase.trim().isEmpty()) candidates.add(hintBase.trim());
        String saved = p.getString(PREF_BASE, "");
        if (!saved.isEmpty()) candidates.add(saved);
        candidates.add("/data/user/0/com.jeep.antigravity.local/files");
        candidates.add("/data/user/0/com.jeep.antigravity/files");

        StringBuilder probe = new StringBuilder();
        for (String c : candidates) {
            String q = shellQuote(c);
            probe.append("if [ -f ").append(q).append("/").append(CHROOT_EXEC)
                    .append(" ] && [ -d ").append(q).append("/rootfs/bin ]; then ")
                    .append("echo ").append(q).append("; exit 0; fi; ");
        }
        probe.append("exit 1");

        String found = suCapture(probe.toString(), 6);
        if (found == null || found.trim().isEmpty()) {
            throw new IOException("未找到 Antigravity 运行环境：请先打开 Antigravity 完成初始化");
        }
        String base = found.trim();
        int uid = resolveOwnerUid(base, hintBase, hintUid, p.getInt(PREF_UID, -1));
        p.edit().putString(PREF_BASE, base).putInt(PREF_UID, uid).apply();
        return new Target(base, uid);
    }

    private int resolveOwnerUid(String base, String hintBase, int hintUid, int savedUid) {
        if (hintUid > 0 && base.equals(hintBase)) return hintUid;
        String pkg = null;
        if (base.contains("/com.jeep.antigravity.local/")) pkg = "com.jeep.antigravity.local";
        else if (base.contains("/com.jeep.antigravity/")) pkg = "com.jeep.antigravity";
        if (pkg != null) {
            try {
                return context.getPackageManager().getApplicationInfo(pkg, 0).uid;
            } catch (PackageManager.NameNotFoundException ignored) {
                // Fall through to stat / fallback uid.
            }
        }
        String statUid = suCapture("stat -c '%u' " + shellQuote(base) + " 2>/dev/null", 4);
        if (statUid != null) {
            try {
                int parsed = Integer.parseInt(statUid.trim());
                if (parsed > 0) return parsed;
            } catch (NumberFormatException ignored) {
            }
        }
        return savedUid > 0 ? savedUid : android.os.Process.myUid();
    }

    String newSessionPidFile(int slotId) {
        File dir = new File(workingDir(), ".pids");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "term-" + slotId + "-" + System.nanoTime() + "-" + SESSION_SEQ.getAndIncrement() + ".pid").getPath();
    }

    List<String> command(Target target, String... args) {
        return watchedCommand(target, -1, null, args);
    }

    List<String> watchedCommand(Target target, int ownerPid, String pidFile, String... args) {
        StringBuilder inner = new StringBuilder();
        inner.append("/system/bin/sh ")
                .append(shellQuote(target.chrootExec))
                .append(' ')
                .append(shellQuote(target.rootfs))
                .append(' ')
                .append(target.ownerUid);
        for (String a : args) inner.append(' ').append(shellQuote(a));
        String body = ownerPid > 1
                ? buildWatchedScript(inner.toString(), ownerPid, pidFile, "/system/bin/sh")
                : "exec " + inner;
        List<String> c = new ArrayList<>(3);
        c.add("/system/bin/sh");
        c.add("-c");
        c.add("exec su -c " + shellQuote(body));
        return c;
    }

    /**
     * Wraps {@code targetCmd} with a detached, zero-fork owner watcher that cleans up the entire
     * root process tree (session + descendants) whenever {@code ownerPid} exits or its starttime changes.
     */
    static String buildWatchedScript(String targetCmd, int ownerPid, String pidFile, String shellBin) {
        String sh = shellQuote(shellBin);
        String pf = shellQuote(pidFile != null ? pidFile : "");
        return "read_stat() {\n"
                + "  _rs_pid=\"$1\"\n"
                + "  [ -r \"/proc/$_rs_pid/stat\" ] || return 1\n"
                + "  IFS= read -r _rs_line < \"/proc/$_rs_pid/stat\" 2>/dev/null || return 1\n"
                + "  _rs_rest=\"${_rs_line##*) }\"\n"
                + "  set -- $_rs_rest\n"
                + "  [ $# -ge 20 ] || return 1\n"
                + "  RS_STATE=\"$1\"; RS_PPID=\"$2\"; RS_SID=\"$4\"; RS_START=\"${20}\"\n"
                + "  return 0\n"
                + "}\n"
                + "OPID=" + ownerPid + "\n"
                + "TPID=\"$$\"\n"
                + "PF=" + pf + "\n"
                + "if read_stat \"$OPID\"; then OSTART=\"$RS_START\"; else OSTART=\"\"; fi\n"
                + "if read_stat \"$TPID\"; then TSTART=\"$RS_START\"; TSID=\"$RS_SID\"; else TSTART=\"\"; TSID=\"\"; fi\n"
                + "if [ -n \"$PF\" ] && [ -n \"$TSTART\" ]; then\n"
                + "  mkdir -p \"${PF%/*}\" 2>/dev/null || true\n"
                + "  printf '%s %s %s %s\\n' \"$TPID\" \"$TSTART\" \"$TSID\" \"$OPID\" > \"$PF\" 2>/dev/null || true\n"
                + "  chmod 600 \"$PF\" 2>/dev/null || true\n"
                + "fi\n"
                + "if [ -n \"$OSTART\" ] && [ -n \"$TSTART\" ]; then\n"
                + "  SETSID=\"\"\n"
                + "  for _bb in /data/adb/ksu/bin/busybox /data/adb/ap/bin/busybox /data/adb/magisk/busybox; do\n"
                + "    if [ -x \"$_bb\" ]; then SETSID=\"$_bb setsid\"; break; fi\n"
                + "  done\n"
                + "  if [ -z \"$SETSID\" ] && command -v setsid >/dev/null 2>&1; then SETSID=\"setsid\"; fi\n"
                + "  ( $SETSID " + sh + " -c " + shellQuote(WATCHER_SCRIPT)
                + " _ \"$OPID\" \"$OSTART\" \"$TPID\" \"$TSTART\" \"$TSID\" \"$PF\" </dev/null >/dev/null 2>&1 & )\n"
                + "fi\n"
                + "exec " + targetCmd;
    }

    /** Kills the exact root session tree recorded in {@code pidFile} (safe against PID reuse). */
    static String buildKillByPidFileScript(String pidFile) {
        String pf = shellQuote(pidFile);
        return "PF=" + pf + "\n"
                + "[ -r \"$PF\" ] || exit 0\n"
                + "read -r TPID TSTART TSID OPID < \"$PF\" 2>/dev/null || exit 0\n"
                + "rm -f \"$PF\" 2>/dev/null || true\n"
                + "[ -n \"$TPID\" ] && [ -n \"$TSTART\" ] || exit 0\n"
                + KILL_TREE_HELPERS
                + "HOST_NS=$(readlink /proc/1/ns/mnt 2>/dev/null || true)\n"
                + "BASE_NS=$(readlink /proc/self/ns/mnt 2>/dev/null || true)\n"
                + "TARGET_NS=\"\"\n"
                + "if read_stat \"$TPID\" && [ \"$RS_START\" = \"$TSTART\" ] && capture_chroot_ns \"$TPID\" \"$HOST_NS\" \"$BASE_NS\"; then\n"
                + "  TARGET_NS=\"$CAPTURED_NS\"\n"
                + "fi\n"
                + "terminate_tree \"$TPID\" \"$TSTART\" \"${TSID:-0}\" \"$$\" \"${OPID:-0}\"\n"
                + "reap_mount_ns \"$TARGET_NS\" \"$HOST_NS\" \"$BASE_NS\" \"$$\" \"${OPID:-0}\"\n"
                + "true";
    }

    static boolean hasRoot() {
        String out = suCapture("id -u", 5);
        return out != null && "0".equals(out.trim());
    }

    static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    static String suCapture(String script, int timeoutSec) {
        Process p = null;
        int secs = Math.max(1, timeoutSec);
        String wrapped = "if command -v timeout >/dev/null 2>&1; then "
                + "exec timeout -k 2 " + secs + " /system/bin/sh -c " + shellQuote(script) + "; "
                + "else exec /system/bin/sh -c " + shellQuote(script) + "; fi";
        try {
            ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", "exec su -c " + shellQuote(wrapped));
            pb.environment().put("PATH", HOST_PATH);
            pb.redirectErrorStream(true);
            p = pb.start();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            Process proc = p;
            Thread reader = new Thread(() -> {
                try (InputStream in = proc.getInputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) >= 0) out.write(buf, 0, n);
                } catch (IOException ignored) {
                }
            }, "su-capture");
            reader.setDaemon(true);
            reader.start();
            if (!p.waitFor(secs + 2L, java.util.concurrent.TimeUnit.SECONDS)) {
                closeQuietly(p);
                p.destroyForcibly();
                return null;
            }
            reader.join(1000);
            return p.exitValue() == 0 ? out.toString("UTF-8") : null;
        } catch (IOException e) {
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } finally {
            if (p != null) {
                closeQuietly(p);
                if (p.isAlive()) p.destroyForcibly();
            }
        }
    }

    private static void closeQuietly(Process p) {
        try { p.getInputStream().close(); } catch (IOException ignored) {}
        try { p.getOutputStream().close(); } catch (IOException ignored) {}
        try { p.getErrorStream().close(); } catch (IOException ignored) {}
    }
}
