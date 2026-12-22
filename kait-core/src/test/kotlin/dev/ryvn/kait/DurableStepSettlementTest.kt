@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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
private data class SettlementCharge(val account: String, val cents: Int)

/** What a durable step records when its block ends in a way that does not say whether its effect happened. */
class DurableStepSettlementTest {
    private val remote = CopyOnWriteArrayList<String>()

    private val agent = createAgent<Unit> {
        model = FakeModel.scripted("unused")
        maxRetries = 0
        tools {
            writeTool<SettlementCharge>(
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
    fun `a block that sees an unknown write and then throws something else leaves the step started`() = runTest {
        val store = InMemoryExecutionStore()
        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "caught", Unit) {
                durableStep<String>("charge", 1, boundTo = charge.arguments) {
                    val result = tools.call(charge, 0, 0)
                    check(!result.isError) { "the charge did not go through" }
                    result.text
                }
            }
        }
        assertEquals("charge:acme:1000", thrown.intentId)
        assertIs<IllegalStateException>(thrown.suppressed.single())
        assertIs<StepRecord.Started>(store.loadRun("caught")!!.stepRecord(StepKey("charge", 1)))
        assertEquals(1, remote.size)
    }

    @Test
    fun `a fatal JVM error in a block leaves the step started`() = runTest {
        val store = InMemoryExecutionStore()
        assertFailsWith<OutOfMemoryError> {
            agent.runScope(store, "fatal", Unit) {
                durableStep<String>("load", 1, boundTo = "load") { throw OutOfMemoryError("heap exhausted while sending") }
            }
        }
        assertIs<StepRecord.Started>(store.loadRun("fatal")!!.stepRecord(StepKey("load", 1)))
    }

    @Test
    fun `a step called again while its block still runs in this process is running, not unknown`() = runTest {
        val store = InMemoryExecutionStore()
        val inside = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        agent.runScope(store, "twice", Unit) {
            val first = async {
                durableStep<String>("send", 1, boundTo = "send") {
                    inside.complete(Unit)
                    finish.await()
                    "sent"
                }
            }
            inside.await()
            val again = assertFailsWith<ExecutionConflictException> {
                durableStep<String>("send", 1, boundTo = "send") { error("must not run twice") }
            }
            assertEquals(ExecutionConflictReason.StepRunning, again.reason)
            finish.complete(Unit)
            assertEquals("sent", first.await())
        }
        val replayed = agent.runScope(store, "twice", Unit) {
            durableStep<String>("send", 1, boundTo = "send") { error("must not run again") }
        }
        assertEquals("sent", replayed)
    }
}
