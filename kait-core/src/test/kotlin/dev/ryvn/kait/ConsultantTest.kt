package dev.ryvn.kait

import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

@Serializable
data class ConsultantSentiment(val label: String, val score: Double)

@Serializable
data class ConsultantCity(val city: String)

class ConsultantTest {
    @Test
    fun domainValidatorTriggersRepair() = runTest {
        val model = FakeModel.scripted(
            """{"label":"positive","score":1.5}""",
            """{"label":"positive","score":0.5}""",
        )
        val agent = createAgent { this.model = model }
        val result = agent.invoke<ConsultantSentiment>("Classify") { value ->
            if (value.score in 0.0..1.0) null else "score must be within 0.0..1.0"
        }
        assertEquals(0.5, result.score)
        assertEquals(2, model.requests.size)
        val correction = model.requests.last().messages
            .filterIsInstance<Message.User>()
            .last()
            .text
        assertTrue("domain validation failed" in correction)
    }

    @Test
    fun domainValidatorFailureIsBounded() = runTest {
        val model = FakeModel.scripted(
            """{"label":"positive","score":1.5}""",
            """{"label":"positive","score":2.0}""",
        )
        val agent = createAgent { this.model = model }
        val error = assertFailsWith<StructuredOutputException> {
            agent.invoke<ConsultantSentiment>("Classify") { "score out of range" }
        }
        assertEquals(RunOutcome.InvalidOutput, error.outcome)
        assertEquals(StructuredOutputFailure.Domain, error.causeKind)
    }

    @Test
    fun maxStepsCarriesPartialProgress() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.ToolCallStep("loop", buildJsonObject { put("city", "X") }),
            FakeStep.ToolCallStep("loop", buildJsonObject { put("city", "X") }),
        )
        val agent = createAgent {
            this.model = model
            maxSteps = 2
            tools {
                tool<ConsultantCity>("loop", "Loops") { "again" }
            }
        }
        val error = assertFailsWith<MaxStepsExceededException> { agent.invoke("Go") }
        assertEquals(RunOutcome.BudgetExceeded, error.outcome)
        assertEquals(listOf("loop"), error.completedToolCalls)
        assertTrue(error.usage.inputTokens > 0)
        assertTrue(error.messages.isNotEmpty())
    }

    @Test
    fun hungCleanupHookIsBounded() = runTest {
        val agent = createAgent {
            model = FakeModel.scripted("done")
            cleanupTimeout = 50.milliseconds
            middleware {
                afterAgent { state ->
                    delay(10_000)
                    state
                }
            }
        }
        val error = assertFailsWith<CleanupTimeoutException> { agent.invoke("Go") }
        assertEquals(RunOutcome.CleanupFailure, error.outcome)
        assertTrue("cleanupTimeout" in error.message!!)
    }

    @Test
    fun outcomeTaxonomyDistinguishesFailures() {
        assertEquals(
            RunOutcome.ProviderFailure,
            ProviderException(503, "down").outcome,
        )
        assertEquals(
            RunOutcome.NeedsHuman,
            NeedsHumanException("approve this").outcome,
        )
        assertEquals(
            RunOutcome.ToolFailure,
            ToolException("t", "failed").outcome,
        )
    }
}
