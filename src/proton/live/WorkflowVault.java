package proton.live;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Thread-safe PROTON workflow recorder, distiller, local JSON persistence vault,
 * and fast fuzzy/keyword trigger matcher.
 */
public final class WorkflowVault {

    public static final int DEFAULT_RING_CAPACITY = 128;
    private static final int MAX_TRIGGERS = 24;
    private static final int MAX_JSON_DEPTH = 64;
    private static final Pattern NON_ALNUM = Pattern.compile("[^a-z0-9]+");
    private static final Pattern INT_VALUE_PATTERN = Pattern.compile("\"(delta[XY]?|amount|dy|dx|lines|steps|notches)\"\\s*:\\s*(-?\\d+)");
    private static final Set<String> RESERVED_WIN_NAMES = Set.of(
            "con", "prn", "aux", "nul",
            "com1", "com2", "com3", "com4", "com5", "com6", "com7", "com8", "com9",
            "lpt1", "lpt2", "lpt3", "lpt4", "lpt5", "lpt6", "lpt7", "lpt8", "lpt9"
    );

    private static final Set<String> STOP_WORDS = Set.of(
            "a", "an", "and", "are", "as", "at", "be", "by", "can", "could",
            "do", "for", "from", "get", "go", "how", "i", "in", "into", "is",
            "it", "its", "me", "my", "now", "of", "on", "or", "please", "proton",
            "run", "saved", "skill", "start", "task", "that", "the", "then",
            "this", "to", "up", "use", "using", "want", "with", "workflow", "would"
    );

    private static final Set<String> WAIT_TOOLS = Set.of(
            "wait", "sleep", "pause", "delay", "wait_ms", "wait_for", "idle"
    );

    private static final Set<String> SCROLL_TOOLS = Set.of(
            "scroll", "cdp_scroll", "mouse_scroll", "page_scroll", "wheel",
            "scroll_up", "scroll_down", "scroll_left", "scroll_right"
    );

    private static final Set<String> OBSERVE_TOOLS = Set.of(
            "screenshot", "observe", "inspect", "snapshot", "dom_snapshot",
            "cdp_snapshot", "read_screen", "get_screen", "uia_scan"
    );

    private static final Set<String> TYPE_TOOLS = Set.of(
            "type", "cdp_type", "input", "fill", "set_text", "type_text"
    );

    private static final Set<String> ACTION_WRAPPER_TOOLS = Set.of(
            "browser_action", "desktop_action"
    );

    private final Path workflowsDir;
    private final int ringCapacity;
    private final Object bufferLock = new Object();
    private final Object ioLock = new Object();
    private final Deque<LiveContracts.WorkflowStep> ringBuffer;

    public WorkflowVault() {
        this(defaultWorkflowsDir(), DEFAULT_RING_CAPACITY);
    }

    public WorkflowVault(Path workflowsDir) {
        this(workflowsDir, DEFAULT_RING_CAPACITY);
    }

    public WorkflowVault(Path workflowsDir, int ringCapacity) {
        this.workflowsDir = workflowsDir != null ? workflowsDir : defaultWorkflowsDir();
        this.ringCapacity = Math.max(8, ringCapacity);
        this.ringBuffer = new ArrayDeque<>(this.ringCapacity);
    }

    public static Path defaultWorkflowsDir() {
        String home = System.getProperty("user.home");
        if (home == null || home.isBlank()) home = ".";
        return Path.of(home, ".proton", "workflows");
    }

    public Path getWorkflowsDir() {
        return workflowsDir;
    }

    /* =====================================================================
     *  THREAD-SAFE RING BUFFER
     * ===================================================================== */

    public void recordStep(String tool, String argsJson, String summary) {
        String cleanTool = safeTrim(tool);
        String cleanSummary = safeTrim(summary);
        if (cleanTool.isEmpty() && cleanSummary.isEmpty()) {
            return;
        }
        String cleanArgs = safeTrim(argsJson);
        if (cleanArgs.isEmpty()) {
            cleanArgs = "{}";
        }
        LiveContracts.WorkflowStep step = new LiveContracts.WorkflowStep(cleanTool, cleanArgs, cleanSummary);
        synchronized (bufferLock) {
            while (ringBuffer.size() >= ringCapacity) {
                ringBuffer.removeFirst();
            }
            ringBuffer.addLast(step);
        }
    }

    public List<LiveContracts.WorkflowStep> getRecentSteps() {
        synchronized (bufferLock) {
            return Collections.unmodifiableList(new ArrayList<>(ringBuffer));
        }
    }

    public void clearRingBuffer() {
        synchronized (bufferLock) {
            ringBuffer.clear();
        }
    }

    public int ringBufferSize() {
        synchronized (bufferLock) {
            return ringBuffer.size();
        }
    }

    /* =====================================================================
     *  DISTILLATION & PERSISTENCE
     * ===================================================================== */

    public LiveContracts.SavedWorkflow distillAndSaveRecent(String userName) throws IOException {
        return distillAndSave(userName, getRecentSteps());
    }

    public LiveContracts.SavedWorkflow distillAndSave(String userName, List<LiveContracts.WorkflowStep> rawSteps)
            throws IOException {
        List<LiveContracts.WorkflowStep> source = (rawSteps == null) ? getRecentSteps() : rawSteps;
        List<LiveContracts.WorkflowStep> distilled = distillSteps(source);

        String resolvedName = safeTrim(userName);
        if (resolvedName.isEmpty()) {
            resolvedName = inferNameFromSteps(distilled);
        }

        List<String> triggers = generateTriggers(resolvedName, distilled);
        long createdAt = System.currentTimeMillis();

        synchronized (ioLock) {
            Files.createDirectories(workflowsDir);
            String slug = allocateUniqueSlug(resolvedName);
            LiveContracts.SavedWorkflow workflow = new LiveContracts.SavedWorkflow(
                    slug,
                    resolvedName,
                    Collections.unmodifiableList(triggers),
                    Collections.unmodifiableList(distilled),
                    createdAt
            );
            Path target = workflowsDir.resolve(slug + ".json");
            writeWorkflowFile(target, workflow);
            return workflow;
        }
    }

    /**
     * Collapses redundant waits, retries, repeated observations, and consecutive
     * same-direction scrolls into a clean minimal sequence.
     */
    public List<LiveContracts.WorkflowStep> distillSteps(List<LiveContracts.WorkflowStep> rawSteps) {
        if (rawSteps == null || rawSteps.isEmpty()) {
            return Collections.emptyList();
        }

        List<LiveContracts.WorkflowStep> sanitized = new ArrayList<>(rawSteps.size());
        for (LiveContracts.WorkflowStep raw : rawSteps) {
            if (raw == null) continue;
            String tool = safeTrim(raw.tool());
            String summary = safeTrim(raw.summary());
            if (tool.isEmpty() && summary.isEmpty()) continue;
            String args = safeTrim(raw.argsJson());
            if (args.isEmpty()) args = "{}";
            if (isFailedRetryNoise(summary)) continue;
            sanitized.add(new LiveContracts.WorkflowStep(tool, args, summary));
        }

        if (sanitized.isEmpty()) {
            return Collections.emptyList();
        }

        // First pass: drop leading and trailing pure waits.
        int start = 0;
        int end = sanitized.size() - 1;
        while (start <= end && isWaitTool(effectiveToolKey(sanitized.get(start)))) {
            start++;
        }
        while (end >= start && isWaitTool(effectiveToolKey(sanitized.get(end)))) {
            end--;
        }

        List<LiveContracts.WorkflowStep> out = new ArrayList<>();
        for (int i = start; i <= end; i++) {
            LiveContracts.WorkflowStep cur = sanitized.get(i);
            String curToolKey = normTool(cur.tool());
            String curActionKey = effectiveToolKey(cur);

            if (out.isEmpty()) {
                out.add(cur);
                continue;
            }

            LiveContracts.WorkflowStep prev = out.get(out.size() - 1);
            String prevToolKey = normTool(prev.tool());
            String prevActionKey = effectiveToolKey(prev);

            // Collapse consecutive waits to a single wait.
            if (isWaitTool(curActionKey) && isWaitTool(prevActionKey)) {
                out.set(out.size() - 1, preferRicher(prev, cur));
                continue;
            }

            // Collapse consecutive identical tool + args retries.
            if (curToolKey.equals(prevToolKey) && normalizeJsonCompact(cur.argsJson()).equals(normalizeJsonCompact(prev.argsJson()))) {
                out.set(out.size() - 1, preferRicher(prev, cur));
                continue;
            }

            // Collapse consecutive observational snapshots/screenshots (keep latest).
            if (isObserveTool(curActionKey) && isObserveTool(prevActionKey)) {
                out.set(out.size() - 1, preferRicher(prev, cur));
                continue;
            }

            // Collapse consecutive scrolls of the same tool and direction.
            if (isScrollTool(curActionKey) && isScrollTool(prevActionKey)) {
                LiveContracts.WorkflowStep merged = tryMergeScrolls(prev, cur);
                if (merged != null) {
                    out.set(out.size() - 1, merged);
                    continue;
                }
            }

            // Collapse consecutive typing retries into the same target id/selector.
            if (curToolKey.equals(prevToolKey) && isTypeTool(curActionKey) && isTypeTool(prevActionKey)
                    && sameTypeTarget(prev.argsJson(), cur.argsJson())) {
                out.set(out.size() - 1, preferRicher(prev, cur));
                continue;
            }

            out.add(cur);
        }

        if (out.isEmpty()) {
            out.add(sanitized.get(sanitized.size() - 1));
        }
        return out;
    }

    public List<LiveContracts.SavedWorkflow> listAll() {
        synchronized (ioLock) {
            if (!Files.isDirectory(workflowsDir)) {
                return Collections.emptyList();
            }
            List<LiveContracts.SavedWorkflow> list = new ArrayList<>();
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(workflowsDir, "*.json")) {
                for (Path file : stream) {
                    if (!Files.isRegularFile(file)) continue;
                    LiveContracts.SavedWorkflow wf = readWorkflowFile(file);
                    if (wf != null) {
                        list.add(wf);
                    }
                }
            } catch (IOException ignored) {
                return Collections.emptyList();
            }
            list.sort(Comparator.comparingLong(LiveContracts.SavedWorkflow::createdAt).reversed()
                    .thenComparing(LiveContracts.SavedWorkflow::name, String.CASE_INSENSITIVE_ORDER));
            return list;
        }
    }

    public LiveContracts.SavedWorkflow getById(String id) {
        String cleanId = safeTrim(id);
        if (cleanId.isEmpty()) return null;
        synchronized (ioLock) {
            if (!Files.isDirectory(workflowsDir)) return null;
            String safeFileStem = sanitizeIdForFilename(cleanId);
            if (!safeFileStem.isEmpty() && cleanId.equals(safeFileStem)) {
                Path direct = resolveSafeWorkflowPath(safeFileStem + ".json");
                if (direct != null && Files.isRegularFile(direct)) {
                    LiveContracts.SavedWorkflow wf = readWorkflowFile(direct);
                    if (wf != null && cleanId.equals(wf.id())) {
                        return wf;
                    }
                }
            }
            for (LiveContracts.SavedWorkflow wf : listAll()) {
                if (cleanId.equals(wf.id())) {
                    return wf;
                }
            }
            return null;
        }
    }

    public boolean delete(String id) {
        String cleanId = safeTrim(id);
        if (cleanId.isEmpty() || cleanId.indexOf('/') >= 0 || cleanId.indexOf('\\') >= 0
                || cleanId.indexOf('\0') >= 0 || cleanId.contains("..")) {
            return false;
        }
        synchronized (ioLock) {
            if (!Files.isDirectory(workflowsDir)) return false;
            boolean deleted = false;
            String safeFileStem = sanitizeIdForFilename(cleanId);
            if (!safeFileStem.isEmpty() && cleanId.equals(safeFileStem)) {
                Path direct = resolveSafeWorkflowPath(safeFileStem + ".json");
                if (direct != null && Files.isRegularFile(direct)) {
                    LiveContracts.SavedWorkflow wf = readWorkflowFile(direct);
                    if (wf == null || cleanId.equals(wf.id())) {
                        try {
                            deleted |= Files.deleteIfExists(direct);
                        } catch (IOException ignored) {}
                    }
                }
            }
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(workflowsDir, "*.json")) {
                for (Path file : stream) {
                    if (!Files.isRegularFile(file)) continue;
                    LiveContracts.SavedWorkflow wf = readWorkflowFile(file);
                    if (wf != null && cleanId.equals(wf.id())) {
                        try {
                            deleted |= Files.deleteIfExists(file);
                        } catch (IOException ignored) {}
                    }
                }
            } catch (IOException ignored) {}
            return deleted;
        }
    }

    /* =====================================================================
     *  FAST LOCAL FUZZY / KEYWORD WORKFLOW MATCHER
     * ===================================================================== */

    public LiveContracts.SavedWorkflow findMatchingWorkflow(String utterance) {
        String normUtt = normalizePhrase(utterance);
        if (normUtt.isEmpty()) {
            return null;
        }
        Set<String> uttTokens = tokenizeMeaningful(normUtt);
        if (uttTokens.isEmpty()) {
            uttTokens = tokenizeAll(normUtt);
        }
        if (uttTokens.isEmpty()) {
            return null;
        }

        List<LiveContracts.SavedWorkflow> all = listAll();
        if (all.isEmpty()) {
            return null;
        }

        LiveContracts.SavedWorkflow best = null;
        double bestScore = 0.0;

        for (LiveContracts.SavedWorkflow wf : all) {
            double score = scoreWorkflow(normUtt, uttTokens, wf);
            if (score > bestScore) {
                bestScore = score;
                best = wf;
            }
        }

        return bestScore >= 0.48 ? best : null;
    }

    private double scoreWorkflow(String normUtt, Set<String> uttTokens, LiveContracts.SavedWorkflow wf) {
        if (wf == null) return 0.0;
        String normName = normalizePhrase(wf.name());
        double score = 0.0;

        // 1. Exact or containment match against workflow name.
        if (!normName.isEmpty()) {
            if (normUtt.equals(normName)) {
                return 1.0;
            }
            if (normName.length() >= 4 && normUtt.contains(normName)) {
                score = Math.max(score, 0.88 + 0.10 * ((double) normName.length() / normUtt.length()));
            } else if (normUtt.length() >= 4 && normName.contains(normUtt) && uttTokens.size() >= 2) {
                score = Math.max(score, 0.72 + 0.12 * ((double) normUtt.length() / normName.length()));
            }
        }

        // 2. Trigger phrase containment & token overlap.
        Set<String> triggerTokens = new LinkedHashSet<>();
        List<String> triggers = wf.triggers();
        if (triggers != null) {
            for (String rawTrig : triggers) {
                String nt = normalizePhrase(rawTrig);
                if (nt.isEmpty()) continue;
                if (nt.equals(normUtt)) {
                    return 0.98;
                }
                boolean multiWord = nt.indexOf(' ') >= 0;
                if (multiWord && nt.length() >= 5 && normUtt.contains(nt)) {
                    score = Math.max(score, 0.84 + 0.08 * ((double) nt.length() / normUtt.length()));
                }
                triggerTokens.addAll(tokenizeMeaningful(nt));
            }
        }

        // 3. Fuzzy token overlap against workflow name tokens.
        Set<String> nameTokens = tokenizeMeaningful(normName);
        if (nameTokens.isEmpty()) {
            nameTokens = tokenizeAll(normName);
        }
        if (!nameTokens.isEmpty()) {
            double nameMatch = fuzzyMatchRatio(nameTokens, uttTokens);
            double uttRecall = fuzzyMatchRatio(uttTokens, nameTokens);
            double combined = 0.65 * nameMatch + 0.35 * uttRecall;
            if (nameTokens.size() == 1 && uttTokens.size() > 3) {
                combined *= 0.80;
            }
            if (nameMatch >= 0.50 || (nameTokens.size() >= 2 && fuzzyHitCount(nameTokens, uttTokens) >= 2)) {
                score = Math.max(score, combined * 0.90);
            }
        }

        // 4. Fuzzy token overlap against combined name + trigger tokens.
        Set<String> allSkillTokens = new LinkedHashSet<>(nameTokens);
        allSkillTokens.addAll(triggerTokens);
        if (!allSkillTokens.isEmpty()) {
            int hits = fuzzyHitCount(uttTokens, allSkillTokens);
            if (hits >= 2 || (uttTokens.size() == 1 && hits == 1 && uttTokens.iterator().next().length() >= 5)) {
                double uttCoverage = (double) hits / uttTokens.size();
                double skillCoverage = (double) fuzzyHitCount(allSkillTokens, uttTokens) / allSkillTokens.size();
                double tokenScore = 0.60 * uttCoverage + 0.40 * skillCoverage;
                score = Math.max(score, tokenScore * 0.85);
            }
        }

        return score;
    }

    private static double fuzzyMatchRatio(Set<String> required, Set<String> candidates) {
        if (required.isEmpty() || candidates.isEmpty()) return 0.0;
        return (double) fuzzyHitCount(required, candidates) / required.size();
    }

    private static int fuzzyHitCount(Set<String> required, Set<String> candidates) {
        int hits = 0;
        for (String req : required) {
            if (candidates.contains(req)) {
                hits++;
                continue;
            }
            if (req.length() >= 4) {
                for (String cand : candidates) {
                    if (cand.length() < 4) continue;
                    int maxDist = (Math.min(req.length(), cand.length()) >= 7) ? 2 : 1;
                    if (Math.abs(req.length() - cand.length()) <= maxDist && editDistance(req, cand) <= maxDist) {
                        hits++;
                        break;
                    }
                }
            }
        }
        return hits;
    }

    private static int editDistance(String a, String b) {
        int n = a.length();
        int m = b.length();
        int[] prev = new int[m + 1];
        int[] curr = new int[m + 1];
        for (int j = 0; j <= m; j++) prev[j] = j;
        for (int i = 1; i <= n; i++) {
            curr[0] = i;
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= m; j++) {
                int cost = (ca == b.charAt(j - 1)) ? 0 : 1;
                curr[j] = Math.min(Math.min(curr[j - 1] + 1, prev[j] + 1), prev[j - 1] + cost);
            }
            int[] tmp = prev;
            prev = curr;
            curr = tmp;
        }
        return prev[m];
    }

    /* =====================================================================
     *  TRIGGER GENERATION & DISTILLATION HELPERS
     * ===================================================================== */

    private static List<String> generateTriggers(String name, List<LiveContracts.WorkflowStep> steps) {
        LinkedHashSet<String> triggers = new LinkedHashSet<>();
        String normName = normalizePhrase(name);
        if (normName.length() >= 3) {
            triggers.add(normName);
        }

        List<String> nameWords = orderedMeaningfulWords(normName);
        if (nameWords.size() >= 2) {
            triggers.add(String.join(" ", nameWords));
            for (int i = 0; i < nameWords.size() - 1; i++) {
                triggers.add(nameWords.get(i) + " " + nameWords.get(i + 1));
            }
        }
        for (String w : nameWords) {
            if (w.length() >= 3) {
                triggers.add(w);
            }
        }

        if (steps != null) {
            for (LiveContracts.WorkflowStep step : steps) {
                if (step == null) continue;
                String normSummary = normalizePhrase(step.summary());
                List<String> sWords = orderedMeaningfulWords(normSummary);
                if (sWords.size() >= 2) {
                    triggers.add(sWords.get(0) + " " + sWords.get(1));
                }
                for (String w : sWords) {
                    if (w.length() >= 4) {
                        triggers.add(w);
                    }
                    if (triggers.size() >= MAX_TRIGGERS) break;
                }
                if (triggers.size() >= MAX_TRIGGERS) break;
            }
        }

        List<String> result = new ArrayList<>(Math.min(MAX_TRIGGERS, triggers.size()));
        for (String t : triggers) {
            result.add(t);
            if (result.size() >= MAX_TRIGGERS) break;
        }
        return result;
    }

    private static String inferNameFromSteps(List<LiveContracts.WorkflowStep> steps) {
        if (steps != null) {
            for (LiveContracts.WorkflowStep step : steps) {
                if (step != null && !safeTrim(step.summary()).isEmpty()) {
                    String s = safeTrim(step.summary());
                    return s.length() > 48 ? s.substring(0, 48).trim() : s;
                }
            }
            for (LiveContracts.WorkflowStep step : steps) {
                if (step != null && !safeTrim(step.tool()).isEmpty()) {
                    return "Workflow " + safeTrim(step.tool());
                }
            }
        }
        return "Saved Workflow";
    }

    private String allocateUniqueSlug(String name) {
        String base = toSlug(name, 44);
        String candidate = base;
        int suffix = 2;
        while (Files.exists(workflowsDir.resolve(candidate + ".json"))) {
            candidate = base + "-" + suffix++;
        }
        return candidate;
    }

    private static String toSlug(String input, int maxLen) {
        String norm = (input == null ? "" : input).toLowerCase(Locale.ROOT);
        norm = NON_ALNUM.matcher(norm).replaceAll("-").replaceAll("^-+|-+$", "");
        if (norm.length() > maxLen) {
            norm = norm.substring(0, maxLen).replaceAll("-+$", "");
        }
        if (norm.isEmpty()) return "workflow";
        if (RESERVED_WIN_NAMES.contains(norm)) return "wf-" + norm;
        return norm;
    }

    private static String sanitizeIdForFilename(String id) {
        if (id == null) return "";
        String cleaned = id.trim().replaceAll("[^a-zA-Z0-9._-]", "");
        if (cleaned.contains("..") || cleaned.startsWith(".") || cleaned.isEmpty()) return "";
        return cleaned;
    }

    private Path resolveSafeWorkflowPath(String fileName) {
        if (fileName == null || fileName.isBlank()) return null;
        Path base = workflowsDir.toAbsolutePath().normalize();
        Path resolved = base.resolve(fileName).normalize();
        if (!resolved.startsWith(base) || resolved.equals(base)) {
            return null;
        }
        return resolved;
    }

    private static boolean isFailedRetryNoise(String summary) {
        if (summary == null || summary.isEmpty()) return false;
        String low = summary.toLowerCase(Locale.ROOT);
        return low.contains("retrying") || low.startsWith("retry:") || low.contains("[retry]");
    }

    private static String normTool(String tool) {
        return tool == null ? "" : tool.trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Resolves wrapper tools (browser_action / desktop_action) to their inner
     * argsJson "action" verb so distillation collapses waits/scrolls/snapshots/types cleanly.
     */
    private static String effectiveToolKey(LiveContracts.WorkflowStep step) {
        String tool = normTool(step.tool());
        if (ACTION_WRAPPER_TOOLS.contains(tool)) {
            Object parsed = tryParseJson(step.argsJson());
            if (parsed instanceof Map<?, ?> m) {
                Object action = m.get("action");
                if (action != null) {
                    String a = String.valueOf(action).trim().toLowerCase(Locale.ROOT);
                    if (!a.isEmpty()) return a;
                }
            }
        }
        return tool;
    }

    private static boolean isWaitTool(String tool) {
        return WAIT_TOOLS.contains(normTool(tool));
    }

    private static boolean isScrollTool(String tool) {
        return SCROLL_TOOLS.contains(normTool(tool));
    }

    private static boolean isObserveTool(String tool) {
        return OBSERVE_TOOLS.contains(normTool(tool));
    }

    private static boolean isTypeTool(String tool) {
        return TYPE_TOOLS.contains(normTool(tool));
    }

    private static LiveContracts.WorkflowStep preferRicher(LiveContracts.WorkflowStep a, LiveContracts.WorkflowStep b) {
        String sumB = safeTrim(b.summary());
        String sumA = safeTrim(a.summary());
        String chosenSum = !sumB.isEmpty() ? sumB : sumA;
        return new LiveContracts.WorkflowStep(b.tool(), b.argsJson(), chosenSum);
    }

    private static LiveContracts.WorkflowStep tryMergeScrolls(LiveContracts.WorkflowStep prev, LiveContracts.WorkflowStep cur) {
        String prevTool = normTool(prev.tool());
        String curTool = normTool(cur.tool());
        if (!prevTool.equals(curTool)) {
            return null;
        }
        // When both steps specify a direction/target (e.g. "up" vs "down"), ensure they match.
        String prevDir = extractScrollTarget(prev.argsJson());
        String curDir = extractScrollTarget(cur.argsJson());
        if (!prevDir.isEmpty() && !curDir.isEmpty() && !prevDir.equals(curDir)) {
            return null;
        }
        Matcher m1 = INT_VALUE_PATTERN.matcher(prev.argsJson());
        Matcher m2 = INT_VALUE_PATTERN.matcher(cur.argsJson());
        if (m1.find() && m2.find()) {
            String k1 = m1.group(1);
            String k2 = m2.group(1);
            if (k1.equals(k2)) {
                try {
                    long v1 = Long.parseLong(m1.group(2));
                    long v2 = Long.parseLong(m2.group(2));
                    if ((v1 >= 0 && v2 >= 0) || (v1 <= 0 && v2 <= 0)) {
                        long sum;
                        try {
                            sum = Math.addExact(v1, v2);
                        } catch (ArithmeticException overflow) {
                            sum = v1 >= 0 ? Long.MAX_VALUE : Long.MIN_VALUE;
                        }
                        String updatedArgs = cur.argsJson().substring(0, m2.start(2))
                                + sum
                                + cur.argsJson().substring(m2.end(2));
                        String summary = !safeTrim(cur.summary()).isEmpty() ? cur.summary() : prev.summary();
                        return new LiveContracts.WorkflowStep(cur.tool(), updatedArgs, summary);
                    }
                } catch (NumberFormatException ignored) {}
            }
            return null;
        }
        if (normalizeJsonCompact(prev.argsJson()).equals(normalizeJsonCompact(cur.argsJson()))) {
            return preferRicher(prev, cur);
        }
        return null;
    }

    private static String extractScrollTarget(String argsJson) {
        Object parsed = tryParseJson(argsJson);
        if (parsed instanceof Map<?, ?> m) {
            Object t = m.get("target");
            if (t == null) t = m.get("direction");
            if (t != null) {
                return String.valueOf(t).trim().toLowerCase(Locale.ROOT);
            }
        }
        return "";
    }

    private static boolean sameTypeTarget(String argsA, String argsB) {
        Object a = tryParseJson(argsA);
        Object b = tryParseJson(argsB);
        if (!(a instanceof Map<?, ?> ma) || !(b instanceof Map<?, ?> mb)) {
            return false;
        }
        String keyA = extractTargetKey(ma);
        String keyB = extractTargetKey(mb);
        return !keyA.isEmpty() && keyA.equals(keyB);
    }

    private static String extractTargetKey(Map<?, ?> m) {
        for (String field : new String[]{"id", "elementId", "selector", "target", "label", "name"}) {
            Object val = m.get(field);
            if (val != null) {
                String s = String.valueOf(val).trim();
                if (!s.isEmpty()) return field + ":" + s;
            }
        }
        return "";
    }

    private static String normalizeJsonCompact(String json) {
        if (json == null || json.isBlank()) return "{}";
        Object parsed = tryParseJson(json);
        if (parsed != null) {
            return toCompactJson(canonicalizeJson(parsed));
        }
        return json.trim().replaceAll("\\s+", " ");
    }

    private static Object canonicalizeJson(Object val) {
        if (val instanceof Map<?, ?> m) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                sorted.put(String.valueOf(e.getKey()), canonicalizeJson(e.getValue()));
            }
            return sorted;
        }
        if (val instanceof List<?> list) {
            List<Object> out = new ArrayList<>(list.size());
            for (Object item : list) {
                out.add(canonicalizeJson(item));
            }
            return out;
        }
        return val;
    }

    private static String normalizePhrase(String s) {
        if (s == null) return "";
        return NON_ALNUM.matcher(s.toLowerCase(Locale.ROOT)).replaceAll(" ").trim();
    }

    private static List<String> orderedMeaningfulWords(String normPhrase) {
        if (normPhrase == null || normPhrase.isEmpty()) return Collections.emptyList();
        String[] parts = normPhrase.split("\\s+");
        List<String> out = new ArrayList<>(parts.length);
        for (String p : parts) {
            if (p.length() >= 2 && !STOP_WORDS.contains(p)) {
                out.add(p);
            }
        }
        return out;
    }

    private static Set<String> tokenizeMeaningful(String normPhrase) {
        return new LinkedHashSet<>(orderedMeaningfulWords(normPhrase));
    }

    private static Set<String> tokenizeAll(String normPhrase) {
        if (normPhrase == null || normPhrase.isEmpty()) return Collections.emptySet();
        return new LinkedHashSet<>(Arrays.asList(normPhrase.split("\\s+")));
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    /* =====================================================================
     *  FILE I/O & WORKFLOW SERIALIZATION
     * ===================================================================== */

    private void writeWorkflowFile(Path target, LiveContracts.SavedWorkflow wf) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("id", wf.id());
        root.put("name", wf.name());
        root.put("createdAt", wf.createdAt());
        root.put("triggers", wf.triggers() == null ? Collections.emptyList() : wf.triggers());

        List<Map<String, Object>> stepList = new ArrayList<>();
        if (wf.steps() != null) {
            for (LiveContracts.WorkflowStep s : wf.steps()) {
                Map<String, Object> sm = new LinkedHashMap<>();
                sm.put("tool", s.tool() == null ? "" : s.tool());
                sm.put("argsJson", s.argsJson() == null ? "{}" : s.argsJson());
                sm.put("summary", s.summary() == null ? "" : s.summary());
                stepList.add(sm);
            }
        }
        root.put("steps", stepList);

        String json = toPrettyJson(root) + "\n";
        Path safeTarget = resolveSafeWorkflowPath(target.getFileName().toString());
        if (safeTarget == null) {
            throw new IOException("Invalid workflow path: " + target.getFileName());
        }
        Path tmp = resolveSafeWorkflowPath(safeTarget.getFileName().toString() + ".tmp");
        if (tmp == null) {
            throw new IOException("Invalid temporary workflow path");
        }
        try {
            Files.writeString(tmp, json, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, safeTarget, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, safeTarget, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            try { Files.deleteIfExists(tmp); } catch (IOException ignored) {}
            throw ex;
        }
    }

    private LiveContracts.SavedWorkflow readWorkflowFile(Path file) {
        try {
            String raw = Files.readString(file, StandardCharsets.UTF_8);
            Object parsed = parseJson(raw);
            if (!(parsed instanceof Map<?, ?> map)) {
                return null;
            }
            String fileName = file.getFileName().toString();
            String fallbackId = fileName.endsWith(".json")
                    ? fileName.substring(0, fileName.length() - 5)
                    : fileName;

            String id = asString(map.get("id"), fallbackId);
            String name = asString(map.get("name"), id);
            long createdAt = asLong(map.get("createdAt"), Files.getLastModifiedTime(file).toMillis());

            List<String> triggers = new ArrayList<>();
            Object trigObj = map.get("triggers");
            if (trigObj instanceof List<?> list) {
                for (Object item : list) {
                    String t = asString(item, "");
                    if (!t.isEmpty()) triggers.add(t);
                }
            }

            List<LiveContracts.WorkflowStep> steps = new ArrayList<>();
            Object stepsObj = map.get("steps");
            if (stepsObj instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?> sm)) continue;
                    String tool = asString(sm.get("tool"), "");
                    String argsJson = asString(sm.get("argsJson"), "{}");
                    String summary = asString(sm.get("summary"), "");
                    if (!tool.isEmpty() || !summary.isEmpty()) {
                        steps.add(new LiveContracts.WorkflowStep(tool, argsJson, summary));
                    }
                }
            }

            return new LiveContracts.SavedWorkflow(
                    id,
                    name,
                    Collections.unmodifiableList(triggers),
                    Collections.unmodifiableList(steps),
                    createdAt
            );
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String asString(Object o, String def) {
        if (o == null) return def;
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? def : s;
    }

    private static long asLong(Object o, long def) {
        if (o instanceof Number n) return n.longValue();
        if (o != null) {
            try {
                return Long.parseLong(String.valueOf(o).trim());
            } catch (NumberFormatException ignored) {}
        }
        return def;
    }

    /* =====================================================================
     *  SELF-CONTAINED RFC 8259 JSON PARSER & SERIALIZER
     * ===================================================================== */

    public static Object tryParseJson(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return parseJson(json);
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }

    public static Object parseJson(String json) {
        if (json == null) throw new IllegalArgumentException("Null JSON");
        JsonParser parser = new JsonParser(json);
        Object val = parser.parseValue();
        parser.skipWhitespace();
        if (!parser.eof()) {
            throw new IllegalArgumentException("Trailing JSON content at index " + parser.pos);
        }
        return val;
    }

    public static String toPrettyJson(Object val) {
        StringBuilder sb = new StringBuilder();
        writeJson(sb, val, 0, true);
        return sb.toString();
    }

    public static String toCompactJson(Object val) {
        StringBuilder sb = new StringBuilder();
        writeJson(sb, val, 0, false);
        return sb.toString();
    }

    private static void writeJson(StringBuilder sb, Object val, int indent, boolean pretty) {
        if (val == null) {
            sb.append("null");
            return;
        }
        if (val instanceof Boolean) {
            sb.append(val);
            return;
        }
        if (val instanceof Number n) {
            if (n instanceof Double d && (Double.isNaN(d) || Double.isInfinite(d))) {
                sb.append("null");
            } else if (n instanceof Float f && (Float.isNaN(f) || Float.isInfinite(f))) {
                sb.append("null");
            } else {
                sb.append(n);
            }
            return;
        }
        if (val instanceof String s) {
            appendQuotedJson(sb, s);
            return;
        }
        if (val instanceof Map<?, ?> map) {
            if (map.isEmpty()) {
                sb.append("{}");
                return;
            }
            sb.append('{');
            if (pretty) sb.append('\n');
            int i = 0;
            int size = map.size();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (pretty) appendIndent(sb, indent + 1);
                appendQuotedJson(sb, String.valueOf(e.getKey()));
                sb.append(pretty ? ": " : ":");
                writeJson(sb, e.getValue(), indent + 1, pretty);
                if (++i < size) sb.append(',');
                if (pretty) sb.append('\n');
            }
            if (pretty) appendIndent(sb, indent);
            sb.append('}');
            return;
        }
        if (val instanceof Iterable<?> it) {
            List<Object> items = new ArrayList<>();
            for (Object o : it) items.add(o);
            if (items.isEmpty()) {
                sb.append("[]");
                return;
            }
            sb.append('[');
            if (pretty) sb.append('\n');
            for (int i = 0; i < items.size(); i++) {
                if (pretty) appendIndent(sb, indent + 1);
                writeJson(sb, items.get(i), indent + 1, pretty);
                if (i + 1 < items.size()) sb.append(',');
                if (pretty) sb.append('\n');
            }
            if (pretty) appendIndent(sb, indent);
            sb.append(']');
            return;
        }
        appendQuotedJson(sb, String.valueOf(val));
    }

    private static void appendIndent(StringBuilder sb, int level) {
        for (int i = 0; i < level; i++) {
            sb.append("  ");
        }
    }

    private static void appendQuotedJson(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\b' -> sb.append("\\b");
                case '\f' -> sb.append("\\f");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        sb.append('"');
    }

    private static final class JsonParser {
        private final String s;
        private final int len;
        private int pos;
        private int depth;

        JsonParser(String s) {
            this.s = s;
            this.len = s.length();
        }

        boolean eof() {
            return pos >= len;
        }

        void skipWhitespace() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        Object parseValue() {
            skipWhitespace();
            if (eof()) throw new IllegalArgumentException("Unexpected end of JSON");
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> parseObject();
                case '[' -> parseArray();
                case '"' -> parseString();
                case 't', 'f' -> parseBoolean();
                case 'n' -> parseNull();
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        yield parseNumber();
                    }
                    throw new IllegalArgumentException("Unexpected char '" + c + "' at " + pos);
                }
            };
        }

        Map<String, Object> parseObject() {
            if (++depth > MAX_JSON_DEPTH) {
                throw new IllegalArgumentException("JSON nesting too deep");
            }
            try {
                expect('{');
                Map<String, Object> map = new LinkedHashMap<>();
                skipWhitespace();
                if (peek('}')) {
                    pos++;
                    return map;
                }
                while (true) {
                    skipWhitespace();
                    if (!peek('"')) {
                        throw new IllegalArgumentException("Expected object key at " + pos);
                    }
                    String key = parseString();
                    skipWhitespace();
                    expect(':');
                    Object val = parseValue();
                    map.put(key, val);
                    skipWhitespace();
                    if (peek(',')) {
                        pos++;
                    } else if (peek('}')) {
                        pos++;
                        return map;
                    } else {
                        throw new IllegalArgumentException("Expected ',' or '}' at " + pos);
                    }
                }
            } finally {
                depth--;
            }
        }

        List<Object> parseArray() {
            if (++depth > MAX_JSON_DEPTH) {
                throw new IllegalArgumentException("JSON nesting too deep");
            }
            try {
                expect('[');
                List<Object> list = new ArrayList<>();
                skipWhitespace();
                if (peek(']')) {
                    pos++;
                    return list;
                }
                while (true) {
                    list.add(parseValue());
                    skipWhitespace();
                    if (peek(',')) {
                        pos++;
                    } else if (peek(']')) {
                        pos++;
                        return list;
                    } else {
                        throw new IllegalArgumentException("Expected ',' or ']' at " + pos);
                    }
                }
            } finally {
                depth--;
            }
        }

        String parseString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= len) throw new IllegalArgumentException("Unterminated escape");
                    char esc = s.charAt(pos++);
                    switch (esc) {
                        case '"', '\\', '/' -> sb.append(esc);
                        case 'b' -> sb.append('\b');
                        case 'f' -> sb.append('\f');
                        case 'n' -> sb.append('\n');
                        case 'r' -> sb.append('\r');
                        case 't' -> sb.append('\t');
                        case 'u' -> {
                            if (pos + 4 > len) throw new IllegalArgumentException("Invalid unicode escape");
                            int code = Integer.parseInt(s.substring(pos, pos + 4), 16);
                            pos += 4;
                            sb.append((char) code);
                        }
                        default -> throw new IllegalArgumentException("Invalid escape '\\" + esc + "'");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated JSON string");
        }

        Boolean parseBoolean() {
            if (s.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (s.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            throw new IllegalArgumentException("Invalid boolean at " + pos);
        }

        Object parseNull() {
            if (s.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            throw new IllegalArgumentException("Invalid null at " + pos);
        }

        Number parseNumber() {
            int start = pos;
            boolean isFloat = false;
            if (peek('-')) pos++;
            if (pos >= len) throw new IllegalArgumentException("Invalid number");
            while (pos < len && Character.isDigit(s.charAt(pos))) pos++;
            if (pos < len && s.charAt(pos) == '.') {
                isFloat = true;
                pos++;
                if (pos >= len || !Character.isDigit(s.charAt(pos))) {
                    throw new IllegalArgumentException("Invalid fraction at " + pos);
                }
                while (pos < len && Character.isDigit(s.charAt(pos))) pos++;
            }
            if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                isFloat = true;
                pos++;
                if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                if (pos >= len || !Character.isDigit(s.charAt(pos))) {
                    throw new IllegalArgumentException("Invalid exponent at " + pos);
                }
                while (pos < len && Character.isDigit(s.charAt(pos))) pos++;
            }
            String numStr = s.substring(start, pos);
            try {
                if (isFloat) return Double.parseDouble(numStr);
                return Long.parseLong(numStr);
            } catch (NumberFormatException ex) {
                return Double.parseDouble(numStr);
            }
        }

        boolean peek(char ch) {
            return pos < len && s.charAt(pos) == ch;
        }

        void expect(char ch) {
            if (pos >= len || s.charAt(pos) != ch) {
                throw new IllegalArgumentException("Expected '" + ch + "' at " + pos);
            }
            pos++;
        }
    }
}
