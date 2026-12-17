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
public final class TargetRingOverlay {

    static final int SIZE = 48;
    static final Color COL_UIA_OCR       = new Color(0x34D399); // Emerald
    static final Color COL_MAGNETIC_SNAP = new Color(0x38BDF8); // Cyan
    static final Color COL_NATIVE_VISION = new Color(0xA855F7); // Violet
    static final Color COL_DRY_RUN       = new Color(0xF59E0B); // Amber

    public static volatile boolean enabled = loadEnabled();
    private static volatile JWindow ringWin;
    private static volatile JWindow tagWin;
    private static volatile javax.swing.Timer dryRunHideTimer;
    private static volatile LockSource activeSource = LockSource.NATIVE_VISION;
    private static volatile String activeTagText = "";
    private static volatile LockSource lastFlashedSource = null;
    private static volatile Point lastFlashedPos = null;
    private static volatile String lastFlashedTag = "";

    static boolean loadEnabled() {
        try { return Prefs.getBool("vision.targetRing", true); } catch (Throwable t) { return true; }
    }

    static void setEnabled(boolean on) {
        enabled = on;
        try { Prefs.setBool("vision.targetRing", on); } catch (Throwable ignored) {}
    }

    static Color colorFor(LockSource src) {
        if (src == LockSource.UIA_OCR) return COL_UIA_OCR;
        if (src == LockSource.MAGNETIC_SNAP) return COL_MAGNETIC_SNAP;
        if (src == LockSource.DRY_RUN) return COL_DRY_RUN;
        return COL_NATIVE_VISION;
    }

    static LockSource getLastFlashedSourceForTest() { return lastFlashedSource; }
    static Point getLastFlashedPosForTest() { return lastFlashedPos; }
    static String getLastFlashedTagForTest() { return lastFlashedTag; }

    private static JWindow ensureWindowOnEdt() {
        if (ringWin != null) return ringWin;
        JWindow w = new JWindow((Frame) null);
        w.setAlwaysOnTop(true);
        w.setFocusableWindowState(false);
        try { w.setAutoRequestFocus(false); } catch (Throwable ignored) {}
        try { w.setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) {}
        w.setSize(SIZE, SIZE);
        JComponent canvas = new JComponent() {
            { setOpaque(false); }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                Color col = colorFor(activeSource);
                int cx = getWidth() / 2, cy = getHeight() / 2;
                g2.setColor(Theme.alpha(col, 0.24));
                g2.setStroke(new BasicStroke(4.5f));
                g2.draw(new Ellipse2D.Double(cx - 17.5, cy - 17.5, 35, 35));
                g2.setColor(col);
                g2.setStroke(new BasicStroke(2.0f));
                g2.draw(new Ellipse2D.Double(cx - 14.5, cy - 14.5, 29, 29));
                g2.setStroke(new BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                g2.drawLine(cx - 21, cy, cx - 8, cy);
                g2.drawLine(cx + 8, cy, cx + 21, cy);
                g2.drawLine(cx, cy - 21, cx, cy - 8);
                g2.drawLine(cx, cy + 8, cx, cy + 21);
                g2.setColor(Color.WHITE);
                g2.fill(new Ellipse2D.Double(cx - 2.2, cy - 2.2, 4.4, 4.4));
                g2.dispose();
            }
        };
        w.setLayout(new BorderLayout());
        w.add(canvas, BorderLayout.CENTER);
        ringWin = w;
        return w;
    }

    private static JWindow ensureTagWindowOnEdt() {
        if (tagWin != null) return tagWin;
        JWindow tw = new JWindow((Frame) null);
        tw.setAlwaysOnTop(true);
        tw.setFocusableWindowState(false);
        try { tw.setAutoRequestFocus(false); } catch (Throwable ignored) {}
        try { tw.setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) {}
        JComponent badge = new JComponent() {
            { setOpaque(false); }
            @Override protected void paintComponent(Graphics g) {
                String txt = activeTagText;
                if (txt == null || txt.isEmpty()) return;
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                Color col = colorFor(activeSource);
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);
                g2.setColor(new Color(10, 14, 24, 232));
                g2.fill(rr);
                g2.setColor(Theme.alpha(col, 0.72));
                g2.setStroke(new BasicStroke(1.1f));
                g2.draw(rr);
                g2.setColor(col);
                g2.fill(new Ellipse2D.Double(8, (h - 6) / 2.0, 6, 6));
                g2.setFont(Fnt.get(Font.BOLD, 10.8f));
                g2.setColor(new Color(0xF8FAFC));
                FontMetrics fm = g2.getFontMetrics();
                g2.drawString(txt, 19, (h + fm.getAscent() - fm.getDescent()) / 2);
                g2.dispose();
            }
        };
        tw.setLayout(new BorderLayout());
        tw.add(badge, BorderLayout.CENTER);
        tagWin = tw;
        return tw;
    }

    public static void hideImmediate() {
        try {
            if (dryRunHideTimer != null) dryRunHideTimer.stop();
        } catch (Throwable ignored) {}
        Runnable r = () -> {
            if (ringWin != null && ringWin.isVisible()) ringWin.setVisible(false);
            if (tagWin != null && tagWin.isVisible()) tagWin.setVisible(false);
        };
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }

    private static void showOverlayAtOnEdt(int logicalX, int logicalY, LockSource src, String actionTag) {
        JWindow w = ensureWindowOnEdt();
        activeSource = src;
        w.setLocation(logicalX - SIZE / 2, logicalY - SIZE / 2);
        if (!w.isVisible()) w.setVisible(true);
        w.repaint();

        String cleanTag = actionTag == null ? "" : actionTag.trim();
        if (cleanTag.length() > 44) cleanTag = cleanTag.substring(0, 41) + "...";
        activeTagText = cleanTag;
        if (!cleanTag.isEmpty()) {
            JWindow tw = ensureTagWindowOnEdt();
            FontMetrics fm = tw.getFontMetrics(Fnt.get(Font.BOLD, 10.8f));
            int bw = Math.max(80, Math.min(290, fm.stringWidth(cleanTag) + 30));
            int bh = 24;
            Rectangle vb = Brain.virtualBounds();
            int tx = logicalX + SIZE / 2 + 6;
            if (tx + bw > vb.x + vb.width - 8) tx = logicalX - SIZE / 2 - bw - 6;
            tx = Math.max(vb.x + 4, Math.min(vb.x + vb.width - bw - 4, tx));
            int ty = Math.max(vb.y + 4, Math.min(vb.y + vb.height - bh - 4, logicalY - bh / 2));
            tw.setBounds(tx, ty, bw, bh);
            if (!tw.isVisible()) tw.setVisible(true);
            tw.repaint();
        } else if (tagWin != null && tagWin.isVisible()) {
            tagWin.setVisible(false);
        }
    }

    static JWindow getWindowForTest() {
        final JWindow[] box = new JWindow[1];
        try {
            Runnable r = () -> box[0] = ensureWindowOnEdt();
            if (SwingUtilities.isEventDispatchThread()) r.run();
            else SwingUtilities.invokeAndWait(r);
        } catch (Throwable ignored) {}
        return box[0];
    }

    /** Shows glowing click-through ring + frosted action tag at (lx, ly) for ~200ms, hides cleanly, then waits 20ms before mousePress. */
    public static void flashBeforeClick(int logicalX, int logicalY, LockSource source) {
        flashBeforeClick(logicalX, logicalY, source, null);
    }

    public static void flashBeforeClick(int logicalX, int logicalY, LockSource source, String actionTag) {
        if (!enabled) return;
        LockSource src = source != null ? source : LockSource.NATIVE_VISION;
        lastFlashedSource = src;
        lastFlashedPos = new Point(logicalX, logicalY);
        lastFlashedTag = actionTag == null ? "" : actionTag;
        if (GraphicsEnvironment.isHeadless()) return;
        try {
            Runnable showR = () -> showOverlayAtOnEdt(logicalX, logicalY, src, actionTag);
            if (SwingUtilities.isEventDispatchThread()) showR.run();
            else SwingUtilities.invokeAndWait(showR);

            Thread.sleep(200);

            Runnable hideR = () -> {
                if (ringWin != null && ringWin.isVisible()) ringWin.setVisible(false);
                if (tagWin != null && tagWin.isVisible()) tagWin.setVisible(false);
            };
            if (SwingUtilities.isEventDispatchThread()) hideR.run();
            else SwingUtilities.invokeAndWait(hideR);

            Thread.sleep(20);
        } catch (Throwable ignored) {
            hideImmediate();
        }
    }

    /** Non-intrusive Amber (#F59E0B) Dry-Run preview with floating action tag (never posts real clicks). */
    public static void showDryRunPreview(int logicalX, int logicalY, String actionTag) {
        lastFlashedSource = LockSource.DRY_RUN;
        lastFlashedPos = new Point(logicalX, logicalY);
        lastFlashedTag = actionTag == null ? "[DRY-RUN]" : actionTag;
        if (GraphicsEnvironment.isHeadless()) return;
        SwingUtilities.invokeLater(() -> {
            if (dryRunHideTimer != null) dryRunHideTimer.stop();
            showOverlayAtOnEdt(logicalX, logicalY, LockSource.DRY_RUN, lastFlashedTag);
            dryRunHideTimer = new javax.swing.Timer(1250, e -> hideImmediate());
            dryRunHideTimer.setRepeats(false);
            dryRunHideTimer.start();
        });
    }
}
