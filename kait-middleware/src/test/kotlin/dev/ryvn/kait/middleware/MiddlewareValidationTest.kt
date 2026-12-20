package dev.ryvn.kait.middleware

import dev.ryvn.kait.test.FakeModel
import kotlin.test.Test
import kotlin.test.assertFailsWith
import kotlin.time.Duration.Companion.seconds

class MiddlewareValidationTest {

    @Test
    fun `guardrail middleware rejects a blank name`() {
        assertFailsWith<IllegalArgumentException> {
            inputGuardrailMiddleware<Unit>(" ") { GuardrailResult.Pass }
        }
        assertFailsWith<IllegalArgumentException> {
            outputGuardrailMiddleware<Unit>("") { GuardrailResult.Pass }
        }
    }

    @Test
    fun `summarization middleware rejects non positive bounds and a blank prompt`() {
        val model = FakeModel.scripted("summary")

        assertFailsWith<IllegalArgumentException> {
            summarizationMiddleware<Unit>(model, triggerTokens = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            summarizationMiddleware<Unit>(model, triggerTokens = 10, keepMessages = 0)
        }
        assertFailsWith<IllegalArgumentException> {
            summarizationMiddleware<Unit>(model, triggerTokens = 10, summaryPrompt = " ")
        }
    }

    @Test
    fun `tool timeout middleware rejects non positive timeouts`() {
        assertFailsWith<IllegalArgumentException> {
            toolTimeoutMiddleware<Unit>(0.seconds)
        }
        assertFailsWith<IllegalArgumentException> {
            toolTimeoutMiddleware<Unit>(1.seconds, perTool = mapOf("lookup" to 0.seconds))
        }
    }

    @Test
    fun `tool output limit middleware names the tool with a bad per tool limit`() {
        val error = assertFailsWith<IllegalArgumentException> {
            toolOutputLimitMiddleware<Unit>(100, perTool = mapOf("lookup" to 0))
        }

        kotlin.test.assertTrue(error.message!!.contains("lookup"), error.message)
    }
}
