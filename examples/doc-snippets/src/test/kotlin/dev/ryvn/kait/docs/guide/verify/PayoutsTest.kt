@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.verify

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.test.runTest
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertTrue

class PayoutsTest {
    // region test
    @Test
    fun `no payout is made twice`() = runTest {
        verifyWrites(createStore = { clock -> InMemoryExecutionStore(clock = clock) }, app = { payouts() }) {
            call("request") { it.request("p1") }
            call("approve") { it.approve("p1", by = "ann") }
            recover { it.recover() }
        }
    }

    private fun CrashTest.Process.payouts() = Payouts(store, bank(system), payingModel())

    private fun bank(system: CountingSystem) = object : Bank {
        override suspend fun pay(key: String): String = system.act(key, answer = "paid")

        override suspend fun find(key: String): String? = system.find(key)
    }

    private fun payingModel() = FakeModel.byRound(FakeStep.toolCall("pay", """{"id":"p1"}"""), FakeStep.reply("Done."))
    // endregion

    @Test
    fun `a found history stays a test`() = runTest {
        // region replay
        verifyWrites(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = { payouts() },
            replay = listOf("late@act#1"), // runs before the search; with budget = 0 it runs alone
        ) {
            call("request") { it.request("p1") }
            call("approve") { it.approve("p1", by = "ann") }
            recover { it.recover() }
            invariant("at most one payout is made") { assertTrue(system.effects.size <= 1) }
        }
        // endregion
    }

    @Test
    fun `what the search covers is kept as a file`() = runTest {
        // region baseline
        verifyWrites(createStore = { clock -> InMemoryExecutionStore(clock = clock) }, app = { payouts() }) {
            call("request") { it.request("p1") }
            call("approve") { it.approve("p1", by = "ann") }
            recover { it.recover() }
            baseline(Path.of("kait-verify.json")) // compared when the file is there; written on request
        }
        // endregion
    }
}
