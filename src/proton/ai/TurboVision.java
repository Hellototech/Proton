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
import javax.imageio.plugins.jpeg.JPEGImageWriteParam;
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
public final class TurboVision {
    public static final int   MAX_VISION_WIDTH = 1280;
    public static final float JPEG_QUALITY     = 0.78f;
    private static volatile Robot sharedCaptureRobot;

    public static final class EncodedFrame {
        public byte[] jpegBytes = new byte[0];
        public BufferedImage scaledImage;
        public int origW, origH;
        public int scaledW, scaledH;
        public int offsetX, offsetY;
        public double scaleX = 1.0, scaleY = 1.0;
        public double sizeKb;
        public boolean croppedToWindow;
    }

    private static synchronized Robot getCaptureRobot() throws AWTException {
        if (sharedCaptureRobot == null) sharedCaptureRobot = new Robot();
        return sharedCaptureRobot;
    }

    public static Rectangle chooseCaptureBounds(Rectangle activeWinBounds, Rectangle virtualBounds, boolean forceFullScreen) {
        Rectangle vb = virtualBounds != null ? new Rectangle(virtualBounds) : Brain.virtualBounds();
        if (!forceFullScreen && activeWinBounds != null
                && activeWinBounds.width >= 300 && activeWinBounds.height >= 200) {
            Rectangle cropped = activeWinBounds.intersection(vb);
            if (cropped.width >= 300 && cropped.height >= 200) return cropped;
        }
        return vb;
    }

    public static BufferedImage captureScreenRegion(Rectangle region) throws Exception {
        Rectangle r = region != null ? region : Brain.virtualBounds();
        boolean tw = Brain.uiBridge != null && Brain.uiBridge.suspendMemoryToast();
        boolean pw = Brain.uiBridge != null && Brain.uiBridge.suspendActionPill();
        try {
            return getCaptureRobot().createScreenCapture(r);
        } finally {
            if (pw && Brain.uiBridge != null) Brain.uiBridge.resumeActionPill();
            if (tw && Brain.uiBridge != null) Brain.uiBridge.resumeMemoryToast();
        }
    }

    public static BufferedImage toRgb(BufferedImage src) {
        if (src == null) return null;
        if (src.getType() == BufferedImage.TYPE_INT_RGB) return src;
        BufferedImage rgb = new BufferedImage(Math.max(1, src.getWidth()), Math.max(1, src.getHeight()), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = rgb.createGraphics();
        g.drawImage(src, 0, 0, null);
        g.dispose();
        return rgb;
    }

    public static BufferedImage scaleDownMaxWidth(BufferedImage src, int maxWidth) {
        if (src == null) return null;
        int mw = maxWidth > 0 ? maxWidth : MAX_VISION_WIDTH;
        if (src.getWidth() <= mw) return toRgb(src);
        int nw = mw;
        int nh = Math.max(1, (int) Math.round(src.getHeight() * (double) mw / Math.max(1, src.getWidth())));
        BufferedImage dst = new BufferedImage(nw, nh, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = dst.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(src, 0, 0, nw, nh, null);
        g.dispose();
        return dst;
    }

    /** Paints crisp Set-of-Mark numbered badges ([1], [2], ...) at element corners on a downscaled frame. */
    public static void drawSoMBadges(BufferedImage target, List<UiaBridge.UiaElement> els,
                              int offsetX, int offsetY, double scaleX, double scaleY) {
        if (target == null || els == null || els.isEmpty()) return;
        Graphics2D g = target.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        Font badgeFont = new Font("SansSerif", Font.BOLD, 10);
        g.setFont(badgeFont);
        FontMetrics fm = g.getFontMetrics();
        int W = target.getWidth(), H = target.getHeight();
        double sx = scaleX > 0.01 ? scaleX : 1.0;
        double sy = scaleY > 0.01 ? scaleY : 1.0;

        int limit = Math.min(125, els.size());
        for (int i = 0; i < limit; i++) {
            UiaBridge.UiaElement e = els.get(i);
            if (e == null || e.bounds == null) continue;
            int ex = (int) Math.round((e.bounds.x - offsetX) / sx);
            int ey = (int) Math.round((e.bounds.y - offsetY) / sy);
            int ew = Math.max(4, (int) Math.round(e.bounds.width / sx));
            int eh = Math.max(4, (int) Math.round(e.bounds.height / sy));
            if (ex + ew < 0 || ey + eh < 0 || ex >= W || ey >= H) continue;

            // Subtle target outline so the badge unambiguously anchors the control
            int rx = Math.max(0, ex), ry = Math.max(0, ey);
            int rw = Math.min(W - rx - 1, ew), rh = Math.min(H - ry - 1, eh);
            Color borderCol = e.isTaskbar ? new Color(251, 191, 36, 220) : new Color(56, 189, 248, 220);
            if (rw >= 6 && rh >= 6) {
                g.setColor(new Color(borderCol.getRed(), borderCol.getGreen(), borderCol.getBlue(), 120));
                g.setStroke(new BasicStroke(1.0f));
                g.drawRoundRect(rx, ry, rw, rh, 4, 4);
            }

            String tag = (e.tag != null && !e.tag.isEmpty()) ? e.tag : String.valueOf(e.id);
            int tw = fm.stringWidth(tag) + 8;
            int th = 14;
            int bx = Math.max(1, Math.min(W - tw - 1, ex));
            int by = Math.max(1, Math.min(H - th - 1, ey - 2));

            g.setColor(new Color(8, 11, 20, 234));
            g.fillRoundRect(bx, by, tw, th, 6, 6);
            g.setColor(borderCol);
            g.setStroke(new BasicStroke(1.0f));
            g.drawRoundRect(bx, by, tw, th, 6, 6);
            g.setColor(new Color(248, 250, 252));
            g.drawString(tag, bx + 4, by + 11);
        }
        g.dispose();
    }

    /** Draws subtle 4x4 normalized grid & center crosshair onto a 480x480 zoomed crop for Nemotron precision. */
    public static void drawZoomGrid(BufferedImage crop) {
        if (crop == null) return;
        Graphics2D g = crop.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int W = crop.getWidth(), H = crop.getHeight();
        g.setColor(new Color(56, 189, 248, 55));
        g.setStroke(new BasicStroke(1.0f));
        for (int k = 1; k <= 3; k++) {
            int gx = (W * k) / 4;
            int gy = (H * k) / 4;
            g.drawLine(gx, 0, gx, H);
            g.drawLine(0, gy, W, gy);
        }
        int cx = W / 2, cy = H / 2;
        g.setColor(new Color(251, 191, 36, 175));
        g.drawLine(cx - 12, cy, cx + 12, cy);
        g.drawLine(cx, cy - 12, cx, cy + 12);
        g.dispose();
    }

    /** Draws subtle 3x3 crosshair reference grid onto a 384x384 Sniper Zoom crop. */
    public static void drawGrid3x3(BufferedImage crop) {
        if (crop == null) return;
        Graphics2D g = crop.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        int W = crop.getWidth(), H = crop.getHeight();
        g.setColor(new Color(56, 189, 248, 72));
        g.setStroke(new BasicStroke(1.0f));
        for (int k = 1; k <= 2; k++) {
            int gx = (W * k) / 3;
            int gy = (H * k) / 3;
            g.drawLine(gx, 0, gx, H);
            g.drawLine(0, gy, W, gy);
        }
        int cx = W / 2, cy = H / 2;
        g.setColor(new Color(168, 85, 247, 195));
        g.drawLine(cx - 14, cy, cx + 14, cy);
        g.drawLine(cx, cy - 14, cx, cy + 14);
        g.drawOval(cx - 7, cy - 7, 14, 14);
        g.dispose();
    }

    public static byte[] encodeJpeg(BufferedImage img, float quality) throws IOException {
        BufferedImage rgb = toRgb(img);
        float q = Math.max(0.15f, Math.min(0.95f, quality));
        ByteArrayOutputStream baos = new ByteArrayOutputStream(65536);
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("jpeg");
        if (!writers.hasNext()) {
            ImageIO.write(rgb, "jpg", baos);
            return baos.toByteArray();
        }
        ImageWriter writer = writers.next();
        try (MemoryCacheImageOutputStream mcios = new MemoryCacheImageOutputStream(baos)) {
            writer.setOutput(mcios);
            JPEGImageWriteParam param = new JPEGImageWriteParam(null);
            param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            param.setCompressionQuality(q);
            writer.write(null, new IIOImage(rgb, null, null), param);
            mcios.flush();
        } finally {
            writer.dispose();
        }
        return baos.toByteArray();
    }

    public static EncodedFrame prepareVisionFrame(BufferedImage rawCapture, Rectangle captureRegion,
                                           List<UiaBridge.UiaElement> somElements, int maxWidth, float quality) throws IOException {
        EncodedFrame f = new EncodedFrame();
        f.origW = Math.max(1, rawCapture.getWidth());
        f.origH = Math.max(1, rawCapture.getHeight());
        f.offsetX = captureRegion != null ? captureRegion.x : 0;
        f.offsetY = captureRegion != null ? captureRegion.y : 0;

        BufferedImage scaled = scaleDownMaxWidth(rawCapture, maxWidth > 0 ? maxWidth : MAX_VISION_WIDTH);
        f.scaledW = Math.max(1, scaled.getWidth());
        f.scaledH = Math.max(1, scaled.getHeight());
        f.scaleX = (double) f.origW / f.scaledW;
        f.scaleY = (double) f.origH / f.scaledH;

        if (somElements != null && !somElements.isEmpty()) {
            drawSoMBadges(scaled, somElements, f.offsetX, f.offsetY, f.scaleX, f.scaleY);
        }
        f.scaledImage = scaled;
        f.jpegBytes = encodeJpeg(scaled, quality > 0f ? quality : JPEG_QUALITY);
        f.sizeKb = Math.round((f.jpegBytes.length / 1024.0) * 10.0) / 10.0;
        return f;
    }

    /** Maps normalized (0-1000) or scaled-pixel VLM coords back into logical screen coords for Robot. */
    public static int[] resolveVisionPoint(double vx, double vy, boolean normalized0To1000,
                                    EncodedFrame frame, Rectangle logicalRegion,
                                    double dpiScaleX, double dpiScaleY) {
        int offX = frame != null ? frame.offsetX : (logicalRegion != null ? logicalRegion.x : 0);
        int offY = frame != null ? frame.offsetY : (logicalRegion != null ? logicalRegion.y : 0);
        int origW = frame != null ? Math.max(1, frame.origW) : (logicalRegion != null ? Math.max(1, logicalRegion.width) : 1);
        int origH = frame != null ? Math.max(1, frame.origH) : (logicalRegion != null ? Math.max(1, logicalRegion.height) : 1);
        double rawX, rawY;
        if (normalized0To1000) {
            double cx = Math.max(0.0, Math.min(1000.0, vx)) / 1000.0;
            double cy = Math.max(0.0, Math.min(1000.0, vy)) / 1000.0;
            rawX = cx * Math.max(1, origW - 1);
            rawY = cy * Math.max(1, origH - 1);
        } else {
            double sx = frame != null ? frame.scaleX : 1.0;
            double sy = frame != null ? frame.scaleY : 1.0;
            rawX = Math.max(0.0, vx) * sx;
            rawY = Math.max(0.0, vy) * sy;
        }
        // Only divide by HiDPI transform when raw capture pixels exceed logical region bounds by >15%
        double dx = 1.0, dy = 1.0;
        if (logicalRegion != null && logicalRegion.width > 0 && logicalRegion.height > 0) {
            double ratioX = (double) origW / logicalRegion.width;
            double ratioY = (double) origH / logicalRegion.height;
            if (dpiScaleX > 1.01 && Math.abs(ratioX - dpiScaleX) < 0.15) dx = dpiScaleX;
            if (dpiScaleY > 1.01 && Math.abs(ratioY - dpiScaleY) < 0.15) dy = dpiScaleY;
        } else if (dpiScaleX > 1.01 && frame != null && frame.origW > 0) {
            dx = dpiScaleX;
            dy = dpiScaleY > 0.25 ? dpiScaleY : dpiScaleX;
        }
        int px = offX + (int) Math.round(rawX / dx);
        int py = offY + (int) Math.round(rawY / dy);
        if (logicalRegion != null && logicalRegion.width > 0 && logicalRegion.height > 0) {
            px = Math.max(logicalRegion.x, Math.min(logicalRegion.x + logicalRegion.width - 1, px));
            py = Math.max(logicalRegion.y, Math.min(logicalRegion.y + logicalRegion.height - 1, py));
        }
        return new int[]{px, py};
    }

    public static int[] resolveVisionPoint(double vx, double vy, boolean normalized0To1000,
                                    EncodedFrame frame, Rectangle logicalRegion) {
        double dsx = 1.0, dsy = 1.0;
        try {
            int cx = logicalRegion != null ? logicalRegion.x + logicalRegion.width / 2 : (frame != null ? frame.offsetX : 0);
            int cy = logicalRegion != null ? logicalRegion.y + logicalRegion.height / 2 : (frame != null ? frame.offsetY : 0);
            for (GraphicsDevice gd : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
                GraphicsConfiguration gc = gd.getDefaultConfiguration();
                if (gc.getBounds().contains(cx, cy)) {
                    java.awt.geom.AffineTransform tx = gc.getDefaultTransform();
                    dsx = tx.getScaleX(); dsy = tx.getScaleY();
                    break;
                }
            }
        } catch (Throwable ignored) {}
        return resolveVisionPoint(vx, vy, normalized0To1000, frame, logicalRegion, dsx, dsy);
    }

    /** Multi-image OpenAI/OpenRouter JSON comparing [before_frame, after_frame] directly. */
    public static String buildTwoFrameOpenAiJson(String model, String promptText, String b64Before, String b64After,
                                          int maxTokens, double temp, boolean disableThinking) {
        String uri1 = "data:image/jpeg;base64," + (b64Before == null ? "" : b64Before);
        String uri2 = "data:image/jpeg;base64," + (b64After == null ? "" : b64After);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"model\":").append(Brain.js(model == null ? "" : model))
          .append(",\"messages\":[{\"role\":\"user\",\"content\":[")
          .append("{\"type\":\"text\",\"text\":").append(Brain.js(promptText == null ? "" : promptText)).append("},")
          .append("{\"type\":\"image_url\",\"image_url\":{\"url\":").append(Brain.js(uri1)).append("}},")
          .append("{\"type\":\"image_url\",\"image_url\":{\"url\":").append(Brain.js(uri2)).append("}}]}]")
          .append(",\"temperature\":").append(temp)
          .append(",\"max_tokens\":").append(maxTokens);
        if (disableThinking && Brain.isNemotronModel(model)) {
            sb.append(",\"chat_template_kwargs\":{\"enable_thinking\":false}");
        }
        sb.append('}');
        return sb.toString();
    }

    /** Multi-image Google Gemini JSON comparing [before_frame, after_frame] directly. */
    public static String buildTwoFrameGoogleJson(String promptText, String b64Before, String b64After, int maxTokens, double temp) {
        return "{\"contents\":[{\"parts\":["
            + "{\"text\":" + Brain.js(promptText == null ? "" : promptText) + "},"
            + "{\"inline_data\":{\"mime_type\":\"image/jpeg\",\"data\":" + Brain.js(b64Before == null ? "" : b64Before) + "}},"
            + "{\"inline_data\":{\"mime_type\":\"image/jpeg\",\"data\":" + Brain.js(b64After == null ? "" : b64After) + "}}]}],"
            + "\"generationConfig\":{\"temperature\":" + temp + ",\"maxOutputTokens\":" + maxTokens + "}}";
    }
}
