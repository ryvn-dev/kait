@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import java.io.Closeable
import java.nio.file.Files
import java.nio.file.Path

/** [renamed] says that the file gives this [name], without the number behind it, to an earlier sheet too. */
internal class Sheet(val name: String, val hidden: Boolean, val part: String, val renamed: Boolean = false)

/** One open file: its sheets and, for each, the rows that hold a value. */
internal interface SheetSource : Closeable {
    val sheets: List<Sheet>

    /** False when the format has only text, so that what a column holds is judged by how all its values look. */
    val typed: Boolean

    /** The last row and column in use as the file states them, unchecked; null when it states none. */
    fun extent(sheet: Sheet): Pair<Int, Int>?

    /** Calls [onRow] for each row that holds a value until it returns false; a row ends at its last value. */
    fun rows(sheet: Sheet, onRow: (List<Cell?>) -> Boolean)
}

/**
 * Reads [sheet] as a table: the first row is the header, and [onRow] gets every later one until it returns false.
 * Null when the sheet holds no value at all.
 */
internal fun SheetSource.table(sheet: Sheet, onRow: (List<Cell?>) -> Boolean): Header? {
    var header: Header? = null
    rows(sheet) { row ->
        if (header == null) {
            header = Header(row)
            true
        } else {
            onRow(row)
        }
    }
    return header
}

private val ZIP = byteArrayOf(0x50, 0x4B)
private val OLE2 = byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte())

internal fun openSource(file: Path, limits: Limits, budget: Budget): SheetSource {
    if (Files.size(file) > limits.maxBytes) throw overLimit("it is larger than ${limits.maxBytes} bytes")
    val start = Files.newInputStream(file).use { it.readNBytes(4) }
    return when {
        start.take(2) == ZIP.toList() -> Workbook(file, budget)
        start.toList() == OLE2.toList() -> throw unreadable(
            "it is an old .xls workbook, or it is protected with a password",
            "Save it as .xlsx without a password and upload that.",
        )
        else -> CsvFile(file, budget)
    }
}
