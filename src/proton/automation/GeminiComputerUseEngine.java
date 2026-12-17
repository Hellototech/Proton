package proton.automation;

import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import proton.ai.*;
import proton.automation.HumanCursor.ScreenCoords;
import proton.automation.UiaOcrBridge.ScreenMap;
import proton.automation.UiaOcrBridge.UiaBridge;
import proton.core.AppState;
import proton.core.AppState.ExecutionMode;
import proton.core.AppState.LockSource;
import proton.core.SafetyGate;

public final class GeminiComputerUseEngine {
    public static final int MAX_CUA_TURNS = 12;
    private static final Pattern DESKTOP_APP_OPEN_RX = Pattern.compile(
            "(?i)\\b(open|launch|start|switch to)\\s+(?!the\\s+(?:file|edit|view|help|settings|menu|tab|link)\\b)\\w+");

    public static final class FrameData {
        public final byte[] jpegBytes;
        public final BufferedImage scaledImage;
        public FrameData(byte[] jpegBytes, BufferedImage scaledImage) {
            this.jpegBytes = jpegBytes;
            this.scaledImage = scaledImage;
        }
    }

    public static final class ApiResult {
        public final String body;
        public final String modelUsed;
        public ApiResult(String body, String modelUsed) {
            this.body = body;
            this.modelUsed = modelUsed;
        }
    }

    private GeminiComputerUseEngine() {}

    public static final class MagneticSnapper {
        public static final double MAX_SNAP_DIST_PX = 28.0;
        public static final int MAX_BOX_W = 500;
        public static final int MAX_BOX_H = 300;

        public static final class SnapResult {
            public final boolean snapped;
            public final int x, y;
            public final int dx, dy;
            public final String label;
            public final LockSource lockSource;
            public SnapResult(boolean snapped, int x, int y, int dx, int dy, String label, LockSource lockSource) {
                this.snapped = snapped;
                this.x = x; this.y = y;
                this.dx = dx; this.dy = dy;
                this.label = label == null ? "" : label;
                this.lockSource = lockSource;
            }
        }

        private MagneticSnapper() {}

        public static SnapResult snap(ScreenMap map, int rawX, int rawY) {
            if (map == null || map.elements.isEmpty()) {
                return new SnapResult(false, rawX, rawY, 0, 0, "", LockSource.NATIVE_VISION);
            }
            ScreenMap.ScreenElement containedBest = null;
            long bestArea = Long.MAX_VALUE;
            ScreenMap.ScreenElement nearestBest = null;
            double bestDist = MAX_SNAP_DIST_PX + 0.001;

            for (ScreenMap.ScreenElement el : map.elements) {
                Rectangle b = el.bounds;
                if (b == null || b.width < 4 || b.height < 4) continue;
                if (b.width > MAX_BOX_W || b.height > MAX_BOX_H) continue;
                if (el.label == null || el.label.trim().isEmpty()) continue;

                if (b.contains(rawX, rawY)) {
                    long area = (long) b.width * (long) b.height;
                    if (area < bestArea) {
                        bestArea = area;
                        containedBest = el;
                    }
                } else {
                    double d = Math.hypot(el.cx - rawX, el.cy - rawY);
                    if (d <= MAX_SNAP_DIST_PX && d < bestDist) {
                        bestDist = d;
                        nearestBest = el;
                    }
                }
            }

            ScreenMap.ScreenElement chosen = containedBest != null ? containedBest : nearestBest;
            if (chosen != null) {
                return new SnapResult(
                    true, chosen.cx, chosen.cy,
                    chosen.cx - rawX, chosen.cy - rawY,
                    chosen.label, LockSource.MAGNETIC_SNAP);
            }
            return new SnapResult(false, rawX, rawY, 0, 0, "", LockSource.NATIVE_VISION);
        }
    }

    public static final class SniperZoom {
        public static final int ZOOM_SIZE = 384;
        public static final int MAX_TOKENS = 120;
        public static final double TEMPERATURE = 0.05;

        private SniperZoom() {}

        public static Rectangle computeZoom384Bounds(Rectangle screenBounds, int cx, int cy) {
            Rectangle r = screenBounds != null ? screenBounds : ScreenCoords.primaryLogicalBounds();
            int w = Math.min(ZOOM_SIZE, Math.max(1, r.width));
            int h = Math.min(ZOOM_SIZE, Math.max(1, r.height));
            int x0 = Math.max(r.x, Math.min(r.x + r.width - w, cx - w / 2));
            int y0 = Math.max(r.y, Math.min(r.y + r.height - h, cy - h / 2));
            return new Rectangle(x0, y0, w, h);
        }

        public static String callExternalVlmZoom(Object brain, BufferedImage zoomImg, String targetDesc) throws Exception {
            Brain b = brain instanceof Brain ? (Brain) brain : null;
            TurboVision.drawGrid3x3(zoomImg);
            byte[] jpeg = TurboVision.encodeJpeg(zoomImg, 0.85f);
            String b64 = Base64.getEncoder().encodeToString(jpeg);
            String prompt = "SNIPER ZOOM (" + zoomImg.getWidth() + "x" + zoomImg.getHeight() + " with 3x3 crosshair grid).\n"
                    + "Target: \"" + targetDesc + "\".\n"
                    + "Return ONLY tight box_2d normalized 0-1000 ([0,0]=top-left, [1000,1000]=bottom-right of THIS crop): "
                    + "{\"box_2d\":[ymin,xmin,ymax,xmax]} or {\"found\":false}.";

            if (LocalAiKit.isLocalOnly() || (LocalAiKit.isHybrid() && (b == null || !b.hasOpenRouter()))) {
                return LocalAiKit.chatWithImages(prompt, Collections.singletonList("image/jpeg"),
                        Collections.singletonList(b64), MAX_TOKENS, TEMPERATURE, b == null ? () -> false : b::isTaskAborted);
            }
            if (b != null && b.hasOpenRouter()) {
                try {
                    String json = ScreenAgent.buildSlidingWindowOpenAiJson(Brain.OR_MODEL, prompt, b64, MAX_TOKENS, TEMPERATURE, true);
                    String body = b.orPostJsonWithThinkingFallback("/chat/completions", json, 45000);
                    Object content = Brain.dig(Brain.jparse(body), "choices", 0, "message", "content");
                    String txt = content == null ? "" : Brain.cleanComplex(content.toString());
                    if (txt != null && !txt.trim().isEmpty()) return txt;
                } catch (Exception ex) {
                    if (LocalAiKit.isHybrid() && LocalAiKit.hasUsableServer()) {
                        return LocalAiKit.chatWithImages(prompt, Collections.singletonList("image/jpeg"),
                                Collections.singletonList(b64), MAX_TOKENS, TEMPERATURE, b::isTaskAborted);
                    }
                    throw ex;
                }
            }
            if (LocalAiKit.isHybrid() && LocalAiKit.hasUsableServer()) {
                return LocalAiKit.chatWithImages(prompt, Collections.singletonList("image/jpeg"),
                        Collections.singletonList(b64), MAX_TOKENS, TEMPERATURE, b == null ? () -> false : b::isTaskAborted);
            }
            return "";
        }

        /** Pass 2 Sniper Zoom refinement over Pass 1 coarse logical point (rx, ry). */
        public static int[] refinePoint(Object brain, String targetDesc, int coarseX, int coarseY) {
            Brain b = brain instanceof Brain ? (Brain) brain : null;
            if (b == null || targetDesc == null || targetDesc.trim().isEmpty()) return new int[]{coarseX, coarseY};
            try {
                Rectangle vb = AppState.virtualBounds();
                Rectangle zRect = computeZoom384Bounds(vb, coarseX, coarseY);
                BufferedImage zoomCap = TurboVision.captureScreenRegion(zRect);
                String raw = callExternalVlmZoom(b, zoomCap, targetDesc);
                PrecisionGrounder.VisionPick vp = PrecisionGrounder.parseVisionPickResponse(raw, zRect, null);
                if (vp.found) {
                    b.log("sniper-zoom (384x384) refined \"" + AppState.shortLabel(targetDesc) + "\" ("
                            + coarseX + "," + coarseY + ") -> (" + vp.rx + "," + vp.ry + ")");
                    return new int[]{vp.rx, vp.ry};
                }
            } catch (Throwable ignored) {}
            return new int[]{coarseX, coarseY};
        }
    }

    public static boolean needsDesktopFullScreen(String goal) {
        if (ScreenAgent.needsFullScreen(goal)) return true;
        return goal != null && DESKTOP_APP_OPEN_RX.matcher(goal).find();
    }

    public static final class Session {
        public final String systemInstruction;
        public final List<Map<String, Object>> contents = new ArrayList<>();
        public final Set<Integer> heldKeyCodes = Collections.synchronizedSet(new LinkedHashSet<>());
        public String prevWindowTitle = "";
        public String lastPromptSent = "";
        public Rectangle lastCaptureBounds = null;
        public BufferedImage lastRawCap = null;
        public boolean forceFullScreen = false;
        public int turns = 0;

        public Session(String systemInstruction) {
            this.systemInstruction = systemInstruction == null ? "" : systemInstruction;
        }
    }

    public static final class TurnOutcome {
        public boolean finished;
        public boolean pausedForSafety;
        public boolean executedActions;
        public boolean navigated;
        public String text = "";
        public String pauseReason = "";
        public String modelUsed = "";
        public String currWindowTitle = "";
        public int actionCount = 0;
        public long capMs = 0;
        public long llmMs = 0;
        public long execMs = 0;
    }

    public static Map<String, Object> buildComputerUseToolsMap() {
        Map<String, Object> cu = new LinkedHashMap<>();
        cu.put("environment", "ENVIRONMENT_DESKTOP");
        cu.put("enable_prompt_injection_detection", Boolean.TRUE);
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("computer_use", cu);
        return tool;
    }

    /** Deep-copies contents and removes inlineData from older user messages beyond the newest keepUserScreenshots turns. */
    public static List<Map<String, Object>> trimOldScreenshots(List<Map<String, Object>> rawContents, int keepUserScreenshots) {
        List<Integer> userImageTurns = new ArrayList<>();
        for (int i = 0; i < rawContents.size(); i++) {
            Map<String, Object> msg = rawContents.get(i);
            if ("user".equals(msg.get("role")) && messageHasInlineData(msg)) {
                userImageTurns.add(i);
            }
        }
        Set<Integer> stripIndices = new HashSet<>();
        int cutoff = Math.max(0, userImageTurns.size() - Math.max(1, keepUserScreenshots));
        for (int k = 0; k < cutoff; k++) stripIndices.add(userImageTurns.get(k));

        List<Map<String, Object>> out = new ArrayList<>(rawContents.size());
        for (int i = 0; i < rawContents.size(); i++) {
            Map<String, Object> msg = rawContents.get(i);
            if (!stripIndices.contains(i)) {
                out.add(msg);
                continue;
            }
            Map<String, Object> copyMsg = new LinkedHashMap<>(msg);
            Object partsObj = msg.get("parts");
            if (partsObj instanceof List) {
                copyMsg.put("parts", stripInlineDataFromParts((List<?>) partsObj));
            }
            out.add(copyMsg);
        }
        return out;
    }

    private static boolean messageHasInlineData(Map<?, ?> msg) {
        Object parts = msg.get("parts");
        if (!(parts instanceof List)) return false;
        for (Object p : (List<?>) parts) {
            if (!(p instanceof Map)) continue;
            Map<?, ?> pm = (Map<?, ?>) p;
            if (pm.containsKey("inlineData") || pm.containsKey("inline_data")) return true;
            Object fr = pm.get("functionResponse");
            if (fr instanceof Map) {
                Object frParts = ((Map<?, ?>) fr).get("parts");
                if (frParts instanceof List && !((List<?>) frParts).isEmpty()) return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> stripInlineDataFromParts(List<?> parts) {
        List<Object> kept = new ArrayList<>();
        for (Object p : parts) {
            if (!(p instanceof Map)) { kept.add(p); continue; }
            Map<?, ?> pm = (Map<?, ?>) p;
            if (pm.containsKey("inlineData") || pm.containsKey("inline_data")) continue;
            Object fr = pm.get("functionResponse");
            if (fr instanceof Map) {
                Map<String, Object> frCopy = new LinkedHashMap<>((Map<String, Object>) fr);
                frCopy.remove("parts");
                Map<String, Object> wrap = new LinkedHashMap<>();
                wrap.put("functionResponse", frCopy);
                kept.add(wrap);
                continue;
            }
            kept.add(p);
        }
        if (kept.isEmpty()) {
            Map<String, Object> stub = new LinkedHashMap<>();
            stub.put("text", "[previous screenshot omitted]");
            kept.add(stub);
        }
        return kept;
    }

    public static String buildRequestJson(Session session, int maxOutputTokens, double temp) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (session.systemInstruction != null && !session.systemInstruction.isEmpty()) {
            Map<String, Object> sysPart = new LinkedHashMap<>();
            sysPart.put("text", session.systemInstruction);
            Map<String, Object> sysInst = new LinkedHashMap<>();
            sysInst.put("parts", Collections.singletonList(sysPart));
            payload.put("systemInstruction", sysInst);
        }
        payload.put("contents", trimOldScreenshots(session.contents, 2));
        payload.put("tools", Collections.singletonList(buildComputerUseToolsMap()));
        Map<String, Object> genCfg = new LinkedHashMap<>();
        genCfg.put("temperature", temp);
        genCfg.put("maxOutputTokens", maxOutputTokens);
        payload.put("generationConfig", genCfg);
        return AppState.toJson(payload);
    }

    public static Map<String, Object> inlineJpegPart(String b64) {
        Map<String, Object> inline = new LinkedHashMap<>();
        inline.put("mimeType", "image/jpeg");
        inline.put("data", b64 == null ? "" : b64);
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("inlineData", inline);
        return part;
    }

    public static Map<String, Object> textPart(String text) {
        Map<String, Object> part = new LinkedHashMap<>();
        part.put("text", text == null ? "" : text);
        return part;
    }

    public static void releaseAllHeldKeys(Robot robot, Set<Integer> heldKeyCodes) {
        if (robot == null || heldKeyCodes == null || heldKeyCodes.isEmpty()) return;
        List<Integer> copy = new ArrayList<>(heldKeyCodes);
        heldKeyCodes.clear();
        for (int kc : copy) {
            try { robot.keyRelease(kc); } catch (Throwable ignored) {}
        }
    }

    private static int resolveVkCode(String rawKey) {
        if (rawKey == null) return 0;
        String k = rawKey.trim().toLowerCase(Locale.ROOT);
        switch (k) {
            case "ctrl": case "control": case "control_l": case "control_r": return KeyEvent.VK_CONTROL;
            case "alt": case "alt_l": case "alt_r": case "menu": return KeyEvent.VK_ALT;
            case "shift": case "shift_l": case "shift_r": return KeyEvent.VK_SHIFT;
            case "win": case "windows": case "super": case "super_l": case "meta": case "command": return KeyEvent.VK_WINDOWS;
            case "enter": case "return": return KeyEvent.VK_ENTER;
            case "tab": return KeyEvent.VK_TAB;
            case "esc": case "escape": return KeyEvent.VK_ESCAPE;
            case "space": case " ": return KeyEvent.VK_SPACE;
            case "backspace": case "back_space": return KeyEvent.VK_BACK_SPACE;
            case "delete": case "del": return KeyEvent.VK_DELETE;
            case "up": case "arrow_up": return KeyEvent.VK_UP;
            case "down": case "arrow_down": return KeyEvent.VK_DOWN;
            case "left": case "arrow_left": return KeyEvent.VK_LEFT;
            case "right": case "arrow_right": return KeyEvent.VK_RIGHT;
            case "home": return KeyEvent.VK_HOME;
            case "end": return KeyEvent.VK_END;
            case "page_up": case "pageup": return KeyEvent.VK_PAGE_UP;
            case "page_down": case "pagedown": return KeyEvent.VK_PAGE_DOWN;
            default:
                if (k.length() == 1) return KeyEvent.getExtendedKeyCodeForChar(k.charAt(0));
                if (k.startsWith("f") && k.length() <= 3) {
                    try {
                        int fn = Integer.parseInt(k.substring(1));
                        if (fn >= 1 && fn <= 12) return KeyEvent.VK_F1 + fn - 1;
                    } catch (Exception ignored) {}
                }
                return 0;
        }
    }

    private static String normalizeComboKey(String raw) {
        if (raw == null) return "";
        String k = raw.trim().toLowerCase(Locale.ROOT);
        switch (k) {
            case "control": case "control_l": case "control_r": return "ctrl";
            case "alt_l": case "alt_r": case "menu": return "alt";
            case "shift_l": case "shift_r": return "shift";
            case "windows": case "super": case "super_l": case "command": return "win";
            case "return": return "enter";
            case "back_space": return "backspace";
            case "page_up": return "pageup";
            case "page_down": return "pagedown";
            case "arrow_up": return "up";
            case "arrow_down": return "down";
            case "arrow_left": return "left";
            case "arrow_right": return "right";
            default: return k;
        }
    }

    private static String extractHotkeyCombo(Map<?, ?> args) {
        if (args == null) return "";
        Object raw = args.get("keys");
        if (raw == null) raw = args.get("key");
        if (raw instanceof List) {
            List<String> parts = new ArrayList<>();
            for (Object item : (List<?>) raw) {
                String n = normalizeComboKey(item == null ? "" : item.toString());
                if (!n.isEmpty()) parts.add(n);
            }
            return String.join("+", parts);
        }
        String s = raw == null ? "" : raw.toString().trim();
        if (s.isEmpty()) return "";
        String[] toks = s.split("\\s*\\+\\s*");
        List<String> norm = new ArrayList<>();
        for (String t : toks) {
            String n = normalizeComboKey(t);
            if (!n.isEmpty()) norm.add(n);
        }
        return String.join("+", norm);
    }

    public static int[] groundCuaPoint(Object brain, ScreenMap screenMap, BufferedImage rawCap, Map<?, ?> args,
                                       Rectangle captureBounds, boolean allowSnap, String labelHint) {
        Brain b = brain instanceof Brain ? (Brain) brain : null;
        double nx = args.containsKey("x") ? AppState.num(args.get("x")) : 500.0;
        double ny = args.containsKey("y") ? AppState.num(args.get("y")) : 500.0;
        int[] rawPt = ScreenCoords.normalized999ToLogical(nx, ny, captureBounds);
        int finalX = rawPt[0], finalY = rawPt[1];
        LockSource src = LockSource.NATIVE_VISION;
        if (allowSnap) {
            ScreenMap activeMap = screenMap;
            MagneticSnapper.SnapResult sr = activeMap != null
                    ? MagneticSnapper.snap(activeMap, finalX, finalY)
                    : new MagneticSnapper.SnapResult(false, finalX, finalY, 0, 0, "", LockSource.NATIVE_VISION);
            if (!sr.snapped && rawCap != null) {
                activeMap = UiaOcrBridge.enrichWithOcr(activeMap, rawCap, captureBounds);
                if (activeMap != null) sr = MagneticSnapper.snap(activeMap, finalX, finalY);
            }
            if (sr.snapped) {
                finalX = sr.x;
                finalY = sr.y;
                src = LockSource.MAGNETIC_SNAP;
                if (b != null) {
                    b.log("magnetic-snap -> \"" + sr.label + "\" ("
                            + (sr.dx >= 0 ? "+" : "") + sr.dx + ", "
                            + (sr.dy >= 0 ? "+" : "") + sr.dy + ")");
                }
            }
        }
        return new int[]{finalX, finalY, src == LockSource.MAGNETIC_SNAP ? 1 : 0};
    }

    public static int[] groundCuaPoint(Object brain, ScreenMap screenMap, Map<?, ?> args, Rectangle captureBounds,
                                       boolean allowSnap, String labelHint) {
        return groundCuaPoint(brain, screenMap, null, args, captureBounds, allowSnap, labelHint);
    }

    private static LockSource lockFromFlag(int flag) {
        return flag == 1 ? LockSource.MAGNETIC_SNAP : LockSource.NATIVE_VISION;
    }

    private static boolean checkSafetyConfirmation(Object brain, Map<?, ?> args, String fallbackDesc) throws AppState.CompanionAbort {
        if (!(brain instanceof Brain)) return false;
        Brain b = (Brain) brain;
        boolean reqConfirm = false;
        String explanation = "";
        Object sdObj = args != null ? args.get("safety_decision") : null;
        if (sdObj instanceof Map) {
            Map<?, ?> sd = (Map<?, ?>) sdObj;
            String dec = AppState.sv(sd.get("decision"));
            if ("require_confirmation".equalsIgnoreCase(dec)) {
                reqConfirm = true;
                explanation = AppState.sv(sd.get("explanation"));
            }
        }
        if (!reqConfirm && fallbackDesc != null && !fallbackDesc.isEmpty()) {
            String sens = SensitiveGuard.detectSensitiveReason(fallbackDesc);
            if (sens != null) {
                reqConfirm = true;
                explanation = sens;
            }
        }
        SafetyGate.Verdict sgv = SafetyGate.evaluate("cua", fallbackDesc, "");
        if (sgv.isBlocked()) {
            b.log("SafetyGate blocked: " + sgv.reason);
            throw new AppState.CompanionAbort();
        }
        if (sgv.needsConfirm()) {
            reqConfirm = true;
            if (explanation.isEmpty()) explanation = sgv.reason;
        }
        if (!reqConfirm) return false;
        String msg = explanation.isEmpty() ? "Paused \u2014 confirm sensitive action" : explanation;
        if (b.companion != null) {
            try { b.companion.onConfirmPause(msg); } catch (Throwable ignored) {}
            try { Thread.sleep(40); } catch (InterruptedException ie) { throw new AppState.CompanionAbort(); }
        }
        HumanCursor.pauseForUserYield(b, msg);
        return true;
    }

    @SuppressWarnings("unchecked")
    public static TurnOutcome stepOnce(Object brain, Robot robot, Session session, String userPrompt,
                                       UiaBridge.UiaSnapshot snap, Rectangle captureBounds,
                                       Object initialFrame, boolean isFirstTurn) throws Exception {
        Brain b = (Brain) brain;
        TurnOutcome outcome = new TurnOutcome();
        boolean appendFreshUserMsg = isFirstTurn || session.contents.isEmpty();
        if (!appendFreshUserMsg) {
            Map<String, Object> lastMsg = session.contents.get(session.contents.size() - 1);
            if (!"user".equals(lastMsg.get("role"))) {
                appendFreshUserMsg = true;
            }
        }

        Rectangle activeBounds = appendFreshUserMsg
                ? captureBounds
                : (session.lastCaptureBounds != null ? session.lastCaptureBounds : captureBounds);
        BufferedImage rawCap = !appendFreshUserMsg && session.lastRawCap != null
                ? session.lastRawCap
                : TurboVision.captureScreenRegion(activeBounds);
        TurboVision.EncodedFrame initialEf = initialFrame instanceof TurboVision.EncodedFrame
                ? (TurboVision.EncodedFrame) initialFrame : null;
        FrameData initialFd = initialEf != null ? new FrameData(initialEf.jpegBytes, initialEf.scaledImage) : null;
        FrameData vFrame;
        if (appendFreshUserMsg) {
            if (initialFd != null) {
                vFrame = initialFd;
            } else {
                TurboVision.EncodedFrame ef = TurboVision.prepareVisionFrame(
                        rawCap, activeBounds, null, TurboVision.MAX_VISION_WIDTH, TurboVision.JPEG_QUALITY);
                vFrame = new FrameData(ef.jpegBytes, ef.scaledImage);
            }
        } else {
            vFrame = null;
        }
        if (appendFreshUserMsg && initialFd != null && rawCap == null) {
            rawCap = initialFd.scaledImage;
        }
        ScreenMap screenMap = UiaOcrBridge.buildScreenMap(snap, rawCap, activeBounds);

        if (appendFreshUserMsg) {
            byte[] jpegBytes = vFrame != null ? vFrame.jpegBytes : TurboVision.encodeJpeg(rawCap, 0.72f);
            Map<String, Object> uMsg = new LinkedHashMap<>();
            uMsg.put("role", "user");
            List<Object> uParts = new ArrayList<>();
            uParts.add(textPart(userPrompt));
            uParts.add(inlineJpegPart(Base64.getEncoder().encodeToString(jpegBytes)));
            uMsg.put("parts", uParts);
            session.contents.add(uMsg);
            session.lastCaptureBounds = activeBounds;
            session.lastRawCap = rawCap;
            session.lastPromptSent = userPrompt == null ? "" : userPrompt;
            session.prevWindowTitle = snap != null && snap.title != null ? snap.title : "";
        } else if (userPrompt != null && !userPrompt.isEmpty() && !userPrompt.equals(session.lastPromptSent)) {
            Map<String, Object> lastUserMsg = session.contents.get(session.contents.size() - 1);
            Object pObj = lastUserMsg.get("parts");
            if (pObj instanceof List) {
                ((List<Object>) pObj).add(textPart(userPrompt));
            }
            session.lastPromptSent = userPrompt;
        }

        String reqJson = buildRequestJson(session, 1024, 0.15);
        long tLlm0 = System.nanoTime();
        VisionModelRouter.ApiResult res = VisionModelRouter.postGeminiWithFallback(b, reqJson, 60);
        outcome.llmMs = Math.max(1L, (System.nanoTime() - tLlm0) / 1_000_000L);
        outcome.modelUsed = res.modelUsed;
        session.turns++;

        AppState.JsonBridge jb = AppState.jsonBridge;
        Object parsed = jb != null ? jb.parse(res.body) : null;
        Object rawContentObj = jb != null ? jb.dig(parsed, "candidates", 0, "content") : null;
        if (!(rawContentObj instanceof Map)) {
            outcome.finished = true;
            outcome.text = Brain.extractGeminiText(res.body);
            return outcome;
        }
        Map<String, Object> modelContent = (Map<String, Object>) rawContentObj;
        // Preserve raw model content including thought / thoughtSignature verbatim in history
        session.contents.add(modelContent);

        Object partsObj = modelContent.get("parts");
        List<Map<String, Object>> fnCalls = new ArrayList<>();
        StringBuilder modelText = new StringBuilder();
        if (partsObj instanceof List) {
            for (Object po : (List<?>) partsObj) {
                if (!(po instanceof Map)) continue;
                Map<?, ?> pm = (Map<?, ?>) po;
                Object fc = pm.get("functionCall");
                if (fc instanceof Map) {
                    fnCalls.add((Map<String, Object>) fc);
                } else if (!Boolean.TRUE.equals(pm.get("thought")) && pm.get("text") != null) {
                    modelText.append(pm.get("text").toString());
                }
            }
        }

        if (fnCalls.isEmpty()) {
            outcome.finished = true;
            outcome.text = Brain.cleanSpoken(modelText.toString());
            return outcome;
        }

        long tExec0 = System.nanoTime();
        List<Object> responseParts = new ArrayList<>();
        boolean tookScreenshotOrNav = false;
        List<Boolean> safetyAcks = new ArrayList<>();

        for (int i = 0; i < fnCalls.size(); i++) {
            HumanCursor.checkUserYield(brain);
            Map<String, Object> fc = fnCalls.get(i);
            String fname = AppState.sv(fc.get("name"));
            Map<String, Object> args = fc.get("args") instanceof Map
                    ? (Map<String, Object>) fc.get("args") : Collections.emptyMap();

            String fnLow = fname.toLowerCase(Locale.ROOT).trim();
            String checkText = AppState.sv(args.get("text")) + " " + AppState.sv(args.get("keys"));
            boolean safetyConfirmed = checkSafetyConfirmation(brain, args, checkText);
            safetyAcks.add(safetyConfirmed);

            outcome.actionCount++;
            outcome.executedActions = true;

            switch (fnLow) {
                case "click":
                case "click_at":
                case "left_click":
                case "double_click":
                case "double_click_at":
                case "right_click":
                case "right_click_at":
                case "context_click":
                case "hover":
                case "move":
                case "move_mouse":
                case "mouse_move": {
                    HumanCursor.ClickType ctype = fnLow.contains("double") ? HumanCursor.ClickType.DOUBLE
                            : (fnLow.contains("right") || fnLow.contains("context") ? HumanCursor.ClickType.RIGHT
                            : ((fnLow.contains("hover") || fnLow.contains("move")) ? HumanCursor.ClickType.MOVE_ONLY
                            : HumanCursor.ClickType.LEFT));
                    int[] gpt = groundCuaPoint(b, screenMap, rawCap, args, activeBounds, true, fname);
                    LockSource lockSrc = lockFromFlag(gpt[2]);
                    HumanCursor.MoveResult mv = HumanCursor.moveAndClick(robot, gpt[0], gpt[1], ctype, b::isTaskAborted, lockSrc,
                            (AppState.executionMode == ExecutionMode.DRY_RUN ? "[DRY-RUN] " : "") + fname);
                    b.log("cua " + fname + " -> logical=(" + mv.actualX + "," + mv.actualY + ") | lock=" + lockSrc + " | glide=" + mv.glideMs + "ms");
                    if (ctype != HumanCursor.ClickType.MOVE_ONLY) tookScreenshotOrNav = true;
                    break;
                }
                case "type":
                case "type_text":
                case "type_text_at": {
                    String txt = args.get("text") == null ? "" : args.get("text").toString();
                    boolean pressEnter = Boolean.TRUE.equals(args.get("press_enter"));
                    boolean clearBefore = Boolean.TRUE.equals(args.get("clear_before_typing"));
                    if (args.containsKey("x") && args.containsKey("y")) {
                        int[] gpt = groundCuaPoint(b, screenMap, rawCap, args, activeBounds, true, fname);
                        LockSource lockSrc = lockFromFlag(gpt[2]);
                        HumanCursor.moveAndClick(robot, gpt[0], gpt[1], HumanCursor.ClickType.LEFT, b::isTaskAborted, lockSrc);
                        Thread.sleep(100);
                    }
                    if (clearBefore) {
                        b.actHotkey(robot, "ctrl+a");
                        Thread.sleep(40);
                        b.actPress(robot, "backspace");
                        Thread.sleep(40);
                    }
                    if (!txt.isEmpty()) b.actTypeFast(robot, txt);
                    if (pressEnter) {
                        Thread.sleep(50);
                        b.actPress(robot, "enter");
                        tookScreenshotOrNav = true;
                    }
                    b.log("cua " + fname + " -> \"" + AppState.shortStr(txt) + "\"" + (pressEnter ? " + ENTER" : ""));
                    break;
                }
                case "hotkey":
                case "key_combination": {
                    String combo = extractHotkeyCombo(args);
                    if (!combo.isEmpty()) {
                        if (combo.contains("+")) b.actHotkey(robot, combo);
                        else b.actPress(robot, combo);
                        tookScreenshotOrNav = true;
                        b.log("cua " + fname + " -> " + combo);
                    }
                    break;
                }
                case "key_down": {
                    int kc = resolveVkCode(AppState.sv(args.get("key")));
                    if (kc != 0) {
                        robot.keyPress(kc);
                        session.heldKeyCodes.add(kc);
                        b.log("cua key_down -> " + KeyEvent.getKeyText(kc));
                    }
                    break;
                }
                case "key_up": {
                    int kc = resolveVkCode(AppState.sv(args.get("key")));
                    if (kc != 0) {
                        robot.keyRelease(kc);
                        session.heldKeyCodes.remove(kc);
                        b.log("cua key_up -> " + KeyEvent.getKeyText(kc));
                    }
                    break;
                }
                case "scroll":
                case "scroll_at":
                case "scroll_document": {
                    if (args.containsKey("x") && args.containsKey("y")) {
                        int[] gpt = groundCuaPoint(b, screenMap, rawCap, args, activeBounds, false, fname);
                        HumanCursor.moveAndClick(robot, gpt[0], gpt[1], HumanCursor.ClickType.MOVE_ONLY, b::isTaskAborted);
                    }
                    String dir = AppState.sv(args.get("direction")).toLowerCase(Locale.ROOT);
                    double mag = args.containsKey("magnitude") ? AppState.num(args.get("magnitude"))
                            : (args.containsKey("delta_y") ? Math.abs(AppState.num(args.get("delta_y"))) : 400.0);
                    int notches = Math.max(1, Math.min(18, (int) Math.round(mag / 80.0)));
                    int signed = "up".equals(dir) ? -notches : notches;
                    b.smoothScroll(robot, signed);
                    b.log("cua " + fname + " -> " + dir + " (" + signed + " notches)");
                    break;
                }
                case "drag_and_drop": {
                    int[] startPt = groundCuaPoint(b, screenMap, rawCap, args, activeBounds, true, "drag_start");
                    double dx = args.containsKey("destination_x") ? AppState.num(args.get("destination_x")) : 500.0;
                    double dy = args.containsKey("destination_y") ? AppState.num(args.get("destination_y")) : 500.0;
                    int[] endPt = ScreenCoords.normalized999ToLogical(dx, dy, activeBounds);
                    HumanCursor.moveAndClick(robot, startPt[0], startPt[1], HumanCursor.ClickType.MOVE_ONLY, b::isTaskAborted, lockFromFlag(startPt[2]));
                    robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
                    Thread.sleep(60);
                    HumanCursor.moveAndClick(robot, endPt[0], endPt[1], HumanCursor.ClickType.MOVE_ONLY, b::isTaskAborted);
                    robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
                    tookScreenshotOrNav = true;
                    b.log("cua drag_and_drop (" + startPt[0] + "," + startPt[1] + ") -> (" + endPt[0] + "," + endPt[1] + ")");
                    break;
                }
                case "wait":
                case "wait_5_seconds": {
                    long ms = fnLow.contains("5") ? 5000L : Math.max(100L, Math.min(5000L, (long) AppState.iv(args.get("ms"), 2000)));
                    b.sleepAbortable(ms);
                    b.log("cua wait -> " + ms + "ms");
                    break;
                }
                case "take_screenshot":
                case "screenshot": {
                    tookScreenshotOrNav = false;
                    b.log("cua take_screenshot");
                    break;
                }
                default:
                    b.log("cua " + fname + " executed/acknowledged");
                    break;
            }
        }
        outcome.execMs = Math.max(1L, (System.nanoTime() - tExec0) / 1_000_000L);

        if (tookScreenshotOrNav) {
            AppWaiter.waitAfterClick(b, snap != null && !snap.proc.isEmpty() ? snap.proc : "app", session.prevWindowTitle);
        } else {
            b.sleepAbortable(350);
        }

        UiaBridge.UiaSnapshot afterSnap = UiaBridge.scanActiveWindow();
        String currTitle = (afterSnap != null && afterSnap.title != null && !afterSnap.title.isEmpty())
                ? afterSnap.title : session.prevWindowTitle;
        boolean navDetected = !session.prevWindowTitle.isEmpty() && !currTitle.isEmpty() && !currTitle.equals(session.prevWindowTitle);
        outcome.currWindowTitle = currTitle;
        outcome.navigated = navDetected;
        session.prevWindowTitle = currTitle;

        Rectangle afterBounds = TurboVision.chooseCaptureBounds(
                afterSnap != null ? afterSnap.winBounds : null, AppState.virtualBounds(), session.forceFullScreen);
        long tCap2 = System.nanoTime();
        BufferedImage afterCap = TurboVision.captureScreenRegion(afterBounds);
        TurboVision.EncodedFrame afterEf = TurboVision.prepareVisionFrame(
                afterCap, afterBounds, null, TurboVision.MAX_VISION_WIDTH, TurboVision.JPEG_QUALITY);
        outcome.capMs = Math.max(1L, (System.nanoTime() - tCap2) / 1_000_000L);
        session.lastCaptureBounds = afterBounds;
        session.lastRawCap = afterCap;
        String afterB64 = Base64.getEncoder().encodeToString(afterEf.jpegBytes);

        for (int i = 0; i < fnCalls.size(); i++) {
            Map<String, Object> fcItem = fnCalls.get(i);
            String fname = AppState.sv(fcItem.get("name"));
            String fId = AppState.sv(fcItem.get("id"));
            Map<String, Object> frBody = new LinkedHashMap<>();
            frBody.put("status", "ok");
            frBody.put("window_title", currTitle);
            if (navDetected) frBody.put("navigation_detected", Boolean.TRUE);
            if (Boolean.TRUE.equals(safetyAcks.get(i))) frBody.put("safety_acknowledgement", "true");

            Map<String, Object> fr = new LinkedHashMap<>();
            if (!fId.isEmpty()) fr.put("id", fId);
            fr.put("name", fname);
            fr.put("response", frBody);
            if (i == fnCalls.size() - 1) {
                fr.put("parts", Collections.singletonList(inlineJpegPart(afterB64)));
            }
            Map<String, Object> pWrap = new LinkedHashMap<>();
            pWrap.put("functionResponse", fr);
            responseParts.add(pWrap);
        }
        Map<String, Object> userRespMsg = new LinkedHashMap<>();
        userRespMsg.put("role", "user");
        userRespMsg.put("parts", responseParts);
        session.contents.add(userRespMsg);
        return outcome;
    }

    /** Runs a complete desktop goal via native Gemini computer_use; returns null if Google CUA fails so ScreenAgent can fall back. */
    public static String runGoal(Object brain, String goal) {
        if (!(brain instanceof Brain)) return null;
        Brain b = (Brain) brain;
        if (!b.hasGoogle() || LocalAiKit.isLocalOnly() || VisionModelRouter.isExternalSelected()) {
            return null;
        }
        Robot robot;
        try { robot = new Robot(); } catch (Exception e) { return null; }

        String sys = "You are PROTON Desktop Agent operating Windows cleanly via computer_use.\n"
                + "COMPLETION CHECK FIRST: When the requested target/page/typing is visible and completed on screen (especially after navigation_detected=true), STOP immediately and summarize what was done in 1 concise sentence without extra clicks.";
        Session session = new Session(sys);
        session.forceFullScreen = needsDesktopFullScreen(goal);
        HumanCursor.lastProtonPos = null;
        boolean forceFullScreen = session.forceFullScreen;

        try {
            try {
                String lastApp = b.sLastApp;
                if (lastApp != null && !lastApp.isEmpty()) b.focusIfOpen(lastApp);
            } catch (Throwable ignored) {}
            b.sleepAbortable(150);

            for (int turn = 1; turn <= MAX_CUA_TURNS; turn++) {
                HumanCursor.checkUserYield(b);
                UiaBridge.UiaSnapshot snap = UiaBridge.scanActiveWindow();
                if (snap != null && snap.title != null && snap.title.toLowerCase(Locale.ROOT).contains("proton ai")) {
                    try {
                        String lastApp = b.sLastApp;
                        if (lastApp != null && !lastApp.isEmpty()) {
                            b.focusIfOpen(lastApp);
                            AppWaiter.waitAfterClick(b, lastApp, snap.title);
                            snap = UiaBridge.scanActiveWindow();
                        }
                    } catch (Throwable ignored) {}
                }
                Rectangle captureBounds = TurboVision.chooseCaptureBounds(
                        snap != null ? snap.winBounds : null, AppState.virtualBounds(), forceFullScreen);
                String uiaCompact = snap != null ? snap.toCompactText(50) : "";
                String firstPrompt = "GOAL: " + goal + "\nACTIVE WINDOW: "
                        + (snap != null ? (snap.proc + " \u2014 " + snap.title) : "Desktop")
                        + (uiaCompact.isEmpty() ? "" : ("\nUIA ELEMENTS:\n" + uiaCompact));

                TurnOutcome out = stepOnce(b, robot, session, firstPrompt, snap, captureBounds, null, turn == 1);
                b.log("cua turn " + turn + " (" + out.modelUsed + "): llm=" + out.llmMs + "ms | exec("
                        + out.actionCount + ")=" + out.execMs + "ms | nav=" + out.navigated);

                if (out.finished) {
                    return "done: " + (out.text.isEmpty() ? "All done." : out.text);
                }
            }
            return "done: Completed.";
        } catch (AppState.CompanionAbort ab) {
            return "failed: aborted";
        } catch (Throwable t) {
            b.log("Gemini Computer Use failed -> falling back to hybrid ScreenAgent: "
                    + AppState.shortStr(String.valueOf(t.getMessage())));
            return null;
        } finally {
            releaseAllHeldKeys(robot, session.heldKeyCodes);
            HumanCursor.lastProtonPos = null;
        }
    }
}
