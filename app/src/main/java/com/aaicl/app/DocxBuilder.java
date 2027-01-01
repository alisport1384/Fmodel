package com.aaicl.app;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

/**
 * Structured DOCX creation and targeted editing (checkpoint 42).
 *
 * The previous create path emitted bare left-aligned paragraphs on Letter
 * paper (no headings, tables, RTL, fonts, or page control), and the only
 * edit path was literal find/replace, which cannot fill the empty cells of
 * a form table. This builder constructs a small, valid DOCX package with
 * precise framing: page size/margins, headings, aligned paragraphs with
 * optional bold/italic/size/color, RTL auto-detection for Persian/Arabic
 * text, and tables with borders, column widths and shaded header rows.
 * It can also set a single table cell (even an empty one) and append
 * blocks to an existing document while preserving every other package
 * part byte-for-byte.
 *
 * Pure Java on purpose: the model classes are filled by NativeBridge from
 * JSON, and the logic is covered by JVM unit tests (DocxBuilderTest).
 */
public final class DocxBuilder {
    private static final String W_NS = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final int MAX_DOC_BYTES = 8 * 1024 * 1024;
    private static final int MAX_UNPACKED_BYTES = 24 * 1024 * 1024;
    private static final int MAX_BLOCKS = 500;
    private static final int MAX_TEXT_CHARS_PER_BLOCK = 20000;
    private static final int MAX_TOTAL_TEXT_CHARS = 200000;
    private static final int MAX_TABLE_ROWS = 200;
    private static final int MAX_TABLE_COLS = 50;

    /** One paragraph (or heading) with optional direct formatting. */
    public static final class Para {
        public String text = "";
        public Boolean bold;
        public Boolean italic;
        public Double sizePt;
        public String align; // left|center|right|justify
        public Boolean rtl;  // null = auto-detect from the text script
        public String color; // RRGGBB hex
        public Double spaceBeforePt;
        public Double spaceAfterPt;
    }

    /** One table cell; text may contain \n for multiple paragraphs. */
    public static final class Cell {
        public String text = "";
        public Boolean bold;
        public String align;
        public Boolean rtl;
        public String shade; // RRGGBB hex or null
        public Double sizePt;
    }

    /** A framed table with optional fixed column widths and shaded header rows. */
    public static final class Table {
        public List<List<Cell>> rows = new ArrayList<>();
        public List<Double> colWidthsPt;
        public Integer headerRows;
        public String shadeHeader = "D9E2F3";
        public String borderColor = "888888";
        public Double fontSizePt;
        public String align; // left|center|right
    }

    /** kind: paragraph | heading | table | blank */
    public static final class Block {
        public String kind = "paragraph";
        public Para para;
        public Table table;
        public int headingLevel = 1;
    }

    public static final class Page {
        public String size = "A4"; // A4|A5|A3|Letter|Legal|CUSTOM
        public int customWTwips;   // used when size is CUSTOM (append path)
        public int customHTwips;
        public double marginTopMm = 20;
        public double marginRightMm = 20;
        public double marginBottomMm = 20;
        public double marginLeftMm = 20;
    }

    public static final class Fonts {
        public String ascii = "Calibri";
        public String cs = "Arial";
    }

    public static final Fonts DEFAULT_FONTS = new Fonts();

    private DocxBuilder() {}

    // ------------------------------------------------------------------ create

    public static byte[] create(List<Block> blocks, Page page, Fonts fonts) throws Exception {
        if (blocks == null || blocks.isEmpty()) throw new IllegalArgumentException("محتوای سند خالی است؛ دست‌کم یک بلوک لازم است.");
        if (blocks.size() > MAX_BLOCKS) throw new IllegalArgumentException("تعداد بلوک‌های سند از سقف " + MAX_BLOCKS + " بیشتر است.");
        if (page == null) page = new Page();
        if (fonts == null) fonts = DEFAULT_FONTS;
        StringBuilder body = new StringBuilder();
        int totalChars = 0;
        for (Block b : blocks) {
            totalChars += blockTextChars(b);
            if (totalChars > MAX_TOTAL_TEXT_CHARS) throw new IllegalArgumentException("متن کلی سند از حد مجاز بیشتر است.");
            body.append(blockXml(b, fonts, page, "w", true));
        }
        boolean rtlDoc = documentIsRtl(blocks);
        body.append(sectPrXml(page, "w", rtlDoc));
        String document = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:document xmlns:w=\"" + W_NS + "\" xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\">"
                + "<w:body>" + body + "</w:body></w:document>";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(out);
        put(zip, "[Content_Types].xml",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/>"
                + "<Override PartName=\"/word/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml\"/>"
                + "<Override PartName=\"/word/fontTable.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.fontTable+xml\"/>"
                + "<Override PartName=\"/word/settings.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.settings+xml\"/>"
                + "</Types>");
        put(zip, "_rels/.rels",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/>"
                + "</Relationships>");
        put(zip, "word/document.xml", document);
        put(zip, "word/styles.xml", stylesXml(fonts, rtlDoc));
        put(zip, "word/settings.xml", settingsXml(rtlDoc));
        put(zip, "word/fontTable.xml", fontTableXml(fonts));
        put(zip, "word/_rels/document.xml.rels",
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>"
                + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/fontTable\" Target=\"fontTable.xml\"/>"
                + "<Relationship Id=\"rId3\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/settings\" Target=\"settings.xml\"/>"
                + "</Relationships>");
        zip.close();
        byte[] bytes = out.toByteArray();
        if (bytes.length > MAX_DOC_BYTES) throw new IllegalArgumentException("حجم سند ساخته‌شده از حد مجاز بیشتر است.");
        return bytes;
    }

    // ---------------------------------------------------------------- set cell

    /**
     * Sets the text of one table cell (0-based table/row/column) in an
     * existing DOCX, creating the paragraph when the cell is empty. All
     * other package parts and the cell properties are preserved.
     */
    public static byte[] setCellText(byte[] docx, int tableIndex, int row, int col, Cell spec) throws Exception {
        if (spec == null) spec = new Cell();
        if (spec.text == null) spec.text = "";
        if (spec.text.length() > MAX_TEXT_CHARS_PER_BLOCK) throw new IllegalArgumentException("متن خانه از حد مجاز بیشتر است.");
        byte[] xml = zipEntry(docx, "word/document.xml");
        if (xml == null) throw new IllegalArgumentException("ساختار فایل DOCX معتبر نیست.");
        Document d = parseXml(xml);
        NodeList tables = d.getElementsByTagNameNS(W_NS, "tbl");
        if (tableIndex < 0 || tableIndex >= tables.getLength()) {
            throw new IllegalArgumentException("جدول شمارهٔ " + (tableIndex + 1) + " در سند یافت نشد (تعداد جدول‌ها: " + tables.getLength() + ").");
        }
        Element table = (Element) tables.item(tableIndex);
        List<Element> rows = childElements(table, "tr");
        if (row < 0 || row >= rows.size()) {
            throw new IllegalArgumentException("ردیف شمارهٔ " + (row + 1) + " در جدول یافت نشد (تعداد ردیف‌ها: " + rows.size() + ").");
        }
        List<Element> cells = childElements(rows.get(row), "tc");
        if (col < 0 || col >= cells.size()) {
            throw new IllegalArgumentException("ستون شمارهٔ " + (col + 1) + " در ردیف یافت نشد (تعداد ستون‌ها: " + cells.size() + ").");
        }
        Element cell = cells.get(col);
        String prefix = prefixOf(cell);
        // Remove existing paragraphs; keep tcPr and any other cell properties.
        List<Node> toRemove = new ArrayList<>();
        NodeList children = cell.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node n = children.item(i);
            if ("p".equals(local(n))) toRemove.add(n);
        }
        for (Node n : toRemove) cell.removeChild(n);
        boolean rtl = spec.rtl != null ? spec.rtl : looksRtl(spec.text);
        String[] lines = spec.text.split("\n", -1);
        for (String line : lines) {
            Para p = new Para();
            p.text = line;
            p.bold = spec.bold;
            p.align = spec.align;
            p.rtl = rtl;
            p.sizePt = spec.sizePt;
            Element pel = paragraphElement(d, p, DEFAULT_FONTS, prefix, 0, false);
            cell.appendChild(pel);
        }
        byte[] changed = serializeXml(d);
        return rewriteZip(docx, "word/document.xml", changed);
    }

    // ------------------------------------------------------------------ append

    /**
     * Appends blocks before the final section properties of an existing
     * DOCX. The generated XML reuses the document's own w: prefix when one
     * is found, and the result is re-parsed before writing so a malformed
     * splice can never replace the user's file.
     */
    public static byte[] appendBlocks(byte[] docx, List<Block> blocks, Fonts fonts) throws Exception {
        if (blocks == null || blocks.isEmpty()) throw new IllegalArgumentException("محتوای افزوده‌شده خالی است.");
        if (blocks.size() > MAX_BLOCKS) throw new IllegalArgumentException("تعداد بلوک‌های افزوده‌شده از سقف " + MAX_BLOCKS + " بیشتر است.");
        if (fonts == null) fonts = DEFAULT_FONTS;
        byte[] xml = zipEntry(docx, "word/document.xml");
        if (xml == null) throw new IllegalArgumentException("ساختار فایل DOCX معتبر نیست.");
        String text = new String(xml, StandardCharsets.UTF_8);
        String prefix = detectBodyPrefix(text);
        Page page = existingPageGuess(text, prefix);
        StringBuilder insert = new StringBuilder();
        int totalChars = 0;
        for (Block b : blocks) {
            totalChars += blockTextChars(b);
            if (totalChars > MAX_TOTAL_TEXT_CHARS) throw new IllegalArgumentException("متن افزوده‌شده از حد مجاز بیشتر است.");
            insert.append(blockXml(b, fonts, page, prefix, false));
        }
        String spliced = spliceBeforeSectPr(text, insert.toString(), prefix);
        byte[] splicedBytes = spliced.getBytes(StandardCharsets.UTF_8);
        parseXml(splicedBytes); // validation: never write malformed XML back
        return rewriteZip(docx, "word/document.xml", splicedBytes);
    }

    private static String spliceBeforeSectPr(String xml, String insert, String prefix) {
        int bodyClose = xml.lastIndexOf("</" + prefix + ":body>");
        if (bodyClose < 0) throw new IllegalArgumentException("ساختار بدنهٔ سند DOCX معتبر نیست.");
        int sect = xml.lastIndexOf("<" + prefix + ":sectPr", bodyClose);
        if (sect < 0) return xml.substring(0, bodyClose) + insert + xml.substring(bodyClose);
        int tagEnd = xml.indexOf('>', sect);
        if (tagEnd < 0 || tagEnd > bodyClose) throw new IllegalArgumentException("ساختار بخش‌بندی سند DOCX معتبر نیست.");
        String openTag = xml.substring(sect, tagEnd + 1);
        if (openTag.endsWith("/>")) {
            // Self-closing sectPr: re-open it around the inserted blocks.
            return xml.substring(0, sect) + insert + "<" + prefix + ":sectPr/>" + xml.substring(tagEnd + 1);
        }
        return xml.substring(0, sect) + insert + xml.substring(sect);
    }

    private static String detectBodyPrefix(String xml) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("</([A-Za-z0-9_]+):body\\s*>").matcher(xml);
        if (m.find()) return m.group(1);
        java.util.regex.Matcher m2 = java.util.regex.Pattern.compile("<([A-Za-z0-9_]+):sectPr[\\s>]").matcher(xml);
        if (m2.find()) return m2.group(1);
        return "w";
    }

    /** Best-effort page metrics from the existing sectPr (for table widths). */
    private static Page existingPageGuess(String xml, String prefix) {
        Page page = new Page();
        try {
            java.util.regex.Matcher sz = java.util.regex.Pattern.compile(
                    "<" + prefix + ":pgSz[^>]*w:w=\"(\\d+)\"[^>]*w:h=\"(\\d+)\"").matcher(xml);
            if (sz.find()) {
                int w = Integer.parseInt(sz.group(1)), h = Integer.parseInt(sz.group(2));
                // twips -> mm stored back through the same fields
                page.size = (Math.abs(w - 11906) < 60 && Math.abs(h - 16838) < 60) ? "A4" : "CUSTOM";
                pageCustomTwipsW = w; pageCustomTwipsH = h;
            }
            java.util.regex.Matcher mar = java.util.regex.Pattern.compile(
                    "<" + prefix + ":pgMar[^>]*(?:w:top=\"(\\d+)\")?[^>]*(?:w:right=\"(\\d+)\")?[^>]*(?:w:bottom=\"(\\d+)\")?[^>]*(?:w:left=\"(\\d+)\")?").matcher(xml);
            if (mar.find()) {
                if (mar.group(1) != null) page.marginTopMm = twipsToMm(Integer.parseInt(mar.group(1)));
                if (mar.group(2) != null) page.marginRightMm = twipsToMm(Integer.parseInt(mar.group(2)));
                if (mar.group(3) != null) page.marginBottomMm = twipsToMm(Integer.parseInt(mar.group(3)));
                if (mar.group(4) != null) page.marginLeftMm = twipsToMm(Integer.parseInt(mar.group(4)));
            }
        } catch (Throwable ignored) { }
        return page;
    }

    // Thread-local-free simple carriers for a CUSTOM page size inside append.
    private static int pageCustomTwipsW = 0;
    private static int pageCustomTwipsH = 0;

    // ------------------------------------------------------------ XML builders

    private static String blockXml(Block b, Fonts fonts, Page page, String px, boolean forCreate) throws Exception {
        if (b == null) b = new Block();
        String kind = b.kind == null ? "paragraph" : b.kind.trim().toLowerCase(java.util.Locale.ROOT);
        if ("blank".equals(kind) || "spacer".equals(kind) || "empty".equals(kind)) {
            return "<" + px + ":p/>";
        }
        if ("table".equals(kind)) {
            if (b.table == null) throw new IllegalArgumentException("بلوک جدول خالی است.");
            return tableXml(b.table, fonts, page, px);
        }
        Para p = b.para == null ? new Para() : b.para;
        if (p.text == null) p.text = "";
        if (p.text.length() > MAX_TEXT_CHARS_PER_BLOCK) throw new IllegalArgumentException("متن یک بلوک از حد مجاز بیشتر است.");
        int level = 0;
        if ("heading".equals(kind) || "h".equals(kind) || "title".equals(kind)) {
            level = Math.max(1, Math.min(6, b.headingLevel));
            if ("title".equals(kind)) level = 1;
        }
        StringBuilder sb = new StringBuilder();
        for (String line : p.text.split("\n", -1)) {
            Para lp = copyPara(p);
            lp.text = line;
            sb.append(paragraphXmlString(lp, fonts, px, level, forCreate));
        }
        return sb.toString();
    }

    private static Para copyPara(Para p) {
        Para c = new Para();
        c.text = p.text; c.bold = p.bold; c.italic = p.italic; c.sizePt = p.sizePt;
        c.align = p.align; c.rtl = p.rtl; c.color = p.color;
        c.spaceBeforePt = p.spaceBeforePt; c.spaceAfterPt = p.spaceAfterPt;
        return c;
    }

    private static String paragraphXmlString(Para p, Fonts fonts, String px, int headingLevel, boolean forCreate) {
        boolean rtl = p.rtl != null ? p.rtl : looksRtl(p.text);
        StringBuilder sb = new StringBuilder();
        sb.append("<").append(px).append(":p>");
        StringBuilder pPr = new StringBuilder();
        // CT_PPrBase order: keepNext ... bidi ... spacing ... jc. Checkpoint 49
        // keeps that sequence (bidi before spacing) so schema-validating
        // readers do not drop the direction flag.
        if (headingLevel > 0) {
            pPr.append("<").append(px).append(":keepNext/>");
            pPr.append("<").append(px).append(":outlineLvl w:val=\"").append(headingLevel - 1).append("\"/>");
        }
        if (rtl) pPr.append("<").append(px).append(":bidi/>");
        if (headingLevel > 0) {
            double before = p.spaceBeforePt != null ? p.spaceBeforePt : (headingLevel == 1 ? 14 : 10);
            double after = p.spaceAfterPt != null ? p.spaceAfterPt : 6;
            pPr.append("<").append(px).append(":spacing w:before=\"").append(Math.round(before * 20))
               .append("\" w:after=\"").append(Math.round(after * 20)).append("\"/>");
        } else if (p.spaceBeforePt != null || p.spaceAfterPt != null) {
            pPr.append("<").append(px).append(":spacing");
            if (p.spaceBeforePt != null) pPr.append(" w:before=\"").append(Math.round(p.spaceBeforePt * 20)).append("\"");
            if (p.spaceAfterPt != null) pPr.append(" w:after=\"").append(Math.round(p.spaceAfterPt * 20)).append("\"");
            pPr.append("/>");
        }
        String jc = jcValue(p.align);
        if (rtl) {
            // In a bidi paragraph Word reads jc=right as the logical END
            // (visual left). The leading edge is start, the trailing edge end.
            if ("right".equals(jc)) jc = "start";
            else if ("left".equals(jc)) jc = "end";
            else if (jc == null && (forCreate || headingLevel > 0)) jc = "start";
        }
        if (jc != null) {
            pPr.append("<").append(px).append(":jc w:val=\"").append(jc).append("\"/>");
        }
        if (pPr.length() > 0) sb.append("<").append(px).append(":pPr>").append(pPr).append("</").append(px).append(":pPr>");
        sb.append("<").append(px).append(":r>");
        String rPr = runPropsXml(p, fonts, px, headingLevel, rtl);
        if (!rPr.isEmpty()) sb.append("<").append(px).append(":rPr>").append(rPr).append("</").append(px).append(":rPr>");
        sb.append("<").append(px).append(":t xml:space=\"preserve\">").append(xmlEscape(p.text)).append("</").append(px).append(":t>");
        sb.append("</").append(px).append(":r></").append(px).append(":p>");
        return sb.toString();
    }

    private static String runPropsXml(Para p, Fonts fonts, String px, int headingLevel, boolean rtl) {
        StringBuilder r = new StringBuilder();
        r.append("<").append(px).append(":rFonts w:ascii=\"").append(xmlEscape(fonts.ascii))
         .append("\" w:hAnsi=\"").append(xmlEscape(fonts.ascii))
         .append("\" w:cs=\"").append(xmlEscape(fonts.cs))
         .append("\" w:eastAsia=\"").append(xmlEscape(fonts.ascii)).append("\"/>");
        if (rtl) r.append("<").append(px).append(":rtl/>");
        boolean bold = p.bold != null ? p.bold : headingLevel > 0;
        if (bold) r.append("<").append(px).append(":b/><").append(px).append(":bCs/>");
        if (p.italic != null && p.italic) r.append("<").append(px).append(":i/><").append(px).append(":iCs/>");
        Double size = p.sizePt;
        if (size == null && headingLevel > 0) size = headingLevel == 1 ? 18.0 : headingLevel == 2 ? 15.0 : 13.0;
        if (size != null && size > 0) {
            r.append("<").append(px).append(":sz w:val=\"").append(Math.round(size * 2)).append("\"/>");
            r.append("<").append(px).append(":szCs w:val=\"").append(Math.round(size * 2)).append("\"/>");
        }
        if (p.color != null && p.color.matches("[0-9A-Fa-f]{6}")) {
            r.append("<").append(px).append(":color w:val=\"").append(p.color.toUpperCase(java.util.Locale.ROOT)).append("\"/>");
        }
        if (rtl) r.append("<").append(px).append(":lang w:val=\"fa-IR\" w:bidi=\"fa-IR\"/>");
        return r.toString();
    }

    private static String tableXml(Table t, Fonts fonts, Page page, String px) throws Exception {
        if (t.rows == null || t.rows.isEmpty()) throw new IllegalArgumentException("جدول حداقل یک ردیف لازم دارد.");
        if (t.rows.size() > MAX_TABLE_ROWS) throw new IllegalArgumentException("تعداد ردیف‌های جدول از سقف مجاز بیشتر است.");
        int cols = 0;
        for (List<Cell> row : t.rows) {
            if (row == null) continue;
            cols = Math.max(cols, row.size());
            for (Cell c : row) {
                String ct = c == null || c.text == null ? "" : c.text;
                if (ct.length() > MAX_TEXT_CHARS_PER_BLOCK) throw new IllegalArgumentException("متن یک خانه از حد مجاز بیشتر است.");
            }
        }
        if (cols == 0) throw new IllegalArgumentException("جدول حداقل یک ستون لازم دارد.");
        if (cols > MAX_TABLE_COLS) throw new IllegalArgumentException("تعداد ستون‌های جدول از سقف مجاز بیشتر است.");
        int headerRows = t.headerRows == null ? 0 : Math.max(0, Math.min(t.rows.size(), t.headerRows));
        int[] pg = pageSizeTwips(page);
        double contentWidthPt = Math.max(72.0, (pg[0] - mmToTwips(page.marginLeftMm) - mmToTwips(page.marginRightMm)) / 20.0);
        List<Double> widths = t.colWidthsPt;
        boolean fixed = widths != null && widths.size() == cols;
        double[] colPt = new double[cols];
        if (fixed) {
            for (int i = 0; i < cols; i++) colPt[i] = widths.get(i) == null ? contentWidthPt / cols : Math.max(36.0, widths.get(i));
        } else {
            for (int i = 0; i < cols; i++) colPt[i] = contentWidthPt / cols;
        }
        String border = (t.borderColor != null && t.borderColor.matches("[0-9A-Fa-f]{6}")) ? t.borderColor.toUpperCase(java.util.Locale.ROOT) : "888888";
        // Direction follows the cells, not the first cell: a leading
        // row-number column (digits only) is neutral and must not decide the
        // table. Explicit per-cell rtl wins; otherwise majority of scripted cells.
        int rtlCells = 0, ltrCells = 0;
        for (List<Cell> row : t.rows) {
            if (row == null) continue;
            for (Cell c : row) {
                if (c == null) continue;
                if (c.rtl != null) { if (c.rtl) rtlCells++; else ltrCells++; continue; }
                String ct = c.text == null ? "" : c.text.trim();
                if (ct.isEmpty()) continue;
                if (looksRtl(ct)) rtlCells++;
                else if (hasLetter(ct)) ltrCells++;
            }
        }
        boolean tableRtl = rtlCells > 0 && rtlCells >= ltrCells;
        String tableJc = jcValue(t.align);
        if (tableJc == null) tableJc = tableRtl ? "right" : "left";
        StringBuilder sb = new StringBuilder();
        sb.append("<").append(px).append(":tbl><").append(px).append(":tblPr>");
        // CT_TblPrBase order: bidiVisual comes before tblW; tblBorders before tblLayout.
        if (tableRtl) sb.append("<").append(px).append(":bidiVisual/>");
        sb.append("<").append(px).append(":tblW w:w=\"").append(fixed ? Math.round(sum(colPt) * 20) : 0)
          .append("\" w:type=\"").append(fixed ? "dxa" : "auto").append("\"/>");
        sb.append("<").append(px).append(":jc w:val=\"").append(tableJc).append("\"/>");
        sb.append("<").append(px).append(":tblBorders>");
        for (String edge : new String[]{"top", "left", "bottom", "right", "insideH", "insideV"}) {
            sb.append("<").append(px).append(":").append(edge)
              .append(" w:val=\"single\" w:sz=\"4\" w:space=\"0\" w:color=\"").append(border).append("\"/>");
        }
        sb.append("</").append(px).append(":tblBorders>");
        if (fixed) sb.append("<").append(px).append(":tblLayout w:type=\"fixed\"/>");
        sb.append("</").append(px).append(":tblPr>");
        sb.append("<").append(px).append(":tblGrid>");
        for (double wpt : colPt) sb.append("<").append(px).append(":gridCol w:w=\"").append(Math.round(wpt * 20)).append("\"/>");
        sb.append("</").append(px).append(":tblGrid>");
        for (int r = 0; r < t.rows.size(); r++) {
            List<Cell> row = t.rows.get(r);
            sb.append("<").append(px).append(":tr>");
            if (r < headerRows) sb.append("<").append(px).append(":trPr><").append(px).append(":tblHeader/></").append(px).append(":trPr>");
            for (int c = 0; c < cols; c++) {
                Cell cell = row != null && c < row.size() && row.get(c) != null ? row.get(c) : new Cell();
                boolean header = r < headerRows;
                sb.append("<").append(px).append(":tc><").append(px).append(":tcPr>");
                sb.append("<").append(px).append(":tcW w:w=\"").append(Math.round(colPt[c] * 20)).append("\" w:type=\"dxa\"/>");
                String shade = cell.shade;
                if (shade == null && header && t.shadeHeader != null) shade = t.shadeHeader;
                if (shade != null && shade.matches("[0-9A-Fa-f]{6}")) {
                    sb.append("<").append(px).append(":shd w:val=\"clear\" w:color=\"auto\" w:fill=\"").append(shade.toUpperCase(java.util.Locale.ROOT)).append("\"/>");
                }
                sb.append("<").append(px).append(":vAlign w:val=\"center\"/>");
                sb.append("</").append(px).append(":tcPr>");
                Para base = new Para();
                base.text = cell.text == null ? "" : cell.text;
                base.bold = cell.bold != null ? cell.bold : (header ? Boolean.TRUE : null);
                base.align = cell.align;
                base.rtl = cell.rtl;
                base.sizePt = cell.sizePt != null ? cell.sizePt : t.fontSizePt;
                for (String line : base.text.split("\n", -1)) {
                    Para lp = copyPara(base);
                    lp.text = line;
                    sb.append(paragraphXmlString(lp, fonts, px, 0, true));
                }
                sb.append("</").append(px).append(":tc>");
            }
            sb.append("</").append(px).append(":tr>");
        }
        sb.append("</").append(px).append(":tbl>");
        return sb.toString();
    }

    private static String sectPrXml(Page page, String px, boolean rtlDoc) {
        int[] pg = pageSizeTwips(page);
        // CT_SectPr sequence: ... cols, formProt, vAlign, noEndnote, titlePg,
        // textDirection, bidi, rtlGutter, docGrid ... The bidi element belongs
        // after cols and before docGrid (ECMA-376), not as the first child.
        return "<" + px + ":sectPr>"
                + "<" + px + ":pgSz w:w=\"" + pg[0] + "\" w:h=\"" + pg[1] + "\" w:orient=\"portrait\"/>"
                + "<" + px + ":pgMar w:top=\"" + mmToTwips(page.marginTopMm) + "\" w:right=\"" + mmToTwips(page.marginRightMm)
                + "\" w:bottom=\"" + mmToTwips(page.marginBottomMm) + "\" w:left=\"" + mmToTwips(page.marginLeftMm)
                + "\" w:header=\"720\" w:footer=\"720\" w:gutter=\"0\"/>"
                + "<" + px + ":cols w:space=\"720\"/>"
                + (rtlDoc ? "<" + px + ":bidi/>" : "")
                + "<" + px + ":docGrid w:linePitch=\"360\"/>"
                + "</" + px + ":sectPr>";
    }

    /**
     * The settings part is not decoration: without a registered
     * word/settings.xml some Word builds (iPad) open the file non-editable,
     * and without themeFontLang's bidi language Word never engages its RTL
     * pipeline for body/heading paragraphs (tables are unaffected because
     * bidiVisual is element-level). Emitted for every document; the bidi
     * language is declared only for RTL documents.
     */
    private static String settingsXml(boolean rtlDoc) {
        return "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:settings xmlns:w=\"" + W_NS + "\">"
                + "<w:themeFontLang w:val=\"en-US\" w:eastAsia=\"en-US\""
                + (rtlDoc ? " w:bidi=\"fa-IR\"" : "")
                + "/></w:settings>";
    }

    /** True when any block carries RTL script (explicit rtl or detected text). */
    private static boolean documentIsRtl(List<Block> blocks) {
        if (blocks == null) return false;
        for (Block b : blocks) {
            if (b == null) continue;
            if (b.para != null) {
                if (b.para.rtl != null ? b.para.rtl : looksRtl(b.para.text)) return true;
            }
            if (b.table != null && b.table.rows != null) {
                for (List<Cell> row : b.table.rows) {
                    if (row == null) continue;
                    for (Cell c : row) {
                        if (c == null) continue;
                        if (c.rtl != null ? c.rtl : looksRtl(c.text)) return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean hasLetter(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isLetter(text.charAt(i))) return true;
        }
        return false;
    }

    private static String stylesXml(Fonts fonts, boolean rtlDoc) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        sb.append("<w:styles xmlns:w=\"").append(W_NS).append("\">");
        sb.append("<w:docDefaults><w:rPrDefault><w:rPr>");
        sb.append("<w:rFonts w:ascii=\"").append(xmlEscape(fonts.ascii)).append("\" w:hAnsi=\"").append(xmlEscape(fonts.ascii))
          .append("\" w:cs=\"").append(xmlEscape(fonts.cs)).append("\"/>");
        sb.append("<w:sz w:val=\"24\"/><w:szCs w:val=\"24\"/><w:lang w:val=\"fa-IR\" w:bidi=\"fa-IR\"/>");
        sb.append("</w:rPr></w:rPrDefault>");
        if (rtlDoc) {
            sb.append("<w:pPrDefault><w:pPr><w:bidi/><w:jc w:val=\"start\"/></w:pPr></w:pPrDefault>");
        }
        sb.append("</w:docDefaults>");
        sb.append("<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:name w:val=\"Normal\"/>");
        sb.append("<w:qFormat/></w:style>");
        double[] sizes = {36, 30, 26};
        for (int i = 1; i <= 3; i++) {
            sb.append("<w:style w:type=\"paragraph\" w:styleId=\"Heading").append(i).append("\">");
            sb.append("<w:name w:val=\"heading ").append(i).append("\"/><w:basedOn w:val=\"Normal\"/><w:next w:val=\"Normal\"/>");
            sb.append("<w:uiPriority w:val=\"").append(8 + i).append("\"/><w:qFormat/>");
            sb.append("<w:pPr><w:keepNext/><w:spacing w:before=\"").append(i == 1 ? 280 : 200).append("\" w:after=\"120\"/>");
            sb.append("<w:outlineLvl w:val=\"").append(i - 1).append("\"/></w:pPr>");
            sb.append("<w:rPr><w:b/><w:bCs/><w:sz w:val=\"").append(sizes[i - 1]).append("\"/><w:szCs w:val=\"").append(sizes[i - 1]).append("\"/></w:rPr>");
            sb.append("</w:style>");
        }
        sb.append("</w:styles>");
        return sb.toString();
    }

    private static String fontTableXml(Fonts fonts) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        sb.append("<w:fonts xmlns:w=\"").append(W_NS).append("\">");
        for (String name : new String[]{fonts.ascii, fonts.cs}) {
            sb.append("<w:font w:name=\"").append(xmlEscape(name)).append("\">");
            sb.append("<w:charset w:val=\"00\"/><w:family w:val=\"swiss\"/><w:pitch w:val=\"variable\"/><w:sig w:usb0=\"00000000\" w:usb1=\"00000000\" w:usb2=\"00000000\" w:usb3=\"00000000\" w:csb0=\"00000000\" w:csb1=\"00000000\"/>");
            sb.append("</w:font>");
        }
        sb.append("</w:fonts>");
        return sb.toString();
    }

    // ------------------------------------------------------------- DOM helpers

    private static Element paragraphElement(Document d, Para p, Fonts fonts, String px, int headingLevel, boolean forCreate) throws Exception {
        // Build via string fragment parse for exact parity with create output.
        String frag = "<root xmlns:w=\"" + W_NS + "\">" + paragraphXmlString(p, fonts, px, headingLevel, forCreate) + "</root>";
        Document tmp = parseXml(frag.getBytes(StandardCharsets.UTF_8));
        Node fragRoot = tmp.getDocumentElement();
        Node pNode = fragRoot.getFirstChild();
        return (Element) d.importNode(pNode, true);
    }

    private static List<Element> childElements(Element parent, String local) {
        List<Element> out = new ArrayList<>();
        NodeList kids = parent.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            Node n = kids.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && local.equals(local(n))) out.add((Element) n);
        }
        return out;
    }

    private static String local(Node n) {
        String ln = n.getLocalName();
        if (ln != null) return ln;
        String nn = n.getNodeName();
        int idx = nn.indexOf(':');
        return idx >= 0 ? nn.substring(idx + 1) : nn;
    }

    private static String prefixOf(Element e) {
        String p = e.getPrefix();
        return p == null || p.isEmpty() ? "w" : p;
    }

    // -------------------------------------------------------------- page maths

    private static int[] pageSizeTwips(Page page) {
        String s = page == null || page.size == null ? "A4" : page.size.trim().toUpperCase(java.util.Locale.ROOT);
        if ("LETTER".equals(s)) return new int[]{12240, 15840};
        if ("LEGAL".equals(s)) return new int[]{12240, 20160};
        if ("A5".equals(s)) return new int[]{8391, 11906};
        if ("A3".equals(s)) return new int[]{16838, 23811};
        if ("CUSTOM".equals(s) && page != null && page.customWTwips > 0) return new int[]{page.customWTwips, page.customHTwips};
        return new int[]{11906, 16838}; // A4
    }

    private static int mmToTwips(double mm) {
        double v = Math.max(0, Math.min(200, mm));
        return (int) Math.round(v * 1440.0 / 25.4);
    }

    private static double twipsToMm(int twips) {
        return twips * 25.4 / 1440.0;
    }

    private static double sum(double[] xs) {
        double s = 0;
        for (double x : xs) s += x;
        return s;
    }

    private static String jcValue(String align) {
        if (align == null) return null;
        String a = align.trim().toLowerCase(java.util.Locale.ROOT);
        if ("center".equals(a) || "centre".equals(a)) return "center";
        if ("right".equals(a)) return "right";
        if ("justify".equals(a) || "both".equals(a) || "justified".equals(a)) return "both";
        if ("left".equals(a)) return "left";
        return null;
    }

    /** True when the text contains Hebrew/Arabic-script characters (incl. Persian). */
    public static boolean looksRtl(String text) {
        if (text == null) return false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c >= 0x0590 && c <= 0x05FF) || (c >= 0x0600 && c <= 0x06FF)
                    || (c >= 0x0750 && c <= 0x077F) || (c >= 0x08A0 && c <= 0x08FF)
                    || (c >= 0xFB1D && c <= 0xFDFF) || (c >= 0xFE70 && c <= 0xFEFF)) return true;
        }
        return false;
    }

    private static int blockTextChars(Block b) {
        if (b == null) return 0;
        int n = 0;
        if (b.table != null && b.table.rows != null) {
            for (List<Cell> row : b.table.rows) {
                if (row == null) continue;
                for (Cell c : row) n += c == null || c.text == null ? 0 : c.text.length();
            }
        }
        if (b.para != null && b.para.text != null) n += b.para.text.length();
        return n;
    }

    // ------------------------------------------------------------ zip plumbing

    private static Document parseXml(byte[] bytes) throws Exception {
        if (bytes == null) throw new IllegalArgumentException("دادهٔ XML خالی است.");
        String xmlText = new String(bytes, StandardCharsets.UTF_8);
        String upper = xmlText.toUpperCase(java.util.Locale.ROOT);
        if (upper.contains("<!DOCTYPE") || upper.contains("<!ENTITY")) {
            throw new IllegalArgumentException("DTD و entity در XML سند برای امنیت پشتیبانی نمی‌شوند.");
        }
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); } catch (Exception ignored) { }
        try { f.setFeature("http://xml.org/sax/features/external-general-entities", false); } catch (Exception ignored) { }
        try { f.setFeature("http://xml.org/sax/features/external-parameter-entities", false); } catch (Exception ignored) { }
        try { f.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", ""); } catch (Exception ignored) { }
        try { f.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", ""); } catch (Exception ignored) { }
        try { f.setXIncludeAware(false); } catch (Exception ignored) { }
        try { f.setExpandEntityReferences(false); } catch (Exception ignored) { }
        return f.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
    }

    private static byte[] serializeXml(Document d) throws Exception {
        TransformerFactory tf = TransformerFactory.newInstance();
        try {
            tf.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "");
            tf.setAttribute("http://javax.xml.XMLConstants/property/accessExternalStylesheet", "");
        } catch (Exception ignored) { }
        javax.xml.transform.Transformer t = tf.newTransformer();
        t.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        t.transform(new DOMSource(d), new StreamResult(out));
        return out.toByteArray();
    }

    private static byte[] zipEntry(byte[] data, String wanted) throws Exception {
        if (data == null || data.length > MAX_DOC_BYTES) throw new IllegalArgumentException("حجم سند از حد مجاز بیشتر است.");
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            int total = 0;
            while ((e = in.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] b = new byte[8192];
                int n;
                while ((n = in.read(b)) != -1) {
                    total += n;
                    if (total > MAX_UNPACKED_BYTES) throw new IllegalArgumentException("محتوای فشرده‌شده از سقف ایمنی بیشتر است.");
                    out.write(b, 0, n);
                }
                if (wanted.equals(e.getName())) return out.toByteArray();
            }
        }
        return null;
    }

    private static byte[] rewriteZip(byte[] data, String wanted, byte[] replacement) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zout = new ZipOutputStream(out);
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            byte[] b = new byte[8192];
            int total = 0;
            while ((e = in.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                ByteArrayOutputStream part = new ByteArrayOutputStream();
                int n;
                while ((n = in.read(b)) != -1) {
                    total += n;
                    if (total > MAX_UNPACKED_BYTES) throw new IllegalArgumentException("محتوای فشرده‌شده از سقف ایمنی بیشتر است.");
                    part.write(b, 0, n);
                }
                putBytes(zout, e.getName(), e.getName().equals(wanted) ? replacement : part.toByteArray());
            }
        }
        zout.close();
        if (out.size() > MAX_DOC_BYTES) throw new IllegalArgumentException("نسخهٔ ویرایش‌شده از سقف فایل بیشتر است.");
        return out.toByteArray();
    }

    private static void put(ZipOutputStream z, String name, String content) throws Exception {
        putBytes(z, name, content.getBytes(StandardCharsets.UTF_8));
    }

    private static void putBytes(ZipOutputStream z, String name, byte[] bytes) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        z.write(bytes);
        z.closeEntry();
    }

    private static String xmlEscape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
