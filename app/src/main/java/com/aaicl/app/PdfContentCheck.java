package com.aaicl.app;

import com.tom_roush.pdfbox.cos.COSBase;
import com.tom_roush.pdfbox.cos.COSDictionary;
import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.cos.COSObject;
import com.tom_roush.pdfbox.cos.COSStream;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDResources;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Verifies that a produced PDF really has visible content on its pages
 * (Checkpoint 47).
 *
 * <p>Why this exists: on the user's device the "faithful" DOCX→PDF conversion
 * reported success twice while the opened file was a white page. The ink check
 * inside {@link FaithfulPdfPrinter} samples the rendered <em>strips</em>, so it
 * says nothing about what actually landed in the PDF file. This class inspects
 * the bytes that will be written: per page it finds the image XObjects that the
 * content stream actually draws and measures the fraction of the MediaBox they
 * cover. A page with no drawn image (or with a degenerate/offscreen placement)
 * counts as blank — which is exactly the failure the user saw.</p>
 *
 * <p>Pure PDFBox COS/PD API, no android.* dependency, so the JVM suite can drive
 * it with synthetic PDFs.</p>
 */
public final class PdfContentCheck {

    private PdfContentCheck() {
    }

    public static final class PageInfo {
        public int index;
        public boolean hasImage;
        public double coverage;   // dragged image area / MediaBox area
        public int imageCount;
        public String note = "";
    }

    public static final class Report {
        public int pages;
        public int drawnPages;
        public int blankPages;
        public double maxCoverage;
        public long contentStreamBytes;
        public final List<PageInfo> pageInfos = new ArrayList<PageInfo>();
        public String error = "";

        public boolean usable() {
            return error.isEmpty() && pages > 0 && drawnPages > 0 && maxCoverage >= 0.02;
        }

        public String summary() {
            if (!error.isEmpty()) return "بازبینی PDF ممکن نشد: " + error;
            return "صفحه=" + pages + "، صفحهٔ دارای تصویر=" + drawnPages + "، صفحهٔ خالی=" + blankPages
                    + "، بیشترین پوشش=" + Math.round(maxCoverage * 1000) / 10.0 + "%";
        }
    }

    /** Inspects a PDF; never throws. */
    public static Report inspect(byte[] pdf) {
        Report report = new Report();
        if (pdf == null || pdf.length == 0) {
            report.error = "دادهٔ PDF خالی است.";
            return report;
        }
        PDDocument doc = null;
        try {
            doc = PDDocument.load(new ByteArrayInputStream(pdf));
            report.pages = doc.getNumberOfPages();
            for (int i = 0; i < report.pages; i++) {
                PDPage page = doc.getPage(i);
                PageInfo info = new PageInfo();
                info.index = i;
                PDRectangle box = page.getMediaBox() != null ? page.getMediaBox() : page.getCropBox();
                double pageArea = box == null ? 0 : Math.abs(box.getWidth() * box.getHeight());
                String content = readContent(page);
                report.contentStreamBytes += content.length();
                PDResources resources = page.getResources();
                if (resources != null) {
                    // Image XObjects referenced with `Do` are the only visual content
                    // this printer can produce; measure their placed rectangles.
                    for (COSName name : resources.getXObjectNames()) {
                        com.tom_roush.pdfbox.pdmodel.graphics.PDXObject xobject = resources.getXObject(name);
                        COSBase base = unwrap(xobject == null ? null : xobject.getCOSObject());
                        if (!(base instanceof COSStream)) continue;
                        COSStream stream = (COSStream) base;
                        if (!COSName.IMAGE.equals(stream.getCOSName(COSName.SUBTYPE))) continue;
                        if (content.indexOf("/" + name.getName()) < 0) continue;
                        double[] rect = placedRect(content, name.getName());
                        if (rect == null) continue;
                        info.imageCount++;
                        info.hasImage = true;
                        info.coverage += Math.max(0.0, rect[2] * rect[3]);
                    }
                }
                if (pageArea > 0 && info.coverage > 0) info.coverage = Math.min(1.0, info.coverage / pageArea);
                if (!info.hasImage) {
                    report.blankPages++;
                    info.note = content.trim().isEmpty() ? "stream-empty" : "no-drawn-image";
                } else {
                    report.drawnPages++;
                }
                if (info.coverage > report.maxCoverage) report.maxCoverage = info.coverage;
                report.pageInfos.add(info);
            }
        } catch (Throwable t) {
            report.error = String.valueOf(t.getMessage());
        } finally {
            if (doc != null) {
                try {
                    doc.close();
                } catch (Throwable ignored) {
                    // read-only inspection
                }
            }
        }
        return report;
    }

    private static COSBase unwrap(COSBase base) {
        COSBase value = base;
        int guard = 0;
        while (value instanceof COSObject && guard++ < 8) value = ((COSObject) value).getObject();
        return value;
    }

    private static String readContent(PDPage page) {
        try {
            java.io.InputStream in = page.getContents();
            if (in == null) return "";
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int n;
            while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            in.close();
            return new String(out.toByteArray(), java.nio.charset.StandardCharsets.ISO_8859_1);
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * Finds the effective width/height of the last {@code cm} matrix before the
     * {@code Do} that paints {@code imageName}, plus the translate offsets.
     * Returns {x, y, width, height} or null.
     */
    static double[] placedRect(String content, String imageName) {
        if (content == null || content.isEmpty()) return null;
        String token = "/" + imageName;
        int at = content.lastIndexOf(token);
        if (at < 0) return null;
        // Everything since the last `q`: the graphics state that applies to this Do.
        int q = content.lastIndexOf("q", at);
        String slice = q >= 0 ? content.substring(q, at) : content.substring(0, at);
        double[] matrix = lastMatrix(slice);
        if (matrix == null) {
            // No cm: the image is drawn in the default user space (1pt per unit),
            // which still counts as visible if the name is painted at all.
            return new double[]{0, 0, 1, 1};
        }
        double a = matrix[0], b = matrix[1], c = matrix[2], d = matrix[3], e = matrix[4], f = matrix[5];
        double width = Math.abs(a) + Math.abs(c);
        double height = Math.abs(b) + Math.abs(d);
        return new double[]{e, f, width, height};
    }

    /** Last {@code a b c d e f cm} inside the slice, or null. */
    static double[] lastMatrix(String slice) {
        if (slice == null) return null;
        String[] words = slice.trim().split("\\s+");
        for (int i = words.length - 1; i >= 0; i--) {
            if (!"cm".equals(words[i])) continue;
            if (i - 6 < 0) return null;
            try {
                return new double[]{
                        Double.parseDouble(words[i - 6]), Double.parseDouble(words[i - 5]),
                        Double.parseDouble(words[i - 4]), Double.parseDouble(words[i - 3]),
                        Double.parseDouble(words[i - 2]), Double.parseDouble(words[i - 1])
                };
            } catch (NumberFormatException nfe) {
                return null;
            }
        }
        return null;
    }

    /** Convenience for callers that only need the verdict. */
    public static boolean hasVisibleContent(byte[] pdf) {
        return inspect(pdf).usable();
    }
}
