@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Several calls in one reply, and replies chosen by the request instead of by arrival order. */
class FakeModelChoiceTest {
    @Serializable
    private class Place(val name: String)

    private val book = FakeStep.toolCall("book", """{"name":"Oslo"}""")
    private val notify = FakeStep.toolCall("notify", """{"name":"Ada"}""")

    private fun request(vararg messages: Message) = ModelRequest(FakeModel.scripted(), messages.toList())

    @Test
    fun `one reply makes every call in order, by complete and by stream`() = runTest {
        val both = FakeStep.toolCalls(book, notify)
        val model = FakeModel.ofSteps(both, both)

        val completed = model.complete(request(Message.User("go")))
        val streamed = model.stream(request(Message.User("go"))).toList().single()

        assertEquals(listOf("call_1" to "book", "call_2" to "notify"), completed.message.toolCalls.map { it.id to it.name })
        assertEquals(FinishReason.ToolCalls, completed.finishReason)
        assertEquals(Usage(10, 5), completed.usage)
        assertEquals(listOf("call_3" to "book", "call_4" to "notify"), streamed.toolCalls.map { it.id to it.name })
        assertEquals(0, model.remainingSteps)
    }

    @Test
    fun `an agent runs both calls of the reply before it asks the model again`() = runTest {
        val ran = mutableListOf<String>()
        val fake = FakeModel.ofSteps(FakeStep.toolCalls(book, notify), FakeStep.reply("done"))
        val agent = createAgent<Unit> {
            model = fake
            maxParallelTools = 1
            tools {
                readTool<Place>("book", "Book a place") { ran += "book ${it.name}"; "booked" }
                readTool<Place>("notify", "Notify a person") { ran += "notify ${it.name}"; "notified" }
            }
        }

        assertEquals("done", agent.invoke("go", Unit).text)

        assertEquals(listOf("book Oslo", "notify Ada"), ran)
        assertEquals(2, fake.requests.size)
        assertEquals(listOf("booked", "notified"), fake.requests.last().messages.filterIsInstance<Message.ToolOutput>().map { it.text })
    }

    @Test
    fun `a reply with several calls is a value that keeps them through a copy`() {
        val both = FakeStep.toolCalls(book, notify) as FakeStep.ToolCallStep

        assertEquals(FakeStep.toolCalls(book, notify), both)
        assertEquals(FakeStep.toolCalls(book, notify).hashCode(), both.hashCode())
        assertNotEquals(book, both)
        assertNotEquals(FakeStep.toolCalls(notify, book), both)
        assertEquals(listOf(notify), both.moreCalls)
        assertEquals(listOf(notify), both.withText("on it").moreCalls)
        assertTrue("name=notify" in both.toString(), both.toString())
        assertEquals(book, FakeStep.toolCalls(book))
        assertEquals(listOf(notify, book), (FakeStep.toolCalls(FakeStep.toolCalls(book, notify), book) as FakeStep.ToolCallStep).moreCalls)
    }

    @Test
    fun `a reply that cannot be made fails while the script is built and names the fix`() {
        val none = assertFailsWith<IllegalArgumentException> { FakeStep.toolCalls() }
        val text = assertFailsWith<IllegalArgumentException> { FakeStep.toolCalls(book, FakeStep.reply("hi")) }
        val usage = assertFailsWith<IllegalArgumentException> {
            FakeStep.toolCalls(book, FakeStep.ToolCallStep(name = "notify", usage = Usage(1, 1)))
        }

        assertTrue("FakeStep.reply(text)" in none.message.orEmpty(), none.message)
        assertTrue("step 2" in text.message.orEmpty(), text.message)
        assertTrue("\"notify\"" in usage.message.orEmpty() && "first call" in usage.message.orEmpty(), usage.message)
    }

    @Test
    fun `the same request gets the same reply, from this model and from a new one`() = runTest {
        fun model() = FakeModel.byRound(FakeStep.toolCalls(book, notify), book, FakeStep.reply("done"))
        val first = model()
        val opening = request(Message.User("go"))

        val calls = first.complete(opening).message.toolCalls
        assertEquals(calls, first.complete(opening).message.toolCalls)
        assertEquals(calls, model().complete(opening).message.toolCalls)

        val second = arrayOf(Message.User("go"), Message.Assistant("", calls))
        assertEquals(listOf("call_3"), model().complete(request(*second)).message.toolCalls.map { it.id })
        val third = second + Message.Assistant("", listOf(ToolCall("call_3", "book", JsonObject(emptyMap()))))
        assertEquals("done", first.complete(request(*third)).message.text)

        val past = assertFailsWith<IllegalStateException> { first.complete(request(*third, Message.Assistant("done"))) }
        assertTrue("3 steps" in past.message.orEmpty() && "Add a step" in past.message.orEmpty(), past.message)
        assertEquals(0, first.remainingSteps)
    }

    @Test
    fun `agents side by side each get their own script, whichever asks first`() = runTest {
        val fake = FakeModel.byPrompt(
            "Find flights" to listOf(book, FakeStep.reply("two flights")),
            "Find hotels" to listOf(FakeStep.reply("one hotel")),
        )
        val agent = createAgent<Unit> {
            model = fake
            tools { readTool<Place>("book", "Book a place") { "booked" } }
        }

        for (order in listOf(listOf("Find flights", "Find hotels"), listOf("Find hotels", "Find flights"))) {
            val answers = order.map { prompt -> async { prompt to agent.invoke("$prompt to Oslo", Unit).text } }.awaitAll()
            assertEquals(mapOf("Find flights" to "two flights", "Find hotels" to "one hotel"), answers.toMap())
        }
    }

    @Test
    fun `a prompt is matched in system and user messages only, first script first`() = runTest {
        val fake = FakeModel.byPrompt("hotel" to listOf(FakeStep.reply("one")), "Find" to listOf(FakeStep.reply("two"), FakeStep.reply("three")))

        assertEquals("one", fake.complete(request(Message.System("You find a hotel"), Message.User("Find it"))).message.text)
        assertEquals("three", fake.complete(request(Message.User("Find it"), Message.Assistant("a hotel?"))).message.text)

        val unknown = assertFailsWith<IllegalStateException> { fake.complete(request(Message.User("Cancel"))) }
        assertTrue("\"hotel\", \"Find\"" in unknown.message.orEmpty() && "Cancel" in unknown.message.orEmpty(), unknown.message)
    }

    @Test
    fun `scripts that could never answer fail while the model is built`() {
        val steps = listOf(FakeStep.reply("hi"))
        assertFailsWith<IllegalArgumentException> { FakeModel.byRound() }
        assertFailsWith<IllegalArgumentException> { FakeModel.byPrompt() }
        assertFailsWith<IllegalArgumentException> { FakeModel.byPrompt(" " to steps) }
        assertFailsWith<IllegalArgumentException> { FakeModel.byPrompt("a" to steps, "a" to steps) }
        assertFailsWith<IllegalArgumentException> { FakeModel.byPrompt("a" to emptyList()) }
    }
}
