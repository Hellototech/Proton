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
public final class ProtonTray {
    static final String RUN_REG_KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run";
    static final String RUN_REG_VAL = "PROTON_AI";

    static volatile boolean minimizeToTray = Prefs.getBool("tray.minimizeOnClose", true);
    static volatile boolean startWithWindows = Prefs.getBool("tray.startWithWindows", false);

    private static volatile TrayIcon trayIcon;
    private static volatile MenuItem summonItem;
    private static volatile MenuItem liveItem;
    private static volatile boolean hookAdded = false;

    static Image createTrayIconImage(Theme.AccentPreset preset) {
        Theme.AccentPreset p = preset != null ? preset : Theme.currentPreset;
        Color accent = p != null ? p.accent : Theme.ACCENT;
        Color indigo = p != null ? p.accentIndigo : Theme.ACCENT_INDIGO;
        Color bright = p != null ? p.cyanBright : Theme.CYAN_BRIGHT;

        final int sz = 32;
        BufferedImage img = new BufferedImage(sz, sz, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = img.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);

        // Obsidian medallion backdrop
        g2.setColor(new Color(0x0A, 0x0E, 0x1A, 255));
        g2.fill(new Ellipse2D.Double(1.5, 1.5, sz - 3.0, sz - 3.0));

        // Inner radial accent bloom
        g2.setPaint(new RadialGradientPaint(
                new Point2D.Float(16f, 16f), 14f,
                new float[]{0f, 0.72f, 1f},
                new Color[]{
                        new Color(bright.getRed(), bright.getGreen(), bright.getBlue(), 105),
                        new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 45),
                        new Color(accent.getRed(), accent.getGreen(), accent.getBlue(), 0)
                }));
        g2.fill(new Ellipse2D.Double(2.5, 2.5, sz - 5.0, sz - 5.0));

        // Glowing accent ring
        g2.setPaint(new GradientPaint(3f, 3f, bright, 29f, 29f, indigo));
        g2.setStroke(new BasicStroke(2.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new Ellipse2D.Double(2.2, 2.2, sz - 4.4, sz - 4.4));

        // Orbital arc
        Graphics2D go = (Graphics2D) g2.create();
        go.rotate(-0.42, 16.0, 16.0);
        go.setColor(new Color(bright.getRed(), bright.getGreen(), bright.getBlue(), 165));
        go.setStroke(new BasicStroke(1.35f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        go.draw(new Arc2D.Double(6.0, 11.2, 20.0, 9.6, 200.0, 295.0, Arc2D.OPEN));
        go.dispose();

        // Crisp stylized geometric "P" glyph
        g2.setColor(Color.WHITE);
        g2.setStroke(new BasicStroke(2.5f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        Path2D.Double pShape = new Path2D.Double();
        pShape.moveTo(11.8, 22.8);
        pShape.lineTo(11.8, 9.4);
        pShape.lineTo(17.2, 9.4);
        pShape.curveTo(21.4, 9.4, 21.4, 16.2, 17.2, 16.2);
        pShape.lineTo(11.8, 16.2);
        g2.draw(pShape);

        // Proton electron dot on orbit
        g2.setColor(bright);
        g2.fill(new Ellipse2D.Double(21.2, 8.6, 3.4, 3.4));
        g2.dispose();
        return img;
    }

    static String tooltipText() {
        return AppState.APP_NAME + " " + AppState.APP_VERSION + " \u2014 Press " + GlobalHotkeyHook.activeBindingLabel;
    }

    static String quickSummonMenuLabel() {
        return "Quick Summon (" + GlobalHotkeyHook.activeBindingLabel + ")";
    }

    static String liveMenuLabel(boolean running) {
        return (running ? "Stop PROTON Live" : "Start PROTON Live") + " (Alt+Shift+Space)";
    }

    public static void setLiveRunning(boolean running) {
        MenuItem li = liveItem;
        if (li != null) {
            try { li.setLabel(liveMenuLabel(running)); } catch (Throwable ignored) {}
        }
    }

    static synchronized boolean install(Runnable onOpen, Runnable onQuickSummon, Runnable onQuit) {
        return install(onOpen, onQuickSummon, null, onQuit);
    }

    static synchronized boolean install(Runnable onOpen, Runnable onQuickSummon, Runnable onToggleLive, Runnable onQuit) {
        if (trayIcon != null) {
            refreshTheme();
            return true;
        }
        if (GraphicsEnvironment.isHeadless() || !SystemTray.isSupported()) return false;
        try {
            if (!hookAdded) {
                hookAdded = true;
                try { Runtime.getRuntime().addShutdownHook(new Thread(ProtonTray::remove, "proton-tray-cleanup")); }
                catch (Throwable ignored) {}
            }
            PopupMenu menu = new PopupMenu();
            MenuItem openItem = new MenuItem("Open PROTON");
            openItem.addActionListener(e -> {
                if (onOpen != null) SwingUtilities.invokeLater(onOpen);
            });
            MenuItem lvItem = new MenuItem(liveMenuLabel(proton.live.ProtonLiveController.isActive()));
            lvItem.addActionListener(e -> {
                if (onToggleLive != null) SwingUtilities.invokeLater(onToggleLive);
            });
            liveItem = lvItem;
            MenuItem qsItem = new MenuItem(quickSummonMenuLabel());
            qsItem.addActionListener(e -> {
                if (onQuickSummon != null) SwingUtilities.invokeLater(onQuickSummon);
            });
            summonItem = qsItem;
            MenuItem quitItem = new MenuItem("Quit PROTON");
            quitItem.addActionListener(e -> {
                if (onQuit != null) SwingUtilities.invokeLater(onQuit);
            });
            menu.add(openItem);
            menu.add(lvItem);
            menu.add(qsItem);
            menu.addSeparator();
            menu.add(quitItem);

            TrayIcon ti = new TrayIcon(createTrayIconImage(Theme.currentPreset), tooltipText(), menu);
            ti.setImageAutoSize(true);
            ti.addActionListener(e -> {
                if (onOpen != null) SwingUtilities.invokeLater(onOpen);
            });
            ti.addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent e) {
                    if (e.getButton() == MouseEvent.BUTTON1 && onOpen != null) {
                        SwingUtilities.invokeLater(onOpen);
                    }
                }
            });
            SystemTray.getSystemTray().add(ti);
            trayIcon = ti;
            return true;
        } catch (Throwable ignored) {
            trayIcon = null;
            summonItem = null;
            liveItem = null;
            return false;
        }
    }

    static synchronized void remove() {
        TrayIcon ti = trayIcon;
        trayIcon = null;
        summonItem = null;
        liveItem = null;
        if (ti != null) {
            try { SystemTray.getSystemTray().remove(ti); } catch (Throwable ignored) {}
        }
    }

    static boolean isInstalled() {
        return trayIcon != null;
    }

    static void refreshTheme() {
        TrayIcon ti = trayIcon;
        if (ti == null) return;
        try {
            ti.setImage(createTrayIconImage(Theme.currentPreset));
            refreshTooltip();
        } catch (Throwable ignored) {}
    }

    static void refreshTooltip() {
        TrayIcon ti = trayIcon;
        if (ti != null) {
            try { ti.setToolTip(tooltipText()); } catch (Throwable ignored) {}
        }
        MenuItem qs = summonItem;
        if (qs != null) {
            try { qs.setLabel(quickSummonMenuLabel()); } catch (Throwable ignored) {}
        }
    }

    static void setMinimizeToTray(boolean on) {
        minimizeToTray = on;
        Prefs.setBool("tray.minimizeOnClose", on);
    }

    static void setStartWithWindows(boolean on) {
        startWithWindows = on;
        Prefs.setBool("tray.startWithWindows", on);
        if (!Brain.isWin() || "true".equalsIgnoreCase(System.getProperty("proton.disableStartupReg"))) return;
        Thread t = new Thread(() -> applyStartupRegistry(on), "proton-startup-reg");
        t.setDaemon(true);
        t.start();
    }

    static String buildStartupCommand() {
        if ("true".equalsIgnoreCase(System.getProperty("proton.packaged"))) {
            String jpkgExe = System.getProperty("jpackage.app-path", "");
            if (!jpkgExe.isEmpty() && new File(jpkgExe).isFile()) {
                return "\"" + jpkgExe + "\" --tray";
            }
            String appDir = System.getProperty("proton.appdir", "");
            String exeName = System.getProperty("proton.exe", "");
            if (!appDir.isEmpty() && !exeName.isEmpty()) {
                File exe = new File(new File(appDir).getParentFile(), exeName);
                if (exe.isFile()) return "\"" + exe.getAbsolutePath() + "\" --tray";
            }
        }
        String javaHome = System.getProperty("java.home", "");
        File javaw = new File(javaHome, "bin" + File.separator + "javaw.exe");
        String javaBin = javaw.isFile() ? javaw.getAbsolutePath()
                : (javaHome + File.separator + "bin" + File.separator + "java.exe");
        File codeRoot = null;
        try {
            codeRoot = new File(ProtonTray.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (Throwable ignored) {}
        if (codeRoot != null && codeRoot.isFile() && codeRoot.getName().toLowerCase(Locale.ROOT).endsWith(".jar")) {
            return "\"" + javaBin + "\" -jar \"" + codeRoot.getAbsolutePath() + "\" --tray";
        }
        if (codeRoot != null && codeRoot.isDirectory() && new File(codeRoot, "proton" + File.separator + "Main.class").isFile()) {
            return "\"" + javaBin + "\" -cp \"" + codeRoot.getAbsolutePath() + "\" proton.Main --tray";
        }
        File src = new File(System.getProperty("user.dir", "."), "main.java");
        if (src.isFile()) {
            return "\"" + javaBin + "\" \"" + src.getAbsolutePath() + "\" --tray";
        }
        return "\"" + javaBin + "\" proton.Main --tray";
    }

    private static void applyStartupRegistry(boolean enable) {
        try {
            ProcessBuilder pb = enable
                    ? new ProcessBuilder("reg.exe", "add", RUN_REG_KEY, "/v", RUN_REG_VAL,
                            "/t", "REG_SZ", "/d", buildStartupCommand(), "/f")
                    : new ProcessBuilder("reg.exe", "delete", RUN_REG_KEY, "/v", RUN_REG_VAL, "/f");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            p.waitFor(4, TimeUnit.SECONDS);
        } catch (Throwable ignored) {}
    }
}
