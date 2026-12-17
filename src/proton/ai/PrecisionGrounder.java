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
public final class PrecisionGrounder {
    public static final class ClickOutcome {
        public int x, y;
        public String source = "";
        public boolean changed;
        public long glideMs;
        public double[] box2d;
    }

    public static final class UiaMatch {
        public UiaBridge.UiaElement el;
        public double score;
        public List<UiaBridge.UiaElement> topCandidates = new ArrayList<>();
    }

    private static final java.util.regex.Pattern TASKBAR_HINT_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(start|taskbar|task view|system tray|tray|notification|widgets|search bar|wifi|volume|battery|clock|pinned)\\b");

    private static final java.util.regex.Pattern TYPE_BUTTON_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(button|btn|icon)\\b");

    public static String cleanTargetCore(String desc) {
        if (desc == null) return "";
        java.util.regex.Matcher qm = java.util.regex.Pattern.compile("['\"]([^'\"]{2,60})['\"]").matcher(desc);
        if (qm.find()) return UiaScanner.norm(qm.group(1));
        String d = desc.toLowerCase(Locale.ROOT);
        d = d.replaceAll("^(?:click|tap|press|hit|open|select|find)\\s+(?:on\\s+)?(?:the\\s+|a\\s+|an\\s+)?", "");
        d = d.split("\\s+(?:on|in|at|inside|within|from|near|under|above|below|of)\\s+(?:the|a|an|my|this|windows)\\b", 2)[0];
        d = d.replaceAll("\\bwindows\\s+", "");
        d = d.replaceAll("(?:\\s+(?:button|icon|tab|menu|item|option|link|field|tile|card|bar|box|entry))+$", "");
        return UiaScanner.norm(d);
    }

    public static double scoreElement(UiaBridge.UiaElement el, String desc) {
        if (el == null || el.name == null || el.name.trim().isEmpty()) return 0.0;
        String n = UiaScanner.norm(el.name);
        if (n.isEmpty()) return 0.0;
        String qCore = cleanTargetCore(desc);
        String qNorm = UiaScanner.norm(desc);
        String q = qCore.isEmpty() ? qNorm : qCore;
        if (q.isEmpty()) return 0.0;

        double sc = 0.0;
        if (n.equals(q) || n.equals(qNorm)) {
            sc = 0.98;
        } else if (q.length() >= 3 && n.contains(q)) {
            sc = 0.72 + 0.22 * q.length() / (double) n.length();
        } else if (n.length() >= 3 && q.contains(n)) {
            sc = 0.65 + 0.22 * n.length() / (double) q.length();
        } else {
            Set<String> qt = UiaScanner.toks(q);
            Set<String> nt = UiaScanner.toks(n);
            if (!qt.isEmpty() && !nt.isEmpty()) {
                Set<String> inter = new HashSet<>(qt);
                inter.retainAll(nt);
                if (!inter.isEmpty()) {
                    double a = inter.size() / (double) qt.size();
                    double b = inter.size() / (double) nt.size();
                    if (a >= 0.5) sc = 0.34 + 0.34 * a * b + 0.16 * a;
                }
            }
        }
        if (sc <= 0.0) return 0.0;

        String dl = desc.toLowerCase(Locale.ROOT);
        boolean wantsTaskbar = TASKBAR_HINT_RX.matcher(dl).find();
        if (wantsTaskbar && el.isTaskbar) sc += 0.18;
        else if (wantsTaskbar && !el.isTaskbar) sc -= 0.08;
        if (TYPE_BUTTON_RX.matcher(dl).find() && "Button".equalsIgnoreCase(el.type)) sc += 0.04;
        if (dl.contains("tab") && "TabItem".equalsIgnoreCase(el.type)) sc += 0.04;
        if (dl.contains("menu") && "MenuItem".equalsIgnoreCase(el.type)) sc += 0.04;
        return Math.max(0.0, Math.min(1.0, sc));
    }

    /** Matches a target across both Foreground Window [1..N] and Windows Taskbar [T1..TN]. */
    public static UiaMatch matchUia(UiaBridge.UiaSnapshot snap, String desc) {
        UiaMatch res = new UiaMatch();
        if (snap == null || snap.elements.isEmpty()) return res;

        List<UiaBridge.UiaElement> scoredEls = new ArrayList<>();
        Map<UiaBridge.UiaElement, Double> scores = new IdentityHashMap<>();
        for (UiaBridge.UiaElement e : snap.elements) {
            double sc = scoreElement(e, desc);
            if (sc >= 0.35) {
                scoredEls.add(e);
                scores.put(e, sc);
            }
        }
        scoredEls.sort((a, b) -> Double.compare(scores.get(b), scores.get(a)));
        for (int i = 0; i < Math.min(25, scoredEls.size()); i++) {
            res.topCandidates.add(scoredEls.get(i));
        }
        if (scoredEls.isEmpty()) return res;

        UiaBridge.UiaElement best = scoredEls.get(0);
        double bestScore = scores.get(best);
        boolean unambiguous = true;
        if (bestScore < 0.85) {
            unambiguous = false;
        } else {
            for (int i = 1; i < scoredEls.size(); i++) {
                UiaBridge.UiaElement o = scoredEls.get(i);
                double os = scores.get(o);
                if (os < bestScore - 0.06) break;
                if (Math.hypot(o.cx - best.cx, o.cy - best.cy) > 60.0) {
                    unambiguous = false;
                    break;
                }
            }
        }
        if (unambiguous) {
            res.el = best;
            res.score = bestScore;
        }
        return res;
    }

    private static UiaBridge.UiaElement pickUiaCandidateViaTextLlm(Brain brain, UiaBridge.UiaSnapshot snap,
                                                                   String desc, List<UiaBridge.UiaElement> cands) {
        if (brain == null || cands == null || cands.isEmpty()) return null;
        try {
            StringBuilder sb = new StringBuilder();
            for (UiaBridge.UiaElement e : cands) {
                String tg = (e.tag != null && !e.tag.isEmpty()) ? e.tag : String.valueOf(e.id);
                sb.append('[').append(tg).append("] ")
                  .append(e.isTaskbar ? "(Taskbar) " : "")
                  .append(e.type).append(" \"").append(e.name.replace('"', '\'')).append("\" (")
                  .append(e.cx).append(',').append(e.cy).append(")\n");
            }
            String user = "Pick the exact UI element for target: \"" + desc + "\"\n"
                + "Active window: " + (snap != null ? snap.title : "") + "\n\n"
                + "Elements:\n" + sb
                + "\nReply ONLY JSON: {\"id\":\"<tag>\"} (e.g. {\"id\":\"T1\"} or {\"id\":\"3\"}) or {\"id\":\"-1\"} if none fits cleanly.";
            String raw = brain.completeTargets(brain.fastTargets(), "uia-pick", "{\"role\":\"user\",\"content\":" + Brain.js(user) + "}", 140, 0.0);
            String j = Brain.extractJson(raw);
            if (j == null) return null;
            Object parsed = Brain.jparse(j);
            if (!(parsed instanceof Map)) return null;
            String picked = Brain.sv(((Map<?, ?>) parsed).get("id")).replace("[", "").replace("]", "").trim().toUpperCase(Locale.ROOT);
            if (picked.isEmpty() || "-1".equals(picked)) return null;
            for (UiaBridge.UiaElement e : cands) {
                String tg = (e.tag != null && !e.tag.isEmpty()) ? e.tag : String.valueOf(e.id);
                if (tg.equalsIgnoreCase(picked)) return e;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static BufferedImage capturePatch(Robot robot, int cx, int cy, int sizePx) {
        try {
            Rectangle vb = Brain.virtualBounds();
            int s = Math.max(16, sizePx);
            int w = Math.min(s, Math.max(1, vb.width));
            int h = Math.min(s, Math.max(1, vb.height));
            int x0 = Math.max(vb.x, Math.min(vb.x + vb.width - w, cx - w / 2));
            int y0 = Math.max(vb.y, Math.min(vb.y + vb.height - h, cy - h / 2));
            Robot rb = robot != null ? robot : new Robot();
            return rb.createScreenCapture(new Rectangle(x0, y0, w, h));
        } catch (Throwable t) {
            return null;
        }
    }

    public static BufferedImage capturePatch48(Robot robot, int cx, int cy) { return capturePatch(robot, cx, cy, 48); }
    public static BufferedImage capturePatch64(Robot robot, int cx, int cy) { return capturePatch(robot, cx, cy, 64); }

    public static boolean patchChanged(BufferedImage a, BufferedImage b) {
        if (a == null || b == null || a.getWidth() != b.getWidth() || a.getHeight() != b.getHeight()) return true;
        int w = a.getWidth(), h = a.getHeight();
        int diffPx = 0;
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int p1 = a.getRGB(x, y), p2 = b.getRGB(x, y);
                int l1 = (((p1 >> 16) & 255) * 3 + ((p1 >> 8) & 255) * 6 + (p1 & 255)) / 10;
                int l2 = (((p2 >> 16) & 255) * 3 + ((p2 >> 8) & 255) * 6 + (p2 & 255)) / 10;
                if (Math.abs(l1 - l2) > 12) {
                    if (++diffPx > 4) return true;
                }
            }
        }
        return false;
    }

    public static final class VisionPick {
        public UiaBridge.UiaElement uiaEl;
        public double[] box2d;
        public int rx, ry;
        public boolean found;
    }

    public static VisionPick parseVisionPickResponse(String raw, Rectangle captureBounds, UiaBridge.UiaSnapshot snap) {
        VisionPick out = new VisionPick();
        if (raw == null || raw.trim().isEmpty()) return out;
        String j = Brain.extractJson(raw);
        if (j == null) return out;
        Object parsed;
        try { parsed = Brain.jparse(j); } catch (Exception e) { return out; }
        if (!(parsed instanceof Map)) return out;
        Map<?, ?> m = (Map<?, ?>) parsed;
        Object fnd = m.get("found");
        if (fnd instanceof Boolean && !((Boolean) fnd)) return out;

        String idTag = Brain.sv(m.get("id")).replace("[", "").replace("]", "").trim().toUpperCase(Locale.ROOT);
        if (!idTag.isEmpty() && !"-1".equals(idTag)) {
            UiaBridge.UiaElement hit = snap != null ? snap.byTag.get(idTag) : null;
            if (hit == null) hit = UiaBridge.resolveByTagOrId(idTag);
            if (hit != null) {
                out.uiaEl = hit;
                out.rx = hit.cx;
                out.ry = hit.cy;
                out.found = true;
                return out;
            }
        }
        double[] b = ScreenCoords.parseBox2d(m);
        if (b != null) {
            int[] pt = ScreenCoords.box2dToLogical(b[0], b[1], b[2], b[3], captureBounds);
            out.box2d = b;
            out.rx = pt[0];
            out.ry = pt[1];
            out.found = true;
            return out;
        }
        Object xo = m.get("x"), yo = m.get("y");
        if (xo != null && yo != null) {
            try {
                double vx = Brain.num(xo), vy = Brain.num(yo);
                if (vx >= 0 && vx <= 1000 && vy >= 0 && vy <= 1000) {
                    int[] pt = ScreenCoords.normalizedPointToLogical(vx, vy, captureBounds);
                    out.box2d = new double[]{vy, vx, vy, vx};
                    out.rx = pt[0];
                    out.ry = pt[1];
                    out.found = true;
                }
            } catch (Exception ignored) {}
        }
        return out;
    }

    private static VisionPick locateViaVision(Brain brain, String desc, UiaBridge.UiaSnapshot snap,
                                              Rectangle captureBounds, String extraHint, boolean zoomGrid) throws Exception {
        BufferedImage rawCap = TurboVision.captureScreenRegion(captureBounds);
        List<UiaBridge.UiaElement> somEls = (!zoomGrid && snap != null && !snap.elements.isEmpty()) ? snap.elements : null;
        TurboVision.EncodedFrame vFrame = TurboVision.prepareVisionFrame(
            rawCap, captureBounds, somEls, TurboVision.MAX_VISION_WIDTH, TurboVision.JPEG_QUALITY);
        if (zoomGrid && vFrame.scaledImage != null) {
            TurboVision.drawZoomGrid(vFrame.scaledImage);
            vFrame.jpegBytes = TurboVision.encodeJpeg(vFrame.scaledImage, TurboVision.JPEG_QUALITY);
            vFrame.sizeKb = Math.round((vFrame.jpegBytes.length / 1024.0) * 10.0) / 10.0;
        }
        String b64 = Base64.getEncoder().encodeToString(vFrame.jpegBytes);
        String legend = (!zoomGrid && snap != null) ? snap.toCompactText(55) : "";

        String prompt = "You are a precision Windows UI grounder.\n"
            + "Find this UI element: \"" + desc + "\".\n"
            + (extraHint != null && !extraHint.isEmpty() ? extraHint + "\n" : "")
            + (!legend.isEmpty() ? "Labeled badges visible on screen:\n" + legend + "\n" : "")
            + "INSTRUCTIONS:\n"
            + (zoomGrid
                ? "- Return the tight bounding box normalized 0-1000 ([0,0]=top-left, [1000,1000]=bottom-right of this zoomed crop): {\"box_2d\":[ymin,xmin,ymax,xmax]}.\n"
                : "- If a [N] or [TN] badge clearly labels the target, reply ONLY JSON: {\"id\":\"<tag>\"}.\n"
                  + "- Otherwise return its tight bounding box normalized 0-1000 ([0,0]=top-left, [1000,1000]=bottom-right of this image): {\"box_2d\":[ymin,xmin,ymax,xmax]}.\n")
            + "- If truly invisible/absent, reply {\"found\":false}.\n"
            + "- Never output raw screen pixels. Reply ONLY valid JSON.";

        List<Brain.Target> cands = brain.visionCandidates();
        if (LocalAiKit.isLocalOnly() || (LocalAiKit.isHybrid() && cands.isEmpty())) {
            VisionModelRouter.lastVisionUsedExternal = true;
            String raw = LocalAiKit.chatWithImages(prompt, Collections.singletonList("image/jpeg"),
                Collections.singletonList(b64), 350, 0.15, brain::isTaskAborted);
            return parseVisionPickResponse(raw, captureBounds, snap);
        }
        if (cands.isEmpty()) throw new Exception("vision: no models available");
        Exception last = null;
        for (Brain.Target vm : cands) {
            brain.abortCheck();
            try {
                String raw;
                if (vm.google) {
                    String json = ScreenAgent.buildSlidingWindowGoogleJson(prompt, b64, 350, 0.15);
                    String body = brain.googlePostRaw(vm.model, "generateContent", json, 60000);
                    raw = brain.extractGeminiText(body).trim();
                } else {
                    String json = ScreenAgent.buildSlidingWindowOpenAiJson(vm.model, prompt, b64, 350, 0.15, true);
                    String body = brain.orPostJsonWithThinkingFallback("/chat/completions", json, 60000);
                    Object content = Brain.dig(Brain.jparse(body), "choices", 0, "message", "content");
                    raw = content == null ? "" : Brain.cleanComplex(content.toString());
                }
                VisionPick vp = parseVisionPickResponse(raw, captureBounds, snap);
                if (vp.found) {
                    VisionModelRouter.lastVisionUsedExternal = !vm.google;
                    return vp;
                }
            } catch (Exception ex) {
                last = ex;
                if (vm.google) VisionModelRouter.recordFailureIfFallback(brain, vm.model, ex);
            }
        }
        if (!brain.isTaskAborted() && LocalAiKit.isHybrid() && Brain.isHybridFallbackError(last) && LocalAiKit.hasUsableServer()) {
            VisionModelRouter.lastVisionUsedExternal = true;
            String raw = LocalAiKit.chatWithImages(prompt, Collections.singletonList("image/jpeg"),
                Collections.singletonList(b64), 350, 0.15, brain::isTaskAborted);
            return parseVisionPickResponse(raw, captureBounds, snap);
        }
        return new VisionPick();
    }

    public static Rectangle computeZoom480Bounds(Rectangle vb, int cx, int cy) {
        Rectangle r = vb != null ? vb : ScreenCoords.primaryLogicalBounds();
        int w = Math.min(480, Math.max(1, r.width));
        int h = Math.min(480, Math.max(1, r.height));
        int x0 = Math.max(r.x, Math.min(r.x + r.width - w, cx - w / 2));
        int y0 = Math.max(r.y, Math.min(r.y + r.height - h, cy - h / 2));
        return new Rectangle(x0, y0, w, h);
    }

    public static ClickOutcome zoomRegroundAndClick(Brain brain, Robot rb, String desc, int prevX, int prevY,
                                             HumanCursor.ClickType clickType) throws Exception {
        Rectangle vb = Brain.virtualBounds();
        Rectangle zoomBounds = computeZoom480Bounds(vb, prevX, prevY);
        VisionPick retryVp = locateViaVision(brain, desc, null, zoomBounds,
            "The previous click at the center missed. Return the exact box_2d [ymin,xmin,ymax,xmax] of '"
            + desc + "' inside this zoomed crop.", true);
        ClickOutcome res = new ClickOutcome();
        if (!retryVp.found) return res;
        HumanCursor.checkUserYield(brain);
        HumanCursor.MoveResult mv2 = HumanCursor.moveAndClick(
                rb, retryVp.rx, retryVp.ry, clickType, brain::isTaskAborted, LockSource.NATIVE_VISION);
        res.x = mv2.actualX;
        res.y = mv2.actualY;
        res.glideMs = mv2.glideMs;
        res.box2d = retryVp.box2d;
        res.changed = true;
        res.source = "VISION (zoom-retry)";
        String bStr = retryVp.box2d != null
            ? ("[" + Math.round(retryVp.box2d[0]) + "," + Math.round(retryVp.box2d[1]) + "," + Math.round(retryVp.box2d[2]) + "," + Math.round(retryVp.box2d[3]) + "]")
            : "zoom";
        brain.log("click \"" + Brain.shortLabel(desc) + "\" via VISION (480x480 zoom retry) box_2d=" + bStr
            + " -> logical=(" + mv2.actualX + "," + mv2.actualY + ") | glide=" + mv2.glideMs + "ms");
        return res;
    }

    public static ClickOutcome executeFindClick(Brain brain, Robot robot, String desc,
                                         HumanCursor.ClickType clickType, boolean verifyRetry) throws Exception {
        ClickOutcome out = new ClickOutcome();
        if (desc == null || desc.trim().isEmpty()) {
            out.source = "no description";
            return out;
        }
        SensitiveGuard.pauseIfSensitive(brain, desc);
        HumanCursor.checkUserYield(brain);
        Robot rb = robot != null ? robot : new Robot();

        // 1) Instant Dual-Tree UIA Match (~15-120ms): Active Window + Windows Taskbar
        UiaBridge.UiaSnapshot snap = null;
        try { snap = UiaBridge.scanActiveWindow(); } catch (Throwable ignored) {}
        UiaMatch uiaMatch = matchUia(snap, desc);
        UiaBridge.UiaElement matchedEl = uiaMatch.el;
        if (matchedEl == null && !uiaMatch.topCandidates.isEmpty()) {
            matchedEl = pickUiaCandidateViaTextLlm(brain, snap, desc, uiaMatch.topCandidates);
        }

        boolean focusLike = Brain.FOCUSLIKE_RX.matcher(desc).find();
        boolean fullScreen = ScreenAgent.needsFullScreen(desc) || TASKBAR_HINT_RX.matcher(desc).find();
        Rectangle vb = Brain.virtualBounds();

        if (matchedEl != null) {
            out.x = matchedEl.cx;
            out.y = matchedEl.cy;
            out.source = matchedEl.isTaskbar ? "UIA (Taskbar)" : "UIA (Window)";

            boolean checkPatch = verifyRetry && !focusLike && clickType == HumanCursor.ClickType.LEFT;
            BufferedImage patchBefore = checkPatch ? capturePatch64(rb, out.x, out.y) : null;
            int[] hashBefore = checkPatch ? brain.snapThumb(64, 36) : null;

            HumanCursor.MoveResult mv = HumanCursor.moveAndClick(
                rb, out.x, out.y, clickType, brain::isTaskAborted, LockSource.UIA_OCR);
            out.x = mv.actualX;
            out.y = mv.actualY;
            out.glideMs = mv.glideMs;
            brain.log((clickType == HumanCursor.ClickType.MOVE_ONLY ? "move" : "click")
                + " \"" + Brain.shortLabel(desc) + "\" via " + out.source
                + " | phys=(" + matchedEl.physCx + "," + matchedEl.physCy + ") -> logical=("
                + mv.actualX + "," + mv.actualY + ") | glide=" + mv.glideMs + "ms");

            // Cache only valid non-global window elements
            if (!matchedEl.isTaskbar && !ProtonMemory.isDynamicOrGlobalTarget(desc)) {
                try {
                    brain.curFg = (snap != null && snap.winBounds != null) ? new ProtonMemory.Fg() : null;
                    if (brain.curFg != null) {
                        brain.curFg.proc = snap.proc;
                        brain.curFg.title = snap.title;
                        brain.curFg.rect = snap.winBounds;
                    }
                    brain.memKey = brain.resolveMemKey(brain.curFg);
                    brain.learnFromLocate("click", desc, new int[]{out.x, out.y});
                } catch (Throwable ignored) {}
            }

            if (checkPatch) {
                Thread.sleep(350);
                BufferedImage patchAfter = capturePatch64(rb, out.x, out.y);
                int[] hashAfter = brain.snapThumb(64, 36);
                out.changed = patchChanged(patchBefore, patchAfter) || Brain.thumbDiff(hashBefore, hashAfter, 10) > 1;
                if (!out.changed) {
                    ClickOutcome retried = zoomRegroundAndClick(brain, rb, desc, out.x, out.y, clickType);
                    if (retried.glideMs > 0) {
                        out.x = retried.x;
                        out.y = retried.y;
                        out.glideMs = retried.glideMs;
                        out.box2d = retried.box2d;
                        Thread.sleep(350);
                        BufferedImage p2 = capturePatch64(rb, out.x, out.y);
                        int[] h2 = brain.snapThumb(64, 36);
                        out.changed = patchChanged(patchBefore, p2) || Brain.thumbDiff(hashBefore, h2, 10) > 1;
                    }
                }
            } else {
                out.changed = true;
            }
            return out;
        }

        // 2) Normalized 0-1000 SoM Vision Fallback (1280px 0.78f JPEG)
        Rectangle capBounds = TurboVision.chooseCaptureBounds(
            (snap != null ? snap.winBounds : null), vb, fullScreen);
        VisionPick vp = locateViaVision(brain, desc, snap, capBounds, null, false);
        if (!vp.found) {
            throw new Exception("not found: " + desc);
        }

        out.x = vp.rx;
        out.y = vp.ry;
        out.box2d = vp.box2d;
        out.source = vp.uiaEl != null
            ? (vp.uiaEl.isTaskbar ? "UIA (Taskbar)" : "UIA (Window)")
            : "VISION";
        LockSource lockSrc = vp.uiaEl != null
            ? LockSource.UIA_OCR : LockSource.NATIVE_VISION;
        if (vp.uiaEl == null) {
            ScreenMap smap = UiaOcrBridge.buildScreenMap(snap, TurboVision.captureScreenRegion(capBounds), capBounds);
            MagneticSnapper.SnapResult sr = MagneticSnapper.snap(smap, out.x, out.y);
            if (sr.snapped) {
                out.x = sr.x;
                out.y = sr.y;
                lockSrc = sr.lockSource;
                brain.log("magnetic-snap -> \"" + sr.label + "\" ("
                    + (sr.dx >= 0 ? "+" : "") + sr.dx + ", " + (sr.dy >= 0 ? "+" : "") + sr.dy + ")");
            } else if (!brain.hasGoogle() || LocalAiKit.isLocalOnly()
                    || VisionModelRouter.isExternalSelected() || VisionModelRouter.lastVisionUsedExternal) {
                int[] sn = SniperZoom.refinePoint(brain, desc, out.x, out.y);
                out.x = sn[0];
                out.y = sn[1];
            }
        }

        boolean checkPatch = verifyRetry && !focusLike && clickType == HumanCursor.ClickType.LEFT;
        BufferedImage patchBefore = checkPatch ? capturePatch64(rb, out.x, out.y) : null;
        int[] hashBefore = checkPatch ? brain.snapThumb(64, 36) : null;

        HumanCursor.checkUserYield(brain);
        HumanCursor.MoveResult mv = HumanCursor.moveAndClick(rb, out.x, out.y, clickType, brain::isTaskAborted, lockSrc);
        out.x = mv.actualX;
        out.y = mv.actualY;
        out.glideMs = mv.glideMs;

        if (vp.uiaEl != null) {
            brain.log("click \"" + Brain.shortLabel(desc) + "\" via " + out.source
                + " | phys=(" + vp.uiaEl.physCx + "," + vp.uiaEl.physCy + ") -> logical=("
                + mv.actualX + "," + mv.actualY + ") | glide=" + mv.glideMs + "ms");
        } else {
            String bStr = vp.box2d != null
                ? ("[" + Math.round(vp.box2d[0]) + "," + Math.round(vp.box2d[1]) + "," + Math.round(vp.box2d[2]) + "," + Math.round(vp.box2d[3]) + "]")
                : "[0,0,0,0]";
            brain.log("click \"" + Brain.shortLabel(desc) + "\" via VISION box_2d=" + bStr
                + " -> logical=(" + mv.actualX + "," + mv.actualY + ") | glide=" + mv.glideMs + "ms");
        }

        // 3) Automatic 2x Zoomed Re-Grounding (480x480 native crop with grid) on miss
        if (checkPatch) {
            Thread.sleep(350);
            BufferedImage patchAfter = capturePatch64(rb, out.x, out.y);
            int[] hashAfter = brain.snapThumb(64, 36);
            out.changed = patchChanged(patchBefore, patchAfter) || Brain.thumbDiff(hashBefore, hashAfter, 10) > 1;
            if (!out.changed) {
                ClickOutcome retried = zoomRegroundAndClick(brain, rb, desc, out.x, out.y, clickType);
                if (retried.glideMs > 0) {
                    out.x = retried.x;
                    out.y = retried.y;
                    out.glideMs = retried.glideMs;
                    out.box2d = retried.box2d;
                    Thread.sleep(350);
                    BufferedImage p2 = capturePatch64(rb, out.x, out.y);
                    int[] h2 = brain.snapThumb(64, 36);
                    out.changed = patchChanged(patchBefore, p2) || Brain.thumbDiff(hashBefore, h2, 10) > 1;
                }
            }
        } else {
            out.changed = true;
        }
        return out;
    }
}
