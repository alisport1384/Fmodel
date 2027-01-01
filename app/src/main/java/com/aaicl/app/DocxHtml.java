package com.aaicl.app;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import javax.xml.parsers.DocumentBuilderFactory;

/**
 * Pure-Java DOCX -> HTML converter used for faithful (layout-preserving) PDF
 * conversion. It deliberately has no Android imports so it can be unit-tested
 * on a desktop JVM; pixels are produced by printing the HTML in a WebView.
 *
 * Preserved: run formatting (font, size, bold/italic/underline/strike, color,
 * spacing, super/subscript), paragraph alignment/indents/spacing/line-height,
 * shading and borders, tables (grid widths, spans, shading, borders, repeating
 * header rows), lists from numbering.xml, images, hyperlinks, bookmarks,
 * section page size/margins, default/first headers and footers, footnotes and
 * endnotes (rendered at the end), simple math. Approximated: text boxes and
 * floating images are inlined, fields show Word's last calculated result,
 * different page sizes per section collapse to the last section's setup.
 */
public final class DocxHtml {
    private static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    private static final String R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    private static final String REL_NS = "http://schemas.openxmlformats.org/package/2006/relationships";
    private static final int MAX_DOC_BYTES = 8 * 1024 * 1024;
    private static final int MAX_UNPACKED_BYTES = 64 * 1024 * 1024;
    private static final int MAX_ENTRIES = 5000;
    private static final int MAX_IMAGE_BYTES = 8 * 1024 * 1024;
    private static final int MAX_IMAGE_TOTAL = 24 * 1024 * 1024;
    private static final int MAX_HTML_CHARS = 16 * 1024 * 1024;

    private DocxHtml() {}

    public static final class Result {
        public final String html;
        public final int pageWidthMils;
        public final int pageHeightMils;
        public final int marginTopMils;
        public final int marginRightMils;
        public final int marginBottomMils;
        public final int marginLeftMils;
        public final double contentWidthPt;
        public final String note;
        public final int paragraphs;
        public final int tables;
        public final int images;

        Result(String html, int pageWidthMils, int pageHeightMils, int marginTopMils, int marginRightMils,
               int marginBottomMils, int marginLeftMils, double contentWidthPt, String note,
               int paragraphs, int tables, int images) {
            this.html = html;
            this.pageWidthMils = pageWidthMils;
            this.pageHeightMils = pageHeightMils;
            this.marginTopMils = marginTopMils;
            this.marginRightMils = marginRightMils;
            this.marginBottomMils = marginBottomMils;
            this.marginLeftMils = marginLeftMils;
            this.contentWidthPt = contentWidthPt;
            this.note = note;
            this.paragraphs = paragraphs;
            this.tables = tables;
            this.images = images;
        }
    }

    public static Result convert(byte[] docx) throws Exception {
        Converter c = new Converter();
        return c.run(docx);
    }

    // ------------------------------------------------------------------ model

    private static final class Rel {
        final String target;
        final boolean external;
        Rel(String target, boolean external) { this.target = target; this.external = external; }
    }

    private static final class StyleDef {
        String basedOn;
        Element rPr;
        Element pPr;
        Element tblPr;
    }

    private static final class LevelFmt {
        String numFmt = "bullet";
        String lvlText = "";
        int start = 1;
    }

    private static final class Ctx {
        final Map<String, Rel> rels;
        Ctx(Map<String, Rel> rels) { this.rels = rels; }
    }

    private static final class ParaOut {
        String html = "";
        String inner = "";
        String dir = "";
        boolean list = false;
        int numId = -1;
        int ilvl = 0;
        boolean sectionBreakAfter = false;
    }

    private static final class Converter {
        final Map<String, byte[]> parts = new HashMap<>();
        final Map<String, StyleDef> styles = new HashMap<>();
        final Map<String, String> themeColors = new HashMap<>();
        final Map<String, Map<Integer, LevelFmt>> abstractLevels = new HashMap<>();
        final Map<String, String> numToAbstract = new HashMap<>();
        final Map<String, String> footnotes = new LinkedHashMap<>();
        final Map<String, String> endnotes = new LinkedHashMap<>();
        final Set<String> footnoteTypes = new HashSet<>();
        final Map<String, Integer> warnCounts = new LinkedHashMap<>();
        Element docDefaultsRPr;
        Element docDefaultsPPr;
        String defaultParaStyleId = "";
        int paraCount;
        int tableCount;
        int imageCount;
        int imageBytes;
        int pageWidthTwips = 11906;
        int pageHeightTwips = 16838;
        int marginTopTwips = 1440;
        int marginRightTwips = 1440;
        int marginBottomTwips = 1440;
        int marginLeftTwips = 1440;
        int headerDistTwips = 720;
        int footerDistTwips = 720;
        Element primarySectPr;

        Result run(byte[] docx) throws Exception {
            if (docx == null || docx.length == 0 || docx.length > MAX_DOC_BYTES) {
                throw new IllegalArgumentException("حجم سند از حد مجاز بیشتر است.");
            }
            readZip(docx);
            byte[] documentXml = parts.get("word/document.xml");
            if (documentXml == null) throw new IllegalArgumentException("ساختار فایل DOCX معتبر نیست.");
            parseStyles();
            parseNumbering();
            parseTheme();
            parseNotes("word/footnotes.xml", footnotes, true);
            parseNotes("word/endnotes.xml", endnotes, false);
            Document doc = parseXml(documentXml);
            Element body = firstDescendant(doc.getDocumentElement(), "body");
            if (body == null) throw new IllegalArgumentException("ساختار فایل DOCX معتبر نیست.");
            collectPageSetup(body);
            Ctx ctx = new Ctx(loadRels("word/document.xml"));
            StringBuilder bodyHtml = new StringBuilder();
            bodyHtml.append(renderBlocks(body, ctx));
            if (!footnotes.isEmpty()) {
                warn("footnotesAtEnd", footnotes.size());
                bodyHtml.append("<div class=\"notes\"><hr>");
                for (Map.Entry<String, String> e : footnotes.entrySet()) {
                    bodyHtml.append("<p><sup>").append(esc(e.getKey())).append("</sup> ").append(e.getValue()).append("</p>");
                }
                bodyHtml.append("</div>");
            }
            if (!endnotes.isEmpty()) {
                warn("endnotesAtEnd", endnotes.size());
                bodyHtml.append("<div class=\"notes\"><hr>");
                for (Map.Entry<String, String> e : endnotes.entrySet()) {
                    bodyHtml.append("<p><sup>").append(esc(e.getKey())).append("</sup> ").append(e.getValue()).append("</p>");
                }
                bodyHtml.append("</div>");
            }
            String headerHtml = renderHeaderFooter(true, ctx);
            String footerHtml = renderHeaderFooter(false, ctx);
            String html = assembleHtml(bodyHtml.toString(), headerHtml, footerHtml);
            if (html.length() > MAX_HTML_CHARS) throw new IllegalArgumentException("سند برای تبدیل دقیق بیش از حد بزرگ است.");
            double marginPt = (marginLeftTwips + marginRightTwips) / 20.0;
            double contentWidthPt = pageWidthTwips / 20.0 - marginPt;
            return new Result(html, twipsToMils(pageWidthTwips), twipsToMils(pageHeightTwips),
                    twipsToMils(marginTopTwips), twipsToMils(marginRightTwips), twipsToMils(marginBottomTwips),
                    twipsToMils(marginLeftTwips), Math.max(72.0, contentWidthPt), note(),
                    paraCount, tableCount, imageCount);
        }

        String note() {
            StringBuilder b = new StringBuilder();
            for (Map.Entry<String, Integer> e : warnCounts.entrySet()) {
                if (b.length() > 0) b.append("; ");
                b.append(e.getKey()).append("=").append(e.getValue());
            }
            return b.toString();
        }

        void warn(String key, int by) {
            Integer cur = warnCounts.get(key);
            warnCounts.put(key, (cur == null ? 0 : cur) + by);
        }

        // ---------------------------------------------------------------- zip/xml

        void readZip(byte[] data) throws Exception {
            int total = 0;
            int count = 0;
            try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(data))) {
                ZipEntry e;
                byte[] buf = new byte[8192];
                while ((e = in.getNextEntry()) != null) {
                    if (e.isDirectory()) continue;
                    if (++count > MAX_ENTRIES) throw new IllegalArgumentException("تعداد فایل‌های داخل سند بیش از حد مجاز است.");
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        total += n;
                        if (total > MAX_UNPACKED_BYTES) throw new IllegalArgumentException("محتوای فشرده‌شده از سقف ایمنی بیشتر است.");
                        out.write(buf, 0, n);
                    }
                    String name = e.getName().replace('\\', '/');
                    parts.put(name, out.toByteArray());
                }
            }
            if (parts.isEmpty()) throw new IllegalArgumentException("ساختار فایل DOCX معتبر نیست.");
        }

        Document parseXml(byte[] bytes) throws Exception {
            if (bytes == null) throw new IllegalArgumentException("دادهٔ XML خالی است.");
            String xmlText = new String(bytes, StandardCharsets.UTF_8);
            String head = xmlText.substring(0, Math.min(xmlText.length(), 512));
            java.util.regex.Matcher enc = java.util.regex.Pattern.compile(
                    "(?i)<\\?xml[^>]*encoding\\s*=\\s*['\"]([^'\"]+)['\"]").matcher(head);
            if (enc.find() && !"utf-8".equalsIgnoreCase(enc.group(1))) {
                throw new IllegalArgumentException("فقط XML با کدگذاری UTF-8 پشتیبانی می‌شود.");
            }
            String upper = xmlText.toUpperCase(Locale.ROOT);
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

        Document parsePartXml(String path) {
            byte[] bytes = parts.get(path);
            if (bytes == null) return null;
            try {
                return parseXml(bytes);
            } catch (Exception e) {
                warn("xmlPartSkipped", 1);
                return null;
            }
        }

        Map<String, Rel> loadRels(String partPath) {
            Map<String, Rel> out = new HashMap<>();
            int slash = partPath.lastIndexOf('/');
            String dir = slash >= 0 ? partPath.substring(0, slash + 1) : "";
            String file = slash >= 0 ? partPath.substring(slash + 1) : partPath;
            Document d = parsePartXml(dir + "_rels/" + file + ".rels");
            if (d == null) return out;
            NodeList kids = d.getDocumentElement().getChildNodes();
            for (int i = 0; i < kids.getLength(); i++) {
                Node n = kids.item(i);
                if (n.getNodeType() != Node.ELEMENT_NODE || !"Relationship".equals(local(n))) continue;
                Element el = (Element) n;
                String id = el.getAttribute("Id");
                String target = el.getAttribute("Target");
                String mode = el.getAttribute("TargetMode");
                if (id.isEmpty() || target.isEmpty()) continue;
                boolean external = "External".equalsIgnoreCase(mode);
                out.put(id, new Rel(external ? target : resolvePartPath(dir, target), external));
            }
            return out;
        }

        static String resolvePartPath(String baseDir, String target) {
            String joined = target.startsWith("/") ? target.substring(1) : baseDir + target;
            List<String> segs = new ArrayList<>();
            for (String s : joined.split("/")) {
                if (s.isEmpty() || ".".equals(s)) continue;
                if ("..".equals(s)) {
                    if (!segs.isEmpty()) segs.remove(segs.size() - 1);
                } else {
                    segs.add(s);
                }
            }
            StringBuilder b = new StringBuilder();
            for (String s : segs) {
                if (b.length() > 0) b.append('/');
                b.append(s);
            }
            return b.toString();
        }

        // ---------------------------------------------------------------- styles/numbering/theme

        void parseStyles() {
            Document d = parsePartXml("word/styles.xml");
            if (d == null) return;
            Element root = d.getDocumentElement();
            Element defaults = firstChild(root, "docDefaults");
            if (defaults != null) {
                Element rDef = firstChild(defaults, "rPrDefault");
                if (rDef != null) docDefaultsRPr = firstChild(rDef, "rPr");
                Element pDef = firstChild(defaults, "pPrDefault");
                if (pDef != null) docDefaultsPPr = firstChild(pDef, "pPr");
            }
            for (Element st : childElements(root)) {
                if (!"style".equals(local(st))) continue;
                String id = attr(st, "styleId");
                if (id.isEmpty()) continue;
                StyleDef def = new StyleDef();
                def.rPr = firstChild(st, "rPr");
                def.pPr = firstChild(st, "pPr");
                def.tblPr = firstChild(st, "tblPr");
                Element based = firstChild(st, "basedOn");
                if (based != null) def.basedOn = attr(based, "val");
                styles.put(id, def);
                if ("paragraph".equals(attr(st, "type")) && isOn(st, "default")) defaultParaStyleId = id;
            }
        }

        void parseNumbering() {
            Document d = parsePartXml("word/numbering.xml");
            if (d == null) return;
            Element root = d.getDocumentElement();
            for (Element ab : childElements(root)) {
                if ("abstractNum".equals(local(ab))) {
                    String id = attr(ab, "abstractNumId");
                    Map<Integer, LevelFmt> levels = new HashMap<>();
                    for (Element lvl : children(ab, "lvl")) {
                        int ilvl = parseInt(attr(lvl, "ilvl"), -1);
                        if (ilvl < 0) continue;
                        LevelFmt fmt = new LevelFmt();
                        Element nf = firstChild(lvl, "numFmt");
                        if (nf != null) fmt.numFmt = attr(nf, "val");
                        Element lt = firstChild(lvl, "lvlText");
                        if (lt != null) fmt.lvlText = attr(lt, "val");
                        Element start = firstChild(lvl, "start");
                        if (start != null) fmt.start = parseInt(attr(start, "val"), 1);
                        levels.put(ilvl, fmt);
                    }
                    abstractLevels.put(id, levels);
                } else if ("num".equals(local(ab))) {
                    String id = attr(ab, "numId");
                    Element ref = firstChild(ab, "abstractNumId");
                    if (ref != null && !id.isEmpty()) numToAbstract.put(id, attr(ref, "val"));
                }
            }
        }

        LevelFmt levelFmt(int numId, int ilvl) {
            String absId = numToAbstract.get(String.valueOf(numId));
            if (absId == null && numId >= 0) absId = String.valueOf(numId);
            Map<Integer, LevelFmt> levels = absId == null ? null : abstractLevels.get(absId);
            if (levels == null) return null;
            LevelFmt f = levels.get(ilvl);
            if (f == null) f = levels.get(0);
            return f;
        }

        void parseTheme() {
            String[] names = {"word/theme/theme1.xml", "word/theme/theme.xml"};
            for (String path : names) {
                Document d = parsePartXml(path);
                if (d == null) continue;
                Element scheme = firstDescendant(d.getDocumentElement(), "clrScheme");
                if (scheme == null) continue;
                for (Element child : childElements(scheme)) {
                    String name = local(child);
                    String hex = null;
                    for (Element c : childElements(child)) {
                        if ("srgbClr".equals(local(c))) hex = c.getAttribute("val");
                        if ("sysClr".equals(local(c))) hex = c.getAttribute("lastClr");
                    }
                    if (hex != null && hex.matches("[0-9A-Fa-f]{6}")) {
                        themeColors.put(name, hex.toUpperCase(Locale.ROOT));
                    }
                }
                return;
            }
        }

        void parseNotes(String path, Map<String, String> sink, boolean isFootnote) {
            Document d = parsePartXml(path);
            if (d == null) return;
            Element root = d.getDocumentElement();
            Set<String> referenced = new HashSet<>();
            // Filled lazily at render time via renderNoteText; here only record types.
            for (Element note : childElements(root)) {
                String id = attr(note, "id");
                if (id.isEmpty()) continue;
                String type = attr(note, "type");
                if (!type.isEmpty()) footnoteTypes.add((isFootnote ? "f:" : "e:") + id + ":" + type);
            }
        }

        String renderNoteText(String id, boolean isFootnote, Ctx ctx) {
            String path = isFootnote ? "word/footnotes.xml" : "word/endnotes.xml";
            Document d = parsePartXml(path);
            if (d == null) return "";
            for (Element note : childElements(d.getDocumentElement())) {
                if (!id.equals(attr(note, "id"))) continue;
                String type = attr(note, "type");
                if (!type.isEmpty()) return "";
                Ctx noteCtx = new Ctx(loadRels(path));
                return renderBlocksInline(note, noteCtx);
            }
            return "";
        }

        // ---------------------------------------------------------------- page setup

        void collectPageSetup(Element body) {
            Element chosen = null;
            List<Element> inParas = new ArrayList<>();
            for (Element child : childElements(body)) {
                if ("sectPr".equals(local(child))) chosen = child;
                if ("p".equals(local(child))) {
                    Element pPr = firstChild(child, "pPr");
                    Element sp = pPr == null ? null : firstChild(pPr, "sectPr");
                    if (sp != null) inParas.add(sp);
                }
            }
            if (chosen == null && !inParas.isEmpty()) chosen = inParas.get(inParas.size() - 1);
            if (inParas.size() > 1 || (chosen != null && !inParas.isEmpty())) warn("sectionsCollapsedToLast", 1);
            primarySectPr = chosen;
            if (chosen == null) return;
            Element pgSz = firstChild(chosen, "pgSz");
            if (pgSz != null) {
                pageWidthTwips = Math.max(720, parseInt(attr(pgSz, "w"), pageWidthTwips));
                pageHeightTwips = Math.max(720, parseInt(attr(pgSz, "h"), pageHeightTwips));
            }
            Element pgMar = firstChild(chosen, "pgMar");
            if (pgMar != null) {
                marginTopTwips = Math.max(0, parseInt(attr(pgMar, "top"), marginTopTwips));
                marginRightTwips = Math.max(0, parseInt(attr(pgMar, "right"), marginRightTwips));
                marginBottomTwips = Math.max(0, parseInt(attr(pgMar, "bottom"), marginBottomTwips));
                marginLeftTwips = Math.max(0, parseInt(attr(pgMar, "left"), marginLeftTwips));
                headerDistTwips = Math.max(0, parseInt(attr(pgMar, "header"), headerDistTwips));
                footerDistTwips = Math.max(0, parseInt(attr(pgMar, "footer"), footerDistTwips));
            }
        }

        String renderHeaderFooter(boolean header, Ctx docCtx) {
            if (primarySectPr == null) return "";
            String wanted = header ? "headerReference" : "footerReference";
            Element ref = null;
            Element firstRef = null;
            for (Element child : childElements(primarySectPr)) {
                if (!wanted.equals(local(child))) continue;
                if ("first".equals(attr(child, "type")) && firstRef == null) firstRef = child;
                else if (ref == null) ref = child;
            }
            if (ref == null) ref = firstRef;
            if (ref == null) return "";
            String rid = ref.getAttributeNS(R, "id");
            if (rid == null || rid.isEmpty()) rid = attr(ref, "id");
            Rel rel = docCtx.rels.get(rid);
            if (rel == null || rel.external) return "";
            Document d = parsePartXml(rel.target);
            if (d == null) return "";
            Element root = d.getDocumentElement();
            Ctx partCtx = new Ctx(loadRels(rel.target));
            String inner = renderBlocks(root, partCtx);
            if (inner.trim().isEmpty()) return "";
            double topPt = marginTopTwips / 20.0;
            double headerPt = headerDistTwips / 20.0;
            double bottomPt = marginBottomTwips / 20.0;
            double footerPt = footerDistTwips / 20.0;
            if (header) {
                // Flow block at the very top (the raster printer cannot repeat
                // fixed headers on every page); the gap mirrors margin-header distance.
                double gap = Math.max(0.0, topPt - headerPt);
                return "<div class=\"hd\" style=\"margin-bottom:" + fmt(gap) + "pt\">" + inner + "</div>";
            }
            double gap = Math.max(0.0, bottomPt - footerPt);
            return "<div class=\"ft\" style=\"margin-top:" + fmt(gap) + "pt\">" + inner + "</div>";
        }

        // ---------------------------------------------------------------- blocks

        String renderBlocks(Element container, Ctx ctx) {
            StringBuilder out = new StringBuilder();
            ListState list = null;
            for (Element child : childElements(container)) {
                String ln = local(child);
                if ("p".equals(ln)) {
                    ParaOut para = renderParagraph(child, ctx);
                    if (para.list) {
                        if (list == null || list.numId != para.numId || list.ilvl != para.ilvl) {
                            if (list != null) out.append(list.close());
                            list = new ListState(para.numId, para.ilvl, levelFmt(para.numId, para.ilvl));
                            out.append(list.open());
                        }
                        out.append("<li");
                        if (!para.dir.isEmpty()) out.append(" dir=\"").append(para.dir).append("\"");
                        out.append(">").append(para.inner).append("</li>");
                    } else {
                        if (list != null) { out.append(list.close()); list = null; }
                        out.append(para.html);
                    }
                    if (para.sectionBreakAfter) out.append("<span class=\"pb\"></span>");
                } else if ("tbl".equals(ln)) {
                    if (list != null) { out.append(list.close()); list = null; }
                    out.append(renderTable(child, ctx));
                } else if ("sectPr".equals(ln) || "bookmarkStart".equals(ln) || "bookmarkEnd".equals(ln)
                        || "proofErr".equals(ln) || "permStart".equals(ln) || "permEnd".equals(ln)) {
                    // structural only
                } else if ("sdt".equals(ln)) {
                    Element content = firstDescendant(child, "sdtContent");
                    if (content != null) {
                        if (list != null) { out.append(list.close()); list = null; }
                        out.append(renderBlocks(content, ctx));
                    }
                } else if (child.getElementsByTagNameNS("*", "p").getLength() > 0
                        || child.getElementsByTagNameNS("*", "tbl").getLength() > 0) {
                    if (list != null) { out.append(list.close()); list = null; }
                    out.append(renderBlocks(child, ctx));
                }
            }
            if (list != null) out.append(list.close());
            return out.toString();
        }

        String renderBlocksInline(Element container, Ctx ctx) {
            StringBuilder out = new StringBuilder();
            for (Element child : childElements(container)) {
                String ln = local(child);
                if ("p".equals(ln)) {
                    ParaOut para = renderParagraph(child, ctx);
                    if (out.length() > 0) out.append("<br>");
                    out.append(para.inner);
                } else if ("tbl".equals(ln)) {
                    out.append(renderTable(child, ctx));
                } else if (child.getElementsByTagNameNS("*", "p").getLength() > 0) {
                    out.append(renderBlocksInline(child, ctx));
                }
            }
            return out.toString();
        }

        final class ListState {
            final int numId;
            final int ilvl;
            final LevelFmt fmt;
            final boolean ordered;
            ListState(int numId, int ilvl, LevelFmt fmt) {
                this.numId = numId;
                this.ilvl = ilvl;
                this.fmt = fmt;
                this.ordered = fmt != null && isOrderedFmt(fmt.numFmt);
            }
            String open() {
                String indent = ilvl > 0 ? " style=\"margin-left:" + (ilvl * 18) + "pt\"" : "";
                if (ordered) {
                    String type = olType(fmt == null ? "decimal" : fmt.numFmt);
                    int start = fmt == null ? 1 : Math.max(1, fmt.start);
                    return "<ol type=\"" + type + "\" start=\"" + start + "\"" + indent + ">";
                }
                String marker = fmt == null || fmt.lvlText == null || fmt.lvlText.isEmpty() ? "•" : fmt.lvlText;
                if (marker.length() > 3) marker = "•";
                return "<ul class=\"bl\" data-m=\"" + escAttr(marker) + "\"" + indent + ">";
            }
            String close() { return ordered ? "</ol>" : "</ul>"; }
        }

        static boolean isOrderedFmt(String f) {
            if (f == null) return false;
            return f.equals("decimal") || f.equals("lowerLetter") || f.equals("upperLetter")
                    || f.equals("lowerRoman") || f.equals("upperRoman") || f.equals("decimalZero");
        }

        static String olType(String f) {
            if ("upperLetter".equals(f)) return "A";
            if ("lowerLetter".equals(f)) return "a";
            if ("upperRoman".equals(f)) return "I";
            if ("lowerRoman".equals(f)) return "i";
            return "1";
        }

        // ---------------------------------------------------------------- table

        String renderTable(Element tbl, Ctx ctx) {
            tableCount++;
            Element tblPr = firstChild(tbl, "tblPr");
            Map<String, Element> tblProps = mergedProps("tblPr", null, tblPr);
            StringBuilder style = new StringBuilder();
            Element tblW = tblProps.get("tblW");
            if (tblW != null && "pct".equals(attr(tblW, "type"))) {
                int v = parseInt(attr(tblW, "w"), 5000);
                style.append("width:").append(fmt(v / 50.0)).append("%;");
            }
            Element tblJc = tblProps.get("jc");
            if (tblJc != null) {
                String jc = attr(tblJc, "val");
                if ("center".equals(jc)) style.append("margin-left:auto;margin-right:auto;");
                else if ("right".equals(jc)) style.append("margin-left:auto;margin-right:0;");
            }
            Element grid = firstChild(tbl, "tblGrid");
            List<Integer> cols = new ArrayList<>();
            if (grid != null) {
                for (Element gc : children(grid, "gridCol")) cols.add(Math.max(0, parseInt(attr(gc, "w"), 0)));
            }
            int colSum = 0;
            for (Integer c : cols) colSum += c;
            StringBuilder colgroup = new StringBuilder();
            if (colSum > 0) {
                colgroup.append("<colgroup>");
                for (Integer c : cols) {
                    colgroup.append("<col style=\"width:").append(fmt(c * 100.0 / colSum)).append("%\">");
                }
                colgroup.append("</colgroup>");
            }
            Element tblBorders = tblProps.get("tblBorders");
            Element cellMar = tblProps.get("tblCellMar");
            String padTop = "2", padRight = "4", padBottom = "2", padLeft = "4";
            if (cellMar != null) {
                padTop = edgePt(firstChild(cellMar, "top"), padTop);
                padRight = edgePt(firstChild(cellMar, "right"), padRight);
                padBottom = edgePt(firstChild(cellMar, "bottom"), padBottom);
                padLeft = edgePt(firstChild(cellMar, "left"), padLeft);
            }
            List<Element> rows = children(tbl, "tr");
            // Checkpoint 49: column order must follow the table direction.
            // w:bidiVisual is authoritative when present and on; documents
            // from other generators often lack it, so fall back to the
            // script of the cell text itself.
            boolean rtlTable = false;
            Element bidiVisual = tblProps.get("bidiVisual");
            if (bidiVisual != null) {
                String v = attr(bidiVisual, "val");
                rtlTable = !("0".equals(v) || "false".equalsIgnoreCase(v) || "off".equalsIgnoreCase(v));
            }
            if (!rtlTable) {
                StringBuilder cellText = new StringBuilder();
                for (Element tr : rows) {
                    for (Element tc : children(tr, "tc")) {
                        for (Element p : children(tc, "p")) cellText.append(paragraphPlainText(p)).append('\n');
                    }
                }
                String dir = RtlText.documentDirection(cellText.toString());
                rtlTable = "rtl".equals(dir) || "mixed".equals(dir);
            }
            StringBuilder out = new StringBuilder();
            out.append("<table");
            if (rtlTable) out.append(" dir=\"rtl\"");
            if (style.length() > 0) out.append(" style=\"").append(style).append("\"");
            out.append(">").append(colgroup);
            boolean inHead = false;
            boolean leading = true;
            for (int r = 0; r < rows.size(); r++) {
                Element tr = rows.get(r);
                Element trPr = firstChild(tr, "trPr");
                if (trPr != null && firstChild(trPr, "hidden") != null) continue;
                boolean headerRow = trPr != null && firstChild(trPr, "tblHeader") != null;
                if (headerRow && leading && !inHead) { out.append("<thead>"); inHead = true; }
                if (!headerRow) leading = false;
                if (inHead && !headerRow) { out.append("</thead><tbody>"); inHead = false; }
                StringBuilder trStyle = new StringBuilder();
                if (trPr != null) {
                    Element th = firstChild(trPr, "trHeight");
                    if (th != null) trStyle.append("height:").append(fmt(parseInt(attr(th, "val"), 0) / 20.0)).append("pt;");
                    if (firstChild(trPr, "cantSplit") != null) trStyle.append("break-inside:avoid;");
                }
                out.append("<tr");
                if (trStyle.length() > 0) out.append(" style=\"").append(trStyle).append("\"");
                out.append(">");
                int col = 0;
                for (Element tc : children(tr, "tc")) {
                    Element tcPr = firstChild(tc, "tcPr");
                    int gridSpan = 1;
                    String vMerge = "";
                    if (tcPr != null) {
                        Element gs = firstChild(tcPr, "gridSpan");
                        if (gs != null) gridSpan = Math.max(1, parseInt(attr(gs, "val"), 1));
                        Element vm = firstChild(tcPr, "vMerge");
                        if (vm != null) vMerge = attr(vm, "val");
                    }
                    if ("continue".equals(vMerge)) {
                        col += gridSpan;
                        continue;
                    }
                    int rowspan = 1;
                    if ("restart".equals(vMerge)) {
                        rowspan = countMergeSpan(rows, r, col) + 1;
                    }
                    StringBuilder cellStyle = new StringBuilder();
                    cellStyle.append("padding:").append(padTop).append("pt ").append(padRight)
                            .append("pt ").append(padBottom).append("pt ").append(padLeft).append("pt;");
                    if (tcPr != null) {
                        Element shd = firstChild(tcPr, "shd");
                        String fill = shd == null ? null : colorFrom(shd, "fill", "themeFill");
                        if (fill != null) cellStyle.append("background-color:").append(fill).append(";");
                        Element va = firstChild(tcPr, "vAlign");
                        if (va != null) {
                            String v = attr(va, "val");
                            if ("center".equals(v) || "bottom".equals(v)) cellStyle.append("vertical-align:").append(v).append(";");
                        }
                    }
                    Element tcBorders = tcPr == null ? null : firstChild(tcPr, "tcBorders");
                    appendBorder(cellStyle, "border-top", edgeFor(tcBorders, tblBorders, "top", r == 0 ? "top" : "insideH"));
                    appendBorder(cellStyle, "border-bottom", edgeFor(tcBorders, tblBorders, "bottom", r == rows.size() - 1 ? "bottom" : "insideH"));
                    appendBorder(cellStyle, "border-left", edgeFor(tcBorders, tblBorders, "left", col == 0 ? "left" : "insideV"));
                    appendBorder(cellStyle, "border-right", edgeFor(tcBorders, tblBorders, "right", "insideV"));
                    out.append("<td");
                    if (gridSpan > 1) out.append(" colspan=\"").append(gridSpan).append("\"");
                    if (rowspan > 1) out.append(" rowspan=\"").append(rowspan).append("\"");
                    out.append(" style=\"").append(cellStyle).append("\">");
                    out.append(renderBlocks(tc, ctx));
                    out.append("</td>");
                    col += gridSpan;
                }
                out.append("</tr>");
            }
            if (inHead) out.append("</thead>");
            out.append("</table>");
            return out.toString();
        }

        int countMergeSpan(List<Element> rows, int fromRow, int fromCol) {
            int span = 0;
            for (int r = fromRow + 1; r < rows.size(); r++) {
                int col = 0;
                boolean continued = false;
                for (Element tc : children(rows.get(r), "tc")) {
                    Element tcPr = firstChild(tc, "tcPr");
                    int gridSpan = 1;
                    String vMerge = "";
                    if (tcPr != null) {
                        Element gs = firstChild(tcPr, "gridSpan");
                        if (gs != null) gridSpan = Math.max(1, parseInt(attr(gs, "val"), 1));
                        Element vm = firstChild(tcPr, "vMerge");
                        if (vm != null) vMerge = attr(vm, "val");
                    }
                    if (col == fromCol && "continue".equals(vMerge)) continued = true;
                    col += gridSpan;
                    if (col > fromCol) break;
                }
                if (!continued) break;
                span++;
            }
            return span;
        }

        Element edgeFor(Element tcBorders, Element tblBorders, String edge, String tblEdge) {
            if (tcBorders != null) {
                Element e = firstChild(tcBorders, edge);
                if (e != null) return e;
            }
            if (tblBorders != null) {
                Element e = firstChild(tblBorders, tblEdge);
                if (e != null) return e;
                return firstChild(tblBorders, edge);
            }
            return null;
        }

        String edgePt(Element edge, String fallback) {
            if (edge == null) return fallback;
            if ("pct".equals(attr(edge, "type"))) return fallback;
            return fmt(parseInt(attr(edge, "w"), 0) / 20.0);
        }

        void appendBorder(StringBuilder style, String prop, Element edge) {
            if (edge == null) return;
            String css = borderCss(edge);
            if (css != null) style.append(prop).append(":").append(css).append(";");
        }

        String borderCss(Element edge) {
            String val = attr(edge, "val");
            if (val == null || val.isEmpty() || "none".equals(val) || "nil".equals(val)) return null;
            String cssStyle = "solid";
            if ("dashed".equals(val) || "dashSmallGap".equals(val)) cssStyle = "dashed";
            else if ("dotted".equals(val)) cssStyle = "dotted";
            else if ("double".equals(val)) cssStyle = "double";
            else if ("groove".equals(val)) cssStyle = "groove";
            else if ("ridge".equals(val)) cssStyle = "ridge";
            else if ("inset".equals(val)) cssStyle = "inset";
            else if ("outset".equals(val)) cssStyle = "outset";
            else if ("dashDotStroked".equals(val) || "threeDEmboss".equals(val) || "threeDEngrave".equals(val)) cssStyle = "dashed";
            double widthPt = parseInt(attr(edge, "sz"), 4) / 8.0;
            if (widthPt <= 0) widthPt = 0.5;
            StringBuilder b = new StringBuilder();
            b.append(fmt(widthPt)).append("pt ").append(cssStyle);
            String color = colorFrom(edge, "color", "themeColor");
            if (color != null) b.append(" ").append(color);
            return b.toString();
        }

        // ---------------------------------------------------------------- paragraph

        ParaOut renderParagraph(Element p, Ctx ctx) {
            paraCount++;
            ParaOut out = new ParaOut();
            Element pPr = firstChild(p, "pPr");
            String pStyleId = "";
            if (pPr != null) {
                Element ps = firstChild(pPr, "pStyle");
                if (ps != null) pStyleId = attr(ps, "val");
            }
            if (pStyleId.isEmpty()) pStyleId = defaultParaStyleId;
            Map<String, Element> merged = mergedProps("pPr", pStyleId, pPr);
            Element psEl = merged.get("pStyle");
            String effStyleId = psEl == null ? pStyleId : attr(psEl, "val");
            if (effStyleId.isEmpty()) effStyleId = pStyleId;
            ctxStyleId.set(effStyleId);
            StringBuilder style = new StringBuilder();
            String jc = merged.containsKey("jc") ? attr(merged.get("jc"), "val") : "";
            // Checkpoint 47: direction must never depend on a single DOCX flag.
            // A paragraph that is Persian in fact but lacks <w:bidi> (documents
            // written by other tools, and older app output) was rendered
            // left-aligned — the user's «گفتم از راست به چپ بنویس» complaint.
            String paragraphText = paragraphPlainText(p);
            docText.append(paragraphText).append('\n');
            boolean rtlFromText = !merged.containsKey("bidi") && RtlText.paragraphIsRtl(paragraphText);
            boolean rtl = merged.containsKey("bidi") || rtlFromText;
            if ("center".equals(jc)) style.append("text-align:center;");
            else if ("right".equals(jc)) style.append("text-align:right;");
            else if ("both".equals(jc) || "distribute".equals(jc)) style.append("text-align:justify;");
            else if ("left".equals(jc)) style.append("text-align:left;");
            else if (rtl) style.append("text-align:right;");
            if (rtl) {
                out.dir = "rtl";
                style.append("direction:rtl;");
            }
            Element ind = merged.get("ind");
            if (ind != null) {
                int left = parseInt(attr(ind, "left"), 0);
                int right = parseInt(attr(ind, "right"), 0);
                int first = parseInt(attr(ind, "firstLine"), 0);
                int hanging = parseInt(attr(ind, "hanging"), 0);
                if (left != 0) style.append("margin-left:").append(fmt(left / 20.0)).append("pt;");
                if (right != 0) style.append("margin-right:").append(fmt(right / 20.0)).append("pt;");
                if (first != 0) style.append("text-indent:").append(fmt(first / 20.0)).append("pt;");
                else if (hanging != 0) style.append("text-indent:-").append(fmt(hanging / 20.0)).append("pt;");
            }
            Element spacing = merged.get("spacing");
            if (spacing != null) {
                int before = parseInt(attr(spacing, "before"), 0);
                int after = parseInt(attr(spacing, "after"), 0);
                if (before != 0) style.append("margin-top:").append(fmt(before / 20.0)).append("pt;");
                if (after != 0) style.append("margin-bottom:").append(fmt(after / 20.0)).append("pt;");
                String lineRule = attr(spacing, "lineRule");
                int line = parseInt(attr(spacing, "line"), 0);
                if (line > 0) {
                    if ("exact".equals(lineRule) || "atLeast".equals(lineRule)) {
                        style.append("line-height:").append(fmt(line / 20.0)).append("pt;");
                    } else {
                        style.append("line-height:").append(fmt(line / 240.0)).append(";");
                    }
                }
            }
            Element shd = merged.get("shd");
            if (shd != null) {
                String fill = colorFrom(shd, "fill", "themeFill");
                if (fill != null) style.append("background-color:").append(fill).append(";");
            }
            Element pBdr = merged.get("pBdr");
            if (pBdr != null) {
                appendBorder(style, "border-top", firstChild(pBdr, "top"));
                appendBorder(style, "border-bottom", firstChild(pBdr, "bottom"));
                appendBorder(style, "border-left", firstChild(pBdr, "left"));
                appendBorder(style, "border-right", firstChild(pBdr, "right"));
            }
            if (merged.containsKey("pageBreakBefore")) style.append("break-before:page;");
            if (merged.containsKey("keepNext")) style.append("break-after:avoid;");
            Element numPr = merged.get("numPr");
            if (numPr != null) {
                Element numIdEl = firstChild(numPr, "numId");
                Element ilvlEl = firstChild(numPr, "ilvl");
                int numId = numIdEl == null ? -1 : parseInt(attr(numIdEl, "val"), -1);
                if (numId >= 0) {
                    out.list = true;
                    out.numId = numId;
                    out.ilvl = ilvlEl == null ? 0 : Math.max(0, parseInt(attr(ilvlEl, "val"), 0));
                }
            }
            if (pPr != null && firstChild(pPr, "sectPr") != null) out.sectionBreakAfter = true;
            String inner = renderInline(p, ctx);
            out.inner = inner.isEmpty() ? "&nbsp;" : inner;
            out.html = "<p"
                    + (out.dir.isEmpty() ? "" : " dir=\"" + out.dir + "\"")
                    + (style.length() > 0 ? " style=\"" + style + "\"" : "")
                    + ">" + out.inner + "</p>";
            ctxStyleId.set("");
            return out;
        }

        /** All paragraph text, used to decide the body-level direction. */
        final StringBuilder docText = new StringBuilder();

        /** Plain text of one w:p (runs, tabs and breaks), for direction detection. */
        String paragraphPlainText(Element p) {
            StringBuilder sb = new StringBuilder();
            NodeList nodes = p.getElementsByTagNameNS("*", "t");
            for (int i = 0; i < nodes.getLength(); i++) {
                Node n = nodes.item(i);
                if (n.getTextContent() != null) sb.append(n.getTextContent());
            }
            if (sb.length() == 0) {
                NodeList breaks = p.getElementsByTagNameNS("*", "br");
                if (breaks.getLength() > 0) sb.append(' ');
            }
            return sb.toString();
        }

        final ThreadLocal<String> ctxStyleId = new ThreadLocal<String>() {
            @Override protected String initialValue() { return ""; }
        };

        // ---------------------------------------------------------------- inline

        String renderInline(Element container, Ctx ctx) {
            StringBuilder out = new StringBuilder();
            for (Element child : childElements(container)) {
                out.append(renderInlineNode(child, ctx));
            }
            return out.toString();
        }

        String renderInlineNode(Element el, Ctx ctx) {
            String ln = local(el);
            switch (ln) {
                case "pPr":
                case "proofErr":
                case "permStart":
                case "permEnd":
                case "bookmarkEnd":
                    return "";
                case "del":
                case "moveFrom":
                case "customXmlDelRangeStart":
                case "customXmlDelRangeEnd":
                    return "";
                case "r":
                    return renderRun(el, ctx);
                case "hyperlink": {
                    String inner = renderInline(el, ctx);
                    String rid = el.getAttributeNS(R, "id");
                    if (rid == null || rid.isEmpty()) rid = attr(el, "id");
                    Rel rel = rid == null || rid.isEmpty() ? null : ctx.rels.get(rid);
                    if (rel != null && rel.external) {
                        return "<a href=\"" + escAttr(rel.target) + "\">" + inner + "</a>";
                    }
                    String anchor = attr(el, "anchor");
                    if (!anchor.isEmpty()) {
                        return "<a href=\"#" + escAttr(anchor.replaceAll("[^A-Za-z0-9_\\-]", "_")) + "\">" + inner + "</a>";
                    }
                    return inner;
                }
                case "bookmarkStart": {
                    String name = attr(el, "name");
                    if (name != null && name.matches("[A-Za-z0-9_\\-]{1,64}") && !name.startsWith("_")) {
                        return "<span id=\"" + escAttr(name) + "\"></span>";
                    }
                    return "";
                }
                case "drawing":
                case "pict":
                    return renderDrawing(el, ctx);
                case "oMath":
                case "oMathPara": {
                    String text = mathText(el);
                    return text.isEmpty() ? "" : "<span class=\"math\">" + esc(text) + "</span>";
                }
                case "object": {
                    NodeList blips = el.getElementsByTagNameNS("*", "blip");
                    if (blips.getLength() > 0) return renderDrawing(el, ctx);
                    return "";
                }
                case "AlternateContent": {
                    Element choice = firstChild(el, "Choice");
                    if (choice != null) return renderInline(choice, ctx);
                    Element fallback = firstChild(el, "Fallback");
                    return fallback == null ? "" : renderInline(fallback, ctx);
                }
                default: {
                    // ins, smartTag, sdt/sdtContent, fldSimple, customXml, moveTo, range markers:
                    // recurse so contained runs still render; del-like names handled above.
                    if (el.getElementsByTagNameNS("*", "r").getLength() > 0
                            || el.getElementsByTagNameNS("*", "drawing").getLength() > 0
                            || el.getElementsByTagNameNS("*", "pict").getLength() > 0) {
                        return renderInline(el, ctx);
                    }
                    return "";
                }
            }
        }

        String mathText(Element el) {
            StringBuilder b = new StringBuilder();
            NodeList ts = el.getElementsByTagNameNS("*", "t");
            for (int i = 0; i < ts.getLength(); i++) b.append(ts.item(i).getTextContent());
            return b.toString();
        }

        String renderRun(Element r, Ctx ctx) {
            Element directRPr = firstChild(r, "rPr");
            String pStyleId = ctxStyleId.get();
            Map<String, Element> merged = mergedProps("rPr", pStyleId, directRPr);
            if (merged.containsKey("vanish")) return "";
            StringBuilder content = new StringBuilder();
            StringBuilder rawText = new StringBuilder();
            boolean needPre = false;
            collectRunContent(r, ctx, content, rawText);
            if (content.length() == 0) return "";
            if (rawText.indexOf("\t") >= 0) needPre = true;
            String text = rawText.toString();
            for (int i = 0; i < text.length(); i++) {
                char ch = text.charAt(i);
                if (ch == ' ') {
                    boolean significant = i == 0 || i == text.length() - 1
                            || (i + 1 < text.length() && text.charAt(i + 1) == ' ')
                            || (i > 0 && text.charAt(i - 1) == ' ');
                    if (significant) needPre = true;
                }
            }
            StringBuilder style = new StringBuilder();
            if (boolOn(merged.get("b"))) style.append("font-weight:bold;");
            if (boolOn(merged.get("i"))) style.append("font-style:italic;");
            boolean underline = merged.containsKey("u") && !"none".equals(attr(merged.get("u"), "val"));
            boolean strike = boolOn(merged.get("strike")) || boolOn(merged.get("dstrike"));
            if (underline && strike) style.append("text-decoration:underline line-through;");
            else if (underline) style.append("text-decoration:underline;");
            else if (strike) style.append("text-decoration:line-through;");
            boolean complex = hasComplexScript(text);
            Element szEl = merged.get(complex ? "szCs" : "sz");
            if (szEl == null) szEl = merged.get(complex ? "sz" : "szCs");
            if (szEl != null) {
                double pt = parseInt(attr(szEl, "val"), 0) / 2.0;
                if (pt > 0) style.append("font-size:").append(fmt(pt)).append("pt;");
            }
            String color = colorFromEl(merged.get("color"));
            if (color != null) style.append("color:").append(color).append(";");
            Element fonts = merged.get("rFonts");
            if (fonts != null) {
                String font = complex ? firstNonEmpty(attr(fonts, "cs"), attr(fonts, "ascii"), attr(fonts, "hAnsi"), attr(fonts, "eastAsia"))
                        : firstNonEmpty(attr(fonts, "ascii"), attr(fonts, "hAnsi"), attr(fonts, "eastAsia"), attr(fonts, "cs"));
                String stack = fontStack(font);
                if (stack != null) style.append("font-family:").append(stack).append(";");
            }
            Element spacing = merged.get("spacing");
            if (spacing != null) {
                int v = parseInt(attr(spacing, "val"), 0);
                if (v != 0) style.append("letter-spacing:").append(fmt(v / 20.0)).append("pt;");
            }
            Element vert = merged.get("vertAlign");
            if (vert != null) {
                String v = attr(vert, "val");
                if ("superscript".equals(v)) style.append("vertical-align:super;font-size:70%;");
                else if ("subscript".equals(v)) style.append("vertical-align:sub;font-size:70%;");
            }
            if (merged.containsKey("caps")) style.append("text-transform:uppercase;");
            if (merged.containsKey("smallCaps")) style.append("font-variant:small-caps;");
            if (merged.containsKey("rtl")) style.append("direction:rtl;");
            Element pos = merged.get("position");
            if (pos != null) {
                int v = parseInt(attr(pos, "val"), 0);
                if (v != 0) style.append("position:relative;top:-").append(fmt(v / 2.0)).append("pt;");
            }
            if (needPre) style.append("white-space:pre-wrap;");
            if (style.length() == 0) return content.toString();
            return "<span style=\"" + style + "\">" + content + "</span>";
        }

        void collectRunContent(Element r, Ctx ctx, StringBuilder content, StringBuilder rawText) {
            for (Element child : childElements(r)) {
                String ln = local(child);
                if ("rPr".equals(ln)) continue;
                if ("t".equals(ln)) {
                    String t = child.getTextContent() == null ? "" : child.getTextContent();
                    rawText.append(t);
                    content.append(esc(t));
                } else if ("tab".equals(ln)) {
                    rawText.append('\t');
                    content.append('\t');
                } else if ("br".equals(ln)) {
                    String type = attr(child, "type");
                    if ("page".equals(type)) content.append("<span class=\"pb\"></span>");
                    else if ("column".equals(type)) content.append("<br>");
                    else content.append("<br>");
                } else if ("cr".equals(ln)) {
                    content.append("<br>");
                } else if ("drawing".equals(ln) || "pict".equals(ln)) {
                    content.append(renderDrawing(child, ctx));
                } else if ("sym".equals(ln)) {
                    String hex = attr(child, "char");
                    if (hex != null && hex.matches("[0-9A-Fa-f]{1,6}")) {
                        content.append("&#x").append(hex).append(";");
                    }
                } else if ("footnoteReference".equals(ln) || "endnoteReference".equals(ln)) {
                    boolean isFootnote = "footnoteReference".equals(ln);
                    String id = attr(child, "id");
                    String noteText = renderNoteText(id, isFootnote, ctx);
                    Map<String, String> sink = isFootnote ? footnotes : endnotes;
                    if (!sink.containsKey(id)) sink.put(id, noteText);
                    String key = (isFootnote ? "f:" : "e:") + id;
                    boolean separator = false;
                    for (String t : footnoteTypes) if (t.startsWith(key + ":")) separator = true;
                    if (!separator) content.append("<sup>").append(esc(id)).append("</sup>");
                } else if ("object".equals(ln)) {
                    content.append(renderDrawing(child, ctx));
                } else if ("dayShort".equals(ln) || "monthShort".equals(ln) || "yearShort".equals(ln)
                        || "dayLong".equals(ln) || "monthLong".equals(ln) || "yearLong".equals(ln)) {
                    // field placeholders without cached runs: nothing sensible to print
                }
            }
        }

        String renderDrawing(Element drawing, Ctx ctx) {
            Element txbx = firstDescendant(drawing, "txbxContent");
            if (txbx != null) {
                warn("textBoxesInlined", 1);
                return "<span class=\"txbx\">" + renderBlocks(txbx, ctx) + "</span>";
            }
            NodeList blips = drawing.getElementsByTagNameNS("*", "blip");
            String embedId = "";
            for (int i = 0; i < blips.getLength(); i++) {
                Element blip = (Element) blips.item(i);
                embedId = blip.getAttributeNS(R, "embed");
                if (embedId == null || embedId.isEmpty()) embedId = attr(blip, "embed");
                if (embedId == null || embedId.isEmpty()) embedId = attr(blip, "link");
                if (embedId != null && !embedId.isEmpty()) break;
            }
            if (embedId == null || embedId.isEmpty()) {
                NodeList imagedata = drawing.getElementsByTagNameNS("*", "imagedata");
                for (int i = 0; i < imagedata.getLength(); i++) {
                    Element idata = (Element) imagedata.item(i);
                    embedId = idata.getAttributeNS(R, "id");
                    if (embedId == null || embedId.isEmpty()) embedId = attr(idata, "id");
                    if (embedId != null && !embedId.isEmpty()) break;
                }
            }
            double widthPt = 0;
            double heightPt = 0;
            NodeList extents = drawing.getElementsByTagNameNS("*", "extent");
            if (extents.getLength() > 0) {
                Element ext = (Element) extents.item(0);
                widthPt = parseInt(ext.getAttribute("cx"), 0) / 12700.0;
                heightPt = parseInt(ext.getAttribute("cy"), 0) / 12700.0;
            }
            if (widthPt <= 0) {
                NodeList exts = drawing.getElementsByTagNameNS("*", "ext");
                if (exts.getLength() > 0) {
                    Element ext = (Element) exts.item(0);
                    widthPt = parseInt(ext.getAttribute("cx"), 0) / 12700.0;
                    heightPt = parseInt(ext.getAttribute("cy"), 0) / 12700.0;
                }
            }
            String alt = altText(drawing);
            if (embedId == null || embedId.isEmpty()) {
                warn("graphicsWithoutImage", 1);
                return alt.isEmpty() ? "" : "<span class=\"alt\">" + esc(alt) + "</span>";
            }
            Rel rel = ctx.rels.get(embedId);
            if (rel == null) {
                warn("imageRelMissing", 1);
                return alt.isEmpty() ? "" : "<span class=\"alt\">" + esc(alt) + "</span>";
            }
            if (rel.external) {
                return "<img src=\"" + escAttr(rel.target) + "\" alt=\"" + escAttr(alt) + "\">";
            }
            byte[] bytes = parts.get(rel.target);
            if (bytes == null || bytes.length == 0 || bytes.length > MAX_IMAGE_BYTES) {
                warn("imageTooLargeOrMissing", 1);
                return alt.isEmpty() ? "" : "<span class=\"alt\">" + esc(alt) + "</span>";
            }
            if (imageBytes + bytes.length > MAX_IMAGE_TOTAL) {
                warn("imageBudgetExceeded", 1);
                return alt.isEmpty() ? "" : "<span class=\"alt\">" + esc(alt) + "</span>";
            }
            imageBytes += bytes.length;
            imageCount++;
            String mime = mimeFor(rel.target);
            StringBuilder style = new StringBuilder();
            double contentWidthPt = Math.max(72.0, pageWidthTwips / 20.0 - (marginLeftTwips + marginRightTwips) / 20.0);
            if (widthPt > 0 && heightPt > 0 && widthPt <= contentWidthPt) {
                style.append("width:").append(fmt(widthPt)).append("pt;height:").append(fmt(heightPt)).append("pt;");
            } else if (widthPt > 0) {
                style.append("width:").append(fmt(widthPt)).append("pt;max-width:100%;height:auto;");
            } else {
                style.append("max-width:100%;height:auto;");
            }
            String img = "<img src=\"data:" + mime + ";base64," + base64(bytes)
                    + "\" alt=\"" + escAttr(alt) + "\" style=\"" + style + "\">";
            String anchorAlign = anchorAlign(drawing);
            if ("left".equals(anchorAlign)) {
                warn("floatingImagesInlined", 1);
                return "<span style=\"float:left\">" + img + "</span>";
            }
            if ("right".equals(anchorAlign)) {
                warn("floatingImagesInlined", 1);
                return "<span style=\"float:right\">" + img + "</span>";
            }
            if ("center".equals(anchorAlign)) {
                warn("floatingImagesInlined", 1);
                return "<span style=\"display:block;text-align:center\">" + img + "</span>";
            }
            return img;
        }

        String anchorAlign(Element drawing) {
            NodeList anchors = drawing.getElementsByTagNameNS("*", "anchor");
            if (anchors.getLength() == 0) return "";
            Element anchor = (Element) anchors.item(0);
            Element posH = firstChild(anchor, "positionH");
            if (posH == null) return "";
            Element align = firstChild(posH, "align");
            return align == null ? "" : align.getTextContent().trim();
        }

        String altText(Element drawing) {
            NodeList docs = drawing.getElementsByTagNameNS("*", "docPr");
            if (docs.getLength() > 0) {
                Element d = (Element) docs.item(0);
                String descr = d.getAttribute("descr");
                if (descr != null && !descr.trim().isEmpty()) return descr.trim();
                String name = d.getAttribute("name");
                if (name != null && !name.trim().isEmpty()) return name.trim();
            }
            return "";
        }

        // ---------------------------------------------------------------- styles merge

        Map<String, Element> mergedProps(String kind, String styleId, Element direct) {
            Map<String, Element> out = new LinkedHashMap<>();
            Element defaults = "rPr".equals(kind) ? docDefaultsRPr : "pPr".equals(kind) ? docDefaultsPPr : null;
            applyProps(out, defaults);
            List<StyleDef> chain = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            String cur = styleId;
            int guard = 0;
            while (cur != null && !cur.isEmpty() && guard++ < 24 && seen.add(cur)) {
                StyleDef def = styles.get(cur);
                if (def == null) break;
                chain.add(def);
                cur = def.basedOn;
            }
            for (int i = chain.size() - 1; i >= 0; i--) {
                StyleDef def = chain.get(i);
                applyProps(out, "rPr".equals(kind) ? def.rPr : "pPr".equals(kind) ? def.pPr : def.tblPr);
            }
            if ("rPr".equals(kind) && direct != null) {
                Element rStyle = firstChild(direct, "rStyle");
                if (rStyle != null) {
                    String charStyleId = attr(rStyle, "val");
                    StyleDef cs = styles.get(charStyleId);
                    if (cs != null) applyProps(out, cs.rPr);
                }
            }
            applyProps(out, direct);
            return out;
        }

        void applyProps(Map<String, Element> map, Element props) {
            if (props == null) return;
            for (Element child : childElements(props)) {
                map.put(local(child), child);
            }
        }

        // ---------------------------------------------------------------- html assembly

        String assembleHtml(String bodyHtml, String headerHtml, String footerHtml) {
            String defaultFont = "'Calibri','Vazirmatn','Tahoma',sans-serif";
            String defaultSize = "11";
            if (docDefaultsRPr != null) {
                Element fonts = firstChild(docDefaultsRPr, "rFonts");
                if (fonts != null) {
                    String stack = fontStack(firstNonEmpty(attr(fonts, "ascii"), attr(fonts, "hAnsi"), attr(fonts, "eastAsia")));
                    if (stack != null) defaultFont = stack;
                }
                Element sz = firstChild(docDefaultsRPr, "sz");
                if (sz != null) {
                    int v = parseInt(attr(sz, "val"), 0);
                    if (v > 0) defaultSize = fmt(v / 2.0);
                }
            }
            String title = documentTitle();
            StringBuilder h = new StringBuilder();
            h.append("<!DOCTYPE html><html><head><meta charset=\"utf-8\">");
            if (!title.isEmpty()) h.append("<title>").append(esc(title)).append("</title>");
            h.append("<style>");
            h.append("html,body{margin:0;padding:0}");
            h.append("body{font-family:").append(defaultFont).append(";font-size:").append(defaultSize)
                    .append("pt;color:#000000;line-height:1.15;-webkit-print-color-adjust:exact;print-color-adjust:exact}");
            h.append("p{margin:0}");
            h.append("table{border-collapse:collapse;width:100%;table-layout:fixed}");
            h.append("td{overflow:hidden}");
            h.append("img{max-width:100%}");
            h.append("a{color:#0563C1;text-decoration:underline}");
            h.append("sup{font-size:70%}");
            h.append(".pb{display:block;break-after:page;height:0}");
            h.append(".hd,.ft{left:0;right:0}");
            h.append(".bl{list-style:none;padding-left:0;margin-top:0;margin-bottom:0}");
            h.append(".bl li::before{content:attr(data-m)}");
            h.append(".math{font-style:italic}");
            h.append(".notes{font-size:85%}");
            h.append(".alt{color:#555555;font-style:italic}");
            // Document-level direction: WebKit justifies and orders neutral runs
            // (numbers, punctuation, parentheses) by the inherited direction, so
            // the body itself must state it for a Persian document.
            String bodyDir = "";
            String docDir = RtlText.documentDirection(docText.toString());
            if ("rtl".equals(docDir) || "mixed".equals(docDir)) bodyDir = " dir=\"rtl\"";
            h.append("</style></head><body").append(bodyDir).append(">");
            h.append(headerHtml == null ? "" : headerHtml);
            h.append(bodyHtml);
            h.append(footerHtml == null ? "" : footerHtml);
            h.append("</body></html>");
            return h.toString();
        }

        String documentTitle() {
            Document d = parsePartXml("docProps/core.xml");
            if (d == null) return "";
            Element t = firstDescendant(d.getDocumentElement(), "title");
            if (t == null) return "";
            String text = t.getTextContent();
            return text == null ? "" : text.trim();
        }

        // ---------------------------------------------------------------- formatting utils

        String colorFromEl(Element el) {
            if (el == null) return null;
            return colorFrom(el, "val", "themeColor");
        }

        String colorFrom(Element el, String directAttr, String themeAttr) {
            if (el == null) return null;
            String hex = null;
            String direct = attr(el, directAttr);
            if (direct != null && direct.matches("[0-9A-Fa-f]{6}")) hex = direct.toUpperCase(Locale.ROOT);
            if (hex == null && !"auto".equals(direct)) {
                String theme = attr(el, themeAttr);
                if (theme != null && !theme.isEmpty()) hex = themeColors.get(theme);
            }
            if (hex == null) return null;
            int r = Integer.parseInt(hex.substring(0, 2), 16);
            int g = Integer.parseInt(hex.substring(2, 4), 16);
            int b = Integer.parseInt(hex.substring(4, 6), 16);
            String tintS = firstNonEmpty(attr(el, "tint"), attr(el, "themeTint"));
            String shadeS = firstNonEmpty(attr(el, "shade"), attr(el, "themeShade"));
            if (!tintS.isEmpty()) {
                double t = parseInt(tintS, 0) / 100000.0;
                if (t > 0) {
                    r = (int) Math.round(r + (255 - r) * Math.min(1.0, t));
                    g = (int) Math.round(g + (255 - g) * Math.min(1.0, t));
                    b = (int) Math.round(b + (255 - b) * Math.min(1.0, t));
                }
            }
            if (!shadeS.isEmpty()) {
                double s = parseInt(shadeS, 0) / 100000.0;
                if (s > 0) {
                    double f = 1.0 - Math.min(1.0, s);
                    r = (int) Math.round(r * f);
                    g = (int) Math.round(g * f);
                    b = (int) Math.round(b * f);
                }
            }
            return String.format(Locale.US, "#%02X%02X%02X", r, g, b);
        }

        String fontStack(String font) {
            if (font == null || font.trim().isEmpty()) return null;
            String name = font.trim().replace("'", "");
            String lower = name.toLowerCase(Locale.ROOT);
            String generic;
            if (lower.contains("courier") || lower.contains("consolas") || lower.contains("mono")) generic = "monospace";
            else if (lower.contains("times") || lower.contains("georgia") || lower.contains("garamond")
                    || lower.contains("cambria") || lower.contains("serif") || lower.contains("naskh")
                    || lower.contains("nastaliq") || lower.contains("b nazanin") || lower.contains("mitra")) generic = "serif";
            else generic = "sans-serif";
            boolean arabicCapable = lower.contains("arabic") || lower.contains("naskh") || lower.contains("nastaliq")
                    || lower.contains("vazir") || lower.contains("tahoma") || lower.contains("arial")
                    || lower.contains("times") || lower.contains("b nazanin") || lower.contains("mitra");
            String stack = "'" + name + "'," + generic;
            if (arabicCapable && !lower.contains("vazir") && !lower.contains("nastaliq")) {
                stack = "'" + name + "','Vazirmatn','Tahoma'," + generic;
            }
            return stack;
        }

        static boolean hasComplexScript(String text) {
            if (text == null) return false;
            for (int i = 0; i < text.length(); i++) {
                int cp = text.codePointAt(i);
                if ((cp >= 0x0590 && cp <= 0x08FF) || (cp >= 0xFB50 && cp <= 0xFEFF)
                        || (cp >= 0x3040 && cp <= 0x30FF) || (cp >= 0x4E00 && cp <= 0x9FFF)) return true;
                if (Character.isSupplementaryCodePoint(cp)) i++;
            }
            return false;
        }

        static String mimeFor(String path) {
            String lower = path.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".png")) return "image/png";
            if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
            if (lower.endsWith(".gif")) return "image/gif";
            if (lower.endsWith(".bmp")) return "image/bmp";
            if (lower.endsWith(".webp")) return "image/webp";
            if (lower.endsWith(".svg")) return "image/svg+xml";
            if (lower.endsWith(".tif") || lower.endsWith(".tiff")) return "image/tiff";
            return "application/octet-stream";
        }

        static String base64(byte[] data) {
            char[] table = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();
            StringBuilder out = new StringBuilder((data.length + 2) / 3 * 4);
            int i = 0;
            while (i + 3 <= data.length) {
                int v = ((data[i] & 0xff) << 16) | ((data[i + 1] & 0xff) << 8) | (data[i + 2] & 0xff);
                out.append(table[(v >> 18) & 63]).append(table[(v >> 12) & 63])
                        .append(table[(v >> 6) & 63]).append(table[v & 63]);
                i += 3;
            }
            int rem = data.length - i;
            if (rem == 1) {
                int v = (data[i] & 0xff) << 16;
                out.append(table[(v >> 18) & 63]).append(table[(v >> 12) & 63]).append("==");
            } else if (rem == 2) {
                int v = ((data[i] & 0xff) << 16) | ((data[i + 1] & 0xff) << 8);
                out.append(table[(v >> 18) & 63]).append(table[(v >> 12) & 63]).append(table[(v >> 6) & 63]).append('=');
            }
            return out.toString();
        }
    }

    // ---------------------------------------------------------------- dom helpers

    static String local(Node n) {
        if (n == null) return "";
        String ln = n.getLocalName();
        if (ln != null) return ln;
        String name = n.getNodeName();
        int colon = name.indexOf(':');
        return colon >= 0 ? name.substring(colon + 1) : name;
    }

    static List<Element> childElements(Node parent) {
        List<Element> out = new ArrayList<>();
        if (parent == null) return out;
        NodeList kids = parent.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            Node n = kids.item(i);
            if (n.getNodeType() == Node.ELEMENT_NODE) out.add((Element) n);
        }
        return out;
    }

    static List<Element> children(Element parent, String name) {
        List<Element> out = new ArrayList<>();
        for (Element e : childElements(parent)) if (name.equals(local(e))) out.add(e);
        return out;
    }

    static Element firstChild(Element parent, String name) {
        if (parent == null) return null;
        for (Element e : childElements(parent)) if (name.equals(local(e))) return e;
        return null;
    }

    static Element firstDescendant(Node node, String name) {
        if (node == null) return null;
        if (node.getNodeType() == Node.ELEMENT_NODE && name.equals(local(node))) return (Element) node;
        NodeList kids = node.getChildNodes();
        for (int i = 0; i < kids.getLength(); i++) {
            Element found = firstDescendant(kids.item(i), name);
            if (found != null) return found;
        }
        return null;
    }

    static String attr(Element el, String name) {
        if (el == null || name == null) return "";
        String v = el.getAttributeNS(W, name);
        if (v != null && !v.isEmpty()) return v;
        v = el.getAttribute("w:" + name);
        if (v != null && !v.isEmpty()) return v;
        v = el.getAttribute(name);
        return v == null ? "" : v;
    }

    static int parseInt(String s, int fallback) {
        if (s == null) return fallback;
        try {
            return Integer.parseInt(s.trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    static boolean isOn(Element el, String name) {
        if (el == null) return false;
        for (Element child : childElements(el)) {
            if (name.equals(local(child))) return boolOn(child);
        }
        return false;
    }

    static boolean boolOn(Element el) {
        if (el == null) return false;
        String v = attr(el, "val");
        if (v == null || v.isEmpty()) return true;
        String lower = v.toLowerCase(Locale.ROOT);
        return !("false".equals(lower) || "0".equals(lower) || "off".equals(lower) || "none".equals(lower));
    }

    static String firstNonEmpty(String... values) {
        for (String v : values) if (v != null && !v.isEmpty()) return v;
        return "";
    }

    static int twipsToMils(int twips) {
        return Math.max(0, (int) Math.round(twips * 1000.0 / 1440.0));
    }

    static String fmt(double v) {
        String s = String.format(Locale.US, "%.2f", v);
        if (s.contains(".")) {
            s = s.replaceAll("0+$", "");
            if (s.endsWith(".")) s = s.substring(0, s.length() - 1);
        }
        return s.equals("-0") ? "0" : s;
    }

    static String esc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static String escAttr(String s) {
        if (s == null) return "";
        return esc(s).replace("\"", "&quot;");
    }
}
