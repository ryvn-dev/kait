@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

class ErrorObjectNamesTest {

    @Test
    fun `a rejected answer names the check that rejected it before it names the limit`() {
        assertEquals(
            "KAIT-E121: The application's afterModel check rejected the model's answer 3 time(s), more than maxReasks allows, " +
                "so the run ended without an answer. Read the last feedback on exception.feedback: change the prompt or the " +
                "check when the model cannot satisfy it, raise maxReasks in createAgent { maxReasks = ... } when more tries " +
                "help, or handle AnswerRejectedException with a fallback answer.",
            AnswerRejectedException("shorter", 3).message,
        )
    }

    @Test
    fun `a run's budget and a withBudget scope are told apart`() {
        assertEquals(
            "KAIT-E111: The run reached its budgetMiddleware limit, so it was stopped: used 15 tokens of maxTokens = 10. " +
                "Shorten the task or its history, or raise maxTokens in budgetMiddleware.",
            BudgetExceededException(Usage(10, 5), null, 10, null).message,
        )
        val meter = BudgetMeter(maxTokens = 10, maxCost = null, pricing = null).apply { charge(Usage(10, 5)) }
        assertEquals(
            "KAIT-E111: The withBudget scope around this run reached its limit, so the run was stopped: used 15 tokens of " +
                "maxTokens = 10. Shorten the task or its history, or raise maxTokens in withBudget.",
            assertFailsWith<BudgetExceededException> { meter.check() }.message,
        )
        assertEquals(
            "KAIT-E111: The run reached its budgetMiddleware limit, so it was stopped: used 15 tokens. Shorten the task or " +
                "its history, or raise the limits in budgetMiddleware.",
            BudgetExceededException(Usage(10, 5), null, null, null).message,
        )
    }

    @Test
    fun `a decision whose arguments are over the limit names its approval`() {
        val arguments = buildJsonObject { put("text", "x".repeat(1_048_577)) }
        val error = assertFailsWith<KaitConfigurationException> { ApprovalDecision.approve("approval-1", "manager-1", arguments) }
        assertEquals("KAIT-E142", error.code)
        assertEquals(
            "KAIT-E142: Approval 'approval-1' was not decided",
            error.message!!.substringBefore(": the decision has "),
        )
    }

    @Test
    fun `a rate limit without a text of its own says what to do`() {
        assertEquals(
            "KAIT-E302: Rate limited by provider; retry after 7s. Send fewer requests, or raise the limit with the provider.",
            RateLimitException(7.seconds).message,
        )
        assertEquals(
            "KAIT-E302: Rate limited by provider; it gave no retry delay. Send fewer requests, or raise the limit with the provider.",
            RateLimitException().message,
        )
    }
}
