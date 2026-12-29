@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration.Companion.milliseconds

@Serializable
private data class RegistryBooking(val hotelId: String)

private data class RegistryIntent(val intentId: String)

internal class Observed(val events: List<AgentEvent>, val failure: Throwable?)

internal suspend fun Flow<AgentEvent>.observed(): Observed {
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
private class StreamOnlyAgent(private val inner: Agent<Unit>, private val before: suspend () -> Unit = {}) : Agent<Unit>(), AgentCalls<Unit> {
    override val calls: AgentCalls<Unit> get() = this

    override fun manifest(): JsonObject = inner.manifest()

    override suspend fun invoke(message: String, context: Unit, conversationId: String?): AgentResult =
        inner.invoke(message, context, conversationId)

    override suspend fun <T> invokeStructuredOutput(
        message: String,
        context: Unit,
        output: StructuredOutput<T>,
        conversationId: String?,
    ): StructuredResult<T> = inner.invokeStructuredOutput(message, context, output, conversationId)

    override fun stream(message: String, context: Unit, conversationId: String?): Flow<AgentEvent> =
        inner.stream(message, context, conversationId).onStart { before() }

    override suspend fun <T> runScope(
        context: Unit,
        events: (suspend (AgentEvent) -> Unit)?,
        block: suspend KaitRunScope<Unit>.() -> T,
    ): T = inner.runScope(context, events, block)

    override suspend fun <T> runScope(
        executionStore: ExecutionStore,
        runId: String,
        context: Unit,
        events: (suspend (AgentEvent) -> Unit)?,
        block: suspend KaitRunScope<Unit>.() -> T,
    ): T = inner.runScope(executionStore, runId, context, events, block)
}

class RunRegistryTest {
    @Test
    fun `a run an agent's own time limit ended is reported failed, not cancelled`() = runTest {
        val agent = StreamOnlyAgent(createAgent<Unit> { model = FakeModel.scripted("hi") }) { withTimeout(5.milliseconds) { awaitCancellation() } }
        val runs = RunRegistry(agent, backgroundScope)
        runs.start("go", Unit, "r1")

        val failure = runCatching { runs.observe("r1")!!.collect() }.exceptionOrNull()

        assertIs<IllegalStateException>(failure)
        assertFalse(failure is CancellationException, "$failure")
        assertIs<TimeoutCancellationException>(failure.cause)
    }

    private val executions = AtomicInteger()
    private val operationKeys = ConcurrentLinkedQueue<String>()
    private val toolEntered = CompletableDeferred<Unit>()
    private val intent = RegistryIntent("intent-1")

    private fun bookingModel(): FakeModel = FakeModel { request ->
        if (request.messages.none { it is Message.ToolOutput }) {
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
        maxRetries = 0
        tools {
            writeTool<RegistryBooking>(
                "create_booking",
                "Create a booking",
                allow = { _, _ -> ToolDecision.Allow },
                repeat = WriteRepeat.NewWrite,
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

        assertTrue(runs.start("Book hotel-1.", intent, "intent-1"))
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
    fun `a run started inside withBudget is bounded by that budget after the block returned`() = runTest {
        val model = bookingModel()
        val runs = RunRegistry(bookingAgent(model), backgroundScope)
        val agent = bookingAgent(FakeModel.scripted("unused"))

        withBudget(maxTokens = 2) { assertTrue(runs.start("Book hotel-1.", intent, "intent-1")) }
        val observed = runs.observe("intent-1")!!.observed()

        val spent = assertIs<BudgetExceededException>(observed.failure)
        assertEquals("KAIT-E111", spent.code)
        assertEquals(1, model.requests.size)
        assertEquals(1, executions.get())

        val laterInvoke = withBudget(maxTokens = 2) {
            runs.start("Book hotel-2.", RegistryIntent("intent-2"), "intent-2")
            runs.observe("intent-2")!!.observed()
            runCatching { agent.invoke("Anything else?", context = intent) }
        }
        assertIs<BudgetExceededException>(laterInvoke.exceptionOrNull())
        assertEquals(2, model.requests.size)
    }

    @Test
    fun `two concurrent registry runs started inside one withBudget share that budget`() = runTest {
        val model = bookingModel()
        val toolGate = CompletableDeferred<Unit>()
        val runs = RunRegistry(bookingAgent(model, toolGate), backgroundScope)

        withBudget(maxTokens = 4) {
            assertTrue(runs.start("Book hotel-1.", intent, "intent-1"))
            assertTrue(runs.start("Book hotel-2.", RegistryIntent("intent-2"), "intent-2"))
        }
        toolEntered.await()
        repeat(10) { if (executions.get() < 2) runCurrent() }
        assertEquals(2, executions.get())
        toolGate.complete(Unit)
        val first = runs.observe("intent-1")!!.observed()
        val second = runs.observe("intent-2")!!.observed()

        assertIs<BudgetExceededException>(first.failure)
        assertIs<BudgetExceededException>(second.failure)
        assertEquals("KAIT-E111", assertIs<BudgetExceededException>(first.failure).code)
        assertEquals(2, model.requests.size)
        assertEquals(2, executions.get())
    }

    @Test
    fun `a run started inside another run is its own run with its own id and keys`() = runTest {
        val runs = RunRegistry(bookingAgent(bookingModel()), backgroundScope)

        bookingAgent(FakeModel.scripted("unused")).runScope(intent) {
            runs.start("Book hotel-1.", intent, "intent-1")
        }
        val observed = runs.observe("intent-1")!!.observed()

        assertNull(observed.failure)
        assertTrue(observed.events.all { it.runId == "intent-1" }, observed.events.toString())
        assertTrue(operationKeys.single().startsWith("intent-1:"), operationKeys.toString())
    }

    @Test
    fun `a run completes with nobody observing`() = runTest {
        val runs = RunRegistry(bookingAgent(bookingModel()), backgroundScope)

        runs.start("Book hotel-1.", intent, "intent-1")
        runCurrent()

        assertEquals(1, executions.get())
        assertIs<AgentEvent.Completed>(runs.observe("intent-1")!!.toList().last())
        assertFalse(runs.cancel("intent-1"))
    }

    @Test
    fun `a late observer replays from the sequence it asks for and then gets live events`() = runTest {
        val toolGate = CompletableDeferred<Unit>()
        val runs = RunRegistry(bookingAgent(bookingModel(), toolGate), backgroundScope)
        runs.start("Book hotel-1.", intent, "intent-1")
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
        runs.start("Book hotel-1.", intent, "intent-1")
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
        runs.start("Book hotel-1.", intent, "intent-1")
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

        assertTrue(runs.start("Book hotel-1.", intent, "intent-1"))
        assertFalse(runs.start("Book hotel-1.", RegistryIntent("other"), "intent-1"))
        runCurrent()
        assertFalse(runs.start("Book hotel-1.", intent, "intent-1"))
        val otherMessage = assertFailsWith<RunStartConflictException> {
            runs.start("Book hotel-2.", intent, "intent-1")
        }
        val otherConversation = assertFailsWith<RunStartConflictException> {
            runs.start("Book hotel-1.", intent, "intent-1", "trip-2")
        }

        assertEquals("KAIT-E129", otherMessage.code)
        assertEquals(RunOutcome.ConfigurationError, otherMessage.outcome)
        assertEquals("intent-1", otherConversation.runId)
        assertEquals(2, model.requests.size)
        assertEquals(1, executions.get())
        assertFailsWith<IllegalArgumentException> { runs.start("Book hotel-1.", intent, " ") }
    }

    @Test
    fun `a late observer past the buffer gets a gap error naming the first missing sequence`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.replyChunks("a", "b", "c", "d", "e", "f"))
        val runs = RunRegistry(createAgent<Unit> { this.model = model }, backgroundScope, maxEventsPerRun = 3)
        runs.start("Spell it.", Unit, "chunks")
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
        val runs = RunRegistry(bookingAgent(model, toolGate), backgroundScope, maxEventsPerRun = 2)
        runs.start("Book hotel-1.", intent, "intent-1")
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
        runs.start("Book hotel-1.", intent, "intent-1")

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
        runs.start("Book hotel-1.", intent, "intent-1")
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
        assertFalse(runs.start("Book hotel-1.", intent, "intent-1"))
        assertEquals(1, executions.get())
    }

    @Test
    fun `cancelling a run twice is the same as cancelling it once`() = runTest {
        val runs = RunRegistry(bookingAgent(bookingModel(), CompletableDeferred()), backgroundScope)
        runs.start("Book hotel-1.", intent, "intent-1")
        val watcher = async { runs.observe("intent-1")!!.observed() }
        toolEntered.await()
        runCurrent()

        assertTrue(runs.cancel("intent-1"))
        assertTrue(runs.cancel("intent-1"), "the run had not ended yet, so the second cancel is accepted like the first")
        runCurrent()

        val early = watcher.await()
        val late = runs.observe("intent-1")!!.observed()
        assertIs<RunCancelledException>(early.failure)
        assertIs<RunCancelledException>(late.failure)
        assertEquals(early.events.map { it::class.simpleName }, late.events.map { it::class.simpleName })
        assertTrue(early.events.none { it is AgentEvent.Completed })
        assertFalse(runs.cancel("intent-1"))
        assertEquals(1, executions.get())
    }

    @Test
    fun `a finished run is forgotten after its retention and its id then starts a new run`() = runTest {
        val model = bookingModel()
        val runs = RunRegistry(bookingAgent(model), backgroundScope, retention = 1.minutes)
        runs.start("Book hotel-1.", intent, "intent-1")
        runCurrent()

        advanceTimeBy(59.seconds)
        assertNotNull(runs.observe("intent-1"))
        advanceTimeBy(2.seconds)
        assertNull(runs.observe("intent-1"))

        assertTrue(runs.start("Book hotel-1.", intent, "intent-1"))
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
        runs.start("quick", Unit, "a")
        runCurrent()
        runs.start("hold", Unit, "b")
        runs.start("hold", Unit, "c")
        runCurrent()

        assertNull(runs.observe("a"))
        val refused = assertFailsWith<RunCapacityException> { runs.start("quick", Unit, "d") }
        assertEquals("KAIT-E131", refused.code)
        assertTrue("maxRuns" in refused.message!!, refused.message)

        hold.complete(Unit)
        runCurrent()
        assertTrue(runs.start("quick", Unit, "d"))
        assertEquals(1, listOf("b", "c").count { runs.observe(it) == null })
    }

    @Test
    fun `close refuses new runs, waits for the unfinished ones and lets observers finish`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val runs = RunRegistry(bookingAgent(bookingModel(), gate), backgroundScope)
        runs.start("Book hotel-1.", intent, "intent-1")
        val watcher = async { runs.observe("intent-1")!!.observed() }
        toolEntered.await()

        val closing = async { runs.close(grace = 30.seconds) }
        runCurrent()
        val refused = assertFailsWith<RunCapacityException> { runs.start("Book hotel-2.", intent, "intent-2") }
        assertEquals("KAIT-E131", refused.code)
        assertTrue("closed" in refused.message!!, refused.message)
        assertFalse(runs.start("Book hotel-1.", intent, "intent-1"), "a held run is attached to, also while closing")
        advanceTimeBy(20.seconds)
        assertTrue(closing.isActive)

        gate.complete(Unit)
        closing.await()
        assertIs<AgentEvent.Completed>(watcher.await().events.last())
        assertEquals(1, executions.get())
    }

    @Test
    fun `close cancels the runs its grace did not cover, and all of them when it is cancelled itself`() = runTest {
        val runs = RunRegistry(bookingAgent(bookingModel(), CompletableDeferred()), backgroundScope)
        runs.start("Book hotel-1.", intent, "intent-1")
        toolEntered.await()
        runs.close(grace = 5.seconds)
        assertEquals(5_000, testScheduler.currentTime)
        assertIs<RunCancelledException>(runs.observe("intent-1")!!.observed().failure)

        val interrupted = RunRegistry(createAgent<Unit> { model = FakeModel { awaitCancellation() } }, backgroundScope)
        interrupted.start("hold", Unit, "a")
        val closing = launch { interrupted.close() }
        runCurrent()
        closing.cancelAndJoin()
        assertIs<RunCancelledException>(interrupted.observe("a")!!.observed().failure)
        for (bad in listOf(Duration.INFINITE, (-1).seconds)) {
            assertFailsWith<IllegalArgumentException> { interrupted.close(bad) }
            assertFailsWith<IllegalArgumentException> { RunRegistry(bookingAgent(bookingModel()), backgroundScope, retention = bad) }
        }
    }

    @Test
    fun `a runtime that only implements the plain stream still gets events named by the run id`() = runTest {
        val agent = StreamOnlyAgent(createAgent<Unit> { model = FakeModel.scripted("hello there") })

        val events = agent.stream("Hi", Unit, "run-7", null).toList()

        assertEquals((0L until events.size).toList(), events.map { it.sequence })
        assertTrue(events.all { it.runId == "run-7" && it.eventId == "run-7:${it.sequence}" }, events.toString())
        assertIs<AgentEvent.Completed>(events.last())
        assertFailsWith<IllegalArgumentException> { agent.stream("Hi", Unit, " ", null) }
        assertFailsWith<IllegalArgumentException> {
            createAgent<Unit> { model = FakeModel.scripted("x") }.stream("Hi", Unit, "", null)
        }
    }
}
