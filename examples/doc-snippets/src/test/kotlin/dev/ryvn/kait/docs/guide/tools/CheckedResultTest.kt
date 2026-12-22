package dev.ryvn.kait.docs.guide.tools

import dev.ryvn.kait.Message
import dev.ryvn.kait.test.FakeModel
import dev.ryvn.kait.test.FakeStep
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals

class CheckedResultTest {
    private fun read(highCelsius: Int): String = runBlocking {
        val model = FakeModel.ofSteps(
            FakeStep.toolCall("forecast", buildJsonObject { put("name", "Oslo") }),
            FakeStep.reply("done"),
        )
        checkedForecasts(model) { city -> Forecast(city, "light rain", highCelsius) }.invoke("Tomorrow in Oslo?")
        model.requests.last().messages.filterIsInstance<Message.ToolOutput>().single().text
    }

    @Test
    fun `the model reads a plausible forecast as it is and the error in place of an implausible one`() {
        assertEquals("""{"city":"Oslo","summary":"light rain","highCelsius":14}""", read(14))
        assertEquals("Error: the forecast is not plausible. Say that there is none.", read(4000))
    }
}
