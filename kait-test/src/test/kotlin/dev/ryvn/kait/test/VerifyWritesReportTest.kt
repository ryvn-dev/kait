@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.Turn
import dev.ryvn.kait.TurnOwner
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the report of [verifyWrites] tells the author of a scenario about a write that a call or a stop left started. */
class VerifyWritesReportTest {
    private val startedWriteEnds = "A started write ends as completed or failed, or is reported as unknown"
    private val leftStarted = "Broken rule: $startedWriteEnds."

    @Serializable
    private class Order(val id: String)

    /**
     * A small application that pays an order in a run named after it. A caller who asks again while the run is there is
     * told that it is being worked on, and nothing in the application looks at a run again that a call left.
     */
    private class Orders(private val store: ExecutionStore, private val system: CountingSystem) {
        private val owner = TurnOwner(principal = "shop", tenant = "acme")

        private val agent = createAgent {
            model = FakeModel.byRound(FakeStep.toolCall("pay", """{"id":"o1"}"""), FakeStep.reply("Paid."))
            executionStore = store
            tools {
                writeTool<Order>(
                    "pay",
                    "Pays an order",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { order, _ -> "pay-${order.id}" },
                ) { _, _, key -> system.act(key, "paid") }
            }
        }

        suspend fun place(id: String): String {
            if (store.loadRun(id) != null) return "in work"
            return said(agent.start("Pay $id.", runId = id, owner = owner))
        }

        /** Starts the run whether it is there or not. */
        suspend fun placeWithoutLooking(id: String): String = said(agent.start("Pay $id.", runId = id, owner = owner))

        /** Goes on with the runs that wait, and with no other. */
        suspend fun goOnWithWaiting(): String {
            val said = mutableListOf<String>()
            for (run in store.listResumableRuns(100)) if (run.status == RunStatus.Waiting) said += said(agent.resume(run.runId, owner))
            return said.joinToString()
        }

        suspend fun paid(id: String): Boolean = store.loadRun(id)?.run?.status == RunStatus.Finished

        private fun said(turn: Turn): String = if (turn is Turn.Completed) "paid" else turn::class.simpleName.orEmpty()
    }

    private suspend fun report(history: String, scenario: WriteScenario<Orders>.() -> Unit): String = WriteSearch(
        WriteScenario<Orders>().apply(scenario).plan({ clock -> InMemoryExecutionStore(clock = clock) }, { Orders(store, system) }, null),
        listOf(history),
        budget = 0,
        seed = 0,
    ).run().text

    /** The one line that a list of failed tests shows. */
    private fun assertFirstLine(report: String, rule: String, whose: String, history: String) = assertEquals(
        "verifyWrites found a counterexample. Broken rule: $rule. This is $whose. Replay it with replay = listOf(\"$history\")",
        report.lines().first(),
    )

    private fun found(report: String): String = report.lines().first { it.startsWith("Found: ") }

    private fun advice(report: String): String = report.lines().first { it.startsWith("What to do: ") }

    private fun assertChecksInOrder(report: String) {
        val advice = advice(report)
        val scenario = advice.indexOf("1. Is the recover { } of this scenario complete?")
        val application = advice.indexOf("2. Only then: is the application's own recovery complete?")
        assertTrue(scenario >= 0 && application > scenario, advice)
        assertContains(advice, "also when that call threw or was cut by a stop and so gave the scenario no answer to go by")
        assertContains(advice, "check(left.isEmpty()) { \"outcome unknown: \$left\" }")
        assertFalse("an id of its own" in advice, advice)
    }

    @Test
    fun `a call that threw after its write was sent is named with the run it left`(): Unit = runTest {
        val report = report("lost@act#1") {
            call("place") { it.place("o1") }
            recover { }
        }
        println(report)
        assertContains(report, leftStarted)
        assertContains(found(report), "Call \"place\" threw ")
        assertContains(found(report), "It left run \"o1\" stored as Running, with step \"tool-call:0:0\" still started.")
        assertContains(found(report), "The recover { } of this scenario ran 6 times after that and did nothing: it stored no change and asked the outside system nothing.")
        assertContains(found(report), "the last \"place\" returned \"in work\"")
        assertChecksInOrder(report)
    }

    @Test
    fun `a stop inside a call is named with the run it left`(): Unit = runTest {
        val report = report("stop-after@StepStart#1") {
            call("place") { it.place("o1") }
            recover { }
        }
        println(report)
        assertFirstLine(report, startedWriteEnds, "a rule of Kait", "stop-after@StepStart#1")
        assertContains(found(report), "The process stopped inside call \"place\"")
        assertContains(found(report), "It left run \"o1\" stored as Running, with step \"tool-call:0:0\" still started.")
        assertContains(found(report), "The recover { } of this scenario ran 6 times after that and did nothing: it stored no change and asked the outside system nothing.")
        assertChecksInOrder(report)
    }

    @Test
    fun `a recover step that did something and left the write is not said to have done nothing`(): Unit = runTest {
        val report = report("stop-after@StepStart#1") {
            call("place") { it.place("o1") }
            recover { system.find("pay-o1") }
        }
        assertContains(found(report), "The recover { } of this scenario ran 6 times after that and did not settle it.")
        assertFalse("did nothing" in found(report), report)
    }

    @Test
    fun `a last call that threw a conflict about something else is told apart from a report of the open write`(): Unit = runTest {
        val report = report("stop-after@StepStart#1") {
            call("place") { it.placeWithoutLooking("o1") }
            recover { }
        }
        println(report)
        assertContains(report, leftStarted)
        assertContains(
            found(report),
            "the last \"place\" threw ExecutionConflictException (StaleVersion), and that reason does not say that a write is open, " +
                "as StepOutcomeUnknown or StepRunning would",
        )
    }

    @Test
    fun `a scenario without a recover step is told so`(): Unit = runTest {
        val report = report("stop-after@StepStart#1") { call("place") { it.place("o1") } }
        assertContains(report, leftStarted)
        assertContains(found(report), "This scenario has no recover { }")
        assertChecksInOrder(report)
    }

    @Test
    fun `a rule of the test that a helper of recover breaks keeps the words for a rule of the test`(): Unit = runTest {
        val report = report("store-down@RunSave#3") {
            call("place") { it.place("o1") }
            recover { it.goOnWithWaiting() }
            invariant("an order is paid in the end") { assertTrue(it.paid("o1"), "o1 is not paid") }
        }
        println(report)
        assertFirstLine(report, "an order is paid in the end", "your rule", "store-down@RunSave#3")
        assertContains(advice(report), "This is a rule of your own test.")
        assertContains(
            advice(report),
            "Call \"place\" returned \"in work\" in this history and \"paid\" without a fault. A call that returns is taken as answered " +
                "and is not made again: let it throw while its work is not done.",
        )
        assertFalse("Is the recover { } of this scenario complete?" in report, report)
        assertEquals(1, report.lines().count { it.startsWith("Found: ") })
    }
}
