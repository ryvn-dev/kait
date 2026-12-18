package dev.ryvn.kait.openai

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.createAgent
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AuditRegressionTest {

    private fun mockModel(
        body: String,
        contentType: String = "text/event-stream",
        onRequest: () -> Unit = {},
    ): OpenAiChatModel {
        val engine = MockEngine {
            onRequest()
            respond(
                content = ByteReadChannel(body),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, contentType),
            )
        }
        return OpenAiChatModel(
            apiKey = "k",
            model = "m",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
    }

    private fun request(model: OpenAiChatModel): ModelRequest =
        ModelRequest(model, listOf(Message.User("hi")))

    @Test
    fun `stream cut before finish_reason and DONE fails typed`() = runBlocking {
        val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"The answer is\"}," +
            "\"finish_reason\":null}]}\n\n"
        val model = mockModel(sse)
        val chunks = mutableListOf<String>()
        val error = assertFailsWith<ProviderException> {
            model.stream(request(model)).collect { chunks += it.textDelta }
        }
        assertEquals(listOf("The answer is"), chunks)
        assertTrue(error.message!!.contains("ended before a finish_reason"))
    }

    @Test
    fun `in-stream error event fails typed with provider status`() = runBlocking {
        val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Partial\"}," +
            "\"finish_reason\":null}]}\n\n" +
            "data: {\"error\":{\"message\":\"upstream overloaded\",\"code\":502}}\n\n" +
            "data: [DONE]\n\n"
        val model = mockModel(sse)
        val error = assertFailsWith<ProviderException> {
            model.stream(request(model)).toList()
        }
        assertEquals(502, error.statusCode)
        assertTrue(error.message!!.contains("upstream overloaded"))
    }

    @Test
    fun `collector exception propagates as-is and is not retried`() = runBlocking {
        var requests = 0
        val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"}," +
            "\"finish_reason\":null}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
            "data: [DONE]\n\n"
        val agent = createAgent { model = mockModel(sse) { requests++ } }
        val error = assertFailsWith<IOException> {
            agent.stream("q").collect {
                if (it is AgentEvent.Token) throw IOException("client disconnected")
            }
        }
        assertEquals("client disconnected", error.message)
        assertEquals(1, requests)
    }

    @Test
    fun `stream handles usage null on every chunk`() = runBlocking {
        val sse = "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\"," +
            "\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\"," +
            "\"content\":\"Hi\",\"refusal\":null,\"tool_calls\":null}," +
            "\"logprobs\":null,\"finish_reason\":null}],\"usage\":null}\n\n" +
            "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\"," +
            "\"choices\":[{\"index\":0,\"delta\":{},\"logprobs\":null," +
            "\"finish_reason\":\"stop\"}],\"usage\":null}\n\n" +
            "data: {\"id\":\"x\",\"object\":\"chat.completion.chunk\",\"choices\":[]," +
            "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":1," +
            "\"total_tokens\":6}}\n\n" +
            "data: [DONE]\n\n"
        val model = mockModel(sse)
        val chunks = model.stream(request(model)).toList()
        assertEquals("Hi", chunks.joinToString("") { it.textDelta })
        assertEquals(FinishReason.STOP, chunks.last().finishReason)
        assertEquals(5, chunks.last().usage?.inputTokens)
        assertEquals(1, chunks.last().usage?.outputTokens)
    }

    @Test
    fun `completion handles null tool_calls and usage`() = runBlocking {
        val body = "{\"choices\":[{\"index\":0,\"message\":{\"role\":\"assistant\"," +
            "\"content\":\"Hi\",\"tool_calls\":null,\"function_call\":null}," +
            "\"finish_reason\":\"stop\"}],\"usage\":null}"
        val model = mockModel(body, "application/json")
        val response = model.complete(request(model))
        assertEquals("Hi", response.message.text)
        assertEquals(emptyList(), response.message.toolCalls)
        assertEquals(null, response.usage)
    }
}
