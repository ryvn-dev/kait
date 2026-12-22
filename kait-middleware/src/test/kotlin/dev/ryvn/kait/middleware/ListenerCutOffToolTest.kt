package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** What a listener is told of a tool call that the run's time limit or a cancellation of the run cut off. */
class ListenerCutOffToolTest {
    @Serializable
    private data class Room(val id: String)

    private open class Heard : AgentListener<Unit> {
        val calls = mutableListOf<ToolCallRecord>()
        val ends = mutableListOf<RunEnd>()

        override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
            calls += call
        }

        override suspend fun onRunEnd(run: RunSummary, context: Unit) {
            ends += run.end
        }
    }

    private val entered = CompletableDeferred<Unit>()

    private suspend fun hang(): String {
        entered.complete(Unit)
        awaitCancellation()
    }

    private fun agent(tool: String, listener: AgentListener<Unit>, onListenerError: (Throwable) -> Unit = {}): SimpleAgent = createAgent {
        model = FakeModel.ofSteps(FakeStep.toolCall(tool, """{"id":"r-7"}"""), FakeStep.reply("done"))
        maxRetries = 0
        timeout = 5.seconds
        tools {
            writeTool<Room>("book", "Books a room.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { room, _ -> "book:${room.id}" }) { _, _, _ ->
                hang()
            }
            readTool<Room>("look", "Looks at a room.") { hang() }
        }
        middleware { use(listenerMiddleware(listener, onListenerError = onListenerError)) }
    }

    @Test
    fun `a write cut off by the run timeout is heard as unknown, as the stream says`() = runTest {
        val invoked = Heard()
        assertFailsWith<KaitTimeoutException> { agent("book", invoked).invoke("go") }

        val streamed = Heard()
        val events = mutableListOf<AgentEvent>()
        assertFailsWith<KaitTimeoutException> { agent("book", streamed).stream("go").collect { events += it } }

        for (heard in listOf(invoked, streamed)) {
            val call = heard.calls.single()
            assertEquals("book", call.name)
            assertEquals(ToolCallOutcome.Unknown, call.outcome)
            assertTrue(call.isError)
            assertIs<TimeoutCancellationException>(call.error)
            assertIs<KaitTimeoutException>(assertIs<RunEnd.Failed>(heard.ends.single()).error)
        }
        assertEquals(ToolCallOutcome.Unknown, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome)
    }

    @Test
    fun `a write cut off by a cancellation of the run is heard as unknown`() = runTest {
        val heard = Heard()
        val run = launch { agent("book", heard).invoke("go") }
        entered.await()
        run.cancelAndJoin()

        val call = heard.calls.single()
        assertEquals(ToolCallOutcome.Unknown, call.outcome)
        assertIs<CancellationException>(call.error)
        assertEquals(RunEnd.Cancelled, heard.ends.single())
    }

    @Test
    fun `a read cut off by the run timeout is heard as cancelled`() = runTest {
        val heard = Heard()
        assertFailsWith<KaitTimeoutException> { agent("look", heard).invoke("go") }

        val call = heard.calls.single()
        assertEquals(ToolCallOutcome.Cancelled, call.outcome)
        assertTrue(call.isError)
    }

    @Test
    fun `a listener that hangs or fails on a write that was cut off leaves the run's timeout as it is`() = runTest {
        val slow = object : Heard() {
            override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
                super.onToolCall(call, context)
                awaitCancellation()
            }
        }
        val broken = object : Heard() {
            override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
                super.onToolCall(call, context)
                throw IllegalStateException("sink down")
            }
        }
        for ((listener, bound) in listOf(slow to 15.seconds, broken to 5.seconds)) {
            val reported = mutableListOf<Throwable>()
            val began = currentTime
            assertFailsWith<KaitTimeoutException> { agent("book", listener) { reported += it }.invoke("go") }

            assertEquals(1, listener.calls.size)
            assertEquals(1, reported.size)
            assertEquals(bound.inWholeMilliseconds, currentTime - began)
            assertIs<KaitTimeoutException>(assertIs<RunEnd.Failed>(listener.ends.single()).error)
        }
    }

    @Test
    fun `a model or read cut off by its own cancelled work is heard as failed, since nobody cancelled the run`() = runTest {
        suspend fun cancelledWork(): Nothing {
            CompletableDeferred<Unit>().apply { cancel() }.await()
            error("The await of cancelled work returned.")
        }
        val models = mutableListOf<ModelCallRecord>()
        val heard = object : Heard() {
            override suspend fun onModelCall(call: ModelCallRecord, context: Unit) {
                models += call
            }
        }
        val asked = createAgent {
            model = FakeModel { cancelledWork() }
            middleware { use(listenerMiddleware(heard)) }
        }
        assertFailsWith<IllegalStateException> { asked.invoke("go") }
        assertIs<CancellationException>(models.single().error)

        val inside = agent("look", heard) { }
        assertFailsWith<KaitTimeoutException> { inside.invoke("go") }
        val cut = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("look", """{"id":"r-7"}"""), FakeStep.reply("done"))
            tools { readTool<Room>("look", "Looks at a room.") { "free" } }
            middleware {
                use(listenerMiddleware(heard))
                wrapToolCall { _, _ -> cancelledWork() }
            }
        }
        assertFailsWith<IllegalStateException> { cut.invoke("go") }
        assertEquals(listOf(ToolCallOutcome.Cancelled, ToolCallOutcome.Failed), heard.calls.map { it.outcome })
        assertTrue(heard.ends.all { it is RunEnd.Failed }, "${heard.ends}")
    }
}
