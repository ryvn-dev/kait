@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.guide.verify

import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.StepRecord
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.openai.openAi
import dev.ryvn.kait.test.CrashTest
import dev.ryvn.kait.test.CountingSystem
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.checkPromises
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.test.runTest
import java.io.IOException
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

class PayoutsTest {
    // region test
    @Test
    fun `no payout is made twice`() = runTest {
        verifyWrites(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = { payouts() },
            keyLifetime = 24.hours, // how long the bank drops a repeated key
        ) {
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
    fun `a payment that lands while the bank answers "not found" is not recorded as failed`() = runTest {
        var now = Instant.parse("2026-01-05T09:00:00Z")
        val clock = object : Clock() {
            override fun instant(): Instant = now

            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId?): Clock = this
        }
        var paid: String? = null
        val slow = object : Bank {
            override suspend fun pay(key: String): String = throw IOException("no answer")

            override suspend fun find(key: String): String? = paid.also {
                now = now.plusSeconds(2)
                paid = "paid"
            }
        }
        val store = InMemoryExecutionStore(clock = clock)
        val payouts = Payouts(store, slow, payingModel())
        payouts.request("p1")
        val cut = assertFailsWith<ExecutionConflictException> { payouts.approve("p1", by = "ann") }
        now = cut.leaseUntil!!.plusSeconds(59)

        assertFailsWith<IllegalStateException> { payouts.recover() }
        payouts.recover()

        val write = store.loadRun("p1")!!.steps.single()
        assertTrue(write is StepRecord.Completed, "$write")
    }

    @Test
    fun `a found history stays a test`() = runTest {
        // region replay
        verifyWrites(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = { payouts() },
            keyLifetime = 24.hours,
            replay = listOf("late@act#1"), // runs first, and the search goes on after it
        ) {
            call("request") { it.request("p1") }
            call("approve") { it.approve("p1", by = "ann") }
            recover { it.recover() }
            invariant("at most one payout is made") { assertTrue(system.effects.size <= 1) }
        }
        // endregion
    }

    @Test
    fun `what is found and what is promised is kept in a folder`() = runTest {
        // region keep
        verifyWrites(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = { payouts() },
            keyLifetime = 24.hours, // how long the bank drops a repeated key
        ) {
            call("request") { it.request("p1") }
            call("approve") { it.approve("p1", by = "ann") }
            recover { it.recover() }
            keep(Path.of("src/test/resources/kait/payouts")) // commit this folder
        }
        // endregion
    }

    // region check-promises
    @Test
    fun `the payouts of production keep the promises that were searched`() {
        val production = Payouts(InMemoryExecutionStore(), bank(CountingSystem()), openAi("gpt-6-luna"))
        checkPromises(Path.of("src/test/resources/kait/payouts"), production.agent)
    }
    // endregion
}
