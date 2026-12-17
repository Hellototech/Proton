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
public final class SensitiveGuard {
    private static final java.util.regex.Pattern SENSITIVE_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(password|passcode|otp|one[-\\s]?time code|2fa|two[-\\s]?factor|verification code|sign in|log in|login|captcha|verify you are human|i'm not a robot|verify human|credit card|debit card|cvv|card number|bank account|banking|upi|netbanking|net banking|pay now|checkout|place order|buy now|confirm purchase|submit payment|delete account|delete forever|permanently delete|empty recycle bin|format drive)\\b");
    private static final java.util.regex.Pattern SENSITIVE_PAGE_RX = java.util.regex.Pattern.compile(
        "(?i)\\b(captcha|verify you are human|i'm not a robot|two[-\\s]?step verification|enter verification code|one[-\\s]?time password|enter otp|sign in|log in|enter password|credit or debit card|select a payment method|netbanking|upi id|pay now|place your order|place order)\\b");

    public static String detectSensitiveReason(String text) {
        if (text == null || text.trim().isEmpty()) return null;
        java.util.regex.Matcher m = SENSITIVE_RX.matcher(text);
        if (!m.find()) return null;
        return "Paused \u2014 confirm sensitive step (" + m.group(1).trim() + ")";
    }

    public static String detectSensitiveScreen(String winTitle, UiaBridge.UiaSnapshot snap) {
        StringBuilder combined = new StringBuilder();
        if (winTitle != null) combined.append(winTitle).append(' ');
        if (snap != null && snap.elements != null) {
            int limit = Math.min(35, snap.elements.size());
            for (int i = 0; i < limit; i++) {
                String n = snap.elements.get(i).name;
                if (n != null && !n.isEmpty()) combined.append(n).append(' ');
            }
        }
        java.util.regex.Matcher m = SENSITIVE_PAGE_RX.matcher(combined.toString());
        if (!m.find()) return null;
        return "Paused \u2014 manual step required (" + m.group(1).trim() + ")";
    }

    public static void pauseIfSensitive(Brain brain, String contextText) throws CompanionAbort {
        if (brain == null) return;
        String reason = detectSensitiveReason(contextText);
        if (reason == null) return;
        HumanCursor.pauseForUserYield(brain, reason);
    }
}
