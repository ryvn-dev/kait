@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class RegistryBooking(val hotelId: String)

private data class RegistryIntent(val intentId: String)

private class Observed(val events: List<AgentEvent>, val failure: Throwable?)

private suspend fun Flow<AgentEvent>.observed(): Observed {
    val events = mutableListOf<AgentEvent>()
    val failure = try {
        collect { events += it }
        null
    } catch (e: KaitException) {
        e
    }
    return Observed(events, failure)
}

/** Implements only the three-argument stream, as a runtime written before run ids could be supplied would. */
private class StreamOnlyAgent(private val inner: Agent<Unit>) : Agent<Unit>() {
    override fun manifest(): JsonObject = inner.manifest()

    override suspend fun invoke(message: String, conversationId: String?, context: Unit): AgentResult =
        inner.invoke(message, conversationId, context)

    override suspend fun <T> invokeStructuredOutput(
        message: String,
        conversationId: String?,
        context: Unit,
        output: StructuredOutput<T>,
    ): StructuredResult<T> = inner.invokeStructuredOutput(message, conversationId, context, output)

    override fun stream(message: String, conversationId: String?, context: Unit): Flow<AgentEvent> =
        inner.stream(message, conversationId, context)

    override suspend fun <T> runScope(context: Unit, block: suspend KaitRunScope<Unit>.() -> T): T =
        inner.runScope(context, block)

    override suspend fun <T> runScope(
        context: Unit,
        executionStore: ExecutionStore,
        runId: String,
        block: suspend KaitRunScope<Unit>.() -> T,
    ): T = inner.runScope(context, executionStore, runId, block)
}

class RunRegistryTest {
    private val executions = AtomicInteger()
    private val operationKeys = ConcurrentLinkedQueue<String>()
    private val toolEntered = CompletableDeferred<Unit>()
    private val intent = RegistryIntent("intent-1")

    private fun bookingModel(): FakeModel = FakeModel { request ->
        if (request.messages.none { it is Message.ToolResult }) {
            ModelResponse(
                Message.Assistant("", listOf(ToolCall("call_1", "create_booking", buildJsonObject { put("hotelId", "hotel-1") }))),
                Usage(1, 1),
                FinishReason.ToolCalls,
            )
        } else {
            ModelResponse(Message.Assistant("Booked."), Usage(1, 1), FinishReason.Stop)
        }
    }

    private fun bookingAgent(
        model: ChatModel,
        toolGate: CompletableDeferred<Unit>? = null,
    ): Agent<RegistryIntent> = createAgent<RegistryIntent> {
        this.model = model
        retries = 0
        tools {
            writeTool<RegistryBooking>(
                "create_booking",
                "Create a booking",
                allow = { _, _ -> ToolDecision.Allow },
            ) { input, _, key ->
                executions.incrementAndGet()
                operationKeys += key
                toolEntered.complete(Unit)
                toolGate?.await()
                "booked ${input.hotelId}"
            }
        }
    }

    @Test
    fun `two observers see the same events under the run id and the tool runs once`() = runTest {
        val model = bookingModel()
        val toolGate = CompletableDeferred<Unit>()
        val runs = RunRegistry(bookingAgent(model, toolGate), backgroundScope)

        assertTrue(runs.start("intent-1", "Book hotel-1.", null, intent))
        val first = async { runs.observe("intent-1")!!.toList() }
        val second = async { runs.observe("intent-1")!!.toList() }
        toolEntered.await()
        runCurrent()
        toolGate.complete(Unit)
        val a = first.await()
        val b = second.await()

        assertEquals(a, b)
        assertEquals(a.map { it.eventId }, b.map { it.eventId })
        assertEquals((0L until a.size).toList(), a.map { it.sequence })
        assertTrue(a.all { it.runId == "intent-1" && it.eventId == "intent-1:${it.sequence}" }, a.toString())
        assertEquals("Booked.", assertIs<AgentEvent.Completed>(a.last()).text)
        assertEquals(1, a.count { it is AgentEvent.Completed })
        assertEquals(2, model.requests.size)
        assertEquals(1, executions.get())
        assertTrue(operationKeys.single().startsWith("intent-1:"), operationKeys.toString())
    }

    @Test
    fun `a run completes with nobody observing`() = runTest {
        val runs = RunRegistry(bookingAgent(bookingModel()), backgroundScope)

        runs.start("intent-1", "Book hotel-1.", null, intent)
        runCurrent()

        assertEquals(1, executions.get())
        assertIs<AgentEvent.Completed>(runs.observe("intent-1")!!.toList().last())
        assertFalse(runs.cancel("intent-1"))
    }

    @Test
    fun `a late observer replays from the sequence it asks for and then gets live events`() = runTest {
        val toolGate = CompletableDeferred<Unit>()
        val runs = RunRegistry(bookingAgent(bookingModel(), toolGate), backgroundScope)
        runs.start("intent-1", "Book hotel-1.", null, intent)
        val everything = async { runs.observe("intent-1")!!.toList() }
        toolEntered.await()
        runCurrent()

        val late = async { runs.observe("intent-1", fromSequence = 1)!!.toList() }
        assertFailsWith<IllegalArgumentException> { runs.observe("intent-1", fromSequence = 2) }
        assertFailsWith<IllegalArgumentException> { runs.observe("intent-1", fromSequence = -1) }
        toolGate.complete(Unit)

        val all = everything.await()
        assertIs<AgentEvent.ToolStarted>(all.first())
        assertEquals(all.drop(1), late.await())
        assertEquals(1L, late.await().first().sequence)
        assertEquals(1, executions.get())
    }

    @Test
    fun `the terminal event arrives exactly once for early, mid-run and late observers`() = runTest {
        val toolGate = CompletableDeferred<Unit>()
        val runs = RunRegistry(bookingAgent(bookingModel(), toolGate), backgroundScope)
        runs.start("intent-1", "Book hotel-1.", null, intent)
        val early = async { runs.observe("intent-1")!!.toList() }
        toolEntered.await()
        runCurrent()
        val midRun = async { runs.observe("intent-1", fromSequence = 1)!!.toList() }
        toolGate.complete(Unit)
        runCurrent()
        val late = runs.observe("intent-1")!!.toList()

        for (events in listOf(early.await(), midRun.await(), late)) {
            assertEquals(1, events.count { it is AgentEvent.Completed }, events.toString())
            assertIs<AgentEvent.Completed>(events.last())
        }
        assertEquals(late, early.await())
    }

    @Test
    fun `an observer that stops or is cancelled does not cancel the run`() = runTest {
        val toolGate = CompletableDeferred<Unit>()
        val runs = RunRegistry(bookingAgent(bookingModel(), toolGate), backgroundScope)
        runs.start("intent-1", "Book hotel-1.", null, intent)
        val watcher = launch { runs.observe("intent-1")!!.toList() }
        toolEntered.await()
        runCurrent()

        watcher.cancelAndJoin()
        assertIs<AgentEvent.ToolStarted>(runs.observe("intent-1")!!.first())
        toolGate.complete(Unit)
        val events = runs.observe("intent-1")!!.toList()

        assertEquals("Booked.", assertIs<AgentEvent.Completed>(events.last()).text)
        assertEquals(1, executions.get())
    }

    @Test
    fun `a second start with the same request attaches and a different request conflicts`() = runTest {
        val model = bookingModel()
        val runs = RunRegistry(bookingAgent(model), backgroundScope)

        assertTrue(runs.start("intent-1", "Book hotel-1.", null, intent))
        assertFalse(runs.start("intent-1", "Book hotel-1.", null, RegistryIntent("other")))
        runCurrent()
        assertFalse(runs.start("intent-1", "Book hotel-1.", null, intent))
        val otherMessage = assertFailsWith<RunStartConflictException> {
            runs.start("intent-1", "Book hotel-2.", null, intent)
        }
        val otherConversation = assertFailsWith<RunStartConflictException> {
            runs.start("intent-1", "Book hotel-1.", "trip-2", intent)
        }

        assertEquals("KAIT-E129", otherMessage.code)
        assertEquals(RunOutcome.ConfigurationError, otherMessage.outcome)
        assertEquals("intent-1", otherConversation.runId)
        assertEquals(2, model.requests.size)
        assertEquals(1, executions.get())
        assertFailsWith<IllegalArgumentException> { runs.start(" ", "Book hotel-1.", null, intent) }
    }

    @Test
    fun `a late observer past the buffer gets a gap error naming the first missing sequence`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.replyChunks("a", "b", "c", "d", "e", "f"))
        val runs = RunRegistry(createAgent<Unit> { this.model = model }, backgroundScope, bufferCapacity = 3)
        runs.start("chunks", "Spell it.", null, Unit)
        runCurrent()

        val fromStart = runs.observe("chunks")!!.observed()
        val gap = assertIs<RunEventGapException>(fromStart.failure)
        assertEquals(emptyList(), fromStart.events)
        assertEquals(0L, gap.firstMissingSequence)
        assertEquals(4L, gap.firstKeptSequence)
        assertEquals("KAIT-E128", gap.code)
        assertEquals(RunOutcome.BudgetExceeded, gap.outcome)
        assertTrue("from sequence 0" in gap.message!!, gap.message)

        val kept = runs.observe("chunks", fromSequence = 4)!!.toList()
        assertEquals(listOf(4L, 5L, 6L), kept.map { it.sequence })
        assertIs<AgentEvent.Completed>(kept.last())
        assertEquals(emptyList(), runs.observe("chunks", fromSequence = 7)!!.toList())
    }

    @Test
    fun `a slow observer that falls behind the buffer gets a gap error instead of skipped events`() = runTest {
        val toolGate = CompletableDeferred<Unit>()
        val observerGate = CompletableDeferred<Unit>()
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("create_booking", buildJsonObject { put("hotelId", "hotel-1") }),
            FakeStep.replyChunks("one", " two", " three", " four", " five"),
        )
        val runs = RunRegistry(bookingAgent(model, toolGate), backgroundScope, bufferCapacity = 2)
        runs.start("intent-1", "Book hotel-1.", null, intent)
        val received = mutableListOf<AgentEvent>()
        val slow = async {
            assertFailsWith<RunEventGapException> {
                runs.observe("intent-1")!!.collect {
                    received += it
                    observerGate.await()
                }
            }
        }
        toolEntered.await()
        runCurrent()
        assertEquals(1, received.size)

        toolGate.complete(Unit)
        runCurrent()
        observerGate.complete(Unit)
        val gap = slow.await()

        assertIs<AgentEvent.ToolStarted>(received.single())
        assertEquals(1L, gap.firstMissingSequence)
        val kept = runs.observe("intent-1", gap.firstKeptSequence)!!.toList()
        assertEquals(listOf(gap.firstKeptSequence, gap.firstKeptSequence + 1), kept.map { it.sequence })
        assertIs<AgentEvent.Completed>(kept.last())
    }

    @Test
    fun `a failing run delivers its failure to every observer after the same events`() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("create_booking", buildJsonObject { put("hotelId", "hotel-1") }),
            FakeStep.error(ProviderException(503, "model down")),
        )
        val runs = RunRegistry(bookingAgent(model), backgroundScope)
        runs.start("intent-1", "Book hotel-1.", null, intent)

        val first = async { runs.observe("intent-1")!!.observed() }
        val second = async { runs.observe("intent-1")!!.observed() }
        val observers = listOf(first.await(), second.await(), runs.observe("intent-1")!!.observed())

        for (observed in observers) {
            val failure = assertIs<ProviderException>(observed.failure)
            assertTrue("model down" in failure.message!!, failure.message)
            assertEquals(observers[0].events, observed.events)
            assertTrue(observed.events.none { it is AgentEvent.Completed })
        }
        assertEquals(listOf("ToolStarted", "ToolFinished"), observers[0].events.map { it::class.simpleName })
        assertEquals(1, executions.get())
    }

    @Test
    fun `cancel through the registry ends the run and every observer gets the cancellation`() = runTest {
        val runs = RunRegistry(bookingAgent(bookingModel(), CompletableDeferred()), backgroundScope)
        runs.start("intent-1", "Book hotel-1.", null, intent)
        val watcher = async { runs.observe("intent-1")!!.observed() }
        toolEntered.await()
        runCurrent()

        assertTrue(runs.cancel("intent-1"))
        runCurrent()

        val cancelled = assertIs<RunCancelledException>(watcher.await().failure)
        assertEquals("KAIT-E130", cancelled.code)
        assertEquals(RunOutcome.UnknownOutcome, cancelled.outcome)
        val late = runs.observe("intent-1")!!.observed()
        assertIs<RunCancelledException>(late.failure)
        assertIs<AgentEvent.ToolStarted>(late.events.first())
        assertTrue(late.events.none { it is AgentEvent.Completed })
        assertFalse(runs.cancel("intent-1"))
        assertFalse(runs.cancel("unknown"))
        assertFalse(runs.start("intent-1", "Book hotel-1.", null, intent))
        assertEquals(1, executions.get())
    }

    @Test
    fun `a finished run is forgotten after its retention and its id then starts a new run`() = runTest {
        val model = bookingModel()
        val runs = RunRegistry(bookingAgent(model), backgroundScope, retention = 1.minutes)
        runs.start("intent-1", "Book hotel-1.", null, intent)
        runCurrent()

        advanceTimeBy(59.seconds)
        assertNotNull(runs.observe("intent-1"))
        advanceTimeBy(2.seconds)
        assertNull(runs.observe("intent-1"))

        assertTrue(runs.start("intent-1", "Book hotel-1.", null, intent))
        runCurrent()
        assertEquals(4, model.requests.size)
        assertEquals(2, executions.get())
    }

    @Test
    fun `a full registry forgets its oldest finished run and refuses a start when every run is unfinished`() = runTest {
        val hold = CompletableDeferred<Unit>()
        val model = FakeModel { request ->
            val text = request.messages.filterIsInstance<Message.User>().last().text
            if (text == "hold") hold.await()
            ModelResponse(Message.Assistant("done $text"), Usage(1, 1), FinishReason.Stop)
        }
        val runs = RunRegistry(createAgent<Unit> { this.model = model }, backgroundScope, maxRuns = 2)
        runs.start("a", "quick", null, Unit)
        runCurrent()
        runs.start("b", "hold", null, Unit)
        runs.start("c", "hold", null, Unit)
        runCurrent()

        assertNull(runs.observe("a"))
        val refused = assertFailsWith<IllegalStateException> { runs.start("d", "quick", null, Unit) }
        assertTrue("maxRuns" in refused.message!!, refused.message)

        hold.complete(Unit)
        runCurrent()
        assertTrue(runs.start("d", "quick", null, Unit))
        assertEquals(1, listOf("b", "c").count { runs.observe(it) == null })
    }

    @Test
    fun `a runtime that only implements the plain stream still gets events named by the run id`() = runTest {
        val agent = StreamOnlyAgent(createAgent<Unit> { model = FakeModel.scripted("hello there") })

        val events = agent.stream("Hi", null, Unit, "run-7").toList()

        assertEquals((0L until events.size).toList(), events.map { it.sequence })
        assertTrue(events.all { it.runId == "run-7" && it.eventId == "run-7:${it.sequence}" }, events.toString())
        assertIs<AgentEvent.Completed>(events.last())
        assertFailsWith<IllegalArgumentException> { agent.stream("Hi", null, Unit, " ") }
        assertFailsWith<IllegalArgumentException> {
            createAgent<Unit> { model = FakeModel.scripted("x") }.stream("Hi", null, Unit, "")
        }
    }
}
