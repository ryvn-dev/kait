@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolsBuilder
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.apache.poi.xssf.usermodel.XSSFWorkbook
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/** Creates the workbook [name] in this directory through the second implementation of the format. */
internal fun Path.workbook(name: String = "book.xlsx", fill: XSSFWorkbook.() -> Unit): Path = resolve(name).also { file ->
    XSSFWorkbook().use { book ->
        book.fill()
        Files.newOutputStream(file).use(book::write)
    }
}

/** Adds [rows] to the sheet [name]; a null leaves the cell out. */
internal fun XSSFWorkbook.sheet(name: String, vararg rows: List<Any?>) = createSheet(name).also { sheet ->
    rows.forEachIndexed { at, values ->
        val row = sheet.createRow(at)
        values.forEachIndexed { column, value ->
            when (value) {
                null -> Unit
                is Number -> row.createCell(column).setCellValue(value.toDouble())
                is Boolean -> row.createCell(column).setCellValue(value)
                else -> row.createCell(column).setCellValue(value.toString())
            }
        }
    }
}

internal fun Path.salesWorkbook(): Path = workbook {
    sheet(
        "Sales",
        listOf("region", "amount", "Unit Price"),
        listOf("North", 10.5, 3),
        listOf("South", 20, null),
        listOf("North", 5, 7),
    )
    sheet("Notes", listOf("note"), listOf("checked by Ann"))
}

internal fun Path.text(name: String, text: String): Path = Files.writeString(resolve(name), text)

private const val MAIN = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
private const val RELATIONS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"

/** The parts of a small workbook with one sheet called `S`, to change by hand. */
internal fun parts(
    rows: String,
    workbook: String = "<sheets><sheet name=\"S\" sheetId=\"1\" r:id=\"r1\"/></sheets>",
    shared: String = "",
    styles: String = "",
): Map<String, String> = mapOf(
    "_rels/.rels" to "<Relationships><Relationship Id=\"m\" Type=\"$RELATIONS/officeDocument\" Target=\"xl/workbook.xml\"/></Relationships>",
    "xl/_rels/workbook.xml.rels" to "<Relationships><Relationship Id=\"r1\" Type=\"$RELATIONS/worksheet\" Target=\"worksheets/sheet1.xml\"/>" +
        "<Relationship Id=\"r2\" Type=\"$RELATIONS/sharedStrings\" Target=\"/xl/sharedStrings.xml\"/>" +
        "<Relationship Id=\"r3\" Type=\"$RELATIONS/styles\" Target=\"styles.xml\"/></Relationships>",
    "xl/workbook.xml" to "<workbook xmlns=\"$MAIN\" xmlns:r=\"$RELATIONS\">$workbook</workbook>",
    "xl/worksheets/sheet1.xml" to "<worksheet xmlns=\"$MAIN\"><sheetData>$rows</sheetData></worksheet>",
    "xl/sharedStrings.xml" to "<sst xmlns=\"$MAIN\">$shared</sst>",
    "xl/styles.xml" to "<styleSheet xmlns=\"$MAIN\">$styles</styleSheet>",
)

/** Zips [parts]; a part given in [streamed] is written piece by piece, so it can be far larger than memory should hold. */
internal fun Path.zip(name: String, parts: Map<String, String>, streamed: Map<String, Sequence<String>> = emptyMap()): Path =
    resolve(name).also { file ->
        ZipOutputStream(Files.newOutputStream(file).buffered()).use { zip ->
            (parts - streamed.keys).forEach { (part, text) ->
                zip.putNextEntry(ZipEntry(part))
                zip.write(text.toByteArray())
            }
            streamed.forEach { (part, pieces) ->
                zip.putNextEntry(ZipEntry(part))
                pieces.forEach { zip.write(it.toByteArray()) }
            }
        }
    }

internal fun Path.names(): List<String> = listDirectoryEntries().map { it.name }.sorted()

/** The rows of [sql] on the database in this file, through an ordinary connection. */
internal fun Path.query(sql: String): List<List<Any?>> = DriverManager.getConnection("jdbc:sqlite:$this").use { connection ->
    connection.createStatement().use { statement ->
        statement.executeQuery(sql).use { rows ->
            generateSequence { if (rows.next()) (1..rows.metaData.columnCount).map(rows::getObject) else null }.toList()
        }
    }
}

/** The kit's tools as an adapter calls them: a failed call throws what the agent would turn into an error result. */
internal class Kit<C>(private val context: C, register: ToolsBuilder<C>.() -> Unit) {
    private val tools = ToolsBuilder<C>().apply(register).buildManaged()

    val names: List<String> = tools.map { it.name }

    fun description(tool: String): String = tools.single { it.name == tool }.description

    suspend fun call(tool: String, arguments: JsonObjectBuilder.() -> Unit = {}): String =
        tools.single { it.name == tool }.call(buildJsonObject(arguments), context)

    suspend fun describe(sheet: String): String = call("sheet_describe") { put("sheet", sheet) }

    suspend fun read(sheet: String, vararg columns: String, fromRow: Long? = null): String = call("sheet_read") {
        put("sheet", sheet)
        if (columns.isNotEmpty()) put("columns", kotlinx.serialization.json.JsonArray(columns.map(::jsonText)))
        if (fromRow != null) put("fromRow", fromRow)
    }
}

private fun jsonText(text: String) = kotlinx.serialization.json.JsonPrimitive(text)

internal fun kit(file: Path): Kit<Unit> = SheetFile.open(file).let { opened -> Kit(Unit) { sheetTools { opened } } }
