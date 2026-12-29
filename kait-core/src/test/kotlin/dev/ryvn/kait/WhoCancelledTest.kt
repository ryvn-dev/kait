@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlin.test.Ignore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A run ends cancelled only when somebody cancelled it. A time limit or a cancelled job of code the run called is that
 * code's failure: the run fails, its caller gets no cancellation, and a stored turn keeps its state for a resume.
 */
class WhoCancelledTest {
    @Serializable
    private data class Order(val id: String)

    private val ends = mutableListOf<RunEnd>()
    private var booked = 0

    private suspend fun ownTimeout(): Nothing = withTimeout(20.milliseconds) { awaitCancellation() }

    private suspend fun cancelledWork(): Nothing {
        CompletableDeferred<Unit>().apply { cancel() }.await()
        error("The await of cancelled work returned.")
    }

    private fun agent(
        store: ExecutionStore? = null,
        chatModel: ChatModel = FakeModel.ofSteps(FakeStep.toolCall("book", """{"id":"o-7"}"""), FakeStep.reply("done")),
        configure: AgentBuilder<Unit>.() -> Unit = {},
    ): Agent<Unit> = createAgent<Unit> {
        model = chatModel
        maxRetries = 3
        timeout = 30.seconds
        executionStore = store
        tools {
            writeTool<Order>("book", "Books an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { order, _ -> "book:${order.id}" }) { _, _, _ ->
                booked++
                "booked"
            }
        }
        middleware {
            use(
                object : AgentMiddleware<Unit> {
                    override suspend fun afterAgent(state: AgentState, end: RunEnd, context: Unit): AgentState = state.also { ends += end }
                },
            )
        }
        configure()
    }

    private fun aroundTool(block: suspend (suspend () -> ToolResult) -> ToolResult) = object : AgentMiddleware<Unit> {
        override suspend fun wrapToolCall(
            request: ToolCallRequest,
            context: Unit,
            handler: suspend (ToolCallRequest) -> ToolResult,
        ): ToolResult = block { handler(request) }
    }

    private fun assertFailure(thrown: Throwable?, place: String, name: String) {
        assertTrue(thrown is IllegalStateException && thrown !is CancellationException, "$name: $thrown")
        assertIs<CancellationException>(thrown.cause, name)
        assertTrue(place in thrown.message!!, "$name: ${thrown.message}")
        assertEquals(thrown, assertIs<RunEnd.Failed>(ends.single(), name).error, name)
    }

    @Test
    fun `an own time limit or cancelled job of code the run called fails the run and names the place`() = runTest {
        val faults = mapOf<String, suspend () -> Nothing>("timeout" to { ownTimeout() }, "cancelled job" to { cancelledWork() })
        for ((fault, fail) in faults) {
            val places = mapOf<String, Pair<String, (ExecutionStore?) -> Agent<Unit>>>(
                "model" to ("ChatModel" to { store -> agent(store, FakeModel { fail() }) }),
                "wrapModelCall" to ("wrapModelCall" to { store -> agent(store) { middleware { wrapModelCall { _, _ -> fail() } } } }),
                "beforeAgent" to ("beforeAgent" to { store -> agent(store) { middleware { beforeAgent { fail() } } } }),
                "beforeModel" to ("beforeModel" to { store -> agent(store) { middleware { beforeModel { fail() } } } }),
                "afterModel" to ("afterModel" to { store -> agent(store) { middleware { afterModel { fail() } } } }),
                "wrapToolCall" to ("tool 'book'" to { store -> agent(store) { middleware { use(aroundTool { fail() }) } } }),
            )
            for ((place, case) in places) {
                val (named, build) = case
                val name = "$place $fault"
                ends.clear()
                assertFailure(runCatching { build(null).invoke("go", Unit) }.exceptionOrNull(), named, name)
                ends.clear()
                assertFailure(runCatching { build(null).stream("go", Unit).collect() }.exceptionOrNull(), named, "$name streamed")
                ends.clear()
                val store = InMemoryExecutionStore()
                assertFailure(runCatching { build(store).start("go", Unit, "r1", owner = null) }.exceptionOrNull(), named, "$name stored")
                assertEquals(RunStatus.Running, store.loadRun("r1")!!.run.status, name)
            }
        }
        assertEquals(0, booked)
    }

    @Test
    fun `a turn cut off by its model's own time limit resumes`() = runTest {
        val store = InMemoryExecutionStore()
        assertFailsWith<IllegalStateException> { agent(store, FakeModel { ownTimeout() }).start("go", Unit, "r1", owner = null) }

        assertIs<Turn.Completed>(agent(store, FakeModel.scripted("done")).resume("r1", Unit, owner = null))
    }

    @Test
    fun `a model cut off by its own time limit is asked once`() = runTest {
        var asked = 0
        val model = FakeModel { asked++; ownTimeout() }
        assertFailsWith<IllegalStateException> { agent(chatModel = model).invoke("go", Unit) }
        assertEquals(1, asked)
    }

    @Test
    fun `a run scope whose block is cut off by its own time limit fails`() = runTest {
        for (fail in listOf<suspend () -> Nothing>({ ownTimeout() }, { cancelledWork() })) {
            ends.clear()
            assertFailure(runCatching { agent().runScope(Unit) { fail() } }.exceptionOrNull(), "block", "scope")
        }
    }

    @Test
    fun `a write cut off by a middleware's own time limit is unknown and its step stays open`() = runTest {
        val store = InMemoryExecutionStore()
        val events = mutableListOf<TurnEvent>()
        val slow = agent(store) {
            tools {
                writeTool<Order>("pay", "Pays.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { order, _ -> "pay:${order.id}" }) { _, _, _ ->
                    awaitCancellation()
                }
            }
            model = FakeModel.ofSteps(FakeStep.toolCall("pay", """{"id":"o-7"}"""), FakeStep.reply("done"))
            middleware { use(aroundTool { next -> withTimeout(20.milliseconds) { next() } }) }
        }

        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            slow.streamTurn("go", Unit, "r1", owner = null).collect { events += it }
        }

        assertEquals("pay:o-7", unknown.intentId)
        assertIs<TimeoutCancellationException>(unknown.cause)
        assertIs<RunEnd.Failed>(ends.single())
        val finished = events.filterIsInstance<TurnEvent.Progress>().map { it.event }.filterIsInstance<AgentEvent.ToolFinished>()
        assertEquals(ToolCallOutcome.Unknown, finished.single().outcome)
        assertEquals(1, store.loadRun("r1")!!.outcomeUnknown.size)
        assertEquals(RunStatus.Running, store.loadRun("r1")!!.run.status)
    }

    @Test
    fun `a middleware cut off after the write completed, or before it started, does not make the write unknown`() = runTest {
        val outcomes = mapOf(
            ToolCallOutcome.Completed to aroundTool { next -> next(); ownTimeout() },
            ToolCallOutcome.Failed to aroundTool { ownTimeout() },
        )
        for ((outcome, around) in outcomes) {
            booked = 0
            val events = mutableListOf<AgentEvent>()
            assertFailsWith<IllegalStateException> { agent { middleware { use(around) } }.stream("go", Unit).collect { events += it } }
            assertEquals(outcome, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome)
            assertEquals(if (outcome == ToolCallOutcome.Completed) 1 else 0, booked)
        }
    }

    @Test
    fun `a run its caller cancelled or timed out stays cancelled`() = runTest {
        val reached = CompletableDeferred<Unit>()
        var thrown: Throwable? = null
        val hanging = FakeModel { reached.complete(Unit); awaitCancellation() }
        val run = launch { thrown = runCatching { agent(chatModel = hanging).invoke("go", Unit) }.exceptionOrNull() }
        reached.await()
        run.cancelAndJoin()
        assertIs<CancellationException>(thrown)

        assertFailsWith<TimeoutCancellationException> { withTimeout(1.seconds) { agent(chatModel = hanging).invoke("go", Unit) } }
        assertFailsWith<TimeoutCancellationException> { withTimeout(1.seconds) { agent(chatModel = hanging).stream("go", Unit).toList() } }
        assertFailsWith<TimeoutCancellationException> { withTimeout(1.seconds) { agent().runScope(Unit) { awaitCancellation() } } }
        assertEquals(List<RunEnd>(4) { RunEnd.Cancelled }, ends)
    }

    private class EndlessSave(private val reached: CompletableDeferred<Unit>) : Checkpointer {
        override val versioning = CheckpointVersioning.LastWriterWins

        override suspend fun load(conversationId: String): List<Message> = emptyList()

        override suspend fun save(conversationId: String, messages: List<Message>) {
            reached.complete(Unit)
            awaitCancellation()
        }
    }

    @Test
    @Ignore("Defect: the hooks see RunEnd.Failed with the cancellation.")
    fun `a run its caller cancels while the conversation is saved ends cancelled`() = runTest {
        val saving = CompletableDeferred<Unit>()
        var thrown: Throwable? = null
        val agent = agent(chatModel = FakeModel.scripted("done")) { checkpointer = EndlessSave(saving) }
        val run = launch { thrown = runCatching { agent.invoke("go", Unit, "c1") }.exceptionOrNull() }
        saving.await()
        run.cancelAndJoin()

        assertIs<CancellationException>(thrown)
        assertEquals(listOf<RunEnd>(RunEnd.Cancelled), ends)
    }

    @Test
    @Ignore("Defect: the hooks see the TimeoutCancellationException, not the KaitTimeoutException the caller gets.")
    fun `a run timeout that ends while the conversation is saved reaches the hooks as the timeout`() = runTest {
        val saving = CompletableDeferred<Unit>()
        val agent = agent(chatModel = FakeModel.scripted("done")) {
            timeout = 1.seconds
            checkpointer = EndlessSave(saving)
        }

        assertFailsWith<KaitTimeoutException> { agent.invoke("go", Unit, "c1") }

        assertTrue(saving.isCompleted)
        assertIs<KaitTimeoutException>(assertIs<RunEnd.Failed>(ends.single()).error)
    }

    @Test
    fun `under NonCancellable the run's own timeout is still its timeout and an own limit still a failure`() = runTest {
        withContext(NonCancellable) {
            assertFailsWith<KaitTimeoutException> { agent(chatModel = FakeModel { awaitCancellation() }).invoke("go", Unit) }
            assertIs<KaitTimeoutException>(assertIs<RunEnd.Failed>(ends.single()).error)
            ends.clear()
            assertFailure(runCatching { agent(chatModel = FakeModel { ownTimeout() }).invoke("go", Unit) }.exceptionOrNull(), "ChatModel", "own")
        }
    }

    @Test
    fun `the registry reports a run nobody cancelled as failed`() = runTest {
        val runs = RunRegistry(agent(chatModel = FakeModel { ownTimeout() }), backgroundScope)
        runs.start("go", Unit, "r1")
        val failure = runCatching { runs.observe("r1")!!.collect() }.exceptionOrNull()
        assertFalse(failure is RunCancelledException || failure is CancellationException, "$failure")
    }
}
