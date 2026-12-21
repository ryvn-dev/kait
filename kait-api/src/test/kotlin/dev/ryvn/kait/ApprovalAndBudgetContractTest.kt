@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApprovalAndBudgetContractTest {
    private val expiry: Instant = Instant.parse("2027-01-01T00:00:00Z")
    private val binding = ApprovalBinding(
        runId = "run-1",
        step = StepKey("book", 1),
        toolName = "create_booking",
        argumentsHash = "sha256:abc",
        principal = "user-1",
        tenant = "tenant-a",
        domainVersion = "quote-7",
    )

    private fun record(state: ApprovalState): ApprovalRecord = ApprovalRecord(
        approvalId = "approval-1",
        binding = binding,
        expiresAt = expiry,
        state = state,
        decidedBy = if (state == ApprovalState.Pending) null else "approver-1",
        decidedAt = if (state == ApprovalState.Pending) null else expiry.minusSeconds(60),
    )

    @Test
    fun `approved approval permits only the exact binding before expiry`() {
        val approved = record(ApprovalState.Approved)

        assertTrue(approved.permits(binding, expiry.minusMillis(1)))
        assertFalse(approved.permits(binding, expiry))
        assertFalse(approved.permits(binding, expiry.plusSeconds(1)))
    }

    @Test
    fun `approval for another tenant principal hash or domain version does not permit`() {
        val approved = record(ApprovalState.Approved)
        val now = expiry.minusSeconds(30)

        assertFalse(approved.permits(binding.withTenant("tenant-b"), now))
        assertFalse(approved.permits(binding.withPrincipal("user-2"), now))
        assertFalse(approved.permits(binding.withArgumentsHash("sha256:other"), now))
        assertFalse(approved.permits(binding.withDomainVersion("quote-8"), now))
        assertFalse(approved.permits(binding.withStep(StepKey("book", 2)), now))
        assertFalse(approved.permits(binding.withToolName("cancel_booking"), now))
        assertFalse(approved.permits(binding.withRunId("run-2"), now))
    }

    @Test
    fun `an approval with changed arguments keeps the requested binding and permits only the changed call`() {
        val changed = Json.parseToJsonElement("""{"hotel":"hotel-2","price":200}""").jsonObject
        val approved = record(ApprovalState.Approved).withEditedArguments(changed)
        val now = expiry.minusSeconds(30)

        assertEquals(binding, approved.binding)
        assertEquals(binding.withArgumentsHash(canonicalArgumentsHash(changed)), approved.approvedBinding)
        assertEquals(binding, record(ApprovalState.Approved).approvedBinding)
        assertTrue(approved.permits(approved.approvedBinding, now))
        assertFalse(approved.permits(binding, now))
        assertFalse(approved.withState(ApprovalState.Pending).permits(approved.approvedBinding, now))
    }

    @Test
    fun `pending denied and expired approvals never permit`() {
        val now = expiry.minusSeconds(30)

        assertFalse(record(ApprovalState.Pending).permits(binding, now))
        assertFalse(record(ApprovalState.Denied).permits(binding, now))
        assertFalse(record(ApprovalState.Expired).permits(binding, now))
    }

    @Test
    fun `stored run helpers find steps approvals and unknown outcomes`() {
        val started = StepRecord.Started(StepKey("book", 1), JsonPrimitive("intent"), runVersion = 2)
        val completed = StepRecord.Completed(
            StepKey("quote", 1),
            JsonPrimitive("intent"),
            JsonPrimitive("result"),
            runVersion = 1,
        )
        val run = StoredRun(
            run = RunSnapshot("run-1", RunStatus.Waiting, JsonPrimitive("state"), version = 3),
            steps = listOf(completed, started),
            approvals = listOf(record(ApprovalState.Pending)),
        )

        assertEquals(started, run.stepRecord(StepKey("book", 1)))
        assertEquals(null, run.stepRecord(StepKey("book", 2)))
        assertEquals(listOf(started), run.outcomeUnknown)
        assertEquals("approval-1", run.approvalRecord("approval-1")?.approvalId)
        assertEquals(null, run.approvalRecord("missing"))
        assertEquals(0L, RunSnapshot.NO_VERSION)
    }

    @Test
    fun `step key rejects a blank id and a negative version`() {
        assertFailsWith<IllegalArgumentException> { StepKey(" ", 1) }
        assertFailsWith<IllegalArgumentException> { StepKey("book", -1) }
        assertEquals(0, StepKey("book", 0).version)
    }

    @Test
    fun `token pricing charges input and output per million and rejects negative prices`() {
        val pricing = TokenPricing(inputPerMillionTokens = 2.0, outputPerMillionTokens = 4.0)

        assertEquals(2.0, pricing.cost(Usage(inputTokens = 500_000, outputTokens = 250_000)))
        assertEquals(0.0, TokenPricing(0.0, 0.0).cost(Usage(10, 10)))
        assertFailsWith<IllegalArgumentException> { TokenPricing(-0.1, 1.0) }
        assertFailsWith<IllegalArgumentException> { TokenPricing(1.0, -0.1) }
    }

    @Test
    fun `usage adds component wise and reports the total`() {
        val total = Usage(inputTokens = 3, outputTokens = 4) + Usage(inputTokens = 10, outputTokens = 1)

        assertEquals(Usage(inputTokens = 13, outputTokens = 5), total)
        assertEquals(18, total.totalTokens)
        assertEquals(0, Usage().totalTokens)
    }

    @Test
    fun `withBudget rejects a missing limit and non positive limits before running`() = runTest {
        var ran = false

        assertFailsWith<IllegalArgumentException> { withBudget { ran = true } }
        assertFailsWith<IllegalArgumentException> { withBudget(maxTokens = 0) { ran = true } }
        assertFailsWith<IllegalArgumentException> { withBudget(maxTokens = -5) { ran = true } }
        assertFailsWith<IllegalArgumentException> {
            withBudget(maxCost = 1.0) { ran = true }
        }
        assertFailsWith<IllegalArgumentException> {
            withBudget(maxCost = 0.0, pricing = TokenPricing(1.0, 1.0)) { ran = true }
        }
        assertFalse(ran)
    }

    @Test
    fun `run budget check and charge are no ops outside a scope`() = runTest {
        RunBudget.charge(Usage(inputTokens = 1_000_000, outputTokens = 1_000_000))
        RunBudget.check()
    }

    @Test
    fun `current behaviour - number spelling changes the canonical hash`() {
        fun hash(text: String): String =
            canonicalArgumentsHash(Json.parseToJsonElement(text).jsonObject)

        assertEquals(hash("""{"price":1}"""), hash("""{"price":1}"""))
        assertTrue(hash("""{"price":1}""") != hash("""{"price":1.0}"""))
        assertTrue(hash("""{"price":12.5}""") != hash("""{"price":12.50}"""))
    }
}
