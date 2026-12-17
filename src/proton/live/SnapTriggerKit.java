package proton.live;

import java.util.Locale;
import java.util.function.Consumer;
import proton.automation.CdpBrowserKit;
import proton.core.AppState;
import proton.core.AppState.ExecutionMode;
import proton.core.AppState.Prefs;
import proton.ui.UiWidgets;

public final class SnapTriggerKit {
    public enum SnapAction { NONE, HIT_SEND, PAUSE_RESUME, SCREENSHOT, MUTE_TOGGLE, CUSTOM_HOTKEY }

    public static volatile boolean enabled = Prefs.getBool("live.snapEnabled", true);
    public static volatile SnapAction boundAction = loadBoundAction();
    public static volatile String customHotkey = Prefs.getString("live.snapHotkey", "");
    public static volatile Runnable onSnapUiFlash;
    public static volatile Consumer<String> onSnapLog;

    private static final int FRAME_SAMPLES_10MS = 160; // 10ms @ 16kHz
    private static double noiseFloor = 120.0;
    private static boolean inImpulse = false;
    private static int impulseFrames = 0;
    private static boolean impulseValid = false;
    private static long lastSnapMs = 0L;

    private SnapTriggerKit() {}

    private static SnapAction loadBoundAction() {
        String raw = Prefs.getString("live.snapAction", "HIT_SEND").trim().toUpperCase(Locale.ROOT);
        try { return SnapAction.valueOf(raw); } catch (Throwable t) { return SnapAction.HIT_SEND; }
    }

    public static void setEnabled(boolean on) {
        enabled = on;
        Prefs.setBool("live.snapEnabled", on);
        resetDetector();
    }

    public static void resetDetector() {
        noiseFloor = 120.0;
        inImpulse = false;
        impulseFrames = 0;
        impulseValid = false;
    }

    public static String bindRule(String actionRaw, String hotkey) {
        String a = actionRaw == null ? "" : actionRaw.trim().toUpperCase(Locale.ROOT).replace(' ', '_');
        SnapAction act = SnapAction.HIT_SEND;
        if (a.contains("NONE") || a.contains("OFF") || a.contains("CLEAR")) act = SnapAction.NONE;
        else if (a.contains("PAUSE") || a.contains("RESUME")) act = SnapAction.PAUSE_RESUME;
        else if (a.contains("SCREEN") || a.contains("SNAP") || a.contains("CAPTURE")) act = SnapAction.SCREENSHOT;
        else if (a.contains("MUTE")) act = SnapAction.MUTE_TOGGLE;
        else if (a.contains("HOTKEY") || a.contains("CUSTOM") || (hotkey != null && !hotkey.trim().isEmpty())) {
            act = SnapAction.CUSTOM_HOTKEY;
        } else if (a.contains("SEND") || a.contains("ENTER") || a.contains("SUBMIT")) {
            act = SnapAction.HIT_SEND;
        }
        boundAction = act;
        customHotkey = hotkey == null ? "" : hotkey.trim();
        Prefs.setString("live.snapAction", act.name());
        Prefs.setString("live.snapHotkey", customHotkey);
        return describeRule();
    }

    public static String bindFromPhrase(String phrase) {
        if (phrase == null || phrase.trim().isEmpty()) return describeRule();
        String lo = phrase.toLowerCase(Locale.ROOT);
        if (lo.contains("pause") || lo.contains("resume")) return bindRule("PAUSE_RESUME", "");
        if (lo.contains("screenshot") || lo.contains("capture")) return bindRule("SCREENSHOT", "");
        if (lo.contains("mute")) return bindRule("MUTE_TOGGLE", "");
        if (lo.contains("send") || lo.contains("submit") || lo.contains("enter")) return bindRule("HIT_SEND", "");
        return describeRule();
    }

    public static String describeRule() {
        switch (boundAction) {
            case HIT_SEND: return "Snap -> Hit Send (Enter)";
            case PAUSE_RESUME: return "Snap -> Pause/Resume";
            case SCREENSHOT: return "Snap -> Capture Screenshot";
            case MUTE_TOGGLE: return "Snap -> Toggle Mic Mute";
            case CUSTOM_HOTKEY: return "Snap -> Hotkey (" + (customHotkey.isEmpty() ? "Enter" : customHotkey) + ")";
            default: return "Snap -> Disabled";
        }
    }

    /** Processes 16kHz 16-bit LE mono PCM chunks in 10ms (320-byte) subframes (<50ms latency). */
    public static void feedPcm16k(byte[] buf, int byteLen) {
        if (!enabled || boundAction == SnapAction.NONE || buf == null || byteLen < FRAME_SAMPLES_10MS * 2) return;
        int sens = AppState.snapSensitivity; // 0=Low, 1=Medium, 2=High
        double peakFloor = (sens == 0) ? 6200.0 : (sens == 2 ? 3200.0 : 4500.0);
        double noiseMult = (sens == 0) ? 8.0 : (sens == 2 ? 5.0 : 6.5);
        double crestMin  = (sens == 0) ? 3.6 : (sens == 2 ? 2.8 : 3.2);

        int frames = byteLen / (FRAME_SAMPLES_10MS * 2);
        for (int f = 0; f < frames; f++) {
            int base = f * FRAME_SAMPLES_10MS * 2;
            double peak = 0.0;
            double sumSq = 0.0;
            double sumAbs = 0.0;
            double hfSum = 0.0;
            int prev = 0;
            for (int i = 0; i < FRAME_SAMPLES_10MS; i++) {
                int idx = base + i * 2;
                int lo = buf[idx] & 0xFF;
                int hi = buf[idx + 1];
                short s = (short) ((hi << 8) | lo);
                double abs = Math.abs((double) s);
                if (abs > peak) peak = abs;
                sumSq += (double) s * s;
                sumAbs += abs;
                if (i > 0) hfSum += Math.abs(s - prev);
                prev = s;
            }
            double rms = Math.sqrt(sumSq / FRAME_SAMPLES_10MS);
            double crest = peak / Math.max(1.0, rms);
            double hfRatio = hfSum / Math.max(1.0, sumAbs);
            double triggerThr = Math.max(peakFloor, noiseFloor * noiseMult);
            long now = System.currentTimeMillis();

            if (!inImpulse) {
                if (peak > triggerThr && crest > crestMin && hfRatio >= 0.50) {
                    inImpulse = true;
                    impulseFrames = 1;
                    impulseValid = true;
                } else if (peak < noiseFloor * 3.0) {
                    noiseFloor = noiseFloor * 0.96 + rms * 0.04;
                }
            } else {
                if (peak > Math.max(peakFloor * 0.45, noiseFloor * 3.2)) {
                    impulseFrames++;
                    if (impulseFrames * 10 > 55) { // > 55ms -> speech/sustained noise, reject
                        impulseValid = false;
                        inImpulse = false;
                    }
                } else {
                    inImpulse = false;
                    if (impulseValid && (now - lastSnapMs) >= 650L) {
                        lastSnapMs = now;
                        triggerSnapAsync();
                    }
                }
            }
        }
    }

    public static void triggerSnapAsync() {
        if (onSnapUiFlash != null) {
            try { onSnapUiFlash.run(); } catch (Throwable ignored) {}
        }
        Thread t = new Thread(() -> executeBoundAction(), "proton-snap-exec");
        t.setDaemon(true);
        t.start();
    }

    public static void executeBoundAction() {
        SnapAction act = boundAction;
        if (act == SnapAction.NONE) return;
        System.out.println("[proton] finger snap triggered -> " + act);
        if (onSnapLog != null) {
            try { onSnapLog.accept("\u26A1 Snap Triggered (" + describeRule() + ")"); } catch (Throwable ignored) {}
        }
        try {
            switch (act) {
                case HIT_SEND: {
                    if (CdpBrowserKit.hasAttachedSession() && AppState.executionMode == ExecutionMode.BACKGROUND) {
                        try {
                            CdpBrowserKit.evalJson("(() => { const a=document.activeElement; if(a){ a.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:13,bubbles:true})); } return '1'; })()", 900);
                            return;
                        } catch (Throwable ignored) {}
                    }
                    AppState.isInjectingKeys = true;
                    try { UiWidgets.pressActiveBrainKey("enter"); } finally { AppState.isInjectingKeys = false; }
                    break;
                }
                case PAUSE_RESUME: {
                    UiWidgets.toggleCompanionPaused();
                    break;
                }
                case SCREENSHOT: {
                    ClipRecorderKit.captureRegion(true);
                    break;
                }
                case MUTE_TOGGLE: {
                    ProtonLiveEngine.toggleMicMute();
                    break;
                }
                case CUSTOM_HOTKEY: {
                    String hk = customHotkey.isEmpty() ? "enter" : customHotkey;
                    AppState.isInjectingKeys = true;
                    try {
                        if (hk.contains("+")) UiWidgets.hotkeyActiveBrain(hk);
                        else UiWidgets.pressActiveBrainKey(hk);
                    } finally {
                        AppState.isInjectingKeys = false;
                    }
                    break;
                }
                default:
                    break;
            }
        } catch (Throwable ignored) {}
    }
}
