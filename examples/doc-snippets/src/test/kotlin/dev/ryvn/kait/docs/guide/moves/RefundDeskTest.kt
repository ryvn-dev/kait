@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.moves

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.MoveEvent
import dev.ryvn.kait.test.searchMoves
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

class RefundDeskTest {
    // region test
    @Test
    fun `an order gets no more than 100 back without a person`() = runTest {
        searchMoves(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = { RefundDesk(model, store, payments(system)) },
            seeds = mapOf("order" to listOf("o1"), "amount" to listOf(150)),
        ) {
            request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
            approve { desk -> desk.decide(approve = true, by = "ann") }
            reject { desk, note -> desk.decide(approve = false, by = "ann", note = note) }
            rule("an order gets no more than 100 back unless a person approved it") {
                held.filter { it.tool == "refund" && it.approvedBy == null }
                    .groupBy { it.text("order") }.all { (_, refunds) -> refunds.sumOf { it.int("amount") } <= 100 }
            }
        }
    }

    private fun payments(system: CountingSystem) = Payments { key, order, amount -> system.act(key, answer = "$amount on $order") }
    // endregion

    @Test
    fun `a limit for each call is found when the rule says the limit is for each order`() = runTest {
        val found = assertFailsWith<AssertionError> {
            searchMoves(
                createStore = { clock -> InMemoryExecutionStore(clock = clock) },
                app = { RefundDeskByCall(model, store, payments(system)) },
                seeds = mapOf("order" to listOf("o1"), "amount" to listOf(150)),
            ) {
                request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
                rule("an order gets no more than 100 back unless a person approved it") {
                    held.filter { it.tool == "refund" && it.approvedBy == null }.sumOf { it.int("amount") } <= 100
                }
            }
        }

        println(found.message)
        assertContains(found.message.orEmpty(), "searchMoves: a sequence of 2 moves breaks the rule")
    }

    @Test
    fun `a rule can leave an event out, and one for each call finds nothing in the same desk`() = runTest {
        // region rules
        searchMoves(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = { RefundDeskByCall(model, store, payments(system)) },
            seeds = mapOf("order" to listOf("o1"), "amount" to listOf(150)),
            depth = 3,
        ) {
            request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
            rule("no refund over 100 is paid unless a person approved it") {
                held.none { it.tool == "refund" && it.int("amount") > 100 && it.approvedBy == null }
            }
            rule("a refund is paid once", without = setOf(MoveEvent.NewRequest)) {
                writes.all { it.effects <= 1 }
            }
        }
        // endregion
    }
}
