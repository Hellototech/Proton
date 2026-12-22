package proton.ui;

import proton.core.*;
import proton.core.AppState.CompanionAbort;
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
import proton.ai.*;
import proton.live.*;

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
enum AppMode { ASSISTANT, VOICE }

final class S {
    volatile float   liveLevel   = 0f;
    volatile float   targetLevel = 0f;
    float            level       = 0f;
    volatile boolean micActive = false;
    volatile boolean micLive   = false;
    volatile boolean micHeard  = false;   // user speech detected in this listen
    volatile boolean speaking  = false;   // assistant is speaking
    volatile AppMode mode = AppMode.ASSISTANT; // strict mode separation (spec 2A)
    volatile boolean continuousVoice = false;  // true only in VOICE mode
    volatile long    micStart  = 0L;
    volatile long    micLastData = 0L;

    volatile boolean thinking    = false;
    float            thinkPhase = 0f;
    double           thinkTime  = 0;

    double noiseT   = 0;
    double rotY     = 0;
    double ringTime = 0;

    boolean composerExpanded = false;
    float   composerExpand   = 0f;
    volatile boolean dropOverlayActive = false;

    float  hintAlpha         = 1f;
    float  transcriptAlpha   = 0f;
    float  transcriptTtl     = 0f;
    String transcript        = "";
    boolean transcriptIsReply = false;

    double simPhase = 0;

    long lastStatusHash = 0;

    // Floating Action Pill HUD state -- shared UI + worker state.
    volatile boolean companionMode  = false; // ActionPillOverlay visible
    volatile boolean companionDone  = false; // emerald #22C55E completion dot armed
    volatile long    companionDoneTime = 0L;
    volatile int     companionStep  = 0;     // 1-based active step
    volatile int     companionTotal = 0;
    volatile String  companionLabel = "";    // active action name
    volatile String  companionSublabel = ""; // mission thought / AppWaiter subtitle
    volatile boolean missionActive = false;  // true while MissionRunner owns the HUD
    volatile boolean companionPaused = false; // user-yield / sensitive-action pause
    volatile boolean companionConfirmMode = false; // true during CUA safety_decision gate ("Confirm & Continue")
    volatile boolean abortTask       = false; // set by Stop button / Escape
    volatile boolean localActive     = LocalAiKit.isLocalBadgeActive();
}

@SuppressWarnings("serial")
class ResizePanel extends JPanel {
    static final int B = 4;
    static final int C = 14;
    private final JFrame f;
    private int edge = 0;               // 1 left, 2 right, 4 top, 8 bottom
    private Point startScreen;
    private Rectangle startBounds;
    private boolean resizeEnabled = true;
    private boolean maximized = false;

    ResizePanel(JFrame f) {
        super(new BorderLayout());
        this.f = f;
        setOpaque(true);
        setBackground(Theme.BG);
        setBorder(new EmptyBorder(B, B, B, B));
        MouseAdapter ma = new MouseAdapter() {
            public void mouseMoved(MouseEvent e) {
                if (startScreen != null) return;
                setCursor(Cursor.getPredefinedCursor(cursorFor(hit(e.getPoint()))));
            }
            public void mouseExited(MouseEvent e) {
                if (startScreen == null) setCursor(Cursor.getDefaultCursor());
            }
            public void mousePressed(MouseEvent e) {
                edge = hit(e.getPoint());
                if (edge == 0) return;
                startScreen = e.getLocationOnScreen();
                startBounds = f.getBounds();
            }
            public void mouseDragged(MouseEvent e) {
                if (startScreen == null || edge == 0) return;
                Point cur = e.getLocationOnScreen();
                int dx = cur.x - startScreen.x, dy = cur.y - startScreen.y;
                Rectangle r = new Rectangle(startBounds);
                Dimension min = f.getMinimumSize();
                if ((edge & 1) != 0) {
                    int nw = Math.max(min.width, startBounds.width - dx);
                    r.x = startBounds.x + startBounds.width - nw;
                    r.width = nw;
                }
                if ((edge & 2) != 0) r.width = Math.max(min.width, startBounds.width + dx);
                if ((edge & 4) != 0) {
                    int nh = Math.max(min.height, startBounds.height - dy);
                    r.y = startBounds.y + startBounds.height - nh;
                    r.height = nh;
                }
                if ((edge & 8) != 0) r.height = Math.max(min.height, startBounds.height + dy);
                f.setBounds(r);
            }
            public void mouseReleased(MouseEvent e) { startScreen = null; edge = 0; }
        };
        addMouseListener(ma);
        addMouseMotionListener(ma);
    }

    void setMaximized(boolean m) {
        maximized = m;
        resizeEnabled = !m;
        int b = m ? 0 : B;
        setBorder(new EmptyBorder(b, b, b, b));
        setCursor(Cursor.getDefaultCursor());
        revalidate();
        repaint();
    }

    private int hit(Point p) {
        if (!resizeEnabled) return 0;
        int w = getWidth(), h = getHeight();
        boolean inBorder = p.x < B || p.x >= w - B || p.y < B || p.y >= h - B;
        if (!inBorder) return 0;
        boolean horizStrip = p.y < B || p.y >= h - B;
        boolean vertStrip  = p.x < B || p.x >= w - B;
        int m = 0;
        if (p.x < (horizStrip ? C : B)) m |= 1;
        if (p.x >= w - (horizStrip ? C : B)) m |= 2;
        if (p.y < (vertStrip ? C : B)) m |= 4;
        if (p.y >= h - (vertStrip ? C : B)) m |= 8;
        return m;
    }

    private int cursorFor(int m) {
        switch (m) {
            case 1:  return Cursor.W_RESIZE_CURSOR;
            case 2:  return Cursor.E_RESIZE_CURSOR;
            case 4:  return Cursor.N_RESIZE_CURSOR;
            case 8:  return Cursor.S_RESIZE_CURSOR;
            case 5:  return Cursor.NW_RESIZE_CURSOR;
            case 6:  return Cursor.NE_RESIZE_CURSOR;
            case 9:  return Cursor.SW_RESIZE_CURSOR;
            case 10: return Cursor.SE_RESIZE_CURSOR;
            default: return Cursor.DEFAULT_CURSOR;
        }
    }

    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
    }

    @Override
    public void paint(Graphics g) {
        super.paint(g);
        if (!maximized) {
            Graphics2D g2 = UiKit.aa(g);
            g2.setColor(Theme.BORDER);
            g2.setStroke(new BasicStroke(1f));
            g2.draw(new RoundRectangle2D.Double(0.5, 0.5, getWidth() - 1.0, getHeight() - 1.0, 18, 18));
            g2.dispose();
        }
    }
}

@SuppressWarnings("serial")
class WinButton extends JComponent {
    static final int MIN = 0, MAX = 1, CLOSE = 2;
    private final int kind;
    private final ProtonFrame f;
    private boolean hover = false, down = false;

    WinButton(int kind, ProtonFrame f) {
        this.kind = kind;
        this.f = f;
        setOpaque(false);
        setPreferredSize(new Dimension(46, 34));
        setCursor(Cursor.getPredefinedCursor(Cursor.DEFAULT_CURSOR));
        ToolTipManager.sharedInstance().registerComponent(this);
        addMouseListener(new MouseAdapter() {
            public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
            public void mouseExited(MouseEvent e)  { hover = false; down = false; repaint(); }
            public void mousePressed(MouseEvent e) { down = true; repaint(); }
            public void mouseReleased(MouseEvent e) {
                boolean fire = down && contains(e.getPoint());
                down = false;
                repaint();
                if (!fire) return;
                if (WinButton.this.kind == MIN) WinButton.this.f.minimizeWindow();
                else if (WinButton.this.kind == MAX) WinButton.this.f.toggleMaximize();
                else WinButton.this.f.closeRequest();
            }
        });
    }

    public String getToolTipText() {
        if (kind == MIN) return "Minimize";
        if (kind == MAX) return f.maximized ? "Restore" : "Maximize";
        return "Close";
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        int w = getWidth(), h = getHeight();
        boolean close = kind == CLOSE;
        if (hover) {
            if (close) g2.setColor(down ? new Color(0xB30F1E) : new Color(0xE81123));
            else g2.setColor(new Color(255, 255, 255, down ? 44 : 28));
            g2.fillRect(0, 0, w, h);
        }
        Color ic = (hover && close) ? Color.WHITE : Theme.TEXT2;
        g2.setColor(ic);
        g2.setStroke(new BasicStroke(1.2f, BasicStroke.CAP_BUTT, BasicStroke.JOIN_MITER));
        double cx = w / 2.0, cy = h / 2.0;
        if (kind == MIN) {
            g2.draw(new Line2D.Double(cx - 5, cy + 0.5, cx + 5, cy + 0.5));
        } else if (kind == MAX) {
            if (!f.maximized) {
                g2.draw(new Rectangle2D.Double(cx - 5, cy - 5, 10, 10));
            } else {
                Path2D back = new Path2D.Double();
                back.moveTo(cx - 2, cy - 3);
                back.lineTo(cx - 2, cy - 5.5);
                back.lineTo(cx + 5.5, cy - 5.5);
                back.lineTo(cx + 5.5, cy + 2);
                back.lineTo(cx + 3, cy + 2);
                g2.draw(back);
                g2.draw(new Rectangle2D.Double(cx - 5.5, cy - 3, 8, 8));
            }
        } else {
            g2.setStroke(new BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
            g2.draw(new Line2D.Double(cx - 5, cy - 5, cx + 5, cy + 5));
            g2.draw(new Line2D.Double(cx + 5, cy - 5, cx - 5, cy + 5));
        }
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class TitleBar extends JPanel {
    private final ProtonFrame f;
    final WinButton minB, maxB, closeB;
    private Point pressScreen, pressLoc;
    private double pressRatio = 0.5;

    TitleBar(ProtonFrame f) {
        this.f = f;
        setOpaque(false);
        setLayout(null);
        setPreferredSize(new Dimension(100, 34));
        minB   = new WinButton(WinButton.MIN, f);
        maxB   = new WinButton(WinButton.MAX, f);
        closeB = new WinButton(WinButton.CLOSE, f);
        add(minB); add(maxB); add(closeB);

        MouseAdapter ma = new MouseAdapter() {
            public void mousePressed(MouseEvent e) {
                if (!SwingUtilities.isLeftMouseButton(e)) return;
                pressScreen = e.getLocationOnScreen();
                pressLoc = TitleBar.this.f.getLocation();
                pressRatio = (double) e.getX() / Math.max(1, getWidth());
            }
            public void mouseDragged(MouseEvent e) {
                if (pressScreen == null) return;
                Point cur = e.getLocationOnScreen();
                if (TitleBar.this.f.maximized) {
                    if (pressScreen.distance(cur) < 4) return;
                    TitleBar.this.f.restoreForDrag(cur, pressRatio, e.getY());
                    pressLoc = TitleBar.this.f.getLocation();
                    pressScreen = cur;
                    return;
                }
                TitleBar.this.f.setLocation(pressLoc.x + cur.x - pressScreen.x,
                                            pressLoc.y + cur.y - pressScreen.y);
            }
            public void mouseReleased(MouseEvent e) { pressScreen = null; }
            public void mouseClicked(MouseEvent e) {
                if (SwingUtilities.isLeftMouseButton(e) && e.getClickCount() == 2)
                    TitleBar.this.f.toggleMaximize();
            }
        };
        addMouseListener(ma);
        addMouseMotionListener(ma);
    }

    public void doLayout() {
        int w = getWidth(), h = getHeight(), bw = 46;
        closeB.setBounds(w - bw, 0, bw, h);
        maxB.setBounds(w - 2 * bw, 0, bw, h);
        minB.setBounds(w - 3 * bw, 0, bw, h);
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = UiKit.aa(g);
        int w = getWidth(), h = getHeight();
        g2.setColor(Theme.CHROME_BG);
        g2.fillRect(0, 0, w, h);
        g2.setColor(Theme.BORDER);
        g2.drawLine(0, h - 1, w, h - 1);

        int ly = (h - 20) / 2;
        BrandLogo.drawSharp(g2, 12, ly, 20);

        g2.setFont(Fnt.get(Font.BOLD, 12f));
        FontMetrics fm = g2.getFontMetrics();
        g2.setColor(Theme.BTN_SEC_TEXT);
        g2.drawString("Proton AI", 40, (h + fm.getAscent() - fm.getDescent()) / 2);
        g2.dispose();
    }
}

@SuppressWarnings("serial")
public class ProtonFrame extends JFrame {

    public final S s = new S();
    public final Brain brain = new Brain(AppState.googleKey, AppState.openrouterKey);
    volatile boolean siriActive = false; // Siri wake overlay owns audio + visuals
    {
        // Background skills (monitors) speak up through here: pop-up always, voice only when Proton is idle.
        brain.sayAloud = msg -> {
            if (!s.micActive && !s.speaking && !s.thinking && !siriActive) {
                s.speaking = true;
                try { brain.speak(msg); }
                finally { s.speaking = false; }
            }
        };
        brain.alertSpeaker = msg -> {
            MemoryToast.show("Skill alert", msg, 2);
            if (!s.micActive && !s.speaking && !s.thinking && !siriActive) {
                s.speaking = true;
                try { brain.speak(msg); }
                finally { s.speaking = false; }
            }
        };
    }

    private final AmbientPanel ambient;
    private final RailPanel    rail;
    private final TopBar       topBar;
    private final TitleBar     titleBar;
    private final ResizePanel  shell;
    private final StagePanel   stage;
    private final OrbPanel     orb;
    private final StatusPanel  status;
    private final DockPanel    dock;
    private final ComposerPanel composer;
    private final GlassOverlay glass;

    private javax.swing.Timer ticker;
    private long  lastNanos = 0L;
    private MicCapture micThread;

    boolean maximized = false;
    private Rectangle normalBounds;
    private volatile int queryGen = 0;

    // Floating Action Pill HUD state (main window hides cleanly during autonomous tasks).
    private ActionPillOverlay actionPill;
    private volatile boolean companionWasVisible = false;

    // Settings card + "Hey Proton" wake word + system tray.
    private SettingsPanel settingsPanel;
    final SkillsCardPanel skillsCard;
    final DiagnosticsPopover diagnosticsPopover;
    final LiquidGlassSheet liquidGlass;
    final AgentTerminalPanel agentTerminal;
    private QuickSummonBar quickSummonBar;
    private java.awt.event.AWTEventListener outsideClickListener;
    private WakeListener wake;
    private WHotkey wHotkey;
    private volatile boolean inTray = false;
    private volatile boolean trayNoticeShown = false;
    private volatile boolean snipping = false;
    private javax.swing.Timer dropHideTimer;

    // Siri-style wake activation overlay (never opens the main window).
    private SiriOverlay siri;
    private volatile long lastAwtEscMs = 0L;
    private java.awt.event.AWTEventListener escDoubleTapListener;
    private final Runnable liveStateListener;

    public ProtonFrame() {
        super(AppState.APP_NAME);
        UiWidgets.bindRuntime(s, brain);
        setUndecorated(true);
        setBackground(Theme.BG);
        try { setIconImages(BrandLogo.getWindowIcons()); } catch (Throwable ignored) {}
        setMinimumSize(new Dimension(780, 500));
        setSize(1000, 600);
        setLocationRelativeTo(null);
        normalBounds = getBounds();
        setDefaultCloseOperation(DO_NOTHING_ON_CLOSE);

        glass = new GlassOverlay(s);
        setGlassPane(glass);
        glass.setVisible(true);

        ambient  = new AmbientPanel();
        titleBar = new TitleBar(this);
        rail     = new RailPanel(s, glass);
        topBar   = new TopBar(s, this::openSettingsAtLocalAi, this::toggleProtonLive);
        liveStateListener = () -> SwingUtilities.invokeLater(() -> topBar.repaint());
        stage    = new StagePanel(s);
        dock     = new DockPanel(s);
        orb      = stage.orb;
        status   = stage.status;
        composer = dock.composer;

        skillsCard = new SkillsCardPanel();
        getLayeredPane().add(skillsCard, JLayeredPane.POPUP_LAYER);

        diagnosticsPopover = new DiagnosticsPopover();
        getLayeredPane().add(diagnosticsPopover, JLayeredPane.POPUP_LAYER);

        liquidGlass = new LiquidGlassSheet(ambient);
        getLayeredPane().add(liquidGlass, JLayeredPane.PALETTE_LAYER);

        agentTerminal = new AgentTerminalPanel(false);
        agentTerminal.setVisible(false);
        agentTerminal.setOnClose(this::dismissAgentTerminal);
        getLayeredPane().add(agentTerminal, JLayeredPane.PALETTE_LAYER);

        ambient.setLayout(new BorderLayout());
        ambient.add(titleBar, BorderLayout.NORTH);
        ambient.add(rail, BorderLayout.WEST);

        JPanel center = new JPanel(new BorderLayout());
        center.setOpaque(false);
        center.add(topBar, BorderLayout.NORTH);
        center.add(stage,  BorderLayout.CENTER);
        center.add(dock,   BorderLayout.SOUTH);
        ambient.add(center, BorderLayout.CENTER);

        shell = new ResizePanel(this);
        shell.add(ambient, BorderLayout.CENTER);
        setContentPane(shell);

        wireEvents();
        wireCompanionHooks();
        dock.setIdleChipActions(
                this::openIdeWindow,
                () -> openAttachDialog(dock.getAttachChip()),
                this::startRegionSnip,
                this::toggleClipboardQuickActions,
                this::showSkillsCard,
                this::toggleAgentTerminal);
        dock.setIdleChipsVisible(true);
        brain.debugThinking = on -> SwingUtilities.invokeLater(() -> setThinking(on));
        brain.diagnosticsPresenter = data -> SwingUtilities.invokeLater(() -> showDiagnosticsCard(data));
        brain.terminalHost = new Brain.TerminalHost() {
            @Override public void ensureVisible() {
                Runnable r = () -> {
                    showFromTray();
                    showAgentTerminal();
                };
                if (SwingUtilities.isEventDispatchThread()) r.run();
                else try { SwingUtilities.invokeAndWait(r); } catch (Throwable ignored) {}
            }
            @Override public TerminalRunner.ExecResult execute(String cmd, boolean requireApproval, BooleanSupplier abortCheck) {
                ensureVisible();
                return agentTerminal.executeAgentShell(cmd, requireApproval, abortCheck);
            }
            @Override public boolean isVisible() {
                return isTerminalVisible();
            }
        };
        brain.abortChecker = () -> s.abortTask || Thread.currentThread().isInterrupted();
        brain.onLocalBadgeChanged = active -> SwingUtilities.invokeLater(() -> {
            s.localActive = active;
            if (topBar != null) topBar.repaint();
            if (settingsPanel != null && settingsPanel.isVisible()) settingsPanel.repaint();
        });
        LocalAiKit.setStateListener(() -> SwingUtilities.invokeLater(() -> {
            s.localActive = LocalAiKit.isLocalBadgeActive();
            if (topBar != null) topBar.repaint();
            if (settingsPanel != null) settingsPanel.refreshLocalAiState();
        }));
        brain.onSkillsChanged = () -> SwingUtilities.invokeLater(() -> {
            if (isSkillsVisible()) {
                skillsCard.refreshSkills(SkillStore.list());
                positionSkillsCard();
            }
        });
        if (!GraphicsEnvironment.isHeadless() && !"true".equalsIgnoreCase(System.getProperty("proton.disableGlobalHooks"))) {
            GlobalHotkeyHook.setLiveHotkeyHandler(() -> SwingUtilities.invokeLater(this::toggleProtonLive));
            GlobalHotkeyHook.start(
                    ctx -> SwingUtilities.invokeLater(() -> toggleQuickSummon(ctx)),
                    () -> SwingUtilities.invokeLater(() -> {
                        ProtonTray.refreshTooltip();
                        if (settingsPanel != null) settingsPanel.refreshQuickSummonState();
                    }));
            TriggerMonitor.start(this::handleProactiveTriggerAction);
            AppState.registerShowWindowHandler(() -> SwingUtilities.invokeLater(this::showFromTray));
            if ((ProtonTray.minimizeToTray || Prefs.getBool("wake", false)) && SystemTray.isSupported()) {
                ensureTray();
            }
        }

        addWindowListener(new WindowAdapter() {
            public void windowClosing(WindowEvent e) { closeRequest(); }
        });
        addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent e) {
                updateWindowShape();
                positionSkillsCard();
                positionDiagnosticsCard();
                positionLiquidGlassSheet();
                positionAgentTerminal();
            }
        });
        addWindowStateListener(e -> {
            updateWindowShape();
            positionSkillsCard();
            positionDiagnosticsCard();
            positionLiquidGlassSheet();
            positionAgentTerminal();
            boolean minimized = (e.getNewState() & Frame.ICONIFIED) != 0;
            if (minimized || inTray) {
                if (ticker.isRunning()) ticker.stop();
                if (orb != null) orb.pauseLoop();
            } else {
                lastNanos = System.nanoTime();
                if (!ticker.isRunning()) ticker.start();
                if (orb != null) orb.resumeLoop();
            }
        });
        updateWindowShape();

        outsideClickListener = ev -> {
            if (!(ev instanceof MouseEvent)) return;
            MouseEvent me = (MouseEvent) ev;
            if (me.getID() != MouseEvent.MOUSE_PRESSED) return;
            Object srcObj = me.getSource();
            if (!(srcObj instanceof Component)) return;
            Component src = (Component) srcObj;
            if (SwingUtilities.getWindowAncestor(src) != ProtonFrame.this) return;

            SwingUtilities.invokeLater(() -> {
                if (isSkillsVisible()) {
                    JButton skBtn = dock.getSkillsChip();
                    if (!SwingUtilities.isDescendingFrom(src, skillsCard)
                            && (skBtn == null || !SwingUtilities.isDescendingFrom(src, skBtn))) {
                        dismissSkillsCard();
                    }
                }
                if (isDiagnosticsVisible()) {
                    if (!SwingUtilities.isDescendingFrom(src, diagnosticsPopover)) {
                        dismissDiagnostics();
                    }
                }
                if (isLiquidGlassVisible()) {
                    if (!SwingUtilities.isDescendingFrom(src, liquidGlass)) {
                        dismissLiquidGlass(false);
                    }
                }
                if (isTerminalVisible()) {
                    JButton tmBtn = dock.getTermChip();
                    if (!SwingUtilities.isDescendingFrom(src, agentTerminal)
                            && (tmBtn == null || !SwingUtilities.isDescendingFrom(src, tmBtn))) {
                        dismissAgentTerminal();
                    }
                }
                if (composer.isQuickActionsVisible()) {
                    JButton clBtn = dock.getClipChip();
                    if (!SwingUtilities.isDescendingFrom(src, composer)
                            && (clBtn == null || !SwingUtilities.isDescendingFrom(src, clBtn))) {
                        composer.hideQuickActions();
                    }
                }
            });
        };
        try {
            Toolkit.getDefaultToolkit().addAWTEventListener(outsideClickListener, AWTEvent.MOUSE_EVENT_MASK);
        } catch (Throwable ignored) {}

        lastNanos = System.nanoTime();
        ticker = new javax.swing.Timer(16, e -> tick());
        ticker.setCoalesce(true);
        ticker.start();

        ProtonLiveController.addStateListener(liveStateListener);

        if (!brain.hasAnyAi()) {
            showCaption("add API keys or enable Local AI in Settings", 30f, false);
        }

        if (Prefs.getBool("wake", false)) SwingUtilities.invokeLater(this::startWake);
    }

    /* ---------- window controls & theming ---------- */

    void updateWindowShape() {
        try {
            boolean isMax = maximized || ((getExtendedState() & Frame.MAXIMIZED_BOTH) != 0);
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
            if (ambient != null) ambient.invalidateCache();
            if (composer != null && composer.input != null) composer.input.setCaretColor(Theme.ACCENT);
            if (skillsCard != null && skillsCard.isVisible()) {
                skillsCard.refreshSkills(SkillStore.list());
                positionSkillsCard();
            } else if (skillsCard != null) {
                skillsCard.repaint();
            }
            if (diagnosticsPopover != null && diagnosticsPopover.isVisible()) {
                diagnosticsPopover.repaint();
            }
            if (liquidGlass != null && liquidGlass.isVisible()) {
                liquidGlass.refreshLiveBlur();
                liquidGlass.repaint();
            }
            if (settingsPanel != null) settingsPanel.refreshThemeColors();
            if (agentTerminal != null) agentTerminal.repaint();
            if (quickSummonBar != null && quickSummonBar.isVisible()) quickSummonBar.repaint();
            if (orb != null) orb.invalidatePaints();
            if (siri != null) siri.repaint();
            if (actionPill != null) actionPill.repaint();
            ProtonLiveController.refreshThemeActive();
            ProtonTray.refreshTheme();
            repaint();
        } catch (Throwable ignored) {}
    }

    void showCaption(String text, float ttlSeconds, boolean isReply) {
        if (text == null || text.trim().isEmpty()) {
            s.transcript = "";
            s.transcriptTtl = 0f;
            s.transcriptIsReply = false;
            return;
        }
        String clean = text.trim();
        s.transcript = isReply ? clean : ("\u201C" + clean + "\u201D");
        s.transcriptTtl = Math.max(1f, ttlSeconds);
        s.transcriptIsReply = isReply;
        if (isReply) {
            s.transcriptAlpha = 1f;
            s.hintAlpha = 0f;
        }
        status.repaint();
    }

    void openIdeWindow() {
        dismissPopovers();
        new Thread(() -> {
            try {
                ProtonIDE ide = (ProtonIDE) brain.ide();
                if (ide != null) {
                    SwingUtilities.invokeLater(() -> {
                        if (!ide.isVisible()) ide.setVisible(true);
                        if ((ide.getExtendedState() & Frame.ICONIFIED) != 0) {
                            ide.setExtendedState(Frame.NORMAL);
                        }
                        ide.toFront();
                    });
                }
            } catch (Throwable ex) {
                SwingUtilities.invokeLater(() -> showCaption("Could not open IDE: " + ex.getMessage(), 4f, true));
            }
        }, "proton-open-ide").start();
    }

    boolean isSkillsVisible() {
        return skillsCard != null && skillsCard.isVisible();
    }

    boolean isDiagnosticsVisible() {
        return diagnosticsPopover != null && diagnosticsPopover.isVisible();
    }

    boolean isLiquidGlassVisible() {
        return liquidGlass != null && liquidGlass.isVisible() && !liquidGlass.isDismissing();
    }

    boolean isTerminalVisible() {
        return agentTerminal != null && agentTerminal.isVisible();
    }

    void dismissPopovers() {
        dismissSkillsCard();
        dismissDiagnostics();
        dismissLiquidGlass(true);
        dismissAgentTerminal();
        if (composer != null) composer.hideQuickActions();
    }

    void positionAgentTerminal() {
        if (agentTerminal == null || !agentTerminal.isVisible()) return;
        JLayeredPane lp = getLayeredPane();
        if (lp == null || lp.getWidth() <= 0 || lp.getHeight() <= 0) return;
        Point sp = SwingUtilities.convertPoint(stage, 0, 0, lp);
        Point dp = SwingUtilities.convertPoint(dock, 0, 0, lp);
        int stageW = Math.max(360, stage.getWidth());
        int termW = Math.max(340, Math.min(680, stageW - 80));
        int topY  = Math.max(46, sp.y + 8);
        int botY  = Math.max(topY + 220, dp.y - 8);
        int termH = Math.max(220, Math.min(380, botY - topY));
        int termX = sp.x + (stageW - termW) / 2;
        termX = Math.max(14, Math.min(lp.getWidth() - termW - 14, termX));
        int termY = Math.max(topY, botY - termH);
        agentTerminal.setBounds(termX, termY, termW, termH);
        agentTerminal.revalidate();
        lp.repaint();
    }

    void showAgentTerminal() {
        if (agentTerminal == null) return;
        dismissSkillsCard();
        dismissDiagnostics();
        dismissLiquidGlass(true);
        dismissAgentTerminal();
        if (composer != null) composer.hideQuickActions();
        closeSettings();
        if (s.mode == AppMode.VOICE) setAssistantMode();
        agentTerminal.setVisible(true);
        positionAgentTerminal();
    }

    void toggleAgentTerminal() {
        if (isTerminalVisible()) {
            dismissAgentTerminal();
        } else {
            showAgentTerminal();
            agentTerminal.focusInput();
        }
    }

    void dismissAgentTerminal() {
        if (agentTerminal != null && agentTerminal.isVisible()) {
            agentTerminal.setVisible(false);
            if (getLayeredPane() != null) getLayeredPane().repaint();
        }
    }

    void positionLiquidGlassSheet() {
        if (liquidGlass == null || !liquidGlass.isVisible()) return;
        JLayeredPane lp = getLayeredPane();
        if (lp == null || lp.getWidth() <= 0 || lp.getHeight() <= 0) return;
        Point sp = SwingUtilities.convertPoint(stage, 0, 0, lp);
        Point dp = SwingUtilities.convertPoint(dock, 0, 0, lp);
        int stageW = Math.max(320, stage.getWidth());
        int sheetW = Math.max(300, Math.min(640, stageW - 80));
        int topY   = Math.max(46, sp.y + 8);
        int botY   = Math.max(topY + 180, dp.y - 10);
        int sheetH = Math.max(180, botY - topY);
        int sheetX = sp.x + (stageW - sheetW) / 2;
        sheetX = Math.max(16, Math.min(lp.getWidth() - sheetW - 16, sheetX));
        liquidGlass.setBounds(sheetX, topY, sheetW, sheetH);
        liquidGlass.refreshLiveBlur();
        lp.repaint();
    }

    void showLiquidGlassSheet(String userPrompt, String replyText) {
        showLiquidGlassSheet(userPrompt, replyText, null);
    }

    void showLiquidGlassSheet(String userPrompt, String replyText, Brain.GeneratedFileInfo genFile) {
        if (liquidGlass == null || replyText == null || replyText.trim().isEmpty()) return;
        dismissSkillsCard();
        dismissDiagnostics();
        dismissAgentTerminal();
        if (composer != null) composer.hideQuickActions();
        closeSettings();
        if (s.mode == AppMode.VOICE) setAssistantMode();
        liquidGlass.openWith(
                userPrompt,
                replyText,
                genFile,
                () -> dismissLiquidGlass(false),
                txt -> new Thread(() -> brain.openClipboardResultInIde(txt), "proton-glass-ide").start());
        positionLiquidGlassSheet();
    }

    void dismissLiquidGlass(boolean immediate) {
        if (liquidGlass != null && liquidGlass.isVisible()) {
            liquidGlass.dismiss(immediate);
            if (getLayeredPane() != null) getLayeredPane().repaint();
        }
    }

    private void positionLayeredPopover(JComponent card, int shadowBottom) {
        if (card == null || !card.isVisible()) return;
        JLayeredPane lp = getLayeredPane();
        if (lp == null || lp.getWidth() <= 0 || lp.getHeight() <= 0) return;
        Point dp = SwingUtilities.convertPoint(dock, 0, 0, lp);
        Dimension sz = card.getPreferredSize();
        int x = dp.x + (dock.getWidth() - sz.width) / 2;
        x = Math.max(8, Math.min(lp.getWidth() - sz.width - 8, x));
        int visBottom = dp.y - 8;
        int y = visBottom - (sz.height - shadowBottom);
        y = Math.max(12, y);
        card.setBounds(x, y, sz.width, sz.height);
        lp.repaint();
    }

    void positionSkillsCard() {
        positionLayeredPopover(skillsCard, SkillsCardPanel.SH_BOT);
    }

    void positionDiagnosticsCard() {
        positionLayeredPopover(diagnosticsPopover, DiagnosticsPopover.SH_BOT);
    }

    void showDiagnosticsCard(DiagnosticsData data) {
        if (data == null) return;
        dismissSkillsCard();
        dismissLiquidGlass(true);
        dismissAgentTerminal();
        if (composer != null) composer.hideQuickActions();
        closeSettings();
        if (s.mode == AppMode.VOICE) setAssistantMode();
        diagnosticsPopover.showData(
                data,
                this::dismissDiagnostics,
                (proc, cur) -> new Thread(() -> {
                    SystemKit.KillResult kr = SystemKit.killProcess(String.valueOf(proc.pid));
                    SystemKit.HealthSnapshot fresh = SystemKit.getFastHealth(true, cur != null && cur.sortByCpu);
                    SwingUtilities.invokeLater(() -> {
                        if (kr.message != null && !kr.message.isEmpty()) showCaption(kr.message, 4.5f, true);
                        showDiagnosticsCard(DiagnosticsData.health(fresh, cur != null && cur.sortByCpu, kr.message));
                    });
                }, "proton-diag-kill").start(),
                cur -> new Thread(() -> {
                    FileOrganizer.UndoResult ur = FileOrganizer.undoLast();
                    SwingUtilities.invokeLater(() -> {
                        dismissDiagnostics();
                        showCaption(ur.message, 5.5f, true);
                        MemoryToast.show("File Organizer", ur.message, 2);
                    });
                }, "proton-diag-undo").start());
        positionDiagnosticsCard();
    }

    void dismissDiagnostics() {
        if (diagnosticsPopover != null && diagnosticsPopover.isVisible()) {
            diagnosticsPopover.hidePopover();
            if (getLayeredPane() != null) getLayeredPane().repaint();
        }
    }

    void showSkillsCard() {
        if (isSkillsVisible()) {
            dismissSkillsCard();
            return;
        }
        dismissDiagnostics();
        dismissLiquidGlass(true);
        dismissAgentTerminal();
        if (composer != null) composer.hideQuickActions();
        closeSettings();
        if (s.mode == AppMode.VOICE) setAssistantMode();
        skillsCard.showSkills(
                SkillStore.list(),
                this::dismissSkillsCard,
                (sp, nextEnabled) -> {
                    String name = SkillStore.str(sp.get("name"));
                    brain.setSkillEnabled(name, nextEnabled);
                    skillsCard.refreshSkills(SkillStore.list());
                    positionSkillsCard();
                },
                sp -> {
                    String name = SkillStore.str(sp.get("name"));
                    brain.deleteSkill(name);
                    skillsCard.refreshSkills(SkillStore.list());
                    positionSkillsCard();
                },
                sp -> {
                    dismissSkillsCard();
                    new Thread(() -> {
                        String msg = RoutineEngine.run(sp, brain, p -> SwingUtilities.invokeLater(() -> showCaption(p, 3.5f, true)));
                        SwingUtilities.invokeLater(() -> {
                            showCaption(msg, 5.5f, true);
                            if (isSkillsVisible()) {
                                skillsCard.refreshSkills(SkillStore.list());
                                positionSkillsCard();
                            }
                        });
                    }, "proton-routine-run").start();
                });
        positionSkillsCard();
    }

    QuickSummonBar ensureQuickSummonBar() {
        if (quickSummonBar == null) quickSummonBar = new QuickSummonBar(this, brain);
        return quickSummonBar;
    }

    void toggleQuickSummon(GlobalHotkeyHook.WindowContext ctx) {
        ensureQuickSummonBar().summon(ctx);
    }

    private void handleProactiveTriggerAction(String actionId) {
        if ("dim_40".equals(actionId)) {
            new Thread(() -> {
                String msg = SystemKit.setBrightness(40);
                SwingUtilities.invokeLater(() -> showCaption(msg, 4.5f, true));
            }, "proton-toast-dim").start();
        } else if ("organize_downloads".equals(actionId)) {
            new Thread(() -> {
                FileOrganizer.OrganizeResult res = FileOrganizer.organize("Downloads");
                SwingUtilities.invokeLater(() -> {
                    showFromTray();
                    showDiagnosticsCard(DiagnosticsData.organize(res));
                    showCaption(res.summaryText, 5.0f, true);
                });
            }, "proton-toast-organize").start();
        } else if ("inspect_ram".equals(actionId) || "inspect_cpu".equals(actionId)) {
            final boolean byCpu = "inspect_cpu".equals(actionId);
            final SystemKit.HealthSnapshot fast = SystemKit.getFastHealth(false, byCpu);
            SwingUtilities.invokeLater(() -> {
                showFromTray();
                showDiagnosticsCard(DiagnosticsData.health(fast, byCpu, ""));
            });
            new Thread(() -> {
                SystemKit.HealthSnapshot full = SystemKit.getFastHealth(true, byCpu);
                SwingUtilities.invokeLater(() -> {
                    if (isDiagnosticsVisible()) showDiagnosticsCard(DiagnosticsData.health(full, byCpu, ""));
                });
            }, "proton-toast-inspect").start();
        }
    }

    void dismissSkillsCard() {
        if (skillsCard != null && skillsCard.isVisible()) {
            skillsCard.hideSkills();
            if (getLayeredPane() != null) getLayeredPane().repaint();
        }
    }

    void minimizeWindow() { setExtendedState(Frame.ICONIFIED); }

    void toggleMaximize() {
        if (maximized) {
            maximized = false;
            shell.setMaximized(false);
            setBounds(normalBounds);
        } else {
            normalBounds = getBounds();
            Rectangle r;
            GraphicsConfiguration gc = getGraphicsConfiguration();
            if (gc != null) {
                Rectangle sb = gc.getBounds();
                Insets in = Toolkit.getDefaultToolkit().getScreenInsets(gc);
                r = new Rectangle(sb.x + in.left, sb.y + in.top,
                                  sb.width - in.left - in.right,
                                  sb.height - in.top - in.bottom);
            } else {
                r = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
            }
            maximized = true;
            shell.setMaximized(true);
            setBounds(r);
        }
        updateWindowShape();
        titleBar.repaint();
        shell.revalidate();
        shell.repaint();
    }

    void restoreForDrag(Point cur, double ratio, int yInBar) {
        maximized = false;
        shell.setMaximized(false);
        Rectangle nb = normalBounds;
        setBounds(cur.x - (int) (nb.width * ratio),
                  cur.y - ResizePanel.B - yInBar,
                  nb.width, nb.height);
        updateWindowShape();
        titleBar.repaint();
        shell.revalidate();
    }

    private void wireEvents() {
        JRootPane rp = getRootPane();
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
          .put(KeyStroke.getKeyStroke("ESCAPE"), "esc");
        rp.getActionMap().put("esc", new AbstractAction() {
            public void actionPerformed(ActionEvent e) {
                if (settingsPanel != null && settingsPanel.isVisible()) { closeSettings(); return; }
                // Action Pill HUD: Escape aborts the task and restores immediately.
                if (s.companionMode || s.abortTask) {
                    abortCompanion();
                    if (s.mode == AppMode.VOICE) setAssistantMode();
                    return;
                }
                if (actionPill != null && actionPill.isVisible()) {
                    abortCompanion();
                    if (s.mode == AppMode.VOICE) setAssistantMode();
                    return;
                }
                // Voice Mode exit: cancel listening, restore dock, back to Assistant.
                if (s.mode == AppMode.VOICE) { setAssistantMode(); return; }
                if (composer.isQuickActionsVisible()) { composer.hideQuickActions(); return; }
                if (isTerminalVisible()) {
                    if (agentTerminal.isInputFocused()) { rp.requestFocusInWindow(); return; }
                    dismissAgentTerminal();
                    return;
                }
                if (isDiagnosticsVisible()) { dismissDiagnostics(); return; }
                if (isSkillsVisible()) { dismissSkillsCard(); return; }
                if (isLiquidGlassVisible()) { dismissLiquidGlass(false); return; }
                if (s.composerExpanded) collapseComposer();
                else closeRequest();
            }
        });
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
          .put(KeyStroke.getKeyStroke('/'), "focusInput");
        rp.getActionMap().put("focusInput", new AbstractAction() {
            public void actionPerformed(ActionEvent e) {
                if (s.mode == AppMode.VOICE) return; // voice stage has no text bar
                expandComposer();
                composer.input.requestFocusInWindow();
            }
        });
        int cmdMask = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
          .put(KeyStroke.getKeyStroke(KeyEvent.VK_S, cmdMask | InputEvent.SHIFT_DOWN_MASK), "regionSnip");
        rp.getActionMap().put("regionSnip", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { startRegionSnip(); }
        });
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
          .put(KeyStroke.getKeyStroke(KeyEvent.VK_C, cmdMask | InputEvent.SHIFT_DOWN_MASK), "quickClip");
        rp.getActionMap().put("quickClip", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { toggleClipboardQuickActions(); }
        });
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
          .put(KeyStroke.getKeyStroke(KeyEvent.VK_T, cmdMask | InputEvent.SHIFT_DOWN_MASK), "toggleTermShiftT");
        rp.getActionMap().put("toggleTermShiftT", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { toggleAgentTerminal(); }
        });
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
          .put(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_QUOTE, cmdMask), "toggleTermTilde");
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
          .put(KeyStroke.getKeyStroke(KeyEvent.VK_BACK_QUOTE, cmdMask | InputEvent.SHIFT_DOWN_MASK), "toggleTermShiftTilde");
        rp.getActionMap().put("toggleTermTilde", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { toggleAgentTerminal(); }
        });
        rp.getActionMap().put("toggleTermShiftTilde", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { toggleAgentTerminal(); }
        });
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
          .put(KeyStroke.getKeyStroke(KeyEvent.VK_V, cmdMask), "windowPaste");
        rp.getActionMap().put("windowPaste", new AbstractAction() {
            public void actionPerformed(ActionEvent e) {
                if (s.mode == AppMode.VOICE) return;
                if (composer.tryPasteFromClipboard()) {
                    expandComposer();
                    composer.input.requestFocusInWindow();
                }
            }
        });
        rp.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
          .put(KeyStroke.getKeyStroke(KeyEvent.VK_SPACE, InputEvent.ALT_DOWN_MASK | InputEvent.SHIFT_DOWN_MASK), "toggleLive");
        rp.getActionMap().put("toggleLive", new AbstractAction() {
            public void actionPerformed(ActionEvent e) { toggleProtonLive(); }
        });
        escDoubleTapListener = ev -> {
            if (ev instanceof KeyEvent ke && ke.getID() == KeyEvent.KEY_PRESSED && ke.getKeyCode() == KeyEvent.VK_ESCAPE) {
                long now = System.currentTimeMillis();
                boolean active = s.companionMode || s.thinking || s.missionActive || ProtonLiveController.isActive();
                if (now - lastAwtEscMs <= 1000L && active) {
                    lastAwtEscMs = 0L;
                    AppState.abortAndPurge("Stopped (Double-Esc)");
                } else {
                    lastAwtEscMs = now;
                }
            }
        };
        try { Toolkit.getDefaultToolkit().addAWTEventListener(escDoubleTapListener, AWTEvent.KEY_EVENT_MASK); } catch (Throwable ignored) {}
        installDropTargets();
    }

    /* ---- Strict mode separation: Assistant workstation vs. Voice coworker ---- */

    /** Assistant Mode: full workstation, single-turn mic, dock/composer visible. */
    void setAssistantMode() {
        if (s.mode == AppMode.ASSISTANT && !s.micActive && dock.isVisible()) {
            rail.setModeMarker(0);
            return;
        }
        s.mode = AppMode.ASSISTANT;
        s.continuousVoice = false;
        queryGen++; // invalidate pending STT / brain turns from Voice Mode
        try { brain.stopSpeaking(); } catch (Throwable ignored) {}
        MicCapture t = micThread;
        micThread = null;
        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.targetLevel = 0f;
        if (t != null) t.stopCapture();
        composer.mic.setActive(false);
        if (!dock.isVisible()) {
            dock.setVisible(true);
            dock.revalidate();
            dock.repaint();
        }
        rail.setModeMarker(0);
        s.transcript = "\u201C assistant mode \u201D";
        s.transcriptTtl = 2f;
    }

    /** Voice Mode: dedicated voice stage, dock hidden, continuous auto-rearm loop. */
    void setVoiceMode() {
        dismissPopovers();
        if (s.mode == AppMode.VOICE) {
            if (!s.micActive) startMic(); // re-arm if idle
            rail.setModeMarker(1);
            return;
        }
        s.mode = AppMode.VOICE;
        s.continuousVoice = true;
        collapseComposer();
        if (dock.isVisible()) {
            dock.setVisible(false);
            dock.revalidate();
            dock.repaint();
        }
        rail.setModeMarker(1);
        s.transcript = "\u201C voice mode -- listening \u201D";
        s.transcriptTtl = 3f;
        startMic(); // immediately begins listening upon switching
    }

    /* ---- Floating Action Pill HUD lifecycle ---- */

    private static String formatPillLabel(String action, String target) {
        String a = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        String t = target == null ? "" : target.trim();
        if (!t.isEmpty()) {
            if ("focus".equals(a) || "openapp".equals(a)) return "Focusing " + t;
            if ("openurl".equals(a)) return "Opening " + t;
            if ("gui".equals(a)) return t;
            if ("type".equals(a)) return "Typing text";
            if ("hotkey".equals(a) || "key".equals(a)) return "Pressing " + t;
            if ("shell".equals(a) || "cmd".equals(a)) return "Running command";
            if ("wait".equals(a)) return "Waiting";
        }
        if (a.isEmpty()) return t.isEmpty() ? "Working" : t;
        String cap = Character.toUpperCase(a.charAt(0)) + a.substring(1);
        return t.isEmpty() ? cap : (cap + " " + t);
    }

    private void wireCompanionHooks() {
        final ProtonFrame self = this;
        brain.companion = new Brain.CompanionHooks() {
            public boolean shouldAccompany(int stepCount) {
                return !siriActive && stepCount > 0;
            }
            public void enter(int totalSteps) { self.enterCompanionMode(totalSteps); }
            public void onStep(int index, int total, String action, String target) {
                if (s.missionActive) {
                    String msg = target == null ? "" : target.trim();
                    if (!msg.isEmpty()) s.companionSublabel = formatPillLabel(action, msg);
                } else {
                    s.companionStep = index + 1;
                    s.companionTotal = total;
                    s.companionLabel = formatPillLabel(action, target);
                }
                ActionPillOverlay p = actionPill;
                if (p != null) SwingUtilities.invokeLater(p::repaint);
            }
            public void onMissionHud(String headline, String subtitle) {
                s.missionActive = true;
                if (headline != null && !headline.trim().isEmpty()) s.companionLabel = headline.trim();
                s.companionSublabel = subtitle == null ? "" : subtitle.trim();
                ActionPillOverlay p = actionPill;
                if (p != null) SwingUtilities.invokeLater(p::repaint);
            }
            public void onPause(boolean paused, String reason) {
                s.companionPaused = paused;
                if (!paused) s.companionConfirmMode = false;
                if (reason != null && !reason.trim().isEmpty()) {
                    if (s.missionActive) s.companionSublabel = reason.trim();
                    else s.companionLabel = reason.trim();
                }
                ActionPillOverlay p = actionPill;
                if (p != null) SwingUtilities.invokeLater(p::repaint);
            }
            public void onConfirmPause(String reason) {
                s.companionConfirmMode = true;
                s.companionPaused = true;
                String msg = (reason == null || reason.trim().isEmpty())
                        ? "Confirm sensitive action before continuing" : reason.trim();
                if (!s.missionActive) s.companionLabel = "Confirm sensitive action";
                s.companionSublabel = msg;
                SwingUtilities.invokeLater(() -> {
                    ActionPillOverlay p = ensureActionPill();
                    if (!p.isVisible()) p.showOverlay();
                    else p.repaint();
                });
            }
            public boolean isPaused() { return s.companionPaused; }
            public void onDone() {
                s.companionDone = true;
                s.companionDoneTime = System.currentTimeMillis();
                ActionPillOverlay p = actionPill;
                if (p != null) SwingUtilities.invokeLater(p::repaint);
            }
            public void exit(boolean completed) { self.exitCompanionMode(completed); }
            public boolean isAborted() { return s.abortTask; }
        };
    }

    private ActionPillOverlay ensureActionPill() {
        if (actionPill == null) {
            actionPill = new ActionPillOverlay(s, this::abortCompanion, this::showFromTray, this::resumeCompanion);
        }
        return actionPill;
    }

    void resumeCompanion() {
        HumanCursor.syncLastPointerFromScreen();
        s.companionPaused = false;
        s.companionConfirmMode = false;
        if (s.missionActive) s.companionSublabel = "Resuming...";
        else s.companionLabel = "Resuming...";
        ActionPillOverlay p = actionPill;
        if (p != null) SwingUtilities.invokeLater(p::repaint);
    }

    void restoreFromCompanion() {
        Runnable r = () -> {
            if (inTray) return;
            if (!isVisible()) {
                setVisible(true);
                setExtendedState(maximized ? Frame.MAXIMIZED_BOTH : Frame.NORMAL);
                updateWindowShape();
                toFront();
                requestFocus();
            } else if ((getExtendedState() & Frame.ICONIFIED) != 0) {
                setExtendedState(maximized ? Frame.MAXIMIZED_BOTH : Frame.NORMAL);
                toFront();
            }
        };
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }

    /** Called (any thread) after plan parse, before first Step: hide frame & show Action Pill. */
    void enterCompanionMode(int totalSteps) {
        s.abortTask = false;
        s.companionPaused = false;
        s.companionConfirmMode = false;
        s.companionDone = false;
        s.companionMode = true;
        s.missionActive = false;
        s.companionStep = 0;
        s.companionTotal = totalSteps;
        s.companionLabel = "Starting...";
        s.companionSublabel = "";
        SwingUtilities.invokeLater(() -> {
            closeSettings();
            setThinking(true);
            companionWasVisible = isVisible() && (getExtendedState() & Frame.ICONIFIED) == 0;
            if (isVisible()) {
                setVisible(false);
            }
            ensureActionPill().showOverlay();
        });
    }

    /** Called when steps finish: flash emerald Done dot (~900ms) and hide without popping ProtonFrame. */
    void exitCompanionMode(boolean completed) {
        s.companionMode = false;
        s.missionActive = false;
        s.companionPaused = false;
        s.companionConfirmMode = false;
        s.abortTask = false;
        SwingUtilities.invokeLater(() -> {
            setThinking(false);
            if (completed) {
                s.companionDone = true;
                s.companionDoneTime = System.currentTimeMillis();
                s.companionLabel = "Done";
                s.companionSublabel = "";
                if (actionPill != null) actionPill.showDoneThenHide();
            } else {
                s.companionDone = false;
                s.companionSublabel = "";
                if (actionPill != null) actionPill.hideOverlay();
                if (companionWasVisible) restoreFromCompanion();
            }
        });
    }

    /** Stop button / Escape: abort background execution and restore ProtonFrame now. */
    void abortCompanion() {
        AppState.abortAndPurge("Task aborted");
        s.abortTask = true;
        s.companionPaused = false;
        s.companionConfirmMode = false;
        s.missionActive = false;
        s.companionSublabel = "";
        queryGen++;
        try { NetKit.abortAll(); } catch (Throwable ignored) {}
        try { brain.stopSpeaking(); } catch (Throwable ignored) {}
        s.companionMode = false;
        s.companionDone = false;
        SwingUtilities.invokeLater(() -> {
            setThinking(false);
            if (actionPill != null) actionPill.hideOverlay();
            restoreFromCompanion();
        });
    }

    /* ---------- Settings card ---------- */

    void toggleSettings() {
        dismissPopovers();
        if (settingsPanel != null && settingsPanel.isVisible()) { closeSettings(); return; }
        if (settingsPanel == null) {
            settingsPanel = new SettingsPanel(Prefs.getBool("wake", false),
                    on -> setWakeEnabled(on), this::closeSettings,
                    NoiseSuppressor.level, lvl -> setNoiseLevel(lvl),
                    () -> {
                        closeSettings();
                        new SetupWindow(true).setVisible(true);
                    },
                    this::shutdown);
            getLayeredPane().add(settingsPanel, JLayeredPane.POPUP_LAYER);
        }
        settingsPanel.setWake(Prefs.getBool("wake", false));
        settingsPanel.setNoise(NoiseSuppressor.level);
        settingsPanel.refreshLocalAiState();
        settingsPanel.refreshMissionState();
        settingsPanel.refreshVisionState();
        settingsPanel.refreshTrayState();
        IconButton gear = rail.btns[3];
        Point p = SwingUtilities.convertPoint(gear, gear.getWidth() + 14, 0, getLayeredPane());
        Dimension d = settingsPanel.getPreferredSize();
        int maxH = Math.max(300, getLayeredPane().getHeight() - 16);
        int h = Math.min(Math.min(556, d.height), maxH);
        int y = Math.max(8, Math.min(p.y, getLayeredPane().getHeight() - h - 8));
        settingsPanel.setBounds(p.x, y, d.width, h);
        settingsPanel.setVisible(true);
        settingsPanel.doLayout();
        getLayeredPane().repaint();
    }

    void openSettingsAtLocalAi() {
        if (settingsPanel == null || !settingsPanel.isVisible()) {
            toggleSettings();
        }
        if (settingsPanel != null) {
            settingsPanel.scrollToLocalAi();
            LocalAiKit.detectAsync(null);
        }
    }

    /** 0 = off, 1 = normal, 2 = strong; applies instantly to every microphone path and is remembered. */
    void setNoiseLevel(int lvl) {
        lvl = Math.max(0, Math.min(2, lvl));
        NoiseSuppressor.level = lvl;
        Prefs.setInt("noise", lvl);
    }

    void closeSettings() {
        if (settingsPanel != null && settingsPanel.isVisible()) {
            settingsPanel.setVisible(false);
            getLayeredPane().repaint();
        }
        rail.setModeMarker(s.mode == AppMode.VOICE ? 1 : 0);
    }

    /* ---------- Wake word ("Hey Proton") + system tray ---------- */

    private void setWakeEnabled(boolean on) {
        Prefs.setBool("wake", on);
        if (on) {
            startWake();
            s.transcript = "\u201C wake word on -- say Hey Proton \u201D";
        } else {
            if (escDoubleTapListener != null) {
            try { Toolkit.getDefaultToolkit().removeAWTEventListener(escDoubleTapListener); } catch (Throwable ignored) {}
            escDoubleTapListener = null;
        }
        try { TargetRingOverlay.hideImmediate(); } catch (Throwable ignored) {}
        stopWake();
            if (!ProtonTray.minimizeToTray) removeTray();
            s.transcript = "\u201C wake word off \u201D";
        }
        s.transcriptTtl = 3.5f;
    }

    private void startWake() {
        ensureTray();
        if (wake == null || !wake.isAlive()) {
            wake = new WakeListener(brain, new WakeListener.Cb() {
                public boolean canListen() {
                    return Prefs.getBool("wake", false) && !s.micActive && !s.speaking
                            && !s.thinking && !s.companionMode && s.mode != AppMode.VOICE
                            && !siriActive;
                }
                public void onWake(String remainder) {
                    SwingUtilities.invokeLater(() -> wakeUp(remainder));
                }
            });
            wake.start();
        }

        // Global "hold W" activation (works while Proton is closed to the tray).
        if (wHotkey == null || !wHotkey.isAlive()) {
            wHotkey = new WHotkey(new WHotkey.Cb() {
                public boolean armed() { return openFromWKeyAllowed(); }
                public void triggered() {
                    SwingUtilities.invokeLater(() -> wakeUp(null));
                }
            });
            wHotkey.start();
        }
    }

    private void stopWake() {
        WakeListener w = wake;
        wake = null;
        if (w != null) w.shutdownListener();
        WHotkey k = wHotkey;
        wHotkey = null;
        if (k != null) k.shutdownHotkey();
    }

    /** The long-press-W shortcut only fires while Proton is in the background. */
    private boolean openFromWKeyAllowed() {
        if (!Prefs.getBool("wake", false)) return false;
        if (siriActive || s.micActive || s.speaking || s.thinking) return false;
        if (s.companionMode) return false;
        try {
            if (isVisible() && (getExtendedState() & Frame.ICONIFIED) == 0) return false;
        } catch (Throwable ignored) {}
        return true;
    }

    /**
     * "Hey Proton" heard: awaken the Siri-style floating overlay instead of
     * opening the main window. The overlay runs its own mic -> STT -> Brain
     * loop so the animation and AI work independently.
     */
    private void wakeUp(String remainder) {
        if (siriActive) return;
        // Take over cleanly from any main-window mic, speech or pending turn.
        queryGen++;
        try { if (wake != null) wake.releaseMic(); } catch (Throwable ignored) {}
        if (s.micActive) cancelMic(null);
        try { brain.stopSpeaking(); } catch (Throwable ignored) {}
        s.speaking = false;
        s.abortTask = false;
        setThinking(false);
        if (siri == null) siri = new SiriOverlay(this, s, brain);
        siri.activate(remainder);
    }

    /** True while the main window's own ticker is already advancing shared S. */
    boolean isAnimatingForSiri() {
        return !inTray; // tick() only skips its animation work while parked in the tray
    }

    /** The wake overlay finished its dissolve; Proton keeps listening silently. */
    void onSiriFinished() {
        siriActive = false;
        lastNanos = System.nanoTime();
    }

    void toggleProtonLive() {
        if (!ProtonLiveController.isActive()) {
            if (s.micActive) cancelMic(null);
            if (s.mode == AppMode.VOICE) setAssistantMode();
            try { brain.stopSpeaking(); } catch (Throwable ignored) {}
        }
        ProtonLiveController.toggle(this);
    }

    void ensureTray() {
        ProtonTray.install(
                this::showFromTray,
                () -> toggleQuickSummon(GlobalHotkeyHook.getActiveWindowContext()),
                this::toggleProtonLive,
                this::shutdown);
    }

    private void removeTray() {
        ProtonTray.remove();
    }

    boolean isInTray() { return inTray; }

    public void bootIntoTray() {
        ensureTray();
        if (!ProtonTray.isInstalled()) {
            setVisible(true);
            return;
        }
        inTray = true;
        if (ticker != null && ticker.isRunning()) ticker.stop();
        if (orb != null) orb.pauseLoop();
        setVisible(false);
    }

    /** Close button / Escape: hide to System Tray when resident mode or wake word is active; else quit cleanly. */
    void closeRequest() {
        if ((ProtonTray.minimizeToTray || Prefs.getBool("wake", false)) && SystemTray.isSupported()) {
            hideToTray(false);
        } else {
            shutdown();
        }
    }

    private void hideToTray() { hideToTray(false); }

    private void hideToTray(boolean silentBoot) {
        ensureTray();
        if (!ProtonTray.isInstalled()) { shutdown(); return; }
        closeSettings();
        // A live Siri wake conversation owns the mic/speech; just hide the frame.
        if (!siriActive) {
            queryGen++;
            try { brain.stopSpeaking(); } catch (Throwable ignored) {}
            if (s.mode == AppMode.VOICE) setAssistantMode();
            if (s.micActive) cancelMic(null);
            s.speaking = false;
            setThinking(false);
        }
        inTray = true;
        if (ticker != null && ticker.isRunning()) ticker.stop();
        if (orb != null) orb.pauseLoop();
        setVisible(false);
        if (!silentBoot && !trayNoticeShown) {
            trayNoticeShown = true;
            try {
                ProactiveToast.show(
                        "Running in Background",
                        "PROTON is running in the background \u00B7 Press " + GlobalHotkeyHook.activeBindingLabel + " anytime",
                        "Open",
                        0,
                        () -> SwingUtilities.invokeLater(this::showFromTray));
            } catch (Throwable ignored) {}
        }
    }

    public void showFromTray() {
        boolean wasHidden = inTray || !isVisible() || ((getExtendedState() & Frame.ICONIFIED) != 0);
        inTray = false;
        lastNanos = System.nanoTime();
        try {
            if (!isVisible()) setVisible(true);
            setExtendedState(maximized ? Frame.MAXIMIZED_BOTH : Frame.NORMAL);
            updateWindowShape();
            if (!s.companionMode) {
                setAlwaysOnTop(true);
                toFront();
                requestFocus();
                setAlwaysOnTop(false);
            } else {
                toFront();
            }
        } catch (Throwable ignored) {}
        if (ticker != null && !ticker.isRunning()) ticker.start();
        if (orb != null) orb.resumeLoop();
        if (wasHidden) repaint();
    }

    void shutdown() {
        ProtonLiveController.removeStateListener(liveStateListener);
        try { ProtonLiveController.stopActive(); } catch (Throwable ignored) {}
        if (outsideClickListener != null) {
            try { Toolkit.getDefaultToolkit().removeAWTEventListener(outsideClickListener); } catch (Throwable ignored) {}
            outsideClickListener = null;
        }
        try { TargetRingOverlay.hideImmediate(); } catch (Throwable ignored) {}
        stopWake();
        removeTray();
        try { TargetRingOverlay.hideImmediate(); } catch (Throwable ignored) {}
        if (liquidGlass != null) liquidGlass.stopTimers();
        if (ticker != null) ticker.stop();
        if (orb != null) orb.pauseLoop();
        if (micThread != null) micThread.stopCapture();
        try { NetKit.abortAll(); } catch (Throwable ignored) {}
        brain.stopSpeaking();
        try { if (brain.warmWinTts != null) brain.warmWinTts.shutdown(); } catch (Throwable ignored) {}
        try { brain.disposeIde(); } catch (Throwable ignored) {}
        try { if (actionPill != null) actionPill.disposeOverlay(); } catch (Throwable ignored) {}
        try { if (siri != null) siri.disposeOverlay(); } catch (Throwable ignored) {}
        try { if (quickSummonBar != null) quickSummonBar.disposeBar(); } catch (Throwable ignored) {}
        GlobalHotkeyHook.stop();
        UiaBridge.stop();
        TriggerMonitor.stop();
        AppState.releaseSingleInstanceLock();
        try { ProactiveToast.disposeToast(); } catch (Throwable ignored) {}
        try { ClipboardResultCard.dismiss(); } catch (Throwable ignored) {}
        dispose();
        System.exit(0);
    }

    /** Test-only: dock visibility probe (headless-safe, no side effects). */
    boolean getDockVisibleForTest() { return dock.isVisible(); }

    /** Test-only: rail visibility probe (chrome handoff check). */
    boolean getRailVisibleForTest() { return rail.isVisible(); }

    /** Test-only: full teardown without killing the JVM. */
    public void shutdownNoExitForTest() {
        ProtonLiveController.removeStateListener(liveStateListener);
        try { ProtonLiveController.stopActive(); } catch (Throwable ignored) {}
        if (outsideClickListener != null) {
            try { Toolkit.getDefaultToolkit().removeAWTEventListener(outsideClickListener); } catch (Throwable ignored) {}
            outsideClickListener = null;
        }
        if (escDoubleTapListener != null) {
            try { Toolkit.getDefaultToolkit().removeAWTEventListener(escDoubleTapListener); } catch (Throwable ignored) {}
            escDoubleTapListener = null;
        }
        try { TargetRingOverlay.hideImmediate(); } catch (Throwable ignored) {}
        if (liquidGlass != null) liquidGlass.stopTimers();
        if (ticker != null) ticker.stop();
        if (micThread != null) micThread.stopCapture();
        try { brain.stopSpeaking(); } catch (Throwable ignored) {}
        try { if (brain.warmWinTts != null) brain.warmWinTts.shutdown(); } catch (Throwable ignored) {}
        try { brain.disposeIde(); } catch (Throwable ignored) {}
        try { if (actionPill != null) actionPill.disposeOverlay(); } catch (Throwable ignored) {}
        try { if (siri != null) siri.disposeOverlay(); } catch (Throwable ignored) {}
        try { if (quickSummonBar != null) quickSummonBar.disposeBar(); } catch (Throwable ignored) {}
        GlobalHotkeyHook.stop();
        UiaBridge.stop();
        TriggerMonitor.stop();
        try { ProactiveToast.disposeToast(); } catch (Throwable ignored) {}
        try { ClipboardResultCard.dismiss(); } catch (Throwable ignored) {}
        dispose();
    }

    void expandComposer()   { s.composerExpanded = true; composer.setExpanded(true); }
    void collapseComposer() {
        if (composer.hasAttachments()) return;
        composer.hideQuickActions();
        s.composerExpanded = false;
        composer.setExpanded(false);
        composer.input.setText("");
        composer.input.transferFocus();
    }

    void toggleClipboardQuickActions() {
        dismissSkillsCard();
        dismissDiagnostics();
        if (s.mode == AppMode.VOICE) setAssistantMode();
        if (composer.isQuickActionsVisible()) {
            composer.hideQuickActions();
            return;
        }
        String clipTxt = ClipboardKit.readText();
        if (clipTxt.isEmpty()) {
            s.transcript = "\u201C Copy some text first to use Clipboard Quick Actions \u201D";
            s.transcriptTtl = 4.2f;
            expandComposer();
            composer.input.requestFocusInWindow();
            return;
        }
        expandComposer();
        composer.showQuickActions(clipTxt);
        composer.input.requestFocusInWindow();
    }

    private void showDropOverlay(boolean show) {
        if (dropHideTimer != null) dropHideTimer.stop();
        if (s.dropOverlayActive != show) {
            s.dropOverlayActive = show;
            glass.repaint();
        }
    }

    private void scheduleHideDropOverlay() {
        if (dropHideTimer == null) {
            dropHideTimer = new javax.swing.Timer(65, e -> showDropOverlay(false));
            dropHideTimer.setRepeats(false);
        }
        dropHideTimer.restart();
    }

    private void installDropTargets() {
        DropTargetAdapter listener = new DropTargetAdapter() {
            @Override public void dragEnter(DropTargetDragEvent dtde) {
                if (dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    dtde.acceptDrag(DnDConstants.ACTION_COPY);
                    showDropOverlay(true);
                } else {
                    dtde.rejectDrag();
                }
            }
            @Override public void dragOver(DropTargetDragEvent dtde) {
                if (dtde.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                    dtde.acceptDrag(DnDConstants.ACTION_COPY);
                    showDropOverlay(true);
                }
            }
            @Override public void dragExit(DropTargetEvent dte) {
                scheduleHideDropOverlay();
            }
            @Override public void drop(DropTargetDropEvent dtde) {
                showDropOverlay(false);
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
                    if (files != null && !files.isEmpty()) {
                        ok = attachFiles(files);
                    }
                } catch (Throwable ignored) {}
                dtde.dropComplete(ok);
            }
        };
        Component[] targets = {this, shell, ambient, titleBar, rail, topBar, stage, dock, composer, composer.input};
        for (Component c : targets) {
            if (c != null) new DropTarget(c, DnDConstants.ACTION_COPY, listener, true);
        }
    }

    boolean attachFiles(Collection<File> files) {
        if (files == null || files.isEmpty()) return false;
        int added = 0;
        for (File f : files) {
            Attachment att = Attachment.fromFile(f);
            if (att != null) {
                composer.addAttachment(att);
                added++;
            }
        }
        if (added > 0) {
            if (s.mode == AppMode.VOICE) setAssistantMode();
            expandComposer();
            composer.input.requestFocusInWindow();
            return true;
        }
        s.transcript = "\u201C unsupported file format (attach docs, folders, images, or code) \u201D";
        s.transcriptTtl = 3.5f;
        return false;
    }

    void openAttachDialog() {
        openAttachDialog(dock != null && dock.getAttachChip().isShowing()
                ? (Component) dock.getAttachChip()
                : (composer != null ? (Component) composer.attach : ProtonFrame.this));
    }

    void openAttachDialog(Component anchor) {
        dismissPopovers();
        Component target = anchor != null && anchor.isShowing() ? anchor : ProtonFrame.this;
        NativeFilePicker.showAttachMenu(
                ProtonFrame.this,
                target,
                0,
                0,
                true,
                null,
                null,
                picked -> {
                    if (picked != null && picked.exists()) {
                        attachFiles(Collections.singletonList(picked));
                    }
                },
                null);
    }

    void openAttachmentInIde(Attachment att) {
        if (att == null || att.isImage) return;
        new Thread(() -> brain.openAttachmentInIde(att), "proton-open-ide").start();
    }

    void startRegionSnip() {
        dismissPopovers();
        if (snipping) return;
        snipping = true;
        final boolean wasVisible = isVisible();
        if (wasVisible) setVisible(false);
        Thread th = new Thread(() -> {
            try {
                Thread.sleep(180);
                Rectangle vb = new Rectangle();
                for (GraphicsDevice gd : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
                    Rectangle gb = gd.getDefaultConfiguration().getBounds();
                    vb = vb.isEmpty() ? new Rectangle(gb) : vb.union(gb);
                }
                final Rectangle captureBounds = vb;
                final BufferedImage capture = new Robot().createScreenCapture(captureBounds);
                SwingUtilities.invokeLater(() -> {
                    if (wasVisible && !isVisible()) {
                        setVisible(true);
                    }
                    SnipOverlay overlay = new SnipOverlay(ProtonFrame.this, captureBounds, capture, crop -> {
                        try {
                            if (wasVisible) {
                                setVisible(true);
                                toFront();
                                requestFocus();
                            }
                            if (crop != null) {
                                Attachment att = Attachment.forImage("snip.png", crop);
                                if (att != null) {
                                    if (s.mode == AppMode.VOICE) setAssistantMode();
                                    composer.addAttachment(att);
                                    expandComposer();
                                    composer.input.requestFocusInWindow();
                                }
                            }
                        } finally {
                            snipping = false;
                        }
                    });
                    overlay.setVisible(true);
                    overlay.toFront();
                    overlay.requestFocus();
                });
            } catch (Throwable ex) {
                snipping = false;
                SwingUtilities.invokeLater(() -> {
                    if (wasVisible) { setVisible(true); toFront(); }
                    s.transcript = "\u201C snip failed: " + ex.getMessage() + " \u201D";
                    s.transcriptTtl = 4f;
                });
            }
        }, "proton-snip");
        th.setDaemon(true);
        th.start();
    }

    private float simLevel(double dt) {
        s.simPhase += dt;
        double a = Math.abs(Math.sin(s.simPhase * 2.1));
        double b = Math.abs(Math.sin(s.simPhase * 5.7 + 1.3));
        double c = Math.abs(Math.sin(s.simPhase * 11.3 + 0.7));
        float v = (float) (
            (0.12 + a * 0.30 + b * 0.12 + c * 0.05) *
            (0.62 + Math.random() * 0.38));
        if (v < 0.08f) v = 0.08f;
        if (v > 1f)    v = 1f;
        return v;
    }

    private void tick() {
        long now = System.nanoTime();
        double dt = (now - lastNanos) / 1e9;
        lastNanos = now;
        if (dt > 0.05) dt = 0.05;
        if (dt < 0)    dt = 0.016;
        if (inTray || !isShowing() || (getExtendedState() & Frame.ICONIFIED) != 0) return; // hidden/minimized: zero CPU work

        if (s.micActive) {
            float sim = simLevel(dt);
            if (s.micLive) s.targetLevel = Math.max(s.liveLevel, 0.06f + sim * 0.10f);
            else           s.targetLevel = sim;
        } else if (s.speaking) {
            s.targetLevel = simLevel(dt) * 0.95f;
        } else {
            s.targetLevel = 0f;
        }

        float k = s.targetLevel > s.level ? 0.34f : 0.070f;
        s.level += (s.targetLevel - s.level) * k;
        if (s.level < 0.0005f) s.level = 0f;

        float tp = s.thinking ? 1f : 0f;
        float rate = s.thinking ? 1.9f : 2.6f;
        s.thinkPhase += (tp - s.thinkPhase) * Math.min(1f, (float)(dt * rate));
        if (Math.abs(s.thinkPhase - tp) < 0.002f) s.thinkPhase = tp;
        // Companion bot working animation: accelerate orbital runners.
        double workBoost = s.companionMode ? 2.4 : 1.0;
        if (s.thinking) s.thinkTime += dt * (s.companionMode ? 2.5 : 1.0);

        s.noiseT   += dt * workBoost * (0.80 + s.level * 2.6 + s.thinkPhase * 0.45);
        s.rotY     += dt * workBoost * (0.14 + s.level * 0.62) * (1 - s.thinkPhase * 0.72);
        s.ringTime += dt * workBoost;

        float ce = s.composerExpanded ? 1f : 0f;
        s.composerExpand += (ce - s.composerExpand) * Math.min(1f, (float)(dt * 7.5));
        if (Math.abs(s.composerExpand - ce) < 0.002f) s.composerExpand = ce;

        if (s.transcriptTtl > 0f) {
            s.transcriptTtl -= (float) dt;
            if (s.transcriptTtl < 0f) s.transcriptTtl = 0f;
        }
        float tTarget = s.transcriptTtl > 0f ? 1f : 0f;
        s.transcriptAlpha += (tTarget - s.transcriptAlpha) * Math.min(1f, (float)(dt * 4.5));
        float hTarget = 1f - s.transcriptAlpha;
        s.hintAlpha += (hTarget - s.hintAlpha) * Math.min(1f, (float)(dt * 4.5));

        if (composer.mic.active != s.micActive) composer.mic.setActive(s.micActive);
        // Rail markers strictly reflect operating mode (Assistant vs. Voice),
        // never transient mic level -- managed by setAssistantMode/setVoiceMode.
        int wantMarker = (s.mode == AppMode.VOICE) ? 1 : 0;
        if (rail.getModeMarker() != wantMarker) rail.setModeMarker(wantMarker);

        dock.doLayout();
        composer.doLayout();

        orb.repaint();
        status.repaint();
        dock.repaint();

        long hash = (s.thinking ? 1L : 0L) | (s.micActive ? 2L : 0L)
                  | (s.micLive ? 4L : 0L) | (s.speaking ? 8L : 0L)
                  | (s.micHeard ? (1L << 20) : 0L)
                  | (s.companionMode ? (1L << 21) : 0L) | (s.companionDone ? (1L << 22) : 0L)
                  | ((long)(s.composerExpand * 8) << 4);
        if (hash != s.lastStatusHash) {
            s.lastStatusHash = hash;
            rail.repaint();
            topBar.repaint();
            stage.headline.repaint();
        }
    }

    /* ---------- microphone / voice assistant ---------- */

    void toggleMic() {
        if (s.mode == AppMode.VOICE) {
            // Voice Mode owns the mic loop; manual toggles are no-ops.
            if (!s.micActive) startMic();
            return;
        }
        // Assistant Mode: single-turn utterance, no auto-rearm.
        if (s.micActive) stopMic();      // send what has been said right now
        else startMic();
    }

    private void startMic() {
        // barge-in: silence any reply and invalidate pending ones
        queryGen++;
        brain.stopSpeaking();
        Brain.refreshContextAsync();   // foreground window + open apps are ready by the time you finish speaking
        s.speaking = false;
        if (s.thinking) setThinking(false);

        if (!brain.hasGoogle()) {
            s.transcript = "\u201C add a free Google key in Settings for voice input \u201D";
            s.transcriptTtl = 6f;
            return;
        }

        s.micActive = true;
        s.micLive = false;
        s.micHeard = false;
        s.micStart = System.currentTimeMillis();
        s.micLastData = 0L;
        s.liveLevel = 0f;
        s.targetLevel = 0.65f;

        final MicCapture mc = new MicCapture(s, new MicListener() {
            public void onSpeechEnd(MicCapture src) {
                SwingUtilities.invokeLater(() -> { if (micThread == src) stopMic(); });
            }
            public void onNoSpeech(MicCapture src) {
                SwingUtilities.invokeLater(() -> {
                    if (micThread == src) {
                        cancelMic("\u201C I didn't hear anything \u201D");
                        // Voice Mode loops without manual presses; silence re-arms.
                        if (s.mode == AppMode.VOICE) rearmVoiceAfterPause(250, queryGen);
                    }
                });
            }
            public void onFail(MicCapture src) {
                SwingUtilities.invokeLater(() -> {
                    // Hardware failure: surface the message, do not hot-loop a dead mic.
                    if (micThread == src) cancelMic("\u201C microphone unavailable \u201D");
                });
            }
        });
        micThread = mc;
        mc.start();

        composer.mic.setActive(true);
    }

    /**
     * Voice Mode hands-free loop helper. May be called from any background
     * thread: pauses off-EDT, then re-arms the listener on the EDT only if
     * still in Voice Mode for the same generation.
     */
    private void rearmVoiceAfterPause(long pauseMs, int gen) {
        if (s.mode != AppMode.VOICE || !s.continuousVoice) return;
        new Thread(() -> {
            try { Thread.sleep(pauseMs); } catch (InterruptedException ignored) { return; }
            if (gen != queryGen) return;
            if (s.mode != AppMode.VOICE || !s.continuousVoice || s.micActive) return;
            SwingUtilities.invokeLater(() -> {
                if (gen != queryGen) return;
                if (s.mode != AppMode.VOICE || !s.continuousVoice || s.micActive) return;
                startMic();
            });
        }, "voice-rearm").start();
    }

    private void cancelMic(String msg) {
        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.targetLevel = 0f;
        composer.mic.setActive(false);
        MicCapture t = micThread;
        micThread = null;
        if (t != null) t.stopCapture();
        if (msg != null) {
            s.transcript = msg;
            s.transcriptTtl = 3.5f;
        }
    }

    private void stopMic() {
        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.targetLevel = 0f;
        composer.mic.setActive(false);

        final MicCapture t = micThread;
        micThread = null;
        if (t == null) return;

        final int gen = queryGen;

        new Thread(() -> {
            byte[] pcm = t.stopAndGetAudio();
            t.stopCapture();
            if (pcm == null || pcm.length < 6000) {
                SwingUtilities.invokeLater(() -> {
                    if (gen != queryGen) return;
                    s.transcript = "\u201C heard nothing \u201D";
                    s.transcriptTtl = 3f;
                });
                // Assistant single-turn stops here; Voice Mode listens again.
                if (s.mode == AppMode.VOICE) rearmVoiceAfterPause(250, gen);
                return;
            }
            try {
                if (!brain.hasGoogle()) {
                    SwingUtilities.invokeLater(() -> {
                        if (gen != queryGen) return;
                        setThinking(false);
                        s.transcript = "\u201C add a free Google key in Settings for voice input \u201D";
                        s.transcriptTtl = 6f;
                    });
                    return;
                }
                SwingUtilities.invokeLater(() -> { if (gen == queryGen) setThinking(true); });
                String text = brain.transcribe(pcm);
                if (gen != queryGen) return;
                if (text == null || text.trim().length() < 2) {
                    SwingUtilities.invokeLater(() -> {
                        if (gen != queryGen) return;
                        setThinking(false);
                        s.transcript = "\u201C no speech detected \u201D";
                        s.transcriptTtl = 3f;
                    });
                    if (s.mode == AppMode.VOICE) rearmVoiceAfterPause(250, gen);
                    return;
                }
                final String t2 = text.trim();
                SwingUtilities.invokeLater(() -> { if (gen == queryGen) submitQuery(t2); });
            } catch (Throwable ex) {
                SwingUtilities.invokeLater(() -> {
                    if (gen != queryGen) return;
                    s.transcript = "\u201C stt error: " + ex.getMessage() + " \u201D";
                    s.transcriptTtl = 5f;
                    setThinking(false);
                });
                if (s.mode == AppMode.VOICE) rearmVoiceAfterPause(500, gen);
            }
        }, "stt").start();
    }

    void setThinking(boolean on) {
        s.thinking = on;
        if (on) s.thinkTime = 0;
        rail.repaint();
        topBar.repaint();
        stage.headline.repaint();
        status.repaint();
    }

    void toggleThinking() { setThinking(!s.thinking); }

    void submitQuery(String text) {
        submitQuery(text, null);
    }

    void submitQuery(String text, List<Attachment> attachments) {
        dismissPopovers();
        final List<Attachment> atts = (attachments == null || attachments.isEmpty())
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(attachments));
        String rawText = text == null ? "" : text.trim();
        if (rawText.isEmpty() && atts.isEmpty()) return;
        boolean hasImg = false;
        for (Attachment a : atts) if (a.isImage) { hasImg = true; break; }
        final String u = !rawText.isEmpty()
                ? rawText
                : (hasImg
                        ? "Analyze, explain, or solve what is shown in this image concisely."
                        : "Summarize and explain the attached file(s).");
        final int gen = ++queryGen;
        s.abortTask = false;
        if (atts.isEmpty()) {
            showCaption(u, 4.6f, false);
        } else {
            StringBuilder lbl = new StringBuilder("[");
            for (int i = 0; i < atts.size(); i++) {
                if (i > 0) lbl.append(", ");
                lbl.append(atts.get(i).name);
            }
            lbl.append("] ");
            if (!rawText.isEmpty()) lbl.append(rawText);
            showCaption(lbl.toString().trim(), 4.6f, false);
        }
        setThinking(true);
        Brain.refreshContextAsync();
        brain.earlySpeaker = spoken -> {
            final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
            try {
                brain.speak(spoken, () -> {
                    if (gen == queryGen && !done.get()) s.speaking = true;
                    SwingUtilities.invokeLater(() -> {
                        if (gen != queryGen || done.get()) return;
                        s.speaking = true;
                        showCaption(spoken, 6.5f, true);
                    });
                });
            } finally {
                done.set(true);
                s.speaking = false;
            }
        };

        new Thread(() -> {
            try {
                String reply = brain.process(u, atts);
                if (reply == null || reply.trim().isEmpty()) reply = "done.";
                final String r = reply.trim();
                if (gen != queryGen) return;
                // SPEAKING phase: orb/status reflect s.speaking via tick().
                // (If Proton already acknowledged out loud while working, only the follow-up is spoken here.)
                final boolean openGlass = (!brain.lastReplyWasActionOrLocal || brain.lastGeneratedFile != null)
                        && !isTerminalVisible()
                        && !isDiagnosticsVisible()
                        && !ClipboardResultCard.isShowingAny()
                        && (brain.lastGeneratedFile != null || LiquidGlassSheet.shouldOpenForReply(r));
                final Brain.GeneratedFileInfo genFileSnap = brain.lastGeneratedFile;
                String toSay = brain.remainingSpeech(r);
                if (openGlass && toSay != null && !toSay.trim().isEmpty()) {
                    toSay = Brain.spokenSummaryForSheet(toSay);
                }
                if (toSay == null || toSay.trim().isEmpty()) {
                    SwingUtilities.invokeLater(() -> {
                        if (gen != queryGen) return;
                        if (openGlass) {
                            showCaption("", 0f, false);
                            showLiquidGlassSheet(u, r, genFileSnap);
                        } else {
                            showCaption(r, 7.0f, true);
                        }
                        setThinking(false);
                    });
                } else {
                    final java.util.concurrent.atomic.AtomicBoolean speechDone = new java.util.concurrent.atomic.AtomicBoolean(false);
                    try {
                        brain.speak(toSay, () -> {
                            if (gen == queryGen && !speechDone.get()) s.speaking = true;
                            SwingUtilities.invokeLater(() -> {
                                if (gen != queryGen) return;
                                if (!speechDone.get()) s.speaking = true;
                                if (openGlass) {
                                    showCaption("", 0f, false);
                                    showLiquidGlassSheet(u, r, genFileSnap);
                                } else {
                                    showCaption(r, 7.0f, true);
                                }
                                setThinking(false);
                            });
                        });
                    } finally {
                        speechDone.set(true);
                        s.speaking = false;
                    }
                    if (gen == queryGen) {
                        SwingUtilities.invokeLater(() -> {
                            if (gen != queryGen) return;
                            if (s.thinking) setThinking(false);
                            s.speaking = false;
                        });
                    }
                }
                // Voice Mode hands-free loop only (Assistant mic is single-turn).
                // STANDBY (speaking=false) -> 450ms cooldown -> LISTENING (startMic).
                if (gen == queryGen && s.mode == AppMode.VOICE && s.continuousVoice && !s.micActive) {
                    try { Thread.sleep(450); } catch (InterruptedException ignored) {}
                    if (gen == queryGen && s.mode == AppMode.VOICE && s.continuousVoice && !s.micActive) {
                        SwingUtilities.invokeLater(() -> {
                            if (gen == queryGen && s.mode == AppMode.VOICE
                                    && s.continuousVoice && !s.micActive) startMic();
                        });
                    }
                }
            } catch (Throwable ex) {
                s.speaking = false;
                if (gen != queryGen) return;
                final String m = String.valueOf(ex.getMessage());
                SwingUtilities.invokeLater(() -> {
                    if (gen != queryGen) return;
                    showCaption("Error: " + m, 6.5f, true);
                    setThinking(false);
                });
                // Re-arm even after errors so the Voice Mode loop never dies.
                if (gen == queryGen && s.mode == AppMode.VOICE && s.continuousVoice && !s.micActive) {
                    try { Thread.sleep(450); } catch (InterruptedException ignored) {}
                    if (gen == queryGen && s.mode == AppMode.VOICE && s.continuousVoice && !s.micActive) {
                        SwingUtilities.invokeLater(() -> {
                            if (gen == queryGen && s.mode == AppMode.VOICE
                                    && s.continuousVoice && !s.micActive) startMic();
                        });
                    }
                }
            }
        }, "brain").start();
    }
}

@SuppressWarnings("serial")
class AmbientPanel extends JPanel {
    // Static background pre-rendered into backBuffer; rebuilt only on size or Theme change.
    private BufferedImage backBuffer;
    private int bufW = -1, bufH = -1;
    private int cacheAccentRgb = 0;

    AmbientPanel() { setOpaque(true); setBackground(new Color(0x04060C)); }

    void invalidateCache() {
        cacheAccentRgb = 0;
        backBuffer = null;
        repaint();
    }

    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        int w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;
        int accRgb = Theme.ACCENT.getRGB();
        if (backBuffer == null || w != bufW || h != bufH || accRgb != cacheAccentRgb) {
            rebuildBackBuffer(w, h, accRgb);
        }
        g.drawImage(backBuffer, 0, 0, null);
    }

    private void rebuildBackBuffer(int w, int h, int accRgb) {
        if (backBuffer == null || bufW != w || bufH != h) {
            backBuffer = new BufferedImage(Math.max(1, w), Math.max(1, h),
                    BufferedImage.TYPE_INT_ARGB);
            bufW = w; bufH = h;
        }
        cacheAccentRgb = accRgb;
        Graphics2D g2 = backBuffer.createGraphics();
        try {
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);

            Color voidBg = new Color(0x04060C);
            g2.setColor(voidBg);
            g2.fillRect(0, 0, w, h);

            // Subtle bottom-up horizon glow anchored cleanly behind composer, fading smoothly to #04060C mid-screen
            Color glowPri = Theme.mix(Theme.ACCENT_BLUE, Theme.ACCENT, 0.45f);
            Color glowSec = Theme.mix(Theme.ACCENT_INDIGO, Theme.ACCENT_BLUE, 0.35f);
            float cx = w * 0.50f;
            float cy = h * 1.06f;
            float rad = Math.max(w * 0.72f, h * 0.64f);
            g2.setPaint(new RadialGradientPaint(
                    new Point2D.Float(cx, cy), rad,
                    new float[]{0f, 0.30f, 0.62f, 1f},
                    new Color[]{
                        Theme.alpha(glowPri, 0.38),
                        Theme.alpha(glowSec, 0.18),
                        Theme.alpha(glowSec, 0.04),
                        new Color(4, 6, 12, 0)}));
            g2.fillRect(0, 0, w, h);
        } finally {
            g2.dispose();
        }
    }
}

@SuppressWarnings("serial")
class IconButton extends JComponent {
    interface Painter {
        void paint(Graphics2D g2, double cx, double cy, double size, Color c, float sw);
    }
    private final Painter painter;
    private final double  iconSize;
    private final float   strokeW;
    private final boolean hasBg;
    private final boolean railStyle;

    float   alpha  = 1f;
    boolean hover  = false;
    boolean active = false;
    private Runnable onClick;

    IconButton(Painter p, double iconSize, float strokeW, boolean hasBg, boolean railStyle) {
        this.painter = p;
        this.iconSize = iconSize;
        this.strokeW = strokeW;
        this.hasBg = hasBg;
        this.railStyle = railStyle;
        setOpaque(false);
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        addMouseListener(new MouseAdapter() {
            public void mouseEntered(MouseEvent e) { hover = true;  repaint(); }
            public void mouseExited (MouseEvent e) { hover = false; repaint(); }
            public void mouseClicked(MouseEvent e) {
                if (!SwingUtilities.isLeftMouseButton(e)) return;
                if (onClick != null) onClick.run();
            }
        });
    }

    void setActive(boolean a) { if (active == a) return; active = a; repaint(); }
    void setAlpha(float a)    { alpha = Math.max(0f, Math.min(1f, a)); repaint(); }
    void setOnClick(Runnable r) { this.onClick = r; }

    protected void paintComponent(Graphics g) {
        if (alpha < 0.02f) return;
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        int w = getWidth(), h = getHeight();
        float a = alpha;

        if (hasBg) {
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1, h - 1, 10, 10);
            if (active) {
                g2.setColor(railStyle
                        ? Theme.alpha(Theme.mix(new Color(0x141928), Theme.ACCENT, 0.10f), a)
                        : Theme.alpha(Theme.ACCENT, a * 0.14));
                g2.fill(rr);
                g2.setColor(railStyle
                        ? Theme.alpha(new Color(0x252D42), a)
                        : Theme.alpha(Theme.ACCENT, a * 0.50));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
            } else if (hover) {
                g2.setColor(railStyle
                        ? Theme.alpha(new Color(0x141928), a * 0.65)
                        : Theme.alpha(Theme.ELEVATED, a * 0.90));
                g2.fill(rr);
            }
        }

        Color icon;
        if (railStyle) {
            if (active)     icon = Theme.alpha(new Color(0xF8FAFC), a);
            else if (hover) icon = Theme.alpha(new Color(0xCBD5E1), a);
            else            icon = Theme.alpha(new Color(0x7C879E), a);
        } else {
            if (active)     icon = Theme.alpha(Theme.ACTIVE_TINT, a);
            else if (hover) icon = Theme.alpha(Theme.TEXT, a);
            else            icon = Theme.alpha(Theme.TEXT3, a);
        }
        painter.paint(g2, w / 2.0, h / 2.0, iconSize, icon, strokeW);
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class SendButton extends JComponent {
    float   alpha = 0f;
    boolean hover = false;
    private Runnable onClick;

    SendButton(Runnable onClick) {
        this.onClick = onClick;
        setOpaque(false);
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        addMouseListener(new MouseAdapter() {
            public void mouseEntered(MouseEvent e) { hover = true;  repaint(); }
            public void mouseExited (MouseEvent e) { hover = false; repaint(); }
            public void mouseClicked(MouseEvent e) {
                if (!SwingUtilities.isLeftMouseButton(e)) return;
                if (SendButton.this.onClick != null) SendButton.this.onClick.run();
            }
        });
    }

    protected void paintComponent(Graphics g) {
        if (alpha < 0.02f) return;
        Graphics2D g2 = UiKit.aa(g);
        int w = getWidth(), h = getHeight();
        float lift = hover ? -0.5f : 0f;
        RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f + lift, w - 1f, h - 1f, h, h);
        g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, Math.max(0f, Math.min(1f, alpha))));
        Color c1 = hover ? Theme.ACCENT_BLUE : Theme.CTA_START;
        Color c2 = hover ? Theme.ACCENT_INDIGO : Theme.CTA_END;
        g2.setPaint(new LinearGradientPaint(0, 0, w, h, new float[]{0f, 1f}, new Color[]{c1, c2}));
        g2.fill(rr);
        if (hover) {
            g2.setColor(Theme.alpha(Theme.ACTIVE_TINT, 0.50));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(rr);
        }

        Font f = Fnt.get(Font.BOLD, 13f);
        g2.setFont(f);
        FontMetrics fm = g2.getFontMetrics();
        String label = "Send";
        int tw = fm.stringWidth(label);
        int arrowW = 14, gap = 8;
        int total = tw + gap + arrowW;
        int tx = (w - total) / 2;
        int ty = (int) ((h + fm.getAscent() - fm.getDescent()) / 2 + lift);
        g2.setColor(Theme.CTA_TEXT);
        g2.drawString(label, tx, ty);
        Icons.arrow(g2, tx + tw + gap + arrowW / 2.0, h / 2.0 + lift, 15, Theme.CTA_TEXT, 2.2f);
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class RailPanel extends JPanel {
    private final S s;
    private final GlassOverlay glass;
    private static final int W = 74, BTN = 40, GAP = 8;
    final IconButton[] btns = new IconButton[5];
    private final String[] tips = {"Assistant", "Voice", "Clear memory", "Settings", "Collapse"};
    private int activeIndex = 0;
    private boolean brandHover = false;
    private final Rectangle brandTileR = new Rectangle(18, 13, 38, 38);

    RailPanel(S s, GlassOverlay glass) {
        this.s = s;
        this.glass = glass;
        setOpaque(false);
        setPreferredSize(new Dimension(W, 100));
        setLayout(null);
        addMouseMotionListener(new MouseMotionAdapter() {
            public void mouseMoved(MouseEvent e) {
                boolean h = brandTileR.contains(e.getPoint());
                if (h != brandHover) { brandHover = h; repaint(); }
            }
        });
        addMouseListener(new MouseAdapter() {
            public void mouseExited(MouseEvent e) {
                if (brandHover) { brandHover = false; repaint(); }
            }
        });

        IconButton.Painter[] painters = {
            Icons::assistantBot, Icons::waveform, Icons::clock, Icons::gear, Icons::panel
        };

        for (int i = 0; i < 5; i++) {
            final int idx = i;
            final IconButton b = new IconButton(painters[i], 19, 1.5f, true, true);
            b.setActive(i == 0);
            b.setOnClick(() -> {
                Window w = SwingUtilities.getWindowAncestor(RailPanel.this);
                if (!(w instanceof ProtonFrame)) return;
                ProtonFrame f = (ProtonFrame) w;
                if (idx == 4) {
                    f.collapseComposer();
                    return;
                }
                if (idx == 2) {
                    f.brain.clearSession();
                    f.s.transcript = "\u201C session memory cleared \u201D";
                    f.s.transcriptTtl = 3f;
                    return;
                }
                if (idx == 0) {
                    // Assistant Mode: workstation, single-turn mic, dock visible.
                    f.setAssistantMode();
                    return;
                }
                if (idx == 1) {
                    // Voice Mode: voice stage, dock hidden, continuous loop.
                    if (f.s.mode == AppMode.VOICE) {
                        f.toggleMic(); // already hands-free; no-op unless idle
                    } else {
                        f.setVoiceMode();
                    }
                    return;
                }
                if (idx == 3) {
                    // Settings: opens the settings card (wake word toggle).
                    f.toggleSettings();
                    return;
                }
                activeIndex = idx;
                for (int k = 0; k < 4; k++) btns[k].setActive(k == activeIndex);
            });
            b.addMouseListener(new MouseAdapter() {
                public void mouseEntered(MouseEvent e) {
                    Point p = SwingUtilities.convertPoint(b, b.getWidth() + 10, b.getHeight() / 2, glass);
                    glass.showTip(tips[idx], p.x, p.y);
                }
                public void mouseExited(MouseEvent e) { glass.hideTip(); }
            });
            btns[i] = b;
            add(b);
        }
    }

    /** Mode markers: 0 = Assistant, 1 = Voice. Drives the side indicator bar. */
    void setModeMarker(int idx) {
        if (idx < 0 || idx > 3) return;
        activeIndex = idx;
        for (int k = 0; k < 4; k++) btns[k].setActive(k == activeIndex);
    }

    int getModeMarker() { return activeIndex; }

    public void doLayout() {
        int h = getHeight();
        int x = (W - BTN) / 2;
        int y = 66;
        for (int i = 0; i < 4; i++) { btns[i].setBounds(x, y, BTN, BTN); y += BTN + GAP; }
        btns[4].setBounds(x, h - 16 - BTN, BTN, BTN);
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = UiKit.aa(g);
        int w = getWidth(), h = getHeight();
        g2.setColor(Theme.CHROME_BG);
        g2.fillRect(0, 0, w, h);
        g2.setColor(Theme.BORDER);
        g2.drawLine(w - 1, 0, w - 1, h);

        int ls = 38;
        int lx = (w - ls) / 2;
        int ly = 13;
        brandTileR.setBounds(lx, ly, ls, ls);
        if (brandHover) {
            float gcx = lx + ls / 2f, gcy = ly + ls / 2f;
            g2.setPaint(new RadialGradientPaint(new Point2D.Float(gcx, gcy), 24f,
                    new float[]{0f, 0.6f, 1f},
                    new Color[]{Theme.alpha(Theme.ACCENT, 0.16),
                                Theme.alpha(Theme.ACCENT_INDIGO, 0.08),
                                new Color(0, 0, 0, 0)}));
            g2.fill(new Ellipse2D.Float(gcx - 24f, gcy - 24f, 48f, 48f));
        }
        RoundRectangle2D logoTile = new RoundRectangle2D.Float(lx + 0.5f, ly + 0.5f, ls - 1f, ls - 1f, 11, 11);
        g2.setColor(brandHover ? new Color(0x151B2C) : new Color(0x0C101B));
        g2.fill(logoTile);
        g2.setColor(brandHover ? new Color(0x2D3752) : new Color(0x1E2538));
        g2.setStroke(new BasicStroke(1f));
        g2.draw(logoTile);
        BrandLogo.drawSharp(g2, lx + (ls - 30) / 2, ly + (ls - 30) / 2, 30);

        if (activeIndex >= 0 && activeIndex < 4) {
            IconButton ab = btns[activeIndex];
            if (ab != null) {
                int ay = ab.getY() + ab.getHeight() / 2 - 10;
                g2.setColor(Theme.alpha(Theme.ACCENT, 0.35));
                g2.fill(new RoundRectangle2D.Float(0, ay - 2, 4, 24, 3, 3));
                g2.setColor(Theme.ACCENT);
                g2.fill(new RoundRectangle2D.Float(0, ay, 2, 20, 2, 2));
            }
        }
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class TopBar extends JPanel {
    private final S s;
    private final Runnable onLocalClick;
    private final Runnable onLiveClick;
    private final Rectangle localPillR = new Rectangle();
    private final Rectangle livePillR = new Rectangle();
    private boolean hoverLocalPill = false;
    private boolean hoverLivePill = false;

    TopBar(S s) {
        this(s, null, null);
    }

    TopBar(S s, Runnable onLocalClick) {
        this(s, onLocalClick, null);
    }

    TopBar(S s, Runnable onLocalClick, Runnable onLiveClick) {
        this.s = s;
        this.onLocalClick = onLocalClick;
        this.onLiveClick = onLiveClick;
        setOpaque(false);
        setPreferredSize(new Dimension(100, 38));
        addMouseListener(new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) {
                if (TopBar.this.onLocalClick != null && localPillR.width > 0 && localPillR.contains(e.getPoint())) {
                    TopBar.this.onLocalClick.run();
                } else if (TopBar.this.onLiveClick != null && livePillR.width > 0 && livePillR.contains(e.getPoint())) {
                    TopBar.this.onLiveClick.run();
                }
            }
            @Override public void mouseExited(MouseEvent e) {
                if (hoverLocalPill || hoverLivePill) {
                    hoverLocalPill = false;
                    hoverLivePill = false;
                    setCursor(Cursor.getDefaultCursor());
                    repaint();
                }
            }
        });
        addMouseMotionListener(new MouseMotionAdapter() {
            @Override public void mouseMoved(MouseEvent e) {
                boolean hl = TopBar.this.onLocalClick != null && localPillR.width > 0 && localPillR.contains(e.getPoint());
                boolean hlv = TopBar.this.onLiveClick != null && livePillR.width > 0 && livePillR.contains(e.getPoint());
                if (hl != hoverLocalPill || hlv != hoverLivePill) {
                    hoverLocalPill = hl;
                    hoverLivePill = hlv;
                    setCursor(Cursor.getPredefinedCursor((hl || hlv) ? Cursor.HAND_CURSOR : Cursor.DEFAULT_CURSOR));
                    repaint();
                }
                setToolTipText(hlv ? "Toggle PROTON Live (Alt+Shift+Space)" : null);
            }
        });
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = UiKit.aa(g);
        int h = getHeight();
        int cy = h / 2 + 1;

        int dx = 28;
        Color dotCol;
        if (s.micActive)       dotCol = Theme.OK;
        else if (s.thinking)   dotCol = Theme.ACCENT_INDIGO;
        else if (s.speaking)   dotCol = Theme.CYAN_BRIGHT;
        else                   dotCol = Theme.ACCENT;
        double pulse = 0.5 + 0.5 * Math.sin(System.currentTimeMillis() / 500.0);
        Color halo;
        if (s.micActive)                    halo = Theme.alpha(Theme.OK, 0.22 + pulse * 0.22);
        else if (s.thinking || s.speaking)  halo = Theme.alpha(dotCol, 0.18 + pulse * 0.18);
        else                                halo = Theme.alpha(Theme.ACCENT, 0.16 + pulse * 0.10);

        g2.setColor(halo);
        g2.fill(new Ellipse2D.Double(dx - 6, cy - 6, 12, 12));
        g2.setColor(dotCol);
        g2.fill(new Ellipse2D.Double(dx - 3.5, cy - 3.5, 7, 7));

        g2.setFont(Fnt.get(Font.BOLD, 12f));
        g2.setColor(Theme.TEXT);
        FontMetrics fm = g2.getFontMetrics();
        int tx = dx + 16;
        g2.drawString("P R O T O N", tx, cy + fm.getAscent() / 2 - 1);
        tx += fm.stringWidth("P R O T O N") + 10;
        g2.setColor(Theme.BORDER);
        g2.drawLine(tx, cy - 7, tx, cy + 7);
        tx += 11;

        String st = s.thinking ? "Thinking"
                  : s.micActive ? (s.micHeard ? "Hearing you" : "Listening")
                  : s.speaking ? "Speaking"
                  : "Standby";
        Color stCol = s.micActive ? Theme.OK
                    : (s.thinking || s.speaking) ? Theme.ACTIVE_TINT
                    : Theme.TEXT2;
        g2.setFont(Fnt.get(Font.PLAIN, 12f));
        g2.setColor(stCol);
        g2.drawString(st, tx, cy + fm.getAscent() / 2 - 1);

        if (s.localActive || LocalAiKit.isLocalBadgeActive()) {
            int stW = g2.getFontMetrics().stringWidth(st);
            int px = tx + stW + 10;
            int ph = 18, py = cy - ph / 2;
            g2.setFont(Fnt.get(Font.BOLD, 10.5f));
            FontMetrics lfm = g2.getFontMetrics();
            int pw = 22 + lfm.stringWidth("LOCAL");
            localPillR.setBounds(px, py, pw, ph);
            RoundRectangle2D pill = new RoundRectangle2D.Float(px + 0.5f, py + 0.5f, pw - 1f, ph - 1f, ph, ph);
            g2.setColor(hoverLocalPill ? Theme.ELEVATED : Theme.alpha(Theme.SURFACE, 0.90));
            g2.fill(pill);
            g2.setColor(hoverLocalPill ? Theme.BORDER_HOVER : Theme.BORDER);
            g2.setStroke(new BasicStroke(1f));
            g2.draw(pill);
            g2.setColor(Theme.OK);
            g2.fill(new Ellipse2D.Double(px + 7, cy - 2.5, 5, 5));
            g2.setColor(hoverLocalPill ? Theme.TEXT : Theme.TEXT2);
            g2.drawString("LOCAL", px + 15, py + (ph + lfm.getAscent() - lfm.getDescent()) / 2);
        } else {
            localPillR.setBounds(0, 0, 0, 0);
        }

        if (onLiveClick != null) {
            boolean liveOn = ProtonLiveController.isActive();
            LiveContracts.LiveState lState = ProtonLiveController.getState();
            String liveLbl = liveOn
                    ? (lState == LiveContracts.LiveState.CONNECTING ? "Live Connecting"
                    : lState == LiveContracts.LiveState.THINKING ? "Live Thinking"
                    : lState == LiveContracts.LiveState.ACTING ? "Live Acting"
                    : lState == LiveContracts.LiveState.AWAITING_APPROVAL ? "Live Approval"
                    : lState == LiveContracts.LiveState.ERROR ? "Live Error"
                    : "Live Active")
                    : "PROTON Live";
            g2.setFont(Fnt.get(Font.BOLD, 10.5f));
            FontMetrics lvfm = g2.getFontMetrics();
            int lvw = 26 + lvfm.stringWidth(liveLbl);
            int lvh = 22;
            int lvx = Math.max(tx + 90, getWidth() - lvw - 16);
            int lvy = cy - lvh / 2;
            livePillR.setBounds(lvx, lvy, lvw, lvh);
            RoundRectangle2D lvPill = new RoundRectangle2D.Float(lvx + 0.5f, lvy + 0.5f, lvw - 1f, lvh - 1f, lvh, lvh);
            if (liveOn) {
                g2.setColor(hoverLivePill ? Theme.alpha(Theme.ACCENT, 0.28) : Theme.alpha(Theme.ACCENT, 0.18));
                g2.fill(lvPill);
                g2.setColor(Theme.alpha(Theme.ACCENT, hoverLivePill ? 0.85 : 0.62));
            } else {
                g2.setColor(hoverLivePill ? Theme.ELEVATED : Theme.alpha(Theme.SURFACE, 0.90));
                g2.fill(lvPill);
                g2.setColor(hoverLivePill ? Theme.BORDER_HOVER : Theme.BORDER);
            }
            g2.setStroke(new BasicStroke(1f));
            g2.draw(lvPill);
            Color lvDot = liveOn
                    ? (lState == LiveContracts.LiveState.ERROR ? Theme.ERR : Theme.OK)
                    : (hoverLivePill ? Theme.ACCENT : Theme.TEXT3);
            g2.setColor(lvDot);
            g2.fill(new Ellipse2D.Double(lvx + 8, cy - 3.0, 6, 6));
            g2.setColor(liveOn ? Theme.TEXT : (hoverLivePill ? Theme.TEXT : Theme.TEXT2));
            g2.drawString(liveLbl, lvx + 18, lvy + (lvh + lvfm.getAscent() - lvfm.getDescent()) / 2);
        } else {
            livePillR.setBounds(0, 0, 0, 0);
        }

        g2.dispose();
    }
}

@SuppressWarnings("serial")
class SkillsCardPanel extends JPanel {
    static final int CARD_W     = 380;
    static final int HEADER_H   = 38;
    static final int FILTER_H   = 28;
    static final int ROW_H      = 48;
    static final int MIN_CARD_H = 118;
    static final int MAX_CARD_H = 290;
    static final int SH_X       = 10;
    static final int SH_TOP     = 6;
    static final int SH_BOT     = 14;

    private final JLabel titleLbl = new JLabel("S K I L L S");
    private final JLabel countBadge;
    private final JPanel bodyCard;
    private final JPanel filterWrap;
    private final JPanel rowsPanel;
    private final JScrollPane rowsScroll;
    private final JComponent closeBtn;
    private final JButton[] filterBtns = new JButton[3];
    private String activeFilter = "all"; // "all" | "routine" | "trigger"
    private Runnable onDismiss;
    private java.util.function.BiConsumer<Map<String, Object>, Boolean> onToggle;
    private java.util.function.Consumer<Map<String, Object>> onDelete;
    private java.util.function.Consumer<Map<String, Object>> onRun;
    private List<Map<String, Object>> currentSkills = Collections.emptyList();
    private int cardHeight = MIN_CARD_H;

    SkillsCardPanel() {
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

        JPanel headLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 9));
        headLeft.setOpaque(false);
        titleLbl.setFont(Fnt.get(Font.BOLD, 10.5f));
        titleLbl.setForeground(Theme.TEXT);
        countBadge = new JLabel("0 active") {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                boolean hasActive = getText() != null && !getText().startsWith("0 ");
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);
                g2.setColor(hasActive ? Theme.alpha(Theme.ACCENT, 0.14) : Theme.ELEVATED);
                g2.fill(rr);
                g2.setColor(hasActive ? Theme.alpha(Theme.ACCENT, 0.35) : Theme.BORDER);
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
                g2.dispose();
                super.paintComponent(g);
            }
        };
        countBadge.setOpaque(false);
        countBadge.setFont(Fnt.get(Font.BOLD, 10f));
        countBadge.setForeground(Theme.TEXT3);
        countBadge.setBorder(new EmptyBorder(2, 8, 2, 8));
        headLeft.add(titleLbl);
        headLeft.add(countBadge);

        // Crisp 24x24 vector close button -- never truncates to "..."
        closeBtn = new JComponent() {
            private boolean hover = false;
            {
                setPreferredSize(new Dimension(24, 24));
                setMinimumSize(new Dimension(24, 24));
                setMaximumSize(new Dimension(24, 24));
                setOpaque(false);
                setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                setToolTipText("Close Skills (Esc)");
                addMouseListener(new MouseAdapter() {
                    @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                    @Override public void mouseExited(MouseEvent e)  { hover = false; repaint(); }
                    @Override public void mouseClicked(MouseEvent e) {
                        if (SwingUtilities.isLeftMouseButton(e)) {
                            if (onDismiss != null) onDismiss.run();
                            else hideSkills();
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
                UiKit.paintCloseX(g2, w / 2f, h / 2f, 4.0f,
                        hover ? Theme.TEXT : Theme.TEXT2, 1.5f);
                g2.dispose();
            }
        };

        JPanel rightWrap = new JPanel(new GridBagLayout());
        rightWrap.setOpaque(false);
        rightWrap.add(closeBtn);

        head.add(headLeft, BorderLayout.WEST);
        head.add(rightWrap, BorderLayout.EAST);

        JPanel divider = new JPanel() {
            @Override public Dimension getPreferredSize() { return new Dimension(CARD_W, 1); }
            @Override protected void paintComponent(Graphics g) {
                g.setColor(new Color(0x1E2233));
                g.fillRect(0, 0, getWidth(), 1);
            }
        };
        divider.setOpaque(false);

        JPanel filterRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
        filterRow.setOpaque(false);
        filterRow.setBorder(new EmptyBorder(0, 10, 0, 10));
        final String[] fKeys = {"all", "routine", "trigger"};
        final String[] fNames = {"All", "Routines", "Triggers"};
        for (int fi = 0; fi < 3; fi++) {
            final int idx = fi;
            final String fk = fKeys[fi];
            JButton fb = new JButton(fNames[fi]) {
                private boolean hover = false;
                {
                    setName("skills-filter-" + fk);
                    setFocusPainted(false);
                    setContentAreaFilled(false);
                    setBorderPainted(false);
                    setOpaque(false);
                    setFont(Fnt.get(Font.BOLD, 10f));
                    setMargin(new Insets(2, 9, 2, 9));
                    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                    addMouseListener(new MouseAdapter() {
                        @Override public void mouseEntered(MouseEvent e) { hover = true; repaint(); }
                        @Override public void mouseExited(MouseEvent e)  { hover = false; repaint(); }
                    });
                    addActionListener(e -> {
                        if (!activeFilter.equals(fk)) {
                            activeFilter = fk;
                            rebuildFilteredRows();
                        }
                    });
                }
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = UiKit.aa(g);
                    int w = getWidth(), h = getHeight();
                    boolean sel = activeFilter.equals(fk);
                    RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, h, h);
                    g2.setColor(sel ? Theme.alpha(Theme.ACCENT, 0.18) : (hover ? Theme.ELEVATED : Theme.SURFACE));
                    g2.fill(rr);
                    g2.setColor(sel ? Theme.alpha(Theme.ACCENT, 0.50) : Theme.BORDER);
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(rr);
                    g2.setFont(getFont());
                    g2.setColor(sel ? Theme.ACTIVE_TINT : (hover ? Theme.TEXT : Theme.TEXT3));
                    FontMetrics fm = g2.getFontMetrics();
                    String txt = getText();
                    g2.drawString(txt, (w - fm.stringWidth(txt)) / 2, (h + fm.getAscent() - fm.getDescent()) / 2);
                    g2.dispose();
                }
            };
            filterBtns[idx] = fb;
            filterRow.add(fb);
        }

        JPanel filterDiv = new JPanel() {
            @Override public Dimension getPreferredSize() { return new Dimension(CARD_W, 1); }
            @Override protected void paintComponent(Graphics g) {
                g.setColor(new Color(0x1E2233));
                g.fillRect(0, 0, getWidth(), 1);
            }
        };
        filterDiv.setOpaque(false);

        filterWrap = new JPanel(new BorderLayout());
        filterWrap.setOpaque(false);
        filterWrap.setPreferredSize(new Dimension(CARD_W, FILTER_H + 1));
        filterWrap.add(filterRow, BorderLayout.CENTER);
        filterWrap.add(filterDiv, BorderLayout.SOUTH);
        filterWrap.setVisible(false);

        JPanel headAndFilter = new JPanel();
        headAndFilter.setOpaque(false);
        headAndFilter.setLayout(new BoxLayout(headAndFilter, BoxLayout.Y_AXIS));
        headAndFilter.add(head);
        headAndFilter.add(divider);
        headAndFilter.add(filterWrap);

        JPanel topWrap = new JPanel(new BorderLayout());
        topWrap.setOpaque(false);
        topWrap.add(headAndFilter, BorderLayout.CENTER);

        class ScrollableRowsPanel extends JPanel implements Scrollable {
            ScrollableRowsPanel() {
                setOpaque(false);
                setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
            }
            @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
            @Override public int getScrollableUnitIncrement(Rectangle vr, int o, int d) { return 16; }
            @Override public int getScrollableBlockIncrement(Rectangle vr, int o, int d) { return ROW_H; }
            @Override public boolean getScrollableTracksViewportWidth() { return true; }
            @Override public boolean getScrollableTracksViewportHeight() { return false; }
        }
        rowsPanel = new ScrollableRowsPanel();

        rowsScroll = new JScrollPane(rowsPanel,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        rowsScroll.setBorder(BorderFactory.createEmptyBorder());
        rowsScroll.setViewportBorder(BorderFactory.createEmptyBorder());
        rowsScroll.setOpaque(false);
        rowsScroll.getViewport().setOpaque(false);
        rowsScroll.getVerticalScrollBar().setUI(new ProtonIDE.DarkScrollBarUI(Theme.SURFACE));
        rowsScroll.getVerticalScrollBar().setUnitIncrement(16);

        bodyCard.add(topWrap, BorderLayout.NORTH);
        bodyCard.add(rowsScroll, BorderLayout.CENTER);
        add(bodyCard, BorderLayout.CENTER);
    }

    int getCardWidth() { return CARD_W; }
    int getCardHeight() { return cardHeight; }

    @Override protected void paintComponent(Graphics g) {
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

    private static String fitText(FontMetrics fm, String s, int maxW) {
        if (s == null) return "";
        String clean = s.replaceAll("\\s+", " ").trim();
        if (clean.isEmpty() || maxW <= 8) return "";
        if (fm.stringWidth(clean) <= maxW) return clean;
        String t = clean;
        while (t.length() > 1 && fm.stringWidth(t + "\u2026") > maxW) {
            t = t.substring(0, t.length() - 1).trim();
        }
        return t + "\u2026";
    }

    @SuppressWarnings("unchecked")
    private static String buildSubtitle(Map<String, Object> sp, boolean approved, boolean enabled) {
        if (!approved) return "Pending approval";
        String kind = SkillStore.kindOf(sp);
        if ("routine".equals(kind)) {
            int n = RoutineEngine.stepsOf(sp).size();
            String desc = SkillStore.str(sp.get("description"));
            String prefix = enabled ? "" : "Paused \u00B7 ";
            return prefix + (desc.isEmpty() ? (n + " local steps") : desc);
        }
        if ("trigger".equals(kind)) {
            String desc = SkillStore.str(sp.get("description"));
            return (enabled ? "" : "Paused \u00B7 ") + (desc.isEmpty() ? "Event trigger" : desc);
        }
        String mode = SkillStore.str(sp.get("mode"));
        if ("monitor".equals(mode)) {
            long iv = Math.max(10L, (long) ProtonMemory.n(sp.get("interval"), 30));
            return (enabled ? "Every " : "Paused \u00B7 Every ") + iv + "s";
        }
        Object trig = sp.get("triggers");
        if (trig instanceof List && !((List<Object>) trig).isEmpty()) {
            String first = SkillStore.str(((List<Object>) trig).get(0));
            if (!first.isEmpty()) {
                return (enabled ? "Trigger: \"" : "Paused \u00B7 \"") + first + "\"";
            }
        }
        String desc = SkillStore.str(sp.get("description"));
        if (!desc.isEmpty()) return (enabled ? "" : "Paused \u00B7 ") + desc;
        return enabled ? "On-demand workflow" : "Paused";
    }

    private final class SkillRowPanel extends JPanel {
        private final Map<String, Object> spec;
        private final String displayTitle;
        private final String subtitle;
        private final String kind;
        private final String kindBadge;
        private final boolean approved;
        private final boolean enabled;
        private boolean rowHover = false;

        SkillRowPanel(Map<String, Object> sp) {
            this.spec = sp;
            String rawName = SkillStore.str(sp.get("name"));
            String title = SkillStore.str(sp.get("title"));
            this.displayTitle = !title.isEmpty() ? title : (rawName.isEmpty() ? "skill" : rawName);
            this.kind = SkillStore.kindOf(sp);
            this.kindBadge = "routine".equals(kind) ? "ROUTINE" : ("trigger".equals(kind) ? "TRIGGER" : "SKILL");
            this.approved = SkillStore.truthy(sp.get("approved"));
            this.enabled = approved && (sp.get("enabled") == null || SkillStore.truthy(sp.get("enabled")));
            this.subtitle = buildSubtitle(sp, approved, enabled);

            setOpaque(false);
            setLayout(new BorderLayout(8, 0));
            setPreferredSize(new Dimension(CARD_W - 16, ROW_H));
            setMinimumSize(new Dimension(100, ROW_H));
            setMaximumSize(new Dimension(CARD_W - 16, ROW_H));
            setBorder(new EmptyBorder(0, 10, 0, 10));

            MouseAdapter hoverTrack = new MouseAdapter() {
                @Override public void mouseEntered(MouseEvent e) { rowHover = true; repaint(); }
                @Override public void mouseExited(MouseEvent e) {
                    Point p = SwingUtilities.convertPoint(e.getComponent(), e.getPoint(), SkillRowPanel.this);
                    if (!contains(p)) { rowHover = false; repaint(); }
                }
            };
            addMouseListener(hoverTrack);

            // Optional custom 24x24 vector Run button (▶) for Routine rows
            JComponent runBtn = null;
            if ("routine".equals(kind)) {
                runBtn = new JComponent() {
                    private boolean hover = false;
                    {
                        String key = SkillStore.clean(rawName);
                        setName("skill-run-" + key);
                        setPreferredSize(new Dimension(24, 24));
                        setMinimumSize(new Dimension(24, 24));
                        setMaximumSize(new Dimension(24, 24));
                        setOpaque(false);
                        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                        setToolTipText("Run routine now (0 tokens)");
                        addMouseListener(new MouseAdapter() {
                            @Override public void mouseEntered(MouseEvent e) { hover = true; rowHover = true; repaint(); SkillRowPanel.this.repaint(); }
                            @Override public void mouseExited(MouseEvent e)  { hover = false; hoverTrack.mouseExited(e); repaint(); }
                            @Override public void mouseClicked(MouseEvent e) {
                                if (SwingUtilities.isLeftMouseButton(e) && onRun != null) {
                                    onRun.accept(spec);
                                }
                            }
                        });
                    }
                    @Override protected void paintComponent(Graphics g) {
                        Graphics2D g2 = UiKit.aa(g);
                        int w = getWidth(), h = getHeight();
                        if (hover) {
                            g2.setColor(Theme.alpha(Theme.ACCENT, 0.18));
                            g2.fill(new RoundRectangle2D.Float(0f, 0f, w, h, 6f, 6f));
                        }
                        g2.setColor(hover ? Theme.ACCENT : Theme.TEXT2);
                        float cx = w / 2f, cy = h / 2f;
                        Path2D.Float tri = new Path2D.Float();
                        tri.moveTo(cx - 3.2f, cy - 4.5f);
                        tri.lineTo(cx + 4.4f, cy);
                        tri.lineTo(cx - 3.2f, cy + 4.5f);
                        tri.closePath();
                        g2.fill(tri);
                        g2.dispose();
                    }
                };
            }

            // Custom compact 30x16 pill toggle switch
            JComponent toggle = new JComponent() {
                private boolean hover = false;
                {
                    String key = SkillStore.clean(rawName);
                    setName("skill-toggle-" + key);
                    setPreferredSize(new Dimension(30, 16));
                    setMinimumSize(new Dimension(30, 16));
                    setMaximumSize(new Dimension(30, 16));
                    setOpaque(false);
                    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                    setToolTipText(approved ? (enabled ? "Pause skill" : "Enable skill") : "Approve skill");
                    addMouseListener(new MouseAdapter() {
                        @Override public void mouseEntered(MouseEvent e) { hover = true; rowHover = true; repaint(); SkillRowPanel.this.repaint(); }
                        @Override public void mouseExited(MouseEvent e)  { hover = false; hoverTrack.mouseExited(e); repaint(); }
                        @Override public void mouseClicked(MouseEvent e) {
                            if (SwingUtilities.isLeftMouseButton(e) && onToggle != null) {
                                onToggle.accept(spec, !enabled);
                            }
                        }
                    });
                }
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = UiKit.aa(g);
                    int w = getWidth(), h = getHeight();
                    RoundRectangle2D track = new RoundRectangle2D.Float(0f, 0f, w, h, h, h);
                    Color trackCol = enabled ? Theme.ACCENT : (hover ? Theme.BORDER_HOVER : Theme.BORDER);
                    g2.setColor(trackCol);
                    g2.fill(track);
                    float thumbD = 12f;
                    float tx = enabled ? (w - thumbD - 2f) : 2f;
                    float ty = (h - thumbD) / 2f;
                    g2.setColor(Color.WHITE);
                    g2.fill(new Ellipse2D.Float(tx, ty, thumbD, thumbD));
                    g2.dispose();
                }
            };

            // Custom 24x24 vector minimalist trash delete button
            JComponent deleteBtn = new JComponent() {
                private boolean hover = false;
                {
                    String key = SkillStore.clean(rawName);
                    setName("skill-delete-" + key);
                    setPreferredSize(new Dimension(24, 24));
                    setMinimumSize(new Dimension(24, 24));
                    setMaximumSize(new Dimension(24, 24));
                    setOpaque(false);
                    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                    setToolTipText("Delete skill");
                    addMouseListener(new MouseAdapter() {
                        @Override public void mouseEntered(MouseEvent e) { hover = true; rowHover = true; repaint(); SkillRowPanel.this.repaint(); }
                        @Override public void mouseExited(MouseEvent e)  { hover = false; hoverTrack.mouseExited(e); repaint(); }
                        @Override public void mouseClicked(MouseEvent e) {
                            if (SwingUtilities.isLeftMouseButton(e) && onDelete != null) {
                                onDelete.accept(spec);
                            }
                        }
                    });
                }
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = UiKit.aa(g);
                    int w = getWidth(), h = getHeight();
                    if (hover) {
                        g2.setColor(new Color(239, 68, 68, 36));
                        g2.fill(new RoundRectangle2D.Float(0f, 0f, w, h, 6f, 6f));
                    }
                    g2.setColor(hover ? Theme.ERR : Theme.TEXT3);
                    g2.setStroke(new BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    float cx = w / 2f, cy = h / 2f;
                    // Minimalist trash can: handle + lid + trapezoid bin + 2 ribs
                    g2.draw(new RoundRectangle2D.Float(cx - 2f, cy - 5.5f, 4f, 1.8f, 1f, 1f));
                    g2.draw(new Line2D.Float(cx - 5f, cy - 3.6f, cx + 5f, cy - 3.6f));
                    java.awt.geom.Path2D bin = new java.awt.geom.Path2D.Float();
                    bin.moveTo(cx - 3.8f, cy - 3.4f);
                    bin.lineTo(cx - 3.0f, cy + 5.0f);
                    bin.lineTo(cx + 3.0f, cy + 5.0f);
                    bin.lineTo(cx + 3.8f, cy - 3.4f);
                    g2.draw(bin);
                    g2.draw(new Line2D.Float(cx - 1.3f, cy - 1.2f, cx - 1.0f, cy + 2.8f));
                    g2.draw(new Line2D.Float(cx + 1.3f, cy - 1.2f, cx + 1.0f, cy + 2.8f));
                    g2.dispose();
                }
            };

            JPanel controls = new JPanel(new FlowLayout(FlowLayout.RIGHT, 5, 12));
            controls.setOpaque(false);
            if (runBtn != null) controls.add(runBtn);
            controls.add(toggle);
            controls.add(deleteBtn);
            add(controls, BorderLayout.EAST);
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = UiKit.aa(g);
            int w = getWidth(), h = getHeight();
            if (rowHover) {
                g2.setColor(new Color(0x161926));
                g2.fill(new RoundRectangle2D.Float(0f, 1f, w, h - 2f, 8f, 8f));
            }
            // Status dot (6px) on the left
            int dotX = 10;
            int dotY = h / 2 - 3;
            Color dotCol = enabled
                    ? ("trigger".equals(kind) ? new Color(0xF59E0B) : Theme.ACCENT)
                    : (approved ? new Color(0x475569) : new Color(0xF59E0B));
            g2.setColor(dotCol);
            g2.fill(new Ellipse2D.Float(dotX, dotY, 6f, 6f));

            int textX = dotX + 14;
            int rightReserve = "routine".equals(kind) ? 108 : 80;
            int maxTextW = Math.max(40, w - textX - rightReserve);

            Font bf = Fnt.get(Font.BOLD, 8.5f);
            g2.setFont(bf);
            FontMetrics bfm = g2.getFontMetrics();
            int bw = bfm.stringWidth(kindBadge) + 10;
            int titleAvailW = Math.max(30, maxTextW - bw - 6);

            Font tf = Fnt.get(Font.BOLD, 12.5f);
            g2.setFont(tf);
            FontMetrics tfm = g2.getFontMetrics();
            String fittedTitle = fitText(tfm, displayTitle, titleAvailW);
            g2.setColor(enabled ? new Color(0xF1F5F9) : Theme.TEXT3);
            g2.drawString(fittedTitle, textX, 19);

            // Micro-badge pill ("ROUTINE" / "TRIGGER" / "SKILL")
            int bx = textX + tfm.stringWidth(fittedTitle) + 6;
            int by = 8;
            Color badgeCol = "routine".equals(kind) ? Theme.ACCENT : ("trigger".equals(kind) ? new Color(0xF59E0B) : Theme.TEXT3);
            RoundRectangle2D pill = new RoundRectangle2D.Float(bx, by, bw, 14f, 14f, 14f);
            g2.setColor(Theme.alpha(badgeCol, 0.14));
            g2.fill(pill);
            g2.setFont(bf);
            g2.setColor(badgeCol);
            g2.drawString(kindBadge, bx + 5, by + 10);

            Font sf = Fnt.get(Font.PLAIN, 10.5f);
            g2.setFont(sf);
            FontMetrics sfm = g2.getFontMetrics();
            String fittedSub = fitText(sfm, subtitle, maxTextW);
            g2.setColor(Theme.TEXT3);
            g2.drawString(fittedSub, textX, 35);

            g2.dispose();
        }
    }

    void setCallbacks(Runnable onDismiss,
                      java.util.function.BiConsumer<Map<String, Object>, Boolean> onToggle,
                      java.util.function.Consumer<Map<String, Object>> onDelete) {
        this.onDismiss = onDismiss;
        this.onToggle = onToggle;
        this.onDelete = onDelete;
    }

    void refreshSkills(List<Map<String, Object>> skills) {
        showSkills(skills, onDismiss, onToggle, onDelete, onRun);
    }

    void showSkills(List<Map<String, Object>> skills, Runnable onDismiss,
                    java.util.function.BiConsumer<Map<String, Object>, Boolean> onToggle,
                    java.util.function.Consumer<Map<String, Object>> onDelete) {
        showSkills(skills, onDismiss, onToggle, onDelete, onRun);
    }

    void showSkills(List<Map<String, Object>> skills, Runnable onDismiss,
                    java.util.function.BiConsumer<Map<String, Object>, Boolean> onToggle,
                    java.util.function.Consumer<Map<String, Object>> onDelete,
                    java.util.function.Consumer<Map<String, Object>> onRun) {
        this.onDismiss = onDismiss;
        this.onToggle = onToggle;
        this.onDelete = onDelete;
        this.onRun = onRun;
        this.currentSkills = skills == null ? Collections.emptyList() : new ArrayList<>(skills);
        rebuildFilteredRows();
    }

    private void rebuildFilteredRows() {
        rowsPanel.removeAll();

        int activeCount = 0;
        List<Map<String, Object>> visibleList = new ArrayList<>();
        for (Map<String, Object> sp : currentSkills) {
            boolean app = SkillStore.truthy(sp.get("approved"));
            boolean en = app && (sp.get("enabled") == null || SkillStore.truthy(sp.get("enabled")));
            if (en) activeCount++;
            if ("all".equals(activeFilter) || activeFilter.equals(SkillStore.kindOf(sp))) {
                visibleList.add(sp);
            }
        }
        int totalAll = currentSkills.size();
        filterWrap.setVisible(totalAll > 0);
        countBadge.setText(activeCount + " active");
        countBadge.setForeground(activeCount > 0 ? Theme.ACTIVE_TINT : Theme.TEXT3);
        for (JButton fb : filterBtns) if (fb != null) fb.repaint();

        if (totalAll == 0) {
            rowsPanel.setBorder(new EmptyBorder(14, 14, 14, 14));
            JLabel empty = new JLabel(
                    "<html><body style='width:340px;line-height:1.4'>No skills saved yet.<br>"
                    + "Ask PROTON to create a routine, trigger, or skill.</body></html>");
            empty.setFont(Fnt.get(Font.PLAIN, 12f));
            empty.setForeground(Theme.TEXT3);
            empty.setAlignmentX(Component.LEFT_ALIGNMENT);
            rowsPanel.add(empty);
            cardHeight = MIN_CARD_H;
        } else if (visibleList.isEmpty()) {
            rowsPanel.setBorder(new EmptyBorder(12, 14, 12, 14));
            JLabel empty = new JLabel("No " + ("routine".equals(activeFilter) ? "routines" : "triggers") + " in this tab yet.");
            empty.setFont(Fnt.get(Font.PLAIN, 11.5f));
            empty.setForeground(Theme.TEXT3);
            empty.setAlignmentX(Component.LEFT_ALIGNMENT);
            rowsPanel.add(empty);
            cardHeight = Math.max(MIN_CARD_H, HEADER_H + 1 + FILTER_H + 1 + 48);
        } else {
            rowsPanel.setBorder(new EmptyBorder(6, 8, 6, 8));
            for (int i = 0; i < visibleList.size(); i++) {
                SkillRowPanel row = new SkillRowPanel(visibleList.get(i));
                row.setAlignmentX(Component.LEFT_ALIGNMENT);
                rowsPanel.add(row);
            }
            int bodyH = 12 + visibleList.size() * ROW_H;
            cardHeight = Math.min(MAX_CARD_H, Math.max(MIN_CARD_H, HEADER_H + 1 + FILTER_H + 1 + bodyH));
        }

        setPreferredSize(new Dimension(CARD_W + 2 * SH_X, cardHeight + SH_TOP + SH_BOT));
        setSize(getPreferredSize());
        setVisible(true);
        rowsPanel.revalidate();
        rowsScroll.revalidate();
        revalidate();
        repaint();
    }

    void hideSkills() {
        if (!isVisible()) return;
        setVisible(false);
        revalidate();
        repaint();
    }
}

@SuppressWarnings("serial")
class StagePanel extends JPanel {
    final HeadlinePanel headline;
    final OrbPanel      orb;
    final StatusPanel   status;
    StagePanel(S s) {
        setOpaque(false);
        setLayout(new BorderLayout());
        headline = new HeadlinePanel(s);
        orb      = new OrbPanel(s);
        status   = new StatusPanel(s);

        add(orb,    BorderLayout.CENTER);
        add(status, BorderLayout.SOUTH);
    }
}

@SuppressWarnings("serial")
class HeadlinePanel extends JPanel {
    HeadlinePanel(S s) {
        setOpaque(false);
        setPreferredSize(new Dimension(0, 0));
    }
    @Override protected void paintComponent(Graphics g) {}
}

final class SiriOverlay {

    private static final int  WIN_W       = 540;
    private static final int  WIN_H       = 380;
    static final int          ORB_SIZE    = 280;
    private static final long ACT_MS      = 760L;
    private static final long DISMISS_MS  = 640L;

    private final ProtonFrame owner;
    private final S s;
    private final Brain brain;
    private final JWindow win;
    private final SiriStage stage;
    private final OrbPanel orb;
    private final javax.swing.Timer ticker;

    private volatile boolean active;
    private volatile boolean activating;
    private volatile boolean dismissing;
    private volatile boolean processing;
    private volatile int turn;
    private long t0;
    private long lastNanos;
    private long dismissT0;
    private double clock;
    private double simPhase;
    private float orbAct;
    private float uiAlpha;
    private float dismissFrom;
    private float dismissFromUi;
    private String status = "Listening...";
    private String pendingQuery;
    private MicCapture mic;

    void repaint() {
        try {
            if (orb != null) orb.invalidatePaints();
            if (win != null) win.repaint();
        } catch (Throwable ignored) {}
    }

    SiriOverlay(ProtonFrame owner, S s, Brain brain) {
        this.owner = owner;
        this.s = s;
        this.brain = brain;

        win = new JWindow();
        win.setAlwaysOnTop(true);
        win.setFocusableWindowState(false);
        try { win.setAutoRequestFocus(false); } catch (Throwable ignored) {}
        try { win.setBackground(new Color(0, 0, 0, 0)); }
        catch (Throwable t) { win.setBackground(Theme.BG); }
        win.setSize(WIN_W, WIN_H);

        orb = new OrbPanel(s);
        orb.setOpaque(false);
        orb.setSiriMode(true);
        orb.setActivation(0f);
        orb.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { dismiss(); }
        });

        stage = new SiriStage(orb, this);
        win.setContentPane(stage);

        ticker = new javax.swing.Timer(15, e -> tick());
        ticker.setCoalesce(true);
        positionBottomCenter();
    }

    private void positionBottomCenter() {
        try {
            Rectangle max = GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getMaximumWindowBounds();
            int x = max.x + (max.width - WIN_W) / 2;
            int y = max.y + max.height - WIN_H - 16;
            if (x < max.x) x = max.x;
            if (y < max.y) y = max.y;
            win.setLocation(x, y);
        } catch (Throwable t) {
            Dimension scr = Toolkit.getDefaultToolkit().getScreenSize();
            win.setLocation(Math.max(0, (scr.width - WIN_W) / 2),
                    Math.max(0, scr.height - WIN_H - 56));
        }
    }

    void activate(String remainder) {
        if (active) { try { win.toFront(); } catch (Throwable ignored) {} return; }
        active = true;
        activating = true;
        dismissing = false;
        processing = false;
        turn++;
        orbAct = 0f;
        uiAlpha = 0f;
        clock = 0;
        simPhase = 0;
        pendingQuery = (remainder != null && remainder.trim().length() >= 3)
                ? remainder.trim() : null;
        status = pendingQuery != null ? "One moment..." : "Listening...";
        t0 = System.nanoTime();
        lastNanos = t0;

        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.speaking = false;
        s.thinking = false;
        s.level = 0f;
        s.targetLevel = 0f;
        s.liveLevel = 0f;
        s.thinkPhase = 0f;
        owner.siriActive = true;

        orb.setActivation(0f);
        positionBottomCenter();
        win.setVisible(true);
        try { win.toFront(); } catch (Throwable ignored) {}
        ticker.restart();
        stage.repaint();
        orb.repaint();
    }

    /* ---------- read-only view for the stage ---------- */

    float activation()    { return orbAct; }
    float uiAlpha()       { return uiAlpha; }
    String statusText()   { return status; }
    double clock()        { return clock; }
    float level()         { return s.level; }
    float thinkPhase()    { return s.thinkPhase; }

    /* ---------- 60 FPS animation + state machine ---------- */

    private void tick() {
        long now = System.nanoTime();
        double dt = (now - lastNanos) / 1e9;
        lastNanos = now;
        if (dt < 0) dt = 0.016;
        if (dt > 0.05) dt = 0.05;
        clock += dt;

        // The main window usually stays hidden, so the overlay advances the
        // shared S animation clock. If the window is visible, its ticker owns it.
        if (!owner.isAnimatingForSiri()) advance(dt);

        if (dismissing) {
            double p = Math.min(1.0, (now - dismissT0) / (DISMISS_MS * 1e6));
            float e = (float) easeInOut(p);
            orbAct = dismissFrom * (1f - e);
            uiAlpha = dismissFromUi * (1f - e);
            orb.setActivation(orbAct);
            stage.repaint();
            orb.repaint();
            if (p >= 1.0) finishDismiss();
            return;
        }

        if (activating) {
            double ms = (now - t0) / 1e6;
            float a;
            if (ms < 150) {
                a = 0.06f * (float) easeOut(ms / 150.0);
                uiAlpha = 0f;
            } else if (ms < 450) {
                a = 0.06f + 0.70f * (float) easeInOut((ms - 150) / 300.0);
                uiAlpha = 0.10f * (float) easeInOut((ms - 150) / 300.0);
            } else {
                double q = Math.min(1.0, (ms - 450) / (ACT_MS - 450));
                a = 0.76f + 0.24f * (float) easeInOut(q);
                uiAlpha = 0.10f + 0.90f * (float) easeInOut(q);
            }
            if (a > orbAct) orbAct = a;
            orb.setActivation(orbAct);
            if (mic == null && pendingQuery == null && ms >= 420) beginListening();
            if (ms >= ACT_MS) {
                activating = false;
                orbAct = 1f;
                uiAlpha = 1f;
                orb.setActivation(1f);
                if (pendingQuery != null) {
                    String q = pendingQuery;
                    pendingQuery = null;
                    processText(q);
                }
            }
            stage.repaint();
            orb.repaint();
            return;
        }

        stage.repaint();
        orb.repaint();
    }

    private void advance(double dt) {
        if (s.micActive) {
            float sim = simLevel(dt);
            s.targetLevel = s.micLive ? Math.max(s.liveLevel, 0.06f + sim * 0.10f) : sim;
        } else if (s.speaking) {
            s.targetLevel = simLevel(dt) * 0.95f;
        } else {
            s.targetLevel = 0f;
        }
        float k = s.targetLevel > s.level ? 0.34f : 0.070f;
        s.level += (s.targetLevel - s.level) * k;
        if (s.level < 0.0005f) s.level = 0f;

        float tp = s.thinking ? 1f : 0f;
        float rate = s.thinking ? 1.9f : 2.6f;
        s.thinkPhase += (tp - s.thinkPhase) * Math.min(1f, (float) (dt * rate));
        if (Math.abs(s.thinkPhase - tp) < 0.002f) s.thinkPhase = tp;
        if (s.thinking) s.thinkTime += dt;

        s.noiseT += dt * (0.80 + s.level * 2.6 + s.thinkPhase * 0.45);
        s.rotY += dt * (0.14 + s.level * 0.62) * (1 - s.thinkPhase * 0.72);
        s.ringTime += dt;
    }

    private float simLevel(double dt) {
        simPhase += dt;
        double a = Math.abs(Math.sin(simPhase * 2.1));
        double b = Math.abs(Math.sin(simPhase * 5.7 + 1.3));
        double c = Math.abs(Math.sin(simPhase * 11.3 + 0.7));
        float v = (float) ((0.12 + a * 0.30 + b * 0.12 + c * 0.05)
                * (0.62 + Math.random() * 0.38));
        if (v < 0.08f) v = 0.08f;
        if (v > 1f) v = 1f;
        return v;
    }

    /* ---------- voice loop: listen -> think -> speak -> listen ---------- */

    private void beginListening() {
        if (!active || dismissing || mic != null) return;
        final int g = ++turn;

        s.micActive = true;
        s.micLive = false;
        s.micHeard = false;
        s.micStart = System.currentTimeMillis();
        s.micLastData = 0L;
        s.liveLevel = 0f;
        s.targetLevel = 0.65f;
        s.speaking = false;
        s.thinking = false;
        status = "Listening...";

        final MicCapture mc = new MicCapture(s, new MicListener() {
            public void onSpeechEnd(MicCapture src) {
                SwingUtilities.invokeLater(() -> endListening(src, g));
            }
            public void onNoSpeech(MicCapture src) {
                SwingUtilities.invokeLater(() -> {
                    if (!active || dismissing || g != turn) return;
                    mic = null;
                    s.micActive = false;
                    s.micLive = false;
                    s.micHeard = false;
                    s.targetLevel = 0f;
                    dismiss();
                });
            }
            public void onFail(MicCapture src) {
                SwingUtilities.invokeLater(() -> {
                    if (!active || dismissing || g != turn) return;
                    mic = null;
                    s.micActive = false;
                    s.micLive = false;
                    s.micHeard = false;
                    s.targetLevel = 0f;
                    dismiss();
                });
            }
        });
        mic = mc;
        mc.start();
    }

    private void endListening(final MicCapture src, final int g) {
        if (!active || dismissing || g != turn || src != mic) return;
        mic = null;
        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.targetLevel = 0f;
        processing = true;
        status = "One moment...";

        new Thread(() -> {
            byte[] wav = null;
            try { wav = src.stopAndGetAudio(); } catch (Throwable ignored) {}
            try { src.stopCapture(); } catch (Throwable ignored) {}
            String text = null;
            if (!brain.hasGoogle()) {
                SwingUtilities.invokeLater(() -> {
                    if (!active || dismissing || g != turn) return;
                    processing = false;
                    status = "Add a free Google key in Settings";
                });
                return;
            }
            if (wav != null && wav.length > 6000) {
                try { text = brain.transcribe(wav); } catch (Throwable ignored) {}
            }
            final String q = text == null ? "" : text.trim();
            SwingUtilities.invokeLater(() -> {
                if (!active || dismissing || g != turn) return;
                if (q.length() < 2) {
                    processing = false;
                    beginListening();
                    return;
                }
                processText(q);
            });
        }, "siri-stt").start();
    }

    private void processText(final String q) {
        if (!active || dismissing) return;
        final int g = ++turn;
        processing = true;
        s.thinking = true;
        s.thinkTime = 0;
        s.speaking = false;
        s.micActive = false;
        status = "Thinking...";
        Brain.refreshContextAsync();

        brain.earlySpeaker = spoken -> {
            if (!active || dismissing) return;
            final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
            try {
                brain.speak(spoken, () -> {
                    if (!done.get()) s.speaking = true;
                    SwingUtilities.invokeLater(() -> {
                        if (active && !dismissing && !done.get()) {
                            s.thinking = false;
                            s.speaking = true;
                            status = "Speaking...";
                        }
                    });
                });
            } finally {
                done.set(true);
                SwingUtilities.invokeLater(() -> {
                    if (active && !dismissing) {
                        s.speaking = false;
                        if (processing) {
                            s.thinking = true;
                            status = "Thinking...";
                        }
                    }
                });
            }
        };

        new Thread(() -> {
            String reply;
            try {
                reply = brain.process(q);
                if (reply == null || reply.trim().isEmpty()) reply = "done.";
            } catch (Throwable t) {
                reply = "Sorry, I ran into a problem.";
            }
            if (!active || dismissing || g != turn) return;

            String toSay;
            try { toSay = brain.remainingSpeech(reply); }
            catch (Throwable t) { toSay = reply; }
            // null = everything was already spoken as an early acknowledgement.
            final String say = toSay == null ? "" : toSay.trim();

            if (!say.isEmpty()) {
                final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
                try {
                    brain.speak(say, () -> {
                        if (!done.get()) s.speaking = true;
                        SwingUtilities.invokeLater(() -> {
                            if (active && !dismissing && g == turn && !done.get()) {
                                s.thinking = false;
                                s.speaking = true;
                                status = "Speaking...";
                            }
                        });
                    });
                } catch (Throwable ignored) {}
                finally {
                    done.set(true);
                    s.speaking = false;
                }
            }

            SwingUtilities.invokeLater(() -> {
                if (!active || dismissing || g != turn) return;
                s.thinking = false;
                s.speaking = false;
                processing = false;
                if (isFarewell(q)) { dismiss(); return; }
                s.targetLevel = 0f;
                status = "Listening...";
                scheduleListen(g, 420);
            });
        }, "siri-brain").start();
    }

    private void scheduleListen(final int g, long delayMs) {
        new Thread(() -> {
            try { Thread.sleep(delayMs); } catch (InterruptedException ignored) { return; }
            SwingUtilities.invokeLater(() -> {
                if (!active || dismissing || g != turn) return;
                if (processing || s.speaking || s.thinking) return;
                beginListening();
            });
        }, "siri-rearm").start();
    }

    /* ---------- dismissal ---------- */

    void dismiss() {
        if (!active || dismissing) return;
        dismissing = true;
        dismissT0 = System.nanoTime();
        dismissFrom = Math.max(orbAct, 0.05f);
        dismissFromUi = uiAlpha;
        turn++;

        MicCapture m = mic;
        mic = null;
        if (m != null) { try { m.stopCapture(); } catch (Throwable ignored) {} }

        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.targetLevel = 0f;
        try { brain.stopSpeaking(); } catch (Throwable ignored) {}
        s.speaking = false;
        s.thinking = false;
        processing = false;
        status = "Standing by";
    }

    private void finishDismiss() {
        ticker.stop();
        try { win.setVisible(false); } catch (Throwable ignored) {}
        active = false;
        dismissing = false;
        activating = false;
        processing = false;
        orbAct = 0f;
        uiAlpha = 0f;
        orb.setActivation(0f);

        s.micActive = false;
        s.micLive = false;
        s.micHeard = false;
        s.speaking = false;
        s.thinking = false;
        s.level = 0f;
        s.targetLevel = 0f;
        s.thinkPhase = 0f;
        brain.earlySpeaker = null;
        owner.onSiriFinished();
    }

    void disposeOverlay() {
        try { ticker.stop(); } catch (Throwable ignored) {}
        MicCapture m = mic;
        mic = null;
        if (m != null) { try { m.stopCapture(); } catch (Throwable ignored) {} }
        try { win.dispose(); } catch (Throwable ignored) {}
        active = false;
        dismissing = false;
        owner.siriActive = false;
    }

    /* ---------- helpers ---------- */

    private static double easeInOut(double t) {
        if (t <= 0) return 0;
        if (t >= 1) return 1;
        return t < 0.5 ? 4 * t * t * t : 1 - Math.pow(-2 * t + 2, 3) / 2;
    }

    private static double easeOut(double t) {
        if (t <= 0) return 0;
        if (t >= 1) return 1;
        double u = 1 - t;
        return 1 - u * u * u;
    }

    private static boolean isFarewell(String q) {
        if (q == null) return false;
        String t = q.toLowerCase(Locale.ROOT).replaceAll("[^a-z ]", " ")
                .replaceAll("\\s+", " ").trim();
        return t.matches("(bye|goodbye|good bye|that s all|thats all|that is all|"
                + "thank you|thanks|no thanks|never mind|nevermind|stop|stop listening|"
                + "go to sleep|sleep now|standby|stand by|you can go|dismiss|close)");
    }
}

@SuppressWarnings("serial")
class SiriStage extends JPanel {

    private final OrbPanel orb;
    private final SiriOverlay owner;

    private final double[] aAng = new double[72];
    private final double[] aRad = new double[72];
    private final double[] aSpd = new double[72];
    private final double[] aSz  = new double[72];
    private final double[] aPh  = new double[72];

    private final Ellipse2D.Double dot = new Ellipse2D.Double();
    private final Ellipse2D.Double glow = new Ellipse2D.Double();
    private final RoundRectangle2D.Float pill = new RoundRectangle2D.Float();
    private final RoundRectangle2D.Float bar = new RoundRectangle2D.Float();
    private final BasicStroke hairline = new BasicStroke(1f);

    SiriStage(OrbPanel orb, SiriOverlay owner) {
        this.orb = orb;
        this.owner = owner;
        setOpaque(false);
        setLayout(null);
        add(orb);
        Random rnd = new Random(0x51B1L);
        for (int i = 0; i < aAng.length; i++) {
            aAng[i] = rnd.nextDouble() * Math.PI * 2;
            aRad[i] = 0.55 + rnd.nextDouble() * 0.85;
            aSpd[i] = 0.25 + rnd.nextDouble() * 0.90;
            aSz[i]  = 0.70 + rnd.nextDouble() * 1.80;
            aPh[i]  = rnd.nextDouble();
        }
    }

    public void doLayout() {
        int w = getWidth(), h = getHeight();
        int size = Math.min(SiriOverlay.ORB_SIZE, Math.min(w - 40, (int) (h * 0.74)));
        if (size < 40) size = 40;
        orb.setBounds((w - size) / 2, 16, size, size);
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);

        int w = getWidth(), h = getHeight();
        if (w < 10 || h < 10) { g2.dispose(); return; }

        float act = owner.activation();
        float ui  = owner.uiAlpha();
        if (act <= 0.003f && ui <= 0.003f) { g2.dispose(); return; }

        Rectangle ob = orb.getBounds();
        double cx = ob.x + ob.width / 2.0;
        double cy = ob.y + ob.height / 2.0;
        double base = Math.min(w, h) * 0.5;
        double t = owner.clock();

        float breathe = (float) (0.5 + 0.5 * Math.sin(t * 1.55));
        Color warm = Theme.mix(Theme.ACCENT_BLUE, Theme.ACCENT, 0.35f + 0.30f * breathe);
        Color cool = Theme.mix(Theme.ACCENT_INDIGO, Theme.CYAN_BRIGHT,
                0.5f + 0.15f * (float) Math.sin(t * 0.7));

        // Layered ambient bloom: soft, wide, and darker near the edges.
        double gr = base * (0.42 + 0.28 * act);
        RadialGradientPaint rg1 = new RadialGradientPaint(
                new Point2D.Double(cx, cy), (float) gr,
                new float[]{0f, 0.42f, 1f},
                new Color[]{
                        new Color(warm.getRed(), warm.getGreen(), warm.getBlue(),
                                Theme.clamp255(255 * 0.17f * act)),
                        new Color(warm.getRed(), warm.getGreen(), warm.getBlue(),
                                Theme.clamp255(255 * 0.070f * act)),
                        new Color(0, 0, 0, 0)});
        g2.setPaint(rg1);
        glow.setFrame(cx - gr, cy - gr, gr * 2, gr * 2);
        g2.fill(glow);

        double ir = base * (0.22 + 0.26 * act);
        RadialGradientPaint rg2 = new RadialGradientPaint(
                new Point2D.Double(cx, cy), (float) ir,
                new float[]{0f, 0.52f, 1f},
                new Color[]{
                        new Color(cool.getRed(), cool.getGreen(), cool.getBlue(),
                                Theme.clamp255(255 * 0.13f * act)),
                        new Color(cool.getRed(), cool.getGreen(), cool.getBlue(),
                                Theme.clamp255(255 * 0.050f * act)),
                        new Color(0, 0, 0, 0)});
        g2.setPaint(rg2);
        glow.setFrame(cx - ir, cy - ir, ir * 2, ir * 2);
        g2.fill(glow);

        // Awakening particles: emerge from the point, drift outward, then fade.
        Color spark = Theme.mix(cool, Color.WHITE, 0.35f);
        for (int i = 0; i < aAng.length; i++) {
            double life = (t * 0.55 * aSpd[i] + aPh[i]) % 1.0;
            double r = (8 + life * (70 + 130 * act)) * aRad[i];
            double ang = aAng[i] + Math.sin(t * 0.6 + i) * 0.35 + life * 0.8;
            double x = cx + Math.cos(ang) * r;
            double y = cy + Math.sin(ang) * r * 0.62 - life * 24.0;
            float a = (float) ((1 - life) * (0.08 + act * 0.30)
                    * Math.min(1.0, aSz[i]));
            if (a <= 0.01f) continue;
            g2.setColor(new Color(spark.getRed(), spark.getGreen(), spark.getBlue(),
                    Theme.clamp255(255 * a)));
            double sz = aSz[i] * (0.9 + act * 1.4);
            dot.setFrame(x - sz / 2, y - sz / 2, sz, sz);
            g2.fill(dot);
        }

        if (ui > 0.01f) paintStatus(g2, w, h, ui, t);
        g2.dispose();
    }

    private void paintStatus(Graphics2D g2, int w, int h, float ui, double t) {
        String label = owner.statusText();
        Font f = Fnt.get(Font.PLAIN, 13f);
        g2.setFont(f);
        FontMetrics fm = g2.getFontMetrics();
        int tw = fm.stringWidth(label);
        int ph = 34;
        int pw = tw + 18 + 16 + 30;
        int px = (w - pw) / 2;
        int py = h - ph - 20;

        pill.setRoundRect(px, py, pw, ph, ph, ph);
        g2.setColor(Theme.alpha(Theme.SURFACE, 0.88 * ui));
        g2.fill(pill);
        g2.setColor(Theme.alpha(Theme.BORDER, ui));
        g2.setStroke(hairline);
        g2.draw(pill);

        // Tiny living waveform: the listening indicator.
        int bx = px + 17;
        int midY = py + ph / 2;
        float lvl = owner.level();
        float tp = owner.thinkPhase();
        boolean listening = label.startsWith("Listening");
        Color barCol = listening ? Theme.CYAN_BRIGHT : Theme.ACCENT;
        for (int k = 0; k < 3; k++) {
            double amp;
            if (label.startsWith("Thinking")) {
                amp = 0.45 + 0.28 * Math.sin(t * 2.4 + k * 1.4);
            } else if (label.startsWith("Speaking")) {
                amp = 0.38 + 0.56 * lvl;
            } else if (listening) {
                amp = 0.28 + 0.72 * lvl;
            } else {
                amp = 0.22 + tp * 0.30;
            }
            if (amp < 0.05) amp = 0.05;
            float bh = (float) (4 + Math.abs(Math.sin(t * 4.2 + k * 1.6)) * 11 * amp);
            if (bh > 18) bh = 18;
            bar.setRoundRect(bx + k * 5, midY - bh / 2f, 2.6f, bh, 2.6f, 2.6f);
            float ba = 0.55f + 0.45f * (float) Math.sin(t * 3.1 + k);
            g2.setColor(Theme.alpha(barCol, ba * ui));
            g2.fill(bar);
        }

        Color ink = Theme.mix(Theme.ACTIVE_TINT, Theme.TEXT,
                (float) (0.5 + 0.5 * Math.sin(t * 0.8)));
        g2.setColor(Theme.alpha(ink, 0.95 * ui));
        int tx = bx + 22;
        int ty = py + (ph + fm.getAscent() - fm.getDescent()) / 2;
        g2.drawString(label, tx, ty);
    }
}

@SuppressWarnings("serial")
class StatusPanel extends JPanel {
    private final S s;
    private static final int N = 46;
    private final float[] scales = new float[N];

    StatusPanel(S s) {
        this.s = s;
        setOpaque(false);
        setPreferredSize(new Dimension(100, 86));
        for (int i = 0; i < N; i++) scales[i] = 0.06f;
    }

    static String resolveGreetingName() {
        String raw = "";
        try { raw = UserFacts.name(); } catch (Throwable ignored) {}
        if (raw == null || raw.trim().isEmpty()) {
            raw = System.getProperty("user.name", "there");
        }
        String first = raw.trim().replaceAll("[^A-Za-z0-9\\s._-]", " ").trim().split("[\\s._-]+")[0];
        if (first.isEmpty()) return "there";
        return Character.toUpperCase(first.charAt(0)) + first.substring(1);
    }

    private static List<String> wrapCaption(String text, FontMetrics fm, int maxW, int maxLines) {
        List<String> out = new ArrayList<>();
        if (text == null) return out;
        String clean = text.replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) return out;
        String[] words = clean.split(" ");
        StringBuilder line = new StringBuilder();
        int wi = 0;
        while (wi < words.length && out.size() < maxLines) {
            String word = words[wi];
            if (line.length() == 0) {
                while (word.length() > 1 && fm.stringWidth(word) > maxW) {
                    int cut = word.length();
                    while (cut > 1 && fm.stringWidth(word.substring(0, cut)) > maxW) cut--;
                    out.add(word.substring(0, cut));
                    word = word.substring(cut);
                    if (out.size() >= maxLines) break;
                }
                if (out.size() < maxLines) line.append(word);
                wi++;
            } else {
                String cand = line + " " + word;
                if (fm.stringWidth(cand) <= maxW) {
                    line.append(' ').append(word);
                    wi++;
                } else {
                    out.add(line.toString());
                    line.setLength(0);
                }
            }
        }
        if (line.length() > 0 && out.size() < maxLines) {
            out.add(line.toString());
        }
        if (wi < words.length && !out.isEmpty()) {
            int last = out.size() - 1;
            String ln = out.get(last);
            while (ln.length() > 1 && fm.stringWidth(ln + "\u2026") > maxW) {
                ln = ln.substring(0, ln.length() - 1).trim();
            }
            out.set(last, ln + "\u2026");
        }
        return out;
    }

    private void updateBars() {
        float lvl = s.level;
        float tp  = s.thinkPhase;
        double tt = s.thinkTime;
        float mid = (N - 1) / 2f;
        for (int i = 0; i < N; i++) {
            float d = Math.abs(i - mid) / mid;
            float c = 1 - d * d;
            float goal;
            if (tp > 0.15f) {
                double travel = 0.5 + 0.5 * Math.sin(tt * 2.4 - d * 3.2);
                goal = (float)(0.14 + tp * 0.42 * (0.35 + c * 0.75) * (0.55 + travel * 0.45));
            } else if (lvl > 0.004f) {
                double wob = 0.55 + 0.45 * Math.sin(s.noiseT * 4.4 + i * 0.72) *
                                         Math.cos(s.noiseT * 2.1 - i * 0.31);
                goal = (float)(0.06 + lvl * (0.22 + c * 0.88) * (0.48 + wob * 0.52));
                if (goal > 1f) goal = 1f;
            } else {
                goal = 0.055f;
            }
            scales[i] += (goal - scales[i]) * 0.26f;
        }
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = UiKit.aa(g);
        updateBars();
        int w = getWidth(), h = getHeight();
        float tp = s.thinkPhase;
        boolean hasCaption = s.transcriptAlpha > 0.02f && s.transcript != null && !s.transcript.isEmpty();
        boolean activeVoice = s.micActive || s.speaking || s.level > 0.02f;

        if (activeVoice || tp > 0.2f) {
            int barW = 3, gap = 3;
            int totalW = N * barW + (N - 1) * gap;
            int startX = (w - totalW) / 2;
            int waveH = 22;
            int midY = 12;
            float maxH = waveH * 0.92f;

            Color cTop = s.micActive ? Theme.CYAN_BRIGHT : Theme.mix(Theme.ACTIVE_TINT, Theme.mix(Color.WHITE, Theme.ACCENT, 0.30f), tp);
            Color cMid = s.micActive ? Theme.ACCENT      : Theme.mix(Theme.ACCENT_BLUE, Theme.ACCENT, tp);
            Color cBot = s.micActive ? Theme.ACCENT_BLUE : Theme.mix(Theme.ACCENT_INDIGO, Theme.CTA_END, tp);

            for (int i = 0; i < N; i++) {
                float sc = scales[i];
                float bh = Math.max(2.5f, maxH * sc);
                float x = startX + i * (barW + gap);
                float y = midY - bh / 2f;
                g2.setPaint(new LinearGradientPaint(
                        new Point2D.Float(0, y), new Point2D.Float(0, y + bh),
                        new float[]{0f, 0.46f, 1f},
                        new Color[]{cTop, cMid, cBot}));
                g2.fill(new RoundRectangle2D.Float(x, y, barW, bh, barW, barW));
            }
        }

        if (hasCaption) {
            Font tf = Fnt.get(Font.PLAIN, 13.5f);
            g2.setFont(tf);
            FontMetrics tfm = g2.getFontMetrics();
            int maxW = Math.max(180, Math.min(w - 64, 540));
            List<String> lines = wrapCaption(s.transcript, tfm, maxW, 4);
            Color baseCol = s.transcriptIsReply ? Theme.CAPTION_TEXT : Theme.TEXT2;
            g2.setColor(Theme.alpha(baseCol, s.transcriptAlpha));
            int lineH = Math.max(17, tfm.getHeight() + 1);
            int totalTextH = lines.size() * lineH;
            int topY = (activeVoice || tp > 0.2f)
                    ? Math.max(26, Math.min(34, h - totalTextH - 4))
                    : Math.max(6, (h - totalTextH) / 2);
            int startY = topY + tfm.getAscent();
            for (int li = 0; li < lines.size(); li++) {
                String ln = lines.get(li);
                g2.drawString(ln, (w - tfm.stringWidth(ln)) / 2, startY + li * lineH);
            }
        } else if (tp > 0.25f) {
            Font gf = Fnt.get(Font.BOLD, 24f);
            g2.setFont(gf);
            FontMetrics fm = g2.getFontMetrics();
            String msg = "Thinking\u2026";
            int tw = fm.stringWidth(msg);
            int tx = (w - tw) / 2;
            int ty = 64;
            g2.setPaint(new GradientPaint(tx, ty - 18, Color.WHITE, tx + tw, ty, new Color(0x94A3B8)));
            g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, Math.min(1f, tp)));
            g2.drawString(msg, tx, ty);
        } else if (s.micActive) {
            String hintText = !s.micLive ? "Starting microphone\u2026"
                    : (s.micHeard ? "Hearing you \u2014 pause to send" : "Listening\u2026");
            Font hf = Fnt.get(Font.PLAIN, 13.5f);
            g2.setFont(hf);
            FontMetrics hfm = g2.getFontMetrics();
            g2.setColor(Theme.OK);
            g2.drawString(hintText, (w - hfm.stringWidth(hintText)) / 2, 54);
        } else if (s.speaking) {
            Font sf = Fnt.get(Font.BOLD, 22f);
            g2.setFont(sf);
            FontMetrics sfm = g2.getFontMetrics();
            String msg = "Speaking\u2026";
            int tw = sfm.stringWidth(msg);
            int tx = (w - tw) / 2;
            int ty = 64;
            g2.setPaint(new GradientPaint(tx, ty - 16, Color.WHITE, tx + tw, ty, Theme.TEXT2));
            g2.drawString(msg, tx, ty);
        } else {
            // Minimal personalized greeting matching desktop mockup ("Hello <Name>" + single-line "How can I help you today?")
            float greetAlpha = Math.max(0f, Math.min(1f, s.hintAlpha));
            if (greetAlpha > 0.02f) {
                Composite prevC = g2.getComposite();
                if (greetAlpha < 0.99f) {
                    g2.setComposite(AlphaComposite.getInstance(AlphaComposite.SRC_OVER, greetAlpha));
                }
                String hello = "Hello " + resolveGreetingName();
                Font sf = Fnt.get(Font.PLAIN, 13.5f);
                g2.setFont(sf);
                FontMetrics sfm = g2.getFontMetrics();
                g2.setColor(new Color(0x94A3B8));
                g2.drawString(hello, (w - sfm.stringWidth(hello)) / 2, 22);

                Font hf = Fnt.get(Font.BOLD, 28f);
                g2.setFont(hf);
                FontMetrics hfm = g2.getFontMetrics();
                String part1 = "How can I help you ";
                String part2 = "today?";
                int w1 = hfm.stringWidth(part1);
                int w2 = hfm.stringWidth(part2);
                int totalW = w1 + w2;
                int xStart = (w - totalW) / 2;
                int hy = 58;
                g2.setColor(Color.WHITE);
                g2.drawString(part1, xStart, hy);
                g2.setColor(new Color(0x94A3B8));
                g2.drawString(part2, xStart + w1, hy);
                g2.setComposite(prevC);
            }
        }
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class DockPanel extends JPanel {
    private final S s;
    final ComposerPanel composer;
    private final JPanel idleChipsBar = new JPanel(new FlowLayout(FlowLayout.CENTER, 8, 0));
    private final JButton attachChipBtn;
    private final JButton clipChipBtn;
    private final JButton skillsChipBtn;
    private final JButton termChipBtn;
    private boolean idleChipsVisible = true;
    private Runnable onIdeChip, onAttachChip, onSnipChip, onClipChip, onSkillsChip, onTermChip;
    private static final int COMPOSER_H = 52, TOP_PAD = 6, CHIPS_H = 44, BASE_DOCK_H = 92;

    DockPanel(S s) {
        this.s = s;
        setOpaque(false);
        setLayout(null);
        setPreferredSize(new Dimension(100, BASE_DOCK_H + CHIPS_H));

        idleChipsBar.setOpaque(false);
        idleChipsBar.add(makeIdleChip("IDE", Icons::codeBrackets, "Open PROTON IDE", () -> { if (onIdeChip != null) onIdeChip.run(); }));
        attachChipBtn = makeIdleChip("Attach", Icons::clip, "Attach docs, folders, images, or code", () -> { if (onAttachChip != null) onAttachChip.run(); });
        idleChipsBar.add(attachChipBtn);
        idleChipsBar.add(makeIdleChip("Snip", Icons::scissors, "Capture screen region (Ctrl+Shift+S)", () -> { if (onSnipChip != null) onSnipChip.run(); }));
        clipChipBtn = makeIdleChip("Clipboard", Icons::clipboardAction, "Clipboard Quick Actions (Ctrl+Shift+C)", () -> { if (onClipChip != null) onClipChip.run(); });
        skillsChipBtn = makeIdleChip("Skills", Icons::skillBadge, "Manage saved skills", () -> { if (onSkillsChip != null) onSkillsChip.run(); });
        termChipBtn = makeIdleChip("Terminal", Icons::terminalBox, "Agentic Terminal (Ctrl+~ / Ctrl+Shift+T)", () -> { if (onTermChip != null) onTermChip.run(); });
        idleChipsBar.add(clipChipBtn);
        idleChipsBar.add(skillsChipBtn);
        idleChipsBar.add(termChipBtn);
        add(idleChipsBar);

        composer = new ComposerPanel(s);
        add(composer);
    }

    private JButton makeIdleChip(String label, IconButton.Painter iconPainter, String tip, Runnable action) {
        JButton b = new JButton(label) {
            private boolean h = false;
            {
                setOpaque(false);
                setContentAreaFilled(false);
                setBorderPainted(false);
                setFocusPainted(false);
                setForeground(new Color(0xCBD5E1));
                setFont(Fnt.get(Font.PLAIN, 11.5f));
                setToolTipText(tip);
                setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                setBorder(new EmptyBorder(4, 28, 4, 13));
                addMouseListener(new MouseAdapter() {
                    @Override public void mouseEntered(MouseEvent e) { h = true; setForeground(new Color(0xF8FAFC)); repaint(); }
                    @Override public void mouseExited(MouseEvent e) { h = false; setForeground(new Color(0xCBD5E1)); repaint(); }
                });
                addActionListener(e -> action.run());
            }
            @Override public Dimension getPreferredSize() {
                Dimension d = super.getPreferredSize();
                return new Dimension(d.width, 28);
            }
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), hgt = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, hgt - 1f, hgt, hgt);
                g2.setColor(h ? new Color(24, 31, 51, 230) : new Color(17, 21, 34, 218));
                g2.fill(rr);
                g2.setColor(h ? Theme.BORDER_FOCUS : new Color(0x252C40));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
                if (iconPainter != null) {
                    iconPainter.paint(g2, 16.5, hgt / 2.0, 13.0,
                            h ? new Color(0xE2E8F0) : new Color(0x94A3B8), 1.3f);
                }
                g2.dispose();
                super.paintComponent(g);
            }
        };
        return b;
    }

    void setIdleChipActions(Runnable onIde, Runnable onSnip, Runnable onClip, Runnable onSkills) {
        setIdleChipActions(onIde, null, onSnip, onClip, onSkills, null);
    }

    void setIdleChipActions(Runnable onIde, Runnable onAttach, Runnable onSnip, Runnable onClip, Runnable onSkills, Runnable onTerm) {
        this.onIdeChip = onIde;
        this.onAttachChip = onAttach;
        this.onSnipChip = onSnip;
        this.onClipChip = onClip;
        this.onSkillsChip = onSkills;
        this.onTermChip = onTerm;
    }

    JButton getAttachChip() { return attachChipBtn; }
    JButton getClipChip() { return clipChipBtn; }
    JButton getSkillsChip() { return skillsChipBtn; }
    JButton getTermChip() { return termChipBtn; }

    void setIdleChipsVisible(boolean visible) {
        this.idleChipsVisible = visible;
        syncHeight();
    }

    private boolean showIdleChipsNow() {
        return idleChipsVisible
                && s.mode == AppMode.ASSISTANT
                && !composer.isQuickActionsVisible()
                && !composer.hasAttachments();
    }

    void syncHeight() {
        boolean chips = showIdleChipsNow();
        if (idleChipsBar.isVisible() != chips) idleChipsBar.setVisible(chips);
        int want = BASE_DOCK_H + (chips ? CHIPS_H : 0) + composer.topTrayHeight();
        Dimension cur = getPreferredSize();
        if (cur.height != want) {
            setPreferredSize(new Dimension(100, want));
            Container p = getParent();
            if (p != null) { p.revalidate(); p.repaint(); }
            revalidate();
            repaint();
        }
    }

    public void doLayout() {
        int w = getWidth();
        boolean chips = showIdleChipsNow();
        if (idleChipsBar.isVisible() != chips) idleChipsBar.setVisible(chips);
        int compY = TOP_PAD;
        if (chips) {
            idleChipsBar.setBounds(12, 0, Math.max(40, w - 24), 30);
            compY = CHIPS_H + 6;
        }
        float e = s.composerExpand;
        int targetW = Math.round(340 + (770 - 340) * e);
        targetW = Math.min(targetW, w - 48);
        if (targetW < 200) targetW = Math.min(200, w - 20);
        int cx = (w - targetW) / 2;
        composer.setBounds(cx, compY, targetW, COMPOSER_H + composer.topTrayHeight());
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = UiKit.aa(g);
        Rectangle b = composer.getBounds();
        int mx = b.x, my = b.y + b.height + 8, mw = b.width;
        float mv = Math.min(1f, s.level * 1.5f + s.thinkPhase * 0.42f);
        if (mv > 0.004f) {
            g2.setColor(Theme.BORDER);
            g2.fill(new RoundRectangle2D.Float(mx, my, mw, 2, 2, 2));
            int fw = Math.max(1, (int)(mw * mv));
            g2.setColor(s.micActive ? Theme.OK : Theme.ACCENT);
            g2.fill(new RoundRectangle2D.Float(mx, my, fw, 2, 2, 2));
        }

        String[] parts = {"Click the mic to talk", "Press / to type", "Ctrl+Shift+S to snip", "Esc to close"};
        Font f = Fnt.get(Font.PLAIN, 11f);
        g2.setFont(f);
        FontMetrics fm = g2.getFontMetrics();
        int gap = 14;
        int totalT = gap * (parts.length - 1);
        for (String p : parts) totalT += fm.stringWidth(p);
        int tx = (getWidth() - totalT) / 2;
        int ty = my + 20;
        g2.setColor(Theme.TEXT3);
        for (String p : parts) {
            g2.drawString(p, tx, ty);
            tx += fm.stringWidth(p) + gap;
        }
        g2.dispose();
    }
}

@SuppressWarnings("serial")
class ComposerPanel extends JPanel {
    private final S s;
    final JTextField input;
    final IconButton attach;
    final IconButton snip;
    final IconButton quickClip;
    final IconButton mic;
    final SendButton send;
    final List<Attachment> attachments = new ArrayList<>();
    private final JPanel chipStrip = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 4));
    private final QuickActionsBar quickBar = new QuickActionsBar();
    private static final int CHIP_ROW_H = 44;
    private static final int QUICK_BAR_H = 68;

    ComposerPanel(S s) {
        this.s = s;
        setOpaque(false);
        setLayout(null);

        quickBar.setVisible(false);
        add(quickBar);

        chipStrip.setOpaque(false);
        chipStrip.setVisible(false);
        add(chipStrip);

        input = new JTextField();
        input.setOpaque(false);
        input.setBorder(null);
        input.setForeground(Theme.COMPOSER_TEXT);
        input.setCaretColor(Theme.ACCENT);
        input.setFont(Fnt.get(Font.PLAIN, 13.5f));
        input.setSelectionColor(Theme.BORDER_HOVER);
        input.setSelectedTextColor(Color.WHITE);
        add(input);

        // Smart clipboard paste: Ctrl+V attaches clipboard image/files if present, otherwise pastes text.
        Action defaultPaste = input.getActionMap().get("paste-from-clipboard");
        input.getInputMap(JComponent.WHEN_FOCUSED).put(
                KeyStroke.getKeyStroke(KeyEvent.VK_V, Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx()),
                "proton-smart-paste");
        input.getActionMap().put("proton-smart-paste", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent e) {
                if (tryPasteFromClipboard()) return;
                if (defaultPaste != null) defaultPaste.actionPerformed(e);
                else input.paste();
            }
        });

        input.addFocusListener(new FocusAdapter() {
            public void focusGained(FocusEvent e) { setExpanded(true); }
            public void focusLost(FocusEvent e) {
                if (!input.getText().isEmpty() || !attachments.isEmpty() || quickBar.isVisible()) return;
                javax.swing.Timer t = new javax.swing.Timer(180, ev -> {
                    if (!input.hasFocus() && input.getText().isEmpty() && attachments.isEmpty() && !quickBar.isVisible()) {
                        setExpanded(false);
                    }
                });
                t.setRepeats(false);
                t.start();
            }
        });
        input.addActionListener(e -> submitAndClose());

        attach    = new IconButton(Icons::clip,            16, 1.5f, true, false);
        snip      = new IconButton(Icons::scissors,        16, 1.5f, true, false);
        quickClip = new IconButton(Icons::clipboardAction, 16, 1.5f, true, false);
        mic       = new IconButton(Icons::mic,             17, 1.6f, true, false);
        send      = new SendButton(this::submitAndClose);
        attach.setAlpha(0f);
        snip.setAlpha(0f);
        quickClip.setAlpha(0f);
        send.alpha = 0f;

        attach.setToolTipText("Attach images, code, or text files");
        snip.setToolTipText("Screen Region Snip (Ctrl+Shift+S)");
        quickClip.setToolTipText("Clipboard Quick Actions (Ctrl+Shift+C)");

        attach.setOnClick(() -> {
            Window w = SwingUtilities.getWindowAncestor(ComposerPanel.this);
            if (w instanceof ProtonFrame) ((ProtonFrame) w).openAttachDialog(attach);
            else input.requestFocusInWindow();
        });
        snip.setOnClick(() -> {
            Window w = SwingUtilities.getWindowAncestor(ComposerPanel.this);
            if (w instanceof ProtonFrame) ((ProtonFrame) w).startRegionSnip();
        });
        quickClip.setOnClick(() -> {
            Window w = SwingUtilities.getWindowAncestor(ComposerPanel.this);
            if (w instanceof ProtonFrame) ((ProtonFrame) w).toggleClipboardQuickActions();
        });
        mic.setOnClick(() -> {
            Window w = SwingUtilities.getWindowAncestor(ComposerPanel.this);
            if (w instanceof ProtonFrame) ((ProtonFrame) w).toggleMic();
        });

        add(attach); add(snip); add(quickClip); add(mic); add(send);

        addMouseListener(new MouseAdapter() {
            public void mousePressed(MouseEvent e) {
                if (e.getSource() == ComposerPanel.this) input.requestFocusInWindow();
            }
        });
    }

    int chipStripHeight() {
        return attachments.isEmpty() ? 0 : CHIP_ROW_H;
    }

    int quickBarHeight() {
        return quickBar.isVisible() ? QUICK_BAR_H : 0;
    }

    int topTrayHeight() {
        return quickBarHeight() + chipStripHeight();
    }

    boolean isQuickActionsVisible() {
        return quickBar.isVisible();
    }

    void showQuickActions(String clipboardPreview) {
        Window w = SwingUtilities.getWindowAncestor(this);
        if (w instanceof ProtonFrame) ((ProtonFrame) w).dismissPopovers();
        quickBar.setPreview(clipboardPreview);
        quickBar.setVisible(true);
        quickClip.setActive(true);
        syncParentDock();
    }

    void hideQuickActions() {
        if (!quickBar.isVisible()) return;
        quickBar.setVisible(false);
        quickClip.setActive(false);
        syncParentDock();
    }

    private void syncParentDock() {
        Container p = getParent();
        if (p instanceof DockPanel) ((DockPanel) p).syncHeight();
        revalidate();
        repaint();
    }

    private final class QuickActionsBar extends JPanel {
        private final JLabel previewLbl = new JLabel("");

        QuickActionsBar() {
            super(new BorderLayout(0, 3));
            setOpaque(false);
            setBorder(new EmptyBorder(6, 12, 6, 10));

            JPanel topRow = new JPanel(new BorderLayout(6, 0));
            topRow.setOpaque(false);

            JPanel prevLeft = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
            prevLeft.setOpaque(false);
            JComponent dot = new JComponent() {
                { setPreferredSize(new Dimension(8, 14)); setOpaque(false); }
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g2.setColor(new Color(0x38BDF8));
                    g2.fill(new Ellipse2D.Float(1f, 4f, 6f, 6f));
                    g2.dispose();
                }
            };
            previewLbl.setForeground(new Color(0x94A3B8));
            previewLbl.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 11));
            prevLeft.add(dot);
            prevLeft.add(previewLbl);

            JComponent dismissBtn = new JComponent() {
                private boolean h = false;
                {
                    setPreferredSize(new Dimension(18, 16));
                    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                    setToolTipText("Close Quick Actions (Esc)");
                    addMouseListener(new MouseAdapter() {
                        @Override public void mouseEntered(MouseEvent e) { h = true; repaint(); }
                        @Override public void mouseExited(MouseEvent e) { h = false; repaint(); }
                        @Override public void mousePressed(MouseEvent e) { hideQuickActions(); }
                    });
                }
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g2.setColor(h ? new Color(0xFDA4AF) : new Color(0x94A3B8));
                    g2.setStroke(new BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    float cx = getWidth() / 2f, cy = getHeight() / 2f;
                    g2.draw(new Line2D.Float(cx - 3f, cy - 3f, cx + 3f, cy + 3f));
                    g2.draw(new Line2D.Float(cx + 3f, cy - 3f, cx - 3f, cy + 3f));
                    g2.dispose();
                }
            };
            topRow.add(prevLeft, BorderLayout.CENTER);
            topRow.add(dismissBtn, BorderLayout.EAST);

            JPanel pillsRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 6, 0));
            pillsRow.setOpaque(false);
            String[][] actions = {
                {"Fix Grammar",  "fix the grammar"},
                {"Summarize",    "summarize this"},
                {"Make Concise", "make this shorter"},
                {"Explain",      "explain what's copied"},
                {"Debug in IDE", "debug what I copied"}
            };
            for (String[] a : actions) {
                pillsRow.add(makeActionPill(a[0], a[1]));
            }
            add(topRow, BorderLayout.NORTH);
            add(pillsRow, BorderLayout.SOUTH);
        }

        void setPreview(String txt) {
            String single = txt == null ? "" : txt.replaceAll("\\s+", " ").trim();
            if (single.length() > 74) single = single.substring(0, 71) + "\u2026";
            previewLbl.setText("\"" + single + "\"");
        }

        private JComponent makeActionPill(String label, String command) {
            JButton b = new JButton(label) {
                private boolean h = false;
                {
                    setOpaque(false);
                    setContentAreaFilled(false);
                    setBorderPainted(false);
                    setFocusPainted(false);
                    setForeground(new Color(0xE2E8F0));
                    setFont(Fnt.get(Font.BOLD, 11f));
                    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                    setBorder(new EmptyBorder(4, 10, 4, 10));
                    addMouseListener(new MouseAdapter() {
                        @Override public void mouseEntered(MouseEvent e) { h = true; repaint(); }
                        @Override public void mouseExited(MouseEvent e) { h = false; repaint(); }
                    });
                    addActionListener(e -> {
                        hideQuickActions();
                        Window w = SwingUtilities.getWindowAncestor(ComposerPanel.this);
                        if (w instanceof ProtonFrame) {
                            ((ProtonFrame) w).submitQuery(command);
                            ((ProtonFrame) w).collapseComposer();
                        }
                    });
                }
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    int w = getWidth(), hgt = getHeight();
                    RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, hgt - 1f, 12f, 12f);
                    g2.setColor(h ? new Color(56, 189, 248, 38) : new Color(255, 255, 255, 14));
                    g2.fill(rr);
                    g2.setColor(h ? new Color(139, 92, 246, 155) : new Color(255, 255, 255, 34));
                    g2.draw(rr);
                    g2.dispose();
                    super.paintComponent(g);
                }
            };
            return b;
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 16f, 16f);
            g2.setColor(new Color(12, 11, 28, 232));
            g2.fill(rr);
            g2.setPaint(new GradientPaint(0, 0, new Color(56, 189, 248, 95), w, 0, new Color(139, 92, 246, 95)));
            g2.draw(rr);
            g2.dispose();
        }
    }

    boolean hasAttachments() {
        return !attachments.isEmpty();
    }

    boolean tryPasteFromClipboard() {
        try {
            Transferable t = Toolkit.getDefaultToolkit().getSystemClipboard().getContents(null);
            if (t == null) return false;
            if (t.isDataFlavorSupported(DataFlavor.imageFlavor)) {
                Image img = (Image) t.getTransferData(DataFlavor.imageFlavor);
                Attachment att = Attachment.forImage("clipboard.png", img);
                if (att != null) {
                    addAttachment(att);
                    Window w = SwingUtilities.getWindowAncestor(this);
                    if (w instanceof ProtonFrame) ((ProtonFrame) w).expandComposer();
                    input.requestFocusInWindow();
                    return true;
                }
            }
            if (t.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
                @SuppressWarnings("unchecked")
                List<File> files = (List<File>) t.getTransferData(DataFlavor.javaFileListFlavor);
                if (files != null && !files.isEmpty()) {
                    boolean added = false;
                    for (File f : files) {
                        Attachment att = Attachment.fromFile(f);
                        if (att != null) { addAttachment(att); added = true; }
                    }
                    if (added) {
                        Window w = SwingUtilities.getWindowAncestor(this);
                        if (w instanceof ProtonFrame) ((ProtonFrame) w).expandComposer();
                        input.requestFocusInWindow();
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    void addAttachment(Attachment att) {
        if (att == null) return;
        if (att.file != null) {
            for (Attachment ex : attachments) {
                if (ex.file != null && ex.file.getAbsolutePath().equalsIgnoreCase(att.file.getAbsolutePath())) return;
            }
        }
        if (attachments.size() >= 8) attachments.remove(0);
        attachments.add(att);
        rebuildChips();
    }

    void removeAttachment(Attachment att) {
        attachments.remove(att);
        rebuildChips();
    }

    void clearAttachments() {
        if (attachments.isEmpty()) return;
        attachments.clear();
        rebuildChips();
    }

    void rebuildChips() {
        chipStrip.removeAll();
        boolean has = !attachments.isEmpty();
        chipStrip.setVisible(has);
        for (Attachment att : attachments) {
            chipStrip.add(new AttachmentChip(att));
        }
        chipStrip.revalidate();
        chipStrip.repaint();
        Container p = getParent();
        if (p instanceof DockPanel) ((DockPanel) p).syncHeight();
        revalidate();
        repaint();
    }

    private final class AttachmentChip extends JPanel {
        AttachmentChip(Attachment att) {
            setOpaque(false);
            setLayout(new FlowLayout(FlowLayout.LEFT, 5, 2));
            setBorder(new EmptyBorder(1, 6, 1, 5));

            if (att.isImage) {
                final BufferedImage thumb = att.previewThumb(28);
                JComponent preview = new JComponent() {
                    { setPreferredSize(new Dimension(28, 28)); setOpaque(false); }
                    @Override protected void paintComponent(Graphics g) {
                        if (thumb != null) g.drawImage(thumb, 0, 0, 28, 28, null);
                    }
                };
                add(preview);
            } else {
                final Color dot = att.dotColor();
                JComponent dotComp = new JComponent() {
                    { setPreferredSize(new Dimension(10, 22)); setOpaque(false); }
                    @Override protected void paintComponent(Graphics g) {
                        Graphics2D g2 = (Graphics2D) g.create();
                        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                        g2.setColor(dot);
                        g2.fill(new Ellipse2D.Float(1f, (getHeight() - 7f) / 2f, 7f, 7f));
                        g2.dispose();
                    }
                };
                add(dotComp);
            }

            JLabel nameLbl = new JLabel(att.pillLabel());
            nameLbl.setForeground(new Color(0xE2E8F0));
            nameLbl.setFont(Fnt.get(Font.BOLD, 11f));
            add(nameLbl);

            if (att.isCodeFile()) {
                JLabel ideLbl = new JLabel("Open in IDE") {
                    private boolean h = false;
                    {
                        setOpaque(false);
                        setForeground(Theme.ACCENT);
                        setFont(Fnt.get(Font.BOLD, 10f));
                        setBorder(new EmptyBorder(2, 6, 2, 6));
                        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                        addMouseListener(new MouseAdapter() {
                            @Override public void mouseEntered(MouseEvent e) { h = true; repaint(); }
                            @Override public void mouseExited(MouseEvent e) { h = false; repaint(); }
                            @Override public void mousePressed(MouseEvent e) {
                                Window w = SwingUtilities.getWindowAncestor(ComposerPanel.this);
                                if (w instanceof ProtonFrame) ((ProtonFrame) w).openAttachmentInIde(att);
                            }
                        });
                    }
                    @Override protected void paintComponent(Graphics g) {
                        Graphics2D g2 = UiKit.aa(g);
                        g2.setColor(Theme.alpha(Theme.ACCENT, h ? 0.22 : 0.12));
                        g2.fill(new RoundRectangle2D.Float(0, 0, getWidth(), getHeight(), 10f, 10f));
                        g2.setColor(Theme.alpha(Theme.ACCENT, h ? 0.65 : 0.35));
                        g2.draw(new RoundRectangle2D.Float(0.5f, 0.5f, getWidth() - 1f, getHeight() - 1f, 10f, 10f));
                        g2.dispose();
                        super.paintComponent(g);
                    }
                };
                add(ideLbl);
            }

            JComponent rmBtn = new JComponent() {
                private boolean h = false;
                {
                    setPreferredSize(new Dimension(16, 18));
                    setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
                    setToolTipText("Remove attachment");
                    addMouseListener(new MouseAdapter() {
                        @Override public void mouseEntered(MouseEvent e) { h = true; repaint(); }
                        @Override public void mouseExited(MouseEvent e) { h = false; repaint(); }
                        @Override public void mousePressed(MouseEvent e) { removeAttachment(att); }
                    });
                }
                @Override protected void paintComponent(Graphics g) {
                    Graphics2D g2 = (Graphics2D) g.create();
                    g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    g2.setColor(h ? new Color(0xFDA4AF) : new Color(0x94A3B8));
                    g2.setStroke(new BasicStroke(1.3f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                    float cx = getWidth() / 2f, cy = getHeight() / 2f;
                    g2.draw(new Line2D.Float(cx - 3f, cy - 3f, cx + 3f, cy + 3f));
                    g2.draw(new Line2D.Float(cx + 3f, cy - 3f, cx - 3f, cy + 3f));
                    g2.dispose();
                }
            };
            add(rmBtn);
        }

        @Override public Dimension getPreferredSize() {
            Dimension d = super.getPreferredSize();
            return new Dimension(d.width, Math.max(34, d.height));
        }

        @Override protected void paintComponent(Graphics g) {
            Graphics2D g2 = (Graphics2D) g.create();
            g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            int w = getWidth(), h = getHeight();
            RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 14f, 14f);
            g2.setColor(new Color(14, 13, 30, 228));
            g2.fill(rr);
            g2.setColor(new Color(139, 92, 246, 86));
            g2.setStroke(new BasicStroke(1f));
            g2.draw(rr);
            g2.dispose();
        }
    }

    void setExpanded(boolean on) {
        Window w = SwingUtilities.getWindowAncestor(this);
        if (w instanceof ProtonFrame) ((ProtonFrame) w).s.composerExpanded = on;
    }

    private void submitAndClose() {
        hideQuickActions();
        String v = input.getText();
        boolean hasText = v != null && !v.trim().isEmpty();
        if (!hasText && attachments.isEmpty()) return;
        List<Attachment> snap = attachments.isEmpty() ? null : new ArrayList<>(attachments);
        input.setText("");
        clearAttachments();
        Window w = SwingUtilities.getWindowAncestor(ComposerPanel.this);
        if (w instanceof ProtonFrame) {
            ((ProtonFrame) w).submitQuery(v == null ? "" : v, snap);
            ((ProtonFrame) w).collapseComposer();
        }
    }

    public void doLayout() {
        int w = getWidth(), h = getHeight();
        if (w < 10 || h < 10) return;
        int yOff = 0;
        int qh = quickBarHeight();
        if (qh > 0) {
            quickBar.setBounds(6, yOff, Math.max(40, w - 12), qh - 6);
            yOff += qh;
        } else {
            quickBar.setBounds(0, 0, 0, 0);
        }
        int chipH = chipStripHeight();
        if (chipH > 0) {
            chipStrip.setBounds(10, yOff, Math.max(40, w - 20), chipH - 4);
            yOff += chipH;
        } else {
            chipStrip.setBounds(0, 0, 0, 0);
        }
        int pillY = yOff;
        int ph = Math.max(20, h - pillY);

        float e = s.composerExpand;
        float aLead = e;
        attach.setAlpha(aLead);
        snip.setAlpha(aLead);
        quickClip.setAlpha(aLead);
        send.alpha = e;
        boolean showLead = aLead > 0.02f;
        attach.setVisible(showLead);
        snip.setVisible(showLead);
        quickClip.setVisible(showLead);

        int padL = 9, padR = 8;
        int leadW = Math.round(116 * e);
        int sendW = Math.round(84 * e);
        int micD = 40;
        int rightW = micD + (sendW > 0 ? 6 + sendW : 0);
        int inputX = padL + leadW + (leadW > 0 ? 4 : 6);
        int inputW = w - padR - rightW - inputX;
        if (inputW < 40) inputW = 40;
        int inputH = 26;
        input.setBounds(inputX, pillY + (ph - inputH) / 2, inputW, inputH);

        int by = pillY + (ph - 38) / 2;
        attach.setBounds(padL, by, 38, 38);
        snip.setBounds(padL + 38, by, 38, 38);
        quickClip.setBounds(padL + 76, by, 38, 38);

        int micX = w - padR - rightW;
        mic.setBounds(micX, pillY + (ph - micD) / 2, micD, micD);
        if (sendW > 0) send.setBounds(w - padR - sendW, pillY + (ph - 36) / 2, sendW, 36);
        else           send.setBounds(w - padR, pillY + (ph - 36) / 2, 0, 36);
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = UiKit.aa(g);
        int w = getWidth(), pillY = topTrayHeight(), h = Math.max(20, getHeight() - pillY);
        float e = s.composerExpand;

        g2.translate(0, pillY);
        RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1, h - 1, h, h);
        g2.setColor(new Color(14, 19, 32, Math.round(204 + 14 * e)));
        g2.fill(rr);

        Color bCol = s.micActive
                ? Theme.OK
                : (input.hasFocus() ? Theme.BORDER_FOCUS : new Color(0x263046));
        g2.setColor(bCol);
        g2.setStroke(new BasicStroke(1f));
        g2.draw(rr);

        g2.dispose();
    }
}
