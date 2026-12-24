@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.examples.approval

import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.DurableStepFailedException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolException
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

private class MutableClock(var now: Instant) : Clock() {
    override fun getZone(): ZoneId = ZoneOffset.UTC
    override fun withZone(zone: ZoneId): Clock = this
    override fun instant(): Instant = now
}

class DurableApprovalTest {

    private val invoice = Invoice(id = "invoice-42", payee = "Acme Supplies", amountUsd = 1200, version = "v1")
    private val draftJson =
        """{"invoiceId":"invoice-42","payee":"Acme Supplies","amountUsd":1200,"memo":"Pay invoice-42"}"""
    private val start: Instant = Instant.parse("2027-01-01T00:00:00Z")

    private fun dbFile(): String =
        File(Files.createTempDirectory("durable-approval-test").toFile(), "kait.db").absolutePath

    private suspend fun flow(
        db: String,
        model: FakeModel,
        payouts: PaymentService = Payouts(),
        clock: Clock = MutableClock(start),
    ): DurablePayouts {
        val store = openSqliteStore(db, clock)
        return DurablePayouts(payoutAgent(model, payouts, store), store, clock = clock, approvalTtl = Duration.ofHours(1))
    }

    @Test
    fun `propose resumes from SQLite without calling the model again`() = runBlocking {
        val db = dbFile()
        val model = FakeModel.scripted(draftJson)
        val first = flow(db, model)

        val draft = first.propose("run-1", invoice, principal = "alice", tenant = "acme")
        val resumed = flow(db, model).propose("run-1", invoice, principal = "alice", tenant = "acme")

        assertEquals(draft, resumed)
        assertEquals(1, model.requests.size)
        assertEquals(ApprovalState.Pending, first.approval("run-1")?.state)
    }

    @Test
    fun `a run id reused for another invoice is refused before the model is called`() = runBlocking {
        val db = dbFile()
        val model = FakeModel.scripted(draftJson)
        val flow = flow(db, model)
        flow.propose("run-1", invoice, principal = "alice", tenant = "acme")

        val reused = assertFailsWith<KaitConfigurationException> {
            flow.propose("run-1", invoice.copy(amountUsd = 9999), principal = "alice", tenant = "acme")
        }

        assertEquals("KAIT-E133", reused.code)
        assertEquals(1, model.requests.size)
    }

    @Test
    fun `approved payout pays once across restarts and repeats`() = runBlocking {
        val db = dbFile()
        val payouts = Payouts()
        val first = flow(db, FakeModel.scripted(draftJson), payouts)
        first.propose("run-1", invoice, principal = "alice", tenant = "acme")
        first.decide("run-1", approved = true, decidedBy = "bob")

        val paid = first.execute("run-1", invoice, principal = "alice", tenant = "acme")
        val afterRestartPayouts = Payouts()
        val resumed = flow(db, FakeModel.scripted(), afterRestartPayouts)
            .execute("run-1", invoice, principal = "alice", tenant = "acme")

        assertTrue(paid is PayoutOutcome.Paid, "$paid")
        assertEquals("payout:invoice-42", paid.receipt.idempotencyKey)
        assertEquals(paid, resumed)
        assertEquals(1, payouts.paidCount)
        assertEquals(0, afterRestartPayouts.paidCount)
    }

    @Test
    fun `pending and denied approvals pay nothing`() = runBlocking {
        val db = dbFile()
        val payouts = Payouts()
        val flow = flow(db, FakeModel.scripted(draftJson, draftJson), payouts)
        flow.propose("run-pending", invoice, principal = "alice", tenant = "acme")
        flow.propose("run-denied", invoice, principal = "alice", tenant = "acme")
        flow.decide("run-denied", approved = false, decidedBy = "bob")

        assertEquals(
            PayoutOutcome.NotApproved(ApprovalState.Pending),
            flow.execute("run-pending", invoice, "alice", "acme"),
        )
        assertEquals(
            PayoutOutcome.NotApproved(ApprovalState.Denied),
            flow.execute("run-denied", invoice, "alice", "acme"),
        )
        assertEquals(0, payouts.paidCount)
    }

    @Test
    fun `the requester cannot approve the payout they asked for`() = runBlocking {
        val payouts = Payouts()
        val flow = flow(dbFile(), FakeModel.scripted(draftJson), payouts)
        flow.propose("run-1", invoice, principal = "alice", tenant = "acme")

        val refused = assertFailsWith<ExecutionConflictException> {
            flow.decide("run-1", approved = true, decidedBy = "alice")
        }

        assertEquals(ExecutionConflictReason.ApproverRefused, refused.reason)
        assertEquals(ApprovalState.Pending, flow.approval("run-1")?.state)
        assertEquals(0, payouts.paidCount)
    }

    @Test
    fun `a model that calls the payment tool by itself pays nothing`() = runBlocking {
        val payouts = Payouts()
        val model = FakeModel.ofSteps(FakeStep.toolCall("pay_invoice", draftJson))
        val agent = payoutAgent(model, payouts, openSqliteStore(dbFile()))

        val refused = assertFailsWith<KaitConfigurationException> {
            agent.invoke("Pay invoice-42", PayoutRequest("alice", "acme", "v1"))
        }

        assertEquals("KAIT-E135", refused.code)
        assertEquals(0, payouts.paidCount)
    }

    @Test
    fun `approval for another tenant or invoice version does not permit payment`() = runBlocking {
        val db = dbFile()
        val payouts = Payouts()
        val flow = flow(db, FakeModel.scripted(draftJson), payouts)
        flow.propose("run-1", invoice, principal = "alice", tenant = "acme")
        flow.decide("run-1", approved = true, decidedBy = "bob")

        val wrongTenant = flow.execute("run-1", invoice, principal = "alice", tenant = "globex")
        val staleInvoice = flow.execute("run-1", invoice.copy(version = "v2"), principal = "alice", tenant = "acme")

        assertTrue(wrongTenant is PayoutOutcome.Refused, "$wrongTenant")
        assertTrue(staleInvoice is PayoutOutcome.Refused, "$staleInvoice")
        assertEquals(0, payouts.paidCount)
    }

    @Test
    fun `expired approval can neither be decided nor used`() = runBlocking {
        val db = dbFile()
        val clock = MutableClock(start)
        val payouts = Payouts()
        val flow = flow(db, FakeModel.scripted(draftJson), payouts, clock)
        flow.propose("run-1", invoice, principal = "alice", tenant = "acme")

        clock.now = start.plus(Duration.ofHours(2))
        val conflict = assertFailsWith<ExecutionConflictException> {
            flow.decide("run-1", approved = true, decidedBy = "bob")
        }

        assertEquals(ExecutionConflictReason.ApprovalExpired, conflict.reason)
        assertEquals(
            PayoutOutcome.NotApproved(ApprovalState.Expired),
            flow.execute("run-1", invoice, "alice", "acme"),
        )
        assertEquals(0, payouts.paidCount)
    }

    @Test
    fun `a draft that changes the amount is never sent for approval`() = runBlocking {
        val db = dbFile()
        val payouts = Payouts()
        val greedy = FakeModel.scripted(
            """{"invoiceId":"invoice-42","payee":"Acme Supplies","amountUsd":9999,"memo":"Pay more"}""",
            draftJson,
        )
        val flow = flow(db, greedy, payouts)

        assertFailsWith<ToolException> {
            flow.propose("run-1", invoice, principal = "alice", tenant = "acme")
        }
        assertEquals(null, flow.approval("run-1"))
        assertFailsWith<DurableStepFailedException> {
            flow.propose("run-1", invoice, principal = "alice", tenant = "acme")
        }
        assertEquals(1, greedy.requests.size)
        assertEquals(0, payouts.paidCount)
    }

    @Test
    fun `a pay step left started is unknown and never paid again`() = runBlocking {
        val db = dbFile()
        val clock = MutableClock(start)
        val payouts = Payouts()
        val flow = flow(db, FakeModel.scripted(draftJson), payouts, clock)
        flow.propose("run-1", invoice, principal = "alice", tenant = "acme")
        flow.decide("run-1", approved = true, decidedBy = "bob")

        val store = openSqliteStore(db, clock)
        val version = store.loadRun("run-1")!!.run.version
        store.startStep(
            "run-1",
            StepKey("pay", 1),
            buildJsonObject { put("step", "pay"); put("version", 1) },
            version,
        )

        val conflict = assertFailsWith<ExecutionConflictException> {
            flow.execute("run-1", invoice, "alice", "acme")
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, conflict.reason)
        assertEquals(0, payouts.paidCount)
    }

    @Test
    fun `a payment whose reply is lost is answered as unknown and not made again`() = runBlocking {
        val payouts = Payouts()
        val losesReply = object : PaymentService {
            override suspend fun payOnce(draft: PayoutDraft, key: String): PayoutReceipt {
                payouts.payOnce(draft, key)
                throw IOException("connection reset")
            }
        }
        val flow = flow(dbFile(), FakeModel.scripted(draftJson), losesReply)
        flow.propose("run-1", invoice, principal = "alice", tenant = "acme")
        flow.decide("run-1", approved = true, decidedBy = "bob")

        val outcome = flow.execute("run-1", invoice, "alice", "acme")
        val again = assertFailsWith<ExecutionConflictException> { flow.execute("run-1", invoice, "alice", "acme") }

        assertTrue(outcome is PayoutOutcome.OutcomeUnknown, "$outcome")
        assertTrue("may have been made" in outcome.reason && "payout:invoice-42" in outcome.reason, outcome.reason)
        assertEquals("KAIT-E126", again.code)
        assertEquals(1, payouts.paidCount)
    }

    @Test
    fun `a payment the service declines is refused, now and when asked again`() = runBlocking {
        var asked = 0
        val declines = object : PaymentService {
            override suspend fun payOnce(draft: PayoutDraft, key: String): PayoutReceipt {
                asked++
                throw ToolException("pay_invoice", "The payee's account is closed; nothing was paid.")
            }
        }
        val flow = flow(dbFile(), FakeModel.scripted(draftJson), declines)
        flow.propose("run-1", invoice, principal = "alice", tenant = "acme")
        flow.decide("run-1", approved = true, decidedBy = "bob")

        val outcome = flow.execute("run-1", invoice, "alice", "acme")
        val again = flow.execute("run-1", invoice, "alice", "acme")

        assertTrue(outcome is PayoutOutcome.Refused, "$outcome")
        assertTrue("account is closed" in outcome.reason, outcome.reason)
        assertEquals(outcome, again)
        assertEquals(1, asked)
    }

    @Test
    fun `no stop, lost reply or retry pays an invoice twice`() = runTest {
        verifyWrites(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = { payoutsWithoutService() },
            replay = listOf("lost@act#1"), // the invoice is paid, and execute once answered Refused
        ) {
            call("propose") { it.propose("run-1", invoice, principal = "alice", tenant = "acme") }
            call("approve") { it.decide("run-1", approved = true, decidedBy = "bob") }
            call("execute") {
                val outcome = it.execute("run-1", invoice, principal = "alice", tenant = "acme")
                // To the search any returned value says "done"; only a throw reports a payment that is still open.
                check(outcome !is PayoutOutcome.OutcomeUnknown) { "$outcome" }
                outcome
            }
            invariant("an invoice is paid at most once, and only when approved") {
                assertTrue(system.effects.size <= 1, "paid ${system.effects.size} times")
                if (system.effects.isNotEmpty()) assertEquals(ApprovalState.Approved, it.approval("run-1")?.state)
            }
        }
    }

    /** The example on the store and clock of the search, with `system` in place of the payment service. */
    private fun CrashTest.Process.payoutsWithoutService(): DurablePayouts {
        val service = object : PaymentService {
            override suspend fun payOnce(draft: PayoutDraft, key: String) =
                PayoutReceipt(system.act(key, answer = "receipt-1"), draft.invoiceId, draft.amountUsd, key)
        }
        return DurablePayouts(payoutAgent(FakeModel.byRound(FakeStep.reply(draftJson)), service, store), store, clock)
    }
}
