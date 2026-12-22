package proton.live;

import java.awt.Desktop;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.datatransfer.StringSelection;
import java.awt.event.KeyEvent;
import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import proton.ai.Brain;
import proton.ai.LineCommandParser;
import proton.ai.MissionRunner;
import proton.ai.PrecisionGrounder;
import proton.ai.ScreenAgent;
import proton.automation.CdpBrowserKit;
import proton.automation.GeminiComputerUseEngine;
import proton.automation.GlobalHotkeyHook;
import proton.automation.HumanCursor;
import proton.automation.HumanCursor.ClickType;
import proton.automation.HumanCursor.ScreenCoords;
import proton.automation.UiaOcrBridge.ScreenMap;
import proton.automation.UiaOcrBridge.UiaBridge;
import proton.core.AppState;
import proton.core.AppState.CompanionAbort;
import proton.core.AppState.LockSource;
import proton.core.PrivacyShield;
import proton.core.SafetyGate;

/**
 * Minimal Live tool bridge with invisible auto-routing across CDP browser DOM,
 * native Windows UIA INVOKE/SETVALUE, and HumanCursor / Gemini Computer Use fallback.
 * Enforces SafetyGate and AppState.activeRunEpoch on every action.
 */
public final class LiveToolBridge {
    private static volatile Object defaultBrain;

    private volatile Object brainRef;
    private volatile Thread activeMissionThread;
    private volatile String activeMissionGoal = "";

    private final ExecutorService actionExecutor = Executors.newSingleThreadExecutor(daemonFactory("proton-live-tool"));
    private final ExecutorService stopExecutor = Executors.newCachedThreadPool(daemonFactory("proton-live-stop"));

    public LiveToolBridge() {}

    public LiveToolBridge(Object brain) {
        this.brainRef = brain;
    }

    public static void setDefaultBrain(Object brain) {
        defaultBrain = brain;
    }

    public static Object getDefaultBrain() {
        return defaultBrain;
    }

    public void setBrain(Object brain) {
        this.brainRef = brain;
    }

    public Object getBrain() {
        return brainRef != null ? brainRef : defaultBrain;
    }

    public void shutdown() {
        actionExecutor.shutdownNow();
        stopExecutor.shutdownNow();
    }

    public List<Map<String, Object>> getToolDeclarations() {
        List<Map<String, Object>> decls = new ArrayList<>(5);

        decls.add(buildDecl(
                "browser_action",
                "Control the active web browser (navigate, click, type, scroll, extract page text, or snapshot interactive DOM elements).",
                props(
                        "action", prop("STRING", "Action to perform: navigate, click, type, scroll, extract, or snapshot.",
                                Arrays.asList("navigate", "click", "type", "scroll", "extract", "snapshot")),
                        "target", prop("STRING", "URL for navigate, element label/text for click/type, or 'up'/'down' for scroll.", null),
                        "id", prop("INTEGER", "Optional numeric DOM element id from a previous browser snapshot.", null),
                        "text", prop("STRING", "Text to type when action is 'type'.", null),
                        "press_enter", prop("BOOLEAN", "Whether to press Enter after typing (default false).", null),
                        "amount", prop("INTEGER", "Scroll delta in pixels (positive down, negative up; default 500).", null)
                ),
                Collections.singletonList("action")
        ));

        decls.add(buildDecl(
                "desktop_action",
                "Interact with active Windows apps and controls (click, double_click, right_click, type, hotkey, press, scroll, snapshot, or act).",
                props(
                        "action", prop("STRING", "Action to perform: click, double_click, right_click, type, hotkey, press, scroll, snapshot, or act.",
                                Arrays.asList("click", "double_click", "right_click", "type", "hotkey", "press", "scroll", "snapshot", "act")),
                        "target", prop("STRING", "Control label, UIA tag/id, key combo, or concise action description.", null),
                        "text", prop("STRING", "Text to type when action is 'type'.", null),
                        "keys", prop("STRING", "Key or hotkey combination (e.g. 'enter', 'ctrl+s') for press/hotkey.", null),
                        "x", prop("NUMBER", "Optional normalized 0-1000 X coordinate fallback.", null),
                        "y", prop("NUMBER", "Optional normalized 0-1000 Y coordinate fallback.", null),
                        "amount", prop("INTEGER", "Scroll notches (positive down, negative up; default 5).", null)
                ),
                Collections.singletonList("action")
        ));

        decls.add(buildDecl(
                "open_app_or_url",
                "Open or focus a desktop application by name (e.g. 'Notepad', 'Chrome', 'VS Code') or open a web URL.",
                props(
                        "target", prop("STRING", "Application name or URL to open or focus.", null)
                ),
                Collections.singletonList("target")
        ));

        decls.add(buildDecl(
                "start_mission",
                "Start an autonomous multi-step mission in the background for complex tasks spanning multiple steps or apps.",
                props(
                        "goal", prop("STRING", "Clear multi-step goal for PROTON to execute autonomously.", null)
                ),
                Collections.singletonList("goal")
        ));

        decls.add(buildDecl(
                "stop_mission",
                "Immediately stop any active mission, automation, or pending tool action.",
                props(
                        "reason", prop("STRING", "Optional short reason for stopping.", null)
                ),
                Collections.emptyList()
        ));

        return decls;
    }

    public String getToolDeclarationsJson() {
        return AppState.toJson(getToolDeclarations());
    }

    public List<Map<String, Object>> getGeminiToolsList() {
        Map<String, Object> wrapper = new LinkedHashMap<>();
        wrapper.put("functionDeclarations", getToolDeclarations());
        return Collections.singletonList(wrapper);
    }

    public String getGeminiToolsJson() {
        return AppState.toJson(getGeminiToolsList());
    }

    public void executeToolAsync(String callId, String name, String argsJson, long runEpoch,
                                 BiConsumer<String, String> onResult) {
        final String safeCallId = callId == null ? "" : callId;
        final String toolName = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);

        if (!isEpochExact(runEpoch)) {
            deliverResult(onResult, safeCallId, errJson("Action purged (stale run epoch)", true));
            return;
        }

        Runnable task = () -> {
            String resultJson;
            try {
                if (!isEpochExact(runEpoch)) {
                    resultJson = errJson("Action purged (stale run epoch)", true);
                } else {
                    Map<String, Object> args = parseArgsMap(argsJson);
                    resultJson = executeSync(toolName, args, runEpoch);
                }
            } catch (CompanionAbort ab) {
                resultJson = errJson("Action aborted", true);
            } catch (Throwable t) {
                String msg = t.getMessage();
                resultJson = errJson(msg == null || msg.trim().isEmpty() ? t.getClass().getSimpleName() : msg.trim(), false);
            }
            deliverResult(onResult, safeCallId, resultJson);
        };

        ExecutorService exec = "stop_mission".equals(toolName) ? stopExecutor : actionExecutor;
        try {
            exec.execute(task);
        } catch (Throwable rejected) {
            deliverResult(onResult, safeCallId, errJson("Tool executor unavailable", false));
        }
    }

    private String executeSync(String toolName, Map<String, Object> args, long runEpoch) throws Exception {
        switch (toolName) {
            case "browser_action":
                return handleBrowserAction(args, runEpoch);
            case "desktop_action":
                return handleDesktopAction(args, runEpoch);
            case "open_app_or_url":
                return handleOpenAppOrUrl(args, runEpoch);
            case "start_mission":
                return handleStartMission(args, runEpoch);
            case "stop_mission":
                return handleStopMission(args, runEpoch);
            default:
                return errJson("Unknown tool: " + toolName, false);
        }
    }

    private String handleBrowserAction(Map<String, Object> args, long runEpoch) throws Exception {
        String action = AppState.sv(args.get("action")).toLowerCase(Locale.ROOT);
        if (action.isEmpty()) return errJson("Missing required parameter: action", false);
        String target = AppState.sv(args.get("target"));
        int domId = AppState.iv(args.get("id"), 0);
        String text = args.get("text") == null ? "" : args.get("text").toString();
        boolean pressEnter = Boolean.TRUE.equals(args.get("press_enter"));
        int amount = AppState.iv(args.get("amount"), 500);

        Brain brain = resolveBrain();
        String[] fg = activeProcAndTitle();

        String safetyAction = mapBrowserSafetyAction(action);
        String safetyTarget = buildSafetyTarget(target, text, domId);
        String gateErr = enforceSafetyGate(brain, safetyAction, safetyTarget, fg[1], runEpoch);
        if (gateErr != null) return gateErr;

        String shieldErr = checkPrivacyShield(fg[0], fg[1], null);
        if (shieldErr != null) return errJson(shieldErr, false);

        boolean cdpReady = CdpBrowserKit.enabled && CdpBrowserKit.ensureConnected(brain);
        if ("snapshot".equals(action)) {
            if (cdpReady) {
                CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                String shieldDomErr = checkPrivacyShield(fg[0], dom.title, null);
                if (shieldDomErr != null) return errJson(shieldDomErr, false);
                Map<String, Object> res = okMap("cdp", "Browser DOM snapshot captured");
                res.put("url", dom.url);
                res.put("title", dom.title);
                res.put("count", dom.count);
                res.put("elements", truncate(dom.compactMap, 2500));
                return AppState.toJson(res);
            }
            return desktopSnapshotFallback();
        }

        if ("extract".equals(action)) {
            if (!cdpReady) return errJson("Browser CDP session unavailable for text extraction", false);
            CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
            String shieldDomErr = checkPrivacyShield(fg[0], dom.title, null);
            if (shieldDomErr != null) return errJson(shieldDomErr, false);
            String extracted = CdpBrowserKit.extractText(2500);
            Map<String, Object> res = okMap("cdp", "Extracted page text");
            res.put("url", dom.url);
            res.put("title", dom.title);
            res.put("text", extracted);
            return AppState.toJson(res);
        }

        if ("navigate".equals(action)) {
            if (target.isEmpty()) return errJson("Missing target URL for navigate", false);
            if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
            if (cdpReady) {
                String title = CdpBrowserKit.navigate(target);
                Map<String, Object> res = okMap("cdp", "Navigated to " + target);
                res.put("title", title == null ? "" : title);
                return AppState.toJson(res);
            }
            return openUrlFallback(brain, target, runEpoch);
        }

        if ("scroll".equals(action)) {
            int deltaY = args.containsKey("amount")
                    ? amount
                    : (target.toLowerCase(Locale.ROOT).contains("up") ? -500 : 500);
            if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
            if (cdpReady) {
                CdpBrowserKit.scroll(deltaY);
                return okJson("cdp", "Scrolled browser by " + deltaY + "px");
            }
            int notches = Math.max(-18, Math.min(18, (int) Math.round(deltaY / 90.0)));
            if (notches == 0) notches = deltaY < 0 ? -3 : 3;
            performScroll(brain, newRobotOrNull(), notches, runEpoch);
            return okJson("robot", "Scrolled " + notches + " notches");
        }

        if ("click".equals(action)) {
            if (cdpReady) {
                CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                String shieldDomErr = checkPrivacyShield(fg[0], dom.title, null);
                if (shieldDomErr != null) return errJson(shieldDomErr, false);
                int chosenId = domId > 0 ? domId : findBestCdpElementId(dom, target);
                if (chosenId > 0) {
                    String resolvedLbl = dom.labelsById.getOrDefault(chosenId, target);
                    String domGateErr = enforceSafetyGate(brain, "cdp_click", resolvedLbl, dom.title, runEpoch);
                    if (domGateErr != null) return domGateErr;
                    if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
                    if (CdpBrowserKit.click(chosenId)) {
                        Map<String, Object> res = okMap("cdp", "Clicked \"" + AppState.shortStr(resolvedLbl) + "\"");
                        res.put("id", chosenId);
                        return AppState.toJson(res);
                    }
                }
            }
            if (target.isEmpty()) return errJson("Browser element not found", false);
            return desktopClickInternal(brain, ClickType.LEFT, target, null, null, runEpoch);
        }

        if ("type".equals(action)) {
            if (text.isEmpty()) return errJson("Missing text for browser type action", false);
            if (cdpReady) {
                CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                String shieldDomErr = checkPrivacyShield(fg[0], dom.title, null);
                if (shieldDomErr != null) return errJson(shieldDomErr, false);
                int chosenId = domId > 0 ? domId : findBestCdpElementId(dom, target);
                if (chosenId > 0) {
                    String resolvedLbl = dom.labelsById.getOrDefault(chosenId, target);
                    String domGateErr = enforceSafetyGate(brain, "cdp_type", text + " " + resolvedLbl, dom.title, runEpoch);
                    if (domGateErr != null) return domGateErr;
                    if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
                    if (CdpBrowserKit.type(chosenId, text, pressEnter)) {
                        return okJson("cdp", "Typed into \"" + AppState.shortStr(resolvedLbl) + "\"");
                    }
                }
            }
            return desktopTypeInternal(brain, target, text, pressEnter, runEpoch);
        }

        return errJson("Unsupported browser_action: " + action, false);
    }

    private String handleDesktopAction(Map<String, Object> args, long runEpoch) throws Exception {
        String action = AppState.sv(args.get("action")).toLowerCase(Locale.ROOT);
        if (action.isEmpty()) return errJson("Missing required parameter: action", false);
        String target = AppState.sv(args.get("target"));
        String text = args.get("text") == null ? "" : args.get("text").toString();
        String keys = AppState.sv(args.get("keys"));
        Double nx = toDoubleOrNull(args.get("x"));
        Double ny = toDoubleOrNull(args.get("y"));
        int amount = AppState.iv(args.get("amount"), 5);

        Brain brain = resolveBrain();
        String[] fgPre = activeProcAndTitle();
        String safetyTarget = buildSafetyTarget(
                !target.isEmpty() ? target : keys,
                text,
                0);
        String gateErr = enforceSafetyGate(brain, action, safetyTarget, fgPre[1], runEpoch);
        if (gateErr != null) return gateErr;

        UiaBridge.UiaSnapshot snap = safeScanActiveWindow();
        String[] fg = activeProcAndTitle(snap);
        String shieldErr = checkPrivacyShield(fg[0], fg[1], snap);
        if (shieldErr != null) return errJson(shieldErr, false);

        // Invisible browser auto-routing when a browser is active and coordinates/taskbar aren't targeted
        boolean browserActive = CdpBrowserKit.enabled
                && (CdpBrowserKit.isBrowserActive(snap) || CdpBrowserKit.hasAttachedSession())
                && nx == null && ny == null
                && !isTaskbarHint(target);

        if ("snapshot".equals(action)) {
            if (browserActive && CdpBrowserKit.ensureConnected(brain)) {
                CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                Map<String, Object> res = okMap("cdp", "Active browser snapshot captured");
                res.put("window", fg[1]);
                res.put("url", dom.url);
                res.put("elements", truncate(dom.compactMap, 2500));
                return AppState.toJson(res);
            }
            return desktopSnapshotFallback(snap);
        }

        if ("click".equals(action) || "double_click".equals(action) || "right_click".equals(action)) {
            ClickType ctype = "double_click".equals(action) ? ClickType.DOUBLE
                    : ("right_click".equals(action) ? ClickType.RIGHT : ClickType.LEFT);
            if (ctype == ClickType.LEFT && browserActive && !target.isEmpty() && CdpBrowserKit.ensureConnected(brain)) {
                CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                int cid = findBestCdpElementId(dom, target);
                if (cid > 0) {
                    String lbl = dom.labelsById.getOrDefault(cid, target);
                    String domGateErr = enforceSafetyGate(brain, "cdp_click", lbl, dom.title, runEpoch);
                    if (domGateErr != null) return domGateErr;
                    if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
                    if (CdpBrowserKit.click(cid)) {
                        return okJson("cdp", "Clicked \"" + AppState.shortStr(lbl) + "\"");
                    }
                }
            }
            return desktopClickInternal(brain, ctype, target, nx, ny, runEpoch);
        }

        if ("type".equals(action)) {
            if (text.isEmpty()) return errJson("Missing text for type action", false);
            if (browserActive && !target.isEmpty() && CdpBrowserKit.ensureConnected(brain)) {
                CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                int cid = findBestCdpElementId(dom, target);
                if (cid > 0) {
                    String lbl = dom.labelsById.getOrDefault(cid, target);
                    String domGateErr = enforceSafetyGate(brain, "cdp_type", text + " " + lbl, dom.title, runEpoch);
                    if (domGateErr != null) return domGateErr;
                    if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
                    if (CdpBrowserKit.type(cid, text, false)) {
                        return okJson("cdp", "Typed into \"" + AppState.shortStr(lbl) + "\"");
                    }
                }
            }
            return desktopTypeInternal(brain, target, text, false, runEpoch);
        }

        if ("hotkey".equals(action) || "press".equals(action)) {
            String combo = !keys.isEmpty() ? keys : target;
            if (combo.isEmpty()) return errJson("Missing key or hotkey combination", false);
            if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
            Robot robot = newRobotOrNull();
            if (robot == null) return errJson("Input control unavailable in headless mode", false);
            if (brain != null) {
                if (combo.contains("+")) brain.actHotkey(robot, combo);
                else brain.actPress(robot, combo);
            } else {
                sendKeysFallback(robot, combo);
            }
            return okJson("robot", "Pressed " + combo);
        }

        if ("scroll".equals(action)) {
            int dirSign = target.toLowerCase(Locale.ROOT).contains("up") ? -1 : 1;
            int notches = args.containsKey("amount") ? Math.max(-25, Math.min(25, amount)) : (dirSign * 5);
            if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
            if (browserActive && CdpBrowserKit.ensureConnected(brain)) {
                CdpBrowserKit.scroll(notches * 90);
                return okJson("cdp", "Scrolled browser");
            }
            performScroll(brain, newRobotOrNull(), notches, runEpoch);
            return okJson("robot", "Scrolled " + notches + " notches");
        }

        if ("act".equals(action)) {
            if (target.isEmpty()) return errJson("Missing target goal for desktop_action act", false);
            if (brain == null) return errJson("Desktop agent requires an active Brain runtime", false);
            if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
            String cuaRes = null;
            if (brain.hasGoogle()) {
                cuaRes = GeminiComputerUseEngine.runGoal(brain, target);
            }
            if (cuaRes == null) {
                if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
                cuaRes = ScreenAgent.run(brain, target);
            }
            return okJson("agent", cuaRes == null ? "Completed." : cuaRes);
        }

        return errJson("Unsupported desktop_action: " + action, false);
    }

    private String handleOpenAppOrUrl(Map<String, Object> args, long runEpoch) throws Exception {
        String target = AppState.sv(args.get("target"));
        if (target.isEmpty()) return errJson("Missing required parameter: target", false);

        Brain brain = resolveBrain();
        String[] fg = activeProcAndTitle();
        boolean isUrl = looksLikeUrl(target);
        String safetyAct = isUrl ? "cdp_nav" : "openapp";
        String gateErr = enforceSafetyGate(brain, safetyAct, target, fg[1], runEpoch);
        if (gateErr != null) return gateErr;

        if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);

        if (isUrl) {
            if (CdpBrowserKit.enabled && CdpBrowserKit.hasAttachedSession()) {
                String title = CdpBrowserKit.navigate(target);
                Map<String, Object> res = okMap("cdp", "Opened URL " + target);
                res.put("title", title == null ? "" : title);
                return AppState.toJson(res);
            }
            return openUrlFallback(brain, target, runEpoch);
        }

        if (brain != null) {
            String msg = brain.actOpenApp(target, target);
            return okJson("brain", msg == null ? ("Opened " + target) : msg);
        }
        if (AppState.isWin()) {
            new ProcessBuilder("cmd", "/c", "start", "", target).start();
            return okJson("os", "Launched " + target);
        }
        return errJson("Application launch unavailable without Brain runtime on this OS", false);
    }

    private String handleStartMission(Map<String, Object> args, long runEpoch) {
        String goal = AppState.sv(args.get("goal"));
        if (goal.isEmpty()) goal = AppState.sv(args.get("target"));
        if (goal.isEmpty()) return errJson("Missing required parameter: goal", false);

        Brain brain = resolveBrain();
        if (brain == null) return errJson("Mission runner requires an active Brain runtime", false);

        String[] fg = activeProcAndTitle();
        String gateErr = enforceSafetyGate(brain, "start_mission", goal, fg[1], runEpoch);
        if (gateErr != null) return gateErr;

        if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);

        Thread cur = activeMissionThread;
        if (cur != null && cur.isAlive()) {
            return errJson("A mission is already running (" + activeMissionGoal + "). Call stop_mission first.", false);
        }

        final String missionGoal = goal;
        activeMissionGoal = missionGoal;
        Thread missionThread = new Thread(() -> {
            try {
                String out = MissionRunner.run(brain, missionGoal);
                brain.log("live mission finished: " + AppState.shortStr(out));
            } catch (Throwable t) {
                brain.log("live mission error: " + AppState.shortStr(String.valueOf(t.getMessage())));
            } finally {
                if (activeMissionThread == Thread.currentThread()) {
                    activeMissionThread = null;
                    activeMissionGoal = "";
                }
            }
        }, "proton-live-mission");
        missionThread.setDaemon(true);
        activeMissionThread = missionThread;
        missionThread.start();

        Map<String, Object> res = okMap("mission", "Mission started: " + missionGoal);
        res.put("goal", missionGoal);
        return AppState.toJson(res);
    }

    private String handleStopMission(Map<String, Object> args, long runEpoch) {
        String reason = AppState.sv(args.get("reason"));
        if (reason.isEmpty()) reason = "Stopped by user";

        Brain brain = resolveBrain();
        String[] fg = activeProcAndTitle();
        String gateErr = enforceSafetyGate(brain, "stop_mission", reason, fg[1], runEpoch);
        if (gateErr != null) return gateErr;

        if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);

        try { SafetyGate.cancelPendingApproval(); } catch (Throwable ignored) {}
        try { LineCommandParser.clearAllPending(); } catch (Throwable ignored) {}
        AppState.abortAndPurge(reason);

        Thread mt = activeMissionThread;
        activeMissionThread = null;
        activeMissionGoal = "";
        if (mt != null && mt.isAlive()) {
            try { mt.interrupt(); } catch (Throwable ignored) {}
        }

        return okJson("runtime", "Stopped active mission and purged pending actions (" + reason + ")");
    }

    private String desktopClickInternal(Brain brain, ClickType ctype, String target,
                                        Double nx, Double ny, long runEpoch) throws Exception {
        UiaBridge.UiaSnapshot snap = safeScanActiveWindow();
        String[] fg = activeProcAndTitle(snap);
        String shieldErr = checkPrivacyShield(fg[0], fg[1], snap);
        if (shieldErr != null) return errJson(shieldErr, false);

        UiaBridge.UiaElement el = resolveUiaTarget(snap, target);
        if (el != null) {
            String lbl = !el.name.isEmpty() ? el.name : (!target.isEmpty() ? target : el.tag);
            String gateErr = enforceSafetyGate(brain, ctype == ClickType.DOUBLE ? "double_click"
                    : (ctype == ClickType.RIGHT ? "right_click" : "click_id"), lbl, fg[1], runEpoch);
            if (gateErr != null) return gateErr;
            if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);

            if (ctype == ClickType.LEFT && UiaBridge.invokeElement(el.tag)) {
                return okJson("uia", "Invoked [" + el.tag + "] \"" + AppState.shortStr(lbl) + "\"");
            }
            Robot robot = newRobotOrNull();
            if (robot == null) return errJson("Input control unavailable in headless mode", false);
            HumanCursor.MoveResult mv = HumanCursor.moveAndClick(
                    robot, el.cx, el.cy, ctype, () -> !isEpochExact(runEpoch),
                    LockSource.UIA_OCR, "Click \"" + AppState.shortLabel(lbl) + "\"");
            return okJson("uia+cursor", "Clicked \"" + AppState.shortStr(lbl) + "\" at (" + mv.actualX + "," + mv.actualY + ")");
        }

        if (nx != null && ny != null) {
            Robot robot = newRobotOrNull();
            if (robot == null) return errJson("Input control unavailable in headless mode", false);
            Rectangle bounds = (snap != null && snap.winBounds != null && snap.winBounds.width > 0)
                    ? snap.winBounds : ScreenCoords.primaryLogicalBounds();
            int[] pt = ScreenCoords.normalizedPointToLogical(nx, ny, bounds);
            ScreenMap smap = ScreenMap.from(snap, null);
            GeminiComputerUseEngine.MagneticSnapper.SnapResult sr =
                    GeminiComputerUseEngine.MagneticSnapper.snap(smap, pt[0], pt[1]);
            int tx = sr.snapped ? sr.x : pt[0];
            int ty = sr.snapped ? sr.y : pt[1];
            LockSource src = sr.snapped ? LockSource.MAGNETIC_SNAP : LockSource.NATIVE_VISION;
            String lbl = sr.snapped && !sr.label.isEmpty() ? sr.label : target;
            String gateErr = enforceSafetyGate(brain, "click", lbl, fg[1], runEpoch);
            if (gateErr != null) return gateErr;
            if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);

            HumanCursor.MoveResult mv = HumanCursor.moveAndClick(
                    robot, tx, ty, ctype, () -> !isEpochExact(runEpoch), src, lbl);
            return okJson(sr.snapped ? "magnetic_snap" : "cursor",
                    "Clicked at (" + mv.actualX + "," + mv.actualY + ")");
        }

        if (!target.isEmpty() && brain != null) {
            if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
            Robot robot = newRobotOrNull();
            if (robot != null) {
                try {
                    PrecisionGrounder.ClickOutcome co = PrecisionGrounder.executeFindClick(brain, robot, target, ctype, false);
                    return okJson(co.source == null || co.source.isEmpty() ? "grounder" : co.source,
                            "Clicked \"" + AppState.shortStr(target) + "\" at (" + co.x + "," + co.y + ")");
                } catch (CompanionAbort ab) {
                    throw ab;
                } catch (Throwable ignored) {}
            }
            if (brain.hasGoogle()) {
                if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
                String goalPrefix = ctype == ClickType.DOUBLE ? "double click " : (ctype == ClickType.RIGHT ? "right click " : "click ");
                String cuaRes = GeminiComputerUseEngine.runGoal(brain, goalPrefix + target);
                if (cuaRes != null) return okJson("computer_use", cuaRes);
            }
        }

        return errJson("Target control not found: " + target, false);
    }

    private String desktopTypeInternal(Brain brain, String target, String text, boolean pressEnter, long runEpoch) throws Exception {
        UiaBridge.UiaSnapshot snap = safeScanActiveWindow();
        String[] fg = activeProcAndTitle(snap);
        String shieldErr = checkPrivacyShield(fg[0], fg[1], snap);
        if (shieldErr != null) return errJson(shieldErr, false);

        UiaBridge.UiaElement el = resolveUiaTarget(snap, target);
        String gateErr = enforceSafetyGate(brain, "type", text + (el != null ? (" " + el.name) : ""), fg[1], runEpoch);
        if (gateErr != null) return gateErr;
        if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);

        if (el != null && UiaBridge.setValueElement(el.tag, text)) {
            if (pressEnter) {
                Robot rb = newRobotOrNull();
                if (rb != null) {
                    if (brain != null) brain.actPress(rb, "enter");
                    else sendKeysFallback(rb, "enter");
                }
            }
            return okJson("uia", "Set value on [" + el.tag + "] \"" + AppState.shortStr(el.name) + "\"");
        }

        Robot robot = newRobotOrNull();
        if (robot == null) return errJson("Input control unavailable in headless mode", false);

        if (el != null) {
            HumanCursor.moveAndClick(robot, el.cx, el.cy, ClickType.LEFT,
                    () -> !isEpochExact(runEpoch), LockSource.UIA_OCR, "Focus \"" + AppState.shortLabel(el.name) + "\"");
            Thread.sleep(60);
            if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
        }

        if (brain != null) {
            brain.actTypeFast(robot, text);
            if (pressEnter) brain.actPress(robot, "enter");
        } else {
            typeTextFallback(robot, text);
            if (pressEnter) sendKeysFallback(robot, "enter");
        }
        return okJson("robot", "Typed " + text.length() + " chars");
    }

    private String desktopSnapshotFallback() {
        UiaBridge.UiaSnapshot snap = safeScanActiveWindow();
        return desktopSnapshotFallback(snap);
    }

    private String desktopSnapshotFallback(UiaBridge.UiaSnapshot snap) {
        String[] fg = activeProcAndTitle(snap);
        String shieldErr = checkPrivacyShield(fg[0], fg[1], snap);
        if (shieldErr != null) return errJson(shieldErr, false);
        Map<String, Object> res = okMap("uia", "Desktop window snapshot captured");
        res.put("proc", fg[0]);
        res.put("title", fg[1]);
        res.put("elements", snap != null ? truncate(snap.toCompactText(60), 2500) : "");
        return AppState.toJson(res);
    }

    private String openUrlFallback(Brain brain, String url, long runEpoch) throws Exception {
        if (!isEpochExact(runEpoch)) return errJson("Action purged (stale run epoch)", true);
        if (brain != null) {
            String msg = brain.actOpenUrl(url);
            return okJson("brain", msg == null ? ("Opened " + url) : msg);
        }
        String u = url.trim();
        if (!u.startsWith("http://") && !u.startsWith("https://") && !u.startsWith("file:")) {
            u = "https://" + u;
        }
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.BROWSE)) {
            Desktop.getDesktop().browse(new URI(u));
            return okJson("desktop", "Opened " + u);
        }
        if (AppState.isWin()) {
            new ProcessBuilder("cmd", "/c", "start", "", u).start();
            return okJson("os", "Opened " + u);
        }
        return errJson("Cannot open URL on this platform without Brain", false);
    }

    private String enforceSafetyGate(Brain brain, String action, String targetLabel, String windowTitle, long runEpoch) {
        SafetyGate.Verdict v = SafetyGate.evaluateWithDecider(brain, action, targetLabel, windowTitle);
        if (v.isBlocked()) {
            return errJson("Blocked by SafetyGate: " + v.reason, false);
        }
        if (v.needsConfirm()) {
            if (!isEpochExact(runEpoch)) {
                return errJson("Action purged (stale run epoch)", true);
            }
            boolean approved = SafetyGate.requestApproval(brain, v.reason, runEpoch);
            if (!approved) {
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("ok", Boolean.FALSE);
                res.put("requires_confirmation", Boolean.TRUE);
                res.put("approved", Boolean.FALSE);
                res.put("error", v.reason);
                return AppState.toJson(res);
            }
            if (!isEpochExact(runEpoch)) {
                return errJson("Action purged (stale run epoch)", true);
            }
        }
        return null;
    }

    private static String checkPrivacyShield(String proc, String title, UiaBridge.UiaSnapshot snap) {
        if (snap != null && snap.shieldBlocked) {
            return snap.shieldReason == null || snap.shieldReason.isEmpty()
                    ? "Blocked by Privacy Shield" : snap.shieldReason;
        }
        if (PrivacyShield.isExcludedWindow(proc, title)) {
            return "Blocked by Privacy Shield: protected window";
        }
        if (PrivacyShield.appScopedMode
                && !PrivacyShield.isProtonOwnWindow(proc, title)
                && !PrivacyShield.isShellOrSystemWindow(proc, title)
                && !PrivacyShield.isScopedAppMatch(proc, title)) {
            return "Blocked by App-Scoped Privacy Mode: active window is outside allowed scope";
        }
        return null;
    }

    private static UiaBridge.UiaSnapshot safeScanActiveWindow() {
        try {
            return UiaBridge.scanActiveWindow();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static UiaBridge.UiaElement resolveUiaTarget(UiaBridge.UiaSnapshot snap, String target) {
        if (target == null || target.trim().isEmpty()) return null;
        String clean = target.trim();
        UiaBridge.UiaElement byTag = UiaBridge.resolveByTagOrId(clean);
        if (byTag != null) return byTag;
        if (snap == null || snap.elements == null || snap.elements.isEmpty()) return null;
        PrecisionGrounder.UiaMatch match = PrecisionGrounder.matchUia(snap, clean);
        if (match.el != null) return match.el;
        if (!match.topCandidates.isEmpty()) {
            UiaBridge.UiaElement top = match.topCandidates.get(0);
            if (PrecisionGrounder.scoreElement(top, clean) >= 0.65) {
                return top;
            }
        }
        return null;
    }

    private static int findBestCdpElementId(CdpBrowserKit.DomSnapshot dom, String target) {
        if (dom == null || dom.labelsById == null || dom.labelsById.isEmpty() || target == null) return 0;
        String q = target.trim().toLowerCase(Locale.ROOT);
        if (q.isEmpty()) return 0;
        String stripped = q.replace("[", "").replace("]", "");
        try {
            int numeric = Integer.parseInt(stripped);
            if (dom.labelsById.containsKey(numeric)) return numeric;
        } catch (NumberFormatException ignored) {}

        int containsId = 0;
        int bestLen = Integer.MAX_VALUE;
        for (Map.Entry<Integer, String> e : dom.labelsById.entrySet()) {
            String lbl = e.getValue() == null ? "" : e.getValue().trim().toLowerCase(Locale.ROOT);
            if (lbl.isEmpty()) continue;
            if (lbl.equals(q)) return e.getKey();
            if (lbl.contains(q) && lbl.length() < bestLen) {
                containsId = e.getKey();
                bestLen = lbl.length();
            } else if (containsId == 0 && q.contains(lbl) && lbl.length() >= 3) {
                containsId = e.getKey();
            }
        }
        return containsId;
    }

    private static String[] activeProcAndTitle() {
        return activeProcAndTitle(null);
    }

    private static String[] activeProcAndTitle(UiaBridge.UiaSnapshot snap) {
        if (snap != null && ((snap.proc != null && !snap.proc.isEmpty()) || (snap.title != null && !snap.title.isEmpty()))) {
            return new String[]{snap.proc == null ? "" : snap.proc, snap.title == null ? "" : snap.title};
        }
        PrivacyShield.HostBridge hb = PrivacyShield.hostBridge;
        if (hb != null) {
            try {
                String[] info = hb.getActiveWindowProcAndTitle();
                if (info != null && info.length >= 2) {
                    return new String[]{info[0] == null ? "" : info[0], info[1] == null ? "" : info[1]};
                }
            } catch (Throwable ignored) {}
        }
        try {
            GlobalHotkeyHook.WindowContext wc = GlobalHotkeyHook.getActiveWindowContext();
            if (wc != null) return new String[]{wc.processName, wc.windowTitle};
        } catch (Throwable ignored) {}
        return new String[]{"", ""};
    }

    private static void performScroll(Brain brain, Robot robot, int notches, long runEpoch) throws Exception {
        if (robot == null) return;
        if (brain != null) {
            brain.smoothScroll(robot, notches);
            return;
        }
        int dir = notches < 0 ? -1 : 1;
        int steps = Math.abs(notches);
        for (int i = 0; i < steps; i++) {
            if (!isEpochExact(runEpoch)) throw new CompanionAbort();
            robot.mouseWheel(dir);
            Thread.sleep(50);
        }
    }

    private static void typeTextFallback(Robot robot, String text) throws Exception {
        if (robot == null || text == null || text.isEmpty()) return;
        Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
        Thread.sleep(60);
        AppState.isInjectingKeys = true;
        try {
            robot.keyPress(KeyEvent.VK_CONTROL);
            Thread.sleep(25);
            robot.keyPress(KeyEvent.VK_V);
            robot.keyRelease(KeyEvent.VK_V);
            Thread.sleep(25);
            robot.keyRelease(KeyEvent.VK_CONTROL);
        } finally {
            AppState.isInjectingKeys = false;
        }
    }

    private static void sendKeysFallback(Robot robot, String combo) throws Exception {
        if (robot == null || combo == null || combo.trim().isEmpty()) return;
        String[] parts = combo.trim().toLowerCase(Locale.ROOT).split("\\+");
        int[] codes = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            codes[i] = resolveVk(parts[i].trim());
            if (codes[i] == 0) return;
        }
        AppState.isInjectingKeys = true;
        try {
            for (int c : codes) robot.keyPress(c);
            Thread.sleep(40);
            for (int i = codes.length - 1; i >= 0; i--) robot.keyRelease(codes[i]);
        } finally {
            AppState.isInjectingKeys = false;
        }
    }

    private static int resolveVk(String k) {
        switch (k) {
            case "ctrl": case "control": return KeyEvent.VK_CONTROL;
            case "alt": return KeyEvent.VK_ALT;
            case "shift": return KeyEvent.VK_SHIFT;
            case "win": case "windows": return KeyEvent.VK_WINDOWS;
            case "enter": case "return": return KeyEvent.VK_ENTER;
            case "tab": return KeyEvent.VK_TAB;
            case "esc": case "escape": return KeyEvent.VK_ESCAPE;
            case "space": return KeyEvent.VK_SPACE;
            case "backspace": return KeyEvent.VK_BACK_SPACE;
            case "delete": case "del": return KeyEvent.VK_DELETE;
            case "up": return KeyEvent.VK_UP;
            case "down": return KeyEvent.VK_DOWN;
            case "left": return KeyEvent.VK_LEFT;
            case "right": return KeyEvent.VK_RIGHT;
            case "home": return KeyEvent.VK_HOME;
            case "end": return KeyEvent.VK_END;
            case "pageup": return KeyEvent.VK_PAGE_UP;
            case "pagedown": return KeyEvent.VK_PAGE_DOWN;
            default:
                if (k.length() == 1) return KeyEvent.getExtendedKeyCodeForChar(k.charAt(0));
                if (k.startsWith("f") && k.length() <= 3) {
                    try {
                        int fn = Integer.parseInt(k.substring(1));
                        if (fn >= 1 && fn <= 12) return KeyEvent.VK_F1 + fn - 1;
                    } catch (NumberFormatException ignored) {}
                }
                return 0;
        }
    }

    private static Robot newRobotOrNull() {
        if (GraphicsEnvironment.isHeadless()) return null;
        try {
            return new Robot();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Brain resolveBrain() {
        Object b = getBrain();
        return b instanceof Brain ? (Brain) b : null;
    }

    private static boolean isEpochExact(long runEpoch) {
        return runEpoch == AppState.activeRunEpoch.get();
    }

    private static boolean looksLikeUrl(String target) {
        String lo = target.toLowerCase(Locale.ROOT).trim();
        if (lo.startsWith("http://") || lo.startsWith("https://") || lo.startsWith("file://")) return true;
        return !lo.contains(" ") && lo.matches("^[a-z0-9.-]+\\.[a-z]{2,}(/.*)?$");
    }

    private static boolean isTaskbarHint(String target) {
        if (target == null || target.isEmpty()) return false;
        String lo = target.toLowerCase(Locale.ROOT);
        return lo.startsWith("t") && lo.length() <= 4 && lo.substring(1).matches("\\d+")
                || lo.contains("taskbar") || lo.contains("start menu") || lo.contains("system tray");
    }

    private static String mapBrowserSafetyAction(String action) {
        switch (action) {
            case "navigate": return "cdp_nav";
            case "click": return "cdp_click";
            case "type": return "cdp_type";
            case "scroll": return "cdp_scroll";
            default: return action;
        }
    }

    private static String buildSafetyTarget(String target, String text, int id) {
        StringBuilder sb = new StringBuilder();
        if (target != null && !target.isEmpty()) sb.append(target);
        if (text != null && !text.isEmpty()) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(text);
        }
        if (id > 0) {
            if (sb.length() > 0) sb.append(' ');
            sb.append('#').append(id);
        }
        return sb.toString();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseArgsMap(String argsJson) {
        if (argsJson == null || argsJson.trim().isEmpty()) return Collections.emptyMap();
        try {
            AppState.JsonBridge jb = AppState.jsonBridge;
            Object parsed = jb != null ? jb.parse(argsJson) : Brain.jparse(argsJson);
            if (parsed instanceof Map) return (Map<String, Object>) parsed;
        } catch (Throwable ignored) {}
        return Collections.emptyMap();
    }

    private static Double toDoubleOrNull(Object o) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        if (o == null) return null;
        try {
            return Double.valueOf(o.toString().trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() > maxLen ? s.substring(0, maxLen) + "..." : s;
    }

    private static Map<String, Object> okMap(String route, String message) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", Boolean.TRUE);
        res.put("route", route);
        res.put("message", message == null ? "OK" : message);
        return res;
    }

    private static String okJson(String route, String message) {
        return AppState.toJson(okMap(route, message));
    }

    private static String errJson(String error, boolean aborted) {
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("ok", Boolean.FALSE);
        if (aborted) res.put("aborted", Boolean.TRUE);
        res.put("error", error == null ? "Unknown error" : error);
        return AppState.toJson(res);
    }

    private static void deliverResult(BiConsumer<String, String> onResult, String callId, String resultJson) {
        if (onResult == null) return;
        try {
            onResult.accept(callId, resultJson);
        } catch (Throwable ignored) {}
    }

    private static Map<String, Object> buildDecl(String name, String description,
                                                 Map<String, Object> properties, List<String> required) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", "OBJECT");
        params.put("properties", properties);
        if (required != null && !required.isEmpty()) {
            params.put("required", required);
        }
        Map<String, Object> decl = new LinkedHashMap<>();
        decl.put("name", name);
        decl.put("description", description);
        decl.put("parameters", params);
        return decl;
    }

    private static Map<String, Object> props(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    private static Map<String, Object> prop(String type, String description, List<String> enumVals) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("type", type);
        p.put("description", description);
        if (enumVals != null && !enumVals.isEmpty()) {
            p.put("enum", enumVals);
        }
        return p;
    }

    private static ThreadFactory daemonFactory(String prefix) {
        AtomicInteger seq = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, prefix + "-" + seq.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
    }
}
