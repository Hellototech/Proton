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
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import proton.ai.Brain;
import proton.core.AppState;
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
    private static volatile boolean robotMoveStalled = false;
    private static volatile boolean win32WarnedUipi = false;

    private HumanCursor() {}

    /**
     * Persistent DPI-aware Win32 cursor helper used automatically when Java's
     * {@link Robot#mouseMove(int, int)} stalls or drifts on Windows 11 HiDPI displays.
     * Uses pure {@code java.base} ProcessBuilder + PowerShell P/Invoke (zero extra modules).
     */
    private static final class Win32CursorBridge {
        private static final Object LOCK = new Object();
        private static Process proc;
        private static BufferedWriter in;
        private static BufferedReader out;
        private static boolean failed;

        private static final String PS_SCRIPT =
                "Add-Type -TypeDefinition @'\n"
                + "using System;\n"
                + "using System.Runtime.InteropServices;\n"
                + "public static class ProtonWinCursor {\n"
                + "  [StructLayout(LayoutKind.Sequential)] public struct POINT { public int X; public int Y; }\n"
                + "  [DllImport(\"user32.dll\")] public static extern bool SetCursorPos(int X, int Y);\n"
                + "  [DllImport(\"user32.dll\")] public static extern bool GetCursorPos(out POINT p);\n"
                + "  [DllImport(\"user32.dll\")] public static extern void mouse_event(uint f, uint dx, uint dy, uint d, UIntPtr e);\n"
                + "  [DllImport(\"user32.dll\")] public static extern bool SetProcessDpiAwarenessContext(IntPtr v);\n"
                + "  public const uint LEFTDOWN=0x0002, LEFTUP=0x0004, RIGHTDOWN=0x0008, RIGHTUP=0x0010, MIDDLEDOWN=0x0020, MIDDLEUP=0x0040;\n"
                + "  public static void InitDpi() { try { SetProcessDpiAwarenessContext(new IntPtr(-4)); } catch {} }\n"
                + "}\n"
                + "'@\n"
                + "[ProtonWinCursor]::InitDpi()\n"
                + "[Console]::Out.WriteLine('READY')\n"
                + "[Console]::Out.Flush()\n"
                + "while (($line = [Console]::In.ReadLine()) -ne $null) {\n"
                + "  $parts = $line.Split(' ')\n"
                + "  $cmd = $parts[0]\n"
                + "  if ($cmd -eq 'M' -and $parts.Length -ge 3) {\n"
                + "    $x = [int]$parts[1]; $y = [int]$parts[2]\n"
                + "    $ok = [ProtonWinCursor]::SetCursorPos($x, $y)\n"
                + "    $pt = New-Object ProtonWinCursor+POINT\n"
                + "    [ProtonWinCursor]::GetCursorPos([ref]$pt) | Out-Null\n"
                + "    [Console]::Out.WriteLine(($ok.ToString()) + ' ' + $pt.X + ' ' + $pt.Y)\n"
                + "    [Console]::Out.Flush()\n"
                + "  } elseif ($cmd -eq 'C' -and $parts.Length -ge 3) {\n"
                + "    $b = $parts[1]; $cnt = [int]$parts[2]\n"
                + "    $dn = [ProtonWinCursor]::LEFTDOWN; $up = [ProtonWinCursor]::LEFTUP\n"
                + "    if ($b -eq 'R') { $dn = [ProtonWinCursor]::RIGHTDOWN; $up = [ProtonWinCursor]::RIGHTUP }\n"
                + "    elseif ($b -eq 'M') { $dn = [ProtonWinCursor]::MIDDLEDOWN; $up = [ProtonWinCursor]::MIDDLEUP }\n"
                + "    for ($i = 0; $i -lt $cnt; $i++) {\n"
                + "      [ProtonWinCursor]::mouse_event($dn, 0, 0, 0, [UIntPtr]::Zero)\n"
                + "      Start-Sleep -Milliseconds 45\n"
                + "      [ProtonWinCursor]::mouse_event($up, 0, 0, 0, [UIntPtr]::Zero)\n"
                + "      if ($i + 1 -lt $cnt) { Start-Sleep -Milliseconds 60 }\n"
                + "    }\n"
                + "    [Console]::Out.WriteLine('OK')\n"
                + "    [Console]::Out.Flush()\n"
                + "  } elseif ($cmd -eq 'Q') {\n"
                + "    break\n"
                + "  }\n"
                + "}\n";

        static boolean ensureStarted() {
            if (!AppState.isWin()) return false;
            synchronized (LOCK) {
                if (failed) return false;
                if (proc != null && proc.isAlive() && in != null && out != null) return true;
                try {
                    String encoded = java.util.Base64.getEncoder().encodeToString(
                            PS_SCRIPT.getBytes(StandardCharsets.UTF_16LE));
                    ProcessBuilder pb = new ProcessBuilder(
                            "powershell.exe", "-NoProfile", "-NonInteractive", "-NoLogo",
                            "-WindowStyle", "Hidden", "-EncodedCommand", encoded);
                    pb.redirectErrorStream(false);
                    proc = pb.start();
                    in = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
                    out = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
                    String ready = out.readLine();
                    if (ready != null && ready.trim().contains("READY")) {
                        return true;
                    }
                    failed = true;
                    destroyLocked();
                    return false;
                } catch (Throwable t) {
                    failed = true;
                    destroyLocked();
                    return false;
                }
            }
        }

        static int[] movePhysical(int physX, int physY) {
            if (!ensureStarted()) return null;
            synchronized (LOCK) {
                try {
                    in.write("M " + physX + " " + physY + "\n");
                    in.flush();
                    String resp = out.readLine();
                    if (resp == null) { destroyLocked(); return null; }
                    String[] p = resp.trim().split("\\s+");
                    if (p.length >= 3) {
                        boolean ok = Boolean.parseBoolean(p[0]);
                        int ax = Integer.parseInt(p[1]);
                        int ay = Integer.parseInt(p[2]);
                        if (!ok && !win32WarnedUipi) {
                            win32WarnedUipi = true;
                            System.out.println("[proton] cursor move blocked by Windows UIPI/sandbox (SetCursorPos=false). Run outside sandbox or match target elevation.");
                        }
                        return new int[]{ax, ay};
                    }
                } catch (Throwable t) {
                    destroyLocked();
                }
                return null;
            }
        }

        static boolean click(ClickType type) {
            if (!ensureStarted()) return false;
            String b = type == ClickType.RIGHT ? "R" : (type == ClickType.MIDDLE ? "M" : "L");
            int count = type == ClickType.DOUBLE ? 2 : 1;
            synchronized (LOCK) {
                try {
                    in.write("C " + b + " " + count + "\n");
                    in.flush();
                    String resp = out.readLine();
                    return resp != null && resp.trim().startsWith("OK");
                } catch (Throwable t) {
                    destroyLocked();
                    return false;
                }
            }
        }

        private static void destroyLocked() {
            try { if (in != null) in.close(); } catch (Throwable ignored) {}
            try { if (out != null) out.close(); } catch (Throwable ignored) {}
            try { if (proc != null) proc.destroyForcibly(); } catch (Throwable ignored) {}
            in = null;
            out = null;
            proc = null;
        }
    }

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

        /** Closed-loop verification after Robot.mouseMove: corrects HiDPI/JDK drift via Win32 SetCursorPos fallback. */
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
                    if ((Math.abs(actual.x - rx) > 4 || Math.abs(actual.y - ry) > 4) && AppState.isWin()) {
                        int[] sc = logicalToPhysical(rx, ry);
                        int[] wActual = Win32CursorBridge.movePhysical(sc[0], sc[1]);
                        if (wActual != null) {
                            int[] back = physicalToLogical(wActual[0], wActual[1], sc[2] / 1000.0, sc[3] / 1000.0);
                            if (Math.abs(back[0] - rx) <= 4 && Math.abs(back[1] - ry) <= 4) {
                                robotMoveStalled = true;
                            }
                            return back;
                        }
                    }
                    return new int[]{actual.x, actual.y};
                }
            } catch (Throwable ignored) {}
            return new int[]{rx, ry};
        }

        /** Returns [physX, physY, scaleX*1000, scaleY*1000] using the device containing (lx, ly). */
        public static int[] logicalToPhysical(int lx, int ly) {
            double sx = 1.0, sy = 1.0;
            try {
                GraphicsEnvironment ge = GraphicsEnvironment.getLocalGraphicsEnvironment();
                java.awt.GraphicsDevice best = ge.getDefaultScreenDevice();
                for (java.awt.GraphicsDevice gd : ge.getScreenDevices()) {
                    Rectangle b = gd.getDefaultConfiguration().getBounds();
                    if (b.contains(lx, ly)) {
                        best = gd;
                        break;
                    }
                }
                AffineTransform tx = best.getDefaultConfiguration().getDefaultTransform();
                if (tx != null && tx.getScaleX() > 0.25 && tx.getScaleY() > 0.25) {
                    sx = tx.getScaleX();
                    sy = tx.getScaleY();
                }
            } catch (Throwable ignored) {}
            return new int[]{
                (int) Math.round(lx * sx),
                (int) Math.round(ly * sy),
                (int) Math.round(sx * 1000.0),
                (int) Math.round(sy * 1000.0)
            };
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
        double thresh = AppState.takeoverThresholdPx <= 6 ? 18.0 : 45.0;
        if (didUserTakeControl(thresh)) {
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
        boolean usedWin32 = AppState.isWin() && robotMoveStalled;
        if (dist >= 3.0) {
            if (usedWin32) {
                int wSteps = Math.max(10, Math.min(20, (int) Math.round(dist / 55.0)));
                double mag = Math.min(22.0, Math.max(6.0, dist * 0.03));
                double sign = ((tx + ty) % 2 == 0) ? 1.0 : -1.0;
                List<Point> traj = computeTrajectory(start.x, start.y, tx, ty, wSteps, sign * mag);
                res.steps = traj.size();
                for (Point p : traj) {
                    if (abortCheck != null && abortCheck.getAsBoolean()) {
                        res.aborted = true;
                        throw new AppState.CompanionAbort();
                    }
                    int[] lp = ScreenCoords.logicalToPhysical(p.x, p.y);
                    Win32CursorBridge.movePhysical(lp[0], lp[1]);
                    Thread.sleep(9);
                }
                int[] endLp = ScreenCoords.logicalToPhysical(tx, ty);
                int[] wAct = Win32CursorBridge.movePhysical(endLp[0], endLp[1]);
                if (wAct != null) {
                    int[] back = ScreenCoords.physicalToLogical(wAct[0], wAct[1], endLp[2] / 1000.0, endLp[3] / 1000.0);
                    res.actualX = back[0];
                    res.actualY = back[1];
                } else {
                    res.actualX = tx;
                    res.actualY = ty;
                }
            } else {
                // Steady predictable 220-320ms glide proportional to distance
                long targetGlideMs = Math.round(220.0 + Math.min(100.0, dist * 0.10));
                int steps = Math.max(60, Math.min(90, (int) Math.round(targetGlideMs / 3.0)));
                double mag = Math.min(24.0, Math.max(8.0, dist * 0.035));
                double sign = ((tx + ty) % 2 == 0) ? 1.0 : -1.0;
                List<Point> traj = computeTrajectory(start.x, start.y, tx, ty, steps, sign * mag);
                boolean checkCornerFailsafe = !(start.x <= 8 && start.y <= 8) && !(tx <= 30 && ty <= 30);

                res.steps = traj.size();
                long targetEndNs = t0 + targetGlideMs * 1_000_000L;
                int probeIdx = Math.min(14, Math.max(4, traj.size() / 4));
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
                    // Detect Windows 11 HiDPI / JDK Robot.mouseMove stall early and switch live to Win32 SetCursorPos
                    if (i == probeIdx && AppState.isWin() && dist >= 40.0) {
                        try {
                            PointerInfo pi = MouseInfo.getPointerInfo();
                            if (pi != null) {
                                Point cur = pi.getLocation();
                                double plannedMoved = Math.hypot(p.x - start.x, p.y - start.y);
                                double actualGap = Math.hypot(cur.x - p.x, cur.y - p.y);
                                if (plannedMoved >= 18.0 && actualGap > Math.max(12.0, plannedMoved * 0.45)) {
                                    int[] testLp = ScreenCoords.logicalToPhysical(p.x, p.y);
                                    int[] wTest = Win32CursorBridge.movePhysical(testLp[0], testLp[1]);
                                    if (wTest != null) {
                                        int[] wBack = ScreenCoords.physicalToLogical(wTest[0], wTest[1], testLp[2] / 1000.0, testLp[3] / 1000.0);
                                        if (Math.hypot(wBack[0] - p.x, wBack[1] - p.y) <= 6.0) {
                                            System.out.println("[proton] Robot.mouseMove stalled on HiDPI -> switched to Win32 SetCursorPos live glide");
                                            robotMoveStalled = true;
                                            usedWin32 = true;
                                            for (int k = i + 1; k < traj.size(); k += 4) {
                                                if (abortCheck != null && abortCheck.getAsBoolean()) {
                                                    res.aborted = true;
                                                    throw new AppState.CompanionAbort();
                                                }
                                                Point pk = traj.get(k);
                                                int[] lpk = ScreenCoords.logicalToPhysical(pk.x, pk.y);
                                                Win32CursorBridge.movePhysical(lpk[0], lpk[1]);
                                                Thread.sleep(9);
                                            }
                                            break;
                                        }
                                    }
                                }
                            }
                        } catch (AppState.CompanionAbort ca) { throw ca; }
                        catch (Throwable ignored) {}
                    }
                    long nowNs = System.nanoTime();
                    if (nowNs < targetEndNs) {
                        long remMs = (targetEndNs - nowNs) / 1_000_000L;
                        long remSteps = Math.max(1L, traj.size() - i);
                        long slp = Math.max(1L, Math.min(4L, remMs / remSteps));
                        Thread.sleep(slp);
                    }
                }
            }
        } else {
            res.steps = 1;
        }

        if (abortCheck != null && abortCheck.getAsBoolean()) {
            res.aborted = true;
            throw new AppState.CompanionAbort();
        }
        if (usedWin32) {
            int[] endLp = ScreenCoords.logicalToPhysical(tx, ty);
            int[] wAct = Win32CursorBridge.movePhysical(endLp[0], endLp[1]);
            if (wAct != null) {
                int[] back = ScreenCoords.physicalToLogical(wAct[0], wAct[1], endLp[2] / 1000.0, endLp[3] / 1000.0);
                res.actualX = back[0];
                res.actualY = back[1];
            } else {
                res.actualX = tx;
                res.actualY = ty;
            }
        } else {
            rb.mouseMove(tx, ty);
            int[] actual = ScreenCoords.verifyAndCorrectMove(rb, tx, ty);
            res.actualX = actual[0];
            res.actualY = actual[1];
            if (robotMoveStalled) usedWin32 = true;
        }
        res.glideMs = Math.max(1L, (System.nanoTime() - t0) / 1_000_000L);
        lastProtonPos = new Point(res.actualX, res.actualY);

        // Steady 60ms settle so web/Electron controls register pointer arrival reliably
        Thread.sleep(60);

        if (type != null && type != ClickType.MOVE_ONLY) {
            if (lockSource != null) {
                TargetRingOverlay.flashBeforeClick(res.actualX, res.actualY, lockSource, actionTag);
            }
            if (abortCheck != null && abortCheck.getAsBoolean()) {
                res.aborted = true;
                throw new AppState.CompanionAbort();
            }
            if (usedWin32 && AppState.isWin()) {
                Win32CursorBridge.click(type);
            } else {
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
        }
        syncLastPointerFromScreen();
        return res;
    }
}
