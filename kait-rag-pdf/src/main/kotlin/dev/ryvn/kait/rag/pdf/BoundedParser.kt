package dev.ryvn.kait.rag.pdf

import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSBase
import org.apache.pdfbox.cos.COSDictionary
import org.apache.pdfbox.cos.COSInputStream
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSObjectKey
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.filter.DecodeOptions
import org.apache.pdfbox.filter.FilterFactory
import org.apache.pdfbox.io.RandomAccessRead
import org.apache.pdfbox.io.RandomAccessReadView
import org.apache.pdfbox.io.RandomAccessStreamCache
import org.apache.pdfbox.pdfparser.PDFParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.DataFormatException
import java.util.zip.Inflater
import kotlin.math.abs

/** The parser, with every stream of the file as a [BoundedStream], those it unpacks while it opens the file included. */
internal class BoundedParser(
    source: RandomAccessRead,
    private val scratch: RandomAccessStreamCache,
    private val guard: Guard,
) : PDFParser(source, "", null, null, { scratch }) {
    private var lastView: RandomAccessReadView? = null

    /** Whether the file could not be decrypted without a password. */
    var locked = false
        private set

    override fun createRandomAccessReadView(startPosition: Long, streamLength: Long): RandomAccessReadView =
        super.createRandomAccessReadView(startPosition, streamLength).also { lastView = it }

    override fun parseCOSStream(dictionary: COSDictionary): COSStream {
        guard.checkTime()
        val parsed = super.parseCOSStream(dictionary)
        val bounded = BoundedStream(scratch, checkNotNull(lastView), guard)
        parsed.entrySet().forEach { (name, value) -> bounded.setItem(name, value) }
        bounded.key = parsed.key
        return bounded
    }

    /** Returns an object of the file, decrypted. */
    override fun parseObjectDynamically(key: COSObjectKey, requireExistingNotCompressedObj: Boolean): COSBase? =
        super.parseObjectDynamically(key, requireExistingNotCompressedObj).also { (it as? BoundedStream)?.ready = true }

    override fun prepareDecryption() {
        try {
            super.prepareDecryption()
        } catch (e: IOException) {
            locked = true
            throw e
        } catch (e: LinkageError) {
            // Encryption by certificate needs a library this module does not bring.
            locked = true
            throw IOException("The encryption of this file is not supported.", e)
        }
    }
}

/**
 * A stream that is measured before the parser unpacks it. The parser unpacks into memory without a limit, and a few
 * kilobytes can hold gigabytes.
 */
internal class BoundedStream(
    scratch: RandomAccessStreamCache,
    view: RandomAccessReadView,
    private val guard: Guard,
) : COSStream(scratch, view) {
    private var measured = false

    /** False while the parser may still read the raw data to decrypt it. */
    var ready = false

    /** The parser inflates the content of a page from here by itself. */
    override fun createRawInputStream(): InputStream {
        if (ready && filters == COSName.FLATE_DECODE) measure()
        return super.createRawInputStream()
    }

    override fun createInputStream(options: DecodeOptions): COSInputStream {
        measure()
        return super.createInputStream(options)
    }

    override fun createView(): RandomAccessRead {
        measure()
        return super.createView()
    }

    private fun measure() {
        guard.checkTime()
        if (measured) return
        try {
            unpack()
        } catch (e: IOException) {
            // The parser would log it and go on without the stream, and its page would look like a scan.
            guard.broken = guard.broken ?: e
            throw e
        }
        measured = true
    }

    private fun unpack() {
        val names = when (val filters = filters) {
            is COSName -> listOf(filters)
            is COSArray -> (0 until filters.size()).map { filters.getObject(it) as? COSName ?: throw IOException("A filter has no name.") }
            else -> emptyList()
        }
        // An image is never unpacked for its text, so one that is asked for here poses as something else.
        if (names.any { it in IMAGE_FILTERS }) throw IOException("A stream that is not an image is packed as one.")
        requireRowsWithinLimit()
        val chain = names.map { FilterFactory.INSTANCE.getFilter(it) }
        val repeats = chain.toSet().size < chain.size
        var packedAgain = false
        var packed: InputStream = super.createRawInputStream()
        chain.forEachIndexed { index, filter ->
            if (filter in chain.take(index)) {
                if (filter != FLATE || parameters().any { it.getInt(COSName.PREDICTOR) > 1 }) throw IOException("A filter is named twice.")
                if (!packed.startsDeflated()) return@forEachIndexed
                packedAgain = true
            }
            val unpacked = Unpacked(guard, keep = repeats || index < chain.lastIndex)
            packed.use {
                if (filter == FLATE) inflate(it, unpacked)
                else filter.decode(it, unpacked, this, index)
            }
            guard.unpacked(unpacked.size)
            packed = unpacked.content()
        }
        // The parser uses a filter once, however often it is named.
        if (packedAgain) {
            createRawOutputStream().use(packed::copyTo)
            listOf(COSName.FILTER, COSName.F).forEach(::removeItem)
        }
        packed.close()
    }

    /** A filter with a predictor makes room for whole rows, of the length the file states, before it reads any data. */
    private fun requireRowsWithinLimit() {
        parameters().filter { it.getInt(COSName.PREDICTOR) > 1 }.forEach {
            // Not in whole numbers, which wrap around to a short row.
            val bits = abs(it.getInt(COSName.COLUMNS, 1).toDouble() * it.getInt(COSName.COLORS, 1) * it.getInt(COSName.BITS_PER_COMPONENT, 8))
            if (bits / 8 > guard.streamAllowance) guard.unpacksTooMuch()
        }
    }

    private fun parameters(): List<COSDictionary> = listOf(COSName.DP, COSName.DECODE_PARMS).flatMap { name ->
        when (val stated = getDictionaryObject(name)) {
            is COSArray -> (0 until stated.size()).map(stated::getObject)
            else -> listOf(stated)
        }
    }.filterIsInstance<COSDictionary>()
}

/** Whether this begins with the two bytes that deflated data begins with, and that no page or list of objects does. */
private fun InputStream.startsDeflated(): Boolean {
    mark(2)
    val first = read()
    val second = read()
    reset()
    return first and 0x0F == 8 && (first * 256 + second) % 31 == 0 && (first == 'x'.code || second !in ' '.code..'~'.code)
}

/**
 * Inflates as the parser does, without the two bytes of the header and the checksum, but fails on data that is damaged
 * or ends too early, where the parser stops and keeps what it has.
 */
private fun inflate(packed: InputStream, unpacked: OutputStream) {
    if (packed.available() == 0) return
    packed.skipNBytes(minOf(2, packed.available().toLong()))
    var lastFour = 0
    val inflater = Inflater(true)
    try {
        val input = ByteArray(8_192)
        val output = ByteArray(65_536)
        while (!inflater.finished()) {
            val count = inflater.inflate(output)
            unpacked.write(output, 0, count)
            if (count > 0 || inflater.finished()) continue
            if (inflater.needsDictionary()) throw IOException("The compressed data needs a dictionary.")
            val read = packed.read(input)
            if (read <= 0) {
                if (lastFour != END_OF_FLUSH) throw IOException("The compressed data of a stream ends too early.")
                return
            }
            for (i in maxOf(0, read - 4) until read) lastFour = (lastFour shl 8) or (input[i].toInt() and 0xFF)
            inflater.setInput(input, 0, read)
        }
    } catch (e: DataFormatException) {
        throw IOException("The compressed data of a stream is damaged.", e)
    } finally {
        inflater.end()
    }
}

/** Counts what is written, and keeps it only for a next filter. */
private class Unpacked(private val guard: Guard, private val keep: Boolean) : OutputStream() {
    private val kept = ByteArrayOutputStream()
    private val allowance = guard.streamAllowance
    var size = 0L
        private set

    override fun write(byte: Int) = write(byteArrayOf(byte.toByte()), 0, 1)

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        guard.checkTime()
        size += length
        if (size > allowance) guard.unpacksTooMuch()
        if (keep) kept.write(bytes, offset, length)
    }

    fun content(): InputStream = ByteArrayInputStream(kept.toByteArray())
}

private val FLATE = FilterFactory.INSTANCE.getFilter(COSName.FLATE_DECODE)

/** The bytes 00 00 FF FF. A program that never marks the last block ends with them when it wrote all it had. */
private const val END_OF_FLUSH = 0x0000FFFF

private val IMAGE_FILTERS = setOf(
    COSName.DCT_DECODE,
    COSName.DCT_DECODE_ABBREVIATION,
    COSName.JPX_DECODE,
    COSName.JBIG2_DECODE,
    COSName.CCITTFAX_DECODE,
    COSName.CCITTFAX_DECODE_ABBREVIATION,
)
