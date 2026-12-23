package dev.ryvn.kait.tools.sql

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.sql.ResultSet

/** Rows [first] to [last] of a result, each a JSON array, and whether [more] follow. */
internal class Page(
    val header: String,
    val rows: List<String>,
    private val first: Long,
    private val last: Long,
    private val more: Boolean,
    private val cut: Boolean,
) {
    /** What the page holds and how to go on; it comes first, so shortening the text from its end cannot lose it. */
    fun status(noun: String, fromName: String): String {
        val span = "${noun.replaceFirstChar(Char::uppercase)}s $first to $last"
        val status = when {
            rows.isEmpty() && first == 1L -> "0 ${noun}s."
            rows.isEmpty() -> "0 ${noun}s from $noun $first on: the result ends at $noun $last."
            more -> "$span; more follow. For the next ones call again with the same arguments and $fromName = ${last + 1}."
            first == 1L -> if (last == 1L) "1 $noun, all there is." else "$last ${noun}s, all there are."
            else -> "$span, the end of the result."
        }
        return if (cut) "$status Values that were too long are cut where marked; read one in parts with substr()." else status
    }

    fun lines(): String = rows.joinToString("") { "\n$it" }
}

/** Reads the page from row [from] on: at most [maxRows] rows and [maxCharacters] characters, at least one row. */
internal fun ResultSet.page(from: Long, maxRows: Int, maxCharacters: Int, headed: Boolean): Page {
    val width = metaData.columnCount
    val header = JsonArray((1..width).map { JsonPrimitive(metaData.getColumnLabel(it)) }).toString()
    if (headed && header.length > maxCharacters / 2) {
        throw RefusedQuery("the names of its $width columns alone are too long to return. Select fewer columns.")
    }
    var position = 0L
    while (position < from - 1) {
        if (!next()) return Page(header, emptyList(), from, position, more = false, cut = false)
        position++
    }
    val rows = mutableListOf<String>()
    var room = if (headed) maxCharacters - header.length else maxCharacters
    var cut = false
    while (next()) {
        val whole = if (rows.size < maxRows) row(width, room) else null
        if (whole == null && rows.isNotEmpty()) return Page(header, rows, from, position, more = true, cut)
        val line = whole ?: cutRow(width, room / width) { cut = true }
        rows += line
        position++
        room -= line.length + 1
    }
    return Page(header, rows, from, position, more = false, cut)
}

/** The current row, or null when it is longer than [room]. */
private fun ResultSet.row(width: Int, room: Int): String? {
    var left = room
    val cells = (1..width).map { column ->
        val value = getObject(column)
        if (value is String && value.length > left) return null
        encoded(value).also { left -= it.length }
    }
    return cells.joinToString(",", "[", "]").takeIf { it.length <= room }
}

/** The current row with every text cut to about [share] characters, or whole when the mark would be as long. */
private fun ResultSet.cutRow(width: Int, share: Int, onCut: () -> Unit): String = (1..width).joinToString(",", "[", "]") { column ->
    val value = getObject(column)
    val most = maxOf(share, CUT_MARK_ROOM)
    if (value !is String) return@joinToString encoded(value)
    if (value.length <= most) encoded(value).takeIf { it.length <= most }?.let { return@joinToString it }
    onCut()
    cutText(value, most)
}

private fun cutText(text: String, most: Int): String {
    var keep = most - CUT_MARK_ROOM
    while (true) {
        if (keep > 0 && text[keep - 1].isHighSurrogate()) keep--
        val cut = encoded("${text.take(keep)}[cut, ${text.length} characters]")
        if (keep == 0 || cut.length <= most) return cut
        keep /= 2
    }
}

private const val CUT_MARK_ROOM = 32

private fun encoded(value: Any?): String = when (value) {
    null -> JsonNull
    is ByteArray -> JsonPrimitive("[blob, ${value.size} bytes]")
    is Double -> if (value.isInfinite()) JsonPrimitive(value.toString()) else JsonPrimitive(value)
    is Number -> JsonPrimitive(value)
    else -> JsonPrimitive(value.toString())
}.toString()
