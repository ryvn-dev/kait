@file:OptIn(ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@Serializable
internal data class ConformanceOrder(val item: String)

@Serializable
internal data class ConformanceAnswer(val answer: String)

internal data class ConformanceCaller(val canOrder: Boolean = true)

internal data class StrategyOutcome(val text: String, val usage: Usage)

internal class StrategySetup(
    val model: ChatModel,
    val tools: AgentBuilder<ConformanceCaller>.() -> Unit,
    val settings: AgentBuilder<ConformanceCaller>.() -> Unit,
)

internal fun interface StrategyUnderTest {
    suspend fun run(setup: StrategySetup, task: String, caller: ConformanceCaller): StrategyOutcome
}

internal class ConformanceModel(
    structuredReplies: List<String>,
    private val toolCalls: List<Pair<String, String>> = listOf("create_order" to "chicken"),
    private val toolRounds: Int = 1,
    private val usageOf: (Int) -> Usage = { Usage(10, 5) },
    private val beforeReply: suspend (Int) -> Unit = {},
) {
    private val structured = ArrayDeque(structuredReplies)
    private val calls = AtomicInteger()
    private val issued = CopyOnWriteArrayList<Usage>()
    private val requestedTools = CopyOnWriteArrayList<String>()

    val fake: FakeModel = FakeModel { request -> respond(request) }
    val requests: List<ModelRequest> get() = fake.requests
    val usages: List<Usage> get() = issued.toList()
    val toolCallsRequested: List<String> get() = requestedTools.toList()

    private suspend fun respond(request: ModelRequest): ModelResponse {
        val call = calls.incrementAndGet()
        beforeReply(call)
        val usage = usageOf(call)
        issued += usage
        val rounds = request.messages.takeLastWhile { it !is Message.User }
            .count { it is Message.Assistant && it.toolCalls.isNotEmpty() }
        val message = when {
            request.tools.isNotEmpty() && rounds < toolRounds -> Message.Assistant(
                "",
                toolCalls.mapIndexed { index, (name, item) ->
                    requestedTools += name
                    ToolCall("call_${call}_$index", name, buildJsonObject { put("item", item) })
                },
            )
            request.responseSchema != null -> Message.Assistant(nextStructured())
            else -> Message.Assistant("done")
        }
        val finish = if (message.toolCalls.isEmpty()) FinishReason.Stop else FinishReason.ToolCalls
        return ModelResponse(message, usage, finish)
    }

    private fun nextStructured(): String = synchronized(structured) {
        if (structured.size > 1) structured.removeFirst() else structured.first()
    }
}

internal class ConformanceObserver : AgentMiddleware<ConformanceCaller> {
    val modelCalls = AtomicInteger()
    val toolCalls = CopyOnWriteArrayList<String>()
    val rejected = CopyOnWriteArrayList<String>()
    val ends = CopyOnWriteArrayList<RunEnd>()

    override suspend fun wrapModelCall(
        request: ModelRequest,
        context: ConformanceCaller,
        handler: suspend (ModelRequest) -> ModelResponse,
    ): ModelResponse {
        modelCalls.incrementAndGet()
        return handler(request)
    }

    override suspend fun wrapToolCall(
        request: ToolCallRequest,
        context: ConformanceCaller,
        handler: suspend (ToolCallRequest) -> ToolResult,
    ): ToolResult {
        toolCalls += request.name
        return handler(request)
    }

    override suspend fun onToolRejected(request: ToolCallRequest, error: KaitException, context: ConformanceCaller) {
        rejected += request.name
    }

    override suspend fun afterAgent(state: AgentState, end: RunEnd, context: ConformanceCaller): AgentState {
        ends += end
        return state
    }
}

/** Behaviour every strategy composed on the public API must keep; subclasses supply the strategy. */
abstract class StrategyConformanceTest {

    internal abstract val strategy: StrategyUnderTest
    internal abstract val validStructuredReply: String
    internal abstract val unknownKeyReply: String

    /** Run scopes the strategy opens around its runs; each one's afterAgent sees how the strategy ended, after the run's. */
    internal open val scopeEnds: Int = 0

    private val executed = CopyOnWriteArrayList<String>()
    private val lookedUp = CopyOnWriteArrayList<String>()
    private val gateChecks = CopyOnWriteArrayList<String>()

    private fun orderTools(
        extra: AgentBuilder<ConformanceCaller>.() -> Unit = {},
        execute: suspend (ConformanceOrder) -> String = { input -> "ordered ${input.item}" },
    ): AgentBuilder<ConformanceCaller>.() -> Unit = {
        tools {
            writeTool<ConformanceOrder>(
                "create_order",
                "Create an order",
                allow = { _, caller ->
                    gateChecks += "allow:create_order"
                    if (caller.canOrder) ToolDecision.Allow else ToolDecision.Deny("caller may not order")
                },
                repeat = WriteRepeat.NewWrite,
            ) { input, _, _ ->
                val result = execute(input)
                executed += input.item
                result
            }
            readTool<ConformanceOrder>("lookup", "Look up stock") { input ->
                lookedUp += input.item
                "in stock"
            }
        }
        extra()
    }

    private suspend fun runStrategy(
        model: ConformanceModel,
        tools: AgentBuilder<ConformanceCaller>.() -> Unit = orderTools(),
        caller: ConformanceCaller = ConformanceCaller(),
        settings: AgentBuilder<ConformanceCaller>.() -> Unit = {},
    ): StrategyOutcome = strategy.run(
        StrategySetup(model.fake, tools) {
            maxRetries = 0
            settings()
        },
        "restock",
        caller,
    )

    private fun ConformanceModel.deniedResults(): List<Message.ToolOutput> =
        requests.flatMap { it.messages }.filterIsInstance<Message.ToolOutput>()
            .filter { it.isError }.distinctBy { it.toolCallId }

    @Test
    open fun `tool gate - a denied write tool never executes and the denial reaches the model or the caller`() = runTest {
        val model = ConformanceModel(listOf(validStructuredReply))
        runStrategy(model, caller = ConformanceCaller(canOrder = false))
        assertTrue(executed.isEmpty(), "denied write executed: $executed")
        val denials = model.deniedResults()
        assertTrue(denials.isNotEmpty(), "the model never saw a denial")
        denials.forEach { assertEquals("Error: tool call denied: caller may not order", it.text) }

        val throwing = ConformanceModel(listOf(validStructuredReply))
        val error = assertFailsWith<ToolDeniedException> {
            runStrategy(throwing, caller = ConformanceCaller(canOrder = false), settings = { throwOnToolError = true })
        }
        assertEquals("create_order", error.toolName)
        assertTrue(executed.isEmpty(), "denied write executed: $executed")
    }

    @Test
    open fun `restrictTools - rules run after allow in registration order and the first deny or a throwing rule stops the call`() = runTest {
        val checks = gateChecks
        val tools = orderTools(
            extra = {
                restrictTools("first") { request, _ -> checks += "first:${request.name}"; ToolDecision.Allow }
                restrictTools("no-chicken") { request, _ ->
                    checks += "no-chicken:${request.name}"
                    if (request.name == "create_order") ToolDecision.Deny("chicken is off the menu") else ToolDecision.Allow
                }
                restrictTools("broken") { request, _ ->
                    checks += "broken:${request.name}"
                    error("rule store unavailable")
                }
            },
        )
        val model = ConformanceModel(
            listOf(validStructuredReply),
            toolCalls = listOf("create_order" to "chicken", "lookup" to "chicken"),
        )
        runStrategy(model, tools)
        assertTrue(executed.isEmpty(), "restricted write executed: $executed")
        assertTrue(lookedUp.isEmpty(), "read tool behind a throwing rule executed: $lookedUp")
        val requested = model.toolCallsRequested
        assertTrue(requested.isNotEmpty(), "the strategy never offered its tools")
        assertEquals(requested.size, model.deniedResults().size)
        assertTrue(model.deniedResults().any { it.text == "Error: tool call denied: chicken is off the menu" })
        val orderChecks = checks.filter { it.endsWith(":create_order") }
        assertEquals(
            List(requested.count { it == "create_order" }) { listOf("allow:create_order", "first:create_order", "no-chicken:create_order") }.flatten(),
            orderChecks,
        )
        assertEquals(requested.count { it == "lookup" }, checks.count { it == "broken:lookup" })
    }

    @Test
    open fun `budget - withBudget stops the strategy across invokes once the shared ceiling is reached`() = runTest {
        val model = ConformanceModel(listOf(validStructuredReply), toolCalls = listOf("lookup" to "salt"), toolRounds = 3)
        assertFailsWith<BudgetExceededException> {
            withBudget(maxTokens = 25) { runStrategy(model) }
        }
        assertEquals(2, model.requests.size)
        advanceUntilIdle()
        assertEquals(2, model.requests.size)
    }

    @Test
    open fun `cancellation - cancelling the caller cancels an in-flight model call and nothing runs afterwards`() = runTest {
        val started = CompletableDeferred<Unit>()
        var cancelled = false
        val model = ConformanceModel(listOf(validStructuredReply)) { call ->
            if (call == 2) {
                started.complete(Unit)
                try {
                    awaitCancellation()
                } finally {
                    cancelled = true
                }
            }
        }
        val job = async { runStrategy(model) }
        started.await()
        val requestsAtCancel = model.requests.size
        val executedAtCancel = executed.toList()
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
        advanceUntilIdle()
        assertTrue(cancelled, "the in-flight model call was not cancelled")
        assertEquals(requestsAtCancel, model.requests.size)
        assertEquals(executedAtCancel, executed.toList())
    }

    @Test
    open fun `cancellation - cancelling the caller cancels an in-flight tool and nothing runs afterwards`() = runTest {
        val started = CompletableDeferred<Unit>()
        var cancelled = false
        val tools = orderTools {
            started.complete(Unit)
            try {
                awaitCancellation()
            } finally {
                cancelled = true
            }
        }
        val model = ConformanceModel(listOf(validStructuredReply))
        val job = async { runStrategy(model, tools) }
        started.await()
        val requestsAtCancel = model.requests.size
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
        advanceUntilIdle()
        assertTrue(cancelled, "the in-flight tool was not cancelled")
        assertTrue(executed.isEmpty(), "the cancelled tool completed: $executed")
        assertEquals(requestsAtCancel, model.requests.size)
    }

    @Test
    open fun `cancellation - a caller cancelled before the strategy starts calls no model and no tool`() = runTest {
        val model = ConformanceModel(listOf(validStructuredReply))
        val job = async {
            cancel()
            runStrategy(model)
        }
        assertFailsWith<CancellationException> { job.await() }
        advanceUntilIdle()
        assertEquals(0, model.requests.size)
        assertTrue(executed.isEmpty(), "a tool ran: $executed")
        assertTrue(lookedUp.isEmpty(), "a tool ran: $lookedUp")
    }

    @Test
    open fun `cancellation - a tool that blocks its thread is the last thing a cancelled strategy runs`() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val tools = orderTools { input ->
            entered.complete(Unit)
            check(release.await(30, TimeUnit.SECONDS)) { "nobody released the tool" }
            "ordered ${input.item}"
        }
        val model = ConformanceModel(
            listOf(validStructuredReply), toolCalls = listOf("create_order" to "chicken", "create_order" to "salt"),
        )
        val job = async(Dispatchers.Default) { runStrategy(model, tools) }
        withTimeout(30.seconds) { entered.await() }
        val requestsAtCancel = model.requests.size
        job.cancel()
        release.countDown()
        assertFailsWith<CancellationException> { job.await() }
        job.join()
        assertEquals(listOf("chicken"), executed.toList())
        assertEquals(requestsAtCancel, model.requests.size)
    }

    @Test
    open fun `timeout - a hung model call ends the strategy with KaitTimeoutException`() = runTest {
        val model = ConformanceModel(listOf(validStructuredReply)) { call -> if (call == 2) awaitCancellation() }
        assertFailsWith<KaitTimeoutException> {
            runStrategy(model, settings = { timeout = 5.seconds })
        }
        assertEquals(2, model.requests.size)
    }

    @Test
    open fun `timeout - the run timeout bounds the whole strategy, not each invoke`() = runTest {
        val model = ConformanceModel(listOf(validStructuredReply), toolRounds = 2) { delay(2.seconds) }
        val start = testScheduler.currentTime
        assertFailsWith<KaitTimeoutException> {
            runStrategy(model, settings = { timeout = 5.seconds })
        }
        val elapsed = testScheduler.currentTime - start
        assertTrue(elapsed <= 5_000, "strategy ran $elapsed ms under a 5000 ms timeout")
    }

    @Test
    open fun `usage - reported usage equals the sum of every model call, repair turns included`() = runTest {
        val model = ConformanceModel(
            listOf("Sure, here it is.", validStructuredReply),
            usageOf = { call -> Usage(10 + call, 5 + 2 * call) },
        )
        val outcome = runStrategy(model)
        assertEquals(model.requests.size, model.usages.size)
        assertEquals(model.usages.fold(Usage()) { total, usage -> total + usage }, outcome.usage)
    }

    @Test
    open fun `structured output - an invalid reply is repaired without tools and an unknown key is rejected`() = runTest {
        val model = ConformanceModel(listOf("Sure, here it is.", validStructuredReply))
        runStrategy(model)
        val repairs = model.requests.filter { request ->
            (request.messages.lastOrNull() as? Message.User)?.text?.contains("no JSON object") == true
        }
        assertEquals(1, repairs.size)
        assertTrue(repairs.single().tools.isEmpty(), "the repair turn offered tools")

        val unknownKey = ConformanceModel(listOf(unknownKeyReply))
        val error = assertFailsWith<StructuredOutputException> { runStrategy(unknownKey) }
        assertEquals(StructuredOutputFailure.RepairsExhausted, error.kind)
        assertEquals(StructuredOutputFailure.Schema, error.causeKind)
    }

    @Test
    open fun `observation - hooks see every model call and every executed or rejected tool call`() = runTest {
        val observer = ConformanceObserver()
        val tools = orderTools(
            extra = {
                restrictTools("no-lookup") { request, _ ->
                    if (request.name == "lookup") ToolDecision.Deny("lookups are off") else ToolDecision.Allow
                }
            },
        )
        val model = ConformanceModel(
            listOf(validStructuredReply),
            toolCalls = listOf("create_order" to "chicken", "lookup" to "salt"),
        )
        runStrategy(model, tools, settings = { middleware { use(observer) } })
        assertEquals(model.requests.size, observer.modelCalls.get())
        val requested = model.toolCallsRequested
        assertTrue(requested.isNotEmpty(), "the strategy never offered its tools")
        assertEquals(requested.filter { it == "create_order" }, observer.toolCalls.toList())
        assertEquals(executed.size, observer.toolCalls.size)
        assertEquals(requested.filter { it == "lookup" }, observer.rejected.toList())
        assertTrue(observer.ends.isNotEmpty())
        observer.ends.forEach { assertIs<RunEnd.Completed>(it) }
    }

    @Test
    open fun `observation - afterAgent sees RunEnd Completed, Failed and Cancelled for the run that ended that way`() = runTest {
        val completed = ConformanceObserver()
        runStrategy(ConformanceModel(listOf(validStructuredReply)), settings = { middleware { use(completed) } })
        assertTrue(completed.ends.isNotEmpty())
        completed.ends.forEach { assertIs<RunEnd.Completed>(it) }

        val failed = ConformanceObserver()
        val failing = ConformanceModel(listOf(validStructuredReply)) { call ->
            if (call == 2) throw ProviderException(400, "bad request")
        }
        assertFailsWith<ProviderException> { runStrategy(failing, settings = { middleware { use(failed) } }) }
        assertTrue(failed.ends.size > scopeEnds)
        failed.ends.takeLast(1 + scopeEnds).forEach { assertIs<ProviderException>(assertIs<RunEnd.Failed>(it).error) }
        failed.ends.dropLast(1 + scopeEnds).forEach { assertIs<RunEnd.Completed>(it) }

        val cancelled = ConformanceObserver()
        val started = CompletableDeferred<Unit>()
        val hanging = ConformanceModel(listOf(validStructuredReply)) { call ->
            if (call == 2) {
                started.complete(Unit)
                awaitCancellation()
            }
        }
        val job = async { runStrategy(hanging, settings = { middleware { use(cancelled) } }) }
        started.await()
        job.cancel()
        assertFailsWith<CancellationException> { job.await() }
        advanceUntilIdle()
        assertTrue(cancelled.ends.size > scopeEnds)
        cancelled.ends.takeLast(1 + scopeEnds).forEach { assertEquals(RunEnd.Cancelled, it) }
        cancelled.ends.dropLast(1 + scopeEnds).forEach { assertIs<RunEnd.Completed>(it) }
    }
}
