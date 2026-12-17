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
public class LiquidGlassSheet extends JPanel {
    private static final int RADIUS = 24;
    private static final int BLUR_RADIUS = 7;

    private final Component backdropSource;
    private final JLabel promptPillLbl = new JLabel("");
    private final JPanel promptPillBox;
    private final ProtonIDE.IdePill copyBtn = new ProtonIDE.IdePill("Copy", ProtonIDE.IdePill.GLASS);
    private final ProtonIDE.IdePill openIdeBtn = new ProtonIDE.IdePill("Open in IDE", ProtonIDE.IdePill.CYAN);
    private final JTextPane bodyPane = new JTextPane();
    private final JScrollPane bodyScroll;
    private final javax.swing.Timer blurTimer;
    private final javax.swing.Timer animTimer;
    private javax.swing.Timer copyResetTimer;

    // 1/4-res separable box blur buffers (reused across frames, zero steady-state GC)
    private BufferedImage downSrc, blurDst;
    private int[] pxA, pxB;
    private int blurW = -1, blurH = -1;

    private String currentPrompt = "";
    private String currentAnswer = "";
    private Runnable onDismiss;
    private java.util.function.Consumer<String> onOpenIde;

    private Brain.GeneratedFileInfo currentGenFile;
    private final JPanel deliverableCard;
    private final JLabel badgeLbl = new JLabel("DOCX");
    private final JLabel fileNameLbl = new JLabel("");
    private final JLabel fileMetaLbl = new JLabel("");
    private final ProtonIDE.IdePill openFileBtn = new ProtonIDE.IdePill("Open File", ProtonIDE.IdePill.CYAN);
    private final ProtonIDE.IdePill showFolderBtn = new ProtonIDE.IdePill("Show in Folder", ProtonIDE.IdePill.GLASS);
    private Color badgeColor = new Color(0x3B82F6);

    private float animProgress = 0f;
    private boolean dismissing = false;
    private long animLastNanos = 0L;

    LiquidGlassSheet(Component backdropSource) {
        this.backdropSource = backdropSource;
        setOpaque(false);
        setLayout(new BorderLayout());
        setVisible(false);
        setBorder(new EmptyBorder(12, 16, 14, 16));

        JPanel header = new JPanel(new BorderLayout(10, 0));
        header.setOpaque(false);
        header.setPreferredSize(new Dimension(100, 38));
        header.setBorder(new EmptyBorder(2, 4, 8, 2));

        JPanel headLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        headLeft.setOpaque(false);
        copyBtn.setCustomIcon(ProtonIDE.CLIP_ICON);
        copyBtn.addActionListener(e -> copyBody());
        openIdeBtn.addActionListener(e -> {
            if (onOpenIde != null && !currentAnswer.isEmpty()) onOpenIde.accept(currentAnswer);
        });
        openIdeBtn.setVisible(false);
        headLeft.add(copyBtn);
        headLeft.add(openIdeBtn);

        promptPillLbl.setFont(Fnt.get(Font.PLAIN, 11.5f));
        promptPillLbl.setForeground(new Color(0xCBD5E1));
        promptPillLbl.setBorder(new EmptyBorder(4, 11, 4, 11));
        promptPillBox = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);
                g2.setColor(new Color(14, 18, 32, 185));
                g2.fill(rr);
                g2.setColor(new Color(255, 255, 255, 36));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
                g2.dispose();
            }
        };
        promptPillBox.setOpaque(false);
        promptPillBox.add(promptPillLbl, BorderLayout.CENTER);

        JComponent closeBtn = new JComponent() {
            private boolean hover = false;
            {
                setName("glass-close-btn");
                setPreferredSize(new Dimension(28, 28));
                setMinimumSize(new Dimension(28, 28));
                setMaximumSize(new Dimension(28, 28));
                setOpaque(false);
                setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                setToolTipText("Close (Esc)");
                addMouseListener(new MouseAdapter() {
                    @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                    @Override public void mouseExited(MouseEvent e)  { hover = false; repaint(); }
                    @Override public void mouseClicked(MouseEvent e) {
                        if (SwingUtilities.isLeftMouseButton(e)) {
                            if (onDismiss != null) onDismiss.run();
                            else dismiss(false);
                        }
                    }
                });
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                Ellipse2D.Float orbBtn = new Ellipse2D.Float(0.5f, 0.5f, w - 1f, h - 1f);
                g2.setColor(hover ? new Color(255, 255, 255, 42) : new Color(255, 255, 255, 20));
                g2.fill(orbBtn);
                g2.setColor(hover ? new Color(255, 255, 255, 110) : new Color(255, 255, 255, 44));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(orbBtn);
                UiKit.paintCloseX(g2, w / 2f, h / 2f, 4.3f,
                        hover ? Color.WHITE : new Color(0xE2E8F0), 1.5f);
                g2.dispose();
            }
        };

        JPanel headRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 3));
        headRight.setOpaque(false);
        headRight.add(promptPillBox);
        headRight.add(closeBtn);

        header.add(headLeft, BorderLayout.WEST);
        header.add(headRight, BorderLayout.EAST);

        bodyPane.setEditable(false);
        bodyPane.setOpaque(false);
        bodyPane.setForeground(new Color(0xD8E0F0));
        bodyPane.setFont(Fnt.get(Font.PLAIN, 14f));
        bodyPane.setBorder(new EmptyBorder(4, 10, 18, 10));
        bodyPane.setCaretColor(new Color(0, 0, 0, 0));

        bodyScroll = new JScrollPane(bodyPane,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER) {
            @Override public void paint(Graphics g) {
                super.paint(g);
                JScrollBar vsb = getVerticalScrollBar();
                if (vsb != null && vsb.isVisible() && vsb.getValue() + vsb.getVisibleAmount() < vsb.getMaximum() - 4) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    int w = getWidth(), h = getHeight();
                    g2.setPaint(new GradientPaint(0, h - 24f, new Color(10, 14, 26, 0),
                            0, h, new Color(10, 14, 26, 155)));
                    g2.fillRect(0, h - 24, w, 24);
                    g2.dispose();
                }
            }
        };
        bodyScroll.setBorder(BorderFactory.createEmptyBorder());
        bodyScroll.setViewportBorder(BorderFactory.createEmptyBorder());
        bodyScroll.setOpaque(false);
        bodyScroll.getViewport().setOpaque(false);
        bodyScroll.getVerticalScrollBar().setUI(new ProtonIDE.DarkScrollBarUI(new Color(0x111524)));
        bodyScroll.getVerticalScrollBar().setUnitIncrement(16);

        badgeLbl.setFont(Fnt.get(Font.BOLD, 10f));
        badgeLbl.setForeground(Color.WHITE);
        badgeLbl.setHorizontalAlignment(SwingConstants.CENTER);
        badgeLbl.setBorder(new EmptyBorder(3, 8, 3, 8));
        JPanel badgeBox = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                g2.setColor(badgeColor);
                g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 8f, 8f));
                g2.dispose();
            }
        };
        badgeBox.setOpaque(false);
        badgeBox.add(badgeLbl, BorderLayout.CENTER);

        fileNameLbl.setFont(Fnt.get(Font.BOLD, 13f));
        fileNameLbl.setForeground(new Color(0xF8FAFC));
        fileMetaLbl.setFont(Fnt.get(Font.PLAIN, 11f));
        fileMetaLbl.setForeground(new Color(0x94A3B8));
        JPanel fileTextStack = new JPanel();
        fileTextStack.setOpaque(false);
        fileTextStack.setLayout(new BoxLayout(fileTextStack, BoxLayout.Y_AXIS));
        fileTextStack.add(fileNameLbl);
        fileTextStack.add(Box.createVerticalStrut(2));
        fileTextStack.add(fileMetaLbl);

        JPanel delivLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 10, 2));
        delivLeft.setOpaque(false);
        delivLeft.add(badgeBox);
        delivLeft.add(fileTextStack);

        openFileBtn.addActionListener(e -> openGeneratedFile());
        showFolderBtn.addActionListener(e -> showGeneratedInFolder());
        JPanel delivBtns = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 4));
        delivBtns.setOpaque(false);
        delivBtns.add(openFileBtn);
        delivBtns.add(showFolderBtn);

        deliverableCard = new JPanel(new BorderLayout(8, 0)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 14f, 14f);
                g2.setColor(new Color(18, 24, 42, 210));
                g2.fill(rr);
                g2.setColor(Theme.alpha(badgeColor, 0.45));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
                g2.dispose();
            }
        };
        deliverableCard.setOpaque(false);
        deliverableCard.setBorder(new EmptyBorder(8, 12, 8, 12));
        deliverableCard.add(delivLeft, BorderLayout.CENTER);
        deliverableCard.add(delivBtns, BorderLayout.EAST);
        deliverableCard.setVisible(false);

        JPanel centerWrap = new JPanel(new BorderLayout(0, 8));
        centerWrap.setOpaque(false);
        centerWrap.add(deliverableCard, BorderLayout.NORTH);
        centerWrap.add(bodyScroll, BorderLayout.CENTER);

        add(header, BorderLayout.NORTH);
        add(centerWrap, BorderLayout.CENTER);

        blurTimer = new javax.swing.Timer(36, e -> {
            if (!isVisible()) { stopTimers(); return; }
            refreshLiveBlur();
            repaint();
        });
        blurTimer.setCoalesce(true);

        animTimer = new javax.swing.Timer(16, e -> stepAnim());
        animTimer.setCoalesce(true);
    }

    public static boolean shouldOpenForReply(String reply) {
        if (reply == null) return false;
        String t = reply.trim();
        if (t.isEmpty()) return false;
        String low = t.toLowerCase(Locale.ROOT);
        if (low.equals("done.") || low.equals("aborted.")
                || low.startsWith("sorry, i didn't quite get that")) return false;
        if (t.length() > 260) return true;
        int lineBreaks = 0;
        for (int i = 0; i < t.length(); i++) {
            if (t.charAt(i) == '\n') {
                lineBreaks++;
                if (lineBreaks > 2) return true;
            }
        }
        if (t.contains("```")) return true;
        for (String rawLine : t.split("\\r?\\n")) {
            String ln = rawLine.trim();
            if (ln.matches("^(?:#{1,6}\\s+|[-*+]\\s+|\\d+[.)]\\s+).*")) return true;
        }
        return false;
    }

    boolean isDismissing() { return dismissing; }

    void stopTimers() {
        if (blurTimer.isRunning()) blurTimer.stop();
        if (animTimer.isRunning()) animTimer.stop();
    }

    void openWith(String prompt, String answer, Runnable onDismiss,
                  java.util.function.Consumer<String> onOpenIde) {
        openWith(prompt, answer, null, onDismiss, onOpenIde);
    }

    void openWith(String prompt, String answer, Brain.GeneratedFileInfo genFile, Runnable onDismiss,
                  java.util.function.Consumer<String> onOpenIde) {
        this.currentPrompt = prompt == null ? "" : prompt.trim();
        this.currentAnswer = answer == null ? "" : answer.trim();
        this.currentGenFile = genFile;
        this.onDismiss = onDismiss;
        this.onOpenIde = onOpenIde;

        if (genFile != null && genFile.file != null) {
            String fmt = genFile.formatBadge == null ? "FILE" : genFile.formatBadge.toUpperCase(Locale.ROOT);
            badgeLbl.setText(fmt);
            if ("DOCX".equals(fmt)) badgeColor = new Color(0x3B82F6);
            else if ("XLSX".equals(fmt)) badgeColor = new Color(0x10B981);
            else if ("PPTX".equals(fmt)) badgeColor = new Color(0xF97316);
            else if ("PDF".equals(fmt)) badgeColor = new Color(0xEF4444);
            else badgeColor = Theme.ACCENT;
            fileNameLbl.setText(genFile.file.getName());
            long bytes = genFile.file.isFile() ? genFile.file.length() : 0L;
            String parentName = genFile.file.getParentFile() != null ? genFile.file.getParentFile().getName() : "";
            fileMetaLbl.setText(Attachment.formatBytes(bytes)
                    + (parentName.isEmpty() ? "" : (" \u00B7 Saved to " + parentName)));
            deliverableCard.setVisible(true);
        } else {
            deliverableCard.setVisible(false);
        }

        String pShort = currentPrompt.replaceAll("\\s+", " ");
        if (pShort.length() > 42) pShort = pShort.substring(0, 39) + "\u2026";
        promptPillLbl.setText(pShort.isEmpty() ? "Answer" : pShort);
        promptPillBox.setVisible(!pShort.isEmpty());

        copyBtn.setText("Copy");
        copyBtn.setCustomIcon(ProtonIDE.CLIP_ICON);
        copyBtn.setVariant(ProtonIDE.IdePill.GLASS);
        openIdeBtn.setVisible(onOpenIde != null && ClipboardResultCard.looksLikeCodeResult(currentAnswer));

        renderFormattedMarkdown(bodyPane.getStyledDocument(), currentAnswer);
        bodyPane.setCaretPosition(0);
        SwingUtilities.invokeLater(() -> bodyScroll.getVerticalScrollBar().setValue(0));

        dismissing = false;
        if (!isVisible()) animProgress = 0f;
        animLastNanos = System.nanoTime();
        setVisible(true);
        refreshLiveBlur();
        if (!animTimer.isRunning()) animTimer.start();
        if (!blurTimer.isRunning()) blurTimer.start();
        repaint();
    }

    void dismiss(boolean immediate) {
        if (!isVisible()) return;
        if (immediate) {
            stopTimers();
            animProgress = 0f;
            dismissing = false;
            setVisible(false);
            return;
        }
        dismissing = true;
        animLastNanos = System.nanoTime();
        if (!animTimer.isRunning()) animTimer.start();
    }

    private void openGeneratedFile() {
        Brain.GeneratedFileInfo gf = currentGenFile;
        if (gf == null || gf.file == null || !gf.file.exists()) return;
        try {
            if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(gf.file);
                return;
            }
        } catch (Throwable ignored) {}
        try {
            if (Brain.isWin()) new ProcessBuilder("explorer.exe", gf.file.getAbsolutePath()).start();
            else if (Brain.isMac()) new ProcessBuilder("open", gf.file.getAbsolutePath()).start();
            else new ProcessBuilder("xdg-open", gf.file.getAbsolutePath()).start();
        } catch (Throwable ignored) {}
    }

    private void showGeneratedInFolder() {
        Brain.GeneratedFileInfo gf = currentGenFile;
        if (gf == null || gf.file == null) return;
        try {
            if (Brain.isWin() && gf.file.exists()) {
                new ProcessBuilder("explorer.exe", "/select," + gf.file.getAbsolutePath()).start();
                return;
            }
            File dir = gf.file.getParentFile();
            if (dir != null && dir.isDirectory() && Desktop.isDesktopSupported()
                    && Desktop.getDesktop().isSupported(Desktop.Action.OPEN)) {
                Desktop.getDesktop().open(dir);
            }
        } catch (Throwable ignored) {}
    }

    private void copyBody() {
        if (currentAnswer.isEmpty()) return;
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(currentAnswer), null);
            copyBtn.setText("Copied \u2713");
            copyBtn.setCustomIcon(ProtonIDE.CHECK_ICON);
            copyBtn.setVariant(ProtonIDE.IdePill.SUCCESS);
            if (copyResetTimer != null) copyResetTimer.stop();
            copyResetTimer = new javax.swing.Timer(1800, e -> {
                copyBtn.setText("Copy");
                copyBtn.setCustomIcon(ProtonIDE.CLIP_ICON);
                copyBtn.setVariant(ProtonIDE.IdePill.GLASS);
            });
            copyResetTimer.setRepeats(false);
            copyResetTimer.start();
        } catch (Throwable ignored) {}
    }

    private void stepAnim() {
        long now = System.nanoTime();
        double dt = animLastNanos == 0L ? 0.016 : Math.min(0.05, Math.max(0.001, (now - animLastNanos) / 1e9));
        animLastNanos = now;
        float speed = dismissing ? 4.5f : 3.85f; // ~260ms smooth entrance
        animProgress += (dismissing ? -1f : 1f) * (float) (dt * speed);
        if (!dismissing && animProgress >= 1f) {
            animProgress = 1f;
            animTimer.stop();
        } else if (dismissing && animProgress <= 0f) {
            animProgress = 0f;
            dismissing = false;
            stopTimers();
            setVisible(false);
        }
        repaint();
    }

    private static float easeOutCubic(float u) {
        float c = Math.max(0f, Math.min(1f, u));
        float inv = 1f - c;
        return 1f - inv * inv * inv;
    }

    void refreshLiveBlur() {
        int w = getWidth(), h = getHeight();
        if (w < 16 || h < 16 || backdropSource == null || !backdropSource.isShowing()) return;
        int bw = Math.max(8, w / 4);
        int bh = Math.max(8, h / 4);
        if (downSrc == null || blurW != bw || blurH != bh) {
            downSrc = new BufferedImage(bw, bh, BufferedImage.TYPE_INT_ARGB);
            blurDst = new BufferedImage(bw, bh, BufferedImage.TYPE_INT_ARGB);
            pxA = new int[bw * bh];
            pxB = new int[bw * bh];
            blurW = bw;
            blurH = bh;
        }
        try {
            Point rel = SwingUtilities.convertPoint(this, 0, 0, backdropSource);
            Graphics2D bg = downSrc.createGraphics();
            bg.setColor(new Color(0x04060C));
            bg.fillRect(0, 0, bw, bh);
            bg.scale(0.25, 0.25);
            bg.translate(-rel.x, -rel.y);
            backdropSource.paint(bg);
            bg.dispose();

            downSrc.getRGB(0, 0, bw, bh, pxA, 0, bw);
            boxBlurH(pxA, pxB, bw, bh, BLUR_RADIUS);
            boxBlurV(pxB, pxA, bw, bh, BLUR_RADIUS);
            blurDst.setRGB(0, 0, bw, bh, pxA, 0, bw);
        } catch (Throwable ignored) {}
    }

    private static void boxBlurH(int[] src, int[] dst, int w, int h, int rad) {
        int win = rad * 2 + 1;
        for (int y = 0; y < h; y++) {
            int row = y * w;
            int sr = 0, sg = 0, sb = 0;
            for (int k = -rad; k <= rad; k++) {
                int c = src[row + Math.max(0, Math.min(w - 1, k))];
                sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
            }
            for (int x = 0; x < w; x++) {
                dst[row + x] = 0xFF000000 | ((sr / win) << 16) | ((sg / win) << 8) | (sb / win);
                int outX = Math.max(0, x - rad);
                int inX  = Math.min(w - 1, x + rad + 1);
                int cOut = src[row + outX], cIn = src[row + inX];
                sr += ((cIn >> 16) & 255) - ((cOut >> 16) & 255);
                sg += ((cIn >> 8)  & 255) - ((cOut >> 8)  & 255);
                sb += (cIn & 255) - (cOut & 255);
            }
        }
    }

    private static void boxBlurV(int[] src, int[] dst, int w, int h, int rad) {
        int win = rad * 2 + 1;
        for (int x = 0; x < w; x++) {
            int sr = 0, sg = 0, sb = 0;
            for (int k = -rad; k <= rad; k++) {
                int c = src[Math.max(0, Math.min(h - 1, k)) * w + x];
                sr += (c >> 16) & 255; sg += (c >> 8) & 255; sb += c & 255;
            }
            for (int y = 0; y < h; y++) {
                dst[y * w + x] = 0xFF000000 | ((sr / win) << 16) | ((sg / win) << 8) | (sb / win);
                int outY = Math.max(0, y - rad);
                int inY  = Math.min(h - 1, y + rad + 1);
                int cOut = src[outY * w + x], cIn = src[inY * w + x];
                sr += ((cIn >> 16) & 255) - ((cOut >> 16) & 255);
                sg += ((cIn >> 8)  & 255) - ((cOut >> 8)  & 255);
                sb += (cIn & 255) - (cOut & 255);
            }
        }
    }

    private static void renderFormattedMarkdown(StyledDocument doc, String text) {
        try {
            doc.remove(0, doc.getLength());
            SimpleAttributeSet base = new SimpleAttributeSet();
            StyleConstants.setFontFamily(base, Fnt.FAM);
            StyleConstants.setFontSize(base, 14);
            StyleConstants.setForeground(base, new Color(0xD8E0F0));

            SimpleAttributeSet bold = new SimpleAttributeSet(base);
            StyleConstants.setBold(bold, true);
            StyleConstants.setForeground(bold, new Color(0xF8FAFC));

            SimpleAttributeSet heading = new SimpleAttributeSet(bold);
            StyleConstants.setFontSize(heading, 16);

            SimpleAttributeSet para = new SimpleAttributeSet();
            StyleConstants.setLineSpacing(para, 0.20f);
            StyleConstants.setSpaceBelow(para, 6f);

            String[] lines = (text == null ? "" : text).replace("\r\n", "\n").split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                String raw = lines[i];
                String trim = raw.trim();
                int pStart = doc.getLength();
                if (trim.isEmpty()) {
                    doc.insertString(doc.getLength(), "\n", base);
                    continue;
                }
                boolean isHead = trim.startsWith("#");
                if (isHead) {
                    String hTxt = trim.replaceFirst("^#+\\s*", "").replace("**", "");
                    doc.insertString(doc.getLength(), hTxt + (i + 1 < lines.length ? "\n" : ""), heading);
                } else {
                    String work = trim;
                    if (work.matches("^[-*]\\s+.*")) {
                        work = "\u2022  " + work.substring(2).trim();
                    }
                    int pos = 0;
                    while (pos < work.length()) {
                        int st = work.indexOf("**", pos);
                        if (st < 0) {
                            doc.insertString(doc.getLength(), work.substring(pos), base);
                            break;
                        }
                        if (st > pos) doc.insertString(doc.getLength(), work.substring(pos, st), base);
                        int en = work.indexOf("**", st + 2);
                        if (en < 0) {
                            doc.insertString(doc.getLength(), work.substring(st), base);
                            break;
                        }
                        doc.insertString(doc.getLength(), work.substring(st + 2, en), bold);
                        pos = en + 2;
                    }
                    if (i + 1 < lines.length) doc.insertString(doc.getLength(), "\n", base);
                }
                doc.setParagraphAttributes(pStart, Math.max(1, doc.getLength() - pStart), para, false);
            }
        } catch (Throwable ignored) {}
    }

    @Override public void paint(Graphics g) {
        float ease = easeOutCubic(animProgress);
        if (ease <= 0.01f) return;
        int w = getWidth(), h = getHeight();
        if (w < 8 || h < 8) return;
        int slideY = Math.round((1f - ease) * 22f);

        Graphics2D g2 = UiKit.aa(g);
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, ease));
        g2.translate(0, slideY);

        RoundRectangle2D sheetShape = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, RADIUS, RADIUS);
        Shape prevClip = g2.getClip();
        g2.clip(sheetShape);

        // Live 2-pass blurred backdrop orb & horizon glow
        if (blurDst != null) {
            g2.drawImage(blurDst, 0, 0, w, h, null);
        } else {
            g2.setColor(new Color(10, 14, 26, 215));
            g2.fillRect(0, 0, w, h);
        }

        // Translucent dark liquid-glass tint rgba(10, 14, 26, 0.56)
        g2.setColor(new Color(10, 14, 26, 143));
        g2.fillRect(0, 0, w, h);

        // Diagonal top-third glass sheen highlight (fills whole sheet smoothly to zero alpha, zero seam)
        Color sheenTint = Theme.mix(Color.WHITE, Theme.ACTIVE_TINT, 0.25f);
        g2.setPaint(new GradientPaint(0, 0, Theme.alpha(sheenTint, 0.12),
                w * 0.42f, h * 0.38f, new Color(255, 255, 255, 0)));
        g2.fillRect(0, 0, w, h);

        g2.setClip(prevClip);

        // Children (header pills, close button, scrollable body)
        super.paintChildren(g2);

        // Crisp 1.2px specular liquid-glass border
        Color rimBot = Theme.alpha(Theme.mix(Theme.ACCENT, new Color(0x78B4FF), 0.45f), 0.22);
        g2.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 76), w, h, rimBot));
        g2.setStroke(new BasicStroke(1.2f));
        g2.draw(sheetShape);
        g2.dispose();
    }
}
