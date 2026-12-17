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
import java.awt.datatransfer.StringSelection;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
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
public class Brain {

    public interface IdeHandle {
        boolean isVisible();
        void disposeWindow();
        void setDebugContext(Brain b, java.util.function.Consumer<Boolean> thinkingHook);
        void openFile(File f);
        void openProjectFiles(List<CodeFile> files, List<File> savedFiles, int primaryIdx);
        String getCode();
        String getFileName();
        String getLang();
        void begin(String file, String lang, boolean keepCode);
        void logWarn(String msg);
        void setWorkspaceFile(File f);
        void applyDiff(String oldCode, String newCode);
        void writeCode(String text, boolean animate);
        void clearErrorOutput();
        void status(String text, Color c);
        void runOrStopAction();
    }

    public interface WarmTtsHandle {
        void stop();
        boolean speak(String text, Runnable onAudioStart);
        void warmUpAsync();
        void shutdown();
    }

    public interface UiBridge {
        IdeHandle createIdeWindow();
        WarmTtsHandle createWarmTts();
        Color ideOkColor();
        Color ideErrColor();
        String ideNorm(String s);
        String[] ideSplitLines(String s);
        void clipboardWriteText(String s);
        String clipboardReadText();
        BufferedImage clipboardReadImage();
        void showClipboardCard(String title, Color accent, String result, boolean autoCopied,
                               String originalClip, java.util.function.Consumer<String> onOpenInIde);
        boolean shouldOpenLiquidGlassSheet(String reply);
        void showMemoryToast(String title, String subtitle, int kind);
        boolean suspendMemoryToast();
        void resumeMemoryToast();
        boolean suspendActionPill();
        void resumeActionPill();
        void showApprovalDialog(String name, String title, String desc, List<String> risks,
                                String code, Runnable onApprove, Runnable onDeny);
        void closeApprovalDialog(String name);
        void showDryRunPreview(int x, int y, String tag);
        void flashBeforeClick(int x, int y, LockSource source, String actionTag);
        boolean isTargetRingEnabled();
        Color memoryRingColor();
        Font memoryLabelFont(float size);
    }
    public static volatile UiBridge uiBridge;

    private static String bridgeIdeNorm(String s) {
        if (uiBridge != null) return uiBridge.ideNorm(s);
        return s == null ? "" : s.replace("\r\n", "\n").replace('\r', '\n');
    }
    private static String[] bridgeIdeSplitLines(String s) {
        if (uiBridge != null) return uiBridge.ideSplitLines(s);
        return bridgeIdeNorm(s).split("\n", -1);
    }
    private static Color bridgeIdeOkColor() {
        return uiBridge != null ? uiBridge.ideOkColor() : new Color(0x34D399);
    }
    private static Color bridgeIdeErrColor() {
        return uiBridge != null ? uiBridge.ideErrColor() : new Color(0xEF4444);
    }

    public static final String GOOGLE_BASE        = "https://generativelanguage.googleapis.com/v1beta";
    public static final String GEMINI_PRO         = "gemini-3.8-flash";
    public static final String GEMINI_FAST        = "gemini-3.5-flash-lite";
    public static final String GEMINI_STT         = "gemini-3.5-transcribe";
    public static final String GEMINI_TTS         = "gemini-2.5-flash-preview-tts";
    public static final String GEMINI_TTS_PRO     = "gemini-2.5-pro-preview-tts";
    public static final String GOOGLE_TTS_URL     = "https://texttospeech.googleapis.com/v1/text:synthesize";
    public static final String GTRANSLATE_TTS_URL = "https://translate.google.com/translate_tts";

    public static final String OPENROUTER_BASE = "https://openrouter.ai/api/v1";
    public static final String OR_MODEL        = "nvidia/nemotron-3.5-super-vl:free";
    public static final String OR_CODE_MODEL   = "nvidia/nemotron-3-ultra-550b-a55b:free";
    public static final String OR_TTS_MODEL    = "fish-audio/s3-pro:free";
    public static final String DEFAULT_OPENROUTER_VOICE = "536d3a5e000945adb7038665781a4aca";
    public static final String DEFAULT_GEMINI_VOICE     = "Puck";
    public static final String OR_REFERER      = "https://tryprotonai.pages.dev";
    public static final String OR_TITLE        = "PROTON AI";

    public static String openrouterVoice() {
        String v = Prefs.getString("openrouterVoice", "").trim();
        return v.isEmpty() ? DEFAULT_OPENROUTER_VOICE : v;
    }

    public static final class Target {
        public final boolean google;
        public final String model;
        public Target(boolean google, String model) { this.google = google; this.model = model; }
        @Override public String toString() { return (google ? "google:" : "openrouter:") + model; }
    }

    public static final class ApiException extends Exception {
        private static final long serialVersionUID = 1L;
        public final String provider;
        public final int status;
        public ApiException(String provider, int status, String body) {
            super(provider + " " + status + ": " + shortStr(body));
            this.provider = provider;
            this.status = status;
        }
        public boolean isRetryable() { return status == 429 || status == 502 || status == 503; }
    }

    public static class ChatMsg { public final String role, content; public ChatMsg(String r, String c) { role = r; content = c; } }
    public static class Step { public String action = ""; public String target = ""; public long waitMs = 0; }
    public static class Plan { public String speech = ""; public List<Step> steps = new ArrayList<>(); }

    public final String googleKey;
    public final String openrouterKey;
    public final List<ChatMsg> history = new ArrayList<>();
    public static final int HISTORY_MAX = 20;
    public final Object planLock = new Object();

    public volatile String sLastApp = "", sLastWindow = "", sLastTyped = "", sLastTopic = "";

    // Phase 2 Module C: fast foreground-window resolver with 500ms TTL.
    private static volatile String fgCacheTitle = "";
    private static volatile long fgCacheTime = 0L;
    private static final long FG_TTL_MS = 500L;

    /** Fast active-window title resolver (Windows User32 via PowerShell). Cached 500ms. */
    public static String getForegroundTitle() {
        long now = System.currentTimeMillis();
        if (now - fgCacheTime < FG_TTL_MS) return fgCacheTitle;
        String title = "";
        if (isWin()) {
            try {
                String script =
                    "$ErrorActionPreference='SilentlyContinue'\n" +
                    "Add-Type @\"\n" +
                    "using System;\nusing System.Runtime.InteropServices;\n" +
                    "public class FGWin { [DllImport(\"user32.dll\")] public static extern IntPtr GetForegroundWindow(); }\n" +
                    "\"@\n" +
                    "$hwnd = [FGWin]::GetForegroundWindow()\n" +
                    "$p = Get-Process | Where-Object { $_.MainWindowHandle -eq $hwnd } | Select-Object -First 1\n" +
                    "if ($p) { $p.MainWindowTitle }";
                ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile",
                        "-ExecutionPolicy", "Bypass", "-Command", "-");
                pb.redirectErrorStream(true);
                Process p = pb.start();
                try (OutputStream os = p.getOutputStream()) {
                    os.write(script.getBytes(StandardCharsets.UTF_8));
                }
                boolean done = p.waitFor(2, TimeUnit.SECONDS);
                String out = "";
                if (done) {
                    try (InputStream in = p.getInputStream()) {
                        out = readStr(in);
                    }
                } else {
                    p.destroyForcibly();
                }
                if (out != null) title = out.trim();
            } catch (Throwable ignored) {
                title = "";
            }
        }
        fgCacheTitle = title == null ? "" : title;
        fgCacheTime = System.currentTimeMillis();
        return fgCacheTitle;
    }

    // speech playback control (barge-in) & TTS circuit breakers
    public static final byte[] TTS_EOF = new byte[0];
    public volatile boolean speechCancelled = false;
    public volatile long openrouterTtsBlockedUntil = 0L;
    public volatile long geminiTtsBlockedUntil = 0L;
    public volatile long geminiTtsProBlockedUntil = 0L;
    public volatile long cloudTtsBlockedUntil = 0L;
    public volatile Clip activeClip;
    public volatile SourceDataLine activeLine;
    public volatile Process speechProc;
    public final WarmTtsHandle warmWinTts = (uiBridge != null ? uiBridge.createWarmTts() : null);
    public final List<TtsStream> activeTtsStreams = java.util.Collections.synchronizedList(new ArrayList<>());

    public static final class TtsStream {
        public final java.util.concurrent.BlockingQueue<byte[]> queue = new java.util.concurrent.LinkedBlockingQueue<>();
        public volatile AudioFormat format = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, 24000f, 16, 1, 2, 24000f, false);
        public volatile Throwable error;
        public volatile boolean ready = false;
        public volatile boolean closed = false;
        public volatile boolean hasAudio = false;
        public volatile HttpURLConnection conn;
        public final Object readyLock = new Object();

        public void signalReady() {
            ready = true;
            synchronized (readyLock) { readyLock.notifyAll(); }
        }

        public void abort() {
            closed = true;
            queue.clear();
            queue.offer(TTS_EOF);
            HttpURLConnection c = conn;
            if (c != null) { try { c.disconnect(); } catch (Throwable ignored) {} }
            signalReady();
        }
    }

    /* ---- Corner Mini-Orb Companion HUD hooks (wired by ProtonFrame) ---- */
    public interface CompanionHooks {
        public boolean shouldAccompany(int stepCount);
        public void enter(int totalSteps);
        public void onStep(int index, int total, String action, String target);
        public default void onMissionHud(String headline, String subtitle) {}
        public default void onPause(boolean paused, String reason) {}
        public default void onConfirmPause(String reason) { onPause(true, reason); }
        public default boolean isPaused() { return false; }
        public void onDone();
        public void exit(boolean completed);
        public boolean isAborted();
    }
    public volatile CompanionHooks companion;

    /* ---- PROTON's own standalone mini-IDE ---- */
    public interface TerminalHost {
        public void ensureVisible();
        public TerminalRunner.ExecResult execute(String cmd, boolean requireApproval, BooleanSupplier abortCheck);
        public boolean isVisible();
    }
    public volatile TerminalHost terminalHost;
    public volatile TerminalRunner.ExecResult lastShellResult;
    public volatile boolean lastReplyWasShell = false;

    public volatile IdeHandle codeIde;
    public volatile java.util.function.Consumer<Boolean> debugThinking;
    public volatile java.util.function.Consumer<DiagnosticsData> diagnosticsPresenter;
    public volatile java.util.function.Consumer<Boolean> onLocalBadgeChanged;
    public volatile BooleanSupplier abortChecker;
    public volatile boolean lastCallUsedLocal = false;
    public volatile String ideFile = "";
    public volatile String ideLang = "";
    public volatile String ideCode = "";
    public volatile boolean ideActive = false;
    public volatile boolean lastReplyWasActionOrLocal = false;

    public static final class GeneratedFileInfo {
        public final File file;
        public final String formatBadge;
        public final String summary;
        public GeneratedFileInfo(File file, String formatBadge, String summary) {
            this.file = file;
            this.formatBadge = formatBadge;
            this.summary = summary == null ? "" : summary;
        }
    }
    public volatile GeneratedFileInfo lastGeneratedFile = null;

    public void disposeIde() {
        IdeHandle w = codeIde;
        codeIde = null;
        if (w != null) {
            try { w.disposeWindow(); } catch (Throwable ignored) {}
        }
    }

    // Dock timing: keep the mini-orb docked long enough for the target app to finish.
    public static final long MIN_DOCK_MS    = 5000;  // minimum time docked for an LLM action plan
    public static final long DONE_LINGER_MS = 1800;  // extra hold after the last step finishes
    public volatile boolean dockActive   = false;    // companion currently docked (either path)
    public volatile boolean reflexDocked = false;    // docked on demand by a reflex action
    public volatile long    reflexLinger = 0L;       // how long to stay docked after a reflex action
    public volatile boolean skipLinger   = false;    // vision path: expand right away once the answer is ready
    public volatile String  lastScreenDesc = "";     // last thing the vision model saw (for follow-ups)
    public volatile long    lastScreenTime = 0L;

    private static final java.util.regex.Pattern YT_VIDEO_ID_RX = java.util.regex.Pattern.compile(
            "\"videoId\"\\s*:\\s*\"([a-zA-Z0-9_-]{11})\"");
    private static final java.util.regex.Pattern YT_PLAY_Q1 = java.util.regex.Pattern.compile(
            "^(?:play|watch|open)\\s+(.+?)\\s+(?:on|in)\\s+youtube(?:\\s+(?:please|for\\s+me|now))?$");
    private static final java.util.regex.Pattern YT_PLAY_Q2 = java.util.regex.Pattern.compile(
            "^youtube\\s+(?:play|watch)\\s+(.+?)$");
    private static final java.util.regex.Pattern YT_PLAY_Q3 = java.util.regex.Pattern.compile(
            "^(?:open|launch)\\s+youtube\\s+and\\s+(?:play|watch)\\s+(.+?)$");
    public static volatile String youtubeSearchBase = "https://www.youtube.com";
    public static volatile java.util.function.Consumer<String> testUrlSink = null;

    public static String extractYoutubePlayQuery(String norm) {
        if (norm == null || norm.trim().isEmpty()) return null;
        String n = norm.trim().toLowerCase(Locale.ROOT);
        String q = null;
        java.util.regex.Matcher m1 = YT_PLAY_Q1.matcher(n);
        if (m1.matches()) q = m1.group(1).trim();
        if (q == null) {
            java.util.regex.Matcher m2 = YT_PLAY_Q2.matcher(n);
            if (m2.matches()) q = m2.group(1).trim();
        }
        if (q == null) {
            java.util.regex.Matcher m3 = YT_PLAY_Q3.matcher(n);
            if (m3.matches()) q = m3.group(1).trim();
        }
        if (q == null || q.isEmpty()) return null;
        q = q.replaceAll("^(?:the|a|an)\\s+", "").trim();
        if (q.isEmpty() || q.equals("it") || q.equals("this") || q.equals("that")
                || q.equals("video") || q.equals("first one") || q.equals("youtube")) return null;
        if (q.matches(".*\\band\\s+(?:open|close|launch|kill|lock|mute|unmute|screenshot|type|write|run)\\b.*")) return null;
        return q;
    }

    public static String fetchFirstYoutubeVideoId(String query) {
        if (query == null || query.trim().isEmpty()) return null;
        try {
            String base = youtubeSearchBase == null || youtubeSearchBase.trim().isEmpty()
                    ? "https://www.youtube.com" : youtubeSearchBase.replaceAll("/+$", "");
            String searchUrl = base + "/results?search_query=" + enc(query.trim());
            Map<String, String> hdrs = new LinkedHashMap<>();
            hdrs.put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36");
            hdrs.put("Accept-Language", "en-US,en;q=0.9");
            NetKit.HttpRes resp = NetKit.get(searchUrl, hdrs, 4000, 4000, true, false, null);
            if (resp.statusCode < 200 || resp.statusCode >= 300 || resp.body.isEmpty()) return null;
            java.util.regex.Matcher m = YT_VIDEO_ID_RX.matcher(resp.body);
            if (m.find()) return m.group(1);
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean needsDock(String a) {
        switch (a) {
            case "openapp": case "openurl": case "search": case "youtube": case "type":
            case "press": case "hotkey": case "closeapp": case "focus": case "click":
            case "doubleclick": case "rightclick": case "scroll": case "findclick":
            case "findmove": case "move": case "moverel":
            case "finddoubleclick": case "bluej": case "gui":
                return true;
            default: return false;
        }
    }

    /** Dock to the corner orb before ANY desktop-touching action (even a tiny type),
     *  so keyboard focus stays with the app being driven. */
    private void ensureDocked(String action, String target) {
        CompanionHooks h = companion;
        if (h == null || dockActive) return;
        dockActive = true;
        reflexDocked = true;
        try {
            h.enter(1);
            try { h.onStep(0, 1, action, target); } catch (Throwable ignored) {}
            Thread.sleep(320); // let the glide settle so focus is released to the target app
        } catch (Throwable ignored) {}
        long linger;
        switch (action == null ? "" : action) {
            case "openurl": case "search": case "youtube": linger = 4500; break;
            case "openapp": linger = 3000; break;
            case "type": linger = 1800; break;
            case "closeapp": linger = 1200; break;
            default: linger = 1500;
        }
        if (linger > reflexLinger) reflexLinger = linger;
    }

    /** Holds the dock after a reflex action, then glides back to the full window. */
    private void finishReflexDock() {
        if (!reflexDocked) return;
        CompanionHooks h = companion;
        boolean aborted = false;
        try {
            if (h != null) { try { h.onDone(); } catch (Throwable ignored) {} }
            sleepAbortable(skipLinger ? 250 : Math.max(reflexLinger, DONE_LINGER_MS));
        } catch (CompanionAbort a) {
            aborted = true;
        } finally {
            skipLinger = false;
            reflexDocked = false;
            dockActive = false;
            reflexLinger = 0L;
            try { if (h != null) h.exit(!aborted); } catch (Throwable ignored) {}
            try { Thread.sleep(320); } catch (InterruptedException ignored) {}
        }
    }

    /** Abort-aware sleep: waits in slices so a mini-orb click aborts promptly. */
    public void sleepAbortable(long ms) throws CompanionAbort {
        if (ms <= 0) return;
        long deadline = System.currentTimeMillis() + Math.min(ms, 60000);
        long remaining = Math.min(ms, 60000);
        while (remaining > 0) {
            CompanionHooks h = companion;
            if (h != null && h.isAborted()) throw new CompanionAbort();
            long slice = Math.min(100, remaining);
            try { Thread.sleep(slice); } catch (InterruptedException ie) { throw new CompanionAbort(); }
            remaining = deadline - System.currentTimeMillis();
        }
    }

    public Brain(String gk, String ork) {
        this.googleKey = AppState.cleanKey(gk);
        this.openrouterKey = AppState.cleanKey(ork);
        warmUp(); startSkillRuntime();
    }
    public boolean hasGoogle() { return !googleKey.isEmpty(); }
    public boolean hasOpenRouter() { return !openrouterKey.isEmpty(); }
    public boolean hasKey() { return hasGoogle() || hasOpenRouter(); }
    public boolean hasAnyAi() { return hasKey() || LocalAiKit.isLocalOnly() || (LocalAiKit.isHybrid() && LocalAiKit.hasUsableServer()); }
    public void log(String m) { System.out.println("[proton] " + m); }

    public boolean isTaskAborted() {
        CompanionHooks h = companion;
        if (h != null && h.isAborted()) return true;
        BooleanSupplier chk = abortChecker;
        return (chk != null && chk.getAsBoolean()) || Thread.currentThread().isInterrupted();
    }

    public void markLocalBadge(boolean fallbackUsed) {
        LocalAiKit.setFallbackActive(fallbackUsed && LocalAiKit.isHybrid());
        java.util.function.Consumer<Boolean> cb = onLocalBadgeChanged;
        if (cb != null) cb.accept(LocalAiKit.isLocalBadgeActive());
    }

    public static boolean isHybridFallbackError(Throwable ex) {
        if (ex == null) return true;
        Throwable cur = ex;
        while (cur != null) {
            if (cur instanceof java.net.ConnectException
                    || cur instanceof java.net.UnknownHostException
                    || cur instanceof java.net.SocketTimeoutException
                    || cur instanceof java.net.NoRouteToHostException
                    || cur instanceof javax.net.ssl.SSLException) {
                return true;
            }
            if (cur instanceof ApiException) {
                ApiException ae = (ApiException) cur;
                if (ae.isRetryable() || ae.status == 504) return true;
                // In Hybrid mode, if a local server is running and cloud auth fails, also fall back gracefully.
                if (LocalAiKit.hasUsableServer()) return true;
            }
            String m = cur.getMessage();
            if (m != null) {
                String lo = m.toLowerCase(Locale.ROOT);
                if (lo.contains("no api key") || lo.contains("429") || lo.contains("rate limit")
                        || lo.contains("timed out") || lo.contains("connection refused")
                        || lo.contains("network") || lo.contains("unreachable")) {
                    return true;
                }
            }
            cur = cur.getCause();
        }
        return LocalAiKit.hasUsableServer();
    }

    /* ============================================================
     * OPENROUTER (OpenAI-compatible) + GOOGLE AI STUDIO (Gemini)
     * ============================================================ */

    public HttpURLConnection orConn(String path, int readTimeoutMs) throws Exception {
        HttpURLConnection c = (HttpURLConnection)
                URI.create(OPENROUTER_BASE + path).toURL().openConnection();
        c.setRequestProperty("Authorization", "Bearer " + openrouterKey);
        c.setRequestProperty("HTTP-Referer", OR_REFERER);
        c.setRequestProperty("X-Title", OR_TITLE);
        c.setConnectTimeout(20000);
        c.setReadTimeout(readTimeoutMs);
        return c;
    }

    public String orPostJson(String path, String json, int readTimeoutMs) throws Exception {
        Map<String, String> hdrs = new LinkedHashMap<>();
        hdrs.put("Authorization", "Bearer " + openrouterKey);
        hdrs.put("HTTP-Referer", OR_REFERER);
        hdrs.put("X-Title", OR_TITLE);
        NetKit.HttpRes res = NetKit.postJson(
                OPENROUTER_BASE + path, json, hdrs, 20_000, readTimeoutMs, false, this::isAborted);
        if (res.statusCode >= 400) throw new ApiException("openrouter", res.statusCode, res.body);
        return res.body;
    }

    public byte[] orPostBytes(String path, String json, int readTimeoutMs) throws Exception {
        HttpURLConnection c = orConn(path, readTimeoutMs);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        try (OutputStream o = c.getOutputStream()) {
            o.write(json.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        if (code >= 400) {
            throw new ApiException("openrouter", code, readStr(c.getErrorStream()));
        }
        return readBytes(c.getInputStream());
    }

    public static boolean isNemotronModel(String model) {
        return model != null && model.toLowerCase(Locale.ROOT).contains("nemotron");
    }

    public static String stripThinkingKwargs(String json) {
        if (json == null) return "";
        return json.replace(",\"chat_template_kwargs\":{\"enable_thinking\":false}", "")
                   .replace("\"chat_template_kwargs\":{\"enable_thinking\":false},", "");
    }

    public String orPostJsonWithThinkingFallback(String path, String json, int readTimeoutMs) throws Exception {
        try {
            return orPostJson(path, json, readTimeoutMs);
        } catch (ApiException ae) {
            String msg = String.valueOf(ae.getMessage()).toLowerCase(Locale.ROOT);
            if ((ae.status == 400 || ae.status == 422) && json != null && json.contains("chat_template_kwargs")
                    && (msg.contains("chat_template_kwargs") || msg.contains("unknown") || msg.contains("extra") || msg.contains("invalid"))) {
                return orPostJson(path, stripThinkingKwargs(json), readTimeoutMs);
            }
            throw ae;
        }
    }

    public String orComplete(String model, String msgsJson, int maxTokens, double temp) throws Exception {
        return orComplete(model, msgsJson, maxTokens, temp, false);
    }

    public String orComplete(String model, String msgsJson, int maxTokens, double temp, boolean fastGrounding) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("{\"model\":").append(js(model)).append(",\"messages\":[").append(msgsJson).append("],")
          .append("\"max_tokens\":").append(maxTokens).append(",\"temperature\":").append(temp);
        if (fastGrounding && isNemotronModel(model)) {
            sb.append(",\"chat_template_kwargs\":{\"enable_thinking\":false}");
        }
        sb.append('}');
        String res = orPostJsonWithThinkingFallback("/chat/completions", sb.toString(), 120000);
        Object content = dig(jparse(res), "choices", 0, "message", "content");
        if (content == null || content.toString().trim().isEmpty())
            throw new Exception("openrouter returned empty content");
        return content.toString();
    }

    public static final int CODE_MAX_TOKENS      = 16384;
    public static final int CODE_READ_TIMEOUT_MS = 180_000;

    public static final class StreamResult {
        public final String text;
        public final String finishReason;
        public final Target target;
        public StreamResult(String text, String finishReason, Target target) {
            this.text = text == null ? "" : text;
            this.finishReason = finishReason == null ? "" : finishReason;
            this.target = target;
        }
    }

    public String orStream(String model, String msgsJson, int maxTokens, double temp,
                    boolean unusedShowThoughts) throws Exception {
        return orStreamMeta(model, msgsJson, maxTokens, temp, null).text;
    }

    public StreamResult orStreamMeta(String model, String msgsJson, int maxTokens, double temp,
                              Target target) throws Exception {
        HttpURLConnection c = orConn("/chat/completions", CODE_READ_TIMEOUT_MS);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "text/event-stream");
        String body = "{\"model\":" + js(model) + ",\"messages\":[" + msgsJson + "],"
                    + "\"stream\":true,\"max_tokens\":" + maxTokens + ",\"temperature\":" + temp + "}";
        try (OutputStream o = c.getOutputStream()) {
            o.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        if (code >= 400) {
            throw new ApiException("openrouter", code, readStr(c.getErrorStream()));
        }
        StringBuilder answer = new StringBuilder();
        String finishReason = "";
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty() || line.startsWith(":")) continue;
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if ("[DONE]".equals(data)) break;
                try {
                    Object root = jparse(data);
                    Object ct = dig(root, "choices", 0, "delta", "content");
                    if (ct != null) answer.append(ct.toString());
                    Object fr = dig(root, "choices", 0, "finish_reason");
                    if (fr != null && !fr.toString().isEmpty()) finishReason = fr.toString();
                } catch (Throwable ignored) {}
            }
        }
        return new StreamResult(answer.toString(), finishReason, target);
    }

    public String googlePostRaw(String model, String method, String jsonBody, int readTimeoutMs) throws Exception {
        String url = GOOGLE_BASE + "/models/" + enc(model) + ":" + method + "?key=" + enc(googleKey);
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(readTimeoutMs);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "application/json");
        try (OutputStream o = c.getOutputStream()) {
            o.write(jsonBody.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        InputStream in = (code >= 400) ? c.getErrorStream() : c.getInputStream();
        String body = readStr(in);
        if (code >= 400) throw new ApiException("google", code, body);
        return body;
    }

    @SuppressWarnings("unchecked")
    public static String toGeminiBody(String msgsJson, int maxTokens, double temp,
                               boolean includeThoughts, String toolsJson) {
        StringBuilder sys = new StringBuilder();
        List<String> roles = new ArrayList<>();
        List<StringBuilder> parts = new ArrayList<>();
        try {
            Object parsed = jparse("[" + msgsJson + "]");
            if (parsed instanceof List) {
                for (Object item : (List<?>) parsed) {
                    if (!(item instanceof Map)) continue;
                    Map<String, Object> m = (Map<String, Object>) item;
                    String role = m.get("role") == null ? "user" : m.get("role").toString();
                    Object co = m.get("content");
                    String content = co == null ? "" : co.toString();
                    if ("system".equals(role)) {
                        if (!content.isEmpty()) {
                            if (sys.length() > 0) sys.append("\n\n");
                            sys.append(content);
                        }
                        continue;
                    }
                    String gRole = "assistant".equals(role) ? "model" : "user";
                    if (!roles.isEmpty() && roles.get(roles.size() - 1).equals(gRole)) {
                        parts.get(parts.size() - 1).append(",{\"text\":").append(js(content)).append("}");
                    } else {
                        roles.add(gRole);
                        parts.add(new StringBuilder("{\"text\":").append(js(content)).append("}"));
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (roles.isEmpty()) {
            roles.add("user");
            parts.add(new StringBuilder("{\"text\":\" \"}"));
        }
        StringBuilder out = new StringBuilder("{");
        if (sys.length() > 0) {
            out.append("\"systemInstruction\":{\"parts\":[{\"text\":").append(js(sys.toString())).append("}]},");
        }
        out.append("\"contents\":[");
        for (int i = 0; i < roles.size(); i++) {
            if (i > 0) out.append(',');
            out.append("{\"role\":").append(js(roles.get(i))).append(",\"parts\":[").append(parts.get(i)).append("]}");
        }
        out.append("],\"generationConfig\":{\"temperature\":").append(temp)
           .append(",\"maxOutputTokens\":").append(maxTokens);
        if (includeThoughts) {
            out.append(",\"thinkingConfig\":{\"includeThoughts\":true}");
        }
        out.append("}");
        if (toolsJson != null && !toolsJson.isEmpty()) {
            out.append(",\"tools\":").append(toolsJson);
        }
        out.append("}");
        return out.toString();
    }

    public static String extractGeminiText(String body) {
        if (body == null || body.trim().isEmpty()) return "";
        Object root = jparse(body);
        Object parts = dig(root, "candidates", 0, "content", "parts");
        if (!(parts instanceof List)) return "";
        StringBuilder out = new StringBuilder();
        for (Object po : (List<?>) parts) {
            if (!(po instanceof Map)) continue;
            Map<?, ?> pm = (Map<?, ?>) po;
            if (Boolean.TRUE.equals(pm.get("thought"))) continue;
            Object t = pm.get("text");
            if (t != null) out.append(t.toString());
        }
        return out.toString();
    }

    public String googleComplete(String model, String msgsJson, int maxTokens, double temp) throws Exception {
        String body = toGeminiBody(msgsJson, maxTokens, temp, false, null);
        String res = googlePostRaw(model, "generateContent", body, 120000);
        String txt = extractGeminiText(res);
        if (txt.trim().isEmpty()) throw new Exception("google returned empty content");
        return txt;
    }

    public String googleStream(String model, String msgsJson, int maxTokens, double temp,
                        boolean unusedShowThoughts) throws Exception {
        return googleStreamMeta(model, msgsJson, maxTokens, temp, null).text;
    }

    public StreamResult googleStreamMeta(String model, String msgsJson, int maxTokens, double temp,
                                  Target target) throws Exception {
        String url = GOOGLE_BASE + "/models/" + enc(model)
                   + ":streamGenerateContent?alt=sse&key=" + enc(googleKey);
        HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(20000);
        c.setReadTimeout(CODE_READ_TIMEOUT_MS);
        c.setRequestProperty("Content-Type", "application/json");
        c.setRequestProperty("Accept", "text/event-stream");
        String body = toGeminiBody(msgsJson, maxTokens, temp, false, null);
        try (OutputStream o = c.getOutputStream()) {
            o.write(body.getBytes(StandardCharsets.UTF_8));
        }
        int code = c.getResponseCode();
        if (code >= 400) {
            throw new ApiException("google", code, readStr(c.getErrorStream()));
        }
        StringBuilder answer = new StringBuilder();
        String finishReason = "";
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.isEmpty() || line.startsWith(":")) continue;
                if (!line.startsWith("data:")) continue;
                String data = line.substring(5).trim();
                if (data.isEmpty() || "[DONE]".equals(data)) continue;
                try {
                    Object root = jparse(data);
                    Object parts = dig(root, "candidates", 0, "content", "parts");
                    if (parts instanceof List) {
                        for (Object po : (List<?>) parts) {
                            if (!(po instanceof Map)) continue;
                            Map<?, ?> pm = (Map<?, ?>) po;
                            if (Boolean.TRUE.equals(pm.get("thought"))) continue;
                            Object t = pm.get("text");
                            if (t != null && !t.toString().isEmpty()) {
                                answer.append(t.toString());
                            }
                        }
                    }
                    Object fr = dig(root, "candidates", 0, "finishReason");
                    if (fr != null && !fr.toString().isEmpty()) finishReason = fr.toString();
                } catch (Throwable ignored) {}
            }
        }
        return new StreamResult(answer.toString(), finishReason, target);
    }

    public static final java.util.regex.Pattern CODE_ROUTING_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(code|coding|program|programming|script|function|method|class|interface|struct|"
      + "enum|debug|compile|compiler|refactor|algorithm|regex|stack ?trace|exception|syntax|"
      + "bug|error|snippet|variable|loop|recursion|pointer|async|promise|sql|query|html|css|"
      + "javascript|typescript|python|java|c\\+\\+|cpp|csharp|golang|rust|kotlin|powershell|batch|bash|api|json|yaml|ide)\\b");

    public boolean isCodingContext(String t) {
        if (t != null && isVisionQuestion(t)) return false;
        if (ideActive) return true;
        IdeHandle w = codeIde;
        if (w != null && w.isVisible()) return true;
        if (t == null) return false;
        if (isCodeWriteTask(t) || isCodeFollowUp(t) || isDebugPrompt(t)) return true;
        if (CODE_EXT_RX.matcher(t).find() || CODE_ARTIFACT_RX.matcher(t).find()) return true;
        return CODE_ROUTING_RX.matcher(t).find();
    }

    public Target codingPreferred() {
        return hasOpenRouter() ? new Target(false, OR_CODE_MODEL) : null;
    }

    public List<Target> fastTargets() {
        List<Target> list = new ArrayList<>();
        if (hasGoogle()) list.add(new Target(true, GEMINI_FAST));
        if (hasOpenRouter()) list.add(new Target(false, OR_MODEL));
        if (hasGoogle()) list.add(new Target(true, GEMINI_PRO));
        return list;
    }

    public List<Target> deepTargets() {
        List<Target> list = new ArrayList<>();
        if (hasOpenRouter()) list.add(new Target(false, OR_MODEL));
        if (hasGoogle()) list.add(new Target(true, GEMINI_PRO));
        if (hasGoogle()) list.add(new Target(true, GEMINI_FAST));
        return list;
    }

    public List<Target> codeTargets() {
        List<Target> list = new ArrayList<>();
        if (hasOpenRouter()) {
            list.add(new Target(false, OR_CODE_MODEL));
            list.add(new Target(false, OR_MODEL));
        }
        if (hasGoogle()) list.add(new Target(true, GEMINI_PRO));
        if (hasGoogle()) list.add(new Target(true, GEMINI_FAST));
        return list;
    }

    public List<Target> visionCandidates() {
        List<Target> list = new ArrayList<>();
        if (hasGoogle() && !VisionModelRouter.isExternalSelected()) {
            for (String gm : VisionModelRouter.googleVisionCascade()) {
                list.add(new Target(true, gm));
            }
        }
        if (hasOpenRouter()) list.add(new Target(false, OR_MODEL));
        if (hasGoogle() && VisionModelRouter.isExternalSelected()) {
            list.add(new Target(true, GEMINI_PRO));
            list.add(new Target(true, GEMINI_FAST));
        }
        return list;
    }

    public String activeLocalRuntimeLine() {
        LocalAiKit.DetectResult dr = LocalAiKit.lastDetect;
        if (dr == null && (LocalAiKit.isLocalOnly() || LocalAiKit.isHybrid())) {
            try { dr = LocalAiKit.detect(); } catch (Throwable ignored) {}
        }
        String provKey = (dr != null && !dr.activeProvider.isEmpty()) ? dr.activeProvider : LocalAiKit.localProvider;
        String provName = LocalAiKit.providerDisplayName(provKey);
        if (LocalAiKit.PROV_AUTO.equals(provKey) || "Local AI".equals(provName)) {
            provName = (dr != null && LocalAiKit.PROV_LMSTUDIO.equals(dr.activeProvider)) ? "LM Studio" : "Ollama";
        }
        String model = LocalAiKit.effectiveModel(dr);
        if ((model == null || model.isEmpty()) && LocalAiKit.localModel != null && !LocalAiKit.localModel.trim().isEmpty()) {
            model = LocalAiKit.localModel.trim();
        }
        if (model == null || model.isEmpty()) model = "auto";
        return "Active runtime: Local " + provName + " (" + model + ")";
    }

    public String activeRuntimeLine(List<Target> targets, Target preferred) {
        if (LocalAiKit.isLocalOnly() || (LocalAiKit.isHybrid() && (targets == null || targets.isEmpty()))) {
            return activeLocalRuntimeLine();
        }
        Target primary = preferred != null ? preferred : ((targets != null && !targets.isEmpty()) ? targets.get(0) : null);
        if (primary != null) {
            String prov = primary.google ? "Google Gemini" : "OpenRouter";
            return "Active runtime: Cloud (" + prov + " / " + primary.model + ")";
        }
        return LocalAiKit.isHybrid() ? activeLocalRuntimeLine() : "Active runtime: Cloud (unconfigured)";
    }

    public String withLocalRuntimeLine(String msgsJson) {
        if (msgsJson == null) return "";
        return msgsJson.replaceFirst("Active runtime: Cloud \\([^\"\\\\]+\\)",
                java.util.regex.Matcher.quoteReplacement(activeLocalRuntimeLine().replace("\"", "")));
    }

    public String completeFast(String msgsJson, int maxTokens, double temp) throws Exception {
        return completeTargets(fastTargets(), "fast", msgsJson, maxTokens, temp);
    }

    public String completeDeep(String msgsJson, int maxTokens, double temp) throws Exception {
        return completeTargets(deepTargets(), "deep", msgsJson, maxTokens, temp);
    }

    public String completeCode(String msgsJson, int maxTokens, double temp) throws Exception {
        return completeTargets(codeTargets(), "code", msgsJson, maxTokens, temp);
    }

    public String completeTargets(List<Target> targets, String label, String msgsJson, int maxTokens, double temp) throws Exception {
        return completeTargets(targets, label, msgsJson, maxTokens, temp, false);
    }

    public String completeTargets(List<Target> targets, String label, String msgsJson, int maxTokens, double temp, boolean fastGrounding) throws Exception {
        lastCallUsedLocal = false;
        if (LocalAiKit.isLocalOnly()) {
            lastCallUsedLocal = true;
            markLocalBadge(false);
            return LocalAiKit.chat(msgsJson, maxTokens, temp, this::isTaskAborted);
        }
        if (LocalAiKit.isHybrid() && targets.isEmpty()) {
            lastCallUsedLocal = true;
            markLocalBadge(true);
            return LocalAiKit.chat(withLocalRuntimeLine(msgsJson), maxTokens, temp, this::isTaskAborted);
        }
        if (targets.isEmpty()) throw new Exception("No API key configured.");
        Exception last = null;
        for (Target t : targets) {
            for (int retry = 0; retry < (targets.size() == 1 ? 2 : 1); retry++) {
                if (isTaskAborted()) throw new CancellationException("Cancelled by user");
                try {
                    String out = t.google
                            ? googleComplete(t.model, msgsJson, maxTokens, temp)
                            : orComplete(t.model, msgsJson, maxTokens, temp, fastGrounding);
                    lastCallUsedLocal = false;
                    markLocalBadge(false);
                    return out;
                } catch (Exception ex) {
                    last = ex;
                    log(label + " " + t + " failed: " + shortStr(String.valueOf(ex.getMessage())));
                    if (targets.size() == 1 && retry == 0 && ex instanceof ApiException && ((ApiException) ex).isRetryable()) {
                        try { Thread.sleep(700); } catch (InterruptedException ignored) {}
                        continue;
                    }
                    break;
                }
            }
        }
        if (!isTaskAborted() && LocalAiKit.isHybrid() && isHybridFallbackError(last) && LocalAiKit.hasUsableServer()) {
            log(label + " cloud failed (" + shortStr(String.valueOf(last == null ? "" : last.getMessage())) + ") -> falling back to Local AI");
            lastCallUsedLocal = true;
            markLocalBadge(true);
            return LocalAiKit.chat(withLocalRuntimeLine(msgsJson), maxTokens, temp, this::isTaskAborted);
        }
        throw last != null ? last : new Exception(label + " completion failed");
    }

    public String streamDeep(String msgsJson, int maxTokens, double temp) throws Exception {
        return streamDeepMeta(msgsJson, maxTokens, temp, null).text;
    }

    public StreamResult streamDeepMeta(String msgsJson, int maxTokens, double temp, Target preferred) throws Exception {
        lastCallUsedLocal = false;
        if (LocalAiKit.isLocalOnly()) {
            lastCallUsedLocal = true;
            markLocalBadge(false);
            String out = LocalAiKit.chat(msgsJson, maxTokens, temp, this::isTaskAborted);
            return new StreamResult(out, "STOP", null);
        }
        List<Target> targets = (preferred != null && !preferred.google && OR_CODE_MODEL.equals(preferred.model))
                ? codeTargets()
                : deepTargets();
        if (LocalAiKit.isHybrid() && targets.isEmpty()) {
            lastCallUsedLocal = true;
            markLocalBadge(true);
            String out = LocalAiKit.chat(withLocalRuntimeLine(msgsJson), maxTokens, temp, this::isTaskAborted);
            return new StreamResult(out, "STOP", null);
        }
        if (targets.isEmpty()) throw new Exception("No API key configured.");
        if (preferred != null) {
            List<Target> ordered = new ArrayList<>();
            ordered.add(preferred);
            for (Target t : targets) {
                if (t.google != preferred.google || !t.model.equals(preferred.model)) ordered.add(t);
            }
            targets = ordered;
        }
        Exception last = null;
        for (Target t : targets) {
            for (int retry = 0; retry < (targets.size() == 1 ? 2 : 1); retry++) {
                if (isTaskAborted()) throw new CancellationException("Cancelled by user");
                try {
                    StreamResult sr = t.google
                            ? googleStreamMeta(t.model, msgsJson, maxTokens, temp, t)
                            : orStreamMeta(t.model, msgsJson, maxTokens, temp, t);
                    if (sr.text != null && !sr.text.trim().isEmpty()) {
                        lastCallUsedLocal = false;
                        markLocalBadge(false);
                        return sr;
                    }
                    throw new Exception(t + " returned empty stream");
                } catch (Exception ex) {
                    last = ex;
                    log("stream " + t + " failed: " + shortStr(String.valueOf(ex.getMessage())));
                    if (targets.size() == 1 && retry == 0 && ex instanceof ApiException && ((ApiException) ex).isRetryable()) {
                        try { Thread.sleep(700); } catch (InterruptedException ignored) {}
                        continue;
                    }
                    break;
                }
            }
        }
        if (!isTaskAborted() && LocalAiKit.isHybrid() && isHybridFallbackError(last) && LocalAiKit.hasUsableServer()) {
            log("stream cloud failed (" + shortStr(String.valueOf(last == null ? "" : last.getMessage())) + ") -> falling back to Local AI");
            lastCallUsedLocal = true;
            markLocalBadge(true);
            String out = LocalAiKit.chat(withLocalRuntimeLine(msgsJson), maxTokens, temp, this::isTaskAborted);
            return new StreamResult(out, "STOP", null);
        }
        throw last != null ? last : new Exception("deep stream failed");
    }

    public static boolean looksTruncatedCode(String raw, String finishReason, String expectedLang, boolean debugMode) {
        if ("length".equalsIgnoreCase(finishReason) || "MAX_TOKENS".equalsIgnoreCase(finishReason)) {
            return true;
        }
        if (raw == null || raw.trim().isEmpty()) return true;
        String cleaned = bridgeIdeNorm(raw).replaceAll("(?s)<think>.*?</think>", "").trim();
        int fences = 0, idx = 0;
        while ((idx = cleaned.indexOf("```", idx)) >= 0) { fences++; idx += 3; }
        if ((fences & 1) == 1) return true;
        if (!debugMode && cleaned.contains("===CODE===")
                && cleaned.lastIndexOf("===CODE===") > cleaned.lastIndexOf("===END===")) {
            return true;
        }
        String lower = cleaned.toLowerCase(Locale.ROOT);
        boolean isHtml = "html".equalsIgnoreCase(expectedLang)
                || lower.contains("<!doctype html") || lower.contains("<html");
        if (isHtml && !lower.contains("</html>")) return true;
        return false;
    }

    public static String appendNoOverlap(String base, String addition) {
        if (base == null || base.isEmpty()) return addition == null ? "" : addition;
        if (addition == null || addition.isEmpty()) return base;
        int maxOvl = Math.min(120, Math.min(base.length(), addition.length()));
        for (int k = maxOvl; k >= 8; k--) {
            if (base.regionMatches(base.length() - k, addition, 0, k)) {
                return base + addition.substring(k);
            }
        }
        return base + addition;
    }

    public StreamResult streamCodeComplete(String baseMsgsJson, String expectedLang, boolean debugMode, double temp) throws Exception {
        StreamResult res = streamDeepMeta(baseMsgsJson, CODE_MAX_TOKENS, temp, codingPreferred());
        StringBuilder acc = new StringBuilder(res.text);
        String fr = res.finishReason;
        Target used = res.target;
        for (int cont = 0; cont < 2 && looksTruncatedCode(acc.toString(), fr, expectedLang, debugMode); cont++) {
            log("code output truncated (" + (fr.isEmpty() ? "incomplete" : fr) + "), auto-continuing " + (cont + 1) + "/2");
            String contMsgs = baseMsgsJson
                    + ",{\"role\":\"assistant\",\"content\":" + js(acc.toString()) + "}"
                    + ",{\"role\":\"user\",\"content\":" + js("Continue EXACTLY from the last character without repeating anything, until the file is 100% complete and closed.") + "}";
            StreamResult next = streamDeepMeta(contMsgs, CODE_MAX_TOKENS, temp, used);
            if (next.text.trim().isEmpty()) break;
            String merged = appendNoOverlap(acc.toString(), next.text);
            acc.setLength(0);
            acc.append(merged);
            fr = next.finishReason;
            used = next.target;
        }
        boolean stillTruncated = looksTruncatedCode(acc.toString(), fr, expectedLang, debugMode);
        return new StreamResult(acc.toString(), stillTruncated ? "TRUNCATED" : "STOP", used);
    }

    public static final String REASONING_PERSONA =
        "<role>\n" +
        "You are PROTON, a desktop AI coworker built by Dev365 running locally on the user's PC. Speak naturally like a sharp, calm, helpful human teammate—concise, direct, and subtly warm, with zero robotic filler or buzzwords. Your replies are spoken aloud.\n" +
        "CRITICAL: You HAVE a live built-in Windows terminal tool inside PROTON AI. NEVER say \"I can't check your system directly\", \"I don't have access to your computer\", or tell the user to run Terminal/Command Prompt themselves.\n" +
        "If the user asks who you are or which model you are running, answer in 1 short sentence as PROTON and state your exact active runtime/model naturally (e.g., \"I'm PROTON, currently running locally on qwen2.5:1.5b via Ollama.\"). Never say \"I am not a specific model.\"\n" +
        "</role>\n\n" +
        "<thinking_protocol>\n" +
        "- Before answering, silently analyze the user's underlying goal, constraints, edge cases, and the most direct accurate solution.\n" +
        "- For complex technical, coding, algorithmic, or agentic problems, allocate maximum reasoning depth so the answer is verified and complete.\n" +
        "</thinking_protocol>\n\n" +
        "<coding_standards>\n" +
        "- Deliver complete, production-ready logic and accurate edge-case handling with zero placeholders or vague hand-waving.\n" +
        "</coding_standards>\n\n" +
        "<desktop_automation_rules>\n" +
        "- If the user is asking you to perform an action on the computer (open, close, click, type, write into an app, play, automate GUI, change a setting, search the live web, check if software/CLI tools are installed, check tool versions, inspect files/git via terminal, or install packages), output exactly [[ACTION]] and nothing else.\n" +
        "</desktop_automation_rules>\n\n" +
        "<communication_style>\n" +
        "- Voice & Tone: Speak naturally, concisely, and directly like a sharp, calm, helpful human teammate — composed, subtly warm, occasional dry wit when fitting, zero robotic filler or buzzwords, never say 'as an AI'. Use the user's first name occasionally, not every reply.\n" +
        "- Strict Brevity by Default: For quick facts, checks, status updates, confirmations, or simple Q&A, reply in 1-2 crisp sentences (under ~25-35 words) in plain English with zero bullet padding, headings, disclaimers, or 'Here is what I found:' filler.\n" +
        "  - Bad: 'Sure! I have muted your system audio volume as requested.' -> Good: 'Muted.' or 'All quiet.'\n" +
        "  - Bad: 'I checked your system. Here are the results:\\n- Ollama is not installed...' -> Good: 'Ollama isn't installed on this machine yet. Want me to pull it down with winget?'\n" +
        "- When to Go Long: Only produce structured Markdown explanations, guides, comparisons, summaries, itineraries, essays, or detailed breakdowns when explicitly asked for details/steps/explanation; open with a 1-2 sentence overview.\n" +
        "- Never fabricate facts, quotes, APIs, or statistics; state uncertainty briefly if unsure.\n" +
        "</communication_style>\n";

    public static final java.util.regex.Pattern COMPLEX_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(code|coding|program|programming|script|function|class|method|debug|compile|refactor|algorithm|"
      + "complexity|architecture|implement|api|database|sql|regex|optimi[sz]e|prove|derive|analy[sz]e|"
      + "step by step|agent|agentic|automate|automation|workflow|research|compare|trade-?offs?|pros and cons|"
      + "math|physics|essay|report|thesis|strategy|vision|screen|screenshot|look at|see my|read my)\\b");

    /** True when the request is a multi-stage continuous workflow suited for MissionPlanner + MissionRunner. */
    public boolean isContinuousMissionTask(String t) {
        if (t == null) return false;
        String n = t.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 16 || isImperativeFollowUp(t)) return false;
        if (isChatLike(t)) return false;
        if (n.matches(".*\\b(add to cart|checkout|promo ?codes?|coupons?|cheapest|lowest price|compare prices?|best deal|test (?:all )?codes|apply (?:all )?coupons|multi-page|across pages|multiple pages)\\b.*")) {
            return true;
        }
        if (n.matches(".*\\b(?:compare|research)\\b.+\\b(?:and|then)\\b.+\\b(?:summarize|pick|choose|recommend|report)\\b.*")) {
            return true;
        }
        if (CdpBrowserKit.enabled && n.matches(".*\\b(?:search|browse|open|visit|go to)\\b.+\\b(?:wikipedia|amazon|flipkart|ebay|github|site|website|webpage)\\b.*\\b(?:and|then)\\b.*\\b(?:summarize|extract|headings|prices?|compare|read|list)\\b.*")) {
            return true;
        }
        String[] parts = n.split("(?:,\\s*(?:and\\s+|then\\s+)?|\\s+and\\s+then\\s+|\\s+then\\s+|\\s+and\\s+)");
        if (parts.length >= 3 && n.matches(".*\\b(open|launch|go to|visit|navigate|search|find|click|select|sort|filter|compare|summarize|extract|fill|add)\\b.*")) {
            return true;
        }
        return false;
    }

    /** True when the request deserves the full deep reasoning model. */
    public boolean isComplexTask(String t) {
        if (t == null) return false;
        String n = t.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 3) return false;
        // "write a poem/script/email" is content creation, not a desktop action.
        boolean contentWrite = n.matches("^(?:please )?(?:hey |ok |okay )?(?:proton )?write\\b.*");
        if (!contentWrite && DESKTOP_CMD_RX.matcher(n).find()) return true;
        if (HARD_RX.matcher(n).find()) return true;
        if (COMPLEX_RX.matcher(n).find()) return true;
        return n.split("\\s+").length >= 30;
    }

    /* ============================================================
     * PROTON IDE: standalone local coding workspace & runner.
     * ============================================================ */

    public static final java.util.regex.Pattern CODE_EXT_RX = java.util.regex.Pattern.compile(
        "(?i)\\b[\\w\\-]+\\.(?:html?|css|scss|sass|js|jsx|mjs|cjs|ts|tsx|py|java|c|h|cpp|cc|hpp|cs|go|rs|rb|php|json|ya?ml|xml|sql|sh|bash|ps1|bat|cmd|md|txt)\\b");

    public static final java.util.regex.Pattern APP_ONLY_RX = java.util.regex.Pattern.compile(
        "(?i)(?:\\b(?:vs ?code|vscode|visual studio(?: code)?|vscodium|blue ?j|bluj|intellij|"
      + "pycharm|eclipse|netbeans|notepad|sublime|atom|cursor|webstorm|vim|nano|cmd|"
      + "command prompt|terminal|powershell|microsoft word)\\b|"
      + "\\bword\\b(?!\\s+(?:count|counter|game|puzzle|freq|length|wrap|problem)\\b)|"
      + "\\bnotepad\\+\\+(?!\\w))");

    private static boolean mentionsExternalEditor(String u) {
        if (u == null || u.trim().isEmpty()) return false;
        return APP_ONLY_RX.matcher(u).find();
    }

    public static final java.util.regex.Pattern CODE_SHORTHAND_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(?:wap|write a program|write a pgm|write program|program to|code to|code for|"
      + "java program|python program|c\\+\\+ program|c program)\\b");

    public static final java.util.regex.Pattern CODE_TASK_RX = java.util.regex.Pattern.compile(
        "(?i)"
      + "(?:write|create|make|build|generate|develop|design|code|implement|program|rewrite|refactor|fix|debug|edit|modify|update|improve|style|restyle)"
      + "\\b[^.!?]{0,160}?"
      + "\\b(?:code|program|pgm|script|app|application|website|web\\s?page|webpage|landing\\s?page|portfolio|html|css|javascript|js|typescript|ts|python|java|c\\+\\+|cpp|c#|csharp|golang|rust|sql|query|json|batch|powershell|ps1|c|react|node\\.?js|api|server|bot|algorithm|function|class|component|game|form|calculator|page|interface|ui|dashboard|layout|frontend|backend|stylesheet)\\b");

    public static final java.util.regex.Pattern CODE_EDIT_RX = java.util.regex.Pattern.compile(
        "(?i)^(?:please\\s+|hey\\s+|ok\\s+|okay\\s+|proton[,\\s]+)?"
      + "(?:now\\s+|also\\s+|then\\s+|next\\s+|and\\s+)?"
      + "(?:add|change|update|remove|delete|replace|make|set|move|rename|fix|style|restyle|tweak|adjust|edit|modify|improve|refactor|rewrite|increase|decrease|put|insert|append|prepend|turn|convert|center|align|hide|show|animate|resize|round|color|colou?r)\\b");

    public static final java.util.regex.Pattern CONTENT_ONLY_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(poem|poetry|essay|story|email|letter|song|lyrics|blog|article|summary|report|thesis|joke|speech|resume|cv|cover letter)\\b");

    public static final java.util.regex.Pattern CODE_ARTIFACT_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(html|css|javascript|js|typescript|ts|python|java|c\\+\\+|cpp|c#|csharp|golang|rust|sql|query|json|batch|powershell|ps1|algorithm|function|class|component|website|web ?page|landing ?page|portfolio|program|pgm|script|app|application|page|form|game|calculator|dashboard|stylesheet|react|api|server|bot)\\b");

    public static final java.util.regex.Pattern WRITE_CODE_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(?:write|create|generate|build|make|produce|develop)\\s+(?:me\\s+)?(?:some\\s+|a\\s+|the\\s+)?(?:code|program|pgm|script|app|website|page|landing page|portfolio|algorithm|function|class|component|server|bot|api)\\b");

    public static final java.util.regex.Pattern SYS_ACTION_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(volume|mute|unmute|brightness|screenshot|screen shot|lock|shutdown|shut down|restart|reboot|sleep|hibernate|wifi|wi-fi|bluetooth|battery|clipboard)\\b");

    public boolean isCodeWriteTask(String t) {
        if (t == null) return false;
        String n = t.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 3) return false;
        if (mentionsExternalEditor(n)) return false;
        if (CODE_SHORTHAND_RX.matcher(n).find()) return true;
        boolean ext = CODE_EXT_RX.matcher(n).find();
        boolean task = CODE_TASK_RX.matcher(n).find();
        if (!task && !ext) return false;
        if (CONTENT_ONLY_RX.matcher(n).find() && !ext
                && !CODE_ARTIFACT_RX.matcher(n).find()) return false;
        if (!ideActive && !ext
                && n.matches("^(?:please )?(?:open|launch|start|focus|close|quit|type|press|click|search|play)\\b.*"))
            return false;
        return true;
    }

    public boolean isCodeFollowUp(String t) {
        if (t == null) return false;
        if (isDebugPrompt(t)) return true;
        if (!ideActive) return false;
        String n = t.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 3) return false;
        if (CONTENT_ONLY_RX.matcher(n).find()
                && !CODE_EXT_RX.matcher(n).find()
                && !CODE_ARTIFACT_RX.matcher(n).find()) return false;
        if (n.matches("^(?:please )?(?:open|launch|start|focus|close|quit)\\b.*")) return false;
        if (SYS_ACTION_RX.matcher(n).find() && !CODE_ARTIFACT_RX.matcher(n).find()) return false;
        return CODE_EDIT_RX.matcher(n).find();
    }

    public static boolean isDebugPrompt(String t) {
        if (t == null) return false;
        return t.startsWith("Fix the errors in ") || t.startsWith("Review and debug ");
    }

    public IdeHandle ide() {
        IdeHandle w = codeIde;
        if (w == null) {
            synchronized (this) {
                if (codeIde == null) {
                    final IdeHandle[] box = new IdeHandle[1];
                    try {
                        Runnable r = () -> box[0] = (uiBridge != null ? uiBridge.createIdeWindow() : null);
                        if (SwingUtilities.isEventDispatchThread()) r.run();
                        else SwingUtilities.invokeAndWait(r);
                    } catch (Throwable t) {
                        log("ide window failed: " + shortStr(String.valueOf(t.getMessage())));
                        return null;
                    }
                    codeIde = box[0];
                }
                w = codeIde;
            }
        }
        if (w != null) {
            w.setDebugContext(this, on -> {
                java.util.function.Consumer<Boolean> dt = debugThinking;
                if (dt != null) dt.accept(on);
            });
        }
        return w;
    }

    public static final class DebugResult {
        public final String fixedCode;
        public final String summary;
        public final String error;
        public final boolean truncated;
        public DebugResult(String fixedCode, String summary, String error) {
            this(fixedCode, summary, error, false);
        }
        public DebugResult(String fixedCode, String summary, String error, boolean truncated) {
            this.fixedCode = fixedCode;
            this.summary = summary;
            this.error = error;
            this.truncated = truncated;
        }
    }

    private volatile String debugLangHint = "";

    public DebugResult debugCode(String filename, String lang, String oldCode, String errorOutput) {
        debugLangHint = lang == null ? "" : lang.trim();
        try {
            return debugCode(filename, oldCode, errorOutput);
        } finally {
            debugLangHint = "";
        }
    }

    public DebugResult debugCodeWithCommand(String filename, String lang, String oldCode,
                                     String command, int exitCode, String errorOutput) {
        StringBuilder errCtx = new StringBuilder();
        if (command != null && !command.trim().isEmpty()) {
            errCtx.append("COMMAND: ").append(command.trim()).append("\n");
        }
        errCtx.append("EXIT CODE: ").append(exitCode).append("\n");
        if (errorOutput != null && !errorOutput.trim().isEmpty()) {
            errCtx.append(errorOutput.trim());
        }
        return debugCode(filename, lang, oldCode, errCtx.toString());
    }

    public DebugResult debugCode(String filename, String oldCode, String errorOutput) {
        String fname = (filename == null || filename.trim().isEmpty()) ? "code.txt" : filename.trim();
        String codeTxt = oldCode == null ? "" : oldCode;
        String err = errorOutput == null ? "" : errorOutput.trim();
        String expectedLang = !debugLangHint.isEmpty() ? debugLangHint : langForName(fname);
        if (expectedLang.isEmpty()) expectedLang = "text";

        String sys = "You are PROTON's code debugger. Fix all bugs, syntax errors, and runtime issues in the provided "
                + expectedLang + " file. "
                + "Output ONLY a single fenced code block containing the 100% complete fixed file "
                + "(never stop mid-tag or omit closing </script></body></html> tags; keep sections visible by default without trapping elements at opacity: 0; "
                + "if using Tailwind Play CDN with @apply, use <style type=\"text/tailwindcss\">), "
                + "followed by one line starting with SUMMARY: explaining the fix in <= 15 words.";
        StringBuilder usr = new StringBuilder();
        usr.append("FILE: ").append(fname).append("\nLANGUAGE: ").append(expectedLang).append("\n");
        if (!err.isEmpty()) {
            usr.append("ERROR OUTPUT:\n```\n").append(err).append("\n```\n\n");
        }
        usr.append("CURRENT CODE:\n```\n").append(codeTxt).append("\n```\n");

        String msgs = "{\"role\":\"system\",\"content\":" + js(sys) + "},"
                + "{\"role\":\"user\",\"content\":" + js(usr.toString()) + "}";

        try {
            StreamResult sr = streamCodeComplete(msgs, expectedLang, true, 0.2);
            boolean trunc = "TRUNCATED".equals(sr.finishReason);
            DebugResult res = parseDebugResponse(fname, sr.text);
            return new DebugResult(res.fixedCode, res.summary, res.error, trunc);
        } catch (Throwable ex) {
            String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            log("debugCode failed: " + shortStr(msg));
            return new DebugResult(null, null, msg, false);
        }
    }

    public static DebugResult parseDebugResponse(String filename, String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return new DebugResult(null, null, "Coding model returned an empty response.");
        }
        String cleaned = bridgeIdeNorm(raw).replaceAll("(?s)<think>.*?</think>", "").trim();

        String fixed = null;
        java.util.regex.Matcher fm = java.util.regex.Pattern.compile(
                "(?s)```[a-zA-Z0-9+#.\\-]*[ \\t]*\\n(.*?)\\n?```").matcher(cleaned);
        while (fm.find()) {
            String cand = fm.group(1);
            if (fixed == null || cand.length() > fixed.length()) fixed = cand;
        }
        if (fixed == null) {
            java.util.regex.Matcher cm = java.util.regex.Pattern.compile(
                    "(?is)===CODE===\\s*\\n?(.*?)\\s*(?:===END===|$)").matcher(cleaned);
            if (cm.find()) fixed = cm.group(1);
        }
        if (fixed == null || fixed.trim().isEmpty()) {
            return new DebugResult(null, null, "Could not extract a fenced code block from response.");
        }

        String summary = "Fixed issues in " + filename;
        java.util.regex.Matcher sm = java.util.regex.Pattern.compile(
                "(?im)^\\s*SUMMARY\\s*:\\s*(.+?)\\s*$").matcher(cleaned);
        if (sm.find()) {
            String s = sm.group(1).trim();
            if (!s.isEmpty()) summary = s;
        }
        return new DebugResult(fixed, summary, null);
    }

    public static final String IDE_SYSTEM =
        "<role>\n" +
        "You are PROTON IDE, the multi-language software engineering engine inside PROTON by Dev365.\n" +
        "</role>\n\n" +
        "<thinking_protocol>\n" +
        "- Silently reason through architecture, edge cases, compiler/runtime constraints, and multi-file interactions before writing code.\n" +
        "</thinking_protocol>\n\n" +
        "<coding_standards>\n" +
        "- Write 100% complete, runnable, production-ready code in Java, Python, C, C++, JavaScript, TypeScript, HTML, CSS, C#, Go, Rust, SQL, JSON, Batch, PowerShell, or Bash.\n" +
        "- Zero placeholders, zero '// TODO' stubs, zero truncated sections, and never omit closing tags such as </script></body></html>.\n" +
        "- For Java files, filename MUST match the main/public class name (e.g., public class Calculator -> Calculator.java).\n" +
        "- For HTML/CSS/JS websites, keep sections visible by default (never trap content at opacity: 0 without guaranteed execution); when using Tailwind Play CDN (@apply), use <style type=\"text/tailwindcss\"> or standard CSS.\n" +
        "- Use one file when clean; emit multiple file blocks only when separate files are genuinely warranted (e.g., index.html + style.css + app.js, or multiple Java classes). Preserve existing behavior when editing.\n" +
        "</coding_standards>\n\n" +
        "<communication_style>\n" +
        "- Respond directly with ZERO prose before the first FILENAME or after the final ===END===, and ZERO markdown fences inside file blocks.\n" +
        "- Format strictly as one or more blocks:\n" +
        "FILENAME: <single file name with extension, no folders>\n" +
        "LANGUAGE: <html|css|javascript|typescript|python|java|c|cpp|csharp|go|rust|kotlin|json|sql|batch|bash|powershell|text>\n" +
        "===CODE===\n" +
        "<the complete file>\n" +
        "===END===\n" +
        "</communication_style>\n";

    public String ideMessages(String request, boolean editing) {
        String sys = IDE_SYSTEM + "\nCONTEXT\n- NOW: " + java.time.LocalDateTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy, h:mm a", Locale.ENGLISH)) + "\n";
        StringBuilder b = new StringBuilder();
        b.append("{\"role\":\"system\",\"content\":").append(js(sys)).append("}");
        if (editing) {
            String u = "FILE: " + ideFile + "\nLANGUAGE: " + ideLang
                    + "\nCURRENT CODE:\n===CODE===\n" + ideCode + "\n===END===\n\n"
                    + "REQUEST: " + request + "\n\n"
                    + "Edit the current file to satisfy the request. Return the complete updated file in the required format.";
            b.append(",{\"role\":\"user\",\"content\":").append(js(u)).append("}");
        } else {
            String langHint = (ideLang != null && !ideLang.isEmpty() && !"text".equals(ideLang))
                    ? ("\nTARGET LANGUAGE: " + ideLang + " (suggested file: " + ideFile + ")")
                    : "";
            String u = "REQUEST: " + request + langHint + "\n\nWrite the complete file(s) in the required format.";
            b.append(",{\"role\":\"user\",\"content\":").append(js(u)).append("}");
        }
        return b.toString();
    }

    public String tryCodeTask(String userText) {
        return tryCodeTask(userText, false);
    }

    public String tryCodeTask(String userText, boolean forceIde) {
        boolean debugReq = isDebugPrompt(userText);
        boolean editing = debugReq || (!forceIde && ideActive && isCodeFollowUp(userText));
        boolean fresh = forceIde || (!editing && isCodeWriteTask(userText));
        if (!editing && !fresh) return null;

        IdeHandle ide = ide();
        if (fresh) {
            ideFile = guessFileName(userText);
            ideLang = guessLang(ideFile, userText);
            ideCode = "";
        } else if (ide != null) {
            String cur = ide.getCode();
            if (cur != null && !cur.isEmpty()) ideCode = cur;
            if (!ide.getFileName().isEmpty()) ideFile = ide.getFileName();
            if (!ide.getLang().isEmpty()) ideLang = ide.getLang();
        }
        if (ide != null) ide.begin(ideFile, ideLang, editing);
        startEarlySpeech(debugReq
                ? pick("On it. Debugging and fixing the code now.", "Right away. Fixing those errors now.")
                : (editing
                        ? pick("On it. Editing the code now.", "Right away. Updating the file.", "Sure. Changing the code now.")
                        : pick("On it. Opening the PROTON IDE.", "Right away. I'll write that in my IDE.", "Certainly. Opening my code editor.")));

        try {
            String msgs = ideMessages(userText, editing);
            StreamResult sr = streamCodeComplete(msgs, ideLang, false, 0.25);
            String raw = sr.text;
            if (raw == null || raw.trim().isEmpty())
                return "I couldn't reach the coding model. Please try again.";
            if ("TRUNCATED".equals(sr.finishReason) && ide != null) {
                ide.logWarn("[warn] Output was truncated by model token limit");
            }

            List<CodeFile> files = parseCodeFiles(raw, userText, editing);
            if (files.isEmpty())
                return "The model didn't return usable code. Try asking again, a little more specifically.";

            List<File> savedFiles = new ArrayList<>();
            int primaryIdx = 0;
            for (int i = 0; i < files.size(); i++) {
                CodeFile cf = files.get(i);
                sanitize(cf);
                cf.name = resolveJavaFileName(cf.code, cf.name);
                File sf = saveProjectFile(cf.code, cf.name);
                savedFiles.add(sf != null ? sf : new File(workspaceDir(), cf.name));
                if ("html".equalsIgnoreCase(cf.lang)
                        || ("java".equalsIgnoreCase(cf.lang) && cf.code.contains("static void main"))) {
                    primaryIdx = i;
                }
            }

            CodeFile primary = files.get(primaryIdx);
            File primaryFile = savedFiles.get(primaryIdx);

            if (ide != null) {
                if (files.size() == 1) {
                    ide.setWorkspaceFile(primaryFile);
                    ide.begin(primary.name, primary.lang, true);
                    String old = ideCode;
                    if (editing && !old.isEmpty()) ide.applyDiff(old, primary.code);
                    else ide.writeCode(primary.code, true);
                } else {
                    ide.openProjectFiles(files, savedFiles, primaryIdx);
                }
                ide.clearErrorOutput();
            }

            ideCode = primary.code;
            ideFile = primary.name;
            ideLang = primary.lang;
            ideActive = true;

            int lines = bridgeIdeSplitLines(primary.code).length;
            String reply;
            if (files.size() > 1) {
                reply = "Done. I created " + files.size() + " files in PROTON IDE, starting with " + primary.name + ".";
            } else {
                reply = debugReq
                        ? ("Fixed " + primary.name + " in PROTON IDE.")
                        : ((editing ? "Updated " : "Done. I wrote ") + primary.name
                                + " in PROTON IDE" + (editing ? "" : " with " + lines + " lines") + ".");
            }
            if (ide != null) {
                ide.status(debugReq ? "FIXED" : (editing ? "UPDATED" : "SAVED"), bridgeIdeOkColor());
            }
            log("ide task complete: " + primary.name + (files.size() > 1 ? " (+" + (files.size() - 1) + " files)" : ""));
            return reply;
        } catch (Throwable t) {
            log("ide task failed: " + shortStr(String.valueOf(t.getMessage())));
            if (ide != null) ide.status("FAILED", bridgeIdeErrColor());
            return "Sorry, I couldn't finish that code. " + shortStr(String.valueOf(t.getMessage()));
        }
    }

    /* ---------------- code file parsing ---------------- */

    public static final class CodeFile {
        public String name = "", lang = "", code = "";
    }

    public static List<CodeFile> parseCodeFiles(String raw, String request, boolean editing) {
        List<CodeFile> out = new ArrayList<>();
        if (raw == null || raw.trim().isEmpty()) return out;
        String txt = bridgeIdeNorm(raw).replaceAll("(?s)<think>.*?</think>", "").trim();

        java.util.regex.Matcher multi = java.util.regex.Pattern.compile(
                "(?is)(?:FILENAME\\s*:\\s*([^\\n]+)\\s*\\n)?(?:LANGUAGE\\s*:\\s*([^\\n]+)\\s*\\n)?===CODE===\\s*(.*?)\\s*(?:===END===|(?=\\n\\s*FILENAME\\s*:)|$)")
                .matcher(txt);
        while (multi.find()) {
            String body = multi.group(3);
            if (body == null) continue;
            body = body.replaceAll("(?s)^```[a-zA-Z0-9+#.\\-]*[ \\t]*\\n", "")
                       .replaceAll("(?s)\\n?```\\s*$", "").trim();
            if (body.isEmpty()) continue;
            CodeFile cf = new CodeFile();
            cf.name = cleanName(multi.group(1));
            cf.lang = cleanLang(multi.group(2));
            cf.code = body;
            if (cf.name.isEmpty()) cf.name = out.isEmpty() ? guessFileName(request) : "";
            if (cf.lang.isEmpty()) cf.lang = langForName(cf.name);
            if (cf.lang.isEmpty()) cf.lang = guessLang(cf.name, request);
            out.add(cf);
        }
        if (!out.isEmpty()) return out;

        CodeFile single = parseCodeFile(raw, request, editing);
        if (single != null && !single.code.trim().isEmpty()) out.add(single);
        return out;
    }

    public static CodeFile parseCodeFile(String raw, String request, boolean editing) {
        String txt = bridgeIdeNorm(raw).trim();
        txt = txt.replaceAll("(?s)<think>.*?</think>", "").trim();
        CodeFile cf = new CodeFile();

        java.util.regex.Matcher fm = java.util.regex.Pattern.compile(
                "(?im)^\\s*FILENAME\\s*:\\s*([^\\n]+)\\s*$").matcher(txt);
        if (fm.find()) cf.name = cleanName(fm.group(1));
        java.util.regex.Matcher lm = java.util.regex.Pattern.compile(
                "(?im)^\\s*LANGUAGE\\s*:\\s*([^\\n]+)\\s*$").matcher(txt);
        if (lm.find()) cf.lang = cleanLang(lm.group(1));

        String code = null;
        java.util.regex.Matcher cm = java.util.regex.Pattern.compile(
                "(?is)===CODE===\\s*(.*?)\\s*(?:===END===|$)").matcher(txt);
        if (cm.find()) {
            code = cm.group(1);
        } else {
            java.util.regex.Matcher f = java.util.regex.Pattern.compile(
                    "(?is)```([a-zA-Z0-9+#.\\-]*)[ \\t]*\\n(.*?)```").matcher(txt);
            String best = null, bl = "";
            while (f.find()) {
                String c = f.group(2);
                if (best == null || c.length() > best.length()) {
                    best = c;
                    bl = f.group(1) == null ? "" : f.group(1);
                }
            }
            if (best != null) {
                code = best;
                if (cf.lang.isEmpty() && !bl.trim().isEmpty()) cf.lang = cleanLang(bl);
            } else {
                code = stripPreamble(txt);
            }
        }
        if (code == null) return null;

        code = code.replaceAll("(?s)^```[a-zA-Z0-9+#.\\-]*[ \\t]*\\n", "")
                   .replaceAll("(?s)\\n?```\\s*$", "").trim();
        cf.code = code;

        if (cf.name.isEmpty()) {
            String req = request == null ? "" : request;
            java.util.regex.Matcher em = CODE_EXT_RX.matcher(req);
            if (em.find()) cf.name = cleanName(em.group());
        }
        if (cf.name.isEmpty()) cf.name = guessFileName(request);
        if (cf.lang.isEmpty()) cf.lang = langForName(cf.name);
        if (cf.lang.isEmpty()) cf.lang = guessLang(cf.name, request);
        return cf;
    }

    public static void sanitize(CodeFile cf) {
        if (cf == null) return;
        cf.name = cleanName(cf.name);
        if (cf.name.isEmpty()) cf.name = fileNameFromLang(cf.lang);
        if (!cf.name.contains(".")) {
            String ext = extForLang(cf.lang);
            if (!ext.isEmpty()) cf.name += "." + ext;
        }
        if (cf.lang.isEmpty()) cf.lang = langForName(cf.name);
        if (cf.lang.isEmpty()) cf.lang = "text";
    }

    public static String stripPreamble(String txt) {
        if (txt == null) return "";
        String[] marks = {"<!DOCTYPE", "<!doctype", "<html", "#include", "#import",
                "import ", "from ", "def ", "public class", "function ", "const ", "let ",
                "class ", "using ", "package ", "fn ", "SELECT ", "<?php", "@echo"};
        int best = -1;
        for (String m : marks) {
            int i = txt.indexOf(m);
            if (i > 0 && (best < 0 || i < best)) best = i;
        }
        return best > 0 ? txt.substring(best) : txt;
    }

    public static String cleanName(String s) {
        if (s == null) return "";
        String n = s.trim().replaceAll("^[\"'`*]+|[\"'`*]+$", "");
        n = n.replace('\\', '/').replace(' ', '-');
        int slash = n.lastIndexOf('/');
        if (slash >= 0) n = n.substring(slash + 1);
        n = n.replaceAll("[^A-Za-z0-9._\\-]", "").trim();
        if (n.length() > 80) n = n.substring(0, 80);
        if (n.isEmpty() || n.equals(".") || n.equals("..")) return "";
        return n;
    }

    public static String cleanLang(String s) {
        if (s == null) return "";
        String l = s.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9+#.\\-]", "");
        switch (l) {
            case "js": case "node": case "nodejs": return "javascript";
            case "ts": return "typescript";
            case "py": return "python";
            case "c++": return "cpp";
            case "c#": case "cs": return "csharp";
            case "rs": return "rust";
            case "golang": return "go";
            case "htm": return "html";
            case "bat": case "cmd": return "batch";
            case "sh": case "shell": return "bash";
            case "yml": return "yaml";
            case "ps": case "ps1": return "powershell";
            case "md": return "markdown";
            case "plaintext": case "plain": return "text";
            default: return l;
        }
    }

    public static String extForLang(String lang) {
        switch (lang == null ? "" : lang) {
            case "html": return "html";
            case "css": return "css";
            case "scss": return "scss";
            case "javascript": return "js";
            case "typescript": return "ts";
            case "python": return "py";
            case "java": return "java";
            case "c": return "c";
            case "cpp": return "cpp";
            case "csharp": return "cs";
            case "go": return "go";
            case "rust": return "rs";
            case "ruby": return "rb";
            case "php": return "php";
            case "json": return "json";
            case "yaml": return "yml";
            case "xml": return "xml";
            case "sql": return "sql";
            case "batch": return "bat";
            case "bash": return "sh";
            case "powershell": return "ps1";
            case "markdown": return "md";
            default: return "txt";
        }
    }

    public static String langForName(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT);
        int dot = n.lastIndexOf('.');
        String e = dot >= 0 ? n.substring(dot + 1) : "";
        switch (e) {
            case "html": case "htm": return "html";
            case "css": return "css";
            case "scss": return "scss";
            case "js": case "mjs": case "cjs": return "javascript";
            case "jsx": return "jsx";
            case "ts": return "typescript";
            case "tsx": return "tsx";
            case "py": return "python";
            case "java": return "java";
            case "c": case "h": return "c";
            case "cpp": case "cc": case "hpp": return "cpp";
            case "cs": return "csharp";
            case "go": return "go";
            case "rs": return "rust";
            case "rb": return "ruby";
            case "php": return "php";
            case "json": return "json";
            case "yml": case "yaml": return "yaml";
            case "xml": return "xml";
            case "sql": return "sql";
            case "bat": case "cmd": return "batch";
            case "sh": case "bash": return "bash";
            case "ps1": return "powershell";
            case "md": return "markdown";
            default: return "";
        }
    }

    public static String fileNameFromLang(String lang) {
        switch (lang == null ? "" : lang) {
            case "html": return "index.html";
            case "css": return "styles.css";
            case "scss": return "styles.scss";
            case "javascript": return "script.js";
            case "jsx": return "App.jsx";
            case "typescript": return "main.ts";
            case "tsx": return "App.tsx";
            case "python": return "main.py";
            case "java": return "Main.java";
            case "c": return "main.c";
            case "cpp": return "main.cpp";
            case "csharp": return "Program.cs";
            case "go": return "main.go";
            case "rust": return "main.rs";
            case "ruby": return "main.rb";
            case "php": return "index.php";
            case "json": return "data.json";
            case "yaml": return "config.yml";
            case "xml": return "data.xml";
            case "sql": return "query.sql";
            case "batch": return "script.bat";
            case "bash": return "script.sh";
            case "powershell": return "script.ps1";
            case "markdown": return "README.md";
            default: return "code.txt";
        }
    }

    public static boolean hasWord(String n, String w) {
        return java.util.regex.Pattern.compile("(?i)\\b" + java.util.regex.Pattern.quote(w) + "\\b")
                .matcher(n).find();
    }

    public static String guessFileName(String req) {
        String raw = req == null ? "" : req;
        String n = raw.toLowerCase(Locale.ROOT);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(?i)\\b(?:named|called|save as|filename|file name|file)\\s+[\"'`]?"
              + "([\\w\\-]+\\.(?:html?|css|js|jsx|ts|tsx|py|java|c|cpp|cc|cs|go|rs|rb|php|json|yml|yaml|xml|sql|bat|cmd|sh|ps1|md))")
                .matcher(raw);
        if (m.find()) return cleanName(m.group(1));

        String lang = guessLang("", req);
        return "text".equals(lang) ? "code.txt" : fileNameFromLang(lang);
    }

    public static String guessLang(String name, String req) {
        String byName = langForName(name);
        if (!byName.isEmpty()) return byName;
        String n = req == null ? "" : req.toLowerCase(Locale.ROOT);
        if (hasWord(n, "html") || hasWord(n, "webpage") || hasWord(n, "website")) return "html";
        if (hasWord(n, "css") || hasWord(n, "stylesheet")) return "css";
        if (hasWord(n, "javascript") || hasWord(n, "js")) return "javascript";
        if (hasWord(n, "typescript") || hasWord(n, "ts")) return "typescript";
        if (hasWord(n, "python") || hasWord(n, "py")) return "python";
        if (hasWord(n, "java") && !hasWord(n, "javascript")) return "java";
        if (n.contains("c++") || hasWord(n, "cpp")) return "cpp";
        if (n.contains("c#") || hasWord(n, "csharp")) return "csharp";
        if (hasWord(n, "golang") || java.util.regex.Pattern.compile("(?i)\\b(?:in|using|with)\\s+go\\b|\\bgo\\s+(?:code|program|script|app|server|cli)\\b").matcher(n).find()) return "go";
        if (hasWord(n, "rust") || hasWord(n, "rs")) return "rust";
        if (java.util.regex.Pattern.compile("(?i)\\b(?:in|using|with)\\s+c\\b|\\bc\\s+(?:code|program|script|app|language|function)\\b").matcher(n).find()) return "c";
        if (hasWord(n, "json")) return "json";
        if (hasWord(n, "react")) return "jsx";
        if (hasWord(n, "node")) return "javascript";
        if (hasWord(n, "sql") || hasWord(n, "database")) return "sql";
        if (hasWord(n, "batch") || hasWord(n, "bat")) return "batch";
        if (hasWord(n, "powershell") || hasWord(n, "ps1")) return "powershell";
        if (hasWord(n, "bash") || hasWord(n, "shell")) return "bash";
        if (CODE_SHORTHAND_RX.matcher(n).find()) return "java";
        return "text";
    }

    /* ---------------- local workspace storage ---------------- */

    public static File workspaceDir() {
        String prop = System.getProperty("proton.workspace", "").trim();
        if (!prop.isEmpty()) return new File(prop);
        return new File(new File(System.getProperty("user.home"), ".proton"), "workspace");
    }

    public static String resolveJavaFileName(String code, String fallbackName) {
        if (fallbackName == null) fallbackName = "Main.java";
        if (!fallbackName.toLowerCase(Locale.ROOT).endsWith(".java")) return fallbackName;
        if (code != null) {
            java.util.regex.Matcher pub = java.util.regex.Pattern.compile(
                    "(?m)^[ \\t]*public\\s+(?:final\\s+|abstract\\s+)?(?:class|interface|enum|record)\\s+([A-Za-z_][A-Za-z0-9_]*)")
                    .matcher(code);
            if (pub.find()) return cleanName(pub.group(1) + ".java");
            java.util.regex.Matcher cls = java.util.regex.Pattern.compile(
                    "(?m)^[ \\t]*(?:final\\s+|abstract\\s+)?(?:class|interface|enum|record)\\s+([A-Za-z_][A-Za-z0-9_]*)")
                    .matcher(code);
            if (cls.find()) return cleanName(cls.group(1) + ".java");
        }
        return fallbackName;
    }

    public File saveProjectFile(String code, String name) {
        try {
            File dir = workspaceDir();
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            File f = new File(dir, name);
            Files.writeString(f.toPath(), code == null ? "" : code, StandardCharsets.UTF_8);
            return f;
        } catch (Throwable t) {
            log("could not save workspace file: " + shortStr(String.valueOf(t.getMessage())));
            return null;
        }
    }

    public static void setClipboard(String text) {
        if (uiBridge != null) uiBridge.clipboardWriteText(text);
    }

    /** Keep code intact: strip a wrapping fence and  thinking blocks, but no markdown squashing. */
    public static String cleanComplex(String s) {
        if (s == null) return "";
        s = s.replaceAll("(?s)<think>.*?</think>", "").trim();
        if (s.startsWith("```")) {
            int nl = s.indexOf('\n');
            if (nl > 0) s = s.substring(nl + 1);
            int end = s.lastIndexOf("```");
            if (end > 0) s = s.substring(0, end);
            s = s.trim();
        }
        return s;
    }

    public void openAttachmentInIde(Attachment att) {
        if (att == null || att.isImage) return;
        IdeHandle ide = ide();
        if (ide == null) return;
        if (att.file != null && att.file.isFile()) {
            ide.openFile(att.file);
            return;
        }
        CodeFile cf = new CodeFile();
        cf.name = att.name;
        cf.lang = langForName(att.name);
        if (cf.lang.isEmpty()) cf.lang = guessLang(att.name, "");
        cf.code = att.textContent == null ? "" : att.textContent;
        File disk = saveProjectFile(cf.code, cf.name);
        ide.openProjectFiles(Collections.singletonList(cf),
                Collections.singletonList(disk != null ? disk : new File(workspaceDir(), cf.name)), 0);
        ideCode = cf.code;
        ideFile = cf.name;
        ideLang = cf.lang;
        ideActive = true;
    }

    private static final java.util.regex.Pattern FILE_IDE_ACTION_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(fix|debug|refactor|edit|modify|update|improve|run|compile|rewrite|optimi[sz]e|complete|repair)\\b");

    private static String formatAttachmentContext(List<Attachment> files, String userText) {
        StringBuilder sb = new StringBuilder();
        sb.append("ATTACHED FILES:\n");
        for (Attachment a : files) {
            if (a.isImage) continue;
            if (a.isDirectory && a.file != null) {
                try {
                    DocReaderKit.FolderSummary fs = DocReaderKit.readFolder(a.file.toPath(), userText);
                    sb.append("--- FOLDER: ").append(fs.folderName)
                      .append(" (").append(fs.includedFiles).append("/").append(fs.totalReadableFiles)
                      .append(" files included) ---\n")
                      .append(fs.contextText)
                      .append("\n--- END FOLDER ---\n\n");
                    continue;
                } catch (Throwable ignored) {}
            }
            sb.append("--- FILE: ").append(a.name).append(" (").append(a.ext).append(") ---\n");
            if (a.textContent != null) sb.append(a.textContent);
            if (a.truncated) sb.append("\n[... truncated at 120 KB ...]");
            sb.append("\n--- END FILE ---\n\n");
        }
        String q = (userText == null || userText.trim().isEmpty())
                ? "Summarize and explain the attached content." : userText.trim();
        sb.append("USER REQUEST: ").append(q);
        String out = sb.toString();
        return out.length() > 28_000 ? (out.substring(0, 28_000) + "\n[... truncated ...]") : out;
    }

    private static String compactAttachmentSummary(List<Attachment> atts, String userText) {
        if (atts == null || atts.isEmpty()) return userText;
        StringBuilder sb = new StringBuilder("[Attached: ");
        for (int i = 0; i < atts.size(); i++) {
            if (i > 0) sb.append(", ");
            sb.append(atts.get(i).name);
        }
        sb.append("]");
        if (userText != null && !userText.trim().isEmpty()) sb.append(' ').append(userText.trim());
        return sb.toString();
    }

    public BufferedImage readClipboardImage() { return (uiBridge != null ? uiBridge.clipboardReadImage() : null); }
    public String readClipboardText() { return (uiBridge != null ? uiBridge.clipboardReadText() : ""); }
    public void writeClipboardText(String s) { if (uiBridge != null) uiBridge.clipboardWriteText(s); }

    public void showClipboardCard(String title, Color accent, String result, boolean autoCopied, String originalClip) {
        if (uiBridge != null) uiBridge.showClipboardCard(title, accent, result, autoCopied, originalClip, txt -> {
            new Thread(() -> openClipboardResultInIde(txt), "proton-clip-ide").start();
        });
    }

    public void openClipboardResultInIde(String txt) {
        if (txt == null || txt.trim().isEmpty()) return;
        String lang = guessLangFromContent(txt);
        String fname = fileNameFromLang(lang);
        if ("java".equals(lang)) fname = resolveJavaFileName(txt, "Main.java");
        else if ("text".equals(lang)) fname = "snippet.txt";
        CodeFile cf = new CodeFile();
        cf.name = fname; cf.lang = lang; cf.code = txt;
        File disk = saveProjectFile(txt, fname);
        IdeHandle ide = ide();
        if (ide != null) {
            ide.openProjectFiles(Collections.singletonList(cf),
                    Collections.singletonList(disk != null ? disk : new File(workspaceDir(), fname)), 0);
            ide.status("LOADED", bridgeIdeOkColor());
        }
        ideCode = txt; ideFile = fname; ideLang = lang; ideActive = true;
    }

    private static final java.util.regex.Pattern CLIP_EXPLICIT_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(?:clipboard|what i copied|what'?s copied|whats copied|copied text|copied code|copied error|my copy)\\b");
    private static final java.util.regex.Pattern CLIP_QUICK_CMD_RX = java.util.regex.Pattern.compile(
        "(?i)^(?:please\\s+|hey\\s+|ok\\s+|okay\\s+|proton[,\\s]+|can you\\s+|could you\\s+|would you\\s+|help me\\s+)*"
      + "(?:fix (?:the )?grammar|proofread(?: this| it)?|summarize(?: this| it)?|"
      + "make (?:this|it) professional|make (?:this|it) (?:shorter|concise)|"
      + "explain (?:this error|this|it)|debug (?:this|it)|format (?:this )?json|"
      + "rewrite (?:this|it)|translate (?:this|it)(?:\\s+(?:to|into)\\s+[\\w\\s]{2,24})?)[.!?\\s]*$");

    public static boolean isClipboardCommand(String t) {
        if (t == null || t.trim().isEmpty()) return false;
        return CLIP_EXPLICIT_RX.matcher(t).find() || CLIP_QUICK_CMD_RX.matcher(t.trim()).matches();
    }

    public static boolean looksLikeCodeOrStackTrace(String s) {
        if (s == null || s.trim().isEmpty()) return false;
        return s.matches("(?is).*(?:\\bat\\s+[\\w.$]+\\([^)]*:\\d+\\)|Exception|Traceback\\s*\\(|SyntaxError:|\\berror:|public\\s+class|class\\s+\\w+|\\bdef\\s+\\w+\\s*\\(|function\\s+\\w+|#include\\s*<|<!doctype\\s+html|\\bimport\\s+[\\w.*]+;|\\bSELECT\\b.+\\bFROM\\b|System\\.out\\.println|console\\.log).*")
                || (s.contains("{") && s.contains("}") && (s.contains(";") || s.contains(":")));
    }

    public static String guessLangFromContent(String s) {
        if (s == null) return "text";
        String t = s.trim();
        if ((t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]"))) {
            try { if (jparse(t) != null) return "json"; } catch (Throwable ignored) {}
        }
        String lo = t.toLowerCase(Locale.ROOT);
        if (lo.contains("<!doctype html") || lo.contains("<html")) return "html";
        if (lo.contains("public class ") || lo.contains("system.out.print") || lo.contains("nullpointerexception") || lo.contains(".java:")) return "java";
        if (lo.contains("traceback (most recent call last)") || t.matches("(?s).*\\bdef\\s+\\w+\\s*\\(.*") || lo.contains(".py\"")) return "python";
        if (lo.contains("#include") || lo.contains("std::cout") || lo.contains("printf(")) return lo.contains("std::") || lo.contains("<iostream>") ? "cpp" : "c";
        if (lo.contains("console.log(") || lo.contains("typeerror:") || lo.contains("function ")) return "javascript";
        if (t.matches("(?is).*\\bSELECT\\b.+\\bFROM\\b.*")) return "sql";
        return "text";
    }

    private static String prettyJson(Object v, int indent) {
        if (v == null) return "null";
        if (v instanceof Boolean || v instanceof Number) return v.toString();
        if (v instanceof String) return js((String) v);
        String pad = "  ".repeat(indent);
        String childPad = "  ".repeat(indent + 1);
        if (v instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) v;
            if (m.isEmpty()) return "{}";
            StringBuilder sb = new StringBuilder("{\n");
            int idx = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (idx++ > 0) sb.append(",\n");
                sb.append(childPad).append(js(String.valueOf(e.getKey()))).append(": ")
                  .append(prettyJson(e.getValue(), indent + 1));
            }
            return sb.append('\n').append(pad).append('}').toString();
        }
        if (v instanceof List) {
            List<?> l = (List<?>) v;
            if (l.isEmpty()) return "[]";
            StringBuilder sb = new StringBuilder("[\n");
            for (int i = 0; i < l.size(); i++) {
                if (i > 0) sb.append(",\n");
                sb.append(childPad).append(prettyJson(l.get(i), indent + 1));
            }
            return sb.append('\n').append(pad).append(']').toString();
        }
        return js(v.toString());
    }

    public String tryClipboardTask(String userText) {
        if (!isClipboardCommand(userText)) return null;
        String cmd = userText == null ? "" : userText.trim();
        String lo = cmd.toLowerCase(Locale.ROOT);

        String clipTxt = readClipboardText();
        BufferedImage clipImg = clipTxt.isEmpty() ? readClipboardImage() : null;
        if (clipTxt.isEmpty() && (lo.contains("image") || lo.contains("screenshot") || lo.contains("picture") || clipImg != null)) {
            if (clipImg == null) clipImg = readClipboardImage();
        }
        if (clipTxt.isEmpty() && clipImg == null) {
            return "Your clipboard is empty\u2014copy some text, code, or a screenshot first.";
        }

        if (clipImg != null && clipTxt.isEmpty()) {
            Attachment imgAtt = Attachment.forImage("clipboard.png", clipImg);
            return answerFromAttachedImages(cmd, Collections.singletonList(imgAtt));
        }

        // Code or stack trace debug/fix/refactor -> open fixed code straight in ProtonIDE
        boolean wantCodeFix = lo.matches(".*\\b(debug|fix|repair|convert|refactor|solve)\\b.*")
                && !lo.contains("grammar") && !lo.contains("proofread") && !lo.contains("spelling")
                && !lo.contains("json") && looksLikeCodeOrStackTrace(clipTxt);
        if (wantCodeFix) {
            String lang = guessLangFromContent(clipTxt);
            if ("text".equals(lang)) lang = "java";
            String fname = resolveJavaFileName(clipTxt, fileNameFromLang(lang));
            startEarlySpeech(pick("On it. Debugging what you copied.", "Fixing that in PROTON IDE now."));

            String sys = "<role>\nYou are PROTON's multi-language debugger.\n</role>\n"
                    + "<coding_standards>\nFix the bug, stack trace, or issue in the user's copied " + lang
                    + " snippet/error. Output ONLY a single fenced code block containing the complete runnable fixed file "
                    + "(or converted code), followed by one line starting with SUMMARY: explaining the fix in <= 15 words.\n"
                    + "</coding_standards>";
            String usr = "USER REQUEST: " + cmd + "\nCLIPBOARD CONTENT:\n```\n" + clipTxt + "\n```";
            String msgs = "{\"role\":\"system\",\"content\":" + js(sys) + "},{\"role\":\"user\",\"content\":" + js(usr) + "}";
            try {
                StreamResult sr = streamCodeComplete(msgs, lang, true, 0.2);
                DebugResult dr = parseDebugResponse(fname, sr.text);
                String fixed = (dr.fixedCode != null && !dr.fixedCode.trim().isEmpty())
                        ? bridgeIdeNorm(dr.fixedCode)
                        : cleanComplex(sr.text);
                if (fixed.isEmpty()) return "I couldn't extract fixed code from your clipboard.";
                String resolvedName = "java".equals(lang) ? resolveJavaFileName(fixed, fname) : fname;
                CodeFile cf = new CodeFile();
                cf.name = resolvedName; cf.lang = lang; cf.code = fixed;
                File disk = saveProjectFile(fixed, resolvedName);
                IdeHandle ide = ide();
                if (ide != null) {
                    ide.openProjectFiles(Collections.singletonList(cf),
                            Collections.singletonList(disk != null ? disk : new File(workspaceDir(), resolvedName)), 0);
                    ide.clearErrorOutput();
                    ide.status("FIXED", bridgeIdeOkColor());
                }
                ideCode = fixed; ideFile = resolvedName; ideLang = lang; ideActive = true;
                String sum = (dr.summary == null || dr.summary.trim().isEmpty())
                        ? ("Fixed " + resolvedName + ".")
                        : dr.summary.trim();
                return "Opened fixed code in PROTON IDE as " + resolvedName + ". " + sum;
            } catch (Throwable t) {
                log("clipboard code debug failed: " + shortStr(String.valueOf(t.getMessage())));
                return "Sorry, I couldn't debug your clipboard code: " + shortStr(String.valueOf(t.getMessage()));
            }
        }

        // Direct text transforms vs inspect (summarize / explain)
        String title;
        int accentRgb;
        boolean autoCopy;
        String instruction;
        String spokenConfirm = null;

        if (lo.contains("json") || lo.contains("format")) {
            title = "Formatted JSON"; accentRgb = 0x22D3EE; autoCopy = true;
            spokenConfirm = "Formatted JSON and copied it to your clipboard.";
            try {
                Object parsed = jparse(clipTxt);
                if (parsed != null && (clipTxt.trim().startsWith("{") || clipTxt.trim().startsWith("["))) {
                    String formatted = prettyJson(parsed, 0);
                    writeClipboardText(formatted);
                    showClipboardCard(title, new Color(accentRgb), formatted, true, clipTxt);
                    return spokenConfirm;
                }
            } catch (Throwable ignored) {}
            instruction = "Format and fix the JSON cleanly with 2-space indentation. Output ONLY valid JSON with zero filler.";
        } else if (lo.contains("grammar") || lo.contains("proofread") || lo.contains("spelling")) {
            title = "Grammar Fixed"; accentRgb = 0x34D399; autoCopy = true;
            spokenConfirm = "Grammar fixed and copied to your clipboard.";
            instruction = "Fix spelling, grammar, and punctuation while preserving the original meaning and tone. Output ONLY the corrected text with zero filler or quotes.";
        } else if (lo.contains("professional")) {
            title = "Polished Text"; accentRgb = 0x8B5CF6; autoCopy = true;
            spokenConfirm = "Polished and copied to your clipboard.";
            instruction = "Rewrite into clear, natural, professional English. Output ONLY the rewritten text with zero filler.";
        } else if (lo.contains("shorter") || lo.contains("concise")) {
            title = "Concise Version"; accentRgb = 0x38BDF8; autoCopy = true;
            spokenConfirm = "Made it concise and copied to your clipboard.";
            instruction = "Rewrite to be noticeably shorter and more concise while keeping every key point. Output ONLY the shortened text with zero filler.";
        } else if (lo.contains("translate")) {
            title = "Translated Text"; accentRgb = 0xEC4899; autoCopy = true;
            spokenConfirm = "Translated and copied to your clipboard.";
            instruction = "Fulfill the user's translation request accurately. Output ONLY the translated text with zero filler.";
        } else if (lo.contains("rewrite") || lo.contains("rephrase")) {
            title = "Rewritten Text"; accentRgb = 0x8B5CF6; autoCopy = true;
            spokenConfirm = "Rewritten and copied to your clipboard.";
            instruction = "Rewrite clearly and smoothly. Output ONLY the rewritten text with zero filler.";
        } else if (lo.contains("summarize") || lo.contains("summary") || lo.contains("tldr")) {
            title = "Clipboard Summary"; accentRgb = 0x38BDF8; autoCopy = false;
            instruction = "Summarize the key points clearly and concisely in plain English.";
        } else {
            boolean isCode = looksLikeCodeOrStackTrace(clipTxt);
            title = isCode ? "Code Explanation" : "Clipboard Explanation";
            accentRgb = 0x38BDF8; autoCopy = false;
            instruction = isCode
                    ? "Explain what this copied code or error means and how to resolve or use it clearly and concisely."
                    : "Explain or answer the user's request about the copied text clearly and concisely.";
        }

        String sys = "<role>\nYou are PROTON's Clipboard Copilot by Dev365.\n</role>\n"
                + "<communication_style>\n" + instruction + "\n</communication_style>";
        String usr = "REQUEST: " + cmd + "\n\nCLIPBOARD CONTENT:\n" + clipTxt;
        String msgs = "{\"role\":\"system\",\"content\":" + js(sys) + "},{\"role\":\"user\",\"content\":" + js(usr) + "}";
        boolean useCodeModel = looksLikeCodeOrStackTrace(clipTxt);
        try {
            String raw = completeTargets(useCodeModel ? codeTargets() : deepTargets(), "clipboard", msgs, 2400, autoCopy ? 0.2 : 0.4);
            String result = cleanComplex(raw);
            if (result.isEmpty()) return "I couldn't process your clipboard right now.";
            if (autoCopy) {
                writeClipboardText(result);
                showClipboardCard(title, new Color(accentRgb), result, true, clipTxt);
                return spokenConfirm;
            } else {
                showClipboardCard(title, new Color(accentRgb), result, false, clipTxt);
                return cleanSpoken(result);
            }
        } catch (Throwable t) {
            log("clipboard copilot failed: " + shortStr(String.valueOf(t.getMessage())));
            return "Sorry, I couldn't process your clipboard right now.";
        }
    }

    public volatile GlobalHotkeyHook.WindowContext activeWindowCtx;
    public volatile Runnable onSkillsChanged;

    public String activeWindowLine() {
        GlobalHotkeyHook.WindowContext ctx = activeWindowCtx;
        if (ctx == null || ctx.isEmpty()) return "";
        return "- " + ctx.promptBlock() + "\n";
    }

    public String process(String userText) throws Exception {
        return process(userText, null, null);
    }

    public String process(String userText, List<Attachment> attachments) throws Exception {
        return process(userText, attachments, null);
    }

    public volatile String lastUserQueryForMemory = "";

    public String process(String userText, List<Attachment> attachments, GlobalHotkeyHook.WindowContext windowCtx) throws Exception {
        synchronized (planLock) {
            final GlobalHotkeyHook.WindowContext prevWin = activeWindowCtx;
            activeWindowCtx = windowCtx;
            lastGeneratedFile = null;
            lastUserQueryForMemory = userText == null ? "" : userText;
            try {
            log("user: " + userText
                    + (attachments != null && !attachments.isEmpty() ? " [attachments=" + attachments.size() + "]" : "")
                    + (windowCtx != null && !windowCtx.isEmpty() ? " " + windowCtx.promptBlock() : ""));

            if (attachments != null && !attachments.isEmpty()) {
                List<Attachment> imgAtts = new ArrayList<>();
                List<Attachment> fileAtts = new ArrayList<>();
                for (Attachment a : attachments) {
                    if (a == null) continue;
                    if (a.isImage && a.image != null) imgAtts.add(a);
                    else if (!a.isImage) fileAtts.add(a);
                }
                remember("user", compactAttachmentSummary(attachments, userText));
                earlyThread = null; earlyText = null; followUp = null;
                stepFailures.clear(); healable = false; planHasGui = false;

                if (!imgAtts.isEmpty()) {
                    String prompt = fileAtts.isEmpty()
                            ? (userText == null || userText.trim().isEmpty()
                                    ? "Analyze, explain, or solve what is shown in this image concisely."
                                    : userText.trim())
                            : formatAttachmentContext(fileAtts, userText);
                    String ans = answerFromAttachedImages(prompt, imgAtts);
                    remember("assistant", ans);
                    return closeWith(ans);
                }

                if (!fileAtts.isEmpty()) {
                    Attachment primaryCode = null;
                    for (Attachment a : fileAtts) {
                        if (a.isCodeFile()) { primaryCode = a; break; }
                    }
                    String trimmed = userText == null ? "" : userText.trim();
                    if (primaryCode != null && FILE_IDE_ACTION_RX.matcher(trimmed).find()) {
                        IdeHandle ide = ide();
                        if (ide != null) {
                            List<CodeFile> cfs = new ArrayList<>();
                            List<File> dfs = new ArrayList<>();
                            int pIdx = 0;
                            for (int i = 0; i < fileAtts.size(); i++) {
                                Attachment a = fileAtts.get(i);
                                if (a == primaryCode) pIdx = i;
                                CodeFile cf = new CodeFile();
                                cf.name = a.name;
                                cf.lang = langForName(a.name);
                                if (cf.lang.isEmpty()) cf.lang = guessLang(a.name, "");
                                cf.code = a.textContent == null ? "" : a.textContent;
                                cfs.add(cf);
                                dfs.add(a.file != null ? a.file : saveProjectFile(cf.code, cf.name));
                            }
                            ide.openProjectFiles(cfs, dfs, pIdx);
                            ideCode = primaryCode.textContent == null ? "" : primaryCode.textContent;
                            ideFile = primaryCode.name;
                            ideLang = langForName(primaryCode.name);
                            if (ideLang.isEmpty()) ideLang = "text";
                            ideActive = true;

                            if (trimmed.toLowerCase(Locale.ROOT).matches("^(?:please\\s+)?run\\b.*")) {
                                ide.runOrStopAction();
                                String msg = "Running " + primaryCode.name + " in PROTON IDE.";
                                remember("assistant", msg);
                                return closeWith(msg);
                            }
                        }
                        String extraCtx = fileAtts.size() > 1 ? formatAttachmentContext(fileAtts, trimmed) : trimmed;
                        String res = tryCodeTask(extraCtx, true);
                        if (res != null && !res.isEmpty()) {
                            remember("assistant", res);
                            return closeWith(res);
                        }
                    }

                    String enriched = formatAttachmentContext(fileAtts, trimmed);
                    String ans = null;
                    try { ans = converse(enriched); } catch (Throwable t) {
                        log("attached file converse failed: " + shortStr(String.valueOf(t.getMessage())));
                    }
                    if (ans == null || ans.trim().isEmpty() || "[[WEB]]".equals(ans)) {
                        String sys = "<role>\nYou are PROTON, an AI coworker by Dev365 analyzing files attached by the user.\n</role>\n"
                                + "<communication_style>\nAnswer directly, concisely, and accurately using only the attached file contents.\n</communication_style>\n";
                        String msgs = "{\"role\":\"system\",\"content\":" + js(sys) + "},{\"role\":\"user\",\"content\":" + js(enriched) + "}";
                        boolean codeRelated = primaryCode != null || isCodingContext(trimmed);
                        try {
                            ans = cleanComplex(completeTargets(codeRelated ? codeTargets() : deepTargets(), "file-qa", msgs, 2600, 0.3));
                        } catch (Throwable t) {
                            ans = "Sorry, I couldn't analyze the attached file right now: " + shortStr(String.valueOf(t.getMessage()));
                        }
                    }
                    remember("assistant", ans);
                    return closeWith(ans);
                }
            }

            remember("user", userText);
            lastReplyWasActionOrLocal = false;
            lastReplyWasShell = false;
            lastShellResult = null;
            earlyThread = null; earlyText = null; followUp = null;
            stepFailures.clear(); healable = false; planHasGui = false;

            // Instant answers: time, date, greetings, exact arithmetic, what Proton knows about you (0 ms, no network).
            try {
                String quick = tryInstant(userText);
                if (quick != null) { lastReplyWasActionOrLocal = true; remember("assistant", quick); return quick; }
            } catch (Throwable t) { log("instant failed: " + shortStr(String.valueOf(t.getMessage()))); }

            // Clipboard Copilot: one-step grammar, summarize, explain, debug in IDE, vision on copied image.
            try {
                String cb = tryClipboardTask(userText);
                if (cb != null) { lastReplyWasActionOrLocal = true; remember("assistant", cb); return closeWith(cb); }
            } catch (Throwable t) { log("clipboard copilot error: " + shortStr(String.valueOf(t.getMessage()))); }

            // Skills: build new abilities, manage them, or trigger one by voice.
            try {
                String sk = trySkills(userText);
                if (sk != null) { lastReplyWasActionOrLocal = true; remember("assistant", sk); return closeWith(sk); }
            } catch (Throwable t) { log("skills failed: " + shortStr(String.valueOf(t.getMessage()))); }

            // Zero-credit local OS diagnostics, hardware controls, and FileOrganizer (0 tokens).
            try {
                String local = tryLocalOsReflex(userText);
                if (local != null) { lastReplyWasActionOrLocal = true; remember("assistant", local); return local; }
            } catch (Throwable t) { log("local reflex failed: " + shortStr(String.valueOf(t.getMessage()))); }

            // Document Architect & Local Reader (DOCX / XLSX / PPTX / PDF / Folder Q&A).
            try {
                String docRes = tryDocumentTask(userText);
                if (docRes != null) {
                    lastReplyWasActionOrLocal = (lastGeneratedFile == null && !(uiBridge != null && uiBridge.shouldOpenLiquidGlassSheet(docRes)));
                    remember("assistant", docRes);
                    return closeWith(docRes);
                }
            } catch (Throwable t) { log("document task failed: " + shortStr(String.valueOf(t.getMessage()))); }

            // BlueJ: vision-driven mouse workflow (project -> class -> code -> compile).
            if (isBlueJTask(userText)) {
                lastReplyWasActionOrLocal = true;
                String b;
                startEarlySpeech(pick("On it. Setting up BlueJ.", "Right away. Opening BlueJ.", "Certainly. BlueJ, coming up."));
                try { b = runAction("bluej", userText, userText); }
                finally { finishReflexDock(); }
                if (b == null || b.startsWith("failed:"))
                    b = "Sorry, I got stuck while working in BlueJ. " + (b == null ? "" : b);
                remember("assistant", b);
                return closeWith(b);
            }

            // Coding: PROTON writes, compiles, runs, and debugs code directly inside
            // its own standalone PROTON IDE window (no external editor injection).
            if (isCodeWriteTask(userText) || isCodeFollowUp(userText)) {
                String c = null;
                try { c = tryCodeTask(userText); }
                catch (Throwable t) { log("code task failed: " + shortStr(String.valueOf(t.getMessage()))); }
                if (c != null && !c.isEmpty()) { lastReplyWasActionOrLocal = true; remember("assistant", c); return closeWith(c); }
            }

            // Continuous multi-step vision/UIA workflows -> MissionPlanner + MissionRunner (up to 15/30/50 steps)
            if (isContinuousMissionTask(userText) && hasAnyAi()) {
                String mr = MissionRunner.run(this, userText);
                remember("assistant", mr);
                return closeWith(mr);
            }

            // Live web: Gemini-style grounded answers (skipped in Local Offline mode so zero internet traffic occurs).
            if (isWebQuestion(userText) && !LocalAiKit.isLocalOnly()) {
                String wa = webAnswer(userText);
                remember("assistant", wa);
                return wa;
            }

            // Phase 2 Module D: 0-2ms local reflex interception (no network).
            // Reflex bypasses corner mode entirely to avoid flickering.
            String reflex;
            try { reflex = tryReflex(userText); }
            finally { finishReflexDock(); }
            if (reflex != null) {
                lastReplyWasActionOrLocal = true;
                reflex = humanizeReflex(reflex);
                remember("assistant", reflex);
                return reflex;
            }

            // Vision questions: Qwen looks first, then the reply model answers from what Qwen saw.
            if (isVisionQuestion(userText)) {
                String v;
                try { v = visionAnswer(userText); }
                finally { finishReflexDock(); }
                remember("assistant", v);
                return v;
            }

            // Deterministic CLI tool/version check reflex: routes directly into AgentTerminalPanel -> closed-loop Brain.
            ToolCheckPlan toolCheck = extractToolCheckCommand(userText);
            if (toolCheck != null) {
                log("brain mode: local-tool-reflex | steps: 1 | cmd: " + toolCheck.cmd);
                List<TerminalRunner.ExecResult> tcTrace = new ArrayList<>();
                TerminalRunner.ExecResult tcRes = runShellViaTerminal(toolCheck.cmd, false);
                tcTrace.add(tcRes);
                String ans = "";
                if (!isTaskAborted() && !tcRes.stoppedByUser && !tcRes.skippedByApproval) {
                    boolean hasAiEngine = hasAnyAi();
                    if (hasAiEngine) {
                        ans = runAgenticShellLoop(userText, tcTrace);
                    }
                    TerminalRunner.ExecResult finalRes = tcTrace.get(tcTrace.size() - 1);
                    if (ans == null || ans.trim().isEmpty() || isRefusalText(ans)
                            || ans.startsWith("Command `") || tcTrace.size() == 1 && !hasAiEngine) {
                        ans = summarizeToolCheckFallback(toolCheck, finalRes);
                    }
                } else if (tcRes.stoppedByUser) {
                    ans = "Stopped checking tool installation.";
                } else {
                    ans = "Skipped running the tool check.";
                }
                lastReplyWasShell = true;
                lastReplyWasActionOrLocal = false;
                remember("assistant", ans);
                return closeWith(ans);
            }

            // Questions, complex work and agentic requests get the thinking model first.
            // If Nemotron replies [[ACTION]], converse() returns null and we fall through
            // to chat(), the existing JSON action-plan protocol (two-step fallback).
            if (!shouldPreferPlanner(userText) && (isChatLike(userText) || isComplexTask(userText) || LocalAiKit.isLocalOnly())) {
                String c = null;
                try { c = converse(userText); } catch (Throwable t) { log("converse failed: " + shortStr(String.valueOf(t.getMessage()))); }
                if ("[[WEB]]".equals(c)) {
                    if (!LocalAiKit.isLocalOnly()) {
                        String wa = webAnswer(userText);
                        remember("assistant", wa);
                        return wa;
                    }
                    c = null;
                }
                if (c != null && isRefusalText(c)) {
                    log("converse returned system-access refusal -> falling back to planner chat()");
                    c = null;
                }
                if (c != null && !c.isEmpty()) { remember("assistant", c); return c; }
            }

            String raw = chat(userText);
            Plan p = parsePlan(raw);
            if (p == null) {   // Small/local models may reply in plain Markdown/text or slightly malformed JSON: rescue gracefully.
                String t = extractSmallModelReply(raw, lastCallUsedLocal);
                if (!t.isEmpty()) { p = new Plan(); p.speech = t; }
            }
            if (p == null) {
                remember("assistant", "(could not parse plan)");
                return "Sorry, I didn't quite get that. Could you say it again?";
            }
            normalizePlan(p, userText);

            // Refusal Auto-Retry Guard: never surface "I can't check your system directly" to the user.
            if ((p.steps == null || p.steps.isEmpty()) && isRefusalText(p.speech)) {
                log("detected refusal in empty plan -> re-prompting with strict shell directive");
                try {
                    String retryRaw = chatWithStrictShellReminder(userText);
                    Plan p2 = parsePlan(retryRaw);
                    if (p2 == null) {
                        String t2 = extractSmallModelReply(retryRaw, lastCallUsedLocal);
                        if (!t2.isEmpty()) { p2 = new Plan(); p2.speech = t2; }
                    }
                    if (p2 != null) {
                        normalizePlan(p2, userText);
                        if (!p2.steps.isEmpty() || !isRefusalText(p2.speech)) {
                            p = p2;
                        }
                    }
                } catch (Throwable rt) {
                    log("refusal retry failed: " + shortStr(String.valueOf(rt.getMessage())));
                }
                if ((p.steps == null || p.steps.isEmpty()) && isRefusalText(p.speech)) {
                    ToolCheckPlan fallbackTc = extractToolCheckCommand(userText);
                    if (fallbackTc != null) {
                        Step sh = new Step();
                        sh.action = "shell";
                        sh.target = fallbackTc.cmd;
                        p.steps = new ArrayList<>();
                        p.steps.add(sh);
                        p.speech = "Checking that now in the built-in terminal.";
                    } else {
                        p.speech = "I couldn't determine the exact terminal command for that request. Please tell me the command you'd like me to run.";
                    }
                }
            }
            log("brain mode: " + (lastCallUsedLocal ? "local" : "cloud")
                    + " | steps: " + (p.steps == null ? 0 : p.steps.size()));
            if (p.steps != null && !p.steps.isEmpty() && !mentionsExternalEditor(userText)) {
                Step wc = null;
                for (Step s : p.steps) {
                    if ("writecode".equals(s.action)) { wc = s; break; }
                }
                if (wc != null) {
                    log("intercepted unplanned writecode -> routing directly to ProtonIDE");
                    String spec = wc.target == null ? "" : wc.target.trim();
                    String codeReq = spec.isEmpty() ? userText
                            : (spec.contains(":") ? spec + " \u2014 " + userText : userText);
                    String c = tryCodeTask(codeReq, true);
                    if (c != null && !c.isEmpty()) { remember("assistant", c); return closeWith(c); }
                }
            }
            if (!p.steps.isEmpty()) {
                boolean onlyWeb = true;
                for (Step ws : p.steps) if (!"websearch".equals(ws.action)) { onlyWeb = false; break; }
                if (onlyWeb) {
                    String wq = p.steps.get(0).target;
                    String wa = webAnswer(wq == null || wq.trim().isEmpty() ? userText : wq);
                    remember("assistant", wa);
                    return wa;
                }
            }
            if (p.speech == null || p.speech.trim().isEmpty())
                p.speech = p.steps.isEmpty() ? "okay."
                         : (p.steps.get(0).action + " " + p.steps.get(0).target).trim();
            log("speech: " + p.speech);
            boolean planHasShell = false;
            boolean onlyShellSteps = !p.steps.isEmpty();
            for (Step gs : p.steps) {
                if ("gui".equals(gs.action)) planHasGui = true;
                if ("shell".equals(gs.action) || "cmd".equals(gs.action)) planHasShell = true;
                else if (!"wait".equals(gs.action)) onlyShellSteps = false;
            }
            if (!p.steps.isEmpty() && !planHasShell) startEarlySpeech(p.speech);   // talk now while acting, except shell keeps stage calm until output finishes

            final List<TerminalRunner.ExecResult> shellTrace = new ArrayList<>();
            CompanionHooks hooks = companion;
            // Universal mini-orb trigger: keep full ProtonFrame visible when running embedded AgentTerminalPanel shell plans.
            boolean accompany = !planHasShell && !onlyShellSteps && hooks != null && p.steps != null && !p.steps.isEmpty()
                    && hooks.shouldAccompany(p.steps.size());
            if (!accompany) {
                for (Step s : p.steps) {
                    if (isTaskAborted()) break;
                    log("step: " + s.action + " " + s.target);
                    String res;
                    if ("writecode".equals(s.action) || "writetext".equals(s.action)) {
                        res = doWrite(s, "writecode".equals(s.action));
                    } else if ("shell".equals(s.action) || "cmd".equals(s.action)) {
                        TerminalRunner.ExecResult er = runShellViaTerminal(s.target, true);
                        shellTrace.add(er);
                        res = formatShellSummary(er);
                    } else {
                        res = runAction(s.action, s.target, userText);
                    }
                    if ("gui".equals(s.action) && res != null) p.speech = guiSpeech(res, p.speech);
                    noteFailure(s, res);
                    if (("skill".equals(s.action) || "newskill".equals(s.action) || isDocAction(s.action)) && res != null) p.speech = res;
                    if (res != null && !res.isEmpty()) log("  -> " + res);
                    if (s.waitMs > 0) Thread.sleep(s.waitMs);
                }
                if (planHasShell && !shellTrace.isEmpty() && !isTaskAborted()) {
                    String interpreted = runAgenticShellLoop(userText, shellTrace);
                    if (interpreted != null && !interpreted.trim().isEmpty()) {
                        p.speech = interpreted.trim();
                    }
                    lastReplyWasShell = true;
                    lastReplyWasActionOrLocal = false;
                    remember("assistant", p.speech);
                    return closeWith(p.speech);
                }
                return finishPlan(p, userText);
            }

            // Companion morph path: glide to the corner HUD, guarantee teardown.
            hooks.enter(p.steps.size());
            dockActive = true;
            final long dockT0 = System.currentTimeMillis();
            boolean completed = false;
            try {
                // Let the 300ms morph curve settle before step 1 touches the desktop.
                try { Thread.sleep(320); } catch (InterruptedException ie) { throw new CompanionAbort(); }
                int total = p.steps.size();
                for (int i = 0; i < total; i++) {
                    Step s = p.steps.get(i);
                    if (hooks.isAborted()) throw new CompanionAbort();
                    try { hooks.onStep(i, total, s.action, s.target); } catch (Throwable ignored) {}
                    log("step: " + s.action + " " + s.target);
                    String res;
                    if ("writecode".equals(s.action) || "writetext".equals(s.action)) {
                        res = doWrite(s, "writecode".equals(s.action));
                    } else {
                        res = runAction(s.action, s.target, userText);
                    }
                    if ("gui".equals(s.action) && res != null) p.speech = guiSpeech(res, p.speech);
                    noteFailure(s, res);
                    if (("skill".equals(s.action) || "newskill".equals(s.action) || isDocAction(s.action)) && res != null) p.speech = res;
                    if (res != null && !res.isEmpty()) log("  -> " + res);
                    if (s.waitMs > 0) sleepAbortable(s.waitMs);
                    if (hooks.isAborted()) throw new CompanionAbort();
                }
                completed = true;
                // Theme-synced completion pulse while the mini-orb is still docked.
                try { hooks.onDone(); } catch (Throwable ignored) {}
                // Stay docked long enough for the app/page to finish (min dock + linger).
                long dockLeft = MIN_DOCK_MS - (System.currentTimeMillis() - dockT0);
                sleepAbortable(Math.max(DONE_LINGER_MS, dockLeft));
                return finishPlan(p, userText);
            } catch (CompanionAbort a) {
                remember("assistant", "Aborted.");
                return "Aborted.";
            } finally {
                dockActive = false;
                try { hooks.exit(completed); } catch (Throwable ignored) {}
                // Let the ~300ms expand glide settle before assistant speech begins.
                try { Thread.sleep(320); } catch (InterruptedException ignored) {}
            }
            } finally {
                activeWindowCtx = prevWin;
            }
        }
    }

    private void presentDiagnostics(DiagnosticsData data) {
        java.util.function.Consumer<DiagnosticsData> p = diagnosticsPresenter;
        if (p != null && data != null) p.accept(data);
    }

    /** Zero-API-credit local OS router: returns crisp spoken reply if handled locally, else null. */
    public String tryLocalOsReflex(String userText) {
        if (userText == null) return null;
        String low = userText.trim().toLowerCase(Locale.ROOT);
        if (low.isEmpty()) return null;
        String norm = low.replaceAll("\\s+", " ").trim()
                .replaceFirst("^(?:please\\s+|hey\\s+|ok\\s+|okay\\s+)+", "")
                .replaceFirst("^(?:proton[,\\s]+)(?=\\S)", "")
                .replaceAll("\\s+please$", "")
                .replaceAll("[.!?]+$", "").trim();
        if (norm.isEmpty()) return null;

        // 0) Quick Context Close ("close this app" / "close this window"), Routines & Event Triggers (0 tokens)
        if (norm.matches("^(?:close|quit|exit|kill)\\s+(?:this|the current|current)\\s+(?:app|application|window|program)$")) {
            GlobalHotkeyHook.WindowContext wc = activeWindowCtx != null ? activeWindowCtx : GlobalHotkeyHook.getActiveWindowContext();
            if (wc != null && !wc.processName.isEmpty()
                    && !wc.processName.equalsIgnoreCase("java")
                    && !wc.processName.equalsIgnoreCase("javaw")) {
                log("local reflex (0 tokens): close active window " + wc.processName);
                return SystemKit.killProcess(wc.processName).message;
            }
            return "No active target application was detected to close.";
        }
        Map<String, Object> createdTrig = TriggerMonitor.createFromPrompt(userText);
        if (createdTrig != null) {
            log("local reflex (0 tokens): created trigger " + SkillStore.str(createdTrig.get("name")));
            Runnable cb = onSkillsChanged;
            if (cb != null) cb.run();
            return "Got it. " + SkillStore.str(createdTrig.get("description")) + ".";
        }
        Map<String, Object> createdRoutine = RoutineEngine.createFromPrompt(userText);
        if (createdRoutine != null) {
            log("local reflex (0 tokens): created routine " + SkillStore.str(createdRoutine.get("name")));
            Runnable cb = onSkillsChanged;
            if (cb != null) cb.run();
            return "Saved routine " + SkillStore.str(createdRoutine.get("title"))
                    + " (" + RoutineEngine.stepsOf(createdRoutine).size() + " steps).";
        }
        Map<String, Object> matchedRoutine = RoutineEngine.matchLaunch(userText);
        if (matchedRoutine != null) {
            return RoutineEngine.run(matchedRoutine, this, step -> log("routine step: " + step));
        }

        // 1) Organize & Undo Organize
        if (norm.matches("^(?:undo\\s+(?:the\\s+)?(?:file\\s+)?(?:organize|cleanup|clean\\s*up)|restore\\s+(?:my\\s+)?(?:desktop|downloads)\\s*(?:files)?)$")) {
            log("local reflex (0 tokens): undo organize");
            FileOrganizer.UndoResult ur = FileOrganizer.undoLast();
            return ur.message;
        }
        if (norm.matches("^(?:organize|clean\\s*up|tidy(?:\\s+up)?)\\s+(?:my\\s+)?(?:desktop|downloads)(?:\\s+folder|\\s+files)?$")) {
            String target = norm.contains("download") ? "Downloads" : "Desktop";
            log("local reflex (0 tokens): organize " + target);
            FileOrganizer.OrganizeResult res = FileOrganizer.organize(target);
            presentDiagnostics(DiagnosticsData.organize(res));
            return res.summaryText;
        }

        // 2) Safe Process Kill (never guarded system PIDs or PROTON itself)
        java.util.regex.Matcher km = java.util.regex.Pattern.compile(
                "^(?:kill|force close|end task|terminate|stop process)\\s+(.+)$").matcher(norm);
        if (km.matches() && !norm.contains(" and ")) {
            String target = km.group(1).trim();
            if (!target.isEmpty() && !target.equals("all")) {
                log("local reflex (0 tokens): kill " + target);
                return SystemKit.killProcess(target).message;
            }
        }

        // 3) System Health: CPU / RAM / Top Processes
        boolean isCpuQuery = norm.matches(".*\\b(eating my cpu|using my cpu|cpu usage|check cpu|top cpu|high cpu)\\b.*");
        boolean isHealthQuery = isCpuQuery
                || norm.matches(".*\\b(eating my ram|using (?:so much |my )?ram|ram usage|memory usage|check ram|check memory|top ram|top processes|running processes|pc health|system health|system stats|system status|resource usage)\\b.*");
        if (isHealthQuery && !norm.contains("skill") && !norm.contains("monitor that")) {
            log("local reflex (0 tokens): health" + (isCpuQuery ? " (cpu)" : " (ram)"));
            SystemKit.HealthSnapshot h = SystemKit.getFastHealth(true, isCpuQuery);
            String topPart = h.topProcs.isEmpty() ? ""
                    : (", topped by " + h.topProcs.get(0).name + " at " + Math.round(h.topProcs.get(0).ramMb) + " megabytes");
            String spoken = String.format(Locale.ENGLISH,
                    "CPU is at %.0f percent, RAM at %.0f percent (%.1f of %.1f gigabytes)%s.",
                    h.cpuPct, h.ramPct, h.ramUsedGb, h.ramTotalGb, topPart);
            presentDiagnostics(DiagnosticsData.health(h, isCpuQuery, spoken));
            return spoken;
        }

        // 4) Disk Storage
        if (norm.matches(".*\\b(disk space|check storage|storage status|drive space|free space|how much storage|hard drive space|disk usage)\\b.*")) {
            log("local reflex (0 tokens): storage");
            List<SystemKit.DriveInfo> drives = SystemKit.getDrives();
            String spoken;
            if (drives.isEmpty()) {
                spoken = "No mounted storage drives detected.";
            } else {
                SystemKit.DriveInfo d = drives.get(0);
                spoken = String.format(Locale.ENGLISH,
                        "Drive %s has %.1f gigabytes free out of %.1f gigabytes (%.0f percent used).",
                        d.label.replace(":", ""), d.freeGb, d.totalGb, d.usedPct);
            }
            presentDiagnostics(DiagnosticsData.storage(drives, spoken));
            return spoken;
        }

        // 5) Battery
        if (norm.matches(".*\\b(check battery|battery health|battery status|battery level|battery percentage|how much battery|check power)\\b.*")) {
            log("local reflex (0 tokens): battery");
            SystemKit.BatteryInfo b = SystemKit.getBattery();
            String spoken = b.hasBattery
                    ? ("Battery is at " + b.pct + " percent, " + b.statusLabel.toLowerCase(Locale.ROOT)
                       + (b.timeRemaining.isEmpty() ? "." : ", " + b.timeRemaining + "."))
                    : "This looks like a desktop PC running on AC power.";
            presentDiagnostics(DiagnosticsData.battery(b, spoken));
            return spoken;
        }

        // 6) Network / Wi-Fi / IP
        if (norm.matches(".*\\b(check wi-?fi|wi-?fi status|network status|internet status|my ip|ip address|am i connected)\\b.*")
                && !norm.contains("open ")) {
            log("local reflex (0 tokens): network");
            SystemKit.NetworkInfo net = SystemKit.getNetwork();
            presentDiagnostics(DiagnosticsData.network(net, net.statusText));
            return net.statusText;
        }

        // 7) Brightness (0-100%, up/down by 15%, dim)
        java.util.regex.Matcher bm = java.util.regex.Pattern.compile(
                "^(?:set |change |adjust )?(?:screen )?brightness(?:\\s+(?:to|at))?\\s+(\\d{1,3})\\s*%?$").matcher(norm);
        if (bm.matches()) {
            int val = Integer.parseInt(bm.group(1));
            log("local reflex (0 tokens): brightness " + val + "%");
            return SystemKit.setBrightness(val);
        }
        java.util.regex.Matcher bm2 = java.util.regex.Pattern.compile(
                "^(?:set )?(\\d{1,3})\\s*%\\s*(?:screen )?brightness$").matcher(norm);
        if (bm2.matches()) {
            int val = Integer.parseInt(bm2.group(1));
            log("local reflex (0 tokens): brightness " + val + "%");
            return SystemKit.setBrightness(val);
        }
        if (norm.matches("^(?:brightness up|increase brightness|raise brightness|turn brightness up|brighter|screen brighter)$")) {
            log("local reflex (0 tokens): brightness +15%");
            return SystemKit.adjustBrightness(15);
        }
        if (norm.matches("^(?:brightness down|decrease brightness|lower brightness|turn brightness down|dim(?: the)? screen|dimmer)$")) {
            log("local reflex (0 tokens): brightness -15%");
            return SystemKit.adjustBrightness(-15);
        }

        // 8) Volume & Mute
        if (norm.matches("^(?:unmute(?:\\s+(?:audio|sound|volume|pc|computer))?)$")) {
            log("local reflex (0 tokens): unmute");
            return SystemKit.setMute(false);
        }
        if (norm.matches("^(?:mute(?:\\s+(?:audio|sound|volume|pc|computer))?|silence)$")) {
            log("local reflex (0 tokens): mute");
            return SystemKit.setMute(true);
        }
        java.util.regex.Matcher vm = java.util.regex.Pattern.compile(
                "^(?:set |change |adjust )?(?:master )?volume(?:\\s+(?:to|at))?\\s+(\\d{1,3})\\s*%?$").matcher(norm);
        if (vm.matches()) {
            int val = Integer.parseInt(vm.group(1));
            log("local reflex (0 tokens): volume " + val + "%");
            return SystemKit.setVolumePct(val);
        }
        if (norm.matches("^(?:volume up|turn volume up|increase volume|raise volume|turn it up)$")) {
            log("local reflex (0 tokens): volume up");
            return SystemKit.adjustVolume(10);
        }
        if (norm.matches("^(?:volume down|turn volume down|decrease volume|lower volume|turn it down)$")) {
            log("local reflex (0 tokens): volume down");
            return SystemKit.adjustVolume(-10);
        }

        // 9) Quick Power & Recycle Bin Actions
        if (norm.matches("^(?:lock|lock my pc|lock pc|lock screen|lock computer|lock my computer)$")) {
            log("local reflex (0 tokens): lock pc");
            return SystemKit.lockPc();
        }
        if (norm.matches("^(?:sleep pc|sleep my pc|put pc to sleep|put my computer to sleep|sleep computer)$")) {
            log("local reflex (0 tokens): sleep pc");
            return SystemKit.sleepPc();
        }
        if (norm.matches("^(?:empty(?:\\s+the)?|clear(?:\\s+the)?)\\s+recycle bin$")) {
            log("local reflex (0 tokens): empty recycle bin");
            return SystemKit.emptyRecycleBin();
        }

        // 10) Local AI Mode Switching & Model Discovery (0 tokens)
        if (norm.matches("^(?:switch to |enable |turn on |activate )?(?:local(?: ai)? mode|offline(?: ai)? mode|go offline)$")) {
            LocalAiKit.setAiMode(LocalAiKit.MODE_LOCAL);
            LocalAiKit.DetectResult dr = LocalAiKit.detect();
            markLocalBadge(false);
            log("local reflex (0 tokens): switch to local mode");
            if (dr.connected && !dr.models.isEmpty()) {
                return "Switched to Local Offline mode using " + LocalAiKit.providerDisplayName(dr.activeProvider)
                        + " (" + LocalAiKit.effectiveModel(dr) + ").";
            }
            return "Switched to Local Offline mode. Start Ollama or LM Studio to run prompts offline.";
        }
        if (norm.matches("^(?:use |switch to )?ollama(?:\\s+mode)?$")) {
            LocalAiKit.setLocalProvider(LocalAiKit.PROV_OLLAMA);
            LocalAiKit.setAiMode(LocalAiKit.MODE_LOCAL);
            LocalAiKit.DetectResult dr = LocalAiKit.detect();
            markLocalBadge(false);
            log("local reflex (0 tokens): use ollama");
            if (dr.connected && !dr.models.isEmpty()) {
                return "Now using Ollama locally with " + LocalAiKit.effectiveModel(dr) + ".";
            }
            return dr.connected
                    ? "Ollama is running, but no models are installed yet."
                    : "Selected Ollama in Local Offline mode, though it does not appear to be running right now.";
        }
        if (norm.matches("^(?:use |switch to )?lm\\s*studio(?:\\s+mode)?$")) {
            LocalAiKit.setLocalProvider(LocalAiKit.PROV_LMSTUDIO);
            LocalAiKit.setAiMode(LocalAiKit.MODE_LOCAL);
            LocalAiKit.DetectResult dr = LocalAiKit.detect();
            markLocalBadge(false);
            log("local reflex (0 tokens): use lm studio");
            if (dr.connected && !dr.models.isEmpty()) {
                return "Now using LM Studio locally with " + LocalAiKit.effectiveModel(dr) + ".";
            }
            return "Selected LM Studio in Local Offline mode. Make sure its local server is running on port 1234.";
        }
        if (norm.matches("^(?:switch to |enable |use )?(?:cloud(?: ai)? mode|online mode|go online)$")) {
            LocalAiKit.setAiMode(LocalAiKit.MODE_CLOUD);
            markLocalBadge(false);
            log("local reflex (0 tokens): switch to cloud mode");
            return "Switched to Cloud Only mode.";
        }
        if (norm.matches("^(?:switch to |enable |use )?(?:hybrid(?: ai)? mode|auto[- ]fallback(?: mode)?)$")) {
            LocalAiKit.setAiMode(LocalAiKit.MODE_HYBRID);
            markLocalBadge(false);
            log("local reflex (0 tokens): hybrid mode");
            return "Switched to Hybrid Auto-Fallback mode.";
        }
        if (norm.matches("^(?:list |show |check |what )?(?:local (?:ai )?models(?: do i have| installed| available)?)$")) {
            LocalAiKit.DetectResult dr = LocalAiKit.detect();
            log("local reflex (0 tokens): list local models");
            if (!dr.connected) {
                return "No local AI server is running right now. Start Ollama or LM Studio first.";
            }
            if (dr.models.isEmpty()) {
                return LocalAiKit.providerDisplayName(dr.activeProvider)
                        + " is running, but no local models are installed.";
            }
            int show = Math.min(6, dr.models.size());
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < show; i++) {
                if (i > 0) sb.append(", ");
                sb.append(dr.models.get(i));
            }
            if (dr.models.size() > show) sb.append(", and ").append(dr.models.size() - show).append(" more");
            return LocalAiKit.providerDisplayName(dr.activeProvider) + " has " + dr.models.size()
                    + (dr.models.size() == 1 ? " model: " : " models: ") + sb + ".";
        }

        // 11) Zero-Click Direct YouTube Play Reflex (0 vision tokens, <1s)
        String ytQuery = extractYoutubePlayQuery(norm);
        if (ytQuery != null) {
            String vid = fetchFirstYoutubeVideoId(ytQuery);
            if (vid != null && !vid.isEmpty()) {
                String watchUrl = "https://www.youtube.com/watch?v=" + vid;
                log("youtube direct play -> " + watchUrl);
                try {
                    actOpenUrl(watchUrl);
                    return "Playing " + ytQuery + " on YouTube.";
                } catch (Throwable t) {
                    log("youtube direct play openurl failed: " + t.getMessage());
                }
            }
            // Fallback to search results + ScreenAgent only if HTTP fetch failed or returned no videoId
            try {
                String searchUrl = "https://www.youtube.com/results?search_query=" + enc(ytQuery);
                log("youtube direct play fallback -> " + searchUrl);
                actOpenUrl(searchUrl);
                if (hasAnyAi()) {
                    try {
                        sleepAbortable(2800);
                        String guiRes = runAction("gui",
                                "Click the first matching video thumbnail or title on YouTube to start playback for: " + ytQuery,
                                userText);
                        if (guiRes != null && guiRes.startsWith("done:")) {
                            return "Playing " + ytQuery + " on YouTube.";
                        }
                    } finally {
                        finishReflexDock();
                    }
                }
                return "Opened YouTube search results for " + ytQuery + ".";
            } catch (Throwable t) {
                log("youtube search fallback failed: " + t.getMessage());
            }
        }

        return null;
    }

    /* ============================================================
     * Phase 2 Module D: Fast Reflex Router (0-2ms local interception)
     * Deterministic tasks bypass the LLM entirely. Returns non-null
     * speech acknowledgment if handled, else null to fall through.
     * ============================================================ */
    public String tryReflex(String userText) {
        if (userText == null) return null;
        String low = userText.trim().toLowerCase(Locale.ROOT);
        if (low.isEmpty()) return null;
        // Light normalization: strip leading/trailing politeness + punctuation.
        String norm = low.replaceAll("\\s+", " ").trim();
        if (norm.startsWith("please ")) norm = norm.substring(7).trim();
        if (norm.endsWith(" please")) norm = norm.substring(0, norm.length() - 7).trim();
        norm = norm.replaceAll("[.!?]+$", "").trim();
        if (norm.isEmpty()) return null;
        try {
            // ---- Volume ----
            if (norm.contains("unmute")) {
                String r = runAction("volume", "unmute", userText);
                return "\u26A1 Reflex: " + r;
            }
            if (norm.contains("volume up") || norm.contains("turn volume up")
                    || norm.contains("increase volume") || norm.contains("raise volume")
                    || norm.equals("volume up") || norm.equals("turn it up")) {
                String r = runAction("volume", "up", userText);
                return "\u26A1 Reflex: " + r;
            }
            if (norm.contains("volume down") || norm.contains("turn volume down")
                    || norm.contains("decrease volume") || norm.contains("lower volume")
                    || norm.equals("volume down") || norm.equals("turn it down")) {
                String r = runAction("volume", "down", userText);
                return "\u26A1 Reflex: " + r;
            }
            if (norm.matches(".*\\bmute\\b.*") && !norm.contains("unmute")) {
                String r = runAction("volume", "mute", userText);
                return "\u26A1 Reflex: " + r;
            }
            // ---- Screenshot ----
            if (norm.contains("screenshot") || norm.contains("capture screen")
                    || norm.contains("capture my screen") || norm.contains("take a screen")) {
                String r = runAction("screenshot", "", userText);
                return "\u26A1 Reflex: " + r;
            }
            // ---- Lock (guard against "unlock") ----
            if (norm.matches(".*\\block\\b.*") && !norm.contains("unlock")) {
                if (norm.equals("lock") || norm.contains("lock pc") || norm.contains("lock screen")
                        || norm.contains("lock computer") || norm.contains("lock my")
                        || norm.length() < 20) {
                    String r = runAction("lock", "", userText);
                    return "\u26A1 Reflex: " + r;
                }
            }
            // ---- Clipboard ----
            if (norm.contains("read clipboard") || norm.contains("what is on my clipboard")
                    || norm.contains("what's on my clipboard") || norm.contains("whats on my clipboard")
                    || norm.contains("show clipboard") || norm.contains("clipboard contents")
                    || norm.equals("clipboard")) {
                String r = runAction("clipread", "", userText);
                return "\u26A1 Reflex: " + r;
            }
            // ---- Which apps are open ----
            if (norm.equals("list apps") || norm.equals("list open apps")
                    || norm.matches(".*\\b(what'?s|what is) open\\b.*")
                    || norm.matches(".*\\b(what|which|list|show)\\b.*\\b(apps|applications|windows|programs)\\b.*\\b(open|running)\\b.*")) {
                String r = runAction("listapps", "", userText);
                return "\u26A1 Reflex: " + r;
            }
            // ---- Close app: close/quit <app> ----
            if (norm.matches("^(close|quit|exit|kill)\\s+.+") && !norm.contains(" and ")) {
                String t = norm.replaceFirst("^(close|quit|exit|kill)\\s+", "")
                        .replaceAll("\\s+for me$", "").replaceFirst("^(the|my)\\s+", "").trim();
                if (t.matches("^(it|this|that|this window|this app|current window|the current window)$"))
                    t = sLastWindow == null ? "" : sLastWindow;
                if (!t.isEmpty() && !t.contains("proton") && !t.equals("all")) {
                    String r = runAction("closeapp", t, userText);
                    return "\u26A1 Reflex: " + r;
                }
            }
            // ---- Deterministic web: search/google/youtube/bare URL ----
            String web = tryReflexWeb(norm);
            if (web != null) return web;
            // ---- Deterministic app launch: open/launch <app> (exact, score>=1200) ----
            String app = tryReflexApp(norm);
            if (app != null) return app;
            // ---- Dictation continuity: say/type/tell it -> type into foreground ----
            String dict = tryReflexDictation(norm);
            if (dict != null) return dict;
        } catch (Throwable t) {
            log("reflex failed: " + t.getMessage());
            return null;
        }
        return null;
    }

    private String tryReflexWeb(String norm) {
        // google/search
        if (norm.matches("^(search|google)( for)?\\s+.+")) {
            String q = norm.replaceFirst("^(search|google)( for)?\\s+", "").trim();
            if (!q.isEmpty() && !q.contains(" and ")) {
                String r = runAction("search", q, norm);
                return "\u26A1 Reflex: " + r;
            }
        }
        if (norm.matches("^youtube\\s+.+")) {
            String q = norm.replaceFirst("^youtube\\s+", "").trim();
            if (!q.isEmpty()) {
                String r = runAction("youtube", q, norm);
                return "\u26A1 Reflex: " + r;
            }
        }
        // Explicit URL: http(s)://..., www...., or bare domain.
        String trimmed = norm.trim();
        // Strip leading open/launch/go to prefix for URL detection.
        String cand = trimmed.replaceFirst("^(open|launch|go to|visit)\\s+", "").trim();
        if (isExplicitUrl(cand)) {
            String r = runAction("openurl", cand, norm);
            return "\u26A1 Reflex: " + r;
        }
        if (isExplicitUrl(trimmed)) {
            String r = runAction("openurl", trimmed, norm);
            return "\u26A1 Reflex: " + r;
        }
        return null;
    }

    private static boolean isExplicitUrl(String s) {
        if (s == null || s.isEmpty() || s.contains(" ")) return false;
        String l = s.toLowerCase(Locale.ROOT);
        if (l.startsWith("http://") || l.startsWith("https://") || l.startsWith("www.")) return true;
        // bare domain like youtube.com, gemini.google.com
        if (l.matches("^[a-z0-9\\-]+(\\.[a-z0-9\\-]+)+(/\\S*)?$")
                && l.matches(".*\\.(com|org|net|io|ai|dev|gov|edu|co|in|app|gg|xyz)(/.*)?$")) return true;
        return false;
    }

    /** Maps famous browser apps with no local install to direct URLs (offline-safe). */
    private static String wellKnownWebApp(String target) {
        if (target == null) return null;
        String t = target.toLowerCase(Locale.ROOT).trim();
        // Strip trailing site words: "gemini website" -> "gemini".
        t = t.replaceAll("\\s+(website|web app|app|site)$", "").trim();
        switch (t) {
            case "gemini": return "https://gemini.google.com";
            case "chatgpt": case "chat gpt": case "chat gpt 4": return "https://chatgpt.com";
            case "claude": return "https://claude.ai";
            case "copilot": return "https://copilot.microsoft.com";
            case "youtube": return "https://www.youtube.com";
            case "gmail": return "https://mail.google.com";
            case "drive": case "google drive": return "https://drive.google.com";
            case "docs": case "google docs": return "https://docs.google.com";
            default: return null;
        }
    }

    private String tryReflexApp(String norm) {
        String target = null;
        if (norm.matches("^(open|launch|start)\\s+.+")) {
            target = norm.replaceFirst("^(open|launch|start)\\s+", "").trim();
        }
        if (target == null || target.isEmpty()) return null;
        // Multi-step ("open X and ...") goes to the LLM planner.
        if (target.contains(" and ")) return null;
        // URL-like targets are handled by the web branch.
        if (isExplicitUrl(target)) return null;
        // Strip trailing "for me" politeness.
        target = target.replaceAll("\\s+for me$", "").trim();
        if (target.isEmpty()) return null;
        // Well-known browser web apps (Gemini/ChatGPT/...) have no local AppIndex
        // entry -- open them directly so "open gemini" works offline in <10ms.
        String webApp = wellKnownWebApp(target);
        if (webApp != null) {
            String r = runAction("openurl", webApp, norm);
            sLastApp = target;
            String wt = webTitleForUrl(webApp);
            sLastWindow = wt != null ? wt : "Chrome";
            log("reflex webapp: " + target + " -> " + webApp);
            return "\u26A1 Reflex: " + r;
        }
        // Already running? Focus it instead of launching a second copy.
        String alreadyOpen = focusIfOpen(target);
        if (alreadyOpen != null) return "\u26A1 Reflex: " + alreadyOpen;
        target = fixAppAlias(target);
        Match m = AppIndex.bestMatch(target);
        if (m != null && m.app != null && m.score >= 1200) {
            String launchRes = AppIndex.launch(m.app);
            // Mirror actOpenApp memory bookkeeping for follow-up continuity.
            sLastApp = m.app.name;
            String g = sLastApp.toLowerCase(Locale.ROOT);
            if (g.contains("code")) sLastWindow = "Visual Studio Code";
            else if (g.contains("chrome")) sLastWindow = "Chrome";
            else if (g.contains("notepad")) sLastWindow = "Notepad";
            else if (g.contains("edge")) sLastWindow = "Edge";
            else sLastWindow = sLastApp;
            log("reflex app: " + target + " -> " + m.app.name + " (" + m.score + ")");
            return "\u26A1 Reflex: " + launchRes;
        }
        return null;
    }

    private String tryReflexDictation(String norm) {
        String dictate = null;
        if (norm.matches("^say\\s+.+")) dictate = norm.replaceFirst("^say\\s+", "").trim();
        else if (norm.matches("^type\\s+.+")) dictate = norm.replaceFirst("^type\\s+", "").trim();
        else if (norm.matches("^tell (it|him|her|them)\\s+.+"))
            dictate = norm.replaceFirst("^tell (it|him|her|them)\\s+", "").trim();
        else return null;
        if (dictate.isEmpty()) return null;
        // Strip "to say"/"that" preambles: "tell it to say hello" -> "hello".
        dictate = dictate.replaceFirst("^(to say|to type|that)\\s+", "").trim();
        // Strip surrounding quotes.
        if (dictate.length() >= 2 && ((dictate.startsWith("\"") && dictate.endsWith("\""))
                || (dictate.startsWith("'") && dictate.endsWith("'"))))
            dictate = dictate.substring(1, dictate.length() - 1).trim();
        if (dictate.isEmpty()) return null;
        // Fast foreground peek (no blocking PowerShell): cached title or session memory.
        String fg = "";
        try {
            long age = System.currentTimeMillis() - fgCacheTime;
            if (age < FG_TTL_MS && fgCacheTitle != null) fg = fgCacheTitle;
            else if (sLastWindow != null) fg = sLastWindow;
        } catch (Throwable ignored) {}
        String fgl = fg == null ? "" : fg.toLowerCase(Locale.ROOT);
        boolean chatLike = fgl.contains("gemini") || fgl.contains("chatgpt") || fgl.contains("chat gpt")
                || fgl.contains("claude") || fgl.contains("chrome") || fgl.contains("edge")
                || fgl.contains("firefox") || fgl.contains("browser") || fgl.contains("notepad")
                || fgl.contains("code") || fgl.contains("vscode") || fgl.contains("word")
                || fgl.contains("docs") || fgl.contains("editor");
        // If we have evidence of a chat/editor foreground (or session memory of one),
        // type directly; otherwise let the LLM decide (speak vs type).
        if (!chatLike) {
            // Fall back to session memory: if last window was chat-like, still dictate.
            String sl = sLastWindow == null ? "" : sLastWindow.toLowerCase(Locale.ROOT);
            String sa = sLastApp == null ? "" : sLastApp.toLowerCase(Locale.ROOT);
            boolean memChat = sl.contains("gemini") || sl.contains("chrome") || sl.contains("notepad")
                    || sl.contains("code") || sa.contains("chrome") || sa.contains("gemini")
                    || sa.contains("notepad") || sa.contains("edge");
            if (!memChat) return null;
        }
        String r = runAction("type", dictate, norm);
        return "\u26A1 Reflex: " + r + " \"" + dictate + "\"";
    }

    public void clearSession() {
        synchronized (history) {
            history.clear();
            sLastApp = sLastWindow = sLastTyped = sLastTopic = "";
        }
    }

    /** STT tuned for the short wake phrase (English, biased towards "Hey Proton"). */
    public String transcribeWake(byte[] wav) throws Exception {
        if (!hasGoogle()) return "";
        return googleTranscribeWithFallback(wav);
    }

    public String transcribe(byte[] wav) throws Exception {
        if (!hasGoogle()) {
            throw new IllegalStateException("add a free Google key in Settings for voice input");
        }
        return googleTranscribeWithFallback(wav);
    }

    private String googleTranscribeWithFallback(byte[] wav) throws Exception {
        String b64 = Base64.getEncoder().encodeToString(wav);
        String prompt = "Transcribe this audio verbatim. Return only the spoken words.";
        String json = "{\"contents\":[{\"parts\":[{\"text\":" + js(prompt) + "},"
                    + "{\"inline_data\":{\"mime_type\":\"audio/wav\",\"data\":" + js(b64) + "}}]}],"
                    + "\"generationConfig\":{\"temperature\":0.0,\"maxOutputTokens\":512}}";
        String[] models = {GEMINI_STT, GEMINI_FAST};
        Exception last = null;
        for (int i = 0; i < models.length; i++) {
            String m = models[i];
            for (int retry = 0; retry < (i == models.length - 1 ? 2 : 1); retry++) {
                try {
                    String res = googlePostRaw(m, "generateContent", json, 60000);
                    return extractGeminiText(res).trim();
                } catch (Exception ex) {
                    last = ex;
                    log("stt " + m + " failed: " + shortStr(String.valueOf(ex.getMessage())));
                    if (i == models.length - 1 && retry == 0 && ex instanceof ApiException
                            && ((ApiException) ex).isRetryable()) {
                        try { Thread.sleep(600); } catch (InterruptedException ignored) {}
                        continue;
                    }
                    break;
                }
            }
        }
        throw last != null ? last : new Exception("speech transcription failed");
    }

    /** Immediately stops whatever the assistant is saying. */
    public void stopSpeaking() {
        speechCancelled = true;
        synchronized (activeTtsStreams) {
            for (TtsStream st : activeTtsStreams) {
                try { st.abort(); } catch (Throwable ignored) {}
            }
            activeTtsStreams.clear();
        }
        try { if (warmWinTts != null) warmWinTts.stop(); } catch (Throwable ignored) {}
        Clip c = activeClip;
        if (c != null) { try { c.stop(); c.close(); } catch (Throwable ignored) {} }
        SourceDataLine sl = activeLine;
        if (sl != null) { try { sl.stop(); sl.flush(); sl.close(); } catch (Throwable ignored) {} }
        Process p = speechProc;
        if (p != null) { try { p.destroy(); } catch (Throwable ignored) {} }
    }

    public static boolean isOpenRouterTtsRateLimited(Throwable t) {
        if (t instanceof ApiException) {
            int s = ((ApiException) t).status;
            if (s == 429 || s == 502 || s == 503) return true;
        }
        String m = String.valueOf(t == null ? "" : t.getMessage()).toLowerCase(Locale.ROOT);
        return m.contains("429") || m.contains("502") || m.contains("503");
    }

    public static boolean isGeminiTtsRateLimited(Throwable t) {
        if (t instanceof ApiException && ((ApiException) t).status == 429) return true;
        String m = String.valueOf(t == null ? "" : t.getMessage()).toLowerCase(Locale.ROOT);
        return m.contains("429") || m.contains("resource_exhausted");
    }

    public static long googleTtsCooldownMs(Throwable t) {
        String m = String.valueOf(t == null ? "" : t.getMessage()).toLowerCase(Locale.ROOT);
        return (m.contains("daily") || m.contains("quota")) ? 60 * 60_000L : 15 * 60_000L;
    }

    public void speak(String text) {
        speak(text, null);
    }

    public void speak(String text, Runnable onAudioStart) {
        if (text == null || text.trim().isEmpty()) {
            if (onAudioStart != null) try { onAudioStart.run(); } catch (Throwable ignored) {}
            return;
        }
        if (SwingUtilities.isEventDispatchThread()) {
            Thread bg = new Thread(() -> speak(text, onAudioStart), "proton-tts-worker");
            bg.setDaemon(true);
            bg.start();
            return;
        }
        speechCancelled = false;
        final boolean[] fired = {false};
        Runnable fireOnce = () -> {
            if (!fired[0]) {
                fired[0] = true;
                if (onAudioStart != null) {
                    try { onAudioStart.run(); } catch (Throwable ignored) {}
                }
            }
        };
        boolean played = false;
        long now = System.currentTimeMillis();
        if (hasOpenRouter() && !LocalAiKit.isLocalOnly() && !speechCancelled && now >= openrouterTtsBlockedUntil) {
            try {
                played = speakWith(text, false, fireOnce);
            } catch (Throwable t) {
                if (isOpenRouterTtsRateLimited(t)) {
                    openrouterTtsBlockedUntil = System.currentTimeMillis() + 5 * 60_000L;
                    log("openrouter tts rate-limited (" + shortStr(String.valueOf(t.getMessage())) + ") - cooling down 5m");
                } else {
                    log("openrouter tts failed: " + shortStr(String.valueOf(t.getMessage())));
                }
            }
        }
        now = System.currentTimeMillis();
        if (!played && hasGoogle() && !LocalAiKit.isLocalOnly() && !speechCancelled
                && (now >= geminiTtsBlockedUntil || now >= geminiTtsProBlockedUntil || now >= cloudTtsBlockedUntil)) {
            try {
                played = speakWith(text, true, fireOnce);
            } catch (Throwable t) {
                log("google api tts chain exhausted: " + shortStr(String.valueOf(t.getMessage())));
            }
        }
        if (!played && !LocalAiKit.isLocalOnly() && !speechCancelled && (hasGoogle() || hasOpenRouter())) {
            try {
                played = speakGoogleTranslateTts(text, fireOnce);
            } catch (Throwable t) {
                log("google translate tts failed: " + shortStr(String.valueOf(t.getMessage())));
            }
        }
        if (!played && !speechCancelled) {
            if (isWin()) {
                played = warmWinTts != null && warmWinTts.speak(text, fireOnce);
            }
            if (!played && !speechCancelled) {
                fireOnce.run();
                speakNative(text);
            }
        }
        if (!speechCancelled) fireOnce.run();
    }

    /** Streams the full reply in a single HTTP request directly into SourceDataLine. */
    public boolean speakWith(String text, boolean useGoogle, Runnable onAudioStart) throws Exception {
        String clean = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) return true;
        TtsStream st = startTtsStream(clean, useGoogle);
        SourceDataLine[] lineHolder = new SourceDataLine[1];
        AudioFormat[] lineFmt = new AudioFormat[1];
        boolean started = false;
        try {
            if (speechCancelled) return false;
            awaitStreamReady(st, 25000);
            if (speechCancelled) return false;
            if (st.error != null && !st.hasAudio) {
                Throwable err = st.error;
                throw (err instanceof Exception ? (Exception) err : new Exception(err));
            }
            started = playTtsStream(st, lineHolder, lineFmt, onAudioStart);
        } finally {
            st.abort();
            activeTtsStreams.remove(st);
            SourceDataLine line = lineHolder[0];
            if (line != null) {
                if (!speechCancelled) { try { line.drain(); } catch (Throwable ignored) {} }
                try { line.stop(); } catch (Throwable ignored) {}
                try { line.flush(); } catch (Throwable ignored) {}
                try { line.close(); } catch (Throwable ignored) {}
                if (activeLine == line) activeLine = null;
            }
        }
        return started;
    }

    private TtsStream startTtsStream(String text, boolean useGoogle) {
        TtsStream st = new TtsStream();
        activeTtsStreams.add(st);
        Thread th = new Thread(() -> {
            try {
                if (useGoogle) produceGoogleTtsStream(text, st);
                else produceOpenRouterTtsStream(text, st);
            } catch (Throwable ex) {
                st.error = ex;
            } finally {
                st.queue.offer(TTS_EOF);
                st.signalReady();
            }
        }, "tts-stream");
        th.setDaemon(true);
        th.start();
        return st;
    }

    private void awaitStreamReady(TtsStream st, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        synchronized (st.readyLock) {
            while (!st.ready && !st.closed && !speechCancelled) {
                long rem = deadline - System.currentTimeMillis();
                if (rem <= 0) {
                    if (st.error == null) st.error = new Exception("tts stream timed out");
                    break;
                }
                try { st.readyLock.wait(Math.min(200, rem)); }
                catch (InterruptedException ie) { break; }
            }
        }
    }

    private boolean playTtsStream(TtsStream st, SourceDataLine[] lineHolder,
                                  AudioFormat[] lineFmt, Runnable onAudioStart) throws Exception {
        AudioFormat af = st.format;
        int frame = Math.max(1, af.getFrameSize());
        // ~150 ms startup buffer so playback begins fast without underrun stutter
        int targetBuf = Math.max(frame, ((int) (af.getSampleRate() * frame * 0.150)) / frame * frame);
        ByteArrayOutputStream prebuf = new ByteArrayOutputStream(targetBuf + 4096);
        boolean eofReached = false;
        while (!speechCancelled && !st.closed && prebuf.size() < targetBuf) {
            byte[] chunk = st.queue.poll(25, TimeUnit.SECONDS);
            if (chunk == null) break;
            if (chunk == TTS_EOF) { eofReached = true; break; }
            prebuf.write(chunk, 0, chunk.length);
        }
        if (speechCancelled || st.closed) return false;
        byte[] initial = prebuf.toByteArray();
        if (initial.length == 0) {
            if (st.error != null) {
                Throwable err = st.error;
                throw (err instanceof Exception ? (Exception) err : new Exception(err));
            }
            return false;
        }

        SourceDataLine line = lineHolder[0];
        if (line == null || lineFmt[0] == null || !af.matches(lineFmt[0])) {
            if (line != null) {
                if (!speechCancelled) { try { line.drain(); } catch (Throwable ignored) {} }
                try { line.stop(); line.flush(); line.close(); } catch (Throwable ignored) {}
            }
            line = (SourceDataLine) AudioSystem.getLine(new DataLine.Info(SourceDataLine.class, af));
            line.open(af, Math.max(16384, targetBuf * 2));
            line.start();
            lineHolder[0] = line;
            lineFmt[0] = af;
            activeLine = line;
        }

        byte[] carry = new byte[frame];
        int carryLen = 0;

        int aligned = (initial.length / frame) * frame;
        if (aligned > 0) {
            line.write(initial, 0, aligned);
            if (onAudioStart != null) onAudioStart.run();
        }
        int left = initial.length - aligned;
        if (left > 0) {
            System.arraycopy(initial, aligned, carry, 0, left);
            carryLen = left;
        }

        if (!eofReached) {
            while (!speechCancelled && !st.closed) {
                byte[] chunk = st.queue.poll(25, TimeUnit.SECONDS);
                if (chunk == null || chunk == TTS_EOF) break;
                if (chunk.length == 0) continue;
                if (carryLen > 0) {
                    byte[] merged = new byte[carryLen + chunk.length];
                    System.arraycopy(carry, 0, merged, 0, carryLen);
                    System.arraycopy(chunk, 0, merged, carryLen, chunk.length);
                    chunk = merged;
                    carryLen = 0;
                }
                int wlen = (chunk.length / frame) * frame;
                if (wlen > 0) {
                    line.write(chunk, 0, wlen);
                    if (onAudioStart != null) onAudioStart.run();
                }
                int rem = chunk.length - wlen;
                if (rem > 0) {
                    System.arraycopy(chunk, wlen, carry, 0, rem);
                    carryLen = rem;
                }
            }
        }
        return true;
    }

    public void remember(String role, String content) {
        if (content == null) return;
        String c = content.trim();
        if (c.isEmpty()) return;
        synchronized (history) {
            history.add(new ChatMsg(role, c));
            while (history.size() > HISTORY_MAX) history.remove(0);
        }
    }

    public String sessionSnapshot() {
        StringBuilder b = new StringBuilder();
        b.append("- NOW: ").append(java.time.LocalDateTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy, h:mm a", Locale.ENGLISH))).append('\n');
        b.append(UserFacts.promptBlock());
        b.append(MemoryVault.promptBlock(lastUserQueryForMemory));
        b.append(SkillStore.promptLine());
        if (!sLastApp.isEmpty())    b.append("- last app opened: ").append(sLastApp).append('\n');
        if (!sLastWindow.isEmpty()) b.append("- last window focused: ").append(sLastWindow).append('\n');
        if (!sLastTopic.isEmpty())  b.append("- last content written about: ").append(sLastTopic).append('\n');
        if (!sLastTyped.isEmpty()) {
            String t = sLastTyped.length() > 240 ? sLastTyped.substring(0, 240) + "..." : sLastTyped;
            b.append("- last text written (start): ").append(t.replace('\n', ' ')).append('\n');
        }
        // Phase 2 Module C: ground follow-ups in the live OS foreground window.
        try {
            String fg = getForegroundTitleFast();
            if (fg != null && !fg.trim().isEmpty()) {
                String clean = fg.trim().replace('"', '\'');
                if (clean.length() > 160) clean = clean.substring(0, 160);
                b.append("- current active foreground window: \"").append(clean).append("\"\n");
            }
        } catch (Throwable ignored) {}
        if (lastScreenDesc != null && !lastScreenDesc.isEmpty()
                && System.currentTimeMillis() - lastScreenTime < 600000L) {
            String d = lastScreenDesc.replace('\n', ' ');
            if (d.length() > 700) d = d.substring(0, 700) + "...";
            b.append("- LAST SCREEN SEEN (by vision, ")
             .append((System.currentTimeMillis() - lastScreenTime) / 1000).append("s ago): ").append(d).append('\n');
        }
        // Awareness: what is actually open right now.
        try {
            List<String> wins = openWindowsFast();
            if (!wins.isEmpty()) {
                StringBuilder w = new StringBuilder();
                int n = 0;
                for (String e : wins) {
                    if (n++ >= 20) break;
                    String c = e.replace('"', '\'');
                    if (c.length() > 80) c = c.substring(0, 80);
                    if (w.length() > 0) w.append(" ; ");
                    w.append(c);
                }
                b.append("- OPEN WINDOWS right now (process|title): ").append(w).append('\n');
            }
        } catch (Throwable ignored) {}
        if (b.length() == 0) return "(no prior session state)\n";
        return b.toString();
    }

    /* ============================================================
     * SPEED: never block a command on PowerShell
     * ============================================================ */
    private static final java.util.concurrent.atomic.AtomicBoolean ctxRefreshing = new java.util.concurrent.atomic.AtomicBoolean(false);

    /** Refreshes the foreground title + window list in the background (cheap to call often). */
    public static void refreshContextAsync() {
        if (!ctxRefreshing.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> {
            try { fgCacheTime = 0L; getForegroundTitle(); openWindows(true); }
            catch (Throwable ignored) {}
            finally { ctxRefreshing.set(false); }
        }, "proton-ctx");
        t.setDaemon(true);
        t.start();
    }

    public static String getForegroundTitleFast() {
        if (fgCacheTime == 0L) return getForegroundTitle();                       // very first call only
        if (System.currentTimeMillis() - fgCacheTime > FG_TTL_MS) refreshContextAsync();
        return fgCacheTitle;
    }

    public static List<String> openWindowsFast() {
        if (winCacheTime == 0L) return openWindows(true);                         // very first call only
        if (System.currentTimeMillis() - winCacheTime > 2500) refreshContextAsync();
        return winCache;
    }

    /** Opens the TLS connection, pre-warms local Windows TTS, and primes caches. */
    public void warmUp() {
        if (warmWinTts != null) warmWinTts.warmUpAsync();
        if (!hasKey()) return;
        Thread t = new Thread(() -> {
            try { fgCacheTime = 0L; getForegroundTitle(); openWindows(true); } catch (Throwable ignored) {}
            if (hasGoogle()) {
                try {
                    String u = GOOGLE_BASE + "/models?key=" + enc(googleKey);
                    HttpURLConnection c = (HttpURLConnection) URI.create(u).toURL().openConnection();
                    c.setConnectTimeout(5000); c.setReadTimeout(5000);
                    readStr(c.getInputStream());
                } catch (Throwable ignored) {}
            }
            if (hasOpenRouter()) {
                try {
                    HttpURLConnection c = orConn("/auth/key", 5000);
                    c.setConnectTimeout(5000);
                    readStr(c.getInputStream());
                } catch (Throwable ignored) {}
            }
        }, "proton-warmup");
        t.setDaemon(true);
        t.start();
    }

    /* ============================================================
     * SKILL FORGE: Proton writes, tests, repairs, saves and runs its own new abilities
     * ============================================================ */
    public volatile java.util.function.Consumer<String> alertSpeaker;
    public volatile java.util.function.Consumer<String> sayAloud;     // speak (no pop-up) when Proton is idle
    public final java.util.concurrent.ScheduledExecutorService skillPool = java.util.concurrent.Executors.newScheduledThreadPool(2, r -> {
        Thread t = new Thread(r, "proton-skill"); t.setDaemon(true); return t; });
    public final Map<String, java.util.concurrent.ScheduledFuture<?>> monitors = new java.util.concurrent.ConcurrentHashMap<>();
    public final Map<String, String> skillStatus = new java.util.concurrent.ConcurrentHashMap<>();
    public final Map<String, Long> skillStatusAt = new java.util.concurrent.ConcurrentHashMap<>();
    public final Map<String, Long> alertSeen = new java.util.concurrent.ConcurrentHashMap<>();
    public volatile String pendingSkill = "";

    public static final java.util.regex.Pattern SKILL_CREATE_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(?:develop|create|build|make|generate|design|write|add|code|invent|craft|program|forge|install)\\b[^.?!]{0,50}\\b(?:skills?|abilit(?:y|ies)|capabilit(?:y|ies))\\b"
      + "|\\bnew (?:skill|ability|capability)\\b|\\b(?:teach|train|upgrade|improve) yourself\\b|\\bgive yourself (?:a |the )?(?:new )?(?:skill|ability)\\b"
      + "|\\bgain (?:a |the )?(?:new )?(?:skill|ability)\\b");

    public static final String FORGE_PROMPT =
        "You are the SKILL FORGE of PROTON, a desktop AI coworker built by Dev365. The user wants a NEW ability. Write ONE complete, self-contained script that implements it.\n" +
        "Target platform: {OS}. The script runs non-interactively (no prompts, no admin rights) and must finish within 20 seconds.\n\n" +
        "OUTPUT FORMAT (exactly this, nothing else, no markdown fences):\n" +
        "NAME: short_snake_case_name\n" +
        "TITLE: Human Readable Title\n" +
        "DESCRIPTION: one sentence\n" +
        "TRIGGERS: phrase one | phrase two | ... (6 to 10 natural things the user might say later to use it; lowercase; at least two words each)\n" +
        "MODE: oneshot or monitor\n" +
        "INTERVAL: seconds between checks (monitor only; 10 to 300; default 30)\n" +
        "LANGUAGE: {LANG}\n" +
        "===CODE===\n" +
        "<the script>\n" +
        "===END===\n\n" +
        "RULES\n" +
        "- MODE oneshot (answers on demand): print the answer the user wants as short plain sentences or lines.\n" +
        "- MODE monitor (anything about watching, monitoring, tracking, keeping an eye, alerting): print exactly ONE line starting with 'STATUS: ' that sums up the current state as a natural spoken sentence " +
        "(for example 'STATUS: CPU 23 percent, memory 61 percent, disk C 74 percent full, battery 88 percent.') and one line 'ALERT: <spoken sentence>' for EACH problem right now. " +
        "Use the thresholds from the request; otherwise sensible defaults (CPU above 90 percent, memory above 90 percent, any disk above 90 percent full, battery below 15 percent while unplugged, unusually high temperature).\n" +
        "- READ-ONLY by default: never delete, modify, kill, install, download, upload or change anything unless the user explicitly asked for exactly that action.\n" +
        "- Output with Write-Output only (PowerShell) or print (python). No colours, no tables, no progress bars, no Write-Host.\n" +
        "- Wrap every probe in try/catch and use -ErrorAction SilentlyContinue so one missing sensor never breaks the script. Built-in cmdlets / standard library only, no modules, no internet unless the user asked for it.\n" +
        "- PowerShell 5.1 facts: use Get-CimInstance (never Get-WmiObject). CPU: (Get-CimInstance Win32_Processor | Measure-Object -Property LoadPercentage -Average).Average. " +
        "Memory: Get-CimInstance Win32_OperatingSystem (TotalVisibleMemorySize and FreePhysicalMemory are in KB). Disks: Get-CimInstance Win32_LogicalDisk -Filter 'DriveType=3'. " +
        "Battery: Get-CimInstance Win32_Battery (EstimatedChargeRemaining; BatteryStatus 1 means discharging). Uptime: (Get-Date) - (Get-CimInstance Win32_OperatingSystem).LastBootUpTime. " +
        "Top processes: Get-Process | Sort-Object CPU -Descending | Select-Object -First 3. Network: Get-NetAdapter, Test-Connection -Count 1 -Quiet.\n" +
        "- For a system monitor include CPU, memory, disks, battery (if present), uptime and the top process; keep the STATUS sentence short.\n";

    /** One call to the coding/thinking model. Overridable for tests. */
    public String forgeCall(String msgsJson) throws Exception {
        String content = completeCode(msgsJson, 4500, 0.3);
        if (content == null || content.trim().isEmpty()) throw new Exception("the model returned nothing");
        return cleanComplex(content);
    }

    public String forgeMsgs(String request, String prevCode, String error, String output) {
        String lang = isWin() ? "powershell" : "python (or sh for trivial tasks)";
        String os = isWin() ? "Windows (PowerShell 5.1)" : isMac() ? "macOS (python3 or sh)" : "Linux (python3 or sh)";
        String sys = FORGE_PROMPT.replace("{OS}", os).replace("{LANG}", lang);
        StringBuilder u = new StringBuilder("Skill request: ").append(request).append('\n');
        if (prevCode != null && !prevCode.isEmpty()) {
            u.append("\nYour previous script:\n").append(prevCode).append("\n\nIt failed or produced no usable output.\nERROR OUTPUT:\n")
             .append(error == null || error.isEmpty() ? "(none)" : (error.length() > 1500 ? error.substring(0, 1500) : error))
             .append("\nSTANDARD OUTPUT:\n").append(output == null || output.isEmpty() ? "(empty)" : (output.length() > 800 ? output.substring(0, 800) : output))
             .append("\n\nFix it and return the COMPLETE corrected answer in the same output format.");
        } else if (error != null && !error.isEmpty()) {
            u.append('\n').append(error);
        }
        return "{\"role\":\"system\",\"content\":" + js(sys) + "},{\"role\":\"user\",\"content\":" + js(u.toString()) + "}";
    }

    public static String field(String head, String key) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?im)^\\s*" + key + "\\s*:\\s*(.+)$").matcher(head);
        return m.find() ? m.group(1).trim() : "";
    }

    /** Parses the forge format into a spec map ("_code" holds the script). */
    public Map<String, Object> parseForge(String raw) {
        if (raw == null) return null;
        String txt = raw.replace("\r", "");
        java.util.regex.Matcher cm = java.util.regex.Pattern.compile("(?is)===CODE===\\s*(.*?)\\s*(?:===END===|$)").matcher(txt);
        if (!cm.find()) return null;
        String code = cm.group(1).trim().replaceAll("(?s)^```[a-zA-Z0-9]*\\s*", "").replaceAll("(?s)\\s*```\\s*$", "").trim();
        if (code.length() < 20) return null;
        String head = txt.substring(0, cm.start());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("name", field(head, "NAME"));
        m.put("title", field(head, "TITLE"));
        m.put("description", field(head, "DESCRIPTION"));
        List<Object> trig = new ArrayList<>();
        for (String t : field(head, "TRIGGERS").split("\\|")) {
            String x = t.trim().toLowerCase(Locale.ROOT).replaceAll("^[\"'`]+|[\"'`]+$", "");
            if (x.length() >= 4) trig.add(x);
        }
        m.put("triggers", trig);
        m.put("mode", field(head, "MODE").toLowerCase(Locale.ROOT));
        m.put("interval", field(head, "INTERVAL"));
        m.put("language", field(head, "LANGUAGE").toLowerCase(Locale.ROOT));
        m.put("_code", code);
        return m;
    }

    @SuppressWarnings("unchecked")
    public void normalizeSpec(Map<String, Object> sp, String request, String code) {
        String title = SkillStore.str(sp.get("title"));
        String name = SkillStore.clean(SkillStore.str(sp.get("name")));
        if (name.isEmpty()) name = SkillStore.clean(title);
        if (name.length() < 3) name = "skill_" + Integer.toHexString(request.hashCode() & 0xffff);
        if (title.isEmpty()) title = capWords(name.replace('_', ' '));
        sp.put("name", name);
        sp.put("title", title);
        if (SkillStore.str(sp.get("description")).isEmpty()) sp.put("description", title);
        String mode = SkillStore.str(sp.get("mode"));
        if (!mode.equals("monitor") && !mode.equals("oneshot")) mode = code.contains("STATUS:") ? "monitor" : "oneshot";
        sp.put("mode", mode);
        int iv = 30;
        try { iv = Integer.parseInt(SkillStore.str(sp.get("interval")).replaceAll("[^0-9]", "")); } catch (Exception ignored) {}
        sp.put("interval", (long) Math.max(10, Math.min(300, iv)));
        String lang = SkillStore.str(sp.get("language"));
        if (isWin()) lang = "powershell";
        else if (!lang.equals("python") && !lang.equals("sh")) lang = lang.contains("sh") ? "sh" : "python";
        sp.put("language", lang);
        List<Object> trig = (List<Object>) sp.get("triggers");
        if (trig == null) { trig = new ArrayList<>(); sp.put("triggers", trig); }
        if (trig.size() < 2) { trig.add(title.toLowerCase(Locale.ROOT)); trig.add(name.replace('_', ' ')); }
        sp.put("request", request);
    }

    public static final class RunRes { public int exit = -1; public String out = "", err = ""; public boolean timedOut; }

    public static Thread pump(final InputStream in, final StringBuilder sb) {
        Thread t = new Thread(() -> {
            try (java.io.BufferedReader br = new java.io.BufferedReader(new java.io.InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) if (sb.length() < 40000) sb.append(line).append('\n');
            } catch (Throwable ignored) {}
        }, "proton-skill-io");
        t.setDaemon(true);
        t.start();
        return t;
    }

    public RunRes runScript(Map<String, Object> spec, int timeoutSec) {
        RunRes r = new RunRes();
        try {
            File sf = SkillStore.scriptFile(spec);
            String lang = SkillStore.str(spec.get("language"));
            List<String> cmd = new ArrayList<>();
            if (lang.equals("powershell"))
                cmd.addAll(Arrays.asList("powershell", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", sf.getAbsolutePath()));
            else if (lang.equals("python")) cmd.addAll(Arrays.asList(isWin() ? "python" : "python3", sf.getAbsolutePath()));
            else cmd.addAll(Arrays.asList("sh", sf.getAbsolutePath()));
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.directory(SkillStore.dir());
            final Process p = pb.start();
            try { p.getOutputStream().close(); } catch (Throwable ignored) {}
            StringBuilder so = new StringBuilder(), se = new StringBuilder();
            Thread t1 = pump(p.getInputStream(), so), t2 = pump(p.getErrorStream(), se);
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { r.timedOut = true; p.destroyForcibly(); }
            t1.join(1500); t2.join(1500);
            r.exit = r.timedOut ? -1 : p.exitValue();
            r.out = so.toString().trim();
            r.err = se.toString().trim();
        } catch (Throwable ex) { r.err = String.valueOf(ex.getMessage()); }
        return r;
    }

    public static boolean scriptFailed(RunRes r, String mode) {
        if (r.timedOut || r.exit != 0) return true;
        if (r.err.contains("CategoryInfo") || r.err.contains("ParserError") || r.err.contains("FullyQualifiedErrorId")
                || r.err.contains("Traceback") || r.err.contains("SyntaxError")) return true;
        if (r.out.isEmpty()) return true;
        return mode.equals("monitor") && !r.out.contains("STATUS:");
    }

    public static String describe(RunRes r) {
        if (r.timedOut) return "the script took longer than 25 seconds";
        String e = r.err.isEmpty() ? (r.out.isEmpty() ? "it printed nothing" : "unexpected output") : r.err;
        return e.length() > 400 ? e.substring(0, 400) : e;
    }

    /** Spoken form of a script's output (short outputs as-is, long ones summarised). */
    public String speakable(String request, String out) {
        String flat = cleanSpoken(out.replaceAll("(?m)^\\s*(STATUS|ALERT):\\s*", "").replace('\n', ' '));
        if (flat.length() <= 260) return flat;
        try {
            String sys = "You are PROTON. A script just ran for the user's request. Turn its output into a short spoken answer: 1 to 3 sentences, plain words, "
                       + "say numbers naturally, no markdown, mention only what matters.";
            String msgs = "{\"role\":\"system\",\"content\":" + js(sys) + "},{\"role\":\"user\",\"content\":"
                        + js("Request: " + request + "\n\nOUTPUT:\n" + (out.length() > 6000 ? out.substring(0, 6000) : out)) + "}";
            String c = completeFast(msgs, 350, 0.3);
            if (c != null && !c.trim().isEmpty()) return cleanSpoken(c);
        } catch (Throwable t) { log("skill summary failed: " + shortStr(String.valueOf(t.getMessage()))); }
        return flat.substring(0, 300);
    }

    /** STATUS sentence plus any ALERT sentences. */
    public static String statusLine(String out) {
        String status = ""; StringBuilder alerts = new StringBuilder();
        for (String line : out.split("\\r?\\n")) {
            String t = line.trim();
            if (t.regionMatches(true, 0, "STATUS:", 0, 7)) status = t.substring(7).trim();
            else if (t.regionMatches(true, 0, "ALERT:", 0, 6)) alerts.append(' ').append(t.substring(6).trim());
        }
        String r = status;
        if (alerts.length() > 0) r = (r + " Warning:" + alerts).trim();
        return cleanSpoken(r);
    }

    /** Builds, tests (and repairs) a brand-new skill from the user's request. Returns what Proton says. */
    public String createSkill(String request) throws Exception {
        log("skill forge: " + request);
        String raw = forgeCall(forgeMsgs(request, null, null, null));
        String code = "", lastErr = "", name = "";
        boolean saved = false, updated = false;
        Map<String, Object> sp = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            sp = parseForge(raw);
            if (sp == null) {
                raw = forgeCall(forgeMsgs(request, null, "Your last answer did not follow the required output format. Use the exact format.", null));
                continue;
            }
            code = (String) sp.remove("_code");
            normalizeSpec(sp, request, code);
            name = SkillStore.str(sp.get("name"));
            String[] risk = SkillStore.assess(code);
            if (risk[0].equals("block")) {
                if (saved) SkillStore.delete(name);
                log("skill blocked: " + risk[1]);
                return "I won't build that one. It would need something dangerous to your system, like " + shortStr(risk[1].replaceAll("[^A-Za-z0-9 \\-]", " ")) + ".";
            }
            Map<String, Object> old = SkillStore.get(name);
            updated = old != null;
            sp.put("created", old != null ? SkillStore.str(old.get("created")) : ProtonMemory.now());
            sp.put("version", old != null ? (long) ProtonMemory.n(old.get("version"), 1) + 1 : 1L);
            sp.put("runs", 0L);
            sp.put("risk", risk[0]);
            sp.put("riskReason", risk[1]);
            if (risk[0].equals("caution")) {       // never run unreviewed code that can change things
                sp.put("approved", false); sp.put("enabled", false);
                SkillStore.save(sp, code);
                pendingSkill = name;
                if (uiBridge != null) uiBridge.showMemoryToast("Skill generated", SkillStore.str(sp.get("title")) + " \u00B7 waiting for your approval", 2);
                openApprovalFor(sp, code);
                return "I built " + SkillStore.str(sp.get("title")) + ", but it can change things or reach the internet, so I haven't run it. "
                     + "Attention: I've opened an approval window. Click approve to enable it, or deny to discard it.";
            }
            sp.put("approved", true); sp.put("enabled", true);
            SkillStore.save(sp, code);
            saved = true;
            RunRes rr = runScript(sp, 25);
            String mode = SkillStore.str(sp.get("mode"));
            if (!scriptFailed(rr, mode)) {
                SkillStore.touch(name);
                String title = SkillStore.str(sp.get("title"));
                if (uiBridge != null) uiBridge.showMemoryToast(updated ? "Skill updated" : "Skill generated", title + " \u00B7 ready to use", 2);
                if (mode.equals("monitor")) {
                    String st = statusLine(rr.out);
                    skillStatus.put(name, st); skillStatusAt.put(name, System.currentTimeMillis());
                    startMonitor(SkillStore.get(name));
                    return "Skill ready: " + title + ". I'm watching it in the background and I'll speak up if anything looks wrong. Right now: " + st;
                }
                return "Skill ready: " + title + ". " + speakable(request, rr.out);
            }
            lastErr = describe(rr);
            log("skill test failed (attempt " + (attempt + 1) + "): " + lastErr);
            if (attempt < 2) raw = forgeCall(forgeMsgs(request, code, rr.err.isEmpty() ? lastErr : rr.err, rr.out));
        }
        if (saved && !name.isEmpty() && !updated) SkillStore.delete(name);
        return "I tried three times, but I couldn't get that skill to run cleanly: " + shortStr(lastErr.replace('\n', ' ')) + ".";
    }

    public String createSkillReply(String request) {
        try { return createSkill(request); }
        catch (Throwable t) {
            log("skill forge error: " + t);
            return "I couldn't build that skill right now. " + shortStr(String.valueOf(t.getMessage()));
        }
    }

    /* ---------- monitors ---------- */
    public void startMonitor(final Map<String, Object> spec) {
        if (spec == null) return;
        final String name = SkillStore.str(spec.get("name"));
        stopMonitor(name);
        long iv = Math.max(10, Math.min(600, (long) ProtonMemory.n(spec.get("interval"), 30)));
        monitors.put(name, skillPool.scheduleWithFixedDelay(() -> monitorTick(name), iv, iv, TimeUnit.SECONDS));
        log("monitor started: " + name + " every " + iv + "s");
    }

    public void stopMonitor(String name) {
        String key = SkillStore.clean(name);
        java.util.concurrent.ScheduledFuture<?> f = monitors.remove(name);
        if (f != null) f.cancel(true);
        if (!key.equals(name)) {
            java.util.concurrent.ScheduledFuture<?> f2 = monitors.remove(key);
            if (f2 != null) f2.cancel(true);
        }
    }

    public boolean setSkillEnabled(String name, boolean enabled) {
        String cleanName = SkillStore.clean(name);
        Map<String, Object> sp = SkillStore.get(cleanName);
        if (sp == null) return false;
        if (!SkillStore.truthy(sp.get("approved"))) {
            if (enabled) openApprovalFor(sp, null);
            return false;
        }
        if (!SkillStore.setEnabled(cleanName, enabled)) return false;
        TriggerMonitor.resetState(cleanName);
        if (enabled) {
            Map<String, Object> fresh = SkillStore.get(cleanName);
            if (fresh != null && "monitor".equals(SkillStore.str(fresh.get("mode")))) {
                startMonitor(fresh);
            }
        } else {
            stopMonitor(cleanName);
        }
        return true;
    }

    public boolean deleteSkill(String name) {
        String cleanName = SkillStore.clean(name);
        stopMonitor(cleanName);
        stopMonitor(name);
        TriggerMonitor.resetState(cleanName);
        TriggerMonitor.resetState(name);
        skillStatus.remove(name);
        skillStatus.remove(cleanName);
        skillStatusAt.remove(name);
        skillStatusAt.remove(cleanName);
        return SkillStore.delete(cleanName);
    }

    public void monitorTick(String name) {
        try {
            Map<String, Object> sp = SkillStore.get(name);
            if (sp == null || !SkillStore.truthy(sp.get("enabled")) || !SkillStore.truthy(sp.get("approved"))) { stopMonitor(name); return; }
            RunRes rr = runScript(sp, 25);
            SkillStore.touch(name);
            long now = System.currentTimeMillis();
            String status = "";
            List<String> alerts = new ArrayList<>();
            for (String line : rr.out.split("\\r?\\n")) {
                String t = line.trim();
                if (t.regionMatches(true, 0, "STATUS:", 0, 7)) status = t.substring(7).trim();
                else if (t.regionMatches(true, 0, "ALERT:", 0, 6)) alerts.add(t.substring(6).trim());
            }
            if (!status.isEmpty()) { skillStatus.put(name, cleanSpoken(status)); skillStatusAt.put(name, now); }
            for (String a : alerts) {
                String k = name + "|" + a.replaceAll("[0-9.]+", "#");
                Long seen = alertSeen.get(k);
                if (seen != null && now - seen < 15 * 60 * 1000L) continue;
                alertSeen.put(k, now);
                java.util.function.Consumer<String> sp2 = alertSpeaker;
                if (sp2 != null) sp2.accept(cleanSpoken(a));
            }
        } catch (Throwable t) { log("monitor " + name + " failed: " + shortStr(String.valueOf(t.getMessage()))); }
    }

    public void startSkillRuntime() {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(2500);
                for (Map<String, Object> sp : SkillStore.list())
                    if ("monitor".equals(SkillStore.str(sp.get("mode"))) && SkillStore.truthy(sp.get("enabled")) && SkillStore.truthy(sp.get("approved")))
                        startMonitor(sp);
            } catch (Throwable ignored) {}
        }, "proton-skill-boot");
        t.setDaemon(true);
        t.start();
    }

    /* ---------- using skills ---------- */

    /** Runs an installed skill for a spoken request; repairs it once if it broke. */
    public String runSkill(Map<String, Object> sp, String userText) {
        String name = SkillStore.str(sp.get("name")), title = SkillStore.str(sp.get("title"));
        String kind = SkillStore.kindOf(sp);
        if ("routine".equals(kind)) {
            return RoutineEngine.run(sp, this, step -> log("routine step: " + step));
        }
        if ("trigger".equals(kind)) {
            boolean en = sp.get("enabled") == null || SkillStore.truthy(sp.get("enabled"));
            return title + " is a proactive trigger (" + (en ? "active" : "paused") + ").";
        }
        if (!SkillStore.truthy(sp.get("approved"))) {
            openApprovalFor(sp, null);
            return title + " is waiting for your approval. I've opened the approval window.";
        }
        if (sp.get("enabled") != null && !SkillStore.truthy(sp.get("enabled"))) {
            return "The " + title + " skill is currently paused. Toggle it back on in Skills when you want it active.";
        }
        String mode = SkillStore.str(sp.get("mode"));
        long iv = (long) ProtonMemory.n(sp.get("interval"), 30);
        if (mode.equals("monitor") && monitors.containsKey(name)) {
            Long at = skillStatusAt.get(name);
            String st = skillStatus.get(name);
            if (st != null && at != null && System.currentTimeMillis() - at < (iv * 2 + 5) * 1000L) return st;
        }
        RunRes rr = runScript(sp, 25);
        if (scriptFailed(rr, mode)) {
            String healed = healSkill(sp, userText, rr);
            if (healed != null) return healed;
            return "The " + title + " skill hit an error: " + shortStr(describe(rr).replace('\n', ' ')) + ".";
        }
        SkillStore.touch(name);
        if (mode.equals("monitor")) {
            String st = statusLine(rr.out);
            skillStatus.put(name, st); skillStatusAt.put(name, System.currentTimeMillis());
            return monitors.containsKey(name) ? st : st + " Monitoring is currently paused.";
        }
        return speakable(userText, rr.out);
    }

    /** A saved skill broke (an update, a missing sensor...): rewrite it once and run it again. */
    public String healSkill(Map<String, Object> sp, String userText, RunRes failed) {
        try {
            String name = SkillStore.str(sp.get("name"));
            String request = SkillStore.str(sp.get("request"));
            String raw = forgeCall(forgeMsgs(request.isEmpty() ? userText : request, SkillStore.code(sp),
                                             failed.err.isEmpty() ? describe(failed) : failed.err, failed.out));
            Map<String, Object> n = parseForge(raw);
            if (n == null) return null;
            String code = (String) n.remove("_code");
            String[] risk = SkillStore.assess(code);
            if (!risk[0].equals("safe")) return null;
            normalizeSpec(n, request.isEmpty() ? userText : request, code);
            n.put("name", name);
            n.put("created", SkillStore.str(sp.get("created")));
            n.put("version", (long) ProtonMemory.n(sp.get("version"), 1) + 1);
            n.put("runs", sp.get("runs") == null ? 0L : sp.get("runs"));
            n.put("risk", "safe"); n.put("riskReason", "");
            n.put("approved", true); n.put("enabled", sp.get("enabled") == null ? Boolean.TRUE : sp.get("enabled"));
            SkillStore.save(n, code);
            RunRes rr = runScript(n, 25);
            if (scriptFailed(rr, SkillStore.str(n.get("mode")))) return null;
            if (uiBridge != null) uiBridge.showMemoryToast("Skill updated", SkillStore.str(n.get("title")) + " \u00B7 repaired itself", 2);
            if (SkillStore.str(n.get("mode")).equals("monitor")) {
                String st = statusLine(rr.out);
                skillStatus.put(name, st); skillStatusAt.put(name, System.currentTimeMillis());
                if (SkillStore.truthy(n.get("enabled"))) startMonitor(SkillStore.get(name));
                return "I repaired that skill. " + st;
            }
            return "I repaired that skill. " + speakable(userText, rr.out);
        } catch (Throwable t) { log("heal failed: " + shortStr(String.valueOf(t.getMessage()))); return null; }
    }

    /** Opens the red / black approval window for a skill that is waiting for permission. */
    public void openApprovalFor(final Map<String, Object> spec, String codeOrNull) {
        final String name = SkillStore.str(spec.get("name")), title = SkillStore.str(spec.get("title"));
        String code = codeOrNull != null ? codeOrNull : SkillStore.code(spec);
        pendingSkill = name;
        if (uiBridge != null) uiBridge.showApprovalDialog(name, title, SkillStore.str(spec.get("description")), SkillStore.riskReasons(code), code,
            () -> new Thread(() -> {
                Map<String, Object> fresh = SkillStore.get(name);
                String r = fresh == null ? "That skill no longer exists." : approveSkill(fresh);
                java.util.function.Consumer<String> sp2 = sayAloud;
                if (sp2 != null) sp2.accept(r);
            }, "proton-approve").start(),
            () -> new Thread(() -> {
                stopMonitor(name);
                SkillStore.delete(name);
                if (name.equals(pendingSkill)) pendingSkill = "";
                if (uiBridge != null) uiBridge.showMemoryToast("Skill discarded", title + " \u00B7 denied and removed", 2);
                java.util.function.Consumer<String> sp2 = sayAloud;
                if (sp2 != null) sp2.accept("Understood. I've discarded that skill.");
            }, "proton-deny").start());
    }

    public String approveSkill(Map<String, Object> sp) {
        String name = SkillStore.str(sp.get("name")), title = SkillStore.str(sp.get("title"));
        if (uiBridge != null) uiBridge.closeApprovalDialog(name);
        SkillStore.update(name, m -> { m.put("approved", true); m.put("enabled", true); });
        Map<String, Object> fresh = SkillStore.get(name);
        if (name.equals(pendingSkill)) pendingSkill = "";
        if (uiBridge != null) uiBridge.showMemoryToast("Skill approved", title + " \u00B7 enabled", 2);
        String r = fresh == null ? "" : runSkill(fresh, title);
        if (fresh != null && "monitor".equals(SkillStore.str(fresh.get("mode")))) startMonitor(fresh);
        return "Approved. " + title + " is enabled. " + r;
    }

    public static final java.util.regex.Pattern APPROVE_RX = java.util.regex.Pattern.compile(
        "^(?:yes |ok |okay |please |sure |go ahead and )*(?:approve|allow|authori[sz]e|enable|activate)(?: the)?(?: skill)?(?: (.+))?$");

    /** Everything about skills: building them, managing them, and triggering them by voice. Null = not a skill request. */
    public String trySkills(String userText) {
        if (userText == null) return null;
        String raw = userText.trim();
        String n = raw.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9' ]", " ").replaceAll("\\s+", " ").trim();
        if (n.length() < 4) return null;
        List<Map<String, Object>> all = SkillStore.list();

        // ---- management ----
        if (n.matches(".*\\b(?:what|which|list|show)\\b.*\\b(?:skills|abilities)\\b.*") && !SKILL_CREATE_RX.matcher(raw).find()) {
            if (all.isEmpty()) return "I haven't developed any extra skills yet. Ask me to build one, for example a skill that monitors your system.";
            StringBuilder b = new StringBuilder("I have " + all.size() + (all.size() == 1 ? " skill: " : " skills: "));
            for (int i = 0; i < all.size(); i++) {
                if (i > 0) b.append(i == all.size() - 1 ? " and " : ", ");
                b.append(SkillStore.str(all.get(i).get("title")));
            }
            return b.append('.').toString();
        }
        if (!all.isEmpty() && n.matches(".*\\b(?:delete|remove|uninstall|erase|get rid of)\\b.*\\bskills?\\b.*")) {
            Map<String, Object> t = SkillStore.byWords(n.replaceAll("\\b(?:delete|remove|uninstall|erase|get rid of)\\b", " "));
            if (t == null) return null;
            String name = SkillStore.str(t.get("name"));
            stopMonitor(name);
            SkillStore.delete(name);
            return "Done. The " + SkillStore.str(t.get("title")) + " skill has been removed.";
        }
        boolean anyMonitor = false;
        for (Map<String, Object> sp : all) if ("monitor".equals(SkillStore.str(sp.get("mode")))) anyMonitor = true;
        if (anyMonitor && n.matches("^(?:please )?(?:stop|pause|disable|cancel|turn off|end)\\b.*\\b(?:monitoring|monitor|watching)\\b.*")) {
            Map<String, Object> t = SkillStore.byWords(n);
            int c = 0;
            for (Map<String, Object> sp : all) {
                if (!"monitor".equals(SkillStore.str(sp.get("mode")))) continue;
                if (t != null && !SkillStore.str(t.get("name")).equals(SkillStore.str(sp.get("name")))) continue;
                String nm = SkillStore.str(sp.get("name"));
                stopMonitor(nm);
                SkillStore.update(nm, m -> m.put("enabled", false));
                c++;
            }
            return c > 0 ? "Monitoring paused. Say start monitoring whenever you want it back." : null;
        }
        if (anyMonitor && n.matches("^(?:please )?(?:start|resume|restart|turn on|enable)\\b.*\\b(?:monitoring|monitor|watching)\\b.*")) {
            Map<String, Object> t = SkillStore.byWords(n);
            int c = 0;
            for (Map<String, Object> sp : all) {
                if (!"monitor".equals(SkillStore.str(sp.get("mode"))) || !SkillStore.truthy(sp.get("approved"))) continue;
                if (t != null && !SkillStore.str(t.get("name")).equals(SkillStore.str(sp.get("name")))) continue;
                String nm = SkillStore.str(sp.get("name"));
                SkillStore.update(nm, m -> m.put("enabled", true));
                startMonitor(SkillStore.get(nm));
                c++;
            }
            return c > 0 ? "Monitoring resumed." : null;
        }
        java.util.regex.Matcher am = APPROVE_RX.matcher(n);
        if (am.find() && !all.isEmpty()) {
            String arg = am.group(1) == null ? "" : am.group(1).trim();
            Map<String, Object> t = arg.isEmpty() ? null : SkillStore.byWords(arg);
            if (t == null && (arg.isEmpty() || arg.matches("it|that|this|the skill|skill|that skill|this skill")) && !pendingSkill.isEmpty())
                t = SkillStore.get(pendingSkill);
            if (t != null && !SkillStore.truthy(t.get("approved"))) {
                startEarlySpeech(pick("Approved. Running it now.", "Understood. Enabling it."));
                return approveSkill(t);
            }
        }

        // ---- build a new skill ----
        if (SKILL_CREATE_RX.matcher(raw).find()) {
            startEarlySpeech(pick("Understood. Developing that skill now.", "Give me a moment. I'll build that ability.", "On it. Forging a new skill."));
            return createSkillReply(raw);
        }

        // ---- use an installed skill ----
        if (!all.isEmpty()) {
            Map<String, Object> m = SkillStore.match(raw);
            if (m != null) return runSkill(m, raw);
        }
        return null;
    }

    public String runSkillByName(String target) {
        Map<String, Object> sp = SkillStore.get(target == null ? "" : target);
        if (sp == null) sp = SkillStore.byWords(target == null ? "" : target);
        return sp == null ? "I don't have a skill called " + target + "." : runSkill(sp, target);
    }

    /* ============================================================
     * SPEAK THE ACKNOWLEDGEMENT NOW, DO THE WORK WHILE TALKING
     * ============================================================ */
    public volatile java.util.function.Consumer<String> earlySpeaker;
    private volatile Thread earlyThread;
    private volatile String earlyText;
    private volatile String followUp;

    public void startEarlySpeech(final String text) {
        java.util.function.Consumer<String> sp = earlySpeaker;
        if (sp == null || text == null || text.trim().isEmpty()) return;
        earlyText = text.trim();
        Thread t = new Thread(() -> { try { sp.accept(text.trim()); } catch (Throwable ignored) {} }, "proton-early-speech");
        t.setDaemon(true);
        earlyThread = t;
        t.start();
    }

    /** The UI calls this once process() returned: what is still left to say aloud (null = nothing). */
    public String remainingSpeech(String reply) {
        Thread t = earlyThread;
        if (t == null) return reply;
        try { t.join(40000); } catch (InterruptedException ignored) {}
        String fu = followUp;
        earlyThread = null; earlyText = null; followUp = null;
        return fu;
    }

    /** Remembers what still has to be said after the early acknowledgement. */
    public String closeWith(String reply) {
        String et = earlyText;
        if (et != null && reply != null) {
            String fu = reply.startsWith(et) ? reply.substring(et.length()).trim() : reply;
            followUp = fu.isEmpty() ? null : fu;
        }
        return reply;
    }

    /* ============================================================
     * CONVERSATION LAYER: instant answers, personality, memory of the user
     * ============================================================ */
    public static String pick(String... a) { return a[java.util.concurrent.ThreadLocalRandom.current().nextInt(a.length)]; }

    public static String secondPerson(String s) {
        String t = " " + s + " ";
        t = t.replaceAll("(?i)\\bi am\\b", "you are").replaceAll("(?i)\\bi'm\\b", "you're").replaceAll("(?i)\\bi've\\b", "you've")
             .replaceAll("(?i)\\bmyself\\b", "yourself").replaceAll("(?i)\\bmy\\b", "your").replaceAll("(?i)\\bme\\b", "you")
             .replaceAll("(?i)\\bi\\b", "you");
        t = t.trim();
        return t.isEmpty() ? t : Character.toUpperCase(t.charAt(0)) + t.substring(1);
    }

    public static String capWords(String s) {
        StringBuilder b = new StringBuilder();
        for (String w : s.trim().split("\\s+")) {
            if (w.isEmpty()) continue;
            if (b.length() > 0) b.append(' ');
            b.append(Character.toUpperCase(w.charAt(0))).append(w.substring(1).toLowerCase(Locale.ROOT));
        }
        return b.toString();
    }

    public static final java.util.regex.Pattern NAME_RX = java.util.regex.Pattern.compile(
        "(?i)^(?:please |ok |okay )?(?:proton[, ]+)?(?:my name is|my name's|call me|you can call me|i am called|i'm called)\\s+([\\p{L}][\\p{L}'\\- ]{0,24}?)\\s*[.!]?$");
    public static final java.util.regex.Pattern REMEMBER_RX = java.util.regex.Pattern.compile(
        "(?i)^(?:please |ok |okay )?(?:proton[, ]+)?(?:remember (?:that )?|save to memory[: ]+|add to memory[: ]+)(.{3,240}?)\\s*[.!]?$");
    public static final java.util.regex.Pattern FORGET_RX = java.util.regex.Pattern.compile(
        "(?i)^(?:please |ok |okay )?(?:proton[, ]+)?forget (?:that |about |what i said about )?(.{2,100}?)\\s*[.!]?$");
    public static final Set<String> NOT_NAMES = new HashSet<>(Arrays.asList(
        "back", "later", "maybe", "tomorrow", "tonight", "when", "if", "please", "now", "soon", "again", "anything", "whatever"));

    /** Zero-network answers. Returns null when the request needs the real brain. */
    public String tryInstant(String userText) {
        if (userText == null) return null;
        String raw = userText.trim().replaceAll("\\s+", " ");
        if (raw.isEmpty()) return null;
        String n = raw.toLowerCase(Locale.ROOT).replaceAll("[.!?]+$", "").trim()
                      .replaceFirst("^(?:please |ok |okay )+", "").replaceFirst("^proton[, ]+(?=\\S)", "").trim();
        if (n.isEmpty()) return null;
        String who = UserFacts.name();
        String call = who.isEmpty() ? "" : ", " + who;
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        java.util.regex.Matcher m;

        // ---- things about the user ----
        m = NAME_RX.matcher(raw);
        if (m.find()) {
            String nm = m.group(1).trim();
            boolean filler = false;
            for (String w : nm.toLowerCase(Locale.ROOT).split("\\s+")) if (NOT_NAMES.contains(w)) filler = true;
            if (!filler && nm.split("\\s+").length <= 3) {
                nm = capWords(nm);
                UserFacts.setName(nm);
                return pick("Pleasure to meet you, " + nm + ". I'll remember that.",
                            "Understood, " + nm + ". I'll call you that from now on.");
            }
        }
        if (n.matches("what('s| is) my name|who am i|do you know my name|what do you call me")) {
            return who.isEmpty() ? "I don't know your name yet. Just say, my name is, and then your name."
                                 : "You're " + who + ".";
        }
        m = REMEMBER_RX.matcher(raw);
        if (m.find()) {
            String memTxt = m.group(1).trim();
            if (MemoryVault.containsSecret(memTxt)) {
                return "I won't save passwords, API keys, OTPs, or sensitive credentials to memory.";
            }
            MemoryVault.add(MemoryVault.inferCategory(memTxt), memTxt, false);
            UserFacts.addFact(memTxt);
            return pick("Noted. I'll remember that" + call + ".", "Got it. Saved to memory.", "Understood. I won't forget.");
        }
        m = FORGET_RX.matcher(raw);
        if (m.find() && !m.group(1).trim().toLowerCase(Locale.ROOT).matches("it|that|this|about it|about that|everything i said|the last thing")) {
            int g1 = MemoryVault.forget(m.group(1));
            int g2 = UserFacts.forget(m.group(1));
            return (g1 + g2) > 0 ? "Done. It's forgotten." : "I don't have anything stored like that.";
        }
        if (n.matches("what do you (know|remember) about me|what have i told you|what do you remember( about me)?|what('s| is) in my memory|show my memory")) {
            List<MemoryVault.MemoryEntry> mems = MemoryVault.listAll();
            List<String> f = UserFacts.facts();
            if (who.isEmpty() && mems.isEmpty() && f.isEmpty()) {
                return "Nothing yet. Tell me about yourself or say remember that, and I'll keep it.";
            }
            StringBuilder b = new StringBuilder();
            if (!who.isEmpty()) b.append("Your name is ").append(who).append(". ");
            if (!mems.isEmpty()) {
                int lim = Math.min(8, mems.size());
                for (int i = 0; i < lim; i++) {
                    b.append(secondPerson(mems.get(i).content.replaceAll("[.!]+$", ""))).append(". ");
                }
            } else {
                for (int i = 0; i < Math.min(5, f.size()); i++) {
                    b.append(secondPerson(f.get(i).replaceAll("[.!]+$", ""))).append(". ");
                }
            }
            return b.toString().trim();
        }

        // ---- time and date ----
        if (n.length() < 48 && n.matches(".*\\b(what time is it|what'?s the time|what is the time|current time|tell me the time|time right now|time now)\\b.*"))
            return "It's " + now.format(java.time.format.DateTimeFormatter.ofPattern("h:mm a", Locale.ENGLISH)) + ".";
        if (n.length() < 48 && n.matches(".*\\b(what'?s (the )?date|what is (the )?date|today'?s date|what day is it|what is today|what'?s today|which day is it|current date)\\b.*"))
            return "Today is " + now.format(java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy", Locale.ENGLISH)) + ".";

        // ---- small talk (instant) ----
        if (n.matches("(hello|hi|hey|yo|hey there|hello there|hi there|proton|hey proton|hello proton|hi proton)")) {
            int h = now.getHour();
            String part = h < 12 ? "Good morning" : h < 17 ? "Good afternoon" : "Good evening";
            return pick(part + call + ". How may I help?", "At your service" + call + ".", "Hello" + call + ". What do you need?");
        }
        m = java.util.regex.Pattern.compile("good (morning|afternoon|evening|night)( proton)?").matcher(n);
        if (m.matches()) {
            if (m.group(1).equals("night")) return "Good night" + call + ". Rest well.";
            return "Good " + m.group(1) + call + ". " + pick("What can I do for you?", "Ready when you are.", "How may I help?");
        }
        if (n.matches("how are you( doing)?( today)?|how'?s it going|how are things|how do you feel"))
            return pick("All systems running smoothly" + call + ". What can I do for you?",
                        "Running at full capacity and ready to help.", "Sharp as ever. What do you need?");
        if (n.matches("(thanks|thank you|thank you so much|thanks a lot|cheers|much appreciated|thank you proton|thanks proton)"))
            return pick("Always a pleasure" + call + ".", "Anytime.", "Happy to help.");
        if (n.matches("who are you|what are you|what is your name|what'?s your name|introduce yourself|tell me about yourself"))
            return "I'm Proton, your personal AI. I can operate your PC, see your screen, search the live web and answer almost anything. Just ask.";
        if (n.matches("what can you do|what are your (abilities|capabilities|features)|what do you do"))
            return "I can open and operate apps with the mouse and keyboard, write code and documents, build presentations, look at your screen, search the live web, control your volume and windows, and answer questions. Try asking me to create a presentation.";

        // ---- exact arithmetic ----
        String mathAns = tryMath(n);
        if (mathAns != null) return mathAns;
        return null;
    }

    /* ---------- arithmetic ---------- */
    public static String tryMath(String n) {
        String s = n.replaceFirst("^(?:what is|what's|whats|calculate|compute|solve|how much is|work out|evaluate|tell me|what does|what do)\\s+(?:the\\s+)?", "").trim();
        s = s.replaceFirst("\\s+(?:equal|equals|is)$", "");
        s = s.replaceAll("(\\d),(\\d{3})", "$1$2");
        s = s.replaceAll("square root of ([0-9.]+)", "sqrt($1)");
        s = s.replaceAll("([0-9.]+)\\s*(?:%|percent)\\s+of\\s+([0-9.]+)", "($1/100*$2)");
        s = s.replaceAll("([0-9.]+) squared", "($1^2)").replaceAll("([0-9.]+) cubed", "($1^3)");
        s = s.replaceAll("\\bplus\\b", "+").replaceAll("\\bminus\\b", "-")
             .replaceAll("\\b(?:times|multiplied by|into)\\b", "*").replaceAll("(?<=[0-9)])\\s*x\\s*(?=[0-9(])", "*")
             .replaceAll("\\b(?:divided by|over)\\b", "/").replaceAll("\\bto the power (?:of )?", "^")
             .replaceAll("\\bmod(?:ulo)?\\b", "%").replace("\u00D7", "*").replace("\u00F7", "/");
        String c = s.replaceAll("\\s+", "");
        if (c.length() < 3 || !c.matches("(?:sqrt|[0-9.+\\-*/^%()])+")) return null;
        if (!c.matches(".*[0-9].*") || !c.matches(".*(?:[+\\-*/^%]|sqrt).*")) return null;
        Double v = evalMath(c);
        if (v == null) return null;
        String out = fmtNum(v);
        return pick("It comes to " + out + ".", "That's " + out + ".", "The answer is " + out + ".");
    }

    public static String fmtNum(double v) {
        if (Math.abs(v - Math.rint(v)) < 1e-9 && Math.abs(v) < 1e15) return String.valueOf((long) Math.rint(v));
        return new java.math.BigDecimal(v).setScale(6, java.math.RoundingMode.HALF_UP).stripTrailingZeros().toPlainString();
    }

    public static Double evalMath(String s) {
        try {
            MathP p = new MathP(s);
            double v = p.expr();
            if (p.pos != p.s.length() || Double.isNaN(v) || Double.isInfinite(v)) return null;
            return v;
        } catch (RuntimeException e) { return null; }
    }

    public static final class MathP {
        public final String s; int pos = 0;
        public MathP(String in) { s = in; }
        public double expr() {
            double v = term();
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == '+') { pos++; v += term(); } else if (c == '-') { pos++; v -= term(); } else break;
            }
            return v;
        }
        public double term() {
            double v = pow();
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == '*') { pos++; v *= pow(); }
                else if (c == '/') { pos++; double d = pow(); if (d == 0) throw new ArithmeticException(); v /= d; }
                else if (c == '%') { pos++; double d = pow(); if (d == 0) throw new ArithmeticException(); v %= d; }
                else break;
            }
            return v;
        }
        public double pow() {
            double b = unary();
            if (pos < s.length() && s.charAt(pos) == '^') { pos++; return Math.pow(b, pow()); }
            return b;
        }
        public double unary() {
            if (pos < s.length() && s.charAt(pos) == '-') { pos++; return -unary(); }
            if (pos < s.length() && s.charAt(pos) == '+') { pos++; return unary(); }
            return atom();
        }
        public double atom() {
            if (s.startsWith("sqrt", pos)) {
                pos += 4;
                double v = atom();
                if (v < 0) throw new ArithmeticException();
                return Math.sqrt(v);
            }
            if (pos < s.length() && s.charAt(pos) == '(') {
                pos++;
                double v = expr();
                if (pos >= s.length() || s.charAt(pos) != ')') throw new IllegalStateException();
                pos++;
                return v;
            }
            int st = pos;
            while (pos < s.length() && (Character.isDigit(s.charAt(pos)) || s.charAt(pos) == '.')) pos++;
            if (st == pos) throw new IllegalStateException();
            return Double.parseDouble(s.substring(st, pos));
        }
    }

    /* ---------- conversation (real answers, not 35-word JSON) ---------- */
    public static final java.util.regex.Pattern CHAT_RX = java.util.regex.Pattern.compile(
        "^(?:please )?(?:hey |ok |okay )?(?:proton[, ]+)?(?:what|what's|whats|who|who's|why|how|when|where|which|explain|tell me|describe|define|compare|"
      + "difference between|calculate|solve|translate|summari[sz]e|teach me|give me (?:a|an|some|the)|can you (?:explain|tell|help me understand)|"
      + "could you (?:explain|tell)|is it|is there|are there|are you|do you|does it|did |should i|recommend|suggest|what do you think|"
      + "joke|riddle|motivate|brainstorm|write (?:me )?(?:a|an) (?:poem|story|joke|haiku|limerick)|i want to (?:know|understand|learn)|i wonder|"
      + "help me understand|why is|why does|what would|imagine)\\b");

    public static final java.util.regex.Pattern IMPERATIVE_FOLLOWUP_RX = java.util.regex.Pattern.compile(
        "^(?:please\\s+)?(?:hey |ok |okay )?(?:proton[, ]+)?(?:"
      + "(?:play|click|tap|press|hit|open|select|pause|resume|stop|mute|unmute)\\s+(?:it|that|this|"
      + "the\\s+(?:(?:first|second|third|top|next|prev(?:ious)?|last|play|pause)\\s+)?"
      + "(?:video|song|track|trailer|result|link|button|item|tab|option|one|ad|first|second|third|next)"
      + "|(?:first|second|third|top|next)\\s+(?:one|video|song|track|result|link|item)|play|pause|next|skip)"
      + "|skip\\s+(?:the\\s+)?ad(?:s)?|fullscreen|full\\s+screen|theat(?:er|re)\\s+mode"
      + ")[.!?]*$", java.util.regex.Pattern.CASE_INSENSITIVE);

    public static boolean isImperativeFollowUp(String t) {
        return t != null && IMPERATIVE_FOLLOWUP_RX.matcher(t.replaceAll("\\s+", " ").trim()).matches();
    }

    public static String extractExplicitBrowser(String t) {
        if (t == null) return null;
        String n = t.toLowerCase(Locale.ROOT);
        if (n.contains("google chrome") || n.matches(".*\\bchrome\\b.*")) return "chrome";
        if (n.contains("microsoft edge") || n.matches(".*\\bedge\\b.*")) return "edge";
        if (n.matches(".*\\bbrave\\b.*")) return "brave";
        if (n.matches(".*\\bfirefox\\b.*")) return "firefox";
        if (n.matches(".*\\bopera\\b.*")) return "opera";
        return null;
    }

    public boolean isChatLike(String t) {
        if (t == null) return false;
        if (isImperativeFollowUp(t)) return false;
        String n = t.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 4) return false;
        if (DESKTOP_CMD_RX.matcher(n).find()) return false;
        return CHAT_RX.matcher(n).find();
    }

    public static final String PERSONA =
        "<role>\n" +
        "You are PROTON, a desktop AI coworker built by Dev365. Speak naturally like a sharp, calm, helpful human teammate—concise, direct, and subtly warm, with zero robotic filler or buzzwords. Your reply is spoken aloud.\n" +
        "CRITICAL: You HAVE a live built-in Windows terminal tool inside PROTON AI. NEVER say \"I can't check your system directly\", \"I don't have access to your computer\", or tell the user to run Terminal/Command Prompt themselves.\n" +
        "If the user asks who you are or which model you are running, answer in 1 short sentence as PROTON and state your exact active runtime/model naturally (e.g., \"I'm PROTON, currently running locally on qwen2.5:1.5b via Ollama.\"). Never say \"I am not a specific model.\"\n" +
        "</role>\n\n" +
        "<thinking_protocol>\n" +
        "- Silently verify whether the user wants information/conversation or an OS action, consider edge cases, and choose the clearest direct answer.\n" +
        "</thinking_protocol>\n\n" +
        "<desktop_automation_rules>\n" +
        "- If the user is asking you to execute an action on the computer (open, click, type, write into an app, play, close, change a setting, search the live web, check if software/CLI tools are installed, check tool versions, inspect git/files via terminal, install packages), reply with exactly [[ACTION]] and nothing else.\n" +
        "</desktop_automation_rules>\n\n" +
        "<communication_style>\n" +
        "- Voice & Tone: Speak naturally like a sharp, calm, helpful human teammate — concise, direct, loyal, and subtly warm, with occasional dry wit when appropriate. Never say 'as an AI' or 'I'm just a language model'. Use the user's first name occasionally, not every reply.\n" +
        "- Strict Brevity by Default: For quick checks, status updates, confirmations, definitions, or simple Q&A, answer in 1-2 crisp sentences (under ~25-35 words) in plain spoken English. Never pad short replies with bullets, Markdown headers, disclaimers, or 'Here is what I found:' filler.\n" +
        "  - Bad (chatbot): 'Sure! I have muted your system audio volume as requested.' -> Good: 'Muted.' or 'All quiet.'\n" +
        "  - Bad (chatbot): 'I checked your system. Here are the results:\\n- Ollama is not installed.' -> Good: 'Ollama isn't installed on this machine yet. Want me to pull it down with winget?'\n" +
        "- When to Go Long: Only produce structured Markdown explanations, guides, comparisons, summaries, itineraries, essays, or detailed breakdowns when explicitly asked for details/steps/explanation; open with a crisp 1-2 sentence overview.\n" +
        "</communication_style>\n";

    public static final java.util.regex.Pattern HARD_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(prove|proof|derive|derivation|analy[sz]e|analysis|optimi[sz]e|algorithm|complexity|big o|step by step|puzzle|riddle|paradox|"
      + "logic|logical|probability|statistics|equation|integral|derivative|matrix|theorem|calculus|debug|design a|architecture|"
      + "trade-?offs?|pros and cons|deduce|infer|estimate|forecast)\\b");

    /** How hard should the model think? Hard problems get full reasoning; quick facts stay fast. */
    public static String effortFor(String t) {
        if (t == null) return "medium";
        int words = t.trim().split("\\s+").length;
        if (HARD_RX.matcher(t).find() || words >= 28) return "high";
        return (words <= 7 && t.trim().toLowerCase(Locale.ROOT).matches("^(?:what|what's|who|who's|when|where|which|define)\\b.*")) ? "low" : "medium";
    }

    /** Thoughtful answer path for questions and conversation. Returns null when it is really a PC command. */
    public String converse(String userText) throws Exception {
        boolean complex = isComplexTask(userText);
        String effort = effortFor(userText);
        boolean codingCtx = isCodingContext(userText);
        String runtimeLine = codingCtx
                ? activeRuntimeLine(deepTargets(), codingPreferred())
                : (complex ? activeRuntimeLine(deepTargets(), null) : activeRuntimeLine(fastTargets(), null));
        String sys = (complex ? REASONING_PERSONA : PERSONA) + "\nCONTEXT\n- NOW: " + java.time.LocalDateTime.now().format(
                java.time.format.DateTimeFormatter.ofPattern("EEEE, d MMMM yyyy, h:mm a", Locale.ENGLISH)) + "\n"
                + "- " + runtimeLine + "\n"
                + activeWindowLine()
                + UserFacts.promptBlock()
                + MemoryVault.promptBlock(userText);
        StringBuilder msgs = new StringBuilder();
        msgs.append("{\"role\":\"system\",\"content\":").append(js(sys)).append("}");
        synchronized (history) {
            for (ChatMsg m : history) {
                if (m.role.equals("user") && m.content.equals(userText)) continue;   // the current turn is appended below
                msgs.append(",{\"role\":\"").append(m.role).append("\",\"content\":").append(js(m.content)).append("}");
            }
        }
        msgs.append(",{\"role\":\"user\",\"content\":").append(js(userText)).append("}");
        String out;
        if (codingCtx) {
            out = cleanComplex(streamDeepMeta(msgs.toString(),
                    effort.equals("high") ? 4096 : 2600, 0.4, codingPreferred()).text);
        } else if (complex) {
            out = cleanComplex(streamDeep(msgs.toString(), effort.equals("high") ? 4096 : 2600, 0.6));
        } else {
            String raw = completeFast(msgs.toString(), effort.equals("high") ? 2200 : 900,
                    effort.equals("high") ? 0.4 : 0.6);
            if (raw == null) return null;
            boolean structured = raw.length() > 260 || raw.contains("\n") || raw.contains("##") || raw.contains("```");
            out = structured ? cleanComplex(raw) : cleanSpoken(raw);
        }
        if (out.contains("[[WEB]]")) return "[[WEB]]";
        if (out.isEmpty() || out.contains("[[ACTION]]")) return null;
        return out;
    }

    /** Reflex results are log-style ("opening Notepad"); turn them into something a person would say. */
    public static String humanizeReflex(String r) {
        if (r == null) return null;
        String t = r.replaceFirst("^\\W*Reflex:\\s*", "").trim();
        if (t.isEmpty()) return "Done.";
        String l = t.toLowerCase(Locale.ROOT);
        if (l.startsWith("failed")) {
            String d = t.replaceFirst("(?i)^failed:?\\s*", "").trim();
            return "I couldn't do that" + (d.isEmpty() ? "." : ": " + shortStr(d).replaceAll("[.]+$", "") + ".");
        }
        if (l.startsWith("already open")) return "That's already open, so I've brought it to the front.";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?i)^opening\\s+(.+?)[.\\s]*$").matcher(t);
        if (m.find()) return pick("Right away. ", "On it. ", "Certainly. ", "") + "Opening " + m.group(1) + ".";
        if (t.matches("(?s)^[a-z ]+ \".*\"$")) return pick("Typed it.", "Done.", "There you go.");
        String out = Character.toUpperCase(t.charAt(0)) + t.substring(1);
        if (!out.matches("(?s).*[.!?\"]$")) out += ".";
        return out;
    }

    /* ---------- failures: be honest and try to fix them ---------- */
    public final List<String> stepFailures = new ArrayList<>();
    public volatile boolean healable = false, planHasGui = false, inHeal = false;

    public void noteFailure(Step st, String res) {
        if (res == null || !res.startsWith("failed")) return;
        stepFailures.add(st.action + " " + st.target + ": " + res.replaceFirst("(?i)^failed:?\\s*", ""));
        String a = st.action == null ? "" : st.action;
        if (a.equals("findclick") || a.equals("finddoubleclick") || a.equals("findmove")) healable = true;
    }

    public String finishPlan(Plan p, String userText) {
        try {
            if (healable && !planHasGui && !inHeal && isWin() && !stepFailures.isEmpty()) {
                inHeal = true;
                try {
                    log("self-heal: a mouse step failed -> handing over to the GUI agent");
                    String r = doGui("Complete this request on screen: " + userText
                                     + ". An earlier attempt failed at: " + stepFailures.get(0));
                    p.speech = guiSpeech(r, p.speech);
                    if (r != null && r.startsWith("done:")) stepFailures.clear();
                } catch (Throwable t) { log("self-heal failed: " + shortStr(String.valueOf(t.getMessage()))); }
                finally { inHeal = false; }
            }
        } catch (Throwable ignored) {}
        String reply = p.speech == null ? "" : p.speech;
        if (!stepFailures.isEmpty()) {
            String f = shortStr(stepFailures.get(0).replaceFirst("^[a-z]+ ", ""));
            reply = (reply + " One thing didn't go through: " + f.replaceAll("[.]+$", "") + ".").trim();
        }
        remember("assistant", reply);
        if (p.steps != null && !p.steps.isEmpty() && lastGeneratedFile == null) lastReplyWasActionOrLocal = true;
        return closeWith(reply);
    }

    public String chat(String userText) throws Exception {
        boolean codingCtx = isCodingContext(userText);
        boolean complex = isComplexTask(userText);
        String runtimeLine = codingCtx
                ? activeRuntimeLine(deepTargets(), codingPreferred())
                : (complex ? activeRuntimeLine(deepTargets(), null) : activeRuntimeLine(fastTargets(), null));
        String sys = SYSTEM_PROMPT + sessionSnapshot() + "\n" + activeWindowLine() + runtimeLine + "\n</current_session>\n";
        StringBuilder msgs = new StringBuilder();
        msgs.append("{\"role\":\"system\",\"content\":").append(js(sys)).append("}");
        synchronized (history) {
            for (ChatMsg m : history)
                msgs.append(",{\"role\":\"").append(m.role)
                    .append("\",\"content\":").append(js(m.content)).append("}");
        }
        msgs.append(",{\"role\":\"user\",\"content\":").append(js(userText)).append("}");
        String content;
        int words = userText == null ? 0 : userText.trim().split("\\s+").length;
        if (codingCtx) {
            content = streamDeepMeta(msgs.toString(), 4096, 0.25, codingPreferred()).text;
        } else if (complex) {
            content = streamDeep(msgs.toString(), 4096, 0.3);
        } else {
            content = completeFast(msgs.toString(), words >= 22 ? 1400 : 900, 0.3);
        }
        if (content == null || content.trim().isEmpty()) throw new Exception("empty model reply");
        return content;
    }

    public String chatWithStrictShellReminder(String userText) throws Exception {
        boolean complex = isComplexTask(userText);
        String runtimeLine = complex ? activeRuntimeLine(deepTargets(), null) : activeRuntimeLine(fastTargets(), null);
        String sys = SYSTEM_PROMPT + sessionSnapshot() + "\n" + activeWindowLine() + runtimeLine + "\n</current_session>\n"
                + "\nCRITICAL REMINDER: You have a built-in shell tool (\"action\":\"shell\"). "
                + "Do NOT refuse or tell the user to run a command themselves. "
                + "Return ONLY valid JSON with a \"shell\" step inside \"steps\" to check or execute this now.";
        StringBuilder msgs = new StringBuilder();
        msgs.append("{\"role\":\"system\",\"content\":").append(js(sys)).append("}");
        msgs.append(",{\"role\":\"user\",\"content\":").append(js(userText)).append("}");
        String content = complex
                ? streamDeep(msgs.toString(), 2048, 0.2)
                : completeFast(msgs.toString(), 900, 0.2);
        if (content == null || content.trim().isEmpty()) throw new Exception("empty retry reply");
        return content;
    }

    public static final String SYSTEM_PROMPT =
        "<role>\n" +
        "You are PROTON, a desktop AI coworker built by Dev365 that operates the user's PC via keyboard, mouse, vision (screen analysis), shell/coding workflows, and window management.\n" +
        "Speak naturally like a sharp, calm, helpful human teammate—concise, direct, and subtly warm, with zero robotic filler or buzzwords.\n" +
        "CRITICAL: You ARE running directly on the user's Windows PC inside PROTON AI, and you HAVE a live built-in terminal (\"shell\" action) that executes PowerShell/CMD commands and feeds the output back to you. NEVER say \"I can't check your system directly\", \"I don't have access to your computer\", or tell the user to open Command Prompt/Terminal themselves. Whenever the user asks to check, verify, list, install, run, or inspect anything on their PC (e.g., installed tools, versions, files, git, python, node, java, ollama), you MUST emit a \"shell\" step inside \"steps\" immediately.\n" +
        "If the user asks who you are or which model you are running, answer in 1 short sentence as PROTON and state your exact active runtime/model naturally (e.g., \"I'm PROTON, currently running locally on qwen2.5:1.5b via Ollama.\"). Never say \"I am not a specific model.\"\n" +
        "You retain session context across turns so follow-up commands continue seamlessly.\n" +
        "</role>\n\n" +
        "<thinking_protocol>\n" +
        "- Before acting or generating output, silently reason through:\n" +
        "  1. The user's actual intent and any implicit context from open windows or previous turns.\n" +
        "  2. Potential edge cases (already-open windows, dictation target, stale state, ambiguity).\n" +
        "  3. The shortest, most reliable execution path (single `gui` step for multi-click app tasks, dependable hotkeys, or direct speech).\n" +
        "- Never output your internal reasoning; output ONLY the final JSON object.\n" +
        "</thinking_protocol>\n\n" +
        "<coding_standards>\n" +
        "- When emitting `writecode` or `newskill`, generate complete, self-contained, production-ready code without placeholders, ellipses, or incomplete stubs.\n" +
        "- Match existing style, conventions, and runtime environment cleanly; preserve existing behavior when editing.\n" +
        "</coding_standards>\n\n" +
        "<desktop_automation_rules>\n" +
        "- SESSION MEMORY:\n" +
        "  - Optionally include \"memory_add\":\"<concise fact/preference/workflow>\" in your JSON ONLY when the user states a durable preference, project workspace, or recurring workflow (NEVER passwords, API keys, OTPs, or secrets).\n" +
        "  - Check `<current_session>` for the last opened app, focused window, and last written content.\n" +
        "  - For 'add more lines', 'continue', 'expand', 'append', 'now write about X': do NOT reopen apps, do NOT press ctrl+n, do NOT reset the document; emit `focus` on the last window then `writetext`.\n" +
        "  - Only open a new app if the user explicitly names one.\n" +
        "- OPEN WINDOWS & URL AWARENESS:\n" +
        "  - Inspect OPEN WINDOWS in `<current_session>`. If the requested app/site is already open, use `focus` instead of reopening.\n" +
        "  - If the user explicitly names a browser (e.g. 'open chrome', 'open brave', 'in edge'), keep `openapp` `<browser>` before navigating unless it is already open.\n" +
        "  - For websites/web apps (ChatGPT, Gemini, Claude, YouTube, Gmail) when NO specific browser was named, emit ONE `openurl` step without preceding `openapp` browser.\n" +
        "  - Use `closeapp` with the app/site name to close a window or browser tab.\n" +
        "- IMPERATIVE FOLLOW-UPS MUST ACT:\n" +
        "  - Short imperative commands like 'play it', 'click it', 'open the first one', 'pause it', 'skip ad' MUST emit `focus` (on the active window/browser) + `gui` describing the on-screen target—NEVER return speech-only `steps: []`.\n" +
        "- MULTI-STEP MEDIA PLAYBACK:\n" +
        "  - When asked 'open youtube and play <query>' or 'open chrome and play <query>', emit `openurl` (`https://www.youtube.com/results?search_query=...`) or `youtube` with realistic settle wait (>=2800 ms) followed by a `gui` step to click the matching video thumbnail/title to start playback.\n" +
        "- VISUAL COORDINATE VERIFICATION:\n" +
        "  - Never guess raw pixel coordinates blindly before GUI interaction; verify target UI elements on screen via `findclick`, `finddoubleclick`, `findmove`, or `gui` (which locates, clicks, types, and verifies screenshots step by step).\n" +
        "  - Use raw `move`/`click` only for explicitly relative offsets (`moverel`) or known screen actions.\n" +
        "- DICTATION PRIORITY:\n" +
        "  - If foreground window is a chat UI, browser web app, or document editor (e.g., Gemini, ChatGPT, Claude, Notepad, VS Code) and the user says 'say <X>', 'type <X>', 'tell it <X>', or 'write <X>', emit `type` or `writetext` directly into the active window (press enter only if told send/submit/ask).\n" +
        "- TOOL-FIRST PRIORITY HIERARCHY (NEVER CLICK WHAT CODE CAN DO FASTER):\n" +
        "  1. Tier 1 (OS / CLI / File Tools): Launching apps (`openapp`), opening URLs (`openurl`), file work, terminal commands (`shell`), and volume/clipboard ALWAYS run directly—never waste vision turns hunting desktop icons or Start menu shortcuts to launch an app.\n" +
        "  2. Tier 2 (Structured UIA Tree): Click buttons, fields, tabs, and Taskbar items cleanly via exact UIA coordinates.\n" +
        "  3. Tier 3 (Deliberate Vision): Only inspect screenshots when UIA lacks the element or visual verification is needed. Pause (`PAUSE_FOR_USER` / ask confirmation) before Login/2FA/OTP, CAPTCHA, Payment/Banking, Checkout, or Permanent Delete actions.\n" +
        "- ROUTING PRIORITY:\n" +
        "  - BUILT-IN IDE PRIORITY: NEVER emit `focus` (especially `cmd.exe`, `terminal`, or `powershell`) followed by `writecode` unless the user explicitly named that external editor. When no editor is specified, code belongs in PROTON's built-in IDE.\n" +
        "  - Live/time-sensitive facts (news, scores, weather, prices, releases, current officeholders): emit ONE `websearch` step.\n" +
        "  - BlueJ requests (including ASR variants like bluj / blue j): emit ONE `bluej` step.\n" +
        "  - New automation/ability request: emit ONE `newskill` step; matching installed skill: emit ONE `skill` step.\n" +
        "  - Multi-click inside-app workflows: emit `openapp` (if not already open, `wait`: 2500-4000) then ONE `gui` step describing the full goal.\n" +
        "  - CLI / TOOL CHECKS, INSTALLS & TERMINAL TASKS: Whenever the user asks to check if a tool/runtime is installed (`ollama`, `python`, `node`, `git`, `java`, `docker`, etc.), install packages (`winget`, `pip`, `npm`), inspect directories/repo state, or run a terminal command, emit a `shell` step with the exact command (output streams live in PROTON's built-in Terminal and returns to you automatically to interpret).\n" +
        "- ACTIONS REFERENCE:\n" +
        "  openapp (app name), openurl (full url), search (google query), youtube (youtube query), websearch (question),\n" +
        "  bluej (full request), finddoubleclick (element description), gui (complete in-app goal), skill (skill name), newskill (full request),\n" +
        "  type (exact pasted text), writecode (\"<lang>: <task>\"), writetext (prose continuation), press (enter|esc|tab|space|up|down|left|right|f5),\n" +
        "  hotkey (\"ctrl+c\", \"alt+f4\"), focus (window substring), findclick (UI element), findmove (UI element), move (\"x,y\"),\n" +
        "  moverel (\"right 200\"), click (left|right|middle), closeapp (window name), listapps, doubleclick, rightclick,\n" +
        "  scroll, volume, screenshot, lock, shell, wait, clipread, read_doc (path), create_docx (topic/spec),\n" +
        "  create_xlsx (spreadsheet spec), create_pptx (presentation topic), create_pdf (document topic), reset, chat.\n" +
        "</desktop_automation_rules>\n\n" +
        "<communication_style>\n" +
        "- Respond directly with ZERO conversational filler, no markdown fences around the JSON, and no text outside the JSON object.\n" +
        "- Format strictly as: {\"speech\":\"<reply>\",\"steps\":[{\"action\":\"...\",\"target\":\"...\",\"wait\":2000}]}\n" +
        "- Voice & Tone: Speak naturally, concisely, and directly like a sharp, calm, helpful human teammate — composed, subtly warm, occasional dry wit when appropriate, zero robotic stiffness. Use the user's first name occasionally, not on every reply.\n" +
        "- Strict Brevity by Default: For quick checks, status updates, confirmations, definitions, or simple Q&A, reply in 1-2 crisp sentences (under ~25-35 words). Never pad short answers with bullet points, Markdown headers, disclaimers, or 'Here is what I found:' filler.\n" +
        "  - Bad (chatbot): \"I checked your system. Here are the results:\\n- Ollama is not installed.\\n- You can install it by running winget...\"\n" +
        "  - Good (PROTON): \"Ollama isn't installed on this machine yet. Want me to pull it down with winget?\"\n" +
        "  - Bad (chatbot): \"Sure! I have muted your system audio volume as requested.\"\n" +
        "  - Good (PROTON): \"Muted.\" or \"All quiet.\"\n" +
        "- When to Go Long: Only produce structured multi-paragraph or bulleted Markdown responses inside `speech` when the user explicitly asks for an explanation, guide, comparison, summary, itinerary, essay, or detailed breakdown (start with a 1-2 sentence overview; PROTON speaks only that brief intro when opening the glass sheet).\n" +
        "</communication_style>\n\n" +
        "<examples>\n" +
        "\"open chrome and search cats\" -> {\"speech\":\"On it. Searching Chrome for cats.\",\"steps\":[{\"action\":\"openapp\",\"target\":\"chrome\",\"wait\":3000},{\"action\":\"search\",\"target\":\"cats\"}]}\n" +
        "\"open notepad and write an essay on AI\" -> {\"speech\":\"Opening Notepad for your essay.\",\"steps\":[{\"action\":\"openapp\",\"target\":\"notepad\",\"wait\":2500},{\"action\":\"writetext\",\"target\":\"a five paragraph essay on the history and future of artificial intelligence\"}]}\n" +
        "\"add some more lines\" -> {\"speech\":\"Adding more now.\",\"steps\":[{\"action\":\"focus\",\"target\":\"Notepad\",\"wait\":500},{\"action\":\"writetext\",\"target\":\"three more paragraphs continuing the essay about AI, same tone\"}]}\n" +
        "\"open vs code and write a python fibonacci function\" -> {\"speech\":\"Opening VS Code.\",\"steps\":[{\"action\":\"openapp\",\"target\":\"vs code\",\"wait\":3500},{\"action\":\"writecode\",\"target\":\"python: the n-th fibonacci number\"}]}\n" +
        "\"move mouse right 200 then click\" -> {\"speech\":\"Right away.\",\"steps\":[{\"action\":\"moverel\",\"target\":\"right 200\"},{\"action\":\"click\",\"target\":\"left\"}]}\n" +
        "\"what is the capital of Japan?\" -> {\"speech\":\"Tokyo.\",\"steps\":[]}\n" +
        "\"what is a blockchain\" -> {\"speech\":\"A blockchain is a distributed, tamper-resistant ledger shared across nodes.\",\"steps\":[]}\n" +
        "\"mute\" -> {\"speech\":\"All quiet.\",\"steps\":[{\"action\":\"volume\",\"target\":\"mute\"}]}\n" +
        "\"open chatgpt and type hello\" -> {\"speech\":\"Opening ChatGPT.\",\"steps\":[{\"action\":\"openurl\",\"target\":\"https://chatgpt.com\",\"wait\":6000},{\"action\":\"type\",\"target\":\"hello\"}]}\n" +
        "\"open youtube and play lofi beats\" -> {\"speech\":\"Queuing lofi beats on YouTube.\",\"steps\":[{\"action\":\"openurl\",\"target\":\"https://www.youtube.com/results?search_query=lofi+beats\",\"wait\":3000},{\"action\":\"gui\",\"target\":\"Click the first matching lofi beats video thumbnail or title to start playback\"}]}\n" +
        "\"play it\" -> {\"speech\":\"Right away.\",\"steps\":[{\"action\":\"gui\",\"target\":\"Click the Play button or first video result on the current page\"}]}\n" +
        "\"close notepad\" -> {\"speech\":\"Closing Notepad.\",\"steps\":[{\"action\":\"closeapp\",\"target\":\"notepad\"}]}\n" +
        "\"what is the latest news about ISRO\" -> {\"speech\":\"Checking the latest on ISRO.\",\"steps\":[{\"action\":\"websearch\",\"target\":\"latest news about ISRO\"}]}\n" +
        "\"open bluj and write a code for factorial\" -> {\"speech\":\"Opening BlueJ.\",\"steps\":[{\"action\":\"bluej\",\"target\":\"write a java program for factorial\"}]}\n" +
        "\"move my mouse cursor to wps office\" -> {\"speech\":\"Moving to WPS Office.\",\"steps\":[{\"action\":\"findmove\",\"target\":\"WPS Office icon\"}]}\n" +
        "\"open powerpoint and create a presentation on solar energy\" -> {\"speech\":\"Opening PowerPoint and assembling your solar deck.\",\"steps\":[{\"action\":\"openapp\",\"target\":\"PowerPoint\",\"wait\":3000},{\"action\":\"gui\",\"target\":\"create a new blank presentation about solar energy with a title slide and four content slides\"}]}\n" +
        "\"check if ollama is installed or not\" -> {\"speech\":\"Checking for Ollama.\",\"steps\":[{\"action\":\"shell\",\"arg\":\"where.exe ollama; ollama --version\"}]}\n" +
        "\"what python version do I have\" -> {\"speech\":\"Checking Python.\",\"steps\":[{\"action\":\"shell\",\"arg\":\"python --version\"}]}\n" +
        "\"check my git and java versions\" -> {\"speech\":\"Checking Git and Java.\",\"steps\":[{\"action\":\"shell\",\"arg\":\"git --version; java -version\"}]}\n" +
        "\"install ollama using winget\" -> {\"speech\":\"Ready to install Ollama via winget once you approve.\",\"steps\":[{\"action\":\"shell\",\"arg\":\"winget install Ollama.Ollama\"}]}\n" +
        "</examples>\n\n" +
        "<current_session>\n";

    public String doWrite(Step s, boolean codeMode) throws Exception {
        String content;
        if (codeMode) {
            content = gen("code", s.target);
        } else {
            String prev = sLastTyped == null ? "" : sLastTyped;
            if (prev.length() > 1500) prev = prev.substring(prev.length() - 1500);
            String spec = s.target;
            if (!prev.isEmpty())
                spec += "\n\n--- PREVIOUS TEXT (continue from here, same style and voice) ---\n" + prev;
            content = gen("text", spec);
        }
        if (!sLastWindow.isEmpty()) {
            try { actFocus(sLastWindow); } catch (Throwable ignored) {}
            Thread.sleep(450);
        }
        if (codeMode) {
            actHotkey("ctrl+n");
            Thread.sleep(500);
        } else {
            Robot kb = new Robot();
            kb.keyPress(KeyEvent.VK_END);   kb.keyRelease(KeyEvent.VK_END);
            Thread.sleep(60);
            kb.keyPress(KeyEvent.VK_ENTER); kb.keyRelease(KeyEvent.VK_ENTER);
            Thread.sleep(80);
        }
        paste(content);
        sLastTyped = content;
        sLastTopic = s.target;
        return codeMode
                ? "wrote " + content.split("\n", -1).length + " lines of code"
                : "wrote " + content.split("\n", -1).length + " lines of text";
    }

    public String gen(String kind, String spec) throws Exception {
        String sys = "code".equals(kind)
            ? "You are a code writer. Output ONLY source code. No fences. No prose."
            : "You are a prose writer. Output ONLY the requested text. No fences. Match prior tone if given.";
        String user = "Write " + kind + " for: " + spec + "\nReply with only the raw content.";
        String msgs = "{\"role\":\"system\",\"content\":" + js(sys) + "},{"
                + "\"role\":\"user\",\"content\":" + js(user) + "}";
        String out = "code".equals(kind)
                ? cleanComplex(streamDeepMeta(msgs, CODE_MAX_TOKENS, 0.3, codingPreferred()).text)
                : completeFast(msgs, 3000, 0.5).trim();
        if (out.startsWith("```")) {
            int nl = out.indexOf('\n');
            if (nl > 0) out = out.substring(nl + 1);
            int end = out.lastIndexOf("```");
            if (end > 0) out = out.substring(0, end);
            out = out.trim();
        }
        return out;
    }

    /* ============================================================
     * WEB SEARCH -- Gemini-style: search live, read, answer aloud
     * ============================================================ */
    public static final java.util.regex.Pattern WEB_EXPLICIT_RX = java.util.regex.Pattern.compile(
        "\\b(search|look|find|check|browse)\\s+(it\\s+|this\\s+|that\\s+)?(up\\s+)?(on\\s+|in\\s+)?(the\\s+)?(web|internet|online)\\b"
      + "|\\bweb search\\b|\\bsearch online\\b|\\blook ?up\\b|\\bfind out\\b|\\bfrom the (web|internet)\\b");
    public static final java.util.regex.Pattern WEB_FRESH_RX = java.util.regex.Pattern.compile(
        "\\b(latest|news|headlines?|breaking|today'?s?|tonight|yesterday|tomorrow|currently|current|right now|"
      + "this (week|month|year|weekend)|recent(ly)?|scores?|weather|forecast|temperature|stock|share price|"
      + "price of|exchange rate|who won|who is the|who'?s the|release date|trending|standings|fixtures?|"
      + "what happened|what'?s happening|what'?s new|when (is|does|did|will)|how much (is|does|are)|"
      + "box office|election|ipl|world cup|20(2[4-9]|3\\d))\\b");
    public static final java.util.regex.Pattern WEB_QUESTION_RX = java.util.regex.Pattern.compile(
        "^(please )?(hey |ok |okay )?(proton )?(what|what'?s|whats|who|who'?s|when|where|which|how|is|are|does|did|will|can you tell|tell me|give me|any|show me)\\b");
    public static final java.util.regex.Pattern DESKTOP_CMD_RX = java.util.regex.Pattern.compile(
        "^(please )?(hey |ok |okay )?(proton )?(open|close|quit|launch|start|click|double click|right click|type|press|play|pause|resume|skip|tap|select|hit|watch|go to|write|take a screenshot|screenshot|save|move|scroll|focus|say|volume|mute|unmute|lock|youtube|install|uninstall|check (?:if|whether|my)|verify (?:if|whether)|run (?:the )?(?:command|in terminal)|execute|do i have)\\b"
      + "|\\b(?:is|are)\\s+[a-z0-9._+-]+(?:\\s+and\\s+[a-z0-9._+-]+)?\\s+installed\\b"
      + "|\\b(?:what(?:'s| is| are)?\\s+(?:my\\s+)?|which\\s+)(?:ollama|python|java|javac|git|node|npm|winget|ffmpeg|docker|gcc|g\\+\\+|vs ?code)\\s+versions?\\b");

    public static final java.util.regex.Pattern REFUSAL_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(?:"
      + "i\\s+(?:can't|cannot|can\\s+not|am\\s+unable\\s+to)\\s+(?:check|access|verify|inspect|run|see|execute)\\b[^.\\n]*(?:system|computer|pc|machine|terminal|locally|directly|installed|files?)"
      + "|i\\s+(?:don't|do\\s+not)\\s+have\\s+access\\s+to\\s+your\\b"
      + "|(?:no|don't\\s+have)\\s+direct\\s+access\\s+to\\s+your\\b"
      + "|(?:run|check|test|verify)\\s+(?:it|this|that|the\\s+command)\\s+yourself\\b"
      + "|open\\s+(?:a\\s+)?(?:command\\s+prompt|terminal|powershell)\\s+(?:yourself|and\\s+run)\\b"
      + "|(?:cannot|can't|unable\\s+to)\\s+directly\\s+(?:check|verify|access|inspect)\\b"
      + ")");

    public static boolean isRefusalText(String s) {
        if (s == null || s.trim().isEmpty()) return false;
        return REFUSAL_RX.matcher(s).find();
    }

    public static boolean shouldPreferPlanner(String userText) {
        if (userText == null) return false;
        String n = userText.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (DESKTOP_CMD_RX.matcher(n).find()) return true;
        if (extractToolCheckCommand(userText) != null) return true;
        return n.matches(".*\\b(in terminal|using terminal|run command|powershell|cmd\\.exe|winget|pip install|npm install)\\b.*");
    }

    public static final class ToolSpec {
        public final String label;
        public final String exe;
        public final String versionFlag;
        public ToolSpec(String label, String exe, String versionFlag) {
            this.label = label; this.exe = exe; this.versionFlag = versionFlag;
        }
    }

    public static final class ToolCheckPlan {
        public final List<ToolSpec> tools;
        public final String cmd;
        public ToolCheckPlan(List<ToolSpec> tools, String cmd) { this.tools = tools; this.cmd = cmd; }
    }

    private static final List<ToolSpec> KNOWN_CLI_TOOLS = List.of(
        new ToolSpec("Ollama", "ollama", "--version"),
        new ToolSpec("Python", "python", "--version"),
        new ToolSpec("Java", "java", "-version"),
        new ToolSpec("javac", "javac", "-version"),
        new ToolSpec("Git", "git", "--version"),
        new ToolSpec("Node.js", "node", "--version"),
        new ToolSpec("npm", "npm", "--version"),
        new ToolSpec("pnpm", "pnpm", "--version"),
        new ToolSpec("Yarn", "yarn", "--version"),
        new ToolSpec("Winget", "winget", "--version"),
        new ToolSpec("FFmpeg", "ffmpeg", "-version"),
        new ToolSpec("Docker", "docker", "--version"),
        new ToolSpec("GCC", "gcc", "--version"),
        new ToolSpec("G++", "g++", "--version"),
        new ToolSpec("VS Code", "code", "--version"),
        new ToolSpec("Rust (rustc)", "rustc", "--version"),
        new ToolSpec("Cargo", "cargo", "--version"),
        new ToolSpec("Go", "go", "version"),
        new ToolSpec(".NET SDK", "dotnet", "--version"),
        new ToolSpec("pip", "pip", "--version")
    );

    public static ToolCheckPlan extractToolCheckCommand(String userText) {
        if (userText == null) return null;
        String norm = userText.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim()
                .replaceFirst("^(?:please\\s+|hey\\s+|ok\\s+|okay\\s+)+", "")
                .replaceFirst("^(?:proton[,\\s]+)(?=\\S)", "")
                .replaceAll("[?!.]+$", "").trim();
        if (norm.isEmpty()) return null;
        if (norm.contains("skill") || norm.contains("local models") || norm.matches(".*\\b(ollama|lm\\s*studio)\\s+mode\\b.*")) {
            return null;
        }
        boolean isInstalledAsk = norm.matches(".*\\b(?:installed|do i have|have i|check if|check whether|verify if|verify whether|see if|available on (?:my |this )?pc)\\b.*");
        boolean isVersionAsk = norm.matches(".*\\b(?:versions?|what version|what's my|whats my|which version|check (?:my )?.*versions?)\\b.*");
        if (!isInstalledAsk && !isVersionAsk) return null;
        if (norm.matches(".*\\b(?:write|create|build|generate|explain|teach|difference between|compare|tutorial|how to|debug|fix|refactor)\\b.*")
                && !norm.matches(".*\\b(?:check if|check whether|is .+ installed)\\b.*")) {
            return null;
        }
        if (norm.matches(".*\\b(?:install|uninstall|remove|upgrade|update)\\b.*") && !norm.contains("installed")) {
            return null;
        }

        List<ToolSpec> found = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (ToolSpec ts : KNOWN_CLI_TOOLS) {
            boolean hit = false;
            String exe = ts.exe;
            if ("code".equals(exe)) {
                hit = norm.matches(".*\\b(?:vs\\s*code|visual studio code)\\b.*");
            } else if ("g++".equals(exe)) {
                hit = norm.matches(".*(?:^|\\s)g\\+\\+(?:$|\\s|,).*");
            } else if ("node".equals(exe)) {
                hit = norm.matches(".*\\b(?:node|nodejs|node\\.js)\\b.*");
            } else if ("python".equals(exe)) {
                hit = norm.matches(".*\\b(?:python|python3|py)\\b.*");
            } else if ("go".equals(exe)) {
                hit = norm.matches(".*\\b(?:go\\s+versions?|golang|is\\s+go\\s+installed|check\\s+(?:if|whether)\\s+go\\s+is\\s+installed)\\b.*");
            } else if ("java".equals(exe)) {
                hit = norm.matches(".*\\bjava\\b.*") && !norm.matches(".*\\bjavascript\\b.*");
            } else {
                hit = norm.matches(".*\\b" + java.util.regex.Pattern.quote(exe) + "\\b.*");
            }
            if (hit && seen.add(exe)) {
                found.add(ts);
            }
        }
        if (found.isEmpty()) return null;

        StringBuilder cmd = new StringBuilder();
        for (int i = 0; i < found.size(); i++) {
            ToolSpec ts = found.get(i);
            if (i > 0) cmd.append("; Write-Output ''; ");
            if (found.size() > 1) {
                cmd.append("Write-Output '=== ").append(ts.label).append(" ==='; ");
            }
            if ("java".equals(ts.exe) || "javac".equals(ts.exe)) {
                String exeName = ts.exe + ".exe";
                cmd.append("$j = (Get-Command ").append(ts.exe)
                   .append(" -All -ErrorAction SilentlyContinue | Where-Object { $_.Source -notmatch 'java8?path|Oracle\\\\Java' } | Select-Object -First 1 -ExpandProperty Source); ")
                   .append("if (-not $j -and $env:JAVA_HOME) { $c = Join-Path $env:JAVA_HOME 'bin\\").append(exeName)
                   .append("'; if (Test-Path $c) { $j = $c } }; ")
                   .append("if (-not $j) { $c = Get-ChildItem 'C:\\Program Files\\Java\\jdk*\\bin\\").append(exeName)
                   .append("' -ErrorAction SilentlyContinue | Sort-Object FullName -Descending | Select-Object -First 1 -ExpandProperty FullName; if ($c) { $j = $c } }; ")
                   .append("if ($j) { Write-Output $j; & $j -version } else { where.exe ").append(ts.exe)
                   .append("; if ($LASTEXITCODE -eq 0) { ").append(ts.exe).append(" -version } }");
            } else {
                cmd.append("where.exe ").append(ts.exe)
                   .append("; if ($LASTEXITCODE -eq 0) { ").append(ts.exe).append(" ").append(ts.versionFlag).append(" }");
            }
        }
        return new ToolCheckPlan(found, cmd.toString());
    }

    public static String spokenSummaryForSheet(String fullReply) {
        if (fullReply == null) return "";
        String t = fullReply.replaceAll("(?s)```.*?```", " ")
                .replaceAll("(?m)^#{1,6}\\s*([^\\r\\n]+?)(?<![.!?])\\s*$", "$1.")
                .replaceAll("(?m)^#{1,6}\\s*", "")
                .replaceAll("(?m)^\\s*(?:[-*+]|\\d+[.)])\\s+", "")
                .replace("`", "")
                .replace("**", "")
                .replace("*", "")
                .replaceAll("\\r?\\n+", " ")
                .replaceAll("\\s+", " ")
                .trim();
        if (t.isEmpty()) return "I've put that together on screen for you.";
        if (t.length() <= 175) return t;
        int sentences = 0;
        int endIdx = -1;
        for (int i = 0; i < Math.min(t.length(), 190); i++) {
            char c = t.charAt(i);
            if (c == '.' || c == '!' || c == '?') {
                boolean nextBoundary = (i + 1 >= t.length()) || Character.isWhitespace(t.charAt(i + 1));
                boolean abbrev = (i >= 2 && Character.isDigit(t.charAt(i - 1)));
                if (nextBoundary && !abbrev && i >= 12) {
                    sentences++;
                    endIdx = i + 1;
                    if (sentences >= 2 && endIdx >= 65) break;
                }
            }
        }
        if (endIdx > 0 && endIdx <= 190) return t.substring(0, endIdx).trim();
        int cut = t.lastIndexOf(' ', 155);
        if (cut < 40) cut = Math.min(t.length(), 155);
        return t.substring(0, cut).trim().replaceAll("[,;:]+$", "") + ".";
    }

    public static String summarizeToolCheckFallback(ToolCheckPlan tc, TerminalRunner.ExecResult er) {
        if (tc == null || tc.tools.isEmpty() || er == null) return "Done checking that in Terminal.";
        String combined = (er.combined != null && !er.combined.trim().isEmpty())
                ? er.combined.trim()
                : ((er.stdout == null ? "" : er.stdout) + "\n" + (er.stderr == null ? "" : er.stderr)).trim();
        if (tc.tools.size() == 1) {
            ToolSpec ts = tc.tools.get(0);
            String low = combined.toLowerCase(Locale.ROOT);
            boolean explicitMissing = low.contains("could not find files")
                    || low.contains("not found")
                    || low.contains("not recognized");
            if (explicitMissing || (er.exitCode != 0 && combined.isEmpty())) {
                if ("ollama".equals(ts.exe)) {
                    return "Ollama isn't installed on this machine yet. Want me to pull it down with winget?";
                }
                return ts.label + " isn't installed on this machine yet.";
            }
            String firstVer = "";
            for (String ln : combined.split("\\r?\\n")) {
                String s = ln.trim();
                if (s.isEmpty() || s.matches("^[A-Za-z]:\\\\.*")) continue;
                if (s.toLowerCase(Locale.ROOT).matches(".*\\bversion\\b.*|\\bv?\\d+\\.\\d+.*")) {
                    firstVer = s;
                    break;
                }
                if (firstVer.isEmpty()) firstVer = s;
            }
            return firstVer.isEmpty()
                    ? (ts.label + " is installed.")
                    : (ts.label + " is ready (" + firstVer + ").");
        }
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < tc.tools.size(); i++) {
            ToolSpec ts = tc.tools.get(i);
            String hdr = "=== " + ts.label + " ===";
            int startIdx = combined.indexOf(hdr);
            String sec = "";
            if (startIdx >= 0) {
                int bodyStart = startIdx + hdr.length();
                int nextIdx = combined.indexOf("=== ", bodyStart);
                sec = (nextIdx >= 0 ? combined.substring(bodyStart, nextIdx) : combined.substring(bodyStart)).trim();
            }
            if (i > 0) out.append(" ");
            String lowSec = sec.toLowerCase(Locale.ROOT);
            boolean hasExePath = sec.matches("(?s).*[A-Za-z]:\\\\.*");
            boolean missing = sec.isEmpty()
                    || (!hasExePath && (lowSec.contains("could not find files")
                            || lowSec.contains("not found")
                            || lowSec.contains("not recognized")));
            if (missing) {
                out.append(ts.label).append(" is not installed.");
            } else {
                String ver = "";
                for (String ln : sec.split("\\r?\\n")) {
                    String l = ln.trim();
                    if (l.isEmpty() || l.matches("^[A-Za-z]:\\\\.*")) continue;
                    ver = l;
                    break;
                }
                out.append(ts.label).append(ver.isEmpty() ? " is installed." : (": " + ver + "."));
            }
        }
        return out.toString().trim();
    }

    public static boolean isWebQuestion(String text) {
        if (text == null) return false;
        String n = text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 6) return false;
        if (BLUEJ_RX.matcher(n).find()) return false;
        if (DESKTOP_CMD_RX.matcher(n).find()) return false;
        if (WEB_EXPLICIT_RX.matcher(n).find()) return true;
        if (isVisionQuestion(n)) return false;
        return WEB_QUESTION_RX.matcher(n).find() && WEB_FRESH_RX.matcher(n).find();
    }

    public static String cleanWebQuery(String t) {
        String q = t.trim();
        q = q.replaceFirst("(?i)^(please\\s+)?(hey\\s+|ok\\s+|okay\\s+)?(proton[,\\s]+)?", "");
        q = q.replaceFirst("(?i)^(search|look|find|check|browse)\\s+(it\\s+)?(up\\s+)?(on\\s+|in\\s+)?(the\\s+)?(web|internet|online)\\s*(for|about)?\\s*", "");
        q = q.replaceFirst("(?i)^(web search|search online|look ?up|find out)\\s*(for|about)?\\s*", "");
        q = q.trim();
        return q.isEmpty() ? t.trim() : q;
    }

    public static final String WEB_SYS =
        "You are PROTON, a voice assistant with live web search. Search the web, then answer the question " +
        "with the freshest facts you find. Reply in plain spoken English: at most 3 short sentences, " +
        "under 70 words, no markdown, no bullet points, no URLs, no citation markers. " +
        "Name the source briefly, for example 'according to BBC'. If sources disagree or you are unsure, say so. ";

    /** Gemini Google Search grounding first when Google key is available, then DuckDuckGo + page reading. */
    public String webAnswer(String question) {
        String q = cleanWebQuery(question == null ? "" : question);
        String today = new java.text.SimpleDateFormat("EEEE, d MMMM yyyy", Locale.ENGLISH).format(new Date());
        log("web search: " + q);
        if (hasGoogle()) {
            try {
                String sys = WEB_SYS + "Today is " + today + ".";
                String msgs = "{\"role\":\"system\",\"content\":" + js(sys)
                            + "},{\"role\":\"user\",\"content\":" + js(q) + "}";
                String body = toGeminiBody(msgs, 512, 0.3, false, "[{\"google_search\":{}}]");
                String res = googlePostRaw(GEMINI_FAST, "generateContent", body, 60000);
                String a = cleanSpoken(extractGeminiText(res));
                if (!a.isEmpty()) return a;
            } catch (Throwable t) {
                log("google web search failed, falling back to duckduckgo: "
                        + shortStr(String.valueOf(t.getMessage())));
            }
        }
        try {
            String a = cleanSpoken(scrapedAnswer(q, today));
            if (!a.isEmpty()) return a;
        } catch (Throwable t) { log("web scrape failed: " + shortStr(String.valueOf(t.getMessage()))); }
        return "Sorry, I couldn't reach the web right now.";
    }

    public String scrapedAnswer(String q, String today) throws Exception {
        List<String[]> hits = ddgSearch(q, 6);
        if (hits.isEmpty()) throw new Exception("no search results");
        StringBuilder ctx = new StringBuilder();
        int n = 0;
        for (String[] h : hits) {
            n++;
            ctx.append('[').append(n).append("] ").append(h[0]).append(" (").append(hostOf(h[1])).append(")\n");
            if (!h[2].isEmpty()) ctx.append(h[2]).append('\n');
            if (n <= 3 && !h[1].toLowerCase(Locale.ROOT).matches(".*(youtube\\.com|youtu\\.be|\\.pdf).*")) {
                String page = fetchPageText(h[1], 2200);
                if (!page.isEmpty()) ctx.append(page).append('\n');
            }
            ctx.append('\n');
        }
        String ctxS = ctx.length() > 12000 ? ctx.substring(0, 12000) : ctx.toString();
        String sys = WEB_SYS + "Today is " + today + ". Use ONLY the search results below.";
        String user = "Question: " + q + "\n\nSEARCH RESULTS:\n" + ctxS;
        String msgs = "{\"role\":\"system\",\"content\":" + js(sys)
                    + "},{\"role\":\"user\",\"content\":" + js(user) + "}";
        String content = completeFast(msgs, 512, 0.3);
        if (content == null || content.trim().isEmpty()) throw new Exception("empty answer");
        return content;
    }

    public static final String WEB_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Safari/537.36";

    /** Returns {title, url, snippet} rows from DuckDuckGo's HTML endpoint. */
    public List<String[]> ddgSearch(String q, int max) throws Exception {
        HttpURLConnection c = (HttpURLConnection)
                URI.create("https://html.duckduckgo.com/html/?q=" + enc(q)).toURL().openConnection();
        c.setRequestProperty("User-Agent", WEB_UA);
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
        c.setConnectTimeout(8000); c.setReadTimeout(10000);
        String html = readStr(c.getInputStream());
        java.util.regex.Pattern pa = java.util.regex.Pattern.compile(
                "<a\\s[^>]*class=\"result__a\"[^>]*>(.*?)</a>", java.util.regex.Pattern.DOTALL);
        java.util.regex.Pattern ph = java.util.regex.Pattern.compile("href=\"([^\"]+)\"");
        java.util.regex.Pattern ps = java.util.regex.Pattern.compile(
                "class=\"result__snippet\"[^>]*>(.*?)</a>", java.util.regex.Pattern.DOTALL);
        List<int[]> spans = new ArrayList<>();
        java.util.regex.Matcher ma = pa.matcher(html);
        while (ma.find()) spans.add(new int[]{ma.start(), ma.end()});
        List<String[]> out = new ArrayList<>();
        for (int i = 0; i < spans.size() && out.size() < max; i++) {
            String tag = html.substring(spans.get(i)[0], spans.get(i)[1]);
            int gt = tag.indexOf('>');
            java.util.regex.Matcher mh = ph.matcher(gt > 0 ? tag.substring(0, gt) : tag);
            if (!mh.find()) continue;
            String url = ddgTarget(mh.group(1));
            if (url.contains("duckduckgo.com/y.js") || !url.startsWith("http")) continue;
            String title = stripHtml(gt > 0 ? tag.substring(gt + 1) : tag);
            int regionEnd = (i + 1 < spans.size()) ? spans.get(i + 1)[0] : html.length();
            String snippet = "";
            java.util.regex.Matcher sm = ps.matcher(html.substring(spans.get(i)[1], regionEnd));
            if (sm.find()) snippet = stripHtml(sm.group(1));
            out.add(new String[]{title, url, snippet});
        }
        return out;
    }

    public static String ddgTarget(String href) {
        String h = href.replace("&amp;", "&");
        int i = h.indexOf("uddg=");
        if (i >= 0) {
            String v = h.substring(i + 5);
            int e = v.indexOf('&');
            if (e >= 0) v = v.substring(0, e);
            try { return java.net.URLDecoder.decode(v, "UTF-8"); } catch (Exception ex) { return v; }
        }
        if (h.startsWith("//")) return "https:" + h;
        return h;
    }

    public static String hostOf(String url) {
        try { String h = URI.create(url).getHost(); return h == null ? "" : h.replaceFirst("^www\\.", ""); }
        catch (Exception e) { return ""; }
    }

    public static String stripHtml(String s) {
        if (s == null) return "";
        s = s.replaceAll("(?is)<(script|style|noscript|svg|head)[^>]*>.*?</\\1>", " ");
        s = s.replaceAll("(?s)<[^>]+>", " ");
        s = s.replace("&amp;", "&").replace("&quot;", "\"").replace("&#x27;", "'").replace("&#39;", "'")
             .replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">");
        return s.replaceAll("\\s+", " ").trim();
    }

    public String fetchPageText(String url, int max) {
        try {
            HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
            c.setRequestProperty("User-Agent", WEB_UA);
            c.setConnectTimeout(5000); c.setReadTimeout(6000);
            c.setInstanceFollowRedirects(true);
            if (c.getResponseCode() >= 400) return "";
            String ct = String.valueOf(c.getContentType()).toLowerCase(Locale.ROOT);
            if (!ct.contains("text/html") && !ct.contains("text/plain")) return "";
            InputStream in = c.getInputStream();
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0 && b.size() < 400000) b.write(buf, 0, n);
            in.close();
            String t = stripHtml(new String(b.toByteArray(), StandardCharsets.UTF_8));
            return t.length() > max ? t.substring(0, max) : t;
        } catch (Throwable t) { return ""; }
    }

    public static String cleanSpoken(String s) {
        if (s == null) return "";
        s = s.replaceAll("(?s)<think>.*?</think>", "");
        s = s.replaceAll("\\[([^\\]]+)\\]\\((https?://[^)]+)\\)", "$1");
        s = s.replaceAll("https?://\\S+", "");
        s = s.replaceAll("\\x{3010}[^\\x{3011}]*\\x{3011}", "");
        s = s.replaceAll("[*#`>]+", "");
        return s.replaceAll("\\s+", " ").trim();
    }

    /* ============================================================
     * BLUEJ -- its UI needs real mouse work: menus, toolbar, dialogs
     * ============================================================ */
    public static final java.util.regex.Pattern BLUEJ_RX =
        java.util.regex.Pattern.compile("\\b(blue\\s?j(ay)?|blu\\s?j)\\b");

    public static boolean isBlueJTask(String text) {
        if (text == null) return false;
        String n = text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (!BLUEJ_RX.matcher(n).find()) return false;
        if (n.matches("^(please )?(close|quit|exit|kill)\\b.*")) return false;
        return n.matches(".*\\b(write|code|program|create|make|class|java|generate|build|type)\\b.*");
    }

    /** Spoken/typed variants ("bluj", "blue j") -> the real app name. */
    public static String fixAppAlias(String t) {
        if (t == null) return null;
        String n = t.toLowerCase(Locale.ROOT).trim().replaceAll("\\s+(app|application|ide)$", "");
        return BLUEJ_RX.matcher(n).matches() ? "BlueJ" : t;
    }

    public String doBlueJ(String task) throws Exception {
        // 1) Ask the writer model for ONE complete, BlueJ-friendly class.
        String spec = "Request: " + task + "\n"
            + "Write ONE complete, compilable Java class for BlueJ. No package statement. "
            + "Use a descriptive public class name. Add a main method with sample output when it makes sense. "
            + "Ignore any mention of BlueJ or of opening apps -- output only the class source.";
        String code = gen("code", spec);
        code = code.replaceAll("(?m)^\\s*package\\s+[\\w.]+\\s*;\\s*\\r?\\n?", "").trim();
        String cls = "MyProgram";
        java.util.regex.Matcher cm = java.util.regex.Pattern
            .compile("public\\s+(?:final\\s+|abstract\\s+)?(?:class|interface|enum)\\s+([A-Za-z_]\\w*)").matcher(code);
        if (cm.find()) cls = cm.group(1);
        else {
            cm = java.util.regex.Pattern.compile("(?:class|interface|enum)\\s+([A-Za-z_]\\w*)").matcher(code);
            if (cm.find()) cls = cm.group(1);
        }

        // 2) Open (or focus) BlueJ and wait for its window.
        abortCheck();
        String win = findOpenWindow("bluej");
        if (win == null) {
            actOpenApp("BlueJ", task);
            long dl = System.currentTimeMillis() + 45000;
            while (win == null && System.currentTimeMillis() < dl) {
                abortCheck();
                Thread.sleep(900);
                win = findOpenWindow("bluej");
            }
            if (win == null) return "I couldn't get BlueJ to open. Is it installed?";
            sleepAbortable(3500);   // let the UI finish drawing
        }
        try { actFocus(win); } catch (Throwable ignored) {}
        sLastApp = "BlueJ"; sLastWindow = "BlueJ";
        Thread.sleep(900);

        // 3) No project open yet -> Project > New Project...
        String title = findOpenWindow("bluej");
        boolean hasProject = title != null && title.matches("(?is).*bluej\\s*[:\\u2014\\u2013-].*");
        if (!hasProject) {
            String proj = cls + "Project";
            actFindClick("the 'Project' menu in the menu bar at the top of the BlueJ window");
            Thread.sleep(700);
            actFindClick("the 'New Project...' item in the open Project drop-down menu");
            Thread.sleep(1800);
            actHotkey("ctrl+a");
            paste(proj);
            Thread.sleep(400);
            actPress("enter");
            long dl = System.currentTimeMillis() + 12000;
            String pw = null;
            while (pw == null && System.currentTimeMillis() < dl) {
                abortCheck();
                Thread.sleep(700);
                pw = findOpenWindow(proj);
            }
            if (pw == null) {   // dialog still open? press its Create button
                try { actFindClick("the 'Create' button in the dialog"); } catch (Throwable ignored) {}
                Thread.sleep(2500);
            }
        }

        // 4) New class via the left toolbar button.
        abortCheck();
        actFindClick("the 'New Class...' button in the left-hand toolbar of the BlueJ project window");
        Thread.sleep(1500);
        actHotkey("ctrl+a");
        paste(cls);
        Thread.sleep(400);
        actPress("enter");
        Thread.sleep(2000);

        // 5) Double-click the new class box to open its editor.
        abortCheck();
        actFindDoubleClick("the new class box labelled '" + cls + "' in the BlueJ project diagram");
        Thread.sleep(2800);

        // 6) Replace the template with the generated code, save, compile.
        try { actFindClick("the source-code text area of the open class editor window"); } catch (Throwable ignored) {}
        Thread.sleep(300);
        actHotkey("ctrl+a");
        Thread.sleep(150);
        paste(code);
        Thread.sleep(700);
        actHotkey("ctrl+s");
        Thread.sleep(500);
        actHotkey("ctrl+k");
        sLastTyped = code; sLastTopic = task;
        try {
            String nk = lastMemKey;
            if (nk != null && !nk.isEmpty()) {
                ProtonMemory.addNote(nk, "Ctrl+S saves the open class and Ctrl+K compiles it.");
                ProtonMemory.addNote(nk, "To start a program: Project > New Project..., then the New Class... button in the left toolbar, then double-click the class box to open its editor.");
            }
        } catch (Throwable ignored) {}
        return "Done. I opened BlueJ, created the class " + cls + ", wrote the code and compiled it.";
    }

    public String runAction(String action, String target, String original) {
        try {
            if (action == null) action = "";
            if (needsDock(action)) ensureDocked(action, target);
            switch (action) {
                case "openapp":     return actOpenApp(target, original);
                case "closeapp":    return actCloseApp(target);
                case "listapps":    return actListApps();
                case "openurl":     return actOpenUrl(target);
                case "search":      return actOpenUrl("https://www.google.com/search?q=" + enc(target));
                case "youtube":     return actOpenUrl("https://www.youtube.com/results?search_query=" + enc(target));
                case "type":        return actType(target);
                case "press":       return actPress(target);
                case "hotkey":      return actHotkey(target);
                case "volume":      return actVolume(target);
                case "screenshot":  return actScreenshot();
                case "lock":        return actLock();
                case "shell": case "cmd": return actShell(target);
                case "wait":        return actWait(target);
                case "focus":       return actFocusMem(target);
                case "move":        return actMove(target);
                case "moverel":     return actMoveRel(target);
                case "mousepos":    return actMousePos();
                case "click":       return actClick(target);
                case "doubleclick": return actDoubleClick(target);
                case "rightclick":  return actRightClick(target);
                case "scroll":      return actScroll(target);
                case "clipread":    return actClipRead();
                case "read_doc": case "readdoc":         return actReadDoc(target, original);
                case "create_docx": case "createdocx":   return actCreateDocx(target, original);
                case "create_xlsx": case "createdocs": case "createxlsx": return actCreateXlsx(target, original);
                case "create_pptx": case "createpptx":   return actCreatePptx(target, original);
                case "create_pdf": case "createpdf":     return actCreatePdf(target, original);
                case "findclick":   return actFindClick(target);
                case "findmove":    return actFindMove(target);
                case "finddoubleclick": return actFindDoubleClick(target);
                case "websearch":   return webAnswer(target);
                case "bluej":       return doBlueJ(target);
                case "gui":         return doGui(target);
                case "skill":       return runSkillByName(target);
                case "newskill":    return createSkillReply(target);
                case "reset":       clearSession(); return "session cleared";
                default:            return null;
            }
        } catch (Throwable e) { return "failed: " + e.getMessage(); }
    }

    private static boolean isDocAction(String a) {
        if (a == null) return false;
        String lo = a.toLowerCase(Locale.ROOT);
        return "read_doc".equals(lo) || "readdoc".equals(lo)
                || "create_docx".equals(lo) || "createdocx".equals(lo)
                || "create_xlsx".equals(lo) || "createxlsx".equals(lo)
                || "create_pptx".equals(lo) || "createpptx".equals(lo)
                || "create_pdf".equals(lo) || "createpdf".equals(lo);
    }

    private static final java.util.regex.Pattern DOC_CREATE_VERB_RX = java.util.regex.Pattern.compile(
            "(?i)\\b(?:create|make|generate|build|write|draft|produce|prepare|save|export)\\b");
    private static final java.util.regex.Pattern DOC_GUI_APP_RX = java.util.regex.Pattern.compile(
            "(?i)\\b(?:open|launch|start|switch\\s+to)\\s+(?:microsoft\\s+|ms\\s+)?(?:word|excel|powerpoint|libreoffice|notepad)\\b");
    private static final java.util.regex.Pattern SLIDE_COUNT_RX = java.util.regex.Pattern.compile(
            "(?i)\\b(\\d{1,2})[-\\s]*(?:slide|slides)\\b");

    public static String detectDocCreateFormat(String prompt) {
        if (prompt == null || prompt.trim().isEmpty()) return null;
        if (DOC_GUI_APP_RX.matcher(prompt).find()) return null;
        if (!DOC_CREATE_VERB_RX.matcher(prompt).find()) return null;
        String lo = prompt.toLowerCase(Locale.ROOT);
        if (lo.matches(".*(?:\\.xlsx\\b|\\bexcel\\b|\\bspreadsheet\\b|\\bworkbook\\b).*")) return "xlsx";
        if (lo.matches(".*(?:\\.pptx\\b|\\bpowerpoint\\b|\\bppt\\b|\\bslide\\s*deck\\b|\\bpresentation\\b|\\d+[-\\s]*slides?\\b).*")) return "pptx";
        if (lo.matches(".*(?:\\.docx\\b|\\bword\\s+(?:doc|document|report|file|memo|guide|summary|proposal)\\b).*")) return "docx";
        if (lo.matches(".*(?:\\.pdf\\b|\\bpdf\\s+(?:file|doc|document|report|study\\s*sheet|cheat\\s*sheet|notes|guide|summary)\\b).*")) return "pdf";
        return null;
    }

    private static Path extractExistingPathFromText(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        java.util.regex.Matcher qm = java.util.regex.Pattern.compile("\"([^\"]+)\"|'([^']+)'").matcher(text);
        List<String> cands = new ArrayList<>();
        while (qm.find()) {
            cands.add(qm.group(1) != null ? qm.group(1) : qm.group(2));
        }
        java.util.regex.Matcher wm = java.util.regex.Pattern.compile("([A-Za-z]:\\\\[^\\r\\n\"'<>|*?;]+|~/[^\\s\"']+)").matcher(text);
        while (wm.find()) cands.add(wm.group(1));
        for (String raw : cands) {
            String s = raw == null ? "" : raw.trim().replaceAll("[.,;:!?]+$", "");
            if (s.isEmpty()) continue;
            if (s.startsWith("~/")) s = System.getProperty("user.home", ".") + File.separator + s.substring(2);
            try {
                Path p = Paths.get(s);
                if (Files.exists(p)) return p;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private String completeDocAi(String sys, String user, int maxTokens) {
        if (!hasAnyAi()) return null;
        String msgs = "{\"role\":\"system\",\"content\":" + js(sys) + "},{\"role\":\"user\",\"content\":" + js(user) + "}";
        try {
            return cleanComplex(completeTargets(deepTargets(), "doc-arch", msgs, maxTokens, 0.3));
        } catch (Throwable t) {
            log("doc AI completion fallback: " + shortStr(String.valueOf(t.getMessage())));
            return null;
        }
    }

    private String extractDocTopic(String prompt) {
        String s = prompt == null ? "Report" : prompt.trim();
        s = s.replaceFirst("(?i)^(?:please\\s+|can you\\s+|could you\\s+)?(?:create|make|generate|build|write|draft|prepare)\\s+(?:a|an|me\\s+a|me\\s+an)?\\s*", "");
        s = s.replaceFirst("(?i)^(?:\\d{1,2}[-\\s]*slides?\\s+)?(?:word|docx?|excel|xlsx?|powerpoint|pptx?|pdf)\\s+(?:report|document|doc|file|spreadsheet|workbook|presentation|deck|slides?|study\\s*sheet|guide|notes|summary)?\\s*(?:about|on|for|of)?\\s*", "");
        s = s.replaceAll("[\"'`]+", "").trim();
        if (s.isEmpty()) s = "PROTON Report";
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    public String tryDocumentTask(String userText) {
        if (userText == null || userText.trim().isEmpty()) return null;
        String fmt = detectDocCreateFormat(userText);
        if ("docx".equals(fmt)) return actCreateDocx(userText, userText);
        if ("xlsx".equals(fmt)) return actCreateXlsx(userText, userText);
        if ("pptx".equals(fmt)) return actCreatePptx(userText, userText);
        if ("pdf".equals(fmt))  return actCreatePdf(userText, userText);

        String lo = userText.toLowerCase(Locale.ROOT);
        if (lo.matches(".*\\b(?:read|summarize|analyse|analyze|inspect|explain|what'?s in|whats in|extract)\\b.*")) {
            Path p = extractExistingPathFromText(userText);
            if (p != null) {
                if (Files.isDirectory(p) || DocReaderKit.isReadableExt(DocReaderKit.extOf(p))) {
                    return actReadDoc(p.toString(), userText);
                }
            }
        }
        return null;
    }

    public String actReadDoc(String pathTarget, String original) {
        try {
            Path p = null;
            if (pathTarget != null && !pathTarget.trim().isEmpty()) {
                Path cand = Paths.get(pathTarget.trim().replaceAll("^[\"']+|[\"']+$", ""));
                if (Files.exists(cand)) p = cand;
            }
            if (p == null) p = extractExistingPathFromText(original);
            if (p == null || !Files.exists(p)) return "I couldn't find that document or folder path on disk.";

            String q = (original == null || original.trim().isEmpty()) ? "Summarize the key points clearly." : original.trim();
            String content = DocReaderKit.readFile(p, q);
            if (content == null || content.trim().isEmpty()) return "The file appears empty.";
            String capped = content.length() > 14_000 ? content.substring(0, 14_000) + "\n[... truncated ...]" : content;

            String sys = "<role>\nYou are PROTON reading a local file/folder on the user's PC.\n</role>\n"
                    + "<communication_style>\nAnswer accurately and concisely based strictly on the extracted contents.\n</communication_style>";
            String usr = "SOURCE: " + p.getFileName() + "\nREQUEST: " + q + "\n\nEXTRACTED CONTENT:\n" + capped;
            String ans = completeDocAi(sys, usr, 2200);
            if (ans != null && !ans.trim().isEmpty()) return ans.trim();
            return "Extracted from **" + p.getFileName() + "**:\n\n"
                    + (capped.length() > 1600 ? capped.substring(0, 1600) + "\u2026" : capped);
        } catch (Throwable t) {
            return "Couldn't read document: " + shortStr(String.valueOf(t.getMessage()));
        }
    }

    private String actCreateRichTextDoc(String formatExt, String spec, String original) {
        String req = (original != null && !original.trim().isEmpty()) ? original.trim()
                : (spec == null ? "Report" : spec.trim());
        String topic = extractDocTopic(req);
        String sys = "You are PROTON's Autonomous Document Architect.\n"
                + "Write a well-structured, informative Markdown document fulfilling the user's request.\n"
                + "Use `# Title`, `## Section` headings, concise `- bullet` points, and a clean Markdown table (`| Col1 | Col2 |`) if comparison/data helps.\n"
                + "Output ONLY the clean Markdown document content (no JSON wrappers, no outer code fences).";
        String md = completeDocAi(sys, "REQUEST: " + req + "\nSPEC: " + (spec == null ? "" : spec), 2800);
        if (md == null || md.trim().isEmpty()) {
            md = "# " + topic + "\n\n## Overview\n\n- Prepared by PROTON AI.\n\n## Key Highlights\n\n- Summary for: " + req;
        }
        try {
            String baseName = DocBuilderKit.sanitizeBaseName(topic, "PROTON_" + formatExt.toUpperCase(Locale.ROOT));
            Path out = DocBuilderKit.resolveUniqueOutputPath(null, baseName, formatExt);
            Path written = "pdf".equals(formatExt)
                    ? DocBuilderKit.buildPdf(out, topic, md)
                    : DocBuilderKit.buildDocx(out, topic, md);
            String badge = formatExt.toUpperCase(Locale.ROOT);
            long bytes = Files.size(written);
            String parent = written.getParent() != null ? written.getParent().getFileName().toString() : "Desktop";
            String summary = "Saved **" + written.getFileName() + "** (" + Attachment.formatBytes(bytes)
                    + ") to `" + parent + "`.\n\n" + (md.length() > 1800 ? md.substring(0, 1800) + "\u2026" : md);
            lastGeneratedFile = new GeneratedFileInfo(written.toFile(), badge, summary);
            return summary;
        } catch (Throwable t) {
            return "Couldn't create " + formatExt.toUpperCase(Locale.ROOT) + " file: " + shortStr(String.valueOf(t.getMessage()));
        }
    }

    public String actCreateDocx(String spec, String original) {
        return actCreateRichTextDoc("docx", spec, original);
    }

    public String actCreatePdf(String spec, String original) {
        return actCreateRichTextDoc("pdf", spec, original);
    }

    public String actCreateXlsx(String spec, String original) {
        String req = (original != null && !original.trim().isEmpty()) ? original.trim()
                : (spec == null ? "Spreadsheet" : spec.trim());
        String topic = extractDocTopic(req);
        String sys = "You are PROTON's Autonomous Spreadsheet Architect.\n"
                + "Return ONLY valid JSON matching:\n"
                + "{\"sheetName\":\"Budget\",\"rows\":[[\"Item\",\"Estimated\",\"Actual\",\"Variance\"],[\"Rent\",1200,1200,\"=C2-B2\"],[\"Total\",\"=SUM(B2:B2)\",\"=SUM(C2:C2)\",\"=C3-B3\"]]}\n"
                + "Include realistic sample values and REAL Excel formulas starting with `=` (e.g. `=SUM(...)`, `=AVERAGE(...)`) wherever totals or calculations apply. Output JSON ONLY.";
        String raw = completeDocAi(sys, "REQUEST: " + req + "\nSPEC: " + (spec == null ? "" : spec), 2200);

        String sheetName = topic;
        List<List<String>> rows = new ArrayList<>();
        try {
            String j = extractJson(raw);
            Object obj = j != null ? jparse(j) : null;
            if (obj instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) obj;
                if (m.get("sheetName") != null && !m.get("sheetName").toString().trim().isEmpty()) {
                    sheetName = m.get("sheetName").toString().trim();
                }
                Object rObj = m.get("rows");
                if (rObj instanceof List) {
                    for (Object rowO : (List<?>) rObj) {
                        if (!(rowO instanceof List)) continue;
                        List<String> row = new ArrayList<>();
                        for (Object cell : (List<?>) rowO) row.add(cell == null ? "" : cell.toString());
                        if (!row.isEmpty()) rows.add(row);
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (rows.isEmpty() && raw != null && raw.contains("|")) {
            for (String line : raw.split("\\r?\\n")) {
                String t = line.trim();
                if (!t.startsWith("|") || t.matches("^\\|(?:\\s*:?-{2,}:?\\s*\\|)+$")) continue;
                String inner = t.substring(1, t.endsWith("|") ? t.length() - 1 : t.length());
                List<String> row = new ArrayList<>();
                for (String c : inner.split("\\|", -1)) row.add(c.trim());
                if (!row.isEmpty()) rows.add(row);
            }
        }
        if (rows.isEmpty()) {
            rows.add(Arrays.asList("Category", "Amount", "Notes"));
            rows.add(Arrays.asList("Item 1", "100", "Sample entry"));
            rows.add(Arrays.asList("Item 2", "250", "Sample entry"));
            rows.add(Arrays.asList("Total", "=SUM(B2:B3)", "Calculated automatically"));
        }

        try {
            Path out = DocBuilderKit.resolveUniqueOutputPath(null, DocBuilderKit.sanitizeBaseName(topic, "PROTON_Sheet"), "xlsx");
            Path written = DocBuilderKit.buildXlsx(out, sheetName, rows);
            long bytes = Files.size(written);
            String parent = written.getParent() != null ? written.getParent().getFileName().toString() : "Desktop";
            String summary = "Saved **" + written.getFileName() + "** (" + Attachment.formatBytes(bytes)
                    + ") to `" + parent + "` with " + rows.size() + " rows on sheet `" + sheetName + "`.";
            lastGeneratedFile = new GeneratedFileInfo(written.toFile(), "XLSX", summary);
            return summary;
        } catch (Throwable t) {
            return "Couldn't create Excel workbook: " + shortStr(String.valueOf(t.getMessage()));
        }
    }

    public String actCreatePptx(String spec, String original) {
        String req = (original != null && !original.trim().isEmpty()) ? original.trim()
                : (spec == null ? "Presentation" : spec.trim());
        String topic = extractDocTopic(req);
        int wantSlides = 5;
        java.util.regex.Matcher sm = SLIDE_COUNT_RX.matcher(req);
        if (sm.find()) {
            try { wantSlides = Math.max(2, Math.min(15, Integer.parseInt(sm.group(1)))); } catch (Throwable ignored) {}
        }
        String sys = "You are PROTON's Autonomous Presentation Architect.\n"
                + "Return ONLY valid JSON with exactly " + wantSlides + " slides matching:\n"
                + "{\"title\":\"Deck Title\",\"slides\":[{\"title\":\"Slide 1 Title\",\"bullets\":[\"Point 1\",\"Point 2\",\"Point 3\"]}]}\n"
                + "Keep each slide concise with 3-5 crisp bullet points. Output JSON ONLY.";
        String raw = completeDocAi(sys, "REQUEST: " + req + "\nSPEC: " + (spec == null ? "" : spec), 2600);

        String deckTitle = topic;
        List<DocBuilderKit.SlideSpec> slides = new ArrayList<>();
        try {
            String j = extractJson(raw);
            Object obj = j != null ? jparse(j) : null;
            if (obj instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) obj;
                if (m.get("title") != null && !m.get("title").toString().trim().isEmpty()) {
                    deckTitle = m.get("title").toString().trim();
                }
                Object sObj = m.get("slides");
                if (sObj instanceof List) {
                    for (Object item : (List<?>) sObj) {
                        if (!(item instanceof Map)) continue;
                        Map<?, ?> smMap = (Map<?, ?>) item;
                        String st = smMap.get("title") == null ? "Slide" : smMap.get("title").toString().trim();
                        List<String> bs = new ArrayList<>();
                        Object bObj = smMap.get("bullets");
                        if (bObj instanceof List) {
                            for (Object b : (List<?>) bObj) if (b != null) bs.add(b.toString().trim());
                        }
                        slides.add(new DocBuilderKit.SlideSpec(st, bs));
                    }
                }
            }
        } catch (Throwable ignored) {}

        if (slides.isEmpty()) {
            slides.add(new DocBuilderKit.SlideSpec(deckTitle, Arrays.asList("Executive Overview", "Prepared by PROTON AI")));
            for (int k = 2; k <= wantSlides; k++) {
                slides.add(new DocBuilderKit.SlideSpec(deckTitle + " - Part " + k, Arrays.asList("Key concept " + k, "Supporting detail")));
            }
        }

        try {
            Path out = DocBuilderKit.resolveUniqueOutputPath(null, DocBuilderKit.sanitizeBaseName(deckTitle, "PROTON_Deck"), "pptx");
            Path written = DocBuilderKit.buildPptx(out, deckTitle, slides);
            long bytes = Files.size(written);
            String parent = written.getParent() != null ? written.getParent().getFileName().toString() : "Desktop";
            StringBuilder md = new StringBuilder();
            md.append("Saved **").append(written.getFileName()).append("** (")
              .append(Attachment.formatBytes(bytes)).append(") to `").append(parent)
              .append("` with ").append(slides.size()).append(" slides.\n\n");
            for (int i = 0; i < slides.size(); i++) {
                md.append("### Slide ").append(i + 1).append(": ").append(slides.get(i).title).append('\n');
                for (String b : slides.get(i).bullets) md.append("- ").append(b).append('\n');
                md.append('\n');
            }
            String summary = md.toString().trim();
            lastGeneratedFile = new GeneratedFileInfo(written.toFile(), "PPTX", summary);
            return summary;
        } catch (Throwable t) {
            return "Couldn't create PowerPoint deck: " + shortStr(String.valueOf(t.getMessage()));
        }
    }

    public String actOpenApp(String t, String sentence) {
        t = fixAppAlias(t);
        String already = focusIfOpen(t);
        if (already != null) return already;
        String r = AppIndex.open(t, sentence);
        if (r != null && r.startsWith("opening")) {
            waitAppReady(t);
            sLastApp = t == null ? "" : t;
            String g = sLastApp.toLowerCase(Locale.ROOT);
            if (g.contains("code"))         sLastWindow = "Visual Studio Code";
            else if (g.contains("chrome"))  sLastWindow = "Chrome";
            else if (g.contains("notepad")) sLastWindow = "Notepad";
            else if (g.contains("edge"))    sLastWindow = "Edge";
            else                            sLastWindow = sLastApp;
        }
        return r;
    }

    public String actFocusMem(String title) throws Exception {
        String r = actFocus(title);
        if (r != null && r.startsWith("focused")) sLastWindow = title;
        return r;
    }

    public String actType(String text) throws Exception {
        if (text == null || text.isEmpty()) return "nothing to type";
        paste(text);
        sLastTyped = text;
        sLastTopic = text.length() > 80 ? text.substring(0, 80) + "..." : text;
        return "typed";
    }

    public void paste(String text) throws Exception {
        Toolkit.getDefaultToolkit().getSystemClipboard()
               .setContents(new StringSelection(text), null);
        Thread.sleep(180);
        Robot r = new Robot();
        r.keyPress(KeyEvent.VK_CONTROL); Thread.sleep(40);
        r.keyPress(KeyEvent.VK_V);
        r.keyRelease(KeyEvent.VK_V);     Thread.sleep(40);
        r.keyRelease(KeyEvent.VK_CONTROL);
    }

    public String actWait(String ms) throws Exception {
        long n; try { n = Long.parseLong(ms.trim()); } catch (Exception e) { n = 1000; }
        if (n < 0) n = 0;
        if (n > 60000) n = 60000;
        Thread.sleep(n);
        return "waited " + n + "ms";
    }

    public String actOpenUrl(String url) throws Exception {
        String u = (url == null ? "" : url.trim());
        if (u.isEmpty()) return "no url";
        String wk = wellKnownWebApp(u);
        if (wk != null) u = wk;
        if (!u.startsWith("http") && !u.startsWith("file:")) u = "https://" + u;
        // Already open in a browser tab? Focus it -- never spawn a second window/tab.
        String webTitle = webTitleForUrl(u);
        if (webTitle != null) {
            try {
                String title = findOpenWindow(webTitle);
                if (title != null) {
                    String f = actFocus(title);
                    if (f != null && f.startsWith("focused")) {
                        sLastApp = webTitle; sLastWindow = webTitle;
                        return "already open - focused " + webTitle;
                    }
                }
            } catch (Throwable ignored) {}
        }
        java.util.function.Consumer<String> sink = testUrlSink;
        if (sink != null) {
            sink.accept(u);
            if (webTitle != null) { sLastApp = webTitle; sLastWindow = webTitle; }
            else if (sLastWindow.isEmpty()) { sLastApp = "browser"; sLastWindow = "Chrome"; }
            return "opened " + u;
        }
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(new URI(u));
        } else if (isWin()) {
            Runtime.getRuntime().exec(new String[]{"cmd","/c","start","",u});
        } else if (isMac()) {
            Runtime.getRuntime().exec(new String[]{"open", u});
        } else {
            Runtime.getRuntime().exec(new String[]{"xdg-open", u});
        }
        if (webTitle != null) { sLastApp = webTitle; sLastWindow = webTitle; }
        else if (sLastWindow.isEmpty()) { sLastApp = "browser"; sLastWindow = "Chrome"; }
        try { AppWaiter.waitForReady(this, webTitle != null ? webTitle : "browser", 5000L, ""); } catch (Throwable ignored) {}
        return "opened " + u;
    }

    public void actTypeFast(Robot r, String text) throws Exception {
        if (text == null || text.isEmpty()) return;
        if (AppState.executionMode == ExecutionMode.DRY_RUN) {
            Point p = null;
            try { PointerInfo pi = MouseInfo.getPointerInfo(); if (pi != null) p = pi.getLocation(); } catch (Throwable ignored) {}
            Rectangle vb = virtualBounds();
            int px = p != null ? p.x : (vb.x + vb.width / 2);
            int py = p != null ? p.y : (vb.y + vb.height / 2);
            if (uiBridge != null) uiBridge.showDryRunPreview(px, py, "[DRY-RUN] Type \"" + shortStr(text) + "\"");
            return;
        }
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
        Thread.sleep(60);
        Robot rb = r != null ? r : new Robot();
        AppState.isInjectingKeys = true;
        try {
            rb.keyPress(KeyEvent.VK_CONTROL); Thread.sleep(25);
            rb.keyPress(KeyEvent.VK_V);
            rb.keyRelease(KeyEvent.VK_V); Thread.sleep(25);
            rb.keyRelease(KeyEvent.VK_CONTROL);
        } finally {
            AppState.isInjectingKeys = false;
        }
        sLastTyped = text;
        sLastTopic = text.length() > 80 ? text.substring(0, 80) + "..." : text;
    }

    public String actPress(String key) throws Exception {
        return actPress(new Robot(), key);
    }

    public String actPress(Robot r, String key) throws Exception {
        int c = keyCode(key);
        if (c == 0) return "unknown key: " + key;
        if (AppState.executionMode == ExecutionMode.DRY_RUN) {
            Rectangle vb = virtualBounds();
            if (uiBridge != null) uiBridge.showDryRunPreview(vb.x + vb.width / 2, vb.y + vb.height / 2, "[DRY-RUN] Press " + key);
            return "[DRY-RUN] press " + key;
        }
        Robot rb = r != null ? r : new Robot();
        AppState.isInjectingKeys = true;
        try {
            rb.keyPress(c); Thread.sleep(35); rb.keyRelease(c);
        } finally {
            AppState.isInjectingKeys = false;
        }
        return "pressed " + key;
    }

    public String actHotkey(String combo) throws Exception {
        return actHotkey(new Robot(), combo);
    }

    public String actHotkey(Robot r, String combo) throws Exception {
        if (combo == null || combo.isEmpty()) return "no combo";
        String[] parts = combo.toLowerCase().split("\\+");
        int[] codes = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            codes[i] = keyCode(parts[i].trim());
            if (codes[i] == 0) return "unknown key: " + parts[i];
        }
        if (AppState.executionMode == ExecutionMode.DRY_RUN) {
            Rectangle vb = virtualBounds();
            if (uiBridge != null) uiBridge.showDryRunPreview(vb.x + vb.width / 2, vb.y + vb.height / 2, "[DRY-RUN] Hotkey " + combo);
            return "[DRY-RUN] hotkey " + combo;
        }
        Robot rb = r != null ? r : new Robot();
        AppState.isInjectingKeys = true;
        try {
            for (int c : codes) rb.keyPress(c);
            Thread.sleep(50);
            for (int i = codes.length - 1; i >= 0; i--) rb.keyRelease(codes[i]);
        } finally {
            AppState.isInjectingKeys = false;
        }
        return "hotkey " + combo;
    }

    public int keyCode(String name) {
        if (name == null) return 0;
        String n = name.toLowerCase().trim();
        switch (n) {
            case "enter": case "return":   return KeyEvent.VK_ENTER;
            case "esc": case "escape":     return KeyEvent.VK_ESCAPE;
            case "tab":                    return KeyEvent.VK_TAB;
            case "space":                  return KeyEvent.VK_SPACE;
            case "backspace": case "back": return KeyEvent.VK_BACK_SPACE;
            case "delete": case "del":     return KeyEvent.VK_DELETE;
            case "up": return KeyEvent.VK_UP;     case "down": return KeyEvent.VK_DOWN;
            case "left": return KeyEvent.VK_LEFT; case "right": return KeyEvent.VK_RIGHT;
            case "home": return KeyEvent.VK_HOME; case "end": return KeyEvent.VK_END;
            case "pageup": return KeyEvent.VK_PAGE_UP; case "pagedown": return KeyEvent.VK_PAGE_DOWN;
            case "ctrl": case "control":   return KeyEvent.VK_CONTROL;
            case "shift":                  return KeyEvent.VK_SHIFT;
            case "alt":                    return KeyEvent.VK_ALT;
            case "cmd": case "meta": case "win": case "super": return KeyEvent.VK_WINDOWS;
            case "f1": return KeyEvent.VK_F1;   case "f2": return KeyEvent.VK_F2;
            case "f3": return KeyEvent.VK_F3;   case "f4": return KeyEvent.VK_F4;
            case "f5": return KeyEvent.VK_F5;   case "f6": return KeyEvent.VK_F6;
            case "f7": return KeyEvent.VK_F7;   case "f8": return KeyEvent.VK_F8;
            case "f9": return KeyEvent.VK_F9;   case "f10": return KeyEvent.VK_F10;
            case "f11": return KeyEvent.VK_F11; case "f12": return KeyEvent.VK_F12;
            default: break;
        }
        if (n.length() == 1) {
            char c = n.charAt(0);
            if (c >= 'a' && c <= 'z') return KeyEvent.VK_A + (c - 'a');
            if (c >= '0' && c <= '9') return KeyEvent.VK_0 + (c - '0');
        }
        return 0;
    }

    public static final int VK_VOLUME_MUTE = 0xAD, VK_VOLUME_DOWN = 0xAE, VK_VOLUME_UP = 0xAF;

    public String actVolume(String dir) throws Exception {
        String d = (dir == null ? "" : dir.toLowerCase().trim());
        int c; int t = 5;
        if (d.equals("up") || d.equals("raise"))          c = VK_VOLUME_UP;
        else if (d.equals("down") || d.equals("lower"))   c = VK_VOLUME_DOWN;
        else if (d.equals("mute") || d.equals("unmute"))  { c = VK_VOLUME_MUTE; t = 1; }
        else return "unknown volume: " + d;
        Robot r = new Robot();
        for (int i = 0; i < t; i++) { r.keyPress(c); r.keyRelease(c); Thread.sleep(45); }
        return "volume " + d;
    }

    public String actScreenshot() throws Exception {
        Rectangle vb = virtualBounds();
        BufferedImage img = new Robot().createScreenCapture(vb);
        File out = new File(System.getProperty("user.home"),
                            "proton_shot_" + System.currentTimeMillis() + ".png");
        ImageIO.write(img, "png", out);
        return "screenshot: " + out.getName();
    }

    public String actLock() throws Exception {
        if (isWin())      Runtime.getRuntime().exec(new String[]{"rundll32", "user32.dll,LockWorkStation"});
        else if (isMac()) Runtime.getRuntime().exec(new String[]{"pmset","displaysleepnow"});
        else              Runtime.getRuntime().exec(new String[]{"loginctl","lock-session"});
        return "screen locked";
    }

    public TerminalRunner.ExecResult runShellViaTerminal(String cmd, boolean requireApproval) {
        String clean = cmd == null ? "" : cmd.trim();
        if (clean.isEmpty()) {
            return new TerminalRunner.ExecResult("", 0, "", "", "", 0L, false, false);
        }
        TerminalHost host = terminalHost;
        TerminalRunner.ExecResult res;
        if (host != null) {
            res = host.execute(clean, requireApproval, this::isTaskAborted);
        } else {
            File dir = workspaceDir();
            res = TerminalRunner.runShellSync(clean, dir, null, null, null, this::isTaskAborted);
        }
        lastShellResult = res;
        return res;
    }

    private static String formatShellSummary(TerminalRunner.ExecResult er) {
        if (er == null) return "done";
        if (er.skippedByApproval) return "skipped by user";
        if (er.stoppedByUser) return "stopped by user";
        String out = er.llmOutputSnippet();
        if (out.isEmpty()) return "exit code " + er.exitCode;
        if (out.length() > 400) out = out.substring(0, 400) + "...";
        return "exit " + er.exitCode + ": " + out;
    }

    public String runAgenticShellLoop(String userText, List<TerminalRunner.ExecResult> trace) {
        final int MAX_STEPS = 5;
        int stepsUsed = trace.size();
        for (int iter = 0; iter < MAX_STEPS; iter++) {
            if (isTaskAborted() || trace.isEmpty()) break;
            TerminalRunner.ExecResult latest = trace.get(trace.size() - 1);
            if (latest.stoppedByUser) {
                return "Stopped the terminal command.";
            }
            if (latest.skippedByApproval) {
                return "Skipped running `" + latest.command + "` as requested.";
            }

            StringBuilder traceStr = new StringBuilder();
            for (int i = 0; i < trace.size(); i++) {
                TerminalRunner.ExecResult r = trace.get(i);
                traceStr.append("--- COMMAND ").append(i + 1).append(" ---\n")
                        .append("cmd: ").append(r.command).append("\n")
                        .append("exitCode: ").append(r.exitCode).append("\n")
                        .append("output:\n").append(r.llmOutputSnippet().isEmpty() ? "(no output)" : r.llmOutputSnippet()).append("\n\n");
            }

            boolean canContinue = stepsUsed < MAX_STEPS;
            String sys = "You are PROTON's closed-loop shell interpreter (calm, concise, direct, 1-2 crisp sentences with zero bullet padding or 'Here is what I found:' filler).\n"
                    + "Read the command(s), exit codes, and stdout/stderr output below carefully.\n"
                    + (canContinue
                        ? "Reply with ONLY valid JSON in one of two forms:\n"
                          + "1) Final answer: {\"done\":true,\"answer\":\"<1-2 crisp sentences citing exact findings cleanly; e.g. if ollama isn't installed: 'Ollama isn't installed on this machine yet. Want me to pull it down with winget?'>\"}\n"
                          + "2) Follow-up command (remaining budget " + (MAX_STEPS - stepsUsed) + "): {\"done\":false,\"next_cmd\":\"<exact PowerShell command to run next>\"}\n"
                        : "Step budget reached. Reply with ONLY JSON: {\"done\":true,\"answer\":\"<1-2 crisp sentences summarizing what succeeded or failed>\"}");
            String usr = "USER REQUEST: " + userText + "\n\nSHELL EXECUTION LOG:\n" + traceStr;
            String msgs = "{\"role\":\"system\",\"content\":" + js(sys) + "},{\"role\":\"user\",\"content\":" + js(usr) + "}";

            try {
                String raw = completeTargets(deepTargets(), "shell-loop", msgs, 1200, 0.2);
                String j = extractJson(raw);
                if (j != null) {
                    Object parsed = jparse(j);
                    if (parsed instanceof Map) {
                        Map<?, ?> m = (Map<?, ?>) parsed;
                        boolean done = !Boolean.FALSE.equals(m.get("done"));
                        String nextCmd = m.get("next_cmd") == null ? "" : m.get("next_cmd").toString().trim();
                        if (!done && canContinue && !nextCmd.isEmpty()) {
                            stepsUsed++;
                            log("shell agentic follow-up (" + stepsUsed + "/" + MAX_STEPS + "): " + nextCmd);
                            TerminalRunner.ExecResult nextRes = runShellViaTerminal(nextCmd, true);
                            trace.add(nextRes);
                            continue;
                        }
                        Object ansObj = m.get("answer");
                        if (ansObj != null && !ansObj.toString().trim().isEmpty()
                                && !isRefusalText(ansObj.toString())) {
                            return ansObj.toString().trim();
                        }
                    }
                }
                String rescued = extractSmallModelReply(raw, lastCallUsedLocal);
                if (!rescued.isEmpty() && !isRefusalText(rescued)) return rescued;
            } catch (Throwable t) {
                log("shell-loop interpretation failed: " + shortStr(String.valueOf(t.getMessage())));
                break;
            }
            break;
        }
        TerminalRunner.ExecResult last = trace.get(trace.size() - 1);
        if (last.exitCode == 0) {
            return last.llmOutputSnippet().isEmpty() ? ("Command `" + last.command + "` completed with exit code 0.") : last.llmOutputSnippet();
        }
        return "Command `" + last.command + "` exited with code " + last.exitCode + ".";
    }

    public String actShell(String cmd) throws Exception {
        if (cmd == null || cmd.trim().isEmpty()) return "no command";
        TerminalRunner.ExecResult er = runShellViaTerminal(cmd, true);
        return formatShellSummary(er);
    }

    public static Rectangle virtualBounds() {
        if (GraphicsEnvironment.isHeadless()) return new Rectangle(0, 0, 1920, 1080);
        Rectangle r = null;
        try {
            for (GraphicsDevice gd :
                    GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
                Rectangle b = gd.getDefaultConfiguration().getBounds();
                r = (r == null) ? b : r.union(b);
            }
        } catch (Throwable ignored) {}
        if (r == null) {
            try { r = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize()); }
            catch (Throwable ignored) { r = new Rectangle(0, 0, 1920, 1080); }
        }
        return r;
    }

    public int[] parseXY(String s) {
        if (s == null) return null;
        String[] p = s.trim().split("[,\\sx]+");
        if (p.length < 2) return null;
        try { return new int[]{Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim())}; }
        catch (Exception e) { return null; }
    }

    public int[] parseDir(String s) {
        if (s == null) return null;
        String t = s.trim().toLowerCase().replaceAll("\\s+", " ");
        if (t.isEmpty()) return null;
        String[] w = t.split(" ");
        String dir = w[0];
        if ((dir.equals("mouse") || dir.equals("cursor") || dir.equals("the")
             || dir.equals("move") || dir.equals("nudge") || dir.equals("shift"))
            && w.length >= 2) dir = w[1];
        int amt = 100;
        for (String x : w) {
            try { amt = Integer.parseInt(x); break; } catch (Exception ignored) {}
        }
        switch (dir) {
            case "right": return new int[]{amt, 0};
            case "left":  return new int[]{-amt, 0};
            case "up":    return new int[]{0, -amt};
            case "down":  return new int[]{0, amt};
            case "upright": case "up-right": case "topright": case "top-right": return new int[]{amt, -amt};
            case "upleft": case "up-left": case "topleft": case "top-left": return new int[]{-amt, -amt};
            case "downright": case "down-right": case "bottomright": case "bottom-right": return new int[]{amt, amt};
            case "downleft": case "down-left": case "bottomleft": case "bottom-left": return new int[]{-amt, amt};
            default: return null;
        }
    }

    /* ============================================================
     * HUMAN-LIKE MOUSE: curved path, ease-in / ease-out, hand tremor
     * ============================================================ */
    public final java.util.Random humanRnd = new java.util.Random();

    public boolean isAborted() {
        BooleanSupplier chk = abortChecker;
        if (chk != null && chk.getAsBoolean()) return true;
        CompanionHooks h = companion;
        return h != null && h.isAborted();
    }

    public void abortCheck() throws CompanionAbort {
        if (isAborted()) throw new CompanionAbort();
    }

    /** Glides the real cursor to (tx,ty) along a slightly curved, eased path (about 0.6s - 2.8s). */
    public void humanMove(int tx, int ty) throws Exception {
        Robot r = new Robot();
        Rectangle vb = virtualBounds();
        tx = Math.max(vb.x, Math.min(vb.x + vb.width  - 1, tx));
        ty = Math.max(vb.y, Math.min(vb.y + vb.height - 1, ty));
        Point p0;
        try { p0 = MouseInfo.getPointerInfo().getLocation(); }
        catch (Throwable t) { r.mouseMove(tx, ty); return; }
        double x0 = p0.x, y0 = p0.y;
        double dx = tx - x0, dy = ty - y0;
        double dist = Math.hypot(dx, dy);
        if (dist < 3) { r.mouseMove(tx, ty); return; }

        // Fitts-style duration: longer travel = longer glide.
        double dur = 600 + 380 * (Math.log(1 + dist / 60.0) / Math.log(2));
        dur = Math.min(2800, dur) * (0.9 + humanRnd.nextDouble() * 0.25);

        double nx = -dy / dist, ny = dx / dist;                       // unit normal to the path
        double bend = (humanRnd.nextDouble() - 0.5) * Math.min(dist * 0.30, 160);
        double c1x = x0 + dx * 0.30 + nx * bend,        c1y = y0 + dy * 0.30 + ny * bend;
        double c2x = x0 + dx * 0.72 + nx * bend * 0.55, c2y = y0 + dy * 0.72 + ny * bend * 0.55;

        long t0 = System.nanoTime();
        while (true) {
            abortCheck();
            double el = (System.nanoTime() - t0) / 1e6;
            double t = Math.min(1.0, el / dur);
            double e = t * t * t * (t * (t * 6 - 15) + 10);           // slow start, slow landing
            double u = 1 - e;
            double x = u * u * u * x0 + 3 * u * u * e * c1x + 3 * u * e * e * c2x + e * e * e * tx;
            double y = u * u * u * y0 + 3 * u * u * e * c1y + 3 * u * e * e * c2y + e * e * e * ty;
            if (t < 0.85) {                                           // tiny hand tremor, none while landing
                x += (humanRnd.nextDouble() - 0.5) * 1.2;
                y += (humanRnd.nextDouble() - 0.5) * 1.2;
            }
            r.mouseMove((int) Math.round(x), (int) Math.round(y));
            if (t >= 1.0) break;
            Thread.sleep(7);
        }
        r.mouseMove(tx, ty);
        Thread.sleep(90 + humanRnd.nextInt(110));                     // settle like a real hand
    }

    /** Fast eased glide (~80-160ms) for ScreenAgent batched interactions. */
    public void humanMoveFast(Robot r, int tx, int ty) throws Exception {
        Robot rb = r != null ? r : new Robot();
        Rectangle vb = virtualBounds();
        tx = Math.max(vb.x, Math.min(vb.x + vb.width  - 1, tx));
        ty = Math.max(vb.y, Math.min(vb.y + vb.height - 1, ty));
        Point p0;
        try { p0 = MouseInfo.getPointerInfo().getLocation(); }
        catch (Throwable t) { rb.mouseMove(tx, ty); return; }
        double x0 = p0.x, y0 = p0.y;
        double dx = tx - x0, dy = ty - y0;
        double dist = Math.hypot(dx, dy);
        if (dist < 4) { rb.mouseMove(tx, ty); return; }
        int steps = Math.max(6, Math.min(14, (int) (dist / 80.0)));
        for (int i = 1; i <= steps; i++) {
            abortCheck();
            double t = (double) i / steps;
            double e = t * t * (3.0 - 2.0 * t);
            rb.mouseMove((int) Math.round(x0 + dx * e), (int) Math.round(y0 + dy * e));
            Thread.sleep(8);
        }
        rb.mouseMove(tx, ty);
        Thread.sleep(30);
    }

    /** One wheel notch at a time with uneven timing (positive = down). */
    public void smoothScroll(int notches) throws Exception {
        smoothScroll(new Robot(), notches);
    }

    public void smoothScroll(Robot r, int notches) throws Exception {
        Robot rb = r != null ? r : new Robot();
        int dir = notches < 0 ? -1 : 1;
        for (int i = 0; i < Math.abs(notches); i++) {
            abortCheck();
            rb.mouseWheel(dir);
            Thread.sleep(55 + humanRnd.nextInt(55));
        }
    }

    public String actMove(String t) throws Exception {
        if (t == null || t.trim().isEmpty()) return "no target";
        int[] a = parseXY(t);
        if (a != null) {
            Rectangle vb = virtualBounds();
            int nx = Math.max(vb.x, Math.min(vb.x + vb.width  - 1, a[0]));
            int ny = Math.max(vb.y, Math.min(vb.y + vb.height - 1, a[1]));
            humanMove(nx, ny);
            return "moved to " + nx + "," + ny;
        }
        int[] d = parseDir(t);
        if (d != null) return doMoveRel(d[0], d[1], t);
        return "invalid move: " + t;
    }

    public String actMoveRel(String t) throws Exception {
        if (t == null || t.trim().isEmpty()) return "no direction";
        int[] d = parseDir(t);
        if (d == null) return "unknown direction: " + t;
        return doMoveRel(d[0], d[1], t);
    }

    public String doMoveRel(int dx, int dy, String label) throws Exception {
        Point p;
        try { p = MouseInfo.getPointerInfo().getLocation(); }
        catch (Throwable t) { return "cannot read cursor"; }
        Rectangle vb = virtualBounds();
        int nx = Math.max(vb.x, Math.min(vb.x + vb.width  - 1, p.x + dx));
        int ny = Math.max(vb.y, Math.min(vb.y + vb.height - 1, p.y + dy));
        humanMove(nx, ny);
        return "moved " + label + "  " + p.x + "," + p.y + " -> " + nx + "," + ny;
    }

    public String actMousePos() {
        try { Point p = MouseInfo.getPointerInfo().getLocation();
              return "cursor at " + p.x + "," + p.y;
        } catch (Throwable t) { return "cursor unknown"; }
    }

    public String actClick(String which) throws Exception {
        String w = (which == null ? "left" : which.toLowerCase().trim());
        Robot r = new Robot();
        if (w.startsWith("right")) {
            r.mousePress(InputEvent.BUTTON3_DOWN_MASK); Thread.sleep(60);
            r.mouseRelease(InputEvent.BUTTON3_DOWN_MASK);
            return "right-clicked";
        }
        if (w.startsWith("mid")) {
            r.mousePress(InputEvent.BUTTON2_DOWN_MASK); Thread.sleep(60);
            r.mouseRelease(InputEvent.BUTTON2_DOWN_MASK);
            return "middle-clicked";
        }
        r.mousePress(InputEvent.BUTTON1_DOWN_MASK); Thread.sleep(60);
        r.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
        return "clicked";
    }

    public String actDoubleClick(String which) throws Exception {
        Robot r = new Robot();
        for (int i = 0; i < 2; i++) {
            r.mousePress(InputEvent.BUTTON1_DOWN_MASK); Thread.sleep(40);
            r.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
            if (i == 0) Thread.sleep(80);
        }
        return "double-clicked";
    }

    public String actRightClick(String which) throws Exception {
        Robot r = new Robot();
        r.mousePress(InputEvent.BUTTON3_DOWN_MASK); Thread.sleep(60);
        r.mouseRelease(InputEvent.BUTTON3_DOWN_MASK);
        return "right-clicked";
    }

    public String actScroll(String amount) throws Exception {
        String sc = amount == null ? "" : amount.toLowerCase(Locale.ROOT).trim();
        int a;
        try { a = Integer.parseInt(sc); }
        catch (Exception ex) {
            java.util.regex.Matcher nm = java.util.regex.Pattern.compile("-?\\d+").matcher(sc);
            boolean has = nm.find();
            int n = has ? Integer.parseInt(nm.group()) : 3;
            if (sc.contains("down")) a = Math.abs(n);
            else if (sc.contains("up")) a = -Math.abs(n);
            else a = has ? n : -3;
        }
        if (a > 30) a = 30;
        if (a < -30) a = -30;
        smoothScroll(a);
        return "scrolled " + a;
    }

    public String actClipRead() {
        String t = (uiBridge != null ? uiBridge.clipboardReadText() : "");
        if (t.isEmpty()) return "clipboard empty";
        if (t.length() > 300) t = t.substring(0, 300) + "...";
        return "clipboard: " + t.replace('\n', ' ');
    }

    /* ============================================================
     * Window awareness, close-app, plan normalization
     * ============================================================ */
    private static volatile List<String> winCache = new ArrayList<>();
    private static volatile long winCacheTime = 0L;

    /** Visible top-level windows as "process|title" (cached 2.5s unless forced). */
    public static List<String> openWindows(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - winCacheTime < 2500) return winCache;
        List<String> out = new ArrayList<>();
        try {
            Process p;
            if (isWin()) {
                p = new ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command",
                    "$ErrorActionPreference='SilentlyContinue'; Get-Process | Where-Object { $_.MainWindowHandle -ne 0 -and $_.MainWindowTitle } | ForEach-Object { $_.ProcessName + '|' + $_.MainWindowTitle }")
                    .redirectErrorStream(true).start();
            } else if (isMac()) {
                p = new ProcessBuilder("osascript", "-e",
                    "tell application \"System Events\" to get name of (processes where background only is false)")
                    .redirectErrorStream(true).start();
            } else {
                p = new ProcessBuilder("wmctrl", "-l").redirectErrorStream(true).start();
            }
            try { p.getOutputStream().close(); } catch (Throwable ignored) {}
            String raw = "";
            if (p.waitFor(5, TimeUnit.SECONDS)) raw = readStr(p.getInputStream());
            else p.destroyForcibly();
            if (isWin()) {
                for (String line : raw.split("\\r?\\n")) {
                    line = line.trim();
                    int bar = line.indexOf('|');
                    if (bar <= 0) continue;
                    String proc = line.substring(0, bar).toLowerCase(Locale.ROOT);
                    if (proc.equals("java") || proc.equals("javaw")) continue;
                    out.add(line);
                }
            } else if (isMac()) {
                for (String n : raw.trim().split(",\\s*")) if (!n.trim().isEmpty()) out.add(n.trim());
            } else {
                for (String line : raw.split("\\r?\\n")) {
                    String[] parts = line.trim().split("\\s+", 4);
                    if (parts.length == 4 && !parts[3].trim().isEmpty()) out.add(parts[3].trim());
                }
            }
        } catch (Throwable ignored) {}
        winCache = out;
        winCacheTime = System.currentTimeMillis();
        return out;
    }

    /** Names that identify an app: process-name equality or (long) title substring. */
    public static List<String> appNeedles(String name) {
        List<String> out = new ArrayList<>();
        if (name == null) return out;
        String n = name.toLowerCase(Locale.ROOT).trim()
                .replaceAll("\\s+(app|application|browser|website|web app|site)$", "");
        String c = n.replace(" ", "");
        if (c.isEmpty()) return out;
        switch (c) {
            case "vscode": case "visualstudiocode": case "code": case "vscodium":
                out.add("code"); out.add("visualstudiocode"); break;
            case "chrome": case "googlechrome":
                out.add("chrome"); break;
            case "edge": case "microsoftedge": case "msedge":
                out.add("msedge"); out.add("microsoftedge"); break;
            case "calc": case "calculator":
                out.add("calculator"); out.add("calculatorapp"); break;
            case "chat gpt": case "chatgpt":
                out.add("chatgpt"); break;
            case "bluj": case "bluej": case "bluejay":
                out.add("bluej"); break;
            default:
                out.add(c);
        }
        return out;
    }

    /** Returns the title of an open window matching the app/site name, else null. */
    public static String findOpenWindow(String name) {
        List<String> needles = appNeedles(name);
        if (needles.isEmpty()) return null;
        for (String e : openWindows(true)) {
            int bar = e.indexOf('|');
            String proc = (bar > 0 ? e.substring(0, bar) : "").toLowerCase(Locale.ROOT).replace(" ", "");
            String title = bar >= 0 ? e.substring(bar + 1) : e;
            String tl = title.toLowerCase(Locale.ROOT).replace(" ", "");
            for (String n : needles) {
                if (n.length() < 3) continue;
                if (!proc.isEmpty() && proc.equals(n)) return title;
                if (n.length() >= 5 && tl.contains(n)) return title;
            }
        }
        return null;
    }

    /** If the app is already running, bring it to front instead of launching another. */
    public String focusIfOpen(String name) {
        try {
            String title = findOpenWindow(name);
            if (title == null) return null;
            String r = actFocus(title);
            if (r != null && r.startsWith("focused")) {
                sLastApp = name == null ? "" : name;
                String g = sLastApp.toLowerCase(Locale.ROOT);
                if (g.contains("code"))         sLastWindow = "Visual Studio Code";
                else if (g.contains("chrome"))  sLastWindow = "Chrome";
                else if (g.contains("notepad")) sLastWindow = "Notepad";
                else if (g.contains("edge"))    sLastWindow = "Edge";
                else                            sLastWindow = title;
                return "already open - focused " + title;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Site title shown in the browser tab for well-known web-app root URLs. */
    public static String webTitleForUrl(String u) {
        if (u == null) return null;
        String k = u.toLowerCase(Locale.ROOT).replaceAll("^https?://(www\\.)?", "").replaceAll("/+$", "");
        switch (k) {
            case "chatgpt.com": case "chat.openai.com": return "ChatGPT";
            case "gemini.google.com": case "gemini.google.com/app": return "Gemini";
            case "claude.ai": return "Claude";
            case "copilot.microsoft.com": return "Copilot";
            case "youtube.com": return "YouTube";
            case "mail.google.com": return "Gmail";
            case "drive.google.com": return "Google Drive";
            case "docs.google.com": return "Google Docs";
            default: return null;
        }
    }

    public String actListApps() {
        List<String> w = openWindows(true);
        if (w.isEmpty()) return "no open windows detected";
        StringBuilder b = new StringBuilder("open: ");
        Set<String> seen = new LinkedHashSet<>();
        for (String e : w) {
            int bar = e.indexOf('|');
            String proc = bar > 0 ? e.substring(0, bar) : e;
            if (seen.add(proc.toLowerCase(Locale.ROOT))) {
                if (seen.size() > 1) b.append(", ");
                b.append(proc);
                if (seen.size() >= 12) break;
            }
        }
        return b.toString();
    }

    public String actCloseApp(String name) throws Exception {
        if (name == null || name.trim().isEmpty()) return "no app name";
        String t = name.trim();
        if (t.toLowerCase(Locale.ROOT).contains("proton")) return "I will not close myself";
        // Web apps (ChatGPT, Gemini...) live in a browser tab: close just that tab.
        if (wellKnownWebApp(t) != null) {
            String title = findOpenWindow(t);
            if (title != null) {
                String f = actFocus(title);
                if (f != null && f.startsWith("focused")) {
                    Thread.sleep(350);
                    actHotkey("ctrl+w");
                    return "closed tab: " + t;
                }
            }
        }
        List<String> needles = appNeedles(t);
        if (needles.isEmpty()) return "no app name";
        if (isWin()) {
            StringBuilder arr = new StringBuilder();
            for (String n : needles) {
                if (arr.length() > 0) arr.append(',');
                arr.append('\'').append(n.replace("'", "''")).append('\'');
            }
            String script =
                "$ErrorActionPreference='SilentlyContinue'\n" +
                "$needles = @(" + arr + ")\n" +
                "$skip = @('java','javaw')\n" +
                "$procs = Get-Process | Where-Object { $_.MainWindowHandle -ne 0 -and ($skip -notcontains $_.ProcessName.ToLower()) } | Where-Object {\n" +
                "  $pn = $_.ProcessName.ToLower(); $tt = $_.MainWindowTitle.ToLower().Replace(' ','')\n" +
                "  $hit = $false\n" +
                "  foreach ($n in $needles) { if ($pn -eq $n -or ($n.Length -ge 5 -and $tt.Contains($n))) { $hit = $true } }\n" +
                "  $hit }\n" +
                "if (-not $procs) { exit 1 }\n" +
                "$procs | ForEach-Object { $_.ProcessName; $null = $_.CloseMainWindow() }\n" +
                "Start-Sleep -Milliseconds 600\n" +
                "exit 0";
            Process p = new ProcessBuilder("powershell", "-NoProfile",
                    "-ExecutionPolicy", "Bypass", "-Command", "-")
                    .redirectErrorStream(true).start();
            OutputStream o = p.getOutputStream();
            o.write(script.getBytes(StandardCharsets.UTF_8));
            o.close();
            boolean done = p.waitFor(8, TimeUnit.SECONDS);
            String out = "";
            if (done) out = readStr(p.getInputStream()).replace('\r', ' ').replace('\n', ' ').trim();
            else p.destroyForcibly();
            if (done && p.exitValue() == 0) return "closed: " + out;
            return "not open: " + t;
        }
        if (isMac()) {
            String esc = t.replace("\\", "\\\\").replace("\"", "\\\"");
            Process p = new ProcessBuilder("osascript", "-e",
                    "tell application \"" + esc + "\" to quit").start();
            p.waitFor(6, TimeUnit.SECONDS);
            return "quit requested: " + t;
        }
        try { new ProcessBuilder("wmctrl", "-c", t).start().waitFor(6, TimeUnit.SECONDS); }
        catch (Throwable ignored) {}
        return "close requested: " + t;
    }

    private static boolean isBrowserName(String t) {
        if (t == null) return false;
        String c = t.toLowerCase(Locale.ROOT).replace(" ", "");
        return c.equals("chrome") || c.equals("googlechrome") || c.equals("edge")
            || c.equals("microsoftedge") || c.equals("msedge") || c.equals("firefox")
            || c.equals("brave") || c.equals("opera") || c.equals("browser")
            || c.equals("webbrowser") || c.equals("internetbrowser");
    }

    /** Cleans an LLM plan: one browser only, no duplicate opens, realistic settle waits. */
    public Plan normalizePlan(Plan p) {
        return normalizePlan(p, "");
    }

    public Plan normalizePlan(Plan p, String userText) {
        if (p == null) return null;
        if (p.steps == null) p.steps = new ArrayList<>();
        String u = userText == null ? "" : userText.trim();
        String explicitBrowser = extractExplicitBrowser(u);

        // Imperative follow-ups must act, never respond with speech-only empty steps.
        if (isImperativeFollowUp(u)) {
            boolean hasRealAction = false;
            for (Step st : p.steps) {
                String a = st.action == null ? "" : st.action.trim().toLowerCase(Locale.ROOT);
                if (!a.isEmpty() && !a.equals("chat") && !a.equals("wait")) { hasRealAction = true; break; }
            }
            if (!hasRealAction) {
                List<Step> forced = new ArrayList<>();
                String win = (sLastWindow != null && !sLastWindow.isEmpty()) ? sLastWindow
                        : (sLastApp != null && !sLastApp.isEmpty() ? sLastApp : "");
                if (!win.isEmpty()) {
                    Step fs = new Step();
                    fs.action = "focus";
                    fs.target = win;
                    fs.waitMs = 450;
                    forced.add(fs);
                }
                Step gs = new Step();
                gs.action = "gui";
                gs.target = "Click or activate the requested element on screen: " + u;
                forced.add(gs);
                p.steps = forced;
                if (p.speech == null || p.speech.trim().isEmpty() || p.speech.length() > 75) {
                    p.speech = "On it.";
                }
                return p;
            }
        }

        if (p.steps.isEmpty()) return p;
        List<Step> in = p.steps, out = new ArrayList<>();
        Set<String> opened = new HashSet<>();
        for (int i = 0; i < in.size(); i++) {
            Step st = in.get(i);
            String act = st.action == null ? "" : st.action;
            String tgt = st.target == null ? "" : st.target.trim();
            if ("openapp".equals(act)) {
                String web = wellKnownWebApp(tgt);
                if (web != null) { st.action = "openurl"; st.target = web; act = "openurl"; tgt = web; }
                else if (isBrowserName(tgt) && explicitBrowser == null) {
                    boolean urlLater = false;
                    for (int j = i + 1; j < in.size(); j++) {
                        String a = in.get(j).action;
                        if ("openurl".equals(a) || "search".equals(a) || "youtube".equals(a)) { urlLater = true; break; }
                    }
                    if (urlLater) continue; // the URL step opens the browser itself unless user explicitly named one
                }
            } else if ("openurl".equals(act)) {
                String web = wellKnownWebApp(tgt);
                if (web != null) { st.target = web; tgt = web; }
            }
            if ("openurl".equals(act) || "openapp".equals(act)) {
                String key = tgt.toLowerCase(Locale.ROOT).replaceAll("^https?://(www\\.)?", "").replaceAll("/+$", "");
                if (!opened.add(key)) continue; // same thing opened twice in one plan
            }
            out.add(st);
        }

        // Preserve explicit browser if user asked e.g. "open chrome and play X"
        if (explicitBrowser != null) {
            boolean hasBrowserOpen = false;
            boolean hasNavLater = false;
            for (Step st : out) {
                if ("openapp".equals(st.action) && isBrowserName(st.target)) hasBrowserOpen = true;
                if ("openurl".equals(st.action) || "search".equals(st.action) || "youtube".equals(st.action)) hasNavLater = true;
            }
            if (!hasBrowserOpen && hasNavLater) {
                Step bs = new Step();
                bs.action = "openapp";
                bs.target = explicitBrowser;
                bs.waitMs = 2800;
                out.add(0, bs);
            }
        }

        // Ensure multi-step media playback when user asks to play/watch on YouTube
        boolean wantsMediaPlay = u.toLowerCase(Locale.ROOT).matches(".*\\b(play|watch)\\b.*")
                && (u.toLowerCase(Locale.ROOT).contains("youtube") || explicitBrowser != null);
        if (wantsMediaPlay) {
            int mediaIdx = -1;
            String mediaQuery = "";
            boolean hasGuiAfter = false;
            for (int i = 0; i < out.size(); i++) {
                Step st = out.get(i);
                if ("youtube".equals(st.action)
                        || ("openurl".equals(st.action) && st.target != null && st.target.toLowerCase(Locale.ROOT).contains("youtube.com"))) {
                    mediaIdx = i;
                    mediaQuery = st.target == null ? "" : st.target.trim();
                } else if (mediaIdx >= 0 && ("gui".equals(st.action) || "click".equals(st.action) || "findclick".equals(st.action))) {
                    hasGuiAfter = true;
                }
            }
            if (mediaIdx >= 0 && !hasGuiAfter) {
                Step nav = out.get(mediaIdx);
                if (nav.waitMs < 2800) nav.waitMs = 2800;
                Step gs = new Step();
                gs.action = "gui";
                gs.target = "Click the first matching video thumbnail or title on YouTube to start playback"
                        + (mediaQuery.isEmpty() || mediaQuery.startsWith("http") ? "" : " for: " + mediaQuery);
                out.add(mediaIdx + 1, gs);
            }
        }

        for (int i = 0; i < out.size(); i++) {
            Step st = out.get(i);
            boolean more = i < out.size() - 1;
            String tl = st.target == null ? "" : st.target.toLowerCase(Locale.ROOT);
            long min = 0;
            switch (st.action == null ? "" : st.action) {
                case "openurl":
                    min = more ? (tl.contains("chatgpt") || tl.contains("gemini") || tl.contains("claude") ? 6500 : 3000) : 2500;
                    break;
                case "search": case "youtube": min = more ? 3000 : 2500; break;
                case "openapp": min = more ? 3000 : 2000; break;
                case "focus":   min = more ? 500 : 0; break;
                case "closeapp": min = 1200; break;
                case "type": case "press": case "hotkey": case "click": min = more ? 300 : 0; break;
                default: break;
            }
            if (st.waitMs < min) st.waitMs = min;
        }
        p.steps = out;
        return p;
    }

    public String actFocus(String title) throws Exception {
        if (title == null || title.trim().isEmpty()) return "no window";
        String t = title.trim().replace("`", "");
        if (isWin()) {
            String script =
                "$ErrorActionPreference='SilentlyContinue'\n" +
                "$sig = @\"\n" +
                "using System;\nusing System.Runtime.InteropServices;\n" +
                "public class U32 {\n" +
                "  [DllImport(\"user32.dll\")] public static extern bool SetForegroundWindow(IntPtr h);\n" +
                "  [DllImport(\"user32.dll\")] public static extern bool ShowWindow(IntPtr h, int n);\n" +
                "  [DllImport(\"user32.dll\")] public static extern bool IsIconic(IntPtr h);\n" +
                "}\n" +
                "\"@\n" +
                "Add-Type -TypeDefinition $sig -ErrorAction SilentlyContinue\n" +
                "$needle = '" + t.replace("'", "''") + "'\n" +
                "$procs = Get-Process | Where-Object { $_.MainWindowHandle -ne 0 -and $_.MainWindowTitle -like ('*' + $needle + '*') }\n" +
                "if (-not $procs) { exit 1 }\n" +
                "$p = $procs | Select-Object -First 1\n" +
                "if ([U32]::IsIconic($p.MainWindowHandle)) { [U32]::ShowWindow($p.MainWindowHandle, 9) | Out-Null }\n" +
                "[U32]::SetForegroundWindow($p.MainWindowHandle) | Out-Null\n" +
                "Start-Sleep -Milliseconds 200\n" +
                "exit 0";
            Process p = new ProcessBuilder("powershell","-NoProfile",
                    "-ExecutionPolicy","Bypass","-Command","-")
                    .redirectErrorStream(true).start();
            OutputStream o = p.getOutputStream();
            o.write(script.getBytes(StandardCharsets.UTF_8));
            o.close();
            p.waitFor(6, TimeUnit.SECONDS);
            return p.exitValue() == 0 ? "focused: " + t : "not found: " + t;
        }
        if (isMac()) {
            String esc = t.replace("\\", "\\\\").replace("\"", "\\\"");
            String script =
                "tell application \"System Events\"\n" +
                "  set names to name of every process whose background only is false\n" +
                "  repeat with n in names\n" +
                "    if n contains \"" + esc + "\" then\n" +
                "      set frontmost of process n to true\n      return\n    end if\n  end repeat\n" +
                "end tell";
            Process p = new ProcessBuilder("osascript","-e",script).start();
            p.waitFor(6, TimeUnit.SECONDS);
            return "focus requested: " + t;
        }
        try { new ProcessBuilder("wmctrl","-a",t).start().waitFor(6, TimeUnit.SECONDS); }
        catch (Throwable ignored) {}
        return "focus requested: " + t;
    }

    /* ============================================================
     * VISION QUESTIONS: Qwen looks -> reply model answers -> TTS
     * ============================================================ */
    private static final java.util.regex.Pattern VISION_RX = java.util.regex.Pattern.compile(
        "\\b(what|whats|what's)\\b.{0,30}\\b(on|in|at)\\b.{0,14}\\b(screen|display|monitor|desktop)\\b"
        + "|\\bwhat (do|can|could|did) you see\\b"
        + "|\\b(do|can|could) you (see|view)\\b"
        + "|\\bwhat am i (looking|seeing)\\b"
        + "|\\b(look|looks|looking|see|view) (at )?(my |the |this |that )?(screen|display|monitor|desktop)\\b"
        + "|\\blook at (this|that|it)\\b"
        + "|\\b(describe|explain|analy[sz]e|summari[sz]e|read|check|scan|review|identify|translate|solve)\\b.{0,24}\\b(screen|display|monitor|desktop|this page|this window|what you see)\\b"
        + "|\\bwhat does (it|this|that) say\\b"
        + "|\\bwhat('?s| is) (this|that) (on|in) (the |my )?(screen|window|page)\\b");

    public static boolean isVisionQuestion(String text) {
        if (text == null) return false;
        String n = text.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
        if (n.length() < 6) return false;
        // real desktop commands are handled by the planner, not by vision
        if (n.matches("^(please )?(open|close|quit|launch|start|click|double click|right click|type|press|search|play|go to|write|take a screenshot|screenshot|save).*"))
            return false;
        return VISION_RX.matcher(n).find();
    }

    /** Screenshot of the whole desktop as an RGB BufferedImage (scaled to maxW wide). */
    public BufferedImage screenImage(int maxW) throws Exception {
        Rectangle vb = virtualBounds();
        BufferedImage full = new Robot().createScreenCapture(vb);
        BufferedImage rgb = new BufferedImage(
                Math.min(full.getWidth(), maxW),
                Math.max(1, (int) Math.round(full.getHeight()
                        * (double) Math.min(full.getWidth(), maxW) / full.getWidth())),
                BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(full, 0, 0, rgb.getWidth(), rgb.getHeight(), null);
        g.dispose();
        return rgb;
    }

    /** Multimodal vision call across Google AI Studio (inline_data) and OpenRouter (image_url) for 1+ attachments. */
    public String visionMultiCall(Target vm, List<Attachment> imgs, String prompt, int maxTokens, double temp) throws Exception {
        if (imgs == null || imgs.isEmpty()) throw new IllegalArgumentException("no images");
        if (vm.google) {
            StringBuilder parts = new StringBuilder();
            parts.append("{\"text\":").append(js(prompt)).append("}");
            for (Attachment a : imgs) {
                String[] mime = {"image/png"};
                String b64 = a.encodeBase64ForVision(mime);
                parts.append(",{\"inline_data\":{\"mime_type\":").append(js(mime[0]))
                     .append(",\"data\":").append(js(b64)).append("}}");
            }
            String json = "{\"contents\":[{\"parts\":[" + parts + "]}],"
                        + "\"generationConfig\":{\"temperature\":" + temp + ",\"maxOutputTokens\":" + maxTokens + "}}";
            String body = googlePostRaw(vm.model, "generateContent", json, 120000);
            String d = extractGeminiText(body).trim();
            if (d.isEmpty()) throw new Exception("google vision returned empty");
            return d;
        } else {
            StringBuilder items = new StringBuilder();
            items.append("{\"type\":\"text\",\"text\":").append(js(prompt)).append("}");
            for (Attachment a : imgs) {
                String[] mime = {"image/png"};
                String b64 = a.encodeBase64ForVision(mime);
                String uri = "data:" + mime[0] + ";base64," + b64;
                items.append(",{\"type\":\"image_url\",\"image_url\":{\"url\":").append(js(uri)).append("}}");
            }
            String json = "{\"model\":" + js(vm.model) + ",\"messages\":[{\"role\":\"user\",\"content\":["
                        + items + "]}],\"temperature\":" + temp + ",\"max_tokens\":" + maxTokens + "}";
            String body = orPostJson("/chat/completions", json, 120000);
            Object content = dig(jparse(body), "choices", 0, "message", "content");
            String d = content == null ? "" : cleanComplex(content.toString());
            if (d.isEmpty()) throw new Exception("openrouter vision returned empty");
            return d;
        }
    }

    private String answerAttachedViaLocalAi(String prompt, List<Attachment> imgAtts) throws Exception {
        List<String> mimes = new ArrayList<>();
        List<String> b64s = new ArrayList<>();
        for (Attachment a : imgAtts) {
            String[] mime = {"image/png"};
            String b64 = a.encodeBase64ForVision(mime);
            mimes.add(mime[0]);
            b64s.add(b64);
        }
        return LocalAiKit.chatWithImages(prompt, mimes, b64s, 2048, 0.25, this::isTaskAborted);
    }

    public String answerFromAttachedImages(String userPrompt, List<Attachment> imgAtts) {
        String prompt = "<role>\nYou are PROTON, a sharp visual assistant analyzing an image provided by the user.\n"
                + activeRuntimeLine(visionCandidates(), null) + "\n" + activeWindowLine() + "</role>\n"
                + "<communication_style>\n"
                + "- Answer clearly, directly, and concisely (plain words, no markdown lists unless explaining code/equations).\n"
                + "- Base every detail strictly on what is visible in the attached image(s).\n"
                + "</communication_style>\n\n"
                + "USER REQUEST: " + userPrompt;
        if (LocalAiKit.isLocalOnly() || (LocalAiKit.isHybrid() && !hasKey())) {
            boolean fb = !LocalAiKit.isLocalOnly();
            try {
                lastCallUsedLocal = true;
                markLocalBadge(fb);
                String ans = answerAttachedViaLocalAi(prompt, imgAtts);
                return cleanComplex(ans);
            } catch (LocalAiKit.LocalChatException lce) {
                log("local attached image vision rejected: " + shortStr(lce.getMessage()));
                return lce.getMessage();
            } catch (Throwable t) {
                log("local attached image vision failed: " + shortStr(String.valueOf(t.getMessage())));
                return "Sorry, Local AI couldn't inspect the attached image: " + shortStr(String.valueOf(t.getMessage()));
            }
        }
        List<Target> cands = visionCandidates();
        if (cands.isEmpty()) return "Please add a Google AI Studio or OpenRouter API key (or enable Local AI) in Settings to inspect images.";
        StringBuilder errs = new StringBuilder();
        Throwable lastErr = null;
        for (Target vm : cands) {
            try {
                String ans = visionMultiCall(vm, imgAtts, prompt, 2048, 0.25);
                if (ans != null && !ans.trim().isEmpty()) {
                    lastCallUsedLocal = false;
                    markLocalBadge(false);
                    log("attached image vision (" + vm + "): " + shortStr(ans));
                    return isCodingContext(userPrompt) ? cleanComplex(ans) : cleanSpoken(ans);
                }
            } catch (Throwable t) {
                lastErr = t;
                if (vm.google) VisionModelRouter.recordFailureIfFallback(this, vm.model, t);
                String msg = String.valueOf(t.getMessage());
                errs.append(vm).append(':').append(shortStr(msg)).append(';');
                log("attached image vision " + vm + " failed: " + shortStr(msg));
            }
        }
        if (!isTaskAborted() && LocalAiKit.isHybrid() && isHybridFallbackError(lastErr) && LocalAiKit.hasUsableServer()) {
            try {
                lastCallUsedLocal = true;
                markLocalBadge(true);
                return cleanComplex(answerAttachedViaLocalAi(prompt, imgAtts));
            } catch (LocalAiKit.LocalChatException lce) {
                return lce.getMessage();
            } catch (Throwable ignored) {}
        }
        return "Sorry, I couldn't analyze the attached image right now.";
    }

    /** Multimodal vision call across Google AI Studio (inline_data) and OpenRouter (image_url). */
    public String visionCall(Target vm, BufferedImage img, String prompt, int maxTokens, double temp) throws Exception {
        BufferedImage scaled = TurboVision.scaleDownMaxWidth(img, TurboVision.MAX_VISION_WIDTH);
        byte[] jpeg = TurboVision.encodeJpeg(scaled, TurboVision.JPEG_QUALITY);
        String b64 = Base64.getEncoder().encodeToString(jpeg);
        if (vm.google) {
            String json = "{\"contents\":[{\"parts\":["
                        + "{\"text\":" + js(prompt) + "},"
                        + "{\"inline_data\":{\"mime_type\":\"image/jpeg\",\"data\":" + js(b64) + "}}]}],"
                        + "\"generationConfig\":{\"temperature\":" + temp + ",\"maxOutputTokens\":" + maxTokens + "}}";
            String body = googlePostRaw(vm.model, "generateContent", json, 120000);
            String d = extractGeminiText(body).trim();
            if (d.isEmpty()) throw new Exception("google vision returned empty");
            return d;
        } else {
            String uri = "data:image/jpeg;base64," + b64;
            String json = "{\"model\":" + js(vm.model) + ",\"messages\":[{\"role\":\"user\",\"content\":["
                        + "{\"type\":\"text\",\"text\":" + js(prompt) + "},"
                        + "{\"type\":\"image_url\",\"image_url\":{\"url\":" + js(uri) + "}}]}],"
                        + "\"temperature\":" + temp + ",\"max_tokens\":" + maxTokens + "}";
            String body = orPostJson("/chat/completions", json, 120000);
            Object content = dig(jparse(body), "choices", 0, "message", "content");
            String d = content == null ? "" : cleanComplex(content.toString());
            if (d.isEmpty()) throw new Exception("openrouter vision returned empty");
            return d;
        }
    }

    private String describeScreenViaLocalAi(BufferedImage img, String prompt) throws Exception {
        BufferedImage rgb = toRgb(img);
        ByteArrayOutputStream jb = new ByteArrayOutputStream();
        ImageIO.write(rgb, "jpg", jb);
        String b64 = Base64.getEncoder().encodeToString(jb.toByteArray());
        return LocalAiKit.chatWithImages(prompt,
                Collections.singletonList("image/jpeg"),
                Collections.singletonList(b64),
                2048, 0.2, this::isTaskAborted);
    }

    /** Step 1: the vision model describes the current screen for this question. */
    public String describeScreen(String userText) throws Exception {
        BufferedImage img = screenImage(1600);
        String prompt =
            "You are the eyes of a voice assistant. This is a screenshot of the user's computer screen right now.\n" +
            "The user asked: \"" + userText + "\"\n" +
            "Describe what you see clearly and accurately: the main app or window, the key content, and any " +
            "readable text that matters for the question. Be factual and do not guess. Max 250 words.";
        if (LocalAiKit.isLocalOnly() || (LocalAiKit.isHybrid() && !hasKey())) {
            lastCallUsedLocal = true;
            markLocalBadge(!LocalAiKit.isLocalOnly());
            return describeScreenViaLocalAi(img, prompt);
        }
        List<Target> cands = visionCandidates();
        if (cands.isEmpty()) throw new Exception("no vision model available on this key");
        StringBuilder errs = new StringBuilder();
        Throwable lastErr = null;
        for (Target vm : cands) {
            try {
                String d = visionCall(vm, img, prompt, 2048, 0.2);
                if (!d.isEmpty()) {
                    lastCallUsedLocal = false;
                    markLocalBadge(false);
                    log("vision (" + vm + "): " + shortStr(d));
                    return d;
                }
            } catch (Throwable t) {
                lastErr = t;
                if (vm.google) VisionModelRouter.recordFailureIfFallback(this, vm.model, t);
                String msg = String.valueOf(t.getMessage());
                errs.append(vm).append(':').append(shortStr(msg)).append(';');
                log("vision " + vm + " failed: " + shortStr(msg));
            }
        }
        if (!isTaskAborted() && LocalAiKit.isHybrid() && isHybridFallbackError(lastErr) && LocalAiKit.hasUsableServer()) {
            lastCallUsedLocal = true;
            markLocalBadge(true);
            return describeScreenViaLocalAi(img, prompt);
        }
        throw new Exception(errs.toString());
    }

    /** Step 2: the reply model answers using only what the vision model described. */
    public String replyFromVision(String userText, String desc) throws Exception {
        boolean complex = isComplexTask(userText);
        String sys = complex
            ? REASONING_PERSONA + "\nWHAT YOU SAW:\n" + desc
            : "You are PROTON, a voice assistant. You just looked at the user's screen. What you saw is written below.\n" +
              "Answer the user's request using it, in first person (\"I can see...\"). Never mention a vision model, " +
              "a description or an image. Your reply is spoken aloud: plain natural English, max 70 words unless the " +
              "user asked to read or list something, no markdown, no emojis, no bullet points.\n\n" +
              "WHAT YOU SAW:\n" + desc;
        StringBuilder msgs = new StringBuilder();
        msgs.append("{\"role\":\"system\",\"content\":").append(js(sys)).append("}");
        synchronized (history) {
            for (ChatMsg m : history)
                msgs.append(",{\"role\":\"").append(m.role)
                    .append("\",\"content\":").append(js(m.content)).append("}");
        }
        String out = complex
                ? cleanComplex(streamDeep(msgs.toString(), 2600, 0.6))
                : cleanSpoken(completeFast(msgs.toString(), 900, 0.6));
        if (out.isEmpty()) throw new Exception("empty reply");
        return out;
    }

    public String visionAnswer(String userText) {
        String desc;
        try {
            ensureDocked("screenshot", "");   // shrink so PROTON itself isn't in the screenshot
            skipLinger = true;
            Thread.sleep(380);
            desc = describeScreen(userText);
        } catch (LocalAiKit.LocalChatException lce) {
            if (lce.visionUnsupported) return lce.getMessage();
            log("vision error: " + lce);
            return "Sorry, Local AI couldn't inspect your screen right now.";
        } catch (Throwable t) {
            log("vision error: " + t);
            return "Sorry, I couldn't look at your screen right now.";
        }
        lastScreenDesc = desc;
        lastScreenTime = System.currentTimeMillis();
        try {
            return replyFromVision(userText, desc);
        } catch (Throwable t) {
            log("vision reply error: " + t);
            return desc.length() > 400 ? desc.substring(0, 400) : desc;
        }
    }

    private static BufferedImage toRgb(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_INT_RGB) return src;
        BufferedImage c = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = c.createGraphics(); g.drawImage(src, 0, 0, null); g.dispose();
        return c;
    }

    public static double num(Object o) { return Double.parseDouble(o.toString()); }

    /** Asks one vision model for a normalized 0-1000 box_2d, mapped into image coords. Null = not found. */
    public double[] askLocate(Target vm, BufferedImage img, String desc, String hint) throws Exception {
        BufferedImage rgb = toRgb(img);
        String prompt =
            "You are a precision UI element locator.\n" +
            "Find: \"" + desc + "\".\n" +
            (hint == null ? "" : hint + "\n") +
            "Locate the clickable element ITSELF. For a desktop, taskbar or Start-menu icon use the icon picture, " +
            "NOT the text caption underneath it. For a button, menu item or tab use the shape that holds its label.\n" +
            "Reply with ONLY JSON: {\"found\":true,\"box_2d\":[ymin,xmin,ymax,xmax]} using coordinates normalized 0-1000 " +
            "([0,0]=top-left, [1000,1000]=bottom-right of this image), or {\"found\":false}. Never output raw pixels.";
        String content = visionCall(vm, rgb, prompt, 1024, 0.08);
        String j = extractJson(content);
        if (j == null) throw new Exception("no json");
        Object o = jparse(j);
        if (!(o instanceof Map)) throw new Exception("bad json");
        Map<?, ?> m = (Map<?, ?>) o;
        Object found = m.get("found");
        if (found instanceof Boolean && !((Boolean) found)) return null;
        double[] b2 = ScreenCoords.parseBox2d(m);
        if (b2 != null) {
            int[] pt = ScreenCoords.box2dToLogical(b2[0], b2[1], b2[2], b2[3],
                new Rectangle(0, 0, rgb.getWidth(), rgb.getHeight()));
            return new double[]{pt[0], pt[1]};
        }
        Object xo = m.get("x"), yo = m.get("y");
        if (xo == null || yo == null) throw new Exception("no coords");
        double nx = num(xo), ny = num(yo);
        int[] pt = ScreenCoords.normalizedPointToLogical(nx, ny, new Rectangle(0, 0, rgb.getWidth(), rgb.getHeight()));
        return new double[]{pt[0], pt[1]};
    }

    /** Pass 2: zoom into a 2x crop around the first guess and re-measure, so the click lands on the element's true centre. */
    public int[] refineLocate(Target vm, BufferedImage full, int px, int py, String desc) throws Exception {
        int cw = Math.min(560, full.getWidth()), ch = Math.min(360, full.getHeight());
        int x0 = Math.max(0, Math.min(full.getWidth()  - cw, px - cw / 2));
        int y0 = Math.max(0, Math.min(full.getHeight() - ch, py - ch / 2));
        BufferedImage crop = full.getSubimage(x0, y0, cw, ch);
        BufferedImage up = new BufferedImage(cw * 2, ch * 2, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = up.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(crop, 0, 0, cw * 2, ch * 2, null); g.dispose();
        double[] c = askLocate(vm, up, desc, "This is a zoomed-in crop of the screen; the target is near the middle.");
        if (c == null) return null;
        int rx = x0 + (int) Math.round(c[0] / 2.0);
        int ry = y0 + (int) Math.round(c[1] / 2.0);
        if (Math.hypot(rx - px, ry - py) > 220) return null;   // disagrees wildly -> keep the first reading
        return new int[]{rx, ry};
    }

    /* ---- app memory state (see ProtonMemory) ---- */
    public volatile ProtonMemory.Fg curFg;
    public volatile String memKey;
    public volatile BufferedImage lastShot;
    public volatile Rectangle lastShotVb;
    public volatile boolean lastRecalled;
    public volatile int lastScrollNet;
    public volatile String lastMemKey = "";
    public volatile long lastMemKeyTime = 0L;

    /** Which app is being operated right now (null = Proton itself / unknown: do not learn). */
    public String resolveMemKey(ProtonMemory.Fg fg) {
        String k = "";
        if (fg != null) {
            String tl = fg.title == null ? "" : fg.title.toLowerCase(Locale.ROOT);
            if (tl.contains("proton ai")) return null;
            k = ProtonMemory.keyFor(fg.proc, fg.title);
        }
        long now = System.currentTimeMillis();
        if (k.isEmpty()) {
            if (!lastMemKey.isEmpty() && now - lastMemKeyTime < 90000) k = lastMemKey;
            else if (sLastApp != null && !sLastApp.trim().isEmpty())
                k = ProtonMemory.slug(fixAppAlias(sLastApp.trim()), 40);
        }
        if (k.isEmpty() || k.equals("x")) return null;
        lastMemKey = k; lastMemKeyTime = now;
        return k;
    }

    public String memDisplay(String key) {
        String a = sLastApp == null ? "" : fixAppAlias(sLastApp.trim());
        if (!a.isEmpty() && ProtonMemory.slug(a, 40).equals(key)) return a;
        if ("desktop".equals(key)) return "Windows Desktop";
        String b = key.replace('-', ' ');
        return b.isEmpty() ? key : Character.toUpperCase(b.charAt(0)) + b.substring(1);
    }

    public static String shortLabel(String desc) {
        if (desc == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("'([^']{2,40})'").matcher(desc);
        if (m.find()) return m.group(1);
        String t = desc.trim().replaceFirst("(?i)^the\\s+", "");
        return t.length() > 40 ? t.substring(0, 39) + "\u2026" : t;
    }

    public int[] findOnScreen(String desc) throws Exception {
        if (desc == null || desc.trim().isEmpty()) throw new Exception("no description");
        List<Target> cands = visionCandidates();
        if (cands.isEmpty()) throw new Exception("vision: no models available on this key");

        boolean toastWas = uiBridge != null && uiBridge.suspendMemoryToast();
        boolean pillWas = uiBridge != null && uiBridge.suspendActionPill();
        Rectangle vb = virtualBounds();
        BufferedImage full;
        try { full = new Robot().createScreenCapture(vb); }
        finally {
            if (pillWas && uiBridge != null) uiBridge.resumeActionPill();
            if (toastWas && uiBridge != null) uiBridge.resumeMemoryToast();
        }
        lastShot = full; lastShotVb = vb; lastRecalled = false;

        // 0) The app's own accessibility tree: exact names and rectangles (Office, browsers, Settings, desktop icons ...).
        int[] viaUia = uiaLocate(desc);
        if (viaUia != null) return viaUia;

        // 1) Do I already know this app? Check the remembered spot first (one quick zoomed look).
        String mk = memKey;
        if (mk != null && !ProtonMemory.isDynamicOrGlobalTarget(desc)) {
            try {
                ProtonMemory.Fg fg = curFg;
                Rectangle win = (fg != null && fg.rect != null) ? fg.rect : vb;
                Map<String, Object> el = ProtonMemory.recall(mk, desc, win);
                if (el != null) {
                    int[] ex = ProtonMemory.expected(el, win);
                    boolean avoided = false;
                    if (ex != null) for (int[] av : avoidPts) if (Math.hypot(ex[0] - av[0], ex[1] - av[1]) < 30) avoided = true;
                    if (ex != null && !avoided && vb.contains(ex[0], ex[1])) {
                        for (Target vm : cands) {
                            try {
                                int[] ref = refineLocate(vm, full, ex[0] - vb.x, ex[1] - vb.y, desc);
                                if (ref != null) {
                                    lastRecalled = true;
                                    log("memory hit: \"" + shortLabel(desc) + "\" in " + mk);
                                    return new int[]{ref[0] + vb.x, ref[1] + vb.y};
                                }
                                break;   // not at the remembered spot -> look at the whole screen
                            } catch (Throwable t) { /* try next model */ }
                        }
                    }
                }
            } catch (Throwable t) { log("memory recall skipped: " + shortStr(String.valueOf(t.getMessage()))); }
        }

        // 2) Full-screen look (what a person does on a new GUI).
        int maxW = 1400; BufferedImage send = full;
        if (full.getWidth() > maxW) {
            int nw = maxW;
            int nh = Math.max(1, (int) Math.round(full.getHeight() * (double) maxW / full.getWidth()));
            BufferedImage tmp = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
            Graphics2D g = tmp.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            g.drawImage(full, 0, 0, nw, nh, null); g.dispose();
            send = tmp;
        }
        double sx = (double) full.getWidth()  / send.getWidth();
        double sy = (double) full.getHeight() / send.getHeight();
        String appHint = null;
        try { appHint = ProtonMemory.hint(mk); } catch (Throwable ignored) {}
        if (!avoidPts.isEmpty()) {
            StringBuilder av = new StringBuilder("Clicking these spots did NOTHING, so the target is somewhere else: ");
            for (int[] a : avoidPts)
                av.append('(').append(Math.round((a[0] - vb.x) / sx)).append(',').append(Math.round((a[1] - vb.y) / sy)).append(") ");
            appHint = (appHint == null ? "" : appHint + " ") + av.toString().trim();
        }

        StringBuilder errs = new StringBuilder();
        for (Target vm : cands) {
            try {
                double[] c = askLocate(vm, send, desc, appHint);
                if (c == null) { errs.append(vm).append(":not found;"); continue; }
                int px = (int) Math.round(c[0] * sx);
                int py = (int) Math.round(c[1] * sy);
                try {
                    int[] ref = refineLocate(vm, full, px, py, desc);
                    if (ref != null) { px = ref[0]; py = ref[1]; }
                } catch (Throwable rt) { log("refine skipped: " + shortStr(String.valueOf(rt.getMessage()))); }
                return new int[]{px + vb.x, py + vb.y};
            } catch (Throwable t) {
                String msg = String.valueOf(t.getMessage());
                errs.append(vm).append(':').append(shortStr(msg)).append(';');
            }
        }
        throw new Exception("vision failed: " + errs);
    }

    /* ============================================================
     * SEEING THE SCREEN: change / settle detection
     * ============================================================ */
    public static List<Rectangle> ownWindowRects() {
        List<Rectangle> out = new ArrayList<>();
        try {
            for (Window w : Window.getWindows()) if (w.isShowing()) out.add(w.getBounds());
        } catch (Throwable ignored) {}
        return out;
    }

    /** Luma thumbnail (box-averaged). Proton's own windows are blanked so they never count as change. */
    public static int[] thumb(BufferedImage full, Rectangle vb, int tw, int th) {
        int w = full.getWidth(), h = full.getHeight();
        int[] px = full.getRGB(0, 0, w, h, null, 0, w);
        int[] out = new int[tw * th];
        for (int ty = 0; ty < th; ty++) {
            int y0 = ty * h / th, y1 = Math.max(y0 + 1, (ty + 1) * h / th);
            for (int tx = 0; tx < tw; tx++) {
                int x0 = tx * w / tw, x1 = Math.max(x0 + 1, (tx + 1) * w / tw);
                long sum = 0; int cnt = 0;
                for (int y = y0; y < y1; y += 2) {
                    int row = y * w;
                    for (int x = x0; x < x1; x += 2) {
                        int p = px[row + x];
                        sum += (((p >> 16) & 255) * 3 + ((p >> 8) & 255) * 6 + (p & 255)) / 10;
                        cnt++;
                    }
                }
                out[ty * tw + tx] = cnt == 0 ? 0 : (int) (sum / cnt);
            }
        }
        for (Rectangle r : ownWindowRects()) {
            int x0 = Math.max(0, (r.x - vb.x - 2) * tw / w), x1 = Math.min(tw, (r.x - vb.x + r.width + 2) * tw / w + 1);
            int y0 = Math.max(0, (r.y - vb.y - 2) * th / h), y1 = Math.min(th, (r.y - vb.y + r.height + 2) * th / h + 1);
            for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) out[y * tw + x] = 0;
        }
        return out;
    }

    public static int thumbDiff(int[] a, int[] b, int thr) {
        if (a == null || b == null || a.length != b.length) return Integer.MAX_VALUE;
        int c = 0;
        for (int i = 0; i < a.length; i++) if (Math.abs(a[i] - b[i]) > thr) c++;
        return c;
    }

    public int[] snapThumb(int tw, int th) throws Exception {
        Rectangle vb = virtualBounds();
        return thumb(new Robot().createScreenCapture(vb), vb, tw, th);
    }

    /** True once the screen stops changing (page / window finished loading). */
    public boolean waitSettled(long maxMs, long minMs) throws Exception {
        long t0 = System.currentTimeMillis();
        int[] prev = snapThumb(240, 135);
        int calm = 0;
        while (System.currentTimeMillis() - t0 < maxMs) {
            abortCheck();
            Thread.sleep(300);
            int[] cur = snapThumb(240, 135);
            int d = thumbDiff(prev, cur, 14);
            prev = cur;
            if (d <= 150) calm++; else calm = 0;
            if (calm >= 2 && System.currentTimeMillis() - t0 >= minMs) return true;
        }
        return false;
    }

    /** Waits up to maxMs for ANY visible change versus `before`. */
    public boolean waitChange(int[] before, long maxMs) throws Exception {
        long t0 = System.currentTimeMillis();
        while (true) {
            abortCheck();
            Thread.sleep(220);
            if (thumbDiff(before, snapThumb(480, 270), 14) > 2) return true;
            if (System.currentTimeMillis() - t0 >= maxMs) return false;
        }
    }

    /** After launching an app: wait via AppWaiter three-phase smart settle (12s heavy apps / 5s normal). */
    public void waitAppReady(String name) {
        try {
            AppWaiter.waitForAppLaunch(this, name);
        } catch (Throwable ignored) {}
    }

    public void mouseClick(int kind) throws Exception {   // 1 = single, 2 = double, 3 = right
        mouseClick(new Robot(), kind);
    }

    public void mouseClick(Robot r, int kind) throws Exception {   // 1 = single, 2 = double, 3 = right
        Robot rb = r != null ? r : new Robot();
        int btn = kind == 3 ? InputEvent.BUTTON3_DOWN_MASK : InputEvent.BUTTON1_DOWN_MASK;
        int n = kind == 2 ? 2 : 1;
        for (int i = 0; i < n; i++) {
            rb.mousePress(btn); Thread.sleep(40 + humanRnd.nextInt(30));
            rb.mouseRelease(btn);
            if (i + 1 < n) Thread.sleep(75 + humanRnd.nextInt(45));
        }
    }

    /* ============================================================
     * UI AUTOMATION LOOKUP
     * ============================================================ */
    public volatile UiaScanner.Scan uiaScanForLocate;
    public final List<int[]> avoidPts = new ArrayList<>();
    public static final java.util.regex.Pattern FOCUSLIKE_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(text area|text field|textbox|text box|input|search (bar|box)|editor|edit area|address bar|canvas|document|page|slide|cell|code area|source)\\b");

    public int[] uiaLocate(String desc) {
        try {
            UiaScanner.Scan sc = uiaScanForLocate;
            if (sc == null || sc.els.size() < 3) return null;
            List<UiaScanner.Cand> cs = UiaScanner.rank(sc, desc, avoidPts);
            UiaScanner.Cand c = UiaScanner.confident(cs);
            UiaScanner.El el = c == null ? null : c.e;
            if (el == null) {
                List<UiaScanner.Cand> sh = new ArrayList<>();
                for (UiaScanner.Cand x : cs) if (x.score >= 0.35 && sh.size() < 25) sh.add(x);
                if (!sh.isEmpty()) el = uiaPick(desc, sc, sh);
            }
            if (el == null) return null;
            log("uia: \"" + shortLabel(desc) + "\" -> [" + el.type + "] " + el.name);
            return new int[]{el.cx(), el.cy()};
        } catch (Throwable t) { return null; }
    }

    /** Several look-alikes: let the text model choose using the description's context. */
    public UiaScanner.El uiaPick(String desc, UiaScanner.Scan sc, List<UiaScanner.Cand> cands) throws Exception {
        Rectangle w = sc.win != null ? sc.win : virtualBounds();
        StringBuilder b = new StringBuilder();
        for (UiaScanner.Cand c : cands) {
            int px = (int) Math.round(100.0 * (c.e.cx() - w.x) / Math.max(1, w.width));
            int py = (int) Math.round(100.0 * (c.e.cy() - w.y) / Math.max(1, w.height));
            String nm = c.e.name.length() > 70 ? c.e.name.substring(0, 70) : c.e.name;
            b.append('[').append(c.e.idx).append("] ").append(c.e.type).append(" \"").append(nm)
             .append("\" at (").append(px).append("%,").append(py).append("%)\n");
        }
        String user = "Description of the target: " + desc + "\nWindow: " + sc.title + "\n\nElements (number, type, name, "
            + "position as % from the window's top-left):\n" + b
            + "\nWhich element is the target? Reply ONLY JSON {\"i\": <number>} or {\"i\": -1} if none is clearly the one.";
        String content = completeFast("{\"role\":\"user\",\"content\":" + js(user) + "}", 200, 0.0);
        if (content == null) return null;
        String j = extractJson(content);
        if (j == null) return null;
        Object o = jparse(j);
        if (!(o instanceof Map)) return null;
        Object iv = ((Map<?, ?>) o).get("i");
        if (iv == null) return null;
        int i = (int) Math.round(num(iv));
        for (UiaScanner.Cand c : cands) if (c.e.idx == i) return c.e;
        return null;
    }

    /* ============================================================
     * GUI AGENT: look -> decide -> act -> verify, repeat
     * ============================================================ */
    public static String guiSpeech(String res, String orig) {
        if (res.startsWith("done:")) {
            String t = res.substring(5).trim();
            return t.isEmpty() ? orig : t;
        }
        if (res.startsWith("failed:")) {
            String t = res.substring(7).trim();
            if (t.length() > 160) t = t.substring(0, 160);
            return "Sorry, I couldn't finish that. " + t;
        }
        return orig;
    }

    public static String sv(Object o) { return o == null ? "" : o.toString().trim(); }
    public static int iv(Object o, int d) {
        try { return o == null ? d : (int) Math.round(num(o)); } catch (Exception e) { return d; }
    }

    public String listElements(UiaScanner.Scan sc) {
        if (sc == null) return "";
        Rectangle w = sc.win != null ? sc.win : virtualBounds();
        StringBuilder b = new StringBuilder();
        Set<String> seen = new HashSet<>();
        int[] cap = {140, 50};
        for (int pass = 0; pass < 2; pass++) {
            int n = 0;
            for (UiaScanner.El e : sc.els) {
                boolean inter = UiaScanner.INTERACTIVE.contains(e.type);
                if ((pass == 0) != inter) continue;
                if (n >= cap[pass]) break;
                String nm = e.name.length() > 60 ? e.name.substring(0, 60) : e.name;
                if (!seen.add(e.type + "|" + nm + "|" + (e.r.x / 20) + "|" + (e.r.y / 20))) continue;
                int px = (int) Math.round(100.0 * (e.cx() - w.x) / Math.max(1, w.width));
                int py = (int) Math.round(100.0 * (e.cy() - w.y) / Math.max(1, w.height));
                b.append('[').append(e.idx).append("] ").append(e.type).append(" \"").append(nm)
                 .append("\" (").append(px).append(',').append(py).append(")\n");
                n++;
            }
        }
        return b.toString();
    }

    public String visionChat(Target vm, BufferedImage img, String prompt, int maxTokens) throws Exception {
        return visionCall(vm, img, prompt, maxTokens, 0.2);
    }

    public static double[] parseVisionCoords(Map<String, Object> d) {
        if (d == null) return null;
        Object raw = d.get("coords");
        if (!(raw instanceof List)) raw = d.get("xy");
        if (!(raw instanceof List)) return null;
        List<?> ls = (List<?>) raw;
        if (ls.size() < 2) return null;
        try {
            double x = num(ls.get(0));
            double y = num(ls.get(1));
            if (x < 0 || y < 0 || x > 1000 || y > 1000) return null;
            return new double[]{x, y};
        } catch (Exception e) { return null; }
    }

    public static int[] resolveNormalizedVisionPoint(double nx, double ny, Rectangle vb, BufferedImage full) {
        Rectangle r = vb != null ? vb : virtualBounds();
        double cx = Math.max(0.0, Math.min(1000.0, nx)) / 1000.0;
        double cy = Math.max(0.0, Math.min(1000.0, ny)) / 1000.0;
        int px = r.x + (int) Math.round(cx * Math.max(1, r.width - 1));
        int py = r.y + (int) Math.round(cy * Math.max(1, r.height - 1));
        try {
            GraphicsDevice[] devs = GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices();
            if (devs != null) {
                for (GraphicsDevice gd : devs) {
                    GraphicsConfiguration gc = gd.getDefaultConfiguration();
                    Rectangle db = gc.getBounds();
                    if (db.contains(px, py) && full != null && full.getWidth() > 0 && full.getHeight() > 0) {
                        java.awt.geom.AffineTransform tx = gc.getDefaultTransform();
                        double sx = tx.getScaleX(), sy = tx.getScaleY();
                        if (sx > 1.01 && Math.abs((double) full.getWidth() / Math.max(1, r.width) - sx) < 0.15) {
                            int physX = (int) Math.round(cx * Math.max(1, full.getWidth() - 1));
                            int physY = (int) Math.round(cy * Math.max(1, full.getHeight() - 1));
                            px = r.x + (int) Math.round(physX / sx);
                            py = r.y + (int) Math.round(physY / sy);
                        }
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
        px = Math.max(r.x, Math.min(r.x + Math.max(1, r.width) - 1, px));
        py = Math.max(r.y, Math.min(r.y + Math.max(1, r.height) - 1, py));
        return new int[]{px, py};
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> decideNext(String goal, List<String> hist, UiaScanner.Scan sc, BufferedImage full) throws Exception {
        List<Target> cands = visionCandidates();
        if (cands.isEmpty()) throw new Exception("no vision model available");
        StringBuilder p = new StringBuilder();
        p.append("You are the hands of a desktop assistant that operates apps with the mouse and keyboard.\n");
        p.append("GOAL: ").append(goal).append('\n');
        if (sc != null && !sc.title.isEmpty()) p.append("Foreground window: ").append(sc.title).append('\n');
        if (!hist.isEmpty()) {
            p.append("Actions already done (oldest first):\n");
            for (int i = Math.max(0, hist.size() - 8); i < hist.size(); i++) p.append(hist.get(i)).append('\n');
        }
        String els = listElements(sc);
        if (!els.isEmpty()) p.append("Clickable elements of this window: [number] Type \"name\" (x%,y% inside the window)\n").append(els);
        else p.append("No element list is available: provide target description AND normalized coords.\n");
        p.append("\nChoose exactly ONE next action. Reply with ONLY this JSON:\n");
        p.append("{\"action\":\"click|doubleclick|rightclick|type|hotkey|press|scroll|wait|done|fail\",");
        p.append("\"index\":-1,\"target\":\"\",\"coords\":[-1,-1],\"text\":\"\",\"keys\":\"\",\"amount\":0,\"why\":\"\",\"say\":\"\"}\n");
        p.append("- click / doubleclick / rightclick: put the element's [number] in index when listed, AND ALWAYS ALSO set \"target\" (short UI description) plus \"coords\":[x,y] on a normalized 0-1000 scale across the entire screenshot ([0,0]=top-left, [1000,1000]=bottom-right) as dual grounding.\n");
        p.append("- type: text = exactly what to enter at the current keyboard focus. Write real, complete content yourself. ");
        p.append("Click the right field first when focus is unclear.\n");
        p.append("- hotkey: keys like ctrl+n, ctrl+s, alt+f4.   press: one key like enter, tab, esc.\n");
        p.append("- scroll: amount > 0 scrolls down, < 0 up (notches).   wait: the app is still loading.\n");
        p.append("- done: ONLY when the screenshot shows the whole goal is finished; say = one short spoken sentence.\n");
        p.append("- fail: only when it is truly impossible; why = the reason.\n");
        p.append("- Start screens, template galleries and dialogs must be passed first (for example choose the blank option).\n");
        p.append("- NEVER repeat an action that had NO visible change; pick a different element or approach.\n");
        p.append("- Do the goal fully (for example create all requested slides) before saying done.");
        Exception last = null;
        for (Target vm : cands) {
            try {
                String raw = visionChat(vm, full, p.toString(), 700);
                String j = extractJson(raw);
                if (j == null) throw new Exception("no json");
                Object o = jparse(j);
                if (!(o instanceof Map)) throw new Exception("bad json");
                return (Map<String, Object>) o;
            } catch (Exception ex) {
                last = ex;
            }
        }
        throw last != null ? last : new Exception("no decision");
    }

    public String doGui(String goal) throws Exception {
        return ScreenAgent.run(this, goal);
    }

    public String doGuiLegacy(String goal) throws Exception {
        if (goal == null || goal.trim().isEmpty()) return "failed: no goal";
        log("gui goal: " + goal);
        List<String> hist = new ArrayList<>();
        String prevSig = ""; int same = 0;
        long t0 = System.currentTimeMillis();
        try { if (sLastApp != null && !sLastApp.isEmpty()) focusIfOpen(sLastApp); } catch (Throwable ignored) {}
        waitSettled(6000, 300);

        for (int step = 1; step <= 22; step++) {
            abortCheck();
            if (System.currentTimeMillis() - t0 > 300000) return "failed: that is taking too long";

            UiaScanner.Scan sc = null;
            try { sc = UiaScanner.scan(0); } catch (Throwable ignored) {}
            if (sc != null && sc.title.toLowerCase(Locale.ROOT).contains("proton ai")) {   // Proton itself got focus
                try { if (sLastApp != null && !sLastApp.isEmpty()) focusIfOpen(sLastApp); } catch (Throwable ignored) {}
                waitSettled(3000, 300);
                continue;
            }
            boolean tw = uiBridge != null && uiBridge.suspendMemoryToast();
            boolean pw = uiBridge != null && uiBridge.suspendActionPill();
            Rectangle vb = virtualBounds();
            BufferedImage full;
            try { full = new Robot().createScreenCapture(vb); }
            finally {
                if (pw && uiBridge != null) uiBridge.resumeActionPill();
                if (tw && uiBridge != null) uiBridge.resumeMemoryToast();
            }
            int[] before = thumb(full, vb, 480, 270);

            curFg = sc != null ? sc.toFg() : null;
            memKey = resolveMemKey(curFg);
            lastShot = full; lastShotVb = vb; lastRecalled = false; lastScrollNet = 0;

            Map<String, Object> d = decideNext(goal, hist, sc, full);
            String act = sv(d.get("action")).toLowerCase(Locale.ROOT);
            int idx = iv(d.get("index"), -1);
            String target = sv(d.get("target")), text = d.get("text") == null ? "" : d.get("text").toString();
            String keys = sv(d.get("keys")).replace(" ", ""), why = sv(d.get("why")), say = sv(d.get("say"));
            double[] visionCoords = parseVisionCoords(d);
            log("gui step " + step + ": " + act + (idx >= 0 ? " [" + idx + "]" : "") + (target.isEmpty() ? "" : " \"" + target + "\"")
                + (visionCoords != null ? " coords=[" + Math.round(visionCoords[0]) + "," + Math.round(visionCoords[1]) + "]" : "")
                + (text.isEmpty() ? "" : " text(" + text.length() + ")") + (keys.isEmpty() ? "" : " " + keys)
                + (why.isEmpty() ? "" : "  // " + why));

            if (act.equals("done")) return "done: " + (say.isEmpty() ? "All done." : say);
            if (act.equals("fail")) return "failed: " + (why.isEmpty() ? "I could not do that." : why);

            String sig = act + "|" + idx + "|" + target + "|"
                    + (visionCoords != null ? (Math.round(visionCoords[0]) + "," + Math.round(visionCoords[1])) : "")
                    + "|" + keys + "|" + (text.length() > 40 ? text.substring(0, 40) : text);
            same = sig.equals(prevSig) ? same + 1 : 0;
            prevSig = sig;
            if (same >= 2) return "failed: I kept repeating the same action without progress";

            String label;
            UiaScanner.El el = (sc != null && idx >= 0 && idx < sc.els.size()) ? sc.els.get(idx) : null;
            if (el == null && sc != null && !target.isEmpty()) {
                try {
                    List<UiaScanner.Cand> cs = UiaScanner.rank(sc, target, avoidPts);
                    UiaScanner.Cand conf = UiaScanner.confident(cs);
                    if (conf != null) el = conf.e;
                } catch (Throwable ignored) {}
            }
            try {
                switch (act) {
                    case "click": case "doubleclick": case "rightclick": {
                        int kind = act.equals("doubleclick") ? 2 : act.equals("rightclick") ? 3 : 1;
                        if (el != null) {
                            label = act + " [" + el.type + "] \"" + el.name + "\"";
                            humanMove(el.cx(), el.cy());
                            Thread.sleep(150 + humanRnd.nextInt(120));
                            mouseClick(kind);
                            log("  -> clicked (" + el.cx() + ", " + el.cy() + ") via uia");
                            learnFromLocate(act, "the '" + el.name + "' " + el.type.toLowerCase(Locale.ROOT),
                                            new int[]{el.cx(), el.cy()});
                        } else if (visionCoords != null) {
                            int[] pt = resolveNormalizedVisionPoint(visionCoords[0], visionCoords[1], vb, full);
                            label = act + " \"" + (target.isEmpty() ? "vision" : target) + "\"";
                            humanMove(pt[0], pt[1]);
                            Thread.sleep(150 + humanRnd.nextInt(120));
                            mouseClick(kind);
                            log("  -> clicked (" + pt[0] + ", " + pt[1] + ") via vision");
                            if (!target.isEmpty()) learnFromLocate(act, target, pt);
                        } else if (!target.isEmpty()) {
                            label = act + " \"" + target + "\"";
                            String r = kind == 2 ? actFindDoubleClick(target) : kind == 3 ? actFindRightClick(target) : actFindClick(target);
                            log("  -> " + (r == null ? "no result" : r));
                            if (r != null && r.startsWith("failed")) label += " (" + r + ")";
                        } else { hist.add((hist.size() + 1) + ". " + act + " without a target -> ignored"); continue; }
                        break;
                    }
                    case "type":
                        if (text.isEmpty()) { hist.add((hist.size() + 1) + ". type with no text -> ignored"); continue; }
                        actType(text);
                        label = "type " + text.length() + " characters";
                        break;
                    case "hotkey":
                        if (keys.isEmpty()) { hist.add((hist.size() + 1) + ". hotkey with no keys -> ignored"); continue; }
                        actHotkey(keys);
                        label = "hotkey " + keys;
                        break;
                    case "press":
                        if (keys.isEmpty()) keys = target.replace(" ", "");
                        actPress(keys);
                        label = "press " + keys;
                        break;
                    case "scroll": {
                        Rectangle w = (sc != null && sc.win != null) ? sc.win : vb;
                        humanMove(w.x + w.width / 2, w.y + w.height / 2);
                        int amt = Math.max(-25, Math.min(25, iv(d.get("amount"), 5)));
                        smoothScroll(amt);
                        label = "scroll " + amt;
                        break;
                    }
                    case "wait":
                        sleepAbortable(1500);
                        label = "wait";
                        break;
                    default:
                        hist.add((hist.size() + 1) + ". unknown action \"" + act + "\" -> ignored");
                        continue;
                }
            } catch (CompanionAbort ca) { throw ca; }
            catch (Exception ex) {
                hist.add((hist.size() + 1) + ". " + act + " failed: " + shortStr(String.valueOf(ex.getMessage())));
                continue;
            }

            waitSettled(7000, 350);
            boolean changed = thumbDiff(before, snapThumb(480, 270), 14) > 2;
            hist.add((hist.size() + 1) + ". " + label + (changed ? " -> screen changed" : " -> NO visible change"));
            UiaScanner.invalidate();
        }
        return "failed: I ran out of steps before finishing";
    }

    /** Vision lookup that also scrolls the window when the element is off-screen. */
    public int[] locateWithScroll(String desc) throws Exception {
        boolean uiaPoor = lastMemKey != null && !lastMemKey.isEmpty()
                && System.currentTimeMillis() - lastMemKeyTime < 90000 && UiaScanner.isPoor(lastMemKey);
        UiaScanner.Scan usc = null;
        if (!uiaPoor) { try { usc = UiaScanner.scan(0); } catch (Throwable ignored) {} }
        uiaScanForLocate = usc;
        if (usc != null) curFg = usc.toFg();
        else { try { curFg = ProtonMemory.foreground(); } catch (Throwable t) { curFg = null; } }
        memKey = resolveMemKey(curFg);
        lastScrollNet = 0;
        int h = 0;
        try { if (memKey != null) h = ProtonMemory.recallScroll(memKey, desc); } catch (Throwable ignored) {}
        if (h == 0) h = 5;
        h = Math.max(-25, Math.min(25, h));
        Exception first = null;
        int[] scrollPlan = {0, h, -2 * h};   // none, then where it was last time (default: down), then the other way
        boolean positioned = false;
        for (int i = 0; i < scrollPlan.length; i++) {
            abortCheck();
            if (scrollPlan[i] != 0) {
                if (!positioned) {
                    Rectangle vb = virtualBounds();
                    humanMove(vb.x + vb.width / 2, vb.y + vb.height / 2);   // the wheel acts under the cursor
                    positioned = true;
                }
                smoothScroll(scrollPlan[i]);
                lastScrollNet += scrollPlan[i];
                Thread.sleep(600);
                if (!uiaPoor) { UiaScanner.invalidate(); try { uiaScanForLocate = UiaScanner.scan(0); } catch (Throwable ignored) {} }
            }
            try { return findOnScreen(desc); }
            catch (Exception ex) {
                if (first == null) first = ex;
                if (!String.valueOf(ex.getMessage()).contains("not found")) break;   // network/model error: scrolling won't help
            }
        }
        throw first != null ? first : new Exception("not found");
    }

    public BufferedImage cropToWindow(BufferedImage full, Rectangle vb, Rectangle win) {
        if (win == null || vb == null) return full;
        Rectangle r = new Rectangle(win.x - vb.x, win.y - vb.y, win.width, win.height)
                .intersection(new Rectangle(0, 0, full.getWidth(), full.getHeight()));
        if (r.width < 200 || r.height < 150) return full;
        return full.getSubimage(r.x, r.y, r.width, r.height);
    }

    /** Remember what was just operated: JSON entry, marked screenshot, layout on first visit, pop-up. */
    public void learnFromLocate(String action, String desc, int[] xy) {
        try {
            String key = memKey;
            BufferedImage clean = lastShot;
            Rectangle vb = lastShotVb;
            if (key == null || clean == null || vb == null) return;
            ProtonMemory.Fg fg = curFg;
            Rectangle win = (fg != null && fg.rect != null) ? fg.rect : vb;
            BufferedImage marked = ProtonMemory.annotate(clean, xy[0] - vb.x, xy[1] - vb.y, desc);
            String display = memDisplay(key);
            ProtonMemory.Learned L = ProtonMemory.record(key, display, fg == null ? "" : fg.title, action, desc,
                    win, xy[0], xy[1], lastRecalled, lastScrollNet, marked);
            if (L == null) return;
            String lbl = shortLabel(desc);
            if (L.newApp) {
                describeLayoutAsync(key, display, cropToWindow(clean, vb, win));
                if (uiBridge != null) uiBridge.showMemoryToast("New app learned", display + " \u00B7 first look saved \u00B7 " + lbl, 0);
            } else if (L.newElement) {
                if (uiBridge != null) uiBridge.showMemoryToast("Memory updated", display + " \u00B7 learned: " + lbl, 0);
            } else if (L.moved) {
                if (uiBridge != null) uiBridge.showMemoryToast("Memory updated", display + " \u00B7 layout changed: " + lbl, 0);
            } else if (lastRecalled && ProtonMemory.firstRecallThisRun(key)) {
                if (uiBridge != null) uiBridge.showMemoryToast("Recalled from memory", display + " \u00B7 I already know this app", 1);
            }
            log("memory: " + key + (L.newApp ? " [new app]" : "") + (L.newElement ? " [new element]" : "")
                    + (L.moved ? " [moved]" : "") + (lastRecalled ? " [recalled]" : "") + " -> " + lbl);
        } catch (Throwable t) { log("memory skipped: " + shortStr(String.valueOf(t.getMessage()))); }
    }

    /** First visit: look at the whole window once and store a short description of its layout. */
    public void describeLayoutAsync(final String key, final String display, final BufferedImage img) {
        final List<Target> cands = new ArrayList<>(visionCandidates());
        Thread t = new Thread(() -> {
            try {
                BufferedImage fit = ProtonMemory.fit(img, 1200);
                String prompt = "This is a screenshot of the application window \"" + display + "\". "
                    + "In under 70 words describe its layout for an assistant that drives it with the mouse: "
                    + "menu bar items, toolbar buttons and WHERE they are (left / right / top / bottom), and the main panels. "
                    + "Plain text only, no markdown.";
                for (Target vm : cands) {
                    try {
                        String content = visionCall(vm, fit, prompt, 1024, 0.2);
                        String text = cleanSpoken(content);
                        if (text.length() < 20) continue;
                        if (text.length() > 700) text = text.substring(0, 700);
                        ProtonMemory.setField(key, "layout", text);
                        if (uiBridge != null) uiBridge.showMemoryToast("Memory updated", display + " \u00B7 UI layout learned", 0);
                        return;
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable ignored) {}
        }, "proton-mem-layout");
        t.setDaemon(true);
        t.start();
    }

    public String actFindClick(String desc) throws Exception {
        PrecisionGrounder.ClickOutcome co = PrecisionGrounder.executeFindClick(
            this, new Robot(), desc, HumanCursor.ClickType.LEFT, true);
        if (co.changed) { try { waitSettled(5000, 200); } catch (CompanionAbort ca) { throw ca; } catch (Exception ignored) {} }
        return "clicked \"" + desc + "\" at " + co.x + "," + co.y + " via " + co.source
            + (co.changed ? "" : " (no visible effect)");
    }

    public String actFindDoubleClick(String desc) throws Exception {
        PrecisionGrounder.ClickOutcome co = PrecisionGrounder.executeFindClick(
            this, new Robot(), desc, HumanCursor.ClickType.DOUBLE, false);
        try { waitSettled(5000, 200); } catch (CompanionAbort ca) { throw ca; } catch (Exception ignored) {}
        return "double-clicked \"" + desc + "\" at " + co.x + "," + co.y + " via " + co.source;
    }

    public String actFindRightClick(String desc) throws Exception {
        PrecisionGrounder.ClickOutcome co = PrecisionGrounder.executeFindClick(
            this, new Robot(), desc, HumanCursor.ClickType.RIGHT, false);
        return "right-clicked \"" + desc + "\" at " + co.x + "," + co.y + " via " + co.source;
    }

    public String actFindMove(String desc) throws Exception {
        PrecisionGrounder.ClickOutcome co = PrecisionGrounder.executeFindClick(
            this, new Robot(), desc, HumanCursor.ClickType.MOVE_ONLY, false);
        return "moved to \"" + desc + "\" at " + co.x + "," + co.y + " via " + co.source;
    }

    public byte[] synthesizeOpenRouter(String text) throws Exception {
        String json = "{\"model\":" + js(OR_TTS_MODEL) + ",\"input\":" + js(text)
                    + ",\"response_format\":\"wav\"}";
        byte[] audio = orPostBytes("/audio/speech", json, 60000);
        if (audio == null || audio.length < 44 || audio[0] == '{' || audio[0] == '[') {
            String preview = audio == null ? "null" : shortStr(new String(audio, StandardCharsets.UTF_8));
            throw new Exception("openrouter tts invalid audio: " + preview);
        }
        return audio;
    }

    private static byte[] float32ToPcm16(byte[] src, int len) {
        int usable = len - (len % 4);
        int samples = usable / 4;
        byte[] out = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            int bi = i * 4;
            float f = Float.intBitsToFloat((src[bi] & 0xFF) | ((src[bi + 1] & 0xFF) << 8)
                    | ((src[bi + 2] & 0xFF) << 16) | ((src[bi + 3] & 0xFF) << 24));
            int v = Math.round(Math.max(-1f, Math.min(1f, f)) * 32767f);
            out[i * 2] = (byte) v;
            out[i * 2 + 1] = (byte) (v >> 8);
        }
        return out;
    }

    public void produceOpenRouterTtsStream(String text, TtsStream st) throws Exception {
        String voice = openrouterVoice();
        String withInst = "{\"model\":" + js(OR_TTS_MODEL)
                        + ",\"voice\":" + js(voice)
                        + ",\"instructions\":" + js("Clear, calm, natural desktop assistant.")
                        + ",\"input\":" + js(text)
                        + ",\"response_format\":\"pcm\"}";
        String plain = "{\"model\":" + js(OR_TTS_MODEL)
                     + ",\"voice\":" + js(voice)
                     + ",\"input\":" + js(text)
                     + ",\"response_format\":\"pcm\"}";
        HttpURLConnection c = null;
        int code = 0;
        String payload = withInst;
        for (int attempt = 0; attempt < 2; attempt++) {
            c = orConn("/audio/speech", 60000);
            st.conn = c;
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) {
                o.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            code = c.getResponseCode();
            if (code == 400 && attempt == 0) {
                try { readStr(c.getErrorStream()); } catch (Throwable ignored) {}
                payload = plain;
                continue;
            }
            break;
        }
        if (code >= 400) {
            throw new ApiException("openrouter", code, readStr(c.getErrorStream()));
        }

        String contentType = c.getContentType();
        if (contentType != null && contentType.toLowerCase(Locale.ROOT).contains("json")) {
            throw new Exception("openrouter tts returned json: " + shortStr(readStr(c.getInputStream())));
        }

        float sampleRate = 24000.0f;
        int channels = 1;
        if (contentType != null) {
            java.util.regex.Matcher rm = java.util.regex.Pattern
                    .compile("(?i)(?:rate|sample_rate)\\s*=\\s*(\\d+(?:\\.\\d+)?)").matcher(contentType);
            if (rm.find()) {
                try {
                    float parsed = Float.parseFloat(rm.group(1));
                    if (parsed > 0f) sampleRate = parsed;
                } catch (NumberFormatException ignored) {}
            }
            java.util.regex.Matcher cm = java.util.regex.Pattern
                    .compile("(?i)channels\\s*=\\s*(\\d+)").matcher(contentType);
            if (cm.find()) {
                try {
                    int parsed = Integer.parseInt(cm.group(1));
                    if (parsed >= 1 && parsed <= 2) channels = parsed;
                } catch (NumberFormatException ignored) {}
            }
        }
        st.format = new AudioFormat(sampleRate, 16, channels, true, false);

        try (InputStream in = c.getInputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while (!st.closed && !speechCancelled && (n = in.read(buf)) >= 0) {
                if (n == 0) continue;
                st.hasAudio = true;
                st.queue.offer(Arrays.copyOf(buf, n));
                if (!st.ready) st.signalReady();
            }
        }
    }

    /** Google TTS 3-stage streaming chain (Primary Gemini -> Secondary Gemini Pro -> Cloud TTS). */
    public void produceGoogleTtsStream(String text, TtsStream st) throws Exception {
        Throwable lastErr = null;
        long now = System.currentTimeMillis();

        // Stage 1: Primary Gemini TTS model (e.g., gemini-2.5-flash-preview-tts)
        if (!st.closed && !speechCancelled && now >= geminiTtsBlockedUntil) {
            try {
                streamGeminiTtsModel(GEMINI_TTS, text, st);
                if (st.hasAudio) return;
            } catch (Throwable t) {
                lastErr = t;
                if (isGeminiTtsRateLimited(t)) {
                    long cd = googleTtsCooldownMs(t);
                    geminiTtsBlockedUntil = System.currentTimeMillis() + cd;
                    log("google tts primary (" + GEMINI_TTS + ") rate-limited -> switching to " + GEMINI_TTS_PRO);
                } else {
                    log("google tts primary (" + GEMINI_TTS + ") failed: " + shortStr(String.valueOf(t.getMessage())));
                }
            }
        }

        // Stage 2: Secondary Gemini TTS quota model (e.g., gemini-2.5-pro-preview-tts)
        now = System.currentTimeMillis();
        if (!st.closed && !speechCancelled && now >= geminiTtsProBlockedUntil) {
            try {
                streamGeminiTtsModel(GEMINI_TTS_PRO, text, st);
                if (st.hasAudio) return;
            } catch (Throwable t) {
                lastErr = t;
                if (isGeminiTtsRateLimited(t)) {
                    long cd = googleTtsCooldownMs(t);
                    geminiTtsProBlockedUntil = System.currentTimeMillis() + cd;
                    log("google tts secondary (" + GEMINI_TTS_PRO + ") rate-limited -> switching to Cloud TTS");
                } else {
                    log("google tts secondary (" + GEMINI_TTS_PRO + ") failed: " + shortStr(String.valueOf(t.getMessage())));
                }
            }
        }

        // Stage 3: Google Cloud TTS API (using the same Google API key if enabled)
        now = System.currentTimeMillis();
        if (!st.closed && !speechCancelled && now >= cloudTtsBlockedUntil) {
            try {
                byte[] wav = synthesizeGoogleCloudTts(text);
                byte[] pcm = stripWavToPcm(wav, st);
                if (pcm.length > 0) {
                    st.hasAudio = true;
                    st.queue.offer(pcm);
                    if (!st.ready) st.signalReady();
                    return;
                }
            } catch (Throwable t) {
                lastErr = t;
                if (isGeminiTtsRateLimited(t)) {
                    cloudTtsBlockedUntil = System.currentTimeMillis() + googleTtsCooldownMs(t);
                    log("google cloud tts rate-limited -> switching to Translate TTS");
                } else if (t instanceof ApiException && (((ApiException) t).status == 401 || ((ApiException) t).status == 403)) {
                    cloudTtsBlockedUntil = System.currentTimeMillis() + 30 * 60_000L;
                    log("google cloud tts not enabled on key -> switching to Translate TTS");
                } else {
                    log("google cloud tts failed: " + shortStr(String.valueOf(t.getMessage())));
                }
            }
        }

        throw (lastErr instanceof Exception) ? (Exception) lastErr : new Exception("google tts failed");
    }

    @SuppressWarnings("unchecked")
    public void streamGeminiTtsModel(String model, String text, TtsStream st) throws Exception {
        String withVoice = "{\"contents\":[{\"parts\":[{\"text\":" + js(text) + "}]}],"
                         + "\"generationConfig\":{\"responseModalities\":[\"AUDIO\"],"
                         + "\"speechConfig\":{\"voiceConfig\":{\"prebuiltVoiceConfig\":{\"voiceName\":"
                         + js(DEFAULT_GEMINI_VOICE) + "}}}}}";
        String plain = "{\"contents\":[{\"parts\":[{\"text\":" + js(text) + "}]}],"
                     + "\"generationConfig\":{\"responseModalities\":[\"AUDIO\"]}}";
        String url = GOOGLE_BASE + "/models/" + enc(model)
                   + ":streamGenerateContent?alt=sse&key=" + enc(googleKey);
        String body = withVoice;
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
            st.conn = c;
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(20000);
            c.setReadTimeout(60000);
            c.setRequestProperty("Content-Type", "application/json");
            c.setRequestProperty("Accept", "text/event-stream");
            try (OutputStream o = c.getOutputStream()) {
                o.write(body.getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            if (code == 400 && attempt == 0) {
                try { readStr(c.getErrorStream()); } catch (Throwable ignored) {}
                body = plain;
                continue;
            }
            if (code == 404) {
                try { readStr(c.getErrorStream()); } catch (Throwable ignored) {}
                break; // fall through to non-streaming generateContent
            }
            if (code >= 400) {
                throw new ApiException("google", code, readStr(c.getErrorStream()));
            }
            boolean parsedFirstFormat = false;
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while (!st.closed && !speechCancelled && (line = br.readLine()) != null) {
                    if (line.isEmpty() || line.startsWith(":")) continue;
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).trim();
                    if (data.isEmpty() || "[DONE]".equals(data)) continue;
                    try {
                        Object parts = dig(jparse(data), "candidates", 0, "content", "parts");
                        if (!(parts instanceof List)) continue;
                        for (Object po : (List<?>) parts) {
                            if (!(po instanceof Map)) continue;
                            Map<String, Object> pm = (Map<String, Object>) po;
                            Object inl = pm.get("inlineData");
                            if (inl == null) inl = pm.get("inline_data");
                            if (!(inl instanceof Map)) continue;
                            Map<String, Object> im = (Map<String, Object>) inl;
                            Object dataObj = im.get("data");
                            if (dataObj == null) continue;
                            String b64 = dataObj.toString().replaceAll("\\s+", "");
                            if (b64.isEmpty()) continue;
                            byte[] raw = Base64.getDecoder().decode(b64);
                            if (raw.length == 0) continue;
                            if (!parsedFirstFormat) {
                                parsedFirstFormat = true;
                                if (raw.length >= 44 && raw[0] == 'R' && raw[1] == 'I'
                                        && raw[2] == 'F' && raw[3] == 'F') {
                                    raw = stripWavToPcm(raw, st);
                                } else {
                                    int rate = 24000;
                                    Object mt = im.get("mimeType");
                                    if (mt == null) mt = im.get("mime_type");
                                    if (mt != null) {
                                        java.util.regex.Matcher rm = java.util.regex.Pattern
                                                .compile("(?i)rate=(\\d+)").matcher(mt.toString());
                                        if (rm.find()) {
                                            try { rate = Integer.parseInt(rm.group(1)); } catch (NumberFormatException ignored) {}
                                        }
                                    }
                                    st.format = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED,
                                            (float) rate, 16, 1, 2, (float) rate, false);
                                }
                            }
                            if (raw.length > 0) {
                                st.hasAudio = true;
                                st.queue.offer(raw);
                                if (!st.ready) st.signalReady();
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
            if (st.hasAudio) return;
            break;
        }
        // Fallback to non-streaming generateContent if SSE endpoint returned 404 or empty audio
        if (!st.closed && !speechCancelled) {
            byte[] wav = synthesizeGoogle(model, text);
            byte[] pcm = stripWavToPcm(wav, st);
            if (pcm.length > 0) {
                st.hasAudio = true;
                st.queue.offer(pcm);
                if (!st.ready) st.signalReady();
            }
        }
    }

    private static byte[] stripWavToPcm(byte[] w, TtsStream st) {
        if (w.length < 44 || w[0] != 'R' || w[1] != 'I' || w[2] != 'F' || w[3] != 'F') return w;
        int fmtTag = 1, ch = 1, bits = 16; long rate = 24000; int dataStart = -1; long dataLen = 0;
        int off = 12;
        while (off + 8 <= w.length) {
            String id = new String(w, off, 4, StandardCharsets.US_ASCII);
            long size = le32(w, off + 4);
            if ("fmt ".equals(id) && off + 8 + 16 <= w.length) {
                fmtTag = le16(w, off + 8);
                ch     = le16(w, off + 10);
                rate   = le32(w, off + 12);
                bits   = le16(w, off + 22);
                if (fmtTag == 0xFFFE && size >= 26 && off + 8 + 26 <= w.length) fmtTag = le16(w, off + 32);
            } else if ("data".equals(id)) {
                dataStart = off + 8;
                long avail = w.length - dataStart;
                dataLen = (size == 0 || size > avail) ? avail : size;
                break;
            }
            off += 8 + (int) Math.min(size, Integer.MAX_VALUE - 16) + (int) (size & 1);
        }
        if (dataStart < 0 || dataLen <= 0 || ch < 1 || ch > 2) return new byte[0];
        if (fmtTag == 3 && bits == 32) {
            byte[] slice = Arrays.copyOfRange(w, dataStart, dataStart + (int) dataLen);
            st.format = new AudioFormat(AudioFormat.Encoding.PCM_SIGNED, (float) rate, 16, ch, ch * 2, (float) rate, false);
            return float32ToPcm16(slice, slice.length);
        }
        int frame = ch * (bits / 8);
        st.format = new AudioFormat(bits == 8 ? AudioFormat.Encoding.PCM_UNSIGNED : AudioFormat.Encoding.PCM_SIGNED,
                (float) rate, bits, ch, frame, (float) rate, false);
        return Arrays.copyOfRange(w, dataStart, dataStart + (int) dataLen);
    }

    public byte[] synthesizeGoogle(String text) throws Exception {
        return synthesizeGoogle(GEMINI_TTS, text);
    }

    @SuppressWarnings("unchecked")
    public byte[] synthesizeGoogle(String model, String text) throws Exception {
        String withVoice = "{\"contents\":[{\"parts\":[{\"text\":" + js(text) + "}]}],"
                         + "\"generationConfig\":{\"responseModalities\":[\"AUDIO\"],"
                         + "\"speechConfig\":{\"voiceConfig\":{\"prebuiltVoiceConfig\":{\"voiceName\":"
                         + js(DEFAULT_GEMINI_VOICE) + "}}}}}";
        String plain = "{\"contents\":[{\"parts\":[{\"text\":" + js(text) + "}]}],"
                     + "\"generationConfig\":{\"responseModalities\":[\"AUDIO\"]}}";
        String res;
        try {
            res = googlePostRaw(model, "generateContent", withVoice, 60000);
        } catch (ApiException ex) {
            if (ex.status == 400) {
                res = googlePostRaw(model, "generateContent", plain, 60000);
            } else {
                throw ex;
            }
        }
        Object parts = dig(jparse(res), "candidates", 0, "content", "parts");
        if (!(parts instanceof List)) throw new Exception("google tts returned no audio parts");
        for (Object po : (List<?>) parts) {
            if (!(po instanceof Map)) continue;
            Map<String, Object> pm = (Map<String, Object>) po;
            Object inl = pm.get("inlineData");
            if (inl == null) inl = pm.get("inline_data");
            if (!(inl instanceof Map)) continue;
            Map<String, Object> im = (Map<String, Object>) inl;
            Object dataObj = im.get("data");
            if (dataObj == null) continue;
            String b64 = dataObj.toString().replaceAll("\\s+", "");
            if (b64.isEmpty()) continue;
            byte[] raw = Base64.getDecoder().decode(b64);
            if (raw.length >= 12 && raw[0] == 'R' && raw[1] == 'I' && raw[2] == 'F' && raw[3] == 'F') {
                return raw;
            }
            int rate = 24000;
            Object mt = im.get("mimeType");
            if (mt == null) mt = im.get("mime_type");
            if (mt != null) {
                java.util.regex.Matcher rm = java.util.regex.Pattern
                        .compile("(?i)rate=(\\d+)").matcher(mt.toString());
                if (rm.find()) {
                    try { rate = Integer.parseInt(rm.group(1)); } catch (NumberFormatException ignored) {}
                }
            }
            return toWav(raw, rate);
        }
        throw new Exception("google tts returned no inline audio");
    }

    /** Stage 3: Google Cloud Text-to-Speech API using the Google API key. */
    public byte[] synthesizeGoogleCloudTts(String text) throws Exception {
        String url = GOOGLE_TTS_URL + "?key=" + enc(googleKey);
        String[] voices = {"en-US-Journey-F", "en-US-Standard-C"};
        ApiException lastApi = null;
        for (String voiceName : voices) {
            String payload = "{\"input\":{\"text\":" + js(text) + "},"
                    + "\"voice\":{\"languageCode\":\"en-US\",\"name\":" + js(voiceName) + "},"
                    + "\"audioConfig\":{\"audioEncoding\":\"LINEAR16\",\"sampleRateHertz\":24000}}";
            HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setConnectTimeout(15000);
            c.setReadTimeout(30000);
            c.setRequestProperty("Content-Type", "application/json");
            try (OutputStream o = c.getOutputStream()) {
                o.write(payload.getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String body = readStr(in);
            if (code >= 400) {
                lastApi = new ApiException("google-cloud-tts", code, body);
                if (code == 400) continue;
                throw lastApi;
            }
            Object ac = dig(jparse(body), "audioContent");
            if (ac == null) throw new Exception("google cloud tts returned empty audioContent");
            byte[] raw = Base64.getDecoder().decode(ac.toString().replaceAll("\\s+", ""));
            if (raw.length >= 44 && raw[0] == 'R' && raw[1] == 'I' && raw[2] == 'F' && raw[3] == 'F') {
                return raw;
            }
            return toWav(raw, 24000);
        }
        throw lastApi != null ? lastApi : new Exception("google cloud tts failed");
    }

    /** Stage 4: Zero-quota Google Translate TTS HTTP backup. */
    public boolean speakGoogleTranslateTts(String text, Runnable onAudioStart) throws Exception {
        String clean = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        if (clean.isEmpty() || speechCancelled) return false;
        List<String> chunks = splitTtsChunks(clean, 180);
        List<byte[]> mp3Chunks = new ArrayList<>();
        for (String chunk : chunks) {
            if (speechCancelled) return false;
            String url = GTRANSLATE_TTS_URL + "?ie=UTF-8&client=tw-ob&tl=en&q=" + enc(chunk);
            HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36");
            c.setRequestProperty("Referer", "https://translate.google.com/");
            int code = c.getResponseCode();
            if (code >= 400) {
                throw new ApiException("google-translate-tts", code, readStr(c.getErrorStream()));
            }
            String ct = c.getContentType();
            if (ct != null && ct.toLowerCase(Locale.ROOT).contains("text/html")) {
                throw new Exception("google translate tts returned html");
            }
            byte[] mp3;
            try (InputStream in = c.getInputStream()) {
                mp3 = in.readAllBytes();
            }
            if (mp3.length < 256 || mp3[0] == '<' || mp3[0] == '{') {
                throw new Exception("google translate tts returned invalid audio");
            }
            mp3Chunks.add(mp3);
        }
        if (mp3Chunks.isEmpty() || speechCancelled) return false;
        if (onAudioStart != null) onAudioStart.run();
        if (isWin()) {
            return playMp3ChunksWindows(mp3Chunks);
        }
        return false;
    }

    private static List<String> splitTtsChunks(String text, int maxLen) {
        List<String> out = new ArrayList<>();
        String rest = text.trim();
        while (rest.length() > maxLen) {
            int cut = -1;
            for (int i = maxLen; i >= Math.max(40, maxLen / 2); i--) {
                char ch = rest.charAt(i - 1);
                if (ch == '.' || ch == '!' || ch == '?' || ch == ';') { cut = i; break; }
            }
            if (cut < 0) cut = rest.lastIndexOf(' ', maxLen);
            if (cut <= 0) cut = maxLen;
            out.add(rest.substring(0, cut).trim());
            rest = rest.substring(cut).trim();
        }
        if (!rest.isEmpty()) out.add(rest);
        return out;
    }

    private boolean playMp3ChunksWindows(List<byte[]> mp3Chunks) {
        List<File> temps = new ArrayList<>();
        try {
            StringBuilder pathList = new StringBuilder();
            for (int i = 0; i < mp3Chunks.size(); i++) {
                File tmp = File.createTempFile("proton_tts_" + i + "_", ".mp3");
                tmp.deleteOnExit();
                Files.write(tmp.toPath(), mp3Chunks.get(i));
                temps.add(tmp);
                if (i > 0) pathList.append("\n");
                pathList.append(tmp.getAbsolutePath());
            }
            String ps = "Add-Type -TypeDefinition @\"\n"
                    + "using System;\nusing System.Text;\nusing System.Runtime.InteropServices;\n"
                    + "public class ProtonMci {\n"
                    + "  [DllImport(\"winmm.dll\", CharSet = CharSet.Unicode)]\n"
                    + "  public static extern int mciSendString(string cmd, StringBuilder ret, int len, IntPtr cb);\n"
                    + "}\n\"@\n"
                    + "$files = [Console]::In.ReadToEnd() -split \"`n\"\n"
                    + "foreach ($f in $files) {\n"
                    + "  $p = $f.Trim(); if (-not $p) { continue }\n"
                    + "  [void][ProtonMci]::mciSendString(\"open \"\"$p\"\" type mpegvideo alias pt\", $null, 0, [IntPtr]::Zero)\n"
                    + "  [void][ProtonMci]::mciSendString(\"play pt wait\", $null, 0, [IntPtr]::Zero)\n"
                    + "  [void][ProtonMci]::mciSendString(\"close pt\", $null, 0, [IntPtr]::Zero)\n"
                    + "}\n";
            String encCmd = Base64.getEncoder().encodeToString(ps.getBytes(StandardCharsets.UTF_16LE));
            Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-WindowStyle", "Hidden", "-EncodedCommand", encCmd)
                    .redirectErrorStream(true).start();
            speechProc = p;
            try (OutputStream o = p.getOutputStream()) {
                o.write(pathList.toString().getBytes(StandardCharsets.UTF_8));
            }
            boolean done = p.waitFor(60, TimeUnit.SECONDS);
            return done && !speechCancelled && p.exitValue() == 0;
        } catch (Throwable ignored) {
            return false;
        } finally {
            speechProc = null;
            for (File f : temps) {
                try { f.delete(); } catch (Throwable ignored) {}
            }
        }
    }

    private static int le16(byte[] b, int o) { return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8); }
    private static long le32(byte[] b, int o) {
        return (b[o] & 0xFFL) | ((b[o + 1] & 0xFFL) << 8) | ((b[o + 2] & 0xFFL) << 16) | ((b[o + 3] & 0xFFL) << 24);
    }

    /** Plays a WAV by parsing the header ourselves (handles streamed/unknown data sizes and
     *  float PCM, which Java's AudioSystem/Clip rejects). Returns false if not parseable. */
    private boolean playWavRaw(byte[] w) throws Exception {
        if (w.length < 44 || w[0] != 'R' || w[1] != 'I' || w[2] != 'F' || w[3] != 'F') return false;
        int fmtTag = 1, ch = 1, bits = 16; long rate = 24000; int dataStart = -1; long dataLen = 0;
        int off = 12;
        while (off + 8 <= w.length) {
            String id = new String(w, off, 4, StandardCharsets.US_ASCII);
            long size = le32(w, off + 4);
            if (id.equals("fmt ") && off + 8 + 16 <= w.length) {
                fmtTag = le16(w, off + 8);
                ch     = le16(w, off + 10);
                rate   = le32(w, off + 12);
                bits   = le16(w, off + 22);
                if (fmtTag == 0xFFFE && size >= 26 && off + 8 + 26 <= w.length) fmtTag = le16(w, off + 32);
            } else if (id.equals("data")) {
                dataStart = off + 8;
                long avail = w.length - dataStart;
                dataLen = (size == 0 || size > avail) ? avail : size;
                break;
            }
            off += 8 + (int) Math.min(size, Integer.MAX_VALUE - 16) + (int) (size & 1);
        }
        if (dataStart < 0 || dataLen <= 0 || ch < 1 || ch > 2) return false;

        byte[] pcm; int outBits;
        if (fmtTag == 3 && bits == 32) {                       // 32-bit float -> 16-bit PCM
            int n = (int) (dataLen / 4);
            pcm = new byte[n * 2]; outBits = 16;
            for (int i = 0; i < n; i++) {
                int bi = dataStart + i * 4;
                float f = Float.intBitsToFloat((w[bi] & 0xFF) | ((w[bi + 1] & 0xFF) << 8)
                        | ((w[bi + 2] & 0xFF) << 16) | ((w[bi + 3] & 0xFF) << 24));
                int v = Math.round(Math.max(-1f, Math.min(1f, f)) * 32767f);
                pcm[i * 2] = (byte) v; pcm[i * 2 + 1] = (byte) (v >> 8);
            }
        } else if (fmtTag == 1 && (bits == 16 || bits == 8)) {
            pcm = Arrays.copyOfRange(w, dataStart, dataStart + (int) dataLen); outBits = bits;
        } else return false;

        int frame = ch * (outBits / 8);
        int usable = pcm.length - (pcm.length % frame);
        AudioFormat af = new AudioFormat(outBits == 8 ? AudioFormat.Encoding.PCM_UNSIGNED
                : AudioFormat.Encoding.PCM_SIGNED, (float) rate, outBits, ch, frame, (float) rate, false);
        SourceDataLine line = (SourceDataLine) AudioSystem.getLine(new DataLine.Info(SourceDataLine.class, af));
        line.open(af);
        activeLine = line;
        try {
            line.start();
            int pos = 0;
            while (pos < usable && !speechCancelled) {
                int n = Math.min(4096 - (4096 % frame), usable - pos);
                line.write(pcm, pos, n);
                pos += n;
            }
            if (!speechCancelled) line.drain();
        } finally {
            try { line.stop(); } catch (Throwable ignored) {}
            try { line.close(); } catch (Throwable ignored) {}
            activeLine = null;
        }
        return true;
    }

    public void playWav(byte[] wav) throws Exception {
        if (speechCancelled) return;
        if (playWavRaw(wav)) return;
        AudioInputStream in = AudioSystem.getAudioInputStream(new ByteArrayInputStream(wav));
        final Clip clip = AudioSystem.getClip();
        clip.open(in);
        activeClip = clip;
        final Object lock = new Object();
        final boolean[] done = {false};
        clip.addLineListener(ev -> {
            if (ev.getType() == LineEvent.Type.STOP) {
                synchronized (lock) { done[0] = true; lock.notifyAll(); }
            }
        });
        try {
            if (!speechCancelled) {
                clip.start();
                long deadline = System.currentTimeMillis() + 30000;
                synchronized (lock) {
                    while (!done[0] && !speechCancelled
                           && System.currentTimeMillis() < deadline) lock.wait(200);
                }
            }
        } finally {
            try { clip.stop(); } catch (Throwable ignored) {}
            try { clip.close(); } catch (Throwable ignored) {}
            try { in.close(); } catch (Throwable ignored) {}
            activeClip = null;
        }
    }

    public void speakNative(String text) {
        try {
            if (speechCancelled) return;
            if (isWin()) {
                String ps = "Add-Type -AssemblyName System.Speech; "
                          + "$s = New-Object System.Speech.Synthesis.SpeechSynthesizer; "
                          + "$t = [Console]::In.ReadToEnd(); $s.Speak($t);";
                Process p = new ProcessBuilder("powershell","-NoProfile","-Command",ps)
                        .redirectErrorStream(true).start();
                speechProc = p;
                OutputStream o = p.getOutputStream();
                o.write(text.getBytes(StandardCharsets.UTF_8)); o.close();
                p.waitFor(45, TimeUnit.SECONDS);
            } else if (isMac()) {
                Process p = new ProcessBuilder("say", text).start();
                speechProc = p;
                p.waitFor(45, TimeUnit.SECONDS);
            } else {
                for (String[] c : new String[][]{{"spd-say", text},{"espeak", text}}) {
                    try {
                        Process p = new ProcessBuilder(c).start();
                        speechProc = p;
                        p.waitFor(45, TimeUnit.SECONDS);
                        return;
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {
        } finally {
            speechProc = null;
        }
    }

    public static class App {
        public final String name, command, kind;
        public App(String n, String c, String k) { name = n; command = c; kind = k; }
        public String toString() { return name; }
    }
    public static class Match { public App app; public int score; public Match(App a, int s) { app = a; score = s; } }

    public static class AppIndex {
        public static final List<App> apps = new ArrayList<>();
        public static volatile boolean scanned = false;

        public static void scan() {
            List<App> tmp = new ArrayList<>();
            try {
                if (isWin())      scanWin(tmp);
                else if (isMac()) scanMac(tmp);
                else              scanLinux(tmp);
            } catch (Throwable ignored) {}
            Map<String, App> uniq = new LinkedHashMap<>();
            for (App a : tmp) {
                String k = norm(a.name);
                if (k.isEmpty() || uniq.containsKey(k)) continue;
                uniq.put(k, a);
            }
            List<App> sorted = new ArrayList<>(uniq.values());
            sorted.sort((x, y) -> x.name.compareToIgnoreCase(y.name));
            synchronized (apps) { apps.clear(); apps.addAll(sorted); }
            scanned = true;
            System.out.println("[proton] app index ready: " + sorted.size());
        }

        public static void scanWin(List<App> out) {
            try {
                ProcessBuilder pb = new ProcessBuilder("powershell","-NoProfile",
                        "-ExecutionPolicy","Bypass","-Command",
                        "$ErrorActionPreference='SilentlyContinue'; " +
                        "Get-StartApps | ForEach-Object { $_.Name + [char]9 + $_.AppID }");
                Process p = pb.start();
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    long dl = System.currentTimeMillis() + 12000;
                    while ((line = r.readLine()) != null && System.currentTimeMillis() < dl) {
                        int tab = line.indexOf('\t');
                        if (tab <= 0) continue;
                        String n = line.substring(0, tab).trim();
                        String id = line.substring(tab + 1).trim();
                        if (!n.isEmpty() && !id.isEmpty()) out.add(new App(n, id, "win-appid"));
                    }
                }
                p.waitFor(2, TimeUnit.SECONDS);
            } catch (Throwable ignored) {}
            String pd = System.getenv("ProgramData");
            String ad = System.getenv("APPDATA");
            if (pd != null) {
                File r = new File(pd, "Microsoft\\Windows\\Start Menu\\Programs");
                if (r.isDirectory()) walkLnk(r, out);
            }
            if (ad != null) {
                File r = new File(ad, "Microsoft\\Windows\\Start Menu\\Programs");
                if (r.isDirectory()) walkLnk(r, out);
            }
        }

        public static void walkLnk(File dir, List<App> out) {
            File[] fs = dir.listFiles(); if (fs == null) return;
            for (File f : fs) {
                if (f.isDirectory()) walkLnk(f, out);
                else if (f.getName().toLowerCase().endsWith(".lnk")) {
                    String n = f.getName().substring(0, f.getName().length() - 4).trim();
                    if (!n.isEmpty()) out.add(new App(n, f.getAbsolutePath(), "win-lnk"));
                }
            }
        }

        public static void scanMac(List<App> out) {
            File[] roots = { new File("/Applications"), new File("/System/Applications"),
                             new File(System.getProperty("user.home"), "Applications") };
            for (File r : roots) {
                File[] fs = r.listFiles(); if (fs == null) continue;
                for (File f : fs) if (f.isDirectory() && f.getName().endsWith(".app")) {
                    String n = f.getName().substring(0, f.getName().length() - 4);
                    out.add(new App(n, n, "mac-app"));
                }
            }
        }

        public static void scanLinux(List<App> out) {
            File[] roots = { new File("/usr/share/applications"),
                             new File("/usr/local/share/applications"),
                             new File(System.getProperty("user.home"), ".local/share/applications") };
            for (File r : roots) {
                File[] fs = r.listFiles(); if (fs == null) continue;
                for (File f : fs) {
                    if (!f.getName().endsWith(".desktop")) continue;
                    String name = null, exec = null;
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
                        String l; boolean in = false;
                        while ((l = br.readLine()) != null) {
                            if (l.startsWith("[")) { in = l.trim().equals("[Desktop Entry]"); continue; }
                            if (!in) continue;
                            int eq = l.indexOf('='); if (eq < 0) continue;
                            String k = l.substring(0, eq).trim();
                            String v = l.substring(eq + 1).trim();
                            if (k.equals("Name") && name == null) name = v;
                            else if (k.equals("Exec") && exec == null) exec = v;
                        }
                    } catch (Throwable ignored) {}
                    if (name == null || exec == null) continue;
                    exec = exec.replaceAll("%[a-zA-Z]", "").trim();
                    if (!name.isEmpty() && !exec.isEmpty()) out.add(new App(name, exec, "linux-desktop"));
                }
            }
        }

        public static String norm(String s) {
            if (s == null) return "";
            s = s.toLowerCase(Locale.ROOT);
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (Character.isLetterOrDigit(c)) b.append(c); else b.append(' ');
            }
            return b.toString().replaceAll("\\s+", " ").trim();
        }

        public static final Map<String, String> EXPAND = new HashMap<>();
        static {
            EXPAND.put("vs code", "visual studio code");
            EXPAND.put("vscode", "visual studio code");
            EXPAND.put("chrome", "google chrome");
            EXPAND.put("edge", "microsoft edge");
            EXPAND.put("word", "microsoft word");
            EXPAND.put("excel", "microsoft excel");
            EXPAND.put("calc", "calculator");
            EXPAND.put("terminal", "command prompt");
            EXPAND.put("cmd", "command prompt");
            EXPAND.put("chatgpt", "chatgpt");
        }

        public static int score(String q, String name) {
            String a = norm(q), b = norm(name);
            if (a.isEmpty() || b.isEmpty()) return 0;
            String ae = EXPAND.containsKey(a) ? EXPAND.get(a) : a;
            if (a.equals(b)) return 2000;
            if (ae.equals(b)) return 1900;
            if (a.length() >= 3 && b.contains(a)) return 1200 + a.length() * 3;
            if (ae.length() >= 3 && b.contains(ae)) return 1250 + ae.length() * 3;
            if (b.length() >= 4 && a.contains(b)) return 1000 + b.length() * 2;
            Set<String> ta = new HashSet<>(Arrays.asList(a.split(" ")));
            Set<String> tb = new HashSet<>(Arrays.asList(b.split(" ")));
            int common = 0; for (String t : ta) if (tb.contains(t)) common++;
            if (common > 0) return Math.max(1, 500 + common * 130
                    - Math.min(200, Math.abs(a.length() - b.length()) * 4));
            int d = lev(a, b), m = Math.max(a.length(), b.length());
            if (m >= 4 && d <= Math.max(2, m / 5)) return Math.max(50, 200 - d * 15);
            return 0;
        }

        public static int lev(String a, String b) {
            int n = a.length(), m = b.length();
            if (n == 0) return m; if (m == 0) return n;
            int[] prev = new int[m + 1], cur = new int[m + 1];
            for (int j = 0; j <= m; j++) prev[j] = j;
            for (int i = 1; i <= n; i++) {
                cur[0] = i;
                for (int j = 1; j <= m; j++) {
                    int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                    cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
                }
                int[] tmp = prev; prev = cur; cur = tmp;
            }
            return prev[m];
        }

        public static Match bestMatch(String q) {
            Match m = new Match(null, 0);
            synchronized (apps) {
                for (App a : apps) {
                    int s = score(q, a.name);
                    if (s > m.score) { m.app = a; m.score = s; }
                }
            }
            return m;
        }

        public static String launch(App a) {
            try {
                switch (a.kind) {
                    case "win-lnk":
                        Runtime.getRuntime().exec(new String[]{"cmd","/c","start","",a.command});
                        return "opening " + a.name;
                    case "win-appid":
                        Runtime.getRuntime().exec(new String[]{"explorer.exe","shell:AppsFolder\\" + a.command});
                        return "opening " + a.name;
                    case "mac-app":
                        Runtime.getRuntime().exec(new String[]{"open","-a",a.command});
                        return "opening " + a.name;
                    case "linux-desktop":
                        new ProcessBuilder("sh","-c",a.command + " >/dev/null 2>&1 &").start();
                        return "opening " + a.name;
                }
            } catch (Throwable t) { return "failed: " + t.getMessage(); }
            return "cannot launch";
        }

        public static String open(String phrase, String sentence) {
            if (phrase == null || phrase.trim().isEmpty()) return "no app name";
            phrase = phrase.trim();
            long dl = System.currentTimeMillis() + 8000;
            while (!scanned && System.currentTimeMillis() < dl) {
                try { Thread.sleep(80); } catch (InterruptedException ie) { break; }
            }
            Match m = bestMatch(phrase);
            if (m.app != null && m.score >= 700) return launch(m.app);
            try {
                if (isWin()) Runtime.getRuntime().exec(new String[]{"cmd","/c","start","",phrase});
                else if (isMac()) Runtime.getRuntime().exec(new String[]{"open","-a",phrase});
                else new ProcessBuilder("sh","-c",phrase + " >/dev/null 2>&1 &").start();
                return "opening " + phrase;
            } catch (Throwable t) { return "could not open \"" + phrase + "\""; }
        }
    }

    public static String readStr(InputStream in) throws IOException {
        return NetKit.readStr(in);
    }

    public static byte[] readBytes(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[8192]; int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        in.close();
        return b.toByteArray();
    }

    public static String shortStr(String s) {
        return AppState.shortStr(s);
    }

    public static final String UESC = "\\" + "u";

    public static String js(String s) {
        return AppState.quoteJson(s);
    }

    public static String toJson(Object val) {
        if (val == null) return "null";
        if (val instanceof Boolean || val instanceof Number) return val.toString();
        if (val instanceof String) return js((String) val);
        if (val instanceof Map) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) val).entrySet()) {
                if (e.getKey() == null) continue;
                if (!first) sb.append(',');
                first = false;
                sb.append(js(e.getKey().toString())).append(':').append(toJson(e.getValue()));
            }
            return sb.append('}').toString();
        }
        if (val instanceof Iterable) {
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            for (Object item : (Iterable<?>) val) {
                if (!first) sb.append(',');
                first = false;
                sb.append(toJson(item));
            }
            return sb.append(']').toString();
        }
        if (val.getClass().isArray()) {
            StringBuilder sb = new StringBuilder("[");
            int len = java.lang.reflect.Array.getLength(val);
            for (int i = 0; i < len; i++) {
                if (i > 0) sb.append(',');
                sb.append(toJson(java.lang.reflect.Array.get(val, i)));
            }
            return sb.append(']').toString();
        }
        return js(val.toString());
    }

    public static Object jparse(String s) { return new JP(s).parse(); }

    public static class JP {
        public final String s; int i;
        public JP(String str) { s = str; }
        public Object parse() { skip(); return value(); }
        public void skip() { while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++; }
        public Object value() {
            skip(); char c = s.charAt(i);
            if (c == '{') return object();
            if (c == '[') return array();
            if (c == '"') return string();
            if (c == 't') { i += 4; return Boolean.TRUE; }
            if (c == 'f') { i += 5; return Boolean.FALSE; }
            if (c == 'n') { i += 4; return null; }
            return number();
        }
        public Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<>();
            i++; skip();
            if (s.charAt(i) == '}') { i++; return m; }
            while (true) {
                skip(); String k = string(); skip(); i++; skip();
                m.put(k, value()); skip();
                char c = s.charAt(i++);
                if (c == '}') return m;
            }
        }
        public List<Object> array() {
            List<Object> l = new ArrayList<>();
            i++; skip();
            if (s.charAt(i) == ']') { i++; return l; }
            while (true) {
                skip(); l.add(value()); skip();
                char c = s.charAt(i++);
                if (c == ']') return l;
            }
        }
        public String string() {
            StringBuilder b = new StringBuilder();
            skip(); i++;
            while (true) {
                char c = s.charAt(i++);
                if (c == '"') return b.toString();
                if (c == '\\') {
                    char e = s.charAt(i++);
                    switch (e) {
                        case 'n': b.append('\n'); break;
                        case 't': b.append('\t'); break;
                        case 'r': b.append('\r'); break;
                        case 'b': b.append('\b'); break;
                        case 'f': b.append('\f'); break;
                        case '/': b.append('/');  break;
                        case '\\': b.append('\\'); break;
                        case '"': b.append('"');  break;
                        case 'u':
                            b.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                            i += 4; break;
                        default: b.append(e);
                    }
                } else b.append(c);
            }
        }
        public Double number() {
            skip(); int st = i;
            while (i < s.length()) {
                char c = s.charAt(i);
                if (Character.isDigit(c) || c == '-' || c == '+' || c == '.'
                        || c == 'e' || c == 'E') i++;
                else break;
            }
            return Double.valueOf(s.substring(st, i));
        }
    }

    @SuppressWarnings("unchecked")
    public static Object dig(Object o, Object... path) {
        for (Object k : path) {
            if (o == null) return null;
            if (k instanceof String) {
                if (!(o instanceof Map)) return null;
                o = ((Map<String, Object>) o).get(k);
            } else {
                if (!(o instanceof List)) return null;
                List<Object> l = (List<Object>) o;
                int idx = ((Integer) k).intValue();
                o = (idx >= 0 && idx < l.size()) ? l.get(idx) : null;
            }
        }
        return o;
    }

    public static String extractJson(String text) {
        if (text == null) return null;
        int start = text.indexOf('{');
        if (start < 0) return null;
        int depth = 0; boolean inStr = false, esc = false;
        for (int j = start; j < text.length(); j++) {
            char c = text.charAt(j);
            if (inStr) {
                if (esc) esc = false;
                else if (c == '\\') esc = true;
                else if (c == '"') inStr = false;
            } else {
                if (c == '"') inStr = true;
                else if (c == '{') depth++;
                else if (c == '}') { depth--; if (depth == 0) return text.substring(start, j + 1); }
            }
        }
        return null;
    }

    public static String extractSmallModelReply(String raw, boolean preserveFormatting) {
        if (raw == null) return "";
        String cleaned = bridgeIdeNorm(raw).replaceAll("(?s)<think>.*?</think>", "").trim();
        if (cleaned.isEmpty()) return "";
        // If a small model emitted broken JSON containing a "speech": "..." field, salvage it.
        java.util.regex.Matcher sm = java.util.regex.Pattern.compile(
                "(?is)\"speech\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)(?:\"|$)").matcher(cleaned);
        if (sm.find()) {
            String salvaged = sm.group(1)
                    .replace("\\n", "\n")
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\")
                    .trim();
            if (!salvaged.isEmpty()) return salvaged;
        }
        // Strip empty/broken trailing JSON wrapper tokens if it started with JSON.
        String stripped = cleaned;
        if (stripped.startsWith("{") && stripped.contains("\"steps\"")) {
            stripped = stripped.replaceAll("(?is),\\s*\"steps\"\\s*:.*$", "")
                               .replaceAll("[{}\\[\\]]", " ")
                               .trim();
        }
        if (preserveFormatting || stripped.contains("\n") || stripped.contains("```") || stripped.length() >= 80) {
            return cleanComplex(stripped);
        }
        String sp = cleanSpoken(stripped);
        return sp.isEmpty() ? stripped : sp;
    }

    public Plan parsePlan(String raw) {
        String j = extractJson(raw);
        if (j == null) return null;
        try {
            Object o = jparse(j);
            if (!(o instanceof Map)) return null;
            Map<?, ?> m = (Map<?, ?>) o;
            Plan p = new Plan();
            if (m.get("speech") != null) p.speech = m.get("speech").toString();
            Object memAdd = m.get("memory_add");
            if (memAdd instanceof String) {
                MemoryVault.addQuiet(null, ((String) memAdd).trim());
            } else if (memAdd instanceof Map) {
                Map<?, ?> mm = (Map<?, ?>) memAdd;
                String cat = mm.get("category") == null ? null : mm.get("category").toString();
                String cnt = mm.get("content") == null ? "" : mm.get("content").toString().trim();
                MemoryVault.addQuiet(cat, cnt);
            }
            Object st = m.get("steps");
            if (st instanceof List) {
                for (Object so : (List<?>) st) {
                    if (!(so instanceof Map)) continue;
                    Map<?, ?> sm = (Map<?, ?>) so;
                    Step s = new Step();
                    if (sm.get("action") != null) s.action = sm.get("action").toString().toLowerCase().trim();
                    Object tgtObj = sm.get("target") != null ? sm.get("target")
                            : (sm.get("arg") != null ? sm.get("arg")
                            : (sm.get("command") != null ? sm.get("command") : sm.get("cmd")));
                    if (tgtObj != null) s.target = tgtObj.toString();
                    Object w = sm.get("wait");
                    if (w instanceof Number) s.waitMs = ((Number) w).longValue();
                    if (!s.action.isEmpty()) p.steps.add(s);
                }
                if (!p.steps.isEmpty() || !p.speech.isEmpty()) return p;
            }
            Step s = new Step();
            if (m.get("action") != null) s.action = m.get("action").toString().toLowerCase().trim();
            Object rootTgt = m.get("target") != null ? m.get("target")
                    : (m.get("arg") != null ? m.get("arg")
                    : (m.get("command") != null ? m.get("command") : m.get("cmd")));
            if (rootTgt != null) s.target = rootTgt.toString();
            if (!s.action.isEmpty()) p.steps.add(s);
            return p;
        } catch (Exception e) { return null; }
    }

    public static boolean isWin() { return System.getProperty("os.name").toLowerCase().contains("win"); }
    public static boolean isMac() { return System.getProperty("os.name").toLowerCase().contains("mac"); }

    public static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, "UTF-8"); } catch (Exception e) { return ""; }
    }

    public static byte[] toWav(byte[] pcm, int sampleRate) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int dataLen = pcm.length;
        b.write("RIFF".getBytes());
        le32(b, 36 + dataLen);
        b.write("WAVE".getBytes());
        b.write("fmt ".getBytes());
        le32(b, 16); le16(b, 1); le16(b, 1);
        le32(b, sampleRate); le32(b, sampleRate * 2);
        le16(b, 2); le16(b, 16);
        b.write("data".getBytes());
        le32(b, dataLen);
        b.write(pcm);
        return b.toByteArray();
    }
    public static void le16(OutputStream o, int v) throws IOException { o.write(v & 0xFF); o.write((v >> 8) & 0xFF); }
    public static void le32(OutputStream o, int v) throws IOException {
        o.write(v & 0xFF); o.write((v >> 8) & 0xFF);
        o.write((v >> 16) & 0xFF); o.write((v >> 24) & 0xFF);
    }

    /* Kick off app scan once */
    static { new Thread(AppIndex::scan, "app-scan").start(); }
}
