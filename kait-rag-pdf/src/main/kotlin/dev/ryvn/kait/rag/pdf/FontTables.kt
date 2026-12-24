package dev.ryvn.kait.rag.pdf

import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSNumber
import org.apache.pdfbox.cos.COSStream
import java.io.InputStream
import java.io.PushbackInputStream
import java.util.Collections
import java.util.IdentityHashMap

/**
 * Refuses a font before the parser loads it when a table in it names more characters than a font can have. Ten bytes can
 * name a range of two billion, and the parser makes an entry for each one without a look at the clock.
 */
internal class FontTables(private val guard: Guard) {
    private val checked: MutableSet<COSDictionary> = Collections.newSetFromMap(IdentityHashMap())
    private var named = 0L

    fun requireWithinLimit(font: COSDictionary) {
        if (!checked.add(font)) return
        listOf(COSName.TO_UNICODE, COSName.ENCODING).forEach { name ->
            (font.getDictionaryObject(name) as? COSStream)?.let { map ->
                named = 0
                PushbackInputStream(map.createInputStream().buffered()).use { CharacterMap(it, guard::checkTime, ::add).read() }
            }
        }
        val described = font.getCOSArray(COSName.DESCENDANT_FONTS)?.takeIf { it.size() > 0 }?.getObject(0) as? COSDictionary ?: return
        described.getCOSArray(COSName.W)?.let { addRanges(it, values = 1) }
        described.getCOSArray(COSName.W2)?.let { addRanges(it, values = 3) }
    }

    /** Reads `first [value ...]` and `first last value`, with as many [values] for each glyph. */
    private fun addRanges(widths: COSArray, values: Int) {
        named = 0
        var at = 0
        while (at < widths.size() - 1) {
            val first = widths.getObject(at++) as? COSNumber ?: continue
            val second = widths.getObject(at++)
            if (second is COSArray) continue
            // The parser counts up to the last glyph and one more, which never comes behind the largest number.
            if (second is COSNumber) add(first.intValue(), second.intValue().let { if (it == Int.MAX_VALUE) Long.MAX_VALUE / 2 else it.toLong() })
            at += values
        }
    }

    private fun add(first: Int, last: Long) {
        val range = maxOf(0, last - first + 1)
        named += range
        if (range > MAX_CHARACTERS || named > MAX_CHARACTERS * REPEATED) guard.stopForGood("has a font with a table of more than $MAX_CHARACTERS characters")
    }

    private companion object {
        /** The parts of a font are numbered with 16 bits. */
        const val MAX_CHARACTERS = 65_536L

        /** A table may name a character again, to say something else of it than a range before. */
        const val REPEATED = 4
    }
}

/**
 * Reads a character map token by token as the parser does, and calls [onRange] for each range the parser would write out.
 * It has to agree with the parser on where a token ends: a range could hide behind any difference.
 */
private class CharacterMap(private val input: PushbackInputStream, private val onToken: () -> Unit, private val onRange: (Int, Long) -> Unit) {
    private class Operator(val name: String)

    private object Name

    private object Other

    private object EndOfArray

    fun read() {
        var before: Any? = null
        while (true) {
            val token = next() ?: return
            if (token is Operator && token.name == "endcmap") return
            if (token is Operator && token.name == "beginbfrange" && before is Number && !ranges(before.toInt())) return
            before = token
        }
    }

    /** Reads up to [count] ranges; false when the parser gives the map up here. */
    private fun ranges(count: Int): Boolean {
        repeat(count) {
            val first = next()
            if (first is Operator) return true
            val last = next()
            if (last is Operator) return true
            if (first !is ByteArray || last !is ByteArray) return false
            if (number(last) < number(first)) return true
            if ((next() as? ByteArray)?.isNotEmpty() == true) onRange(number(first), number(last).toLong())
        }
        return true
    }

    private fun number(code: ByteArray): Int = code.fold(0) { number, byte -> (number shl 8) or (byte.toInt() and 0xFF) }

    private fun next(): Any? {
        onToken()
        var char = input.read()
        while (char in BLANKS) char = input.read()
        return when (char.takeIf { it >= 0 }?.toChar()) {
            null -> null
            '%' -> Other.also { until { it == '\n'.code || it == '\r'.code } }
            '(' -> Other.also { until { it == ')'.code } }
            '/' -> Name.also { word(char) }
            '[' -> Other.also { while (true) if (next().let { it == null || it == EndOfArray }) break }
            ']' -> EndOfArray
            '<' -> code()
            '>' -> if (input.read() == '>'.code) Other else null
            in '0'..'9' -> numeral(char)
            else -> Operator(word(char))
        }
    }

    private fun until(isEnd: (Int) -> Boolean) {
        while (true) if (input.read().let { it < 0 || isEnd(it) }) return
    }

    private fun word(start: Int): String {
        val word = StringBuilder().append(start.toChar())
        while (true) {
            val char = input.read()
            if (char < 0 || char in SPACES) return word.toString()
            if (char.toChar() in DELIMITERS || start != '/'.code && Character.isDigit(char)) {
                input.unread(char)
                return word.toString()
            }
            word.append(char.toChar())
        }
    }

    private fun numeral(start: Int): Any? {
        val digits = StringBuilder().append(start.toChar())
        while (true) {
            val char = input.read()
            if (char >= 0 && (Character.isDigit(char) || char == '.'.code)) digits.append(char.toChar())
            else {
                if (char >= 0) input.unread(char)
                return digits.toString().let { if ('.' in it) it.toDoubleOrNull() else it.toIntOrNull() }
            }
        }
    }

    /** The bytes between `<` and `>`, or a dictionary, which ends at the first key that is no name. */
    private fun code(): Any? {
        var char = input.read()
        if (char == '<'.code) {
            while (next() == Name) next()
            return Other
        }
        val digits = mutableListOf<Int>()
        while (char >= 0 && char != '>'.code) {
            if (char !in SPACES) digits += Character.digit(char, 16).also { if (it < 0 || digits.size > MAX_DIGITS) return null }
            char = input.read()
        }
        return digits.chunked(2).map { (it[0] * 16 + (it.getOrNull(1) ?: 0)).toByte() }.toByteArray()
    }

    private companion object {
        val SPACES = setOf('\n'.code, '\r'.code, ' '.code)
        val BLANKS = SPACES + '\t'.code
        const val DELIMITERS = "%()/<>[]{}"
        const val MAX_DIGITS = 1_024
    }
}
