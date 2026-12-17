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
public final class ScreenAgent {
    public static final int MAX_TURNS = 8;

    private static final java.util.regex.Pattern VISUAL_INTENT_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(what color|colour|describe this image|read this screenshot|look at this picture|look at the screen|what('?s| is) on (my |the )?screen|(red|blue|green|yellow|purple|orange) icon|which icon|show me screenshot)\\b");
    private static final java.util.regex.Pattern FULLSCREEN_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(taskbar|start button|windows start|start menu|system tray|notification|desktop|wallpaper|switch window|another window|alt\\+tab|second monitor|widgets|task view)\\b|^start$");

    private static final java.util.regex.Pattern SIMPLE_NAV_GOAL_RX = java.util.regex.Pattern.compile(
        "(?i)^\\s*(?:click|open|select|tap|press|follow|watch|play|go to)\\b.*");

    public static final class TurnSummary {
        public final int turn;
        public final String summary;
        public final String lastClickDesc;
        public final String prevWindowTitle;
        public String currWindowTitle;
        public final boolean clickTurn;
        public TurnSummary(int turn, String summary) {
            this(turn, summary, "", "", "", false);
        }
        public TurnSummary(int turn, String summary, String lastClickDesc,
                    String prevWindowTitle, String currWindowTitle, boolean clickTurn) {
            this.turn = turn;
            this.summary = summary == null ? "" : summary;
            this.lastClickDesc = lastClickDesc == null ? "" : lastClickDesc;
            this.prevWindowTitle = prevWindowTitle == null ? "" : prevWindowTitle;
            this.currWindowTitle = currWindowTitle == null ? "" : currWindowTitle;
            this.clickTurn = clickTurn;
        }
        public boolean navDetected() {
            return !currWindowTitle.isEmpty() && !currWindowTitle.equals(prevWindowTitle);
        }
    }

    public static final class ExecTrack {
        public String lastClickLabel = "";
        public int lastClickX = Integer.MIN_VALUE;
        public int lastClickY = Integer.MIN_VALUE;
        public boolean hadClick = false;
        public boolean hadNonClickStep = false;
        public String formatClickDesc() {
            if (!hadClick) return "";
            String lbl = lastClickLabel == null || lastClickLabel.isEmpty() ? "target" : lastClickLabel;
            if (lastClickX != Integer.MIN_VALUE && lastClickY != Integer.MIN_VALUE) {
                return "clicked \"" + lbl + "\" at (" + lastClickX + ", " + lastClickY + ")";
            }
            return "clicked \"" + lbl + "\"";
        }
    }

    public static boolean isExplicitVisualIntent(String goal) {
        return goal != null && VISUAL_INTENT_RX.matcher(goal).find();
    }

    public static boolean needsFullScreen(String goal) {
        return goal != null && FULLSCREEN_RX.matcher(goal).find();
    }

    public static String normalizeActionName(String raw) {
        if (raw == null) return "";
        String a = raw.toLowerCase(Locale.ROOT).trim().replace("-", "").replace("_", "");
        switch (a) {
            case "clickid": return "click_id";
            case "doubleclick": return "double_click";
            case "rightclick": return "right_click";
            default: return a;
        }
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> parseBatchSteps(String rawResponse) {
        List<Map<String, Object>> out = new ArrayList<>();
        if (rawResponse == null || rawResponse.trim().isEmpty()) return out;
        String j = Brain.extractJson(rawResponse);
        if (j == null) return out;
        Object parsed;
        try { parsed = Brain.jparse(j); } catch (Exception e) { return out; }
        if (!(parsed instanceof Map)) return out;
        Map<?, ?> root = (Map<?, ?>) parsed;
        Object listObj = root.get("steps");
        if (!(listObj instanceof List)) listObj = root.get("actions");
        if (listObj instanceof List) {
            for (Object item : (List<?>) listObj) {
                if (item instanceof Map) out.add((Map<String, Object>) item);
            }
        }
        if (out.isEmpty() && root.get("action") != null) {
            out.add((Map<String, Object>) root);
        }
        Object doneObj = root.get("done");
        boolean topDone = Boolean.TRUE.equals(doneObj)
                || (doneObj != null && "true".equalsIgnoreCase(doneObj.toString().trim()));
        if (topDone) {
            boolean alreadyDone = !out.isEmpty() && "done".equals(normalizeActionName(Brain.sv(out.get(out.size() - 1).get("action"))));
            if (!alreadyDone) {
                Map<String, Object> doneStep = new LinkedHashMap<>();
                doneStep.put("action", "done");
                String summary = Brain.sv(root.get("summary"));
                if (summary.isEmpty()) summary = Brain.sv(root.get("say"));
                doneStep.put("say", summary.isEmpty() ? "Goal completed." : summary);
                out.add(doneStep);
            }
        }
        return out;
    }

    public static String summarizeBatch(List<String> stepNotes) {
        if (stepNotes == null || stepNotes.isEmpty()) return "no actions";
        String joined = String.join(", ", stepNotes);
        return joined.length() > 180 ? joined.substring(0, 177) + "..." : joined;
    }

    public static boolean isSimpleNavigationGoal(String goal) {
        if (goal == null || goal.trim().isEmpty()) return false;
        String low = goal.toLowerCase(Locale.ROOT);
        if (low.contains(" and then ") || low.contains(" and type ") || low.contains(" and search ")) return false;
        return SIMPLE_NAV_GOAL_RX.matcher(goal).matches();
    }

    public static String buildHistoryBlock(List<TurnSummary> history) {
        return buildHistoryBlock("", history);
    }

    public static String buildHistoryBlock(String goal, List<TurnSummary> history) {
        if (history == null || history.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int lastIdx = history.size() - 1;
        for (int i = 0; i < lastIdx; i++) {
            TurnSummary h = history.get(i);
            sb.append("[Step ").append(h.turn).append(" done: ").append(h.summary).append("]\n");
        }
        TurnSummary last = history.get(lastIdx);
        boolean hasLastTurnMeta = !last.lastClickDesc.isEmpty() || !last.prevWindowTitle.isEmpty() || !last.currWindowTitle.isEmpty();
        if (hasLastTurnMeta) {
            sb.append("LAST TURN SUMMARY (Turn ").append(last.turn).append("):\n");
            sb.append("- Last turn: ").append(!last.lastClickDesc.isEmpty() ? last.lastClickDesc : last.summary).append('\n');
            sb.append("- Window title BEFORE: \"").append(last.prevWindowTitle).append("\"\n");
            sb.append("- Window title AFTER:  \"").append(last.currWindowTitle).append("\"");
            if (last.navDetected()) sb.append(" [NAVIGATION DETECTED]");
            sb.append('\n');
            if (last.turn == 1 && last.clickTurn && last.navDetected() && isSimpleNavigationGoal(goal)) {
                sb.append("FAST EXIT CHECK: Turn 1's click changed the window title. Verify if the goal is now complete; return done=true unless the wrong page opened.\n");
            }
        } else {
            sb.append("[Step ").append(last.turn).append(" done: ").append(last.summary).append("]\n");
        }
        return sb.toString();
    }

    public static String buildUiaPrompt(String goal, UiaBridge.UiaSnapshot snap, List<TurnSummary> history) {
        StringBuilder p = new StringBuilder();
        p.append("You operate a Windows PC accurately and FAST using UI element IDs and keyboard hotkeys.\n");
        p.append("GOAL: ").append(goal).append('\n');
        if (snap != null) {
            p.append("ACTIVE WINDOW: ").append(snap.proc).append(" — ").append(snap.title).append('\n');
        }
        String hist = buildHistoryBlock(goal, history);
        if (!hist.isEmpty()) p.append("PRIOR TURNS:\n").append(hist);
        String elText = snap != null ? snap.toCompactText(115) : "";
        p.append("UI ELEMENTS ([id] or [T1] Taskbar ControlType \"Name\" (cx,cy)):\n").append(elText).append('\n');
        p.append(batchSchemaInstructions(true));
        return p.toString();
    }

    public static String buildVisionUserPrompt(String goal, String procTitle, List<TurnSummary> history, String somLegend) {
        StringBuilder p = new StringBuilder();
        p.append("You operate a Windows PC accurately and FAST using the attached latest screenshot.\n");
        p.append("GOAL: ").append(goal).append('\n');
        if (procTitle != null && !procTitle.isEmpty()) p.append("ACTIVE WINDOW: ").append(procTitle).append('\n');
        String hist = buildHistoryBlock(goal, history);
        if (!hist.isEmpty()) p.append("PRIOR TURNS (older screenshots omitted):\n").append(hist);
        if (somLegend != null && !somLegend.isEmpty()) {
            p.append("SET-OF-MARK BADGES ([id] tags drawn on the image):\n").append(somLegend).append('\n');
        }
        p.append(batchSchemaInstructions(false));
        return p.toString();
    }

    private static String batchSchemaInstructions(boolean uiaOnly) {
        return "RULES (Cowork Deliberate Mode):\n"
            + "0. COMPLETION CHECK FIRST: Before choosing any action, check \"Window title AFTER\" and the current UIA elements. If your previous click already achieved the goal (for example: the window title changed from search results to the target video/article/page, a media player is now open, or the requested menu/dialog is visible), IMMEDIATELY return {\"done\": true, \"actions\": [], \"summary\": \"...\"}. NEVER click sidebar recommendations, \"Up Next\" links, or secondary links that merely share keywords with the goal.\n"
            + "1. TOOL-FIRST & HOTKEYS: Prefer direct keyboard shortcuts (CTRL+L, CTRL+T, CTRL+F, CTRL+S, TAB, ENTER, ESC) over hunting tiny UI buttons when reliable.\n"
            + "2. CONSERVATIVE BATCHING ONLY: Only batch deterministic SAME-SCREEN micro-sequences like [click_id(searchBox), type(\"query\"), hotkey(\"ENTER\")]. ANY click that opens a menu, dialog, tab, dropdown, or new app MUST end the turn so PROTON observes the new screen before acting again.\n"
            + "3. EXPLICIT WAIT WHEN LOADING: If you see a spinner, progress bar, or splash screen, emit {\"action\":\"wait\",\"ms\":2000,\"reason\":\"Waiting for page to load\"} (up to 5000ms) instead of guessing a click.\n"
            + "4. Reply with ONLY valid JSON (either {\"done\":true,\"actions\":[],\"summary\":\"...\"} when complete, or action steps):\n"
            + "{\"steps\":[{\"action\":\"click_id|click|double_click|right_click|type|hotkey|press|scroll|wait|done|fail\","
            + "\"id\":\"\",\"target\":\"\",\"box_2d\":[0,0,0,0],\"text\":\"\",\"keys\":\"\",\"amount\":0,\"ms\":0,\"reason\":\"\",\"why\":\"\",\"say\":\"\"}],\"say\":\"\"}\n"
            + (uiaOnly
                ? "- click_id: set \"id\" to an exact listed tag (e.g. \"4\" or \"T1\"). Only use listed tags.\n"
                : "- click_id: set \"id\" matching a [N] or [TN] badge on the screenshot; OR click with \"box_2d\":[ymin,xmin,ymax,xmax] normalized 0-1000 ([0,0]=top-left, [1000,1000]=bottom-right of this image) and \"target\". Never emit raw screen pixels.\n")
            + "- type: set \"text\".   hotkey: e.g. \"CTRL+L\", \"ENTER\", \"ALT+F4\".   wait: \"ms\" (<=5000) + \"reason\".\n"
            + "- scroll: \"amount\" >0 down / <0 up.   done: set \"say\" (1 short sentence).   fail: set \"why\".\n"
            + "- Never repeat the exact same failed action without changing strategy.";
    }

    /** Sliding-window Google JSON: contains ONLY 1 image (current turn) plus text history of prior turns. */
    public static String buildSlidingWindowGoogleJson(String promptText, String jpegBase64, int maxTokens, double temp) {
        return "{\"contents\":[{\"parts\":["
            + "{\"text\":" + Brain.js(promptText == null ? "" : promptText) + "},"
            + "{\"inline_data\":{\"mime_type\":\"image/jpeg\",\"data\":" + Brain.js(jpegBase64 == null ? "" : jpegBase64) + "}}]}],"
            + "\"generationConfig\":{\"temperature\":" + temp + ",\"maxOutputTokens\":" + maxTokens + "}}";
    }

    /** Sliding-window OpenAI/OpenRouter/Local JSON: contains ONLY 1 image_url (current turn). */
    public static String buildSlidingWindowOpenAiJson(String model, String promptText, String jpegBase64, int maxTokens, double temp) {
        return buildSlidingWindowOpenAiJson(model, promptText, jpegBase64, maxTokens, temp, true);
    }

    public static String buildSlidingWindowOpenAiJson(String model, String promptText, String jpegBase64,
                                               int maxTokens, double temp, boolean fastGrounding) {
        String uri = "data:image/jpeg;base64," + (jpegBase64 == null ? "" : jpegBase64);
        StringBuilder sb = new StringBuilder();
        sb.append("{\"model\":").append(Brain.js(model == null ? "" : model))
          .append(",\"messages\":[{\"role\":\"user\",\"content\":[")
          .append("{\"type\":\"text\",\"text\":").append(Brain.js(promptText == null ? "" : promptText)).append("},")
          .append("{\"type\":\"image_url\",\"image_url\":{\"url\":").append(Brain.js(uri)).append("}}]}]")
          .append(",\"temperature\":").append(temp)
          .append(",\"max_tokens\":").append(maxTokens);
        if (fastGrounding && Brain.isNemotronModel(model)) {
            sb.append(",\"chat_template_kwargs\":{\"enable_thinking\":false}");
        }
        sb.append('}');
        return sb.toString();
    }

    public static String callVisionSlidingWindow(Brain brain, TurboVision.EncodedFrame frame, String promptText) throws Exception {
        String b64 = Base64.getEncoder().encodeToString(frame.jpegBytes);
        List<Brain.Target> cands = brain.visionCandidates();
        if (LocalAiKit.isLocalOnly() || (LocalAiKit.isHybrid() && cands.isEmpty())) {
            VisionModelRouter.lastVisionUsedExternal = true;
            brain.lastCallUsedLocal = true;
            brain.markLocalBadge(!LocalAiKit.isLocalOnly());
            return LocalAiKit.chatWithImages(promptText, Collections.singletonList("image/jpeg"),
                Collections.singletonList(b64), 350, 0.15, brain::isTaskAborted);
        }
        if (cands.isEmpty()) throw new Exception("no vision model available");
        Exception last = null;
        for (Brain.Target vm : cands) {
            brain.abortCheck();
            try {
                String out;
                if (vm.google) {
                    String json = buildSlidingWindowGoogleJson(promptText, b64, 350, 0.15);
                    String body = brain.googlePostRaw(vm.model, "generateContent", json, 90000);
                    out = brain.extractGeminiText(body).trim();
                } else {
                    String json = buildSlidingWindowOpenAiJson(vm.model, promptText, b64, 350, 0.15, true);
                    String body = brain.orPostJsonWithThinkingFallback("/chat/completions", json, 90000);
                    Object content = Brain.dig(Brain.jparse(body), "choices", 0, "message", "content");
                    out = content == null ? "" : Brain.cleanComplex(content.toString());
                }
                if (out != null && !out.trim().isEmpty()) {
                    VisionModelRouter.lastVisionUsedExternal = !vm.google;
                    brain.lastCallUsedLocal = false;
                    brain.markLocalBadge(false);
                    return out;
                }
            } catch (Exception ex) {
                last = ex;
                if (vm.google) VisionModelRouter.recordFailureIfFallback(brain, vm.model, ex);
            }
        }
        if (!brain.isTaskAborted() && LocalAiKit.isHybrid() && brain.isHybridFallbackError(last) && LocalAiKit.hasUsableServer()) {
            VisionModelRouter.lastVisionUsedExternal = true;
            brain.lastCallUsedLocal = true;
            brain.markLocalBadge(true);
            return LocalAiKit.chatWithImages(promptText, Collections.singletonList("image/jpeg"),
                Collections.singletonList(b64), 350, 0.15, brain::isTaskAborted);
        }
        throw last != null ? last : new Exception("vision screen-agent call failed");
    }

    /** 2-frame before/after temporal verification via VLM (no slow video encoding). */
    public static String verifyStateChangeViaTwoFrames(Brain brain, TurboVision.EncodedFrame beforeFrame,
                                                TurboVision.EncodedFrame afterFrame, String question) throws Exception {
        if (brain == null || beforeFrame == null || afterFrame == null) return "unknown";
        String b1 = Base64.getEncoder().encodeToString(beforeFrame.jpegBytes);
        String b2 = Base64.getEncoder().encodeToString(afterFrame.jpegBytes);
        String prompt = "Compare Image 1 (BEFORE) and Image 2 (AFTER). Question: " + question
            + "\nReply ONLY JSON: {\"changed\":true|false,\"summary\":\"<1 short sentence>\"}.";
        List<Brain.Target> cands = brain.visionCandidates();
        if (LocalAiKit.isLocalOnly() || (LocalAiKit.isHybrid() && cands.isEmpty())) {
            return LocalAiKit.chatWithImages(prompt, Arrays.asList("image/jpeg", "image/jpeg"),
                Arrays.asList(b1, b2), 220, 0.1, brain::isTaskAborted);
        }
        for (Brain.Target vm : cands) {
            brain.abortCheck();
            try {
                if (vm.google) {
                    String json = TurboVision.buildTwoFrameGoogleJson(prompt, b1, b2, 220, 0.1);
                    String body = brain.googlePostRaw(vm.model, "generateContent", json, 60000);
                    return brain.extractGeminiText(body).trim();
                } else {
                    String json = TurboVision.buildTwoFrameOpenAiJson(vm.model, prompt, b1, b2, 220, 0.1, true);
                    String body = brain.orPostJsonWithThinkingFallback("/chat/completions", json, 60000);
                    Object content = Brain.dig(Brain.jparse(body), "choices", 0, "message", "content");
                    if (content != null) return Brain.cleanComplex(content.toString());
                }
            } catch (Throwable t) {
                if (vm.google) VisionModelRouter.recordFailureIfFallback(brain, vm.model, t);
            }
        }
        return "";
    }

    private static String conciseBatchProgress(List<Map<String, Object>> steps) {
        if (steps == null || steps.isEmpty()) return "Acting...";
        List<String> parts = new ArrayList<>();
        for (int i = 0; i < Math.min(3, steps.size()); i++) {
            Map<String, Object> s = steps.get(i);
            String act = normalizeActionName(Brain.sv(s.get("action")));
            String tgt = Brain.sv(s.get("target"));
            String txt = s.get("text") == null ? "" : s.get("text").toString();
            String keys = Brain.sv(s.get("keys"));
            String idStr = Brain.sv(s.get("id"));
            if ("click_id".equals(act) || "click".equals(act)) {
                UiaBridge.UiaElement el = !idStr.isEmpty() ? UiaBridge.resolveByTagOrId(idStr) : null;
                String nm = el != null && !el.name.isEmpty() ? el.name : (!tgt.isEmpty() ? tgt : idStr);
                if (nm.length() > 20) nm = nm.substring(0, 18) + "..";
                String tagNote = !idStr.isEmpty() && !"-1".equals(idStr) ? (" [" + idStr + "]") : "";
                parts.add((parts.isEmpty() ? "Clicking" : "clicking") + " \"" + nm + "\"" + tagNote);
            } else if ("type".equals(act)) {
                parts.add((parts.isEmpty() ? "Typing" : "typing") + (txt.length() > 16 ? " text" : " \"" + txt + "\""));
            } else if ("hotkey".equals(act) || "press".equals(act)) {
                parts.add((parts.isEmpty() ? "Pressing " : "pressing ") + (keys.isEmpty() ? tgt : keys));
            } else if ("scroll".equals(act)) {
                parts.add("scrolling");
            } else if ("wait".equals(act)) {
                String r = Brain.sv(s.get("reason"));
                parts.add(r.isEmpty() ? "waiting" : r);
            } else if ("done".equals(act)) {
                parts.add("Done");
            }
        }
        return parts.isEmpty() ? "Executing actions..." : String.join(" -> ", parts) + (steps.size() > 3 ? "..." : "");
    }

    public static String run(Brain brain, String goal) throws Exception {
        if (goal == null || goal.trim().isEmpty()) return "failed: no goal";
        brain.log("screen-agent goal: " + goal);
        SensitiveGuard.pauseIfSensitive(brain, goal);
        // Primary v1.4.25 path: Native Google AI Studio computer_use when Google key is set & external-only not forced
        if (brain.hasGoogle() && !LocalAiKit.isLocalOnly() && !VisionModelRouter.isExternalSelected()) {
            String cuaRes = GeminiComputerUseEngine.runGoal(brain, goal);
            if (cuaRes != null) return cuaRes;
        }
        Robot robot = new Robot();
        HumanCursor.lastProtonPos = null;
        List<TurnSummary> history = new ArrayList<>();
        boolean forceFullScreen = needsFullScreen(goal);
        boolean visualCue = isExplicitVisualIntent(goal);
        int consecutiveNoChange = 0;
        int consecutiveClickOnlyTurns = 0;
        boolean everNavigatedAfterClick = false;
        String lastActionHeadline = "Done.";

        try {
        try {
            if (brain.sLastApp != null && !brain.sLastApp.isEmpty()) brain.focusIfOpen(brain.sLastApp);
        } catch (Throwable ignored) {}
        brain.sleepAbortable(180);

        for (int turn = 1; turn <= MAX_TURNS; turn++) {
            HumanCursor.checkUserYield(brain);
            long tTurn0 = System.nanoTime();

            try {
                Brain.CompanionHooks h = brain.companion;
                if (h != null) h.onStep(turn - 1, MAX_TURNS, "gui", "Observing screen...");
            } catch (Throwable ignored) {}

            // Step 1: Fast UIA scan via persistent UiaBridge daemon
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
                TurnSummary prevTurn = history.get(history.size() - 1);
                if (prevTurn.currWindowTitle.isEmpty() || !prevTurn.currWindowTitle.equals(prevWindowTitle)) {
                    prevTurn.currWindowTitle = prevWindowTitle;
                    if (prevTurn.clickTurn && prevTurn.navDetected()) everNavigatedAfterClick = true;
                }
            }

            int uiaCount = snap == null ? 0 : snap.elements.size();
            boolean useVision = visualCue || uiaCount < 5 || consecutiveNoChange >= 1;

            String rawResp = null;
            long capMs = 0L;
            long llmMs = 0L;
            TurboVision.EncodedFrame vFrame = null;
            Rectangle captureRegion = null;

            if (!useVision) {
                // Tier 2: Fast UIA Text Loop (0 image upload, 0 vision tokens)
                String uiaPrompt = buildUiaPrompt(goal, snap, history);
                String msgsJson = "{\"role\":\"user\",\"content\":" + Brain.js(uiaPrompt) + "}";
                long tLlm0 = System.nanoTime();
                try {
                    rawResp = brain.completeTargets(brain.fastTargets(), "screen-agent-uia", msgsJson, 350, 0.15);
                } catch (CompanionAbort ca) { throw ca; }
                catch (Throwable t) {
                    brain.log("screen-agent UIA LLM fallback -> vision: " + Brain.shortStr(String.valueOf(t.getMessage())));
                    useVision = true;
                }
                llmMs = Math.max(1L, (System.nanoTime() - tLlm0) / 1_000_000L);
            }

            if (useVision) {
                // Tier 3: Deliberate 1280px Crisp Capture + SoM + Sliding Window
                long tCap0 = System.nanoTime();
                Rectangle vb = Brain.virtualBounds();
                Rectangle winRect = snap != null ? snap.winBounds : null;
                captureRegion = TurboVision.chooseCaptureBounds(winRect, vb, forceFullScreen);
                BufferedImage rawCap = TurboVision.captureScreenRegion(captureRegion);
                List<UiaBridge.UiaElement> somEls = (snap != null && !snap.elements.isEmpty()) ? snap.elements : null;
                vFrame = TurboVision.prepareVisionFrame(rawCap, captureRegion, somEls,
                    TurboVision.MAX_VISION_WIDTH, TurboVision.JPEG_QUALITY);
                capMs = Math.max(1L, (System.nanoTime() - tCap0) / 1_000_000L);

                String winTitle = snap != null ? (snap.proc + " — " + snap.title) : "";
                String somLegend = snap != null ? snap.toCompactText(55) : "";
                String vPrompt = buildVisionUserPrompt(goal, winTitle, history, somLegend);
                long tLlm0 = System.nanoTime();
                rawResp = callVisionSlidingWindow(brain, vFrame, vPrompt);
                llmMs = Math.max(1L, (System.nanoTime() - tLlm0) / 1_000_000L);
            }

            List<Map<String, Object>> steps = parseBatchSteps(rawResp);
            if (steps.isEmpty()) {
                consecutiveNoChange++;
                history.add(new TurnSummary(turn, "empty/invalid model decision", "", prevWindowTitle, prevWindowTitle, false));
                long totalMs = Math.max(1L, (System.nanoTime() - tTurn0) / 1_000_000L);
                logTurnTelemetry(brain, turn, useVision, vFrame, scanMs, capMs, llmMs, 0, 0L, totalMs);
                continue;
            }

            // Snapshot luma before executing batch so we detect state change accurately
            int[] beforeThumb = null;
            try { beforeThumb = brain.snapThumb(64, 36); } catch (Throwable ignored) {}

            try {
                Brain.CompanionHooks h = brain.companion;
                if (h != null) h.onStep(turn - 1, MAX_TURNS, "gui", conciseBatchProgress(steps));
            } catch (Throwable ignored) {}

            long tExec0 = System.nanoTime();
            int executedCount = 0;
            List<String> stepNotes = new ArrayList<>();
            String terminalResult = null;
            boolean needsScreenSettleWait = false;
            ExecTrack track = new ExecTrack();

            for (int si = 0; si < steps.size(); si++) {
                Map<String, Object> st = steps.get(si);
                HumanCursor.checkUserYield(brain);
                String act = normalizeActionName(Brain.sv(st.get("action")));
                String tgtDesc = Brain.sv(st.get("target"));
                String txtDesc = st.get("text") == null ? "" : st.get("text").toString();
                SensitiveGuard.pauseIfSensitive(brain, tgtDesc + " " + txtDesc);

                if ("done".equals(act)) {
                    String say = Brain.sv(st.get("say"));
                    if (say.isEmpty()) say = Brain.sv(st.get("summary"));
                    String doneMsg = say.isEmpty() ? "All done." : say;
                    brain.log("done -> " + doneMsg);
                    terminalResult = "done: " + doneMsg;
                    break;
                }
                if ("fail".equals(act)) {
                    String why = Brain.sv(st.get("why"));
                    String failMsg = why.isEmpty() ? "Could not complete that action." : why;
                    brain.log("fail -> " + failMsg);
                    terminalResult = "failed: " + failMsg;
                    break;
                }
                executedCount++;
                String note = executeSingleStep(brain, robot, st, act, snap, vFrame, captureRegion, turn, track);
                stepNotes.add(note);
                if ("click_id".equals(act) || "click".equals(act) || "double_click".equals(act)) {
                    // Conservative batching: allow following same-screen type/hotkey if next step is input; otherwise observe new state
                    if (si + 1 < steps.size()) {
                        String nextAct = normalizeActionName(Brain.sv(steps.get(si + 1).get("action")));
                        if (!"type".equals(nextAct) && !"hotkey".equals(nextAct) && !"press".equals(nextAct) && !"wait".equals(nextAct)) {
                            needsScreenSettleWait = true;
                            break;
                        }
                    } else {
                        needsScreenSettleWait = true;
                    }
                }
            }
            long execMs = Math.max(1L, (System.nanoTime() - tExec0) / 1_000_000L);
            long totalMs = Math.max(1L, (System.nanoTime() - tTurn0) / 1_000_000L);

            logTurnTelemetry(brain, turn, useVision, vFrame, scanMs, capMs, llmMs, executedCount, execMs, totalMs);

            if (terminalResult != null) return terminalResult;

            try {
                Brain.CompanionHooks h = brain.companion;
                if (h != null) h.onStep(turn - 1, MAX_TURNS, "gui", "Verifying state change...");
            } catch (Throwable ignored) {}

            String currWindowTitle = prevWindowTitle;
            if (needsScreenSettleWait) {
                AppWaiter.WaitResult wr = AppWaiter.waitAfterClick(brain, snap != null && !snap.proc.isEmpty() ? snap.proc : "app",
                    prevWindowTitle);
                if (wr != null && wr.finalTitle != null && !wr.finalTitle.isEmpty()) currWindowTitle = wr.finalTitle;
            } else {
                brain.sleepAbortable(350);
            }
            if (currWindowTitle.equals(prevWindowTitle) && UiaBridge.isReadyFast()) {
                try {
                    UiaBridge.UiaSnapshot afterSnap = UiaBridge.scanActiveWindow();
                    if (afterSnap != null && afterSnap.title != null && !afterSnap.title.isEmpty()) {
                        currWindowTitle = afterSnap.title;
                    }
                } catch (Throwable ignored) {}
            }

            boolean navThisTurn = !currWindowTitle.isEmpty() && !currWindowTitle.equals(prevWindowTitle);
            if (track.hadClick && navThisTurn) everNavigatedAfterClick = true;

            boolean changed = navThisTurn;
            if (!changed && beforeThumb != null) {
                try {
                    int[] afterThumb = brain.snapThumb(64, 36);
                    changed = Brain.thumbDiff(beforeThumb, afterThumb, 10) > 1;
                } catch (Throwable ignored) {
                    changed = true;
                }
            } else if (!changed) {
                changed = true;
            }
            consecutiveNoChange = changed ? 0 : (consecutiveNoChange + 1);

            String batchSum = summarizeBatch(stepNotes);
            lastActionHeadline = batchSum;
            if (track.hadClick && !track.hadNonClickStep) {
                consecutiveClickOnlyTurns++;
            } else if (track.hadNonClickStep) {
                consecutiveClickOnlyTurns = 0;
            }

            history.add(new TurnSummary(
                turn,
                batchSum + (changed ? "" : " (no visible change)"),
                track.formatClickDesc(),
                prevWindowTitle,
                currWindowTitle,
                track.hadClick
            ));

            if (consecutiveClickOnlyTurns >= 3) {
                brain.log("screen-agent loop guard: stopping after " + consecutiveClickOnlyTurns + " click-only turns without new sub-step or done");
                return everNavigatedAfterClick
                    ? ("done: Completed (" + lastActionHeadline + ").")
                    : ("failed: Stopped after " + consecutiveClickOnlyTurns + " repeated click turns without new progress.");
            }
        }
        return "failed: screen-agent reached max turns (" + MAX_TURNS + ")";
        } finally {
            HumanCursor.lastProtonPos = null;
        }
    }

    public static String executeSingleStep(Brain brain, Robot robot, Map<String, Object> st, String act,
                                    UiaBridge.UiaSnapshot snap, TurboVision.EncodedFrame vFrame,
                                    Rectangle captureRegion, int turn, ExecTrack track) throws Exception {
        String idRaw = Brain.sv(st.get("id"));
        if (idRaw.isEmpty() || "-1".equals(idRaw)) idRaw = Brain.sv(st.get("index"));
        String target = Brain.sv(st.get("target"));
        String text = st.get("text") == null ? "" : st.get("text").toString();
        String keys = Brain.sv(st.get("keys")).replace(" ", "");
        double[] box2d = ScreenCoords.parseBox2d(st);
        double[] coords = Brain.parseVisionCoords(st);

        switch (act) {
            case "click_id":
            case "click":
            case "double_click":
            case "right_click": {
                HumanCursor.ClickType ctype = "double_click".equals(act) ? HumanCursor.ClickType.DOUBLE
                        : ("right_click".equals(act) ? HumanCursor.ClickType.RIGHT : HumanCursor.ClickType.LEFT);
                UiaBridge.UiaElement el = null;
                if (!idRaw.isEmpty() && !"-1".equals(idRaw)) {
                    String normTag = idRaw.replace("[", "").replace("]", "").trim().toUpperCase(Locale.ROOT);
                    if (snap != null) el = snap.byTag.get(normTag);
                    if (el == null) el = UiaBridge.resolveByTagOrId(normTag);
                }
                if (el != null) {
                    String srcLabel = el.isTaskbar ? "UIA (Taskbar)" : "UIA (Window)";
                    String lbl = !el.name.isEmpty() ? el.name : (!target.isEmpty() ? target : el.tag);
                    SafetyGate.Verdict sgv = SafetyGate.evaluate(act, lbl, snap != null ? snap.title : "");
                    if (sgv.isBlocked()) throw new CompanionAbort();
                    if (sgv.needsConfirm() && !SafetyGate.requestApproval(brain, sgv.reason, AppState.activeRunEpoch.get())) {
                        throw new CompanionAbort();
                    }
                    if (AppState.executionMode == ExecutionMode.DRY_RUN) {
                        if (Brain.uiBridge != null) Brain.uiBridge.showDryRunPreview(el.cx, el.cy, "[DRY-RUN] Click \"" + Brain.shortLabel(lbl) + "\"");
                        return "[DRY-RUN] " + act + " [" + el.tag + "] \"" + lbl + "\"";
                    }
                    if (AppState.executionMode == ExecutionMode.BACKGROUND && ctype == HumanCursor.ClickType.LEFT) {
                        if (UiaBridge.invokeElement(el.tag)) {
                            if (Brain.uiBridge != null) Brain.uiBridge.flashBeforeClick(el.cx, el.cy, LockSource.UIA_OCR, "Invoke \"" + Brain.shortLabel(lbl) + "\"");
                            if (track != null) {
                                track.hadClick = true;
                                track.lastClickLabel = lbl;
                                track.lastClickX = el.cx;
                                track.lastClickY = el.cy;
                            }
                            brain.log("background INVOKE [" + el.tag + "] \"" + lbl + "\" (zero cursor hijack)");
                            return "invoke [" + el.tag + "] \"" + lbl + "\"";
                        }
                        if (!AppState.allowDriveFallback) {
                            return "background invoke skipped [" + el.tag + "] (Drive fallback off)";
                        }
                    }
                    BufferedImage pBefore = ctype == HumanCursor.ClickType.LEFT ? PrecisionGrounder.capturePatch64(robot, el.cx, el.cy) : null;
                    int[] hBefore = ctype == HumanCursor.ClickType.LEFT ? brain.snapThumb(64, 36) : null;
                    HumanCursor.MoveResult mv = HumanCursor.moveAndClick(
                        robot, el.cx, el.cy, ctype, brain::isTaskAborted, LockSource.UIA_OCR,
                        "Click \"" + Brain.shortLabel(lbl) + "\"");
                    if (track != null) {
                        track.hadClick = true;
                        track.lastClickLabel = lbl;
                        track.lastClickX = mv.actualX;
                        track.lastClickY = mv.actualY;
                    }
                    brain.log("click \"" + lbl + "\" via " + srcLabel
                        + " | phys=(" + el.physCx + "," + el.physCy + ") -> logical=(" + mv.actualX + "," + mv.actualY
                        + ") | glide=" + mv.glideMs + "ms");
                    if (ctype == HumanCursor.ClickType.LEFT && !target.isEmpty() && !Brain.FOCUSLIKE_RX.matcher(target).find()) {
                        Thread.sleep(350);
                        BufferedImage pAfter = PrecisionGrounder.capturePatch64(robot, mv.actualX, mv.actualY);
                        int[] hAfter = brain.snapThumb(64, 36);
                        if (!PrecisionGrounder.patchChanged(pBefore, pAfter) && Brain.thumbDiff(hBefore, hAfter, 10) <= 1) {
                            PrecisionGrounder.zoomRegroundAndClick(brain, robot, target, mv.actualX, mv.actualY, ctype);
                        }
                    }
                    return act + " [" + el.tag + "] \"" + lbl + "\"";
                }
                Rectangle capBounds = captureRegion != null ? captureRegion : ScreenCoords.primaryLogicalBounds();
                if (box2d != null) {
                    int[] pt = ScreenCoords.box2dToLogical(box2d[0], box2d[1], box2d[2], box2d[3], capBounds);
                    ScreenMap smap = ScreenMap.from(snap, null);
                    MagneticSnapper.SnapResult sr = MagneticSnapper.snap(smap, pt[0], pt[1]);
                    if (!sr.snapped && UiaOcrBridge.countWindowElements(snap) < 8) {
                        try {
                            BufferedImage cleanCap = TurboVision.captureScreenRegion(capBounds);
                            smap = UiaOcrBridge.enrichWithOcr(smap, cleanCap, capBounds);
                            sr = MagneticSnapper.snap(smap, pt[0], pt[1]);
                        } catch (Throwable ignored) {}
                    }
                    LockSource lockSrc = sr.lockSource;
                    if (sr.snapped) {
                        pt[0] = sr.x;
                        pt[1] = sr.y;
                        brain.log("magnetic-snap -> \"" + sr.label + "\" ("
                            + (sr.dx >= 0 ? "+" : "") + sr.dx + ", " + (sr.dy >= 0 ? "+" : "") + sr.dy + ")");
                    } else if (!target.isEmpty() && (!brain.hasGoogle() || LocalAiKit.isLocalOnly()
                            || VisionModelRouter.isExternalSelected() || VisionModelRouter.lastVisionUsedExternal)) {
                        pt = SniperZoom.refinePoint(brain, target, pt[0], pt[1]);
                    }
                    BufferedImage pBefore = ctype == HumanCursor.ClickType.LEFT ? PrecisionGrounder.capturePatch64(robot, pt[0], pt[1]) : null;
                    int[] hBefore = ctype == HumanCursor.ClickType.LEFT ? brain.snapThumb(64, 36) : null;
                    HumanCursor.MoveResult mv = HumanCursor.moveAndClick(robot, pt[0], pt[1], ctype, brain::isTaskAborted, lockSrc,
                            "Click \"" + (target.isEmpty() ? "target" : Brain.shortLabel(target)) + "\"");
                    String lbl = target.isEmpty() ? "target" : Brain.shortLabel(target);
                    if (track != null) {
                        track.hadClick = true;
                        track.lastClickLabel = lbl;
                        track.lastClickX = mv.actualX;
                        track.lastClickY = mv.actualY;
                    }
                    brain.log("click \"" + lbl + "\" via VISION box_2d=["
                        + Math.round(box2d[0]) + "," + Math.round(box2d[1]) + "," + Math.round(box2d[2]) + "," + Math.round(box2d[3])
                        + "] -> logical=(" + mv.actualX + "," + mv.actualY + ") | glide=" + mv.glideMs + "ms");
                    if (ctype == HumanCursor.ClickType.LEFT && !target.isEmpty() && !Brain.FOCUSLIKE_RX.matcher(target).find()) {
                        Thread.sleep(350);
                        BufferedImage pAfter = PrecisionGrounder.capturePatch64(robot, mv.actualX, mv.actualY);
                        int[] hAfter = brain.snapThumb(64, 36);
                        if (!PrecisionGrounder.patchChanged(pBefore, pAfter) && Brain.thumbDiff(hBefore, hAfter, 10) <= 1) {
                            PrecisionGrounder.zoomRegroundAndClick(brain, robot, target, mv.actualX, mv.actualY, ctype);
                        }
                    }
                    return act + " (" + mv.actualX + "," + mv.actualY + ")";
                }
                if (coords != null) {
                    int[] pt = ScreenCoords.normalizedPointToLogical(coords[0], coords[1], capBounds);
                    ScreenMap smap = ScreenMap.from(snap, null);
                    MagneticSnapper.SnapResult sr = MagneticSnapper.snap(smap, pt[0], pt[1]);
                    if (!sr.snapped && UiaOcrBridge.countWindowElements(snap) < 8) {
                        try {
                            BufferedImage cleanCap = TurboVision.captureScreenRegion(capBounds);
                            smap = UiaOcrBridge.enrichWithOcr(smap, cleanCap, capBounds);
                            sr = MagneticSnapper.snap(smap, pt[0], pt[1]);
                        } catch (Throwable ignored) {}
                    }
                    LockSource lockSrc = sr.lockSource;
                    if (sr.snapped) {
                        pt[0] = sr.x;
                        pt[1] = sr.y;
                        brain.log("magnetic-snap -> \"" + sr.label + "\" ("
                            + (sr.dx >= 0 ? "+" : "") + sr.dx + ", " + (sr.dy >= 0 ? "+" : "") + sr.dy + ")");
                    } else if (!target.isEmpty() && (!brain.hasGoogle() || LocalAiKit.isLocalOnly()
                            || VisionModelRouter.isExternalSelected() || VisionModelRouter.lastVisionUsedExternal)) {
                        pt = SniperZoom.refinePoint(brain, target, pt[0], pt[1]);
                    }
                    HumanCursor.MoveResult mv = HumanCursor.moveAndClick(robot, pt[0], pt[1], ctype, brain::isTaskAborted, lockSrc,
                            "Click \"" + (target.isEmpty() ? "vision" : Brain.shortLabel(target)) + "\"");
                    String lbl = target.isEmpty() ? "vision" : Brain.shortLabel(target);
                    if (track != null) {
                        track.hadClick = true;
                        track.lastClickLabel = lbl;
                        track.lastClickX = mv.actualX;
                        track.lastClickY = mv.actualY;
                    }
                    brain.log("click \"" + lbl
                        + "\" via VISION norm=[" + Math.round(coords[0]) + "," + Math.round(coords[1])
                        + "] -> logical=(" + mv.actualX + "," + mv.actualY + ") | glide=" + mv.glideMs + "ms");
                    return act + " (" + mv.actualX + "," + mv.actualY + ")";
                }
                if (!target.isEmpty()) {
                    PrecisionGrounder.ClickOutcome co = PrecisionGrounder.executeFindClick(brain, robot, target, ctype, true);
                    if (track != null) {
                        track.hadClick = true;
                        track.lastClickLabel = Brain.shortLabel(target);
                        track.lastClickX = co.x;
                        track.lastClickY = co.y;
                    }
                    brain.log("click \"" + Brain.shortLabel(target) + "\" via " + co.source + " -> logical=(" + co.x + "," + co.y + ")");
                    return act + " \"" + target + "\" (" + co.source + ")";
                }
                brain.log("click skipped (no target)");
                return act + " skipped (no target)";
            }
            case "type": {
                if (text.isEmpty()) {
                    brain.log("type skipped (empty)");
                    return "type skipped (empty)";
                }
                SafetyGate.Verdict sgv = SafetyGate.evaluate("type", text, snap != null ? snap.title : "");
                if (sgv.isBlocked()) throw new CompanionAbort();
                if (sgv.needsConfirm() && !SafetyGate.requestApproval(brain, sgv.reason, AppState.activeRunEpoch.get())) {
                    throw new CompanionAbort();
                }
                if (AppState.executionMode == ExecutionMode.DRY_RUN) {
                    Rectangle wb = (snap != null && snap.winBounds != null) ? snap.winBounds : Brain.virtualBounds();
                    if (Brain.uiBridge != null) Brain.uiBridge.showDryRunPreview(wb.x + wb.width / 2, wb.y + wb.height / 2,
                            "[DRY-RUN] Type \"" + Brain.shortStr(text) + "\"");
                    return "[DRY-RUN] type \"" + Brain.shortStr(text) + "\"";
                }
                if (AppState.executionMode == ExecutionMode.BACKGROUND && !idRaw.isEmpty() && !"-1".equals(idRaw)) {
                    if (UiaBridge.setValueElement(idRaw, text)) {
                        String preview = text.length() > 24 ? text.substring(0, 21) + "..." : text;
                        if (track != null) track.hadNonClickStep = true;
                        brain.log("background SETVALUE [" + idRaw + "] -> \"" + preview + "\"");
                        return "setvalue [" + idRaw + "] \"" + preview + "\"";
                    }
                }
                brain.actTypeFast(robot, text);
                String preview = text.length() > 24 ? text.substring(0, 21) + "..." : text;
                if (track != null) track.hadNonClickStep = true;
                brain.log("type -> \"" + preview + "\"");
                return "typed \"" + preview + "\"";
            }
            case "hotkey": {
                String combo = keys.isEmpty() ? target.replace(" ", "") : keys;
                if (combo.isEmpty()) {
                    brain.log("hotkey skipped");
                    return "hotkey skipped";
                }
                if (!combo.contains("+")) brain.actPress(robot, combo);
                else brain.actHotkey(robot, combo);
                if (track != null) track.hadNonClickStep = true;
                brain.log("hotkey -> " + combo);
                return "hotkey " + combo;
            }
            case "press": {
                String k = keys.isEmpty() ? target.replace(" ", "") : keys;
                if (k.isEmpty()) {
                    brain.log("press skipped");
                    return "press skipped";
                }
                if (k.contains("+")) brain.actHotkey(robot, k);
                else brain.actPress(robot, k);
                if (track != null) track.hadNonClickStep = true;
                brain.log("press -> " + k);
                return "pressed " + k;
            }
            case "scroll": {
                int amt = Math.max(-25, Math.min(25, Brain.iv(st.get("amount"), 5)));
                Rectangle w = (snap != null && snap.winBounds != null) ? snap.winBounds : Brain.virtualBounds();
                brain.humanMoveFast(robot, w.x + w.width / 2, w.y + w.height / 2);
                brain.smoothScroll(robot, amt);
                brain.log("scroll -> " + amt);
                return "scrolled " + amt;
            }
            case "wait": {
                long ms = Brain.iv(st.get("ms"), Brain.iv(st.get("wait"), Brain.iv(st.get("amount"), 1500)));
                ms = Math.max(50L, Math.min(5000L, ms));
                String reason = Brain.sv(st.get("reason"));
                if (!reason.isEmpty()) {
                    try {
                        Brain.CompanionHooks h = brain.companion;
                        if (h != null) h.onStep(Math.max(0, turn - 1), MAX_TURNS, "gui", reason);
                    } catch (Throwable ignored) {}
                }
                brain.log("wait -> " + ms + "ms" + (reason.isEmpty() ? "" : " (" + reason + ")"));
                brain.sleepAbortable(ms);
                return "waited " + ms + "ms" + (reason.isEmpty() ? "" : " (" + reason + ")");
            }
            default:
                brain.log(act + " ignored");
                return act + " ignored";
        }
    }

    public static String formatTurnTelemetry(int turn, boolean usedVision, TurboVision.EncodedFrame vFrame,
                                      long scanMs, long capMs, long llmMs, int execCount, long execMs, long totalMs) {
        String totalStr = String.format(Locale.ROOT, "%.2fs", totalMs / 1000.0);
        if (usedVision) {
            long kb = vFrame != null ? Math.max(1L, Math.round(vFrame.sizeKb)) : 0L;
            return "screen-agent turn " + turn + " (VISION 1280px JPEG " + kb + "KB): cap=" + capMs
                + "ms | llm=" + llmMs + "ms | exec(" + execCount + ")=" + execMs + "ms | total=" + totalStr;
        }
        return "screen-agent turn " + turn + " (UIA): scan=" + scanMs
            + "ms | llm=" + llmMs + "ms | exec(" + execCount + ")=" + execMs + "ms | total=" + totalStr;
    }

    private static void logTurnTelemetry(Brain brain, int turn, boolean usedVision, TurboVision.EncodedFrame vFrame,
                                           long scanMs, long capMs, long llmMs, int execCount, long execMs, long totalMs) {
        brain.log(formatTurnTelemetry(turn, usedVision, vFrame, scanMs, capMs, llmMs, execCount, execMs, totalMs));
    }
}
