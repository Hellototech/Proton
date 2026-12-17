package proton.automation;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import proton.automation.HumanCursor.ScreenCoords;
import proton.core.AppState;
import proton.core.PrivacyShield;

public final class UiaOcrBridge {
    public static final class VisibleWindow extends PrivacyShield.VisibleWindow {
        public final int pid;
        public final Rectangle physicalBounds; // Raw physical bounds

        public VisibleWindow(int pid, String proc, String title, Rectangle bounds, Rectangle physicalBounds) {
            super(proc, title, bounds);
            this.pid = pid;
            this.physicalBounds = physicalBounds == null ? new Rectangle() : physicalBounds;
        }
    }

    private UiaOcrBridge() {}

    public static List<VisibleWindow> listVisibleWindows() {
        return UiaBridge.listVisibleWindows();
    }

    public static boolean invokeControl(String tagOrId) {
        return UiaBridge.invokeElement(tagOrId);
    }

    public static boolean setControlValue(String tagOrId, String text) {
        return UiaBridge.setValueElement(tagOrId, text);
    }

    public static int countWindowElements(UiaBridge.UiaSnapshot snap) {
        if (snap == null || snap.elements == null) return 0;
        int n = 0;
        for (UiaBridge.UiaElement e : snap.elements) {
            if (e != null && !e.isTaskbar) n++;
        }
        return n;
    }

    public static ScreenMap buildScreenMap(UiaBridge.UiaSnapshot snap, BufferedImage captureImg, Rectangle captureBounds) {
        List<ScreenMap.OcrBox> ocr = (captureImg != null && countWindowElements(snap) < 8)
                ? UiaBridge.runWinRtOcr(captureImg, captureBounds)
                : Collections.emptyList();
        return ScreenMap.from(snap, ocr);
    }

    public static ScreenMap enrichWithOcr(ScreenMap existing, BufferedImage captureImg, Rectangle captureBounds) {
        if (captureImg == null) return existing;
        if (existing != null) {
            for (ScreenMap.ScreenElement el : existing.elements) {
                if (el != null && el.fromOcr) return existing;
            }
        }
        List<ScreenMap.OcrBox> ocr = UiaBridge.runWinRtOcr(captureImg, captureBounds);
        if (ocr == null || ocr.isEmpty()) return existing;
        return ScreenMap.from(existing != null ? existing.uia : null, ocr);
    }

    public static ScreenMap scanMerged(BufferedImage optionalCaptureImg, Rectangle optionalBounds) {
        UiaBridge.UiaSnapshot snap = UiaBridge.scanActiveWindow();
        List<ScreenMap.OcrBox> ocr = optionalCaptureImg != null
                ? UiaBridge.runWinRtOcr(optionalCaptureImg, optionalBounds)
                : Collections.emptyList();
        return ScreenMap.from(snap, ocr);
    }

    public static final class ScreenMap {
        public static final class OcrBox {
            public final String text;
            public final Rectangle bounds; // Logical screen bounds
            public OcrBox(String text, Rectangle bounds) {
                this.text = text == null ? "" : text;
                this.bounds = bounds == null ? new Rectangle() : bounds;
            }
        }

        public static final class ScreenElement {
            public final String label;
            public final String type;
            public final Rectangle bounds; // Logical screen bounds
            public final int cx, cy;
            public final boolean fromOcr;
            public final boolean fromTaskbar;
            public ScreenElement(String label, String type, Rectangle bounds, boolean fromOcr, boolean fromTaskbar) {
                this.label = label == null ? "" : label;
                this.type = type == null ? "" : type;
                this.bounds = bounds == null ? new Rectangle() : bounds;
                this.cx = this.bounds.x + this.bounds.width / 2;
                this.cy = this.bounds.y + this.bounds.height / 2;
                this.fromOcr = fromOcr;
                this.fromTaskbar = fromTaskbar;
            }
        }

        public final UiaBridge.UiaSnapshot uia;
        public final List<ScreenElement> elements = new ArrayList<>();

        private ScreenMap(UiaBridge.UiaSnapshot uia) {
            this.uia = uia;
        }

        public static ScreenMap from(UiaBridge.UiaSnapshot snap, List<OcrBox> ocrBoxes) {
            ScreenMap map = new ScreenMap(snap);
            if (snap != null && snap.elements != null) {
                for (UiaBridge.UiaElement e : snap.elements) {
                    if (e == null || e.bounds == null) continue;
                    map.elements.add(new ScreenElement(e.name, e.type, e.bounds, false, e.isTaskbar));
                }
            }
            if (ocrBoxes != null) {
                for (OcrBox ob : ocrBoxes) {
                    if (ob == null || ob.bounds == null || ob.text.isEmpty()) continue;
                    map.elements.add(new ScreenElement(ob.text, "OcrText", ob.bounds, true, false));
                }
            }
            return map;
        }
    }

    public static final class UiaBridge {
        public static final Set<String> ACTIONABLE_TYPES = new HashSet<>(Arrays.asList(
            "Button", "Edit", "Document", "TabItem", "MenuItem", "ListItem",
            "Hyperlink", "CheckBox", "ComboBox", "SplitButton", "RadioButton",
            "TreeItem", "DataItem", "MenuBar", "Menu", "Slider"));

        public static final class UiaElement {
            public int id;
            public String tag = "";            // "1".."80" (window) or "T1".."T45" (taskbar)
            public boolean isTaskbar;
            public String type = "";
            public String name = "";
            public int cx, cy;                 // Logical screen coordinates ready for Robot
            public int physCx, physCy;         // Raw UIA physical coordinates
            public Rectangle bounds = new Rectangle();          // Logical screen bounds
            public Rectangle physicalBounds = new Rectangle();  // Raw UIA physical bounds
        }

        public static final class UiaSnapshot {
            public String proc = "";
            public String title = "";
            public Rectangle winBounds;         // Logical window bounds
            public Rectangle winPhysicalBounds; // Physical UIA window bounds
            public Rectangle taskbarBounds;     // Logical Windows Taskbar bounds
            public int primaryPhysW, primaryPhysH;
            public double scaleX = 1.0, scaleY = 1.0;
            public List<UiaElement> elements = new ArrayList<>();
            public Map<Integer, UiaElement> byId = new ConcurrentHashMap<>();
            public Map<String, UiaElement> byTag = new ConcurrentHashMap<>();
            public long scanMs;
            public long capturedAt = System.currentTimeMillis();
            public boolean shieldBlocked = false;
            public String shieldReason = "";

            public String toCompactText(int maxElements) {
                if (elements.isEmpty()) return "";
                StringBuilder sb = new StringBuilder();
                int limit = Math.min(maxElements <= 0 ? 110 : maxElements, elements.size());
                for (int i = 0; i < limit; i++) {
                    UiaElement e = elements.get(i);
                    String nm = e.name == null ? "" : e.name.trim();
                    if (nm.length() > 64) nm = nm.substring(0, 61) + "...";
                    String tg = (e.tag != null && !e.tag.isEmpty()) ? e.tag : String.valueOf(e.id);
                    sb.append('[').append(tg).append("] ");
                    if (e.isTaskbar) sb.append("(Taskbar) ");
                    sb.append(e.type).append(" \"").append(nm.replace('"', '\'')).append("\" (")
                      .append(e.cx).append(',').append(e.cy).append(")\n");
                }
                return sb.toString();
            }
        }

        private static final Object LOCK = new Object();
        private static volatile Process proc;
        private static BufferedWriter writer;
        private static BufferedReader reader;
        private static volatile boolean warmingUp = false;
        private static volatile UiaSnapshot latestSnapshot;
        private static final ConcurrentHashMap<Integer, UiaElement> idCache =
                new ConcurrentHashMap<>();
        private static final ConcurrentHashMap<String, UiaElement> tagCache =
                new ConcurrentHashMap<>();
        private static volatile boolean hookAdded = false;

        static {
            try {
                if (!hookAdded) {
                    hookAdded = true;
                    Runtime.getRuntime().addShutdownHook(new Thread(UiaBridge::stop, "proton-uia-shutdown"));
                }
            } catch (Throwable ignored) {}
        }

        private UiaBridge() {}

        private static String buildDaemonPsScript(long parentPid) {
            return String.join("\n",
                "$ErrorActionPreference = 'SilentlyContinue'",
                "[Console]::InputEncoding  = [System.Text.Encoding]::UTF8",
                "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8",
                "$parentPid = " + parentPid,
                "Add-Type -AssemblyName UIAutomationClient",
                "Add-Type -AssemblyName UIAutomationTypes",
                "Add-Type -AssemblyName WindowsBase",
                "Add-Type -AssemblyName System.Windows.Forms",
                "Add-Type -AssemblyName System.Drawing",
                "$refs = @('UIAutomationClient','UIAutomationTypes','WindowsBase','System.Windows.Forms','System.Drawing') | ForEach-Object { $an = $_; ([AppDomain]::CurrentDomain.GetAssemblies() | Where-Object { $_.GetName().Name -eq $an } | Select-Object -First 1).Location } | Where-Object { $_ }",
                "$cs = @\"",
                "using System;",
                "using System.Collections.Generic;",
                "using System.Diagnostics;",
                "using System.Runtime.InteropServices;",
                "using System.Text;",
                "using System.Windows;",
                "using System.Windows.Automation;",
                "public static class ProtonUiaDaemon {",
                "  [StructLayout(LayoutKind.Sequential)] public struct RECT { public int L, T, R, B; }",
                "  public delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);",
                "  [DllImport(\"user32.dll\")] public static extern IntPtr GetForegroundWindow();",
                "  [DllImport(\"user32.dll\", CharSet=CharSet.Auto)] public static extern IntPtr FindWindow(string lpClassName, string lpWindowName);",
                "  [DllImport(\"user32.dll\")] public static extern bool GetWindowRect(IntPtr h, out RECT r);",
                "  [DllImport(\"user32.dll\")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);",
                "  [DllImport(\"user32.dll\")] public static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);",
                "  [DllImport(\"user32.dll\")] public static extern bool IsWindowVisible(IntPtr hWnd);",
                "  [DllImport(\"user32.dll\")] public static extern bool IsIconic(IntPtr hWnd);",
                "  [DllImport(\"user32.dll\", CharSet=CharSet.Unicode)] public static extern int GetWindowText(IntPtr hWnd, StringBuilder text, int count);",
                "  [DllImport(\"dwmapi.dll\")] public static extern int DwmGetWindowAttribute(IntPtr hwnd, int attr, out int val, int size);",
                "  static readonly Dictionary<string, AutomationElement> ElMap = new Dictionary<string, AutomationElement>(StringComparer.OrdinalIgnoreCase);",
                "  static readonly HashSet<string> Allowed = new HashSet<string>(StringComparer.Ordinal) {",
                "    \"Button\",\"Edit\",\"Document\",\"TabItem\",\"MenuItem\",\"ListItem\",",
                "    \"Hyperlink\",\"CheckBox\",\"ComboBox\",\"SplitButton\",\"RadioButton\",",
                "    \"TreeItem\",\"DataItem\",\"MenuBar\",\"Menu\",\"Slider\"",
                "  };",
                "  static string Clean(string s) {",
                "    if (string.IsNullOrEmpty(s)) return \"\";",
                "    return s.Replace(\"\\r\",\" \").Replace(\"\\n\",\" \").Replace(\"|\",\" \").Trim();",
                "  }",
                "  static void CollectTree(AutomationElement root, string tagPrefix, int cap, StringBuilder sb) {",
                "    if (root == null) return;",
                "    var cr = new CacheRequest();",
                "    cr.Add(AutomationElement.NameProperty);",
                "    cr.Add(AutomationElement.BoundingRectangleProperty);",
                "    cr.Add(AutomationElement.ControlTypeProperty);",
                "    cr.Add(AutomationElement.IsOffscreenProperty);",
                "    cr.Add(AutomationElement.IsKeyboardFocusableProperty);",
                "    cr.TreeScope = TreeScope.Element;",
                "    var cond = new PropertyCondition(AutomationElement.IsOffscreenProperty, false);",
                "    using (cr.Activate()) {",
                "      var all = root.FindAll(TreeScope.Descendants, cond);",
                "      int id = 0;",
                "      for (int i = 0; i < all.Count && id < cap; i++) {",
                "        var el = all[i];",
                "        var cur = el.Cached;",
                "        if (cur.ControlType == null) continue;",
                "        string tp = cur.ControlType.ProgrammaticName.Replace(\"ControlType.\", \"\");",
                "        if (!Allowed.Contains(tp) && !(tagPrefix == \"T\" && cur.IsKeyboardFocusable)) continue;",
                "        var b = cur.BoundingRectangle;",
                "        if (b.IsEmpty || double.IsNaN(b.Left) || double.IsInfinity(b.Left)) continue;",
                "        int w = (int)Math.Round(b.Width), ht = (int)Math.Round(b.Height);",
                "        if (w < 4 || ht < 4) continue;",
                "        string nm = Clean(cur.Name);",
                "        if (nm.Length == 0) {",
                "          if (tp == \"Edit\") nm = \"Input\";",
                "          else if (tp == \"Document\") nm = \"Document\";",
                "          else continue;",
                "        }",
                "        int x = (int)Math.Round(b.Left), y = (int)Math.Round(b.Top);",
                "        int cx = x + w / 2, cy = y + ht / 2;",
                "        if (cx < -100 || cy < -100) continue;",
                "        id++;",
                "        string tg = tagPrefix + id;",
                "        ElMap[tg] = el;",
                "        ElMap[\"[\" + tg + \"]\"] = el;",
                "        sb.Append('[').Append(tg).Append(\"]|\").Append(tp).Append('|').Append(nm).Append('|')",
                "          .Append(cx).Append(',').Append(cy).Append('|')",
                "          .Append(x).Append(',').Append(y).Append(',').Append(w).Append(',').Append(ht).Append('\\n');",
                "      }",
                "    }",
                "  }",
                "  public static string InvokeByTag(string tag) {",
                "    try {",
                "      AutomationElement el;",
                "      if (string.IsNullOrEmpty(tag) || !ElMap.TryGetValue(tag.Trim(), out el) || el == null) return \"NO_ELEMENT|missing\\nEND\\n\";",
                "      object pat;",
                "      if (el.TryGetCurrentPattern(InvokePattern.Pattern, out pat)) { ((InvokePattern)pat).Invoke(); return \"OK|InvokePattern\\nEND\\n\"; }",
                "      if (el.TryGetCurrentPattern(TogglePattern.Pattern, out pat)) { ((TogglePattern)pat).Toggle(); return \"OK|TogglePattern\\nEND\\n\"; }",
                "      if (el.TryGetCurrentPattern(SelectionItemPattern.Pattern, out pat)) { ((SelectionItemPattern)pat).Select(); return \"OK|SelectionItemPattern\\nEND\\n\"; }",
                "      if (el.TryGetCurrentPattern(ExpandCollapsePattern.Pattern, out pat)) {",
                "        var ep = (ExpandCollapsePattern)pat;",
                "        if (ep.Current.ExpandCollapseState == ExpandCollapseState.Expanded) ep.Collapse(); else ep.Expand();",
                "        return \"OK|ExpandCollapsePattern\\nEND\\n\";",
                "      }",
                "      return \"NO_PATTERN|unsupported\\nEND\\n\";",
                "    } catch (Exception ex) { return \"NO_PATTERN|\" + Clean(ex.Message) + \"\\nEND\\n\"; }",
                "  }",
                "  public static string SetValueByTag(string tag, string b64) {",
                "    try {",
                "      AutomationElement el;",
                "      if (string.IsNullOrEmpty(tag) || !ElMap.TryGetValue(tag.Trim(), out el) || el == null) return \"NO_ELEMENT|missing\\nEND\\n\";",
                "      string txt = string.IsNullOrEmpty(b64) ? \"\" : Encoding.UTF8.GetString(Convert.FromBase64String(b64.Trim()));",
                "      object pat;",
                "      if (el.TryGetCurrentPattern(ValuePattern.Pattern, out pat)) {",
                "        ((ValuePattern)pat).SetValue(txt);",
                "        return \"OK|ValuePattern\\nEND\\n\";",
                "      }",
                "      return \"NO_PATTERN|unsupported\\nEND\\n\";",
                "    } catch (Exception ex) { return \"NO_PATTERN|\" + Clean(ex.Message) + \"\\nEND\\n\"; }",
                "  }",
                "  public static string ListWindows() {",
                "    var sb = new StringBuilder(2048);",
                "    try {",
                "      var scr = System.Windows.Forms.Screen.PrimaryScreen.Bounds;",
                "      sb.Append(\"SCR|\").Append(scr.Width).Append('|').Append(scr.Height).Append('\\n');",
                "      EnumWindows((h, lp) => {",
                "        if (!IsWindowVisible(h) || IsIconic(h)) return true;",
                "        int cloaked = 0;",
                "        try { if (DwmGetWindowAttribute(h, 14, out cloaked, 4) == 0 && cloaked != 0) return true; } catch {}",
                "        RECT r; if (!GetWindowRect(h, out r)) return true;",
                "        int w = r.R - r.L, ht = r.B - r.T;",
                "        if (w < 40 || ht < 30) return true;",
                "        var tsb = new StringBuilder(256); GetWindowText(h, tsb, 256);",
                "        string title = Clean(tsb.ToString());",
                "        uint pid = 0; GetWindowThreadProcessId(h, out pid);",
                "        string pn = \"\"; try { if (pid > 0) pn = Process.GetProcessById((int)pid).ProcessName; } catch {}",
                "        if (title.Length == 0 && pn.Length == 0) return true;",
                "        sb.Append(\"WITEM|\").Append(pid).Append('|').Append(Clean(pn)).Append('|').Append(title).Append('|')",
                "          .Append(r.L).Append(',').Append(r.T).Append(',').Append(w).Append(',').Append(ht).Append('\\n');",
                "        return true;",
                "      }, IntPtr.Zero);",
                "    } catch {}",
                "    sb.Append(\"END\\n\");",
                "    return sb.ToString();",
                "  }",
                "  public static string ScanActive() {",
                "    ElMap.Clear();",
                "    var sb = new StringBuilder(6144);",
                "    try {",
                "      var scr = System.Windows.Forms.Screen.PrimaryScreen.Bounds;",
                "      sb.Append(\"SCR|\").Append(scr.Width).Append('|').Append(scr.Height).Append('\\n');",
                "      IntPtr tray = FindWindow(\"Shell_TrayWnd\", null);",
                "      try {",
                "        IntPtr h = GetForegroundWindow();",
                "        if (h != IntPtr.Zero) {",
                "          uint pid = 0;",
                "          GetWindowThreadProcessId(h, out pid);",
                "          string pn = \"\";",
                "          try { if (pid > 0) pn = Process.GetProcessById((int)pid).ProcessName; } catch {}",
                "          AutomationElement root = null;",
                "          try { root = AutomationElement.FromHandle(h); } catch {}",
                "          if (root != null) {",
                "            var rr = root.Current.BoundingRectangle;",
                "            int wl = double.IsNaN(rr.Left) || double.IsInfinity(rr.Left) ? 0 : (int)Math.Round(rr.Left);",
                "            int wt = double.IsNaN(rr.Top)  || double.IsInfinity(rr.Top)  ? 0 : (int)Math.Round(rr.Top);",
                "            int ww = double.IsNaN(rr.Width)|| double.IsInfinity(rr.Width)? 0 : Math.Max(0, (int)Math.Round(rr.Width));",
                "            int wh = double.IsNaN(rr.Height)||double.IsInfinity(rr.Height)?0 : Math.Max(0, (int)Math.Round(rr.Height));",
                "            string title = Clean(root.Current.Name);",
                "            sb.Append(\"WIN|\").Append(Clean(pn)).Append('|').Append(title).Append('|')",
                "              .Append(wl).Append(',').Append(wt).Append(',').Append(ww).Append(',').Append(wh).Append('\\n');",
                "            if (h != tray) { try { CollectTree(root, \"\", 80, sb); } catch {} }",
                "          }",
                "        }",
                "      } catch {}",
                "      if (tray != IntPtr.Zero) {",
                "        RECT trw; int tl = 0, tt = 0, tw = 0, th = 0;",
                "        try { if (GetWindowRect(tray, out trw)) { tl = trw.L; tt = trw.T; tw = Math.Max(0, trw.R - trw.L); th = Math.Max(0, trw.B - trw.T); } } catch {}",
                "        AutomationElement trayRoot = null;",
                "        try { trayRoot = AutomationElement.FromHandle(tray); } catch {}",
                "        if (trayRoot != null) {",
                "          try {",
                "            var tr = trayRoot.Current.BoundingRectangle;",
                "            if (!double.IsNaN(tr.Width) && tr.Width > 0) { tl = (int)Math.Round(tr.Left); tt = (int)Math.Round(tr.Top); tw = Math.Max(0, (int)Math.Round(tr.Width)); th = Math.Max(0, (int)Math.Round(tr.Height)); }",
                "          } catch {}",
                "          if (tw > 0 && th > 0) sb.Append(\"TRAY|\").Append(tl).Append(',').Append(tt).Append(',').Append(tw).Append(',').Append(th).Append('\\n');",
                "          try { CollectTree(trayRoot, \"T\", 45, sb); } catch {}",
                "        } else if (tw > 0 && th > 0) {",
                "          sb.Append(\"TRAY|\").Append(tl).Append(',').Append(tt).Append(',').Append(tw).Append(',').Append(th).Append('\\n');",
                "        }",
                "      }",
                "    } catch {}",
                "    sb.Append(\"END\\n\");",
                "    return sb.ToString();",
                "  }",
                "}",
                "\"@",
                "Add-Type -TypeDefinition $cs -ReferencedAssemblies $refs -ErrorAction Stop",
                "Write-Output 'READY'",
                "[Console]::Out.Flush()",
                "while ($true) {",
                "  $line = [Console]::In.ReadLine()",
                "  if ($line -eq $null) { break }",
                "  $cmd = $line.Trim().ToUpperInvariant()",
                "  if ($cmd -eq 'QUIT' -or $cmd -eq 'EXIT') { break }",
                "  try { if ($parentPid -gt 0 -and -not (Get-Process -Id $parentPid -ErrorAction SilentlyContinue)) { break } } catch {}",
                "  if ($cmd -eq 'PING') {",
                "    Write-Output 'PONG'",
                "    Write-Output 'END'",
                "    [Console]::Out.Flush()",
                "    continue",
                "  }",
                "  if ($cmd -eq 'SCAN' -or $cmd -eq 'SCAN_ACTIVE') {",
                "    $res = [ProtonUiaDaemon]::ScanActive()",
                "    [Console]::Out.Write($res)",
                "    [Console]::Out.Flush()",
                "  }",
                "  elseif ($cmd -eq 'LIST_WINDOWS') {",
                "    $res = [ProtonUiaDaemon]::ListWindows()",
                "    [Console]::Out.Write($res)",
                "    [Console]::Out.Flush()",
                "  }",
                "  elseif ($cmd.StartsWith('INVOKE ')) {",
                "    $tg = $line.Trim().Substring(7).Trim()",
                "    $res = [ProtonUiaDaemon]::InvokeByTag($tg)",
                "    [Console]::Out.Write($res)",
                "    [Console]::Out.Flush()",
                "  }",
                "  elseif ($cmd.StartsWith('SETVALUE ')) {",
                "    $rest = $line.Trim().Substring(9).Trim()",
                "    $sp = $rest.IndexOf(' ')",
                "    if ($sp -gt 0) {",
                "      $tg = $rest.Substring(0, $sp).Trim()",
                "      $b64 = $rest.Substring($sp + 1).Trim()",
                "      $res = [ProtonUiaDaemon]::SetValueByTag($tg, $b64)",
                "    } else {",
                "      $res = \"NO_ELEMENT|bad_args`nEND`n\"",
                "    }",
                "    [Console]::Out.Write($res)",
                "    [Console]::Out.Flush()",
                "  }",
                "  elseif ($cmd.StartsWith('OCR ')) {",
                "    try {",
                "      $imgPath = $line.Trim().Substring(4).Trim().Trim('\"')",
                "      if (-not (Test-Path -LiteralPath $imgPath)) {",
                "        Write-Output 'OCR_UNAVAILABLE'",
                "      } else {",
                "        Add-Type -AssemblyName System.Runtime.WindowsRuntime | Out-Null",
                "        $asTaskGeneric = ([System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1' })[0]",
                "        Function Await($WinRtTask, $ResultType) { $netTask = $asTaskGeneric.MakeGenericMethod($ResultType).Invoke($null, @($WinRtTask)); $netTask.Wait(-1) | Out-Null; $netTask.Result }",
                "        $null = [Windows.Storage.StorageFile, Windows.Storage, ContentType=WindowsRuntime]",
                "        $null = [Windows.Graphics.Imaging.BitmapDecoder, Windows.Graphics.Imaging, ContentType=WindowsRuntime]",
                "        $null = [Windows.Media.Ocr.OcrEngine, Windows.Foundation, ContentType=WindowsRuntime]",
                "        $engine = [Windows.Media.Ocr.OcrEngine]::TryCreateFromUserProfileLanguages()",
                "        if ($engine -eq $null) {",
                "          Write-Output 'OCR_UNAVAILABLE'",
                "        } else {",
                "          $file = Await ([Windows.Storage.StorageFile]::GetFileFromPathAsync($imgPath)) ([Windows.Storage.StorageFile])",
                "          $stream = Await ($file.OpenAsync([Windows.Storage.FileAccessMode]::Read)) ([Windows.Storage.Streams.IRandomAccessStream])",
                "          $dec = Await ([Windows.Graphics.Imaging.BitmapDecoder]::CreateAsync($stream)) ([Windows.Graphics.Imaging.BitmapDecoder])",
                "          $bmp = Await ($dec.GetSoftwareBitmapAsync()) ([Windows.Graphics.Imaging.SoftwareBitmap])",
                "          $ocrRes = Await ($engine.RecognizeAsync($bmp)) ([Windows.Media.Ocr.OcrResult])",
                "          $sb = New-Object System.Text.StringBuilder",
                "          foreach ($ln in $ocrRes.Lines) {",
                "            foreach ($wd in $ln.Words) {",
                "              $r = $wd.BoundingRect",
                "              $txt = ($wd.Text -replace '[\\r\\n\\|]', ' ').Trim()",
                "              if ($txt.Length -gt 0 -and $r.Width -ge 3 -and $r.Height -ge 3) {",
                "                $x = [int][Math]::Round($r.X); $y = [int][Math]::Round($r.Y); $w = [int][Math]::Round($r.Width); $ht = [int][Math]::Round($r.Height)",
                "                $cx = $x + [int]($w / 2); $cy = $y + [int]($ht / 2)",
                "                [void]$sb.Append('OCR|').Append($txt).Append('|').Append($cx).Append(',').Append($cy).Append('|').Append($x).Append(',').Append($y).Append(',').Append($w).Append(',').Append($ht).Append(\"`n\")",
                "              }",
                "            }",
                "          }",
                "          try { if ($bmp -ne $null) { $bmp.Dispose() } } catch {}",
                "          try { if ($stream -ne $null) { $stream.Dispose() } } catch {}",
                "          [Console]::Out.Write($sb.ToString())",
                "        }",
                "      }",
                "    } catch {",
                "      Write-Output 'OCR_UNAVAILABLE'",
                "    }",
                "    Write-Output 'END'",
                "    [Console]::Out.Flush()",
                "  }",
                "}"
            );
        }

        private static boolean isDaemonAliveLocked() {
            return proc != null && proc.isAlive() && writer != null && reader != null;
        }

        private static boolean ensureStartedLocked() {
            if (!AppState.isWin()) return false;
            if (isDaemonAliveLocked()) return true;
            stopLocked();
            try {
                long pid = 0L;
                try { pid = ProcessHandle.current().pid(); } catch (Throwable ignored) {}
                String psScript = buildDaemonPsScript(pid);
                String enc = Base64.getEncoder().encodeToString(psScript.getBytes(StandardCharsets.UTF_16LE));
                ProcessBuilder pb = new ProcessBuilder(
                    "powershell", "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden",
                    "-ExecutionPolicy", "Bypass", "-EncodedCommand", enc);
                pb.redirectErrorStream(true);
                Process p = pb.start();
                BufferedWriter w = new BufferedWriter(new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8));
                BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
                long deadline = System.currentTimeMillis() + 16000L;
                while (System.currentTimeMillis() < deadline && (p.isAlive() || r.ready())) {
                    if (r.ready()) {
                        String line = r.readLine();
                        if (line == null) break;
                        if ("READY".equals(line.trim())) {
                            proc = p;
                            writer = w;
                            reader = r;
                            return true;
                        }
                    } else {
                        Thread.sleep(20);
                    }
                }
                try { p.destroyForcibly(); } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}
            return false;
        }

        public static void warmUpAsync() {
            if (!AppState.isWin() || isReadyFast() || warmingUp) return;
            warmingUp = true;
            Thread t = new Thread(() -> {
                try { synchronized (LOCK) { ensureStartedLocked(); } }
                finally { warmingUp = false; }
            }, "proton-uia-warmup");
            t.setDaemon(true);
            t.start();
        }

        public static boolean isReadyFast() {
            Process p = proc;
            return p != null && p.isAlive() && writer != null && reader != null;
        }

        public static boolean isAliveForTest() {
            synchronized (LOCK) { return isDaemonAliveLocked(); }
        }

        public static void killForTestCrashRecovery() {
            synchronized (LOCK) {
                if (proc != null) {
                    try { proc.descendants().forEach(ProcessHandle::destroyForcibly); } catch (Throwable ignored) {}
                    try { proc.destroyForcibly(); } catch (Throwable ignored) {}
                }
            }
        }

        private static void stopLocked() {
            Process p = proc;
            BufferedWriter w = writer;
            BufferedReader r = reader;
            proc = null;
            writer = null;
            reader = null;
            if (w != null) {
                try { w.write("QUIT\n"); w.flush(); w.close(); } catch (Throwable ignored) {}
            }
            if (r != null) {
                try { r.close(); } catch (Throwable ignored) {}
            }
            if (p != null) {
                try { p.waitFor(250, TimeUnit.MILLISECONDS); } catch (Throwable ignored) {}
                try { p.descendants().forEach(ProcessHandle::destroyForcibly); } catch (Throwable ignored) {}
                try { if (p.isAlive()) p.destroyForcibly(); } catch (Throwable ignored) {}
            }
        }

        public static void stop() {
            synchronized (LOCK) { stopLocked(); }
        }

        public static UiaSnapshot scanActiveWindow() {
            if (!AppState.isWin()) return null;
            synchronized (LOCK) {
                for (int attempt = 0; attempt < 2; attempt++) {
                    if (!ensureStartedLocked()) return null;
                    long t0 = System.nanoTime();
                    try {
                        writer.write("SCAN_ACTIVE\n");
                        writer.flush();
                        List<String> lines = new ArrayList<>(96);
                        long deadline = System.currentTimeMillis() + 4500L;
                        boolean gotEnd = false;
                        while (System.currentTimeMillis() < deadline) {
                            if (reader.ready()) {
                                String line = reader.readLine();
                                if (line == null) break;
                                if ("END".equals(line.trim())) { gotEnd = true; break; }
                                lines.add(line);
                            } else {
                                if (!proc.isAlive()) break;
                                Thread.sleep(6);
                            }
                        }
                        if (!gotEnd) {
                            stopLocked();
                            continue; // Auto-respawn once on stalled/dead daemon
                        }
                        long ms = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
                        UiaSnapshot snap = parseProtocolOutput(lines, ms);
                        if (snap != null) {
                            if (PrivacyShield.isExcludedWindow(snap.proc, snap.title)) {
                                snap.shieldBlocked = true;
                                snap.shieldReason = "Privacy Shield active \u2014 " + (!snap.title.isEmpty() ? snap.title : snap.proc) + " hidden";
                                snap.elements.clear();
                                snap.byId.clear();
                                snap.byTag.clear();
                            } else if (PrivacyShield.appScopedMode && !PrivacyShield.isScopedAppMatch(snap.proc, snap.title)) {
                                snap.shieldBlocked = true;
                                snap.shieldReason = "App-Scoped Private Mode \u2014 locked to " + PrivacyShield.scopedAppProc;
                                snap.elements.clear();
                                snap.byId.clear();
                                snap.byTag.clear();
                            }
                            latestSnapshot = snap;
                            idCache.clear();
                            idCache.putAll(snap.byId);
                            tagCache.clear();
                            tagCache.putAll(snap.byTag);
                        }
                        return snap;
                    } catch (Throwable t) {
                        stopLocked();
                    }
                }
                return null;
            }
        }

        public static UiaElement resolveById(int id) {
            if (id <= 0) return null;
            UiaElement e = idCache.get(id);
            if (e != null) return e;
            UiaSnapshot s = latestSnapshot;
            return s != null ? s.byId.get(id) : null;
        }

        public static UiaElement resolveByTagOrId(String tagOrId) {
            if (tagOrId == null || tagOrId.trim().isEmpty()) return null;
            String key = tagOrId.trim().replace("[", "").replace("]", "").toUpperCase(Locale.ROOT);
            UiaElement e = tagCache.get(key);
            if (e != null) return e;
            UiaSnapshot s = latestSnapshot;
            if (s != null) {
                e = s.byTag.get(key);
                if (e != null) return e;
            }
            try {
                int numeric = Integer.parseInt(key);
                return resolveById(numeric);
            } catch (Exception ignored) {}
            return null;
        }

        public static UiaSnapshot latest() { return latestSnapshot; }

        public static boolean invokeElement(String tagOrId) {
            if (!AppState.isWin() || tagOrId == null || tagOrId.trim().isEmpty()) return false;
            String key = tagOrId.trim().replace("[", "").replace("]", "").toUpperCase(Locale.ROOT);
            synchronized (LOCK) {
                if (!ensureStartedLocked()) return false;
                try {
                    writer.write("INVOKE " + key + "\n");
                    writer.flush();
                    long dl = System.currentTimeMillis() + 2500L;
                    boolean ok = false;
                    while (System.currentTimeMillis() < dl) {
                        if (reader.ready()) {
                            String line = reader.readLine();
                            if (line == null || "END".equals(line.trim())) break;
                            if (line.trim().startsWith("OK|")) ok = true;
                        } else {
                            if (!proc.isAlive()) break;
                            Thread.sleep(5);
                        }
                    }
                    return ok;
                } catch (Throwable ignored) {
                    return false;
                }
            }
        }

        public static boolean setValueElement(String tagOrId, String text) {
            if (!AppState.isWin() || tagOrId == null || tagOrId.trim().isEmpty()) return false;
            String key = tagOrId.trim().replace("[", "").replace("]", "").toUpperCase(Locale.ROOT);
            String b64 = Base64.getEncoder().encodeToString((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            synchronized (LOCK) {
                if (!ensureStartedLocked()) return false;
                try {
                    writer.write("SETVALUE " + key + " " + b64 + "\n");
                    writer.flush();
                    long dl = System.currentTimeMillis() + 2500L;
                    boolean ok = false;
                    while (System.currentTimeMillis() < dl) {
                        if (reader.ready()) {
                            String line = reader.readLine();
                            if (line == null || "END".equals(line.trim())) break;
                            if (line.trim().startsWith("OK|")) ok = true;
                        } else {
                            if (!proc.isAlive()) break;
                            Thread.sleep(5);
                        }
                    }
                    return ok;
                } catch (Throwable ignored) {
                    return false;
                }
            }
        }

        public static List<VisibleWindow> listVisibleWindows() {
            List<VisibleWindow> out = new ArrayList<>();
            if (!AppState.isWin()) return out;
            synchronized (LOCK) {
                if (!ensureStartedLocked()) return out;
                try {
                    writer.write("LIST_WINDOWS\n");
                    writer.flush();
                    List<String> lines = new ArrayList<>(48);
                    long dl = System.currentTimeMillis() + 2500L;
                    while (System.currentTimeMillis() < dl) {
                        if (reader.ready()) {
                            String line = reader.readLine();
                            if (line == null || "END".equals(line.trim())) break;
                            lines.add(line);
                        } else {
                            if (!proc.isAlive()) break;
                            Thread.sleep(5);
                        }
                    }
                    double[] sc = ScreenCoords.primaryScale();
                    double sx = sc[0], sy = sc[1];
                    for (String raw : lines) {
                        if (raw == null) continue;
                        String ln = raw.trim();
                        if (ln.startsWith("SCR|")) {
                            String[] a = ln.split("\\|");
                            if (a.length >= 3) {
                                sc = detectDpiScale(Integer.parseInt(a[1].trim()), Integer.parseInt(a[2].trim()));
                                sx = sc[0]; sy = sc[1];
                            }
                        } else if (ln.startsWith("WITEM|")) {
                            String[] a = ln.split("\\|", 5);
                            if (a.length >= 5) {
                                int pid = 0;
                                try { pid = Integer.parseInt(a[1].trim()); } catch (Throwable ignored) {}
                                String pName = a[2].trim();
                                String wTitle = a[3].trim();
                                String[] d = a[4].trim().split(",");
                                if (d.length >= 4) {
                                    int pl = Integer.parseInt(d[0].trim());
                                    int pt = Integer.parseInt(d[1].trim());
                                    int pw = Integer.parseInt(d[2].trim());
                                    int ph = Integer.parseInt(d[3].trim());
                                    int[] lt = ScreenCoords.physicalToLogical(pl, pt, sx, sy);
                                    int[] rb = ScreenCoords.physicalToLogical(pl + pw, pt + ph, sx, sy);
                                    Rectangle logR = new Rectangle(lt[0], lt[1], Math.max(1, rb[0] - lt[0]), Math.max(1, rb[1] - lt[1]));
                                    out.add(new VisibleWindow(pid, pName, wTitle, logR, new Rectangle(pl, pt, pw, ph)));
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
            return out;
        }

        public static double[] detectDpiScale(int primaryPhysW, int primaryPhysH) {
            return ScreenCoords.primaryScaleWithPhysicalHint(primaryPhysW, primaryPhysH);
        }

        public static UiaSnapshot parseProtocolOutput(List<String> lines, long scanMs) {
            UiaSnapshot s = new UiaSnapshot();
            s.scanMs = scanMs;
            double[] initScale = ScreenCoords.primaryScale();
            double sx = initScale[0], sy = initScale[1];
            s.scaleX = sx; s.scaleY = sy;
            boolean gotWin = false;
            for (String raw : lines) {
                if (raw == null) continue;
                String line = raw.trim();
                if (line.isEmpty() || "END".equals(line)) continue;
                try {
                    if (line.startsWith("SCR|")) {
                        String[] a = line.split("\\|");
                        if (a.length >= 3) {
                            s.primaryPhysW = Integer.parseInt(a[1].trim());
                            s.primaryPhysH = Integer.parseInt(a[2].trim());
                            double[] sc = detectDpiScale(s.primaryPhysW, s.primaryPhysH);
                            sx = sc[0]; sy = sc[1];
                            s.scaleX = sx; s.scaleY = sy;
                        }
                    } else if (line.startsWith("WIN|")) {
                        String[] a = line.split("\\|", 4);
                        if (a.length >= 4) {
                            s.proc = a[1].trim();
                            s.title = a[2].trim();
                            String[] dims = a[3].trim().split(",");
                            if (dims.length >= 4) {
                                int l = Integer.parseInt(dims[0].trim());
                                int t = Integer.parseInt(dims[1].trim());
                                int w = Integer.parseInt(dims[2].trim());
                                int h = Integer.parseInt(dims[3].trim());
                                s.winPhysicalBounds = new Rectangle(l, t, Math.max(0, w), Math.max(0, h));
                                int[] lp = ScreenCoords.physicalToLogical(l, t, sx, sy);
                                int[] rb = ScreenCoords.physicalToLogical(l + Math.max(0, w), t + Math.max(0, h), sx, sy);
                                s.winBounds = new Rectangle(lp[0], lp[1], Math.max(0, rb[0] - lp[0]), Math.max(0, rb[1] - lp[1]));
                                gotWin = true;
                            }
                        }
                    } else if (line.startsWith("TRAY|")) {
                        String[] dims = line.substring(5).trim().split(",");
                        if (dims.length >= 4) {
                            int l = Integer.parseInt(dims[0].trim());
                            int t = Integer.parseInt(dims[1].trim());
                            int w = Integer.parseInt(dims[2].trim());
                            int h = Integer.parseInt(dims[3].trim());
                            int[] lp = ScreenCoords.physicalToLogical(l, t, sx, sy);
                            int[] rb = ScreenCoords.physicalToLogical(l + Math.max(0, w), t + Math.max(0, h), sx, sy);
                            s.taskbarBounds = new Rectangle(lp[0], lp[1], Math.max(0, rb[0] - lp[0]), Math.max(0, rb[1] - lp[1]));
                        }
                    } else if (line.startsWith("[")) {
                        // Format: [id|T<id>]|<ControlType>|<Name>|<cx>,<cy>|<x>,<y>,<w>,<h>
                        String[] a = line.split("\\|", 5);
                        if (a.length >= 5) {
                            String rawTag = a[0].replace("[", "").replace("]", "").trim().toUpperCase(Locale.ROOT);
                            boolean taskbar = rawTag.startsWith("T");
                            int id = taskbar ? 1000 + Integer.parseInt(rawTag.substring(1)) : Integer.parseInt(rawTag);
                            UiaElement el = new UiaElement();
                            el.id = id;
                            el.tag = rawTag;
                            el.isTaskbar = taskbar;
                            el.type = a[1].trim();
                            el.name = a[2].trim();
                            String[] cp = a[3].trim().split(",");
                            String[] rp = a[4].trim().split(",");
                            int pcx = Integer.parseInt(cp[0].trim());
                            int pcy = Integer.parseInt(cp[1].trim());
                            int px = Integer.parseInt(rp[0].trim());
                            int py = Integer.parseInt(rp[1].trim());
                            int pw = Integer.parseInt(rp[2].trim());
                            int ph = Integer.parseInt(rp[3].trim());
                            el.physCx = pcx;
                            el.physCy = pcy;
                            el.physicalBounds = new Rectangle(px, py, Math.max(0, pw), Math.max(0, ph));
                            int[] cLog = ScreenCoords.physicalToLogical(pcx, pcy, sx, sy);
                            int[] ltLog = ScreenCoords.physicalToLogical(px, py, sx, sy);
                            int[] rbLog = ScreenCoords.physicalToLogical(px + pw, py + ph, sx, sy);
                            el.cx = cLog[0];
                            el.cy = cLog[1];
                            el.bounds = new Rectangle(ltLog[0], ltLog[1],
                                Math.max(1, rbLog[0] - ltLog[0]), Math.max(1, rbLog[1] - ltLog[1]));
                            s.elements.add(el);
                            s.byId.put(id, el);
                            s.byTag.put(rawTag, el);
                        }
                    }
                } catch (Throwable ignored) {}
            }
            return (gotWin || !s.elements.isEmpty() || s.primaryPhysW > 0) ? s : null;
        }

        public static List<ScreenMap.OcrBox> runWinRtOcr(BufferedImage captureImg, Rectangle captureRegion) {
            List<ScreenMap.OcrBox> out = new ArrayList<>();
            if (!AppState.isWin() || captureImg == null) return out;
            File tmp = null;
            try {
                tmp = File.createTempFile("proton_ocr_", ".png");
                ImageIO.write(captureImg, "png", tmp);
                List<String> lines = new ArrayList<>();
                synchronized (LOCK) {
                    if (!ensureStartedLocked()) return out;
                    writer.write("OCR " + tmp.getAbsolutePath() + "\n");
                    writer.flush();
                    long dl = System.currentTimeMillis() + 3500L;
                    while (System.currentTimeMillis() < dl) {
                        if (reader.ready()) {
                            String line = reader.readLine();
                            if (line == null || "END".equals(line.trim())) break;
                            if (!"OCR_UNAVAILABLE".equals(line.trim())) lines.add(line);
                        } else {
                            if (!proc.isAlive()) break;
                            Thread.sleep(6);
                        }
                    }
                }
                Rectangle cap = captureRegion != null ? captureRegion : ScreenCoords.primaryLogicalBounds();
                double rxScale = (double) cap.width / Math.max(1, captureImg.getWidth());
                double ryScale = (double) cap.height / Math.max(1, captureImg.getHeight());
                for (String raw : lines) {
                    if (raw == null || !raw.startsWith("OCR|")) continue;
                    String[] a = raw.split("\\|", 4);
                    if (a.length < 4) continue;
                    String txt = a[1].trim();
                    String[] rp = a[3].trim().split(",");
                    if (txt.isEmpty() || rp.length < 4) continue;
                    int ix = Integer.parseInt(rp[0].trim());
                    int iy = Integer.parseInt(rp[1].trim());
                    int iw = Integer.parseInt(rp[2].trim());
                    int ih = Integer.parseInt(rp[3].trim());
                    int lx = cap.x + (int) Math.round(ix * rxScale);
                    int ly = cap.y + (int) Math.round(iy * ryScale);
                    int lw = Math.max(1, (int) Math.round(iw * rxScale));
                    int lh = Math.max(1, (int) Math.round(ih * ryScale));
                    out.add(new ScreenMap.OcrBox(txt, new Rectangle(lx, ly, lw, lh)));
                }
            } catch (Throwable ignored) {
            } finally {
                if (tmp != null) try { tmp.delete(); } catch (Throwable ignored) {}
            }
            return out;
        }
    }
}
