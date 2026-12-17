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
public final class MissionState {
    public enum MilestoneStatus { PENDING, ACTIVE, DONE, SKIPPED }

    public static final class Milestone {
        public final String id;
        public String title;
        public String doneCondition;
        public MilestoneStatus status;
        public Milestone(String id, String title, String doneCondition, MilestoneStatus status) {
            this.id = id == null ? "M1" : id;
            this.title = title == null ? "" : title.trim();
            this.doneCondition = doneCondition == null ? "" : doneCondition.trim();
            this.status = status == null ? MilestoneStatus.PENDING : status;
        }
    }

    public final String goal;
    public final List<Milestone> milestones = new ArrayList<>();
    public final LinkedHashMap<String, String> scratchpad = new LinkedHashMap<>();
    public String needsWebLookup = "";
    public int replanCount = 0;
    public int maxSteps = 30;

    public MissionState(String goal, int maxSteps) {
        this.goal = goal == null ? "" : goal.trim();
        this.maxSteps = Math.max(5, maxSteps);
    }

    public Milestone activeMilestone() {
        for (Milestone m : milestones) {
            if (m.status == MilestoneStatus.ACTIVE) return m;
        }
        for (Milestone m : milestones) {
            if (m.status == MilestoneStatus.PENDING) {
                m.status = MilestoneStatus.ACTIVE;
                return m;
            }
        }
        return null;
    }

    public int activeMilestoneIndex() {
        Milestone act = activeMilestone();
        if (act == null) return milestones.size();
        for (int i = 0; i < milestones.size(); i++) {
            if (milestones.get(i) == act) return i + 1;
        }
        return 1;
    }

    public void advanceMilestone() {
        boolean promoted = false;
        for (int i = 0; i < milestones.size(); i++) {
            Milestone m = milestones.get(i);
            if (m.status == MilestoneStatus.ACTIVE) {
                m.status = MilestoneStatus.DONE;
                for (int j = i + 1; j < milestones.size(); j++) {
                    if (milestones.get(j).status == MilestoneStatus.PENDING) {
                        milestones.get(j).status = MilestoneStatus.ACTIVE;
                        promoted = true;
                        break;
                    }
                }
                break;
            }
        }
        if (!promoted) {
            for (Milestone m : milestones) {
                if (m.status == MilestoneStatus.PENDING) {
                    m.status = MilestoneStatus.ACTIVE;
                    break;
                }
            }
        }
    }

    public void mergeScratchpad(Object updatesObj) {
        if (!(updatesObj instanceof Map)) return;
        Map<?, ?> updates = (Map<?, ?>) updatesObj;
        for (Map.Entry<?, ?> e : updates.entrySet()) {
            if (e.getKey() == null) continue;
            String k = e.getKey().toString().trim();
            if (k.isEmpty()) continue;
            String v = e.getValue() == null ? "" : e.getValue().toString().trim();
            if (!v.isEmpty()) scratchpad.put(k, v);
        }
    }

    public String formatChecklistCompact() {
        StringBuilder sb = new StringBuilder();
        for (Milestone m : milestones) {
            String tag = m.status == MilestoneStatus.DONE ? "[DONE]"
                    : (m.status == MilestoneStatus.ACTIVE ? "[ACTIVE]"
                    : (m.status == MilestoneStatus.SKIPPED ? "[SKIPPED]" : "[PENDING]"));
            sb.append(m.id).append(' ').append(tag).append(' ').append(m.title);
            if (m.status == MilestoneStatus.ACTIVE && !m.doneCondition.isEmpty()) {
                sb.append(" (done when: ").append(m.doneCondition).append(')');
            }
            sb.append('\n');
        }
        return sb.toString().trim();
    }

    public String formatScratchpadJson() {
        if (scratchpad.isEmpty()) return "{}";
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> e : scratchpad.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(Brain.js(e.getKey())).append(':').append(Brain.js(e.getValue()));
        }
        sb.append('}');
        return sb.toString();
    }

    public boolean hasStructuredResults() {
        int meaningfulKeys = 0;
        for (Map.Entry<String, String> e : scratchpad.entrySet()) {
            String k = e.getKey().toLowerCase(Locale.ROOT);
            String v = e.getValue() == null ? "" : e.getValue();
            if ("web_lookup".equals(k)) continue;
            meaningfulKeys++;
            if (k.matches(".*(price|code|coupon|best|compare|comparison|result|summary|items|findings|winner|specs|option).*")) {
                return true;
            }
            if (v.length() > 90 || v.contains("\n")) return true;
        }
        return meaningfulKeys >= 2;
    }

    public String formatCompletionReport(String spokenSummary) {
        String intro = (spokenSummary == null || spokenSummary.trim().isEmpty())
                ? "Mission complete." : spokenSummary.trim();
        if (!hasStructuredResults()) return intro;
        StringBuilder sb = new StringBuilder(intro).append("\n\n### Findings\n");
        for (Map.Entry<String, String> e : scratchpad.entrySet()) {
            String k = e.getKey();
            if ("web_lookup".equals(k) && scratchpad.size() > 1) continue;
            String label = k.replace('_', ' ');
            if (!label.isEmpty()) label = Character.toUpperCase(label.charAt(0)) + label.substring(1);
            sb.append("- **").append(label).append(":** ").append(e.getValue()).append('\n');
        }
        return sb.toString().trim();
    }
}
