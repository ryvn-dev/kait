@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ToolAdmissionTest {
    private val schema = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {
            putJsonObject("id") { put("type", "string") }
        }
    }
    private val arguments = buildJsonObject { put("id", "1") }

    private fun payTool(
        idempotencyKey: (JsonObject, Unit) -> String,
        onRun: () -> Unit,
    ): ManagedTool<Unit> = ToolsBuilder<Unit>().apply {
        externalTool(
            "pay", "Pay", schema,
            allow = { _, _ -> ToolDecision.Allow },
            idempotencyKey = idempotencyKey,
        ) { _, _, _ ->
            onRun()
            "paid"
        }
    }.buildManaged().single()

    @Test
    fun `managed tool call rejects a blank idempotency key and does not run`() = runTest {
        var runs = 0
        val tool = payTool({ _, _ -> " " }) { runs++ }
        val error = assertFailsWith<KaitConfigurationException> { tool.call(arguments, Unit) }
        assertEquals("KAIT-E118", error.code)
        assertEquals(0, runs)
    }

    @Test
    fun `managed tool call wraps a failing key function and does not run`() = runTest {
        var runs = 0
        val tool = payTool({ _, _ -> error("order id missing") }) { runs++ }
        val error = assertFailsWith<ToolException> { tool.call(arguments, Unit) }
        assertEquals("pay", error.toolName)
        assertEquals("order id missing", error.cause?.message)
        assertEquals(0, runs)
    }

    @Test
    fun `managed write declared RepeatIsNewWrite gets a distinct key for every call`() = runTest {
        val keys = mutableListOf<String>()
        val tool = ToolsBuilder<Unit>().apply {
            externalTool(
                "pay", "Pay", schema,
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = RepeatIsNewWrite,
            ) { _, _, key ->
                keys += key
                "paid"
            }
        }.buildManaged().single()
        tool.call(arguments, Unit)
        tool.call(arguments, Unit)
        assertEquals(2, keys.toSet().size, keys.toString())
        assertTrue(keys.all { it.startsWith("external:pay:") && it.length > "external:pay:".length }, keys.toString())
    }

    @Test
    fun `managed write with a declared key passes that key on every call`() = runTest {
        val keys = mutableListOf<String>()
        val recording = ToolsBuilder<Unit>().apply {
            externalTool(
                "pay", "Pay", schema,
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, _ -> "order-1" },
            ) { _, _, key ->
                keys += key
                "paid"
            }
        }.buildManaged().single()
        recording.call(arguments, Unit)
        recording.call(arguments, Unit)
        assertEquals(listOf("order-1", "order-1"), keys)
    }

    @Test
    fun `an external write with no idempotency key choice fails registration with E211`() {
        val error = assertFailsWith<KaitConfigurationException> {
            ToolsBuilder<Unit>().externalTool("pay", "Pay", schema, allow = { _, _ -> ToolDecision.Allow }) { _, _, _ ->
                "paid"
            }
        }
        assertEquals("KAIT-E211", error.code)
        val message = error.message.orEmpty()
        assertTrue("idempotencyKey = { arguments, context -> ... }" in message, message)
        assertTrue("idempotencyKey = RepeatIsNewWrite" in message, message)
    }

    @Test
    fun `an external write retried under RepeatIsNewWrite fails registration with E209`() {
        val error = assertFailsWith<KaitConfigurationException> {
            ToolsBuilder<Unit>().externalTool(
                "pay", "Pay", schema,
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = RepeatIsNewWrite,
                retry = ToolRetryPolicy.Transient(maxAttempts = 2),
            ) { _, _, _ -> "paid" }
        }
        assertEquals("KAIT-E209", error.code)
        assertTrue("RepeatIsNewWrite" in error.message.orEmpty(), error.message)
    }

    @Test
    fun `RepeatIsNewWrite called as a key function throws and the call never runs`() = runTest {
        val direct = assertFailsWith<IllegalStateException> { RepeatIsNewWrite(arguments, Unit) }
        assertTrue("pass idempotencyKey = RepeatIsNewWrite itself" in direct.message.orEmpty(), direct.message)
        var runs = 0
        val tool = payTool({ input, context -> RepeatIsNewWrite(input, context) }) { runs++ }
        val error = assertFailsWith<ToolException> { tool.call(arguments, Unit) }
        assertEquals(direct.message, error.cause?.message)
        assertEquals(0, runs)
    }

    @Test
    fun `admit returns the denial from the allow check and the handler never runs`() = runTest {
        var runs = 0
        val tool = ToolsBuilder<Unit>().apply {
            externalTool(
                "pay", "Pay", schema,
                allow = { _, _ -> ToolDecision.Deny("over limit") },
                idempotencyKey = RepeatIsNewWrite,
            ) { _, _, _ ->
                runs++
                "paid"
            }
        }.build().single()
        val denied = assertIs<ToolAdmission.Denied>(tool.admit(arguments, Unit))
        assertEquals("over limit", assertIs<ToolDeniedException>(denied.error).reason)
        assertEquals(0, runs)
    }

    @Test
    fun `admit rejects a blank idempotency key`() = runTest {
        val tool = ToolsBuilder<Unit>().apply {
            externalTool(
                "pay", "Pay", schema,
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, _ -> "" },
            ) { _, _, _ -> "paid" }
        }.build().single()
        val denied = assertIs<ToolAdmission.Denied>(tool.admit(arguments, Unit))
        assertEquals("KAIT-E118", assertIs<KaitConfigurationException>(denied.error).code)
    }

    @Test
    fun `admitted call runs the handler with the key passed to execute`() = runTest {
        val keys = mutableListOf<String>()
        val tool = ToolsBuilder<String>().apply {
            externalTool(
                "pay", "Pay", schema,
                allow = { _, context -> if (context == "ok") ToolDecision.Allow else ToolDecision.Deny("no") },
                idempotencyKey = { arguments, _ -> "order-${arguments["id"]?.jsonPrimitive?.content}" },
            ) { _, context, key ->
                keys += key
                "paid by $context"
            }
        }.build().single()
        val admitted = assertIs<ToolAdmission.Admitted>(tool.admit(arguments, "ok"))
        assertEquals("order-1", admitted.declaredIdempotencyKey)
        assertEquals(arguments, admitted.arguments)
        assertEquals("paid by ok", admitted.execute(admitted.declaredIdempotencyKey!!))
        assertEquals("KAIT-E134", assertFailsWith<KaitConfigurationException> { admitted.execute("retry-key") }.code)
        assertEquals(listOf("order-1"), keys)
        assertFailsWith<IllegalArgumentException> { admitted.execute(" ") }
        assertEquals(1, keys.size)
    }

    @Test
    fun `admit on a read tool without allow declares no key`() = runTest {
        val tool = ToolsBuilder<Unit>().apply {
            externalTool("look", "Look", schema, writes = false) { _, _, key -> "seen $key" }
        }.build().single()
        val admitted = assertIs<ToolAdmission.Admitted>(tool.admit(arguments, Unit))
        assertNull(admitted.declaredIdempotencyKey)
        assertEquals("seen op-1", admitted.execute("op-1"))
    }
}
