@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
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
                ToolDecision.Allow
            }
            val pay: suspend (TimedPayment, Unit, String) -> String = { _, _, key ->
                keys += key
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

    private suspend fun events(store: JdbcExecutionStore, runId: String): List<String> =
        store.runRecord(runId)["events"]!!.jsonArray.map { it.jsonObject["kind"]!!.jsonPrimitive.content }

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
        val paused = assertIs<Turn.AwaitingApproval>(agent.start("Pay order 7", Unit, runId, owner = owner))
        val approval = paused.approvals.single().approvalId
        val before = admissions.get()
        val turn = agent.resume(runId, Unit, owner, ApprovalDecision.approve(approval, by = "manager-bob"))
        return turn to admissions.get() - before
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
}
