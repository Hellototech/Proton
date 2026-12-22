package proton.core;

import javax.swing.SwingUtilities;
import java.io.File;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;

/** Anti-brick self-healing, crash logger, and backup/rollback manager. */
public final class BootGuard {
    public static final int HEALTHY_CONFIRM_MS = 8000;
    public static final long MAX_CRASH_LOG_BYTES = 256L * 1024L;
    public static volatile File protonDirOverride = null;
    private static volatile boolean crashHandlerInstalled = false;
    private static volatile javax.swing.Timer healthyTimer = null;

    public interface MemoryToastCallback {
        void show(String title, String subtitle, int kind);
    }

    public interface ProactiveToastCallback {
        void show(String title, String detail, String actLabel, int severity, Runnable onAction);
    }

    public static volatile Runnable onRestartApp;
    public static volatile java.util.function.Consumer<String> onRestartAppWithArg;
    public static volatile MemoryToastCallback onMemoryToast;
    public static volatile ProactiveToastCallback onProactiveToast;

    private BootGuard() {}

    public static File protonDir() {
        if (protonDirOverride != null) return protonDirOverride;
        return new File(System.getProperty("user.home", "."), ".proton");
    }

    public static File backupLastGoodDir() {
        return new File(new File(protonDir(), "backup"), "last_good");
    }

    public static File backupMetaFile() {
        return new File(backupLastGoodDir(), "backup_meta.json");
    }

    public static File bootStateFile() {
        return new File(protonDir(), "boot_state.json");
    }

    public static File crashLogFile() {
        return new File(protonDir(), "crash.log");
    }

    private static void ensureDir(File d) {
        if (d != null && !d.isDirectory()) d.mkdirs();
    }

    public static synchronized void installCrashLogger() {
        installCrashHandler();
    }

    public static synchronized void installCrashHandler() {
        if (crashHandlerInstalled) return;
        crashHandlerInstalled = true;
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((th, ex) -> {
            logCrash(th != null ? th.getName() : "unknown", ex);
            if (prev != null) {
                try { prev.uncaughtException(th, ex); } catch (Throwable ignored) {}
            } else if (ex != null) {
                ex.printStackTrace(System.err);
            }
        });
    }

    public static synchronized void logCrash(String threadName, Throwable ex) {
        try {
            File f = crashLogFile();
            ensureDir(f.getParentFile());
            StringWriter sw = new StringWriter();
            PrintWriter pw = new PrintWriter(sw);
            pw.println("[" + java.time.Instant.now().toString() + "] [" + AppState.APP_VERSION + "] thread=" + threadName);
            if (ex != null) ex.printStackTrace(pw);
            pw.println("---");
            pw.flush();
            byte[] add = sw.toString().getBytes(StandardCharsets.UTF_8);
            if (f.isFile() && f.length() + add.length > MAX_CRASH_LOG_BYTES) {
                byte[] existing = Files.readAllBytes(f.toPath());
                int keep = (int) Math.min(existing.length, MAX_CRASH_LOG_BYTES / 2);
                int off = existing.length - keep;
                byte[] merged = new byte[keep + add.length];
                System.arraycopy(existing, off, merged, 0, keep);
                System.arraycopy(add, 0, merged, keep, add.length);
                Files.write(f.toPath(), merged);
            } else {
                Files.write(f.toPath(), add,
                        java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.APPEND);
            }
        } catch (Throwable ignored) {}
    }

    private static String jsonEsc(String s) {
        if (s == null) return "\"\"";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "").replace("\n", " ") + "\"";
    }

    private static String readStringField(String json, String key, String def) {
        if (json == null) return def;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + java.util.regex.Pattern.quote(key) + "\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
                .matcher(json);
        if (!m.find()) return def;
        return m.group(1).replace("\\\"", "\"").replace("\\\\", "\\");
    }

    private static boolean readBoolField(String json, String key, boolean def) {
        if (json == null) return def;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + java.util.regex.Pattern.quote(key) + "\"\\s*:\\s*(true|false)")
                .matcher(json);
        return m.find() ? "true".equals(m.group(1)) : def;
    }

    private static int readIntField(String json, String key, int def) {
        if (json == null) return def;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"" + java.util.regex.Pattern.quote(key) + "\"\\s*:\\s*(-?\\d+)")
                .matcher(json);
        if (!m.find()) return def;
        try { return Integer.parseInt(m.group(1)); } catch (Throwable ignored) { return def; }
    }

    private static void writeTextAtomic(File f, String txt) throws IOException {
        ensureDir(f.getParentFile());
        File tmp = new File(f.getPath() + ".tmp");
        Files.write(tmp.toPath(), txt.getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    public static synchronized void writeBootState(boolean pendingVerify, int attempts,
                                                   String prevVer, String newVer, String healedNotice) {
        try {
            String json = "{\n"
                    + "  \"pendingVerify\": " + pendingVerify + ",\n"
                    + "  \"attempts\": " + attempts + ",\n"
                    + "  \"prevVersion\": " + jsonEsc(prevVer) + ",\n"
                    + "  \"newVersion\": " + jsonEsc(newVer) + ",\n"
                    + "  \"healedNotice\": " + jsonEsc(healedNotice) + "\n"
                    + "}\n";
            writeTextAtomic(bootStateFile(), json);
        } catch (Throwable ignored) {}
    }

    public static synchronized boolean isPendingVerify() {
        try {
            File f = bootStateFile();
            if (!f.isFile()) return false;
            String raw = Files.readString(f.toPath(), StandardCharsets.UTF_8);
            return readBoolField(raw, "pendingVerify", false);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Copies live src/ and out/ (or classes) into ~/.proton/backup/last_good/. */
    public static synchronized boolean createBackupSnapshot(String currentVersion) {
        File appDir = UpdateKit.appDir();
        return createBackupSnapshot(appDir, UpdateKit.srcDir(appDir), UpdateKit.outDir(appDir), currentVersion);
    }

    public static synchronized boolean createBackupSnapshot(File appDir, File classesDir, String currentVersion) {
        return createBackupSnapshot(appDir, UpdateKit.srcDir(appDir), classesDir, currentVersion);
    }

    public static synchronized boolean createBackupSnapshot(File appDir, File liveSrcDir, File liveOutDir, String currentVersion) {
        return createBackupSnapshot(appDir, liveSrcDir, liveOutDir, null, currentVersion);
    }

    public static synchronized boolean createBackupSnapshot(File appDir, File liveSrcDir, File liveOutDir,
                                                            File liveClassesDir, String currentVersion) {
        try {
            File bdir = backupLastGoodDir();
            ensureDir(bdir);
            File[] stale = bdir.listFiles();
            if (stale != null) {
                for (File s : stale) {
                    if (s.isDirectory()) UpdateKit.deleteTree(s);
                    else if (s.getName().endsWith(".class") || s.getName().equals("main.java")
                            || s.getName().equals("backup_meta.json")) {
                        s.delete();
                    }
                }
            }
            if (liveSrcDir != null && liveSrcDir.isDirectory()) {
                File bakSrc = new File(bdir, "src");
                ensureDir(bakSrc);
                UpdateKit.copyTreeAll(liveSrcDir, bakSrc);
            }
            File legacySrc = new File(appDir, "main.java");
            if (legacySrc.isFile()) {
                UpdateKit.copyFile(legacySrc, new File(bdir, "main.java"));
            }
            File bakOut = new File(bdir, "out");
            ensureDir(bakOut);
            if (liveOutDir != null && liveOutDir.isDirectory()) {
                UpdateKit.copyTreeAll(liveOutDir, bakOut);
            }
            if (liveClassesDir != null && liveClassesDir.isDirectory()) {
                File bakCls = new File(bdir, "classes");
                ensureDir(bakCls);
                UpdateKit.copyTreeAll(liveClassesDir, bakCls);
            }
            String meta = "{\n"
                    + "  \"version\": " + jsonEsc(currentVersion == null ? AppState.APP_VERSION : currentVersion) + ",\n"
                    + "  \"timestamp\": " + jsonEsc(java.time.Instant.now().toString()) + ",\n"
                    + "  \"timestampMs\": " + System.currentTimeMillis() + "\n"
                    + "}\n";
            writeTextAtomic(backupMetaFile(), meta);
            return true;
        } catch (Throwable ex) {
            logCrash("boot-guard-backup", ex);
            return false;
        }
    }

    public static boolean hasBackup() {
        File bdir = backupLastGoodDir();
        if (!bdir.isDirectory()) return false;
        if (new File(new File(bdir, "out"), "proton" + File.separator + "Main.class").isFile()) return true;
        if (new File(new File(bdir, "src"), "proton" + File.separator + "Main.java").isFile()) return true;
        return new File(bdir, "main.java").isFile()
                || new File(bdir, "main.class").isFile()
                || new File(new File(bdir, "classes"), "main.class").isFile();
    }

    public static String backupVersion() {
        try {
            File mf = backupMetaFile();
            if (!mf.isFile()) return "";
            String raw = Files.readString(mf.toPath(), StandardCharsets.UTF_8);
            return readStringField(raw, "version", "");
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static synchronized void markPendingVerify(String prevVersion, String newVersion) {
        writeBootState(true, 0, prevVersion, newVersion, "");
    }

    public static synchronized boolean restoreBackupInto(File appDir, File classesDir) {
        return restoreBackupInto(appDir, UpdateKit.srcDir(appDir), classesDir);
    }

    public static synchronized boolean restoreBackupInto(File appDir, File liveSrcDir, File liveOutDir) {
        return restoreBackupInto(appDir, liveSrcDir, liveOutDir, new File(appDir, "classes"));
    }

    public static synchronized boolean restoreBackupInto(File appDir, File liveSrcDir, File liveOutDir, File liveClassesDir) {
        try {
            if (!hasBackup()) return false;
            File bdir = backupLastGoodDir();

            File bakSrc = new File(bdir, "src");
            if (bakSrc.isDirectory() && liveSrcDir != null) {
                UpdateKit.deleteTree(liveSrcDir);
                ensureDir(liveSrcDir);
                UpdateKit.copyTreeAll(bakSrc, liveSrcDir);
            } else {
                File bakJava = new File(bdir, "main.java");
                if (bakJava.isFile()) {
                    UpdateKit.copyFile(bakJava, new File(appDir, "main.java"));
                }
            }

            File bakOut = new File(bdir, "out");
            if (!bakOut.isDirectory()) {
                bakOut = new File(bdir, "classes").isDirectory() ? new File(bdir, "classes") : bdir;
            }
            if (liveOutDir != null && bakOut.isDirectory()) {
                UpdateKit.deleteTree(liveOutDir);
                ensureDir(liveOutDir);
                UpdateKit.copyTreeAll(bakOut, liveOutDir);
            }

            File bakCls = new File(bdir, "classes");
            if (liveClassesDir != null && (liveClassesDir.isDirectory() || bakCls.isDirectory())) {
                File clsSource = bakCls.isDirectory() ? bakCls : bakOut;
                if (clsSource.isDirectory()) {
                    UpdateKit.deleteTree(liveClassesDir);
                    ensureDir(liveClassesDir);
                    UpdateKit.copyTreeAll(clsSource, liveClassesDir);
                }
            }

            // Discard pending commit on rollback so next check knows the update did not stick
            try {
                File pending = UpdateKit.pendingCommitFile();
                if (pending.isFile()) pending.delete();
            } catch (Throwable ignored) {}
            return true;
        } catch (Throwable ex) {
            logCrash("boot-guard-restore", ex);
            return false;
        }
    }

    /** Called at startup before SingleInstanceLock. Returns true if it auto-healed & relaunched. */
    public static synchronized boolean onStartup() {
        return checkAndHealBeforeBoot(AppState.startInTray);
    }

    /** Called at startup before SingleInstanceLock. Returns true if it auto-healed & relaunched. */
    public static synchronized boolean checkAndHealBeforeBoot(boolean trayFlag) {
        File appDir = UpdateKit.appDir();
        return checkAndHealBeforeBoot(appDir, UpdateKit.srcDir(appDir), new File(appDir, "out"), trayFlag, true);
    }

    public static synchronized boolean checkAndHealBeforeBoot(File appDir, File classesDir, boolean trayFlag, boolean doRelaunch) {
        return checkAndHealBeforeBoot(appDir, UpdateKit.srcDir(appDir), classesDir, trayFlag, doRelaunch);
    }

    public static synchronized boolean checkAndHealBeforeBoot(File appDir, File liveSrcDir, File liveOutDir, boolean trayFlag, boolean doRelaunch) {
        try {
            File sf = bootStateFile();
            if (!sf.isFile()) return false;
            String raw = Files.readString(sf.toPath(), StandardCharsets.UTF_8);
            boolean pending = readBoolField(raw, "pendingVerify", false);
            if (!pending) return false;
            int attempts = readIntField(raw, "attempts", 0);
            String prevVer = readStringField(raw, "prevVersion", "");
            String newVer = readStringField(raw, "newVersion", "");
            if (attempts >= 2) {
                boolean restored = restoreBackupInto(appDir, liveSrcDir, liveOutDir);
                String targetVer = !prevVer.isEmpty() ? prevVer : backupVersion();
                if (targetVer.isEmpty()) targetVer = "previous version";
                writeBootState(false, 0, prevVer, newVer, restored ? targetVer : "");
                if (restored) {
                    System.err.println("[proton] boot-guard: auto-healed unstable update (" + newVer + " -> " + targetVer + ")");
                    if (doRelaunch) {
                        java.util.function.Consumer<String> cb = onRestartAppWithArg;
                        if (cb != null) cb.accept(trayFlag ? "--tray" : null);
                        return true;
                    }
                    return true;
                }
                return false;
            }
            writeBootState(true, attempts + 1, prevVer, newVer, "");
        } catch (Throwable ex) {
            logCrash("boot-guard-check", ex);
        }
        return false;
    }

    public static synchronized void confirmHealthyNow() {
        try {
            File sf = bootStateFile();
            if (!sf.isFile()) return;
            String raw = Files.readString(sf.toPath(), StandardCharsets.UTF_8);
            if (!readBoolField(raw, "pendingVerify", false)) return;
            String prevVer = readStringField(raw, "prevVersion", "");
            String newVer = readStringField(raw, "newVersion", "");
            String notice = readStringField(raw, "healedNotice", "");
            writeBootState(false, 0, prevVer, newVer, notice);

            // Promote pending_commit.txt -> installed_commit.txt after 8s clean uptime
            File pending = UpdateKit.pendingCommitFile();
            if (pending.isFile()) {
                String sha = Files.readString(pending.toPath(), StandardCharsets.UTF_8).trim();
                if (!sha.isEmpty()) {
                    File installed = UpdateKit.installedCommitFile();
                    ensureDir(installed.getParentFile());
                    Files.move(pending.toPath(), installed.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    AppState.Prefs.setString("update.commit", sha);
                    System.out.println("[proton] boot-guard: promoted installed_commit="
                            + (sha.length() > 7 ? sha.substring(0, 7) : sha));
                } else {
                    pending.delete();
                }
            }
            System.out.println("[proton] boot-guard: build verified healthy (pendingVerify=false)");
        } catch (Throwable ignored) {}
    }

    public static void markHealthy() {
        scheduleHealthyConfirm();
    }

    public static void scheduleHealthyConfirm() {
        try {
            if (!isPendingVerify()) return;
            if (healthyTimer != null) healthyTimer.stop();
            healthyTimer = new javax.swing.Timer(HEALTHY_CONFIRM_MS, e -> {
                confirmHealthyNow();
                if (healthyTimer != null) healthyTimer.stop();
            });
            healthyTimer.setRepeats(false);
            healthyTimer.start();
        } catch (Throwable ignored) {}
    }

    public static synchronized String consumeHealedNotice() {
        try {
            File sf = bootStateFile();
            if (!sf.isFile()) return "";
            String raw = Files.readString(sf.toPath(), StandardCharsets.UTF_8);
            String notice = readStringField(raw, "healedNotice", "");
            if (notice.isEmpty()) return "";
            boolean pending = readBoolField(raw, "pendingVerify", false);
            int attempts = readIntField(raw, "attempts", 0);
            String prevVer = readStringField(raw, "prevVersion", "");
            String newVer = readStringField(raw, "newVersion", "");
            writeBootState(pending, attempts, prevVer, newVer, "");
            return notice;
        } catch (Throwable ignored) {
            return "";
        }
    }

    public static void rollbackNowAsync() {
        Thread th = new Thread(() -> {
            if (!hasBackup()) return;
            String targetVer = backupVersion();
            if (targetVer.isEmpty()) targetVer = "previous version";
            File appDir = UpdateKit.appDir();
            boolean ok = restoreBackupInto(appDir, UpdateKit.srcDir(appDir), new File(appDir, "out"), new File(appDir, "classes"));
            if (ok) {
                writeBootState(false, 0, targetVer, AppState.APP_VERSION, targetVer);
                MemoryToastCallback mt = onMemoryToast;
                if (mt != null) mt.show("Rolling back PROTON", "Restoring " + targetVer + " \u00B7 restarting\u2026", 0);
                try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
                Runnable restart = onRestartApp;
                if (restart != null) SwingUtilities.invokeLater(restart);
            } else {
                ProactiveToastCallback pt = onProactiveToast;
                if (pt != null) pt.show("Rollback Failed", "Could not restore backup files.", null, 2, null);
            }
        }, "proton-rollback");
        th.setDaemon(true);
        th.start();
    }
}
