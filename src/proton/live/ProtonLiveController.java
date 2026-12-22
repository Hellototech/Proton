package proton.live;

import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.datatransfer.StringSelection;
import java.awt.event.KeyEvent;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;
import javax.swing.SwingUtilities;
import proton.ai.Brain;
import proton.ai.LocalAiKit;
import proton.ai.UserFacts;
import proton.automation.CdpBrowserKit;
import proton.automation.GlobalHotkeyHook;
import proton.automation.UiaOcrBridge;
import proton.automation.UiaOcrBridge.UiaBridge;
import proton.core.AppState;
import proton.core.PrivacyShield;
import proton.core.SafetyGate;
import proton.live.DecisionClicker.ExecutionResult;
import proton.live.DecisionClicker.StepDecision;
import proton.live.LiveContracts.AudioListener;
import proton.live.LiveContracts.ClickCandidate;
import proton.live.LiveContracts.FloatingBarActions;
import proton.live.LiveContracts.GuardPolicy;
import proton.live.LiveContracts.LiveState;
import proton.live.LiveContracts.SafetyVerdict;
import proton.live.LiveContracts.SavedWorkflow;
import proton.live.LiveContracts.SocketListener;
import proton.live.LiveContracts.WorkflowStep;
import proton.ui.ProtonFloatingBar;
import proton.ui.ProtonFrame;
import proton.ui.ProtonTray;
import proton.ui.ScreenAuraOverlay;
import proton.ui.UiWidgets;

/**
 * The 3-Slot Conductor for PROTON Live Engine:
 * <ol>
 *   <li><b>Slot 1 — Full-Duplex Voice:</b> {@link LiveSocketClient} + {@link AudioDuplexEngine}</li>
 *   <li><b>Slot 2 — Fast Decision Clicker + Pre-Click Safety Gate:</b>
 *       {@link DecisionClicker} + {@link LiveSafetyScorer} + {@link WorkflowVault}</li>
 *   <li><b>Slot 3 — Swappable Thinking / Research Model:</b>
 *       {@link ResearchKit} + configured {@link Brain} deep/chat model</li>
 * </ol>
 */
public final class ProtonLiveController implements FloatingBarActions {
    private static final String LIVE_WS_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    private static final long SETUP_TIMEOUT_MS = 6_000L;
    private static final long FALLBACK_DELAY_MS = 250L;
    private static final long ERROR_HIDE_DELAY_MS = 3_500L;
    private static final long APPROVAL_TIMEOUT_MS = 120_000L;
    private static final int MAX_SUBTITLE_CHARS = 140;
    private static final int MAX_HISTORY_TEXT_CHARS = 1200;
    private static final int MAX_RESEARCH_INPUT_CHARS = 8000;
    private static final int SAVE_CHIP_MIN_STEPS = 2;

    private static final Pattern KEY_REDACT_RX =
            Pattern.compile("([?&](?:key|api_key|token)=)[^&\\s\"']+", Pattern.CASE_INSENSITIVE);
    private static final Pattern GOOGLE_KEY_RX = Pattern.compile("AIza[0-9A-Za-z_-]{16,}");
    private static final Pattern SK_KEY_RX = Pattern.compile("sk-[0-9A-Za-z_-]{16,}");
    private static final Pattern BEARER_RX = Pattern.compile("(?i)(Bearer\\s+)[^\\s\"']+");
    private static final Pattern SHELL_META_RX = Pattern.compile("[&|^<>\\r\\n\"]");
    private static final Pattern DIRECT_OPEN_RX = Pattern.compile(
            "(?i)^(?:please\\s+)?(?:open|launch|start)\\s+(?:the\\s+)?(?:app\\s+)?([a-z0-9][a-z0-9 ._:/-]{0,60})$");
    private static final Map<String, String> WIN_APP_URI_ALIASES = buildWinAppAliases();

    private static Map<String, String> buildWinAppAliases() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("spotify", "spotify:");
        m.put("whatsapp", "whatsapp:");
        m.put("discord", "discord:");
        m.put("telegram", "tg:");
        m.put("slack", "slack:");
        m.put("settings", "ms-settings:");
        m.put("windows settings", "ms-settings:");
        m.put("calculator", "calc.exe");
        m.put("calc", "calc.exe");
        m.put("notepad", "notepad.exe");
        m.put("paint", "mspaint.exe");
        m.put("mspaint", "mspaint.exe");
        m.put("file explorer", "explorer.exe");
        m.put("explorer", "explorer.exe");
        m.put("files", "explorer.exe");
        m.put("terminal", "wt.exe");
        m.put("windows terminal", "wt.exe");
        m.put("cmd", "cmd.exe");
        m.put("command prompt", "cmd.exe");
        m.put("powershell", "powershell.exe");
        m.put("task manager", "taskmgr.exe");
        m.put("chrome", "chrome");
        m.put("google chrome", "chrome");
        m.put("edge", "msedge");
        m.put("microsoft edge", "msedge");
        m.put("brave", "brave");
        m.put("firefox", "firefox");
        m.put("vscode", "code");
        m.put("vs code", "code");
        m.put("visual studio code", "code");
        m.put("word", "winword");
        m.put("excel", "excel");
        m.put("powerpoint", "powerpnt");
        m.put("store", "ms-windows-store:");
        m.put("microsoft store", "ms-windows-store:");
        m.put("clock", "ms-clock:");
        m.put("camera", "microsoft.windows.camera:");
        m.put("mail", "outlookmail:");
        m.put("outlook", "outlook");
        m.put("steam", "steam:");
        m.put("vlc", "vlc");
        return Collections.unmodifiableMap(m);
    }

    private static final List<String> DEFAULT_MODEL_PRIORITY = Collections.unmodifiableList(Arrays.asList(
            "models/gemini-4-live",
            "models/gemini-live-1",
            "models/gemini-3.8-live"
    ));

    private static final ProtonLiveController INSTANCE = new ProtonLiveController();

    private final Object lifecycleLock = new Object();
    private final Object transcriptLock = new Object();
    private final Object approvalLock = new Object();
    private final List<Runnable> stateListeners = new CopyOnWriteArrayList<>();

    private final AtomicLong sessionGen = new AtomicLong(0L);
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final AtomicBoolean sessionReady = new AtomicBoolean(false);
    private final AtomicBoolean muted = new AtomicBoolean(false);
    private final AtomicBoolean rxAudioLoggedForTurn = new AtomicBoolean(false);
    private final AtomicInteger stepsSinceLastSave = new AtomicInteger(0);

    private volatile LiveState state = LiveState.IDLE;
    private volatile LiveState stateBeforeApproval = LiveState.LISTENING;
    private volatile GuardPolicy guardPolicy = loadGuardPolicy();
    private volatile Window hostWindow;
    private volatile Brain brainRef;
    private volatile LiveSocketClient socketClient;
    private volatile AudioDuplexEngine audioEngine;
    private volatile DecisionClicker decisionClicker;
    private volatile WorkflowVault workflowVault;
    private volatile ProtonFloatingBar floatingBar;
    private volatile ScreenAuraOverlay auraOverlay;
    private volatile Thread connectThread;
    private volatile CompletableFuture<Boolean> pendingApprovalFuture;
    private volatile String lastSuggestedWorkflowName = "";

    private final StringBuilder inputTranscriptBuf = new StringBuilder();
    private final StringBuilder outputTranscriptBuf = new StringBuilder();

    private final ExecutorService toolExecutor = Executors.newSingleThreadExecutor(daemonFactory("proton-live-tool"));
    private final ExecutorService auxExecutor = Executors.newCachedThreadPool(daemonFactory("proton-live-aux"));

    private ProtonLiveController() {
        this.workflowVault = new WorkflowVault();
    }

    public static ProtonLiveController getInstance() {
        return INSTANCE;
    }

    /* ============================================================
     *  Static Convenience API (Matches ProtonFrame / ProtonTray / UiWidgets)
     * ============================================================ */

    public static void addStateListener(Runnable listener) {
        if (listener != null) INSTANCE.stateListeners.add(listener);
    }

    public static void removeStateListener(Runnable listener) {
        if (listener != null) INSTANCE.stateListeners.remove(listener);
    }

    public static boolean isActive() {
        return INSTANCE.active.get();
    }

    public static LiveState getState() {
        return INSTANCE.state;
    }

    public static void toggle() {
        INSTANCE.toggleSession();
    }

    public static void toggle(Window owner) {
        if (owner != null) INSTANCE.hostWindow = owner;
        INSTANCE.toggleSession();
    }

    public static void startSession(Window owner) {
        if (owner != null) INSTANCE.hostWindow = owner;
        INSTANCE.startSession();
    }

    public static void stopActive() {
        INSTANCE.endSession();
    }

    public static void refreshThemeActive() {
        if (INSTANCE.floatingBar != null || INSTANCE.auraOverlay != null) {
            INSTANCE.refreshTheme();
        }
    }

    /**
     * Hook called from {@code AppState.abortAndPurge -> UiWidgets.purgeRuntime()}.
     * Immediately flushes playback, denies any pending approval, and stops the Live
     * session cleanly on Double-Esc abort.
     */
    public static void onPurgeRuntime() {
        INSTANCE.handlePurgeRuntime();
    }

    /* ============================================================
     *  Instance Lifecycle API
     * ============================================================ */

    public void toggleSession() {
        if (active.get()) {
            endSession();
        } else {
            startSession();
        }
    }

    public void startSession() {
        final long gen;
        final Brain brain;
        final ProtonFloatingBar bar;
        final ScreenAuraOverlay aura;
        final AudioDuplexEngine audio;
        final DecisionClicker clicker;

        synchronized (lifecycleLock) {
            if (active.get()) {
                return;
            }
            brain = resolveBrain(hostWindow);
            this.brainRef = brain;
            if (brain != null) {
                LiveToolBridge.setDefaultBrain(brain);
                try { brain.stopSpeaking(); } catch (Throwable ignored) {}
            }

            gen = sessionGen.incrementAndGet();
            active.set(true);
            sessionReady.set(false);
            muted.set(false);
            rxAudioLoggedForTurn.set(false);
            stepsSinceLastSave.set(0);
            lastSuggestedWorkflowName = "";
            guardPolicy = loadGuardPolicy();
            clearTranscriptBuffers();
            if (workflowVault == null) workflowVault = new WorkflowVault();
            workflowVault.clearRingBuffer();

            if (floatingBar == null) floatingBar = new ProtonFloatingBar(this);
            if (auraOverlay == null) auraOverlay = new ScreenAuraOverlay();
            if (audioEngine == null) audioEngine = new AudioDuplexEngine();
            if (decisionClicker == null) decisionClicker = new DecisionClicker(brain);
            else decisionClicker.setBrain(brain);

            bar = floatingBar;
            aura = auraOverlay;
            audio = audioEngine;
            clicker = decisionClicker;

            clicker.setUiCallbacks(
                    () -> {
                        bar.setHiddenForCapture(true);
                        aura.setHiddenForCapture(true);
                    },
                    () -> {
                        aura.setHiddenForCapture(false);
                        bar.setHiddenForCapture(false);
                    }
            );
        }

        setState(LiveState.CONNECTING);
        bar.setMicMuted(false);
        bar.setGuardPolicy(guardPolicy);
        bar.setWorkflows(safeListWorkflows());
        bar.setLiveState(LiveState.CONNECTING, "Connecting\u2026");
        bar.setSubtitle("Connecting to PROTON Live\u2026");
        bar.clearApprovalBanner();
        bar.showBar();

        aura.setWarningMode(false);
        aura.setAuraActive(false, null);

        String apiKey = resolveGoogleKey(brain);
        if (LocalAiKit.isLocalOnly()) {
            failPreConnect(gen, "PROTON Live requires Cloud or Hybrid AI mode (Local Offline active)");
            return;
        }
        if (apiKey.isEmpty()) {
            failPreConnect(gen, "Add a Google API key in Settings to start PROTON Live");
            return;
        }

        List<String> models = buildModelFallbackOrder(AppState.liveVoiceModel);
        Thread t = new Thread(() -> runConnectSequence(gen, apiKey, models, bar, aura, audio),
                "proton-live-connect");
        t.setDaemon(true);
        connectThread = t;
        t.start();
    }

    @Override
    public void endSession() {
        AppState.activeRunEpoch.incrementAndGet();
        stopInternal(false);
    }

    public void refreshTheme() {
        ProtonFloatingBar bar = this.floatingBar;
        if (bar != null) {
            try { bar.refreshTheme(); } catch (Throwable ignored) {}
        }
        ScreenAuraOverlay aura = this.auraOverlay;
        if (aura != null) {
            try { aura.refreshTheme(); } catch (Throwable ignored) {}
        }
    }

    public void abortAndPurge(String reason) {
        String safeReason = sanitizeText(reason == null || reason.trim().isEmpty() ? "Stopped" : reason.trim());
        resolvePendingApproval(false);
        AudioDuplexEngine audio = this.audioEngine;
        if (audio != null) {
            try { audio.flushPlayback(); } catch (Throwable ignored) {}
        }
        rxAudioLoggedForTurn.set(false);
        ScreenAuraOverlay aura = this.auraOverlay;
        if (aura != null) {
            try {
                aura.setWarningMode(false);
                aura.setAuraActive(false, null);
            } catch (Throwable ignored) {}
        }
        ProtonFloatingBar bar = this.floatingBar;
        if (bar != null) {
            try {
                bar.clearApprovalBanner();
                bar.setResearchBusy(false);
                bar.setSubtitle(safeReason);
            } catch (Throwable ignored) {}
        }
        AppState.abortAndPurge(safeReason);
        if (active.get() && state != LiveState.IDLE) {
            setState(LiveState.LISTENING);
            if (bar != null) bar.setLiveState(LiveState.LISTENING, "Stopped");
        }
    }

    private void handlePurgeRuntime() {
        resolvePendingApproval(false);
        AudioDuplexEngine audio = this.audioEngine;
        if (audio != null) {
            try { audio.flushPlayback(); } catch (Throwable ignored) {}
        }
        rxAudioLoggedForTurn.set(false);
        ScreenAuraOverlay aura = this.auraOverlay;
        if (aura != null) {
            try {
                aura.setWarningMode(false);
                aura.setAuraActive(false, null);
            } catch (Throwable ignored) {}
        }
        ProtonFloatingBar bar = this.floatingBar;
        if (bar != null) {
            try {
                bar.clearApprovalBanner();
                bar.setResearchBusy(false);
            } catch (Throwable ignored) {}
        }
        if (active.get() && "Stopped (Double-Esc)".equals(AppState.lastAbortReason)) {
            stopInternal(false);
        }
    }

    /* ============================================================
     *  LiveContracts.FloatingBarActions
     * ============================================================ */

    @Override
    public void toggleMic() {
        if (!active.get()) return;
        boolean next = !muted.get();
        muted.set(next);
        AudioDuplexEngine audio = this.audioEngine;
        if (audio != null) audio.setMuted(next);
        ProtonFloatingBar bar = this.floatingBar;
        if (bar != null) {
            bar.setMicMuted(next);
            bar.setSubtitle(next ? "Mic muted" : "Mic active");
        }
    }

    @Override
    public void toggleGuardPolicy() {
        GuardPolicy next = (guardPolicy == GuardPolicy.SAFE) ? GuardPolicy.YOLO : GuardPolicy.SAFE;
        guardPolicy = next;
        AppState.setDefaultGuardPolicy(next.name());
        ProtonFloatingBar bar = this.floatingBar;
        if (bar != null) {
            bar.setGuardPolicy(next);
            bar.setSubtitle(next == GuardPolicy.SAFE
                    ? "Guard policy: Safe (ask before risky actions)"
                    : "Guard policy: YOLO (auto-allow low risk; blocks high risk & injections)");
        }
    }

    @Override
    public void sendText(String text) {
        if (!active.get() || text == null) return;
        String clean = text.trim();
        if (clean.isEmpty()) return;

        ProtonFloatingBar bar = this.floatingBar;
        if (bar != null) {
            bar.setSubtitle("You: " + truncate(clean, MAX_SUBTITLE_CHARS));
            bar.appendHistory("user", truncate(clean, MAX_HISTORY_TEXT_CHARS));
        }

        // Direct instant fast-path for simple "open <app/url>" commands (works even if Live socket is connecting/offline).
        String directOpenTarget = extractDirectOpenTarget(clean);
        if (directOpenTarget != null) {
            final long gen = sessionGen.get();
            final long epoch = AppState.currentEpoch();
            final String target = directOpenTarget;
            auxExecutor.execute(() -> {
                Map<String, Object> args = Collections.singletonMap("target", target);
                Map<String, Object> res = executeOpenAppOrUrlTool(gen, args, AppState.toJson(args), epoch);
                boolean ok = Boolean.TRUE.equals(res.get("ok"));
                String msg = ok ? AppState.sv(res.get("summary")) : AppState.sv(res.get("error"));
                if (msg.isEmpty()) msg = ok ? ("Opened " + target) : ("Could not open " + target);
                if (bar != null) {
                    bar.setSubtitle(truncate(msg, MAX_SUBTITLE_CHARS));
                    bar.appendHistory("assistant", truncate(msg, MAX_HISTORY_TEXT_CHARS));
                }
                LiveSocketClient sock = this.socketClient;
                if (sock != null && sock.isOpen() && sessionReady.get()) {
                    String syncNote = "User typed: " + clean + ". Already executed: " + msg + ".";
                    sock.sendText("{\"realtimeInput\":{\"text\":" + AppState.quoteJson(syncNote) + "}}");
                }
            });
            return;
        }

        // Check if user's typed command matches a saved workflow directly
        SavedWorkflow matched = workflowVault != null ? workflowVault.findMatchingWorkflow(clean) : null;
        LiveSocketClient sock = this.socketClient;
        if (sock != null && sock.isOpen() && sessionReady.get()) {
            String json = "{\"realtimeInput\":{\"text\":" + AppState.quoteJson(clean) + "}}";
            sock.sendText(json);
        } else if (matched != null) {
            runWorkflow(matched.id());
        }
    }

    static String extractDirectOpenTarget(String text) {
        if (text == null) return null;
        String t = text.trim();
        if (t.isEmpty() || t.length() > 72) return null;
        String low = t.toLowerCase(Locale.ROOT);
        if (low.contains(" and ") || low.contains(" then ") || low.contains(" with ")
                || low.contains(" search ") || low.contains(" play ") || low.contains(" send ")
                || low.contains(" type ") || low.contains(" click ") || low.contains(";") || low.contains(",")) {
            return null;
        }
        java.util.regex.Matcher m = DIRECT_OPEN_RX.matcher(t);
        if (!m.matches()) return null;
        String target = m.group(1).trim();
        if (target.isEmpty() || SHELL_META_RX.matcher(target).find()) return null;
        if (target.endsWith(".") && !looksLikeUrl(target)) target = target.substring(0, target.length() - 1).trim();
        if (target.isEmpty()) return null;
        return target;
    }

    @Override
    public void approvePendingAction(boolean approved) {
        resolvePendingApproval(approved);
        ProtonFloatingBar bar = this.floatingBar;
        if (bar != null) {
            bar.clearApprovalBanner();
            bar.setSubtitle(approved ? "Approved \u2014 executing\u2026" : "Action denied");
        }
        ScreenAuraOverlay aura = this.auraOverlay;
        if (aura != null) {
            aura.setWarningMode(false);
        }
        if (state == LiveState.AWAITING_APPROVAL) {
            LiveState restore = stateBeforeApproval != null ? stateBeforeApproval : LiveState.LISTENING;
            setState(restore);
            if (bar != null) bar.setLiveState(restore, statusLabelFor(restore));
        }
    }

    @Override
    public void saveLastRunAsWorkflow(String name) {
        if (workflowVault == null) return;
        String chosen = (name == null || name.trim().isEmpty())
                ? (!lastSuggestedWorkflowName.isEmpty() ? lastSuggestedWorkflowName : "Saved Workflow")
                : name.trim();
        auxExecutor.execute(() -> {
            try {
                SavedWorkflow saved = workflowVault.distillAndSaveRecent(chosen);
                stepsSinceLastSave.set(0);
                lastSuggestedWorkflowName = "";
                ProtonFloatingBar bar = this.floatingBar;
                if (bar != null) {
                    bar.setWorkflows(safeListWorkflows());
                    bar.setSubtitle("Saved workflow: " + saved.name());
                }
            } catch (IOException ex) {
                ProtonFloatingBar bar = this.floatingBar;
                if (bar != null) {
                    bar.setSubtitle("Could not save workflow: " + sanitizeText(ex.getMessage()));
                }
            }
        });
    }

    @Override
    public void runWorkflow(String workflowId) {
        if (!active.get() || workflowId == null || workflowId.trim().isEmpty()) return;
        final long gen = sessionGen.get();
        final long epoch = AppState.currentEpoch();
        final String id = workflowId.trim();
        toolExecutor.execute(() -> {
            if (!isSessionActive(gen) || !AppState.isEpochCurrent(epoch)) return;
            Map<String, Object> out = executeSavedWorkflowInternal(gen, id, "", epoch);
            ProtonFloatingBar bar = this.floatingBar;
            if (bar != null) {
                String msg = AppState.sv(out.get("summary"));
                if (msg.isEmpty()) msg = AppState.sv(out.get("error"));
                if (!msg.isEmpty()) bar.setSubtitle(truncate(msg, MAX_SUBTITLE_CHARS));
            }
        });
    }

    @Override
    public void runResearch(String query) {
        if (query == null || query.trim().isEmpty()) return;
        final long gen = sessionGen.get();
        final long epoch = AppState.currentEpoch();
        final String clean = query.trim();
        auxExecutor.execute(() -> {
            String summary = runResearchInternal(gen, clean, epoch);
            if (!summary.isEmpty()) {
                ProtonFloatingBar bar = this.floatingBar;
                if (bar != null) bar.setSubtitle("Research ready: " + truncate(clean, 80));
            }
        });
    }

    /* ============================================================
     *  Slot 1 — Full-Duplex Voice (LiveSocketClient + AudioDuplexEngine)
     * ============================================================ */

    private void failPreConnect(long gen, String message) {
        String safe = sanitizeText(message);
        System.out.println("[proton] live unavailable: " + safe);
        setState(LiveState.ERROR);
        ProtonFloatingBar bar = this.floatingBar;
        if (bar != null) {
            bar.setLiveState(LiveState.ERROR, "Unavailable");
            bar.setSubtitle(safe);
        }
        scheduleAutoErrorCleanup(gen);
    }

    private void scheduleAutoErrorCleanup(long gen) {
        Thread cleaner = new Thread(() -> {
            try {
                Thread.sleep(ERROR_HIDE_DELAY_MS);
            } catch (InterruptedException ignored) {
                return;
            }
            if (sessionGen.get() == gen && active.get() && state == LiveState.ERROR) {
                stopInternal(false);
            }
        }, "proton-live-error-hide");
        cleaner.setDaemon(true);
        cleaner.start();
    }

    private void runConnectSequence(long gen, String apiKey, List<String> models,
                                    ProtonFloatingBar bar, ScreenAuraOverlay aura,
                                    AudioDuplexEngine audio) {
        String encodedKey = URLEncoder.encode(apiKey, StandardCharsets.UTF_8);
        String wssUrl = LIVE_WS_ENDPOINT + encodedKey;
        String setupPrompt = buildSystemInstruction();
        List<Map<String, Object>> geminiTools = buildGeminiToolsList();

        for (int i = 0; i < models.size(); i++) {
            if (!isSessionActive(gen)) return;

            final String model = models.get(i);
            System.out.println("[proton] live connecting -> " + model);
            bar.setLiveState(LiveState.CONNECTING, "Connecting\u2026");
            bar.setSubtitle("Connecting (" + shortModelName(model) + ")\u2026");

            final CountDownLatch setupLatch = new CountDownLatch(1);
            final AtomicBoolean attemptClosed = new AtomicBoolean(false);
            final AtomicBoolean setupAck = new AtomicBoolean(false);
            final LiveSocketClient client = new LiveSocketClient();
            this.socketClient = client;

            final String setupPayload = buildSetupJson(model, setupPrompt, geminiTools);

            client.connect(wssUrl, CONNECT_TIMEOUT_MS, new SocketListener() {
                @Override
                public void onOpen() {
                    if (!isSessionActive(gen) || socketClient != client) {
                        client.close();
                        attemptClosed.set(true);
                        setupLatch.countDown();
                        return;
                    }
                    System.out.println("[proton] live 101 OK");
                    client.sendText(setupPayload);
                }

                @Override
                public void onMessage(String utf8Json) {
                    if (!isSessionActive(gen) || socketClient != client) return;
                    handleServerMessage(gen, model, utf8Json, setupAck, setupLatch);
                }

                @Override
                public void onClose(int code, String reason) {
                    String safeReason = sanitizeText(reason);
                    System.out.println("[proton] live closed (" + code + "): " + safeReason);
                    attemptClosed.set(true);
                    setupLatch.countDown();
                    if (setupAck.get() && isSessionActive(gen) && socketClient == client) {
                        AppState.activeRunEpoch.incrementAndGet();
                        handlePostSetupDisconnect(gen, code, safeReason);
                    }
                }

                @Override
                public void onError(Throwable err) {
                    String msg = sanitizeText(err == null ? "" : err.getMessage());
                    if (!msg.isEmpty()) {
                        System.out.println("[proton] live socket error (" + shortModelName(model) + "): " + msg);
                    }
                    attemptClosed.set(true);
                    setupLatch.countDown();
                }
            });

            long deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SETUP_TIMEOUT_MS);
            while (isSessionActive(gen) && !setupAck.get() && !attemptClosed.get()) {
                long remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime());
                if (remMs <= 0L) break;
                try {
                    setupLatch.await(Math.min(200L, remMs), TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    if (!isSessionActive(gen)) {
                        client.close();
                        return;
                    }
                }
            }

            if (!isSessionActive(gen)) {
                client.close();
                return;
            }

            if (setupAck.get()) {
                activateAudioEngine(gen, bar, aura, audio);
                return;
            }

            if (socketClient == client) {
                socketClient = null;
            }
            client.close();

            if (i + 1 < models.size()) {
                try {
                    Thread.sleep(FALLBACK_DELAY_MS);
                } catch (InterruptedException ie) {
                    if (!isSessionActive(gen)) return;
                }
            }
        }

        if (isSessionActive(gen)) {
            setState(LiveState.ERROR);
            bar.setLiveState(LiveState.ERROR, "Connection failed");
            bar.setSubtitle("Unable to connect to PROTON Live (check API key or network)");
            scheduleAutoErrorCleanup(gen);
        }
    }

    private void activateAudioEngine(long gen, ProtonFloatingBar bar,
                                     ScreenAuraOverlay aura, AudioDuplexEngine audio) {
        if (!isSessionActive(gen)) return;
        sessionReady.set(true);
        setState(LiveState.LISTENING);
        bar.setLiveState(LiveState.LISTENING, "Listening");
        bar.setMicMuted(muted.get());
        bar.setGuardPolicy(guardPolicy);
        bar.setSubtitle("Live \u00B7 Listening");
        aura.setWarningMode(false);

        audio.setMuted(muted.get());
        audio.start(new AudioListener() {
            @Override
            public void onMicPcmChunk(byte[] pcm16kMono, float rmsLevel) {
                if (!isSessionActive(gen) || !sessionReady.get()) return;
                bar.setMicLevel(rmsLevel);
                if (state == LiveState.SPEAKING && !audio.isSpeaking()) {
                    setState(LiveState.LISTENING);
                    bar.setLiveState(LiveState.LISTENING, "Listening");
                }
                LiveSocketClient sock = socketClient;
                if (sock != null && sock.isOpen() && pcm16kMono != null && pcm16kMono.length > 0) {
                    String b64 = Base64.getEncoder().encodeToString(pcm16kMono);
                    String json = "{\"realtimeInput\":{\"audio\":{\"data\":\"" + b64
                            + "\",\"mimeType\":\"audio/pcm;rate=16000\"}}}";
                    sock.sendText(json);
                }
            }

            @Override
            public void onLocalBargeIn() {
                if (!isSessionActive(gen)) return;
                audio.flushPlayback();
                rxAudioLoggedForTurn.set(false);
                flushTranscriptToHistory("assistant", outputTranscriptBuf);
                if (state == LiveState.SPEAKING) {
                    setState(LiveState.LISTENING);
                    bar.setLiveState(LiveState.LISTENING, "Listening");
                }
            }
        });
    }

    private void handlePostSetupDisconnect(long gen, int code, String reason) {
        if (!isSessionActive(gen)) return;
        boolean abnormal = code != 1000 && code != 1001;
        if (abnormal) {
            setState(LiveState.ERROR);
            ProtonFloatingBar bar = this.floatingBar;
            if (bar != null) {
                bar.setLiveState(LiveState.ERROR, "Disconnected");
                bar.setSubtitle(reason.isEmpty() ? ("Live disconnected (" + code + ")") : reason);
            }
            stopMediaOnly();
            scheduleAutoErrorCleanup(gen);
        } else {
            stopInternal(false);
        }
    }

    @SuppressWarnings("unchecked")
    private void handleServerMessage(long gen, String model, String utf8Json,
                                     AtomicBoolean setupAck, CountDownLatch setupLatch) {
        if (utf8Json == null || utf8Json.trim().isEmpty()) return;
        Object parsed;
        try {
            parsed = Brain.jparse(utf8Json);
        } catch (Throwable t) {
            parsed = WorkflowVault.tryParseJson(utf8Json);
        }
        if (!(parsed instanceof Map)) return;
        Map<String, Object> root = (Map<String, Object>) parsed;

        if (root.containsKey("setupComplete")) {
            if (setupAck.compareAndSet(false, true)) {
                System.out.println("[proton] live setupComplete -> " + model);
                setupLatch.countDown();
            }
            return;
        }

        Object scObj = root.get("serverContent");
        if (scObj instanceof Map) {
            handleServerContent(gen, (Map<String, Object>) scObj);
        }

        Object tcObj = root.get("toolCall");
        if (tcObj instanceof Map) {
            handleToolCall(gen, (Map<String, Object>) tcObj);
        }
    }

    @SuppressWarnings("unchecked")
    private void handleServerContent(long gen, Map<String, Object> sc) {
        if (!isSessionActive(gen)) return;

        ProtonFloatingBar bar = this.floatingBar;
        AudioDuplexEngine audio = this.audioEngine;

        if (Boolean.TRUE.equals(sc.get("interrupted"))) {
            if (audio != null) audio.flushPlayback();
            rxAudioLoggedForTurn.set(false);
            flushTranscriptToHistory("assistant", outputTranscriptBuf);
            if (state != LiveState.ACTING && state != LiveState.AWAITING_APPROVAL && state != LiveState.THINKING) {
                setState(LiveState.LISTENING);
                if (bar != null) bar.setLiveState(LiveState.LISTENING, "Listening");
            }
        }

        Object inTrObj = sc.get("inputTranscription");
        if (inTrObj instanceof Map) {
            String txt = stringVal(((Map<String, Object>) inTrObj).get("text"));
            if (!txt.isEmpty()) {
                String sub = appendTranscript("assistant", outputTranscriptBuf, inputTranscriptBuf, txt);
                if (bar != null && !sub.isEmpty()) {
                    bar.setSubtitle("You: " + sub);
                }
            }
        }

        Object outTrObj = sc.get("outputTranscription");
        if (outTrObj instanceof Map) {
            String txt = stringVal(((Map<String, Object>) outTrObj).get("text"));
            if (!txt.isEmpty()) {
                String sub = appendTranscript("user", inputTranscriptBuf, outputTranscriptBuf, txt);
                if (bar != null && !sub.isEmpty()) {
                    bar.setSubtitle(sub);
                }
            }
        }

        Object mtObj = sc.get("modelTurn");
        if (mtObj instanceof Map) {
            Object partsObj = ((Map<String, Object>) mtObj).get("parts");
            if (partsObj instanceof List) {
                for (Object item : (List<?>) partsObj) {
                    if (!(item instanceof Map)) continue;
                    Map<String, Object> part = (Map<String, Object>) item;
                    Object inlineObj = part.get("inlineData");
                    if (inlineObj instanceof Map) {
                        Map<String, Object> inline = (Map<String, Object>) inlineObj;
                        String mime = AppState.sv(inline.get("mimeType")).toLowerCase(Locale.ROOT);
                        String rawB64 = stringVal(inline.get("data"));
                        if (!rawB64.isEmpty() && (mime.isEmpty() || mime.startsWith("audio/"))) {
                            String compactB64 = stripWhitespace(rawB64);
                            if (!compactB64.isEmpty()) {
                                try {
                                    byte[] pcm = Base64.getDecoder().decode(compactB64);
                                    if (pcm.length > 0) {
                                        if (rxAudioLoggedForTurn.compareAndSet(false, true)) {
                                            System.out.println("[proton] live rx audio (" + pcm.length + "B)");
                                        }
                                        if (state != LiveState.ACTING && state != LiveState.AWAITING_APPROVAL
                                                && state != LiveState.THINKING) {
                                            setState(LiveState.SPEAKING);
                                            if (bar != null) bar.setLiveState(LiveState.SPEAKING, "Speaking");
                                        }
                                        if (audio != null) {
                                            audio.playPcm24k(pcm);
                                        }
                                    }
                                } catch (IllegalArgumentException ignored) {}
                            }
                        }
                    }
                }
            }
        }

        if (Boolean.TRUE.equals(sc.get("turnComplete")) || Boolean.TRUE.equals(sc.get("generationComplete"))) {
            rxAudioLoggedForTurn.set(false);
            flushTranscriptToHistory("user", inputTranscriptBuf);
            flushTranscriptToHistory("assistant", outputTranscriptBuf);
            if (state == LiveState.SPEAKING && (audio == null || !audio.isSpeaking())) {
                setState(LiveState.LISTENING);
                if (bar != null) bar.setLiveState(LiveState.LISTENING, "Listening");
            }
        }
    }

    /* ============================================================
     *  Slot 2 — Tool Dispatch, DecisionClicker, Safety Gate & WorkflowVault
     * ============================================================ */

    @SuppressWarnings("unchecked")
    private void handleToolCall(long gen, Map<String, Object> tc) {
        if (!isSessionActive(gen)) return;
        Object fcObj = tc.get("functionCalls");
        if (!(fcObj instanceof List)) return;
        List<?> rawCalls = (List<?>) fcObj;
        List<Map<String, Object>> calls = new ArrayList<>();
        for (Object o : rawCalls) {
            if (o instanceof Map) calls.add((Map<String, Object>) o);
        }
        if (calls.isEmpty()) return;

        final long epoch = AppState.currentEpoch();
        final AtomicInteger remaining = new AtomicInteger(calls.size());
        final List<Map<String, Object>> responses = Collections.synchronizedList(new ArrayList<>(calls.size()));

        ProtonFloatingBar bar = this.floatingBar;
        String firstName = AppState.sv(calls.get(0).get("name"));
        LiveState busyState = "deep_research".equalsIgnoreCase(firstName) ? LiveState.THINKING : LiveState.ACTING;
        setState(busyState);
        if (bar != null) {
            bar.setLiveState(busyState, formatWorkingLabel(calls.get(0)));
        }

        for (Map<String, Object> fc : calls) {
            final String callId = AppState.sv(fc.get("id"));
            final String fnName = AppState.sv(fc.get("name")).toLowerCase(Locale.ROOT);
            final Map<String, Object> args = (fc.get("args") instanceof Map)
                    ? (Map<String, Object>) fc.get("args")
                    : Collections.emptyMap();
            final String argsJson = AppState.toJson(args);

            ExecutorService exec = "stop_all".equals(fnName) ? auxExecutor : toolExecutor;
            exec.execute(() -> {
                Map<String, Object> resultObj;
                try {
                    resultObj = executeTool(gen, fnName, args, argsJson, epoch, true);
                } catch (Throwable t) {
                    String msg = sanitizeText(t.getMessage());
                    resultObj = errMap(msg.isEmpty() ? t.getClass().getSimpleName() : msg);
                }

                if (Boolean.TRUE.equals(resultObj.get("ok")) && isRecordableTool(fnName)) {
                    String summary = AppState.sv(resultObj.get("summary"));
                    if (summary.isEmpty()) summary = fnName;
                    if (workflowVault != null) {
                        workflowVault.recordStep(fnName, argsJson, summary);
                    }
                    int count = stepsSinceLastSave.incrementAndGet();
                    if (count >= SAVE_CHIP_MIN_STEPS) {
                        String hint = suggestWorkflowName(fnName, args);
                        if (!hint.isEmpty()) lastSuggestedWorkflowName = hint;
                    }
                }

                Map<String, Object> respEntry = new LinkedHashMap<>();
                respEntry.put("id", callId);
                respEntry.put("name", fnName);
                respEntry.put("response", resultObj);
                responses.add(respEntry);

                if (remaining.decrementAndGet() == 0 && isSessionActive(gen)) {
                    LiveSocketClient sock = socketClient;
                    if (sock != null && sock.isOpen()) {
                        Map<String, Object> toolResp = new LinkedHashMap<>();
                        toolResp.put("functionResponses", new ArrayList<>(responses));
                        Map<String, Object> envelope = new LinkedHashMap<>();
                        envelope.put("toolResponse", toolResp);
                        sock.sendText(AppState.toJson(envelope));
                    }

                    // Show 1-click Save as Workflow chip after a clean multi-step sequence
                    if (stepsSinceLastSave.get() >= SAVE_CHIP_MIN_STEPS && floatingBar != null) {
                        String suggested = !lastSuggestedWorkflowName.isEmpty()
                                ? lastSuggestedWorkflowName : "Quick Workflow";
                        floatingBar.showSaveWorkflowChip(suggested);
                    }

                    if (state == LiveState.ACTING || state == LiveState.THINKING) {
                        AudioDuplexEngine audio = audioEngine;
                        LiveState next = (audio != null && audio.isSpeaking())
                                ? LiveState.SPEAKING : LiveState.LISTENING;
                        setState(next);
                        if (floatingBar != null) floatingBar.setLiveState(next, statusLabelFor(next));
                    }
                }
            });
        }
    }

    private Map<String, Object> executeTool(long gen, String fnName, Map<String, Object> args,
                                            String argsJson, long epoch, boolean allowWorkflowMatch) {
        if (!isSessionActive(gen) || !AppState.isEpochCurrent(epoch)) {
            return errMap("Action aborted (stale run epoch)");
        }
        switch (fnName) {
            case "desktop_task":
            case "desktop_step":
                return executeDesktopTaskTool(gen, args, epoch, allowWorkflowMatch);
            case "browser_action":
                return executeBrowserActionTool(gen, args, argsJson, epoch);
            case "open_app_or_url":
                return executeOpenAppOrUrlTool(gen, args, argsJson, epoch);
            case "run_saved_workflow":
                return executeSavedWorkflowInternal(
                        gen, AppState.sv(args.get("workflow_id")), AppState.sv(args.get("query")), epoch);
            case "deep_research": {
                String query = AppState.sv(args.get("query"));
                if (query.isEmpty()) return errMap("Missing required parameter: query");
                String voiceSummary = runResearchInternal(gen, query, epoch);
                Map<String, Object> res = okMap("research", "Researched: " + query);
                res.put("voice_summary", voiceSummary);
                return res;
            }
            case "stop_all": {
                String reason = AppState.sv(args.get("reason"));
                if (reason.isEmpty()) reason = "Stopped by voice command";
                abortAndPurge(reason);
                return okMap("runtime", "Stopped all active actions (" + reason + ")");
            }
            default:
                return errMap("Unknown tool: " + fnName);
        }
    }

    private Map<String, Object> executeDesktopTaskTool(long gen, Map<String, Object> args,
                                                       long epoch, boolean allowWorkflowMatch) {
        String goal = AppState.sv(args.get("goal"));
        if (goal.isEmpty()) goal = AppState.sv(args.get("target"));
        if (goal.isEmpty()) return errMap("Missing required parameter: goal");

        int maxSteps = AppState.iv(args.get("max_steps"), DecisionClicker.DEFAULT_VISUAL_MAX_STEPS);
        if (maxSteps <= 0) maxSteps = DecisionClicker.DEFAULT_VISUAL_MAX_STEPS;

        // Check WorkflowVault before multi-step exploration
        if (allowWorkflowMatch && workflowVault != null) {
            SavedWorkflow matched = workflowVault.findMatchingWorkflow(goal);
            if (matched != null && matched.steps() != null && !matched.steps().isEmpty()) {
                return executeSavedWorkflowInternal(gen, matched.id(), goal, epoch);
            }
        }

        DecisionClicker clicker = this.decisionClicker;
        if (clicker == null) return errMap("DecisionClicker unavailable");
        clicker.setBrain(resolveBrain(hostWindow));

        ProtonFloatingBar bar = this.floatingBar;
        ScreenAuraOverlay aura = this.auraOverlay;
        if (aura != null) {
            aura.setWarningMode(false);
            aura.setAuraActive(true, null);
            aura.pulseFrameAnalyzed();
        }

        final StringBuilder deniedReason = new StringBuilder();
        try {
            String summary = clicker.runVisualTask(
                    goal,
                    maxSteps,
                    epoch,
                    decision -> {
                        String targetLabel = buildDecisionTargetLabel(decision);
                        SafetyVerdict verdict = DecisionClicker.evaluateSafety(
                                decision, decision.activeWindowTitle, guardPolicy);
                        String gateErr = enforceVerdict(gen, targetLabel, verdict, epoch);
                        if (gateErr != null) {
                            deniedReason.setLength(0);
                            deniedReason.append(gateErr);
                            return false;
                        }
                        return true;
                    },
                    () -> {
                        if (bar != null) bar.setHiddenForCapture(true);
                        if (aura != null) aura.setHiddenForCapture(true);
                    },
                    () -> {
                        if (aura != null) aura.setHiddenForCapture(false);
                        if (bar != null) bar.setHiddenForCapture(false);
                    },
                    status -> {
                        if (aura != null && isSessionActive(gen)) {
                            aura.pulseFrameAnalyzed();
                        }
                        if (bar != null && status != null && !status.isEmpty()) {
                            bar.updateCaption(truncate(status, MAX_SUBTITLE_CHARS));
                        }
                    }
            );

            if (!AppState.isEpochCurrent(epoch)) {
                return errMap("Aborted (stale run epoch)");
            }
            if (deniedReason.length() > 0) {
                return errMap(deniedReason.toString());
            }
            if (summary != null && (summary.startsWith("Vision API error")
                    || summary.startsWith("Blocked:") || summary.startsWith("Failed")
                    || summary.startsWith("Stopped"))) {
                if (bar != null) bar.updateCaption(truncate(summary, MAX_SUBTITLE_CHARS));
                return errMap(summary);
            }
            Map<String, Object> res = okMap("visual_loop", summary == null || summary.isEmpty() ? "Task complete." : summary);
            res.put("goal", goal);
            return res;
        } finally {
            if (aura != null && state != LiveState.AWAITING_APPROVAL) {
                aura.setAuraActive(false, null);
            }
        }
    }

    private Map<String, Object> executeDesktopStepTool(long gen, Map<String, Object> args,
                                                       long epoch, boolean allowWorkflowMatch) {
        return executeDesktopTaskTool(gen, args, epoch, allowWorkflowMatch);
    }

    private Map<String, Object> executeBrowserActionTool(long gen, Map<String, Object> args,
                                                         String argsJson, long epoch) {
        String action = AppState.sv(args.get("action")).toLowerCase(Locale.ROOT);
        if (action.isEmpty()) return errMap("Missing required parameter: action");
        String target = AppState.sv(args.get("target"));
        int domId = AppState.iv(args.get("id"), 0);
        String text = args.get("text") == null ? "" : args.get("text").toString();
        boolean pressEnter = Boolean.TRUE.equals(args.get("press_enter"));
        int amount = AppState.iv(args.get("amount"), 500);

        String[] fg = activeProcAndTitle();
        String shieldErr = checkPrivacyShield(fg[0], fg[1]);
        if (shieldErr != null) return errMap(shieldErr);

        SafetyVerdict preVerdict = LiveSafetyScorer.evaluateToolCall(
                "browser_action", argsJson, fg[1], fg[1], guardPolicy);
        String preErr = enforceVerdict(gen, !target.isEmpty() ? target : action, preVerdict, epoch);
        if (preErr != null) return errMap(preErr);

        Brain brain = resolveBrain(hostWindow);
        boolean cdpReady = CdpBrowserKit.enabled && CdpBrowserKit.ensureConnected(brain);

        try {
            if ("snapshot".equals(action)) {
                if (!cdpReady) return errMap("Browser CDP session unavailable");
                CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                String domShield = checkPrivacyShield(fg[0], dom.title);
                if (domShield != null) return errMap(domShield);
                Map<String, Object> res = okMap("cdp", "Browser DOM snapshot captured");
                res.put("url", dom.url);
                res.put("title", dom.title);
                res.put("count", dom.count);
                res.put("elements", truncate(dom.compactMap, 2500));
                return res;
            }
            if ("extract".equals(action)) {
                if (!cdpReady) return errMap("Browser CDP session unavailable");
                CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                String domShield = checkPrivacyShield(fg[0], dom.title);
                if (domShield != null) return errMap(domShield);
                Map<String, Object> res = okMap("cdp", "Extracted page text");
                res.put("url", dom.url);
                res.put("title", dom.title);
                res.put("text", CdpBrowserKit.extractText(2500));
                return res;
            }
            if ("navigate".equals(action)) {
                if (target.isEmpty()) return errMap("Missing target URL for navigate");
                if (cdpReady) {
                    String title = CdpBrowserKit.navigate(target);
                    Map<String, Object> res = okMap("cdp", "Navigated to " + target);
                    res.put("title", title == null ? "" : title);
                    return res;
                }
                return openUrlSafe(brain, target, epoch);
            }
            if ("scroll".equals(action)) {
                int deltaY = args.containsKey("amount")
                        ? amount
                        : (target.toLowerCase(Locale.ROOT).contains("up") ? -500 : 500);
                if (cdpReady) {
                    CdpBrowserKit.scroll(deltaY);
                    return okMap("cdp", "Scrolled browser by " + deltaY + "px");
                }
                return errMap("Browser CDP session unavailable for scroll");
            }
            if ("click".equals(action)) {
                if (!cdpReady) {
                    return executeDesktopStepTool(gen, Collections.singletonMap("goal", "click " + target), epoch, false);
                }
                CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                String domShield = checkPrivacyShield(fg[0], dom.title);
                if (domShield != null) return errMap(domShield);
                int chosenId = domId > 0 ? domId : findBestCdpElementId(dom, target);
                if (chosenId <= 0) {
                    return executeDesktopStepTool(gen, Collections.singletonMap("goal", "click " + target), epoch, false);
                }
                String resolvedLbl = dom.labelsById.getOrDefault(chosenId, target);
                ClickCandidate cand = new ClickCandidate(chosenId, "CDP", resolvedLbl, "element", 0, 0, 0, 0, dom.title);
                SafetyVerdict clickVerdict = LiveSafetyScorer.evaluate(
                        cand, "cdp_click", "", dom.title, dom.title, -1, guardPolicy);
                String clickErr = enforceVerdict(gen, resolvedLbl, clickVerdict, epoch);
                if (clickErr != null) return errMap(clickErr);
                if (!AppState.isEpochCurrent(epoch)) return errMap("Action aborted (stale run epoch)");
                if (CdpBrowserKit.click(chosenId)) {
                    Map<String, Object> res = okMap("cdp", "Clicked \"" + AppState.shortStr(resolvedLbl) + "\"");
                    res.put("id", chosenId);
                    return res;
                }
                return errMap("CDP click failed for \"" + AppState.shortStr(resolvedLbl) + "\"");
            }
            if ("type".equals(action)) {
                if (text.isEmpty()) return errMap("Missing text for browser type action");
                if (!cdpReady) {
                    Map<String, Object> stepArgs = new LinkedHashMap<>();
                    stepArgs.put("goal", "type \"" + text + "\" in " + target);
                    return executeDesktopStepTool(gen, stepArgs, epoch, false);
                }
                CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                String domShield = checkPrivacyShield(fg[0], dom.title);
                if (domShield != null) return errMap(domShield);
                int chosenId = domId > 0 ? domId : findBestCdpElementId(dom, target);
                if (chosenId <= 0) {
                    Map<String, Object> stepArgs = new LinkedHashMap<>();
                    stepArgs.put("goal", "type \"" + text + "\" in " + target);
                    return executeDesktopStepTool(gen, stepArgs, epoch, false);
                }
                String resolvedLbl = dom.labelsById.getOrDefault(chosenId, target);
                ClickCandidate cand = new ClickCandidate(chosenId, "CDP", resolvedLbl, "input", 0, 0, 0, 0, dom.title);
                SafetyVerdict typeVerdict = LiveSafetyScorer.evaluate(
                        cand, "cdp_type", text, dom.title, dom.title, -1, guardPolicy);
                String typeErr = enforceVerdict(gen, resolvedLbl, typeVerdict, epoch);
                if (typeErr != null) return errMap(typeErr);
                if (!AppState.isEpochCurrent(epoch)) return errMap("Action aborted (stale run epoch)");
                if (CdpBrowserKit.type(chosenId, text, pressEnter)) {
                    return okMap("cdp", "Typed into \"" + AppState.shortStr(resolvedLbl) + "\"");
                }
                return errMap("CDP type failed for \"" + AppState.shortStr(resolvedLbl) + "\"");
            }
            return errMap("Unsupported browser_action: " + action);
        } catch (Throwable t) {
            return errMap(sanitizeText(t.getMessage()));
        }
    }

    private Map<String, Object> executeOpenAppOrUrlTool(long gen, Map<String, Object> args,
                                                        String argsJson, long epoch) {
        String target = AppState.sv(args.get("target"));
        if (target.isEmpty()) return errMap("Missing required parameter: target");

        String[] fg = activeProcAndTitle();
        SafetyVerdict verdict = LiveSafetyScorer.evaluateToolCall(
                "open_app_or_url", argsJson, fg[1], fg[1], guardPolicy);
        String gateErr = enforceVerdict(gen, target, verdict, epoch);
        if (gateErr != null) return errMap(gateErr);

        Brain brain = resolveBrain(hostWindow);
        if (looksLikeUrl(target)) {
            if (CdpBrowserKit.enabled && CdpBrowserKit.hasAttachedSession()) {
                try {
                    String title = CdpBrowserKit.navigate(target);
                    Map<String, Object> res = okMap("cdp", "Opened URL " + target);
                    res.put("title", title == null ? "" : title);
                    return res;
                } catch (Throwable ignored) {}
            }
            return openUrlSafe(brain, target, epoch);
        }

        if (brain != null) {
            try {
                String msg = brain.actOpenApp(target, target);
                if (msg != null && !msg.trim().isEmpty() && !looksLikeLaunchFailure(msg)) {
                    return okMap("system", msg);
                }
            } catch (Throwable t) {
                System.out.println("[proton] open_app brain fallback for \"" + target + "\": " + sanitizeText(t.getMessage()));
            }
        }
        if (AppState.isWin() && !SHELL_META_RX.matcher(target).find()) {
            Map<String, Object> aliasRes = tryWindowsAppLaunch(target);
            if (aliasRes != null) return aliasRes;
        }
        return errMap("Could not launch app: " + target);
    }

    private static boolean looksLikeLaunchFailure(String msg) {
        String low = msg.toLowerCase(Locale.ROOT);
        return low.contains("couldn't find") || low.contains("could not find")
                || low.contains("not found") || low.contains("failed")
                || low.contains("error") || low.contains("unable to")
                || low.contains("cannot open") || low.contains("can't open");
    }

    private static Map<String, Object> tryWindowsAppLaunch(String rawTarget) {
        String clean = rawTarget == null ? "" : rawTarget.trim();
        if (clean.isEmpty() || SHELL_META_RX.matcher(clean).find()) return null;
        String key = clean.toLowerCase(Locale.ROOT);

        // Explicit local executable fallback for Spotify (handles desktop + MS Store installs)
        if ("spotify".equals(key)) {
            String appData = System.getenv("APPDATA");
            if (appData != null && !appData.isEmpty()) {
                java.io.File spExe = new java.io.File(appData, "Spotify\\Spotify.exe");
                if (spExe.isFile()) {
                    try {
                        new ProcessBuilder(spExe.getAbsolutePath()).start();
                        return okMap("os", "Opened Spotify");
                    } catch (IOException ignored) {}
                }
            }
        }

        String alias = WIN_APP_URI_ALIASES.get(key);
        if (alias != null) {
            try {
                if (alias.endsWith(":") && Desktop.isDesktopSupported()
                        && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                    Desktop.getDesktop().browse(new URI(alias));
                    return okMap("uri", "Opened " + clean);
                }
            } catch (Throwable ignored) {}
            try {
                new ProcessBuilder("cmd", "/c", "start", "", alias).start();
                return okMap("os", "Launched " + clean);
            } catch (IOException ex) {
                System.out.println("[proton] alias launch failed (" + alias + "): " + sanitizeText(ex.getMessage()));
            }
        }

        try {
            new ProcessBuilder("cmd", "/c", "start", "", clean).start();
            return okMap("os", "Launched " + clean);
        } catch (IOException ex) {
            return errMap(sanitizeText(ex.getMessage()));
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> executeSavedWorkflowInternal(long gen, String workflowId,
                                                             String query, long epoch) {
        if (workflowVault == null) return errMap("WorkflowVault unavailable");
        SavedWorkflow wf = null;
        if (workflowId != null && !workflowId.trim().isEmpty()) {
            wf = workflowVault.getById(workflowId.trim());
        }
        if (wf == null && query != null && !query.trim().isEmpty()) {
            wf = workflowVault.findMatchingWorkflow(query.trim());
        }
        if (wf == null) return errMap("No matching saved workflow found");

        List<WorkflowStep> steps = wf.steps();
        if (steps == null || steps.isEmpty()) return errMap("Saved workflow has no steps: " + wf.name());

        int completed = 0;
        for (int i = 0; i < steps.size(); i++) {
            if (!isSessionActive(gen) || !AppState.isEpochCurrent(epoch)) {
                return errMap("Workflow aborted after " + completed + "/" + steps.size() + " steps");
            }
            WorkflowStep step = steps.get(i);
            String tool = step.tool() == null ? "" : step.tool().trim().toLowerCase(Locale.ROOT);
            Object parsedArgs = WorkflowVault.tryParseJson(step.argsJson());
            Map<String, Object> stepArgs = (parsedArgs instanceof Map)
                    ? (Map<String, Object>) parsedArgs : Collections.emptyMap();

            ProtonFloatingBar bar = this.floatingBar;
            if (bar != null) {
                bar.setSubtitle("Workflow \"" + wf.name() + "\" (" + (i + 1) + "/" + steps.size() + "): "
                        + truncate(step.summary(), 80));
            }
            Map<String, Object> stepRes = executeTool(gen, tool, stepArgs, step.argsJson(), epoch, false);
            if (!Boolean.TRUE.equals(stepRes.get("ok"))) {
                Map<String, Object> fail = errMap("Workflow \"" + wf.name() + "\" stopped at step "
                        + (i + 1) + ": " + AppState.sv(stepRes.get("error")));
                fail.put("workflow", wf.name());
                fail.put("completed_steps", completed);
                return fail;
            }
            completed++;
        }

        Map<String, Object> ok = okMap("workflow", "Completed workflow \"" + wf.name()
                + "\" (" + completed + " steps)");
        ok.put("workflow", wf.name());
        ok.put("completed_steps", completed);
        return ok;
    }

    /* ============================================================
     *  Pre-Click / Pre-Action Safety Gate
     * ============================================================ */

    private String enforceVerdict(long gen, String targetLabel, SafetyVerdict verdict, long epoch) {
        if (verdict == null) return null;
        if (!verdict.allowed() && !verdict.needsApproval()) {
            return "Blocked: " + (verdict.reason() == null || verdict.reason().isEmpty()
                    ? "High-risk action refused" : verdict.reason());
        }
        if (verdict.needsApproval()) {
            if (!isSessionActive(gen) || !AppState.isEpochCurrent(epoch)) {
                return "Action aborted (stale run epoch)";
            }
            boolean approved = requestBarApproval(gen, targetLabel, verdict, epoch);
            if (!approved) {
                return "Denied by user: " + (verdict.reason() == null ? targetLabel : verdict.reason());
            }
        }
        return null;
    }

    private boolean requestBarApproval(long gen, String targetLabel, SafetyVerdict verdict, long epoch) {
        final CompletableFuture<Boolean> fut = new CompletableFuture<>();
        synchronized (approvalLock) {
            CompletableFuture<Boolean> prev = this.pendingApprovalFuture;
            if (prev != null && !prev.isDone()) prev.complete(Boolean.FALSE);
            this.pendingApprovalFuture = fut;
        }

        stateBeforeApproval = (state == LiveState.AWAITING_APPROVAL) ? LiveState.LISTENING : state;
        setState(LiveState.AWAITING_APPROVAL);

        ScreenAuraOverlay aura = this.auraOverlay;
        if (aura != null) {
            aura.setWarningMode(true);
            aura.setAuraActive(true, null);
        }
        ProtonFloatingBar bar = this.floatingBar;
        if (bar != null) {
            bar.setLiveState(LiveState.AWAITING_APPROVAL, "Needs approval");
            bar.showApprovalBanner(targetLabel, verdict);
        }

        boolean approved = false;
        try {
            Boolean res = fut.get(APPROVAL_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            approved = Boolean.TRUE.equals(res) && isSessionActive(gen) && AppState.isEpochCurrent(epoch);
        } catch (Throwable ignored) {
            approved = false;
        } finally {
            synchronized (approvalLock) {
                if (this.pendingApprovalFuture == fut) {
                    this.pendingApprovalFuture = null;
                }
            }
            if (aura != null) aura.setWarningMode(false);
            if (bar != null) bar.clearApprovalBanner();
            if (state == LiveState.AWAITING_APPROVAL && isSessionActive(gen)) {
                LiveState restore = stateBeforeApproval != null ? stateBeforeApproval : LiveState.LISTENING;
                setState(restore);
                if (bar != null) bar.setLiveState(restore, statusLabelFor(restore));
            }
        }
        return approved;
    }

    private void resolvePendingApproval(boolean approved) {
        CompletableFuture<Boolean> fut;
        synchronized (approvalLock) {
            fut = this.pendingApprovalFuture;
            this.pendingApprovalFuture = null;
        }
        if (fut != null && !fut.isDone()) {
            fut.complete(approved);
        }
    }

    /* ============================================================
     *  Slot 3 — Swappable Thinking / Research Model (ResearchKit + Brain)
     * ============================================================ */

    private String runResearchInternal(long gen, String query, long epoch) {
        ProtonFloatingBar bar = this.floatingBar;
        if (bar != null) {
            bar.setResearchBusy(true);
            bar.setSubtitle("Researching: " + truncate(query, 80));
        }

        try {
            String rawNotes = ResearchKit.researchTopic(query, progress -> {
                if (isSessionActive(gen) && bar != null && progress != null && !progress.isEmpty()) {
                    bar.setSubtitle(truncate(progress, MAX_SUBTITLE_CHARS));
                }
            });

            if (!AppState.isEpochCurrent(epoch)) {
                return "Research stopped.";
            }

            String finalMarkdown = rawNotes;
            Brain brain = resolveBrain(hostWindow);
            if (brain != null && brain.hasAnyAi() && rawNotes != null && !rawNotes.trim().isEmpty()) {
                try {
                    String clipped = rawNotes.length() > MAX_RESEARCH_INPUT_CHARS
                            ? rawNotes.substring(0, MAX_RESEARCH_INPUT_CHARS) : rawNotes;
                    List<Map<String, Object>> msgs = new ArrayList<>(2);
                    Map<String, Object> sys = new LinkedHashMap<>();
                    sys.put("role", "system");
                    sys.put("content", "Synthesize the research notes into concise, accurate Markdown with key takeaways and source links. Do not fabricate facts or URLs.");
                    Map<String, Object> usr = new LinkedHashMap<>();
                    usr.put("role", "user");
                    usr.put("content", "Query: " + query + "\n\nNotes:\n" + clipped);
                    msgs.add(sys);
                    msgs.add(usr);
                    String synthesized = brain.completeDeep(AppState.toJson(msgs), 900, 0.2);
                    if (synthesized != null && !synthesized.trim().isEmpty()) {
                        finalMarkdown = synthesized.trim();
                    }
                } catch (Throwable ignored) {
                    // Fall back cleanly to raw ResearchKit markdown notes
                }
            }

            if (bar != null) {
                bar.setResearchResult(finalMarkdown == null ? "" : finalMarkdown);
            }
            return ResearchKit.toVoiceSummary(finalMarkdown);
        } catch (Throwable t) {
            String msg = sanitizeText(t.getMessage());
            if (bar != null) {
                bar.setResearchResult("Research failed: " + (msg.isEmpty() ? t.getClass().getSimpleName() : msg));
            }
            return "Sorry, research failed: " + msg;
        } finally {
            if (bar != null) {
                bar.setResearchBusy(false);
            }
        }
    }

    /* ============================================================
     *  Setup JSON & Tool Declarations
     * ============================================================ */

    static List<String> buildModelFallbackOrder(String configuredModel) {
        List<String> order = new ArrayList<>(4);
        String primary = normalizeModelName(configuredModel);
        if (!primary.isEmpty()) order.add(primary);
        for (String fallback : DEFAULT_MODEL_PRIORITY) {
            String norm = normalizeModelName(fallback);
            if (!norm.isEmpty() && !order.contains(norm)) {
                order.add(norm);
            }
        }
        return order;
    }

    /**
     * Builds the strict BidiGenerateContent initial setup payload.
     * Includes ONLY: model, generationConfig.responseModalities=["AUDIO"],
     * inputAudioTranscription, outputAudioTranscription, systemInstruction, and tools.
     */
    static String buildSetupJson(String model, String systemInstructionText,
                                 List<Map<String, Object>> geminiTools) {
        Map<String, Object> genCfg = new LinkedHashMap<>();
        genCfg.put("responseModalities", Collections.singletonList("AUDIO"));

        Map<String, Object> sysPart = new LinkedHashMap<>();
        sysPart.put("text", systemInstructionText == null ? "" : systemInstructionText);
        Map<String, Object> sysInstr = new LinkedHashMap<>();
        sysInstr.put("parts", Collections.singletonList(sysPart));

        Map<String, Object> setup = new LinkedHashMap<>();
        setup.put("model", normalizeModelName(model));
        setup.put("generationConfig", genCfg);
        setup.put("inputAudioTranscription", Collections.emptyMap());
        setup.put("outputAudioTranscription", Collections.emptyMap());
        setup.put("systemInstruction", sysInstr);
        if (geminiTools != null && !geminiTools.isEmpty()) {
            setup.put("tools", geminiTools);
        }

        Map<String, Object> envelope = new LinkedHashMap<>();
        envelope.put("setup", setup);
        return AppState.toJson(envelope);
    }

    private static List<Map<String, Object>> buildGeminiToolsList() {
        List<Map<String, Object>> decls = new ArrayList<>(7);

        decls.add(buildDecl(
                "desktop_task",
                "Run a multi-step autonomous visual desktop loop to accomplish a goal in any Windows, Chromium, or Electron app (Spotify, Discord, VS Code, etc.) by clicking, focusing inputs, typing, pressing Enter, hotkeys, and scrolling until complete.",
                props(
                        "goal", prop("STRING", "Full visual goal to perform (e.g. \"Search for 'blue' in Spotify and click play on the song\", \"Click the first video\").", null),
                        "max_steps", prop("INTEGER", "Optional maximum visual steps (default 8).", null)
                ),
                Collections.singletonList("goal")
        ));

        decls.add(buildDecl(
                "desktop_step",
                "Alias for desktop_task: run the multi-step visual controller to complete a desktop/app goal with focus-safe clicking and typing.",
                props(
                        "goal", prop("STRING", "Full visual goal to perform on screen (e.g. \"Search for 'blue' in Spotify and click play\").", null),
                        "action", prop("STRING", "Optional action hint.", null),
                        "text", prop("STRING", "Optional text hint.", null)
                ),
                Collections.singletonList("goal")
        ));

        decls.add(buildDecl(
                "browser_action",
                "Control the active browser via CDP DOM (navigate, click, type, scroll, extract, or snapshot).",
                props(
                        "action", prop("STRING", "Browser action to perform.",
                                Arrays.asList("navigate", "click", "type", "scroll", "extract", "snapshot")),
                        "target", prop("STRING", "URL for navigate, label for click/type, or direction for scroll.", null),
                        "id", prop("INTEGER", "Optional numeric DOM element id from a previous snapshot.", null),
                        "text", prop("STRING", "Text to type when action is 'type'.", null),
                        "press_enter", prop("BOOLEAN", "Whether to press Enter after typing.", null),
                        "amount", prop("INTEGER", "Scroll delta in pixels.", null)
                ),
                Collections.singletonList("action")
        ));

        decls.add(buildDecl(
                "open_app_or_url",
                "Open or focus a desktop application by name or open a web URL.",
                props("target", prop("STRING", "Application name or URL.", null)),
                Collections.singletonList("target")
        ));

        decls.add(buildDecl(
                "run_saved_workflow",
                "Replay a saved multi-step workflow from WorkflowVault by id or natural-language query.",
                props(
                        "workflow_id", prop("STRING", "Optional saved workflow ID.", null),
                        "query", prop("STRING", "Natural-language workflow name or trigger.", null)
                ),
                Collections.emptyList()
        ));

        decls.add(buildDecl(
                "deep_research",
                "Run deep web research on a topic, show markdown results in the drawer, and return a concise voice summary.",
                props("query", prop("STRING", "Topic or question to research.", null)),
                Collections.singletonList("query")
        ));

        decls.add(buildDecl(
                "stop_all",
                "Immediately stop all active actions, audio playback, and pending approvals.",
                props("reason", prop("STRING", "Optional short reason.", null)),
                Collections.emptyList()
        ));

        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("functionDeclarations", decls);
        return Collections.singletonList(wrapper);
    }

    private static String buildSystemInstruction() {
        String userName = "";
        try { userName = UserFacts.name(); } catch (Throwable ignored) {}
        StringBuilder sb = new StringBuilder();
        sb.append("You are PROTON Live, a fast, natural, real-time voice assistant on Windows.");
        if (userName != null && !userName.trim().isEmpty()) {
            sb.append(" The user's name is ").append(userName.trim()).append('.');
        }
        sb.append(" Keep spoken replies concise, conversational, and direct (1 to 3 sentences unless asked for detail).");
        sb.append(" Never read raw JSON, coordinate numbers, or internal tool syntax aloud.");
        sb.append(" Use open_app_or_url to launch apps or websites, then immediately call desktop_task with the full visual goal (for example: \"Search for 'blue' in Spotify and click play on the song\").");
        sb.append(" Never try to manually type into an app without using desktop_task so the visual clicker properly focuses the input first.");
        sb.append(" Use browser_action for attached browser CDP DOM tasks, run_saved_workflow for known routines, deep_research for multi-source research, and stop_all immediately when told to stop.");
        return sb.toString();
    }

    /* ============================================================
     *  Teardown & Internal Helpers
     * ============================================================ */

    private void stopMediaOnly() {
        sessionReady.set(false);
        LiveSocketClient sock = this.socketClient;
        this.socketClient = null;
        if (sock != null) {
            try { sock.close(); } catch (Throwable ignored) {}
        }
        AudioDuplexEngine audio = this.audioEngine;
        if (audio != null) {
            try { audio.stop(); } catch (Throwable ignored) {}
        }
        ScreenAuraOverlay aura = this.auraOverlay;
        if (aura != null) {
            try {
                aura.setWarningMode(false);
                aura.setAuraActive(false, null);
            } catch (Throwable ignored) {}
        }
    }

    private void stopInternal(boolean fromShutdown) {
        synchronized (lifecycleLock) {
            sessionGen.incrementAndGet();
            active.set(false);
            sessionReady.set(false);
            rxAudioLoggedForTurn.set(false);
            stepsSinceLastSave.set(0);
            resolvePendingApproval(false);
            clearTranscriptBuffers();

            LiveSocketClient sock = this.socketClient;
            this.socketClient = null;
            if (sock != null) {
                try { sock.close(); } catch (Throwable ignored) {}
            }

            Thread ct = this.connectThread;
            this.connectThread = null;
            if (ct != null && ct != Thread.currentThread()) {
                ct.interrupt();
            }

            AudioDuplexEngine audio = this.audioEngine;
            if (audio != null) {
                try { audio.stop(); } catch (Throwable ignored) {}
            }

            ScreenAuraOverlay aura = this.auraOverlay;
            if (aura != null) {
                try {
                    aura.setWarningMode(false);
                    aura.setAuraActive(false, null);
                } catch (Throwable ignored) {}
            }

            ProtonFloatingBar bar = this.floatingBar;
            if (bar != null) {
                try {
                    bar.clearApprovalBanner();
                    bar.setResearchBusy(false);
                    bar.hideBar();
                } catch (Throwable ignored) {}
            }

            if (fromShutdown) {
                toolExecutor.shutdownNow();
                auxExecutor.shutdownNow();
            }
        }
        setState(LiveState.IDLE);
    }

    private boolean isSessionActive(long gen) {
        return active.get() && sessionGen.get() == gen;
    }

    private void setState(LiveState next) {
        LiveState resolved = next == null ? LiveState.IDLE : next;
        this.state = resolved;
        boolean liveRunning = active.get() && resolved != LiveState.IDLE;
        if (!GraphicsEnvironment.isHeadless()) {
            SwingUtilities.invokeLater(() -> {
                ProtonTray.setLiveRunning(liveRunning);
                for (Runnable r : stateListeners) {
                    try { r.run(); } catch (Throwable ignored) {}
                }
            });
        } else {
            for (Runnable r : stateListeners) {
                try { r.run(); } catch (Throwable ignored) {}
            }
        }
    }

    private static GuardPolicy loadGuardPolicy() {
        return "YOLO".equalsIgnoreCase(AppState.defaultGuardPolicy)
                ? GuardPolicy.YOLO : GuardPolicy.SAFE;
    }

    private Brain resolveBrain(Window owner) {
        if (owner instanceof ProtonFrame) {
            Brain b = ((ProtonFrame) owner).brain;
            if (b != null) return b;
        }
        if (UiWidgets.activeBrainRef != null) return UiWidgets.activeBrainRef;
        Object def = LiveToolBridge.getDefaultBrain();
        if (def instanceof Brain) return (Brain) def;
        return this.brainRef;
    }

    private static String resolveGoogleKey(Brain brain) {
        String k = AppState.cleanKey(AppState.googleKey);
        if (!k.isEmpty()) return k;
        if (brain != null && brain.googleKey != null) {
            k = AppState.cleanKey(brain.googleKey);
        }
        return k;
    }

    private List<SavedWorkflow> safeListWorkflows() {
        try {
            return workflowVault != null ? workflowVault.listAll() : Collections.emptyList();
        } catch (Throwable ignored) {
            return Collections.emptyList();
        }
    }

    private Map<String, Object> openUrlSafe(Brain brain, String url, long epoch) {
        if (!AppState.isEpochCurrent(epoch)) return errMap("Action aborted (stale run epoch)");
        String u = url.trim();
        if (!u.startsWith("http://") && !u.startsWith("https://") && !u.startsWith("file:")) {
            u = "https://" + u;
        }
        if (brain != null) {
            try {
                String msg = brain.actOpenUrl(u);
                return okMap("system", msg == null || msg.isEmpty() ? ("Opened " + u) : msg);
            } catch (Throwable t) {
                return errMap(sanitizeText(t.getMessage()));
            }
        }
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
                Desktop.getDesktop().browse(new URI(u));
                return okMap("desktop", "Opened " + u);
            }
        } catch (Throwable t) {
            return errMap(sanitizeText(t.getMessage()));
        }
        if (AppState.isWin() && !SHELL_META_RX.matcher(u).find()) {
            try {
                new ProcessBuilder("cmd", "/c", "start", "", u).start();
                return okMap("os", "Opened " + u);
            } catch (IOException ex) {
                return errMap(sanitizeText(ex.getMessage()));
            }
        }
        return errMap("Cannot open URL on this platform without Brain");
    }

    private void clearTranscriptBuffers() {
        synchronized (transcriptLock) {
            inputTranscriptBuf.setLength(0);
            outputTranscriptBuf.setLength(0);
        }
    }

    private String appendTranscript(String otherRole, StringBuilder otherBuf,
                                    StringBuilder activeBuf, String chunk) {
        String flushedOther = "";
        String sub;
        synchronized (transcriptLock) {
            if (otherBuf.length() > 0) {
                flushedOther = otherBuf.toString().replace('\r', ' ').replace('\n', ' ').trim();
                otherBuf.setLength(0);
            }
            activeBuf.append(chunk);
            if (activeBuf.length() > MAX_HISTORY_TEXT_CHARS) {
                activeBuf.delete(0, activeBuf.length() - MAX_HISTORY_TEXT_CHARS);
            }
            String full = activeBuf.toString().replace('\r', ' ').replace('\n', ' ').trim();
            sub = full.length() > MAX_SUBTITLE_CHARS
                    ? ("\u2026" + full.substring(full.length() - MAX_SUBTITLE_CHARS + 1).trim())
                    : full;
        }
        if (!flushedOther.isEmpty() && floatingBar != null) {
            floatingBar.appendHistory(otherRole, truncate(flushedOther, MAX_HISTORY_TEXT_CHARS));
        }
        return sub;
    }

    private void flushTranscriptToHistory(String role, StringBuilder buf) {
        String text;
        synchronized (transcriptLock) {
            if (buf.length() == 0) return;
            text = buf.toString().replace('\r', ' ').replace('\n', ' ').trim();
            buf.setLength(0);
        }
        if (!text.isEmpty() && floatingBar != null) {
            floatingBar.appendHistory(role, truncate(text, MAX_HISTORY_TEXT_CHARS));
        }
    }

    private static String[] activeProcAndTitle() {
        try {
            GlobalHotkeyHook.WindowContext wc = GlobalHotkeyHook.getActiveWindowContext();
            if (wc != null && (!wc.processName.isEmpty() || !wc.windowTitle.isEmpty())) {
                return new String[]{wc.processName, wc.windowTitle};
            }
        } catch (Throwable ignored) {}
        try {
            UiaBridge.UiaSnapshot snap = UiaBridge.latest();
            if (snap != null) {
                return new String[]{snap.proc == null ? "" : snap.proc, snap.title == null ? "" : snap.title};
            }
        } catch (Throwable ignored) {}
        return new String[]{"", ""};
    }

    private static String checkPrivacyShield(String proc, String title) {
        if (PrivacyShield.isExcludedWindow(proc, title)) {
            return "Blocked by Privacy Shield: protected window";
        }
        return null;
    }

    private static int findBestCdpElementId(CdpBrowserKit.DomSnapshot dom, String target) {
        if (dom == null || dom.labelsById == null || dom.labelsById.isEmpty() || target == null) return 0;
        String q = target.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return 0;
        String stripped = q.replace("[", "").replace("]", "");
        try {
            int numeric = Integer.parseInt(stripped);
            if (dom.labelsById.containsKey(numeric)) return numeric;
        } catch (NumberFormatException ignored) {}

        int containsId = 0;
        int bestLen = Integer.MAX_VALUE;
        for (Map.Entry<Integer, String> e : dom.labelsById.entrySet()) {
            String lbl = e.getValue() == null ? "" : e.getValue().trim().toLowerCase(Locale.ROOT);
            if (lbl.isEmpty()) continue;
            if (lbl.equals(q)) return e.getKey();
            if (lbl.contains(q) && lbl.length() < bestLen) {
                containsId = e.getKey();
                bestLen = lbl.length();
            } else if (containsId == 0 && q.contains(lbl) && lbl.length() >= 3) {
                containsId = e.getKey();
            }
        }
        return containsId;
    }

    private static String buildDecisionTargetLabel(StepDecision d) {
        if (d.selectedCandidate != null && d.selectedCandidate.label() != null
                && !d.selectedCandidate.label().isEmpty()) {
            return d.selectedCandidate.label();
        }
        if (!d.directOpArg.isEmpty()) return d.directOpArg;
        if (!d.text.isEmpty()) return d.text;
        return d.action.isEmpty() ? "action" : d.action;
    }

    private static boolean isRecordableTool(String fnName) {
        return "desktop_task".equals(fnName)
                || "desktop_step".equals(fnName)
                || "browser_action".equals(fnName)
                || "open_app_or_url".equals(fnName);
    }

    private static String suggestWorkflowName(String fnName, Map<String, Object> args) {
        String target = AppState.sv(args.get("goal"));
        if (target.isEmpty()) target = AppState.sv(args.get("target"));
        if (target.isEmpty()) target = fnName;
        return truncate(target, 32);
    }

    private static String formatWorkingLabel(Map<String, Object> fc) {
        String name = AppState.sv(fc.get("name"));
        if ("deep_research".equals(name)) return "Researching\u2026";
        if ("run_saved_workflow".equals(name)) return "Running workflow\u2026";
        if ("browser_action".equals(name)) return "Browser action\u2026";
        if ("open_app_or_url".equals(name)) return "Opening\u2026";
        if ("stop_all".equals(name)) return "Stopping\u2026";
        return "Acting\u2026";
    }

    private static String statusLabelFor(LiveState st) {
        if (st == LiveState.SPEAKING) return "Speaking";
        if (st == LiveState.THINKING) return "Thinking";
        if (st == LiveState.ACTING) return "Acting";
        if (st == LiveState.AWAITING_APPROVAL) return "Needs approval";
        if (st == LiveState.CONNECTING) return "Connecting\u2026";
        if (st == LiveState.ERROR) return "Error";
        return "Listening";
    }

    private static boolean looksLikeUrl(String target) {
        String t = target == null ? "" : target.trim().toLowerCase(Locale.ROOT);
        return t.startsWith("http://") || t.startsWith("https://") || t.startsWith("www.")
                || (t.contains(".") && !t.contains(" ") && t.length() >= 4);
    }

    private static String normalizeModelName(String raw) {
        if (raw == null) return "";
        String t = raw.trim();
        if (t.isEmpty()) return "";
        return t.startsWith("models/") ? t : ("models/" + t);
    }

    private static String shortModelName(String model) {
        if (model == null) return "";
        return model.startsWith("models/") ? model.substring("models/".length()) : model;
    }

    private static String stripWhitespace(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isWhitespace(c)) sb.append(c);
        }
        return sb.toString();
    }

    private static String sanitizeText(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String s = KEY_REDACT_RX.matcher(raw).replaceAll("$1***");
        s = GOOGLE_KEY_RX.matcher(s).replaceAll("[REDACTED_KEY]");
        s = SK_KEY_RX.matcher(s).replaceAll("[REDACTED_KEY]");
        s = BEARER_RX.matcher(s).replaceAll("$1[REDACTED]");
        return s;
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String t = s.trim();
        if (t.length() <= max) return t;
        return t.substring(0, Math.max(0, max - 1)) + "\u2026";
    }

    private static String stringVal(Object o) {
        return o == null ? "" : o.toString();
    }

    private static Map<String, Object> okMap(String route, String summary) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", Boolean.TRUE);
        m.put("route", route);
        m.put("summary", summary);
        return m;
    }

    private static Map<String, Object> errMap(String error) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", Boolean.FALSE);
        m.put("error", error == null || error.trim().isEmpty() ? "Unknown error" : sanitizeText(error.trim()));
        return m;
    }

    private static Map<String, Object> buildDecl(String name, String desc,
                                                 Map<String, Object> properties,
                                                 List<String> required) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "OBJECT");
        params.put("properties", properties);
        if (required != null && !required.isEmpty()) {
            params.put("required", required);
        }
        Map<String, Object> decl = new LinkedHashMap<>();
        decl.put("name", name);
        decl.put("description", desc);
        decl.put("parameters", params);
        return decl;
    }

    private static Map<String, Object> props(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i].toString(), kv[i + 1]);
        }
        return m;
    }

    private static Map<String, Object> prop(String type, String desc, List<String> enumVals) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("description", desc);
        if (enumVals != null && !enumVals.isEmpty()) {
            m.put("enum", enumVals);
        }
        return m;
    }

    private static ThreadFactory daemonFactory(String namePrefix) {
        AtomicInteger seq = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, namePrefix + "-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
    }
}
