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
public class ActionPillOverlay extends JWindow {
    static final int W = 436;
    static final int H = 52;
    private static volatile ActionPillOverlay activeInstance;
    private static volatile boolean captureSuspended = false;

    private final S s;
    private final Runnable onAbort;
    private final Runnable onRestore;
    private final Runnable onResume;
    private final javax.swing.Timer pulseTimer;
    private javax.swing.Timer hideTimer;
    private boolean hoverStop = false;
    private boolean hoverResume = false;
    private boolean hoverPause = false;
    private boolean hoverPill = false;
    private final Rectangle stopR = new Rectangle();
    private final Rectangle resumeR = new Rectangle();
    private final Rectangle pauseR = new Rectangle();

    ActionPillOverlay(S s, Runnable onAbort, Runnable onRestore) {
        this(s, onAbort, onRestore, null);
    }

    ActionPillOverlay(S s, Runnable onAbort, Runnable onRestore, Runnable onResume) {
        super((Frame) null);
        activeInstance = this;
        this.s = s;
        this.onAbort = onAbort;
        this.onRestore = onRestore;
        this.onResume = onResume;
        setAlwaysOnTop(true);
        setFocusableWindowState(false);
        try { setAutoRequestFocus(false); } catch (Throwable ignored) {}
        try { setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) { setBackground(Theme.SURFACE); }
        setSize(W, H);
        setLayout(new BorderLayout());

        JComponent pill = new JComponent() {
            {
                setOpaque(false);
                setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                MouseAdapter ma = new MouseAdapter() {
                    @Override public void mouseMoved(MouseEvent e) {
                        boolean hs = stopR.contains(e.getPoint());
                        boolean hr = s.companionPaused && resumeR.contains(e.getPoint());
                        boolean hpa = !s.companionDone && !s.companionPaused && s.missionActive && pauseR.contains(e.getPoint());
                        boolean hp = !hs && !hr && !hpa;
                        if (hs != hoverStop || hr != hoverResume || hpa != hoverPause || hp != hoverPill) {
                            hoverStop = hs; hoverResume = hr; hoverPause = hpa; hoverPill = hp; repaint();
                        }
                    }
                    @Override public void mouseExited(MouseEvent e) {
                        if (hoverStop || hoverResume || hoverPause || hoverPill) {
                            hoverStop = false; hoverResume = false; hoverPause = false; hoverPill = false; repaint();
                        }
                    }
                    @Override public void mouseClicked(MouseEvent e) {
                        if (!SwingUtilities.isLeftMouseButton(e)) return;
                        if (stopR.contains(e.getPoint())) {
                            if (ActionPillOverlay.this.onAbort != null) ActionPillOverlay.this.onAbort.run();
                        } else if (s.companionPaused && resumeR.contains(e.getPoint())) {
                            HumanCursor.syncLastPointerFromScreen();
                            s.companionPaused = false;
                            s.companionConfirmMode = false;
                            if (ActionPillOverlay.this.onResume != null) ActionPillOverlay.this.onResume.run();
                            else repaint();
                        } else if (!s.companionDone && !s.companionPaused && s.missionActive && pauseR.contains(e.getPoint())) {
                            s.companionPaused = true;
                            if (s.companionSublabel == null || s.companionSublabel.trim().isEmpty()) {
                                s.companionSublabel = "Paused by user \u2014 click Resume to continue";
                            }
                            repaint();
                        } else {
                            if (ActionPillOverlay.this.onRestore != null) ActionPillOverlay.this.onRestore.run();
                        }
                    }
                };
                addMouseListener(ma);
                addMouseMotionListener(ma);
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                boolean done = s.companionDone;
                boolean paused = !done && s.companionPaused;
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);
                g2.setColor(Theme.SURFACE);
                g2.fill(rr);
                Color borderCol = paused ? new Color(0xF59E0B) : (hoverPill ? Theme.BORDER_FOCUS : Theme.BORDER);
                g2.setColor(borderCol);
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);

                Color dotCol = done ? new Color(0x22C55E) : (paused ? new Color(0xF59E0B) : Theme.ACCENT);
                double pulse = (done || paused) ? 1.0 : (0.55 + 0.45 * Math.sin(System.currentTimeMillis() / 240.0));
                int dx = 18, cy = h / 2;
                g2.setColor(Theme.alpha(dotCol, 0.25 * pulse));
                g2.fill(new Ellipse2D.Double(dx - 7, cy - 7, 14, 14));
                g2.setColor(dotCol);
                g2.fill(new Ellipse2D.Double(dx - 4, cy - 4, 8, 8));

                int sbW = 54, sbH = 26;
                int sbX = w - 10 - sbW, sbY = (h - sbH) / 2;
                stopR.setBounds(sbX, sbY, sbW, sbH);
                int rightTextLimit = done ? (w - 16) : (sbX - 10);

                if (paused) {
                    pauseR.setBounds(0, 0, 0, 0);
                    String btnTxt = s.companionConfirmMode ? "Confirm & Continue" : "Resume";
                    int rw = s.companionConfirmMode ? 126 : 64;
                    int rx = sbX - 6 - rw;
                    resumeR.setBounds(rx, sbY, rw, sbH);
                    RoundRectangle2D rrr = new RoundRectangle2D.Float(rx, sbY, rw, sbH, sbH, sbH);
                    g2.setColor(hoverResume ? new Color(0xF59E0B) : Theme.alpha(new Color(0xF59E0B), 0.18));
                    g2.fill(rrr);
                    g2.setColor(new Color(0xF59E0B));
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(rrr);
                    g2.setFont(Fnt.get(Font.BOLD, 11f));
                    g2.setColor(hoverResume ? Color.BLACK : new Color(0xFCD34D));
                    FontMetrics rfm = g2.getFontMetrics();
                    g2.drawString(btnTxt, rx + (rw - rfm.stringWidth(btnTxt)) / 2,
                            sbY + (sbH + rfm.getAscent() - rfm.getDescent()) / 2);
                    rightTextLimit = rx - 8;
                } else {
                    resumeR.setBounds(0, 0, 0, 0);
                    if (!done && s.missionActive) {
                        int pw = 56;
                        int px = sbX - 6 - pw;
                        pauseR.setBounds(px, sbY, pw, sbH);
                        RoundRectangle2D prr = new RoundRectangle2D.Float(px, sbY, pw, sbH, sbH, sbH);
                        g2.setColor(hoverPause ? Theme.alpha(Theme.ACCENT, 0.22) : Theme.ELEVATED);
                        g2.fill(prr);
                        g2.setColor(hoverPause ? Theme.ACCENT : Theme.BORDER);
                        g2.setStroke(new BasicStroke(1f));
                        g2.draw(prr);
                        g2.setFont(Fnt.get(Font.BOLD, 11f));
                        g2.setColor(hoverPause ? Theme.TEXT : Theme.TEXT2);
                        FontMetrics pfm = g2.getFontMetrics();
                        g2.drawString("Pause", px + (pw - pfm.stringWidth("Pause")) / 2,
                                sbY + (sbH + pfm.getAscent() - pfm.getDescent()) / 2);
                        rightTextLimit = px - 8;
                    } else {
                        pauseR.setBounds(0, 0, 0, 0);
                    }
                }

                if (!done) {
                    RoundRectangle2D srr = new RoundRectangle2D.Float(sbX, sbY, sbW, sbH, sbH, sbH);
                    g2.setColor(hoverStop ? Theme.alpha(Theme.ERR, 0.26) : Theme.ELEVATED);
                    g2.fill(srr);
                    g2.setColor(hoverStop ? Theme.ERR : Theme.BORDER);
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(srr);
                    g2.setFont(Fnt.get(Font.BOLD, 11f));
                    g2.setColor(hoverStop ? Color.WHITE : Theme.TEXT2);
                    FontMetrics sfm = g2.getFontMetrics();
                    g2.drawString("Stop", sbX + (sbW - sfm.stringWidth("Stop")) / 2,
                            sbY + (sbH + sfm.getAscent() - sfm.getDescent()) / 2);
                }

                String sub = s.companionSublabel == null ? "" : s.companionSublabel.trim();
                String label;
                if (done) {
                    label = "Done";
                } else if (paused) {
                    String act = s.companionLabel == null ? "" : s.companionLabel.trim();
                    label = act.isEmpty() ? "Paused \u2014 you took control" : act;
                } else {
                    String act = s.companionLabel == null ? "" : s.companionLabel.trim();
                    if (s.missionActive) {
                        label = act.isEmpty() ? "Running mission..." : act;
                    } else if (s.companionTotal > 0 && s.companionStep > 0) {
                        label = s.companionStep + "/" + s.companionTotal
                                + (act.isEmpty() ? "" : " \u00B7 " + act);
                    } else {
                        label = act.isEmpty() ? "Working..." : act;
                    }
                }
                int textX = 34;
                int maxW = rightTextLimit - textX;
                if (!done && (s.missionActive || !sub.isEmpty())) {
                    g2.setFont(Fnt.get(Font.BOLD, 11.4f));
                    g2.setColor(paused ? new Color(0xFDE68A) : Theme.TEXT);
                    FontMetrics tfm = g2.getFontMetrics();
                    if (tfm.stringWidth(label) > maxW && maxW > 20) {
                        while (label.length() > 3 && tfm.stringWidth(label + "\u2026") > maxW) {
                            label = label.substring(0, label.length() - 1);
                        }
                        label = label + "\u2026";
                    }
                    g2.drawString(label, textX, cy - 3);

                    if (!sub.isEmpty()) {
                        g2.setFont(Fnt.get(Font.PLAIN, 10.2f));
                        g2.setColor(paused ? new Color(0xFCD34D) : Theme.TEXT2);
                        FontMetrics subFm = g2.getFontMetrics();
                        String subDraw = sub;
                        if (subFm.stringWidth(subDraw) > maxW && maxW > 20) {
                            while (subDraw.length() > 3 && subFm.stringWidth(subDraw + "\u2026") > maxW) {
                                subDraw = subDraw.substring(0, subDraw.length() - 1);
                            }
                            subDraw = subDraw + "\u2026";
                        }
                        g2.drawString(subDraw, textX, cy + 12);
                    }
                } else {
                    g2.setFont(Fnt.get(Font.BOLD, 12f));
                    g2.setColor(done ? new Color(0x86EFAC) : (paused ? new Color(0xFDE68A) : Theme.TEXT));
                    FontMetrics tfm = g2.getFontMetrics();
                    if (tfm.stringWidth(label) > maxW && maxW > 20) {
                        while (label.length() > 3 && tfm.stringWidth(label + "\u2026") > maxW) {
                            label = label.substring(0, label.length() - 1);
                        }
                        label = label + "\u2026";
                    }
                    g2.drawString(label, textX, cy + (tfm.getAscent() - tfm.getDescent()) / 2);
                }
                g2.dispose();
            }
        };
        add(pill, BorderLayout.CENTER);

        pulseTimer = new javax.swing.Timer(40, e -> {
            if (isVisible()) repaint();
        });
        pulseTimer.setCoalesce(true);
        positionTopCenter();
    }

    void positionTopCenter() {
        try {
            Rectangle scr = GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
            int x = scr.x + (scr.width - W) / 2;
            int y = scr.y + 18;
            setLocation(x, y);
        } catch (Throwable ignored) {}
    }

    void showOverlay() {
        if (hideTimer != null) hideTimer.stop();
        positionTopCenter();
        if (!isVisible()) setVisible(true);
        if (!pulseTimer.isRunning()) pulseTimer.start();
        repaint();
    }

    void showDoneThenHide() {
        if (hideTimer != null) hideTimer.stop();
        repaint();
        hideTimer = new javax.swing.Timer(900, e -> hideOverlay());
        hideTimer.setRepeats(false);
        hideTimer.start();
    }

    public static boolean isActiveVisible() {
        ActionPillOverlay p = activeInstance;
        return p != null && p.isVisible();
    }

    boolean isPausedForTest() { return s.companionPaused; }

    void clickPauseForTest() {
        s.companionPaused = true;
        repaint();
    }

    void clickResumeForTest() {
        HumanCursor.syncLastPointerFromScreen();
        s.companionPaused = false;
        s.companionConfirmMode = false;
        if (onResume != null) onResume.run();
        else repaint();
    }

    void hideOverlay() {
        captureSuspended = false;
        if (hideTimer != null) hideTimer.stop();
        if (pulseTimer.isRunning()) pulseTimer.stop();
        if (isVisible()) setVisible(false);
    }

    public static boolean suspendForCapture() {
        ActionPillOverlay p = activeInstance;
        if (p == null) return false;
        final boolean[] was = {false};
        try {
            Runnable r = () -> {
                if (p.isVisible()) {
                    p.setVisible(false);
                    captureSuspended = true;
                    was[0] = true;
                }
            };
            if (SwingUtilities.isEventDispatchThread()) r.run();
            else SwingUtilities.invokeAndWait(r);
            if (was[0]) Thread.sleep(75);
        } catch (Throwable ignored) {}
        return was[0];
    }

    public static void resumeForCapture() {
        if (!captureSuspended) return;
        captureSuspended = false;
        ActionPillOverlay p = activeInstance;
        if (p != null) {
            SwingUtilities.invokeLater(() -> {
                if (!p.isVisible()) {
                    p.positionTopCenter();
                    p.setVisible(true);
                }
            });
        }
    }

    void disposeOverlay() {
        if (activeInstance == this) activeInstance = null;
        hideOverlay();
        try { dispose(); } catch (Throwable ignored) {}
    }
}
