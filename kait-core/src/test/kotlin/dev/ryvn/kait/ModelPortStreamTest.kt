@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.budgetMiddleware
import dev.ryvn.kait.core.createAgent
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class StreamToolInput(val id: String)

/** A model that only streams: each collection runs the next scripted body, and complete fails the test. */
internal class StreamingModel(vararg bodies: suspend FlowCollector<ModelChunk>.(ModelRequest) -> Unit) : ChatModel {
    private val scripts = ConcurrentLinkedQueue(bodies.toList())
    private val recorded = CopyOnWriteArrayList<ModelRequest>()

    val requests: List<ModelRequest> get() = recorded.toList()

    override suspend fun complete(request: ModelRequest): ModelResponse =
        error("complete was called, but the port must stream")

    override fun stream(request: ModelRequest): Flow<ModelChunk> = flow {
        recorded += request
        val body = scripts.poll() ?: error("no stream scripted for model call ${recorded.size}")
        body(request)
    }
}

internal fun streamed(
    vararg text: String,
    usage: Usage = Usage(4, 2),
): suspend FlowCollector<ModelChunk>.(ModelRequest) -> Unit = {
    for (delta in text) emit(ModelChunk(textDelta = delta))
    emit(ModelChunk(usage = usage, finishReason = FinishReason.Stop))
}

private val hello = ModelPortRequest(listOf(Message.User("hello")))

class ModelPortStreamTest {
    @Test
    fun `a port that only completes streams its whole reply as one chunk, once per collection`() = runTest {
        var calls = 0
        val lookup = ToolCall("c1", "lookup", buildJsonObject { put("id", "1") })
        val port = object : ModelPort {
            override val guarantees: ExecutionGuarantees = ExecutionGuarantees.Unmanaged
            override suspend fun complete(request: ModelPortRequest): ModelResponse {
                calls++
                return ModelResponse(Message.Assistant("Hi", listOf(lookup)), Usage(3, 1), FinishReason.ToolCalls)
                    .withRefusal("partly refused")
            }
        }
        val flow = port.stream(hello)
        assertEquals(0, calls)
        val chunk = flow.toList().single()
        assertEquals("Hi", chunk.textDelta)
        assertEquals(listOf(lookup), chunk.toolCalls)
        assertEquals(Usage(3, 1), chunk.usage)
        assertEquals(FinishReason.ToolCalls, chunk.finishReason)
        assertEquals("partly refused", chunk.refusalDelta)
        flow.toList()
        assertEquals(2, calls)
    }

    @Test
    fun `the unmanaged port streams through ChatModel stream and sends the next step on each collection`() = runTest {
        val model = StreamingModel(streamed("Hel", "lo"), streamed("again"))
        val flow = model.asUnmanagedPort(temperature = 0.3).stream(hello)
        assertEquals(listOf("Hel", "lo", ""), flow.toList().map { it.textDelta })
        assertEquals(listOf("again", ""), flow.toList().map { it.textDelta })
        assertEquals(listOf(0, 1), model.requests.map { it.step })
        assertEquals(listOf(0.3, 0.3), model.requests.map { it.temperature })
    }

    @Test
    fun `a run scope port streams through the wrap chain and ends with the call's tool calls, usage and finish reason`() = runTest {
        val wrapped = AtomicInteger()
        val lookup = ToolCall("c1", "lookup", buildJsonObject { put("id", "1") })
        val charge = ToolCall("c2", "charge", buildJsonObject { put("id", "1") })
        val model = StreamingModel({ _ ->
            emit(ModelChunk(textDelta = "Check"))
            emit(ModelChunk(textDelta = "ing"))
            emit(ModelChunk(toolCalls = listOf(lookup), usage = Usage(6, 2)))
        })
        val agent = createAgent {
            this.model = model
            tools {
                readTool<StreamToolInput>("lookup", "lookup") { "found" }
                writeTool<StreamToolInput>("charge", "charge", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ -> "charged" }
            }
            middleware {
                wrapModelCall { request, handler ->
                    wrapped.incrementAndGet()
                    handler(request)
                }
            }
        }
        agent.runScope {
            val offered = tools.tools.filter { it.name == "lookup" }
            val chunks = this.model.stream(hello.withTools(offered)).toList()
            assertEquals(listOf("Check", "ing", ""), chunks.map { it.textDelta })
            assertTrue(chunks.dropLast(1).all { it.toolCalls.isEmpty() && it.usage == null && it.finishReason == null })
            val last = chunks.last()
            assertEquals(listOf(lookup), last.toolCalls)
            assertEquals(Usage(6, 2), last.usage)
            assertEquals(FinishReason.ToolCalls, last.finishReason)
            assertEquals(Usage(6, 2), usage)
            assertEquals(ToolCallOutcome.Completed, tools.call(lookup, step = 0, index = 0).outcome)
            assertEquals(ToolCallOutcome.Rejected, tools.call(charge, step = 0, index = 1).outcome)
        }
        assertEquals(1, wrapped.get())
        assertEquals(listOf("lookup"), model.requests.single().tools.map { it.name })
    }

    @Test
    fun `the first token of a run scope stream reaches the collector while the model call is still open`() = runTest {
        val firstSeen = CompletableDeferred<Unit>()
        val model = StreamingModel({ _ ->
            emit(ModelChunk(textDelta = "first"))
            firstSeen.await()
            emit(ModelChunk(textDelta = " second", usage = Usage(2, 2), finishReason = FinishReason.Stop))
        })
        val agent = createAgent { this.model = model }
        val texts = agent.runScope {
            this.model.stream(hello)
                .onEach { if (it.textDelta == "first") firstSeen.complete(Unit) }
                .toList()
                .map { it.textDelta }
        }
        assertEquals(listOf("first", " second", ""), texts)
    }

    @Test
    fun `a refusal reaches the run scope stream collector once, on the last chunk`() = runTest {
        val model = StreamingModel({ _ ->
            emit(ModelChunk().withRefusalDelta("I can't "))
            emit(ModelChunk().withRefusalDelta("help with that."))
            emit(ModelChunk(finishReason = FinishReason.ContentFilter))
        })
        val agent = createAgent { this.model = model }
        val chunk = agent.runScope { this.model.stream(hello).toList() }.single()
        assertEquals("I can't help with that.", chunk.refusalDelta)
        assertEquals(FinishReason.ContentFilter, chunk.finishReason)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `budget middleware, withBudget and the provider attempt cap stop a run scope stream before the model is called`() = runTest {
        val budgeted = StreamingModel(streamed("one", usage = Usage(10, 10)), streamed("two"))
        val withMiddleware = createAgent {
            model = budgeted
            middleware { use(budgetMiddleware(maxTokens = 15)) }
        }
        withMiddleware.runScope {
            model.stream(hello).toList()
            assertFailsWith<BudgetExceededException> { model.stream(hello).toList() }
        }
        assertEquals(1, budgeted.requests.size)

        val shared = StreamingModel(streamed("one", usage = Usage(10, 10)), streamed("two"))
        val plain = createAgent { model = shared }
        withBudget(maxTokens = 15) {
            plain.runScope {
                model.stream(hello).toList()
                assertFailsWith<BudgetExceededException> { model.stream(hello).toList() }
            }
        }
        assertEquals(1, shared.requests.size)

        val capped = StreamingModel(streamed("one"), streamed("two"))
        val oneAttempt = createAgent {
            model = capped
            maxProviderAttempts = 1
            maxRetries = 0
        }
        oneAttempt.runScope {
            model.stream(hello).toList()
            val error = assertFailsWith<LimitExceededException> { model.stream(hello).toList() }
            assertEquals("KAIT-E102", error.code)
            assertTrue(
                error.message!!.startsWith(
                    "KAIT-E102: Run '$runId' reached its limit of 1 provider attempts (maxProviderAttempts, retries and child " +
                        "agents included), so the model was not asked again. ",
                ),
                error.message,
            )
        }
        assertEquals(1, capped.requests.size)
    }

    @Test
    fun `modelCallTimeout and the scope deadline bound a run scope stream that stops sending`() = runTest {
        val hung = StreamingModel({ _ ->
            emit(ModelChunk(textDelta = "a"))
            awaitCancellation()
        })
        val perCall = createAgent {
            model = hung
            modelCallTimeout = 1.seconds
            maxRetries = 0
        }
        val tokens = mutableListOf<String>()
        val error = assertFailsWith<KaitTimeoutException> {
            perCall.runScope { model.stream(hello).collect { tokens += it.textDelta } }
        }
        assertTrue(error.perModelCall)
        assertEquals(listOf("a"), tokens)

        val stalled = StreamingModel({ _ -> awaitCancellation() })
        val bounded = createAgent {
            model = stalled
            timeout = 5.seconds
        }
        val start = testScheduler.currentTime
        val deadline = assertFailsWith<KaitTimeoutException> { bounded.runScope { model.stream(hello).toList() } }
        assertEquals(false, deadline.perModelCall)
        assertEquals(5_000, testScheduler.currentTime - start)
    }

    @Test
    fun `modelCallTimeout does not cut a run scope stream that keeps sending`() = runTest {
        val steady = StreamingModel({ _ ->
            repeat(6) {
                delay(500.milliseconds)
                emit(ModelChunk(textDelta = "a"))
            }
            emit(ModelChunk(usage = Usage(4, 2), finishReason = FinishReason.Stop))
        })
        val agent = createAgent {
            model = steady
            modelCallTimeout = 1.seconds
            maxRetries = 0
        }
        val tokens = mutableListOf<String>()
        val start = testScheduler.currentTime

        agent.runScope { model.stream(hello).collect { tokens += it.textDelta } }

        assertEquals("aaaaaa", tokens.joinToString(""))
        assertTrue(testScheduler.currentTime - start >= 3_000, "the stream took ${testScheduler.currentTime - start} ms, three times the limit")
        assertEquals(1, steady.requests.size)
    }

    @Test
    fun `a run scope stream is retried before its first token and never after it`() = runTest {
        val model = StreamingModel(
            { _ -> throw ProviderException(503, "busy") },
            streamed("ok"),
            { _ ->
                emit(ModelChunk(textDelta = "par"))
                throw ProviderException(503, "dropped")
            },
            streamed("never"),
        )
        val agent = createAgent {
            this.model = model
            maxRetries = 2
        }
        val tokens = mutableListOf<String>()
        agent.runScope {
            assertEquals(listOf("ok", ""), this.model.stream(hello).toList().map { it.textDelta })
            val error = assertFailsWith<ProviderException> {
                this.model.stream(hello).collect { tokens += it.textDelta }
            }
            assertEquals(503, error.statusCode)
        }
        assertEquals(listOf("par"), tokens)
        assertEquals(3, model.requests.size)
    }

    @Test
    fun `collecting a run scope stream twice makes two metered model calls at the next steps`() = runTest {
        val model = StreamingModel(streamed("one", usage = Usage(3, 1)), streamed("two", usage = Usage(5, 2)))
        val agent = createAgent { this.model = model }
        agent.runScope {
            val flow = this.model.stream(hello)
            assertEquals(0, model.requests.size)
            assertEquals(listOf("one", ""), flow.toList().map { it.textDelta })
            assertEquals(listOf("two", ""), flow.toList().map { it.textDelta })
            assertEquals(Usage(8, 3), usage)
        }
        assertEquals(listOf(0, 1), model.requests.map { it.step })
    }

    @Test
    fun `cancelling the collector of a run scope stream cancels the model call`() = runTest {
        var abandoned = false
        val early = StreamingModel({ _ ->
            emit(ModelChunk(textDelta = "a"))
            try {
                awaitCancellation()
            } finally {
                abandoned = true
            }
        })
        val first = createAgent { model = early }.runScope { model.stream(hello).first() }
        assertEquals("a", first.textDelta)
        assertTrue(abandoned, "stopping collection did not cancel the model stream")

        val started = CompletableDeferred<Unit>()
        var cancelled = false
        val hung = StreamingModel({ _ ->
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        })
        val job = async { createAgent { model = hung }.runScope { model.stream(hello).toList() } }
        started.await()
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
        assertTrue(cancelled, "cancelling the caller did not cancel the model stream")
    }

    @Test
    fun `a run scope stream collected after the scope returned throws KAIT-E125 and calls nothing`() = runTest {
        val model = StreamingModel(streamed("x"))
        val agent = createAgent { this.model = model }
        val flow = agent.runScope { this.model.stream(hello) }
        val error = assertFailsWith<KaitConfigurationException> { flow.toList() }
        assertEquals("KAIT-E125", error.code)
        assertEquals(0, model.requests.size)
    }
}
