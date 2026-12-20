package dev.ryvn.kait

import dev.ryvn.kait.core.createAgent
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

@Serializable
data class TwiceInput(val city: String)

class StreamCollectedTwiceRunsTwiceTest {

    @Test
    fun `collecting the same stream twice runs the model and tools twice`() = runTest {
        var toolRuns = 0
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("Sunny in Taipei."),
            FakeStep.toolCall("get_weather", buildJsonObject { put("city", "Taipei") }),
            FakeStep.reply("Sunny in Taipei."),
        )
        val agent = createAgent {
            this.model = model
            tools {
                readTool<TwiceInput>("get_weather", "Weather") { input ->
                    toolRuns++
                    "Sunny in ${input.city}"
                }
            }
        }
        val flow = agent.stream("Weather in Taipei?")
        val first = flow.toList()
        val second = flow.toList()
        assertEquals(2, toolRuns)
        assertEquals(4, model.requests.size)
        assertEquals(
            listOf("Sunny in Taipei.", "Sunny in Taipei."),
            listOf(first, second).map { events ->
                events.filterIsInstance<AgentEvent.Completed>().single().text
            },
        )
    }
}
