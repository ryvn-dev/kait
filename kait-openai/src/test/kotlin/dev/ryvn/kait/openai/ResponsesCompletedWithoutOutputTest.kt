package dev.ryvn.kait.openai

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.Usage
import dev.ryvn.kait.core.createAgent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ResponsesCompletedWithoutOutputTest {

    private fun model(events: List<String>): OpenAiChatModel {
        val body = events.joinToString("") { "data: $it\n\n" }
        return OpenAiChatModel(
            apiKey = ApiKey("k"),
            model = "m",
            api = OpenAiApi.Responses,
            httpClient = HttpClient(
                MockEngine {
                    respond(
                        content = ByteReadChannel(body),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "text/event-stream"),
                    )
                },
            ) { expectSuccess = false },
        )
    }

    private fun stream(vararg events: String): List<ModelChunk> = runBlocking {
        val model = model(events.toList())
        model.stream(ModelRequest(model, listOf(Message.User("hi")))).toList()
    }

    private val hi = """{"type":"response.output_text.delta","delta":"Hi"}"""

    private val functionCall = arrayOf(
        """{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1",""" +
            """"call_id":"call_1","name":"get_weather","arguments":""}}""",
        """{"type":"response.function_call_arguments.delta","item_id":"fc_1","output_index":0,""" +
            """"delta":"{\"city\":\"Oslo\"}"}""",
    )

    private fun completed(response: String) = """{"type":"response.completed","response":$response}"""

    private val usage = """"usage":{"input_tokens":4,"output_tokens":2}"""

    @Test
    fun `completed without output after streamed text succeeds through the agent`() = runBlocking {
        val agent = createAgent {
            model = model(listOf(hi, completed("""{"id":"r","status":"completed",$usage}""")))
            maxRetries = 0
        }
        val completed = assertIs<AgentEvent.Completed>(agent.stream("hi").toList().last())
        assertEquals("Hi", completed.text)
        assertEquals(FinishReason.Stop, completed.finishReason)
        assertEquals(Usage(4, 2), completed.usage)
    }

    @Test
    fun `completed with empty output after streamed text keeps the text and usage`() {
        val chunks = stream(hi, completed("""{"status":"completed","output":[],$usage}"""))
        assertEquals("Hi", chunks.joinToString("") { it.textDelta })
        assertEquals(FinishReason.Stop, chunks.last().finishReason)
        assertEquals(Usage(4, 2), chunks.last().usage)
    }

    @Test
    fun `completed without output after a streamed function call returns the call`() {
        for (response in listOf("""{"status":"completed",$usage}""", """{"status":"completed","output":[],$usage}""")) {
            val final = stream(*functionCall, completed(response)).last()
            val call = final.toolCalls.single()
            assertEquals("call_1", call.id)
            assertEquals("get_weather", call.name)
            assertEquals(buildJsonObject { put("city", "Oslo") }, call.arguments)
            assertEquals(FinishReason.ToolCalls, final.finishReason)
            assertEquals(Usage(4, 2), final.usage)
        }
    }

    @Test
    fun `incomplete without output after streamed text keeps the truncation`() {
        val chunks = stream(
            hi,
            """{"type":"response.incomplete","response":{"status":"incomplete",""" +
                """"incomplete_details":{"reason":"max_output_tokens"}}}""",
        )
        assertEquals("Hi", chunks.joinToString("") { it.textDelta })
        assertEquals(FinishReason.Length, chunks.last().finishReason)
    }

    @Test
    fun `a streamed function call missing from a non-empty output is kept`() {
        val final = stream(
            *functionCall,
            completed(
                """{"status":"completed","output":[{"type":"message","content":""" +
                    """[{"type":"output_text","text":"Checking."}]}]}""",
            ),
        ).last()
        assertEquals("Checking.", final.textDelta)
        assertEquals("get_weather", final.toolCalls.single().name)
        assertEquals(FinishReason.ToolCalls, final.finishReason)
    }

    @Test
    fun `completed with an error after streamed text still fails`() {
        assertFailsWith<ProviderException> {
            stream(hi, completed("""{"status":"failed","error":{"message":"upstream broke"}}"""))
        }
    }

    @Test
    fun `completed without output when nothing was streamed fails as before`() {
        val error = assertFailsWith<ProviderException> { stream(completed("""{"status":"completed",$usage}""")) }
        assertEquals("KAIT-E301", error.code)
        assertTrue(error.message!!.contains("no output"), error.message)
    }

    @Test
    fun `completed without a response object when nothing was streamed fails`() {
        val error = assertFailsWith<ProviderException> { stream("""{"type":"response.completed"}""") }
        assertTrue(error.message!!.contains("no output"), error.message)
    }
}
