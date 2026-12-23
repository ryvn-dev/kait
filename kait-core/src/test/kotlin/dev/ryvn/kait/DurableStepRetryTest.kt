@file:OptIn(ExperimentalKaitApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import dev.ryvn.kait.testlogging.CapturedLogs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.event.Level
import java.io.IOException
import java.net.ProtocolException
import java.time.Instant
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class RetryCharge(val account: String)

/** A durable step given a retry policy: which failures of its block run it again, and what the record says after. */
class DurableStepRetryTest {
    private val step = StepKey("charge", 1)
    private val charge = ToolCall("call_1", "charge", buildJsonObject { put("account", "acme") })
    private val transient = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 10.milliseconds)
    private val keys = mutableListOf<String>()

    private val agent = createAgent {
        model = FakeModel.scripted("unused")
        maxRetries = 0
        tools {
            writeTool<RetryCharge>(
                "charge", "Charge an account", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite,
            ) { input, _, key ->
                keys += key
                "charged ${input.account}"
            }
            writeTool<RetryCharge>(
                "drop", "Charge, and lose the answer", allow = { _, _ -> ToolDecision.Allow }, idempotencyKey = { _, _ -> "drop" },
            ) { _, _, _ -> throw IOException("reset") }
        }
    }

    @BeforeTest
    fun clear() = CapturedLogs.clear()

    private suspend fun InMemoryExecutionStore.charged(runId: String): StepRecord? = loadRun(runId)!!.stepRecord(step)

    private suspend fun InMemoryExecutionStore.kinds(runId: String): List<String> =
        runRecord(runId)["events"]!!.jsonArray.map { it.jsonObject["kind"]!!.jsonPrimitive.content }

    @Test
    fun `a block that fails without saying whether it took effect runs again inside its one recorded start`() = runTest {
        val store = InMemoryExecutionStore()
        var attempts = 0
        val result = agent.runScope(store, "lost-answer") {
            durableStep<String>("charge", 1, boundTo = "acme", retry = transient) {
                if (++attempts < 3) throw IOException("reset")
                "charged on attempt $attempts"
            }
        }

        assertEquals("charged on attempt 3", result)
        assertIs<StepRecord.Completed>(store.charged("lost-answer"))
        val kinds = store.kinds("lost-answer")
        assertEquals(1, kinds.count { it == "step.started" }, kinds.toString())
        assertEquals(1, kinds.count { it == "step.completed" }, kinds.toString())
        assertFalse("error.raised" in kinds, kinds.toString())
        val replayed = agent.runScope(store, "lost-answer") {
            durableStep<String>("charge", 1, boundTo = "acme", retry = transient) { error("must not run again") }
        }
        assertEquals(result, replayed)
    }

    @Test
    fun `a block that fails on every attempt leaves the step started and reports every failure`() = runTest {
        val store = InMemoryExecutionStore()
        var attempts = 0
        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "exhausted") {
                durableStep<String>("charge", 1, boundTo = "acme", retry = transient) {
                    throw IOException("secret ${attempts++}")
                }
            }
        }

        assertEquals(3, attempts)
        assertIs<IOException>(unknown.cause)
        assertEquals("secret 2", unknown.cause!!.message)
        assertEquals(listOf("secret 0", "secret 1"), unknown.cause!!.suppressed.map { it.message })
        assertIs<StepRecord.Started>(store.charged("exhausted"))
        val summary = store.runRecord("exhausted")["summary"]!!.jsonObject
        assertEquals("reconcile", summary["next"]!!.jsonPrimitive.content)
        assertEquals(1, store.kinds("exhausted").count { it == "error.raised" })

        val lines = CapturedLogs.from("dev.ryvn.kait.core.DurableSteps")
        assertEquals(listOf(Level.DEBUG, Level.DEBUG, Level.WARN), lines.map { it.level }, lines.toString())
        assertEquals(listOf(1, 2), lines.mapNotNull { it.keyValues["attempt"] })
        assertEquals(3, lines.last().keyValues["attempts"])
        assertEquals("secret 2", lines.last().throwable?.message)
        for (line in lines) {
            assertEquals("exhausted", line.keyValues["runId"])
            assertEquals("charge", line.keyValues["step"])
            assertFalse("secret" in "${line.message} ${line.keyValues}", line.toString())
        }
    }

    @Test
    fun `without a policy, and with Never, a block runs once`() = runTest {
        for (retry in listOf(null, ToolRetryPolicy.Never)) {
            val store = InMemoryExecutionStore()
            var attempts = 0
            assertFailsWith<UnknownToolOutcomeException>(retry.toString()) {
                agent.runScope(store, "once") {
                    if (retry == null) {
                        durableStep<String>("charge", 1, boundTo = "acme") { attempts++; throw IOException("reset") }
                    } else {
                        durableStep<String>("charge", 1, boundTo = "acme", retry = retry) { attempts++; throw IOException("reset") }
                    }
                }
            }
            assertEquals(1, attempts, retry.toString())
            assertIs<StepRecord.Started>(store.charged("once"), retry.toString())
        }
    }

    @Test
    fun `a failure that says nothing took effect is recorded and never retried`() = runTest {
        val failures = listOf(
            ToolException("charge", "The card was declined."),
            ToolDeniedException("charge", "over the limit"),
            KaitConfigurationException("KAIT-E216", "The gateway is not configured."),
        )
        for (failure in failures) {
            val store = InMemoryExecutionStore()
            var attempts = 0
            val thrown = assertFailsWith<KaitException>(failure.code) {
                agent.runScope(store, "definite") {
                    durableStep<String>("charge", 1, boundTo = "acme", retry = transient) { attempts++; throw failure }
                }
            }
            assertSame<Throwable>(failure, thrown)
            assertEquals(1, attempts, failure.code)
            assertIs<StepRecord.Failed>(store.charged("definite"), failure.code)
        }
    }

    @Test
    fun `a refusal after an attempt whose effect is open keeps the step started`() = runTest {
        val store = InMemoryExecutionStore()
        val refusal = ToolException("charge", "duplicate charge of acme")
        var attempts = 0
        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "refused-later") {
                durableStep<String>("charge", 1, boundTo = "acme", retry = transient) {
                    throw if (++attempts == 1) IOException("reset") else refusal
                }
            }
        }
        assertEquals(2, attempts)
        assertSame<Throwable?>(refusal, unknown.cause)
        assertEquals(listOf("reset"), refusal.suppressed.map { it.message })
        assertTrue("after an earlier attempt that did not say whether its effect happened" in unknown.message!!, unknown.message)
        assertFalse("acme" in unknown.message!!, unknown.message)
        assertIs<StepRecord.Started>(store.charged("refused-later"))
    }

    @Test
    fun `failures another attempt would meet again, or must not follow, run the block once`() = runTest {
        val failures: List<Pair<String, Throwable>> = listOf(
            "protocol" to IOException("wrapped", ProtocolException("bad answer")),
            "unknown" to UnknownToolOutcomeException("wire", "wire:1"),
            "own-cancel" to CancellationException("gave up"),
        )
        for ((name, failure) in failures) {
            val store = InMemoryExecutionStore()
            var attempts = 0
            assertFailsWith<UnknownToolOutcomeException>(name) {
                agent.runScope(store, name) {
                    durableStep<String>("charge", 1, boundTo = "acme", retry = transient) { attempts++; throw failure }
                }
            }
            assertEquals(1, attempts, name)
            assertIs<StepRecord.Started>(store.charged(name), name)
        }
    }

    @Test
    fun `a timeout the block set itself is retried`() = runTest {
        val store = InMemoryExecutionStore()
        var attempts = 0
        val result = agent.runScope(store, "own-timeout") {
            durableStep<String>("charge", 1, boundTo = "acme", retry = transient) {
                if (++attempts == 1) withTimeout(1.seconds) { awaitCancellation() }
                "charged"
            }
        }
        assertEquals("charged", result)
        assertEquals(2, attempts)
        val always = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "always-late") {
                durableStep<String>("charge", 1, boundTo = "acme", retry = transient) { withTimeout(1.seconds) { awaitCancellation() } }
            }
        }
        assertIs<TimeoutCancellationException>(always.cause)
    }

    @Test
    fun `a write in the block that ended unknown stops the retries though the block caught it`() = runTest {
        val store = InMemoryExecutionStore()
        var attempts = 0
        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "write-unknown") {
                durableStep<String>("charge", 1, boundTo = "acme", retry = transient) {
                    attempts++
                    tools.call(ToolCall("call_1", "drop", charge.arguments), 0, 0)
                    throw IOException("the receipt service is down")
                }
            }
        }
        assertEquals(1, attempts)
        assertEquals("drop", unknown.intentId)
        assertIs<StepRecord.Started>(store.charged("write-unknown"))
    }

    @Test
    fun `a write through the step's own port sends the same key on every attempt`() = runTest {
        val store = InMemoryExecutionStore()
        val result = agent.runScope(store, "own-port") {
            durableStep<String>("charge", 1, boundTo = "acme", retry = transient) {
                val answer = tools.call(charge, 0, 0).text
                if (keys.size == 1) throw IOException("the receipt service is down")
                answer
            }
        }
        assertEquals("charged acme", result)
        assertEquals(listOf("own-port:charge@1:0:0", "own-port:charge@1:0:0"), keys)
    }

    @Test
    fun `a nested run's write keyed by that run's id is not sent again under another key`() = runTest {
        val store = InMemoryExecutionStore()
        val nested = createAgent {
            model = FakeModel.ofSteps(FakeStep.toolCall("charge", charge.arguments), FakeStep.reply("done"))
            tools {
                writeTool<RetryCharge>(
                    "charge", "Charge an account", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite,
                ) { _, _, key ->
                    keys += key
                    "charged"
                }
            }
        }
        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(store, "nested") {
                durableStep<String>("charge", 1, boundTo = "acme", retry = transient) {
                    nested.invoke("Charge acme")
                    throw IOException("the receipt service is down")
                }
            }
        }
        assertEquals(1, keys.size, keys.toString())
        assertTrue("after its write tool 'charge' completed" in unknown.message!!, unknown.message)
        assertIs<StepRecord.Started>(store.charged("nested"))
    }

    @Test
    fun `a nested run that could write again under a new key is not run again`() = runTest {
        val nested = createAgent {
            // Answers every nested run, so a second attempt of the step would reach the write.
            model = FakeModel { request ->
                if (request.messages.none { it is Message.ToolOutput }) calls(charge) else ModelResponse(Message.Assistant("done"))
            }
            tools {
                writeTool<RetryCharge>(
                    "charge", "Charge an account", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite,
                ) { _, _, key ->
                    keys += key
                    "charged"
                }
            }
        }
        assertFailsWith<UnknownToolOutcomeException> {
            agent.runScope(InMemoryExecutionStore(), "nested") {
                durableStep<String>("charge", 1, boundTo = "acme", retry = transient) {
                    nested.invoke("Charge acme")
                    throw IOException("the receipt service is down")
                }
            }
        }
        assertEquals(1, keys.size, "the account was charged under the keys $keys")
    }

    @Test
    fun `a wait that would outlive the run is not started`() = runTest {
        val store = InMemoryExecutionStore()
        val bounded = createAgent {
            model = FakeModel.scripted("unused")
            timeout = 2.seconds
        }
        var attempts = 0
        val unknown = assertFailsWith<UnknownToolOutcomeException> {
            bounded.runScope(store, "short-run") {
                durableStep<String>("charge", 1, boundTo = "acme", retry = ToolRetryPolicy.Transient(3, 5.seconds)) {
                    attempts++
                    throw IOException("reset")
                }
            }
        }
        assertEquals(1, attempts)
        assertIs<IOException>(unknown.cause)
        assertIs<StepRecord.Started>(store.charged("short-run"))
    }

    @Test
    fun `cancelling the caller during the wait runs no further attempt and leaves the step started`() = runTest {
        val store = InMemoryExecutionStore()
        var attempts = 0
        val worker = launch {
            agent.runScope(store, "cancelled") {
                durableStep<String>("charge", 1, boundTo = "acme", retry = ToolRetryPolicy.Transient(3, 5.seconds)) {
                    attempts++
                    throw IOException("reset")
                }
            }
        }
        runCurrent()
        worker.cancelAndJoin()
        testScheduler.advanceUntilIdle()
        assertTrue(worker.isCancelled)
        assertEquals(1, attempts)
        assertIs<StepRecord.Started>(store.charged("cancelled"))
    }

    @Test
    fun `a run scope that cannot retry refuses a policy before anything runs, and takes Never`() = runTest {
        val scope = OnceScope()
        var ran = 0
        assertFailsWith<UnsupportedOperationException> {
            scope.durableStep("charge", 1, JsonPrimitive("acme"), String.serializer(), transient) { ran++; "charged" }
        }
        assertEquals(0, ran)
        assertEquals(
            "charged",
            scope.durableStep("charge", 1, JsonPrimitive("acme"), String.serializer(), ToolRetryPolicy.Never) { ran++; "charged" },
        )
        assertEquals(1, ran)
    }

    /** A run scope written against the interface alone, which has no retry of its own. */
    private class OnceScope : KaitRunScope<Unit>() {
        override val runId: String = "once"
        override val model: ModelPort get() = error("no model")
        override val tools: ToolPort get() = error("no tools")
        override val usage: Usage = Usage()

        override suspend fun <T> childScope(block: suspend KaitRunScope<Unit>.() -> T): T = block()

        override suspend fun <T> durableStep(
            id: String,
            version: Int,
            boundTo: JsonElement,
            serializer: KSerializer<T>,
            block: suspend KaitRunScope<Unit>.() -> T,
        ): T = block()

        override suspend fun callAfterApproval(
            id: String,
            version: Int,
            toolName: String,
            arguments: JsonObject,
            principal: String,
            tenant: String,
            domainVersion: String,
            expiresAt: Instant,
        ): ApprovalCall = error("no approvals")
    }
}
