package proton.core;

import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.event.KeyEvent;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Array;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class AppState {

    /* ============================================================
     *  VERSIONING & BRAND IDENTITY (Single Source of Truth)
     * ============================================================ */
    public static final String APP_NAME            = "PROTON AI";
    public static final String APP_VERSION         = "v1.53.0"; // <-- Change version here
    public static final String VERSION             = APP_VERSION;
    public static final String APP_COMPANY         = "Dev365";
    public static final String APP_COPYRIGHT_SHORT = "\u00A9 2026 " + APP_COMPANY;
    public static final String APP_COPYRIGHT       = APP_COPYRIGHT_SHORT + ". All rights reserved.";

    public static final File PROTON_DIR = new File(System.getProperty("user.home", "."), ".proton");

    /* ============================================================
     *  PROVIDER / API KEY CONFIGURATION
     * ============================================================ */
    public static volatile String googleKey = "";
    public static volatile String openrouterKey = "";

    /** How long the splash kinetic reveal runs (~3.0 s). */
    public static final int SPLASH_MS = 3000;
    public static volatile boolean startInTray = false;

    /* ============================================================
     *  HOST / AI BRIDGE HOOKS (Registered by proton.Main)
     * ============================================================ */
    public interface JsonBridge {
        Object parse(String s);
        Object dig(Object o, Object... path);
        Map<String, Object> readMap(File f);
        void saveMap(File f, Map<String, Object> m) throws IOException;
    }

    public static volatile JsonBridge jsonBridge;
    public static volatile Runnable onPurgeRuntimeHook;
    public static volatile Runnable onLoadLocalConfigHook;
    public static volatile BooleanSupplier isLocalOnlyHook;
    public static volatile IntPredicate userTakeoverCheckHook;

    /* ============================================================
     *  SETTINGS STORE (~/.proton-ai.properties)
     * ============================================================ */
    public static final class Prefs {
        private static final File F = new File(System.getProperty("user.home"), ".proton-ai.properties");
        private static final Properties P = new Properties();
        static {
            try (InputStream in = new FileInputStream(F)) { P.load(in); } catch (Throwable ignored) {}
        }
        public static synchronized boolean getBool(String k, boolean d) {
            String v = P.getProperty(k);
            return v == null ? d : "true".equalsIgnoreCase(v.trim());
        }
        public static synchronized void setBool(String k, boolean v) {
            P.setProperty(k, v ? "true" : "false");
            try (OutputStream o = new FileOutputStream(F)) { P.store(o, "PROTON AI settings"); }
            catch (Throwable ignored) {}
        }
        public static synchronized int getInt(String k, int d) {
            String v = P.getProperty(k);
            try { return v == null ? d : Integer.parseInt(v.trim()); } catch (Exception e) { return d; }
        }
        public static synchronized void setInt(String k, int v) {
            P.setProperty(k, Integer.toString(v));
            try (OutputStream o = new FileOutputStream(F)) { P.store(o, "PROTON AI settings"); }
            catch (Throwable ignored) {}
        }
        public static synchronized String getString(String k, String d) {
            String v = P.getProperty(k);
            return v == null ? d : v;
        }
        public static synchronized void setString(String k, String v) {
            if (v == null) P.remove(k); else P.setProperty(k, v);
            try (OutputStream o = new FileOutputStream(F)) { P.store(o, "PROTON AI settings"); }
            catch (Throwable ignored) {}
        }
    }

    public static String cleanKey(String k) {
        if (k == null) return "";
        String t = k.trim();
        return t.startsWith("PASTE") ? "" : t;
    }

    public static void loadSavedConfig() {
        googleKey = cleanKey(Prefs.getString("googleKey", ""));
        openrouterKey = cleanKey(Prefs.getString("openrouterKey", ""));
        Runnable hook = onLoadLocalConfigHook;
        if (hook != null) hook.run();
    }

    public static boolean hasSavedConfig() {
        BooleanSupplier localHook = isLocalOnlyHook;
        return !googleKey.isEmpty() || !openrouterKey.isEmpty()
                || (localHook != null && localHook.getAsBoolean());
    }

    /* ============================================================
     *  EXECUTION MODE & RUN EPOCH GUARD
     * ============================================================ */
    public enum ExecutionMode {
        BACKGROUND("Background", "BG"),
        DRIVE("Drive", "DRIVE"),
        DRY_RUN("Dry-Run", "DRY");

        public final String label;
        public final String chip;

        ExecutionMode(String label, String chip) {
            this.label = label;
            this.chip = chip;
        }

        public ExecutionMode next() {
            if (this == BACKGROUND) return DRIVE;
            if (this == DRIVE) return DRY_RUN;
            return BACKGROUND;
        }

        public static ExecutionMode fromKey(String raw) {
            if (raw == null) return BACKGROUND;
            String k = raw.trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
            if ("DRIVE".equals(k)) return DRIVE;
            if ("DRY_RUN".equals(k) || "DRY".equals(k) || "DRYRUN".equals(k)) return DRY_RUN;
            return BACKGROUND;
        }
    }

    public static final String[] LIVE_MODELS = {"models/gemini-4-live", "models/gemini-3.8-live"};
    public static final String[] LIVE_MODEL_LABELS = {"gemini-4-live (Recommended)", "gemini-3.8-live (Backup)"};
    public static final String[] FAST_DECISION_MODELS = {"gemini-3.5-flash-lite", "gemini-3.8-flash", "local"};
    public static final String[] FAST_DECISION_LABELS = {"gemini-3.5-flash-lite (Ultra-Fast)", "gemini-3.8-flash (Balanced)", "Local Model (Offline)"};
    public static final int[] TAKEOVER_PX_OPTIONS = {6, 25};
    public static final String[] TAKEOVER_PX_LABELS = {"6 px (Hair-Trigger)", "25 px (Relaxed)"};
    public static final String[] SNAP_SENS_LABELS = {"Low", "Medium", "High"};

    public static final AtomicLong activeRunEpoch = new AtomicLong(1L);
    public static volatile ExecutionMode executionMode = ExecutionMode.fromKey(Prefs.getString("autopilot.execMode", "BACKGROUND"));
    public static volatile boolean allowDriveFallback = Prefs.getBool("autopilot.allowDriveFallback", true);
    public static volatile int takeoverThresholdPx = loadTakeoverPx();
    public static volatile String liveVoiceModel = loadLiveVoiceModel();
    public static volatile String fastDecisionModel = loadFastDecisionModel();
    public static volatile int snapSensitivity = loadSnapSensitivity();

    public static volatile boolean isInjectingKeys = false;
    public static volatile boolean driveInputWatchActive = false;
    public static volatile Runnable onPurgeListener;
    public static volatile Consumer<String> onStatusFlash;
    public static volatile String lastAbortReason = "";

    private AppState() {}

    public static int loadTakeoverPx() {
        int v = Prefs.getInt("autopilot.takeoverPx", 6);
        return v == 25 ? 25 : 6;
    }

    public static void setTakeoverPx(int px) {
        takeoverThresholdPx = (px == 25) ? 25 : 6;
        Prefs.setInt("autopilot.takeoverPx", takeoverThresholdPx);
    }

    public static int takeoverIndex() { return takeoverThresholdPx == 25 ? 1 : 0; }

    public static String loadLiveVoiceModel() {
        String v = Prefs.getString("live.voiceModel", "models/gemini-4-live").trim();
        for (String m : LIVE_MODELS) if (m.equals(v)) return m;
        return LIVE_MODELS[0];
    }

    public static void setLiveVoiceModel(String m) {
        String chosen = LIVE_MODELS[0];
        if (m != null) {
            String t = m.trim();
            if (!t.startsWith("models/")) t = "models/" + t;
            for (String ok : LIVE_MODELS) if (ok.equals(t)) { chosen = ok; break; }
        }
        liveVoiceModel = chosen;
        Prefs.setString("live.voiceModel", chosen);
    }

    public static int liveVoiceModelIndex() {
        for (int i = 0; i < LIVE_MODELS.length; i++) if (LIVE_MODELS[i].equals(liveVoiceModel)) return i;
        return 0;
    }

    public static String loadFastDecisionModel() {
        String v = Prefs.getString("live.fastModel", "gemini-3.5-flash-lite").trim();
        for (String m : FAST_DECISION_MODELS) if (m.equals(v)) return m;
        return FAST_DECISION_MODELS[0];
    }

    public static void setFastDecisionModel(String m) {
        String chosen = FAST_DECISION_MODELS[0];
        if (m != null) {
            String t = m.trim();
            for (String ok : FAST_DECISION_MODELS) if (ok.equals(t)) { chosen = ok; break; }
        }
        fastDecisionModel = chosen;
        Prefs.setString("live.fastModel", chosen);
    }

    public static int fastDecisionModelIndex() {
        for (int i = 0; i < FAST_DECISION_MODELS.length; i++) if (FAST_DECISION_MODELS[i].equals(fastDecisionModel)) return i;
        return 0;
    }

    public static int loadSnapSensitivity() {
        int s = Prefs.getInt("live.snapSensitivity", 1);
        return Math.max(0, Math.min(2, s));
    }

    public static void setSnapSensitivity(int level) {
        snapSensitivity = Math.max(0, Math.min(2, level));
        Prefs.setInt("live.snapSensitivity", snapSensitivity);
    }

    public static void setExecutionMode(ExecutionMode mode) {
        executionMode = mode == null ? ExecutionMode.BACKGROUND : mode;
        Prefs.setString("autopilot.execMode", executionMode.name());
    }

    public static int executionModeIndex() {
        return executionMode == ExecutionMode.DRIVE ? 1 : (executionMode == ExecutionMode.DRY_RUN ? 2 : 0);
    }

    public static long beginEpoch() {
        return activeRunEpoch.incrementAndGet();
    }

    public static long currentEpoch() {
        return activeRunEpoch.get();
    }

    public static boolean isEpochCurrent(long epoch) {
        return epoch <= 0L || epoch == activeRunEpoch.get();
    }

    public static void releaseModifierKeys() {
        isInjectingKeys = false;
        if (GraphicsEnvironment.isHeadless()) return;
        try {
            Robot r = new Robot();
            int[] mods = {KeyEvent.VK_CONTROL, KeyEvent.VK_SHIFT, KeyEvent.VK_ALT, KeyEvent.VK_WINDOWS};
            for (int kc : mods) {
                try { r.keyRelease(kc); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    public static synchronized void abortAndPurge(String reason) {
        long next = activeRunEpoch.incrementAndGet();
        driveInputWatchActive = false;
        lastAbortReason = (reason == null || reason.trim().isEmpty()) ? "Stopped" : reason.trim();
        try { NetKit.abortAll(); } catch (Throwable ignored) {}
        try { SafetyGate.cancelPendingApproval(); } catch (Throwable ignored) {}
        Runnable rtHook = onPurgeRuntimeHook;
        if (rtHook != null) {
            try { rtHook.run(); } catch (Throwable ignored) {}
        }
        releaseModifierKeys();
        System.out.println("[proton] abortAndPurge (epoch=" + next + "): " + lastAbortReason);
        Runnable r = onPurgeListener;
        if (r != null) {
            try { r.run(); } catch (Throwable ignored) {}
        }
        Consumer<String> fl = onStatusFlash;
        if (fl != null) {
            try { fl.accept(lastAbortReason); } catch (Throwable ignored) {}
        }
    }

    public static boolean didUserTakeOver() {
        if (executionMode != ExecutionMode.DRIVE) return false;
        IntPredicate hook = userTakeoverCheckHook;
        return hook != null && hook.test(takeoverThresholdPx);
    }

    public static String shortStr(String s) {
        if (s == null) return "";
        s = s.replace('\n', ' ').trim();
        return s.length() > 300 ? s.substring(0, 300) + "..." : s;
    }

    private static final String UESC = "\\" + "u";

    public static String quoteJson(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"':  b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n");  break;
                case '\r': b.append("\\r");  break;
                case '\t': b.append("\\t");  break;
                default:
                    if (c < 0x20) b.append(UESC).append(String.format("%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    public enum LockSource { UIA_OCR, MAGNETIC_SNAP, NATIVE_VISION, DRY_RUN }

    public static class CompanionAbort extends Exception {
        private static final long serialVersionUID = 1L;
        public CompanionAbort() { super("aborted"); }
    }

    public static final String DEFAULT_GEMINI_VOICE = "Puck";

    public static boolean isWin() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    public static boolean isMac() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    }

    public static String enc(String s) {
        try { return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8.name()); }
        catch (Exception e) { return ""; }
    }

    public static String sv(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    public static int iv(Object o, int d) {
        if (o instanceof Number) return ((Number) o).intValue();
        try { return o == null ? d : (int) Math.round(Double.parseDouble(o.toString().trim())); }
        catch (Exception e) { return d; }
    }

    public static double num(Object o) {
        return Double.parseDouble(o.toString());
    }

    public static String shortLabel(String desc) {
        if (desc == null) return "";
        Matcher m = Pattern.compile("'([^']{2,40})'").matcher(desc);
        if (m.find()) return m.group(1);
        String t = desc.trim().replaceFirst("(?i)^the\\s+", "");
        return t.length() > 40 ? t.substring(0, 39) + "\u2026" : t;
    }

    public static int thumbDiff(int[] a, int[] b, int thr) {
        if (a == null || b == null || a.length != b.length) return Integer.MAX_VALUE;
        int c = 0;
        for (int i = 0; i < a.length; i++) if (Math.abs(a[i] - b[i]) > thr) c++;
        return c;
    }

    public static Rectangle virtualBounds() {
        if (GraphicsEnvironment.isHeadless()) return new Rectangle(0, 0, 1920, 1080);
        Rectangle r = null;
        try {
            for (GraphicsDevice gd : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
                Rectangle b = gd.getDefaultConfiguration().getBounds();
                r = (r == null) ? b : r.union(b);
            }
        } catch (Throwable ignored) {}
        if (r == null) {
            try { r = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize()); }
            catch (Throwable t) { r = new Rectangle(0, 0, 1920, 1080); }
        }
        return r;
    }

    public static String toJson(Object val) {
        if (val == null) return "null";
        if (val instanceof Boolean || val instanceof Number) return val.toString();
        if (val instanceof String) return quoteJson((String) val);
        if (val instanceof Map) {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) val).entrySet()) {
                if (e.getKey() == null) continue;
                if (!first) sb.append(',');
                first = false;
                sb.append(quoteJson(e.getKey().toString())).append(':').append(toJson(e.getValue()));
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
            int len = Array.getLength(val);
            for (int i = 0; i < len; i++) {
                if (i > 0) sb.append(',');
                sb.append(toJson(Array.get(val, i)));
            }
            return sb.append(']').toString();
        }
        return quoteJson(val.toString());
    }

    public static void checkDriveTakeover(long runEpoch) throws CompanionAbort {
        if (!isEpochCurrent(runEpoch)) throw new CompanionAbort();
        if (didUserTakeOver()) {
            abortAndPurge("User takeover");
            throw new CompanionAbort();
        }
    }

    public static volatile Runnable onReleaseLockHook;
    public static volatile java.util.function.Consumer<Runnable> onRegisterShowHandlerHook;

    public static void releaseSingleInstanceLock() {
        Runnable r = onReleaseLockHook;
        if (r != null) {
            try { r.run(); } catch (Throwable ignored) {}
        }
    }

    public static void registerShowWindowHandler(Runnable showHandler) {
        java.util.function.Consumer<Runnable> c = onRegisterShowHandlerHook;
        if (c != null) {
            try { c.accept(showHandler); } catch (Throwable ignored) {}
        }
    }
}
