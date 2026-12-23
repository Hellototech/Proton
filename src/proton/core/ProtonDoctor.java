package proton.core;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Self-healing system and update maintenance engine for PROTON.
 * Diagnoses and automatically repairs classpath shadowing, source-vs-runtime version
 * drift, stale commit markers, orphaned update stages, corrupted config/memory JSON,
 * and compiler/GitHub update reachability using strictly {@code java.base} and {@code java.desktop}.
 */
public final class ProtonDoctor {

    public enum CheckStatus { OK, FIXED, WARN, FAIL }

    public record CheckItem(String name, CheckStatus status, String detail) {}

    public record DoctorReport(List<CheckItem> items, boolean repairedAnything, boolean restartRecommended) {}

    private static final Pattern APP_VERSION_RX = Pattern.compile("APP_VERSION\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern SEMVER_RX = Pattern.compile("v?(\\d+)\\.(\\d+)(?:\\.(\\d+))?");
    private static final String GITHUB_HEALTH_URL = UpdateKit.COMMITS_API;
    private static final int NETWORK_TIMEOUT_MS = 4000;

    private ProtonDoctor() {}

    /**
     * Runs all 6 concrete health checks (and repairs when {@code autoFix == true}).
     */
    public static DoctorReport diagnoseAndRepair(boolean autoFix, boolean checkNetwork) {
        List<CheckItem> items = new ArrayList<>(6);
        boolean repaired = false;
        boolean restart = false;

        // 1. Classpath parity (app\out vs app\classes)
        CheckItem parity = checkClasspathParity(autoFix);
        items.add(parity);
        if (parity.status() == CheckStatus.FIXED) {
            repaired = true;
            if (parity.detail().contains("-> out")) restart = true;
        }

        // 2. Source-vs-runtime version drift
        CheckItem versionDrift = checkSourceVsRuntimeVersion(autoFix);
        items.add(versionDrift);
        if (versionDrift.status() == CheckStatus.FIXED) {
            repaired = true;
            restart = true;
        }

        // 3. Commit marker consistency (prevent false "Up to date.")
        CheckItem commit = checkCommitMarkers(autoFix);
        items.add(commit);
        if (commit.status() == CheckStatus.FIXED) {
            repaired = true;
        }

        // 4. Update stage & BootGuard hygiene
        CheckItem hygiene = checkStageAndBootGuard(autoFix);
        items.add(hygiene);
        if (hygiene.status() == CheckStatus.FIXED) {
            repaired = true;
        }

        // 5. Config & memory integrity + write permissions
        CheckItem config = checkConfigAndMemoryIntegrity(autoFix);
        items.add(config);
        if (config.status() == CheckStatus.FIXED) {
            repaired = true;
        }

        // 6. Compiler & GitHub update reachability
        CheckItem env = checkCompilerAndGitHub(checkNetwork);
        items.add(env);

        return new DoctorReport(Collections.unmodifiableList(items), repaired, restart);
    }

    /**
     * Runs checks 1-5 asynchronously on startup without blocking boot time.
     * Logs only repairs/warnings and shows a toast if a restart is recommended.
     */
    public static void runSilentStartupCheck() {
        Thread t = new Thread(() -> {
            try {
                DoctorReport report = diagnoseAndRepair(true, false);
                for (CheckItem item : report.items()) {
                    if (item.status() != CheckStatus.OK) {
                        System.out.println("[proton] doctor: [" + item.status() + "] "
                                + item.name() + " \u2014 " + item.detail());
                    }
                }
                if (report.restartRecommended()) {
                    BootGuard.ProactiveToastCallback toast = BootGuard.onProactiveToast;
                    if (toast != null) {
                        toast.show(
                                "PROTON Doctor repaired shadowed update files",
                                "Restart to apply the synced build.",
                                "Restart",
                                1,
                                () -> {
                                    Runnable r = BootGuard.onRestartApp;
                                    if (r != null) r.run();
                                }
                        );
                    }
                }
            } catch (Throwable ex) {
                System.out.println("[proton] doctor: startup check skipped (" + safeMsg(ex) + ")");
            }
        }, "proton-doctor-startup");
        t.setDaemon(true);
        t.start();
    }

    /**
     * One-click deep repair: recompiles {@code <appDir>/src/} into an isolated stage,
     * verifies {@code proton/Main.class}, mirrors into both {@code out} and {@code classes}
     * (when present or packaged), and syncs commit state.
     */
    public static DoctorReport forceRecompileLocalSource() {
        List<CheckItem> items = new ArrayList<>(3);
        File appDir = UpdateKit.appDir();
        File liveSrc = UpdateKit.srcDir(appDir);
        File liveOut = new File(appDir, "out");
        File liveClasses = new File(appDir, "classes");
        boolean mirrorClasses = liveClasses.isDirectory() || UpdateKit.isPackaged();

        if (!new File(liveSrc, "proton" + File.separator + "Main.java").isFile()) {
            items.add(new CheckItem("Local Recompile", CheckStatus.FAIL,
                    "Missing src/proton/Main.java in " + appDir.getAbsolutePath()));
            return new DoctorReport(Collections.unmodifiableList(items), false, false);
        }

        File tmp = new File(BootGuard.protonDir(), "doctor_stage");
        try {
            UpdateKit.deleteTree(tmp);
            Files.createDirectories(tmp.toPath());
            File stageOut = new File(tmp, "out");
            UpdateKit.compileTree(liveSrc, stageOut, tmp);

            String srcVer = readSourceVersion(liveSrc, AppState.APP_VERSION);
            BootGuard.createBackupSnapshot(appDir, liveSrc, liveOut,
                    mirrorClasses ? liveClasses : null, AppState.APP_VERSION);

            UpdateKit.deleteTree(liveOut);
            Files.createDirectories(liveOut.toPath());
            UpdateKit.copyTreeAll(stageOut, liveOut);

            if (mirrorClasses) {
                UpdateKit.deleteTree(liveClasses);
                Files.createDirectories(liveClasses.toPath());
                UpdateKit.copyTreeAll(stageOut, liveClasses);
            }

            // Promote pending commit if present; otherwise keep existing installed commit aligned
            File pending = UpdateKit.pendingCommitFile();
            if (pending.isFile()) {
                String pSha = UpdateKit.readPendingCommit();
                if (!pSha.isEmpty()) {
                    UpdateKit.writeCommitFileAtomic(UpdateKit.installedCommitFile(), pSha);
                    AppState.Prefs.setString("update.commit", pSha);
                }
                pending.delete();
            }

            items.add(new CheckItem("Local Recompile", CheckStatus.FIXED,
                    "Recompiled " + srcVer + " into out/" + (mirrorClasses ? " and classes/" : "")));
            items.add(checkClasspathParity(true));
            items.add(checkCommitMarkers(true));
            System.out.println("[proton] doctor: [FIXED] Force recompiled " + srcVer
                    + " into " + liveOut.getAbsolutePath()
                    + (mirrorClasses ? (" & " + liveClasses.getAbsolutePath()) : ""));
            return new DoctorReport(Collections.unmodifiableList(items), true, true);
        } catch (Throwable ex) {
            items.add(new CheckItem("Local Recompile", CheckStatus.FAIL, "Recompile failed: " + safeMsg(ex)));
            return new DoctorReport(Collections.unmodifiableList(items), false, false);
        } finally {
            UpdateKit.deleteTree(tmp);
        }
    }

    /* ============================================================
     *  CHECK 1: Classpath Parity (app\out vs app\classes)
     * ============================================================ */

    public static CheckItem checkClasspathParity(boolean autoFix) {
        File appDir = UpdateKit.appDir();
        File outDir = new File(appDir, "out");
        File clsDir = new File(appDir, "classes");
        if (!outDir.isDirectory() || !clsDir.isDirectory()) {
            return new CheckItem("Classpath Parity", CheckStatus.OK,
                    outDir.isDirectory() ? "Single out/ directory (dev layout)" : "No dual out/classes folders");
        }

        String[] probes = {
                "proton" + File.separator + "core" + File.separator + "AppState.class",
                "proton" + File.separator + "core" + File.separator + "UpdateKit.class"
        };

        boolean mismatch = false;
        long outNewest = 0L;
        long clsNewest = 0L;
        StringBuilder diffNote = new StringBuilder();
        for (String rel : probes) {
            File fo = new File(outDir, rel);
            File fc = new File(clsDir, rel);
            long lo = fo.isFile() ? fo.lastModified() : 0L;
            long lc = fc.isFile() ? fc.lastModified() : 0L;
            long so = fo.isFile() ? fo.length() : -1L;
            long sc = fc.isFile() ? fc.length() : -1L;
            if (lo > outNewest) outNewest = lo;
            if (lc > clsNewest) clsNewest = lc;
            if (so != sc || Math.abs(lo - lc) > 2000L) {
                mismatch = true;
                if (diffNote.length() > 0) diffNote.append(", ");
                diffNote.append(new File(rel).getName());
            }
        }

        if (!mismatch) {
            return new CheckItem("Classpath Parity", CheckStatus.OK, "out/ and classes/ match");
        }
        if (!autoFix) {
            return new CheckItem("Classpath Parity", CheckStatus.WARN,
                    "Mismatch in " + diffNote + " (out vs classes)");
        }

        boolean classesIsNewer = clsNewest >= outNewest;
        File src = classesIsNewer ? clsDir : outDir;
        File dst = classesIsNewer ? outDir : clsDir;
        String direction = classesIsNewer ? "classes -> out" : "out -> classes";
        try {
            UpdateKit.deleteTree(dst);
            Files.createDirectories(dst.toPath());
            UpdateKit.copyTree(src, dst);
            return new CheckItem("Classpath Parity", CheckStatus.FIXED,
                    "Synced " + direction + " (" + diffNote + ")");
        } catch (IOException ex) {
            return new CheckItem("Classpath Parity", CheckStatus.FAIL,
                    "Failed syncing " + direction + ": " + safeMsg(ex));
        }
    }

    /* ============================================================
     *  CHECK 2: Source-vs-Runtime Version Drift
     * ============================================================ */

    public static CheckItem checkSourceVsRuntimeVersion(boolean autoFix) {
        File appDir = UpdateKit.appDir();
        File srcDir = UpdateKit.srcDir(appDir);
        File srcAppState = new File(srcDir, "proton" + File.separator + "core" + File.separator + "AppState.java");
        if (!srcAppState.isFile()) {
            return new CheckItem("Source vs Runtime", CheckStatus.OK,
                    "Running " + AppState.VERSION + " (no local src/AppState.java)");
        }

        String srcVer = readSourceVersion(srcDir, "");
        String runVer = AppState.VERSION;
        if (srcVer.isEmpty() || srcVer.equals(runVer)) {
            return new CheckItem("Source vs Runtime", CheckStatus.OK,
                    "Matched at " + runVer);
        }

        int cmp = compareVersions(srcVer, runVer);
        if (cmp <= 0) {
            return new CheckItem("Source vs Runtime", CheckStatus.WARN,
                    "Runtime " + runVer + " is ahead of src " + srcVer);
        }
        if (!autoFix) {
            return new CheckItem("Source vs Runtime", CheckStatus.WARN,
                    "src/ has " + srcVer + " while running " + runVer);
        }

        File tmp = new File(BootGuard.protonDir(), "doctor_version_stage");
        File outDir = new File(appDir, "out");
        File clsDir = new File(appDir, "classes");
        boolean mirrorClasses = clsDir.isDirectory() || UpdateKit.isPackaged();
        try {
            UpdateKit.deleteTree(tmp);
            Files.createDirectories(tmp.toPath());
            File stageOut = new File(tmp, "out");
            UpdateKit.compileTree(srcDir, stageOut, tmp);

            BootGuard.createBackupSnapshot(appDir, srcDir, outDir,
                    mirrorClasses ? clsDir : null, AppState.APP_VERSION);

            UpdateKit.deleteTree(outDir);
            Files.createDirectories(outDir.toPath());
            UpdateKit.copyTreeAll(stageOut, outDir);

            if (mirrorClasses) {
                UpdateKit.deleteTree(clsDir);
                Files.createDirectories(clsDir.toPath());
                UpdateKit.copyTreeAll(stageOut, clsDir);
            }

            return new CheckItem("Source vs Runtime", CheckStatus.FIXED,
                    "Compiled " + srcVer + " into out/" + (mirrorClasses ? "+classes/" : "") + " (was " + runVer + ")");
        } catch (Throwable ex) {
            return new CheckItem("Source vs Runtime", CheckStatus.FAIL,
                    "Failed compiling " + srcVer + ": " + safeMsg(ex));
        } finally {
            UpdateKit.deleteTree(tmp);
        }
    }

    /* ============================================================
     *  CHECK 3: Commit Marker Consistency
     * ============================================================ */

    public static CheckItem checkCommitMarkers(boolean autoFix) {
        File appDir = UpdateKit.appDir();
        File installedFile = UpdateKit.installedCommitFile();
        String installedSha = UpdateKit.readInstalledCommit();
        String legacySha = AppState.Prefs.getString("update.commit", "").trim();
        boolean hasMarker = !installedSha.isEmpty() || !legacySha.isEmpty();

        File srcMain = new File(UpdateKit.srcDir(appDir), "proton" + File.separator + "Main.java");
        File srcAppState = new File(UpdateKit.srcDir(appDir),
                "proton" + File.separator + "core" + File.separator + "AppState.java");
        File outAppState = new File(new File(appDir, "out"),
                "proton" + File.separator + "core" + File.separator + "AppState.class");

        boolean srcMissing = !srcMain.isFile();
        boolean outOlderThanSrc = srcAppState.isFile() && outAppState.isFile()
                && (srcAppState.lastModified() - outAppState.lastModified() > 2000L);
        String srcVer = readSourceVersion(UpdateKit.srcDir(appDir), "");
        boolean versionMismatch = !srcVer.isEmpty() && compareVersions(srcVer, AppState.VERSION) > 0;

        if (hasMarker && (srcMissing || outOlderThanSrc || versionMismatch)) {
            String why = srcMissing ? "src/ missing"
                    : (versionMismatch ? ("src " + srcVer + " > runtime " + AppState.VERSION)
                    : "out/ older than src/");
            if (!autoFix) {
                return new CheckItem("Commit Markers", CheckStatus.WARN,
                        "Stale commit marker (" + why + ")");
            }
            try {
                if (installedFile.isFile()) installedFile.delete();
                AppState.Prefs.setString("update.commit", "");
                return new CheckItem("Commit Markers", CheckStatus.FIXED,
                        "Cleared stale marker (" + why + ")");
            } catch (Throwable ex) {
                return new CheckItem("Commit Markers", CheckStatus.FAIL,
                        "Failed clearing stale marker: " + safeMsg(ex));
            }
        }

        if (!installedSha.isEmpty()) {
            return new CheckItem("Commit Markers", CheckStatus.OK,
                    "installed_commit=" + shortSha(installedSha));
        }
        if (!legacySha.isEmpty()) {
            return new CheckItem("Commit Markers", CheckStatus.OK,
                    "Legacy marker=" + shortSha(legacySha) + " (will promote on next update)");
        }
        return new CheckItem("Commit Markers", CheckStatus.OK, "No stale markers");
    }

    /* ============================================================
     *  CHECK 4: Update Stage & BootGuard Hygiene
     * ============================================================ */

    public static CheckItem checkStageAndBootGuard(boolean autoFix) {
        List<String> notes = new ArrayList<>();
        boolean fixed = false;
        boolean warned = false;

        File pDir = BootGuard.protonDir();
        if (!UpdateKit.isBusy()) {
            File stage = new File(pDir, "update_stage");
            File fallbackStage = new File(UpdateKit.appDir(), ".proton_update_tmp");
            if (stage.exists()) {
                if (autoFix) {
                    UpdateKit.deleteTree(stage);
                    notes.add("removed orphaned update_stage");
                    fixed = true;
                } else {
                    notes.add("orphaned update_stage present");
                    warned = true;
                }
            }
            if (fallbackStage.exists()) {
                if (autoFix) {
                    UpdateKit.deleteTree(fallbackStage);
                    notes.add("removed .proton_update_tmp");
                    fixed = true;
                } else {
                    notes.add(".proton_update_tmp present");
                    warned = true;
                }
            }
        }

        File bs = BootGuard.bootStateFile();
        if (bs.isFile()) {
            boolean valid = false;
            try {
                String raw = Files.readString(bs.toPath(), StandardCharsets.UTF_8).trim();
                valid = isValidJsonObject(raw);
            } catch (Throwable ignored) {}
            if (!valid) {
                if (autoFix) {
                    BootGuard.writeBootState(false, 0, AppState.APP_VERSION, AppState.APP_VERSION, "");
                    notes.add("repaired corrupt boot_state.json");
                    fixed = true;
                } else {
                    notes.add("boot_state.json corrupt");
                    warned = true;
                }
            }
        }

        boolean hasBak = BootGuard.hasBackup();
        notes.add(hasBak ? "backup ready" : "no backup yet");
        if (fixed) return new CheckItem("Stage & BootGuard", CheckStatus.FIXED, String.join("; ", notes));
        if (warned) return new CheckItem("Stage & BootGuard", CheckStatus.WARN, String.join("; ", notes));
        return new CheckItem("Stage & BootGuard", CheckStatus.OK, String.join("; ", notes));
    }

    /* ============================================================
     *  CHECK 5: Config & Memory Integrity + Write Permissions
     * ============================================================ */

    public static CheckItem checkConfigAndMemoryIntegrity(boolean autoFix) {
        List<String> notes = new ArrayList<>();
        boolean fixed = false;
        boolean failed = false;
        File pDir = BootGuard.protonDir();
        File appDir = UpdateKit.appDir();

        // Check memory.json
        File memFile = new File(pDir, "memory.json");
        if (memFile.isFile()) {
            if (!isValidJsonFile(memFile)) {
                if (autoFix && quarantineAndReset(memFile, "{}")) {
                    notes.add("backed up corrupt memory.json");
                    fixed = true;
                } else {
                    notes.add("memory.json invalid JSON");
                    failed = true;
                }
            }
        }

        // Check workflows/*.json
        File wfDir = new File(pDir, "workflows");
        if (wfDir.isDirectory()) {
            File[] files = wfDir.listFiles((d, n) -> n.toLowerCase(Locale.ROOT).endsWith(".json"));
            int quarantined = 0;
            if (files != null) {
                for (File wf : files) {
                    if (!isValidJsonFile(wf)) {
                        if (autoFix && quarantineOnly(wf)) {
                            quarantined++;
                            fixed = true;
                        } else {
                            notes.add("invalid workflow " + wf.getName());
                            failed = true;
                        }
                    }
                }
            }
            if (quarantined > 0) {
                notes.add("quarantined " + quarantined + " corrupt workflow(s)");
            }
        }

        // Check write permissions
        boolean pWritable = testWritable(pDir);
        boolean appWritable = testWritable(appDir);
        if (!pWritable) {
            notes.add("~/.proton not writable");
            failed = true;
        }
        if (!appWritable) {
            notes.add("appDir not writable");
            failed = true;
        }

        if (failed) return new CheckItem("Config & Memory", CheckStatus.FAIL, String.join("; ", notes));
        if (fixed) return new CheckItem("Config & Memory", CheckStatus.FIXED, String.join("; ", notes));
        return new CheckItem("Config & Memory", CheckStatus.OK, "JSON valid; appDir & ~/.proton writable");
    }

    /* ============================================================
     *  CHECK 6: Compiler & GitHub Update Reachability
     * ============================================================ */

    public static CheckItem checkCompilerAndGitHub(boolean checkNetwork) {
        boolean hasCompiler = hasJavaCompiler();
        if (!hasCompiler) {
            return new CheckItem("Compiler & GitHub", CheckStatus.WARN,
                    "No Java compiler (ToolProvider/javac) found under java.home");
        }
        if (!checkNetwork) {
            return new CheckItem("Compiler & GitHub", CheckStatus.OK,
                    "Compiler ready (network check skipped)");
        }
        try {
            Map<String, String> hdrs = new LinkedHashMap<>();
            hdrs.put("User-Agent", "PROTON-Doctor");
            hdrs.put("Accept", "application/vnd.github+json");
            hdrs.put("Cache-Control", "no-cache");
            String url = GITHUB_HEALTH_URL + "?t=" + System.currentTimeMillis();
            NetKit.HttpRes res = NetKit.get(url, hdrs, NETWORK_TIMEOUT_MS, NETWORK_TIMEOUT_MS, true, false, null);
            if (res.statusCode >= 200 && res.statusCode < 300) {
                return new CheckItem("Compiler & GitHub", CheckStatus.OK,
                        "Compiler ready; GitHub API HTTP " + res.statusCode);
            }
            return new CheckItem("Compiler & GitHub", CheckStatus.WARN,
                    "Compiler ready; GitHub API returned HTTP " + res.statusCode);
        } catch (Throwable ex) {
            return new CheckItem("Compiler & GitHub", CheckStatus.WARN,
                    "Compiler ready; GitHub unreachable (" + safeMsg(ex) + ")");
        }
    }

    /* ============================================================
     *  Formatting & Helper Utilities
     * ============================================================ */

    public static String summarize(DoctorReport report) {
        if (report == null || report.items().isEmpty()) return "Doctor: no checks run";
        int total = report.items().size();
        int ok = 0, fixed = 0, warn = 0, fail = 0;
        for (CheckItem i : report.items()) {
            switch (i.status()) {
                case OK -> ok++;
                case FIXED -> fixed++;
                case WARN -> warn++;
                case FAIL -> fail++;
            }
        }
        if (fail > 0) return "Doctor: " + fail + " failed, " + fixed + " fixed";
        if (fixed > 0 && report.restartRecommended()) {
            return "Doctor fixed " + fixed + " issue" + (fixed == 1 ? "" : "s") + " \u2014 click Restart";
        }
        if (fixed > 0) return "Doctor fixed " + fixed + " issue" + (fixed == 1 ? "" : "s");
        if (warn > 0) return "Doctor: " + ok + "/" + total + " OK (" + warn + " warning" + (warn == 1 ? "" : "s") + ")";
        return "Doctor: " + ok + "/" + total + " healthy";
    }

    public static String formatChecklist(DoctorReport report) {
        if (report == null) return "";
        StringBuilder sb = new StringBuilder();
        for (CheckItem i : report.items()) {
            sb.append('[').append(i.status().name()).append("] ")
              .append(i.name()).append(" \u2014 ").append(i.detail()).append('\n');
        }
        return sb.toString().trim();
    }

    private static boolean hasJavaCompiler() {
        try {
            Class<?> tp = Class.forName("javax.tools.ToolProvider");
            Method m = tp.getMethod("getSystemJavaCompiler");
            if (m.invoke(null) != null) return true;
        } catch (Throwable ignored) {}
        String jh = System.getProperty("java.home", "");
        if (!jh.isEmpty()) {
            if (new File(jh, "bin" + File.separator + "javac.exe").isFile()) return true;
            if (new File(jh, "bin" + File.separator + "javac").isFile()) return true;
            if (new File(jh + File.separator + ".." + File.separator + "bin" + File.separator + "javac.exe").isFile()) return true;
            if (new File(jh + File.separator + ".." + File.separator + "bin" + File.separator + "javac").isFile()) return true;
        }
        return false;
    }

    private static String readSourceVersion(File srcDir, String fallback) {
        if (srcDir == null) return fallback;
        File f = new File(srcDir, "proton" + File.separator + "core" + File.separator + "AppState.java");
        if (!f.isFile()) return fallback;
        try {
            String txt = Files.readString(f.toPath(), StandardCharsets.UTF_8);
            Matcher m = APP_VERSION_RX.matcher(txt);
            if (m.find()) return m.group(1).trim();
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static int compareVersions(String a, String b) {
        int[] va = parseSemver(a);
        int[] vb = parseSemver(b);
        for (int i = 0; i < 3; i++) {
            if (va[i] != vb[i]) return Integer.compare(va[i], vb[i]);
        }
        return 0;
    }

    private static int[] parseSemver(String v) {
        int[] out = {0, 0, 0};
        if (v == null) return out;
        Matcher m = SEMVER_RX.matcher(v.trim());
        if (m.find()) {
            try { out[0] = Integer.parseInt(m.group(1)); } catch (Throwable ignored) {}
            try { out[1] = Integer.parseInt(m.group(2)); } catch (Throwable ignored) {}
            if (m.group(3) != null) {
                try { out[2] = Integer.parseInt(m.group(3)); } catch (Throwable ignored) {}
            }
        }
        return out;
    }

    private static boolean isValidJsonFile(File f) {
        try {
            String raw = Files.readString(f.toPath(), StandardCharsets.UTF_8).trim();
            if (raw.isEmpty()) return false;
            return isValidJsonValue(raw);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isValidJsonObject(String raw) {
        if (raw == null || raw.isEmpty()) return false;
        String t = raw.trim();
        return t.startsWith("{") && isValidJsonValue(t);
    }

    private static boolean isValidJsonValue(String raw) {
        try {
            AppState.JsonBridge jb = AppState.jsonBridge;
            if (jb != null) {
                return jb.parse(raw) != null;
            }
            return BrainJsonProbe.isBalancedJson(raw);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Minimal zero-dependency JSON delimiter check used if AppState.jsonBridge is not yet wired. */
    private static final class BrainJsonProbe {
        static boolean isBalancedJson(String s) {
            String t = s.trim();
            if (t.isEmpty()) return false;
            char first = t.charAt(0);
            char last = t.charAt(t.length() - 1);
            if (!((first == '{' && last == '}') || (first == '[' && last == ']'))) return false;
            int depth = 0;
            boolean inStr = false, esc = false;
            for (int i = 0; i < t.length(); i++) {
                char c = t.charAt(i);
                if (inStr) {
                    if (esc) esc = false;
                    else if (c == '\\') esc = true;
                    else if (c == '"') inStr = false;
                } else {
                    if (c == '"') inStr = true;
                    else if (c == '{' || c == '[') depth++;
                    else if (c == '}' || c == ']') {
                        depth--;
                        if (depth < 0) return false;
                    }
                }
            }
            return !inStr && depth == 0;
        }
    }

    private static boolean quarantineAndReset(File f, String cleanContent) {
        if (!quarantineOnly(f)) return false;
        try {
            Files.writeString(f.toPath(), cleanContent, StandardCharsets.UTF_8);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean quarantineOnly(File f) {
        try {
            File bak = new File(f.getParentFile(), f.getName() + ".corrupt.bak");
            Files.move(f.toPath(), bak.toPath(), StandardCopyOption.REPLACE_EXISTING);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean testWritable(File dir) {
        if (dir == null) return false;
        try {
            if (!dir.isDirectory() && !dir.mkdirs()) return false;
            File probe = new File(dir, ".proton_write_test.tmp");
            Files.writeString(probe.toPath(), "ok", StandardCharsets.UTF_8);
            probe.delete();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String shortSha(String sha) {
        return sha == null ? "" : (sha.length() > 7 ? sha.substring(0, 7) : sha);
    }

    private static String safeMsg(Throwable t) {
        if (t == null) return "unknown error";
        String m = t.getMessage();
        return (m == null || m.trim().isEmpty()) ? t.getClass().getSimpleName() : m.replace('\r', ' ').replace('\n', ' ').trim();
    }
}
