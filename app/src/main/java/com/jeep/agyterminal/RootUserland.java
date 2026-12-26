package com.jeep.agyterminal;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Manages root shell sessions (Android host shell by default, plus optional Debian chroot
 * and DroidSpaces Arch container entry) with race-free process-tree and mount-namespace cleanup.
 */
final class RootUserland {
    private static final String HOST_PATH =
            "/data/local/bin:/data/local/Droidspaces/bin:/system/bin:/system/xbin:/vendor/bin:/sbin:/debug_ramdisk:/data/adb/ksu/bin:/data/adb/ap/bin";
    private static final String CHROOT_EXEC = "chroot-exec.sh";
    private static final String PREF_BASE = "userland_base";
    private static final String PREF_UID = "userland_uid";
    private static final String HOST_SHRC = "/data/local/bin/host-shrc";
    private static final String ARCH_SCRIPT = "/data/local/bin/arch";
    private static final String DEB_SCRIPT = "/data/local/bin/deb";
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
            + "  if read_stat \"$_ct_root\"; then\n"
            + "    [ \"$RS_START\" = \"$_ct_rstart\" ] || return 0\n"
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
            + "  if read_stat \"$_ct_root\" && [ \"$RS_START\" != \"$_ct_rstart\" ]; then TREE_PAIRS=\"\"; return 0; fi\n"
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
            + "  [ \"$(readlink /proc/$$/fd/9 2>/dev/null)\" = \"$_rm_ns\" ] || return 0\n"
            + "  _rm_strag=\"\"\n"
            + "  for _rm_d in /proc/[0-9]*; do\n"
            + "    _rm_p=\"${_rm_d#/proc/}\"\n"
            + "    [ \"$_rm_p\" -gt 1 ] 2>/dev/null || continue\n"
            + "    [ \"$_rm_p\" = \"$_rm_self\" ] && continue\n"
            + "    [ \"$_rm_p\" = \"$_rm_owner\" ] && continue\n"
            + "    [ \"$_rm_p\" = \"$PPID\" ] && continue\n"
            + "    [ \"$_rm_d/ns/mnt\" -ef \"/proc/$$/fd/9\" ] || continue\n"
            + "    _rm_strag=\"$_rm_strag $_rm_p\"\n"
            + "  done\n"
            + "  for _rm_p in $_rm_strag; do\n"
            + "    [ \"/proc/$_rm_p/ns/mnt\" -ef \"/proc/$$/fd/9\" ] && kill -15 \"$_rm_p\" 2>/dev/null || true\n"
            + "  done\n"
            + "  _rm_i=0\n"
            + "  while [ \"$_rm_i\" -lt 15 ] && [ -n \"$_rm_strag\" ]; do\n"
            + "    _rm_left=\"\"\n"
            + "    for _rm_p in $_rm_strag; do\n"
            + "      if [ \"/proc/$_rm_p/ns/mnt\" -ef \"/proc/$$/fd/9\" ]; then _rm_left=\"$_rm_left $_rm_p\"; fi\n"
            + "    done\n"
            + "    _rm_strag=\"$_rm_left\"\n"
            + "    [ -z \"$_rm_strag\" ] && break\n"
            + "    sleep 0.1 2>/dev/null || sleep 1\n"
            + "    _rm_i=$((_rm_i + 1))\n"
            + "  done\n"
            + "  for _rm_p in $_rm_strag; do\n"
            + "    [ \"/proc/$_rm_p/ns/mnt\" -ef \"/proc/$$/fd/9\" ] && kill -9 \"$_rm_p\" 2>/dev/null || true\n"
            + "  done\n"
            + "}\n";

    private static final String SESSION_CLEANUP =
            KILL_TREE_HELPERS
            + "HOST_NS=$(readlink /proc/1/ns/mnt 2>/dev/null || true)\n"
            + "BASE_NS=$(readlink /proc/self/ns/mnt 2>/dev/null || true)\n"
            + "target_alive() {\n"
            + "  read_stat \"$TARGET_PID\" && [ \"$RS_START\" = \"$TARGET_START\" ] && [ \"$RS_STATE\" != Z ]\n"
            + "}\n"
            + "owner_alive() {\n"
            + "  read_stat \"$OWNER_PID\" && [ \"$RS_START\" = \"$OWNER_START\" ] && [ \"$RS_STATE\" != Z ]\n"
            + "}\n"
            + "cleanup_tree() {\n"
            + "  terminate_tree \"$TARGET_PID\" \"$TARGET_START\" \"$TARGET_SID\" \"$$\" \"$OWNER_PID\"\n"
            + "}\n"
            + "cleanup_in_ns() {\n"
            + "  [ \"$(readlink /proc/$$/fd/9 2>/dev/null)\" = \"$CAPTURED_NS\" ] && target_alive || return 1\n"
            + "  if [ \"$1\" = watch ]; then\n"
            + "    while target_alive && owner_alive; do sleep 1; done\n"
            + "  fi\n"
            + "  cleanup_tree\n"
            + "  reap_mount_ns \"$CAPTURED_NS\" \"$HOST_NS\" \"$BASE_NS\" \"$$\" \"$OWNER_PID\"\n"
            + "  return 0\n"
            + "}\n"
            + "cleanup_session() {\n"
            + "  while target_alive; do\n"
            + "    if capture_chroot_ns \"$TARGET_PID\" \"$HOST_NS\" \"$BASE_NS\"; then\n"
            + "      cleanup_in_ns \"$1\" 9<\"/proc/$TARGET_PID/ns/mnt\" && return 0\n"
            + "    fi\n"
            + "    [ \"$1\" = watch ] && owner_alive || break\n"
            + "    sleep 1\n"
            + "  done\n"
            + "  cleanup_tree\n"
            + "}\n";

    private static final String WATCHER_SCRIPT =
            "trap '' HUP INT QUIT TERM\n"
            + "OWNER_PID=\"$1\"; OWNER_START=\"$2\"; TARGET_PID=\"$3\"; TARGET_START=\"$4\"; TARGET_SID=\"$5\"; PIDFILE=\"$6\"\n"
            + SESSION_CLEANUP
            + "cleanup_session watch\n"
            + "[ -n \"$PIDFILE\" ] && rm -f \"$PIDFILE\" 2>/dev/null || true\n";

    static String killTreeHelpersForTest() { return KILL_TREE_HELPERS; }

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

    private LinkedHashMap<String, Target> installedTargets() {
        LinkedHashMap<String, Target> installed = new LinkedHashMap<>();
        String[] pkgs = {
                "com.jeep.antigravity.local",
                "com.jeep.antigravity",
                "com.jeep.codex",
                "com.jeep.codex.local"
        };
        for (String pkg : pkgs) {
            try {
                ApplicationInfo info = context.getPackageManager().getApplicationInfo(pkg, 0);
                if (info.dataDir != null && info.uid > 0) {
                    String base = new File(info.dataDir, "files").getPath();
                    installed.put(base, new Target(base, info.uid));
                }
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        }
        return installed;
    }

    void rememberHint(String hintBase) {
        if (hintBase == null) return;
        Target target = installedTargets().get(hintBase.trim());
        if (target != null) saveTarget(target);
    }

    private void saveTarget(Target target) {
        context.getSharedPreferences("app", Context.MODE_PRIVATE)
                .edit()
                .putString(PREF_BASE, target.base)
                .putInt(PREF_UID, target.ownerUid)
                .apply();
    }

    String workingDir() {
        File dir = context.getFilesDir();
        if (!dir.exists()) dir.mkdirs();
        return dir.getPath();
    }

    String[] env() {
        return new String[]{
                "PATH=" + HOST_PATH,
                "HOME=/data/local/tmp",
                "TERM=xterm-256color"
        };
    }

    static String buildProbe(LinkedHashMap<String, Target> installed, String hint, String saved) {
        LinkedHashSet<Target> candidates = new LinkedHashSet<>();
        if (hint != null && installed.containsKey(hint.trim())) {
            candidates.add(installed.get(hint.trim()));
        }
        if (installed.containsKey(saved)) {
            candidates.add(installed.get(saved));
        }
        candidates.addAll(installed.values());
        StringBuilder probe = new StringBuilder();
        for (Target candidate : candidates) {
            String q = shellQuote(candidate.base);
            probe.append("if [ -f ").append(q).append("/").append(CHROOT_EXEC)
                    .append(" ] && [ -x ").append(q).append("/rootfs/bin/bash ]")
                    .append(" && [ -x ").append(q).append("/rootfs/usr/bin/env ]; then ")
                    .append("printf '%s\\n' ").append(q).append("; exit 0; fi; ");
        }
        return probe.append("exit 1").toString();
    }

    void requireRoot() throws IOException {
        if (!hasRoot()) {
            throw new IOException("未获得 Root 权限：请在 SukiSU / KernelSU 中授予「terminal」Root 权限");
        }
    }

    Target resolve(String hintBase) throws IOException {
        requireRoot();
        LinkedHashMap<String, Target> installed = installedTargets();
        SharedPreferences p = context.getSharedPreferences("app", Context.MODE_PRIVATE);
        String probe = buildProbe(installed, hintBase, p.getString(PREF_BASE, ""));
        String found = suCapture(probe, 6);
        Target target = found == null ? null : installed.get(found.trim());
        if (target == null) {
            throw new IOException("未找到可用的 Debian 环境：请先在 Antigravity 或 Codex 中完成初始化");
        }
        saveTarget(target);
        return target;
    }

    String newSessionPidFile(int slotId) {
        File dir = new File(workingDir(), ".pids");
        if (!dir.exists()) dir.mkdirs();
        return new File(dir, "term-" + slotId + "-" + System.nanoTime() + "-" + SESSION_SEQ.getAndIncrement() + ".pid").getPath();
    }

    /** Launches an interactive Android host root shell with /data/local/bin in PATH (deb / arch commands ready). */
    List<String> hostShellCommand(int ownerPid, String pidFile) {
        String inner = "export PATH=" + shellQuote(HOST_PATH)
                + " HOME=/data/local/tmp TERM=xterm-256color"
                + " ENV=" + shellQuote(HOST_SHRC) + "\n"
                + "cd /data/local/tmp 2>/dev/null || cd /\n"
                + "exec /system/bin/sh -i";
        return wrapSuWatched(inner, ownerPid, pidFile);
    }

    /** Launches into the Debian chroot, preferring user-editable /data/local/bin/deb if present. */
    List<String> debianShellCommand(String hintBase, int ownerPid, String pidFile) throws IOException {
        requireRoot();
        String hasScript = suCapture("[ -x " + shellQuote(DEB_SCRIPT) + " ] && echo ok", 3);
        if (hasScript != null && "ok".equals(hasScript.trim())) {
            String inner = "export PATH=" + shellQuote(HOST_PATH)
                    + " HOME=/data/local/tmp TERM=xterm-256color\n"
                    + "exec " + shellQuote(DEB_SCRIPT);
            return wrapSuWatched(inner, ownerPid, pidFile);
        }
        Target target = resolve(hintBase);
        return watchedCommand(target, ownerPid, pidFile, "/bin/bash", "-l");
    }

    /** Launches directly into the DroidSpaces Arch container (auto-starting it if stopped). */
    List<String> archShellCommand(int ownerPid, String pidFile) {
        String inner = "export PATH=" + shellQuote(HOST_PATH)
                + " HOME=/data/local/tmp TERM=xterm-256color\n"
                + "if [ -x " + shellQuote(ARCH_SCRIPT) + " ]; then exec " + shellQuote(ARCH_SCRIPT) + "; "
                + "else exec /data/local/Droidspaces/bin/droidspaces --name=arch enter; fi";
        return wrapSuWatched(inner, ownerPid, pidFile);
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
        return wrapSuWatched("exec " + inner, ownerPid, pidFile);
    }

    private List<String> wrapSuWatched(String execBody, int ownerPid, String pidFile) {
        String body = ownerPid > 1
                ? buildWatchedBlock(execBody, ownerPid, pidFile, "/system/bin/sh")
                : execBody;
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
        return buildWatchedBlock("exec " + targetCmd, ownerPid, pidFile, shellBin);
    }

    private static String buildWatchedBlock(String execBlock, int ownerPid, String pidFile, String shellBin) {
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
                + execBlock;
    }

    /** Kills the exact root session tree recorded in {@code pidFile} (safe against PID reuse). */
    static String buildKillByPidFileScript(String pidFile) {
        String pf = shellQuote(pidFile);
        return "PF=" + pf + "\n"
                + "[ -r \"$PF\" ] || exit 0\n"
                + "read -r TARGET_PID TARGET_START TARGET_SID OWNER_PID < \"$PF\" 2>/dev/null || exit 0\n"
                + "rm -f \"$PF\" 2>/dev/null || true\n"
                + "[ \"$TARGET_PID\" -gt 1 ] 2>/dev/null && [ -n \"$TARGET_START\" ] || exit 0\n"
                + SESSION_CLEANUP
                + "target_alive && [ \"$RS_SID\" = \"$TARGET_SID\" ] || exit 0\n"
                + "cleanup_session now\n"
                + "true\n";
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
            if (!p.waitFor(secs + 2L, TimeUnit.SECONDS)) {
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
