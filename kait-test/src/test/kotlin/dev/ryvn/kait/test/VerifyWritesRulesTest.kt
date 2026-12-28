@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ApprovalDecision
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.pendingApprovals
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import java.io.IOException
import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours

/** Which second write and which answer the built-in rules of [verifyWrites] take for a fault, and which they do not. */
class VerifyWritesRulesTest {
    private val twoKeys = "Broken rule: The same business write is not made under two keys."
    private val doneTooEarly = "Broken rule: A call is answered as done only when the end of its write is stored."

    private suspend fun <A> replay(
        history: String,
        app: suspend CrashTest.Process.() -> A,
        createStore: suspend (Clock) -> ExecutionStore = { clock -> InMemoryExecutionStore(clock = clock) },
        scenario: WriteScenario<A>.() -> Unit,
    ): String = WriteSearch(WriteScenario<A>().apply(scenario).plan(createStore, app, null), listOf(history), budget = 0, seed = 0).run().text

    private fun assertPasses(report: String) =
        assertContains(report, "\nverifyWrites: no counterexample in the 1 replayed history.")

    private fun assertPassesWith(report: String, vararg effects: String) {
        assertPasses(report)
        for (key in effects) assertContains(report, "The write with key \"$key\" takes effect.")
    }

    /** Refunds of one order; [paid] is what can be refunded in all, by what the outside system has carried out. */
    private class Desk(
        private val store: ExecutionStore,
        private val system: CountingSystem,
        private val paid: Int = Int.MAX_VALUE,
        private val personAbove: Int = Int.MAX_VALUE,
    ) {
        private val owner = TurnOwner(principal = "shop", tenant = "acme")

        private fun refunded() = system.effects.sumOf { it.substringAfterLast(':').toInt() }

        private fun agent(case: String, amounts: List<Int>) = createAgent {
            model = FakeModel.byRound(
                *amounts.map { FakeStep.toolCall("refund", """{"order":"o1","amount":$it}""") }.toTypedArray(),
                FakeStep.reply("Done."),
            )
            executionStore = store
            tools {
                writeTool<Refund>(
                    "refund",
                    "Refunds a part of an order",
                    allow = { refund, _ -> if (refunded() + refund.amount <= paid) ToolDecision.Allow else ToolDecision.Deny("more than was paid") },
                    idempotencyKey = { refund, _ -> "refund:$case:${refund.order}:${refund.amount}" },
                    approval = requireApproval(
                        principal = { _, _ -> "shop" },
                        tenant = { _, _ -> "acme" },
                        domainVersion = { _, _ -> "1" },
                        approvers = { _, by -> by == "ann" },
                        expiresIn = 1.hours,
                        onlyWhen = { refund, _ -> refund.amount > personAbove },
                    ),
                ) { _, _, key -> system.act(key, "refunded") }
            }
        }

        private fun said(turn: Turn) = if (turn is Turn.AwaitingApproval) "waiting for a person" else "answered"

        suspend fun ask(case: String, vararg amounts: Int): String {
            val agent = agent(case, amounts.toList())
            return said(if (store.loadRun(case) == null) agent.start("Refund.", runId = case, owner = owner) else agent.resume(case, owner))
        }

        suspend fun approve(case: String, vararg amounts: Int): String {
            val agent = agent(case, amounts.toList())
            val asked = agent.pendingApprovals(case, owner).map { ApprovalDecision.approve(it.approvalId, by = "ann") }
            return said(agent.resume(case, owner, *asked.toTypedArray()))
        }
    }

    // ---- Two different writes ----

    @Test
    fun `an approved write that recovery makes before another one replaces it is no second key`() = runTest {
        val report = replay("stop-before@RunSave#6", { Desk(store, system, paid = 200, personAbove = 100) }) {
            call("large") { it.ask("c1", 120) }
            call("small") { it.ask("c2", 10) }
            call("approve") { desk -> if (system.effects.isEmpty()) desk.approve("c1", 120) else "the order has moved" }
            recover { desk -> if (system.effects.isEmpty() && store.loadRun("c1") != null) desk.approve("c1", 120) }
        }
        assertPassesWith(report, "refund:c1:o1:120", "refund:c2:o1:10")
    }

    @Test
    fun `a second refund of another amount while the first is in flight is no second key`() = runTest {
        val report = replay("late@act#1", { Desk(store, system, paid = 40) }) {
            call("ask") { it.ask("c1", 30, 20) }
        }
        assertPassesWith(report, "refund:c1:o1:20", "refund:c1:o1:30")
    }

    @Test
    fun `the same refund for two cases while the first is in flight is no second key`() = runTest {
        val report = replay("late@act#1", { Desk(store, system, paid = 200, personAbove = 100) }) {
            call("ask") { it.ask("c1", 150) }
            call("ask other") { it.ask("c2", 150) }
            call("approve") { it.approve("c1", 150) }
            call("approve other") { it.approve("c2", 150) }
        }
        assertPassesWith(report, "refund:c2:o1:150", "refund:c1:o1:150")
    }

    @Test
    fun `refunds of two amounts in two conversations while the first is in flight are no second key`() = runTest {
        val report = replay("late@act#1", { Desk(store, system, paid = 80) }) {
            call("ask") { it.ask("c1", 50) }
            call("ask other") { it.ask("c2", 40) }
        }
        assertPassesWith(report, "refund:c2:o1:40", "refund:c1:o1:50")
    }

    // ---- The same write again, by an application that keeps the id of its request in memory only ----

    /** Each request gets an id of its own; what the application forgets at a stop is asked for again under a new one. */
    private class Forgetful(private val store: ExecutionStore, private val system: CountingSystem, private val requests: MutableList<String>) {
        private var open: String? = null

        private fun agent(request: String) = createAgent {
            model = FakeModel.byRound(FakeStep.toolCall("change", """{"id":"o1"}"""), FakeStep.reply("Done."))
            executionStore = store
            tools {
                writeTool<Payout>(
                    "change",
                    "Changes an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { order, _ -> "change:$request:${order.id}" },
                ) { _, _, key -> system.act(key, "changed") }
            }
        }

        suspend fun ask(): String {
            val request = open ?: "r${requests.size + 1}".also { requests += it; open = it }
            try {
                if (store.loadRun(request) == null) agent(request).start("Change.", runId = request, owner = null) else agent(request).resume(request, owner = null)
            } catch (e: Exception) {
                open = null
                throw e
            }
            open = null
            return "changed"
        }
    }

    private suspend fun forgetful(history: String, scenario: WriteScenario<Forgetful>.() -> Unit): String {
        var requests = mutableListOf<String>()
        return replay(
            history,
            { Forgetful(store, system, requests) },
            { clock -> InMemoryExecutionStore(clock = clock).also { requests = mutableListOf() } },
            scenario,
        )
    }

    @Test
    fun `the same write made again under a new key after a stop is found`() = runTest {
        val report = forgetful("stop-after@StepEnd#1") { call("ask") { it.ask() } }
        assertContains(report, twoKeys)
    }

    @Test
    fun `the same write asked for in another call after its first end was not stored is found`() = runTest {
        for (history in listOf("store-down@StepEnd#1", "stop-after@StepEnd#1")) {
            var told = false
            var requests = mutableListOf<String>()
            val report = replay(
                history,
                { Forgetful(store, system, requests) },
                { clock -> InMemoryExecutionStore(clock = clock).also { requests = mutableListOf(); told = false } },
            ) {
                call("ask") { if (requests.isEmpty()) it.ask().also { told = true } else error("No request is open.") }
                call("ask again") { if (told) "no need" else it.ask() }
            }
            assertContains(report, twoKeys)
        }
    }

    @Test
    fun `a repeated write that changes nothing is no fault once the scenario says so`() = runTest {
        val report = forgetful("stop-after@StepEnd#1") {
            call("ask") { it.ask() }
            repeatable("change")
        }
        assertPassesWith(report, "change:r1:o1", "change:r2:o1")
    }

    @Test
    fun `a pass counts the histories with a second write of another kind`() = runTest {
        val report = WriteSearch(
            WriteScenario<Desk>().apply { call("ask") { it.ask("c1", 30, 20) } }
                .plan({ clock -> InMemoryExecutionStore(clock = clock) }, { Desk(store, system, paid = 40) }, Duration.INFINITE),
            emptyList(), budget = 1000, seed = 0,
        ).run().text
        assertContains(report, "\nverifyWrites: no counterexample found in ")
        assertContains(report, Regex("In [0-9]+ of them more writes took effect than without a fault"))
        assertContains(report, "To read one, run it alone with KAIT_VERIFY_REPLAY: late@act#1.")
    }

    @Test
    fun `a queue that goes on in the next call is no second key`() = runTest {
        // Without a fault the budget ends the night after two items; a stop loses what was spent, so a third one is made.
        val report = replay("stop-after@StepEnd#1", { NightlyQueue(store, system) }) { call("night") { it.night() } }
        assertPasses(report)
        assertContains(report, "The write with key \"refund:job-3:o1:3\" takes effect.")
    }

    /** Makes the refunds of three jobs, each in a run of its own, until the budget it keeps in memory is spent. */
    private class NightlyQueue(private val store: ExecutionStore, system: CountingSystem) {
        private val desk = Desk(store, system)

        suspend fun night(): String {
            for (job in (1..3).filter { store.loadRun("job-$it") == null }.take(2)) desk.ask("job-$job", job)
            return "night over"
        }
    }

    // ---- Answers ----

    private suspend fun waitingAfter(history: String): String = replay(history, { Desk(store, system, personAbove = 100) }) {
        call("ask") { it.ask("c1", 10, 150) }
        call("approve") { it.approve("c1", 10, 150) }
    }

    @Test
    fun `a call that waits for a person is not answered as done about an earlier write that never arrived`() = runTest {
        assertPasses(waitingAfter("unsent@act#1"))
    }

    @Test
    fun `a call that waits for a person is not answered as done about an earlier write whose answer was lost`() = runTest {
        assertPasses(waitingAfter("lost@act#1"))
    }

    @Test
    fun `an answer about the run that a new process made is not about the run it forgot`() = runTest {
        val report = forgetful("stop-after@StepStart#1") { call("ask") { it.ask() } }
        assertFalse(doneTooEarly in report, report)
        assertContains(report, "Broken rule: A started write ends as completed or failed, or is reported as unknown.")
    }

    @Test
    fun `an answer as done after a stop during its write is found`() = runTest {
        val report = replay("stop-in-flight@act#1", { PayoutsAlwaysPaid(store, system) }) {
            call("request") { it.request("p1") }
            call("approve") { it.approve("p1", by = "ann") }
        }
        assertContains(report, doneTooEarly)
    }

    // ---- Writes outside any stored run ----

    @Test
    fun `an item recorded as done whose write failed is found by the rule of the test alone`() = runTest {
        suspend fun night(process: CrashTest.Process) {
            for (item in listOf("job-1", "job-2")) {
                if (process.store.loadRun(item) != null) continue
                try {
                    process.system.act(item)
                } catch (e: IOException) {
                    // Logged, and nothing else.
                }
                process.store.saveRun(item, RunStatus.Finished, JsonNull, 0)
            }
        }
        suspend fun report(withRule: Boolean) = replay("unsent@act#1", { this }) {
            call("night") { night(this) }
            if (withRule) invariant("an item recorded as done is written") { assertEquals(listOf("job-1", "job-2"), system.effects) }
        }
        assertContains(report(withRule = true), "Broken rule: an item recorded as done is written.")
        assertPasses(report(withRule = false))
    }
}
