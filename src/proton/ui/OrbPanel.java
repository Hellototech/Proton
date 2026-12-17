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
@SuppressWarnings("serial")
public class OrbPanel extends JPanel {
    private final S s;

    // Siri wake overlay: 0..1 bloom factor + chrome suppression.
    private float activation = 1f;
    private boolean siriMode = false;

    void setActivation(float a) {
        if (a < 0f) a = 0f; else if (a > 1f) a = 1f;
        activation = a;
    }
    float getActivation() { return activation; }
    void setSiriMode(boolean on) { siriMode = on; }

    // Per-pixel 3D Liquid-Glass Fluid Shader buffer & trig LUTs (locked 60 FPS, zero GC)
    private static final int BUF      = 160;
    private static final int LUT_N    = 4096;
    private static final int LUT_MASK = LUT_N - 1;
    private static final float TWO_PI = (float) (Math.PI * 2.0);
    private static final float HALF_PI = (float) (Math.PI * 0.5);
    private static final float RAD_TO_LUT = LUT_N / TWO_PI;
    private static final float[] SIN_LUT  = new float[LUT_N];
    private static final int EXP_N    = 512;
    private static final float EXP_MAX = 5.0f;
    private static final float[] EXP_LUT = new float[EXP_N];

    static {
        for (int i = 0; i < LUT_N; i++) {
            SIN_LUT[i] = (float) Math.sin((i * TWO_PI) / LUT_N);
        }
        for (int i = 0; i < EXP_N; i++) {
            float d = (i / (float) (EXP_N - 1)) * EXP_MAX;
            EXP_LUT[i] = (float) Math.exp(-d);
        }
    }

    private static float fastSin(float a) {
        int idx = (int) (a * RAD_TO_LUT);
        if (a < 0f) idx--;
        return SIN_LUT[idx & LUT_MASK];
    }

    private static float fastCos(float a) {
        return fastSin(a + HALF_PI);
    }

    private static float fastExpNeg(float d) {
        if (d <= 0f) return 1f;
        if (d >= EXP_MAX) return 0f;
        return EXP_LUT[(int) (d * ((EXP_N - 1) / EXP_MAX))];
    }

    private static float smoothstep(float e0, float e1, float x) {
        float t = Math.max(0f, Math.min(1f, (x - e0) / (e1 - e0)));
        return t * t * (3f - 2f * t);
    }

    private final BufferedImage orbImg = new BufferedImage(BUF, BUF, BufferedImage.TYPE_INT_ARGB);
    private final int[] pixels = ((DataBufferInt) orbImg.getRaster().getDataBuffer()).getData();

    // Delta-time physics & smoothed state parameters
    private long lastPhysicsNanos = 0L;
    private float shaderTime  = 0f;
    private float smoothLvl   = 0f;
    private float smoothTp    = 0f;
    private float smoothMic   = 0f;
    private float smoothSpeak = 0f;

    // Auto-pausing timer
    private final javax.swing.Timer loopTimer;
    private volatile boolean externalPause = false;

    OrbPanel(S s) {
        this.s = s;
        setOpaque(false);

        loopTimer = new javax.swing.Timer(16, e -> {
            if (!shouldAnimate()) {
                stopLoopTimer();
                return;
            }
            repaint();
        });
        loopTimer.setCoalesce(true);

        addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0) {
                if (shouldAnimate()) resumeLoop();
                else pauseLoop();
            }
        });
    }

    private boolean shouldAnimate() {
        if (externalPause || !isShowing()) return false;
        Window w = SwingUtilities.getWindowAncestor(this);
        if (w instanceof Frame && ((((Frame) w).getExtendedState() & Frame.ICONIFIED) != 0)) return false;
        return true;
    }

    private void stopLoopTimer() {
        if (loopTimer.isRunning()) loopTimer.stop();
    }

    void pauseLoop() {
        externalPause = true;
        stopLoopTimer();
    }

    void resumeLoop() {
        externalPause = false;
        lastPhysicsNanos = System.nanoTime();
        if (isShowing() && !loopTimer.isRunning()) loopTimer.start();
    }

    boolean isLoopRunning() { return loopTimer.isRunning(); }

    void invalidatePaints() {
        repaint();
    }

    private void stepPhysics() {
        long now = System.nanoTime();
        if (lastPhysicsNanos == 0L) lastPhysicsNanos = now;
        float dt = (float) ((now - lastPhysicsNanos) / 1e9);
        if (dt < 0f) dt = 0.016f;
        if (dt > 0.05f) dt = 0.05f;
        lastPhysicsNanos = now;

        float rawLvl = Math.max(0f, Math.min(1f, s.level));
        float lvlRate = Math.min(1f, dt * (rawLvl > smoothLvl ? 16f : 8f));
        smoothLvl += (rawLvl - smoothLvl) * lvlRate;

        float rawTp = Math.max(0f, Math.min(1f, s.thinkPhase));
        smoothTp += (rawTp - smoothTp) * Math.min(1f, dt * 6f);

        float tgtMic = s.micActive ? 1f : 0f;
        smoothMic += (tgtMic - smoothMic) * Math.min(1f, dt * 8f);

        float tgtSpk = s.speaking ? 1f : 0f;
        smoothSpeak += (tgtSpk - smoothSpeak) * Math.min(1f, dt * 8f);

        // State-driven liquid speed: Standby 1.0x, Listening 1.8x, Thinking 2.6x, Speaking 1.5x + audio level
        float speedMul = 1.0f
                + 0.80f * smoothMic
                + 1.60f * smoothTp
                + 0.50f * smoothSpeak
                + 0.65f * smoothLvl;
        shaderTime += dt * speedMul;
    }

    private void renderFluidShader(float act) {
        final float t = shaderTime;
        final float lvl = smoothLvl;
        final float tp = smoothTp;
        final float mic = smoothMic;
        final float spk = smoothSpeak;

        // High-contrast Theme color ramp: deep saturated veil secondary -> vivid primary crest -> ice-white peak
        Color pri = mic > 0.35f ? Theme.mix(Theme.ACCENT, Theme.CYAN_BRIGHT, 0.55f * mic)
                                : Theme.mix(Theme.ACCENT_BLUE, Theme.ACCENT, 0.55f);
        Color secRaw = mic > 0.35f ? Theme.mix(Theme.ACCENT_BLUE, Theme.ACCENT, 0.45f)
                                   : Theme.mix(Theme.ACCENT_INDIGO, Theme.ACCENT_BLUE, 0.50f);

        final float priR = pri.getRed(), priG = pri.getGreen(), priB = pri.getBlue();
        final float secR = secRaw.getRed() * 0.62f, secG = secRaw.getGreen() * 0.62f, secB = secRaw.getBlue() * 0.78f;
        final float haloBaseR = priR * 0.70f + secR * 0.30f;
        final float haloBaseG = priG * 0.70f + secG * 0.30f;
        final float haloBaseB = priB * 0.70f + secB * 0.30f;

        // State energy multipliers
        final float rimBoost     = 1.0f + 0.36f * mic + 0.24f * lvl + 0.20f * spk;
        final float causticBoost = 1.0f + 0.38f * tp + 0.22f * spk * lvl;
        final float veilBoost    = 1.0f + 0.28f * lvl * spk + 0.16f * mic;

        final float rotY = t * 0.24f;
        final float rotX = t * 0.16f;
        final float cosY = fastCos(rotY), sinY = fastSin(rotY);
        final float cosX = fastCos(rotX), sinX = fastSin(rotX);

        final float t65 = t * 0.65f, t52 = t * 0.52f;
        final float t55 = t * 0.55f, t42 = t * 0.42f;
        final float pDriftX = 0.65f + 0.12f * fastSin(t * 0.18f);
        final float pDriftY = 0.65f + 0.12f * fastCos(t * 0.15f);

        final float half = BUF * 0.5f;
        final float R    = BUF * 0.39f;
        final float invR = 1.0f / R;
        final int[] pxOut = this.pixels;

        for (int py = 0; py < BUF; py++) {
            float y = (py - half) * invR;
            float y2 = y * y;
            int row = py * BUF;

            for (int px = 0; px < BUF; px++) {
                float x = (px - half) * invR;
                float r2 = x * x + y2;

                if (r2 >= 1.60f) {
                    pxOut[row + px] = 0;
                    continue;
                }

                float r = (float) Math.sqrt(r2);
                float invDist = r > 1e-4f ? (1.0f / r) : 0f;
                float nxRim = x * invDist, nyRim = y * invDist;
                float dirGlow = Math.max(0.24f, Math.min(1.25f, 0.80f - 0.46f * nxRim - 0.42f * nyRim));
                float haloEdgeFade = 1.0f - smoothstep(1.06f, 1.26f, r);

                if (r >= 1.0f) {
                    float glow = fastExpNeg((r - 1.0f) * 8.4f)
                            * (0.46f + 0.14f * (mic + lvl * 0.5f + spk * 0.4f))
                            * dirGlow * haloEdgeFade * act;
                    int ia = Math.max(0, Math.min(255, Math.round(glow * 255f)));
                    if (ia == 0) {
                        pxOut[row + px] = 0;
                    } else {
                        int ir = Math.max(0, Math.min(255, (int) haloBaseR));
                        int ig = Math.max(0, Math.min(255, (int) haloBaseG));
                        int ib = Math.max(0, Math.min(255, (int) haloBaseB));
                        pxOut[row + px] = (ia << 24) | (ir << 16) | (ig << 8) | ib;
                    }
                    continue;
                }

                // True 3D surface normal & gentle continuous 3D tumble
                float nz = (float) Math.sqrt(Math.max(0f, 1.0f - r2));
                float nx = x, ny = y;

                float tx = nx * cosY - nz * sinY;
                float tz = nx * sinY + nz * cosY;
                float vy = ny * cosX - tz * sinX;
                float vz = ny * sinX + tz * cosX;
                float vx = tx;

                // Tilted ~42 deg diagonal basis (u along sweep, v across folds)
                float u = 0.74f * vx - 0.67f * vy;
                float v = 0.67f * vx + 0.74f * vy;
                float w = vz;

                // Anisotropic diagonal silk veils (low freq along u, tight taut folds across v)
                float warp1 = 0.34f * fastSin(u * 1.4f + w * 1.8f + t65);
                float warp2 = 0.18f * fastCos(u * 2.3f - v * 2.1f - t52);
                float vFold = v + warp1 + warp2;

                float w1 = fastSin(vFold * 4.4f + w * 1.6f + t55);
                float e1 = 1.0f - Math.abs(w1);
                float e1_2 = e1 * e1;
                float e1_3 = e1_2 * e1;
                float edge1 = e1_3 * e1_3; // pow6
                float v1p = Math.max(0f, w1);
                float veil1 = v1p * v1p * 0.38f;

                float w2 = fastCos(vFold * 6.2f - u * 1.3f - t42);
                float e2 = 1.0f - Math.abs(w2);
                float e2_2 = e2 * e2;
                float e2_4 = e2_2 * e2_2;
                float edge2 = e2_4 * e2_4; // pow8

                // Pitch-black obsidian core cavity mask + lower-right directional shadow pocket
                float fresnel = 1.0f - nz;
                float shellBias = 0.14f + 0.86f * (fresnel * fresnel);
                float pocketRaw = 0.55f + 0.55f * (nx * pDriftX + ny * pDriftY - nz * 0.35f);
                float pocket = Math.max(0f, Math.min(1f, pocketRaw));
                float litMask = shellBias * (1.0f - 0.80f * pocket);

                // Directional Fresnel rim & organic caustic pinch crest
                float fres2 = fresnel * fresnel;
                float rimSharp = fres2 * fres2; // pow4
                float rimWide  = fres2 * 0.45f;
                float rimDir   = Math.max(0.18f, Math.min(1.22f, 0.80f - 0.46f * nx - 0.42f * ny));

                float crestFold = edge1 * (0.38f + 0.82f * litMask);
                float innerThread = edge2 * 0.65f * litMask;
                float rimEdge = rimSharp * rimDir;

                float causticPeak = Math.max(0f, edge1 * (0.50f + 0.72f * litMask) + rimEdge * 0.85f - 0.62f);
                float flare = Math.min(1.4f, causticPeak * causticPeak * 3.2f) * causticBoost;

                // Blend pitch-black obsidian (1, 3, 7) + saturated cobalt veil + vivid primary crests + ice-white peaks
                float secW = (veil1 * litMask + rimWide * rimDir) * veilBoost;
                float priW = (crestFold + innerThread + rimEdge) * rimBoost;

                float rCol = Math.min(255f, 1f + secR * secW + priR * priW + 234f * flare);
                float gCol = Math.min(255f, 3f + secG * secW + priG * priW + 246f * flare);
                float bCol = Math.min(255f, 7f + secB * secW + priB * priW + 255f * flare);
                float alphaF = 1.0f;

                // Anti-aliased premultiplied edge feathering (r = 0.95 .. 1.0) into outer halo smoothly
                if (r > 0.95f) {
                    float fz = smoothstep(0.95f, 1.0f, r);
                    float outerA = (0.46f + 0.14f * (mic + lvl * 0.5f + spk * 0.4f)) * dirGlow;
                    alphaF = 1.0f + (outerA - 1.0f) * fz;
                    float wIn = 1.0f - fz;
                    float wOut = outerA * fz;
                    float denom = Math.max(0.02f, alphaF);
                    rCol = (rCol * wIn + haloBaseR * wOut) / denom;
                    gCol = (gCol * wIn + haloBaseG * wOut) / denom;
                    bCol = (bCol * wIn + haloBaseB * wOut) / denom;
                }

                int ir = Math.max(0, Math.min(255, (int) rCol));
                int ig = Math.max(0, Math.min(255, (int) gCol));
                int ib = Math.max(0, Math.min(255, (int) bCol));
                int ia = Math.max(0, Math.min(255, Math.round(alphaF * act * 255f)));
                pxOut[row + px] = (ia << 24) | (ir << 16) | (ig << 8) | ib;
            }
        }
    }

    @Override
    protected void paintComponent(Graphics g) {
        super.paintComponent(g);
        if (shouldAnimate() && !loopTimer.isRunning()) loopTimer.start();

        stepPhysics();

        int w = getWidth(), h = getHeight();
        if (w < 8 || h < 8) return;
        float act = activation;
        if (act <= 0.004f) return;

        renderFluidShader(act);

        double breath = 1.0 + 0.04 * smoothLvl * smoothMic
                + 0.024 * smoothSpeak * smoothLvl * fastSin(shaderTime * 3.8f);
        double drawSize = Math.min(w, h) * 0.96 * act * breath;
        int sz = Math.max(16, (int) Math.round(drawSize));
        int dx = (w - sz) / 2;
        int dy = (h - sz) / 2;

        Graphics2D g2 = (Graphics2D) g.create();
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g2.drawImage(orbImg, dx, dy, sz, sz, null);
        g2.dispose();
    }
}
