@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ApprovalCall
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.canonicalArgumentsHash
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.runScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What [storedStep] reads from each kind of step the runtime stores, and that it refuses any other form. */
class StoredStepsTest {
    @Serializable
    class Order(val id: String)

    private val store = InMemoryExecutionStore()
    private val owner = TurnOwner(principal = "ann", tenant = "acme")
    private val bookArguments = buildJsonObject { put("id", "9") }
    private val expires = Instant.now().plusSeconds(3600)

    private val agent = createAgent {
        model = FakeModel.byPrompt("Charge order 7" to listOf(FakeStep.toolCall("charge", """{"id":"7"}"""), FakeStep.reply("Charged.")))
        executionStore = store
        tools {
            writeTool<Order>("charge", "Charges an order.", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { it, _ -> "charge-${it.id}" }) { _, _, _ -> "charged" }
            writeTool<Order>("book", "Books an order.", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ -> "booked" }
        }
    }

    /** One plan with a step of each kind; the call after approval waits the first time. */
    private suspend fun plan(): ApprovalCall = agent.runScope(store, PLAN) {
        readStep<String>("look", 1, boundTo = "order-7") { "open" }
        durableStep<String>("note", 2, boundTo = "note-7") { "noted" }
        assertIs<Turn.Completed>(turnStep("charge-7", 1, "Charge order 7", owner))
        callAfterApproval(
            id = "book-9", version = 1, toolName = "book", arguments = bookArguments,
            principal = "ann", tenant = "acme", domainVersion = "1", expiresAt = expires,
        )
    }

    @Test
    fun `each kind of step the runtime stores is read as what it is`() = runTest {
        val waiting = assertIs<ApprovalCall.Waiting>(plan()).approval
        store.decideApproval(PLAN, waiting.approvalId, approved = true, decidedBy = "manager")
        assertIs<ApprovalCall.Done>(plan())

        val runs = store.listRuns(10).map { store.loadRun(it.runId)!! }
        val turnRun = runs.single { it.run.runId != PLAN }
        val planSteps = runs.single { it.run.runId == PLAN }.steps.associate { it.step.id to storedStep(it) }
        val turnSteps = turnRun.steps.map { storedStep(it) }
        val told = (planSteps.values + turnSteps).joinToString("\n")

        // A read step: no start, known by its end, never a write.
        val read = assertIs<StoredStep.ReadStep>(planSteps["look"], told)
        assertEquals(1, read.version)
        assertNotNull(read.boundTo)
        assertNull(read.leaseUntil)

        // A durable step: its name, its version and what it is bound to.
        val durable = assertIs<StoredStep.DurableStep>(planSteps["note"], told)
        assertEquals("note" to 2, durable.step to durable.version)
        assertTrue(durable.boundTo.isNotBlank())

        // A turn step: as a durable step, and the run that holds its turn.
        val turn = assertIs<StoredStep.TurnStep>(planSteps["charge-7"], told)
        assertEquals("charge-7" to 1, turn.step to turn.version)
        assertEquals(turnRun.run.runId, turn.turn)
        assertTrue(turn.boundTo.isNotBlank())

        // A turn's write: the tool, the hash of its arguments, the key the handler had, a lease, and no approval.
        val charge = assertIs<StoredStep.ToolWrite>(turnSteps.filterIsInstance<StoredStep.ToolWrite>().singleOrNull(), told)
        assertEquals("charge", charge.tool)
        assertEquals("charge-7", charge.key)
        assertEquals(canonicalArgumentsHash(Json.parseToJsonElement("""{"id":"7"}""") as JsonObject), charge.argumentsHash)
        assertNull(charge.approvalId)
        assertNotNull(charge.leaseUntil)

        // A call after approval: as a turn's write, and the approval it ran under.
        val book = assertIs<StoredStep.ToolWrite>(planSteps["book-9"], told)
        assertEquals("book", book.tool)
        assertEquals(canonicalArgumentsHash(bookArguments), book.argumentsHash)
        assertEquals(waiting.approvalId, book.approvalId)
        assertNotNull(book.key)
        assertNotNull(book.leaseUntil)

        assertTrue((planSteps.values + turnSteps).none { it is StoredStep.NotRead }, told)
        assertEquals(4, planSteps.size, told)
    }

    @Test
    fun `the kept answer of a tool call without a start is no write`() {
        val end = buildJsonObject { put("v", 1); put("tool", "search"); put("outcome", "completed"); put("text", "three rooms") }

        assertEquals(StoredStep.ToolAnswer("search", "completed"), storedStep(StepRecord.Completed(STEP, null, end, 1)))
    }

    @Test
    fun `a form it does not know is refused with a sentence and is never a write`() {
        val later = buildJsonObject { put("v", 2); put("tool", "pay"); put("argumentsHash", "abc"); put("idempotencyKey", "pay-1"); put("leaseUntil", "2026-01-05T09:00:00Z") }
        val unversioned = buildJsonObject { put("tool", "pay"); put("idempotencyKey", "pay-1") }
        val own = buildJsonObject { put("arguments", "[1,2]") }
        val unbound = buildJsonObject { put("step", "note") }
        val refused = listOf(
            storedStep(STEP, later),
            storedStep(STEP, unversioned),
            storedStep(STEP, own),
            storedStep(STEP, unbound),
            storedStep(STEP, JsonPrimitive("pay")),
            storedStep(STEP, null, null),
            storedStep(STEP, null, JsonNull),
            storedStep(STEP, null, buildJsonObject { put("v", 1); put("kind", "other") }),
            storedStep(STEP, null, buildJsonObject { put("v", 2); put("kind", "read") }),
        )

        for (step in refused) {
            val why = assertIs<StoredStep.NotRead>(step).why
            assertTrue(why.startsWith("The step \"pay-step\" (version 3) is not read as a write: ") && why.endsWith("."), why)
        }
        assertTrue("version 2 of the form" in (refused[0] as StoredStep.NotRead).why)
        // The lease is the store's, which reads it from any intent, so it is kept for a form that is otherwise refused.
        assertEquals(Instant.parse("2026-01-05T09:00:00Z"), refused[0].leaseUntil)
    }

    private companion object {
        const val PLAN = "plan-1"
        val STEP = StepKey("pay-step", 3)
    }
}
