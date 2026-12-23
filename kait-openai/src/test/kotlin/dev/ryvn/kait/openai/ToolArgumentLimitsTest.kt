package dev.ryvn.kait.openai

import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ToolCall
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tool-call arguments too deep or too large to walk safely never reach a tool, a hash or a later request. */
class ToolArgumentLimitsTest {
    private fun nested(depth: Int, leaf: String = "1"): String = "{\"a\":".repeat(depth) + leaf + "}".repeat(depth)

    private fun callWith(arguments: String): ToolCall = runBlocking {
        val body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":null,\"tool_calls\":[{\"id\":\"call_1\"," +
            "\"type\":\"function\",\"function\":{\"name\":\"lookup\",\"arguments\":${JsonPrimitive(arguments)}}}]}," +
            "\"finish_reason\":\"tool_calls\"}]}"
        val engine = MockEngine {
            respond(ByteReadChannel(body), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
        }
        val model = OpenAiChatModel(apiKey = ApiKey("k"), model = "m", httpClient = HttpClient(engine) { expectSuccess = false })
        model.complete(ModelRequest(model, listOf(Message.User("hi")))).message.toolCalls.single()
    }

    @Test
    fun `arguments nested 64 levels deep parse and 65 levels are refused with KAIT-E142`() {
        val allowed = callWith(nested(64))
        val refused = callWith(nested(65))

        assertNull(allowed.argumentsError)
        assertTrue(refused.argumentsError.orEmpty().contains("KAIT-E142"), refused.argumentsError)
        assertTrue(refused.argumentsError.orEmpty().contains("64"), refused.argumentsError)
        assertEquals(buildJsonObject { }, refused.arguments)
    }

    @Test
    fun `arguments nested ten thousand levels deep are refused without walking them`() {
        val refused = callWith("[".repeat(10_000) + "]".repeat(10_000)).argumentsError.orEmpty()

        assertTrue(refused.contains("KAIT-E142"), refused)
    }

    @Test
    fun `brackets inside strings do not count toward the depth`() {
        val call = callWith(nested(2, "\"" + "{[\\\"".repeat(100) + "\""))

        assertNull(call.argumentsError)
    }

    @Test
    fun `arguments over the size limit are refused with KAIT-E142`() {
        val atLimit = "{\"a\":\"" + "x".repeat(1_048_576 - 8) + "\"}"
        assertEquals(1_048_576, atLimit.length)

        assertNull(callWith(atLimit).argumentsError)
        val refused = callWith(atLimit.replace("{\"a\":\"", "{\"a\":\"x")).argumentsError.orEmpty()
        assertTrue(refused.contains("KAIT-E142") && refused.contains("1048576"), refused)
    }
}
