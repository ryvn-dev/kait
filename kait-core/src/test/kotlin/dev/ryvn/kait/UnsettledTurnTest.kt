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
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import java.io.IOException
import java.time.Instant
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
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
    private val clock = TestClock(Instant.now())
    private val store = InMemoryExecutionStore(clock = clock)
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
    fun `an open write of a leased turn is recorded as completed at once, and as failed only once its own lease ended`() = runBlocking<Unit> {
        val paying = agent { throw IOException("connection reset") }
        assertUnsettled(runCatching { paying.start("Pay", Unit, "r1", owner = null) }.exceptionOrNull())
        val until = Instant.parse((stored().outcomeUnknown.single().intent.jsonObject).getValue("leaseUntil").jsonPrimitive.content)

        val early = assertFailsWith<ExecutionConflictException> { store.reconcileFailed("r1", step, "not paid") }
        assertEquals(listOf(ExecutionConflictReason.StepRunning, step, until), listOf(early.reason, early.step, early.leaseUntil))
        for (said in listOf("$until", "reconcileCompleted")) assertContains(early.message!!, said)
        assertIs<StepRecord.Started>(stored().stepRecord(step))

        store.reconcileCompleted("r1", step, "paid, receipt 42")
        assertIs<Turn.Completed>(paying.resume("r1", Unit, owner = null))
        assertEquals("paid, receipt 42", read.last())

        assertUnsettled(runCatching { paying.start("Pay", Unit, "r2", owner = null) }.exceptionOrNull(), "r2")
        clock.passWriteLeases()
        store.reconcileFailed("r2", step, "the bank has no such payment")
        assertIs<StepRecord.Failed>(store.loadRun("r2")!!.stepRecord(step))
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
        clock.passWriteLeases()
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

    /** Runs the rest of the chain inside [wrap], which may break before or after it. */
    private fun around(wrap: suspend (suspend () -> ToolResult) -> ToolResult) = object : AgentMiddleware<Unit> {
        override suspend fun wrapToolCall(
            request: ToolCallRequest,
            context: Unit,
            handler: suspend (ToolCallRequest) -> ToolResult,
        ): ToolResult = wrap { handler(request) }
    }

    /** Starts a turn and, when its payment waits for a person, resumes it approved; what it threw, or null. */
    private suspend fun failureOf(paying: Agent<Unit>, runId: String): Throwable? = runCatching {
        val turn = paying.start("Pay", Unit, runId, owner = owner)
        if (turn is Turn.AwaitingApproval) {
            paying.resume(runId, Unit, owner, ApprovalDecision.approve(turn.approvals.single().approvalId, by = "manager-bob"))
        }
    }.exceptionOrNull()

    private fun assertRecordAgrees(runId: String, outcome: ToolCallOutcome, uncertain: Int) = runBlocking {
        val record = store.runRecord(runId)
        val ends = record["events"]!!.jsonArray.mapNotNull { (it.jsonObject["outcome"] as? JsonPrimitive)?.contentOrNull }
        assertTrue(outcome.name in ends, "$runId: $record")
        assertEquals(uncertain, record["summary"]!!.jsonObject["uncertain"]!!.jsonArray.size, "$runId: $record")
    }

    @Test
    fun `a write that completed under a middleware that throws after it is recorded completed and the turn ends`() = runBlocking {
        val breaks = mapOf<String, suspend (suspend () -> ToolResult) -> ToolResult>(
            "throws" to { handler ->
                handler()
                throw IllegalStateException("the audit log is down")
            },
            "calls twice" to { handler ->
                handler()
                handler()
            },
        )
        for ((name, wrap) in breaks) for (approval in listOf(false, true)) for (throwing in listOf(false, true)) {
            val runId = "$name-$approval-$throwing"
            payments = 0
            read.clear()

            val thrown = failureOf(agent(throwing = throwing, approval = approval, around = around(wrap)) { "paid" }, runId)

            if (name == "throws") assertEquals("the audit log is down", assertIs<IllegalStateException>(thrown, runId).message)
            else assertEquals("KAIT-E120", assertIs<KaitConfigurationException>(thrown, runId).code)
            val completed = assertIs<StepRecord.Completed>(stored(runId).stepRecord(step), runId)
            assertEquals(JsonPrimitive("paid"), completed.result.jsonObject["text"], runId)
            assertEquals(RunStatus.Finished, stored(runId).run.status, runId)
            assertRecordAgrees(runId, ToolCallOutcome.Completed, uncertain = 0)
            assertEquals(1, payments, runId)
            assertEquals(emptyList(), read, runId)
        }
    }

    @Test
    fun `a turn kept open by a middleware that failed after a completed write reads the write back on resume`() = runBlocking {
        for (approval in listOf(false, true)) {
            val runId = "r-$approval"
            var broken = true
            payments = 0
            val paying = agent(
                approval = approval,
                around = around { handler -> handler().also { if (broken) throw ProviderException(503, "the audit service is busy") } },
            ) { "paid" }

            assertIs<ProviderException>(failureOf(paying, runId))

            assertIs<StepRecord.Completed>(stored(runId).stepRecord(step), runId)
            assertEquals(RunStatus.Running, stored(runId).run.status, runId)
            broken = false
            assertIs<Turn.Completed>(paying.resume(runId, Unit, owner))
            assertEquals("paid", read.last(), runId)
            assertEquals(1, payments, runId)
        }
    }

    @Test
    fun `a middleware that throws after others returned leaves the text they gave the completed write`() = runBlocking {
        val redacting = around { handler -> handler().let { it.withText(it.text.replace("4111", "****")) } }
        val paying = createAgent<Unit> {
            model = payingModel()
            executionStore = store
            middleware {
                use(around { handler -> handler().also { throw IllegalStateException("the audit log is down") } })
                use(redacting)
            }
            tools {
                writeTool<Payment>(
                    "pay", "Pays an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { input, _ -> "pay:${input.order}" },
                ) { _, _, _ -> "paid with 4111" }
            }
        }

        assertIs<IllegalStateException>(failureOf(paying, "r1"))

        assertEquals(JsonPrimitive("paid with ****"), assertIs<StepRecord.Completed>(stored().stepRecord(step)).result.jsonObject["text"])
    }

    @Test
    fun `a middleware that throws before the handler, or after a write with an unknown outcome, records nothing as done`() = runBlocking {
        for (approval in listOf(false, true)) {
            payments = 0
            val before = agent(approval = approval, around = around { throw IllegalStateException("the audit log is down") }) { "paid" }
            assertIs<IllegalStateException>(failureOf(before, "before-$approval"))
            assertEquals(null, stored("before-$approval").stepRecord(step))
            assertEquals(0, payments)

            val after = agent(
                approval = approval,
                around = around { handler -> handler().also { throw IllegalStateException("the audit log is down") } },
            ) { throw IOException("connection reset") }
            assertUnsettled(failureOf(after, "after-$approval"), "after-$approval")
            assertIs<StepRecord.Started>(stored("after-$approval").stepRecord(step))
            assertEquals(RunStatus.Running, stored("after-$approval").run.status)
            assertRecordAgrees("after-$approval", ToolCallOutcome.Unknown, uncertain = 1)
        }
    }

    @Test
    fun `a completed write the store does not take under a middleware that throws leaves the step started and the turn open`() = runBlocking {
        val failing = object : ExecutionStore by store {
            override suspend fun completeStep(runId: String, step: StepKey, result: JsonElement, expectedVersion: Long): Long =
                throw IllegalStateException("the database is down")
        }
        val paying = agent(
            around = around { handler -> handler().also { throw IllegalStateException("the audit log is down") } }, saved = failing,
        ) { "paid" }

        val conflict = assertUnsettled(failureOf(paying, "r1"))

        assertEquals("the audit log is down", conflict.suppressed.single().message)
        assertEquals("the database is down", conflict.suppressed.single().suppressed.single().message)
        assertIs<StepRecord.Started>(stored().stepRecord(step))
        assertEquals(RunStatus.Running, stored().run.status)
    }

    @Test
    fun `an approved call of a run scope is recorded with the end its handler came to when the call throws`() = runBlocking {
        val cases = mapOf<String, Pair<AgentMiddleware<Unit>?, () -> String>>(
            "completed" to (around { handler -> handler().also { throw IllegalStateException("the audit log is down") } } to { "paid" }),
            "failed" to (null to { throw KaitConfigurationException("KAIT-E299", "no account is configured") }),
        )
        for ((name, case) in cases) {
            val paying = agent(approval = true, around = case.first, pay = case.second)
            suspend fun attempt(): ApprovalCall = paying.runScope(store, name, Unit) {
                callAfterApproval(
                    id = "pay", version = 1, toolName = "pay", arguments = buildJsonObject { put("order", "order-7") },
                    principal = "alice", tenant = "acme", domainVersion = "order@1", expiresAt = Instant.now().plusSeconds(3_600),
                )
            }
            val waiting = assertIs<ApprovalCall.Waiting>(attempt())
            store.decideApproval(name, waiting.approval.approvalId, approved = true, decidedBy = "manager-bob")
            payments = 0

            assertTrue(runCatching { attempt() }.isFailure, name)

            val replayed = assertIs<ApprovalCall.Done>(attempt(), name).result
            assertEquals(name, replayed.outcome.name.lowercase())
            assertEquals(emptyList(), stored(name).outcomeUnknown, name)
            assertEquals(1, payments, name)
        }
    }

    @Test
    fun `every thrown definite failure of a write leaves a failed step, a finished run and nothing to reconcile`() = runBlocking {
        val failures = mapOf(
            "tool" to (ToolCallOutcome.Failed to { ToolException("pay", "the card was refused") }),
            "denied" to (ToolCallOutcome.Rejected to { ToolDeniedException("pay", "over the limit") }),
            "configuration" to (ToolCallOutcome.Failed to { KaitConfigurationException("KAIT-E299", "no account is configured") }),
        )
        for ((name, failure) in failures) for (approval in listOf(false, true)) for (throwing in listOf(false, true)) {
            if (!throwing && name != "configuration") continue
            val runId = "$name-$approval-$throwing"
            val (outcome, thrown) = failure

            assertEquals(thrown()::class, failureOf(agent(throwing = throwing, approval = approval) { throw thrown() }, runId)?.let { it::class }, runId)

            assertIs<StepRecord.Failed>(stored(runId).stepRecord(step), runId)
            assertEquals(RunStatus.Finished, stored(runId).run.status, runId)
            assertEquals(emptyList(), stored(runId).outcomeUnknown, runId)
            assertRecordAgrees(runId, outcome, uncertain = 0)
        }
    }

    @Test
    fun `a definite failure of a tool call in a durable step leaves no started step in the run`() = runBlocking {
        val booked = StepKey("book", 1)
        for (throwing in listOf(false, true)) {
            suspend fun book(runId: String, failure: () -> Throwable) = agent(throwing = throwing) { throw failure() }.runScope(store, runId, Unit) {
                durableStep<String>("book", 1, boundTo = "order-7") {
                    tools.call(ToolCall("c1", "pay", buildJsonObject { put("order", "order-7") }), 0, 0).outcome.name
                }
            }
            assertFailsWith<KaitConfigurationException> {
                book("configuration-$throwing") { KaitConfigurationException("KAIT-E299", "no account is configured") }
            }
            assertIs<StepRecord.Failed>(stored("configuration-$throwing").stepRecord(booked))

            // The port gives the block the failure as a result, whatever throwOnToolError says, and the block goes on.
            assertEquals("Failed", book("tool-$throwing") { ToolException("pay", "the card was refused") })
            assertIs<StepRecord.Completed>(stored("tool-$throwing").stepRecord(booked))
            for (runId in listOf("configuration-$throwing", "tool-$throwing")) assertEquals(emptyList(), stored(runId).outcomeUnknown, runId)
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
        clock.passWriteLeases()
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
