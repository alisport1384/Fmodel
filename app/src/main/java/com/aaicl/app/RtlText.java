package com.aaicl.app;

import java.util.ArrayList;
import java.util.List;

/**
 * Direction decisions for Persian/Arabic documents (Checkpoint 47).
 *
 * <p>The user's report was blunt: «گفتم از راست به چپ بنویس» — the produced PDF
 * was not right-to-left. The old code asked {@code DocxBuilder.looksRtl(text)}
 * once for the *whole* document and only then switched the layout heuristic, so:</p>
 * <ul>
 *   <li>a document that mixes Persian and Latin (a report with English headings,
 *       product codes, numbers) was judged once for the entire text;</li>
 *   <li>a DOCX paragraph without {@code w:bidi} was rendered left-aligned even
 *       when every character in it was Persian, because only the DOCX property
 *       was consulted;</li>
 *   <li>nothing reported which direction was actually used, so the app could not
 *       tell the user the truth.</li>
 * </ul>
 *
 * <p>This class is the single, pure-Java source of truth for those decisions, so
 * the DOCX→HTML renderer, the text PDF writer and the tests all agree. It has no
 * Android dependency and is therefore covered by the JVM suite.</p>
 */
public final class RtlText {

    /** Arabic, Persian, Hebrew and their presentation forms. */
    private static final int[][] RTL_RANGES = {
            {0x0590, 0x05FF}, // Hebrew
            {0x0600, 0x06FF}, // Arabic (includes Persian letters 0x067E, 0x0686, 0x0698, 0x06AF, 0x06CC)
            {0x0700, 0x074F}, // Syriac
            {0x0750, 0x077F}, // Arabic Supplement
            {0x08A0, 0x08FF}, // Arabic Extended-A
            {0xFB1D, 0xFDFF}, // Hebrew + Arabic presentation forms A
            {0xFE70, 0xFEFF}  // Arabic presentation forms B
    };

    /** Characters that are direction-neutral for the *first strong* rule. */
    private static boolean isStrongLtr(char c) {
        if (c >= 'A' && c <= 'Z') return true;
        if (c >= 'a' && c <= 'z') return true;
        if (c >= 0x00C0 && c <= 0x02AF) return true; // Latin-1 supplement / extended
        if (c >= 0x0370 && c <= 0x04FF) return true; // Greek / Cyrillic
        return false;
    }

    /**
     * True for an RTL <em>letter</em>. Arabic-Indic digits (U+0660..U+0669 and
     * U+06F0..U+06F9) and Arabic punctuation (U+060C..U+061F) live inside the
     * Arabic block but carry bidi class AN/CS/ON, so a paragraph made only of
     * those stays direction-neutral — a rule the previous whole-text heuristic
     * got wrong.
     */
    public static boolean isRtlChar(char c) {
        if (c >= 0x0660 && c <= 0x0669) return false; // Arabic-Indic digits
        if (c >= 0x06F0 && c <= 0x06F9) return false; // extended Arabic-Indic digits (Persian)
        if (c >= 0x060C && c <= 0x061F) return false; // Arabic comma, semicolon, question mark, …
        if (c == 0x06DD || c == 0x06DE || c == 0x06E9) return false; // marks, not letters
        for (int[] range : RTL_RANGES) {
            if (c >= range[0] && c <= range[1]) return true;
        }
        return false;
    }

    /** True when the text contains at least one RTL letter. */
    public static boolean hasRtl(String text) {
        if (text == null) return false;
        for (int i = 0; i < text.length(); i++) {
            if (isRtlChar(text.charAt(i))) return true;
        }
        return false;
    }

    /** Counts RTL letters among all letters (digits, spaces and punctuation excluded). */
    public static double rtlRatio(String text) {
        if (text == null || text.isEmpty()) return 0.0;
        int rtl = 0, counted = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (isRtlChar(c)) {
                rtl++;
                counted++;
                continue;
            }
            if (Character.isLetter(c)) counted++;
        }
        return counted == 0 ? 0.0 : (double) rtl / (double) counted;
    }

    /**
     * Direction of one paragraph: RTL when it contains any RTL letter, which is
     * what a Persian document needs even when the paragraph opens with a number
     * or a Latin product code. Pure-Latin paragraphs stay LTR.
     */
    public static boolean paragraphIsRtl(String paragraph) {
        return hasRtl(paragraph);
    }

    /** Splits on newlines, keeping empty lines (they still occupy a PDF line). */
    public static List<String> paragraphs(String text) {
        List<String> out = new ArrayList<String>();
        String value = text == null ? "" : text;
        int start = 0;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\n') {
                out.add(value.substring(start, i));
                start = i + 1;
            } else if (c == '\r') {
                out.add(value.substring(start, i));
                if (i + 1 < value.length() && value.charAt(i + 1) == '\n') i++;
                start = i + 1;
            }
        }
        out.add(value.substring(Math.min(start, value.length())));
        return out;
    }

    /** {@code rtl} / {@code ltr} / {@code mixed} for a whole document. */
    public static String documentDirection(String text) {
        List<String> lines = paragraphs(text);
        int rtl = 0, ltr = 0;
        for (String line : lines) {
            if (line.trim().isEmpty()) continue;
            if (paragraphIsRtl(line)) rtl++;
            else if (hasLatinLetters(line)) ltr++;
        }
        if (rtl == 0 && ltr == 0) return "neutral";
        if (rtl > 0 && ltr == 0) return "rtl";
        if (rtl == 0 && ltr > 0) return "ltr";
        return "mixed";
    }

    public static boolean hasLatinLetters(String text) {
        if (text == null) return false;
        for (int i = 0; i < text.length(); i++) {
            if (isStrongLtr(text.charAt(i))) return true;
        }
        return false;
    }

    /** How many non-empty paragraphs are RTL, for the tool result and the tests. */
    public static int rtlParagraphCount(String text) {
        int count = 0;
        for (String line : paragraphs(text)) {
            if (!line.trim().isEmpty() && paragraphIsRtl(line)) count++;
        }
        return count;
    }

    public static int nonEmptyParagraphCount(String text) {
        int count = 0;
        for (String line : paragraphs(text)) {
            if (!line.trim().isEmpty()) count++;
        }
        return count;
    }

    /** Human/Persian label used in tool results and conversion notes. */
    public static String directionLabel(String text) {
        String dir = documentDirection(text);
        if ("rtl".equals(dir)) return "راست‌به‌چپ";
        if ("ltr".equals(dir)) return "چپ‌به‌راست";
        if ("mixed".equals(dir)) return "ترکیبی (پاراگراف‌های فارسی راست‌به‌چپ و پاراگراف‌های لاتین چپ‌به‌راست)";
        return "بدون متن جهت‌دار";
    }
}
