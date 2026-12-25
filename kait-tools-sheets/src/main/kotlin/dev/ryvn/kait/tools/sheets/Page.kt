package dev.ryvn.kait.tools.sheets

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** Collects the entries from number [from] on until [maxRows] of them or [characters] are full, at least one. */
internal class Page(private val from: Long, private val maxRows: Int, characters: Int) {
    private val lines = mutableListOf<String>()
    private var room = characters
    private var passed = 0L
    private var more = false
    private var cut = false

    /** Takes the next entry: [whole] gives it unless it is longer than the room, [shortened] cuts it. False: read no further. */
    fun add(whole: (room: Int) -> String?, shortened: (room: Int) -> String): Boolean {
        if (passed < from - 1) {
            passed++
            return true
        }
        var line = if (lines.size < maxRows) whole(room) else null
        if (line == null && lines.isNotEmpty()) {
            more = true
            return false
        }
        if (line == null) {
            cut = true
            line = shortened(room)
        }
        lines += line
        passed++
        room -= line.length + 1
        return true
    }

    /** Leaves [characters] less room for the entries that follow. */
    fun reserve(characters: Int) {
        room -= characters
    }

    /** What the page holds and how to go on; it comes first, so shortening the text from its end cannot lose it. */
    fun status(noun: String, fromName: String): String {
        val span = "${noun.replaceFirstChar(Char::uppercase)}s $from to $passed"
        val status = when {
            lines.isEmpty() && from == 1L -> "0 ${noun}s."
            lines.isEmpty() -> "0 ${noun}s from $noun $from on: there are $passed."
            more -> "$span; this is not all of them. Before you answer, call this tool again yourself with the same arguments " +
                "and $fromName = ${passed + 1}."
            from == 1L -> if (passed == 1L) "1 $noun, all there is." else "$passed ${noun}s, all there are."
            else -> "$span, the last ones."
        }
        return if (cut) "$status Values that were too long are cut where marked; ask for fewer columns to read more of one." else status
    }

    fun lines(): String = lines.joinToString("") { "\n$it" }
}

/** The page of [entries], which are short enough to be never cut. */
internal fun pageOf(entries: List<String>, from: Long, maxRows: Int, characters: Int): Page = Page(from, maxRows, characters).also { page ->
    for (entry in entries) if (!page.add({ room -> entry.takeIf { it.length <= room } }, { entry })) break
}

internal fun Page.addRow(cells: List<Cell?>): Boolean = add({ room -> whole(cells, room) }, { room -> shortened(cells, room / maxOf(cells.size, 1)) })

/** [cells] as a JSON array, or null when it is longer than [room]. */
private fun whole(cells: List<Cell?>, room: Int): String? {
    var left = room
    val values = cells.map { cell ->
        if (cell?.value is String && cell.value.length > left) return null
        encoded(cell?.value).also { left -= it.length }
    }
    return values.joinToString(",", "[", "]").takeIf { it.length <= room }
}

/** [cells] with every text cut to about [share] characters, or whole when the mark would be as long. */
private fun shortened(cells: List<Cell?>, share: Int): String = cells.joinToString(",", "[", "]") { cell ->
    val value = cell?.value
    val most = maxOf(share, CUT_MARK_ROOM)
    if (value !is String) return@joinToString encoded(value)
    encoded(value).takeIf { value.length <= most && it.length <= most } ?: cutText(value, most)
}

private fun cutText(text: String, most: Int): String {
    var keep = most - CUT_MARK_ROOM
    while (true) {
        val cut = encoded("${text.safeTake(keep)}[cut, ${text.length} characters]")
        if (keep == 0 || cut.length <= most) return cut
        keep /= 2
    }
}

private const val CUT_MARK_ROOM = 32

internal fun encoded(value: Any?): String = when (value) {
    null -> JsonNull.toString()
    is Number -> JsonPrimitive(value).toString()
    is Boolean -> JsonPrimitive(value).toString()
    is List<*> -> value.joinToString(",", "[", "]", transform = ::encoded)
    else -> JsonPrimitive(value.toString()).toString()
}

internal fun encodedNames(names: List<String>): String = JsonArray(names.map(::JsonPrimitive)).toString()
