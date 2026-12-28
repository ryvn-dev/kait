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
        assertSame(bytes, plain.decode(bytes, 3, place))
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
        assertContentEquals(byteArrayOf(0, -1, 7), sealed.decode(stored, 3, place))
        assertContentEquals(byteArrayOf(0, -1, 7, 9), buffer, "the buffer of a file is used again")
    }

    @Test
    fun `content written before a codec was set is read as it is`() {
        assertEquals("{\"format\":1}", content(scrambled).decode("{\"format\":1}", place))
        assertContentEquals("a file".toByteArray(), content(scrambled).decode("a file".toByteArray(), 6, place))
    }

    /** Text that starts as encoded content does and has not its whole form. */
    private val almost = listOf(
        "kait-codec:", "kait-codec: a note", "kait-codec::", "kait-codec::a note", "kait-codec:x", "kait-codec:not a name:eA==",
        "kait-codec:${"n".repeat(65)}:eA==", "kait-codec:x:a note", "kait-codec:x:eA=", "kait-codec:x:eA==\n", "kait-codec:x:====",
        "kait-codec:x:e-_=", "kait-codec::kait-codec:x:a note",
    )
    private val whole = listOf("kait-codec:x:", "kait-codec:x:eA==", "kait-codec:x:eHg=", "kait-codec:x:eHh4", "kait-codec:x:eHh4eHh4eA==")

    @Test
    fun `without a codec content that starts with the marker is stored as it is`() {
        val plain = content(null)
        for (text in almost + whole + whole.map { "kait-codec::$it" }) {
            assertEquals(text, plain.encode(text, place))
            assertEquals(text, String(plain.encode(text.toByteArray(), text.length, place)))
        }
    }

    @Test
    fun `plain text that starts with the marker is read as it is, but for the whole form of encoded text`() {
        for (reader in listOf(content(null), content(scrambled))) {
            for (text in almost) assertEquals(text, reader.decode(text, place))
            for (text in whole) assertTrue("codec 'x'" in refused { reader.decode(text, place) }.message!!)
        }
        for (text in whole) assertEquals("kait-codec::$text", content(null).decode("kait-codec::$text", place))
    }

    @Test
    fun `plain bytes that start with the marker are read as they are, but for those with the name of a codec`() {
        val named = Regex("kait-codec:[A-Za-z0-9._-]{1,64}:")
        for (reader in listOf(content(null), content(scrambled))) {
            for (text in almost + whole) {
                val bytes = text.toByteArray()
                if (named.matchesAt(text, 0)) {
                    refused { reader.decode(bytes, bytes.size, place) }
                } else {
                    assertEquals(text, String(reader.decode(bytes, bytes.size, place)))
                }
                val twice = "kait-codec::$text".toByteArray()
                assertEquals("kait-codec::$text", String(reader.decode(twice, twice.size, place)), "its length says that it is all content")
                assertEquals(text, String(reader.decode(twice, bytes.size, place)), "its length says that the store wrote the prefix")
            }
        }
    }

    @Test
    fun `content of the store's own codec that was cut off is not taken for plain`() {
        val stored = content(scrambled).encode("secret", place)
        for (cut in 1..4) {
            refused { content(scrambled).decode(stored.dropLast(cut), place) }
            refused { content(scrambled).decode(stored.toByteArray().let { it.copyOf(it.size - 24 - cut) }, 6, place) }
        }
        refused { content(scrambled).decode("kait-codec:scrambled:a note", place) }
    }

    @Test
    fun `what a codec leaves as it is comes back as it was, whatever it looks like`() {
        val reading = content(codec(encode = { null }))
        val before = content(codec()).encode("old", place)
        assertEquals("old", reading.decode(before, place))
        assertEquals("new", reading.encode("new", place))
        assertContentEquals(byteArrayOf(1, 2), reading.encode(byteArrayOf(1, 2, 3), 2, place))
        val own = listOf("kait-codec:scrambled:", "kait-codec:scrambled:eA==", "kait-codec:scrambled:a note")
        for (text in almost + whole + own + (whole + own).flatMap { listOf("kait-codec::$it", "kait-codec::kait-codec::$it") }) {
            val stored = reading.encode(text, place)
            assertEquals(text, reading.decode(stored, place))
            val bytes = text.toByteArray()
            assertEquals(text, String(reading.decode(reading.encode(bytes, bytes.size, place), bytes.size, place)))
        }
        for (text in almost) assertEquals(text, reading.encode(text, place), "it needs no second marker")
        assertEquals("kait-codec::kait-codec:x:eA==", reading.encode("kait-codec:x:eA==", place))
        val deep = "kait-codec::".repeat(80_000) + "kait-codec:x:eA=="
        assertEquals(deep, reading.decode(reading.encode(deep, place), place))
    }

    @Test
    fun `content of a codec is refused by a store without one and by one with another`() {
        val stored = content(scrambled).encode("secret", place)
        val storedBytes = content(scrambled).encode("secret".toByteArray(), 6, place)
        for (read in listOf({ c: StoredContent -> c.decode(stored, place).length }, { c: StoredContent -> c.decode(storedBytes, 6, place).size })) {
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
    fun `text and bytes come back exactly`() {
        val texts = listOf(
            "0.1234567890123456789012345678901234567890", "-9223372036854775808", "18446744073709551616", "1E+400", "1.10", "-0.0",
            "Zürich", "Zu\u0308rich", "金額 ¥1,234", "שלום", "👩\u200d👩\u200d👧", "\u2028\u00a0\ufeff", "a\tb\r\nc", " ",
        )
        for (sealed in listOf(content(null), content(scrambled), content(codec(encode = { null })))) {
            for (text in texts) assertEquals(text, sealed.decode(sealed.encode(text, place), place))
            val bytes = ByteArray(256) { it.toByte() }
            assertContentEquals(bytes, sealed.decode(sealed.encode(bytes, 256, place), 256, place))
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
