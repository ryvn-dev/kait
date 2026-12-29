@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.otel

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.AgentState
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ModelTurn
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RunEnd
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.middleware.AgentListener
import dev.ryvn.kait.middleware.ModelCallRecord
import dev.ryvn.kait.middleware.RunSummary
import dev.ryvn.kait.middleware.ToolCallRecord
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.providerFailure
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.stream
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SpanExporter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.Continuation
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal const val RUN_SPAN = "invoke_agent booking-agent"

@Serializable
internal data class Booking(val hotel: String)

internal fun bookingCall(hotel: String = "hotel-1", id: String? = null): FakeStep =
    FakeStep.ToolCallStep(id = id, name = "create_booking", arguments = buildJsonObject { put("hotel", hotel) })

class OpenTelemetryListenerTest {
    private val recorder = SpanRecorder()

    private fun listening(tracer: Tracer = recorder.tracer, model: String? = null): AgentMiddleware<Unit> =
        listenerMiddleware(openTelemetryListener(tracer, "openai", "booking-agent", model))

    private fun agent(
        model: ChatModel,
        vararg use: AgentMiddleware<Unit> = arrayOf(listening()),
        allow: ToolDecision = ToolDecision.Allow,
        book: suspend (String) -> String = { "booked $it" },
    ): SimpleAgent = createAgent {
        this.model = model
        checkpointer = InMemoryCheckpointer()
        tools {
            writeTool<Booking>(
                "create_booking",
                "Book a hotel",
                allow = { _, _ -> allow },
                idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
            ) { booking, _, _ -> book(booking.hotel) }
        }
        middleware { use.forEach { use(it) } }
    }

    private fun parentIds(spans: List<SpanData>): Set<String> = spans.map { it.parentSpanId }.toSet()

    @Test
    fun `a run with a retried model call and a tool is one root with one span per call`() = runTest {
        val model = FakeModel.ofSteps(FakeStep.error(ProviderException(503, "busy")), bookingCall(), FakeStep.reply("done"))

        agent(model).invoke("Book it")

        val root = recorder.named(RUN_SPAN).single()
        assertEquals(SpanKind.INTERNAL, root.kind)
        assertFalse(root.parentSpanContext.isValid)
        assertEquals(
            mapOf<String, Any>(
                "gen_ai.operation.name" to "invoke_agent",
                "gen_ai.agent.name" to "booking-agent",
                "gen_ai.usage.input_tokens" to 20L,
                "gen_ai.usage.output_tokens" to 10L,
            ),
            root.attributeMap,
        )

        val chats = recorder.named("chat")
        assertEquals(setOf(SpanKind.CLIENT), chats.map { it.kind }.toSet())
        assertEquals(
            listOf(2L to "tool_calls", 1L to "stop").map { (attempts, finishReason) ->
                mapOf<String, Any>(
                    "gen_ai.operation.name" to "chat",
                    "gen_ai.provider.name" to "openai",
                    "gen_ai.response.finish_reasons" to listOf(finishReason),
                    "gen_ai.usage.input_tokens" to 10L,
                    "gen_ai.usage.output_tokens" to 5L,
                    "kait.provider.attempts" to attempts,
                )
            },
            chats.map { it.attributeMap },
        )

        val tool = recorder.named("execute_tool create_booking").single()
        assertEquals(SpanKind.INTERNAL, tool.kind)
        assertEquals(
            mapOf<String, Any>(
                "gen_ai.operation.name" to "execute_tool",
                "gen_ai.agent.name" to "booking-agent",
                "gen_ai.tool.name" to "create_booking",
                "kait.tool.outcome" to "Completed",
            ),
            tool.attributeMap,
        )

        assertEquals(4, recorder.spans.size)
        assertEquals(setOf(root.spanId), parentIds(chats + tool))
        assertEquals(setOf(root.traceId), recorder.spans.map { it.traceId }.toSet())
        assertEquals(setOf(StatusCode.UNSET), recorder.spans.map { it.status.statusCode }.toSet())
        assertEquals(0, recorder.openSpans)
    }

    @Test
    fun `usage the provider did not report is left out`() = runTest {
        agent(FakeModel { ModelResponse(Message.Assistant("hi")) }).invoke("Hello")

        for (span in listOf("chat", RUN_SPAN)) {
            val attributes = recorder.named(span).single().attributeMap
            assertTrue(attributes.keys.none { it.startsWith("gen_ai.usage") }, attributes.toString())
        }
    }

    @Test
    fun `the model the application names is on every chat span and on no other`() = runTest {
        val model = "accounts/acme/models/llama-3.1:70b"
        agent(FakeModel.ofSteps(bookingCall(), FakeStep.reply("done")), listening(model = model)).invoke("Book it")

        assertEquals(2, recorder.named("chat $model").size)
        val named = recorder.spans.filter { "gen_ai.request.model" in it.attributeMap }
        assertEquals(listOf("chat $model", "chat $model"), named.map { it.name })
        assertEquals(setOf<Any?>(model), named.map { it.attributeMap["gen_ai.request.model"] }.toSet())
    }

    @Test
    fun `a chat span says why the reply ended and leaves out a reason Kait does not know`() = runTest {
        val expected = mapOf(
            FinishReason.Stop to listOf("stop"),
            FinishReason.Length to listOf("length"),
            FinishReason.ContentFilter to listOf("content_filter"),
            FinishReason.Unknown to null,
        )
        for ((reason, exported) in expected) {
            recorder.reset()
            agent(FakeModel { ModelResponse(Message.Assistant("hi"), finishReason = reason) }).invoke("Hello")
            assertEquals(exported, recorder.named("chat").single().attributeMap["gen_ai.response.finish_reasons"], "$reason")
        }
    }

    @Test
    fun `a run that fails keeps the usage of the calls it made`() = runTest {
        val model = FakeModel.ofSteps(bookingCall(), FakeStep.error(ProviderException(400, "bad request")))
        assertFailsWith<ProviderException> { agent(model).invoke("Book it") }

        val root = recorder.named(RUN_SPAN).single()
        assertEquals(StatusCode.ERROR, root.status.statusCode)
        assertEquals(10L, root.attributeMap["gen_ai.usage.input_tokens"])
        assertEquals(5L, root.attributeMap["gen_ai.usage.output_tokens"])
    }

    @Test
    fun `the run joins the trace that is current where the agent is called`() {
        val request = recorder.tracer.spanBuilder("GET /booking").startSpan()
        request.makeCurrent().use { runBlocking { agent(FakeModel.scripted("hi")).invoke("Hello") } }
        request.end()

        assertEquals(request.spanContext.spanId, recorder.named(RUN_SPAN).single().parentSpanId)
        assertEquals(setOf(request.spanContext.traceId), recorder.spans.map { it.traceId }.toSet())
    }

    private class FixedDurations(private val duration: Duration) : TimeSource {
        override fun markNow(): TimeMark = object : TimeMark {
            override fun elapsedNow(): Duration = duration
        }
    }

    @Test
    fun `a call's span stays inside its run's span whatever duration was measured`() = runTest {
        for (measured in listOf(5.hours, (-5).hours)) {
            recorder.reset()
            val listener = listenerMiddleware<Unit>(
                openTelemetryListener(recorder.tracer, "openai", "booking-agent"), timeSource = FixedDurations(measured),
            )
            agent(FakeModel.scripted("hi"), listener).invoke("Hello")

            val root = recorder.named(RUN_SPAN).single()
            val chat = recorder.named("chat").single()
            assertTrue(chat.startEpochNanos >= root.startEpochNanos, "$measured")
            assertTrue(chat.endEpochNanos in chat.startEpochNanos..root.endEpochNanos, "$measured")
        }
    }

    @Test
    fun `a failure is an error with its Kait code and no text`() = runTest {
        assertFailsWith<ProviderException> { agent(FakeModel.ofSteps(FakeStep.error(ProviderException(400, "bad request")))).invoke("Hello") }

        assertEquals(setOf(RUN_SPAN, "chat"), recorder.spans.map { it.name }.toSet())
        for (span in recorder.spans) {
            assertEquals(StatusCode.ERROR, span.status.statusCode, span.name)
            assertEquals("", span.status.description, span.name)
            assertEquals("KAIT-E301", span.attributeMap["error.type"], span.name)
            assertEquals(emptyList(), span.events, span.name)
        }
    }

    @Test
    fun `a tool call that ends in an error result is an error named after its outcome`() = runTest {
        val model = FakeModel.ofSteps(bookingCall(), FakeStep.reply("sorry"))
        agent(model, book = { throw IllegalStateException("connection lost") }).invoke("Book it")

        val tool = recorder.named("execute_tool create_booking").single()
        assertEquals(StatusCode.ERROR, tool.status.statusCode)
        assertEquals("Unknown", tool.attributeMap["error.type"])
        assertEquals("Unknown", tool.attributeMap["kait.tool.outcome"])
        assertEquals(StatusCode.UNSET, recorder.named(RUN_SPAN).single().status.statusCode)
    }

    @Test
    fun `a call refused before it runs has no span`() = runTest {
        val unknown = FakeStep.toolCall("alice_smith_passport")
        val model = FakeModel.ofSteps(bookingCall(), unknown, FakeStep.reply("sorry"))
        agent(model, allow = ToolDecision.Deny("ask first")).invoke("Book it")

        assertEquals(listOf("chat", "chat", "chat", RUN_SPAN), recorder.spans.map { it.name })
    }

    /** The only attributes a span may carry: names from this list, the model the application named, counts, outcomes and codes. */
    private val allowedAttributes = setOf(
        "gen_ai.operation.name", "gen_ai.agent.name", "gen_ai.provider.name", "gen_ai.tool.name",
        "gen_ai.request.model", "gen_ai.response.finish_reasons",
        "gen_ai.usage.input_tokens", "gen_ai.usage.output_tokens",
        "kait.provider.attempts", "kait.tool.outcome", "kait.segment.incomplete", "error.type",
    )

    private fun everythingExported(): String = recorder.spans.joinToString("\n") { span ->
        listOf(span.name, span.status, span.attributes, span.events, span.links, span.spanContext.traceState).joinToString(" ")
    }

    @Test
    fun `no text or id of a run reaches a span`() = runTest {
        val canary = "CANARY"
        fun model(vararg last: FakeStep) = FakeModel.ofSteps(
            bookingCall("$canary-argument", id = "$canary-call"),
            FakeStep.ToolCallStep(id = "$canary-call-2", name = "$canary-unknown-tool", text = "$canary-thinking"),
            *last,
        )
        val rejected = object : AgentMiddleware<Unit> {
            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: Unit,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult = throw KaitConfigurationException("$canary code", "$canary-middleware")
        }
        val runs = listOf(
            agent(model(FakeStep.reply("$canary-reply")), listening(model = "acme/chat-1"), book = { "$canary-result" }),
            agent(model(FakeStep.error(providerFailure(400, "$canary-provider", null, requestId = "$canary-request"))), book = { throw IllegalStateException("$canary-tool") }),
            agent(model(FakeStep.reply("$canary-reply")), listening(), rejected),
        )
        for (run in runs) {
            runCatching { run.stream("$canary-message", Unit, runId = "$canary-run", conversationId = "$canary-conversation").toList() }
        }

        assertEquals(3, recorder.named(RUN_SPAN).size)
        assertEquals(3, recorder.named("execute_tool create_booking").size)
        assertFalse(everythingExported().contains(canary), everythingExported())
        assertEquals(emptySet(), recorder.spans.flatMap { it.attributeMap.keys }.toSet() - allowedAttributes)
        assertEquals(emptyList(), recorder.spans.flatMap { it.events })
        assertEquals(0, recorder.openSpans)
    }

    @Test
    fun `a tool name that is not a plain name is left off its span`() = runTest {
        val tool = ToolsBuilder<Unit>().apply { readTool("search", "Find hotels") { "hotel-1" } }.build().single()
        val request = ToolCallRequest(ToolCall("c1", "book for alice@example.com", buildJsonObject { }), tool)

        listening().wrapToolCall(request, Unit) { ToolResult("c1", "ok") }

        val span = recorder.spans.single()
        assertEquals("execute_tool", span.name)
        assertEquals(setOf("gen_ai.operation.name", "gen_ai.agent.name", "kait.tool.outcome"), span.attributeMap.keys)
    }

    @Test
    fun `provider and agentName must be fixed plain names`() {
        for (name in listOf("", " ", "open ai", "caf\u00e9", "a/b", "a\n", "x".repeat(129))) {
            assertTrue(assertFailsWith<IllegalArgumentException> { openTelemetryListener(recorder.tracer, name, "a") }.message!!.startsWith("provider "))
            assertTrue(assertFailsWith<IllegalArgumentException> { openTelemetryListener(recorder.tracer, "a", name) }.message!!.startsWith("agentName "))
        }
        openTelemetryListener(recorder.tracer, "azure.ai.openai", "x".repeat(128))
    }

    @Test
    fun `a model name is short and has no control characters`() {
        for (name in listOf("", " ", "a\nb", "a\u0000", "a\u007f", "a\u0085", "x".repeat(201))) {
            val error = assertFailsWith<IllegalArgumentException> { openTelemetryListener(recorder.tracer, "openai", "a", model = name) }
            assertTrue(error.message!!.startsWith("model "), error.message)
        }
        for (name in listOf("gpt-4.1", "ft:gpt-4.1:acme::9x", "meta-llama/Llama-3.1-70B", "x".repeat(200))) {
            openTelemetryListener(recorder.tracer, "openai", "a", model = name)
        }
    }

    private class BareRun(runId: String) : KaitRun(runId) {
        override suspend fun callModel(request: ModelRequest): ModelResponse = error("unused")
        override fun providerAttemptCount(): Int = 0
    }

    private val completed = RunEnd.Completed(AgentResult("", emptyList(), Usage(), FinishReason.Stop))

    @Test
    fun `two runs with one id each end their own span once when the end races the job`() = runBlocking {
        val ends = AtomicInteger()
        val middleware = listening(recorder.tracer.changingSpans { _, span -> EndObservedSpan(span) { ends.incrementAndGet() } })
        val state = AgentState(emptyList())
        repeat(500) { round ->
            recorder.reset()
            ends.set(0)
            val runs = List(2) { BareRun("same-id") }
            // A job counts as complete before its handlers ran, so wait for one registered after the listener's.
            val handled = CountDownLatch(2)
            coroutineScope {
                for (run in runs) {
                    val started = CompletableDeferred<Unit>()
                    launch(Dispatchers.Default + run) {
                        middleware.beforeAgent(state, Unit)
                        currentCoroutineContext().job.invokeOnCompletion { handled.countDown() }
                        started.complete(Unit)
                    }
                    launch(Dispatchers.Default + run) {
                        started.await()
                        middleware.afterAgent(state, completed, Unit)
                    }
                }
            }
            assertTrue(handled.await(10, TimeUnit.SECONDS), "round $round")
            assertEquals(2, recorder.named(RUN_SPAN).size, "round $round")
            assertEquals(2, ends.get(), "round $round")
            assertEquals(0, recorder.openSpans, "round $round")
            assertTrue(runs.all { it.attributes.isEmpty() }, "round $round left an entry behind")
        }
    }

    @Test
    fun `concurrent runs with one id keep their own calls`() = runBlocking {
        val arrived = AtomicInteger()
        val both = CompletableDeferred<Unit>()
        val model = FakeModel {
            if (arrived.incrementAndGet() == 2) both.complete(Unit)
            both.await()
            ModelResponse(Message.Assistant("hi"))
        }
        val agent = agent(model)

        List(2) { launch(Dispatchers.Default) { agent.stream("Hello", Unit, runId = "same-id", conversationId = null).toList() } }.joinAll()

        val roots = recorder.named(RUN_SPAN).map { it.spanId }
        assertEquals(2, roots.size)
        assertEquals(roots.toSet(), parentIds(recorder.named("chat")))
    }

    @Test
    fun `a repeated run start opens no second span and a run end without a start is ignored`() = runTest {
        val middleware = listening()
        val state = AgentState(emptyList())
        val run = BareRun("r1")
        withContext(run) {
            middleware.afterAgent(state, completed, Unit)
            repeat(3) { middleware.beforeAgent(state, Unit) }
            repeat(3) { middleware.afterAgent(state, completed, Unit) }
        }
        middleware.beforeAgent(state, Unit)

        assertEquals(1, recorder.named(RUN_SPAN).size)
        assertNull(recorder.named(RUN_SPAN).single().attributeMap["kait.segment.incomplete"])
        assertEquals(0, recorder.openSpans)
    }

    @Test
    fun `a run started on a job that never completes gets no span that nobody would end`() {
        val run = BareRun("r1")
        val middleware = listening()
        val start: suspend () -> AgentState = { middleware.beforeAgent(AgentState(emptyList()), Unit) }

        var result: Result<AgentState>? = null
        start.startCoroutine(Continuation(NonCancellable + run) { result = it })

        assertTrue(result!!.isSuccess)
        assertEquals(0, recorder.openSpans)
        assertTrue(run.attributes.isEmpty())
    }

    private fun approvalAgent(model: ChatModel, store: InMemoryExecutionStore, listener: AgentMiddleware<Unit>, bookings: AtomicInteger) = createAgent {
        this.model = model
        executionStore = store
        tools {
            writeTool<Booking>(
                "create_booking",
                "Book a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
                approval = requireApproval(
                    principal = { _, _ -> "alice" },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { booking, _ -> booking.hotel },
                    approvers = { _, decidedBy -> decidedBy == "manager" },
                    expiresIn = 30.minutes,
                ),
            ) { booking, _, _ ->
                bookings.incrementAndGet()
                "booked ${booking.hotel}"
            }
        }
        middleware { use(listener) }
    }

    @Test
    fun `a paused run closes its span at the pause and its resume invents none`() {
        val store = InMemoryExecutionStore()
        val owner = TurnOwner("alice", "acme")
        val bookings = AtomicInteger()
        val agent = approvalAgent(FakeModel.ofSteps(bookingCall(), FakeStep.reply("done")), store, listening(), bookings)

        val paused = runBlocking { assertIs<Turn.AwaitingApproval>(agent.start("Book it", runId = "r1", owner = owner)) }

        val root = recorder.named(RUN_SPAN).single()
        assertEquals(true, root.attributeMap["kait.segment.incomplete"])
        assertEquals(StatusCode.UNSET, root.status.statusCode)
        assertEquals(setOf(root.spanId), parentIds(recorder.named("chat")))
        assertEquals(0, recorder.openSpans)
        recorder.reset()

        val request = recorder.tracer.spanBuilder("POST /decision").startSpan()
        request.makeCurrent().use {
            runBlocking {
                assertIs<Turn.Completed>(agent.resume("r1", owner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager")))
            }
        }
        request.end()

        assertEquals(1, bookings.get())
        assertEquals(listOf("execute_tool create_booking", "chat", "POST /decision"), recorder.spans.map { it.name })
        assertEquals(setOf(request.spanContext.spanId), parentIds(recorder.spans.filter { it.name != "POST /decision" }))
        assertEquals(0, recorder.openSpans)
    }

    @Test
    fun `cancelling a run at any wait leaves no span open and marks no error`() = runTest {
        val waits = listOf<(suspend () -> Unit) -> SimpleAgent>(
            { wait -> agent(FakeModel { wait(); error("unreachable") }) },
            { wait -> agent(FakeModel.ofSteps(bookingCall(), FakeStep.reply("done")), book = { wait(); "late" }) },
            { wait -> agent(FakeModel.scripted("hi"), listening(), waitingIn(before = wait)) },
            { wait -> agent(FakeModel.scripted("hi"), listening(), waitingIn(afterModel = wait)) },
        )
        for ((index, build) in waits.withIndex()) {
            recorder.reset()
            val reached = CompletableDeferred<Unit>()
            val agent = build {
                reached.complete(Unit)
                awaitCancellation()
            }
            val run = launch { agent.invoke("Book it") }
            reached.await()
            assertEquals(1, recorder.openSpans, "wait $index")
            run.cancelAndJoin()

            assertEquals(0, recorder.openSpans, "wait $index")
            assertNull(recorder.named(RUN_SPAN).single().attributeMap["kait.segment.incomplete"], "wait $index")
            assertEquals(setOf(StatusCode.UNSET), recorder.spans.map { it.status.statusCode }.toSet(), "wait $index")
        }
    }

    private fun waitingIn(before: suspend () -> Unit = {}, afterModel: suspend () -> Unit = {}) = object : AgentMiddleware<Unit> {
        override suspend fun beforeAgent(state: AgentState, context: Unit): AgentState {
            before()
            return state
        }

        override suspend fun afterModel(turn: ModelTurn, state: AgentState, context: Unit): AgentState {
            afterModel()
            return state
        }
    }

    private class Observed(val result: AgentResult, val modelCalls: Int, val bookings: Int)

    private suspend fun observe(vararg use: AgentMiddleware<Unit>): Observed {
        val model = FakeModel.ofSteps(bookingCall(id = "c1"), FakeStep.reply("done"))
        val bookings = AtomicInteger()
        val result = agent(model, *use, book = { bookings.incrementAndGet(); "booked $it" }).invoke("Book it")
        return Observed(result, model.requests.size, bookings.get())
    }

    private suspend fun assertUnchanged(what: String, vararg use: AgentMiddleware<Unit>) {
        val plain = observe()
        val observed = observe(*use)
        assertEquals("done", observed.result.text, what)
        assertEquals(plain.result.messages, observed.result.messages, what)
        assertEquals(plain.result.usage, observed.result.usage, what)
        assertEquals(plain.modelCalls, observed.modelCalls, what)
        assertEquals(1, observed.bookings, what)
    }

    @Test
    fun `a tracer that throws at any point changes nothing about the run`() = runTest {
        val spanNames = listOf(RUN_SPAN, "chat", "execute_tool create_booking")
        for (failing in spanNames) {
            val onStart = recorder.tracer.changingSpans { name, span -> if (name == failing) throw IllegalStateException("start") else span }
            val onEnd = recorder.tracer.changingSpans { name, span ->
                if (name == failing) EndObservedSpan(span) { throw IllegalStateException("end") } else span
            }
            for ((point, tracer) in listOf("start" to onStart, "end" to onEnd)) {
                val reported = mutableListOf<Throwable>()
                val listener = listenerMiddleware<Unit>(
                    openTelemetryListener(tracer, "openai", "booking-agent"), onListenerError = { reported += it },
                )
                assertUnchanged("$failing at $point", listener)
                assertEquals(setOf<String?>(point), reported.map { it.message }.toSet(), "$failing at $point")
            }
        }
    }

    @Test
    fun `a tracer that throws when a paused run's span is closed does not fail the turn`() = runBlocking {
        val broken = recorder.tracer.changingSpans { name, span: Span ->
            if (name == RUN_SPAN) EndObservedSpan(span) { throw IllegalStateException("end") } else span
        }
        val agent = approvalAgent(FakeModel.ofSteps(bookingCall()), InMemoryExecutionStore(), listening(broken), AtomicInteger())

        assertIs<Turn.AwaitingApproval>(agent.start("Book it", runId = "r1", owner = TurnOwner("alice", "acme")))
        Unit
    }

    /** Hands every callback to [listener] twice, as a delivery that is repeated. */
    private class Repeating(private val listener: AgentListener<Any?>) : AgentListener<Any?> {
        override suspend fun onRunStart(context: Any?) = repeat(2) { listener.onRunStart(context) }
        override suspend fun onModelCall(call: ModelCallRecord, context: Any?) = repeat(2) { listener.onModelCall(call, context) }
        override suspend fun onToolCall(call: ToolCallRecord, context: Any?) = repeat(2) { listener.onToolCall(call, context) }
        override suspend fun onRunEnd(run: RunSummary, context: Any?) = repeat(2) { listener.onRunEnd(run, context) }
    }

    @Test
    fun `losing every exported span or repeating every callback costs no call and changes no result`() = runTest {
        val exports = AtomicInteger()
        val lossy = SpanRecorder(
            object : SpanExporter {
                override fun export(spans: Collection<SpanData>): CompletableResultCode {
                    exports.incrementAndGet()
                    return CompletableResultCode.ofFailure()
                }

                override fun flush(): CompletableResultCode = CompletableResultCode.ofFailure()
                override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
            },
        )
        assertUnchanged("a failing exporter", listening(lossy.tracer))
        assertEquals(4, exports.get(), "each span is handed over once and not again after the failure")
        assertEquals(0, lossy.openSpans)

        assertUnchanged("repeated callbacks", listenerMiddleware(Repeating(openTelemetryListener(recorder.tracer, "openai", "booking-agent"))))
        assertEquals(1, recorder.named(RUN_SPAN).size)
        assertEquals(0, recorder.openSpans)
    }
}
