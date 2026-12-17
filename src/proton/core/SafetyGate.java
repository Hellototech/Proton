package proton.core;

import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class SafetyGate {
    public enum Decision { ALLOW, BLOCK_DESTRUCTIVE, REQUIRE_CONFIRM }

    public static final class Verdict {
        public final Decision decision;
        public final String reason;
        public final String matchedPattern;
        public Verdict(Decision decision, String reason, String matchedPattern) {
            this.decision = decision;
            this.reason = reason == null ? "" : reason;
            this.matchedPattern = matchedPattern == null ? "" : matchedPattern;
        }
        public boolean isAllowed() { return decision == Decision.ALLOW; }
        public boolean isBlocked() { return decision == Decision.BLOCK_DESTRUCTIVE; }
        public boolean needsConfirm() { return decision == Decision.REQUIRE_CONFIRM; }
    }

    @FunctionalInterface
    public interface RiskEvaluator {
        boolean isActionRisky(Object brain, String action, String target, String windowTitle);
    }

    @FunctionalInterface
    public interface FallbackApprovalHandler {
        boolean requestFallbackApproval(Object brain, String prompt, long runEpoch);
    }

    private static final Pattern DESTRUCTIVE_SHELL_RX = Pattern.compile(
        "(?i)("
        + "\\brm\\s+-[a-z]*r[a-z]*f|\\brm\\s+-[a-z]*f[a-z]*r|\\brm\\s+-rf\\b"
        + "|\\bdel\\s+(?:[^;&|\\r\\n]*\\s)?(?:\\/f\\b[^;&|\\r\\n]*\\/s\\b[^;&|\\r\\n]*\\/q\\b|\\/s\\b[^;&|\\r\\n]*\\/q\\b[^;&|\\r\\n]*\\/f\\b)"
        + "|\\b(?:rd|rmdir)\\s+(?:[^;&|\\r\\n]*\\s)?(?:\\/s\\b[^;&|\\r\\n]*\\/q\\b|\\/q\\b[^;&|\\r\\n]*\\/s\\b)"
        + "|\\bremove-item\\b[^;&|\\r\\n]*-recurse\\b[^;&|\\r\\n]*-force\\b"
        + "|(?:^|[;&|()\\s])format\\s+"
        + "|\\bdiskpart\\b"
        + "|(?:^|[;&|()\\s])shutdown\\s+"
        + "|\\breg\\s+delete\\b"
        + "|\\bbcdedit\\b"
        + "|\\bcipher\\s+\\/w\\b"
        + "|\\bpowershell(?:\\.exe)?\\b[^\\r\\n]*\\s-(?:enc|encodedcommand)\\b"
        + "|\\b(?:curl|wget)\\b[^\\r\\n|]*\\|\\s*(?:sh|bash|zsh)\\b"
        + "|\\b(?:irm|iwr|invoke-webrequest|invoke-restmethod)\\b[^\\r\\n|]*\\|\\s*(?:iex|invoke-expression)\\b"
        + ")");

    private static final Pattern CONFIRM_TARGET_RX = Pattern.compile(
        "(?i)\\b(send\\s+email|send\\s+message|send\\s+mail|send|post|permanently\\s+delete|delete\\s+account|delete|remove|pay\\s+now|pay|buy\\s+now|place\\s+order|checkout|confirm\\s+purchase|submit\\s+payment|transfer|quit)\\b");

    private static final Pattern CONFIRM_AUTH_SCREEN_RX = Pattern.compile(
        "(?i)\\b(sign\\s+in|log\\s+in|login|otp|one[-\\s]?time\\s+(?:code|password)|2fa|two[-\\s]?factor|verification\\s+code|enter\\s+password|password|captcha|verify\\s+you\\s+are\\s+human|i'm\\s+not\\s+a\\s+robot|credit\\s+card|debit\\s+card|cvv|netbanking)\\b");

    private static volatile CompletableFuture<Boolean> activeApprovalFuture;
    public static volatile Function<String, CompletableFuture<Boolean>> customApprovalPresenter;
    public static volatile RiskEvaluator riskEvaluator;
    public static volatile Predicate<Object> taskAbortChecker;
    public static volatile FallbackApprovalHandler fallbackApprovalHandler;

    private SafetyGate() {}

    public static Verdict evaluate(String action, String targetLabel, String windowTitle) {
        String act = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        String tgt = targetLabel == null ? "" : targetLabel.trim();
        String win = windowTitle == null ? "" : windowTitle.trim();

        if ("shell".equals(act) || "cmd".equals(act) || "run_shell".equals(act)) {
            Matcher dm = DESTRUCTIVE_SHELL_RX.matcher(tgt);
            if (dm.find()) {
                return new Verdict(Decision.BLOCK_DESTRUCTIVE,
                        "Blocked destructive command (" + dm.group(1).trim() + ")", dm.group(1).trim());
            }
            return new Verdict(Decision.ALLOW, "", "");
        }

        if ("wait".equals(act) || "scroll".equals(act) || "cdp_scroll".equals(act)
                || "find".equals(act) || "find_control".equals(act) || "done".equals(act)
                || "capture_screenshot".equals(act) || "record_clip".equals(act)) {
            return new Verdict(Decision.ALLOW, "", "");
        }

        // Also guard against destructive commands accidentally typed into a terminal window
        if ("type".equals(act) || "cdp_type".equals(act)) {
            String winLo = win.toLowerCase(Locale.ROOT);
            if (winLo.contains("powershell") || winLo.contains("terminal") || winLo.contains("cmd") || winLo.contains("bash")) {
                Matcher dm = DESTRUCTIVE_SHELL_RX.matcher(tgt);
                if (dm.find()) {
                    return new Verdict(Decision.BLOCK_DESTRUCTIVE,
                            "Blocked destructive terminal input (" + dm.group(1).trim() + ")", dm.group(1).trim());
                }
            }
        }

        // Check Login/OTP/2FA/CAPTCHA screens first
        Matcher authM = CONFIRM_AUTH_SCREEN_RX.matcher(tgt + " " + win);
        if (authM.find()) {
            String m = authM.group(1).trim();
            return new Verdict(Decision.REQUIRE_CONFIRM,
                    "Confirmation required for sensitive auth/payment step (" + m + ")", m);
        }

        // Check state-mutating clicks/submits/navigations
        boolean checkTargetVerb = !"type".equals(act) && !"cdp_type".equals(act);
        if (checkTargetVerb) {
            Matcher tm = CONFIRM_TARGET_RX.matcher(tgt);
            if (tm.find()) {
                String m = tm.group(1).trim();
                return new Verdict(Decision.REQUIRE_CONFIRM,
                        "Approve before executing \"" + m + "\" on \"" + AppState.shortStr(tgt) + "\"", m);
            }
        }

        return new Verdict(Decision.ALLOW, "", "");
    }

    public static Verdict evaluateWithDecider(Object brain, String action, String targetLabel, String windowTitle) {
        Verdict v = evaluate(action, targetLabel, windowTitle);
        if (!v.isAllowed()) return v;
        String act = action == null ? "" : action.trim().toLowerCase(Locale.ROOT);
        boolean isClickOrPress = act.contains("click") || "press".equals(act) || "hotkey".equals(act) || "cdp_nav".equals(act);
        boolean hasWords = targetLabel != null && targetLabel.trim().matches(".*[a-zA-Z].*");
        RiskEvaluator eval = riskEvaluator;
        if (isClickOrPress && hasWords && brain != null && eval != null) {
            try {
                if (eval.isActionRisky(brain, act, targetLabel, windowTitle)) {
                    return new Verdict(Decision.REQUIRE_CONFIRM,
                            "Approve action on \"" + AppState.shortStr(targetLabel) + "\"", "fast_decider");
                }
            } catch (Throwable ignored) {}
        }
        return v;
    }

    public static void cancelPendingApproval() {
        CompletableFuture<Boolean> f = activeApprovalFuture;
        if (f != null) {
            activeApprovalFuture = null;
            f.complete(Boolean.FALSE);
        }
    }

    public static void resolvePendingApproval(boolean approved) {
        CompletableFuture<Boolean> f = activeApprovalFuture;
        if (f != null) {
            activeApprovalFuture = null;
            f.complete(approved);
        }
    }

    public static boolean requestApproval(Object brain, String summary, long runEpoch) {
        if (!AppState.isEpochCurrent(runEpoch)) return false;
        String prompt = (summary == null || summary.trim().isEmpty())
                ? "Approve sensitive action?" : summary.trim();
        Function<String, CompletableFuture<Boolean>> presenter = customApprovalPresenter;
        if (presenter != null) {
            CompletableFuture<Boolean> fut = presenter.apply(prompt);
            if (fut != null) {
                activeApprovalFuture = fut;
                Predicate<Object> abortChk = taskAbortChecker;
                while (!fut.isDone()) {
                    if (!AppState.isEpochCurrent(runEpoch)
                            || (brain != null && abortChk != null && abortChk.test(brain))
                            || Thread.currentThread().isInterrupted()) {
                        fut.complete(Boolean.FALSE);
                        break;
                    }
                    try { Thread.sleep(50); }
                    catch (InterruptedException ie) {
                        fut.complete(Boolean.FALSE);
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                if (activeApprovalFuture == fut) activeApprovalFuture = null;
                try { return Boolean.TRUE.equals(fut.get()); } catch (Throwable t) { return false; }
            }
        }
        // Fallback to ActionPillOverlay Confirm & Continue / Stop
        FallbackApprovalHandler fb = fallbackApprovalHandler;
        if (brain != null && fb != null) {
            return fb.requestFallbackApproval(brain, prompt, runEpoch);
        }
        return false;
    }
}
