@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class CanonicalArgumentsHashTest {
    private fun parse(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

    @Test
    fun `key order and whitespace do not change the hash`() {
        val compact = parse("""{"hotel":"hotel-1","price":240,"guests":{"adults":2,"names":["Ana","Bo"]}}""")
        val reordered = parse(
            """
            { "guests": { "names": ["Ana", "Bo"], "adults": 2 },
              "price": 240, "hotel": "hotel-1" }
            """.trimIndent(),
        )

        assertEquals(canonicalArgumentsHash(compact), canonicalArgumentsHash(reordered))
        assertTrue(canonicalArgumentsHash(compact).matches(Regex("sha256:[0-9a-f]{64}")))
    }

    @Test
    fun `any changed value, array order, type or number spelling changes the hash`() {
        val base = canonicalArgumentsHash(parse("""{"hotel":"hotel-1","price":240,"tags":["a","b"]}"""))

        listOf(
            """{"hotel":"hotel-2","price":240,"tags":["a","b"]}""",
            """{"hotel":"hotel-1","price":241,"tags":["a","b"]}""",
            """{"hotel":"hotel-1","price":240,"tags":["b","a"]}""",
            """{"hotel":"hotel-1","price":"240","tags":["a","b"]}""",
            """{"hotel":"hotel-1","price":240.0,"tags":["a","b"]}""",
            """{"hotel":"hotel-1","price":240,"tags":["a","b"],"extra":null}""",
        ).forEach { assertNotEquals(base, canonicalArgumentsHash(parse(it)), it) }
    }

    @Test
    fun `canonical form escapes strings so different keys never collide`() {
        val quoted = canonicalArgumentsHash(parse("""{"a\",\"b":1}"""))
        val split = canonicalArgumentsHash(parse("""{"a":1,"b":1}"""))

        assertNotEquals(quoted, split)
        assertEquals(
            "sha256:" + java.security.MessageDigest.getInstance("SHA-256")
                .digest("""{"a":"x","b":[1,true,null]}""".toByteArray())
                .joinToString("") { "%02x".format(it) },
            canonicalArgumentsHash(parse("""{"b":[1,true,null],"a":"x"}""")),
        )
    }
}
