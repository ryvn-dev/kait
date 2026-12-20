package dev.ryvn.kait.test

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.Usage
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FakeModelEdgeTest {
    private fun request(text: String = "hi") = ModelRequest(FakeModel.scripted(), listOf(Message.User(text)))

    @Test
    fun `empty chunks stream no text but still finish with usage`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.Reply("hidden", chunks = emptyList()))
        val chunks = model.stream(request()).toList()
        assertEquals(1, chunks.size)
        assertEquals(FinishReason.Stop, chunks.single().finishReason)
        assertEquals(Usage(10, 5), chunks.single().usage)
    }

    @Test
    fun `empty reply streams only the terminal chunk`() = runTest {
        val model = FakeModel.scripted("")
        val chunks = model.stream(request()).toList()
        assertEquals(1, chunks.size)
        assertEquals("", chunks.single().textDelta)
    }

    @Test
    fun `scripted factory replies in order with default usage`() = runTest {
        val model = FakeModel.scripted("one", "two")
        assertEquals("one", model.complete(request()).message.text)
        val second = model.complete(request())
        assertEquals("two", second.message.text)
        assertEquals(Usage(10, 5), second.usage)
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `handler tool calls and refusal stream through`() = runTest {
        val model = FakeModel { req ->
            if (req.messages.size == 1) {
                ModelResponse(
                    Message.Assistant("calling", listOf(ToolCall("id-1", "search", buildJsonObject { put("q", "x") }))),
                    Usage(3, 4),
                    FinishReason.ToolCalls,
                )
            } else {
                ModelResponse(Message.Assistant(""), Usage(1, 1), FinishReason.Stop).withRefusal("cannot")
            }
        }
        val chunks = model.stream(request()).toList()
        assertEquals("calling", chunks.first().textDelta)
        assertEquals("search", chunks.last().toolCalls.single().name)
        val refused = model.stream(ModelRequest(FakeModel.scripted(), listOf(Message.User("a"), Message.User("b")))).toList()
        assertTrue(refused.any { it.refusalDelta == "cannot" }, refused.toString())
    }

    @Test
    fun `explicit tool call id and arguments error are carried`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep(name = "search", id = "given", argumentsError = "bad json"),
        )
        val call = model.complete(request()).message.toolCalls.single()
        assertEquals("given", call.id)
        assertEquals("bad json", call.argumentsError)
    }

    @Test
    fun `replyChunks joins chunks as the complete text`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.replyChunks("ab", "cd"))
        assertEquals("abcd", model.complete(request()).message.text)
    }
}
