package proton.core;

import java.io.File;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

public final class MemoryVault {
    public static final int MAX_NON_PINNED = 100;
    public static final int MAX_INJECT_ITEMS = 10;
    public static final int MAX_INJECT_CHARS = 1080;
    public static final String CAT_PREF = "PREFERENCE";
    public static final String CAT_FACT = "FACT";
    public static final String CAT_WORK = "WORKFLOW";

    public static volatile boolean enabled = AppState.Prefs.getBool("memory.adaptive", true);
    public static volatile File dirOverride = null;
    public static volatile Supplier<List<String>> legacyFactsSupplier;
    private static List<MemoryEntry> cache = null;
    private static long seq = 0L;

    public static final class MemoryEntry {
        public String id;
        public String category;
        public String content;
        public long createdAt;
        public long lastUsedAt;
        public boolean pinned;

        public MemoryEntry(String id, String category, String content, long createdAt, long lastUsedAt, boolean pinned) {
            this.id = id;
            this.category = normalizeCat(category);
            this.content = content == null ? "" : content.trim();
            this.createdAt = createdAt;
            this.lastUsedAt = lastUsedAt;
            this.pinned = pinned;
        }
    }

    private MemoryVault() {}

    public static void setEnabled(boolean on) {
        enabled = on;
        AppState.Prefs.setBool("memory.adaptive", on);
    }

    public static File memoryFile() {
        File dir = dirOverride != null ? dirOverride : AppState.PROTON_DIR;
        return new File(dir, "memory.json");
    }

    public static String normalizeCat(String raw) {
        String s = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (s.startsWith("PREF")) return CAT_PREF;
        if (s.startsWith("WORK")) return CAT_WORK;
        return CAT_FACT;
    }

    public static String shortBadge(String cat) {
        String c = normalizeCat(cat);
        if (CAT_PREF.equals(c)) return "PREF";
        if (CAT_WORK.equals(c)) return "WORKFLOW";
        return "FACT";
    }

    private static final Pattern SECRET_RX = Pattern.compile(
        "(?i)(?:"
        + "\\b(?:AIza[0-9A-Za-z_\\-]{16,}|sk-(?:proj-|or-v1-)?[0-9A-Za-z_\\-]{16,}|ghp_[0-9A-Za-z]{16,}|github_pat_[0-9A-Za-z_]{16,}|xox[baprs]-[0-9A-Za-z\\-]{10,})\\b"
        + "|\\beyJ[0-9A-Za-z_\\-]{10,}\\.[0-9A-Za-z_\\-]{10,}\\.[0-9A-Za-z_\\-]{8,}\\b"
        + "|\\bbearer\\s+[0-9A-Za-z._\\-]{12,}\\b"
        + "|\\b(?:password|passcode|passphrase|pin\\s*code|cvv|cvc|otp|one[-\\s]?time\\s*(?:password|code)|api[-\\s_]?key|access[-\\s_]?token|secret[-\\s_]?key|private[-\\s_]?key|bank\\s*account|routing\\s*number|credit\\s*card\\s*number|debit\\s*card\\s*number)\\b(?:\\s*(?:is|are|=|:)\\s*\\S+|.*)"
        + "|\\b(?:\\d{4}[-\\s]){3}\\d{4}\\b"
        + ")");

    public static boolean containsSecret(String text) {
        if (text == null || text.trim().isEmpty()) return false;
        return SECRET_RX.matcher(text).find();
    }

    public static String inferCategory(String text) {
        String lo = text == null ? "" : text.toLowerCase(Locale.ROOT);
        if (lo.matches(".*\\b(workspace|project|repo|repository|folder|directory|workflow|routine|always run|when i|build command|script|deploy|editor|ide|terminal|path is)\\b.*")
                || lo.matches(".*[a-z]:\\\\.*")) {
            return CAT_WORK;
        }
        if (lo.matches(".*\\b(prefer|favorite|favourite|default|like to|use |theme|browser|dark mode|concise|brief|short|style|language|voice|tone|call me)\\b.*")) {
            return CAT_PREF;
        }
        return CAT_FACT;
    }

    private static String normKey(String s) {
        return (s == null ? "" : s).toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", " ").replaceAll("\\s+", " ").trim();
    }

    private static Set<String> tokenSet(String s) {
        Set<String> set = new HashSet<>();
        for (String w : normKey(s).split(" ")) {
            if (w.length() >= 3) set.add(w);
        }
        return set;
    }

    private static double overlapRatio(String a, String b) {
        Set<String> sa = tokenSet(a), sb = tokenSet(b);
        if (sa.isEmpty() || sb.isEmpty()) return 0.0;
        int inter = 0;
        for (String w : sa) if (sb.contains(w)) inter++;
        int union = sa.size() + sb.size() - inter;
        return union == 0 ? 0.0 : (double) inter / (double) union;
    }

    private static synchronized List<MemoryEntry> loadLocked() {
        if (cache != null) return cache;
        List<MemoryEntry> list = new ArrayList<>();
        File f = memoryFile();
        AppState.JsonBridge jb = AppState.jsonBridge;
        if (f.isFile() && jb != null) {
            try {
                Map<String, Object> root = jb.readMap(f);
                Object arr = root == null ? null : root.get("entries");
                if (arr instanceof List) {
                    long now = System.currentTimeMillis();
                    for (Object o : (List<?>) arr) {
                        if (!(o instanceof Map)) continue;
                        Map<?, ?> m = (Map<?, ?>) o;
                        String content = m.get("content") == null ? "" : m.get("content").toString().trim();
                        if (content.isEmpty() || containsSecret(content)) continue;
                        String id = m.get("id") == null ? nextId(now) : m.get("id").toString();
                        String cat = m.get("category") == null ? inferCategory(content) : m.get("category").toString();
                        long ca = m.get("createdAt") instanceof Number ? ((Number) m.get("createdAt")).longValue() : now;
                        long lu = m.get("lastUsedAt") instanceof Number ? ((Number) m.get("lastUsedAt")).longValue() : ca;
                        boolean pin = Boolean.TRUE.equals(m.get("pinned"));
                        list.add(new MemoryEntry(id, cat, content, ca, lu, pin));
                    }
                }
            } catch (Throwable ignored) {}
        } else if (dirOverride == null) {
            try {
                Supplier<List<String>> sup = legacyFactsSupplier;
                List<String> facts = sup != null ? sup.get() : null;
                if (facts != null) {
                    long now = System.currentTimeMillis();
                    for (String fact : facts) {
                        if (fact != null && !fact.trim().isEmpty() && !containsSecret(fact)) {
                            list.add(new MemoryEntry(nextId(now), inferCategory(fact), fact.trim(), now, now, false));
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }
        cache = list;
        return cache;
    }

    private static synchronized void saveLocked() {
        AppState.JsonBridge jb = AppState.jsonBridge;
        if (jb == null) return;
        try {
            List<MemoryEntry> list = loadLocked();
            File f = memoryFile();
            if (f.getParentFile() != null && !f.getParentFile().isDirectory()) {
                f.getParentFile().mkdirs();
            }
            Map<String, Object> root = new LinkedHashMap<>();
            root.put("version", 1);
            List<Map<String, Object>> arr = new ArrayList<>();
            for (MemoryEntry e : list) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", e.id);
                m.put("category", e.category);
                m.put("content", e.content);
                m.put("createdAt", e.createdAt);
                m.put("lastUsedAt", e.lastUsedAt);
                m.put("pinned", e.pinned);
                arr.add(m);
            }
            root.put("entries", arr);
            jb.saveMap(f, root);
        } catch (Throwable ignored) {}
    }

    private static synchronized String nextId(long ts) {
        return "mem_" + ts + "_" + (++seq);
    }

    public static synchronized void reloadForTest() {
        cache = null;
    }

    public static synchronized int count() {
        return loadLocked().size();
    }

    public static synchronized List<MemoryEntry> listAll() {
        List<MemoryEntry> list = loadLocked();
        List<MemoryEntry> copy = new ArrayList<>(list.size());
        for (MemoryEntry e : list) {
            copy.add(new MemoryEntry(e.id, e.category, e.content, e.createdAt, e.lastUsedAt, e.pinned));
        }
        copy.sort((a, b) -> {
            if (a.pinned != b.pinned) return a.pinned ? -1 : 1;
            return Long.compare(b.lastUsedAt, a.lastUsedAt);
        });
        return copy;
    }

    /** Adds or refreshes an entry; blocks secrets, deduplicates, and caps non-pinned items at 100. */
    public static synchronized MemoryEntry add(String category, String content, boolean pinned) {
        if (content == null) return null;
        String clean = content.trim().replaceAll("\\s+", " ");
        if (clean.length() < 3 || clean.length() > 320 || containsSecret(clean)) return null;
        String cat = (category == null || category.trim().isEmpty()) ? inferCategory(clean) : normalizeCat(category);
        List<MemoryEntry> list = loadLocked();
        long now = System.currentTimeMillis();
        String nk = normKey(clean);
        for (MemoryEntry e : list) {
            if (normKey(e.content).equals(nk)
                    || (e.category.equals(cat) && overlapRatio(e.content, clean) >= 0.80)) {
                e.content = clean;
                e.lastUsedAt = now;
                if (pinned) e.pinned = true;
                saveLocked();
                return e;
            }
        }
        MemoryEntry entry = new MemoryEntry(nextId(now), cat, clean, now, now, pinned);
        list.add(entry);
        pruneNonPinnedLocked(list);
        saveLocked();
        return entry;
    }

    private static void pruneNonPinnedLocked(List<MemoryEntry> list) {
        int nonPinned = 0;
        for (MemoryEntry e : list) if (!e.pinned) nonPinned++;
        while (nonPinned > MAX_NON_PINNED) {
            int oldestIdx = -1;
            long oldestTs = Long.MAX_VALUE;
            for (int i = 0; i < list.size(); i++) {
                MemoryEntry e = list.get(i);
                if (!e.pinned && e.lastUsedAt < oldestTs) {
                    oldestTs = e.lastUsedAt;
                    oldestIdx = i;
                }
            }
            if (oldestIdx < 0) break;
            list.remove(oldestIdx);
            nonPinned--;
        }
    }

    public static synchronized boolean addQuiet(String category, String content) {
        if (!enabled) return false;
        return add(category, content, false) != null;
    }

    public static synchronized boolean deleteById(String id) {
        if (id == null || id.isEmpty()) return false;
        List<MemoryEntry> list = loadLocked();
        boolean removed = list.removeIf(e -> id.equals(e.id));
        if (removed) saveLocked();
        return removed;
    }

    public static synchronized boolean togglePin(String id) {
        if (id == null || id.isEmpty()) return false;
        for (MemoryEntry e : loadLocked()) {
            if (id.equals(e.id)) {
                e.pinned = !e.pinned;
                e.lastUsedAt = System.currentTimeMillis();
                saveLocked();
                return true;
            }
        }
        return false;
    }

    public static synchronized int forget(String phrase) {
        if (phrase == null || phrase.trim().isEmpty()) return 0;
        List<MemoryEntry> list = loadLocked();
        int before = list.size();
        String w = phrase.trim().toLowerCase(Locale.ROOT);
        if (w.matches("everything|all|it all|everything about me|all of it|all memories|memory")) {
            list.clear();
        } else {
            list.removeIf(e -> e.content.toLowerCase(Locale.ROOT).contains(w));
        }
        if (list.size() != before) saveLocked();
        return before - list.size();
    }

    public static synchronized void clearAll() {
        List<MemoryEntry> list = loadLocked();
        list.clear();
        saveLocked();
    }

    /** Returns up to 10 ranked memory bullets (<= ~300 tokens) for prompt injection. */
    public static synchronized String promptBlock(String query) {
        if (!enabled) return "";
        List<MemoryEntry> list = loadLocked();
        if (list.isEmpty()) return "";
        long now = System.currentTimeMillis();
        Set<String> qToks = tokenSet(query);

        List<MemoryEntry> ranked = new ArrayList<>(list);
        ranked.sort((a, b) -> {
            double sa = scoreEntry(a, qToks, now);
            double sb = scoreEntry(b, qToks, now);
            return Double.compare(sb, sa);
        });

        StringBuilder sb = new StringBuilder("- ADAPTIVE LONG-TERM MEMORY:\n");
        int count = 0;
        for (MemoryEntry e : ranked) {
            if (count >= MAX_INJECT_ITEMS) break;
            String text = e.content.length() > 120 ? e.content.substring(0, 117) + "..." : e.content;
            String line = "  * [" + shortBadge(e.category) + "] " + text + "\n";
            if (sb.length() + line.length() > MAX_INJECT_CHARS) break;
            sb.append(line);
            count++;
        }
        return count == 0 ? "" : sb.toString();
    }

    private static double scoreEntry(MemoryEntry e, Set<String> qToks, long now) {
        double s = e.pinned ? 1000.0 : 0.0;
        if (!qToks.isEmpty()) {
            Set<String> eToks = tokenSet(e.content);
            int hit = 0;
            for (String t : qToks) if (eToks.contains(t)) hit++;
            s += hit * 60.0;
        }
        double ageDays = Math.max(0.0, (now - e.lastUsedAt) / 86_400_000.0);
        s += Math.max(0.0, 10.0 - Math.min(10.0, ageDays * 0.5));
        return s;
    }
}
