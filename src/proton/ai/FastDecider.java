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
public final class FastDecider {
    private FastDecider() {}

    public static boolean isStepDone(Brain brain, String goal, String prevTitle, String currTitle, String lastAction) {
        String prompt = "Did the last desktop action complete the user's goal?\n"
                + "Goal: " + safe(goal) + "\n"
                + "Prev window: " + safe(prevTitle) + "\n"
                + "Curr window: " + safe(currTitle) + "\n"
                + "Last action: " + safe(lastAction) + "\n"
                + "Reply ONLY one word: YES or NO.";
        String ans = askTiny(brain, prompt);
        return ans.startsWith("YES");
    }

    public static boolean isPlanStale(Brain brain, String goal, String currentScreenSummary) {
        String prompt = "Is the current desktop/screen completely off-track or stale for this goal?\n"
                + "Goal: " + safe(goal) + "\n"
                + "Screen: " + safe(currentScreenSummary) + "\n"
                + "Reply ONLY one word: OK or STALE.";
        String ans = askTiny(brain, prompt);
        return ans.startsWith("STALE");
    }

    public static boolean isActionRisky(Brain brain, String action, String targetLabel, String windowTitle) {
        String prompt = "Does this UI action send/submit external data, delete permanently, pay/checkout, or log in/quit?\n"
                + "Action: " + safe(action) + "\n"
                + "Target: " + safe(targetLabel) + "\n"
                + "Window: " + safe(windowTitle) + "\n"
                + "Reply ONLY one word: SAFE or CONFIRM.";
        String ans = askTiny(brain, prompt);
        return ans.startsWith("CONFIRM");
    }

    private static String safe(String s) {
        if (s == null) return "";
        String t = s.replace('\r', ' ').replace('\n', ' ').trim();
        return t.length() > 160 ? t.substring(0, 160) : t;
    }

    public static String askTiny(Brain brain, String prompt) {
        if (brain == null) return "";
        try {
            String pref = AppState.fastDecisionModel;
            boolean wantLocal = "local".equalsIgnoreCase(pref) || LocalAiKit.isLocalOnly() || !brain.hasGoogle();
            if (!wantLocal && brain.hasGoogle()) {
                String model = pref.isEmpty() ? Brain.GEMINI_FAST : pref;
                String url = Brain.GOOGLE_BASE + "/models/" + Brain.enc(model)
                        + ":generateContent?key=" + Brain.enc(brain.googleKey);
                String body = "{\"contents\":[{\"role\":\"user\",\"parts\":[{\"text\":" + Brain.js(prompt) + "}]}],"
                        + "\"generationConfig\":{\"temperature\":0.0,\"maxOutputTokens\":24,"
                        + "\"thinkingConfig\":{\"thinkingBudget\":0}}}";
                NetKit.HttpRes res = NetKit.postJson(url, body, null, 2500, 4000, false, brain::isTaskAborted);
                if (res.statusCode >= 200 && res.statusCode < 300) {
                    return Brain.extractGeminiText(res.body).trim().toUpperCase(Locale.ROOT);
                }
            }
            if (LocalAiKit.hasUsableServer()) {
                String msgs = "{\"role\":\"user\",\"content\":" + Brain.js(prompt) + "}";
                String out = LocalAiKit.chat(msgs, 24, 0.0, brain::isTaskAborted);
                return out == null ? "" : out.trim().toUpperCase(Locale.ROOT);
            }
            if (brain.hasOpenRouter()) {
                String msgs = "{\"role\":\"user\",\"content\":" + Brain.js(prompt) + "}";
                String out = brain.orComplete(Brain.OR_MODEL, msgs, 24, 0.0, true);
                return out == null ? "" : out.trim().toUpperCase(Locale.ROOT);
            }
        } catch (Throwable ignored) {}
        return "";
    }
}
