package proton.automation;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import proton.ai.*;
import proton.ui.UiWidgets;

public final class RoutineEngine {

    private static final Pattern CREATE_RX_1 = Pattern.compile(
        "(?i)^(?:please\\s+)?(?:create|make|build|add|save|set\\s+up)\\s+(?:a\\s+|an\\s+)?([a-z0-9][a-z0-9 _-]{1,36}?)\\s+(?:workspace\\s+)?routine\\s+(?:that|which|to|:)\\s+(.+)$");
    private static final Pattern CREATE_RX_2 = Pattern.compile(
        "(?i)^(?:please\\s+)?(?:create|make|build|add|save|set\\s+up)\\s+(?:a\\s+|an\\s+)?(?:workspace\\s+)?routine\\s+(?:called|named)?\\s*([a-z0-9][a-z0-9 _-]{1,36}?)\\s*(?:that|which|to|:)\\s+(.+)$");

    private RoutineEngine() {}

    private static String str(Object o) { return o == null ? "" : o.toString().trim(); }
    private static boolean truthy(Object o) {
        if (o instanceof Boolean) return (Boolean) o;
        return o != null && "true".equalsIgnoreCase(o.toString().trim());
    }
    private static double numVal(Object o, double d) {
        if (o instanceof Number) return ((Number) o).doubleValue();
        try { return o == null ? d : Double.parseDouble(o.toString()); } catch (Exception e) { return d; }
    }

    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> stepsOf(Map<String, Object> spec) {
        if (spec == null) return Collections.emptyList();
        Object st = spec.get("steps");
        if (!(st instanceof List)) return Collections.emptyList();
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : (List<?>) st) {
            if (o instanceof Map) out.add((Map<String, Object>) o);
        }
        return out;
    }

    public static Map<String, Object> createFromPrompt(String prompt) {
        if (prompt == null) return null;
        String clean = prompt.trim().replaceAll("[.!?]+$", "").trim();
        Matcher m = CREATE_RX_1.matcher(clean);
        if (!m.matches()) {
            m = CREATE_RX_2.matcher(clean);
            if (!m.matches()) return null;
        }
        String rawTitle = m.group(1).trim();
        String rawBody = m.group(2).trim();
        if (rawTitle.isEmpty() || rawBody.isEmpty()) return null;

        List<Map<String, Object>> steps = parseStepClauses(rawBody);
        if (steps.isEmpty()) return null;

        String title = capWords(rawTitle);
        String name = SkillStore.clean(title);
        if (name.isEmpty()) name = "routine_" + Integer.toHexString(title.hashCode() & 0xffff);

        StringBuilder desc = new StringBuilder();
        for (int i = 0; i < steps.size(); i++) {
            if (i > 0) desc.append(" \u00B7 ");
            desc.append(describeStep(steps.get(i)));
        }
        String lowerTitle = title.toLowerCase(Locale.ROOT);
        List<String> triggers = new ArrayList<>();
        triggers.add(lowerTitle);
        triggers.add("start " + lowerTitle);
        triggers.add("run " + lowerTitle);
        triggers.add("activate " + lowerTitle);

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("name", name);
        spec.put("title", title);
        spec.put("type", "routine");
        spec.put("mode", "routine");
        spec.put("description", desc.toString());
        spec.put("triggers", triggers);
        spec.put("steps", steps);
        spec.put("approved", true);
        spec.put("enabled", true);
        spec.put("created", ProtonMemory.now());
        spec.put("runs", 0L);
        try {
            SkillStore.saveSpec(spec);
            return spec;
        } catch (Throwable t) {
            return null;
        }
    }

    private static List<Map<String, Object>> parseStepClauses(String body) {
        String[] parts = body.split("(?i)\\s*(?:,\\s*and\\s+|,\\s*then\\s+|\\s+and\\s+then\\s+|\\s*;\\s*|\\s*,\\s*|\\s+then\\s+|\\s+and\\s+)\\s*");
        List<Map<String, Object>> steps = new ArrayList<>();
        for (String p : parts) {
            Map<String, Object> st = parseSingleClause(p);
            if (st != null) steps.add(st);
        }
        return steps;
    }

    private static Map<String, Object> parseSingleClause(String rawClause) {
        if (rawClause == null) return null;
        String c = rawClause.trim().replaceFirst("^(?:it\\s+)?(?:also\\s+)?", "");
        String low = c.toLowerCase(Locale.ROOT).trim();
        if (low.isEmpty()) return null;

        if (low.matches("^(?:mute|mutes?)(?:\\s+(?:the\\s+)?(?:audio|volume|sound|mic))?$")) {
            return step("mute", "");
        }
        if (low.matches("^(?:unmute|unmutes?)(?:\\s+(?:the\\s+)?(?:audio|volume|sound))?$")) {
            return step("unmute", "");
        }
        Matcher bm = Pattern.compile(
                "(?i)(?:sets?|dims?|adjusts?|changes?|turns?)?\\s*(?:the\\s+)?(?:screen\\s+)?brightness(?:\\s+(?:to|at))?\\s+(\\d{1,3})\\s*%?$|"
              + "(?i)^dims?\\s+(?:the\\s+)?(?:screen\\s+)?(?:to\\s+)?(\\d{1,3})\\s*%?$").matcher(low);
        if (bm.find()) {
            String val = bm.group(1) != null ? bm.group(1) : bm.group(2);
            return step("brightness", val);
        }
        if (low.matches(".*\\bdim\\s+(?:the\\s+)?screen\\b.*")) {
            return step("brightness", "50");
        }
        Matcher vm = Pattern.compile(
                "(?i)(?:sets?|adjusts?|changes?|turns?)?\\s*(?:the\\s+)?(?:system\\s+)?volume(?:\\s+(?:to|at))?\\s+(\\d{1,3})\\s*%?$").matcher(low);
        if (vm.find()) {
            return step("volume", vm.group(1));
        }
        if (low.matches(".*\\b(?:organize|organizes?|clean\\s*up|tidy(?:\\s+up)?)\\s+(?:my\\s+)?downloads.*")) {
            return step("organize", "Downloads");
        }
        if (low.matches(".*\\b(?:organize|organizes?|clean\\s*up|tidy(?:\\s+up)?)\\s+(?:my\\s+)?desktop.*")) {
            return step("organize", "Desktop");
        }
        Matcher cm = Pattern.compile(
                "(?i)^(?:closes?|quits?|kills?|stops?|ends?|exits?)\\s+(?:the\\s+)?(.+)$").matcher(c);
        if (cm.matches()) {
            String tgt = cm.group(1).trim();
            if (!tgt.isEmpty()) return step("closeapp", tgt);
        }
        Matcher om = Pattern.compile(
                "(?i)^(?:opens?|launches?|starts?|goes?\\s+to|visits?)\\s+(.+)$").matcher(c);
        if (om.matches()) {
            String tgt = om.group(1).trim();
            if (tgt.matches("(?i)^(?:https?://.+|[a-z0-9-]+\\.(?:com|org|net|io|dev|ai|edu|gov|co)(?:/.*)?)$")) {
                if (!tgt.toLowerCase(Locale.ROOT).startsWith("http")) tgt = "https://" + tgt;
                return step("openurl", tgt);
            }
            if (!tgt.isEmpty()) return step("openapp", tgt);
        }
        Matcher sm = Pattern.compile(
                "(?i)^(?:runs?|executes?)\\s+(?:the\\s+command\\s+)?(.+)$").matcher(c);
        if (sm.matches()) {
            String tgt = sm.group(1).trim().replaceFirst("(?i)\\s+(?:in|using)\\s+(?:the\\s+)?(?:terminal|powershell|cmd)$", "").trim();
            if (!tgt.isEmpty()) return step("shell", tgt);
        }
        return null;
    }

    private static Map<String, Object> step(String action, String target) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("action", action);
        m.put("target", target == null ? "" : target);
        return m;
    }

    private static String describeStep(Map<String, Object> st) {
        String a = str(st.get("action"));
        String t = str(st.get("target"));
        switch (a) {
            case "mute": return "Mute audio";
            case "unmute": return "Unmute audio";
            case "brightness": return "Brightness " + t + "%";
            case "volume": return "Volume " + t + "%";
            case "organize": return "Organize " + (t.isEmpty() ? "Downloads" : t);
            case "closeapp": return "Close " + t;
            case "openurl": return "Open " + t.replaceFirst("^https?://", "");
            case "openapp": return "Open " + t;
            case "shell": return "Run `" + t + "`";
            default: return a + (t.isEmpty() ? "" : " " + t);
        }
    }

    private static String capWords(String s) {
        String[] ws = s.trim().split("\\s+");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < ws.length; i++) {
            if (ws[i].isEmpty()) continue;
            if (sb.length() > 0) sb.append(' ');
            sb.append(Character.toUpperCase(ws[i].charAt(0))).append(ws[i].substring(1));
        }
        return sb.toString();
    }

    public static Map<String, Object> matchLaunch(String userText) {
        if (userText == null) return null;
        String norm = userText.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").trim()
                .replaceFirst("^(?:please|hey|ok|okay)\\s+", "")
                .replaceFirst("^(?:proton)\\s+", "");
        if (norm.isEmpty()) return null;
        if (norm.matches("^(?:create|make|build|delete|remove)\\b.*")) return null;
        String stripped = norm.replaceFirst("^(?:start|run|activate|launch|enable|open)\\s+", "")
                .replaceAll("\\s+routine$", "").trim();
        List<Map<String, Object>> list = SkillStore.listByKind("routine");
        for (Map<String, Object> sp : list) {
            String rawSlug = str(sp.get("name"));
            String slug = SkillStore.clean(rawSlug).replace('_', ' ');
            String title = str(sp.get("title")).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9 ]", " ").replaceAll("\\s+", " ").trim();
            if (norm.equals(slug) || norm.equals(title) || stripped.equals(slug) || stripped.equals(title)) {
                return sp;
            }
            if (norm.matches("^(?:start|run|activate|launch|enable)\\s+.+") && !stripped.isEmpty()) {
                if (title.contains(stripped) && stripped.length() >= 4) return sp;
            }
        }
        return null;
    }

    public static String run(Map<String, Object> spec, Object brain, Consumer<String> progressCb) {
        if (spec == null) return "I couldn't find that routine.";
        String title = str(spec.get("title"));
        String name = str(spec.get("name"));
        if (spec.get("enabled") != null && !truthy(spec.get("enabled"))) {
            return title + " is paused. Toggle it on in Skills to run it.";
        }
        List<Map<String, Object>> steps = stepsOf(spec);
        if (steps.isEmpty()) return title + " has no steps configured.";

        System.out.println("[proton] routine (0 tokens): " + title + " (" + steps.size() + " steps)");
        Brain b = brain instanceof Brain ? (Brain) brain : null;
        List<String> notes = new ArrayList<>();
        for (int i = 0; i < steps.size(); i++) {
            Map<String, Object> st = steps.get(i);
            String act = str(st.get("action")).toLowerCase(Locale.ROOT);
            String tgt = str(st.get("target"));
            if (progressCb != null) {
                progressCb.accept((i + 1) + "/" + steps.size() + " \u00B7 " + describeStep(st));
            }
            try {
                switch (act) {
                    case "mute":
                        notes.add(SystemKit.setMute(true));
                        break;
                    case "unmute":
                        notes.add(SystemKit.setMute(false));
                        break;
                    case "volume": {
                        if ("up".equalsIgnoreCase(tgt)) notes.add(SystemKit.adjustVolume(12));
                        else if ("down".equalsIgnoreCase(tgt)) notes.add(SystemKit.adjustVolume(-12));
                        else notes.add(SystemKit.setVolumePct(Integer.parseInt(tgt.replaceAll("[^0-9]", ""))));
                        break;
                    }
                    case "brightness": {
                        if ("up".equalsIgnoreCase(tgt)) notes.add(SystemKit.adjustBrightness(15));
                        else if ("down".equalsIgnoreCase(tgt)) notes.add(SystemKit.adjustBrightness(-15));
                        else notes.add(SystemKit.setBrightness(Integer.parseInt(tgt.replaceAll("[^0-9]", ""))));
                        break;
                    }
                    case "organize":
                        notes.add(FileOrganizer.organize(tgt.isEmpty() ? "Downloads" : tgt).summaryText);
                        break;
                    case "closeapp": {
                        if (SystemKit.isProtectedProcess(tgt, -1)) {
                            notes.add("Skipped protected process " + tgt + ".");
                        } else {
                            notes.add(SystemKit.killProcess(tgt).message);
                        }
                        break;
                    }
                    case "openapp":
                        if (b != null) notes.add(b.runAction("openapp", tgt, title));
                        else notes.add(Brain.AppIndex.open(tgt, tgt));
                        break;
                    case "openurl":
                        if (b != null) notes.add(b.actOpenUrl(tgt));
                        break;
                    case "shell":
                        if (b != null) {
                            TerminalRunner.ExecResult er = b.runShellViaTerminal(tgt, true);
                            notes.add(er.exitCode == 0 ? ("Ran " + tgt) : (tgt + " exited " + er.exitCode));
                        }
                        break;
                    case "wait": {
                        long ms = Math.max(50L, Math.min(10000L, Long.parseLong(tgt.replaceAll("[^0-9]", ""))));
                        Thread.sleep(ms);
                        break;
                    }
                    default:
                        if (b != null) notes.add(b.runAction(act, tgt, title));
                        break;
                }
            } catch (Throwable ex) {
                notes.add(act + " failed");
            }
        }
        SkillStore.touch(name);
        return title + " complete (" + steps.size() + (steps.size() == 1 ? " step)." : " steps).");
    }

    public static final class TriggerMonitor {
        public static final long POLL_SEC = 20L;
        public static final long COOLDOWN_MS = 15L * 60L * 1000L;

        private static final ScheduledExecutorService SCHED =
                Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "proton-trigger-monitor");
                    t.setDaemon(true);
                    return t;
                });
        private static volatile ScheduledFuture<?> task;
        private static final ConcurrentHashMap<String, Long> lastFiredAt = new ConcurrentHashMap<>();
        private static final ConcurrentHashMap<String, Integer> cpuStreak = new ConcurrentHashMap<>();
        private static volatile Consumer<String> actionCallback;

        private TriggerMonitor() {}

        public static void start(Consumer<String> onToastAction) {
            actionCallback = onToastAction;
            if (task != null && !task.isCancelled()) return;
            task = SCHED.scheduleWithFixedDelay(() -> {
                try { pollOnce(false); } catch (Throwable ignored) {}
            }, 6L, POLL_SEC, TimeUnit.SECONDS);
        }

        public static void stop() {
            ScheduledFuture<?> f = task;
            task = null;
            if (f != null) f.cancel(true);
        }

        public static void resetState(String name) {
            if (name == null) return;
            lastFiredAt.remove(name);
            cpuStreak.remove(name);
        }

        public static long cooldownRemainingMs(String name) {
            Long at = lastFiredAt.get(name);
            if (at == null) return 0L;
            long left = COOLDOWN_MS - (System.currentTimeMillis() - at);
            return Math.max(0L, left);
        }

        public static void pollOnce(boolean ignoreIntervalGuard) {
            List<Map<String, Object>> triggers = SkillStore.listByKind("trigger");
            boolean anyEnabled = false;
            for (Map<String, Object> sp : triggers) {
                if (truthy(sp.get("approved")) && (sp.get("enabled") == null || truthy(sp.get("enabled")))) {
                    anyEnabled = true;
                    break;
                }
            }
            if (!anyEnabled) return; // Zero OS/WMI work when no triggers are enabled.

            SystemKit.HealthSnapshot health = null;
            SystemKit.BatteryInfo battery = null;
            Integer downloadsCount = null;
            long now = System.currentTimeMillis();

            for (Map<String, Object> sp : triggers) {
                if (!truthy(sp.get("approved"))) continue;
                if (sp.get("enabled") != null && !truthy(sp.get("enabled"))) continue;
                String name = str(sp.get("name"));
                String kind = str(sp.get("triggerKind")).toLowerCase(Locale.ROOT);
                double thr = numVal(sp.get("threshold"), defaultThreshold(kind));

                boolean met = false;
                String title = str(sp.get("title"));
                String detail = "";
                String actLabel = "";
                String actId = "";
                int severity = 1; // 1 = amber, 2 = crimson

                if ("battery_low".equals(kind)) {
                    if (battery == null) battery = SystemKit.getBattery();
                    met = battery.hasBattery && !battery.charging && battery.pct < thr;
                    if (met) {
                        title = "Battery at " + battery.pct + "%";
                        detail = "Below " + Math.round(thr) + "% threshold on battery power";
                        actLabel = "Dim 40%";
                        actId = "dim_40";
                        severity = 2;
                    }
                } else if ("ram_high".equals(kind)) {
                    if (health == null) health = SystemKit.getFastHealth(false, false);
                    met = health.ramPct > thr;
                    if (met) {
                        title = String.format(Locale.ENGLISH, "RAM at %.0f%%", health.ramPct);
                        detail = String.format(Locale.ENGLISH, "%.1f / %.1f GB in use (>%.0f%%)", health.ramUsedGb, health.ramTotalGb, thr);
                        actLabel = "Inspect";
                        actId = "inspect_ram";
                        severity = health.ramPct > 90 ? 2 : 1;
                    }
                } else if ("cpu_high".equals(kind)) {
                    if (health == null) health = SystemKit.getFastHealth(false, false);
                    if (health.cpuPct > thr) {
                        int st = cpuStreak.getOrDefault(name, 0) + 1;
                        cpuStreak.put(name, st);
                        met = ignoreIntervalGuard || st >= 2;
                        if (met) {
                            title = String.format(Locale.ENGLISH, "CPU at %.0f%%", health.cpuPct);
                            detail = String.format(Locale.ENGLISH, "Sustained CPU load above %.0f%%", thr);
                            actLabel = "Inspect";
                            actId = "inspect_cpu";
                            severity = 2;
                        }
                    } else {
                        cpuStreak.put(name, 0);
                        met = false;
                    }
                } else if ("downloads_clutter".equals(kind)) {
                    if (downloadsCount == null) downloadsCount = FileOrganizer.countLooseFiles("Downloads");
                    met = downloadsCount >= (int) Math.round(thr);
                    if (met) {
                        title = downloadsCount + " loose files in Downloads";
                        detail = "Above tidy threshold (" + (int) Math.round(thr) + "+ files)";
                        actLabel = "Organize";
                        actId = "organize_downloads";
                        severity = 1;
                    }
                }

                if (!met) {
                    lastFiredAt.remove(name); // Reset cooldown once the condition clears.
                    continue;
                }
                Long prev = lastFiredAt.get(name);
                if (!ignoreIntervalGuard && prev != null && (now - prev) < COOLDOWN_MS) {
                    continue;
                }
                lastFiredAt.put(name, now);
                SkillStore.touch(name);
                System.out.println("[proton] proactive trigger fired: " + name + " (" + detail + ")");
                final String fActId = actId;
                UiWidgets.showProactiveToast(title, detail, actLabel, severity, () -> {
                    Consumer<String> cb = actionCallback;
                    if (cb != null && !fActId.isEmpty()) cb.accept(fActId);
                });
            }
        }

        private static double defaultThreshold(String kind) {
            switch (kind) {
                case "battery_low": return 20.0;
                case "ram_high": return 85.0;
                case "cpu_high": return 90.0;
                case "downloads_clutter": return 8.0;
                default: return 85.0;
            }
        }

        public static Map<String, Object> createFromPrompt(String prompt) {
            if (prompt == null) return null;
            String low = prompt.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
            boolean isTrigIntent = low.matches(".*\\b(?:warn|alert|notify|remind|tell|ping)\\s+me\\b.*\\b(?:when|if|whenever)\\b.*")
                    || low.matches(".*\\bcreate\\s+(?:a\\s+)?trigger\\b.*");
            if (!isTrigIntent) return null;

            String kind = null;
            double thr = 0;
            String title = "";
            String desc = "";

            Matcher numM = Pattern.compile("(\\d{1,3})").matcher(low);
            int parsedNum = numM.find() ? Integer.parseInt(numM.group(1)) : -1;

            if (low.contains("battery") && (low.contains("below") || low.contains("under") || low.contains("less") || low.contains("drop") || low.contains("low"))) {
                kind = "battery_low";
                thr = parsedNum >= 1 && parsedNum <= 99 ? parsedNum : 20;
                title = "Low Battery Alert (< " + (int) thr + "%)";
                desc = "Alert when battery drops below " + (int) thr + "%";
            } else if (low.contains("ram") || low.contains("memory")) {
                kind = "ram_high";
                thr = parsedNum >= 1 && parsedNum <= 99 ? parsedNum : 85;
                title = "High RAM Alert (> " + (int) thr + "%)";
                desc = "Alert when RAM exceeds " + (int) thr + "%";
            } else if (low.contains("cpu") || low.contains("processor")) {
                kind = "cpu_high";
                thr = parsedNum >= 1 && parsedNum <= 99 ? parsedNum : 90;
                title = "High CPU Alert (> " + (int) thr + "%)";
                desc = "Alert when CPU stays above " + (int) thr + "%";
            } else if (low.contains("download") && (low.contains("messy") || low.contains("clutter") || low.contains("loose") || low.contains("file") || low.contains("more than"))) {
                kind = "downloads_clutter";
                thr = parsedNum >= 1 && parsedNum <= 500 ? parsedNum : 8;
                title = "Downloads Clutter (>= " + (int) thr + " files)";
                desc = "Remind when Downloads reaches " + (int) thr + "+ loose files";
            }
            if (kind == null) return null;

            String name = "trigger_" + kind + "_" + (int) thr;
            Map<String, Object> spec = new LinkedHashMap<>();
            spec.put("name", name);
            spec.put("title", title);
            spec.put("type", "trigger");
            spec.put("mode", "trigger");
            spec.put("triggerKind", kind);
            spec.put("threshold", (long) thr);
            spec.put("description", desc);
            spec.put("triggers", Collections.singletonList(title.toLowerCase(Locale.ROOT)));
            spec.put("approved", true);
            spec.put("enabled", true);
            spec.put("created", ProtonMemory.now());
            spec.put("runs", 0L);
            try {
                SkillStore.saveSpec(spec);
                resetState(name);
                return spec;
            } catch (Throwable t) {
                return null;
            }
        }
    }
}
