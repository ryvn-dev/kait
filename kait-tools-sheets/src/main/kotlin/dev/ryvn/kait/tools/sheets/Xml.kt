@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.tools.sheets

import dev.ryvn.kait.ExperimentalKaitApi
import java.io.Closeable
import java.io.FilterReader
import java.io.InputStream
import java.io.Reader
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException
import javax.xml.stream.XMLStreamReader

/**
 * Reads one part of a workbook element by element. The part is untrusted: a document type is refused, so there is no
 * entity to expand and nothing outside to fetch, and what the parser keeps in memory is bounded.
 */
internal class Xml(part: InputStream, private val budget: Budget) : Closeable {
    private val markup = Markup(strictReader(part))
    private val reader: XMLStreamReader = XMLInputFactory.newDefaultFactory().apply {
        setProperty(XMLInputFactory.SUPPORT_DTD, false)
        setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
        setXMLResolver { _, _, _, _ -> throw XMLStreamException("Nothing outside the file is read.") }
    }.createXMLStreamReader(markup)
    private val names = mutableSetOf<String>()
    private var depth = 0

    /** The name of the element the last [next] came to, without its prefix. */
    val name: String get() = reader.localName

    val isStart: Boolean get() = reader.eventType == XMLStreamConstants.START_ELEMENT

    /** Goes to the next start or end of an element; false at the end of the part. */
    fun next(): Boolean {
        while (reader.hasNext()) {
            if (advance() == XMLStreamConstants.START_ELEMENT || reader.eventType == XMLStreamConstants.END_ELEMENT) return true
        }
        return false
    }

    /** Calls [onStart] at the start of each element, until it returns false. */
    fun forEachStart(onStart: () -> Boolean) {
        while (next()) if (isStart && !onStart()) return
    }

    /** The attribute called [name], whatever its prefix. */
    fun attribute(name: String): String? =
        (0 until reader.attributeCount).firstOrNull { reader.getAttributeLocalName(it) == name }?.let(reader::getAttributeValue)

    /**
     * The text up to the end of the element just started: all of it, or only the text in the elements called [within],
     * since what stands between them is the layout of the XML. The text in the elements called [without] is left out.
     */
    fun text(within: String? = null, without: String? = null): String {
        val text = StringBuilder()
        val end = depth - 1
        var takenFrom = if (within == null) depth else Int.MAX_VALUE
        var skippedFrom = Int.MAX_VALUE
        while (depth > end) {
            if (!reader.hasNext()) break
            when (advance()) {
                XMLStreamConstants.START_ELEMENT -> {
                    if (name == within && depth < takenFrom) takenFrom = depth
                    if (name == without && depth < skippedFrom) skippedFrom = depth
                }
                XMLStreamConstants.END_ELEMENT -> {
                    if (depth < takenFrom) takenFrom = Int.MAX_VALUE
                    if (depth < skippedFrom) skippedFrom = Int.MAX_VALUE
                }
                XMLStreamConstants.CHARACTERS, XMLStreamConstants.SPACE, XMLStreamConstants.CDATA -> if (takenFrom != Int.MAX_VALUE && skippedFrom == Int.MAX_VALUE) {
                    if (text.length + reader.textLength > MAX_CELL_CHARACTERS) {
                        throw overLimit("a text in the workbook has more than $MAX_CELL_CHARACTERS characters")
                    }
                    text.append(reader.textCharacters, reader.textStart, reader.textLength)
                }
            }
        }
        return text.toString()
    }

    private fun advance(): Int {
        val event = reader.next()
        budget.step()
        if (event == XMLStreamConstants.START_ELEMENT) {
            if (++depth > MAX_DEPTH) throw overLimit("the elements of the workbook are nested deeper than $MAX_DEPTH")
            remember()
        } else if (event == XMLStreamConstants.END_ELEMENT) {
            depth--
        }
        return event
    }

    /** The parser keeps every name it has met for as long as it lives. */
    private fun remember() {
        keep(reader.localName)
        keep(reader.prefix)
        for (i in 0 until reader.attributeCount) {
            keep(reader.getAttributeLocalName(i))
            keep(reader.getAttributePrefix(i))
        }
        for (i in 0 until reader.namespaceCount) keep(reader.getNamespacePrefix(i))
    }

    private fun keep(name: String?) {
        if (name != null && names.add(name) && names.size > MAX_NAMES) {
            throw overLimit("a part of the workbook uses more than $MAX_NAMES names")
        }
    }

    override fun close() {
        reader.close()
        markup.close()
    }

    private companion object {
        const val MAX_DEPTH = 100
        const val MAX_NAMES = 2_000
    }
}

/**
 * Passes the characters of a part on, and stops at what the parser would take into memory whole however long it is: a
 * tag with its attributes, a comment, an instruction or a character block of over [MAX_LENGTH] characters. It also
 * refuses a document type before the parser sees it.
 */
private class Markup(part: Reader) : FilterReader(part) {
    private enum class In { Text, Opening, Tag, Bang, Comment, Characters, Instruction }

    private var state = In.Text
    private var quote = NONE
    private var length = 0
    private var before = NONE
    private var beforeThat = NONE
    private var atStart = true

    override fun read(buffer: CharArray, offset: Int, count: Int): Int {
        var read = super.read(buffer, offset, count)
        if (read <= 0) return read
        if (atStart) {
            atStart = false
            if (buffer[offset] == BYTE_ORDER_MARK) {
                buffer.copyInto(buffer, offset, offset + 1, offset + read)
                if (--read == 0) return read(buffer, offset, count)
            }
        }
        for (i in offset until offset + read) see(buffer[i])
        return read
    }

    override fun read(): Int = CharArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].code }

    private fun see(char: Char) {
        if (state == In.Text) {
            if (char == '<') enter(In.Opening)
            return
        }
        if (++length > MAX_LENGTH) throw overLimit("a tag or comment in the workbook has more than $MAX_LENGTH characters")
        when (state) {
            In.Opening -> when (char) {
                '!' -> state = In.Bang
                '?' -> state = In.Instruction
                else -> state = In.Tag
            }
            In.Bang -> when (char) {
                '-' -> enter(In.Comment)
                '[' -> enter(In.Characters)
                else -> throw unreadable("a part of the workbook declares a document type, which workbooks never do")
            }
            In.Tag -> when {
                quote != NONE -> if (char == quote) quote = NONE
                char == '"' || char == '\'' -> quote = char
                char == '>' -> state = In.Text
            }
            In.Comment -> if (char == '>' && before == '-' && beforeThat == '-') state = In.Text
            In.Characters -> if (char == '>' && before == ']' && beforeThat == ']') state = In.Text
            In.Instruction -> if (char == '>' && before == '?') state = In.Text
            In.Text -> Unit
        }
        beforeThat = before
        before = char
    }

    private fun enter(next: In) {
        state = next
        length = 0
        before = NONE
        beforeThat = NONE
    }

    private companion object {
        const val NONE = '\u0000'
        const val BYTE_ORDER_MARK = '\uFEFF'
        const val MAX_LENGTH = 1_000_000
    }
}
