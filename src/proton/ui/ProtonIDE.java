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
public class ProtonIDE extends JFrame implements Brain.IdeHandle {

    private static final Color WIN_BG   = new Color(0x08090F);
    private static final Color HDR_BG   = new Color(0x11131D);
    private static final Color ED_BG    = new Color(0x0A0C14);
    private static final Color GUT_BG   = new Color(0x08090F);
    private static final Color CON_HDR  = new Color(0x11131D);
    private static final Color CON_BG   = new Color(0x08090F);
    private static final Color STAT_BG  = new Color(0x0D101B);
    private static final Color DIV_BG   = new Color(0x252A3D);

    private static final Color LINE     = new Color(0x252A3D);
    private static final Color TEXT     = new Color(0xF8FAFC);
    private static final Color MUTED    = new Color(0x64748B);
    private static final Color ADD_FG   = new Color(0x86EFAC);
    private static final Color DEL_FG   = new Color(0xFCA5A5);
    private static final Color ADD_BG   = new Color(34, 197, 94, 42);
    private static final Color DEL_BG   = new Color(239, 68, 68, 42);
    public static final Color OK  = new Color(0x34D399);
    public static final Color ERR = new Color(0xEF4444);

    private static final Color WARN = new Color(0xFBBF24);

    private static final Set<String> COMPILED_EXTS = new HashSet<>(Arrays.asList(
            "java", "c", "cpp", "cc", "cs", "go", "rs", "kt"));

    static final String MONO;
    static {
        String pick = Font.MONOSPACED;
        try {
            List<String> avail = Arrays.asList(
                    GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames());
            for (String c : new String[]{"JetBrains Mono", "Cascadia Mono", "Consolas",
                    "Cascadia Code", "Fira Code", "Courier New"}) {
                if (avail.contains(c)) { pick = c; break; }
            }
        } catch (Throwable ignored) {}
        MONO = pick;
    }

    /** Per-tab document, undo history, dirty state, and diff metadata. */
    static final class IdeTab {
        String filename;
        String language;
        File diskFile;
        final javax.swing.text.DefaultStyledDocument doc;
        final javax.swing.undo.UndoManager undo = new javax.swing.undo.UndoManager();
        boolean dirty = false;
        int caretPos = 0;
        boolean diffMode = false;
        boolean compiledOk = false;
        String cleanCode = "";
        String lastErrorOutput = "";
        final Set<Integer> addRows = new HashSet<>();
        final Set<Integer> delRows = new HashSet<>();
        final List<Character> rowKinds = new ArrayList<>();

        IdeTab(String filename, String language, File diskFile) {
            this.filename = (filename == null || filename.isEmpty()) ? "untitled.txt" : filename;
            this.language = (language == null || language.isEmpty()) ? "text" : language;
            this.diskFile = diskFile;
            this.doc = new javax.swing.text.DefaultStyledDocument();
            this.undo.setLimit(250);
        }
    }

    private final List<IdeTab> tabs = new ArrayList<>();
    private IdeTab activeTab;
    private int untitledSeq = 1;
    private int editorFontSize = 13;

    private final CodePane code = new CodePane();
    private final LineNumberGutter gutter = new LineNumberGutter();
    private final JScrollPane scroll;
    private final JLayeredPane editorLayered;
    private final FindBar findBar = new FindBar();
    private final TabBar tabBar = new TabBar();
    final AgentTerminalPanel terminal = new AgentTerminalPanel(true);

    private final LangPill langPill = new LangPill("TEXT");
    private final StatusPill statusPill = new StatusPill("READY", new Color(0x94A3B8));
    private final JLabel footerMetaLbl = new JLabel("1 line \u00B7 TEXT \u00B7 13px \u00B7 UTF-8");

    private final IdePill openBtn;
    private final IdePill saveBtn;
    private final IdePill copyBtn;
    private final IdePill saveAsBtn;
    private final IdePill compileBtn;
    private final IdePill runBtn;
    private final IdePill debugBtn;
    private final IdePill autoFixToggleBtn;
    private final IdePill acceptDiffBtn;
    private final CloseCircleBtn closeBtn;
    private final JPanel toolsRight;

    private final JSplitPane split;
    private volatile boolean splitDividerInit = false;
    private javax.swing.Timer reveal;
    private javax.swing.Timer highlightTimer;
    private javax.swing.Timer copyTimer;
    private javax.swing.Timer saveTimer;
    private String[] revealLines;
    private int revealAt;

    private volatile boolean updatingDoc = false;
    private volatile boolean diffMode = false;
    private volatile String fullCode = "";
    private volatile String activeFileName = "untitled.txt";
    private volatile String activeLang = "text";
    private volatile File activeFile;
    private volatile String lastErrorOutput = "";
    private volatile String lastRunCmdDisplay = "";
    private volatile int lastRunExitCode = 0;
    private volatile boolean compiledOk = false;
    private volatile long lastCompiledStamp = 0L;
    private volatile Brain debugBrain;
    private volatile java.util.function.Consumer<Boolean> thinkingHook;
    private volatile boolean autoFixOnError = false;
    private volatile boolean autoFixRunning = false;
    private volatile boolean runStopRequested = false;

    public ProtonIDE() {
        super(AppState.APP_NAME + " IDE");
        setUndecorated(true);
        setDefaultCloseOperation(JFrame.HIDE_ON_CLOSE);
        try { setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) { setBackground(WIN_BG); }
        Rectangle sb = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        int defW = Math.max(1180, (int) Math.round(sb.width * 0.82));
        int defH = Math.max(760, (int) Math.round(sb.height * 0.82));
        if (sb.width > 0) defW = Math.min(defW, Math.max(680, sb.width - 16));
        if (sb.height > 0) defH = Math.min(defH, Math.max(460, sb.height - 16));
        setSize(defW, defH);
        setMinimumSize(new Dimension(680, 460));
        position();
        try { setIconImages(BrandLogo.getWindowIcons()); } catch (Throwable ignored) {}
        setFocusableWindowState(true);
        setAutoRequestFocus(true);

        JPanel root = new JPanel(new BorderLayout()) {
            @Override public void paint(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                boolean isMax = (ProtonIDE.this.getExtendedState() & Frame.MAXIMIZED_BOTH) != 0;
                if (isMax) {
                    super.paint(g2);
                } else {
                    RoundRectangle2D clipShape = new RoundRectangle2D.Float(1f, 1f, w - 2f, h - 2f, 17, 17);
                    Shape oldClip = g2.getClip();
                    g2.setClip(clipShape);
                    super.paint(g2);
                    g2.setClip(oldClip);
                    g2.setColor(Theme.BORDER);
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 18, 18));
                }
                g2.dispose();
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                int w = getWidth(), h = getHeight();
                g2.setColor(WIN_BG);
                g2.fillRect(0, 0, w, h);
                g2.dispose();
            }
        };
        root.setOpaque(false);

        // ---- Top 48px Draggable Obsidian Header Bar + 34px Tab Strip ----
        JPanel head = new JPanel(new BorderLayout(8, 0)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setColor(HDR_BG);
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.setPaint(new GradientPaint(0, 0, new Color(255, 255, 255, 10),
                        0, getHeight(), new Color(255, 255, 255, 0)));
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.setColor(LINE);
                g2.drawLine(0, getHeight() - 1, getWidth(), getHeight() - 1);
                g2.dispose();
            }
        };
        head.setOpaque(false);
        head.setPreferredSize(new Dimension(100, 48));
        head.setBorder(new EmptyBorder(9, 12, 9, 10));

        JPanel left = new JPanel(new FlowLayout(FlowLayout.LEFT, 7, 0));
        left.setOpaque(false);
        JComponent logoIcon = new JComponent() {
            { setPreferredSize(new Dimension(22, 28)); setMinimumSize(new Dimension(22, 28)); }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                BrandLogo.drawSharp(g2, 1, (getHeight() - 20) / 2, 20);
                g2.dispose();
            }
        };
        left.add(logoIcon);
        left.add(langPill);
        left.add(statusPill);

        toolsRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
        toolsRight.setOpaque(false);

        openBtn = new IdePill("Open", IdePill.GLASS);
        saveBtn = new IdePill("Save", IdePill.GLASS);
        copyBtn = new IdePill("Copy", IdePill.GLASS);
        copyBtn.setCustomIcon(CLIP_ICON);
        saveAsBtn = new IdePill("Save As", IdePill.GLASS);
        compileBtn = new IdePill("Compile", IdePill.CYAN);
        runBtn = new IdePill("Run", IdePill.PRIMARY);
        debugBtn = new IdePill("Debug", IdePill.VIOLET);
        autoFixToggleBtn = new IdePill("Auto-Fix: Off", IdePill.SUBTLE);
        autoFixToggleBtn.setToolTipText("Automatically run PROTON Auto-Fix & Re-Run when compile/run fails");
        acceptDiffBtn = new IdePill("Accept Diff", IdePill.CYAN);
        acceptDiffBtn.setVisible(false);
        closeBtn = new CloseCircleBtn();

        openBtn.addActionListener(e -> openFileAction());
        saveBtn.addActionListener(e -> saveAction());
        copyBtn.addActionListener(e -> copyAction());
        saveAsBtn.addActionListener(e -> saveAsAction());
        compileBtn.addActionListener(e -> compileAction());
        runBtn.addActionListener(e -> runOrStopAction());
        debugBtn.addActionListener(e -> debugAction());
        autoFixToggleBtn.addActionListener(e -> toggleAutoFixOnError());
        acceptDiffBtn.addActionListener(e -> acceptDiffAction());
        closeBtn.addActionListener(e -> closeIde());

        JComponent divider = new JComponent() {
            { setPreferredSize(new Dimension(5, 28)); }
            @Override protected void paintComponent(Graphics g) {
                g.setColor(new Color(255, 255, 255, 26));
                int cy = getHeight() / 2;
                g.drawLine(2, cy - 8, 2, cy + 8);
            }
        };

        toolsRight.add(openBtn);
        toolsRight.add(saveBtn);
        toolsRight.add(saveAsBtn);
        toolsRight.add(copyBtn);
        toolsRight.add(divider);
        toolsRight.add(compileBtn);
        toolsRight.add(runBtn);
        toolsRight.add(debugBtn);
        toolsRight.add(autoFixToggleBtn);
        toolsRight.add(acceptDiffBtn);
        toolsRight.add(Box.createHorizontalStrut(2));
        toolsRight.add(closeBtn);

        head.add(left, BorderLayout.WEST);
        head.add(toolsRight, BorderLayout.EAST);

        // Smooth header drag anywhere on the header bar / left filename strip
        MouseAdapter dragger = new MouseAdapter() {
            private final Point drag = new Point();
            @Override public void mousePressed(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e)) {
                    Point sp = SwingUtilities.convertPoint(e.getComponent(), e.getPoint(), root);
                    drag.setLocation(sp);
                }
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e)) {
                    Point scr = e.getLocationOnScreen();
                    setLocation(scr.x - drag.x, scr.y - drag.y);
                }
            }
        };
        head.addMouseListener(dragger);
        head.addMouseMotionListener(dragger);
        left.addMouseListener(dragger);
        left.addMouseMotionListener(dragger);
        langPill.addMouseListener(dragger);
        langPill.addMouseMotionListener(dragger);
        logoIcon.addMouseListener(dragger);
        logoIcon.addMouseMotionListener(dragger);

        JPanel northStack = new JPanel(new BorderLayout());
        northStack.setOpaque(false);
        northStack.add(head, BorderLayout.NORTH);
        northStack.add(tabBar, BorderLayout.SOUTH);

        // ---- Code Editor Area + Syntax Highlighting + Dark Scrollbars + Find Bar ----
        code.setEditable(true);
        code.setOpaque(false);
        code.setBackground(ED_BG);
        code.setForeground(TEXT);
        code.setFont(new Font(MONO, Font.PLAIN, editorFontSize));
        code.setBorder(new EmptyBorder(12, 12, 12, 12));
        code.setCaretColor(Theme.ACCENT);
        code.setSelectionColor(new Color(0x283A63));
        code.setSelectedTextColor(TEXT);

        code.addCaretListener(e -> code.repaint());
        code.addKeyListener(new KeyAdapter() {
            @Override public void keyPressed(KeyEvent e) {
                if (diffMode && e.getKeyChar() != KeyEvent.CHAR_UNDEFINED
                        && !e.isControlDown() && !e.isAltDown()) {
                    writeCode(fullCode, false);
                }
            }
        });
        highlightTimer = new javax.swing.Timer(90, e -> rehighlightAsync());
        highlightTimer.setRepeats(false);

        scroll = new JScrollPane(code);
        styleDarkScrollPane(scroll, ED_BG, GUT_BG);
        scroll.setRowHeaderView(gutter);
        scroll.setHorizontalScrollBarPolicy(ScrollPaneConstants.HORIZONTAL_SCROLLBAR_AS_NEEDED);
        scroll.setVerticalScrollBarPolicy(ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED);

        code.addMouseWheelListener(e -> {
            if ((e.getModifiersEx() & InputEvent.CTRL_DOWN_MASK) != 0) {
                e.consume();
                zoomFont(e.getWheelRotation() < 0 ? 1 : -1);
                return;
            }
            if (e.isShiftDown()) {
                JScrollBar hsb = scroll.getHorizontalScrollBar();
                if (hsb != null && hsb.isVisible()) {
                    int dir = e.getWheelRotation() >= 0 ? 1 : -1;
                    int inc = Math.max(18, hsb.getUnitIncrement(dir));
                    int delta = (e.getScrollType() == MouseWheelEvent.WHEEL_BLOCK_SCROLL)
                            ? e.getWheelRotation() * Math.max(inc * 3, hsb.getBlockIncrement(dir))
                            : e.getUnitsToScroll() * inc;
                    if (delta == 0 && e.getPreciseWheelRotation() != 0.0) {
                        delta = (int) Math.round(e.getPreciseWheelRotation() * inc * 3.0);
                    }
                    int maxVal = Math.max(hsb.getMinimum(), hsb.getMaximum() - hsb.getVisibleAmount());
                    hsb.setValue(Math.max(hsb.getMinimum(), Math.min(maxVal, hsb.getValue() + delta)));
                    e.consume();
                }
                return;
            }
            JScrollBar vsb = scroll.getVerticalScrollBar();
            if (vsb != null) {
                int dir = e.getWheelRotation() >= 0 ? 1 : -1;
                int inc = Math.max(18, vsb.getUnitIncrement(dir));
                int delta = (e.getScrollType() == MouseWheelEvent.WHEEL_BLOCK_SCROLL)
                        ? e.getWheelRotation() * Math.max(inc * 3, vsb.getBlockIncrement(dir))
                        : e.getUnitsToScroll() * inc;
                if (delta == 0 && e.getPreciseWheelRotation() != 0.0) {
                    delta = (int) Math.round(e.getPreciseWheelRotation() * inc * 3.0);
                }
                int maxVal = Math.max(vsb.getMinimum(), vsb.getMaximum() - vsb.getVisibleAmount());
                vsb.setValue(Math.max(vsb.getMinimum(), Math.min(maxVal, vsb.getValue() + delta)));
                e.consume();
            }
        });

        findBar.setVisible(false);
        editorLayered = new JLayeredPane() {
            @Override public void doLayout() {
                int w = getWidth(), h = getHeight();
                scroll.setBounds(0, 0, w, h);
                int fw = Math.min(326, Math.max(220, w - 28));
                int fx = Math.max(10, w - fw - 18);
                findBar.setBounds(fx, 10, fw, 36);
            }
        };
        editorLayered.setOpaque(true);
        editorLayered.setBackground(ED_BG);
        editorLayered.add(scroll, JLayeredPane.DEFAULT_LAYER);
        editorLayered.add(findBar, JLayeredPane.PALETTE_LAYER);

        // ---- Docked Agentic Terminal Console (~196px) ----
        terminal.setPreferredSize(new Dimension(100, 196));
        terminal.setMinimumSize(new Dimension(100, 118));
        terminal.setExternalStopHandler(() -> {
            runStopRequested = true;
            autoFixRunning = false;
            edt(() -> {
                runBtn.setText("Run");
                runBtn.setVariant(IdePill.PRIMARY);
            });
        });
        terminal.setIdeAutoFixHandlers(() -> triggerAutoFix(false), () -> triggerAutoFix(true));

        // ---- Resizable Split Between Editor and Docked AgentTerminalPanel ----
        split = new JSplitPane(JSplitPane.VERTICAL_SPLIT, editorLayered, terminal);
        split.setBorder(BorderFactory.createEmptyBorder());
        split.setOpaque(false);
        split.setResizeWeight(0.66);
        split.setDividerSize(4);
        split.setContinuousLayout(true);
        split.setUI(new javax.swing.plaf.basic.BasicSplitPaneUI() {
            @Override public javax.swing.plaf.basic.BasicSplitPaneDivider createDefaultDivider() {
                return new javax.swing.plaf.basic.BasicSplitPaneDivider(this) {
                    private boolean hover = false;
                    {
                        setBorder(BorderFactory.createEmptyBorder());
                        addMouseListener(new MouseAdapter() {
                            @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                            @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
                        });
                    }
                    @Override public void paint(Graphics g) {
                        Graphics2D g2 = (Graphics2D) g.create();
                        int w = getWidth(), h = getHeight();
                        if (hover) {
                            g2.setPaint(new GradientPaint(0, 0, Theme.ACCENT, w, 0, Theme.ACCENT_INDIGO));
                        } else {
                            g2.setColor(DIV_BG);
                        }
                        g2.fillRect(0, 0, w, h);
                        g2.setColor(new Color(255, 255, 255, hover ? 90 : 28));
                        int cx = w / 2, cy = h / 2;
                        g2.fillRect(cx - 16, cy, 32, 1);
                        g2.dispose();
                    }
                };
            }
        });

        // ---- Compact 24px Bottom Status Footer ----
        JPanel statusFooter = new JPanel(new BorderLayout(8, 0)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setColor(STAT_BG);
                g2.fillRect(0, 0, getWidth(), getHeight());
                g2.setColor(LINE);
                g2.drawLine(0, 0, getWidth(), 0);
                g2.dispose();
            }
        };
        statusFooter.setOpaque(false);
        statusFooter.setPreferredSize(new Dimension(100, 24));
        statusFooter.setBorder(new EmptyBorder(0, 12, 0, 6));

        footerMetaLbl.setForeground(MUTED);
        footerMetaLbl.setFont(Fnt.get(Font.PLAIN, 10.5f));

        JPanel footerRight = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 2));
        footerRight.setOpaque(false);
        JLabel brandVerLbl = new JLabel("PROTON IDE \u00B7 " + AppState.APP_VERSION);
        brandVerLbl.setForeground(new Color(0x475569));
        brandVerLbl.setFont(Fnt.get(Font.PLAIN, 10.5f));

        JComponent resizeGrip = new JComponent() {
            {
                setPreferredSize(new Dimension(16, 16));
                setCursor(Cursor.getPredefinedCursor(Cursor.SE_RESIZE_CURSOR));
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setColor(new Color(148, 163, 184, 85));
                int w = getWidth(), h = getHeight();
                g2.drawLine(w - 4, h - 10, w - 10, h - 4);
                g2.drawLine(w - 4, h - 6, w - 6, h - 4);
                g2.dispose();
            }
        };
        MouseAdapter resizer = new MouseAdapter() {
            private Point startScr;
            private Dimension startSz;
            @Override public void mousePressed(MouseEvent e) {
                startScr = e.getLocationOnScreen();
                startSz = ProtonIDE.this.getSize();
            }
            @Override public void mouseDragged(MouseEvent e) {
                if (startScr == null || startSz == null) return;
                Point cur = e.getLocationOnScreen();
                Dimension min = getMinimumSize();
                int nw = Math.max(min.width, startSz.width + (cur.x - startScr.x));
                int nh = Math.max(min.height, startSz.height + (cur.y - startScr.y));
                setSize(nw, nh);
                revalidate();
            }
        };
        resizeGrip.addMouseListener(resizer);
        resizeGrip.addMouseMotionListener(resizer);

        footerRight.add(brandVerLbl);
        footerRight.add(resizeGrip);

        statusFooter.add(footerMetaLbl, BorderLayout.WEST);
        statusFooter.add(footerRight, BorderLayout.EAST);

        root.add(northStack, BorderLayout.NORTH);
        root.add(split, BorderLayout.CENTER);
        root.add(statusFooter, BorderLayout.SOUTH);
        setContentPane(root);
        SwingUtilities.invokeLater(() -> {
            if (split.getHeight() > 0) {
                split.setDividerLocation(0.72);
                splitDividerInit = true;
            }
        });

        initShortcuts(root);
        addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent e) { updateIdeShape(); }
        });
        addWindowStateListener(e -> updateIdeShape());
        updateIdeShape();
        IdeTab initial = createTab("Main.java", "java", null);
        tabs.add(initial);
        switchToTab(initial);
        tabBar.rebuild();
    }

    void updateIdeShape() {
        try {
            boolean isMax = (getExtendedState() & Frame.MAXIMIZED_BOTH) != 0;
            int w = getWidth(), h = getHeight();
            if (isMax || w <= 0 || h <= 0) {
                setShape(null);
            } else {
                setShape(new RoundRectangle2D.Double(0, 0, w, h, 18, 18));
            }
        } catch (Throwable ignored) {}
    }

    void refreshThemeColors() {
        try {
            code.setCaretColor(Theme.ACCENT);
            terminal.repaint();
            tabBar.repaint();
            langPill.repaint();
            statusPill.repaint();
            repaint();
        } catch (Throwable ignored) {}
    }

    boolean isAutoFixOnError() { return autoFixOnError; }

    void setAutoFixOnError(boolean on) {
        autoFixOnError = on;
        edt(() -> {
            autoFixToggleBtn.setText(on ? "Auto-Fix: On" : "Auto-Fix: Off");
            autoFixToggleBtn.setVariant(on ? IdePill.CYAN : IdePill.SUBTLE);
            autoFixToggleBtn.repaint();
        });
    }

    void toggleAutoFixOnError() {
        setAutoFixOnError(!autoFixOnError);
    }

    private void syncTerminalCwd() {
        File dir = (activeFile != null && activeFile.getParentFile() != null && activeFile.getParentFile().isDirectory())
                ? activeFile.getParentFile()
                : Brain.workspaceDir();
        terminal.setWorkingDirectory(dir);
    }

    private void initShortcuts(JComponent root) {
        int mask = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_O, mask), "ide-open", this::openFileAction);
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_S, mask), "ide-save", this::saveAction);
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_S, mask | InputEvent.SHIFT_DOWN_MASK), "ide-save-as", this::saveAsAction);
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_N, mask), "ide-new", this::newBlankTabAction);
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_W, mask), "ide-close-tab", this::closeActiveTabAction);
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_F, mask), "ide-find", () -> findBar.openWithSelection());
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_EQUALS, mask), "ide-zoom-in-eq", () -> zoomFont(1));
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_EQUALS, mask | InputEvent.SHIFT_DOWN_MASK), "ide-zoom-in-plus", () -> zoomFont(1));
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_ADD, mask), "ide-zoom-in-pad", () -> zoomFont(1));
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_MINUS, mask), "ide-zoom-out", () -> zoomFont(-1));
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_SUBTRACT, mask), "ide-zoom-out-pad", () -> zoomFont(-1));
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_0, mask), "ide-zoom-reset", () -> zoomFont(0));
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_NUMPAD0, mask), "ide-zoom-reset-pad", () -> zoomFont(0));
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "ide-esc", () -> {
            if (findBar.isVisible()) findBar.closeBar();
        });
        bindKey(code, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_Z, mask), "ide-undo", this::undoAction);
        bindKey(code, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_Y, mask), "ide-redo", this::redoAction);
        bindKey(code, JComponent.WHEN_FOCUSED, KeyStroke.getKeyStroke(KeyEvent.VK_Z, mask | InputEvent.SHIFT_DOWN_MASK), "ide-redo-shift", this::redoAction);
        bindKey(root, JComponent.WHEN_IN_FOCUSED_WINDOW, KeyStroke.getKeyStroke(KeyEvent.VK_F5, 0), "ide-run", this::runOrStopAction);
    }

    private static void bindKey(JComponent comp, int cond, KeyStroke ks, String name, Runnable r) {
        comp.getInputMap(cond).put(ks, name);
        comp.getActionMap().put(name, new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) { r.run(); }
        });
    }

    private IdeTab createTab(String filename, String lang, File diskFile) {
        final IdeTab tab = new IdeTab(filename, lang, diskFile);
        tab.doc.addDocumentListener(new javax.swing.event.DocumentListener() {
            public void insertUpdate(javax.swing.event.DocumentEvent e) { if (tab == activeTab) onDocChange(); else tab.dirty = true; }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { if (tab == activeTab) onDocChange(); else tab.dirty = true; }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { }
        });
        tab.doc.addUndoableEditListener(e -> {
            if (updatingDoc || e.getEdit() == null || !e.getEdit().isSignificant()) return;
            if (e.getEdit() instanceof javax.swing.text.AbstractDocument.DefaultDocumentEvent
                    && ((javax.swing.text.AbstractDocument.DefaultDocumentEvent) e.getEdit()).getType()
                       == javax.swing.event.DocumentEvent.EventType.CHANGE) {
                return;
            }
            tab.undo.addEdit(e.getEdit());
        });
        return tab;
    }

    private void switchToTab(IdeTab tab) {
        if (tab == null) return;
        if (activeTab != null) {
            activeTab.caretPos = code.getCaretPosition();
            if (!activeTab.diffMode && reveal == null) activeTab.cleanCode = getEditorText();
            activeTab.addRows.clear(); activeTab.addRows.addAll(code.addRows);
            activeTab.delRows.clear(); activeTab.delRows.addAll(code.delRows);
            activeTab.rowKinds.clear(); activeTab.rowKinds.addAll(code.rowKinds);
        }
        activeTab = tab;
        activeFileName = tab.filename;
        activeLang = tab.language;
        activeFile = tab.diskFile;
        diffMode = tab.diffMode;
        compiledOk = tab.compiledOk;
        fullCode = tab.cleanCode;
        lastErrorOutput = tab.lastErrorOutput;

        updatingDoc = true;
        try {
            code.setStyledDocument(tab.doc);
            code.setFont(new Font(MONO, Font.PLAIN, editorFontSize));
        } finally {
            updatingDoc = false;
        }
        code.addRows.clear(); code.addRows.addAll(tab.addRows);
        code.delRows.clear(); code.delRows.addAll(tab.delRows);
        code.rowKinds.clear(); code.rowKinds.addAll(tab.rowKinds);
        applyLineSpacing();
        try {
            code.setCaretPosition(Math.max(0, Math.min(tab.caretPos, tab.doc.getLength())));
        } catch (Throwable ignored) {}
        acceptDiffBtn.setVisible(tab.diffMode);
        syncTerminalCwd();
        updateHeaderState();
        tabBar.rebuild();
        gutter.revalidate();
        gutter.repaint();
        code.repaint();
        if (findBar.isVisible()) findBar.refreshHighlights();
    }

    private IdeTab findTabByFile(File f) {
        if (f == null) return null;
        String targetPath;
        try { targetPath = f.getCanonicalPath(); } catch (Throwable t) { targetPath = f.getAbsolutePath(); }
        for (IdeTab t : tabs) {
            if (t.diskFile == null) continue;
            try { if (t.diskFile.getCanonicalPath().equalsIgnoreCase(targetPath)) return t; }
            catch (Throwable ignored) { if (t.diskFile.getAbsolutePath().equalsIgnoreCase(targetPath)) return t; }
        }
        return null;
    }

    private IdeTab findTabByName(String name) {
        if (name == null) return null;
        for (IdeTab t : tabs) {
            if (name.equalsIgnoreCase(t.filename)) return t;
        }
        return null;
    }

    IdeTab newBlankTabAction() {
        String name = "untitled-" + (++untitledSeq) + ".txt";
        IdeTab tab = createTab(name, "text", null);
        tabs.add(tab);
        switchToTab(tab);
        status("NEW TAB", MUTED);
        return tab;
    }

    void closeTab(IdeTab tab) {
        if (tab == null) return;
        int idx = tabs.indexOf(tab);
        if (idx < 0) return;
        if (tabs.size() == 1) {
            tab.filename = "untitled.txt";
            tab.language = "text";
            tab.diskFile = null;
            tab.dirty = false;
            tab.diffMode = false;
            tab.compiledOk = false;
            tab.cleanCode = "";
            tab.lastErrorOutput = "";
            tab.undo.discardAllEdits();
            clearDoc();
            switchToTab(tab);
            status("READY", new Color(0x94A3B8));
            return;
        }
        tabs.remove(idx);
        if (tab == activeTab) {
            switchToTab(tabs.get(Math.min(idx, tabs.size() - 1)));
        } else {
            tabBar.rebuild();
        }
    }

    private void closeActiveTabAction() {
        closeTab(activeTab);
    }

    private void undoAction() {
        if (activeTab == null || !activeTab.undo.canUndo()) return;
        try {
            activeTab.undo.undo();
            syncAfterUndoRedo();
        } catch (Throwable ignored) {}
    }

    private void redoAction() {
        if (activeTab == null || !activeTab.undo.canRedo()) return;
        try {
            activeTab.undo.redo();
            syncAfterUndoRedo();
        } catch (Throwable ignored) {}
    }

    private void syncAfterUndoRedo() {
        fullCode = getEditorText();
        if (activeTab != null) {
            activeTab.cleanCode = fullCode;
            activeTab.dirty = true;
            activeTab.compiledOk = false;
        }
        compiledOk = false;
        applyLineSpacing();
        if (highlightTimer != null) highlightTimer.restart();
        gutter.revalidate();
        gutter.repaint();
        tabBar.repaint();
        updateFooterMeta();
        if (findBar.isVisible()) findBar.refreshHighlights();
    }

    void zoomFont(int delta) {
        int next = delta == 0 ? 13 : Math.max(10, Math.min(24, editorFontSize + delta));
        if (next == editorFontSize && delta != 0) return;
        editorFontSize = next;
        code.setFont(new Font(MONO, Font.PLAIN, editorFontSize));
        updatingDoc = true;
        try {
            SimpleAttributeSet fa = new SimpleAttributeSet();
            StyleConstants.setFontFamily(fa, MONO);
            StyleConstants.setFontSize(fa, editorFontSize);
            code.getStyledDocument().setCharacterAttributes(0, code.getDocument().getLength(), fa, false);
        } catch (Throwable ignored) {
        } finally {
            updatingDoc = false;
        }
        applyLineSpacing();
        applySyntaxHighlighting(getEditorText(), activeLang);
        gutter.revalidate();
        gutter.repaint();
        updateFooterMeta();
    }

    private static void styleDarkScrollPane(JScrollPane sp, Color viewBg, Color cornerBg) {
        sp.setBorder(BorderFactory.createEmptyBorder());
        sp.setViewportBorder(BorderFactory.createEmptyBorder());
        sp.setOpaque(true);
        sp.setBackground(viewBg);
        sp.getViewport().setOpaque(true);
        sp.getViewport().setBackground(viewBg);

        JScrollBar vsb = sp.getVerticalScrollBar();
        JScrollBar hsb = sp.getHorizontalScrollBar();
        if (vsb != null) {
            vsb.setOpaque(false);
            vsb.setBorder(BorderFactory.createEmptyBorder());
            vsb.setUnitIncrement(18);
            vsb.setUI(new DarkScrollBarUI(viewBg));
        }
        if (hsb != null) {
            hsb.setOpaque(false);
            hsb.setBorder(BorderFactory.createEmptyBorder());
            hsb.setUnitIncrement(18);
            hsb.setUI(new DarkScrollBarUI(viewBg));
        }
        sp.setCorner(ScrollPaneConstants.LOWER_RIGHT_CORNER, solidCorner(viewBg));
        sp.setCorner(ScrollPaneConstants.UPPER_RIGHT_CORNER, solidCorner(viewBg));
        sp.setCorner(ScrollPaneConstants.LOWER_LEFT_CORNER, solidCorner(cornerBg));
    }

    private static JPanel solidCorner(Color bg) {
        JPanel p = new JPanel();
        p.setOpaque(true);
        p.setBackground(bg);
        return p;
    }

    private void applyLineSpacing() {
        SimpleAttributeSet pa = new SimpleAttributeSet();
        StyleConstants.setLineSpacing(pa, 0.36f);
        updatingDoc = true;
        try {
            code.getStyledDocument().setParagraphAttributes(0, code.getDocument().getLength(), pa, false);
        } catch (Throwable ignored) {
        } finally {
            updatingDoc = false;
        }
    }

    /* ---------------- public API used by Brain / ProtonFrame ---------------- */

    @Override public void setDebugContext(Brain b, java.util.function.Consumer<Boolean> thinkingHook) {
        this.debugBrain = b;
        this.thinkingHook = thinkingHook;
    }

    void acceptDiffAction() {
        if (diffMode) writeCode(fullCode, false);
    }

    @Override public void setWorkspaceFile(File f) {
        this.activeFile = f;
        if (activeTab != null) activeTab.diskFile = f;
        if (f != null) {
            this.activeFileName = f.getName();
            String l = Brain.langForName(f.getName());
            if (!l.isEmpty()) this.activeLang = l;
            if (activeTab != null) {
                activeTab.filename = activeFileName;
                activeTab.language = activeLang;
            }
            edt(() -> { updateHeaderState(); tabBar.rebuild(); });
        }
    }

    File getWorkspaceFile() { return activeFile; }
    @Override public String getFileName() { return activeFileName; }
    @Override public String getLang() { return activeLang; }
    String getLastErrorOutput() { return lastErrorOutput; }
    @Override public void clearErrorOutput() { lastErrorOutput = ""; if (activeTab != null) activeTab.lastErrorOutput = ""; }
    boolean isCompileVisibleForTest() { return compileBtn.isVisible(); }
    int getTabCountForTest() { return tabs.size(); }
    int getFontSizeForTest() { return editorFontSize; }

    @Override public void begin(String file, String lang, boolean keepCode) {
        edt(() -> {
            File targetDisk = (file != null && !file.isEmpty()) ? new File(Brain.workspaceDir(), file) : null;
            IdeTab match = findTabByFile(targetDisk);
            if (match == null && file != null && !file.isEmpty()) match = findTabByName(file);
            if (match != null && match != activeTab) switchToTab(match);

            if (activeTab == null) {
                IdeTab created = createTab(file, lang, targetDisk);
                tabs.add(created);
                switchToTab(created);
            } else {
                if (file != null && !file.isEmpty()) {
                    activeFileName = file;
                    activeFile = targetDisk;
                    activeTab.filename = file;
                    activeTab.diskFile = targetDisk;
                }
                if (lang != null && !lang.isEmpty()) {
                    activeLang = lang;
                    activeTab.language = lang;
                }
            }
            if (!keepCode) {
                stopReveal();
                diffMode = false;
                activeTab.diffMode = false;
                acceptDiffBtn.setVisible(false);
                toolsRight.revalidate();
                toolsRight.repaint();
                code.rowKinds.clear();
                activeTab.rowKinds.clear();
                activeTab.undo.discardAllEdits();
                clearDoc();
                fullCode = "";
                activeTab.cleanCode = "";
                compiledOk = false;
                activeTab.compiledOk = false;
                activeTab.dirty = false;
                lastErrorOutput = "";
                activeTab.lastErrorOutput = "";
            }
            updateHeaderState();
            tabBar.rebuild();
            status("THINKING", Theme.ACCENT);
            showWindow();
        });
    }

    @Override public void openProjectFiles(List<Brain.CodeFile> files, List<File> savedFiles, int primaryIdx) {
        if (files == null || files.isEmpty()) return;
        edt(() -> {
            stopReveal();
            if (tabs.size() == 1 && tabs.get(0).diskFile == null && !tabs.get(0).dirty
                    && tabs.get(0).cleanCode.isEmpty() && tabs.get(0).doc.getLength() == 0) {
                tabs.clear();
                activeTab = null;
            }
            IdeTab primaryTab = null;
            for (int i = 0; i < files.size(); i++) {
                Brain.CodeFile cf = files.get(i);
                File sf = (savedFiles != null && i < savedFiles.size()) ? savedFiles.get(i) : new File(Brain.workspaceDir(), cf.name);
                IdeTab t = findTabByFile(sf);
                if (t == null) t = findTabByName(cf.name);
                if (t == null) {
                    t = createTab(cf.name, cf.lang, sf);
                    tabs.add(t);
                } else {
                    t.filename = cf.name;
                    t.language = cf.lang;
                    t.diskFile = sf;
                }
                loadCodeIntoTab(t, cf.code);
                if (i == primaryIdx || primaryTab == null) primaryTab = t;
            }
            switchToTab(primaryTab);
            status("SAVED " + files.size() + " FILES", OK);
            showWindow();
        });
    }

    private void loadCodeIntoTab(IdeTab tab, String text) {
        String clean = norm(text);
        tab.diffMode = false;
        tab.cleanCode = clean;
        tab.dirty = false;
        tab.compiledOk = false;
        tab.addRows.clear();
        tab.delRows.clear();
        tab.rowKinds.clear();
        tab.undo.discardAllEdits();
        updatingDoc = true;
        try {
            tab.doc.remove(0, tab.doc.getLength());
            tab.doc.insertString(0, clean, defaultEditorAttrs());
            SimpleAttributeSet pa = new SimpleAttributeSet();
            StyleConstants.setLineSpacing(pa, 0.36f);
            tab.doc.setParagraphAttributes(0, tab.doc.getLength(), pa, false);
            applySyntaxToDoc(tab.doc, clean, tab.language, tab.filename);
        } catch (Throwable ignored) {
        } finally {
            updatingDoc = false;
        }
    }

    @Override public void openFile(File f) {
        if (f == null || !f.isFile()) return;
        try {
            String txt = Files.readString(f.toPath(), StandardCharsets.UTF_8);
            edt(() -> {
                IdeTab existing = findTabByFile(f);
                if (existing != null) {
                    switchToTab(existing);
                    status("OPENED", Theme.ACCENT);
                    showWindow();
                    return;
                }
                String lang = Brain.langForName(f.getName());
                if (lang.isEmpty()) lang = "text";
                IdeTab target;
                if (tabs.size() == 1 && tabs.get(0).diskFile == null && !tabs.get(0).dirty
                        && tabs.get(0).doc.getLength() == 0) {
                    target = tabs.get(0);
                    target.filename = f.getName();
                    target.language = lang;
                    target.diskFile = f;
                } else {
                    target = createTab(f.getName(), lang, f);
                    tabs.add(target);
                }
                loadCodeIntoTab(target, txt);
                switchToTab(target);
                appendConsole("[opened: " + f.getAbsolutePath() + "]\n", MUTED);
                status("OPENED", OK);
                showWindow();
            });
        } catch (Throwable ex) {
            appendConsole("Open failed: " + ex.getMessage() + "\n", ERR);
            status("OPEN FAILED", ERR);
        }
    }

    @Override public void writeCode(String text, boolean animate) {
        final String t = norm(text);
        edt(() -> {
            stopReveal();
            if (activeTab == null) {
                IdeTab init = createTab(activeFileName, activeLang, activeFile);
                tabs.add(init);
                switchToTab(init);
            }
            diffMode = false;
            activeTab.diffMode = false;
            acceptDiffBtn.setVisible(false);
            toolsRight.revalidate();
            toolsRight.repaint();
            fullCode = t;
            activeTab.cleanCode = t;
            activeTab.dirty = false;
            compiledOk = false;
            activeTab.compiledOk = false;
            code.rowKinds.clear();
            activeTab.rowKinds.clear();
            activeTab.undo.discardAllEdits();
            clearDoc();
            String[] lines = splitLines(t);
            if (animate && lines.length > 0) {
                revealLines = lines;
                revealAt = 0;
                status("WRITING", Theme.ACCENT);
                reveal = new javax.swing.Timer(16, e -> {
                    updatingDoc = true;
                    try {
                        int step = Math.max(1, revealLines.length / 120);
                        for (int i = 0; i < step && revealAt < revealLines.length; i++) {
                            appendEditorLine(revealLines[revealAt], TEXT, revealAt < revealLines.length - 1);
                            revealAt++;
                        }
                    } finally {
                        updatingDoc = false;
                    }
                    applyLineSpacing();
                    gutter.revalidate();
                    gutter.repaint();
                    updateFooterMeta();
                    if (revealAt >= revealLines.length) {
                        stopReveal();
                        applySyntaxHighlighting(t, activeLang);
                        status("READY", new Color(0x94A3B8));
                        code.setCaretPosition(0);
                    } else {
                        code.setCaretPosition(code.getDocument().getLength());
                    }
                });
                reveal.start();
            } else {
                updatingDoc = true;
                try {
                    code.getStyledDocument().insertString(0, t, defaultEditorAttrs());
                } catch (Throwable ignored) {
                } finally {
                    updatingDoc = false;
                }
                applyLineSpacing();
                applySyntaxHighlighting(t, activeLang);
                gutter.revalidate();
                gutter.repaint();
                tabBar.repaint();
                updateFooterMeta();
                status("READY", new Color(0x94A3B8));
                code.setCaretPosition(0);
            }
            if (findBar.isVisible()) findBar.refreshHighlights();
            showWindow();
        });
    }

    /** Renders the change from oldCode to newCode with red/green highlights and gutter markers. */
    @Override public void applyDiff(String oldCode, String newCode) {
        final String nu = norm(newCode);
        final String old = norm(oldCode);
        Thread th = new Thread(() -> {
            List<DiffOp> ops = diffLines(splitLines(old), splitLines(nu));
            SwingUtilities.invokeLater(() -> applyPrecomputedDiff(nu, ops, null));
        }, "proton-ide-diff");
        th.setDaemon(true);
        th.start();
    }

    /** Applies precomputed diff ops on EDT with syntax coloring + translucent +/- row shading. */
    void applyPrecomputedDiff(String newCode, List<DiffOp> ops, String summary) {
        final String nu = norm(newCode);
        edt(() -> {
            stopReveal();
            diffMode = true;
            if (activeTab != null) {
                activeTab.diffMode = true;
                activeTab.cleanCode = nu;
                activeTab.compiledOk = false;
            }
            fullCode = nu;
            compiledOk = false;
            code.addRows.clear();
            code.delRows.clear();
            code.rowKinds.clear();
            clearDoc();
            StringBuilder joined = new StringBuilder();
            int adds = 0, dels = 0;
            for (int i = 0; i < ops.size(); i++) {
                DiffOp op = ops.get(i);
                joined.append(op.text);
                if (i < ops.size() - 1) joined.append('\n');
                code.rowKinds.add(op.kind);
                if (op.kind == '+') { code.addRows.add(i); adds++; }
                else if (op.kind == '-') { code.delRows.add(i); dels++; }
            }
            updatingDoc = true;
            try {
                code.getStyledDocument().insertString(0, joined.toString(), defaultEditorAttrs());
            } catch (Throwable ignored) {
            } finally {
                updatingDoc = false;
            }
            applyLineSpacing();
            applySyntaxHighlighting(joined.toString(), activeLang);
            acceptDiffBtn.setVisible(true);
            toolsRight.revalidate();
            toolsRight.repaint();
            gutter.revalidate();
            gutter.repaint();
            tabBar.repaint();
            updateFooterMeta();
            status("DIFF +" + adds + " -" + dels, Theme.ACCENT);
            code.setCaretPosition(0);
            code.repaint();
            if (summary != null && !summary.isEmpty()) {
                appendConsole("[debug] Applied +" + adds + " / -" + dels + " lines \u2014 " + summary + "\n", OK);
            }
            showWindow();
        });
    }

    /** Applies an AI patch with diff highlights while pushing an undoable edit so Ctrl+Z reverts cleanly. */
    void applyPatchedCodePreserveUndo(IdeTab tab, File targetFile, String preFixCode,
                                      String fixed, List<DiffOp> ops, String summary) {
        final String before = norm(preFixCode);
        final String after = norm(fixed);
        edt(() -> {
            IdeTab t = tab != null ? tab : activeTab;
            if (t != null) {
                t.undo.addEdit(new javax.swing.undo.AbstractUndoableEdit() {
                    private static final long serialVersionUID = 1L;
                    @Override public String getPresentationName() { return "PROTON Auto-Fix"; }
                    @Override public void undo() {
                        super.undo();
                        restoreTabCodeDirect(t, targetFile, before);
                    }
                    @Override public void redo() {
                        super.redo();
                        restoreTabCodeDirect(t, targetFile, after);
                    }
                });
            }
        });
        applyPrecomputedDiff(after, ops, summary);
    }

    private void restoreTabCodeDirect(IdeTab tab, File targetFile, String codeStr) {
        edt(() -> {
            if (tab != null && tab != activeTab) switchToTab(tab);
            stopReveal();
            diffMode = false;
            if (activeTab != null) {
                activeTab.diffMode = false;
                activeTab.cleanCode = codeStr;
                activeTab.dirty = false;
                activeTab.compiledOk = false;
            }
            fullCode = codeStr;
            compiledOk = false;
            code.rowKinds.clear();
            if (activeTab != null) activeTab.rowKinds.clear();
            clearDoc();
            updatingDoc = true;
            try {
                code.getStyledDocument().insertString(0, codeStr, defaultEditorAttrs());
            } catch (Throwable ignored) {
            } finally {
                updatingDoc = false;
            }
            applyLineSpacing();
            applySyntaxHighlighting(codeStr, activeLang);
            acceptDiffBtn.setVisible(false);
            toolsRight.revalidate();
            toolsRight.repaint();
            gutter.revalidate();
            gutter.repaint();
            tabBar.repaint();
            updateFooterMeta();
            code.setCaretPosition(0);
            if (targetFile != null) {
                try { Files.writeString(targetFile.toPath(), codeStr, StandardCharsets.UTF_8); }
                catch (Throwable ignored) {}
            }
            status("READY", new Color(0x94A3B8));
        });
    }

    @Override public void status(String text, Color c) {
        edt(() -> statusPill.setState(text, c));
    }

    @Override public String getCode() {
        if (!diffMode && reveal == null) {
            fullCode = getEditorText();
            if (activeTab != null) activeTab.cleanCode = fullCode;
        }
        return fullCode;
    }

    void stopProcess() {
        runStopRequested = true;
        autoFixRunning = false;
        terminal.triggerStop();
        edt(() -> {
            runBtn.setText("Run");
            runBtn.setVariant(IdePill.PRIMARY);
        });
    }

    void closeIde() {
        stopProcess();
        stopReveal();
        setVisible(false);
    }

    @Override public void disposeWindow() {
        stopProcess();
        edt(() -> {
            stopReveal();
            setVisible(false);
            dispose();
        });
    }

    /* ---------------- toolbar actions ---------------- */

    private void copyAction() {
        String txt = getCode();
        try {
            Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(txt), null);
        } catch (Throwable ignored) {}
        if (copyTimer != null) copyTimer.stop();
        copyBtn.setCustomIcon(CHECK_ICON);
        copyBtn.setText("Copied");
        copyBtn.setVariant(IdePill.SUCCESS);
        copyTimer = new javax.swing.Timer(1500, e -> {
            copyBtn.setCustomIcon(CLIP_ICON);
            copyBtn.setText("Copy");
            copyBtn.setVariant(IdePill.GLASS);
        });
        copyTimer.setRepeats(false);
        copyTimer.start();
    }

    private void openFileAction() {
        final File curDir = activeFile != null && activeFile.getParentFile() != null
                ? activeFile.getParentFile()
                : Brain.workspaceDir();
        openBtn.setEnabled(false);
        Thread th = new Thread(() -> {
            try {
                List<File> chosen = UiKit.openNativeFilePicker(ProtonIDE.this, false, curDir);
                if (chosen != null && !chosen.isEmpty()) {
                    File pick = chosen.get(0);
                    SwingUtilities.invokeLater(() -> openFile(pick));
                }
            } finally {
                SwingUtilities.invokeLater(() -> openBtn.setEnabled(true));
            }
        }, "proton-ide-open");
        th.setDaemon(true);
        th.start();
    }

    private void saveAction() {
        if (activeTab != null && activeTab.diskFile == null) {
            saveAsAction();
            return;
        }
        File dest = activeFile != null ? activeFile : new File(Brain.workspaceDir(), activeFileName);
        if (diffMode) writeCode(fullCode, false);
        final String codeTxt = getCode();
        try {
            if (dest.getParentFile() != null && !dest.getParentFile().isDirectory()) {
                dest.getParentFile().mkdirs();
            }
            Files.writeString(dest.toPath(), codeTxt, StandardCharsets.UTF_8);
            activeFile = dest;
            activeFileName = dest.getName();
            if (activeTab != null) {
                activeTab.diskFile = dest;
                activeTab.filename = activeFileName;
                activeTab.dirty = false;
                activeTab.cleanCode = codeTxt;
            }
            tabBar.repaint();
            updateHeaderState();
            flashBtn(saveBtn, "Save", "Saved");
            appendConsole("[saved: " + dest.getAbsolutePath() + "]\n", MUTED);
            status("SAVED", OK);
        } catch (Throwable ex) {
            String err = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            appendConsole("Save failed: " + err + "\n", ERR);
            status("SAVE FAILED", ERR);
        }
    }

    private void flashBtn(IdePill btn, String baseLabel, String okLabel) {
        if (btn == null) return;
        btn.setCustomIcon(CHECK_ICON);
        btn.setText(okLabel);
        btn.setVariant(IdePill.SUCCESS);
        javax.swing.Timer t = new javax.swing.Timer(1500, e -> {
            btn.setCustomIcon(null);
            btn.setText(baseLabel);
            btn.setVariant(IdePill.GLASS);
        });
        t.setRepeats(false);
        t.start();
    }

    private void saveAsAction() {
        final String codeTxt = getCode();
        final File curDir = activeFile != null && activeFile.getParentFile() != null
                ? activeFile.getParentFile()
                : Brain.workspaceDir();
        final String fname = activeFileName;
        saveAsBtn.setEnabled(false);

        Thread th = new Thread(() -> {
            try {
                String chosenPath = openNativeSaveDialog(curDir, fname);
                if (chosenPath == null || chosenPath.trim().isEmpty()) return;
                final File dest = new File(chosenPath.trim());
                if (dest.getParentFile() != null && !dest.getParentFile().isDirectory()) {
                    dest.getParentFile().mkdirs();
                }
                Files.writeString(dest.toPath(), codeTxt, StandardCharsets.UTF_8);
                SwingUtilities.invokeLater(() -> {
                    activeFile = dest;
                    activeFileName = dest.getName();
                    String lang = Brain.langForName(activeFileName);
                    if (!lang.isEmpty()) activeLang = lang;
                    compiledOk = false;
                    if (activeTab != null) {
                        activeTab.diskFile = dest;
                        activeTab.filename = activeFileName;
                        activeTab.language = activeLang;
                        activeTab.dirty = false;
                        activeTab.compiledOk = false;
                        activeTab.cleanCode = codeTxt;
                    }
                    updateHeaderState();
                    tabBar.rebuild();
                    if (saveTimer != null) saveTimer.stop();
                    saveAsBtn.setCustomIcon(CHECK_ICON);
                    saveAsBtn.setText("Saved");
                    saveAsBtn.setVariant(IdePill.SUCCESS);
                    saveTimer = new javax.swing.Timer(1500, e -> {
                        saveAsBtn.setCustomIcon(null);
                        saveAsBtn.setText("Save As");
                        saveAsBtn.setVariant(IdePill.GLASS);
                    });
                    saveTimer.setRepeats(false);
                    saveTimer.start();
                    appendConsole("[saved: " + dest.getAbsolutePath() + "]\n", MUTED);
                    status("SAVED", OK);
                });
            } catch (Throwable ex) {
                final String err = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                SwingUtilities.invokeLater(() -> {
                    appendConsole("Save failed: " + err + "\n", ERR);
                    status("SAVE FAILED", ERR);
                });
            } finally {
                SwingUtilities.invokeLater(() -> saveAsBtn.setEnabled(true));
            }
        }, "proton-ide-saveas");
        th.setDaemon(true);
        th.start();
    }

    private String openNativeSaveDialog(File initDir, String fileName) throws Exception {
        if (!isWindows()) {
            final String[] chosen = {null};
            SwingUtilities.invokeAndWait(() -> {
                FileDialog dlg = new FileDialog(this, "Save Code As", FileDialog.SAVE);
                if (initDir != null && initDir.isDirectory()) dlg.setDirectory(initDir.getAbsolutePath());
                dlg.setFile(fileName);
                dlg.setVisible(true);
                if (dlg.getFile() != null) chosen[0] = new File(dlg.getDirectory(), dlg.getFile()).getAbsolutePath();
            });
            return chosen[0];
        }
        String ps = "Add-Type -AssemblyName System.Windows.Forms\r\n"
                + "[System.Windows.Forms.Application]::EnableVisualStyles()\r\n"
                + "$owner = New-Object System.Windows.Forms.Form\r\n"
                + "$owner.TopMost = $true\r\n"
                + "$dlg = New-Object System.Windows.Forms.SaveFileDialog\r\n"
                + "$dlg.AutoUpgradeEnabled = $true\r\n"
                + "$dlg.Title = \"Save Code As\"\r\n"
                + "$dlg.InitialDirectory = $env:PROTON_SAVE_DIR\r\n"
                + "$dlg.FileName = $env:PROTON_SAVE_NAME\r\n"
                + "$dlg.Filter = $env:PROTON_SAVE_FILTER\r\n"
                + "$dlg.OverwritePrompt = $true\r\n"
                + "if ($dlg.ShowDialog($owner) -eq [System.Windows.Forms.DialogResult]::OK) {\r\n"
                + "    [Console]::OutputEncoding = [System.Text.Encoding]::UTF8\r\n"
                + "    [Console]::WriteLine($dlg.FileName)\r\n"
                + "}\r\n"
                + "$owner.Dispose()\r\n";
        String enc = Base64.getEncoder().encodeToString(ps.getBytes(StandardCharsets.UTF_16LE));
        ProcessBuilder pb = new ProcessBuilder(
                "powershell.exe", "-NoProfile", "-STA", "-WindowStyle", "Hidden", "-EncodedCommand", enc);
        Map<String, String> env = pb.environment();
        if (initDir != null) {
            if (!initDir.isDirectory()) initDir.mkdirs();
            env.put("PROTON_SAVE_DIR", initDir.getAbsolutePath());
        } else {
            env.put("PROTON_SAVE_DIR", Brain.workspaceDir().getAbsolutePath());
        }
        env.put("PROTON_SAVE_NAME", fileName == null ? "code.txt" : fileName);
        env.put("PROTON_SAVE_FILTER", buildWindowsSaveFilter(fileName));
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        p.waitFor(120, TimeUnit.SECONDS);
        return out.isEmpty() ? null : out;
    }

    private static String buildWindowsSaveFilter(String fileName) {
        String ext = extOf(fileName);
        if (ext.isEmpty()) return "All Files (*.*)|*.*";
        String label = ext.toUpperCase(Locale.ROOT) + " Files (*." + ext + ")|*." + ext + "|All Files (*.*)|*.*";
        return label;
    }

    void compileAction() {
        if (diffMode) writeCode(fullCode, false);
        runStopRequested = false;
        Thread th = new Thread(() -> {
            File target = ensureSavedWorkspaceFile();
            if (target == null) return;
            syncTerminalCwd();
            boolean ok = runCompileStep(target, true);
            if (!ok && autoFixOnError && !autoFixRunning && !runStopRequested && debugBrain != null) {
                triggerAutoFix(true);
            }
        }, "proton-ide-compile");
        th.setDaemon(true);
        th.start();
    }

    @Override public void runOrStopAction() {
        if (terminal.isRunning() || autoFixRunning) {
            stopProcess();
            status("STOPPED", MUTED);
            return;
        }
        if (diffMode) writeCode(fullCode, false);
        runStopRequested = false;
        Thread th = new Thread(() -> {
            File target = ensureSavedWorkspaceFile();
            if (target == null) return;
            syncTerminalCwd();
            runTargetFile(target);
        }, "proton-ide-run");
        th.setDaemon(true);
        th.start();
    }

    void triggerAutoFix(boolean loopReRun) {
        if (autoFixRunning) return;
        final Brain b = debugBrain;
        if (b == null) {
            appendConsole("[auto-fix] PROTON Brain is not attached.\n", ERR);
            status("AUTO-FIX FAILED", ERR);
            return;
        }
        autoFixRunning = true;
        runStopRequested = false;
        final IdeTab tab = activeTab;
        final java.util.function.Consumer<Boolean> thHook = thinkingHook;
        edt(() -> {
            debugBtn.setEnabled(false);
            debugBtn.setText(loopReRun ? "Fixing\u2026" : "Debugging\u2026");
            runBtn.setText("Stop");
            runBtn.setVariant(IdePill.DANGER);
            if (thHook != null) thHook.accept(true);
        });

        Thread th = new Thread(() -> {
            final int maxAttempts = loopReRun ? 3 : 1;
            int verifiedAttempts = 0;
            try {
                for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                    if (runStopRequested || !autoFixRunning) break;
                    final String fname = activeFileName;
                    final String lang = activeLang;
                    final File targetFile = activeFile != null ? activeFile : new File(Brain.workspaceDir(), fname);
                    final String preFixCode = diffMode ? fullCode : getCode();
                    final String errOut = lastErrorOutput == null ? "" : lastErrorOutput.trim();
                    final String cmdCtx = lastRunCmdDisplay;
                    final int rcCtx = lastRunExitCode != 0 ? lastRunExitCode : 1;

                    status(loopReRun ? ("AUTO-FIX " + attempt + "/" + maxAttempts) : "DEBUGGING\u2026", Theme.ACCENT_INDIGO);
                    appendConsole(loopReRun
                            ? ("\n[auto-fix] Attempt " + attempt + "/" + maxAttempts + " (exit " + rcCtx + "): sending " + fname + " to PROTON\u2026\n")
                            : ("[debug] Sending " + fname + " to PROTON\u2026\n"), Theme.ACCENT);

                    Brain.DebugResult res = b.debugCodeWithCommand(fname, lang, preFixCode, cmdCtx, rcCtx, errOut);
                    if (runStopRequested || !autoFixRunning) break;
                    if (res.truncated) logWarn("[warn] Output was truncated by model token limit");
                    if (res.error != null || res.fixedCode == null || res.fixedCode.trim().isEmpty()) {
                        String msg = res.error != null ? res.error : "No usable fixed code returned.";
                        appendConsole("[auto-fix] Failed: " + msg + "\n", ERR);
                        status("FIX FAILED", ERR);
                        break;
                    }

                    String fixed = norm(res.fixedCode);
                    List<DiffOp> ops = diffLines(splitLines(preFixCode), splitLines(fixed));
                    try {
                        if (targetFile.getParentFile() != null && !targetFile.getParentFile().isDirectory()) {
                            targetFile.getParentFile().mkdirs();
                        }
                        Files.writeString(targetFile.toPath(), fixed, StandardCharsets.UTF_8);
                    } catch (Throwable ignored) {}

                    b.ideCode = fixed;
                    b.ideFile = fname;
                    b.ideActive = true;
                    if (tab != null) {
                        tab.diskFile = targetFile;
                        tab.dirty = false;
                        tab.cleanCode = fixed;
                    }
                    String sum = (res.summary == null || res.summary.trim().isEmpty())
                            ? ("Fixed issues in " + fname)
                            : res.summary.trim();

                    applyPatchedCodePreserveUndo(tab, targetFile, preFixCode, fixed, ops, sum);

                    if (!loopReRun) {
                        lastErrorOutput = "";
                        if (tab != null) tab.lastErrorOutput = "";
                        terminal.showIdeErrorActions(false, 0);
                        new Thread(() -> { try { b.speak(sum); } catch (Throwable ignored) {} }, "proton-debug-tts").start();
                        break;
                    }

                    // Re-run automatically to verify the fix
                    compiledOk = false;
                    if (tab != null) tab.compiledOk = false;
                    int nextRc = runTargetFileSync(targetFile, false);
                    if (runStopRequested || !autoFixRunning) break;
                    if (nextRc == 0) {
                        verifiedAttempts = attempt;
                        lastErrorOutput = "";
                        if (tab != null) tab.lastErrorOutput = "";
                        terminal.showIdeErrorActions(false, 0);
                        String okMsg = "Fixed & verified in " + verifiedAttempts
                                + (verifiedAttempts == 1 ? " attempt" : " attempts") + "\n";
                        terminal.appendInfoBold(okMsg, OK);
                        status("FIXED (" + verifiedAttempts + "x)", OK);
                        final String spokenDone = "Fixed " + fname + " in " + verifiedAttempts
                                + (verifiedAttempts == 1 ? " attempt." : " attempts.");
                        new Thread(() -> { try { b.speak(spokenDone); } catch (Throwable ignored) {} }, "proton-debug-tts").start();
                        break;
                    }
                    if (attempt == maxAttempts) {
                        appendConsole("[auto-fix] Reached max " + maxAttempts + " attempts; please review remaining output above.\n", WARN);
                        status("FIX INCOMPLETE", WARN);
                        terminal.showIdeErrorActions(true, nextRc);
                    }
                }
            } catch (Throwable ex) {
                String msg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                appendConsole("[auto-fix] Error: " + msg + "\n", ERR);
                status("AUTO-FIX FAILED", ERR);
            } finally {
                autoFixRunning = false;
                edt(() -> {
                    debugBtn.setText("Debug");
                    debugBtn.setEnabled(true);
                    if (!terminal.isRunning()) {
                        runBtn.setText("Run");
                        runBtn.setVariant(IdePill.PRIMARY);
                    }
                    if (thHook != null) thHook.accept(false);
                });
            }
        }, "proton-ide-autofix");
        th.setDaemon(true);
        th.start();
    }

    void debugAction() {
        triggerAutoFix(false);
    }

    /* ---------------- compile / run internals ---------------- */

    private static final java.util.regex.Pattern JAVA_MAIN_RX =
            java.util.regex.Pattern.compile("\\bstatic\\s+void\\s+main\\s*\\(");

    private void flushDirtyTabsInDir(File dir) {
        if (dir == null) return;
        String dirPath;
        try { dirPath = dir.getCanonicalPath(); } catch (Throwable ignored) { dirPath = dir.getAbsolutePath(); }
        boolean flushedAny = false;
        for (IdeTab t : new ArrayList<>(tabs)) {
            if (t == activeTab) continue;
            File f = t.diskFile;
            if (f == null && t.filename != null && !t.filename.startsWith("untitled")) {
                f = new File(dir, t.filename);
            }
            if (f == null || f.getParentFile() == null) continue;
            String fDir;
            try { fDir = f.getParentFile().getCanonicalPath(); } catch (Throwable ignored) { fDir = f.getParentFile().getAbsolutePath(); }
            if (!fDir.equalsIgnoreCase(dirPath)) continue;
            if (!t.dirty && f.isFile()) continue;
            try {
                if (!dir.isDirectory()) dir.mkdirs();
                String txt = t.doc.getText(0, t.doc.getLength());
                Files.writeString(f.toPath(), txt, StandardCharsets.UTF_8);
                t.diskFile = f;
                t.cleanCode = txt;
                t.dirty = false;
                flushedAny = true;
            } catch (Throwable ignored) {}
        }
        if (flushedAny) edt(() -> tabBar.repaint());
    }

    private File ensureSavedWorkspaceFile() {
        try {
            String content = getCode();
            File dir = (activeFile != null && activeFile.getParentFile() != null)
                    ? activeFile.getParentFile()
                    : Brain.workspaceDir();
            if (!dir.isDirectory()) dir.mkdirs();
            String ext = extOf(activeFileName);
            if ("java".equals(ext) || "java".equals(activeLang)) {
                String resolved = Brain.resolveJavaFileName(content, activeFileName);
                if (!resolved.equals(activeFileName)) {
                    activeFileName = resolved;
                    activeFile = new File(dir, activeFileName);
                    if (activeTab != null) {
                        activeTab.filename = activeFileName;
                        activeTab.diskFile = activeFile;
                    }
                    edt(() -> { updateHeaderState(); tabBar.rebuild(); });
                }
            }
            if (activeFile == null) activeFile = new File(dir, activeFileName);
            if (activeFile.getParentFile() != null && !activeFile.getParentFile().isDirectory()) {
                activeFile.getParentFile().mkdirs();
            }
            Files.writeString(activeFile.toPath(), content, StandardCharsets.UTF_8);
            if (activeTab != null) {
                activeTab.diskFile = activeFile;
                activeTab.dirty = false;
                activeTab.cleanCode = content;
            }
            flushDirtyTabsInDir(activeFile.getParentFile());
            edt(() -> tabBar.repaint());
            return activeFile;
        } catch (Throwable ex) {
            lastErrorOutput = ex.getMessage() == null ? ex.toString() : ex.getMessage();
            status("SAVE FAILED", ERR);
            appendConsole("Failed to write workspace file: " + lastErrorOutput + "\n", ERR);
            return null;
        }
    }

    private static List<File> collectJavaSources(File parent) {
        List<File> out = new ArrayList<>();
        if (parent != null && parent.isDirectory()) {
            File[] listed = parent.listFiles((d, n) -> n.toLowerCase(Locale.ROOT).endsWith(".java"));
            if (listed != null) {
                Arrays.sort(listed, Comparator.comparing(File::getName));
                Collections.addAll(out, listed);
            }
        }
        return out;
    }

    private String detectJavaMainClass(File target) {
        if (target == null) return "Main";
        try {
            if (target.isFile()) {
                String txt = Files.readString(target.toPath(), StandardCharsets.UTF_8);
                if (JAVA_MAIN_RX.matcher(txt).find()) {
                    return baseName(Brain.resolveJavaFileName(txt, target.getName()));
                }
            }
        } catch (Throwable ignored) {}
        for (IdeTab t : new ArrayList<>(tabs)) {
            if (!"java".equals(extOf(t.filename)) && !"java".equalsIgnoreCase(t.language)) continue;
            try {
                String txt = (t == activeTab) ? getEditorText() : t.doc.getText(0, t.doc.getLength());
                if (JAVA_MAIN_RX.matcher(txt).find()) {
                    return baseName(Brain.resolveJavaFileName(txt, t.filename));
                }
            } catch (Throwable ignored) {}
        }
        File parent = target.getParentFile();
        for (File f : collectJavaSources(parent)) {
            try {
                String txt = Files.readString(f.toPath(), StandardCharsets.UTF_8);
                if (JAVA_MAIN_RX.matcher(txt).find()) {
                    return baseName(Brain.resolveJavaFileName(txt, f.getName()));
                }
            } catch (Throwable ignored) {}
        }
        return baseName(target.getName());
    }

    private static boolean isToolNotFound(IOException ex) {
        if (ex == null || ex.getMessage() == null) return false;
        String m = ex.getMessage().toLowerCase(Locale.ROOT);
        return m.contains("cannot run program") || m.contains("error=2") || m.contains("no such file");
    }

    private Boolean runEmbeddedJavac(File target) {
        try {
            List<File> srcs = collectJavaSources(target.getParentFile());
            if (srcs.isEmpty()) srcs = Collections.singletonList(target);
            List<String> args = new ArrayList<>();
            args.add("-encoding");
            args.add("UTF-8");
            for (File f : srcs) args.add(f.getAbsolutePath());
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            int rc = NetKit.trySystemJavaCompiler(baos, args.toArray(new String[0]));
            if (rc == Integer.MIN_VALUE) return null;
            String out = baos.toString(StandardCharsets.UTF_8);
            if (!out.isEmpty()) appendConsole(out + (out.endsWith("\n") ? "" : "\n"), rc == 0 ? MUTED : ERR);
            if (rc == 0) {
                compiledOk = true;
                if (activeTab != null) activeTab.compiledOk = true;
                lastCompiledStamp = System.currentTimeMillis();
                lastErrorOutput = "";
                status("\u2713 Compiled", OK);
                appendConsole("\u2713 Compiled successfully (exit 0)\n", OK);
                return Boolean.TRUE;
            }
            compiledOk = false;
            lastErrorOutput = out.trim().isEmpty() ? ("Compiler exited with code " + rc) : out.trim();
            status("\u2717 Compile failed", ERR);
            appendConsole("\u2717 Compile failed (exit " + rc + ")\n", ERR);
            return Boolean.FALSE;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean runCompileStep(File target, boolean showErrorBar) {
        flushDirtyTabsInDir(target.getParentFile());
        String ext = extOf(target.getName());
        List<String> cmd = buildCompileCmd(target, ext);
        if (cmd == null) return true;

        clearConsolePreserveErrors(false);
        status("COMPILING\u2026", Theme.ACCENT);
        String dispCmd = String.join(" ", cmd);
        lastRunCmdDisplay = dispCmd;
        TerminalRunner.ExecResult res = executeCmdWithFallback(cmd, dispCmd, target, ext);

        if (res.stoppedByUser) {
            compiledOk = false;
            lastRunExitCode = -1;
            status("STOPPED", MUTED);
            return false;
        }
        if ("java".equals(ext) && res.exitCode != 0 && looksLikeMissingTool(res)) {
            Boolean embedded = runEmbeddedJavac(target);
            if (embedded != null) return embedded;
        }
        if (res.exitCode == 0) {
            compiledOk = true;
            if (activeTab != null) activeTab.compiledOk = true;
            lastCompiledStamp = System.currentTimeMillis();
            lastErrorOutput = "";
            lastRunExitCode = 0;
            status("Compiled", OK);
            terminal.showIdeErrorActions(false, 0);
            return true;
        }
        compiledOk = false;
        if (activeTab != null) activeTab.compiledOk = false;
        lastRunExitCode = res.exitCode;
        String msg = !res.stderr.trim().isEmpty() ? res.stderr.trim() : res.combined.trim();
        lastErrorOutput = msg.isEmpty() ? ("Compiler exited with code " + res.exitCode) : msg;
        if (activeTab != null) activeTab.lastErrorOutput = lastErrorOutput;
        if (looksLikeMissingTool(res)) {
            status("TOOL MISSING", WARN);
            logWarn("[warn] Compiler not found (" + cmd.get(0) + "): install it and ensure it is on PATH.");
        } else {
            status("Compile failed", ERR);
        }
        if (showErrorBar) terminal.showIdeErrorActions(true, res.exitCode);
        return false;
    }

    private File resolveHtmlTarget(File target, String ext) {
        if ("html".equals(ext) || "htm".equals(ext)) return target;
        File dir = target.getParentFile();
        if (dir == null) return null;
        File index = new File(dir, "index.html");
        if (index.isFile()) return index;
        for (IdeTab t : tabs) {
            if ("html".equals(extOf(t.filename)) || "htm".equals(extOf(t.filename))) {
                return t.diskFile != null ? t.diskFile : new File(dir, t.filename);
            }
        }
        File[] htmls = dir.listFiles((d, n) -> {
            String l = n.toLowerCase(Locale.ROOT);
            return l.endsWith(".html") || l.endsWith(".htm");
        });
        return (htmls != null && htmls.length > 0) ? htmls[0] : null;
    }

    private void runTargetFile(File target) {
        int rc = runTargetFileSync(target, true);
        if (rc != 0 && !runStopRequested && !autoFixRunning && autoFixOnError && debugBrain != null) {
            triggerAutoFix(true);
        }
    }

    int runTargetFileSync(File target, boolean allowErrorBar) {
        flushDirtyTabsInDir(target.getParentFile());
        String ext = extOf(target.getName());
        if ("html".equals(ext) || "htm".equals(ext) || "css".equals(ext)) {
            clearConsolePreserveErrors(false);
            File htmlFile = resolveHtmlTarget(target, ext);
            if (htmlFile == null || !htmlFile.isFile()) {
                status("SAVED", OK);
                appendConsole("[saved: " + target.getAbsolutePath() + " \u2014 open or create an .html file to preview in browser]\n", MUTED);
                return 0;
            }
            try {
                if (Desktop.isDesktopSupported()) Desktop.getDesktop().browse(htmlFile.toURI());
                status("OPENED IN BROWSER", OK);
                appendConsole("[opened in default browser: " + htmlFile.getAbsolutePath() + "]\n", OK);
                lastErrorOutput = "";
                terminal.showIdeErrorActions(false, 0);
                return 0;
            } catch (Throwable ex) {
                lastErrorOutput = String.valueOf(ex.getMessage());
                status("OPEN FAILED", ERR);
                appendConsole("Failed to open HTML: " + lastErrorOutput + "\n", ERR);
                return 1;
            }
        }

        if (isCompiledExt(ext)) {
            boolean needsCompile = !compiledOk;
            if ("java".equals(ext)) {
                String mainCls = detectJavaMainClass(target);
                File clsFile = new File(target.getParentFile(), mainCls + ".class");
                if (!clsFile.isFile() || clsFile.lastModified() < target.lastModified()) {
                    needsCompile = true;
                } else {
                    for (File src : collectJavaSources(target.getParentFile())) {
                        File sCls = new File(target.getParentFile(), baseName(src.getName()) + ".class");
                        if (!sCls.isFile() || sCls.lastModified() < src.lastModified()) {
                            needsCompile = true;
                            break;
                        }
                    }
                }
            } else if ("c".equals(ext) || "cpp".equals(ext) || "cc".equals(ext) || "rs".equals(ext)) {
                File exe = new File(target.getParentFile(), baseName(target.getName()) + (isWindows() ? ".exe" : ""));
                if (!exe.isFile() || exe.lastModified() < target.lastModified()) needsCompile = true;
            } else if ("cs".equals(ext)) {
                File exe = new File(target.getParentFile(), baseName(target.getName()) + ".exe");
                if (!exe.isFile() || exe.lastModified() < target.lastModified()) needsCompile = true;
            } else if ("kt".equals(ext)) {
                File jar = new File(target.getParentFile(), baseName(target.getName()) + ".jar");
                if (!jar.isFile() || jar.lastModified() < target.lastModified()) needsCompile = true;
            } else if ("go".equals(ext)) {
                needsCompile = false;
            }
            if (needsCompile && !runCompileStep(target, allowErrorBar)) {
                return lastRunExitCode != 0 ? lastRunExitCode : 1;
            }
            if (!needsCompile) clearConsolePreserveErrors(false);
        } else {
            clearConsolePreserveErrors(false);
        }

        List<String> cmd = buildRunCmd(target, ext);
        if (cmd == null) {
            appendConsole("No runtime configured for ." + ext + " files.\n", ERR);
            status("UNSUPPORTED", ERR);
            return 1;
        }

        String dispCmd = String.join(" ", cmd);
        lastRunCmdDisplay = dispCmd;
        status("RUNNING", Theme.ACCENT);

        TerminalRunner.ExecResult res = executeCmdWithFallback(cmd, dispCmd, target, ext);
        if (res.stoppedByUser) {
            lastRunExitCode = -1;
            status("STOPPED", MUTED);
            return 0;
        }
        lastRunExitCode = res.exitCode;
        if (res.exitCode == 0) {
            lastErrorOutput = "";
            if (activeTab != null) activeTab.lastErrorOutput = "";
            status("READY", OK);
            terminal.showIdeErrorActions(false, 0);
        } else {
            String msg = !res.stderr.trim().isEmpty() ? res.stderr.trim() : res.combined.trim();
            lastErrorOutput = msg.isEmpty() ? ("Process exited with code " + res.exitCode) : msg;
            if (activeTab != null) activeTab.lastErrorOutput = lastErrorOutput;
            if (looksLikeMissingTool(res)) {
                status("TOOL MISSING", WARN);
                logWarn("[warn] Runtime not found (" + cmd.get(0) + "): install it and ensure it is on PATH.");
            } else {
                status("EXIT " + res.exitCode, ERR);
            }
            if (allowErrorBar) terminal.showIdeErrorActions(true, res.exitCode);
        }
        return res.exitCode;
    }

    private TerminalRunner.ExecResult executeCmdWithFallback(List<String> cmd, String dispCmd, File target, String ext) {
        File runDir = target.getParentFile();
        terminal.setWorkingDirectory(runDir != null ? runDir : Brain.workspaceDir());
        Runnable onStart = () -> {
            runBtn.setText("Stop");
            runBtn.setVariant(IdePill.DANGER);
        };
        Runnable onEnd = () -> {
            if (!autoFixRunning) {
                runBtn.setText("Run");
                runBtn.setVariant(IdePill.PRIMARY);
            }
        };
        TerminalRunner.ExecResult res = terminal.executeProcessSync(
                cmd, dispCmd, runDir, () -> runStopRequested, onStart, onEnd);
        if (res.exitCode != 0 && !res.stoppedByUser && looksLikeMissingTool(res)) {
            if ("py".equals(ext) && "python".equals(cmd.get(0))) {
                List<String> alt = new ArrayList<>(cmd);
                alt.set(0, "py");
                return terminal.executeProcessSync(alt, String.join(" ", alt), runDir,
                        () -> runStopRequested, onStart, onEnd);
            }
            if (isWindows() && "npx".equals(cmd.get(0))) {
                List<String> alt = new ArrayList<>(cmd);
                alt.set(0, "npx.cmd");
                return terminal.executeProcessSync(alt, String.join(" ", alt), runDir,
                        () -> runStopRequested, onStart, onEnd);
            }
        }
        return res;
    }

    private static boolean looksLikeMissingTool(TerminalRunner.ExecResult res) {
        if (res == null || res.stderr == null) return false;
        String m = res.stderr.toLowerCase(Locale.ROOT);
        return m.contains("cannot run program") || m.contains("error=2") || m.contains("no such file or directory")
                || m.contains("the system cannot find the file specified");
    }

    private static List<String> buildCompileCmd(File target, String ext) {
        String p = target.getAbsolutePath();
        File parent = target.getParentFile();
        String base = baseName(target.getName());
        String exeOut = (parent != null ? new File(parent, base + (isWindows() ? ".exe" : "")) : new File(base + ".exe")).getAbsolutePath();
        switch (ext) {
            case "java": {
                List<String> cmd = new ArrayList<>();
                cmd.add(findJdkTool("javac"));
                cmd.add("-encoding");
                cmd.add("UTF-8");
                List<File> srcs = collectJavaSources(parent);
                if (srcs.isEmpty()) cmd.add(p);
                else for (File f : srcs) cmd.add(f.getAbsolutePath());
                return cmd;
            }
            case "c":
                return Arrays.asList("gcc", p, "-o", exeOut);
            case "cpp": case "cc":
                return Arrays.asList("g++", "-std=c++17", p, "-o", exeOut);
            case "rs":
                return Arrays.asList("rustc", p, "-o", exeOut);
            case "go":
                return Arrays.asList("go", "build", "-o", exeOut, p);
            case "cs":
                return Arrays.asList("csc", "/nologo", p);
            case "kt":
                return Arrays.asList("kotlinc", p, "-include-runtime", "-d",
                        (parent != null ? new File(parent, base + ".jar") : new File(base + ".jar")).getAbsolutePath());
            default:
                return null;
        }
    }

    private List<String> buildRunCmd(File target, String ext) {
        String p = target.getAbsolutePath();
        File parent = target.getParentFile();
        String base = baseName(target.getName());
        switch (ext) {
            case "java":
                return Arrays.asList(findJdkTool("java"), "-cp",
                        parent != null ? parent.getAbsolutePath() : ".", detectJavaMainClass(target));
            case "py":
                return Arrays.asList("python", "-u", p);
            case "js": case "mjs": case "cjs":
                return Arrays.asList("node", p);
            case "ts":
                return Arrays.asList("npx", "--yes", "tsx", p);
            case "c": case "cpp": case "cc": case "rs":
                return Collections.singletonList((parent != null
                        ? new File(parent, base + (isWindows() ? ".exe" : ""))
                        : new File(base + (isWindows() ? ".exe" : ""))).getAbsolutePath());
            case "go": {
                File exe = parent != null
                        ? new File(parent, base + (isWindows() ? ".exe" : ""))
                        : new File(base + (isWindows() ? ".exe" : ""));
                if (exe.isFile() && exe.lastModified() >= target.lastModified()) {
                    return Collections.singletonList(exe.getAbsolutePath());
                }
                return Arrays.asList("go", "run", p);
            }
            case "cs":
                return Collections.singletonList((parent != null
                        ? new File(parent, base + ".exe")
                        : new File(base + ".exe")).getAbsolutePath());
            case "kt":
                return Arrays.asList(findJdkTool("java"), "-jar",
                        (parent != null ? new File(parent, base + ".jar") : new File(base + ".jar")).getAbsolutePath());
            case "ps1":
                return Arrays.asList("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", p);
            case "bat": case "cmd":
                return Arrays.asList("cmd", "/c", p);
            case "sh":
                return Arrays.asList("bash", p);
            default:
                return null;
        }
    }

    private static String findJdkTool(String name) {
        String exe = isWindows() ? name + ".exe" : name;
        String jh = System.getProperty("java.home", "");
        if (!jh.isEmpty()) {
            File f = new File(jh, "bin" + File.separator + exe);
            if (f.isFile()) return f.getAbsolutePath();
            File f2 = new File(jh + File.separator + "..", "bin" + File.separator + exe);
            if (f2.isFile()) return f2.getAbsolutePath();
        }
        return name;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    static boolean isCompiledExt(String ext) {
        return ext != null && COMPILED_EXTS.contains(ext.toLowerCase(Locale.ROOT));
    }

    private static String extOf(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private static String baseName(String name) {
        if (name == null) return "Main";
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /* ---------------- UI state & internals ---------------- */

    private void updateHeaderState() {
        String ext = extOf(activeFileName);
        String badge = shortLangBadge(activeLang, ext);
        langPill.setLabel(badge);
        boolean compiled = isCompiledExt(ext) || "java".equalsIgnoreCase(activeLang)
                || "c".equalsIgnoreCase(activeLang) || "cpp".equalsIgnoreCase(activeLang)
                || "csharp".equalsIgnoreCase(activeLang) || "go".equalsIgnoreCase(activeLang)
                || "rust".equalsIgnoreCase(activeLang);
        if (compileBtn.isVisible() != compiled) {
            compileBtn.setVisible(compiled);
            toolsRight.revalidate();
            toolsRight.repaint();
        }
        updateFooterMeta();
    }

    private static String shortLangBadge(String lang, String ext) {
        String l = lang == null ? "" : lang.toLowerCase(Locale.ROOT);
        if ("python".equals(l) || "py".equals(ext)) return "PY";
        if ("javascript".equals(l) || "js".equals(ext)) return "JS";
        if ("typescript".equals(l) || "ts".equals(ext)) return "TS";
        if ("powershell".equals(l) || "ps1".equals(ext)) return "PS1";
        if ("batch".equals(l) || "bat".equals(ext) || "cmd".equals(ext)) return "BAT";
        if (!l.isEmpty()) return l.toUpperCase(Locale.ROOT);
        return ext.isEmpty() ? "TEXT" : ext.toUpperCase(Locale.ROOT);
    }

    private void updateFooterMeta() {
        int lineCount = Math.max(1, code.getDocument().getDefaultRootElement().getElementCount());
        String badge = shortLangBadge(activeLang, extOf(activeFileName));
        footerMetaLbl.setText(lineCount + (lineCount == 1 ? " line" : " lines")
                + " \u00B7 " + badge + " \u00B7 " + editorFontSize + "px \u00B7 UTF-8");
    }

    private void onDocChange() {
        if (updatingDoc || diffMode) return;
        fullCode = getEditorText();
        compiledOk = false;
        if (activeTab != null) {
            activeTab.cleanCode = fullCode;
            activeTab.dirty = true;
            activeTab.compiledOk = false;
        }
        if (highlightTimer != null) highlightTimer.restart();
        SwingUtilities.invokeLater(() -> {
            gutter.revalidate();
            gutter.repaint();
            tabBar.repaint();
            updateFooterMeta();
            if (findBar.isVisible()) findBar.refreshHighlights();
        });
    }

    private void rehighlightAsync() {
        if (updatingDoc || diffMode) return;
        applySyntaxHighlighting(getEditorText(), activeLang);
    }

    private SimpleAttributeSet defaultEditorAttrs() {
        SimpleAttributeSet at = new SimpleAttributeSet();
        StyleConstants.setFontFamily(at, MONO);
        StyleConstants.setFontSize(at, editorFontSize);
        StyleConstants.setForeground(at, TEXT);
        return at;
    }

    private void applySyntaxHighlighting(String text, String lang) {
        applySyntaxToDoc(code.getStyledDocument(), text, lang, activeFileName);
    }

    private void applySyntaxToDoc(StyledDocument doc, String text, String lang, String fileName) {
        if (doc == null || text == null || text.isEmpty()) return;
        final List<SyntaxHighlighter.Span> spans = SyntaxHighlighter.tokenize(text, lang, fileName);
        updatingDoc = true;
        try {
            doc.setCharacterAttributes(0, doc.getLength(), defaultEditorAttrs(), true);
            for (SyntaxHighlighter.Span sp : spans) {
                if (sp.start >= 0 && sp.end <= doc.getLength() && sp.end > sp.start) {
                    doc.setCharacterAttributes(sp.start, sp.end - sp.start, sp.attr, false);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            updatingDoc = false;
        }
    }

    private String getEditorText() {
        try {
            javax.swing.text.Document d = code.getDocument();
            return d.getText(0, d.getLength());
        } catch (Throwable ignored) {
            return fullCode;
        }
    }

    private void showWindow() {
        if (!isVisible()) position();
        setVisible(true);
        if (!splitDividerInit) {
            splitDividerInit = true;
            SwingUtilities.invokeLater(() -> {
                if (split.getHeight() > 0) split.setDividerLocation(0.66);
            });
        }
        toFront();
    }

    private void position() {
        try {
            Rectangle b = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            int x = b.x + (b.width - getWidth()) / 2;
            int y = b.y + (b.height - getHeight()) / 2 - 12;
            setLocation(Math.max(b.x + 12, x), Math.max(b.y + 12, y));
        } catch (Throwable ignored) {}
    }

    private void clearDoc() {
        updatingDoc = true;
        try {
            code.getStyledDocument().remove(0, code.getStyledDocument().getLength());
        } catch (Throwable ignored) {
        } finally {
            updatingDoc = false;
        }
        code.addRows.clear();
        code.delRows.clear();
        code.repaint();
        gutter.repaint();
    }

    private void appendEditorLine(String line, Color fg, boolean withNewline) {
        SimpleAttributeSet at = defaultEditorAttrs();
        StyleConstants.setForeground(at, fg);
        try {
            code.getStyledDocument().insertString(
                    code.getStyledDocument().getLength(),
                    line + (withNewline ? "\n" : ""), at);
        } catch (Throwable ignored) {}
    }

    private void clearConsole() {
        clearConsolePreserveErrors(true);
        status("READY", new Color(0x94A3B8));
    }

    private void clearConsolePreserveErrors(boolean resetLastErr) {
        if (resetLastErr) lastErrorOutput = "";
        terminal.clearOutput(resetLastErr);
    }

    @Override public void logWarn(String msg) {
        if (msg == null || msg.isEmpty()) return;
        appendConsole(msg.endsWith("\n") ? msg : (msg + "\n"), new Color(0xFBBF24));
    }

    private void appendConsole(String text, Color fg) {
        if (text == null || text.isEmpty()) return;
        terminal.appendInfo(text, fg);
    }

    private void stopReveal() {
        if (reveal != null) { reveal.stop(); reveal = null; }
    }

    private static void edt(Runnable r) {
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }

    public static String norm(String s) {
        if (s == null) return "";
        return s.replace("\r\n", "\n").replace('\r', '\n');
    }

    public static String[] splitLines(String s) {
        String[] p = norm(s).split("\n", -1);
        if (p.length > 0 && p[p.length - 1].isEmpty()) {
            String[] q = new String[p.length - 1];
            System.arraycopy(p, 0, q, 0, q.length);
            return q;
        }
        return p;
    }

    static final class DiffOp {
        final char kind;
        final String text;
        DiffOp(char k, String t) { kind = k; text = t; }
    }

    /** Iterative DP LCS line diff; falls back to fast line-hash prefix/suffix diff for huge files. */
    static List<DiffOp> diffLines(String[] a, String[] b) {
        List<DiffOp> ops = new ArrayList<>();
        int n = a.length, m = b.length;
        if ((long) n * m > 2_000_000L) {
            int p = 0;
            while (p < n && p < m && a[p].hashCode() == b[p].hashCode() && a[p].equals(b[p])) p++;
            int s = 0;
            while (s < (n - p) && s < (m - p)
                    && a[n - 1 - s].hashCode() == b[m - 1 - s].hashCode()
                    && a[n - 1 - s].equals(b[m - 1 - s])) s++;
            for (int i = 0; i < p; i++) ops.add(new DiffOp(' ', a[i]));
            for (int i = p; i < n - s; i++) ops.add(new DiffOp('-', a[i]));
            for (int j = p; j < m - s; j++) ops.add(new DiffOp('+', b[j]));
            for (int i = n - s; i < n; i++) ops.add(new DiffOp(' ', a[i]));
            return ops;
        }
        int[][] dp = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                dp[i][j] = a[i].equals(b[j])
                        ? dp[i + 1][j + 1] + 1
                        : Math.max(dp[i + 1][j], dp[i][j + 1]);
            }
        }
        int i = 0, j = 0;
        while (i < n && j < m) {
            if (a[i].equals(b[j])) { ops.add(new DiffOp(' ', a[i])); i++; j++; }
            else if (dp[i + 1][j] >= dp[i][j + 1]) { ops.add(new DiffOp('-', a[i])); i++; }
            else { ops.add(new DiffOp('+', b[j])); j++; }
        }
        while (i < n) ops.add(new DiffOp('-', a[i++]));
        while (j < m) ops.add(new DiffOp('+', b[j++]));
        return ops;
    }

    /* ---------------- custom IDE widgets ---------------- */

    static final class DarkScrollBarUI extends javax.swing.plaf.basic.BasicScrollBarUI {
        private final Color trackBg;
        DarkScrollBarUI(Color trackBg) {
            this.trackBg = trackBg;
        }
        @Override protected void configureScrollBarColors() {
            thumbColor = new Color(148, 163, 184, 56);
            thumbHighlightColor = new Color(139, 92, 246, 140);
            trackColor = trackBg;
        }
        @Override public Dimension getPreferredSize(JComponent c) {
            return (scrollbar != null && scrollbar.getOrientation() == Adjustable.HORIZONTAL)
                    ? new Dimension(super.getPreferredSize(c).width, 8)
                    : new Dimension(8, super.getPreferredSize(c).height);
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
        @Override protected void paintTrack(Graphics g, JComponent c, Rectangle r) {
            g.setColor(trackBg);
            g.fillRect(r.x, r.y, r.width, r.height);
        }
        @Override protected void paintThumb(Graphics g, JComponent c, Rectangle r) {
            if (r.isEmpty() || !scrollbar.isEnabled()) return;
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            boolean hot = isThumbRollover() || isDragging;
            g2.setColor(hot ? new Color(139, 92, 246, 140) : new Color(148, 163, 184, 56));
            int pad = 1;
            int w = Math.max(4, r.width - pad * 2);
            int h = Math.max(4, r.height - pad * 2);
            g2.fill(new RoundRectangle2D.Float(r.x + pad, r.y + pad, w, h, 8f, 8f));
            g2.dispose();
        }
    }

    private final class TabBar extends JPanel {
        private final JPanel strip = new JPanel();
        private final NewTabBtn plusBtn = new NewTabBtn();

        TabBar() {
            super(new BorderLayout());
            setOpaque(true);
            setBackground(new Color(0x090817));
            setPreferredSize(new Dimension(100, 34));
            strip.setOpaque(false);
            strip.setLayout(new BoxLayout(strip, BoxLayout.X_AXIS));
            strip.setBorder(new EmptyBorder(3, 10, 3, 10));
            JScrollPane hScroll = new JScrollPane(strip,
                    ScrollPaneConstants.VERTICAL_SCROLLBAR_NEVER,
                    ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
            hScroll.setBorder(BorderFactory.createEmptyBorder());
            hScroll.setViewportBorder(BorderFactory.createEmptyBorder());
            hScroll.setOpaque(false);
            hScroll.getViewport().setOpaque(false);
            hScroll.getVerticalScrollBar().setUI(new DarkScrollBarUI(new Color(0x090817)));
            hScroll.getHorizontalScrollBar().setUI(new DarkScrollBarUI(new Color(0x090817)));
            add(hScroll, BorderLayout.CENTER);
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setColor(new Color(0x090817));
            g2.fillRect(0, 0, getWidth(), getHeight());
            g2.setColor(new Color(255, 255, 255, 18));
            g2.drawLine(0, getHeight() - 1, getWidth(), getHeight() - 1);
            g2.dispose();
        }

        void rebuild() {
            strip.removeAll();
            for (int i = 0; i < tabs.size(); i++) {
                if (i > 0) strip.add(Box.createHorizontalStrut(4));
                strip.add(new TabChip(tabs.get(i)));
            }
            strip.add(Box.createHorizontalStrut(6));
            strip.add(plusBtn);
            strip.revalidate();
            strip.repaint();
            repaint();
        }

        private Color langDotColor(String lang, String ext) {
            String l = (lang == null ? "" : lang).toLowerCase(Locale.ROOT);
            if ("java".equals(l) || "java".equals(ext)) return new Color(0xF97316);
            if ("python".equals(l) || "py".equals(ext)) return new Color(0xFACC15);
            if ("html".equals(l) || "html".equals(ext) || "htm".equals(ext)) return new Color(0xFB7185);
            if ("css".equals(l) || "css".equals(ext)) return new Color(0x38BDF8);
            if ("javascript".equals(l) || "js".equals(ext)) return new Color(0xFBBF24);
            if ("typescript".equals(l) || "ts".equals(ext)) return new Color(0x60A5FA);
            if ("c".equals(l) || "c".equals(ext) || "cpp".equals(l) || "cpp".equals(ext) || "cc".equals(ext)) return new Color(0xA78BFA);
            if ("go".equals(l) || "go".equals(ext)) return new Color(0x22D3EE);
            if ("rust".equals(l) || "rs".equals(ext)) return new Color(0xF87171);
            if ("csharp".equals(l) || "cs".equals(ext)) return new Color(0xC084FC);
            if ("sql".equals(l) || "sql".equals(ext)) return new Color(0x34D399);
            if ("powershell".equals(l) || "ps1".equals(ext) || "batch".equals(l) || "bat".equals(ext) || "cmd".equals(ext) || "bash".equals(l) || "sh".equals(ext))
                return new Color(0x2DD4BF);
            return new Color(0x94A3B8);
        }

        private final class TabChip extends JComponent {
            private final IdeTab tab;
            private boolean hover = false;
            private boolean closeHover = false;

            TabChip(IdeTab tab) {
                this.tab = tab;
                setOpaque(false);
                setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                setToolTipText(tab.diskFile != null ? tab.diskFile.getAbsolutePath() : tab.filename);
                MouseAdapter ma = new MouseAdapter() {
                    @Override public void mouseEntered(MouseEvent e) {
                        hover = true;
                        closeHover = e.getX() >= getWidth() - 22;
                        repaint();
                    }
                    @Override public void mouseExited(MouseEvent e) {
                        hover = false;
                        closeHover = false;
                        repaint();
                    }
                    @Override public void mouseMoved(MouseEvent e) {
                        boolean ch = e.getX() >= getWidth() - 22;
                        if (ch != closeHover) { closeHover = ch; repaint(); }
                    }
                    @Override public void mousePressed(MouseEvent e) {
                        if (SwingUtilities.isMiddleMouseButton(e)) {
                            closeTab(tab);
                            return;
                        }
                        if (SwingUtilities.isLeftMouseButton(e)) {
                            if (e.getX() >= getWidth() - 22) closeTab(tab);
                            else switchToTab(tab);
                        }
                    }
                };
                addMouseListener(ma);
                addMouseMotionListener(ma);
            }

            @Override public Dimension getPreferredSize() {
                FontMetrics fm = getFontMetrics(Fnt.get(Font.BOLD, 11.5f));
                int tw = fm.stringWidth(tab.filename == null ? "untitled" : tab.filename);
                int w = Math.max(96, Math.min(188, tw + 52));
                return new Dimension(w, 28);
            }
            @Override public Dimension getMaximumSize() { return getPreferredSize(); }

            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                boolean active = (tab == activeTab);
                Color bg = active ? Theme.ELEVATED : (hover ? new Color(0x151927) : HDR_BG);
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 8f, 8f);
                g2.setColor(bg);
                g2.fill(rr);
                g2.setColor(active ? Theme.BORDER_FOCUS : LINE);
                g2.draw(rr);
                if (active) {
                    Shape prev = g2.getClip();
                    g2.setClip(rr);
                    g2.setColor(Theme.ACCENT);
                    g2.fillRect(0, 0, w, 2);
                    g2.setClip(prev);
                }

                // Language color dot
                g2.setColor(langDotColor(tab.language, extOf(tab.filename)));
                g2.fill(new Ellipse2D.Float(9f, h / 2f - 3.5f, 7f, 7f));

                int closeX = w - 17;
                int rightLimit = tab.dirty ? closeX - 13 : closeX - 4;
                Font f = Fnt.get(active ? Font.BOLD : Font.PLAIN, 11.5f);
                g2.setFont(f);
                FontMetrics fm = g2.getFontMetrics();
                String name = tab.filename == null ? "untitled" : tab.filename;
                int textX = 21;
                int avail = Math.max(12, rightLimit - textX);
                String drawn = name;
                if (fm.stringWidth(drawn) > avail) {
                    while (drawn.length() > 1 && fm.stringWidth(drawn + "\u2026") > avail) {
                        drawn = drawn.substring(0, drawn.length() - 1);
                    }
                    drawn = drawn + "\u2026";
                }
                g2.setColor(active ? TEXT : MUTED);
                Shape prevClip = g2.getClip();
                g2.setClip(new Rectangle(textX, 0, avail, h));
                g2.drawString(drawn, textX, (h + fm.getAscent() - fm.getDescent()) / 2);
                g2.setClip(prevClip);

                if (tab.dirty) {
                    g2.setColor(Theme.ACCENT);
                    g2.fill(new Ellipse2D.Float(closeX - 10f, h / 2f - 3f, 6f, 6f));
                }

                // Tab close '×'
                if (active || hover || closeHover) {
                    if (closeHover) {
                        g2.setColor(new Color(244, 63, 94, 48));
                        g2.fill(new Ellipse2D.Float(closeX - 2f, h / 2f - 7f, 14f, 14f));
                        g2.setColor(new Color(0xFDA4AF));
                    } else {
                        g2.setColor(MUTED);
                    }
                    g2.setStroke(new BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    float cx = closeX + 5f, cy = h / 2f;
                    g2.draw(new Line2D.Float(cx - 2.7f, cy - 2.7f, cx + 2.7f, cy + 2.7f));
                    g2.draw(new Line2D.Float(cx + 2.7f, cy - 2.7f, cx - 2.7f, cy + 2.7f));
                }
                g2.dispose();
            }
        }

        private final class NewTabBtn extends JComponent {
            private boolean hover = false;
            NewTabBtn() {
                setOpaque(false);
                setPreferredSize(new Dimension(26, 26));
                setMaximumSize(new Dimension(26, 26));
                setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                setToolTipText("New Blank Tab (Ctrl+N)");
                addMouseListener(new MouseAdapter() {
                    @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                    @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
                    @Override public void mousePressed(MouseEvent e) {
                        if (SwingUtilities.isLeftMouseButton(e)) newBlankTabAction();
                    }
                });
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(1f, 1f, w - 2f, h - 2f, 8f, 8f);
                g2.setColor(new Color(255, 255, 255, hover ? 26 : 12));
                g2.fill(rr);
                g2.setColor(new Color(255, 255, 255, hover ? 56 : 24));
                g2.draw(rr);
                g2.setColor(hover ? TEXT : MUTED);
                g2.setStroke(new BasicStroke(1.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                float cx = w / 2f, cy = h / 2f;
                g2.draw(new Line2D.Float(cx - 4f, cy, cx + 4f, cy));
                g2.draw(new Line2D.Float(cx, cy - 4f, cx, cy + 4f));
                g2.dispose();
            }
        }
    }

    private final class FindBar extends JPanel {
        private final JTextField queryField = new JTextField();
        private final JLabel countLbl = new JLabel("0 / 0");
        private final List<int[]> matches = new ArrayList<>();
        private final List<Object> findTags = new ArrayList<>();
        private int activeIdx = -1;

        FindBar() {
            super(new BorderLayout(6, 0));
            setOpaque(false);
            setBorder(new EmptyBorder(5, 10, 5, 8));

            queryField.setOpaque(false);
            queryField.setBorder(new EmptyBorder(2, 4, 2, 4));
            queryField.setForeground(TEXT);
            queryField.setCaretColor(Theme.ACCENT);
            queryField.setSelectionColor(new Color(0x283A63));
            queryField.setSelectedTextColor(TEXT);
            queryField.setFont(new Font(MONO, Font.PLAIN, 12));
            queryField.setToolTipText("Find in active tab (Enter = Next, Shift+Enter = Prev, Esc = Close)");
            queryField.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
                @Override public void insertUpdate(javax.swing.event.DocumentEvent e) { activeIdx = 0; refreshHighlights(); }
                @Override public void removeUpdate(javax.swing.event.DocumentEvent e) { activeIdx = 0; refreshHighlights(); }
                @Override public void changedUpdate(javax.swing.event.DocumentEvent e) {}
            });
            queryField.addKeyListener(new KeyAdapter() {
                @Override public void keyPressed(KeyEvent e) {
                    if (e.getKeyCode() == KeyEvent.VK_ESCAPE) {
                        e.consume();
                        closeBar();
                    } else if (e.getKeyCode() == KeyEvent.VK_ENTER) {
                        e.consume();
                        stepMatch(e.isShiftDown() ? -1 : 1);
                    }
                }
            });

            countLbl.setFont(new Font(MONO, Font.PLAIN, 11));
            countLbl.setForeground(MUTED);

            JPanel rightControls = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
            rightControls.setOpaque(false);
            rightControls.add(countLbl);
            rightControls.add(makeMiniBtn("\u2039", "Previous match", () -> stepMatch(-1)));
            rightControls.add(makeMiniBtn("\u203A", "Next match", () -> stepMatch(1)));
            rightControls.add(makeMiniBtn("\u00D7", "Close Find (Esc)", this::closeBar));

            add(queryField, BorderLayout.CENTER);
            add(rightControls, BorderLayout.EAST);
        }

        private JComponent makeMiniBtn(String glyph, String tip, Runnable onClick) {
            JComponent btn = new JComponent() {
                private boolean hover = false;
                {
                    setPreferredSize(new Dimension(22, 22));
                    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                    setToolTipText(tip);
                    addMouseListener(new MouseAdapter() {
                        @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                        @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
                        @Override public void mousePressed(MouseEvent e) {
                            if (SwingUtilities.isLeftMouseButton(e)) onClick.run();
                        }
                    });
                }
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                    int w = getWidth(), h = getHeight();
                    if (hover) {
                        g2.setColor(new Color(255, 255, 255, 24));
                        g2.fill(new RoundRectangle2D.Float(0, 0, w, h, 7f, 7f));
                    }
                    g2.setFont(Fnt.get(Font.BOLD, 13f));
                    FontMetrics fm = g2.getFontMetrics();
                    g2.setColor(hover ? TEXT : MUTED);
                    g2.drawString(glyph, (w - fm.stringWidth(glyph)) / 2, (h + fm.getAscent() - fm.getDescent()) / 2);
                    g2.dispose();
                }
            };
            return btn;
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 12f, 12f);
            g2.setColor(new Color(13, 12, 29, 242));
            g2.fill(rr);
            g2.setColor(new Color(56, 189, 248, 96));
            g2.draw(rr);
            g2.dispose();
        }

        void openWithSelection() {
            String sel = code.getSelectedText();
            if (sel != null && !sel.isEmpty() && !sel.contains("\n") && sel.length() <= 64) {
                queryField.setText(sel);
            }
            setVisible(true);
            refreshHighlights();
            queryField.requestFocusInWindow();
            queryField.selectAll();
        }

        void closeBar() {
            clearHighlights();
            matches.clear();
            activeIdx = -1;
            countLbl.setText("0 / 0");
            setVisible(false);
            code.requestFocusInWindow();
        }

        private void clearHighlights() {
            javax.swing.text.Highlighter hl = code.getHighlighter();
            for (Object tag : findTags) {
                try { hl.removeHighlight(tag); } catch (Throwable ignored) {}
            }
            findTags.clear();
        }

        void refreshHighlights() {
            clearHighlights();
            matches.clear();
            String q = queryField.getText();
            if (q == null || q.isEmpty()) {
                activeIdx = -1;
                countLbl.setText("0 / 0");
                return;
            }
            String text = getEditorText();
            String textLo = text.toLowerCase(Locale.ROOT);
            String qLo = q.toLowerCase(Locale.ROOT);
            int idx = 0;
            while ((idx = textLo.indexOf(qLo, idx)) >= 0) {
                matches.add(new int[]{idx, idx + q.length()});
                idx += Math.max(1, q.length());
            }
            if (matches.isEmpty()) {
                activeIdx = -1;
                countLbl.setText("0 / 0");
                return;
            }
            if (activeIdx < 0 || activeIdx >= matches.size()) activeIdx = 0;
            paintMatches();
        }

        private void paintMatches() {
            clearHighlights();
            javax.swing.text.Highlighter hl = code.getHighlighter();
            javax.swing.text.Highlighter.HighlightPainter dimPainter =
                    new javax.swing.text.DefaultHighlighter.DefaultHighlightPainter(new Color(56, 189, 248, 65));
            javax.swing.text.Highlighter.HighlightPainter curPainter =
                    new javax.swing.text.DefaultHighlighter.DefaultHighlightPainter(new Color(139, 92, 246, 120));
            for (int i = 0; i < matches.size(); i++) {
                int[] m = matches.get(i);
                try {
                    findTags.add(hl.addHighlight(m[0], m[1], i == activeIdx ? curPainter : dimPainter));
                } catch (Throwable ignored) {}
            }
            countLbl.setText((activeIdx + 1) + " / " + matches.size());
        }

        private void stepMatch(int dir) {
            if (matches.isEmpty()) {
                refreshHighlights();
                if (matches.isEmpty()) return;
            }
            activeIdx = (activeIdx + dir + matches.size()) % matches.size();
            paintMatches();
            int[] m = matches.get(activeIdx);
            try {
                Rectangle2D r = code.modelToView2D(m[0]);
                if (r != null) {
                    code.scrollRectToVisible(new Rectangle(
                            Math.max(0, (int) r.getX() - 40),
                            Math.max(0, (int) r.getY() - 48),
                            120, 120));
                }
                code.setCaretPosition(m[0]);
            } catch (Throwable ignored) {}
        }
    }

    private final class LineNumberGutter extends JComponent {
        LineNumberGutter() {
            setOpaque(true);
            setBackground(GUT_BG);
        }

        @Override public Dimension getPreferredSize() {
            int lines = Math.max(1, code.getDocument().getDefaultRootElement().getElementCount());
            int digits = Math.max(2, String.valueOf(lines).length());
            int gSize = Math.max(9, editorFontSize - 1);
            FontMetrics fm = getFontMetrics(new Font(MONO, Font.PLAIN, gSize));
            int cw = Math.max(7, fm.charWidth('0'));
            return new Dimension(digits * cw + (diffMode ? 38 : 26), Math.max(100, code.getHeight()));
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            g2.setColor(GUT_BG);
            g2.fillRect(0, 0, w, h);
            g2.setColor(new Color(255, 255, 255, 14));
            g2.drawLine(w - 1, 0, w - 1, h);

            int gSize = Math.max(9, editorFontSize - 1);
            FontMetrics edFm = g2.getFontMetrics(new Font(MONO, Font.PLAIN, editorFontSize));
            int edAscent = edFm.getAscent();
            g2.setFont(new Font(MONO, Font.PLAIN, gSize));
            FontMetrics fm = g2.getFontMetrics();
            javax.swing.text.Element root = code.getDocument().getDefaultRootElement();
            int count = root.getElementCount();
            Rectangle clip = g2.getClipBounds();
            int lineNum = 0;
            for (int i = 0; i < count; i++) {
                char kind = (diffMode && i < code.rowKinds.size()) ? code.rowKinds.get(i) : ' ';
                if (kind != '-') lineNum++;
                try {
                    Rectangle2D r = code.modelToView2D(root.getElement(i).getStartOffset());
                    if (r == null) continue;
                    int y = (int) Math.round(r.getY());
                    int lh = (int) Math.round(r.getHeight());
                    if (clip != null && (y + lh < clip.y || y > clip.y + clip.height)) continue;
                    if (kind == '+') {
                        g2.setColor(ADD_BG);
                        g2.fillRect(0, y, w - 1, Math.max(1, lh));
                        g2.setColor(new Color(0x22C55E));
                        g2.drawString("+", 7, y + edAscent + 1);
                    } else if (kind == '-') {
                        g2.setColor(DEL_BG);
                        g2.fillRect(0, y, w - 1, Math.max(1, lh));
                        g2.setColor(new Color(0xEF4444));
                        g2.drawString("-", 7, y + edAscent + 1);
                    }
                    if (kind != '-') {
                        String num = String.valueOf(lineNum);
                        g2.setColor(kind == '+' ? new Color(0x86EFAC) : new Color(0x475569));
                        g2.drawString(num, w - 14 - fm.stringWidth(num), y + edAscent + 1);
                    }
                } catch (Throwable ignored) {}
            }
            g2.dispose();
        }
    }

    private static final class LangPill extends JComponent {
        private String text;
        LangPill(String text) {
            this.text = text;
            setOpaque(false);
        }
        void setLabel(String t) {
            this.text = t == null || t.isEmpty() ? "TEXT" : t;
            revalidate();
            repaint();
        }
        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(Fnt.get(Font.BOLD, 10f));
            return new Dimension(Math.max(42, fm.stringWidth(text) + 16), 22);
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 12f, 12f);
            g2.setColor(Theme.alpha(Theme.ACCENT, 0.14));
            g2.fill(rr);
            g2.setColor(Theme.alpha(Theme.ACCENT, 0.36));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(rr);
            g2.setFont(Fnt.get(Font.BOLD, 10f));
            g2.setColor(Theme.ACCENT);
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(text, (w - fm.stringWidth(text)) / 2, (h + fm.getAscent() - fm.getDescent()) / 2);
            g2.dispose();
        }
    }

    private static final class StatusPill extends JComponent {
        private String text;
        private Color accent;
        StatusPill(String text, Color accent) {
            this.text = cleanLabel(text);
            this.accent = accent == null ? MUTED : accent;
            setOpaque(false);
        }
        void setState(String t, Color c) {
            this.text = cleanLabel(t);
            this.accent = c == null ? MUTED : c;
            revalidate();
            repaint();
        }
        private static String cleanLabel(String s) {
            if (s == null) return "READY";
            String t = s.trim();
            if (t.startsWith("\u25CF")) t = t.substring(1).trim();
            return t.isEmpty() ? "READY" : t;
        }
        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(Fnt.get(Font.BOLD, 10f));
            return new Dimension(Math.min(340, Math.max(66, fm.stringWidth(text) + 26)), 20);
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);
            g2.setColor(Theme.alpha(accent, 0.14));
            g2.fill(rr);
            g2.setColor(Theme.alpha(accent, 0.38));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(rr);

            float dotY = (h - 6f) / 2f;
            g2.setColor(Theme.alpha(accent, 0.35));
            g2.fill(new Ellipse2D.Float(7f, dotY - 1f, 8f, 8f));
            g2.setColor(accent);
            g2.fill(new Ellipse2D.Float(8f, dotY, 6f, 6f));

            g2.setFont(Fnt.get(Font.BOLD, 10f));
            g2.setColor(accent == MUTED ? TEXT : accent);
            FontMetrics fm = g2.getFontMetrics();
            String draw = text;
            int maxW = w - 24;
            if (fm.stringWidth(draw) > maxW) {
                while (draw.length() > 3 && fm.stringWidth(draw + "\u2026") > maxW) {
                    draw = draw.substring(0, draw.length() - 1);
                }
                draw += "\u2026";
            }
            g2.drawString(draw, 18, (h + fm.getAscent() - fm.getDescent()) / 2);
            g2.dispose();
        }
    }

    static final Icon CLIP_ICON = new Icon() {
        @Override public int getIconWidth() { return 12; }
        @Override public int getIconHeight() { return 12; }
        @Override public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(g.getColor());
            g2.setStroke(new BasicStroke(1.25f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.draw(new RoundRectangle2D.Float(x + 2.5f, y + 2.2f, 7f, 8.8f, 2f, 2f));
            g2.draw(new RoundRectangle2D.Float(x + 4.3f, y + 1f, 3.4f, 1.8f, 1f, 1f));
            g2.dispose();
        }
    };

    static final Icon CHECK_ICON = new Icon() {
        @Override public int getIconWidth() { return 12; }
        @Override public int getIconHeight() { return 12; }
        @Override public void paintIcon(Component c, Graphics g, int x, int y) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setColor(g.getColor());
            g2.setStroke(new BasicStroke(1.75f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            java.awt.geom.Path2D path = new java.awt.geom.Path2D.Float();
            path.moveTo(x + 1.8f, y + 6.4f);
            path.lineTo(x + 4.7f, y + 9.2f);
            path.lineTo(x + 10.2f, y + 2.8f);
            g2.draw(path);
            g2.dispose();
        }
    };

    static final class IdePill extends JButton {
        static final int GLASS = 0, CYAN = 1, PRIMARY = 2, VIOLET = 3, SUCCESS = 4, DANGER = 5, SUBTLE = 6;
        private int variant;
        private boolean hover = false;
        private Icon customIcon;

        IdePill(String text, int variant) {
            super(text);
            this.variant = variant;
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setFont(Fnt.get(Font.BOLD, variant == SUBTLE ? 10f : 11f));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            });
        }

        void setVariant(int v) {
            this.variant = v;
            repaint();
        }

        void setCustomIcon(Icon icon) {
            this.customIcon = icon;
            revalidate();
            repaint();
        }

        @Override public Dimension getPreferredSize() {
            FontMetrics fm = getFontMetrics(getFont());
            int padX = variant == SUBTLE ? 16 : 22;
            int iconSpan = customIcon != null ? (customIcon.getIconWidth() + 5) : 0;
            int h = variant == SUBTLE ? 22 : 28;
            return new Dimension(fm.stringWidth(getText()) + iconSpan + padX, h);
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            float arc = variant == SUBTLE ? 12f : 16f;
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, arc, arc);
            Color border = new Color(255, 255, 255, hover ? 72 : 30);
            Color fg = TEXT;

            switch (variant) {
                case PRIMARY: {
                    Color c1 = hover ? Theme.ACCENT_BLUE : Theme.CTA_START;
                    Color c2 = hover ? Theme.ACCENT_INDIGO : Theme.CTA_END;
                    g2.setPaint(new LinearGradientPaint(0, 0, w, h, new float[]{0f, 1f}, new Color[]{c1, c2}));
                    g2.fill(rr);
                    border = hover ? Theme.BORDER_FOCUS : Theme.alpha(Theme.ACTIVE_TINT, 0.28);
                    fg = Theme.CTA_TEXT;
                    break;
                }
                case CYAN:
                    g2.setColor(Theme.alpha(Theme.ACCENT, hover ? 0.24 : 0.13));
                    g2.fill(rr);
                    border = Theme.alpha(Theme.ACCENT, hover ? 0.65 : 0.40);
                    fg = Theme.ACTIVE_TINT;
                    break;
                case VIOLET:
                    g2.setColor(Theme.alpha(Theme.ACCENT_INDIGO, hover ? 0.25 : 0.14));
                    g2.fill(rr);
                    border = Theme.alpha(Theme.ACCENT_INDIGO, hover ? 0.68 : 0.42);
                    fg = Theme.mix(Theme.ACCENT_INDIGO, Color.WHITE, 0.55f);
                    break;
                case SUCCESS:
                    g2.setColor(Theme.alpha(OK, 0.22));
                    g2.fill(rr);
                    border = Theme.alpha(OK, 0.72);
                    fg = new Color(0xA7F3D0);
                    break;
                case DANGER:
                    g2.setColor(Theme.alpha(ERR, hover ? 0.34 : 0.20));
                    g2.fill(rr);
                    border = Theme.alpha(ERR, hover ? 0.80 : 0.55);
                    fg = new Color(0xFFE4E6);
                    break;
                case SUBTLE:
                    g2.setColor(hover ? Theme.ELEVATED : Theme.SURFACE);
                    g2.fill(rr);
                    border = hover ? Theme.BORDER_HOVER : LINE;
                    fg = hover ? TEXT : MUTED;
                    break;
                default:
                    g2.setColor(hover ? Theme.BORDER : Theme.ELEVATED);
                    g2.fill(rr);
                    border = hover ? Theme.BORDER_HOVER : LINE;
                    fg = Theme.BTN_SEC_TEXT;
                    break;
            }
            g2.setColor(border);
            g2.setStroke(new BasicStroke(1f));
            g2.draw(rr);
            g2.setFont(getFont());
            g2.setColor(fg);
            FontMetrics fm = g2.getFontMetrics();
            String label = getText();
            int tw = fm.stringWidth(label);
            int iconW = customIcon != null ? customIcon.getIconWidth() : 0;
            int gap = (customIcon != null && !label.isEmpty()) ? 5 : 0;
            int totalW = iconW + gap + tw;
            int sx = (w - totalW) / 2;
            if (customIcon != null) {
                int iy = (h - customIcon.getIconHeight()) / 2;
                customIcon.paintIcon(this, g2, sx, iy);
                sx += iconW + gap;
            }
            g2.drawString(label, sx, (h + fm.getAscent() - fm.getDescent()) / 2);
            g2.dispose();
        }
    }

    static final class CloseCircleBtn extends JButton {
        private boolean hover = false;
        CloseCircleBtn() {
            setOpaque(false);
            setContentAreaFilled(false);
            setBorderPainted(false);
            setFocusPainted(false);
            setPreferredSize(new Dimension(28, 28));
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            addMouseListener(new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) { hover = false; repaint(); }
            });
        }
        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            g2.setColor(hover ? Theme.alpha(ERR, 0.28) : new Color(255, 255, 255, 10));
            g2.fill(new Ellipse2D.Float(1, 1, w - 2, h - 2));
            g2.setColor(hover ? Theme.alpha(ERR, 0.65) : new Color(255, 255, 255, 24));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(new Ellipse2D.Float(1, 1, w - 2, h - 2));
            g2.setColor(hover ? new Color(0xFFE4E6) : MUTED);
            g2.setStroke(new BasicStroke(1.4f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            float cx = w / 2f, cy = h / 2f;
            g2.draw(new Line2D.Float(cx - 4, cy - 4, cx + 4, cy + 4));
            g2.draw(new Line2D.Float(cx + 4, cy - 4, cx - 4, cy + 4));
            g2.dispose();
        }
    }

    /** Zero-dependency Tokyo-Night / Proton tokenizer for Java, C/C++, C#, Go, Rust, JS/TS, Python, SQL, HTML, CSS, JSON & Batch/Shell. */
    private static final class SyntaxHighlighter {
        static final javax.swing.text.AttributeSet DEFAULT_ATTR = attr(0xE2E8F0, false);
        private static final javax.swing.text.AttributeSet KW_ATTR = attr(0xC084FC, false);
        private static final javax.swing.text.AttributeSet TYPE_ATTR = attr(0x38BDF8, false);
        private static final javax.swing.text.AttributeSet STR_ATTR = attr(0x34D399, false);
        private static final javax.swing.text.AttributeSet NUM_ATTR = attr(0xF59E0B, false);
        private static final javax.swing.text.AttributeSet CMT_ATTR = attr(0x64748B, true);
        private static final javax.swing.text.AttributeSet PUNCT_ATTR = attr(0x94A3B8, false);

        private static final Set<String> JAVA_JS_KW = Set.of(
                "abstract", "assert", "async", "await", "auto", "break", "case", "catch", "chan",
                "class", "const", "constexpr", "continue", "crate", "debugger", "default", "defer",
                "delete", "do", "else", "enum", "export", "extends", "extern", "fallthrough", "final",
                "finally", "fn", "for", "from", "func", "function", "go", "goto", "if", "impl",
                "implements", "import", "in", "inline", "instanceof", "interface", "let", "loop",
                "match", "mod", "module", "mut", "namespace", "native", "new", "noexcept", "of",
                "operator", "override", "package", "private", "protected", "pub", "public", "range",
                "readonly", "record", "ref", "register", "return", "sealed", "select", "sizeof",
                "static", "strictfp", "struct", "switch", "synchronized", "template", "throw",
                "throws", "trait", "transient", "try", "type", "typedef", "typename", "typeof",
                "union", "unsafe", "use", "using", "var", "virtual", "void", "volatile", "where",
                "while", "with", "yield");
        private static final Set<String> JAVA_JS_TYPES = Set.of(
                "bool", "boolean", "byte", "char", "double", "error", "f32", "f64", "float",
                "float32", "float64", "i8", "i16", "i32", "i64", "int", "int8_t", "int16_t",
                "int32_t", "int64_t", "isize", "long", "rune", "short", "size_t", "str", "string",
                "u8", "u16", "u32", "u64", "uint", "uint8_t", "uint16_t", "uint32_t", "uint64_t",
                "unsigned", "usize", "number", "any", "unknown", "never", "object",
                "String", "Integer", "Long", "Double", "Boolean", "Object", "List", "Map", "Set",
                "ArrayList", "HashMap", "HashSet", "System", "Math", "Arrays", "Collections",
                "Optional", "Stream", "Future", "Task", "Console", "Vec", "Option", "Result",
                "Some", "None", "Ok", "Err", "window", "document", "console", "Promise", "Array",
                "JSON", "fetch", "fmt", "std", "cout", "cin", "cerr", "endl", "vector", "println");
        private static final Set<String> JAVA_JS_CONST = Set.of(
                "true", "false", "null", "nil", "nullptr", "undefined", "NaN", "Infinity",
                "this", "super", "self", "Self", "iota");
        private static final Set<String> PY_KW = Set.of(
                "and", "as", "assert", "async", "await", "break", "case", "class", "continue",
                "def", "del", "elif", "else", "except", "finally", "for", "from", "global",
                "if", "import", "in", "is", "lambda", "match", "nonlocal", "not", "or", "pass",
                "raise", "return", "try", "while", "with", "yield");
        private static final Set<String> PY_BUILTINS = Set.of(
                "print", "len", "range", "str", "int", "float", "bool", "list", "dict", "set",
                "tuple", "open", "enumerate", "zip", "map", "filter", "sum", "min", "max",
                "abs", "round", "sorted", "reversed", "isinstance", "type", "self", "cls", "super",
                "Exception", "ValueError", "TypeError", "RuntimeError");
        private static final Set<String> PY_CONST = Set.of("True", "False", "None");
        private static final Set<String> SH_KW = Set.of(
                "if", "then", "else", "elif", "fi", "for", "do", "done", "while", "until", "case",
                "esac", "in", "function", "return", "export", "local", "echo", "printf", "exit",
                "param", "foreach", "switch", "try", "catch", "finally", "throw", "set", "cd", "ls");
        private static final Set<String> SQL_KW = Set.of(
                "SELECT", "FROM", "WHERE", "JOIN", "INNER", "LEFT", "RIGHT", "OUTER", "FULL", "CROSS",
                "ON", "GROUP", "BY", "ORDER", "ASC", "DESC", "HAVING", "INSERT", "INTO", "VALUES",
                "UPDATE", "SET", "DELETE", "CREATE", "TABLE", "DROP", "ALTER", "ADD", "INDEX", "VIEW",
                "DATABASE", "SCHEMA", "IF", "EXISTS", "AS", "AND", "OR", "NOT", "IS", "IN", "LIKE",
                "ILIKE", "BETWEEN", "UNION", "ALL", "DISTINCT", "LIMIT", "OFFSET", "PRIMARY", "KEY",
                "FOREIGN", "REFERENCES", "UNIQUE", "CHECK", "DEFAULT", "CONSTRAINT", "CASE", "WHEN",
                "THEN", "ELSE", "END", "BEGIN", "COMMIT", "ROLLBACK", "TRANSACTION", "RETURNING", "WITH");
        private static final Set<String> SQL_TYPES = Set.of(
                "INT", "INTEGER", "BIGINT", "SMALLINT", "VARCHAR", "TEXT", "CHAR", "BOOLEAN", "BOOL",
                "FLOAT", "DOUBLE", "DECIMAL", "NUMERIC", "DATE", "TIME", "TIMESTAMP", "JSON", "JSONB",
                "UUID", "BLOB", "SERIAL", "COUNT", "SUM", "AVG", "MIN", "MAX", "COALESCE", "NOW");
        private static final Set<String> BAT_KW = Set.of(
                "echo", "off", "on", "set", "setlocal", "endlocal", "if", "else", "not", "exist",
                "defined", "equ", "neq", "lss", "leq", "gtr", "geq", "for", "in", "do", "call",
                "goto", "exit", "pause", "cls", "title", "pushd", "popd", "cd", "dir", "copy", "del");

        static final class Span {
            final int start, end;
            final javax.swing.text.AttributeSet attr;
            Span(int start, int end, javax.swing.text.AttributeSet attr) {
                this.start = start;
                this.end = end;
                this.attr = attr;
            }
        }

        private static javax.swing.text.AttributeSet attr(int rgb, boolean italic) {
            javax.swing.text.SimpleAttributeSet a = new javax.swing.text.SimpleAttributeSet();
            javax.swing.text.StyleConstants.setForeground(a, new Color(rgb));
            if (italic) javax.swing.text.StyleConstants.setItalic(a, true);
            return a;
        }

        static List<Span> tokenize(String text, String lang, String fileName) {
            List<Span> out = new ArrayList<>();
            if (text == null || text.isEmpty()) return out;
            String ext = extOf(fileName);
            String l = lang == null ? "" : lang.toLowerCase(Locale.ROOT);
            if ("html".equals(ext) || "htm".equals(ext) || "xml".equals(ext) || "svg".equals(ext)
                    || l.contains("html") || l.contains("xml")) {
                tokenizeHtml(text, 0, text.length(), out);
            } else if ("css".equals(ext) || "scss".equals(ext) || l.contains("css")) {
                tokenizeCss(text, 0, text.length(), out);
            } else if ("py".equals(ext) || l.contains("python")) {
                tokenizePython(text, 0, text.length(), out);
            } else if ("json".equals(ext) || l.contains("json")) {
                tokenizeJson(text, 0, text.length(), out);
            } else if ("sql".equals(ext) || l.contains("sql")) {
                tokenizeSql(text, 0, text.length(), out);
            } else if ("bat".equals(ext) || "cmd".equals(ext) || l.contains("batch")) {
                tokenizeBatch(text, 0, text.length(), out);
            } else if ("sh".equals(ext) || "bash".equals(ext) || "ps1".equals(ext)
                    || l.contains("bash") || l.contains("shell") || l.contains("powershell")) {
                tokenizeShell(text, 0, text.length(), out);
            } else {
                tokenizeCLike(text, 0, text.length(), out);
            }
            return out;
        }

        private static void tokenizeHtml(String s, int start, int end, List<Span> out) {
            int i = start;
            while (i < end) {
                if (s.startsWith("<!--", i)) {
                    int close = s.indexOf("-->", i + 4);
                    int to = (close < 0 || close + 3 > end) ? end : close + 3;
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                    continue;
                }
                char c = s.charAt(i);
                if (c == '<') {
                    int openStart = i;
                    int p = i + 1;
                    boolean closing = (p < end && s.charAt(p) == '/');
                    if (closing) p++;
                    if (p < end && s.charAt(p) == '!') {
                        int gt = s.indexOf('>', p);
                        int to = (gt < 0 || gt + 1 > end) ? end : gt + 1;
                        out.add(new Span(openStart, to, KW_ATTR));
                        i = to;
                        continue;
                    }
                    out.add(new Span(openStart, p, PUNCT_ATTR));
                    int tagStart = p;
                    while (p < end && isTagChar(s.charAt(p))) p++;
                    String tagName = s.substring(tagStart, p).toLowerCase(Locale.ROOT);
                    if (p > tagStart) out.add(new Span(tagStart, p, KW_ATTR));
                    while (p < end && s.charAt(p) != '>') {
                        char tc = s.charAt(p);
                        if (Character.isWhitespace(tc)) { p++; continue; }
                        if (tc == '/' && p + 1 < end && s.charAt(p + 1) == '>') {
                            out.add(new Span(p, p + 2, PUNCT_ATTR));
                            p += 2;
                            break;
                        }
                        if (tc == '"' || tc == '\'') {
                            int q = scanQuote(s, p, end, tc);
                            out.add(new Span(p, q, STR_ATTR));
                            p = q;
                        } else if (tc == '=') {
                            out.add(new Span(p, p + 1, PUNCT_ATTR));
                            p++;
                        } else if (isTagChar(tc)) {
                            int a0 = p;
                            while (p < end && isTagChar(s.charAt(p))) p++;
                            out.add(new Span(a0, p, TYPE_ATTR));
                        } else {
                            out.add(new Span(p, p + 1, PUNCT_ATTR));
                            p++;
                        }
                    }
                    if (p < end && s.charAt(p) == '>') {
                        out.add(new Span(p, p + 1, PUNCT_ATTR));
                        p++;
                    }
                    i = p;
                    if (!closing && ("style".equals(tagName) || "script".equals(tagName))) {
                        String endTag = "</" + tagName;
                        int closeIdx = indexOfIgnoreCase(s, endTag, i, end);
                        int bodyEnd = closeIdx < 0 ? end : closeIdx;
                        if (bodyEnd > i) {
                            if ("style".equals(tagName)) tokenizeCss(s, i, bodyEnd, out);
                            else tokenizeCLike(s, i, bodyEnd, out);
                        }
                        i = bodyEnd;
                    }
                } else if (c == '&') {
                    int semi = i + 1;
                    while (semi < end && semi - i < 10 && Character.isLetterOrDigit(s.charAt(semi))) semi++;
                    if (semi < end && s.charAt(semi) == ';') {
                        out.add(new Span(i, semi + 1, NUM_ATTR));
                        i = semi + 1;
                    } else {
                        i++;
                    }
                } else {
                    i++;
                }
            }
        }

        private static void tokenizeCss(String s, int start, int end, List<Span> out) {
            int i = start;
            boolean inBlock = false;
            while (i < end) {
                char c = s.charAt(i);
                if (c == '/' && i + 1 < end && s.charAt(i + 1) == '*') {
                    int close = s.indexOf("*/", i + 2);
                    int to = (close < 0 || close + 2 > end) ? end : close + 2;
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if (c == '"' || c == '\'') {
                    int to = scanQuote(s, i, end, c);
                    out.add(new Span(i, to, STR_ATTR));
                    i = to;
                } else if (c == '#' && i + 1 < end && isHex(s.charAt(i + 1))) {
                    int p = i + 1;
                    while (p < end && isHex(s.charAt(p))) p++;
                    out.add(new Span(i, p, inBlock ? STR_ATTR : TYPE_ATTR));
                    i = p;
                } else if (c == '@') {
                    int p = i + 1;
                    while (p < end && isTagChar(s.charAt(p))) p++;
                    out.add(new Span(i, p, KW_ATTR));
                    i = p;
                } else if (c == '{') {
                    inBlock = true;
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else if (c == '}') {
                    inBlock = false;
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else if (Character.isDigit(c) || (c == '.' && i + 1 < end && Character.isDigit(s.charAt(i + 1)))) {
                    int p = scanCssNumber(s, i, end);
                    out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (Character.isLetter(c) || c == '-' || c == '_') {
                    int p = i + 1;
                    while (p < end && (isTagChar(s.charAt(p)) || s.charAt(p) == '_')) p++;
                    int peek = p;
                    while (peek < end && s.charAt(peek) == ' ') peek++;
                    if (inBlock && peek < end && s.charAt(peek) == ':') {
                        out.add(new Span(i, p, TYPE_ATTR));
                    } else if (!inBlock) {
                        out.add(new Span(i, p, KW_ATTR));
                    } else if (p < end && s.charAt(p) == '(') {
                        out.add(new Span(i, p, TYPE_ATTR));
                    }
                    i = p;
                } else if (isPunct(c)) {
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else {
                    i++;
                }
            }
        }

        private static void tokenizePython(String s, int start, int end, List<Span> out) {
            int i = start;
            while (i < end) {
                char c = s.charAt(i);
                if (c == '#') {
                    int to = scanLineEnd(s, i, end);
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if ((c == '"' || c == '\'') && i + 2 < end && s.charAt(i + 1) == c && s.charAt(i + 2) == c) {
                    String triple = c == '"' ? "\"\"\"" : "'''";
                    int close = s.indexOf(triple, i + 3);
                    int to = (close < 0 || close + 3 > end) ? end : close + 3;
                    out.add(new Span(i, to, STR_ATTR));
                    i = to;
                } else if (c == '"' || c == '\'') {
                    int to = scanQuote(s, i, end, c);
                    out.add(new Span(i, to, STR_ATTR));
                    i = to;
                } else if (c == '@') {
                    int p = i + 1;
                    while (p < end && (Character.isJavaIdentifierPart(s.charAt(p)) || s.charAt(p) == '.')) p++;
                    out.add(new Span(i, p, TYPE_ATTR));
                    i = p;
                } else if (Character.isDigit(c)) {
                    int p = scanNumber(s, i, end);
                    out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (Character.isLetter(c) || c == '_') {
                    int p = scanIdent(s, i, end);
                    String word = s.substring(i, p);
                    if (PY_KW.contains(word)) out.add(new Span(i, p, KW_ATTR));
                    else if (PY_CONST.contains(word)) out.add(new Span(i, p, NUM_ATTR));
                    else if (PY_BUILTINS.contains(word) || Character.isUpperCase(word.charAt(0)))
                        out.add(new Span(i, p, TYPE_ATTR));
                    i = p;
                } else if (isPunct(c)) {
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else {
                    i++;
                }
            }
        }

        private static void tokenizeJson(String s, int start, int end, List<Span> out) {
            int i = start;
            while (i < end) {
                char c = s.charAt(i);
                if (c == '"') {
                    int to = scanQuote(s, i, end, '"');
                    int p = to;
                    while (p < end && Character.isWhitespace(s.charAt(p))) p++;
                    out.add(new Span(i, to, (p < end && s.charAt(p) == ':') ? TYPE_ATTR : STR_ATTR));
                    i = to;
                } else if (Character.isDigit(c) || (c == '-' && i + 1 < end && Character.isDigit(s.charAt(i + 1)))) {
                    int p = scanNumber(s, c == '-' ? i + 1 : i, end);
                    out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (Character.isLetter(c)) {
                    int p = scanIdent(s, i, end);
                    String w = s.substring(i, p);
                    if ("true".equals(w) || "false".equals(w) || "null".equals(w))
                        out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (isPunct(c)) {
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else {
                    i++;
                }
            }
        }

        private static void tokenizeShell(String s, int start, int end, List<Span> out) {
            int i = start;
            while (i < end) {
                char c = s.charAt(i);
                if (c == '#') {
                    int to = scanLineEnd(s, i, end);
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if (c == '"' || c == '\'') {
                    int to = scanQuote(s, i, end, c);
                    out.add(new Span(i, to, STR_ATTR));
                    i = to;
                } else if (c == '$') {
                    int p = i + 1;
                    if (p < end && s.charAt(p) == '{') {
                        while (p < end && s.charAt(p) != '}') p++;
                        if (p < end) p++;
                    } else {
                        while (p < end && (Character.isLetterOrDigit(s.charAt(p)) || s.charAt(p) == '_')) p++;
                    }
                    out.add(new Span(i, p, TYPE_ATTR));
                    i = p;
                } else if (Character.isDigit(c)) {
                    int p = scanNumber(s, i, end);
                    out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (Character.isLetter(c) || c == '_') {
                    int p = scanIdent(s, i, end);
                    String w = s.substring(i, p);
                    if (SH_KW.contains(w)) out.add(new Span(i, p, KW_ATTR));
                    i = p;
                } else if (isPunct(c)) {
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else {
                    i++;
                }
            }
        }

        private static void tokenizeSql(String s, int start, int end, List<Span> out) {
            int i = start;
            while (i < end) {
                char c = s.charAt(i);
                if (c == '-' && i + 1 < end && s.charAt(i + 1) == '-') {
                    int to = scanLineEnd(s, i, end);
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if (c == '/' && i + 1 < end && s.charAt(i + 1) == '*') {
                    int close = s.indexOf("*/", i + 2);
                    int to = (close < 0 || close + 2 > end) ? end : close + 2;
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if (c == '\'' || c == '"') {
                    int to = scanQuote(s, i, end, c);
                    out.add(new Span(i, to, STR_ATTR));
                    i = to;
                } else if (Character.isDigit(c)) {
                    int p = scanNumber(s, i, end);
                    out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (Character.isLetter(c) || c == '_') {
                    int p = scanIdent(s, i, end);
                    String up = s.substring(i, p).toUpperCase(Locale.ROOT);
                    if (SQL_KW.contains(up)) out.add(new Span(i, p, KW_ATTR));
                    else if (SQL_TYPES.contains(up)) out.add(new Span(i, p, TYPE_ATTR));
                    i = p;
                } else if (isPunct(c)) {
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else {
                    i++;
                }
            }
        }

        private static void tokenizeBatch(String s, int start, int end, List<Span> out) {
            int i = start;
            while (i < end) {
                char c = s.charAt(i);
                if (c == ':' && i + 1 < end && s.charAt(i + 1) == ':') {
                    int to = scanLineEnd(s, i, end);
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if (c == ':') {
                    int to = scanLineEnd(s, i, end);
                    out.add(new Span(i, to, KW_ATTR));
                    i = to;
                } else if (c == '"' || c == '\'') {
                    int to = scanQuote(s, i, end, c);
                    out.add(new Span(i, to, STR_ATTR));
                    i = to;
                } else if (c == '%' || c == '!') {
                    int p = i + 1;
                    while (p < end && s.charAt(p) != c && s.charAt(p) != '\n' && s.charAt(p) != '\r') p++;
                    if (p < end && s.charAt(p) == c) p++;
                    out.add(new Span(i, p, TYPE_ATTR));
                    i = p;
                } else if (Character.isDigit(c)) {
                    int p = scanNumber(s, i, end);
                    out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (Character.isLetter(c) || c == '_') {
                    int p = scanIdent(s, i, end);
                    String lo = s.substring(i, p).toLowerCase(Locale.ROOT);
                    if ("rem".equals(lo) && (i == start || s.charAt(i - 1) == '\n' || Character.isWhitespace(s.charAt(i - 1)))) {
                        int to = scanLineEnd(s, i, end);
                        out.add(new Span(i, to, CMT_ATTR));
                        i = to;
                        continue;
                    }
                    if (BAT_KW.contains(lo)) out.add(new Span(i, p, KW_ATTR));
                    i = p;
                } else if (isPunct(c) || c == '@') {
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else {
                    i++;
                }
            }
        }

        private static void tokenizeCLike(String s, int start, int end, List<Span> out) {
            int i = start;
            while (i < end) {
                char c = s.charAt(i);
                if (c == '/' && i + 1 < end && s.charAt(i + 1) == '/') {
                    int to = scanLineEnd(s, i, end);
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if (c == '/' && i + 1 < end && s.charAt(i + 1) == '*') {
                    int close = s.indexOf("*/", i + 2);
                    int to = (close < 0 || close + 2 > end) ? end : close + 2;
                    out.add(new Span(i, to, CMT_ATTR));
                    i = to;
                } else if (c == '#') {
                    int p = i + 1;
                    while (p < end && Character.isJavaIdentifierPart(s.charAt(p))) p++;
                    out.add(new Span(i, p, KW_ATTR));
                    i = p;
                } else if (c == '"' || c == '\'' || c == '`') {
                    int to = scanQuote(s, i, end, c);
                    out.add(new Span(i, to, STR_ATTR));
                    i = to;
                } else if (c == '@') {
                    int p = i + 1;
                    while (p < end && Character.isJavaIdentifierPart(s.charAt(p))) p++;
                    out.add(new Span(i, p, TYPE_ATTR));
                    i = p;
                } else if (Character.isDigit(c)) {
                    int p = scanNumber(s, i, end);
                    out.add(new Span(i, p, NUM_ATTR));
                    i = p;
                } else if (Character.isJavaIdentifierStart(c)) {
                    int p = scanIdent(s, i, end);
                    String w = s.substring(i, p);
                    if (JAVA_JS_KW.contains(w)) out.add(new Span(i, p, KW_ATTR));
                    else if (JAVA_JS_CONST.contains(w)) out.add(new Span(i, p, NUM_ATTR));
                    else if (JAVA_JS_TYPES.contains(w) || Character.isUpperCase(w.charAt(0)))
                        out.add(new Span(i, p, TYPE_ATTR));
                    i = p;
                } else if (isPunct(c)) {
                    out.add(new Span(i, i + 1, PUNCT_ATTR));
                    i++;
                } else {
                    i++;
                }
            }
        }

        private static int scanQuote(String s, int i, int end, char quote) {
            int p = i + 1;
            while (p < end) {
                char ch = s.charAt(p);
                if (ch == '\\') { p += 2; continue; }
                if (ch == quote) return p + 1;
                if (quote != '`' && (ch == '\n' || ch == '\r')) return p;
                p++;
            }
            return end;
        }

        private static int scanLineEnd(String s, int i, int end) {
            int nl = s.indexOf('\n', i);
            return (nl < 0 || nl > end) ? end : nl;
        }

        private static int scanNumber(String s, int i, int end) {
            int p = i + 1;
            if (p < end && (s.charAt(p) == 'x' || s.charAt(p) == 'X' || s.charAt(p) == 'b' || s.charAt(p) == 'B')) p++;
            while (p < end) {
                char ch = s.charAt(p);
                if (Character.isLetterOrDigit(ch) || ch == '_' || ch == '.') p++;
                else break;
            }
            return p;
        }

        private static int scanCssNumber(String s, int i, int end) {
            int p = i + 1;
            while (p < end && (Character.isDigit(s.charAt(p)) || s.charAt(p) == '.')) p++;
            while (p < end && (Character.isLetter(s.charAt(p)) || s.charAt(p) == '%')) p++;
            return p;
        }

        private static int scanIdent(String s, int i, int end) {
            int p = i + 1;
            while (p < end && Character.isJavaIdentifierPart(s.charAt(p))) p++;
            return p;
        }

        private static int indexOfIgnoreCase(String hay, String needle, int from, int limit) {
            int max = Math.min(limit, hay.length()) - needle.length();
            for (int i = from; i <= max; i++) {
                if (hay.regionMatches(true, i, needle, 0, needle.length())) return i;
            }
            return -1;
        }

        private static boolean isTagChar(char c) {
            return Character.isLetterOrDigit(c) || c == '-' || c == '_' || c == ':';
        }
        private static boolean isHex(char c) {
            return Character.isDigit(c) || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
        }
        private static boolean isPunct(char c) {
            return "{}()[];,.:<>/=+-*%!&|^~?".indexOf(c) >= 0;
        }
    }

    /** Code pane that paints obsidian backdrop, active caret highlight, and full-width diff rows. */
    private final class CodePane extends JTextPane {
        final Set<Integer> addRows = new HashSet<>();
        final Set<Integer> delRows = new HashSet<>();
        final List<Character> rowKinds = new ArrayList<>();

        CodePane() { setOpaque(false); }

        @Override
        protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            try {
                g2.setColor(ED_BG);
                g2.fillRect(0, 0, getWidth(), getHeight());
                paintCaretLine(g2);
                for (int row : delRows) shade(g2, row, DEL_BG, DEL_FG);
                for (int row : addRows) shade(g2, row, ADD_BG, ADD_FG);
            } finally {
                g2.dispose();
            }
            super.paintComponent(g);
        }

        private void paintCaretLine(Graphics2D g2) {
            try {
                int pos = getCaretPosition();
                javax.swing.text.Element root = getDocument().getDefaultRootElement();
                int row = root.getElementIndex(pos);
                if (delRows.contains(row) || addRows.contains(row)) return;
                Rectangle2D r = modelToView2D(root.getElement(row).getStartOffset());
                if (r == null) return;
                int y = (int) Math.floor(r.getY());
                int h = Math.max(1, (int) Math.ceil(r.getHeight()));
                g2.setColor(new Color(139, 92, 246, 18));
                g2.fillRect(0, y, getWidth(), h);
            } catch (Throwable ignored) {}
        }

        private void shade(Graphics2D g2, int row, Color fill, Color bar) {
            try {
                javax.swing.text.Element root = getDocument().getDefaultRootElement();
                if (row < 0 || row >= root.getElementCount()) return;
                int off = root.getElement(row).getStartOffset();
                Rectangle2D r = modelToView2D(off);
                if (r == null) return;
                int y = (int) Math.floor(r.getY());
                int h = Math.max(1, (int) Math.ceil(r.getHeight()));
                g2.setColor(fill);
                g2.fillRect(0, y, getWidth(), h);
                g2.setColor(Theme.alpha(bar, 0.55));
                g2.fillRect(0, y, 3, h);
            } catch (Throwable ignored) {}
        }
    }
}
