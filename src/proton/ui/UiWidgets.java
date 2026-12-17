package proton.ui;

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
import proton.ai.*;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.text.DefaultStyledDocument;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.datatransfer.Transferable;
import java.awt.dnd.*;
import java.awt.event.*;
import java.awt.font.FontRenderContext;
import java.awt.font.TextLayout;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import javax.imageio.ImageIO;
import javax.sound.sampled.*;
public final class UiWidgets {
    public static volatile S activeStateRef;
    public static volatile Brain activeBrainRef;
    public static volatile Runnable onLaunchMain;
    public static volatile Runnable onRestartApp;
    public static volatile java.util.function.Consumer<String> onRestartAppWithArg;
    public static volatile java.util.function.Consumer<javax.swing.JFrame> onShowWithFade;

    private UiWidgets() {}

    public static void bindRuntime(S s, Brain b) {
        if (s != null) activeStateRef = s;
        if (b != null) activeBrainRef = b;
    }

    public static void triggerLaunchMain() {
        Runnable r = onLaunchMain;
        if (r != null) r.run();
    }

    public static void triggerRestartApp() {
        Runnable r = onRestartApp;
        if (r != null) r.run();
    }

    public static void registerAllBridges() {
        AppState.onLoadLocalConfigHook = LocalAiKit::loadPrefs;
        AppState.isLocalOnlyHook = LocalAiKit::isLocalOnly;
        AppState.userTakeoverCheckHook = HumanCursor::didUserTakeControl;
        AppState.onPurgeRuntimeHook = UiWidgets::purgeRuntime;
        AppState.jsonBridge = new AppState.JsonBridge() {
            @Override public Object parse(String s) { return Brain.jparse(s); }
            @Override public Object dig(Object o, Object... path) { return Brain.dig(o, path); }
            @Override public Map<String, Object> readMap(File f) { return ProtonMemory.readMap(f); }
            @Override public void saveMap(File f, Map<String, Object> m) throws IOException { ProtonMemory.save(f, m); }
        };
        NetKit.apiErrorFactory = Brain.ApiException::new;
        SafetyGate.riskEvaluator = (brain, action, target, winTitle) ->
                FastDecider.isActionRisky((Brain) brain, action, target, winTitle);
        SafetyGate.taskAbortChecker = brain -> brain instanceof Brain && ((Brain) brain).isTaskAborted();
        SafetyGate.fallbackApprovalHandler = (brain, prompt, runEpoch) -> {
            Brain b = (Brain) brain;
            if (b != null && b.companion != null) {
                try {
                    b.companion.onConfirmPause(prompt);
                    HumanCursor.pauseForUserYield(b, prompt);
                    return !b.isTaskAborted() && AppState.isEpochCurrent(runEpoch);
                } catch (CompanionAbort ab) {
                    return false;
                }
            }
            return false;
        };
        PrivacyShield.hostBridge = new PrivacyShield.HostBridge() {
            @Override public String[] getActiveWindowProcAndTitle() {
                GlobalHotkeyHook.WindowContext wc = GlobalHotkeyHook.getActiveWindowContext();
                String proc = wc != null ? wc.processName : "";
                String title = wc != null ? wc.windowTitle : "";
                if (proc.isEmpty() || proc.equalsIgnoreCase("java") || proc.equalsIgnoreCase("javaw")) {
                    UiaBridge.UiaSnapshot snap = UiaBridge.latest();
                    if (snap != null && snap.proc != null && !snap.proc.isEmpty()
                            && !snap.proc.equalsIgnoreCase("java") && !snap.proc.equalsIgnoreCase("javaw")) {
                        proc = snap.proc;
                        title = snap.title;
                    }
                }
                return new String[]{proc, title};
            }
            @Override public boolean isScreenOff() { return ScreenStreamKit.mode == ScreenStreamKit.StreamMode.OFF; }
            @Override public boolean isStreamAppScoped() { return ScreenStreamKit.mode == ScreenStreamKit.StreamMode.APP_SCOPED; }
            @Override public String prettyProcessName(String proc) { return GlobalHotkeyHook.prettyProcessName(proc); }
            @Override public String shortLabel(String title) { return Brain.shortLabel(title); }
            @Override public Rectangle primaryLogicalBounds() { return ScreenCoords.primaryLogicalBounds(); }
            @Override public BufferedImage toRgb(BufferedImage img) { return TurboVision.toRgb(img); }
        };
        MemoryVault.legacyFactsSupplier = UserFacts::facts;
        NativeFilePicker.themeBridge = new NativeFilePicker.ThemeBridge() {
            @Override public Color accent() { return Theme.ACCENT; }
            @Override public Color text() { return Theme.TEXT; }
            @Override public Color text2() { return Theme.TEXT2; }
            @Override public Font font(int style, float size) { return Fnt.get(style, size); }
        };
        UpdateKit.themeText3Supplier = () -> Theme.TEXT3;
        UpdateKit.onRestartApp = UiWidgets::triggerRestartApp;
        UpdateKit.onMemoryToast = MemoryToast::show;
        BootGuard.onRestartApp = UiWidgets::triggerRestartApp;
        BootGuard.onRestartAppWithArg = arg -> {
            java.util.function.Consumer<String> cb = onRestartAppWithArg;
            if (cb != null) cb.accept(arg);
        };
        BootGuard.onMemoryToast = MemoryToast::show;
        BootGuard.onProactiveToast = ProactiveToast::show;
        Brain.uiBridge = new Brain.UiBridge() {
            @Override public Brain.IdeHandle createIdeWindow() { return new ProtonIDE(); }
            @Override public Brain.WarmTtsHandle createWarmTts() { return new WarmWinTts(); }
            @Override public Color ideOkColor() { return ProtonIDE.OK; }
            @Override public Color ideErrColor() { return ProtonIDE.ERR; }
            @Override public String ideNorm(String s) { return ProtonIDE.norm(s); }
            @Override public String[] ideSplitLines(String s) { return ProtonIDE.splitLines(s); }
            @Override public void clipboardWriteText(String s) { ClipboardKit.writeText(s); }
            @Override public String clipboardReadText() { return ClipboardKit.readText(); }
            @Override public BufferedImage clipboardReadImage() { return ClipboardKit.readImage(); }
            @Override public void showClipboardCard(String title, Color accent, String result, boolean autoCopied,
                                                   String originalClip, java.util.function.Consumer<String> onOpenInIde) {
                ClipboardResultCard.showResult(title, accent, result, autoCopied, originalClip, onOpenInIde);
            }
            @Override public boolean shouldOpenLiquidGlassSheet(String reply) {
                return LiquidGlassSheet.shouldOpenForReply(reply);
            }
            @Override public void showMemoryToast(String title, String subtitle, int kind) {
                MemoryToast.show(title, subtitle, kind);
            }
            @Override public boolean suspendMemoryToast() { return MemoryToast.suspend(); }
            @Override public void resumeMemoryToast() { MemoryToast.resume(); }
            @Override public boolean suspendActionPill() { return ActionPillOverlay.suspendForCapture(); }
            @Override public void resumeActionPill() { ActionPillOverlay.resumeForCapture(); }
            @Override public void showApprovalDialog(String name, String title, String desc, List<String> risks,
                                                   String code, Runnable onApprove, Runnable onDeny) {
                ApprovalDialog.show(name, title, desc, risks, code, onApprove, onDeny);
            }
            @Override public void closeApprovalDialog(String name) { ApprovalDialog.close(name); }
            @Override public void showDryRunPreview(int x, int y, String tag) {
                TargetRingOverlay.showDryRunPreview(x, y, tag);
            }
            @Override public void flashBeforeClick(int x, int y, LockSource source, String actionTag) {
                TargetRingOverlay.flashBeforeClick(x, y, source, actionTag);
            }
            @Override public boolean isTargetRingEnabled() { return TargetRingOverlay.enabled; }
            @Override public Color memoryRingColor() { return Theme.PAL_A[4]; }
            @Override public Font memoryLabelFont(float size) { return Fnt.get(Font.BOLD, size); }
        };
    }

    public static void purgeRuntime() {
        S st = activeStateRef;
        if (st != null) {
            st.abortTask = true;
            st.companionPaused = false;
            st.companionConfirmMode = false;
            st.missionActive = false;
        }
        try { LineCommandParser.clearAllPending(); } catch (Throwable ignored) {}
        try { TargetRingOverlay.hideImmediate(); } catch (Throwable ignored) {}
        try {
            Brain b = activeBrainRef;
            if (b != null) b.stopSpeaking();
        } catch (Throwable ignored) {}
        try { ProtonLiveEngine.flushPlayback(); } catch (Throwable ignored) {}
        try { ProtonLiveEngine.cancelActiveWorkers(); } catch (Throwable ignored) {}
    }

    public static void showProactiveToast(String title, String detail, String actLabel, int severity, Runnable onAction) {
        ProactiveToast.show(title, detail, actLabel, severity, onAction);
    }

    public static void copyImageToClipboard(BufferedImage img) { ClipboardKit.copyImage(img); }
    public static void copyFileToClipboard(File f) { ClipboardKit.copyFile(f); }

    public static void pressActiveBrainKey(String key) throws Exception {
        Brain b = activeBrainRef;
        if (b != null) b.actPress(key);
    }

    public static void hotkeyActiveBrain(String combo) throws Exception {
        Brain b = activeBrainRef;
        if (b != null) b.actHotkey(combo);
    }

    public static void toggleCompanionPaused() {
        S st = activeStateRef;
        if (st != null) st.companionPaused = !st.companionPaused;
    }

    public static void startBootFlow(boolean startInTray) {
        Theme.loadSavedAccent();
        if (startInTray) {
            Thread boot = new Thread(() -> {
                try {
                    BrandLogo.getBase();
                    AppState.loadSavedConfig();
                    UserFacts.name();
                    LocalAiKit.detectAsync(null);
                    int nl = Prefs.getInt("noise", 1);
                    if (nl >= 0 && nl <= 2) NoiseSuppressor.level = nl;
                    SkillStore.seedStarterRoutinesIfNeeded();
                    SkillStore.list();
                    Brain.refreshContextAsync();
                    UiaBridge.warmUpAsync();
                    try { ProtonMemory.purgeTaskbarEntries(); } catch (Throwable ignored) {}
                } catch (Throwable ignored) {}
                SwingUtilities.invokeLater(() -> {
                    AppState.loadSavedConfig();
                    if (AppState.hasSavedConfig()) {
                        triggerLaunchMain();
                    } else {
                        AppState.startInTray = false;
                        new SetupWindow(false).setVisible(true);
                    }
                });
            }, "proton-boot-tray");
            boot.setDaemon(true);
            boot.start();
            return;
        }

        final LoadingWindow loading = new LoadingWindow(AppState.SPLASH_MS);
        loading.setVisible(true);
        loading.toFront();
        loading.start();

        Thread boot = new Thread(() -> {
            try {
                loading.pushStage("Loading brand assets & fonts");
                BrandLogo.getBase();
                String fam = Fnt.FAM;
                if (fam == null) loading.pushStage("Initializing fallback font");

                loading.pushStage("Loading local configuration");
                AppState.loadSavedConfig();
                UserFacts.name();
                LocalAiKit.detectAsync(null);

                loading.pushStage("Initializing audio & noise suppressor");
                int nl = Prefs.getInt("noise", 1);
                if (nl >= 0 && nl <= 2) NoiseSuppressor.level = nl;

                loading.pushStage("Syncing memory & skills");
                SkillStore.seedStarterRoutinesIfNeeded();
                SkillStore.list();
                Brain.refreshContextAsync();
                UiaBridge.warmUpAsync();
                try { ProtonMemory.purgeTaskbarEntries(); } catch (Throwable ignored) {}

                loading.pushStage("Ready");
            } catch (Throwable ignored) {}
        }, "proton-boot");
        boot.setDaemon(true);
        boot.start();

        javax.swing.Timer timer = new javax.swing.Timer(AppState.SPLASH_MS, e -> {
            loading.stopAnim();
            loading.dispose();
            AppState.loadSavedConfig();
            if (AppState.hasSavedConfig()) {
                triggerLaunchMain();
            } else {
                new SetupWindow(false).setVisible(true);
            }
        });
        timer.setRepeats(false);
        timer.start();
    }
}

final class BrandLogo {
    private static final String B64_A = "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";
    private static final String B64_B = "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";
    private static final String B64_C = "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";
    private static final String B64_D = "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";
    static final String BRAND_LOGO_B64 = String.join("", B64_A, B64_B, B64_C, B64_D);

    private static volatile BufferedImage baseImg;
    private static final java.util.concurrent.ConcurrentHashMap<Integer, BufferedImage> cache =
            new java.util.concurrent.ConcurrentHashMap<>();

    private BrandLogo() {}

    static BufferedImage getBase() {
        BufferedImage img = baseImg;
        if (img != null) return img;
        synchronized (BrandLogo.class) {
            if (baseImg == null) {
                try {
                    byte[] raw = Base64.getDecoder().decode(BRAND_LOGO_B64);
                    BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(raw));
                    baseImg = decoded != null ? decoded : new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB);
                } catch (Throwable t) {
                    baseImg = new BufferedImage(256, 256, BufferedImage.TYPE_INT_ARGB);
                }
            }
            return baseImg;
        }
    }

    /** Progressive multi-step halving (mipmap) downscale for razor-sharp HiDPI rendering. */
    static BufferedImage scaleSharp(BufferedImage src, int targetSize) {
        int s = Math.max(8, targetSize);
        if (src == null) return new BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB);
        int w = src.getWidth(), h = src.getHeight();
        BufferedImage cur = src;
        while (w > s || h > s) {
            int nw = Math.max(s, w / 2);
            int nh = Math.max(s, h / 2);
            BufferedImage tmp = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g2 = tmp.createGraphics();
            try {
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.drawImage(cur, 0, 0, nw, nh, null);
            } finally {
                g2.dispose();
            }
            cur = tmp;
            w = nw;
            h = nh;
        }
        if (w < s || h < s) {
            BufferedImage up = new BufferedImage(s, s, BufferedImage.TYPE_INT_ARGB);
            Graphics2D g2 = up.createGraphics();
            try {
                g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
                g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.drawImage(cur, 0, 0, s, s, null);
            } finally {
                g2.dispose();
            }
            cur = up;
        }
        return cur;
    }

    /** Smooth anti-aliased circular mask via AlphaComposite.SrcIn (never setClip(Ellipse2D)). */
    static BufferedImage maskCircle(BufferedImage src) {
        int w = src.getWidth(), h = src.getHeight();
        BufferedImage out = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = out.createGraphics();
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(Color.WHITE);
            g2.fill(new Ellipse2D.Double(0, 0, w, h));
            g2.setComposite(AlphaComposite.SrcIn);
            g2.drawImage(src, 0, 0, null);
        } finally {
            g2.dispose();
        }
        return out;
    }

    static BufferedImage getScaled(int size) {
        int s = Math.max(8, size);
        return cache.computeIfAbsent(s, sz -> scaleSharp(getBase(), sz));
    }

    /** Draws a 2x oversampled sharp logo into logicalSize x logicalSize with bicubic filtering. */
    static void drawSharp(Graphics2D g2, int x, int y, int logicalSize) {
        Object oldInterp = g2.getRenderingHint(RenderingHints.KEY_INTERPOLATION);
        Object oldAa = g2.getRenderingHint(RenderingHints.KEY_ANTIALIASING);
        Object oldRend = g2.getRenderingHint(RenderingHints.KEY_RENDERING);
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2.drawImage(getScaled(logicalSize * 2), x, y, logicalSize, logicalSize, null);
        if (oldInterp != null) g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, oldInterp);
        if (oldAa != null) g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, oldAa);
        if (oldRend != null) g2.setRenderingHint(RenderingHints.KEY_RENDERING, oldRend);
    }

    static ImageIcon getIcon(int logicalSize) {
        return new ImageIcon(new java.awt.image.BaseMultiResolutionImage(
                getScaled(logicalSize), getScaled(logicalSize * 2)));
    }

    static List<Image> getWindowIcons() {
        int[] sizes = {16, 20, 24, 32, 48, 64, 128, 256};
        List<Image> icons = new ArrayList<>(sizes.length);
        for (int sz : sizes) icons.add(getScaled(sz));
        return icons;
    }
}

@SuppressWarnings("serial")
class LoadingWindow extends JWindow {

    private static final int W = 440;
    private static final int H = 300;

    private final int             durationMs;
    private final SplashPanel     splash;
    private final long            t0 = System.nanoTime();
    private javax.swing.Timer     anim;
    private final List<String>    stages = new ArrayList<>();

    LoadingWindow(int durationMs) {
        super();
        this.durationMs = Math.max(1200, durationMs);
        stages.add("Initializing PROTON");

        try { setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) {}
        try { setIconImages(BrandLogo.getWindowIcons()); } catch (Throwable ignored) {}
        setAlwaysOnTop(true);

        splash = new SplashPanel();
        setContentPane(splash);

        setSize(W, H);
        setLocationRelativeTo(null);
    }

    /** Start the 60 FPS paint loop (call once, on the EDT). */
    void start() {
        if (anim != null) return;
        anim = new javax.swing.Timer(16, e -> splash.repaint());
        anim.setCoalesce(true);
        anim.start();
    }

    void stopAnim() {
        if (anim != null) { anim.stop(); anim = null; }
    }

    /** Appends a real boot telemetry stage (thread-safe). */
    void pushStage(String label) {
        if (label == null || label.trim().isEmpty()) return;
        String clean = label.trim();
        synchronized (stages) {
            if (!stages.isEmpty() && stages.get(stages.size() - 1).equals(clean)) return;
            stages.add(clean);
        }
        SwingUtilities.invokeLater(splash::repaint);
    }

    private float elapsedMs() {
        return (System.nanoTime() - t0) / 1_000_000f;
    }

    /* ------------------------------------------------------------ */

    private final class SplashPanel extends JPanel {

        SplashPanel() {
            setOpaque(false);
            setDoubleBuffered(true);
        }

        private float clamp01(float v) {
            return v < 0f ? 0f : (v > 1f ? 1f : v);
        }

        private float easeOutCubic(float u) {
            u = clamp01(u);
            float inv = 1f - u;
            return 1f - inv * inv * inv;
        }

        private float easeOutBack(float u) {
            u = clamp01(u);
            float c1 = 1.70158f;
            float c3 = c1 + 1f;
            float x = u - 1f;
            return 1f + c3 * x * x * x + c1 * x * x;
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = UiKit.aa(g);
            try {
                int w = getWidth(), h = getHeight();
                if (w <= 0 || h <= 0) return;

                float ms = elapsedMs();
                float totalSec = Math.max(1.5f, durationMs / 1000f);
                float tSec = ms / 1000f;
                float tNorm = clamp01(ms / durationMs);

                RoundRectangle2D shell = new RoundRectangle2D.Float(1f, 1f, w - 2f, h - 2f, 20f, 20f);
                Shape prevClip = g2.getClip();
                g2.setClip(shell);

                // Midnight-graphite matte card base
                g2.setColor(Theme.BG);
                g2.fillRect(0, 0, w, h);
                g2.setPaint(new RadialGradientPaint(
                        new Point2D.Float(w * 0.5f, 108f), w * 0.68f,
                        new float[]{0f, 0.55f, 1f},
                        new Color[]{new Color(0x101426), new Color(0x0B0E18), Theme.BG}));
                g2.fillRect(0, 0, w, h);

                float cx = w * 0.5f;
                float logoCy = 104f;

                // Phase 1 (0.0s - 0.65s): Incoming light comet streak
                if (tSec <= 0.72f) {
                    float p1 = easeOutCubic(tSec / 0.65f);
                    float y = -18f + (logoCy - -18f) * p1;
                    float tailLen = (1f - p1 * 0.55f) * 72f;
                    float headAlpha = tSec <= 0.65f ? 1f : clamp01(1f - (tSec - 0.65f) / 0.07f);
                    g2.setPaint(new LinearGradientPaint(
                            cx, y - tailLen, cx, y + 6f,
                            new float[]{0f, 0.55f, 1f},
                            new Color[]{Theme.alpha(Theme.ACCENT, 0.0),
                                        Theme.alpha(Theme.ACCENT, 0.55 * headAlpha),
                                        Theme.alpha(Color.WHITE, 0.95 * headAlpha)}));
                    g2.setStroke(new BasicStroke(2.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    g2.draw(new Line2D.Float(cx, y - tailLen, cx, y));
                    float haloR = 14f;
                    g2.setPaint(new RadialGradientPaint(
                            new Point2D.Float(cx, y), haloR,
                            new float[]{0f, 0.45f, 1f},
                            new Color[]{Theme.alpha(Color.WHITE, 0.95 * headAlpha),
                                        Theme.alpha(Theme.ACCENT, 0.45 * headAlpha),
                                        new Color(0, 0, 0, 0)}));
                    g2.fill(new Ellipse2D.Float(cx - haloR, y - haloR, haloR * 2f, haloR * 2f));
                }

                // Phase 2 (0.65s - 1.25s): Impact shockwave + BrandLogo bloom (80x80)
                if (tSec >= 0.62f) {
                    float pShock = clamp01((tSec - 0.65f) / 0.60f);
                    if (pShock > 0f && pShock < 1f) {
                        float sr = 10f + 98f * easeOutCubic(pShock);
                        float ringA = (1f - pShock) * 0.65f;
                        g2.setColor(Theme.alpha(Theme.mix(Theme.ACCENT, Theme.ACCENT_BLUE, pShock), ringA));
                        g2.setStroke(new BasicStroke(Math.max(0.8f, 2.4f * (1f - pShock * 0.7f))));
                        g2.draw(new Ellipse2D.Float(cx - sr, logoCy - sr, sr * 2f, sr * 2f));
                    }

                    float pLogo = clamp01((tSec - 0.65f) / 0.50f);
                    float scale = 0.25f + 0.75f * easeOutBack(pLogo);
                    float logoAlpha = easeOutCubic(pLogo);
                    float glowR = 64f * (0.6f + 0.4f * easeOutCubic(pLogo));
                    g2.setPaint(new RadialGradientPaint(
                            new Point2D.Float(cx, logoCy), glowR,
                            new float[]{0f, 0.55f, 1f},
                            new Color[]{Theme.alpha(Theme.ACCENT, 0.22 * logoAlpha),
                                        Theme.alpha(Theme.ACCENT_BLUE, 0.08 * logoAlpha),
                                        new Color(0, 0, 0, 0)}));
                    g2.fill(new Ellipse2D.Float(cx - glowR, logoCy - glowR, glowR * 2f, glowR * 2f));

                    int size = Math.max(12, Math.round(80f * scale));
                    Composite prevC = g2.getComposite();
                    g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, logoAlpha));
                    BrandLogo.drawSharp(g2, Math.round(cx - size / 2f), Math.round(logoCy - size / 2f), size);
                    g2.setComposite(prevC);
                }

                // Phase 3 (1.25s - 2.20s): PROTON wordmark + sheen + AI WORKSTATION subtitle
                if (tSec >= 1.25f) {
                    float pWord = clamp01((tSec - 1.25f) / 0.55f);
                    float wAlpha = easeOutCubic(pWord);
                    float wLift = (1f - easeOutCubic(pWord)) * 10f;
                    String word = "PROTON";
                    Font wf = Fnt.get(Font.BOLD, 22f);
                    g2.setFont(wf);
                    FontMetrics wfm = g2.getFontMetrics();
                    float track = 8.0f;
                    float totalW = 0f;
                    for (int i = 0; i < word.length(); i++) {
                        totalW += wfm.charWidth(word.charAt(i));
                        if (i < word.length() - 1) totalW += track;
                    }
                    float lx = (w - totalW) / 2f;
                    float ly = 180f + wLift;
                    float sheenX = lx - 40f + clamp01((tSec - 1.45f) / 0.75f) * (totalW + 80f);
                    boolean showSheen = tSec >= 1.45f && tSec <= 2.25f;

                    Composite prevC = g2.getComposite();
                    g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, wAlpha));
                    for (int i = 0; i < word.length(); i++) {
                        String ch = String.valueOf(word.charAt(i));
                        float cw = wfm.charWidth(word.charAt(i));
                        if (showSheen) {
                            float d = Math.abs((lx + cw * 0.5f) - sheenX);
                            float boost = Math.max(0f, 1f - d / 36f);
                            g2.setColor(Theme.mix(Theme.TEXT, Theme.ACTIVE_TINT, boost * 0.85f));
                        } else {
                            g2.setColor(Theme.TEXT);
                        }
                        g2.drawString(ch, lx, ly);
                        lx += cw + track;
                    }

                    float pSub = clamp01((tSec - 1.42f) / 0.50f);
                    g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, easeOutCubic(pSub)));
                    g2.setFont(Fnt.get(Font.BOLD, 9.5f));
                    g2.setColor(Theme.TEXT3);
                    FontMetrics subFm = g2.getFontMetrics();
                    String sub = "A I   W O R K S T A T I O N";
                    g2.drawString(sub, (w - subFm.stringWidth(sub)) / 2f, 200f + wLift * 0.6f);
                    g2.setComposite(prevC);
                }

                // Phase 4 (2.20s - 3.00s): Razor-thin 2px progress line + quiet boot status + micro-footer
                String activeStage;
                synchronized (stages) {
                    activeStage = stages.isEmpty() ? "Initializing" : stages.get(stages.size() - 1);
                }
                float pFooter = clamp01((tSec - 1.55f) / 0.45f);
                Composite baseC = g2.getComposite();
                g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, easeOutCubic(pFooter)));

                float px = 64f, pw = w - 128f, py = 236f;
                g2.setColor(Theme.BORDER);
                g2.fill(new RoundRectangle2D.Float(px, py, pw, 2f, 2f, 2f));
                float pProg = clamp01((tSec - 0.15f) / (totalSec - 0.20f));
                float fillW = Math.max(2f, pw * easeOutCubic(pProg));
                g2.setPaint(new LinearGradientPaint(
                        px, py, px + pw, py,
                        new float[]{0f, 0.5f, 1f},
                        new Color[]{Theme.ACCENT, Theme.ACCENT_BLUE, Theme.ACCENT_INDIGO}));
                g2.fill(new RoundRectangle2D.Float(px, py, fillW, 2f, 2f, 2f));

                g2.setFont(Fnt.get(Font.PLAIN, 11f));
                g2.setColor(Theme.TEXT2);
                String statusLine = fitText(g2, activeStage, w - 96f);
                FontMetrics sfm = g2.getFontMetrics();
                g2.drawString(statusLine, (w - sfm.stringWidth(statusLine)) / 2f, 256f);

                String foot = AppState.APP_VERSION + " \u00B7 " + AppState.APP_COMPANY;
                g2.setFont(Fnt.get(Font.PLAIN, 10.5f));
                g2.setColor(Theme.TEXT3);
                FontMetrics ffm = g2.getFontMetrics();
                g2.drawString(foot, (w - ffm.stringWidth(foot)) / 2f, 280f);
                g2.setComposite(baseC);

                g2.setClip(prevClip);
                g2.setColor(Theme.BORDER);
                g2.setStroke(new BasicStroke(1f));
                g2.draw(shell);
            } finally {
                g2.dispose();
            }
        }

        private String fitText(Graphics2D g2, String s, float maxW) {
            if (s == null) return "";
            FontMetrics fm = g2.getFontMetrics();
            if (fm.stringWidth(s) <= maxW) return s;
            String t = s;
            while (t.length() > 3 && fm.stringWidth(t + "\u2026") > maxW) t = t.substring(0, t.length() - 1);
            return t + "\u2026";
        }
    }
}

@SuppressWarnings("serial")
class SetupWindow extends JFrame {

    private static final String GOOGLE_KEY_URL     = "https://aistudio.google.com/apikey";
    private static final String OPENROUTER_KEY_URL = "https://openrouter.ai/keys";

    private final KeyCard googleCard;
    private final KeyCard openrouterCard;
    private final JLabel error = new JLabel(" ");
    private final SetupButton launchBtn;
    private final boolean changing;

    SetupWindow(boolean changing) {
        super(AppState.APP_NAME);
        this.changing = changing;
        setUndecorated(true);
        setDefaultCloseOperation(changing ? DISPOSE_ON_CLOSE : EXIT_ON_CLOSE);
        setBackground(Theme.BG);
        setSize(620, 540);
        setResizable(false);
        setLocationRelativeTo(null);
        try { setIconImages(BrandLogo.getWindowIcons()); } catch (Throwable ignored) {}
        if (changing) setAlwaysOnTop(true);

        googleCard = new KeyCard(
                "Google AI Studio (Optional)",
                "Gemini 3.8 Flash \u00B7 Voice STT \u00B7 Vision",
                "AIza...",
                "Get free key at aistudio.google.com \u2192",
                GOOGLE_KEY_URL,
                Prefs.getString("googleKey", ""),
                this::testGoogleKey);

        openrouterCard = new KeyCard(
                "OpenRouter (Optional)",
                "Nemotron Ultra & 3.5 VL \u00B7 Fish S3 TTS",
                "sk-or-...",
                "Get free key at openrouter.ai/keys \u2192",
                OPENROUTER_KEY_URL,
                Prefs.getString("openrouterKey", ""),
                this::testOpenRouterKey);

        launchBtn = new SetupButton(changing ? "Save & Restart" : "Launch PROTON", true);
        launchBtn.addActionListener(e -> submit());

        JPanel root = new SetupPanel();
        root.setLayout(new GridBagLayout());
        root.add(buildContent());
        setContentPane(root);

        javax.swing.event.DocumentListener dl = new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { syncValidity(true); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { syncValidity(true); }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { syncValidity(true); }
        };
        googleCard.field.getDocument().addDocumentListener(dl);
        openrouterCard.field.getDocument().addDocumentListener(dl);

        KeyListener enterKey = new KeyAdapter() {
            @Override public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_ENTER) submit();
            }
        };
        googleCard.field.addKeyListener(enterKey);
        openrouterCard.field.addKeyListener(enterKey);

        syncValidity(false);

        getRootPane().registerKeyboardAction(e -> {
            dispose();
            if (!changing) System.exit(0);
        }, KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW);
    }

    private JPanel buildContent() {
        JPanel box = new JPanel();
        box.setOpaque(false);
        box.setLayout(new BoxLayout(box, BoxLayout.Y_AXIS));
        box.setPreferredSize(new Dimension(520, 476));
        box.setMaximumSize(new Dimension(520, 476));

        JPanel header = new JPanel(new BorderLayout(12, 0));
        header.setOpaque(false);
        header.setAlignmentX(Component.LEFT_ALIGNMENT);
        header.setMaximumSize(new Dimension(520, 56));
        JComponent logoBadge = new JComponent() {
            { setPreferredSize(new Dimension(46, 46)); setMinimumSize(new Dimension(46, 46)); }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setPaint(new RadialGradientPaint(new Point2D.Float(23, 23), 23f,
                        new float[]{0f, 1f},
                        new Color[]{Theme.alpha(Theme.ACCENT, 0.25), new Color(0, 0, 0, 0)}));
                g2.fill(new Ellipse2D.Float(0, 0, 46, 46));
                BrandLogo.drawSharp(g2, 3, 3, 40);
                g2.dispose();
            }
        };
        JPanel hdrText = new JPanel();
        hdrText.setOpaque(false);
        hdrText.setLayout(new BoxLayout(hdrText, BoxLayout.Y_AXIS));
        JLabel kicker = label("FREE BYOK SETUP", Font.BOLD, 10f, Theme.ACCENT);
        kicker.setAlignmentX(Component.LEFT_ALIGNMENT);
        JLabel title = label("Connect your AI keys", Font.BOLD, 22f, Theme.TEXT);
        title.setAlignmentX(Component.LEFT_ALIGNMENT);
        hdrText.add(kicker);
        hdrText.add(Box.createVerticalStrut(2));
        hdrText.add(title);
        header.add(logoBadge, BorderLayout.WEST);
        header.add(hdrText, BorderLayout.CENTER);

        JLabel sub = label("Add one or both free API keys \u2014 stored locally in ~/.proton-ai.properties.",
                Font.PLAIN, 11.5f, Theme.TEXT2);
        sub.setAlignmentX(Component.LEFT_ALIGNMENT);

        error.setFont(Fnt.get(Font.PLAIN, 10.5f));
        error.setForeground(Theme.ERR);
        error.setAlignmentX(Component.LEFT_ALIGNMENT);

        JPanel actions = new JPanel(new BorderLayout(8, 0));
        actions.setOpaque(false);
        actions.setAlignmentX(Component.LEFT_ALIGNMENT);
        actions.setMaximumSize(new Dimension(520, 42));
        SetupButton offlineBtn = new SetupButton("Use Offline Local AI", false);
        offlineBtn.addActionListener(e -> {
            LocalAiKit.setAiMode(LocalAiKit.MODE_LOCAL);
            LocalAiKit.detectAsync(null);
            dispose();
            if (changing) UiWidgets.triggerRestartApp();
            else UiWidgets.triggerLaunchMain();
        });
        if (changing) {
            JPanel leftBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
            leftBtns.setOpaque(false);
            SetupButton cancel = new SetupButton("Cancel", false);
            cancel.addActionListener(e -> dispose());
            leftBtns.add(cancel);
            leftBtns.add(offlineBtn);
            actions.add(leftBtns, BorderLayout.WEST);
        } else {
            actions.add(offlineBtn, BorderLayout.WEST);
        }
        actions.add(launchBtn, BorderLayout.EAST);

        JLabel footer = label(AppState.APP_COPYRIGHT + " \u00B7 " + AppState.APP_VERSION,
                Font.PLAIN, 10.5f, new Color(148, 163, 184, 150));
        footer.setHorizontalAlignment(SwingConstants.CENTER);
        footer.setAlignmentX(Component.LEFT_ALIGNMENT);
        footer.setMaximumSize(new Dimension(520, 18));

        box.add(header);
        box.add(Box.createVerticalStrut(6));
        box.add(sub);
        box.add(Box.createVerticalStrut(14));
        box.add(googleCard);
        box.add(Box.createVerticalStrut(10));
        box.add(openrouterCard);
        box.add(Box.createVerticalStrut(8));
        box.add(error);
        box.add(Box.createVerticalStrut(6));
        box.add(actions);
        box.add(Box.createVerticalStrut(10));
        box.add(footer);
        return box;
    }

    private void syncValidity(boolean showEmptyErr) {
        String g = googleCard.getKey();
        String o = openrouterCard.getKey();
        boolean hasAny = !g.isEmpty() || !o.isEmpty();
        launchBtn.setEnabled(hasAny);
        if (hasAny) {
            error.setText(" ");
        } else if (showEmptyErr) {
            error.setText("Add at least one free API key (Google or OpenRouter) to continue.");
        }
        launchBtn.repaint();
    }

    private void submit() {
        String g = AppState.cleanKey(googleCard.getKey());
        String o = AppState.cleanKey(openrouterCard.getKey());
        if (g.isEmpty() && o.isEmpty()) {
            error.setText("Add at least one free API key (Google or OpenRouter) to continue.");
            launchBtn.setEnabled(false);
            return;
        }
        Prefs.setString("googleKey", g.isEmpty() ? null : g);
        Prefs.setString("openrouterKey", o.isEmpty() ? null : o);
        AppState.googleKey = g;
        AppState.openrouterKey = o;
        dispose();
        if (changing) UiWidgets.triggerRestartApp();
        else UiWidgets.triggerLaunchMain();
    }

    private String[] testGoogleKey(String key) {
        try {
            String url = Brain.GOOGLE_BASE + "/models?key=" + URLEncoder.encode(key, "UTF-8");
            HttpURLConnection c = (HttpURLConnection) URI.create(url).toURL().openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            int code = c.getResponseCode();
            if (code == 200) {
                try (InputStream in = c.getInputStream()) { Brain.readStr(in); }
                return new String[]{"ok", "\u2713 Valid"};
            }
            String err = "";
            try (InputStream in = c.getErrorStream()) { err = Brain.readStr(in); } catch (Throwable ignored) {}
            return new String[]{"err", "Invalid (" + code + ")" + (err.isEmpty() ? "" : "")};
        } catch (Throwable t) {
            return new String[]{"err", "Connection failed"};
        }
    }

    private String[] testOpenRouterKey(String key) {
        try {
            HttpURLConnection c = (HttpURLConnection)
                    URI.create(Brain.OPENROUTER_BASE + "/auth/key").toURL().openConnection();
            c.setRequestMethod("GET");
            c.setRequestProperty("Authorization", "Bearer " + key);
            c.setRequestProperty("HTTP-Referer", Brain.OR_REFERER);
            c.setRequestProperty("X-Title", Brain.OR_TITLE);
            c.setConnectTimeout(10000);
            c.setReadTimeout(10000);
            int code = c.getResponseCode();
            if (code == 200) {
                try (InputStream in = c.getInputStream()) { Brain.readStr(in); }
                return new String[]{"ok", "\u2713 Valid"};
            }
            return new String[]{"err", "Invalid (" + code + ")"};
        } catch (Throwable t) {
            return new String[]{"err", "Connection failed"};
        }
    }

    private static JLabel label(String text, int style, float size, Color color) {
        JLabel l = new JLabel(text);
        l.setFont(Fnt.get(style, size));
        l.setForeground(color);
        return l;
    }

    private static void openUrl(String url) {
        try {
            if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(URI.create(url));
        } catch (Throwable ignored) {}
    }

    /** Provider card with capability badge, masked key field, eye toggle, Test button, and link. */
    @SuppressWarnings("serial")
    private static final class KeyCard extends JPanel {
        final KeyPasswordField field;
        private final JLabel status = new JLabel(" ");
        private final SmallButton testBtn = new SmallButton("Test");
        private final EyeButton eyeBtn;

        KeyCard(String title, String badge, String placeholder, String linkText,
                String url, String initial, java.util.function.Function<String, String[]> tester) {
            setOpaque(false);
            setAlignmentX(Component.LEFT_ALIGNMENT);
            setMaximumSize(new Dimension(520, 128));
            setPreferredSize(new Dimension(520, 128));
            setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
            setBorder(new EmptyBorder(13, 16, 11, 16));

            JPanel top = new JPanel(new BorderLayout(8, 0));
            top.setOpaque(false);
            top.setAlignmentX(Component.LEFT_ALIGNMENT);
            top.setMaximumSize(new Dimension(488, 22));
            JLabel tl = label(title, Font.BOLD, 12.5f, Theme.TEXT);
            BadgeLabel bl = new BadgeLabel(badge);
            top.add(tl, BorderLayout.WEST);
            top.add(bl, BorderLayout.EAST);

            field = new KeyPasswordField(placeholder);
            field.setText(initial == null ? "" : initial);
            eyeBtn = new EyeButton(field);

            JPanel fieldWrap = new JPanel(new BorderLayout(0, 0));
            fieldWrap.setOpaque(true);
            fieldWrap.setBackground(Theme.ELEVATED);
            fieldWrap.setBorder(BorderFactory.createLineBorder(Theme.BORDER, 1, true));
            fieldWrap.add(field, BorderLayout.CENTER);
            fieldWrap.add(eyeBtn, BorderLayout.EAST);

            JPanel inputRow = new JPanel(new BorderLayout(8, 0));
            inputRow.setOpaque(false);
            inputRow.setAlignmentX(Component.LEFT_ALIGNMENT);
            inputRow.setMaximumSize(new Dimension(488, 38));
            inputRow.setPreferredSize(new Dimension(488, 38));
            inputRow.add(fieldWrap, BorderLayout.CENTER);
            inputRow.add(testBtn, BorderLayout.EAST);

            JPanel foot = new JPanel(new BorderLayout(8, 0));
            foot.setOpaque(false);
            foot.setAlignmentX(Component.LEFT_ALIGNMENT);
            foot.setMaximumSize(new Dimension(488, 18));
            JLabel link = label(linkText, Font.PLAIN, 10.5f, Theme.TEXT3);
            link.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            link.addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { link.setForeground(Theme.ACCENT); }
                @Override public void mouseExited(MouseEvent e) { link.setForeground(Theme.TEXT3); }
                @Override public void mouseClicked(MouseEvent e) { openUrl(url); }
            });
            status.setFont(Fnt.get(Font.BOLD, 10.5f));
            status.setHorizontalAlignment(SwingConstants.RIGHT);
            foot.add(link, BorderLayout.WEST);
            foot.add(status, BorderLayout.EAST);

            testBtn.addActionListener(e -> {
                String k = getKey();
                if (k.isEmpty()) {
                    status.setForeground(new Color(0xFF7A9A));
                    status.setText("Enter key first");
                    return;
                }
                testBtn.setEnabled(false);
                status.setForeground(Theme.TEXT2);
                status.setText("Testing\u2026");
                Thread th = new Thread(() -> {
                    String[] res = tester.apply(k);
                    SwingUtilities.invokeLater(() -> {
                        testBtn.setEnabled(true);
                        boolean ok = "ok".equals(res[0]);
                        status.setForeground(ok ? new Color(0x3DDC97) : new Color(0xFF7A9A));
                        status.setText(res[1]);
                    });
                }, "proton-key-test");
                th.setDaemon(true);
                th.start();
            });

            add(top);
            add(Box.createVerticalStrut(9));
            add(inputRow);
            add(Box.createVerticalStrut(8));
            add(foot);
        }

        String getKey() {
            char[] pw = field.getPassword();
            return pw == null ? "" : new String(pw).trim();
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = UiKit.aa(g);
            try {
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 14, 14);
                g2.setColor(Theme.SURFACE);
                g2.fill(rr);
                g2.setColor(Theme.BORDER);
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
            } finally {
                g2.dispose();
            }
            super.paintComponent(g);
        }
    }

    @SuppressWarnings("serial")
    private static final class BadgeLabel extends JLabel {
        BadgeLabel(String text) {
            super(text);
            setFont(Fnt.get(Font.PLAIN, 9.5f));
            setForeground(Theme.ACTIVE_TINT);
            setBorder(new EmptyBorder(2, 9, 2, 9));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = UiKit.aa(g);
            try {
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);
                g2.setColor(Theme.alpha(Theme.ACCENT, 0.12));
                g2.fill(rr);
                g2.setColor(Theme.alpha(Theme.ACCENT, 0.35));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
            } finally {
                g2.dispose();
            }
            super.paintComponent(g);
        }
    }

    @SuppressWarnings("serial")
    private static final class KeyPasswordField extends JPasswordField {
        private final String placeholder;
        KeyPasswordField(String placeholder) {
            this.placeholder = placeholder;
            setOpaque(false);
            setEchoChar('\u2022');
            setForeground(Theme.TEXT);
            setCaretColor(Theme.TEXT);
            setFont(Fnt.get(Font.PLAIN, 12.5f));
            setBorder(new EmptyBorder(8, 12, 8, 6));
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            if (getPassword().length == 0) {
                Graphics2D g2 = (Graphics2D) g.create();
                try {
                    g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                    g2.setFont(getFont());
                    g2.setColor(Theme.TEXT3);
                    FontMetrics fm = g2.getFontMetrics();
                    int y = (getHeight() + fm.getAscent() - fm.getDescent()) / 2;
                    g2.drawString(placeholder, 12, y);
                } finally {
                    g2.dispose();
                }
            }
        }
    }

    @SuppressWarnings("serial")
    private static final class EyeButton extends JButton {
        private boolean shown = false;
        EyeButton(KeyPasswordField target) {
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setOpaque(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setPreferredSize(new Dimension(36, 36));
            setToolTipText("Show/Hide key");
            addActionListener(e -> {
                shown = !shown;
                target.setEchoChar(shown ? (char) 0 : '\u2022');
                repaint();
            });
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                float cx = w / 2f, cy = h / 2f;
                boolean hover = getModel().isRollover();
                g2.setColor(shown ? new Color(0xC6CBFF) : (hover ? Theme.TEXT : Theme.TEXT2));
                g2.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                Path2D eye = new Path2D.Float();
                eye.moveTo(cx - 7.5f, cy);
                eye.quadTo(cx, cy - 5.5f, cx + 7.5f, cy);
                eye.quadTo(cx, cy + 5.5f, cx - 7.5f, cy);
                g2.draw(eye);
                g2.fill(new Ellipse2D.Float(cx - 2.2f, cy - 2.2f, 4.4f, 4.4f));
                if (!shown) {
                    g2.draw(new Line2D.Float(cx - 6.5f, cy + 5.5f, cx + 6.5f, cy - 5.5f));
                }
            } finally {
                g2.dispose();
            }
        }
    }

    @SuppressWarnings("serial")
    private static final class SmallButton extends JButton {
        SmallButton(String text) {
            super(text);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setOpaque(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setPreferredSize(new Dimension(62, 38));
            setMinimumSize(new Dimension(62, 38));
            setMaximumSize(new Dimension(62, 38));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                boolean hover = isEnabled() && getModel().isRollover();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 10, 10);
                g2.setColor(new Color(255, 255, 255, hover ? 22 : 12));
                g2.fill(rr);
                g2.setColor(new Color(255, 255, 255, hover ? 56 : 32));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
                g2.setFont(Fnt.get(Font.BOLD, 11.5f));
                g2.setColor(isEnabled() ? Theme.TEXT : Theme.TEXT3);
                FontMetrics fm = g2.getFontMetrics();
                String t = getText();
                g2.drawString(t, (w - fm.stringWidth(t)) / 2,
                        (h + fm.getAscent() - fm.getDescent()) / 2);
            } finally {
                g2.dispose();
            }
        }
    }

    /** Primary / secondary pill button. */
    @SuppressWarnings("serial")
    static final class SetupButton extends JButton {
        private final String title;
        private final boolean primary;

        SetupButton(String title, boolean primary) {
            this.title = title;
            this.primary = primary;
            setText("");
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setOpaque(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            int w = primary ? 160 : 96;
            setPreferredSize(new Dimension(w, 40));
            setMaximumSize(new Dimension(w, 40));
            getAccessibleContext().setAccessibleName(title);
        }

        @Override
        public void setEnabled(boolean b) {
            super.setEnabled(b);
            setCursor(Cursor.getPredefinedCursor(b ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
        }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                boolean en = isEnabled();
                boolean hover = en && getModel().isRollover();
                boolean press = en && getModel().isPressed();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);

                if (primary && en) {
                    Color c1 = hover ? Theme.ACCENT_BLUE : Theme.CTA_START;
                    Color c2 = hover ? Theme.ACCENT_INDIGO : Theme.CTA_END;
                    g2.setPaint(new LinearGradientPaint(0, 0, w, h, new float[]{0f, 1f}, new Color[]{c1, c2}));
                    g2.fill(rr);
                    if (hover) {
                        g2.setColor(Theme.alpha(Theme.ACTIVE_TINT, 0.45));
                        g2.setStroke(new BasicStroke(1f));
                        g2.draw(rr);
                    }
                } else {
                    g2.setColor(hover ? Theme.BORDER : Theme.ELEVATED);
                    g2.fill(rr);
                    g2.setColor(hover ? Theme.BORDER_HOVER : Theme.BORDER);
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(rr);
                }
                if (press) {
                    g2.setColor(new Color(0, 0, 0, 40));
                    g2.fill(rr);
                }
                g2.setFont(Fnt.get(Font.BOLD, 12.5f));
                g2.setColor(primary && en ? Theme.CTA_TEXT : (en ? Theme.BTN_SEC_TEXT : Theme.TEXT3));
                FontMetrics fm = g2.getFontMetrics();
                int tx = (w - fm.stringWidth(title)) / 2;
                int ty = (h + fm.getAscent() - fm.getDescent()) / 2;
                g2.drawString(title, tx, ty);
            } finally {
                g2.dispose();
            }
        }
    }

    /** Paints the aurora backdrop, liquid-glass card, and supports window dragging. */
    @SuppressWarnings("serial")
    private final class SetupPanel extends JPanel {
        private Point dragStart;
        SetupPanel() {
            setOpaque(true);
            setBackground(Theme.BG);
            MouseAdapter dragger = new MouseAdapter() {
                @Override public void mousePressed(MouseEvent e) { dragStart = e.getPoint(); }
                @Override public void mouseDragged(MouseEvent e) {
                    if (dragStart == null) return;
                    Point p = SetupWindow.this.getLocation();
                    SetupWindow.this.setLocation(p.x + e.getX() - dragStart.x,
                                                 p.y + e.getY() - dragStart.y);
                }
            };
            addMouseListener(dragger);
            addMouseMotionListener(dragger);
        }

        @Override
        protected void paintComponent(Graphics g) {
            super.paintComponent(g);
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                g2.setColor(Theme.BG);
                g2.fillRect(0, 0, w, h);
                g2.setPaint(new RadialGradientPaint(
                        new Point2D.Float(w * 0.5f, h * 0.42f), Math.max(w, h) * 0.60f,
                        new float[]{0f, 0.55f, 1f},
                        new Color[]{new Color(0x101426), new Color(0x0B0E18), Theme.BG}));
                g2.fillRect(0, 0, w, h);

                RoundRectangle2D card = new RoundRectangle2D.Float(22.5f, 22.5f, w - 45f, h - 45f, 22, 22);
                g2.setColor(Theme.SURFACE);
                g2.fill(card);
                g2.setColor(Theme.BORDER);
                g2.setStroke(new BasicStroke(1f));
                g2.draw(card);
            } finally {
                g2.dispose();
            }
        }
    }
}

final class WakeWord {
    private static final Set<String> GREET = new HashSet<>(Arrays.asList(
        "hey", "hay", "hi", "hello", "okay", "ok", "yo", "hei", "heya", "a", "eh"));
    private static final Set<String> NAMES = new HashSet<>(Arrays.asList(
        "proton", "protons", "proton's", "protein", "protean", "protoin", "protan",
        "protun", "prouton", "protone", "brotan"));

    private static int lev(String a, String b) {
        int[] prev = new int[b.length() + 1], cur = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) prev[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            cur[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int c = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                cur[j] = Math.min(Math.min(cur[j - 1] + 1, prev[j] + 1), prev[j - 1] + c);
            }
            int[] t = prev; prev = cur; cur = t;
        }
        return prev[b.length()];
    }
    private static boolean near(String w) {
        return NAMES.contains(w) || lev(w, "proton") <= 1;
    }

    /** Returns the words spoken AFTER "hey proton" (possibly ""), or null if no wake phrase. */
    static String match(String text) {
        if (text == null) return null;
        String t = text.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9' ]", " ")
                       .replaceAll("\\s+", " ").trim();
        if (t.isEmpty()) return null;
        String[] w = t.split(" ");
        int lim = Math.min(w.length, 3);
        for (int i = 0; i < lim; i++) {
            if (!GREET.contains(w[i]) || i + 1 >= w.length) continue;
            int used = 0;
            if (near(w[i + 1])) used = 2;
            else if (w[i + 1].equals("pro") && i + 2 < w.length && w[i + 2].equals("ton")) used = 3;
            if (used == 0) continue;
            int from = i + used;
            StringBuilder b = new StringBuilder();
            for (int k = from; k < w.length; k++) { if (b.length() > 0) b.append(' '); b.append(w[k]); }
            return b.toString();
        }
        // bare "proton" / "proton?" on its own
        if (w.length <= 2 && near(w[0])) {
            StringBuilder b = new StringBuilder();
            for (int k = 1; k < w.length; k++) { if (b.length() > 0) b.append(' '); b.append(w[k]); }
            return b.toString();
        }
        return null;
    }
}

final class NoiseSuppressor {
    /** 0 = off, 1 = normal, 2 = strong. Shared by every microphone path. */
    static volatile int level = 1;
    static { try { level = Math.max(0, Math.min(2, Prefs.getInt("noise", 1))); } catch (Throwable ignored) {} }

    /** Strong mode also asks for a little more energy before a sound counts as speech. */
    static double vadBoost() { return level >= 2 ? 1.6 : 1.0; }

    private final int N, H, BINS;
    private final float[] win, cosT, sinT;
    private final int[] rev;
    private final float[] re, im, noise, prevClean, gain, tmpGain;
    // minimum-statistics noise tracking (smoothed periodogram, sliding minimum over ~3 s)
    private static final int SUBS = 8, SUBLEN = 24;
    private static final float BIAS = 1.9f;
    private final float[] ps, curMin, initAvg;
    private final float[][] subMin;
    private int subCount = 0, subIdx = 0;
    private float[] inBuf;
    private int inLen = 0;
    private final float[] olap;
    private float[] fifo;
    private int fHead = 0, fLen = 0;
    private int frames = 0;
    private static final int INIT_FRAMES = 10;
    // high-pass biquad (direct form I)
    private final float b0, b1, b2, a1, a2;
    private float x1, x2, y1, y2;

    NoiseSuppressor(float sampleRate) {
        N = sampleRate >= 32000f ? 1024 : 512;
        H = N / 2;
        BINS = N / 2 + 1;
        win = new float[N];
        for (int i = 0; i < N; i++) win[i] = (float) Math.sqrt(0.5 - 0.5 * Math.cos(2 * Math.PI * i / N));   // sqrt-Hann
        cosT = new float[N / 2]; sinT = new float[N / 2];
        for (int k = 0; k < N / 2; k++) { cosT[k] = (float) Math.cos(2 * Math.PI * k / N); sinT[k] = (float) Math.sin(2 * Math.PI * k / N); }
        rev = new int[N];
        int bits = Integer.numberOfTrailingZeros(N);
        for (int i = 0; i < N; i++) rev[i] = Integer.reverse(i) >>> (32 - bits);
        re = new float[N]; im = new float[N];
        noise = new float[BINS]; prevClean = new float[BINS]; gain = new float[BINS]; tmpGain = new float[BINS];
        ps = new float[BINS]; curMin = new float[BINS]; initAvg = new float[BINS];
        subMin = new float[SUBS][BINS];
        inBuf = new float[N + 8192];
        olap = new float[N];
        fifo = new float[N * 4 + 8192];
        fLen = N;   // constant N-sample delay: output length always equals input length
        double w0 = 2 * Math.PI * 90.0 / sampleRate, cs = Math.cos(w0), al = Math.sin(w0) / (2 * 0.7071);
        double a0 = 1 + al;
        b0 = (float) ((1 + cs) / 2 / a0); b1 = (float) (-(1 + cs) / a0); b2 = b0;
        a1 = (float) (-2 * cs / a0); a2 = (float) ((1 - al) / a0);
    }

    /** Cleans 16-bit little-endian mono PCM in place. */
    void processInPlace(byte[] buf, int nBytes) {
        int ns = nBytes / 2;
        if (inLen + ns > inBuf.length) inBuf = java.util.Arrays.copyOf(inBuf, inLen + ns + 4096);
        for (int i = 0; i < ns; i++) {
            short v = (short) ((buf[i * 2 + 1] << 8) | (buf[i * 2] & 0xFF));
            float x = v / 32768f;
            float y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x; y2 = y1; y1 = y;
            inBuf[inLen++] = y;
        }
        while (inLen >= N) {
            frame();
            System.arraycopy(inBuf, H, inBuf, 0, inLen - H);
            inLen -= H;
        }
        for (int i = 0; i < ns; i++) {
            float y = fLen > 0 ? fifo[fHead++] : 0f;
            if (fLen > 0) fLen--;
            if (y > 1f) y = 1f; else if (y < -1f) y = -1f;
            int o = Math.round(y * 32767f);
            buf[i * 2] = (byte) (o & 0xFF);
            buf[i * 2 + 1] = (byte) ((o >> 8) & 0xFF);
        }
        if (fLen == 0) fHead = 0;
    }

    private void frame() {
        final int lvl = level;
        final float floor = lvl >= 2 ? 0.05f : 0.18f;
        final float over  = lvl >= 2 ? 1.8f  : 1.3f;
        final float alpha = lvl >= 2 ? 0.94f : 0.90f;

        for (int i = 0; i < N; i++) { re[i] = inBuf[i] * win[i]; im[i] = 0f; }
        fft(false);

        boolean init = frames < INIT_FRAMES;
        for (int k = 0; k < BINS; k++) {
            float p = re[k] * re[k] + im[k] * im[k];
            float nz;
            if (init) {
                initAvg[k] = (initAvg[k] * frames + p) / (frames + 1);
                ps[k] = initAvg[k];
                nz = initAvg[k];
                noise[k] = nz;
            } else {
                if (frames == INIT_FRAMES) {                       // hand over from the start-up average
                    curMin[k] = initAvg[k] / BIAS;
                    for (int u = 0; u < SUBS; u++) subMin[u][k] = initAvg[k] / BIAS;
                }
                ps[k] = 0.88f * ps[k] + 0.12f * p;
                if (ps[k] < curMin[k]) curMin[k] = ps[k];
                float m = curMin[k];
                for (int u = 0; u < SUBS; u++) if (subMin[u][k] < m) m = subMin[u][k];
                nz = BIAS * m;
                noise[k] = nz;
            }
            float nn = nz * over + 1e-12f;
            float gamma = p / nn;
            float xi = alpha * (prevClean[k] / nn) + (1f - alpha) * Math.max(gamma - 1f, 0f);
            float g = xi / (1f + xi);
            gain[k] = init ? floor : Math.max(g, floor);
        }
        if (!init && ++subCount >= SUBLEN) {                        // close a sub-window
            subCount = 0;
            for (int k = 0; k < BINS; k++) { subMin[subIdx][k] = curMin[k]; curMin[k] = ps[k]; }
            subIdx = (subIdx + 1) % SUBS;
        }
        frames++;
        // smooth across frequency (kills "musical noise" speckles)
        tmpGain[0] = gain[0]; tmpGain[BINS - 1] = gain[BINS - 1];
        for (int k = 1; k < BINS - 1; k++) tmpGain[k] = 0.25f * gain[k - 1] + 0.5f * gain[k] + 0.25f * gain[k + 1];
        for (int k = 0; k < BINS; k++) {
            float g = tmpGain[k];
            float p = re[k] * re[k] + im[k] * im[k];
            prevClean[k] = g * g * p;
            re[k] *= g; im[k] *= g;
            if (k > 0 && k < N / 2) { re[N - k] *= g; im[N - k] *= g; }
        }
        fft(true);
        for (int i = 0; i < N; i++) olap[i] += re[i] * win[i];
        // first H samples are complete
        if (fHead + fLen + H > fifo.length) {
            if (fHead > 0) { System.arraycopy(fifo, fHead, fifo, 0, fLen); fHead = 0; }
            if (fLen + H > fifo.length) fifo = java.util.Arrays.copyOf(fifo, fLen + H + 8192);
        }
        System.arraycopy(olap, 0, fifo, fHead + fLen, H);
        fLen += H;
        System.arraycopy(olap, H, olap, 0, N - H);
        java.util.Arrays.fill(olap, N - H, N, 0f);
    }

    private void fft(boolean inverse) {
        final int n = N;
        for (int i = 0; i < n; i++) {
            int j = rev[i];
            if (j > i) { float t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
        }
        for (int len = 2; len <= n; len <<= 1) {
            int half = len >> 1, step = n / len;
            for (int i = 0; i < n; i += len) {
                for (int j = 0; j < half; j++) {
                    float wr = cosT[j * step], wi = inverse ? sinT[j * step] : -sinT[j * step];
                    int a = i + j, b = a + half;
                    float tr = re[b] * wr - im[b] * wi, ti = re[b] * wi + im[b] * wr;
                    re[b] = re[a] - tr; im[b] = im[a] - ti;
                    re[a] += tr; im[a] += ti;
                }
            }
        }
        if (inverse) { float s = 1f / n; for (int i = 0; i < n; i++) { re[i] *= s; im[i] *= s; } }
    }
}

class WakeListener extends Thread {
    interface Cb {
        boolean canListen();            // false while the main mic / speech / task owns audio
        void onWake(String remainder);  // called off-EDT
    }
    private final Brain brain;
    private final Cb cb;
    private volatile boolean alive = true;
    private volatile TargetDataLine line;
    private volatile float sr = 16000f;
    private volatile NoiseSuppressor ns;

    WakeListener(Brain b, Cb c) {
        brain = b; cb = c;
        setDaemon(true);
        setName("proton-wake");
    }

    void shutdownListener() {
        alive = false;
        closeLine();
        interrupt();
    }

    private void closeLine() {
        TargetDataLine l = line;
        line = null;
        if (l != null) {
            try { l.stop(); } catch (Exception ignored) {}
            try { l.close(); } catch (Exception ignored) {}
        }
    }

    /** Free the microphone immediately (e.g. a global hotkey just woke Siri). */
    void releaseMic() { closeLine(); }

    private boolean openLine() {
        try {
            AudioFormat fmt = new AudioFormat(16000f, 16, 1, true, false);
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, fmt);
            if (!AudioSystem.isLineSupported(info)) {
                fmt = new AudioFormat(44100f, 16, 1, true, false);
                info = new DataLine.Info(TargetDataLine.class, fmt);
            }
            if (!AudioSystem.isLineSupported(info)) return false;
            TargetDataLine l = (TargetDataLine) AudioSystem.getLine(info);
            l.open(fmt, 8192);
            l.start();
            sr = fmt.getSampleRate();
            ns = new NoiseSuppressor(sr);
            line = l;
            return true;
        } catch (Throwable t) { return false; }
    }

    public void run() {
        byte[] buf = new byte[2048];
        ArrayDeque<byte[]> pre = new ArrayDeque<>();
        ByteArrayOutputStream seg = new ByteArrayOutputStream();
        boolean inSpeech = false;
        double noise = 0.006, loudMs = 0, quietMs = 0, segMs = 0;
        while (alive) {
            try {
                if (!brain.hasGoogle() || !cb.canListen()) {
                    if (line != null) closeLine();
                    inSpeech = false; loudMs = 0; quietMs = 0; segMs = 0;
                    pre.clear(); seg.reset();
                    Thread.sleep(300);
                    continue;
                }
                TargetDataLine l = line;
                if (l == null) {
                    if (!openLine()) { Thread.sleep(3000); continue; }
                    l = line;
                    if (l == null) continue;
                }
                int n = l.read(buf, 0, buf.length);
                if (n <= 0) continue;
                NoiseSuppressor nsp = ns;
                if (NoiseSuppressor.level > 0 && nsp != null) nsp.processInPlace(buf, n & ~1);   // noise cancellation
                double sum = 0;
                int count = n / 2;
                for (int i = 0; i < count; i++) {
                    short v = (short) ((buf[i * 2 + 1] << 8) | (buf[i * 2] & 0xFF));
                    double f = v / 32768.0;
                    sum += f * f;
                }
                double rms = Math.sqrt(sum / Math.max(1, count));
                double chunkMs = n * 1000.0 / (sr * 2);
                double thr = Math.max(0.015, Math.min(0.06, noise * 3.0)) * NoiseSuppressor.vadBoost();

                if (!inSpeech) {
                    pre.addLast(Arrays.copyOf(buf, n));
                    while (pre.size() > 8) pre.removeFirst();
                    if (rms > thr) {
                        loudMs += chunkMs;
                        if (loudMs >= 120) {
                            inSpeech = true;
                            seg.reset();
                            for (byte[] c : pre) seg.write(c, 0, c.length);
                            segMs = 0; quietMs = 0;
                        }
                    } else {
                        loudMs = 0;
                        noise = Math.min(0.02, noise * 0.95 + rms * 0.05);
                    }
                } else {
                    seg.write(buf, 0, n);
                    segMs += chunkMs;
                    if (rms > thr * 0.7) quietMs = 0; else quietMs += chunkMs;
                    if (quietMs > 700 || segMs > 5000) {
                        inSpeech = false; loudMs = 0; pre.clear();
                        byte[] pcm = seg.toByteArray();
                        seg.reset();
                        double voiced = segMs - quietMs;
                        segMs = 0; quietMs = 0;
                        if (voiced >= 350 && cb.canListen()) {
                            String text = null;
                            try { text = brain.transcribeWake(Brain.toWav(pcm, (int) sr)); }
                            catch (Throwable ignored) {}
                            try { l.flush(); } catch (Throwable ignored) {}
                            String rem = WakeWord.match(text);
                            if (rem != null) {
                                closeLine();          // free the mic for the main listener
                                cb.onWake(rem);
                                Thread.sleep(2500);   // let the UI take over before re-arming
                            }
                        }
                    }
                }
            } catch (InterruptedException ie) {
                break;
            } catch (Throwable t) {
                closeLine();
                try { Thread.sleep(2000); } catch (InterruptedException ie) { break; }
            }
        }
        closeLine();
    }
}

final class WHotkey extends Thread {

    interface Cb {
        boolean armed();
        void triggered();
    }

    private static final long HOLD_MS = 800L;

    private final Cb cb;
    private volatile boolean alive = true;
    private volatile Process proc;
    private volatile Thread reader;

    WHotkey(Cb cb) {
        this.cb = cb;
        setDaemon(true);
        setName("proton-whotkey");
    }

    void shutdownHotkey() {
        alive = false;
        killProc();
        interrupt();
    }

    private void killProc() {
        Process p = proc;
        proc = null;
        if (p != null) { try { p.destroy(); } catch (Throwable ignored) {} }
        Thread r = reader;
        reader = null;
        if (r != null && r != Thread.currentThread()) {
            try { r.join(300); } catch (InterruptedException ignored) {}
        }
    }

    public void run() {
        while (alive) {
            try {
                Process p = proc;
                if (p != null && !p.isAlive()) killProc();
                if (proc == null) startHelper();
                Thread.sleep(1000);
            } catch (InterruptedException ie) {
                break;
            } catch (Throwable t) {
                killProc();
                try { Thread.sleep(1500); } catch (InterruptedException ie) { break; }
            }
        }
        killProc();
    }

    private void startHelper() {
        try {
            String enc = Base64.getEncoder().encodeToString(
                    script().getBytes(StandardCharsets.UTF_16LE));
            ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile",
                    "-NonInteractive", "-WindowStyle", "Hidden",
                    "-ExecutionPolicy", "Bypass", "-EncodedCommand", enc);
            pb.redirectErrorStream(true);
            final Process p = pb.start();
            proc = p;
            Thread r = new Thread(() -> {
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while (alive && proc == p && (line = br.readLine()) != null) {
                        if (line.trim().equals("WAKE") && cb.armed()) cb.triggered();
                    }
                } catch (Throwable ignored) {}
            }, "proton-whotkey-reader");
            r.setDaemon(true);
            reader = r;
            r.start();
        } catch (Throwable t) {
            killProc();
        }
    }

    private static String script() {
        return "$ErrorActionPreference='SilentlyContinue'\n"
            + "Add-Type -TypeDefinition 'using System; using System.Runtime.InteropServices; "
            + "public class ProtonWKey { [DllImport(\"user32.dll\")] public static extern short "
            + "GetAsyncKeyState(int vKey); }'\n"
            + "$parentPid = " + ProcessHandle.current().pid() + "\n"
            + "$tick = 0\n"
            + "$down = ([ProtonWKey]::GetAsyncKeyState(0x57) -band 0x8000) -ne 0\n"
            + "$held = 0\n"
            + "$latched = $down\n"
            + "while ($true) {\n"
            + "  $down = ([ProtonWKey]::GetAsyncKeyState(0x57) -band 0x8000) -ne 0\n"
            + "  if ($down) {\n"
            + "    if (-not $latched) {\n"
            + "      $held += 200\n"
            + "      if ($held -ge " + HOLD_MS + ") {\n"
            + "        [Console]::Out.WriteLine('WAKE')\n"
            + "        [Console]::Out.Flush()\n"
            + "        $latched = $true\n"
            + "      }\n"
            + "    }\n"
            + "  } else {\n"
            + "    $held = 0\n"
            + "    $latched = $false\n"
            + "  }\n"
            + "  $tick++\n"
            + "  if ($tick -ge 25) {\n"
            + "    $tick = 0\n"
            + "    try { [void][System.Diagnostics.Process]::GetProcessById($parentPid) } catch { break }\n"
            + "  }\n"
            + "  Start-Sleep -Milliseconds 200\n"
            + "}\n";
    }
}

final class WarmWinTts implements Brain.WarmTtsHandle {
    private volatile boolean alive = true;
    private volatile Process proc;
    private volatile BufferedWriter stdinWriter;
    private volatile Thread reader;

    private final Object procLock = new Object();
    private final Object speechLock = new Object();
    private final Object waitLock = new Object();

    private volatile boolean startedSignal = false;
    private volatile boolean doneSignal = false;
    private volatile boolean cancelled = false;

    @Override public void warmUpAsync() {
        if (!Brain.isWin() || !alive) return;
        Thread t = new Thread(this::ensureStarted, "proton-win-tts-warm");
        t.setDaemon(true);
        t.start();
    }

    @Override public boolean speak(String text, Runnable onAudioStart) {
        if (!Brain.isWin() || !alive || text == null || text.trim().isEmpty()) return false;
        synchronized (speechLock) {
            if (!alive) return false;
            if (!ensureStarted()) return false;
            synchronized (waitLock) {
                cancelled = false;
                startedSignal = false;
                doneSignal = false;
            }
            String b64 = Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
            if (!sendLine("SAY:" + b64)) {
                killProc();
                if (!ensureStarted() || !sendLine("SAY:" + b64)) return false;
            }

            long startDeadline = System.currentTimeMillis() + 10000L;
            synchronized (waitLock) {
                while (!startedSignal && !doneSignal && !cancelled && alive) {
                    Process p = proc;
                    if (p == null || !p.isAlive()) break;
                    long rem = startDeadline - System.currentTimeMillis();
                    if (rem <= 0) break;
                    try { waitLock.wait(Math.min(100L, rem)); }
                    catch (InterruptedException ie) { cancelled = true; break; }
                }
            }
            if (cancelled || !alive) return true;
            if (onAudioStart != null) {
                try { onAudioStart.run(); } catch (Throwable ignored) {}
            }
            long doneDeadline = System.currentTimeMillis() + 120000L;
            synchronized (waitLock) {
                while (!doneSignal && !cancelled && alive) {
                    Process p = proc;
                    if (p == null || !p.isAlive()) break;
                    long rem = doneDeadline - System.currentTimeMillis();
                    if (rem <= 0) break;
                    try { waitLock.wait(Math.min(200L, rem)); }
                    catch (InterruptedException ie) { cancelled = true; break; }
                }
            }
            return startedSignal || doneSignal || cancelled;
        }
    }

    @Override public void stop() {
        synchronized (waitLock) {
            cancelled = true;
            waitLock.notifyAll();
        }
        sendLine("STOP");
    }

    @Override public void shutdown() {
        alive = false;
        synchronized (waitLock) {
            cancelled = true;
            waitLock.notifyAll();
        }
        sendLine("EXIT");
        Process p = proc;
        if (p != null) {
            try { p.waitFor(300, TimeUnit.MILLISECONDS); } catch (InterruptedException ignored) {}
        }
        killProc();
    }

    private boolean ensureStarted() {
        synchronized (procLock) {
            if (!alive) return false;
            Process cur = proc;
            if (cur != null && cur.isAlive() && stdinWriter != null) return true;
            killProc();
            try {
                String enc = Base64.getEncoder().encodeToString(
                        script().getBytes(StandardCharsets.UTF_16LE));
                ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile",
                        "-NonInteractive", "-WindowStyle", "Hidden",
                        "-ExecutionPolicy", "Bypass", "-EncodedCommand", enc);
                pb.redirectErrorStream(true);
                final Process p = pb.start();
                final BufferedWriter bw = new BufferedWriter(
                        new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
                proc = p;
                stdinWriter = bw;
                Thread r = new Thread(() -> {
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while (alive && proc == p && (line = br.readLine()) != null) {
                            String cmd = line.trim();
                            if ("START".equals(cmd)) {
                                synchronized (waitLock) {
                                    startedSignal = true;
                                    waitLock.notifyAll();
                                }
                            } else if ("DONE".equals(cmd)) {
                                synchronized (waitLock) {
                                    doneSignal = true;
                                    waitLock.notifyAll();
                                }
                            }
                        }
                    } catch (Throwable ignored) {
                    } finally {
                        synchronized (waitLock) {
                            if (proc == p) proc = null;
                            waitLock.notifyAll();
                        }
                    }
                }, "proton-win-tts-reader");
                r.setDaemon(true);
                reader = r;
                r.start();
                return true;
            } catch (Throwable t) {
                killProc();
                return false;
            }
        }
    }

    private boolean sendLine(String cmd) {
        BufferedWriter bw = stdinWriter;
        Process p = proc;
        if (bw == null || p == null || !p.isAlive()) return false;
        try {
            synchronized (bw) {
                bw.write(cmd);
                bw.newLine();
                bw.flush();
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private void killProc() {
        BufferedWriter bw = stdinWriter;
        stdinWriter = null;
        if (bw != null) { try { bw.close(); } catch (Throwable ignored) {} }
        Process p = proc;
        proc = null;
        if (p != null) { try { p.destroy(); } catch (Throwable ignored) {} }
        Thread r = reader;
        reader = null;
        if (r != null && r != Thread.currentThread()) {
            try { r.join(250); } catch (InterruptedException ignored) {}
        }
    }

    private static String script() {
        return "$ErrorActionPreference='SilentlyContinue'\n"
            + "Add-Type -AssemblyName System.Speech\n"
            + "Add-Type -ReferencedAssemblies System.Speech -TypeDefinition @\"\n"
            + "using System;\n"
            + "using System.Speech.Synthesis;\n"
            + "using System.Text;\n"
            + "public class ProtonWinTts {\n"
            + "    public static void Run() {\n"
            + "        Console.InputEncoding = Encoding.UTF8;\n"
            + "        Console.OutputEncoding = Encoding.UTF8;\n"
            + "        using (var synth = new SpeechSynthesizer()) {\n"
            + "            try { synth.SelectVoiceByHints(VoiceGender.Male, VoiceAge.Adult); } catch {}\n"
            + "            synth.Volume = 100;\n"
            + "            synth.Rate = 1;\n"
            + "            var stateLock = new object();\n"
            + "            var outLock = new object();\n"
            + "            Prompt currentPrompt = null;\n"
            + "            Prompt cancelledPrompt = null;\n"
            + "            synth.SpeakCompleted += (s, e) => {\n"
            + "                lock (stateLock) {\n"
            + "                    if (e.Prompt == cancelledPrompt) return;\n"
            + "                    if (e.Prompt == currentPrompt) currentPrompt = null;\n"
            + "                }\n"
            + "                lock (outLock) {\n"
            + "                    Console.WriteLine(\"DONE\");\n"
            + "                    Console.Out.Flush();\n"
            + "                }\n"
            + "            };\n"
            + "            string line;\n"
            + "            while ((line = Console.In.ReadLine()) != null) {\n"
            + "                if (line.StartsWith(\"SAY:\")) {\n"
            + "                    lock (stateLock) {\n"
            + "                        cancelledPrompt = currentPrompt;\n"
            + "                        currentPrompt = null;\n"
            + "                    }\n"
            + "                    synth.SpeakAsyncCancelAll();\n"
            + "                    string text = Encoding.UTF8.GetString(Convert.FromBase64String(line.Substring(4)));\n"
            + "                    lock (outLock) {\n"
            + "                        Console.WriteLine(\"START\");\n"
            + "                        Console.Out.Flush();\n"
            + "                    }\n"
            + "                    lock (stateLock) {\n"
            + "                        currentPrompt = synth.SpeakAsync(text);\n"
            + "                    }\n"
            + "                } else if (line == \"STOP\") {\n"
            + "                    synth.SpeakAsyncCancelAll();\n"
            + "                } else if (line == \"EXIT\") {\n"
            + "                    lock (stateLock) {\n"
            + "                        cancelledPrompt = currentPrompt;\n"
            + "                        currentPrompt = null;\n"
            + "                    }\n"
            + "                    synth.SpeakAsyncCancelAll();\n"
            + "                    break;\n"
            + "                }\n"
            + "            }\n"
            + "        }\n"
            + "    }\n"
            + "}\n"
            + "\"@\n"
            + "[ProtonWinTts]::Run()\n";
    }
}

interface MicListener {
    void onSpeechEnd(MicCapture src);   // user spoke and then went quiet
    void onNoSpeech(MicCapture src);    // nothing heard for a long time
    void onFail(MicCapture src);        // microphone problem
}

class MicCapture extends Thread {
    static final long SILENCE_MS    = 950;    // quiet time that ends an utterance
    static final long MIN_SPEECH_MS = 160;    // shorter blips are treated as noise
    static final long NO_SPEECH_MS  = 9000;   // give up if nobody talks
    static final long MAX_TOTAL_MS  = 40000;  // hard cap

    private final S s;
    private final MicListener listener;
    private volatile boolean running = true;
    private TargetDataLine line;
    private final ByteArrayOutputStream rec = new ByteArrayOutputStream();
    private volatile AudioFormat fmt;

    private volatile boolean heardSpeech = false;
    private volatile int speechStartByte = 0;
    private volatile double maxRms = 0;

    MicCapture(S s, MicListener listener) {
        this.s = s;
        this.listener = listener;
        setDaemon(true);
        setName("proton-mic");
    }

    private static double thr(double noise) {
        return Math.max(0.012, Math.min(0.06, noise * 3.0)) * NoiseSuppressor.vadBoost();
    }

    public void run() {
        try {
            fmt = new AudioFormat(16000f, 16, 1, true, false);
            DataLine.Info info = new DataLine.Info(TargetDataLine.class, fmt);
            if (!AudioSystem.isLineSupported(info)) {
                fmt = new AudioFormat(44100f, 16, 1, true, false);
                info = new DataLine.Info(TargetDataLine.class, fmt);
            }
            if (!AudioSystem.isLineSupported(info)) {
                running = false;
                listener.onFail(this);
                return;
            }
            line = (TargetDataLine) AudioSystem.getLine(info);
            line.open(fmt, 8192);
            line.start();
            s.micLive = true;
            s.micHeard = false;

            final double sr = fmt.getSampleRate();
            final int preRoll = ((int) (sr * 2 * 0.45)) & ~1;
            byte[] buf = new byte[2048];
            final NoiseSuppressor nsp = new NoiseSuppressor((float) sr);   // noise cancellation (see Settings)

            long t0 = System.currentTimeMillis();
            double noise = 0.006, threshold = 0.015;
            double calibMs = 0, calibSum = 0;
            double loudMs = 0;
            int loudStart = 0;
            long speechStartMs = 0, lastVoiceMs = 0;

            while (running) {
                int n = line.read(buf, 0, buf.length);
                if (n <= 0) continue;
                if (NoiseSuppressor.level > 0) nsp.processInPlace(buf, n & ~1);   // cleaned audio feeds BOTH the VAD and Whisper
                int before;
                synchronized (rec) { before = rec.size(); rec.write(buf, 0, n); }

                int count = n / 2;
                double sum = 0;
                for (int i = 0; i < count; i++) {
                    int idx = i * 2;
                    int lo = buf[idx] & 0xFF;
                    int hi = buf[idx + 1];
                    short v = (short) ((hi << 8) | lo);
                    double f = v / 32768.0;
                    sum += f * f;
                }
                double rms = Math.sqrt(sum / Math.max(1, count));
                if (rms > maxRms) maxRms = rms;
                double boosted = Math.max(0, rms - 0.002) * 15.0;
                float lvl = (float) Math.min(1.0, boosted);
                s.liveLevel = lvl;
                if (lvl > 0.03f) s.micLastData = System.currentTimeMillis();

                long now = System.currentTimeMillis();
                double chunkMs = n * 1000.0 / (sr * 2);

                if (calibMs < 300) {
                    // measure ambient noise first
                    calibSum += rms * chunkMs;
                    calibMs += chunkMs;
                    if (calibMs >= 300) {
                        noise = Math.min(0.02, calibSum / calibMs);
                        threshold = thr(noise);
                    }
                } else if (!heardSpeech) {
                    if (rms > threshold) {
                        if (loudMs == 0) loudStart = before;
                        loudMs += chunkMs;
                        if (loudMs >= 120) {
                            heardSpeech = true;
                            s.micHeard = true;
                            speechStartMs = now;
                            lastVoiceMs = now;
                            speechStartByte = Math.max(0, loudStart - preRoll) & ~1;
                        }
                    } else {
                        loudMs = 0;
                        noise = noise * 0.95 + rms * 0.05;
                        threshold = thr(noise);
                    }
                    if (!heardSpeech && now - t0 > NO_SPEECH_MS) {
                        running = false;
                        listener.onNoSpeech(this);
                        break;
                    }
                } else {
                    if (rms > threshold * 0.7) lastVoiceMs = now;
                    long quiet = now - lastVoiceMs;
                    if (quiet > SILENCE_MS) {
                        if (lastVoiceMs - speechStartMs >= MIN_SPEECH_MS) {
                            running = false;
                            listener.onSpeechEnd(this);
                            break;
                        }
                        // just a click / cough -- keep waiting for real speech
                        heardSpeech = false;
                        s.micHeard = false;
                        loudMs = 0;
                    } else if (now - t0 > MAX_TOTAL_MS) {
                        running = false;
                        listener.onSpeechEnd(this);
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            if (running) {
                running = false;
                listener.onFail(this);
            }
        } finally {
            s.micLive = false;
            if (line != null) {
                try { line.stop();  } catch (Exception ignored) {}
                try { line.close(); } catch (Exception ignored) {}
            }
        }
    }

    /** Stops recording and returns a WAV of the spoken part, or null if nothing was said. */
    byte[] stopAndGetAudio() {
        running = false;
        if (line != null) try { line.stop(); } catch (Exception ignored) {}
        try { join(800); } catch (InterruptedException ignored) {}
        byte[] pcm;
        synchronized (rec) { pcm = rec.toByteArray(); }
        int start = 0;
        if (heardSpeech) start = Math.min(speechStartByte, pcm.length) & ~1;
        else if (maxRms < 0.008) return null;
        if (pcm.length - start < 6400) return null;
        try {
            float sr = fmt != null ? fmt.getSampleRate() : 16000f;
            byte[] cut = Arrays.copyOfRange(pcm, start, pcm.length);
            return Brain.toWav(cut, (int) sr);
        } catch (Throwable t) { return null; }
    }

    void stopCapture() {
        running = false;
        if (line != null) try { line.stop(); } catch (Exception ignored) {}
    }
}

@SuppressWarnings("serial")
class GlassOverlay extends JPanel {
    private final S s;
    private String tip;
    private int tipX, tipY;
    GlassOverlay(S s) { this.s = s; setOpaque(false); setLayout(null); }
    public boolean contains(int x, int y) { return false; }
    void showTip(String text, int x, int y) {
        if (tip != null && tip.equals(text) && x == tipX && y == tipY) return;
        tip = text; tipX = x; tipY = y;
        repaint();
    }
    void hideTip() { if (tip != null) { tip = null; repaint(); } }
    protected void paintComponent(Graphics g) {
        boolean showDrop = (s != null && s.dropOverlayActive);
        boolean showVersion = (s == null) || !s.companionMode;
        if (tip == null && !showVersion && !showDrop) return;
        Graphics2D g2 = UiKit.aa(g);

        if (showDrop && getWidth() > 80 && getHeight() > 80) {
            int w = getWidth(), h = getHeight();
            RoundRectangle2D outer = new RoundRectangle2D.Float(10f, 10f, w - 20f, h - 20f, 20f, 20f);
            g2.setColor(Theme.alpha(Theme.BG, 0.88));
            g2.fill(outer);
            RoundRectangle2D inner = new RoundRectangle2D.Float(22f, 22f, w - 44f, h - 44f, 16f, 16f);
            g2.setPaint(new GradientPaint(22f, 22f, Theme.ACCENT, w - 22f, h - 22f, Theme.ACCENT_INDIGO));
            g2.setStroke(new BasicStroke(2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND,
                    0f, new float[]{8f, 6f}, 0f));
            g2.draw(inner);
            int cx = w / 2, cy = h / 2;
            g2.setPaint(new GradientPaint(cx - 120f, cy - 28f, Theme.ACCENT, cx + 120f, cy + 28f, Theme.ACCENT_INDIGO));
            g2.setStroke(new BasicStroke(2.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            RoundRectangle2D box = new RoundRectangle2D.Float(cx - 20f, cy - 48f, 40f, 34f, 10f, 10f);
            g2.draw(box);
            g2.draw(new Line2D.Double(cx, cy - 38, cx, cy - 24));
            g2.draw(new Line2D.Double(cx - 6, cy - 32, cx, cy - 38));
            g2.draw(new Line2D.Double(cx + 6, cy - 32, cx, cy - 38));

            g2.setFont(Fnt.get(Font.BOLD, 16f));
            FontMetrics fm = g2.getFontMetrics();
            String msg = "Drop files to attach or open in ProtonIDE";
            g2.setColor(new Color(0xF8FAFC));
            g2.drawString(msg, (w - fm.stringWidth(msg)) / 2, cy + 12);

            g2.setFont(Fnt.get(Font.PLAIN, 12f));
            FontMetrics sfm = g2.getFontMetrics();
            String sub = "Images (PNG, JPG, WebP, BMP) \u00B7 Code & Text files";
            g2.setColor(new Color(0x94A3B8));
            g2.drawString(sub, (w - sfm.stringWidth(sub)) / 2, cy + 34);
        }

        if (showVersion && getWidth() > 260 && getHeight() > 200) {
            g2.setFont(Fnt.get(Font.PLAIN, 11f));
            FontMetrics vfm = g2.getFontMetrics();
            String ver = AppState.APP_VERSION;
            int vx = getWidth() - 26 - vfm.stringWidth(ver);
            int vy = getHeight() - 15 - vfm.getDescent();
            g2.setColor(Theme.alpha(Theme.TEXT3, 0.78));
            g2.drawString(ver, vx, vy);
        }

        if (tip != null) {
            Font f = Fnt.get(Font.BOLD, 11.5f);
            g2.setFont(f);
            FontMetrics fm = g2.getFontMetrics();
            int padX = 10, padY = 6;
            int tw = fm.stringWidth(tip);
            int th = fm.getHeight();
            int w = tw + padX * 2, h = th + padY * 2;
            int x = tipX, y = tipY - h / 2;
            RoundRectangle2D rr = new RoundRectangle2D.Float(x, y, w, h, 8, 8);
            g2.setColor(Theme.ELEVATED);
            g2.fill(rr);
            g2.setColor(Theme.BORDER);
            g2.setStroke(new BasicStroke(1f));
            g2.draw(rr);
            g2.setColor(Theme.TEXT);
            g2.drawString(tip, x + padX, y + padY + fm.getAscent());
        }
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class DiagnosticsPopover extends JPanel {
    static final int CARD_W     = 390;
    static final int HEADER_H   = 38;
    static final int MAX_CARD_H = 340;
    static final int SH_X       = 10;
    static final int SH_TOP     = 6;
    static final int SH_BOT     = 14;

    private final JLabel titleLbl = new JLabel("S Y S T E M   H E A L T H");
    private final JLabel badgeLbl = new JLabel("0 tokens \u00B7 local");
    private final JPanel bodyCard;
    private final JPanel contentPanel;
    private final JScrollPane contentScroll;
    private Runnable onDismiss;
    private java.util.function.BiConsumer<SystemKit.ProcInfo, DiagnosticsData> onKillProc;
    private java.util.function.Consumer<DiagnosticsData> onUndoOrganize;
    private int cardHeight = 148;

    DiagnosticsPopover() {
        setOpaque(false);
        setLayout(new BorderLayout());
        setVisible(false);
        setBorder(new EmptyBorder(SH_TOP, SH_X, SH_BOT, SH_X));

        bodyCard = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 14f, 14f);
                g2.setColor(Theme.SURFACE);
                g2.fill(rr);
                g2.setColor(Theme.BORDER);
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
                g2.dispose();
            }
        };
        bodyCard.setOpaque(false);

        JPanel head = new JPanel(new BorderLayout(8, 0));
        head.setOpaque(false);
        head.setPreferredSize(new Dimension(CARD_W, HEADER_H));
        head.setBorder(new EmptyBorder(0, 14, 0, 10));

        titleLbl.setFont(Fnt.get(Font.BOLD, 10.5f));
        titleLbl.setForeground(Theme.TEXT);

        JPanel headLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 11));
        headLeft.setOpaque(false);
        headLeft.add(titleLbl);

        badgeLbl.setFont(Fnt.get(Font.BOLD, 9.5f));
        badgeLbl.setForeground(Theme.ACTIVE_TINT);
        badgeLbl.setHorizontalAlignment(SwingConstants.CENTER);
        badgeLbl.setBorder(new EmptyBorder(2, 10, 2, 10));
        JPanel badgePill = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);
                g2.setColor(Theme.alpha(Theme.ACCENT, 0.12));
                g2.fill(rr);
                g2.setColor(Theme.alpha(Theme.ACCENT, 0.32));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
                g2.dispose();
            }
        };
        badgePill.setOpaque(false);
        badgePill.add(badgeLbl, BorderLayout.CENTER);

        JComponent closeBtn = new JComponent() {
            private boolean hover = false;
            {
                setPreferredSize(new Dimension(24, 24));
                setMinimumSize(new Dimension(24, 24));
                setMaximumSize(new Dimension(24, 24));
                setOpaque(false);
                setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                setToolTipText("Close (Esc)");
                addMouseListener(new MouseAdapter() {
                    @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                    @Override public void mouseExited(MouseEvent e)  { hover = false; repaint(); }
                    @Override public void mouseClicked(MouseEvent e) {
                        if (SwingUtilities.isLeftMouseButton(e)) {
                            if (onDismiss != null) onDismiss.run();
                            else hidePopover();
                        }
                    }
                });
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                if (hover) {
                    g2.setColor(Theme.ELEVATED);
                    g2.fill(new RoundRectangle2D.Float(1f, 1f, w - 2f, h - 2f, 7f, 7f));
                }
                UiKit.paintCloseX(g2, w / 2f, h / 2f, 4.0f, hover ? Theme.TEXT : Theme.TEXT2, 1.5f);
                g2.dispose();
            }
        };

        JPanel headRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 7));
        headRight.setOpaque(false);
        headRight.add(badgePill);
        headRight.add(closeBtn);

        head.add(headLeft, BorderLayout.WEST);
        head.add(headRight, BorderLayout.EAST);

        JPanel divider = new JPanel() {
            @Override public Dimension getPreferredSize() { return new Dimension(CARD_W, 1); }
            @Override protected void paintComponent(Graphics g) {
                g.setColor(new Color(0x1E2233));
                g.fillRect(0, 0, getWidth(), 1);
            }
        };
        divider.setOpaque(false);

        JPanel topWrap = new JPanel(new BorderLayout());
        topWrap.setOpaque(false);
        topWrap.add(head, BorderLayout.CENTER);
        topWrap.add(divider, BorderLayout.SOUTH);

        class ScrollBody extends JPanel implements Scrollable {
            ScrollBody() {
                setOpaque(false);
                setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
                setBorder(new EmptyBorder(10, 14, 12, 14));
            }
            @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
            @Override public int getScrollableUnitIncrement(Rectangle vr, int o, int d) { return 16; }
            @Override public int getScrollableBlockIncrement(Rectangle vr, int o, int d) { return 48; }
            @Override public boolean getScrollableTracksViewportWidth() { return true; }
            @Override public boolean getScrollableTracksViewportHeight() { return false; }
        }
        contentPanel = new ScrollBody();

        contentScroll = new JScrollPane(contentPanel,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        contentScroll.setBorder(BorderFactory.createEmptyBorder());
        contentScroll.setViewportBorder(BorderFactory.createEmptyBorder());
        contentScroll.setOpaque(false);
        contentScroll.getViewport().setOpaque(false);
        contentScroll.getVerticalScrollBar().setUI(new ProtonIDE.DarkScrollBarUI(Theme.SURFACE));
        contentScroll.getVerticalScrollBar().setUnitIncrement(16);

        bodyCard.add(topWrap, BorderLayout.NORTH);
        bodyCard.add(contentScroll, BorderLayout.CENTER);
        add(bodyCard, BorderLayout.CENTER);
    }

    int getCardWidth() { return CARD_W; }
    int getCardHeight() { return cardHeight; }

    @Override protected void paintComponent(Graphics g) {
        badgeLbl.setForeground(Theme.ACTIVE_TINT);
        Graphics2D g2 = UiKit.aa(g);
        int cw = getWidth() - 2 * SH_X;
        int ch = getHeight() - SH_TOP - SH_BOT;
        if (cw > 0 && ch > 0) {
            int[] alphas = {42, 26, 14};
            int[] spreads = {6, 4, 2};
            for (int i = 0; i < spreads.length; i++) {
                int sp = spreads[i];
                g2.setColor(new Color(0, 0, 0, alphas[i]));
                g2.fill(new RoundRectangle2D.Float(
                        SH_X - sp / 2f, SH_TOP + sp * 0.5f,
                        cw + sp, ch + sp, 16f, 16f));
            }
        }
        g2.dispose();
        super.paintComponent(g);
    }

    private static Color meterColorFor(double pct, boolean warnWhenLow) {
        if (warnWhenLow) {
            if (pct <= 10.0) return Theme.ERR;
            if (pct <= 25.0) return new Color(0xFBBF24);
            return Theme.ACCENT;
        }
        if (pct > 90.0) return Theme.ERR;
        if (pct > 75.0) return new Color(0xFBBF24);
        return Theme.ACCENT;
    }

    private static JComponent makeMeterRow(String leftLabel, String rightLabel, double pct, boolean warnWhenLow) {
        JPanel p = new JPanel(new BorderLayout(0, 4)) {
            @Override public Dimension getMaximumSize() { return new Dimension(2000, 32); }
        };
        p.setOpaque(false);
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        p.setBorder(new EmptyBorder(0, 0, 7, 0));

        JPanel labels = new JPanel(new BorderLayout());
        labels.setOpaque(false);
        JLabel l = new JLabel(leftLabel);
        l.setFont(Fnt.get(Font.BOLD, 11.5f));
        l.setForeground(Theme.TEXT);
        l.setBorder(new EmptyBorder(0, 0, 0, 6));
        JLabel r = new JLabel(rightLabel);
        r.setFont(Fnt.get(Font.PLAIN, 11f));
        r.setForeground(Theme.TEXT2);
        r.setBorder(new EmptyBorder(0, 6, 0, 2));
        labels.add(l, BorderLayout.WEST);
        labels.add(r, BorderLayout.EAST);

        double clamped = Math.max(0.0, Math.min(100.0, pct));
        JComponent bar = new JComponent() {
            { setPreferredSize(new Dimension(100, 6)); setMinimumSize(new Dimension(40, 6)); }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                g2.setColor(new Color(0x1B1F30));
                g2.fill(new RoundRectangle2D.Float(0f, 0f, w, h, h, h));
                int fw = (int) Math.round(w * (clamped / 100.0));
                if (fw > 0) {
                    fw = Math.max(h, Math.min(w, fw));
                    g2.setColor(meterColorFor(clamped, warnWhenLow));
                    g2.fill(new RoundRectangle2D.Float(0f, 0f, fw, h, h, h));
                }
                g2.dispose();
            }
        };

        p.add(labels, BorderLayout.NORTH);
        p.add(bar, BorderLayout.SOUTH);
        return p;
    }

    private JPanel makeProcRow(SystemKit.ProcInfo proc, DiagnosticsData cur) {
        JPanel row = new JPanel(new BorderLayout(8, 0)) {
            private boolean h = false;
            {
                final JPanel self = this;
                addMouseListener(new MouseAdapter() {
                    @Override public void mouseEntered(MouseEvent e) { h = true; repaint(); }
                    @Override public void mouseExited(MouseEvent e) {
                        Point pt = SwingUtilities.convertPoint(e.getComponent(), e.getPoint(), self);
                        if (!self.contains(pt)) { h = false; repaint(); }
                    }
                });
            }
            @Override protected void paintComponent(Graphics g) {
                if (h) {
                    Graphics2D g2 = UiKit.aa(g);
                    g2.setColor(new Color(0x161926));
                    g2.fill(new RoundRectangle2D.Float(0f, 1f, getWidth(), getHeight() - 2f, 6f, 6f));
                    g2.dispose();
                }
            }
            @Override public Dimension getPreferredSize() { return new Dimension(CARD_W - 28, 30); }
            @Override public Dimension getMaximumSize() { return new Dimension(2000, 30); }
        };
        row.setOpaque(false);
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        row.setBorder(new EmptyBorder(0, 6, 0, 4));

        String pname = proc.name.length() > 22 ? proc.name.substring(0, 21) + "\u2026" : proc.name;
        JLabel nameLbl = new JLabel(pname);
        nameLbl.setFont(Fnt.get(Font.BOLD, 11.5f));
        nameLbl.setForeground(new Color(0xE2E8F0));
        nameLbl.setBorder(new EmptyBorder(0, 0, 0, 4));

        JLabel pidLbl = new JLabel("\u00B7 " + proc.pid);
        pidLbl.setFont(Fnt.get(Font.PLAIN, 10.5f));
        pidLbl.setForeground(Theme.TEXT3);
        pidLbl.setBorder(new EmptyBorder(0, 0, 0, 4));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 7));
        left.setOpaque(false);
        left.add(nameLbl);
        left.add(pidLbl);

        JLabel mbLbl = new JLabel(Math.round(proc.ramMb) + " MB");
        mbLbl.setFont(Fnt.get(Font.PLAIN, 11f));
        mbLbl.setForeground(Theme.TEXT2);
        mbLbl.setBorder(new EmptyBorder(0, 2, 0, 4));

        JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 5));
        right.setOpaque(false);
        right.add(mbLbl);

        if (proc.isProtected) {
            JLabel prot = new JLabel("System");
            prot.setFont(Fnt.get(Font.PLAIN, 10f));
            prot.setForeground(Theme.TEXT3);
            prot.setPreferredSize(new Dimension(40, 20));
            prot.setHorizontalAlignment(SwingConstants.CENTER);
            right.add(prot);
        } else {
            JComponent killPill = new JComponent() {
                private boolean hover = false;
                {
                    setName("diag-kill-" + proc.pid);
                    setPreferredSize(new Dimension(40, 20));
                    setOpaque(false);
                    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                    setToolTipText("Terminate " + proc.name + " (PID " + proc.pid + ")");
                    addMouseListener(new MouseAdapter() {
                        @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                        @Override public void mouseExited(MouseEvent e)  { hover = false; repaint(); }
                        @Override public void mouseClicked(MouseEvent e) {
                            if (SwingUtilities.isLeftMouseButton(e) && onKillProc != null) {
                                onKillProc.accept(proc, cur);
                            }
                        }
                    });
                }
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = UiKit.aa(g);
                    int w = getWidth(), h = getHeight();
                    RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);
                    g2.setColor(hover ? Theme.ERR : Theme.ELEVATED);
                    g2.fill(rr);
                    g2.setColor(hover ? Theme.ERR : Theme.BORDER);
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(rr);
                    g2.setFont(Fnt.get(Font.BOLD, 10f));
                    g2.setColor(hover ? Color.WHITE : Theme.TEXT2);
                    FontMetrics fm = g2.getFontMetrics();
                    g2.drawString("Kill", (w - fm.stringWidth("Kill")) / 2, (h + fm.getAscent() - fm.getDescent()) / 2);
                    g2.dispose();
                }
            };
            right.add(killPill);
        }

        row.add(left, BorderLayout.CENTER);
        row.add(right, BorderLayout.EAST);
        return row;
    }

    void showData(DiagnosticsData data, Runnable onDismiss,
                  java.util.function.BiConsumer<SystemKit.ProcInfo, DiagnosticsData> onKillProc,
                  java.util.function.Consumer<DiagnosticsData> onUndoOrganize) {
        this.onDismiss = onDismiss;
        this.onKillProc = onKillProc;
        this.onUndoOrganize = onUndoOrganize;
        titleLbl.setText(data.title);
        contentPanel.removeAll();

        int estBodyH = 84;
        if (data.kind == DiagnosticsData.KIND_HEALTH && data.health != null) {
            SystemKit.HealthSnapshot h = data.health;
            contentPanel.add(makeMeterRow("CPU Load",
                    String.format(Locale.ENGLISH, "%.0f%%", h.cpuPct), h.cpuPct, false));
            contentPanel.add(makeMeterRow("Memory",
                    String.format(Locale.ENGLISH, "%.1f / %.1f GB \u00B7 %.0f%%", h.ramUsedGb, h.ramTotalGb, h.ramPct),
                    h.ramPct, false));

            JPanel subHead = new JPanel(new BorderLayout(8, 0)) {
                @Override public Dimension getMaximumSize() { return new Dimension(2000, 24); }
            };
            subHead.setOpaque(false);
            subHead.setAlignmentX(Component.LEFT_ALIGNMENT);
            subHead.setBorder(new EmptyBorder(4, 2, 4, 4));
            JLabel procTitle = new JLabel(data.sortByCpu ? "TOP PROCESSES (CPU)" : "TOP PROCESSES (RAM)");
            procTitle.setFont(Fnt.get(Font.BOLD, 9.5f));
            procTitle.setForeground(Theme.TEXT3);
            procTitle.setBorder(new EmptyBorder(0, 0, 0, 8));
            JLabel upLbl = new JLabel("Session " + h.uptime);
            upLbl.setFont(Fnt.get(Font.PLAIN, 10f));
            upLbl.setForeground(Theme.TEXT3);
            upLbl.setBorder(new EmptyBorder(0, 4, 0, 2));
            subHead.add(procTitle, BorderLayout.CENTER);
            subHead.add(upLbl, BorderLayout.EAST);
            contentPanel.add(subHead);

            int rows = h.topProcs == null ? 0 : h.topProcs.size();
            if (rows == 0) {
                JLabel none = new JLabel("Process list unavailable.");
                none.setFont(Fnt.get(Font.PLAIN, 11.5f));
                none.setForeground(Theme.TEXT3);
                none.setAlignmentX(Component.LEFT_ALIGNMENT);
                contentPanel.add(none);
                estBodyH = 114;
            } else {
                for (SystemKit.ProcInfo proc : h.topProcs) {
                    contentPanel.add(makeProcRow(proc, data));
                }
                estBodyH = 108 + rows * 30;
            }
        } else if (data.kind == DiagnosticsData.KIND_STORAGE) {
            int n = data.drives == null ? 0 : data.drives.size();
            if (n == 0) {
                JLabel none = new JLabel("No mounted drives found.");
                none.setFont(Fnt.get(Font.PLAIN, 12f));
                none.setForeground(Theme.TEXT3);
                none.setAlignmentX(Component.LEFT_ALIGNMENT);
                contentPanel.add(none);
                estBodyH = 60;
            } else {
                for (SystemKit.DriveInfo d : data.drives) {
                    contentPanel.add(makeMeterRow("Drive " + d.label,
                            String.format(Locale.ENGLISH, "%.1f GB free / %.1f GB \u00B7 %.0f%%",
                                    d.freeGb, d.totalGb, d.usedPct),
                            d.usedPct, false));
                }
                estBodyH = 26 + n * 34;
            }
        } else if (data.kind == DiagnosticsData.KIND_BATTERY && data.battery != null) {
            SystemKit.BatteryInfo b = data.battery;
            if (b.hasBattery) {
                contentPanel.add(makeMeterRow(b.statusLabel, b.pct + "%", b.pct, true));
                if (!b.timeRemaining.isEmpty()) {
                    JLabel rem = new JLabel(b.timeRemaining);
                    rem.setFont(Fnt.get(Font.PLAIN, 11.5f));
                    rem.setForeground(Theme.TEXT2);
                    rem.setAlignmentX(Component.LEFT_ALIGNMENT);
                    contentPanel.add(rem);
                }
                estBodyH = b.timeRemaining.isEmpty() ? 72 : 94;
            } else {
                JLabel ac = new JLabel(b.statusLabel);
                ac.setFont(Fnt.get(Font.BOLD, 12.5f));
                ac.setForeground(Theme.TEXT);
                ac.setAlignmentX(Component.LEFT_ALIGNMENT);
                JLabel sub = new JLabel("No internal battery detected.");
                sub.setFont(Fnt.get(Font.PLAIN, 11.5f));
                sub.setForeground(Theme.TEXT3);
                sub.setBorder(new EmptyBorder(4, 0, 0, 0));
                sub.setAlignmentX(Component.LEFT_ALIGNMENT);
                contentPanel.add(ac);
                contentPanel.add(sub);
                estBodyH = 74;
            }
        } else if (data.kind == DiagnosticsData.KIND_NETWORK && data.network != null) {
            SystemKit.NetworkInfo net = data.network;
            JLabel top = new JLabel((net.connected ? "Connected \u00B7 " : "Offline \u00B7 ")
                    + (net.ssid.isEmpty() ? "No active network" : net.ssid));
            top.setFont(Fnt.get(Font.BOLD, 12.5f));
            top.setForeground(net.connected ? Theme.TEXT : Theme.ERR);
            top.setAlignmentX(Component.LEFT_ALIGNMENT);
            contentPanel.add(top);

            JLabel ip = new JLabel("IPv4: " + net.ipv4 + (net.ifaceName.isEmpty() ? "" : "   \u00B7   " + net.ifaceName));
            ip.setFont(Fnt.get(Font.PLAIN, 11.5f));
            ip.setForeground(Theme.TEXT2);
            ip.setBorder(new EmptyBorder(6, 0, 0, 0));
            ip.setAlignmentX(Component.LEFT_ALIGNMENT);
            contentPanel.add(ip);
            estBodyH = 78;
        } else if (data.kind == DiagnosticsData.KIND_ORGANIZE && data.organize != null) {
            FileOrganizer.OrganizeResult o = data.organize;
            JLabel sum = new JLabel(o.summaryText);
            sum.setFont(Fnt.get(Font.BOLD, 12f));
            sum.setForeground(Theme.TEXT);
            sum.setAlignmentX(Component.LEFT_ALIGNMENT);
            contentPanel.add(sum);

            if (o.counts != null && !o.counts.isEmpty()) {
                JPanel chips = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4)) {
                    @Override public Dimension getMaximumSize() { return new Dimension(CARD_W - 28, 72); }
                };
                chips.setOpaque(false);
                chips.setAlignmentX(Component.LEFT_ALIGNMENT);
                chips.setBorder(new EmptyBorder(6, 0, 6, 0));
                for (Map.Entry<String, Integer> en : o.counts.entrySet()) {
                    JLabel chip = new JLabel(en.getKey() + " \u00B7 " + en.getValue()) {
                        @Override protected void paintComponent(Graphics g) {
                            Graphics2D g2 = UiKit.aa(g);
                            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, getWidth() - 1f, getHeight() - 1f, 8f, 8f);
                            g2.setColor(Theme.ELEVATED);
                            g2.fill(rr);
                            g2.setColor(Theme.BORDER);
                            g2.draw(rr);
                            g2.dispose();
                            super.paintComponent(g);
                        }
                    };
                    chip.setFont(Fnt.get(Font.BOLD, 10.5f));
                    chip.setForeground(Theme.TEXT2);
                    chip.setBorder(new EmptyBorder(3, 8, 3, 8));
                    chips.add(chip);
                }
                contentPanel.add(chips);
            }

            if (o.hasUndo) {
                JPanel foot = new JPanel(new FlowLayout(FlowLayout.LEFT, 0, 4)) {
                    @Override public Dimension getMaximumSize() { return new Dimension(CARD_W - 28, 36); }
                };
                foot.setOpaque(false);
                foot.setAlignmentX(Component.LEFT_ALIGNMENT);
                JComponent undoBtn = new JComponent() {
                    private boolean hover = false;
                    {
                        setName("diag-undo-organize");
                        setPreferredSize(new Dimension(112, 26));
                        setOpaque(false);
                        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                        setToolTipText("Restore moved files back to " + o.folderName);
                        addMouseListener(new MouseAdapter() {
                            @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                            @Override public void mouseExited(MouseEvent e)  { hover = false; repaint(); }
                            @Override public void mouseClicked(MouseEvent e) {
                                if (SwingUtilities.isLeftMouseButton(e) && onUndoOrganize != null) {
                                    onUndoOrganize.accept(data);
                                }
                            }
                        });
                    }
                    @Override protected void paintComponent(Graphics g) {
                        Graphics2D g2 = UiKit.aa(g);
                        int w = getWidth(), h = getHeight();
                        RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 8f, 8f);
                        g2.setColor(hover ? Theme.ACCENT : Theme.ELEVATED);
                        g2.fill(rr);
                        g2.setColor(hover ? Theme.ACCENT : Theme.BORDER);
                        g2.draw(rr);
                        g2.setFont(Fnt.get(Font.BOLD, 11f));
                        g2.setColor(hover ? Theme.CTA_TEXT : Theme.TEXT);
                        FontMetrics fm = g2.getFontMetrics();
                        String lbl = "Undo Organize";
                        g2.drawString(lbl, (w - fm.stringWidth(lbl)) / 2, (h + fm.getAscent() - fm.getDescent()) / 2);
                        g2.dispose();
                    }
                };
                foot.add(undoBtn);
                contentPanel.add(foot);
                estBodyH = (o.counts != null && o.counts.size() > 3) ? 168 : 140;
            } else {
                estBodyH = 68;
            }
        }

        cardHeight = Math.min(MAX_CARD_H, Math.max(96, HEADER_H + 1 + estBodyH));
        setPreferredSize(new Dimension(CARD_W + 2 * SH_X, cardHeight + SH_TOP + SH_BOT));
        setSize(getPreferredSize());
        setVisible(true);
        contentPanel.revalidate();
        contentScroll.revalidate();
        revalidate();
        repaint();
    }

    void hidePopover() {
        if (!isVisible()) return;
        setVisible(false);
        revalidate();
        repaint();
    }
}

@SuppressWarnings("serial")
final class SnipOverlay extends JWindow {
    private final BufferedImage capture;
    private final Rectangle virtualBounds;
    private final java.util.function.Consumer<BufferedImage> onComplete;
    private final java.util.concurrent.atomic.AtomicBoolean finished = new java.util.concurrent.atomic.AtomicBoolean(false);
    private KeyEventDispatcher escDispatcher;
    private Point anchor;
    private Point current;

    SnipOverlay(Frame owner, Rectangle virtualBounds, BufferedImage capture,
                java.util.function.Consumer<BufferedImage> onComplete) {
        super(owner);
        this.virtualBounds = virtualBounds;
        this.capture = capture;
        this.onComplete = onComplete;

        setAlwaysOnTop(true);
        setFocusable(true);
        setFocusableWindowState(true);
        setBounds(virtualBounds);
        setCursor(Cursor.getPredefinedCursor(Cursor.CROSSHAIR_CURSOR));

        Rectangle primaryBounds;
        try {
            primaryBounds = GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
        } catch (Throwable t) {
            primaryBounds = virtualBounds;
        }
        final int hintCenterX = (primaryBounds.x - virtualBounds.x) + primaryBounds.width / 2;
        final int hintTopY = Math.max(18, (primaryBounds.y - virtualBounds.y) + 22);

        JPanel canvas = new JPanel() {
            { setDoubleBuffered(true); setOpaque(true); setFocusable(true); }

            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                UiKit.aa(g2);
                int w = getWidth(), h = getHeight();
                g2.drawImage(capture, 0, 0, w, h, null);
                g2.setColor(Theme.alpha(Theme.BG, 0.65));
                g2.fillRect(0, 0, w, h);

                Rectangle sel = selectionRect();
                if (sel != null && sel.width > 0 && sel.height > 0) {
                    Shape prevClip = g2.getClip();
                    g2.setClip(sel);
                    g2.drawImage(capture, sel.x, sel.y, sel.x + sel.width, sel.y + sel.height,
                            sel.x, sel.y, sel.x + sel.width, sel.y + sel.height, null);
                    g2.setClip(prevClip);

                    g2.setPaint(new GradientPaint(sel.x, sel.y, Theme.ACCENT,
                            sel.x + sel.width, sel.y + sel.height, Theme.ACCENT_INDIGO));
                    g2.setStroke(new BasicStroke(1.5f));
                    g2.drawRect(sel.x, sel.y, sel.width, sel.height);

                    // Corner handles
                    int hs = 6;
                    int[][] corners = {
                        {sel.x - 3, sel.y - 3},
                        {sel.x + sel.width - 3, sel.y - 3},
                        {sel.x - 3, sel.y + sel.height - 3},
                        {sel.x + sel.width - 3, sel.y + sel.height - 3}
                    };
                    for (int[] c : corners) {
                        g2.setColor(Theme.BG);
                        g2.fill(new RoundRectangle2D.Float(c[0], c[1], hs, hs, 2f, 2f));
                        g2.setColor(Theme.ACCENT);
                        g2.draw(new RoundRectangle2D.Float(c[0], c[1], hs, hs, 2f, 2f));
                    }

                    // Dimension pill
                    String dim = sel.width + " \u00D7 " + sel.height + " px";
                    g2.setFont(new Font(Font.MONOSPACED, Font.BOLD, 11));
                    FontMetrics dfm = g2.getFontMetrics();
                    int dw = dfm.stringWidth(dim) + 16;
                    int dh = 22;
                    int dx = Math.min(w - dw - 8, Math.max(8, sel.x + sel.width - dw));
                    int dy = (sel.y + sel.height + dh + 12 <= h)
                            ? (sel.y + sel.height + 8)
                            : Math.max(8, sel.y - dh - 8);
                    RoundRectangle2D drr = new RoundRectangle2D.Float(dx, dy, dw, dh, 11f, 11f);
                    g2.setColor(Theme.alpha(Theme.ELEVATED, 0.92));
                    g2.fill(drr);
                    g2.setColor(Theme.alpha(Theme.ACCENT, 0.57));
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(drr);
                    g2.setColor(Theme.TEXT);
                    g2.drawString(dim, dx + 8, dy + (dh + dfm.getAscent() - dfm.getDescent()) / 2);
                }

                // Top-center floating glass instruction pill
                String hint = "Drag to capture region \u00B7 Esc or Right-Click to cancel";
                g2.setFont(Fnt.get(Font.BOLD, 12f));
                FontMetrics hfm = g2.getFontMetrics();
                int hw = hfm.stringWidth(hint) + 28;
                int hh = 32;
                int hx = Math.max(12, Math.min(w - hw - 12, hintCenterX - hw / 2));
                int hy = hintTopY;
                RoundRectangle2D hrr = new RoundRectangle2D.Float(hx, hy, hw, hh, 16f, 16f);
                g2.setColor(Theme.alpha(Theme.SURFACE, 0.92));
                g2.fill(hrr);
                g2.setColor(Theme.BORDER);
                g2.setStroke(new BasicStroke(1f));
                g2.draw(hrr);
                g2.setColor(Theme.TEXT);
                g2.drawString(hint, hx + 14, hy + (hh + hfm.getAscent() - hfm.getDescent()) / 2);
                g2.dispose();
            }
        };

        MouseAdapter ma = new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) {
                if (SwingUtilities.isRightMouseButton(e)) {
                    complete(null);
                    return;
                }
                if (SwingUtilities.isLeftMouseButton(e)) {
                    anchor = e.getPoint();
                    current = e.getPoint();
                    canvas.repaint();
                }
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (anchor != null) {
                    current = e.getPoint();
                    canvas.repaint();
                }
            }
            @Override public void mouseReleased(MouseEvent e) {
                if (SwingUtilities.isRightMouseButton(e)) {
                    complete(null);
                    return;
                }
                if (SwingUtilities.isLeftMouseButton(e) && anchor != null) {
                    current = e.getPoint();
                    Rectangle r = selectionRect();
                    if (r != null && r.width >= 12 && r.height >= 12) {
                        int x = Math.max(0, Math.min(capture.getWidth() - 1, r.x));
                        int y = Math.max(0, Math.min(capture.getHeight() - 1, r.y));
                        int cw = Math.min(r.width, capture.getWidth() - x);
                        int ch = Math.min(r.height, capture.getHeight() - y);
                        if (cw >= 12 && ch >= 12) {
                            BufferedImage cropped = new BufferedImage(cw, ch, BufferedImage.TYPE_INT_ARGB);
                            Graphics2D cg = cropped.createGraphics();
                            cg.drawImage(capture, 0, 0, cw, ch, x, y, x + cw, y + ch, null);
                            cg.dispose();
                            complete(cropped);
                            return;
                        }
                    }
                    anchor = null;
                    current = null;
                    canvas.repaint();
                }
            }
        };
        canvas.addMouseListener(ma);
        canvas.addMouseMotionListener(ma);

        getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "snip-cancel");
        getRootPane().getActionMap().put("snip-cancel", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { complete(null); }
        });
        escDispatcher = e -> {
            if (!finished.get() && isVisible()
                    && e.getID() == KeyEvent.KEY_PRESSED
                    && e.getKeyCode() == KeyEvent.VK_ESCAPE) {
                complete(null);
                return true;
            }
            return false;
        };
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(escDispatcher);
        setContentPane(canvas);
    }

    @Override public void setVisible(boolean b) {
        super.setVisible(b);
        if (b) {
            toFront();
            requestFocus();
            if (getContentPane() != null) getContentPane().requestFocusInWindow();
        }
    }

    @Override public void dispose() {
        KeyEventDispatcher d = escDispatcher;
        escDispatcher = null;
        if (d != null) {
            KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(d);
        }
        super.dispose();
    }

    Rectangle selectionRect() {
        if (anchor == null || current == null) return null;
        int x1 = Math.max(0, Math.min(capture.getWidth(), Math.min(anchor.x, current.x)));
        int y1 = Math.max(0, Math.min(capture.getHeight(), Math.min(anchor.y, current.y)));
        int x2 = Math.max(0, Math.min(capture.getWidth(), Math.max(anchor.x, current.x)));
        int y2 = Math.max(0, Math.min(capture.getHeight(), Math.max(anchor.y, current.y)));
        return new Rectangle(x1, y1, x2 - x1, y2 - y1);
    }

    void complete(BufferedImage cropped) {
        if (!finished.compareAndSet(false, true)) return;
        setVisible(false);
        dispose();
        if (onComplete != null) onComplete.accept(cropped);
    }
}

final class ClipboardKit {
    static final int MAX_CLIP_CHARS = 81_920;

    static String readText() {
        try {
            Transferable t = Toolkit.getDefaultToolkit().getSystemClipboard().getContents(null);
            if (t == null || !t.isDataFlavorSupported(DataFlavor.stringFlavor)) return "";
            Object o = t.getTransferData(DataFlavor.stringFlavor);
            if (o == null) return "";
            String s = o.toString().trim();
            if (s.length() > MAX_CLIP_CHARS) s = s.substring(0, MAX_CLIP_CHARS);
            return s;
        } catch (Throwable ignored) {
            return "";
        }
    }

    static BufferedImage readImage() {
        try {
            Transferable t = Toolkit.getDefaultToolkit().getSystemClipboard().getContents(null);
            if (t == null || !t.isDataFlavorSupported(DataFlavor.imageFlavor)) return null;
            Object o = t.getTransferData(DataFlavor.imageFlavor);
            return (o instanceof Image) ? Attachment.toBufferedImage((Image) o) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static void writeText(String s) {
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard()
                    .setContents(new StringSelection(s == null ? "" : s), null);
        } catch (Throwable ignored) {}
    }

    static void copyImage(BufferedImage img) {
        if (img == null) return;
        try {
            Transferable t = new Transferable() {
                @Override public DataFlavor[] getTransferDataFlavors() {
                    return new DataFlavor[]{DataFlavor.imageFlavor};
                }
                @Override public boolean isDataFlavorSupported(DataFlavor f) {
                    return DataFlavor.imageFlavor.equals(f);
                }
                @Override public Object getTransferData(DataFlavor f) throws java.awt.datatransfer.UnsupportedFlavorException {
                    if (!DataFlavor.imageFlavor.equals(f)) throw new java.awt.datatransfer.UnsupportedFlavorException(f);
                    return img;
                }
            };
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(t, null);
        } catch (Throwable ignored) {}
    }

    static void copyFile(File file) {
        if (file == null || !file.exists()) return;
        try {
            final List<File> files = Collections.singletonList(file);
            Transferable t = new Transferable() {
                @Override public DataFlavor[] getTransferDataFlavors() {
                    return new DataFlavor[]{DataFlavor.javaFileListFlavor};
                }
                @Override public boolean isDataFlavorSupported(DataFlavor f) {
                    return DataFlavor.javaFileListFlavor.equals(f);
                }
                @Override public Object getTransferData(DataFlavor f) throws java.awt.datatransfer.UnsupportedFlavorException {
                    if (!DataFlavor.javaFileListFlavor.equals(f)) throw new java.awt.datatransfer.UnsupportedFlavorException(f);
                    return files;
                }
            };
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(t, null);
        } catch (Throwable ignored) {}
    }
}

@SuppressWarnings("serial")
final class ClipboardResultCard extends JWindow {
    private static volatile ClipboardResultCard activeCard;

    private final JLabel titleLbl = new JLabel("Clipboard Result");
    private final JLabel autoTag = new JLabel("Auto-copied");
    private final JTextArea bodyArea = new JTextArea();
    private final ProtonIDE.IdePill copyBtn = new ProtonIDE.IdePill("Copy", ProtonIDE.IdePill.GLASS);
    private final ProtonIDE.IdePill undoBtn = new ProtonIDE.IdePill("Undo Copy", ProtonIDE.IdePill.GLASS);
    private final ProtonIDE.IdePill openIdeBtn = new ProtonIDE.IdePill("Open in IDE", ProtonIDE.IdePill.CYAN);

    private Color dotColor = new Color(0x38BDF8);
    private String currentResult = "";
    private String originalClipboard = "";
    private java.util.function.Consumer<String> onOpenIde;

    static boolean isShowingAny() {
        ClipboardResultCard c = activeCard;
        return c != null && c.isVisible();
    }

    static ClipboardResultCard getActiveForTest() {
        return activeCard;
    }

    static void dismiss() {
        ClipboardResultCard c = activeCard;
        if (c != null) {
            SwingUtilities.invokeLater(() -> {
                c.setVisible(false);
                c.dispose();
            });
        }
    }

    static void showResult(String title, Color accent, String resultText, boolean autoCopied,
                           String originalClipboardText, java.util.function.Consumer<String> onOpenIde) {
        if (GraphicsEnvironment.isHeadless()) return;
        SwingUtilities.invokeLater(() -> {
            if (activeCard == null) activeCard = new ClipboardResultCard();
            activeCard.bind(title, accent, resultText, autoCopied, originalClipboardText, onOpenIde);
            activeCard.positionNicely();
            activeCard.setVisible(true);
            activeCard.toFront();
        });
    }

    ClipboardResultCard() {
        setAlwaysOnTop(true);
        setFocusableWindowState(true);
        try { setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) { setBackground(Theme.BG); }
        setSize(440, 260);
        setMinimumSize(new Dimension(340, 200));

        JPanel root = new JPanel(new BorderLayout()) {
            @Override public void paint(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D clip = new RoundRectangle2D.Float(1f, 1f, w - 2f, h - 2f, 16, 16);
                Shape oldClip = g2.getClip();
                g2.setClip(clip);
                super.paint(g2);
                g2.setClip(oldClip);
                g2.setColor(Theme.BORDER);
                g2.setStroke(new BasicStroke(1f));
                g2.draw(new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 17, 17));
                g2.dispose();
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setColor(Theme.BG);
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.dispose();
            }
        };
        root.setOpaque(false);

        // Header (40px draggable)
        JPanel head = new JPanel(new BorderLayout(8, 0)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setColor(Theme.SURFACE);
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.setColor(Theme.BORDER);
                g2.drawLine(0, getHeight() - 1, getWidth(), getHeight() - 1);
                g2.dispose();
            }
        };
        head.setOpaque(false);
        head.setPreferredSize(new Dimension(100, 40));
        head.setBorder(new EmptyBorder(6, 12, 6, 8));

        JPanel headLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
        headLeft.setOpaque(false);
        JComponent dot = new JComponent() {
            { setPreferredSize(new Dimension(10, 18)); setOpaque(false); }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(Theme.alpha(dotColor, 0.35));
                g2.fill(new Ellipse2D.Float(0f, 3f, 10f, 10f));
                g2.setColor(dotColor);
                g2.fill(new Ellipse2D.Float(1.5f, 4.5f, 7f, 7f));
                g2.dispose();
            }
        };
        titleLbl.setForeground(new Color(0xF8FAFC));
        titleLbl.setFont(Fnt.get(Font.BOLD, 12.5f));
        autoTag.setForeground(new Color(0x34D399));
        autoTag.setFont(Fnt.get(Font.BOLD, 10f));
        headLeft.add(dot);
        headLeft.add(titleLbl);
        headLeft.add(autoTag);

        ProtonIDE.CloseCircleBtn closeBtn = new ProtonIDE.CloseCircleBtn();
        closeBtn.addActionListener(e -> { setVisible(false); dispose(); });
        JPanel headRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        headRight.setOpaque(false);
        headRight.add(closeBtn);

        head.add(headLeft, BorderLayout.WEST);
        head.add(headRight, BorderLayout.EAST);

        MouseAdapter dragger = new MouseAdapter() {
            private Point start;
            @Override public void mousePressed(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e)) {
                    start = SwingUtilities.convertPoint(e.getComponent(), e.getPoint(), root);
                }
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (start != null && SwingUtilities.isLeftMouseButton(e)) {
                    Point scr = e.getLocationOnScreen();
                    setLocation(scr.x - start.x, scr.y - start.y);
                }
            }
        };
        head.addMouseListener(dragger);
        head.addMouseMotionListener(dragger);

        // Scrollable Body
        bodyArea.setEditable(false);
        bodyArea.setLineWrap(true);
        bodyArea.setWrapStyleWord(true);
        bodyArea.setBackground(Theme.BG);
        bodyArea.setForeground(Theme.BTN_SEC_TEXT);
        bodyArea.setCaretColor(Theme.ACCENT);
        bodyArea.setSelectionColor(Theme.BORDER_HOVER);
        bodyArea.setSelectedTextColor(Color.WHITE);
        bodyArea.setFont(Fnt.get(Font.PLAIN, 13f));
        bodyArea.setBorder(new EmptyBorder(10, 14, 10, 12));

        JScrollPane sp = new JScrollPane(bodyArea);
        sp.setBorder(BorderFactory.createEmptyBorder());
        sp.setViewportBorder(BorderFactory.createEmptyBorder());
        sp.setBackground(Theme.BG);
        sp.getViewport().setBackground(Theme.BG);
        sp.getVerticalScrollBar().setUI(new ProtonIDE.DarkScrollBarUI(Theme.BG));
        sp.getHorizontalScrollBar().setUI(new ProtonIDE.DarkScrollBarUI(Theme.BG));

        // Footer (44px)
        JPanel foot = new JPanel(new BorderLayout(6, 0)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setColor(Theme.SURFACE);
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.setColor(Theme.BORDER);
                g2.drawLine(0, 0, getWidth(), 0);
                g2.dispose();
            }
        };
        foot.setOpaque(false);
        foot.setPreferredSize(new Dimension(100, 44));
        foot.setBorder(new EmptyBorder(6, 10, 6, 6));

        JPanel footBtns = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 1));
        footBtns.setOpaque(false);

        copyBtn.addActionListener(e -> {
            ClipboardKit.writeText(currentResult);
            copyBtn.setCustomIcon(ProtonIDE.CHECK_ICON);
            copyBtn.setText("Copied");
            copyBtn.setVariant(ProtonIDE.IdePill.SUCCESS);
        });
        undoBtn.addActionListener(e -> {
            ClipboardKit.writeText(originalClipboard);
            copyBtn.setCustomIcon(ProtonIDE.CLIP_ICON);
            copyBtn.setText("Copy");
            copyBtn.setVariant(ProtonIDE.IdePill.GLASS);
            undoBtn.setText("Restored");
            undoBtn.setVariant(ProtonIDE.IdePill.SUCCESS);
            javax.swing.Timer t = new javax.swing.Timer(1200, ev -> {
                undoBtn.setText("Undo Copy");
                undoBtn.setVariant(ProtonIDE.IdePill.GLASS);
                undoBtn.setVisible(false);
                footBtns.revalidate();
            });
            t.setRepeats(false);
            t.start();
        });
        openIdeBtn.addActionListener(e -> {
            if (onOpenIde != null) onOpenIde.accept(currentResult);
        });

        footBtns.add(copyBtn);
        footBtns.add(undoBtn);
        footBtns.add(openIdeBtn);

        JComponent grip = new JComponent() {
            {
                setPreferredSize(new Dimension(16, 16));
                setCursor(Cursor.getPredefinedCursor(Cursor.SE_RESIZE_CURSOR));
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setColor(new Color(148, 163, 184, 95));
                int w = getWidth(), h = getHeight();
                g2.drawLine(w - 4, h - 10, w - 10, h - 4);
                g2.drawLine(w - 4, h - 6, w - 6, h - 4);
                g2.dispose();
            }
        };
        MouseAdapter resizer = new MouseAdapter() {
            private Point sPt;
            private Dimension sSz;
            @Override public void mousePressed(MouseEvent e) { sPt = e.getLocationOnScreen(); sSz = getSize(); }
            @Override public void mouseDragged(MouseEvent e) {
                if (sPt == null || sSz == null) return;
                Point cur = e.getLocationOnScreen();
                Dimension min = getMinimumSize();
                setSize(Math.max(min.width, sSz.width + (cur.x - sPt.x)),
                        Math.max(min.height, sSz.height + (cur.y - sPt.y)));
                revalidate();
            }
        };
        grip.addMouseListener(resizer);
        grip.addMouseMotionListener(resizer);

        JPanel footRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 2, 8));
        footRight.setOpaque(false);
        footRight.add(grip);

        foot.add(footBtns, BorderLayout.WEST);
        foot.add(footRight, BorderLayout.EAST);

        root.add(head, BorderLayout.NORTH);
        root.add(sp, BorderLayout.CENTER);
        root.add(foot, BorderLayout.SOUTH);
        setContentPane(root);

        getRootPane().getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "clip-card-close");
        getRootPane().getActionMap().put("clip-card-close", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { setVisible(false); dispose(); }
        });
    }

    void bind(String title, Color accent, String resultText, boolean autoCopied,
              String originalClipboardText, java.util.function.Consumer<String> onOpenIde) {
        this.dotColor = accent != null ? accent : new Color(0x38BDF8);
        this.currentResult = resultText == null ? "" : resultText;
        this.originalClipboard = originalClipboardText == null ? "" : originalClipboardText;
        this.onOpenIde = onOpenIde;

        titleLbl.setText(title == null || title.isEmpty() ? "Clipboard Result" : title);
        autoTag.setVisible(autoCopied);
        boolean isCode = looksLikeCodeResult(this.currentResult);
        bodyArea.setFont(isCode ? new Font(Font.MONOSPACED, Font.PLAIN, 12) : Fnt.get(Font.PLAIN, 13f));
        bodyArea.setText(this.currentResult);
        bodyArea.setCaretPosition(0);

        if (autoCopied) {
            copyBtn.setCustomIcon(ProtonIDE.CHECK_ICON);
            copyBtn.setText("Copied");
            copyBtn.setVariant(ProtonIDE.IdePill.SUCCESS);
            undoBtn.setText("Undo Copy");
            undoBtn.setVariant(ProtonIDE.IdePill.GLASS);
            undoBtn.setVisible(true);
        } else {
            copyBtn.setCustomIcon(ProtonIDE.CLIP_ICON);
            copyBtn.setText("Copy");
            copyBtn.setVariant(ProtonIDE.IdePill.GLASS);
            undoBtn.setVisible(false);
        }
        openIdeBtn.setVisible(isCode && onOpenIde != null);
        revalidate();
        repaint();
    }

    private void positionNicely() {
        try {
            Rectangle b = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            int x = b.x + b.width - getWidth() - 28;
            int y = b.y + b.height - getHeight() - 32;
            setLocation(Math.max(b.x + 12, x), Math.max(b.y + 12, y));
        } catch (Throwable ignored) {}
    }

    static boolean looksLikeCodeResult(String s) {
        if (s == null || s.trim().isEmpty()) return false;
        String t = s.trim();
        if ((t.startsWith("{") && t.endsWith("}")) || (t.startsWith("[") && t.endsWith("]"))) {
            if (t.contains(":") && t.contains("\"")) return true;
        }
        return t.matches("(?is).*(?:public\\s+class|class\\s+\\w+|def\\s+\\w+\\s*\\(|function\\s+\\w+|#include\\s*<|<!doctype\\s+html|<html|\\bSELECT\\b.+\\bFROM\\b|System\\.out\\.println|console\\.log).*")
                || (t.contains("{") && t.contains("}") && t.contains(";"));
    }

    String getBodyTextForTest() { return bodyArea.getText(); }
    boolean isUndoVisibleForTest() { return undoBtn.isVisible(); }
    boolean isOpenIdeVisibleForTest() { return openIdeBtn.isVisible(); }
    String getCopyBtnTextForTest() { return copyBtn.getText(); }
    void clickCopyForTest() { copyBtn.doClick(); }
    void clickUndoForTest() { undoBtn.doClick(); }
    void clickOpenIdeForTest() { openIdeBtn.doClick(); }
}

final class ApprovalDialog {
    private static final Map<String, ApprovalDialog> OPEN = new HashMap<>();
    private JDialog dlg;
    private javax.swing.Timer pulse;

    /** Opens (or re-focuses) the approval window for one skill. Safe from any thread. */
    static void show(final String name, final String title, final String desc, final List<String> reasons, final String code,
                     final Runnable onApprove, final Runnable onDeny) {
        if (GraphicsEnvironment.isHeadless()) return;
        SwingUtilities.invokeLater(() -> {
            try {
                ApprovalDialog old = OPEN.get(name);
                if (old != null && old.dlg != null && old.dlg.isShowing()) { old.dlg.toFront(); return; }
                ApprovalDialog d = new ApprovalDialog();
                d.build(name, title, desc, reasons, code, onApprove, onDeny);
                OPEN.put(name, d);
            } catch (Throwable ignored) {}
        });
    }

    /** Closes the window (for example when the skill was approved by voice). */
    static void close(final String name) {
        SwingUtilities.invokeLater(() -> {
            ApprovalDialog d = OPEN.remove(name);
            if (d != null) d.dispose();
        });
    }

    private void dispose() {
        if (pulse != null) pulse.stop();
        if (dlg != null) dlg.dispose();
    }

    private void build(final String name, String title, String desc, List<String> reasons, String code,
                       final Runnable onApprove, final Runnable onDeny) {
        boolean translucent = false;
        try {
            translucent = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
                .isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT);
        } catch (Throwable ignored) {}
        dlg = new JDialog((Frame) null);
        dlg.setUndecorated(true);
        dlg.setAlwaysOnTop(true);
        dlg.setModalityType(Dialog.ModalityType.MODELESS);
        if (translucent) { try { dlg.setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) { translucent = false; } }
        final Panel p = new Panel(title, desc, reasons, code, translucent);
        dlg.setContentPane(p);
        dlg.pack();
        Rectangle sb = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration().getBounds();
        dlg.setLocation(sb.x + (sb.width - dlg.getWidth()) / 2, sb.y + (sb.height - dlg.getHeight()) / 3);
        final boolean[] fired = {false};
        p.onApprove = () -> { if (fired[0]) return; fired[0] = true; OPEN.remove(name); dispose(); if (onApprove != null) onApprove.run(); };
        p.onDeny    = () -> { if (fired[0]) return; fired[0] = true; OPEN.remove(name); dispose(); if (onDeny != null) onDeny.run(); };
        p.onClose   = () -> { OPEN.remove(name); dispose(); };      // dismissed: the skill stays pending
        p.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW).put(KeyStroke.getKeyStroke("ESCAPE"), "close");
        p.getActionMap().put("close", new AbstractAction() { public void actionPerformed(java.awt.event.ActionEvent e) { p.onClose.run(); } });
        pulse = new javax.swing.Timer(40, e -> { p.phase += 0.09f; p.repaint(); });
        dlg.setVisible(true);
        pulse.start();
        try { Toolkit.getDefaultToolkit().beep(); } catch (Throwable ignored) {}
        dlg.toFront();
    }

    @SuppressWarnings("serial")
    static final class Panel extends JComponent {
        static final Color BLACK = Theme.BG, RED = Theme.ERR, DEEP = new Color(0x991B1B), TXT = Theme.TEXT, DIM = Theme.TEXT2;
        final String title, desc;
        final List<String> reasons;
        final List<String> codeLines = new ArrayList<>();
        final boolean translucent;
        volatile float phase = 0f;
        Runnable onApprove, onDeny, onClose;
        private final Rectangle approveR = new Rectangle(), denyR = new Rectangle(), closeR = new Rectangle();
        private int hover = 0;                 // 1 approve, 2 deny, 3 close
        private int W = 468, H = 300;
        private Point drag;

        Panel(String title, String desc, List<String> reasons, String code, boolean translucent) {
            this.title = title == null ? "Skill" : title;
            this.desc = desc == null ? "" : desc;
            this.reasons = reasons == null || reasons.isEmpty() ? Arrays.asList("Change files or settings on your PC") : reasons;
            this.translucent = translucent;
            for (String ln : (code == null ? "" : code).replace("\r", "").split("\n")) {
                String t = ln.trim();
                if (t.isEmpty() || t.startsWith("[Console]::OutputEncoding") || t.startsWith("$ProgressPreference")) continue;
                codeLines.add(ln.length() > 62 ? ln.substring(0, 61) + "\u2026" : ln);
                if (codeLines.size() >= 7) break;
            }
            int n = Math.min(5, this.reasons.size());
            H = 218 + n * 22 + (codeLines.isEmpty() ? 0 : 36 + codeLines.size() * 15) + 58;
            setPreferredSize(new Dimension(W, H));
            setOpaque(false);
            setFocusable(true);
            MouseAdapter ma = new MouseAdapter() {
                @Override public void mouseMoved(MouseEvent e) {
                    int h = approveR.contains(e.getPoint()) ? 1 : denyR.contains(e.getPoint()) ? 2 : closeR.contains(e.getPoint()) ? 3 : 0;
                    if (h != hover) { hover = h; setCursor(Cursor.getPredefinedCursor(h == 0 ? Cursor.DEFAULT_CURSOR : Cursor.HAND_CURSOR)); repaint(); }
                }
                @Override public void mouseExited(MouseEvent e) { hover = 0; repaint(); }
                @Override public void mousePressed(MouseEvent e) {
                    Point pt = e.getPoint();
                    if (approveR.contains(pt)) { if (onApprove != null) onApprove.run(); }
                    else if (denyR.contains(pt)) { if (onDeny != null) onDeny.run(); }
                    else if (closeR.contains(pt)) { if (onClose != null) onClose.run(); }
                    else drag = e.getPoint();
                }
                @Override public void mouseReleased(MouseEvent e) { drag = null; }
                @Override public void mouseDragged(MouseEvent e) {
                    Window w = SwingUtilities.getWindowAncestor(Panel.this);
                    if (drag != null && w != null) {
                        Point o = w.getLocation();
                        w.setLocation(o.x + e.getX() - drag.x, o.y + e.getY() - drag.y);
                    }
                }
            };
            addMouseListener(ma);
            addMouseMotionListener(ma);
        }

        private static String fit(String t, FontMetrics fm, int maxW) {
            if (fm.stringWidth(t) <= maxW) return t;
            while (t.length() > 1 && fm.stringWidth(t + "\u2026") > maxW) t = t.substring(0, t.length() - 1);
            return t + "\u2026";
        }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = (Graphics2D) g0.create();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            float pulse = 0.5f + 0.5f * (float) Math.sin(phase);
            if (!translucent) { g.setColor(BLACK); g.fillRect(0, 0, w, h); }
            RoundRectangle2D.Float shape = new RoundRectangle2D.Float(2, 2, w - 4, h - 4, 18, 18);
            g.setColor(BLACK);
            g.fill(shape);
            // red glow behind the border, breathing
            for (int i = 6; i >= 1; i--) {
                g.setColor(new Color(255, 30, 45, (int) ((12 + 22 * pulse) / i)));
                g.setStroke(new BasicStroke(i * 2.2f));
                g.draw(shape);
            }
            Shape oldClip = g.getClip();
            g.clip(shape);
            // hazard stripes
            g.setColor(new Color(0x140607));
            g.fillRect(0, 0, w, 12);
            g.setColor(RED);
            for (int x = -20; x < w + 20; x += 24) {
                Path2D.Float st = new Path2D.Float();
                st.moveTo(x, 12); st.lineTo(x + 12, 12); st.lineTo(x + 24, 0); st.lineTo(x + 12, 0); st.closePath();
                g.fill(st);
            }
            g.setClip(oldClip);
            g.setStroke(new BasicStroke(1.8f));
            g.setColor(new Color(255, 30, 45, (int) (170 + 85 * pulse)));
            g.draw(shape);

            // warning triangle
            int tx = 26, ty = 30;
            Path2D.Float tri = new Path2D.Float();
            tri.moveTo(tx + 24, ty); tri.lineTo(tx + 48, ty + 42); tri.lineTo(tx, ty + 42); tri.closePath();
            g.setColor(new Color(255, 30, 45, (int) (200 + 55 * pulse)));
            g.fill(tri);
            g.setColor(BLACK);
            g.setFont(Fnt.get(Font.BOLD, 28f));
            g.drawString("!", tx + 20, ty + 37);

            // headline
            g.setFont(Fnt.get(Font.BOLD, 28f));
            g.setColor(RED);
            g.drawString("ATTENTION", 92, 56);
            Font small = Fnt.get(Font.BOLD, 11f);
            Map<java.awt.font.TextAttribute, Object> at = new HashMap<>();
            at.put(java.awt.font.TextAttribute.TRACKING, 0.14);
            g.setFont(small.deriveFont(at));
            g.setColor(TXT);
            g.drawString("A NEW SKILL IS ASKING FOR PERMISSION", 93, 76);

            // close x
            closeR.setBounds(w - 40, 20, 24, 24);
            g.setColor(hover == 3 ? RED : DIM);
            g.setStroke(new BasicStroke(1.8f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g.drawLine(w - 34, 26, w - 22, 38); g.drawLine(w - 22, 26, w - 34, 38);

            g.setColor(new Color(255, 30, 45, 90));
            g.setStroke(new BasicStroke(1f));
            g.drawLine(24, 100, w - 24, 100);

            // skill name + description
            int y = 130;
            g.setFont(Fnt.get(Font.BOLD, 18f));
            g.setColor(Color.WHITE);
            g.drawString(fit(title, g.getFontMetrics(), w - 48), 26, y);
            g.setFont(Fnt.get(Font.PLAIN, 12f));
            g.setColor(DIM);
            y += 20;
            g.drawString(fit(desc, g.getFontMetrics(), w - 48), 26, y);

            // what it can do
            y += 32;
            g.setFont(small.deriveFont(at));
            g.setColor(RED);
            g.drawString("THIS SKILL CAN", 26, y);
            g.setFont(Fnt.get(Font.PLAIN, 13.5f));
            int n = Math.min(5, reasons.size());
            for (int i = 0; i < n; i++) {
                y += 22;
                g.setColor(RED);
                g.fillRect(28, y - 9, 8, 8);
                g.setColor(TXT);
                g.drawString(fit(reasons.get(i), g.getFontMetrics(), w - 80), 46, y);
            }

            // script preview (risky lines in red)
            if (!codeLines.isEmpty()) {
                y += 20;
                g.setFont(small.deriveFont(at));
                g.setColor(DIM);
                g.drawString("SCRIPT PREVIEW", 26, y);
                int bh = codeLines.size() * 15 + 12;
                RoundRectangle2D.Float box = new RoundRectangle2D.Float(24, y + 8, w - 48, bh, 8, 8);
                g.setColor(new Color(0x141414));
                g.fill(box);
                g.setColor(new Color(0x3A1014));
                g.draw(box);
                g.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
                int ly = y + 8 + 17;
                for (String ln : codeLines) {
                    boolean risky = SkillStore.CAUTION_RX.matcher(ln).find() || SkillStore.BLOCK_RX.matcher(ln).find();
                    g.setColor(risky ? new Color(0xFF5560) : new Color(0xB8B8B8));
                    g.drawString(fit(ln, g.getFontMetrics(), w - 70), 32, ly);
                    ly += 15;
                }
                y += 8 + bh;
            }

            // buttons
            int by = h - 66, bw = (w - 48 - 14) / 2, bh2 = 42;
            denyR.setBounds(24, by, bw, bh2);
            approveR.setBounds(24 + bw + 14, by, bw, bh2);
            RoundRectangle2D.Float dr = new RoundRectangle2D.Float(denyR.x, denyR.y, denyR.width, denyR.height, 10, 10);
            g.setColor(hover == 2 ? new Color(0x2A1013) : new Color(0x151515));
            g.fill(dr);
            g.setColor(hover == 2 ? RED : new Color(0x5A1A20));
            g.setStroke(new BasicStroke(1.6f));
            g.draw(dr);
            g.setFont(Fnt.get(Font.BOLD, 14f));
            g.setColor(TXT);
            FontMetrics fm = g.getFontMetrics();
            g.drawString("DENY", denyR.x + (denyR.width - fm.stringWidth("DENY")) / 2, denyR.y + 26);

            RoundRectangle2D.Float ar = new RoundRectangle2D.Float(approveR.x, approveR.y, approveR.width, approveR.height, 10, 10);
            g.setPaint(new GradientPaint(0, approveR.y, hover == 1 ? new Color(0xFF4150) : RED, 0, approveR.y + approveR.height, DEEP));
            g.fill(ar);
            g.setColor(new Color(255, 255, 255, hover == 1 ? 120 : 40));
            g.draw(ar);
            g.setColor(Color.WHITE);
            g.drawString("APPROVE", approveR.x + (approveR.width - fm.stringWidth("APPROVE")) / 2, approveR.y + 26);

            g.setFont(Fnt.get(Font.PLAIN, 10.5f));
            g.setColor(DIM);
            String hint = "Or say \u201Capprove\u201D. Only approve skills you trust.";
            g.drawString(hint, (w - g.getFontMetrics().stringWidth(hint)) / 2, h - 12);
            g.dispose();
        }
    }
}

final class MemoryToast {
    static final int HOLD_MS = 3400, FADE_MS = 380;
    private static JWindow win;
    private static ToastPanel panel;
    private static javax.swing.Timer tick;
    private static long shownAt;
    private static volatile boolean visible = false;
    private static boolean suspended = false;
    private static long suspendedAt = 0L;
    private static boolean translucent = false;

    /** kind 0 = learned / updated, kind 1 = recalled from memory. Safe from any thread. */
    static void show(final String head, final String sub, final int kind) {
        if (GraphicsEnvironment.isHeadless()) return;
        SwingUtilities.invokeLater(() -> {
            try {
                if (win == null) {
                    win = new JWindow();
                    win.setAlwaysOnTop(true);
                    win.setFocusableWindowState(false);
                    try { win.setAutoRequestFocus(false); } catch (Throwable ignored) {}
                    try {
                        translucent = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
                            .isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT);
                        if (translucent) win.setBackground(new Color(0, 0, 0, 0));
                    } catch (Throwable ignored) { translucent = false; }
                    panel = new ToastPanel();
                    win.setContentPane(panel);
                }
                panel.set(head, sub, kind, translucent);
                Dimension d = panel.getPreferredSize();
                win.setSize(d);
                Rectangle sb = GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
                win.setLocation(sb.x + (sb.width - d.width) / 2, sb.y + 26);
                try { win.setOpacity(1f); } catch (Throwable ignored) {}
                shownAt = System.currentTimeMillis();
                suspended = false;
                visible = true;
                if (!win.isVisible()) win.setVisible(true);
                panel.repaint();
                if (tick == null) tick = new javax.swing.Timer(30, e -> step());
                if (!tick.isRunning()) tick.start();
            } catch (Throwable ignored) {}
        });
    }

    private static void step() {
        if (suspended) return;
        long el = System.currentTimeMillis() - shownAt;
        if (el >= HOLD_MS + FADE_MS) { hideImmediate(); return; }
        float a = el <= HOLD_MS ? 1f : 1f - (float) (el - HOLD_MS) / FADE_MS;
        try { if (win != null) win.setOpacity(Math.max(0.05f, Math.min(1f, a))); } catch (Throwable ignored) {}
        if (panel != null) {
            panel.progress = el >= HOLD_MS ? 0f : 1f - (float) el / HOLD_MS;
            panel.repaint();
        }
    }

    private static void hideImmediate() {
        if (tick != null) tick.stop();
        if (win != null) win.setVisible(false);
        visible = false;
        suspended = false;
    }

    /** Hides the toast just while a screenshot is taken so it never ends up in what vision sees. */
    static boolean suspend() {
        if (!visible) return false;
        try {
            Runnable r = () -> {
                if (win != null && win.isVisible()) {
                    win.setVisible(false);
                    suspended = true;
                    suspendedAt = System.currentTimeMillis();
                }
            };
            if (SwingUtilities.isEventDispatchThread()) r.run(); else SwingUtilities.invokeAndWait(r);
            if (suspended) { Thread.sleep(110); return true; }
        } catch (Throwable ignored) {}
        return false;
    }

    static void resume() {
        SwingUtilities.invokeLater(() -> {
            if (suspended && win != null) {
                shownAt += System.currentTimeMillis() - suspendedAt;
                suspended = false;
                win.setVisible(true);
            }
        });
    }

    @SuppressWarnings("serial")
    static final class ToastPanel extends JComponent {
        String head = "", sub = "";
        int kind = 0;
        boolean translucent = false;
        volatile float progress = 1f;

        ToastPanel() { setOpaque(false); }

        void set(String h, String s, int k, boolean tr) {
            head = h == null ? "" : h; sub = s == null ? "" : s; kind = k; translucent = tr;
            progress = 1f;
        }

        private static String fit(String t, FontMetrics fm, int maxW) {
            if (fm.stringWidth(t) <= maxW) return t;
            while (t.length() > 1 && fm.stringWidth(t + "\u2026") > maxW) t = t.substring(0, t.length() - 1);
            return t + "\u2026";
        }

        @Override public Dimension getPreferredSize() {
            FontMetrics hf = getFontMetrics(Fnt.get(Font.BOLD, 14f));
            FontMetrics sf = getFontMetrics(Fnt.get(Font.PLAIN, 12f));
            int w = Math.max(hf.stringWidth(head), Math.min(380, sf.stringWidth(sub)));
            return new Dimension(Math.max(250, 62 + w + 26), 62);
        }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = UiKit.aa(g0);
            int w = getWidth(), h = getHeight();
            Color c1 = kind == 2 ? Theme.ACCENT : kind == 1 ? Theme.OK : Theme.ACCENT_INDIGO;
            Color c2 = kind == 2 ? Theme.ACCENT_BLUE : kind == 1 ? Theme.ACTIVE_TINT : Theme.ACCENT;
            if (!translucent) { g.setColor(Theme.BG); g.fillRect(0, 0, w, h); }
            RoundRectangle2D.Float shape = new RoundRectangle2D.Float(1, 1, w - 2, h - 2, 16, 16);
            g.setColor(Theme.SURFACE);
            g.fill(shape);
            g.setStroke(new BasicStroke(1.1f));
            g.setColor(Theme.BORDER);
            g.draw(shape);

            // memory orb with three linked nodes
            int ox = 16, oy = (h - 32) / 2;
            g.setPaint(new GradientPaint(ox, oy, c1, ox + 32, oy + 32, c2));
            g.fillOval(ox, oy, 32, 32);
            g.setColor(new Color(255, 255, 255, 235));
            g.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            if (kind == 2) {   // lightning bolt = a new skill
                g.fillPolygon(new int[]{ox + 18, ox + 9, ox + 15, ox + 13, ox + 23, ox + 17},
                              new int[]{oy + 6, oy + 18, oy + 18, oy + 27, oy + 14, oy + 14}, 6);
            } else {
                int ax = ox + 9, ay = oy + 20, bx = ox + 16, by = oy + 9, cx = ox + 23, cy = oy + 20;
                g.drawLine(ax, ay, bx, by); g.drawLine(bx, by, cx, cy); g.drawLine(ax, ay, cx, cy);
                g.fillOval(ax - 3, ay - 3, 6, 6); g.fillOval(bx - 3, by - 3, 6, 6); g.fillOval(cx - 3, cy - 3, 6, 6);
            }

            int tx = 62, maxW = w - tx - 18;
            g.setFont(Fnt.get(Font.BOLD, 14f));
            g.setColor(Theme.TEXT);
            g.drawString(fit(head, g.getFontMetrics(), maxW), tx, 27);
            g.setFont(Fnt.get(Font.PLAIN, 12f));
            g.setColor(Theme.TEXT2);
            g.drawString(fit(sub, g.getFontMetrics(), maxW), tx, 45);

            // time-left line
            g.setColor(Theme.alpha(c2, 0.18));
            g.fillRoundRect(tx, h - 9, maxW, 2, 2, 2);
            g.setColor(Theme.alpha(c2, 0.9));
            g.fillRoundRect(tx, h - 9, Math.max(0, (int) (maxW * progress)), 2, 2, 2);
            g.dispose();
        }
    }
}

final class ProactiveToast {
    static final int W = 340, H = 72;
    static final int HOLD_MS = 8000;
    private static JWindow win;
    private static ToastSurface panel;
    private static javax.swing.Timer tick;
    private static long shownAt;
    private static int slideTargetY;
    private static volatile boolean visible = false;
    private static volatile boolean hovered = false;
    private static boolean translucent = false;

    static void show(String title, String detail, String actionLabel, int severity, Runnable onAction) {
        if (GraphicsEnvironment.isHeadless()) return;
        SwingUtilities.invokeLater(() -> {
            try {
                if (win == null) {
                    win = new JWindow();
                    win.setAlwaysOnTop(true);
                    win.setFocusableWindowState(false);
                    try { win.setAutoRequestFocus(false); } catch (Throwable ignored) {}
                    try {
                        translucent = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
                                .isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT);
                        if (translucent) win.setBackground(new Color(0, 0, 0, 0));
                    } catch (Throwable ignored) { translucent = false; }
                    panel = new ToastSurface();
                    win.setContentPane(panel);
                }
                panel.set(title, detail, actionLabel, severity, onAction);
                win.setSize(W, H);
                GraphicsConfiguration gc = GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .getDefaultScreenDevice().getDefaultConfiguration();
                Rectangle sb = gc.getBounds();
                Insets in = Toolkit.getDefaultToolkit().getScreenInsets(gc);
                int tx = sb.x + sb.width - in.right - W - 16;
                slideTargetY = sb.y + sb.height - in.bottom - H - 16;
                win.setLocation(tx, slideTargetY + 18);
                try { win.setOpacity(1f); } catch (Throwable ignored) {}
                shownAt = System.currentTimeMillis();
                hovered = false;
                visible = true;
                if (!win.isVisible()) win.setVisible(true);
                panel.repaint();
                if (tick == null) tick = new javax.swing.Timer(20, e -> step());
                if (!tick.isRunning()) tick.start();
            } catch (Throwable ignored) {}
        });
    }

    static boolean isToastVisible() { return visible && win != null && win.isVisible(); }
    static JWindow windowForTest() { return win; }
    static void clickActionForTest() {
        if (panel != null && panel.onAction != null) {
            Runnable r = panel.onAction;
            dismissImmediate();
            r.run();
        }
    }

    static void dismissImmediate() {
        Runnable r = () -> {
            if (tick != null) tick.stop();
            if (win != null) win.setVisible(false);
            visible = false;
            hovered = false;
        };
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }

    static void disposeToast() {
        dismissImmediate();
        SwingUtilities.invokeLater(() -> {
            if (win != null) { try { win.dispose(); } catch (Throwable ignored) {} win = null; }
        });
    }

    private static void step() {
        if (win == null) return;
        long now = System.currentTimeMillis();
        long el = now - shownAt;
        if (el < 220) {
            float p = 1f - (float) Math.pow(1f - el / 220f, 3);
            int y = slideTargetY + Math.round((1f - p) * 18f);
            win.setLocation(win.getX(), y);
        } else if (win.getY() != slideTargetY) {
            win.setLocation(win.getX(), slideTargetY);
        }
        if (hovered) {
            shownAt = now - Math.min(el, 400L);
            if (panel != null) panel.repaint();
            return;
        }
        if (el >= HOLD_MS) {
            dismissImmediate();
            return;
        }
        if (panel != null) {
            panel.progress = Math.max(0f, 1f - (float) el / HOLD_MS);
            panel.repaint();
        }
    }

    @SuppressWarnings("serial")
    private static final class ToastSurface extends JComponent {
        String title = "", detail = "", actionLabel = "";
        int severity = 1;
        Runnable onAction;
        volatile float progress = 1f;
        boolean hoverClose = false, hoverAction = false;
        final Rectangle closeR = new Rectangle();
        final Rectangle actionR = new Rectangle();

        ToastSurface() {
            setOpaque(false);
            setPreferredSize(new Dimension(W, H));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseMotionListener(new MouseMotionAdapter() {
                @Override public void mouseMoved(MouseEvent e) {
                    boolean hc = closeR.contains(e.getPoint());
                    boolean ha = !actionLabel.isEmpty() && actionR.contains(e.getPoint());
                    if (hc != hoverClose || ha != hoverAction) {
                        hoverClose = hc; hoverAction = ha; repaint();
                    }
                }
            });
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hovered = true; }
                @Override public void mouseExited(MouseEvent e)  { hovered = false; hoverClose = false; hoverAction = false; repaint(); }
                @Override public void mouseClicked(MouseEvent e) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return;
                    if (closeR.contains(e.getPoint())) {
                        dismissImmediate();
                    } else if (!actionLabel.isEmpty() && actionR.contains(e.getPoint())) {
                        Runnable act = onAction;
                        dismissImmediate();
                        if (act != null) act.run();
                    }
                }
            });
        }

        void set(String t, String d, String act, int sev, Runnable cb) {
            title = t == null ? "" : t;
            detail = d == null ? "" : d;
            actionLabel = act == null ? "" : act;
            severity = sev;
            onAction = cb;
            progress = 1f;
            hoverClose = false; hoverAction = false;
        }

        private static String fit(String t, FontMetrics fm, int maxW) {
            if (t == null || maxW <= 8) return "";
            if (fm.stringWidth(t) <= maxW) return t;
            String s = t;
            while (s.length() > 1 && fm.stringWidth(s + "\u2026") > maxW) s = s.substring(0, s.length() - 1);
            return s + "\u2026";
        }

        @Override protected void paintComponent(Graphics g0) {
            Graphics2D g = UiKit.aa(g0);
            if (!translucent) { g.setColor(Theme.BG); g.fillRect(0, 0, W, H); }
            RoundRectangle2D card = new RoundRectangle2D.Float(1f, 1f, W - 2f, H - 2f, 14f, 14f);
            g.setColor(new Color(0x11131D));
            g.fill(card);
            Color sevCol = severity >= 2 ? new Color(0xEF4444) : new Color(0xF59E0B);
            g.setColor(Theme.BORDER);
            g.setStroke(new BasicStroke(1f));
            g.draw(card);

            // Status dot & left accent bar
            g.setColor(sevCol);
            g.fill(new RoundRectangle2D.Float(8f, 14f, 3f, H - 28f, 3f, 3f));

            // Vector close button (20x20 top-right)
            closeR.setBounds(W - 26, 7, 20, 20);
            if (hoverClose) {
                g.setColor(Theme.ELEVATED);
                g.fill(new RoundRectangle2D.Float(closeR.x, closeR.y, closeR.width, closeR.height, 6f, 6f));
            }
            UiKit.paintCloseX(g, closeR.x + 10f, closeR.y + 10f, 3.6f, hoverClose ? Theme.TEXT : Theme.TEXT3, 1.4f);

            int actW = 0;
            if (!actionLabel.isEmpty()) {
                g.setFont(Fnt.get(Font.BOLD, 10.5f));
                actW = Math.max(58, g.getFontMetrics().stringWidth(actionLabel) + 18);
                int ax = W - 28 - actW - 6;
                int ay = (H - 24) / 2;
                actionR.setBounds(ax, ay, actW, 24);
                RoundRectangle2D pill = new RoundRectangle2D.Float(ax + 0.5f, ay + 0.5f, actW - 1f, 23f, 23f, 23f);
                g.setColor(hoverAction ? Theme.ACCENT : Theme.alpha(Theme.ACCENT, 0.16));
                g.fill(pill);
                g.setColor(hoverAction ? Theme.ACCENT : Theme.alpha(Theme.ACCENT, 0.50));
                g.setStroke(new BasicStroke(1f));
                g.draw(pill);
                g.setColor(hoverAction ? Color.WHITE : Theme.ACTIVE_TINT);
                FontMetrics afm = g.getFontMetrics();
                g.drawString(actionLabel, ax + (actW - afm.stringWidth(actionLabel)) / 2,
                        ay + (24 + afm.getAscent() - afm.getDescent()) / 2);
            } else {
                actionR.setBounds(0, 0, 0, 0);
            }

            int tx = 20;
            int maxW = W - tx - (actW > 0 ? actW + 40 : 32);
            g.setFont(Fnt.get(Font.BOLD, 12.5f));
            g.setColor(Theme.TEXT);
            g.drawString(fit(title, g.getFontMetrics(), maxW), tx, 27);

            g.setFont(Fnt.get(Font.PLAIN, 10.8f));
            g.setColor(Theme.TEXT2);
            g.drawString(fit(detail, g.getFontMetrics(), maxW), tx, 47);

            // Auto-dismiss progress hairline
            g.setColor(Theme.alpha(sevCol, 0.22));
            g.fillRoundRect(14, H - 5, W - 28, 2, 2, 2);
            g.setColor(Theme.alpha(sevCol, 0.85));
            g.fillRoundRect(14, H - 5, Math.max(0, (int) ((W - 28) * progress)), 2, 2, 2);
            g.dispose();
        }
    }
}
