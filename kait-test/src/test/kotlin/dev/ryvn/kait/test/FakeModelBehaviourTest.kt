package dev.ryvn.kait.test

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class FakeModelBehaviourTest {

    private fun request(text: String = "hi") =
        ModelRequest(model = FakeModel.scripted(), messages = listOf(Message.User(text)))

    @Test
    fun `exhausted script fails naming the call and the fix`() = runTest {
        val model = FakeModel.scripted("one")
        model.complete(request())
        val error = assertFailsWith<IllegalStateException> { model.complete(request()) }
        assertTrue(error.message!!.contains("exhausted"), error.message)
        assertTrue(error.message!!.contains("Add more scripted steps"), error.message)
    }

    @Test
    fun `exhausted script names the model call by its position`() = runTest {
        val model = FakeModel.scripted("one")
        model.complete(request())
        val error = assertFailsWith<IllegalStateException> { model.complete(request()) }
        assertTrue("model call #2." in error.message!!, error.message)
    }

    @Test
    fun `generated tool call ids do not shift the model call number of an exhausted script`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.toolCall("lookup"), FakeStep.toolCall("lookup"), FakeStep.reply("done"))
        assertEquals("call_1", model.complete(request()).message.toolCalls.single().id)
        assertEquals("call_2", model.stream(request()).toList().flatMap { it.toolCalls }.single().id)
        model.complete(request())
        val error = assertFailsWith<IllegalStateException> { model.stream(request()).toList() }
        assertTrue("model call #4." in error.message!!, error.message)
        assertEquals(4, model.requests.size)
    }

    @Test
    fun `exhausted stream fails the same way as complete`() = runTest {
        val model = FakeModel.scripted()
        assertFailsWith<IllegalStateException> { model.stream(request()).toList() }
    }

    @Test
    fun `error step throws the declared exception as-is`() = runTest {
        val boom = IllegalArgumentException("provider down")
        val model = FakeModel.ofSteps(FakeStep.error(boom))
        val thrown = assertFailsWith<IllegalArgumentException> { model.complete(request()) }
        assertEquals("provider down", thrown.message)
    }

    @Test
    fun `streamed text equals the non-streaming reply text`() = runTest {
        val streamed = FakeModel.scripted("hello brave world")
            .stream(request()).toList().joinToString("") { it.textDelta }
        val completed = FakeModel.scripted("hello brave world")
            .complete(request()).message.text
        assertEquals(completed, streamed)
    }

    @Test
    fun `explicit chunks stream in order and join to the reply`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.replyChunks("a", "b", "c"))
        val chunks = model.stream(request()).toList()
        assertEquals(listOf("a", "b", "c"), chunks.map { it.textDelta }.filter { it.isNotEmpty() })
    }

    @Test
    fun `tool call step carries name arguments and a generated id`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("search", buildJsonObject { put("city", "Taipei") }),
        )
        val call = model.complete(request()).message.toolCalls.single()
        assertEquals("search", call.name)
        assertTrue(call.id.isNotBlank())
        assertEquals("\"Taipei\"", call.arguments["city"].toString())
    }

    @Test
    fun `generated tool call ids differ between calls`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.toolCall("a"), FakeStep.toolCall("a"))
        val first = model.complete(request()).message.toolCalls.single().id
        val second = model.complete(request()).message.toolCalls.single().id
        assertTrue(first != second, "$first vs $second")
    }

    @Test
    fun `recorded requests are a snapshot later calls do not change`() = runTest {
        val model = FakeModel.scripted("one", "two")
        model.complete(request("first"))
        val snapshot = model.requests
        model.complete(request("second"))
        assertEquals(1, snapshot.size)
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `failed and exhausted calls are still recorded`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.error(RuntimeException("x")))
        assertFailsWith<RuntimeException> { model.complete(request()) }
        assertFailsWith<IllegalStateException> { model.complete(request()) }
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `concurrent calls each consume exactly one step`() = runTest {
        val model = FakeModel.scripted(*(1..20).map { "reply-$it" }.toTypedArray())
        val replies = (1..20).map { async { model.complete(request()).message.text } }
            .awaitAll()
        assertEquals((1..20).map { "reply-$it" }.toSet(), replies.toSet())
        assertEquals(20, model.requests.size)
    }

    @Test
    fun `handler model answers every call and streams its text`() = runTest {
        val model = FakeModel { req ->
            dev.ryvn.kait.ModelResponse(
                Message.Assistant("saw ${(req.messages.first() as Message.User).text}"),
                dev.ryvn.kait.Usage(1, 1),
                FinishReason.Stop,
            )
        }
        assertEquals("saw a", model.complete(request("a")).message.text)
        assertEquals("saw b", model.complete(request("b")).message.text)
        val streamed = model.stream(request("c")).toList()
            .joinToString("") { it.textDelta }
        assertEquals("saw c", streamed)
    }

    @Test
    fun `refusal step surfaces as refusal not answer text`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.Reply("", refusal = "cannot help"))
        val response = model.complete(request())
        assertEquals("cannot help", response.refusal)
        assertEquals("", response.message.text)
    }

    @Test
    fun `provider kind is fake`() {
        assertEquals("fake", FakeModel.scripted().providerKind)
    }

    @Test
    fun `complete and stream share one script in order`() = runTest {
        val model = FakeModel.scripted("first", "second")
        assertEquals("first", model.complete(request()).message.text)
        val streamed = model.stream(request()).toList().joinToString("") { it.textDelta }
        assertEquals("second", streamed)
    }
}
