package proton.automation;

import java.awt.GraphicsEnvironment;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import proton.core.AppState;
import proton.core.AppState.Prefs;

public final class GlobalHotkeyHook {
    public static final String[] HOTKEY_KEYS   = {"alt_space", "ctrl_shift_space", "alt_p"};
    public static final String[] HOTKEY_LABELS = {"Alt+Space", "Ctrl+Shift+Space", "Alt+P"};

    public static volatile boolean enabled = Prefs.getBool("quickSummon.enabled", true);
    public static volatile String configuredHotkey = loadConfiguredHotkey();
    public static volatile String activeBindingLabel = labelForKey(configuredHotkey);
    public static volatile boolean fallbackActive = false;

    private static volatile Process helperProc;
    private static volatile Thread readerThread;
    private static volatile boolean running = false;
    private static volatile boolean shutdownHookAdded = false;
    private static volatile Consumer<WindowContext> triggerCb;
    private static volatile Consumer<WindowContext> liveTriggerCb;
    private static volatile Runnable statusCb;
    private static volatile long lastPhysKeyAbortAt = 0L;
    private static final Object LOCK = new Object();

    private static volatile WindowContext fgCache = new WindowContext("", "", 0L);
    private static final long FG_TTL_MS = 1200L;

    public static final class WindowContext {
        public final String processName;
        public final String windowTitle;
        public final long capturedAtMs;

        public WindowContext(String processName, String windowTitle, long capturedAtMs) {
            this.processName = processName == null ? "" : processName.trim();
            this.windowTitle = windowTitle == null ? "" : windowTitle.trim();
            this.capturedAtMs = capturedAtMs;
        }

        public boolean isEmpty() {
            return processName.isEmpty() && windowTitle.isEmpty();
        }

        public String displayLabel() {
            String proc = prettyProcessName(processName);
            if (!proc.isEmpty() && !windowTitle.isEmpty()) {
                String tLow = windowTitle.toLowerCase(Locale.ROOT);
                String pLow = proc.toLowerCase(Locale.ROOT);
                if (tLow.contains(pLow)) return windowTitle;
                return proc + " \u2014 " + windowTitle;
            }
            return !windowTitle.isEmpty() ? windowTitle : (!proc.isEmpty() ? proc : "Desktop");
        }

        public String promptBlock() {
            if (isEmpty()) return "";
            String lbl = !processName.isEmpty() && !windowTitle.isEmpty()
                    ? (processName + " \u2014 " + windowTitle)
                    : (!windowTitle.isEmpty() ? windowTitle : processName);
            return "[Active Window: " + lbl + "]";
        }
    }

    private GlobalHotkeyHook() {}

    public static String prettyProcessName(String proc) {
        if (proc == null) return "";
        String p = proc.trim();
        if (p.isEmpty()) return "";
        String low = p.toLowerCase(Locale.ROOT);
        if ("code".equals(low)) return "Visual Studio Code";
        if ("msedge".equals(low)) return "Microsoft Edge";
        if ("chrome".equals(low)) return "Google Chrome";
        if ("brave".equals(low)) return "Brave";
        if ("firefox".equals(low)) return "Firefox";
        if ("explorer".equals(low)) return "File Explorer";
        if ("windowsterminal".equals(low)) return "Windows Terminal";
        if ("powershell".equals(low) || "pwsh".equals(low)) return "PowerShell";
        if ("cmd".equals(low)) return "Command Prompt";
        if ("notepad".equals(low)) return "Notepad";
        if ("idea64".equals(low)) return "IntelliJ IDEA";
        if ("discord".equals(low)) return "Discord";
        return Character.toUpperCase(p.charAt(0)) + p.substring(1);
    }

    private static String loadConfiguredHotkey() {
        String raw = Prefs.getString("quickSummon.hotkey", "alt_space");
        for (String k : HOTKEY_KEYS) if (k.equals(raw)) return k;
        return "alt_space";
    }

    public static int hotkeyIndex() {
        for (int i = 0; i < HOTKEY_KEYS.length; i++) {
            if (HOTKEY_KEYS[i].equals(configuredHotkey)) return i;
        }
        return 0;
    }

    public static String labelForKey(String k) {
        for (int i = 0; i < HOTKEY_KEYS.length; i++) {
            if (HOTKEY_KEYS[i].equals(k)) return HOTKEY_LABELS[i];
        }
        return HOTKEY_LABELS[0];
    }

    public static void setEnabled(boolean on) {
        enabled = on;
        Prefs.setBool("quickSummon.enabled", on);
        if (on) restart();
        else stop();
        notifyStatus();
    }

    public static void setHotkeyKey(String key) {
        String next = "alt_space";
        for (String k : HOTKEY_KEYS) if (k.equals(key)) next = k;
        configuredHotkey = next;
        Prefs.setString("quickSummon.hotkey", next);
        activeBindingLabel = labelForKey(next);
        fallbackActive = false;
        if (enabled) restart();
        notifyStatus();
    }

    private static void notifyStatus() {
        Runnable r = statusCb;
        if (r != null) r.run();
    }

    public static void setLiveTriggerHandler(Consumer<WindowContext> onLiveTriggered) {
        liveTriggerCb = onLiveTriggered;
    }

    public static void start(Consumer<WindowContext> onTriggered, Runnable onStatusChanged) {
        triggerCb = onTriggered;
        statusCb = onStatusChanged;
        if (!shutdownHookAdded) {
            shutdownHookAdded = true;
            try { Runtime.getRuntime().addShutdownHook(new Thread(GlobalHotkeyHook::stop, "proton-hotkey-shutdown")); }
            catch (Throwable ignored) {}
        }
        restart();
    }

    public static void restart() {
        stop();
        if (!AppState.isWin()) return;
        synchronized (LOCK) {
            running = true;
            try {
                String script = buildHookScript(configuredHotkey, enabled);
                String enc = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_16LE));
                ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile",
                        "-NonInteractive", "-WindowStyle", "Hidden",
                        "-ExecutionPolicy", "Bypass", "-EncodedCommand", enc);
                pb.redirectErrorStream(true);
                final Process p = pb.start();
                helperProc = p;
                Thread t = new Thread(() -> readLoop(p), "proton-global-hotkey");
                t.setDaemon(true);
                readerThread = t;
                t.start();
            } catch (Throwable ex) {
                activeBindingLabel = "Unavailable";
                fallbackActive = false;
                running = false;
                notifyStatus();
            }
        }
    }

    public static void stop() {
        synchronized (LOCK) {
            running = false;
            Process p = helperProc;
            helperProc = null;
            if (p != null) {
                try { p.descendants().forEach(ProcessHandle::destroyForcibly); } catch (Throwable ignored) {}
                try { p.destroyForcibly(); } catch (Throwable ignored) {}
            }
            Thread t = readerThread;
            readerThread = null;
            if (t != null && t != Thread.currentThread()) {
                try { t.join(250); } catch (InterruptedException ignored) {}
            }
        }
    }

    public static boolean isHelperAlive() {
        Process p = helperProc;
        return p != null && p.isAlive();
    }

    private static void readLoop(Process p) {
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while (running && helperProc == p && (line = br.readLine()) != null) {
                String trim = line.trim();
                if (trim.startsWith("REGISTERED|")) {
                    activeBindingLabel = trim.substring("REGISTERED|".length()).trim();
                    fallbackActive = false;
                    System.out.println("[proton] global quick-summon active: " + activeBindingLabel);
                    notifyStatus();
                } else if (trim.startsWith("FALLBACK|")) {
                    activeBindingLabel = trim.substring("FALLBACK|".length()).trim();
                    fallbackActive = true;
                    System.out.println("[proton] global quick-summon fallback active: " + activeBindingLabel);
                    notifyStatus();
                } else if (trim.startsWith("FAILED|")) {
                    activeBindingLabel = "Unavailable";
                    fallbackActive = false;
                    running = false;
                    System.out.println("[proton] global quick-summon unavailable (hotkey claimed by another app)");
                    notifyStatus();
                    break;
                } else if (trim.startsWith("HOTKEY|")) {
                    String[] parts = trim.split("\\|", 3);
                    String proc = parts.length > 1 ? parts[1].trim() : "";
                    String title = parts.length > 2 ? parts[2].trim() : "";
                    WindowContext wc = new WindowContext(proc, title, System.currentTimeMillis());
                    fgCache = wc;
                    Consumer<WindowContext> cb = triggerCb;
                    if (cb != null && enabled) cb.accept(wc);
                } else if (trim.startsWith("LIVE_HOTKEY|")) {
                    String[] parts = trim.split("\\|", 3);
                    String proc = parts.length > 1 ? parts[1].trim() : "";
                    String title = parts.length > 2 ? parts[2].trim() : "";
                    WindowContext wc = new WindowContext(proc, title, System.currentTimeMillis());
                    fgCache = wc;
                    Consumer<WindowContext> lcb = liveTriggerCb;
                    if (lcb != null) lcb.accept(wc);
                } else if ("DOUBLE_ESC".equals(trim)) {
                    AppState.abortAndPurge("Stopped (Double-Esc)");
                } else if (trim.startsWith("PHYS_KEY|")) {
                    if (AppState.driveInputWatchActive && !AppState.isInjectingKeys) {
                        long now = System.currentTimeMillis();
                        if (now - lastPhysKeyAbortAt > 350L) {
                            lastPhysKeyAbortAt = now;
                            AppState.abortAndPurge("User takeover");
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    public static WindowContext getActiveWindowContext() {
        long now = System.currentTimeMillis();
        WindowContext cached = fgCache;
        if (now - cached.capturedAtMs < FG_TTL_MS && (!cached.isEmpty() || cached.capturedAtMs > 0L)) return cached;
        if (!AppState.isWin() || GraphicsEnvironment.isHeadless()
                || "true".equalsIgnoreCase(System.getProperty("proton.disableGlobalHooks"))) {
            return new WindowContext("", "", now);
        }
        try {
            String cs =
                "$ErrorActionPreference='SilentlyContinue'\n" +
                "Add-Type -TypeDefinition @\"\n" +
                "using System; using System.Text; using System.Diagnostics; using System.Runtime.InteropServices;\n" +
                "public class ProtonFgOnce {\n" +
                "  [DllImport(\"user32.dll\")] public static extern IntPtr GetForegroundWindow();\n" +
                "  [DllImport(\"user32.dll\", CharSet=CharSet.Unicode)] public static extern int GetWindowText(IntPtr hWnd, StringBuilder text, int count);\n" +
                "  [DllImport(\"user32.dll\")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);\n" +
                "  public static string Read() {\n" +
                "    IntPtr h = GetForegroundWindow();\n" +
                "    if (h == IntPtr.Zero) return \"|\";\n" +
                "    StringBuilder sb = new StringBuilder(512); GetWindowText(h, sb, 512);\n" +
                "    uint pid = 0; GetWindowThreadProcessId(h, out pid);\n" +
                "    string pn = \"\"; try { pn = Process.GetProcessById((int)pid).ProcessName; } catch {}\n" +
                "    return pn.Replace('\\r',' ').Replace('\\n',' ') + \"|\" + sb.ToString().Replace('\\r',' ').Replace('\\n',' ');\n" +
                "  }\n" +
                "}\n\"@\n" +
                "[ProtonFgOnce]::Read()";
            String enc = Base64.getEncoder().encodeToString(cs.getBytes(StandardCharsets.UTF_16LE));
            ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive",
                    "-WindowStyle", "Hidden", "-ExecutionPolicy", "Bypass", "-EncodedCommand", enc);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            boolean ok = p.waitFor(2, TimeUnit.SECONDS);
            String out = "";
            if (ok) {
                try (InputStream in = p.getInputStream()) {
                    out = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
                }
            } else {
                p.destroyForcibly();
            }
            String[] lines = out.split("\\r?\\n");
            for (int i = lines.length - 1; i >= 0; i--) {
                String l = lines[i].trim();
                int bar = l.indexOf('|');
                if (bar >= 0) {
                    WindowContext res = new WindowContext(l.substring(0, bar), l.substring(bar + 1), System.currentTimeMillis());
                    fgCache = res;
                    return res;
                }
            }
        } catch (Throwable ignored) {}
        return fgCache;
    }

    private static String buildHookScript(String key, boolean summonEnabled) {
        int pMod = 0x0001 | 0x4000, pVk = 0x20; String pLbl = "Alt+Space";
        int fMod = 0x0002 | 0x0004 | 0x4000, fVk = 0x20; String fLbl = "Ctrl+Shift+Space";
        if ("ctrl_shift_space".equals(key)) {
            pMod = 0x0002 | 0x0004 | 0x4000; pVk = 0x20; pLbl = "Ctrl+Shift+Space";
            fMod = 0x0001 | 0x4000; fVk = 0x50; fLbl = "Alt+P";
        } else if ("alt_p".equals(key)) {
            pMod = 0x0001 | 0x4000; pVk = 0x50; pLbl = "Alt+P";
            fMod = 0x0002 | 0x0004 | 0x4000; fVk = 0x20; fLbl = "Ctrl+Shift+Space";
        }
        long parentPid = ProcessHandle.current().pid();
        return "$ErrorActionPreference='SilentlyContinue'\n"
            + "Add-Type -TypeDefinition @\"\n"
            + "using System;\n"
            + "using System.Text;\n"
            + "using System.Diagnostics;\n"
            + "using System.Runtime.InteropServices;\n"
            + "public class ProtonGlobalHK {\n"
            + "  [StructLayout(LayoutKind.Sequential)] public struct POINT { public int X; public int Y; }\n"
            + "  [StructLayout(LayoutKind.Sequential)] public struct MSG { public IntPtr hwnd; public uint message; public IntPtr wParam; public IntPtr lParam; public uint time; public POINT pt; }\n"
            + "  [StructLayout(LayoutKind.Sequential)] public struct KBDLLHOOKSTRUCT { public uint vkCode; public uint scanCode; public uint flags; public uint time; public IntPtr dwExtraInfo; }\n"
            + "  public delegate IntPtr LowLevelKeyboardProc(int nCode, IntPtr wParam, IntPtr lParam);\n"
            + "  [DllImport(\"user32.dll\", SetLastError=true)] public static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);\n"
            + "  [DllImport(\"user32.dll\")] public static extern bool UnregisterHotKey(IntPtr hWnd, int id);\n"
            + "  [DllImport(\"user32.dll\")] public static extern int GetMessage(out MSG lpMsg, IntPtr hWnd, uint min, uint max);\n"
            + "  [DllImport(\"user32.dll\")] public static extern IntPtr SetTimer(IntPtr hWnd, IntPtr nIDEvent, uint uElapse, IntPtr lpTimerFunc);\n"
            + "  [DllImport(\"user32.dll\")] public static extern bool KillTimer(IntPtr hWnd, IntPtr uIDEvent);\n"
            + "  [DllImport(\"user32.dll\")] public static extern IntPtr GetForegroundWindow();\n"
            + "  [DllImport(\"user32.dll\", CharSet=CharSet.Unicode)] public static extern int GetWindowText(IntPtr hWnd, StringBuilder text, int count);\n"
            + "  [DllImport(\"user32.dll\")] public static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint pid);\n"
            + "  [DllImport(\"user32.dll\", SetLastError=true)] public static extern IntPtr SetWindowsHookEx(int idHook, LowLevelKeyboardProc lpfn, IntPtr hMod, uint dwThreadId);\n"
            + "  [DllImport(\"user32.dll\")] public static extern bool UnhookWindowsHookEx(IntPtr hhk);\n"
            + "  [DllImport(\"user32.dll\")] public static extern IntPtr CallNextHookEx(IntPtr hhk, int nCode, IntPtr wParam, IntPtr lParam);\n"
            + "  [DllImport(\"kernel32.dll\", CharSet=CharSet.Auto)] public static extern IntPtr GetModuleHandle(string lpModuleName);\n"
            + "  private static IntPtr _hookId = IntPtr.Zero;\n"
            + "  private static LowLevelKeyboardProc _proc;\n"
            + "  private static long _lastEscMs = 0;\n"
            + "  private static long _lastPhysMs = 0;\n"
            + "  private static IntPtr HookCallback(int nCode, IntPtr wParam, IntPtr lParam) {\n"
            + "    if (nCode >= 0 && ((int)wParam == 0x0100 || (int)wParam == 0x0104)) {\n"
            + "      var kb = (KBDLLHOOKSTRUCT)Marshal.PtrToStructure(lParam, typeof(KBDLLHOOKSTRUCT));\n"
            + "      bool injected = (kb.flags & 0x10) != 0;\n"
            + "      long now = DateTime.UtcNow.Ticks / 10000L;\n"
            + "      if (kb.vkCode == 0x1B && !injected) {\n"
            + "        if (_lastEscMs > 0 && (now - _lastEscMs) <= 1000L) {\n"
            + "          _lastEscMs = 0;\n"
            + "          Console.Out.WriteLine(\"DOUBLE_ESC\"); Console.Out.Flush();\n"
            + "        } else {\n"
            + "          _lastEscMs = now;\n"
            + "        }\n"
            + "      } else if (!injected && kb.vkCode != 0xA0 && kb.vkCode != 0xA1 && kb.vkCode != 0xA2 && kb.vkCode != 0xA3 && kb.vkCode != 0xA4 && kb.vkCode != 0xA5 && kb.vkCode != 0x5B && kb.vkCode != 0x5C) {\n"
            + "        if (now - _lastPhysMs > 180L) {\n"
            + "          _lastPhysMs = now;\n"
            + "          Console.Out.WriteLine(\"PHYS_KEY|\" + kb.vkCode); Console.Out.Flush();\n"
            + "        }\n"
            + "      }\n"
            + "    }\n"
            + "    return CallNextHookEx(_hookId, nCode, wParam, lParam);\n"
            + "  }\n"
            + "  public static void RunLoop(int parentPid, bool summonOn, uint pMod, uint pVk, string pLbl, uint fMod, uint fVk, string fLbl) {\n"
            + "    if (summonOn) {\n"
            + "      bool ok = RegisterHotKey(IntPtr.Zero, 1, pMod, pVk);\n"
            + "      if (ok) { Console.Out.WriteLine(\"REGISTERED|\" + pLbl); Console.Out.Flush(); }\n"
            + "      else {\n"
            + "        ok = RegisterHotKey(IntPtr.Zero, 1, fMod, fVk);\n"
            + "        if (ok) { Console.Out.WriteLine(\"FALLBACK|\" + fLbl); Console.Out.Flush(); }\n"
            + "        else { Console.Out.WriteLine(\"FAILED|Unavailable\"); Console.Out.Flush(); }\n"
            + "      }\n"
            + "    }\n"
            + "    RegisterHotKey(IntPtr.Zero, 2, 0x0001 | 0x0004 | 0x4000, 0x20);\n"
            + "    _proc = HookCallback;\n"
            + "    using (var curProc = Process.GetCurrentProcess())\n"
            + "    using (var curMod = curProc.MainModule) {\n"
            + "      _hookId = SetWindowsHookEx(13, _proc, GetModuleHandle(curMod.ModuleName), 0);\n"
            + "    }\n"
            + "    IntPtr timer = SetTimer(IntPtr.Zero, new IntPtr(1), 1500, IntPtr.Zero);\n"
            + "    try {\n"
            + "      MSG msg;\n"
            + "      while (GetMessage(out msg, IntPtr.Zero, 0, 0) > 0) {\n"
            + "        if (msg.message == 0x0312) {\n"
            + "          int hkId = (int)msg.wParam;\n"
            + "          IntPtr fg = GetForegroundWindow();\n"
            + "          StringBuilder sb = new StringBuilder(512);\n"
            + "          if (fg != IntPtr.Zero) GetWindowText(fg, sb, 512);\n"
            + "          uint pid = 0; if (fg != IntPtr.Zero) GetWindowThreadProcessId(fg, out pid);\n"
            + "          string proc = \"\"; try { if (pid > 0) proc = Process.GetProcessById((int)pid).ProcessName; } catch {}\n"
            + "          string title = sb.ToString().Replace('\\r', ' ').Replace('\\n', ' ');\n"
            + "          string prefix = (hkId == 2) ? \"LIVE_HOTKEY|\" : \"HOTKEY|\";\n"
            + "          Console.Out.WriteLine(prefix + proc.Replace('\\r', ' ').Replace('\\n', ' ') + \"|\" + title);\n"
            + "          Console.Out.Flush();\n"
            + "        } else if (msg.message == 0x0113) {\n"
            + "          try { Process.GetProcessById(parentPid); } catch { break; }\n"
            + "        }\n"
            + "      }\n"
            + "    } finally {\n"
            + "      if (timer != IntPtr.Zero) KillTimer(IntPtr.Zero, new IntPtr(1));\n"
            + "      if (_hookId != IntPtr.Zero) UnhookWindowsHookEx(_hookId);\n"
            + "      UnregisterHotKey(IntPtr.Zero, 1);\n"
            + "      UnregisterHotKey(IntPtr.Zero, 2);\n"
            + "    }\n"
            + "  }\n"
            + "}\n"
            + "\"@\n"
            + "[ProtonGlobalHK]::RunLoop(" + parentPid + ", $" + summonEnabled + ", " + pMod + ", " + pVk + ", '" + pLbl + "', " + fMod + ", " + fVk + ", '" + fLbl + "')";
    }
}
