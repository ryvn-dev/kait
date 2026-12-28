@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.util.Base64

/**
 * Experimental: turns the content a JDBC store is about to write into other bytes, and back when the store reads it, to
 * encrypt it say. Pass one as `codec` to [JdbcExecutionStore], [JdbcConversationStore] and [JdbcFileStore]. Kait has the
 * hook and no cipher; docs/guide/encrypt-stored-text.md has a tested example, what goes through it and what stays readable.
 *
 * The store works on what [decode] returned, so its leases, limits, approvals and repeats are the same with a codec as
 * without one, and [encode] may return other bytes each time for the same content. What is written carries [name]; content without a
 * name was written without a codec and is read as it is. A name that is not this codec's, and an exception of either
 * function, is [KaitConfigurationException] KAIT-E259: nothing was written, or nothing is returned. So is a plain note,
 * cut output or file of 0.3 that has the form of encoded content by itself, which that page describes.
 *
 * Both functions run on the store's dispatcher, several at once, and some of the calls while a transaction holds the
 * run's row and a connection: the end of a step, whose content has the step's recorded start in it, a decision, a stop
 * and each part of a file. So keep the key in memory. A codec that asks a key service in each call makes every other
 * worker of the run wait for that service, and one that uses the same connection pool can wait for itself. It must not
 * call the store.
 */
@ExperimentalKaitApi
public interface StoredContentCodec {
    /**
     * What stored content says it was written with: 1 to 64 letters, digits, `.`, `_` and `-`. Keep it for as long as
     * rows with it are kept, also when the key changes: put the id of the key in the bytes [encode] returns.
     */
    public val name: String

    /**
     * What to store for [content], which is written at [place], or null to store it as it is, without the name: while some
     * process on the tables does not have the codec yet, say. An exception must not quote the content.
     */
    public fun encode(content: ByteArray, place: StoredPlace): ByteArray?

    /**
     * The content [encode] was given for [encoded], which was read at [place]. Throw for bytes it did not make there, or
     * cannot read: the store returns what this returns.
     */
    public fun decode(encoded: ByteArray, place: StoredPlace): ByteArray
}

/**
 * Experimental: where a piece of stored content is: a column of one row. The names are those without the store's prefix
 * or table name, so that moved or renamed tables are read as before. Kait makes these.
 */
@ExperimentalKaitApi
public class StoredPlace internal constructor(
    /** The table without the prefix, such as `runs`, `steps`, `approvals`, `file_chunks` or `conversations`. */
    public val table: String,
    /** The column, such as `payload`. */
    public val column: String,
    /** The primary key of the row, first the run or conversation id: `[run id, step id, step version]` in `steps`. */
    public val key: List<String>,
) {
    /**
     * The place as one text that no other place has and that stays the same in later versions: bind a ciphertext to it,
     * as the associated data of an authenticated cipher, so that one moved to another row is refused.
     */
    public val id: String get() = JsonArray((listOf(table, column) + key).map(::JsonPrimitive)).toString()

    override fun equals(other: Any?): Boolean = other is StoredPlace && table == other.table && column == other.column && key == other.key

    override fun hashCode(): Int = listOf(table, column, key).hashCode()

    override fun toString(): String = "StoredPlace(table=$table, column=$column, key=$key)"
}

/**
 * The one way content goes into a column and comes out of it: through [codec] when there is one, and as it is otherwise.
 * [tableOf] is the name of a place's table in the database.
 *
 * Encoded content is `kait-codec:<name>:` and what the codec made, in Base64 where the column holds text. A note, a cut
 * output or a file can look like that by itself. A store, with a codec or without, writes `kait-codec::` before such
 * content when it stores it as it is, and takes it off again. Only what has the whole form without that prefix is
 * refused where no codec reads it: it is encoded, or a release without this rule wrote it.
 */
internal class StoredContent(private val codec: StoredContentCodec?, private val tableOf: (StoredPlace) -> String) {
    private val name: String? = codec?.name?.also {
        require(codecName.matches(it)) {
            "The name of a codec for stored content is 1 to 64 letters, digits, '.', '_' and '-', and was '$it'. Every row the codec " +
                "writes carries it: pass a name you will keep, such as aes-gcm."
        }
    }

    fun encode(content: String, place: StoredPlace): String {
        val encoded = codec?.let { encoded(it, content.toByteArray(), place) }
        return when {
            encoded != null -> "$MARKER$name:" + Base64.getEncoder().encodeToString(encoded)
            looksEncoded(content) -> ESCAPE + content
            else -> content
        }
    }

    fun decode(stored: String, place: StoredPlace): String {
        if (!stored.startsWith(MARKER)) return stored
        if (stored.startsWith(ESCAPE) && looksEncoded(stored)) return stored.substring(ESCAPE.length)
        val writtenWith = codecIn(stored) ?: return stored
        val start = MARKER.length + writtenWith.length + 1
        val whole = isBase64(stored, start)
        if (!whole && (writtenWith != name || place.takesPlainText)) return stored
        val reader = readerOf(writtenWith, place)
        if (!whole) throw refused(place, "is cut off or was changed: what follows the name of the codec is not Base64")
        return try {
            val bytes = decoded(reader, Base64.getDecoder().decode(stored.substring(start)), place)
            Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        } catch (malformed: CharacterCodingException) {
            throw refused(place, "was decoded by codec '$name' to bytes that are not text, so it has another key or a defect", malformed)
        }
    }

    /** The first [length] bytes of [buffer] as a column of bytes holds them; [buffer] stays as it is. */
    fun encode(buffer: ByteArray, length: Int, place: StoredPlace): ByteArray {
        val encoded = codec?.let { encoded(it, buffer.copyOf(length), place) }
        return when {
            encoded != null -> "$MARKER$name:".toByteArray() + encoded
            codecIn(startOf(buffer, 0, length)) != null -> ESCAPE.toByteArray() + buffer.copyOf(length)
            length == buffer.size -> buffer
            else -> buffer.copyOf(length)
        }
    }

    /** The content of [stored], which is [length] bytes long: that tells a `kait-codec::` before it from one of its own. */
    fun decode(stored: ByteArray, length: Int, place: StoredPlace): ByteArray {
        val start = startOf(stored, 0, stored.size)
        if (!start.startsWith(MARKER)) return stored
        if (start.startsWith(ESCAPE) && stored.size == length + ESCAPE.length) return stored.copyOfRange(ESCAPE.length, stored.size)
        val writtenWith = codecIn(start) ?: return stored
        return decoded(readerOf(writtenWith, place), stored.copyOfRange(MARKER.length + writtenWith.length + 1, stored.size), place)
    }

    /** Whether [content], stored as it is, would be read as encoded: it has that form, or that form after `kait-codec::`. */
    private fun looksEncoded(content: String): Boolean {
        var at = 0
        while (content.startsWith(ESCAPE, at)) at += ESCAPE.length
        val writtenWith = codecIn(content, at) ?: return false
        return isBase64(content, at + MARKER.length + writtenWith.length + 1)
    }

    private fun readerOf(writtenWith: String, place: StoredPlace): StoredContentCodec {
        if (codec != null && writtenWith == name) return codec
        val remedy = if (codec == null) {
            "this store has no codec. Pass that codec to the store as `codec`"
        } else {
            "this store has codec '$name'. Pass a codec that keeps the name '$writtenWith' and reads both"
        }
        throw refused(place, "was written with codec '$writtenWith', and $remedy" + orPlain(place))
    }

    /** What else a row that cannot be decoded may be, in the columns where content is stored as it is. */
    private fun orPlain(place: StoredPlace): String = if (!place.takesPlainText && place.column != "bytes") {
        ""
    } else {
        ". Or it was stored before any process on these tables had a codec of that name: then it is plain and only looks encoded. " +
            "Put $ESCAPE before it in that column, and it is read as it was"
    }

    /** Whether the column holds text as someone wrote it; the others of text hold JSON, which never starts with the marker. */
    private val StoredPlace.takesPlainText: Boolean get() = column == "note" || column == "output"

    private fun encoded(codec: StoredContentCodec, content: ByteArray, place: StoredPlace): ByteArray? = ofTheCodec(
        { codec.encode(content, place) },
        { failure -> refused(place, "was not stored: codec '$name' failed to encode it with ${failure::class.simpleName}", failure) },
    )

    private fun decoded(codec: StoredContentCodec, encoded: ByteArray, place: StoredPlace): ByteArray = ofTheCodec(
        { codec.decode(encoded, place) },
        { failure ->
            refused(
                place,
                "could not be decoded: codec '$name' failed with ${failure::class.simpleName}. Its key is another one than the " +
                    "content was written with, or the row was changed or moved" + orPlain(place),
                failure,
            )
        },
    )

    /** Any exception of the codec is made the store's own here, so that none is taken for one of the database. */
    private inline fun <T> ofTheCodec(call: () -> T, refused: (Exception) -> KaitConfigurationException): T = try {
        call()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (interrupted: InterruptedException) {
        throw interrupted
    } catch (failure: Exception) {
        throw refused(failure)
    }

    private fun refused(place: StoredPlace, what: String, cause: Exception? = null): KaitConfigurationException = KaitConfigurationException(
        "KAIT-E259",
        "The content of column ${place.column} in table ${tableOf(place)}, row ${place.key.joinToString(prefix = "(", postfix = ")") { "'$it'" }}, " +
            "$what. Every process on these tables needs the codec the rows were written with; see docs/guide/encrypt-stored-text.md.",
        cause,
    )

    private companion object {
        const val MARKER = "kait-codec:"
        const val ESCAPE = "$MARKER:"
        const val LONGEST_NAME = 64
        val codecName = Regex("[A-Za-z0-9._-]{1,$LONGEST_NAME}")
        val namedMarker = Regex("$MARKER($codecName):")

        /** The name in `kait-codec:<name>:` at [at], or null when that is not there. */
        fun codecIn(text: String, at: Int = 0): String? = namedMarker.matchAt(text, at)?.groupValues?.get(1)

        /** As much of [bytes] from [at], and before [end], as a marker with a name can take, one character for each byte. */
        fun startOf(bytes: ByteArray, at: Int, end: Int): String =
            String(bytes, at, minOf(end - at, MARKER.length + LONGEST_NAME + 1), Charsets.ISO_8859_1)

        /** Whether [text] from [start] is what the encoder writes, with its padding. */
        fun isBase64(text: String, start: Int): Boolean {
            if ((text.length - start) % 4 != 0) return false
            var end = text.length
            while (end > start && end > text.length - 2 && text[end - 1] == '=') end--
            return (start until end).all { text[it] in 'A'..'Z' || text[it] in 'a'..'z' || text[it] in '0'..'9' || text[it] == '+' || text[it] == '/' }
        }
    }
}
