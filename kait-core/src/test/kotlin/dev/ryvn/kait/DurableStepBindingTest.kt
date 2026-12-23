@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@Serializable
private data class BoundCharge(val account: String, val cents: Int)

class DurableStepBindingTest {
    private val remote = CopyOnWriteArrayList<String>()

    private val agent = createAgent<Unit> {
        model = FakeModel.scripted("unused")
        maxRetries = 0
        tools {
            writeTool<BoundCharge>(
                "charge", "Charge an account",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "charge:${input.account}:${input.cents}" },
            ) { input, _, key ->
                remote += key
                "charged ${input.cents}"
            }
        }
    }

    private fun charge(cents: Int) =
        ToolCall("call_1", "charge", buildJsonObject { put("account", "acme"); put("cents", cents) })

    @Test
    fun `a resumed step bound to other input fails before running or returning the recorded result`() = runTest {
        val store = InMemoryExecutionStore()
        val first = agent.runScope(store, "run-e1", Unit) {
            val call = charge(1_000)
            durableStep("charge", 1, boundTo = call.arguments) { tools.call(call, 0, 0).text }
        }
        assertEquals("charged 1000", first)
        val conflict = assertFailsWith<KaitConfigurationException> {
            agent.runScope(store, "run-e1", Unit) {
                val call = charge(99_900)
                durableStep("charge", 1, boundTo = call.arguments) { tools.call(call, 0, 0).text }
            }
        }
        assertEquals("KAIT-E133", conflict.code)
        assertEquals(RunOutcome.ConfigurationError, conflict.outcome)
        assertTrue("'charge' version 1 of run 'run-e1'" in conflict.message!!, conflict.message)
        assertFalse("may already have happened" in conflict.message!!, conflict.message)
        assertEquals(listOf("charge:acme:1000"), remote.toList(), "the 99_900 charge never ran")
        assertIs<StepRecord.Completed>(store.loadRun("run-e1")!!.stepRecord(StepKey("charge", 1)))
    }

    @Test
    fun `the same input in another key order returns the recorded result without running again`() = runTest {
        val store = InMemoryExecutionStore()
        agent.runScope(store, "run-same", Unit) {
            val call = charge(1_000)
            durableStep("charge", 1, boundTo = call.arguments) { tools.call(call, 0, 0).text }
        }
        val reordered = buildJsonObject { put("cents", 1_000); put("account", "acme") }
        val resumed = agent.runScope(store, "run-same", Unit) {
            durableStep<String>("charge", 1, boundTo = reordered) { error("a completed step must not run again") }
        }
        assertEquals("charged 1000", resumed)
        assertEquals(listOf("charge:acme:1000"), remote.toList())
    }

    @Test
    fun `a started step bound to other input fails with KAIT-E133 rather than the unknown outcome`() = runTest {
        val store = InMemoryExecutionStore()
        val created = store.saveRun("run-started", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        store.startStep(
            "run-started", StepKey("charge", 1),
            buildJsonObject {
                put("step", "charge"); put("version", 1)
                put("boundTo", canonicalArgumentsHash(buildJsonObject { put("boundTo", "acme:1000") }))
            },
            created,
        )
        val unknown = assertFailsWith<ExecutionConflictException> {
            agent.runScope(store, "run-started", Unit) {
                durableStep<String>("charge", 1, boundTo = "acme:1000") { error("must not run") }
            }
        }
        assertEquals(ExecutionConflictReason.StepOutcomeUnknown, unknown.reason)
        val conflict = assertFailsWith<KaitConfigurationException> {
            agent.runScope(store, "run-started", Unit) {
                durableStep<String>("charge", 1, boundTo = "acme:99900") { error("must not run") }
            }
        }
        assertEquals("KAIT-E133", conflict.code)
        assertTrue("may already have happened. First ask" in conflict.message!!, conflict.message)
        assertTrue(remote.isEmpty())
    }

    @Test
    fun `a record without a binding is refused, not migrated`() = runTest {
        val store = InMemoryExecutionStore()
        val created = store.saveRun("run-old", RunStatus.Running, JsonObject(emptyMap()), RunSnapshot.NO_VERSION)
        val started = store.startStep(
            "run-old", StepKey("charge", 1),
            buildJsonObject { put("step", "charge"); put("version", 1) },
            created,
        )
        store.completeStep(
            "run-old", StepKey("charge", 1),
            buildJsonObject { put("v", 1); put("result", "charged 1000") },
            started,
        )
        val conflict = assertFailsWith<KaitConfigurationException> {
            agent.runScope(store, "run-old", Unit) {
                durableStep<String>("charge", 1, boundTo = "acme:1000") { error("must not run") }
            }
        }
        assertEquals("KAIT-E133", conflict.code)
        assertTrue("recorded boundTo missing" in conflict.message!!, conflict.message)
        assertIs<StepRecord.Completed>(store.loadRun("run-old")!!.stepRecord(StepKey("charge", 1)))
    }
}
