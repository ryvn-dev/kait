@file:OptIn(ExperimentalKaitApi::class, ExperimentalCoroutinesApi::class)

package dev.ryvn.kait

import dev.ryvn.kait.core.InMemoryExecutionStore
import dev.ryvn.kait.core.ToolAttemptClock
import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class TransferInput(val amount: Int)

class UnknownWriteOutcomeTest {

    /** The external system applies the transfer, then the response read times out. */
    private fun transferAgent(landed: AtomicInteger, retry: ToolRetryPolicy) = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("transfer", buildJsonObject { put("amount", 100) }),
            FakeStep.reply("done"),
        )
        maxRetries = 0
        tools {
            writeTool<TransferInput>(
                "transfer",
                "Transfer money",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, _ -> "transfer-1" },
                retry = retry,
            ) { _, _, _ ->
                landed.incrementAndGet()
                throw SocketTimeoutException("Read timed out")
            }
        }
    }

    private suspend fun transferOutcome(landed: AtomicInteger): ToolCallOutcome =
        transferAgent(landed, ToolRetryPolicy.Never).stream("pay").toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single().outcome

    @Test
    fun `a write whose response timed out after it landed is reported as unknown, not as failed`() = runTest {
        // The decided outcome is Unknown; Failed claims the transfer did not happen, and it did.
        val landed = AtomicInteger()
        val outcome = transferOutcome(landed)
        assertEquals(1, landed.get())
        assertNotEquals(ToolCallOutcome.Failed, outcome)
        assertNotEquals(ToolCallOutcome.Completed, outcome)
    }

    @Test
    fun `a transient retry policy resends a keyed write whose response was lost and ends unknown`() = runTest {
        // The declared key makes the resend safe: the external system sees "transfer-1" three times.
        val landed = AtomicInteger()
        val outcome = transferAgent(landed, ToolRetryPolicy.Transient(maxAttempts = 3)).stream("pay").toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single().outcome
        assertEquals(3, landed.get())
        assertEquals(ToolCallOutcome.Unknown, outcome)
    }

    @Test
    fun `a write whose response timed out is reported as Unknown`() = runTest {
        val landed = AtomicInteger()
        assertEquals(ToolCallOutcome.Unknown, transferOutcome(landed))
        assertEquals(1, landed.get())
    }

    @Test
    fun `an unexpected exception from a started keyed write is retried and ends unknown`() = runTest {
        val landed = AtomicInteger()
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("transfer", buildJsonObject { put("amount", 100) }),
                FakeStep.reply("done"),
            )
            maxRetries = 0
            tools {
                writeTool<TransferInput>(
                    "transfer", "Transfer money",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { _, _ -> "transfer-1" },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3),
                ) { _, _, _ ->
                    landed.incrementAndGet()
                    throw IllegalStateException("connection reset after commit")
                }
            }
        }
        val outcome = agent.stream("pay").toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single().outcome
        assertEquals(ToolCallOutcome.Unknown, outcome)
        assertEquals(3, landed.get())
    }

    /** The first attempt lands and loses its response; every resend is refused with a ToolException. */
    private fun landedThenRefusedAgent(landed: AtomicInteger, throwErrors: Boolean = false) = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("transfer", buildJsonObject { put("amount", 100) }),
            FakeStep.reply("done"),
        )
        maxRetries = 0
        throwOnToolError = throwErrors
        tools {
            writeTool<TransferInput>(
                "transfer", "Transfer money",
                allow = { _, _ -> ToolDecision.Allow },
                idempotencyKey = { _, _ -> "transfer-1" },
                retry = ToolRetryPolicy.Transient(maxAttempts = 3),
            ) { _, _, _ ->
                if (landed.incrementAndGet() == 1) throw SocketTimeoutException("Read timed out")
                throw ToolException("transfer", "rate limited; this request was not applied")
            }
        }
    }

    @Test
    fun `a retried write whose last attempt threw ToolException after an attempt that may have landed ends unknown`() = runTest {
        val landed = AtomicInteger()
        val finished = landedThenRefusedAgent(landed).stream("pay").toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(3, landed.get())
        assertEquals(ToolCallOutcome.Unknown, finished.outcome)
        assertEquals(TOLD_UNKNOWN, finished.result)
    }

    @Test
    fun `a retried write ending in ToolException after a possible effect throws E123 with its key`() = runTest {
        val thrown = assertFailsWith<UnknownToolOutcomeException> {
            landedThenRefusedAgent(AtomicInteger(), throwErrors = true).invoke("pay")
        }
        assertEquals("transfer-1", thrown.intentId)
        assertTrue(thrown.cause is ToolException, thrown.cause.toString())
    }

    /** The first attempt lands and loses its response, unless [first] says otherwise; the second one throws [second]. */
    private fun retriedAgent(
        landed: AtomicInteger,
        throwErrors: Boolean = false,
        first: () -> Throwable = { SocketTimeoutException("Read timed out") },
        allow: (attempt: Int) -> ToolDecision = { ToolDecision.Allow },
        second: () -> Throwable,
    ) = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("transfer", buildJsonObject { put("amount", 100) }),
            FakeStep.reply("done"),
        )
        maxRetries = 0
        throwOnToolError = throwErrors
        tools {
            writeTool<TransferInput>(
                "transfer", "Transfer money",
                allow = { _, _ -> allow(landed.get() + 1) },
                idempotencyKey = { _, _ -> "transfer-1" },
                retry = ToolRetryPolicy.Transient(maxAttempts = 3),
            ) { _, _, _ -> throw if (landed.incrementAndGet() == 1) first() else second() }
        }
    }

    private fun overLimit() = ToolDeniedException("transfer", "over the daily limit")

    private fun misconfigured() = KaitConfigurationException("KAIT-E210", "the ledger has no store")

    @Test
    fun `a write refused by a later attempt after one that may have landed ends unknown with the refusal as its cause`() = runTest {
        for (refusal in listOf(::overLimit, ::misconfigured)) {
            val landed = AtomicInteger()
            val finished = retriedAgent(landed, second = refusal).stream("pay").toList()
                .filterIsInstance<AgentEvent.ToolFinished>().single()
            assertEquals(ToolCallOutcome.Unknown, finished.outcome, finished.result)
            assertEquals(TOLD_UNKNOWN, finished.result)
            assertEquals(2, landed.get(), "a refusal is not retried")

            val thrown = assertFailsWith<UnknownToolOutcomeException> {
                retriedAgent(AtomicInteger(), throwErrors = true, second = refusal).invoke("pay")
            }
            assertEquals("transfer-1", thrown.intentId)
            assertEquals(refusal()::class, thrown.cause!!::class)
        }
    }

    @Test
    fun `a write refused by a later attempt after one that did nothing keeps the refusal`() = runTest {
        val nothing = { ToolException("transfer", "rate limited; this request was not applied") }
        val finished = retriedAgent(AtomicInteger(), first = nothing, second = ::overLimit).stream("pay").toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Rejected, finished.outcome)

        assertFailsWith<ToolDeniedException> {
            retriedAgent(AtomicInteger(), throwErrors = true, first = nothing, second = ::overLimit).invoke("pay")
        }
        assertFailsWith<KaitConfigurationException> {
            retriedAgent(AtomicInteger(), first = nothing, second = ::misconfigured).invoke("pay")
        }
    }

    @Test
    fun `a write whose retry could not be admitted after an attempt that may have landed ends unknown`() = runTest {
        val landed = AtomicInteger()
        val broken = { attempt: Int -> if (attempt == 1) ToolDecision.Allow else throw NotImplementedError("no limit service") }
        val finished = retriedAgent(landed, allow = broken, second = ::overLimit).stream("pay").toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single()
        assertEquals(ToolCallOutcome.Unknown, finished.outcome, finished.result)
        assertEquals(1, landed.get())
    }

    @Test
    fun `a write whose lease could not be checked before a retry ends unknown when its first attempt may have landed`() = runTest {
        val landed = AtomicInteger()
        val leases = InMemoryExecutionStore()
        val store = object : RunLeases by leases {
            override suspend fun checkRunLease(runId: String) {
                if (landed.get() == 1) throw IllegalStateException("the database is restarting")
                leases.checkRunLease(runId)
            }
        }
        val agent = retriedAgent(landed, second = ::overLimit)
        val result = store.withRunLease("r1") {
            agent.runScope(store, "r1", Unit) {
                tools.call(ToolCall("c1", "transfer", buildJsonObject { put("amount", 100) }), step = 0, index = 0)
            }
        }
        assertEquals(ToolCallOutcome.Unknown, result.outcome, result.text)
        assertEquals(1, landed.get())
    }

    @Test
    fun `a write whose run lost its lease during the wait for a retry is unknown because of that and is not sent again`() = runTest {
        val sent = AtomicInteger()
        val failed = CompletableDeferred<Unit>()
        val reported = mutableListOf<Throwable>()
        val store = InMemoryExecutionStore()
        val agent = createAgent {
            model = FakeModel.scripted("unused")
            toolCallTimeout = 300.milliseconds
            onToolError = { _, error -> reported += error }
            tools {
                writeTool<TransferInput>(
                    "transfer", "Transfer money",
                    allow = { _, _ -> ToolDecision.Allow },
                    idempotencyKey = { _, _ -> "transfer-1" },
                    retry = ToolRetryPolicy.Transient(maxAttempts = 3, initialBackoff = 1.seconds),
                ) { _, _, _ ->
                    sent.incrementAndGet()
                    failed.complete(Unit)
                    throw SocketTimeoutException("Read timed out")
                }
            }
        }
        val takeover = launch {
            failed.await()
            delay(100.milliseconds)
            store.endLease("r1")
        }
        var result: ToolResult? = null
        withContext(ToolAttemptClock(testScheduler.timeSource)) {
            store.withRunLease("r1") {
                agent.runScope(store, "r1", Unit) {
                    result = tools.call(ToolCall("c1", "transfer", buildJsonObject { put("amount", 100) }), step = 0, index = 0)
                }
            }
        }

        assertTrue(takeover.isCompleted)
        assertTrue(testScheduler.currentTime >= 500, "the call did not wait for a retry: ${testScheduler.currentTime}")
        assertEquals(1, sent.get())
        assertEquals(ToolCallOutcome.Unknown, result!!.outcome, result!!.text)
        val unknown = assertIs<UnknownToolOutcomeException>(reported.single())
        val lost = assertIs<ExecutionConflictException>(unknown.cause)
        assertEquals(ExecutionConflictReason.StaleVersion, lost.reason)
        assertTrue("KAIT-E113" !in unknown.message!! && "toolCallTimeout" !in unknown.message!!, unknown.message)
    }

    @Test
    fun `a write ended by a fatal JVM error is reported unknown while the error propagates`() = runTest {
        val finished = mutableListOf<AgentEvent.ToolFinished>()
        assertFailsWith<OutOfMemoryError> {
            throwingWriteAgent(AtomicInteger(), throwErrors = false) { OutOfMemoryError("test heap") }.stream("pay")
                .collect { if (it is AgentEvent.ToolFinished) finished += it }
        }
        assertEquals(ToolCallOutcome.Unknown, finished.single().outcome)
    }

    private fun throwingWriteAgent(landed: AtomicInteger, throwErrors: Boolean, error: () -> Throwable) = createAgent {
        model = FakeModel.ofSteps(
            FakeStep.toolCall("transfer", buildJsonObject { put("amount", 100) }),
            FakeStep.reply("done"),
        )
        maxRetries = 0
        throwOnToolError = throwErrors
        tools {
            writeTool<TransferInput>("transfer", "Transfer money", allow = { _, _ -> ToolDecision.Allow }, repeat = WriteRepeat.NewWrite) { _, _, _ ->
                landed.incrementAndGet()
                throw error()
            }
        }
    }

    @Test
    fun `a started write that throws a non fatal Error is unknown and no raw Error escapes`() = runTest {
        for (error in listOf<() -> Throwable>({ NotImplementedError("not wired") }, { AssertionError("bad state") })) {
            val landed = AtomicInteger()
            val events = throwingWriteAgent(landed, throwErrors = false, error).stream("pay").toList()
            assertEquals(ToolCallOutcome.Unknown, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome)
            assertEquals("done", events.filterIsInstance<AgentEvent.Completed>().single().text)
            assertEquals(1, landed.get())

            val thrown = assertFailsWith<UnknownToolOutcomeException> {
                throwingWriteAgent(AtomicInteger(), throwErrors = true, error).invoke("pay")
            }
            assertEquals("KAIT-E123", thrown.code)
            assertTrue(thrown.cause is Error, thrown.cause.toString())
        }
    }

    @Test
    fun `a read that throws a non fatal Error fails without a raw Error escaping`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("balance", buildJsonObject { put("amount", 1) }),
                FakeStep.reply("done"),
            )
            tools { readTool<TransferInput>("balance", "Balance") { TODO("not wired") } }
        }
        val events = agent.stream("check").toList()
        assertEquals(ToolCallOutcome.Failed, events.filterIsInstance<AgentEvent.ToolFinished>().single().outcome)
        assertEquals("done", events.filterIsInstance<AgentEvent.Completed>().single().text)
    }

    @Test
    fun `a fatal JVM error from a write still propagates`() = runTest {
        assertFailsWith<OutOfMemoryError> {
            throwingWriteAgent(AtomicInteger(), throwErrors = false) { OutOfMemoryError("test heap") }.invoke("pay")
        }
    }

    @Test
    fun `a ToolException from a write means nothing happened and is failed`() = runTest {
        val agent = createAgent {
            model = FakeModel.ofSteps(
                FakeStep.toolCall("transfer", buildJsonObject { put("amount", 100) }),
                FakeStep.reply("done"),
            )
            maxRetries = 0
            tools {
                writeTool<TransferInput>(
                    "transfer", "Transfer money",
                    allow = { _, _ -> ToolDecision.Allow },
                    repeat = WriteRepeat.NewWrite,
                ) { _, _, _ -> throw ToolException("transfer", "insufficient funds; nothing was transferred") }
            }
        }
        val outcome = agent.stream("pay").toList()
            .filterIsInstance<AgentEvent.ToolFinished>().single().outcome
        assertEquals(ToolCallOutcome.Failed, outcome)
    }
}
