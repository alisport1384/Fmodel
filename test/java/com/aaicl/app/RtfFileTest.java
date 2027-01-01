package com.aaicl.app;

import java.nio.charset.StandardCharsets;

/** Plain JVM checks for the dependency-free RTF layer (checkpoint 51). */
public class RtfFileTest {

    private static int passed = 0;

    private static void check(String name, boolean condition) {
        if (!condition) throw new AssertionError("FAILED: " + name);
        passed++;
        System.out.println("  ok  " + name);
    }

    private static void checkEq(String name, Object actual, Object expected) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("FAILED: " + name + " :: expected=[" + expected + "] actual=[" + actual + "]");
        }
        passed++;
        System.out.println("  ok  " + name);
    }

    public static void main(String[] args) throws Exception {
        // 1. create -> read round-trip: Persian, Latin, digits, blank line
        String source = "استعلام قیمت\nخط دوم با English و عدد 123\n\nپایان";
        String back = RtfFile.read(RtfFile.create(source));
        checkEq("round-trip preserves text", back, source);

        // 2. created file is ASCII-safe RTF with the required skeleton
        String rawCreated = new String(RtfFile.create("سلام {دنیا}"), StandardCharsets.US_ASCII);
        check("starts with rtf header", rawCreated.startsWith("{\\rtf1"));
        check("braces escaped", rawCreated.contains("\\{"));
        check("non-ascii escaped as \\u", rawCreated.contains("\\u"));

        // 3. reading a Word-shaped RTF: destinations skipped, controls honored
        String wordLike = "{\\rtf1\\ansi\\ansicpg1252\\deff0 {\\fonttbl {\\f0\\fnil Arial;}}"
                + "{\\colortbl;\\red0\\green0\\blue0;}{\\*\\generator Riched20}"
                + "\\viewkind4\\uc1\\pard\\fs24 \\u1711\\u1586\\u1575\\u1585\\u1588  \\b  \\u1601\\u1585\\u1608\\u1588\\b0\\par "
                + "line2 \\u1607\\u1740? \\'92quoted\\'92\\cell cell2\\row next}";
        String extracted = RtfFile.read(wordLike.getBytes(StandardCharsets.US_ASCII));
        check("font table not in text", !extracted.contains("Arial"));
        check("generator destination not in text", !extracted.contains("Riched20"));
        check("body text present", extracted.contains("گزارش فروش"));
        check("paragraph break honored", extracted.contains("فروش\nline2"));
        check("unicode escapes decoded", extracted.contains("\u0647\u06CC"));
        check("windows-1252 quotes decoded", extracted.contains("\u2019quoted\u2019"));
        check("cell becomes tab, row becomes newline", extracted.contains("cell2\nnext"));

        // 3b. Arabic-codepage file: \'xx bytes are windows-1256, per the header
        {
            byte[] salam = "سلام".getBytes(java.nio.charset.Charset.forName("windows-1256"));
            StringBuilder hex = new StringBuilder();
            for (byte b : salam) {
                hex.append("\\'");
                String h = Integer.toHexString(b & 0xff).toUpperCase();
                if (h.length() < 2) hex.append('0');
                hex.append(h);
            }
            String cp1256 = "{\\rtf1\\ansi\\ansicpg1256\\deff0\\pard " + hex + "}";
            checkEq("cp1256 hex decoded", RtfFile.read(cp1256.getBytes(StandardCharsets.US_ASCII)), "سلام");
        }

        // 4. plain text in a .rtf file stays readable (damaged-file tolerance)
        String plain = "این یک متن ساده است";
        checkEq("plain text passthrough", RtfFile.read(plain.getBytes(StandardCharsets.UTF_8)), plain);

        // 5. raw replace preserves the rest of the document byte-for-byte shape
        byte[] created = RtfFile.create("قیمت میلگرد 150000 ریال است");
        RtfFile.ReplaceResult replaced = RtfFile.replace(created, "150000", "160000");
        checkEq("raw replace count", replaced.replacements, 1);
        check("raw replace keeps formatting path", !replaced.formattingReset);
        checkEq("raw replaced text", RtfFile.read(replaced.bytes), "قیمت میلگرد 160000 ریال است");

        // 6. non-ascii needle: both sides escape to \\uXXXX, so the raw
        //    (formatting-preserving) path matches; a multi-line needle can
        //    only match the extracted text and takes the labelled fallback.
        RtfFile.ReplaceResult rebuilt = RtfFile.replace(created, "میلگرد", "ورق");
        checkEq("non-ascii replace count", rebuilt.replacements, 1);
        check("non-ascii replace keeps formatting path", !rebuilt.formattingReset);
        checkEq("non-ascii replaced text", RtfFile.read(rebuilt.bytes), "قیمت ورق 150000 ریال است");
        byte[] twoLines = RtfFile.create("خط اول\nخط دوم");
        RtfFile.ReplaceResult multi = RtfFile.replace(twoLines, "خط اول\nخط دوم", "متن تازه");
        checkEq("multi-line replace count", multi.replacements, 1);
        check("multi-line fallback labelled as reset", multi.formattingReset);
        checkEq("multi-line fallback text", RtfFile.read(multi.bytes), "متن تازه");

        // 7. missing needle is an honest error
        boolean threw = false;
        try { RtfFile.replace(created, "چیزی که نیست", "x"); }
        catch (IllegalArgumentException e) { threw = e.getMessage().contains("پیدا نشد"); }
        check("missing needle rejected", threw);

        // 8. empty create is allowed at this layer (the tool layer rejects it);
        //    oversized text is rejected here.
        threw = false;
        try {
            StringBuilder big = new StringBuilder();
            for (int i = 0; i < 60001; i++) big.append('x');
            RtfFile.create(big.toString());
        } catch (IllegalArgumentException e) { threw = true; }
        check("oversized text rejected", threw);

        System.out.println("RtfFileTest: " + passed + " checks passed");
    }
}
