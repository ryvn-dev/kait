@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
private data class BorrowCharge(val amount: Int)

class ApprovalCallBorrowTest {
    private val clock = TestClock(at("11:00"))
    private val store = InMemoryExecutionStore(clock = clock)
    private val charges = AtomicInteger()
    private val keys = CopyOnWriteArrayList<String>()

    private fun agent(maxProviderAttempts: Int = 64) = createAgent {
        model = FakeModel.scripted("planned")
        clock = this@ApprovalCallBorrowTest.clock
        this.maxProviderAttempts = maxProviderAttempts
        tools {
            readTool<BorrowCharge>("quote_charge", "Quote a charge") { "quoted ${it.amount}" }
            writeTool<BorrowCharge>(
                "charge",
                "Charge an amount",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = RepeatIsNewWrite,
            ) { charge, _, key ->
                if (charge.amount < 0) throw ToolException("charge", "amount must not be negative; nothing was charged")
                charges.incrementAndGet()
                keys += key
                "charged ${charge.amount}"
            }
        }
    }

    private suspend fun gated(
        run: String,
        id: String,
        amount: Int,
        agent: SimpleAgent = agent(),
    ): ApprovalCall = agent.runScope(store, run) {
        callAfterApproval(
            id = id,
            version = 1,
            toolName = "charge",
            arguments = buildJsonObject { put("amount", amount) },
            principal = "alice",
            tenant = "acme",
            domainVersion = "quote@1",
            expiresAt = at("12:00"),
        )
    }

    @Test
    fun `malformed arguments on a gated call never run the tool and request no approval`() = runTest {
        val call = agent().runScope(store, "borrow-malformed") {
            callAfterApproval(
                id = "charge",
                version = 1,
                toolName = "charge",
                arguments = buildJsonObject { put("amount", "forty") },
                principal = "alice",
                tenant = "acme",
                domainVersion = "quote@1",
                expiresAt = at("12:00"),
            )
        }

        val done = assertIs<ApprovalCall.Done>(call)
        assertEquals(ToolCallOutcome.Rejected, done.result.outcome)
        assertTrue(done.result.isError, done.result.text)
        assertEquals(0, charges.get())
        assertTrue(store.loadRun("borrow-malformed")!!.approvals.isEmpty())
    }

    @Test
    fun `an ungated round then a gated pause count provider attempts across both`() = runTest {
        val limited = agent(maxProviderAttempts = 1)
        val first = limited.runScope(store, "borrow-limits") {
            val quote = tools.call(ToolCall("quote", "quote_charge", buildJsonObject { put("amount", 40) }), step = 0, index = 0)
            val plan = model.ask("plan the charge").message.text
            quote.text to plan
        }
        assertEquals("quoted 40" to "planned", first)

        val waiting = gated("borrow-limits", "charge", 40, limited)
        val approval = assertIs<ApprovalCall.Waiting>(waiting).approval
        store.decideApproval("borrow-limits", approval.approvalId, approved = true, decidedBy = "bob")

        val resumed = limited.runScope(store, "borrow-limits") {
            val secondPlan = runCatching { model.ask("plan again") }
            val call = callAfterApproval(
                id = "charge",
                version = 1,
                toolName = "charge",
                arguments = buildJsonObject { put("amount", 40) },
                principal = "alice",
                tenant = "acme",
                domainVersion = "quote@1",
                expiresAt = at("12:00"),
            )
            secondPlan to call
        }

        assertTrue(resumed.first.isFailure, "the provider-attempt cap must not reset across the pause: ${resumed.first}")
        val done = assertIs<ApprovalCall.Done>(resumed.second)
        assertEquals(ToolCallOutcome.Completed, done.result.outcome)
        assertEquals(1, charges.get())
    }

    @Test
    fun `a parallel step where one write succeeded and one failed resumes without repeating either`() = runTest {
        val run = "borrow-parallel"
        val waiting = coroutineScope {
            listOf(
                async { gated(run, "charge-a", 40) },
                async { gated(run, "charge-b", -5) },
            ).awaitAll()
        }
        waiting.forEach { call ->
            val approval = assertIs<ApprovalCall.Waiting>(call).approval
            store.decideApproval(run, approval.approvalId, approved = true, decidedBy = "bob")
        }

        val first = coroutineScope {
            listOf(
                async { gated(run, "charge-a", 40) },
                async { gated(run, "charge-b", -5) },
            ).awaitAll()
        }
        val resumed = coroutineScope {
            listOf(
                async { gated(run, "charge-a", 40) },
                async { gated(run, "charge-b", -5) },
            ).awaitAll()
        }

        assertEquals(
            listOf(ToolCallOutcome.Completed, ToolCallOutcome.Failed),
            first.map { assertIs<ApprovalCall.Done>(it).result.outcome },
        )
        assertEquals(
            first.map { assertIs<ApprovalCall.Done>(it).result.text },
            resumed.map { assertIs<ApprovalCall.Done>(it).result.text },
        )
        assertEquals(1, charges.get())
        assertEquals(listOf("$run:charge-a@1"), keys.toList())
    }
}
