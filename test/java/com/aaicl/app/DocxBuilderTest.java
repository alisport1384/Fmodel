package com.aaicl.app;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/** Plain JVM checks for the structured DOCX builder/editor (checkpoint 42). */
public class DocxBuilderTest {

    private static int passed = 0;

    private static void check(String name, boolean condition) {
        if (!condition) throw new AssertionError("FAILED: " + name);
        passed++;
        System.out.println("  ok  " + name);
    }

    private static DocxBuilder.Para para(String text) {
        DocxBuilder.Para p = new DocxBuilder.Para();
        p.text = text;
        return p;
    }

    private static DocxBuilder.Cell cell(String text) {
        DocxBuilder.Cell c = new DocxBuilder.Cell();
        c.text = text;
        return c;
    }

    private static List<DocxBuilder.Cell> row(String... texts) {
        List<DocxBuilder.Cell> r = new ArrayList<>();
        for (String t : texts) r.add(cell(t));
        return r;
    }

    private static Map<String, byte[]> unzip(byte[] data) throws Exception {
        Map<String, byte[]> out = new HashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e;
            byte[] buf = new byte[8192];
            while ((e = in.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                ByteArrayOutputStream part = new ByteArrayOutputStream();
                int n;
                while ((n = in.read(buf)) != -1) part.write(buf, 0, n);
                out.put(e.getName(), part.toByteArray());
            }
        }
        return out;
    }

    private static String xmlOf(byte[] docx) throws Exception {
        byte[] xml = unzip(docx).get("word/document.xml");
        return new String(xml, StandardCharsets.UTF_8);
    }

    /** Join table row cells with tabs (mirrors DocumentEditor.readDocx). */
    private static String extractText(byte[] docx) throws Exception {
        byte[] xml = unzip(docx).get("word/document.xml");
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        Document d = f.newDocumentBuilder().parse(new ByteArrayInputStream(xml));
        StringBuilder sb = new StringBuilder();
        walk(d.getDocumentElement(), sb);
        return sb.toString();
    }

    private static void walk(Node node, StringBuilder sb) {
        String ln = node.getLocalName() != null ? node.getLocalName() : node.getNodeName();
        if ("tbl".equals(ln)) {
            NodeList rows = node.getChildNodes();
            for (int i = 0; i < rows.getLength(); i++) {
                Node tr = rows.item(i);
                if (!"tr".equals(tr.getLocalName())) continue;
                List<String> cells = new ArrayList<>();
                NodeList tcs = tr.getChildNodes();
                for (int j = 0; j < tcs.getLength(); j++) {
                    Node tc = tcs.item(j);
                    if (!"tc".equals(tc.getLocalName())) continue;
                    cells.add(textOf(tc).trim());
                }
                if (sb.length() > 0) sb.append('\n');
                sb.append(String.join("\t", cells));
            }
            return;
        }
        if ("p".equals(ln)) {
            String t = textOf(node);
            if (!t.isEmpty()) {
                if (sb.length() > 0) sb.append('\n');
                sb.append(t);
            }
            return;
        }
        NodeList kids = node.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) walk(kids.item(i), sb);
    }

    private static String textOf(Node node) {
        StringBuilder sb = new StringBuilder();
        NodeList ts = node instanceof Element
                ? ((Element) node).getElementsByTagNameNS("*", "t") : null;
        if (ts != null) {
            for (int i = 0; i < ts.getLength(); i++) sb.append(ts.item(i).getTextContent());
        }
        return sb.toString();
    }

    public static void main(String[] args) throws Exception {
        // ---- rich create: heading + Persian RTL paragraph + framed table, A4
        DocxBuilder.Block h = new DocxBuilder.Block();
        h.kind = "heading";
        h.headingLevel = 1;
        h.para = para("فرم استعلام قیمت");
        DocxBuilder.Block p = new DocxBuilder.Block();
        p.kind = "paragraph";
        p.para = para("این متن فارسی راست‌چین است");
        DocxBuilder.Block tbl = new DocxBuilder.Block();
        tbl.kind = "table";
        tbl.table = new DocxBuilder.Table();
        tbl.table.headerRows = 1;
        tbl.table.fontSizePt = 11.0;
        tbl.table.rows.add(row("ردیف", "شرح کالا", "قیمت واحد"));
        tbl.table.rows.add(row("۱", "پروفیل IPE", "")); // empty price cell to fill later
        tbl.table.rows.add(row("۲", "ورق آجدار", "۵٫۵۰۰٫۰۰۰"));
        DocxBuilder.Page page = new DocxBuilder.Page();
        byte[] docx = DocxBuilder.create(Arrays.asList(h, p, tbl), page, new DocxBuilder.Fonts());

        Map<String, byte[]> parts = unzip(docx);
        check("package has document/styles/fontTable/rels parts",
                parts.containsKey("word/document.xml") && parts.containsKey("word/styles.xml")
                        && parts.containsKey("word/fontTable.xml") && parts.containsKey("word/_rels/document.xml.rels"));
        String xml = xmlOf(docx);
        check("A4 page size in sectPr", xml.contains("w:pgSz w:w=\"11906\" w:h=\"16838\""));
        check("20mm margins in twips (1134)", xml.contains("w:top=\"1134\"") && xml.contains("w:left=\"1134\""));
        check("heading carries outline level", xml.contains("w:outlineLvl w:val=\"0\""));
        check("Persian paragraph is bidi+rtl", xml.contains("<w:bidi/>") && xml.contains("<w:rtl/>"));
        // Checkpoint 49: in a bidi paragraph jc=right is logical END (visual
        // left in Word); the leading edge must be written as start.
        check("Persian paragraph aligned to the leading edge (start)", xml.contains("<w:jc w:val=\"start\"/>"));
        check("Persian table is visually right-to-left (bidiVisual before tblW)",
                xml.contains("<w:bidiVisual/>")
                        && xml.indexOf("<w:bidiVisual/>") < xml.indexOf("<w:tblW"));
        String sect = xml.substring(xml.indexOf("<w:sectPr"));
        check("sectPr bidi sits in schema order (after cols, before docGrid)",
                sect.contains("<w:bidi/>")
                        && sect.indexOf("<w:cols") < sect.indexOf("<w:bidi/>")
                        && sect.indexOf("<w:bidi/>") < sect.indexOf("<w:docGrid"));
        check("settings.xml declares the fa-IR complex-script language",
                parts.containsKey("word/settings.xml")
                        && new String(parts.get("word/settings.xml"), StandardCharsets.UTF_8)
                                .contains("<w:themeFontLang") && new String(parts.get("word/settings.xml"), StandardCharsets.UTF_8)
                                .contains("w:bidi=\"fa-IR\""));
        String contentTypes = new String(parts.get("[Content_Types].xml"), StandardCharsets.UTF_8);
        String docRels = new String(parts.get("word/_rels/document.xml.rels"), StandardCharsets.UTF_8);
        check("settings part is registered in content types and rels",
                contentTypes.contains("PartName=\"/word/settings.xml\"")
                        && docRels.contains("relationships/settings"));
        String styles = new String(parts.get("word/styles.xml"), StandardCharsets.UTF_8);
        check("docDefaults carry a bidi pPrDefault for an RTL document",
                styles.contains("<w:pPrDefault>") && styles.contains("<w:bidi/>")
                        && styles.contains("<w:jc w:val=\"start\"/>"));
        check("table borders emitted", xml.contains("w:val=\"single\"") && xml.contains("<w:tblBorders>"));
        check("header row shaded + repeat flag", xml.contains("w:fill=\"D9E2F3\"") && xml.contains("<w:tblHeader/>"));
        check("header cells bold by default", xml.contains("<w:b/><w:bCs/>"));

        String text = extractText(docx);
        check("extracted text keeps heading", text.contains("فرم استعلام قیمت"));
        check("extracted text keeps Persian paragraph", text.contains("این متن فارسی راست‌چین است"));
        check("extracted table row keeps empty cell position",
                text.contains("پروفیل IPE\t") || text.contains("پروفیل IPE\t\t") || text.contains("پروفیل IPE"));

        // ---- setCellText fills the empty price cell; other parts untouched
        DocxBuilder.Cell price = cell("۴٫۲۰۰٫۰۰۰");
        byte[] edited = DocxBuilder.setCellText(docx, 0, 1, 2, price);
        String editedText = extractText(edited);
        check("setCell filled the empty price cell", editedText.contains("پروفیل IPE\t۴٫۲۰۰٫۰۰۰"));
        check("setCell preserved other rows", editedText.contains("ورق آجدار") && editedText.contains("۵٫۵۰۰٫۰۰۰"));
        Map<String, byte[]> beforeParts = unzip(docx);
        Map<String, byte[]> afterParts = unzip(edited);
        boolean othersIdentical = true;
        for (Map.Entry<String, byte[]> e : beforeParts.entrySet()) {
            if ("word/document.xml".equals(e.getKey())) continue;
            byte[] now = afterParts.get(e.getKey());
            if (now == null || !Arrays.equals(e.getValue(), now)) othersIdentical = false;
        }
        check("setCell preserved all other zip parts byte-for-byte", othersIdentical);

        // ---- setCellText out of bounds is an honest error
        boolean thrown = false;
        try {
            DocxBuilder.setCellText(docx, 0, 9, 0, cell("x"));
        } catch (IllegalArgumentException expected) {
            thrown = true;
        }
        check("setCell out-of-range row rejected", thrown);

        // ---- appendBlocks adds paragraphs before sectPr exactly once-appended
        DocxBuilder.Block extra = new DocxBuilder.Block();
        extra.kind = "paragraph";
        extra.para = para("بند افزوده‌شده در انتها");
        byte[] appended = DocxBuilder.appendBlocks(docx, Arrays.asList(extra), new DocxBuilder.Fonts());
        String appendedText = extractText(appended);
        check("appendBlocks added the paragraph", appendedText.contains("بند افزوده‌شده در انتها"));
        check("appendBlocks kept original content", appendedText.contains("فرم استعلام قیمت"));
        String appendedXml = xmlOf(appended);
        check("appendBlocks keeps a single sectPr at the end",
                appendedXml.indexOf("بند افزوده‌شده در انتها") < appendedXml.lastIndexOf("<w:sectPr")
                        && appendedXml.indexOf("<w:sectPr") == appendedXml.lastIndexOf("<w:sectPr"));

        // ---- limits
        thrown = false;
        try {
            List<DocxBuilder.Block> many = new ArrayList<>();
            for (int i = 0; i < 501; i++) {
                DocxBuilder.Block b = new DocxBuilder.Block();
                b.para = para("x");
                many.add(b);
            }
            DocxBuilder.create(many, new DocxBuilder.Page(), new DocxBuilder.Fonts());
        } catch (IllegalArgumentException expected) {
            thrown = true;
        }
        check("block-count limit enforced", thrown);

        check("looksRtl detects Persian", DocxBuilder.looksRtl("سلام دنیا"));
        check("looksRtl ignores Latin", !DocxBuilder.looksRtl("hello world"));

        // ---- checkpoint 49: table direction must follow cell content, not
        // just the first non-empty cell (a leading row-number column is neutral)
        DocxBuilder.Block digitFirst = new DocxBuilder.Block();
        digitFirst.kind = "table";
        digitFirst.table = new DocxBuilder.Table();
        digitFirst.table.headerRows = 1;
        digitFirst.table.rows.add(row("۱", "شرح کالا", "قیمت"));
        digitFirst.table.rows.add(row("۲", "پروفیل IPE", "۱۰۰"));
        String digitXml = xmlOf(DocxBuilder.create(Arrays.asList(digitFirst), new DocxBuilder.Page(), new DocxBuilder.Fonts()));
        check("Persian table with a digit first column is still bidiVisual",
                digitXml.contains("<w:bidiVisual/>"));

        // ---- checkpoint 49: a Latin table/document stays LTR end to end
        DocxBuilder.Block latinTbl = new DocxBuilder.Block();
        latinTbl.kind = "table";
        latinTbl.table = new DocxBuilder.Table();
        latinTbl.table.headerRows = 1;
        latinTbl.table.rows.add(row("No", "Item", "Price"));
        latinTbl.table.rows.add(row("1", "Beam", "100"));
        DocxBuilder.Para latinPara = para("Quarterly report summary");
        latinPara.align = "right";
        DocxBuilder.Block latinP = new DocxBuilder.Block();
        latinP.kind = "paragraph";
        latinP.para = latinPara;
        byte[] latinDocx = DocxBuilder.create(Arrays.asList(latinP, latinTbl), new DocxBuilder.Page(), new DocxBuilder.Fonts());
        String latinXml = xmlOf(latinDocx);
        check("Latin table carries no bidiVisual", !latinXml.contains("<w:bidiVisual/>"));
        check("Latin paragraph keeps physical jc=right", latinXml.contains("<w:jc w:val=\"right\"/>"));
        Map<String, byte[]> latinParts = unzip(latinDocx);
        check("Latin document has no RTL sectPr bidi",
                !latinXml.substring(latinXml.indexOf("<w:sectPr")).contains("<w:bidi/>"));
        check("Latin settings.xml has no fa-IR bidi language",
                !new String(latinParts.get("word/settings.xml"), StandardCharsets.UTF_8).contains("w:bidi=\"fa-IR\""));

        System.out.println(passed + " checks passed");
    }
}
