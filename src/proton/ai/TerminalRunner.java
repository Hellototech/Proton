package proton.ai;

import proton.core.*;
import proton.core.AppState.CompanionAbort;
import proton.core.AppState.ExecutionMode;
import proton.core.AppState.LockSource;
import proton.core.AppState.Prefs;
import proton.docs.*;
import proton.automation.*;
import proton.automation.GeminiComputerUseEngine.MagneticSnapper;
import proton.automation.GeminiComputerUseEngine.SniperZoom;
import proton.automation.HumanCursor.ScreenCoords;
import proton.automation.RoutineEngine.TriggerMonitor;
import proton.automation.UiaOcrBridge.ScreenMap;
import proton.automation.UiaOcrBridge.UiaBridge;
import proton.live.*;

import javax.swing.*;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import javax.sound.sampled.*;
import java.awt.*;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
public final class TerminalRunner {

    public static final class ExecResult {
        public final String command;
        public final int exitCode;
        public final String stdout;
        public final String stderr;
        public final String combined;
        public final long durationMs;
        public final boolean stoppedByUser;
        public final boolean skippedByApproval;

        public ExecResult(String command, int exitCode, String stdout, String stderr, String combined,
                   long durationMs, boolean stoppedByUser, boolean skippedByApproval) {
            this.command = command == null ? "" : command;
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
            this.combined = combined == null ? "" : combined;
            this.durationMs = durationMs;
            this.stoppedByUser = stoppedByUser;
            this.skippedByApproval = skippedByApproval;
        }

        public String llmOutputSnippet() {
            String s = combined.trim();
            if (s.length() > 4000) return "\u2026(truncated)\n" + s.substring(s.length() - 4000);
            return s;
        }
    }

    public static final class ProcessSession {
        public volatile Process process;
        public volatile boolean stopRequested;
        private final Object lock = new Object();

        public void attach(Process p) {
            synchronized (lock) {
                this.process = p;
                this.stopRequested = false;
            }
        }

        public void clear() {
            synchronized (lock) {
                this.process = null;
            }
        }

        public boolean isAlive() {
            Process p = process;
            return p != null && p.isAlive();
        }

        public boolean sendStdin(String line) {
            Process p = process;
            if (p == null || !p.isAlive()) return false;
            try {
                OutputStream os = p.getOutputStream();
                os.write(((line == null ? "" : line) + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
                os.flush();
                return true;
            } catch (Throwable ex) {
                return false;
            }
        }

        public void killTree() {
            stopRequested = true;
            Process p = process;
            if (p != null) {
                try { p.descendants().forEach(ProcessHandle::destroyForcibly); } catch (Throwable ignored) {}
                try { p.destroyForcibly(); } catch (Throwable ignored) {}
            }
        }
    }

    private static final java.util.regex.Pattern RISKY_CMD_RX = java.util.regex.Pattern.compile(
            "(?i)(?:^|[\\s;&|()])("
            + "winget|choco|scoop|msiexec|"
            + "pip\\s+(?:install|uninstall)|pip3\\s+(?:install|uninstall)|"
            + "npm\\s+(?:install|i|uninstall|ci|update|run\\s+build)|pnpm\\s+(?:add|install|remove|update)|yarn\\s+(?:add|install|remove)|"
            + "cargo\\s+install|gem\\s+install|apt(?:-get)?\\s+(?:install|remove|purge)|brew\\s+(?:install|uninstall)|"
            + "rm|rmdir|del|erase|remove-item|move-item|copy-item|rename-item|new-item|set-content|add-content|out-file|"
            + "mkdir|md|mv|ren|format|diskpart|takeown|icacls|"
            + "git\\s+(?:push|reset|rebase|clean|checkout\\s+--|commit|merge)|"
            + "reg|regedit|taskkill|stop-process|kill|shutdown|restart-computer|stop-computer|"
            + "stop-service|start-service|restart-service|set-executionpolicy|netsh|sc\\s+(?:delete|stop|config)|"
            + "invoke-expression|iex|invoke-webrequest|irm|curl\\s+.*\\||wget\\s+.*\\|"
            + "clear-recyclebin"
            + ")(?:$|[\\s;&|()])"
            + "|(?<![\\d])>{1,2}\\s*\\S+"
            + "|\\|\\s*(?:iex|sh|bash|powershell|cmd)\\b");

    private static final java.util.regex.Pattern READ_ONLY_PREFIX_RX = java.util.regex.Pattern.compile(
            "(?i)^(?:"
            + "(?:ollama|java|javac|python|python3|py|node|npm|git|docker|kubectl|rustc|go|dotnet|gcc|g\\+\\+|cmake)\\s+(?:--version|-version|-v)\\b|"
            + "ollama\\s+(?:list|ps|show)\\b|"
            + "git\\s+(?:status|log|diff|branch|remote\\s+-v)\\b|"
            + "(?:where|which|dir|ls|pwd|whoami|hostname|ipconfig|ver|get-location|get-childitem|systeminfo|date|time|echo)\\b"
            + ")(?:[^;&|<>])*$");

    private TerminalRunner() {}

    public static boolean isRiskyCommand(String cmd) {
        if (cmd == null) return false;
        String c = cmd.trim();
        if (c.isEmpty()) return false;
        if (RISKY_CMD_RX.matcher(c).find()) return true;
        if (READ_ONLY_PREFIX_RX.matcher(c).find()) return false;
        return (c.contains("&&") || c.contains(";") || c.contains("|"))
                && c.toLowerCase(Locale.ROOT).matches(".*\\b(install|remove|delete|uninstall|push|kill|stop|rm|del)\\b.*");
    }

    public static File resolveCdTarget(String cmd, File curDir) {
        if (cmd == null) return null;
        String t = cmd.trim();
        String rest = null;
        if (t.equalsIgnoreCase("cd") || t.equalsIgnoreCase("pwd") || t.equalsIgnoreCase("get-location")) {
            return null;
        }
        String low = t.toLowerCase(Locale.ROOT);
        if (low.startsWith("cd /d ")) rest = t.substring(6).trim();
        else if (low.startsWith("cd ")) rest = t.substring(3).trim();
        else if (low.equals("cd..")) rest = "..";
        else if (low.startsWith("set-location ")) rest = t.substring(13).trim();
        else return null;

        if (rest.startsWith("\"") && rest.endsWith("\"") && rest.length() >= 2) {
            rest = rest.substring(1, rest.length() - 1).trim();
        } else if (rest.startsWith("'") && rest.endsWith("'") && rest.length() >= 2) {
            rest = rest.substring(1, rest.length() - 1).trim();
        }
        if (rest.isEmpty() || rest.contains("&&") || rest.contains(";") || rest.contains("|")) return null;
        if ("~".equals(rest)) return new File(System.getProperty("user.home", "."));
        File base = (curDir != null && curDir.isDirectory()) ? curDir : Brain.workspaceDir();
        File target = new File(rest);
        if (!target.isAbsolute()) target = new File(base, rest);
        try { target = target.getCanonicalFile(); } catch (Throwable ignored) {}
        return target;
    }

    public static ExecResult runShellSync(String cmd, File cwd, ProcessSession session,
                                   java.util.function.Consumer<String> onStdout,
                                   java.util.function.Consumer<String> onStderr,
                                   BooleanSupplier abortCheck) {
        String clean = cmd == null ? "" : cmd.trim();
        if (clean.isEmpty()) {
            return new ExecResult("", 0, "", "", "", 0L, false, false);
        }
        List<String> argv = AppState.isWin()
                ? Arrays.asList("powershell.exe", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", clean)
                : Arrays.asList("/bin/sh", "-c", clean);
        return runArgvSync(argv, clean, cwd, session, onStdout, onStderr, abortCheck);
    }

    public static ExecResult runArgvSync(List<String> argv, String displayCmd, File cwd, ProcessSession session,
                                  java.util.function.Consumer<String> onStdout,
                                  java.util.function.Consumer<String> onStderr,
                                  BooleanSupplier abortCheck) {
        long t0 = System.currentTimeMillis();
        StringBuilder outBuf = new StringBuilder();
        StringBuilder errBuf = new StringBuilder();
        StringBuilder combBuf = new StringBuilder();
        ProcessSession sess = session != null ? session : new ProcessSession();
        if (abortCheck != null && abortCheck.getAsBoolean()) {
            return new ExecResult(displayCmd, -1, "", "", "Stopped by user", 0L, true, false);
        }
        Process proc;
        try {
            ProcessBuilder pb = new ProcessBuilder(argv);
            if (cwd != null && cwd.isDirectory()) pb.directory(cwd);
            proc = pb.start();
            sess.attach(proc);
        } catch (IOException ex) {
            String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            if (onStderr != null) onStderr.accept(msg + "\n");
            return new ExecResult(displayCmd, 1, "", msg, msg, System.currentTimeMillis() - t0, false, false);
        }

        final Object combLock = new Object();
        Thread tOut = new Thread(() -> drainPipe(proc.getInputStream(), outBuf, combBuf, combLock, onStdout), "proton-term-out");
        Thread tErr = new Thread(() -> drainPipe(proc.getErrorStream(), errBuf, combBuf, combLock, onStderr), "proton-term-err");
        tOut.setDaemon(true);
        tErr.setDaemon(true);
        tOut.start();
        tErr.start();

        int rc = -1;
        boolean aborted = false;
        while (proc.isAlive()) {
            if (sess.stopRequested || (abortCheck != null && abortCheck.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
                aborted = true;
                sess.killTree();
                break;
            }
            try { proc.waitFor(80, TimeUnit.MILLISECONDS); }
            catch (InterruptedException ie) {
                aborted = true;
                sess.killTree();
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (!aborted) {
            try { rc = proc.exitValue(); } catch (Throwable ignored) {}
        }
        try { tOut.join(1200); } catch (InterruptedException ignored) {}
        try { tErr.join(1200); } catch (InterruptedException ignored) {}
        sess.clear();
        return new ExecResult(displayCmd, rc, outBuf.toString(), errBuf.toString(),
                combBuf.toString(), System.currentTimeMillis() - t0, aborted || sess.stopRequested, false);
    }

    private static void drainPipe(InputStream in, StringBuilder ownBuf, StringBuilder combBuf,
                                  Object combLock, java.util.function.Consumer<String> sink) {
        try (BufferedInputStream bis = new BufferedInputStream(in)) {
            byte[] buf = new byte[1024];
            int n;
            while ((n = bis.read(buf)) != -1) {
                String chunk = new String(buf, 0, n, StandardCharsets.UTF_8);
                if (ownBuf.length() < 24000) ownBuf.append(chunk);
                synchronized (combLock) {
                    if (combBuf.length() < 24000) combBuf.append(chunk);
                }
                if (sink != null) sink.accept(chunk);
            }
        } catch (Throwable ignored) {}
    }
}
