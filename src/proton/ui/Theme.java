package proton.ui;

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
public final class Theme {
    public static final class AccentPreset {
        final String key;
        final String name;
        final Color accent;
        final Color accentBlue;
        final Color accentIndigo;
        final Color cyanBright;
        final Color activeTint;
        final Color ctaStart;
        final Color ctaEnd;
        final Color ctaText;
        final Color[] palA;
        final Color[] palB;

        AccentPreset(String key, String name, Color accent, Color accentBlue,
                     Color accentIndigo, Color cyanBright, Color activeTint,
                     Color ctaStart, Color ctaEnd, Color ctaText,
                     Color[] palA, Color[] palB) {
            this.key = key;
            this.name = name;
            this.accent = accent;
            this.accentBlue = accentBlue;
            this.accentIndigo = accentIndigo;
            this.cyanBright = cyanBright;
            this.activeTint = activeTint;
            this.ctaStart = ctaStart;
            this.ctaEnd = ctaEnd;
            this.ctaText = ctaText;
            this.palA = palA;
            this.palB = palB;
        }

        @Override public String toString() { return name; }
    }

    public static final AccentPreset[] PRESETS = {
        new AccentPreset(
            "sapphire", "Sapphire Blue",
            new Color(0x38BDF8), new Color(0x3B82F6), new Color(0x818CF8),
            new Color(0x22D3EE), new Color(0x7DD3FC),
            new Color(0x2563EB), new Color(0x4F46E5), Color.WHITE,
            new Color[]{ new Color(0xE0F2FE), new Color(0x38BDF8), new Color(0x3B82F6),
                         new Color(0x6366F1), new Color(0x818CF8), new Color(0x38BDF8) },
            new Color[]{ new Color(0xF0F9FF), new Color(0x22D3EE), new Color(0x6366F1),
                         new Color(0x818CF8), new Color(0x38BDF8), new Color(0x22D3EE) }
        ),
        new AccentPreset(
            "cyan", "Electric Cyan",
            new Color(0x22D3EE), new Color(0x06B6D4), new Color(0x67E8F9),
            new Color(0x67E8F9), new Color(0xA5F3FC),
            new Color(0x0891B2), new Color(0x06B6D4), Color.WHITE,
            new Color[]{ new Color(0xECFEFF), new Color(0x22D3EE), new Color(0x06B6D4),
                         new Color(0x38BDF8), new Color(0x67E8F9), new Color(0x22D3EE) },
            new Color[]{ new Color(0xF0FDFA), new Color(0x67E8F9), new Color(0x0EA5E9),
                         new Color(0x22D3EE), new Color(0x06B6D4), new Color(0x67E8F9) }
        ),
        new AccentPreset(
            "emerald", "Emerald",
            new Color(0x34D399), new Color(0x10B981), new Color(0x6EE7B7),
            new Color(0x6EE7B7), new Color(0xA7F3D0),
            new Color(0x059669), new Color(0x10B981), Color.WHITE,
            new Color[]{ new Color(0xECFDF5), new Color(0x34D399), new Color(0x10B981),
                         new Color(0x2DD4BF), new Color(0x6EE7B7), new Color(0x34D399) },
            new Color[]{ new Color(0xF0FDFA), new Color(0x6EE7B7), new Color(0x059669),
                         new Color(0x34D399), new Color(0x2DD4BF), new Color(0x6EE7B7) }
        ),
        new AccentPreset(
            "amethyst", "Amethyst Violet",
            new Color(0xA78BFA), new Color(0x7C3AED), new Color(0xC4B5FD),
            new Color(0xC084FC), new Color(0xDDD6FE),
            new Color(0x7C3AED), new Color(0x6D28D9), Color.WHITE,
            new Color[]{ new Color(0xF5F3FF), new Color(0xA78BFA), new Color(0x7C3AED),
                         new Color(0x8B5CF6), new Color(0xC4B5FD), new Color(0xA78BFA) },
            new Color[]{ new Color(0xFAF5FF), new Color(0xC084FC), new Color(0x6D28D9),
                         new Color(0xC4B5FD), new Color(0x7C3AED), new Color(0xC084FC) }
        ),
        new AccentPreset(
            "crimson", "Crimson Rose",
            new Color(0xFB7185), new Color(0xE11D48), new Color(0xFDA4AF),
            new Color(0xF43F5E), new Color(0xFECDD3),
            new Color(0xE11D48), new Color(0xBE123C), Color.WHITE,
            new Color[]{ new Color(0xFFF1F2), new Color(0xFB7185), new Color(0xE11D48),
                         new Color(0xF43F5E), new Color(0xFDA4AF), new Color(0xFB7185) },
            new Color[]{ new Color(0xFDF2F8), new Color(0xF43F5E), new Color(0xBE123C),
                         new Color(0xFDA4AF), new Color(0xFB7185), new Color(0xF43F5E) }
        ),
        new AccentPreset(
            "amber", "Amber Gold",
            new Color(0xFBBF24), new Color(0xD97706), new Color(0xFDE68A),
            new Color(0xF59E0B), new Color(0xFDE68A),
            new Color(0xD97706), new Color(0xB45309), Color.WHITE,
            new Color[]{ new Color(0xFFFBEB), new Color(0xFBBF24), new Color(0xD97706),
                         new Color(0xF59E0B), new Color(0xFDE68A), new Color(0xFBBF24) },
            new Color[]{ new Color(0xFEFCE8), new Color(0xF59E0B), new Color(0xB45309),
                         new Color(0xFDE68A), new Color(0xFBBF24), new Color(0xF59E0B) }
        ),
        new AccentPreset(
            "sunset", "Sunset Orange",
            new Color(0xFB923C), new Color(0xEA580C), new Color(0xFDBA74),
            new Color(0xF97316), new Color(0xFED7AA),
            new Color(0xEA580C), new Color(0xC2410C), Color.WHITE,
            new Color[]{ new Color(0xFFF7ED), new Color(0xFB923C), new Color(0xEA580C),
                         new Color(0xF97316), new Color(0xFDBA74), new Color(0xFB923C) },
            new Color[]{ new Color(0xFEF2F2), new Color(0xF97316), new Color(0xC2410C),
                         new Color(0xFDBA74), new Color(0xFB923C), new Color(0xF97316) }
        ),
        new AccentPreset(
            "silver", "Monochrome Silver",
            new Color(0xF4F4F5), new Color(0xA1A1AA), new Color(0xD4D4D8),
            new Color(0xE4E4E7), new Color(0xD4D4D8),
            new Color(0xF4F4F5), new Color(0xD4D4D8), new Color(0x08090F),
            new Color[]{ new Color(0xFFFFFF), new Color(0xF4F4F5), new Color(0xA1A1AA),
                         new Color(0xD4D4D8), new Color(0x71717A), new Color(0xF4F4F5) },
            new Color[]{ new Color(0xFAFAFA), new Color(0xE4E4E7), new Color(0x71717A),
                         new Color(0xD4D4D8), new Color(0xA1A1AA), new Color(0xE4E4E7) }
        )
    };

    static final Color BG            = new Color(0x08090F);
    static final Color CHROME_BG     = new Color(0x0A0C14);
    static final Color SURFACE       = new Color(0x11131D);
    static final Color ELEVATED      = new Color(0x181B29);
    static final Color BORDER        = new Color(0x252A3D);
    static final Color BORDER_HOVER  = new Color(0x333B54);
    static volatile Color BORDER_FOCUS = alpha(PRESETS[0].accent, 0.55);
    public static final Color TEXT          = new Color(0xF8FAFC);
    public static final Color TEXT2         = new Color(0x94A3B8);
    public static final Color TEXT3         = new Color(0x64748B);
    static final Color TEXT_DIM      = new Color(0x64748B);
    static final Color GREY          = new Color(0x475569);
    static final Color CAPTION_TEXT  = new Color(0xE4E8F5);
    static final Color COMPOSER_TEXT = new Color(0xF1F5F9);
    static final Color BTN_SEC_TEXT  = new Color(0xE2E8F0);
    public static volatile Color ACCENT        = PRESETS[0].accent;
    static volatile Color ACCENT_BLUE   = PRESETS[0].accentBlue;
    static volatile Color ACCENT_INDIGO = PRESETS[0].accentIndigo;
    static volatile Color CYAN_BRIGHT   = PRESETS[0].cyanBright;
    static volatile Color ACTIVE_TINT   = PRESETS[0].activeTint;
    static volatile Color CTA_START     = PRESETS[0].ctaStart;
    static volatile Color CTA_END       = PRESETS[0].ctaEnd;
    static volatile Color CTA_TEXT      = PRESETS[0].ctaText;
    static final Color OK            = new Color(0x34D399);
    static final Color ERR           = new Color(0xEF4444);

    public static volatile Color[] PAL_A = PRESETS[0].palA;
    public static volatile Color[] PAL_B = PRESETS[0].palB;
    static final float[] PAL_FR = {0f, 0.22f, 0.44f, 0.64f, 0.84f, 1f};
    static volatile AccentPreset currentPreset = PRESETS[0];

    static {
        loadSavedAccent();
    }

    static AccentPreset findPreset(String keyOrName) {
        if (keyOrName == null) return PRESETS[0];
        String q = keyOrName.trim();
        for (AccentPreset p : PRESETS) {
            if (p.key.equalsIgnoreCase(q) || p.name.equalsIgnoreCase(q)) return p;
        }
        return PRESETS[0];
    }

    static void applyPreset(String keyOrName, boolean persist) {
        applyPreset(findPreset(keyOrName), persist);
    }

    static void applyPreset(AccentPreset preset, boolean persist) {
        if (preset == null) preset = PRESETS[0];
        currentPreset = preset;
        ACCENT        = preset.accent;
        ACCENT_BLUE   = preset.accentBlue;
        ACCENT_INDIGO = preset.accentIndigo;
        CYAN_BRIGHT   = preset.cyanBright;
        ACTIVE_TINT   = preset.activeTint;
        CTA_START     = preset.ctaStart;
        CTA_END       = preset.ctaEnd;
        CTA_TEXT      = preset.ctaText;
        BORDER_FOCUS  = alpha(preset.accent, 0.55);
        PAL_A         = preset.palA;
        PAL_B         = preset.palB;
        if (persist) saveAccent(preset.key);
        SwingUtilities.invokeLater(Theme::refreshOpenWindows);
    }

    private static File themeFile() {
        return new File(new File(System.getProperty("user.home"), ".proton"), "theme.properties");
    }

    private static File legacyPrefsFile() {
        return new File(System.getProperty("user.home"), ".proton-ai.properties");
    }

    public static void loadSavedAccent() {
        String key = null;
        try {
            File tf = themeFile();
            if (tf.isFile()) {
                Properties pr = new Properties();
                try (FileInputStream in = new FileInputStream(tf)) { pr.load(in); }
                key = pr.getProperty("accent");
            }
            if ((key == null || key.trim().isEmpty()) && legacyPrefsFile().isFile()) {
                Properties pr = new Properties();
                try (FileInputStream in = new FileInputStream(legacyPrefsFile())) { pr.load(in); }
                key = pr.getProperty("theme.accent");
            }
        } catch (Throwable ignored) {}
        AccentPreset p = findPreset(key);
        currentPreset = p;
        ACCENT        = p.accent;
        ACCENT_BLUE   = p.accentBlue;
        ACCENT_INDIGO = p.accentIndigo;
        CYAN_BRIGHT   = p.cyanBright;
        ACTIVE_TINT   = p.activeTint;
        CTA_START     = p.ctaStart;
        CTA_END       = p.ctaEnd;
        CTA_TEXT      = p.ctaText;
        BORDER_FOCUS  = alpha(p.accent, 0.55);
        PAL_A         = p.palA;
        PAL_B         = p.palB;
    }

    private static void saveAccent(String key) {
        try {
            File tf = themeFile();
            File dir = tf.getParentFile();
            if (dir != null && !dir.isDirectory()) dir.mkdirs();
            Properties pr = new Properties();
            if (tf.isFile()) {
                try (FileInputStream in = new FileInputStream(tf)) { pr.load(in); } catch (Throwable ignored) {}
            }
            pr.setProperty("accent", key);
            try (FileOutputStream out = new FileOutputStream(tf)) { pr.store(out, "PROTON AI theme"); }
        } catch (Throwable ignored) {}
        try { Prefs.setString("theme.accent", key); } catch (Throwable ignored) {}
    }

    private static void refreshOpenWindows() {
        try {
            ProtonTray.refreshTheme();
            for (Window w : Window.getWindows()) {
                if (w == null) continue;
                if (w instanceof ProtonFrame) ((ProtonFrame) w).refreshThemeColors();
                else if (w instanceof ProtonIDE) ((ProtonIDE) w).refreshThemeColors();
                w.repaint();
            }
        } catch (Throwable ignored) {}
    }

    static Color mix(Color a, Color b, float t) {
        if (t < 0) t = 0; else if (t > 1) t = 1;
        return new Color(
            clamp255(a.getRed()   + (b.getRed()   - a.getRed())   * t),
            clamp255(a.getGreen() + (b.getGreen() - a.getGreen()) * t),
            clamp255(a.getBlue()  + (b.getBlue()  - a.getBlue())  * t),
            clamp255(a.getAlpha() + (b.getAlpha() - a.getAlpha()) * t));
    }
    static int clamp255(double v) {
        int i = (int) Math.round(v);
        return i < 0 ? 0 : i > 255 ? 255 : i;
    }
    static Color alpha(Color c, double a) {
        if (a < 0) a = 0; else if (a > 1) a = 1;
        return new Color(c.getRed(), c.getGreen(), c.getBlue(), (int) (a * 255));
    }
    static Color[] palette(float t) {
        Color[] out = new Color[PAL_A.length];
        for (int i = 0; i < out.length; i++) out[i] = mix(PAL_A[i], PAL_B[i], t);
        return out;
    }
}

final class Fnt {
    static final String FAM;
    static {
        String pick = "SansSerif";
        try {
            String[] prefer = {"Inter", "Plus Jakarta Sans", "Segoe UI",
                               "SF Pro Text", "Helvetica Neue", "SansSerif"};
            List<String> avail = Arrays.asList(
                GraphicsEnvironment.getLocalGraphicsEnvironment()
                                   .getAvailableFontFamilyNames());
            for (String p : prefer) if (avail.contains(p)) { pick = p; break; }
        } catch (Throwable ignored) {}
        FAM = pick;
    }
    static Font get(int style, float size) {
        float clamped = Math.max(9f, size);
        int rounded = Math.round(clamped);
        if (Math.abs(clamped - rounded) < 0.05f) {
            return new Font(FAM, style, rounded);
        }
        return new Font(FAM, style, rounded).deriveFont(clamped);
    }
}

final class UiKit {
    static Graphics2D aa(Graphics g) {
        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        return g2;
    }

    static Graphics2D aaLcd(Graphics g) {
        Graphics2D g2 = aa(g);
        try {
            g2.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_LCD_HRGB);
        } catch (Throwable ignored) {}
        return g2;
    }

    static void paintCloseX(Graphics2D g2, float cx, float cy, float r, Color col, float stroke) {
        g2.setColor(col);
        g2.setStroke(new BasicStroke(stroke, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new Line2D.Float(cx - r, cy - r, cx + r, cy + r));
        g2.draw(new Line2D.Float(cx + r, cy - r, cx - r, cy + r));
    }

    static List<File> openNativeFilePicker(Component parent, boolean multiSelect) {
        return openNativeFilePicker(parent, multiSelect, null);
    }

    static List<File> openNativeFilePicker(Component parent, boolean multiSelect, File initDir) {
        Window owner = parent instanceof Window ? (Window) parent
                : (parent != null ? SwingUtilities.getWindowAncestor(parent) : null);
        return NativeFilePicker.pickFiles(owner, multiSelect, initDir);
    }
}

final class Icons {
    private static AffineTransform unit(double cx, double cy, double size) {
        double sc = size / 24.0;
        AffineTransform t = new AffineTransform();
        t.translate(cx - 12 * sc, cy - 12 * sc);
        t.scale(sc, sc);
        return t;
    }

    static void mic(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new RoundRectangle2D.Double(9, 2.6, 6, 11, 6, 6));
        g2.draw(new Arc2D.Double(5.5, 5.0, 13, 13, 180, 180, Arc2D.OPEN));
        g2.draw(new Line2D.Double(12, 18, 12, 21.4));
        g2.setTransform(old);
    }
    static void spark(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        Path2D p = new Path2D.Double();
        p.moveTo(12, 3.4); p.lineTo(14, 8.7); p.lineTo(19.3, 10.7);
        p.lineTo(14, 12.7); p.lineTo(12, 18); p.lineTo(10, 12.7);
        p.lineTo(4.7, 10.7); p.lineTo(10, 8.7); p.closePath();
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(p);
        g2.setTransform(old);
    }
    static void clock(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new Ellipse2D.Double(3.4, 3.4, 17.2, 17.2));
        g2.draw(new Line2D.Double(12, 7.4, 12, 12));
        g2.draw(new Line2D.Double(12, 12, 15, 13.9));
        g2.setTransform(old);
    }
    static void gear(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new Ellipse2D.Double(9, 9, 6, 6));
        double[][] sp = {
            {12,2.8,12,5.1},{12,18.9,12,21.2},{21.2,12,18.9,12},{5.1,12,2.8,12},
            {18.5,5.5,16.9,7.1},{7.1,16.9,5.5,18.5},{18.5,18.5,16.9,16.9},{7.1,7.1,5.5,5.5}
        };
        for (double[] a : sp) g2.draw(new Line2D.Double(a[0], a[1], a[2], a[3]));
        g2.setTransform(old);
    }
    static void panel(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new RoundRectangle2D.Double(3, 4.5, 18, 15, 7, 7));
        g2.draw(new Line2D.Double(9.5, 4.5, 9.5, 19.5));
        g2.setTransform(old);
    }
    static void arrow(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new Line2D.Double(5, 12, 18, 12));
        Path2D p = new Path2D.Double();
        p.moveTo(13, 6.5); p.lineTo(18.5, 12); p.lineTo(13, 17.5);
        g2.draw(p);
        g2.setTransform(old);
    }
    static void clip(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        Path2D p = new Path2D.Double();
        p.moveTo(16.5, 7.5); p.lineTo(16.5, 15);
        p.curveTo(16.5, 17.5, 14.5, 19.5, 12, 19.5);
        p.curveTo(9.5, 19.5, 7.5, 17.5, 7.5, 15);
        p.lineTo(7.5, 8.5);
        p.curveTo(7.5, 7, 8.6, 5.9, 10, 5.9);
        p.curveTo(11.4, 5.9, 12.5, 7, 12.5, 8.5);
        p.lineTo(12.5, 15.5);
        p.curveTo(12.5, 16.4, 11.9, 17, 11, 17);
        p.curveTo(10.1, 17, 9.5, 16.4, 9.5, 15.5);
        p.lineTo(9.5, 9);
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(p);
        g2.setTransform(old);
    }
    static void crop(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        // Left-top bracket
        Path2D p1 = new Path2D.Double();
        p1.moveTo(6.5, 3.0); p1.lineTo(6.5, 16.0);
        p1.quadTo(6.5, 17.5, 8.0, 17.5);
        p1.lineTo(21.0, 17.5);
        g2.draw(p1);
        // Right-bottom bracket
        Path2D p2 = new Path2D.Double();
        p2.moveTo(3.0, 6.5); p2.lineTo(16.0, 6.5);
        p2.quadTo(17.5, 6.5, 17.5, 8.0);
        p2.lineTo(17.5, 21.0);
        g2.draw(p2);
        // Tiny crosshair center spark
        g2.draw(new Line2D.Double(12.0, 10.2, 12.0, 13.8));
        g2.draw(new Line2D.Double(10.2, 12.0, 13.8, 12.0));
        g2.setTransform(old);
    }
    static void clipboardAction(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new RoundRectangle2D.Double(5.2, 5.2, 13.6, 15.6, 3.2, 3.2));
        g2.draw(new RoundRectangle2D.Double(8.6, 3.0, 6.8, 3.2, 1.6, 1.6));
        g2.draw(new Line2D.Double(8.6, 11.2, 15.4, 11.2));
        g2.draw(new Line2D.Double(8.6, 15.0, 13.2, 15.0));
        g2.setTransform(old);
    }
    static void assistantBot(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new Line2D.Double(12, 3.2, 12, 6.0));
        g2.fill(new Ellipse2D.Double(10.8, 2.2, 2.4, 2.4));
        g2.draw(new RoundRectangle2D.Double(4.2, 6.2, 15.6, 11.2, 4.4, 4.4));
        // Subtle pointer tail on bottom-left
        Path2D tail = new Path2D.Double();
        tail.moveTo(7.4, 17.4); tail.lineTo(5.6, 20.6); tail.lineTo(10.6, 17.4);
        g2.draw(tail);
        // Side ears & eyes
        g2.draw(new Line2D.Double(2.6, 10.2, 4.2, 10.2));
        g2.draw(new Line2D.Double(19.8, 10.2, 21.4, 10.2));
        g2.fill(new Ellipse2D.Double(8.2, 10.5, 2.0, 2.2));
        g2.fill(new Ellipse2D.Double(13.8, 10.5, 2.0, 2.2));
        g2.setTransform(old);
    }
    static void waveform(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        double[] xs = {4.4, 8.2, 12.0, 15.8, 19.6};
        double[] hs = {4.6, 10.4, 15.6, 9.8, 4.6};
        for (int i = 0; i < xs.length; i++) {
            g2.draw(new Line2D.Double(xs[i], 12.0 - hs[i] * 0.5, xs[i], 12.0 + hs[i] * 0.5));
        }
        g2.setTransform(old);
    }
    static void codeBrackets(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        Path2D l = new Path2D.Double();
        l.moveTo(8.5, 7.2); l.lineTo(3.6, 12.0); l.lineTo(8.5, 16.8);
        g2.draw(l);
        Path2D r = new Path2D.Double();
        r.moveTo(15.5, 7.2); r.lineTo(20.4, 12.0); r.lineTo(15.5, 16.8);
        g2.draw(r);
        g2.draw(new Line2D.Double(13.5, 5.8, 10.5, 18.2));
        g2.setTransform(old);
    }
    static void terminalBox(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new RoundRectangle2D.Double(3.0, 4.2, 18.0, 15.6, 4.0, 4.0));
        Path2D prompt = new Path2D.Double();
        prompt.moveTo(7.2, 9.2); prompt.lineTo(10.6, 12.0); prompt.lineTo(7.2, 14.8);
        g2.draw(prompt);
        g2.draw(new Line2D.Double(12.2, 14.8, 16.4, 14.8));
        g2.setTransform(old);
    }
    static void scissors(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new Ellipse2D.Double(4.0, 14.0, 5.4, 5.4));
        g2.draw(new Ellipse2D.Double(4.0, 4.6, 5.4, 5.4));
        g2.draw(new Line2D.Double(8.6, 8.8, 19.6, 17.6));
        g2.draw(new Line2D.Double(8.6, 15.2, 19.6, 6.4));
        g2.setTransform(old);
    }
    static void skillBadge(Graphics2D g2, double cx, double cy, double size, Color c, float sw) {
        AffineTransform old = g2.getTransform();
        g2.transform(unit(cx, cy, size));
        g2.setColor(c);
        g2.setStroke(new BasicStroke(sw, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g2.draw(new Ellipse2D.Double(6.4, 3.6, 11.2, 11.2));
        g2.fill(new Ellipse2D.Double(10.8, 8.0, 2.4, 2.4));
        Path2D ribbon = new Path2D.Double();
        ribbon.moveTo(8.6, 13.8); ribbon.lineTo(7.4, 20.4); ribbon.lineTo(12.0, 18.0);
        ribbon.lineTo(16.6, 20.4); ribbon.lineTo(15.4, 13.8);
        g2.draw(ribbon);
        g2.setTransform(old);
    }
}
