@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait.ktor

import dev.ryvn.kait.AgentResult
import dev.ryvn.kait.CheckpointException
import dev.ryvn.kait.ConversationVersionConflictException
import dev.ryvn.kait.ExecutionConflictException
import dev.ryvn.kait.ExecutionConflictReason
import dev.ryvn.kait.ExecutionStore
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.FailureRules
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.KaitTimeoutException
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.ReadStepFailedException
import dev.ryvn.kait.ReadStepFailure
import dev.ryvn.kait.ReadStepNotStoredException
import dev.ryvn.kait.RunStatus
import dev.ryvn.kait.StepKey
import dev.ryvn.kait.StoreConnectionException
import dev.ryvn.kait.ToolTimeoutException
import dev.ryvn.kait.UnknownToolOutcomeException
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.providerFailure
import dev.ryvn.kait.start
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.IOException
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * [FailureRules] as the runtime, the routes and the run record each use it, over the same failures: one that stops
 * asking it fails here instead of reaching a client as a retryable error for a finished turn, or the reverse.
 */
class FailurePolicyParityTest {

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
        "store failure" to StoreConnectionException("turn", StepKey("charge", 1), "The database failed.", SQLException("disk full", "53100")),
        "read step not stored" to ReadStepNotStoredException("turn", StepKey("outline", 1), IOException("reset")),
        "read step recorded as failed" to ReadStepFailedException("turn", StepKey("outline", 1), ReadStepFailure.Permanent, "gone"),
        "history not saved" to CheckpointException(
            AgentResult("done", emptyList(), Usage(), FinishReason.Stop), "The conversation could not be saved.", IOException("reset"),
        ),
        "conversation moved" to ConversationVersionConflictException("conversation-1", 1, 2),
        "rate limit" to RateLimitException(),
        "provider without status" to ProviderException(null, "no response"),
        "provider 500" to ProviderException(500, "server error"),
        "provider 600" to ProviderException(600, "unexpected status"),
        "provider 408" to ProviderException(408, "request timeout"),
        "provider 409" to ProviderException(409, "conflict"),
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

    /** The failures that finish a turn, and those that keep one no resume gets past alone; every other one keeps it to resume. */
    private val finishes = setOf("read step recorded as failed", "provider 400", "quota 429", "suppressed timeout", "plain failure")
    private val waitsForSomeone = setOf("unknown write", "history not saved", "conversation moved")

    private suspend fun runtimeKeepsTurn(failure: Throwable): Boolean {
        val store = FinishCountingStore(InMemoryExecutionStore())
        val agent = createAgent {
            model = FakeModel { _ -> throw failure }
            maxRetries = 0
            executionStore = store
        }
        runCatching { agent.start("go", runId = "parity", owner = null) }
        return store.finishes.get() == 0
    }

    /** What the record of a turn that failed with [failure] says to do next. */
    private suspend fun recordedNext(failure: Throwable): String {
        val store = InMemoryExecutionStore()
        val agent = createAgent {
            model = FakeModel { _ -> throw failure }
            maxRetries = 0
            executionStore = store
        }
        runCatching { agent.start("go", runId = "parity", owner = null) }
        return store.runRecord("parity").getValue("summary").jsonObject.getValue("next").jsonPrimitive.content
    }

    private suspend fun runtimeRetries(failure: Throwable): Boolean {
        val model = FakeModel.ofSteps(FakeStep.error(failure), FakeStep.reply("ok"))
        val agent = createAgent {
            this.model = model
            maxRetries = 1
        }
        runCatching { agent.invoke("go") }
        return model.requests.size == 2
    }

    @Test
    fun `the runtime, the routes and the run record keep a turn for the same failures`() = runTest {
        for ((name, failure) in failures()) {
            val keeps = name !in finishes
            assertEquals(keeps, FailureRules.keepsTurn(failure), name)
            assertEquals(keeps, runtimeKeepsTurn(failure), "the runtime, $name")
            val next = when (name) {
                in finishes -> "done"
                in waitsForSomeone -> "inspect"
                else -> "resume"
            }
            assertEquals(next, recordedNext(failure), "the run record, $name")
            // The routes rethrow a cancellation before they map a failure.
            if (failure is CancellationException) continue
            val (_, body) = turnHttpError(failure, afterWrite = false)
            assertEquals(!keeps && kaitHttpError(failure).second.error.retryable, "This turn has finished" in body.error.message, "the routes, $name")
            if (!keeps) assertFalse(body.error.retryable, "the routes, $name")
        }
    }

    @Test
    fun `a tool timeout is retryable on a plain route and not once it finished a turn`() {
        val slowTool = ToolTimeoutException("search", 5.seconds)

        assertFalse(FailureRules.keepsTurn(slowTool))
        assertTrue(kaitHttpError(slowTool).second.error.retryable)
        val (_, body) = turnHttpError(slowTool, afterWrite = false)
        assertFalse(body.error.retryable)
        assertTrue("This turn has finished" in body.error.message, body.error.message)
    }

    @Test
    fun `no route tells a client to repeat a request whose store failed`() {
        val failure = StoreConnectionException("turn", null, "The database failed while run 'turn' was changed.", IOException("reset"))
        for (onStart in listOf(false, true)) for (afterWrite in listOf(false, true)) {
            val (status, body) = turnHttpError(failure, afterWrite, onStart)
            assertEquals(500, status.value)
            assertEquals(false, body.error.retryable)
            assertEquals("KAIT-E143", body.error.code)
            assertEquals(false, listOf("retry", "again").any { it in body.error.message.lowercase() }, body.error.message)
        }
    }

    @Test
    fun `the routes call a provider failure transient for exactly the ones the runtime retries`() = runTest {
        for ((name, failure) in failures()) {
            if (failure is CancellationException || failure is KaitTimeoutException) continue
            assertEquals(runtimeRetries(failure), FailureRules.transient(failure), name)
        }
    }

    @Test
    fun `a provider error is retryable over HTTP exactly when it is transient`() {
        for ((name, failure) in failures()) {
            if (failure !is ProviderException) continue
            assertEquals(FailureRules.transient(failure), kaitHttpError(failure).second.error.retryable, name)
        }
    }

    @Test
    fun `a provider that says not to retry leaves the turn it may still finish, and is not retryable over HTTP`() {
        for (status in listOf(503, 429)) {
            val vetoed = providerFailure(status, "not now", null, shouldRetry = false)
            assertTrue(FailureRules.keepsTurn(vetoed), "$status")
            assertFalse(turnHttpError(vetoed, afterWrite = false).second.error.retryable, "$status")
        }
        assertTrue(turnHttpError(providerFailure(400, "bad request", null, shouldRetry = true), afterWrite = false).second.error.retryable)
    }

    @Test
    fun `no failure of a turn start is retryable over HTTP`() {
        for ((name, failure) in failures()) {
            assertFalse(turnHttpError(failure, afterWrite = false, onStart = true).second.error.retryable, name)
        }
    }
}
