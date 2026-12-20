@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

@Serializable
private data class UncertainCharge(val account: String, val cents: Int)

class DurableStepUnknownWriteTest {
    private val remote = CopyOnWriteArrayList<String>()

    private val agent = createAgent<Unit> {
        model = FakeModel.scripted("unused")
        maxRetries = 0
        tools {
            writeTool<UncertainCharge>(
                "charge", "Charge an account",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "charge:${input.account}:${input.cents}" },
            ) { _, _, key ->
                remote += key
                throw IOException("read timed out after the provider committed the charge")
            }
        }
    }

    private val charge = ToolCall("call_1", "charge", buildJsonObject { put("account", "acme"); put("cents", 1_000) })

    @Test
    fun `a write with an unknown outcome keeps the step started when the block returns normally`() = runTest {
        val store = InMemoryExecutionStore()
        var outcome: ToolCallOutcome? = null
        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "run-e2", Unit) {
                durableStep("charge", 1, boundTo = charge.arguments) {
                    val result = tools.call(charge, 0, 0)
                    outcome = result.outcome
                    result.text
                }
            }
        }
        assertEquals(ToolCallOutcome.Unknown, outcome)
        assertEquals("KAIT-E123", thrown.code)
        assertEquals("charge:acme:1000", thrown.intentId)
        assertIs<StepRecord.Started>(store.loadRun("run-e2")!!.stepRecord(StepKey("charge", 1)))
        val resumed = assertFailsWith<ExecutionConflictException> {
            agent.runScope(store, "run-e2", Unit) {
                durableStep<String>("charge", 1, boundTo = charge.arguments) { error("must not run again") }
            }
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, resumed.reason)
        assertEquals(1, remote.size)
    }
}
