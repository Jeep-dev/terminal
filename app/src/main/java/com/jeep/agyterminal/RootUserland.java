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

    List<String> command(Target target, String... args) {
        StringBuilder inner = new StringBuilder();
        inner.append("/system/bin/sh ")
                .append(shellQuote(target.chrootExec))
                .append(' ')
                .append(shellQuote(target.rootfs))
                .append(' ')
                .append(target.ownerUid);
        for (String a : args) inner.append(' ').append(shellQuote(a));
        List<String> c = new ArrayList<>(3);
        c.add("/system/bin/sh");
        c.add("-c");
        c.add("exec su -c " + shellQuote(inner.toString()));
        return c;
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
