package proton.live;

import java.awt.AWTException;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Desktop;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.GraphicsConfiguration;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import proton.ai.Brain;
import proton.ai.LocalAiKit;
import proton.ai.PrecisionGrounder;
import proton.ai.TurboVision;
import proton.ai.VisionModelRouter;
import proton.automation.CdpBrowserKit;
import proton.automation.GlobalHotkeyHook;
import proton.automation.HumanCursor;
import proton.automation.HumanCursor.ClickType;
import proton.automation.HumanCursor.ScreenCoords;
import proton.automation.SystemKit;
import proton.automation.UiaOcrBridge;
import proton.automation.UiaOcrBridge.ScreenMap;
import proton.automation.UiaOcrBridge.UiaBridge;
import proton.core.AppState;
import proton.core.AppState.CompanionAbort;
import proton.core.AppState.LockSource;
import proton.core.NetKit;
import proton.core.PrivacyShield;
import proton.live.LiveContracts.ClickCandidate;

/**
 * PROTON fast decision clicker and still-frame screen scanner.
 *
 * <p>Routes silently without continuous video streaming:
 * CLI / OS commands and active browser CDP DOM first, then a single
 * hide-before-capture 1024px-max JPEG still + numbered CDP/UIA/OCR candidate list
 * sent to the configured fast model, with a pre-click verification pass when
 * confidence &lt; 0.85 or the foreground window changes between scan and click.
 */
public final class DecisionClicker {
    public static final int MAX_IMAGE_DIM_PX = 1024;
    public static final float STILL_JPEG_QUALITY = 0.72f;
    public static final long FLOATING_HIDE_SETTLE_MS = 60L;
    public static final double VERIFY_CONFIDENCE_THRESHOLD = 0.85;
    public static final double MIN_VERIFIED_CONFIDENCE = 0.55;
    public static final int FAST_PICK_MAX_TOKENS = 1024;
    public static final int MAX_CANDIDATES = 90;
    public static final int MAX_DECISION_CANDIDATES = 254;
    public static final int DEFAULT_VISUAL_MAX_STEPS = 8;
    public static final long POST_CLICK_FOCUS_SETTLE_MS = 150L;
    public static final long CLEAR_FIELD_SETTLE_MS = 40L;
    public static final long PASTE_HOLD_MS = 50L;
    public static final long PRE_ENTER_WAIT_MS = 80L;
    public static final long STEP_SETTLE_MS = 550L;
    public static final long STEP_SETTLE_AFTER_ENTER_MS = 800L;
    public static final int VISION_CONNECT_TIMEOUT_MS = 5_000;
    public static final int VISION_READ_TIMEOUT_MS = 14_000;
    public static final long TIMEOUT_COOLDOWN_MS = 120_000L;
    public static final long OVERLOADED_COOLDOWN_MS = 20_000L;
    public static final String PRIMARY_VISION_MODEL = VisionModelRouter.MODEL_HYDROGEN;
    public static final String SECONDARY_VISION_MODEL = VisionModelRouter.MODEL_FLASH38;
    public static final String TERTIARY_VISION_MODEL = "gemini-helium";
    public static final String DECISIONS_MODEL = "gemini-decision-2";
    public static final String DECISIONS_ENDPOINT = Brain.GOOGLE_BASE + "/decisions";
    public static final String DEFAULT_FAST_MODEL = PRIMARY_VISION_MODEL;
    public static final double DECISIONS_NOUL_THRESHOLD = 0.5;

    /** Per-model cooldown circuit breaker (epoch ms until which a slow/overloaded model is skipped). */
    public static final ConcurrentHashMap<String, Long> modelCooldownUntil = new ConcurrentHashMap<>();

    private static final Pattern PCT_RX = Pattern.compile("(\\d{1,3})\\s*%?");
    private static final Pattern QUOTED_RX = Pattern.compile("[\"']([^\"']{1,80})[\"']");
    private static final Pattern TYPE_INTO_QUOTED_RX = Pattern.compile(
            "(?i)^(?:please\\s+)?type\\s+[\"']([^\"']{1,120})[\"']\\s+(?:in|into)\\s+(?:the\\s+)?[\"']?([^\"']{1,80}?)[\"']?\\s*(?:field|box|input)?\\.?$");
    private static final Pattern URL_RX = Pattern.compile("(?i)\\b((?:https?://)?[a-z0-9-]+(?:\\.[a-z0-9-]+)+(?:/[^\\s]*)?)\\b");
    private static final Pattern SECRET_PARAM_RX = Pattern.compile("([?&](?:key|api_key|token)=)[^&\\s\"']+", Pattern.CASE_INSENSITIVE);
    private static final Pattern GOOGLE_KEY_RX = Pattern.compile("AIza[0-9A-Za-z_-]{16,}");
    private static final Pattern SK_KEY_RX = Pattern.compile("sk-[0-9A-Za-z_-]{16,}");
    private static final Pattern BEARER_RX = Pattern.compile("(?i)(Bearer\\s+)[^\\s\"']+");
    private static final Pattern SHELL_META_RX = Pattern.compile("[&|^<>\\r\\n\"]");

    public enum Route {
        CLI,
        CDP_DOM,
        UIA,
        OCR,
        VISUAL_CURSOR,
        NONE
    }

    @FunctionalInterface
    public interface SafetyCheckCallback {
        boolean isApproved(StepDecision decision);
    }

    public static final class ScanResult {
        public final boolean allowed;
        public final String blockedReason;
        public final List<ClickCandidate> candidates;
        public final String compactCandidatesText;
        public final byte[] jpegBytes;
        public final String jpegBase64;
        public final int imageWidth;
        public final int imageHeight;
        public final Rectangle captureBounds;
        public final String activeWindowProc;
        public final String activeWindowTitle;
        public final int expectedDisplayIndex;
        public final String visibleScreenText;
        public final boolean browserActive;
        public final long scanMs;
        public final Map<Integer, Integer> candidateToCdpId;
        public final Map<Integer, String> candidateToUiaTag;

        private ScanResult(
                boolean allowed,
                String blockedReason,
                List<ClickCandidate> candidates,
                String compactCandidatesText,
                byte[] jpegBytes,
                String jpegBase64,
                int imageWidth,
                int imageHeight,
                Rectangle captureBounds,
                String activeWindowProc,
                String activeWindowTitle,
                int expectedDisplayIndex,
                String visibleScreenText,
                boolean browserActive,
                long scanMs,
                Map<Integer, Integer> candidateToCdpId,
                Map<Integer, String> candidateToUiaTag) {
            this.allowed = allowed;
            this.blockedReason = blockedReason == null ? "" : blockedReason;
            this.candidates = candidates == null ? Collections.emptyList() : Collections.unmodifiableList(candidates);
            this.compactCandidatesText = compactCandidatesText == null ? "" : compactCandidatesText;
            this.jpegBytes = jpegBytes == null ? new byte[0] : jpegBytes;
            this.jpegBase64 = jpegBase64 == null ? "" : jpegBase64;
            this.imageWidth = imageWidth;
            this.imageHeight = imageHeight;
            this.captureBounds = captureBounds == null ? new Rectangle() : new Rectangle(captureBounds);
            this.activeWindowProc = activeWindowProc == null ? "" : activeWindowProc;
            this.activeWindowTitle = activeWindowTitle == null ? "" : activeWindowTitle;
            this.expectedDisplayIndex = expectedDisplayIndex;
            this.visibleScreenText = visibleScreenText == null ? "" : visibleScreenText;
            this.browserActive = browserActive;
            this.scanMs = scanMs;
            this.candidateToCdpId = candidateToCdpId == null
                    ? Collections.emptyMap() : Collections.unmodifiableMap(candidateToCdpId);
            this.candidateToUiaTag = candidateToUiaTag == null
                    ? Collections.emptyMap() : Collections.unmodifiableMap(candidateToUiaTag);
        }

        public static ScanResult blocked(String reason, String proc, String title, int displayIndex) {
            return new ScanResult(
                    false, reason, Collections.emptyList(), "", new byte[0], "", 0, 0,
                    new Rectangle(), proc, title, displayIndex, "", false, 0L,
                    Collections.emptyMap(), Collections.emptyMap());
        }

        public ClickCandidate findById(int id) {
            for (ClickCandidate c : candidates) {
                if (c.id() == id) return c;
            }
            return null;
        }
    }

    public static final class StepDecision {
        public final boolean ok;
        public final boolean done;
        public final boolean aborted;
        public final boolean blocked;
        public final Route route;
        public final ClickCandidate selectedCandidate;
        public final String action;
        public final String text;
        public final double confidence;
        public final boolean verified;
        public final String verificationNote;
        public final String visibleScreenText;
        public final String activeWindowTitle;
        public final int expectedDisplayIndex;
        public final String modelUsed;
        public final String error;
        public final ScanResult scan;
        public final String directOpKind;
        public final String directOpArg;
        public final boolean pressEnter;
        public final String keys;
        public final String reason;

        private StepDecision(
                boolean ok,
                boolean done,
                boolean aborted,
                boolean blocked,
                Route route,
                ClickCandidate selectedCandidate,
                String action,
                String text,
                double confidence,
                boolean verified,
                String verificationNote,
                String visibleScreenText,
                String activeWindowTitle,
                int expectedDisplayIndex,
                String modelUsed,
                String error,
                ScanResult scan,
                String directOpKind,
                String directOpArg) {
            this(ok, done, aborted, blocked, route, selectedCandidate, action, text,
                    confidence, verified, verificationNote, visibleScreenText, activeWindowTitle,
                    expectedDisplayIndex, modelUsed, error, scan, directOpKind, directOpArg,
                    false, "", "");
        }

        private StepDecision(
                boolean ok,
                boolean done,
                boolean aborted,
                boolean blocked,
                Route route,
                ClickCandidate selectedCandidate,
                String action,
                String text,
                double confidence,
                boolean verified,
                String verificationNote,
                String visibleScreenText,
                String activeWindowTitle,
                int expectedDisplayIndex,
                String modelUsed,
                String error,
                ScanResult scan,
                String directOpKind,
                String directOpArg,
                boolean pressEnter,
                String keys,
                String reason) {
            this.ok = ok;
            this.done = done;
            this.aborted = aborted;
            this.blocked = blocked;
            this.route = route == null ? Route.NONE : route;
            this.selectedCandidate = selectedCandidate;
            this.action = action == null ? "" : action;
            this.text = text == null ? "" : text;
            this.confidence = Math.max(0.0, Math.min(1.0, confidence));
            this.verified = verified;
            this.verificationNote = verificationNote == null ? "" : verificationNote;
            this.visibleScreenText = visibleScreenText == null ? "" : visibleScreenText;
            this.activeWindowTitle = activeWindowTitle == null ? "" : activeWindowTitle;
            this.expectedDisplayIndex = expectedDisplayIndex;
            this.modelUsed = modelUsed == null ? "" : modelUsed;
            this.error = error == null ? "" : error;
            this.scan = scan;
            this.directOpKind = directOpKind == null ? "" : directOpKind;
            this.directOpArg = directOpArg == null ? "" : directOpArg;
            this.pressEnter = pressEnter;
            this.keys = keys == null ? "" : keys;
            this.reason = reason == null ? "" : reason;
        }

        public static StepDecision failure(boolean aborted, boolean blocked, String error,
                                           String visibleScreenText, String activeWindowTitle, int expectedDisplayIndex) {
            return new StepDecision(
                    false, false, aborted, blocked, Route.NONE, null, "", "", 0.0, false, "",
                    visibleScreenText, activeWindowTitle, expectedDisplayIndex, "", error, null, "", "");
        }

        public static StepDecision completed(String summary, double confidence, String visibleScreenText,
                                             String activeWindowTitle, int expectedDisplayIndex,
                                             String modelUsed, ScanResult scan) {
            return new StepDecision(
                    true, true, false, false, Route.NONE, null, "done", summary, confidence, true, "",
                    visibleScreenText, activeWindowTitle, expectedDisplayIndex, modelUsed, "", scan, "", "");
        }

        public boolean hasCandidate() {
            return selectedCandidate != null;
        }
    }

    public static final class ExecutionResult {
        public final boolean ok;
        public final boolean aborted;
        public final boolean verificationFailed;
        public final Route route;
        public final String summary;
        public final String error;
        public final int actualX;
        public final int actualY;
        public final long elapsedMs;

        private ExecutionResult(
                boolean ok,
                boolean aborted,
                boolean verificationFailed,
                Route route,
                String summary,
                String error,
                int actualX,
                int actualY,
                long elapsedMs) {
            this.ok = ok;
            this.aborted = aborted;
            this.verificationFailed = verificationFailed;
            this.route = route == null ? Route.NONE : route;
            this.summary = summary == null ? "" : summary;
            this.error = error == null ? "" : error;
            this.actualX = actualX;
            this.actualY = actualY;
            this.elapsedMs = elapsedMs;
        }

        public static ExecutionResult ok(Route route, String summary, int x, int y, long elapsedMs) {
            return new ExecutionResult(true, false, false, route, summary, "", x, y, elapsedMs);
        }

        public static ExecutionResult aborted(String reason) {
            return new ExecutionResult(false, true, false, Route.NONE, "", reason, 0, 0, 0L);
        }

        public static ExecutionResult verifyFailed(String reason) {
            return new ExecutionResult(false, false, true, Route.NONE, "", reason, 0, 0, 0L);
        }

        public static ExecutionResult failed(Route route, String error, long elapsedMs) {
            return new ExecutionResult(false, false, false, route, "", error, 0, 0, elapsedMs);
        }
    }

    private volatile Object brainRef;
    private volatile Runnable defaultHideUi;
    private volatile Runnable defaultShowUi;

    public DecisionClicker() {}

    public DecisionClicker(Object brain) {
        this.brainRef = brain;
    }

    public void setBrain(Object brain) {
        this.brainRef = brain;
    }

    public Object getBrain() {
        return brainRef;
    }

    public void setUiCallbacks(Runnable hideFloatingUi, Runnable showFloatingUi) {
        this.defaultHideUi = hideFloatingUi;
        this.defaultShowUi = showFloatingUi;
    }

    public ScanResult scanScreen() {
        return scanScreen(defaultHideUi, defaultShowUi);
    }

    /**
     * Hides PROTON's floating UI (~40ms settle), gathers numbered candidates from
     * CdpBrowserKit (when browser is active) + UiaOcrBridge, captures one PrivacyShield-redacted
     * 1024px-max-dimension JPEG (0.72f quality), and always restores the floating UI.
     */
    public ScanResult scanScreen(Runnable hideFloatingUi, Runnable showFloatingUi) {
        long t0 = System.nanoTime();
        Runnable hideCb = hideFloatingUi != null ? hideFloatingUi : defaultHideUi;
        Runnable showCb = showFloatingUi != null ? showFloatingUi : defaultShowUi;

        if (GraphicsEnvironment.isHeadless()) {
            return ScanResult.blocked("Headless graphics environment", "", "", 0);
        }

        if (hideCb != null) {
            try {
                hideCb.run();
                Thread.sleep(FLOATING_HIDE_SETTLE_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                if (showCb != null) safeRun(showCb);
                return ScanResult.blocked("Interrupted before screen scan", "", "", 0);
            } catch (Throwable ignored) {}
        }

        boolean uiRestored = false;
        try {
            UiaBridge.UiaSnapshot uiaSnap = null;
            String fgProc = "";
            String fgTitle = "";
            Rectangle activeWinBounds = null;
            Rectangle captureBounds = null;
            int expectedDisplayIdx = 0;
            BufferedImage rawCapture;
            try {
                uiaSnap = safeScanActiveWindow();
                String[] fg = activeProcAndTitle(uiaSnap);
                fgProc = fg[0];
                fgTitle = fg[1];

                activeWinBounds = (uiaSnap != null && uiaSnap.winBounds != null && uiaSnap.winBounds.width > 0)
                        ? uiaSnap.winBounds : null;
                captureBounds = chooseCaptureBounds(activeWinBounds);
                expectedDisplayIdx = resolveDisplayIndex(
                        captureBounds.x + captureBounds.width / 2,
                        captureBounds.y + captureBounds.height / 2);

                String shieldBlock = checkPrivacyShield(fgProc, fgTitle, uiaSnap);
                if (shieldBlock != null) {
                    return ScanResult.blocked(shieldBlock, fgProc, fgTitle, expectedDisplayIdx);
                }

                Robot capRobot = newRobotOrNull();
                rawCapture = capRobot != null
                        ? capRobot.createScreenCapture(captureBounds)
                        : TurboVision.captureScreenRegion(captureBounds);
            } finally {
                if (showCb != null && !uiRestored) {
                    uiRestored = true;
                    safeRun(showCb);
                }
            }

            List<UiaOcrBridge.VisibleWindow> visibleWindows = Collections.emptyList();
            if (AppState.isWin()) {
                try {
                    visibleWindows = UiaOcrBridge.listVisibleWindows();
                } catch (Throwable ignored) {}
            }

            PrivacyShield.CaptureVerdict verdict = PrivacyShield.redactScreenCapture(
                    rawCapture, captureBounds, fgProc, fgTitle, visibleWindows);
            if (verdict == null || !verdict.allowed || verdict.redactedImage == null) {
                String reason = (verdict != null && !verdict.blockedReason.isEmpty())
                        ? verdict.blockedReason : "Capture blocked by Privacy Shield";
                return ScanResult.blocked(reason, fgProc, fgTitle, expectedDisplayIdx);
            }

            // Scale cleanly down to max width 1280px (JPEG 0.78f) keeping small UI elements razor clear
            BufferedImage scaled = scaleDownMaxWidth(verdict.redactedImage, MAX_IMAGE_DIM_PX);
            if (scaled == null) {
                return ScanResult.blocked("Failed to prepare screen image", fgProc, fgTitle, expectedDisplayIdx);
            }

            List<ClickCandidate> candidates = new ArrayList<>();
            Map<Integer, Integer> cdpIdMap = new LinkedHashMap<>();
            Map<Integer, String> uiaTagMap = new LinkedHashMap<>();
            StringBuilder visibleText = new StringBuilder();
            if (!fgTitle.isEmpty()) {
                visibleText.append(fgTitle).append('\n');
            }

            boolean browserActive = CdpBrowserKit.enabled
                    && (CdpBrowserKit.isBrowserActive(uiaSnap) || CdpBrowserKit.hasAttachedSession());

            if (browserActive && CdpBrowserKit.ensureConnected(resolveBrain())) {
                collectCdpCandidates(candidates, cdpIdMap, visibleText, fgProc, fgTitle, activeWinBounds, captureBounds);
            }

            collectUiaCandidates(uiaSnap, candidates, uiaTagMap, visibleText, fgTitle);

            if (UiaOcrBridge.countWindowElements(uiaSnap) < 8 && candidates.size() < MAX_CANDIDATES) {
                collectOcrCandidates(uiaSnap, verdict.redactedImage, captureBounds, candidates, visibleText, fgTitle);
            }

            // Draw crisp Set-of-Marks numbered badges onto a copy so vision sees both badges and raw UI
            BufferedImage annotated = drawSetOfMarks(scaled, candidates, captureBounds);
            byte[] jpegBytes = TurboVision.encodeJpeg(annotated, STILL_JPEG_QUALITY);
            String jpegBase64 = Base64.getEncoder().encodeToString(jpegBytes);

            String compactText = formatCandidateList(candidates);
            long scanMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
            return new ScanResult(
                    true, "", candidates, compactText, jpegBytes, jpegBase64,
                    annotated.getWidth(), annotated.getHeight(), captureBounds,
                    fgProc, fgTitle, expectedDisplayIdx,
                    visibleText.toString().trim(), browserActive, scanMs,
                    cdpIdMap, uiaTagMap);
        } catch (Throwable t) {
            String msg = redactSecrets(t.getMessage());
            return ScanResult.blocked(msg == null || msg.trim().isEmpty() ? t.getClass().getSimpleName() : msg, "", "", 0);
        } finally {
            if (showCb != null && !uiRestored) {
                safeRun(showCb);
            }
        }
    }

    public StepDecision decideNextStep(String goal, long runEpoch) {
        return decideNextStep(goal, runEpoch, defaultHideUi, defaultShowUi);
    }

    /**
     * Decides the next action for {@code goal}:
     * 1) Attempts direct CLI / OS or browser CDP DOM resolution before taking any screenshot.
     * 2) Falls back to hide-before-capture still + numbered candidate list with the fast model.
     * 3) Runs a lightweight pre-click verification pass when confidence &lt; 0.85 or window changed.
     */
    public StepDecision decideNextStep(String goal, long runEpoch, Runnable hideFloatingUi, Runnable showFloatingUi) {
        String cleanGoal = goal == null ? "" : goal.trim();
        if (cleanGoal.isEmpty()) {
            return StepDecision.failure(false, false, "Empty goal", "", "", 0);
        }
        if (!isEpochExact(runEpoch)) {
            return StepDecision.failure(true, false, "Aborted (stale run epoch)", "", "", 0);
        }

        // 1. CLI / OS direct resolution before any screenshot
        StepDecision cliDecision = trySolveDirectCli(cleanGoal);
        if (cliDecision != null) {
            return cliDecision;
        }

        // 2. Active browser CDP DOM direct resolution before any screenshot
        StepDecision cdpDirect = trySolveDirectCdp(cleanGoal, runEpoch);
        if (cdpDirect != null) {
            return cdpDirect;
        }

        // 3. Hide-before-capture still + numbered candidate scan
        ScanResult scan = scanScreen(hideFloatingUi, showFloatingUi);
        return decideFromScan(cleanGoal, scan, runEpoch);
    }

    public StepDecision decideNextStep(String goal, ScanResult existingScan, long runEpoch) {
        String cleanGoal = goal == null ? "" : goal.trim();
        if (cleanGoal.isEmpty()) {
            return StepDecision.failure(false, false, "Empty goal", "", "", 0);
        }
        if (!isEpochExact(runEpoch)) {
            return StepDecision.failure(true, false, "Aborted (stale run epoch)", "", "", 0);
        }
        if (existingScan == null) {
            return decideNextStep(cleanGoal, runEpoch, defaultHideUi, defaultShowUi);
        }
        return decideFromScan(cleanGoal, existingScan, runEpoch);
    }

    private StepDecision decideFromScan(String goal, ScanResult scan, long runEpoch) {
        return decideFromScan(goal, scan, runEpoch, Collections.emptyList(), 1, 1);
    }

    private StepDecision decideFromScan(String goal, ScanResult scan, long runEpoch,
                                        List<String> stepHistory, int stepNum, int maxSteps) {
        if (scan == null || !scan.allowed) {
            String err = scan == null ? "Screen scan unavailable" : scan.blockedReason;
            return StepDecision.failure(false, true, err, "",
                    scan != null ? scan.activeWindowTitle : "",
                    scan != null ? scan.expectedDisplayIndex : 0);
        }
        if (!isEpochExact(runEpoch)) {
            return StepDecision.failure(true, false, "Aborted (stale run epoch)",
                    scan.visibleScreenText, scan.activeWindowTitle, scan.expectedDisplayIndex);
        }

        PickPayload pick;
        try {
            pick = queryFastPicker(goal, scan, runEpoch, stepHistory, stepNum, maxSteps);
        } catch (Throwable t) {
            if (!isEpochExact(runEpoch) || t instanceof CompanionAbort) {
                return StepDecision.failure(true, false, "Aborted",
                        scan.visibleScreenText, scan.activeWindowTitle, scan.expectedDisplayIndex);
            }
            // No blind fallback: surface exact Vision API error loudly instead of pasting blindly
            String msg = redactSecrets(t.getMessage());
            String errText = (msg == null || msg.trim().isEmpty())
                    ? "Vision API error: model call failed" : msg.trim();
            System.out.println("[proton] clicker " + errText);
            return StepDecision.failure(false, false, errText,
                    scan.visibleScreenText, scan.activeWindowTitle, scan.expectedDisplayIndex);
        }

        if (!isEpochExact(runEpoch)) {
            return StepDecision.failure(true, false, "Aborted (stale run epoch)",
                    scan.visibleScreenText, scan.activeWindowTitle, scan.expectedDisplayIndex);
        }

        String stepReason = pick.reason == null || pick.reason.isEmpty() ? goal : pick.reason;
        if ("done".equals(pick.action)) {
            return new StepDecision(
                    true, true, false, false, Route.NONE, null, "done",
                    pick.text.isEmpty() ? stepReason : pick.text,
                    pick.confidence, true, "", scan.visibleScreenText, scan.activeWindowTitle,
                    scan.expectedDisplayIndex, pick.modelUsed, "", scan, "", "",
                    false, "", stepReason);
        }

        if ("wait".equals(pick.action)) {
            return new StepDecision(
                    true, false, false, false, Route.VISUAL_CURSOR, null, "wait",
                    pick.text, pick.confidence, true, "", scan.visibleScreenText, scan.activeWindowTitle,
                    scan.expectedDisplayIndex, pick.modelUsed, "", scan, "", "",
                    false, "", stepReason);
        }

        if ("hotkey".equals(pick.action)) {
            String chord = !pick.keys.isEmpty() ? pick.keys : pick.text;
            ClickCandidate focusCand = new ClickCandidate(
                    0, "keyboard", chord, "Hotkey", 0, 0, 0, 0, scan.activeWindowTitle);
            return new StepDecision(
                    true, false, false, false, Route.VISUAL_CURSOR, focusCand, "hotkey",
                    chord, pick.confidence, true, "", scan.visibleScreenText, scan.activeWindowTitle,
                    scan.expectedDisplayIndex, pick.modelUsed, "", scan, "", "",
                    pick.enter, chord, stepReason);
        }

        ClickCandidate chosen = pick.id > 0 ? scan.findById(pick.id) : null;
        if (chosen == null && pick.hasFallbackPoint
                && ("click".equals(pick.action) || "double_click".equals(pick.action)
                    || "click_and_type".equals(pick.action))) {
            int[] pt = normToLogical(pick.normX, pick.normY, scan.captureBounds);
            chosen = new ClickCandidate(0, "vision", stepReason, "CanvasPoint", pt[0], pt[1], 24, 24, scan.activeWindowTitle);
        }

        if ("scroll".equals(pick.action)) {
            Route r = scan.browserActive ? Route.CDP_DOM : Route.VISUAL_CURSOR;
            return new StepDecision(
                    true, false, false, false, r, chosen, "scroll",
                    pick.text.isEmpty() ? "down" : pick.text,
                    pick.confidence, true, "", scan.visibleScreenText, scan.activeWindowTitle,
                    scan.expectedDisplayIndex, pick.modelUsed, "", scan, "", "",
                    false, "", stepReason);
        }

        if (chosen == null) {
            return StepDecision.failure(false, false,
                    "No matching target candidate or coordinates found for: " + goal,
                    scan.visibleScreenText, scan.activeWindowTitle, scan.expectedDisplayIndex);
        }

        boolean electronLike = isChromiumOrElectronApp(scan.activeWindowProc, scan.activeWindowTitle);
        Route route = (electronLike && !("cdp".equalsIgnoreCase(chosen.source()) && CdpBrowserKit.hasAttachedSession()))
                ? Route.VISUAL_CURSOR : routeForCandidate(chosen);

        boolean verified = pick.confidence >= VERIFY_CONFIDENCE_THRESHOLD;
        String verifyNote = "";

        String currentTitle = getActiveWindowTitleFast();
        boolean windowChanged = windowTitleChanged(scan.activeWindowTitle, currentTitle);
        if (!verified || windowChanged) {
            VerifyOutcome vo = runVerificationPass(goal, chosen, pick.action, pick.text, currentTitle, scan, runEpoch);
            if (!vo.confirmed) {
                return StepDecision.failure(
                        !isEpochExact(runEpoch), false,
                        vo.reason.isEmpty() ? "Pre-click verification rejected target" : vo.reason,
                        scan.visibleScreenText, currentTitle.isEmpty() ? scan.activeWindowTitle : currentTitle,
                        scan.expectedDisplayIndex);
            }
            verified = true;
            verifyNote = vo.reason;
        }

        return new StepDecision(
                true, false, false, false, route, chosen, pick.action, pick.text,
                pick.confidence, verified, verifyNote, scan.visibleScreenText,
                !currentTitle.isEmpty() ? currentTitle : scan.activeWindowTitle,
                scan.expectedDisplayIndex, pick.modelUsed, "", scan, "", "",
                pick.enter, pick.keys, stepReason);
    }

    public ExecutionResult executeCandidate(ClickCandidate candidate, String action, String text, long runEpoch) {
        return executeCandidate(candidate, action, text, null, runEpoch);
    }

    public ExecutionResult executeCandidate(ClickCandidate candidate, String action, String text,
                                            ScanResult scan, long runEpoch) {
        StepDecision synthetic = new StepDecision(
                true, false, false, false, routeForCandidate(candidate), candidate,
                normalizeAction(action), text == null ? "" : text,
                1.0, false, "", scan != null ? scan.visibleScreenText : "",
                candidate != null ? candidate.windowTitle() : (scan != null ? scan.activeWindowTitle : ""),
                scan != null ? scan.expectedDisplayIndex : 0, "", "", scan, "", "");
        return executeDecision(synthetic, runEpoch);
    }

    /**
     * Executes a previously decided step, checking {@code runEpoch == AppState.activeRunEpoch.get()}
     * right before acting and running a pre-click verification pass if the active window title
     * changed between scan and click.
     */
    public ExecutionResult executeDecision(StepDecision decision, long runEpoch) {
        long t0 = System.nanoTime();
        if (decision == null) {
            return ExecutionResult.failed(Route.NONE, "No step decision provided", 0L);
        }
        if (decision.aborted || !isEpochExact(runEpoch)) {
            return ExecutionResult.aborted("Aborted (stale run epoch)");
        }
        if (!decision.ok || decision.blocked) {
            return ExecutionResult.failed(decision.route,
                    decision.error.isEmpty() ? "Step cannot execute" : decision.error, 0L);
        }
        if (decision.done || "done".equalsIgnoreCase(decision.action)) {
            return ExecutionResult.ok(Route.NONE, decision.text.isEmpty() ? "Done." : decision.text, 0, 0, 0L);
        }

        if ("cli".equalsIgnoreCase(decision.action) || decision.route == Route.CLI) {
            return executeDirectCli(decision, runEpoch, t0);
        }

        if ("open_url".equalsIgnoreCase(decision.action)) {
            return executeOpenUrl(decision.directOpArg, runEpoch, t0);
        }

        if ("open_app".equalsIgnoreCase(decision.action)) {
            return executeOpenApp(decision.directOpArg, runEpoch, t0);
        }

        if ("scroll".equalsIgnoreCase(decision.action)) {
            return executeScroll(decision, runEpoch, t0);
        }

        if ("wait".equalsIgnoreCase(decision.action)) {
            sleepInterruptible(700L, runEpoch);
            return isEpochExact(runEpoch)
                    ? ExecutionResult.ok(Route.VISUAL_CURSOR, "Waited for UI to settle", 0, 0, elapsedMs(t0))
                    : ExecutionResult.aborted("Aborted (stale run epoch)");
        }

        if ("hotkey".equalsIgnoreCase(decision.action)) {
            String chord = !decision.keys.isEmpty() ? decision.keys : decision.text;
            return executeHotkey(chord, runEpoch, t0);
        }

        ClickCandidate target = decision.selectedCandidate;
        if (target == null) {
            return ExecutionResult.failed(Route.NONE, "Missing target candidate", 0L);
        }

        String[] fgNow = activeProcAndTitle(null);
        String shieldBlock = checkPrivacyShield(fgNow[0], fgNow[1], null);
        if (shieldBlock != null) {
            return ExecutionResult.failed(Route.NONE, shieldBlock, elapsedMs(t0));
        }

        // Pre-click check if active window title changed since scan (skip for taskbar targets)
        boolean isTaskbar = "uia_taskbar".equalsIgnoreCase(target.source());
        String expectedWin = !decision.activeWindowTitle.isEmpty() ? decision.activeWindowTitle : target.windowTitle();
        if (!isTaskbar && windowTitleChanged(expectedWin, fgNow[1])) {
            VerifyOutcome vo = runVerificationPass(
                    target.label(), target, decision.action, decision.text, fgNow[1], decision.scan, runEpoch);
            if (!vo.confirmed) {
                if (!isEpochExact(runEpoch)) {
                    return ExecutionResult.aborted("Aborted (stale run epoch)");
                }
                return ExecutionResult.verifyFailed(
                        vo.reason.isEmpty() ? "Active window changed between scan and click" : vo.reason);
            }
        } else if (!decision.verified && decision.confidence < VERIFY_CONFIDENCE_THRESHOLD) {
            VerifyOutcome vo = runVerificationPass(
                    target.label(), target, decision.action, decision.text, fgNow[1], decision.scan, runEpoch);
            if (!vo.confirmed) {
                if (!isEpochExact(runEpoch)) {
                    return ExecutionResult.aborted("Aborted (stale run epoch)");
                }
                return ExecutionResult.verifyFailed(
                        vo.reason.isEmpty() ? "Low-confidence pre-click check rejected target" : vo.reason);
            }
        }

        if (!isEpochExact(runEpoch)) {
            return ExecutionResult.aborted("Aborted (stale run epoch)");
        }

        String act = normalizeAction(decision.action);
        boolean isTypeAct = "click_and_type".equals(act) || "type".equals(act);
        String src = target.source() == null ? "" : target.source().toLowerCase(Locale.ROOT);
        boolean electronOrBrowser = isChromiumOrElectronApp(fgNow[0], fgNow[1])
                || (decision.scan != null && isChromiumOrElectronApp(decision.scan.activeWindowProc, decision.scan.activeWindowTitle));

        // Route 1: CdpBrowserKit DOM execution (only when CDP is genuinely attached)
        if ("cdp".equals(src) && CdpBrowserKit.enabled && CdpBrowserKit.hasAttachedSession()) {
            Integer cdpId = decision.scan != null ? decision.scan.candidateToCdpId.get(target.id()) : null;
            if (cdpId == null && target.id() > 0) {
                cdpId = target.id();
            }
            if (cdpId != null && cdpId > 0 && CdpBrowserKit.ensureConnected(resolveBrain())) {
                try {
                    if (!isEpochExact(runEpoch)) return ExecutionResult.aborted("Aborted (stale run epoch)");
                    if (isTypeAct) {
                        String rawText = decision.text == null ? "" : decision.text;
                        boolean pressEnter = decision.pressEnter || rawText.endsWith("\n");
                        String cleanText = rawText.endsWith("\n") ? rawText.substring(0, rawText.length() - 1) : rawText;
                        if (CdpBrowserKit.type(cdpId, cleanText, pressEnter)) {
                            return ExecutionResult.ok(Route.CDP_DOM,
                                    "Typed into [" + target.id() + "] \"" + AppState.shortStr(target.label()) + "\"",
                                    target.x(), target.y(), elapsedMs(t0));
                        }
                    } else if ("click".equals(act)) {
                        if (CdpBrowserKit.click(cdpId)) {
                            return ExecutionResult.ok(Route.CDP_DOM,
                                    "Clicked [" + target.id() + "] \"" + AppState.shortStr(target.label()) + "\"",
                                    target.x(), target.y(), elapsedMs(t0));
                        }
                    }
                } catch (Throwable t) {
                    if (!isEpochExact(runEpoch) || t instanceof CompanionAbort) {
                        return ExecutionResult.aborted("Aborted (stale run epoch)");
                    }
                    String errMsg = t.getMessage() == null ? "" : t.getMessage();
                    String errLo = errMsg.toLowerCase(Locale.ROOT);
                    if (errLo.contains("stale epoch") || errLo.contains("aborted")) {
                        return ExecutionResult.aborted("Aborted (stale run epoch)");
                    }
                    if (errLo.contains("safetygate") || errLo.contains("blocked") || errLo.contains("destructive")) {
                        return ExecutionResult.failed(Route.CDP_DOM, redactSecrets(errMsg), elapsedMs(t0));
                    }
                    // Fall through to HumanCursor if CDP target went stale
                }
            }
        }

        // Route 2: Windows UIA INVOKE / SETVALUE — standard native Windows controls ONLY.
        // Skip for Chromium/Electron apps so focus and typing never silently drop.
        if (!electronOrBrowser && ("uia".equals(src) || "uia_taskbar".equals(src))
                && !"double_click".equals(act)) {
            String uiaTag = decision.scan != null ? decision.scan.candidateToUiaTag.get(target.id()) : null;
            if (uiaTag != null && !uiaTag.isEmpty()) {
                if (!isEpochExact(runEpoch)) return ExecutionResult.aborted("Aborted (stale run epoch)");
                if (isTypeAct) {
                    String rawText = decision.text == null ? "" : decision.text;
                    boolean pressEnter = decision.pressEnter || rawText.endsWith("\n");
                    String cleanText = rawText.endsWith("\n") ? rawText.substring(0, rawText.length() - 1) : rawText;
                    if (UiaOcrBridge.setControlValue(uiaTag, cleanText)) {
                        if (pressEnter) {
                            sleepInterruptible(PRE_ENTER_WAIT_MS, runEpoch);
                            pressEnterKey(runEpoch);
                        }
                        return ExecutionResult.ok(Route.UIA,
                                "Set value on [" + uiaTag + "] \"" + AppState.shortStr(target.label()) + "\"",
                                target.x(), target.y(), elapsedMs(t0));
                    }
                } else if ("click".equals(act)) {
                    if (UiaOcrBridge.invokeControl(uiaTag)) {
                        return ExecutionResult.ok(Route.UIA,
                                "Invoked [" + uiaTag + "] \"" + AppState.shortStr(target.label()) + "\"",
                                target.x(), target.y(), elapsedMs(t0));
                    }
                }
            }
        }

        // Route 3: Real HumanCursor + Robot clicks/typing (always used for Electron/CEF, OCR, and [0..1000] vision targets)
        return executeViaHumanCursor(target, act, decision.text, decision.pressEnter, runEpoch, t0);
    }

    public static LiveContracts.SafetyVerdict evaluateSafety(StepDecision decision, LiveContracts.GuardPolicy policy) {
        return evaluateSafety(decision, getActiveWindowTitleFast(), policy);
    }

    public static LiveContracts.SafetyVerdict evaluateSafety(StepDecision decision, String liveWindowTitle,
                                                             LiveContracts.GuardPolicy policy) {
        LiveContracts.GuardPolicy effPolicy = policy != null ? policy : LiveContracts.GuardPolicy.SAFE;
        if (decision == null) {
            return new LiveContracts.SafetyVerdict(false, false, 100, false, false, "No step decision provided");
        }
        String effWin = (liveWindowTitle != null && !liveWindowTitle.isBlank())
                ? liveWindowTitle : decision.activeWindowTitle;
        if ("cli".equalsIgnoreCase(decision.action)
                || "open_url".equalsIgnoreCase(decision.action)
                || "open_app".equalsIgnoreCase(decision.action)) {
            String toolName = decision.directOpKind.isEmpty() ? decision.action : decision.directOpKind;
            String argsJson = "{\"target\":" + Brain.js(decision.directOpArg.isEmpty() ? decision.text : decision.directOpArg)
                    + ",\"action\":" + Brain.js(decision.action)
                    + ",\"windowTitle\":" + Brain.js(decision.activeWindowTitle) + "}";
            return LiveSafetyScorer.evaluateToolCall(toolName, argsJson, decision.visibleScreenText, effWin, effPolicy);
        }
        String evalAction = "click_and_type".equalsIgnoreCase(decision.action) ? "type" : decision.action;
        return LiveSafetyScorer.evaluate(
                decision.selectedCandidate,
                evalAction,
                decision.text,
                decision.visibleScreenText,
                effWin,
                decision.expectedDisplayIndex,
                effPolicy);
    }

    public ExecutionResult runDesktopStep(String goal, long runEpoch) {
        return runDesktopStep(goal, runEpoch, null, defaultHideUi, defaultShowUi);
    }

    public ExecutionResult runDesktopStep(String goal, long runEpoch, SafetyCheckCallback safetyCheck,
                                          Runnable hideFloatingUi, Runnable showFloatingUi) {
        StepDecision decision = decideNextStep(goal, runEpoch, hideFloatingUi, showFloatingUi);
        if (!decision.ok) {
            return decision.aborted
                    ? ExecutionResult.aborted(decision.error)
                    : ExecutionResult.failed(decision.route, decision.error, 0L);
        }
        if (decision.done) {
            return ExecutionResult.ok(Route.NONE, decision.text, 0, 0, 0L);
        }
        if (safetyCheck != null && !safetyCheck.isApproved(decision)) {
            return ExecutionResult.failed(decision.route, "Blocked or denied by safety policy", 0L);
        }
        return executeDecision(decision, runEpoch);
    }

    public String runVisualTask(String goal, int maxSteps, long runEpoch) {
        return runVisualTask(goal, maxSteps, runEpoch, null, defaultHideUi, defaultShowUi, null);
    }

    public String runVisualTask(String goal, int maxSteps, long runEpoch,
                                SafetyCheckCallback safetyCheck,
                                Runnable hideFloatingUi,
                                Runnable showFloatingUi) {
        return runVisualTask(goal, maxSteps, runEpoch, safetyCheck, hideFloatingUi, showFloatingUi, null);
    }

    /**
     * Multi-step autonomous visual control loop for native and Electron/CEF apps.
     * Each iteration hides floating UI, captures the full active display with Set-of-Marks
     * badges, asks a real Vision model for the next atomic step (badge ID or [0..1000] coords),
     * validates via {@code safetyCheck}, executes via real foreground clicks/typing/hotkeys,
     * settles 750ms, and repeats until {@code "action": "done"} or {@code maxSteps}.
     */
    public String runVisualTask(String goal, int maxSteps, long runEpoch,
                                SafetyCheckCallback safetyCheck,
                                Runnable hideFloatingUi,
                                Runnable showFloatingUi,
                                java.util.function.Consumer<String> onStepStatus) {
        String cleanGoal = goal == null ? "" : goal.trim();
        if (cleanGoal.isEmpty()) return "Empty visual goal.";
        int limit = maxSteps > 0 ? Math.min(maxSteps, 16) : DEFAULT_VISUAL_MAX_STEPS;
        List<String> history = new ArrayList<>();
        String lastSummary = "";

        for (int step = 1; step <= limit; step++) {
            if (!isEpochExact(runEpoch)) {
                System.out.println("[proton] clicker aborted at step " + step + " (stale run epoch)");
                return "Stopped (user aborted at step " + step + ").";
            }

            if (step == 1) {
                StepDecision cli = trySolveDirectCli(cleanGoal);
                if (cli != null) {
                    if (safetyCheck != null && !safetyCheck.isApproved(cli)) {
                        return "Blocked or denied by safety policy.";
                    }
                    ExecutionResult cliRes = executeDecision(cli, runEpoch);
                    System.out.println("[proton] clicker step 1: " + cli.action
                            + " (0,0) text=\"" + safeInline(cli.directOpArg, 48) + "\" enter=false -> "
                            + (cliRes.ok ? cliRes.summary : cliRes.error));
                    return cliRes.ok ? cliRes.summary : ("Failed: " + cliRes.error);
                }
            }

            if (onStepStatus != null) {
                try {
                    onStepStatus.accept("Step " + step + "/" + limit + ": scanning screen\u2026");
                } catch (Throwable ignored) {}
            }

            ScanResult scan = scanScreen(hideFloatingUi, showFloatingUi);
            if (scan == null || !scan.allowed) {
                String reason = scan == null ? "Screen scan unavailable" : scan.blockedReason;
                System.out.println("[proton] clicker step " + step + ": blocked -> " + safeInline(reason, 120));
                return "Blocked: " + reason;
            }
            if (!isEpochExact(runEpoch)) {
                return "Stopped (user aborted).";
            }

            StepDecision decision = decideFromScan(cleanGoal, scan, runEpoch, history, step, limit);
            if (decision.aborted || !isEpochExact(runEpoch)) {
                System.out.println("[proton] clicker step " + step + ": aborted");
                return "Stopped (user aborted).";
            }
            if (!decision.ok) {
                String err = decision.error.isEmpty() ? "Could not determine next step" : decision.error;
                System.out.println("[proton] clicker step " + step + ": error -> " + safeInline(err, 160));
                if (onStepStatus != null) {
                    try { onStepStatus.accept(safeInline(err, 140)); } catch (Throwable ignored) {}
                }
                return err.startsWith("Vision API error") ? err : ("Stopped at step " + step + ": " + err);
            }

            int lx = decision.selectedCandidate != null ? decision.selectedCandidate.x() : 0;
            int ly = decision.selectedCandidate != null ? decision.selectedCandidate.y() : 0;
            String logText = "hotkey".equalsIgnoreCase(decision.action) ? decision.keys : decision.text;
            String logReason = decision.reason.isEmpty() ? decision.text : decision.reason;
            String logModel = decision.modelUsed.isEmpty() ? "unknown" : decision.modelUsed;
            System.out.println("[proton] clicker step " + step + " (" + logModel + "): " + decision.action
                    + " (" + lx + "," + ly + ") text=\"" + safeInline(logText, 64)
                    + "\" enter=" + decision.pressEnter + " -> " + safeInline(logReason, 100));

            if (decision.done || "done".equalsIgnoreCase(decision.action)) {
                lastSummary = decision.reason.isEmpty()
                        ? (decision.text.isEmpty() ? "Task complete." : decision.text)
                        : decision.reason;
                if (onStepStatus != null) {
                    try { onStepStatus.accept(lastSummary); } catch (Throwable ignored) {}
                }
                return lastSummary;
            }

            if (onStepStatus != null) {
                try {
                    onStepStatus.accept("Step " + step + "/" + limit + ": " + safeInline(logReason, 90));
                } catch (Throwable ignored) {}
            }

            if (safetyCheck != null && !safetyCheck.isApproved(decision)) {
                return "Blocked or denied at step " + step + ": " + logReason;
            }

            ExecutionResult exec = executeDecision(decision, runEpoch);
            if (exec.aborted || !isEpochExact(runEpoch)) {
                return "Stopped (user aborted).";
            }
            if (!exec.ok) {
                String histErr = "Step " + step + ": FAILED " + decision.action + " (" + safeInline(exec.error, 80) + ")";
                history.add(histErr);
                if (exec.verificationFailed && step < limit) {
                    sleepInterruptible(350L, runEpoch);
                    continue;
                }
                return "Failed at step " + step + ": " + exec.error;
            }

            lastSummary = exec.summary.isEmpty() ? logReason : exec.summary;
            StringBuilder h = new StringBuilder("Step ").append(step).append(": ")
                    .append(decision.action);
            if (lx > 0 || ly > 0) h.append(" at (").append(lx).append(',').append(ly).append(')');
            if (!logText.isEmpty()) h.append(" \"").append(safeInline(logText, 48)).append('"');
            if (decision.pressEnter) h.append(" + Enter");
            if (!logReason.isEmpty()) h.append(" -> ").append(safeInline(logReason, 70));
            history.add(h.toString());

            // Post-action UI settle: 550ms normally, 800ms after enter==true searches
            long settleMs = decision.pressEnter ? STEP_SETTLE_AFTER_ENTER_MS : STEP_SETTLE_MS;
            sleepInterruptible(settleMs, runEpoch);
        }

        return lastSummary.isEmpty()
                ? ("Reached max steps (" + limit + ") for: " + cleanGoal)
                : (lastSummary + " (reached " + limit + " steps)");
    }

    /* ============================================================
     *  CLI / OS & CDP DOM DIRECT FAST-PATHS (NO SCREENSHOT)
     * ============================================================ */

    private StepDecision trySolveDirectCli(String goal) {
        String lo = goal.toLowerCase(Locale.ROOT).trim();
        String[] fg = activeProcAndTitle(null);
        int displayIdx = resolveDefaultDisplayIndex();

        // Reject compound UI goals from CLI fast-path so visual steps run normally
        boolean hasCompoundClause = lo.contains(" and ") || lo.contains(" then ");

        if (!hasCompoundClause) {
            if (lo.matches("^(?:please\\s+)?(unmute|mute)(?:\\s+(?:the\\s+)?(?:audio|sound|volume|pc|mic))?\\.?$")) {
                boolean mute = !lo.contains("unmute");
                return cliDecision("mute", mute ? "true" : "false",
                        mute ? "Mute audio" : "Unmute audio", fg[1], displayIdx);
            }
            if (lo.matches("^(?:set|change|adjust)?\\s*volume\\s*(?:to)?\\s*\\d{1,3}\\s*%?\\.?$")) {
                Matcher m = PCT_RX.matcher(lo);
                if (m.find()) {
                    return cliDecision("volume_set", m.group(1), "Set volume to " + m.group(1) + "%", fg[1], displayIdx);
                }
            }
            if (lo.matches("^(?:turn\\s+up|increase|raise)\\s+(?:the\\s+)?volume\\.?$|^volume\\s+up\\.?$")) {
                return cliDecision("volume_delta", "10", "Increase volume", fg[1], displayIdx);
            }
            if (lo.matches("^(?:turn\\s+down|decrease|lower)\\s+(?:the\\s+)?volume\\.?$|^volume\\s+down\\.?$")) {
                return cliDecision("volume_delta", "-10", "Decrease volume", fg[1], displayIdx);
            }
            if (lo.matches("^(?:set|change|adjust)?\\s*brightness\\s*(?:to)?\\s*\\d{1,3}\\s*%?\\.?$")) {
                Matcher m = PCT_RX.matcher(lo);
                if (m.find()) {
                    return cliDecision("brightness_set", m.group(1), "Set brightness to " + m.group(1) + "%", fg[1], displayIdx);
                }
            }
            if (lo.matches("^(?:turn\\s+up|increase|raise)\\s+(?:the\\s+)?brightness\\.?$|^brightness\\s+up\\.?$")) {
                return cliDecision("brightness_delta", "12", "Increase brightness", fg[1], displayIdx);
            }
            if (lo.matches("^(?:turn\\s+down|decrease|lower)\\s+(?:the\\s+)?brightness\\.?$|^brightness\\s+down\\.?$")) {
                return cliDecision("brightness_delta", "-12", "Decrease brightness", fg[1], displayIdx);
            }
            if (lo.matches("^lock\\s+(?:the\\s+)?(?:pc|computer|screen|workstation)\\.?$")) {
                return cliDecision("lock_pc", "", "Lock PC", fg[1], displayIdx);
            }
            if (lo.matches("^(?:empty|clear)\\s+(?:the\\s+)?recycle\\s+bin\\.?$")) {
                return cliDecision("empty_recycle_bin", "", "Empty Recycle Bin", fg[1], displayIdx);
            }

            if (lo.matches("^(?:open|go\\s+to|navigate\\s+to|visit)\\s+\\S+$")) {
                String arg = goal.replaceFirst("(?i)^(?:open|go\\s+to|navigate\\s+to|visit)\\s+", "").trim();
                Matcher um = URL_RX.matcher(arg);
                if (um.matches() || arg.startsWith("http://") || arg.startsWith("https://")) {
                    ClickCandidate c = new ClickCandidate(0, "cdp", arg, "url", 0, 0, 0, 0, fg[1]);
                    return new StepDecision(
                            true, false, false, false, Route.CDP_DOM, c, "open_url", arg,
                            0.98, true, "", fg[1], fg[1], displayIdx, "cli", "", null, "open_url", arg);
                }
            }

            if (lo.matches("^(?:open|launch|start)\\s+[a-z0-9 ._+-]{2,36}$")
                    && !lo.contains("menu") && !lo.contains("tab") && !lo.contains("settings")
                    && !lo.contains("button") && !lo.contains("link") && !lo.contains("file")) {
                String app = goal.replaceFirst("(?i)^(?:open|launch|start)\\s+", "").trim();
                ClickCandidate c = new ClickCandidate(0, "cli", app, "app", 0, 0, 0, 0, fg[1]);
                return new StepDecision(
                        true, false, false, false, Route.CLI, c, "open_app", app,
                        0.92, true, "", fg[1], fg[1], displayIdx, "cli", "", null, "open_app", app);
            }
        }
        return null;
    }

    private StepDecision cliDecision(String opKind, String opArg, String label, String winTitle, int displayIdx) {
        ClickCandidate c = new ClickCandidate(0, "cli", label, "system", 0, 0, 0, 0, winTitle);
        return new StepDecision(
                true, false, false, false, Route.CLI, c, "cli", label,
                0.98, true, "", winTitle, winTitle, displayIdx, "cli", "", null, opKind, opArg);
    }

    private StepDecision trySolveDirectCdp(String goal, long runEpoch) {
        if (!CdpBrowserKit.enabled) return null;
        String[] fg = activeProcAndTitle(null);
        if (checkPrivacyShield(fg[0], fg[1], null) != null) return null;
        String procLo = fg[0].toLowerCase(Locale.ROOT);
        boolean fgIsBrowser = procLo.contains("brave") || procLo.contains("chrome") || procLo.contains("msedge");
        if (!fgIsBrowser && !CdpBrowserKit.hasAttachedSession()) return null;

        if (!CdpBrowserKit.ensureConnected(resolveBrain())) return null;
        if (!isEpochExact(runEpoch)) return null;

        String lo = goal.toLowerCase(Locale.ROOT).trim();
        int displayIdx = resolveDefaultDisplayIndex();

        if (lo.matches("^scroll\\s+(?:page\\s+)?(up|down)$")) {
            String dir = lo.contains("up") ? "up" : "down";
            return new StepDecision(
                    true, false, false, false, Route.CDP_DOM, null, "scroll", dir,
                    0.96, true, "", fg[1], fg[1], displayIdx, "cdp", "", null, "", "");
        }

        try {
            CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
            if (dom == null || dom.labelsById.isEmpty()) return null;
            if (PrivacyShield.isExcludedWindow(fg[0], dom.title)) return null;

            String action = "click";
            String textArg = "";
            String query;
            if (lo.startsWith("type ")) {
                String[] parsedType = parseTypeGoal(goal);
                if (parsedType == null) return null;
                action = "type";
                textArg = parsedType[0];
                query = parsedType[1];
            } else {
                query = extractQuotedOrTargetPhrase(goal);
            }
            if (query.isEmpty()) return null;

            int bestId = -1;
            double bestScore = 0.0;
            int ties = 0;
            String qNorm = query.toLowerCase(Locale.ROOT).trim();

            for (Map.Entry<Integer, String> entry : dom.labelsById.entrySet()) {
                String lbl = entry.getValue() == null ? "" : entry.getValue().trim();
                if (lbl.isEmpty()) continue;
                String lNorm = lbl.toLowerCase(Locale.ROOT);
                double sc = 0.0;
                if (lNorm.equals(qNorm)) {
                    sc = 1.0;
                } else if (qNorm.length() >= 4 && lNorm.contains(qNorm)) {
                    sc = 0.85 + 0.10 * qNorm.length() / Math.max(1, lNorm.length());
                }
                if (sc > bestScore + 0.02) {
                    bestScore = sc;
                    bestId = entry.getKey();
                    ties = 0;
                } else if (sc > 0.0 && Math.abs(sc - bestScore) <= 0.02) {
                    ties++;
                }
            }

            if (bestId > 0 && bestScore >= 0.90 && ties == 0) {
                String resolvedLbl = dom.labelsById.getOrDefault(bestId, query);
                String visibleText = "";
                try { visibleText = CdpBrowserKit.extractText(1000); } catch (Throwable ignored) {}
                if (visibleText.isEmpty()) visibleText = dom.title + "\n" + dom.compactMap;

                Rectangle winBounds = activeWindowBounds();
                Rectangle screenRef = winBounds != null ? winBounds : ScreenCoords.primaryLogicalBounds();
                int[] rect = fetchSingleCdpRect(bestId);
                int cx, cy, cw, ch;
                if (rect != null && rect.length >= 4) {
                    cx = clamp(rect[0], screenRef.x, screenRef.x + Math.max(1, screenRef.width) - 1);
                    cy = clamp(rect[1], screenRef.y, screenRef.y + Math.max(1, screenRef.height) - 1);
                    cw = Math.max(8, rect[2]);
                    ch = Math.max(8, rect[3]);
                } else {
                    cx = screenRef.x + Math.max(1, screenRef.width) / 2;
                    cy = screenRef.y + Math.max(1, screenRef.height) / 2;
                    cw = 40;
                    ch = 24;
                }
                int domDisplay = resolveDisplayIndex(cx, cy);

                Map<Integer, Integer> cdpMap = Collections.singletonMap(bestId, bestId);
                ClickCandidate cand = new ClickCandidate(
                        bestId, "cdp", resolvedLbl, "dom", cx, cy, cw, ch,
                        dom.title.isEmpty() ? fg[1] : dom.title);

                // Build minimal scan wrapper so executeDecision knows candidateToCdpId
                ScanResult cdpOnlyScan = new ScanResult(
                        true, "", Collections.singletonList(cand),
                        "[" + bestId + "] dom \"" + resolvedLbl + "\" (" + cx + "," + cy + ")",
                        new byte[0], "", 0, 0, screenRef, fg[0],
                        dom.title.isEmpty() ? fg[1] : dom.title, domDisplay,
                        visibleText, true, 1L, cdpMap, Collections.emptyMap());

                return new StepDecision(
                        true, false, false, false, Route.CDP_DOM, cand, action, textArg,
                        bestScore, true, "Direct CDP DOM match", visibleText,
                        cdpOnlyScan.activeWindowTitle, domDisplay, "cdp-dom", "", cdpOnlyScan, "", "");
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /* ============================================================
     *  CANDIDATE GATHERING & IMAGE PREPARATION
     * ============================================================ */

    private void collectCdpCandidates(List<ClickCandidate> out, Map<Integer, Integer> cdpIdMap,
                                      StringBuilder visibleText, String fgProc, String fgTitle,
                                      Rectangle activeWinBounds, Rectangle captureBounds) {
        try {
            CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
            if (dom == null || dom.labelsById.isEmpty()) return;
            if (PrivacyShield.isExcludedWindow(fgProc, dom.title)) return;
            if (!dom.title.isEmpty() && !dom.title.equals(fgTitle)) {
                visibleText.append(dom.title).append('\n');
            }
            try {
                String pageTxt = CdpBrowserKit.extractText(1000);
                if (pageTxt != null && !pageTxt.isEmpty()) {
                    visibleText.append(pageTxt).append('\n');
                }
            } catch (Throwable ignored) {}

            Map<Integer, int[]> rectMap = fetchCdpRects();
            Rectangle clampBox = activeWinBounds != null ? activeWinBounds : captureBounds;
            String winTitle = dom.title.isEmpty() ? fgTitle : dom.title;

            for (Map.Entry<Integer, String> e : dom.labelsById.entrySet()) {
                if (out.size() >= MAX_CANDIDATES) break;
                int domId = e.getKey();
                String label = cleanLabel(e.getValue());
                if (label.isEmpty()) continue;

                int[] rect = rectMap.get(domId);
                int cx, cy, w, h;
                if (rect != null && rect.length >= 4) {
                    cx = clamp(rect[0], clampBox.x, clampBox.x + Math.max(1, clampBox.width) - 1);
                    cy = clamp(rect[1], clampBox.y, clampBox.y + Math.max(1, clampBox.height) - 1);
                    w = Math.max(8, rect[2]);
                    h = Math.max(8, rect[3]);
                } else {
                    cx = clampBox.x + Math.max(1, clampBox.width) / 2;
                    cy = clampBox.y + Math.max(1, clampBox.height) / 2;
                    w = 32;
                    h = 20;
                }

                int nextId = out.size() + 1;
                String role = parseCdpRole(dom.compactMap, domId);
                out.add(new ClickCandidate(nextId, "cdp", label, role, cx, cy, w, h, winTitle));
                cdpIdMap.put(nextId, domId);
            }
        } catch (Throwable ignored) {}
    }

    private Map<Integer, int[]> fetchCdpRects() {
        Map<Integer, int[]> map = new LinkedHashMap<>();
        try {
            String js = "(() => {"
                    + "const sx = typeof window.screenX === 'number' ? window.screenX : 0;"
                    + "const sy = typeof window.screenY === 'number' ? window.screenY : 0;"
                    + "const tc = Math.max(0, (window.outerHeight || window.innerHeight || 0) - (window.innerHeight || 0));"
                    + "const lc = Math.max(0, ((window.outerWidth || window.innerWidth || 0) - (window.innerWidth || 0)) / 2);"
                    + "const els = document.querySelectorAll('[data-proton-id]');"
                    + "const res = [];"
                    + "for (const el of els) {"
                    + "  const id = parseInt(el.getAttribute('data-proton-id') || '0', 10);"
                    + "  if (!id) continue;"
                    + "  const r = el.getBoundingClientRect();"
                    + "  res.push([id, Math.round(sx + lc + r.left + r.width/2), Math.round(sy + tc + r.top + r.height/2), Math.round(r.width), Math.round(r.height)]);"
                    + "}"
                    + "return JSON.stringify(res);"
                    + "})()";
            String raw = CdpBrowserKit.evalJson(js, 1200);
            if (raw == null || raw.isEmpty()) return map;
            Object parsed = parseJsonSafe(raw);
            if (parsed instanceof List) {
                for (Object item : (List<?>) parsed) {
                    if (!(item instanceof List)) continue;
                    List<?> row = (List<?>) item;
                    if (row.size() < 5) continue;
                    int id = AppState.iv(row.get(0), 0);
                    int x = AppState.iv(row.get(1), 0);
                    int y = AppState.iv(row.get(2), 0);
                    int w = AppState.iv(row.get(3), 24);
                    int h = AppState.iv(row.get(4), 20);
                    if (id > 0) map.put(id, new int[]{x, y, w, h});
                }
            }
        } catch (Throwable ignored) {}
        return map;
    }

    private int[] fetchSingleCdpRect(int domId) {
        if (domId <= 0) return null;
        try {
            String js = "(() => {"
                    + "const el = document.querySelector('[data-proton-id=\"" + domId + "\"]');"
                    + "if (!el) return '';"
                    + "const sx = typeof window.screenX === 'number' ? window.screenX : 0;"
                    + "const sy = typeof window.screenY === 'number' ? window.screenY : 0;"
                    + "const tc = Math.max(0, (window.outerHeight || window.innerHeight || 0) - (window.innerHeight || 0));"
                    + "const lc = Math.max(0, ((window.outerWidth || window.innerWidth || 0) - (window.innerWidth || 0)) / 2);"
                    + "const r = el.getBoundingClientRect();"
                    + "return JSON.stringify([Math.round(sx + lc + r.left + r.width/2), Math.round(sy + tc + r.top + r.height/2), Math.round(r.width), Math.round(r.height)]);"
                    + "})()";
            String raw = CdpBrowserKit.evalJson(js, 800);
            if (raw == null || raw.isEmpty()) return null;
            Object parsed = parseJsonSafe(raw);
            if (parsed instanceof List) {
                List<?> row = (List<?>) parsed;
                if (row.size() >= 4) {
                    return new int[]{
                            AppState.iv(row.get(0), 0),
                            AppState.iv(row.get(1), 0),
                            AppState.iv(row.get(2), 32),
                            AppState.iv(row.get(3), 24)
                    };
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private void collectUiaCandidates(UiaBridge.UiaSnapshot uiaSnap, List<ClickCandidate> out,
                                      Map<Integer, String> uiaTagMap, StringBuilder visibleText, String fgTitle) {
        if (uiaSnap == null || uiaSnap.elements == null || uiaSnap.elements.isEmpty()) return;
        for (UiaBridge.UiaElement el : uiaSnap.elements) {
            if (out.size() >= MAX_CANDIDATES) break;
            if (el == null) continue;
            String label = cleanLabel(el.name);
            if (label.isEmpty()) continue;

            int nextId = out.size() + 1;
            String source = el.isTaskbar ? "uia_taskbar" : "uia";
            String role = (el.type == null || el.type.isEmpty()) ? "Control" : el.type;
            int w = el.bounds != null && el.bounds.width > 0 ? el.bounds.width : 24;
            int h = el.bounds != null && el.bounds.height > 0 ? el.bounds.height : 20;
            String tag = (el.tag != null && !el.tag.isEmpty()) ? el.tag : String.valueOf(el.id);

            out.add(new ClickCandidate(nextId, source, label, role, el.cx, el.cy, w, h, fgTitle));
            uiaTagMap.put(nextId, tag);
            visibleText.append(label).append(' ');
        }
    }

    private void collectOcrCandidates(UiaBridge.UiaSnapshot uiaSnap, BufferedImage redactedImg, Rectangle captureBounds,
                                      List<ClickCandidate> out, StringBuilder visibleText, String fgTitle) {
        try {
            ScreenMap smap = UiaOcrBridge.buildScreenMap(uiaSnap, redactedImg, captureBounds);
            if (smap == null || smap.elements == null) return;
            for (ScreenMap.ScreenElement el : smap.elements) {
                if (out.size() >= MAX_CANDIDATES) break;
                if (el == null || !el.fromOcr) continue;
                String label = cleanLabel(el.label);
                if (label.length() < 2) continue;
                int nextId = out.size() + 1;
                int w = el.bounds != null && el.bounds.width > 0 ? el.bounds.width : 24;
                int h = el.bounds != null && el.bounds.height > 0 ? el.bounds.height : 16;
                out.add(new ClickCandidate(nextId, "ocr", label, "OcrText", el.cx, el.cy, w, h, fgTitle));
                visibleText.append(label).append(' ');
            }
        } catch (Throwable ignored) {}
    }

    private static BufferedImage scaleDownMaxWidth(BufferedImage src, int maxWidth) {
        BufferedImage rgb = TurboVision.toRgb(src);
        if (rgb == null) return null;
        int w = Math.max(1, rgb.getWidth());
        int h = Math.max(1, rgb.getHeight());
        int cap = maxWidth > 0 ? maxWidth : MAX_IMAGE_DIM_PX;
        if (w <= cap) return rgb;

        double ratio = (double) cap / w;
        int nw = cap;
        int nh = Math.max(1, (int) Math.round(h * ratio));
        BufferedImage dst = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(rgb, 0, 0, nw, nh, null);
        g.dispose();
        return dst;
    }

    private static BufferedImage drawSetOfMarks(BufferedImage baseImg, List<ClickCandidate> candidates,
                                                Rectangle displayBounds) {
        if (baseImg == null) return null;
        int w = Math.max(1, baseImg.getWidth());
        int h = Math.max(1, baseImg.getHeight());
        BufferedImage copy = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = copy.createGraphics();
        g.drawImage(baseImg, 0, 0, null);
        if (candidates != null && !candidates.isEmpty() && displayBounds != null
                && displayBounds.width > 0 && displayBounds.height > 0) {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            Font badgeFont = new Font("SansSerif", Font.BOLD, Math.max(9, Math.min(12, h / 65)));
            g.setFont(badgeFont);
            FontMetrics fm = g.getFontMetrics();
            int drawn = 0;
            for (ClickCandidate c : candidates) {
                if (drawn >= 45 || c == null || c.id() <= 0) continue;
                if (!displayBounds.contains(c.x(), c.y())) continue;
                int px = (int) Math.round(((double) (c.x() - displayBounds.x) / displayBounds.width) * w);
                int py = (int) Math.round(((double) (c.y() - displayBounds.y) / displayBounds.height) * h);
                String num = String.valueOf(c.id());
                int tw = fm.stringWidth(num);
                int bw = Math.max(15, tw + 6);
                int bh = Math.max(13, fm.getAscent() + 2);
                int bx = clamp(px - bw / 2, 1, Math.max(1, w - bw - 1));
                int by = clamp(py - bh / 2, 1, Math.max(1, h - bh - 1));
                g.setColor(new Color(14, 18, 30, 215));
                g.fillRoundRect(bx, by, bw, bh, 5, 5);
                g.setColor(new Color(56, 189, 248, 240));
                g.setStroke(new BasicStroke(1.0f));
                g.drawRoundRect(bx, by, bw, bh, 5, 5);
                g.setColor(Color.WHITE);
                g.drawString(num, bx + (bw - tw) / 2, by + bh - 3);
                drawn++;
            }
        }
        g.dispose();
        return copy;
    }

    /**
     * Converts normalized [0..1000] screenshot coordinates strictly using Java AWT logical
     * display bounds so Windows 11 HiDPI scaling never causes click drift.
     */
    public static int[] normToLogical(double nx, double ny, Rectangle displayBounds) {
        Rectangle bounds = (displayBounds != null && displayBounds.width > 0 && displayBounds.height > 0)
                ? displayBounds
                : defaultDisplayLogicalBounds();
        float fx = (float) (Math.max(0.0, Math.min(1000.0, nx)) / 1000.0);
        float fy = (float) (Math.max(0.0, Math.min(1000.0, ny)) / 1000.0);
        int logicalX = bounds.x + Math.round(fx * bounds.width);
        int logicalY = bounds.y + Math.round(fy * bounds.height);
        logicalX = clamp(logicalX, bounds.x, bounds.x + Math.max(1, bounds.width) - 1);
        logicalY = clamp(logicalY, bounds.y, bounds.y + Math.max(1, bounds.height) - 1);
        return new int[]{logicalX, logicalY};
    }

    private static Rectangle defaultDisplayLogicalBounds() {
        if (GraphicsEnvironment.isHeadless()) return new Rectangle(0, 0, 1920, 1080);
        try {
            return GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
        } catch (Throwable ignored) {
            return ScreenCoords.primaryLogicalBounds();
        }
    }

    private static boolean isChromiumOrElectronApp(String proc, String title) {
        String p = proc == null ? "" : proc.toLowerCase(Locale.ROOT);
        String t = title == null ? "" : title.toLowerCase(Locale.ROOT);
        return p.contains("spotify") || t.contains("spotify")
                || p.contains("discord") || p.contains("code") || t.contains("visual studio code")
                || p.contains("slack") || p.contains("whatsapp") || p.contains("telegram")
                || p.contains("chrome") || p.contains("brave") || p.contains("msedge")
                || p.contains("notion") || p.contains("obsidian") || p.contains("teams")
                || p.contains("signal") || p.contains("figma") || p.contains("electron");
    }

    private static String formatCandidateList(List<ClickCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) return "(none)";
        StringBuilder sb = new StringBuilder();
        for (ClickCandidate c : candidates) {
            sb.append('[').append(c.id()).append("] ")
              .append(c.role()).append(" \"")
              .append(c.label().replace('"', '\'')).append("\" (")
              .append(c.x()).append(',').append(c.y()).append(")\n");
        }
        return sb.toString().trim();
    }

    /* ============================================================
     *  VISION MODEL ACTION PICKER & PRE-CLICK VERIFICATION
     * ============================================================ */

    private static final class PickPayload {
        int id;
        String action = "";
        String text = "";
        boolean enter;
        String keys = "";
        String reason = "";
        double confidence = 0.0;
        boolean hasFallbackPoint;
        double normX;
        double normY;
        String modelUsed = "";
    }

    private static final class VerifyOutcome {
        final boolean confirmed;
        final String reason;
        VerifyOutcome(boolean confirmed, String reason) {
            this.confirmed = confirmed;
            this.reason = reason == null ? "" : reason;
        }
    }

    private PickPayload queryFastPicker(String goal, ScanResult scan, long runEpoch,
                                        List<String> stepHistory, int stepNum, int maxSteps) throws Exception {
        StringBuilder histBlock = new StringBuilder();
        if (stepHistory != null && !stepHistory.isEmpty()) {
            histBlock.append("Previous steps taken:\n");
            int start = Math.max(0, stepHistory.size() - 6);
            for (int i = start; i < stepHistory.size(); i++) {
                histBlock.append("- ").append(stepHistory.get(i)).append('\n');
            }
            histBlock.append('\n');
        }

        String prompt = "You are controlling a Windows 11 desktop.\n"
                + "The screenshot represents the full screen in normalized coordinates 0..1000 (x=0,y=0 top-left, x=1000,y=1000 bottom-right).\n"
                + "Goal: " + safeInline(goal, 260) + "\n"
                + "Step: " + stepNum + " of " + maxSteps + "\n"
                + "Active window: " + safeInline(scan.activeWindowTitle, 140)
                + (scan.activeWindowProc.isEmpty() ? "" : " (" + scan.activeWindowProc + ")") + "\n"
                + histBlock
                + (scan.candidates.isEmpty() ? "" : "Optional UI badges drawn on the screenshot (may be incomplete on Electron/CEF apps):\n" + scan.compactCandidatesText + "\n\n")
                + "Return ONE JSON object for the single next action to advance the goal:\n"
                + "{\"action\":\"click|double_click|click_and_type|hotkey|scroll|wait|done\",\"x\":450,\"y\":55,\"text\":\"blue\",\"enter\":true,\"keys\":\"CTRL+K\",\"reason\":\"Click Spotify search bar and search for blue\"}\n"
                + "Rules:\n"
                + "- To search or type into any app (Spotify, Chrome, Discord, etc.), ALWAYS use \"click_and_type\" with exact (x, y) of the text input box (or \"hotkey\" like \"CTRL+K\" / \"CTRL+L\" followed by \"click_and_type\"). Never assume an input box is already focused.\n"
                + "- Return \"done\" ONLY when the screenshot visually confirms the goal is completed (e.g., the song is visibly playing in Spotify's bottom playback bar).\n"
                + "- Reply ONLY with valid JSON. No markdown, no prose.";

        ModelReply reply = callFastVisionModel(prompt, scan.jpegBase64, FAST_PICK_MAX_TOKENS, runEpoch, true);
        PickPayload parsed = parsePickJson(reply.text, reply.modelUsed);
        if (parsed != null) {
            return parsed;
        }
        String snippet = safeInline(redactSecrets(reply.text), 160);
        System.out.println("[proton] clicker parse/empty (" + reply.modelUsed + "): " + snippet);
        throw new IOException("Vision API error parse (" + reply.modelUsed + "): " + snippet);
    }

    private PickPayload queryViaDecisionsApi(String goal, ScanResult scan, long runEpoch) throws Exception {
        if (!isEpochExact(runEpoch)) throw new CompanionAbort();
        String gKey = resolveGoogleKey();
        if (gKey.isEmpty()) return null;

        try {
            StringBuilder inputArr = new StringBuilder("[");
            if (scan.jpegBase64 != null && !scan.jpegBase64.isEmpty()) {
                inputArr.append("{\"inline_data\":{\"mime_type\":\"image/jpeg\",\"data\":")
                        .append(Brain.js(scan.jpegBase64)).append("}},");
            }
            String contextText = "PROTON desktop decision picker.\n"
                    + "Goal: " + safeInline(goal, 220) + "\n"
                    + "Active window: " + safeInline(scan.activeWindowTitle, 120) + "\n"
                    + "Candidates:\n" + scan.compactCandidatesText;
            inputArr.append("{\"text\":").append(Brain.js(contextText)).append("}]");

            StringBuilder questions = new StringBuilder("{");
            boolean hasCandidates = scan.candidates != null && !scan.candidates.isEmpty();
            if (hasCandidates) {
                int cap = Math.min(MAX_DECISION_CANDIDATES, scan.candidates.size());
                StringBuilder criteria = new StringBuilder("[");
                for (int i = 0; i < cap; i++) {
                    if (i > 0) criteria.append(',');
                    criteria.append(Brain.js(String.valueOf(scan.candidates.get(i).id())));
                }
                if (cap > 0) criteria.append(',');
                criteria.append("\"0\"]");

                questions.append("\"candidate_id\":{\"type\":\"choice\",")
                         .append("\"instructions\":").append(Brain.js(
                                 "Select the single numbered UI candidate ID best matching the user's goal, or \"0\" if none/done/scroll."))
                         .append(",\"criteria\":").append(criteria).append("},");
            }
            questions.append("\"action\":{\"type\":\"choice\",")
                     .append("\"instructions\":").append(Brain.js(
                             "Select the single best action to take next for the user's goal."))
                     .append(",\"criteria\":[\"click\",\"type\",\"scroll\",\"done\"]}}");

            String body = "{\"model\":" + Brain.js(DECISIONS_MODEL)
                    + ",\"input\":" + inputArr
                    + ",\"questions\":" + questions + "}";

            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("x-goog-api-key", gKey);

            NetKit.HttpRes res = NetKit.postJson(
                    DECISIONS_ENDPOINT, body, headers, 4000, 12_000, false, () -> !isEpochExact(runEpoch));
            if (res.statusCode < 200 || res.statusCode >= 300) {
                System.out.println("[proton] decisions API fallback -> " + DEFAULT_FAST_MODEL
                        + " (" + res.statusCode + ")");
                return null;
            }

            Object root = parseJsonSafe(res.body);
            if (!(root instanceof Map)) {
                System.out.println("[proton] decisions API fallback -> " + DEFAULT_FAST_MODEL + " (invalid-json)");
                return null;
            }

            Object actionAnsObj = Brain.dig(root, "answers", "action");
            String actionChoice = extractDecisionChoice(actionAnsObj);
            double actionConf = extractDecisionConfidence(actionAnsObj, actionChoice);
            String action = actionChoice.isEmpty() ? "" : normalizeAction(actionChoice);

            int chosenId = 0;
            double candConf = -1.0;
            if (hasCandidates) {
                Object candAnsObj = Brain.dig(root, "answers", "candidate_id");
                String candChoice = extractDecisionChoice(candAnsObj);
                candConf = extractDecisionConfidence(candAnsObj, candChoice);
                if (!candChoice.isEmpty()) {
                    chosenId = parseCandidateId(candChoice);
                }
            }

            if (action.isEmpty() && (!hasCandidates || chosenId == 0)) {
                System.out.println("[proton] decisions API fallback -> " + DEFAULT_FAST_MODEL + " (empty-answer)");
                return null;
            }
            if (action.isEmpty()) {
                action = goal.toLowerCase(Locale.ROOT).trim().startsWith("type ") ? "type" : "click";
            }

            PickPayload p = new PickPayload();
            p.id = chosenId;
            p.action = action;
            p.modelUsed = DECISIONS_MODEL;
            if (candConf >= 0.0) {
                p.confidence = Math.max(0.0, Math.min(1.0, candConf));
            } else if (actionConf >= 0.0) {
                p.confidence = Math.max(0.0, Math.min(1.0, actionConf));
            } else {
                p.confidence = 0.75;
            }

            if ("type".equals(action)) {
                p.text = extractTypeTextForDecision(goal);
            } else if ("scroll".equals(action)) {
                p.text = goal.toLowerCase(Locale.ROOT).contains("up") ? "up" : "down";
            } else {
                p.text = "";
            }
            return p;
        } catch (CompanionAbort ca) {
            throw ca;
        } catch (Throwable t) {
            if (!isEpochExact(runEpoch)) throw new CompanionAbort();
            System.out.println("[proton] decisions API fallback -> " + DEFAULT_FAST_MODEL
                    + " (" + safeInline(redactSecrets(t.getClass().getSimpleName()), 40) + ")");
            return null;
        }
    }

    private VerifyOutcome verifyViaDecisionsApi(String goal, ClickCandidate target, String action, String text,
                                                String currentWindowTitle, boolean winChanged,
                                                ScanResult scan, long runEpoch) {
        if (!isEpochExact(runEpoch)) {
            return new VerifyOutcome(false, "Aborted (stale run epoch)");
        }
        String gKey = resolveGoogleKey();
        if (gKey.isEmpty()) return null;

        try {
            StringBuilder inputArr = new StringBuilder("[");
            if (scan != null && scan.jpegBase64 != null && !scan.jpegBase64.isEmpty()) {
                inputArr.append("{\"inline_data\":{\"mime_type\":\"image/jpeg\",\"data\":")
                        .append(Brain.js(scan.jpegBase64)).append("}},");
            }
            String verifyContext = "Verify PROTON UI action before executing.\n"
                    + "Goal: " + safeInline(goal, 160) + "\n"
                    + "Action: " + action + (text == null || text.isEmpty() ? "" : " text=\"" + safeInline(text, 80) + "\"") + "\n"
                    + "Target: [" + target.id() + "] " + target.role() + " \"" + safeInline(target.label(), 80)
                    + "\" (" + target.x() + "," + target.y() + ")\n"
                    + (winChanged && scan != null ? "Window changed from: " + safeInline(scan.activeWindowTitle, 80) + "\n" : "")
                    + "Active window now: " + safeInline(currentWindowTitle, 120);
            inputArr.append("{\"text\":").append(Brain.js(verifyContext)).append("}]");

            String body = "{\"model\":" + Brain.js(DECISIONS_MODEL)
                    + ",\"input\":" + inputArr
                    + ",\"questions\":{\"confirm_click\":{\"type\":\"noul\","
                    + "\"instructions\":" + Brain.js(
                            "Is this target definitely the intended element to execute for the user's goal right now?")
                    + "}}}";

            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("x-goog-api-key", gKey);

            NetKit.HttpRes res = NetKit.postJson(
                    DECISIONS_ENDPOINT, body, headers, 4000, 12_000, false, () -> !isEpochExact(runEpoch));
            if (res.statusCode < 200 || res.statusCode >= 300) {
                System.out.println("[proton] decisions API fallback -> " + DEFAULT_FAST_MODEL
                        + " (" + res.statusCode + ")");
                return null;
            }

            Object root = parseJsonSafe(res.body);
            Object noulRaw = Brain.dig(root, "answers", "confirm_click", "noul");
            if (noulRaw == null) {
                System.out.println("[proton] decisions API fallback -> " + DEFAULT_FAST_MODEL + " (missing-noul)");
                return null;
            }
            double noul = parseDouble(noulRaw, -1.0);
            if (noul < 0.0 || noul > 1.0) {
                return null;
            }
            boolean confirmed = noul >= DECISIONS_NOUL_THRESHOLD;
            String note = String.format(Locale.ROOT, "Decisions API noul=%.2f", noul);
            return new VerifyOutcome(confirmed, note);
        } catch (Throwable t) {
            if (!isEpochExact(runEpoch)) {
                return new VerifyOutcome(false, "Aborted (stale run epoch)");
            }
            System.out.println("[proton] decisions API fallback -> " + DEFAULT_FAST_MODEL
                    + " (" + safeInline(redactSecrets(t.getClass().getSimpleName()), 40) + ")");
            return null;
        }
    }

    private VerifyOutcome runVerificationPass(String goal, ClickCandidate target, String action, String text,
                                              String currentWindowTitle, ScanResult scan, long runEpoch) {
        if (!isEpochExact(runEpoch)) {
            return new VerifyOutcome(false, "Aborted (stale run epoch)");
        }

        // First do a fast local check when window changed
        boolean winChanged = scan != null && windowTitleChanged(scan.activeWindowTitle, currentWindowTitle);
        if (winChanged) {
            UiaBridge.UiaSnapshot fresh = safeScanActiveWindow();
            if (fresh != null) {
                if (PrivacyShield.isExcludedWindow(fresh.proc, fresh.title)) {
                    return new VerifyOutcome(false, "Protected window became active");
                }
                if ("cdp".equalsIgnoreCase(target.source())) {
                    if (CdpBrowserKit.enabled && CdpBrowserKit.hasAttachedSession()) {
                        try {
                            CdpBrowserKit.DomSnapshot liveDom = CdpBrowserKit.snapshot();
                            if (liveDom != null && PrivacyShield.isExcludedWindow(fresh.proc, liveDom.title)) {
                                return new VerifyOutcome(false, "Protected browser tab became active");
                            }
                            if (liveDom != null && windowTitleChanged(liveDom.title, currentWindowTitle)) {
                                return new VerifyOutcome(false,
                                        "Window changed to \"" + currentWindowTitle + "\" and no longer matches browser tab");
                            }
                        } catch (Throwable ignored) {
                            return new VerifyOutcome(false,
                                    "Window changed to \"" + currentWindowTitle + "\" while verifying CDP target");
                        }
                    } else {
                        return new VerifyOutcome(false,
                                "Window changed to \"" + currentWindowTitle + "\" and CDP session detached");
                    }
                } else {
                    boolean foundInNewWin = false;
                    String tgtNorm = target.label() == null ? "" : target.label().toLowerCase(Locale.ROOT).trim();
                    if (!tgtNorm.isEmpty() && fresh.elements != null) {
                        for (UiaBridge.UiaElement el : fresh.elements) {
                            if (el != null && el.name != null && el.name.toLowerCase(Locale.ROOT).contains(tgtNorm)) {
                                foundInNewWin = true;
                                break;
                            }
                        }
                    }
                    if (!foundInNewWin) {
                        return new VerifyOutcome(false,
                                "Window changed to \"" + currentWindowTitle + "\" and target \"" + target.label() + "\" is no longer active");
                    }
                }
            }
        }

        if (target.id() > 0 && shouldUseDecisionsApi()) {
            VerifyOutcome decided = verifyViaDecisionsApi(goal, target, action, text, currentWindowTitle, winChanged, scan, runEpoch);
            if (decided != null) {
                return decided;
            }
        }

        String verifyPrompt = "Verify PROTON UI action before executing.\n"
                + "Goal: " + safeInline(goal, 160) + "\n"
                + "Action: " + action + (text == null || text.isEmpty() ? "" : " text=\"" + safeInline(text, 80) + "\"") + "\n"
                + "Target: [" + target.id() + "] " + target.role() + " \"" + safeInline(target.label(), 80)
                + "\" (" + target.x() + "," + target.y() + ")\n"
                + (winChanged && scan != null ? "Window changed from: " + safeInline(scan.activeWindowTitle, 80) + "\n" : "")
                + "Active window now: " + safeInline(currentWindowTitle, 120) + "\n"
                + "Confirm? Reply ONLY JSON (reason max 8 words): {\"confirm\":true|false,\"confidence\":0.0..1.0,\"reason\":\"...\"}";

        try {
            String imgB64 = scan != null ? scan.jpegBase64 : "";
            ModelReply reply = callFastVisionModel(verifyPrompt, imgB64, FAST_PICK_MAX_TOKENS, runEpoch);
            String json = Brain.extractJson(stripFences(reply.text));
            Object parsed = json != null ? parseJsonSafe(json) : null;
            if (parsed instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) parsed;
                Object confirmRaw = m.get("confirm");
                boolean confirm = Boolean.TRUE.equals(confirmRaw)
                        || (confirmRaw != null && "true".equalsIgnoreCase(confirmRaw.toString().trim()));
                double conf = Math.max(0.0, Math.min(1.0, parseDouble(m.get("confidence"), confirm ? 0.9 : 0.0)));
                String reason = AppState.sv(m.get("reason"));
                if (confirm && conf >= MIN_VERIFIED_CONFIDENCE) {
                    return new VerifyOutcome(true, reason.isEmpty() ? "Verified" : reason);
                }
                return new VerifyOutcome(false, reason.isEmpty() ? "Verification declined target" : reason);
            }
        } catch (Throwable t) {
            if (!isEpochExact(runEpoch)) {
                return new VerifyOutcome(false, "Aborted (stale run epoch)");
            }
            // If offline/network error during secondary check and window did NOT change, allow only if target label matches goal tokens
            if (!winChanged && scoreLabelMatch(target.label(), goal) >= 0.70) {
                return new VerifyOutcome(true, "Verified locally");
            }
            return new VerifyOutcome(false, "Verification check failed: " + AppState.shortStr(redactSecrets(t.getMessage())));
        }
        return new VerifyOutcome(false, "Verification response invalid");
    }

    private static final class ModelReply {
        final String modelUsed;
        final String text;
        ModelReply(String modelUsed, String text) {
            this.modelUsed = modelUsed;
            this.text = text == null ? "" : text;
        }
    }

    private ModelReply callFastVisionModel(String prompt, String jpegBase64, int maxTokens, long runEpoch) throws Exception {
        return callFastVisionModel(prompt, jpegBase64, maxTokens, runEpoch, false);
    }

    private ModelReply callFastVisionModel(String prompt, String jpegBase64, int maxTokens,
                                           long runEpoch, boolean requireValidPickJson) throws Exception {
        String pref = configuredFastModel();

        String gKey = resolveGoogleKey();
        String orKey = resolveOpenRouterKey();
        boolean hasImg = jpegBase64 != null && !jpegBase64.isEmpty();

        boolean wantLocal = "local".equalsIgnoreCase(pref) || LocalAiKit.isLocalOnly() || gKey.isEmpty();
        if (!wantLocal && !gKey.isEmpty()) {
            // Deduplicated priority chain: gemini-4-hydrogen -> gemini-3.8-flash -> gemini-helium
            LinkedHashSet<String> modelSet = new LinkedHashSet<>();
            modelSet.add(PRIMARY_VISION_MODEL);
            modelSet.add(SECONDARY_VISION_MODEL);
            modelSet.add(TERTIARY_VISION_MODEL);

            int lastHttp = 0;
            String lastShortReason = "";
            for (int pass = 0; pass < 2; pass++) {
                int attempted = 0;
                long now = System.currentTimeMillis();
                for (String model : modelSet) {
                    if (!isEpochExact(runEpoch)) throw new CompanionAbort();
                    Long cdUntil = modelCooldownUntil.get(model);
                    if (cdUntil != null && now < cdUntil) {
                        continue;
                    }
                    attempted++;
                    try {
                        String url = Brain.GOOGLE_BASE + "/models/" + AppState.enc(model)
                                + ":generateContent?key=" + AppState.enc(gKey);
                        String body = buildGeminiRequestJson(prompt, hasImg ? jpegBase64 : null, maxTokens, true);
                        NetKit.HttpRes res = NetKit.postJson(
                                url, body, null, VISION_CONNECT_TIMEOUT_MS, VISION_READ_TIMEOUT_MS,
                                false, () -> !isEpochExact(runEpoch));
                        // Retry same model without thinkingConfig ONLY on HTTP 400 schema rejection
                        if (res.statusCode == 400 && res.body != null) {
                            String errLow = res.body.toLowerCase(Locale.ROOT);
                            if (errLow.contains("thinkingconfig") || errLow.contains("thinkinglevel")
                                    || errLow.contains("thinking_config") || errLow.contains("thinking_level")) {
                                body = buildGeminiRequestJson(prompt, hasImg ? jpegBase64 : null, maxTokens, false);
                                res = NetKit.postJson(
                                        url, body, null, VISION_CONNECT_TIMEOUT_MS, VISION_READ_TIMEOUT_MS,
                                        false, () -> !isEpochExact(runEpoch));
                            }
                        }
                        if (res.statusCode >= 200 && res.statusCode < 300) {
                            modelCooldownUntil.remove(model);
                            String txt = Brain.extractGeminiText(res.body).trim();
                            if (txt.isEmpty()) {
                                String snippet = safeInline(redactSecrets(res.body), 160);
                                System.out.println("[proton] clicker parse/empty (" + model + "): " + snippet);
                                lastHttp = res.statusCode;
                                lastShortReason = "empty reply from " + model;
                                continue;
                            }
                            if (requireValidPickJson && parsePickJson(txt, model) == null) {
                                String snippet = safeInline(redactSecrets(txt), 160);
                                System.out.println("[proton] clicker parse/empty (" + model + "): " + snippet);
                                lastHttp = res.statusCode;
                                lastShortReason = "invalid JSON from " + model;
                                continue;
                            }
                            return new ModelReply(model, txt);
                        } else {
                            String errSnippet = safeInline(redactSecrets(res.body), 200);
                            if (res.statusCode == 503) {
                                modelCooldownUntil.put(model, System.currentTimeMillis() + OVERLOADED_COOLDOWN_MS);
                                System.out.println("[proton] clicker api error 503 (" + model + "): "
                                        + errSnippet + " [cooldown 20s]");
                            } else {
                                System.out.println("[proton] clicker api error " + res.statusCode
                                        + " (" + model + "): " + errSnippet);
                            }
                            lastHttp = res.statusCode;
                            lastShortReason = AppState.shortStr(errSnippet);
                        }
                    } catch (Exception ex) {
                        if (!isEpochExact(runEpoch)) throw new CompanionAbort();
                        boolean isTimeout = ex instanceof SocketTimeoutException
                                || (ex.getCause() instanceof SocketTimeoutException)
                                || (ex.getMessage() != null
                                    && ex.getMessage().toLowerCase(Locale.ROOT).contains("timed out"));
                        String errSnippet = safeInline(redactSecrets(ex.getMessage()), 200);
                        if (isTimeout) {
                            modelCooldownUntil.put(model, System.currentTimeMillis() + TIMEOUT_COOLDOWN_MS);
                            System.out.println("[proton] clicker timeout (" + model + "): "
                                    + errSnippet + " [cooldown 120s]");
                        } else {
                            System.out.println("[proton] clicker api error EX (" + model + "): " + errSnippet);
                        }
                        lastHttp = 0;
                        lastShortReason = AppState.shortStr(errSnippet);
                    }
                }
                if (attempted > 0 || pass == 1) {
                    break;
                }
                // All models were on cooldown: clear cooldowns, pause 400ms, and retry once
                System.out.println("[proton] clicker all models on cooldown -> clearing and retrying in 400ms");
                modelCooldownUntil.clear();
                sleepInterruptible(400L, runEpoch);
            }
            if (LocalAiKit.hasUsableServer()) {
                return callLocalFastModel(prompt, hasImg ? jpegBase64 : null, maxTokens, runEpoch);
            }
            if (!orKey.isEmpty()) {
                return callOpenRouterFastModel(orKey, prompt, hasImg ? jpegBase64 : null, maxTokens, runEpoch);
            }
            String codePart = lastHttp > 0 ? String.valueOf(lastHttp) : "ERR";
            throw new IOException("Vision API error " + codePart + ": "
                    + (lastShortReason.isEmpty() ? "all models failed" : lastShortReason));
        }

        if (LocalAiKit.hasUsableServer()) {
            return callLocalFastModel(prompt, hasImg ? jpegBase64 : null, maxTokens, runEpoch);
        }
        if (!orKey.isEmpty()) {
            return callOpenRouterFastModel(orKey, prompt, hasImg ? jpegBase64 : null, maxTokens, runEpoch);
        }
        throw new IOException("No AI model key or local server configured");
    }

    private ModelReply callLocalFastModel(String prompt, String jpegBase64, int maxTokens, long runEpoch) throws Exception {
        String out;
        if (jpegBase64 != null && !jpegBase64.isEmpty()) {
            out = LocalAiKit.chatWithImages(
                    prompt, Collections.singletonList("image/jpeg"),
                    Collections.singletonList(jpegBase64), maxTokens, 0.0, () -> !isEpochExact(runEpoch));
        } else {
            out = LocalAiKit.chat(
                    "{\"role\":\"user\",\"content\":" + Brain.js(prompt) + "}",
                    maxTokens, 0.0, () -> !isEpochExact(runEpoch));
        }
        return new ModelReply("local", out == null ? "" : out.trim());
    }

    private ModelReply callOpenRouterFastModel(String orKey, String prompt, String jpegBase64,
                                               int maxTokens, long runEpoch) throws Exception {
        StringBuilder payload = new StringBuilder();
        payload.append("{\"model\":").append(Brain.js(Brain.OR_MODEL)).append(",\"messages\":[{\"role\":\"user\",\"content\":");
        if (jpegBase64 != null && !jpegBase64.isEmpty()) {
            String uri = "data:image/jpeg;base64," + jpegBase64;
            payload.append("[{\"type\":\"text\",\"text\":").append(Brain.js(prompt)).append("},")
                   .append("{\"type\":\"image_url\",\"image_url\":{\"url\":").append(Brain.js(uri)).append("}}]");
        } else {
            payload.append(Brain.js(prompt));
        }
        payload.append("}],\"temperature\":0.0,\"max_tokens\":").append(maxTokens)
               .append(",\"chat_template_kwargs\":{\"enable_thinking\":false}}");

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Authorization", "Bearer " + orKey);
        headers.put("HTTP-Referer", Brain.OR_REFERER);
        headers.put("X-Title", Brain.OR_TITLE);

        NetKit.HttpRes res = NetKit.postJson(
                Brain.OPENROUTER_BASE + "/chat/completions",
                payload.toString(), headers, 4000, 15_000, false, () -> !isEpochExact(runEpoch));
        if (res.statusCode < 200 || res.statusCode >= 300) {
            throw new IOException("OpenRouter HTTP " + res.statusCode + ": " + AppState.shortStr(redactSecrets(res.body)));
        }
        Object parsed = parseJsonSafe(res.body);
        Object content = Brain.dig(parsed, "choices", 0, "message", "content");
        return new ModelReply(Brain.OR_MODEL, content == null ? "" : content.toString().trim());
    }

    private static String buildGeminiRequestJson(String prompt, String jpegBase64, int maxTokens, boolean includeThinking) {
        StringBuilder parts = new StringBuilder();
        parts.append("{\"text\":").append(Brain.js(prompt == null ? "" : prompt)).append("}");
        if (jpegBase64 != null && !jpegBase64.isEmpty()) {
            parts.append(",{\"inline_data\":{\"mime_type\":\"image/jpeg\",\"data\":")
                 .append(Brain.js(jpegBase64)).append("}}");
        }
        String thinking = includeThinking ? ",\"thinkingConfig\":{\"thinkingLevel\":\"LOW\"}" : "";
        return "{\"contents\":[{\"role\":\"user\",\"parts\":[" + parts + "]}],"
                + "\"generationConfig\":{\"responseMimeType\":\"application/json\",\"maxOutputTokens\":"
                + maxTokens + thinking + "}}";
    }

    private static PickPayload parsePickJson(String raw, String modelUsed) {
        String cleaned = stripFences(raw);
        String json = Brain.extractJson(cleaned);
        if (json == null) return null;
        Object parsed = parseJsonSafe(json);
        if (!(parsed instanceof Map)) return null;
        Map<?, ?> m = (Map<?, ?>) parsed;

        PickPayload p = new PickPayload();
        p.modelUsed = modelUsed == null ? "" : modelUsed;
        p.id = parseCandidateId(m.get("id"));
        p.action = normalizeAction(AppState.sv(m.get("action")));
        p.text = m.get("text") == null ? "" : m.get("text").toString();
        p.keys = m.get("keys") == null ? "" : m.get("keys").toString().trim();
        p.reason = m.get("reason") == null ? "" : m.get("reason").toString().trim();
        Object enterRaw = m.get("enter");
        if (enterRaw instanceof Boolean) {
            p.enter = (Boolean) enterRaw;
        } else if (enterRaw != null) {
            p.enter = "true".equalsIgnoreCase(enterRaw.toString().trim());
        } else if (p.text.endsWith("\n")) {
            p.enter = true;
            p.text = p.text.substring(0, p.text.length() - 1);
        }
        p.confidence = Math.max(0.0, Math.min(1.0, parseDouble(m.get("confidence"), 0.75)));

        double[] box = ScreenCoords.parseBox2d(m);
        if (box != null) {
            p.hasFallbackPoint = true;
            p.normX = (box[1] + box[3]) * 0.5;
            p.normY = (box[0] + box[2]) * 0.5;
        } else if (m.get("x") != null && m.get("y") != null) {
            double vx = parseDouble(m.get("x"), -1.0);
            double vy = parseDouble(m.get("y"), -1.0);
            if (vx >= 0.0 && vx <= 1000.0 && vy >= 0.0 && vy <= 1000.0) {
                p.hasFallbackPoint = true;
                p.normX = vx;
                p.normY = vy;
            }
        }
        if ("type".equals(p.action) && p.hasFallbackPoint && p.id <= 0) {
            p.action = "click_and_type";
        }
        return p;
    }

    /* ============================================================
     *  EXECUTION HELPERS (CLI / CDP / UIA / HUMAN CURSOR)
     * ============================================================ */

    private ExecutionResult executeDirectCli(StepDecision d, long runEpoch, long t0) {
        if (!isEpochExact(runEpoch)) return ExecutionResult.aborted("Aborted (stale run epoch)");
        String op = d.directOpKind;
        String arg = d.directOpArg;
        String msg;
        switch (op) {
            case "mute":
                msg = SystemKit.setMute("true".equalsIgnoreCase(arg));
                return ExecutionResult.ok(Route.CLI, msg, 0, 0, elapsedMs(t0));
            case "volume_set":
                msg = SystemKit.setVolumePct(AppState.iv(arg, 50));
                return ExecutionResult.ok(Route.CLI, msg, 0, 0, elapsedMs(t0));
            case "volume_delta":
                msg = SystemKit.adjustVolume(AppState.iv(arg, 0));
                return ExecutionResult.ok(Route.CLI, msg, 0, 0, elapsedMs(t0));
            case "brightness_set":
                msg = SystemKit.setBrightness(AppState.iv(arg, 70));
                return ExecutionResult.ok(Route.CLI, msg, 0, 0, elapsedMs(t0));
            case "brightness_delta":
                msg = SystemKit.adjustBrightness(AppState.iv(arg, 0));
                return ExecutionResult.ok(Route.CLI, msg, 0, 0, elapsedMs(t0));
            case "lock_pc":
                msg = SystemKit.lockPc();
                return ExecutionResult.ok(Route.CLI, msg, 0, 0, elapsedMs(t0));
            case "empty_recycle_bin":
                msg = SystemKit.emptyRecycleBin();
                return ExecutionResult.ok(Route.CLI, msg, 0, 0, elapsedMs(t0));
            default:
                return ExecutionResult.failed(Route.CLI, "Unsupported CLI operation: " + op, elapsedMs(t0));
        }
    }

    private ExecutionResult executeOpenUrl(String url, long runEpoch, long t0) {
        if (!isEpochExact(runEpoch)) return ExecutionResult.aborted("Aborted (stale run epoch)");
        try {
            if (CdpBrowserKit.enabled && CdpBrowserKit.ensureConnected(resolveBrain())) {
                String title = CdpBrowserKit.navigate(url);
                return ExecutionResult.ok(Route.CDP_DOM,
                        "Navigated to " + url + (title == null || title.isEmpty() ? "" : " (" + title + ")"),
                        0, 0, elapsedMs(t0));
            }
            Brain b = resolveBrain();
            if (b != null) {
                String res = b.actOpenUrl(url);
                return ExecutionResult.ok(Route.CLI, res == null ? "Opened " + url : res, 0, 0, elapsedMs(t0));
            }
            String u = url.trim();
            if (!u.startsWith("http://") && !u.startsWith("https://") && !u.startsWith("file://")) {
                u = "https://" + u;
            }
            URI uri = new URI(u);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            if (!"http".equals(scheme) && !"https".equals(scheme) && !"file".equals(scheme)) {
                return ExecutionResult.failed(Route.CLI, "Unsupported URL scheme: " + scheme, elapsedMs(t0));
            }
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(uri);
                return ExecutionResult.ok(Route.CLI, "Opened " + u, 0, 0, elapsedMs(t0));
            }
            if (AppState.isWin() && !SHELL_META_RX.matcher(u).find()) {
                new ProcessBuilder("cmd", "/c", "start", "", u).start();
                return ExecutionResult.ok(Route.CLI, "Opened " + u, 0, 0, elapsedMs(t0));
            }
            return ExecutionResult.failed(Route.CLI, "URL launch unavailable", elapsedMs(t0));
        } catch (Throwable t) {
            return ExecutionResult.failed(Route.CDP_DOM, AppState.shortStr(redactSecrets(t.getMessage())), elapsedMs(t0));
        }
    }

    private ExecutionResult executeOpenApp(String app, long runEpoch, long t0) {
        if (!isEpochExact(runEpoch)) return ExecutionResult.aborted("Aborted (stale run epoch)");
        try {
            Brain b = resolveBrain();
            if (b != null) {
                String res = b.actOpenApp(app, app);
                return ExecutionResult.ok(Route.CLI, res == null ? "Launched " + app : res, 0, 0, elapsedMs(t0));
            }
            if (AppState.isWin() && app != null && !SHELL_META_RX.matcher(app).find()) {
                new ProcessBuilder("cmd", "/c", "start", "", app).start();
                return ExecutionResult.ok(Route.CLI, "Launched " + app, 0, 0, elapsedMs(t0));
            }
            return ExecutionResult.failed(Route.CLI, "App launch unavailable on this OS", elapsedMs(t0));
        } catch (Throwable t) {
            return ExecutionResult.failed(Route.CLI, AppState.shortStr(redactSecrets(t.getMessage())), elapsedMs(t0));
        }
    }

    private ExecutionResult executeScroll(StepDecision decision, long runEpoch, long t0) {
        if (!isEpochExact(runEpoch)) return ExecutionResult.aborted("Aborted (stale run epoch)");
        boolean up = decision.text != null && decision.text.toLowerCase(Locale.ROOT).contains("up");
        int deltaPx = up ? -480 : 480;
        int notches = up ? -5 : 5;
        try {
            if (decision.route == Route.CDP_DOM && CdpBrowserKit.enabled && CdpBrowserKit.ensureConnected(resolveBrain())) {
                CdpBrowserKit.scroll(deltaPx);
                return ExecutionResult.ok(Route.CDP_DOM, "Scrolled " + (up ? "up" : "down"), 0, 0, elapsedMs(t0));
            }
            Robot robot = newRobotOrNull();
            if (robot == null) {
                return ExecutionResult.failed(Route.VISUAL_CURSOR, "Robot unavailable in headless mode", elapsedMs(t0));
            }
            Brain b = resolveBrain();
            if (b != null) {
                b.smoothScroll(robot, notches);
            } else {
                int dir = notches < 0 ? -1 : 1;
                for (int i = 0; i < Math.abs(notches); i++) {
                    if (!isEpochExact(runEpoch)) return ExecutionResult.aborted("Aborted (stale run epoch)");
                    robot.mouseWheel(dir);
                    Thread.sleep(45);
                }
            }
            return ExecutionResult.ok(Route.VISUAL_CURSOR, "Scrolled " + (up ? "up" : "down"), 0, 0, elapsedMs(t0));
        } catch (Throwable t) {
            return ExecutionResult.failed(Route.VISUAL_CURSOR, AppState.shortStr(t.getMessage()), elapsedMs(t0));
        }
    }

    private ExecutionResult executeViaHumanCursor(ClickCandidate target, String action, String text,
                                                  boolean pressEnterFlag, long runEpoch, long t0) {
        Robot robot = newRobotOrNull();
        if (robot == null) {
            return ExecutionResult.failed(Route.VISUAL_CURSOR, "Input control unavailable in headless mode", elapsedMs(t0));
        }
        Route route = "ocr".equalsIgnoreCase(target.source()) ? Route.OCR : Route.VISUAL_CURSOR;
        LockSource lockSrc = ("uia".equalsIgnoreCase(target.source())
                || "uia_taskbar".equalsIgnoreCase(target.source())
                || "ocr".equalsIgnoreCase(target.source()))
                ? LockSource.UIA_OCR : LockSource.NATIVE_VISION;
        ClickType clickType = "double_click".equals(action) ? ClickType.DOUBLE : ClickType.LEFT;
        boolean isTypeAct = "click_and_type".equals(action) || "type".equals(action);

        Runnable hideCb = defaultHideUi;
        Runnable showCb = defaultShowUi;
        try {
            if (!isEpochExact(runEpoch)) return ExecutionResult.aborted("Aborted (stale run epoch)");
            // Ensure floating UI is tucked away >=25ms before Robot.mousePress so nothing intercepts clicks
            if (hideCb != null) {
                safeRun(hideCb);
                sleepInterruptible(25L, runEpoch);
            }
            HumanCursor.MoveResult mv = HumanCursor.moveAndClick(
                    robot, target.x(), target.y(), clickType,
                    () -> !isEpochExact(runEpoch), lockSrc,
                    AppState.shortLabel(target.label()));
            if (mv != null && mv.aborted) {
                return ExecutionResult.aborted("Aborted (stale run epoch)");
            }
            if (mv != null && Math.hypot(mv.actualX - target.x(), mv.actualY - target.y()) > 12.0) {
                System.out.println("[proton] clicker cursor drift: target=(" + target.x() + "," + target.y()
                        + ") actual=(" + mv.actualX + "," + mv.actualY + ")");
            }

            if (isTypeAct) {
                String rawText = text == null ? "" : text;
                boolean pressEnter = pressEnterFlag || rawText.endsWith("\n");
                String cleanText = rawText.endsWith("\n") ? rawText.substring(0, rawText.length() - 1) : rawText;

                // Pause 150ms after real click so Electron/CEF inputs actually gain keyboard focus
                sleepInterruptible(POST_CLICK_FOCUS_SETTLE_MS, runEpoch);
                if (!isEpochExact(runEpoch)) return ExecutionResult.aborted("Aborted (stale run epoch)");

                clearAndPasteText(robot, cleanText, runEpoch);

                if (pressEnter) {
                    sleepInterruptible(PRE_ENTER_WAIT_MS, runEpoch);
                    pressEnterKey(runEpoch);
                }
                return ExecutionResult.ok(route,
                        "Clicked and typed \"" + AppState.shortStr(cleanText) + "\" at (" + mv.actualX + "," + mv.actualY + ")",
                        mv.actualX, mv.actualY, elapsedMs(t0));
            }
            String verb = clickType == ClickType.DOUBLE ? "Double-clicked" : "Clicked";
            return ExecutionResult.ok(route,
                    verb + " \"" + AppState.shortStr(target.label()) + "\" at (" + mv.actualX + "," + mv.actualY + ")",
                    mv.actualX, mv.actualY, elapsedMs(t0));
        } catch (CompanionAbort ca) {
            return ExecutionResult.aborted("Aborted (stale run epoch)");
        } catch (Throwable t) {
            return ExecutionResult.failed(route, AppState.shortStr(t.getMessage()), elapsedMs(t0));
        } finally {
            if (showCb != null) {
                safeRun(showCb);
            }
        }
    }

    private void clearAndPasteText(Robot robot, String text, long runEpoch) throws Exception {
        if (text == null || text.isEmpty() || robot == null) return;
        AppState.isInjectingKeys = true;
        try {
            // Select-all & clear existing text (40ms settle)
            robot.keyPress(KeyEvent.VK_CONTROL);
            Thread.sleep(20);
            robot.keyPress(KeyEvent.VK_A);
            Thread.sleep(25);
            robot.keyRelease(KeyEvent.VK_A);
            robot.keyRelease(KeyEvent.VK_CONTROL);
            Thread.sleep(25);
            robot.keyPress(KeyEvent.VK_BACK_SPACE);
            Thread.sleep(25);
            robot.keyRelease(KeyEvent.VK_BACK_SPACE);
            Thread.sleep(CLEAR_FIELD_SETTLE_MS);

            if (!isEpochExact(runEpoch)) throw new CompanionAbort();

            // Copy to clipboard + Ctrl+V with 50ms hold between press/release
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
            Thread.sleep(40);
            robot.keyPress(KeyEvent.VK_CONTROL);
            Thread.sleep(20);
            robot.keyPress(KeyEvent.VK_V);
            Thread.sleep(PASTE_HOLD_MS);
            robot.keyRelease(KeyEvent.VK_V);
            Thread.sleep(20);
            robot.keyRelease(KeyEvent.VK_CONTROL);
        } finally {
            AppState.isInjectingKeys = false;
        }
    }

    private ExecutionResult executeHotkey(String chord, long runEpoch, long t0) {
        if (!isEpochExact(runEpoch)) return ExecutionResult.aborted("Aborted (stale run epoch)");
        String raw = chord == null ? "" : chord.trim();
        if (raw.isEmpty()) {
            return ExecutionResult.failed(Route.VISUAL_CURSOR, "Empty hotkey chord", elapsedMs(t0));
        }
        Robot robot = newRobotOrNull();
        if (robot == null) {
            return ExecutionResult.failed(Route.VISUAL_CURSOR, "Robot unavailable in headless mode", elapsedMs(t0));
        }
        String[] parts = raw.split("\\+");
        List<Integer> keyCodes = new ArrayList<>();
        for (String part : parts) {
            int vk = parseKeyCode(part);
            if (vk == KeyEvent.VK_UNDEFINED) {
                return ExecutionResult.failed(Route.VISUAL_CURSOR, "Unsupported hotkey token: " + part, elapsedMs(t0));
            }
            keyCodes.add(vk);
        }
        AppState.isInjectingKeys = true;
        int pressedCount = 0;
        try {
            for (int vk : keyCodes) {
                robot.keyPress(vk);
                pressedCount++;
                Thread.sleep(20);
            }
            Thread.sleep(40);
            return ExecutionResult.ok(Route.VISUAL_CURSOR, "Pressed hotkey " + raw.toUpperCase(Locale.ROOT), 0, 0, elapsedMs(t0));
        } catch (Throwable t) {
            return ExecutionResult.failed(Route.VISUAL_CURSOR, AppState.shortStr(t.getMessage()), elapsedMs(t0));
        } finally {
            for (int i = pressedCount - 1; i >= 0; i--) {
                try {
                    robot.keyRelease(keyCodes.get(i));
                    Thread.sleep(12);
                } catch (Throwable ignored) {}
            }
            AppState.isInjectingKeys = false;
        }
    }

    private static int parseKeyCode(String token) {
        if (token == null) return KeyEvent.VK_UNDEFINED;
        String k = token.trim().toUpperCase(Locale.ROOT);
        switch (k) {
            case "CTRL":
            case "CONTROL": return KeyEvent.VK_CONTROL;
            case "ALT": return KeyEvent.VK_ALT;
            case "SHIFT": return KeyEvent.VK_SHIFT;
            case "META":
            case "WIN":
            case "WINDOWS":
            case "CMD":
            case "SUPER": return KeyEvent.VK_WINDOWS;
            case "ENTER":
            case "RETURN": return KeyEvent.VK_ENTER;
            case "SPACE":
            case "SPACEBAR": return KeyEvent.VK_SPACE;
            case "ESC":
            case "ESCAPE": return KeyEvent.VK_ESCAPE;
            case "TAB": return KeyEvent.VK_TAB;
            case "BACKSPACE":
            case "BKSP": return KeyEvent.VK_BACK_SPACE;
            case "DEL":
            case "DELETE": return KeyEvent.VK_DELETE;
            case "UP": return KeyEvent.VK_UP;
            case "DOWN": return KeyEvent.VK_DOWN;
            case "LEFT": return KeyEvent.VK_LEFT;
            case "RIGHT": return KeyEvent.VK_RIGHT;
            case "HOME": return KeyEvent.VK_HOME;
            case "END": return KeyEvent.VK_END;
            case "PGUP":
            case "PAGEUP": return KeyEvent.VK_PAGE_UP;
            case "PGDN":
            case "PAGEDOWN": return KeyEvent.VK_PAGE_DOWN;
            default:
                if (k.length() == 1) {
                    char ch = k.charAt(0);
                    if (ch >= 'A' && ch <= 'Z') return KeyEvent.VK_A + (ch - 'A');
                    if (ch >= '0' && ch <= '9') return KeyEvent.VK_0 + (ch - '0');
                }
                if (k.startsWith("F") && k.length() <= 3) {
                    try {
                        int fn = Integer.parseInt(k.substring(1));
                        if (fn >= 1 && fn <= 12) return KeyEvent.VK_F1 + (fn - 1);
                    } catch (NumberFormatException ignored) {}
                }
                return KeyEvent.VK_UNDEFINED;
        }
    }

    private static void sleepInterruptible(long totalMs, long runEpoch) {
        long end = System.currentTimeMillis() + Math.max(0L, totalMs);
        while (System.currentTimeMillis() < end) {
            if (!isEpochExact(runEpoch)) return;
            long rem = end - System.currentTimeMillis();
            try {
                Thread.sleep(Math.min(50L, Math.max(1L, rem)));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void pressEnterKey(long runEpoch) {
        if (!isEpochExact(runEpoch)) return;
        try {
            Robot robot = newRobotOrNull();
            if (robot == null) return;
            Brain b = resolveBrain();
            if (b != null) {
                b.actPress(robot, "enter");
                return;
            }
            AppState.isInjectingKeys = true;
            try {
                robot.keyPress(KeyEvent.VK_ENTER);
                Thread.sleep(25);
                robot.keyRelease(KeyEvent.VK_ENTER);
            } finally {
                AppState.isInjectingKeys = false;
            }
        } catch (Throwable ignored) {}
    }

    /* ============================================================
     *  UTILITY HELPERS
     * ============================================================ */

    private Brain resolveBrain() {
        Object b = brainRef;
        if (b instanceof Brain) return (Brain) b;
        Object def = LiveToolBridge.getDefaultBrain();
        return def instanceof Brain ? (Brain) def : null;
    }

    private String resolveGoogleKey() {
        Brain b = resolveBrain();
        if (b != null && b.googleKey != null && !b.googleKey.isEmpty()) return b.googleKey;
        return AppState.cleanKey(AppState.googleKey);
    }

    private String resolveOpenRouterKey() {
        Brain b = resolveBrain();
        if (b != null && b.openrouterKey != null && !b.openrouterKey.isEmpty()) return b.openrouterKey;
        return AppState.cleanKey(AppState.openrouterKey);
    }

    private static boolean isEpochExact(long runEpoch) {
        return runEpoch == AppState.activeRunEpoch.get();
    }

    private static Route routeForCandidate(ClickCandidate c) {
        if (c == null || c.source() == null) return Route.VISUAL_CURSOR;
        switch (c.source().toLowerCase(Locale.ROOT)) {
            case "cdp": return Route.CDP_DOM;
            case "uia":
            case "uia_taskbar": return Route.UIA;
            case "ocr": return Route.OCR;
            case "cli": return Route.CLI;
            default: return Route.VISUAL_CURSOR;
        }
    }

    /**
     * Always captures the FULL logical bounds of the active display so normalized
     * [0..1000] vision coordinates map 1:1 to Java AWT Robot logical coordinates.
     */
    private static Rectangle chooseCaptureBounds(Rectangle activeWinBounds) {
        if (!GraphicsEnvironment.isHeadless() && activeWinBounds != null
                && activeWinBounds.width > 0 && activeWinBounds.height > 0) {
            try {
                int cx = activeWinBounds.x + activeWinBounds.width / 2;
                int cy = activeWinBounds.y + activeWinBounds.height / 2;
                GraphicsDevice[] devs = GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices();
                if (devs != null) {
                    for (GraphicsDevice d : devs) {
                        GraphicsConfiguration gc = d.getDefaultConfiguration();
                        if (gc != null && gc.getBounds().contains(cx, cy)) {
                            return new Rectangle(gc.getBounds());
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        return defaultDisplayLogicalBounds();
    }

    private static Rectangle activeWindowBounds() {
        UiaBridge.UiaSnapshot snap = safeScanActiveWindow();
        return (snap != null && snap.winBounds != null && snap.winBounds.width > 0) ? snap.winBounds : null;
    }

    public static int resolveDisplayIndex(int x, int y) {
        if (GraphicsEnvironment.isHeadless()) return 0;
        try {
            GraphicsEnvironment ge = GraphicsEnvironment.getLocalGraphicsEnvironment();
            GraphicsDevice[] devs = ge.getScreenDevices();
            if (devs == null || devs.length == 0) return 0;
            for (int i = 0; i < devs.length; i++) {
                GraphicsConfiguration gc = devs[i].getDefaultConfiguration();
                if (gc != null && gc.getBounds().contains(x, y)) return i;
            }
            GraphicsDevice def = ge.getDefaultScreenDevice();
            for (int i = 0; i < devs.length; i++) {
                if (devs[i] == def) return i;
            }
        } catch (Throwable ignored) {}
        return 0;
    }

    private static int resolveDefaultDisplayIndex() {
        Rectangle b = ScreenCoords.primaryLogicalBounds();
        return resolveDisplayIndex(b.x + b.width / 2, b.y + b.height / 2);
    }

    private static UiaBridge.UiaSnapshot safeScanActiveWindow() {
        try {
            return UiaBridge.scanActiveWindow();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String[] activeProcAndTitle(UiaBridge.UiaSnapshot snap) {
        if (snap != null && ((snap.proc != null && !snap.proc.isEmpty())
                || (snap.title != null && !snap.title.isEmpty()))) {
            return new String[]{snap.proc == null ? "" : snap.proc, snap.title == null ? "" : snap.title};
        }
        PrivacyShield.HostBridge hb = PrivacyShield.hostBridge;
        if (hb != null) {
            try {
                String[] info = hb.getActiveWindowProcAndTitle();
                if (info != null && info.length >= 2) {
                    return new String[]{info[0] == null ? "" : info[0], info[1] == null ? "" : info[1]};
                }
            } catch (Throwable ignored) {}
        }
        try {
            GlobalHotkeyHook.WindowContext wc = GlobalHotkeyHook.getActiveWindowContext();
            if (wc != null) return new String[]{wc.processName, wc.windowTitle};
        } catch (Throwable ignored) {}
        return new String[]{"", ""};
    }

    private static String getActiveWindowTitleFast() {
        String[] fg = activeProcAndTitle(null);
        return fg[1];
    }

    private static boolean windowTitleChanged(String beforeTitle, String nowTitle) {
        String a = beforeTitle == null ? "" : beforeTitle.trim().toLowerCase(Locale.ROOT);
        String b = nowTitle == null ? "" : nowTitle.trim().toLowerCase(Locale.ROOT);
        if (a.isEmpty() || b.isEmpty()) return false;
        return !(a.equals(b) || a.contains(b) || b.contains(a));
    }

    private static String checkPrivacyShield(String proc, String title, UiaBridge.UiaSnapshot snap) {
        if (snap != null && snap.shieldBlocked) {
            return snap.shieldReason == null || snap.shieldReason.isEmpty()
                    ? "Blocked by Privacy Shield" : snap.shieldReason;
        }
        if (PrivacyShield.isExcludedWindow(proc, title)) {
            return "Privacy Shield active \u2014 " + (!title.isEmpty() ? title : proc) + " hidden";
        }
        return null;
    }

    private static String normalizeAction(String raw) {
        String a = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        switch (a) {
            case "double_click":
            case "doubleclick":
            case "dblclick":
                return "double_click";
            case "click_and_type":
            case "clickandtype":
            case "type":
            case "input":
            case "fill":
                return "click_and_type";
            case "hotkey":
            case "shortcut":
            case "key":
            case "keys":
                return "hotkey";
            case "wait":
            case "sleep":
            case "pause":
                return "wait";
            case "scroll":
                return "scroll";
            case "done":
            case "complete":
            case "finish":
                return "done";
            default:
                return "click";
        }
    }

    private static int parseCandidateId(Object raw) {
        if (raw instanceof Number) return ((Number) raw).intValue();
        if (raw == null) return 0;
        String s = raw.toString().replace("[", "").replace("]", "").trim();
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static double parseDouble(Object raw, double def) {
        if (raw instanceof Number) return ((Number) raw).doubleValue();
        if (raw == null) return def;
        try {
            return Double.parseDouble(raw.toString().trim());
        } catch (NumberFormatException ignored) {
            return def;
        }
    }

    private static Object parseJsonSafe(String json) {
        if (json == null || json.trim().isEmpty()) return null;
        try {
            AppState.JsonBridge jb = AppState.jsonBridge;
            return jb != null ? jb.parse(json) : Brain.jparse(json);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String stripFences(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.startsWith("```")) {
            t = t.replaceFirst("^```[a-zA-Z0-9_-]*\\s*", "");
            if (t.endsWith("```")) {
                t = t.substring(0, t.length() - 3);
            }
        }
        return t.trim();
    }

    private static String cleanLabel(String s) {
        if (s == null) return "";
        String t = s.replace('\r', ' ').replace('\n', ' ').replaceAll("\\s+", " ").trim();
        return t.length() > 64 ? t.substring(0, 61) + "..." : t;
    }

    private static String parseCdpRole(String compactMap, int domId) {
        if (compactMap == null || compactMap.isEmpty()) return "dom";
        String needle = "[" + domId + "] ";
        int idx = compactMap.indexOf(needle);
        if (idx < 0) return "dom";
        int start = idx + needle.length();
        int sp = compactMap.indexOf(' ', start);
        if (sp <= start) return "dom";
        return compactMap.substring(start, sp).trim();
    }

    private static String extractQuotedOrTargetPhrase(String goal) {
        if (goal == null) return "";
        Matcher qm = QUOTED_RX.matcher(goal);
        if (qm.find()) return qm.group(1).trim();
        String d = goal.trim()
                .replaceFirst("(?i)^(?:please\\s+)?(?:click|tap|press|hit|select|focus|open)\\s+(?:on\\s+)?(?:the\\s+)?", "")
                .replaceFirst("(?i)\\s+(?:button|link|tab|icon|field|box)$", "")
                .trim();
        return d;
    }

    private static String configuredFastModel() {
        String pref = AppState.fastDecisionModel == null ? DEFAULT_FAST_MODEL : AppState.fastDecisionModel.trim();
        return pref.isEmpty() ? DEFAULT_FAST_MODEL : pref;
    }

    private boolean shouldUseDecisionsApi() {
        return DECISIONS_MODEL.equalsIgnoreCase(configuredFastModel())
                && !LocalAiKit.isLocalOnly()
                && !resolveGoogleKey().isEmpty();
    }

    private static String extractDecisionChoice(Object answerObj) {
        if (!(answerObj instanceof Map)) return "";
        Map<?, ?> ans = (Map<?, ?>) answerObj;
        Object rawChoice = ans.get("choice");
        if (rawChoice != null) {
            String s = rawChoice.toString().trim();
            if (!s.isEmpty()) return s;
        }
        Object probsObj = ans.get("probabilities");
        if (probsObj instanceof Map) {
            String bestKey = "";
            double bestProb = -1.0;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) probsObj).entrySet()) {
                double prob = parseDouble(e.getValue(), -1.0);
                if (prob > bestProb && e.getKey() != null) {
                    bestProb = prob;
                    bestKey = e.getKey().toString().trim();
                }
            }
            return bestKey;
        }
        return "";
    }

    private static double extractDecisionConfidence(Object answerObj, String choice) {
        if (!(answerObj instanceof Map)) return -1.0;
        Map<?, ?> ans = (Map<?, ?>) answerObj;
        Object rawConf = ans.get("confidence");
        if (rawConf != null) {
            double c = parseDouble(rawConf, -1.0);
            if (c >= 0.0 && c <= 1.0) return c;
        }
        Object probsObj = ans.get("probabilities");
        if (probsObj instanceof Map && choice != null && !choice.isEmpty()) {
            Object p = ((Map<?, ?>) probsObj).get(choice);
            if (p != null) {
                double val = parseDouble(p, -1.0);
                if (val >= 0.0 && val <= 1.0) return val;
            }
        }
        return -1.0;
    }

    private static String extractTypeTextForDecision(String goal) {
        String[] parsed = parseTypeGoal(goal);
        if (parsed != null && !parsed[0].isEmpty()) {
            return parsed[0];
        }
        if (goal == null) return "";
        Matcher qm = QUOTED_RX.matcher(goal);
        if (qm.find()) {
            return qm.group(1);
        }
        return "";
    }

    private static String[] parseTypeGoal(String goal) {
        if (goal == null) return null;
        Matcher m = TYPE_INTO_QUOTED_RX.matcher(goal.trim());
        if (m.matches()) {
            String text = m.group(1);
            String target = m.group(2).trim();
            if (!text.isEmpty() && !target.isEmpty()) {
                return new String[]{text, target};
            }
        }
        return null;
    }

    private static String redactSecrets(String s) {
        if (s == null || s.isEmpty()) return "";
        String r = SECRET_PARAM_RX.matcher(s).replaceAll("$1[REDACTED]");
        r = GOOGLE_KEY_RX.matcher(r).replaceAll("[REDACTED]");
        r = SK_KEY_RX.matcher(r).replaceAll("[REDACTED]");
        r = BEARER_RX.matcher(r).replaceAll("$1[REDACTED]");
        return r;
    }

    private static double scoreLabelMatch(String label, String query) {
        if (label == null || query == null) return 0.0;
        String l = label.toLowerCase(Locale.ROOT).trim();
        String q = query.toLowerCase(Locale.ROOT).trim();
        if (l.isEmpty() || q.isEmpty()) return 0.0;
        if (l.equals(q)) return 0.96;
        if (q.length() >= 3 && l.contains(q)) return 0.78 + 0.14 * q.length() / Math.max(1, l.length());
        if (l.length() >= 3 && q.contains(l)) return 0.70 + 0.14 * l.length() / Math.max(1, q.length());
        return PrecisionGrounder.cleanTargetCore(q).equals(l) ? 0.90 : 0.0;
    }

    private static String safeInline(String s, int maxLen) {
        if (s == null) return "";
        String t = s.replace('\r', ' ').replace('\n', ' ').trim();
        return t.length() > maxLen ? t.substring(0, maxLen) : t;
    }

    private static int clamp(int val, int min, int max) {
        if (max < min) return min;
        return Math.max(min, Math.min(max, val));
    }

    private static Robot newRobotOrNull() {
        if (GraphicsEnvironment.isHeadless()) return null;
        try {
            return new Robot();
        } catch (AWTException | SecurityException ignored) {
            return null;
        }
    }

    private static long elapsedMs(long t0) {
        return Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
    }

    private static void safeRun(Runnable r) {
        if (r == null) return;
        try {
            r.run();
        } catch (Throwable ignored) {}
    }
}
