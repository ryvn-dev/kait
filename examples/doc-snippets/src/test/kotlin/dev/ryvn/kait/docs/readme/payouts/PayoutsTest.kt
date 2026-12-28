@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.docs.readme.payouts

import dev.ryvn.kait.*
import dev.ryvn.kait.core.*
import dev.ryvn.kait.test.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.time.Duration.Companion.hours

@Serializable
data class Payout(val id: String)

fun payoutAgent(chatModel: ChatModel, store: ExecutionStore, bank: suspend (key: String) -> String) = createAgent {
    model = chatModel
    executionStore = store
    tools {
        writeTool<Payout>(
            "pay",
            "Pays a payout.",
            allow = { payout, _ -> if (payout.id == "p1") ToolDecision.Allow else ToolDecision.Deny("No such payout.") },
            idempotencyKey = { payout, _ -> "pay-${payout.id}" },
        ) { _, _, key -> bank(key) }
    }
}

class PayoutsTest {
    private fun scriptedModel() = FakeModel.byRound(FakeStep.toolCall("pay", """{"id":"p1"}"""), FakeStep.reply("Paid."))

    @Test
    fun `no payout is made twice`() = runTest {
        verifyWrites(
            createStore = { clock -> InMemoryExecutionStore(clock = clock) },
            app = { payoutAgent(scriptedModel(), store, bank = { key -> system.act(key) }) },
            keyLifetime = 24.hours,
        ) {
            call("pay") { agent ->
                if (store.loadRun("p1") == null) agent.start("Pay p1.", runId = "p1", owner = null)
                else agent.resume("p1", owner = null)
            }
        }
    }
}
