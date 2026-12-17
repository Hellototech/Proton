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
public final class Attachment {
    public static final int MAX_TEXT_BYTES = 122_880;
    private static final Set<String> IMAGE_EXTS = new HashSet<>(Arrays.asList(
            "png", "jpg", "jpeg", "webp", "bmp", "gif"));
    private static final Set<String> CODE_EXTS = new HashSet<>(Arrays.asList(
            "java", "py", "c", "h", "cpp", "cc", "hpp", "html", "htm", "css", "scss",
            "js", "jsx", "mjs", "cjs", "ts", "tsx", "json", "xml", "sql",
            "bat", "cmd", "ps1", "sh", "bash", "go", "rs", "cs", "kt"));
    private static final Set<String> TEXT_EXTS = new HashSet<>(Arrays.asList(
            "csv", "txt", "md", "log", "yml", "yaml"));

    public final boolean isImage;
    public final boolean isDirectory;
    public final String name;
    public final String ext;
    public final File file;
    public final BufferedImage image;
    public final String textContent;
    public final boolean truncated;
    public final long fileSizeBytes;
    public final int folderFileCount;
    private BufferedImage cachedThumb;

    private Attachment(boolean isImage, boolean isDirectory, String name, String ext, File file,
                       BufferedImage image, String textContent, boolean truncated,
                       long fileSizeBytes, int folderFileCount) {
        this.isImage = isImage;
        this.isDirectory = isDirectory;
        this.name = (name == null || name.isEmpty()) ? (isImage ? "image.png" : "file.txt") : name;
        this.ext = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        this.file = file;
        this.image = image;
        this.textContent = textContent;
        this.truncated = truncated;
        this.fileSizeBytes = Math.max(0L, fileSizeBytes);
        this.folderFileCount = Math.max(0, folderFileCount);
    }

    public static String formatBytes(long bytes) {
        if (bytes < 1024L) return bytes + " B";
        if (bytes < 1024L * 1024L) return String.format(Locale.ENGLISH, "%.1f KB", bytes / 1024.0);
        return String.format(Locale.ENGLISH, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    public String pillLabel() {
        if (isDirectory) {
            return name + " (" + folderFileCount + (folderFileCount == 1 ? " file)" : " files)");
        }
        if (fileSizeBytes > 0L) {
            return name + " (" + formatBytes(fileSizeBytes) + ")";
        }
        return name;
    }

    public static String extOf(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        return dot >= 0 ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    public static boolean isSupportedImageExt(String ext) {
        return ext != null && IMAGE_EXTS.contains(ext.toLowerCase(Locale.ROOT));
    }

    public static boolean isCodeExt(String ext) {
        return ext != null && CODE_EXTS.contains(ext.toLowerCase(Locale.ROOT));
    }

    public static boolean isSupportedTextExt(String ext) {
        if (ext == null) return false;
        String e = ext.toLowerCase(Locale.ROOT);
        return CODE_EXTS.contains(e) || TEXT_EXTS.contains(e);
    }

    public static BufferedImage toBufferedImage(Image img) {
        if (img == null) return null;
        if (img instanceof BufferedImage) return (BufferedImage) img;
        ImageIcon icon = new ImageIcon(img);
        int w = img.getWidth(icon.getImageObserver());
        int h = img.getHeight(icon.getImageObserver());
        if (w <= 0) w = icon.getIconWidth();
        if (h <= 0) h = icon.getIconHeight();
        if (w <= 0 || h <= 0) return null;
        BufferedImage bi = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = bi.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.drawImage(img, 0, 0, null);
        g2.dispose();
        return bi;
    }

    public static Attachment forImage(String name, Image img) {
        BufferedImage bi = toBufferedImage(img);
        if (bi == null) return null;
        return new Attachment(true, false, name, "png", null, bi, null, false, 0L, 0);
    }

    public static Attachment fromFile(File f) {
        if (f == null || !f.canRead()) return null;
        if (f.isDirectory()) {
            try {
                DocReaderKit.FolderSummary fs = DocReaderKit.readFolder(f.toPath(), "");
                if (fs.totalReadableFiles <= 0) return null;
                return new Attachment(false, true, fs.folderName, "folder", f,
                        null, fs.contextText, false, 0L, fs.totalReadableFiles);
            } catch (Throwable ignored) { return null; }
        }
        if (!f.isFile()) return null;
        String ext = extOf(f.getName());
        long size = f.length();
        try {
            if (isSupportedImageExt(ext)) {
                BufferedImage img = ImageIO.read(f);
                if (img == null) return null;
                return new Attachment(true, false, f.getName(), ext, f, img, null, false, size, 0);
            }
            if (DocReaderKit.isSupportedDocumentExt(ext)) {
                String txt = DocReaderKit.readFile(f.toPath(), "");
                boolean trunc = txt.length() > MAX_TEXT_BYTES;
                if (trunc) txt = txt.substring(0, MAX_TEXT_BYTES);
                return new Attachment(false, false, f.getName(), ext, f, null, txt, trunc, size, 0);
            }
            if (isSupportedTextExt(ext) || (ext.isEmpty() && size <= 512_000L)) {
                byte[] all = Files.readAllBytes(f.toPath());
                int checkLen = Math.min(all.length, 4096);
                for (int i = 0; i < checkLen; i++) {
                    if (all[i] == 0) return null; // binary file
                }
                boolean trunc = all.length > MAX_TEXT_BYTES;
                int len = trunc ? MAX_TEXT_BYTES : all.length;
                String txt = new String(all, 0, len, StandardCharsets.UTF_8);
                return new Attachment(false, false, f.getName(), ext.isEmpty() ? "txt" : ext, f, null, txt, trunc, size, 0);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public boolean isCodeFile() {
        return !isImage && !isDirectory && isCodeExt(ext);
    }

    public Color dotColor() {
        if (isDirectory) return new Color(0xF59E0B);
        if ("docx".equals(ext)) return new Color(0x3B82F6);
        if ("xlsx".equals(ext)) return new Color(0x10B981);
        if ("pptx".equals(ext)) return new Color(0xF97316);
        if ("pdf".equals(ext)) return new Color(0xEF4444);
        if ("java".equals(ext)) return new Color(0xF97316);
        if ("py".equals(ext)) return new Color(0xFACC15);
        if ("html".equals(ext) || "htm".equals(ext)) return new Color(0xFB7185);
        if ("css".equals(ext) || "scss".equals(ext)) return new Color(0x38BDF8);
        if ("js".equals(ext) || "jsx".equals(ext) || "mjs".equals(ext) || "cjs".equals(ext)) return new Color(0xFBBF24);
        if ("ts".equals(ext) || "tsx".equals(ext)) return new Color(0x60A5FA);
        if ("c".equals(ext) || "h".equals(ext) || "cpp".equals(ext) || "cc".equals(ext) || "hpp".equals(ext)) return new Color(0xA78BFA);
        if ("sql".equals(ext) || "csv".equals(ext)) return new Color(0x34D399);
        if ("json".equals(ext) || "xml".equals(ext)) return new Color(0x22D3EE);
        if ("bat".equals(ext) || "cmd".equals(ext) || "ps1".equals(ext) || "sh".equals(ext)) return new Color(0x2DD4BF);
        return new Color(0x94A3B8);
    }

    public BufferedImage previewThumb(int size) {
        if (!isImage || image == null) return null;
        if (cachedThumb != null && cachedThumb.getWidth() == size) return cachedThumb;
        int iw = image.getWidth(), ih = image.getHeight();
        int sq = Math.max(1, Math.min(iw, ih));
        int sx = Math.max(0, (iw - sq) / 2);
        int sy = Math.max(0, (ih - sq) / 2);
        BufferedImage out = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g2 = out.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.setClip(new RoundRectangle2D.Float(0, 0, size, size, 8f, 8f));
        g2.drawImage(image, 0, 0, size, size, sx, sy, sx + sq, sy + sq, null);
        g2.dispose();
        cachedThumb = out;
        return out;
    }

    public BufferedImage preparedImageForVision() {
        if (image == null) return null;
        int w = image.getWidth(), h = image.getHeight();
        int longest = Math.max(w, h);
        if (longest <= 1920) return image;
        double scale = 1920.0 / longest;
        int nw = Math.max(1, (int) Math.round(w * scale));
        int nh = Math.max(1, (int) Math.round(h * scale));
        BufferedImage scaled = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = scaled.createGraphics();
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2.drawImage(image, 0, 0, nw, nh, null);
        g2.dispose();
        return scaled;
    }

    public String encodeBase64ForVision(String[] mimeOut) throws IOException {
        BufferedImage prep = preparedImageForVision();
        if (prep == null) throw new IOException("null image");
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageIO.write(prep, "png", bos);
        byte[] bytes = bos.toByteArray();
        if (bytes.length <= 3_500_000) {
            if (mimeOut != null && mimeOut.length > 0) mimeOut[0] = "image/png";
            return Base64.getEncoder().encodeToString(bytes);
        }
        bos.reset();
        BufferedImage rgb = new BufferedImage(prep.getWidth(), prep.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g2 = rgb.createGraphics();
        g2.drawImage(prep, 0, 0, null);
        g2.dispose();
        ImageIO.write(rgb, "jpg", bos);
        if (mimeOut != null && mimeOut.length > 0) mimeOut[0] = "image/jpeg";
        return Base64.getEncoder().encodeToString(bos.toByteArray());
    }
}
