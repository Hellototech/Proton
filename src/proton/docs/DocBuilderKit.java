package proton.docs;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import proton.core.AppState;

public final class DocBuilderKit {
    public static final class SlideSpec {
        public final String title;
        public final List<String> bullets;
        public SlideSpec(String title, List<String> bullets) {
            this.title = title == null ? "" : title.trim();
            this.bullets = bullets == null ? Collections.emptyList() : bullets;
        }
    }

    private DocBuilderKit() {}

    public static Path defaultOutputDir() {
        String home = System.getProperty("user.home", ".");
        Path desktop = Paths.get(home, "Desktop");
        if (Files.isDirectory(desktop)) return desktop;
        Path docs = Paths.get(home, "Documents");
        if (Files.isDirectory(docs)) return docs;
        return Paths.get(home);
    }

    public static String sanitizeBaseName(String raw, String fallback) {
        String s = raw == null ? "" : raw.trim().replaceAll("[\\\\/:*?\"<>|\\r\\n]+", "_");
        s = s.replaceAll("(?i)\\.(docx?|xlsx?|pptx?|pdf)$", "").replaceAll("_+", "_").trim();
        if (s.isEmpty()) s = fallback;
        if (s.length() > 64) s = s.substring(0, 64).trim();
        return s;
    }

    public static Path enforceExtension(Path requestedOrNull, String fallbackBase, String ext) throws IOException {
        String cleanExt = ext.startsWith(".") ? ext.substring(1).toLowerCase(Locale.ROOT) : ext.toLowerCase(Locale.ROOT);
        if (requestedOrNull == null) return resolveUniqueOutputPath(null, fallbackBase, cleanExt);
        if (Files.exists(requestedOrNull) && Files.isDirectory(requestedOrNull)) {
            return resolveUniqueOutputPath(requestedOrNull, fallbackBase, cleanExt);
        }
        String fname = requestedOrNull.getFileName() == null ? "" : requestedOrNull.getFileName().toString();
        if (fname.toLowerCase(Locale.ROOT).endsWith("." + cleanExt)) return requestedOrNull;
        String base = sanitizeBaseName(fname, fallbackBase);
        Path parent = requestedOrNull.getParent() != null ? requestedOrNull.getParent() : defaultOutputDir();
        return parent.resolve(base + "." + cleanExt);
    }

    public static Path resolveUniqueOutputPath(Path requestedOrNull, String defaultBase, String ext) throws IOException {
        String cleanExt = ext.startsWith(".") ? ext.substring(1).toLowerCase(Locale.ROOT) : ext.toLowerCase(Locale.ROOT);
        Path dir;
        String base;
        if (requestedOrNull != null) {
            if (Files.isDirectory(requestedOrNull)) {
                dir = requestedOrNull;
                base = sanitizeBaseName(defaultBase, "PROTON_Document");
            } else {
                dir = requestedOrNull.getParent() != null ? requestedOrNull.getParent() : defaultOutputDir();
                base = sanitizeBaseName(requestedOrNull.getFileName().toString(), defaultBase);
            }
        } else {
            dir = defaultOutputDir();
            base = sanitizeBaseName(defaultBase, "PROTON_Document");
        }
        Files.createDirectories(dir);
        Path cand = dir.resolve(base + "." + cleanExt);
        if (!Files.exists(cand)) return cand;
        for (int n = 2; n < 1000; n++) {
            Path alt = dir.resolve(base + "_" + n + "." + cleanExt);
            if (!Files.exists(alt)) return alt;
        }
        return dir.resolve(base + "_" + System.currentTimeMillis() + "." + cleanExt);
    }

    public static String xmlEscape(String s) {
        if (s == null || s.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 0x20 && c != '\t' && c != '\n' && c != '\r') continue;
            if (c == '&') sb.append("&amp;");
            else if (c == '<') sb.append("&lt;");
            else if (c == '>') sb.append("&gt;");
            else if (c == '"') sb.append("&quot;");
            else if (c == '\'') sb.append("&apos;");
            else sb.append(c);
        }
        return sb.toString();
    }

    private static void putZipEntry(ZipOutputStream zos, String name, String xml) throws IOException {
        zos.putNextEntry(new ZipEntry(name));
        zos.write(xml.getBytes(StandardCharsets.UTF_8));
        zos.closeEntry();
    }

    /* ---------------- 1. WORD (.docx) GENERATOR ---------------- */

    public static Path buildDocx(Path out, String title, String markdownContent) throws IOException {
        Path dest = enforceExtension(out, title, "docx");
        if (dest.getParent() != null) Files.createDirectories(dest.getParent());

        String contentTypes = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">\n"
                + "  <Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>\n"
                + "  <Default Extension=\"xml\" ContentType=\"application/xml\"/>\n"
                + "  <Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>\n"
                + "  <Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/>\n"
                + "</Types>";

        String rootRels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n"
                + "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>\n"
                + "</Relationships>";

        String docRels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n"
                + "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>\n"
                + "</Relationships>";

        String styles = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<w:styles xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">\n"
                + "  <w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\">\n"
                + "    <w:name w:val=\"Normal\"/>\n"
                + "    <w:pPr><w:spacing w:after=\"140\" w:line=\"276\" w:lineRule=\"auto\"/></w:pPr>\n"
                + "    <w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/><w:color w:val=\"1F2937\"/><w:sz w:val=\"22\"/></w:rPr>\n"
                + "  </w:style>\n"
                + "  <w:style w:type=\"paragraph\" w:styleId=\"Title\">\n"
                + "    <w:name w:val=\"Title\"/>\n"
                + "    <w:pPr><w:spacing w:after=\"180\"/></w:pPr>\n"
                + "    <w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/><w:b/><w:color w:val=\"0F172A\"/><w:sz w:val=\"44\"/></w:rPr>\n"
                + "  </w:style>\n"
                + "  <w:style w:type=\"paragraph\" w:styleId=\"Heading1\">\n"
                + "    <w:name w:val=\"heading 1\"/>\n"
                + "    <w:pPr><w:spacing w:before=\"260\" w:after=\"100\"/></w:pPr>\n"
                + "    <w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/><w:b/><w:color w:val=\"0F172A\"/><w:sz w:val=\"34\"/></w:rPr>\n"
                + "  </w:style>\n"
                + "  <w:style w:type=\"paragraph\" w:styleId=\"Heading2\">\n"
                + "    <w:name w:val=\"heading 2\"/>\n"
                + "    <w:pPr><w:spacing w:before=\"220\" w:after=\"80\"/></w:pPr>\n"
                + "    <w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/><w:b/><w:color w:val=\"1E3A8A\"/><w:sz w:val=\"28\"/></w:rPr>\n"
                + "  </w:style>\n"
                + "  <w:style w:type=\"paragraph\" w:styleId=\"Heading3\">\n"
                + "    <w:name w:val=\"heading 3\"/>\n"
                + "    <w:pPr><w:spacing w:before=\"160\" w:after=\"60\"/></w:pPr>\n"
                + "    <w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/><w:b/><w:color w:val=\"334155\"/><w:sz w:val=\"24\"/></w:rPr>\n"
                + "  </w:style>\n"
                + "</w:styles>";

        StringBuilder body = new StringBuilder();
        String md = markdownContent == null ? "" : markdownContent.replace("\r\n", "\n");
        String[] lines = md.split("\n", -1);
        String cleanTitle = title == null ? "" : title.trim();
        boolean firstLineHasTitle = lines.length > 0 && lines[0].trim().startsWith("# ");
        if (!cleanTitle.isEmpty() && !firstLineHasTitle) {
            body.append("<w:p><w:pPr><w:pStyle w:val=\"Title\"/></w:pPr><w:r><w:t xml:space=\"preserve\">")
                .append(xmlEscape(cleanTitle)).append("</w:t></w:r></w:p>\n");
        }

        int i = 0;
        while (i < lines.length) {
            String raw = lines[i];
            String t = raw.trim();
            if (t.isEmpty()) { i++; continue; }

            // Markdown Table block -> native bordered <w:tbl>
            if (t.startsWith("|") && t.contains("|")) {
                List<List<String>> tableRows = new ArrayList<>();
                while (i < lines.length && lines[i].trim().startsWith("|")) {
                    String rLine = lines[i].trim();
                    if (!isMdSeparatorRow(rLine)) {
                        tableRows.add(splitMdRow(rLine));
                    }
                    i++;
                }
                if (!tableRows.isEmpty()) body.append(buildDocxTable(tableRows));
                continue;
            }

            if (t.startsWith("### ")) {
                body.append(docxStyledPara("Heading3", t.substring(4).trim().replace("**", "")));
            } else if (t.startsWith("## ")) {
                body.append(docxStyledPara("Heading2", t.substring(3).trim().replace("**", "")));
            } else if (t.startsWith("# ")) {
                body.append(docxStyledPara("Heading1", t.substring(2).trim().replace("**", "")));
            } else if (t.matches("^(?:[-*+]|\\u2022)\\s+.*")) {
                String bTxt = t.replaceFirst("^(?:[-*+]|\\u2022)\\s+", "");
                body.append("<w:p><w:pPr><w:ind w:left=\"420\" w:hanging=\"220\"/><w:spacing w:after=\"80\"/></w:pPr>")
                    .append("<w:r><w:t xml:space=\"preserve\">\u2022  </w:t></w:r>")
                    .append(docxInlineRuns(bTxt, false))
                    .append("</w:p>\n");
            } else if (t.matches("^\\d+[.)]\\s+.*")) {
                body.append("<w:p><w:pPr><w:ind w:left=\"420\" w:hanging=\"260\"/><w:spacing w:after=\"80\"/></w:pPr>")
                    .append(docxInlineRuns(t, false))
                    .append("</w:p>\n");
            } else {
                body.append("<w:p>").append(docxInlineRuns(t, false)).append("</w:p>\n");
            }
            i++;
        }

        String documentXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">\n"
                + "  <w:body>\n"
                + body
                + "    <w:sectPr><w:pgSz w:w=\"12240\" w:h=\"15840\"/><w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\"/></w:sectPr>\n"
                + "  </w:body>\n"
                + "</w:document>";

        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(dest)))) {
            putZipEntry(zos, "[Content_Types].xml", contentTypes);
            putZipEntry(zos, "_rels/.rels", rootRels);
            putZipEntry(zos, "word/_rels/document.xml.rels", docRels);
            putZipEntry(zos, "word/styles.xml", styles);
            putZipEntry(zos, "word/document.xml", documentXml);
        }
        return dest;
    }

    private static String docxStyledPara(String styleId, String text) {
        return "<w:p><w:pPr><w:pStyle w:val=\"" + styleId + "\"/></w:pPr><w:r><w:t xml:space=\"preserve\">"
                + xmlEscape(text) + "</w:t></w:r></w:p>\n";
    }

    private static String docxInlineRuns(String text, boolean forceBold) {
        StringBuilder sb = new StringBuilder();
        int pos = 0;
        String s = text == null ? "" : text;
        while (pos < s.length()) {
            int st = s.indexOf("**", pos);
            if (st < 0) {
                sb.append(docxRun(s.substring(pos), forceBold));
                break;
            }
            if (st > pos) sb.append(docxRun(s.substring(pos, st), forceBold));
            int en = s.indexOf("**", st + 2);
            if (en < 0) {
                sb.append(docxRun(s.substring(st), forceBold));
                break;
            }
            sb.append(docxRun(s.substring(st + 2, en), true));
            pos = en + 2;
        }
        return sb.toString();
    }

    private static String docxRun(String text, boolean bold) {
        return "<w:r>" + (bold ? "<w:rPr><w:b/></w:rPr>" : "")
                + "<w:t xml:space=\"preserve\">" + xmlEscape(text) + "</w:t></w:r>";
    }

    private static boolean isMdSeparatorRow(String row) {
        return row.matches("^\\|(?:\\s*:?-{2,}:?\\s*\\|)+$");
    }

    private static List<String> splitMdRow(String row) {
        String work = row.trim();
        if (work.startsWith("|")) work = work.substring(1);
        if (work.endsWith("|")) work = work.substring(0, work.length() - 1);
        String[] raw = work.split("\\|", -1);
        List<String> out = new ArrayList<>();
        for (String c : raw) out.add(c.trim());
        return out;
    }

    private static String buildDocxTable(List<List<String>> rows) {
        int cols = 0;
        for (List<String> r : rows) cols = Math.max(cols, r.size());
        if (cols == 0) return "";
        int colW = Math.max(1200, 9360 / cols);
        StringBuilder sb = new StringBuilder();
        sb.append("<w:tbl><w:tblPr><w:tblW w:w=\"9360\" w:type=\"dxa\"/>")
          .append("<w:tblBorders>")
          .append("<w:top w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"CBD5E1\"/>")
          .append("<w:left w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"CBD5E1\"/>")
          .append("<w:bottom w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"CBD5E1\"/>")
          .append("<w:right w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"CBD5E1\"/>")
          .append("<w:insideH w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"E2E8F0\"/>")
          .append("<w:insideV w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"E2E8F0\"/>")
          .append("</w:tblBorders></w:tblPr>");
        for (int r = 0; r < rows.size(); r++) {
            List<String> row = rows.get(r);
            boolean hdr = r == 0;
            sb.append("<w:tr>");
            for (int c = 0; c < cols; c++) {
                String cell = c < row.size() ? row.get(c) : "";
                sb.append("<w:tc><w:tcPr><w:tcW w:w=\"").append(colW).append("\" w:type=\"dxa\"/>");
                if (hdr) sb.append("<w:shd w:val=\"clear\" w:color=\"auto\" w:fill=\"E2E8F0\"/>");
                sb.append("<w:tcMar><w:top w:w=\"80\" w:type=\"dxa\"/><w:bottom w:w=\"80\" w:type=\"dxa\"/><w:left w:w=\"120\" w:type=\"dxa\"/><w:right w:w=\"120\" w:type=\"dxa\"/></w:tcMar></w:tcPr>");
                sb.append("<w:p><w:pPr><w:spacing w:after=\"0\"/></w:pPr>")
                  .append(docxInlineRuns(cell, hdr))
                  .append("</w:p></w:tc>");
            }
            sb.append("</w:tr>");
        }
        sb.append("</w:tbl><w:p/>\n");
        return sb.toString();
    }

    /* ---------------- 2. EXCEL (.xlsx) GENERATOR ---------------- */

    private static String xlsxColName(int colIdx) {
        StringBuilder sb = new StringBuilder();
        int n = colIdx + 1;
        while (n > 0) {
            int rem = (n - 1) % 26;
            sb.append((char) ('A' + rem));
            n = (n - 1) / 26;
        }
        return sb.reverse().toString();
    }

    private static boolean isNumericCell(String v) {
        return v != null && v.matches("^-?(?:0|[1-9]\\d*)(?:\\.\\d+)?$");
    }

    public static Path buildXlsx(Path out, String sheetName, List<List<String>> rows) throws IOException {
        Path dest = enforceExtension(out, sheetName, "xlsx");
        if (dest.getParent() != null) Files.createDirectories(dest.getParent());

        String cleanSheet = sanitizeBaseName(sheetName, "Sheet1").replaceAll("[\\[\\]\\*/\\\\?:]+", " ").trim();
        if (cleanSheet.length() > 31) cleanSheet = cleanSheet.substring(0, 31).trim();
        if (cleanSheet.isEmpty()) cleanSheet = "Sheet1";

        String contentTypes = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">\n"
                + "  <Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>\n"
                + "  <Default Extension=\"xml\" ContentType=\"application/xml\"/>\n"
                + "  <Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>\n"
                + "  <Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>\n"
                + "  <Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>\n"
                + "</Types>";

        String rootRels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n"
                + "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>\n"
                + "</Relationships>";

        String wbRels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n"
                + "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>\n"
                + "  <Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>\n"
                + "</Relationships>";

        String workbook = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">\n"
                + "  <sheets><sheet name=\"" + xmlEscape(cleanSheet) + "\" sheetId=\"1\" r:id=\"rId1\"/></sheets>\n"
                + "  <calcPr calcId=\"191029\" fullCalcOnLoad=\"1\"/>\n"
                + "</workbook>";

        String styles = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<styleSheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">\n"
                + "  <fonts count=\"2\">"
                + "<font><sz val=\"11\"/><color rgb=\"FF1F2937\"/><name val=\"Calibri\"/></font>"
                + "<font><b/><sz val=\"11\"/><color rgb=\"FF0F172A\"/><name val=\"Calibri\"/></font>"
                + "</fonts>\n"
                + "  <fills count=\"3\">"
                + "<fill><patternFill patternType=\"none\"/></fill>"
                + "<fill><patternFill patternType=\"gray125\"/></fill>"
                + "<fill><patternFill patternType=\"solid\"><fgColor rgb=\"FFE2E8F0\"/><bgColor indexed=\"64\"/></patternFill></fill>"
                + "</fills>\n"
                + "  <borders count=\"2\">"
                + "<border><left/><right/><top/><bottom/><diagonal/></border>"
                + "<border><left style=\"thin\"><color rgb=\"FFCBD5E1\"/></left><right style=\"thin\"><color rgb=\"FFCBD5E1\"/></right><top style=\"thin\"><color rgb=\"FFCBD5E1\"/></top><bottom style=\"thin\"><color rgb=\"FFCBD5E1\"/></bottom><diagonal/></border>"
                + "</borders>\n"
                + "  <cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>\n"
                + "  <cellXfs count=\"3\">"
                + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/>"
                + "<xf numFmtId=\"0\" fontId=\"1\" fillId=\"2\" borderId=\"1\" xfId=\"0\" applyFont=\"1\" applyFill=\"1\" applyBorder=\"1\"/>"
                + "<xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"1\" xfId=\"0\" applyBorder=\"1\"/>"
                + "</cellXfs>\n"
                + "</styleSheet>";

        int maxCols = 1;
        List<List<String>> safeRows = rows != null ? rows : Collections.emptyList();
        for (List<String> r : safeRows) maxCols = Math.max(maxCols, r.size());
        int[] colWidths = new int[maxCols];
        Arrays.fill(colWidths, 12);
        for (List<String> r : safeRows) {
            for (int c = 0; c < r.size(); c++) {
                String v = r.get(c) == null ? "" : r.get(c);
                colWidths[c] = Math.min(48, Math.max(colWidths[c], v.length() + 4));
            }
        }

        StringBuilder sheet = new StringBuilder();
        sheet.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n")
             .append("<worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">\n")
             .append("  <cols>");
        for (int c = 0; c < maxCols; c++) {
            sheet.append("<col min=\"").append(c + 1).append("\" max=\"").append(c + 1)
                 .append("\" width=\"").append(colWidths[c]).append("\" customWidth=\"1\"/>");
        }
        sheet.append("</cols>\n  <sheetData>\n");
        for (int r = 0; r < safeRows.size(); r++) {
            List<String> row = safeRows.get(r);
            sheet.append("    <row r=\"").append(r + 1).append("\">");
            int styleIdx = (r == 0) ? 1 : 2;
            for (int c = 0; c < row.size(); c++) {
                String raw = row.get(c) == null ? "" : row.get(c).trim();
                String ref = xlsxColName(c) + (r + 1);
                if (raw.startsWith("=") && raw.length() > 1) {
                    sheet.append("<c r=\"").append(ref).append("\" s=\"").append(styleIdx).append("\"><f>")
                         .append(xmlEscape(raw.substring(1))).append("</f></c>");
                } else if (isNumericCell(raw)) {
                    sheet.append("<c r=\"").append(ref).append("\" t=\"n\" s=\"").append(styleIdx).append("\"><v>")
                         .append(xmlEscape(raw)).append("</v></c>");
                } else {
                    sheet.append("<c r=\"").append(ref).append("\" t=\"inlineStr\" s=\"").append(styleIdx)
                         .append("\"><is><t xml:space=\"preserve\">").append(xmlEscape(raw)).append("</t></is></c>");
                }
            }
            sheet.append("</row>\n");
        }
        sheet.append("  </sheetData>\n</worksheet>");

        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(dest)))) {
            putZipEntry(zos, "[Content_Types].xml", contentTypes);
            putZipEntry(zos, "_rels/.rels", rootRels);
            putZipEntry(zos, "xl/_rels/workbook.xml.rels", wbRels);
            putZipEntry(zos, "xl/workbook.xml", workbook);
            putZipEntry(zos, "xl/styles.xml", styles);
            putZipEntry(zos, "xl/worksheets/sheet1.xml", sheet.toString());
        }
        return dest;
    }

    /* ---------------- 3. POWERPOINT (.pptx) GENERATOR ---------------- */

    public static Path buildPptx(Path out, String deckTitle, List<SlideSpec> slides) throws IOException {
        String safeTitle = (deckTitle == null || deckTitle.trim().isEmpty()) ? "Presentation" : deckTitle.trim();
        Path dest = enforceExtension(out, safeTitle, "pptx");
        if (dest.getParent() != null) Files.createDirectories(dest.getParent());

        List<SlideSpec> deck = new ArrayList<>();
        if (slides != null && !slides.isEmpty()) {
            deck.addAll(slides);
        } else {
            deck.add(new SlideSpec(safeTitle, Collections.singletonList("Generated by PROTON AI")));
        }

        String isoNow = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
        StringBuilder ctSlides = new StringBuilder();
        StringBuilder presRels = new StringBuilder();
        StringBuilder sldIds = new StringBuilder();
        for (int i = 0; i < deck.size(); i++) {
            int n = i + 1;
            int rNum = 6 + i; // rId1..rId5 reserved for slideMaster, theme, presProps, viewProps, tableStyles
            ctSlides.append("  <Override PartName=\"/ppt/slides/slide").append(n)
                    .append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slide+xml\"/>\n");
            presRels.append("  <Relationship Id=\"rId").append(rNum)
                    .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slide\" Target=\"slides/slide")
                    .append(n).append(".xml\"/>\n");
            sldIds.append("<p:sldId id=\"").append(256 + i).append("\" r:id=\"rId").append(rNum).append("\"/>");
        }

        String contentTypes = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">\n"
                + "  <Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>\n"
                + "  <Default Extension=\"xml\" ContentType=\"application/xml\"/>\n"
                + "  <Override PartName=\"/ppt/presentation.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml\"/>\n"
                + "  <Override PartName=\"/ppt/presProps.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.presProps+xml\"/>\n"
                + "  <Override PartName=\"/ppt/viewProps.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.viewProps+xml\"/>\n"
                + "  <Override PartName=\"/ppt/tableStyles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.tableStyles+xml\"/>\n"
                + "  <Override PartName=\"/ppt/slideMasters/slideMaster1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slideMaster+xml\"/>\n"
                + "  <Override PartName=\"/ppt/slideLayouts/slideLayout1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.presentationml.slideLayout+xml\"/>\n"
                + "  <Override PartName=\"/ppt/theme/theme1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.theme+xml\"/>\n"
                + ctSlides
                + "  <Override PartName=\"/docProps/core.xml\" ContentType=\"application/vnd.openxmlformats-package.core-properties+xml\"/>\n"
                + "  <Override PartName=\"/docProps/app.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.extended-properties+xml\"/>\n"
                + "</Types>";

        String rootRels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n"
                + "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"ppt/presentation.xml\"/>\n"
                + "  <Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/metadata/core-properties\" Target=\"docProps/core.xml\"/>\n"
                + "  <Relationship Id=\"rId3\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/extended-properties\" Target=\"docProps/app.xml\"/>\n"
                + "</Relationships>";

        String coreXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" "
                + "xmlns:dcterms=\"http://purl.org/dc/terms/\" "
                + "xmlns:dcmitype=\"http://purl.org/dc/dcmitype/\" "
                + "xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">\n"
                + "  <dc:title>" + xmlEscape(safeTitle) + "</dc:title>\n"
                + "  <dc:creator>PROTON AI</dc:creator>\n"
                + "  <cp:lastModifiedBy>PROTON AI</cp:lastModifiedBy>\n"
                + "  <dcterms:created xsi:type=\"dcterms:W3CDTF\">" + isoNow + "</dcterms:created>\n"
                + "  <dcterms:modified xsi:type=\"dcterms:W3CDTF\">" + isoNow + "</dcterms:modified>\n"
                + "</cp:coreProperties>";

        String appXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/extended-properties\" "
                + "xmlns:vt=\"http://schemas.openxmlformats.org/officeDocument/2006/docPropsVTypes\">\n"
                + "  <Application>PROTON AI</Application>\n"
                + "  <PresentationFormat>Widescreen</PresentationFormat>\n"
                + "  <Slides>" + deck.size() + "</Slides>\n"
                + "  <Notes>0</Notes>\n"
                + "  <HiddenSlides>0</HiddenSlides>\n"
                + "</Properties>";

        String presRelsXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n"
                + "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster\" Target=\"slideMasters/slideMaster1.xml\"/>\n"
                + "  <Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme\" Target=\"theme/theme1.xml\"/>\n"
                + "  <Relationship Id=\"rId3\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/presProps\" Target=\"presProps.xml\"/>\n"
                + "  <Relationship Id=\"rId4\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/viewProps\" Target=\"viewProps.xml\"/>\n"
                + "  <Relationship Id=\"rId5\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/tableStyles\" Target=\"tableStyles.xml\"/>\n"
                + presRels
                + "</Relationships>";

        String presentationXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<p:presentation xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" "
                + "xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\">\n"
                + "  <p:sldMasterIdLst><p:sldMasterId id=\"2147483648\" r:id=\"rId1\"/></p:sldMasterIdLst>\n"
                + "  <p:sldIdLst>" + sldIds + "</p:sldIdLst>\n"
                + "  <p:sldSz cx=\"12192000\" cy=\"6858000\" type=\"screen16x9\"/>\n"
                + "  <p:notesSz cx=\"6858000\" cy=\"9144000\"/>\n"
                + "</p:presentation>";

        String presPropsXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<p:presentationPr xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" "
                + "xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\"/>";

        String viewPropsXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<p:viewPr xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" "
                + "xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\">\n"
                + "  <p:normalViewPr><p:restoredLeft sz=\"15620\"/><p:restoredTop sz=\"94660\"/></p:normalViewPr>\n"
                + "  <p:slideViewPr><p:cSldViewPr><p:cViewPr varScale=\"1\">"
                + "<p:scale><a:sx n=\"100\" d=\"100\"/><a:sy n=\"100\" d=\"100\"/></p:scale><p:origin x=\"0\" y=\"0\"/>"
                + "</p:cViewPr><p:guideLst/></p:cSldViewPr></p:slideViewPr>\n"
                + "</p:viewPr>";

        String tableStylesXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<a:tblStyleLst xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" "
                + "def=\"{5C22544A-7EE6-4342-B048-85BDC9FD1C3A}\"/>";

        String masterRels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n"
                + "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout\" Target=\"../slideLayouts/slideLayout1.xml\"/>\n"
                + "  <Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/theme\" Target=\"../theme/theme1.xml\"/>\n"
                + "</Relationships>";

        String masterXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<p:sldMaster xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" "
                + "xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\">\n"
                + "  <p:cSld><p:spTree><p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>"
                + "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>"
                + "</p:spTree></p:cSld>\n"
                + "  <p:clrMap bg1=\"lt1\" tx1=\"dk1\" bg2=\"lt2\" tx2=\"dk2\" accent1=\"accent1\" accent2=\"accent2\" accent3=\"accent3\" accent4=\"accent4\" accent5=\"accent5\" accent6=\"accent6\" hlink=\"hlink\" folHlink=\"folHlink\"/>\n"
                + "  <p:sldLayoutIdLst><p:sldLayoutId id=\"2147483649\" r:id=\"rId1\"/></p:sldLayoutIdLst>\n"
                + "  <p:txStyles>\n"
                + "    <p:titleStyle><a:lvl1pPr algn=\"l\"><a:defRPr lang=\"en-US\" sz=\"4400\"/></a:lvl1pPr></p:titleStyle>\n"
                + "    <p:bodyStyle><a:lvl1pPr marL=\"342900\" indent=\"-342900\" algn=\"l\"><a:defRPr lang=\"en-US\" sz=\"2800\"/></a:lvl1pPr></p:bodyStyle>\n"
                + "    <p:otherStyle><a:defPPr><a:defRPr lang=\"en-US\"/></a:defPPr></p:otherStyle>\n"
                + "  </p:txStyles>\n"
                + "</p:sldMaster>";

        String layoutRels = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n"
                + "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideMaster\" Target=\"../slideMasters/slideMaster1.xml\"/>\n"
                + "</Relationships>";

        String layoutXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<p:sldLayout xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" "
                + "xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\" type=\"blank\" preserve=\"1\">\n"
                + "  <p:cSld name=\"Blank\"><p:spTree><p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>"
                + "<p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>"
                + "</p:spTree></p:cSld>\n"
                + "  <p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr>\n"
                + "</p:sldLayout>";

        String themeXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<a:theme xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" name=\"PROTON Theme\">\n"
                + "  <a:themeElements>\n"
                + "    <a:clrScheme name=\"PROTON\">\n"
                + "      <a:dk1><a:srgbClr val=\"0F172A\"/></a:dk1><a:lt1><a:srgbClr val=\"F8FAFC\"/></a:lt1>\n"
                + "      <a:dk2><a:srgbClr val=\"1E293B\"/></a:dk2><a:lt2><a:srgbClr val=\"E2E8F0\"/></a:lt2>\n"
                + "      <a:accent1><a:srgbClr val=\"38BDF8\"/></a:accent1><a:accent2><a:srgbClr val=\"6366F1\"/></a:accent2>\n"
                + "      <a:accent3><a:srgbClr val=\"34D399\"/></a:accent3><a:accent4><a:srgbClr val=\"F59E0B\"/></a:accent4>\n"
                + "      <a:accent5><a:srgbClr val=\"A855F7\"/></a:accent5><a:accent6><a:srgbClr val=\"EC4899\"/></a:accent6>\n"
                + "      <a:hlink><a:srgbClr val=\"38BDF8\"/></a:hlink><a:folHlink><a:srgbClr val=\"818CF8\"/></a:folHlink>\n"
                + "    </a:clrScheme>\n"
                + "    <a:fontScheme name=\"Office\"><a:majorFont><a:latin typeface=\"Calibri\"/><a:ea typeface=\"\"/><a:cs typeface=\"\"/></a:majorFont><a:minorFont><a:latin typeface=\"Calibri\"/><a:ea typeface=\"\"/><a:cs typeface=\"\"/></a:minorFont></a:fontScheme>\n"
                + "    <a:fmtScheme name=\"Office\"><a:fillStyleLst><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill></a:fillStyleLst><a:lnStyleLst><a:ln w=\"9525\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill></a:ln><a:ln w=\"9525\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill></a:ln><a:ln w=\"9525\"><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill></a:ln></a:lnStyleLst><a:effectStyleLst><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle><a:effectStyle><a:effectLst/></a:effectStyle></a:effectStyleLst><a:bgFillStyleLst><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill><a:solidFill><a:schemeClr val=\"phClr\"/></a:solidFill></a:bgFillStyleLst></a:fmtScheme>\n"
                + "  </a:themeElements>\n"
                + "</a:theme>";

        String slideRelXml = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">\n"
                + "  <Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/slideLayout\" Target=\"../slideLayouts/slideLayout1.xml\"/>\n"
                + "</Relationships>";

        try (ZipOutputStream zos = new ZipOutputStream(new BufferedOutputStream(Files.newOutputStream(dest)))) {
            putZipEntry(zos, "[Content_Types].xml", contentTypes);
            putZipEntry(zos, "_rels/.rels", rootRels);
            putZipEntry(zos, "docProps/core.xml", coreXml);
            putZipEntry(zos, "docProps/app.xml", appXml);
            putZipEntry(zos, "ppt/_rels/presentation.xml.rels", presRelsXml);
            putZipEntry(zos, "ppt/presentation.xml", presentationXml);
            putZipEntry(zos, "ppt/presProps.xml", presPropsXml);
            putZipEntry(zos, "ppt/viewProps.xml", viewPropsXml);
            putZipEntry(zos, "ppt/tableStyles.xml", tableStylesXml);
            putZipEntry(zos, "ppt/slideMasters/_rels/slideMaster1.xml.rels", masterRels);
            putZipEntry(zos, "ppt/slideMasters/slideMaster1.xml", masterXml);
            putZipEntry(zos, "ppt/slideLayouts/_rels/slideLayout1.xml.rels", layoutRels);
            putZipEntry(zos, "ppt/slideLayouts/slideLayout1.xml", layoutXml);
            putZipEntry(zos, "ppt/theme/theme1.xml", themeXml);
            for (int i = 0; i < deck.size(); i++) {
                int n = i + 1;
                putZipEntry(zos, "ppt/slides/_rels/slide" + n + ".xml.rels", slideRelXml);
                putZipEntry(zos, "ppt/slides/slide" + n + ".xml", buildSlideXml(deck.get(i), n, deck.size()));
            }
        }
        return dest;
    }

    private static String buildSlideXml(SlideSpec sp, int idx, int total) {
        StringBuilder bulletsXml = new StringBuilder();
        int bulletSz = sp.bullets.size() > 6 ? 1700 : 1950;
        for (String b : sp.bullets) {
            if (b == null || b.trim().isEmpty()) continue;
            bulletsXml.append("<a:p><a:pPr marL=\"342900\" indent=\"-342900\"><a:spcBef><a:spcPts val=\"1000\"/></a:spcBef>"
                    + "<a:buClr><a:srgbClr val=\"38BDF8\"/></a:buClr><a:buChar char=\"\u2022\"/></a:pPr>"
                    + "<a:r><a:rPr lang=\"en-US\" sz=\"").append(bulletSz)
                    .append("\" dirty=\"0\"><a:solidFill><a:srgbClr val=\"E2E8F0\"/></a:solidFill></a:rPr>"
                    + "<a:t>").append(xmlEscape(b.trim().replace("**", ""))).append("</a:t></a:r></a:p>");
        }
        if (bulletsXml.length() == 0) {
            bulletsXml.append("<a:p><a:r><a:rPr lang=\"en-US\" sz=\"1800\"><a:solidFill><a:srgbClr val=\"94A3B8\"/></a:solidFill></a:rPr>"
                    + "<a:t>Generated by PROTON AI</a:t></a:r></a:p>");
        }
        int titleSz = (idx == 1) ? 3400 : 2800;
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>\n"
                + "<p:sld xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" "
                + "xmlns:p=\"http://schemas.openxmlformats.org/presentationml/2006/main\">\n"
                + "  <p:cSld>\n"
                + "    <p:bg><p:bgPr><a:solidFill><a:srgbClr val=\"0F172A\"/></a:solidFill><a:effectLst/></p:bgPr></p:bg>\n"
                + "    <p:spTree>\n"
                + "      <p:nvGrpSpPr><p:cNvPr id=\"1\" name=\"\"/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr>\n"
                + "      <p:grpSpPr><a:xfrm><a:off x=\"0\" y=\"0\"/><a:ext cx=\"0\" cy=\"0\"/><a:chOff x=\"0\" y=\"0\"/><a:chExt cx=\"0\" cy=\"0\"/></a:xfrm></p:grpSpPr>\n"
                + "      <p:sp><p:nvSpPr><p:cNvPr id=\"2\" name=\"Accent\"/><p:cNvSpPr/><p:nvPr/></p:nvSpPr>"
                + "<p:spPr><a:xfrm><a:off x=\"685800\" y=\"457200\"/><a:ext cx=\"1371600\" cy=\"73152\"/></a:xfrm>"
                + "<a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom><a:solidFill><a:srgbClr val=\"38BDF8\"/></a:solidFill><a:ln><a:noFill/></a:ln></p:spPr></p:sp>\n"
                + "      <p:sp><p:nvSpPr><p:cNvPr id=\"3\" name=\"Title\"/><p:cNvSpPr txBox=\"1\"/><p:nvPr/></p:nvSpPr>"
                + "<p:spPr><a:xfrm><a:off x=\"685800\" y=\"640080\"/><a:ext cx=\"10820400\" cy=\"1097280\"/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr>"
                + "<p:txBody><a:bodyPr wrap=\"square\"/><a:lstStyle/><a:p><a:r><a:rPr lang=\"en-US\" sz=\"" + titleSz + "\" b=\"1\" dirty=\"0\">"
                + "<a:solidFill><a:srgbClr val=\"F8FAFC\"/></a:solidFill></a:rPr><a:t>" + xmlEscape(sp.title) + "</a:t></a:r></a:p></p:txBody></p:sp>\n"
                + "      <p:sp><p:nvSpPr><p:cNvPr id=\"4\" name=\"Body\"/><p:cNvSpPr txBox=\"1\"/><p:nvPr/></p:nvSpPr>"
                + "<p:spPr><a:xfrm><a:off x=\"685800\" y=\"1920240\"/><a:ext cx=\"10820400\" cy=\"4206240\"/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr>"
                + "<p:txBody><a:bodyPr wrap=\"square\"/><a:lstStyle/>" + bulletsXml + "</p:txBody></p:sp>\n"
                + "      <p:sp><p:nvSpPr><p:cNvPr id=\"5\" name=\"Footer\"/><p:cNvSpPr txBox=\"1\"/><p:nvPr/></p:nvSpPr>"
                + "<p:spPr><a:xfrm><a:off x=\"685800\" y=\"6263640\"/><a:ext cx=\"10820400\" cy=\"365760\"/></a:xfrm><a:prstGeom prst=\"rect\"><a:avLst/></a:prstGeom></p:spPr>"
                + "<p:txBody><a:bodyPr wrap=\"square\"/><a:lstStyle/><a:p><a:pPr algn=\"r\"/><a:r><a:rPr lang=\"en-US\" sz=\"1050\"><a:solidFill><a:srgbClr val=\"64748B\"/></a:solidFill></a:rPr>"
                + "<a:t>" + xmlEscape(AppState.APP_NAME + " \u00B7 Slide " + idx + " of " + total) + "</a:t></a:r></a:p></p:txBody></p:sp>\n"
                + "    </p:spTree>\n"
                + "  </p:cSld>\n"
                + "  <p:clrMapOvr><a:masterClrMapping/></p:clrMapOvr>\n"
                + "</p:sld>";
    }

    /* ---------------- 4. NATIVE PDF 1.4 GENERATOR ---------------- */

    private static String pdfSafeText(String s) {
        if (s == null) return "";
        String t = s.replace('\u2022', '-')
                .replace('\u2014', '-').replace('\u2013', '-')
                .replace('\u2018', '\'').replace('\u2019', '\'')
                .replace('\u201C', '"').replace('\u201D', '"')
                .replace('\u2026', '.').replace('\t', ' ');
        StringBuilder sb = new StringBuilder(t.length());
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c >= 32 && c <= 255) sb.append(c);
            else if (c > 255) sb.append(' ');
        }
        return sb.toString();
    }

    private static String pdfEscape(String s) {
        String safe = pdfSafeText(s);
        return safe.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)");
    }

    private static List<String> wrapPdfLine(String text, float fontSize, float maxWidthPt) {
        List<String> out = new ArrayList<>();
        String t = pdfSafeText(text).trim();
        if (t.isEmpty()) { out.add(""); return out; }
        float avgCharW = fontSize * 0.50f;
        int maxChars = Math.max(24, (int) (maxWidthPt / avgCharW));
        while (t.length() > maxChars) {
            int cut = t.lastIndexOf(' ', maxChars);
            if (cut <= 0) cut = maxChars;
            out.add(t.substring(0, cut).trim());
            t = t.substring(cut).trim();
        }
        if (!t.isEmpty()) out.add(t);
        return out;
    }

    public static Path buildPdf(Path out, String title, String content) throws IOException {
        Path dest = enforceExtension(out, title, "pdf");
        if (dest.getParent() != null) Files.createDirectories(dest.getParent());

        List<String> pageStreams = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        final float marginX = 54f, maxW = 504f, topY = 738f, bottomY = 64f;
        float[] yRef = {topY};

        Runnable finishPage = () -> {
            pageStreams.add(cur.toString());
            cur.setLength(0);
            yRef[0] = topY;
        };

        String md = content == null ? "" : content.replace("\r\n", "\n");
        String[] rawLines = md.split("\n", -1);
        String cleanTitle = title == null ? "" : title.trim();
        boolean firstHasH1 = rawLines.length > 0 && rawLines[0].trim().startsWith("# ");
        if (!cleanTitle.isEmpty() && !firstHasH1) {
            for (String wl : wrapPdfLine(cleanTitle, 18f, maxW)) {
                cur.append(String.format(Locale.US, "BT /F2 18 Tf 0.06 0.09 0.16 rg %.1f %.1f Td (%s) Tj ET\n",
                        marginX, yRef[0], pdfEscape(wl)));
                yRef[0] -= 24f;
            }
            cur.append(String.format(Locale.US, "0.22 0.74 0.97 RG 1.2 w %.1f %.1f m %.1f %.1f l S\n",
                    marginX, yRef[0] + 8f, marginX + maxW, yRef[0] + 8f));
            yRef[0] -= 10f;
        }

        for (String raw : rawLines) {
            String t = raw.trim();
            if (t.isEmpty()) {
                yRef[0] -= 8f;
                if (yRef[0] < bottomY) finishPage.run();
                continue;
            }
            String font = "/F1";
            float sz = 10.5f;
            float lead = 15f;
            float indent = 0f;
            String text = t;

            if (t.startsWith("### ")) {
                font = "/F2"; sz = 12f; lead = 17f; yRef[0] -= 4f;
                text = t.substring(4).trim().replace("**", "");
            } else if (t.startsWith("## ")) {
                font = "/F2"; sz = 14f; lead = 19f; yRef[0] -= 8f;
                text = t.substring(3).trim().replace("**", "");
            } else if (t.startsWith("# ")) {
                font = "/F2"; sz = 17f; lead = 23f; yRef[0] -= 6f;
                text = t.substring(2).trim().replace("**", "");
            } else if (t.startsWith("|") && isMdSeparatorRow(t)) {
                continue;
            } else if (t.startsWith("|")) {
                List<String> cols = splitMdRow(t);
                text = String.join("   |   ", cols).replace("**", "");
                sz = 9.5f; lead = 14f;
            } else if (t.matches("^(?:[-*+]|\\u2022)\\s+.*")) {
                indent = 12f;
                text = "-  " + t.replaceFirst("^(?:[-*+]|\\u2022)\\s+", "").replace("**", "");
            } else {
                text = t.replace("**", "");
            }

            List<String> wrapped = wrapPdfLine(text, sz, maxW - indent);
            for (String wl : wrapped) {
                if (yRef[0] - lead < bottomY) finishPage.run();
                cur.append(String.format(Locale.US, "BT %s %.1f Tf 0.12 0.16 0.23 rg %.1f %.1f Td (%s) Tj ET\n",
                        font, sz, marginX + indent, yRef[0], pdfEscape(wl)));
                yRef[0] -= lead;
            }
        }
        if (cur.length() > 0 || pageStreams.isEmpty()) finishPage.run();

        int totalPages = pageStreams.size();
        for (int p = 0; p < totalPages; p++) {
            String footer = String.format(Locale.US,
                    "BT /F1 8.5 Tf 0.45 0.50 0.58 rg 54.0 34.0 Td (%s) Tj ET\n",
                    pdfEscape(AppState.APP_NAME + "  -  Page " + (p + 1) + " of " + totalPages));
            pageStreams.set(p, pageStreams.get(p) + footer);
        }

        // Write valid PDF 1.4 binary with exact byte-offset xref table
        ByteArrayOutputStream pdf = new ByteArrayOutputStream(8192);
        pdf.write("%PDF-1.4\n%\u00E2\u00E3\u00CF\u00D3\n".getBytes(StandardCharsets.ISO_8859_1));
        int objCount = 4 + totalPages * 2;
        long[] offsets = new long[objCount + 1];

        StringBuilder kids = new StringBuilder();
        for (int p = 0; p < totalPages; p++) {
            int pageObj = 5 + p * 2;
            if (p > 0) kids.append(' ');
            kids.append(pageObj).append(" 0 R");
        }

        writePdfObj(pdf, offsets, 1, "<< /Type /Catalog /Pages 2 0 R >>");
        writePdfObj(pdf, offsets, 2, "<< /Type /Pages /Kids [ " + kids + " ] /Count " + totalPages + " >>");
        writePdfObj(pdf, offsets, 3, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>");
        writePdfObj(pdf, offsets, 4, "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica-Bold /Encoding /WinAnsiEncoding >>");

        for (int p = 0; p < totalPages; p++) {
            int pageObj = 5 + p * 2;
            int contentObj = 6 + p * 2;
            byte[] streamBytes = pageStreams.get(p).getBytes(StandardCharsets.ISO_8859_1);
            writePdfObj(pdf, offsets, pageObj,
                    "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 3 0 R /F2 4 0 R >> >> /Contents " + contentObj + " 0 R >>");
            offsets[contentObj] = pdf.size();
            pdf.write((contentObj + " 0 obj\n<< /Length " + streamBytes.length + " >>\nstream\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            pdf.write(streamBytes);
            pdf.write("\nendstream\nendobj\n".getBytes(StandardCharsets.ISO_8859_1));
        }

        long xrefStart = pdf.size();
        StringBuilder xref = new StringBuilder();
        xref.append("xref\n0 ").append(objCount + 1).append('\n');
        xref.append("0000000000 65535 f \n");
        for (int id = 1; id <= objCount; id++) {
            xref.append(String.format(Locale.US, "%010d 00000 n \n", offsets[id]));
        }
        xref.append("trailer\n<< /Size ").append(objCount + 1).append(" /Root 1 0 R >>\n");
        xref.append("startxref\n").append(xrefStart).append("\n%%EOF\n");
        pdf.write(xref.toString().getBytes(StandardCharsets.ISO_8859_1));

        Files.write(dest, pdf.toByteArray());
        return dest;
    }

    private static void writePdfObj(ByteArrayOutputStream pdf, long[] offsets, int id, String dict) throws IOException {
        offsets[id] = pdf.size();
        pdf.write((id + " 0 obj\n" + dict + "\nendobj\n").getBytes(StandardCharsets.ISO_8859_1));
    }
}
