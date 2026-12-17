package proton.live;

import java.awt.Rectangle;
import java.awt.image.BufferedImage;
import java.util.List;
import proton.ai.TurboVision;
import proton.automation.GlobalHotkeyHook;
import proton.automation.UiaOcrBridge;
import proton.core.AppState;
import proton.core.PrivacyShield;

public final class ScreenStreamKit {
    public enum StreamMode { OFF, FULL, APP_SCOPED }

    public static final int MAX_STREAM_WIDTH = 768;
    public static final float STREAM_JPEG_QUALITY = 0.65f;
    public static final double MEAN_DIFF_THRESHOLD = 2.2;
    public static final long MIN_INTERVAL_MS = 1000L;

    public static volatile StreamMode mode = PrivacyShield.appScopedMode ? StreamMode.APP_SCOPED : StreamMode.FULL;
    private static volatile int[] lastThumb = null;
    private static volatile long lastEmitMs = 0L;
    private static volatile boolean forceEmitNext = true;

    public static final class FrameSample {
        public final boolean emitted;
        public final boolean blocked;
        public final String statusText;
        public final byte[] jpegBytes;
        public final long timestampMs;
        public final double meanDiff;
        public final int redactedCount;

        private FrameSample(boolean emitted, boolean blocked, String statusText,
                            byte[] jpegBytes, long timestampMs, double meanDiff, int redactedCount) {
            this.emitted = emitted;
            this.blocked = blocked;
            this.statusText = statusText == null ? "" : statusText;
            this.jpegBytes = jpegBytes;
            this.timestampMs = timestampMs;
            this.meanDiff = meanDiff;
            this.redactedCount = redactedCount;
        }

        public static FrameSample off() { return new FrameSample(false, false, "Screen Off", null, System.currentTimeMillis(), 0.0, 0); }
        public static FrameSample blocked(String reason) { return new FrameSample(false, true, reason, null, System.currentTimeMillis(), 0.0, 0); }
        public static FrameSample unchanged(double diff) { return new FrameSample(false, false, "Static screen", null, System.currentTimeMillis(), diff, 0); }
        public static FrameSample emitted(byte[] bytes, long ts, double diff, int redacted) {
            return new FrameSample(true, false, "Updated", bytes, ts, diff, redacted);
        }
    }

    private ScreenStreamKit() {}

    public static void setMode(StreamMode m) {
        mode = m == null ? StreamMode.OFF : m;
        if (mode == StreamMode.APP_SCOPED) {
            if (!PrivacyShield.appScopedMode) PrivacyShield.lockToActiveForegroundApp();
        } else if (mode == StreamMode.FULL) {
            if (PrivacyShield.appScopedMode) PrivacyShield.clearAppScopedMode();
        }
        resetDiffBaseline();
    }

    public static StreamMode cycleMode() {
        if (mode == StreamMode.OFF) setMode(StreamMode.FULL);
        else if (mode == StreamMode.FULL) setMode(StreamMode.APP_SCOPED);
        else setMode(StreamMode.OFF);
        return mode;
    }

    public static void resetDiffBaseline() {
        lastThumb = null;
        forceEmitNext = true;
    }

    public static void notifyActionSettled() {
        forceEmitNext = true;
    }

    public static int[] computeGrayThumb64x36(BufferedImage img) {
        if (img == null) return null;
        final int tw = 64, th = 36;
        int w = Math.max(1, img.getWidth()), h = Math.max(1, img.getHeight());
        int[] out = new int[tw * th];
        for (int ty = 0; ty < th; ty++) {
            int y0 = (ty * h) / th;
            int y1 = Math.max(y0 + 1, ((ty + 1) * h) / th);
            for (int tx = 0; tx < tw; tx++) {
                int x0 = (tx * w) / tw;
                int x1 = Math.max(x0 + 1, ((tx + 1) * w) / tw);
                long sum = 0;
                int cnt = 0;
                for (int y = y0; y < y1; y += 2) {
                    for (int x = x0; x < x1; x += 2) {
                        int rgb = img.getRGB(x, y);
                        int luma = (((rgb >> 16) & 0xFF) * 3 + ((rgb >> 8) & 0xFF) * 6 + (rgb & 0xFF)) / 10;
                        sum += luma;
                        cnt++;
                    }
                }
                out[ty * tw + tx] = cnt == 0 ? 0 : (int) (sum / cnt);
            }
        }
        return out;
    }

    public static double meanPixelDiff(int[] a, int[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) return 255.0;
        long sum = 0L;
        for (int i = 0; i < a.length; i++) {
            sum += Math.abs(a[i] - b[i]);
        }
        return sum / (double) a.length;
    }

    public static FrameSample captureIfChanged(boolean force) {
        if (mode == StreamMode.OFF) return FrameSample.off();
        long now = System.currentTimeMillis();
        if (!force && !forceEmitNext && (now - lastEmitMs) < MIN_INTERVAL_MS) {
            return FrameSample.unchanged(0.0);
        }
        try {
            GlobalHotkeyHook.WindowContext fg = GlobalHotkeyHook.getActiveWindowContext();
            String fgProc = fg != null ? fg.processName : "";
            String fgTitle = fg != null ? fg.windowTitle : "";
            if (PrivacyShield.isExcludedWindow(fgProc, fgTitle)) {
                return FrameSample.blocked("Privacy Shield active \u2014 " + (!fgTitle.isEmpty() ? fgTitle : fgProc) + " hidden");
            }

            Rectangle vb = AppState.virtualBounds();
            Rectangle capBounds = vb;
            List<UiaOcrBridge.VisibleWindow> wins = UiaOcrBridge.listVisibleWindows();
            if (mode == StreamMode.APP_SCOPED || PrivacyShield.appScopedMode) {
                for (UiaOcrBridge.VisibleWindow vw : wins) {
                    if (vw != null && PrivacyShield.isScopedAppMatch(vw.proc, vw.title)
                            && vw.bounds != null && vw.bounds.width >= 200 && vw.bounds.height >= 140) {
                        Rectangle inter = vw.bounds.intersection(vb);
                        if (inter.width >= 200 && inter.height >= 140) {
                            capBounds = inter;
                        }
                        break;
                    }
                }
            }

            BufferedImage raw = TurboVision.captureScreenRegion(capBounds);
            PrivacyShield.CaptureVerdict verdict = PrivacyShield.redactScreenCapture(raw, capBounds, fgProc, fgTitle, wins);
            if (!verdict.allowed) {
                return FrameSample.blocked(verdict.blockedReason);
            }

            BufferedImage scaled = TurboVision.scaleDownMaxWidth(verdict.redactedImage, MAX_STREAM_WIDTH);
            int[] thumb = computeGrayThumb64x36(scaled);
            double diff = (lastThumb == null) ? 255.0 : meanPixelDiff(lastThumb, thumb);
            if (!force && !forceEmitNext && lastThumb != null && diff <= MEAN_DIFF_THRESHOLD) {
                lastEmitMs = now;
                return FrameSample.unchanged(diff);
            }

            byte[] jpeg = TurboVision.encodeJpeg(scaled, STREAM_JPEG_QUALITY);
            lastThumb = thumb;
            lastEmitMs = now;
            forceEmitNext = false;
            return FrameSample.emitted(jpeg, now, diff, verdict.redactedCount);
        } catch (Throwable t) {
            return FrameSample.unchanged(0.0);
        }
    }
}
