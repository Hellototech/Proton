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
public final class ProtonMemory {
    public static final File DIR = AppState.PROTON_DIR;
    public static final Object LOCK = new Object();
    public static final int MAX_ELEMENTS = 80, MAX_SHOTS = 40;
    public static final Set<String> seenThisRun = new HashSet<>();
    public static final Set<String> recalledShown = new HashSet<>();

    public static final class Fg { public String proc = "", title = ""; public Rectangle rect; }
    public static final class Learned { public boolean newApp, newElement, moved; }

    /** Creates ~/.proton only when it is missing. */
    public static File ensureDir() {
        if (!DIR.isDirectory()) DIR.mkdirs();
        return DIR;
    }

    public static String now() { return new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()); }

    public static String slug(String s, int max) {
        String t = (s == null ? "" : s).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        if (t.length() > max) t = t.substring(0, max).replaceAll("-+$", "");
        return t.isEmpty() ? "x" : t;
    }

    public static double n(Object o, double d) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        try { return o == null ? d : Double.parseDouble(o.toString()); } catch (Exception e) { return d; }
    }
    public static double r4(double v) { return Math.round(v * 10000.0) / 10000.0; }

    /* ------------------------- foreground window ------------------------- */

    public static Fg foreground() {
        if (!Brain.isWin()) return null;
        try {
            String script = String.join("\n",
                "$ErrorActionPreference='SilentlyContinue'",
                "Add-Type @\"",
                "using System;",
                "using System.Text;",
                "using System.Runtime.InteropServices;",
                "public class PFG {",
                "  [StructLayout(LayoutKind.Sequential)] public struct RECT { public int L, T, R, B; }",
                "  [DllImport(\"user32.dll\")] public static extern IntPtr GetForegroundWindow();",
                "  [DllImport(\"user32.dll\")] public static extern bool GetWindowRect(IntPtr h, out RECT r);",
                "  [DllImport(\"user32.dll\", CharSet=CharSet.Unicode)] public static extern int GetWindowText(IntPtr h, StringBuilder s, int n);",
                "  [DllImport(\"user32.dll\")] public static extern uint GetWindowThreadProcessId(IntPtr h, out uint pid);",
                "}",
                "\"@",
                "$h = [PFG]::GetForegroundWindow()",
                "$r = New-Object PFG+RECT",
                "[void][PFG]::GetWindowRect($h, [ref]$r)",
                "$sb = New-Object System.Text.StringBuilder 512",
                "[void][PFG]::GetWindowText($h, $sb, 512)",
                "$procId = [uint32]0",
                "[void][PFG]::GetWindowThreadProcessId($h, [ref]$procId)",
                "$p = Get-Process -Id $procId",
                "Write-Output (\"PFG|\" + $p.ProcessName + \"|\" + $r.L + \"|\" + $r.T + \"|\" + $r.R + \"|\" + $r.B + \"|\" + $sb.ToString())");
            ProcessBuilder pb = new ProcessBuilder("powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-Command", "-");
            pb.redirectErrorStream(true);
            Process p = pb.start();
            try (OutputStream os = p.getOutputStream()) { os.write(script.getBytes(StandardCharsets.UTF_8)); }
            if (!p.waitFor(6, TimeUnit.SECONDS)) { p.destroyForcibly(); return null; }
            String out = Brain.readStr(p.getInputStream());
            for (String line : out.split("\\r?\\n")) {
                if (!line.startsWith("PFG|")) continue;
                String[] a = line.split("\\|", 7);
                if (a.length < 6) continue;
                Fg f = new Fg();
                f.proc = a[1].trim();
                f.title = a.length >= 7 ? a[6].trim() : "";
                int l = Integer.parseInt(a[2].trim()), t = Integer.parseInt(a[3].trim());
                int r = Integer.parseInt(a[4].trim()), b = Integer.parseInt(a[5].trim());
                if (r - l >= 120 && b - t >= 40) {
                    Rectangle rc = new Rectangle(l, t, r - l, b - t);
                    Rectangle vb = new Rectangle(0, 0, 0, 0);
                    for (GraphicsDevice gd : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices())
                        vb = vb.union(gd.getDefaultConfiguration().getBounds());
                    if (rc.width <= vb.width * 1.25 && rc.height <= vb.height * 1.25) f.rect = rc;
                }
                return f;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    /** Stable app identity from the foreground window (process name; title for generic hosts). */
    public static String keyFor(String proc, String title) {
        String p = proc == null ? "" : proc.toLowerCase(Locale.ROOT).trim();
        String t = title == null ? "" : title.trim();
        if (p.equals("explorer") && t.equals("Program Manager")) return "desktop";
        if (p.isEmpty() || p.equals("java") || p.equals("javaw") || p.equals("applicationframehost")) {
            String first = t.split("\\s[-\\u2013\\u2014]\\s|:")[0].trim();
            return first.isEmpty() ? "" : slug(first, 40);
        }
        return slug(p, 40);
    }

    /* ------------------------------ json io ------------------------------ */

    @SuppressWarnings("unchecked")
    public static Map<String, Object> readMap(File f) {
        try {
            String s = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            Object o = Brain.jparse(s);
            return (o instanceof Map) ? (Map<String, Object>) o : null;
        } catch (Throwable t) { return null; }
    }

    public static void save(File f, Map<String, Object> m) throws IOException {
        StringBuilder b = new StringBuilder();
        w(b, m, 0);
        b.append('\n');
        File tmp = new File(f.getPath() + ".tmp");
        java.nio.file.Files.write(tmp.toPath(), b.toString().getBytes(StandardCharsets.UTF_8));
        java.nio.file.Files.move(tmp.toPath(), f.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
    }

    public static void pad(StringBuilder b, int n) { for (int i = 0; i < n; i++) b.append("  "); }

    public static void w(StringBuilder b, Object o, int ind) {
        if (o == null) { b.append("null"); return; }
        if (o instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) o;
            if (m.isEmpty()) { b.append("{}"); return; }
            b.append("{\n");
            int i = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                pad(b, ind + 1);
                b.append(Brain.js(String.valueOf(e.getKey()))).append(": ");
                w(b, e.getValue(), ind + 1);
                b.append(++i < m.size() ? ",\n" : "\n");
            }
            pad(b, ind); b.append('}');
        } else if (o instanceof List) {
            List<?> l = (List<?>) o;
            if (l.isEmpty()) { b.append("[]"); return; }
            b.append("[\n");
            for (int i = 0; i < l.size(); i++) {
                pad(b, ind + 1);
                w(b, l.get(i), ind + 1);
                b.append(i + 1 < l.size() ? ",\n" : "\n");
            }
            pad(b, ind); b.append(']');
        } else if (o instanceof Number) {
            double d = ((Number) o).doubleValue();
            if (d == Math.rint(d) && Math.abs(d) < 1e15) b.append((long) d);
            else b.append(String.format(Locale.ROOT, "%.4f", d));
        } else if (o instanceof Boolean) {
            b.append(o.toString());
        } else {
            b.append(Brain.js(o.toString()));
        }
    }

    /* ----------------------------- matching ------------------------------ */

    public static final Set<String> STOP = new HashSet<>(Arrays.asList(
        "the", "a", "an", "of", "in", "on", "to", "at", "and", "or", "is", "that", "this", "with", "for", "it", "its"));

    public static Set<String> tokens(String d) {
        Set<String> out = new HashSet<>();
        for (String t : (d == null ? "" : d).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", " ").split("\\s+"))
            if (t.length() >= 2 && !STOP.contains(t)) out.add(t);
        return out;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> matchElem(List<Object> els, String desc) {
        if (els == null) return null;
        Set<String> a = tokens(desc);
        if (a.isEmpty()) return null;
        Map<String, Object> best = null; double bs = 0;
        for (Object o : els) {
            if (!(o instanceof Map)) continue;
            Map<String, Object> e = (Map<String, Object>) o;
            Set<String> b = tokens(String.valueOf(e.get("desc")));
            if (b.isEmpty()) continue;
            Set<String> inter = new HashSet<>(a); inter.retainAll(b);
            Set<String> uni = new HashSet<>(a); uni.addAll(b);
            double sc = inter.size() / (double) uni.size();
            if (sc > bs) { bs = sc; best = e; }
        }
        return bs >= 0.6 ? best : null;
    }

    private static final java.util.regex.Pattern GLOBAL_OR_TASKBAR_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(start button|windows start|start menu|taskbar|task view|system tray|notification area|show desktop|widgets|search bar|copilot|clock|wifi|battery|volume icon)\\b|^start$");

    public static boolean isDynamicOrGlobalTarget(String desc) {
        if (desc == null) return false;
        String d = desc.trim().toLowerCase(Locale.ROOT);
        if (d.isEmpty()) return false;
        return GLOBAL_OR_TASKBAR_RX.matcher(d).find() || d.contains("on the taskbar") || d.contains("in the taskbar");
    }

    public static boolean isDynamicOrGlobalPoint(int sx, int sy) {
        try {
            UiaBridge.UiaSnapshot snap = UiaBridge.latest();
            if (snap != null && snap.taskbarBounds != null && snap.taskbarBounds.width > 0
                    && snap.taskbarBounds.contains(sx, sy)) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    /** Removes poisoned taskbar/global entries accidentally cached inside foreground app files. */
    @SuppressWarnings("unchecked")
    public static int purgeTaskbarEntries() {
        int removed = 0;
        File[] fs = DIR.isDirectory() ? DIR.listFiles((d, n) -> n.endsWith(".json")) : null;
        if (fs == null) return 0;
        synchronized (LOCK) {
            for (File f : fs) {
                String fn = f.getName().toLowerCase(Locale.ROOT);
                if (fn.equals("user.json") || fn.equals("organize_undo.json") || fn.startsWith("trigger_")) continue;
                Map<String, Object> m = readMap(f);
                if (m == null) continue;
                Object eo = m.get("elements");
                if (!(eo instanceof List)) continue;
                List<Object> els = (List<Object>) eo;
                int before = els.size();
                els.removeIf(item -> {
                    if (!(item instanceof Map)) return false;
                    Object doObj = ((Map<?, ?>) item).get("desc");
                    return isDynamicOrGlobalTarget(doObj == null ? "" : doObj.toString());
                });
                if (els.size() != before) {
                    removed += (before - els.size());
                    try { save(f, m); } catch (Throwable ignored) {}
                }
            }
        }
        return removed;
    }

    /** Remembered element for this app (only if non-global and exact window bounds match), or null. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> recall(String key, String desc, Rectangle currentWinBounds) {
        if (isDynamicOrGlobalTarget(desc)) return null;
        File f = new File(DIR, key + ".json");
        if (!f.isFile()) return null;
        synchronized (LOCK) {
            Map<String, Object> m = readMap(f);
            if (m == null) return null;
            Map<String, Object> hit = matchElem((List<Object>) m.get("elements"), desc);
            if (hit == null) return null;
            if (currentWinBounds != null && hit.containsKey("winX") && hit.containsKey("winY")) {
                long sx = Math.round(n(hit.get("winX"), 0));
                long sy = Math.round(n(hit.get("winY"), 0));
                long sw = Math.round(n(hit.get("winW"), 0));
                long sh = Math.round(n(hit.get("winH"), 0));
                if (Math.abs(currentWinBounds.x - sx) > 8 || Math.abs(currentWinBounds.y - sy) > 8
                        || Math.abs(currentWinBounds.width - sw) > 16 || Math.abs(currentWinBounds.height - sh) > 16) {
                    return null;
                }
            }
            return hit;
        }
    }

    /** Remembered element for this app, or null. Never creates the folder. */
    public static Map<String, Object> recall(String key, String desc) {
        return recall(key, desc, null);
    }

    public static int recallScroll(String key, String desc) {
        Map<String, Object> e = recall(key, desc);
        return e == null ? 0 : (int) Math.round(n(e.get("scrollNotches"), 0));
    }

    public static int[] expected(Map<String, Object> e, Rectangle win) {
        if (e == null || win == null) return null;
        double rx = n(e.get("relX"), -1), ry = n(e.get("relY"), -1);
        if (rx < 0 || ry < 0 || rx > 1.2 || ry > 1.2) return null;
        return new int[]{(int) Math.round(win.x + rx * win.width), (int) Math.round(win.y + ry * win.height)};
    }

    /** What Proton already knows about this app (layout + notes), for the vision prompt. */
    @SuppressWarnings("unchecked")
    public static String hint(String key) {
        if (key == null) return null;
        File f = new File(DIR, key + ".json");
        if (!f.isFile()) return null;
        synchronized (LOCK) {
            Map<String, Object> m = readMap(f);
            if (m == null) return null;
            StringBuilder b = new StringBuilder();
            String lay = String.valueOf(m.get("layout") == null ? "" : m.get("layout")).trim();
            if (!lay.isEmpty()) b.append("Layout of this app: ").append(lay.length() > 450 ? lay.substring(0, 450) : lay).append(' ');
            Object no = m.get("notes");
            if (no instanceof List) {
                List<Object> l = (List<Object>) no;
                for (int i = Math.max(0, l.size() - 3); i < l.size(); i++) b.append("Note: ").append(l.get(i)).append(' ');
            }
            String r = b.toString().trim();
            return r.isEmpty() ? null : "Known from earlier use of this app: " + r;
        }
    }

    public static boolean firstRecallThisRun(String key) {
        synchronized (LOCK) { return recalledShown.add(key); }
    }

    /* ------------------------------ updates ------------------------------ */

    public static void setField(String key, String name, Object val) {
        File f = new File(DIR, key + ".json");
        if (!f.isFile()) return;
        synchronized (LOCK) {
            Map<String, Object> m = readMap(f);
            if (m == null) return;
            m.put(name, val);
            try { save(f, m); } catch (Throwable ignored) {}
        }
    }

    @SuppressWarnings("unchecked")
    public static void addNote(String key, String text) {
        if (key == null || text == null || text.isEmpty()) return;
        File f = new File(DIR, key + ".json");
        if (!f.isFile()) return;
        synchronized (LOCK) {
            Map<String, Object> m = readMap(f);
            if (m == null) return;
            List<Object> l = (List<Object>) m.get("notes");
            if (l == null) { l = new ArrayList<>(); m.put("notes", l); }
            if (l.contains(text)) return;
            l.add(text);
            while (l.size() > 30) l.remove(0);
            try { save(f, m); } catch (Throwable ignored) {}
        }
    }

    /** Stores one operated GUI element (and its marked screenshot) in <key>.json. */
    @SuppressWarnings("unchecked")
    public static Learned record(String key, String display, String title, String action, String desc,
                          Rectangle win, int sx, int sy, boolean recalled, int scrollNet, BufferedImage marked) {
        if (isDynamicOrGlobalTarget(desc) || isDynamicOrGlobalPoint(sx, sy)) return null;
        synchronized (LOCK) {
            ensureDir();
            Learned L = new Learned();
            File f = new File(DIR, key + ".json");
            Map<String, Object> m = f.isFile() ? readMap(f) : null;
            if (m == null) {
                if (f.isFile()) {
                    try { java.nio.file.Files.move(f.toPath(), new File(DIR, key + ".json.bad").toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING); } catch (Throwable ignored) {}
                }
                m = new LinkedHashMap<>();
                m.put("app", key);
                m.put("displayName", display);
                m.put("firstSeen", now());
                m.put("lastUsed", now());
                m.put("visits", 0L);
                m.put("windowTitles", new ArrayList<Object>());
                m.put("layout", "");
                m.put("notes", new ArrayList<Object>());
                m.put("elements", new ArrayList<Object>());
                L.newApp = true;
            }
            m.put("displayName", display);
            if (seenThisRun.add(key)) m.put("visits", (long) n(m.get("visits"), 0) + 1);
            m.put("lastUsed", now());

            List<Object> titles = (List<Object>) m.get("windowTitles");
            if (titles == null) { titles = new ArrayList<>(); m.put("windowTitles", titles); }
            if (title != null && !title.isEmpty() && !titles.contains(title) && titles.size() < 8) titles.add(title);

            List<Object> els = (List<Object>) m.get("elements");
            if (els == null) { els = new ArrayList<>(); m.put("elements", els); }

            double rx = (sx - win.x) / (double) Math.max(1, win.width);
            double ry = (sy - win.y) / (double) Math.max(1, win.height);
            String shot = saveShot(key, desc, marked);
            Map<String, Object> el = matchElem(els, desc);
            if (el == null) {
                el = new LinkedHashMap<>();
                el.put("desc", desc);
                el.put("action", action);
                el.put("relX", r4(rx));
                el.put("relY", r4(ry));
                el.put("winX", (long) win.x);
                el.put("winY", (long) win.y);
                el.put("winW", (long) win.width);
                el.put("winH", (long) win.height);
                el.put("scrollNotches", (long) scrollNet);
                el.put("uses", 1L);
                el.put("recalls", recalled ? 1L : 0L);
                el.put("firstSeen", now());
                el.put("lastUsed", now());
                el.put("shot", shot);
                els.add(el);
                L.newElement = true;
                while (els.size() > MAX_ELEMENTS) {
                    int worst = 0; double wu = Double.MAX_VALUE;
                    for (int i = 0; i < els.size() - 1; i++) {
                        double u = n(((Map<String, Object>) els.get(i)).get("uses"), 1);
                        if (u < wu) { wu = u; worst = i; }
                    }
                    els.remove(worst);
                }
            } else {
                double dx = Math.abs(rx - n(el.get("relX"), rx)) * win.width;
                double dy = Math.abs(ry - n(el.get("relY"), ry)) * win.height;
                if (dx > 40 || dy > 40) L.moved = true;
                el.put("action", action);
                el.put("relX", r4(rx));
                el.put("relY", r4(ry));
                el.put("winX", (long) win.x);
                el.put("winY", (long) win.y);
                el.put("winW", (long) win.width);
                el.put("winH", (long) win.height);
                el.put("scrollNotches", (long) scrollNet);
                el.put("uses", (long) n(el.get("uses"), 0) + 1);
                if (recalled) el.put("recalls", (long) n(el.get("recalls"), 0) + 1);
                el.put("lastUsed", now());
                if (!shot.isEmpty()) el.put("shot", shot);
            }
            try { save(f, m); } catch (Throwable t) { return null; }
            return L;
        }
    }

    /* ----------------------------- screenshots ---------------------------- */

    public static BufferedImage fit(BufferedImage src, int maxW) {
        int w = src.getWidth(), h = src.getHeight();
        int nw = Math.min(w, maxW);
        int nh = Math.max(1, (int) Math.round(h * (nw / (double) w)));
        BufferedImage out = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.drawImage(src, 0, 0, nw, nh, null);
        g.dispose();
        return out;
    }

    /** Copy of the screenshot with a ring + crosshair + label on the spot Proton operated. */
    public static BufferedImage annotate(BufferedImage src, int x, int y, String label) {
        BufferedImage out = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.drawImage(src, 0, 0, null);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setStroke(new BasicStroke(6f));
        g.setColor(new Color(0, 0, 0, 170));
        g.drawOval(x - 24, y - 24, 48, 48);
        g.setStroke(new BasicStroke(3f));
        g.setColor(Brain.uiBridge != null ? Brain.uiBridge.memoryRingColor() : new Color(0x6366F1));
        g.drawOval(x - 24, y - 24, 48, 48);
        g.drawLine(x - 36, y, x - 14, y); g.drawLine(x + 14, y, x + 36, y);
        g.drawLine(x, y - 36, x, y - 14); g.drawLine(x, y + 14, x, y + 36);
        String t = label == null ? "" : label.trim();
        if (t.length() > 70) t = t.substring(0, 69) + "\u2026";
        Font f = Brain.uiBridge != null ? Brain.uiBridge.memoryLabelFont(15f) : new Font(Font.SANS_SERIF, Font.BOLD, 15);
        g.setFont(f);
        FontMetrics fm = g.getFontMetrics();
        int tw = fm.stringWidth(t) + 20, th = fm.getHeight() + 8;
        int bx = Math.max(6, Math.min(src.getWidth() - tw - 6, x + 30));
        int by = Math.max(6, Math.min(src.getHeight() - th - 6, y - 34 - th));
        g.setColor(new Color(8, 8, 20, 215));
        g.fillRoundRect(bx, by, tw, th, 12, 12);
        g.setColor(Brain.uiBridge != null ? Brain.uiBridge.memoryRingColor() : new Color(0x6366F1));
        g.drawRoundRect(bx, by, tw, th, 12, 12);
        g.setColor(Color.WHITE);
        g.drawString(t, bx + 10, by + 4 + fm.getAscent());
        g.dispose();
        return out;
    }

    public static String saveShot(String key, String desc, BufferedImage img) {
        if (img == null) return "";
        try {
            File d = new File(new File(DIR, "shots"), key);
            if (!d.isDirectory()) d.mkdirs();
            String name = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date())
                        + "-" + slug(desc, 28) + ".jpg";
            File f = new File(d, name);
            ImageIO.write(fit(img, 1400), "jpg", f);
            File[] all = d.listFiles((dir, nm) -> nm.endsWith(".jpg"));
            if (all != null && all.length > MAX_SHOTS) {
                Arrays.sort(all, Comparator.comparingLong(File::lastModified));
                for (int i = 0; i < all.length - MAX_SHOTS; i++) all[i].delete();
            }
            return "shots/" + key + "/" + name;
        } catch (Throwable t) { return ""; }
    }
}
