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
public final class VisionModelRouter {
    public static final String MODEL_HYDROGEN   = "gemini-4-hydrogen";
    public static final String MODEL_NEON       = "gemini-4-neon";
    public static final String MODEL_CARBON     = "gemini-4-carbon";
    public static final String MODEL_FLASH38    = "gemini-3.8-flash";
    public static final String MODEL_FLASHLITE  = "gemini-3.5-flash-lite";
    public static final String MODEL_EXTERNAL   = "external";

    public static final String[] MODEL_KEYS = {
        MODEL_HYDROGEN, MODEL_NEON, MODEL_CARBON, MODEL_FLASH38, MODEL_FLASHLITE, MODEL_EXTERNAL
    };
    public static final String[] MODEL_LABELS = {
        "gemini-4-hydrogen (Recommended)",
        "gemini-4-neon (Pro Paid)",
        "gemini-4-carbon (Pro Paid)",
        "gemini-3.8-flash (Fast Backup)",
        "gemini-3.5-flash-lite (Ultra-Fast)",
        "OpenRouter / Local VLM (Fallback)"
    };

    public static final long PAID_COOLDOWN_MS = 10L * 60L * 1000L; // 10-minute cooldown after 400/403/404/429
    public static final long TRANSIENT_COOLDOWN_MS = 60L * 1000L;  // 60-second cooldown on 429/503 cascade
    public static final java.util.concurrent.ConcurrentHashMap<String, Long> paidCooldownUntil =
            new java.util.concurrent.ConcurrentHashMap<>();
    public static final java.util.concurrent.ConcurrentHashMap<String, Long> transientCooldownUntil =
            new java.util.concurrent.ConcurrentHashMap<>();
    public static volatile String selectedModelKey = loadSelectedModelKey();
    public static volatile String googleApiBase = Brain.GOOGLE_BASE;
    public static volatile boolean lastVisionUsedExternal = false;

    public static final class ApiResult {
        public final String modelUsed;
        public final String body;
        public final int httpStatus;
        public ApiResult(String modelUsed, String body, int httpStatus) {
            this.modelUsed = modelUsed;
            this.body = body;
            this.httpStatus = httpStatus;
        }
    }

    public static String loadSelectedModelKey() {
        try {
            String v = Prefs.getString("vision.model", MODEL_HYDROGEN);
            if (v != null) {
                String k = v.trim();
                for (String allowed : MODEL_KEYS) if (allowed.equals(k)) return k;
            }
        } catch (Throwable ignored) {}
        return MODEL_HYDROGEN;
    }

    public static void setSelectedModelKey(String key) {
        String chosen = MODEL_HYDROGEN;
        if (key != null) {
            String k = key.trim();
            for (String allowed : MODEL_KEYS) if (allowed.equals(k)) { chosen = k; break; }
        }
        selectedModelKey = chosen;
        try { Prefs.setString("vision.model", chosen); } catch (Throwable ignored) {}
    }

    public static int selectedIndex() {
        String cur = selectedModelKey;
        for (int i = 0; i < MODEL_KEYS.length; i++) {
            if (MODEL_KEYS[i].equals(cur)) return i;
        }
        return 0;
    }

    public static boolean isExternalSelected() { return MODEL_EXTERNAL.equals(selectedModelKey); }
    public static boolean isPaidModel(String model) { return MODEL_NEON.equals(model) || MODEL_CARBON.equals(model); }
    public static boolean shouldTriggerFallbackStatus(int code) {
        return code == 400 || code == 403 || code == 404 || code == 429 || code == 503;
    }

    public static boolean isInCooldown(String model) {
        if (model == null) return false;
        long now = System.currentTimeMillis();
        Long until = paidCooldownUntil.get(model);
        if (until != null) {
            if (until > now) return true;
            paidCooldownUntil.remove(model);
        }
        Long tr = transientCooldownUntil.get(model);
        if (tr != null) {
            if (tr > now) return true;
            transientCooldownUntil.remove(model);
        }
        return false;
    }

    public static void clearCooldownsForTest() {
        paidCooldownUntil.clear();
        transientCooldownUntil.clear();
    }

    public static void recordGoogleFailure(Brain brain, String model, int code, String nextModel) {
        if (model == null || !shouldTriggerFallbackStatus(code)) return;
        if (isPaidModel(model)) {
            paidCooldownUntil.put(model, System.currentTimeMillis() + PAID_COOLDOWN_MS);
            if (brain != null) brain.log("vision fallback: " + model + " -> " + MODEL_HYDROGEN + " (HTTP " + code + ")");
        } else {
            if (code == 429 || code == 503) {
                transientCooldownUntil.put(model, System.currentTimeMillis() + TRANSIENT_COOLDOWN_MS);
            }
            if (brain != null) {
                String nextM = (nextModel != null && !nextModel.isEmpty()) ? nextModel : "OpenRouter/Local VLM";
                brain.log("vision cascade: " + model + " -> " + nextM + " (HTTP " + code + ")");
            }
        }
    }

    public static void recordFailureIfFallback(Brain brain, String model, Throwable ex) {
        if (ex instanceof Brain.ApiException) {
            recordGoogleFailure(brain, model, ((Brain.ApiException) ex).status, "");
        }
    }

    public static String effectiveGoogleVisionModel() {
        String sel = selectedModelKey;
        if (MODEL_EXTERNAL.equals(sel)) return "";
        if (isPaidModel(sel) && isInCooldown(sel)) return MODEL_HYDROGEN;
        return sel == null || sel.isEmpty() ? MODEL_HYDROGEN : sel;
    }

    public static List<String> googleVisionCascade() {
        List<String> out = new ArrayList<>();
        String eff = effectiveGoogleVisionModel();
        if (eff.isEmpty()) return out;
        if (!isInCooldown(eff)) out.add(eff);
        if ((isPaidModel(eff) || out.isEmpty()) && !out.contains(MODEL_HYDROGEN) && !isInCooldown(MODEL_HYDROGEN)) {
            out.add(MODEL_HYDROGEN);
        }
        if (!out.contains(MODEL_FLASH38) && !isInCooldown(MODEL_FLASH38)) out.add(MODEL_FLASH38);
        if (!out.contains(MODEL_FLASHLITE) && !isInCooldown(MODEL_FLASHLITE)) out.add(MODEL_FLASHLITE);
        return out;
    }

    public static ApiResult postGeminiWithFallback(Brain brain, String payloadJson, int readTimeoutSec) throws Exception {
        if (brain == null || !brain.hasGoogle()) throw new Exception("No Google API key configured.");
        List<String> cascade = googleVisionCascade();
        if (cascade.isEmpty()) throw new Exception("External vision model selected.");
        String base = (googleApiBase == null || googleApiBase.trim().isEmpty())
                ? Brain.GOOGLE_BASE : googleApiBase.replaceAll("/+$", "");
        Exception lastEx = null;

        for (int i = 0; i < cascade.size(); i++) {
            String model = cascade.get(i);
            if (isPaidModel(model) && isInCooldown(model)) continue;
            brain.abortCheck();

            String url = base + "/models/" + Brain.enc(model) + ":generateContent?key=" + Brain.enc(brain.googleKey);
            int readMs = Math.max(10, readTimeoutSec) * 1000;
            NetKit.HttpRes resp = NetKit.postJson(
                    url, payloadJson, null, 15_000, readMs, false, () -> brain.isAborted());
            int code = resp.statusCode;
            String body = resp.body;

            if (code >= 200 && code < 300) {
                return new ApiResult(model, body, code);
            }
            lastEx = new Brain.ApiException("google:" + model, code, body);
            if (shouldTriggerFallbackStatus(code)) {
                String nextM = (i + 1 < cascade.size()) ? cascade.get(i + 1) : "OpenRouter/Local VLM";
                recordGoogleFailure(brain, model, code, nextM);
                continue;
            }
            throw lastEx;
        }
        throw lastEx != null ? lastEx : new Exception("All Google vision models failed.");
    }

    /** Used by MissionPlanner so selecting gemini-4-neon / gemini-4-carbon also auto-falls back to gemini-4-hydrogen cleanly. */
    public static String completePlanningWithFallback(Brain brain, String msgsJson, int maxTokens, double temp) {
        if (brain == null || !brain.hasGoogle() || LocalAiKit.isLocalOnly() || isExternalSelected()) return null;
        String sel = selectedModelKey;
        if (!isPaidModel(sel) && !MODEL_HYDROGEN.equals(sel)) return null;
        try {
            String body = Brain.toGeminiBody(msgsJson, maxTokens, temp, false, null);
            ApiResult res = postGeminiWithFallback(brain, body, 60);
            String txt = Brain.extractGeminiText(res.body);
            if (txt != null && !txt.trim().isEmpty()) {
                brain.lastCallUsedLocal = false;
                brain.markLocalBadge(false);
                return txt;
            }
        } catch (Throwable t) {
            brain.log("mission-plan Google fallback -> deepTargets: " + Brain.shortStr(String.valueOf(t.getMessage())));
        }
        return null;
    }
}
