@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.payouts

import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith

/** The change that README.md and docs/quickstart.md ask the reader to try, and the lines of its report they show. */
class PayoutsSentAgainTest {
    @Test
    fun `a payout sent again after a lost answer is found`() = runTest {
        val found = assertFailsWith<AssertionError> {
            verifyWrites(
                createStore = { clock -> InMemoryExecutionStore(clock = clock) },
                app = {
                    val model = FakeModel.byRound(FakeStep.toolCall("pay", """{"id":"p1"}"""), FakeStep.reply("Paid."))
                    payoutAgent(model, store, bank = { key -> try { system.act(key) } catch (e: IOException) { system.act(key) } })
                },
            ) {
                call("pay") { agent ->
                    if (store.loadRun("p1") == null) agent.start("Pay p1.", runId = "p1") else agent.resume("p1", owner = null)
                }
            }
        }
        assertContains(
            found.message.orEmpty(),
            """
            |  3. The outside system gets a call with key "p1:0:0".
            |  4. The write with key "p1:0:0" takes effect.
            |  5. Its answer is lost: the application sees an IOException [lost@act#1].
            |  6. The outside system gets a call with key "p1:0:0".
            |  7. The write with key "p1:0:0" takes effect, for the second time.
            """.trimMargin(),
        )
    }
}
