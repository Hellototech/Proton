package proton.live;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.function.Consumer;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageOutputStream;
import proton.ai.TurboVision;
import proton.automation.GlobalHotkeyHook;
import proton.automation.UiaOcrBridge;
import proton.automation.UiaOcrBridge.UiaBridge;
import proton.core.AppState;
import proton.core.PrivacyShield;
import proton.ui.UiWidgets;

public final class ClipRecorderKit {
    public static final File CAPTURES_DIR = new File(new File(System.getProperty("user.home", "."), ".proton"), "captures");
    public static final int GIF_FPS = 12;
    public static final int GIF_MAX_WIDTH = 800;

    private ClipRecorderKit() {}

    private static Rectangle resolveCaptureBounds(boolean activeWindowOnly) {
        Rectangle vb = AppState.virtualBounds();
        if (activeWindowOnly) {
            try {
                UiaBridge.UiaSnapshot snap = UiaBridge.scanActiveWindow();
                if (snap != null && snap.winBounds != null && snap.winBounds.width >= 120 && snap.winBounds.height >= 100) {
                    Rectangle inter = snap.winBounds.intersection(vb);
                    if (inter.width >= 120 && inter.height >= 100) return inter;
                }
            } catch (Throwable ignored) {}
        }
        return vb;
    }

    public static File captureRegion(boolean activeWindowOnly) {
        try {
            if (!CAPTURES_DIR.isDirectory()) CAPTURES_DIR.mkdirs();
            Rectangle bounds = resolveCaptureBounds(activeWindowOnly);
            GlobalHotkeyHook.WindowContext fg = GlobalHotkeyHook.getActiveWindowContext();
            String fgProc = fg != null ? fg.processName : "";
            String fgTitle = fg != null ? fg.windowTitle : "";
            List<UiaOcrBridge.VisibleWindow> wins = UiaOcrBridge.listVisibleWindows();

            BufferedImage raw = TurboVision.captureScreenRegion(bounds);
            PrivacyShield.CaptureVerdict verdict = PrivacyShield.redactScreenCapture(raw, bounds, fgProc, fgTitle, wins);
            if (!verdict.allowed) {
                System.out.println("[proton] capture blocked: " + verdict.blockedReason);
                return null;
            }
            File out = new File(CAPTURES_DIR, "proton_capture_" + System.currentTimeMillis() + ".png");
            ImageIO.write(verdict.redactedImage, "png", out);
            UiWidgets.copyImageToClipboard(verdict.redactedImage);
            System.out.println("[proton] capture saved & copied: " + out.getAbsolutePath());
            return out;
        } catch (Throwable t) {
            System.out.println("[proton] captureRegion error: " + t.getMessage());
            return null;
        }
    }

    public static File recordClip(int seconds, boolean activeWindowOnly) {
        return recordClip(seconds, activeWindowOnly, null);
    }

    public static File recordClip(int seconds, boolean activeWindowOnly, Consumer<String> onHudStatus) {
        int dur = Math.max(1, Math.min(8, seconds <= 0 ? 3 : seconds));
        int totalFrames = dur * GIF_FPS;
        long framePeriodMs = Math.max(40L, 1000L / GIF_FPS);
        List<BufferedImage> frames = new ArrayList<>(totalFrames);

        try {
            if (!CAPTURES_DIR.isDirectory()) CAPTURES_DIR.mkdirs();
            Rectangle bounds = resolveCaptureBounds(activeWindowOnly);
            List<UiaOcrBridge.VisibleWindow> wins = UiaOcrBridge.listVisibleWindows();
            int lastShownSec = -1;

            for (int i = 0; i < totalFrames; i++) {
                long t0 = System.currentTimeMillis();
                int remSec = Math.max(1, (int) Math.ceil((totalFrames - i) / (double) GIF_FPS));
                if (onHudStatus != null && remSec != lastShownSec) {
                    lastShownSec = remSec;
                    try { onHudStatus.accept("REC " + remSec + "s"); } catch (Throwable ignored) {}
                }

                GlobalHotkeyHook.WindowContext fg = GlobalHotkeyHook.getActiveWindowContext();
                String fgProc = fg != null ? fg.processName : "";
                String fgTitle = fg != null ? fg.windowTitle : "";
                BufferedImage raw = TurboVision.captureScreenRegion(bounds);
                PrivacyShield.CaptureVerdict verdict = PrivacyShield.redactScreenCapture(raw, bounds, fgProc, fgTitle, wins);
                if (!verdict.allowed) {
                    if (onHudStatus != null) try { onHudStatus.accept(verdict.blockedReason); } catch (Throwable ignored) {}
                    return null;
                }
                BufferedImage scaled = TurboVision.scaleDownMaxWidth(verdict.redactedImage, GIF_MAX_WIDTH);
                frames.add(scaled);

                long spent = System.currentTimeMillis() - t0;
                long sleepMs = framePeriodMs - spent;
                if (sleepMs > 0) Thread.sleep(sleepMs);
            }

            if (frames.isEmpty()) return null;
            if (onHudStatus != null) try { onHudStatus.accept("Encoding GIF..."); } catch (Throwable ignored) {}

            File out = new File(CAPTURES_DIR, "proton_clip_" + System.currentTimeMillis() + ".gif");
            writeLoopingGif(frames, (int) (framePeriodMs / 10L), out);
            UiWidgets.copyFileToClipboard(out);
            System.out.println("[proton] clip recorded (" + frames.size() + " frames) -> " + out.getAbsolutePath());
            if (onHudStatus != null) try { onHudStatus.accept("Clip copied (" + out.getName() + ")"); } catch (Throwable ignored) {}
            return out;
        } catch (Throwable t) {
            System.out.println("[proton] recordClip error: " + t.getMessage());
            return null;
        }
    }

    public static void writeLoopingGif(List<BufferedImage> frames, int delayCentisec, File outFile) throws IOException {
        if (frames == null || frames.isEmpty()) throw new IOException("No frames to encode");
        Iterator<ImageWriter> writers = ImageIO.getImageWritersByFormatName("gif");
        if (!writers.hasNext()) throw new IOException("No GIF ImageWriter available");
        ImageWriter writer = writers.next();
        int delayCs = Math.max(4, delayCentisec);

        try (ImageOutputStream ios = ImageIO.createImageOutputStream(outFile)) {
            writer.setOutput(ios);
            writer.prepareWriteSequence(null);

            for (int i = 0; i < frames.size(); i++) {
                BufferedImage img = frames.get(i);
                ImageWriteParam param = writer.getDefaultWriteParam();
                ImageTypeSpecifier typeSpec = ImageTypeSpecifier.createFromBufferedImageType(img.getType());
                IIOMetadata meta = writer.getDefaultImageMetadata(typeSpec, param);
                String formatName = meta.getNativeMetadataFormatName();
                IIOMetadataNode root = (IIOMetadataNode) meta.getAsTree(formatName);

                IIOMetadataNode gce = findOrCreateChild(root, "GraphicControlExtension");
                gce.setAttribute("disposalMethod", "none");
                gce.setAttribute("userInputFlag", "FALSE");
                gce.setAttribute("transparentColorFlag", "FALSE");
                gce.setAttribute("delayTime", Integer.toString(delayCs));
                gce.setAttribute("transparentColorIndex", "0");

                if (i == 0) {
                    IIOMetadataNode appExts = findOrCreateChild(root, "ApplicationExtensions");
                    IIOMetadataNode appExt = new IIOMetadataNode("ApplicationExtension");
                    appExt.setAttribute("applicationID", "NETSCAPE");
                    appExt.setAttribute("authenticationCode", "2.0");
                    appExt.setUserObject(new byte[]{0x01, 0x00, 0x00});
                    appExts.appendChild(appExt);
                }
                meta.setFromTree(formatName, root);
                writer.writeToSequence(new IIOImage(img, null, meta), param);
            }
            writer.endWriteSequence();
            ios.flush();
        } finally {
            writer.dispose();
        }
    }

    private static IIOMetadataNode findOrCreateChild(IIOMetadataNode root, String name) {
        for (int i = 0; i < root.getLength(); i++) {
            if (name.equals(root.item(i).getNodeName())) {
                return (IIOMetadataNode) root.item(i);
            }
        }
        IIOMetadataNode node = new IIOMetadataNode(name);
        root.appendChild(node);
        return node;
    }
}
