package com.aaicl.app;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

/**
 * Minimal, dependency-free RTF read/write support.
 *
 * <p>Create builds a standards-shaped RTF 1 document (font table, escaped
 * text, \par paragraph breaks, \\uN escapes for non-ASCII so Persian/Arabic
 * text survives in Word and LibreOffice). Read is a small tolerant tokenizer:
 * destination groups (fonttbl, colortbl, pict, stylesheet, \*-marked groups…)
 * are skipped, \par/\line/\row become newlines, \cell becomes a tab, \\uN and
 * \'xx (windows-1252) become the real characters. A file that is not RTF at
 * all is returned as its plain UTF-8 text, so a .rtf damaged by a text write
 * stays readable instead of failing outright.</p>
 *
 * <p>Replace first tries the formatted-preserving path (literal search in the
 * RTF source); if the needle only exists in the extracted text (e.g. it spans
 * formatting runs, or contains non-ASCII written as \\uN), it falls back to
 * replacing in the extracted text and rebuilding the document — and says so
 * via {@code formattingReset} so the caller never claims otherwise.</p>
 */
public final class RtfFile {

    static final int MAX_RTF_BYTES = 4 * 1024 * 1024;
    static final int MAX_TEXT_CHARS = 60000;
    static final int MAX_FIND_CHARS = 2000;
    static final int MAX_REPLACE_CHARS = 10000;

    private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");
    private static final Charset ISO_8859_1 = Charset.forName("ISO-8859-1");

    /** Control words that open a destination group whose content is not body text. */
    private static final Set<String> DESTINATIONS = new HashSet<String>();
    static {
        DESTINATIONS.add("fonttbl");
        DESTINATIONS.add("colortbl");
        DESTINATIONS.add("stylesheet");
        DESTINATIONS.add("info");
        DESTINATIONS.add("pict");
        DESTINATIONS.add("object");
        DESTINATIONS.add("datamodel");
        DESTINATIONS.add("themedata");
        DESTINATIONS.add("colorschememapping");
        DESTINATIONS.add("latentstyles");
        DESTINATIONS.add("rsidtbl");
        DESTINATIONS.add("listtable");
        DESTINATIONS.add("listoverridetable");
        DESTINATIONS.add("generator");
        DESTINATIONS.add("header");
        DESTINATIONS.add("footer");
        DESTINATIONS.add("footnote");
        DESTINATIONS.add("annotation");
        DESTINATIONS.add("bookmark");
        DESTINATIONS.add("nonesttables");
        DESTINATIONS.add("revtbl");
        DESTINATIONS.add("filetbl");
        DESTINATIONS.add("pntext");
        DESTINATIONS.add("pntxta");
        DESTINATIONS.add("staticval");
        DESTINATIONS.add("datafield");
    }

    private RtfFile() {}

    public static final class ReplaceResult {
        public byte[] bytes;
        public int replacements;
        public boolean formattingReset;
    }

    // ------------------------------------------------------------------ create

    public static byte[] create(String content) {
        if (content == null) content = "";
        if (content.length() > MAX_TEXT_CHARS) {
            throw new IllegalArgumentException("متن ورودی بیش از حد مجاز است.");
        }
        // A trailing newline would add a spurious empty paragraph; interior
        // empty lines are real blank paragraphs and preserved.
        String bodyText = content;
        StringBuilder sb = new StringBuilder();
        sb.append("{\\rtf1\\ansi\\ansicpg1252\\deff0");
        sb.append("{\\fonttbl{\\f0\\fnil\\fcharset0 Arial;}}");
        sb.append("\\viewkind4\\uc1\\pard\\f0\\fs24 ");
        String[] lines = bodyText.split("\\r?\\n", -1);
        int count = lines.length;
        if (count > 1 && lines[count - 1].isEmpty()) count--;
        for (int i = 0; i < count; i++) {
            appendEscaped(sb, lines[i]);
            sb.append("\\par\n");
        }
        sb.append("}");
        byte[] bytes = sb.toString().getBytes(StandardCharsets.US_ASCII);
        if (bytes.length > MAX_RTF_BYTES) throw new IllegalArgumentException("حجم فایل ساخته‌شده از حد مجاز بیشتر است.");
        return bytes;
    }

    private static void appendEscaped(StringBuilder sb, String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' || c == '{' || c == '}') {
                sb.append('\\').append(c);
            } else if (c == '\t') {
                sb.append("\\tab ");
            } else if (c < 0x20) {
                // other control characters have no printable RTF form; drop them
            } else if (c < 0x80) {
                sb.append(c);
            } else {
                int signed = c > 32767 ? (int) c - 65536 : (int) c;
                sb.append("\\u").append(signed).append('?');
            }
        }
    }

    /** Escapes one inline (single-paragraph) replacement string for raw RTF source. */
    private static String escapeInline(String text) {
        StringBuilder sb = new StringBuilder();
        appendEscaped(sb, text.replace('\n', ' '));
        return sb.toString();
    }

    // ------------------------------------------------------------------ read

    public static String read(byte[] data) {
        if (data == null || data.length == 0) return "";
        if (data.length > MAX_RTF_BYTES) throw new IllegalArgumentException("حجم فایل RTF از حد مجاز بیشتر است.");
        String raw = new String(data, ISO_8859_1);
        String trimmed = raw.trim();
        // UTF-8 BOM
        if (trimmed.startsWith("\uFEFF")) trimmed = trimmed.substring(1).trim();
        if (!trimmed.startsWith("{\\rtf")) {
            // Not RTF: hand back the plain text (UTF-8 first) instead of failing.
            return new String(data, StandardCharsets.UTF_8);
        }
        return extract(raw, codepageCharset(raw));
    }

    /** The header's \ansicpgNNNN picks the single-byte charset for \'xx escapes. */
    private static Charset codepageCharset(String raw) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\\\ansicpg(\\d{3,5})").matcher(raw);
        if (m.find()) {
            try {
                return Charset.forName("windows-" + m.group(1));
            } catch (Exception ignored) {
                // fall through to the default
            }
        }
        return WINDOWS_1252;
    }

    static String extract(String raw) {
        return extract(raw, WINDOWS_1252);
    }

    static String extract(String raw, Charset hexCharset) {
        StringBuilder out = new StringBuilder();
        Deque<boolean[]> stack = new ArrayDeque<boolean[]>(); // [skip, firstTokenPending]
        int uc = 1;
        int ucSkip = 0;
        int i = 0;
        int n = raw.length();
        while (i < n) {
            char c = raw.charAt(i);
            if (c == '{') {
                stack.push(new boolean[]{false, true});
                i++;
                continue;
            }
            if (c == '}') {
                if (!stack.isEmpty()) stack.pop();
                ucSkip = 0;
                i++;
                continue;
            }
            boolean skipping = isSkipping(stack);
            if (c == '\\') {
                // control symbol or word
                if (i + 1 >= n) { i++; break; }
                char d = raw.charAt(i + 1);
                if (isAsciiLetter(d)) {
                    int j = i + 1;
                    StringBuilder word = new StringBuilder();
                    while (j < n && isAsciiLetter(raw.charAt(j))) { word.append(raw.charAt(j)); j++; }
                    boolean neg = false;
                    if (j < n && raw.charAt(j) == '-') { neg = true; j++; }
                    int param = 0;
                    boolean hasParam = false;
                    while (j < n && raw.charAt(j) >= '0' && raw.charAt(j) <= '9') {
                        hasParam = true;
                        param = param * 10 + (raw.charAt(j) - '0');
                        j++;
                    }
                    if (hasParam && neg) param = -param;
                    if (j < n && raw.charAt(j) == ' ') j++; // single space delimiter
                    String w = word.toString();
                    markFirstToken(stack, w);
                    skipping = isSkipping(stack);
                    if (!skipping) {
                        if (w.equals("par") || w.equals("line") || w.equals("row")) {
                            out.append('\n');
                            ucSkip = 0;
                        } else if (w.equals("tab") || w.equals("cell")) {
                            out.append('\t');
                            ucSkip = 0;
                        } else if (w.equals("uc")) {
                            uc = hasParam ? param : 1;
                        } else if (w.equals("u")) {
                            int cp = param < 0 ? param + 65536 : param;
                            out.append((char) cp);
                            ucSkip = Math.max(0, uc);
                        } else if (w.equals("emdash")) {
                            out.append('\u2014'); ucSkip = 0;
                        } else if (w.equals("endash")) {
                            out.append('\u2013'); ucSkip = 0;
                        } else if (w.equals("bullet")) {
                            out.append('\u2022'); ucSkip = 0;
                        } else if (w.equals("lquote")) {
                            out.append('\u2018'); ucSkip = 0;
                        } else if (w.equals("rquote")) {
                            out.append('\u2019'); ucSkip = 0;
                        } else if (w.equals("ldblquote")) {
                            out.append('\u201C'); ucSkip = 0;
                        } else if (w.equals("rdblquote")) {
                            out.append('\u201D'); ucSkip = 0;
                        } else {
                            ucSkip = 0;
                        }
                    }
                    i = j;
                    continue;
                }
                // control symbol: two chars (or \'xx)
                if (d == '*') {
                    // \* marks the group a destination: silence the whole group.
                    markDestinationSymbol(stack);
                    i += 2;
                    continue;
                }
                markFirstToken(stack, null);
                skipping = isSkipping(stack);
                if (d == '\'') {
                    if (i + 4 <= n) {
                        String hex = raw.substring(i + 2, i + 4);
                        int val = -1;
                        try { val = Integer.parseInt(hex, 16); } catch (Exception ignored) { }
                        if (!skipping && val >= 0 && ucSkip == 0) {
                            out.append(decodeByte((byte) val, hexCharset));
                        }
                        if (ucSkip > 0) ucSkip--;
                        i += 4;
                        continue;
                    }
                    i += 2;
                    continue;
                }
                if (!skipping) {
                    if (ucSkip > 0) {
                        ucSkip--; // this symbol is the \\u fallback character
                    } else if (d == '~') {
                        out.append('\u00A0');
                    } else if (d == '-') { /* soft hyphen: invisible */ }
                    else if (d == '_') {
                        out.append('-');
                    } else if (d == '\n' || d == '\r') {
                        out.append('\n');
                    } else {
                        out.append(d); // \{ \} \\ and any other symbol stands for itself
                    }
                }
                i += 2;
                continue;
            }
            // plain character
            if (c == '\r' || c == '\n') { i++; continue; } // raw newlines are ignored in RTF
            if (!skipping) {
                markFirstToken(stack, null);
                if (ucSkip > 0) {
                    ucSkip--;
                } else {
                    out.append(c);
                }
            }
            i++;
        }
        String text = out.toString();
        // Collapse the artifacts of paragraph ends: trim trailing blank lines,
        // and tabs at line starts from stray \cell handling in plain paragraphs.
        text = text.replaceAll("[ \\t]+\\n", "\n");
        while (text.startsWith("\n")) text = text.substring(1);
        while (text.endsWith("\n")) text = text.substring(0, text.length() - 1);
        return text;
    }

    private static boolean isSkipping(Deque<boolean[]> stack) {
        for (boolean[] frame : stack) if (frame[0]) return true;
        return false;
    }

    /** The first token of a group decides destination-ness (\word or \*). */
    private static void markFirstToken(Deque<boolean[]> stack, String controlWord) {
        boolean[] top = stack.peek();
        if (top == null || !top[1]) return;
        top[1] = false;
        if (controlWord != null && DESTINATIONS.contains(controlWord)) top[0] = true;
    }

    private static void markDestinationSymbol(Deque<boolean[]> stack) {
        boolean[] top = stack.peek();
        if (top != null && top[1]) { top[0] = true; top[1] = false; }
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static char decodeByte(byte b, Charset charset) {
        String s = charset.decode(ByteBuffer.wrap(new byte[]{b})).toString();
        return s.isEmpty() ? '?' : s.charAt(0);
    }

    // ------------------------------------------------------------------ replace

    public static ReplaceResult replace(byte[] data, String find, String replacement) {
        if (find == null || find.isEmpty()) throw new IllegalArgumentException("عبارت جستجو خالی است.");
        if (find.length() > MAX_FIND_CHARS || (replacement != null && replacement.length() > MAX_REPLACE_CHARS)) {
            throw new IllegalArgumentException("متن جایگزینی بیش از حد مجاز است.");
        }
        if (replacement == null) replacement = "";
        if (data == null || data.length == 0) throw new IllegalArgumentException("فایل RTF خالی است.");

        ReplaceResult result = new ReplaceResult();
        String raw = new String(data, ISO_8859_1);
        String trimmed = raw.trim();
        boolean looksRtf = trimmed.startsWith("{\\rtf");

        if (looksRtf && find.indexOf('\n') < 0 && find.indexOf('\r') < 0) {
            String needle = escapeInline(find);
            String repl = escapeInline(replacement);
            StringBuilder sb = new StringBuilder();
            int count = 0;
            int cursor = 0;
            int at = raw.indexOf(needle);
            while (at >= 0) {
                sb.append(raw, cursor, at).append(repl);
                count++;
                cursor = at + needle.length();
                at = raw.indexOf(needle, cursor);
            }
            if (count > 0) {
                sb.append(raw.substring(cursor));
                result.bytes = sb.toString().getBytes(ISO_8859_1);
                result.replacements = count;
                result.formattingReset = false;
                return result;
            }
        }

        // Fallback: replace in the extracted text and rebuild (formatting reset).
        String text = read(data);
        int count = 0;
        StringBuilder sb = new StringBuilder();
        int from = 0;
        int at = text.indexOf(find);
        while (at >= 0) {
            sb.append(text, from, at).append(replacement);
            count++;
            from = at + find.length();
            at = text.indexOf(find, from);
        }
        if (count == 0) throw new IllegalArgumentException("عبارت در متن اصلی سند پیدا نشد.");
        sb.append(text.substring(from));
        result.bytes = create(sb.toString());
        result.replacements = count;
        result.formattingReset = true;
        return result;
    }
}
