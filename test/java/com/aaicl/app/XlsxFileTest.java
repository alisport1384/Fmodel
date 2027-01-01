package com.aaicl.app;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Plain JVM checks for the dependency-free XLSX layer (checkpoint 51). */
public class XlsxFileTest {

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

    private static List<String> row(String... cells) {
        return new ArrayList<String>(Arrays.asList(cells));
    }

    @SuppressWarnings("unchecked")
    private static List<List<String>> rows(List<String>... rows) {
        return new ArrayList<List<String>>(Arrays.asList(rows));
    }

    /** A real-Excel-shaped workbook: shared strings, dimension, styles part. */
    private static byte[] excelLike() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ZipOutputStream zip = new ZipOutputStream(out);
        put(zip, "[Content_Types].xml",
                "<?xml version=\"1.0\"?><Types xmlns=\"http://schemas.openxmlformats.org/package/2006/content-types\">"
                + "<Default Extension=\"rels\" ContentType=\"application/vnd.openxmlformats-package.relationships+xml\"/>"
                + "<Default Extension=\"xml\" ContentType=\"application/xml\"/>"
                + "<Override PartName=\"/xl/workbook.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml\"/>"
                + "<Override PartName=\"/xl/worksheets/sheet1.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml\"/>"
                + "<Override PartName=\"/xl/sharedStrings.xml\" ContentType=\"application/vnd.openxmlformats-officedocument.spreadsheetml.sharedStrings+xml\"/>"
                + "</Types>");
        put(zip, "_rels/.rels", "<?xml version=\"1.0\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>");
        put(zip, "xl/workbook.xml", "<?xml version=\"1.0\"?><workbook xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" "
                + "xmlns:r=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships\"><sheets>"
                + "<sheet name=\"گزارش\" sheetId=\"1\" r:id=\"rId1\"/></sheets></workbook>");
        put(zip, "xl/_rels/workbook.xml.rels", "<?xml version=\"1.0\"?><Relationships xmlns=\"http://schemas.openxmlformats.org/package/2006/relationships\">"
                + "<Relationship Id=\"rId1\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet\" Target=\"worksheets/sheet1.xml\"/>"
                + "<Relationship Id=\"rId2\" Type=\"http://schemas.openxmlformats.org/officeDocument/2006/relationships/sharedStrings\" Target=\"sharedStrings.xml\"/></Relationships>");
        put(zip, "xl/sharedStrings.xml", "<?xml version=\"1.0\"?><sst xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\" count=\"3\" uniqueCount=\"3\">"
                + "<si><t>کالا</t></si><si><t>میلگرد</t></si><si><t>قیمت</t></si></sst>");
        put(zip, "xl/worksheets/sheet1.xml", "<?xml version=\"1.0\"?><worksheet xmlns=\"http://schemas.openxmlformats.org/spreadsheetml/2006/main\">"
                + "<dimension ref=\"A1:B2\"/><sheetData>"
                + "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"s\"><v>2</v></c></row>"
                + "<row r=\"2\"><c r=\"A2\" t=\"s\"><v>1</v></c><c r=\"B2\"><v>150000</v></c></row>"
                + "</sheetData></worksheet>");
        zip.close();
        return out.toByteArray();
    }

    private static void put(ZipOutputStream z, String name, String content) throws Exception {
        z.putNextEntry(new ZipEntry(name));
        z.write(content.getBytes(StandardCharsets.UTF_8));
        z.closeEntry();
    }

    public static void main(String[] args) throws Exception {
        // 1. create -> read round-trip (Persian text, numbers, two sheets)
        List<XlsxFile.Sheet> sheets = new ArrayList<XlsxFile.Sheet>();
        sheets.add(new XlsxFile.Sheet("فروش", rows(
                row("کالا", "قیمت", "تعداد"),
                row("میلگرد", "150000", "12"),
                row("ورق", "2500.5", "3"))));
        sheets.add(new XlsxFile.Sheet("Data", rows(row("x"))));
        byte[] created = XlsxFile.create(sheets);
        List<XlsxFile.Sheet> back = XlsxFile.read(created);
        checkEq("two sheets survive", back.size(), 2);
        checkEq("sheet name survives", back.get(0).name, "فروش");
        checkEq("header row", back.get(0).rows.get(0).get(0), "کالا");
        checkEq("numeric cell reads back", back.get(0).rows.get(1).get(1), "150000");
        checkEq("decimal cell reads back", back.get(0).rows.get(2).get(1), "2500.5");
        checkEq("second sheet cell", back.get(1).rows.get(0).get(0), "x");

        // 2. leading-zero codes stay text, plain zero stays numeric-shaped text
        List<XlsxFile.Sheet> codes = new ArrayList<XlsxFile.Sheet>();
        codes.add(new XlsxFile.Sheet("S", rows(row("00123", "0", "-7"))));
        List<XlsxFile.Sheet> codesBack = XlsxFile.read(XlsxFile.create(codes));
        checkEq("leading zeros preserved", codesBack.get(0).rows.get(0).get(0), "00123");
        checkEq("zero preserved", codesBack.get(0).rows.get(0).get(1), "0");
        checkEq("negative preserved", codesBack.get(0).rows.get(0).get(2), "-7");

        // 3. a real Excel-shaped file (shared strings) reads correctly
        List<XlsxFile.Sheet> excel = XlsxFile.read(excelLike());
        checkEq("excel sheet name", excel.get(0).name, "گزارش");
        checkEq("shared string header", excel.get(0).rows.get(0).get(1), "قیمت");
        checkEq("shared string value", excel.get(0).rows.get(1).get(0), "میلگرد");
        checkEq("numeric value", excel.get(0).rows.get(1).get(1), "150000");

        // 4. sparse gaps become empty strings, row indexes stay aligned
        List<XlsxFile.Sheet> sparse = new ArrayList<XlsxFile.Sheet>();
        sparse.add(new XlsxFile.Sheet("S", rows(row("a"), row(), row("", "c"))));
        List<XlsxFile.Sheet> sparseBack = XlsxFile.read(XlsxFile.create(sparse));
        checkEq("gap row kept", sparseBack.get(0).rows.get(2).get(1), "c");
        checkEq("gap cell empty", sparseBack.get(0).rows.get(2).get(0), "");

        // 5. setCell edits a copy: target changes, neighbours and original survive
        byte[] edited = XlsxFile.setCell(created, "فروش", "B2", "999");
        List<XlsxFile.Sheet> editedBack = XlsxFile.read(edited);
        checkEq("edited cell", editedBack.get(0).rows.get(1).get(1), "999");
        checkEq("neighbour untouched", editedBack.get(0).rows.get(1).get(0), "میلگرد");
        checkEq("other sheet untouched", editedBack.get(1).rows.get(0).get(0), "x");
        List<XlsxFile.Sheet> originalBack = XlsxFile.read(created);
        checkEq("original bytes untouched", originalBack.get(0).rows.get(1).get(1), "150000");

        // 6. setCell writes text beyond the current grid and into shared-string files
        byte[] editedExcel = XlsxFile.setCell(excelLike(), null, "C3", "یادداشت");
        List<XlsxFile.Sheet> editedExcelBack = XlsxFile.read(editedExcel);
        checkEq("new cell in excel file", editedExcelBack.get(0).rows.get(2).get(2), "یادداشت");
        checkEq("shared string still readable after edit", editedExcelBack.get(0).rows.get(1).get(0), "میلگرد");

        // 7. clearing a cell
        byte[] cleared = XlsxFile.setCell(created, "فروش", "A2", "");
        checkEq("cleared cell empty", XlsxFile.read(cleared).get(0).rows.get(1).get(0), "");

        // 8. invalid inputs are honest errors, never silent corruption
        boolean threw = false;
        try { XlsxFile.read("not a zip".getBytes(StandardCharsets.UTF_8)); }
        catch (IllegalArgumentException e) { threw = e.getMessage().contains("معتبر نیست"); }
        check("non-zip rejected as invalid XLSX", threw);

        threw = false;
        try { XlsxFile.parseCellRef("9B"); } catch (IllegalArgumentException e) { threw = true; }
        check("bad cell ref rejected", threw);

        threw = false;
        try { XlsxFile.setCell(created, "فروش", "ZZZZ999999", "x"); }
        catch (IllegalArgumentException e) { threw = true; }
        check("out-of-range cell rejected", threw);

        threw = false;
        try { XlsxFile.create(new ArrayList<XlsxFile.Sheet>()); }
        catch (IllegalArgumentException e) { threw = true; }
        check("empty workbook rejected", threw);

        // 9. TSV helper: tabs split cells, trailing blank lines dropped
        List<List<String>> tsv = XlsxFile.rowsFromTsv("a\tb\n1\t2\n");
        checkEq("tsv rows", tsv.size(), 2);
        checkEq("tsv cell", tsv.get(1).get(1), "2");

        // 10. column letters round-trip a few known refs
        checkEq("A=0", XlsxFile.parseCellRef("A1")[0], 0);
        checkEq("Z=25", XlsxFile.parseCellRef("Z1")[0], 25);
        checkEq("AA=26", XlsxFile.parseCellRef("AA1")[0], 26);
        checkEq("letters of 26", XlsxFile.colLetters(26), "AA");

        System.out.println("XlsxFileTest: " + passed + " checks passed");
    }
}
