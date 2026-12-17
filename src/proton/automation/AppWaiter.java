package proton.automation;

import java.util.regex.Pattern;
import proton.ai.Brain;
import proton.automation.UiaOcrBridge.UiaBridge;
import proton.core.AppState;

public final class AppWaiter {
    public enum Phase { WAITING_TRANSITION, STILL_LOADING, SETTLED }

    public static final class WaitResult {
        public Phase phase = Phase.WAITING_TRANSITION;
        public boolean transitionDetected;
        public boolean settled;
        public long waitedMs;
        public int calmChecks;
        public double lastDiffPct;
        public String finalTitle = "";
    }

    private static final Pattern HEAVY_APP_RX = Pattern.compile(
        "(?i)\\b(chrome|brave|edge|msedge|firefox|code|vscode|visual studio|electron|figma|slack|discord|notion|spotify|powerpoint|excel|winword|word|android studio|intellij|pycharm)\\b");

    private AppWaiter() {}

    public static boolean isHeavyApp(String name) {
        return name != null && HEAVY_APP_RX.matcher(name).find();
    }

    /** Normalized percentage difference (0.0 - 100.0) across a 64x36 screen hash (ignores micro-shimmer <=18 luma). */
    public static double hashDiffPercent(int[] a, int[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) return 100.0;
        int diff = AppState.thumbDiff(a, b, 18);
        return (diff * 100.0) / a.length;
    }

    public static WaitResult waitForReady(Object brain, String label, long maxWaitMs, String initialTitle) throws AppState.CompanionAbort {
        WaitResult res = new WaitResult();
        if (brain == null) return res;
        long capMs = Math.max(500L, Math.min(15000L, maxWaitMs));
        long t0 = System.currentTimeMillis();
        String prevTitle = initialTitle == null ? "" : initialTitle.trim();
        res.finalTitle = prevTitle;

        Brain b = brain instanceof Brain ? (Brain) brain : null;
        int[] initialHash = null;
        int[] prevHash = null;
        try {
            if (b != null) initialHash = b.snapThumb(64, 36);
            prevHash = initialHash;
        } catch (Throwable ignored) {}

        String waitNote = "Waiting for " + (label == null || label.trim().isEmpty() ? "window" : label.trim()) + " to finish loading...";
        try {
            if (b != null && b.companion != null) b.companion.onStep(0, 1, "gui", waitNote);
        } catch (Throwable ignored) {}

        int consecutiveCalm = 0;
        long minObserveMs = 500L;
        if (AppState.isWin() && !UiaBridge.isReadyFast()) UiaBridge.warmUpAsync();
        while (System.currentTimeMillis() - t0 < capMs) {
            HumanCursor.checkUserYield(brain);
            try { Thread.sleep(250); } catch (InterruptedException ie) { throw new AppState.CompanionAbort(); }
            HumanCursor.checkUserYield(brain);

            String curTitle = prevTitle;
            if (UiaBridge.isReadyFast()) {
                try {
                    UiaBridge.UiaSnapshot s = UiaBridge.scanActiveWindow();
                    if (s != null && s.title != null && !s.title.isEmpty()) curTitle = s.title;
                } catch (Throwable ignored) {}
            }
            if (!curTitle.equals(prevTitle) && !curTitle.isEmpty()) {
                res.transitionDetected = true;
                res.finalTitle = curTitle;
            }

            int[] curHash = prevHash;
            try { if (b != null) curHash = b.snapThumb(64, 36); } catch (Throwable ignored) {}
            double diffFromInitial = hashDiffPercent(initialHash, curHash);
            double diffStep = hashDiffPercent(prevHash, curHash);
            res.lastDiffPct = diffStep;
            if (diffFromInitial > 2.5) res.transitionDetected = true;
            prevHash = curHash;

            long elapsed = System.currentTimeMillis() - t0;
            if (diffStep < 0.8 && (res.transitionDetected || elapsed >= 750L)) {
                consecutiveCalm++;
                res.phase = consecutiveCalm >= 3 ? Phase.SETTLED : Phase.STILL_LOADING;
            } else {
                consecutiveCalm = 0;
                res.phase = res.transitionDetected ? Phase.STILL_LOADING : Phase.WAITING_TRANSITION;
            }

            res.calmChecks = consecutiveCalm;
            if (consecutiveCalm >= 3 && elapsed >= minObserveMs) {
                res.settled = true;
                res.phase = Phase.SETTLED;
                break;
            }
        }
        res.waitedMs = Math.max(1L, System.currentTimeMillis() - t0);
        return res;
    }

    public static WaitResult waitForAppLaunch(Object brain, String appName) throws AppState.CompanionAbort {
        long cap = isHeavyApp(appName) ? 12000L : 5000L;
        String curTitle = "";
        try {
            UiaBridge.UiaSnapshot s = UiaBridge.latest();
            if (s != null && s.title != null) curTitle = s.title;
        } catch (Throwable ignored) {}
        return waitForReady(brain, appName, cap, curTitle);
    }

    public static WaitResult waitAfterClick(Object brain, String label, String prevTitle) throws AppState.CompanionAbort {
        return waitForReady(brain, label, 5000L, prevTitle);
    }
}
