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
public final class MissionPlanner {
    public static MissionState createPlan(Brain brain, String goal) {
        MissionState state = new MissionState(goal, MissionRunner.maxSteps);
        boolean compactLocal = LocalAiKit.isLocalOnly();
        String sys = compactLocal
                ? "You are PROTON MissionPlanner. Output ONLY valid JSON: {\"needsWebLookup\":\"<optional query/url or empty>\",\"milestones\":[{\"id\":\"M1\",\"title\":\"<2-5 words>\",\"doneCondition\":\"<check>\"}],\"scratchpad\":{}}. Break into 3 to 6 concrete verifiable milestones."
                : "You are PROTON MissionPlanner, an analytical desktop workflow architect.\n"
                + "Given the user's multi-step goal, decompose it into 3 to 8 concrete, verifiable milestones executed sequentially on Windows.\n"
                + "Also set \"needsWebLookup\" to a concise web search query or direct URL ONLY if pre-fetching external information (e.g., promo codes, official site URL, spec reference) avoids slow browser clicking; otherwise empty string.\n"
                + "Reply ONLY with valid JSON:\n"
                + "{\"needsWebLookup\":\"\",\"milestones\":[{\"id\":\"M1\",\"title\":\"<short 2-5 word milestone>\",\"doneCondition\":\"<clear verifiable completion state>\"}],\"scratchpad\":{}}";
        String memCtx = MemoryVault.promptBlock(goal);
        String msgsJson = "{\"role\":\"system\",\"content\":" + Brain.js(sys) + "},{\"role\":\"user\",\"content\":"
                + Brain.js((memCtx.isEmpty() ? "" : (memCtx + "\n")) + "Goal: " + goal) + "}";
        String raw = "";
        try {
            if (brain != null && brain.hasAnyAi()) {
                raw = VisionModelRouter.completePlanningWithFallback(brain, msgsJson, 1200, 0.2);
                if (raw == null || raw.trim().isEmpty()) {
                    raw = brain.completeDeep(msgsJson, 1200, 0.2);
                }
            }
        } catch (Throwable t) {
            if (brain != null) brain.log("mission-plan LLM fallback: " + Brain.shortStr(String.valueOf(t.getMessage())));
        }
        parsePlanIntoState(raw, state);
        ensureValidMilestones(state);
        if (brain != null) brain.log("mission-plan: " + state.milestones.size() + " milestones");
        return state;
    }

    @SuppressWarnings("unchecked")
    public static void parsePlanIntoState(String raw, MissionState state) {
        if (raw == null || raw.trim().isEmpty()) return;
        String j = Brain.extractJson(raw);
        if (j == null) return;
        try {
            Object parsed = Brain.jparse(j);
            if (!(parsed instanceof Map)) return;
            Map<?, ?> root = (Map<?, ?>) parsed;
            String nwl = Brain.sv(root.get("needsWebLookup"));
            if (!nwl.isEmpty()) state.needsWebLookup = nwl;
            state.mergeScratchpad(root.get("scratchpad"));
            Object msObj = root.get("milestones");
            if (msObj instanceof List) {
                int idx = 1;
                for (Object item : (List<?>) msObj) {
                    if (idx > 8) break;
                    if (item instanceof Map) {
                        Map<?, ?> mm = (Map<?, ?>) item;
                        String id = Brain.sv(mm.get("id"));
                        if (id.isEmpty()) id = "M" + idx;
                        String title = Brain.sv(mm.get("title"));
                        String doneCond = Brain.sv(mm.get("doneCondition"));
                        if (!title.isEmpty()) {
                            state.milestones.add(new MissionState.Milestone(
                                    id, title, doneCond,
                                    state.milestones.isEmpty() ? MissionState.MilestoneStatus.ACTIVE : MissionState.MilestoneStatus.PENDING));
                            idx++;
                        }
                    } else if (item != null && !item.toString().trim().isEmpty()) {
                        state.milestones.add(new MissionState.Milestone(
                                "M" + idx, item.toString().trim(), "Milestone completed on screen",
                                state.milestones.isEmpty() ? MissionState.MilestoneStatus.ACTIVE : MissionState.MilestoneStatus.PENDING));
                        idx++;
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void ensureValidMilestones(MissionState state) {
        if (state.milestones.size() < 3) {
            if (state.milestones.isEmpty()) {
                state.milestones.add(new MissionState.Milestone("M1", "Open target workspace", "Target application or webpage is open", MissionState.MilestoneStatus.ACTIVE));
                state.milestones.add(new MissionState.Milestone("M2", "Perform core workflow", "Primary actions and data collection complete", MissionState.MilestoneStatus.PENDING));
                state.milestones.add(new MissionState.Milestone("M3", "Verify and finish", "Final result verified on screen", MissionState.MilestoneStatus.PENDING));
            } else {
                while (state.milestones.size() < 3) {
                    int n = state.milestones.size() + 1;
                    state.milestones.add(new MissionState.Milestone("M" + n,
                            n == 2 ? "Execute workflow steps" : "Verify final outcome",
                            "Next stage verified",
                            MissionState.MilestoneStatus.PENDING));
                }
            }
        }
        if (state.activeMilestone() == null && !state.milestones.isEmpty()) {
            state.milestones.get(0).status = MissionState.MilestoneStatus.ACTIVE;
        }
    }

    @SuppressWarnings("unchecked")
    public static boolean replan(Brain brain, MissionState state, String screenSummary) {
        if (state == null || state.replanCount >= 2) return false;
        state.replanCount++;
        List<MissionState.Milestone> keptDone = new ArrayList<>();
        for (MissionState.Milestone m : state.milestones) {
            if (m.status == MissionState.MilestoneStatus.DONE) keptDone.add(m);
        }
        String sys = "You are PROTON MissionPlanner (Replan #" + state.replanCount + "). "
                + "Revise ONLY the remaining unfinished milestones to recover cleanly without losing scratchpad progress. "
                + "Reply ONLY valid JSON: {\"milestones\":[{\"id\":\"M" + (keptDone.size() + 1)
                + "\",\"title\":\"<2-5 words>\",\"doneCondition\":\"<check>\"}],\"scratchpad\":{}}";
        String memCtx = MemoryVault.promptBlock(state.goal);
        String user = "Goal: " + state.goal + "\n"
                + (memCtx.isEmpty() ? "" : (memCtx + "\n"))
                + "Checklist so far:\n" + state.formatChecklistCompact() + "\n"
                + "Scratchpad: " + state.formatScratchpadJson() + "\n"
                + "Current Screen Summary: " + (screenSummary == null ? "unknown" : screenSummary);
        String msgsJson = "{\"role\":\"system\",\"content\":" + Brain.js(sys) + "},{\"role\":\"user\",\"content\":" + Brain.js(user) + "}";
        String raw = "";
        try {
            if (brain != null && brain.hasAnyAi()) {
                raw = VisionModelRouter.completePlanningWithFallback(brain, msgsJson, 900, 0.25);
                if (raw == null || raw.trim().isEmpty()) {
                    raw = brain.completeDeep(msgsJson, 900, 0.25);
                }
            }
        } catch (Throwable t) {
            if (brain != null) brain.log("mission-replan failed: " + Brain.shortStr(String.valueOf(t.getMessage())));
            return false;
        }
        MissionState tmp = new MissionState(state.goal, state.maxSteps);
        parsePlanIntoState(raw, tmp);
        state.mergeScratchpad(tmp.scratchpad);
        if (tmp.milestones.isEmpty()) return false;

        state.milestones.clear();
        state.milestones.addAll(keptDone);
        int num = keptDone.size() + 1;
        for (int i = 0; i < Math.min(5, tmp.milestones.size()); i++) {
            MissionState.Milestone nm = tmp.milestones.get(i);
            state.milestones.add(new MissionState.Milestone(
                    "M" + (num + i), nm.title, nm.doneCondition,
                    i == 0 ? MissionState.MilestoneStatus.ACTIVE : MissionState.MilestoneStatus.PENDING));
        }
        if (brain != null) {
            brain.log("mission-replan (#" + state.replanCount + "): " + tmp.milestones.size() + " remaining milestones");
        }
        return true;
    }
}
