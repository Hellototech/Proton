package proton.live;

import java.awt.Window;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.sound.sampled.AudioFormat;
import javax.sound.sampled.AudioSystem;
import javax.sound.sampled.DataLine;
import javax.sound.sampled.SourceDataLine;
import javax.sound.sampled.TargetDataLine;
import proton.ai.*;
import proton.automation.CdpBrowserKit;
import proton.automation.UiaOcrBridge.UiaBridge;
import proton.core.AppState;
import proton.core.AppState.ExecutionMode;
import proton.core.MiniWebSocket;
import proton.core.SafetyGate;
import proton.ui.ProtonFrame;
import proton.ui.ProtonLivePill;
import proton.ui.UiWidgets;

public final class ProtonLiveEngine {
    public enum TransportState { DISCONNECTED, CONNECTING, WS_LIVE, LOCAL_REST }

    public static final String LIVE_WS_BASE =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=";
    public static final int MIC_SAMPLE_RATE = 16000;
    public static final int OUT_SAMPLE_RATE = 24000;
    public static final int MIC_CHUNK_BYTES = 3200; // 100ms @ 16kHz 16-bit mono PCM

    private static volatile ProtonLiveEngine activeInstance;
    private static final Object LIFECYCLE_LOCK = new Object();

    private final Object brain;
    private final Object s;
    private volatile boolean running = false;
    private volatile boolean micMuted = false;
    private volatile TransportState transportState = TransportState.DISCONNECTED;
    private volatile String activeModelLabel = "Gemini 4 Live";
    private volatile String activeModelId = AppState.liveVoiceModel;
    private volatile float waveformLevel = 0f;
    private volatile long lastPlaybackMs = 0L;
    private volatile String activeMissionGoal = "";
    private volatile String latestSteerNote = "";

    private volatile MiniWebSocket ws;
    private volatile CompletableFuture<Boolean> setupFuture;
    private volatile TargetDataLine micLine;
    private volatile SourceDataLine outLine;
    private volatile Thread micThread;
    private volatile Thread screenThread;
    private final Object outLock = new Object();
    private final List<String[]> guideHistory = Collections.synchronizedList(new ArrayList<>());
    private final Set<Thread> activeToolThreads = Collections.synchronizedSet(new HashSet<>());
    private final StringBuilder outTranscriptBuf = new StringBuilder();
    private final StringBuilder inTranscriptBuf = new StringBuilder();

    private volatile Consumer<String> onSubtitle;
    private volatile Runnable onHudChanged;

    private ProtonLiveEngine(Object brain, Object s) {
        this.brain = brain;
        this.s = s;
    }

    public static ProtonLiveEngine getActive() { return activeInstance; }
    public static boolean isRunning() {
        ProtonLiveEngine e = activeInstance;
        return e != null && e.running;
    }

    public static void toggle(Window frame) {
        synchronized (LIFECYCLE_LOCK) {
            if (isRunning()) {
                stopActive();
                ProtonLivePill.hideActive();
            } else {
                startWithFrame(frame);
            }
        }
    }

    public static void startWithFrame(Window frame) {
        if (frame == null) return;
        synchronized (LIFECYCLE_LOCK) {
            if (isRunning()) {
                ProtonLivePill.showForEngine((ProtonFrame) frame, activeInstance);
                return;
            }
            ProtonFrame pf = (ProtonFrame) frame;
            UiWidgets.bindRuntime(pf.s, pf.brain);
            ProtonLiveEngine eng = new ProtonLiveEngine(pf.brain, pf.s);
            activeInstance = eng;
            ProtonLivePill.showForEngine(pf, eng);
            eng.start();
        }
    }

    public static void stopActive() {
        synchronized (LIFECYCLE_LOCK) {
            ProtonLiveEngine eng = activeInstance;
            activeInstance = null;
            if (eng != null) eng.stop();
        }
    }

    public static void toggleMicMute() {
        ProtonLiveEngine e = activeInstance;
        if (e != null) e.setMicMuted(!e.micMuted);
    }

    public static void flushPlayback() {
        ProtonLiveEngine e = activeInstance;
        if (e != null) e.flushOutLine();
    }

    public static void cancelActiveWorkers() {
        ProtonLiveEngine e = activeInstance;
        if (e == null) return;
        synchronized (e.activeToolThreads) {
            for (Thread t : e.activeToolThreads) {
                try { t.interrupt(); } catch (Throwable ignored) {}
            }
            e.activeToolThreads.clear();
        }
    }

    public void setCallbacks(Consumer<String> onSubtitle, Runnable onHudChanged) {
        this.onSubtitle = onSubtitle;
        this.onHudChanged = onHudChanged;
    }

    public boolean isMicMuted() { return micMuted; }
    public void setMicMuted(boolean m) {
        micMuted = m;
        if (onHudChanged != null) onHudChanged.run();
    }

    public TransportState getTransportState() { return transportState; }
    public String getActiveModelBadge() { return activeModelLabel; }
    public float getWaveformLevel() { return waveformLevel; }

    private void pushSubtitle(String text) {
        if (text == null || text.trim().isEmpty()) return;
        if (onSubtitle != null) {
            try { onSubtitle.accept(text.trim()); } catch (Throwable ignored) {}
        }
    }

    private void notifyHud() {
        if (onHudChanged != null) {
            try { onHudChanged.run(); } catch (Throwable ignored) {}
        }
    }

    private void recordGuideTurn(String role, String text) {
        if (text == null || text.trim().isEmpty()) return;
        synchronized (guideHistory) {
            guideHistory.add(new String[]{role, text.trim()});
            while (guideHistory.size() > 6) guideHistory.remove(0);
        }
    }

    public String formatGuideHistory() {
        synchronized (guideHistory) {
            if (guideHistory.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (String[] t : guideHistory) {
                sb.append(t[0]).append(": ").append(t[1]).append('\n');
            }
            return sb.toString();
        }
    }

    public void start() {
        running = true;
        transportState = TransportState.CONNECTING;
        ScreenStreamKit.resetDiffBaseline();
        pushSubtitle("Connecting PROTON Live...");
        notifyHud();

        Thread starter = new Thread(() -> {
            openAudioLines();
            startMicLoop();
            startScreenLoop();

            Brain b = brain instanceof Brain ? (Brain) brain : null;
            if (b == null || !b.hasGoogle() || LocalAiKit.isLocalOnly()) {
                enterLocalRestFallback("Local Voice Steering ready");
                return;
            }
            String primary = AppState.liveVoiceModel;
            if (!connectLiveWs(primary)) {
                String backup = "models/gemini-3.8-live";
                if (!backup.equals(primary) && running && connectLiveWs(backup)) {
                    return;
                }
                if (running) {
                    enterLocalRestFallback("Fallback: Local/REST Live active");
                }
            }
        }, "proton-live-boot");
        starter.setDaemon(true);
        starter.start();
    }

    public void stop() {
        running = false;
        transportState = TransportState.DISCONNECTED;
        MiniWebSocket curWs = ws;
        ws = null;
        if (curWs != null) {
            try { curWs.close(); } catch (Throwable ignored) {}
        }
        TargetDataLine ml = micLine;
        micLine = null;
        if (ml != null) {
            try { ml.stop(); } catch (Throwable ignored) {}
            try { ml.close(); } catch (Throwable ignored) {}
        }
        flushOutLine();
        SourceDataLine ol = outLine;
        outLine = null;
        if (ol != null) {
            try { ol.stop(); } catch (Throwable ignored) {}
            try { ol.close(); } catch (Throwable ignored) {}
        }
        cancelActiveWorkers();
        waveformLevel = 0f;
        notifyHud();
    }

    private void enterLocalRestFallback(String msg) {
        if (!running) return;
        transportState = TransportState.LOCAL_REST;
        activeModelLabel = LocalAiKit.isLocalOnly() ? "Local" : "REST Steer";
        System.out.println("[proton] live fallback -> " + activeModelLabel + " (HUD stays open)");
        pushSubtitle(msg);
        notifyHud();
    }

    private boolean connectLiveWs(String modelName) {
        if (!running) return false;
        String normModel = modelName.startsWith("models/") ? modelName : ("models/" + modelName);
        activeModelId = normModel;
        activeModelLabel = normModel.contains("4-live") ? "Gemini 4 Live" : "Gemini 3.8 Live";
        notifyHud();

        String gKey = brain instanceof Brain ? ((Brain) brain).googleKey : "";
        String wsUrl = LIVE_WS_BASE + AppState.enc(gKey);
        CompletableFuture<Boolean> sf = new CompletableFuture<>();
        setupFuture = sf;
        try {
            MiniWebSocket sock = new MiniWebSocket(wsUrl, 8000, this::handleServerJson, (code, reason) -> {
                if (!sf.isDone()) sf.complete(Boolean.FALSE);
                if (running && ws == null) return;
                if (running && transportState == TransportState.WS_LIVE) {
                    System.out.println("[proton] live ws closed (" + code + "): " + reason);
                    if (normModel.contains("4-live")) {
                        Thread fb = new Thread(() -> {
                            if (running && !connectLiveWs("models/gemini-3.8-live")) {
                                enterLocalRestFallback("Local/REST Live active");
                            }
                        }, "proton-live-fallback");
                        fb.setDaemon(true);
                        fb.start();
                    } else {
                        enterLocalRestFallback("Local/REST Live active");
                    }
                }
            });
            ws = sock;
            System.out.println("[proton] live ws connected -> " + normModel);
            sock.sendText(buildSetupPayload(normModel));

            boolean ok = Boolean.TRUE.equals(sf.get(8500L, TimeUnit.MILLISECONDS));
            if (ok && running) {
                transportState = TransportState.WS_LIVE;
                System.out.println("[proton] live setupComplete");
                pushSubtitle("Listening \u00B7 " + activeModelLabel);
                notifyHud();
                // Push initial screen frame immediately if enabled
                Thread initFrame = new Thread(() -> {
                    ScreenStreamKit.FrameSample samp = ScreenStreamKit.captureIfChanged(true);
                    if (samp.emitted) sendVideoFrame(samp.jpegBytes);
                    else if (samp.blocked) pushSubtitle(samp.statusText);
                }, "proton-live-initframe");
                initFrame.setDaemon(true);
                initFrame.start();
                return true;
            }
            try { sock.close(); } catch (Throwable ignored) {}
            ws = null;
            return false;
        } catch (Throwable t) {
            System.out.println("[proton] live ws connect error (" + normModel + "): " + t.getMessage());
            ws = null;
            return false;
        }
    }

    private String buildSetupPayload(String modelName) {
        String sysInst = "You are PROTON Live, a concise real-time Windows desktop coworker. "
                + "Reply in 1 short sentence unless more detail is asked. "
                + "Act immediately using tools while the user speaks. "
                + "Prefer find_control (UIA/CDP Accessibility) before coordinate actions, obey ExecutionMode ("
                + AppState.executionMode.label + ") and SafetyGate, and respect user interruptions.";

        Map<String, Object> setup = new LinkedHashMap<>();
        setup.put("model", modelName);

        Map<String, Object> genCfg = new LinkedHashMap<>();
        genCfg.put("responseModalities", Collections.singletonList("AUDIO"));
        Map<String, Object> voiceCfg = new LinkedHashMap<>();
        Map<String, Object> prebuilt = new LinkedHashMap<>();
        prebuilt.put("voiceName", AppState.DEFAULT_GEMINI_VOICE);
        voiceCfg.put("prebuiltVoiceConfig", prebuilt);
        genCfg.put("speechConfig", voiceCfg);
        setup.put("generationConfig", genCfg);

        setup.put("inputAudioTranscription", Collections.emptyMap());
        setup.put("outputAudioTranscription", Collections.emptyMap());

        Map<String, Object> sysMap = new LinkedHashMap<>();
        sysMap.put("parts", Collections.singletonList(Collections.singletonMap("text", sysInst)));
        setup.put("systemInstruction", sysMap);

        setup.put("tools", Collections.singletonList(Collections.singletonMap("functionDeclarations", buildToolDeclarations())));
        return AppState.toJson(Collections.singletonMap("setup", setup));
    }

    private static List<Map<String, Object>> buildToolDeclarations() {
        List<Map<String, Object>> decls = new ArrayList<>();
        decls.add(fnDecl("find_control", "Find a UI control via UIA/CDP Accessibility first, Vision fallback only if missing.",
                mapOf("label", prop("STRING", "Visible label or name of control"), "hint", prop("STRING", "Optional app/context hint")),
                Collections.singletonList("label")));
        decls.add(fnDecl("execute_action", "Execute a desktop action routed through ExecutionMode and SafetyGate.",
                mapOf("action", prop("STRING", "click_id|click|double_click|right_click|type|press|scroll|wait"),
                      "id", prop("STRING", "UIA tag/id if known"),
                      "target", prop("STRING", "Target label"),
                      "text", prop("STRING", "Text to type"),
                      "keys", prop("STRING", "Key or combo like CTRL+L"),
                      "x", prop("NUMBER", "Normalized X 0-999"),
                      "y", prop("NUMBER", "Normalized Y 0-999"),
                      "amount", prop("INTEGER", "Scroll amount"),
                      "ms", prop("INTEGER", "Wait ms")),
                Collections.singletonList("action")));
        decls.add(fnDecl("cdp_browser_action", "Control Brave/Chrome DOM directly via CDP.",
                mapOf("action", prop("STRING", "navigate|click|type|scroll|snapshot|extract"),
                      "id", prop("INTEGER", "DOM element id"),
                      "url", prop("STRING", "URL for navigate"),
                      "text", prop("STRING", "Text for type"),
                      "press_enter", prop("BOOLEAN", "Submit Enter after typing"),
                      "amount", prop("INTEGER", "Scroll deltaY")),
                Collections.singletonList("action")));
        decls.add(fnDecl("start_mission", "Start an autonomous multi-step desktop mission.",
                mapOf("goal", prop("STRING", "Goal description")), Collections.singletonList("goal")));
        decls.add(fnDecl("steer_mission", "Steer the currently active mission or autopilot mid-flight.",
                mapOf("instruction", prop("STRING", "Steering instruction")), Collections.singletonList("instruction")));
        decls.add(fnDecl("stop_mission", "Immediately abort active automation and purge pending actions.",
                mapOf("reason", prop("STRING", "Reason for stopping")), Collections.emptyList()));
        decls.add(fnDecl("capture_screenshot", "Capture screen/window with PrivacyShield redaction and copy to clipboard.",
                mapOf("active_window_only", prop("BOOLEAN", "True to capture active window only")), Collections.emptyList()));
        decls.add(fnDecl("record_clip", "Record a looping animated GIF clip (1-8s) and copy file to clipboard.",
                mapOf("seconds", prop("INTEGER", "Clip duration in seconds (default 3)"),
                      "active_window_only", prop("BOOLEAN", "True to record active window only")), Collections.emptyList()));
        decls.add(fnDecl("bind_snap_trigger", "Bind finger-snap trigger to an instant action.",
                mapOf("action", prop("STRING", "HIT_SEND|PAUSE_RESUME|SCREENSHOT|MUTE_TOGGLE|CUSTOM_HOTKEY|NONE"),
                      "hotkey", prop("STRING", "Optional hotkey if CUSTOM_HOTKEY")),
                Collections.singletonList("action")));
        return decls;
    }

    private static Map<String, Object> prop(String type, String desc) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", type);
        m.put("description", desc);
        return m;
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }

    private static Map<String, Object> fnDecl(String name, String desc, Map<String, Object> props, List<String> req) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "OBJECT");
        params.put("properties", props);
        if (req != null && !req.isEmpty()) params.put("required", req);
        Map<String, Object> fn = new LinkedHashMap<>();
        fn.put("name", name);
        fn.put("description", desc);
        fn.put("parameters", params);
        return fn;
    }

    private void openAudioLines() {
        try {
            AudioFormat outFmt = new AudioFormat(OUT_SAMPLE_RATE, 16, 1, true, false);
            DataLine.Info outInfo = new DataLine.Info(SourceDataLine.class, outFmt);
            if (AudioSystem.isLineSupported(outInfo)) {
                SourceDataLine ol = (SourceDataLine) AudioSystem.getLine(outInfo);
                ol.open(outFmt, 24000);
                ol.start();
                outLine = ol;
            }
        } catch (Throwable ignored) {}
    }

    private void flushOutLine() {
        SourceDataLine ol = outLine;
        if (ol != null) {
            synchronized (outLock) {
                try { ol.flush(); } catch (Throwable ignored) {}
            }
        }
        lastPlaybackMs = 0L;
    }

    private boolean isModelSpeaking() {
        return (System.currentTimeMillis() - lastPlaybackMs) < 380L;
    }

    private void startMicLoop() {
        Thread mt = new Thread(() -> {
            AudioFormat micFmt = new AudioFormat(MIC_SAMPLE_RATE, 16, 1, true, false);
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, micFmt);
            if (!AudioSystem.isLineSupported(info)) return;
            try {
                TargetDataLine ml = (TargetDataLine) AudioSystem.getLine(info);
                ml.open(micFmt, 6400);
                ml.start();
                micLine = ml;
                byte[] buf = new byte[MIC_CHUNK_BYTES];
                int loudBargeStreak = 0;

                while (running && micLine == ml) {
                    int n = ml.read(buf, 0, buf.length);
                    if (n <= 0) continue;
                    // Share exact same PCM buffer with SnapTriggerKit (zero mic conflict)
                    SnapTriggerKit.feedPcm16k(buf, n);

                    int samples = n / 2;
                    double sumSq = 0.0;
                    for (int i = 0; i < samples; i++) {
                        int idx = i * 2;
                        short v = (short) ((buf[idx + 1] << 8) | (buf[idx] & 0xFF));
                        double f = v / 32768.0;
                        sumSq += f * f;
                    }
                    double rms = Math.sqrt(sumSq / Math.max(1, samples));
                    if (!isModelSpeaking()) {
                        waveformLevel = (float) Math.min(1.0, Math.max(0.0, (rms - 0.004) * 14.0));
                    }

                    boolean speakingNow = isModelSpeaking();
                    if (speakingNow && !micMuted) {
                        if (rms >= 0.075) {
                            loudBargeStreak++;
                            if (loudBargeStreak >= 2) {
                                flushOutLine();
                                loudBargeStreak = 0;
                            }
                        } else {
                            loudBargeStreak = 0;
                            if (rms < 0.045) continue; // Self-echo RMS gate while model is speaking
                        }
                    } else {
                        loudBargeStreak = 0;
                    }

                    if (!micMuted && transportState == TransportState.WS_LIVE) {
                        MiniWebSocket sock = ws;
                        CompletableFuture<Boolean> sf = setupFuture;
                        if (sock != null && sock.isOpen() && sf != null && sf.isDone()) {
                            byte[] sendBytes = (n == buf.length) ? buf : Arrays.copyOf(buf, n);
                            String b64 = Base64.getEncoder().encodeToString(sendBytes);
                            String msg = "{\"realtimeInput\":{\"audio\":{\"data\":" + AppState.quoteJson(b64)
                                    + ",\"mimeType\":\"audio/pcm;rate=16000\"}}}";
                            try { sock.sendText(msg); } catch (Throwable ignored) {}
                        }
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                TargetDataLine ml = micLine;
                if (ml != null) {
                    try { ml.stop(); } catch (Throwable ignored) {}
                    try { ml.close(); } catch (Throwable ignored) {}
                }
            }
        }, "proton-live-mic");
        micThread = mt;
        mt.setDaemon(true);
        mt.start();
    }

    private void startScreenLoop() {
        Thread st = new Thread(() -> {
            while (running) {
                try {
                    Thread.sleep(1000L);
                    if (!running) break;
                    if (ScreenStreamKit.mode == ScreenStreamKit.StreamMode.OFF) continue;
                    ScreenStreamKit.FrameSample samp = ScreenStreamKit.captureIfChanged(false);
                    if (samp.blocked) {
                        pushSubtitle(samp.statusText);
                    } else if (samp.emitted && transportState == TransportState.WS_LIVE) {
                        sendVideoFrame(samp.jpegBytes);
                    }
                } catch (InterruptedException ie) {
                    break;
                } catch (Throwable ignored) {}
            }
        }, "proton-live-screen");
        screenThread = st;
        st.setDaemon(true);
        st.start();
    }

    private void sendVideoFrame(byte[] jpegBytes) {
        if (jpegBytes == null || jpegBytes.length == 0) return;
        MiniWebSocket sock = ws;
        CompletableFuture<Boolean> sf = setupFuture;
        if (sock == null || !sock.isOpen() || sf == null || !sf.isDone()) return;
        String b64 = Base64.getEncoder().encodeToString(jpegBytes);
        String msg = "{\"realtimeInput\":{\"video\":{\"data\":" + AppState.quoteJson(b64)
                + ",\"mimeType\":\"image/jpeg\"}}}";
        try { sock.sendText(msg); } catch (Throwable ignored) {}
    }

    public void steerText(String text) {
        if (text == null || text.trim().isEmpty()) return;
        String clean = text.trim();
        latestSteerNote = clean;
        recordGuideTurn("User", clean);
        pushSubtitle("You: " + clean);

        if (transportState == TransportState.WS_LIVE) {
            MiniWebSocket sock = ws;
            if (sock != null && sock.isOpen()) {
                try {
                    sock.sendText("{\"realtimeInput\":{\"text\":" + AppState.quoteJson(clean) + "}}");
                    return;
                } catch (Throwable ignored) {}
            }
        }
        // Persistent Local / REST Voice Steering Mode
        Thread t = new Thread(() -> runLocalRestTurn(clean), "proton-live-rest-steer");
        activeToolThreads.add(t);
        t.setDaemon(true);
        t.start();
    }

    private void runLocalRestTurn(String userText) {
        Brain b = brain instanceof Brain ? (Brain) brain : null;
        try {
            String lo = userText.toLowerCase(Locale.ROOT);
            if (lo.contains("snap") && (lo.contains("bind") || lo.contains("when i snap"))) {
                String res = SnapTriggerKit.bindFromPhrase(userText);
                pushSubtitle(res);
                return;
            }
            if (lo.matches(".*\\b(click|open|type|press|scroll|go to|navigate|find|close|send|search)\\b.*")) {
                String out = b != null ? LineCommandParser.runStreamingGoal(b, userText, formatGuideHistory(), this::pushSubtitle) : "";
                recordGuideTurn("PROTON", out);
                pushSubtitle(out);
                if (b != null) {
                    try { b.speak(Brain.cleanSpoken(out)); } catch (Throwable ignored) {}
                }
                return;
            }
            String ctx = formatGuideHistory();
            UiaBridge.UiaSnapshot snap = UiaBridge.scanActiveWindow();
            String sys = "You are PROTON Live coworker. Answer concisely in 1-2 sentences using recent guide history and active window context.";
            String usr = (ctx.isEmpty() ? "" : ("RECENT GUIDE Q&A:\n" + ctx + "\n"))
                    + (snap != null && !snap.shieldBlocked ? ("ACTIVE WINDOW: " + snap.proc + " - " + snap.title + "\n") : "")
                    + "USER: " + userText;
            String msgs = "{\"role\":\"system\",\"content\":" + AppState.quoteJson(sys) + "},{\"role\":\"user\",\"content\":" + AppState.quoteJson(usr) + "}";
            String reply = b != null ? b.completeFast(msgs, 220, 0.3) : "";
            String clean = Brain.cleanSpoken(reply);
            if (clean.isEmpty()) clean = "Done.";
            recordGuideTurn("PROTON", clean);
            pushSubtitle(clean);
            if (b != null) {
                try { b.speak(clean); } catch (Throwable ignored) {}
            }
        } catch (Throwable ex) {
            pushSubtitle("Steer error: " + AppState.shortStr(String.valueOf(ex.getMessage())));
        } finally {
            activeToolThreads.remove(Thread.currentThread());
        }
    }

    @SuppressWarnings("unchecked")
    private void handleServerJson(String json) {
        AppState.JsonBridge jb = AppState.jsonBridge;
        if (jb == null) return;
        try {
            Object root = jb.parse(json);
            if (!(root instanceof Map)) return;
            Map<?, ?> m = (Map<?, ?>) root;

            if (m.containsKey("setupComplete")) {
                CompletableFuture<Boolean> sf = setupFuture;
                if (sf != null) sf.complete(Boolean.TRUE);
                return;
            }

            Object scObj = m.get("serverContent");
            if (scObj instanceof Map) {
                Map<?, ?> sc = (Map<?, ?>) scObj;
                if (Boolean.TRUE.equals(sc.get("interrupted"))) {
                    flushOutLine();
                    outTranscriptBuf.setLength(0);
                }
                Object inTr = jb.dig(sc, "inputTranscription", "text");
                if (inTr != null && !inTr.toString().isEmpty()) {
                    inTranscriptBuf.append(inTr.toString());
                    pushSubtitle("You: " + inTranscriptBuf.toString().trim());
                }
                Object outTr = jb.dig(sc, "outputTranscription", "text");
                if (outTr != null && !outTr.toString().isEmpty()) {
                    outTranscriptBuf.append(outTr.toString());
                    pushSubtitle(outTranscriptBuf.toString().trim());
                }
                Object partsObj = jb.dig(sc, "modelTurn", "parts");
                if (partsObj instanceof List) {
                    for (Object po : (List<?>) partsObj) {
                        if (!(po instanceof Map)) continue;
                        Map<?, ?> pm = (Map<?, ?>) po;
                        if (Boolean.TRUE.equals(pm.get("thought"))) continue;
                        Object txt = pm.get("text");
                        if (txt != null && !txt.toString().trim().isEmpty()) {
                            outTranscriptBuf.append(txt.toString());
                            pushSubtitle(outTranscriptBuf.toString().trim());
                        }
                        Object inline = pm.get("inlineData");
                        if (inline instanceof Map) {
                            String b64 = AppState.sv(((Map<?, ?>) inline).get("data"));
                            if (!b64.isEmpty()) playPcm24kBase64(b64);
                        }
                    }
                }
                if (Boolean.TRUE.equals(sc.get("turnComplete"))) {
                    if (inTranscriptBuf.length() > 0) {
                        recordGuideTurn("User", inTranscriptBuf.toString());
                        inTranscriptBuf.setLength(0);
                    }
                    if (outTranscriptBuf.length() > 0) {
                        recordGuideTurn("PROTON", outTranscriptBuf.toString());
                        outTranscriptBuf.setLength(0);
                    }
                }
            }

            Object tcObj = m.get("toolCall");
            if (tcObj instanceof Map) {
                Object fcObj = ((Map<?, ?>) tcObj).get("functionCalls");
                if (fcObj instanceof List) {
                    List<Map<String, Object>> calls = new ArrayList<>();
                    for (Object it : (List<?>) fcObj) {
                        if (it instanceof Map) calls.add((Map<String, Object>) it);
                    }
                    if (!calls.isEmpty()) dispatchToolCallsAsync(calls);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void playPcm24kBase64(String b64) {
        SourceDataLine ol = outLine;
        if (ol == null || !running) return;
        try {
            byte[] pcm = Base64.getDecoder().decode(b64);
            if (pcm.length == 0) return;
            // Compute RMS for waveform visual
            int samples = pcm.length / 2;
            double sum = 0.0;
            for (int i = 0; i < samples; i++) {
                short v = (short) ((pcm[i * 2 + 1] << 8) | (pcm[i * 2] & 0xFF));
                double f = v / 32768.0;
                sum += f * f;
            }
            double rms = Math.sqrt(sum / Math.max(1, samples));
            waveformLevel = (float) Math.min(1.0, Math.max(0.08, rms * 5.0));
            lastPlaybackMs = System.currentTimeMillis();
            synchronized (outLock) {
                if (running && outLine == ol) ol.write(pcm, 0, pcm.length);
            }
        } catch (Throwable ignored) {}
    }

    private void dispatchToolCallsAsync(List<Map<String, Object>> calls) {
        final long epoch = AppState.currentEpoch();
        Thread worker = new Thread(() -> {
            List<Map<String, Object>> responses = new ArrayList<>();
            for (Map<String, Object> fc : calls) {
                if (!running || !AppState.isEpochCurrent(epoch)) break;
                String id = AppState.sv(fc.get("id"));
                String name = AppState.sv(fc.get("name"));
                @SuppressWarnings("unchecked")
                Map<String, Object> args = fc.get("args") instanceof Map
                        ? (Map<String, Object>) fc.get("args") : Collections.emptyMap();
                String result = executeToolCall(name, args, epoch);

                Map<String, Object> fr = new LinkedHashMap<>();
                if (!id.isEmpty()) fr.put("id", id);
                fr.put("name", name);
                fr.put("response", Collections.singletonMap("result", result));
                responses.add(fr);
            }
            if (running && !responses.isEmpty()) {
                MiniWebSocket sock = ws;
                if (sock != null && sock.isOpen()) {
                    try {
                        String payload = AppState.toJson(Collections.singletonMap("toolResponse",
                                Collections.singletonMap("functionResponses", responses)));
                        sock.sendText(payload);
                    } catch (Throwable ignored) {}
                }
            }
            activeToolThreads.remove(Thread.currentThread());
        }, "proton-live-tool-" + epoch);
        activeToolThreads.add(worker);
        worker.setDaemon(true);
        worker.start();
    }

    private String executeToolCall(String name, Map<String, Object> args, long epoch) {
        if (!AppState.isEpochCurrent(epoch)) return "aborted (stale epoch)";
        Brain b = brain instanceof Brain ? (Brain) brain : null;
        try {
            switch (name) {
                case "find_control": {
                    String lbl = AppState.sv(args.get("label"));
                    if (CdpBrowserKit.hasAttachedSession()) {
                        try {
                            CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                            for (Map.Entry<Integer, String> en : dom.labelsById.entrySet()) {
                                if (en.getValue() != null && en.getValue().toLowerCase(Locale.ROOT).contains(lbl.toLowerCase(Locale.ROOT))) {
                                    return "CDP element [" + en.getKey() + "] \"" + en.getValue() + "\"";
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    UiaBridge.UiaSnapshot snap = UiaBridge.scanActiveWindow();
                    if (snap != null && snap.shieldBlocked) return snap.shieldReason;
                    PrecisionGrounder.UiaMatch m = PrecisionGrounder.matchUia(snap, lbl);
                    if (m.el != null) {
                        return "UIA [" + m.el.tag + "] " + m.el.type + " \"" + m.el.name + "\" at (" + m.el.cx + "," + m.el.cy + ")";
                    }
                    return "Control \"" + lbl + "\" not found in UIA/CDP.";
                }
                case "execute_action": {
                    String act = AppState.sv(args.get("action"));
                    String id = AppState.sv(args.get("id"));
                    String target = AppState.sv(args.get("target"));
                    String text = args.get("text") == null ? "" : args.get("text").toString();
                    String keys = AppState.sv(args.get("keys"));
                    String line;
                    if ("click_id".equals(act)) line = "click_id " + id;
                    else if ("type".equals(act)) line = "type " + AppState.quoteJson(text);
                    else if ("press".equals(act) || "hotkey".equals(act)) line = "press " + (keys.isEmpty() ? target : keys);
                    else if ("scroll".equals(act)) {
                        int amt = AppState.iv(args.get("amount"), 5);
                        line = "scroll " + (amt < 0 ? "up " + (-amt) : "down " + amt);
                    } else if ("wait".equals(act)) {
                        line = "wait " + AppState.iv(args.get("ms"), 500);
                    } else if ("click".equals(act) || "double_click".equals(act) || "right_click".equals(act)) {
                        if (!id.isEmpty()) line = "click_id " + id;
                        else {
                            double x = args.containsKey("x") ? AppState.num(args.get("x")) : 500.0;
                            double y = args.containsKey("y") ? AppState.num(args.get("y")) : 500.0;
                            line = act + " " + Math.round(x) + " " + Math.round(y);
                        }
                    } else {
                        line = act + " " + target;
                    }
                    if (b != null) {
                        LineCommandParser lcp = new LineCommandParser(b, epoch, AppState.executionMode);
                        lcp.setOnStepStatus(this::pushSubtitle);
                        lcp.executeLineInternal(line);
                        lcp.abortNow();
                    }
                    return "Executed: " + line;
                }
                case "cdp_browser_action": {
                    String act = AppState.sv(args.get("action")).toLowerCase(Locale.ROOT);
                    String url = AppState.sv(args.get("url"));
                    String text = args.get("text") == null ? "" : args.get("text").toString();
                    int id = AppState.iv(args.get("id"), 0);
                    SafetyGate.Verdict sv = SafetyGate.evaluate("cdp_" + act, text + " " + url + " #" + id, "");
                    if (sv.isBlocked()) return sv.reason;
                    if (sv.needsConfirm() && !SafetyGate.requestApproval(brain, sv.reason, epoch)) {
                        return "Cancelled by user (SafetyGate).";
                    }
                    if (AppState.executionMode == ExecutionMode.DRY_RUN) {
                        return "[DRY-RUN] Would run CDP " + act;
                    }
                    if (!CdpBrowserKit.ensureConnected(brain)) return "CDP browser not connected.";
                    if ("navigate".equals(act)) return "Navigated: " + CdpBrowserKit.navigate(url);
                    if ("click".equals(act)) return CdpBrowserKit.click(id) ? "Clicked CDP #" + id : "CDP element missing";
                    if ("type".equals(act)) return CdpBrowserKit.type(id, text, Boolean.TRUE.equals(args.get("press_enter"))) ? "Typed CDP #" + id : "CDP input missing";
                    if ("scroll".equals(act)) { CdpBrowserKit.scroll(AppState.iv(args.get("amount"), 450)); return "Scrolled"; }
                    if ("extract".equals(act)) return CdpBrowserKit.extractText(1600);
                    CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                    return "URL: " + dom.url + " | " + dom.compactMap;
                }
                case "start_mission": {
                    String goal = AppState.sv(args.get("goal"));
                    activeMissionGoal = goal;
                    return b != null ? LineCommandParser.runStreamingGoal(b, goal, latestSteerNote, this::pushSubtitle) : "";
                }
                case "steer_mission": {
                    String inst = AppState.sv(args.get("instruction"));
                    latestSteerNote = inst;
                    String goal = activeMissionGoal.isEmpty() ? inst : (activeMissionGoal + " (Steering: " + inst + ")");
                    return b != null ? LineCommandParser.runStreamingGoal(b, goal, formatGuideHistory(), this::pushSubtitle) : "";
                }
                case "stop_mission": {
                    AppState.abortAndPurge("Stopped by voice");
                    return "Aborted active tasks and purged queues.";
                }
                case "capture_screenshot": {
                    boolean winOnly = !Boolean.FALSE.equals(args.get("active_window_only"));
                    File f = ClipRecorderKit.captureRegion(winOnly);
                    return f != null ? ("Screenshot saved & copied: " + f.getName()) : "Capture blocked by Privacy Shield.";
                }
                case "record_clip": {
                    int sec = AppState.iv(args.get("seconds"), 3);
                    boolean winOnly = !Boolean.FALSE.equals(args.get("active_window_only"));
                    File f = ClipRecorderKit.recordClip(sec, winOnly, this::pushSubtitle);
                    return f != null ? ("Clip saved & copied to clipboard: " + f.getName()) : "Clip recording blocked or failed.";
                }
                case "bind_snap_trigger": {
                    return SnapTriggerKit.bindRule(AppState.sv(args.get("action")), AppState.sv(args.get("hotkey")));
                }
                default:
                    return "Unknown tool: " + name;
            }
        } catch (Throwable t) {
            return "Tool error: " + AppState.shortStr(String.valueOf(t.getMessage()));
        }
    }
}
