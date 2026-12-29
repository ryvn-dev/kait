@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.otel

import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitRun
import dev.ryvn.kait.LimitExceededException
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolCallRequest
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolResult
import dev.ryvn.kait.ToolsBuilder
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.toolCallLimitMiddleware
import dev.ryvn.kait.middleware.listenerMiddleware
import dev.ryvn.kait.providerFailure
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.stream
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.metrics.Meter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import java.lang.reflect.Proxy
import kotlin.math.pow
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

private const val MODEL_CALLS = "gen_ai.client.inference.duration"
private const val INPUT_TOKENS = "gen_ai.client.inference.usage.input_tokens"
private const val OUTPUT_TOKENS = "gen_ai.client.inference.usage.output_tokens"
private const val INPUT_TOKENS_PER_CALL = "gen_ai.client.inference.operation.input_tokens"
private const val OUTPUT_TOKENS_PER_CALL = "gen_ai.client.inference.operation.output_tokens"
private const val TOOL_CALLS = "gen_ai.execute_tool.duration"
private const val RUNS = "gen_ai.invoke_agent.duration"
private const val MODEL_CALLS_PER_RUN = "gen_ai.invoke_agent.inference_calls"
private const val TOOL_CALLS_PER_RUN = "gen_ai.invoke_agent.tool_calls"
private const val OLDER_DURATION = "gen_ai.client.operation.duration"
private const val OLDER_TOKENS = "gen_ai.client.token.usage"
private const val REFUSALS = "kait.tool.refusals"

class OpenTelemetryMetricsTest {
    private val recorder = MetricRecorder()
    private val ofModelCall = setOf(MODEL_CALLS, INPUT_TOKENS, OUTPUT_TOKENS, INPUT_TOKENS_PER_CALL, OUTPUT_TOKENS_PER_CALL)
    private val callSeconds = listOf(0.01, 0.02, 0.04, 0.08, 0.16, 0.32, 0.64, 1.28, 2.56, 5.12, 10.24, 20.48, 40.96, 81.92)
    private val tokenCounts = List(14) { 4.0.pow(it) }

    private val chat = mapOf<String, Any>("gen_ai.operation.name" to "chat", "gen_ai.provider.name" to "openai")
    private val run = mapOf<String, Any>("gen_ai.operation.name" to "invoke_agent", "gen_ai.agent.name" to "booking-agent")

    private fun booking(outcome: String, vararg more: Pair<String, Any>) = mapOf<String, Any>(
        "gen_ai.agent.name" to "booking-agent", "gen_ai.tool.name" to "create_booking", "kait.tool.outcome" to outcome, *more,
    )

    private fun listening(
        model: String? = null,
        names: GenAiMetricNames = GenAiMetricNames.Current,
    ): AgentMiddleware<Unit> = listenerMiddleware(
        openTelemetryMetrics(recorder.meter, "openai", "booking-agent", model, names),
        onListenerError = { throw AssertionError("the listener failed", it) },
    )

    private fun agent(
        model: ChatModel,
        vararg use: AgentMiddleware<Unit> = arrayOf(listening()),
        book: suspend (String) -> String = { "booked $it" },
    ): SimpleAgent = createAgent {
        this.model = model
        checkpointer = InMemoryCheckpointer()
        tools {
            writeTool<Booking>(
                "create_booking",
                "Book a hotel",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { booking, _ -> "book:${booking.hotel}" },
            ) { booking, _, _ -> book(booking.hotel) }
        }
        middleware { use.forEach { use(it) } }
    }

    @Test
    fun `a run records its calls, tokens and itself under the names, units and boundaries of the convention`() = runTest {
        agent(FakeModel.ofSteps(bookingCall(), FakeStep.reply("done")), listening(model = "acme/chat-1")).invoke("Book it")

        val called = chat + ("gen_ai.request.model" to "acme/chat-1")
        val tokens = called + ("gen_ai.token.modality" to "unknown")
        assertEquals(mapOf(called to 2L), recorder.points(MODEL_CALLS))
        assertEquals(mapOf(tokens to 20L), recorder.points(INPUT_TOKENS))
        assertEquals(mapOf(tokens to 10L), recorder.points(OUTPUT_TOKENS))
        for (name in listOf(INPUT_TOKENS_PER_CALL, OUTPUT_TOKENS_PER_CALL)) assertEquals(mapOf(called to 2L), recorder.points(name), name)
        assertEquals(20.0, recorder.histogram(INPUT_TOKENS_PER_CALL).sum)
        assertEquals(10.0, recorder.histogram(OUTPUT_TOKENS_PER_CALL).sum)
        assertEquals(mapOf(booking("Completed") to 1L), recorder.points(TOOL_CALLS))
        for (name in listOf(RUNS, MODEL_CALLS_PER_RUN, TOOL_CALLS_PER_RUN)) assertEquals(mapOf(run to 1L), recorder.points(name), name)
        assertEquals(2.0, recorder.histogram(MODEL_CALLS_PER_RUN).sum)
        assertEquals(1.0, recorder.histogram(TOOL_CALLS_PER_RUN).sum)

        assertEquals(
            mapOf(
                MODEL_CALLS to "s", INPUT_TOKENS to "{token}", OUTPUT_TOKENS to "{token}", TOOL_CALLS to "s", RUNS to "s",
                INPUT_TOKENS_PER_CALL to "{token}", OUTPUT_TOKENS_PER_CALL to "{token}",
                MODEL_CALLS_PER_RUN to "{inference_call}", TOOL_CALLS_PER_RUN to "{tool_call}",
            ),
            recorder.metrics().mapValues { it.value.unit },
        )
        val callCounts = listOf(1.0, 2.0, 4.0, 8.0, 16.0, 32.0, 64.0, 128.0)
        val runSeconds = listOf(
            0.1, 0.2, 0.4, 0.8, 1.6, 3.2, 6.4, 12.8, 25.6, 51.2, 102.4, 204.8, 409.6,
            900.0, 1800.0, 3600.0, 7200.0, 14400.0, 43200.0, 86400.0,
        )
        val boundaries = mapOf(
            INPUT_TOKENS_PER_CALL to tokenCounts, OUTPUT_TOKENS_PER_CALL to tokenCounts,
            MODEL_CALLS to callSeconds, TOOL_CALLS to callSeconds, RUNS to runSeconds,
            MODEL_CALLS_PER_RUN to callCounts, TOOL_CALLS_PER_RUN to callCounts,
        )
        assertEquals(boundaries, boundaries.mapValues { recorder.histogram(it.key).boundaries })
    }

    @Test
    fun `a retried model call is one call whose duration covers its retries`() = runTest {
        val time = TestTimeSource()
        var attempts = 0
        val model = FakeModel {
            time += 2.seconds
            if (++attempts < 3) throw ProviderException(503, "busy")
            ModelResponse(Message.Assistant("hi"))
        }
        val metrics = OpenTelemetryMetrics(recorder.meter, "openai", "booking-agent", null, timeSource = time)
        agent(model, listenerMiddleware(metrics, timeSource = time)).invoke("Hello")

        assertEquals(3, attempts)
        assertEquals(mapOf(chat to 1L), recorder.points(MODEL_CALLS))
        assertEquals(6.0, recorder.histogram(MODEL_CALLS).sum)
        assertEquals(6.0, recorder.histogram(RUNS).sum)
        assertEquals(1.0, recorder.histogram(MODEL_CALLS_PER_RUN).sum)
        assertEquals(0.0, recorder.histogram(TOOL_CALLS_PER_RUN).sum)
    }

    @Test
    fun `usage the provider did not report adds no tokens`() = runTest {
        agent(FakeModel { ModelResponse(Message.Assistant("hi")) }).invoke("Hello")

        assertEquals(setOf(MODEL_CALLS, RUNS, MODEL_CALLS_PER_RUN, TOOL_CALLS_PER_RUN), recorder.metrics().keys)
    }

    @Test
    fun `a reported count of zero is a call of zero tokens`() = runTest {
        agent(FakeModel { ModelResponse(Message.Assistant(""), Usage(inputTokens = 7, outputTokens = 0)) }).invoke("Hello")

        assertEquals(mapOf(chat to 1L), recorder.points(OUTPUT_TOKENS_PER_CALL))
        assertEquals(0.0, recorder.histogram(OUTPUT_TOKENS_PER_CALL).sum)
        assertEquals(emptyMap(), recorder.points(OUTPUT_TOKENS))
    }

    @Test
    fun `a failed model call and its run have the Kait code as error type`() = runTest {
        assertFailsWith<ProviderException> { agent(FakeModel.ofSteps(FakeStep.error(ProviderException(400, "bad request")))).invoke("Hello") }

        val failed = "error.type" to "KAIT-E301"
        assertEquals(mapOf(chat + failed to 1L), recorder.points(MODEL_CALLS))
        assertEquals(mapOf(run + failed to 1L), recorder.points(RUNS))
        assertEquals(mapOf(run to 1L), recorder.points(MODEL_CALLS_PER_RUN))
        assertEquals(1.0, recorder.histogram(MODEL_CALLS_PER_RUN).sum)
    }

    @Test
    fun `a tool call that failed or whose outcome is unknown says so`() = runTest {
        val failures = ArrayDeque(listOf(ToolException("create_booking", "no rooms"), IllegalStateException("connection lost")))
        val model = FakeModel.ofSteps(bookingCall("h1"), bookingCall("h2"), bookingCall("h3"), FakeStep.reply("sorry"))
        agent(model, book = { failures.removeFirstOrNull()?.let { throw it } ?: "booked" }).invoke("Book it")

        assertEquals(
            mapOf(
                booking("Failed", "error.type" to "Failed") to 1L,
                booking("Unknown", "error.type" to "Unknown") to 1L,
                booking("Completed") to 1L,
            ),
            recorder.points(TOOL_CALLS),
        )
        assertEquals(3.0, recorder.histogram(TOOL_CALLS_PER_RUN).sum)
    }

    @Test
    fun `a tool call that a middleware ended with a throw has the class of what it threw`() = runTest {
        val broken = object : AgentMiddleware<Unit> {
            override suspend fun wrapToolCall(
                request: ToolCallRequest,
                context: Unit,
                handler: suspend (ToolCallRequest) -> ToolResult,
            ): ToolResult = throw IllegalStateException("no cache")
        }
        runCatching { agent(FakeModel.ofSteps(bookingCall(), FakeStep.reply("done")), listening(), broken).invoke("Book it") }

        assertEquals(mapOf(booking("Failed", "error.type" to "java.lang.IllegalStateException") to 1L), recorder.points(TOOL_CALLS))
    }

    @Test
    fun `a cancelled run and its cancelled write have no error type`() = runTest {
        val reached = CompletableDeferred<Unit>()
        val agent = agent(FakeModel.ofSteps(bookingCall()), book = { reached.complete(Unit); awaitCancellation() })
        val job = launch { agent.invoke("Book it") }
        reached.await()
        job.cancelAndJoin()

        assertEquals(mapOf(booking("Unknown") to 1L), recorder.points(TOOL_CALLS))
        assertEquals(mapOf(run to 1L), recorder.points(RUNS))
    }

    @Test
    fun `a model call that a cancellation cut off is not recorded and its run is`() = runTest {
        val reached = CompletableDeferred<Unit>()
        val agent = agent(FakeModel { reached.complete(Unit); awaitCancellation() })
        val job = launch { agent.invoke("Hello") }
        reached.await()
        job.cancelAndJoin()

        assertEquals(emptyMap(), recorder.points(MODEL_CALLS))
        assertEquals(mapOf(run to 1L), recorder.points(RUNS))
        assertEquals(0.0, recorder.histogram(MODEL_CALLS_PER_RUN).sum)
    }

    @Test
    fun `a tool name that is not a plain name is left off its measurement`() = runTest {
        val tool = ToolsBuilder<Unit>().apply { readTool("search", "Find hotels") { "hotel-1" } }.build().single()
        val request = ToolCallRequest(ToolCall("c1", "book for alice@example.com", buildJsonObject { }), tool)

        listening().wrapToolCall(request, Unit) { ToolResult("c1", "ok") }

        val unnamed = mapOf<String, Any>("gen_ai.agent.name" to "booking-agent", "kait.tool.outcome" to "Completed")
        assertEquals(mapOf(unnamed to 1L), recorder.points(TOOL_CALLS))
    }

    @Test
    fun `a model call that a middleware makes with callModel is not recorded`() = runTest {
        val asking = object : AgentMiddleware<Unit> {
            override suspend fun wrapModelCall(
                request: ModelRequest,
                context: Unit,
                handler: suspend (ModelRequest) -> ModelResponse,
            ): ModelResponse {
                currentCoroutineContext()[KaitRun]!!.callModel(request)
                return handler(request)
            }
        }
        val model = FakeModel.ofSteps(FakeStep.reply("a summary"), FakeStep.reply("done"))
        val result = agent(model, listening(), asking).invoke("Hello")

        assertEquals(20, result.usage.inputTokens)
        assertEquals(mapOf(chat to 1L), recorder.points(MODEL_CALLS))
        assertEquals(listOf(10L), recorder.points(INPUT_TOKENS).values.toList())
    }

    @Test
    fun `no text or id of a run reaches a measurement`() = runTest {
        val canary = "CANARY"
        fun model(vararg last: FakeStep) = FakeModel.ofSteps(
            bookingCall("$canary-argument", id = "$canary-call"),
            FakeStep.ToolCallStep(id = "$canary-call-2", name = "$canary-unknown-tool", text = "$canary-thinking"),
            *last,
        )
        val failure = FakeStep.error(providerFailure(400, "$canary-provider", null, requestId = "$canary-request"))
        val runs = listOf(
            agent(model(FakeStep.reply("$canary-reply")), book = { "$canary-result" }),
            agent(model(failure), book = { throw IllegalStateException("$canary-tool") }),
        )
        for (run in runs) {
            runCatching { run.stream("$canary-message", Unit, runId = "$canary-run", conversationId = "$canary-conversation").toList() }
        }

        assertEquals(listOf(2L), recorder.points(MODEL_CALLS_PER_RUN).values.toList())
        val exported = recorder.metrics().values.joinToString("\n")
        assertFalse(exported.contains(canary), exported)
        assertEquals(
            setOf(
                "gen_ai.operation.name", "gen_ai.provider.name", "gen_ai.token.modality", "gen_ai.agent.name", "gen_ai.tool.name",
                "kait.tool.outcome", "error.type",
            ),
            recorder.metrics().keys.flatMap { recorder.points(it).keys }.flatMap { it.keys }.toSet(),
        )
    }

    private fun refusal(reason: String) = mapOf<String, Any>(
        "gen_ai.agent.name" to "booking-agent", "gen_ai.tool.name" to "create_booking", "kait.tool.refusal.reason" to reason,
    )

    @Test
    fun `a call that a check, a person or a limit refused is counted once, by the reason, with no text or id`() = runTest {
        val canary = "CANARY"
        val once = FakeStep.toolCalls(bookingCall("$canary-1", id = "$canary-call"))
        val owner = TurnOwner("alice", "acme")
        val denied = createAgent<Unit> {
            model = FakeModel.ofSteps(once, FakeStep.reply("sorry"))
            tools {
                writeTool<Booking>(
                    "create_booking", "Book a hotel",
                    allow = { _, _ -> ToolDecision.Deny("$canary-reason") }, idempotencyKey = { booking, _ -> booking.hotel },
                ) { _, _, _ -> "booked" }
            }
            middleware { use(listening()) }
        }
        denied.stream("Book it", Unit, runId = "$canary-run", conversationId = null).toList()
        assertEquals(mapOf(refusal("Check") to 1L), recorder.points(REFUSALS))
        assertEquals("{refusal}", recorder.metrics().getValue(REFUSALS).unit)
        assertEquals(emptyMap(), recorder.points(TOOL_CALLS))

        val asking = approvalAgent(FakeModel.ofSteps(once, FakeStep.reply("sorry")))
        val paused = assertIs<Turn.AwaitingApproval>(asking.start("Book it", runId = "$canary-run", owner = owner))
        val rejected = ApprovalDecision.reject(paused.approvals.single().approvalId, by = "manager", message = "$canary-message")
        assertIs<Turn.Completed>(asking.resume("$canary-run", owner, rejected))
        assertEquals(mapOf(refusal("Check") to 1L, refusal("Approval") to 1L), recorder.points(REFUSALS))

        val limited = agent(FakeModel.ofSteps(bookingCall("h1"), bookingCall("h2")), listening(), toolCallLimitMiddleware(1))
        assertFailsWith<LimitExceededException> { limited.invoke("Book two") }
        assertEquals(mapOf(refusal("Check") to 1L, refusal("Approval") to 1L, refusal("Limit") to 1L), recorder.points(REFUSALS))

        val exported = recorder.metrics().values.joinToString("\n")
        assertFalse(exported.contains(canary), exported)
    }

    private val olderTool = mapOf<String, Any>("gen_ai.operation.name" to "execute_tool", "gen_ai.provider.name" to "openai")

    @Test
    fun `under the older names a run records its calls and tokens as version 1_41 defines them, and no current name`() = runTest {
        val listener = listening(model = "acme/chat-1", names = GenAiMetricNames.V1_41)
        agent(FakeModel.ofSteps(bookingCall(), FakeStep.reply("done")), listener).invoke("Book it")

        val called = chat + ("gen_ai.request.model" to "acme/chat-1")
        assertEquals(mapOf(called to 2L, olderTool to 1L), recorder.points(OLDER_DURATION))
        assertEquals(
            mapOf(called + ("gen_ai.token.type" to "input") to 2L, called + ("gen_ai.token.type" to "output") to 2L),
            recorder.points(OLDER_TOKENS),
        )
        val tokens = recorder.metrics().getValue(OLDER_TOKENS).histogramData.points
        assertEquals(
            mapOf<String?, Double>("input" to 20.0, "output" to 10.0),
            tokens.associate { it.attributes.get(AttributeKey.stringKey("gen_ai.token.type")) to it.sum },
        )
        assertEquals(listOf(tokenCounts, tokenCounts), tokens.map { it.boundaries })
        assertEquals(
            listOf(callSeconds, callSeconds),
            recorder.metrics().getValue(OLDER_DURATION).histogramData.points.map { it.boundaries },
        )
        assertEquals(mapOf(OLDER_DURATION to "s", OLDER_TOKENS to "{token}"), recorder.metrics().mapValues { it.value.unit })
    }

    @Test
    fun `under the older names a failed call has its error type, and a call without usage has no tokens`() = runTest {
        val listener = listening(names = GenAiMetricNames.V1_41)
        val model = FakeModel.ofSteps(bookingCall(), FakeStep.error(ProviderException(400, "bad request")))
        assertFailsWith<ProviderException> {
            agent(model, listener, book = { throw ToolException("create_booking", "no rooms") }).invoke("Book it")
        }

        assertEquals(
            mapOf(chat to 1L, chat + ("error.type" to "KAIT-E301") to 1L, olderTool + ("error.type" to "Failed") to 1L),
            recorder.points(OLDER_DURATION),
        )
        assertEquals(listOf(1L, 1L), recorder.points(OLDER_TOKENS).values.toList())
    }

    @Test
    fun `a refused call is counted under the same name with the older names`() = runTest {
        val listener = listening(names = GenAiMetricNames.V1_41)
        val limited = agent(FakeModel.ofSteps(bookingCall("h1"), bookingCall("h2")), listener, toolCallLimitMiddleware(1))
        assertFailsWith<LimitExceededException> { limited.invoke("Book two") }

        assertEquals(mapOf(refusal("Limit") to 1L), recorder.points(REFUSALS))
        assertEquals(setOf(OLDER_DURATION, OLDER_TOKENS, REFUSALS), recorder.metrics().keys)
    }

    private fun approvalAgent(model: ChatModel): SimpleAgent = createAgent {
        this.model = model
        executionStore = InMemoryExecutionStore()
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
            ) { booking, _, _ -> "booked ${booking.hotel}" }
        }
        middleware { use(listening()) }
    }

    @Test
    fun `a run that pauses for approval records its calls and nothing of the run`() = runTest {
        val owner = TurnOwner("alice", "acme")
        val agent = approvalAgent(FakeModel.ofSteps(bookingCall(), FakeStep.reply("done")))

        val paused = assertIs<Turn.AwaitingApproval>(agent.start("Book it", runId = "r1", owner = owner))
        assertEquals(ofModelCall, recorder.metrics().keys)

        assertIs<Turn.Completed>(agent.resume("r1", owner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager")))
        assertEquals(ofModelCall + TOOL_CALLS, recorder.metrics().keys)
        assertEquals(mapOf(chat to 2L), recorder.points(MODEL_CALLS))
        assertEquals(mapOf(booking("Completed") to 1L), recorder.points(TOOL_CALLS))
    }

    @Test
    fun `the span listener and the metrics listener both report one run`() = runTest {
        val spans = SpanRecorder()
        val tracing = listenerMiddleware<Unit>(openTelemetryListener(spans.tracer, "openai", "booking-agent"))
        agent(FakeModel.ofSteps(bookingCall(), FakeStep.reply("done")), tracing, listening()).invoke("Book it")

        assertEquals(listOf("chat", "execute_tool create_booking", "chat", RUN_SPAN), spans.spans.map { it.name })
        assertEquals(listOf(2L, 1L, 1L), listOf(MODEL_CALLS, TOOL_CALLS, RUNS).map { recorder.points(it).values.single() })
    }

    @Test
    fun `a meter that throws does not stop the run`() = runTest {
        val broken = Proxy.newProxyInstance(Meter::class.java.classLoader, arrayOf(Meter::class.java)) { _, _, _ ->
            throw IllegalStateException("no meter")
        } as Meter
        val reported = mutableListOf<String>()
        val listener = listenerMiddleware<Unit>(openTelemetryMetrics(broken, "openai", "booking-agent"), onListenerError = { reported += it.message.orEmpty() })

        assertEquals("done", agent(FakeModel.ofSteps(bookingCall(), FakeStep.reply("done")), listener).invoke("Book it").text)
        assertEquals(List(4) { "no meter" }, reported)
    }

    @Test
    fun `provider, agentName and model have the rules of the span listener`() {
        fun refused(parameter: String, make: () -> Unit) {
            val message = assertFailsWith<IllegalArgumentException> { make() }.message!!
            assertTrue(message.startsWith("$parameter ") && "it names metrics" in message, message)
        }
        for (name in listOf("", "open ai", "a/b", "x".repeat(129))) {
            refused("provider") { openTelemetryMetrics(recorder.meter, name, "a") }
            refused("agentName") { openTelemetryMetrics(recorder.meter, "a", name) }
        }
        for (name in listOf(" ", "a\nb", "x".repeat(201))) refused("model") { openTelemetryMetrics(recorder.meter, "openai", "a", name) }
    }
}
