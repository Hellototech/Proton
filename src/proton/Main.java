/*
 * PROTON AI
 * Copyright (c) 2026 Dev365. All rights reserved.
 * Repository: https://github.com/Hellototech/Proton
 */

package proton;

import proton.core.AppState;
import proton.core.BootGuard;
import proton.core.ProtonDoctor;
import proton.core.UpdateKit;
import proton.ui.ProtonFrame;
import proton.ui.UiWidgets;

import javax.swing.JFrame;
import javax.swing.JOptionPane;
import javax.swing.SwingUtilities;
import java.awt.EventQueue;
import java.awt.SystemTray;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Thin entry point wiring AppState, BootGuard, UpdateKit, SingleInstanceLock, and ProtonFrame. */
public class Main {

    static {
        registerHostHooks();
    }

    static void registerHostHooks() {
        UiWidgets.onLaunchMain = Main::launchMain;
        UiWidgets.onRestartApp = Main::restartApp;
        UiWidgets.onRestartAppWithArg = Main::restartAppWithExtraArg;
        AppState.onReleaseLockHook = SingleInstanceLock::release;
        AppState.onRegisterShowHandlerHook = SingleInstanceLock::setShowHandler;
        UiWidgets.registerAllBridges();
    }

    public static void main(String[] args) {
        registerHostHooks();
        BootGuard.installCrashLogger();
        if (args != null) {
            for (String a : args) {
                if ("--tray".equalsIgnoreCase(a) || "-tray".equalsIgnoreCase(a)) {
                    AppState.startInTray = true;
                }
            }
        }
        if (BootGuard.onStartup()) {
            System.exit(0);
            return;
        }
        if (!"true".equalsIgnoreCase(System.getProperty("proton.disableSingleInstance"))) {
            if (!SingleInstanceLock.acquireOrSignalShow(SingleInstanceLock.DEFAULT_PORT)) {
                System.out.println("[proton] existing instance activated; exiting duplicate.");
                System.exit(0);
                return;
            }
        }
        System.out.println("[proton] " + AppState.APP_NAME + " " + AppState.APP_VERSION + " \u2014 " + AppState.APP_COPYRIGHT_SHORT);
        System.setProperty("swing.aatext", "true");
        System.setProperty("awt.useSystemAAFontSettings", "on");

        EventQueue.invokeLater(() -> UiWidgets.startBootFlow(AppState.startInTray));
    }

    public static void launchMain() {
        ProtonFrame frame;
        try {
            frame = new ProtonFrame();
        } catch (Throwable t) {
            t.printStackTrace();
            JOptionPane.showMessageDialog(null, "Could not start PROTON:\n" + t,
                    "PROTON", JOptionPane.ERROR_MESSAGE);
            return;
        }
        if (AppState.startInTray && SystemTray.isSupported()) {
            frame.bootIntoTray();
        } else {
            showWithFade(frame);
        }
        BootGuard.markHealthy();
        ProtonDoctor.runSilentStartupCheck();
        String healedTo = BootGuard.consumeHealedNotice();
        if (healedTo != null && !healedTo.isEmpty()) {
            UiWidgets.showProactiveToast(
                    "PROTON auto-healed",
                    "Rolled back unstable update to " + healedTo + ".",
                    null, 1, null);
        }
        UpdateKit.startAutoWatch();
    }

    public static void restartApp() {
        restartAppWithExtraArg(null);
    }

    public static void restartAppWithExtraArg(String extraArg) {
        try {
            if ("true".equalsIgnoreCase(System.getProperty("proton.packaged"))) {
                String jpkgExe = System.getProperty("jpackage.app-path", "");
                if (!jpkgExe.isEmpty() && new File(jpkgExe).isFile()) {
                    List<String> pc = new ArrayList<>();
                    pc.add(jpkgExe);
                    if (extraArg != null && !extraArg.isEmpty()) pc.add(extraArg);
                    new ProcessBuilder(pc).start();
                    System.exit(0);
                    return;
                }
                String appDir = System.getProperty("proton.appdir", "");
                String exeName = System.getProperty("proton.exe", "");
                if (!appDir.isEmpty() && !exeName.isEmpty()) {
                    File exe = new File(new File(appDir).getParentFile(), exeName);
                    if (exe.isFile()) {
                        List<String> pc = new ArrayList<>();
                        pc.add(exe.getAbsolutePath());
                        if (extraArg != null && !extraArg.isEmpty()) pc.add(extraArg);
                        new ProcessBuilder(pc).start();
                        System.exit(0);
                        return;
                    }
                }
            }

            String javaBin = System.getProperty("java.home") + File.separator
                    + "bin" + File.separator + "java";
            String cp = System.getProperty("java.class.path");
            File codeRoot = null;
            try {
                codeRoot = new File(Main.class.getProtectionDomain()
                        .getCodeSource().getLocation().toURI());
            } catch (Throwable ignored) {}

            List<String> cmd = new ArrayList<>();
            cmd.add(javaBin);
            File outRoot = new File(UpdateKit.appDir(), "out");
            if (codeRoot != null && codeRoot.isDirectory()
                    && new File(codeRoot, "proton" + File.separator + "Main.class").isFile()) {
                cmd.add("-cp");
                cmd.add(codeRoot.getAbsolutePath());
                cmd.add("proton.Main");
            } else if (new File(outRoot, "proton" + File.separator + "Main.class").isFile()) {
                cmd.add("-cp");
                cmd.add(outRoot.getAbsolutePath());
                cmd.add("proton.Main");
            } else if (codeRoot != null && codeRoot.isFile()) {
                cmd.add("-jar");
                cmd.add(codeRoot.getAbsolutePath());
            } else {
                cmd.add("-cp");
                cmd.add(cp == null || cp.isEmpty() ? "out" : cp);
                cmd.add("proton.Main");
            }
            if (extraArg != null && !extraArg.isEmpty()) cmd.add(extraArg);
            new ProcessBuilder(cmd).start();
        } catch (Throwable ignored) {
            return;
        }
        System.exit(0);
    }

    /** Soft 320 ms opacity fade-in so the splash hands off cleanly to the UI. */
    private static void showWithFade(JFrame frame) {
        final long t0 = System.nanoTime();
        final javax.swing.Timer fade = new javax.swing.Timer(16, null);
        try {
            frame.setOpacity(0f);
        } catch (Throwable ignored) {
            frame.setVisible(true);
            return;
        }
        fade.addActionListener(e -> {
            float p = Math.min(1f, (System.nanoTime() - t0) / 320_000_000f);
            try { frame.setOpacity(p); } catch (Throwable ignored) {}
            if (p >= 1f) fade.stop();
        });
        frame.setVisible(true);
        fade.start();
    }
}

/* =============================================================== */
/*  SINGLE-INSTANCE LOCK (127.0.0.1 Loopback Guard)                */
/* =============================================================== */

final class SingleInstanceLock {
    static final int DEFAULT_PORT = 47891;
    private static volatile ServerSocket lockSocket;
    private static volatile Thread acceptThread;
    private static volatile Runnable showHandler;
    private static volatile boolean pendingShow = false;
    private static volatile boolean hookAdded = false;

    static synchronized boolean acquireOrSignalShow(int port) {
        if (lockSocket != null) return true;
        try {
            ServerSocket srv = new ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"));
            lockSocket = srv;
            if (!hookAdded) {
                hookAdded = true;
                try { Runtime.getRuntime().addShutdownHook(new Thread(SingleInstanceLock::release, "proton-lock-release")); }
                catch (Throwable ignored) {}
            }
            Thread t = new Thread(() -> acceptLoop(srv), "proton-single-instance");
            t.setDaemon(true);
            acceptThread = t;
            t.start();
            return true;
        } catch (IOException bound) {
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1500);
                s.setSoTimeout(1500);
                OutputStream o = s.getOutputStream();
                o.write("SHOW\n".getBytes(StandardCharsets.UTF_8));
                o.flush();
            } catch (Throwable ignored) {}
            return false;
        }
    }

    private static void acceptLoop(ServerSocket srv) {
        while (!srv.isClosed() && lockSocket == srv) {
            try (Socket client = srv.accept()) {
                client.setSoTimeout(1200);
                BufferedReader br = new BufferedReader(
                        new InputStreamReader(client.getInputStream(), StandardCharsets.UTF_8));
                String cmd = br.readLine();
                if (cmd != null) {
                    String up = cmd.trim().toUpperCase(Locale.ROOT);
                    if ("SHOW".equals(up) || "SUMMON".equals(up)) {
                        Runnable cb = showHandler;
                        if (cb != null) cb.run();
                        else pendingShow = true;
                    }
                }
            } catch (IOException e) {
                if (srv.isClosed() || lockSocket != srv) break;
            } catch (Throwable ignored) {}
        }
    }

    static void setShowHandler(Runnable handler) {
        showHandler = handler;
        if (handler != null && pendingShow) {
            pendingShow = false;
            handler.run();
        }
    }

    static synchronized void release() {
        ServerSocket srv = lockSocket;
        lockSocket = null;
        if (srv != null) {
            try { srv.close(); } catch (Throwable ignored) {}
        }
        Thread t = acceptThread;
        acceptThread = null;
        if (t != null) {
            try { t.interrupt(); } catch (Throwable ignored) {}
        }
    }
}
