package proton.ui;

import javax.swing.*;
import java.awt.*;
import java.awt.geom.*;

/**
 * Click-safe, always-on-top 3px translucent glowing perimeter aura built from 4 separate
 * thin edge windows ({@code topBar}, {@code bottomBar}, {@code leftBar}, {@code rightBar}).
 * Because zero Java window covers the screen interior, {@link java.awt.Robot} clicks and
 * keyboard focus pass straight through to underlying apps on Windows 11.
 */
public class ScreenAuraOverlay {
    private static final int EDGE_THICKNESS = 3;
    private static final Color AMBER_WARN = new Color(0xF59E0B);
    private static final Color AMBER_BRIGHT = new Color(0xFDE68A);

    private enum Edge { TOP, BOTTOM, LEFT, RIGHT }

    private volatile boolean active = false;
    private volatile boolean warningMode = false;
    private volatile boolean hiddenForCapture = false;
    private volatile Rectangle customBounds = null;

    // EDT-owned UI state: 4 independent thin edge windows (no full-screen interior window)
    private JWindow topBar;
    private JWindow bottomBar;
    private JWindow leftBar;
    private JWindow rightBar;
    private EdgeCanvas topCanvas;
    private EdgeCanvas bottomCanvas;
    private EdgeCanvas leftCanvas;
    private EdgeCanvas rightCanvas;
    private javax.swing.Timer animTimer;
    private boolean translucent = false;

    private float auraAlpha = 0f;
    private float pulseLevel = 0f;
    private float warnBlend = 0f;
    private float phase = 0f;
    private long lastTickNanos = 0L;

    public ScreenAuraOverlay() {}

    public void setAuraActive(boolean active, Rectangle optionalBounds) {
        this.active = active;
        this.customBounds = (optionalBounds != null && optionalBounds.width > 0 && optionalBounds.height > 0)
                ? new Rectangle(optionalBounds)
                : null;

        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (!active && topBar == null) return;
            ensureWindowsOnEdt();
            if (active) {
                layoutEdgesOnEdt(resolveBoundsOnEdt());
                lastTickNanos = System.nanoTime();
                if (!hiddenForCapture) {
                    if (!anyVisibleOnEdt()) {
                        auraAlpha = 0.08f;
                    }
                    setAllVisibleOnEdt(true);
                    if (animTimer != null && !animTimer.isRunning()) {
                        animTimer.start();
                    }
                    repaintAllOnEdt();
                }
            } else {
                if (!anyVisibleOnEdt()) {
                    auraAlpha = 0f;
                    pulseLevel = 0f;
                } else if (animTimer != null && !animTimer.isRunning()) {
                    lastTickNanos = System.nanoTime();
                    animTimer.start();
                }
            }
        });
    }

    public void setHiddenForCapture(boolean hidden) {
        this.hiddenForCapture = hidden;
        if (GraphicsEnvironment.isHeadless()) return;
        Runnable task = () -> {
            if (topBar == null) return;
            if (hidden) {
                if (animTimer != null && animTimer.isRunning()) animTimer.stop();
                setAllVisibleOnEdt(false);
            } else if (active) {
                layoutEdgesOnEdt(resolveBoundsOnEdt());
                lastTickNanos = System.nanoTime();
                setAllVisibleOnEdt(true);
                if (animTimer != null && !animTimer.isRunning()) animTimer.start();
                repaintAllOnEdt();
            }
        };
        if (hidden && !SwingUtilities.isEventDispatchThread()) {
            try {
                SwingUtilities.invokeAndWait(task);
            } catch (Throwable ignored) {
                SwingUtilities.invokeLater(task);
            }
        } else {
            onEdt(task);
        }
    }

    public void refreshTheme() {
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (anyVisibleOnEdt()) {
                repaintAllOnEdt();
            }
        });
    }

    public void dispose() {
        this.active = false;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (animTimer != null) {
                animTimer.stop();
                animTimer = null;
            }
            disposeWindow(topBar);
            disposeWindow(bottomBar);
            disposeWindow(leftBar);
            disposeWindow(rightBar);
            topBar = null;
            bottomBar = null;
            leftBar = null;
            rightBar = null;
            topCanvas = null;
            bottomCanvas = null;
            leftCanvas = null;
            rightCanvas = null;
        });
    }

    public void pulseFrameAnalyzed() {
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            pulseLevel = 1.0f;
            if (anyVisibleOnEdt()) {
                if (animTimer != null && !animTimer.isRunning()) {
                    lastTickNanos = System.nanoTime();
                    animTimer.start();
                }
                repaintAllOnEdt();
            }
        });
    }

    public void setWarningMode(boolean amber) {
        this.warningMode = amber;
        if (GraphicsEnvironment.isHeadless()) return;
        onEdt(() -> {
            if (anyVisibleOnEdt()) {
                if (animTimer != null && !animTimer.isRunning()) {
                    lastTickNanos = System.nanoTime();
                    animTimer.start();
                }
                repaintAllOnEdt();
            }
        });
    }

    private static void onEdt(Runnable r) {
        if (SwingUtilities.isEventDispatchThread()) r.run();
        else SwingUtilities.invokeLater(r);
    }

    private static void disposeWindow(JWindow w) {
        if (w == null) return;
        try { w.setVisible(false); } catch (Throwable ignored) {}
        try { w.dispose(); } catch (Throwable ignored) {}
    }

    private void ensureWindowsOnEdt() {
        if (topBar != null) return;
        try {
            translucent = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice()
                    .isWindowTranslucencySupported(GraphicsDevice.WindowTranslucency.PERPIXEL_TRANSLUCENT);
        } catch (Throwable ignored) {
            translucent = false;
        }

        topCanvas = new EdgeCanvas(Edge.TOP);
        bottomCanvas = new EdgeCanvas(Edge.BOTTOM);
        leftCanvas = new EdgeCanvas(Edge.LEFT);
        rightCanvas = new EdgeCanvas(Edge.RIGHT);

        topBar = createEdgeWindow(topCanvas);
        bottomBar = createEdgeWindow(bottomCanvas);
        leftBar = createEdgeWindow(leftCanvas);
        rightBar = createEdgeWindow(rightCanvas);

        animTimer = new javax.swing.Timer(24, e -> tickOnEdt());
        animTimer.setCoalesce(true);
    }

    private JWindow createEdgeWindow(EdgeCanvas canvas) {
        JWindow w = new JWindow((Frame) null);
        w.setAlwaysOnTop(true);
        w.setFocusableWindowState(false);
        try { w.setAutoRequestFocus(false); } catch (Throwable ignored) {}
        try { w.setType(Window.Type.UTILITY); } catch (Throwable ignored) {}
        try {
            if (translucent) w.setBackground(new Color(0, 0, 0, 0));
            else w.setBackground(Theme.BG);
        } catch (Throwable ignored) {
            w.setBackground(Theme.BG);
        }
        w.setLayout(new BorderLayout());
        w.add(canvas, BorderLayout.CENTER);
        return w;
    }

    private void layoutEdgesOnEdt(Rectangle r) {
        if (topBar == null || r == null || r.width <= 0 || r.height <= 0) return;
        int t = EDGE_THICKNESS;
        int innerH = Math.max(1, r.height - t * 2);
        topBar.setBounds(r.x, r.y, r.width, t);
        bottomBar.setBounds(r.x, r.y + r.height - t, r.width, t);
        leftBar.setBounds(r.x, r.y + t, t, innerH);
        rightBar.setBounds(r.x + r.width - t, r.y + t, t, innerH);
    }

    private boolean anyVisibleOnEdt() {
        return (topBar != null && topBar.isVisible())
                || (bottomBar != null && bottomBar.isVisible())
                || (leftBar != null && leftBar.isVisible())
                || (rightBar != null && rightBar.isVisible());
    }

    private void setAllVisibleOnEdt(boolean visible) {
        if (topBar != null && topBar.isVisible() != visible) topBar.setVisible(visible);
        if (bottomBar != null && bottomBar.isVisible() != visible) bottomBar.setVisible(visible);
        if (leftBar != null && leftBar.isVisible() != visible) leftBar.setVisible(visible);
        if (rightBar != null && rightBar.isVisible() != visible) rightBar.setVisible(visible);
    }

    private void repaintAllOnEdt() {
        if (topCanvas != null) topCanvas.repaint();
        if (bottomCanvas != null) bottomCanvas.repaint();
        if (leftCanvas != null) leftCanvas.repaint();
        if (rightCanvas != null) rightCanvas.repaint();
    }

    private Rectangle resolveBoundsOnEdt() {
        Rectangle custom = this.customBounds;
        if (custom != null && custom.width > 0 && custom.height > 0) {
            return custom;
        }
        try {
            return GraphicsEnvironment.getLocalGraphicsEnvironment()
                    .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
        } catch (Throwable ignored) {
            return new Rectangle(0, 0, 1920, 1080);
        }
    }

    private void tickOnEdt() {
        if (topBar == null || hiddenForCapture) {
            if (animTimer != null && animTimer.isRunning() && hiddenForCapture) animTimer.stop();
            return;
        }
        long nowNanos = System.nanoTime();
        if (lastTickNanos == 0L) lastTickNanos = nowNanos;
        float dt = (float) ((nowNanos - lastTickNanos) / 1e9);
        if (dt <= 0f) dt = 0.024f;
        if (dt > 0.06f) dt = 0.06f;
        lastTickNanos = nowNanos;

        phase += dt * (2.1f + 1.3f * warnBlend);
        if (phase > (float) (Math.PI * 200.0)) phase = 0f;

        float tgtAlpha = active ? 1f : 0f;
        float alphaRate = Math.min(1f, dt * (active ? 8f : 10f));
        auraAlpha += (tgtAlpha - auraAlpha) * alphaRate;

        if (pulseLevel > 0f) {
            pulseLevel = Math.max(0f, pulseLevel - dt * 2.2f);
        }

        float tgtWarn = warningMode ? 1f : 0f;
        warnBlend += (tgtWarn - warnBlend) * Math.min(1f, dt * 10f);

        if (!active && auraAlpha <= 0.02f) {
            auraAlpha = 0f;
            pulseLevel = 0f;
            if (animTimer != null && animTimer.isRunning()) {
                animTimer.stop();
            }
            setAllVisibleOnEdt(false);
            return;
        }

        repaintAllOnEdt();
    }

    @SuppressWarnings("serial")
    private final class EdgeCanvas extends JComponent {
        private final Edge edge;

        EdgeCanvas(Edge edge) {
            this.edge = edge;
            setOpaque(false);
            // Zero mouse listeners on every 3px edge bar.
        }

        @Override
        protected void paintComponent(Graphics g0) {
            if (auraAlpha <= 0.01f) return;
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;

            Graphics2D g2 = UiKit.aa(g0);
            float breath = 0.5f + 0.5f * (float) Math.sin(phase);
            float pulse = pulseLevel;

            Color base = Theme.mix(Theme.ACCENT, AMBER_WARN, warnBlend);
            Color hot = Theme.mix(Theme.CYAN_BRIGHT, AMBER_BRIGHT, warnBlend);
            Color borderCol = Theme.mix(base, hot, 0.25f * breath + 0.55f * pulse);
            Color haloCol = Theme.mix(base, hot, 0.20f + 0.45f * pulse);

            float haloAlpha = Math.min(0.68f, auraAlpha * (0.28f + 0.14f * breath + 0.26f * pulse + 0.08f * warnBlend * breath));
            float edgeAlpha = Math.min(1.0f, auraAlpha * (0.62f + 0.18f * breath + 0.26f * pulse));

            g2.setColor(Theme.alpha(haloCol, haloAlpha));
            g2.fillRect(0, 0, w, h);

            g2.setColor(Theme.alpha(borderCol, edgeAlpha));
            if (edge == Edge.TOP) {
                g2.fillRect(0, 0, w, Math.min(2, h));
            } else if (edge == Edge.BOTTOM) {
                g2.fillRect(0, Math.max(0, h - 2), w, Math.min(2, h));
            } else if (edge == Edge.LEFT) {
                g2.fillRect(0, 0, Math.min(2, w), h);
            } else {
                g2.fillRect(Math.max(0, w - 2), 0, Math.min(2, w), h);
            }

            // Scan shimmer wave along top & bottom edges during frame analysis
            if (pulse > 0.02f && (edge == Edge.TOP || edge == Edge.BOTTOM)) {
                float span = w * 0.36f;
                float cx = (1.0f - pulse) * (w + span) - span * 0.5f;
                GradientPaint scanGp = new GradientPaint(
                        cx - span * 0.5f, 0f, Theme.alpha(hot, 0.0),
                        cx, 0f, Theme.alpha(hot, Math.min(0.95f, auraAlpha * pulse * 0.90f)),
                        true);
                g2.setPaint(scanGp);
                g2.setStroke(new BasicStroke(2.2f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                float y = edge == Edge.TOP ? 1.0f : Math.max(1.0f, h - 1.5f);
                g2.draw(new Line2D.Float(Math.max(0f, cx - span * 0.5f), y,
                        Math.min(w, cx + span * 0.5f), y));
            }

            g2.dispose();
        }
    }
}
