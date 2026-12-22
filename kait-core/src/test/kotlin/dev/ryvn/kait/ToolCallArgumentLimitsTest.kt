@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Arguments too deep or too large to walk safely are refused for every model, port and decision, by one rule. */
class ToolCallArgumentLimitsTest {
    private val schema = JsonObject(mapOf("type" to JsonPrimitive("object")))

    private fun nested(depth: Int): JsonObject {
        var element: JsonElement = JsonPrimitive(1)
        repeat(depth) { element = JsonObject(mapOf("a" to element)) }
        return element as JsonObject
    }

    private fun call(arguments: JsonObject) = ToolCall("c1", "lookup", arguments)

    private inner class Looking {
        var runs = 0
        val history = InMemoryCheckpointer()
        val model = FakeModel { request ->
            if (request.messages.last() is Message.User) {
                ModelResponse(Message.Assistant("", listOf(call(nested(10_000)))), Usage(1, 1), FinishReason.ToolCalls)
            } else {
                ModelResponse(Message.Assistant("done"), Usage(1, 1), FinishReason.Stop)
            }
        }
        val agent = createAgent {
            model = this@Looking.model
            checkpointer = history
            tools { externalTool("lookup", "Look up", schema, writes = false) { _: JsonObject, _: Unit, _ -> runs++; "found" } }
        }
    }

    @Test
    fun `a call any model makes with arguments 10000 levels deep is refused and never stored`() = runTest {
        for (streaming in listOf(false, true)) {
            val case = Looking()
            if (streaming) case.agent.stream("go", conversationId = "c-1").toList() else case.agent.invoke("go", conversationId = "c-1")

            val saved = case.history.load("c-1")
            val refused = saved.filterIsInstance<Message.Assistant>().first().toolCalls.single()
            assertEquals(0, case.runs, "streaming=$streaming")
            assertEquals(JsonObject(emptyMap()), refused.arguments)
            assertTrue("KAIT-E142" in refused.argumentsError.orEmpty(), refused.argumentsError)
            assertTrue("KAIT-E142" in saved.filterIsInstance<Message.ToolOutput>().single().text)
        }
    }

    @Test
    fun `a run scope's tool port and a managed tool refuse the same arguments`() = runTest {
        val case = Looking()
        val port = case.agent.runScope { tools.call(call(nested(10_000)), step = 0, index = 0) }
        assertTrue(port.isError && "KAIT-E142" in port.text, port.text)

        val managed = ToolsBuilder<Unit>().apply {
            externalTool("lookup", "Look up", schema, writes = false) { _, _, _ -> case.runs++; "found" }
        }.buildManaged().single()
        val error = assertFailsWith<ToolException> { managed.call(nested(65), Unit) }
        assertTrue("KAIT-E142" in error.message.orEmpty(), error.message)
        assertEquals("found", managed.call(nested(64), Unit))
        assertEquals(1, case.runs)
    }

    @Test
    fun `a decision with changed arguments over the limit is not made`() {
        val error = assertFailsWith<KaitConfigurationException> { ApprovalDecision.approve("a1", by = "bob", arguments = nested(65)) }
        assertEquals("KAIT-E142", error.code)
        assertEquals(nested(64), ApprovalDecision.approve("a1", by = "bob", arguments = nested(64)).arguments)
    }

    @Test
    fun `text and parsed arguments are held to the same limits`() {
        val empty = call(JsonObject(emptyMap()))
        val atLimit = JsonObject(mapOf("a" to JsonPrimitive("x".repeat(1_048_576 - 8))))
        val over = JsonObject(mapOf("a" to JsonPrimitive("x".repeat(1_048_576 - 7))))
        assertEquals(1_048_576, atLimit.toString().length)
        for (allowed in listOf(nested(64), atLimit, JsonObject(mapOf("a" to JsonArray(listOf(JsonPrimitive(1), JsonPrimitive(true))))))) {
            assertNull(empty.withArgumentsJson(allowed.toString()).argumentsError)
            assertSame(allowed, call(allowed).withinArgumentLimits().arguments)
        }
        for (refused in listOf(nested(65), over)) {
            assertTrue("KAIT-E142" in empty.withArgumentsJson(refused.toString()).argumentsError.orEmpty())
            assertTrue("KAIT-E142" in call(refused).withinArgumentLimits().argumentsError.orEmpty())
        }
        for (unreadable in listOf("", "  ", "[1]", "{city:", "null")) {
            assertTrue(empty.withArgumentsJson(unreadable).argumentsError.orEmpty().startsWith("provider sent"), unreadable)
        }
    }
}
