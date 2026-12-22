package dev.ryvn.kait.test

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonUnquotedLiteral
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Tool-call arguments scripted as JSON text, and the count of steps a script has left. */
class FakeScriptTest {
    private fun request() = ModelRequest(FakeModel.scripted(), listOf(Message.User("hi")))

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun `arguments written as JSON text make the same step as the object`() {
        val written = FakeStep.toolCall("book", """{"city": "Oslo", "nights": 2, "rate": -1.5e+3, "extras": ["sauna", null, true]}""")
        val built = buildJsonObject {
            put("city", "Oslo")
            put("nights", 2)
            put("rate", JsonUnquotedLiteral("-1.5e+3"))
            putJsonArray("extras") { add("sauna"); add(null as String?); add(true) }
        }
        assertEquals(FakeStep.toolCall("book", built), written)
        assertEquals(FakeStep.toolCall("book"), FakeStep.toolCall("book", "{}"))
    }

    @Test
    fun `text that is not a JSON object fails while the script is built, naming the tool, the text and the fix`() {
        val malformed = listOf("", "  ", "{", """{"city":}""", """{"city": Oslo}""", "{city: \"Oslo\"}", """{"nights":[01]}""", """{"city":"Oslo"} {}""")
        for (text in malformed + listOf("[]", "\"Oslo\"", "null", "Oslo")) {
            val message = assertFailsWith<IllegalArgumentException>("accepted: $text") { FakeStep.toolCall("weather", text) }.message.orEmpty()
            assertTrue("\"weather\"" in message && text in message && "argumentsError" in message, message)
        }
    }

    @Test
    fun `remainingSteps counts what no call has taken, over complete and stream`() = runTest {
        val model = FakeModel.scripted("one", "two", "three")
        assertEquals(3, model.remainingSteps)
        model.complete(request())
        assertEquals(2, model.remainingSteps)
        model.stream(request()).toList()
        model.complete(request())
        assertEquals(0, model.remainingSteps)

        assertEquals(0, FakeModel { ModelResponse(Message.Assistant("any")) }.remainingSteps)
    }
}
