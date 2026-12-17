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
public final class SkillStore {
    public static File dir() { return new File(ProtonMemory.DIR, "skills"); }

    public static String str(Object o) { return o == null ? "" : o.toString().trim(); }
    public static boolean truthy(Object o) { return Boolean.TRUE.equals(o) || "true".equalsIgnoreCase(str(o)); }

    public static String clean(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_+|_+$", "");
        if (n.length() > 40) n = n.substring(0, 40).replaceAll("_+$", "");
        return n;
    }

    public static String ext(String lang) { return lang.equals("powershell") ? ".ps1" : lang.equals("python") ? ".py" : ".sh"; }
    public static File specFile(String name) { return new File(dir(), name + ".json"); }
    public static File scriptFile(Map<String, Object> spec) { return new File(dir(), clean(str(spec.get("name"))) + ext(str(spec.get("language")))); }

    public static String kindOf(Map<String, Object> spec) {
        if (spec == null) return "skill";
        String t = str(spec.get("type")).toLowerCase(Locale.ROOT);
        if ("routine".equals(t) || "trigger".equals(t)) return t;
        String m = str(spec.get("mode")).toLowerCase(Locale.ROOT);
        if ("routine".equals(m) || "trigger".equals(m)) return m;
        return "skill";
    }

    public static synchronized List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>();
        File[] fs = dir().isDirectory() ? dir().listFiles((d, n) -> n.endsWith(".json")) : null;
        if (fs == null) return out;
        Arrays.sort(fs);
        for (File f : fs) { Map<String, Object> m = ProtonMemory.readMap(f); if (m != null && !str(m.get("name")).isEmpty()) out.add(m); }
        return out;
    }

    public static synchronized List<Map<String, Object>> listByKind(String kind) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> m : list()) {
            if (kind == null || kind.isEmpty() || "all".equals(kind) || kind.equals(kindOf(m))) {
                out.add(m);
            }
        }
        return out;
    }

    public static synchronized Map<String, Object> get(String name) {
        File f = specFile(clean(name));
        return f.isFile() ? ProtonMemory.readMap(f) : null;
    }

    public static synchronized void saveSpec(Map<String, Object> spec) throws IOException {
        ProtonMemory.ensureDir();
        if (!dir().isDirectory()) dir().mkdirs();
        String key = clean(str(spec.get("name")));
        if (key.isEmpty()) throw new IOException("missing skill name");
        ProtonMemory.save(specFile(key), spec);
    }

    public static synchronized void seedStarterRoutinesIfNeeded() {
        if (Prefs.getBool("skills.v2.routinesSeeded", false)) return;
        File[] fs = dir().isDirectory() ? dir().listFiles((d, n) -> n.endsWith(".json")) : null;
        boolean hasRoutine = false;
        if (fs != null) {
            for (File f : fs) {
                Map<String, Object> m = ProtonMemory.readMap(f);
                if (m != null && "routine".equals(kindOf(m))) { hasRoutine = true; break; }
            }
        }
        if (!hasRoutine) {
            try {
                Map<String, Object> focus = new LinkedHashMap<>();
                focus.put("name", "focus_mode");
                focus.put("title", "Focus Mode");
                focus.put("type", "routine");
                focus.put("mode", "routine");
                focus.put("description", "Mute audio & dim brightness to 60%");
                focus.put("triggers", Arrays.asList("focus mode", "start focus mode", "activate focus mode", "enable focus mode"));
                List<Map<String, Object>> fSteps = new ArrayList<>();
                fSteps.add(stepMap("mute", ""));
                fSteps.add(stepMap("brightness", "60"));
                focus.put("steps", fSteps);
                focus.put("approved", true);
                focus.put("enabled", true);
                focus.put("created", ProtonMemory.now());
                focus.put("runs", 0L);
                saveSpec(focus);

                Map<String, Object> cleanup = new LinkedHashMap<>();
                cleanup.put("name", "quick_cleanup");
                cleanup.put("title", "Quick Cleanup");
                cleanup.put("type", "routine");
                cleanup.put("mode", "routine");
                cleanup.put("description", "Organize loose files in Downloads");
                cleanup.put("triggers", Arrays.asList("quick cleanup", "run quick cleanup", "start quick cleanup"));
                List<Map<String, Object>> cSteps = new ArrayList<>();
                cSteps.add(stepMap("organize", "Downloads"));
                cleanup.put("steps", cSteps);
                cleanup.put("approved", true);
                cleanup.put("enabled", true);
                cleanup.put("created", ProtonMemory.now());
                cleanup.put("runs", 0L);
                saveSpec(cleanup);
            } catch (Throwable ignored) {}
        }
        Prefs.setBool("skills.v2.routinesSeeded", true);
    }

    private static Map<String, Object> stepMap(String action, String target) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", action);
        m.put("target", target == null ? "" : target);
        return m;
    }

    public static synchronized void save(Map<String, Object> spec, String code) throws IOException {
        ProtonMemory.ensureDir();
        if (!dir().isDirectory()) dir().mkdirs();
        String lang = str(spec.get("language"));
        String body = code;
        if (lang.equals("powershell"))
            body = "[Console]::OutputEncoding = [System.Text.Encoding]::UTF8\n$ProgressPreference = 'SilentlyContinue'\n" + code;
        byte[] raw = body.replace("\r\n", "\n").replace("\n", lang.equals("powershell") ? "\r\n" : "\n").getBytes(StandardCharsets.UTF_8);
        if (lang.equals("powershell")) {      // BOM so Windows PowerShell 5.1 reads UTF-8 correctly
            byte[] b = new byte[raw.length + 3];
            b[0] = (byte) 0xEF; b[1] = (byte) 0xBB; b[2] = (byte) 0xBF;
            System.arraycopy(raw, 0, b, 3, raw.length);
            raw = b;
        }
        java.nio.file.Files.write(scriptFile(spec).toPath(), raw);
        ProtonMemory.save(specFile(clean(str(spec.get("name")))), spec);
    }

    public static synchronized String code(Map<String, Object> spec) {
        try {
            String t = new String(java.nio.file.Files.readAllBytes(scriptFile(spec).toPath()), StandardCharsets.UTF_8);
            if (t.startsWith("\uFEFF")) t = t.substring(1);
            return t.replace("\r\n", "\n");
        } catch (Throwable e) { return ""; }
    }

    public static synchronized boolean delete(String name) {
        Map<String, Object> sp = get(name);
        if (sp == null) return false;
        if (!str(sp.get("language")).isEmpty()) {
            File sf = scriptFile(sp);
            if (sf.isFile()) sf.delete();
        }
        return specFile(clean(name)).delete();
    }

    @SuppressWarnings("unchecked")
    public static synchronized boolean setEnabled(String name, boolean enabled) {
        Map<String, Object> sp = get(name);
        if (sp == null) return false;
        sp.put("enabled", enabled);
        try {
            ProtonMemory.save(specFile(clean(name)), sp);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    public static synchronized void update(String name, java.util.function.Consumer<Map<String, Object>> fn) {
        Map<String, Object> sp = get(name);
        if (sp == null) return;
        fn.accept(sp);
        try { ProtonMemory.save(specFile(clean(name)), sp); } catch (Throwable ignored) {}
    }

    public static void touch(String name) {
        update(name, m -> {
            m.put("runs", (long) ProtonMemory.n(m.get("runs"), 0) + 1);
            m.put("lastRun", ProtonMemory.now());
        });
    }

    /** Best skill for a spoken sentence (trigger phrases), or null. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> match(String text) {
        String n = UiaScanner.norm(text);
        if (n.isEmpty()) return null;
        Set<String> tt = UiaScanner.toks(n);
        Map<String, Object> best = null; double bs = 0;
        for (Map<String, Object> sp : list()) {
            if ("trigger".equals(kindOf(sp))) continue;
            if (!truthy(sp.get("approved"))) continue;
            if (sp.get("enabled") != null && !truthy(sp.get("enabled"))) continue;
            Object to = sp.get("triggers");
            if (!(to instanceof List)) continue;
            for (Object t : (List<Object>) to) {
                String tn = UiaScanner.norm(str(t));
                if (tn.length() < 4) continue;
                double sc = 0;
                if (n.contains(tn)) sc = 1.0 + 0.1 * tn.length() / n.length();
                else {
                    Set<String> kt = UiaScanner.toks(tn);
                    if (kt.size() >= 2) {
                        Set<String> in = new HashSet<>(kt); in.retainAll(tt);
                        double cont = in.size() / (double) kt.size();
                        if (cont >= 0.8 && tt.size() <= kt.size() + 4) sc = 0.85 * cont;
                    }
                }
                if (sc > bs) { bs = sc; best = sp; }
            }
        }
        return bs >= 0.8 ? best : null;
    }

    /** Words in the sentence that name an installed skill. */
    public static Map<String, Object> byWords(String text) {
        Set<String> tt = UiaScanner.toks(UiaScanner.norm(text));
        Map<String, Object> best = null; double bs = 0;
        for (Map<String, Object> sp : list()) {
            Set<String> st = UiaScanner.toks(UiaScanner.norm(str(sp.get("name")).replace('_', ' ') + " " + str(sp.get("title"))));
            st.remove("skill");
            if (st.isEmpty()) continue;
            Set<String> in = new HashSet<>(st); in.retainAll(tt);
            double sc = in.size() / (double) st.size();
            if (sc > bs) { bs = sc; best = sp; }
        }
        return bs >= 0.5 ? best : null;
    }

    public static String promptLine() {
        List<Map<String, Object>> l = list();
        if (l.isEmpty()) return "";
        StringBuilder b = new StringBuilder("- INSTALLED SKILLS (emit action skill with the name to run one):\n");
        int n = 0;
        for (Map<String, Object> sp : l) {
            if (n++ >= 12) break;
            String d = str(sp.get("description"));
            if (d.length() > 90) d = d.substring(0, 90);
            b.append("  * ").append(str(sp.get("name"))).append(" = ").append(str(sp.get("title"))).append(": ").append(d).append('\n');
        }
        return b.toString();
    }

    /* ----------------------------- safety ----------------------------- */

    public static final java.util.regex.Pattern BLOCK_RX = java.util.regex.Pattern.compile(
        "(?i)format-volume|\\bformat\\s+[a-z]:|diskpart|bcdedit|cipher\\s+/w|vssadmin\\s+delete|reg(?:\\.exe)?\\s+delete|rd\\s+/s|rmdir\\s+/s|\\bdel\\s+/[fsq]"
      + "|rm\\s+-rf\\s+[/~]|mkfs|dd\\s+if=|invoke-expression|\\biex\\b|downloadstring|-encodedcommand|\\s-enc\\s|frombase64string|certutil[^\\n]*-urlcache"
      + "|set-mppreference|disable-windowsdefender|add-mppreference|mimikatz|lsass|net\\s+user[^\\n]*/add|new-localuser|add-localgroupmember"
      + "|sc(?:\\.exe)?\\s+(?:create|delete)|new-service|remove-item[^\\n]*(?:system32|\\\\windows\\\\|program files)|netsh\\s+advfirewall[^\\n]*(?:off|disable)"
      + "|keylog|getasynckeystate|set-executionpolicy|start-process[^\\n]*-verb\\s+runas|eval\\(|exec\\(|base64\\.b64decode");
    public static final java.util.regex.Pattern CAUTION_RX = java.util.regex.Pattern.compile(
        "(?i)remove-item|\\bdel\\b|\\berase\\b|set-content|add-content|out-file|new-item|move-item|copy-item|rename-item|set-itemproperty|new-itemproperty"
      + "|stop-process|\\bkill\\b|taskkill|stop-service|restart-service|start-service|start-process|invoke-webrequest|invoke-restmethod|\\bcurl\\b|\\bwget\\b"
      + "|\\bnet\\s+|netsh|schtasks|reg(?:\\.exe)?\\s+add|\\bsetx\\b|>>|stop-computer|restart-computer|shutdown|send-mailmessage|clear-recyclebin|set-service"
      + "|disable-|enable-|install-|uninstall-|os\\.remove|shutil\\.rmtree|subprocess|os\\.system|requests\\.|urllib|socket\\.|rm\\s+-");

    /** What a skill that needs approval is able to do, in plain words (for the approval window). */
    public static List<String> riskReasons(String code) {
        List<String> out = new ArrayList<>();
        String[][] cats = {
            {"Create, change or delete files on your PC", "(?i)remove-item|\\bdel\\b|\\berase\\b|set-content|add-content|out-file|new-item|move-item|copy-item|rename-item|>>|os\\.remove|shutil\\.rmtree|rm\\s+-"},
            {"Start or stop programs and services", "(?i)stop-process|\\bkill\\b|taskkill|stop-service|restart-service|start-service|start-process|subprocess|os\\.system"},
            {"Connect to the internet", "(?i)invoke-webrequest|invoke-restmethod|\\bcurl\\b|\\bwget\\b|requests\\.|urllib|socket\\."},
            {"Change system or network settings", "(?i)set-itemproperty|new-itemproperty|reg(?:\\.exe)?\\s+add|\\bsetx\\b|netsh|\\bnet\\s+|schtasks|set-service|disable-|enable-|install-|uninstall-"},
            {"Shut down or restart your PC", "(?i)stop-computer|restart-computer|shutdown"},
            {"Send e-mail", "(?i)send-mailmessage"},
            {"Empty the recycle bin", "(?i)clear-recyclebin"}
        };
        for (String[] c : cats) if (java.util.regex.Pattern.compile(c[1]).matcher(code).find()) out.add(c[0]);
        if (out.isEmpty()) out.add("Change files or settings on your PC");
        return out;
    }

    /** {level, reason}: level is "safe", "caution" (needs the user's approval) or "block". */
    public static String[] assess(String code) {
        java.util.regex.Matcher b = BLOCK_RX.matcher(code);
        if (b.find()) return new String[]{"block", b.group().trim()};
        java.util.regex.Matcher c = CAUTION_RX.matcher(code);
        if (c.find()) return new String[]{"caution", c.group().trim()};
        return new String[]{"safe", ""};
    }
}
