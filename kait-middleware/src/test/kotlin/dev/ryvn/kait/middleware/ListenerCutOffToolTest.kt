@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitException
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.RunLeases
import dev.ryvn.kait.RunRecords
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.runScope
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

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

    /** What a listener outside [inner] and the stream say of a write that runs [book]. */
    private suspend fun told(book: suspend () -> String, inner: suspend (suspend () -> ToolResult) -> ToolResult): List<ToolCallOutcome> {
        val heard = Heard()
        val events = mutableListOf<AgentEvent>()
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("book", """{"id":"r-7"}"""), FakeStep.reply("done"))
            maxRetries = 0
            throwOnToolError = true
            tools {
                writeTool<Room>("book", "Books a room.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { room, _ -> "book:${room.id}" }) { _, _, _ ->
                    book()
                }
            }
            middleware {
                use(listenerMiddleware(heard))
                wrapToolCall { request, handler -> inner { handler(request) } }
            }
        }
        assertTrue(runCatching { agent.stream("go").collect { events += it } }.isFailure)
        return listOf(heard.calls.single().outcome, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome)
    }

    @Test
    fun `a listener outside a middleware that throws once a write ran is told what the stream says`() = runTest {
        val booked: suspend () -> String = { "booked" }
        val completed = listOf(ToolCallOutcome.Completed, ToolCallOutcome.Completed)
        assertEquals(completed, told(booked) { write -> write(); error("the audit log is full") })
        assertEquals(completed, told(booked) { write -> withTimeout(1.seconds) { write().also { delay(2.seconds) } } })
        assertEquals(completed, told(booked) { write -> write(); throw LimitExceededException("too many calls") })

        val unknown = listOf(ToolCallOutcome.Unknown, ToolCallOutcome.Unknown)
        assertEquals(unknown, told({ delay(2.seconds); "booked" }) { write -> withTimeout(1.seconds) { write() } })
        assertEquals(unknown, told({ throw IOException("reset") }) { write -> runCatching { write() }.getOrElse { throw IllegalStateException("no room", it) } })

        val failed = listOf(ToolCallOutcome.Failed, ToolCallOutcome.Failed)
        assertEquals(failed, told({ throw ToolException("book", "The hotel is full.") }) { write -> runCatching { write() }.getOrElse { throw IllegalStateException("no room", it) } })
        assertEquals(failed, told(booked) { error("the audit log is full") })
    }

    /**
     * [kept], in which recording the end of a write, or of its [step] when set, does what [end] does first, and recording
     * the start of a step does [started] after it.
     */
    private class EndingStore(
        private val kept: InMemoryExecutionStore,
        private val step: Boolean,
        private val started: suspend () -> Unit = {},
        private val end: suspend () -> Unit,
    ) : ExecutionStore by kept, RunLeases, RunRecords {
        override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long =
            kept.startStep(runId, step, intent, expectedVersion).also { started() }

        override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long {
            if (this.step) end()
            return kept.completeStep(runId, step, result, expectedVersion)
        }

        override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
            if (!step && event.getValue("data").jsonObject["from"]?.jsonPrimitive?.content == "Executing") end()
            kept.appendRunEvent(runId, eventId, event)
        }

        override suspend fun <T> withRunLease(runId: String, block: suspend () -> T): T = kept.withRunLease(runId, block)

        override suspend fun checkRunLease(runId: String) = kept.checkRunLease(runId)

        override suspend fun runRecord(runId: String): JsonObject = kept.runRecord(runId)
    }

    /** What a listener is told of the write of a turn over a store where its end, or its [step]'s, does [end] first. */
    private suspend fun toldOfTurn(step: Boolean, inner: suspend () -> Unit = {}, end: suspend () -> Unit): ToolCallRecord {
        val heard = Heard()
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("book", """{"id":"r-7"}"""), FakeStep.reply("done"))
            maxRetries = 0
            timeout = 500.milliseconds
            executionStore = EndingStore(InMemoryExecutionStore(), step, end = end)
            tools {
                writeTool<Room>("book", "Books a room.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { room, _ -> "book:${room.id}" }) { _, _, _ ->
                    "booked"
                }
            }
            middleware {
                use(listenerMiddleware(heard))
                wrapToolCall { request, handler -> handler(request).also { inner() } }
            }
        }
        runCatching { agent.start("go", "r1", owner = null) }
        return heard.calls.single()
    }

    @Test
    fun `a listener is told that a write is unknown when its step does not hold its end`() = runTest {
        val cut = toldOfTurn(step = true) { delay(1.hours) }
        assertEquals(ToolCallOutcome.Unknown, cut.outcome)
        assertTrue(cut.isError)
        assertIs<TimeoutCancellationException>(cut.error)

        assertEquals(ToolCallOutcome.Unknown, toldOfTurn(step = true) { throw IOException("reset") }.outcome)
        assertEquals(ToolCallOutcome.Unknown, toldOfTurn(step = true, inner = { error("the audit log is full") }) { throw IOException("reset") }.outcome)
    }

    @Test
    fun `a listener is told that a port write is unknown when the record loses its end, although a middleware threw after it`() = runTest {
        for (throws in listOf(false, true)) {
            val heard = Heard()
            val kept = InMemoryExecutionStore()
            val store = EndingStore(kept, step = false) { throw IOException("reset") }
            val agent = createAgent {
                model = FakeModel.ofSteps(FakeStep.reply("done"))
                tools {
                    writeTool<Room>("book", "Books a room.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { room, _ -> "book:${room.id}" }) { _, _, _ ->
                        "booked"
                    }
                }
                middleware {
                    use(listenerMiddleware(heard))
                    wrapToolCall { request, handler -> handler(request).also { if (throws) error("the audit log is full") } }
                }
            }
            val ended = runCatching {
                agent.runScope(store, "r1") {
                    durableStep("open", 1, boundTo = "r-7") { "opened" }
                    tools.call(ToolCall("c1", "book", buildJsonObject { put("id", "r-7") }), 0, 0)
                }
            }
            assertTrue(ended.isFailure, "throws: $throws")
            assertEquals(ToolCallOutcome.Unknown, heard.calls.single().outcome, "throws: $throws")
            assertEquals(1, kept.runRecord("r1").getValue("summary").jsonObject.getValue("uncertain").jsonArray.size, "throws: $throws")
        }
    }

    @Test
    fun `a listener is told how a write ended when only the run's record does not take the end`() = runTest {
        for (end in listOf(suspend { delay(1.hours) }, suspend { throw IOException("reset") })) {
            val told = toldOfTurn(step = false, end = end)
            assertEquals(ToolCallOutcome.Completed to true, told.outcome to told.isError)
            assertNotNull(told.error)
        }
    }

    @Test
    fun `a listener inside a middleware that calls its handler twice is told once, with the time of the call that ran`() = runTest {
        val heard = Heard()
        val clock = TestTimeSource()
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("look", """{"id":"r-7"}"""), FakeStep.reply("done"))
            tools {
                readTool<Room>("look", "Looks at a room.") {
                    clock += 3.seconds
                    "free"
                }
            }
            middleware {
                wrapToolCall { request, handler ->
                    handler(request)
                    handler(request)
                }
                use(listenerMiddleware(heard, timeSource = clock))
            }
        }

        val events = mutableListOf<AgentEvent>()
        runCatching { agent.stream("go").collect { events += it } }

        val told = heard.calls.single()
        assertEquals(events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome, told.outcome)
        assertEquals(ToolCallOutcome.Failed to 3.seconds, told.outcome to told.duration)
        assertEquals("KAIT-E120", assertIs<KaitException>(told.error).code)
    }

    /**
     * What a listener outside [inner] and the run's record say of a call of [tool], in a turn or, when [approved], after
     * a person's approval, whose step's start is recorded before the store does [lost].
     */
    private suspend fun toldOfStart(
        tool: String,
        approved: Boolean,
        inner: suspend (suspend () -> ToolResult) -> ToolResult,
        lost: suspend () -> Unit,
    ): List<String> {
        val heard = Heard()
        val kept = InMemoryExecutionStore()
        val store = EndingStore(kept, step = false, started = lost) {}
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall(tool, """{"id":"r-7"}"""), FakeStep.reply("done"))
            maxRetries = 0
            executionStore = store
            tools {
                writeTool<Room>("book", "Books a room.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { room, _ -> "book:${room.id}" }) { _, _, _ ->
                    error("The handler ran.")
                }
                readTool<Room>("look", "Looks at a room.") { error("The handler ran.") }
            }
            middleware {
                use(listenerMiddleware(heard))
                wrapToolCall { request, handler -> inner { handler(request) } }
            }
        }
        val until = Instant.now().plusSeconds(3600)
        suspend fun afterApproval() = agent.runScope(store, "r1") {
            callAfterApproval("call", 1, tool, buildJsonObject { put("id", "r-7") }, "ana", "acme", "v1", until)
        }
        val ended = if (approved) {
            val waiting = assertIs<ApprovalCall.Waiting>(afterApproval()).approval
            kept.decideApproval("r1", waiting.approvalId, approved = true, decidedBy = "bob")
            runCatching { afterApproval() }
        } else {
            runCatching { agent.start("go", "r1", owner = null) }
        }
        assertTrue(ended.isFailure, "$ended")
        assertIs<StepRecord.Started>(kept.loadRun("r1")!!.steps.single())
        val moved = kept.runRecord("r1").getValue("events").jsonArray.last { it.jsonObject["kind"]?.jsonPrimitive?.content == "tool.moved" }
        return listOf(heard.calls.single().outcome.name, moved.jsonObject.getValue("outcome").jsonPrimitive.content)
    }

    /** [toldOfStart] for each way the answer of the start is lost, with and without a middleware that throws its own exception. */
    private suspend fun toldOfLostStarts(tool: String, approved: Boolean): Map<String, List<String>> {
        val passes: suspend (suspend () -> ToolResult) -> ToolResult = { call -> call() }
        val rethrows: suspend (suspend () -> ToolResult) -> ToolResult = { call -> runCatching { call() }.getOrElse { throw IllegalStateException("no room", it) } }
        val cuts: suspend (suspend () -> ToolResult) -> ToolResult = { call -> withTimeout(1.seconds) { call() } }
        val reset = suspend { throw IOException("reset") }
        return mapOf(
            "lost" to toldOfStart(tool, approved, passes, reset),
            "lost and rethrown" to toldOfStart(tool, approved, rethrows, reset),
            "lease over" to toldOfStart(tool, approved, passes) { throw ExecutionConflictException("r1", ExecutionConflictReason.StepOutcomeUnknown) },
            "cut off" to toldOfStart(tool, approved, cuts) { delay(1.hours) },
        )
    }

    @Test
    fun `a listener is told that a write is unknown when its start may be recorded`() = runTest {
        val told = toldOfLostStarts("book", approved = false)
        assertEquals(told.mapValues { listOf("Unknown", "Unknown") }, told)
    }

    @Test
    fun `a listener is told that an approved call is unknown when its start may be recorded`() = runTest {
        for (tool in listOf("book", "look")) {
            val told = toldOfLostStarts(tool, approved = true)
            assertEquals(told.mapValues { listOf("Unknown", "Unknown") }, told, tool)
        }
    }

    @Test
    fun `a listener is told how a write ended when the end is recorded after the run's limit`() = runTest {
        for (step in listOf(false, true)) {
            val recorded = toldOfTurn(step) { delay(1.seconds) }
            assertEquals(ToolCallOutcome.Completed, recorded.outcome, "step: $step")
            assertEquals(null, recorded.error)
        }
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
    fun `a listener that hangs or fails on a call that was cut off leaves the run's timeout as it is`() = runTest {
        class Slow : Heard() {
            override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
                super.onToolCall(call, context)
                awaitCancellation()
            }
        }
        class Broken : Heard() {
            override suspend fun onToolCall(call: ToolCallRecord, context: Unit) {
                super.onToolCall(call, context)
                throw IllegalStateException("sink down")
            }
        }
        for (tool in listOf("book", "look")) for ((listener, bound) in listOf(Slow() to 15.seconds, Broken() to 5.seconds)) {
            val reported = mutableListOf<Throwable>()
            val began = currentTime
            assertFailsWith<KaitTimeoutException> { agent(tool, listener) { reported += it }.invoke("go") }

            assertEquals(1, listener.calls.size)
            assertEquals(1, reported.size)
            assertEquals(bound.inWholeMilliseconds, currentTime - began)
            assertIs<KaitTimeoutException>(assertIs<RunEnd.Failed>(listener.ends.single()).error)
        }
    }

    @Test
    fun `a listener is told of a call that the middleware around it ended while the call still ran`() = runTest {
        for ((tool, outcome) in listOf("book" to ToolCallOutcome.Unknown, "look" to ToolCallOutcome.Completed)) {
            val heard = Heard()
            val running = CompletableDeferred<Unit>()
            val agent = createAgent {
                model = FakeModel.ofSteps(FakeStep.toolCall(tool, """{"id":"r-7"}"""), FakeStep.reply("done"))
                tools {
                    writeTool<Room>("book", "Books a room.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { room, _ -> "book:${room.id}" }) { _, _, _ ->
                        running.complete(Unit)
                        awaitCancellation()
                    }
                    readTool<Room>("look", "Looks at a room.") {
                        running.complete(Unit)
                        awaitCancellation()
                    }
                }
                middleware {
                    wrapToolCall { request, handler ->
                        backgroundScope.launch { handler(request) }
                        running.await()
                        ToolResult(request.call.id, "answered meanwhile")
                    }
                    use(listenerMiddleware(heard))
                }
            }

            agent.invoke("go")

            assertEquals(listOf(outcome), heard.calls.map { it.outcome }, tool)
        }
    }

    @Test
    fun `a listener that may fail the run and throws keeps no other listener from being told`() = runTest {
        for (tool in listOf("book", "look")) {
            val told = List(3) { Heard() }
            val throws = object : AgentListener<Unit> {
                override suspend fun onToolCall(call: ToolCallRecord, context: Unit) = throw IllegalStateException("sink down")
            }
            val agent = createAgent {
                model = FakeModel.ofSteps(FakeStep.toolCall(tool, """{"id":"r-7"}"""), FakeStep.reply("done"))
                tools {
                    writeTool<Room>("book", "Books a room.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { room, _ -> "book:${room.id}" }) { _, _, _ -> "booked" }
                    readTool<Room>("look", "Looks at a room.") { "free" }
                }
                middleware {
                    use(listenerMiddleware(told[0]))
                    use(listenerMiddleware(throws, ListenerFailureBehavior.Throw))
                    use(listenerMiddleware(told[1]))
                    use(listenerMiddleware(told[2]))
                }
            }

            assertEquals("sink down", assertFailsWith<IllegalStateException>(tool) { agent.invoke("go") }.message)

            assertEquals(List(3) { listOf(ToolCallOutcome.Completed to false) }, told.map { heard -> heard.calls.map { it.outcome to it.isError } }, tool)
        }
    }

    @Test
    fun `a listener under a runtime that hands no settlement over tells what it sees itself`() = runTest {
        val tools = ToolsBuilder<Unit>().apply {
            writeTool<Room>("book", "Books a room.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { room, _ -> "book:${room.id}" }) { _, _, _ -> "booked" }
            readTool<Room>("look", "Looks at a room.") { "free" }
        }.build()
        suspend fun toldAlone(tool: String, end: suspend () -> ToolResult): List<ToolCallOutcome> {
            val heard = Heard()
            val request = ToolCallRequest(ToolCall("c1", tool, buildJsonObject { put("id", "r-7") }), tools.single { it.name == tool })
            runCatching { listenerMiddleware(heard).wrapToolCall(request, Unit) { end() } }
            return heard.calls.map { it.outcome }
        }
        for (tool in listOf("book", "look")) {
            assertEquals(listOf(ToolCallOutcome.Completed), toldAlone(tool) { ToolResult("c1", "done") }, tool)
            assertEquals(listOf(ToolCallOutcome.Rejected), toldAlone(tool) { throw LimitExceededException("too many calls") }, tool)
            assertEquals(listOf(ToolCallOutcome.Failed), toldAlone(tool) { throw ToolException(tool, "The hotel is full.") }, tool)
        }
        assertEquals(listOf(ToolCallOutcome.Unknown), toldAlone("book") { withTimeout(1.seconds) { awaitCancellation() } })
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
