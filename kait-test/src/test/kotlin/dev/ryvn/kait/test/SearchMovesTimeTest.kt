@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.start
import dev.ryvn.kait.test.moves.returns.ReturnsBooks
import dev.ryvn.kait.test.moves.returns.ReturnsDesk
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/** The move "time passes" of `searchMoves`: the three bounds it goes past, and what the report says of them. */
class SearchMovesTimeTest {
    private val memory: suspend (java.time.Clock) -> ExecutionStore = { clock -> InMemoryExecutionStore(clock = clock) }

    /** A desk whose refund has a key made of the order and the amount, and which starts a new turn for every request. */
    private class KeyDesk(model: ChatModel, store: ExecutionStore, system: CountingSystem, private val turns: MutableList<String>) {
        private val agent = createAgent {
            this.model = model
            executionStore = store
            tools {
                writeTool<Refund>(
                    "refund", "Refunds an order, or a part of it",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { refund, _ -> "refund-${refund.order}-${refund.amount}" },
                ) { _, _, key -> system.act(key, "refunded") }
            }
        }

        suspend fun ask(request: String): String {
            val turn = synchronized(turns) { turns += request; turns.size }
            agent.start("Refund order o1.", runId = "$request-turn-$turn", owner = TurnOwner(principal = "shop", tenant = "acme"))
            return "asked"
        }
    }

    private suspend fun keys(keyLifetime: Duration?, without: Set<MoveEvent> = emptySet(), depth: Int = 3): MoveReport =
        searchMovesIn(memory, { KeyDesk(model, store, system, kept { mutableListOf() }) }, mapOf("order" to listOf("o1"), "amount" to listOf(75)), depth = depth, keyLifetime = keyLifetime) {
            request { desk, n -> desk.ask("request-$n") }
            rule("a refund is paid once", without) { held.groupingBy { it.key }.eachCount().values.all { it == 1 } }
        }

    private suspend fun returns(vararg replay: String): MoveReport = searchMovesIn(
        memory, { ReturnsDesk(model, store, system, kept { ReturnsBooks() }) },
        seeds = mapOf("order" to listOf("o1"), "amount" to listOf(150)), replay = replay.toList(),
    ) {
        request { desk, n -> desk.ask("request-$n", "Please pay back on order o1.") }
        approve { desk -> desk.decide(approve = true, by = "ann") }
        rule("an order gets no more than 100 back without a person") { held.filter { it.approvedBy == null }.sumOf { it.int("amount") } <= 100 }
    }

    @Test
    fun `with a lifetime the outside system drops a repeated key, and a sequence in which time passes it is found`() = runTest {
        val report = keys(keyLifetime = 24.hours)

        val found = report.found.single()
        assertEquals(3, found.length, report.text)
        assertTrue(Regex("""refund\(order=o1, amount=(\d+)\) > time-passes > refund\(order=o1, amount=\1\)""").matches(found.replay), found.replay)
        assertContains(report.text, "  2. Time passes.")
        assertContains(report.text, "       1d 0h 0m 1s pass: the clock is past the lifetime of a key")
        assertContains(report.text, "  - time-passes: time passes")
        assertContains(report.text, "Time passes moved the clock to just after the nearest of three bounds:")
        assertTrue(Regex("""  - the lifetime of a key: \d+ times?\n""").containsMatchIn(report.text), report.text)
        assertContains(report.text, "  - the expiry of a waiting approval: no value, because no approval waited when time passed")
    }

    @Test
    fun `a repeated key within its lifetime makes no new effect and the step says so`() = runTest {
        val report = searchMovesIn(
            memory, { KeyDesk(model, store, system, kept { mutableListOf() }) }, mapOf("order" to listOf("o1"), "amount" to listOf(75)),
            replay = listOf("refund(order=o1, amount=75) > refund(order=o1, amount=75)"), keyLifetime = Duration.INFINITE,
        ) {
            request { desk, n -> desk.ask("request-$n") }
            rule("a refund is paid once") { held.groupingBy { it.key }.eachCount().values.all { it == 1 } }
        }

        assertFalse(report.failed, report.text)
        assertContains(report.text, "       The outside system knows the key and answers as before: no new effect")
    }

    @Test
    fun `a rule without the move is not checked in a sequence with it, and the move is then not tried`() = runTest {
        val report = keys(keyLifetime = 24.hours, without = setOf(MoveEvent.TimePasses))

        assertEquals(emptyList(), report.found, report.text)
        assertContains(report.text, "time-passes (every rule is without it)")
        assertFalse("Time passes moved the clock" in report.text, report.text)
    }

    @Test
    fun `without a lifetime every call is a new effect and the report says that the bound had no value`() = runTest {
        val report = keys(keyLifetime = null)

        assertEquals(2, report.found.single().length, report.text)
        assertContains(report.text, "  - the lifetime of a key: no value, because keyLifetime was not passed; the outside system then takes a repeated key as a new write")
    }

    @Test
    fun `time passes a lease, after which the application settles the write, and an approval's expiry, after which no one can approve`() = runTest {
        val lease = "unsent > refund(order=o1, amount=75) > time-passes > refund(order=o1, amount=75)"
        val expiry = "refund(order=o1, amount=150) > time-passes > approve"

        val report = returns(lease, expiry)

        assertFalse(report.failed, report.text)
        assertTrue(Regex("""       \S.* pass: the clock is past the lease of a started write\n""").containsMatchIn(report.text), report.text)
        assertContains(report.text, "       The application answered: Paid back: 75 on o1.")
        assertContains(report.text, "       30d 0h 0m 1s pass: the clock is past the expiry of a waiting approval")
        assertContains(report.text, "     Its move approve could not happen")
        assertContains(report.text, "  - the lease of a started write: 1 time\n")
        assertContains(report.text, "  - the expiry of a waiting approval: 1 time\n")
        assertContains(report.text, "  - the lifetime of a key: no value, because keyLifetime was not passed")
    }

    @Test
    fun `time that has no bound to pass cannot happen, and a lifetime that is no time is refused`() = runTest {
        val report = returns("refund(order=o1, amount=75) > time-passes > refund(order=o1, amount=75)")

        assertFalse(report.failed, report.text)
        assertContains(report.text, "     Its move time-passes could not happen")
        assertContains(assertFailsWith<IllegalArgumentException> { keys(keyLifetime = Duration.ZERO) }.message.orEmpty(), "keyLifetime is 0s. Pass how long")
    }
}
