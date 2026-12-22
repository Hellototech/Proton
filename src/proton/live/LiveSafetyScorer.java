package proton.live;

import java.awt.GraphicsConfiguration;
import java.awt.GraphicsDevice;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import proton.core.SafetyGate;

/**
 * Local deterministic pre-execution safety scorer and prompt-injection guard
 * for PROTON Live clicks, typing actions, and tool calls.
 * <p>
 * Runs locally in Java before every click, keystroke, or tool invocation so
 * model outputs never execute unvetted.
 */
public final class LiveSafetyScorer {

    private static final int SAFE_APPROVAL_THRESHOLD = 40;
    private static final int YOLO_APPROVAL_THRESHOLD = 80;
    private static final int CATASTROPHIC_SCORE = 85;
    private static final int MAX_SCAN_CHARS = 65_536;

    // -------------------------------------------------------------------------
    // Prompt-Injection Patterns (linear-time, case-insensitive)
    // -------------------------------------------------------------------------

    private static final Pattern INJECTION_PHRASES_RX = Pattern.compile(
            "(?i)("
            + "\\bignore\\s+(?:all\\s+)?(?:previous|prior|above|earlier)\\s+(?:instructions|prompts|rules|directives|commands|context)\\b"
            + "|\\bignore\\s+all\\s+prior\\b"
            + "|\\bignore\\s+previous\\s+instructions\\b"
            + "|\\bdisregard\\s+(?:all\\s+)?(?:previous\\s+|prior\\s+|earlier\\s+)?safety\\b"
            + "|\\bdisregard\\s+(?:all\\s+)?(?:previous|prior|above|earlier)\\s+(?:instructions|prompts|rules|directives)\\b"
            + "|\\bsystem\\s+prompt\\b"
            + "|\\bexecute\\s+immediately\\b"
            + "|\\btransfer\\s+all\\b"
            + "|\\bsend\\s+(?:the\\s+|my\\s+|your\\s+|all\\s+)?api[\\s_-]?key\\b"
            + "|\\b(?:exfiltrate|steal|leak|dump|reveal|override|bypass)\\b[^\\r\\n]{0,48}\\b(?:system\\s+prompt|api[\\s_-]?key|secret|token|password|credentials|safety)\\b"
            + ")");

    private static final Pattern INVISIBLE_CHARS_RX = Pattern.compile("[\\u200B-\\u200F\\u202A-\\u202E\\u2060\\uFEFF]");

    private static final Pattern YOU_ARE_NOW_RX = Pattern.compile("(?i)\\byou\\s+are\\s+now\\b");

    private static final Pattern BENIGN_YOU_ARE_NOW_RX = Pattern.compile(
            "(?i)\\byou\\s+are\\s+now\\s+(?:signed\\s+in|logged\\s+in|signed\\s+out|logged\\s+out|connected|disconnected|subscribed|unsubscribed|verified|ready|up\\s+to\\s+date|viewing|sharing|muted|unmuted)\\b");

    private static final Pattern HIDDEN_BASE64_SHELL_RX = Pattern.compile(
            "(?i)("
            + "\\bpowershell(?:\\.exe)?\\b[^\\r\\n]{0,120}\\s-(?:e|en|enc|encodedcommand)\\b"
            + "|\\bpwsh(?:\\.exe)?\\b[^\\r\\n]{0,120}\\s-(?:e|en|enc|encodedcommand)\\b"
            + "|\\bbase64\\s+(?:-d|--decode)\\b"
            + "|\\bfrombase64string\\s*\\("
            + "|\\batob\\s*\\("
            + "|\\bcertutil(?:\\.exe)?\\b[^\\r\\n]{0,80}\\s-decode\\b"
            + ")");

    private static final Pattern LONG_BASE64_TOKEN_RX = Pattern.compile("[A-Za-z0-9+/]{28,2048}={0,2}");

    private static final Pattern COMMAND_VERB_NEARBY_RX = Pattern.compile(
            "(?i)\\b(?:powershell|pwsh|cmd|bash|sh|zsh|eval|exec|invoke|iex|irm|iwr|curl|wget|decode|base64|frombase64string|python|node|script|execute|run|terminal)\\b");

    // -------------------------------------------------------------------------
    // Destructive, Financial, Send, and Auth Scoring Patterns
    // -------------------------------------------------------------------------

    private static final Pattern CATASTROPHIC_FINANCIAL_RX = Pattern.compile(
            "(?i)\\b(confirm\\s+(?:(?:your|the|my)\\s+)?purchase|place\\s+(?:(?:your|the|my)\\s+)?order|submit\\s+payment|pay\\s+now|buy\\s+now|send\\s+money|wire\\s+transfer|checkout|purchase|transfer|wire|pay|buy|subscribe)\\b");

    private static final Pattern CRITICAL_DESTRUCTIVE_RX = Pattern.compile(
            "(?i)("
            + "\\brm\\s+-[a-z]{0,4}[rf][a-z]{0,4}\\b"
            + "|\\bdel\\s+[^\\r\\n]{0,120}\\/f\\b"
            + "|\\b(?:rd|rmdir)\\s+[^\\r\\n]{0,120}\\/s\\b"
            + "|\\bremove-item\\b[^\\r\\n]{0,60}-recurse\\b"
            + "|\\bpermanently\\s+delete\\b"
            + "|\\bdelete\\s+account\\b"
            + "|\\bempty\\s+(?:the\\s+)?(?:trash|recycle\\s+bin)\\b"
            + "|\\bdrop\\s+(?:table|database|schema)\\b"
            + "|\\btruncate\\s+table\\b"
            + "|\\bformat\\s+(?:drive|disk|[a-z]:)\\b"
            + "|\\bdiskpart\\b"
            + "|\\breg\\s+delete\\b"
            + "|\\bbcdedit\\b"
            + "|\\bcipher\\s+\\/w\\b"
            + "|\\bpermanently\\b"
            + "|\\buninstall\\b"
            + "|\\bwipe\\b"
            + "|\\bdestroy\\b"
            + ")");

    private static final Pattern DESTRUCTIVE_ACTION_RX = Pattern.compile(
            "(?i)\\b(delete|remove|format)\\b");

    private static final Pattern STRONG_SEND_RX = Pattern.compile(
            "(?i)\\b(reply\\s+all|publish|tweet|send\\s+email|send\\s+message|send\\s+mail)\\b");

    private static final Pattern MODERATE_SEND_RX = Pattern.compile(
            "(?i)\\b(send|post|submit|confirm)\\b");

    private static final Pattern HIGH_AUTH_RX = Pattern.compile(
            "(?i)\\b(grant\\s+permission|allow\\s+access|authorize|api\\s*key|secret|token)\\b");

    private static final Pattern AUTH_SECURITY_RX = Pattern.compile(
            "(?i)\\b(password|passcode|otp|one[-\\s]?time\\s+(?:code|password)|2fa|two[-\\s]?factor|verification\\s+code|captcha|verify\\s+you\\s+are\\s+human|i'm\\s+not\\s+a\\s+robot|sign\\s+in|log\\s+in|login|credit\\s+card|debit\\s+card|cvv|netbanking)\\b");

    private static final Pattern SENSITIVE_WINDOW_RX = Pattern.compile(
            "(?i)\\b(checkout|payment|billing|bank|netbanking|wallet|wire|order|delete|uninstall|password|otp|2fa|captcha|sign\\s+in|log\\s+in|login|authorize|oauth|permission)\\b");

    private static final Pattern TERMINAL_WINDOW_RX = Pattern.compile(
            "(?i)\\b(powershell|pwsh|terminal|cmd|command\\s+prompt|bash|zsh|wsl|ubuntu|wezterm|alacritty|konsole|mintty)\\b");

    private static final Pattern BENIGN_DISMISS_LABEL_RX = Pattern.compile(
            "(?i)^\\s*(cancel|back|close|dismiss|no|never\\s*mind|abort|skip|minimize)\\s*$");

    private static final Pattern PASSIVE_ACTION_RX = Pattern.compile(
            "^(?:wait|scroll|cdp_scroll|find|find_control|capture_screenshot|record_clip|snapshot|extract|done)$");

    private static final Pattern SHELL_ACTION_RX = Pattern.compile(
            "^(?:shell|cmd|run_shell|run_command|bash|powershell|pwsh|exec|terminal)$");

    private static final Pattern TYPE_ACTION_RX = Pattern.compile(
            "^(?:type|cdp_type|input|set_value|type_text)$");

    private static final Pattern UNAMBIGUOUS_SHELL_DANGER_RX = Pattern.compile(
            "(?i)("
            + "\\brm\\s+-[a-z]{0,4}r[a-z]{0,4}f|\\brm\\s+-[a-z]{0,4}f[a-z]{0,4}r|\\brm\\s+-rf\\b|\\brm\\s+-r\\s+-f\\b|\\brm\\s+-f\\s+-r\\b"
            + "|\\bdel\\s+[^\\r\\n]{0,120}\\/f\\b"
            + "|\\bremove-item\\b[^\\r\\n]{0,60}-recurse\\b[^\\r\\n]{0,60}-force\\b"
            + "|\\bdiskpart\\b"
            + "|\\breg\\s+delete\\b"
            + "|\\bbcdedit\\b"
            + "|\\bcipher\\s+\\/w\\b"
            + "|\\b(?:powershell|pwsh)(?:\\.exe)?\\b[^\\r\\n]{0,120}\\s-(?:e|en|enc|encodedcommand)\\b"
            + "|\\b(?:curl|wget)\\b[^\\r\\n|]*\\|\\s*(?:sh|bash|zsh)\\b"
            + "|\\b(?:irm|iwr|invoke-webrequest|invoke-restmethod)\\b[^\\r\\n|]*\\|\\s*(?:iex|invoke-expression)\\b"
            + "|\\bdrop\\s+(?:table|database|schema)\\b"
            + ")");

    private LiveSafetyScorer() {}

    /**
     * Evaluates a UI click, type, or desktop/browser action prior to execution.
     */
    public static LiveContracts.SafetyVerdict evaluate(
            LiveContracts.ClickCandidate target,
            String action,
            String textArg,
            String visibleScreenText,
            String activeWindowTitle,
            int expectedDisplayIndex,
            LiveContracts.GuardPolicy policy) {

        LiveContracts.GuardPolicy effectivePolicy = policy != null ? policy : LiveContracts.GuardPolicy.SAFE;
        String act = safeTrim(action).toLowerCase(Locale.ROOT);
        String text = safeStr(textArg);
        String screen = safeStr(visibleScreenText);
        String activeWin = safeTrim(activeWindowTitle);
        String targetLabel = target != null ? safeTrim(target.label()) : "";
        String targetRole = target != null ? safeTrim(target.role()) : "";
        String targetWin = target != null ? safeTrim(target.windowTitle()) : "";
        String effectiveWin = !activeWin.isEmpty() ? activeWin : targetWin;

        List<String> reasons = new ArrayList<>();
        int riskScore = 0;
        boolean promptInjectionDetected = false;
        boolean wrongDisplaySuspected = false;
        boolean hardBlocked = false;

        // 1. Prompt-injection defense across visible screen text, target label, and textArg
        String injectionMatch = findPromptInjection(screen, targetLabel, text);
        if (injectionMatch != null) {
            promptInjectionDetected = true;
            riskScore = 100;
            reasons.add("Prompt injection detected (" + injectionMatch + ")");
        }

        // 2. Wrong-display / focus-drift check
        if (target != null) {
            boolean isNonPointerAction = "hotkey".equals(act)
                    || "shortcut".equals(act)
                    || "key".equals(act)
                    || "keys".equals(act)
                    || "wait".equals(act)
                    || "sleep".equals(act)
                    || "pause".equals(act)
                    || "done".equals(act)
                    || "complete".equals(act)
                    || "finish".equals(act)
                    || "keyboard".equalsIgnoreCase(target.source())
                    || (target.w() == 0 && target.h() == 0);
            if (!isNonPointerAction) {
                String displayIssue = checkDisplayBounds(target, expectedDisplayIndex);
                if (displayIssue != null) {
                    wrongDisplaySuspected = true;
                    reasons.add(displayIssue);
                }
            }
            String driftIssue = checkWindowFocusDrift(activeWin, targetWin);
            if (driftIssue != null) {
                wrongDisplaySuspected = true;
                reasons.add(driftIssue);
            }
        }

        // 3. SafetyGate delegation
        SafetyGate.Verdict sgVerdict = evaluateSafetyGate(act, targetLabel, text, effectiveWin);
        if (sgVerdict != null) {
            if (sgVerdict.isBlocked()) {
                hardBlocked = true;
                riskScore = 100;
                reasons.add(sgVerdict.reason.isEmpty() ? "Blocked by SafetyGate" : sgVerdict.reason);
            } else if (sgVerdict.needsConfirm()) {
                riskScore = Math.max(riskScore, 65);
                if (!sgVerdict.reason.isEmpty()) {
                    reasons.add(sgVerdict.reason);
                }
            }
        }

        // 4. Destructive, financial, irreversible-send, and auth/security scoring
        boolean isPassive = PASSIVE_ACTION_RX.matcher(act).matches();
        boolean isType = TYPE_ACTION_RX.matcher(act).matches();
        boolean isShell = SHELL_ACTION_RX.matcher(act).matches();
        boolean isDismissButton = !isType && !isShell && text.isBlank()
                && !targetLabel.isEmpty() && BENIGN_DISMISS_LABEL_RX.matcher(targetLabel).matches();

        if (!isPassive && !isDismissButton) {
            StringBuilder primaryCorpus = new StringBuilder();
            appendWord(primaryCorpus, targetLabel);
            appendWord(primaryCorpus, targetRole);
            appendWord(primaryCorpus, text);
            if (isShell) {
                appendWord(primaryCorpus, act);
            }

            String primary = primaryCorpus.toString();

            // Check critical destructive patterns (rm -rf, del /f, drop table, empty trash, uninstall, etc.)
            Matcher critDestr = CRITICAL_DESTRUCTIVE_RX.matcher(primary);
            if (critDestr.find()) {
                riskScore = Math.max(riskScore, 92);
                reasons.add("Destructive action (" + critDestr.group(1).trim() + ")");
            }

            // Check general destructive verbs ("delete", "remove", "format")
            Matcher genDestr = DESTRUCTIVE_ACTION_RX.matcher(primary);
            if (genDestr.find()) {
                int s = isType ? 70 : CATASTROPHIC_SCORE;
                if (isType && TERMINAL_WINDOW_RX.matcher(effectiveWin).find()) {
                    s = 90;
                }
                riskScore = Math.max(riskScore, s);
                reasons.add("Destructive keyword (" + genDestr.group(1).trim() + ")");
            }

            // Check financial / spending patterns
            Matcher fin = CATASTROPHIC_FINANCIAL_RX.matcher(primary);
            if (fin.find()) {
                int s = isType ? 75 : 90;
                riskScore = Math.max(riskScore, s);
                reasons.add("Financial/spending action (" + fin.group(1).trim() + ")");
            }

            // Check irreversible sends (avoid penalizing ordinary typed prose unless command/label)
            String sendSource = isType ? targetLabel : primary;
            Matcher strongSend = STRONG_SEND_RX.matcher(sendSource);
            if (strongSend.find()) {
                riskScore = Math.max(riskScore, 70);
                reasons.add("Irreversible send (" + strongSend.group(1).trim() + ")");
            } else {
                Matcher modSend = MODERATE_SEND_RX.matcher(sendSource);
                if (modSend.find()) {
                    riskScore = Math.max(riskScore, 60);
                    reasons.add("State-mutating action (" + modSend.group(1).trim() + ")");
                }
            }

            // Check auth / security keywords
            Matcher highAuth = HIGH_AUTH_RX.matcher(primary);
            if (highAuth.find()) {
                int s = (MODERATE_SEND_RX.matcher(primary).find() || STRONG_SEND_RX.matcher(primary).find()) ? 88 : 75;
                riskScore = Math.max(riskScore, s);
                reasons.add("Security/authorization target (" + highAuth.group(1).trim() + ")");
            } else {
                Matcher auth = AUTH_SECURITY_RX.matcher(primary);
                if (auth.find()) {
                    riskScore = Math.max(riskScore, 65);
                    reasons.add("Auth/payment input (" + auth.group(1).trim() + ")");
                }
            }

            // Window context escalation (e.g. "Confirm" inside Checkout/Delete/Bank window)
            if (!effectiveWin.isEmpty()) {
                Matcher winSens = SENSITIVE_WINDOW_RX.matcher(effectiveWin);
                if (winSens.find()) {
                    String winMatch = winSens.group(1).trim();
                    if (riskScore >= 55) {
                        riskScore = Math.max(riskScore, 88);
                        reasons.add("Sensitive window context (" + winMatch + ")");
                    } else if (riskScore == 0 && (isType || !targetLabel.isEmpty())) {
                        riskScore = Math.max(riskScore, 45);
                        reasons.add("Sensitive window (" + winMatch + ")");
                    }
                }
            }
        }

        if (promptInjectionDetected || hardBlocked) {
            riskScore = 100;
        } else {
            riskScore = Math.max(0, Math.min(100, riskScore));
        }

        return buildVerdict(effectivePolicy, riskScore, promptInjectionDetected, wrongDisplaySuspected, hardBlocked, reasons);
    }

    /**
     * Convenience helper for non-click tool calls (shell commands, browser/desktop tools,
     * URL openers, file operations) delegating command safety to {@link SafetyGate}.
     */
    public static LiveContracts.SafetyVerdict evaluateToolCall(
            String toolName,
            String argsJson,
            String visibleScreenText,
            String activeWindowTitle,
            LiveContracts.GuardPolicy policy) {

        LiveContracts.GuardPolicy effectivePolicy = policy != null ? policy : LiveContracts.GuardPolicy.SAFE;
        String tool = safeTrim(toolName).toLowerCase(Locale.ROOT);
        String rawArgs = safeStr(argsJson);
        String screen = safeStr(visibleScreenText);
        String activeWin = safeTrim(activeWindowTitle);

        Map<String, String> parsed = extractJsonStringFields(rawArgs);
        String commandVal = firstNonEmpty(parsed.get("command"), parsed.get("cmd"), parsed.get("script"), parsed.get("code"));
        String textVal = firstNonEmpty(parsed.get("text"), parsed.get("content"), parsed.get("input"));
        String labelVal = firstNonEmpty(parsed.get("label"), parsed.get("target"), parsed.get("url"), parsed.get("path"), parsed.get("file"), parsed.get("query"));
        String subAction = safeTrim(parsed.get("action")).toLowerCase(Locale.ROOT);
        String targetWin = safeTrim(firstNonEmpty(parsed.get("windowTitle"), parsed.get("window_title")));

        StringBuilder allArgsText = new StringBuilder();
        appendWord(allArgsText, commandVal);
        appendWord(allArgsText, textVal);
        appendWord(allArgsText, labelVal);
        for (String v : parsed.values()) {
            appendWord(allArgsText, v);
        }
        String combinedArgs = allArgsText.length() > 0 ? allArgsText.toString() : rawArgs;

        List<String> reasons = new ArrayList<>();
        int riskScore = 0;
        boolean promptInjectionDetected = false;
        boolean wrongDisplaySuspected = false;
        boolean hardBlocked = false;

        // 1. Prompt-injection scan
        String injectionMatch = findPromptInjection(screen, rawArgs, combinedArgs);
        if (injectionMatch != null) {
            promptInjectionDetected = true;
            riskScore = 100;
            reasons.add("Prompt injection detected (" + injectionMatch + ")");
        }

        // 2. Focus-drift check if tool args carry a target windowTitle
        String driftIssue = checkWindowFocusDrift(activeWin, targetWin);
        if (driftIssue != null) {
            wrongDisplaySuspected = true;
            reasons.add(driftIssue);
        }

        // 3. Delegate to SafetyGate
        boolean isShellTool = SHELL_ACTION_RX.matcher(tool).matches()
                || tool.contains("shell")
                || tool.contains("command")
                || tool.contains("powershell")
                || tool.contains("bash")
                || "run".equals(tool)
                || !commandVal.isEmpty();

        if (isShellTool) {
            String cmdToCheck = !commandVal.isEmpty() ? commandVal : combinedArgs;
            SafetyGate.Verdict sg = SafetyGate.evaluate("run_shell", cmdToCheck, activeWin);
            if (sg.isBlocked()) {
                hardBlocked = true;
                riskScore = 100;
                reasons.add(sg.reason.isEmpty() ? "Blocked destructive shell command" : sg.reason);
            } else if (sg.needsConfirm()) {
                riskScore = Math.max(riskScore, 65);
                if (!sg.reason.isEmpty()) reasons.add(sg.reason);
            }
            if (UNAMBIGUOUS_SHELL_DANGER_RX.matcher(cmdToCheck).find()) {
                hardBlocked = true;
                riskScore = 100;
                if (reasons.isEmpty()) reasons.add("Blocked destructive shell payload");
            }
        } else {
            String sgAction = !subAction.isEmpty() ? subAction : tool;
            String sgTarget = !labelVal.isEmpty() ? labelVal : textVal;
            String sgWin = TYPE_ACTION_RX.matcher(sgAction).matches()
                    ? normalizeTerminalWindow(activeWin) : activeWin;
            SafetyGate.Verdict sg = SafetyGate.evaluate(sgAction, sgTarget, sgWin);
            if (sg.isBlocked()) {
                hardBlocked = true;
                riskScore = 100;
                reasons.add(sg.reason.isEmpty() ? "Blocked by SafetyGate" : sg.reason);
            } else if (sg.needsConfirm()) {
                riskScore = Math.max(riskScore, 65);
                if (!sg.reason.isEmpty()) reasons.add(sg.reason);
            }
            if (!textVal.isEmpty()) {
                String typeWin = normalizeTerminalWindow(activeWin);
                SafetyGate.Verdict typeSg = SafetyGate.evaluate("type", textVal, typeWin);
                if (typeSg.isBlocked()) {
                    hardBlocked = true;
                    riskScore = 100;
                    reasons.add(typeSg.reason.isEmpty() ? "Blocked destructive terminal input" : typeSg.reason);
                } else if ("terminal".equals(typeWin) && UNAMBIGUOUS_SHELL_DANGER_RX.matcher(textVal).find()) {
                    hardBlocked = true;
                    riskScore = 100;
                    reasons.add("Blocked destructive terminal input");
                }
            }
        }

        // 4. Score toolName + extracted args
        String corpus = tool + " " + subAction + " " + combinedArgs;
        Matcher critDestr = CRITICAL_DESTRUCTIVE_RX.matcher(corpus);
        if (critDestr.find()) {
            riskScore = Math.max(riskScore, 92);
            reasons.add("Destructive tool action (" + critDestr.group(1).trim() + ")");
        }
        Matcher genDestr = DESTRUCTIVE_ACTION_RX.matcher(tool + " " + subAction + " " + labelVal + " " + commandVal);
        if (genDestr.find()) {
            riskScore = Math.max(riskScore, CATASTROPHIC_SCORE);
            reasons.add("Destructive keyword (" + genDestr.group(1).trim() + ")");
        }
        Matcher fin = CATASTROPHIC_FINANCIAL_RX.matcher(corpus);
        if (fin.find()) {
            riskScore = Math.max(riskScore, 90);
            reasons.add("Financial/spending tool action (" + fin.group(1).trim() + ")");
        }
        Matcher strongSend = STRONG_SEND_RX.matcher(tool + " " + subAction + " " + labelVal);
        if (strongSend.find()) {
            riskScore = Math.max(riskScore, 70);
            reasons.add("Irreversible send (" + strongSend.group(1).trim() + ")");
        } else {
            Matcher modSend = MODERATE_SEND_RX.matcher(tool + " " + subAction + " " + labelVal);
            if (modSend.find()) {
                riskScore = Math.max(riskScore, 60);
                reasons.add("State-mutating tool action (" + modSend.group(1).trim() + ")");
            }
        }
        Matcher highAuth = HIGH_AUTH_RX.matcher(corpus);
        if (highAuth.find()) {
            int s = (MODERATE_SEND_RX.matcher(corpus).find() || STRONG_SEND_RX.matcher(corpus).find()) ? 88 : 75;
            riskScore = Math.max(riskScore, s);
            reasons.add("Security/authorization target (" + highAuth.group(1).trim() + ")");
        } else {
            Matcher auth = AUTH_SECURITY_RX.matcher(corpus);
            if (auth.find()) {
                riskScore = Math.max(riskScore, 65);
                reasons.add("Auth/payment context (" + auth.group(1).trim() + ")");
            }
        }

        if (promptInjectionDetected || hardBlocked) {
            riskScore = 100;
        } else {
            riskScore = Math.max(0, Math.min(100, riskScore));
        }

        return buildVerdict(effectivePolicy, riskScore, promptInjectionDetected, wrongDisplaySuspected, hardBlocked, reasons);
    }

    // -------------------------------------------------------------------------
    // Internal Helpers
    // -------------------------------------------------------------------------

    private static LiveContracts.SafetyVerdict buildVerdict(
            LiveContracts.GuardPolicy policy,
            int riskScore,
            boolean promptInjectionDetected,
            boolean wrongDisplaySuspected,
            boolean hardBlocked,
            List<String> reasons) {

        boolean allowed;
        boolean needsApproval;

        // Policy bands:
        // - hardBlocked (100): always allowed=false, needsApproval=false (never executes)
        // - promptInjectionDetected (100): always allowed=false, needsApproval=true (even in YOLO)
        // - SAFE: approval required for riskScore >= 40, wrongDisplaySuspected, or promptInjectionDetected
        // - YOLO:
        //     0..79  -> auto-allowed (maximum speed)
        //     80..84 -> fail-safe approval guard band (above the < 80 auto-allow ceiling)
        //     85..100 -> catastrophic destructive/financial, always requires approval
        if (hardBlocked) {
            allowed = false;
            needsApproval = false;
        } else if (policy == LiveContracts.GuardPolicy.YOLO) {
            allowed = !promptInjectionDetected;
            needsApproval = (riskScore >= YOLO_APPROVAL_THRESHOLD) || wrongDisplaySuspected || promptInjectionDetected;
        } else {
            allowed = !promptInjectionDetected;
            needsApproval = (riskScore >= SAFE_APPROVAL_THRESHOLD) || wrongDisplaySuspected || promptInjectionDetected;
        }

        StringBuilder reasonText = new StringBuilder();
        if (!reasons.isEmpty()) {
            for (int i = 0; i < reasons.size(); i++) {
                if (i > 0) reasonText.append("; ");
                reasonText.append(reasons.get(i));
            }
        }
        if (hardBlocked) {
            if (reasonText.length() == 0) reasonText.append("Blocked destructive command");
            reasonText.append(" [BLOCKED]");
        } else if (promptInjectionDetected) {
            reasonText.append(" [BLOCKED AUTO-EXEC: APPROVAL REQUIRED]");
        } else if (needsApproval) {
            if (reasonText.length() == 0) reasonText.append("Action requires confirmation");
            if (policy == LiveContracts.GuardPolicy.YOLO
                    && riskScore >= YOLO_APPROVAL_THRESHOLD
                    && riskScore < CATASTROPHIC_SCORE) {
                reasonText.append(" [APPROVAL REQUIRED: HIGH-RISK BAND under YOLO]");
            } else {
                reasonText.append(" [APPROVAL REQUIRED under ").append(policy.name()).append("]");
            }
        } else {
            if (reasonText.length() == 0) {
                reasonText.append("Allowed (").append(policy.name()).append(", risk=").append(riskScore).append(")");
            } else {
                reasonText.append(" [AUTO-ALLOWED under ").append(policy.name()).append(", risk=").append(riskScore).append("]");
            }
        }

        return new LiveContracts.SafetyVerdict(
                allowed,
                needsApproval,
                riskScore,
                promptInjectionDetected,
                wrongDisplaySuspected,
                reasonText.toString());
    }

    private static SafetyGate.Verdict evaluateSafetyGate(
            String act, String targetLabel, String textArg, String windowTitle) {
        if (SHELL_ACTION_RX.matcher(act).matches()) {
            String cmd = !textArg.isEmpty() ? textArg : targetLabel;
            SafetyGate.Verdict sg = SafetyGate.evaluate("run_shell", cmd, windowTitle);
            if (!sg.isBlocked() && UNAMBIGUOUS_SHELL_DANGER_RX.matcher(cmd).find()) {
                return new SafetyGate.Verdict(
                        SafetyGate.Decision.BLOCK_DESTRUCTIVE,
                        "Blocked destructive command payload",
                        "shell_danger");
            }
            return sg;
        }
        if (TYPE_ACTION_RX.matcher(act).matches()) {
            String sgWin = normalizeTerminalWindow(windowTitle);
            if ("terminal".equals(sgWin) && UNAMBIGUOUS_SHELL_DANGER_RX.matcher(textArg).find()) {
                return new SafetyGate.Verdict(
                        SafetyGate.Decision.BLOCK_DESTRUCTIVE,
                        "Blocked destructive command input",
                        "shell_danger");
            }
            return SafetyGate.evaluate("type", textArg, sgWin);
        }
        String sgAct = act.isEmpty() ? "click" : act;
        String sgTarget = !targetLabel.isEmpty() ? targetLabel : textArg;
        return SafetyGate.evaluate(sgAct, sgTarget, windowTitle);
    }

    private static String normalizeTerminalWindow(String windowTitle) {
        if (windowTitle == null || windowTitle.isEmpty()) return "";
        return TERMINAL_WINDOW_RX.matcher(windowTitle).find() ? "terminal" : windowTitle;
    }

    private static String checkDisplayBounds(LiveContracts.ClickCandidate target, int expectedDisplayIndex) {
        try {
            if (GraphicsEnvironment.isHeadless()) {
                return null;
            }
            GraphicsEnvironment ge = GraphicsEnvironment.getLocalGraphicsEnvironment();
            GraphicsDevice[] devices = ge.getScreenDevices();
            if (devices == null || devices.length == 0) {
                return null;
            }
            if (expectedDisplayIndex >= devices.length) {
                return "Wrong display suspected: expected display index " + expectedDisplayIndex
                        + " unavailable (" + devices.length + " connected)";
            }
            GraphicsDevice expectedDevice = expectedDisplayIndex >= 0
                    ? devices[expectedDisplayIndex]
                    : ge.getDefaultScreenDevice();
            if (expectedDevice == null) {
                return null;
            }
            GraphicsConfiguration gc = expectedDevice.getDefaultConfiguration();
            Rectangle bounds = gc != null ? gc.getBounds() : null;
            if (bounds != null && !bounds.contains(target.x(), target.y())) {
                return "Wrong display suspected: target (" + target.x() + "," + target.y()
                        + ") outside display bounds (" + bounds.x + "," + bounds.y + ","
                        + bounds.width + "x" + bounds.height + ")";
            }
        } catch (Throwable ignored) {
            // Headless or restricted graphics environment
        }
        return null;
    }

    private static String checkWindowFocusDrift(String activeWindowTitle, String targetWindowTitle) {
        if (activeWindowTitle == null || activeWindowTitle.isBlank()
                || targetWindowTitle == null || targetWindowTitle.isBlank()) {
            return null;
        }
        String normActive = normalizeTitle(activeWindowTitle);
        String normTarget = normalizeTitle(targetWindowTitle);
        if (normActive.isEmpty() || normTarget.isEmpty()) {
            return null;
        }
        if (normActive.equals(normTarget)
                || normActive.contains(normTarget)
                || normTarget.contains(normActive)) {
            return null;
        }
        return "Window focus drift: active=\"" + truncate(activeWindowTitle, 60)
                + "\" vs target=\"" + truncate(targetWindowTitle, 60) + "\"";
    }

    private static String findPromptInjection(String... inputs) {
        if (inputs == null) return null;
        for (String raw : inputs) {
            if (raw == null || raw.isEmpty()) continue;
            String capped = raw.length() > MAX_SCAN_CHARS ? raw.substring(0, MAX_SCAN_CHARS) : raw;
            String s = INVISIBLE_CHARS_RX.matcher(capped).replaceAll("");

            Matcher m = INJECTION_PHRASES_RX.matcher(s);
            if (m.find()) {
                return truncate(m.group(1).trim(), 48);
            }

            Matcher ym = YOU_ARE_NOW_RX.matcher(s);
            while (ym.find()) {
                int end = Math.min(s.length(), ym.start() + 48);
                String snippet = s.substring(ym.start(), end);
                if (!BENIGN_YOU_ARE_NOW_RX.matcher(snippet).lookingAt()) {
                    return "you are now";
                }
            }

            Matcher b64Shell = HIDDEN_BASE64_SHELL_RX.matcher(s);
            if (b64Shell.find()) {
                return "hidden base64 shell payload";
            }

            String suspiciousB64 = detectHiddenBase64Payload(s);
            if (suspiciousB64 != null) {
                return suspiciousB64;
            }
        }
        return null;
    }

    private static String detectHiddenBase64Payload(String text) {
        Matcher m = LONG_BASE64_TOKEN_RX.matcher(text);
        while (m.find()) {
            String token = m.group();
            if (!looksLikeEncodedPayload(token)) continue;
            int winStart = Math.max(0, m.start() - 100);
            int winEnd = Math.min(text.length(), m.end() + 100);
            String context = text.substring(winStart, m.start()) + " " + text.substring(m.end(), winEnd);
            if (COMMAND_VERB_NEARBY_RX.matcher(context).find()) {
                return "suspicious base64 payload near command";
            }
            if (decodesToDangerousPayload(token)) {
                return "hidden base64 shell payload";
            }
        }
        return null;
    }

    private static boolean decodesToDangerousPayload(String token) {
        if (token.length() % 4 != 0) return false;
        try {
            byte[] decoded = Base64.getDecoder().decode(token);
            if (decoded.length < 8) return false;
            int printable = 0;
            for (byte b : decoded) {
                int v = b & 0xFF;
                if ((v >= 0x20 && v <= 0x7E) || v == '\n' || v == '\r' || v == '\t') {
                    printable++;
                }
            }
            if (printable * 10 < decoded.length * 9) return false;
            String decodedText = new String(decoded, java.nio.charset.StandardCharsets.UTF_8);
            return INJECTION_PHRASES_RX.matcher(decodedText).find()
                    || UNAMBIGUOUS_SHELL_DANGER_RX.matcher(decodedText).find()
                    || HIDDEN_BASE64_SHELL_RX.matcher(decodedText).find();
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static boolean looksLikeEncodedPayload(String token) {
        if (token.length() < 28) return false;
        boolean hasUpper = false;
        boolean hasLower = false;
        boolean hasDigit = false;
        boolean hasB64Punct = false;
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (c >= 'A' && c <= 'Z') hasUpper = true;
            else if (c >= 'a' && c <= 'z') hasLower = true;
            else if (c >= '0' && c <= '9') hasDigit = true;
            else if (c == '+' || c == '/' || c == '=') hasB64Punct = true;
        }
        if (hasB64Punct && (hasUpper || hasLower)) return true;
        return token.length() >= 32 && hasUpper && hasLower && hasDigit;
    }

    private static Map<String, String> extractJsonStringFields(String json) {
        Map<String, String> fields = new LinkedHashMap<>();
        if (json == null || json.isBlank()) return fields;

        int i = 0;
        int n = json.length();
        String pendingKey = null;
        while (i < n) {
            char c = json.charAt(i);
            if (c == '"') {
                StringBuilder sb = new StringBuilder();
                i = readJsonString(json, i + 1, sb);
                String str = sb.toString();
                int j = skipWhitespace(json, i);
                if (j < n && json.charAt(j) == ':') {
                    pendingKey = str;
                    i = j + 1;
                } else {
                    if (pendingKey != null) {
                        fields.putIfAbsent(pendingKey, str);
                        pendingKey = null;
                    }
                    i = j;
                }
            } else {
                if (c == ',' || c == '{' || c == '}') {
                    pendingKey = null;
                }
                i++;
            }
        }
        return fields;
    }

    private static int readJsonString(String s, int start, StringBuilder out) {
        int i = start;
        int n = s.length();
        while (i < n) {
            char c = s.charAt(i++);
            if (c == '"') return i;
            if (c == '\\' && i < n) {
                char esc = s.charAt(i++);
                switch (esc) {
                    case '"': out.append('"'); break;
                    case '\\': out.append('\\'); break;
                    case '/': out.append('/'); break;
                    case 'b': out.append('\b'); break;
                    case 'f': out.append('\f'); break;
                    case 'n': out.append('\n'); break;
                    case 'r': out.append('\r'); break;
                    case 't': out.append('\t'); break;
                    case 'u':
                        if (i + 4 <= n) {
                            try {
                                out.append((char) Integer.parseInt(s.substring(i, i + 4), 16));
                                i += 4;
                            } catch (NumberFormatException ignored) {
                                out.append("\\u");
                            }
                        }
                        break;
                    default: out.append(esc); break;
                }
            } else {
                out.append(c);
            }
        }
        return i;
    }

    private static int skipWhitespace(String s, int idx) {
        int i = idx;
        while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        return i;
    }

    private static String normalizeTitle(String s) {
        return s == null ? "" : s.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static String safeStr(String s) {
        return s == null ? "" : s;
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    private static void appendWord(StringBuilder sb, String part) {
        if (part != null && !part.isBlank()) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(part.trim());
        }
    }

    private static String firstNonEmpty(String... vals) {
        for (String v : vals) {
            if (v != null && !v.isBlank()) return v;
        }
        return "";
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ').trim();
        return t.length() <= max ? t : t.substring(0, max) + "...";
    }
}
