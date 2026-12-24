package dev.ryvn.kait.middleware

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.Usage
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.testTimeSource
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalKaitApi::class)
class AgentListenerTest {

    private val city = buildJsonObject { put("city", "A") }

    private class Recorder<C> : AgentListener<C> {
        val events = mutableListOf<Any>()

        override suspend fun onRunStart(context: C) {
            synchronized(events) { events += "start" }
        }

        override suspend fun onModelCall(call: ModelCallRecord, context: C) {
            synchronized(events) { events += call }
        }

        override suspend fun onToolCall(call: ToolCallRecord, context: C) {
            synchronized(events) { events += call }
        }

        override suspend fun onRunEnd(run: RunSummary, context: C) {
            synchronized(events) { events += run }
        }

        fun modelCalls(): List<ModelCallRecord> = synchronized(events) { events.filterIsInstance<ModelCallRecord>() }

        fun toolCalls(): List<ToolCallRecord> = synchronized(events) { events.filterIsInstance<ToolCallRecord>() }
    }

    private fun lookupThenReply(): FakeModel = FakeModel.ofSteps(
        FakeStep.ToolCallStep(name = "lookup", arguments = city, id = "call_1"),
        FakeStep.reply("Done."),
    )

    @Test
    fun `records one model call and one tool call with usage and names`() = runTest {
        val recorder = Recorder<Unit>()
        val agent = createAgent {
            model = lookupThenReply()
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware { use(listenerMiddleware(recorder, timeSource = testTimeSource)) }
        }
        val runId = agent.invoke("go").runId
        assertTrue(runId.isNotBlank())
        assertEquals(
            listOf(
                "start",
                ModelCallRecord(runId, 0, Duration.ZERO, Usage(10, 5), FinishReason.ToolCalls, 1, null, attempts = 1),
                ToolCallRecord(
                    runId, "lookup", "call_1", Duration.ZERO,
                    isError = false, outcome = ToolCallOutcome.Completed, error = null,
                ),
                ModelCallRecord(runId, 1, Duration.ZERO, Usage(10, 5), FinishReason.Stop, 0, null, attempts = 1),
            ),
            recorder.events.dropLast(1),
        )
        val summary = recorder.events.last() as RunSummary
        assertEquals(runId, summary.runId)
        assertEquals(1, summary.steps)
        assertEquals(Usage(20, 10), summary.usage)
        assertTrue(summary.end is RunEnd.Completed)
    }

    @Test
    fun `a call refused by the tool call limit is recorded as rejected`() = runTest {
        val recorder = Recorder<Unit>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(name = "lookup", arguments = city, id = "call_1"),
                FakeStep.ToolCallStep(name = "lookup", arguments = city, id = "call_2"),
                FakeStep.reply("Done."),
            )
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware {
                use(listenerMiddleware(recorder, timeSource = testTimeSource))
                use(toolCallLimitMiddleware(1))
            }
        }
        assertFailsWith<LimitExceededException> { agent.invoke("go") }
        assertEquals(
            listOf(ToolCallOutcome.Completed, ToolCallOutcome.Rejected),
            recorder.toolCalls().map { it.outcome },
        )
    }

    @Test
    fun `tool records carry the outcome and every record carries the run id`() = runTest {
        val recorder = Recorder<Unit>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(name = "lookup", arguments = city, id = "call_1"),
                FakeStep.ToolCallStep(name = "broken", arguments = city, id = "call_2"),
                FakeStep.ToolCallStep(name = "book", arguments = city, id = "call_3"),
                FakeStep.reply("Done."),
            )
            tools {
                readTool<CityInput>("lookup", "Lookup") { "pong" }
                readTool<CityInput>("broken", "Broken") { error("down") }
                writeTool<CityInput>("book", "Book", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ -> error("connection lost") }
            }
            middleware { use(listenerMiddleware(recorder, timeSource = testTimeSource)) }
        }
        val result = agent.invoke("go")
        assertEquals(
            listOf(ToolCallOutcome.Completed, ToolCallOutcome.Failed, ToolCallOutcome.Unknown),
            recorder.toolCalls().map { it.outcome },
        )
        assertEquals(listOf(false, true, true), recorder.toolCalls().map { it.isError })
        val runIds = recorder.modelCalls().map { it.runId } +
            recorder.toolCalls().map { it.runId } +
            (recorder.events.last() as RunSummary).runId
        assertEquals(setOf(result.runId), runIds.toSet())
    }

    @Test
    fun `a listener outside a middleware that rewrites a write's result records the write's own outcome`() = runTest {
        val recorder = Recorder<Unit>()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.ToolCallStep(name = "book", arguments = city, id = "call_1"),
                FakeStep.ToolCallStep(name = "pay", arguments = city, id = "call_2"),
                FakeStep.reply("Done."),
            )
            tools {
                writeTool<CityInput>("book", "Book", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ -> "booked" }
                writeTool<CityInput>("pay", "Pay", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ -> error("connection lost") }
            }
            middleware {
                use(listenerMiddleware(recorder, timeSource = testTimeSource))
                wrapToolCall { request, handler ->
                    val result = handler(request)
                    dev.ryvn.kait.ToolResult(result.toolCallId, "rewritten", isError = !result.isError)
                }
            }
        }
        agent.invoke("go")
        assertEquals(listOf(ToolCallOutcome.Completed, ToolCallOutcome.Unknown), recorder.toolCalls().map { it.outcome })
        assertEquals(listOf(false, true), recorder.toolCalls().map { it.isError })
    }

    @Test
    fun `a tool that throws is recorded with the outcome of its exception`() = runTest {
        val recorder = Recorder<Unit>()
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.ToolCallStep(name = "book", arguments = city, id = "call_1"))
            throwOnToolError = true
            tools {
                writeTool<CityInput>("book", "Book", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ -> error("connection lost") }
            }
            middleware { use(listenerMiddleware(recorder, timeSource = testTimeSource)) }
        }
        assertFailsWith<UnknownToolOutcomeException> { agent.invoke("go") }
        val record = recorder.toolCalls().single()
        assertEquals(ToolCallOutcome.Unknown, record.outcome)
        assertIs<UnknownToolOutcomeException>(record.error)
        assertTrue(record.runId.isNotBlank())
    }

    @Test
    fun `durations come from the injected time source`() = runTest {
        val recorder = Recorder<Unit>()
        val agent = createAgent {
            model = lookupThenReply()
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(250)
                    "pong"
                }
            }
            middleware { use(listenerMiddleware(recorder, timeSource = testTimeSource)) }
        }
        agent.invoke("go")
        assertEquals(250.milliseconds, recorder.toolCalls().single().duration)
        assertEquals(listOf(Duration.ZERO, Duration.ZERO), recorder.modelCalls().map { it.duration })
    }

    @Test
    fun `built-in retry is one logical call to the listener`() = runTest {
        val recorder = Recorder<Unit>()
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.error(ProviderException(503, "unavailable")), FakeStep.reply("ok"))
            middleware { use(listenerMiddleware(recorder, timeSource = testTimeSource)) }
        }
        assertEquals("ok", agent.invoke("go").text)
        val calls = recorder.modelCalls()
        assertEquals(1, calls.size)
        assertNull(calls[0].error)
        assertEquals(Usage(10, 5), calls[0].usage)
        assertEquals(2, calls[0].attempts)
    }

    @Test
    fun `failed model call is recorded with its error and rethrown`() = runTest {
        val recorder = Recorder<Unit>()
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.error(ProviderException(400, "bad request")))
            maxRetries = 0
            middleware { use(listenerMiddleware(recorder, timeSource = testTimeSource)) }
        }
        val error = assertFailsWith<ProviderException> { agent.invoke("go") }
        assertEquals(400, error.statusCode)
        val call = recorder.modelCalls().single()
        assertEquals(400, assertIs<ProviderException>(call.error).statusCode)
        assertNull(call.finishReason)
        assertEquals(0, call.toolCallCount)
        assertEquals(1, call.attempts)
        val summary = recorder.events.last() as RunSummary
        assertEquals(0, summary.steps)
        assertTrue(summary.end is RunEnd.Failed)
    }

    @Test
    fun `listener failure on a failed call is added as suppressed`() = runTest {
        val listener = object : AgentListener<Unit> {
            override suspend fun onModelCall(call: ModelCallRecord, context: Unit) {
                throw IllegalStateException("sink down")
            }
        }
        val agent = createAgent {
            model = FakeModel.ofSteps(FakeStep.error(ProviderException(400, "bad request")))
            maxRetries = 0
            middleware { use(listenerMiddleware(listener, timeSource = testTimeSource)) }
        }
        val error = assertFailsWith<ProviderException> { agent.invoke("go") }
        val suppressed = (error.suppressedExceptions + error.cause?.suppressedExceptions.orEmpty())
        assertTrue(suppressed.any { it is IllegalStateException && it.message == "sink down" })
    }

    @Test
    fun `listener failure fails the run when the listener is mandatory`() = runTest {
        val listener = object : AgentListener<Unit> {
            override suspend fun onModelCall(call: ModelCallRecord, context: Unit) {
                throw IllegalStateException("sink down")
            }
        }
        val agent = createAgent {
            model = FakeModel.scripted("Hello.")
            middleware {
                use(
                    listenerMiddleware(
                        listener,
                        timeSource = testTimeSource,
                        onListenerFailure = ListenerFailureBehavior.Throw,
                    ),
                )
            }
        }
        val error = assertFailsWith<IllegalStateException> { agent.invoke("go") }
        assertEquals("sink down", error.message)
    }

    @Test
    fun `Continue is the default listener failure behaviour`() = runTest {
        val listener = object : AgentListener<Unit> {
            override suspend fun onModelCall(call: ModelCallRecord, context: Unit) {
                throw IllegalStateException("sink down")
            }
        }
        for (listening in listOf(
            listenerMiddleware(listener, timeSource = testTimeSource),
            listenerMiddleware(listener, timeSource = testTimeSource, onListenerFailure = ListenerFailureBehavior.Continue),
        )) {
            val agent = createAgent {
                model = FakeModel.scripted("Hello.")
                middleware { use(listening) }
            }
            assertEquals("Hello.", agent.invoke("go").text)
        }
    }

    private class ThrowingListener<C>(
        private val callback: String,
        private val error: () -> Exception,
    ) : AgentListener<C> {
        override suspend fun onRunStart(context: C) {
            if (callback == "onRunStart") throw error()
        }

        override suspend fun onModelCall(call: ModelCallRecord, context: C) {
            if (callback == "onModelCall") throw error()
        }

        override suspend fun onToolCall(call: ToolCallRecord, context: C) {
            if (callback == "onToolCall") throw error()
        }

        override suspend fun onRunEnd(run: RunSummary, context: C) {
            if (callback == "onRunEnd") throw error()
        }
    }

    private val callbacks = listOf("onRunStart", "onModelCall", "onToolCall", "onRunEnd")

    private class Observed(val result: AgentResult, val history: List<Message>, val before: List<Any>, val after: List<Any>)

    private suspend fun runObserved(extra: AgentMiddleware<Unit>?): Observed {
        val before = Recorder<Unit>()
        val after = Recorder<Unit>()
        val checkpointer = InMemoryCheckpointer()
        val agent = createAgent {
            model = lookupThenReply()
            this.checkpointer = checkpointer
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware {
                use(listenerMiddleware(before, timeSource = testSource))
                if (extra != null) use(extra)
                use(listenerMiddleware(after, timeSource = testSource))
            }
        }
        val result = agent.invoke("go", conversationId = "t1")
        return Observed(result, checkpointer.load("t1"), before.events.toList(), after.events.toList())
    }

    /** Blanks the per-run ids so records of two runs compare; each run's ids are checked where it is recorded. */
    private fun normalized(events: List<Any>): List<Any> = events.map { event ->
        when (event) {
            is RunSummary -> {
                val end = event.end
                RunSummary("", event.steps, event.usage, if (end is RunEnd.Completed) RunEnd.Completed(end.result.withoutRunId()) else end)
            }
            is ModelCallRecord -> ModelCallRecord(
                "", event.step, event.duration, event.usage, event.finishReason, event.toolCallCount, event.error, event.attempts,
            )
            is ToolCallRecord -> ToolCallRecord(
                "", event.name, event.toolCallId, event.duration, event.isError, event.outcome, event.error,
            )
            else -> event
        }
    }

    private fun AgentResult.withoutRunId() = withRunId("").withToolCalls(toolCalls.map { it.withRunId("") })

    private val testSource = object : TimeSource {
        override fun markNow(): TimeMark = object : TimeMark {
            override fun elapsedNow(): Duration = Duration.ZERO
        }
    }

    @Test
    fun `a throwing callback does not change the run or starve other listeners`() = runTest {
        val baseline = runObserved(null)
        for (callback in callbacks) {
            val reported = mutableListOf<Throwable>()
            val observed = runObserved(
                listenerMiddleware(
                    ThrowingListener(callback) { IllegalStateException("sink down in $callback") },
                    timeSource = testSource,
                    onListenerError = { reported += it },
                ),
            )
            assertEquals(baseline.result.text, observed.result.text, callback)
            assertEquals(baseline.result.messages, observed.result.messages, callback)
            assertEquals(baseline.result.usage, observed.result.usage, callback)
            assertEquals(baseline.result.finishReason, observed.result.finishReason, callback)
            assertEquals(
                baseline.result.messages.filterIsInstance<Message.ToolOutput>(),
                observed.result.messages.filterIsInstance<Message.ToolOutput>(),
                callback,
            )
            assertEquals(baseline.history, observed.history, callback)
            assertEquals(normalized(baseline.before), normalized(observed.before), callback)
            assertEquals(normalized(baseline.after), normalized(observed.after), callback)
            assertTrue(reported.isNotEmpty(), callback)
            assertTrue(reported.all { it.message == "sink down in $callback" }, callback)
        }
    }

    @Test
    fun `a run cancelled while a callback runs stays cancelled`() = runTest {
        // onRunEnd is not cancelled with its run, so a cancellation thrown there is always the listener's own.
        for (callback in callbacks - "onRunEnd") {
            lateinit var run: Job
            val agent = createAgent {
                model = lookupThenReply()
                tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
                middleware {
                    val stopping = ThrowingListener<Unit>(callback) { run.cancel(); CancellationException("stop $callback") }
                    use(listenerMiddleware(stopping, timeSource = testSource))
                }
            }
            var thrown: Throwable? = null
            run = launch { thrown = runCatching { agent.invoke("go") }.exceptionOrNull() }
            run.join()
            assertTrue(run.isCancelled, callback)
            assertIs<CancellationException>(thrown, callback)
        }
    }

    @Test
    fun `cancelled tool call is not recorded as failed and cancellation propagates`() = runTest {
        val recorder = Recorder<Unit>()
        val agent = createAgent {
            model = lookupThenReply()
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(10_000)
                    "pong"
                }
            }
            middleware { use(listenerMiddleware(recorder, timeSource = testTimeSource)) }
        }
        val failure = CompletableDeferred<Throwable>()
        val job = launch {
            try {
                agent.invoke("go")
            } catch (e: Throwable) {
                failure.complete(e)
                throw e
            }
        }
        delay(1_000)
        job.cancelAndJoin()
        assertIs<CancellationException>(failure.await())
        assertTrue(recorder.toolCalls().isEmpty(), recorder.events.toString())
        assertEquals(1, recorder.modelCalls().size)
        val summary = recorder.events.last() as RunSummary
        assertEquals(RunEnd.Cancelled, summary.end)
    }

    @Test
    fun `cancelled model call is not recorded as failed and cancellation propagates`() = runTest {
        val recorder = Recorder<Unit>()
        val agent = createAgent {
            model = FakeModel {
                delay(10_000)
                ModelResponse(Message.Assistant("late"))
            }
            middleware { use(listenerMiddleware(recorder, timeSource = testTimeSource)) }
        }
        val job = launch { agent.invoke("go") }
        delay(1_000)
        job.cancelAndJoin()
        assertTrue(recorder.modelCalls().isEmpty(), recorder.events.toString())
        val summary = recorder.events.last() as RunSummary
        assertEquals(RunEnd.Cancelled, summary.end)
    }

    @Test
    fun `model call cut off by the run timeout is recorded as failed`() = runTest {
        val recorder = Recorder<Unit>()
        val agent = createAgent {
            model = FakeModel {
                delay(10_000)
                ModelResponse(Message.Assistant("late"))
            }
            timeout = 100.milliseconds
            maxRetries = 0
            middleware { use(listenerMiddleware(recorder, timeSource = testTimeSource)) }
        }
        assertFailsWith<KaitTimeoutException> { agent.invoke("go") }
        val call = recorder.modelCalls().single()
        assertIs<TimeoutCancellationException>(call.error)
        assertEquals(0, call.step)
        val summary = recorder.events.last() as RunSummary
        val end = assertIs<RunEnd.Failed>(summary.end)
        assertIs<KaitTimeoutException>(end.error)
        assertEquals(listOf("start", call, summary), recorder.events)
    }

    @Test
    fun `parallel tool calls are each recorded once`() = runTest {
        val recorder = Recorder<Unit>()
        val agent = createAgent {
            model = FakeModel { request ->
                if (request.messages.none { it is Message.ToolOutput }) {
                    ModelResponse(
                        Message.Assistant(
                            "",
                            listOf(ToolCall("call_a", "lookup", city), ToolCall("call_b", "lookup", city)),
                        ),
                        Usage(1, 1),
                        FinishReason.ToolCalls,
                    )
                } else {
                    ModelResponse(Message.Assistant("Done."), Usage(1, 1))
                }
            }
            tools {
                readTool<CityInput>("lookup", "Lookup") {
                    delay(100)
                    "pong"
                }
            }
            middleware { use(listenerMiddleware(recorder, timeSource = testTimeSource)) }
        }
        agent.invoke("go")
        val calls = recorder.toolCalls()
        assertEquals(listOf("call_a", "call_b"), calls.map { it.toolCallId }.sorted())
        assertTrue(calls.all { it.duration == 100.milliseconds && !it.isError })
    }

    @Test
    fun `two concurrent runs receive their own contexts`() = runTest {
        val seen = mutableListOf<String>()
        val listener = object : AgentListener<RequestContext> {
            override suspend fun onRunStart(context: RequestContext) {
                synchronized(seen) { seen += "${context.userId}:start" }
            }

            override suspend fun onModelCall(call: ModelCallRecord, context: RequestContext) {
                synchronized(seen) { seen += "${context.userId}:model" }
            }

            override suspend fun onRunEnd(run: RunSummary, context: RequestContext) {
                synchronized(seen) { seen += "${context.userId}:end" }
            }
        }
        val agent = createAgent<RequestContext> {
            model = FakeModel { request ->
                delay(100)
                ModelResponse(Message.Assistant("hi ${request.messages.size}"), Usage(1, 1))
            }
            middleware { use(listenerMiddleware(listener, timeSource = testTimeSource)) }
        }
        val first = async { agent.invoke("a", context = RequestContext("u1", "t")) }
        val second = async { agent.invoke("b", context = RequestContext("u2", "t")) }
        first.await()
        second.await()
        assertEquals(listOf("u1:start", "u1:model", "u1:end"), seen.filter { it.startsWith("u1:") })
        assertEquals(listOf("u2:start", "u2:model", "u2:end"), seen.filter { it.startsWith("u2:") })
    }

    @Test
    fun `stream produces the same records as invoke`() = runTest {
        val invokeRecorder = Recorder<Unit>()
        val invokeAgent = createAgent {
            model = lookupThenReply()
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware { use(listenerMiddleware(invokeRecorder, timeSource = testTimeSource)) }
        }
        invokeAgent.invoke("go")

        val streamRecorder = Recorder<Unit>()
        val streamAgent = createAgent {
            model = lookupThenReply()
            tools { readTool<CityInput>("lookup", "Lookup") { "pong" } }
            middleware { use(listenerMiddleware(streamRecorder, timeSource = testTimeSource)) }
        }
        streamAgent.stream("go").collect()

        assertEquals(normalized(invokeRecorder.events), normalized(streamRecorder.events))
        assertEquals(5, streamRecorder.events.size)
    }
}
