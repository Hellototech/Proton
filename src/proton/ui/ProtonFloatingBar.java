package proton.ui;

import proton.live.LiveContracts.FloatingBarActions;
import proton.live.LiveContracts.GuardPolicy;
import proton.live.LiveContracts.LiveState;
import proton.live.LiveContracts.SafetyVerdict;
import proton.live.LiveContracts.SavedWorkflow;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.plaf.basic.BasicScrollBarUI;
import javax.swing.text.JTextComponent;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import javax.swing.text.StyledDocument;
import java.awt.*;
import java.awt.event.*;
import java.awt.geom.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Floating, always-on-top, draggable frosted Midnight-Graphite live bar for PROTON.
 * Non-focus-stealing by default; temporarily acquires focus only while editing inline
 * text inputs and immediately restores non-focus-stealing on submit, blur, or Escape.
 */
public class ProtonFloatingBar {
    private static final int BAR_W = 592;
    private static final int CAPSULE_H = 60;
    private static final int STACK_GAP = 10;
    private static final int APPROVAL_H = 88;
    private static final int SAVE_CHIP_H = 44;
    private static final int DRAWER_H = 324;

    private static final int ORB_SIZE = 28;
    private static final int ORB_BUF = 56;
    private static final int ORB_CENTER_X = 30;
    private static final int CENTER_X = 56;
    private static final int BTN_SIZE = 32;
    private static final int BTN_GAP = 7;
    private static final int RIGHT_PAD = 14;
    private static final int INPUT_Y = 30;
    private static final int INPUT_H = 22;

    private static final int SAVE_CHIP_TIMEOUT_MS = 8000;
    private static final int MAX_HISTORY_ENTRIES = 200;

    // Midnight-Graphite frosted surface & WCAG AA (>= 4.5:1) muted text tokens
    private static final Color GRAPHITE_BASE = new Color(0x11131A);
    private static final Color GRAPHITE_DEEP = new Color(0x0C0E14);
    private static final Color GRAPHITE_ELEV = new Color(0x161923);
    private static final Color GRAPHITE_ELEV_BOT = new Color(0x10121A);
    private static final Color TEXT_MUTED = new Color(0x8E9BB0);
    private static final Color TEXT_PLACEHOLDER = new Color(0x808DA3);
    private static final Color AMBER_WARN = new Color(0xF59E0B);
    private static final Color AMBER_BRIGHT = new Color(0xFDE68A);
    private static final Color BORDER_SUBTLE = new Color(0x303647);
    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault());
    private static final Pattern URL_RX = Pattern.compile("https?://\\S+");

    // Fast trig & exp lookup tables for the 28px fluid shader mini-orb
    private static final int LUT_N = 2048;
    private static final int LUT_MASK = LUT_N - 1;
    private static final float TWO_PI = (float) (Math.PI * 2.0);
    private static final float HALF_PI = (float) (Math.PI * 0.5);
    private static final float RAD_TO_LUT = LUT_N / TWO_PI;
    private static final float[] SIN_LUT = new float[LUT_N];
    private static final int EXP_N = 256;
    private static final float EXP_MAX = 5.0f;
    private static final float[] EXP_LUT = new float[EXP_N];

    static {
        for (int i = 0; i < LUT_N; i++) {
            SIN_LUT[i] = (float) Math.sin((i * TWO_PI) / LUT_N);
        }
        for (int i = 0; i < EXP_N; i++) {
            float d = (i / (float) (EXP_N - 1)) * EXP_MAX;
            EXP_LUT[i] = (float) Math.exp(-d);
        }
    }

    private static float fastSin(float a) {
        int idx = (int) (a * RAD_TO_LUT);
        if (a < 0f) idx--;
        return SIN_LUT[idx & LUT_MASK];
    }

    private static float fastCos(float a) {
        return fastSin(a + HALF_PI);
    }

    private static float fastExpNeg(float d) {
        if (d <= 0f) return 1f;
        if (d >= EXP_MAX) return 0f;
        return EXP_LUT[(int) (d * ((EXP_N - 1) / EXP_MAX))];
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = Math.max(0f, Math.min(1f, (x - e0) / (e1 - e0)));
        return t * t * (3f - 2f * t);
    }

    private static final class HistoryEntry {
        final String role;
        final String text;
        final String time;

        HistoryEntry(String role, String text, long epochMs) {
            this.role = role;
            this.text = text;
            this.time = TIME_FMT.format(Instant.ofEpochMilli(epochMs));
        }
    }

    private final FloatingBarActions actions;

    // Cross-thread state snapshot
    private volatile boolean barShown = false;
    private volatile boolean hiddenForCapture = false;
    private volatile boolean disposed = false;
    private volatile LiveState liveState = LiveState.IDLE;
    private volatile String statusText = "";
    private volatile String subtitleText = "";
    private volatile float targetMicRms = 0f;
    private volatile boolean micMuted = false;
    private volatile GuardPolicy guardPolicy = GuardPolicy.SAFE;

    private volatile String pendingApprovalLabel = "";
    private volatile SafetyVerdict pendingApprovalVerdict = null;
    private volatile boolean approvalTargetOpen = false;

    private volatile boolean saveChipVisible = false;
    private volatile boolean saveChipEditing = false;
    private volatile String saveSuggestedName = "";

    private volatile boolean researchBusy = false;
    private volatile String researchMarkdown = "";

    private final List<HistoryEntry> historyEntries = Collections.synchronizedList(new ArrayList<>());
    private volatile List<SavedWorkflow> workflowList = Collections.emptyList();

    // EDT-owned Swing state
    private JDialog win;
    private JPanel rootPanel;
    private CapsulePanel capsulePanel;
    private JTextField whisperField;

    private ApprovalBannerPanel approvalPanel;
    private SaveWorkflowChipPanel saveChipPanel;
    private DrawerPanel drawerPanel;

    private javax.swing.Timer animTimer;
    private javax.swing.Timer saveChipTimer;

    private boolean translucent = false;
    private boolean userDragged = false;
    private int anchorX = 0;
    private int anchorBottomY = 0;
    private long focusActivatedAtMs = 0L;

    private boolean drawerOpen = false;
    private int activeTabIndex = 0; // 0 = Chat History, 1 = Workflows, 2 = Research

    // Capsule pointer state
    private boolean overMic = false;
    private boolean overShield = false;
    private boolean overDrawer = false;
    private boolean overEnd = false;
    private final Rectangle micRect = new Rectangle();
    private final Rectangle shieldRect = new Rectangle();
    private final Rectangle drawerRect = new Rectangle();
    private final Rectangle endRect = new Rectangle();

    // Animation state (EDT)
    private float approvalProgress = 0f;
    private float smoothMic = 0f;
    private float smoothSpeak = 0f;
    private float smoothAct = 0f;
    private float smoothThink = 0f;
    private float smoothApproval = 0f;
    private float smoothErr = 0f;
    private float shaderTime = 0f;
    private long lastTickNanos = 0L;

    private final BufferedImage orbImg = new BufferedImage(ORB_BUF, ORB_BUF, BufferedImage.TYPE_INT_ARGB);
    private final int[] orbPixels = ((DataBufferInt) orbImg.getRaster().getDataBuffer()).getData();

    public ProtonFloatingBar(FloatingBarActions actions) {
        this.actions = actions;
    }

    public void showBar() {
        this.disposed = false;
        this.barShown = true;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (!barShown || disposed) return;
            ensureWindowOnEdt();
            if (!userDragged) {
                initBottomCenterAnchorOnEdt();
            }
            relayoutWindowOnEdt();
            lastTickNanos = System.nanoTime();
            if (!hiddenForCapture && !win.isVisible()) {
                win.setVisible(true);
            }
            if (!hiddenForCapture && animTimer != null && !animTimer.isRunning()) {
                animTimer.start();
            }
            refreshAllPanelsOnEdt();
        });
    }

    public void hideBar() {
        this.barShown = false;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            restoreNonFocusStealingOnEdt();
            stopSaveChipTimerOnEdt();
            saveChipVisible = false;
            saveChipEditing = false;
            approvalTargetOpen = false;
            approvalProgress = 0f;
            drawerOpen = false;
            clearCapsulePointerState();
            if (animTimer != null && animTimer.isRunning()) {
                animTimer.stop();
            }
            if (win != null && win.isVisible()) {
                win.setVisible(false);
            }
        });
    }

    public void dispose() {
        this.disposed = true;
        this.barShown = false;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            stopSaveChipTimerOnEdt();
            if (animTimer != null) {
                animTimer.stop();
                animTimer = null;
            }
            if (win != null) {
                try { win.setVisible(false); } catch (Throwable ignored) {}
                try { win.dispose(); } catch (Throwable ignored) {}
                win = null;
            }
            rootPanel = null;
            capsulePanel = null;
            whisperField = null;
            approvalPanel = null;
            saveChipPanel = null;
            drawerPanel = null;
        });
    }

    public void setHiddenForCapture(boolean hidden) {
        this.hiddenForCapture = hidden;
        if (GraphicsEnvironment.isHeadless()) return;
        Runnable task = () -> {
            if (win == null || disposed) return;
            if (hidden) {
                if (animTimer != null && animTimer.isRunning()) animTimer.stop();
                if (win.isVisible()) win.setVisible(false);
            } else if (barShown) {
                relayoutWindowOnEdt();
                lastTickNanos = System.nanoTime();
                if (!win.isVisible()) win.setVisible(true);
                if (animTimer != null && !animTimer.isRunning()) animTimer.start();
                if (rootPanel != null) rootPanel.repaint();
            }
        };
        if (hidden && !SwingUtilities.isEventDispatchThread()) {
            try {
                SwingUtilities.invokeAndWait(task);
            } catch (Throwable ignored) {
                SwingUtilities.invokeLater(task);
            }
        } else {
            onEdt(task);
        }
    }

    public void setLiveState(LiveState state, String statusText) {
        this.liveState = state != null ? state : LiveState.IDLE;
        this.statusText = statusText == null ? "" : normalizeSingleLine(statusText);
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (capsulePanel != null && win != null && win.isVisible()) {
                capsulePanel.repaint();
            }
        });
    }

    public void setMicLevel(float rms) {
        float clamped = Float.isNaN(rms) ? 0f : Math.max(0f, Math.min(1f, rms));
        this.targetMicRms = clamped;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (capsulePanel != null && win != null && win.isVisible()) {
                capsulePanel.repaint();
            }
        });
    }

    public void setMicMuted(boolean muted) {
        this.micMuted = muted;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (capsulePanel != null && win != null && win.isVisible()) {
                capsulePanel.repaint();
            }
        });
    }

    public void setGuardPolicy(GuardPolicy policy) {
        this.guardPolicy = policy != null ? policy : GuardPolicy.SAFE;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (capsulePanel != null && win != null && win.isVisible()) {
                capsulePanel.repaint();
            }
        });
    }

    public void updateCaption(String text) {
        setSubtitle(text);
    }

    public void setSubtitle(String subtitle) {
        this.subtitleText = subtitle == null ? "" : normalizeSingleLine(subtitle);
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (capsulePanel != null && win != null && win.isVisible()) {
                capsulePanel.repaint();
            }
        });
    }

    public void appendHistory(String role, String text) {
        String cleanRole = (role == null || role.trim().isEmpty()) ? "PROTON" : role.trim();
        String cleanText = text == null ? "" : text.trim();
        if (cleanText.isEmpty()) return;

        HistoryEntry entry = new HistoryEntry(cleanRole, cleanText, System.currentTimeMillis());
        synchronized (historyEntries) {
            historyEntries.add(entry);
            while (historyEntries.size() > MAX_HISTORY_ENTRIES) {
                historyEntries.remove(0);
            }
        }
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (drawerPanel != null) {
                drawerPanel.appendHistoryEntryOnEdt(entry);
            }
        });
    }

    public void showApprovalBanner(String targetLabel, SafetyVerdict verdict) {
        this.pendingApprovalLabel = targetLabel == null ? "" : targetLabel.trim();
        this.pendingApprovalVerdict = verdict;
        this.approvalTargetOpen = true;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (win == null && barShown && !disposed) {
                ensureWindowOnEdt();
            }
            if (approvalPanel != null) {
                approvalPanel.bindVerdict(pendingApprovalLabel, pendingApprovalVerdict);
                approvalPanel.setVisible(true);
            }
            if (animTimer != null && !animTimer.isRunning() && !hiddenForCapture) {
                lastTickNanos = System.nanoTime();
                animTimer.start();
            }
            relayoutWindowOnEdt();
        });
    }

    public void clearApprovalBanner() {
        this.approvalTargetOpen = false;
        this.pendingApprovalLabel = "";
        this.pendingApprovalVerdict = null;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (win != null && win.isVisible() && animTimer != null) {
                if (!animTimer.isRunning() && !hiddenForCapture) {
                    lastTickNanos = System.nanoTime();
                    animTimer.start();
                }
            } else {
                approvalProgress = 0f;
                if (approvalPanel != null) approvalPanel.setVisible(false);
                relayoutWindowOnEdt();
            }
        });
    }

    public void showSaveWorkflowChip(String suggestedName) {
        String clean = suggestedName == null ? "" : normalizeSingleLine(suggestedName);
        if (clean.isEmpty()) clean = "Live Workflow";
        this.saveSuggestedName = clean;
        this.saveChipVisible = true;
        this.saveChipEditing = false;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (win == null && barShown && !disposed) {
                ensureWindowOnEdt();
            }
            if (saveChipPanel != null) {
                saveChipPanel.openWithSuggestion(saveSuggestedName);
                saveChipPanel.setVisible(true);
            }
            startSaveChipTimerOnEdt();
            relayoutWindowOnEdt();
        });
    }

    public void setWorkflows(List<SavedWorkflow> workflows) {
        this.workflowList = workflows == null ? Collections.emptyList() : new ArrayList<>(workflows);
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (drawerPanel != null) {
                drawerPanel.rebuildWorkflowsOnEdt(this.workflowList);
            }
        });
    }

    public void setResearchResult(String markdown) {
        this.researchMarkdown = markdown == null ? "" : markdown;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (drawerPanel != null) {
                drawerPanel.setResearchMarkdownOnEdt(this.researchMarkdown);
            }
        });
    }

    public void setResearchBusy(boolean busy) {
        this.researchBusy = busy;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (drawerPanel != null) {
                drawerPanel.setResearchBusyOnEdt(busy);
            }
        });
    }

    public void refreshTheme() {
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(this::refreshAllPanelsOnEdt);
    }

    private void refreshAllPanelsOnEdt() {
        if (win == null) return;
        if (!translucent) {
            win.setBackground(Theme.BG);
        }
        if (whisperField != null) {
            whisperField.setForeground(Theme.TEXT);
            whisperField.setCaretColor(Theme.ACCENT);
        }
        if (saveChipPanel != null) saveChipPanel.refreshThemeOnEdt();
        if (approvalPanel != null) approvalPanel.refreshThemeOnEdt();
        if (drawerPanel != null) drawerPanel.refreshThemeOnEdt();
        if (rootPanel != null) rootPanel.repaint();
    }

    private static void onEdt(Runnable r) {
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }

    private static String normalizeSingleLine(String s) {
        return s == null ? "" : s.replace('\r', ' ').replace('\n', ' ').trim();
    }

    private void ensureWindowOnEdt() {
        if (win != null) return;
        win = new JDialog((Frame) null, false);
        win.setUndecorated(true);
        try { win.setType(Window.Type.UTILITY); } catch (Throwable ignored) {}
        win.setAlwaysOnTop(true);
        win.setFocusableWindowState(false);
        try { win.setAutoRequestFocus(false); } catch (Throwable ignored) {}
        try {
            translucent = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
                    .isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT);
            if (translucent) win.setBackground(new Color(0, 0, 0, 0));
            else win.setBackground(Theme.BG);
        } catch (Throwable ignored) {
            translucent = false;
            win.setBackground(Theme.BG);
        }

        rootPanel = new JPanel(null);
        rootPanel.setOpaque(false);

        capsulePanel = new CapsulePanel();
        whisperField = createInlineTextField("Whisper to guide PROTON\u2026", 12.2f);
        whisperField.addActionListener(e -> submitWhisperOnEdt());
        bindInlineFieldBehavior(whisperField, () -> {
            whisperField.setText("");
            restoreNonFocusStealingOnEdt();
        });
        capsulePanel.add(whisperField);

        approvalPanel = new ApprovalBannerPanel();
        approvalPanel.setVisible(false);
        if (approvalTargetOpen) {
            approvalPanel.bindVerdict(pendingApprovalLabel, pendingApprovalVerdict);
            approvalPanel.setVisible(true);
            approvalProgress = 1f;
        }

        saveChipPanel = new SaveWorkflowChipPanel();
        saveChipPanel.setVisible(saveChipVisible);
        if (saveChipVisible) {
            saveChipPanel.openWithSuggestion(saveSuggestedName);
        }

        drawerPanel = new DrawerPanel();
        drawerPanel.setVisible(drawerOpen);
        drawerPanel.hydrateInitialStateOnEdt();

        rootPanel.add(drawerPanel);
        rootPanel.add(saveChipPanel);
        rootPanel.add(approvalPanel);
        rootPanel.add(capsulePanel);

        win.setContentPane(rootPanel);
        win.addWindowFocusListener(new WindowAdapter() {
            @Override
            public void windowLostFocus(WindowEvent e) {
                if (System.currentTimeMillis() - focusActivatedAtMs > 160L) {
                    restoreNonFocusStealingOnEdt();
                }
            }
        });

        animTimer = new javax.swing.Timer(24, e -> tickAnimationOnEdt());
        animTimer.setCoalesce(true);

        ToolTipManager.sharedInstance().setInitialDelay(450);
    }

    private JTextField createInlineTextField(String placeholder, float fontSize) {
        JTextField field = new JTextField() {
            @Override
            protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                if (getText().isEmpty()) {
                    Graphics2D g2 = UiKit.aa(g);
                    g2.setFont(getFont());
                    g2.setColor(TEXT_PLACEHOLDER);
                    FontMetrics fm = g2.getFontMetrics();
                    Insets ins = getInsets();
                    int ty = (getHeight() + fm.getAscent() - fm.getDescent()) / 2;
                    g2.drawString(placeholder, ins.left + 1, ty);
                    g2.dispose();
                }
            }
        };
        field.setOpaque(false);
        field.setBorder(new EmptyBorder(2, 8, 2, 8));
        field.setFont(Fnt.get(Font.PLAIN, fontSize));
        field.setForeground(Theme.TEXT);
        field.setCaretColor(Theme.ACCENT);
        return field;
    }

    private void bindInlineFieldBehavior(JTextField field, Runnable onEscape) {
        field.addMouseListener(new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
                enableTemporaryFocusOnEdt(field);
            }
        });
        field.addFocusListener(new FocusAdapter() {
            @Override
            public void focusGained(FocusEvent e) {
                if (capsulePanel != null) capsulePanel.repaint();
                if (drawerPanel != null) drawerPanel.repaint();
                if (saveChipPanel != null) saveChipPanel.repaint();
            }

            @Override
            public void focusLost(FocusEvent e) {
                SwingUtilities.invokeLater(() -> {
                    if (win == null) return;
                    Component owner = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
                    if (owner == null || !SwingUtilities.isDescendingFrom(owner, win)) {
                        restoreNonFocusStealingOnEdt();
                    }
                });
            }
        });
        field.getInputMap(JComponent.WHEN_FOCUSED).put(
                KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "proton-inline-esc");
        field.getActionMap().put("proton-inline-esc", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent e) {
                onEscape.run();
            }
        });
    }

    private void enableTemporaryFocusOnEdt(JTextComponent target) {
        if (win == null || target == null) return;
        focusActivatedAtMs = System.currentTimeMillis();
        if (!win.getFocusableWindowState()) {
            win.setFocusableWindowState(true);
        }
        SwingUtilities.invokeLater(() -> {
            if (win == null || !win.isVisible()) return;
            win.toFront();
            win.requestFocus();
            target.requestFocusInWindow();
        });
    }

    private void restoreNonFocusStealingOnEdt() {
        if (win == null) return;
        Component focusOwner = KeyboardFocusManager.getCurrentKeyboardFocusManager().getFocusOwner();
        if (focusOwner != null && SwingUtilities.isDescendingFrom(focusOwner, win)) {
            KeyboardFocusManager.getCurrentKeyboardFocusManager().clearGlobalFocusOwner();
        }
        if (win.getFocusableWindowState()) {
            win.setFocusableWindowState(false);
        }
        try { win.setAutoRequestFocus(false); } catch (Throwable ignored) {}
        if (capsulePanel != null) capsulePanel.repaint();
        if (saveChipPanel != null) saveChipPanel.repaint();
        if (drawerPanel != null) drawerPanel.repaint();
    }

    private void submitWhisperOnEdt() {
        if (whisperField == null) return;
        String text = whisperField.getText() == null ? "" : whisperField.getText().trim();
        whisperField.setText("");
        restoreNonFocusStealingOnEdt();
        if (!text.isEmpty() && actions != null) {
            actions.sendText(text);
        }
    }

    private void startSaveChipTimerOnEdt() {
        stopSaveChipTimerOnEdt();
        saveChipTimer = new javax.swing.Timer(SAVE_CHIP_TIMEOUT_MS, e -> {
            if (!saveChipEditing) {
                dismissSaveChipOnEdt();
            }
        });
        saveChipTimer.setRepeats(false);
        saveChipTimer.start();
    }

    private void stopSaveChipTimerOnEdt() {
        if (saveChipTimer != null) {
            saveChipTimer.stop();
            saveChipTimer = null;
        }
    }

    private void dismissSaveChipOnEdt() {
        stopSaveChipTimerOnEdt();
        saveChipVisible = false;
        saveChipEditing = false;
        if (saveChipPanel != null) saveChipPanel.setVisible(false);
        restoreNonFocusStealingOnEdt();
        relayoutWindowOnEdt();
    }

    private void initBottomCenterAnchorOnEdt() {
        try {
            GraphicsConfiguration gc = GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice().getDefaultConfiguration();
            Rectangle sb = gc.getBounds();
            Insets insets = Toolkit.getDefaultToolkit().getScreenInsets(gc);
            int bottomPad = Math.max(20, insets.bottom + 14);
            anchorX = sb.x + (sb.width - BAR_W) / 2;
            anchorBottomY = sb.y + sb.height - bottomPad;
        } catch (Throwable ignored) {
            anchorX = 400;
            anchorBottomY = 760;
        }
    }

    private Rectangle currentScreenBounds() {
        try {
            GraphicsDevice[] devs = GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices();
            for (GraphicsDevice gd : devs) {
                Rectangle b = gd.getDefaultConfiguration().getBounds();
                if (b.contains(anchorX + BAR_W / 2, anchorBottomY - CAPSULE_H / 2)) {
                    return b;
                }
            }
            return GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
        } catch (Throwable ignored) {
            return new Rectangle(0, 0, 1920, 1080);
        }
    }

    private void clampAnchorOnEdt() {
        Rectangle sb = currentScreenBounds();
        int minX = sb.x + 8;
        int maxX = sb.x + sb.width - BAR_W - 8;
        int minBottomY = sb.y + CAPSULE_H + 8;
        int maxBottomY = sb.y + sb.height - 8;
        anchorX = Math.max(minX, Math.min(maxX, anchorX));
        anchorBottomY = Math.max(minBottomY, Math.min(maxBottomY, anchorBottomY));
    }

    private void relayoutWindowOnEdt() {
        if (win == null || rootPanel == null || capsulePanel == null) return;
        clampAnchorOnEdt();

        int approvalH = (approvalProgress > 0.01f) ? Math.round(APPROVAL_H * approvalProgress) : 0;
        int chipH = saveChipVisible ? SAVE_CHIP_H : 0;
        int drawerH = drawerOpen ? DRAWER_H : 0;

        int totalH = CAPSULE_H;
        if (approvalH > 0) totalH += approvalH + STACK_GAP;
        if (chipH > 0) totalH += chipH + STACK_GAP;
        if (drawerH > 0) totalH += drawerH + STACK_GAP;

        Rectangle sb = currentScreenBounds();
        int winY = Math.max(sb.y + 8, anchorBottomY - totalH);

        int curY = 0;
        if (drawerPanel != null) {
            if (drawerH > 0) {
                drawerPanel.setBounds(0, curY, BAR_W, drawerH);
                drawerPanel.setVisible(true);
                curY += drawerH + STACK_GAP;
            } else {
                drawerPanel.setVisible(false);
            }
        }

        if (saveChipPanel != null) {
            if (chipH > 0) {
                saveChipPanel.setBounds(0, curY, BAR_W, chipH);
                saveChipPanel.setVisible(true);
                curY += chipH + STACK_GAP;
            } else {
                saveChipPanel.setVisible(false);
            }
        }

        if (approvalPanel != null) {
            if (approvalH > 0) {
                approvalPanel.setBounds(0, curY, BAR_W, approvalH);
                approvalPanel.setVisible(true);
                curY += approvalH + STACK_GAP;
            } else {
                approvalPanel.setVisible(false);
            }
        }

        capsulePanel.setBounds(0, curY, BAR_W, CAPSULE_H);
        capsulePanel.updateControlBounds(BAR_W, CAPSULE_H);
        if (whisperField != null) {
            int centerW = Math.max(120, (micRect.x - 16) - CENTER_X);
            whisperField.setBounds(CENTER_X, INPUT_Y, centerW, INPUT_H);
        }

        win.setBounds(anchorX, winY, BAR_W, totalH);
        rootPanel.revalidate();
        rootPanel.repaint();
    }

    private void clearCapsulePointerState() {
        overMic = false;
        overShield = false;
        overDrawer = false;
        overEnd = false;
    }

    private void tickAnimationOnEdt() {
        if (win == null || hiddenForCapture || !barShown) {
            if (animTimer != null && animTimer.isRunning() && (hiddenForCapture || !barShown)) {
                animTimer.stop();
            }
            return;
        }
        long nowNanos = System.nanoTime();
        if (lastTickNanos == 0L) lastTickNanos = nowNanos;
        float dt = (float) ((nowNanos - lastTickNanos) / 1e9);
        if (dt <= 0f) dt = 0.024f;
        if (dt > 0.06f) dt = 0.06f;
        lastTickNanos = nowNanos;

        float rawMic = micMuted ? 0f : targetMicRms;
        float micRate = Math.min(1f, dt * (rawMic > smoothMic ? 18f : 9f));
        smoothMic += (rawMic - smoothMic) * micRate;

        LiveState st = this.liveState;
        float tgtSpeak = st == LiveState.SPEAKING ? 1f : 0f;
        float tgtAct = st == LiveState.ACTING ? 1f : 0f;
        float tgtThink = st == LiveState.THINKING ? 1f : 0f;
        float tgtApprove = st == LiveState.AWAITING_APPROVAL ? 1f : 0f;
        float tgtErr = st == LiveState.ERROR ? 1f : 0f;

        float stateRate = Math.min(1f, dt * 8.5f);
        smoothSpeak += (tgtSpeak - smoothSpeak) * stateRate;
        smoothAct += (tgtAct - smoothAct) * stateRate;
        smoothThink += (tgtThink - smoothThink) * stateRate;
        smoothApproval += (tgtApprove - smoothApproval) * stateRate;
        smoothErr += (tgtErr - smoothErr) * stateRate;

        float speedMul = 1.0f
                + (st == LiveState.LISTENING ? 0.55f : 0f)
                + (st == LiveState.CONNECTING ? 0.90f : 0f)
                + 0.85f * smoothSpeak
                + 1.15f * smoothAct
                + 1.05f * smoothThink
                + 0.70f * smoothMic;
        shaderTime += dt * speedMul;
        if (shaderTime > 10000f) shaderTime = 0f;

        float prevApp = approvalProgress;
        float tgtApp = approvalTargetOpen ? 1f : 0f;
        if (Math.abs(tgtApp - approvalProgress) > 0.004f) {
            approvalProgress += (tgtApp - approvalProgress) * Math.min(1f, dt * 13f);
            if (Math.abs(tgtApp - approvalProgress) <= 0.01f) {
                approvalProgress = tgtApp;
            }
            if (Math.round(prevApp * APPROVAL_H) != Math.round(approvalProgress * APPROVAL_H)
                    || approvalProgress == 0f || approvalProgress == 1f) {
                relayoutWindowOnEdt();
            }
            if (approvalPanel != null) approvalPanel.repaint();
        }

        if (capsulePanel != null && win.isVisible()) {
            capsulePanel.repaint();
        }
        if (researchBusy && drawerOpen && activeTabIndex == 2 && drawerPanel != null) {
            drawerPanel.repaint();
        }
    }

    private void renderMiniOrb(LiveState st) {
        final float t = shaderTime;
        final float mic = smoothMic;
        final float spk = smoothSpeak;
        final float act = smoothAct;
        final float thk = smoothThink;
        final float apr = smoothApproval;
        final float err = smoothErr;

        Color basePri = Theme.mix(Theme.ACCENT_BLUE, Theme.ACCENT, 0.55f);
        Color baseSec = Theme.mix(Theme.ACCENT_INDIGO, Theme.ACCENT_BLUE, 0.50f);

        if (mic > 0.06f && st == LiveState.LISTENING) {
            float boost = Math.min(1f, mic * 1.45f);
            basePri = Theme.mix(basePri, Theme.CYAN_BRIGHT, 0.65f * boost);
            baseSec = Theme.mix(baseSec, Theme.ACCENT, 0.55f * boost);
        }
        if (spk > 0.02f) {
            basePri = Theme.mix(basePri, Theme.mix(Theme.ACCENT, Theme.ACTIVE_TINT, 0.45f), spk);
            baseSec = Theme.mix(baseSec, Theme.ACCENT_INDIGO, spk * 0.72f);
        }
        if (thk > 0.02f) {
            basePri = Theme.mix(basePri, Theme.ACCENT_INDIGO, thk * 0.85f);
            baseSec = Theme.mix(baseSec, Theme.ACCENT, thk * 0.65f);
        }
        if (act > 0.02f) {
            basePri = Theme.mix(basePri, Theme.CYAN_BRIGHT, act);
            baseSec = Theme.mix(baseSec, new Color(0x0891B2), act);
        }
        if (apr > 0.02f) {
            basePri = Theme.mix(basePri, AMBER_WARN, apr);
            baseSec = Theme.mix(baseSec, new Color(0xD97706), apr);
        }
        if (err > 0.02f) {
            basePri = Theme.mix(basePri, Theme.ERR, err);
            baseSec = Theme.mix(baseSec, new Color(0x991B1B), err);
        }
        if (micMuted && st == LiveState.LISTENING) {
            basePri = Theme.mix(basePri, TEXT_MUTED, 0.45f);
            baseSec = Theme.mix(baseSec, Theme.GREY, 0.55f);
        }

        final float priR = basePri.getRed(), priG = basePri.getGreen(), priB = basePri.getBlue();
        final float secR = baseSec.getRed() * 0.65f, secG = baseSec.getGreen() * 0.65f, secB = baseSec.getBlue() * 0.80f;
        final float haloR = priR * 0.72f + secR * 0.28f;
        final float haloG = priG * 0.72f + secG * 0.28f;
        final float haloB = priB * 0.72f + secB * 0.28f;

        final float rimBoost = 1.0f + 0.35f * mic + 0.30f * spk + 0.28f * act + 0.22f * thk;
        final float causticBoost = 1.0f + 0.34f * spk + 0.30f * act + 0.22f * mic;

        final float cosY = fastCos(t * 0.28f), sinY = fastSin(t * 0.28f);
        final float cosX = fastCos(t * 0.19f), sinX = fastSin(t * 0.19f);
        final float t65 = t * 0.65f, t52 = t * 0.52f;

        final float half = ORB_BUF * 0.5f;
        final float radius = ORB_BUF * 0.38f;
        final float invR = 1.0f / radius;

        for (int py = 0; py < ORB_BUF; py++) {
            float y = (py - half) * invR;
            float y2 = y * y;
            int row = py * ORB_BUF;

            for (int px = 0; px < ORB_BUF; px++) {
                float x = (px - half) * invR;
                float r2 = x * x + y2;

                if (r2 >= 1.56f) {
                    orbPixels[row + px] = 0;
                    continue;
                }

                float r = (float) Math.sqrt(r2);
                float invD = r > 1e-4f ? (1.0f / r) : 0f;
                float nxRim = x * invD, nyRim = y * invD;
                float dirGlow = Math.max(0.25f, Math.min(1.22f, 0.80f - 0.44f * nxRim - 0.40f * nyRim));

                if (r >= 1.0f) {
                    float edgeFade = 1.0f - smoothstep(1.04f, 1.24f, r);
                    float glow = fastExpNeg((r - 1.0f) * 8.2f)
                            * (0.42f + 0.20f * (mic + spk * 0.65f + act * 0.55f + apr * 0.5f))
                            * dirGlow * edgeFade;
                    int ia = Math.max(0, Math.min(255, Math.round(glow * 255f)));
                    if (ia == 0) {
                        orbPixels[row + px] = 0;
                    } else {
                        int ir = Math.max(0, Math.min(255, (int) haloR));
                        int ig = Math.max(0, Math.min(255, (int) haloG));
                        int ib = Math.max(0, Math.min(255, (int) haloB));
                        orbPixels[row + px] = (ia << 24) | (ir << 16) | (ig << 8) | ib;
                    }
                    continue;
                }

                float nz = (float) Math.sqrt(Math.max(0f, 1.0f - r2));
                float tx = x * cosY - nz * sinY;
                float tz = x * sinY + nz * cosY;
                float vy = y * cosX - tz * sinX;
                float vz = y * sinX + tz * cosX;

                float u = 0.74f * tx - 0.67f * vy;
                float v = 0.67f * tx + 0.74f * vy;

                float warp = 0.32f * fastSin(u * 1.5f + vz * 1.7f + t65)
                        + 0.18f * fastCos(u * 2.2f - v * 2.0f - t52);
                float w1 = fastSin((v + warp) * 4.2f + vz * 1.5f + t * 0.55f);
                float e1 = 1.0f - Math.abs(w1);
                float e1_3 = e1 * e1 * e1;
                float edge1 = e1_3 * e1_3;
                float veil1 = Math.max(0f, w1);
                veil1 = veil1 * veil1 * 0.42f;

                float fresnel = 1.0f - nz;
                float fres2 = fresnel * fresnel;
                float shellBias = 0.18f + 0.82f * fres2;
                float pocket = Math.max(0f, Math.min(1f, 0.52f + 0.50f * (x * 0.65f + y * 0.65f - nz * 0.35f)));
                float litMask = shellBias * (1.0f - 0.74f * pocket);

                float rimSharp = fres2 * fres2;
                float rimDir = Math.max(0.20f, Math.min(1.22f, 0.82f - 0.44f * x - 0.40f * y));
                float crestFold = edge1 * (0.42f + 0.80f * litMask);
                float rimEdge = rimSharp * rimDir;

                float caustic = Math.max(0f, edge1 * (0.48f + 0.72f * litMask) + rimEdge * 0.85f - 0.60f);
                float flare = Math.min(1.35f, caustic * caustic * 3.0f) * causticBoost;

                float secW = veil1 * litMask + fres2 * 0.42f * rimDir;
                float priW = (crestFold + rimEdge) * rimBoost;

                float rCol = Math.min(255f, 3f + secR * secW + priR * priW + 230f * flare);
                float gCol = Math.min(255f, 5f + secG * secW + priG * priW + 244f * flare);
                float bCol = Math.min(255f, 10f + secB * secW + priB * priW + 255f * flare);
                float alphaF = 1.0f;

                if (r > 0.94f) {
                    float fz = smoothstep(0.94f, 1.0f, r);
                    float outerA = 0.44f * dirGlow;
                    alphaF = 1.0f + (outerA - 1.0f) * fz;
                    float denom = Math.max(0.02f, alphaF);
                    rCol = (rCol * (1f - fz) + haloR * outerA * fz) / denom;
                    gCol = (gCol * (1f - fz) + haloG * outerA * fz) / denom;
                    bCol = (bCol * (1f - fz) + haloB * outerA * fz) / denom;
                }

                int ir = Math.max(0, Math.min(255, (int) rCol));
                int ig = Math.max(0, Math.min(255, (int) gCol));
                int ib = Math.max(0, Math.min(255, (int) bCol));
                int ia = Math.max(0, Math.min(255, Math.round(alphaF * 255f)));
                orbPixels[row + px] = (ia << 24) | (ir << 16) | (ig << 8) | ib;
            }
        }
    }

    private static String fitText(String text, FontMetrics fm, int maxW) {
        if (text == null || text.isEmpty() || maxW <= 12) return "";
        if (fm.stringWidth(text) <= maxW) return text;
        String s = text;
        while (s.length() > 1 && fm.stringWidth(s + "\u2026") > maxW) {
            s = s.substring(0, s.length() - 1);
        }
        return s + "\u2026";
    }

    private static String defaultStateLabel(LiveState st) {
        if (st == null) return "Ready";
        switch (st) {
            case CONNECTING: return "Connecting to PROTON Live\u2026";
            case LISTENING: return "Listening\u2026";
            case SPEAKING: return "PROTON speaking\u2026";
            case THINKING: return "Thinking\u2026";
            case ACTING: return "Acting on screen\u2026";
            case AWAITING_APPROVAL: return "Awaiting your safety approval";
            case ERROR: return "Live session error";
            default: return "PROTON Live ready";
        }
    }

    private Color stateAccentColor(LiveState st) {
        if (st == LiveState.ACTING) return Theme.CYAN_BRIGHT;
        if (st == LiveState.AWAITING_APPROVAL) return AMBER_WARN;
        if (st == LiveState.THINKING) return Theme.ACCENT_INDIGO;
        if (st == LiveState.ERROR) return Theme.ERR;
        return Theme.ACCENT;
    }

    private static void paintFrostedCard(Graphics2D g2, int w, int h, float arc, Color rimTint, boolean elevated) {
        RoundRectangle2D body = new RoundRectangle2D.Float(0.75f, 0.75f, w - 1.5f, h - 1.5f, arc, arc);
        Color topCol = elevated ? GRAPHITE_ELEV : GRAPHITE_BASE;
        Color botCol = elevated ? GRAPHITE_ELEV_BOT : GRAPHITE_DEEP;
        GradientPaint bg = new GradientPaint(
                0f, 1f, Theme.alpha(topCol, 0.94),
                0f, h - 1f, Theme.alpha(botCol, 0.97));
        g2.setPaint(bg);
        g2.fill(body);

        Shape oldClip = g2.getClip();
        g2.setClip(body);
        GradientPaint sheen = new GradientPaint(
                0f, 0.75f, new Color(255, 255, 255, 16),
                0f, Math.min(h * 0.42f, 34f), new Color(255, 255, 255, 0));
        g2.setPaint(sheen);
        g2.fillRect(0, 0, w, Math.min(h, 36));
        g2.setClip(oldClip);

        Color rimTop = Theme.mix(new Color(255, 255, 255, 38), Theme.alpha(rimTint, 0.46), 0.34f);
        Color rimBot = new Color(255, 255, 255, 18);
        g2.setPaint(new GradientPaint(0f, 0.75f, rimTop, 0f, h - 0.75f, rimBot));
        g2.setStroke(new BasicStroke(1.0f));
        g2.draw(body);
    }

    // -------------------------------------------------------------------------
    // Primary Capsule
    // -------------------------------------------------------------------------
    @SuppressWarnings("serial")
    private final class CapsulePanel extends JComponent {
        private int pressScreenX, pressScreenY;
        private int dragStartAnchorX, dragStartBottomY;
        private boolean dragging = false;

        CapsulePanel() {
            setOpaque(false);
            setLayout(null);
            setToolTipText("");
            MouseAdapter ma = new MouseAdapter() {
                @Override
                public void mouseExited(MouseEvent e) {
                    if (!contains(e.getPoint())) {
                        clearCapsulePointerState();
                        setCursor(Cursor.getDefaultCursor());
                        repaint();
                    }
                }

                @Override
                public void mouseMoved(MouseEvent e) {
                    updatePointerTargets(e.getPoint());
                }

                @Override
                public void mousePressed(MouseEvent e) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return;
                    pressScreenX = e.getXOnScreen();
                    pressScreenY = e.getYOnScreen();
                    dragStartAnchorX = anchorX;
                    dragStartBottomY = anchorBottomY;
                    dragging = false;
                }

                @Override
                public void mouseDragged(MouseEvent e) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return;
                    int dx = e.getXOnScreen() - pressScreenX;
                    int dy = e.getYOnScreen() - pressScreenY;
                    if (!dragging && Math.hypot(dx, dy) > 4.0) {
                        dragging = true;
                    }
                    if (dragging) {
                        userDragged = true;
                        anchorX = dragStartAnchorX + dx;
                        anchorBottomY = dragStartBottomY + dy;
                        relayoutWindowOnEdt();
                    }
                }

                @Override
                public void mouseReleased(MouseEvent e) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return;
                    boolean wasDragged = dragging;
                    dragging = false;
                    if (wasDragged) return;

                    Point pt = e.getPoint();
                    if (micRect.contains(pt)) {
                        if (actions != null) actions.toggleMic();
                    } else if (shieldRect.contains(pt)) {
                        if (actions != null) actions.toggleGuardPolicy();
                    } else if (drawerRect.contains(pt)) {
                        drawerOpen = !drawerOpen;
                        if (!drawerOpen) restoreNonFocusStealingOnEdt();
                        relayoutWindowOnEdt();
                        repaint();
                    } else if (endRect.contains(pt)) {
                        if (actions != null) actions.endSession();
                    }
                }
            };
            addMouseListener(ma);
            addMouseMotionListener(ma);
        }

        private void updatePointerTargets(Point pt) {
            boolean hm = micRect.contains(pt);
            boolean hs = shieldRect.contains(pt);
            boolean hd = drawerRect.contains(pt);
            boolean hx = endRect.contains(pt);
            if (hm != overMic || hs != overShield || hd != overDrawer || hx != overEnd) {
                overMic = hm;
                overShield = hs;
                overDrawer = hd;
                overEnd = hx;
                repaint();
            }
            boolean onBtn = hm || hs || hd || hx;
            setCursor(Cursor.getPredefinedCursor(onBtn ? Cursor.HAND_CURSOR : Cursor.MOVE_CURSOR));
        }

        @Override
        public String getToolTipText(MouseEvent e) {
            Point pt = e.getPoint();
            if (micRect.contains(pt)) {
                return micMuted ? "Unmute microphone" : "Mute microphone";
            }
            if (shieldRect.contains(pt)) {
                return guardPolicy == GuardPolicy.YOLO
                        ? "Guard Policy: YOLO (click for SAFE)"
                        : "Guard Policy: SAFE (click for YOLO)";
            }
            if (drawerRect.contains(pt)) {
                return drawerOpen ? "Close drawer" : "Open History, Workflows & Research";
            }
            if (endRect.contains(pt)) {
                return "End PROTON Live session";
            }
            return null;
        }

        private void updateControlBounds(int w, int h) {
            int endX = w - RIGHT_PAD - BTN_SIZE;
            int drawerX = endX - BTN_GAP - BTN_SIZE;
            int shieldX = drawerX - BTN_GAP - BTN_SIZE;
            int micX = shieldX - BTN_GAP - BTN_SIZE;
            int btnY = (h - BTN_SIZE) / 2;

            micRect.setBounds(micX, btnY, BTN_SIZE, BTN_SIZE);
            shieldRect.setBounds(shieldX, btnY, BTN_SIZE, BTN_SIZE);
            drawerRect.setBounds(drawerX, btnY, BTN_SIZE, BTN_SIZE);
            endRect.setBounds(endX, btnY, BTN_SIZE, BTN_SIZE);
        }

        @Override
        protected void paintComponent(Graphics g0) {
            Graphics2D g2 = UiKit.aa(g0);
            int w = getWidth(), h = getHeight();
            LiveState st = liveState;

            if (!translucent) {
                g2.setColor(Theme.BG);
                g2.fillRect(0, 0, w, h);
            }

            Color rimTint = stateAccentColor(st);
            paintFrostedCard(g2, w, h, h - 2f, rimTint, false);

            // Left: 28px animated living mini-orb
            paintMiniOrb(g2, ORB_CENTER_X, h / 2f, st);

            // Right: 4 crisp custom-painted icon controls
            updateControlBounds(w, h);
            int micX = micRect.x;

            paintRightControls(g2);

            // Center: 1-line live status/subtitle + quiet inline input pill
            int centerW = (micX - 16) - CENTER_X;
            if (centerW > 40) {
                // Top line: crisp status dot + high-contrast subtitle / status
                Color dotCol = stateAccentColor(st);
                if (st == LiveState.LISTENING && !micMuted) dotCol = Theme.OK;
                g2.setColor(Theme.alpha(dotCol, 0.22));
                g2.fill(new Ellipse2D.Float(CENTER_X, 14.5f, 9f, 9f));
                g2.setColor(dotCol);
                g2.fill(new Ellipse2D.Float(CENTER_X + 2.25f, 16.75f, 4.5f, 4.5f));

                String line = (subtitleText != null && !subtitleText.isEmpty())
                        ? subtitleText
                        : ((statusText != null && !statusText.isEmpty()) ? statusText : defaultStateLabel(st));
                g2.setFont(Fnt.get(Font.PLAIN, 12.4f));
                FontMetrics fm = g2.getFontMetrics();
                String drawLine = fitText(line, fm, centerW - 15);
                g2.setColor(Theme.TEXT);
                g2.drawString(drawLine, CENTER_X + 14, 23);

                // Bottom line: subtle inline whisper field backdrop
                boolean fieldFocused = whisperField != null && whisperField.isFocusOwner();
                RoundRectangle2D inputPill = new RoundRectangle2D.Float(
                        CENTER_X, INPUT_Y, centerW, INPUT_H, INPUT_H, INPUT_H);
                g2.setColor(fieldFocused
                        ? Theme.alpha(Theme.ACCENT, 0.10)
                        : new Color(255, 255, 255, 10));
                g2.fill(inputPill);
                g2.setColor(fieldFocused
                        ? Theme.alpha(Theme.ACCENT, 0.62)
                        : new Color(255, 255, 255, 20));
                g2.setStroke(new BasicStroke(0.95f));
                g2.draw(inputPill);
            }

            g2.dispose();
        }

        private void paintMiniOrb(Graphics2D g2, float cx, float cy, LiveState st) {
            renderMiniOrb(st);

            // State-specific outer aura & rings around the 28px mini-orb
            if (st == LiveState.LISTENING && !micMuted && smoothMic > 0.035f) {
                // Reactive radial waveform ring when user is talking
                float ringLevel = Math.min(1f, smoothMic * 1.45f);
                float baseR = (ORB_SIZE * 0.5f) + 2.4f;
                int bars = 18;
                g2.setStroke(new BasicStroke(1.35f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                for (int i = 0; i < bars; i++) {
                    float ang = (TWO_PI * i) / bars;
                    float wave = 0.5f + 0.5f * fastSin(shaderTime * 9.5f + i * 1.35f);
                    float len = 1.4f + (3.6f * ringLevel * wave);
                    float rIn = baseR;
                    float rOut = baseR + len;
                    float ca = fastCos(ang), sa = fastSin(ang);
                    g2.setColor(Theme.alpha(Theme.CYAN_BRIGHT, 0.35 + 0.55 * ringLevel * wave));
                    g2.draw(new Line2D.Float(cx + ca * rIn, cy + sa * rIn, cx + ca * rOut, cy + sa * rOut));
                }
            } else if (st == LiveState.LISTENING) {
                // Soft breathe ring
                float breath = 0.5f + 0.5f * fastSin(shaderTime * 2.2f);
                float r1 = (ORB_SIZE * 0.5f) + 1.8f + 1.6f * breath;
                g2.setColor(Theme.alpha(Theme.ACCENT, 0.18 + 0.18 * breath));
                g2.setStroke(new BasicStroke(1.1f));
                g2.draw(new Ellipse2D.Float(cx - r1, cy - r1, r1 * 2f, r1 * 2f));
            } else if (st == LiveState.SPEAKING) {
                // Theme glow ring
                float glow = 0.5f + 0.5f * fastSin(shaderTime * 4.4f);
                float r1 = (ORB_SIZE * 0.5f) + 2.0f + 2.8f * glow;
                g2.setColor(Theme.alpha(Theme.ACCENT, 0.28 + 0.35 * glow));
                g2.setStroke(new BasicStroke(1.5f));
                g2.draw(new Ellipse2D.Float(cx - r1, cy - r1, r1 * 2f, r1 * 2f));
            } else if (st == LiveState.THINKING || st == LiveState.CONNECTING) {
                // Thinking spin: dual orbital arcs
                float r1 = (ORB_SIZE * 0.5f) + 2.4f;
                double deg = (System.currentTimeMillis() * 0.30) % 360.0;
                Color spinCol = st == LiveState.THINKING ? Theme.ACCENT_INDIGO : Theme.ACCENT;
                g2.setColor(Theme.alpha(spinCol, 0.84));
                g2.setStroke(new BasicStroke(1.45f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g2.draw(new Arc2D.Double(cx - r1, cy - r1, r1 * 2f, r1 * 2f, deg, 105.0, Arc2D.OPEN));
                g2.setColor(Theme.alpha(Theme.CYAN_BRIGHT, 0.45));
                g2.draw(new Arc2D.Double(cx - r1, cy - r1, r1 * 2f, r1 * 2f, deg + 180.0, 65.0, Arc2D.OPEN));
            } else if (st == LiveState.ACTING) {
                // Cyan pulse
                float pulse = 0.5f + 0.5f * fastSin(shaderTime * 4.0f);
                float r1 = (ORB_SIZE * 0.5f) + 1.5f + 3.8f * pulse;
                g2.setColor(Theme.alpha(Theme.CYAN_BRIGHT, 0.26 + 0.54 * (1f - pulse)));
                g2.setStroke(new BasicStroke(1.45f));
                g2.draw(new Ellipse2D.Float(cx - r1, cy - r1, r1 * 2f, r1 * 2f));
            } else if (st == LiveState.AWAITING_APPROVAL) {
                // Amber pulse
                float pulse = 0.5f + 0.5f * fastSin(shaderTime * 4.8f);
                float r1 = (ORB_SIZE * 0.5f) + 1.6f + 3.6f * pulse;
                g2.setColor(Theme.alpha(AMBER_WARN, 0.32 + 0.56 * (1f - pulse)));
                g2.setStroke(new BasicStroke(1.5f));
                g2.draw(new Ellipse2D.Float(cx - r1, cy - r1, r1 * 2f, r1 * 2f));
            } else if (st == LiveState.ERROR) {
                float r1 = (ORB_SIZE * 0.5f) + 2.0f;
                g2.setColor(Theme.alpha(Theme.ERR, 0.72));
                g2.setStroke(new BasicStroke(1.4f));
                g2.draw(new Ellipse2D.Float(cx - r1, cy - r1, r1 * 2f, r1 * 2f));
            }

            float breathScale = 1.0f;
            if (st == LiveState.LISTENING) {
                breathScale += 0.045f * fastSin(shaderTime * 2.2f) + 0.06f * smoothMic;
            } else if (st == LiveState.SPEAKING) {
                breathScale += 0.055f * fastSin(shaderTime * 4.2f);
            } else if (st == LiveState.ACTING) {
                breathScale += 0.045f * fastSin(shaderTime * 3.8f);
            }
            int drawSz = Math.max(20, Math.round(ORB_SIZE * breathScale));
            int dx = Math.round(cx - drawSz * 0.5f);
            int dy = Math.round(cy - drawSz * 0.5f);

            Graphics2D gImg = (Graphics2D) g2.create();
            gImg.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            gImg.drawImage(orbImg, dx, dy, drawSz, drawSz, null);
            gImg.dispose();
        }

        private void paintRightControls(Graphics2D g2) {
            // 1. Mic toggle
            paintControlPill(g2, micRect, overMic, micMuted ? Theme.ERR : Theme.ACCENT, micMuted);
            double mcx = micRect.getCenterX(), mcy = micRect.getCenterY();
            Color micCol = micMuted ? new Color(0xFCA5A5) : (overMic ? Theme.TEXT : Theme.TEXT2);
            Icons.mic(g2, mcx, mcy, 15.0, micCol, 1.55f);
            if (micMuted) {
                g2.setColor(Theme.ERR);
                g2.setStroke(new BasicStroke(1.65f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g2.draw(new Line2D.Double(mcx - 5.5, mcy + 5.5, mcx + 5.5, mcy - 5.5));
            }

            // 2. Shield Guard Policy toggle (SAFE Emerald vs YOLO Amber)
            boolean yolo = guardPolicy == GuardPolicy.YOLO;
            Color shieldAccent = yolo ? AMBER_WARN : Theme.OK;
            paintControlPill(g2, shieldRect, overShield, shieldAccent, true);
            paintShieldIcon(g2, (float) shieldRect.getCenterX(), (float) shieldRect.getCenterY(),
                    yolo ? AMBER_BRIGHT : new Color(0xA7F3D0), yolo);

            // 3. Drawer toggle
            paintControlPill(g2, drawerRect, overDrawer, Theme.ACCENT, drawerOpen);
            paintDrawerIcon(g2, (float) drawerRect.getCenterX(), (float) drawerRect.getCenterY(),
                    drawerOpen ? Theme.ACCENT : (overDrawer ? Theme.TEXT : Theme.TEXT2));

            // 4. End (x)
            paintControlPill(g2, endRect, overEnd, Theme.ERR, false);
            Color endCol = overEnd ? Color.WHITE : Theme.TEXT2;
            UiKit.paintCloseX(g2, (float) endRect.getCenterX(), (float) endRect.getCenterY(), 4.2f, endCol, 1.65f);
        }

        private void paintControlPill(Graphics2D g2, Rectangle r, boolean over, Color accent, boolean active) {
            Ellipse2D circle = new Ellipse2D.Float(r.x + 0.5f, r.y + 0.5f, r.width - 1f, r.height - 1f);
            if (over) {
                g2.setColor(Theme.alpha(accent, 0.26));
                g2.fill(circle);
                g2.setColor(Theme.alpha(accent, 0.78));
            } else if (active) {
                g2.setColor(Theme.alpha(accent, 0.16));
                g2.fill(circle);
                g2.setColor(Theme.alpha(accent, 0.50));
            } else {
                g2.setColor(new Color(255, 255, 255, 10));
                g2.fill(circle);
                g2.setColor(new Color(255, 255, 255, 22));
            }
            g2.setStroke(new BasicStroke(1.0f));
            g2.draw(circle);
        }

        private void paintShieldIcon(Graphics2D g2, float cx, float cy, Color col, boolean yolo) {
            Path2D shield = new Path2D.Float();
            shield.moveTo(cx, cy - 6.8f);
            shield.lineTo(cx + 5.6f, cy - 4.4f);
            shield.lineTo(cx + 5.3f, cy + 0.8f);
            shield.quadTo(cx + 4.4f, cy + 5.2f, cx, cy + 7.0f);
            shield.quadTo(cx - 4.4f, cy + 5.2f, cx - 5.3f, cy + 0.8f);
            shield.lineTo(cx - 5.6f, cy - 4.4f);
            shield.closePath();

            g2.setColor(col);
            g2.setStroke(new BasicStroke(1.45f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.draw(shield);

            if (yolo) {
                // Lightning bolt inside shield
                Path2D bolt = new Path2D.Float();
                bolt.moveTo(cx + 0.8f, cy - 3.0f);
                bolt.lineTo(cx - 1.8f, cy + 0.3f);
                bolt.lineTo(cx + 0.2f, cy + 0.3f);
                bolt.lineTo(cx - 0.8f, cy + 3.4f);
                g2.draw(bolt);
            } else {
                // Crisp checkmark inside shield
                Path2D chk = new Path2D.Float();
                chk.moveTo(cx - 2.4f, cy + 0.2f);
                chk.lineTo(cx - 0.6f, cy + 2.1f);
                chk.lineTo(cx + 2.7f, cy - 1.7f);
                g2.draw(chk);
            }
        }

        private void paintDrawerIcon(Graphics2D g2, float cx, float cy, Color col) {
            g2.setColor(col);
            g2.setStroke(new BasicStroke(1.45f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.draw(new RoundRectangle2D.Float(cx - 6.5f, cy - 5.5f, 13f, 11f, 3.2f, 3.2f));
            g2.draw(new Line2D.Float(cx - 6.5f, cy + 0.5f, cx + 6.5f, cy + 0.5f));
            g2.draw(new Line2D.Float(cx - 2.4f, cy + 3.0f, cx + 2.4f, cy + 3.0f));
        }
    }

    // -------------------------------------------------------------------------
    // Contextual Safety Approval Banner
    // -------------------------------------------------------------------------
    @SuppressWarnings("serial")
    private final class ApprovalBannerPanel extends JPanel {
        private final JLabel badgeLbl = new JLabel("SAFETY") {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                Color bg = getBackground();
                if (bg != null) {
                    g2.setColor(bg);
                    g2.fill(new RoundRectangle2D.Float(0f, 0f, getWidth(), getHeight(), 8f, 8f));
                }
                g2.dispose();
                super.paintComponent(g);
            }
        };
        private final JLabel targetLbl = new JLabel("");
        private final JLabel riskLbl = new JLabel("");
        private final JTextArea reasonArea = new JTextArea("");
        private final PillActionButton denyBtn = new PillActionButton("Deny", false);
        private final PillActionButton approveBtn = new PillActionButton("Approve", true);
        private boolean injectionAlert = false;

        ApprovalBannerPanel() {
            setOpaque(false);
            setLayout(new BorderLayout(14, 0));
            setBorder(new EmptyBorder(14, 16, 14, 16));

            JPanel topRow = new JPanel();
            topRow.setOpaque(false);
            topRow.setLayout(new BoxLayout(topRow, BoxLayout.X_AXIS));
            badgeLbl.setFont(Fnt.get(Font.BOLD, 10.2f));
            badgeLbl.setOpaque(false);
            badgeLbl.setBorder(new EmptyBorder(2, 7, 2, 7));

            targetLbl.setFont(Fnt.get(Font.BOLD, 12.6f));
            targetLbl.setForeground(Theme.TEXT);

            riskLbl.setFont(Fnt.get(Font.BOLD, 10.8f));
            riskLbl.setForeground(AMBER_BRIGHT);

            topRow.add(badgeLbl);
            topRow.add(Box.createHorizontalStrut(8));
            topRow.add(targetLbl);
            topRow.add(Box.createHorizontalStrut(8));
            topRow.add(riskLbl);
            topRow.add(Box.createHorizontalGlue());

            reasonArea.setEditable(false);
            reasonArea.setFocusable(false);
            reasonArea.setOpaque(false);
            reasonArea.setLineWrap(true);
            reasonArea.setWrapStyleWord(true);
            reasonArea.setFont(Fnt.get(Font.PLAIN, 11.8f));
            reasonArea.setForeground(Theme.TEXT2);
            reasonArea.setBorder(null);

            JPanel leftStack = new JPanel(new BorderLayout(0, 6));
            leftStack.setOpaque(false);
            leftStack.add(topRow, BorderLayout.NORTH);
            leftStack.add(reasonArea, BorderLayout.CENTER);

            JPanel btnRow = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
            btnRow.setOpaque(false);
            denyBtn.setCustomTint(Theme.ERR);
            approveBtn.setCustomTint(Theme.OK);
            denyBtn.addActionListener(e -> {
                clearApprovalBanner();
                if (actions != null) actions.approvePendingAction(false);
            });
            approveBtn.addActionListener(e -> {
                clearApprovalBanner();
                if (actions != null) actions.approvePendingAction(true);
            });
            btnRow.add(denyBtn);
            btnRow.add(approveBtn);

            JPanel btnCenter = new JPanel(new GridBagLayout());
            btnCenter.setOpaque(false);
            btnCenter.add(btnRow);

            add(leftStack, BorderLayout.CENTER);
            add(btnCenter, BorderLayout.EAST);
            refreshThemeOnEdt();
        }

        void bindVerdict(String label, SafetyVerdict verdict) {
            String fullTarget = (label == null || label.isEmpty()) ? "Pending Action" : normalizeSingleLine(label);
            String safeTarget = truncateChars(fullTarget, 24);
            targetLbl.setText(safeTarget);
            targetLbl.setToolTipText(fullTarget.equals(safeTarget) ? null : fullTarget);
            if (verdict != null) {
                this.injectionAlert = verdict.promptInjectionDetected();
                if (injectionAlert) {
                    badgeLbl.setText("INJECTION ALERT");
                    badgeLbl.setBackground(Theme.alpha(Theme.ERR, 0.28));
                    badgeLbl.setForeground(new Color(0xFCA5A5));
                } else if (verdict.wrongDisplaySuspected()) {
                    badgeLbl.setText("WRONG DISPLAY");
                    badgeLbl.setBackground(Theme.alpha(AMBER_WARN, 0.26));
                    badgeLbl.setForeground(AMBER_BRIGHT);
                } else {
                    badgeLbl.setText("APPROVAL");
                    badgeLbl.setBackground(Theme.alpha(AMBER_WARN, 0.24));
                    badgeLbl.setForeground(AMBER_BRIGHT);
                }
                riskLbl.setText("Risk " + verdict.riskScore() + "/100");
                String rawReason = verdict.reason() == null || verdict.reason().isEmpty()
                        ? "Confirmation required before executing this action."
                        : verdict.reason();
                String shownReason = truncateChars(rawReason, 175);
                reasonArea.setText(shownReason);
                reasonArea.setToolTipText(rawReason.equals(shownReason) ? null : rawReason);
            } else {
                this.injectionAlert = false;
                badgeLbl.setText("APPROVAL");
                badgeLbl.setBackground(Theme.alpha(AMBER_WARN, 0.24));
                badgeLbl.setForeground(AMBER_BRIGHT);
                riskLbl.setText("");
                reasonArea.setText("Confirmation required before proceeding.");
                reasonArea.setToolTipText(null);
            }
            repaint();
        }

        void refreshThemeOnEdt() {
            targetLbl.setForeground(Theme.TEXT);
            reasonArea.setForeground(Theme.TEXT2);
            denyBtn.repaint();
            approveBtn.repaint();
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g0) {
            Graphics2D g2 = UiKit.aa(g0);
            int w = getWidth(), h = getHeight();
            if (w > 4 && h > 4) {
                Color tint = injectionAlert ? Theme.ERR : AMBER_WARN;
                paintFrostedCard(g2, w, h, 16f, tint, true);
            }
            g2.dispose();
        }
    }

    // -------------------------------------------------------------------------
    // Contextual Save-as-Workflow Chip (8s auto-dismiss unless clicked/editing)
    // -------------------------------------------------------------------------
    @SuppressWarnings("serial")
    private final class SaveWorkflowChipPanel extends JPanel {
        private final JLabel titleLbl = new JLabel("Save as Workflow");
        private final JTextField nameField = createInlineTextField("Workflow name\u2026", 12.0f);
        private final PillActionButton saveBtn = new PillActionButton("Save", true);
        private final JButton closeBtn = createGlyphCloseButton();

        SaveWorkflowChipPanel() {
            setOpaque(false);
            setLayout(new BorderLayout(8, 0));
            setBorder(new EmptyBorder(7, 14, 7, 10));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));

            JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 2));
            left.setOpaque(false);

            JComponent sparkBadge = new JComponent() {
                @Override public Dimension getPreferredSize() { return new Dimension(18, 18); }
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = UiKit.aa(g);
                    Icons.spark(g2, getWidth() / 2.0, getHeight() / 2.0, 16.0, Theme.ACCENT, 1.55f);
                    g2.dispose();
                }
            };
            titleLbl.setFont(Fnt.get(Font.BOLD, 12.0f));
            titleLbl.setForeground(Theme.CAPTION_TEXT);
            left.add(sparkBadge);
            left.add(titleLbl);

            nameField.setPreferredSize(new Dimension(210, 26));
            nameField.setVisible(false);
            nameField.addActionListener(e -> commitSaveOnEdt());
            bindInlineFieldBehavior(nameField, () -> dismissSaveChipOnEdt());

            JPanel right = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 1));
            right.setOpaque(false);
            saveBtn.addActionListener(e -> commitSaveOnEdt());
            closeBtn.addActionListener(e -> dismissSaveChipOnEdt());
            right.add(saveBtn);
            right.add(closeBtn);

            add(left, BorderLayout.WEST);
            add(nameField, BorderLayout.CENTER);
            add(right, BorderLayout.EAST);

            addMouseListener(new MouseAdapter() {
                @Override
                public void mouseClicked(MouseEvent e) {
                    enterEditModeOnEdt();
                }
            });
        }

        void openWithSuggestion(String suggestion) {
            saveChipEditing = false;
            String shown = truncateChars(suggestion, 34);
            titleLbl.setText("Save as Workflow \u00B7 " + shown);
            titleLbl.setToolTipText(suggestion.equals(shown) ? null : suggestion);
            nameField.setText(suggestion);
            nameField.setVisible(false);
            revalidate();
            repaint();
        }

        private void enterEditModeOnEdt() {
            if (saveChipEditing) return;
            saveChipEditing = true;
            stopSaveChipTimerOnEdt();
            titleLbl.setText("Workflow name:");
            nameField.setVisible(true);
            nameField.selectAll();
            revalidate();
            repaint();
            enableTemporaryFocusOnEdt(nameField);
        }

        private void commitSaveOnEdt() {
            String raw = nameField.getText();
            String chosen = (raw == null || raw.trim().isEmpty()) ? saveSuggestedName : raw.trim();
            dismissSaveChipOnEdt();
            if (chosen != null && !chosen.isEmpty() && actions != null) {
                actions.saveLastRunAsWorkflow(chosen);
            }
        }

        void refreshThemeOnEdt() {
            titleLbl.setForeground(Theme.CAPTION_TEXT);
            nameField.setForeground(Theme.TEXT);
            nameField.setCaretColor(Theme.ACCENT);
            saveBtn.repaint();
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g0) {
            Graphics2D g2 = UiKit.aa(g0);
            int w = getWidth(), h = getHeight();
            if (w > 4 && h > 4) {
                paintFrostedCard(g2, w, h, h - 2f, Theme.ACCENT, true);
                if (saveChipEditing) {
                    Rectangle r = nameField.getBounds();
                    RoundRectangle2D box = new RoundRectangle2D.Float(
                            r.x - 2f, r.y + 1f, r.width + 4f, r.height - 2f, 10f, 10f);
                    g2.setColor(Theme.alpha(Theme.ACCENT, 0.12));
                    g2.fill(box);
                    g2.setColor(Theme.alpha(Theme.ACCENT, 0.55));
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(box);
                }
            }
            g2.dispose();
        }
    }

    // -------------------------------------------------------------------------
    // Attached 3-Tab Drawer (Chat History, Workflows, Research)
    // -------------------------------------------------------------------------
    @SuppressWarnings("serial")
    private final class DrawerPanel extends JPanel {
        private final CardLayout cards = new CardLayout();
        private final JPanel cardHost = new JPanel(cards);
        private final TabHeaderButton tabHistory = new TabHeaderButton("Chat History");
        private final TabHeaderButton tabWorkflows = new TabHeaderButton("Workflows");
        private final TabHeaderButton tabResearch = new TabHeaderButton("Research");
        private final JButton collapseBtn = createGlyphCloseButton();

        // Tab 1: Chat History
        private final ScrollableFeedPanel historyFeed = new ScrollableFeedPanel();
        private final JScrollPane historyScroll;

        // Tab 2: Workflows
        private final ScrollableFeedPanel workflowsList = new ScrollableFeedPanel();
        private final JScrollPane workflowsScroll;

        // Tab 3: Research
        private final JTextField researchQueryField = createInlineTextField("Ask PROTON to research a topic\u2026", 12.5f);
        private final PillActionButton researchGoBtn = new PillActionButton("Research", true);
        private final JLabel researchStatusLbl = new JLabel("");
        private final JTextPane researchPane = new JTextPane();
        private final JScrollPane researchScroll;

        DrawerPanel() {
            setOpaque(false);
            setLayout(new BorderLayout(0, 0));
            setBorder(new EmptyBorder(10, 12, 12, 12));

            // Segmented Tab Header
            JPanel header = new JPanel(new BorderLayout(8, 0));
            header.setOpaque(false);
            header.setBorder(new EmptyBorder(0, 2, 8, 2));

            JPanel tabGroup = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
            tabGroup.setOpaque(false);
            tabHistory.addActionListener(e -> selectTab(0));
            tabWorkflows.addActionListener(e -> selectTab(1));
            tabResearch.addActionListener(e -> selectTab(2));
            tabGroup.add(tabHistory);
            tabGroup.add(tabWorkflows);
            tabGroup.add(tabResearch);

            collapseBtn.setToolTipText("Collapse drawer");
            collapseBtn.addActionListener(e -> {
                drawerOpen = false;
                restoreNonFocusStealingOnEdt();
                relayoutWindowOnEdt();
                if (capsulePanel != null) capsulePanel.repaint();
            });

            header.add(tabGroup, BorderLayout.WEST);
            header.add(collapseBtn, BorderLayout.EAST);

            // Tab 1: Chat History
            historyFeed.setOpaque(false);
            historyFeed.setLayout(new BoxLayout(historyFeed, BoxLayout.Y_AXIS));
            historyFeed.setBorder(new EmptyBorder(4, 2, 6, 6));
            historyScroll = makeTransparentScroll(historyFeed);

            // Tab 2: Workflows
            workflowsList.setOpaque(false);
            workflowsList.setLayout(new BoxLayout(workflowsList, BoxLayout.Y_AXIS));
            workflowsList.setBorder(new EmptyBorder(4, 2, 6, 6));
            workflowsScroll = makeTransparentScroll(workflowsList);

            // Tab 3: Research
            JPanel researchPanel = new JPanel(new BorderLayout(0, 8));
            researchPanel.setOpaque(false);

            JPanel searchRow = new JPanel(new BorderLayout(8, 0)) {
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = UiKit.aa(g);
                    boolean focused = researchQueryField.isFocusOwner();
                    RoundRectangle2D box = new RoundRectangle2D.Float(
                            0.5f, 0.5f, getWidth() - 1f, getHeight() - 1f, 12f, 12f);
                    g2.setColor(Theme.alpha(Theme.ELEVATED, 0.85));
                    g2.fill(box);
                    g2.setColor(focused ? Theme.alpha(Theme.ACCENT, 0.65) : Theme.alpha(BORDER_SUBTLE, 0.85));
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(box);
                    g2.dispose();
                }
            };
            searchRow.setOpaque(false);
            searchRow.setBorder(new EmptyBorder(4, 6, 4, 5));

            researchQueryField.addActionListener(e -> submitResearchOnEdt());
            bindInlineFieldBehavior(researchQueryField, () -> restoreNonFocusStealingOnEdt());
            researchGoBtn.addActionListener(e -> submitResearchOnEdt());

            searchRow.add(researchQueryField, BorderLayout.CENTER);
            searchRow.add(researchGoBtn, BorderLayout.EAST);

            researchStatusLbl.setFont(Fnt.get(Font.PLAIN, 11.2f));
            researchStatusLbl.setForeground(Theme.ACCENT);
            researchStatusLbl.setBorder(new EmptyBorder(0, 4, 2, 4));
            researchStatusLbl.setVisible(false);

            JPanel researchTop = new JPanel(new BorderLayout(0, 4));
            researchTop.setOpaque(false);
            researchTop.add(searchRow, BorderLayout.NORTH);
            researchTop.add(researchStatusLbl, BorderLayout.SOUTH);

            researchPane.setEditable(false);
            researchPane.setOpaque(false);
            researchPane.setBorder(new EmptyBorder(6, 8, 8, 8));
            researchScroll = makeTransparentScroll(researchPane);

            researchPanel.add(researchTop, BorderLayout.NORTH);
            researchPanel.add(researchScroll, BorderLayout.CENTER);

            cardHost.setOpaque(false);
            cardHost.add(historyScroll, "0");
            cardHost.add(workflowsScroll, "1");
            cardHost.add(researchPanel, "2");

            add(header, BorderLayout.NORTH);
            add(cardHost, BorderLayout.CENTER);

            selectTab(activeTabIndex);
        }

        private JScrollPane makeTransparentScroll(Component view) {
            JScrollPane sp = new JScrollPane(view,
                    ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                    ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
            sp.setOpaque(false);
            sp.getViewport().setOpaque(false);
            sp.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, Theme.alpha(Theme.BORDER, 0.70)));
            sp.getVerticalScrollBar().setOpaque(false);
            sp.getVerticalScrollBar().setUI(new FloatingScrollBarUI());
            sp.getVerticalScrollBar().setUnitIncrement(14);
            return sp;
        }

        void selectTab(int idx) {
            activeTabIndex = Math.max(0, Math.min(2, idx));
            tabHistory.setSelectedTab(activeTabIndex == 0);
            tabWorkflows.setSelectedTab(activeTabIndex == 1);
            tabResearch.setSelectedTab(activeTabIndex == 2);
            cards.show(cardHost, String.valueOf(activeTabIndex));
            if (activeTabIndex != 2) {
                restoreNonFocusStealingOnEdt();
            }
            repaint();
        }

        void hydrateInitialStateOnEdt() {
            historyFeed.removeAll();
            List<HistoryEntry> snap;
            synchronized (historyEntries) {
                snap = new ArrayList<>(historyEntries);
            }
            if (snap.isEmpty()) {
                addEmptyPlaceholder(historyFeed, "Conversation history and tool actions appear here.");
            } else {
                for (HistoryEntry e : snap) {
                    historyFeed.add(buildHistoryCard(e));
                    historyFeed.add(Box.createVerticalStrut(6));
                }
            }
            rebuildWorkflowsOnEdt(workflowList);
            setResearchBusyOnEdt(researchBusy);
            setResearchMarkdownOnEdt(researchMarkdown);
        }

        void appendHistoryEntryOnEdt(HistoryEntry entry) {
            if (historyFeed.getComponentCount() == 1 && Boolean.TRUE.equals(
                    ((JComponent) historyFeed.getComponent(0)).getClientProperty("proton.empty"))) {
                historyFeed.removeAll();
            }
            historyFeed.add(buildHistoryCard(entry));
            historyFeed.add(Box.createVerticalStrut(6));
            while (historyFeed.getComponentCount() > MAX_HISTORY_ENTRIES * 2) {
                historyFeed.remove(0);
                if (historyFeed.getComponentCount() > 0) {
                    historyFeed.remove(0);
                }
            }
            historyFeed.revalidate();
            historyFeed.repaint();
            SwingUtilities.invokeLater(() -> {
                JScrollBar sb = historyScroll.getVerticalScrollBar();
                sb.setValue(sb.getMaximum());
            });
        }

        private Color historyRoleColor(String roleUpper) {
            return roleUpper.contains("USER") || roleUpper.equals("YOU") ? Theme.ACCENT
                    : roleUpper.contains("TOOL") ? Theme.OK
                    : roleUpper.contains("WARN") || roleUpper.contains("ERR") ? AMBER_WARN
                    : Theme.CYAN_BRIGHT;
        }

        private JComponent buildHistoryCard(HistoryEntry entry) {
            String roleUpper = entry.role.toUpperCase(Locale.ROOT);
            Color roleCol = historyRoleColor(roleUpper);

            JPanel card = new JPanel(new BorderLayout(0, 3)) {
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = UiKit.aa(g);
                    RoundRectangle2D r = new RoundRectangle2D.Float(
                            0.5f, 0.5f, getWidth() - 1f, getHeight() - 1f, 10f, 10f);
                    g2.setColor(Theme.alpha(Theme.ELEVATED, 0.68));
                    g2.fill(r);
                    g2.setColor(Theme.alpha(Theme.BORDER, 0.72));
                    g2.setStroke(new BasicStroke(0.9f));
                    g2.draw(r);
                    g2.dispose();
                }
                @Override public Dimension getMaximumSize() {
                    Dimension pref = getPreferredSize();
                    return new Dimension(Integer.MAX_VALUE, pref.height);
                }
            };
            card.setOpaque(false);
            card.setBorder(new EmptyBorder(7, 10, 7, 10));
            card.setAlignmentX(Component.LEFT_ALIGNMENT);

            JPanel meta = new JPanel(new BorderLayout());
            meta.setOpaque(false);
            JLabel roleLbl = new JLabel(roleUpper);
            roleLbl.putClientProperty("proton.role", roleUpper);
            roleLbl.setFont(Fnt.get(Font.BOLD, 10.2f));
            roleLbl.setForeground(roleCol);
            card.putClientProperty("proton.roleLbl", roleLbl);
            JLabel timeLbl = new JLabel(entry.time);
            timeLbl.setFont(Fnt.get(Font.PLAIN, 10.0f));
            timeLbl.setForeground(TEXT_MUTED);
            meta.add(roleLbl, BorderLayout.WEST);
            meta.add(timeLbl, BorderLayout.EAST);

            JTextArea body = new JTextArea(entry.text);
            body.setEditable(false);
            body.setOpaque(false);
            body.setLineWrap(true);
            body.setWrapStyleWord(true);
            body.setFont(Fnt.get(Font.PLAIN, 12.2f));
            body.setForeground(Theme.CAPTION_TEXT);
            body.setBorder(null);
            body.setSize(new Dimension(BAR_W - 76, Short.MAX_VALUE));

            card.add(meta, BorderLayout.NORTH);
            card.add(body, BorderLayout.CENTER);
            return card;
        }

        void rebuildWorkflowsOnEdt(List<SavedWorkflow> list) {
            workflowsList.removeAll();
            if (list == null || list.isEmpty()) {
                addEmptyPlaceholder(workflowsList, "No saved workflows yet. Complete a multi-step task to save one.");
            } else {
                for (SavedWorkflow wf : list) {
                    if (wf == null) continue;
                    workflowsList.add(buildWorkflowRow(wf));
                    workflowsList.add(Box.createVerticalStrut(6));
                }
            }
            workflowsList.revalidate();
            workflowsList.repaint();
        }

        private JComponent buildWorkflowRow(SavedWorkflow wf) {
            JPanel row = new JPanel(new BorderLayout(10, 0)) {
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = UiKit.aa(g);
                    RoundRectangle2D r = new RoundRectangle2D.Float(
                            0.5f, 0.5f, getWidth() - 1f, getHeight() - 1f, 11f, 11f);
                    g2.setColor(Theme.alpha(Theme.ELEVATED, 0.72));
                    g2.fill(r);
                    g2.setColor(Theme.alpha(Theme.BORDER, 0.78));
                    g2.setStroke(new BasicStroke(0.95f));
                    g2.draw(r);
                    g2.dispose();
                }
            };
            row.setOpaque(false);
            row.setBorder(new EmptyBorder(9, 12, 9, 10));
            row.setAlignmentX(Component.LEFT_ALIGNMENT);
            row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 64));

            JPanel info = new JPanel();
            info.setOpaque(false);
            info.setLayout(new BoxLayout(info, BoxLayout.Y_AXIS));

            JLabel nameLbl = new JLabel(wf.name() == null || wf.name().isEmpty() ? "Saved Workflow" : wf.name());
            nameLbl.setFont(Fnt.get(Font.BOLD, 12.4f));
            nameLbl.setForeground(Theme.TEXT);

            int stepCount = wf.steps() == null ? 0 : wf.steps().size();
            String trig = (wf.triggers() != null && !wf.triggers().isEmpty())
                    ? " \u00B7 " + String.join(", ", wf.triggers())
                    : "";
            JLabel subLbl = new JLabel(stepCount + (stepCount == 1 ? " step" : " steps") + trig);
            subLbl.setFont(Fnt.get(Font.PLAIN, 11.0f));
            subLbl.setForeground(TEXT_MUTED);

            info.add(nameLbl);
            info.add(Box.createVerticalStrut(2));
            info.add(subLbl);

            PillActionButton runBtn = new PillActionButton("\u25B6 Run", true);
            runBtn.addActionListener(e -> {
                if (actions != null && wf.id() != null) {
                    actions.runWorkflow(wf.id());
                }
            });

            row.add(info, BorderLayout.CENTER);
            row.add(runBtn, BorderLayout.EAST);
            return row;
        }

        private void addEmptyPlaceholder(JPanel container, String msg) {
            JLabel empty = new JLabel(msg, SwingConstants.CENTER);
            empty.putClientProperty("proton.empty", Boolean.TRUE);
            empty.setFont(Fnt.get(Font.PLAIN, 12.2f));
            empty.setForeground(TEXT_MUTED);
            empty.setBorder(new EmptyBorder(42, 16, 20, 16));
            empty.setAlignmentX(Component.LEFT_ALIGNMENT);
            empty.setMaximumSize(new Dimension(BAR_W - 40, 120));
            container.add(empty);
        }

        private void submitResearchOnEdt() {
            String query = researchQueryField.getText() == null ? "" : researchQueryField.getText().trim();
            restoreNonFocusStealingOnEdt();
            if (!query.isEmpty() && actions != null) {
                actions.runResearch(query);
            }
        }

        void setResearchBusyOnEdt(boolean busy) {
            researchStatusLbl.setVisible(busy);
            researchStatusLbl.setText(busy ? "Searching and synthesizing web notes\u2026" : "");
            researchGoBtn.setEnabled(!busy);
            researchGoBtn.setTextLabel(busy ? "Working\u2026" : "Research");
            revalidate();
            repaint();
        }

        void setResearchMarkdownOnEdt(String md) {
            setResearchMarkdownOnEdt(md, true);
        }

        private void setResearchMarkdownOnEdt(String md, boolean resetScroll) {
            String text = md == null ? "" : md.trim();
            if (text.isEmpty()) {
                text = "Enter a topic above to fetch live web research notes and sources.";
            }
            int prevScroll = researchScroll.getVerticalScrollBar().getValue();
            int prevCaret = Math.max(0, Math.min(researchPane.getDocument().getLength(), researchPane.getCaretPosition()));
            renderMarkdownDocument(researchPane.getStyledDocument(), text);
            if (resetScroll) {
                researchPane.setCaretPosition(0);
                SwingUtilities.invokeLater(() -> researchScroll.getVerticalScrollBar().setValue(0));
            } else {
                int clampedCaret = Math.max(0, Math.min(researchPane.getDocument().getLength(), prevCaret));
                researchPane.setCaretPosition(clampedCaret);
                SwingUtilities.invokeLater(() -> researchScroll.getVerticalScrollBar().setValue(prevScroll));
            }
        }

        void refreshThemeOnEdt() {
            researchQueryField.setForeground(Theme.TEXT);
            researchQueryField.setCaretColor(Theme.ACCENT);
            researchStatusLbl.setForeground(Theme.ACCENT);
            for (Component c : historyFeed.getComponents()) {
                if (c instanceof JComponent) {
                    Object lblObj = ((JComponent) c).getClientProperty("proton.roleLbl");
                    if (lblObj instanceof JLabel) {
                        JLabel roleLbl = (JLabel) lblObj;
                        Object roleObj = roleLbl.getClientProperty("proton.role");
                        if (roleObj instanceof String) {
                            roleLbl.setForeground(historyRoleColor((String) roleObj));
                        }
                    }
                }
            }
            setResearchMarkdownOnEdt(researchMarkdown, false);
            tabHistory.repaint();
            tabWorkflows.repaint();
            tabResearch.repaint();
            researchGoBtn.repaint();
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g0) {
            Graphics2D g2 = UiKit.aa(g0);
            int w = getWidth(), h = getHeight();
            if (w > 4 && h > 4) {
                paintFrostedCard(g2, w, h, 18f, Theme.ACCENT, false);
            }
            g2.dispose();
        }
    }

    // -------------------------------------------------------------------------
    // Clean Markdown Renderer for Research Notes
    // -------------------------------------------------------------------------
    private static void renderMarkdownDocument(StyledDocument doc, String text) {
        try {
            doc.remove(0, doc.getLength());
            SimpleAttributeSet base = new SimpleAttributeSet();
            StyleConstants.setFontFamily(base, Fnt.FAM);
            StyleConstants.setFontSize(base, 12);
            StyleConstants.setForeground(base, Theme.CAPTION_TEXT);

            SimpleAttributeSet bold = new SimpleAttributeSet(base);
            StyleConstants.setBold(bold, true);
            StyleConstants.setForeground(bold, Theme.TEXT);

            SimpleAttributeSet codeAttr = new SimpleAttributeSet(base);
            StyleConstants.setFontFamily(codeAttr, Font.MONOSPACED);
            StyleConstants.setForeground(codeAttr, Theme.CYAN_BRIGHT);

            SimpleAttributeSet linkAttr = new SimpleAttributeSet(base);
            StyleConstants.setForeground(linkAttr, Theme.ACCENT);
            StyleConstants.setUnderline(linkAttr, true);

            SimpleAttributeSet heading = new SimpleAttributeSet(bold);
            StyleConstants.setFontSize(heading, 14);
            StyleConstants.setForeground(heading, Theme.TEXT);

            SimpleAttributeSet para = new SimpleAttributeSet();
            StyleConstants.setLineSpacing(para, 0.16f);
            StyleConstants.setSpaceBelow(para, 4f);

            String[] lines = (text == null ? "" : text).replace("\r\n", "\n").split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                String trim = lines[i].trim();
                int pStart = doc.getLength();
                if (trim.isEmpty()) {
                    doc.insertString(doc.getLength(), "\n", base);
                    continue;
                }
                if (trim.startsWith("#")) {
                    String hTxt = trim.replaceFirst("^#+\\s*", "").replace("**", "");
                    doc.insertString(doc.getLength(), hTxt + (i + 1 < lines.length ? "\n" : ""), heading);
                } else {
                    String work = trim;
                    if (work.matches("^[-*]\\s+.*")) {
                        work = "\u2022  " + work.substring(2).trim();
                    }
                    insertRichLine(doc, work, base, bold, codeAttr, linkAttr);
                    if (i + 1 < lines.length) doc.insertString(doc.getLength(), "\n", base);
                }
                doc.setParagraphAttributes(pStart, Math.max(1, doc.getLength() - pStart), para, false);
            }
        } catch (Throwable ignored) {}
    }

    private static void insertRichLine(StyledDocument doc, String line,
                                       SimpleAttributeSet base, SimpleAttributeSet bold,
                                       SimpleAttributeSet codeAttr, SimpleAttributeSet linkAttr) throws Exception {
        int pos = 0;
        while (pos < line.length()) {
            int boldIdx = line.indexOf("**", pos);
            int codeIdx = line.indexOf('`', pos);
            int nextSpecial = -1;
            int kind = 0; // 1 = bold, 2 = code
            if (boldIdx >= 0 && (codeIdx < 0 || boldIdx <= codeIdx)) {
                nextSpecial = boldIdx;
                kind = 1;
            } else if (codeIdx >= 0) {
                nextSpecial = codeIdx;
                kind = 2;
            }
            if (nextSpecial < 0) {
                insertWithLinks(doc, line.substring(pos), base, linkAttr);
                break;
            }
            if (nextSpecial > pos) {
                insertWithLinks(doc, line.substring(pos, nextSpecial), base, linkAttr);
            }
            if (kind == 1) {
                int end = line.indexOf("**", nextSpecial + 2);
                if (end < 0) {
                    insertWithLinks(doc, line.substring(nextSpecial), base, linkAttr);
                    break;
                }
                doc.insertString(doc.getLength(), line.substring(nextSpecial + 2, end), bold);
                pos = end + 2;
            } else {
                int end = line.indexOf('`', nextSpecial + 1);
                if (end < 0) {
                    insertWithLinks(doc, line.substring(nextSpecial), base, linkAttr);
                    break;
                }
                doc.insertString(doc.getLength(), line.substring(nextSpecial + 1, end), codeAttr);
                pos = end + 1;
            }
        }
    }

    private static void insertWithLinks(StyledDocument doc, String segment,
                                        SimpleAttributeSet base, SimpleAttributeSet linkAttr) throws Exception {
        Matcher m = URL_RX.matcher(segment);
        int last = 0;
        while (m.find()) {
            if (m.start() > last) {
                doc.insertString(doc.getLength(), segment.substring(last, m.start()), base);
            }
            doc.insertString(doc.getLength(), m.group(), linkAttr);
            last = m.end();
        }
        if (last < segment.length()) {
            doc.insertString(doc.getLength(), segment.substring(last), base);
        }
    }

    private static String truncateChars(String s, int maxLen) {
        if (s == null || s.length() <= maxLen || maxLen < 4) return s == null ? "" : s;
        return s.substring(0, maxLen - 1).trim() + "\u2026";
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    // -------------------------------------------------------------------------
    // Minimal Custom Vector UI Widgets (Zero Default Swing Borders)
    // -------------------------------------------------------------------------
    private JButton createGlyphCloseButton() {
        JButton b = new JButton() {
            private boolean pointerOver = false;
            {
                setOpaque(false);
                setContentAreaFilled(false);
                setBorderPainted(false);
                setFocusPainted(false);
                setPreferredSize(new Dimension(24, 24));
                setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                addMouseListener(new MouseAdapter() {
                    @Override public void mouseEntered(MouseEvent e) { pointerOver = true; repaint(); }
                    @Override public void mouseExited(MouseEvent e) { pointerOver = false; repaint(); }
                });
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                if (pointerOver) {
                    g2.setColor(Theme.alpha(Theme.ELEVATED, 0.9));
                    g2.fill(new Ellipse2D.Float(1f, 1f, w - 2f, h - 2f));
                }
                UiKit.paintCloseX(g2, w / 2f, h / 2f, 3.6f, pointerOver ? Theme.TEXT : TEXT_MUTED, 1.5f);
                g2.dispose();
            }
        };
        return b;
    }

    @SuppressWarnings("serial")
    private static final class TabHeaderButton extends JButton {
        private boolean selectedTab = false;
        private boolean pointerOver = false;

        TabHeaderButton(String label) {
            super(label);
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setFont(Fnt.get(Font.BOLD, 11.6f));
            setBorder(new EmptyBorder(5, 12, 5, 12));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { pointerOver = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { pointerOver = false; repaint(); }
            });
        }

        void setSelectedTab(boolean sel) {
            this.selectedTab = sel;
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g0) {
            Graphics2D g2 = UiKit.aa(g0);
            int w = getWidth(), h = getHeight();
            RoundRectangle2D pill = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 10f, 10f);
            if (selectedTab) {
                g2.setColor(Theme.alpha(Theme.ACCENT, 0.18));
                g2.fill(pill);
                g2.setColor(Theme.alpha(Theme.ACCENT, 0.55));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(pill);
            } else if (pointerOver) {
                g2.setColor(Theme.alpha(Theme.ELEVATED, 0.85));
                g2.fill(pill);
            }
            g2.setFont(getFont());
            g2.setColor(selectedTab ? Theme.TEXT : (pointerOver ? Theme.CAPTION_TEXT : TEXT_MUTED));
            FontMetrics fm = g2.getFontMetrics();
            String txt = getText();
            g2.drawString(txt, (w - fm.stringWidth(txt)) / 2, (h + fm.getAscent() - fm.getDescent()) / 2);
            g2.dispose();
        }
    }

    @SuppressWarnings("serial")
    private static final class PillActionButton extends JButton {
        private final boolean primary;
        private Color customTint = null;
        private boolean pointerOver = false;
        private String labelText;

        PillActionButton(String label, boolean primary) {
            super(label);
            this.labelText = label;
            this.primary = primary;
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setFont(Fnt.get(Font.BOLD, 11.4f));
            setBorder(new EmptyBorder(5, 13, 5, 13));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { pointerOver = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { pointerOver = false; repaint(); }
            });
        }

        void setCustomTint(Color tint) {
            this.customTint = tint;
            repaint();
        }

        void setTextLabel(String txt) {
            this.labelText = txt;
            setText(txt);
            revalidate();
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g0) {
            Graphics2D g2 = UiKit.aa(g0);
            int w = getWidth(), h = getHeight();
            Color accent = customTint != null ? customTint : Theme.ACCENT;
            RoundRectangle2D pill = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h - 1f, h - 1f);
            if (!isEnabled()) {
                g2.setColor(Theme.alpha(Theme.ELEVATED, 0.60));
                g2.fill(pill);
                g2.setColor(Theme.alpha(Theme.BORDER, 0.50));
            } else if (primary) {
                g2.setColor(Theme.alpha(accent, pointerOver ? 0.30 : 0.20));
                g2.fill(pill);
                g2.setColor(Theme.alpha(accent, pointerOver ? 0.85 : 0.62));
            } else {
                g2.setColor(Theme.alpha(pointerOver ? accent : Theme.ELEVATED, pointerOver ? 0.22 : 0.85));
                g2.fill(pill);
                g2.setColor(Theme.alpha(pointerOver ? accent : BORDER_SUBTLE, pointerOver ? 0.72 : 0.85));
            }
            g2.setStroke(new BasicStroke(1.0f));
            g2.draw(pill);

            g2.setFont(getFont());
            Color fg = !isEnabled() ? TEXT_MUTED
                    : (primary ? Theme.TEXT : (pointerOver ? Color.WHITE : Theme.BTN_SEC_TEXT));
            g2.setColor(fg);
            FontMetrics fm = g2.getFontMetrics();
            String draw = labelText == null ? "" : labelText;
            g2.drawString(draw, (w - fm.stringWidth(draw)) / 2, (h + fm.getAscent() - fm.getDescent()) / 2);
            g2.dispose();
        }
    }

    @SuppressWarnings("serial")
    private static final class ScrollableFeedPanel extends JPanel implements Scrollable {
        @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
        @Override public int getScrollableUnitIncrement(Rectangle visibleRect, int orientation, int direction) { return 18; }
        @Override public int getScrollableBlockIncrement(Rectangle visibleRect, int orientation, int direction) { return 72; }
        @Override public boolean getScrollableTracksViewportWidth() { return true; }
        @Override public boolean getScrollableTracksViewportHeight() { return false; }
    }

    private static final class FloatingScrollBarUI extends BasicScrollBarUI {
        @Override
        protected void configureScrollBarColors() {
            thumbColor = new Color(148, 163, 184, 60);
            trackColor = new Color(0, 0, 0, 0);
        }

        @Override
        public Dimension getPreferredSize(JComponent c) {
            return (scrollbar != null && scrollbar.getOrientation() == Adjustable.HORIZONTAL)
                    ? new Dimension(super.getPreferredSize(c).width, 7)
                    : new Dimension(7, super.getPreferredSize(c).height);
        }

        @Override protected JButton createDecreaseButton(int orientation) { return zeroBtn(); }
        @Override protected JButton createIncreaseButton(int orientation) { return zeroBtn(); }

        private static JButton zeroBtn() {
            JButton b = new JButton();
            Dimension z = new Dimension(0, 0);
            b.setPreferredSize(z);
            b.setMinimumSize(z);
            b.setMaximumSize(z);
            b.setFocusable(false);
            b.setBorderPainted(false);
            b.setContentAreaFilled(false);
            return b;
        }

        @Override
        protected void paintTrack(Graphics g, JComponent c, Rectangle r) {
            // Transparent track for frosted drawer
        }

        @Override
        protected void paintThumb(Graphics g, JComponent c, Rectangle r) {
            if (r.isEmpty() || !scrollbar.isEnabled()) return;
            Graphics2D g2 = UiKit.aa(g);
            boolean hot = isThumbRollover() || isDragging;
            g2.setColor(hot ? Theme.alpha(Theme.ACCENT, 0.58) : new Color(148, 163, 184, 60));
            int pad = 1;
            int w = Math.max(4, r.width - pad * 2);
            int h = Math.max(4, r.height - pad * 2);
            g2.fill(new RoundRectangle2D.Float(r.x + pad, r.y + pad, w, h, 7f, 7f));
            g2.dispose();
        }
    }
}
