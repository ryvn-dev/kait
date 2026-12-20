@file:OptIn(ExperimentalKaitApi::class)

package dev.ryvn.kait

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RecordedFailureMessageTest {
    @Test
    fun `a failed durable step reports its recorded message and identity`() {
        val failure = DurableStepFailedException(
            runId = "run-7",
            step = StepKey("pay", 2),
            recordedMessage = "card declined",
        )
        assertEquals("run-7", failure.runId)
        assertEquals(StepKey("pay", 2), failure.step)
        assertEquals("card declined", failure.recordedMessage)
        assertEquals("KAIT-E127", failure.code)
        assertEquals(RunOutcome.ToolFailure, failure.outcome)
        assertTrue(failure.message!!.contains("card declined"), failure.message)
        assertTrue(failure.message!!.contains("does not know whether its effect happened"), failure.message)
        assertTrue(failure.message!!.contains("check the other system, then reconcile"), failure.message)
        assertFalse(failure.message!!.contains("new step id"), failure.message)
    }
}

class ContentFilterFinishReasonTest {
    @Test
    fun `content filter finish reason round trips through the event envelope`() {
        val stamper = AgentEventStamper("run-filter")
        val completed = stamper.stamp(
            AgentEvent.Completed("partial", Usage(4, 1), FinishReason.ContentFilter),
        )
        val encoded = encodeAgentEvent(completed)
        assertEquals("ContentFilter", encoded["finishReason"]!!.toString().trim('"'))
        val decoded = assertIs<AgentEvent.Completed>(decodeAgentEvent(encoded))
        assertEquals(FinishReason.ContentFilter, decoded.finishReason)
        assertEquals("partial", decoded.text)
    }

    @Test
    fun `content filter finish reason is read from both envelope spellings`() {
        for (spelling in listOf("CONTENT_FILTER", "ContentFilter")) {
            val decoded = assertIs<AgentEvent.Completed>(
                decodeAgentEvent(buildJsonObject {
                    put("type", "completed")
                    put("text", "partial")
                    put("finishReason", spelling)
                }),
            )
            assertEquals(FinishReason.ContentFilter, decoded.finishReason, spelling)
        }
    }
}
