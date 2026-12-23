package dev.ryvn.kait.openai

import dev.ryvn.kait.AgentEvent
import dev.ryvn.kait.FinishReason
import dev.ryvn.kait.Message
import dev.ryvn.kait.ModelRequest
import dev.ryvn.kait.ProviderException
import dev.ryvn.kait.RateLimitException
import dev.ryvn.kait.ToolSpec
import dev.ryvn.kait.core.createAgent
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIOEngineConfig
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@kotlinx.serialization.Serializable
data class RegressionCityInput(val city: String)

class OpenAiWireEdgeCaseTest {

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
            apiKey = ApiKey("k"),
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
        assertEquals(FinishReason.Stop, chunks.last().finishReason)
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

    @Test
    fun `missing scope 401 names the endpoint and the fix`() = runBlocking {
        val body = "{\"error\":{\"message\":\"Missing scopes: model.request\"}}"
        val engine = MockEngine {
            respond(
                content = ByteReadChannel(body),
                status = HttpStatusCode.Unauthorized,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey("k"),
            model = "m",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        val error = assertFailsWith<ProviderException> { model.complete(request(model)) }
        assertEquals(401, error.statusCode)
        assertTrue(error.message!!.contains("/chat/completions"))
        assertTrue(error.message!!.contains("Missing scopes: model.request"))
        assertTrue(error.message!!.contains("switch the OpenAI API mode"))
    }

    @Test
    fun `provider error summaries never expose the configured API key`() = runBlocking {
        val body = "{\"error\":{\"message\":\"bad key qa-synthetic-key Bearer qa-synthetic-key\"}}"
        val engine = MockEngine {
            respond(
                content = ByteReadChannel(body),
                status = HttpStatusCode.Unauthorized,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey("qa-synthetic-key"),
            model = "m",
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        val error = assertFailsWith<ProviderException> { model.complete(request(model)) }
        assertTrue(!error.message!!.contains("qa-synthetic-key"))
        assertTrue(error.message!!.contains("[redacted]"))
    }

    @Test
    fun `nonstandard HTTP error envelopes retain typed status errors`() = runBlocking {
        val bodies = listOf(
            "{\"error\":\"plain failure\"}",
            "{\"error\":null}",
            "{\"error\":{\"message\":{\"detail\":\"nested\"}}}",
        )
        for (body in bodies) {
            val engine = MockEngine {
                respond(
                    content = ByteReadChannel(body),
                    status = HttpStatusCode.BadRequest,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }
            val model = OpenAiChatModel(
                apiKey = ApiKey("k"),
                model = "m",
                httpClient = HttpClient(engine) { expectSuccess = false },
            )
            val error = assertFailsWith<ProviderException> { model.complete(request(model)) }
            assertEquals(400, error.statusCode, "body=$body")
        }
    }

    @Test
    fun `injected expectSuccess client preserves status mapping`() = runBlocking {
        val rateEngine = MockEngine {
            respond(
                content = ByteReadChannel("{\"error\":{\"message\":\"Slow down\"}}"),
                status = HttpStatusCode.TooManyRequests,
                headers = headersOf(
                    HttpHeaders.ContentType to listOf("application/json"),
                    HttpHeaders.RetryAfter to listOf("7"),
                ),
            )
        }
        val rateModel = OpenAiChatModel(
            apiKey = ApiKey("k"),
            model = "m",
            httpClient = HttpClient(rateEngine) { expectSuccess = true },
        )
        val rateError = assertFailsWith<RateLimitException> {
            rateModel.complete(request(rateModel))
        }
        assertEquals(7, rateError.retryAfter?.inWholeSeconds)

        val badEngine = MockEngine {
            respond(
                content = ByteReadChannel("{\"error\":{\"message\":\"Invalid model\"}}"),
                status = HttpStatusCode.BadRequest,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val badModel = OpenAiChatModel(
            apiKey = ApiKey("k"),
            model = "m",
            httpClient = HttpClient(badEngine) { expectSuccess = true },
        )
        val badError = assertFailsWith<ProviderException> { badModel.complete(request(badModel)) }
        assertEquals(400, badError.statusCode)
    }

    @Test
    fun `missing or blank tool arguments are rejected in both modes`() = runBlocking {
        val completion = "{\"choices\":[{\"message\":{\"role\":\"assistant\"," +
            "\"content\":\"\",\"tool_calls\":[{\"id\":\"c1\",\"type\":\"function\"," +
            "\"function\":{\"name\":\"t\",\"arguments\":\"  \"}}]}," +
            "\"finish_reason\":\"tool_calls\"}]}"
        val completeModel = mockModel(completion, "application/json")
        val completeCall = completeModel.complete(request(completeModel))
            .message.toolCalls.single()
        assertTrue(completeCall.argumentsError!!.contains("missing or blank"))

        val sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0," +
            "\"id\":\"c1\",\"function\":{\"name\":\"t\"}}]}," +
            "\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"
        val streamModel = mockModel(sse)
        val streamCall = streamModel.stream(request(streamModel)).toList()
            .last().toolCalls.single()
        assertTrue(streamCall.argumentsError!!.contains("missing or blank"))
    }

    @Test
    fun `extraBody tool_choice override reaches the provider`() = runBlocking {
        var capturedBody = ""
        val engine = MockEngine { req ->
            capturedBody = (req.body as io.ktor.http.content.TextContent).text
            respond(
                content = ByteReadChannel(
                    "{\"choices\":[{\"message\":{\"content\":\"Hi\"}," +
                        "\"finish_reason\":\"stop\"}]}",
                ),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val model = OpenAiChatModel(
            apiKey = ApiKey("k"),
            model = "m",
            extraBody = buildJsonObject { put("tool_choice", "none") },
            httpClient = HttpClient(engine) { expectSuccess = false },
        )
        val toolRequest = request(model).withTools(
            listOf(ToolSpec("t", "t", buildJsonObject { put("type", "object") })),
        )
        model.complete(toolRequest)
        val body = kotlinx.serialization.json.Json
            .parseToJsonElement(capturedBody) as kotlinx.serialization.json.JsonObject
        assertEquals("none", body["tool_choice"]?.jsonPrimitive?.content)
    }

    @Test
    fun `SSE data lines within an event are joined before parsing`() = runBlocking {
        val sse = ": heartbeat\r\n" +
            "event: message\r\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"},\r\n" +
            "data: \"finish_reason\":\"stop\"}]}\r\n" +
            "\r\n" +
            "data: [DONE]\r\n\r\n"
        val model = mockModel(sse)
        val chunks = model.stream(request(model)).toList()
        assertEquals("Hi", chunks.joinToString("") { it.textDelta })
        assertEquals(FinishReason.Stop, chunks.last().finishReason)
    }

    @Test
    fun `DONE stops consumption and trailing data is ignored`() = runBlocking {
        val sse = "data: {\"choices\":[{\"delta\":{\"content\":\"Hi\"}," +
            "\"finish_reason\":\"stop\"}]}\n\n" +
            "data: [DONE]\n\n" +
            "data: {not json}\n\n"
        val model = mockModel(sse)
        val chunks = model.stream(request(model)).toList()
        assertEquals("Hi", chunks.joinToString("") { it.textDelta })
        assertEquals(FinishReason.Stop, chunks.last().finishReason)
    }

    @Test
    fun `EOF before terminal chunk never executes unfinished tool call`() = runBlocking {
        var executed = false
        val sse = "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0," +
            "\"id\":\"c1\",\"function\":{\"name\":\"t\"," +
            "\"arguments\":\"{}\"}}]},\"finish_reason\":null}]}\n\n"
        val agent = createAgent {
            model = mockModel(sse)
            maxRetries = 0
            tools {
                readTool<RegressionCityInput>("t", "t") {
                    executed = true
                    "ran"
                }
            }
        }
        assertFailsWith<ProviderException> { agent.stream("go").toList() }
        assertEquals(false, executed)
    }

    @Test
    fun `structured output falls back to prompt schema when native format is rejected`() =
        runBlocking {
            for (api in OpenAiApi.entries) {
                var requests = 0
                val bodies = mutableListOf<String>()
                val engine = MockEngine { req ->
                    requests++
                    bodies += (req.body as io.ktor.http.content.TextContent).text
                    if (requests == 1) {
                        respond(
                            content = ByteReadChannel(
                                "{\"error\":{\"message\":" +
                                    "\"response_format json_schema text.format " +
                                    "structured output is not supported\"}}",
                            ),
                            status = HttpStatusCode.BadRequest,
                            headers = headersOf(
                                HttpHeaders.ContentType,
                                "application/json",
                            ),
                        )
                    } else {
                        val successBody = if (api == OpenAiApi.Responses) {
                            "{\"status\":\"completed\",\"output\":[{\"type\":\"message\"," +
                                "\"content\":[{\"type\":\"output_text\"," +
                                "\"text\":\"{\\\"label\\\":\\\"positive\\\"}\"}]}]}"
                        } else {
                            "{\"choices\":[{\"message\":{\"content\":" +
                                "\"{\\\"label\\\":\\\"positive\\\"}\"}," +
                                "\"finish_reason\":\"stop\"}]}"
                        }
                        respond(
                            content = ByteReadChannel(successBody),
                            status = HttpStatusCode.OK,
                            headers = headersOf(
                                HttpHeaders.ContentType,
                                "application/json",
                            ),
                        )
                    }
                }
                val model = OpenAiChatModel(
                    apiKey = ApiKey("k"),
                    model = "m",
                    api = api,
                    httpClient = HttpClient(engine) { expectSuccess = false },
                )
                val structuredRequest = ModelRequest(
                    model = model,
                    messages = listOf(
                        Message.System(
                            "Reply with only a JSON object matching this JSON schema",
                        ),
                        Message.User("classify"),
                    ),
                )
                    .withResponseSchema(
                        buildJsonObject {
                            put("type", "object")
                            put(
                                "properties",
                                buildJsonObject {
                                    put("label", buildJsonObject { put("type", "string") })
                                },
                            )
                        },
                        "Sentiment",
                    )
                val response = model.complete(structuredRequest)
                assertEquals(2, requests, "api=$api")
                assertTrue(response.message.text.contains("positive"), "api=$api")
                assertTrue(!bodies[1].contains("json_schema"), "api=$api body=${bodies[1]}")
                assertTrue(
                    bodies[1].contains("matching this JSON schema"),
                    "api=$api body=${bodies[1]}",
                )
            }
        }

    @Test
    fun `default CIO client has no engine request timeout`() {
        val model: OpenAiChatModel = openAi(model = "m", apiKey = ApiKey("k"))
        val clientField = OpenAiChatModel::class.java.getDeclaredField("client")
        clientField.isAccessible = true
        val client = clientField.get(model) as HttpClient
        val config = client.engine.config as CIOEngineConfig
        assertEquals(0, config.requestTimeout)
        assertEquals(10_000, config.endpoint.connectTimeout)
        assertEquals(600_000, config.endpoint.socketTimeout)
        model.close()
    }

    @Test
    fun `default CIO client does not cut slow calls at 15 seconds`() = runBlocking {
        val completionServer = slowCompletionServer()
        val streamServer = slowStreamServer()
        try {
            assumeTrue(
                loopbackHttpWorks(completionServer.address.port),
                "Java loopback HTTP is intercepted in this environment",
            )
            val completionModel = openAi(
                model = "m",
                apiKey = ApiKey("k"),
                baseUrl = "http://127.0.0.1:${completionServer.address.port}/v1",
            ) as OpenAiChatModel
            val streamModel = openAi(
                model = "m",
                apiKey = ApiKey("k"),
                baseUrl = "http://127.0.0.1:${streamServer.address.port}/v1",
            ) as OpenAiChatModel
            val completion = async { completionModel.complete(request(completionModel)) }
            val stream = async { streamModel.stream(request(streamModel)).toList() }
            assertEquals("slow ok", completion.await().message.text)
            val chunks = stream.await()
            assertEquals(20, chunks.count { it.textDelta.isNotEmpty() })
            assertEquals(FinishReason.Stop, chunks.last().finishReason)
            completionModel.close()
            streamModel.close()
        } finally {
            completionServer.stop(0)
            streamServer.stop(0)
        }
    }

    private fun slowCompletionServer(): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/probe") { exchange ->
            val body = "ok".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.requestBody.readAllBytes()
            Thread.sleep(17_000)
            val body = ("{\"choices\":[{\"message\":{\"role\":\"assistant\"," +
                "\"content\":\"slow ok\"},\"finish_reason\":\"stop\"}]}")
                .toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.executor = Executors.newCachedThreadPool()
        server.start()
        return server
    }

    private fun slowStreamServer(): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/v1/chat/completions") { exchange ->
            exchange.requestBody.readAllBytes()
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                repeat(20) { i ->
                    out.write(
                        ("data: {\"choices\":[{\"delta\":{\"content\":\"t$i \"}," +
                            "\"finish_reason\":null}]}\n\n").toByteArray(),
                    )
                    out.flush()
                    Thread.sleep(1_000)
                }
                out.write(
                    ("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}" +
                        "\n\ndata: [DONE]\n\n").toByteArray(),
                )
                out.flush()
            }
        }
        server.executor = Executors.newCachedThreadPool()
        server.start()
        return server
    }

    private fun loopbackHttpWorks(port: Int): Boolean = runCatching {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 2_000
            socket.getOutputStream().write(
                "GET /probe HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n".toByteArray(),
            )
            socket.getInputStream().bufferedReader().readLine()?.contains("200") == true
        }
    }.getOrDefault(false)
}
