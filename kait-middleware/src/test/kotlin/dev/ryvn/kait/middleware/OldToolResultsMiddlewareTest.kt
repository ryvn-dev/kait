@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentBuilder
import dev.ryvn.kait.Checkpointer
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FileContentPart
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.Turn
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Which tool results a request still carries whole, over the exchanges of a conversation. */
class OldToolResultsMiddlewareTest {
    @Serializable
    private data class Query(val about: String = "")

    @Serializable
    private data class Reply(val text: String)

    private val requests = CopyOnWriteArrayList<ModelRequest>()
    private val line = "[This call to 'search' worked. Its result is from earlier in the conversation and is no longer shown. You can call " +
        "'search' again with the same arguments to get the result as it is now.]"

    private fun found(about: String) = "What the files say about $about: " + "text ".repeat(100)

    private val searching: ToolsBuilder<Unit>.() -> Unit = {
        readTool<Query>("search", "Searches the files") { found(it.about) }
    }

    private fun call(id: String, tool: String, about: String) = ToolCall(id, tool, buildJsonObject { put("about", about) })

    private fun ModelRequest.question() = messages.filterIsInstance<Message.User>().last().text

    /** Calls every tool of [tools] about the question at step 0, then answers. */
    private fun asking(vararg tools: String = arrayOf("search")) = FakeModel { request ->
        requests += request
        val about = request.question()
        ModelResponse(
            if (request.step == 0) Message.Assistant("", tools.map { call("$it-$about", it, about) }) else Message.Assistant("Answer on $about"),
        )
    }

    private fun agent(
        model: FakeModel,
        keep: Int,
        history: Checkpointer = InMemoryCheckpointer(),
        old: ToolsBuilder<Unit>.() -> Unit = searching,
        settings: AgentBuilder<Unit>.() -> Unit = {},
    ): SimpleAgent = createAgent {
        this.model = model
        maxRetries = 0
        checkpointer = history
        middleware { use(oldToolResultsMiddleware(keep, old)) }
        settings()
    }

    private fun List<Message>.outputs() = filterIsInstance<Message.ToolOutput>()

    /** The questions whose search result [this] request carries whole, and those it carries the line for. */
    private fun ModelRequest.wholeAndShort(): Pair<List<String>, List<String>> =
        messages.outputs().partition { it.text != line }.let { (whole, short) ->
            whole.map { it.toolCallId.substringAfter('-') } to short.map { it.toolCallId.substringAfter('-') }
        }

    private fun assertPaired(request: ModelRequest) {
        val open = mutableListOf<String>()
        for (message in request.messages) {
            when (message) {
                is Message.Assistant -> open += message.toolCalls.map { it.id }
                is Message.ToolOutput -> assertTrue(open.remove(message.toolCallId), "a result without its call: $message")
                else -> assertEquals(emptyList(), open, "a call without its result")
            }
        }
        assertEquals(emptyList(), open, "a call without its result")
    }

    @Test
    fun `the results of the last exchanges stay whole and each older one is one line`() = runTest {
        val history = InMemoryCheckpointer()
        val agent = agent(asking(), keep = 2, history)
        for (about in listOf("a", "b", "c", "d")) agent.invoke(about, "chat")

        assertEquals(
            listOf(
                emptyList<String>() to emptyList<String>(), listOf("a") to emptyList(),
                listOf("a") to emptyList(), listOf("a", "b") to emptyList(),
                listOf("b") to listOf("a"), listOf("b", "c") to listOf("a"),
                listOf("c") to listOf("a", "b"), listOf("c", "d") to listOf("a", "b"),
            ),
            requests.map { it.wholeAndShort() },
        )
        assertEquals(listOf(found("c"), found("d")), requests.last().messages.outputs().drop(2).map { it.text })
        assertEquals(listOf("a", "b", "c", "d").map(::found), history.load("chat").outputs().map { it.text }, "the stored conversation changed")
    }

    @Test
    fun `a call and its result stay a pair and nothing but the text of the result changes`() = runTest {
        val history = InMemoryCheckpointer()
        val agent = agent(asking("search", "look"), keep = 1, history, old = { searching(); readTool<Query>("look", "Looks") { found(it.about) } })
        for (about in listOf("a", "b", "c")) agent.invoke(about, "chat")

        requests.forEach(::assertPaired)
        val sent = requests.last().messages
        val stored = history.load("chat").dropLast(1)
        assertEquals(stored.size, sent.size)
        assertEquals(stored.map(::withoutText), sent.map(::withoutText))
        assertEquals(4, sent.outputs().count { "no longer shown" in it.text })
        assertContains(sent.outputs()[1].text, "You can call 'look' again")
    }

    private fun withoutText(message: Message) = if (message is Message.ToolOutput) message.withText("") else message

    @Test
    fun `a tool outside the block, an error and a short result stay as they are`() = runTest {
        val agent = agent(
            asking("search", "note", "fail", "refund"), keep = 1,
            old = {
                readTool<Query>("search", "Searches") { "short" }
                readTool<Query>("fail", "Fails") { throw ToolException("fail", "The index of ${it.about} is down. " + "x".repeat(400)) }
            },
        ) {
            tools {
                readTool<Query>("note", "Reads a note") { found(it.about) }
                writeTool<Query>("refund", "Refunds", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { query, _ -> query.about }) { query, _, _ ->
                    "Refunded " + found(query.about)
                }
            }
        }
        val first = agent.invoke("a", "chat").messages.outputs()
        agent.invoke("b", "chat")

        assertEquals(4, first.size)
        assertEquals(first, requests.last().messages.outputs().take(4))
    }

    @Test
    fun `the parts of an old result leave the request with its text`() = runTest {
        val note = FileContentPart("a".repeat(64), 10, "image/png", "chart.png")
        val sent = listOf("a", "b").flatMap { about ->
            listOf(
                Message.User(about), Message.Assistant("", listOf(call("s-$about", "search", about))),
                Message.ToolOutput("s-$about", "ok", toolName = "search").withParts(listOf(note)), Message.Assistant("Answer"),
            )
        } + Message.User("c")
        var passed = emptyList<Message>()
        oldToolResultsMiddleware(2, searching).wrapModelCall(ModelRequest(asking(), sent), Unit) { request ->
            passed = request.messages
            ModelResponse(Message.Assistant("done"))
        }
        assertEquals(listOf(line to emptyList(), "ok" to listOf(note)), passed.outputs().map { it.text to it.parts })
    }

    @Test
    fun `every round of the current exchange stays whole, also after a rejected answer and in a repair`() = runTest {
        val rounds = 3
        val model = FakeModel { request ->
            requests += request
            val about = if (request.messages.any { it is Message.User && it.text == "b" }) "b" else "a"
            val answers = request.messages.takeLastWhile { it !is Message.User || it.text != about }.count { it is Message.Assistant && it.toolCalls.isEmpty() }
            ModelResponse(
                when {
                    request.step < rounds -> Message.Assistant("", listOf(call("${request.step}-$about", "search", about)))
                    answers == 0 -> Message.Assistant("rejected")
                    answers == 1 -> Message.Assistant("no JSON")
                    else -> Message.Assistant("""{"text":"done"}""")
                },
            )
        }
        val agent = agent(model, keep = 1) {
            middleware { afterModel { state -> state.also { if ((it.messages.last() as? Message.Assistant)?.text == "rejected") reask("Say it better") } } }
        }
        agent.invokeStructured<Reply>("a", "chat")
        val before = requests.size
        assertEquals("done", agent.invokeStructured<Reply>("b", "chat").value.text)

        val ofB = requests.drop(before)
        assertEquals(listOf(0, 1, 2, 3, 4, 4), ofB.map { it.step })
        assertEquals(listOf(0, 1, 2, 3, 3, 3), ofB.map { it.wholeAndShort().first.size })
        assertTrue(ofB.all { it.wholeAndShort().second == listOf("a", "a", "a") })
        requests.forEach(::assertPaired)
    }

    @Test
    fun `a repair at the first step counts as part of the exchange it repairs`() = runTest {
        val model = FakeModel { request ->
            requests += request
            val searches = request.messages.any { it is Message.User && it.text == "a" } && request.messages.none { it is Message.User && it.text == "b" }
            val repaired = request.tools.isEmpty()
            ModelResponse(
                when {
                    searches && request.step == 0 -> Message.Assistant("", listOf(call("0-a", "search", "a")))
                    searches || repaired -> Message.Assistant("""{"text":"done"}""")
                    else -> Message.Assistant("no JSON")
                },
            )
        }
        val agent = agent(model, keep = 2)
        agent.invokeStructured<Reply>("a", "chat")
        agent.invokeStructured<Reply>("b", "chat")

        assertTrue(requests.last().tools.isEmpty())
        assertEquals(listOf("a") to emptyList(), requests.last().wholeAndShort())
    }

    @Test
    fun `a resumed run sends the requests of a run that was not stopped`() = runBlocking {
        suspend fun conversation(stopAt: String?): List<List<Message>> {
            requests.clear()
            val history = InMemoryCheckpointer()
            val store = InMemoryExecutionStore()
            lateinit var job: Job
            fun agent(stops: Boolean) = agent(
                FakeModel { request ->
                    requests += request
                    val stopping = stops && request.question() == "d" && stopAt == "model" && request.step == 1
                    if (stopping) {
                        requests.removeLast()
                        job.cancel()
                        currentCoroutineContext().ensureActive()
                    }
                    ModelResponse(
                        if (request.step < 2) {
                            Message.Assistant("", listOf(call("${request.step}-${request.question()}", "search", request.question())))
                        } else {
                            Message.Assistant("Answer on ${request.question()}")
                        },
                    )
                },
                keep = 2, history,
                old = {
                    readTool<Query>("search", "Searches the files") {
                        if (stops && it.about == "d" && stopAt == "tool") job.cancel()
                        currentCoroutineContext().ensureActive()
                        found(it.about)
                    }
                },
            ) { executionStore = store }

            for (about in listOf("a", "b", "c")) assertIs<Turn.Completed>(agent(stops = false).start(about, "r-$about", "chat", owner = null))
            if (stopAt == null) {
                assertIs<Turn.Completed>(agent(stops = false).start("d", "r-d", "chat", owner = null))
            } else {
                job = launch(start = CoroutineStart.LAZY) { agent(stops = true).start("d", "r-d", "chat", owner = null) }
                job.start()
                job.join()
                assertTrue(job.isCancelled, stopAt)
                assertIs<Turn.Completed>(agent(stops = false).resume("r-d", owner = null), stopAt)
            }
            return requests.map { it.messages }
        }

        val whole = conversation(stopAt = null)
        assertEquals(12, whole.size)
        assertEquals(4, whole.last().outputs().count { it.text == line })
        for (stopAt in listOf("model", "tool")) assertEquals(whole, conversation(stopAt), stopAt)
    }

    @Test
    fun `a write tool is refused when the middleware is built`() {
        val declared: ToolsBuilder<Unit>.() -> Unit = {
            searching()
            writeTool<Query>("refund", "Refunds", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { query, _ -> query.about }) { _, _, _ -> "done" }
        }
        val imported: ToolsBuilder<Unit>.() -> Unit = {
            externalTool(
                "refund", "Imported, and not said to read only", buildJsonObject { put("type", "object") },
                allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { _, _ -> "k" },
            ) { _, _, _ -> "done" }
        }
        for (tools in listOf(declared, imported)) {
            val refused = assertFailsWith<KaitConfigurationException> { oldToolResultsMiddleware(3, tools) }
            assertEquals("KAIT-E216", refused.code)
            assertContains(refused.message!!, "oldToolResultsMiddleware got 'refund', which can write")
            assertContains(refused.message!!, "Register writes in tools { } instead")
        }
    }

    @Test
    fun `keeping no exchange or a negative number is refused, and any larger number keeps what there is`() = runTest {
        for (keep in listOf(0, -1)) {
            val refused = assertFailsWith<KaitConfigurationException> { oldToolResultsMiddleware(keep, searching) }
            assertEquals("KAIT-E216", refused.code)
            assertContains(refused.message!!, "keepExchanges $keep")
        }
        val agent = agent(asking(), keep = Int.MAX_VALUE)
        for (about in listOf("a", "b", "c")) agent.invoke(about, "chat")
        assertEquals(listOf("a", "b", "c") to emptyList(), requests.last().wholeAndShort())
    }
}
