@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.store.jdbc

import dev.ryvn.kait.Agent
import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolCall
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.finishExpiredTurns
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** A paused turn resumed by a fresh agent over a fresh store on the same database, as another process would. */
abstract class JdbcTurnResumeTest {

    protected abstract val dialect: JdbcDialect

    protected abstract val tablePrefix: String

    /** A new data source over the same database on every call, as a separate process would open. */
    protected abstract fun newDataSource(): DataSource

    protected open fun prepareStorage() {}

    protected open fun disposeStorage() {}

    private val clock = TurnClock(Instant.parse("2026-01-05T10:00:00Z"))
    private val booked = CopyOnWriteArrayList<String>()
    private val next = AtomicInteger()
    private val script = listOf(
        ModelResponse(
            Message.Assistant(
                "",
                listOf(
                    ToolCall("c1", "create_booking", buildJsonObject { put("hotel", "hotel-1"); put("price", 200) }),
                    ToolCall("c2", "find_hotels", buildJsonObject { put("city", "Lisbon") }),
                    ToolCall("c3", "create_booking", buildJsonObject { put("hotel", "hotel-2"); put("price", 300) }),
                ),
            ),
            finishReason = FinishReason.ToolCalls,
        ),
    )

    @BeforeEach
    fun createTables(): Unit = runBlocking {
        prepareStorage()
        JdbcExecutionStore(newDataSource(), dialect, tablePrefix, clock).createSchema()
    }

    @AfterEach
    fun dropTables() {
        disposeStorage()
    }

    private fun process(): JdbcExecutionStore = JdbcExecutionStore(newDataSource(), dialect, tablePrefix, clock)

    private fun model(): ChatModel = FakeModel { _ ->
        script.getOrElse(next.getAndIncrement()) { ModelResponse(Message.Assistant("done")) }
    }

    private fun agent(store: JdbcExecutionStore): Agent<String> = createAgent<String> {
        model = model()
        executionStore = store
        tools {
            readTool<TurnSearch>("find_hotels", "Find hotels in a city") { _ -> "hotel-1, hotel-2" }
            writeTool<TurnBooking>(
                "create_booking",
                "Book a hotel at the quoted price",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { request, principal -> "book:$principal:${request.hotel}" },
                approval = requireApproval(
                    principal = { _, principal -> principal },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { request, _ -> "quote@${request.price}" },
                    approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                    expiresIn = 30.minutes,
                ),
            ) { request, _, _ ->
                booked += request.hotel
                "booked ${request.hotel}"
            }
        }
    }

    private val owner = TurnOwner(principal = "alice", tenant = "acme")

    @Test
    fun `a turn paused in one process is decided and finished in another, each write once`(): Unit = runBlocking {
        val paused = assertIs<Turn.AwaitingApproval>(agent(process()).start("Book both", context = "alice", runId = "turn-1", owner = owner))
        assertEquals(listOf("c1", "c3"), paused.approvals.map { it.toolCallId })
        assertEquals(RunStatus.Waiting, process().loadRun("turn-1")!!.run.status)
        val (first, second) = paused.approvals.map { it.approvalId }

        val refused = assertFailsWith<ExecutionConflictException> {
            agent(process()).resume("turn-1", "alice", owner, ApprovalDecision.approve(first, by = "intern"))
        }
        assertEquals(ExecutionConflictReason.ApproverRefused, refused.reason)
        val done = assertIs<Turn.Completed>(
            agent(process()).resume(
                "turn-1", "alice", owner, ApprovalDecision.approve(first, by = "manager-bob"), ApprovalDecision.reject(second, by = "manager-bob", message = "One is enough"),
            ),
        )

        assertEquals(listOf("hotel-1"), booked)
        val outputs = done.result.messages.filterIsInstance<Message.ToolOutput>()
        assertEquals(listOf("c1", "c2", "c3"), outputs.map { it.toolCallId })
        assertEquals(listOf("booked hotel-1", "hotel-1, hotel-2"), outputs.take(2).map { it.text })
        assertTrue("One is enough" in outputs[2].text, outputs[2].text)
        assertEquals(ApprovalState.Denied, process().loadApproval("turn-1", second)!!.state)
        assertEquals(RunStatus.Finished, process().loadRun("turn-1")!!.run.status)
        val again = assertFailsWith<ExecutionConflictException> { agent(process()).resume("turn-1", "alice", owner) }
        assertEquals(ExecutionConflictReason.RunFinished, again.reason)
        assertEquals(listOf("hotel-1"), booked)
    }

    @Test
    fun `two processes sweeping at once finish each expired turn once, and leave the live one to be decided`(): Unit = runBlocking {
        listOf("turn-1", "turn-2", "turn-3").forEach { runId ->
            next.set(0)
            assertIs<Turn.AwaitingApproval>(agent(process()).start("Book both", context = "alice", runId = runId, owner = owner))
        }
        clock.now = Instant.parse("2026-01-05T10:20:00Z")
        next.set(0)
        val live = assertIs<Turn.AwaitingApproval>(agent(process()).start("Book both", context = "alice", runId = "turn-4", owner = owner))
        clock.now = Instant.parse("2026-01-05T10:40:00Z")

        val swept = withContext(Dispatchers.Default) {
            listOf(process(), process()).map { store -> async { store.finishExpiredTurns(grace = 5.minutes) } }.awaitAll()
        }

        assertEquals(listOf("turn-1", "turn-2", "turn-3"), swept.flatten().sorted())
        assertEquals(setOf("turn-4"), process().listApprovals(limit = 10, principal = "alice").map { it.binding.runId }.toSet())
        val finished = assertFailsWith<ExecutionConflictException> { agent(process()).resume("turn-1", "alice", owner) }
        assertEquals(ExecutionConflictReason.RunFinished, finished.reason)
        val (first, second) = live.approvals.map { it.approvalId }
        next.set(1)
        assertIs<Turn.Completed>(
            agent(process()).resume(
                "turn-4", "alice", owner, ApprovalDecision.approve(first, by = "manager-bob"), ApprovalDecision.approve(second, by = "manager-bob"),
            ),
        )
        assertEquals(listOf("hotel-1", "hotel-2"), booked)
    }

    /** An agent whose model asks to pay [amount], spelled as given, once, and whose write needs a person. */
    private fun payingAgent(amount: String): Agent<String> = createAgent<String> {
        model = FakeModel { request ->
            if (request.messages.any { it is Message.ToolOutput }) {
                ModelResponse(Message.Assistant("done"))
            } else {
                ModelResponse(
                    Message.Assistant("", listOf(ToolCall("p1", "pay", payment(amount)))), finishReason = FinishReason.ToolCalls,
                )
            }
        }
        executionStore = process()
        tools {
            externalTool(
                "pay", "Pay an amount", buildJsonObject { put("type", "object") },
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, principal -> "pay:$principal" },
                approval = requireApproval(
                    principal = { _, principal -> principal },
                    tenant = { _, _ -> "acme" },
                    domainVersion = { _, _ -> "invoice@1" },
                    approvers = { _, decidedBy -> decidedBy.startsWith("manager-") },
                    expiresIn = 30.minutes,
                ),
            ) { arguments, _, _ ->
                booked += arguments.toString()
                "paid"
            }
        }
    }

    private fun payment(amount: String): JsonObject = Json.parseToJsonElement("""{"to":"shop","amount":$amount}""").jsonObject

    @Test
    fun `a payment approved in another process runs once with the digits the person approved`(): Unit = runBlocking {
        for (amount in AMOUNTS) {
            booked.clear()
            val runId = "paid-$amount"
            val paused = assertIs<Turn.AwaitingApproval>(payingAgent(amount).start("Pay it", context = "alice", runId = runId, owner = owner))
            val shown = payingAgent(amount).pendingApprovals(runId, owner).single()
            assertEquals(payment(amount).toString(), shown.arguments.toString())

            assertIs<Turn.Completed>(
                payingAgent(amount).resume(runId, "alice", owner, ApprovalDecision.approve(paused.approvals.single().approvalId, by = "manager-bob")),
            )

            assertEquals(listOf(payment(amount).toString()), booked.toList())
            assertEquals(ApprovalState.Approved, process().loadApproval(runId, shown.approvalId)!!.state)
        }
    }

    @Test
    fun `a payment rejected in another process ends the turn however its amount is written`(): Unit = runBlocking {
        for (amount in AMOUNTS) {
            val runId = "rejected-$amount"
            val paused = assertIs<Turn.AwaitingApproval>(payingAgent(amount).start("Pay it", context = "alice", runId = runId, owner = owner))

            val done = assertIs<Turn.Completed>(
                payingAgent(amount).resume(
                    runId, "alice", owner,
                    ApprovalDecision.reject(paused.approvals.single().approvalId, by = "manager-bob", message = "Too much"),
                ),
            )

            assertTrue("Too much" in done.result.messages.filterIsInstance<Message.ToolOutput>().single().text)
            assertEquals(RunStatus.Finished, process().loadRun(runId)!!.run.status)
        }
        assertEquals(emptyList(), booked.toList())
    }

    private companion object {
        /** Spellings of a JSON number that a double, or a double's own spelling, does not keep, and two that it does. */
        val AMOUNTS = listOf(
            "100", "19.9", "19.90", "100.00", "1e2", "0.123456789012345678", "9007199254740993", "123456789012345678901234567890",
        )
    }
}

private class TurnClock(@Volatile var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC

    override fun withZone(zone: ZoneId?): Clock = this

    override fun instant(): Instant = now
}

@Serializable
private data class TurnSearch(val city: String)

@Serializable
private data class TurnBooking(val hotel: String, val price: Int)
