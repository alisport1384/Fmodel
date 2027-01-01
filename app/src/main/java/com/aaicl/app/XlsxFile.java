package com.aaicl.app;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

/**
 * Minimal, dependency-free XLSX (OOXML spreadsheet) read/write support.
 *
 * <p>Why not Apache POI: POI is a server-side library (~20 MB, XMLBeans and
 * other modules Android either lacks or handles poorly) — see the research
 * notes in the checkpoint report. An .xlsx file is a zip of XML parts with a
 * fixed minimal structure, exactly like .docx, so this class builds and reads
 * that structure directly with java.util.zip + DOM (both present on Android):
 * created workbooks use inline strings (no sharedStrings part needed), while
 * reading understands real Excel/LibreOffice files including shared strings.</p>
 *
 * <p>Deliberately bounded: at most {@link #MAX_SHEETS} sheets, cell text capped
 * well below Excel's own 32767-char limit, whole-package size caps against zip
 * bombs. Date cells come back as their raw serial numbers (every OOXML reader
 * faces the same representation; formatting lives in styles.xml).</p>
 */
public final class XlsxFile {

    static final int MAX_XLSX_BYTES = 8 * 1024 * 1024;
    static final int MAX_UNPACKED_BYTES = 32 * 1024 * 1024;
    static final int MAX_SHEETS = 64;
    static final int MAX_ROWS = 100000;
    static final int MAX_COLS = 256;
    static final int MAX_CELL_CHARS = 10000;
    static final int MAX_TOTAL_CELLS = 200000;

    private static final String MAIN_NS = "http://schemas.openxmlformats.org/spreadsheetml/2006/main";
    private static final String REL_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final String PKG_REL_NS = "http://schemas.openxmlformats.org/package/2006/relationships";
    private static final String CT_NS = "http://schemas.openxmlformats.org/package/2006/content-types";

    private XlsxFile() {}

    // ------------------------------------------------------------------ model

    /** One worksheet: a name plus sparse-but-flattened rows of cell text. */
    public static final class Sheet {
        public String name = "Sheet1";
        public final List<List<String>> rows = new ArrayList<List<String>>();
        public Sheet() {}
        public Sheet(String name, List<List<String>> rows) {
            if (name != null && !name.trim().isEmpty()) this.name = name.trim();
            if (rows != null) {
                for (List<String> row : rows) {
                    this.rows.add(row == null ? new ArrayList<String>() : new ArrayList<String>(row));
                }
            }
        }
    }

    // ------------------------------------------------------------------ create

    public static byte[] create(List<Sheet> sheets) throws Exception {
        if (sheets == null || sheets.isEmpty()) {
            throw new IllegalArgumentException("محتوای workbook خالی است؛ دست‌کم یک شیت لازم است.");
        }
        if (sheets.size() > MAX_SHEETS) {
            throw new IllegalArgumentException("تعداد شیت‌ها از سقف " + MAX_SHEETS + " بیشتر است.");
        }
        List<String> seen = new ArrayList<String>();
        int totalCells = 0;
        for (Sheet s : sheets) {
            validateSheetName(s.name);
            String key = s.name.trim().toLowerCase(Locale.ROOT);
            if (seen.contains(key)) throw new IllegalArgumentException("نام شیت تکراری است: " + s.name);
            seen.add(key);
            if (s.rows.size() > MAX_ROWS) throw new IllegalArgumentException("ردیف‌های شیت «" + s.name + "» از سقف مجاز بیشتر است.");
            for (List<String> row : s.rows) {
                if (row.size() > MAX_COLS) throw new IllegalArgumentException("ستون‌های شیت «" + s.name + "» از سقف مجاز بیشتر است.");
                for (String cell : row) {
                    if (cell != null && cell.length() > MAX_CELL_CHARS) {
                        throw new IllegalArgumentException("متن یک خانه از حد مجاز بیشتر است.");
                    }
                    if (cell != null && !cell.isEmpty()) totalCells++;
                }
            }
        }
        if (totalCells > MAX_TOTAL_CELLS) throw new IllegalArgumentException("تعداد خانه‌های پر از سقف مجاز بیشتر است.");

        StringBuilder contentTypes = new StringBuilder();
        contentTypes.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        contentTypes.append("<Types xmlns=\"").append(CT_NS).append("\">");
        contentTypes.append("<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>");
        contentTypes.append("<Default Extension=\"xml\" ContentType=\"application/xml\"/>");
        contentTypes.append("<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>");
        for (int i = 0; i < sheets.size(); i++) {
            contentTypes.append("<Override PartName=\"/xl/worksheets/sheet").append(i + 1)
                    .append(".xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>");
        }
        contentTypes.append("<Override PartName=\"/xl/styles.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml\"/>");
        contentTypes.append("</Types>");

        StringBuilder workbook = new StringBuilder();
        workbook.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        workbook.append("<workbook xmlns=\"").append(MAIN_NS).append("\" xmlns:r=\"").append(REL_NS).append("\"><sheets>");
        StringBuilder workbookRels = new StringBuilder();
        workbookRels.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        workbookRels.append("<Relationships xmlns=\"").append(PKG_REL_NS).append("\">");
        for (int i = 0; i < sheets.size(); i++) {
            workbook.append("<sheet name=\"").append(xmlEscape(sheets.get(i).name.trim()))
                    .append("\" sheetId=\"").append(i + 1).append("\" r:id=\"rId").append(i + 1).append("\"/>");
            workbookRels.append("<Relationship Id=\"rId").append(i + 1)
                    .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet")
                    .append(i + 1).append(".xml\"/>");
        }
        workbook.append("</sheets></workbook>");
        workbookRels.append("<Relationship Id=\"rId").append(sheets.size() + 1)
                .append("\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles\" Target=\"styles.xml\"/>");
        workbookRels.append("</Relationships>");

        String styles = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<styleSheet xmlns=\"" + MAIN_NS + "\">"
                + "<fonts count=\"1\"><font><sz val=\"11\"/><name val=\"Calibri\"/></font></fonts>"
                + "<fills count=\"2\"><fill><patternFill patternType=\"none\"/></fill>"
                + "<fill><patternFill patternType=\"gray125\"/></fill></fills>"
                + "<borders count=\"1\"><border/></borders>"
                + "<cellStyleXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\"/></cellStyleXfs>"
                + "<cellXfs count=\"1\"><xf numFmtId=\"0\" fontId=\"0\" fillId=\"0\" borderId=\"0\" xfId=\"0\"/></cellXfs>"
                + "<cellStyles count=\"1\"><cellStyle name=\"Normal\" xfId=\"0\" builtinId=\"0\"/></cellStyles>"
                + "</styleSheet>";

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(out);
        put(zip, "[Content_Types].xml", contentTypes.toString());
        put(zip, "_rels/.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<Relationships xmlns=\"" + PKG_REL_NS + "\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/>"
                + "</Relationships>");
        put(zip, "xl/workbook.xml", workbook.toString());
        put(zip, "xl/_rels/workbook.xml.rels", workbookRels.toString());
        put(zip, "xl/styles.xml", styles);
        for (int i = 0; i < sheets.size(); i++) {
            put(zip, "xl/worksheets/sheet" + (i + 1) + ".xml", sheetXml(sheets.get(i)));
        }
        zip.close();
        byte[] bytes = out.toByteArray();
        if (bytes.length > MAX_XLSX_BYTES) throw new IllegalArgumentException("حجم فایل ساخته‌شده از حد مجاز بیشتر است.");
        return bytes;
    }

    private static String sheetXml(Sheet sheet) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>");
        sb.append("<worksheet xmlns=\"").append(MAIN_NS).append("\"><sheetData>");
        for (int r = 0; r < sheet.rows.size(); r++) {
            List<String> row = sheet.rows.get(r);
            boolean any = false;
            for (String c : row) if (c != null && !c.isEmpty()) { any = true; break; }
            if (!any) continue;
            sb.append("<row r=\"").append(r + 1).append("\">");
            for (int c = 0; c < row.size(); c++) {
                String value = row.get(c);
                if (value == null || value.isEmpty()) continue;
                String ref = colLetters(c) + (r + 1);
                sb.append("<c r=\"").append(ref).append("\"");
                if (isNumberText(value)) {
                    sb.append("><v>").append(value.trim()).append("</v></c>");
                } else {
                    sb.append(" t=\"inlineStr\"><is><t xml:space=\"preserve\">")
                            .append(xmlEscape(value)).append("</t></is></c>");
                }
            }
            sb.append("</row>");
        }
        sb.append("</sheetData></worksheet>");
        return sb.toString();
    }

    // ------------------------------------------------------------------ read

    public static List<Sheet> read(byte[] data) throws Exception {
        Map<String, byte[]> parts = unpack(data);
        byte[] workbookXml = parts.get("xl/workbook.xml");
        if (workbookXml == null) throw new IllegalArgumentException("ساختار فایل XLSX معتبر نیست.");
        Document wb = parseXml(workbookXml);
        Map<String, String> rels = workbookRels(parts.get("xl/_rels/workbook.xml.rels"));
        List<String> shared = sharedStrings(parts.get("xl/sharedStrings.xml"));

        List<Sheet> sheets = new ArrayList<Sheet>();
        NodeList sheetEls = wb.getElementsByTagNameNS(MAIN_NS, "sheet");
        if (sheetEls.getLength() == 0) sheetEls = wb.getElementsByTagName("sheet");
        for (int i = 0; i < sheetEls.getLength(); i++) {
            Element el = (Element) sheetEls.item(i);
            String name = el.getAttribute("name");
            String rid = el.getAttributeNS(REL_NS, "id");
            if (rid == null || rid.isEmpty()) rid = el.getAttribute("r:id");
            String target = rid == null ? null : rels.get(rid);
            Sheet sheet = new Sheet(name == null || name.isEmpty() ? ("Sheet" + (i + 1)) : name, null);
            if (target != null) {
                byte[] sheetBytes = parts.get(normalizePart(target));
                if (sheetBytes != null) fillSheet(sheet, parseXml(sheetBytes), shared);
            }
            sheets.add(sheet);
        }
        if (sheets.isEmpty()) throw new IllegalArgumentException("ساختار فایل XLSX معتبر نیست؛ هیچ شیتی پیدا نشد.");
        return sheets;
    }

    private static void fillSheet(Sheet sheet, Document doc, List<String> shared) {
        // rowIndex(0-based) -> colIndex(0-based) -> text
        TreeMap<Integer, TreeMap<Integer, String>> grid = new TreeMap<Integer, TreeMap<Integer, String>>();
        NodeList rows = doc.getElementsByTagNameNS(MAIN_NS, "row");
        if (rows.getLength() == 0) rows = doc.getElementsByTagName("row");
        int fallbackRow = 0;
        for (int i = 0; i < rows.getLength(); i++) {
            Element rowEl = (Element) rows.item(i);
            int rowIdx;
            try {
                // A row element's r attribute is the bare 1-based row number.
                rowIdx = Integer.parseInt(rowEl.getAttribute("r").trim()) - 1;
            } catch (Exception e) {
                rowIdx = fallbackRow;
            }
            fallbackRow = rowIdx + 1;
            if (rowIdx < 0 || rowIdx >= MAX_ROWS) continue;
            TreeMap<Integer, String> cols = grid.get(rowIdx);
            if (cols == null) { cols = new TreeMap<Integer, String>(); grid.put(rowIdx, cols); }
            NodeList cells = rowEl.getElementsByTagNameNS(MAIN_NS, "c");
            if (cells.getLength() == 0) cells = rowEl.getElementsByTagName("c");
            int fallbackCol = 0;
            for (int j = 0; j < cells.getLength(); j++) {
                Element cell = (Element) cells.item(j);
                int colIdx;
                try {
                    colIdx = parseCellRef(cell.getAttribute("r"))[0];
                } catch (Exception e) {
                    colIdx = fallbackCol;
                }
                fallbackCol = colIdx + 1;
                if (colIdx < 0 || colIdx >= MAX_COLS) continue;
                cols.put(colIdx, cellText(cell, shared));
                if (grid.size() > MAX_ROWS) break;
            }
        }
        int maxRow = grid.isEmpty() ? -1 : grid.lastKey();
        for (int r = 0; r <= maxRow; r++) {
            List<String> row = new ArrayList<String>();
            TreeMap<Integer, String> cols = grid.get(r);
            int maxCol = cols == null || cols.isEmpty() ? -1 : cols.lastKey();
            for (int c = 0; c <= maxCol; c++) {
                String v = cols == null ? null : cols.get(c);
                row.add(v == null ? "" : v);
            }
            sheet.rows.add(row);
        }
    }

    private static String cellText(Element cell, List<String> shared) {
        String type = cell.getAttribute("t");
        if ("inlineStr".equals(type)) {
            StringBuilder sb = new StringBuilder();
            NodeList is = cell.getElementsByTagNameNS(MAIN_NS, "is");
            if (is.getLength() == 0) is = cell.getElementsByTagName("is");
            for (int i = 0; i < is.getLength(); i++) {
                NodeList ts = ((Element) is.item(i)).getElementsByTagNameNS(MAIN_NS, "t");
                if (ts.getLength() == 0) ts = ((Element) is.item(i)).getElementsByTagName("t");
                for (int j = 0; j < ts.getLength(); j++) sb.append(ts.item(j).getTextContent());
            }
            return sb.toString();
        }
        String v = directChildText(cell, "v");
        if ("s".equals(type)) {
            try {
                int idx = Integer.parseInt(v.trim());
                return idx >= 0 && idx < shared.size() ? shared.get(idx) : "";
            } catch (Exception e) {
                return "";
            }
        }
        if ("str".equals(type)) return v;
        // number / boolean / date-serial: the raw stored text is the honest value.
        return v.trim();
    }

    private static String directChildText(Element parent, String local) {
        NodeList kids = parent.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            Node n = kids.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE && local.equals(localName(n))) {
                return n.getTextContent() == null ? "" : n.getTextContent();
            }
        }
        return "";
    }

    // ------------------------------------------------------------------ set cell

    /**
     * Writes one cell (A1 reference) of one sheet and returns a NEW workbook
     * byte array; every other part and cell is preserved. Existing shared
     * strings in other cells are untouched; the edited cell becomes an inline
     * string (or a number), which all OOXML readers accept side by side.
     */
    public static byte[] setCell(byte[] data, String sheetName, String ref, String value) throws Exception {
        if (value == null) value = "";
        if (value.length() > MAX_CELL_CHARS) throw new IllegalArgumentException("متن خانه از حد مجاز بیشتر است.");
        int[] rc = parseCellRef(ref); // [col0, row1based]
        int col = rc[0], row = rc[1];
        if (col >= MAX_COLS || row < 1 || row > MAX_ROWS) throw new IllegalArgumentException("ارجاع خانه خارج از محدودهٔ مجاز است: " + ref);

        Map<String, byte[]> parts = unpack(data);
        byte[] workbookXml = parts.get("xl/workbook.xml");
        if (workbookXml == null) throw new IllegalArgumentException("ساختار فایل XLSX معتبر نیست.");
        Document wb = parseXml(workbookXml);
        Map<String, String> rels = workbookRels(parts.get("xl/_rels/workbook.xml.rels"));

        String wantedPart = null;
        NodeList sheetEls = wb.getElementsByTagNameNS(MAIN_NS, "sheet");
        if (sheetEls.getLength() == 0) sheetEls = wb.getElementsByTagName("sheet");
        String firstPart = null;
        for (int i = 0; i < sheetEls.getLength(); i++) {
            Element el = (Element) sheetEls.item(i);
            String name = el.getAttribute("name");
            String rid = el.getAttributeNS(REL_NS, "id");
            if (rid == null || rid.isEmpty()) rid = el.getAttribute("r:id");
            String target = rid == null ? null : rels.get(rid);
            if (target == null) continue;
            String part = normalizePart(target);
            if (firstPart == null) firstPart = part;
            if (sheetName == null || sheetName.trim().isEmpty()
                    || sheetName.trim().equalsIgnoreCase(name == null ? "" : name.trim())) {
                wantedPart = part;
                break;
            }
        }
        if (wantedPart == null) wantedPart = firstPart;
        if (wantedPart == null || !parts.containsKey(wantedPart)) {
            throw new IllegalArgumentException("شیت مشخص‌شده در فایل XLSX پیدا نشد.");
        }

        Document doc = parseXml(parts.get(wantedPart));
        Element sheetData = firstElement(doc, "sheetData");
        if (sheetData == null) {
            sheetData = doc.createElementNS(MAIN_NS, "sheetData");
            insertSheetData(doc, sheetData);
        }
        Element rowEl = ensureRow(doc, sheetData, row);
        Element cell = ensureCell(doc, rowEl, col, row);
        // Clear previous value representation, keep the c element (and r attr).
        while (cell.hasChildNodes()) cell.removeChild(cell.getFirstChild());
        cell.removeAttribute("t");
        if (!value.isEmpty()) {
            if (isNumberText(value)) {
                Element v = doc.createElementNS(MAIN_NS, "v");
                v.setTextContent(value.trim());
                cell.appendChild(v);
            } else {
                cell.setAttribute("t", "inlineStr");
                Element is = doc.createElementNS(MAIN_NS, "is");
                Element t = doc.createElementNS(MAIN_NS, "t");
                t.setAttribute("xml:space", "preserve");
                t.setTextContent(value);
                is.appendChild(t);
                cell.appendChild(is);
            }
        }
        updateDimension(doc);
        byte[] changed = serializeXml(doc);
        // rewriteZip works on the unpacked map so part order/content survive verbatim.
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(out);
        // Keep the reader-friendly order of the source map (insertion order).
        for (Map.Entry<String, byte[]> e : parts.entrySet()) {
            putBytes(zip, e.getKey(), wantedPart.equals(e.getKey()) ? changed : e.getValue());
        }
        zip.close();
        byte[] bytes = out.toByteArray();
        if (bytes.length > MAX_XLSX_BYTES) throw new IllegalArgumentException("حجم فایل ویرایش‌شده از حد مجاز بیشتر است.");
        return bytes;
    }

    private static Element ensureRow(Document doc, Element sheetData, int row1) {
        NodeList rows = sheetData.getElementsByTagNameNS(MAIN_NS, "row");
        if (rows.getLength() == 0) rows = sheetData.getElementsByTagName("row");
        Element insertBefore = null;
        for (int i = 0; i < rows.getLength(); i++) {
            Element r = (Element) rows.item(i);
            int rn;
            try { rn = Integer.parseInt(r.getAttribute("r")); } catch (Exception e) { continue; }
            if (rn == row1) return r;
            if (rn > row1 && insertBefore == null) insertBefore = r;
        }
        Element rowEl = doc.createElementNS(MAIN_NS, "row");
        rowEl.setAttribute("r", String.valueOf(row1));
        if (insertBefore != null) sheetData.insertBefore(rowEl, insertBefore);
        else sheetData.appendChild(rowEl);
        return rowEl;
    }

    private static Element ensureCell(Document doc, Element rowEl, int col0, int row1) {
        String ref = colLetters(col0) + row1;
        NodeList cells = rowEl.getElementsByTagNameNS(MAIN_NS, "c");
        if (cells.getLength() == 0) cells = rowEl.getElementsByTagName("c");
        Element insertBefore = null;
        for (int i = 0; i < cells.getLength(); i++) {
            Element c = (Element) cells.item(i);
            int cc;
            try { cc = parseCellRef(c.getAttribute("r"))[0]; } catch (Exception e) { continue; }
            if (cc == col0) return c;
            if (cc > col0 && insertBefore == null) insertBefore = c;
        }
        Element cell = doc.createElementNS(MAIN_NS, "c");
        cell.setAttribute("r", ref);
        if (insertBefore != null) rowEl.insertBefore(cell, insertBefore);
        else rowEl.appendChild(cell);
        return cell;
    }

    private static void updateDimension(Document doc) {
        Element dim = firstElement(doc, "dimension");
        if (dim == null) return;
        int maxCol = 0, maxRow = 1;
        NodeList cells = doc.getElementsByTagNameNS(MAIN_NS, "c");
        if (cells.getLength() == 0) return;
        for (int i = 0; i < cells.getLength(); i++) {
            try {
                int[] rc = parseCellRef(((Element) cells.item(i)).getAttribute("r"));
                if (rc[0] > maxCol) maxCol = rc[0];
                if (rc[1] > maxRow) maxRow = rc[1];
            } catch (Exception ignored) { }
        }
        dim.setAttribute("ref", "A1:" + colLetters(maxCol) + maxRow);
    }

    private static void insertSheetData(Document doc, Element sheetData) {
        Node root = doc.getDocumentElement();
        String[] afterOrder = {"sheetPr", "dimension", "sheetViews", "sheetFormatPr", "cols"};
        Node insertBefore = null;
        NodeList kids = root.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            Node n = kids.item(i);
            if (n.getNodeType() != Node.ELEMENT_NODE) continue;
            String ln = localName(n);
            boolean isAfter = true;
            for (String a : afterOrder) if (a.equals(ln)) { isAfter = false; break; }
            if (isAfter) { insertBefore = n; break; }
        }
        if (insertBefore != null) root.insertBefore(sheetData, insertBefore);
        else root.appendChild(sheetData);
    }

    // ------------------------------------------------------------------ helpers

    /** Returns [colIndex0Based, row1Based] for an A1 reference like "B4". */
    public static int[] parseCellRef(String ref) {
        if (ref == null) throw new IllegalArgumentException("ارجاع خانه خالی است.");
        String r = ref.trim().toUpperCase(Locale.ROOT);
        int i = 0;
        long col = 0;
        while (i < r.length() && r.charAt(i) >= 'A' && r.charAt(i) <= 'Z') {
            col = col * 26 + (r.charAt(i) - 'A' + 1);
            i++;
        }
        if (i == 0 || i >= r.length()) throw new IllegalArgumentException("ارجاع خانه معتبر نیست: " + ref);
        int row;
        try {
            row = Integer.parseInt(r.substring(i));
        } catch (Exception e) {
            throw new IllegalArgumentException("ارجاع خانه معتبر نیست: " + ref);
        }
        if (col < 1 || row < 1) throw new IllegalArgumentException("ارجاع خانه معتبر نیست: " + ref);
        return new int[]{(int) (col - 1), row};
    }

    public static String colLetters(int col0) {
        StringBuilder sb = new StringBuilder();
        int n = col0 + 1;
        while (n > 0) {
            int rem = (n - 1) % 26;
            sb.append((char) ('A' + rem));
            n = (n - 1) / 26;
        }
        return sb.reverse().toString();
    }

    static boolean isNumberText(String value) {
        if (value == null) return false;
        String v = value.trim();
        if (!v.matches("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")) return false;
        return true;
    }

    static void validateSheetName(String name) {
        if (name == null || name.trim().isEmpty()) throw new IllegalArgumentException("نام شیت خالی است.");
        String n = name.trim();
        if (n.length() > 31) throw new IllegalArgumentException("نام شیت بیش از ۳۱ نویسه است: " + n);
        if (n.indexOf('[') >= 0 || n.indexOf(']') >= 0 || n.indexOf(':') >= 0 || n.indexOf('*') >= 0
                || n.indexOf('?') >= 0 || n.indexOf('/') >= 0 || n.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("نام شیت شامل کاراکتر غیرمجاز است: " + n);
        }
    }

    /** TSV text -> rows (tab-separated cells; bare lines become one column). */
    public static List<List<String>> rowsFromTsv(String content) {
        List<List<String>> rows = new ArrayList<List<String>>();
        if (content == null) return rows;
        for (String line : content.split("\\r?\\n", -1)) {
            rows.add(new ArrayList<String>(Arrays.asList(line.split("\\t", -1))));
        }
        // Drop trailing fully-empty rows produced by a final newline.
        while (!rows.isEmpty()) {
            List<String> last = rows.get(rows.size() - 1);
            boolean empty = true;
            for (String c : last) if (c != null && !c.isEmpty()) { empty = false; break; }
            if (empty && rows.size() > 1) rows.remove(rows.size() - 1); else break;
        }
        return rows;
    }

    private static Map<String, String> workbookRels(byte[] relsXml) throws Exception {
        Map<String, String> map = new LinkedHashMap<String, String>();
        if (relsXml == null) return map;
        Document d = parseXml(relsXml);
        NodeList rels = d.getElementsByTagNameNS(PKG_REL_NS, "Relationship");
        if (rels.getLength() == 0) rels = d.getElementsByTagName("Relationship");
        for (int i = 0; i < rels.getLength(); i++) {
            Element el = (Element) rels.item(i);
            String id = el.getAttribute("Id");
            String target = el.getAttribute("Target");
            if (id != null && !id.isEmpty() && target != null && !target.isEmpty()) map.put(id, target);
        }
        return map;
    }

    private static List<String> sharedStrings(byte[] xml) throws Exception {
        List<String> out = new ArrayList<String>();
        if (xml == null) return out;
        Document d = parseXml(xml);
        NodeList sis = d.getElementsByTagNameNS(MAIN_NS, "si");
        if (sis.getLength() == 0) sis = d.getElementsByTagName("si");
        for (int i = 0; i < sis.getLength(); i++) {
            StringBuilder sb = new StringBuilder();
            NodeList ts = ((Element) sis.item(i)).getElementsByTagNameNS(MAIN_NS, "t");
            if (ts.getLength() == 0) ts = ((Element) sis.item(i)).getElementsByTagName("t");
            for (int j = 0; j < ts.getLength(); j++) sb.append(ts.item(j).getTextContent());
            out.add(sb.toString());
        }
        return out;
    }

    private static String normalizePart(String target) {
        String t = target.trim().replace('\\', '/');
        if (t.startsWith("/")) t = t.substring(1);
        if (!t.startsWith("xl/")) t = "xl/" + t;
        return t;
    }

    /** Unpacks with size caps; insertion order of entries is preserved. */
    private static Map<String, byte[]> unpack(byte[] data) throws Exception {
        if (data == null || data.length > MAX_XLSX_BYTES) {
            throw new IllegalArgumentException("حجم فایل XLSX از حد مجاز بیشتر است.");
        }
        Map<String, byte[]> parts = new LinkedHashMap<String, byte[]>();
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
                parts.put(e.getName(), out.toByteArray());
            }
        } catch (IOException ioe) {
            throw new IllegalArgumentException("ساختار فایل XLSX معتبر نیست.");
        }
        return parts;
    }

    private static Element firstElement(Document doc, String local) {
        NodeList list = doc.getElementsByTagNameNS(MAIN_NS, local);
        if (list.getLength() == 0) list = doc.getElementsByTagName(local);
        return list.getLength() > 0 ? (Element) list.item(0) : null;
    }

    private static String localName(Node n) {
        String ln = n.getLocalName();
        if (ln != null) return ln;
        String nn = n.getNodeName();
        int idx = nn.indexOf(':');
        return idx >= 0 ? nn.substring(idx + 1) : nn;
    }

    private static Document parseXml(byte[] bytes) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        try { f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true); } catch (Exception ignored) { }
        try { f.setFeature("http://xml.org/sax/features/external-general-entities", false); } catch (Exception ignored) { }
        try { f.setFeature("http://xml.org/sax/features/external-parameter-entities", false); } catch (Exception ignored) { }
        try { f.setXIncludeAware(false); } catch (Exception ignored) { }
        try { f.setExpandEntityReferences(false); } catch (Exception ignored) { }
        return f.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
    }

    private static byte[] serializeXml(Document d) throws Exception {
        TransformerFactory tf = TransformerFactory.newInstance();
        try { tf.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", ""); } catch (Exception ignored) { }
        try { tf.setAttribute("http://javax.xml.XMLConstants/property/accessExternalStylesheet", ""); } catch (Exception ignored) { }
        javax.xml.transform.Transformer t = tf.newTransformer();
        t.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
        t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, "no");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        t.transform(new DOMSource(d), new StreamResult(out));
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

    static String xmlEscape(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }
}
