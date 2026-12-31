package com.aaicl.app;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * JVM checks for the pure-XML part of the DOCX tool layer (no Android runtime is
 * touched by readDocx). Build classpath: android.jar + pdfbox-android, because
 * the same class also contains the PDF helpers.
 */
public final class DocumentEditorTest {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean ok, String detail) {
        if (ok) { passed++; System.out.println("  ok  " + name); }
        else { failed++; System.out.println("FAIL  " + name + (detail == null ? "" : " :: " + detail)); }
    }

    private static void check(String name, boolean ok) {
        check(name, ok, null);
    }

    /** Minimal but structurally real DOCX package. */
    private static byte[] docx(String bodyXml) throws Exception {
        String document = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
                + "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>"
                + bodyXml
                + "<w:sectPr><w:pgSz w:w=\"12240\" w:h=\"15840\"/></w:sectPr></w:body></w:document>";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry("[Content_Types].xml"));
            zip.write(("<?xml version=\"1.0\" encoding=\"UTF-8\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                    + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                    + "<Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>")
                    .getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            zip.putNextEntry(new ZipEntry("word/document.xml"));
            zip.write(document.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    private static String para(String text) {
        return "<w:p><w:r><w:t xml:space=\"preserve\">" + text + "</w:t></w:r></w:p>";
    }

    public static void main(String[] args) throws Exception {
        // 1. plain paragraphs keep their line structure
        byte[] simple = docx(para("گزارش فروش فصل چهارم") + para("تعداد ۱۲۳ عدد"));
        String text = DocumentEditor.readDocx(simple);
        check("plain paragraphs are read line by line", text.equals("گزارش فروش فصل چهارم\nتعداد ۱۲۳ عدد"), text);

        // 2. table rows become one tab-joined line (form readability)
        byte[] table = docx("<w:tbl><w:tr><w:tc>" + para("کالا") + "</w:tc><w:tc>" + para("قیمت") + "</w:tc></w:tr>"
                + "<w:tr><w:tc>" + para("میلگرد") + "</w:tc><w:tc>" + para("۱۰۰") + "</w:tc></w:tr></w:tbl>");
        String tableText = DocumentEditor.readDocx(table);
        check("table rows stay one tab-joined line", tableText.equals("کالا\tقیمت\nمیلگرد\t۱۰۰"), tableText);

        // 3. an empty paragraph does not add blank lines
        check("empty paragraphs are skipped", DocumentEditor.readDocx(docx(para("") + para("متن"))).equals("متن"));

        // 4. a long document is truncated with a marker instead of failing
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 400; i++) body.append(para("خط شمارهٔ " + i + " — " + "الف".repeat(200)));
        String longText = DocumentEditor.readDocx(docx(body.toString()));
        check("long document still returns text", longText.length() > 1000);
        check("long document is capped near the tool limit", longText.length() <= 60000 + DocumentEditor.TRUNCATION_NOTE.length());
        check("truncation is announced to the reader", longText.endsWith(DocumentEditor.TRUNCATION_NOTE));
        check("truncated text does not contain a broken last line marker in the middle",
                longText.indexOf(DocumentEditor.TRUNCATION_NOTE) == longText.length() - DocumentEditor.TRUNCATION_NOTE.length());

        // 5. invalid input is rejected, never silently empty
        boolean rejected = false;
        try { DocumentEditor.readDocx("not a zip".getBytes(StandardCharsets.UTF_8)); }
        catch (Exception expected) { rejected = true; }
        check("a non-DOCX file is rejected", rejected);

        // 6. a DTD/entity payload is refused before parsing
        boolean refused = false;
        try {
            DocumentEditor.readDocx(docx("<!DOCTYPE x [<!ENTITY e \"boom\">]>" + para("&e;")));
        } catch (Exception expected) { refused = true; }
        check("DTD/entity XML is refused", refused);

        // 7. Checkpoint 47: the text route reports the direction it will use, so
        //    "right-to-left" is a fact attached to the tool result and not a claim.
        String rtlInfo = DocumentEditor.pdfDirectionInfo("فهرست کالاها\n1200 تومان");
        check("Persian text reports rtl", rtlInfo.startsWith("rtl|"), rtlInfo);
        check("direction info counts rtl paragraphs", rtlInfo.contains("|2/2|"), rtlInfo);
        check("direction info carries the Persian label", rtlInfo.contains("راست‌به‌چپ"), rtlInfo);
        String ltrInfo = DocumentEditor.pdfDirectionInfo("Total: 1200 EUR");
        check("Latin text reports ltr", ltrInfo.startsWith("ltr|"), ltrInfo);
        String mixedInfo = DocumentEditor.pdfDirectionInfo("سلام\nTotal: 1200 EUR");
        check("mixed text reports mixed", mixedInfo.startsWith("mixed|"), mixedInfo);
        String blankInfo = DocumentEditor.pdfDirectionInfo("");
        check("empty text reports neutral", blankInfo.startsWith("neutral|0/0"), blankInfo);
        check("a paragraph that starts with digits still counts as rtl",
                DocumentEditor.pdfDirectionInfo("1200 تومان برای هر کالا").startsWith("rtl|"), 
                DocumentEditor.pdfDirectionInfo("1200 تومان برای هر کالا"));

        System.out.println("\n" + passed + " checks passed, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }
}
