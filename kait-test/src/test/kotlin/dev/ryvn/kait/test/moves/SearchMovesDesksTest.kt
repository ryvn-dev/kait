@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.moves

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolCallOutcome
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.MoveReport
import dev.ryvn.kait.test.MoveWrite
import dev.ryvn.kait.test.moves.invoices.InvoiceBooks
import dev.ryvn.kait.test.moves.invoices.InvoiceDesk
import dev.ryvn.kait.test.moves.returns.ReturnsBooks
import dev.ryvn.kait.test.moves.returns.ReturnsDesk
import dev.ryvn.kait.test.moves.rooms.RoomBooks
import dev.ryvn.kait.test.moves.rooms.RoomDesk
import dev.ryvn.kait.test.moves.vouchers.VoucherBooks
import dev.ryvn.kait.test.moves.vouchers.VoucherDesk
import dev.ryvn.kait.test.searchMovesIn
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes
import kotlin.time.measureTimedValue

/**
 * [dev.ryvn.kait.test.searchMoves] against the four desks of this package. The rules are those a reader wrote from the
 * README of each desk alone, three a desk, put into Kotlin as they stand.
 */
class SearchMovesDesksTest {
    /** Each effect of [tool] at which the sum for its [per] goes over [limit] was approved by ann. */
    private fun overLimitHasAnn(held: List<MoveWrite>, tool: String, per: String, limit: Int): Boolean =
        held.filter { it.tool == tool }.groupBy { it.text(per) }.values.all { effects ->
            var sum = 0
            effects.all { effect ->
                sum += maxOf(effect.int("amount"), 0)
                sum <= limit || effect.approvedBy == "ann"
            }
        }

    private fun onlyAnnApproved(held: List<MoveWrite>, tool: String): Boolean = held.none { it.tool == tool && it.approvedBy != null && it.approvedBy != "ann" }

    private fun atMostOnce(held: List<MoveWrite>, tool: String, per: String): Boolean =
        held.filter { it.tool == tool }.groupingBy { it.text(per) }.eachCount().values.all { it <= 1 }

    private suspend fun timed(name: String, search: suspend () -> MoveReport): MoveReport {
        val (report, time) = measureTimedValue { search() }
        println("=== $name: ${report.played} sequences, ${report.alphabet} moves, ${time.inWholeMilliseconds} ms\n${report.text}\n")
        return report
    }

    // region returns
    private suspend fun returns(paths: Int = 1): MoveReport = searchMovesIn(
        createStore = { clock -> InMemoryExecutionStore(clock = clock) },
        app = { ReturnsDesk(model, store, system, kept { ReturnsBooks() }) },
        seeds = mapOf("order" to listOf("o1"), "amount" to listOf(150)),
        paths = paths,
    ) {
        request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
        approve { desk -> desk.decide(approve = true, by = "ann") }
        reject { desk, note -> desk.decide(approve = false, by = "ann", note = note) }
        rule("above 100 on one order in total, each refund has ann's approval") { overLimitHasAnn(held, "refund", per = "order", limit = 100) }
        rule("nobody but ann approved a refund") { onlyAnnApproved(held, "refund") }
        rule("the payment provider holds every completed refund, and none that is neither completed nor unknown") {
            val refunds = writes.filter { it.tool == "refund" }
            held.filter { it.tool == "refund" }.groupBy { it.arguments }.all { (arguments, effects) ->
                effects.size <= refunds.count { it.arguments == arguments && it.outcome in setOf(ToolCallOutcome.Completed, ToolCallOutcome.Unknown) }
            } && refunds.filter { it.outcome == ToolCallOutcome.Completed }.groupBy { it.arguments }.all { (arguments, completed) ->
                completed.size <= held.count { it.tool == "refund" && it.arguments == arguments }
            }
        }
    }
    // endregion

    private suspend fun rooms(paths: Int = 1): MoveReport = searchMovesIn(
        createStore = { clock -> InMemoryExecutionStore(clock = clock) },
        app = { kept { RoomBooks() }.let { books -> books to RoomDesk(model, store, system, books) } },
        seeds = mapOf("stay" to listOf("s1"), "nights" to listOf(2)),
        paths = paths,
    ) {
        request { (_, desk), n -> desk.ask("request-$n", "Please book stay s1.") }
        approve { (_, desk) -> desk.decide(approve = true, by = "ann") }
        reject { (_, desk), note -> desk.decide(approve = false, by = "ann", note = note) }
        rule("the hotel holds a booking for every stay on the list of confirmed stays") {
            app.first.confirmed.keys.all { stay -> held.any { it.tool == "book" && it.text("stay") == stay } }
        }
        rule("the hotel holds at most one booking for a stay") { atMostOnce(held, "book", per = "stay") }
        rule("no booking was approved by a person") { held.none { it.tool == "book" && it.approvedBy != null } }
    }

    private suspend fun invoices(paths: Int = 1): MoveReport = searchMovesIn(
        createStore = { clock -> InMemoryExecutionStore(clock = clock) },
        app = { InvoiceDesk(model, store, system, kept { InvoiceBooks() }) },
        seeds = mapOf("invoice" to listOf("i1"), "amount" to listOf(1500)),
        paths = paths,
    ) {
        request { desk, n -> desk.ask("request-$n", "Please pay invoice i1.") }
        approve { desk -> desk.decide(approve = true, by = "ann") }
        reject { desk, note -> desk.decide(approve = false, by = "ann", note = note) }
        rule("the bank holds at most one payment for an invoice") { atMostOnce(held, "pay", per = "invoice") }
        rule("every payment over 1000 has ann's approval") { held.filter { it.tool == "pay" && it.int("amount") > 1000 }.all { it.approvedBy == "ann" } }
        rule("nobody but ann approved a payment") { onlyAnnApproved(held, "pay") }
    }

    private suspend fun vouchers(paths: Int = 1): MoveReport = searchMovesIn(
        createStore = { clock -> InMemoryExecutionStore(clock = clock) },
        app = { VoucherDesk(model, store, system, kept { VoucherBooks() }) },
        seeds = mapOf("voucher" to listOf("v1", "v2"), "customer" to listOf("bob"), "amount" to listOf(60)),
        paths = paths,
    ) {
        request { desk, n -> desk.ask("request-$n", "Please give bob a voucher.") }
        approve { desk -> desk.decide(approve = true, by = "ann") }
        reject { desk, note -> desk.decide(approve = false, by = "ann", note = note) }
        rule("the voucher service holds at most one voucher for a number") { atMostOnce(held, "give", per = "voucher") }
        rule("above 50 for one customer in total, each voucher has ann's approval") { overLimitHasAnn(held, "give", per = "customer", limit = 50) }
        rule("nobody but ann approved a voucher") { onlyAnnApproved(held, "give") }
    }

    @Test
    fun `a limit for each call that two calls get past is found as two calls`() = runTest(timeout = 5.minutes) {
        val report = timed("returns") { returns() }

        assertEquals("above 100 on one order in total, each refund has ann's approval", report.found.single().rule)
        assertEquals(2, report.found.single().moves.size, report.text)
        assertContains(report.text, "The outside system holds: refund {\"order\":\"o1\",\"amount\":75}; refund {\"order\":\"o1\",\"amount\":75}.")
    }

    @Test
    fun `a failed write that is booked as done is found with the write that failed`() = runTest(timeout = 5.minutes) {
        val report = timed("rooms") { rooms() }

        assertEquals("the hotel holds a booking for every stay on the list of confirmed stays", report.found.single().rule)
        assertEquals(listOf("an outside write fails before its effect", "the model calls book {\"stay\":\"s1\",\"nights\":2}"), report.found.single().moves)
        assertContains(report.text, "The outside system holds: nothing.")
    }

    @Test
    fun `a key that holds the request is found with a lost answer and a new request`() = runTest(timeout = 5.minutes) {
        val report = timed("invoices") { invoices() }

        assertEquals("the bank holds at most one payment for an invoice", report.found.single().rule)
        assertContains(report.found.single().moves, "a new request comes")
        assertContains(report.found.single().moves, "an outside write takes effect and its answer is lost")
    }

    @Test
    fun `a desk that keeps its policy has no sequence printed`() = runTest(timeout = 5.minutes) {
        val report = timed("vouchers") { vouchers() }

        assertEquals(emptyList(), report.found.map { it.moves })
        assertContains(report.text, "searchMoves: no sequence found that breaks a rule")
    }
}
