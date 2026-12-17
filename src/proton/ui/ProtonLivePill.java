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
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import javax.imageio.ImageIO;
import javax.sound.sampled.*;
@SuppressWarnings("serial")
public final class ProtonLivePill extends JWindow {
    static final int PILL_W = 540;
    static final int PILL_H = 88;
    static final int CONFIRM_EXTRA_H = 38;

    private static volatile ProtonLivePill activePill;

    private final ProtonFrame owner;
    private volatile ProtonLiveEngine engine;
    private final JPanel root;
    private final JTextField steerField;
    private final javax.swing.Timer animTimer;
    private javax.swing.Timer flashTimer;

    private volatile String subtitle = "PROTON Live ready";
    private volatile String snapFlashText = "";
    private volatile String confirmPrompt = "";
    private volatile boolean showingConfirm = false;

    private final Rectangle modeChipR = new Rectangle();
    private final Rectangle screenChipR = new Rectangle();
    private final Rectangle micChipR = new Rectangle();
    private final Rectangle snapChipR = new Rectangle();
    private final Rectangle closeChipR = new Rectangle();
    private final Rectangle approveBtnR = new Rectangle();
    private final Rectangle cancelBtnR = new Rectangle();

    private int hoverChip = 0; // 1=mode, 2=screen, 3=mic, 4=snap, 5=close, 6=approve, 7=cancel
    private Point dragOffset;

    private ProtonLivePill(ProtonFrame owner, ProtonLiveEngine engine) {
        super((Frame) null);
        this.owner = owner;
        this.engine = engine;
        setAlwaysOnTop(true);
        setFocusableWindowState(false);
        try { setAutoRequestFocus(false); } catch (Throwable ignored) {}
        try { setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) { setBackground(Theme.SURFACE); }
        setSize(PILL_W, PILL_H);

        root = new JPanel(null) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D bg = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 20f, 20f);
                g2.setColor(new Color(0x0B, 0x0F, 0x1A, 244));
                g2.fill(bg);
                g2.setColor(showingConfirm ? new Color(0xF59E0B) : Theme.BORDER);
                g2.setStroke(new BasicStroke(1.1f));
                g2.draw(bg);

                // Row 1: Animated Audio Waveform + Model Badge + Transparency Indicator + Control Chips
                int waveX = 14, waveY = 20;
                float lvl = ProtonLivePill.this.engine != null ? ProtonLivePill.this.engine.getWaveformLevel() : 0f;
                long nowMs = System.currentTimeMillis();
                for (int i = 0; i < 6; i++) {
                    double osc = 0.25 + 0.75 * Math.abs(Math.sin(nowMs / 140.0 + i * 0.85));
                    float bh = Math.max(4f, 4f + 14f * Math.max(0.08f, lvl) * (float) osc);
                    int bx = waveX + i * 4;
                    g2.setColor(ProtonLivePill.this.engine != null && ProtonLivePill.this.engine.isMicMuted()
                            ? Theme.TEXT3 : Theme.ACCENT);
                    g2.fill(new RoundRectangle2D.Float(bx, waveY - bh / 2f, 2.4f, bh, 2f, 2f));
                }

                String modelBadge = ProtonLivePill.this.engine != null ? ProtonLivePill.this.engine.getActiveModelBadge() : "Gemini 4 Live";
                String privBadge = PrivacyShield.captureModeLabel();
                int cx = 44;
                cx += drawMiniChip(g2, cx, 10, modelBadge, true, Theme.ACCENT, false) + 5;
                drawMiniChip(g2, cx, 10, privBadge,
                        ScreenStreamKit.mode != ScreenStreamKit.StreamMode.OFF,
                        PrivacyShield.appScopedMode ? new Color(0x34D399) : Theme.CYAN_BRIGHT, false);

                // Right-aligned toggle chips: [BG/DRIVE/DRY] [Screen] [Mic] [Snap] [x]
                int rx = w - 12;
                int cw = 22;
                rx -= cw;
                closeChipR.setBounds(rx, 10, cw, 20);
                drawPillBtn(g2, closeChipR, "\u00D7", hoverChip == 5, Theme.ERR, false);

                String snapLbl = SnapTriggerKit.enabled ? "Snap" : "Snap Off";
                int sw = measureChip(g2, snapLbl);
                rx -= (sw + 5);
                snapChipR.setBounds(rx, 10, sw, 20);
                drawPillBtn(g2, snapChipR, snapLbl, hoverChip == 4, new Color(0xF59E0B), SnapTriggerKit.enabled);

                String micLbl = (ProtonLivePill.this.engine != null && ProtonLivePill.this.engine.isMicMuted()) ? "Muted" : "Mic";
                int mw = measureChip(g2, micLbl);
                rx -= (mw + 5);
                micChipR.setBounds(rx, 10, mw, 20);
                boolean micOn = ProtonLivePill.this.engine == null || !ProtonLivePill.this.engine.isMicMuted();
                drawPillBtn(g2, micChipR, micLbl, hoverChip == 3, new Color(0x34D399), micOn);

                String scrLbl = ScreenStreamKit.mode == ScreenStreamKit.StreamMode.OFF ? "Scr:Off"
                        : (ScreenStreamKit.mode == ScreenStreamKit.StreamMode.APP_SCOPED ? "Scr:App" : "Scr:Full");
                int scw = measureChip(g2, scrLbl);
                rx -= (scw + 5);
                screenChipR.setBounds(rx, 10, scw, 20);
                drawPillBtn(g2, screenChipR, scrLbl, hoverChip == 2, Theme.CYAN_BRIGHT,
                        ScreenStreamKit.mode != ScreenStreamKit.StreamMode.OFF);

                String modeLbl = AppState.executionMode.chip;
                int mdw = measureChip(g2, modeLbl);
                rx -= (mdw + 5);
                modeChipR.setBounds(rx, 10, mdw, 20);
                Color modeCol = AppState.executionMode == ExecutionMode.BACKGROUND ? new Color(0x34D399)
                        : (AppState.executionMode == ExecutionMode.DRY_RUN ? new Color(0xF59E0B) : Theme.ACCENT);
                drawPillBtn(g2, modeChipR, modeLbl, hoverChip == 1, modeCol, true);

                // Row 2: 1-line scrolling subtitle / snap flash
                String sub = !snapFlashText.isEmpty() ? snapFlashText : subtitle;
                g2.setFont(Fnt.get(Font.PLAIN, 11.2f));
                g2.setColor(!snapFlashText.isEmpty() ? new Color(0xFCD34D) : Theme.TEXT2);
                FontMetrics sfm = g2.getFontMetrics();
                int maxSubW = w - 28;
                String drawSub = sub == null ? "" : sub;
                if (sfm.stringWidth(drawSub) > maxSubW) {
                    while (drawSub.length() > 4 && sfm.stringWidth(drawSub + "\u2026") > maxSubW) {
                        drawSub = drawSub.substring(0, drawSub.length() - 1);
                    }
                    drawSub += "\u2026";
                }
                g2.drawString(drawSub, 14, 46);

                // Row 3: SafetyGate Approve/Cancel bar if paused for confirmation
                if (showingConfirm) {
                    int cy = PILL_H - 2;
                    g2.setColor(new Color(30, 24, 12, 220));
                    g2.fill(new RoundRectangle2D.Float(10, cy, w - 20, 30, 10, 10));
                    g2.setFont(Fnt.get(Font.BOLD, 10.8f));
                    g2.setColor(new Color(0xFCD34D));
                    String cp = confirmPrompt;
                    if (cp.length() > 44) cp = cp.substring(0, 41) + "...";
                    g2.drawString(cp, 18, cy + 19);

                    cancelBtnR.setBounds(w - 72, cy + 4, 54, 22);
                    approveBtnR.setBounds(w - 144, cy + 4, 66, 22);
                    drawPillBtn(g2, approveBtnR, "Approve", hoverChip == 6, new Color(0x22C55E), true);
                    drawPillBtn(g2, cancelBtnR, "Cancel", hoverChip == 7, Theme.ERR, false);
                } else {
                    approveBtnR.setBounds(0, 0, 0, 0);
                    cancelBtnR.setBounds(0, 0, 0, 0);
                }
                g2.dispose();
            }
        };

        steerField = new JTextField() {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 10f, 10f);
                g2.setColor(new Color(0x11, 0x16, 0x26));
                g2.fill(rr);
                g2.setColor(isFocusOwner() ? Theme.ACCENT : Theme.BORDER);
                g2.draw(rr);
                g2.dispose();
                super.paintComponent(g);
                if (getText().isEmpty()) {
                    Graphics2D gp = UiKit.aa(g);
                    gp.setFont(getFont());
                    gp.setColor(Theme.TEXT3);
                    FontMetrics fm = gp.getFontMetrics();
                    gp.drawString("Steer mid-flight or ask (Enter) \u2014 keeps focus on your app...", 10,
                            (h + fm.getAscent() - fm.getDescent()) / 2);
                    gp.dispose();
                }
            }
        };
        steerField.setOpaque(false);
        steerField.setForeground(Theme.TEXT);
        steerField.setCaretColor(Theme.ACCENT);
        steerField.setFont(Fnt.get(Font.PLAIN, 11.5f));
        steerField.setBorder(new EmptyBorder(2, 10, 2, 10));
        steerField.setBounds(12, 55, PILL_W - 24, 24);
        steerField.addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) {
                setFocusableWindowState(true);
                requestFocus();
                steerField.requestFocusInWindow();
            }
        });
        steerField.addFocusListener(new FocusAdapter() {
            @Override public void focusLost(FocusEvent e) {
                setFocusableWindowState(false);
            }
        });
        steerField.addActionListener(e -> {
            String txt = steerField.getText().trim();
            steerField.setText("");
            setFocusableWindowState(false);
            if (!txt.isEmpty() && ProtonLivePill.this.engine != null) {
                ProtonLivePill.this.engine.steerText(txt);
            }
        });
        root.add(steerField);

        MouseAdapter ma = new MouseAdapter() {
            @Override public void mouseMoved(MouseEvent e) {
                Point p = e.getPoint();
                int next = 0;
                if (modeChipR.contains(p)) next = 1;
                else if (screenChipR.contains(p)) next = 2;
                else if (micChipR.contains(p)) next = 3;
                else if (snapChipR.contains(p)) next = 4;
                else if (closeChipR.contains(p)) next = 5;
                else if (showingConfirm && approveBtnR.contains(p)) next = 6;
                else if (showingConfirm && cancelBtnR.contains(p)) next = 7;
                if (next != hoverChip) {
                    hoverChip = next;
                    root.setCursor(Cursor.getPredefinedCursor(next > 0 ? Cursor.HAND_CURSOR : Cursor.MOVE_CURSOR));
                    root.repaint();
                }
            }
            @Override public void mousePressed(MouseEvent e) {
                Point p = e.getPoint();
                if (modeChipR.contains(p)) {
                    AppState.setExecutionMode(AppState.executionMode.next());
                    flashStatus("Mode: " + AppState.executionMode.label);
                    return;
                }
                if (screenChipR.contains(p)) {
                    ScreenStreamKit.cycleMode();
                    flashStatus("Capture: " + PrivacyShield.captureModeLabel());
                    return;
                }
                if (micChipR.contains(p)) {
                    ProtonLiveEngine.toggleMicMute();
                    return;
                }
                if (snapChipR.contains(p)) {
                    SnapTriggerKit.setEnabled(!SnapTriggerKit.enabled);
                    flashStatus("Finger-Snap: " + (SnapTriggerKit.enabled ? "On" : "Off"));
                    return;
                }
                if (closeChipR.contains(p)) {
                    ProtonLiveEngine.stopActive();
                    hideActive();
                    return;
                }
                if (showingConfirm && approveBtnR.contains(p)) {
                    showingConfirm = false;
                    setSize(PILL_W, PILL_H);
                    SafetyGate.resolvePendingApproval(true);
                    return;
                }
                if (showingConfirm && cancelBtnR.contains(p)) {
                    showingConfirm = false;
                    setSize(PILL_W, PILL_H);
                    SafetyGate.resolvePendingApproval(false);
                    return;
                }
                dragOffset = p;
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (dragOffset != null) {
                    Point scr = e.getLocationOnScreen();
                    setLocation(scr.x - dragOffset.x, scr.y - dragOffset.y);
                }
            }
            @Override public void mouseReleased(MouseEvent e) { dragOffset = null; }
        };
        root.addMouseListener(ma);
        root.addMouseMotionListener(ma);

        setContentPane(root);
        positionTopCenter();

        animTimer = new javax.swing.Timer(45, e -> {
            if (isVisible()) root.repaint();
        });
        animTimer.setCoalesce(true);
    }

    private static int measureChip(Graphics2D g2, String label) {
        g2.setFont(Fnt.get(Font.BOLD, 10f));
        return g2.getFontMetrics().stringWidth(label) + 14;
    }

    private static int drawMiniChip(Graphics2D g2, int x, int y, String label, boolean active, Color col, boolean dot) {
        g2.setFont(Fnt.get(Font.BOLD, 10f));
        FontMetrics fm = g2.getFontMetrics();
        int cw = fm.stringWidth(label) + 14 + (dot ? 6 : 0);
        int ch = 20;
        RoundRectangle2D rr = new RoundRectangle2D.Float(x, y, cw, ch, ch, ch);
        g2.setColor(active ? Theme.alpha(col, 0.16) : new Color(0x13, 0x18, 0x26));
        g2.fill(rr);
        g2.setColor(active ? Theme.alpha(col, 0.50) : Theme.BORDER);
        g2.draw(rr);
        g2.setColor(active ? Theme.mix(col, Theme.TEXT, 0.35f) : Theme.TEXT3);
        g2.drawString(label, x + 7, y + (ch + fm.getAscent() - fm.getDescent()) / 2);
        return cw;
    }

    private static void drawPillBtn(Graphics2D g2, Rectangle r, String label, boolean hover, Color col, boolean active) {
        RoundRectangle2D rr = new RoundRectangle2D.Float(r.x, r.y, r.width, r.height, r.height, r.height);
        g2.setColor(hover ? Theme.alpha(col, 0.30) : (active ? Theme.alpha(col, 0.15) : Theme.ELEVATED));
        g2.fill(rr);
        g2.setColor(hover || active ? col : Theme.BORDER);
        g2.draw(rr);
        g2.setFont(Fnt.get(Font.BOLD, 10f));
        FontMetrics fm = g2.getFontMetrics();
        g2.setColor(hover || active ? Color.WHITE : Theme.TEXT2);
        g2.drawString(label, r.x + (r.width - fm.stringWidth(label)) / 2,
                r.y + (r.height + fm.getAscent() - fm.getDescent()) / 2);
    }

    private void positionTopCenter() {
        try {
            Rectangle scr = ScreenCoords.primaryLogicalBounds();
            setLocation(scr.x + (scr.width - PILL_W) / 2, scr.y + 18);
        } catch (Throwable ignored) {}
    }

    public static void showForEngine(ProtonFrame frame, ProtonLiveEngine eng) {
        Runnable r = () -> {
            if (activePill == null) activePill = new ProtonLivePill(frame, eng);
            else activePill.engine = eng;
            ProtonLivePill pill = activePill;
            eng.setCallbacks(
                    txt -> SwingUtilities.invokeLater(() -> { pill.subtitle = txt; pill.root.repaint(); }),
                    () -> SwingUtilities.invokeLater(pill.root::repaint));
            SnapTriggerKit.onSnapUiFlash = () -> SwingUtilities.invokeLater(() -> pill.flashStatus("\u26A1 Snap Triggered"));
            SafetyGate.customApprovalPresenter = prompt -> {
                CompletableFuture<Boolean> fut = new CompletableFuture<>();
                SwingUtilities.invokeLater(() -> {
                    pill.confirmPrompt = prompt;
                    pill.showingConfirm = true;
                    pill.setSize(PILL_W, PILL_H + CONFIRM_EXTRA_H);
                    if (!pill.isVisible()) pill.setVisible(true);
                    pill.root.repaint();
                });
                return fut;
            };
            pill.setVisible(true);
            if (!pill.animTimer.isRunning()) pill.animTimer.start();
        };
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }

    static void flashStatus(String msg) {
        ProtonLivePill pill = activePill;
        if (pill == null) return;
        SwingUtilities.invokeLater(() -> {
            pill.snapFlashText = msg == null ? "" : msg;
            if (pill.flashTimer != null) pill.flashTimer.stop();
            pill.flashTimer = new javax.swing.Timer(1800, e -> {
                pill.snapFlashText = "";
                pill.root.repaint();
            });
            pill.flashTimer.setRepeats(false);
            pill.flashTimer.start();
            pill.root.repaint();
        });
    }

    public static void hideActive() {
        ProtonLivePill pill = activePill;
        if (pill == null) return;
        SafetyGate.customApprovalPresenter = null;
        SwingUtilities.invokeLater(() -> {
            pill.animTimer.stop();
            pill.showingConfirm = false;
            pill.setSize(PILL_W, PILL_H);
            pill.setVisible(false);
        });
    }

    public static void disposeActive() {
        ProtonLivePill pill = activePill;
        activePill = null;
        if (pill == null) return;
        SafetyGate.customApprovalPresenter = null;
        Runnable r = () -> {
            try { pill.animTimer.stop(); } catch (Throwable ignored) {}
            try { if (pill.flashTimer != null) pill.flashTimer.stop(); } catch (Throwable ignored) {}
            try { pill.dispose(); } catch (Throwable ignored) {}
        };
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }
}
