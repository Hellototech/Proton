package proton.automation;

import java.awt.Robot;
import java.io.File;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.swing.SwingUtilities;
import proton.core.AppState;
import proton.core.NetKit;

public final class SystemKit {
    private static final Set<String> PROTECTED_PROCS = new HashSet<>(Arrays.asList(
            "system", "idle", "csrss", "wininit", "winlogon", "services",
            "lsass", "smss", "svchost", "dwm", "explorer", "registry", "memory compression"
    ));

    private static final long START_MS = System.currentTimeMillis();
    private static final long TELEMETRY_CACHE_MS = 2500L;
    private static final Object TELEMETRY_LOCK = new Object();
    private static volatile double lastValidCpu = -1.0;
    private static volatile double lastValidRamTotalGb = 0.0;
    private static volatile double lastValidRamUsedGb = 0.0;
    private static volatile double lastValidRamPct = 0.0;
    private static volatile long lastSysTelemetryAtMs = 0L;
    private static volatile boolean telemetryRefreshInFlight = false;

    public static final class DriveInfo {
        public final String label;
        public final double freeGb;
        public final double totalGb;
        public final double usedPct;
        public DriveInfo(String label, double freeGb, double totalGb, double usedPct) {
            this.label = label;
            this.freeGb = freeGb;
            this.totalGb = totalGb;
            this.usedPct = usedPct;
        }
    }

    public static final class ProcInfo {
        public final String name;
        public final long pid;
        public final double ramMb;
        public final double cpuSec;
        public final boolean isProtected;
        public ProcInfo(String name, long pid, double ramMb, double cpuSec, boolean isProtected) {
            this.name = name;
            this.pid = pid;
            this.ramMb = ramMb;
            this.cpuSec = cpuSec;
            this.isProtected = isProtected;
        }
    }

    public static final class HealthSnapshot {
        public final double cpuPct;
        public final double ramUsedGb;
        public final double ramTotalGb;
        public final double ramPct;
        public final String uptime;
        public final List<DriveInfo> drives;
        public final List<ProcInfo> topProcs;
        public HealthSnapshot(double cpuPct, double ramUsedGb, double ramTotalGb, double ramPct,
                              String uptime, List<DriveInfo> drives, List<ProcInfo> topProcs) {
            this.cpuPct = cpuPct;
            this.ramUsedGb = ramUsedGb;
            this.ramTotalGb = ramTotalGb;
            this.ramPct = ramPct;
            this.uptime = uptime;
            this.drives = drives;
            this.topProcs = topProcs;
        }
    }

    public static final class BatteryInfo {
        public final boolean hasBattery;
        public final int pct;
        public final boolean charging;
        public final String statusLabel;
        public final String timeRemaining;
        public BatteryInfo(boolean hasBattery, int pct, boolean charging, String statusLabel, String timeRemaining) {
            this.hasBattery = hasBattery;
            this.pct = pct;
            this.charging = charging;
            this.statusLabel = statusLabel;
            this.timeRemaining = timeRemaining;
        }
    }

    public static final class NetworkInfo {
        public final boolean connected;
        public final String ssid;
        public final String ipv4;
        public final String ifaceName;
        public final String statusText;
        public NetworkInfo(boolean connected, String ssid, String ipv4, String ifaceName, String statusText) {
            this.connected = connected;
            this.ssid = ssid;
            this.ipv4 = ipv4;
            this.ifaceName = ifaceName;
            this.statusText = statusText;
        }
    }

    public static final class KillResult {
        public final boolean ok;
        public final boolean blocked;
        public final String message;
        public KillResult(boolean ok, boolean blocked, String message) {
            this.ok = ok;
            this.blocked = blocked;
            this.message = message;
        }
    }

    private SystemKit() {}

    public static boolean isProtectedProcess(String name, long pid) {
        if (pid > 0 && (pid <= 4 || pid == ProcessHandle.current().pid())) return true;
        if (name == null) return false;
        String clean = name.trim().toLowerCase(Locale.ROOT).replaceAll("\\.exe$", "");
        return PROTECTED_PROCS.contains(clean);
    }

    private static void refreshOsTelemetry() {
        synchronized (TELEMETRY_LOCK) {
            long now = System.currentTimeMillis();
            if (lastSysTelemetryAtMs > 0L && (now - lastSysTelemetryAtMs) < TELEMETRY_CACHE_MS) {
                return;
            }
            boolean updated = false;
            if (AppState.isWin()) {
                int cores = Math.max(1, Runtime.getRuntime().availableProcessors());
                String script =
                    "$ErrorActionPreference='SilentlyContinue'; " +
                    "$tot=0; $free=0; $cpu=$null; " +
                    "$os=Get-CimInstance Win32_OperatingSystem; " +
                    "if($os){$tot=[double]$os.TotalVisibleMemorySize*1024; $free=[double]$os.FreePhysicalMemory*1024}; " +
                    "if($tot -le 0){Add-Type -AssemblyName Microsoft.VisualBasic; $ci=New-Object Microsoft.VisualBasic.Devices.ComputerInfo; if($ci){$tot=[double]$ci.TotalPhysicalMemory; $free=[double]$ci.AvailablePhysicalMemory}}; " +
                    "$c=Get-CimInstance Win32_Processor; " +
                    "if($c){$cpu=($c|Measure-Object -Property LoadPercentage -Average).Average}; " +
                    "if($null -eq $cpu){$t1=[DateTime]::UtcNow; $p1=(Get-Process|Measure-Object CPU -Sum).Sum; Start-Sleep -Milliseconds 200; $t2=[DateTime]::UtcNow; $p2=(Get-Process|Measure-Object CPU -Sum).Sum; $w=($t2-$t1).TotalSeconds; if($w -gt 0.01 -and $null -ne $p1 -and $null -ne $p2){$cpu=[math]::Min(100,[math]::Max(0,(($p2-$p1)/($w*" + cores + "))*100))}else{$cpu=0}}; " +
                    "if($tot -gt 0){Write-Output ('TELEM|'+[math]::Round([double]$cpu,2)+'|'+$tot+'|'+$free)}";
                String out = runPowerShell(script, 10);
                if (out != null) {
                    for (String line : out.split("\\r?\\n")) {
                        String t = line.trim();
                        if (!t.startsWith("TELEM|")) continue;
                        String[] parts = t.split("\\|", 4);
                        if (parts.length == 4) {
                            try {
                                double cpu = Double.parseDouble(parts[1].trim().replace(',', '.'));
                                double totalB = Double.parseDouble(parts[2].trim().replace(',', '.'));
                                double freeB = Double.parseDouble(parts[3].trim().replace(',', '.'));
                                if (Double.isFinite(cpu) && cpu >= 0.0) {
                                    lastValidCpu = Math.max(0.0, Math.min(100.0, cpu));
                                }
                                if (totalB > 0.0) {
                                    double usedB = Math.max(0.0, totalB - Math.max(0.0, freeB));
                                    lastValidRamTotalGb = totalB / (1024.0 * 1024.0 * 1024.0);
                                    lastValidRamUsedGb  = usedB  / (1024.0 * 1024.0 * 1024.0);
                                    lastValidRamPct     = Math.max(0.0, Math.min(100.0, usedB * 100.0 / totalB));
                                }
                                lastSysTelemetryAtMs = System.currentTimeMillis();
                                updated = true;
                                break;
                            } catch (Throwable ignored) {}
                        }
                    }
                }
            }
            if (!updated && lastValidRamTotalGb <= 0.0) {
                Runtime rt = Runtime.getRuntime();
                long totalB = Math.max(1L, rt.maxMemory() > 0 && rt.maxMemory() < Long.MAX_VALUE ? rt.maxMemory() : rt.totalMemory());
                long usedB  = Math.max(0L, rt.totalMemory() - rt.freeMemory());
                lastValidRamTotalGb = totalB / (1024.0 * 1024.0 * 1024.0);
                lastValidRamUsedGb  = usedB  / (1024.0 * 1024.0 * 1024.0);
                lastValidRamPct     = Math.max(0.0, Math.min(100.0, usedB * 100.0 / totalB));
                lastSysTelemetryAtMs = System.currentTimeMillis();
            }
        }
    }

    private static void scheduleTelemetryRefreshAsync() {
        if (telemetryRefreshInFlight) return;
        telemetryRefreshInFlight = true;
        new Thread(() -> {
            try { refreshOsTelemetry(); } finally { telemetryRefreshInFlight = false; }
        }, "proton-sys-telemetry").start();
    }

    public static HealthSnapshot getFastHealth(boolean includeProcs, boolean sortByCpu) {
        long ageMs = System.currentTimeMillis() - lastSysTelemetryAtMs;
        if (lastSysTelemetryAtMs == 0L || ageMs > TELEMETRY_CACHE_MS) {
            if (SwingUtilities.isEventDispatchThread() && !includeProcs) {
                scheduleTelemetryRefreshAsync();
            } else {
                refreshOsTelemetry();
            }
        }
        double cpuPct = lastValidCpu >= 0.0 ? lastValidCpu : 0.0;
        double ramTotalGb = lastValidRamTotalGb;
        double ramUsedGb  = lastValidRamUsedGb;
        double ramPct     = lastValidRamPct;
        long startMs = START_MS;
        try {
            startMs = ProcessHandle.current().info().startInstant()
                    .map(Instant::toEpochMilli)
                    .orElse(START_MS);
        } catch (Throwable ignored) {}
        String uptime = formatDurationMs(Math.max(0L, System.currentTimeMillis() - startMs));
        List<DriveInfo> drives = getDrives();
        List<ProcInfo> procs = includeProcs ? getTopProcesses(6, sortByCpu) : Collections.emptyList();
        return new HealthSnapshot(cpuPct, ramUsedGb, ramTotalGb, ramPct, uptime, drives, procs);
    }

    private static String formatDurationMs(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        long days = sec / 86400L;
        long hrs = (sec % 86400L) / 3600L;
        long mins = (sec % 3600L) / 60L;
        if (days > 0) return days + "d " + hrs + "h";
        if (hrs > 0) return hrs + "h " + mins + "m";
        if (mins > 0) return mins + "m " + (sec % 60L) + "s";
        return sec + "s";
    }

    public static List<DriveInfo> getDrives() {
        List<DriveInfo> out = new ArrayList<>();
        try {
            File[] roots = File.listRoots();
            if (roots != null) {
                for (File r : roots) {
                    long total = r.getTotalSpace();
                    if (total <= 0) continue;
                    long usable = r.getUsableSpace();
                    long used = Math.max(0L, total - usable);
                    double totalGb = total / (1024.0 * 1024.0 * 1024.0);
                    double freeGb  = usable / (1024.0 * 1024.0 * 1024.0);
                    double usedPct = used * 100.0 / total;
                    String lbl = r.getAbsolutePath().replace("\\", "");
                    out.add(new DriveInfo(lbl.isEmpty() ? r.getPath() : lbl, freeGb, totalGb, usedPct));
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static List<ProcInfo> getTopProcesses(int limit, boolean sortByCpu) {
        List<ProcInfo> out = new ArrayList<>();
        if (!AppState.isWin()) return out;
        String sortProp = sortByCpu ? "CPU" : "WorkingSet64";
        String script =
            "$ErrorActionPreference='SilentlyContinue'\n" +
            "Get-Process | Sort-Object " + sortProp + " -Descending | Select-Object -First " + Math.max(6, limit * 2) +
            " ProcessName,Id,@{N='MemMB';E={[math]::Round($_.WorkingSet64/1MB,1)}},@{N='Cpu';E={[math]::Round($_.CPU,1)}} | " +
            "ForEach-Object { \"$($_.ProcessName)|$($_.Id)|$($_.MemMB)|$($_.Cpu)\" }";
        String res = runPowerShell(script, 6);
        if (res == null) return out;
        for (String line : res.split("\\r?\\n")) {
            String[] parts = line.trim().split("\\|", 4);
            if (parts.length < 3) continue;
            try {
                String name = parts[0].trim();
                if (name.isEmpty() || "Idle".equalsIgnoreCase(name)) continue;
                long pid = Long.parseLong(parts[1].trim());
                double mb = Double.parseDouble(parts[2].trim().replace(',', '.'));
                double cpu = parts.length >= 4 && !parts[3].trim().isEmpty()
                        ? Double.parseDouble(parts[3].trim().replace(',', '.')) : 0.0;
                out.add(new ProcInfo(name, pid, mb, cpu, isProtectedProcess(name, pid)));
                if (out.size() >= limit) break;
            } catch (Throwable ignored) {}
        }
        return out;
    }

    public static KillResult killProcess(String nameOrPid) {
        String raw = nameOrPid == null ? "" : nameOrPid.trim();
        raw = raw.replaceAll("^[\"']+|[\"']+$", "")
                 .replaceFirst("(?i)^(?:the|my)\\s+", "")
                 .replaceFirst("(?i)\\s+(?:app|process|program|task)$", "").trim();
        if (raw.isEmpty()) return new KillResult(false, false, "Please specify which app or process to close.");

        long selfPid = ProcessHandle.current().pid();
        if (raw.matches("\\d+")) {
            long pid;
            try { pid = Long.parseLong(raw); } catch (NumberFormatException ex) {
                return new KillResult(false, false, "Invalid process ID.");
            }
            String procName = "";
            Optional<ProcessHandle> ph = ProcessHandle.of(pid);
            if (ph.isPresent()) {
                procName = ph.get().info().command().map(c -> new File(c).getName()).orElse("");
            }
            if (pid == selfPid || isProtectedProcess(procName, pid)) {
                return new KillResult(false, true, "Refused: PID " + pid + " is protected.");
            }
            if (!AppState.isWin()) {
                boolean destroyed = ph.map(ProcessHandle::destroyForcibly).orElse(false);
                return destroyed
                        ? new KillResult(true, false, "Terminated process " + pid + ".")
                        : new KillResult(false, false, "Process " + pid + " wasn't running.");
            }
            try {
                Process p = new ProcessBuilder("taskkill", "/F", "/T", "/PID", String.valueOf(pid))
                        .redirectErrorStream(true).start();
                boolean done = p.waitFor(5, TimeUnit.SECONDS);
                if (done && p.exitValue() == 0) {
                    return new KillResult(true, false, "Closed process " + (procName.isEmpty() ? pid : procName) + ".");
                }
                if (!done) p.destroyForcibly();
                boolean destroyed = ph.map(ProcessHandle::destroyForcibly).orElse(false);
                return destroyed
                        ? new KillResult(true, false, "Closed process " + (procName.isEmpty() ? pid : procName) + ".")
                        : new KillResult(false, false, "Process " + pid + " isn't running.");
            } catch (Throwable t) {
                boolean destroyed = ProcessHandle.of(pid).map(ProcessHandle::destroyForcibly).orElse(false);
                return destroyed
                        ? new KillResult(true, false, "Closed process " + pid + ".")
                        : new KillResult(false, false, "Couldn't close PID " + pid + ".");
            }
        }

        String norm = raw.toLowerCase(Locale.ROOT).replaceAll("\\.exe$", "");
        if ("proton".equals(norm) || isProtectedProcess(norm, -1)) {
            return new KillResult(false, true, "Refused: " + raw + " is a protected Windows system process.");
        }
        String img = raw.toLowerCase(Locale.ROOT).endsWith(".exe") ? raw : (raw + ".exe");
        // Avoid killing PROTON's own host java/javaw PID if user passes "java"
        if ("java".equals(norm) || "javaw".equals(norm)) {
            int killed = 0;
            try {
                for (ProcessHandle h : (Iterable<ProcessHandle>) ProcessHandle.allProcesses()::iterator) {
                    if (h.pid() == selfPid) continue;
                    String cmd = h.info().command().orElse("").toLowerCase(Locale.ROOT);
                    if (cmd.endsWith("\\" + img) || cmd.endsWith("/" + img)) {
                        if (h.destroyForcibly()) killed++;
                    }
                }
            } catch (Throwable ignored) {}
            return killed > 0
                    ? new KillResult(true, false, "Terminated " + killed + " other " + img + " process(es).")
                    : new KillResult(false, false, "No other " + img + " processes are running.");
        }
        if (!AppState.isWin()) return new KillResult(false, false, "Unsupported OS.");
        try {
            Process p = new ProcessBuilder("taskkill", "/F", "/IM", img)
                    .redirectErrorStream(true).start();
            String out = NetKit.readStr(p.getInputStream()).trim();
            boolean done = p.waitFor(5, TimeUnit.SECONDS);
            if (!done) { p.destroyForcibly(); return new KillResult(false, false, "Timed out closing " + raw + "."); }
            if (p.exitValue() == 0) {
                return new KillResult(true, false, "Closed " + raw + ".");
            }
            if (out.toLowerCase(Locale.ROOT).contains("access is denied")) {
                return new KillResult(false, true, "Windows denied permission to close " + raw + ".");
            }
            return new KillResult(false, false, raw + " isn't currently running.");
        } catch (Throwable t) {
            return new KillResult(false, false, "Couldn't terminate " + raw + ".");
        }
    }

    public static BatteryInfo getBattery() {
        if (!AppState.isWin()) return new BatteryInfo(false, 100, true, "AC Power", "");
        String script =
            "$ErrorActionPreference='SilentlyContinue'\n" +
            "$b = Get-CimInstance -ClassName Win32_Battery | Select-Object -First 1\n" +
            "if (-not $b) { $b = Get-WmiObject -Class Win32_Battery | Select-Object -First 1 }\n" +
            "if ($b) { \"$($b.EstimatedChargeRemaining)|$($b.BatteryStatus)|$($b.EstimatedRunTime)\" } else { 'NONE' }";
        String out = runPowerShell(script, 5);
        if (out == null || out.trim().isEmpty() || out.contains("NONE")) {
            return new BatteryInfo(false, 100, true, "Desktop PC \u00B7 AC Power", "");
        }
        for (String line : out.split("\\r?\\n")) {
            String[] p = line.trim().split("\\|");
            if (p.length >= 2) {
                try {
                    int pct = Math.max(0, Math.min(100, Integer.parseInt(p[0].trim())));
                    int st  = Integer.parseInt(p[1].trim());
                    boolean charging = (st == 2 || st == 6 || st == 7 || st == 8 || st == 9);
                    long mins = p.length >= 3 && !p[2].trim().isEmpty() ? Long.parseLong(p[2].trim()) : -1L;
                    String rem = "";
                    if (!charging && mins > 0 && mins < 10000) {
                        rem = (mins >= 60 ? (mins / 60) + "h " + (mins % 60) + "m" : mins + "m") + " left";
                    } else if (charging) {
                        rem = pct >= 99 ? "Fully charged" : "Plugged in \u00B7 Charging";
                    }
                    String lbl = charging ? "Charging" : "On Battery";
                    return new BatteryInfo(true, pct, charging, lbl, rem);
                } catch (Throwable ignored) {}
            }
        }
        return new BatteryInfo(false, 100, true, "Desktop PC \u00B7 AC Power", "");
    }

    public static NetworkInfo getNetwork() {
        String ipv4 = "";
        String ifaceName = "";
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            while (nics != null && nics.hasMoreElements()) {
                NetworkInterface ni = nics.nextElement();
                if (!ni.isUp() || ni.isLoopback() || ni.isVirtual()) continue;
                String dn = ni.getDisplayName() == null ? ni.getName() : ni.getDisplayName();
                if (dn.toLowerCase(Locale.ROOT).contains("virtual") || dn.toLowerCase(Locale.ROOT).contains("hyper-v")) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()) {
                        ipv4 = a.getHostAddress();
                        ifaceName = dn;
                        break;
                    }
                }
                if (!ipv4.isEmpty()) break;
            }
        } catch (Throwable ignored) {}

        String ssid = "";
        boolean wlanUp = false;
        if (AppState.isWin()) {
            try {
                Process p = new ProcessBuilder("netsh", "wlan", "show", "interfaces")
                        .redirectErrorStream(true).start();
                String out = NetKit.readStr(p.getInputStream());
                p.waitFor(4, TimeUnit.SECONDS);
                for (String ln : out.split("\\r?\\n")) {
                    String t = ln.trim();
                    if (t.matches("(?i)^state\\s*:.*connected.*")) wlanUp = true;
                    if (t.matches("(?i)^ssid\\s*:.*") && !t.toLowerCase(Locale.ROOT).startsWith("bssid")) {
                        int col = t.indexOf(':');
                        if (col >= 0) ssid = t.substring(col + 1).trim();
                    }
                }
            } catch (Throwable ignored) {}
        }

        boolean connected = !ipv4.isEmpty() || wlanUp;
        if (!connected) return new NetworkInfo(false, "", "Offline", ifaceName, "No active network connection.");
        if (!ssid.isEmpty()) {
            return new NetworkInfo(true, ssid, ipv4.isEmpty() ? "Connected" : ipv4,
                    ifaceName.isEmpty() ? "Wi-Fi" : ifaceName,
                    "Connected to Wi-Fi " + ssid + (ipv4.isEmpty() ? "" : ", IP " + ipv4) + ".");
        }
        String netLbl = ifaceName.isEmpty() ? "Wired / LAN" : ifaceName;
        return new NetworkInfo(true, "Ethernet", ipv4, netLbl,
                "Connected on " + netLbl + (ipv4.isEmpty() ? "" : ", IP " + ipv4) + ".");
    }

    public static String setBrightness(int pct) {
        if (!AppState.isWin()) return "Brightness control is only supported on Windows.";
        int target = Math.max(0, Math.min(100, pct));
        String script =
            "$ErrorActionPreference='SilentlyContinue'\n" +
            "$m = Get-CimInstance -Namespace root/WMI -ClassName WmiMonitorBrightnessMethods\n" +
            "if (-not $m) { $m = Get-WmiObject -Namespace root/WMI -Class WmiMonitorBrightnessMethods }\n" +
            "if ($m) { $m | ForEach-Object { $_.WmiSetBrightness(1, " + target + ") } ; 'OK' } else { 'UNSUPPORTED' }";
        String out = runPowerShell(script, 5);
        if (out != null && out.contains("OK")) {
            return "Brightness set to " + target + "%.";
        }
        return "This display doesn't support software brightness control.";
    }

    public static String adjustBrightness(int delta) {
        if (!AppState.isWin()) return "Brightness control is only supported on Windows.";
        String script =
            "$ErrorActionPreference='SilentlyContinue'\n" +
            "$b = Get-CimInstance -Namespace root/WMI -ClassName WmiMonitorBrightness | Select-Object -First 1\n" +
            "if (-not $b) { $b = Get-WmiObject -Namespace root/WMI -Class WmiMonitorBrightness | Select-Object -First 1 }\n" +
            "if ($b) { $b.CurrentBrightness } else { -1 }";
        String curOut = runPowerShell(script, 4);
        int cur = 70;
        if (curOut != null) {
            for (String line : curOut.split("\\r?\\n")) {
                try {
                    int v = Integer.parseInt(line.trim());
                    if (v >= 0 && v <= 100) { cur = v; break; }
                } catch (NumberFormatException ignored) {}
            }
        }
        if (curOut != null && curOut.trim().equals("-1")) {
            return "This display doesn't support software brightness control.";
        }
        return setBrightness(cur + delta);
    }

    private static final String AUDIO_CSHARP =
        "using System;\n" +
        "using System.Runtime.InteropServices;\n" +
        "public class ProtonAudio {\n" +
        "  [ComImport, Guid(\"BCDE0395-E52F-467C-8E3D-C4579291692E\")] class MMDevEnum {}\n" +
        "  [Guid(\"A95664D2-9614-4F35-A746-DE8DB63617E6\"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]\n" +
        "  interface IMMDeviceEnumerator {\n" +
        "    int NotImpl1();\n" +
        "    [PreserveSig] int GetDefaultAudioEndpoint(int dataFlow, int role, out IMMDevice ppDevice);\n" +
        "  }\n" +
        "  [Guid(\"D666063F-1587-4E43-81F1-B948E807363F\"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]\n" +
        "  interface IMMDevice {\n" +
        "    [PreserveSig] int Activate(ref Guid iid, int dwClsCtx, IntPtr pActivationParams, [MarshalAs(UnmanagedType.IUnknown)] out object ppInterface);\n" +
        "  }\n" +
        "  [Guid(\"5CDF2C82-841E-4546-9722-0CF74078229A\"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]\n" +
        "  interface IAudioEndpointVolume {\n" +
        "    int NotImpl1(); int NotImpl2(); int NotImpl3();\n" +
        "    int NotImpl4(); int SetMasterVolumeLevelScalar(float fLevel, ref Guid pguidEventContext);\n" +
        "    int NotImpl5(); int GetMasterVolumeLevelScalar(out float pfLevel);\n" +
        "    int NotImpl6(); int NotImpl7(); int NotImpl8(); int NotImpl9();\n" +
        "    int SetMute([MarshalAs(UnmanagedType.Bool)] bool bMute, ref Guid pguidEventContext);\n" +
        "    int GetMute(out bool pbMute);\n" +
        "  }\n" +
        "  static IAudioEndpointVolume Endpoint() {\n" +
        "    var de = (IMMDeviceEnumerator)(new MMDevEnum());\n" +
        "    IMMDevice dev; Marshal.ThrowExceptionForHR(de.GetDefaultAudioEndpoint(0, 1, out dev));\n" +
        "    var iid = typeof(IAudioEndpointVolume).GUID; object ep;\n" +
        "    Marshal.ThrowExceptionForHR(dev.Activate(ref iid, 23, IntPtr.Zero, out ep));\n" +
        "    return (IAudioEndpointVolume)ep;\n" +
        "  }\n" +
        "  public static int SetVol(int pct) {\n" +
        "    var ep = Endpoint(); Guid g = Guid.Empty;\n" +
        "    float v = Math.Max(0f, Math.Min(1f, pct / 100f));\n" +
        "    ep.SetMasterVolumeLevelScalar(v, ref g);\n" +
        "    if (pct > 0) ep.SetMute(false, ref g);\n" +
        "    return (int)Math.Round(v * 100);\n" +
        "  }\n" +
        "  public static int DeltaVol(int delta) {\n" +
        "    var ep = Endpoint(); Guid g = Guid.Empty;\n" +
        "    float cur; ep.GetMasterVolumeLevelScalar(out cur);\n" +
        "    int nxt = Math.Max(0, Math.Min(100, (int)Math.Round(cur * 100) + delta));\n" +
        "    ep.SetMasterVolumeLevelScalar(nxt / 100f, ref g);\n" +
        "    if (nxt > 0) ep.SetMute(false, ref g);\n" +
        "    return nxt;\n" +
        "  }\n" +
        "  public static void SetMute(bool m) {\n" +
        "    var ep = Endpoint(); Guid g = Guid.Empty; ep.SetMute(m, ref g);\n" +
        "  }\n" +
        "}\n";

    public static String setVolumePct(int pct) {
        int clamped = Math.max(0, Math.min(100, pct));
        if (!AppState.isWin()) return "Volume control is only supported on Windows.";
        String script = "Add-Type -TypeDefinition @\"\n" + AUDIO_CSHARP + "\"@\nWrite-Output ([ProtonAudio]::SetVol(" + clamped + "))";
        String out = runPowerShell(script, 6);
        if (out != null && out.trim().matches(".*\\d+.*")) {
            return "Volume set to " + clamped + "%.";
        }
        return "Volume updated.";
    }

    public static String adjustVolume(int deltaPct) {
        if (!AppState.isWin()) return "Volume control is only supported on Windows.";
        String script = "Add-Type -TypeDefinition @\"\n" + AUDIO_CSHARP + "\"@\nWrite-Output ([ProtonAudio]::DeltaVol(" + deltaPct + "))";
        String out = runPowerShell(script, 6);
        if (out != null) {
            for (String line : out.split("\\r?\\n")) {
                if (line.trim().matches("\\d+")) return "Volume set to " + line.trim() + "%.";
            }
        }
        return deltaPct > 0 ? "Volume turned up." : "Volume turned down.";
    }

    public static String setMute(boolean mute) {
        if (!AppState.isWin()) return "Mute control is only supported on Windows.";
        String script = "Add-Type -TypeDefinition @\"\n" + AUDIO_CSHARP + "\"@\n[ProtonAudio]::SetMute(" + (mute ? "$true" : "$false") + "); 'OK'";
        String out = runPowerShell(script, 6);
        if (out != null && out.contains("OK")) {
            return mute ? "Audio muted." : "Audio unmuted.";
        }
        try {
            Robot r = new Robot();
            r.keyPress(0xAD);
            r.keyRelease(0xAD);
        } catch (Throwable ignored) {}
        return mute ? "Audio muted." : "Audio unmuted.";
    }

    public static String lockPc() {
        try {
            if (AppState.isWin()) Runtime.getRuntime().exec(new String[]{"rundll32.exe", "user32.dll,LockWorkStation"});
            else if (AppState.isMac()) Runtime.getRuntime().exec(new String[]{"pmset", "displaysleepnow"});
            else Runtime.getRuntime().exec(new String[]{"loginctl", "lock-session"});
            return "Locking your PC now.";
        } catch (Throwable t) {
            return "Couldn't lock the PC right now.";
        }
    }

    public static String sleepPc() {
        try {
            if (AppState.isWin()) {
                Runtime.getRuntime().exec(new String[]{"rundll32.exe", "powrprof.dll,SetSuspendState", "0,1,0"});
                return "Putting your PC to sleep.";
            }
            return "Sleep command is only wired for Windows.";
        } catch (Throwable t) {
            return "Couldn't put the PC to sleep.";
        }
    }

    public static String emptyRecycleBin() {
        if (!AppState.isWin()) return "Recycle Bin cleanup is only supported on Windows.";
        runPowerShell("Clear-RecycleBin -Force -ErrorAction SilentlyContinue; 'OK'", 8);
        return "Recycle Bin emptied.";
    }

    public static String runPowerShell(String script, int timeoutSec) {
        try {
            ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile",
                    "-ExecutionPolicy", "Bypass", "-Command", "-");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try (OutputStream o = p.getOutputStream()) {
                o.write(script.getBytes(StandardCharsets.UTF_8));
            }
            if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            return NetKit.readStr(p.getInputStream());
        } catch (Throwable t) {
            return null;
        }
    }
}
