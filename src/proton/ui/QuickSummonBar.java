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
public final class QuickSummonBar extends JDialog {
    static final int BAR_W       = 608;
    static final int CTX_H       = 28;
    static final int ATTACH_H    = 32;
    static final int CMD_H       = 50;
    static final int BASE_H      = CTX_H + CMD_H;
    static final int MAX_REPLY_H = 200;
    static final int ARC         = 18;

    private static final java.util.regex.Pattern SCREEN_INTENT_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(?:this screen|this error|what'?s on my screen|whats on my screen|look at (?:this|my screen)|see my screen|analyze (?:this|my) screen|on my screen|what am i looking at)\\b");

    private final ProtonFrame owner;
    private final Brain brain;
    private final JPanel root;
    private final ContextStrip ctxStrip;
    private final JPanel attachStrip;
    private final CommandRow cmdRow;
    private final JTextField inputField;
    private final JScrollPane replyScroll;
    private final JTextArea replyArea;
    private final List<Attachment> attachedDocs = new ArrayList<>();

    private volatile GlobalHotkeyHook.WindowContext activeCtx = new GlobalHotkeyHook.WindowContext("", "", 0L);
    private volatile boolean includeScreen = false;
    private volatile boolean thinking = false;
    private volatile boolean capturingScreen = false;
    private volatile boolean listeningMic = false;
    private volatile long openedAtMs = 0L;
    private volatile int summonGen = 0;
    private MicCapture micRec;
    private KeyEventDispatcher escDispatcher;

    public QuickSummonBar(ProtonFrame owner, Brain brain) {
        super((Frame) null, false);
        this.owner = owner;
        this.brain = brain;
        setUndecorated(true);
        setAlwaysOnTop(true);
        setFocusableWindowState(true);
        setBackground(new Color(0x0B0F1A));

        root = new JPanel(new BorderLayout()) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D bg = new RoundRectangle2D.Float(0f, 0f, w, h, ARC, ARC);
                g2.setColor(new Color(0x0B0F1A));
                g2.fill(bg);

                // Subtle top Theme accent glow
                GradientPaint glow = new GradientPaint(
                        0f, 0f, Theme.alpha(Theme.ACCENT, 0.14),
                        0f, 44f, new Color(0, 0, 0, 0));
                g2.setPaint(glow);
                g2.fill(bg);

                // Crisp specular border
                RoundRectangle2D rim = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, ARC, ARC);
                g2.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 48),
                        w, h, Theme.alpha(Theme.ACCENT, 0.28)));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rim);
                g2.dispose();
            }
        };
        root.setOpaque(false);

        ctxStrip = new ContextStrip();
        attachStrip = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        attachStrip.setOpaque(false);
        attachStrip.setVisible(false);
        attachStrip.setBorder(new EmptyBorder(2, 12, 0, 12));
        cmdRow = new CommandRow();

        inputField = new JTextField() {
            @Override protected void paintComponent(Graphics g) {
                super.paintComponent(g);
                if (getText().isEmpty()) {
                    Graphics2D g2 = UiKit.aa(g);
                    g2.setFont(getFont());
                    g2.setColor(Theme.TEXT3);
                    FontMetrics fm = g2.getFontMetrics();
                    String ph = listeningMic ? "Listening\u2026"
                            : (thinking ? "Thinking\u2026" : "Ask PROTON, attach docs/folders, or run a routine...");
                    g2.drawString(ph, 2, (getHeight() + fm.getAscent() - fm.getDescent()) / 2);
                    g2.dispose();
                }
            }
        };
        inputField.setOpaque(false);
        inputField.setBorder(new EmptyBorder(4, 2, 4, 6));
        inputField.setFont(Fnt.get(Font.PLAIN, 15f));
        inputField.setForeground(new Color(0xF8FAFC));
        inputField.setCaretColor(Theme.ACCENT);
        inputField.addActionListener(e -> submitCurrentInput(false));

        cmdRow.setInput(inputField);

        replyArea = new JTextArea();
        replyArea.setEditable(false);
        replyArea.setLineWrap(true);
        replyArea.setWrapStyleWord(true);
        replyArea.setOpaque(false);
        replyArea.setFont(Fnt.get(Font.PLAIN, 13f));
        replyArea.setForeground(Theme.CAPTION_TEXT);
        replyArea.setBorder(new EmptyBorder(8, 16, 12, 16));

        replyScroll = new JScrollPane(replyArea,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        replyScroll.setOpaque(false);
        replyScroll.getViewport().setOpaque(false);
        replyScroll.setBorder(BorderFactory.createMatteBorder(1, 0, 0, 0, new Color(0x1E2538)));
        replyScroll.getVerticalScrollBar().setUI(new ProtonIDE.DarkScrollBarUI(new Color(0x0B0F1A)));
        replyScroll.getVerticalScrollBar().setUnitIncrement(14);
        replyScroll.setVisible(false);

        JPanel midStack = new JPanel(new BorderLayout());
        midStack.setOpaque(false);
        midStack.add(attachStrip, BorderLayout.NORTH);
        midStack.add(cmdRow, BorderLayout.CENTER);

        JPanel topStack = new JPanel(new BorderLayout());
        topStack.setOpaque(false);
        topStack.add(ctxStrip, BorderLayout.NORTH);
        topStack.add(midStack, BorderLayout.CENTER);

        root.add(topStack, BorderLayout.NORTH);
        root.add(replyScroll, BorderLayout.CENTER);
        setContentPane(root);
        setSize(BAR_W, BASE_H);
        installDropTargets();

        addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent e) { updateBarShape(); }
        });
        addWindowFocusListener(new WindowFocusListener() {
            @Override public void windowGainedFocus(WindowEvent e) {}
            @Override public void windowLostFocus(WindowEvent e) {
                if (!capturingScreen && !listeningMic
                        && (System.currentTimeMillis() - openedAtMs >= 350L)) {
                    SwingUtilities.invokeLater(() -> {
                        if (!capturingScreen && !listeningMic
                                && (System.currentTimeMillis() - openedAtMs >= 350L)
                                && isVisible()) {
                            dismiss();
                        }
                    });
                }
            }
        });
    }

    private void updateBarShape() {
        try {
            int w = getWidth(), h = getHeight();
            if (w > 0 && h > 0) setShape(new RoundRectangle2D.Double(0, 0, w, h, ARC, ARC));
        } catch (Throwable ignored) {}
    }

    void summon(GlobalHotkeyHook.WindowContext captured) {
        if (captured != null && !captured.isEmpty()) {
            activeCtx = captured;
        } else {
            GlobalHotkeyHook.WindowContext fresh = GlobalHotkeyHook.getActiveWindowContext();
            activeCtx = fresh != null ? fresh : new GlobalHotkeyHook.WindowContext("", "", 0L);
        }
        Runnable ui = () -> {
            if (isVisible()) {
                dismiss();
                return;
            }
            openedAtMs = System.currentTimeMillis();
            includeScreen = false;
            thinking = false;
            listeningMic = false;
            capturingScreen = false;
            replyArea.setText("");
            replyScroll.setVisible(false);
            clearAttachments();
            inputField.setText("");
            inputField.setCaretColor(Theme.ACCENT);
            positionTop22Percent();
            setSize(BAR_W, BASE_H);
            updateBarShape();
            installEscDispatcher();
            setVisible(true);
            toFront();
            requestFocus();
            inputField.requestFocusInWindow();
            ctxStrip.repaint();
            cmdRow.repaint();
            root.repaint();
        };
        if (SwingUtilities.isEventDispatchThread()) ui.run();
        else SwingUtilities.invokeLater(ui);
    }

    void positionTop22Percent() {
        try {
            GraphicsConfiguration gc = null;
            PointerInfo pi = MouseInfo.getPointerInfo();
            if (pi != null && pi.getDevice() != null) gc = pi.getDevice().getDefaultConfiguration();
            if (gc == null) {
                gc = GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .getDefaultScreenDevice().getDefaultConfiguration();
            }
            Rectangle sb = gc.getBounds();
            Insets in = Toolkit.getDefaultToolkit().getScreenInsets(gc);
            int availW = sb.width - in.left - in.right;
            int availH = sb.height - in.top - in.bottom;
            int x = sb.x + in.left + Math.max(8, (availW - BAR_W) / 2);
            int y = sb.y + in.top + Math.max(18, Math.round(availH * 0.22f));
            setLocation(x, y);
        } catch (Throwable ignored) {}
    }

    private void installEscDispatcher() {
        removeEscDispatcher();
        escDispatcher = ev -> {
            if (isVisible() && ev.getID() == KeyEvent.KEY_PRESSED && ev.getKeyCode() == KeyEvent.VK_ESCAPE) {
                SwingUtilities.invokeLater(this::dismiss);
                return true;
            }
            return false;
        };
        try { KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(escDispatcher); }
        catch (Throwable ignored) {}
    }

    private void removeEscDispatcher() {
        if (escDispatcher != null) {
            try { KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(escDispatcher); }
            catch (Throwable ignored) {}
            escDispatcher = null;
        }
    }

    void dismiss() {
        summonGen++;
        stopMicIfRunning();
        removeEscDispatcher();
        clearAttachments();
        thinking = false;
        capturingScreen = false;
        listeningMic = false;
        setVisible(false);
    }

    private int currentBaseH() {
        return BASE_H + (attachedDocs.isEmpty() ? 0 : ATTACH_H);
    }

    private void installDropTargets() {
        DropTargetAdapter dta = new DropTargetAdapter() {
            @Override public void dragEnter(DropTargetDragEvent dtde) {
                if (dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    dtde.acceptDrag(DnDConstants.ACTION_COPY);
                } else {
                    dtde.rejectDrag();
                }
            }
            @Override public void dragOver(DropTargetDragEvent dtde) {
                if (dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) dtde.acceptDrag(DnDConstants.ACTION_COPY);
            }
            @Override public void drop(DropTargetDropEvent dtde) {
                if (!dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    dtde.rejectDrop();
                    return;
                }
                dtde.acceptDrop(DnDConstants.ACTION_COPY);
                boolean ok = false;
                try {
                    @SuppressWarnings("unchecked")
                    List<File> files = (List<File>) dtde.getTransferable()
                            .getTransferData(DataFlavor.javaFileListFlavor);
                    ok = attachFiles(files);
                } catch (Throwable ignored) {}
                dtde.dropComplete(ok);
            }
        };
        Component[] targets = {this, root, ctxStrip, attachStrip, cmdRow, inputField, replyScroll};
        for (Component c : targets) {
            if (c != null) new DropTarget(c, DnDConstants.ACTION_COPY, dta, true);
        }
    }

    boolean attachFiles(Collection<File> files) {
        if (files == null || files.isEmpty()) return false;
        boolean added = false;
        for (File f : files) {
            Attachment att = Attachment.fromFile(f);
            if (att == null) continue;
            boolean dup = false;
            if (att.file != null) {
                for (Attachment ex : attachedDocs) {
                    if (ex.file != null && ex.file.getAbsolutePath().equalsIgnoreCase(att.file.getAbsolutePath())) {
                        dup = true; break;
                    }
                }
            }
            if (!dup) {
                if (attachedDocs.size() >= 6) attachedDocs.remove(0);
                attachedDocs.add(att);
                added = true;
            }
        }
        if (added) {
            rebuildAttachStrip();
            inputField.requestFocusInWindow();
        }
        return added;
    }

    private void pickAttachFiles() {
        capturingScreen = true;
        Rectangle btnR = ctxStrip != null ? new Rectangle(ctxStrip.attachBtnR) : new Rectangle(24, 24, 64, 18);
        NativeFilePicker.showAttachMenu(
                QuickSummonBar.this,
                ctxStrip != null ? ctxStrip : QuickSummonBar.this,
                btnR.x,
                btnR.y + btnR.height + 4,
                false,
                () -> capturingScreen = true,
                () -> {
                    openedAtMs = System.currentTimeMillis();
                    capturingScreen = false;
                    if (isVisible()) {
                        toFront();
                        inputField.requestFocusInWindow();
                    }
                },
                picked -> {
                    if (picked != null && picked.exists()) {
                        attachFiles(Collections.singletonList(picked));
                    }
                },
                () -> {
                    openedAtMs = System.currentTimeMillis();
                    capturingScreen = false;
                    if (isVisible()) {
                        toFront();
                        inputField.requestFocusInWindow();
                    }
                });
    }

    private void clearAttachments() {
        if (attachedDocs.isEmpty()) return;
        attachedDocs.clear();
        rebuildAttachStrip();
    }

    private void rebuildAttachStrip() {
        attachStrip.removeAll();
        boolean has = !attachedDocs.isEmpty();
        attachStrip.setVisible(has);
        for (final Attachment att : attachedDocs) {
            JPanel pill = new JPanel(new FlowLayout(FlowLayout.LEFT, 5, 2)) {
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = UiKit.aa(g);
                    int w = getWidth(), h = getHeight();
                    RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);
                    g2.setColor(new Color(20, 26, 44, 232));
                    g2.fill(rr);
                    g2.setColor(Theme.alpha(att.dotColor(), 0.55));
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(rr);
                    g2.dispose();
                }
            };
            pill.setOpaque(false);
            pill.setBorder(new EmptyBorder(1, 7, 1, 5));
            JComponent dotComp = new JComponent() {
                { setPreferredSize(new Dimension(8, 16)); setOpaque(false); }
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = UiKit.aa(g);
                    g2.setColor(att.dotColor());
                    g2.fill(new Ellipse2D.Float(1f, 5f, 6f, 6f));
                    g2.dispose();
                }
            };
            JLabel lbl = new JLabel(att.pillLabel());
            lbl.setForeground(new Color(0xE2E8F0));
            lbl.setFont(Fnt.get(Font.BOLD, 10.5f));
            JLabel rm = new JLabel("\u00D7") {
                {
                    setForeground(new Color(0x94A3B8));
                    setFont(Fnt.get(Font.BOLD, 12f));
                    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                    addMouseListener(new MouseAdapter() {
                        @Override public void mouseClicked(MouseEvent e) {
                            attachedDocs.remove(att);
                            rebuildAttachStrip();
                            inputField.requestFocusInWindow();
                        }
                    });
                }
            };
            pill.add(dotComp);
            pill.add(lbl);
            pill.add(rm);
            attachStrip.add(pill);
        }
        attachStrip.revalidate();
        attachStrip.repaint();
        int curH = replyScroll.isVisible() ? Math.max(currentBaseH() + 56, getHeight()) : currentBaseH();
        setSize(BAR_W, curH);
        updateBarShape();
        ctxStrip.repaint();
        root.revalidate();
        root.repaint();
    }

    public void disposeBar() {
        dismiss();
        try { dispose(); } catch (Throwable ignored) {}
    }

    private void openFullProton() {
        dismiss();
        if (owner != null) owner.showFromTray();
    }

    void submitCurrentInput(boolean viaMic) {
        String text = inputField.getText() == null ? "" : inputField.getText().trim();
        if (text.isEmpty() && attachedDocs.isEmpty()) return;
        if (thinking) return;
        if (text.isEmpty()) text = "Summarize and explain the attached content.";
        executeQuery(text, includeScreen, viaMic);
    }

    static boolean wantsScreenCapture(String text, boolean toggleOn) {
        if (toggleOn) return true;
        return text != null && SCREEN_INTENT_RX.matcher(text).find();
    }

    private Attachment captureScreenCleanly() {
        capturingScreen = true;
        try {
            SwingUtilities.invokeAndWait(() -> setVisible(false));
            Thread.sleep(65);
            GraphicsDevice dev = null;
            try {
                PointerInfo pi = MouseInfo.getPointerInfo();
                if (pi != null) dev = pi.getDevice();
            } catch (Throwable ignored) {}
            if (dev == null) dev = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice();
            Rectangle bounds = dev.getDefaultConfiguration().getBounds();
            Robot robot = new Robot(dev);
            BufferedImage shot = robot.createScreenCapture(bounds);
            return Attachment.forImage("quick-summon-screen.png", shot);
        } catch (Throwable ex) {
            return null;
        } finally {
            try {
                SwingUtilities.invokeAndWait(() -> {
                    openedAtMs = System.currentTimeMillis();
                    setVisible(true);
                    toFront();
                    inputField.requestFocusInWindow();
                });
            } catch (Throwable ignored) {}
            capturingScreen = false;
        }
    }

    private void executeQuery(final String query, final boolean toggleScreen, final boolean viaMic) {
        final int gen = ++summonGen;
        final GlobalHotkeyHook.WindowContext ctxSnap = activeCtx;
        final List<Attachment> docSnap = attachedDocs.isEmpty()
                ? Collections.emptyList() : new ArrayList<>(attachedDocs);
        clearAttachments();
        thinking = true;
        SwingUtilities.invokeLater(() -> {
            replyArea.setText("Thinking\u2026");
            replyScroll.setVisible(true);
            setSize(BAR_W, currentBaseH() + 56);
            updateBarShape();
            cmdRow.repaint();
        });

        new Thread(() -> {
            try {
                List<Attachment> atts = new ArrayList<>(docSnap);
                if (wantsScreenCapture(query, toggleScreen)) {
                    Attachment sc = captureScreenCleanly();
                    if (sc != null) atts.add(sc);
                }
                if (gen != summonGen) return;

                String reply = brain.process(query, atts, ctxSnap);
                if (reply == null || reply.trim().isEmpty()) reply = "Done.";
                final String r = reply.trim();
                if (gen != summonGen) return;

                final Brain.GeneratedFileInfo genFileSnap = brain.lastGeneratedFile;
                boolean handoff = owner != null && (owner.isTerminalVisible()
                        || owner.isDiagnosticsVisible()
                        || (brain.codeIde != null && brain.codeIde.isVisible())
                        || genFileSnap != null
                        || (!brain.lastReplyWasActionOrLocal && LiquidGlassSheet.shouldOpenForReply(r)));

                SwingUtilities.invokeLater(() -> {
                    if (gen != summonGen) return;
                    thinking = false;
                    cmdRow.repaint();
                    if (handoff) {
                        dismiss();
                        owner.showFromTray();
                        if (!owner.isTerminalVisible()
                                && !owner.isDiagnosticsVisible()
                                && (genFileSnap != null || LiquidGlassSheet.shouldOpenForReply(r))) {
                            owner.showLiquidGlassSheet(query, r, genFileSnap);
                        }
                        if (viaMic) {
                            String say = (genFileSnap != null || LiquidGlassSheet.shouldOpenForReply(r))
                                    ? Brain.spokenSummaryForSheet(r) : r;
                            new Thread(() -> { try { brain.speak(say); } catch (Throwable ignored) {} }, "qs-tts").start();
                        }
                    } else {
                        showInlineReply(r);
                        if (viaMic) {
                            new Thread(() -> { try { brain.speak(r); } catch (Throwable ignored) {} }, "qs-tts").start();
                        }
                    }
                });
            } catch (Throwable ex) {
                SwingUtilities.invokeLater(() -> {
                    if (gen != summonGen) return;
                    thinking = false;
                    cmdRow.repaint();
                    showInlineReply("Sorry, something went wrong: " + Brain.shortStr(String.valueOf(ex.getMessage())));
                });
            }
        }, "proton-quick-summon").start();
    }

    private void showInlineReply(String text) {
        replyArea.setText(text == null ? "" : text.trim());
        replyArea.setCaretPosition(0);
        replyScroll.setVisible(true);
        replyArea.setSize(new Dimension(BAR_W - 36, 1000));
        int prefH = Math.max(54, Math.min(MAX_REPLY_H, replyArea.getPreferredSize().height + 10));
        setSize(BAR_W, currentBaseH() + prefH);
        updateBarShape();
        revalidate();
        repaint();
    }

    private void toggleMicInput() {
        if (listeningMic) {
            stopMicIfRunning();
            return;
        }
        listeningMic = true;
        inputField.setText("");
        cmdRow.repaint();
        micRec = new MicCapture(new S(), new MicListener() {
            @Override public void onSpeechEnd(MicCapture src) {
                byte[] wav = src.stopAndGetAudio();
                listeningMic = false;
                SwingUtilities.invokeLater(() -> cmdRow.repaint());
                if (wav == null || wav.length < 400) return;
                new Thread(() -> {
                    try {
                        String tx = brain.transcribe(wav);
                        if (tx != null && !tx.trim().isEmpty()) {
                            SwingUtilities.invokeLater(() -> {
                                inputField.setText(tx.trim());
                                submitCurrentInput(true);
                            });
                        }
                    } catch (Throwable ex) {
                        SwingUtilities.invokeLater(() -> showInlineReply("Could not transcribe speech."));
                    }
                }, "qs-stt").start();
            }
            @Override public void onNoSpeech(MicCapture src) {
                listeningMic = false;
                SwingUtilities.invokeLater(() -> cmdRow.repaint());
            }
            @Override public void onFail(MicCapture src) {
                listeningMic = false;
                SwingUtilities.invokeLater(() -> {
                    cmdRow.repaint();
                    showInlineReply("Microphone is unavailable.");
                });
            }
        });
        micRec.start();
    }

    private void stopMicIfRunning() {
        listeningMic = false;
        MicCapture m = micRec;
        micRec = null;
        if (m != null) { try { m.stopCapture(); } catch (Throwable ignored) {} }
    }

    // Test hooks for deterministic verification
    void setActiveContextForTest(GlobalHotkeyHook.WindowContext ctx) {
        activeCtx = ctx != null ? ctx : new GlobalHotkeyHook.WindowContext("", "", 0L);
        ctxStrip.repaint();
    }
    void setIncludeScreenForTest(boolean on) { includeScreen = on; ctxStrip.repaint(); }
    boolean isIncludeScreenForTest() { return includeScreen; }
    String getContextLabelForTest() { return activeCtx.displayLabel(); }
    String getInlineReplyTextForTest() { return replyArea.getText(); }
    boolean isReplyStripVisibleForTest() { return replyScroll.isVisible(); }
    void submitTextForTest(String text) {
        inputField.setText(text == null ? "" : text);
        submitCurrentInput(false);
    }

    private final class ContextStrip extends JPanel {
        private final Rectangle attachBtnR = new Rectangle();
        private final Rectangle screenPillR = new Rectangle();
        private final Rectangle openBtnR = new Rectangle();
        private boolean hoverAttach = false, hoverScreen = false, hoverOpen = false;

        ContextStrip() {
            setOpaque(false);
            setPreferredSize(new Dimension(BAR_W, CTX_H));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseMotionListener(new MouseMotionAdapter() {
                @Override public void mouseMoved(MouseEvent e) {
                    boolean ha = attachBtnR.contains(e.getPoint());
                    boolean hs = screenPillR.contains(e.getPoint());
                    boolean ho = openBtnR.contains(e.getPoint());
                    if (ha != hoverAttach || hs != hoverScreen || ho != hoverOpen) {
                        hoverAttach = ha; hoverScreen = hs; hoverOpen = ho; repaint();
                    }
                }
            });
            addMouseListener(new MouseAdapter() {
                @Override public void mouseExited(MouseEvent e) {
                    hoverAttach = false; hoverScreen = false; hoverOpen = false; repaint();
                }
                @Override public void mouseClicked(MouseEvent e) {
                    if (!SwingUtilities.isLeftMouseButton(e)) return;
                    if (attachBtnR.contains(e.getPoint())) {
                        pickAttachFiles();
                    } else if (screenPillR.contains(e.getPoint())) {
                        includeScreen = !includeScreen;
                        repaint();
                        inputField.requestFocusInWindow();
                    } else if (openBtnR.contains(e.getPoint())) {
                        openFullProton();
                    }
                }
            });
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = UiKit.aa(g);
            int w = getWidth(), h = getHeight();
            g2.setColor(new Color(0x161D2E));
            g2.drawLine(14, h - 1, w - 14, h - 1);

            // Right micro-buttons
            int ow = 92, oh = 18, ox = w - 14 - ow, oy = (h - oh) / 2;
            openBtnR.setBounds(ox, oy, ow, oh);
            RoundRectangle2D orr = new RoundRectangle2D.Float(ox + 0.5f, oy + 0.5f, ow - 1f, oh - 1f, oh, oh);
            g2.setColor(hoverOpen ? new Color(0x1D253A) : new Color(0x121828));
            g2.fill(orr);
            g2.setColor(hoverOpen ? Theme.BORDER_HOVER : Theme.BORDER);
            g2.setStroke(new BasicStroke(1f));
            g2.draw(orr);
            g2.setFont(Fnt.get(Font.BOLD, 9.8f));
            g2.setColor(hoverOpen ? Theme.TEXT : Theme.TEXT2);
            FontMetrics ofm = g2.getFontMetrics();
            String oLbl = "Open PROTON";
            int oTxtW = ofm.stringWidth(oLbl);
            int oStartX = ox + (ow - (oTxtW + 10)) / 2;
            g2.drawString(oLbl, oStartX, oy + (oh + ofm.getAscent() - ofm.getDescent()) / 2);
            // Vector north-east arrow (no missing Unicode glyph boxes)
            float ax = oStartX + oTxtW + 4f, ay = oy + oh / 2f + 2.5f;
            g2.setStroke(new BasicStroke(1.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.draw(new Line2D.Float(ax, ay, ax + 5f, ay - 5f));
            g2.draw(new Line2D.Float(ax + 1.5f, ay - 5f, ax + 5f, ay - 5f));
            g2.draw(new Line2D.Float(ax + 5f, ay - 5f, ax + 5f, ay - 1.5f));

            int sw = 104, sh = 18, sx = ox - 6 - sw, sy = oy;
            screenPillR.setBounds(sx, sy, sw, sh);
            RoundRectangle2D srr = new RoundRectangle2D.Float(sx + 0.5f, sy + 0.5f, sw - 1f, sh - 1f, sh, sh);
            g2.setColor(includeScreen ? Theme.alpha(Theme.ACCENT, 0.22) : (hoverScreen ? new Color(0x1D253A) : new Color(0x121828)));
            g2.fill(srr);
            g2.setColor(includeScreen ? Theme.alpha(Theme.ACCENT, 0.70) : (hoverScreen ? Theme.BORDER_HOVER : Theme.BORDER));
            g2.draw(srr);
            // Tiny eye vector icon
            float ex = sx + 12f, ey = sy + sh / 2f;
            g2.setColor(includeScreen ? Theme.ACCENT : Theme.TEXT3);
            g2.setStroke(new BasicStroke(1.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            Path2D.Float eye = new Path2D.Float();
            eye.moveTo(ex - 4.5f, ey);
            eye.quadTo(ex, ey - 3.6f, ex + 4.5f, ey);
            eye.quadTo(ex, ey + 3.6f, ex - 4.5f, ey);
            g2.draw(eye);
            g2.fill(new Ellipse2D.Float(ex - 1.3f, ey - 1.3f, 2.6f, 2.6f));
            g2.setFont(Fnt.get(Font.BOLD, 9.8f));
            g2.setColor(includeScreen ? Theme.ACTIVE_TINT : (hoverScreen ? Theme.TEXT : Theme.TEXT3));
            g2.drawString("Include Screen", sx + 21, sy + (sh + ofm.getAscent() - ofm.getDescent()) / 2);

            int aw = 64, ah = 18, axBtn = sx - 6 - aw, ayBtn = oy;
            attachBtnR.setBounds(axBtn, ayBtn, aw, ah);
            RoundRectangle2D arr = new RoundRectangle2D.Float(axBtn + 0.5f, ayBtn + 0.5f, aw - 1f, ah - 1f, ah, ah);
            boolean hasAtt = !attachedDocs.isEmpty();
            g2.setColor(hasAtt ? Theme.alpha(Theme.ACCENT, 0.22) : (hoverAttach ? new Color(0x1D253A) : new Color(0x121828)));
            g2.fill(arr);
            g2.setColor(hasAtt ? Theme.alpha(Theme.ACCENT, 0.70) : (hoverAttach ? Theme.BORDER_HOVER : Theme.BORDER));
            g2.draw(arr);
            Icons.clip(g2, axBtn + 12.0, ayBtn + ah / 2.0, 10.0, hasAtt ? Theme.ACCENT : Theme.TEXT3, 1.2f);
            g2.setFont(Fnt.get(Font.BOLD, 9.8f));
            g2.setColor(hasAtt ? Theme.ACTIVE_TINT : (hoverAttach ? Theme.TEXT : Theme.TEXT3));
            g2.drawString("Attach", axBtn + 20, ayBtn + (ah + ofm.getAscent() - ofm.getDescent()) / 2);

            // Left Theme dot + truncated foreground app label
            int dx = 16, dy = h / 2;
            g2.setColor(Theme.ACCENT);
            g2.fill(new Ellipse2D.Float(dx, dy - 3, 6, 6));
            String ctxTxt = activeCtx.displayLabel();
            int tx = dx + 12;
            int maxW = Math.max(40, axBtn - tx - 10);
            g2.setFont(Fnt.get(Font.PLAIN, 10.8f));
            g2.setColor(Theme.TEXT2);
            FontMetrics tfm = g2.getFontMetrics();
            if (tfm.stringWidth(ctxTxt) > maxW) {
                while (ctxTxt.length() > 1 && tfm.stringWidth(ctxTxt + "\u2026") > maxW) {
                    ctxTxt = ctxTxt.substring(0, ctxTxt.length() - 1).trim();
                }
                ctxTxt += "\u2026";
            }
            g2.drawString(ctxTxt, tx, (h + tfm.getAscent() - tfm.getDescent()) / 2);
            g2.dispose();
        }
    }

    private final class CommandRow extends JPanel {
        private final Rectangle micR = new Rectangle();
        private boolean hoverMic = false;

        CommandRow() {
            setOpaque(false);
            setLayout(new BorderLayout());
            setPreferredSize(new Dimension(BAR_W, CMD_H));
            setBorder(new EmptyBorder(6, 16, 6, 48));
            addMouseMotionListener(new MouseMotionAdapter() {
                @Override public void mouseMoved(MouseEvent e) {
                    boolean hm = micR.contains(e.getPoint());
                    if (hm != hoverMic) { hoverMic = hm; repaint(); }
                    setCursor(Cursor.getPredefinedCursor(hm ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
                }
            });
            addMouseListener(new MouseAdapter() {
                @Override public void mouseExited(MouseEvent e) { hoverMic = false; repaint(); }
                @Override public void mouseClicked(MouseEvent e) {
                    if (SwingUtilities.isLeftMouseButton(e) && micR.contains(e.getPoint())) {
                        toggleMicInput();
                    }
                }
            });
        }

        void setInput(JTextField f) { add(f, BorderLayout.CENTER); }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = UiKit.aa(g);
            int w = getWidth(), h = getHeight();
            int mw = 30, mh = 30, mx = w - 14 - mw, my = (h - mh) / 2;
            micR.setBounds(mx, my, mw, mh);
            RoundRectangle2D mbg = new RoundRectangle2D.Float(mx, my, mw, mh, 10f, 10f);
            g2.setColor(listeningMic ? Theme.alpha(Theme.ACCENT, 0.24) : (hoverMic ? new Color(0x182034) : new Color(0x121828)));
            g2.fill(mbg);
            g2.setColor(listeningMic ? Theme.ACCENT : Theme.BORDER);
            g2.setStroke(new BasicStroke(1f));
            g2.draw(mbg);

            // Vector microphone capsule + stand
            float cx = mx + mw / 2f, cy = my + mh / 2f - 1f;
            g2.setColor(listeningMic ? Theme.ACTIVE_TINT : (hoverMic ? Theme.TEXT : Theme.TEXT2));
            g2.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.draw(new RoundRectangle2D.Float(cx - 2.6f, cy - 5.2f, 5.2f, 8.2f, 5f, 5f));
            g2.draw(new Arc2D.Float(cx - 4.8f, cy - 1.5f, 9.6f, 7.6f, 180, 180, Arc2D.OPEN));
            g2.draw(new Line2D.Float(cx, cy + 6.1f, cx, cy + 8.3f));
            g2.dispose();
        }
    }
}
