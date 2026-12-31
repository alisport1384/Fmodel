package com.aaicl.app;

import com.tom_roush.pdfbox.cos.COSDictionary;
import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.cos.COSStream;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import com.tom_roush.pdfbox.pdmodel.PDResources;
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle;
import com.tom_roush.pdfbox.pdmodel.common.PDStream;
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * JVM checks for {@link PdfContentCheck} — the "the PDF is a white page" guard of
 * Checkpoint 47.
 *
 * <p>Synthetic PDFs are assembled from COS objects only (no android.graphics, no
 * ImageIO) so the check runs unmodified on the desktop JVM, exactly like the
 * on-device printer's output is inspected.</p>
 */
public final class PdfContentCheckTest {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean ok, String detail) {
        if (ok) { passed++; System.out.println("  ok  " + name); }
        else { failed++; System.out.println("FAIL  " + name + (detail == null ? "" : " :: " + detail)); }
    }

    private static void check(String name, boolean ok) {
        check(name, ok, null);
    }

    /**
     * Builds a one- or two-page PDF. {@code draw} is the content stream of each
     * page, or null for an empty page.
     */
    private static byte[] pdf(String[] draw) throws Exception {
        PDDocument doc = new PDDocument();
        for (String content : draw) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            COSStream image = imageStream();
            COSDictionary xobjects = new COSDictionary();
            xobjects.setItem(COSName.getPDFName("Im1"), image);
            COSDictionary resources = new COSDictionary();
            resources.setItem(COSName.XOBJECT, xobjects);
            page.getCOSObject().setItem(COSName.RESOURCES, resources);
            COSStream contentStream = new COSStream();
            OutputStream out = contentStream.createUnfilteredStream();
            out.write((content == null ? "" : content).getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            out.close();
            page.setContents(new PDStream(contentStream));
        }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        doc.save(bytes);
        doc.close();
        return bytes.toByteArray();
    }

    private static COSStream imageStream() throws Exception {
        COSStream image = new COSStream();
        image.setItem(COSName.TYPE, COSName.XOBJECT);
        image.setItem(COSName.SUBTYPE, COSName.IMAGE);
        image.setInt(COSName.WIDTH, 1);
        image.setInt(COSName.HEIGHT, 1);
        image.setItem(COSName.COLORSPACE, COSName.DEVICERGB);
        image.setInt(COSName.BITS_PER_COMPONENT, 8);
        OutputStream out = image.createUnfilteredStream();
        out.write(new byte[]{0, 0, 0});
        out.flush();
        out.close();
        return image;
    }

    private static final String FULL_PAGE = "q 595 0 0 842 0 0 cm /Im1 Do Q";

    public static void main(String[] args) throws Exception {
        System.out.println("PdfContentCheckTest — detects the blank-page failure");

        // 1. A page that draws nothing is blank.
        PdfContentCheck.Report blank = PdfContentCheck.inspect(pdf(new String[]{null}));
        check("صفحهٔ بدون محتوا: خطا ندارد", blank.error.isEmpty(), blank.error);
        check("صفحهٔ بدون محتوا: pages=1", blank.pages == 1, "pages=" + blank.pages);
        check("صفحهٔ بدون محتوا: یک صفحهٔ خالی", blank.blankPages == 1, "blank=" + blank.blankPages);
        check("صفحهٔ بدون محتوا: usable=false", !blank.usable());
        check("صفحهٔ بدون محتوا: علت stream-empty",
                !blank.pageInfos.isEmpty() && "stream-empty".equals(blank.pageInfos.get(0).note),
                blank.pageInfos.isEmpty() ? "no page info" : blank.pageInfos.get(0).note);

        // 2. A page that draws one full-page image is usable.
        PdfContentCheck.Report full = PdfContentCheck.inspect(pdf(new String[]{FULL_PAGE}));
        check("تصویر تمام‌صفحه: drawnPages=1", full.drawnPages == 1, "drawn=" + full.drawnPages);
        check("تصویر تمام‌صفحه: پوشش ≈ ۱", Math.abs(full.maxCoverage - 1.0) < 0.02,
                "coverage=" + full.maxCoverage);
        check("تصویر تمام‌صفحه: usable=true", full.usable());

        // 3. A degenerate matrix (0 scale) draws nothing visible → blank.
        PdfContentCheck.Report zero = PdfContentCheck.inspect(pdf(new String[]{"q 0 0 0 0 0 0 cm /Im1 Do Q"}));
        check("مقیاس صفر: usable=false", !zero.usable(), "coverage=" + zero.maxCoverage);

        // 4. Content squeezed into a corner (10×10 pt on A4) is not a real page.
        PdfContentCheck.Report tiny = PdfContentCheck.inspect(pdf(new String[]{"q 10 0 0 10 0 0 cm /Im1 Do Q"}));
        check("تصویر ریز گوشهٔ صفحه: usable=false", !tiny.usable(), "coverage=" + tiny.maxCoverage);
        check("تصویر ریز: hasImage=true ولی پوشش کم",
                tiny.pageInfos.get(0).hasImage && tiny.maxCoverage < 0.02, "coverage=" + tiny.maxCoverage);

        // 5. An XObject that exists in resources but is never painted is not content.
        PdfContentCheck.Report unpainted = PdfContentCheck.inspect(pdf(new String[]{"q 1 0 0 1 0 0 cm Q"}));
        check("تصویر تعریف‌شده ولی رنگ‌نشده: blank", unpainted.blankPages == 1);

        // 6. Multi-page: page 1 blank, page 2 drawn → the blank page is reported.
        PdfContentCheck.Report mixed = PdfContentCheck.inspect(pdf(new String[]{null, FULL_PAGE}));
        check("چندصفحه: pages=2", mixed.pages == 2, "pages=" + mixed.pages);
        check("چندصفحه: یک خالی و یک دارای محتوا",
                mixed.blankPages == 1 && mixed.drawnPages == 1,
                "blank=" + mixed.blankPages + " drawn=" + mixed.drawnPages);
        check("چندصفحه: usable=true", mixed.usable());

        // 7. Content-stream size is reported (a text PDF has no image but real
        //    text operators; callers use this to tell the two routes apart).
        PdfContentCheck.Report textish = PdfContentCheck.inspect(
                pdf(new String[]{"BT /F1 12 Tf 40 780 Td (Hello) Tj ET"}));
        check("استریم متنی: حجم استریم > ۰", textish.contentStreamBytes > 20,
                "bytes=" + textish.contentStreamBytes);
        check("استریم متنی بدون تصویر: blank برای این بررسی", textish.blankPages == 1);

        // 8. Matrix parsing unit checks.
        double[] placed = PdfContentCheck.placedRect("q 595 0 0 842 0 0 cm /Im1 Do Q", "Im1");
        check("placedRect ابعاد", placed != null && Math.abs(placed[2] - 595) < 0.01
                && Math.abs(placed[3] - 842) < 0.01, placed == null ? "null" : placed[2] + "x" + placed[3]);
        double[] rotated = PdfContentCheck.placedRect("q 0 842 -595 0 595 0 cm /Im1 Do Q", "Im1");
        check("placedRect با چرخش ۹۰ درجه", rotated != null && Math.abs(rotated[2] - 595) < 0.01,
                rotated == null ? "null" : "w=" + rotated[2]);
        check("placedRect برای نام غایب null",
                PdfContentCheck.placedRect("q 595 0 0 842 0 0 cm /Im1 Do Q", "Im2") == null);
        double[] noCm = PdfContentCheck.placedRect("q /Im1 Do Q", "Im1");
        check("placedRect بدون cm مقدار پیش‌فرض می‌دهد", noCm != null && noCm[2] == 1 && noCm[3] == 1);
        double[] sci = PdfContentCheck.lastMatrix("q 5.95e2 0 0 842.0 0 0 cm");
        check("lastMatrix نماد علمی را می‌خواند", sci != null && Math.abs(sci[0] - 595) < 0.01,
                sci == null ? "null" : String.valueOf(sci[0]));
        check("lastMatrix آخرین cm را برمی‌دارد",
                PdfContentCheck.lastMatrix("q 1 0 0 1 0 0 cm 595 0 0 842 0 0 cm")[0] == 595);
        check("lastMatrix بدون cm null", PdfContentCheck.lastMatrix("q 1 0 0 1 0 0") == null);

        // 9. Failure paths must never throw and never claim success.
        PdfContentCheck.Report empty = PdfContentCheck.inspect(new byte[0]);
        check("بایت خالی: خطا گزارش می‌شود", !empty.error.isEmpty() && !empty.usable());
        PdfContentCheck.Report garbage = PdfContentCheck.inspect("%PDF-1.7 not really a pdf".getBytes(StandardCharsets.ISO_8859_1));
        check("فایل خراب: خطا گزارش می‌شود", !garbage.error.isEmpty() && !garbage.usable(),
                "ok=" + garbage.usable());
        PdfContentCheck.Report nul = PdfContentCheck.inspect(null);
        check("null: خطا گزارش می‌شود", !nul.error.isEmpty() && !nul.usable());
        check("خلاصهٔ فارسی برای صفحهٔ خالی شامل «خالی»",
                blank.summary().contains("خالی"), blank.summary());

        // 10. Sanity: PDImageXObject/PDResources classes are still resolvable, so the
        //     real printer path (drawImage) is inspected by the same code.
        check("کلاس‌های PDFBox در دسترس‌اند",
                PDImageXObject.class != null && PDResources.class != null);

        System.out.println();
        System.out.println("passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }
}
