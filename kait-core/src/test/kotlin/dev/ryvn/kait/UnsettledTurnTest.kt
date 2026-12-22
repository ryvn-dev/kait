@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryCheckpointer
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

/**
 * A turn that comes to its end while a write of it is still started is not finished: it says which step has no known
 * outcome, keeps the state a reconciler and a resume need, and ends once that step is settled.
 */
class UnsettledTurnTest {
    @Serializable
    private data class Payment(val order: String)

    private val step = StepKey("tool-call:0:0", 0)
    private val owner = TurnOwner(principal = "alice", tenant = "acme")
    private val store = InMemoryExecutionStore()
    private var payments = 0

    /** Every end the application's afterAgent hook was told of. */
    private val ends = mutableListOf<RunEnd>()

    /** What the model read as the payment's result, for each request that held one. */
    private val read = mutableListOf<String>()

    private val watching = object : AgentMiddleware<Unit> {
        override suspend fun afterAgent(state: AgentState, end: RunEnd, context: Unit): AgentState = state.also { ends += end }
    }

    /** Asks for the payment, then does what [then] says with its result. */
    private fun payingModel(then: () -> ModelResponse = { ModelResponse(Message.Assistant("done")) }) = FakeModel { request ->
        val output = request.messages.filterIsInstance<Message.ToolOutput>().lastOrNull()
        if (output == null) {
            ModelResponse(Message.Assistant("", listOf(ToolCall("c1", "pay", buildJsonObject { put("order", "order-7") }))))
        } else {
            read += output.text
            then()
        }
    }

    private fun agent(
        asked: ChatModel = payingModel(),
        history: Checkpointer? = null,
        throwing: Boolean = false,
        approval: Boolean = false,
        around: AgentMiddleware<Unit>? = null,
        saved: ExecutionStore = store,
        pay: () -> String,
    ): Agent<Unit> = createAgent<Unit> {
        model = asked
        maxRetries = 0
        executionStore = saved
        checkpointer = history
        throwOnToolError = throwing
        middleware {
            use(watching)
            around?.let { use(it) }
        }
        tools {
            if (approval) {
                writeTool<Payment>(
                    "pay", "Pays an order.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "pay:${input.order}" },
                    approval = requireApproval(
                        principal = { _, _ -> "alice" }, tenant = { _, _ -> "acme" }, domainVersion = { _, _ -> "order@1" },
                        approvers = { _, by -> by.startsWith("manager") }, expiresIn = 30.minutes,
                    ),
                ) { _, _, _ ->
                    payments++
                    pay()
                }
            } else {
                writeTool<Payment>(
                    "pay", "Pays an order.",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { input, _ -> "pay:${input.order}" },
                ) { _, _, _ ->
                    payments++
                    pay()
                }
            }
        }
    }

    private suspend fun stored(runId: String = "r1"): StoredRun = store.loadRun(runId)!!

    /** The failure of a turn left open for its started payment: KAIT-E126 naming the run and the step. */
    private fun assertUnsettled(thrown: Throwable?, runId: String = "r1"): ExecutionConflictException {
        val conflict = assertIs<ExecutionConflictException>(thrown, "$thrown")
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, conflict.reason)
        assertEquals(runId, conflict.runId)
        assertEquals(step, conflict.step)
        assertEquals(RunOutcome.UnknownOutcome, conflict.outcome)
        return conflict
    }

    @Test
    fun `an answered turn whose write has an unknown outcome stays open until the write is reconciled`() = runBlocking {
        val history = InMemoryCheckpointer()
        val paying = agent(history = history) { throw IOException("connection reset") }

        val thrown = runCatching { paying.start("Pay", Unit, "r1", "t1", owner = null) }.exceptionOrNull()

        assertUnsettled(thrown)
        assertEquals(RunStatus.Running, stored().run.status)
        assertIs<StepRecord.Started>(stored().stepRecord(step))
        assertEquals(emptyList(), history.load("t1"), "no answer is saved for a turn that did not end")
        assertIs<RunEnd.Failed>(ends.single())

        store.reconcileCompleted("r1", step, "paid order-7, receipt 42")
        val turn = assertIs<Turn.Completed>(paying.resume("r1", Unit, owner = null))

        assertEquals("done", turn.result.text)
        assertEquals("paid order-7, receipt 42", read.last())
        assertEquals(1, payments)
        assertEquals(RunStatus.Finished, stored().run.status)
        assertEquals("done", assertIs<Message.Assistant>(history.load("t1").last()).text)
    }

    @Test
    fun `a turn that fails for good while a write has an unknown outcome stays open and names both`() = runBlocking {
        var refusing = true
        val paying = agent(payingModel { if (refusing) throw ProviderException(400, "bad request") else ModelResponse(Message.Assistant("done")) }) {
            throw IOException("connection reset")
        }

        val conflict = assertUnsettled(runCatching { paying.start("Pay", Unit, "r1", owner = null) }.exceptionOrNull())

        assertEquals(400, assertIs<ProviderException>(conflict.suppressed.single()).statusCode)
        assertEquals(RunStatus.Running, stored().run.status)

        refusing = false
        store.reconcileFailed("r1", step, "the bank has no such payment")
        assertIs<Turn.Completed>(paying.resume("r1", Unit, owner = null))
        assertEquals("the bank has no such payment", read.last())
        assertEquals(1, payments)
        assertEquals(RunStatus.Finished, stored().run.status)
    }

    @Test
    fun `a write whose handler says nothing took effect is recorded failed when the agent throws tool errors, as when it does not`() = runBlocking {
        val failures = mapOf(
            "tool" to { ToolException("pay", "the card was refused") },
            "denied" to { ToolDeniedException("pay", "over the limit") },
        )
        for ((name, failure) in failures) {
            for (approval in listOf(false, true)) {
                suspend fun run(runId: String, throwing: Boolean): Throwable? {
                    val paying = agent(throwing = throwing, approval = approval) { throw failure() }
                    return runCatching {
                        val turn = paying.start("Pay", Unit, runId, owner = owner)
                        if (turn is Turn.AwaitingApproval) {
                            paying.resume(runId, Unit, owner, ApprovalDecision.approve(turn.approvals.single().approvalId, by = "manager-bob"))
                        }
                    }.exceptionOrNull()
                }
                fun error(runId: String): JsonElement =
                    assertIs<StepRecord.Failed>(runBlocking { stored(runId) }.stepRecord(step), runId).error

                val returned = "$name-$approval-returned"
                val thrown = "$name-$approval-thrown"
                assertEquals(null, run(returned, throwing = false), returned)
                assertEquals(failure()::class, run(thrown, throwing = true)!!::class, thrown)

                assertEquals(error(returned), error(thrown), thrown)
                assertEquals(RunStatus.Finished, stored(returned).run.status, returned)
                assertEquals(RunStatus.Finished, stored(thrown).run.status, thrown)
            }
        }
    }

    @Test
    fun `a write whose handler threw a configuration error is recorded failed`() = runBlocking {
        for (throwing in listOf(false, true)) {
            val paying = agent(throwing = throwing) { throw KaitConfigurationException("KAIT-E299", "no account is configured") }

            assertFailsWith<KaitConfigurationException> { paying.start("Pay", Unit, "r-$throwing", owner = null) }

            val failed = assertIs<StepRecord.Failed>(stored("r-$throwing").stepRecord(step))
            assertEquals(JsonPrimitive("failed"), failed.error.jsonObject["outcome"])
            assertEquals(RunStatus.Finished, stored("r-$throwing").run.status)
        }
    }

    @Test
    fun `a write that completed under a middleware that throws after it stays started and the turn stays open`() = runBlocking {
        for (throwing in listOf(false, true)) {
            val runId = "r-$throwing"
            var broken = true
            val breaking = object : AgentMiddleware<Unit> {
                override suspend fun wrapToolCall(
                    request: ToolCallRequest,
                    context: Unit,
                    handler: suspend (ToolCallRequest) -> ToolResult,
                ): ToolResult = handler(request).also { if (broken) throw IllegalStateException("the audit log is down") }
            }
            payments = 0
            val paying = agent(throwing = throwing, around = breaking) { "paid" }

            val conflict = assertUnsettled(runCatching { paying.start("Pay", Unit, runId, owner = null) }.exceptionOrNull(), runId)

            assertEquals("the audit log is down", conflict.suppressed.single().message)
            assertEquals(RunStatus.Running, stored(runId).run.status)
            broken = false
            store.reconcileCompleted(runId, step, "paid order-7")
            assertIs<Turn.Completed>(paying.resume(runId, Unit, owner = null))
            assertEquals("paid order-7", read.last())
            assertEquals(1, payments)
        }
    }

    @Test
    fun `a definite failure the store does not take leaves the step started and the turn open`() = runBlocking {
        var down = true
        val failing = object : ExecutionStore by store {
            override suspend fun failStep(runId: String, step: StepKey, error: JsonElement, expectedVersion: Long): Long =
                if (down) throw IllegalStateException("the database is down") else store.failStep(runId, step, error, expectedVersion)
        }
        val paying = agent(throwing = true, saved = failing) { throw ToolException("pay", "the card was refused") }

        val conflict = assertUnsettled(runCatching { paying.start("Pay", Unit, "r1", owner = null) }.exceptionOrNull())

        val refused = assertIs<ToolException>(conflict.suppressed.single())
        assertEquals("the database is down", refused.suppressed.single().message)
        assertIs<StepRecord.Started>(stored().stepRecord(step))
        assertEquals(RunStatus.Running, stored().run.status)
        down = false
        store.reconcileFailed("r1", step, "the card was refused")
        assertIs<Turn.Completed>(paying.resume("r1", Unit, owner = null))
        assertEquals(1, payments)
    }

    @Test
    fun `an error of the JVM in a write is thrown as it is and leaves the turn open`() = runBlocking {
        val paying = agent { throw NoClassDefFoundError("PaymentReceipt") }

        val fatal = runCatching { paying.start("Pay", Unit, "r1", owner = null) }.exceptionOrNull()

        assertIs<NoClassDefFoundError>(fatal)
        assertIs<StepRecord.Started>(stored().stepRecord(step))
        assertEquals(RunStatus.Running, stored().run.status)
    }
}
