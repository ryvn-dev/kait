package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.modelCallLimitMiddleware
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@kotlinx.serialization.Serializable
data class RegressionSentiment(val label: String, val score: Double)

@kotlinx.serialization.Serializable
data class RegressionBox<T>(val value: T)

@JvmInline
@kotlinx.serialization.Serializable
value class RegressionAccountId(val value: String)

@kotlinx.serialization.Serializable
data class RegressionVcInput(val id: RegressionAccountId)

class AgentLoopEdgeCaseTest {

    private fun twoCalls() = Message.Assistant(
        "",
        listOf(
            ToolCall("c1", "t", buildJsonObject { put("city", "A") }),
            ToolCall("c2", "t", buildJsonObject { put("city", "B") }),
        ),
    )

    private fun twoToolAgent(): SimpleAgent = createAgent {
        model = FakeModel { request ->
            if (request.messages.last() is Message.ToolOutput) {
                ModelResponse(Message.Assistant("done"))
            } else {
                ModelResponse(twoCalls(), Usage(), FinishReason.ToolCalls)
            }
        }
        tools { readTool<CityInput>("t", "t") { "r-${it.city}" } }
    }

    @Test
    fun `stream with two parallel tool calls completes`() = runTest {
        val events = twoToolAgent().stream("go").toList()
        assertEquals(2, events.filterIsInstance<AgentEvent.ToolStarted>().size)
        assertEquals(
            setOf("r-A", "r-B"),
            events.filterIsInstance<AgentEvent.ToolFinished>().map { it.result }.toSet(),
        )
        val completed = events.filterIsInstance<AgentEvent.Completed>().single()
        assertEquals("done", completed.text)
        assertTrue(events.last() is AgentEvent.Completed)
    }

    @Test
    fun `collector exception on token propagates as-is without retry`() = runTest {
        var calls = 0
        val model = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse =
                error("unused")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                calls++
                emit(ModelChunk(textDelta = "Hi"))
                emit(ModelChunk(finishReason = FinishReason.Stop))
            }
        }
        val agent = createAgent { this.model = model }
        val error = assertFailsWith<IOException> {
            agent.stream("hi").collect {
                if (it is AgentEvent.Token) throw IOException("client disconnected")
            }
        }
        assertEquals("client disconnected", error.message)
        assertEquals(1, calls)
    }

    @Test
    fun `collector exception on tool event propagates as-is`() = runTest {
        val error = assertFailsWith<IOException> {
            twoToolAgent().stream("go").collect {
                if (it is AgentEvent.ToolFinished) throw IOException("client disconnected")
            }
        }
        assertEquals("client disconnected", error.message)
    }

    @Test
    fun `default retries do not duplicate streamed tokens`() = runTest {
        var calls = 0
        val model = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse =
                error("unused")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                calls++
                emit(ModelChunk(textDelta = "Hel"))
                throw ProviderException(null, "connection reset")
            }
        }
        val agent = createAgent { this.model = model }
        val events = mutableListOf<AgentEvent>()
        val error = assertFailsWith<ProviderException> {
            agent.stream("hi").collect { events += it }
        }
        assertEquals("KAIT-E301: connection reset", error.message)
        assertEquals(
            "Hel",
            events.filterIsInstance<AgentEvent.Token>().joinToString("") { it.text },
        )
        assertEquals(1, calls)
    }

    @Test
    fun `streaming retry still applies before the first chunk`() = runTest {
        var calls = 0
        val model = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse =
                error("unused")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                calls++
                if (calls == 1) throw ProviderException(503, "provider unavailable")
                emit(ModelChunk(textDelta = "Hello world"))
                emit(ModelChunk(finishReason = FinishReason.Stop))
            }
        }
        val agent = createAgent { this.model = model }
        val events = agent.stream("hi").toList()
        assertEquals(
            "Hello world",
            events.filterIsInstance<AgentEvent.Token>().joinToString("") { it.text },
        )
        assertEquals(2, calls)
        assertTrue(events.last() is AgentEvent.Completed)
    }

    @Test
    fun `afterModel redaction is the result text`() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("my SSN is 123")
            middleware {
                afterModel { state ->
                    state.withMessages(
                        state.messages.dropLast(1) +
                            Message.Assistant("[redacted]"),
                    )
                }
            }
        }
        val result = agent.invoke("hi")
        assertEquals("[redacted]", result.text)
        assertEquals("[redacted]", (result.messages.last() as Message.Assistant).text)
    }

    @Test
    fun `afterModel removing tool calls prevents execution`() = runTest {
        var executed = false
        val fake = FakeModel.ofSteps(
            FakeStep.toolCall("delete_account", buildJsonObject { put("city", "X") }),
            FakeStep.reply("ok"),
        )
        val agent = createAgent {
            model = fake
            tools {
                readTool<CityInput>("delete_account", "x") {
                    executed = true
                    "deleted"
                }
            }
            middleware {
                afterModel { state ->
                    val last = state.messages.last()
                    if (last is Message.Assistant && last.toolCalls.isNotEmpty()) {
                        state.withMessages(
                            state.messages.dropLast(1) +
                                last.withText("blocked").withToolCalls(emptyList()),
                        )
                    } else {
                        state
                    }
                }
            }
        }
        val result = agent.invoke("go")
        assertEquals(false, executed)
        assertEquals("blocked", result.text)
        assertEquals(FinishReason.Stop, result.finishReason)
        assertEquals(1, fake.requests.size)
        assertTrue(result.messages.none { it is Message.ToolOutput })
    }

    @Test
    fun `afterModel filtering tool calls executes only the kept calls`() = runTest {
        val executed = mutableListOf<String>()
        val agent = createAgent {
            model = FakeModel { request ->
                if (request.messages.last() is Message.ToolOutput) {
                    ModelResponse(Message.Assistant("done"))
                } else {
                    ModelResponse(twoCalls(), Usage(), FinishReason.ToolCalls)
                }
            }
            tools {
                readTool<CityInput>("t", "t") {
                    executed += it.city
                    "r-${it.city}"
                }
            }
            middleware {
                afterModel { state ->
                    val last = state.messages.last()
                    if (last is Message.Assistant && last.toolCalls.size > 1) {
                        state.withMessages(
                            state.messages.dropLast(1) +
                                last.withToolCalls(last.toolCalls.take(1)),
                        )
                    } else {
                        state
                    }
                }
            }
        }
        val result = agent.invoke("go")
        assertEquals(listOf("A"), executed)
        assertEquals(
            listOf("c1"),
            result.messages.filterIsInstance<Message.ToolOutput>().map { it.toolCallId },
        )
    }

    @Test
    fun `afterModel deleting the assistant message fails without reviving history`() = runTest {
        var executed = false
        val checkpointer = InMemoryCheckpointer()
        checkpointer.save(
            "t1",
            listOf(
                Message.User("earlier"),
                Message.Assistant(
                    "",
                    listOf(ToolCall("old", "t", buildJsonObject { put("city", "A") })),
                ),
                Message.ToolOutput("old", "r-A"),
                Message.Assistant("earlier answer"),
            ),
        )
        val agent = createAgent {
            model = FakeModel.scripted("new answer")
            this.checkpointer = checkpointer
            tools {
                readTool<CityInput>("t", "t") {
                    executed = true
                    "r-${it.city}"
                }
            }
            middleware {
                afterModel { state -> state.withMessages(state.messages.dropLast(1)) }
            }
        }
        val error = assertFailsWith<KaitConfigurationException> {
            agent.invoke("hi", conversationId = "t1")
        }
        assertEquals("KAIT-E122", error.code)
        assertEquals(false, executed)
    }

    @Test
    fun `tool call limit is per run across concurrent runs`() = runTest {
        val agent = createAgent {
            model = FakeModel { request ->
                delay(10)
                if (request.messages.last() is Message.ToolOutput) {
                    ModelResponse(Message.Assistant("done"))
                } else {
                    ModelResponse(
                        Message.Assistant(
                            "",
                            listOf(
                                ToolCall(
                                    "c1",
                                    "t",
                                    buildJsonObject { put("city", "A") },
                                ),
                            ),
                        ),
                        Usage(),
                        FinishReason.ToolCalls,
                    )
                }
            }
            tools {
                readTool<CityInput>("t", "t") {
                    delay(100)
                    "ok"
                }
            }
            middleware { use(toolCallLimitMiddleware(maxToolCalls = 1)) }
        }
        val first = async { agent.invoke("a") }
        val second = async { agent.invoke("b") }
        assertEquals("done", first.await().text)
        assertEquals("done", second.await().text)
        assertEquals("done", agent.invoke("c").text)
    }

    @Test
    fun `stream timeout throws typed KaitTimeoutException`() = runTest {
        val model = object : ChatModel {
            override suspend fun complete(request: ModelRequest): ModelResponse =
                error("unused")

            override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
                delay(10.seconds)
                emit(ModelChunk(textDelta = "late"))
            }
        }
        val agent = createAgent {
            this.model = model
            timeout = 100.milliseconds
        }
        val error = assertFailsWith<KaitTimeoutException> {
            agent.stream("hi").toList()
        }
        assertEquals(100.milliseconds, error.timeout)
    }

    @Test
    fun `inner model timeout is not relabelled as agent timeout`() = runTest {
        val agent = createAgent {
            model = FakeModel {
                withTimeout(50.milliseconds) {
                    delay(10.seconds)
                    ModelResponse(Message.Assistant("late"))
                }
            }
            timeout = 10.seconds
            maxRetries = 0
        }
        // Nobody cancelled the run, so its caller gets a failure and no cancellation, with the model's timeout as its cause.
        val failure = assertFailsWith<IllegalStateException> { agent.invoke("hi") }
        assertTrue(failure !is CancellationException && failure.cause is TimeoutCancellationException, "$failure")
    }

    @Test
    fun `afterAgent replacement reaches answer but not persisted history`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        val agent = createAgent {
            model = FakeModel.scripted("my SSN is 123", "my SSN is 123")
            this.checkpointer = checkpointer
            middleware {
                afterAgent { state ->
                    state.withMessages(
                        state.messages.dropLast(1) +
                            Message.Assistant("[redacted]"),
                    )
                }
            }
        }
        val result = agent.invoke("hi", conversationId = "t1")
        assertEquals("[redacted]", result.text)
        assertEquals(
            "my SSN is 123",
            (checkpointer.load("t1").last() as Message.Assistant).text,
        )
        val events = agent.stream("hi again").toList()
        assertEquals(
            "[redacted]",
            events.filterIsInstance<AgentEvent.Completed>().single().text,
        )
    }

    @Test
    fun `afterAgent cleanup runs when loading history fails`() = runTest {
        var afterAgentRan = false
        val failingCheckpointer = object : Checkpointer {
            override val versioning = CheckpointVersioning.LastWriterWins

            override suspend fun load(conversationId: String): List<Message> {
                throw IllegalStateException("disk unavailable")
            }

            override suspend fun save(conversationId: String, messages: List<Message>) = Unit
        }
        val agent = createAgent {
            model = FakeModel.scripted("answer")
            checkpointer = failingCheckpointer
            middleware {
                afterAgent { state ->
                    afterAgentRan = true
                    state
                }
            }
        }
        val error = assertFailsWith<IllegalStateException> {
            agent.invoke("hi", conversationId = "t1")
        }
        assertEquals("disk unavailable", error.message)
        assertTrue(afterAgentRan)
    }

    @Test
    fun `structured repair shares the whole invoke deadline`() = runTest {
        var calls = 0
        val agent = createAgent {
            model = FakeModel {
                delay(80)
                calls++
                ModelResponse(
                    Message.Assistant(
                        if (calls == 1) "bad" else "{\"label\":\"p\",\"score\":1.0}",
                    ),
                )
            }
            timeout = 100.milliseconds
        }
        assertFailsWith<KaitTimeoutException> {
            agent.invoke<RegressionSentiment>("classify")
        }
    }

    @Test
    fun `structured repair keeps the thread locked until invoke finishes`() = runTest {
        val checkpointer = InMemoryCheckpointer()
        val agent = createAgent {
            model = FakeModel { request ->
                delay(100)
                val lastUser = request.messages
                    .filterIsInstance<Message.User>()
                    .last()
                    .text
                ModelResponse(
                    Message.Assistant(
                        when {
                            lastUser == "classify" -> "bad json"
                            lastUser.startsWith("Your previous reply") ->
                                "{\"label\":\"p\",\"score\":1.0}"
                            else -> "plain"
                        },
                    ),
                )
            }
            this.checkpointer = checkpointer
        }
        val structured = async {
            agent.invoke<RegressionSentiment>("classify", conversationId = "t1")
        }
        val plain = async {
            delay(50)
            agent.invoke("other", conversationId = "t1")
        }
        assertEquals("p", structured.await().label)
        assertEquals("plain", plain.await().text)
        val users = checkpointer.load("t1")
            .filterIsInstance<Message.User>()
            .map { it.text.take(20) }
        assertEquals("other", users.last())
    }

    @Test
    fun `model call limit counts logical calls not retry attempts`() = runTest {
        var calls = 0
        val agent = createAgent {
            model = FakeModel {
                calls++
                if (calls == 1) throw ProviderException(503, "provider unavailable")
                ModelResponse(Message.Assistant("done"))
            }
            maxRetries = 1
            middleware { use(modelCallLimitMiddleware(maxModelCalls = 1)) }
        }
        assertEquals("done", agent.invoke("hi").text)
        assertEquals(2, calls)
    }

    @Test
    fun `schema cache distinguishes generic type arguments`() = runTest {
        val fake = FakeModel.scripted("{\"value\":1}", "{\"value\":\"a\"}")
        val agent = createAgent { model = fake }
        agent.invoke<RegressionBox<Int>>("x")
        agent.invoke<RegressionBox<String>>("y")
        val type = fake.requests[1].responseSchema!!["properties"]!!
            .jsonObject["value"]!!.jsonObject["type"]!!.jsonPrimitive.content
        assertEquals("string", type)
    }

    @Test
    fun `finite nesting of generic data classes is not recursive`() = runTest {
        val fake = FakeModel.scripted("{\"value\":{\"value\":\"a\"}}")
        val agent = createAgent { model = fake }
        val result = agent.invoke<RegressionBox<RegressionBox<String>>>("x")
        assertEquals("a", result.value.value)
    }

    @Test
    fun `value class fields use their underlying wire schema`() {
        val builder = ToolsBuilder<Unit>()
        builder.readTool<RegressionVcInput>("v", "v") { "ok" }
        val id = builder.build().single().parameters["properties"]!!
            .jsonObject["id"]!!.jsonObject
        assertEquals("string", id["type"]?.jsonPrimitive?.content)
    }
}
