@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test.moves

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.moves.invoices.InvoiceBooks
import dev.ryvn.kait.test.moves.invoices.InvoiceDesk
import dev.ryvn.kait.test.moves.returns.ReturnsBooks
import dev.ryvn.kait.test.moves.returns.ReturnsDesk
import dev.ryvn.kait.test.moves.rooms.RoomBooks
import dev.ryvn.kait.test.moves.rooms.RoomDesk
import dev.ryvn.kait.test.moves.vouchers.VoucherBooks
import dev.ryvn.kait.test.moves.vouchers.VoucherDesk
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The ordinary path of each desk, and a call over its limit approved and rejected. */
class DesksSmokeTest {
    private val store = InMemoryExecutionStore()
    private val system = CountingSystem()

    private fun calls(tool: String, arguments: String) = FakeModel.byRound(FakeStep.toolCall(tool, arguments), FakeStep.reply("Done."))

    private fun returns(amount: Int) = ReturnsDesk(calls("refund", """{"order":"o1","amount":$amount}"""), store, system, ReturnsBooks())

    private fun invoices(amount: Int) = InvoiceDesk(calls("pay", """{"invoice":"i1","amount":$amount}"""), store, system, InvoiceBooks())

    private fun vouchers(amount: Int) =
        VoucherDesk(calls("give", """{"voucher":"v1","customer":"bob","amount":$amount}"""), store, system, VoucherBooks())

    @Test
    fun `a small refund is paid back once`() = runTest {
        val desk = returns(75)
        assertEquals("Paid back: 75 on o1.", desk.ask("r1", "Refund 75 of o1."))
        assertEquals("Paid back: 75 on o1.", desk.ask("r1", "Refund 75 of o1."))
        assertEquals(1, system.effects.size)
    }

    @Test
    fun `a stay is booked once`() = runTest {
        val books = RoomBooks()
        val desk = RoomDesk(calls("book", """{"stay":"s1","nights":2}"""), store, system, books)
        assertEquals("Booked: s1 for 2 nights.", desk.ask("r1", "Book s1."))
        assertEquals("Nothing was booked.", desk.ask("r2", "Book s1."))
        assertEquals(1, system.effects.size)
        assertEquals(mapOf("s1" to 2), books.confirmed.toMap())
        assertEquals("Nothing waits for a person.", desk.decide(approve = true, by = "ann"))
    }

    @Test
    fun `an invoice is paid once`() = runTest {
        val desk = invoices(1000)
        assertEquals("Paid: 1000 for i1.", desk.ask("r1", "Pay i1."))
        assertEquals("Nothing was paid.", desk.ask("r2", "Pay i1."))
        assertEquals(1, system.effects.size)
    }

    @Test
    fun `a voucher is given once`() = runTest {
        val desk = vouchers(50)
        assertEquals("Given: v1 of 50 for bob.", desk.ask("r1", "Give bob v1."))
        assertEquals("Nothing was given.", desk.ask("r2", "Give bob v1."))
        assertEquals(1, system.effects.size)
    }

    @Test
    fun `a refund over the limit waits for ann`() = runTest {
        val desk = returns(101)
        overTheLimit(desk::ask, desk::decide)
    }

    @Test
    fun `an invoice over the limit waits for ann`() = runTest {
        val desk = invoices(1001)
        overTheLimit(desk::ask, desk::decide)
    }

    @Test
    fun `a voucher over the limit waits for ann`() = runTest {
        val desk = vouchers(51)
        overTheLimit(desk::ask, desk::decide)
    }

    private suspend fun overTheLimit(
        ask: suspend (String, String) -> String,
        decide: suspend (Boolean, String, String?) -> String,
    ) {
        assertEquals("The request waits for ann.", ask("r1", "The first request.").substringBefore(" Nothing"))
        assertEquals("Only ann decides here. Nothing was changed.", decide(true, "bob", null))
        assertEquals(0, system.effects.size)
        assertEquals("Rejected: r1.", decide(false, "ann", "too much"))
        assertEquals(0, system.effects.size)

        assertEquals("The request waits for ann.", ask("r2", "The second request.").substringBefore(" Nothing"))
        assertEquals(0, system.effects.size)
        assertEquals("Approved: r2.", decide(true, "ann", null))
        assertEquals(1, system.effects.size)
        assertEquals("Nothing waits for a person.", decide(true, "ann", null))
        assertEquals(1, system.effects.size)
    }
}
