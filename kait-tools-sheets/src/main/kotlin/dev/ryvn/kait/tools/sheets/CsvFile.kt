@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.Path

/**
 * A CSV file by RFC 4180: quoted fields may hold separators, line ends and doubled quotes. The separator is the comma,
 * semicolon or tab that the first line has most of, or what a first line `sep=;` states. An empty field is no value,
 * quoted or not.
 */
internal class CsvFile(private val file: Path, private val budget: Budget) : SheetSource {
    override val typed = false

    override val sheets: List<Sheet> by lazy {
        reader().use { separatorIn(it) }
        listOf(Sheet("data", hidden = false, part = ""))
    }

    override fun extent(sheet: Sheet): Pair<Int, Int>? = null

    override fun rows(sheet: Sheet, onRow: (List<Cell?>) -> Boolean) = reader().use { reader ->
        val stated = statedSeparator(reader)
        val records = Records(reader, stated ?: separatorIn(reader), budget, firstLine = if (stated == null) 1 else 2)
        while (true) {
            val row = records.next() ?: return@use
            if (row.isNotEmpty() && !onRow(row)) return@use
        }
    }

    override fun close() = Unit

    private fun reader(): BufferedReader {
        val start = Files.newInputStream(file).use { it.readNBytes(3) }
        val (mark, charset) = MARKS.firstOrNull { (mark, _) -> start.take(mark.size) == mark } ?: (emptyList<Byte>() to Charsets.UTF_8)
        val bytes = Files.newInputStream(file).apply { skipNBytes(mark.size.toLong()) }
        return BufferedReader(strictReader(bytes, charset), LOOK_AHEAD)
    }

    /** The separator in a first line such as `sep=;`, which is then read; null, with nothing read, when there is none. */
    private fun statedSeparator(reader: BufferedReader): Char? {
        reader.mark(LOOK_AHEAD)
        val start = generateSequence { reader.read().takeIf { it >= 0 }?.toChar() }.take(STATED.length + 1).joinToString("")
        val separator = start.lastOrNull()
        val end = reader.read()
        if (separator == null || !start.dropLast(1).equals(STATED, ignoreCase = true) || !separator.canSeparate() || end !in LINE_ENDS) {
            reader.reset()
            return null
        }
        if (end == '\r'.code) {
            reader.mark(1)
            if (reader.read() != '\n'.code) reader.reset()
        }
        return separator
    }

    private fun Char.canSeparate() = this == '\t' || !isLetterOrDigit() && !isISOControl() && this != '"'

    private fun separatorIn(reader: BufferedReader): Char {
        reader.mark(LOOK_AHEAD)
        val counts = SEPARATORS.associateWith { 0 }.toMutableMap()
        var quoted = false
        var started = false
        for (read in 0 until LOOK_AHEAD - 1) {
            val char = reader.read().takeIf { it >= 0 }?.toChar() ?: break
            if (char == NUL) throw notText()
            if (char == '"') quoted = !quoted
            if (char != '\n' && char != '\r') started = true else if (started && !quoted) break
            if (!quoted) counts.computeIfPresent(char) { _, count -> count + 1 }
        }
        reader.reset()
        return SEPARATORS.maxBy(counts::getValue)
    }

    private companion object {
        const val LOOK_AHEAD = 65_536
        const val SEPARATORS = ",;\t"
        const val STATED = "sep="
        val LINE_ENDS = setOf('\r'.code, '\n'.code, -1)
        val MARKS = listOf(
            listOf(0xEF, 0xBB, 0xBF).map(Int::toByte) to Charsets.UTF_8,
            listOf(0xFE, 0xFF).map(Int::toByte) to Charsets.UTF_16BE,
            listOf(0xFF, 0xFE).map(Int::toByte) to Charsets.UTF_16LE,
        )
    }
}

private const val NUL = '\u0000'

private fun notText() = unreadable("it is neither a workbook nor a text", "Upload an .xlsx workbook or a CSV file.")

/** Fails on a byte that is no text of [charset], where the platform's own reader would put a mark in its place. */
internal fun strictReader(bytes: InputStream, charset: Charset = Charsets.UTF_8) = InputStreamReader(
    bytes,
    charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT),
)

private class Records(private val reader: BufferedReader, private val separator: Char, private val budget: Budget, firstLine: Long) {
    private var line = firstLine
    private var peeked = NOTHING_PEEKED

    /** The next record without the empty fields at its end, or null after the last one. */
    fun next(): List<Cell?>? {
        if (peek() == END) return null
        val fields = mutableListOf<Cell?>()
        var column = 0
        var used = 0
        while (true) {
            val text = field()
            budget.spend(text.length + 1)
            column++
            if (text.isNotEmpty()) {
                if (column > MAX_COLUMNS) throw overLimit("line $line has more than $MAX_COLUMNS columns")
                while (fields.size < column - 1) fields += null
                fields += Cell.text(text)
                used = column
            }
            when (val end = read()) {
                separator.code -> continue
                else -> {
                    if (end == '\r'.code && peek() == '\n'.code) read()
                    line++
                    return fields.subList(0, used)
                }
            }
        }
    }

    /** One field, up to the separator, line end or end of the file behind it. */
    private fun field(): String {
        if (peek() != '"'.code) return StringBuilder().also { while (!endsField(peek())) it.add(read()) }.toString()
        val opened = line
        val text = StringBuilder()
        read()
        while (true) {
            val char = read()
            when {
                char == END -> throw unreadable("the quote opened in line $opened is never closed")
                char != '"'.code -> {
                    if (char == '\n'.code) line++
                    text.add(char)
                }
                peek() == '"'.code -> text.add(read())
                endsField(peek()) -> return text.toString()
                else -> throw unreadable("line $line has text behind a closing quote")
            }
        }
    }

    private fun StringBuilder.add(char: Int) {
        if (char == NUL.code) throw notText()
        if (length >= MAX_CELL_CHARACTERS) throw overLimit("a field in line $line has more than $MAX_CELL_CHARACTERS characters")
        append(char.toChar())
    }

    private fun endsField(char: Int) = char == separator.code || char == '\n'.code || char == '\r'.code || char == END

    private fun peek(): Int {
        if (peeked == NOTHING_PEEKED) peeked = reader.read()
        return peeked
    }

    private fun read(): Int = peek().also { peeked = NOTHING_PEEKED }

    private companion object {
        const val END = -1
        const val NOTHING_PEEKED = -2
    }
}
