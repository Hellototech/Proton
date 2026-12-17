package proton.ai;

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

import javax.swing.*;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageTypeSpecifier;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.metadata.IIOMetadata;
import javax.imageio.metadata.IIOMetadataNode;
import javax.imageio.stream.ImageOutputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import javax.sound.sampled.*;
import java.awt.*;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
public final class MissionRunner {
    public static final int[] STEP_CAP_OPTIONS = {15, 30, 50};
    public static final String[] STEP_CAP_LABELS = {"15 steps", "30 steps", "50 steps"};
    public static volatile int maxSteps = loadMaxSteps();

    public static volatile String ddgHtmlBase = "https://html.duckduckgo.com/html/?q=";

    public static int loadMaxSteps() {
        try {
            int saved = Prefs.getInt("mission.maxSteps", 30);
            for (int v : STEP_CAP_OPTIONS) if (v == saved) return v;
        } catch (Throwable ignored) {}
        return 30;
    }

    public static void setMaxSteps(int val) {
        int chosen = 30;
        for (int v : STEP_CAP_OPTIONS) if (v == val) { chosen = v; break; }
        maxSteps = chosen;
        try { Prefs.setInt("mission.maxSteps", chosen); } catch (Throwable ignored) {}
    }

    public static int stepCapIndex() {
        int cur = maxSteps;
        for (int i = 0; i < STEP_CAP_OPTIONS.length; i++) {
            if (STEP_CAP_OPTIONS[i] == cur) return i;
        }
        return 1;
    }

    public static String backgroundWebLookup(String queryOrUrl) {
        if (queryOrUrl == null || queryOrUrl.trim().isEmpty()) return "";
        String q = queryOrUrl.trim();
        try {
            String targetUrl = (q.startsWith("http://") || q.startsWith("https://"))
                    ? q : (ddgHtmlBase + Brain.enc(q));
            Map<String, String> hdrs = new LinkedHashMap<>();
            hdrs.put("User-Agent", Brain.WEB_UA);
            hdrs.put("Accept-Language", "en-US,en;q=0.9");
            NetKit.HttpRes resp = NetKit.get(targetUrl, hdrs, 4000, 4000, true, false, null);
            if (resp.statusCode < 200 || resp.statusCode >= 400 || resp.body.isEmpty()) return "";
            String clean = Brain.stripHtml(resp.body);
            if (clean.length() > 2500) clean = clean.substring(0, 2500);
            return clean;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static final class TurnTuple {
        public final int[] hash;
        public final String title;
        public final String actionSig;
        public TurnTuple(int[] hash, String title, String actionSig) {
            this.hash = hash;
            this.title = title == null ? "" : title;
            this.actionSig = actionSig == null ? "" : actionSig;
        }
    }

    public static boolean isWebMission(String goal, UiaBridge.UiaSnapshot snap) {
        if (CdpBrowserKit.hasAttachedSession() || CdpBrowserKit.isBrowserActive(snap)) return true;
        if (goal == null) return false;
        String lo = goal.toLowerCase(Locale.ROOT);
        if (lo.matches(".*https?://.*")) return true;
        return lo.matches(".*\\b(amazon|flipkart|ebay|wikipedia|google|github|youtube|reddit|website|webpage|web page|browser|chrome|brave|edge|promo code|coupon|shopping|cart|checkout|price of|compare prices)\\b.*");
    }

    public static String buildCdpExecutorPrompt(MissionState state, CdpBrowserKit.DomSnapshot dom,
                                         String lastExtracted, List<ScreenAgent.TurnSummary> recentHistory,
                                         String recoveryNudge) {
        StringBuilder p = new StringBuilder();
        p.append("You are PROTON MissionRunner (CDP DOM Autopilot). Complete the ACTIVE milestone directly using DOM elements.\n");
        p.append("GOAL: ").append(state.goal).append('\n');
        p.append("MISSION CHECKLIST:\n").append(state.formatChecklistCompact()).append('\n');
        p.append("SCRATCHPAD: ").append(state.formatScratchpadJson()).append('\n');
        p.append("PAGE URL: ").append(dom.url).append(" | TITLE: ").append(dom.title).append('\n');
        p.append("DOM ELEMENTS ([id] tag \"label\"):\n").append(dom.compactMap).append('\n');
        if (lastExtracted != null && !lastExtracted.isEmpty()) {
            String clip = lastExtracted.length() > 1400 ? lastExtracted.substring(0, 1400) + "..." : lastExtracted;
            p.append("EXTRACTED PAGE TEXT:\n").append(clip).append('\n');
        }
        if (recentHistory != null && !recentHistory.isEmpty()) {
            p.append("RECENT TURNS:\n");
            int start = Math.max(0, recentHistory.size() - 3);
            p.append(ScreenAgent.buildHistoryBlock(state.goal, recentHistory.subList(start, recentHistory.size())));
        }
        if (recoveryNudge != null && !recoveryNudge.isEmpty()) {
            p.append("RECOVERY NOTICE: ").append(recoveryNudge).append('\n');
        }
        p.append("SAFETY CHECKPOINTS: If you encounter Login/Sign-in/Password/2FA/OTP, CAPTCHA/'Verify you are human', Payment/Card/UPI/Netbanking, or Checkout/Place Order/Pay Now/Buy Now buttons, IMMEDIATELY emit status=\"PAUSE_FOR_USER\" with pause_reason and actions:[].\n");
        p.append("RULES:\n");
        p.append("1. Output ONLY valid JSON:\n");
        p.append("{\"status\":\"CONTINUE|MILESTONE_DONE|REPLAN|PAUSE_FOR_USER|MISSION_COMPLETE\",\"thought\":\"<1 short sentence>\",\"scratchpad_updates\":{},\"pause_reason\":\"\",\"summary\":\"\",\"fallback_vision\":false,\"actions\":[{\"action\":\"cdp_navigate|cdp_click|cdp_type|cdp_extract|cdp_scroll|wait\",\"id\":0,\"url\":\"\",\"text\":\"\",\"press_enter\":true,\"amount\":500,\"ms\":0,\"key\":\"page_text\"}]}\n");
        p.append("2. Use cdp_extract to read headings/prices/totals into scratchpad before completing research/comparison milestones.\n");
        p.append("3. Set fallback_vision:true ONLY if the target is inside a canvas/cross-origin iframe or outside the browser.\n");
        return p.toString();
    }

    public static String buildExecutorPrompt(MissionState state, UiaBridge.UiaSnapshot snap,
                                      List<ScreenAgent.TurnSummary> recentHistory,
                                      String somLegend, boolean useVision, String recoveryNudge) {
        StringBuilder p = new StringBuilder();
        p.append("You are PROTON MissionRunner Executor. Complete the ACTIVE milestone step-by-step.\n");
        p.append("GOAL: ").append(state.goal).append('\n');
        p.append("MISSION CHECKLIST:\n").append(state.formatChecklistCompact()).append('\n');
        p.append("SCRATCHPAD: ").append(state.formatScratchpadJson()).append('\n');
        if (snap != null) {
            p.append("ACTIVE WINDOW: ").append(snap.proc).append(" \u2014 ").append(snap.title).append('\n');
        }
        if (recentHistory != null && !recentHistory.isEmpty()) {
            p.append("RECENT TURNS:\n");
            int start = Math.max(0, recentHistory.size() - 3);
            p.append(ScreenAgent.buildHistoryBlock(state.goal, recentHistory.subList(start, recentHistory.size())));
        }
        if (recoveryNudge != null && !recoveryNudge.isEmpty()) {
            p.append("RECOVERY NOTICE: ").append(recoveryNudge).append('\n');
        }
        if (!useVision) {
            p.append("UI ELEMENTS ([id] or [T1] Taskbar ControlType \"Name\" (cx,cy)):\n")
             .append(snap != null ? snap.toCompactText(115) : "").append('\n');
        } else if (somLegend != null && !somLegend.isEmpty()) {
            p.append("SET-OF-MARK BADGES ([id] tags drawn on the attached screenshot):\n").append(somLegend).append('\n');
        }
        p.append("SAFETY CHECKPOINTS: If you encounter Login/Sign-in/Password/2FA/OTP, CAPTCHA/'Verify you are human', Payment/Card/UPI/Netbanking, or final Place Order/Pay Now/Buy Now/Confirm Purchase/Delete Account buttons, IMMEDIATELY emit status=\"PAUSE_FOR_USER\" with pause_reason and empty actions [].\n");
        p.append("RULES:\n");
        p.append("1. Output ONLY valid JSON matching:\n");
        p.append("{\"status\":\"CONTINUE|MILESTONE_DONE|REPLAN|PAUSE_FOR_USER|MISSION_COMPLETE\",\"thought\":\"<1 short sentence>\",\"scratchpad_updates\":{},\"pause_reason\":\"\",\"summary\":\"\",\"actions\":[{\"action\":\"click_id|click|double_click|right_click|type|hotkey|press|scroll|wait|openapp|openurl|web_search\",\"id\":\"\",\"target\":\"\",\"box_2d\":[0,0,0,0],\"text\":\"\",\"keys\":\"\",\"amount\":0,\"ms\":0,\"query\":\"\"}]}\n");
        p.append("2. Conservative batching: batch only deterministic same-screen inputs (e.g. click_id + type + hotkey ENTER). Any click that opens a page, dialog, or menu MUST end the turn.\n");
        p.append("3. Emit MILESTONE_DONE as soon as the ACTIVE milestone's doneCondition is satisfied on screen (after executing any final action for it, or with actions:[] if already satisfied). Update scratchpad_updates with extracted facts/prices/codes.\n");
        if (useVision) {
            p.append("4. Use click_id matching a [N]/[TN] badge OR click with normalized 0-1000 \"box_2d\":[ymin,xmin,ymax,xmax] + \"target\".\n");
        } else {
            p.append("4. Use click_id with exact tag (e.g. \"4\" or \"T1\"). Use web_search to look up promo codes/URLs directly instead of slow browsing.\n");
        }
        return p.toString();
    }

    public static String formatMissionTelemetry(int step, int maxStepsVal, MissionState.Milestone m, boolean usedVision,
                                         long scanMs, long capMs, long llmMs, int execCount, long execMs, String status) {
        String mTag = m == null ? "Done" : (m.id + ": " + m.title);
        if (usedVision) {
            return "mission step " + step + "/" + maxStepsVal + " [" + mTag + "] (VISION 1280px): cap=" + capMs
                    + "ms | llm=" + llmMs + "ms | exec(" + execCount + ")=" + execMs + "ms | status=" + status;
        }
        return "mission step " + step + "/" + maxStepsVal + " [" + mTag + "] (UIA): scan=" + scanMs
                + "ms | llm=" + llmMs + "ms | exec(" + execCount + ")=" + execMs + "ms | status=" + status;
    }

    private static void pauseWithPrompt(Brain brain, Brain.CompanionHooks hooks, String reason) throws CompanionAbort {
        String msg = (reason == null || reason.trim().isEmpty()) ? "Paused \u2014 manual confirmation required." : reason.trim();
        if (hooks != null) {
            try { hooks.onConfirmPause(msg); } catch (Throwable ignored) {}
        }
        try {
            new Thread(() -> {
                try { brain.speak(msg); } catch (Throwable ignored) {}
            }, "proton-mission-pause-tts").start();
        } catch (Throwable ignored) {}
        HumanCursor.pauseForUserYield(brain, msg);
    }

    @SuppressWarnings("unchecked")
    public static String run(Brain brain, String goal) {
        if (brain == null || goal == null || goal.trim().isEmpty()) return "failed: no mission goal";
        MissionState state = MissionPlanner.createPlan(brain, goal);
        Brain.CompanionHooks hooks = brain.companion;
        boolean hudEntered = false;
        boolean completed = false;
        Robot robot;
        try { robot = new Robot(); } catch (Exception e) { return "Couldn't initialize screen control: " + e.getMessage(); }

        HumanCursor.lastProtonPos = null;
        long runEpoch = AppState.beginEpoch();
        AppState.driveInputWatchActive = (AppState.executionMode == ExecutionMode.DRIVE);
        List<ScreenAgent.TurnSummary> history = new ArrayList<>();
        ArrayDeque<TurnTuple> recentTuples = new ArrayDeque<>();
        GeminiComputerUseEngine.Session cuaSession = new GeminiComputerUseEngine.Session(
                "You are PROTON MissionRunner Executor operating Windows via computer_use. Focus on the ACTIVE milestone only. "
                + "When the ACTIVE milestone or entire mission is complete (no more actions needed), stop calling tools and reply ONLY JSON: "
                + "{\"status\":\"MILESTONE_DONE|MISSION_COMPLETE|REPLAN|PAUSE_FOR_USER\",\"summary\":\"<1 concise sentence>\",\"scratchpad_updates\":{}}.");
        cuaSession.forceFullScreen = GeminiComputerUseEngine.needsDesktopFullScreen(goal);
        int stuckTurns = 0;
        boolean forceVisionNextTurn = ScreenAgent.isExplicitVisualIntent(goal);
        boolean cdpPreference = CdpBrowserKit.enabled && isWebMission(goal, null);
        String lastCdpExtracted = "";
        String lastScreenPauseSig = "";
        String finalSummary = "";

        try {
            if (hooks != null && hooks.shouldAccompany(state.maxSteps)) {
                hooks.enter(state.maxSteps);
                hudEntered = true;
                brain.sleepAbortable(320);
            }

            if (!state.needsWebLookup.isEmpty()) {
                MissionState.Milestone firstM = state.activeMilestone();
                if (hooks != null && firstM != null) {
                    hooks.onMissionHud("Step 0/" + state.maxSteps + " \u00B7 Milestone 1/" + state.milestones.size() + ": " + firstM.title,
                            "Looking up: " + Brain.shortStr(state.needsWebLookup));
                }
                String lookedUp = backgroundWebLookup(state.needsWebLookup);
                if (!lookedUp.isEmpty()) {
                    state.scratchpad.put("web_lookup", lookedUp);
                    brain.log("mission web lookup -> " + lookedUp.length() + " chars cached in scratchpad");
                }
            }

            for (int step = 1; step <= state.maxSteps; step++) {
                if (!AppState.isEpochCurrent(runEpoch)) throw new CompanionAbort();
                HumanCursor.checkUserYield(brain);
                MissionState.Milestone activeM = state.activeMilestone();
                if (activeM == null) {
                    completed = true;
                    break;
                }
                int mIdx = state.activeMilestoneIndex();
                int mTotal = state.milestones.size();
                String hudHead = "Step " + step + "/" + state.maxSteps + " \u00B7 Milestone " + mIdx + "/" + mTotal + ": " + activeM.title;
                if (hooks != null) hooks.onMissionHud(hudHead, "Observing screen...");

                long tScan0 = System.nanoTime();
                UiaBridge.UiaSnapshot snap = UiaBridge.scanActiveWindow();
                long scanMs = Math.max(1L, (System.nanoTime() - tScan0) / 1_000_000L);

                if (snap != null && snap.title != null && snap.title.toLowerCase(Locale.ROOT).contains("proton ai")) {
                    try {
                        if (brain.sLastApp != null && !brain.sLastApp.isEmpty()) {
                            brain.focusIfOpen(brain.sLastApp);
                            AppWaiter.waitAfterClick(brain, brain.sLastApp, snap.title);
                            snap = UiaBridge.scanActiveWindow();
                        }
                    } catch (Throwable ignored) {}
                }

                String prevWindowTitle = snap != null && snap.title != null ? snap.title : "";
                if (!history.isEmpty() && !prevWindowTitle.isEmpty()) {
                    ScreenAgent.TurnSummary prevT = history.get(history.size() - 1);
                    if (prevT.currWindowTitle.isEmpty() || !prevT.currWindowTitle.equals(prevWindowTitle)) {
                        prevT.currWindowTitle = prevWindowTitle;
                    }
                }

                String pageSensitive = SensitiveGuard.detectSensitiveScreen(prevWindowTitle, snap);
                String screenSig = prevWindowTitle + "|" + (pageSensitive == null ? "" : pageSensitive);
                if (pageSensitive != null && !screenSig.equals(lastScreenPauseSig)) {
                    lastScreenPauseSig = screenSig;
                    pauseWithPrompt(brain, hooks, pageSensitive);
                    snap = UiaBridge.scanActiveWindow();
                    prevWindowTitle = snap != null && snap.title != null ? snap.title : prevWindowTitle;
                } else if (pageSensitive == null) {
                    lastScreenPauseSig = "";
                }

                int uiaCount = snap == null ? 0 : snap.elements.size();
                boolean tryCdpThisTurn = CdpBrowserKit.enabled && !forceVisionNextTurn
                        && (cdpPreference || isWebMission(goal, snap) || CdpBrowserKit.isBrowserActive(snap));
                boolean handledByCdp = false;
                if (tryCdpThisTurn && CdpBrowserKit.ensureConnected(brain)) {
                    try {
                        CdpBrowserKit.DomSnapshot dom = CdpBrowserKit.snapshot();
                        String cdpSens = SensitiveGuard.detectSensitiveScreen(dom.title, null);
                        if (cdpSens == null) cdpSens = SensitiveGuard.detectSensitiveScreen(dom.url, null);
                        String cdpSig = dom.url + "|" + (cdpSens == null ? "" : cdpSens);
                        if (cdpSens != null && !cdpSig.equals(lastScreenPauseSig)) {
                            lastScreenPauseSig = cdpSig;
                            pauseWithPrompt(brain, hooks, cdpSens);
                            dom = CdpBrowserKit.snapshot();
                        }
                        String cdpPrompt = buildCdpExecutorPrompt(state, dom, lastCdpExtracted, history,
                                stuckTurns >= 2 ? "No page change after last action. Try cdp_scroll, cdp_extract, or fallback_vision:true." : "");
                        String msgsJson = "{\"role\":\"user\",\"content\":" + Brain.js(cdpPrompt) + "}";
                        long tLlm0 = System.nanoTime();
                        String cdpRaw = brain.completeTargets(brain.fastTargets(), "mission-exec-cdp", msgsJson, 550, 0.12, true);
                        long cdpLlmMs = Math.max(1L, (System.nanoTime() - tLlm0) / 1_000_000L);
                        String cdpJson = Brain.extractJson(cdpRaw);
                        if (cdpJson != null) {
                            Object parsedCdp = Brain.jparse(cdpJson);
                            if (parsedCdp instanceof Map) {
                                Map<?, ?> cr = (Map<?, ?>) parsedCdp;
                                if (Boolean.TRUE.equals(cr.get("fallback_vision"))) {
                                    forceVisionNextTurn = true;
                                    brain.log("mission CDP requested vision fallback");
                                } else {
                                    handledByCdp = true;
                                    String st = Brain.sv(cr.get("status")).toUpperCase(Locale.ROOT);
                                    if (st.isEmpty()) st = "CONTINUE";
                                    String cThought = Brain.sv(cr.get("thought"));
                                    String cPause = Brain.sv(cr.get("pause_reason"));
                                    String cSum = Brain.sv(cr.get("summary"));
                                    state.mergeScratchpad(cr.get("scratchpad_updates"));
                                    if (hooks != null && !cThought.isEmpty()) hooks.onMissionHud(hudHead, cThought);

                                    List<Map<String, Object>> cActs = new ArrayList<>();
                                    Object ao = cr.get("actions");
                                    if (ao instanceof List) {
                                        for (Object it : (List<?>) ao) if (it instanceof Map) cActs.add((Map<String, Object>) it);
                                    }
                                    int cExec = 0;
                                    boolean cNav = false;
                                    boolean cFailFallback = false;
                                    String beforeCdpUrl = dom.url;
                                    for (Map<String, Object> am : cActs) {
                                        HumanCursor.checkUserYield(brain);
                                        String ca = Brain.sv(am.get("action")).toLowerCase(Locale.ROOT);
                                        int eid = am.get("id") instanceof Number ? ((Number) am.get("id")).intValue() : 0;
                                        String lbl = eid > 0 ? dom.labelsById.getOrDefault(eid, "") : "";
                                        String sensR = SensitiveGuard.detectSensitiveReason(lbl + " " + Brain.sv(am.get("text")) + " " + Brain.sv(am.get("url")));
                                        SafetyGate.Verdict sgv = SafetyGate.evaluate(ca, lbl + " " + Brain.sv(am.get("text")) + " " + Brain.sv(am.get("url")), dom.title);
                                        if (sgv.isBlocked()) {
                                            throw new CompanionAbort();
                                        }
                                        if (sensR != null || sgv.needsConfirm()) {
                                            st = "PAUSE_FOR_USER";
                                            cPause = sensR != null ? sensR : sgv.reason;
                                            break;
                                        }
                                        if ("cdp_navigate".equals(ca) || "navigate".equals(ca)) {
                                            String u = Brain.sv(am.get("url"));
                                            if (u.isEmpty()) u = Brain.sv(am.get("target"));
                                            CdpBrowserKit.navigate(u);
                                            cExec++; cNav = true;
                                            break;
                                        } else if ("cdp_click".equals(ca) || "click".equals(ca) || "click_id".equals(ca)) {
                                            if (eid <= 0 || !CdpBrowserKit.click(eid)) {
                                                cFailFallback = true;
                                                break;
                                            }
                                            cExec++; cNav = true;
                                        } else if ("cdp_type".equals(ca) || "type".equals(ca)) {
                                            String tx = am.get("text") == null ? Brain.sv(am.get("target")) : am.get("text").toString();
                                            boolean ent = !Boolean.FALSE.equals(am.get("press_enter"));
                                            if (eid <= 0 || !CdpBrowserKit.type(eid, tx, ent)) {
                                                cFailFallback = true;
                                                break;
                                            }
                                            cExec++;
                                        } else if ("cdp_extract".equals(ca) || "extract".equals(ca)) {
                                            lastCdpExtracted = CdpBrowserKit.extractText(2200);
                                            String k = Brain.sv(am.get("key"));
                                            if (k.isEmpty()) k = "extracted_text";
                                            if (!lastCdpExtracted.isEmpty()) {
                                                String shortEx = lastCdpExtracted.length() > 800 ? lastCdpExtracted.substring(0, 800) + "..." : lastCdpExtracted;
                                                state.scratchpad.put(k, shortEx);
                                            }
                                            cExec++;
                                        } else if ("cdp_scroll".equals(ca) || "scroll".equals(ca)) {
                                            int amt = am.get("amount") instanceof Number ? ((Number) am.get("amount")).intValue() : 500;
                                            CdpBrowserKit.scroll(amt);
                                            cExec++;
                                        } else if ("wait".equals(ca)) {
                                            long msW = am.get("ms") instanceof Number ? ((Number) am.get("ms")).longValue() : 600L;
                                            brain.sleepAbortable(Math.min(4000L, Math.max(150L, msW)));
                                            cExec++;
                                        } else if ("done".equals(ca)) {
                                            st = "MISSION_COMPLETE";
                                            break;
                                        }
                                    }
                                    brain.log("mission step " + step + "/" + state.maxSteps + " [" + activeM.id + ": " + activeM.title + "] (CDP): dom=" + dom.elapsedMs + "ms | els=" + dom.count + " | llm=" + cdpLlmMs + "ms | exec=" + cExec + " | status=" + st);
                                    if (cFailFallback) {
                                        forceVisionNextTurn = true;
                                        brain.log("mission CDP element miss -> falling back to Gemini CUA / UIA vision next turn");
                                        continue;
                                    }
                                    if ("PAUSE_FOR_USER".equals(st)) {
                                        pauseWithPrompt(brain, hooks, cPause.isEmpty() ? "Paused \u2014 confirm sensitive browser step." : cPause);
                                        continue;
                                    }
                                    if ("MISSION_COMPLETE".equals(st)) {
                                        completed = true;
                                        finalSummary = cSum;
                                        break;
                                    }
                                    if ("MILESTONE_DONE".equals(st)) {
                                        state.advanceMilestone();
                                        stuckTurns = 0;
                                        if (state.activeMilestone() == null) {
                                            completed = true;
                                            finalSummary = cSum;
                                            break;
                                        }
                                        continue;
                                    }
                                    if ("REPLAN".equals(st)) {
                                        MissionPlanner.replan(brain, state, "CDP page: " + dom.title + " (" + dom.url + ")");
                                        continue;
                                    }
                                    String afterUrl = "";
                                    try { afterUrl = String.valueOf(CdpBrowserKit.evalValue("location.href", 900)); } catch (Throwable ignored) {}
                                    if (cNav || !afterUrl.equals(beforeCdpUrl) || cExec > 0) stuckTurns = 0;
                                    else stuckTurns++;
                                    history.add(new ScreenAgent.TurnSummary(step, "cdp (" + cExec + " actions)", "", dom.title, afterUrl, cNav));
                                }
                            }
                        }
                    } catch (CompanionAbort ca) {
                        throw ca;
                    } catch (Throwable cdpEx) {
                        brain.log("mission CDP turn fallback -> vision/UIA: " + Brain.shortStr(String.valueOf(cdpEx.getMessage())));
                        handledByCdp = false;
                        forceVisionNextTurn = true;
                    }
                }
                if (handledByCdp) continue;

                boolean useVision = forceVisionNextTurn || uiaCount < 5 || stuckTurns >= 1;
                String recoveryNudge = stuckTurns >= 2
                        ? "Previous action produced no visible change. Dismiss any popup/banner, scroll, or emit REPLAN if this milestone needs a different approach."
                        : "";

                String rawResp = null;
                long capMs = 0L;
                long llmMs = 0L;
                TurboVision.EncodedFrame vFrame = null;
                Rectangle captureRegion = null;

                if (!useVision) {
                    String uPrompt = buildExecutorPrompt(state, snap, history, "", false, recoveryNudge);
                    String msgsJson = "{\"role\":\"user\",\"content\":" + Brain.js(uPrompt) + "}";
                    long tLlm0 = System.nanoTime();
                    try {
                        rawResp = brain.completeTargets(brain.fastTargets(), "mission-exec-uia", msgsJson, 450, 0.15, true);
                    } catch (CompanionAbort ca) { throw ca; }
                    catch (Throwable t) {
                        brain.log("mission UIA LLM fallback -> vision: " + Brain.shortStr(String.valueOf(t.getMessage())));
                        useVision = true;
                    }
                    llmMs = Math.max(1L, (System.nanoTime() - tLlm0) / 1_000_000L);
                }

                if (useVision) {
                    long tCap0 = System.nanoTime();
                    Rectangle vb = Brain.virtualBounds();
                    Rectangle winRect = snap != null ? snap.winBounds : null;
                    captureRegion = TurboVision.chooseCaptureBounds(winRect, vb, ScreenAgent.needsFullScreen(activeM.title));
                    BufferedImage rawCap = TurboVision.captureScreenRegion(captureRegion);
                    List<UiaBridge.UiaElement> somEls = (snap != null && !snap.elements.isEmpty()) ? snap.elements : null;
                    vFrame = TurboVision.prepareVisionFrame(rawCap, captureRegion, somEls,
                            TurboVision.MAX_VISION_WIDTH, TurboVision.JPEG_QUALITY);
                    capMs = Math.max(1L, (System.nanoTime() - tCap0) / 1_000_000L);

                    boolean handledByCua = false;
                    if (brain.hasGoogle() && !LocalAiKit.isLocalOnly() && !VisionModelRouter.isExternalSelected()) {
                        try {
                            int[] cuaBeforeHash = null;
                            try { cuaBeforeHash = brain.snapThumb(64, 36); } catch (Throwable ignored) {}
                            String cuaPrompt = "GOAL: " + state.goal + "\nACTIVE MILESTONE: " + activeM.id + " - " + activeM.title
                                    + (activeM.doneCondition.isEmpty() ? "" : " (done when: " + activeM.doneCondition + ")")
                                    + "\nSCRATCHPAD: " + state.formatScratchpadJson()
                                    + (recoveryNudge.isEmpty() ? "" : ("\nRECOVERY: " + recoveryNudge));
                            TurboVision.EncodedFrame cleanCuaFrame = TurboVision.prepareVisionFrame(
                                    rawCap, captureRegion, null, TurboVision.MAX_VISION_WIDTH, TurboVision.JPEG_QUALITY);
                            GeminiComputerUseEngine.TurnOutcome cout = GeminiComputerUseEngine.stepOnce(
                                    brain, robot, cuaSession, cuaPrompt, snap, captureRegion, cleanCuaFrame, cuaSession.turns == 0);
                            llmMs = cout.llmMs;
                            if (cout.executedActions) {
                                handledByCua = true;
                                brain.log(formatMissionTelemetry(step, state.maxSteps, activeM, true, scanMs, capMs, llmMs, cout.actionCount, cout.execMs, "CONTINUE"));
                                int[] cuaAfterHash = null;
                                try { cuaAfterHash = brain.snapThumb(64, 36); } catch (Throwable ignored) {}
                                boolean cuaHashChanged = cuaBeforeHash == null || cuaAfterHash == null
                                        || AppWaiter.hashDiffPercent(cuaBeforeHash, cuaAfterHash) >= 1.2;
                                if (cout.navigated || cuaHashChanged) {
                                    history.add(new ScreenAgent.TurnSummary(step, "cua (" + cout.actionCount + " actions)", "", prevWindowTitle, cout.currWindowTitle, true));
                                    stuckTurns = 0;
                                } else {
                                    stuckTurns++;
                                    history.add(new ScreenAgent.TurnSummary(step, "cua (" + cout.actionCount + " actions) (no visible change)"));
                                }
                                continue;
                            } else if (cout.finished && !cout.text.isEmpty()) {
                                if (Brain.extractJson(cout.text) != null) {
                                    rawResp = cout.text;
                                } else {
                                    boolean hasMore = state.milestones.stream().anyMatch(m -> m.status == MissionState.MilestoneStatus.PENDING);
                                    rawResp = "{\"status\":" + Brain.js(hasMore ? "MILESTONE_DONE" : "MISSION_COMPLETE")
                                            + ",\"summary\":" + Brain.js(cout.text) + ",\"actions\":[]}";
                                }
                                handledByCua = false;
                            }
                        } catch (CompanionAbort ab) {
                            throw ab;
                        } catch (Throwable cuaEx) {
                            brain.log("mission Gemini CUA fallback -> SoM/Sniper VLM: " + Brain.shortStr(String.valueOf(cuaEx.getMessage())));
                        }
                    }

                    if (!handledByCua && (rawResp == null || rawResp.trim().isEmpty())) {
                        String somLegend = snap != null ? snap.toCompactText(55) : "";
                        String vPrompt = buildExecutorPrompt(state, snap, history, somLegend, true, recoveryNudge);
                        long tLlm0 = System.nanoTime();
                        rawResp = ScreenAgent.callVisionSlidingWindow(brain, vFrame, vPrompt);
                        llmMs = Math.max(1L, (System.nanoTime() - tLlm0) / 1_000_000L);
                    }
                }

                String status = "CONTINUE";
                String thought = "";
                String pauseReason = "";
                String turnSummaryTxt = "";
                List<Map<String, Object>> actions = new ArrayList<>();

                String j = Brain.extractJson(rawResp);
                if (j != null) {
                    try {
                        Object parsed = Brain.jparse(j);
                        if (parsed instanceof Map) {
                            Map<?, ?> root = (Map<?, ?>) parsed;
                            String stRaw = Brain.sv(root.get("status")).toUpperCase(Locale.ROOT);
                            if (!stRaw.isEmpty()) status = stRaw;
                            else if (Boolean.TRUE.equals(root.get("done"))) status = "MISSION_COMPLETE";
                            thought = Brain.sv(root.get("thought"));
                            pauseReason = Brain.sv(root.get("pause_reason"));
                            turnSummaryTxt = Brain.sv(root.get("summary"));
                            state.mergeScratchpad(root.get("scratchpad_updates"));
                            Object actObj = root.get("actions");
                            if (!(actObj instanceof List)) actObj = root.get("steps");
                            if (actObj instanceof List) {
                                for (Object it : (List<?>) actObj) {
                                    if (it instanceof Map) actions.add((Map<String, Object>) it);
                                }
                            }
                        }
                    } catch (Throwable ignored) {}
                }

                if (hooks != null && !thought.isEmpty()) hooks.onMissionHud(hudHead, thought);

                int[] beforeHash = null;
                try { beforeHash = brain.snapThumb(64, 36); } catch (Throwable ignored) {}

                long tExec0 = System.nanoTime();
                int execCount = 0;
                boolean clickedOrNav = false;
                boolean ranWebSearch = false;
                List<String> stepNotes = new ArrayList<>();
                ScreenAgent.ExecTrack track = new ScreenAgent.ExecTrack();

                if (!"PAUSE_FOR_USER".equals(status)) {
                    for (int ai = 0; ai < actions.size(); ai++) {
                        Map<String, Object> actMap = actions.get(ai);
                        HumanCursor.checkUserYield(brain);
                        String act = ScreenAgent.normalizeActionName(Brain.sv(actMap.get("action")));
                        String tgtDesc = Brain.sv(actMap.get("target"));
                        String txtDesc = actMap.get("text") == null ? "" : actMap.get("text").toString();

                        String resolvedLabel = tgtDesc + " " + txtDesc;
                        String idTag = Brain.sv(actMap.get("id"));
                        if (!idTag.isEmpty() && snap != null) {
                            UiaBridge.UiaElement matched = snap.byTag.get(idTag.replace("[", "").replace("]", "").trim().toUpperCase(Locale.ROOT));
                            if (matched != null && matched.name != null) resolvedLabel += " " + matched.name;
                        }
                        String sensReason = SensitiveGuard.detectSensitiveReason(resolvedLabel);
                        SafetyGate.Verdict sgv = SafetyGate.evaluate(act, resolvedLabel, prevWindowTitle);
                        if (sgv.isBlocked()) {
                            throw new CompanionAbort();
                        }
                        if (sensReason != null || sgv.needsConfirm()) {
                            status = "PAUSE_FOR_USER";
                            pauseReason = sensReason != null ? sensReason : sgv.reason;
                            break;
                        }

                        if ("done".equals(act)) {
                            status = "MISSION_COMPLETE";
                            String say = Brain.sv(actMap.get("say"));
                            if (!say.isEmpty()) turnSummaryTxt = say;
                            break;
                        }
                        if ("openapp".equals(act)) {
                            execCount++;
                            clickedOrNav = true;
                            String r = brain.actOpenApp(tgtDesc, goal);
                            stepNotes.add("openapp " + tgtDesc);
                            brain.log("mission action: openapp " + tgtDesc + " -> " + r);
                            AppWaiter.waitForAppLaunch(brain, tgtDesc);
                            break;
                        } else if ("openurl".equals(act)) {
                            execCount++;
                            clickedOrNav = true;
                            String u = tgtDesc.isEmpty() ? Brain.sv(actMap.get("url")) : tgtDesc;
                            String r = brain.actOpenUrl(u);
                            stepNotes.add("openurl " + u);
                            brain.log("mission action: openurl " + u + " -> " + r);
                            break;
                        } else if ("websearch".equals(act)) {
                            execCount++;
                            ranWebSearch = true;
                            String q = Brain.sv(actMap.get("query"));
                            if (q.isEmpty()) q = tgtDesc;
                            String resText = backgroundWebLookup(q);
                            if (!resText.isEmpty()) state.scratchpad.put("web_lookup", resText);
                            stepNotes.add("web_search \"" + Brain.shortStr(q) + "\"");
                            brain.log("mission action: web_search \"" + q + "\" (" + resText.length() + " chars)");
                        } else {
                            execCount++;
                            String note = ScreenAgent.executeSingleStep(brain, robot, actMap, act, snap, vFrame, captureRegion, step, track);
                            stepNotes.add(note);
                            if ("click_id".equals(act) || "click".equals(act) || "double_click".equals(act)) {
                                clickedOrNav = true;
                                if (ai + 1 < actions.size()) {
                                    String nextAct = ScreenAgent.normalizeActionName(Brain.sv(actions.get(ai + 1).get("action")));
                                    if (!"type".equals(nextAct) && !"hotkey".equals(nextAct) && !"press".equals(nextAct) && !"wait".equals(nextAct)) {
                                        break;
                                    }
                                } else {
                                    break;
                                }
                            }
                        }
                    }
                }
                long execMs = Math.max(1L, (System.nanoTime() - tExec0) / 1_000_000L);
                brain.log(formatMissionTelemetry(step, state.maxSteps, activeM, useVision, scanMs, capMs, llmMs, execCount, execMs, status));

                if ("PAUSE_FOR_USER".equals(status)) {
                    pauseWithPrompt(brain, hooks, pauseReason.isEmpty() ? "Paused \u2014 confirm next step." : pauseReason);
                    continue;
                }
                if ("MISSION_COMPLETE".equals(status)) {
                    completed = true;
                    finalSummary = turnSummaryTxt;
                    break;
                }
                if ("MILESTONE_DONE".equals(status)) {
                    state.advanceMilestone();
                    stuckTurns = 0;
                    forceVisionNextTurn = false;
                    if (state.activeMilestone() == null) {
                        completed = true;
                        finalSummary = turnSummaryTxt;
                        break;
                    }
                    brain.sleepAbortable(300);
                    continue;
                }

                String currWindowTitle = prevWindowTitle;
                if (clickedOrNav) {
                    AppWaiter.WaitResult wr = AppWaiter.waitAfterClick(brain, snap != null && !snap.proc.isEmpty() ? snap.proc : "app", prevWindowTitle);
                    if (wr != null && wr.finalTitle != null && !wr.finalTitle.isEmpty()) currWindowTitle = wr.finalTitle;
                } else {
                    brain.sleepAbortable(300);
                }

                int[] afterHash = null;
                try { afterHash = brain.snapThumb(64, 36); } catch (Throwable ignored) {}
                boolean navChanged = !currWindowTitle.isEmpty() && !currWindowTitle.equals(prevWindowTitle);
                boolean hashChanged = beforeHash == null || afterHash == null || AppWaiter.hashDiffPercent(beforeHash, afterHash) >= 1.2;
                boolean progressed = navChanged || hashChanged || ranWebSearch;

                String batchSig = ScreenAgent.summarizeBatch(stepNotes);
                recentTuples.addLast(new TurnTuple(afterHash, currWindowTitle, batchSig));
                while (recentTuples.size() > 3) recentTuples.removeFirst();

                history.add(new ScreenAgent.TurnSummary(
                        step,
                        batchSig + (progressed ? "" : " (no visible change)"),
                        track.formatClickDesc(),
                        prevWindowTitle,
                        currWindowTitle,
                        track.hadClick
                ));

                if ("REPLAN".equals(status)) {
                    MissionPlanner.replan(brain, state, prevWindowTitle + " | " + (snap != null ? snap.toCompactText(20) : ""));
                    stuckTurns = 0;
                    forceVisionNextTurn = false;
                    continue;
                }

                if (!progressed) {
                    stuckTurns++;
                    if (stuckTurns == 2) {
                        forceVisionNextTurn = true;
                        brain.log("mission stuck-loop recovery: forcing 1280px SoM vision + recovery nudge");
                    } else if (stuckTurns >= 3) {
                        if (state.replanCount < 2) {
                            MissionPlanner.replan(brain, state, currWindowTitle + " | stuck on: " + activeM.title);
                            stuckTurns = 0;
                            forceVisionNextTurn = true;
                        } else {
                            return "I got stuck trying to finish \"" + activeM.title + "\" after multiple recovery attempts.";
                        }
                    }
                } else {
                    stuckTurns = 0;
                    forceVisionNextTurn = false;
                }
            }

            if (completed) {
                String report = state.formatCompletionReport(finalSummary);
                brain.lastReplyWasActionOrLocal = !state.hasStructuredResults();
                return report;
            }
            String partial = state.hasStructuredResults()
                    ? state.formatCompletionReport("Reached the " + state.maxSteps + "-step limit before every milestone finished.")
                    : ("Stopped after reaching the " + state.maxSteps + "-step mission limit.");
            brain.lastReplyWasActionOrLocal = !state.hasStructuredResults();
            return partial;
        } catch (CompanionAbort ab) {
            return "Stopped.";
        } catch (Throwable t) {
            brain.log("mission runner error: " + Brain.shortStr(String.valueOf(t.getMessage())));
            return "Couldn't complete the mission: " + Brain.shortStr(String.valueOf(t.getMessage()));
        } finally {
            AppState.driveInputWatchActive = false;
            GeminiComputerUseEngine.releaseAllHeldKeys(robot, cuaSession.heldKeyCodes);
            HumanCursor.lastProtonPos = null;
            if (hudEntered && hooks != null) {
                try { hooks.exit(completed); } catch (Throwable ignored) {}
            }
        }
    }
}
