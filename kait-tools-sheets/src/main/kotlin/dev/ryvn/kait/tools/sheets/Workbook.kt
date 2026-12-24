@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/**
 * An Office Open XML workbook: a zip archive of XML parts. Only the parts that hold sheets, shared texts and number
 * formats are opened, so what a macro, a link or an embedded file would do never starts.
 */
internal class Workbook(file: Path, private val budget: Budget) : SheetSource {
    private val zip = ZipFile(file.toFile())
    private var systemOf1904 = false

    override val typed = true

    override val sheets: List<Sheet>

    private val relations: Map<String, Relation>
    private val texts by lazy(LazyThreadSafetyMode.NONE) { sharedTexts() }
    private val formats by lazy(LazyThreadSafetyMode.NONE) { cellFormats() }

    init {
        try {
            if (zip.size() > MAX_PARTS) throw overLimit("the workbook has more than $MAX_PARTS parts")
            if (zip.getEntry("mimetype") != null) {
                throw unreadable("it is an OpenDocument file (.ods)", "Save it as .xlsx and upload that.")
            }
            val main = relationsOf("").values.firstOrNull { it.type == "officeDocument" }?.part ?: "xl/workbook.xml"
            if (main.endsWith(".bin")) throw unreadable("it is a binary workbook (.xlsb)", "Save it as .xlsx and upload that.")
            relations = relationsOf(main)
            sheets = sheetsOf(main)
        } catch (e: Throwable) {
            zip.close()
            throw e
        }
    }

    override fun extent(sheet: Sheet): Pair<Int, Int>? = xml(sheet.part) { xml ->
        var last: String? = null
        xml.forEachStart {
            if (xml.name == "dimension") last = xml.attribute("ref")?.substringAfter(':')
            last == null && xml.name != "sheetData"
        }
        last?.let { cell ->
            val row = cell.dropWhile { it in 'A'..'Z' }.toIntOrNull() ?: return@let null
            columnOf(cell)?.let { column -> row to column + 1 }
        }
    }

    override fun rows(sheet: Sheet, onRow: (List<Cell?>) -> Boolean): Unit = xml(sheet.part) { xml ->
        var row = mutableListOf<Cell?>()
        var column = -1
        while (xml.next()) {
            when (xml.name) {
                "row" -> if (xml.isStart) {
                    row = mutableListOf()
                    column = -1
                } else if (row.isNotEmpty() && !onRow(row)) {
                    return@xml
                }
                "c" -> if (xml.isStart) {
                    val at = xml.attribute("r")
                    val here = if (at == null) column + 1 else columnOf(at) ?: throw damaged(sheet, at)
                    if (here <= column) throw damaged(sheet, at)
                    column = here
                    val cell = cell(xml) ?: continue
                    if (column >= MAX_COLUMNS) throw overLimit("a sheet has more than $MAX_COLUMNS columns")
                    while (row.size < column) row += null
                    row += cell
                }
                "sheetData" -> if (!xml.isStart) return@xml
            }
        }
    }

    /** Reads the cell just started, up to its end; null when it is empty. */
    private fun cell(xml: Xml): Cell? {
        val at = xml.attribute("r")
        val type = xml.attribute("t") ?: "n"
        val style = xml.attribute("s")
        var stored: String? = null
        var formula = false
        while (xml.next() && !(xml.name == "c" && !xml.isStart)) {
            if (!xml.isStart) continue
            when (xml.name) {
                "f" -> formula = true
                "v" -> stored = xml.text()
                "is" -> stored = xml.text(within = "t", without = PHONETIC)
            }
        }
        val value = stored
        if (value == null || value.isBlank() && type !in TEXT_TYPES) return if (formula) Cell.NOT_STORED else null
        return when (type) {
            "s" -> texts.getOrNull(value.trim().toIntOrNull() ?: -1)?.let { budget.spend(it.length); Cell.text(it) }
                ?: if (value.trim().toIntOrNull() in texts.indices) null else throw damaged(null, at)
            "str", "inlineStr" -> Cell.text(unescaped(value))
            "b" -> Cell(Cell.Kind.Boolean, value.trim() == "1" || value.trim() == "true")
            "e" -> Cell(Cell.Kind.Error, value.trim())
            "d" -> Cell(Cell.Kind.Date, value.trim())
            "n" -> number(value.trim(), style) ?: throw damaged(null, at)
            else -> throw damaged(null, at)
        }
    }

    private fun number(value: String, style: String?): Cell? {
        val number = Cell.number(value) ?: return null
        val format = style?.toIntOrNull()?.let(formats::getOrNull) ?: return number
        if (format.digits > 0) return (number.value as? Long)?.let { Cell(Cell.Kind.Text, padded(it, format.digits)) } ?: number
        val serial = (number.value as? Number)?.toDouble() ?: return number
        return format.date?.text(serial, systemOf1904)?.let { Cell(Cell.Kind.Date, it) } ?: number
    }

    private fun padded(number: Long, digits: Int): String =
        (if (number < 0) "-" else "") + number.toString().removePrefix("-").padStart(digits, '0').also { budget.spend(it.length) }

    override fun close() = zip.close()

    private fun sheetsOf(main: String): List<Sheet> = xml(main) { xml ->
        val found = mutableListOf<Sheet>()
        var isWorkbook = false
        xml.forEachStart {
            when (xml.name) {
                "workbook" -> isWorkbook = true
                "workbookPr" -> systemOf1904 = xml.attribute("date1904") in setOf("1", "true")
                "sheet" -> {
                    val relation = relations[xml.attribute("id")]
                    if (relation?.type == "worksheet") {
                        val name = xml.attribute("name").orEmpty()
                        if (name.length > MAX_SHEET_NAME) throw overLimit("the name of a sheet has more than $MAX_SHEET_NAME characters")
                        found += Sheet(name, xml.attribute("state").let { it != null && it != "visible" }, relation.part)
                        if (found.size > MAX_SHEETS) throw overLimit("the workbook has more than $MAX_SHEETS sheets")
                    }
                }
            }
            true
        }
        if (!isWorkbook) throw notAWorkbook()
        toldApart(found)
    }

    /** [sheets], where a name that an earlier one has gets the first number behind it that makes it a new one. */
    private fun toldApart(sheets: List<Sheet>): List<Sheet> {
        val used = sheets.mapTo(mutableSetOf()) { it.name.lowercase() }
        val seen = mutableSetOf<String>()
        return sheets.map { if (seen.add(it.name)) it else Sheet(unusedName(it.name, used), it.hidden, it.part, renamed = true) }
    }

    private class Relation(val type: String, val part: String)

    /** What the part [source] refers to, by id. A target outside the file is left out, so nothing can lead to it. */
    private fun relationsOf(source: String): Map<String, Relation> {
        val directory = source.substringBeforeLast('/', "")
        val part = listOf(directory, "_rels", "${source.substringAfterLast('/')}.rels").filter { it.isNotEmpty() }.joinToString("/")
        if (zip.getEntry(part) == null) {
            if (source.isEmpty()) throw notAWorkbook()
            return emptyMap()
        }
        return xml(part) { xml ->
            val found = mutableMapOf<String, Relation>()
            xml.forEachStart {
                val id = xml.attribute("Id")
                val target = xml.attribute("Target")
                if (xml.name == "Relationship" && id != null && target != null && xml.attribute("TargetMode") != "External") {
                    found[id] = Relation(xml.attribute("Type").orEmpty().substringAfterLast('/'), resolved(directory, target))
                    if (found.size > MAX_PARTS) throw overLimit("the workbook has more than $MAX_PARTS relationships")
                }
                true
            }
            found
        }
    }

    private fun resolved(directory: String, target: String): String {
        val path = ArrayDeque<String>()
        (if (target.startsWith('/')) target else "$directory/$target").split('/').forEach {
            when (it) {
                "", "." -> Unit
                ".." -> path.removeLastOrNull()
                else -> path += it
            }
        }
        return path.joinToString("/")
    }

    private fun sharedTexts(): List<String> {
        val part = relations.values.firstOrNull { it.type == "sharedStrings" }?.part ?: return emptyList()
        return xml(part) { xml ->
            val found = mutableListOf<String>()
            var characters = 0L
            xml.forEachStart {
                if (xml.name == "si") {
                    val text = unescaped(xml.text(within = "t", without = PHONETIC))
                    characters += text.length
                    if (characters > MAX_SHARED_CHARACTERS || found.size >= MAX_SHARED_TEXTS) {
                        throw overLimit("the workbook has more than $MAX_SHARED_TEXTS different texts, or $MAX_SHARED_CHARACTERS characters in them")
                    }
                    found += text
                }
                true
            }
            found
        }
    }

    /** What a number format changes: a number is a [date], or a code of at least so many [digits]. */
    private class NumberFormat(val date: DateFormat?, val digits: Int = 0) {
        companion object {
            fun of(code: String) = NumberFormat(DateFormat.of(code), if (LEADING_ZEROS.matches(code)) code.length else 0)
        }
    }

    /** The number format of each style a cell can name. */
    private fun cellFormats(): List<NumberFormat> {
        val part = relations.values.firstOrNull { it.type == "styles" }?.part ?: return emptyList()
        return xml(part) { xml ->
            val own = mutableMapOf<String, NumberFormat>()
            val found = mutableListOf<NumberFormat>()
            var inCells = false
            while (xml.next()) {
                when (xml.name) {
                    "cellXfs" -> inCells = xml.isStart
                    "numFmt" -> if (xml.isStart && !inCells) {
                        own[xml.attribute("numFmtId").orEmpty()] = NumberFormat.of(xml.attribute("formatCode").orEmpty())
                    }
                    "xf" -> if (xml.isStart && inCells) {
                        val id = xml.attribute("numFmtId").orEmpty()
                        found += own[id] ?: NumberFormat(DateFormat.builtIn(id.toIntOrNull() ?: 0))
                    }
                }
                if (own.size > MAX_FORMATS || found.size > MAX_FORMATS) throw overLimit("the workbook has more than $MAX_FORMATS formats")
            }
            found
        }
    }

    private fun <T> xml(part: String, block: (Xml) -> T): T {
        val entry = zip.getEntry(part) ?: throw unreadable("the workbook is damaged: a part of it is missing")
        return Xml(Unpacked(zip.getInputStream(entry), entry), budget).use(block)
    }

    /** Counts what comes out of the archive as it comes: the sizes an archive states about itself can be false. */
    private inner class Unpacked(packed: InputStream, private val entry: ZipEntry) : FilterInputStream(packed) {
        private var unpacked = 0L

        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }

        override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
            val read = super.read(buffer, offset, count)
            if (read <= 0) return read
            unpacked += read
            budget.spend(read)
            if (unpacked > ALWAYS_UNPACKED && unpacked / MAX_RATIO > entry.compressedSize) {
                throw overLimit("a part of the workbook unpacks to more than $MAX_RATIO times its size")
            }
            return read
        }
    }

    private fun notAWorkbook() = unreadable("it is a zip archive, but not a workbook", "Upload an .xlsx workbook or a CSV file.")

    private fun damaged(sheet: Sheet?, cell: String?) = unreadable(
        "the workbook is damaged at cell ${cell.orEmpty().take(MAX_CELL_NAME).ifEmpty { "without a name" }}" + if (sheet == null) "" else " of a sheet",
    )

    private companion object {
        const val MAX_PARTS = 2_000
        const val MAX_SHEETS = 1_000
        const val MAX_SHEET_NAME = 255
        const val MAX_FORMATS = 100_000
        const val MAX_SHARED_TEXTS = 500_000
        const val MAX_SHARED_CHARACTERS = 32_000_000L
        const val MAX_RATIO = 100
        const val ALWAYS_UNPACKED = 1_000_000
        const val MAX_CELL_NAME = 10

        /** Reading aids of a text in East Asian scripts, which are not part of it. */
        const val PHONETIC = "rPh"
        val TEXT_TYPES = setOf("str", "inlineStr")
        val LEADING_ZEROS = Regex("0{2,255}")
        val ESCAPED = Regex("_x([0-9A-Fa-f]{4})_")

        /** The position, from 0, of the column in the cell name [at], such as 27 for `AB12`; null when it is no cell name. */
        fun columnOf(at: String): Int? {
            var column = 0
            var letters = 0
            while (letters < at.length && letters <= 3 && at[letters] in 'A'..'Z') column = column * 26 + (at[letters++] - 'A' + 1)
            return if (column in 1..16_384 && letters < at.length && at[letters] in '1'..'9') column - 1 else null
        }

        /** The format writes a character XML cannot hold as `_x000B_`. */
        fun unescaped(text: String): String =
            if ("_x" in text) ESCAPED.replace(text) { it.groupValues[1].toInt(16).toChar().toString() } else text
    }
}
