package com.aaicl.app;

/**
 * JVM checks for the direction decisions used by the DOCX→HTML renderer and the
 * text PDF writer (Checkpoint 47 — «گفتم از راست به چپ بنویس»).
 *
 * Pure Java: no Android runtime, no PDFBox. Build:
 *   javac -d out app/src/main/java/com/aaicl/app/RtlText.java test/java/com/aaicl/app/RtlTextTest.java
 */
public final class RtlTextTest {

    private static int passed = 0;
    private static int failed = 0;

    private static void check(String name, boolean ok, String detail) {
        if (ok) { passed++; System.out.println("  ok  " + name); }
        else { failed++; System.out.println("FAIL  " + name + (detail == null ? "" : " :: " + detail)); }
    }

    private static void check(String name, boolean ok) {
        check(name, ok, null);
    }

    public static void main(String[] args) {
        System.out.println("RtlTextTest — direction decisions for Persian documents");

        // 1. Character detection over every script family the app meets.
        check("فارسی: یک حرف فارسی کافی است", RtlText.hasRtl("سلام"));
        check("فارسی «پ چ ژ گ ی» در بازهٔ عربی", RtlText.hasRtl("پژگچی"));
        check("عربی", RtlText.hasRtl("مرحبا"));
        check("عبری", RtlText.hasRtl("שלום"));
        check("حروف نمایشی عربی (FE70..FEFF)", RtlText.hasRtl("\uFEE0\uFEE1\uFEE2"));
        check("لاتین بدون راست‌به‌چپ", !RtlText.hasRtl("Report 2026"));
        check("ارقام لاتین راست‌به‌چپ نیستند", !RtlText.hasRtl("12345 6789"));
        check("ارقام فارسی راست‌به‌چپ نیستند (خنثی)", !RtlText.hasRtl("۱۲۳۴۵"));
        check("رشتهٔ خالی", !RtlText.hasRtl(""));
        check("null", !RtlText.hasRtl(null));

        // 2. Ratio: digits and punctuation must not dilute the signal.
        check("نسبت متن کامل فارسی = ۱", Math.abs(RtlText.rtlRatio("سلام دنیا") - 1.0) < 1e-9,
                "got " + RtlText.rtlRatio("سلام دنیا"));
        check("رقم‌ها نسبت را پایین نمی‌آورند",
                Math.abs(RtlText.rtlRatio("قیمت 1200 تومان") - 1.0) < 1e-9,
                "got " + RtlText.rtlRatio("قیمت 1200 تومان"));
        check("متن ترکیبی نسبت بین ۰ و ۱", RtlText.rtlRatio("Apple سیب") > 0.3
                && RtlText.rtlRatio("Apple سیب") < 0.7, "got " + RtlText.rtlRatio("Apple سیب"));
        check("نسبت متن لاتین = ۰", RtlText.rtlRatio("Invoice") == 0.0);

        // 3. Per-paragraph decision — the core defect: a paragraph that opens with
        //    a number or a Latin code is still Persian and must be RTL.
        check("پاراگراف فارسی راست‌به‌چپ", RtlText.paragraphIsRtl("کالاها و قیمت‌ها"));
        check("پاراگراف با شروعِ رقمی ولی فارسی راست‌به‌چپ",
                RtlText.paragraphIsRtl("1200 تومان برای هر عدد"));
        check("پاراگراف با کد لاتین در ابتدا راست‌به‌چپ",
                RtlText.paragraphIsRtl("SKU-77 برای کالای نمونه"));
        check("پاراگراف کامل لاتین چپ‌به‌راست", !RtlText.paragraphIsRtl("Total amount 1200 EUR"));
        check("پاراگراف فقط رقم خنثی است", !RtlText.paragraphIsRtl("1200"));
        check("پاراگراف خالی خنثی است", !RtlText.paragraphIsRtl("   "));

        // 4. Paragraph splitting (PDF line building must not lose or merge lines).
        check("تقسیم با \\n", RtlText.paragraphs("a\nb\nc").size() == 3);
        check("خط خالی حفظ می‌شود", RtlText.paragraphs("a\n\nb").size() == 3);
        check("تقسیم با \\r\\n", RtlText.paragraphs("a\r\nb").size() == 2,
                "got " + RtlText.paragraphs("a\r\nb").size());
        check("\\r\\n یک خط می‌سازد نه دو", "b".equals(RtlText.paragraphs("a\r\nb").get(1)),
                "got [" + RtlText.paragraphs("a\r\nb").get(1) + "]");
        check("متن بدون خط جدید یک پاراگراف", RtlText.paragraphs("تنها").size() == 1);
        check("متن خالی یک پاراگراف خالی", RtlText.paragraphs("").size() == 1);
        check("null یک پاراگراف خالی", RtlText.paragraphs(null).size() == 1);
        check("پایان با \\n خط آخر را حفظ می‌کند", RtlText.paragraphs("a\n").size() == 2);

        // 5. Document direction, which is what the tool result reports truthfully.
        check("سند فارسی → rtl", "rtl".equals(RtlText.documentDirection("سلام\nدنیا")));
        check("سند لاتین → ltr", "ltr".equals(RtlText.documentDirection("Hello\nWorld")));
        check("سند ترکیبی → mixed", "mixed".equals(RtlText.documentDirection("سلام\nHello")));
        check("سند خالی/فقط رقم → neutral", "neutral".equals(RtlText.documentDirection("1200\n   ")));
        check("شمارش پاراگراف‌های راست‌به‌چپ", RtlText.rtlParagraphCount("سلام\nHello\nدنیا") == 2,
                "got " + RtlText.rtlParagraphCount("سلام\nHello\nدنیا"));
        check("شمارش پاراگراف‌های غیرخالی", RtlText.nonEmptyParagraphCount("سلام\n\nدنیا") == 2,
                "got " + RtlText.nonEmptyParagraphCount("سلام\n\nدنیا"));
        check("برچسب فارسی rtl", "راست‌به‌چپ".equals(RtlText.directionLabel("سلام")));
        check("برچسب فارسی ltr", "چپ‌به‌راست".equals(RtlText.directionLabel("Hello")));

        // 6. Counter-examples that must NOT be treated as Persian.
        check("لاتین با نقطه‌گذاری فارسی", !RtlText.hasRtl("Order #12, total 5%"));
        check("ZWNJ تنها جهت را عوض نمی‌کند", "rtl".equals(RtlText.documentDirection("می\u200cخواهم")));
        check("کاراکتر خنثی به‌تنهایی neutral", "neutral".equals(RtlText.documentDirection("\u200c\u200f!\n()")));

        System.out.println();
        System.out.println("passed=" + passed + " failed=" + failed);
        if (failed > 0) System.exit(1);
    }
}
