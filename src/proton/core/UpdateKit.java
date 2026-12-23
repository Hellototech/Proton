package proton.core;

import javax.swing.SwingUtilities;
import java.awt.Color;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import proton.core.AppState.Prefs;

/** Multi-file GitHub updater with staged pre-flight compilation and BootGuard atomic swap. */
public final class UpdateKit {
    public static final String OWNER  = "Hellototech";
    public static final String REPO   = "Proton";
    public static final String BRANCH = "main";
    public static final String COMMITS_API = "https://api.github.com/repos/" + OWNER + "/" + REPO + "/commits/" + BRANCH;
    public static final String CODELOAD_ZIP_BASE = "https://codeload.github.com/" + OWNER + "/" + REPO + "/zip/";
    public static final String ZIP_URL     = "https://github.com/" + OWNER + "/" + REPO + "/archive/refs/heads/" + BRANCH + ".zip";
    private static final String UA  = "PROTON-Updater";

    public static final int IDLE = 0, CHECKING = 1, AVAILABLE = 2, UP_TO_DATE = 3,
                            INSTALLING = 4, UPDATED = 5, FAILED = 6;

    public static volatile int state = IDLE;
    public static volatile String message = "Check GitHub for a newer version of PROTON.";
    public static volatile String errorDetail = "";
    public static volatile boolean auto = Prefs.getBool("update.auto", true);
    private static volatile String latestSha = "";
    private static volatile Runnable repaintHook;
    private static volatile boolean busy = false;
    private static boolean watching = false;
    private static final Object LOCK = new Object();

    public static volatile Supplier<Color> themeText3Supplier;
    public static volatile Runnable onRestartApp;
    public static volatile BootGuard.MemoryToastCallback onMemoryToast;

    private UpdateKit() {}

    public static void setRepaintHook(Runnable r) { repaintHook = r; }

    public static String buttonLabel() {
        if (state == CHECKING) return "Checking\u2026";
        if (state == INSTALLING) return "Updating\u2026";
        return "Update";
    }

    public static Color statusColor() {
        if (state == UP_TO_DATE || state == UPDATED) return new Color(0x3DDC97);
        if (state == AVAILABLE) return new Color(0xC9A0FF);
        if (state == FAILED) return new Color(0xFFB86B);
        if (state == CHECKING || state == INSTALLING) return new Color(0x9A9CB4);
        Supplier<Color> sup = themeText3Supplier;
        return sup != null ? sup.get() : new Color(0x64748B);
    }

    public static boolean isBusy() {
        return state == CHECKING || state == INSTALLING;
    }

    /** Slider in Settings: on by default, remembered across launches. */
    public static void setAuto(boolean on) {
        auto = on;
        Prefs.setBool("update.auto", on);
        if (on) checkAsync(false);
        fire();
    }

    /** The Update button: install a known update, otherwise check GitHub. */
    public static void pressUpdate() {
        if (isBusy()) return;
        if (state == UPDATED) return;                 // installed, waiting for restart
        if (state == AVAILABLE && !latestSha.isEmpty()) startInstallAsync(true);
        else checkAsync(true);
    }

    public static void checkAsync(final boolean manual) {
        synchronized (LOCK) {
            if (busy) return;
            busy = true;
        }
        Thread t = new Thread(() -> {
            try { runCheck(manual); }
            catch (Throwable ex) { fail(ex); }
            finally { synchronized (LOCK) { busy = false; } }
        }, "proton-update-check");
        t.setDaemon(true);
        t.start();
    }

    public static File installedCommitFile() {
        return new File(BootGuard.protonDir(), "installed_commit.txt");
    }

    public static File pendingCommitFile() {
        return new File(BootGuard.protonDir(), "pending_commit.txt");
    }

    public static String readInstalledCommit() {
        try {
            File f = installedCommitFile();
            if (f.isFile()) {
                String s = Files.readString(f.toPath(), StandardCharsets.UTF_8).trim();
                if (!s.isEmpty()) return s;
            }
        } catch (Throwable ignored) {}
        return "";
    }

    public static String readPendingCommit() {
        try {
            File f = pendingCommitFile();
            if (f.isFile()) {
                String s = Files.readString(f.toPath(), StandardCharsets.UTF_8).trim();
                if (!s.isEmpty()) return s;
            }
        } catch (Throwable ignored) {}
        return "";
    }

    static void writeCommitFileAtomic(File dest, String sha) throws IOException {
        File parent = dest.getParentFile();
        if (parent != null && !parent.isDirectory()) Files.createDirectories(parent.toPath());
        File tmp = new File(dest.getPath() + ".tmp");
        Files.write(tmp.toPath(), (sha == null ? "" : sha.trim()).getBytes(StandardCharsets.UTF_8));
        Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING);
    }

    private static void runCheck(boolean manual) throws Exception {
        // Fast local parity + commit-marker sanity so shadowed folders or stale markers never block updates
        ProtonDoctor.checkClasspathParity(true);
        ProtonDoctor.checkCommitMarkers(true);

        set(CHECKING, "Checking GitHub for new commits\u2026");
        Commit c = fetchLatest();
        File appRoot = appDir();
        String known = readInstalledCommit();
        if (known.isEmpty()) {
            known = readPendingCommit();
        }
        String localShort = known.isEmpty() ? "none" : shortSha(known);
        String remoteShort = shortSha(c.sha);
        System.out.println("[proton] update check: local=" + localShort
                + " remote=" + remoteShort
                + " ver=" + AppState.VERSION
                + " appRoot=" + appRoot.getAbsolutePath());

        latestSha = c.sha;
        if (!known.isEmpty() && known.equalsIgnoreCase(c.sha)) {
            set(UP_TO_DATE, "Up to date (" + AppState.VERSION + " \u00B7 " + remoteShort + ")");
            return;
        }
        if (manual || auto) installBlocking(manual);
        else set(AVAILABLE, "Update available (" + AppState.VERSION + " \u00B7 " + remoteShort + ")");
    }

    private static void startInstallAsync(final boolean restartWhenDone) {
        synchronized (LOCK) {
            if (busy) return;
            busy = true;
        }
        Thread t = new Thread(() -> {
            try { installBlocking(restartWhenDone); }
            catch (Throwable ex) { fail(ex); }
            finally { synchronized (LOCK) { busy = false; } }
        }, "proton-update-install");
        t.setDaemon(true);
        t.start();
    }

    private static File stageDir(File appDir) throws IOException {
        String home = System.getProperty("user.home", "");
        File pref = (!home.isEmpty())
                ? new File(new File(home, ".proton"), "update_stage")
                : new File(appDir, ".proton_update_tmp");
        try {
            deleteTree(pref);
            Files.createDirectories(pref.toPath());
            return pref;
        } catch (IOException ex) {
            File fallback = new File(appDir, ".proton_update_tmp");
            deleteTree(fallback);
            Files.createDirectories(fallback.toPath());
            return fallback;
        }
    }

    private static void installBlocking(boolean restartWhenDone) throws Exception {
        String sha = latestSha;
        if (sha.isEmpty()) {
            set(UP_TO_DATE, "Up to date (" + AppState.VERSION + ")");
            return;
        }
        String sha7 = shortSha(sha);
        File appDir = appDir();
        File tmp = stageDir(appDir);
        try {
            set(INSTALLING, "Downloading update (" + sha7 + ")\u2026");
            File stageSrc = fetchRemoteSourceTree(tmp, sha);

            // Compile the full multi-file source tree in an isolated folder first:
            // never touch live src/, out/, or classes/ unless pre-flight compilation succeeds.
            set(INSTALLING, "Compiling update (" + sha7 + ")\u2026");
            File stageOut = new File(tmp, "out");
            compileTree(stageSrc, stageOut, tmp);

            File liveSrc = srcDir(appDir);
            File liveOut = new File(appDir, "out");
            File liveClasses = new File(appDir, "classes");
            boolean mirrorClasses = liveClasses.isDirectory() || isPackaged();
            String nextVer = extractRemoteVersion(stageSrc, sha7);

            set(INSTALLING, "Backing up verified build\u2026");
            BootGuard.createBackupSnapshot(appDir, liveSrc, liveOut, mirrorClasses ? liveClasses : null, AppState.APP_VERSION);

            set(INSTALLING, "Installing " + nextVer + " (" + sha7 + ")\u2026");
            try {
                // Swap src/
                deleteTree(liveSrc);
                Files.createDirectories(liveSrc.toPath());
                copyTreeAll(stageSrc, liveSrc);

                // Always update appRoot/out/
                deleteTree(liveOut);
                Files.createDirectories(liveOut.toPath());
                copyTreeAll(stageOut, liveOut);

                // Also mirror compiled bytecode into appRoot/classes/ whenever packaged layout exists
                if (mirrorClasses) {
                    deleteTree(liveClasses);
                    Files.createDirectories(liveClasses.toPath());
                    copyTreeAll(stageOut, liveClasses);
                }
            } catch (IOException ce) {
                BootGuard.restoreBackupInto(appDir, liveSrc, liveOut, mirrorClasses ? liveClasses : null);
                throw ce;
            }

            // Record pending commit ONLY; BootGuard.confirmHealthyNow() promotes it to installed_commit.txt after 8s clean uptime
            writeCommitFileAtomic(pendingCommitFile(), sha);
            BootGuard.markPendingVerify(AppState.APP_VERSION, nextVer);
            ProtonDoctor.CheckItem parityAfter = ProtonDoctor.checkClasspathParity(true);
            System.out.println("[proton] update staged: " + AppState.APP_VERSION + " -> " + nextVer
                    + " (" + sha7 + ") out=" + liveOut.getAbsolutePath()
                    + (mirrorClasses ? (" classes=" + liveClasses.getAbsolutePath()) : "")
                    + " parity=" + parityAfter.status());

            BootGuard.MemoryToastCallback mt = onMemoryToast;
            if (restartWhenDone) {
                set(UPDATED, "Updated (" + nextVer + " \u00B7 " + sha7 + ") \u00B7 restarting\u2026");
                if (mt != null) mt.show("PROTON updated", nextVer + " (" + sha7 + ") installed \u00B7 restarting", 0);
                try { Thread.sleep(1600); } catch (InterruptedException ignored) {}
                Runnable restart = onRestartApp;
                if (restart != null) SwingUtilities.invokeLater(restart);
            } else {
                set(UPDATED, "Updated (" + nextVer + " \u00B7 " + sha7 + ") \u00B7 restart to finish.");
                if (mt != null) mt.show("PROTON updated", nextVer + " (" + sha7 + ") installed \u00B7 restart to finish", 0);
            }
        } finally {
            deleteTree(tmp);
        }
    }

    private static Commit fetchLatest() throws IOException {
        String url = COMMITS_API + "?t=" + System.currentTimeMillis();
        String json = httpGet(url);
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\"sha\"\\s*:\\s*\"([0-9a-fA-F]{40})\"").matcher(json);
        if (!m.find()) throw new IOException("GitHub returned an unexpected answer.");
        Commit c = new Commit();
        c.sha = m.group(1);
        java.util.regex.Matcher mm = java.util.regex.Pattern
                .compile("\"message\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").matcher(json);
        if (mm.find()) c.message = unescapeJson(mm.group(1));
        return c;
    }

    private static String httpGet(String url) throws IOException {
        try {
            Map<String, String> hdrs = new LinkedHashMap<>();
            hdrs.put("User-Agent", UA);
            hdrs.put("Accept", "application/vnd.github+json");
            hdrs.put("Cache-Control", "no-cache");
            NetKit.HttpRes res = NetKit.get(url, hdrs, 12000, 15000, true, false, null);
            int code = res.statusCode;
            if (code == 403 || code == 429)
                throw new IOException("GitHub is busy \u00B7 try again in a minute.");
            if (code >= 400) throw new IOException("GitHub is unreachable right now.");
            return res.body;
        } catch (IOException io) {
            throw io;
        } catch (Exception ex) {
            throw new IOException("GitHub is unreachable right now.");
        }
    }

    private static void httpDownload(String url, File dest) throws IOException {
        String curUrl = url;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection) URI.create(curUrl).toURL().openConnection();
                c.setRequestProperty("User-Agent", UA);
                c.setConnectTimeout(12000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                int code = c.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = c.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        throw new IOException("Couldn't download the update.");
                    }
                    curUrl = URI.create(curUrl).resolve(loc.trim()).toString();
                    continue;
                }
                if (code >= 400) throw new IOException("Couldn't download the update.");
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(dest)) {
                    byte[] b = new byte[16384];
                    int n;
                    while ((n = in.read(b)) > 0) out.write(b, 0, n);
                }
                return;
            } catch (IllegalArgumentException ex) {
                throw new IOException("Couldn't download the update.");
            } finally {
                if (c != null) c.disconnect();
            }
        }
        throw new IOException("Too many redirects while downloading update.");
    }

    /** Downloads GitHub archive ZIP (SHA-pinned codeload first, cache-busted branch fallback) into stage/src/. */
    public static File fetchRemoteSourceTree(File tmp) throws IOException {
        return fetchRemoteSourceTree(tmp, latestSha);
    }

    public static File fetchRemoteSourceTree(File tmp, String sha) throws IOException {
        File zip = new File(tmp, "repo.zip");
        String cleanSha = sha == null ? "" : sha.trim();
        if (!cleanSha.isEmpty()) {
            String pinnedUrl = CODELOAD_ZIP_BASE + cleanSha;
            try {
                httpDownload(pinnedUrl, zip);
            } catch (IOException ex) {
                System.out.println("[proton] codeload SHA download failed (" + shortSha(cleanSha)
                        + "), falling back to cache-busted main.zip: " + ex.getMessage());
                httpDownload(ZIP_URL + "?t=" + System.currentTimeMillis(), zip);
            }
        } else {
            httpDownload(ZIP_URL + "?t=" + System.currentTimeMillis(), zip);
        }
        File stageSrc = new File(tmp, "src");
        Files.createDirectories(stageSrc.toPath());
        String canonicalBase = stageSrc.getCanonicalPath() + File.separator;
        int extractedCount = 0;

        try (ZipInputStream zin = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zip)))) {
            ZipEntry e;
            while ((e = zin.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                String name = e.getName().replace('\\', '/');
                if (name.contains("..")) continue;
                if (!name.endsWith(".java")) continue;

                String rel = null;
                int srcIdx = name.indexOf("/src/");
                if (srcIdx >= 0) {
                    rel = name.substring(srcIdx + "/src/".length());
                } else if (name.startsWith("src/")) {
                    rel = name.substring("src/".length());
                }
                if (rel == null || rel.isEmpty()) continue;

                File out = new File(stageSrc, rel.replace('/', File.separatorChar));
                if (!out.getCanonicalPath().startsWith(canonicalBase)) {
                    throw new IOException("Blocked unsafe ZIP entry: " + name);
                }
                if (out.getParentFile() != null) Files.createDirectories(out.getParentFile().toPath());
                try (OutputStream o = new FileOutputStream(out)) {
                    byte[] b = new byte[16384];
                    int n;
                    while ((n = zin.read(b)) > 0) o.write(b, 0, n);
                }
                extractedCount++;
            }
        }
        File mainJava = new File(stageSrc, "proton" + File.separator + "Main.java");
        if (extractedCount == 0 || !mainJava.isFile()) {
            throw new IOException("The latest commit has no src/proton/Main.java yet.");
        }
        return stageSrc;
    }

    private static String extractRemoteVersion(File stageSrc, String fallback) {
        File[] candidates = {
            new File(stageSrc, "proton" + File.separator + "core" + File.separator + "AppState.java"),
            new File(stageSrc, "proton" + File.separator + "Main.java")
        };
        for (File f : candidates) {
            if (!f.isFile()) continue;
            try {
                String head = Files.readString(f.toPath(), StandardCharsets.UTF_8);
                java.util.regex.Matcher m = java.util.regex.Pattern
                        .compile("APP_VERSION\\s*=\\s*\"([^\"]+)\"").matcher(head);
                if (m.find()) return m.group(1).trim();
            } catch (Throwable ignored) {}
        }
        return fallback;
    }

    private static void collectJavaFiles(File dir, List<File> out) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            if (k.isDirectory()) collectJavaFiles(k, out);
            else if (k.isFile() && k.getName().endsWith(".java")) out.add(k);
        }
    }

    public static void compileTree(File stageSrc, File stageOut, File tmpDir) throws IOException {
        if (!stageOut.isDirectory() && !stageOut.mkdirs()) {
            throw new IOException("Couldn't prepare the update output folder.");
        }
        List<File> javaFiles = new ArrayList<>();
        collectJavaFiles(stageSrc, javaFiles);
        if (javaFiles.isEmpty()) throw new IOException("No Java source files found in update.");
        Collections.sort(javaFiles);

        File sourcesList = new File(tmpDir, "sources.txt");
        StringBuilder sb = new StringBuilder();
        for (File jf : javaFiles) {
            sb.append('"').append(jf.getAbsolutePath().replace('\\', '/')).append("\"\n");
        }
        Files.write(sourcesList.toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));

        IOException firstErr = null;
        try {
            compileTreeWithMode(sourcesList, stageOut, true);
        } catch (IOException ex) {
            firstErr = ex;
            String msg = String.valueOf(ex.getMessage()).toLowerCase(Locale.ROOT);
            if (msg.contains("limit-modules") || msg.contains("invalid flag") || msg.contains("unrecognized option")) {
                compileTreeWithMode(sourcesList, stageOut, false);
                firstErr = null;
            }
        }
        if (firstErr != null) throw firstErr;
        File verifiedMain = new File(stageOut, "proton" + File.separator + "Main.class");
        if (!verifiedMain.isFile() || verifiedMain.length() <= 0) {
            throw new IOException("Staged compile produced no proton/Main.class \u2014 update aborted.");
        }
    }

    private static void compileTreeWithMode(File sourcesList, File stageOut, boolean limitModules) throws IOException {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        String atSources = "@" + sourcesList.getAbsolutePath();
        int rc = limitModules
                ? NetKit.trySystemJavaCompiler(err, "--limit-modules", "java.base,java.desktop",
                        "-encoding", "UTF-8", "-d", stageOut.getAbsolutePath(), atSources)
                : NetKit.trySystemJavaCompiler(err, "-encoding", "UTF-8",
                        "-d", stageOut.getAbsolutePath(), atSources);
        if (rc != Integer.MIN_VALUE) {
            if (rc != 0) {
                throw new IOException(compileError(new String(err.toByteArray(), StandardCharsets.UTF_8)));
            }
            return;
        }

        String javaHome = System.getProperty("java.home", "");
        File javac = new File(javaHome, "bin" + File.separator + "javac.exe");
        if (!javac.isFile()) javac = new File(javaHome, "bin" + File.separator + "javac");
        if (!javac.isFile()) javac = new File(javaHome + File.separator + ".." + File.separator + "bin" + File.separator + "javac.exe");
        if (!javac.isFile()) javac = new File(javaHome + File.separator + ".." + File.separator + "bin" + File.separator + "javac");
        if (!javac.isFile()) throw new IOException("Java compiler not found on this PC.");

        List<String> cmd = new ArrayList<>();
        cmd.add(javac.getAbsolutePath());
        if (limitModules) { cmd.add("--limit-modules"); cmd.add("java.base,java.desktop"); }
        cmd.add("-encoding"); cmd.add("UTF-8");
        cmd.add("-d"); cmd.add(stageOut.getAbsolutePath());
        cmd.add(atSources);

        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String log = readAll(p.getInputStream());
        try {
            if (!p.waitFor(120, TimeUnit.SECONDS)) {
                p.destroy();
                throw new IOException("Compiling the update timed out.");
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new IOException("The update was interrupted.");
        }
        if (p.exitValue() != 0) throw new IOException(compileError(log));
    }

    private static String compileError(String log) {
        String s = log == null ? "" : log.trim();
        if (s.isEmpty()) return "The new version didn't compile.";
        String pick = s;
        for (String line : s.split("\\R")) {
            if (line.contains("error:")) { pick = line.trim(); break; }
        }
        if (pick.length() > 110) pick = pick.substring(0, 107) + "\u2026";
        return "Update failed \u00B7 " + pick;
    }

    public static boolean isPackaged() {
        return "true".equalsIgnoreCase(System.getProperty("proton.packaged"));
    }

    /** Project root resolved from -Dproton.appdir when non-blank, falling back to current working directory. */
    public static File appDir() {
        String prop = System.getProperty("proton.appdir", "").trim();
        if (!prop.isEmpty()) {
            File d = new File(prop);
            if (d.isDirectory()) return d;
        }
        return Path.of("").toAbsolutePath().toFile();
    }

    public static File srcDir(File appDir) {
        return new File(appDir, "src");
    }

    public static File outDir(File appDir) {
        if (isPackaged()) {
            File cls = new File(appDir, "classes");
            if (!cls.isDirectory()) cls.mkdirs();
            return cls;
        }
        return new File(appDir, "out");
    }

    public static File classesDir(File appDir) {
        return outDir(appDir);
    }

    public static void copyFile(File from, File to) throws IOException {
        if (to.getParentFile() != null) Files.createDirectories(to.getParentFile().toPath());
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                Files.copy(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (IOException ex) {
                last = ex;
                try { Thread.sleep(150); } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        throw last;
    }

    public static void copyTree(File from, File to) throws IOException {
        File[] kids = from.listFiles();
        if (kids == null) return;
        if (!to.isDirectory() && !to.mkdirs()) throw new IOException("Couldn't write the update.");
        for (File k : kids) {
            File dst = new File(to, k.getName());
            if (k.isDirectory()) copyTree(k, dst);
            else if (k.getName().endsWith(".class")) copyFile(k, dst);
        }
    }

    public static void copyTreeAll(File from, File to) throws IOException {
        File[] kids = from.listFiles();
        if (kids == null) return;
        if (!to.isDirectory() && !to.mkdirs()) throw new IOException("Couldn't write the update.");
        for (File k : kids) {
            File dst = new File(to, k.getName());
            if (k.isDirectory()) copyTreeAll(k, dst);
            else copyFile(k, dst);
        }
    }

    public static void deleteTree(File f) {
        try {
            if (f == null || !f.exists()) return;
            File[] kids = f.listFiles();
            if (kids != null) for (File k : kids) deleteTree(k);
            f.delete();
        } catch (Throwable ignored) {}
    }

    private static String shortSha(String sha) {
        return sha == null ? "" : (sha.length() > 7 ? sha.substring(0, 7) : sha);
    }

    private static String unescapeJson(String s) {
        if (s == null) return "";
        return s.replace("\\n", " ").replace("\\t", " ")
                .replace("\\\"", "\"").replace("\\/", "/").replace("\\\\", "\\");
    }

    private static String readAll(InputStream in) throws IOException {
        try (InputStream i = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int n;
            while ((n = i.read(b)) > 0) out.write(b, 0, n);
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void set(int st, String msg) {
        state = st;
        message = msg == null ? "" : msg;
        if (st != FAILED) errorDetail = "";
        fire();
    }

    private static void fire() {
        Runnable r = repaintHook;
        if (r != null) {
            try { SwingUtilities.invokeLater(r); } catch (Throwable ignored) {}
        }
    }

    private static void fail(Throwable t) {
        if (t != null) t.printStackTrace(System.err);
        String cls = t == null ? "UpdateError" : t.getClass().getSimpleName();
        if (cls == null || cls.isEmpty()) cls = "UpdateError";
        String raw = t == null ? "" : String.valueOf(t.getMessage());
        if (raw == null || raw.trim().isEmpty() || "null".equals(raw)) {
            raw = "Couldn't check GitHub for updates.";
        }
        String singleLine = raw.replace('\r', ' ').replace('\n', ' ').trim();
        String shortReason = singleLine.length() > 96
                ? singleLine.substring(0, 93) + "..."
                : singleLine;
        errorDetail = cls + ": " + singleLine;
        set(FAILED, cls + ": " + shortReason);
    }

    /** Background auto-update watcher; does nothing while the slider is off. */
    public static void startAutoWatch() {
        synchronized (LOCK) {
            if (watching) return;
            watching = true;
        }
        Thread t = new Thread(() -> {
            try { Thread.sleep(8000); } catch (InterruptedException e) { return; }
            while (true) {
                try { if (auto) checkAsync(false); } catch (Throwable ignored) {}
                try { Thread.sleep(10L * 60L * 1000L); } catch (InterruptedException e) { return; }
            }
        }, "proton-update-watch");
        t.setDaemon(true);
        t.start();
    }

    private static final class Commit {
        String sha = "";
        String message = "";
    }
}
