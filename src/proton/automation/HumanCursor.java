package proton.automation;

import java.awt.Dimension;
import java.awt.GraphicsEnvironment;
import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.PointerInfo;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.event.InputEvent;
import java.awt.geom.AffineTransform;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import proton.ai.Brain;
import proton.core.AppState;
import proton.core.AppState.ExecutionMode;
import proton.core.AppState.LockSource;
import proton.ui.ActionPillOverlay;
import proton.ui.TargetRingOverlay;

public final class HumanCursor {
    public enum ClickType { MOVE_ONLY, LEFT, DOUBLE, RIGHT, MIDDLE }

    public static final class MoveResult {
        public int targetX, targetY, actualX, actualY, steps;
        public long glideMs;
        public boolean aborted;
    }

    public static volatile Point lastProtonPos = null;

    private HumanCursor() {}

    public static final class ScreenCoords {
        private ScreenCoords() {}

        public static Rectangle primaryLogicalBounds() {
            if (GraphicsEnvironment.isHeadless()) return new Rectangle(0, 0, 1920, 1080);
            try {
                return GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .getDefaultScreenDevice().getDefaultConfiguration().getBounds();
            } catch (Throwable t) {
                try {
                    Dimension d = Toolkit.getDefaultToolkit().getScreenSize();
                    return new Rectangle(0, 0, Math.max(1, d.width), Math.max(1, d.height));
                } catch (Throwable ignored) {
                    return new Rectangle(0, 0, 1920, 1080);
                }
            }
        }

        public static double[] primaryScale() {
            double sx = 1.0, sy = 1.0;
            try {
                AffineTransform tx = GraphicsEnvironment.getLocalGraphicsEnvironment()
                        .getDefaultScreenDevice().getDefaultConfiguration().getDefaultTransform();
                if (tx != null && tx.getScaleX() > 0.25 && tx.getScaleY() > 0.25) {
                    sx = tx.getScaleX();
                    sy = tx.getScaleY();
                }
            } catch (Throwable ignored) {}
            return new double[]{sx, sy};
        }

        public static double[] primaryScaleWithPhysicalHint(int primaryPhysW, int primaryPhysH) {
            double[] sc = primaryScale();
            double sx = sc[0], sy = sc[1];
            if (primaryPhysW > 100 && primaryPhysH > 100 && Math.abs(sx - 1.0) < 0.02) {
                Rectangle lb = primaryLogicalBounds();
                if (lb.width > 0 && lb.height > 0) {
                    double rx = (double) primaryPhysW / lb.width;
                    double ry = (double) primaryPhysH / lb.height;
                    if (Math.abs(rx - 1.0) > 0.03) sx = rx;
                    if (Math.abs(ry - 1.0) > 0.03) sy = ry;
                }
            }
            return new double[]{sx, sy};
        }

        public static int[] physicalToLogical(int physX, int physY, double scaleX, double scaleY) {
            double sx = scaleX > 0.25 ? scaleX : 1.0;
            double sy = scaleY > 0.25 ? scaleY : 1.0;
            return new int[]{(int) Math.round(physX / sx), (int) Math.round(physY / sy)};
        }

        public static int[] physicalToLogical(int physX, int physY) {
            double[] sc = primaryScale();
            return physicalToLogical(physX, physY, sc[0], sc[1]);
        }

        /** Maps normalized 0-1000 bounding box [ymin, xmin, ymax, xmax] directly to Robot logical coords. */
        public static int[] box2dToLogical(double ymin, double xmin, double ymax, double xmax, Rectangle captureLogicalBounds) {
            Rectangle b = captureLogicalBounds != null ? captureLogicalBounds : primaryLogicalBounds();
            double nxmin = Math.max(0.0, Math.min(1000.0, xmin));
            double nxmax = Math.max(0.0, Math.min(1000.0, xmax));
            double nymin = Math.max(0.0, Math.min(1000.0, ymin));
            double nymax = Math.max(0.0, Math.min(1000.0, ymax));
            double nx = (nxmin + nxmax) * 0.5 / 1000.0;
            double ny = (nymin + nymax) * 0.5 / 1000.0;
            int rx = b.x + (int) Math.round(nx * b.width);
            int ry = b.y + (int) Math.round(ny * b.height);
            rx = Math.max(b.x, Math.min(b.x + Math.max(1, b.width) - 1, rx));
            ry = Math.max(b.y, Math.min(b.y + Math.max(1, b.height) - 1, ry));
            return new int[]{rx, ry};
        }

        /** Maps normalized 0-1000 center point [nx, ny] directly to Robot logical coords. */
        public static int[] normalizedPointToLogical(double nx0To1000, double ny0To1000, Rectangle captureLogicalBounds) {
            return box2dToLogical(ny0To1000, nx0To1000, ny0To1000, nx0To1000, captureLogicalBounds);
        }

        /** Maps Gemini Computer Use 0-999 normalized point (x, y) directly to Robot logical coords. */
        public static int[] normalized999ToLogical(double nx0To999, double ny0To999, Rectangle captureLogicalBounds) {
            Rectangle b = captureLogicalBounds != null ? captureLogicalBounds : primaryLogicalBounds();
            double nx = Math.max(0.0, Math.min(999.0, nx0To999)) / 999.0;
            double ny = Math.max(0.0, Math.min(999.0, ny0To999)) / 999.0;
            int rx = b.x + (int) Math.round(nx * b.width);
            int ry = b.y + (int) Math.round(ny * b.height);
            rx = Math.max(b.x, Math.min(b.x + Math.max(1, b.width) - 1, rx));
            ry = Math.max(b.y, Math.min(b.y + Math.max(1, b.height) - 1, ry));
            return new int[]{rx, ry};
        }

        /** Parses [ymin, xmin, ymax, xmax] from "box_2d" (or fallback 4-number "box"). */
        public static double[] parseBox2d(Map<?, ?> m) {
            if (m == null) return null;
            Object raw = m.get("box_2d");
            if (!(raw instanceof List)) raw = m.get("box");
            if (!(raw instanceof List)) return null;
            List<?> b = (List<?>) raw;
            if (b.size() < 4) return null;
            try {
                double v0 = AppState.num(b.get(0));
                double v1 = AppState.num(b.get(1));
                double v2 = AppState.num(b.get(2));
                double v3 = AppState.num(b.get(3));
                if (v0 < 0 || v1 < 0 || v2 < 0 || v3 < 0 || v0 > 1000 || v1 > 1000 || v2 > 1000 || v3 > 1000) return null;
                return new double[]{v0, v1, v2, v3};
            } catch (Exception e) {
                return null;
            }
        }

        /** Closed-loop verification after Robot.mouseMove: corrects >2px Windows HiDPI rounding drift once. */
        public static int[] verifyAndCorrectMove(Robot robot, int rx, int ry) {
            if (robot == null) return new int[]{rx, ry};
            try {
                PointerInfo pi = MouseInfo.getPointerInfo();
                if (pi != null) {
                    Point actual = pi.getLocation();
                    if (Math.abs(actual.x - rx) > 2 || Math.abs(actual.y - ry) > 2) {
                        robot.mouseMove(rx, ry);
                        pi = MouseInfo.getPointerInfo();
                        if (pi != null) actual = pi.getLocation();
                    }
                    return new int[]{actual.x, actual.y};
                }
            } catch (Throwable ignored) {}
            return new int[]{rx, ry};
        }
    }

    public static void syncLastPointerFromScreen() {
        try {
            PointerInfo pi = MouseInfo.getPointerInfo();
            if (pi != null && pi.getLocation() != null) lastProtonPos = new Point(pi.getLocation());
        } catch (Throwable ignored) {}
    }

    public static boolean didUserTakeControl(double thresholdPx) {
        Point prev = lastProtonPos;
        if (prev == null) return false;
        try {
            PointerInfo pi = MouseInfo.getPointerInfo();
            if (pi == null || pi.getLocation() == null) return false;
            Point cur = pi.getLocation();
            if (cur.x <= 2 && cur.y <= 2 && (prev.x > 30 || prev.y > 30)) return true;
            return Math.hypot(cur.x - prev.x, cur.y - prev.y) > thresholdPx;
        } catch (Throwable ignored) { return false; }
    }

    public static void pauseForUserYield(Object brain, String reason) throws AppState.CompanionAbort {
        if (brain == null) return;
        Brain b = brain instanceof Brain ? (Brain) brain : null;
        String msg = (reason == null || reason.trim().isEmpty()) ? "Paused \u2014 you took control" : reason.trim();
        if (b != null) b.log(msg);
        boolean compPaused = b != null && b.companion != null && b.companion.isPaused();
        if (b != null && b.companion != null && (ActionPillOverlay.isActiveVisible() || compPaused)) {
            try { if (!b.companion.isPaused()) b.companion.onPause(true, msg); } catch (Throwable ignored) {}
            while (b.companion.isPaused()) {
                if (b.companion.isAborted() || b.isTaskAborted()) throw new AppState.CompanionAbort();
                try { Thread.sleep(100); } catch (InterruptedException ie) { throw new AppState.CompanionAbort(); }
            }
            if (b.companion.isAborted() || b.isTaskAborted()) throw new AppState.CompanionAbort();
            try { b.companion.onPause(false, "Resuming..."); } catch (Throwable ignored) {}
            syncLastPointerFromScreen();
            return;
        }
        throw new AppState.CompanionAbort();
    }

    public static void checkUserYield(Object brain) throws AppState.CompanionAbort {
        if (brain instanceof Brain) ((Brain) brain).abortCheck();
        if (AppState.executionMode == ExecutionMode.DRIVE) {
            if (didUserTakeControl(AppState.takeoverThresholdPx)) {
                AppState.abortAndPurge("User takeover");
                throw new AppState.CompanionAbort();
            }
            return;
        }
        if (didUserTakeControl(45.0)) {
            pauseForUserYield(brain, "Paused \u2014 you took control");
        }
    }

    /** Planned cubic ease-in-out + perpendicular quadratic Bezier arc (60-90 steps). */
    public static List<Point> computeTrajectory(int startX, int startY, int targetX, int targetY, int steps, double arcPx) {
        int n = Math.max(1, steps);
        List<Point> pts = new ArrayList<>(n);
        double dx = targetX - startX;
        double dy = targetY - startY;
        double dist = Math.hypot(dx, dy);
        double perpX = dist > 1e-3 ? -dy / dist : 0.0;
        double perpY = dist > 1e-3 ?  dx / dist : 0.0;
        double ctrlX = (startX + targetX) * 0.5 + perpX * arcPx;
        double ctrlY = (startY + targetY) * 0.5 + perpY * arcPx;

        for (int i = 1; i <= n; i++) {
            double u = (double) i / n;
            double t = u < 0.5 ? 4.0 * u * u * u : 1.0 - Math.pow(-2.0 * u + 2.0, 3) / 2.0;
            double omt = 1.0 - t;
            double x = omt * omt * startX + 2.0 * omt * t * ctrlX + t * t * targetX;
            double y = omt * omt * startY + 2.0 * omt * t * ctrlY + t * t * targetY;
            pts.add(new Point((int) Math.round(x), (int) Math.round(y)));
        }
        return pts;
    }

    public static MoveResult moveAndClick(Robot robot, int targetX, int targetY, ClickType type,
                                          BooleanSupplier abortCheck) throws Exception {
        return moveAndClick(robot, targetX, targetY, type, abortCheck, null, null);
    }

    public static MoveResult moveAndClick(Robot robot, int targetX, int targetY, ClickType type,
                                          BooleanSupplier abortCheck, LockSource lockSource) throws Exception {
        return moveAndClick(robot, targetX, targetY, type, abortCheck, lockSource, null);
    }

    public static MoveResult moveAndClick(Robot robot, int targetX, int targetY, ClickType type,
                                          BooleanSupplier abortCheck, LockSource lockSource,
                                          String actionTag) throws Exception {
        Robot rb = robot != null ? robot : new Robot();
        Rectangle vb = AppState.virtualBounds();
        int tx = Math.max(vb.x, Math.min(vb.x + Math.max(1, vb.width) - 1, targetX));
        int ty = Math.max(vb.y, Math.min(vb.y + Math.max(1, vb.height) - 1, targetY));

        if (AppState.executionMode == ExecutionMode.DRY_RUN) {
            MoveResult dry = new MoveResult();
            dry.targetX = tx;
            dry.targetY = ty;
            dry.actualX = tx;
            dry.actualY = ty;
            dry.steps = 0;
            dry.glideMs = 0L;
            String tag = (actionTag != null && !actionTag.isEmpty())
                    ? actionTag
                    : ("[DRY-RUN] " + (type == null ? "Click" : type.name()));
            TargetRingOverlay.showDryRunPreview(tx, ty, tag);
            return dry;
        }

        Point start = new Point(tx, ty);
        try {
            PointerInfo pi = MouseInfo.getPointerInfo();
            if (pi != null && pi.getLocation() != null) start = pi.getLocation();
        } catch (Throwable ignored) {}

        double dist = Math.hypot(tx - start.x, ty - start.y);
        MoveResult res = new MoveResult();
        res.targetX = tx;
        res.targetY = ty;

        long t0 = System.nanoTime();
        if (dist >= 3.0) {
            // Steady predictable 220-320ms glide proportional to distance
            long targetGlideMs = Math.round(220.0 + Math.min(100.0, dist * 0.10));
            int steps = Math.max(60, Math.min(90, (int) Math.round(targetGlideMs / 3.0)));
            double mag = Math.min(24.0, Math.max(8.0, dist * 0.035));
            double sign = ((tx + ty) % 2 == 0) ? 1.0 : -1.0;
            List<Point> traj = computeTrajectory(start.x, start.y, tx, ty, steps, sign * mag);
            boolean checkCornerFailsafe = !(start.x <= 8 && start.y <= 8) && !(tx <= 30 && ty <= 30);

            res.steps = traj.size();
            long targetEndNs = t0 + targetGlideMs * 1_000_000L;
            for (int i = 0; i < traj.size(); i++) {
                if (abortCheck != null && abortCheck.getAsBoolean()) {
                    res.aborted = true;
                    throw new AppState.CompanionAbort();
                }
                if (checkCornerFailsafe && i >= 4 && (i % 6 == 0)) {
                    try {
                        PointerInfo pi = MouseInfo.getPointerInfo();
                        if (pi != null) {
                            Point cur = pi.getLocation();
                            if (cur.x <= 2 && cur.y <= 2) {
                                res.aborted = true;
                                throw new AppState.CompanionAbort();
                            }
                        }
                    } catch (AppState.CompanionAbort ca) { throw ca; }
                    catch (Throwable ignored) {}
                }
                Point p = traj.get(i);
                rb.mouseMove(p.x, p.y);
                long nowNs = System.nanoTime();
                if (nowNs < targetEndNs) {
                    long remMs = (targetEndNs - nowNs) / 1_000_000L;
                    long remSteps = Math.max(1L, traj.size() - i);
                    long slp = Math.max(1L, Math.min(4L, remMs / remSteps));
                    Thread.sleep(slp);
                }
            }
        } else {
            res.steps = 1;
        }

        if (abortCheck != null && abortCheck.getAsBoolean()) {
            res.aborted = true;
            throw new AppState.CompanionAbort();
        }
        rb.mouseMove(tx, ty);
        int[] actual = ScreenCoords.verifyAndCorrectMove(rb, tx, ty);
        res.actualX = actual[0];
        res.actualY = actual[1];
        res.glideMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        lastProtonPos = new Point(res.actualX, res.actualY);

        // Steady 60ms settle hover so web hover menus/buttons register reliably
        Thread.sleep(60);

        if (type != null && type != ClickType.MOVE_ONLY) {
            if (lockSource != null) {
                TargetRingOverlay.flashBeforeClick(res.actualX, res.actualY, lockSource, actionTag);
            }
            int btn = (type == ClickType.RIGHT) ? InputEvent.BUTTON3_DOWN_MASK
                    : (type == ClickType.MIDDLE ? InputEvent.BUTTON2_DOWN_MASK : InputEvent.BUTTON1_DOWN_MASK);
            int count = (type == ClickType.DOUBLE) ? 2 : 1;
            for (int i = 0; i < count; i++) {
                if (abortCheck != null && abortCheck.getAsBoolean()) {
                    res.aborted = true;
                    throw new AppState.CompanionAbort();
                }
                rb.mousePress(btn);
                Thread.sleep(50);
                rb.mouseRelease(btn);
                if (i + 1 < count) Thread.sleep(65);
            }
        }
        syncLastPointerFromScreen();
        return res;
    }
}
