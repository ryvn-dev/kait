@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import org.apache.poi.ss.usermodel.CellType
import org.apache.poi.ss.usermodel.DateUtil
import org.apache.poi.ss.util.CellRangeAddress
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Every row of the sheet called [sheet], the first one included, each cell as `kind:value`. */
internal fun cells(file: Path, sheet: String = "S", timeout: Duration = 30.seconds): List<List<String?>> =
    SheetFile.open(file).read(timeout, EmptyCoroutineContext) { source, _ ->
        buildList {
            source.rows(source.sheets.single { it.name == sheet }) { row -> add(row.map { it?.let { cell -> "${cell.kind}:$cell" } }) }
        }
    }

class WorkbookTest {
    @TempDir
    lateinit var directory: Path

    private fun raw(rows: String, shared: String = "", styles: String = "", workbook: String? = null): List<List<String?>> {
        val parts = if (workbook == null) parts(rows, shared = shared, styles = styles) else parts(rows, workbook, shared, styles)
        return cells(directory.zip("raw.xlsx", parts))
    }

    private fun refusal(file: Path): KaitConfigurationException = assertFailsWith<KaitConfigurationException> { cells(file) }
        .also { assertFalse(directory.toString() in it.message.orEmpty(), it.message) }

    private fun refusal(parts: Map<String, String>) = refusal(directory.zip("raw.xlsx", parts))

    @Test
    fun `a cell keeps its kind and its value`() {
        val rows = raw(
            "<row r=\"1\"><c r=\"A1\" t=\"s\"><v>0</v></c><c r=\"B1\" t=\"inlineStr\"><is><t> two </t></is></c><c r=\"D1\" t=\"b\"><v>1</v></c></row>" +
                "<row r=\"5\"><c t=\"str\"><f>A1</f><v>00123</v></c><c t=\"e\"><v>#N/A</v></c><c><v>42</v></c><c><v>0.1</v></c><c><v>1E3</v></c></row>",
            shared = "<si><t>one</t></si>",
        )

        assertEquals(
            listOf(
                listOf("Text:one", "Text: two ", null, "Boolean:true"),
                listOf("Text:00123", "Error:#N/A", "Integer:42", "Decimal:0.1", "Integer:1000"),
            ),
            rows,
        )
    }

    @Test
    fun `a shared text is put together from its runs without reading aids and escapes`() {
        val shared = "<si><r><t>North</t></r><r><rPr><b/></rPr><t xml:space=\"preserve\"> Sea</t></r></si>" +
            "<si><t>東京</t><rPh sb=\"0\" eb=\"2\"><t>トウキョウ</t></rPh><phoneticPr fontId=\"1\"/></si>" +
            "<si><t>a_x000D_b_x005F_x0041_ &amp; c</t></si><si><t/></si>"

        val row = raw("<row>${(0..3).joinToString("") { "<c t=\"s\"><v>$it</v></c>" }}<c><v>1</v></c></row>", shared).single()

        assertEquals(listOf("Text:North Sea", "Text:東京", "Text:a\rb_x0041_ & c", null, "Integer:1"), row)
    }

    @Test
    fun `white space between the elements of a text is no part of it`() {
        val shared = "\n<si>\n  <t>North</t>\n</si>\n<si>\n  <r>\n    <rPr/>\n    <t>So</t>\n  </r>\n  <r>\n    <t>uth </t>\n  </r>\n</si>\n"
        val inline = "<c t=\"inlineStr\">\n  <is>\n    <t>East</t>\n  </is>\n</c>"

        val row = raw("<row><c t=\"s\"><v>0</v></c><c t=\"s\"><v>1</v></c>$inline</row>", shared).single()

        assertEquals(listOf<String?>("Text:North", "Text:South ", "Text:East"), row)
    }

    @Test
    fun `a number loses no digit`() {
        val numbers = listOf("9007199254740993", "9223372036854775807", "123456789012345678901234", "0.30000000000000004", "1.1000000000000001", "-0.5", "1E+300", "12.0")

        val row = raw("<row>${numbers.joinToString("") { "<c><v>$it</v></c>" }}</row>").single()

        assertEquals(
            listOf(
                "Integer:9007199254740993", "Integer:9223372036854775807", "Text:123456789012345678901234", "Decimal:0.30000000000000004",
                "Decimal:1.1", "Decimal:-0.5", "Decimal:1.0E300", "Integer:12",
            ),
            row,
        )
    }

    @Test
    fun `merged cells have their value in the first one`() {
        val file = directory.workbook {
            sheet("S", listOf("region", "amount"), listOf("North", 1), listOf(null, 2)).addMergedRegion(CellRangeAddress(1, 2, 0, 0))
        }

        assertEquals(listOf(listOf("Text:region", "Text:amount"), listOf("Text:North", "Integer:1"), listOf(null, "Integer:2")), cells(file))
    }

    @Test
    fun `a formula gives the stored value and says when there is none`() {
        val rows = raw(
            "<row><c r=\"A1\"><f>1+1</f><v>7</v></c><c r=\"B1\"><f>1+1</f></c><c r=\"C1\"><f>1+1</f><v></v></c><c r=\"D1\" t=\"str\"><f>\"\"</f><v></v></c><c r=\"E1\"/></row>",
        )

        assertEquals(listOf(listOf<String?>("Integer:7", "NotStored:[formula without a stored value]", "NotStored:[formula without a stored value]")), rows)
    }

    @Test
    fun `dates are ISO text in both date systems`() {
        val styles = "<numFmts count=\"4\"><numFmt numFmtId=\"164\" formatCode=\"yyyy\\-mm\\-dd\\ hh:mm\"/><numFmt numFmtId=\"165\" formatCode=\"#,##0.00&quot; days&quot;\"/>" +
            "<numFmt numFmtId=\"166\" formatCode=\"[h]:mm:ss\"/><numFmt numFmtId=\"167\" formatCode=\"[Red][\$-409]d. mmm yy;@\"/></numFmts>" +
            "<cellStyleXfs><xf numFmtId=\"14\"/></cellStyleXfs>" +
            "<cellXfs><xf numFmtId=\"0\"/><xf numFmtId=\"14\"/><xf numFmtId=\"164\"/><xf numFmtId=\"165\"/><xf numFmtId=\"166\"/><xf numFmtId=\"167\"/><xf numFmtId=\"20\"/></cellXfs>"
        fun cell(style: Int, value: String) = "<c s=\"$style\"><v>$value</v></c>"
        val rows = "<row>${cell(1, "45322")}${cell(1, "45322.5")}${cell(2, "45322")}${cell(6, "0.4375")}${cell(4, "1.25")}${cell(5, "45322")}</row>" +
            "<row>${cell(0, "45322")}${cell(3, "45322")}${cell(1, "59")}${cell(1, "60")}${cell(1, "61")}${cell(1, "-1")}<c t=\"d\"><v>2024-01-31</v></c></row>"
        val of1904 = "<workbookPr date1904=\"1\"/><sheets><sheet name=\"S\" sheetId=\"1\" r:id=\"r1\"/></sheets>"

        assertEquals(
            listOf(
                listOf("Date:2024-01-31", "Date:2024-01-31T12:00:00", "Date:2024-01-31T00:00:00", "Date:10:30:00", "Date:30:00:00", "Date:2024-01-31"),
                listOf("Integer:45322", "Integer:45322", "Date:1900-02-28", "Date:1900-02-29", "Date:1900-03-01", "Integer:-1", "Date:2024-01-31"),
            ),
            raw(rows, styles = styles),
        )
        assertEquals("Date:2028-02-01", raw(rows, styles = styles, workbook = of1904).first().first())
        assertEquals("Date:1904-02-29", raw(rows, styles = styles, workbook = of1904)[1][2])
    }

    @Test
    fun `a number shown with leading zeros is the text that is shown`() {
        val styles = "<numFmts count=\"4\"><numFmt numFmtId=\"164\" formatCode=\"00000\"/><numFmt numFmtId=\"165\" formatCode=\"0\"/>" +
            "<numFmt numFmtId=\"166\" formatCode=\"0.00\"/><numFmt numFmtId=\"167\" formatCode=\"000\\-00\"/></numFmts>" +
            "<cellXfs><xf numFmtId=\"0\"/><xf numFmtId=\"164\"/><xf numFmtId=\"165\"/><xf numFmtId=\"166\"/><xf numFmtId=\"167\"/><xf numFmtId=\"1\"/></cellXfs>"
        fun row(vararg cells: Pair<Int, String>) = cells.joinToString("", "<row>", "</row>") { (style, value) -> "<c s=\"$style\"><v>$value</v></c>" }

        assertEquals(
            listOf(
                listOf("Text:00501", "Text:10001", "Text:123456", "Text:-00007", "Text:00000", "Text:00500", "Decimal:1.5"),
                listOf("Integer:501", "Integer:501", "Integer:501", "Integer:501", "Integer:501"),
            ),
            raw(row(1 to "501", 1 to "10001", 1 to "123456", 1 to "-7", 1 to "0", 1 to "5E2", 1 to "1.5") + row(0 to "501", 2 to "501", 3 to "501", 4 to "501", 5 to "501"), styles = styles),
        )
    }

    @Test
    fun `what is read is what a second implementation reads`() {
        val random = Random(20)
        for (of1904 in listOf(false, true)) {
            val file = directory.workbook("mixed-$of1904.xlsx") {
                if (of1904) ctWorkbook.workbookPr.date1904 = true
                val formats = listOf("yyyy-mm-dd", "d/m/yy h:mm", "0.00", "General", "#,##0 [\$€-407]", "mmm-yy", "\"day\" 0")
                    .map { code -> createCellStyle().apply { dataFormat = createDataFormat().getFormat(code) } }
                val sheet = createSheet("S")
                repeat(300) { at ->
                    val row = sheet.createRow(at * 2)
                    repeat(12) { column ->
                        when (random.nextInt(7)) {
                            0 -> Unit
                            1 -> row.createCell(column).setCellValue("text <&> \" ${random.nextInt(50)}\n é 😀")
                            2 -> row.createCell(column).setCellValue(random.nextBoolean())
                            3 -> row.createCell(column).setCellErrorValue(org.apache.poi.ss.usermodel.FormulaError.DIV0.code)
                            4 -> row.createCell(column).setCellValue(random.nextDouble(-1e6, 1e6))
                            else -> row.createCell(column).apply {
                                setCellValue(random.nextInt(1, 80_000) + random.nextInt(0, 24) / 24.0)
                                cellStyle = formats.random(random)
                            }
                        }
                    }
                }
            }

            val expected = XSSFWorkbook(Files.newInputStream(file)).use { book ->
                book.getSheet("S").mapNotNull { row ->
                    (0 until 12).map { column -> row.getCell(column)?.let(::readBySecond) }.dropLastWhile { it == null }.ifEmpty { null }
                }
            }

            assertEquals(expected, cells(file))
            assertEquals(of1904, XSSFWorkbook(Files.newInputStream(file)).use { it.isDate1904 })
        }
    }

    private fun readBySecond(cell: org.apache.poi.ss.usermodel.Cell): String = when (cell.cellType) {
        CellType.STRING -> "Text:${cell.stringCellValue}"
        CellType.BOOLEAN -> "Boolean:${cell.booleanCellValue}"
        CellType.ERROR -> "Error:#DIV/0!"
        CellType.NUMERIC -> if (DateUtil.isCellDateFormatted(cell)) {
            val shown = cell.localDateTimeCellValue
            val withTime = "h" in cell.cellStyle.dataFormatString || shown.toLocalTime().toSecondOfDay() != 0
            "Date:" + if (withTime) "${shown.toLocalDate()}T${"%02d:%02d:%02d".format(shown.hour, shown.minute, shown.second)}" else "${shown.toLocalDate()}"
        } else {
            cell.numericCellValue.let { if (it % 1.0 == 0.0) "Integer:${it.toLong()}" else "Decimal:$it" }
        }
        else -> error("no such cell was written")
    }

    @Test
    fun `sheets come in order with their state and only worksheets count`() {
        val file = directory.workbook {
            sheet("First", listOf("a"))
            sheet("Second", listOf("b"))
            setSheetHidden(1, true)
            sheet("Third & last", listOf("c"))
            setSheetOrder("Third & last", 0)
        }

        val sheets = SheetFile.open(file).read(1.seconds, EmptyCoroutineContext) { source, _ -> source.sheets.map { it.name to it.hidden } }

        assertEquals(listOf("Third & last" to false, "First" to false, "Second" to true), sheets)
    }

    @Test
    fun `a workbook with macros is read and one of another format is refused with what to do`() {
        val macros = directory.zip("macros.xlsm", parts("<row><c><v>1</v></c></row>") + ("xl/vbaProject.bin" to "not even a macro"))
        assertEquals(listOf(listOf<String?>("Integer:1")), cells(macros))

        val old = Files.write(directory.resolve("old.xls"), byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte(), 0, 0, 0))
        val binary = directory.zip("b.xlsb", parts("").mapValues { it.value.replace("workbook.xml\"", "workbook.bin\"") })
        val open = directory.zip("o.ods", mapOf("mimetype" to "application/vnd.oasis.opendocument.spreadsheet", "content.xml" to "<a/>"))
        val other = directory.zip("other.xlsx", mapOf("readme.txt" to "hello"))
        val document = directory.zip("letter.xlsx", parts("") + ("xl/workbook.xml" to "<document/>"))
        val cut = Files.write(directory.resolve("cut.xlsx"), Files.readAllBytes(macros).copyOf(200))
        listOf(
            old to "Save it as .xlsx without a password", binary to ".xlsb", open to ".ods", other to "not a workbook", document to "not a workbook", cut to "damaged",
        ).forEach { (file, text) ->
            val refused = assertFailsWith<KaitConfigurationException>("$file") { SheetFile.open(file) }
            assertEquals("KAIT-E232", refused.code)
            assertContains(refused.message.orEmpty(), text)
            assertFalse(directory.toString() in refused.message.orEmpty(), refused.message)
        }
    }

    @Test
    fun `a workbook another program encrypted is refused as protected`() {
        val file = directory.resolve("secret.xlsx")
        org.apache.poi.poifs.filesystem.POIFSFileSystem().use { container ->
            val encryptor = org.apache.poi.poifs.crypt.EncryptionInfo(org.apache.poi.poifs.crypt.EncryptionMode.agile).encryptor
            encryptor.confirmPassword("secret")
            encryptor.getDataStream(container).use { it.write(Files.readAllBytes(directory.salesWorkbook())) }
            Files.newOutputStream(file).use(container::writeFilesystem)
        }

        assertContains(assertFailsWith<KaitConfigurationException> { SheetFile.open(file) }.message.orEmpty(), "protected with a password")
    }

    @Test
    fun `an external entity is never read and a document type is refused in every part`() {
        val secret = directory.text("secret.txt", "the secret")
        val doctype = "<!DOCTYPE x [<!ENTITY file SYSTEM \"${secret.toUri()}\">]>"
        val laughs = "<!DOCTYPE x [<!ENTITY a \"ha\">" + (1..20).joinToString("") { "<!ENTITY a$it \"${"&a${if (it == 1) "" else "${it - 1}"};".repeat(10)}\">" } + "]>"
        val row = "<row><c t=\"inlineStr\"><is><t>&file;</t></is></c></row>"
        val parts = parts(row, shared = "<si><t>x</t></si>")

        for (declaration in listOf(doctype, laughs)) {
            for (part in listOf("_rels/.rels", "xl/_rels/workbook.xml.rels", "xl/workbook.xml", "xl/worksheets/sheet1.xml")) {
                val refused = refusal(parts + (part to declaration + parts.getValue(part)))
                assertEquals("KAIT-E232", refused.code)
                assertContains(refused.message.orEmpty(), "document type")
            }
        }
        val shared = parts("<row><c t=\"s\"><v>0</v></c></row>", shared = "<si><t>x</t></si>")
        assertContains(refusal(shared + ("xl/sharedStrings.xml" to doctype + shared.getValue("xl/sharedStrings.xml"))).message.orEmpty(), "document type")
        assertContains(refusal(parts).message.orEmpty(), "damaged")
    }

    @Test
    fun `a part outside the archive is not followed`() {
        val secret = directory.text("secret.xml", parts("<row><c><v>1</v></c></row>").getValue("xl/worksheets/sheet1.xml"))
        val parts = parts("")
        val relations = parts.getValue("xl/_rels/workbook.xml.rels")

        val external = parts + ("xl/_rels/workbook.xml.rels" to relations.replace("Target=\"worksheets/sheet1.xml\"", "Target=\"${secret.toUri()}\" TargetMode=\"External\""))
        val climbing = parts + ("xl/_rels/workbook.xml.rels" to relations.replace("worksheets/sheet1.xml", "../../../../$secret"))

        assertEquals(0, SheetFile.open(directory.zip("a.xlsx", external)).read(1.seconds, EmptyCoroutineContext) { source, _ -> source.sheets.size })
        assertContains(refusal(climbing).message.orEmpty(), "a part of it is missing")
    }

    private fun overLimit(file: Path, text: String) {
        val refused = refusal(file)
        assertEquals("KAIT-E233", refused.code)
        assertContains(refused.message.orEmpty(), text)
    }

    @Test
    fun `an archive that unpacks to far more than it holds is stopped`() {
        val sheet = "xl/worksheets/sheet1.xml"
        val bomb = directory.zip("bomb.xlsx", parts(""), mapOf(sheet to generateSequence { " ".repeat(1_000_000) }.take(400)))
        assertTrue(Files.size(bomb) < 1_000_000)
        overLimit(bomb, "more than 100 times its size")

        val random = Random(1)
        val large = directory.zip("large.xlsx", parts(""), mapOf(sheet to sequenceOf("<worksheet><sheetData>") + generateSequence { "<row><c><v>${random.nextLong()}</v></c></row>" }.take(60_000)))
        val opened = SheetFile.open(large, maxUnpackedBytes = 1_000_000)
        val refused = assertFailsWith<KaitConfigurationException> { opened.read(30.seconds, EmptyCoroutineContext) { source, _ -> source.rows(source.sheets.single()) { true } } }
        assertContains(refused.message.orEmpty(), "unpacks to more than 1000000 bytes")

        overLimit(directory.zip("many.xlsx", parts("") + (1..2_000).associate { "xl/media/$it" to "" }), "more than 2000 parts")
        val tooLarge = assertFailsWith<KaitConfigurationException> { SheetFile.open(large, maxBytes = 1_000) }
        assertContains(tooLarge.message.orEmpty(), "larger than 1000 bytes")
    }

    @Test
    fun `one stored text that many cells repeat counts each time`() {
        val cells = "<c t=\"s\"><v>0</v></c>".repeat(1_000)
        val file = directory.zip("repeat.xlsx", parts("<row>$cells</row>".repeat(50), shared = "<si><t>${"x".repeat(90_000)}</t></si>"))

        overLimit(file, "unpacks to more than 200000000 bytes")
    }

    @Test
    fun `what the parser would hold in memory is bounded`() {
        val value = "<row><c><v>1</v></c></row>"
        val letters = Random(2).let { random -> (1..1_100_000).map { 'a' + random.nextInt(26) }.joinToString("") }
        val sheets = (1..1_001).joinToString("", "<sheets>", "</sheets>") { "<sheet name=\"s$it\" sheetId=\"$it\" r:id=\"r1\"/>" }

        overLimit(directory.zip("deep.xlsx", parts("<a>".repeat(200))), "nested deeper than 100")
        overLimit(directory.zip("names.xlsx", parts((1..3_000).joinToString("") { "<n$it/>" })), "more than 2000 names")
        overLimit(directory.zip("prefixes.xlsx", parts((1..3_000).joinToString("") { "<p$it:n xmlns:p$it=\"u\"/>" })), "more than 2000 names")
        overLimit(directory.zip("tag.xlsx", parts("<row spans=\">$letters\"/>$value")), "a tag or comment")
        overLimit(directory.zip("comment.xlsx", parts("<!-- > $letters -->$value")), "a tag or comment")
        overLimit(directory.zip("instruction.xlsx", parts("<?a $letters?>$value")), "a tag or comment")
        overLimit(directory.zip("text.xlsx", parts("<row><c t=\"inlineStr\"><is><t>${"é".repeat(100_001)}</t></is></c></row>")), "more than 100000 characters")
        overLimit(directory.zip("sheets.xlsx", parts("", workbook = sheets)), "more than 1000 sheets")
        overLimit(directory.zip("wide.xlsx", parts("<row><c r=\"XFD1\"><v>1</v></c></row>")), "more than 2000 columns")
        overLimit(directory.zip("texts.xlsx", parts("<row><c t=\"s\"><v>0</v></c></row>"), mapOf("xl/sharedStrings.xml" to sequenceOf("<sst>") + (0..500_000).asSequence().map { "<si><t>$it</t></si>" } + "</sst>")), "more than 500000 different texts")
    }

    @Test
    fun `relationships and formats are bounded`() {
        val base = parts("<row><c s=\"0\"><v>1</v></c></row>")
        fun many(part: String, count: Int, start: String, element: (Int) -> String, end: String) =
            directory.zip("many.xlsx", base, mapOf(part to sequenceOf(start) + (1..count).asSequence().map(element) + end))
        val relations = "xl/_rels/workbook.xml.rels"
        val kept = base.getValue(relations).removeSuffix("</Relationships>")

        overLimit(many(relations, 2_000, kept, { "<Relationship Id=\"x$it\" Target=\"$it\"/>" }, "</Relationships>"), "more than 2000 relationships")
        overLimit(many("xl/styles.xml", 100_001, "<styleSheet><cellXfs>", { "<xf/>" }, "</cellXfs></styleSheet>"), "more than 100000 formats")
        overLimit(many("xl/styles.xml", 100_001, "<styleSheet><numFmts>", { "<numFmt numFmtId=\"$it\"/>" }, "</numFmts></styleSheet>"), "more than 100000 formats")
    }

    @Test
    fun `comments, instructions and formatted empty cells to the last column are fine`() {
        val rows = "<!-- a > b --><?x y > ?><row><c r=\"A1\" s=\"0\"><v>1</v></c><c r=\"XFD1\" s=\"0\"/></row><row><c r=\"B2\"/></row><row><c><v><![CDATA[2]]></v></c></row>"

        assertEquals(listOf(listOf<String?>("Integer:1"), listOf("Integer:2")), raw(rows))
        val marked = parts("<row><c><v>1</v></c></row>").mapValues { "\uFEFF<?xml version=\"1.0\" encoding=\"UTF-8\"?>${it.value}" }
        assertEquals(listOf(listOf<String?>("Integer:1")), cells(directory.zip("mark.xlsx", marked)))
    }

    @Test
    fun `a damaged cell is an error that names it`() {
        listOf(
            "<c r=\"B1\"><v>1</v></c><c r=\"A1\"><v>1</v></c>" to "A1", "<c r=\"A1\"><v>abc</v></c>" to "A1", "<c r=\"A1\" t=\"s\"><v>9</v></c>" to "A1",
            "<c r=\"7\"><v>1</v></c>" to "7", "<c t=\"zz\"><v>1</v></c>" to "without a name",
        ).forEach { (cells, name) -> assertContains(refusal(parts("<row>$cells</row>")).message.orEmpty(), "damaged at cell $name") }
        assertContains(refusal(parts("<row><c><v>1</v></row>")).message.orEmpty(), "a part of the workbook is damaged")
    }

    @Test
    fun `reading stops at its time limit`() {
        val file = directory.zip("slow.xlsx", parts(""), mapOf("xl/worksheets/sheet1.xml" to sequenceOf("<worksheet><sheetData>") + Random(3).let { random -> generateSequence { "<row><c><v>${random.nextLong()}</v></c></row>" }.take(2_000_000) }))

        val refused = assertFailsWith<KaitConfigurationException> { cells(file, timeout = 300.milliseconds) }

        assertEquals("KAIT-E233", refused.code)
        assertContains(refused.message.orEmpty(), "took longer than 300ms")
    }
}
