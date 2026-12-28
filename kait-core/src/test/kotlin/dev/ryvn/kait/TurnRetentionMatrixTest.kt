@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration.Companion.seconds

/** Which failures keep a turn for a resume and which finish it, and which model failures the built-in retry repeats. */
class TurnRetentionMatrixTest {

    private class FinishCountingStore(private val delegate: ExecutionStore) : ExecutionStore by delegate {
        val finishes = AtomicInteger()

        override suspend fun saveRun(runId: String, status: RunStatus, state: JsonElement, expectedVersion: Long): Long {
            if (status == RunStatus.Finished) finishes.incrementAndGet()
            return delegate.saveRun(runId, status, state, expectedVersion)
        }
    }

    private fun failures(): List<Pair<String, Throwable>> = listOf(
        "cancellation" to CancellationException("cut"),
        "run timeout" to KaitTimeoutException(5.seconds),
        "model call timeout" to KaitTimeoutException(5.seconds, perModelCall = true),
        "store conflict" to ExecutionConflictException("turn", ExecutionConflictReason.StaleVersion),
        "store connection" to StoreConnectionException("turn", null, "The connection was lost.", IOException("reset")),
        "unknown write" to UnknownToolOutcomeException("charge", "charge:1"),
        "history not saved" to CheckpointException(
            AgentResult("done", emptyList(), Usage(), FinishReason.Stop), "The conversation could not be saved.", IOException("reset"),
        ),
        "conversation moved" to ConversationVersionConflictException("conversation-1", 1, 2),
        "rate limit" to RateLimitException(),
        "provider without status" to ProviderException(null, "no response"),
        "provider 500" to ProviderException(500, "server error"),
        "provider 600" to ProviderException(600, "unexpected status"),
        "provider 400" to ProviderException(400, "bad request"),
        "provider 401" to ProviderException(401, "invalid api key"),
        "provider 403" to ProviderException(403, "forbidden"),
        "quota 429" to ProviderException(429, "insufficient_quota"),
        "provider 400 that says retry" to providerFailure(400, "bad request", null, shouldRetry = true),
        "provider 503 that says do not retry" to providerFailure(503, "overloaded", null, shouldRetry = false),
        "provider 429 that says do not retry" to providerFailure(429, "slow down", null, shouldRetry = false),
        "suppressed timeout" to ProviderException(400, "bad request").apply { addSuppressed(KaitTimeoutException(5.seconds)) },
        "plain failure" to IllegalStateException("boom"),
    )

    private val retained = setOf(
        "cancellation", "run timeout", "model call timeout", "store conflict", "store connection", "unknown write",
        "history not saved", "conversation moved", "rate limit", "provider without status", "provider 500", "provider 600", "provider 401",
        "provider 403",
        "provider 400 that says retry", "provider 503 that says do not retry", "provider 429 that says do not retry",
    )

    /** The coroutines library may rethrow a copy of an exception it can construct again, so the class and message identify it. */
    private fun assertSameFailure(expected: Throwable, actual: Throwable?, name: String) {
        assertEquals(expected::class to expected.message, actual?.let { it::class to it.message }, name)
        assertEquals(expected.suppressed.map { it::class }, actual?.suppressed?.map { it::class }, name)
    }

    private val retried = setOf("model call timeout", "rate limit", "provider without status", "provider 500", "provider 600", "provider 400 that says retry")

    @Test
    fun `a turn that fails is finished unless its first failure is one a resume can still answer`() = runTest {
        for ((name, failure) in failures()) {
            val store = FinishCountingStore(InMemoryExecutionStore())
            val agent = createAgent {
                model = FakeModel { _ -> throw failure }
                maxRetries = 0
                executionStore = store
            }

            val thrown = runCatching { agent.start("go", runId = "turn-$name", owner = null) }.exceptionOrNull()

            // Nobody cancelled the turn, so the model's own cancellation reaches the caller as the cause of a failure.
            if (failure is CancellationException) assertFalse(thrown is CancellationException, "$thrown")
            assertSameFailure(failure, if (failure is CancellationException) thrown?.cause else thrown, name)
            assertEquals(if (name in retained) 0 else 1, store.finishes.get(), name)
            val status = store.loadRun("turn-$name")!!.run.status
            assertEquals(if (name in retained) RunStatus.Running else RunStatus.Finished, status, name)
        }
    }

    @Test
    fun `a turn that completes is finished once`() = runTest {
        val store = FinishCountingStore(InMemoryExecutionStore())
        val agent = createAgent {
            model = FakeModel.scripted("done")
            executionStore = store
        }

        agent.start("go", runId = "turn-done", owner = null)

        assertEquals(1, store.finishes.get())
        assertEquals(RunStatus.Finished, store.loadRun("turn-done")!!.run.status)
    }

    @Test
    fun `the built-in retry repeats a model call only for a transient provider failure or a model call timeout`() = runTest {
        for ((name, failure) in failures()) {
            if (failure is CancellationException) continue
            val model = FakeModel.ofSteps(FakeStep.error(failure), FakeStep.reply("ok"))
            val agent = createAgent {
                this.model = model
                maxRetries = 1
            }

            val answer = runCatching { agent.invoke("go").text }

            if (name in retried) {
                assertEquals("ok", answer.getOrNull(), name)
                assertEquals(2, model.requests.size, name)
            } else {
                assertSameFailure(failure, answer.exceptionOrNull(), name)
                assertEquals(1, model.requests.size, name)
            }
        }
    }
}
