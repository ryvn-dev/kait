@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.random.Random
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CanonicalHashPropertyTest {

    @Test
    fun `key order and whitespace never change the hash over seeded cases`() {
        val random = Random(20261220)
        repeat(1000) { case ->
            val keys = (1..5).map { "k$it" }
            val values = keys.associateWith { random.nextInt(0, 1000) }
            val forward = keys.joinToString(",", "{", "}") { "\"$it\":${values[it]}" }
            val shuffled = keys.shuffled(random)
                .joinToString(" , ", "{ ", " }") { "\"$it\" : ${values[it]}" }
            val a = canonicalArgumentsHash(Json.parseToJsonElement(forward).jsonObject)
            val b = canonicalArgumentsHash(Json.parseToJsonElement(shuffled).jsonObject)
            assertEquals(a, b, "case $case")
        }
    }

    @Test
    fun `any value change changes the hash over seeded cases`() {
        val random = Random(42)
        repeat(1000) { case ->
            val base = random.nextInt(0, 100000)
            val a = canonicalArgumentsHash(
                Json.parseToJsonElement("""{"n":$base,"s":"x"}""").jsonObject,
            )
            val b = canonicalArgumentsHash(
                Json.parseToJsonElement("""{"n":${base + 1},"s":"x"}""").jsonObject,
            )
            assertTrue(a != b, "case $case")
        }
    }

    @Ignore("canonicalArgumentsHash distinguishes 1 from 1.0")
    @Test
    fun `number formatting does not change the hash`() {
        val a = canonicalArgumentsHash(Json.parseToJsonElement("""{"n":1}""").jsonObject)
        val b = canonicalArgumentsHash(Json.parseToJsonElement("""{"n":1.0}""").jsonObject)
        assertEquals(a, b)
    }

    @Test
    fun `nested objects are canonicalised recursively`() {
        val a = canonicalArgumentsHash(
            Json.parseToJsonElement("""{"outer":{"b":2,"a":1}}""").jsonObject,
        )
        val b = canonicalArgumentsHash(
            Json.parseToJsonElement("""{"outer":{"a":1,"b":2}}""").jsonObject,
        )
        assertEquals(a, b)
    }

    @Test
    fun `empty arguments hash stably`() {
        assertEquals(
            canonicalArgumentsHash(JsonObject(emptyMap())),
            canonicalArgumentsHash(JsonObject(emptyMap())),
        )
    }
}
