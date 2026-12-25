package dev.ryvn.kait

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalKaitApi::class)
class ErrorCodesTest {
    @Test
    fun `a rate limit without a provider hint has no retry delay`() {
        val unknown = RateLimitException()
        assertNull(unknown.retryAfter)
        assertTrue("no retry delay" in unknown.message!!, unknown.message)
        assertEquals(7.seconds, RateLimitException(7.seconds).retryAfter)
        assertTrue("retry after 7s" in RateLimitException(7.seconds).message!!)
    }

    @Test
    fun `a lost store connection names the run and says whether a step's outcome is open`() {
        val cause = java.io.IOException("reset")
        val step = StoreConnectionException("run-7", StepKey("pay", 1), "The connection was lost.", cause)
        assertEquals("KAIT-E143", step.code)
        assertEquals("KAIT-E143: The connection was lost.", step.message)
        assertEquals("run-7", step.runId)
        assertEquals(StepKey("pay", 1), step.step)
        assertEquals(cause, step.cause)
        assertEquals(RunOutcome.UnknownOutcome, step.outcome)
        assertEquals(RunOutcome.CheckpointFailure, StoreConnectionException("run-7", null, "The connection was lost.", cause).outcome)
    }

    @Test
    fun `a change aborted while the run stayed at its version does not read as a change from a stale version`() {
        fun refused(expected: Long?, actual: Long?) = ExecutionConflictException("run-7", ExecutionConflictReason.StaleVersion, expected, actual)
        val aborted = "KAIT-E126: The change of run 'run-7' was not applied: the database aborted every try of it, because other " +
            "transactions kept changing a row it needs, such as the total of a limit that many runs count toward, or kept the " +
            "database locked. The run is at version 4 (0 when it was never saved)"
        assertEquals(
            "$aborted, the version this change expected, so nobody else changed it. Nothing was written. Make the same change again.",
            refused(4, 4).message,
        )
        assertEquals("$aborted. Nothing was written. Make the same change again.", refused(null, 4).message)
        assertEquals("KAIT-E126" to RunOutcome.CheckpointFailure, refused(4, 4).let { it.code to it.outcome })
        assertTrue("is at version 5 (0 when it was never saved), not the expected version 4: another writer changed it first" in refused(4, 5).message!!)
        assertTrue("this coroutine holds no live lease" in refused(null, null).message!!)
    }

    @Test
    fun `a read step says whether its end was stored and what lets it run again`() {
        val step = StepKey("outline", 2)
        val cause = java.io.IOException("reset")
        val notStored = ReadStepNotStoredException("run-7", step, cause)
        assertEquals("KAIT-E147", notStored.code)
        assertTrue(notStored.message!!.startsWith("KAIT-E147: Read step 'outline' version 2 of run 'run-7'"), notStored.message)
        assertEquals(cause, notStored.cause)
        assertEquals(RunOutcome.CheckpointFailure, notStored.outcome)
        val failed = ReadStepFailedException("run-7", step, ReadStepFailure.RetriesUsedUp, "java.io.IOException")
        assertEquals("KAIT-E148", failed.code)
        assertTrue(failed.message!!.startsWith("KAIT-E148: Read step 'outline' version 2 of run 'run-7'"), failed.message)
        assertTrue("java.io.IOException" in failed.message!! && "raise the step's version" in failed.message!!, failed.message)
        assertEquals(RunOutcome.ToolFailure, failed.outcome)
        assertEquals(ReadStepFailure.RetriesUsedUp to "java.io.IOException", failed.failure to failed.recordedMessage)
    }

    @Test
    fun `a stack trace prints the address of the code's entry and the message does not have it`() {
        val address = "https://ryvn-dev.github.io/kait/errors/#kait-e"
        val refused = KaitConfigurationException("KAIT-E133", "The agent has no executionStore.")
        assertEquals("KAIT-E133: The agent has no executionStore.", refused.message)
        val printed = "dev.ryvn.kait.KaitConfigurationException: KAIT-E133: The agent has no executionStore. See ${address}133"
        assertEquals(printed, refused.toString())
        assertEquals(printed, refused.stackTraceToString().lines().first())
        assertTrue("Caused by: $printed" in IllegalStateException("outer", refused).stackTraceToString().lines())
        assertEquals("dev.ryvn.kait.LimitExceededException: KAIT-E102: limit. See ${address}102", LimitExceededException("limit").toString())
    }

    @Test
    fun `a code that is not Kait's own prints no address`() {
        val own = KaitConfigurationException("SHOP-E133", "no stock")
        assertEquals("dev.ryvn.kait.KaitConfigurationException: SHOP-E133: no stock", own.toString())
        assertEquals("dev.ryvn.kait.KaitConfigurationException: KAIT-E1333: x", KaitConfigurationException("KAIT-E1333", "x").toString())
    }

    @Test
    fun `every exception carries a stable code in its band`() {
        val result = AgentResult("done", emptyList(), Usage(), FinishReason.Stop)
        val codes = listOf(
            MaxStepsExceededException(8),
            LimitExceededException("limit"),
            KaitTimeoutException(1.seconds),
            ToolException("t", "failed"),
            StructuredOutputException(message = "bad"),
            CheckpointException(result, "save failed"),
            CleanupTimeoutException(1.seconds),
            BudgetExceededException(Usage(10, 5), null, 10, null),
            GuardrailTripwireException("pii", GuardrailStage.Input, "card number"),
            ToolTimeoutException("lookup", 1.seconds),
            ToolDeniedException("purchase.create", "not allowed"),
            AnswerRejectedException("shorter", 3),
            ModelRefusalException("no"),
            UnknownToolOutcomeException("t", "intent-1"),
            KaitConfigurationException("KAIT-E209", "retry without key"),
            ProviderException(500, "boom"),
            RateLimitException(),
        ).map { it.code }
        assertEquals(
            listOf(
                "KAIT-E101", "KAIT-E102", "KAIT-E103", "KAIT-E104", "KAIT-E105",
                "KAIT-E106", "KAIT-E107", "KAIT-E111", "KAIT-E112", "KAIT-E113", "KAIT-E114",
                "KAIT-E121", "KAIT-E117", "KAIT-E123", "KAIT-E209", "KAIT-E301", "KAIT-E302",
            ),
            codes,
        )
        assertEquals(codes.size, codes.toSet().size)
    }

    @Test
    fun `every exception message starts with its code exactly once`() {
        val result = AgentResult("done", emptyList(), Usage(), FinishReason.Stop)
        val exceptions = listOf(
            MaxStepsExceededException(8),
            LimitExceededException("limit"),
            KaitTimeoutException(1.seconds),
            ToolException("t", "failed"),
            StructuredOutputException(message = "bad"),
            CheckpointException(result, "save failed"),
            CleanupTimeoutException(1.seconds),
            BudgetExceededException(Usage(10, 5), null, 10, null),
            GuardrailTripwireException("pii", GuardrailStage.Input, "card number"),
            ToolTimeoutException("lookup", 1.seconds),
            ToolDeniedException("purchase.create", "not allowed"),
            AnswerRejectedException("shorter", 3),
            KaitConfigurationException("KAIT-E209", "retry without key"),
            ProviderException(500, "boom"),
            RateLimitException(),
            ModelRefusalException("no"),
            UnknownToolOutcomeException("t", "intent-1"),
        )
        for (exception in exceptions) {
            val message = exception.message!!
            assertTrue(message.startsWith("${exception.code}: "), message)
            assertTrue(!message.startsWith("${exception.code}: ${exception.code}:"), message)
        }
        val config = KaitConfigurationException(
            "KAIT-E209",
            "Write tool retry requires a key. Pass idempotencyKey = { ... }.",
        )
        assertTrue(config.message!!.startsWith("KAIT-E209: "))
        assertTrue(config.message!!.contains("idempotencyKey"))
        val denied = ToolDeniedException("purchase.create", "not allowed")
        assertEquals(RunOutcome.Rejected, denied.outcome)
        assertTrue(denied.message!!.startsWith("KAIT-E114: "))
        assertTrue(denied.message!!.contains("not executed"))
    }

    @Test
    fun `run outcomes are only those some run can report`() {
        assertEquals(
            listOf(
                "BudgetExceeded", "ProviderFailure",
                "ToolFailure", "InvalidOutput", "CheckpointFailure",
                "CleanupFailure", "Rejected", "ModelRefusal",
                "ConfigurationError", "UnknownOutcome",
            ),
            RunOutcome.entries.map { it.name },
        )
    }
}
