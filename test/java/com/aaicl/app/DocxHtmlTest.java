package com.aaicl.app;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Plain JVM checks for the DOCX -> HTML faithful converter (no Android imports). */
public class DocxHtmlTest {

    private static int passed = 0;

    private static void check(String name, boolean condition) {
        if (!condition) throw new AssertionError("FAILED: " + name);
        passed++;
        System.out.println("  ok  " + name);
    }

    private static void put(ZipOutputStream zip, String name, byte[] bytes) throws Exception {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(bytes);
        zip.closeEntry();
    }

    private static byte[] fixtureDocx() throws Exception {
        String document =
                "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\" "
                + "xmlns:wp=\"http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing\" "
                + "xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\">"
                + "<w:body>"
                // centered bold red title
                + "<w:p><w:pPr><w:jc w:val=\"center\"/></w:pPr>"
                + "<w:r><w:rPr><w:b/><w:color w:val=\"FF0000\"/><w:sz w:val=\"36\"/></w:rPr><w:t>Title</w:t></w:r></w:p>"
                // Arabic text, ZWNJ word, theme-colored run, hyperlink
                + "<w:p><w:r><w:t>سلام دنیا </w:t></w:r>"
                + "<w:r><w:t>می‌خواهم</w:t></w:r>"
                + "<w:r><w:rPr><w:color w:themeColor=\"accent1\"/></w:rPr><w:t>رنگی</w:t></w:r>"
                + "<w:hyperlink r:id=\"rId9\"><w:r><w:t>لینک</w:t></w:r></w:hyperlink></w:p>"
                // numbered list (numbering.xml: decimal starting at 3)
                + "<w:p><w:pPr><w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"1\"/></w:numPr></w:pPr><w:r><w:t>اول</w:t></w:r></w:p>"
                + "<w:p><w:pPr><w:numPr><w:ilvl w:val=\"0\"/><w:numId w:val=\"1\"/></w:numPr></w:pPr><w:r><w:t>دوم</w:t></w:r></w:p>"
                // table with shading and a merged row
                + "<w:tbl><w:tblPr><w:tblBorders><w:top w:val=\"single\" w:sz=\"4\" w:color=\"auto\"/>"
                + "<w:left w:val=\"single\" w:sz=\"4\" w:color=\"auto\"/><w:bottom w:val=\"single\" w:sz=\"4\" w:color=\"auto\"/>"
                + "<w:right w:val=\"single\" w:sz=\"4\" w:color=\"auto\"/><w:insideH w:val=\"single\" w:sz=\"4\" w:color=\"auto\"/>"
                + "<w:insideV w:val=\"single\" w:sz=\"4\" w:color=\"auto\"/></w:tblBorders></w:tblPr>"
                + "<w:tblGrid><w:gridCol w:w=\"2880\"/><w:gridCol w:w=\"2880\"/></w:tblGrid>"
                + "<w:tr><w:tc><w:tcPr><w:shd w:val=\"clear\" w:fill=\"D9E2F3\"/></w:tcPr>"
                + "<w:p><w:r><w:t>خانه۱</w:t></w:r></w:p></w:tc>"
                + "<w:tc><w:p><w:r><w:t>خانه۲</w:t></w:r></w:p></w:tc></w:tr>"
                + "<w:tr><w:tc><w:tcPr><w:gridSpan w:val=\"2\"/></w:tcPr>"
                + "<w:p><w:r><w:t>ادغام‌شده</w:t></w:r></w:p></w:tc></w:tr></w:tbl>"
                // inline image, 1 inch square (914400 EMU), and a footnote reference
                + "<w:p><w:r><w:drawing><wp:inline><wp:extent cx=\"914400\" cy=\"914400\"/>"
                + "<wp:docPr id=\"1\" name=\"pic\" descr=\"تصویر آزمون\"/>"
                + "<a:graphic><a:graphicData><pic:pic xmlns:pic=\"http://schemas.openxmlformats.org/drawingml/2006/picture\">"
                + "<pic:blipFill><a:blip r:embed=\"rId5\"/></pic:blipFill></pic:pic></a:graphicData></a:graphic>"
                + "</wp:inline></w:drawing></w:r>"
                + "<w:r><w:rPr><w:vertAlign w:val=\"superscript\"/></w:rPr><w:footnoteReference w:id=\"1\"/></w:r></w:p>"
                // section: A4 page, 1 inch margins, default header
                + "<w:sectPr><w:headerReference w:type=\"default\" r:id=\"rId10\"/>"
                + "<w:pgSz w:w=\"11906\" w:h=\"16838\"/>"
                + "<w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\" w:header=\"720\" w:footer=\"720\"/>"
                + "</w:sectPr>"
                + "</w:body></w:document>";
        String styles =
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<w:styles xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                + "<w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii=\"Calibri\" w:hAnsi=\"Calibri\"/><w:sz w:val=\"22\"/></w:rPr></w:rPrDefault>"
                + "<w:pPrDefault><w:pPr><w:spacing w:after=\"160\" w:line=\"276\" w:lineRule=\"auto\"/></w:pPr></w:pPrDefault></w:docDefaults>"
                + "<w:style w:type=\"paragraph\" w:default=\"1\" w:styleId=\"Normal\"><w:name w:val=\"Normal\"/></w:style>"
                + "</w:styles>";
        String numbering =
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<w:numbering xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                + "<w:abstractNum w:abstractNumId=\"0\"><w:lvl w:ilvl=\"0\"><w:start w:val=\"3\"/>"
                + "<w:numFmt w:val=\"decimal\"/><w:lvlText w:val=\"%1.\"/></w:lvl></w:abstractNum>"
                + "<w:num w:numId=\"1\"><w:abstractNumId w:val=\"0\"/></w:num></w:numbering>";
        String rels =
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId5\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/image\" Target=\"media/image1.png\"/>"
                + "<Relationship Id=\"rId9\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/hyperlink\" Target=\"https://example.com/page\" TargetMode=\"External\"/>"
                + "<Relationship Id=\"rId10\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/header\" Target=\"header1.xml\"/>"
                + "</Relationships>";
        String header =
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<w:hdr xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                + "<w:p><w:r><w:t>سربرگ سند</w:t></w:r></w:p></w:hdr>";
        String footnotes =
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<w:footnotes xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\">"
                + "<w:footnote w:id=\"1\"><w:p><w:r><w:t>پانویس آزمون</w:t></w:r></w:p></w:footnote></w:footnotes>";
        String theme =
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<a:theme xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\" name=\"Office\">"
                + "<a:clrScheme name=\"Office\"><a:dk1><a:sysClr val=\"windowText\" lastClr=\"000000\"/></a:dk1>"
                + "<a:lt1><a:sysClr val=\"window\" lastClr=\"FFFFFF\"/></a:lt1>"
                + "<a:accent1><a:srgbClr val=\"4472C4\"/></a:accent1></a:clrScheme></a:theme>";
        String core =
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>"
                + "<cp:coreProperties xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\"><dc:title>سند آزمون</dc:title></cp:coreProperties>";
        byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8Xw8AAwMCAO+ip1sAAAAASUVORK5CYII=");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(out);
        put(zip, "word/document.xml", document.getBytes(StandardCharsets.UTF_8));
        put(zip, "word/styles.xml", styles.getBytes(StandardCharsets.UTF_8));
        put(zip, "word/numbering.xml", numbering.getBytes(StandardCharsets.UTF_8));
        put(zip, "word/_rels/document.xml.rels", rels.getBytes(StandardCharsets.UTF_8));
        put(zip, "word/header1.xml", header.getBytes(StandardCharsets.UTF_8));
        put(zip, "word/footnotes.xml", footnotes.getBytes(StandardCharsets.UTF_8));
        put(zip, "word/theme/theme1.xml", theme.getBytes(StandardCharsets.UTF_8));
        put(zip, "word/media/image1.png", png);
        put(zip, "docProps/core.xml", core.getBytes(StandardCharsets.UTF_8));
        zip.close();
        return out.toByteArray();
    }

    public static void main(String[] args) throws Exception {
        DocxHtml.Result r = DocxHtml.convert(fixtureDocx());
        String html = r.html;
        check("bold run preserved", html.contains("font-weight:bold"));
        check("direct color preserved", html.contains("#FF0000"));
        check("theme color resolved", html.contains("#4472C4"));
        check("explicit font size preserved (18pt)", html.contains("font-size:18pt"));
        check("center alignment preserved", html.contains("text-align:center"));
        check("arabic text preserved", html.contains("سلام دنیا"));
        check("ZWNJ preserved in content", html.contains("می‌خواهم"));
        check("hyperlink preserved", html.contains("href=\"https://example.com/page\""));
        check("numbered list uses numbering.xml start", html.contains("<ol") && html.contains("start=\"3\""));
        check("table rendered", html.contains("<table") && r.tables == 1);
        check("cell shading preserved", html.contains("background-color:#D9E2F3"));
        check("merged cell colspan preserved", html.contains("colspan=\"2\""));
        check("image embedded as data URI", html.contains("data:image/png;base64,") && r.images >= 1);
        check("image extent converted to points", html.contains("width:72pt"));
        check("footnote text rendered at end", html.contains("پانویس آزمون"));
        check("header rendered as fixed block", html.contains("سربرگ سند") && html.contains("class=\"hd\""));
        check("A4 page size in mils", r.pageWidthMils == 8268 && r.pageHeightMils == 11693);
        check("1 inch margins in mils", r.marginTopMils == 1000 && r.marginLeftMils == 1000);
        check("document title carried", html.contains("<title>سند آزمون</title>"));
        check("no Android dependency in converter html", html.startsWith("<!DOCTYPE html>"));

        boolean rejected = false;
        try {
            DocxHtml.convert("this is not a zip".getBytes(StandardCharsets.UTF_8));
        } catch (Exception expected) {
            rejected = true;
        }
        check("non-DOCX input rejected", rejected);

        boolean rejectedEmpty = false;
        try {
            DocxHtml.convert(new byte[0]);
        } catch (Exception expected) {
            rejectedEmpty = true;
        }
        check("empty input rejected", rejectedEmpty);

        // ---- Checkpoint 47: the output must be genuinely right-to-left ----
        // The user's complaint was «گفتم از راست به چپ بنویس», and the old
        // converter only set direction when the DOCX carried <w:bidi>.
        String rtlNoBidi = DocxHtml.convert(miniDocx(
                "<w:p><w:r><w:t>فهرست کالاها و قیمت‌ها</w:t></w:r></w:p>")).html;
        check("Persian paragraph without w:bidi gets dir=rtl",
                rtlNoBidi.contains("dir=\"rtl\""));
        check("Persian paragraph without w:bidi is right aligned",
                rtlNoBidi.contains("text-align:right"));
        check("Persian paragraph without w:bidi declares css direction",
                rtlNoBidi.contains("direction:rtl"));
        check("Persian document body is right-to-left",
                rtlNoBidi.contains("<body dir=\"rtl\">"));

        String latinDoc = DocxHtml.convert(miniDocx(
                "<w:p><w:r><w:t>Invoice total</w:t></w:r></w:p>")).html;
        check("Latin paragraph stays left-to-right", !latinDoc.contains("dir=\"rtl\""));
        check("Latin document body has no forced direction",
                latinDoc.contains("<body>"));

        String bidiDoc = DocxHtml.convert(miniDocx(
                "<w:p><w:pPr><w:bidi/></w:pPr><w:r><w:t>سلام</w:t></w:r></w:p>")).html;
        check("explicit w:bidi still honoured", bidiDoc.contains("dir=\"rtl\"")
                && bidiDoc.contains("direction:rtl"));

        String leftPersian = DocxHtml.convert(miniDocx(
                "<w:p><w:pPr><w:bidi/><w:jc w:val=\"left\"/></w:pPr><w:r><w:t>سلام دنیا</w:t></w:r></w:p>")).html;
        check("author's left alignment wins over default right",
                leftPersian.contains("text-align:left") && !leftPersian.contains("text-align:right"));
        check("author's left alignment keeps rtl direction",
                leftPersian.contains("direction:rtl"));

        String mixedDoc = DocxHtml.convert(miniDocx(
                "<w:p><w:r><w:t>گزارش فروش</w:t></w:r></w:p>"
                        + "<w:p><w:r><w:t>Total: 1200 EUR</w:t></w:r></w:p>")).html;
        check("mixed document: Persian paragraph rtl", mixedDoc.contains("dir=\"rtl\""));
        check("mixed document: only the Persian paragraph is marked rtl",
                countOccurrences(mixedDoc, "<p dir=\"rtl\"") == 1);
        String latinPara = mixedDoc.substring(mixedDoc.indexOf("Total: 1200 EUR"));
        int latinParaTag = latinPara.indexOf("</p>");
        check("mixed document: the Latin paragraph itself carries no dir",
                latinParaTag > 0 && !latinPara.substring(0, latinParaTag).contains("dir=\"rtl\""));

        String numberStart = DocxHtml.convert(miniDocx(
                "<w:p><w:r><w:t>1200 تومان قیمت هر عدد</w:t></w:r></w:p>")).html;
        check("paragraph starting with digits is still rtl",
                numberStart.contains("dir=\"rtl\""));

        String latinInPersian = DocxHtml.convert(miniDocx(
                "<w:p><w:r><w:t>SKU-77 کالای نمونه</w:t></w:r></w:p>")).html;
        check("paragraph starting with a Latin code is still rtl",
                latinInPersian.contains("dir=\"rtl\""));

        String tableRtl = DocxHtml.convert(miniDocx(
                "<w:tbl><w:tblGrid><w:gridCol w:w=\"2880\"/></w:tblGrid><w:tr><w:tc>"
                        + "<w:p><w:r><w:t>خانهٔ جدول</w:t></w:r></w:p></w:tc></w:tr></w:tbl>")).html;
        check("table cell paragraph is right-to-left", tableRtl.contains("dir=\"rtl\""));
        check("the table itself is right-to-left (column order reversed)", tableRtl.contains("<table dir=\"rtl\""));

        String tableBidiVisual = DocxHtml.convert(miniDocx(
                "<w:tbl><w:tblPr><w:bidiVisual/></w:tblPr><w:tblGrid><w:gridCol w:w=\"2880\"/></w:tblGrid><w:tr><w:tc>"
                        + "<w:p><w:r><w:t>One</w:t></w:r></w:p></w:tc></w:tr></w:tbl>")).html;
        check("bidiVisual alone also flips the HTML table direction", tableBidiVisual.contains("<table dir=\"rtl\""));

        System.out.println("\n" + passed + " checks passed");
    }

    private static int countOccurrences(String haystack, String needle) {
        int n = 0, at = 0;
        while ((at = haystack.indexOf(needle, at)) >= 0) { n++; at += needle.length(); }
        return n;
    }

    /** Smallest valid package, for the direction checks. */
    private static byte[] miniDocx(String bodyXml) throws Exception {
        String document = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>"
                + bodyXml
                + "<w:sectPr><w:pgSz w:w=\"11906\" w:h=\"16838\"/></w:sectPr></w:body></w:document>";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(out);
        put(zip, "word/document.xml", document.getBytes(StandardCharsets.UTF_8));
        zip.close();
        return out.toByteArray();
    }
}
