@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import kotlinx.coroutines.CancellationException
import org.sqlite.SQLiteDataSource
import java.sql.SQLException
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** What a column holds with a codec and without one, and what is refused when it is read. */
class StoredContentTest {
    private val place = StoredPlace("steps", "payload", listOf("r1", "book", "1"))
    private val scrambled = ScramblingCodec()

    private fun content(codec: StoredContentCodec?) = StoredContent(codec) { "app.kait_${it.table}" }

    private fun codec(
        name: String = "scrambled",
        encode: (ByteArray) -> ByteArray? = { it },
        decode: (ByteArray) -> ByteArray = { it },
    ): StoredContentCodec = object : StoredContentCodec {
        override val name = name
        override fun encode(content: ByteArray, place: StoredPlace) = encode(content)
        override fun decode(encoded: ByteArray, place: StoredPlace) = decode(encoded)
    }

    private fun refused(block: () -> Unit): KaitConfigurationException {
        val refused = assertFailsWith<KaitConfigurationException> { block() }
        assertEquals("KAIT-E259", refused.code, refused.message)
        for (part in listOf("column payload", "app.kait_steps", "('r1', 'book', '1')")) {
            assertTrue(part in refused.message!!, "the message names $part: ${refused.message}")
        }
        return refused
    }

    @Test
    fun `without a codec content is stored and read as it is`() {
        val plain = content(null)
        val bytes = byteArrayOf(1, 2, 3)
        for (text in listOf("", "{\"format\":1}", "kait", "kait-codec", "Zürich 😀")) {
            assertSame(text, plain.encode(text, place))
            assertSame(text, plain.decode(text, place))
        }
        assertSame(bytes, plain.encode(bytes, 3, place))
        assertContentEquals(byteArrayOf(1, 2), plain.encode(bytes, 2, place))
        assertSame(bytes, plain.decode(bytes, place))
    }

    @Test
    fun `with a codec content carries the codec's name and is new bytes each time`() {
        val sealed = content(scrambled)
        for (text in listOf("", "{\"format\":1}", "kait-codec:scrambled:eA==", "Zürich 😀")) {
            val stored = List(2) { sealed.encode(text, place) }
            assertTrue(stored.all { it.startsWith("kait-codec:scrambled:") }, "$stored")
            assertNotEquals(stored[0], stored[1])
            assertEquals(listOf(text, text), stored.map { sealed.decode(it, place) })
        }
        val buffer = byteArrayOf(0, -1, 7, 9)
        val stored = sealed.encode(buffer, 3, place)
        assertTrue(String(stored, Charsets.ISO_8859_1).startsWith("kait-codec:scrambled:"))
        assertContentEquals(byteArrayOf(0, -1, 7), sealed.decode(stored, place))
        assertContentEquals(byteArrayOf(0, -1, 7, 9), buffer, "the buffer of a file is used again")
    }

    @Test
    fun `content written before a codec was set is read as it is`() {
        assertEquals("{\"format\":1}", content(scrambled).decode("{\"format\":1}", place))
        assertContentEquals("a file".toByteArray(), content(scrambled).decode("a file".toByteArray(), place))
    }

    @Test
    fun `a codec that encodes nothing stores content as it is and reads what it encoded before`() {
        val reading = content(codec(encode = { null }))
        val before = content(codec()).encode("old", place)
        assertEquals("new", reading.encode("new", place))
        assertEquals("kait-codec::kait-codec:x", reading.encode("kait-codec:x", place))
        assertContentEquals(byteArrayOf(1, 2), reading.encode(byteArrayOf(1, 2, 3), 2, place))
        assertEquals("old", reading.decode(before, place))
    }

    @Test
    fun `content that looks as if it went through a codec is read back as it was written`() {
        for (text in listOf("kait-codec:", "kait-codec:x:eA==", "kait-codec::", "kait-codec:scrambled:")) {
            val stored = content(null).encode(text, place)
            assertEquals("kait-codec::$text", stored)
            val storedBytes = content(null).encode(text.toByteArray(), text.length, place)
            for (reader in listOf(content(null), content(scrambled))) {
                assertEquals(text, reader.decode(stored, place))
                assertEquals(text, String(reader.decode(storedBytes, place)))
            }
        }
    }

    @Test
    fun `content of a codec is refused by a store without one and by one with another`() {
        val stored = content(scrambled).encode("secret", place)
        val storedBytes = content(scrambled).encode("secret".toByteArray(), 6, place)
        for (read in listOf({ c: StoredContent -> c.decode(stored, place).length }, { c: StoredContent -> c.decode(storedBytes, place).size })) {
            val none = refused { read(content(null)) }
            assertTrue("codec 'scrambled'" in none.message!! && "has no codec" in none.message!!, none.message)
            val other = refused { read(content(ScramblingCodec("aes-2"))) }
            assertTrue("codec 'scrambled'" in other.message!! && "codec 'aes-2'" in other.message!!, other.message)
        }
    }

    @Test
    fun `content is refused under another key, in another place, and when it was changed`() {
        val stored = content(scrambled).encode("secret", place)
        val bytes = Base64.getDecoder().decode(stored.substringAfterLast(':'))
        bytes[bytes.lastIndex]++
        val changed = "kait-codec:scrambled:" + Base64.getEncoder().encodeToString(bytes)
        refused { content(ScramblingCodec(key = 8)).decode(stored, place) }
        refused { content(scrambled).decode(changed, place) }
        refused { content(scrambled).decode(stored.dropLast(1) + "*", place) }
        for (other in listOf(
            StoredPlace("approvals", "payload", place.key), StoredPlace("steps", "output", place.key),
            StoredPlace("steps", "payload", listOf("r2", "book", "1")), StoredPlace("steps", "payload", listOf("r1", "book", "2")),
        )) {
            val moved = assertFailsWith<KaitConfigurationException>("$other") { content(scrambled).decode(stored, other) }
            assertEquals("KAIT-E259", moved.code)
        }
    }

    @Test
    fun `a marker without the name of a codec is refused`() {
        for (stored in listOf("kait-codec:", "kait-codec:no end", "kait-codec:not a name:eA==", "kait-codec:${"n".repeat(65)}:eA==")) {
            refused { content(scrambled).decode(stored, place) }
            refused { content(scrambled).decode(stored.toByteArray(), place) }
        }
    }

    @Test
    fun `bytes that are not text are refused where text was stored`() {
        val stored = content(codec()).encode("Zürich", place)
        val refused = refused { content(codec(decode = { byteArrayOf(-1, -2) })).decode(stored, place) }
        assertTrue("not text" in refused.message!!, refused.message)
    }

    @Test
    fun `a failure of the codec is the store's own, names neither content nor the codec's words, and has it as its cause`() {
        val failure = SQLException("secret words", "40001")
        val stored = content(codec()).encode("content", place)
        val failing = content(codec(encode = { throw failure }, decode = { throw failure }))
        for (refused in listOf(refused { failing.encode("content", place) }, refused { failing.decode(stored, place) })) {
            assertSame(failure, refused.cause)
            assertTrue("SQLException" in refused.message!!)
            assertFalse("secret words" in refused.message!! || "content'" in refused.message!!, refused.message)
        }
        val cancelled = CancellationException("stopped")
        assertSame(cancelled, assertFailsWith<CancellationException> { content(codec(encode = { throw cancelled })).encode("x", place) })
    }

    @Test
    fun `a codec's name is short and plain`() {
        val source = SQLiteDataSource().apply { url = "jdbc:sqlite::memory:" }
        for (name in listOf("", "a:b", "a b", "n".repeat(65), "é")) {
            for (build in listOf(
                { JdbcExecutionStore(source, JdbcDialect.Sqlite, codec = codec(name)) },
                { JdbcConversationStore(source, JdbcDialect.Sqlite, codec = codec(name)) },
                { JdbcFileStore(source, JdbcDialect.Sqlite, codec = codec(name)) },
            )) {
                assertTrue("letters, digits" in assertFailsWith<IllegalArgumentException> { build() }.message!!)
            }
        }
        JdbcExecutionStore(source, JdbcDialect.Sqlite, codec = codec("AES-gcm_1.2"))
    }

    @Test
    fun `a place has one id, which no other place has`() {
        assertEquals("""["steps","payload","r1","book","1"]""", place.id)
        val keys = listOf(listOf("a", "b"), listOf("a\",\"b"), listOf("a,b"), listOf("ab"), listOf("", "a", "b"))
        assertEquals(keys.size, keys.map { StoredPlace("steps", "payload", it).id }.toSet().size)
        assertEquals(StoredPlace("runs", "payload", listOf("r")), StoredPlace("runs", "payload", listOf("r")))
        assertNotEquals(StoredPlace("runs", "payload", listOf("r")), StoredPlace("runs", "stop_request", listOf("r")))
    }
}
