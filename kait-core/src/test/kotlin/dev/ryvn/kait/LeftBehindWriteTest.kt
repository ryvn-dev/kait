@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes

/**
 * A `wrapToolCall` middleware runs its handler in a scope of its own and ends before the handler does: the write may
 * still take effect, so its outcome is unknown to everyone who is told of it, whatever the middleware returned or threw.
 */
class LeftBehindWriteTest {
    @Serializable
    private data class Payment(val order: String)

    private val step = StepKey("tool-call:0:0", 0)
    private val owner = TurnOwner(principal = "alice", tenant = "acme")
    private val clock = TestClock(Instant.now())
    private val store = InMemoryExecutionStore(clock = clock)
    private val elsewhere = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val payments = AtomicInteger()

    /** Completed once the handler runs; the handler returns once [finish] completes. */
    private var entered = CompletableDeferred<Unit>()
    private var finish = CompletableDeferred<Unit>()
    private var left: Deferred<ToolResult>? = null

    /** What a middleware outside the one that leaves its handler behind saw: an outcome, or what was thrown. */
    private val outside = CopyOnWriteArrayList<Any>()

    /** What the model read as the payment's result. */
    private val read = CopyOnWriteArrayList<String>()

    @AfterEach
    fun stop() = elsewhere.cancel()

    private fun model() = FakeModel { request ->
        val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
        if (output == null) {
            ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "pay", arguments))))
        } else {
            read += output.text
            ModelResponse(Message.Assistant("done"))
        }
    }

    private val arguments = buildJsonObject { put("order", "order-7") }

    private fun <C> around(wrap: suspend (suspend () -> ToolResult) -> ToolResult) = object : AgentMiddleware<C> {
        override suspend fun wrapToolCall(
            request: ToolCallRequest,
            context: C,
            handler: suspend (ToolCallRequest) -> ToolResult,
        ): ToolResult = wrap { handler(request) }
    }

    private val watching = around<Unit> { next ->
        val seen = runCatching { next() }
        outside += seen.fold({ it.outcome }, { it })
        seen.getOrThrow()
    }

    /** Leaves the handler running in [elsewhere] and ends as [end] says. */
    private fun <C> leaving(end: suspend (Deferred<ToolResult>) -> ToolResult) = around<C> { next ->
        val running = elsewhere.async { next() }.also { left = it }
        entered.await()
        end(running)
    }

    private fun agent(
        leaving: AgentMiddleware<Unit>,
        approval: Boolean = false,
        saved: ExecutionStore? = store,
        outermost: AgentMiddleware<Unit>? = null,
    ): Agent<Unit> = createAgent<Unit> {
        model = model()
        maxRetries = 0
        executionStore = saved
        middleware {
            outermost?.let(::use)
            use(watching)
            use(leaving)
        }
        tools {
            val pay: suspend (Payment, Unit, String) -> String = { _, _, _ ->
                payments.incrementAndGet()
                entered.complete(Unit)
                finish.await()
                "paid"
            }
            if (approval) {
                writeTool<Payment>(
                    "pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> "pay:${input.order}" },
                    approval = requireApproval(
                        principal = { _, _ -> "alice" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "order@1" },
                        approvers = { _, by -> by.startsWith("manager") }, expiresIn = 30.minutes,
                    ),
                    handler = pay,
                )
            } else {
                writeTool<Payment>(
                    "pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> "pay:${input.order}" },
                    handler = pay,
                )
            }
        }
    }

    private fun again() {
        entered = CompletableDeferred()
        finish = CompletableDeferred()
        payments.set(0)
        outside.clear()
        read.clear()
    }

    /** Runs a turn, approving its payment when it waits for a person: the events of its tool call, and what it threw. */
    private suspend fun turn(paying: Agent<Unit>, runId: String): Pair<AgentEvent.ToolFinished, Throwable?> {
        val events = CopyOnWriteArrayList<TurnEvent>()
        val thrown = runCatching {
            paying.streamTurn("Pay", Unit, runId, owner = owner).collect { events += it }
            (events.last() as? Turn.AwaitingApproval)?.let { turn ->
                paying.streamResume(runId, Unit, owner, ApprovalDecision.approve(turn.approvals.single().approvalId, by = "manager-bob"))
                    .collect { events += it }
            }
        }.exceptionOrNull()
        return events.mapNotNull { (it as? TurnEvent.Progress)?.event as? AgentEvent.ToolFinished }.single() to thrown
    }

    private fun assertOpen(thrown: Throwable?, runId: String) = runBlocking {
        val conflict = assertIs<ExecutionConflictException>(thrown, "$runId: $thrown")
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, conflict.reason, runId)
        assertEquals(step, conflict.step, runId)
        assertUncertain(runId)
    }

    private suspend fun assertUncertain(runId: String) {
        assertStarted(runId)
        val record = store.runRecord(runId)
        val ends = record["events"]!!.jsonArray.mapNotNull { (it.jsonObject["outcome"] as? JsonPrimitive)?.contentOrNull }
        assertTrue("Unknown" in ends && "Failed" !in ends && "Completed" !in ends, "$runId: $record")
        assertEquals(1, record["summary"]!!.jsonObject["uncertain"]!!.jsonArray.size, "$runId: $record")
    }

    private suspend fun assertStarted(runId: String) {
        assertIs<StepRecord.Started>(store.loadRun(runId)!!.stepRecord(step), runId)
        assertEquals(RunStatus.Running, store.loadRun(runId)!!.run.status, runId)
    }

    /** Lets the handler that was left behind end, and waits until it did. */
    private suspend fun land() {
        finish.complete(Unit)
        left!!.join()
        assertEquals(1, payments.get())
    }

    @Test
    fun `a turn whose middleware returns while its write runs keeps the step started and tells the model the write may have landed`() = runBlocking {
        for (approval in listOf(false, true)) for (isError in listOf(false, true)) {
            again()
            val runId = "returned-$approval-$isError"
            val paying = agent(leaving { ToolResult("c1", "The payment took too long.", isError) }, approval)

            val (finished, thrown) = turn(paying, runId)

            assertEquals(ToolCallOutcome.Unknown, finished.outcome, runId)
            assertEquals(listOf<Any>(ToolCallOutcome.Unknown), outside, runId)
            assertTrue("may have taken effect" in read.single() && "pay:order-7" in read.single(), read.toString())
            assertOpen(thrown, runId)

            land()
            assertStarted(runId)
            clock.passWriteLeases()
            store.reconcileCompleted(runId, step, "paid, receipt 42")
            assertIs<Turn.Completed>(paying.resume(runId, Unit, owner), runId)
            assertEquals("paid, receipt 42", read.last(), runId)
            assertEquals(1, payments.get(), runId)
        }
    }

    private val breaks = mapOf<String, suspend (Deferred<ToolResult>) -> ToolResult>(
        "failure" to { throw IllegalStateException("the audit log is down") },
        "denial" to { throw ToolDeniedException("pay", "over the limit") },
        "time limit" to { running -> withTimeout(20.milliseconds) { running.await() } },
    )

    private fun assertCause(name: String, unknown: Throwable?) {
        assertIs<UnknownToolOutcomeException>(unknown, "$name: $unknown")
        assertEquals("pay:order-7", unknown.intentId, name)
        when (name) {
            "failure" -> assertEquals("the audit log is down", unknown.cause!!.message)
            "denial" -> assertIs<ToolDeniedException>(unknown.cause)
            else -> assertIs<TimeoutCancellationException>(unknown.cause)
        }
    }

    @Test
    fun `a turn whose middleware throws while its write runs says everywhere that the outcome is unknown`() = runBlocking {
        for ((name, end) in breaks) for (approval in listOf(false, true)) {
            again()
            val runId = "$name-$approval"

            val (finished, thrown) = turn(agent(leaving(end), approval), runId)

            assertEquals(ToolCallOutcome.Unknown, finished.outcome, runId)
            assertCause(name, outside.single() as Throwable)
            assertCause(name, thrown)
            assertUncertain(runId)
            land()
            assertStarted(runId)
        }
    }

    @Test
    fun `invoke and stream report a write left running as unknown`() = runBlocking {
        val returning = agent(leaving { ToolResult("c1", "queued") }, saved = null)
        val events = returning.stream("Pay", Unit).toList()
        assertEquals(ToolCallOutcome.Unknown, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome)
        assertTrue("may have taken effect" in read.single(), read.toString())
        land()

        for ((name, end) in breaks) {
            again()
            assertCause(name, runCatching { agent(leaving(end), saved = null).invoke("Pay", Unit) }.exceptionOrNull())
            land()
            again()
            val seen = CopyOnWriteArrayList<AgentEvent>()
            assertCause(name, runCatching { agent(leaving(end), saved = null).stream("Pay", Unit).collect { seen += it } }.exceptionOrNull())
            assertEquals(ToolCallOutcome.Unknown, seen.filterIsInstance<AgentEvent.ToolFinished>().single().outcome, name)
            assertCause(name, outside.single() as Throwable)
            land()
        }
    }

    @Test
    fun `an approval call and a durable step stay started over a write left running`() = runBlocking {
        suspend fun Agent<Unit>.attempt(runId: String): ApprovalCall = runScope(store, runId, Unit) {
            callAfterApproval(
                id = "pay", version = 1, toolName = "pay", arguments = arguments, principal = "alice", tenant = "acme",
                domainVersion = "order@1", expiresAt = Instant.now().plusSeconds(3_600),
            )
        }
        suspend fun approved(paying: Agent<Unit>, runId: String): Result<ApprovalCall> {
            val waiting = assertIs<ApprovalCall.Waiting>(paying.attempt(runId))
            store.decideApproval(runId, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
            return runCatching { paying.attempt(runId) }
        }
        val returning = agent(leaving { ToolResult("c1", "queued") }, approval = true)
        val told = assertIs<ApprovalCall.Done>(approved(returning, "returned").getOrThrow()).result
        assertEquals(ToolCallOutcome.Unknown, told.outcome)
        land()
        for ((name, end) in breaks) {
            again()
            assertCause(name, approved(agent(leaving(end), approval = true), name).exceptionOrNull())
            land()
        }
        for (runId in listOf("returned") + breaks.keys) {
            assertEquals(StepKey("pay", 1), store.loadRun(runId)!!.outcomeUnknown.single().step, runId)
        }

        again()
        val stepped = runCatching {
            agent(leaving { ToolResult("c1", "queued") }).runScope(store, "stepped", Unit) {
                durableStep<String>("book", 1, boundTo = "order-7") { tools.call(ToolCall("c1", "pay", arguments), 0, 0).text }
            }
        }.exceptionOrNull()
        assertIs<UnknownToolOutcomeException>(stepped, "$stepped")
        land()
        assertEquals(StepKey("book", 1), store.loadRun("stepped")!!.outcomeUnknown.single().step)
    }

    @Test
    fun `a write left running is not retried once its middleware ended`() = runBlocking {
        for (whileWaiting in listOf(false, true)) for (throws in listOf(false, true)) {
            again()
            val runId = "retry-$whileWaiting-$throws"
            val admitted = AtomicInteger()
            val retrying = CompletableDeferred<Unit>()
            val settled = CompletableDeferred<Unit>()
            val leaves = leaving<Unit> {
                if (whileWaiting) retrying.await()
                if (throws) throw IllegalStateException("the audit log is down") else ToolResult("c1", "queued")
            }
            val paying = createAgent<Unit> {
                model = model()
                maxRetries = 0
                executionStore = store
                middleware {
                    use(watching)
                    use(leaves)
                }
                tools {
                    writeTool<Payment>(
                        "pay", "Pays an order.",
                        allow = { _, _ ->
                            // Asked before the first attempt, and again before a retry.
                            if (admitted.incrementAndGet() > 1) {
                                retrying.complete(Unit)
                                settled.await()
                            }
                            ToolDecision.Allow
                        },
                        idempotencyKey = { input, _ -> "pay:${input.order}" },
                        retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.milliseconds),
                    ) { _, _, _ ->
                        payments.incrementAndGet()
                        entered.complete(Unit)
                        if (!whileWaiting) finish.await()
                        throw IOException("The answer was lost.")
                    }
                }
            }

            val (finished, _) = turn(paying, runId)
            settled.complete(Unit)
            finish.complete(Unit)
            left!!.join()

            assertEquals(ToolCallOutcome.Unknown, finished.outcome, runId)
            assertEquals(1, payments.get(), "$runId: the write ran again after its call was reported unknown")
            assertUncertain(runId)
        }
    }

    @Test
    fun `an attempt whose start is still being recorded when its middleware ends never runs`() = runBlocking {
        for (attempt in listOf(2, 1)) for (throws in listOf(false, true)) {
            again()
            val runId = "attempt-$attempt-$throws"
            val recording = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val slow = object : RunRecords by store {
                override suspend fun appendRunEvent(runId: String, eventId: String, event: JsonObject) {
                    val data = event["data"]!!.jsonObject
                    if (event["kind"] == JsonPrimitive("attempt.started") && data["target"] == JsonPrimitive("tool") && data["attempt"] == JsonPrimitive(attempt)) {
                        recording.complete(Unit)
                        release.await()
                    }
                    store.appendRunEvent(runId, eventId, event)
                }
            }
            val leaves = around<Unit> { next ->
                left = elsewhere.async { next() }
                recording.await()
                if (throws) throw IllegalStateException("the audit log is down") else ToolResult("c1", "queued")
            }
            val releasing = around<Unit> { next ->
                try {
                    next()
                } finally {
                    release.complete(Unit)
                    left!!.join()
                }
            }
            val paying = createAgent<Unit> {
                model = model()
                maxRetries = 0
                executionStore = slow
                middleware {
                    use(releasing)
                    use(leaves)
                }
                tools {
                    writeTool<Payment>(
                        "pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> "pay:${input.order}" },
                        retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.milliseconds),
                    ) { _, _, _ ->
                        payments.incrementAndGet()
                        throw IOException("The answer was lost.")
                    }
                }
            }

            val (finished, _) = turn(paying, runId)

            assertEquals(ToolCallOutcome.Unknown, finished.outcome, runId)
            assertEquals(attempt - 1, payments.get(), "$runId: the write ran after its call was reported unknown")
            assertUncertain(runId)
        }
    }

    @Test
    fun `a handler that ended before its middleware did keeps its own outcome`() = runBlocking<Unit> {
        val paying = agent(
            leaving { running ->
                finish.complete(Unit)
                running.await()
                ToolResult("c1", "Error: too long", isError = true)
            },
        )

        val (finished, thrown) = turn(paying, "r1")

        assertEquals(null, thrown)
        assertEquals(ToolCallOutcome.Completed, finished.outcome)
        assertIs<StepRecord.Completed>(store.loadRun("r1")!!.stepRecord(step))
    }

    @Test
    fun `a handler whose start is still being recorded when its middleware ends never runs, and the call stays failed`() = runBlocking {
        val starting = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val slow = object : ExecutionStore by store {
            override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
                starting.complete(Unit)
                release.await()
                return store.startStep(runId, step, intent, expectedVersion)
            }
        }
        val leaves = around<Unit> { next ->
            left = elsewhere.async { next() }
            starting.await()
            ToolResult("c1", "The payment took too long.", isError = true)
        }
        val releasing = around<Unit> { next ->
            next().also {
                release.complete(Unit)
                left!!.join()
            }
        }
        val paying = createAgent<Unit> {
            model = model()
            executionStore = slow
            middleware {
                use(releasing)
                use(watching)
                use(leaves)
            }
            tools {
                writeTool<Payment>(
                    "pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> "pay:${input.order}" },
                ) { _, _, _ ->
                    payments.incrementAndGet()
                    "paid"
                }
            }
        }

        val (finished, _) = turn(paying, "r1")

        assertEquals(0, payments.get(), "the write ran after its call was reported failed")
        assertEquals(ToolCallOutcome.Failed, finished.outcome)
        assertEquals(listOf<Any>(ToolCallOutcome.Failed), outside)
    }

    @Test
    fun `a step whose start is recorded once its middleware ended is ended as failed`() = runBlocking {
        for (approval in listOf(false, true)) {
            again()
            val starting = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val slow = object : ExecutionStore by store {
                override suspend fun startStep(runId: String, step: StepKey, intent: JsonElement, expectedVersion: Long): Long {
                    starting.complete(Unit)
                    release.await()
                    return store.startStep(runId, step, intent, expectedVersion)
                }
            }
            val leaves = around<Unit> { next ->
                left = elsewhere.async { next() }
                starting.await()
                ToolResult("c1", "The payment took too long.", isError = true)
            }
            val releasing = around<Unit> { next ->
                next().also {
                    release.complete(Unit)
                    left!!.join()
                }
            }
            val runId = "late-$approval"

            val (finished, thrown) = turn(agent(leaves, approval, slow, releasing), runId)

            assertEquals(listOf(0, ToolCallOutcome.Failed), listOf(payments.get(), finished.outcome), runId)
            val recorded = store.loadRun(runId)!!.stepRecord(step)
            val end = assertIs<StepRecord.Failed>(recorded, "$runId: $recorded").error.jsonObject
            assertEquals("failed", (end["outcome"] as JsonPrimitive).content, runId)
            assertEquals(null, thrown, runId)
            assertEquals(RunStatus.Finished, store.loadRun(runId)!!.run.status, runId)
        }
    }
}
