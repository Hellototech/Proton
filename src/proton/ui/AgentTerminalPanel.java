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
public class AgentTerminalPanel extends JPanel {
    private static final Color BG_CARD  = new Color(0x0C0E16);
    private static final Color BG_HDR   = new Color(0x11131D);
    private static final Color BG_OUT   = new Color(0x090B12);
    private static final Color FG_OUT   = new Color(0xE2E8F0);
    private static final Color FG_ERR   = new Color(0xFCA5A5);

    final boolean docked;
    private volatile File cwd;
    private final DefaultStyledDocument doc = new DefaultStyledDocument();
    private final JTextPane outputPane = new JTextPane(doc);
    private final JScrollPane outputScroll;
    private final JTextField inputField;

    private final ProtonIDE.IdePill stopBtn;
    private final ProtonIDE.IdePill copyBtn;
    private final ProtonIDE.IdePill clearBtn;
    private final ProtonIDE.CloseCircleBtn closeBtn;

    private final JPanel approvalBar;
    private final JLabel approvalCmdLbl = new JLabel();
    private final JPanel ideErrorBar;
    private final JLabel ideErrLbl = new JLabel();

    private final List<String> history = new ArrayList<>();
    private int historyIdx = 0;
    private final TerminalRunner.ProcessSession activeSession = new TerminalRunner.ProcessSession();

    private volatile boolean running = false;
    private volatile int lastExitCode = -1;
    private volatile boolean showingApproval = false;
    private volatile boolean showingIdeErrors = false;
    private volatile java.util.concurrent.CompletableFuture<Boolean> approvalFuture;
    private volatile Runnable onClose;
    private volatile Runnable externalStopHandler;
    private volatile Runnable onSingleAutoFix;
    private volatile Runnable onLoopAutoFix;
    private volatile javax.swing.Timer pulseTimer;
    private volatile javax.swing.Timer copyResetTimer;

    AgentTerminalPanel(boolean docked) {
        this.docked = docked;
        File defDir = Brain.workspaceDir();
        if (defDir == null || !defDir.isDirectory()) {
            defDir = new File(System.getProperty("user.dir", "."));
        }
        this.cwd = defDir;
        setLayout(new BorderLayout());
        setOpaque(false);

        // ---- Header (38px) ----
        JPanel header = new JPanel(new BorderLayout(8, 0)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                g2.setColor(BG_HDR);
                if (docked) {
                    g2.fillRect(0, 0, w, h);
                } else {
                    g2.fill(new RoundRectangle2D.Float(1, 1, w - 2, h + 14, 15, 15));
                }
                g2.setColor(Theme.BORDER);
                g2.drawLine(0, h - 1, w, h - 1);

                int cy = h / 2;
                Color dotCol = running ? Theme.ACCENT
                        : (lastExitCode == 0 ? new Color(0x34D399)
                        : (lastExitCode > 0 ? new Color(0xEF4444) : Theme.TEXT3));
                if (running) {
                    double p = 0.5 + 0.5 * Math.sin(System.currentTimeMillis() / 220.0);
                    g2.setColor(Theme.alpha(dotCol, 0.25 + 0.25 * p));
                    g2.fill(new Ellipse2D.Double(10, cy - 6, 12, 12));
                }
                g2.setColor(dotCol);
                g2.fill(new Ellipse2D.Double(13, cy - 3, 6, 6));

                g2.setFont(Fnt.get(Font.BOLD, 10.5f));
                g2.setColor(Theme.TEXT);
                FontMetrics tfm = g2.getFontMetrics();
                String title = "T E R M I N A L";
                g2.drawString(title, 27, cy + (tfm.getAscent() - tfm.getDescent()) / 2);

                int cwdX = 27 + tfm.stringWidth(title) + 12;
                int maxCwdW = Math.max(60, w - cwdX - (docked ? 220 : 258));
                String cwdTxt = compactPath(cwd, g2, maxCwdW - 18);
                g2.setFont(monoFont(Font.PLAIN, 10.5f));
                FontMetrics cfm = g2.getFontMetrics();
                int pw = Math.min(maxCwdW, cfm.stringWidth(cwdTxt) + 16);
                int ph = 20, py = cy - ph / 2;
                if (pw >= 44) {
                    RoundRectangle2D pill = new RoundRectangle2D.Float(cwdX, py, pw, ph, ph, ph);
                    g2.setColor(Theme.ELEVATED);
                    g2.fill(pill);
                    g2.setColor(Theme.BORDER);
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(pill);
                    g2.setColor(Theme.TEXT2);
                    g2.drawString(cwdTxt, cwdX + 8, py + (ph + cfm.getAscent() - cfm.getDescent()) / 2);
                }
                g2.dispose();
            }
        };
        header.setOpaque(false);
        header.setPreferredSize(new Dimension(100, 38));
        header.setBorder(new EmptyBorder(4, 12, 4, 10));

        JPanel hdrRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 1));
        hdrRight.setOpaque(false);
        stopBtn = new ProtonIDE.IdePill("Stop", ProtonIDE.IdePill.DANGER);
        stopBtn.setVisible(false);
        stopBtn.addActionListener(e -> triggerStop());

        copyBtn = new ProtonIDE.IdePill("Copy", ProtonIDE.IdePill.GLASS);
        copyBtn.addActionListener(e -> copyOutputToClipboard());

        clearBtn = new ProtonIDE.IdePill("Clear", ProtonIDE.IdePill.SUBTLE);
        clearBtn.addActionListener(e -> clearOutput(true));

        closeBtn = new ProtonIDE.CloseCircleBtn();
        closeBtn.setVisible(!docked);
        closeBtn.addActionListener(e -> {
            if (onClose != null) onClose.run();
        });

        hdrRight.add(stopBtn);
        hdrRight.add(copyBtn);
        hdrRight.add(clearBtn);
        if (!docked) {
            hdrRight.add(Box.createHorizontalStrut(2));
            hdrRight.add(closeBtn);
        }
        header.add(hdrRight, BorderLayout.EAST);

        // ---- Inline Safety Approval Bar ----
        approvalBar = new JPanel(new BorderLayout(8, 0)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                g2.setColor(new Color(24, 28, 44));
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.setColor(Theme.alpha(Theme.ACCENT, 0.35));
                g2.drawLine(0, getHeight() - 1, getWidth(), getHeight() - 1);
                g2.dispose();
            }
        };
        approvalBar.setOpaque(false);
        approvalBar.setBorder(new EmptyBorder(6, 12, 6, 10));
        approvalBar.setVisible(false);

        JLabel appTitle = new JLabel("Approve command:");
        appTitle.setForeground(new Color(0xFBBF24));
        appTitle.setFont(Fnt.get(Font.BOLD, 11f));
        approvalCmdLbl.setForeground(FG_OUT);
        approvalCmdLbl.setFont(monoFont(Font.PLAIN, 11.5f));

        JPanel appRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        appRight.setOpaque(false);
        ProtonIDE.IdePill approveRunBtn = new ProtonIDE.IdePill("Run", ProtonIDE.IdePill.PRIMARY);
        ProtonIDE.IdePill approveSkipBtn = new ProtonIDE.IdePill("Skip / Cancel", ProtonIDE.IdePill.GLASS);
        approveRunBtn.addActionListener(e -> resolveApproval(true));
        approveSkipBtn.addActionListener(e -> resolveApproval(false));
        appRight.add(approveRunBtn);
        appRight.add(approveSkipBtn);
        approvalBar.add(appTitle, BorderLayout.WEST);
        approvalBar.add(approvalCmdLbl, BorderLayout.CENTER);
        approvalBar.add(appRight, BorderLayout.EAST);

        // ---- Inline IDE Error Auto-Fix Bar ----
        ideErrorBar = new JPanel(new BorderLayout(8, 0)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                g2.setColor(new Color(34, 15, 22));
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.setColor(Theme.alpha(ProtonIDE.ERR, 0.35));
                g2.drawLine(0, getHeight() - 1, getWidth(), getHeight() - 1);
                g2.dispose();
            }
        };
        ideErrorBar.setOpaque(false);
        ideErrorBar.setBorder(new EmptyBorder(5, 12, 5, 10));
        ideErrorBar.setVisible(false);

        ideErrLbl.setForeground(FG_ERR);
        ideErrLbl.setFont(Fnt.get(Font.BOLD, 11f));
        ideErrLbl.setText("Run failed \u2014 ready to auto-fix");

        JPanel errRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 6, 0));
        errRight.setOpaque(false);
        ProtonIDE.IdePill fixOnceBtn = new ProtonIDE.IdePill("Auto-Fix with PROTON", ProtonIDE.IdePill.PRIMARY);
        ProtonIDE.IdePill fixLoopBtn = new ProtonIDE.IdePill("Auto-Fix & Re-Run", ProtonIDE.IdePill.VIOLET);
        fixOnceBtn.addActionListener(e -> {
            if (onSingleAutoFix != null) onSingleAutoFix.run();
        });
        fixLoopBtn.addActionListener(e -> {
            if (onLoopAutoFix != null) onLoopAutoFix.run();
        });
        errRight.add(fixOnceBtn);
        errRight.add(fixLoopBtn);
        ideErrorBar.add(ideErrLbl, BorderLayout.CENTER);
        ideErrorBar.add(errRight, BorderLayout.EAST);

        JPanel northWrap = new JPanel();
        northWrap.setOpaque(false);
        northWrap.setLayout(new BoxLayout(northWrap, BoxLayout.Y_AXIS));
        northWrap.add(header);
        northWrap.add(approvalBar);
        northWrap.add(ideErrorBar);

        // ---- Streaming Output Pane ----
        outputPane.setEditable(false);
        outputPane.setBackground(BG_OUT);
        outputPane.setForeground(FG_OUT);
        outputPane.setFont(monoFont(Font.PLAIN, 12.5f));
        outputPane.setBorder(new EmptyBorder(8, 12, 8, 12));
        outputPane.setCaretColor(BG_OUT);

        outputScroll = new JScrollPane(outputPane);
        outputScroll.setBorder(BorderFactory.createEmptyBorder());
        outputScroll.getViewport().setBackground(BG_OUT);
        outputScroll.setBackground(BG_OUT);
        outputScroll.getVerticalScrollBar().setUI(new ProtonIDE.DarkScrollBarUI(BG_OUT));
        outputScroll.getHorizontalScrollBar().setUI(new ProtonIDE.DarkScrollBarUI(BG_OUT));
        outputScroll.getVerticalScrollBar().setPreferredSize(new Dimension(7, 7));
        outputScroll.getHorizontalScrollBar().setPreferredSize(new Dimension(7, 7));

        // ---- Interactive Dual-Mode Input Bar (PS > / stdin >) ----
        inputField = new JTextField() {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                g2.setColor(new Color(0x0E121D));
                g2.fill(new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 8f, 8f));
                g2.setColor(isFocusOwner() ? Theme.ACCENT : Theme.BORDER);
                g2.setStroke(new BasicStroke(1f));
                g2.draw(new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 8f, 8f));

                String prompt = running ? "stdin >" : "PS >";
                g2.setFont(monoFont(Font.BOLD, 11f));
                g2.setColor(running ? Theme.CYAN_BRIGHT : Theme.ACCENT);
                FontMetrics pfm = g2.getFontMetrics();
                g2.drawString(prompt, 10, (h + pfm.getAscent() - pfm.getDescent()) / 2);
                g2.dispose();

                super.paintComponent(g);
                if (getText().isEmpty()) {
                    Graphics2D gp = UiKit.aa(g);
                    gp.setFont(monoFont(Font.PLAIN, 11.5f));
                    gp.setColor(Theme.TEXT3);
                    FontMetrics fm = gp.getFontMetrics();
                    String hint = running
                            ? "Process running \u2014 type stdin line & press Enter\u2026"
                            : "Type a shell command (dir, cd .., java -version) & press Enter\u2026";
                    gp.drawString(hint, running ? 68 : 48, (h + fm.getAscent() - fm.getDescent()) / 2);
                    gp.dispose();
                }
            }
        };
        inputField.setOpaque(false);
        inputField.setForeground(FG_OUT);
        inputField.setCaretColor(Theme.ACCENT);
        inputField.setFont(new Font(ProtonIDE.MONO, Font.PLAIN, 12));
        inputField.setBorder(new EmptyBorder(4, 48, 4, 10));
        inputField.setPreferredSize(new Dimension(100, 32));
        inputField.addActionListener(e -> handleInputSubmit());
        inputField.addKeyListener(new KeyAdapter() {
            @Override public void keyPressed(KeyEvent e) {
                if (running) return;
                if (e.getKeyCode() == KeyEvent.VK_UP) {
                    if (!history.isEmpty() && historyIdx > 0) {
                        historyIdx--;
                        inputField.setText(history.get(historyIdx));
                        inputField.setCaretPosition(inputField.getText().length());
                    }
                    e.consume();
                } else if (e.getKeyCode() == KeyEvent.VK_DOWN) {
                    if (historyIdx < history.size() - 1) {
                        historyIdx++;
                        inputField.setText(history.get(historyIdx));
                        inputField.setCaretPosition(inputField.getText().length());
                    } else {
                        historyIdx = history.size();
                        inputField.setText("");
                    }
                    e.consume();
                }
            }
        });

        JPanel inputWrap = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                g2.setColor(BG_OUT);
                if (docked) {
                    g2.fillRect(0, 0, w, h);
                } else {
                    g2.fill(new RoundRectangle2D.Float(1, -14, w - 2, h + 13, 15, 15));
                }
                g2.dispose();
            }
        };
        inputWrap.setOpaque(false);
        inputWrap.setBorder(new EmptyBorder(5, 10, 8, 10));
        inputWrap.add(inputField, BorderLayout.CENTER);

        add(northWrap, BorderLayout.NORTH);
        add(outputScroll, BorderLayout.CENTER);
        add(inputWrap, BorderLayout.SOUTH);

        pulseTimer = new javax.swing.Timer(90, e -> {
            if (running && isShowing()) repaint();
        });
        pulseTimer.setCoalesce(true);
    }

    @Override
    protected void paintComponent(Graphics g) {
        if (docked) {
            g.setColor(BG_OUT);
            g.fillRect(0, 0, getWidth(), getHeight());
            return;
        }
        Graphics2D g2 = UiKit.aa(g);
        int w = getWidth(), h = getHeight();
        g2.setColor(new Color(0, 0, 0, 110));
        g2.fill(new RoundRectangle2D.Float(2, 4, w - 4, h - 4, 16, 16));
        RoundRectangle2D card = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 16, 16);
        g2.setColor(BG_CARD);
        g2.fill(card);
        g2.setColor(Theme.BORDER);
        g2.setStroke(new BasicStroke(1f));
        g2.draw(card);
        g2.dispose();
    }

    private static Font monoFont(int style, float pt) {
        return new Font(ProtonIDE.MONO, style, Math.max(10, Math.round(pt))).deriveFont(pt);
    }

    private static String compactPath(File f, Graphics2D g2, int maxW) {
        String s = f == null ? "." : f.getAbsolutePath();
        g2.setFont(monoFont(Font.PLAIN, 10.5f));
        FontMetrics fm = g2.getFontMetrics();
        if (fm.stringWidth(s) <= maxW) return s;
        String tail = s;
        while (tail.length() > 6 && fm.stringWidth("\u2026" + tail) > maxW) {
            int slash = tail.indexOf(File.separatorChar, 1);
            if (slash > 0 && slash + 1 < tail.length()) tail = tail.substring(slash);
            else tail = tail.substring(1);
        }
        return "\u2026" + tail;
    }

    void setOnClose(Runnable r) { this.onClose = r; }
    void setExternalStopHandler(Runnable r) { this.externalStopHandler = r; }
    void setIdeAutoFixHandlers(Runnable single, Runnable loop) {
        this.onSingleAutoFix = single;
        this.onLoopAutoFix = loop;
    }

    void setWorkingDirectory(File dir) {
        if (dir != null && dir.isDirectory()) {
            this.cwd = dir;
            edt(this::repaint);
        }
    }

    File getWorkingDirectory() { return cwd; }
    boolean isRunning() { return running; }
    int getLastExitCode() { return lastExitCode; }
    boolean isApprovalVisible() { return showingApproval && approvalBar.isVisible(); }
    boolean isIdeErrorBarVisible() { return ideErrorBar.isVisible(); }
    boolean isInputFocused() { return inputField != null && inputField.isFocusOwner(); }
    void focusInput() { edt(() -> inputField.requestFocusInWindow()); }

    String getOutputText() {
        try { return doc.getText(0, doc.getLength()); } catch (Throwable ex) { return ""; }
    }

    void clearOutput(boolean hideErrorBar) {
        edt(() -> {
            try { doc.remove(0, doc.getLength()); } catch (Throwable ignored) {}
            if (hideErrorBar) {
                lastExitCode = -1;
                showingIdeErrors = false;
                ideErrorBar.setVisible(false);
                revalidate();
                repaint();
            }
        });
    }

    void showIdeErrorActions(boolean show, int exitCode) {
        edt(() -> {
            showingIdeErrors = docked && show;
            if (showingIdeErrors) {
                ideErrLbl.setText(exitCode != 0
                        ? ("Exited with code " + exitCode + " \u2014 let PROTON fix & verify?")
                        : "Build/run failed \u2014 let PROTON fix & verify?");
            }
            ideErrorBar.setVisible(showingIdeErrors);
            revalidate();
            repaint();
        });
    }

    private void copyOutputToClipboard() {
        String txt = getOutputText();
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(txt), null);
        } catch (Throwable ignored) {}
        copyBtn.setText("Copied");
        copyBtn.setVariant(ProtonIDE.IdePill.SUCCESS);
        if (copyResetTimer != null) copyResetTimer.stop();
        copyResetTimer = new javax.swing.Timer(1400, e -> {
            copyBtn.setText("Copy");
            copyBtn.setVariant(ProtonIDE.IdePill.GLASS);
        });
        copyResetTimer.setRepeats(false);
        copyResetTimer.start();
    }

    void triggerStop() {
        if (showingApproval) resolveApproval(false);
        activeSession.killTree();
        Runnable ext = externalStopHandler;
        if (ext != null) {
            try { ext.run(); } catch (Throwable ignored) {}
        }
        setRunningState(false);
    }

    private void setRunningState(boolean on) {
        running = on;
        edt(() -> {
            stopBtn.setVisible(on);
            inputField.setBorder(new EmptyBorder(4, on ? 68 : 48, 4, 10));
            inputField.repaint();
            if (on) {
                if (!pulseTimer.isRunning()) pulseTimer.start();
            } else {
                pulseTimer.stop();
            }
            revalidate();
            repaint();
        });
    }

    private void handleInputSubmit() {
        String line = inputField.getText();
        if (running && activeSession.isAlive()) {
            inputField.setText("");
            if (activeSession.sendStdin(line)) {
                appendStdinEcho(line);
            }
            return;
        }
        String cmd = line == null ? "" : line.trim();
        inputField.setText("");
        if (cmd.isEmpty()) return;
        history.add(cmd);
        if (history.size() > 80) history.remove(0);
        historyIdx = history.size();
        runInteractiveCommand(cmd);
    }

    void runInteractiveCommand(String cmd) {
        if (cmd == null || cmd.trim().isEmpty()) return;
        final String clean = cmd.trim();
        if (clean.equalsIgnoreCase("cls") || clean.equalsIgnoreCase("clear")) {
            clearOutput(true);
            return;
        }
        File cdTarget = TerminalRunner.resolveCdTarget(clean, cwd);
        if (cdTarget != null) {
            appendEcho(clean);
            if (cdTarget.isDirectory()) {
                cwd = cdTarget;
                lastExitCode = 0;
                appendStyled(cdTarget.getAbsolutePath() + "\n", FG_OUT, false);
            } else {
                lastExitCode = 1;
                appendStderr("Directory not found: " + cdTarget.getAbsolutePath() + "\n");
            }
            return;
        }
        if (running) {
            appendStderr("A process is already running. Click Stop before starting a new command.\n");
            return;
        }
        Thread th = new Thread(() -> {
            executeAgentShell(clean, false, () -> false);
        }, "proton-term-cmd");
        th.setDaemon(true);
        th.start();
    }

    boolean awaitApproval(String cmd, BooleanSupplier abortCheck) {
        java.util.concurrent.CompletableFuture<Boolean> fut = new java.util.concurrent.CompletableFuture<>();
        approvalFuture = fut;
        showingApproval = true;
        edt(() -> {
            approvalCmdLbl.setText(cmd);
            approvalCmdLbl.setToolTipText(cmd);
            approvalBar.setVisible(true);
            revalidate();
            repaint();
        });
        while (!fut.isDone()) {
            if ((abortCheck != null && abortCheck.getAsBoolean()) || Thread.currentThread().isInterrupted()) {
                fut.complete(Boolean.FALSE);
                break;
            }
            try { Thread.sleep(60); }
            catch (InterruptedException ie) {
                fut.complete(Boolean.FALSE);
                Thread.currentThread().interrupt();
                break;
            }
        }
        showingApproval = false;
        approvalFuture = null;
        edt(() -> {
            approvalBar.setVisible(false);
            revalidate();
            repaint();
        });
        try { return Boolean.TRUE.equals(fut.get()); } catch (Throwable t) { return false; }
    }

    void resolveApproval(boolean approved) {
        java.util.concurrent.CompletableFuture<Boolean> fut = approvalFuture;
        if (fut != null) fut.complete(approved);
    }

    TerminalRunner.ExecResult executeAgentShell(String cmd, boolean requireApprovalForRisky, BooleanSupplier abortCheck) {
        String clean = cmd == null ? "" : cmd.trim();
        if (clean.isEmpty()) return new TerminalRunner.ExecResult("", 0, "", "", "", 0L, false, false);

        File cdTarget = TerminalRunner.resolveCdTarget(clean, cwd);
        if (cdTarget != null) {
            appendEcho(clean);
            if (cdTarget.isDirectory()) {
                cwd = cdTarget;
                lastExitCode = 0;
                appendStyled(cdTarget.getAbsolutePath() + "\n", FG_OUT, false);
                return new TerminalRunner.ExecResult(clean, 0, cdTarget.getAbsolutePath(), "", cdTarget.getAbsolutePath(), 5L, false, false);
            } else {
                String msg = "Directory not found: " + cdTarget.getAbsolutePath();
                lastExitCode = 1;
                appendStderr(msg + "\n");
                return new TerminalRunner.ExecResult(clean, 1, "", msg, msg, 5L, false, false);
            }
        }

        SafetyGate.Verdict sgv = SafetyGate.evaluate("shell", clean, "AgentTerminalPanel");
        if (sgv.isBlocked()) {
            appendInfo("BLOCKED (SafetyGate): " + sgv.reason + "\n", Theme.ERR);
            boolean overrideOk = awaitApproval("OVERRIDE DESTRUCTIVE: " + clean, abortCheck);
            if (!overrideOk) {
                appendInfo("Blocked by SafetyGate: " + clean + "\n", Theme.TEXT3);
                return new TerminalRunner.ExecResult(clean, 1, "", sgv.reason, sgv.reason, 0L, false, true);
            }
        } else if (requireApprovalForRisky && (TerminalRunner.isRiskyCommand(clean) || sgv.needsConfirm())) {
            appendInfo("Approval required: " + clean + "\n", new Color(0xFBBF24));
            boolean ok = awaitApproval(clean, abortCheck);
            if (!ok) {
                appendInfo("Skipped by user: " + clean + "\n", Theme.TEXT3);
                return new TerminalRunner.ExecResult(clean, 1, "", "Command skipped by user", "Command skipped by user", 0L, false, true);
            }
        }

        appendEcho(clean);
        showIdeErrorActions(false, 0);
        setRunningState(true);
        try {
            TerminalRunner.ExecResult res = TerminalRunner.runShellSync(
                    clean, cwd, activeSession, this::appendStdout, this::appendStderr, abortCheck);
            lastExitCode = res.stoppedByUser ? -1 : res.exitCode;
            appendCompletion(res.exitCode, res.durationMs, res.stoppedByUser);
            return res;
        } finally {
            setRunningState(false);
        }
    }

    TerminalRunner.ExecResult executeProcessSync(List<String> argv, String displayCmd, File runDir,
                                               BooleanSupplier abortCheck, Runnable onStart, Runnable onEnd) {
        appendEcho(displayCmd);
        showIdeErrorActions(false, 0);
        setRunningState(true);
        if (onStart != null) edt(onStart);
        try {
            TerminalRunner.ExecResult res = TerminalRunner.runArgvSync(
                    argv, displayCmd, runDir != null ? runDir : cwd, activeSession,
                    this::appendStdout, this::appendStderr, abortCheck);
            lastExitCode = res.stoppedByUser ? -1 : res.exitCode;
            appendCompletion(res.exitCode, res.durationMs, res.stoppedByUser);
            return res;
        } finally {
            setRunningState(false);
            if (onEnd != null) edt(onEnd);
        }
    }

    void appendEcho(String cmd) {
        appendStyled("> " + cmd + "\n", Theme.ACCENT, true);
    }

    void appendStdout(String text) {
        appendStyled(text, FG_OUT, false);
    }

    void appendStderr(String text) {
        appendStyled(text, FG_ERR, false);
    }

    void appendStdinEcho(String line) {
        appendStyled("stdin> " + line + "\n", Theme.CYAN_BRIGHT, false);
    }

    void appendInfo(String text, Color c) {
        appendStyled(text, c, false);
    }

    void appendInfoBold(String text, Color c) {
        appendStyled(text, c, true);
    }

    void appendCompletion(int exitCode, long durationMs, boolean stopped) {
        if (stopped) {
            appendStyled("\n[process stopped by user]\n\n", Theme.TEXT3, false);
            return;
        }
        String sec = String.format(Locale.ENGLISH, "%.2fs", Math.max(0L, durationMs) / 1000.0);
        if (exitCode == 0) {
            appendStyled("\n\u2713 Exited with code 0 (" + sec + ")\n\n", new Color(0x34D399), true);
        } else {
            appendStyled("\n\u2717 Exited with code " + exitCode + " (" + sec + ")\n\n", new Color(0xEF4444), true);
        }
    }

    private void appendStyled(String text, Color fg, boolean bold) {
        if (text == null || text.isEmpty()) return;
        edt(() -> {
            SimpleAttributeSet at = new SimpleAttributeSet();
            StyleConstants.setFontFamily(at, ProtonIDE.MONO);
            StyleConstants.setFontSize(at, 12);
            StyleConstants.setForeground(at, fg == null ? FG_OUT : fg);
            StyleConstants.setBold(at, bold);
            try {
                doc.insertString(doc.getLength(), text, at);
                outputPane.setCaretPosition(doc.getLength());
            } catch (Throwable ignored) {}
        });
    }

    private static void edt(Runnable r) {
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }
}
