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
public final class LocalAiKit {
    public static final String MODE_CLOUD  = "cloud";
    public static final String MODE_HYBRID = "hybrid";
    public static final String MODE_LOCAL  = "local";

    public static final String PROV_AUTO     = "auto";
    public static final String PROV_OLLAMA   = "ollama";
    public static final String PROV_LMSTUDIO = "lmstudio";
    public static final String PROV_CUSTOM   = "custom";

    public static final String[] MODE_KEYS   = {MODE_CLOUD, MODE_HYBRID, MODE_LOCAL};
    public static final String[] MODE_LABELS = {"Cloud Only", "Hybrid (Auto-Fallback)", "Local Offline"};

    public static final String[] PROV_KEYS   = {PROV_AUTO, PROV_OLLAMA, PROV_LMSTUDIO, PROV_CUSTOM};
    public static final String[] PROV_LABELS = {"Auto-Detect", "Ollama (11434)", "LM Studio (1234)", "Custom URL"};

    public static volatile String ollamaUrl   = "http://localhost:11434";
    public static volatile String lmStudioUrl = "http://localhost:1234";

    public static volatile String aiMode        = MODE_HYBRID;
    public static volatile String localProvider = PROV_AUTO;
    public static volatile String localModel    = "";
    public static volatile String localBaseUrl  = "";

    public static volatile boolean fallbackActive = false;
    public static volatile boolean scanning       = false;
    public static volatile String  lastProbeError = "";

    private static final Object STATE_LOCK = new Object();
    private static volatile Runnable stateListener;

    public static final class DetectResult {
        public final boolean connected;
        public final String activeProvider; // "ollama", "lmstudio", "custom", or ""
        public final String activeEndpoint;
        public final List<String> models;
        public final String error;

        public DetectResult(boolean connected, String activeProvider, String activeEndpoint,
                     List<String> models, String error) {
            this.connected = connected;
            this.activeProvider = activeProvider == null ? "" : activeProvider;
            this.activeEndpoint = activeEndpoint == null ? "" : activeEndpoint;
            this.models = models == null ? Collections.emptyList()
                    : Collections.unmodifiableList(new ArrayList<>(models));
            this.error = error == null ? "" : error;
        }
    }

    public static volatile DetectResult lastDetect =
            new DetectResult(false, "", "", Collections.emptyList(), "Not checked");

    public static final class LocalChatException extends Exception {
        private static final long serialVersionUID = 1L;
        public final int status;
        public final boolean visionUnsupported;

        public LocalChatException(int status, boolean visionUnsupported, String msg) {
            super(msg);
            this.status = status;
            this.visionUnsupported = visionUnsupported;
        }
    }

    private LocalAiKit() {}

    public static void setStateListener(Runnable r) { stateListener = r; }

    private static void notifyStateChanged() {
        Runnable r = stateListener;
        if (r != null) {
            try { r.run(); } catch (Throwable ignored) {}
        }
    }

    public static void loadPrefs() {
        String m = Prefs.getString("ai.mode", MODE_HYBRID).trim().toLowerCase(Locale.ROOT);
        aiMode = (MODE_CLOUD.equals(m) || MODE_HYBRID.equals(m) || MODE_LOCAL.equals(m)) ? m : MODE_HYBRID;
        String p = Prefs.getString("ai.local.provider", PROV_AUTO).trim().toLowerCase(Locale.ROOT);
        localProvider = (PROV_AUTO.equals(p) || PROV_OLLAMA.equals(p)
                || PROV_LMSTUDIO.equals(p) || PROV_CUSTOM.equals(p)) ? p : PROV_AUTO;
        localModel = Prefs.getString("ai.local.model", "").trim();
        localBaseUrl = Prefs.getString("ai.local.url", "").trim();
        if (!MODE_HYBRID.equals(aiMode)) fallbackActive = false;
    }

    public static void setAiMode(String mode) {
        String m = mode == null ? MODE_HYBRID : mode.trim().toLowerCase(Locale.ROOT);
        if (!MODE_CLOUD.equals(m) && !MODE_HYBRID.equals(m) && !MODE_LOCAL.equals(m)) m = MODE_HYBRID;
        aiMode = m;
        if (!MODE_HYBRID.equals(m)) fallbackActive = false;
        Prefs.setString("ai.mode", m);
        notifyStateChanged();
    }

    public static void setLocalProvider(String provider) {
        String p = provider == null ? PROV_AUTO : provider.trim().toLowerCase(Locale.ROOT);
        if (!PROV_AUTO.equals(p) && !PROV_OLLAMA.equals(p)
                && !PROV_LMSTUDIO.equals(p) && !PROV_CUSTOM.equals(p)) p = PROV_AUTO;
        localProvider = p;
        Prefs.setString("ai.local.provider", p);
        notifyStateChanged();
    }

    public static void setLocalModel(String model) {
        localModel = model == null ? "" : model.trim();
        Prefs.setString("ai.local.model", localModel);
        notifyStateChanged();
    }

    public static void setLocalBaseUrl(String url) {
        localBaseUrl = url == null ? "" : url.trim();
        Prefs.setString("ai.local.url", localBaseUrl);
        notifyStateChanged();
    }

    public static void setFallbackActive(boolean active) {
        boolean next = active && MODE_HYBRID.equals(aiMode);
        if (fallbackActive != next) {
            fallbackActive = next;
            notifyStateChanged();
        }
    }

    public static boolean isCloudOnly() { return MODE_CLOUD.equals(aiMode); }
    public static boolean isHybrid()    { return MODE_HYBRID.equals(aiMode); }
    public static boolean isLocalOnly() { return MODE_LOCAL.equals(aiMode); }
    public static boolean isLocalBadgeActive() { return isLocalOnly() || fallbackActive; }

    public static int modeIndex() {
        for (int i = 0; i < MODE_KEYS.length; i++) if (MODE_KEYS[i].equals(aiMode)) return i;
        return 1;
    }

    public static int providerIndex() {
        for (int i = 0; i < PROV_KEYS.length; i++) if (PROV_KEYS[i].equals(localProvider)) return i;
        return 0;
    }

    public static String modeLabel() { return MODE_LABELS[modeIndex()]; }

    public static String providerDisplayName(String prov) {
        if (PROV_OLLAMA.equals(prov)) return "Ollama";
        if (PROV_LMSTUDIO.equals(prov)) return "LM Studio";
        if (PROV_CUSTOM.equals(prov)) return "Custom AI";
        return "Local AI";
    }

    public static String cleanBaseUrl(String raw) {
        if (raw == null) return "";
        String u = raw.trim();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (u.endsWith("/v1")) u = u.substring(0, u.length() - 3);
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (!u.isEmpty() && !u.startsWith("http://") && !u.startsWith("https://")) {
            u = "http://" + u;
        }
        return u;
    }

    public static String effectiveModel(DetectResult dr) {
        List<String> ms = dr == null ? Collections.emptyList() : dr.models;
        String sel = localModel == null ? "" : localModel.trim();
        if (!sel.isEmpty()) {
            if (ms.isEmpty() || ms.contains(sel)) return sel;
        }
        return ms.isEmpty() ? "" : ms.get(0);
    }

    public static boolean hasUsableServer() {
        DetectResult dr = lastDetect;
        if (dr != null && dr.connected && !dr.models.isEmpty()) return true;
        dr = detect();
        return dr.connected && !dr.models.isEmpty();
    }

    public static DetectResult detect() {
        synchronized (STATE_LOCK) {
            scanning = true;
            try {
                String pref = localProvider;
                DetectResult res = null;
                if (PROV_OLLAMA.equals(pref)) {
                    res = probeOllama(cleanBaseUrl(ollamaUrl));
                } else if (PROV_LMSTUDIO.equals(pref)) {
                    res = probeOpenAi(PROV_LMSTUDIO, cleanBaseUrl(lmStudioUrl));
                } else if (PROV_CUSTOM.equals(pref)) {
                    String cu = cleanBaseUrl(localBaseUrl);
                    res = cu.isEmpty()
                            ? new DetectResult(false, PROV_CUSTOM, "", Collections.emptyList(), "Enter custom URL")
                            : probeOpenAi(PROV_CUSTOM, cu);
                } else {
                    DetectResult ol = probeOllama(cleanBaseUrl(ollamaUrl));
                    if (ol.connected && !ol.models.isEmpty()) {
                        res = ol;
                    } else {
                        DetectResult lm = probeOpenAi(PROV_LMSTUDIO, cleanBaseUrl(lmStudioUrl));
                        if (lm.connected && !lm.models.isEmpty()) {
                            res = lm;
                        } else {
                            String cu = cleanBaseUrl(localBaseUrl);
                            DetectResult cs = cu.isEmpty() ? null : probeOpenAi(PROV_CUSTOM, cu);
                            if (cs != null && cs.connected && !cs.models.isEmpty()) {
                                res = cs;
                            } else if (ol.connected) {
                                res = ol;
                            } else if (lm.connected) {
                                res = lm;
                            } else if (cs != null && cs.connected) {
                                res = cs;
                            } else {
                                res = new DetectResult(false, "", "", Collections.emptyList(), "Not running");
                            }
                        }
                    }
                }
                lastDetect = res;
                if (res.connected && !res.models.isEmpty()) {
                    String cur = localModel == null ? "" : localModel.trim();
                    if (cur.isEmpty() || !res.models.contains(cur)) {
                        localModel = res.models.get(0);
                        Prefs.setString("ai.local.model", localModel);
                    }
                }
                return res;
            } finally {
                scanning = false;
                notifyStateChanged();
            }
        }
    }

    public static void detectAsync(Runnable onDone) {
        Thread t = new Thread(() -> {
            detect();
            if (onDone != null) {
                try { onDone.run(); } catch (Throwable ignored) {}
            }
        }, "proton-localai-detect");
        t.setDaemon(true);
        t.start();
    }

    private static String probeGet(String url) throws Exception {
        NetKit.HttpRes resp = NetKit.get(
                url,
                Collections.singletonMap("Accept", "application/json"),
                700, 700, false, true, null);
        if (resp.statusCode < 200 || resp.statusCode >= 300) {
            throw new IOException("HTTP " + resp.statusCode);
        }
        return resp.body;
    }

    private static DetectResult probeOllama(String baseUrl) {
        if (baseUrl == null || baseUrl.isEmpty()) {
            return new DetectResult(false, PROV_OLLAMA, "", Collections.emptyList(), "Invalid URL");
        }
        try {
            String body = probeGet(baseUrl + "/api/tags");
            List<String> models = extractModelNames(body, "models", "name");
            lastProbeError = "";
            return new DetectResult(true, PROV_OLLAMA, baseUrl, models, "");
        } catch (Throwable t) {
            lastProbeError = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
            return new DetectResult(false, PROV_OLLAMA, baseUrl, Collections.emptyList(), "Not running");
        }
    }

    private static DetectResult probeOpenAi(String providerKey, String baseUrl) {
        if (baseUrl == null || baseUrl.isEmpty()) {
            return new DetectResult(false, providerKey, "", Collections.emptyList(), "Invalid URL");
        }
        try {
            String body = probeGet(baseUrl + "/v1/models");
            List<String> models = extractModelNames(body, "data", "id");
            if (models.isEmpty()) {
                models = extractModelNames(body, "models", "name");
            }
            lastProbeError = "";
            return new DetectResult(true, providerKey, baseUrl, models, "");
        } catch (Throwable t) {
            lastProbeError = t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage());
            return new DetectResult(false, providerKey, baseUrl, Collections.emptyList(), "Not running");
        }
    }

    private static List<String> extractModelNames(String json, String arrayKey, String itemKey) {
        List<String> out = new ArrayList<>();
        if (json == null || json.trim().isEmpty()) return out;
        try {
            Object root = Brain.jparse(json);
            Object arr = Brain.dig(root, arrayKey);
            if (arr instanceof List) {
                for (Object item : (List<?>) arr) {
                    if (item instanceof Map) {
                        Object val = ((Map<?, ?>) item).get(itemKey);
                        if (val == null && !"name".equals(itemKey)) val = ((Map<?, ?>) item).get("name");
                        if (val == null && !"id".equals(itemKey)) val = ((Map<?, ?>) item).get("id");
                        if (val != null) {
                            String name = val.toString().trim();
                            if (!name.isEmpty() && !out.contains(name)) out.add(name);
                        }
                    } else if (item instanceof String) {
                        String name = ((String) item).trim();
                        if (!name.isEmpty() && !out.contains(name)) out.add(name);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    public static String chat(String msgsJson, int maxTokens, double temp, BooleanSupplier abortCheck) throws Exception {
        return sendChat(msgsJson, maxTokens, temp, false, abortCheck);
    }

    public static String chatWithImages(String prompt, List<String> mimeTypes, List<String> base64Images,
                                 int maxTokens, double temp, BooleanSupplier abortCheck) throws Exception {
        StringBuilder items = new StringBuilder();
        items.append("{\"type\":\"text\",\"text\":").append(Brain.js(prompt == null ? "" : prompt)).append("}");
        int count = Math.min(mimeTypes == null ? 0 : mimeTypes.size(), base64Images == null ? 0 : base64Images.size());
        for (int i = 0; i < count; i++) {
            String mime = (mimeTypes.get(i) == null || mimeTypes.get(i).isEmpty()) ? "image/png" : mimeTypes.get(i);
            String uri = "data:" + mime + ";base64," + base64Images.get(i);
            items.append(",{\"type\":\"image_url\",\"image_url\":{\"url\":").append(Brain.js(uri)).append("}}");
        }
        String msgsJson = "{\"role\":\"user\",\"content\":[" + items + "]}";
        return sendChat(msgsJson, maxTokens, temp, true, abortCheck);
    }

    private static String sendChat(String msgsJson, int maxTokens, double temp,
                                   boolean hasImages, BooleanSupplier abortCheck) throws Exception {
        if (abortCheck != null && abortCheck.getAsBoolean()) {
            throw new CancellationException("Cancelled by user");
        }
        DetectResult dr = lastDetect;
        if (dr == null || !dr.connected || dr.models.isEmpty()) {
            dr = detect();
        }
        if (!dr.connected || dr.activeEndpoint.isEmpty()) {
            throw new IOException("No local AI server detected. Start Ollama (port 11434) or LM Studio (port 1234).");
        }
        String model = effectiveModel(dr);
        if (model.isEmpty()) {
            throw new IOException(providerDisplayName(dr.activeProvider)
                    + " is connected, but no models are installed. Try: ollama pull qwen2.5:1.5b");
        }

        String url = dr.activeEndpoint + "/v1/chat/completions";
        int toks = maxTokens > 0 ? Math.min(maxTokens, 8192) : 2048;
        String payload = "{\"model\":" + Brain.js(model)
                + ",\"messages\":[" + msgsJson + "]"
                + ",\"temperature\":" + temp
                + ",\"max_tokens\":" + toks
                + ",\"stream\":false}";

        NetKit.HttpRes resp = NetKit.postJson(
                url, payload, null, 10_000, 120_000, true, abortCheck);
        int code = resp.statusCode;
        String body = resp.body;
        if (code >= 400) {
            String low = body.toLowerCase(Locale.ROOT);
            boolean visionReject = hasImages && (code == 400 || code == 415 || code == 422
                    || low.contains("vision") || low.contains("image")
                    || low.contains("multimodal") || low.contains("mmproj")
                    || low.contains("not support"));
            if (visionReject) {
                throw new LocalChatException(code, true,
                        "The selected local model (" + model + ") appears to be text-only and rejected image input. "
                        + "Switch to a vision-capable local model such as llava or qwen2.5vl in Settings.");
            }
            throw new LocalChatException(code, false,
                    providerDisplayName(dr.activeProvider) + " error HTTP " + code + ": " + Brain.shortStr(body));
        }

        String text = extractChatText(body);
        if (text.trim().isEmpty()) {
            throw new IOException(providerDisplayName(dr.activeProvider) + " returned an empty reply.");
        }
        System.out.println("[proton] local ai (" + providerDisplayName(dr.activeProvider)
                + " / " + model + "): " + Brain.shortStr(text));
        return text;
    }

    private static String extractChatText(String body) {
        if (body == null || body.trim().isEmpty()) return "";
        try {
            Object root = Brain.jparse(body);
            Object content = Brain.dig(root, "choices", 0, "message", "content");
            if (content != null && !content.toString().trim().isEmpty()) {
                return content.toString();
            }
            Object msgText = Brain.dig(root, "message", "content");
            if (msgText != null && !msgText.toString().trim().isEmpty()) {
                return msgText.toString();
            }
            Object ollamaResp = Brain.dig(root, "response");
            if (ollamaResp != null && !ollamaResp.toString().trim().isEmpty()) {
                return ollamaResp.toString();
            }
        } catch (Throwable ignored) {}
        return "";
    }
}
