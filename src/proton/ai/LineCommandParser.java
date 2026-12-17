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
public final class LineCommandParser {
    private static final String END_SENTINEL = "\u0000__END__";
    private static final Set<LineCommandParser> ACTIVE_PARSERS =
            Collections.synchronizedSet(new LinkedHashSet<>());

    public static final class ParsedCmd {
        public final String rawLine;
        public final String verb;
        public final List<String> args;
        public ParsedCmd(String rawLine, String verb, List<String> args) {
            this.rawLine = rawLine;
            this.verb = verb;
            this.args = args;
        }
        public String arg(int idx) { return (idx >= 0 && idx < args.size()) ? args.get(idx) : ""; }
        public int intArg(int idx, int def) {
            try { return Integer.parseInt(arg(idx).replace("[", "").replace("]", "").trim()); }
            catch (Throwable t) { return def; }
        }
        public double numArg(int idx, double def) {
            try { return Double.parseDouble(arg(idx).trim()); }
            catch (Throwable t) { return def; }
        }
    }

    private final Brain brain;
    private final long runEpoch;
    private final ExecutionMode mode;
    private final StringBuilder lineBuf = new StringBuilder();
    private final java.util.concurrent.BlockingQueue<String> queue = new java.util.concurrent.LinkedBlockingQueue<>();
    private final CompletableFuture<String> doneFuture = new CompletableFuture<>();
    private final Thread worker;
    private final Robot robot;

    private volatile String summaryText = "";
    private volatile String lastError = "";
    private volatile UiaBridge.UiaElement lastFoundUia = null;
    private volatile int lastFoundCdpId = 0;
    private volatile int lastFoundX = -1;
    private volatile int lastFoundY = -1;
    private volatile String lastFoundLabel = "";
    private volatile java.util.function.Consumer<String> onStepStatus;

    public LineCommandParser(Brain brain, long runEpoch, ExecutionMode mode) {
        this.brain = brain;
        this.runEpoch = runEpoch;
        this.mode = mode == null ? AppState.executionMode : mode;
        Robot rb = null;
        try { if (!GraphicsEnvironment.isHeadless()) rb = new Robot(); } catch (Throwable ignored) {}
        this.robot = rb;
        ACTIVE_PARSERS.add(this);
        this.worker = new Thread(this::drainLoop, "proton-line-exec-" + runEpoch);
        this.worker.setDaemon(true);
        this.worker.start();
    }

    public void setOnStepStatus(java.util.function.Consumer<String> cb) { this.onStepStatus = cb; }

    public static void clearAllPending() {
        List<LineCommandParser> snap;
        synchronized (ACTIVE_PARSERS) { snap = new ArrayList<>(ACTIVE_PARSERS); }
        for (LineCommandParser p : snap) {
            p.abortNow();
        }
    }

    public void abortNow() {
        queue.clear();
        queue.offer(END_SENTINEL);
        ACTIVE_PARSERS.remove(this);
        doneFuture.complete("Aborted.");
    }

    public synchronized void feed(String chunk) {
        if (chunk == null || chunk.isEmpty() || !AppState.isEpochCurrent(runEpoch)) return;
        lineBuf.append(chunk);
        int nl;
        while ((nl = lineBuf.indexOf("\n")) >= 0) {
            String line = lineBuf.substring(0, nl).trim();
            lineBuf.delete(0, nl + 1);
            enqueueCleaned(line);
        }
    }

    public synchronized void finish() {
        String rem = lineBuf.toString().trim();
        lineBuf.setLength(0);
        if (!rem.isEmpty()) enqueueCleaned(rem);
        queue.offer(END_SENTINEL);
    }

    public String awaitCompletion(long timeoutMs) {
        try {
            return doneFuture.get(Math.max(1000L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            return summaryText.isEmpty() ? (lastError.isEmpty() ? "Stopped." : lastError) : summaryText;
        } finally {
            ACTIVE_PARSERS.remove(this);
        }
    }

    private void enqueueCleaned(String raw) {
        if (raw == null || raw.isEmpty()) return;
        if (raw.startsWith("```")) return;
        String clean = raw.replaceFirst("^(?:\\d+[.)]|[-*])\\s+", "").trim();
        if (!clean.isEmpty()) queue.offer(clean);
    }

    private void drainLoop() {
        try {
            while (AppState.isEpochCurrent(runEpoch)) {
                String line = queue.take();
                if (END_SENTINEL.equals(line)) break;
                if (!AppState.isEpochCurrent(runEpoch)) break;
                boolean stop = executeLineInternal(line);
                if (stop) break;
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            lastError = String.valueOf(t.getMessage());
        } finally {
            AppState.driveInputWatchActive = false;
            ACTIVE_PARSERS.remove(this);
            String res = !summaryText.isEmpty() ? summaryText
                    : (!lastError.isEmpty() ? lastError : "Completed.");
            doneFuture.complete(res);
        }
    }

    public static ParsedCmd parseLine(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty() || s.startsWith("#") || s.startsWith("//") || s.startsWith("```")) return null;
        List<String> tokens = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuotes = false;
        char quoteChar = '"';
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inQuotes) {
                if (esc) { cur.append(c); esc = false; }
                else if (c == '\\') esc = true;
                else if (c == quoteChar) { inQuotes = false; }
                else cur.append(c);
            } else {
                if (c == '"' || c == '\'') {
                    inQuotes = true;
                    quoteChar = c;
                } else if (Character.isWhitespace(c)) {
                    if (cur.length() > 0) { tokens.add(cur.toString()); cur.setLength(0); }
                } else {
                    cur.append(c);
                }
            }
        }
        if (cur.length() > 0) tokens.add(cur.toString());
        if (tokens.isEmpty()) return null;
        String verb = tokens.get(0).toLowerCase(Locale.ROOT).replace('-', '_');
        return new ParsedCmd(s, verb, tokens.subList(1, tokens.size()));
    }

    private void emitHud(String msg) {
        if (onStepStatus != null && msg != null && !msg.isEmpty()) {
            try { onStepStatus.accept(msg); } catch (Throwable ignored) {}
        }
    }

    public boolean executeLineInternal(String rawLine) {
        if (!AppState.isEpochCurrent(runEpoch)) return true;
        ParsedCmd cmd = parseLine(rawLine);
        if (cmd == null) return false;
        if (mode == ExecutionMode.DRIVE) AppState.driveInputWatchActive = true;

        try {
            if (mode == ExecutionMode.DRIVE) AppState.checkDriveTakeover(runEpoch);
            GlobalHotkeyHook.WindowContext fg = GlobalHotkeyHook.getActiveWindowContext();
            String fgTitle = fg != null ? fg.windowTitle : "";
            String targetForSafety = cmd.args.isEmpty() ? "" : String.join(" ", cmd.args);
            if ("click_id".equals(cmd.verb)) {
                UiaBridge.UiaElement el = UiaBridge.resolveByTagOrId(cmd.arg(0));
                if (el != null && !el.name.isEmpty()) targetForSafety = el.name;
            }
            SafetyGate.Verdict sv = SafetyGate.evaluateWithDecider(brain, cmd.verb, targetForSafety, fgTitle);
            if (sv.isBlocked()) {
                lastError = sv.reason;
                emitHud(sv.reason);
                if (brain != null) brain.log("SafetyGate BLOCKED: " + sv.reason);
                return true;
            }
            if (sv.needsConfirm()) {
                emitHud("SafetyGate: " + sv.reason);
                boolean ok = SafetyGate.requestApproval(brain, sv.reason, runEpoch);
                if (!ok) {
                    lastError = "Cancelled by user (SafetyGate).";
                    emitHud("Cancelled (SafetyGate)");
                    return true;
                }
            }
            if (!AppState.isEpochCurrent(runEpoch)) return true;

            switch (cmd.verb) {
                case "find": {
                    String lbl = cmd.arg(0);
                    lastFoundLabel = lbl;
                    lastFoundUia = null;
                    lastFoundCdpId = 0;
                    lastFoundX = -1;
                    lastFoundY = -1;
                    emitHud("Finding \"" + Brain.shortLabel(lbl) + "\"...");

                    if (CdpBrowserKit.hasAttachedSession() || (fg != null && (fg.processName.toLowerCase(Locale.ROOT).contains("brave")
                            || fg.processName.toLowerCase(Locale.ROOT).contains("chrome")
                            || fg.processName.toLowerCase(Locale.ROOT).contains("msedge")))) {
                        try {
                            if (CdpBrowserKit.ensureConnected(brain)) {
                                CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                                String q = lbl.toLowerCase(Locale.ROOT);
                                for (Map.Entry<Integer, String> en : dom.labelsById.entrySet()) {
                                    if (en.getValue() != null && en.getValue().toLowerCase(Locale.ROOT).contains(q)) {
                                        lastFoundCdpId = en.getKey();
                                        lastFoundLabel = en.getValue();
                                        break;
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (lastFoundCdpId == 0) {
                        UiaBridge.UiaSnapshot snap = UiaBridge.scanActiveWindow();
                        if (snap != null && !snap.shieldBlocked) {
                            PrecisionGrounder.UiaMatch um = PrecisionGrounder.matchUia(snap, lbl);
                            if (um.el != null) {
                                lastFoundUia = um.el;
                                lastFoundX = um.el.cx;
                                lastFoundY = um.el.cy;
                                lastFoundLabel = um.el.name;
                            } else if (!um.topCandidates.isEmpty()) {
                                lastFoundUia = um.topCandidates.get(0);
                                lastFoundX = lastFoundUia.cx;
                                lastFoundY = lastFoundUia.cy;
                            }
                        }
                    }
                    return false;
                }
                case "click_id": {
                    String tag = cmd.arg(0).replace("[", "").replace("]", "");
                    UiaBridge.UiaElement el = UiaBridge.resolveByTagOrId(tag);
                    String lbl = el != null && !el.name.isEmpty() ? el.name : ("#" + tag);
                    int tx = el != null ? el.cx : (lastFoundX > 0 ? lastFoundX : 400);
                    int ty = el != null ? el.cy : (lastFoundY > 0 ? lastFoundY : 300);

                    if (mode == ExecutionMode.DRY_RUN) {
                        if (Brain.uiBridge != null) Brain.uiBridge.showDryRunPreview(tx, ty, "[DRY-RUN] Click \"" + Brain.shortLabel(lbl) + "\"");
                        emitHud("[DRY-RUN] Click \"" + Brain.shortLabel(lbl) + "\"");
                        return false;
                    }
                    if (mode == ExecutionMode.BACKGROUND) {
                        emitHud("BG Invoke \"" + Brain.shortLabel(lbl) + "\"");
                        if (UiaBridge.invokeElement(tag)) {
                            if ((Brain.uiBridge != null && Brain.uiBridge.isTargetRingEnabled()) && el != null) {
                                if (Brain.uiBridge != null) Brain.uiBridge.flashBeforeClick(el.cx, el.cy, LockSource.UIA_OCR, "Invoked \"" + Brain.shortLabel(lbl) + "\"");
                            }
                            waitAfterNavigationBarrier(fgTitle);
                            return false;
                        }
                        if (!AppState.allowDriveFallback || el == null) {
                            lastError = "No UIA InvokePattern for [" + tag + "] and Drive fallback disabled.";
                            return false;
                        }
                    }
                    if (el != null && robot != null) {
                        HumanCursor.moveAndClick(robot, el.cx, el.cy, HumanCursor.ClickType.LEFT,
                                () -> !AppState.isEpochCurrent(runEpoch), LockSource.UIA_OCR,
                                "Clicking \"" + Brain.shortLabel(lbl) + "\"");
                        waitAfterNavigationBarrier(fgTitle);
                    }
                    return false;
                }
                case "cdp_click": {
                    int cid = cmd.intArg(0, lastFoundCdpId);
                    if (cid <= 0) return false;
                    if (mode == ExecutionMode.DRY_RUN) {
                        Rectangle scr = ScreenCoords.primaryLogicalBounds();
                        if (Brain.uiBridge != null) Brain.uiBridge.showDryRunPreview(scr.x + scr.width / 2, scr.y + scr.height / 2, "[DRY-RUN] CDP Click #" + cid);
                        emitHud("[DRY-RUN] CDP Click #" + cid);
                        return false;
                    }
                    emitHud("CDP Click #" + cid);
                    if (CdpBrowserKit.ensureConnected(brain)) {
                        CdpBrowserKit.click(cid);
                        ScreenStreamKit.notifyActionSettled();
                    }
                    return false;
                }
                case "cdp_type": {
                    int cid = cmd.intArg(0, lastFoundCdpId);
                    String txt = cmd.args.size() >= 2 ? cmd.arg(1) : cmd.arg(0);
                    if (mode == ExecutionMode.DRY_RUN) {
                        Rectangle scr = ScreenCoords.primaryLogicalBounds();
                        if (Brain.uiBridge != null) Brain.uiBridge.showDryRunPreview(scr.x + scr.width / 2, scr.y + scr.height / 2, "[DRY-RUN] Type \"" + Brain.shortLabel(txt) + "\"");
                        emitHud("[DRY-RUN] Type \"" + Brain.shortLabel(txt) + "\"");
                        return false;
                    }
                    if (cid > 0 && CdpBrowserKit.ensureConnected(brain)) {
                        emitHud("CDP Type \"" + Brain.shortLabel(txt) + "\"");
                        CdpBrowserKit.type(cid, txt, false);
                        ScreenStreamKit.notifyActionSettled();
                    }
                    return false;
                }
                case "cdp_nav": {
                    String url = cmd.arg(0);
                    if (url.isEmpty()) return false;
                    if (mode == ExecutionMode.DRY_RUN) {
                        Rectangle scr = ScreenCoords.primaryLogicalBounds();
                        if (Brain.uiBridge != null) Brain.uiBridge.showDryRunPreview(scr.x + scr.width / 2, scr.y + 80, "[DRY-RUN] Navigate " + Brain.shortLabel(url));
                        emitHud("[DRY-RUN] Navigate " + Brain.shortLabel(url));
                        return false;
                    }
                    emitHud("Navigating to " + Brain.shortLabel(url));
                    if (CdpBrowserKit.ensureConnected(brain)) {
                        CdpBrowserKit.navigate(url);
                        ScreenStreamKit.notifyActionSettled();
                    } else if (brain != null) {
                        brain.actOpenUrl(url);
                        ScreenStreamKit.notifyActionSettled();
                    }
                    return false;
                }
                case "click":
                case "double_click":
                case "right_click": {
                    double nx = cmd.numArg(0, 500.0);
                    double ny = cmd.numArg(1, 500.0);
                    int[] pt = ScreenCoords.normalized999ToLogical(nx, ny, Brain.virtualBounds());
                    HumanCursor.ClickType ctype = "double_click".equals(cmd.verb) ? HumanCursor.ClickType.DOUBLE
                            : ("right_click".equals(cmd.verb) ? HumanCursor.ClickType.RIGHT : HumanCursor.ClickType.LEFT);
                    if (mode == ExecutionMode.DRY_RUN) {
                        if (Brain.uiBridge != null) Brain.uiBridge.showDryRunPreview(pt[0], pt[1], "[DRY-RUN] " + cmd.verb + " (" + pt[0] + "," + pt[1] + ")");
                        emitHud("[DRY-RUN] " + cmd.verb);
                        return false;
                    }
                    if (mode == ExecutionMode.BACKGROUND && lastFoundUia != null && ctype == HumanCursor.ClickType.LEFT) {
                        if (UiaBridge.invokeElement(lastFoundUia.tag)) {
                            waitAfterNavigationBarrier(fgTitle);
                            return false;
                        }
                    }
                    if (mode == ExecutionMode.BACKGROUND && !AppState.allowDriveFallback) {
                        lastError = "Background mode blocked physical mouse click.";
                        return false;
                    }
                    if (robot != null) {
                        HumanCursor.moveAndClick(robot, pt[0], pt[1], ctype,
                                () -> !AppState.isEpochCurrent(runEpoch), LockSource.NATIVE_VISION,
                                "Clicking (" + pt[0] + "," + pt[1] + ")");
                        waitAfterNavigationBarrier(fgTitle);
                    }
                    return false;
                }
                case "type": {
                    String txt = cmd.arg(0);
                    if (mode == ExecutionMode.DRY_RUN) {
                        int tx = lastFoundX > 0 ? lastFoundX : ScreenCoords.primaryLogicalBounds().width / 2;
                        int ty = lastFoundY > 0 ? lastFoundY : ScreenCoords.primaryLogicalBounds().height / 2;
                        if (Brain.uiBridge != null) Brain.uiBridge.showDryRunPreview(tx, ty, "[DRY-RUN] Type \"" + Brain.shortLabel(txt) + "\"");
                        emitHud("[DRY-RUN] Type \"" + Brain.shortLabel(txt) + "\"");
                        return false;
                    }
                    if (mode == ExecutionMode.BACKGROUND) {
                        if (lastFoundCdpId > 0 && CdpBrowserKit.hasAttachedSession()) {
                            CdpBrowserKit.type(lastFoundCdpId, txt, false);
                            ScreenStreamKit.notifyActionSettled();
                            return false;
                        }
                        if (lastFoundUia != null && UiaBridge.setValueElement(lastFoundUia.tag, txt)) {
                            ScreenStreamKit.notifyActionSettled();
                            return false;
                        }
                        if (!AppState.allowDriveFallback) {
                            lastError = "Background mode could not SetValue directly.";
                            return false;
                        }
                    }
                    if (brain != null && robot != null) {
                        emitHud("Typing \"" + Brain.shortLabel(txt) + "\"");
                        AppState.isInjectingKeys = true;
                        try { brain.actTypeFast(robot, txt); } finally { AppState.isInjectingKeys = false; }
                        ScreenStreamKit.notifyActionSettled();
                    }
                    return false;
                }
                case "press":
                case "hotkey": {
                    String combo = cmd.arg(0);
                    if (combo.isEmpty()) return false;
                    if (mode == ExecutionMode.DRY_RUN) {
                        Rectangle scr = ScreenCoords.primaryLogicalBounds();
                        if (Brain.uiBridge != null) Brain.uiBridge.showDryRunPreview(scr.x + scr.width / 2, scr.y + scr.height / 2, "[DRY-RUN] Press " + combo);
                        emitHud("[DRY-RUN] Press " + combo);
                        return false;
                    }
                    if (brain != null && robot != null) {
                        emitHud("Pressing " + combo);
                        AppState.isInjectingKeys = true;
                        try {
                            if (combo.contains("+")) brain.actHotkey(robot, combo);
                            else brain.actPress(robot, combo);
                        } finally {
                            AppState.isInjectingKeys = false;
                        }
                        ScreenStreamKit.notifyActionSettled();
                    }
                    return false;
                }
                case "scroll": {
                    String dir = cmd.arg(0).toLowerCase(Locale.ROOT);
                    int amt = Math.max(1, Math.min(20, cmd.intArg(1, 5)));
                    int signed = "up".equals(dir) ? -amt : amt;
                    if (mode == ExecutionMode.DRY_RUN) {
                        Rectangle scr = ScreenCoords.primaryLogicalBounds();
                        if (Brain.uiBridge != null) Brain.uiBridge.showDryRunPreview(scr.x + scr.width / 2, scr.y + scr.height / 2, "[DRY-RUN] Scroll " + dir + " " + amt);
                        return false;
                    }
                    if (mode == ExecutionMode.BACKGROUND && CdpBrowserKit.hasAttachedSession()) {
                        CdpBrowserKit.scroll(signed * 90);
                    } else if (brain != null && robot != null) {
                        brain.smoothScroll(robot, signed);
                    }
                    ScreenStreamKit.notifyActionSettled();
                    return false;
                }
                case "wait": {
                    long ms = Math.max(40L, Math.min(5000L, cmd.intArg(0, 500)));
                    long dl = System.currentTimeMillis() + ms;
                    while (System.currentTimeMillis() < dl && AppState.isEpochCurrent(runEpoch)) {
                        Thread.sleep(Math.min(50L, Math.max(10L, dl - System.currentTimeMillis())));
                    }
                    return false;
                }
                case "done": {
                    summaryText = cmd.arg(0).isEmpty() ? "Done." : cmd.arg(0);
                    emitHud(summaryText);
                    return true;
                }
                default:
                    return false;
            }
        } catch (CompanionAbort ab) {
            return true;
        } catch (Throwable t) {
            String msg = t.getMessage();
            lastError = (msg != null && !msg.isEmpty()) ? msg : t.getClass().getSimpleName();
            if (brain != null) brain.log("line-parser exec error: " + lastError);
            return false;
        }
    }

    private void waitAfterNavigationBarrier(String prevTitle) throws CompanionAbort {
        if (!AppState.isEpochCurrent(runEpoch)) throw new CompanionAbort();
        if (brain != null && mode != ExecutionMode.DRY_RUN) {
            AppWaiter.waitForReady(brain, "window", 2600L, prevTitle == null ? "" : prevTitle);
        }
        ScreenStreamKit.notifyActionSettled();
    }

    public static String runStreamingGoal(Brain brain, String goal, String extraContext,
                                   java.util.function.Consumer<String> onStatus) {
        if (brain == null || goal == null || goal.trim().isEmpty()) return "No goal provided.";
        long epoch = AppState.beginEpoch();
        ExecutionMode mode = AppState.executionMode;
        LineCommandParser parser = new LineCommandParser(brain, epoch, mode);
        parser.setOnStepStatus(onStatus);

        UiaBridge.UiaSnapshot snap = UiaBridge.scanActiveWindow();
        String cdpBlock = "";
        if (CdpBrowserKit.enabled && (CdpBrowserKit.hasAttachedSession() || CdpBrowserKit.isBrowserActive(snap))) {
            try {
                if (CdpBrowserKit.ensureConnected(brain)) {
                    CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                    cdpBlock = "BROWSER URL: " + dom.url + " | TITLE: " + dom.title + "\nDOM ELEMENTS:\n" + dom.compactMap + "\n";
                }
            } catch (Throwable ignored) {}
        }

        String sys = "You are PROTON Streaming Autopilot Planner. Output ONLY atomic commands, ONE per line, NO markdown fences, NO explanations.\n"
                + "Available commands:\n"
                + "find \"<label>\"\n"
                + "click_id <id>\n"
                + "cdp_click <id>\n"
                + "cdp_type <id> \"<text>\"\n"
                + "cdp_nav \"<url>\"\n"
                + "click <x_0_999> <y_0_999>\n"
                + "double_click <x_0_999> <y_0_999>\n"
                + "right_click <x_0_999> <y_0_999>\n"
                + "type \"<text>\"\n"
                + "press <key_or_combo>\n"
                + "scroll <up|down> <amount>\n"
                + "wait <ms>\n"
                + "done \"<short summary>\"";
        String usr = "GOAL: " + goal + "\n"
                + (extraContext != null && !extraContext.isEmpty() ? ("CONTEXT:\n" + extraContext + "\n") : "")
                + (snap != null && !snap.shieldBlocked ? ("ACTIVE WINDOW: " + snap.proc + " - " + snap.title + "\nUIA ELEMENTS:\n" + snap.toCompactText(60) + "\n") : "")
                + cdpBlock;
        String msgs = "{\"role\":\"system\",\"content\":" + Brain.js(sys) + "},{\"role\":\"user\",\"content\":" + Brain.js(usr) + "}";

        try {
            if (brain.hasGoogle() && !LocalAiKit.isLocalOnly()) {
                String model = VisionModelRouter.effectiveGoogleVisionModel();
                if (model.isEmpty()) model = Brain.GEMINI_PRO;
                String url = Brain.GOOGLE_BASE + "/models/" + Brain.enc(model)
                        + ":streamGenerateContent?alt=sse&key=" + Brain.enc(brain.googleKey);
                String body = Brain.toGeminiBody(msgs, 700, 0.15, false, null);
                NetKit.postStream(url, null, body, epoch, false, 60_000, parser::feed);
            } else if (LocalAiKit.hasUsableServer() && (LocalAiKit.isLocalOnly() || !brain.hasOpenRouter())) {
                LocalAiKit.DetectResult dr = LocalAiKit.lastDetect;
                String model = LocalAiKit.effectiveModel(dr);
                String url = dr.activeEndpoint + "/v1/chat/completions";
                String body = "{\"model\":" + Brain.js(model) + ",\"messages\":[" + msgs + "],\"stream\":true,\"max_tokens\":700,\"temperature\":0.15}";
                NetKit.postStream(url, null, body, epoch, true, 60_000, parser::feed);
            } else if (brain.hasOpenRouter()) {
                String url = Brain.OPENROUTER_BASE + "/chat/completions";
                Map<String, String> hdrs = new LinkedHashMap<>();
                hdrs.put("Authorization", "Bearer " + brain.openrouterKey);
                hdrs.put("HTTP-Referer", Brain.OR_REFERER);
                hdrs.put("X-Title", Brain.OR_TITLE);
                String body = "{\"model\":" + Brain.js(Brain.OR_MODEL) + ",\"messages\":[" + msgs + "],\"stream\":true,\"max_tokens\":700,\"temperature\":0.15}";
                NetKit.postStream(url, hdrs, body, epoch, false, 60_000, parser::feed);
            } else {
                parser.abortNow();
                return "No AI provider configured.";
            }
            parser.finish();
            return parser.awaitCompletion(45_000L);
        } catch (Throwable t) {
            parser.abortNow();
            return "Streaming autopilot stopped: " + Brain.shortStr(String.valueOf(t.getMessage()));
        }
    }
}
