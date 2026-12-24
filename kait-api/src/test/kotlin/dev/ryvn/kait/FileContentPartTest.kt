@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class FileContentPartTest {
    private val id = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"

    @Test
    fun `the payload is the frozen four fields and run, in that order, without the ones that are null`() {
        val whole = FileContentPart(id, 4, "image/png", name = "chart.png", run = "turn-1")

        assertEquals("""{"id":"$id","bytes":4,"mediaType":"image/png","name":"chart.png","run":"turn-1"}""", whole.payload().toString())
        assertEquals("""{"id":"$id","bytes":4,"mediaType":"image/png"}""", FileContentPart(id, 4, "image/png").payload().toString())
        assertEquals("file", whole.type)
    }

    @Test
    fun `a payload is read back to an equal part`() {
        val part = FileContentPart(id, 2_097_152, "application/pdf", name = "report.pdf", run = "turn-7")

        assertEquals(part, FileContentPart.fromPayload(part.payload()))
        assertEquals(part.hashCode(), FileContentPart.fromPayload(part.payload()).hashCode())
    }

    @Test
    fun `a payload without run, as a writer before this build left it, reads as null`() {
        val read = FileContentPart.fromPayload(Json.parseToJsonElement("""{"id":"$id","bytes":4,"mediaType":"image/png","name":"a.png"}""").jsonObject)

        assertNull(read.run)
        assertEquals("a.png", read.name)
    }

    @Test
    fun `a field this build does not know is passed over`() {
        val read = FileContentPart.fromPayload(Json.parseToJsonElement("""{"id":"$id","bytes":4,"mediaType":"image/png","later":{"x":1}}""").jsonObject)

        assertEquals(FileContentPart(id, 4, "image/png"), read)
    }

    @Test
    fun `a payload without id, bytes or media type, or with an id that is no hash, is refused and says what to pass`() {
        val broken = listOf(
            """{"bytes":4,"mediaType":"image/png"}""",
            """{"id":"$id","mediaType":"image/png"}""",
            """{"id":"$id","bytes":4}""",
            """{"id":"$id","bytes":"4","mediaType":"image/png"}""",
            """{"id":"$id","bytes":-1,"mediaType":"image/png"}""",
            """{"id":"${id.uppercase()}","bytes":4,"mediaType":"image/png"}""",
            """{"id":"../../etc/passwd","bytes":4,"mediaType":"image/png"}""",
        )

        for (payload in broken) {
            val refused = assertFailsWith<SerializationException>(payload) { FileContentPart.fromPayload(Json.parseToJsonElement(payload).jsonObject) }
            assertEquals(true, "\"mediaType\":\"image/png\"" in refused.message.orEmpty(), refused.message)
        }
    }

    @Test
    fun `a part cannot be made with an id that is no hash, a negative size or a blank type`() {
        assertFailsWith<IllegalArgumentException> { FileContentPart("chart.png", 4, "image/png") }
        assertFailsWith<IllegalArgumentException> { FileContentPart(id, -1, "image/png") }
        assertFailsWith<IllegalArgumentException> { FileContentPart(id, 4, " ") }
    }

    @Test
    fun `each copy function changes its own field`() {
        val part = FileContentPart(id, 4, "image/png", "a.png", "turn-1")
        val other = id.reversed()

        assertEquals(FileContentPart(other, 4, "image/png", "a.png", "turn-1"), part.withId(other))
        assertEquals(FileContentPart(id, 5, "image/png", "a.png", "turn-1"), part.withBytes(5))
        assertEquals(FileContentPart(id, 4, "image/gif", "a.png", "turn-1"), part.withMediaType("image/gif"))
        assertEquals(FileContentPart(id, 4, "image/png", null, "turn-1"), part.withName(null))
        assertEquals(FileContentPart(id, 4, "image/png", "a.png", "turn-2"), part.withRun("turn-2"))
    }
}
