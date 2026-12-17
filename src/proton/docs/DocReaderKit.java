package proton.docs;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.Inflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public final class DocReaderKit {
    public static final int FOLDER_CHAR_CAP = 14_000;
    private static final int MAX_PLAIN_BYTES = 180_000;
    private static final Set<String> SKIP_DIRS = new HashSet<>(Arrays.asList(
            ".git", "node_modules", "target", "build", "dist", "out",
            ".venv", "venv", "__pycache__", ".idea", ".gradle", ".vs", "bin", "obj"
    ));
    private static final Set<String> DOC_EXTS = new HashSet<>(Arrays.asList(
            "docx", "xlsx", "pptx", "pdf"
    ));
    private static final Set<String> TEXT_EXTS = new HashSet<>(Arrays.asList(
            "txt", "md", "csv", "json", "xml", "yaml", "yml", "log", "ini", "properties", "toml",
            "java", "py", "cpp", "cc", "c", "h", "hpp", "js", "jsx", "mjs", "cjs",
            "ts", "tsx", "html", "htm", "css", "scss", "sql", "sh", "bash", "bat", "cmd", "ps1", "rs", "go", "cs", "kt"
    ));
    private static final Set<String> STOPWORDS = new HashSet<>(Arrays.asList(
            "the", "and", "for", "with", "that", "this", "from", "what", "when", "where", "which",
            "how", "why", "who", "are", "was", "were", "have", "has", "had", "does", "did", "can",
            "could", "would", "should", "about", "into", "over", "under", "your", "please", "tell",
            "explain", "summarize", "read", "find", "file", "folder", "code", "project"
    ));

    public static final class FolderSummary {
        public final int totalReadableFiles;
        public final int includedFiles;
        public final String folderName;
        public final String contextText;
        public FolderSummary(int totalReadableFiles, int includedFiles, String folderName, String contextText) {
            this.totalReadableFiles = totalReadableFiles;
            this.includedFiles = includedFiles;
            this.folderName = folderName;
            this.contextText = contextText;
        }
    }

    private DocReaderKit() {}

    public static boolean isSupportedDocumentExt(String ext) {
        return ext != null && DOC_EXTS.contains(ext.toLowerCase(Locale.ROOT));
    }

    public static boolean isReadableExt(String ext) {
        if (ext == null) return false;
        String e = ext.toLowerCase(Locale.ROOT);
        return DOC_EXTS.contains(e) || TEXT_EXTS.contains(e);
    }

    public static String extOf(Path p) {
        if (p == null || p.getFileName() == null) return "";
        String name = p.getFileName().toString();
        int dot = name.lastIndexOf('.');
        return (dot >= 0 && dot < name.length() - 1) ? name.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    public static String readFile(Path p) throws IOException {
        return readFile(p, "");
    }

    public static String readFile(Path p, String queryHint) throws IOException {
        if (p == null) throw new IOException("No path provided.");
        if (Files.isDirectory(p)) return readFolder(p, queryHint).contextText;
        if (!Files.isRegularFile(p)) throw new IOException("File not found: " + p);
        String ext = extOf(p);
        if ("docx".equals(ext)) return readDocx(p);
        if ("xlsx".equals(ext)) return readXlsx(p);
        if ("pptx".equals(ext)) return readPptx(p);
        if ("pdf".equals(ext))  return readPdf(p);
        return readPlainText(p);
    }

    public static String readPlainText(Path p) throws IOException {
        byte[] all = Files.readAllBytes(p);
        int checkLen = Math.min(all.length, 4096);
        for (int i = 0; i < checkLen; i++) {
            if (all[i] == 0) throw new IOException("Binary file is not plain UTF-8 text: " + p.getFileName());
        }
        int len = Math.min(all.length, MAX_PLAIN_BYTES);
        String txt = new String(all, 0, len, StandardCharsets.UTF_8);
        if (all.length > MAX_PLAIN_BYTES) txt += "\n[... truncated at 180 KB ...]";
        return txt;
    }

    public static String decodeXmlEntities(String s) {
        if (s == null || s.isEmpty() || s.indexOf('&') < 0) return s == null ? "" : s;
        StringBuilder sb = new StringBuilder(s.length());
        int i = 0, n = s.length();
        while (i < n) {
            char ch = s.charAt(i);
            if (ch == '&') {
                int semi = s.indexOf(';', i + 1);
                if (semi > i + 1 && semi - i <= 10) {
                    String ent = s.substring(i + 1, semi);
                    String rep = null;
                    if ("amp".equals(ent)) rep = "&";
                    else if ("lt".equals(ent)) rep = "<";
                    else if ("gt".equals(ent)) rep = ">";
                    else if ("quot".equals(ent)) rep = "\"";
                    else if ("apos".equals(ent)) rep = "'";
                    else if (ent.startsWith("#x") || ent.startsWith("#X")) {
                        try {
                            int cp = Integer.parseInt(ent.substring(2), 16);
                            if (cp > 0) rep = new String(Character.toChars(cp));
                        } catch (Throwable ignored) {}
                    } else if (ent.startsWith("#")) {
                        try {
                            int cp = Integer.parseInt(ent.substring(1), 10);
                            if (cp > 0) rep = new String(Character.toChars(cp));
                        } catch (Throwable ignored) {}
                    }
                    if (rep != null) {
                        sb.append(rep);
                        i = semi + 1;
                        continue;
                    }
                }
            }
            sb.append(ch);
            i++;
        }
        return sb.toString();
    }

    private static Map<String, byte[]> readZipEntries(Path p, Set<String> exactOrPrefix) throws IOException {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (ZipInputStream zin = new ZipInputStream(new BufferedInputStream(Files.newInputStream(p)))) {
            ZipEntry ze;
            byte[] buf = new byte[8192];
            while ((ze = zin.getNextEntry()) != null) {
                if (ze.isDirectory()) continue;
                String name = ze.getName();
                boolean want = exactOrPrefix == null;
                if (!want) {
                    for (String k : exactOrPrefix) {
                        if (name.equals(k) || name.startsWith(k)) { want = true; break; }
                    }
                }
                if (want) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    int n;
                    while ((n = zin.read(buf)) > 0 && baos.size() < 8_000_000) baos.write(buf, 0, n);
                    entries.put(name, baos.toByteArray());
                }
                zin.closeEntry();
            }
        }
        return entries;
    }

    public static String readDocx(Path p) throws IOException {
        Map<String, byte[]> map = readZipEntries(p, new HashSet<>(Arrays.asList("word/document.xml")));
        byte[] docBytes = map.get("word/document.xml");
        if (docBytes == null) throw new IOException("Invalid DOCX: missing word/document.xml");
        String xml = new String(docBytes, StandardCharsets.UTF_8);

        // Preserve structure cleanly: headings, paragraph breaks, tabs, and table cells
        StringBuilder out = new StringBuilder();
        int idx = 0, len = xml.length();
        boolean inCell = false;
        while (idx < len) {
            int pStart = xml.indexOf("<w:p", idx);
            int trStart = xml.indexOf("<w:tr", idx);
            if (pStart < 0 && trStart < 0) break;

            int nextTag = (trStart >= 0 && (pStart < 0 || trStart < pStart)) ? trStart : pStart;
            if (nextTag == trStart && nextTag >= 0 && (nextTag + 5 < len)
                    && (xml.charAt(nextTag + 5) == '>' || xml.charAt(nextTag + 5) == ' ')) {
                int trEnd = xml.indexOf("</w:tr>", nextTag);
                if (trEnd < 0) trEnd = len;
                String rowXml = xml.substring(nextTag, trEnd);
                List<String> cells = extractDocxRowCells(rowXml);
                if (!cells.isEmpty()) {
                    out.append("| ").append(String.join(" | ", cells)).append(" |\n");
                }
                idx = trEnd + 7;
                continue;
            }
            if (pStart >= 0) {
                char after = (pStart + 4 < len) ? xml.charAt(pStart + 4) : ' ';
                if (after != '>' && after != ' ') {
                    idx = pStart + 4;
                    continue;
                }
                int pEnd = xml.indexOf("</w:p>", pStart);
                if (pEnd < 0) pEnd = len;
                String pXml = xml.substring(pStart, pEnd);
                String line = extractDocxParagraph(pXml);
                if (!line.isEmpty()) {
                    out.append(line).append('\n');
                }
                idx = pEnd + 6;
                inCell = false;
            }
        }
        String res = out.toString().replaceAll("\n{3,}", "\n\n").trim();
        return res.isEmpty() ? "(Empty Word document)" : res;
    }

    private static List<String> extractDocxRowCells(String rowXml) {
        List<String> cells = new ArrayList<>();
        int idx = 0, len = rowXml.length();
        while (idx < len) {
            int tc = rowXml.indexOf("<w:tc", idx);
            if (tc < 0) break;
            char after = (tc + 5 < len) ? rowXml.charAt(tc + 5) : ' ';
            if (after != '>' && after != ' ') { idx = tc + 5; continue; }
            int tcEnd = rowXml.indexOf("</w:tc>", tc);
            if (tcEnd < 0) tcEnd = len;
            String cellXml = rowXml.substring(tc, tcEnd);
            StringBuilder cellTxt = new StringBuilder();
            int pIdx = 0;
            while (pIdx < cellXml.length()) {
                int ps = cellXml.indexOf("<w:p", pIdx);
                if (ps < 0) break;
                int pe = cellXml.indexOf("</w:p>", ps);
                if (pe < 0) pe = cellXml.length();
                String pt = extractWordRuns(cellXml.substring(ps, pe)).trim();
                if (!pt.isEmpty()) {
                    if (cellTxt.length() > 0) cellTxt.append(' ');
                    cellTxt.append(pt);
                }
                pIdx = pe + 6;
            }
            cells.add(cellTxt.toString().replace("|", "\\|").trim());
            idx = tcEnd + 7;
        }
        return cells;
    }

    private static String extractDocxParagraph(String pXml) {
        String text = extractWordRuns(pXml).trim();
        if (text.isEmpty()) return "";
        Matcher hm = Pattern
                .compile("<w:pStyle[^>]*w:val=\"([^\"]+)\"").matcher(pXml);
        if (hm.find()) {
            String st = hm.group(1).toLowerCase(Locale.ROOT);
            if (st.equals("title") || st.equals("heading1")) return "# " + text;
            if (st.equals("heading2")) return "## " + text;
            if (st.equals("heading3") || st.equals("subtitle")) return "### " + text;
        }
        if (pXml.contains("<w:numPr>")) return "- " + text;
        return text;
    }

    private static String extractWordRuns(String xml) {
        StringBuilder sb = new StringBuilder();
        String work = xml.replaceAll("<w:tab\\s*/>", "\t").replaceAll("<w:br[^>]*/?>", "\n");
        Matcher m = Pattern
                .compile("<w:t(?:\\s+[^>]*)?>(.*?)</w:t>", Pattern.DOTALL)
                .matcher(work.replace("\t", "<w:t>\t</w:t>").replace("\n", "<w:t>\n</w:t>"));
        while (m.find()) {
            sb.append(decodeXmlEntities(m.group(1)));
        }
        return sb.toString();
    }

    public static String readXlsx(Path p) throws IOException {
        Map<String, byte[]> map = readZipEntries(p, new HashSet<>(Arrays.asList(
                "xl/sharedStrings.xml", "xl/workbook.xml", "xl/worksheets/sheet")));
        List<String> shared = new ArrayList<>();
        byte[] ssBytes = map.get("xl/sharedStrings.xml");
        if (ssBytes != null) {
            String ssXml = new String(ssBytes, StandardCharsets.UTF_8);
            Matcher siM = Pattern
                    .compile("<si\\b[^>]*>(.*?)</si>", Pattern.DOTALL).matcher(ssXml);
            Pattern tPat = Pattern
                    .compile("<t\\b[^>]*>(.*?)</t>", Pattern.DOTALL);
            while (siM.find()) {
                String block = siM.group(1);
                StringBuilder cell = new StringBuilder();
                Matcher tm = tPat.matcher(block);
                while (tm.find()) cell.append(decodeXmlEntities(tm.group(1)));
                shared.add(cell.toString());
            }
        }

        List<String> sheetNames = new ArrayList<>();
        byte[] wbBytes = map.get("xl/workbook.xml");
        if (wbBytes != null) {
            String wbXml = new String(wbBytes, StandardCharsets.UTF_8);
            Matcher sm = Pattern
                    .compile("<sheet\\b[^>]*name=\"([^\"]+)\"").matcher(wbXml);
            while (sm.find()) sheetNames.add(decodeXmlEntities(sm.group(1)));
        }

        List<String> sheetPaths = new ArrayList<>();
        for (String k : map.keySet()) {
            if (k.startsWith("xl/worksheets/sheet") && k.endsWith(".xml")) sheetPaths.add(k);
        }
        sheetPaths.sort(Comparator.comparingInt(DocReaderKit::trailingNumber));
        if (sheetPaths.isEmpty()) throw new IOException("Invalid XLSX: no worksheets found");

        StringBuilder out = new StringBuilder();
        for (int sIdx = 0; sIdx < sheetPaths.size(); sIdx++) {
            String sp = sheetPaths.get(sIdx);
            String title = sIdx < sheetNames.size() ? sheetNames.get(sIdx) : ("Sheet " + (sIdx + 1));
            out.append("### Sheet: ").append(title).append('\n');
            String xml = new String(map.get(sp), StandardCharsets.UTF_8);
            List<List<String>> rows = parseXlsxSheetRows(xml, shared);
            int maxCols = 0;
            for (List<String> row : rows) maxCols = Math.max(maxCols, row.size());
            if (maxCols == 0) {
                out.append("(Empty sheet)\n\n");
                continue;
            }
            for (int r = 0; r < rows.size(); r++) {
                List<String> row = rows.get(r);
                out.append("| ");
                for (int c = 0; c < maxCols; c++) {
                    String val = c < row.size() ? row.get(c) : "";
                    if (c > 0) out.append(" | ");
                    out.append(val.replace("|", "\\|").replaceAll("[\\r\\n]+", " "));
                }
                out.append(" |\n");
                if (r == 0) {
                    out.append("| ");
                    for (int c = 0; c < maxCols; c++) {
                        if (c > 0) out.append(" | ");
                        out.append("---");
                    }
                    out.append(" |\n");
                }
            }
            out.append('\n');
        }
        return out.toString().trim();
    }

    private static List<List<String>> parseXlsxSheetRows(String xml, List<String> shared) {
        List<List<String>> rows = new ArrayList<>();
        Matcher rowM = Pattern
                .compile("<row\\b[^>]*>(.*?)</row>", Pattern.DOTALL).matcher(xml);
        Pattern cellPat = Pattern
                .compile("<c\\b([^>]*)>(.*?)</c>", Pattern.DOTALL);
        Pattern vPat = Pattern
                .compile("<v\\b[^>]*>(.*?)</v>", Pattern.DOTALL);
        Pattern fPat = Pattern
                .compile("<f\\b[^>]*>(.*?)</f>", Pattern.DOTALL);
        Pattern isPat = Pattern
                .compile("<t\\b[^>]*>(.*?)</t>", Pattern.DOTALL);

        while (rowM.find()) {
            String rowBody = rowM.group(1);
            List<String> cells = new ArrayList<>();
            Matcher cm = cellPat.matcher(rowBody);
            while (cm.find()) {
                String attrs = cm.group(1);
                String body = cm.group(2);
                String ref = attrVal(attrs, "r");
                String type = attrVal(attrs, "t");
                int colIdx = ref.isEmpty() ? cells.size() : colIndexFromRef(ref);
                while (cells.size() <= colIdx) cells.add("");

                String val = "";
                if ("inlineStr".equals(type)) {
                    StringBuilder sb = new StringBuilder();
                    Matcher ism = isPat.matcher(body);
                    while (ism.find()) sb.append(decodeXmlEntities(ism.group(1)));
                    val = sb.toString();
                } else {
                    Matcher vm = vPat.matcher(body);
                    if (vm.find()) {
                        String rawV = decodeXmlEntities(vm.group(1)).trim();
                        if ("s".equals(type)) {
                            try {
                                int si = Integer.parseInt(rawV);
                                val = (si >= 0 && si < shared.size()) ? shared.get(si) : rawV;
                            } catch (NumberFormatException nfe) { val = rawV; }
                        } else if ("b".equals(type)) {
                            val = "1".equals(rawV) ? "TRUE" : "FALSE";
                        } else {
                            val = rawV;
                        }
                    } else {
                        Matcher fm = fPat.matcher(body);
                        if (fm.find()) val = "=" + decodeXmlEntities(fm.group(1)).trim();
                    }
                }
                cells.set(colIdx, val);
            }
            if (!cells.isEmpty()) rows.add(cells);
        }
        return rows;
    }

    private static String attrVal(String attrs, String name) {
        if (attrs == null) return "";
        Matcher m = Pattern
                .compile("\\b" + name + "\\s*=\\s*\"([^\"]*)\"").matcher(attrs);
        return m.find() ? m.group(1) : "";
    }

    private static int colIndexFromRef(String ref) {
        int col = 0;
        for (int i = 0; i < ref.length(); i++) {
            char ch = ref.charAt(i);
            if (ch >= 'A' && ch <= 'Z') col = col * 26 + (ch - 'A' + 1);
            else if (ch >= 'a' && ch <= 'z') col = col * 26 + (ch - 'a' + 1);
            else break;
        }
        return Math.max(0, col - 1);
    }

    private static int trailingNumber(String s) {
        Matcher m = Pattern.compile("(\\d+)\\.xml$").matcher(s);
        if (m.find()) {
            try { return Integer.parseInt(m.group(1)); } catch (Throwable ignored) {}
        }
        return Integer.MAX_VALUE;
    }

    public static String readPptx(Path p) throws IOException {
        Map<String, byte[]> map = readZipEntries(p, new HashSet<>(Arrays.asList("ppt/slides/slide")));
        List<String> slidePaths = new ArrayList<>();
        for (String k : map.keySet()) {
            if (k.matches("ppt/slides/slide\\d+\\.xml")) slidePaths.add(k);
        }
        slidePaths.sort(Comparator.comparingInt(DocReaderKit::trailingNumber));
        if (slidePaths.isEmpty()) throw new IOException("Invalid PPTX: no slides found");

        StringBuilder out = new StringBuilder();
        Pattern pPat = Pattern
                .compile("<a:p\\b[^>]*>(.*?)</a:p>", Pattern.DOTALL);
        Pattern tPat = Pattern
                .compile("<a:t\\b[^>]*>(.*?)</a:t>", Pattern.DOTALL);
        for (int i = 0; i < slidePaths.size(); i++) {
            out.append("## Slide ").append(i + 1).append('\n');
            String xml = new String(map.get(slidePaths.get(i)), StandardCharsets.UTF_8);
            Matcher pm = pPat.matcher(xml);
            boolean anyLine = false;
            while (pm.find()) {
                String pBody = pm.group(1);
                StringBuilder line = new StringBuilder();
                Matcher tm = tPat.matcher(pBody);
                while (tm.find()) line.append(decodeXmlEntities(tm.group(1)));
                String txt = line.toString().trim();
                if (!txt.isEmpty()) {
                    out.append(anyLine ? "- " : "**Title:** ").append(txt).append('\n');
                    anyLine = true;
                }
            }
            if (!anyLine) out.append("(Blank slide)\n");
            out.append('\n');
        }
        return out.toString().trim();
    }

    public static String readPdf(Path p) throws IOException {
        byte[] raw = Files.readAllBytes(p);
        String latin = new String(raw, StandardCharsets.ISO_8859_1);
        StringBuilder extracted = new StringBuilder();

        int idx = 0, len = latin.length();
        while (idx < len) {
            int st = latin.indexOf("stream", idx);
            if (st < 0) break;
            if (st > 0 && Character.isLetterOrDigit(latin.charAt(st - 1))) {
                idx = st + 6;
                continue;
            }
            int dataStart = st + 6;
            if (dataStart < len && latin.charAt(dataStart) == '\r') dataStart++;
            if (dataStart < len && latin.charAt(dataStart) == '\n') dataStart++;
            int en = latin.indexOf("endstream", dataStart);
            if (en < 0) break;

            int dictStart = Math.max(0, st - 420);
            String dictHint = latin.substring(dictStart, st);
            int streamLen = Math.max(0, en - dataStart);
            while (streamLen > 0 && (raw[dataStart + streamLen - 1] == '\n' || raw[dataStart + streamLen - 1] == '\r')) {
                streamLen--;
            }
            byte[] chunk = Arrays.copyOfRange(raw, dataStart, dataStart + streamLen);
            String decoded = null;
            if (dictHint.contains("/FlateDecode") || dictHint.contains("/Fl")) {
                byte[] inf = inflatePdfStream(chunk);
                if (inf != null && inf.length > 0) decoded = new String(inf, StandardCharsets.ISO_8859_1);
            } else if (!dictHint.contains("/Image") && !dictHint.contains("/DCTDecode")) {
                decoded = new String(chunk, StandardCharsets.ISO_8859_1);
            }
            if (decoded != null && (decoded.contains("BT") || decoded.contains("Tj") || decoded.contains("TJ"))) {
                String txt = extractPdfTextOperators(decoded);
                if (!txt.isEmpty()) {
                    if (extracted.length() > 0) extracted.append('\n');
                    extracted.append(txt);
                }
            }
            idx = en + 9;
        }

        // Fallback scan for uncompressed inline BT..ET directly in file
        if (extracted.length() < 30 && latin.contains("BT") && latin.contains("ET")) {
            String txt = extractPdfTextOperators(latin);
            if (txt.length() > extracted.length()) {
                extracted.setLength(0);
                extracted.append(txt);
            }
        }

        String clean = extracted.toString().replaceAll("[ \\t]+\\n", "\n").replaceAll("\n{3,}", "\n\n").trim();
        int alnum = 0;
        for (int i = 0; i < clean.length(); i++) {
            if (Character.isLetterOrDigit(clean.charAt(i))) alnum++;
        }
        if (alnum < 12) {
            return "[Scanned / Image-Based PDF (" + p.getFileName() + "): no extractable digital text was found. "
                    + "Open the PDF and use Screen Snip so PROTON Vision can read it directly.]";
        }
        return clean.length() > MAX_PLAIN_BYTES ? clean.substring(0, MAX_PLAIN_BYTES) + "\n[... truncated ...]" : clean;
    }

    private static byte[] inflatePdfStream(byte[] compressed) {
        if (compressed == null || compressed.length == 0) return null;
        for (boolean nowrap : new boolean[]{false, true}) {
            Inflater inf = new Inflater(nowrap);
            try {
                inf.setInput(compressed);
                ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(compressed.length * 4, 262_144));
                byte[] buf = new byte[4096];
                while (!inf.finished()) {
                    int count = inf.inflate(buf);
                    if (count == 0) {
                        if (inf.needsInput() || inf.needsDictionary()) break;
                    } else {
                        out.write(buf, 0, count);
                    }
                    if (out.size() > 4_000_000) break;
                }
                if (out.size() > 0) return out.toByteArray();
            } catch (Throwable ignored) {
            } finally {
                inf.end();
            }
        }
        return null;
    }

    private static String extractPdfTextOperators(String stream) {
        StringBuilder out = new StringBuilder();
        int i = 0, n = stream.length();
        boolean inBt = false;
        while (i < n) {
            if (!inBt) {
                int bt = stream.indexOf("BT", i);
                if (bt < 0) break;
                boolean prevOk = bt == 0 || Character.isWhitespace(stream.charAt(bt - 1));
                boolean nextOk = bt + 2 >= n || Character.isWhitespace(stream.charAt(bt + 2));
                if (prevOk && nextOk) {
                    inBt = true;
                    i = bt + 2;
                } else {
                    i = bt + 2;
                }
                continue;
            }
            char c = stream.charAt(i);
            if (c == 'E' && i + 1 < n && stream.charAt(i + 1) == 'T'
                    && (i == 0 || Character.isWhitespace(stream.charAt(i - 1)))
                    && (i + 2 >= n || Character.isWhitespace(stream.charAt(i + 2)))) {
                inBt = false;
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
                i += 2;
                continue;
            }
            if (c == '(') {
                int[] nextIdx = new int[1];
                String lit = readPdfLiteralString(stream, i, nextIdx);
                i = nextIdx[0];
                int look = skipPdfWs(stream, i);
                if (matchOp(stream, look, "Tj") || matchOp(stream, look, "'") || matchOp(stream, look, "\"")) {
                    out.append(lit);
                    if (stream.charAt(look) == '\'' || stream.charAt(look) == '"') out.append('\n');
                }
                continue;
            }
            if (c == '<' && (i + 1 >= n || stream.charAt(i + 1) != '<')) {
                int close = stream.indexOf('>', i + 1);
                if (close > i) {
                    String hex = readPdfHexString(stream.substring(i + 1, close));
                    int look = skipPdfWs(stream, close + 1);
                    if (matchOp(stream, look, "Tj") || matchOp(stream, look, "'")) out.append(hex);
                    i = close + 1;
                    continue;
                }
            }
            if (c == '[') {
                int[] nextIdx = new int[1];
                String arrTxt = readPdfTjArray(stream, i, nextIdx);
                int look = skipPdfWs(stream, nextIdx[0]);
                if (matchOp(stream, look, "TJ")) out.append(arrTxt);
                i = nextIdx[0];
                continue;
            }
            if (matchOp(stream, i, "Td") || matchOp(stream, i, "TD") || matchOp(stream, i, "T*") || matchOp(stream, i, "Tm")) {
                if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
                i += 2;
                continue;
            }
            i++;
        }
        return out.toString();
    }

    private static int skipPdfWs(String s, int idx) {
        while (idx < s.length() && Character.isWhitespace(s.charAt(idx))) idx++;
        return idx;
    }

    private static boolean matchOp(String s, int idx, String op) {
        if (idx < 0 || idx + op.length() > s.length()) return false;
        if (!s.startsWith(op, idx)) return false;
        boolean beforeOk = idx == 0 || !Character.isLetterOrDigit(s.charAt(idx - 1));
        int afterIdx = idx + op.length();
        boolean afterOk = afterIdx >= s.length() || !Character.isLetterOrDigit(s.charAt(afterIdx));
        return beforeOk && afterOk;
    }

    private static String readPdfLiteralString(String s, int startParen, int[] outNext) {
        StringBuilder sb = new StringBuilder();
        int i = startParen + 1, n = s.length(), depth = 1;
        while (i < n && depth > 0) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < n) {
                char nx = s.charAt(i + 1);
                if (nx == 'n') { sb.append('\n'); i += 2; continue; }
                if (nx == 'r') { sb.append('\r'); i += 2; continue; }
                if (nx == 't') { sb.append('\t'); i += 2; continue; }
                if (nx == 'b') { sb.append('\b'); i += 2; continue; }
                if (nx == 'f') { sb.append('\f'); i += 2; continue; }
                if (nx == '(' || nx == ')' || nx == '\\') { sb.append(nx); i += 2; continue; }
                if (nx == '\r' || nx == '\n') { i += 2; continue; }
                if (nx >= '0' && nx <= '7') {
                    int end = Math.min(n, i + 4), k = i + 1;
                    while (k < end && s.charAt(k) >= '0' && s.charAt(k) <= '7') k++;
                    try { sb.append((char) Integer.parseInt(s.substring(i + 1, k), 8)); } catch (Throwable ignored) {}
                    i = k;
                    continue;
                }
                sb.append(nx);
                i += 2;
                continue;
            }
            if (c == '(') depth++;
            else if (c == ')') {
                depth--;
                if (depth == 0) { i++; break; }
            }
            sb.append(c);
            i++;
        }
        outNext[0] = i;
        return sb.toString();
    }

    private static String readPdfHexString(String hexRaw) {
        String clean = hexRaw.replaceAll("\\s+", "");
        if ((clean.length() & 1) == 1) clean += "0";
        byte[] b = new byte[clean.length() / 2];
        for (int i = 0; i < b.length; i++) {
            try { b[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16); }
            catch (Throwable ignored) { b[i] = 32; }
        }
        if (b.length >= 2 && (b[0] & 0xFF) == 0xFE && (b[1] & 0xFF) == 0xFF) {
            return new String(b, 2, b.length - 2, StandardCharsets.UTF_16BE);
        }
        return new String(b, StandardCharsets.ISO_8859_1);
    }

    private static String readPdfTjArray(String s, int startBr, int[] outNext) {
        StringBuilder sb = new StringBuilder();
        int i = startBr + 1, n = s.length();
        while (i < n) {
            char c = s.charAt(i);
            if (c == ']') { i++; break; }
            if (c == '(') {
                int[] nxt = new int[1];
                sb.append(readPdfLiteralString(s, i, nxt));
                i = nxt[0];
                continue;
            }
            if (c == '<') {
                int close = s.indexOf('>', i + 1);
                if (close > i) {
                    sb.append(readPdfHexString(s.substring(i + 1, close)));
                    i = close + 1;
                    continue;
                }
            }
            if (c == '-' || Character.isDigit(c)) {
                int j = i + 1;
                while (j < n && (Character.isDigit(s.charAt(j)) || s.charAt(j) == '.')) j++;
                try {
                    double kern = Double.parseDouble(s.substring(i, j));
                    if (kern < -120.0 && sb.length() > 0 && !Character.isWhitespace(sb.charAt(sb.length() - 1))) {
                        sb.append(' ');
                    }
                } catch (Throwable ignored) {}
                i = j;
                continue;
            }
            i++;
        }
        outNext[0] = i;
        return sb.toString();
    }

    public static FolderSummary readFolder(Path dir, String query) throws IOException {
        if (dir == null || !Files.isDirectory(dir)) {
            throw new IOException("Folder not found: " + dir);
        }
        List<Path> candidates = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(dir, 5)) {
            walk.filter(p -> {
                Path rel = dir.relativize(p);
                for (Path seg : rel) {
                    if (SKIP_DIRS.contains(seg.toString().toLowerCase(Locale.ROOT))) return false;
                }
                if (!Files.isRegularFile(p)) return false;
                String ext = extOf(p);
                if (isReadableExt(ext)) return true;
                try { return ext.isEmpty() && Files.size(p) <= 128_000L; } catch (Throwable ignored) { return false; }
            }).limit(450).forEach(candidates::add);
        }

        List<String> terms = new ArrayList<>();
        if (query != null) {
            for (String tok : query.toLowerCase(Locale.ROOT).split("[^a-z0-9_.-]+")) {
                if (tok.length() >= 2 && !STOPWORDS.contains(tok) && !terms.contains(tok)) {
                    terms.add(tok);
                }
            }
        }

        final class RankedFile {
            final Path path;
            final String rel;
            final String content;
            final int score;
            RankedFile(Path path, String rel, String content, int score) {
                this.path = path; this.rel = rel; this.content = content; this.score = score;
            }
        }

        List<RankedFile> ranked = new ArrayList<>();
        for (Path p : candidates) {
            String rel = dir.relativize(p).toString().replace('\\', '/');
            String relLow = rel.toLowerCase(Locale.ROOT);
            String txt;
            try { txt = readFile(p, query); }
            catch (Throwable t) { continue; }
            if (txt == null || txt.isEmpty()) continue;

            int score = 0;
            String headLow = (txt.length() > 8000 ? txt.substring(0, 8000) : txt).toLowerCase(Locale.ROOT);
            for (String term : terms) {
                if (relLow.contains(term)) score += 14;
                int idx = 0, hits = 0;
                while (hits < 8 && (idx = headLow.indexOf(term, idx)) >= 0) {
                    hits++;
                    idx += term.length();
                }
                score += hits * 3;
            }
            if (relLow.equals("readme.md") || relLow.equals("main.java") || relLow.equals("package.json")) score += 4;
            if (!relLow.contains("/")) score += 2;
            ranked.add(new RankedFile(p, rel, txt, score));
        }

        ranked.sort((a, b) -> {
            int cmp = Integer.compare(b.score, a.score);
            return cmp != 0 ? cmp : a.rel.compareToIgnoreCase(b.rel);
        });

        String folderName = dir.getFileName() != null ? dir.getFileName().toString() : dir.toString();
        StringBuilder sb = new StringBuilder();
        sb.append("PROJECT FOLDER: ").append(folderName)
          .append(" (").append(ranked.size()).append(" readable files)\n");
        sb.append("FILE INDEX:\n");
        for (int i = 0; i < Math.min(ranked.size(), 40); i++) {
            sb.append("- ").append(ranked.get(i).rel).append('\n');
        }
        sb.append('\n');

        int included = 0;
        for (RankedFile rf : ranked) {
            if (sb.length() >= FOLDER_CHAR_CAP - 120) break;
            String header = "=== FILE: " + rf.rel + " ===\n";
            int room = FOLDER_CHAR_CAP - sb.length() - header.length() - 24;
            if (room < 160) break;
            String body = rf.content.length() > room
                    ? rf.content.substring(0, room) + "\n[... truncated ...]"
                    : rf.content;
            sb.append(header).append(body).append("\n\n");
            included++;
        }
        String text = sb.toString();
        if (text.length() > FOLDER_CHAR_CAP) text = text.substring(0, FOLDER_CHAR_CAP);
        return new FolderSummary(ranked.size(), included, folderName, text);
    }
}
