@file:OptIn(ExperimentalKaitApi::class)

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.AgentMiddleware
import dev.ryvn.kait.ExecutionGuarantees
import dev.ryvn.kait.ExperimentalKaitApi
import dev.ryvn.kait.KaitConfigurationException
import dev.ryvn.kait.Message
import dev.ryvn.kait.asUnmanagedPort
import dev.ryvn.kait.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@Serializable
data class CityInput(val city: String)

/** Compiled against the published kait-api and kait-test only: no kait-core, no internals. */
class ToyRuntimeTest {
    @Test
    fun aSecondRuntimeRunsACapabilityThroughPorts() = runTest {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("weather", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("Sunny in Taipei."),
        )
        val agent = createAgent(ToyRuntime) {
            this.model = model
            systemPrompt = "Answer briefly."
            tools {
                readTool<CityInput>("weather", "Current weather for a city") { input -> "sunny in ${input.city}" }
            }
        }

        val result = agent.invoke("Weather in Taipei?")

        assertEquals("Sunny in Taipei.", result.text)
        assertTrue(result.runId.isNotEmpty())
        assertEquals(listOf(0, 1), model.requests.map { it.step })
        assertEquals(listOf(listOf("weather"), listOf("weather")), model.requests.map { request -> request.tools.map { it.name } })
        assertEquals(Message.System("Answer briefly."), model.requests.first().messages.first())
        val toolResult = result.messages.filterIsInstance<Message.ToolOutput>().single()
        assertEquals("sunny in Taipei", toolResult.text)
        assertFalse(toolResult.isError)
    }

    @Test
    fun unmanagedPortsDeclareTheirGuarantees() {
        val model = FakeModel.scripted("unused")
        assertEquals(ExecutionGuarantees.Unmanaged, model.asUnmanagedPort().guarantees)
        val toolGuarantees = emptyList<dev.ryvn.kait.Tool>().asUnmanagedPort(Unit, runId = "run-1").guarantees
        assertEquals(
            ExecutionGuarantees(
                metered = false, admission = true, restrictions = false, middleware = false,
                deadlineBound = false, cancellable = true,
            ),
            toolGuarantees,
        )
    }

    @Test
    fun streamedEventsCarryTheEnvelope() = runTest {
        val agent = createAgent(ToyRuntime) { model = FakeModel.scripted("Done.") }

        val completed = agent.stream("Hi").toList().single() as AgentEvent.Completed

        assertEquals("Done.", completed.text)
        assertTrue(completed.runId.isNotEmpty())
        assertEquals(0L, completed.sequence)
        assertEquals("${completed.runId}:0", completed.eventId)
    }

    @Test
    fun featuresTheRuntimeCannotHonourFailWhenTheAgentIsBuilt() {
        val error = assertFailsWith<KaitConfigurationException> {
            createAgent(ToyRuntime) {
                model = FakeModel.scripted("unused")
                middleware { use(object : AgentMiddleware<Unit> {}) }
            }
        }
        assertTrue("middleware" in error.message.orEmpty())
    }

    @Test
    fun theDefaultRuntimeIsNotOnTheClasspath() {
        assertFailsWith<ClassNotFoundException> { Class.forName("dev.ryvn.kait.core.KaitRuntime") }
    }
}
