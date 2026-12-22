package com.jeep.agyterminal;

import org.junit.Assume;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RootUserlandTest {

    private static boolean hasProcStat() {
        return new File("/proc/self/stat").canRead() && new File("/bin/sh").canExecute();
    }

    private static void waitGone(long pid, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (!isAlive(pid)) return;
            Thread.sleep(80);
        }
    }

    private static boolean isAlive(long pid) {
        File stat = new File("/proc/" + pid + "/stat");
        if (!stat.exists()) return false;
        try {
            String line = new String(Files.readAllBytes(stat.toPath()), StandardCharsets.UTF_8);
            int idx = line.lastIndexOf(") ");
            if (idx < 0 || idx + 2 >= line.length()) return false;
            return line.charAt(idx + 2) != 'Z';
        } catch (Exception e) {
            return false;
        }
    }

    private static long readPid(File f, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (f.exists()) {
                String txt = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).trim();
                if (!txt.isEmpty()) return Long.parseLong(txt.split("\\s+")[0]);
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for pid in " + f);
    }

    private static Process startShell(String script) throws Exception {
        return new ProcessBuilder("/bin/sh", "-c", script).start();
    }

    private static Process startSleeper(File pidOut) throws Exception {
        return startShell("echo $$ > " + RootUserland.shellQuote(pidOut.getPath()) + "; exec sleep 30");
    }

    @Test
    public void ownerSigkillTerminatesEntireTreeIncludingSigtermIgnoringChild() throws Exception {
        Assume.assumeTrue(hasProcStat());
        File tmp = Files.createTempDirectory("agyterm-watch-test").toFile();
        File ownerPidFile = new File(tmp, "owner.pid");
        File pidFile = new File(tmp, "session.pid");
        File stubPidFile = new File(tmp, "stub.pid");

        Process owner = startSleeper(ownerPidFile);
        long ownerPid = readPid(ownerPidFile, 3000);
        Process target = null;
        try {
            String childCmd = "sh -c 'trap \"\" TERM; echo $$ > "
                    + RootUserland.shellQuote(stubPidFile.getPath())
                    + "; sleep 30' & exec sleep 30";
            // Run target in its own session via setsid to match su -c on Android.
            String targetScript = RootUserland.buildWatchedScript(childCmd, (int) ownerPid, pidFile.getPath(), "/bin/sh");
            target = new ProcessBuilder("setsid", "/bin/sh", "-c", targetScript).start();
            long targetPid = readPid(pidFile, 3000);
            long stubbornPid = readPid(stubPidFile, 3000);
            assertTrue(isAlive(targetPid));
            assertTrue(isAlive(stubbornPid));

            owner.destroyForcibly();
            owner.waitFor(2, TimeUnit.SECONDS);

            waitGone(targetPid, 5000);
            waitGone(stubbornPid, 5000);
            assertFalse("Target should be killed after owner SIGKILL", isAlive(targetPid));
            assertFalse("SIGTERM-ignoring child should be killed after owner SIGKILL", isAlive(stubbornPid));
            long deadline = System.currentTimeMillis() + 2000;
            while (pidFile.exists() && System.currentTimeMillis() < deadline) Thread.sleep(50);
            assertFalse("pidFile should be removed after cleanup", pidFile.exists());
        } finally {
            owner.destroyForcibly();
            if (target != null) target.destroyForcibly();
        }
    }

    @Test
    public void killByPidFileKillsOnlyTargetTreeAndRespectsStarttime() throws Exception {
        Assume.assumeTrue(hasProcStat());
        File tmp = Files.createTempDirectory("agyterm-killfile-test").toFile();
        File ownerPidFile = new File(tmp, "owner.pid");
        File innocentPidFile = new File(tmp, "innocent.pid");
        File pidFile = new File(tmp, "session.pid");
        File childPidFile = new File(tmp, "child.pid");

        Process owner = startSleeper(ownerPidFile);
        Process innocent = startSleeper(innocentPidFile);
        long ownerPid = readPid(ownerPidFile, 3000);
        long innocentPid = readPid(innocentPidFile, 3000);
        Process target = null;
        try {
            // 1. Stale starttime must NOT kill innocent process.
            File stale = new File(tmp, "stale.pid");
            Files.write(stale.toPath(),
                    (innocentPid + " 999999999999 " + innocentPid + " " + ownerPid + "\n")
                            .getBytes(StandardCharsets.UTF_8));
            Process staleKill = startShell(RootUserland.buildKillByPidFileScript(stale.getPath()));
            assertEquals(0, staleKill.waitFor(4, TimeUnit.SECONDS) ? staleKill.exitValue() : -1);
            assertTrue("Innocent process with mismatched starttime must survive", isAlive(innocentPid));
            assertFalse("Stale pidFile should be deleted", stale.exists());

            // 2. Real pidFile kills target + child while leaving owner alive.
            String targetCmd = "sleep 30 & echo $! > " + RootUserland.shellQuote(childPidFile.getPath()) + "; exec sleep 30";
            String script = RootUserland.buildWatchedScript(targetCmd, (int) ownerPid, pidFile.getPath(), "/bin/sh");
            target = new ProcessBuilder("setsid", "/bin/sh", "-c", script).start();
            long targetPid = readPid(pidFile, 3000);
            long childPid = readPid(childPidFile, 3000);
            assertTrue(isAlive(targetPid));
            assertTrue(isAlive(childPid));

            Process killer = startShell(RootUserland.buildKillByPidFileScript(pidFile.getPath()));
            assertEquals(0, killer.waitFor(4, TimeUnit.SECONDS) ? killer.exitValue() : -1);
            waitGone(targetPid, 4000);
            waitGone(childPid, 4000);
            assertFalse("Target should be killed", isAlive(targetPid));
            assertFalse("Child should be killed", isAlive(childPid));
            assertTrue("Owner must remain alive", isAlive(ownerPid));
            assertFalse("pidFile should be deleted", pidFile.exists());
        } finally {
            owner.destroyForcibly();
            innocent.destroyForcibly();
            if (target != null) target.destroyForcibly();
        }
    }

    @Test
    public void normalTargetExitCleansPidFileAndKeepsOwnerAlive() throws Exception {
        Assume.assumeTrue(hasProcStat());
        File tmp = Files.createTempDirectory("agyterm-exit-test").toFile();
        File ownerPidFile = new File(tmp, "owner.pid");
        File pidFile = new File(tmp, "session.pid");

        Process owner = startSleeper(ownerPidFile);
        long ownerPid = readPid(ownerPidFile, 3000);
        try {
            String script = RootUserland.buildWatchedScript("sleep 0.3", (int) ownerPid, pidFile.getPath(), "/bin/sh");
            Process target = new ProcessBuilder("setsid", "/bin/sh", "-c", script).start();
            assertTrue(target.waitFor(3, TimeUnit.SECONDS));
            long deadline = System.currentTimeMillis() + 3000;
            while (pidFile.exists() && System.currentTimeMillis() < deadline) Thread.sleep(80);
            assertFalse("Watcher should remove pidFile after normal target exit", pidFile.exists());
            assertTrue("Owner must remain alive after normal target exit", isAlive(ownerPid));
        } finally {
            owner.destroyForcibly();
        }
    }

    @Test
    public void mountNamespaceHelpersRefuseHostAndBaseNamespace() throws Exception {
        Assume.assumeTrue(hasProcStat());
        String script = RootUserland.killTreeHelpersForTest()
                + "HOST_NS=$(readlink /proc/1/ns/mnt 2>/dev/null || true)\n"
                + "BASE_NS=$(readlink /proc/self/ns/mnt 2>/dev/null || true)\n"
                + "if capture_chroot_ns \"$$\" \"$HOST_NS\" \"$BASE_NS\"; then exit 11; fi\n"
                + "if capture_chroot_ns 1 \"$HOST_NS\" \"$BASE_NS\"; then exit 12; fi\n"
                + "reap_mount_ns \"\" \"$HOST_NS\" \"$BASE_NS\" \"$$\" 0\n"
                + "reap_mount_ns \"$HOST_NS\" \"$HOST_NS\" \"$BASE_NS\" \"$$\" 0\n"
                + "reap_mount_ns \"$BASE_NS\" \"$HOST_NS\" \"$BASE_NS\" \"$$\" 0\n"
                + "echo OK\n";
        Process p = startShell(script);
        assertTrue(p.waitFor(4, TimeUnit.SECONDS));
        assertEquals(0, p.exitValue());
    }
}
