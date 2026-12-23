package dev.ryvn.kait.openai

import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelChunk
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ModelResponse
import dev.ryvn.kait.ProviderException
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

@kotlinx.serialization.Serializable
data class RequiredFieldCityInput(val city: String)

class OpenAiRequiredFieldTest {

    private fun model(api: OpenAiApi, body: String, contentType: String): OpenAiChatModel = OpenAiChatModel(
        apiKey = ApiKey("k"),
        model = "m",
        api = api,
        httpClient = HttpClient(
            MockEngine {
                respond(
                    content = ByteReadChannel(body),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, contentType),
                )
            },
        ) { expectSuccess = false },
    )

    private fun complete(api: OpenAiApi, body: String): ModelResponse = runBlocking {
        val model = model(api, body, "application/json")
        model.complete(ModelRequest(model, listOf(Message.User("hi"))))
    }

    private fun stream(api: OpenAiApi, vararg events: String): List<ModelChunk> = runBlocking {
        val model = model(api, events.joinToString("") { "data: $it\n\n" }, "text/event-stream")
        model.stream(ModelRequest(model, listOf(Message.User("hi")))).toList()
    }

    private fun assertProviderError(block: () -> Unit) {
        assertEquals("KAIT-E301", assertFailsWith<ProviderException> { block() }.code)
    }

    @Test
    fun `chat choice without a message object is a provider error`() {
        for (choice in listOf("""{"index":0,"finish_reason":"stop"}""", """{"index":0,"message":"Hi"}""")) {
            assertProviderError { complete(OpenAiApi.ChatCompletions, """{"choices":[$choice]}""") }
        }
    }

    @Test
    fun `chat tool call entry that is not an object is a provider error`() {
        assertProviderError {
            complete(
                OpenAiApi.ChatCompletions,
                """{"choices":[{"message":{"content":null,"tool_calls":["lookup"]},"finish_reason":"tool_calls"}]}""",
            )
        }
        assertProviderError {
            stream(
                OpenAiApi.ChatCompletions,
                """{"choices":[{"delta":{"tool_calls":[7]},"finish_reason":null}]}""",
                """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
                "[DONE]",
            )
        }
    }

    @Test
    fun `responses output item that is not an object is a provider error`() {
        assertProviderError { complete(OpenAiApi.Responses, """{"status":"completed","output":["Hi"]}""") }
    }

    @Test
    fun `refusal part without string refusal is a provider error`() {
        assertProviderError {
            complete(
                OpenAiApi.ChatCompletions,
                """{"choices":[{"message":{"content":[{"type":"refusal"}]},"finish_reason":"stop"}]}""",
            )
        }
        assertProviderError {
            complete(
                OpenAiApi.Responses,
                """{"status":"completed","output":[{"type":"message","content":[{"type":"refusal","refusal":1}]}]}""",
            )
        }
        assertProviderError {
            stream(OpenAiApi.Responses, """{"type":"response.refusal.delta","delta":[]}""", """{"type":"response.completed"}""")
        }
    }

    @Test
    fun `pinned a missing tool call id or name passes through empty for the loop to reject`() {
        val chat = complete(
            OpenAiApi.ChatCompletions,
            """{"choices":[{"message":{"content":null,"tool_calls":[{"type":"function","function":""" +
                """{"arguments":"{}"}}]},"finish_reason":"tool_calls"}]}""",
        ).message.toolCalls.single()
        assertEquals("" to "", chat.id to chat.name)
        val responses = complete(
            OpenAiApi.Responses,
            """{"status":"completed","output":[{"type":"function_call","arguments":"{}"}]}""",
        ).message.toolCalls.single()
        assertEquals("" to "", responses.id to responses.name)
    }

    @Test
    fun `pinned a missing or unknown finish reason is Unknown and a missing role is not checked`() {
        for (finish in listOf("", ""","finish_reason":null""", ""","finish_reason":"eos"""")) {
            val response = complete(OpenAiApi.ChatCompletions, """{"choices":[{"message":{"content":"Hi"}$finish}]}""")
            assertEquals("Hi", response.message.text)
            assertEquals(FinishReason.Unknown, response.finishReason)
        }
    }

    @Test
    fun `pinned DONE without a finish reason is Stop or ToolCalls when calls streamed`() {
        val text = stream(OpenAiApi.ChatCompletions, """{"choices":[{"delta":{"content":"Hi"}}]}""", "[DONE]")
        assertEquals(FinishReason.Stop, text.last().finishReason)
        val calls = stream(
            OpenAiApi.ChatCompletions,
            """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"lookup","arguments":"{}"}}]}}]}""",
            "[DONE]",
        )
        assertEquals(FinishReason.ToolCalls, calls.last().finishReason)
        assertNotNull(calls.last().toolCalls.singleOrNull())
    }

    @Test
    fun `pinned tool calls with finish reason stop still run in both modes`() = runBlocking {
        val call = """{"id":"c1","type":"function","function":{"name":"lookup","arguments":"{\"city\":\"Oslo\"}"}}"""
        val bodies = listOf(
            """{"choices":[{"message":{"content":null,"tool_calls":[$call]},"finish_reason":"stop"}]}""",
            """{"choices":[{"message":{"content":"Sunny."},"finish_reason":"stop"}]}""",
        )
        val streams = listOf(
            "data: " + """{"choices":[{"delta":{"tool_calls":[${call.replaceFirst("{", "{\"index\":0,")}]},"finish_reason":"stop"}]}""" +
                "\n\ndata: [DONE]\n\n",
            "data: " + """{"choices":[{"delta":{"content":"Sunny."},"finish_reason":"stop"}]}""" + "\n\ndata: [DONE]\n\n",
        )
        for (streamed in listOf(false, true)) {
            val queue = java.util.ArrayDeque(if (streamed) streams else bodies)
            val ran = mutableListOf<String>()
            val agent = dev.ryvn.kait.core.createAgent {
                model = OpenAiChatModel(
                    apiKey = ApiKey("k"),
                    model = "m",
                    httpClient = HttpClient(
                        MockEngine {
                            respond(
                                content = ByteReadChannel(queue.poll()),
                                status = HttpStatusCode.OK,
                                headers = headersOf(
                                    HttpHeaders.ContentType,
                                    if (streamed) "text/event-stream" else "application/json",
                                ),
                            )
                        },
                    ) { expectSuccess = false },
                )
                maxRetries = 0
                tools { readTool<RequiredFieldCityInput>("lookup", "Lookup") { ran += it.city; "sunny" } }
            }
            val text = if (streamed) {
                agent.stream("hi").toList().filterIsInstance<dev.ryvn.kait.AgentEvent.Completed>().single().text
            } else {
                agent.invoke("hi").text
            }
            assertEquals("Sunny." to listOf("Oslo"), text to ran, "streamed=$streamed")
        }
    }

    @Test
    fun `streamed tool call index in another integral notation keeps calls apart`() {
        val calls = stream(
            OpenAiApi.ChatCompletions,
            """{"choices":[{"delta":{"tool_calls":[{"index":0.0,"id":"a","function":{"name":"one","arguments":"{}"}}]}}]}""",
            """{"choices":[{"delta":{"tool_calls":[{"index":"1","id":"b","function":{"name":"two","arguments":"{}"}}]}}]}""",
            """{"choices":[{"delta":{},"finish_reason":"tool_calls"}]}""",
            "[DONE]",
        ).last().toolCalls
        assertEquals(listOf("one", "two"), calls.map { it.name })
    }
}
