package dev.ryvn.kait.test

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FakeModelContractTest {
    private fun request(model: FakeModel): ModelRequest =
        ModelRequest(model = model, messages = listOf(Message.User("hi")))

    @Test
    fun `scripted replies are consumed in order and requests are recorded`() = runTest {
        val model = FakeModel.scripted("one", "two")

        assertEquals("one", model.complete(request(model)).message.text)
        assertEquals("two", model.complete(request(model)).message.text)
        assertEquals(2, model.requests.size)
        assertEquals("fake", model.providerKind)
    }

    @Test
    fun `exhausted script fails naming the call and the fix`() = runTest {
        val model = FakeModel.scripted("only")

        model.complete(request(model))
        val error = assertFailsWith<AssertionError> { model.complete(request(model)) }

        assertTrue(error.message!!.contains("script exhausted"), error.message)
        assertTrue(error.message!!.contains("Add more scripted steps"), error.message)
    }

    @Test
    fun `tool call step carries name arguments usage and a generated id`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("lookup", buildJsonObject { put("city", "Taipei") }),
        )

        val response = model.complete(request(model))

        assertEquals(FinishReason.ToolCalls, response.finishReason)
        assertEquals(Usage(inputTokens = 10, outputTokens = 5), response.usage)
        val call = response.message.toolCalls.single()
        assertEquals("lookup", call.name)
        assertTrue(call.id.isNotBlank())
        assertEquals("Taipei", call.arguments["city"].toString().trim('"'))
    }

    @Serializable
    private class Rating(val score: Int)

    @Test
    fun `a script that ends while the agent repairs an answer fails a test that expects another exception`() = runTest {
        val agent = createAgent { model = FakeModel.scripted("not JSON") }

        val failed = assertFailsWith<AssertionError> { assertFailsWith<IllegalStateException> { agent.invoke<Rating>("Rate it") } }

        assertTrue("FakeModel script exhausted: no step left for model call #2." in failed.message.orEmpty(), failed.message)
    }

    @Test
    fun `error step throws the scripted exception unchanged`() = runTest {
        val boom = IllegalStateException("provider down")
        val model = FakeModel.ofSteps(FakeStep.error(boom))

        val thrown = assertFailsWith<IllegalStateException> { model.complete(request(model)) }

        assertEquals(boom, thrown)
    }

    @Test
    fun `streamed reply chunks join to the reply and end with usage`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.replyChunks("Hel", "lo ", "world"))

        val chunks = model.stream(request(model)).toList()

        assertEquals("Hello world", chunks.joinToString("") { it.textDelta })
        assertEquals(FinishReason.Stop, chunks.last().finishReason)
        assertEquals(Usage(inputTokens = 10, outputTokens = 5), chunks.last().usage)
    }

    @Test
    fun `handler model answers complete and stream from the request`() = runTest {
        val model = FakeModel { req ->
            ModelResponse(
                Message.Assistant("saw ${(req.messages.single() as Message.User).text}"),
                Usage(inputTokens = 1, outputTokens = 2),
            )
        }

        assertEquals("saw hi", model.complete(request(model)).message.text)
        val chunks = model.stream(request(model)).toList()
        assertEquals("saw hi", chunks.joinToString("") { it.textDelta })
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `refusal step surfaces on complete and stream`() = runTest {
        val completeModel = FakeModel.ofSteps(
            FakeStep.Reply(text = "", refusal = "cannot help"),
        )
        assertEquals("cannot help", completeModel.complete(request(completeModel)).refusal)

        val streamModel = FakeModel.ofSteps(
            FakeStep.Reply(text = "", refusal = "cannot help"),
        )
        val chunks = streamModel.stream(request(streamModel)).toList()
        assertEquals("cannot help", chunks.mapNotNull { it.refusalDelta }.joinToString(""))
    }
}
