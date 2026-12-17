package proton.core;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.FontMetrics;
import java.awt.Graphics2D;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Shape;
import java.awt.geom.Area;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

public final class PrivacyShield {
    public static final List<String> DEFAULT_EXCLUDED_KEYWORDS = Collections.unmodifiableList(Arrays.asList(
            "1password", "bitwarden", "keepass", "proton pass", "protonpass",
            "lastpass", "dashlane", "authy", "bank", "netbanking",
            "incognito", "inprivate", "private browsing", "credential manager"
    ));

    private static final File CONFIG_DIR = new File(System.getProperty("user.home", "."), ".proton");
    private static final File CONFIG_FILE = new File(CONFIG_DIR, "privacy_shield.properties");

    public static volatile boolean appScopedMode = false;
    public static volatile String scopedAppProc = "";
    public static volatile String scopedAppTitle = "";
    private static final List<String> excludedKeywords = Collections.synchronizedList(new ArrayList<>(DEFAULT_EXCLUDED_KEYWORDS));

    public static class VisibleWindow {
        public final String proc;
        public final String title;
        public final Rectangle bounds; // DPI-converted logical bounds

        public VisibleWindow(String proc, String title, Rectangle bounds) {
            this.proc = proc == null ? "" : proc;
            this.title = title == null ? "" : title;
            this.bounds = bounds == null ? new Rectangle() : bounds;
        }
    }

    public interface HostBridge {
        String[] getActiveWindowProcAndTitle();
        boolean isScreenOff();
        boolean isStreamAppScoped();
        String prettyProcessName(String proc);
        String shortLabel(String title);
        Rectangle primaryLogicalBounds();
        BufferedImage toRgb(BufferedImage img);
    }

    public static volatile HostBridge hostBridge;

    static {
        loadConfig();
    }

    public static final class CaptureVerdict {
        public final boolean allowed;
        public final String blockedReason;
        public final BufferedImage redactedImage;
        public final int redactedCount;

        private CaptureVerdict(boolean allowed, String blockedReason, BufferedImage redactedImage, int redactedCount) {
            this.allowed = allowed;
            this.blockedReason = blockedReason == null ? "" : blockedReason;
            this.redactedImage = redactedImage;
            this.redactedCount = redactedCount;
        }

        public static CaptureVerdict blocked(String reason) {
            return new CaptureVerdict(false, reason, null, 0);
        }

        public static CaptureVerdict allowed(BufferedImage img, int redactedCount) {
            return new CaptureVerdict(true, "", img, redactedCount);
        }
    }

    private PrivacyShield() {}

    public static synchronized void loadConfig() {
        Properties p = new Properties();
        if (CONFIG_FILE.isFile()) {
            try (InputStream in = new FileInputStream(CONFIG_FILE)) {
                p.load(in);
            } catch (Throwable ignored) {}
        }
        String raw = p.getProperty("excludedApps", "");
        if (!raw.trim().isEmpty()) {
            setExcludedKeywordsFromCsv(raw, false);
        } else {
            synchronized (excludedKeywords) {
                excludedKeywords.clear();
                excludedKeywords.addAll(DEFAULT_EXCLUDED_KEYWORDS);
            }
            saveConfig();
        }
        appScopedMode = "true".equalsIgnoreCase(p.getProperty("appScopedMode", "false").trim());
        scopedAppProc = p.getProperty("scopedAppProc", "").trim();
        scopedAppTitle = p.getProperty("scopedAppTitle", "").trim();
    }

    public static synchronized void saveConfig() {
        try {
            if (!CONFIG_DIR.isDirectory()) CONFIG_DIR.mkdirs();
            Properties p = new Properties();
            p.setProperty("excludedApps", getExcludedKeywordsCsv());
            p.setProperty("appScopedMode", appScopedMode ? "true" : "false");
            p.setProperty("scopedAppProc", scopedAppProc == null ? "" : scopedAppProc);
            p.setProperty("scopedAppTitle", scopedAppTitle == null ? "" : scopedAppTitle);
            try (OutputStream out = new FileOutputStream(CONFIG_FILE)) {
                p.store(out, "PROTON Privacy Shield configuration");
            }
        } catch (Throwable ignored) {}
    }

    public static String getExcludedKeywordsCsv() {
        synchronized (excludedKeywords) {
            return String.join(", ", excludedKeywords);
        }
    }

    public static void setExcludedKeywordsFromCsv(String csv) {
        setExcludedKeywordsFromCsv(csv, true);
    }

    private static void setExcludedKeywordsFromCsv(String csv, boolean persist) {
        List<String> next = new ArrayList<>();
        if (csv != null) {
            for (String part : csv.split("[,\\r\\n]+")) {
                String k = part.trim().toLowerCase(Locale.ROOT);
                if (!k.isEmpty() && !next.contains(k)) next.add(k);
            }
        }
        if (next.isEmpty()) next.addAll(DEFAULT_EXCLUDED_KEYWORDS);
        synchronized (excludedKeywords) {
            excludedKeywords.clear();
            excludedKeywords.addAll(next);
        }
        if (persist) saveConfig();
    }

    public static List<String> getExcludedKeywords() {
        synchronized (excludedKeywords) {
            return new ArrayList<>(excludedKeywords);
        }
    }

    public static void setAppScopedMode(boolean enabled, String procName, String title) {
        appScopedMode = enabled;
        if (enabled) {
            if (procName != null && !procName.trim().isEmpty()) scopedAppProc = procName.trim();
            if (title != null && !title.trim().isEmpty()) scopedAppTitle = title.trim();
        }
        saveConfig();
    }

    public static void lockToActiveForegroundApp() {
        String proc = "";
        String title = "";
        HostBridge hb = hostBridge;
        if (hb != null) {
            String[] info = hb.getActiveWindowProcAndTitle();
            if (info != null && info.length >= 2) {
                proc = info[0] == null ? "" : info[0];
                title = info[1] == null ? "" : info[1];
            }
        }
        setAppScopedMode(true, proc, title);
    }

    public static void clearAppScopedMode() {
        appScopedMode = false;
        saveConfig();
    }

    public static boolean isExcludedWindow(String procName, String windowTitle) {
        String p = procName == null ? "" : procName.toLowerCase(Locale.ROOT);
        String t = windowTitle == null ? "" : windowTitle.toLowerCase(Locale.ROOT);
        if (p.isEmpty() && t.isEmpty()) return false;
        synchronized (excludedKeywords) {
            for (String kw : excludedKeywords) {
                if (kw.isEmpty()) continue;
                if (p.contains(kw) || t.contains(kw)) return true;
            }
        }
        return false;
    }

    public static boolean isProtonOwnWindow(String procName, String windowTitle) {
        String t = windowTitle == null ? "" : windowTitle.toLowerCase(Locale.ROOT);
        return t.contains("proton ai") || t.contains("proton live") || t.contains("proton ide");
    }

    public static boolean isShellOrSystemWindow(String procName, String windowTitle) {
        String p = procName == null ? "" : procName.toLowerCase(Locale.ROOT);
        String t = windowTitle == null ? "" : windowTitle.toLowerCase(Locale.ROOT);
        return "explorer".equals(p) && (t.isEmpty() || "program manager".equals(t) || t.contains("taskbar"))
                || "shellexperiencehost".equals(p) || "searchhost".equals(p);
    }

    public static boolean isScopedAppMatch(String procName, String windowTitle) {
        if (!appScopedMode) return true;
        String sp = scopedAppProc == null ? "" : scopedAppProc.trim().toLowerCase(Locale.ROOT);
        String st = scopedAppTitle == null ? "" : scopedAppTitle.trim().toLowerCase(Locale.ROOT);
        if (sp.isEmpty() && st.isEmpty()) return true;
        String p = procName == null ? "" : procName.trim().toLowerCase(Locale.ROOT);
        String t = windowTitle == null ? "" : windowTitle.trim().toLowerCase(Locale.ROOT);
        if (!sp.isEmpty() && p.equals(sp)) return true;
        if (sp.isEmpty() && !st.isEmpty() && t.contains(st)) return true;
        return false;
    }

    public static String captureModeLabel() {
        HostBridge hb = hostBridge;
        if (hb != null && hb.isScreenOff()) return "Screen Off";
        if (appScopedMode || (hb != null && hb.isStreamAppScoped())) {
            String app;
            if (scopedAppProc != null && !scopedAppProc.isEmpty()) {
                app = hb != null ? hb.prettyProcessName(scopedAppProc) : scopedAppProc;
            } else if (scopedAppTitle != null && !scopedAppTitle.isEmpty()) {
                app = hb != null ? hb.shortLabel(scopedAppTitle) : scopedAppTitle;
            } else {
                app = "App";
            }
            return "App-Scoped (" + app + ")";
        }
        return "Full Screen";
    }

    public static CaptureVerdict redactScreenCapture(BufferedImage rawImg, Rectangle captureLogicalBounds,
                                                     String fgProc, String fgTitle,
                                                     List<? extends VisibleWindow> visibleWindows) {
        if (rawImg == null) return CaptureVerdict.blocked("No screen image available");
        if (isExcludedWindow(fgProc, fgTitle)) {
            String winName = (fgTitle != null && !fgTitle.isEmpty()) ? fgTitle
                    : ((fgProc != null && !fgProc.isEmpty()) ? fgProc : "Protected window");
            return CaptureVerdict.blocked("Privacy Shield active \u2014 " + winName + " hidden");
        }

        HostBridge hb = hostBridge;
        Rectangle cap = captureLogicalBounds != null ? captureLogicalBounds
                : (hb != null ? hb.primaryLogicalBounds()
                        : GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration().getBounds());
        BufferedImage out = hb != null ? hb.toRgb(rawImg) : fallbackToRgb(rawImg);
        if (visibleWindows == null || visibleWindows.isEmpty() || cap.width <= 0 || cap.height <= 0) {
            return CaptureVerdict.allowed(out, 0);
        }

        double scaleX = out.getWidth() / (double) Math.max(1, cap.width);
        double scaleY = out.getHeight() / (double) Math.max(1, cap.height);
        Graphics2D g2 = out.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);

        Area frontAllowed = new Area();
        int redactedCount = 0;

        for (VisibleWindow w : visibleWindows) {
            if (w == null || w.bounds == null || w.bounds.width < 24 || w.bounds.height < 24) continue;
            if (isProtonOwnWindow(w.proc, w.title) || isShellOrSystemWindow(w.proc, w.title)) continue;
            Rectangle inter = w.bounds.intersection(cap);
            if (inter.isEmpty() || inter.width < 12 || inter.height < 12) continue;

            int ix = (int) Math.round((inter.x - cap.x) * scaleX);
            int iy = (int) Math.round((inter.y - cap.y) * scaleY);
            int iw = Math.max(1, (int) Math.round(inter.width * scaleX));
            int ih = Math.max(1, (int) Math.round(inter.height * scaleY));
            Rectangle imgRect = new Rectangle(ix, iy, iw, ih);

            boolean mustRedact = isExcludedWindow(w.proc, w.title)
                    || (appScopedMode && !isScopedAppMatch(w.proc, w.title));

            if (mustRedact) {
                Area maskArea = new Area(imgRect);
                maskArea.subtract(frontAllowed);
                Rectangle visBox = maskArea.getBounds();
                if (!maskArea.isEmpty() && visBox.width >= 16 && visBox.height >= 16) {
                    Shape oldClip = g2.getClip();
                    g2.setClip(maskArea);
                    g2.setColor(new Color(0x06, 0x08, 0x0E));
                    g2.fill(maskArea);
                    g2.setColor(new Color(0x1E, 0x29, 0x3B));
                    g2.setStroke(new BasicStroke(1.5f));
                    g2.draw(visBox);
                    if (visBox.width >= 180 && visBox.height >= 36) {
                        g2.setFont(new Font("SansSerif", Font.BOLD, 12));
                        FontMetrics fm = g2.getFontMetrics();
                        String msg = "REDACTED \u00B7 PROTON PRIVACY SHIELD";
                        int tx = visBox.x + (visBox.width - fm.stringWidth(msg)) / 2;
                        int ty = visBox.y + (visBox.height + fm.getAscent() - fm.getDescent()) / 2;
                        g2.setColor(new Color(0x94, 0xA3, 0xB8));
                        g2.drawString(msg, Math.max(visBox.x + 8, tx), ty);
                    }
                    g2.setClip(oldClip);
                    redactedCount++;
                }
            } else {
                frontAllowed.add(new Area(imgRect));
            }
        }
        g2.dispose();
        return CaptureVerdict.allowed(out, redactedCount);
    }

    private static BufferedImage fallbackToRgb(BufferedImage src) {
        if (src.getType() == BufferedImage.TYPE_INT_RGB) return src;
        BufferedImage rgb = new BufferedImage(src.getWidth(), src.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        g.drawImage(src, 0, 0, null);
        g.dispose();
        return rgb;
    }
}
