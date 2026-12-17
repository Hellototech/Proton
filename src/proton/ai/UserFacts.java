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
public final class UserFacts {
    public static final int MAX = 40;

    private static File file() { return new File(ProtonMemory.DIR, "user.json"); }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> load() {
        File f = file();
        Map<String, Object> m = f.isFile() ? ProtonMemory.readMap(f) : null;
        if (m == null) m = new LinkedHashMap<>();
        if (!(m.get("facts") instanceof List)) m.put("facts", new ArrayList<Object>());
        if (m.get("name") == null) m.put("name", "");
        return m;
    }

    private static void save(Map<String, Object> m) {
        try { ProtonMemory.ensureDir(); ProtonMemory.save(file(), m); } catch (Throwable ignored) {}
    }

    public static synchronized String name() {
        if (!file().isFile()) return "";
        Object o = load().get("name");
        return o == null ? "" : o.toString().trim();
    }

    public static synchronized void setName(String n) {
        Map<String, Object> m = load();
        m.put("name", n == null ? "" : n.trim());
        save(m);
    }

    @SuppressWarnings("unchecked")
    public static synchronized List<String> facts() {
        List<String> out = new ArrayList<>();
        if (!file().isFile()) return out;
        for (Object o : (List<Object>) load().get("facts")) if (o != null) out.add(o.toString());
        return out;
    }

    @SuppressWarnings("unchecked")
    public static synchronized void addFact(String f) {
        if (f == null || f.trim().isEmpty()) return;
        Map<String, Object> m = load();
        List<Object> l = (List<Object>) m.get("facts");
        String t = f.trim();
        for (Object o : l) if (o != null && o.toString().equalsIgnoreCase(t)) return;
        l.add(t);
        while (l.size() > MAX) l.remove(0);
        save(m);
    }

    /** "everything" wipes it all; otherwise removes facts that mention the phrase. Returns how many went. */
    @SuppressWarnings("unchecked")
    public static synchronized int forget(String what) {
        if (!file().isFile()) return 0;
        Map<String, Object> m = load();
        List<Object> l = (List<Object>) m.get("facts");
        int before = l.size();
        String w = what == null ? "" : what.toLowerCase(Locale.ROOT).trim();
        if (w.matches("everything|all|it all|everything about me|all of it")) {
            l.clear();
            m.put("name", "");
            before += 1;
        } else {
            l.removeIf(o -> o != null && o.toString().toLowerCase(Locale.ROOT).contains(w));
        }
        save(m);
        return before - l.size();
    }

    public static synchronized String promptBlock() {
        if (!file().isFile()) return "";
        String n = name();
        List<String> f = facts();
        if (n.isEmpty() && f.isEmpty()) return "";
        StringBuilder b = new StringBuilder("- USER PROFILE (told to you by the user; first person here means the user)");
        if (!n.isEmpty()) b.append(": name is ").append(n);
        b.append('\n');
        for (String x : f) b.append("  * ").append(x.length() > 200 ? x.substring(0, 200) : x).append('\n');
        return b.toString();
    }
}
