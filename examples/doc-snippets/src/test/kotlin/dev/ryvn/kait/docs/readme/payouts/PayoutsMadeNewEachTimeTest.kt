@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.payouts

import dev.ryvn.kait.ChatModel
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.ToolDecision
import dev.ryvn.kait.WriteRepeat
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.resume
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.test.verifyWrites
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.hours

/** The change that README.md and docs/quickstart.md ask the reader to try, and the lines of its report they show. */
class PayoutsMadeNewEachTimeTest {
    private fun payoutAgentWithoutKey(chatModel: ChatModel, store: ExecutionStore, bank: suspend (key: String) -> String) = createAgent {
        model = chatModel
        executionStore = store
        tools {
            writeTool<Payout>(
                "pay",
                "Pays a payout.",
                allow = { payout, _ -> if (payout.id == "p1") ToolDecision.Allow else ToolDecision.Deny("No such payout.") },
                repeat = WriteRepeat.NewWrite,
            ) { _, _, key -> bank(key) }
        }
    }

    @Test
    fun `a payout that every call makes anew is found when the model asks twice`() = runTest {
        val found = assertFailsWith<AssertionError> {
            verifyWrites(
                createStore = { clock -> InMemoryExecutionStore(clock = clock) },
                app = {
                    val model = FakeModel.byRound(FakeStep.toolCall("pay", """{"id":"p1"}"""), FakeStep.reply("Paid."))
                    payoutAgentWithoutKey(model, store, bank = { key -> system.act(key) })
                },
                keyLifetime = 24.hours,
            ) {
                call("pay") { agent ->
                    if (store.loadRun("p1") == null) agent.start("Pay p1.", runId = "p1", owner = null)
                    else agent.resume("p1", owner = null)
                }
            }
        }
        assertContains(
            found.message.orEmpty(),
            """
            |  4. The write with key "p1:0:0" takes effect.
            |  5. The end of step "tool-call:0:0" of run "p1", completed, is stored.
            |  6. The model has the result and asks for "pay" once more, with the same arguments [asked-again@model#1].
            |  7. The start of step "tool-call:1:0" of run "p1" is stored.
            |  8. The outside system gets a call with key "p1:1:0".
            |  9. The write with key "p1:1:0" takes effect.
            """.trimMargin(),
        )
    }
}
