package proton.ai;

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

import javax.swing.*;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import javax.sound.sampled.*;
import java.awt.*;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
public final class UiaScanner {
    public static final Set<String> INTERACTIVE = new HashSet<>(Arrays.asList(
        "Button", "MenuItem", "TabItem", "ListItem", "Hyperlink", "CheckBox", "RadioButton", "ComboBox",
        "SplitButton", "Edit", "Document", "DataItem", "TreeItem", "MenuBar", "Menu"));

    public static final class El {
        public int idx; public String type = "", name = ""; public Rectangle r = new Rectangle();
        public int cx() { return r.x + r.width / 2; }
        public int cy() { return r.y + r.height / 2; }
    }
    public static final class Scan {
        public String proc = "", title = ""; public Rectangle win; public List<El> els = new ArrayList<>();
        public long at = System.currentTimeMillis();
        public ProtonMemory.Fg toFg() {
            ProtonMemory.Fg f = new ProtonMemory.Fg();
            f.proc = proc; f.title = title; f.rect = win;
            return f;
        }
    }
    public static final class Cand { public El e; public double score; }

    private static volatile Scan cache;
    private static final Map<String, Long> poorUntil = new HashMap<>();

    public static boolean isPoor(String key) {
        if (key == null) return false;
        synchronized (poorUntil) {
            Long t = poorUntil.get(key);
            return t != null && t > System.currentTimeMillis();
        }
    }
    public static void markPoor(String key) {
        if (key == null || key.isEmpty()) return;
        synchronized (poorUntil) { poorUntil.put(key, System.currentTimeMillis() + 600000L); }
    }
    public static void invalidate() { cache = null; }

    public static synchronized Scan scan(long maxAgeMs) {
        if (!Brain.isWin()) return null;
        Scan c = cache;
        if (c != null && System.currentTimeMillis() - c.at <= maxAgeMs) return c;
        Scan sc = run();
        cache = sc;
        return sc;
    }

    private static Scan run() {
        try {
            UiaBridge.UiaSnapshot snap = UiaBridge.scanActiveWindow();
            if (snap != null) {
                Scan s = new Scan();
                s.proc = snap.proc;
                s.title = snap.title;
                s.win = (snap.winBounds != null && snap.winBounds.width >= 120 && snap.winBounds.height >= 40)
                        ? new Rectangle(snap.winBounds) : null;
                for (UiaBridge.UiaElement ue : snap.elements) {
                    El e = new El();
                    e.idx = s.els.size();
                    e.type = ue.type;
                    e.name = ue.name;
                    e.r = new Rectangle(ue.bounds);
                    s.els.add(e);
                }
                if (s.els.size() < 8) markPoor(ProtonMemory.keyFor(s.proc, s.title));
                return s;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Scan runLegacyCold() {
        try {
            String script = String.join("\n",
                "$ErrorActionPreference='SilentlyContinue'",
                "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8",
                "Add-Type -AssemblyName UIAutomationClient",
                "Add-Type -AssemblyName UIAutomationTypes",
                "Add-Type -AssemblyName System.Windows.Forms",
                "Add-Type @\"",
                "using System;",
                "using System.Runtime.InteropServices;",
                "public class UFG {",
                "  [DllImport(\"user32.dll\")] public static extern IntPtr GetForegroundWindow();",
                "  [DllImport(\"user32.dll\")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);",
                "}",
                "\"@",
                "$AE = [System.Windows.Automation.AutomationElement]",
                "$scr = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds",
                "Write-Output (\"SCR|\" + $scr.Width + \"|\" + $scr.Height)",
                "$h = [UFG]::GetForegroundWindow()",
                "$procId = [uint32]0",
                "[void][UFG]::GetWindowThreadProcessId($h, [ref]$procId)",
                "$pn = (Get-Process -Id $procId).ProcessName",
                "$root = $AE::FromHandle($h)",
                "if ($root -eq $null) { exit }",
                "$rr = $root.Current.BoundingRectangle",
                "Write-Output (\"WIN|\" + $pn + \"|\" + ($root.Current.Name -replace '[\\r\\n|]',' ') + \"|\" + [int]$rr.Left + \"|\" + [int]$rr.Top + \"|\" + [int]$rr.Right + \"|\" + [int]$rr.Bottom)",
                "$cr = New-Object System.Windows.Automation.CacheRequest",
                "$cr.Add($AE::NameProperty)",
                "$cr.Add($AE::BoundingRectangleProperty)",
                "$cr.Add($AE::ControlTypeProperty)",
                "$cr.TreeScope = [System.Windows.Automation.TreeScope]::Element",
                "$cond = New-Object System.Windows.Automation.PropertyCondition($AE::IsOffscreenProperty, $false)",
                "$scope = $cr.Activate()",
                "$all = $root.FindAll([System.Windows.Automation.TreeScope]::Descendants, $cond)",
                "$n = 0",
                "foreach ($e in $all) {",
                "  $c = $e.Cached",
                "  $nm = $c.Name",
                "  if ([string]::IsNullOrWhiteSpace($nm)) { continue }",
                "  $b = $c.BoundingRectangle",
                "  if ($b.IsEmpty -or $b.Width -lt 4 -or $b.Height -lt 4) { continue }",
                "  $t = $c.ControlType.ProgrammaticName.Replace('ControlType.','')",
                "  Write-Output (\"EL|\" + $t + \"|\" + ($nm -replace '[\\r\\n|]',' ') + \"|\" + [int]$b.Left + \"|\" + [int]$b.Top + \"|\" + [int]$b.Right + \"|\" + [int]$b.Bottom)",
                "  $n++",
                "  if ($n -ge 800) { break }",
                "}",
                "$scope.Dispose()");
            ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", "-");
            pb.redirectErrorStream(true);
            final Process p = pb.start();
            try (OutputStream os = p.getOutputStream()) { os.write(script.getBytes(StandardCharsets.UTF_8)); }
            Thread wd = new Thread(() -> {
                try { if (!p.waitFor(18, TimeUnit.SECONDS)) p.destroyForcibly(); } catch (Exception ignored) {}
            });
            wd.setDaemon(true);
            wd.start();
            String out = Brain.readStr(p.getInputStream());

            double scale = 1.0;
            Scan s = new Scan();
            boolean gotWin = false;
            for (String line : out.split("\\r?\\n")) {
                try {
                    if (line.startsWith("SCR|")) {
                        String[] a = line.split("\\|");
                        double pw = Double.parseDouble(a[1].trim());
                        if (pw > 100) {
                            Rectangle jb = GraphicsEnvironment.getLocalGraphicsEnvironment()
                                    .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
                            scale = jb.width / pw;
                            if (Math.abs(scale - 1.0) < 0.03) scale = 1.0;
                        }
                    } else if (line.startsWith("WIN|")) {
                        String[] a = line.split("\\|", 7);
                        s.proc = a[1].trim();
                        s.title = a[2].trim();
                        s.win = rect(a, 3, scale);
                        gotWin = true;
                    } else if (line.startsWith("EL|")) {
                        String[] a = line.split("\\|", 7);
                        El e = new El();
                        e.type = a[1].trim();
                        e.name = a[2].trim();
                        e.r = rect(a, 3, scale);
                        e.idx = s.els.size();
                        s.els.add(e);
                    }
                } catch (Throwable ignored) {}
            }
            if (!gotWin) return null;
            if (s.win == null || s.win.width < 120 || s.win.height < 40) s.win = null;
            if (s.els.size() < 8) markPoor(ProtonMemory.keyFor(s.proc, s.title));
            return s;
        } catch (Throwable t) { return null; }
    }

    private static Rectangle rect(String[] a, int at, double scale) {
        int l = (int) Math.round(Integer.parseInt(a[at].trim()) * scale);
        int t = (int) Math.round(Integer.parseInt(a[at + 1].trim()) * scale);
        int r = (int) Math.round(Integer.parseInt(a[at + 2].trim()) * scale);
        int b = (int) Math.round(Integer.parseInt(a[at + 3].trim()) * scale);
        return new Rectangle(l, t, Math.max(0, r - l), Math.max(0, b - t));
    }

    /* ------------------------------ matching ------------------------------ */

    public static String norm(String s) {
        return (s == null ? "" : s).toLowerCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N} ]", " ").replaceAll("\\s+", " ").trim();
    }

    public static Set<String> toks(String n) {
        Set<String> out = new HashSet<>();
        for (String t : n.split(" ")) if (t.length() >= 2 && !ProtonMemory.STOP.contains(t)) out.add(t);
        return out;
    }

    /** The words that actually name the target: the quoted text, else the description minus context words. */
    public static String core(String desc) {
        if (desc == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("['\"]([^'\"]{2,60})['\"]").matcher(desc);
        if (m.find()) return norm(m.group(1));
        String d = desc.toLowerCase(Locale.ROOT);
        d = d.split("\\s+(?:in|on|at|inside|within|from|near|under|above|below|of)\\s+(?:the|a|an|my|this)\\b", 2)[0];
        d = d.replaceAll("^(?:the|a|an)\\s+", "");
        d = d.replaceAll("(?:\\s+(?:button|icon|tab|menu|item|option|link|field|tile|card|template|thumbnail|entry|checkbox|label|box))+$", "");
        return norm(d);
    }

    public static List<Cand> rank(Scan s, String desc, List<int[]> avoid) {
        List<Cand> out = new ArrayList<>();
        String q = core(desc);
        if (s == null || q.isEmpty()) return out;
        Set<String> qt = toks(q);
        String dl = desc.toLowerCase(Locale.ROOT);
        for (El e : s.els) {
            if (avoid != null) {
                boolean skip = false;
                for (int[] a : avoid) if (Math.hypot(e.cx() - a[0], e.cy() - a[1]) < 24) { skip = true; break; }
                if (skip) continue;
            }
            String n = norm(e.name);
            if (n.isEmpty()) continue;
            double sc = 0;
            if (n.equals(q)) sc = 1.0;
            else if (q.length() >= 3 && n.contains(q)) sc = 0.70 + 0.25 * q.length() / (double) n.length();
            else if (n.length() >= 3 && q.contains(n)) sc = 0.62 + 0.25 * n.length() / (double) q.length();
            else {
                Set<String> nt = toks(n);
                if (!qt.isEmpty() && !nt.isEmpty()) {
                    Set<String> in = new HashSet<>(qt); in.retainAll(nt);
                    double a = in.size() / (double) qt.size(), b = in.size() / (double) nt.size();
                    if (a >= 0.5) sc = 0.30 + 0.35 * a * b + 0.15 * a;
                }
            }
            if (sc <= 0) continue;
            if (INTERACTIVE.contains(e.type)) sc += 0.03;
            if (dl.contains("menu") && e.type.equals("MenuItem")) sc += 0.03;
            if (dl.contains("tab") && e.type.equals("TabItem")) sc += 0.03;
            if (dl.contains("button") && e.type.equals("Button")) sc += 0.03;
            Cand c = new Cand(); c.e = e; c.score = Math.min(1.0, sc);
            out.add(c);
        }
        out.sort((x, y) -> Double.compare(y.score, x.score));
        return out;
    }

    /** A candidate that is clearly the one (strong name match, no look-alike elsewhere). */
    public static Cand confident(List<Cand> c) {
        if (c.isEmpty()) return null;
        Cand t = c.get(0);
        if (t.score < 0.85) return null;
        for (int i = 1; i < c.size(); i++) {
            Cand o = c.get(i);
            if (o.score < t.score - 0.06) break;
            if (Math.hypot(o.e.cx() - t.e.cx(), o.e.cy() - t.e.cy()) > 60) return null;
        }
        return t;
    }
}
