package com.aaicl.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.pdf.PdfDocument;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.text.PDFTextStripper;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.OutputKeys;
import javax.xml.transform.TransformerFactory;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;

/** Minimal, bounded Word/PDF text editing for the app's private workspace. */
public final class DocumentEditor {
    private static final int MAX_DOC_BYTES = 2 * 1024 * 1024;
    private static final int MAX_UNPACKED_BYTES = 12 * 1024 * 1024;
    // Package-visible so NativeBridge applies the same cap to the CP51 tools.
    static final int MAX_TEXT_CHARS = 60000;
    private static final int MAX_PDF_PAGES = 200;
    private DocumentEditor() {}

    /** Marked end of a document that is longer than the tool cap. */
    public static final String TRUNCATION_NOTE = "\n[متن سند در سقف " + MAX_TEXT_CHARS + " نویسه کوتاه شد؛ ادامهٔ سند خوانده نشد]";

    public static String readDocx(byte[] data) throws Exception {
        byte[] xml = zipEntry(data, "word/document.xml");
        if (xml == null) throw new IllegalArgumentException("ساختار فایل DOCX معتبر نیست.");
        Document d = parseXml(xml);
        // Walk the body structurally (checkpoint 42): table rows become one
        // tab-joined line each so forms/tables stay readable for the model
        // and for the plain-text PDF route, instead of one cell per line.
        StringBuilder out = new StringBuilder();
        boolean[] truncated = new boolean[] { false };
        Element body = firstBody(d);
        if (body != null) {
            walkReading(body, out, truncated);
        } else {
            NodeList ps = d.getElementsByTagNameNS("*", "p");
            for (int i = 0; i < ps.getLength() && !truncated[0]; i++) {
                String line = paragraphText((Element) ps.item(i));
                if (!line.trim().isEmpty()) appendReadLine(out, line, truncated);
            }
        }
        // A long document must stay readable: pdf_read already truncates with a
        // marker, so docx_read truncates as well instead of failing outright and
        // leaving the model with no document text at all.
        if (truncated[0]) out.append(TRUNCATION_NOTE);
        return out.toString();
    }

    private static void appendReadLine(StringBuilder out, String line, boolean[] truncated) {
        if (truncated != null && truncated[0]) return;
        if (out.length() > 0) out.append('\n');
        int room = MAX_TEXT_CHARS - out.length();
        if (line.length() > room) {
            if (room > 0) out.append(line, 0, room);
            if (truncated != null) truncated[0] = true;
            return;
        }
        out.append(line);
    }

    private static String readLocal(Node n) {
        String ln = n.getLocalName();
        if (ln != null) return ln;
        String nn = n.getNodeName();
        int idx = nn.indexOf(':');
        return idx >= 0 ? nn.substring(idx + 1) : nn;
    }

    private static Element firstBody(Document d) {
        NodeList bodies = d.getElementsByTagNameNS("*", "body");
        return bodies.getLength() > 0 ? (Element) bodies.item(0) : null;
    }

    private static String paragraphText(Element p) {
        NodeList ts = p.getElementsByTagNameNS("*", "t");
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < ts.getLength(); i++) line.append(ts.item(i).getTextContent());
        return line.toString();
    }

    private static void walkReading(Node node, StringBuilder out, boolean[] truncated) {
        if (truncated != null && truncated[0]) return;
        String ln = readLocal(node);
        if ("tbl".equals(ln)) {
            NodeList rows = node.getChildNodes();
            for (int i = 0; i < rows.getLength(); i++) {
                Node tr = rows.item(i);
                if (!"tr".equals(readLocal(tr))) continue;
                List<String> cells = new ArrayList<>();
                NodeList tcs = tr.getChildNodes();
                for (int j = 0; j < tcs.getLength(); j++) {
                    Node tc = tcs.item(j);
                    if (!"tc".equals(readLocal(tc))) continue;
                    cells.add(cellText(tc).trim());
                }
                appendReadLine(out, String.join("\t", cells), truncated);
            }
            return;
        }
        if ("sectPr".equals(ln)) return;
        if ("p".equals(ln)) {
            String t = paragraphText((Element) node);
            if (!t.trim().isEmpty()) appendReadLine(out, t, truncated);
            return;
        }
        NodeList kids = node.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) walkReading(kids.item(i), out, truncated);
    }

    private static String cellText(Node tc) {
        List<String> parts = new ArrayList<>();
        collectCellParagraphs(tc, parts);
        return String.join(" ", parts);
    }

    private static void collectCellParagraphs(Node node, List<String> parts) {
        if ("p".equals(readLocal(node))) {
            String t = paragraphText((Element) node);
            if (!t.trim().isEmpty()) parts.add(t);
            return;
        }
        if ("tbl".equals(readLocal(node))) {
            // Nested table inside a cell: flatten its cell texts in order.
            NodeList kids = node.getChildNodes();
            for (int i = 0; i < kids.getLength(); i++) collectCellParagraphs(kids.item(i), parts);
            return;
        }
        NodeList kids = node.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) collectCellParagraphs(kids.item(i), parts);
    }

    /** Literal replacement within the DOCX package, preserving all unrelated package parts and run formatting. */
    public static EditResult replaceDocx(byte[] data, String find, String replacement) throws Exception {
        if (find == null || find.isEmpty()) throw new IllegalArgumentException("عبارت جستجو خالی است.");
        if (find.length() > 2000 || (replacement != null && replacement.length() > 10000)) throw new IllegalArgumentException("متن جایگزینی بیش از حد مجاز است.");
        if (replacement == null) replacement = "";
        byte[] xml = zipEntry(data, "word/document.xml");
        if (xml == null) throw new IllegalArgumentException("ساختار فایل DOCX معتبر نیست.");
        Document d = parseXml(xml);
        NodeList paragraphs = d.getElementsByTagNameNS("*", "p");
        int count = 0;
        for (int p = 0; p < paragraphs.getLength(); p++) {
            NodeList texts = ((Element) paragraphs.item(p)).getElementsByTagNameNS("*", "t");
            List<Node> nodes = new ArrayList<>(); StringBuilder joined = new StringBuilder();
            for (int i = 0; i < texts.getLength(); i++) { nodes.add(texts.item(i)); joined.append(texts.item(i).getTextContent()); }
            int cursor = 0, at;
            while ((at = joined.indexOf(find, cursor)) >= 0) {
                int end = at + find.length(); int first = -1, last = -1, firstOffset = 0, lastOffset = 0, pos = 0;
                for (int i = 0; i < nodes.size(); i++) {
                    int len = nodes.get(i).getTextContent().length();
                    if (first < 0 && at < pos + len) { first = i; firstOffset = at - pos; }
                    if (end <= pos + len) { last = i; lastOffset = end - pos; break; }
                    pos += len;
                }
                if (first < 0 || last < 0) break;
                Node firstNode = nodes.get(first); String firstText = firstNode.getTextContent();
                if (first == last) {
                    firstNode.setTextContent(firstText.substring(0, firstOffset) + replacement + firstText.substring(lastOffset));
                } else {
                    String lastText = nodes.get(last).getTextContent();
                    firstNode.setTextContent(firstText.substring(0, firstOffset) + replacement);
                    for (int i = first + 1; i < last; i++) nodes.get(i).setTextContent("");
                    nodes.get(last).setTextContent(lastText.substring(lastOffset));
                }
                count++; joined.replace(at, end, replacement); cursor = at + replacement.length();
            }
        }
        if (count == 0) throw new IllegalArgumentException("عبارت در متن اصلی سند پیدا نشد.");
        byte[] changed = serializeXml(d);
        return new EditResult(rewriteZip(data, "word/document.xml", changed), count);
    }

    public static byte[] createDocx(String text) throws Exception {
        if (text == null) text = "";
        if (text.length() > MAX_TEXT_CHARS) throw new IllegalArgumentException("متن ورودی بیش از حد مجاز است.");
        StringBuilder body = new StringBuilder();
        for (String line : text.split("\\r?\\n", -1)) {
            body.append("<w:p><w:r><w:t xml:space=\"preserve\">").append(xmlEscape(line)).append("</w:t></w:r></w:p>");
        }
        String document = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?><w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>" + body + "<w:sectPr><w:pgSz w:w=\"12240\" w:h=\"15840\"/><w:pgMar w:top=\"1440\" w:right=\"1440\" w:bottom=\"1440\" w:left=\"1440\"/></w:sectPr></w:body></w:document>";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(out);
        put(zip, "[Content_Types].xml", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\"><Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/><Default Extension=\"xml\" ContentType=\"application/xml\"/><Override PartName=\"/word/document.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml\"/></Types>");
        put(zip, "_rels/.rels", "<?xml version=\"1.0\" encoding=\"UTF-8\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\"><Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"word/document.xml\"/></Relationships>");
        put(zip, "word/document.xml", document); zip.close();
        return out.toByteArray();
    }

    public static byte[] appendPdfPage(Context context, byte[] original, String text) throws Exception {
        if (original == null || original.length > MAX_DOC_BYTES) throw new IllegalArgumentException("حجم PDF از حد مجاز بیشتر است.");
        PDFBoxResourceLoader.init(context.getApplicationContext());
        byte[] added = createPdf(text);
        try (PDDocument target = PDDocument.load(original); PDDocument source = PDDocument.load(added)) {
            if (target.isEncrypted()) throw new IllegalArgumentException("PDF رمزگذاری‌شده پشتیبانی نمی‌شود.");
            if (target.getNumberOfPages() + source.getNumberOfPages() > MAX_PDF_PAGES) throw new IllegalArgumentException("تعداد صفحه‌های PDF از سقف ۲۰۰ بیشتر می‌شود.");
            for (int i = 0; i < source.getNumberOfPages(); i++) target.importPage(source.getPage(i));
            ByteArrayOutputStream out = new ByteArrayOutputStream(); target.save(out);
            if (out.size() > MAX_DOC_BYTES) throw new IllegalArgumentException("نسخهٔ ویرایش‌شده از سقف فایل بیشتر است.");
            return out.toByteArray();
        }
    }

    public static String readPdf(Context context, byte[] bytes) throws Exception {
        PDFBoxResourceLoader.init(context.getApplicationContext());
        try (PDDocument doc = PDDocument.load(bytes)) {
            if (doc.isEncrypted()) throw new IllegalArgumentException("PDF رمزگذاری‌شده پشتیبانی نمی‌شود.");
            if (doc.getNumberOfPages() > MAX_PDF_PAGES) throw new IllegalArgumentException("تعداد صفحه‌های PDF از سقف ۲۰۰ بیشتر است.");
            String text = new PDFTextStripper().getText(doc);
            if (text.length() > MAX_TEXT_CHARS) text = text.substring(0, MAX_TEXT_CHARS) + "\n[متن برای ابزار کوتاه شد]";
            return text;
        }
    }

    /**
     * Builds a selectable-text PDF with Android's bidi/shaping-capable layout.
     *
     * <p>Checkpoint 47: the direction is decided <em>per paragraph</em> and stated
     * explicitly. The previous version called {@code DocxBuilder.looksRtl(text)}
     * once for the whole document and only enabled the FIRSTSTRONG_RTL heuristic
     * as a whole, so a Persian document whose paragraphs began with a number, a
     * product code or a Latin word came out left-aligned — exactly the
     * «گفتم از راست به چپ بنویس» complaint. Now every paragraph carrying a
     * Persian/Arabic letter is laid out RTL and therefore right-aligned, and the
     * choice is visible through {@link #pdfDirectionInfo(String)} for the tool
     * result.</p>
     */
    public static byte[] createPdf(String text) throws Exception {
        if (text == null) text = "";
        if (text.length() > MAX_TEXT_CHARS) throw new IllegalArgumentException("متن ورودی بیش از حد مجاز است.");
        final int width = 595, height = 842, margin = 42;
        final int contentWidth = width - margin * 2;
        final int availableHeight = height - margin * 2;
        TextPaint paint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        paint.setColor(0xff111111);
        paint.setTextSize(13);
        paint.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));

        // One layout per paragraph: direction is a paragraph property, never a
        // document-wide guess.
        List<String> paragraphs = RtlText.paragraphs(text);
        List<StaticLayout> layouts = new ArrayList<StaticLayout>();
        boolean previousRtl = RtlText.hasRtl(text);
        for (String paragraph : paragraphs) {
            String content = paragraph.isEmpty() ? " " : paragraph;
            boolean rtl = paragraph.trim().isEmpty() ? previousRtl : RtlText.paragraphIsRtl(paragraph);
            if (!paragraph.trim().isEmpty()) previousRtl = rtl;
            StaticLayout.Builder builder = StaticLayout.Builder
                    .obtain(content, 0, content.length(), paint, contentWidth)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setIncludePad(false)
                    .setLineSpacing(0, 1.15f);
            boolean directionApplied = true;
            try {
                builder.setTextDirection(rtl
                        ? android.text.TextDirectionHeuristics.RTL
                        : android.text.TextDirectionHeuristics.LTR);
            } catch (Throwable unavailable) {
                directionApplied = false;
            }
            // Fallback for an old ROM without TextDirectionHeuristics: ALIGN_OPPOSITE
            // still pushes an RTL paragraph to the right edge.
            if (!directionApplied && rtl) builder.setAlignment(Layout.Alignment.ALIGN_OPPOSITE);
            layouts.add(builder.build());
        }

        PdfDocument pdf = new PdfDocument();
        int pageNo = 1;
        PdfDocument.Page page = pdf.startPage(new PdfDocument.PageInfo.Builder(width, height, pageNo++).create());
        Canvas canvas = page.getCanvas();
        int cursorTop = margin;
        int pageBottom = margin + availableHeight;
        boolean pageHasContent = false;

        for (StaticLayout layout : layouts) {
            int line = 0, lineCount = layout.getLineCount();
            while (line < lineCount) {
                int firstLineTop = layout.getLineTop(line);
                int next = line;
                while (next < lineCount && cursorTop + (layout.getLineBottom(next) - firstLineTop) <= pageBottom) next++;
                if (next == line) {
                    if (pageHasContent) {
                        pdf.finishPage(page);
                        page = pdf.startPage(new PdfDocument.PageInfo.Builder(width, height, pageNo++).create());
                        canvas = page.getCanvas();
                        cursorTop = margin;
                        pageBottom = margin + availableHeight;
                        pageHasContent = false;
                        continue;
                    }
                    next = line + 1; // a single line taller than the page: draw it anyway
                }
                canvas.save();
                canvas.clipRect(margin, margin, width - margin, height - margin);
                canvas.translate(margin, cursorTop - firstLineTop);
                layout.draw(canvas);
                canvas.restore();
                cursorTop += layout.getLineBottom(next - 1) - firstLineTop;
                pageHasContent = true;
                line = next;
            }
        }
        pdf.finishPage(page);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        pdf.writeTo(out);
        pdf.close();
        return out.toByteArray();
    }

    /**
     * Direction metadata for the tool result: {@code rtl}/{@code ltr}/{@code mixed}
     * plus how many paragraphs were laid out right-to-left. The app reports this
     * to the model so a conversion is never described as RTL without evidence.
     */
    public static String pdfDirectionInfo(String text) {
        String value = text == null ? "" : text;
        return RtlText.documentDirection(value) + "|" + RtlText.rtlParagraphCount(value)
                + "/" + RtlText.nonEmptyParagraphCount(value) + "|" + RtlText.directionLabel(value);
    }

    /**
     * Extracts text back out of a produced PDF and reports its direction.
     *
     * <p>This is evidence, not a claim: the app can only say "the output is
     * right-to-left" after re-reading what it actually wrote. Android's
     * PdfDocument does not always round-trip extractable text, so callers must
     * treat an empty answer as "unverified", never as a pass or a failure.</p>
     */
    public static String pdfTextDirection(byte[] pdf) throws Exception {
        if (pdf == null || pdf.length == 0) return "unverified";
        PDDocument doc = PDDocument.load(new ByteArrayInputStream(pdf));
        try {
            String extracted = new PDFTextStripper().getText(doc);
            if (extracted == null || extracted.trim().isEmpty()) return "unverified";
            return RtlText.documentDirection(extracted) + "|"
                    + RtlText.rtlParagraphCount(extracted) + "/"
                    + RtlText.nonEmptyParagraphCount(extracted);
        } finally {
            try { doc.close(); } catch (Throwable ignored) { }
        }
    }

    public static final class EditResult { public final byte[] data; public final int replacements; EditResult(byte[] d, int n) { data=d; replacements=n; } }
    private static boolean looksLikeNonUtf8Xml(byte[] bytes) {
        if (bytes.length >= 2 && ((bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff) || (bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe))) return true;
        if (bytes.length >= 4 && ((bytes[0] == 0 && bytes[1] == 0 && bytes[2] == (byte) 0xfe && bytes[3] == (byte) 0xff) || (bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe && bytes[2] == 0 && bytes[3] == 0))) return true;
        if (bytes.length >= 4) {
            if (bytes[0] == 0 && bytes[1] == 0 && bytes[2] == 0 && bytes[3] == '<') return true; // UTF-32 BE
            if (bytes[0] == '<' && bytes[1] == 0 && bytes[2] == 0 && bytes[3] == 0) return true; // UTF-32 LE
            if (bytes[0] == 0 && bytes[1] == '<' && bytes[2] == 0) return true; // BOM-less UTF-16 BE
            if (bytes[0] == '<' && bytes[1] == 0 && bytes[3] == 0) return true; // BOM-less UTF-16 LE
        }
        return false;
    }

    private static Document parseXml(byte[] bytes) throws Exception {
        if (bytes == null) throw new IllegalArgumentException("دادهٔ XML خالی است.");
        // Android's built-in DocumentBuilderFactory rejects several Xerces feature
        // URIs. Reject DTD/entity declarations before parsing, then apply supported
        // hardening options best-effort so valid DOCX XML still opens on Android.
        if (looksLikeNonUtf8Xml(bytes)) throw new IllegalArgumentException("فقط XML با کدگذاری UTF-8 پشتیبانی می‌شود.");
        String xmlText = new String(bytes, StandardCharsets.UTF_8);
        java.util.regex.Matcher encoding = java.util.regex.Pattern.compile("(?i)<\\?xml[^>]*encoding\\s*=\\s*['\\\"]([^'\\\"]+)['\\\"]").matcher(xmlText.substring(0, Math.min(xmlText.length(), 512)));
        if (encoding.find() && !"utf-8".equalsIgnoreCase(encoding.group(1))) throw new IllegalArgumentException("فقط XML با کدگذاری UTF-8 پشتیبانی می‌شود.");
        String upper = xmlText.toUpperCase(java.util.Locale.ROOT);
        if (upper.contains("<!DOCTYPE") || upper.contains("<!ENTITY")) {
            throw new IllegalArgumentException("DTD و entity در XML سند برای امنیت پشتیبانی نمی‌شوند.");
        }
        DocumentBuilderFactory f=DocumentBuilderFactory.newInstance(); f.setNamespaceAware(true);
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
        TransformerFactory tf=TransformerFactory.newInstance(); try { tf.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", ""); tf.setAttribute("http://javax.xml.XMLConstants/property/accessExternalStylesheet", ""); } catch (Exception ignored) { /* no external XML is loaded */ }
        javax.xml.transform.Transformer t=tf.newTransformer(); t.setOutputProperty(OutputKeys.ENCODING,"UTF-8"); t.setOutputProperty(OutputKeys.OMIT_XML_DECLARATION,"no");
        ByteArrayOutputStream out=new ByteArrayOutputStream(); t.transform(new DOMSource(d),new StreamResult(out)); return out.toByteArray();
    }
    private static byte[] zipEntry(byte[] data, String wanted) throws Exception {
        if (data == null || data.length > MAX_DOC_BYTES) throw new IllegalArgumentException("حجم سند از حد مجاز بیشتر است.");
        try (ZipInputStream in=new ZipInputStream(new ByteArrayInputStream(data))) {
            ZipEntry e; int total=0;
            while ((e=in.getNextEntry())!=null) { if (e.isDirectory()) continue; ByteArrayOutputStream out=new ByteArrayOutputStream(); byte[] b=new byte[8192]; int n;
                while((n=in.read(b))!=-1){total+=n;if(total>MAX_UNPACKED_BYTES)throw new IllegalArgumentException("محتوای فشرده‌شده از سقف ایمنی بیشتر است.");out.write(b,0,n);} if(wanted.equals(e.getName()))return out.toByteArray(); }
        } return null;
    }
    private static byte[] rewriteZip(byte[] data,String wanted,byte[] replacement)throws Exception {
        ByteArrayOutputStream out=new ByteArrayOutputStream(); ZipOutputStream zout=new ZipOutputStream(out);
        try(ZipInputStream in=new ZipInputStream(new ByteArrayInputStream(data))){ZipEntry e;byte[] b=new byte[8192];int total=0;while((e=in.getNextEntry())!=null){if(e.isDirectory())continue;ByteArrayOutputStream part=new ByteArrayOutputStream();int n;while((n=in.read(b))!=-1){total+=n;if(total>MAX_UNPACKED_BYTES)throw new IllegalArgumentException("محتوای فشرده‌شده از سقف ایمنی بیشتر است.");part.write(b,0,n);}putBytes(zout,e.getName(),e.getName().equals(wanted)?replacement:part.toByteArray());}}
        zout.close();if(out.size()>MAX_DOC_BYTES)throw new IllegalArgumentException("نسخهٔ ویرایش‌شده از سقف فایل بیشتر است.");return out.toByteArray();
    }
    private static void put(ZipOutputStream z,String name,String content)throws Exception{putBytes(z,name,content.getBytes(StandardCharsets.UTF_8));}
    private static void putBytes(ZipOutputStream z,String name,byte[] bytes)throws Exception{z.putNextEntry(new ZipEntry(name));z.write(bytes);z.closeEntry();}
    private static String xmlEscape(String s){return s.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;").replace("\"","&quot;").replace("'","&apos;");}
}
