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
public class SettingsPanel extends JComponent {
    private static final int PANEL_W = 396;
    private static final int C_VOICE_H = 162;
    private static final int C_QS_H = 100;
    private static final int C_APPEAR_H = 66;
    private static final int C_BYOK_H = 72;
    private static final int C_LOCAL_H = 204;
    private static final int C_SYS_H = 250;
    private static final int ADV_BAR_H = 46;
    private static final int C_VIS_H = 104;
    private static final int C_LIVE_H = 156;
    private static final int C_PLIVE_H = 162;
    private static final int C_MEM_H = 148;
    private static final int C_MISSION_H = 56;
    private static final int GAP = 8;
    private static final int FOOTER_PAD = 12 + 24 + 16;
    private static final int CONTENT_H_COLLAPSED = 56 + C_VOICE_H + GAP + C_QS_H + GAP + C_APPEAR_H + GAP
            + C_BYOK_H + GAP + C_LOCAL_H + GAP + C_SYS_H + GAP + ADV_BAR_H + FOOTER_PAD;
    private static final int ADV_SECTION_H = GAP + C_VIS_H + GAP + C_LIVE_H + GAP + C_PLIVE_H
            + GAP + C_MEM_H + GAP + C_MISSION_H;
    private static final int CONTENT_H_EXPANDED = CONTENT_H_COLLAPSED + ADV_SECTION_H;

    private final Runnable onClose;
    private final java.util.function.Consumer<Boolean> onWake;
    private final java.util.function.Consumer<Integer> onNoise;
    private final Runnable onChangeKeys;
    private final Runnable onQuit;
    private boolean wakeOn;
    private int noiseLevel;
    private float wakeAnim;
    private float autoAnim;
    private float summonAnim;
    private float targetRingAnim;
    private float trayAnim;
    private float startupAnim;
    private float adaptiveMemAnim;
    private float cdpAnim;
    private float liveShareScreenAnim;
    private javax.swing.Timer toggleTimer;
    private int scrollY = 0;

    private boolean hoverClose = false, hoverChange = false, hoverRefreshLocal = false, hoverUpdate = false;
    private boolean hoverWake = false, hoverAuto = false, hoverSummon = false, hoverTargetRing = false;
    private boolean hoverTray = false, hoverStartup = false, hoverQuit = false;
    private boolean hoverAdaptiveMem = false, hoverManageMem = false, hoverCdp = false, hoverRollback = false;
    private boolean overDoctor = false;
    private boolean advancedExpanded = false;
    private boolean overAdvanced = false;
    private boolean doctorBusy = false;
    private String doctorSummary = "";
    private Color doctorSummaryColor = null;
    private ProtonDoctor.DoctorReport lastDoctorReport = null;
    private boolean hoverLiveShareScreen = false;
    private int hoverSeg = -1;

    private final Rectangle toggleR = new Rectangle();
    private final Rectangle wakeRowR = new Rectangle();
    private final Rectangle summonToggleR = new Rectangle();
    private final Rectangle summonRowR = new Rectangle();
    private final Rectangle targetRingR = new Rectangle();
    private final Rectangle targetRingRowR = new Rectangle();
    private final Rectangle adaptiveMemR = new Rectangle();
    private final Rectangle adaptiveMemRowR = new Rectangle();
    private final Rectangle manageMemR = new Rectangle();
    private final Rectangle cdpR = new Rectangle();
    private final Rectangle cdpRowR = new Rectangle();
    private final Rectangle liveShareScreenR = new Rectangle();
    private final Rectangle liveShareScreenRowR = new Rectangle();
    private final Rectangle rollbackR = new Rectangle();
    private final Rectangle doctorR = new Rectangle();
    private final Rectangle advancedBarR = new Rectangle();
    private final Rectangle closeR = new Rectangle();
    private final Rectangle keysR = new Rectangle();
    private final Rectangle localRefreshR = new Rectangle();
    private final Rectangle updateR = new Rectangle();
    private final Rectangle updateCardR = new Rectangle();
    private final Rectangle autoR = new Rectangle();
    private final Rectangle autoRowR = new Rectangle();
    private final Rectangle trayR = new Rectangle();
    private final Rectangle trayRowR = new Rectangle();
    private final Rectangle startupR = new Rectangle();
    private final Rectangle startupRowR = new Rectangle();
    private final Rectangle quitR = new Rectangle();
    private final Rectangle[] segR = {new Rectangle(), new Rectangle(), new Rectangle()};
    final JComboBox<Theme.AccentPreset> themeCombo;
    final JComboBox<String> summonHotkeyCombo;
    final JComboBox<String> aiModeCombo;
    final JComboBox<String> localProvCombo;
    final JComboBox<String> localModelCombo;
    final JTextField localUrlField;
    final JComboBox<String> visionModelCombo;
    final JComboBox<String> fastModelCombo;
    final JComboBox<String> takeoverCombo;
    final JTextField privacyExcludedField;
    final JComboBox<String> liveVoiceModelCombo;
    final JComboBox<String> fastClickModelCombo;
    final JComboBox<String> guardPolicyCombo;
    final JComboBox<String> maxStepsCombo;
    private boolean syncingTheme = false;
    private boolean syncingLocalAi = false;
    private boolean syncingSummon = false;
    private boolean syncingMission = false;
    private boolean syncingVision = false;
    private boolean syncingLive = false;
    private static final String NO_MODELS_LABEL = "No models detected";

    SettingsPanel(boolean wakeOn, java.util.function.Consumer<Boolean> onWake, Runnable onClose,
                  int noiseLevel, java.util.function.Consumer<Integer> onNoise,
                  Runnable onChangeKeys, Runnable onQuit) {
        this.wakeOn = wakeOn;
        this.onWake = onWake;
        this.onClose = onClose;
        this.noiseLevel = noiseLevel;
        this.onNoise = onNoise;
        this.onChangeKeys = onChangeKeys;
        this.onQuit = onQuit;
        this.wakeAnim = wakeOn ? 1f : 0f;
        this.autoAnim = UpdateKit.auto ? 1f : 0f;
        this.summonAnim = GlobalHotkeyHook.enabled ? 1f : 0f;
        this.targetRingAnim = TargetRingOverlay.enabled ? 1f : 0f;
        this.trayAnim = ProtonTray.minimizeToTray ? 1f : 0f;
        this.startupAnim = ProtonTray.startWithWindows ? 1f : 0f;
        this.adaptiveMemAnim = MemoryVault.enabled ? 1f : 0f;
        this.cdpAnim = CdpBrowserKit.enabled ? 1f : 0f;
        this.liveShareScreenAnim = AppState.liveShareScreenOnStart ? 1f : 0f;
        setOpaque(false);
        setLayout(null);
        setPreferredSize(new Dimension(PANEL_W, contentHeight()));
        setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        UpdateKit.setRepaintHook(this::repaint);

        themeCombo = createThemeCombo();
        themeCombo.setSelectedItem(Theme.currentPreset);
        themeCombo.addActionListener(e -> {
            if (syncingTheme) return;
            Object sel = themeCombo.getSelectedItem();
            if (sel instanceof Theme.AccentPreset) {
                Theme.applyPreset((Theme.AccentPreset) sel, true);
            }
        });
        add(themeCombo);

        summonHotkeyCombo = createStringCombo(GlobalHotkeyHook.HOTKEY_LABELS);
        summonHotkeyCombo.setSelectedIndex(GlobalHotkeyHook.hotkeyIndex());
        summonHotkeyCombo.addActionListener(e -> {
            if (syncingSummon) return;
            int idx = summonHotkeyCombo.getSelectedIndex();
            if (idx >= 0 && idx < GlobalHotkeyHook.HOTKEY_KEYS.length) {
                GlobalHotkeyHook.setHotkeyKey(GlobalHotkeyHook.HOTKEY_KEYS[idx]);
                repaint();
            }
        });
        add(summonHotkeyCombo);

        aiModeCombo = createStringCombo(LocalAiKit.MODE_LABELS);
        aiModeCombo.setSelectedIndex(LocalAiKit.modeIndex());
        aiModeCombo.addActionListener(e -> {
            if (syncingLocalAi) return;
            int idx = aiModeCombo.getSelectedIndex();
            if (idx >= 0 && idx < LocalAiKit.MODE_KEYS.length) {
                LocalAiKit.setAiMode(LocalAiKit.MODE_KEYS[idx]);
                if (LocalAiKit.isLocalOnly() && !LocalAiKit.lastDetect.connected) {
                    LocalAiKit.detectAsync(null);
                }
                repaint();
            }
        });
        add(aiModeCombo);

        localProvCombo = createStringCombo(LocalAiKit.PROV_LABELS);
        localProvCombo.setSelectedIndex(LocalAiKit.providerIndex());
        localProvCombo.addActionListener(e -> {
            if (syncingLocalAi) return;
            int idx = localProvCombo.getSelectedIndex();
            if (idx >= 0 && idx < LocalAiKit.PROV_KEYS.length) {
                LocalAiKit.setLocalProvider(LocalAiKit.PROV_KEYS[idx]);
                LocalAiKit.detectAsync(null);
                repaint();
            }
        });
        add(localProvCombo);

        localModelCombo = createStringCombo(new String[]{NO_MODELS_LABEL});
        localModelCombo.addActionListener(e -> {
            if (syncingLocalAi) return;
            Object sel = localModelCombo.getSelectedItem();
            if (sel instanceof String) {
                String m = ((String) sel).trim();
                if (!m.isEmpty() && !NO_MODELS_LABEL.equals(m)) {
                    LocalAiKit.setLocalModel(m);
                }
            }
        });
        add(localModelCombo);

        localUrlField = createUrlField();
        add(localUrlField);

        visionModelCombo = createStringCombo(VisionModelRouter.MODEL_LABELS);
        visionModelCombo.setSelectedIndex(VisionModelRouter.selectedIndex());
        visionModelCombo.addActionListener(e -> {
            if (syncingVision) return;
            int idx = visionModelCombo.getSelectedIndex();
            if (idx >= 0 && idx < VisionModelRouter.MODEL_KEYS.length) {
                VisionModelRouter.setSelectedModelKey(VisionModelRouter.MODEL_KEYS[idx]);
                repaint();
            }
        });
        add(visionModelCombo);

        fastModelCombo = createStringCombo(AppState.FAST_DECISION_LABELS);
        fastModelCombo.setSelectedIndex(AppState.fastDecisionModelIndex());
        fastModelCombo.addActionListener(e -> {
            if (syncingLive) return;
            int idx = fastModelCombo.getSelectedIndex();
            if (idx >= 0 && idx < AppState.FAST_DECISION_MODELS.length) {
                AppState.setFastDecisionModel(AppState.FAST_DECISION_MODELS[idx]);
                refreshLiveState();
                repaint();
            }
        });
        add(fastModelCombo);

        takeoverCombo = createStringCombo(AppState.TAKEOVER_PX_LABELS);
        takeoverCombo.setSelectedIndex(AppState.takeoverIndex());
        takeoverCombo.addActionListener(e -> {
            if (syncingLive) return;
            int idx = takeoverCombo.getSelectedIndex();
            if (idx >= 0 && idx < AppState.TAKEOVER_PX_OPTIONS.length) {
                AppState.setTakeoverPx(AppState.TAKEOVER_PX_OPTIONS[idx]);
                repaint();
            }
        });
        add(takeoverCombo);

        privacyExcludedField = new JTextField(PrivacyShield.getExcludedKeywordsCsv());
        privacyExcludedField.setFont(Fnt.get(Font.PLAIN, 11f));
        privacyExcludedField.setForeground(Theme.TEXT);
        privacyExcludedField.setBackground(Theme.ELEVATED);
        privacyExcludedField.setCaretColor(Theme.ACCENT);
        privacyExcludedField.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Theme.BORDER, 1),
                BorderFactory.createEmptyBorder(3, 8, 3, 8)));
        privacyExcludedField.addActionListener(e -> {
            PrivacyShield.setExcludedKeywordsFromCsv(privacyExcludedField.getText());
            repaint();
        });
        privacyExcludedField.addFocusListener(new FocusAdapter() {
            @Override public void focusLost(FocusEvent e) {
                if (!syncingLive) {
                    PrivacyShield.setExcludedKeywordsFromCsv(privacyExcludedField.getText());
                }
            }
        });
        add(privacyExcludedField);

        liveVoiceModelCombo = createStringCombo(AppState.LIVE_VOICE_LABELS);
        liveVoiceModelCombo.setSelectedIndex(AppState.liveVoiceModelIndex());
        liveVoiceModelCombo.addActionListener(e -> {
            if (syncingLive) return;
            int idx = liveVoiceModelCombo.getSelectedIndex();
            if (idx >= 0 && idx < AppState.LIVE_VOICE_MODELS.length) {
                AppState.setLiveVoiceModel(AppState.LIVE_VOICE_MODELS[idx]);
                repaint();
            }
        });
        add(liveVoiceModelCombo);

        fastClickModelCombo = createStringCombo(AppState.FAST_DECISION_LABELS);
        fastClickModelCombo.setSelectedIndex(AppState.fastDecisionModelIndex());
        fastClickModelCombo.addActionListener(e -> {
            if (syncingLive) return;
            int idx = fastClickModelCombo.getSelectedIndex();
            if (idx >= 0 && idx < AppState.FAST_DECISION_MODELS.length) {
                AppState.setFastDecisionModel(AppState.FAST_DECISION_MODELS[idx]);
                refreshLiveState();
                repaint();
            }
        });
        add(fastClickModelCombo);

        guardPolicyCombo = createStringCombo(AppState.GUARD_POLICY_LABELS);
        guardPolicyCombo.setSelectedIndex(AppState.defaultGuardPolicyIndex());
        guardPolicyCombo.addActionListener(e -> {
            if (syncingLive) return;
            int idx = guardPolicyCombo.getSelectedIndex();
            if (idx >= 0 && idx < AppState.GUARD_POLICY_KEYS.length) {
                AppState.setDefaultGuardPolicy(AppState.GUARD_POLICY_KEYS[idx]);
                repaint();
            }
        });
        add(guardPolicyCombo);

        maxStepsCombo = createStringCombo(MissionRunner.STEP_CAP_LABELS);
        maxStepsCombo.setSelectedIndex(MissionRunner.stepCapIndex());
        maxStepsCombo.addActionListener(e -> {
            if (syncingMission) return;
            int idx = maxStepsCombo.getSelectedIndex();
            if (idx >= 0 && idx < MissionRunner.STEP_CAP_OPTIONS.length) {
                MissionRunner.setMaxSteps(MissionRunner.STEP_CAP_OPTIONS[idx]);
                repaint();
            }
        });
        add(maxStepsCombo);
        refreshLocalAiState();

        toggleTimer = new javax.swing.Timer(16, e -> {
            float wt = SettingsPanel.this.wakeOn ? 1f : 0f;
            float at = UpdateKit.auto ? 1f : 0f;
            float st = GlobalHotkeyHook.enabled ? 1f : 0f;
            float tr = TargetRingOverlay.enabled ? 1f : 0f;
            float ty = ProtonTray.minimizeToTray ? 1f : 0f;
            float ws = ProtonTray.startWithWindows ? 1f : 0f;
            float am = MemoryVault.enabled ? 1f : 0f;
            float cp = CdpBrowserKit.enabled ? 1f : 0f;
            float ls = AppState.liveShareScreenOnStart ? 1f : 0f;
            wakeAnim += (wt - wakeAnim) * 0.28f;
            autoAnim += (at - autoAnim) * 0.28f;
            summonAnim += (st - summonAnim) * 0.28f;
            targetRingAnim += (tr - targetRingAnim) * 0.28f;
            trayAnim += (ty - trayAnim) * 0.28f;
            startupAnim += (ws - startupAnim) * 0.28f;
            adaptiveMemAnim += (am - adaptiveMemAnim) * 0.28f;
            cdpAnim += (cp - cdpAnim) * 0.28f;
            liveShareScreenAnim += (ls - liveShareScreenAnim) * 0.28f;
            boolean doneW = Math.abs(wt - wakeAnim) < 0.01f;
            boolean doneA = Math.abs(at - autoAnim) < 0.01f;
            boolean doneS = Math.abs(st - summonAnim) < 0.01f;
            boolean doneT = Math.abs(tr - targetRingAnim) < 0.01f;
            boolean doneTy = Math.abs(ty - trayAnim) < 0.01f;
            boolean doneWs = Math.abs(ws - startupAnim) < 0.01f;
            boolean doneAm = Math.abs(am - adaptiveMemAnim) < 0.01f;
            boolean doneCp = Math.abs(cp - cdpAnim) < 0.01f;
            boolean doneLs = Math.abs(ls - liveShareScreenAnim) < 0.01f;
            if (doneW) wakeAnim = wt;
            if (doneA) autoAnim = at;
            if (doneS) summonAnim = st;
            if (doneT) targetRingAnim = tr;
            if (doneTy) trayAnim = ty;
            if (doneWs) startupAnim = ws;
            if (doneAm) adaptiveMemAnim = am;
            if (doneCp) cdpAnim = cp;
            if (doneLs) liveShareScreenAnim = ls;
            repaint();
            if (doneW && doneA && doneS && doneT && doneTy && doneWs && doneAm && doneCp && doneLs) toggleTimer.stop();
        });
        toggleTimer.setCoalesce(true);

        addMouseListener(new MouseAdapter() {
            public void mousePressed(MouseEvent e) {
                Point p = e.getPoint();
                if (closeR.contains(p)) { SettingsPanel.this.onClose.run(); return; }
                if (p.y < 58) return;
                if (quitR.contains(p)) {
                    if (SettingsPanel.this.onQuit != null) SettingsPanel.this.onQuit.run();
                    return;
                }
                if (keysR.contains(p)) { SettingsPanel.this.onChangeKeys.run(); return; }
                if (localRefreshR.contains(p)) { LocalAiKit.detectAsync(null); repaint(); return; }
                if (updateR.contains(p)) { UpdateKit.pressUpdate(); repaint(); return; }
                if (rollbackR.contains(p)) {
                    if (BootGuard.hasBackup()) BootGuard.rollbackNowAsync();
                    return;
                }
                if (doctorR.contains(p)) {
                    if (!doctorBusy) runDoctorAsync();
                    return;
                }
                if (advancedBarR.contains(p)) {
                    advancedExpanded = !advancedExpanded;
                    setPreferredSize(new Dimension(PANEL_W, contentHeight()));
                    int maxScroll = Math.max(0, contentHeight() - getHeight());
                    if (scrollY > maxScroll) scrollY = maxScroll;
                    if (!advancedExpanded) {
                        hoverTargetRing = hoverLiveShareScreen = hoverAdaptiveMem = hoverManageMem = hoverCdp = false;
                        clearAdvancedHitBounds();
                    }
                    syncChildBounds();
                    revalidate();
                    repaint();
                    return;
                }
                if (advancedExpanded && manageMemR.contains(p)) {
                    Window owner = SwingUtilities.getWindowAncestor(SettingsPanel.this);
                    new MemoryManagerDialog(owner, SettingsPanel.this::repaint).setVisible(true);
                    return;
                }
                if (advancedExpanded && (adaptiveMemR.contains(p) || adaptiveMemRowR.contains(p))) {
                    MemoryVault.setEnabled(!MemoryVault.enabled);
                    toggleTimer.start();
                    repaint();
                    return;
                }
                if (advancedExpanded && (cdpR.contains(p) || cdpRowR.contains(p))) {
                    CdpBrowserKit.setEnabled(!CdpBrowserKit.enabled);
                    toggleTimer.start();
                    repaint();
                    return;
                }
                if (advancedExpanded && (liveShareScreenR.contains(p) || liveShareScreenRowR.contains(p))) {
                    AppState.setLiveShareScreenOnStart(!AppState.liveShareScreenOnStart);
                    toggleTimer.start();
                    repaint();
                    return;
                }
                if (advancedExpanded && (targetRingR.contains(p) || targetRingRowR.contains(p))) {
                    TargetRingOverlay.setEnabled(!TargetRingOverlay.enabled);
                    toggleTimer.start();
                    repaint();
                    return;
                }
                if (summonToggleR.contains(p) || summonRowR.contains(p)) {
                    GlobalHotkeyHook.setEnabled(!GlobalHotkeyHook.enabled);
                    toggleTimer.start();
                    repaint();
                    return;
                }
                if (autoR.contains(p) || autoRowR.contains(p)) {
                    UpdateKit.setAuto(!UpdateKit.auto);
                    toggleTimer.start();
                    repaint();
                    return;
                }
                if (trayR.contains(p) || trayRowR.contains(p)) {
                    boolean next = !ProtonTray.minimizeToTray;
                    ProtonTray.setMinimizeToTray(next);
                    if (next) {
                        Window w = SwingUtilities.getWindowAncestor(SettingsPanel.this);
                        if (w instanceof ProtonFrame) ((ProtonFrame) w).ensureTray();
                    } else if (!Prefs.getBool("wake", false)) {
                        ProtonTray.remove();
                    }
                    toggleTimer.start();
                    repaint();
                    return;
                }
                if (startupR.contains(p) || startupRowR.contains(p)) {
                    ProtonTray.setStartWithWindows(!ProtonTray.startWithWindows);
                    toggleTimer.start();
                    repaint();
                    return;
                }
                for (int i = 0; i < segR.length; i++) {
                    if (segR[i].contains(p)) {
                        SettingsPanel.this.noiseLevel = i;
                        repaint();
                        SettingsPanel.this.onNoise.accept(i);
                        return;
                    }
                }
                if (toggleR.contains(p) || wakeRowR.contains(p)) {
                    SettingsPanel.this.wakeOn = !SettingsPanel.this.wakeOn;
                    toggleTimer.start();
                    repaint();
                    SettingsPanel.this.onWake.accept(SettingsPanel.this.wakeOn);
                }
            }
            public void mouseExited(MouseEvent e) {
                if (hoverClose || hoverChange || hoverRefreshLocal || hoverUpdate || hoverWake
                        || hoverAuto || hoverSummon || hoverTargetRing
                        || hoverTray || hoverStartup
                        || hoverAdaptiveMem || hoverManageMem || hoverCdp || hoverRollback || overDoctor || overAdvanced || hoverQuit
                        || hoverLiveShareScreen || hoverSeg != -1) {
                    hoverClose = hoverChange = hoverRefreshLocal = hoverUpdate = hoverWake = hoverAuto
                            = hoverSummon = hoverTargetRing = hoverTray = hoverStartup
                            = hoverAdaptiveMem = hoverManageMem = hoverCdp = hoverRollback = overDoctor = overAdvanced = hoverQuit
                            = hoverLiveShareScreen = false;
                    hoverSeg = -1;
                    repaint();
                }
            }
        });

        addMouseMotionListener(new MouseMotionAdapter() {
            public void mouseMoved(MouseEvent e) {
                Point p = e.getPoint();
                boolean hc = closeR.contains(p);
                boolean hch = p.y >= 58 && keysR.contains(p);
                boolean hrl = p.y >= 58 && localRefreshR.contains(p);
                boolean hu = p.y >= 58 && updateR.contains(p);
                boolean hrb = p.y >= 58 && rollbackR.contains(p);
                boolean hdoc = p.y >= 58 && doctorR.contains(p);
                boolean hadv = p.y >= 58 && advancedBarR.contains(p);
                boolean hw = p.y >= 58 && (toggleR.contains(p) || wakeRowR.contains(p));
                boolean hsm = p.y >= 58 && (summonToggleR.contains(p) || summonRowR.contains(p));
                boolean htr = advancedExpanded && p.y >= 58 && (targetRingR.contains(p) || targetRingRowR.contains(p));
                boolean hmm = advancedExpanded && p.y >= 58 && manageMemR.contains(p);
                boolean ham = advancedExpanded && p.y >= 58 && !hmm && (adaptiveMemR.contains(p) || adaptiveMemRowR.contains(p));
                boolean hcdp = advancedExpanded && p.y >= 58 && (cdpR.contains(p) || cdpRowR.contains(p));
                boolean hlss = advancedExpanded && p.y >= 58 && (liveShareScreenR.contains(p) || liveShareScreenRowR.contains(p));
                boolean ha = p.y >= 58 && (autoR.contains(p) || autoRowR.contains(p));
                boolean hty = p.y >= 58 && (trayR.contains(p) || trayRowR.contains(p));
                boolean hst = p.y >= 58 && (startupR.contains(p) || startupRowR.contains(p));
                boolean hqt = p.y >= 58 && quitR.contains(p);
                int hs = -1;
                if (p.y >= 58) {
                    for (int i = 0; i < segR.length; i++) {
                        if (segR[i].contains(p)) { hs = i; break; }
                    }
                }
                if (hc != hoverClose || hch != hoverChange || hrl != hoverRefreshLocal || hu != hoverUpdate
                        || hrb != hoverRollback || hdoc != overDoctor || hadv != overAdvanced || hw != hoverWake || hsm != hoverSummon || htr != hoverTargetRing
                        || hmm != hoverManageMem || ham != hoverAdaptiveMem || hcdp != hoverCdp || hlss != hoverLiveShareScreen
                        || ha != hoverAuto || hty != hoverTray || hst != hoverStartup || hqt != hoverQuit
                        || hs != hoverSeg) {
                    hoverClose = hc; hoverChange = hch; hoverRefreshLocal = hrl; hoverUpdate = hu;
                    hoverRollback = hrb; overDoctor = hdoc; overAdvanced = hadv; hoverWake = hw; hoverSummon = hsm; hoverTargetRing = htr;
                    hoverManageMem = hmm; hoverAdaptiveMem = ham; hoverCdp = hcdp; hoverLiveShareScreen = hlss;
                    hoverAuto = ha; hoverTray = hty; hoverStartup = hst; hoverQuit = hqt; hoverSeg = hs;
                    repaint();
                }
                String tip = null;
                if (p.y >= 58 && doctorR.contains(p)) {
                    tip = lastDoctorReport != null
                            ? ("PROTON Doctor: " + ProtonDoctor.summarize(lastDoctorReport) + " (click to re-check)")
                            : "Diagnose and auto-repair classpath, version drift, commits, config, and GitHub reachability";
                } else if (p.y >= 58 && rollbackR.contains(p)) {
                    String bv = BootGuard.backupVersion();
                    tip = BootGuard.hasBackup()
                            ? ("Revert live build to " + (bv.isEmpty() ? "last verified backup" : bv))
                            : "No backup snapshot stored yet (created automatically on update)";
                } else if (p.y >= 58 && updateCardR.contains(p)) {
                    String errDet = UpdateKit.errorDetail;
                    if (errDet != null && !errDet.isEmpty()) tip = errDet;
                }
                setToolTipText(tip);
            }
        });

        addMouseWheelListener(e -> {
            int maxScroll = Math.max(0, contentHeight() - getHeight());
            if (maxScroll <= 0) { scrollY = 0; syncChildBounds(); return; }
            scrollY = Math.max(0, Math.min(maxScroll, scrollY + e.getUnitsToScroll() * 16));
            syncChildBounds();
            repaint();
        });
    }

    private <T> void installDarkComboUI(JComboBox<T> cb) {
        cb.setOpaque(false);
        cb.setFocusable(false);
        cb.setFont(Fnt.get(Font.BOLD, 11.5f));
        cb.setForeground(Theme.TEXT);
        cb.setBackground(Theme.ELEVATED);
        cb.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        cb.setBorder(BorderFactory.createEmptyBorder(2, 6, 2, 4));
        cb.setUI(new javax.swing.plaf.basic.BasicComboBoxUI() {
            @Override
            protected JButton createArrowButton() {
                JButton b = new JButton() {
                    @Override protected void paintComponent(Graphics g) {
                        Graphics2D g2 = UiKit.aa(g);
                        int w = getWidth(), h = getHeight();
                        double cx = w / 2.0, cy = h / 2.0 + 0.5;
                        Path2D.Double p = new Path2D.Double();
                        p.moveTo(cx - 4, cy - 2);
                        p.lineTo(cx, cy + 2.5);
                        p.lineTo(cx + 4, cy - 2);
                        g2.setColor(Theme.TEXT2);
                        g2.setStroke(new BasicStroke(1.6f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                        g2.draw(p);
                        g2.dispose();
                    }
                };
                b.setOpaque(false);
                b.setContentAreaFilled(false);
                b.setBorderPainted(false);
                b.setFocusPainted(false);
                b.setPreferredSize(new Dimension(22, 24));
                return b;
            }
            @Override
            protected javax.swing.plaf.basic.ComboPopup createPopup() {
                return new javax.swing.plaf.basic.BasicComboPopup(comboBox) {
                    @Override protected void configurePopup() {
                        super.configurePopup();
                        setBorder(BorderFactory.createLineBorder(Theme.BORDER, 1));
                        setBackground(Theme.SURFACE);
                    }
                    @Override protected void configureList() {
                        super.configureList();
                        list.setBackground(Theme.SURFACE);
                        list.setForeground(Theme.TEXT);
                        list.setSelectionBackground(Theme.ELEVATED);
                        list.setSelectionForeground(Theme.TEXT);
                    }
                };
            }
            @Override
            public void paintCurrentValueBackground(Graphics g, Rectangle bounds, boolean hasFocus) {}
            @Override
            public void paint(Graphics g, JComponent c) {
                Graphics2D g2 = UiKit.aa(g);
                int w = c.getWidth(), h = c.getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 8f, 8f);
                g2.setColor(Theme.ELEVATED);
                g2.fill(rr);
                g2.setColor(comboBox.isPopupVisible() ? Theme.BORDER_FOCUS : Theme.BORDER);
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
                g2.dispose();
                super.paint(g, c);
            }
        });
    }

    private JComboBox<String> createStringCombo(String[] items) {
        JComboBox<String> cb = new JComboBox<>(items);
        installDarkComboUI(cb);
        cb.setMaximumRowCount(8);
        cb.setRenderer(new ListCellRenderer<String>() {
            private final JLabel lbl = new JLabel();
            {
                lbl.setFont(Fnt.get(Font.BOLD, 11f));
            }
            @Override
            public Component getListCellRendererComponent(JList<? extends String> list, String value,
                    int index, boolean isSelected, boolean cellHasFocus) {
                String txt = value == null ? "" : value;
                lbl.setText(txt);
                boolean emptyHint = NO_MODELS_LABEL.equals(txt);
                if (index < 0) {
                    lbl.setOpaque(false);
                    lbl.setForeground(emptyHint ? Theme.TEXT3 : Theme.TEXT);
                    lbl.setBorder(new EmptyBorder(0, 6, 0, 2));
                } else {
                    lbl.setOpaque(true);
                    lbl.setBackground(isSelected ? Theme.ELEVATED : Theme.SURFACE);
                    lbl.setForeground(emptyHint ? Theme.TEXT3 : (isSelected ? Theme.TEXT : Theme.TEXT2));
                    lbl.setBorder(new EmptyBorder(6, 10, 6, 10));
                }
                return lbl;
            }
        });
        return cb;
    }

    private JTextField createUrlField() {
        JTextField tf = new JTextField(LocalAiKit.localBaseUrl) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 8f, 8f);
                g2.setColor(Theme.SURFACE);
                g2.fill(rr);
                g2.setColor(isFocusOwner() ? Theme.BORDER_FOCUS : Theme.BORDER);
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
                g2.dispose();
                super.paintComponent(g);
                if (getText().isEmpty()) {
                    Graphics2D gp = UiKit.aa(g);
                    gp.setFont(getFont());
                    gp.setColor(Theme.TEXT3);
                    FontMetrics fm = gp.getFontMetrics();
                    gp.drawString("http://localhost:8080", 9, (h + fm.getAscent() - fm.getDescent()) / 2);
                    gp.dispose();
                }
            }
        };
        tf.setOpaque(false);
        tf.setFont(Fnt.get(Font.PLAIN, 11f));
        tf.setForeground(Theme.TEXT);
        tf.setCaretColor(Theme.ACCENT);
        tf.setBorder(new EmptyBorder(3, 9, 3, 9));
        tf.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            private void sync() {
                if (syncingLocalAi) return;
                String val = tf.getText().trim();
                LocalAiKit.localBaseUrl = val;
                Prefs.setString("ai.local.url", val);
            }
            public void insertUpdate(javax.swing.event.DocumentEvent e) { sync(); }
            public void removeUpdate(javax.swing.event.DocumentEvent e) { sync(); }
            public void changedUpdate(javax.swing.event.DocumentEvent e) { sync(); }
        });
        tf.addActionListener(e -> {
            LocalAiKit.setLocalBaseUrl(tf.getText());
            LocalAiKit.detectAsync(null);
        });
        tf.addFocusListener(new FocusAdapter() {
            @Override public void focusLost(FocusEvent e) {
                LocalAiKit.localBaseUrl = tf.getText().trim();
                Prefs.setString("ai.local.url", LocalAiKit.localBaseUrl);
                repaint();
            }
        });
        return tf;
    }

    private JComboBox<Theme.AccentPreset> createThemeCombo() {
        JComboBox<Theme.AccentPreset> cb = new JComboBox<>(Theme.PRESETS);
        installDarkComboUI(cb);
        cb.setMaximumRowCount(Theme.PRESETS.length);
        cb.setRenderer(new ListCellRenderer<Theme.AccentPreset>() {
            private Theme.AccentPreset curPreset = Theme.currentPreset;
            private final Icon swatch = new Icon() {
                @Override public int getIconWidth() { return 14; }
                @Override public int getIconHeight() { return 14; }
                @Override public void paintIcon(Component c, Graphics g, int x, int y) {
                    Graphics2D g2 = UiKit.aa(g);
                    Color dot = curPreset != null ? curPreset.accent : Theme.ACCENT;
                    g2.setColor(dot);
                    g2.fill(new Ellipse2D.Double(x + 2, y + 2, 10, 10));
                    g2.setColor(new Color(255, 255, 255, 65));
                    g2.setStroke(new BasicStroke(1f));
                    g2.draw(new Ellipse2D.Double(x + 2, y + 2, 10, 10));
                    g2.dispose();
                }
            };
            private final JLabel lbl = new JLabel();
            {
                lbl.setIcon(swatch);
                lbl.setIconTextGap(8);
                lbl.setFont(Fnt.get(Font.BOLD, 11.5f));
                lbl.setBorder(new EmptyBorder(5, 8, 5, 8));
            }
            @Override
            public Component getListCellRendererComponent(JList<? extends Theme.AccentPreset> list,
                    Theme.AccentPreset value, int index, boolean isSelected, boolean cellHasFocus) {
                curPreset = value != null ? value : Theme.currentPreset;
                lbl.setText(curPreset != null ? curPreset.name : "Sapphire Blue");
                if (index < 0) {
                    lbl.setOpaque(false);
                    lbl.setForeground(Theme.TEXT);
                    lbl.setBorder(new EmptyBorder(0, 4, 0, 2));
                } else {
                    lbl.setOpaque(true);
                    lbl.setBackground(isSelected ? Theme.ELEVATED : Theme.SURFACE);
                    lbl.setForeground(isSelected ? Theme.TEXT : Theme.TEXT2);
                    lbl.setBorder(new EmptyBorder(6, 10, 6, 10));
                }
                return lbl;
            }
        });
        return cb;
    }

    private void syncFloatingComp(JComponent comp, int x, int y, int cw, int ch, int panelH) {
        if (comp == null) return;
        boolean vis = y >= 56 && (y + ch) <= panelH - 4;
        if (comp.isVisible() != vis) comp.setVisible(vis);
        if (vis) {
            Rectangle cur = comp.getBounds();
            if (cur.x != x || cur.y != y || cur.width != cw || cur.height != ch) {
                comp.setBounds(x, y, cw, ch);
            }
        }
    }

    private int contentHeight() {
        return advancedExpanded ? CONTENT_H_EXPANDED : CONTENT_H_COLLAPSED;
    }

    private void clearAdvancedHitBounds() {
        targetRingR.setBounds(0, 0, 0, 0);
        targetRingRowR.setBounds(0, 0, 0, 0);
        liveShareScreenR.setBounds(0, 0, 0, 0);
        liveShareScreenRowR.setBounds(0, 0, 0, 0);
        adaptiveMemR.setBounds(0, 0, 0, 0);
        adaptiveMemRowR.setBounds(0, 0, 0, 0);
        manageMemR.setBounds(0, 0, 0, 0);
        cdpR.setBounds(0, 0, 0, 0);
        cdpRowR.setBounds(0, 0, 0, 0);
    }

    private void hideComp(JComponent comp) {
        if (comp != null && comp.isVisible()) comp.setVisible(false);
    }

    private void syncChildBounds() {
        int w = getWidth() > 0 ? getWidth() : PANEL_W;
        int h = getHeight() > 0 ? getHeight() : contentHeight();
        int cardX = 20, cardW = w - 40;
        int cQsY = 56 + C_VOICE_H + GAP - scrollY;
        int qsW = 168, qsH = 28;
        syncFloatingComp(summonHotkeyCombo, cardX + cardW - 14 - qsW, cQsY + 64, qsW, qsH, h);

        int c2y = cQsY + C_QS_H + GAP;
        int cbW = 176, cbH = 30;
        int cbX = cardX + cardW - 14 - cbW;
        syncFloatingComp(themeCombo, cbX, c2y + 24, cbW, cbH, h);

        int c3y = c2y + C_APPEAR_H + GAP;
        int cLocalY = c3y + C_BYOK_H + GAP;
        int lcbW = 186, lcbH = 28;
        int lcbX = cardX + cardW - 14 - lcbW;
        syncFloatingComp(aiModeCombo, lcbX, cLocalY + 52, lcbW, lcbH, h);
        syncFloatingComp(localProvCombo, lcbX, cLocalY + 86, lcbW, lcbH, h);
        syncFloatingComp(localModelCombo, lcbX, cLocalY + 120, lcbW, lcbH, h);
        syncFloatingComp(localUrlField, lcbX, cLocalY + 166, lcbW, 26, h);

        int cSysY = cLocalY + C_LOCAL_H + GAP;
        int advBarY = cSysY + C_SYS_H + GAP;

        if (!advancedExpanded) {
            hideComp(visionModelCombo);
            hideComp(fastModelCombo);
            hideComp(takeoverCombo);
            hideComp(privacyExcludedField);
            hideComp(liveVoiceModelCombo);
            hideComp(fastClickModelCombo);
            hideComp(guardPolicyCombo);
            hideComp(maxStepsCombo);
            clearAdvancedHitBounds();
            return;
        }

        int cVisY = advBarY + ADV_BAR_H + GAP;
        int vcbW = 196;
        syncFloatingComp(visionModelCombo, cardX + cardW - 14 - vcbW, cVisY + 28, vcbW, 28, h);
        int cLiveY = cVisY + C_VIS_H + GAP;
        int liveW = 186;
        int liveX = cardX + cardW - 14 - liveW;
        syncFloatingComp(fastModelCombo, liveX, cLiveY + 26, liveW, 26, h);
        syncFloatingComp(takeoverCombo, liveX, cLiveY + 58, liveW, 26, h);
        syncFloatingComp(privacyExcludedField, cardX + 16, cLiveY + 118, cardW - 32, 26, h);
        int cProtonLiveY = cLiveY + C_LIVE_H + GAP;
        int plW = 196;
        syncFloatingComp(liveVoiceModelCombo, cardX + cardW - 14 - plW, cProtonLiveY + 26, plW, 26, h);
        syncFloatingComp(fastClickModelCombo, cardX + cardW - 14 - plW, cProtonLiveY + 58, plW, 26, h);
        syncFloatingComp(guardPolicyCombo, cardX + cardW - 14 - plW, cProtonLiveY + 90, plW, 26, h);
        int cMemY = cProtonLiveY + C_PLIVE_H + GAP;
        int cMissionY = cMemY + C_MEM_H + GAP;
        syncFloatingComp(maxStepsCombo, cardX + cardW - 14 - 124, cMissionY + 15, 124, 26, h);
    }

    @Override
    public void doLayout() {
        syncChildBounds();
    }

    void scrollToLocalAi() {
        int rawLocalY = 56 + C_VOICE_H + GAP + C_QS_H + GAP + C_APPEAR_H + GAP + C_BYOK_H + GAP;
        int h = getHeight() > 0 ? getHeight() : 556;
        int maxScroll = Math.max(0, contentHeight() - h);
        scrollY = Math.max(0, Math.min(maxScroll, rawLocalY - 64));
        syncChildBounds();
        repaint();
    }

    void refreshQuickSummonState() {
        syncingSummon = true;
        try {
            summonAnim = GlobalHotkeyHook.enabled ? 1f : 0f;
            if (summonHotkeyCombo != null) {
                summonHotkeyCombo.setSelectedIndex(GlobalHotkeyHook.hotkeyIndex());
            }
        } finally {
            syncingSummon = false;
        }
        repaint();
    }

    void refreshTrayState() {
        trayAnim = ProtonTray.minimizeToTray ? 1f : 0f;
        startupAnim = ProtonTray.startWithWindows ? 1f : 0f;
        repaint();
    }

    void refreshVisionState() {
        syncingVision = true;
        try {
            targetRingAnim = TargetRingOverlay.enabled ? 1f : 0f;
            if (visionModelCombo != null) {
                visionModelCombo.setSelectedIndex(VisionModelRouter.selectedIndex());
            }
        } finally {
            syncingVision = false;
        }
        refreshLiveState();
        repaint();
    }

    void refreshLiveState() {
        syncingLive = true;
        try {
            liveShareScreenAnim = AppState.liveShareScreenOnStart ? 1f : 0f;
            if (fastModelCombo != null) fastModelCombo.setSelectedIndex(AppState.fastDecisionModelIndex());
            if (fastClickModelCombo != null) fastClickModelCombo.setSelectedIndex(AppState.fastDecisionModelIndex());
            if (guardPolicyCombo != null) guardPolicyCombo.setSelectedIndex(AppState.defaultGuardPolicyIndex());
            if (takeoverCombo != null) takeoverCombo.setSelectedIndex(AppState.takeoverIndex());
            if (privacyExcludedField != null) privacyExcludedField.setText(PrivacyShield.getExcludedKeywordsCsv());
            if (liveVoiceModelCombo != null) liveVoiceModelCombo.setSelectedIndex(AppState.liveVoiceModelIndex());
        } finally {
            syncingLive = false;
        }
    }

    void refreshMissionState() {
        syncingMission = true;
        try {
            if (maxStepsCombo != null) {
                maxStepsCombo.setSelectedIndex(MissionRunner.stepCapIndex());
            }
        } finally {
            syncingMission = false;
        }
        repaint();
    }

    void refreshLocalAiState() {
        syncingLocalAi = true;
        try {
            if (aiModeCombo != null) aiModeCombo.setSelectedIndex(LocalAiKit.modeIndex());
            if (localProvCombo != null) localProvCombo.setSelectedIndex(LocalAiKit.providerIndex());
            if (localModelCombo != null) {
                LocalAiKit.DetectResult dr = LocalAiKit.lastDetect;
                DefaultComboBoxModel<String> model = new DefaultComboBoxModel<>();
                if (dr != null && !dr.models.isEmpty()) {
                    for (String m : dr.models) model.addElement(m);
                    localModelCombo.setModel(model);
                    String eff = LocalAiKit.effectiveModel(dr);
                    if (!eff.isEmpty()) localModelCombo.setSelectedItem(eff);
                } else {
                    model.addElement(NO_MODELS_LABEL);
                    localModelCombo.setModel(model);
                    localModelCombo.setSelectedIndex(0);
                }
            }
            if (localUrlField != null && !localUrlField.isFocusOwner()
                    && !localUrlField.getText().equals(LocalAiKit.localBaseUrl)) {
                localUrlField.setText(LocalAiKit.localBaseUrl);
            }
        } finally {
            syncingLocalAi = false;
        }
        repaint();
    }

    void refreshThemeColors() {
        if (themeCombo != null) {
            syncingTheme = true;
            try {
                if (themeCombo.getSelectedItem() != Theme.currentPreset) {
                    themeCombo.setSelectedItem(Theme.currentPreset);
                }
            } finally {
                syncingTheme = false;
            }
            themeCombo.repaint();
        }
        repaint();
    }

    void setWake(boolean on) { wakeOn = on; wakeAnim = on ? 1f : 0f; repaint(); }
    void setNoise(int lvl) { noiseLevel = lvl; repaint(); }

    /** Wraps a status message into at most maxLines lines that fit maxWidth. */
    private static String[] wrap(Graphics2D g2, String text, int maxWidth, int maxLines) {
        List<String> lines = new ArrayList<>();
        String rest = text == null ? "" : text.trim();
        if (rest.isEmpty()) return new String[]{""};
        FontMetrics fm = g2.getFontMetrics();
        while (!rest.isEmpty() && lines.size() < maxLines) {
            if (fm.stringWidth(rest) <= maxWidth) { lines.add(rest); rest = ""; break; }
            int cut = rest.length();
            while (cut > 0 && fm.stringWidth(rest.substring(0, cut) + "\u2026") > maxWidth) cut--;
            int sp = rest.lastIndexOf(' ', Math.max(0, cut));
            if (sp > 0) cut = sp;
            if (cut <= 0) break;
            lines.add(rest.substring(0, cut).trim());
            rest = rest.substring(cut).trim();
        }
        if (!rest.isEmpty() && !lines.isEmpty()) {
            int last = lines.size() - 1;
            String s = lines.get(last);
            while (!s.isEmpty() && fm.stringWidth(s + "\u2026") > maxWidth)
                s = s.substring(0, s.length() - 1);
            lines.set(last, s.trim() + "\u2026");
        }
        return lines.toArray(new String[0]);
    }

    private static void drawSubCard(Graphics2D g2, int x, int y, int w, int h) {
        RoundRectangle2D card = new RoundRectangle2D.Float(x + 0.5f, y + 0.5f, w - 1f, h - 1f, 12f, 12f);
        g2.setColor(Theme.ELEVATED);
        g2.fill(card);
        g2.setColor(Theme.BORDER);
        g2.setStroke(new BasicStroke(1f));
        g2.draw(card);
    }

    private static void drawPillToggle(Graphics2D g2, int x, int y, float anim, boolean hover) {
        int tw = 44, th = 24;
        RoundRectangle2D track = new RoundRectangle2D.Float(x, y, tw, th, th, th);
        Color trackCol = Theme.mix(Theme.BORDER, Theme.CTA_START, anim);
        g2.setColor(trackCol);
        g2.fill(track);
        g2.setColor(hover ? Theme.ACCENT : new Color(255, 255, 255, anim > 0.5f ? 48 : 22));
        g2.setStroke(new BasicStroke(1f));
        g2.draw(track);
        float kd = th - 6f;
        float kx = x + 3f + (tw - kd - 6f) * anim;
        g2.setColor(Color.WHITE);
        g2.fill(new Ellipse2D.Double(kx, y + 3f, kd, kd));
    }

    private static int drawStatusChip(Graphics2D g2, int x, int y, String label, boolean active, Color accent) {
        g2.setFont(Fnt.get(Font.BOLD, 9.5f));
        FontMetrics fm = g2.getFontMetrics();
        int dot = active ? 8 : 0;
        int cw = fm.stringWidth(label) + 16 + dot;
        int ch = 18;
        RoundRectangle2D chip = new RoundRectangle2D.Float(x, y, cw, ch, ch, ch);
        if (active) {
            g2.setColor(Theme.alpha(accent, 0.14));
            g2.fill(chip);
            g2.setColor(Theme.alpha(accent, 0.42));
        } else {
            g2.setColor(Theme.SURFACE);
            g2.fill(chip);
            g2.setColor(Theme.BORDER);
        }
        g2.setStroke(new BasicStroke(1f));
        g2.draw(chip);
        int tx = x + 8;
        if (active) {
            g2.setColor(accent);
            g2.fill(new Ellipse2D.Double(x + 7, y + 6.5, 5, 5));
            tx += 8;
        }
        g2.setColor(active ? Theme.mix(accent, Theme.TEXT, 0.35f) : Theme.TEXT3);
        g2.drawString(label, tx, y + (ch + fm.getAscent() - fm.getDescent()) / 2);
        return cw;
    }

    protected void paintComponent(Graphics g) {
        Graphics2D g2 = UiKit.aa(g);

        int w = getWidth(), h = getHeight();
        int curContentH = contentHeight();
        int maxScroll = Math.max(0, curContentH - h);
        if (scrollY > maxScroll) scrollY = maxScroll;

        RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1, h - 1, 18, 18);
        g2.setColor(Theme.SURFACE);
        g2.fill(rr);
        g2.setColor(Theme.BORDER);
        g2.setStroke(new BasicStroke(1f));
        g2.draw(rr);

        // ---- Header ----
        BrandLogo.drawSharp(g2, 20, 17, 22);
        g2.setFont(Fnt.get(Font.BOLD, 14.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Settings", 50, 33);
        FontMetrics sfm = g2.getFontMetrics();
        int tagX = 50 + sfm.stringWidth("Settings") + 8;
        g2.setFont(Fnt.get(Font.BOLD, 10.5f));
        g2.setColor(Theme.TEXT3);
        g2.drawString(AppState.APP_NAME, tagX, 32);

        closeR.setBounds(w - 20 - 28, 14, 28, 28);
        if (hoverClose) {
            g2.setColor(Theme.ELEVATED);
            g2.fill(new Ellipse2D.Double(closeR.x, closeR.y, closeR.width, closeR.height));
        }
        UiKit.paintCloseX(g2, closeR.x + 14f, closeR.y + 14f, 4.2f,
                hoverClose ? Theme.TEXT : Theme.TEXT2, 1.5f);

        // ---- Scrollable Sub-Cards Area ----
        syncChildBounds();
        Shape prevClip = g2.getClip();
        g2.setClip(new RoundRectangle2D.Float(1, 56, w - 2, h - 57, 16, 16));
        int yOff = -scrollY;
        int cardX = 20, cardW = w - 40;

        // ---- Card 1: VOICE & AUDIO ----
        int c1y = 56 + yOff, c1h = 162;
        drawSubCard(g2, cardX, c1y, cardW, c1h);
        g2.setFont(Fnt.get(Font.BOLD, 9.5f));
        g2.setColor(Theme.TEXT3);
        g2.drawString("VOICE & AUDIO", cardX + 16, c1y + 18);

        wakeRowR.setBounds(cardX + 8, c1y + 23, cardW - 16, 46);
        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Wake PROTON", cardX + 16, c1y + 38);
        int wTitleEnd = cardX + 16 + g2.getFontMetrics().stringWidth("Wake PROTON") + 8;
        drawStatusChip(g2, wTitleEnd, c1y + 24,
                wakeOn ? "Listening" : "Off", wakeOn, Theme.ACCENT);

        g2.setFont(Fnt.get(Font.PLAIN, 10.5f));
        g2.setColor(Theme.TEXT2);
        g2.drawString("Say \u201CHey Proton\u201D \u2014 listens from tray", cardX + 16, c1y + 56);

        int tx = cardX + cardW - 16 - 44, ty = c1y + 30;
        toggleR.setBounds(tx, ty, 44, 24);
        drawPillToggle(g2, tx, ty, wakeAnim, hoverWake);

        g2.setColor(Theme.BORDER);
        g2.drawLine(cardX + 16, c1y + 72, cardX + cardW - 16, c1y + 72);

        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Noise cancellation", cardX + 16, c1y + 92);
        g2.setFont(Fnt.get(Font.PLAIN, 10.5f));
        g2.setColor(Theme.TEXT2);
        g2.drawString("Filters fans, hum & background noise", cardX + 16, c1y + 109);

        String[] names = {"Off", "Normal", "Strong"};
        int bx = cardX + 16, by = c1y + 121, bw = cardW - 32, bh = 29, sw = bw / 3;
        g2.setColor(Theme.SURFACE);
        g2.fill(new RoundRectangle2D.Float(bx, by, bw, bh, 8, 8));
        g2.setColor(Theme.BORDER);
        g2.draw(new RoundRectangle2D.Float(bx, by, bw, bh, 8, 8));
        for (int i = 0; i < 3; i++) {
            segR[i].setBounds(bx + i * sw, by, i == 2 ? bw - 2 * sw : sw, bh);
            Rectangle r = segR[i];
            if (i == noiseLevel) {
                RoundRectangle2D pill = new RoundRectangle2D.Float(r.x + 3, r.y + 3, r.width - 6, r.height - 6, 6, 6);
                g2.setPaint(new LinearGradientPaint(r.x, r.y, r.x + r.width, r.y + r.height,
                        new float[]{0f, 1f}, new Color[]{Theme.CTA_START, Theme.CTA_END}));
                g2.fill(pill);
            } else if (i == hoverSeg) {
                RoundRectangle2D pill = new RoundRectangle2D.Float(r.x + 3, r.y + 3, r.width - 6, r.height - 6, 6, 6);
                g2.setColor(Theme.ELEVATED);
                g2.fill(pill);
            }
            g2.setFont(Fnt.get(Font.BOLD, 11.5f));
            g2.setColor(i == noiseLevel ? Theme.CTA_TEXT : (i == hoverSeg ? Theme.TEXT : Theme.TEXT2));
            FontMetrics fm = g2.getFontMetrics();
            g2.drawString(names[i], r.x + (r.width - fm.stringWidth(names[i])) / 2,
                    r.y + (r.height + fm.getAscent() - fm.getDescent()) / 2);
        }

        // ---- Card 1b: GLOBAL QUICK-SUMMON ----
        int cQsY = c1y + c1h + 8, cQsH = 100;
        drawSubCard(g2, cardX, cQsY, cardW, cQsH);
        g2.setFont(Fnt.get(Font.BOLD, 9.5f));
        g2.setColor(Theme.TEXT3);
        g2.drawString("GLOBAL QUICK-SUMMON", cardX + 16, cQsY + 18);

        summonRowR.setBounds(cardX + 8, cQsY + 21, cardW - 16, 36);
        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Quick-Summon", cardX + 16, cQsY + 38);
        int qsTitleEnd = cardX + 16 + g2.getFontMetrics().stringWidth("Quick-Summon") + 8;
        String qsChipTxt = !GlobalHotkeyHook.enabled
                ? "Off"
                : ((GlobalHotkeyHook.fallbackActive ? "Fallback: " : "") + GlobalHotkeyHook.activeBindingLabel);
        drawStatusChip(g2, qsTitleEnd, cQsY + 24, qsChipTxt,
                GlobalHotkeyHook.enabled && !"Unavailable".equals(GlobalHotkeyHook.activeBindingLabel),
                GlobalHotkeyHook.fallbackActive ? new Color(0xF59E0B) : Theme.ACCENT);

        int stx = cardX + cardW - 16 - 44, sty = cQsY + 26;
        summonToggleR.setBounds(stx, sty, 44, 24);
        drawPillToggle(g2, stx, sty, summonAnim, hoverSummon);

        g2.setColor(Theme.BORDER);
        g2.drawLine(cardX + 16, cQsY + 56, cardX + cardW - 16, cQsY + 56);

        g2.setFont(Fnt.get(Font.BOLD, 11.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Shortcut", cardX + 16, cQsY + 80);

        // ---- Card 2: APPEARANCE ----
        int c2y = cQsY + cQsH + 8, c2h = 66;
        drawSubCard(g2, cardX, c2y, cardW, c2h);
        g2.setFont(Fnt.get(Font.BOLD, 9.5f));
        g2.setColor(Theme.TEXT3);
        g2.drawString("APPEARANCE", cardX + 16, c2y + 18);

        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Theme color", cardX + 16, c2y + 38);
        g2.setFont(Fnt.get(Font.PLAIN, 10.5f));
        g2.setColor(Theme.TEXT2);
        g2.drawString("Orb & accent palette", cardX + 16, c2y + 54);

        // ---- Card 3: AI PROVIDERS (BYOK) ----
        int c3y = c2y + c2h + 8, c3h = 72;
        drawSubCard(g2, cardX, c3y, cardW, c3h);
        g2.setFont(Fnt.get(Font.BOLD, 9.5f));
        g2.setColor(Theme.TEXT3);
        g2.drawString("AI PROVIDERS (BYOK)", cardX + 16, c3y + 18);

        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("API keys", cardX + 16, c3y + 38);

        int chipX = cardX + 16;
        int chipY = c3y + 46;
        boolean hasG = !AppState.googleKey.isEmpty();
        boolean hasO = !AppState.openrouterKey.isEmpty();
        if (hasG) {
            chipX += drawStatusChip(g2, chipX, chipY, "Google", true, Theme.OK) + 6;
        }
        if (hasO) {
            drawStatusChip(g2, chipX, chipY, "OpenRouter", true, Theme.OK);
        }
        if (!hasG && !hasO) {
            drawStatusChip(g2, chipX, chipY, "No keys set", false, Theme.TEXT3);
        }

        int pw = 76, ph = 26, px = cardX + cardW - 16 - pw, py = c3y + 30;
        keysR.setBounds(px - 6, c3y + 21, pw + 12, 44);
        RoundRectangle2D chBtn = new RoundRectangle2D.Float(px, py, pw, ph, ph, ph);
        g2.setColor(hoverChange ? Theme.BORDER : Theme.SURFACE);
        g2.fill(chBtn);
        g2.setColor(hoverChange ? Theme.BORDER_HOVER : Theme.BORDER);
        g2.setStroke(new BasicStroke(1f));
        g2.draw(chBtn);
        g2.setFont(Fnt.get(Font.BOLD, 11f));
        g2.setColor(Theme.BTN_SEC_TEXT);
        FontMetrics fm2 = g2.getFontMetrics();
        g2.drawString("Change", px + (pw - fm2.stringWidth("Change")) / 2,
                py + (ph + fm2.getAscent() - fm2.getDescent()) / 2);

        // ---- Card 3b: LOCAL AI (OFFLINE) ----
        int cLocalY = c3y + c3h + 8, cLocalH = 204;
        drawSubCard(g2, cardX, cLocalY, cardW, cLocalH);
        g2.setFont(Fnt.get(Font.BOLD, 9.5f));
        g2.setColor(Theme.TEXT3);
        g2.drawString("LOCAL AI (OFFLINE)", cardX + 16, cLocalY + 18);

        int rbw = 68, rbh = 22, rbx = cardX + cardW - 14 - rbw, rby = cLocalY + 7;
        localRefreshR.setBounds(rbx, rby, rbw, rbh);
        RoundRectangle2D refBtn = new RoundRectangle2D.Float(rbx, rby, rbw, rbh, rbh, rbh);
        g2.setColor(hoverRefreshLocal ? Theme.BORDER : Theme.SURFACE);
        g2.fill(refBtn);
        g2.setColor(hoverRefreshLocal ? Theme.BORDER_HOVER : Theme.BORDER);
        g2.setStroke(new BasicStroke(1f));
        g2.draw(refBtn);
        g2.setFont(Fnt.get(Font.BOLD, 10f));
        g2.setColor(Theme.BTN_SEC_TEXT);
        FontMetrics rfm = g2.getFontMetrics();
        String rLbl = LocalAiKit.scanning ? "Scanning" : "Refresh";
        g2.drawString(rLbl, rbx + (rbw - rfm.stringWidth(rLbl)) / 2,
                rby + (rbh + rfm.getAscent() - rfm.getDescent()) / 2);

        LocalAiKit.DetectResult ldr = LocalAiKit.lastDetect;
        boolean lConn = ldr != null && ldr.connected;
        int mCount = ldr == null ? 0 : ldr.models.size();
        Color dotColor = lConn ? Theme.OK : Theme.TEXT3;
        g2.setColor(dotColor);
        g2.fill(new Ellipse2D.Double(cardX + 16, cLocalY + 31.5, 6, 6));
        String lStatus = LocalAiKit.scanning ? "Scanning localhost\u2026"
                : (lConn
                        ? ("Connected \u00B7 " + mCount + (mCount == 1 ? " model" : " models"))
                        : ((ldr != null && !ldr.error.isEmpty()) ? ldr.error : "Not running"));
        g2.setFont(Fnt.get(Font.PLAIN, 10.5f));
        g2.setColor(lConn ? Theme.OK : Theme.TEXT3);
        g2.drawString(lStatus, cardX + 27, cLocalY + 38);

        g2.setFont(Fnt.get(Font.BOLD, 11.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Routing mode", cardX + 16, cLocalY + 70);
        g2.drawString("Engine", cardX + 16, cLocalY + 104);
        g2.drawString("Local model", cardX + 16, cLocalY + 138);

        g2.setFont(Fnt.get(Font.PLAIN, 9.8f));
        g2.setColor(Theme.TEXT3);
        String hint = mCount == 0
                ? "Try: ollama pull qwen2.5:1.5b or llama3.2:3b"
                : ("Active: " + LocalAiKit.providerDisplayName(ldr.activeProvider) + " \u00B7 " + ldr.activeEndpoint);
        g2.drawString(hint, cardX + 16, cLocalY + 158);

        g2.setFont(Fnt.get(Font.BOLD, 11.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Custom URL", cardX + 16, cLocalY + 183);

        // ---- Card 4 (Always Visible): SYSTEM & UPDATES ----
        int c4y = cLocalY + cLocalH + GAP, c4h = C_SYS_H;
        updateCardR.setBounds(cardX, c4y, cardW, 98);
        drawSubCard(g2, cardX, c4y, cardW, c4h);
        g2.setFont(Fnt.get(Font.BOLD, 10f));
        g2.setColor(Theme.TEXT3);
        g2.drawString("SYSTEM & UPDATES", cardX + 16, c4y + 19);

        String repo = UpdateKit.OWNER + "/" + UpdateKit.REPO;
        g2.setFont(Fnt.get(Font.PLAIN, 10.5f));
        g2.setColor(Theme.ACCENT);
        FontMetrics rf = g2.getFontMetrics();
        g2.drawString(repo, cardX + cardW - 16 - rf.stringWidth(repo), c4y + 19);

        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Updates", cardX + 16, c4y + 41);

        int ubw = 114, ubh = 26;
        int ubx = cardX + cardW - 16 - ubw, uby = c4y + 28;
        updateR.setBounds(ubx, uby, ubw, ubh);
        boolean busy = UpdateKit.isBusy();
        RoundRectangle2D updateBtn = new RoundRectangle2D.Float(ubx, uby, ubw, ubh, ubh, ubh);
        if (busy) {
            g2.setColor(Theme.SURFACE);
            g2.fill(updateBtn);
            g2.setColor(Theme.BORDER);
            g2.setStroke(new BasicStroke(1f));
            g2.draw(updateBtn);
        } else {
            Color c1 = hoverUpdate ? Theme.ACCENT_BLUE : Theme.CTA_START;
            Color c2 = hoverUpdate ? Theme.ACCENT_INDIGO : Theme.CTA_END;
            g2.setPaint(new LinearGradientPaint(ubx, uby, ubx + ubw, uby + ubh,
                    new float[]{0f, 1f}, new Color[]{c1, c2}));
            g2.fill(updateBtn);
            if (hoverUpdate) {
                g2.setColor(Theme.alpha(Theme.ACTIVE_TINT, 0.45));
                g2.setStroke(new BasicStroke(1f));
                g2.draw(updateBtn);
            }
        }
        String updateLabel = UpdateKit.state == UpdateKit.IDLE ? "Check Updates" : UpdateKit.buttonLabel();
        g2.setFont(Fnt.get(Font.BOLD, 11f));
        g2.setColor(busy ? Theme.TEXT2 : Theme.CTA_TEXT);
        FontMetrics uf = g2.getFontMetrics();
        g2.drawString(updateLabel, ubx + (ubw - uf.stringWidth(updateLabel)) / 2,
                uby + (ubh + uf.getAscent() - uf.getDescent()) / 2);

        boolean canRollback = BootGuard.hasBackup();
        int rlw = 76, rlh = 22, rlx = cardX + cardW - 16 - rlw, rly = c4y + 62;
        rollbackR.setBounds(rlx, rly, rlw, rlh);
        RoundRectangle2D rbPill = new RoundRectangle2D.Float(rlx + 0.5f, rly + 0.5f, rlw - 1f, rlh - 1f, rlh, rlh);
        g2.setColor(canRollback ? (hoverRollback ? Theme.BORDER : Theme.SURFACE) : Theme.BG);
        g2.fill(rbPill);
        g2.setColor(canRollback ? (hoverRollback ? new Color(0xF59E0B) : Theme.BORDER_HOVER) : Theme.BORDER);
        g2.setStroke(new BasicStroke(1f));
        g2.draw(rbPill);
        g2.setFont(Fnt.get(Font.BOLD, 10f));
        g2.setColor(canRollback ? (hoverRollback ? new Color(0xFCD34D) : Theme.BTN_SEC_TEXT) : Theme.TEXT3);
        FontMetrics rbfm = g2.getFontMetrics();
        String rbLbl = "Rollback";
        g2.drawString(rbLbl, rlx + (rlw - rbfm.stringWidth(rbLbl)) / 2,
                rly + (rlh + rbfm.getAscent() - rbfm.getDescent()) / 2);

        int docW = 68, docH = 22, docX = rlx - 8 - docW, docY = rly;
        doctorR.setBounds(docX, docY, docW, docH);
        RoundRectangle2D docPill = new RoundRectangle2D.Float(docX + 0.5f, docY + 0.5f, docW - 1f, docH - 1f, docH, docH);
        g2.setColor(doctorBusy ? Theme.BG : (overDoctor ? Theme.BORDER : Theme.SURFACE));
        g2.fill(docPill);
        g2.setColor(overDoctor && !doctorBusy ? Theme.ACCENT : Theme.BORDER_HOVER);
        g2.setStroke(new BasicStroke(1f));
        g2.draw(docPill);
        g2.setFont(Fnt.get(Font.BOLD, 10f));
        g2.setColor(doctorBusy ? Theme.TEXT3 : (overDoctor ? Theme.TEXT : Theme.BTN_SEC_TEXT));
        FontMetrics docFm = g2.getFontMetrics();
        String docLbl = doctorBusy ? "Checking" : "Doctor";
        g2.drawString(docLbl, docX + (docW - docFm.stringWidth(docLbl)) / 2,
                docY + (docH + docFm.getAscent() - docFm.getDescent()) / 2);

        g2.setFont(Fnt.get(Font.PLAIN, 10.5f));
        g2.setColor(Theme.TEXT2);
        g2.drawString("Version: " + AppState.APP_VERSION, cardX + 16, c4y + 58);

        String stText = !doctorSummary.isEmpty()
                ? doctorSummary
                : (UpdateKit.state == UpdateKit.IDLE
                    ? ("Ready \u00B7 " + UpdateKit.BRANCH)
                    : UpdateKit.message);
        Color stColor = !doctorSummary.isEmpty() && doctorSummaryColor != null
                ? doctorSummaryColor
                : (UpdateKit.state == UpdateKit.IDLE ? Theme.TEXT3 : UpdateKit.statusColor());
        g2.setFont(Fnt.get(Font.PLAIN, 10f));
        g2.setColor(stColor);
        String[] lines = wrap(g2, stText, docX - (cardX + 16) - 8, 2);
        int ly = c4y + 73;
        for (String line : lines) {
            g2.drawString(line, cardX + 16, ly);
            ly += 12;
        }

        g2.setColor(Theme.BORDER);
        g2.drawLine(cardX + 16, c4y + 98, cardX + cardW - 16, c4y + 98);

        autoRowR.setBounds(cardX + 8, c4y + 102, cardW - 16, 48);
        g2.setFont(Fnt.get(Font.BOLD, 12.5f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Auto update", cardX + 16, c4y + 122);
        g2.setFont(Fnt.get(Font.PLAIN, 10.5f));
        g2.setColor(Theme.TEXT2);
        g2.drawString("Checks GitHub every 10 minutes", cardX + 16, c4y + 139);

        int atx = cardX + cardW - 16 - 44, aty = c4y + 114;
        autoR.setBounds(atx, aty, 44, 24);
        drawPillToggle(g2, atx, aty, autoAnim, hoverAuto);

        g2.setColor(Theme.BORDER);
        g2.drawLine(cardX + 16, c4y + 150, cardX + cardW - 16, c4y + 150);

        trayRowR.setBounds(cardX + 8, c4y + 152, cardW - 16, 48);
        g2.setFont(Fnt.get(Font.BOLD, 12f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Run in System Tray on Close", cardX + 16, c4y + 172);
        g2.setFont(Fnt.get(Font.PLAIN, 10f));
        g2.setColor(Theme.TEXT2);
        g2.drawString("Keep Alt+Space active in the background when closed", cardX + 16, c4y + 189);
        int trTx = cardX + cardW - 16 - 44, trTy = c4y + 164;
        trayR.setBounds(trTx, trTy, 44, 24);
        drawPillToggle(g2, trTx, trTy, trayAnim, hoverTray);

        g2.setColor(Theme.BORDER);
        g2.drawLine(cardX + 16, c4y + 200, cardX + cardW - 16, c4y + 200);

        startupRowR.setBounds(cardX + 8, c4y + 202, cardW - 16, 46);
        g2.setFont(Fnt.get(Font.BOLD, 12f));
        g2.setColor(Theme.TEXT);
        g2.drawString("Start with Windows", cardX + 16, c4y + 221);
        g2.setFont(Fnt.get(Font.PLAIN, 10f));
        g2.setColor(Theme.TEXT2);
        g2.drawString("Launch silently in the tray on login", cardX + 16, c4y + 238);
        int stTx = cardX + cardW - 16 - 44, stTy = c4y + 213;
        startupR.setBounds(stTx, stTy, 44, 24);
        drawPillToggle(g2, stTx, stTy, startupAnim, hoverStartup);

        // ---- Collapsible Accordion Header: Advanced Settings ----
        int advBarY = c4y + c4h + GAP;
        advancedBarR.setBounds(cardX, advBarY, cardW, ADV_BAR_H);
        RoundRectangle2D advBar = new RoundRectangle2D.Float(cardX + 0.5f, advBarY + 0.5f, cardW - 1f, ADV_BAR_H - 1f, 12f, 12f);
        g2.setColor(overAdvanced ? Theme.mix(Theme.ELEVATED, Theme.SURFACE, 0.35f) : Theme.ELEVATED);
        g2.fill(advBar);
        g2.setColor(overAdvanced || advancedExpanded ? Theme.alpha(Theme.ACCENT, 0.65f) : Theme.BORDER);
        g2.setStroke(new BasicStroke(1f));
        g2.draw(advBar);

        g2.setFont(Fnt.get(Font.BOLD, 12f));
        g2.setColor(overAdvanced || advancedExpanded ? Theme.TEXT : Theme.TEXT2);
        g2.drawString("Advanced Settings", cardX + 16, advBarY + 20);
        g2.setFont(Fnt.get(Font.PLAIN, 9.8f));
        g2.setColor(Theme.TEXT3);
        g2.drawString("Privacy, CDP, memory & power controls", cardX + 16, advBarY + 35);

        String chevron = advancedExpanded ? "\u25BE" : "\u25B8";
        g2.setFont(Fnt.get(Font.BOLD, 14f));
        g2.setColor(overAdvanced || advancedExpanded ? Theme.ACCENT : Theme.TEXT3);
        FontMetrics chFm = g2.getFontMetrics();
        g2.drawString(chevron, cardX + cardW - 16 - chFm.stringWidth(chevron),
                advBarY + (ADV_BAR_H + chFm.getAscent() - chFm.getDescent()) / 2);

        int afterAdvancedY = advBarY + ADV_BAR_H;
        if (advancedExpanded) {
            // ---- Card 3c: VISION ENGINE ----
            int cVisY = afterAdvancedY + GAP, cVisH = C_VIS_H;
            drawSubCard(g2, cardX, cVisY, cardW, cVisH);
            g2.setFont(Fnt.get(Font.BOLD, 9.5f));
            g2.setColor(Theme.TEXT3);
            g2.drawString("VISION ENGINE", cardX + 16, cVisY + 18);

            g2.setFont(Fnt.get(Font.BOLD, 11.5f));
            g2.setColor(Theme.TEXT);
            g2.drawString("Vision Agent Model", cardX + 16, cVisY + 46);

            g2.setColor(Theme.BORDER);
            g2.drawLine(cardX + 16, cVisY + 62, cardX + cardW - 16, cVisY + 62);

            targetRingRowR.setBounds(cardX + 8, cVisY + 65, cardW - 16, 36);
            g2.setFont(Fnt.get(Font.BOLD, 12f));
            g2.setColor(Theme.TEXT);
            g2.drawString("Show Vision Target Ring", cardX + 16, cVisY + 87);
            int trX = cardX + cardW - 16 - 44, trY = cVisY + 71;
            targetRingR.setBounds(trX, trY, 44, 24);
            drawPillToggle(g2, trX, trY, targetRingAnim, hoverTargetRing);

            // ---- Card 3c2: AUTOPILOT & PRIVACY SHIELD ----
            int cLiveY = cVisY + cVisH + GAP, cLiveH = C_LIVE_H;
            drawSubCard(g2, cardX, cLiveY, cardW, cLiveH);
            g2.setFont(Fnt.get(Font.BOLD, 9.5f));
            g2.setColor(Theme.TEXT3);
            g2.drawString("AUTOPILOT & PRIVACY SHIELD", cardX + 16, cLiveY + 18);

            g2.setFont(Fnt.get(Font.BOLD, 11f));
            g2.setColor(Theme.TEXT);
            g2.drawString("Fast Decision Model", cardX + 16, cLiveY + 44);
            g2.drawString("Takeover Sensitivity", cardX + 16, cLiveY + 76);

            g2.setColor(Theme.BORDER);
            g2.drawLine(cardX + 16, cLiveY + 94, cardX + cardW - 16, cLiveY + 94);

            g2.setFont(Fnt.get(Font.BOLD, 10f));
            g2.setColor(Theme.TEXT3);
            g2.drawString("Privacy Shield Excluded Apps (comma-separated)", cardX + 16, cLiveY + 111);

            // ---- Card 3c3: PROTON LIVE ----
            int cProtonLiveY = cLiveY + cLiveH + GAP, cProtonLiveH = C_PLIVE_H;
            drawSubCard(g2, cardX, cProtonLiveY, cardW, cProtonLiveH);
            g2.setFont(Fnt.get(Font.BOLD, 9.5f));
            g2.setColor(Theme.TEXT3);
            g2.drawString("PROTON LIVE", cardX + 16, cProtonLiveY + 18);

            g2.setFont(Fnt.get(Font.BOLD, 11f));
            g2.setColor(Theme.TEXT);
            g2.drawString("Live Voice Model", cardX + 16, cProtonLiveY + 44);
            g2.drawString("Fast Clicking Model", cardX + 16, cProtonLiveY + 76);
            g2.drawString("Default Guard Policy", cardX + 16, cProtonLiveY + 108);

            g2.setColor(Theme.BORDER);
            g2.drawLine(cardX + 16, cProtonLiveY + 124, cardX + cardW - 16, cProtonLiveY + 124);

            liveShareScreenRowR.setBounds(cardX + 8, cProtonLiveY + 127, cardW - 16, 33);
            g2.setFont(Fnt.get(Font.BOLD, 11.5f));
            g2.setColor(Theme.TEXT);
            g2.drawString("Share Screen on Live Start", cardX + 16, cProtonLiveY + 148);
            int lssX = cardX + cardW - 16 - 44, lssY = cProtonLiveY + 132;
            liveShareScreenR.setBounds(lssX, lssY, 44, 24);
            drawPillToggle(g2, lssX, lssY, liveShareScreenAnim, hoverLiveShareScreen);

            // ---- Card 3d: MEMORY & BROWSER ----
            int cMemY = cProtonLiveY + cProtonLiveH + GAP, cMemH = C_MEM_H;
            drawSubCard(g2, cardX, cMemY, cardW, cMemH);
            g2.setFont(Fnt.get(Font.BOLD, 9.5f));
            g2.setColor(Theme.TEXT3);
            g2.drawString("MEMORY & BROWSER", cardX + 16, cMemY + 18);

            adaptiveMemRowR.setBounds(cardX + 8, cMemY + 22, cardW - 16, 40);
            g2.setFont(Fnt.get(Font.BOLD, 12f));
            g2.setColor(Theme.TEXT);
            g2.drawString("Adaptive Memory", cardX + 16, cMemY + 39);
            g2.setFont(Fnt.get(Font.PLAIN, 10f));
            g2.setColor(Theme.TEXT2);
            g2.drawString("Learns preferences & project workflows across restarts", cardX + 16, cMemY + 55);
            int amX = cardX + cardW - 16 - 44, amY = cMemY + 28;
            adaptiveMemR.setBounds(amX, amY, 44, 24);
            drawPillToggle(g2, amX, amY, adaptiveMemAnim, hoverAdaptiveMem);

            int mmw = 152, mmh = 24, mmx = cardX + 16, mmy = cMemY + 64;
            manageMemR.setBounds(mmx, mmy, mmw, mmh);
            RoundRectangle2D mmPill = new RoundRectangle2D.Float(mmx + 0.5f, mmy + 0.5f, mmw - 1f, mmh - 1f, mmh, mmh);
            g2.setColor(hoverManageMem ? Theme.BORDER : Theme.SURFACE);
            g2.fill(mmPill);
            g2.setColor(hoverManageMem ? Theme.ACCENT : Theme.BORDER);
            g2.setStroke(new BasicStroke(1f));
            g2.draw(mmPill);
            g2.setFont(Fnt.get(Font.BOLD, 10.5f));
            g2.setColor(hoverManageMem ? Theme.TEXT : Theme.BTN_SEC_TEXT);
            String mmLbl = "Manage Memory (" + MemoryVault.count() + ")";
            FontMetrics mmFm = g2.getFontMetrics();
            g2.drawString(mmLbl, mmx + (mmw - mmFm.stringWidth(mmLbl)) / 2,
                    mmy + (mmh + mmFm.getAscent() - mmFm.getDescent()) / 2);

            g2.setColor(Theme.BORDER);
            g2.drawLine(cardX + 16, cMemY + 96, cardX + cardW - 16, cMemY + 96);

            cdpRowR.setBounds(cardX + 8, cMemY + 99, cardW - 16, 46);
            g2.setFont(Fnt.get(Font.BOLD, 12f));
            g2.setColor(Theme.TEXT);
            g2.drawString("Browser DOM Autopilot (CDP)", cardX + 16, cMemY + 118);
            g2.setFont(Fnt.get(Font.PLAIN, 10f));
            g2.setColor(Theme.TEXT2);
            g2.drawString("Fast DOM control on Brave/Chrome (port 9222)", cardX + 16, cMemY + 135);
            int cdX = cardX + cardW - 16 - 44, cdY = cMemY + 110;
            cdpR.setBounds(cdX, cdY, 44, 24);
            drawPillToggle(g2, cdX, cdY, cdpAnim, hoverCdp);

            // ---- Card 3e: MISSION CONTROLS ----
            int cMissionY = cMemY + cMemH + GAP, cMissionH = C_MISSION_H;
            drawSubCard(g2, cardX, cMissionY, cardW, cMissionH);
            g2.setFont(Fnt.get(Font.BOLD, 12f));
            g2.setColor(Theme.TEXT);
            g2.drawString("Max mission steps", cardX + 16, cMissionY + 32);

            afterAdvancedY = cMissionY + cMissionH;
        } else {
            clearAdvancedHitBounds();
        }

        // Footer row + Quit PROTON micro-button
        int fRowY = afterAdvancedY + 12;
        int qw = 88, qh = 24, qx = cardX + cardW - qw, qy = fRowY;
        quitR.setBounds(qx, qy, qw, qh);
        RoundRectangle2D quitPill = new RoundRectangle2D.Float(qx + 0.5f, qy + 0.5f, qw - 1f, qh - 1f, qh, qh);
        g2.setColor(hoverQuit ? new Color(0x3F, 0x16, 0x1E) : Theme.ELEVATED);
        g2.fill(quitPill);
        g2.setColor(hoverQuit ? new Color(0xEF, 0x44, 0x44, 180) : Theme.BORDER);
        g2.setStroke(new BasicStroke(1f));
        g2.draw(quitPill);
        g2.setFont(Fnt.get(Font.BOLD, 10.5f));
        g2.setColor(hoverQuit ? new Color(0xFCA5A5) : Theme.TEXT2);
        FontMetrics qfm = g2.getFontMetrics();
        String qLbl = "Quit PROTON";
        g2.drawString(qLbl, qx + (qw - qfm.stringWidth(qLbl)) / 2,
                qy + (qh + qfm.getAscent() - qfm.getDescent()) / 2);

        String footer = AppState.APP_NAME + " " + AppState.APP_VERSION + " \u00B7 " + AppState.APP_COPYRIGHT_SHORT;
        g2.setFont(Fnt.get(Font.PLAIN, 11f));
        g2.setColor(Theme.TEXT3);
        FontMetrics bfm = g2.getFontMetrics();
        g2.drawString(footer, cardX + 4, qy + (qh + bfm.getAscent() - bfm.getDescent()) / 2);

        g2.setClip(prevClip);

        if (maxScroll > 0) {
            int trackH = Math.max(40, h - 72);
            int thumbH = Math.max(28, (int) ((double) h / curContentH * trackH));
            int thumbY = 60 + (int) ((double) scrollY / maxScroll * (trackH - thumbH));
            g2.setColor(Theme.alpha(Theme.TEXT3, 0.35));
            g2.fill(new RoundRectangle2D.Float(w - 7, thumbY, 3, thumbH, 3, 3));
        }

        g2.dispose();
    }

    private void runDoctorAsync() {
        doctorBusy = true;
        doctorSummary = "Doctor: running 6 health checks\u2026";
        doctorSummaryColor = Theme.TEXT2;
        repaint();
        Thread t = new Thread(() -> {
            ProtonDoctor.DoctorReport report = ProtonDoctor.diagnoseAndRepair(true, true);
            SwingUtilities.invokeLater(() -> {
                doctorBusy = false;
                lastDoctorReport = report;
                doctorSummary = ProtonDoctor.summarize(report);
                boolean hasFail = false, hasWarnOrFixed = false;
                for (ProtonDoctor.CheckItem item : report.items()) {
                    if (item.status() == ProtonDoctor.CheckStatus.FAIL) hasFail = true;
                    else if (item.status() != ProtonDoctor.CheckStatus.OK) hasWarnOrFixed = true;
                }
                doctorSummaryColor = hasFail ? new Color(0xFCA5A5)
                        : (hasWarnOrFixed ? new Color(0xFCD34D) : new Color(0x3DDC97));
                repaint();
                Window owner = SwingUtilities.getWindowAncestor(SettingsPanel.this);
                new DoctorReportDialog(owner, report, next -> {
                    lastDoctorReport = next;
                    doctorSummary = ProtonDoctor.summarize(next);
                    repaint();
                }).setVisible(true);
            });
        }, "proton-doctor-ui");
        t.setDaemon(true);
        t.start();
    }
}

@SuppressWarnings("serial")
final class MemoryManagerDialog extends JDialog {
    private final Runnable onChanged;
    private final JPanel listBox;
    private final JLabel countLbl;
    private final JLabel noticeLbl;
    private final JComboBox<String> catCombo;
    private final JTextField inputField;

    MemoryManagerDialog(Window owner, Runnable onChanged) {
        super(owner, "Adaptive Long-Term Memory", ModalityType.APPLICATION_MODAL);
        this.onChanged = onChanged;
        setUndecorated(true);
        setSize(500, 460);
        setLocationRelativeTo(owner);
        try { setBackground(new Color(0, 0, 0, 0)); } catch (Throwable ignored) {}

        JPanel root = new JPanel(new BorderLayout(0, 10)) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = UiKit.aa(g);
                int w = getWidth(), h = getHeight();
                RoundRectangle2D rr = new RoundRectangle2D.Float(0.5f, 0.5f, w - 1f, h - 1f, 16f, 16f);
                g2.setColor(new Color(14, 17, 29, 248));
                g2.fill(rr);
                g2.setColor(Theme.BORDER_HOVER);
                g2.setStroke(new BasicStroke(1f));
                g2.draw(rr);
                g2.dispose();
            }
        };
        root.setOpaque(false);
        root.setBorder(new EmptyBorder(16, 18, 16, 18));

        JPanel hdr = new JPanel(new BorderLayout());
        hdr.setOpaque(false);
        JPanel titleRow = new JPanel(new FlowLayout(FlowLayout.LEFT, 8, 0));
        titleRow.setOpaque(false);
        JLabel ttl = new JLabel("Adaptive Long-Term Memory");
        ttl.setFont(Fnt.get(Font.BOLD, 14f));
        ttl.setForeground(Theme.TEXT);
        countLbl = new JLabel();
        countLbl.setFont(Fnt.get(Font.BOLD, 10.5f));
        countLbl.setForeground(Theme.ACCENT);
        titleRow.add(ttl);
        titleRow.add(countLbl);
        hdr.add(titleRow, BorderLayout.WEST);

        JButton closeBtn = makePillBtn("\u2715", Theme.ELEVATED, Theme.TEXT2, this::dispose);
        hdr.add(closeBtn, BorderLayout.EAST);
        root.add(hdr, BorderLayout.NORTH);

        JPanel centerWrap = new JPanel(new BorderLayout(0, 8));
        centerWrap.setOpaque(false);

        JPanel addRow = new JPanel(new BorderLayout(6, 0));
        addRow.setOpaque(false);
        catCombo = new JComboBox<>(new String[]{"PREFERENCE", "FACT", "WORKFLOW"});
        catCombo.setFont(Fnt.get(Font.BOLD, 10.5f));
        catCombo.setBackground(Theme.ELEVATED);
        catCombo.setForeground(Theme.TEXT);
        catCombo.setPreferredSize(new Dimension(112, 30));

        inputField = new JTextField();
        inputField.setBackground(Theme.ELEVATED);
        inputField.setForeground(Theme.TEXT);
        inputField.setCaretColor(Theme.ACCENT);
        inputField.setFont(Fnt.get(Font.PLAIN, 12f));
        inputField.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(Theme.BORDER, 1),
                new EmptyBorder(4, 8, 4, 8)));

        JButton addBtn = makePillBtn("+ Add", Theme.CTA_START, Theme.CTA_TEXT, this::addEntryFromBar);
        inputField.addActionListener(e -> addEntryFromBar());
        addRow.add(catCombo, BorderLayout.WEST);
        addRow.add(inputField, BorderLayout.CENTER);
        addRow.add(addBtn, BorderLayout.EAST);

        JPanel topControls = new JPanel(new BorderLayout(0, 4));
        topControls.setOpaque(false);
        topControls.add(addRow, BorderLayout.NORTH);
        noticeLbl = new JLabel(" ");
        noticeLbl.setFont(Fnt.get(Font.PLAIN, 10.5f));
        noticeLbl.setForeground(new Color(0xFBBF24));
        topControls.add(noticeLbl, BorderLayout.SOUTH);
        centerWrap.add(topControls, BorderLayout.NORTH);

        listBox = new JPanel();
        listBox.setOpaque(false);
        listBox.setLayout(new BoxLayout(listBox, BoxLayout.Y_AXIS));
        JScrollPane sc = new JScrollPane(listBox,
                ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
        sc.setOpaque(false);
        sc.getViewport().setOpaque(false);
        sc.setBorder(BorderFactory.createLineBorder(Theme.BORDER, 1));
        sc.getVerticalScrollBar().setUI(new ProtonIDE.DarkScrollBarUI(Theme.SURFACE));
        sc.getVerticalScrollBar().setUnitIncrement(14);
        centerWrap.add(sc, BorderLayout.CENTER);
        root.add(centerWrap, BorderLayout.CENTER);

        JPanel foot = new JPanel(new BorderLayout());
        foot.setOpaque(false);
        JButton clearBtn = makePillBtn("Clear All", new Color(0x3F, 0x16, 0x1E), new Color(0xFCA5A5), () -> {
            if (MemoryVault.count() == 0) return;
            MemoryVault.clearAll();
            rebuildRows();
        });
        JButton doneBtn = makePillBtn("Done", Theme.ELEVATED, Theme.TEXT, this::dispose);
        foot.add(clearBtn, BorderLayout.WEST);
        foot.add(doneBtn, BorderLayout.EAST);
        root.add(foot, BorderLayout.SOUTH);

        setContentPane(root);
        rebuildRows();
    }

    private void addEntryFromBar() {
        String txt = inputField.getText() == null ? "" : inputField.getText().trim();
        if (txt.isEmpty()) return;
        if (MemoryVault.containsSecret(txt)) {
            noticeLbl.setText("Blocked: passwords, API keys, OTPs, and secrets cannot be saved.");
            return;
        }
        String cat = String.valueOf(catCombo.getSelectedItem());
        MemoryVault.add(cat, txt, false);
        inputField.setText("");
        noticeLbl.setText("Saved to memory.");
        rebuildRows();
    }

    private void rebuildRows() {
        listBox.removeAll();
        List<MemoryVault.MemoryEntry> items = MemoryVault.listAll();
        countLbl.setText("(" + items.size() + " saved)");
        if (items.isEmpty()) {
            JLabel empty = new JLabel("No saved memories yet. Add one above or say \"remember that...\".");
            empty.setFont(Fnt.get(Font.PLAIN, 11.5f));
            empty.setForeground(Theme.TEXT3);
            empty.setBorder(new EmptyBorder(24, 16, 24, 16));
            listBox.add(empty);
        } else {
            for (final MemoryVault.MemoryEntry e : items) {
                JPanel row = new JPanel(new BorderLayout(8, 0));
                row.setOpaque(true);
                row.setBackground(Theme.SURFACE);
                row.setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                        new EmptyBorder(8, 10, 8, 10)));
                row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 56));

                String badge = MemoryVault.shortBadge(e.category);
                Color bCol = "PREF".equals(badge) ? Theme.ACCENT
                        : ("WORKFLOW".equals(badge) ? Theme.OK : Theme.ACCENT_INDIGO);
                JLabel catLbl = new JLabel(badge);
                catLbl.setFont(Fnt.get(Font.BOLD, 9.5f));
                catLbl.setForeground(bCol);
                catLbl.setPreferredSize(new Dimension(62, 20));

                JLabel txtLbl = new JLabel("<html>" + DocBuilderKit.xmlEscape(e.content) + "</html>");
                txtLbl.setFont(Fnt.get(Font.PLAIN, 11.5f));
                txtLbl.setForeground(Theme.TEXT);

                JPanel actions = new JPanel(new FlowLayout(FlowLayout.RIGHT, 4, 0));
                actions.setOpaque(false);
                JButton pinBtn = makePillBtn(e.pinned ? "Pinned" : "Pin",
                        e.pinned ? Theme.alpha(Theme.ACCENT, 0.22) : Theme.ELEVATED,
                        e.pinned ? Theme.ACCENT : Theme.TEXT3, () -> {
                            MemoryVault.togglePin(e.id);
                            rebuildRows();
                        });
                JButton delBtn = makePillBtn("\u00D7", Theme.ELEVATED, new Color(0xFCA5A5), () -> {
                    MemoryVault.deleteById(e.id);
                    rebuildRows();
                });
                actions.add(pinBtn);
                actions.add(delBtn);

                row.add(catLbl, BorderLayout.WEST);
                row.add(txtLbl, BorderLayout.CENTER);
                row.add(actions, BorderLayout.EAST);
                listBox.add(row);
            }
        }
        listBox.revalidate();
        listBox.repaint();
        if (onChanged != null) onChanged.run();
    }

    private static JButton makePillBtn(String text, Color bg, Color fg, Runnable onClick) {
        JButton b = new JButton(text);
        b.setFocusPainted(false);
        b.setBorderPainted(false);
        b.setBackground(bg);
        b.setForeground(fg);
        b.setFont(Fnt.get(Font.BOLD, 10.5f));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setBorder(new EmptyBorder(5, 10, 5, 10));
        b.addActionListener(e -> onClick.run());
        return b;
    }
}

final class DoctorReportDialog extends JDialog {
    private final JPanel listBox = new JPanel();
    private final JLabel summaryLbl = new JLabel();
    private final JButton restartBtn = new JButton("Restart Now");
    private final java.util.function.Consumer<ProtonDoctor.DoctorReport> onUpdate;

    DoctorReportDialog(Window owner, ProtonDoctor.DoctorReport initial,
                       java.util.function.Consumer<ProtonDoctor.DoctorReport> onUpdate) {
        super(owner, "PROTON Doctor", Dialog.ModalityType.APPLICATION_MODAL);
        this.onUpdate = onUpdate;
        setSize(540, 390);
        setLocationRelativeTo(owner);

        JPanel root = new JPanel(new BorderLayout(0, 10));
        root.setBackground(Theme.BG);
        root.setBorder(new EmptyBorder(16, 16, 14, 16));

        JPanel top = new JPanel(new BorderLayout(8, 2));
        top.setOpaque(false);
        JLabel title = new JLabel("PROTON Doctor");
        title.setFont(Fnt.get(Font.BOLD, 15f));
        title.setForeground(Theme.TEXT);
        summaryLbl.setFont(Fnt.get(Font.PLAIN, 11.5f));
        summaryLbl.setForeground(Theme.TEXT2);
        top.add(title, BorderLayout.NORTH);
        top.add(summaryLbl, BorderLayout.SOUTH);
        root.add(top, BorderLayout.NORTH);

        listBox.setLayout(new BoxLayout(listBox, BoxLayout.Y_AXIS));
        listBox.setBackground(Theme.SURFACE);
        JScrollPane sp = new JScrollPane(listBox);
        sp.setBorder(BorderFactory.createLineBorder(Theme.BORDER, 1));
        sp.getViewport().setBackground(Theme.SURFACE);
        sp.setVerticalScrollBarPolicy(ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED);
        root.add(sp, BorderLayout.CENTER);

        JPanel foot = new JPanel(new FlowLayout(FlowLayout.RIGHT, 8, 0));
        foot.setOpaque(false);

        JButton recompileBtn = styleBtn("Recompile & Repair", Theme.ELEVATED, Theme.TEXT);
        recompileBtn.addActionListener(e -> {
            recompileBtn.setEnabled(false);
            summaryLbl.setText("Recompiling local src/ into out/ and classes/...");
            Thread t = new Thread(() -> {
                ProtonDoctor.DoctorReport rep = ProtonDoctor.forceRecompileLocalSource();
                SwingUtilities.invokeLater(() -> {
                    recompileBtn.setEnabled(true);
                    renderReport(rep);
                    if (this.onUpdate != null) this.onUpdate.accept(rep);
                });
            }, "proton-doctor-recompile");
            t.setDaemon(true);
            t.start();
        });

        restartBtn.setFocusPainted(false);
        restartBtn.setBorderPainted(false);
        restartBtn.setBackground(Theme.ACCENT);
        restartBtn.setForeground(Theme.CTA_TEXT);
        restartBtn.setFont(Fnt.get(Font.BOLD, 11f));
        restartBtn.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        restartBtn.setBorder(new EmptyBorder(6, 12, 6, 12));
        restartBtn.addActionListener(e -> {
            dispose();
            Runnable r = BootGuard.onRestartApp;
            if (r != null) r.run();
        });

        JButton closeBtn = styleBtn("Close", Theme.ELEVATED, Theme.TEXT2);
        closeBtn.addActionListener(e -> dispose());

        foot.add(recompileBtn);
        foot.add(restartBtn);
        foot.add(closeBtn);
        root.add(foot, BorderLayout.SOUTH);

        setContentPane(root);
        renderReport(initial);
    }

    private void renderReport(ProtonDoctor.DoctorReport report) {
        summaryLbl.setText(ProtonDoctor.summarize(report));
        restartBtn.setVisible(report != null && report.restartRecommended());
        listBox.removeAll();
        if (report != null) {
            for (ProtonDoctor.CheckItem item : report.items()) {
                JPanel row = new JPanel(new BorderLayout(10, 2));
                row.setOpaque(false);
                row.setBorder(BorderFactory.createCompoundBorder(
                        BorderFactory.createMatteBorder(0, 0, 1, 0, Theme.BORDER),
                        new EmptyBorder(8, 10, 8, 10)));
                row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 54));

                Color badgeFg = switch (item.status()) {
                    case OK -> new Color(0x3DDC97);
                    case FIXED -> new Color(0x38BDF8);
                    case WARN -> new Color(0xFCD34D);
                    case FAIL -> new Color(0xFCA5A5);
                };
                JLabel badge = new JLabel("[" + item.status().name() + "]");
                badge.setFont(Fnt.get(Font.BOLD, 10.5f));
                badge.setForeground(badgeFg);
                badge.setPreferredSize(new Dimension(56, 20));

                JPanel textCol = new JPanel(new BorderLayout(0, 2));
                textCol.setOpaque(false);
                JLabel nameLbl = new JLabel(item.name());
                nameLbl.setFont(Fnt.get(Font.BOLD, 11.5f));
                nameLbl.setForeground(Theme.TEXT);
                JLabel detailLbl = new JLabel(item.detail());
                detailLbl.setFont(Fnt.get(Font.PLAIN, 10.5f));
                detailLbl.setForeground(Theme.TEXT2);
                textCol.add(nameLbl, BorderLayout.NORTH);
                textCol.add(detailLbl, BorderLayout.SOUTH);

                row.add(badge, BorderLayout.WEST);
                row.add(textCol, BorderLayout.CENTER);
                listBox.add(row);
            }
        }
        listBox.revalidate();
        listBox.repaint();
    }

    private static JButton styleBtn(String text, Color bg, Color fg) {
        JButton b = new JButton(text);
        b.setFocusPainted(false);
        b.setBorderPainted(false);
        b.setBackground(bg);
        b.setForeground(fg);
        b.setFont(Fnt.get(Font.BOLD, 11f));
        b.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        b.setBorder(new EmptyBorder(6, 12, 6, 12));
        return b;
    }
}
