@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.ToolDeniedException
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.ToolRetryPolicy
import dev.ryvn.kait.ToolTimeoutException
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.records.RunRecordsReplayExtension
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.store.jdbc.undertest.ALSO_WITH_CODEC
import dev.ryvn.kait.store.jdbc.undertest.JdbcExecutionStore
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

@Serializable
data class TimedPayment(val order: String)

/**
 * A write tool bounded by toolCallTimeout over a database store: one that runs over without Transient takes effect at
 * most once and leaves its step started with an unknown outcome, and one retried after definite failures uses its one
 * approval and its one key for every attempt.
 */
@Tag(ALSO_WITH_CODEC)
abstract class JdbcToolCallTimeoutTest {
    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    /** A new data source over the same database on every call, as a separate process would open. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val clock = Clock.fixed(Instant.parse("2026-01-05T10:00:00Z"), ZoneOffset.UTC)
    private val owner = TurnOwner(principal = "alice", tenant = "acme")
    private val step = StepKey("tool-call:0:0", 0)
    private val ledger = AtomicInteger()
    private val admissions = AtomicInteger()
    private val keys = CopyOnWriteArrayList<String>()
    private val inputs = CopyOnWriteArrayList<TimedPayment>()

    @BeforeEach
    fun createTables() = runTest {
        prepareStorage()
        JdbcExecutionStore(newDataSource(), dialect, tablePrefix, clock).createSchema()
    }

    @AfterEach
    fun dropTables() {
        disposeStorage()
    }

    // Store calls run on the test's scheduler, so virtual time does not move while the database answers.
    private fun TestScope.store(): JdbcExecutionStore =
        JdbcExecutionStore(newDataSource(), dialect, tablePrefix, clock, StandardTestDispatcher(testScheduler))
            .also { RunRecordsReplayExtension.advance = testScheduler::runCurrent }

    private fun agent(
        store: JdbcExecutionStore,
        retry: ToolRetryPolicy,
        needsPerson: Boolean,
        allows: () -> Boolean = { true },
        handler: suspend (attempt: Int) -> String,
    ): Agent<Unit> = createAgent<Unit> {
        model = FakeModel { request ->
            if (request.messages.none { it is Message.ToolOutput }) {
                val pay = ToolCall("c1", "pay", buildJsonObject { put("order", "order-7") })
                ModelResponse(Message.Assistant("", listOf(pay)), finishReason = FinishReason.ToolCalls)
            } else {
                ModelResponse(Message.Assistant("done"))
            }
        }
        maxRetries = 0
        executionStore = store
        throwOnToolError = true
        toolCallTimeout = 20.milliseconds
        tools {
            val allow: suspend (TimedPayment, Unit) -> ToolDecision = { _, _ ->
                admissions.incrementAndGet()
                if (allows()) ToolDecision.Allow else ToolDecision.Deny("payments are closed")
            }
            val pay: suspend (TimedPayment, Unit, String) -> String = { input, _, key ->
                keys += key
                inputs += input
                handler(keys.size)
            }
            if (needsPerson) {
                writeTool<TimedPayment>(
                    "pay", "Pay an order", allow, { input, _ -> "pay:${input.order}" },
                    approval = requireApproval(
                        principal = { _, _ -> "alice" },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { input, _ -> "order@${input.order}" },
                        approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                        expiresIn = 30.minutes,
                    ),
                    retry = retry,
                    handler = pay,
                )
            } else {
                writeTool<TimedPayment>("pay", "Pay an order", allow, { input, _ -> "pay:${input.order}" }, retry = retry, handler = pay)
            }
        }
    }

    private suspend fun recorded(store: JdbcExecutionStore, runId: String): List<JsonObject> =
        store.runRecord(runId)["events"]!!.jsonArray.map { it.jsonObject }

    private suspend fun events(store: JdbcExecutionStore, runId: String): List<String> =
        recorded(store, runId).map { it.text("kind")!! }

    private fun JsonObject.text(field: String): String? = this[field]?.jsonPrimitive?.content

    @Test
    fun `writeTimeout - a write without Transient that runs over takes effect once, ends unknown and stays started`() = runTest {
        val store = store()
        val agent = agent(store, ToolRetryPolicy.Never, needsPerson = false) {
            ledger.incrementAndGet()
            try {
                delay(1.seconds)
            } catch (_: CancellationException) {
                return@agent "paid late"
            }
            "paid"
        }

        val unknown = assertFailsWith<UnknownToolOutcomeException> { agent.start("Pay order 7", Unit, "write-timeout", owner = owner) }

        assertEquals("KAIT-E123", unknown.code)
        assertEquals("pay:order-7", unknown.intentId)
        assertEquals("KAIT-E113", assertIs<ToolTimeoutException>(unknown.cause).code)
        assertEquals(1, ledger.get())
        assertEquals(listOf("pay:order-7"), keys)
        val fresh = store()
        assertIs<StepRecord.Started>(fresh.loadRun("write-timeout")!!.stepRecord(step))
        assertEquals(RunStatus.Running, fresh.loadRun("write-timeout")!!.run.status)
        assertEquals(0, events(fresh, "write-timeout").count { it == "retry.scheduled" })
    }

    /** Pauses [runId] for approval, approves it and resumes it; returns how often `allow` ran during the resume. */
    private suspend fun TestScope.approvedPayment(runId: String, failures: Int): Pair<Turn, Int> {
        keys.clear()
        ledger.set(0)
        val agent = agent(store(), ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 10.milliseconds), needsPerson = true) { attempt ->
            if (attempt <= failures) throw ToolException("pay", "the payment service refused the request; nothing was charged")
            ledger.incrementAndGet()
            "paid"
        }
        val approval = askedApproval(agent, runId)
        val before = admissions.get()
        val turn = agent.resume(runId, Unit, owner, approval)
        return turn to admissions.get() - before
    }

    /** Starts the turn, which pauses for its approval, and returns the manager's yes to it. */
    private suspend fun askedApproval(agent: Agent<Unit>, runId: String): ApprovalDecision {
        val paused = assertIs<Turn.AwaitingApproval>(agent.start("Pay order 7", Unit, runId, owner = owner))
        return ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob")
    }

    @Test
    fun `definiteFailure - a write that fails twice without effect and then lands uses one approval and one key`() = runTest {
        val (_, allowedOnce) = approvedPayment("definite-once", failures = 0)
        val (turn, allowedRetried) = approvedPayment("definite", failures = 2)

        val done = assertIs<Turn.Completed>(turn)
        assertEquals("paid", done.result.messages.filterIsInstance<Message.ToolOutput>().single().text)
        assertEquals(1, ledger.get())
        assertEquals(List(3) { "pay:order-7" }, keys)
        assertEquals(allowedOnce + 2, allowedRetried, "each of the two retries is admitted again, once")
        val fresh = store()
        assertIs<StepRecord.Completed>(fresh.loadRun("definite")!!.stepRecord(step))
        val kinds = events(fresh, "definite")
        assertEquals(1, kinds.count { it == "approval.used" }, kinds.toString())
        assertEquals(2, kinds.count { it == "retry.scheduled" }, kinds.toString())
    }

    @Test
    fun `writeTimeout - an approved write that ran over is sent again as the same operation under its one approval`() = runTest {
        val agent = agent(store(), ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 10.milliseconds), needsPerson = true) { attempt ->
            ledger.incrementAndGet()
            if (attempt == 1) delay(1.seconds)
            "paid"
        }

        val turn = agent.resume("timed-out", Unit, owner, askedApproval(agent, "timed-out"))

        assertIs<Turn.Completed>(turn)
        assertEquals(2, ledger.get())
        assertEquals(List(2) { "pay:order-7" }, keys)
        assertEquals(List(2) { TimedPayment("order-7") }, inputs)
        val fresh = store()
        assertIs<StepRecord.Completed>(fresh.loadRun("timed-out")!!.stepRecord(step))
        val events = recorded(fresh, "timed-out")
        assertEquals("KAIT-E113", events.single { it.text("kind") == "attempt.failed" }.text("code"))
        val attempts = events.filter { it.text("kind") == "attempt.started" && it.text("target") == "tool" }
        assertEquals(listOf("1", "2"), attempts.map { it.text("attempt") })
        val started = events.single { it.text("kind") == "step.started" }
        assertEquals(setOf(started.text("call")), attempts.map { it.text("call") }.toSet())
        assertEquals(setOf(started.text("op")), events.mapNotNull { it.text("op") }.toSet())
        assertEquals(1, events.count { it.text("kind") == "approval.used" }, events.toString())
    }

    @Test
    fun `definiteFailure - a retry that is no longer allowed runs no handler, and its approval is spent for good`() = runTest {
        val retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 10.milliseconds)
        val refusing = agent(store(), retry, needsPerson = true, allows = { keys.isEmpty() }) {
            throw ToolException("pay", "the payment service refused the request; nothing was charged")
        }
        val approval = askedApproval(refusing, "refused-retry")

        assertFailsWith<ToolDeniedException> { refusing.resume("refused-retry", Unit, owner, approval) }

        assertEquals(listOf("pay:order-7"), keys)
        assertEquals(1, events(store(), "refused-retry").count { it == "retry.scheduled" })
        val allowing = agent(store(), retry, needsPerson = true) { ledger.incrementAndGet(); "paid" }
        val finished = assertFailsWith<ExecutionConflictException> { allowing.resume("refused-retry", Unit, owner, approval) }
        assertEquals(ExecutionConflictReason.RunFinished, finished.reason)
        assertEquals(0, ledger.get())
        assertEquals(listOf("pay:order-7"), keys)
        val fresh = store()
        val failed = assertIs<StepRecord.Failed>(fresh.loadRun("refused-retry")!!.stepRecord(step))
        assertTrue("payments are closed" in failed.error.toString(), failed.error.toString())
        val kinds = events(fresh, "refused-retry")
        assertEquals(1, kinds.count { it == "approval.used" }, kinds.toString())
        assertEquals(1, kinds.count { it == "approval.requested" }, kinds.toString())
    }
}
