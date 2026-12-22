@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.SocketTimeoutException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class FailureCharge(val account: String)

/** Which failures of a durable step's block are recorded as the step's failure, and which leave its outcome unknown. */
class DurableStepFailureTest {
    private val step = StepKey("charge", 1)
    private val charge = ToolCall("call_1", "charge", buildJsonObject { put("account", "acme") })

    private val agent = createAgent {
        model = FakeModel.scripted("unused")
        maxRetries = 0
        tools {
            writeTool<FailureCharge>(
                "charge", "Charge an account",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { input, _ -> "charge:${input.account}" },
            ) { input, _, _ -> "charged ${input.account}" }
        }
    }

    private suspend fun InMemoryExecutionStore.charged(runId: String): StepRecord? = loadRun(runId)!!.stepRecord(step)

    private suspend fun InMemoryExecutionStore.summary(runId: String): JsonObject = runRecord(runId)["summary"]!!.jsonObject

    @Test
    fun `a failure that leaves the effect open keeps the step started and its record says reconcile`() = runTest {
        val failures: List<Pair<String, suspend () -> Nothing>> = listOf(
            "io" to { throw IOException("reset after the charge of acme was sent") },
            "timeout" to { throw SocketTimeoutException("read timed out charging acme") },
            "state" to { throw IllegalStateException("acme") },
            "argument" to { throw IllegalArgumentException("acme") },
            "provider" to { throw ProviderException(503, "acme is overloaded") },
            "own-cancel" to { throw CancellationException("acme gave up") },
            "assertion" to { throw AssertionError("acme") },
        )
        for ((name, fail) in failures) {
            val store = InMemoryExecutionStore()
            var thrownInBlock: Throwable? = null
            var blocks = 0
            val unknown = assertFailsWith<UnknownToolOutcomeException>(name) {
                agent.runScope(store, name) {
                    durableStep<String>("charge", 1, boundTo = "acme") {
                        blocks++
                        try {
                            fail()
                        } catch (e: Throwable) {
                            thrownInBlock = e
                            throw e
                        }
                    }
                }
            }

            assertTrue(generateSequence(unknown.cause) { it.cause }.any { it === thrownInBlock }, name)
            assertEquals("charge", unknown.toolName, name)
            assertEquals("$name:charge@1", unknown.intentId, name)
            assertTrue(thrownInBlock!!::class.qualifiedName!! in unknown.message!!, unknown.message)
            assertFalse("acme" in unknown.message!!, unknown.message)
            assertIs<StepRecord.Started>(store.charged(name), name)
            val summary = store.summary(name)
            assertEquals("incomplete", summary["status"]!!.jsonPrimitive.content, name)
            assertEquals("reconcile", summary["next"]!!.jsonPrimitive.content, name)
            assertEquals(1, summary["uncertain"]!!.jsonArray.size, name)
            val resumed = assertFailsWith<ExecutionConflictException>(name) {
                agent.runScope(store, name) { durableStep<String>("charge", 1, boundTo = "acme") { blocks++; "again" } }
            }
            assertEquals(ExecutionConflictReason.StepOutcomeUnknown, resumed.reason, name)
            assertEquals(1, blocks, name)
        }
    }

    @Test
    fun `a timeout the block runs into itself keeps the step started and is not a cancellation of the run`() = runTest {
        val store = InMemoryExecutionStore()
        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "own-timeout") {
                durableStep<String>("charge", 1, boundTo = "acme") { withTimeout(1.seconds) { awaitCancellation() } }
            }
        }
        assertIs<TimeoutCancellationException>(unknown.cause)
        assertIs<StepRecord.Started>(store.charged("own-timeout"))
    }

    @Test
    fun `a failure that says nothing took effect is recorded and rethrown as it was`() = runTest {
        val failures = listOf(
            ToolException("charge", "The card was declined."),
            ToolDeniedException("charge", "over the limit"),
            KaitConfigurationException("KAIT-E216", "The gateway is not configured."),
        )
        for (failure in failures) {
            val store = InMemoryExecutionStore()
            val thrown = assertFailsWith<KaitException> {
                agent.runScope(store, "definite") { durableStep<String>("charge", 1, boundTo = "acme") { throw failure } }
            }
            assertSame<Throwable>(failure, thrown)
            assertIs<StepRecord.Failed>(store.charged("definite"), failure.code)
            val replayed = assertFailsWith<DurableStepFailedException> {
                agent.runScope(store, "definite") { durableStep<String>("charge", 1, boundTo = "acme") { "again" } }
            }
            assertEquals(failure.message, replayed.recordedMessage)
        }
    }

    @Test
    fun `an operator reconciles a step an ambiguous failure left started, as done or as failed`() = runTest {
        for (landed in listOf(true, false)) {
            val store = InMemoryExecutionStore()
            assertFailsWith<UnknownToolOutcomeException> {
                agent.runScope(store, "open") { durableStep<String>("charge", 1, boundTo = "acme") { throw IOException("reset") } }
            }
            val version = store.loadRun("open")!!.run.version
            if (landed) {
                store.completeStep("open", step, buildJsonObject { put("v", 1); put("result", "charged") }, version)
            } else {
                store.failStep("open", step, buildJsonObject { put("v", 1); put("message", "the bank has no charge") }, version)
            }
            val resumed = runCatching {
                agent.runScope(store, "open") { durableStep<String>("charge", 1, boundTo = "acme") { error("must not run again") } }
            }
            if (landed) {
                assertEquals("charged", resumed.getOrThrow())
            } else {
                assertEquals("the bank has no charge", assertIs<DurableStepFailedException>(resumed.exceptionOrNull()).recordedMessage)
            }
        }
    }

    @Test
    fun `a ToolException after a write in the block completed keeps the step started`() = runTest {
        val store = InMemoryExecutionStore()
        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "landed") {
                durableStep<String>("charge", 1, boundTo = "acme") {
                    assertEquals(ToolCallOutcome.Completed, tools.call(charge, 0, 0).outcome)
                    throw ToolException("receipt", "the receipt service refused the request")
                }
            }
        }
        assertIs<ToolException>(unknown.cause)
        assertTrue("after its write tool 'charge' completed" in unknown.message!!, unknown.message)
        assertIs<StepRecord.Started>(store.charged("landed"))
    }

    @Test
    fun `a nested durable step left started keeps the enclosing step started when the block catches it`() = runTest {
        val outer = InMemoryExecutionStore()
        val inner = InMemoryExecutionStore()
        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(outer, "outer") {
                durableStep<String>("charge", 1, boundTo = "acme") {
                    val sent = runCatching {
                        agent.runScope(inner, "inner") {
                            durableStep<String>("send", 1, boundTo = "acme") { throw IOException("reset") }
                        }
                    }
                    if (sent.isSuccess) "sent" else "not confirmed"
                }
            }
        }
        assertEquals("inner:send@1", unknown.intentId)
        assertIs<StepRecord.Started>(outer.charged("outer"))
        assertIs<StepRecord.Started>(inner.loadRun("inner")!!.stepRecord(StepKey("send", 1)))
    }

    @Test
    fun `a failed model call in the block leaves the step started`() = runTest {
        val store = InMemoryExecutionStore()
        val asking = createAgent {
            model = FakeModel.ofSteps(FakeStep.error(ProviderException(503, "overloaded")))
            maxRetries = 0
        }
        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            asking.runScope(store, "asked") { durableStep<String>("charge", 1, boundTo = "acme") { asking.invoke("Charge acme").text } }
        }
        assertIs<ProviderException>(unknown.cause)
        assertIs<StepRecord.Started>(store.charged("asked"))
    }
}
