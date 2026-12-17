package proton.automation;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import proton.core.AppState;

public final class FileOrganizer {
    private static final Set<String> IMAGES = new HashSet<>(Arrays.asList(
            "png", "jpg", "jpeg", "webp", "gif", "bmp", "svg", "ico"));
    private static final Set<String> DOCUMENTS = new HashSet<>(Arrays.asList(
            "pdf", "docx", "doc", "xlsx", "xls", "pptx", "ppt", "txt", "md", "csv"));
    private static final Set<String> CODE = new HashSet<>(Arrays.asList(
            "java", "py", "js", "ts", "html", "css", "c", "cpp", "h", "json", "xml", "sql", "bat", "ps1"));
    private static final Set<String> ARCHIVES = new HashSet<>(Arrays.asList(
            "zip", "rar", "7z", "tar", "gz"));
    private static final Set<String> MEDIA = new HashSet<>(Arrays.asList(
            "mp4", "mkv", "mov", "avi", "mp3", "wav", "flac"));
    private static final Set<String> INSTALLERS = new HashSet<>(Arrays.asList(
            "exe", "msi", "msix"));

    private FileOrganizer() {}

    public static File undoFile() {
        return new File(AppState.PROTON_DIR, "organize_undo.json");
    }

    public static final class OrganizeResult {
        public final String folderName;
        public final int totalMoved;
        public final Map<String, Integer> counts;
        public final boolean hasUndo;
        public final String summaryText;
        public OrganizeResult(String folderName, int totalMoved, Map<String, Integer> counts,
                              boolean hasUndo, String summaryText) {
            this.folderName = folderName;
            this.totalMoved = totalMoved;
            this.counts = counts;
            this.hasUndo = hasUndo;
            this.summaryText = summaryText;
        }
    }

    public static final class UndoResult {
        public final int restoredCount;
        public final String message;
        public UndoResult(int restoredCount, String message) {
            this.restoredCount = restoredCount;
            this.message = message;
        }
    }

    public static String categoryFor(String filename) {
        int dot = filename == null ? -1 : filename.lastIndexOf('.');
        String ext = (dot > 0 && dot < filename.length() - 1)
                ? filename.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
        if (IMAGES.contains(ext)) return "Images";
        if (DOCUMENTS.contains(ext)) return "Documents";
        if (CODE.contains(ext)) return "Code";
        if (ARCHIVES.contains(ext)) return "Archives";
        if (MEDIA.contains(ext)) return "Media";
        if (INSTALLERS.contains(ext)) return "Installers";
        return "Other";
    }

    private static File uniqueDest(File dir, String name) {
        File cand = new File(dir, name);
        if (!cand.exists()) return cand;
        int dot = name.lastIndexOf('.');
        String base = dot > 0 ? name.substring(0, dot) : name;
        String ext  = dot > 0 ? name.substring(dot) : "";
        for (int n = 1; n < 10000; n++) {
            File alt = new File(dir, base + " (" + n + ")" + ext);
            if (!alt.exists()) return alt;
        }
        return new File(dir, base + "_" + System.currentTimeMillis() + ext);
    }

    private static boolean isLooseOrganizableFile(File f) {
        if (f == null || !f.isFile()) return false;
        String nm = f.getName();
        String low = nm.toLowerCase(Locale.ROOT);
        if (nm.startsWith(".") || low.equals("desktop.ini") || low.equals("thumbs.db")) return false;
        if (low.endsWith(".lnk") || low.endsWith(".url")) return false;
        try { if (f.isHidden() || Files.isHidden(f.toPath())) return false; } catch (Throwable ignored) {}
        return true;
    }

    public static int countLooseFiles(String targetName) {
        boolean isDownloads = targetName != null && targetName.toLowerCase(Locale.ROOT).contains("download");
        String display = isDownloads ? "Downloads" : "Desktop";
        File root = new File(System.getProperty("user.home"), display);
        File[] children = root.isDirectory() ? root.listFiles() : null;
        if (children == null) return 0;
        int n = 0;
        for (File f : children) if (isLooseOrganizableFile(f)) n++;
        return n;
    }

    public static synchronized OrganizeResult organize(String targetName) {
        boolean isDownloads = targetName != null && targetName.toLowerCase(Locale.ROOT).contains("download");
        String display = isDownloads ? "Downloads" : "Desktop";
        File root = new File(System.getProperty("user.home"), display);
        if (!root.isDirectory()) {
            return new OrganizeResult(display, 0, Collections.emptyMap(), false,
                    "I couldn't find your " + display + " folder.");
        }
        File[] children = root.listFiles();
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<String[]> manifest = new ArrayList<>();
        if (children != null) {
            for (File f : children) {
                if (!isLooseOrganizableFile(f)) continue;
                String nm = f.getName();

                String cat = categoryFor(nm);
                File sub = new File(root, cat);
                if (!sub.isDirectory() && !sub.mkdirs()) continue;
                File dest = uniqueDest(sub, nm);
                try {
                    Files.move(f.toPath(), dest.toPath());
                    manifest.add(new String[]{f.getAbsolutePath(), dest.getAbsolutePath()});
                    counts.put(cat, counts.getOrDefault(cat, 0) + 1);
                } catch (Throwable ignored) {}
            }
        }
        int total = manifest.size();
        if (total > 0) {
            saveManifest(manifest);
        }
        String summary = total == 0
                ? "Your " + display + " folder is already tidy \u2014 no loose files needed organizing."
                : "Organized " + total + " file" + (total == 1 ? "" : "s") + " on your " + display + ".";
        return new OrganizeResult(display, total, counts, total > 0, summary);
    }

    private static void saveManifest(List<String[]> entries) {
        try {
            if (!AppState.PROTON_DIR.isDirectory()) AppState.PROTON_DIR.mkdirs();
            StringBuilder sb = new StringBuilder("[\n");
            for (int i = 0; i < entries.size(); i++) {
                String[] e = entries.get(i);
                sb.append("  {\"from\": ").append(AppState.quoteJson(e[0]))
                  .append(", \"to\": ").append(AppState.quoteJson(e[1])).append('}');
                if (i + 1 < entries.size()) sb.append(',');
                sb.append('\n');
            }
            sb.append("]\n");
            Files.write(undoFile().toPath(), sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("unchecked")
    public static synchronized UndoResult undoLast() {
        File uf = undoFile();
        if (!uf.isFile()) {
            return new UndoResult(0, "There isn't a recent organize operation to undo.");
        }
        int restored = 0;
        Set<File> touchedParents = new LinkedHashSet<>();
        try {
            String raw = new String(Files.readAllBytes(uf.toPath()), StandardCharsets.UTF_8);
            AppState.JsonBridge jb = AppState.jsonBridge;
            Object parsed = jb != null ? jb.parse(raw) : null;
            if (parsed instanceof List) {
                List<?> list = (List<?>) parsed;
                for (int i = list.size() - 1; i >= 0; i--) {
                    Object item = list.get(i);
                    if (!(item instanceof Map)) continue;
                    Map<String, Object> row = (Map<String, Object>) item;
                    String fromStr = AppState.sv(row.get("from"));
                    String toStr   = AppState.sv(row.get("to"));
                    if (fromStr.isEmpty() || toStr.isEmpty()) continue;
                    File fromFile = new File(fromStr);
                    File toFile   = new File(toStr);
                    if (!toFile.isFile()) continue;
                    if (toFile.getParentFile() != null) touchedParents.add(toFile.getParentFile());
                    File dest = fromFile.exists()
                            ? uniqueDest(fromFile.getParentFile(), fromFile.getName())
                            : fromFile;
                    try {
                        if (dest.getParentFile() != null) Files.createDirectories(dest.getParentFile().toPath());
                        Files.move(toFile.toPath(), dest.toPath());
                        restored++;
                    } catch (Throwable ignored) {}
                }
            }
            for (File dir : touchedParents) {
                try {
                    String[] kids = dir.list();
                    if (dir.isDirectory() && (kids == null || kids.length == 0)) {
                        dir.delete();
                    }
                } catch (Throwable ignored) {}
            }
            Files.deleteIfExists(uf.toPath());
        } catch (Throwable t) {
            return new UndoResult(restored, "Couldn't read the undo manifest cleanly.");
        }
        return restored > 0
                ? new UndoResult(restored, "Restored " + restored + " file" + (restored == 1 ? "" : "s") + " back to their original locations.")
                : new UndoResult(0, "No moved files remained to restore.");
    }
}
