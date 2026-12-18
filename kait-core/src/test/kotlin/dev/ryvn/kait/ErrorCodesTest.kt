package dev.ryvn.kait

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.seconds

class ErrorCodesTest {
    @Test
    fun `every exception carries a stable code in its band`() {
        val result = AgentResult("done", emptyList(), Usage(), FinishReason.Stop)
        val codes = listOf(
            MaxStepsExceededException(8),
            LimitExceededException("limit"),
            KaitTimeoutException(1.seconds),
            ToolException("t", "failed"),
            StructuredOutputException("bad"),
            CheckpointException(result, "save failed"),
            CleanupTimeoutException(1.seconds),
            NeedsHumanException("ask"),
            ToolAuthorizationException("purchase.create"),
            ToolApprovalDeniedException("purchase.create"),
            BudgetExceededException(Usage(10, 5), 10, null, null),
            GuardrailTripwireException("pii", GuardrailStage.Input, "card number"),
            ToolTimeoutException("lookup", 1.seconds),
            ToolDeniedException("purchase.create", "not allowed"),
            KaitConfigurationException("KAIT-E203", "missing authorization"),
            ProviderException(500, "boom"),
            RateLimitException(),
        ).map { it.code }
        assertEquals(
            listOf(
                "KAIT-E101", "KAIT-E102", "KAIT-E103", "KAIT-E104", "KAIT-E105",
                "KAIT-E106", "KAIT-E107", "KAIT-E108", "KAIT-E109", "KAIT-E110",
                "KAIT-E111", "KAIT-E112", "KAIT-E113", "KAIT-E114",
                "KAIT-E203", "KAIT-E301", "KAIT-E302",
            ),
            codes,
        )
        assertEquals(codes.size, codes.toSet().size)
    }

    @Test
    fun `configuration and denial messages start with their code and name the fix`() {
        val config = KaitConfigurationException(
            "KAIT-E203",
            "Write capability requires authorization. Add authorization { ... }.",
        )
        assertTrue(config.message!!.startsWith("KAIT-E203: "))
        assertTrue(config.message!!.contains("Add authorization"))
        val denied = ToolAuthorizationException("purchase.create")
        assertEquals(RunOutcome.PolicyRejected, denied.outcome)
        assertTrue(denied.message!!.startsWith("KAIT-E109: "))
        assertTrue(denied.message!!.contains("not executed"))
    }

    @Test
    fun `run outcomes are only those some run can report`() {
        assertEquals(
            listOf(
                "BudgetExceeded", "ProviderFailure",
                "NeedsHuman", "ToolFailure", "InvalidOutput", "CheckpointFailure",
                "CleanupFailure", "PolicyRejected", "AwaitingApproval", "ModelRefusal",
                "ConfigurationError",
            ),
            RunOutcome.entries.map { it.name },
        )
    }
}
