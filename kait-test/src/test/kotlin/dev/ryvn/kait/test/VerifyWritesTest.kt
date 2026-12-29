@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.test

import dev.ryvn.kait.ApprovalState
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.SimpleAgent
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.core.reconcileCompleted
import dev.ryvn.kait.core.reconcileFailed
import dev.ryvn.kait.resume
import dev.ryvn.kait.runScope
import dev.ryvn.kait.start
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonNull
import java.time.Clock
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

class VerifyWritesTest {
    private val memory: suspend (Clock) -> ExecutionStore = { clock -> InMemoryExecutionStore(clock = clock) }

    private val payouts: WriteScenario<Payouts>.() -> Unit = {
        call("request") { it.request("p1") }
        call("approve") { it.approve("p1", by = "ann") }
        recover { it.recover() }
    }

    private suspend fun <A> search(
        app: suspend CrashTest.Process.() -> A,
        keyLifetime: Duration? = null,
        replay: List<String> = emptyList(),
        budget: Int = 1000,
        seed: Long = 0,
        scenario: WriteScenario<A>.() -> Unit,
    ): SearchReport = WriteSearch(WriteScenario<A>().apply(scenario).plan(memory, app, keyLifetime), replay, budget, seed).run()

    private fun replayIn(text: String): String = Regex("replay = listOf\\(\"([^\"]+)\"\\)").find(text)!!.groupValues[1]

    /** The report of a search that must find something: the verdict and its replay stand on the first screen. */
    private suspend fun found(
        rule: String,
        app: suspend CrashTest.Process.() -> Payouts,
        keyLifetime: Duration? = null,
        seed: Long = 0,
    ): SearchReport {
        val report = search(app, keyLifetime, seed = seed, scenario = payouts)
        assertTrue(report.failed, report.text)
        val firstScreen = report.text.take(1500)
        assertContains(firstScreen, "Broken rule: $rule.")
        assertContains(firstScreen, "What to do: ")
        assertContains(report.text, "Not searched:")
        assertNoClaim(report.text)

        val id = replayIn(report.text)
        assertContains(firstScreen, "Add  replay = listOf(\"$id\")  to verifyWrites(...) and leave it there: it runs first, and the search goes on after it.")
        assertContains(report.text, "\nTo run it alone, change no code: KAIT_VERIFY_REPLAY=\"$id\" ./gradlew -p kait-test test --rerun --tests \"VerifyWritesTest.")
        assertFalse("budget = 0" in report.text, "an instruction that has to be undone: ${report.text}")
        val replayed = search(app, keyLifetime, replay = listOf(id), budget = 0, scenario = payouts)
        assertEquals(historyIn(report.text), historyIn(replayed.text), "the replay of $id went another way")
        assertFalse(search({ Payouts(store, system) }, keyLifetime, listOf(id), budget = 0, scenario = payouts).failed, "the right one fails $id")
        return report
    }

    private fun historyIn(text: String): List<String> = text.lines().filter { Regex(" +[0-9]+\\. .*").matches(it) }

    private fun assertNoClaim(text: String) {
        assertFalse(Regex("\\b(prove[nds]?|guarantee[ds]?|verified|safe)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text), text)
    }

    private suspend fun unusable(expected: String, search: suspend () -> SearchReport) {
        val report = search()
        assertTrue(report.failed, report.text)
        assertTrue(report.text.startsWith("verifyWrites cannot search: "), report.text)
        assertContains(report.text, expected)
    }

    // ---- What it finds ----

    @Test
    fun `an application that waits for the lease before it asks passes`() = runTest {
        val report = search({ Payouts(store, system) }, keyLifetime = Duration.INFINITE, scenario = payouts)

        assertFalse(report.failed, report.text)
        assertContains(report.text, "\nverifyWrites: no counterexample found in ")
        for (kind in FaultKind.entries - FaultKind.KeyOver - FaultKind.StopAfterAnswer) assertContains(report.text, " x ${kind.id}: ")
        assertFalse("stop-after-answer" in report.text, "only an application that stops at its own commits has it: ${report.text}")
        // The rows of what is not established come first; the counts stand on the first screen after them.
        assertContains(report.text.substringAfter("\nverifyWrites: ").take(1500), "with two faults, seed 0")
        // The payout is not made where the approval expired or the call never arrived, and nowhere else.
        assertContains(
            report.text,
            "run it alone with KAIT_VERIFY_REPLAY: again-later@request#1, approval-over@approve#1, approval-over@ApprovalDecision#1, " +
                "approval-over@StepStart#1, stop-after@StepStart#1, unsent@act#1.",
        )
        assertContains(report.text, "Not searched:")
        assertNoClaim(report.text)
    }

    @Test
    fun `a write failed while its call was still in flight is found, printed and replayed`() = runTest {
        val report = found("A write stored as failed took no effect", { PayoutsAskingTooEarly(store, system) })

        assertEquals("late@act#1", replayIn(report.text))
        assertContains(
            report.text.take(1500),
            "What to do: The application took \"not found\" for \"did not happen\" while the first call was still in flight. " +
                "Look at startedHere of the ExecutionConflictException",
        )
        val steps = historyIn(report.text).map { it.trim().substringAfter(". ") }
        val told = listOf(
            "The caller calls \"approve\".",
            "The outside system gets a call with key \"pay-p1\". The connection breaks, the application sees an IOException, and the " +
                "outside system goes on working [late@act#1].",
            "The application asks the outside system about key \"pay-p1\": not found.",
            "The end of step \"tool-call:0:0\" of run \"p1\", failed, is stored.",
            "\"approve\" returns \"not paid\".",
            "Meanwhile the outside system carries out the earlier call with key \"pay-p1\".",
            "The write with key \"pay-p1\" takes effect.",
        )
        assertEquals(told, steps.filter { it in told })
        assertEquals(told.last(), steps.last(), "the history goes on after the rule broke")
    }

    @Test
    fun `under a lease the store refuses to record a write as failed that may still be in flight`() = runTest {
        val early: suspend CrashTest.Process.() -> Payouts = { PayoutsAskingTooEarly(store, system, leased = true) }

        val searched = search(early, keyLifetime = Duration.INFINITE, scenario = payouts)
        assertFalse(searched.failed, searched.text)
        val report = search(early, keyLifetime = Duration.INFINITE, replay = listOf("late@act#1"), budget = 0, scenario = payouts)
        assertFalse(report.failed, report.text)
        val steps = historyIn(report.text).map { it.trim().substringAfter(". ") }
        val asked = steps.indexOf("The application asks the outside system about key \"pay-p1\": not found.")
        assertTrue(steps[asked + 1].startsWith("\"approve\" throws ExecutionConflictException (StepRunning"), "$steps")
        assertContains(steps, "The end of step \"tool-call:0:0\" of run \"p1\", completed, is stored.")
    }

    @Test
    fun `a payment made again after a restart is found`() = runTest {
        val report = found("One idempotency key takes effect once", { PayoutsPayingAgain(store, system) })
        assertContains(report.text, "key \"pay-p1\" took effect 2 times")
    }

    @Test
    fun `a call answered as done while the end of its write is not stored is found`() = runTest {
        val report = found("A call is answered as done only when the end of its write is stored", { PayoutsAlwaysPaid(store, system) })
        assertContains(report.text, "\"approve\" returned \"paid\", as it does without a fault")
    }

    @Test
    fun `an approval used for two payments is found`() = runTest {
        val report = search({ PayoutsApprovedTwice(store, system) }, keyLifetime = Duration.INFINITE) { call("approve") { it.approve("p1") } }

        assertTrue(report.failed, report.text)
        assertContains(report.text, "Broken rule: The same business write is not made under two keys.")
        assertContains(report.text, "under the keys \"pay-p1-1\", \"pay-p1-2\". 2 effects in all, 1 without a fault")

        val twice = search({ PayoutsApprovedTwice(store, system) }, replay = listOf("again@approve#1"), budget = 0) { call("approve") { it.approve("p1") } }
        assertContains(twice.text, "The caller got the answer and asks once more [again@approve#1].")
    }

    @Test
    fun `an open write recorded as made is found`() = runTest {
        found("A write stored as completed took effect", { PayoutsAssumingPaid(store, system) })
    }

    @Test
    fun `an open write that nobody hears of is found`() = runTest {
        found("A started write ends as completed or failed, or is reported as unknown", { PayoutsKeepingQuiet(store, system) })
    }

    @Test
    fun `a fault that needs two things to go wrong is found by a pair`() = runTest {
        val report = found("A write stored as failed took no effect", { PayoutsMisreadingTheQuestion(store, system) }, keyLifetime = Duration.INFINITE)

        assertContains(replayIn(report.text), " + find-down@find#1")
        assertContains(report.text, "none breaks a rule; then two faults")
    }

    @Test
    fun `a recovery that asks about the write it has just sent is found by a pair`() = runTest {
        val report = found("A write stored as failed took no effect", { PayoutsAskingAboutItsOwn(store, system) }, keyLifetime = Duration.INFINITE)

        assertContains(replayIn(report.text), "late@act#")
        assertContains(report.text, "The application runs recover.")
    }

    @Test
    fun `a repeated key counts once within the lifetime the outside system keeps it`() = runTest {
        found("One idempotency key takes effect once", { PayoutsSendingAgain(store, system) })
        val kept = search({ PayoutsSendingAgain(store, system) }, keyLifetime = 24.hours, scenario = payouts)
        assertFalse(kept.failed, kept.text)

        // Within its lifetime the repeated payment is dropped; after it, the same key pays again.
        val late = found("One idempotency key takes effect once", { PayoutsPayingAgain(store, system) }, keyLifetime = 24.hours)
        assertContains(replayIn(late.text), "key-over@")
    }

    @Test
    fun `a key the outside system keeps for ever takes effect once, however late it is repeated`() = runTest {
        val dropped = found("One idempotency key takes effect once", { PayoutsPayingAgain(store, system) }, keyLifetime = 365.days)
        assertContains(replayIn(dropped.text), "key-over@")

        val kept = search({ PayoutsPayingAgain(store, system) }, keyLifetime = Duration.INFINITE, scenario = payouts)

        assertFalse(kept.failed, kept.text)
        // No history lets the clock pass the lifetime; the row about a lifetime the configuration does not declare still names the fault.
        assertFalse(" x key-over" in kept.text || "key-over@" in kept.text, kept.text)
        val again = search({ PayoutsPayingAgain(store, system) }, keyLifetime = Duration.INFINITE, replay = listOf("again-later@approve#1"), budget = 0, scenario = payouts)
        assertFalse(again.failed, again.text)
        assertContains(again.text, "1d pass, and the caller who got the answer asks once more")
        verifyWrites(memory, { PayoutsPayingAgain(store, system) }, keyLifetime = Duration.INFINITE, scenario = payouts)
    }

    @Test
    fun `two writes of one reply are each made once`() = runTest {
        suspend fun CrashTest.Process.book(agent: SimpleAgent) {
            while (true) {
                try {
                    if (store.loadRun("r1") == null) agent.start("Book", runId = "r1", owner = null) else agent.resume("r1", owner = null)
                    return
                } catch (e: ExecutionConflictException) {
                    if (e.reason == ExecutionConflictReason.RunFinished) return
                    val step = e.step.takeIf { e.reason == ExecutionConflictReason.StepOutcomeUnknown && !e.startedHere } ?: throw e
                    val answer = system.find(if (step.id.endsWith(":0")) "room-101" else "room-102")
                    if (answer != null) store.reconcileCompleted("r1", step, answer) else store.reconcileFailed("r1", step, "not booked")
                }
            }
        }

        val report = search({ bookingAgent(store, system) }, keyLifetime = Duration.INFINITE) { call("book") { book(it) } }

        assertFalse(report.failed, report.text)
        assertContains(report.text, "act#2")
    }

    @Test
    fun `the outside call of a durable step is searched too`() = runTest {
        val report = search({ createAgent { model = FakeModel.scripted("unused") } }) {
            call("ship") { agent ->
                agent.runScope(store, "s1", Unit) { durableStep<String>("ship", 0, "order-1") { system.act("ship-1") } }
            }
        }

        assertFalse(report.failed, report.text)
        assertFalse(report.text.contains("outside any stored write"))
        assertEquals(
            "The calls of the scenario were made in its order, and no tool call of a model stored a write. Other orders of calls: searchMoves.",
            report.text.lines().first(),
        )
    }

    @Test
    fun `an outside call without a time limit is found`() = runTest {
        val report = search({ system }) {
            call("pay") {
                store.startStep("r1", StepKey("pay", 0), JsonNull, store.saveRun("r1", RunStatus.Running, JsonNull, 0))
                it.act("k")
                store.completeStep("r1", StepKey("pay", 0), JsonNull, store.loadRun("r1")!!.run.version)
            }
        }

        assertContains(report.text, "Every call ends")
        assertContains(report.text, "hang@act#1")
    }

    @Test
    fun `invariants of the test are checked at the end of every history`() = runTest {
        val report = search({ Payouts(store, system) }) {
            payouts()
            invariant("a payout that was asked for is paid") { assertEquals(listOf("pay-p1"), system.effects) }
        }

        assertTrue(report.failed, report.text)
        assertContains(report.text, "Broken rule: a payout that was asked for is paid.")
        assertContains(report.text, "Nothing took effect. Without a fault: \"pay-p1\".")
        assertContains(report.text, "or let the rule allow a write that is missing when the caller was told so.")
        assertContains(report.text.take(1500), "Add  replay = listOf(")
        assertFalse(report.text.contains("The rule held until"), report.text)
    }

    private fun refunded(system: CountingSystem): Int = system.effects.sumOf { it.substringAfterLast('-').toInt() }

    @Test
    fun `a limit checked for each call is found by an invariant when the model splits the amount`() = runTest {
        val limit: WriteScenario<Refunds>.() -> Unit = {
            call("refund") { it.refund("o1") }
            invariant("at most 100 is refunded for an order without a person") { assertTrue(refunded(system) <= 100, "${refunded(system)} was refunded") }
        }
        val split = search({ Refunds(store, system, 80, 70, 10) }, scenario = limit)

        assertTrue(split.failed, split.text)
        val firstScreen = split.text.take(1500)
        assertContains(firstScreen, "Broken rule: at most 100 is refunded for an order without a person.")
        assertContains(
            firstScreen,
            "Found: 160 was refunded. The rule held until the write with key \"refund-o1-70\" took effect. " +
                "Effects at the end: \"refund-o1-80\", \"refund-o1-70\", \"refund-o1-10\".",
        )
        assertContains(firstScreen, "A check made for each call does not see the writes before it.")
        assertContains(firstScreen, "It needs no fault: every run of the scenario breaks this rule.")
        assertTrue(split.text.lines().first().endsWith("without a person. This is your rule. It breaks without a fault."), split.text)
        assertFalse(split.text.contains("replay = listOf("), split.text)
        assertEquals("  8. The write with key \"refund-o1-70\" takes effect.", historyIn(split.text).last(), "the history ends where the rule broke")

        val whole = search({ Refunds(store, system, 60, 30) }, keyLifetime = Duration.INFINITE, scenario = limit)
        assertFalse(whole.failed, whole.text)
    }

    @Test
    fun `a limit that counts the turn's earlier writes holds in every history of a split amount`() = runTest {
        val report = search({ Refunds(store, system, 80, 70, 10, counts = true) }, keyLifetime = Duration.INFINITE) {
            call("refund") { it.refund("o1") }
            call("approve") { it.approve("o1") }
            recover { it.refund("o1") }
            invariant("at most 100 is refunded for an order without a person") {
                val approved = store.loadRun("o1")?.approvals.orEmpty().filter { it.state == ApprovalState.Approved }
                    .sumOf { listOf(80, 70, 10)[it.binding.step.id.substringAfterLast(':').toInt()] }
                assertTrue(refunded(system) <= 100 + approved, "${refunded(system)} was refunded, and a person agreed to $approved")
            }
        }

        assertFalse(report.failed, report.text)
    }

    @Test
    fun `the report of an invariant names a write only when that write broke it`() = runTest {
        suspend fun broken(check: suspend CrashTest.Process.(Refunds) -> Unit): String =
            search({ Refunds(store, system, 60, 30) }) { call("refund") { it.refund("o1") }; invariant("a rule", check) }.text

        assertFalse(broken { assertTrue(system.calls.size <= 1) }.contains("The rule held until"), "it was the call and not its effect")
        assertFalse(broken { assertTrue(store.loadRun("o1") == null) }.contains("The rule held until"), "it has nothing to do with the effects")
        assertContains(broken { assertTrue(system.effects.isEmpty()) }, "The rule held until the write with key \"refund-o1-60\" took effect.")
        assertContains(broken { system.effects.single() }, "Found: IllegalArgumentException: List has more than one element. The rule held until the write with key \"refund-o1-30\"")
        assertContains(broken { throw AssertionError() }, "Found: the check failed without a message. Effects at the end: ")
    }

    @Test
    fun `a failed check inside a call is a counterexample`() = runTest {
        val report = search({ Payouts(store, system) }) {
            call("request") { it.request("p1") }
            call("approve") { assertEquals("paid", it.approve("p1", by = "ann")) }
            recover { it.recover() }
        }

        assertTrue(report.failed, report.text)
        assertContains(report.text, "Broken rule: The check in call(\"approve\") holds. This is your rule. ")
        assertContains(report.text, "Put what is true only at the end into invariant(...).")
    }

    @Test
    fun `what survives a stop beside the store is made in createStore`() = runTest {
        var ledger = mutableListOf<String>()
        verifyWrites(
            createStore = { clock -> InMemoryExecutionStore(clock = clock).also { ledger = mutableListOf() } },
            app = { Payouts(store, system) },
            keyLifetime = Duration.INFINITE,
            budget = 100,
        ) {
            call("request") { if ("p1" !in ledger) ledger += "p1"; it.request("p1") }
            call("approve") { it.approve("p1", by = "ann") }
            recover { it.recover() }
            invariant("the ledger holds each payout once") { assertEquals(listOf("p1"), ledger) }
        }
    }

    // ---- Between the stored start of an approved write and its handler ----

    private suspend fun replayed(id: String): List<String> {
        val report = search({ Payouts(store, system) }, replay = listOf(id), budget = 0, scenario = payouts)
        assertFalse(report.failed, report.text)
        assertFalse(report.text.contains("The outside system gets a call"), report.text)
        return historyIn(report.text).map { it.trim().substringAfter(". ") }
    }

    @Test
    fun `a stop between the stored start and the handler leaves a payment that was never sent`() = runTest {
        // The application sees StepRunning until the lease is over, then StepOutcomeUnknown, asks, and records "not paid".
        val steps = replayed("stop-after@StepStart#1")

        val start = steps.indexOf("The start of step \"tool-call:0:0\" of run \"p1\" is stored.")
        assertEquals("The process stops right after the start of step \"tool-call:0:0\" of run \"p1\" is stored [stop-after@StepStart#1].", steps[start + 1])
        assertTrue(steps.any { it.startsWith("The caller calls \"approve\" again, which throws ExecutionConflictException (StepRunning): ") }, "$steps")
        assertContains(steps, "The application asks the outside system about key \"pay-p1\": not found.")
        assertContains(steps, "The end of step \"tool-call:0:0\" of run \"p1\", failed, is stored.")
        assertEquals("The caller calls \"approve\" again, which returns \"not paid\".", steps.last())
    }

    @Test
    fun `an approval that expires before the start is stored leaves a payment that was never sent`() = runTest {
        // The worker stood still for that hour, so its lease of the run is over as well and the store refuses the start.
        val steps = replayed("approval-over@StepStart#1")

        val over = steps.indexOf("1h 0m 1s pass: the approval has expired [approval-over@StepStart#1].")
        assertTrue(steps[over + 1].startsWith("\"approve\" throws ExecutionConflictException (StaleVersion): "), "$steps")
        assertFalse(steps.any { it.startsWith("The start of step") }, "$steps")
        assertContains(steps, "The caller calls \"approve\" again, which returns \"not paid\".", "$steps")
    }

    // ---- The search itself ----

    @Test
    fun `the same seed gives the same search and another seed another order`() = runTest {
        val app: suspend CrashTest.Process.() -> Payouts = { PayoutsMisreadingTheQuestion(store, system) }
        val one = search(app, seed = 7, scenario = payouts)

        assertEquals(one.text, search(app, seed = 7, scenario = payouts).text)
        assertNotEquals(1, (0L..5L).map { search(app, seed = it, scenario = payouts).histories }.toSet().size)
    }

    @Test
    fun `the budget is kept and what it leaves out is reported`() = runTest {
        val whole = search({ Payouts(store, system) }, keyLifetime = Duration.INFINITE, budget = 100_000, scenario = payouts)
        val (one, two) = Regex("([0-9]+) of \\1 with one fault\\n +([0-9]+) of \\2 with two faults").find(whole.text)!!.destructured
            .let { (a, b) -> a.toInt() to b.toInt() }
        assertEquals(2 + one + two, whole.histories)
        assertFalse(whole.text.contains("beyond budget"))

        val some = search({ Payouts(store, system) }, keyLifetime = Duration.INFINITE, budget = one + 11, scenario = payouts)
        assertEquals(2 + one + 11, some.histories)
        assertContains(some.text, "$one of $one with one fault")
        assertContains(some.text, "11 of $two with two faults")
        assertContains(some.text, "${two - 11} histories with two faults, beyond budget = ${one + 11}")

        val few = search({ Payouts(store, system) }, budget = 10, scenario = payouts)
        assertEquals(12, few.histories)
        assertContains(few.text, "10 of $one with one fault")
        assertContains(few.text, "${one - 10} histories with one fault, beyond budget = 10")
    }

    @Test
    fun `it works in runBlocking and says what it leaves out there`() = runBlocking {
        val report = search({ Payouts(store, system) }, budget = 25, scenario = payouts)

        assertFalse(report.failed, report.text)
        assertContains(report.text, "an outside call that is never answered; run the test in runTest for that")
    }

    @Test
    fun `where delays really wait it ends early and says so`() = runBlocking {
        val plan = WriteScenario<SimpleAgent>().apply {
            call("ship") { agent -> agent.runScope(store, "s1", Unit) { durableStep<String>("ship", 0, "order-1") { system.act("ship-1") } } }
        }.plan(memory, { createAgent { model = FakeModel.scripted("unused") } }, null)

        val report = WriteSearch(plan, emptyList(), budget = 1000, seed = 0, realTimeLimit = Duration.ZERO).run()

        assertFalse(report.failed, report.text)
        assertContains(report.text, Regex("([0-9]+) of \\1 with one fault\\n +0 of "))
        assertContains(report.text, "as 0s were over: delays really wait in runBlocking; run the test in runTest")
    }

    @Test
    fun `a script that begins again after a restart is named as the cause`() = runTest {
        val report = search({
            bookingAgent(store, system, model = FakeModel.ofSteps(bookRooms("101"), FakeStep.reply("Booked."), FakeStep.reply("Booked.")))
        }, replay = listOf("stop-after@StepEnd#1"), budget = 0) {
            call("book") { if (store.loadRun("r1") == null) it.start("Book", runId = "r1", owner = null) else it.resume("r1", owner = null) }
        }

        assertTrue(report.failed, report.text)
        assertContains(report.text, "that script begins again after a restart. Use FakeModel.byRound.")
    }

    @Test
    fun `verifyWrites throws a counterexample and returns without one`() = runTest {
        val broken = assertFailsWith<AssertionError> {
            verifyWrites(memory, { PayoutsAskingTooEarly(store, system) }, replay = listOf("late@act#1"), scenario = payouts)
        }
        assertContains(broken.message!!, "It was replayed; nothing else was searched.")
        verifyWrites(memory, { Payouts(store, system) }, replay = listOf("late@act#1"), budget = 0, scenario = payouts)
    }

    /** What `verifyWrites` prints or throws when KAIT_VERIFY_REPLAY is [variable]. */
    private suspend fun alone(variable: String, app: suspend CrashTest.Process.() -> Payouts): Pair<Boolean, String> {
        val printed = StringBuilder()
        val thrown = runCatching {
            verifyWritesIn(
                BaselineMode.Compare, memory, app, keyLifetime = Duration.INFINITE, replay = listOf("lost@act#1"), budget = 1000,
                print = { printed.append(it) }, replayVariable = variable, scenario = payouts,
            )
        }.exceptionOrNull()
        return if (thrown == null) false to printed.toString() else true to (thrown as AssertionError).message!!
    }

    @Test
    fun `histories named by the environment run alone and the first line says that nothing was searched`() = runTest {
        val nothing = "KAIT_VERIFY_REPLAY is set, so nothing was searched. "

        val (failed, found) = alone("late@act#1") { PayoutsAskingTooEarly(store, system) }
        assertTrue(failed, found)
        assertTrue(found.startsWith("${nothing}verifyWrites found a counterexample. Broken rule: A write stored as failed took no effect."), found)

        val (broke, passed) = alone(" late@act#1, again@approve#1 + again-later@approve#1 ") { Payouts(store, system) }
        assertFalse(broke, passed)
        assertEquals(
            "${nothing}Only these ran: late@act#1, again@approve#1 + again-later@approve#1. To search, run the test without it, in Gradle with --rerun.",
            passed.lines().first(),
        )
        assertContains(passed, "no counterexample in the 2 replayed histories. Nothing was searched (KAIT_VERIFY_REPLAY is set).")
        assertContains(passed, "The history, late@act#1:")
        assertFalse("lost@act#1" in passed, "the replay of the test ran too: $passed")

        val (refused, other) = alone("late@act#7") { Payouts(store, system) }
        assertTrue(refused, other)
        assertTrue(other.startsWith("${nothing}verifyWrites cannot search: KAIT_VERIFY_REPLAY names \"late@act#7\", and the scenario has no act#7. It has "), other)
        assertContains(other, "If the report of another test named it, run only that test.")

        assertContains(alone(" ") { Payouts(store, system) }.second, "verifyWrites: no counterexample found in ")
    }

    // ---- What it refuses ----

    @Test
    fun `a scenario that shows nothing is refused with the way out`() = runTest {
        val app: suspend CrashTest.Process.() -> Payouts = { Payouts(store, system) }
        unusable("Let the write tool's handler call system.act(key)") { search(app) { call("request") { it.request("p1") } } }
        unusable("the application stored nothing") { search({ system }) { call("pay") { it.act("k") } } }
        unusable("call(\"approve\") throws without any fault") {
            search(app) {
                call("request") { it.request("p1") }
                call("approve") { it.approve("p1", by = "mallory") }
            }
        }
        unusable("does not go the same way each time") {
            var ids = 0
            search(app) {
                call("request") { it.request("p1") }
                call("approve") { it.approve("p1", by = "ann") }
                call("ask") { repeat(++ids) { system.find("pay-p1") } }
            }
        }
        unusable("did not end within 1h") {
            search(app) { call("wait") { awaitCancellation() } }
        }
        unusable("more than 3000") {
            search(app) { call("poll") { while (true) system.find("k") } }
        }
    }

    @Test
    fun `a script without a reply for a request is refused, and is no broken rule`() = runTest {
        val call = FakeStep.toolCall("refund", """{"order":"o1","amount":1}""")

        unusable("call(\"refund\") asked the model for a reply its script does not have: FakeModel script exhausted: no step left for model call #2.") {
            search({
                createAgent {
                    model = FakeModel.ofSteps(call)
                    executionStore = store
                    tools {
                        writeTool<Refund>("refund", "Refunds an order", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { refund, _ -> refund.order }) { _, _, key ->
                            system.act(key)
                        }
                    }
                }
            }) { call("refund") { it.start("Refund o1.", runId = "r1", owner = null) } }
        }
    }

    @Test
    fun `a store with another clock or with runs in it is refused`() = runTest {
        suspend fun on(createStore: suspend (Clock) -> ExecutionStore) =
            WriteSearch(WriteScenario<Payouts>().apply(payouts).plan(createStore, { Payouts(store, system) }, null), emptyList(), 10, 0).run()

        unusable("reads another clock") { on { InMemoryExecutionStore() } }
        var kept: ExecutionStore? = null
        unusable("already holds runs") {
            on { clock -> kept ?: InMemoryExecutionStore(clock = clock).also { it.saveRun("old", RunStatus.Running, JsonNull, 0); kept = it } }
        }
    }

    @Test
    fun `a history that cannot be replayed is refused`() = runTest {
        val app: suspend CrashTest.Process.() -> Payouts = { Payouts(store, system) }
        unusable("has no act#7") { search(app, replay = listOf("late@act#7"), scenario = payouts) }
        for (wrong in listOf("", "late", "later@act#1", "late@act#0", "late@act#1, lost@act#1")) {
            val refused = assertFailsWith<IllegalArgumentException> { search(app, replay = listOf(wrong), scenario = payouts) }
            assertContains(refused.message!!, "Copy the text after")
        }
        val gone = search(app, replay = listOf("late@act#1 + again@approve#9"), budget = 0, scenario = payouts)
        assertFalse(gone.failed)
        assertContains(gone.text, "Never reached: again@approve#9")
        unusable("budget is 0 and replay is empty") { search(app, budget = 0, scenario = payouts) }
    }

    @Test
    fun `wrong arguments are refused at once`() = runTest {
        suspend fun refused(expected: String, scenario: WriteScenario<Payouts>.() -> Unit) = assertContains(
            assertFailsWith<IllegalArgumentException> { verifyWrites(memory, { Payouts(store, system) }, scenario = scenario) }.message!!, expected,
        )
        refused("verifyWrites got no call") { }
        refused("is there twice") { call("a") { }; call("a") { } }
        refused("pass a name of letters") { call("a@b") { } }
        refused("other than act") { call("recover") { } }
        refused("recover { } is there twice") { recover { }; recover { } }
        refused("blank rule") { invariant(" ") { } }
        refused("repeatable got a blank name") { repeatable(" ") }
        assertFailsWith<IllegalArgumentException> { verifyWrites(memory, { Payouts(store, system) }, budget = -1, scenario = payouts) }
        assertFailsWith<IllegalArgumentException> { verifyWrites(memory, { Payouts(store, system) }, keyLifetime = Duration.ZERO, scenario = payouts) }
        assertFailsWith<IllegalArgumentException> { verifyWrites(memory, { Payouts(store, system) }, keyLifetime = -Duration.INFINITE, scenario = payouts) }
    }
}
